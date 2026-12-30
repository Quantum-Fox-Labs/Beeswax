package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.quantumfox.walkie.audio.VoiceDecoder
import dev.quantumfox.walkie.audio.VoiceEncoder
import dev.quantumfox.walkie.audio.VoiceFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random

/** What one of a group, or its host, could do to the others with an app of their own making, and what months of use could do without anybody meaning to. */
class GroupHardeningTest : GroupPhonesTest() {

    private fun Peer.file(id: Long, pieces: Int, type: FrameType = FrameType.FILE_OFFER) = say(
        type,
        when (type) {
            FrameType.NOTE_OFFER -> ByteBuffer.allocate(21).putLong(id).putInt(pieces).put(Quality.STANDARD.code).putLong(0)
            FrameType.VIDEO_OFFER -> ByteBuffer.allocate(24).putLong(id).putInt(pieces).putLong(0).putInt(5_000)
            FrameType.FILE_OFFER -> ByteBuffer.allocate(29).putLong(id).putInt(pieces).putLong(0).putLong(pieces.toLong()).put(65)
            else -> ByteBuffer.allocate(20).putLong(id).putInt(pieces).putLong(0)
        }.array(),
    )
    private fun List<Frame>.counts() = filter { it.type == FrameType.NOTE_HAVE }.map { it.count() }
    /** How often a file was written, of whatever sort, from here on. */
    private fun Somebody.writes() = AtomicInteger().also { n -> notes.wrote = { n.incrementAndGet() } }

    // ---- the disk ----

    @Test fun `one who offers the same again and again has nothing written or read by it`() = test {
        val (hub, _) = together("Ann")
        val peer = caller(hub.way())
        peer.file(1, 1_500); peer.part(1, 0, List(9) { ByteArray(100) })
        assertThat(peer.answers().counts()).containsExactly(0, 9).inOrder()
        val writes = hub.writes(); val reads = hub.notes.reads.get()
        repeat(500) { peer.file(1, 1_500) }
        repeat(100) { peer.part(1, 9, emptyList()) }
        assertThat(peer.answers().counts().toSet()).containsExactly(9)
        // Somebody who says something else about it only means harm.
        for (type in listOf(FrameType.NOTE_OFFER, FrameType.VIDEO_OFFER, FrameType.PHOTO_OFFER, FrameType.TEXT_OFFER)) repeat(50) { peer.file(1, 5_000, type) }
        assertThat(peer.answers().counts().toSet()).containsExactly(NoteBook.GONE)
        assertThat(writes.get()).isEqualTo(0)
        // One piece and the same offer, over and over. It is held open, and the disk sees it now and then.
        for (n in 9 until 200) { peer.part(1, n, listOf(byteArrayOf(1))); peer.file(1, 1_500) }
        assertThat(peer.answers().counts().last()).isEqualTo(200)
        assertThat(writes.get()).isAtMost(4)
        // At first there was nothing to be read, and since then it was here.
        assertThat(hub.notes.reads.get() - reads).isAtMost(1)
    }

    @Test fun `one who goes on with many by turns is told to wait after a while`() = test {
        val (hub, a) = together("Ann")
        val peer = caller(hub.way())
        for (id in 1L..7L) peer.file(id, 1_000)
        peer.answers()
        val reads = hub.notes.reads.get()
        val here = LongArray(8)
        var last = emptyList<Int>()
        repeat(60) {
            for (id in 1L..7L) peer.part(id, here[id.toInt()].toInt(), listOf(byteArrayOf(1)))
            last = peer.answers().counts()
            last.forEachIndexed { n, count -> if (count > 0) here[n + 1] = count.toLong() }
        }
        // The first of each is read as well, though there is nothing yet.
        assertThat(hub.notes.reads.get() - reads).isIn(Allowance.MOST_REOPENED..Allowance.MOST_REOPENED + 7)
        // Four are held open, and go on.
        assertThat(last.count { it == WalkieEngine.NOT_NOW }).isEqualTo(3)
        // Tomorrow it goes on, and in the meantime nobody else has noticed.
        a.type("quick")
        until { hub.texts() == listOf("quick") }
        hub.phone.ahead += 24 * HOUR
        val from = hub.engine.notes.notes.value.first { it.wire == "%016x".format(1) }.count
        peer.part(1, from, listOf(byteArrayOf(1)))
        assertThat(peer.answers().counts()).containsExactly(from + 1)
    }

    @Test fun `what is burned is burned once, however often they ask`() = test {
        val (hub, a) = together("Ann")
        val peer = caller(hub.way()); val other = caller(hub.way())
        peer.text(id(1)); peer.content(id(1), "regretted")
        until { a.reads().size == 1 }
        other.offered()
        peer.answers(); other.answers()
        val writes = hub.writes()
        repeat(300) { peer.say(FrameType.NOTE_BURN, id(1)) }
        assertThat(peer.answers().counts()).isEqualTo(List(300) { NoteBook.GONE })
        until { a.reads().isEmpty() && hub.reads().isEmpty() }
        // Somebody who never answers hears it once on each line. The rest are the one that is written down, and that Ann knows.
        assertThat(other.answers().count { it.type == FrameType.NOTE_BURN }).isEqualTo(1)
        assertThat(writes.get()).isAtMost(6)
    }

    @Test fun `burned and not written down it is not done, and asked again it is told to everybody`() = test {
        val (hub, a) = together("Ann")
        val peer = caller(hub.way())
        peer.text(id(1)); peer.content(id(1), "regretted")
        until { a.reads().size == 1 && hub.owed().size == 1 }
        peer.answers()
        hub.notes.refuses = { it.burned }
        peer.say(FrameType.NOTE_BURN, id(1))
        assertThat(peer.answers().counts()).containsExactly(WalkieEngine.NOT_NOW)
        assertThat(a.reads()).hasSize(1)
        hub.notes.refuses = { false }
        peer.say(FrameType.NOTE_BURN, id(1))
        assertThat(peer.answers().counts()).containsExactly(NoteBook.GONE)
        until { a.reads().isEmpty() }
    }

    @Test fun `a file does not become larger than it may be by being offered as something else`() = test {
        val hub = host(real = true)
        val peer = caller(hub.way())
        val most = (GROUP_FILE_MOST + NoteBook.PIECE - 1) / NoteBook.PIECE
        peer.file(1, 1_000)
        for (type in listOf(FrameType.NOTE_OFFER, FrameType.VIDEO_OFFER, FrameType.PHOTO_OFFER, FrameType.TEXT_OFFER, FrameType.FILE_OFFER)) peer.file(1, most + 1, type)
        assertThat(peer.answers().counts()).containsExactly(0, -1, -1, -1, -1, -1).inOrder()
        // Also where it was never written down how much there is: that phone had been full, and then died.
        hub.off()
        val link = hub.disk.saved.links.single().id
        hub.notes.about["ab".repeat(8)] = Note("ab".repeat(8), link, mine = false, at = 1, quality = Quality.STANDARD, kind = Kind.FILE, wire = "%016x".format(2))
        val book = NoteBook(hub.notes, Note.AS_POSTED) { 1 }.apply { load() }
        assertThat(book.of("ab".repeat(8))!!.total).isEqualTo(-1)
        assertThat(book.ended("ab".repeat(8), most)).isEqualTo(0)
    }

    // ---- how much one may say ----

    @Test fun `all limits of a day add up, and begin anew the next`() {
        var now = 5L
        val member = Allowance { now }; val host = Allowance(ofHost = true) { now }
        fun most(one: Allowance): Int { var n = 0; repeat(24 * 60) { while (one.mayBegin(0)) { one.begun(); n++ }; now += 59_999 }; return n }
        assertThat(most(member)).isEqualTo(Allowance.MOST_NOTES_A_DAY)
        now += HOUR
        assertThat(most(member)).isEqualTo(Allowance.MOST_NOTES_A_DAY)
        now += 48 * HOUR
        assertThat(most(host)).isEqualTo(Allowance.HOST_NOTES_A_DAY)
        now += 48 * HOUR
        for ((one, day) in listOf(member to Allowance.MOST_A_DAY, host to Allowance.HOST_A_DAY)) {
            assertThat(one.mayBegin(7)).isTrue()
            repeat(1_024) { one.came((day / 1_024).toInt()) }
            assertThat(one.mayBegin(0)).isFalse()
        }
        assertThat(member.mayBegin(Allowance.MOST_UNFINISHED)).isFalse()
    }

    @Test fun `a host cannot fill the phone of somebody who has joined`() = test {
        val hub = host()
        val a = hub.lets(Somebody("Ann", real = true))
        val (mal, bad) = a.hostedByHand()
        mal.say(trap())
        until { a.engine.begun(bad) }
        fun offer(n: Long, kind: Kind = Kind.TEXT, packets: Int = 1) = mal.say(GroupFrames.Offer("%016x".format(n), kind, packets, 0, 0, n, 1, "Mal", size = if (kind == Kind.FILE) 1L else 0, fileName = if (kind == Kind.FILE) "a" else "").frame()!!)
        // Larger than any that this app lets go round.
        offer(9_000, Kind.FILE, 5_000)
        assertThat(mal.answers().counts()).containsExactly(NoteBook.GONE)
        for (n in 1L..400L) { offer(n); mal.content(id(n), "$n") }
        val said = mal.answers().counts()
        assertThat(said.count { it == 1 }).isEqualTo(Allowance.HOST_A_MINUTE)
        assertThat(said.count { it == WalkieEngine.NOT_NOW }).isAtLeast(200)
        assertThat(a.reads(bad)).hasSize(Allowance.HOST_A_MINUTE)
        // Begun and never finished.
        a.phone.ahead += 60_000
        for (n in 1_001L..1_100L) offer(n)
        assertThat(mal.answers().counts().count { it == 0 }).isEqualTo(NoteBook.MOST_UNFINISHED)
        // Nothing is lost by it, and the other host has nothing to do with it.
        hub.type("elsewhere")
        until { a.texts() == listOf("elsewhere") }
    }

    @Test fun `a host who says without end how the group is has it written down now and then, and the last of it holds`() = test {
        val hub = host()
        val a = hub.lets(Somebody("Ann"))
        val (mal, bad) = a.hostedByHand()
        mal.say(trap())
        until { a.engine.begun(bad) }
        val writes = AtomicInteger()
        a.disk.wrote = { writes.incrementAndGet() }
        val people = listOf(GroupFrames.Person(1, "Mal", host = true), GroupFrames.Person(2, "Ann"))
        // Each with a name of its own, and with others who are said to have gone.
        for (n in 1..600) mal.say(GroupFrames.Group("Trap $n", 2, people, true, true, gone = (1..100).mapTo(HashSet()) { n * 100 + it }).frame()!!)
        mal.answers()
        assertThat(a.engine.underWay()).isLessThan(40)
        hub.type("elsewhere")
        until { a.texts() == listOf("elsewhere") }
        until { a.book.records.value.group(bad)!!.name == "Trap 600" }
        assertThat(writes.get()).isIn(2..35)
        val masked = a.book.records.value.group(bad)!!.masked
        assertThat(masked).hasSize(200)
        assertThat(masked).contains(600 * 100 + 100)
        // What is held back does not outlast the line.
        repeat(40) { mal.say(GroupFrames.Group("Other $it", 2, people, true, true).frame()!!) }
        mal.answers()
        a.hall.leave(bad, delete = false)
        delay(3_300)
        assertThat(a.book.records.value.group(bad)!!.state).isEqualTo(GroupRecord.State.OUT)
        assertThat(a.phone.logged.none { "Exception" in it }).isTrue()
    }

    @Test fun `of one person no more is in line for the loudspeaker than others can wait for`() {
        val turns = GroupTurns()
        val minute = 60_000L
        fun add(id: String, author: Int, group: String = "g", now: Long = 0, ms: Long = minute) = turns.add(id, group, 1, 0, true, now, author, ms)
        assertThat((1..6).map { add("mal $it", 2) }).containsExactly(true, true, true, true, false, false).inOrder()
        // The others are, and so are they in another group, or once theirs has been heard.
        assertThat(add("ann", 3)).isTrue()
        assertThat(add("elsewhere", 2, "h")).isTrue()
        fun next(now: Long) = turns.next(now, false, false, false, false)
        // They go on for as long as they like, and Ann is heard all the same.
        var now = 0L
        val heard = ArrayList<String>()
        while (now < 10 * minute) { val id = next(now) ?: break; heard += id; now += minute; turns.over(id); add("mal at $now", 2, now = now) }
        assertThat(heard.take(6)).contains("ann")
        // Many short ones count for what they last.
        assertThat((1..200).count { GroupTurns().let { _ -> add("short $it", 4, now = now, ms = 3_000) } }).isEqualTo(80)
    }

    @Test fun `a packet with more in it than sixty milliseconds is none of ours`() {
        for (q in Quality.entries) {
            val one = VoiceEncoder(q).encode(ShortArray(q.samples) { (it * 31 % 4_000).toShort() })
            assertThat(VoiceDecoder().decode(one)).hasLength(VoiceFormat.PLAY_RATE * Quality.PACKET_MS / 1000)
            // The same frame twice in one packet, by the first byte of it.
            if (one[0].toInt() and 3 == 0) assertThat(VoiceDecoder().decode(byteArrayOf((one[0].toInt() or 1).toByte()) + one.drop(1) + one.drop(1))).isNull()
        }
    }

    // ---- the host's phone with a lot to do ----

    @Test fun `what several are sent at different places is read once for each and not for every lot`() = test {
        val hub = host()
        val all = listOf("Ann", "Bob", "Cid").map { hub.lets(Somebody(it)) }.toMutableList()
        // Each has gone at another time, so each begins somewhere else.
        for ((n, one) in all.withIndex()) {
            one.off()
            hub.send(300_000 + n, Kind.FILE); hub.send(200_000 + n); hub.record(100); hub.speak("voice $n", 300); hub.type("text $n")
        }
        until { hub.engine.notes.notes.value.count { it.whole && it.seq != 0L } == 15 }
        val before = hub.notes.reads.get()
        for ((n, one) in all.withIndex()) all[n] = one.again().on()
        until { hub.owed().isEmpty() }
        // Fifteen, ten and five of them. Some hundred lots would have been read one by one.
        assertThat(hub.notes.reads.get() - before).isAtMost(30)
        assertThat(all.map { it.reads().size }).containsExactly(15, 15, 15)
        // And nothing of it is kept in memory once nobody is sent anything.
        fun <T> its(what: Class<WalkieEngine>.() -> T) = WalkieEngine::class.java.what()
        val left = hub.engine.onThread {
            its { getDeclaredMethod("tidy") }.apply { isAccessible = true }.invoke(hub.engine)
            (its { getDeclaredField("sounds") }.apply { isAccessible = true }.get(hub.engine) as Map<*, *>).size
        }
        assertThat(left).isEqualTo(0)
    }

    @Test fun `while something more urgent goes out only two lots are on their way, and then everybody gets theirs`() = test {
        val busy = java.util.concurrent.atomic.AtomicBoolean(true)
        val hub = Somebody("Sam", real = true, yieldTo = busy::get).on().also { it.group = it.hall.start("Hiking", "Sam")!!.id }
        val peers = List(5) { caller(hub.way()) }
        hub.send(500_000)
        val id = peers.map { bytes(it.offered().id) }.first()
        peers.forEach { it.has(id, 0) }
        delay(400)
        fun parts(it: Peer) = it.answers(it::any).filter { f -> f.type == FrameType.NOTE_PART }
        val got = peers.map(::parts)
        assertThat(got.count { it.isNotEmpty() }).isEqualTo(2)
        assertThat(got.maxOf { it.size }).isEqualTo(4)
        // One of the two has all of it, so it is somebody else's turn.
        peers[got.indexOfFirst { it.isNotEmpty() }].has(id, Int.MAX_VALUE)
        delay(400)
        val then = peers.map(::parts)
        assertThat(then.count { it.isNotEmpty() }).isEqualTo(1)
        // However often they ask they wait once.
        val waiting = peers.indices.filter { got[it].isEmpty() && then[it].isEmpty() }
        assertThat(waiting).hasSize(2)
        val under = hub.engine.underWay()
        repeat(100) { peers[waiting[0]].has(id, 0) }
        peers[waiting[0]].answers(peers[waiting[0]]::any)
        assertThat(hub.engine.underWay()).isAtMost(under + 1)
        busy.set(false)
        delay(400)
        for (n in waiting) assertThat(parts(peers[n]).size).isGreaterThan(4)
    }

    @Test fun `thousands that burn at once leave the lines alone`() = test {
        val (hub, a) = together("Ann")
        a.type("stays for now")
        listOf(hub, a).alike(1)
        a.off()
        for (n in 1L..800L) "%016x".format(n).let { a.notes.about[it] = Note(it, a.group, mine = false, at = 1, quality = Quality.STANDARD, count = 5, total = 5, heard = true, doneAt = 1, wire = it, author = 1, from = "Sam", seq = n, postedAt = a.phone.clock); a.notes.sound[it] = List(5) { byteArrayOf(1) } }
        val a2 = a.again().on()
        until { a2.there && a2.reads().size == 801 }
        // Each takes as long as on a phone, and all of them some two seconds.
        a2.notes.saved = { if (it.burned) Thread.sleep(2) }
        a2.phone.burnAfter = 1
        a2.engine.burnDue()
        var longest = 0L
        while (a2.engine.notes.notes.value.any { it.author == 1 }) {
            val from = System.nanoTime()
            a2.engine.onThread { }
            longest = maxOf(longest, (System.nanoTime() - from) / 1_000_000)
            delay(20)
        }
        assertThat(longest).isLessThan(1_000)
        assertThat(a2.notes.about.values.count { it.burned }).isEqualTo(800)
        assertThat(a2.there).isTrue()
    }

    @Test fun `whoever is struck from thousands of notes keeps nobody from looking one up`() {
        val disk = MemoryNotes()
        for (n in 1L..2_000L) "%016x".format(n).let { disk.about[it] = Note(it, "g", mine = true, at = n, quality = Quality.STANDARD, count = 5, total = 5, author = 1, seq = n, postedAt = 1, owed = if (n % 2 == 0L) setOf(2, 3) else setOf(2)) }
        val book = NoteBook(disk, Note.AS_POSTED) { 5_000 }.apply { load() }
        disk.saved = { Thread.sleep(0, 500_000) }
        val striking = thread { book.strike("g", 2) }
        var longest = 0L
        while (striking.isAlive) { val from = System.nanoTime(); book.of("%016x".format(1)); longest = maxOf(longest, System.nanoTime() - from); Thread.sleep(1) }
        assertThat(longest / 1_000_000).isLessThan(1_000)
        assertThat(book.notes.value.count { it.owed == setOf(3) }).isEqualTo(1_000)
        assertThat(book.notes.value.count { it.owed.isEmpty() && it.delivered }).isEqualTo(1_000)
    }

    @Test fun `while the notes are being opened one can be begun, and what goes meanwhile does not come back`() = test {
        val opening = CountDownLatch(1); val read = CountDownLatch(1)
        val disk = MemoryNotes()
        for (id in listOf("a", "b", "c")) { disk.about[id] = Note(id, if (id == "c") "gone" else "g", mine = false, at = 1, quality = Quality.STANDARD, count = 5, total = 5); disk.sound[id] = List(5) { byteArrayOf(1) } }
        val slow = object : NoteStore by disk { override fun load(): List<Note> = disk.load().also { read.countDown(); opening.await() } }
        val book = NoteBook(slow) { 1 }
        val scope = CoroutineScope(Dispatchers.IO)
        val loading = scope.async { book.load() }
        read.await()
        val mine = withTimeout(1_000) { scope.async { book.begin("g", Quality.STANDARD).also { id -> repeat(9) { book.append(id, byteArrayOf(2)) }; book.finish(id) } }.await() }
        assertThat(book.opened).isFalse()
        book.forget("b", "g")
        book.forgetAll("gone")
        opening.countDown()
        loading.await()
        assertThat(book.opened).isTrue()
        assertThat(book.notes.value.map { it.id }).containsExactly("a", mine)
        assertThat(disk.about.keys).containsExactly("a", mine)
    }

    @Test fun `whoever sees that the notes are open sees them as well`() {
        val disk = MemoryNotes()
        for (id in listOf("a", "b", "c")) disk.about[id] = Note(id, "g", mine = false, at = 1, quality = Quality.STANDARD, count = 5, total = 5)
        lateinit var book: NoteBook
        val early = AtomicInteger()
        // Asked while they are put in order for the list, which is before they are in it.
        book = NoteBook(disk, { a, b -> if (book.opened && book.notes.value.isEmpty()) early.incrementAndGet(); Note.AS_POSTED.compare(a, b) }) { 1 }
        book.load()
        assertThat(book.opened).isTrue()
        assertThat(book.notes.value).hasSize(3)
        assertThat(early.get()).isEqualTo(0)
    }

    @Test fun `whoever calls says when a line comes up and when it has dropped, and nothing of being turned down`() = test {
        suspend fun phone(lines: MutableList<String>) = Phone(made = { p ->
            val net = object : OnionNet by p.net { override fun lineTo(address: String) { lines += address } }
            WalkieEngine(net, p.store, p.notes, p.ear, p.faces, wallMs = { p.clock }, elapsedMs = p::elapsed, newBackoff = { Backoff(firstMs = 20, mostMs = 100) })
        }).also { it.engine.start() }
        val host = CopyOnWriteArrayList<String>(); val caller = CopyOnWriteArrayList<String>(); val stranger = CopyOnWriteArrayList<String>()
        val a = phone(host); val b = phone(caller); val c = phone(stranger)
        val way = a.invite()
        c.engine.join(Invite(way.address, Random(1).nextBytes(32), way.expiresAtMs), "First")
        until { c.net.dials >= 3 && c.only.status == LinkStatus.REFUSED }
        b.engine.join(way, "First")
        a.connected(); b.connected()
        until { b.store.saved.single().oldKey == null }
        assertThat(caller).containsExactly(way.address)
        b.net.cutEverything()
        until { caller.size == 3 }
        assertThat(caller.toSet()).containsExactly(way.address)
        assertThat(host + stranger).isEmpty()
    }

    @Test fun `what is on its way to its place is not shown at every piece`() {
        val book = NoteBook(MemoryNotes(), Note.AS_POSTED) { 1 }.apply { load() }
        fun grows(id: String, seq: Long): Int {
            book.incoming(id, "link", Quality.STANDARD, 1, heard = false, Kind.PHOTO, wire = "w$id", seq = seq, postedAt = seq)
            book.ended(id, 100)
            var shown = 0
            for (n in 0 until 99) { val before = book.notes.value; book.more(id, "link", n, listOf(byteArrayOf(1))); if (book.notes.value !== before) shown++ }
            assertThat(book.of(id)!!.count).isEqualTo(99)
            return shown
        }
        assertThat(grows("at the host's", 0)).isEqualTo(0)
        assertThat(grows("from the host", 7)).isAtLeast(10)
        // And whoever asks for all of them is given the very same as long as nothing has changed.
        val all = Notebooks(NoteBook(MemoryNotes()) { 1 }.apply { load(); file("ann", Kind.TEXT, "hello".toByteArray(), 0, 1) }, book, MutableStateFlow(GroupRecords(groups = listOf(GroupRecord("link", "Hiking", hosting = false)))))
        val now = all.notes.value
        assertThat(now).hasSize(3)
        assertThat(all.notes.value).isSameInstanceAs(now)
        book.heard("from the host"); book.forget("at the host's", "link")
        assertThat(all.notes.value).hasSize(2)
    }

    @Test fun `with nobody speaking the host's phone has nothing to show anew, and still sees who has fallen silent`() = test {
        val (hub, a) = together("Ann")
        val peer = caller(hub.way())
        peer.answers()
        val link = hub.disk.saved.links.first { it.number == 3 }.id
        fun state() = hub.engine.contacts.value.first { it.contact.id == link }
        delay(100)
        val before = hub.engine.contacts.value
        // Somebody whose phone answers, for two of its pings.
        val until = System.nanoTime() + 2_200_000_000
        while (System.nanoTime() < until) { peer.answers(); delay(50) }
        assertThat(hub.engine.contacts.value).isSameInstanceAs(before)
        assertThat(a.there).isTrue()
        // And now one that does not.
        withTimeout(3_000) { until { state().quiet } }
        peer.answers()
        withTimeout(1_000) { until { !state().quiet } }
    }

    @Test fun `a phone that stays full is asked more and more seldom, and at once when it has room again`() = test {
        val hub = host()
        val a = hub.lets(Somebody("Ann", askAgainMs = 50))
        hub.notes.room = false; hub.tidied()
        until { a.hall.now.value[a.group]?.full == true }
        val asked = CopyOnWriteArrayList<Long>()
        val from = System.nanoTime()
        a.phone.net.touched = { if (it == "written") asked += (System.nanoTime() - from) / 1_000_000 }
        a.type("waits")
        // Pings go out as well, one a second. Every fifty milliseconds would be fifty times.
        delay(2_500)
        assertThat(asked.size).isIn(5..14)
        hub.notes.room = true; hub.tidied()
        withTimeout(600) { until { hub.texts() == listOf("waits") } }
        // It begins with the shortest again.
        hub.notes.room = false
        val then = asked.size
        a.type("once more")
        delay(230)
        assertThat(asked.size - then).isAtLeast(3)
    }

    @Test fun `what is said again while it waits does not make the wait longer`() = test {
        val a = Somebody("Ann", askAgainMs = 400).on()
        val (mal, id) = a.hostedByHand()
        a.group = id
        mal.say(trap())
        until { a.there }
        // Seven times the button, and the host has no room for any of it in this minute.
        repeat(7) {
            a.speak("voice $it", 5)
            generateSequence { mal.any() }.first { f -> f.type == FrameType.VOICE_START }.let { f -> mal.has(f.body.copyOf(8), WalkieEngine.NOT_NOW) }
        }
        mal.answers(mal::any)
        val from = System.nanoTime()
        mal.first(FrameType.NOTE_OFFER)
        // It was the first time, and not the seventh.
        assertThat((System.nanoTime() - from) / 1_000_000).isLessThan(1_000)
    }

    @Test fun `once one is taken the others do not wait any longer`() = test {
        val a = Somebody("Ann", askAgainMs = 200).on()
        val (mal, id) = a.hostedByHand()
        a.group = id
        mal.say(trap())
        until { a.there }
        a.speak("early", 5)
        val early = mal.first(FrameType.VOICE_START).body.copyOf(8)
        mal.has(early, WalkieEngine.NOT_NOW)
        // In vain five times more, so the next pause is of three seconds.
        repeat(5) { mal.has(mal.first(FrameType.NOTE_OFFER).body.copyOf(8), WalkieEngine.NOT_NOW) }
        mal.answers(mal::any)
        a.speak("late", 5)
        mal.has(mal.first(FrameType.VOICE_START).body.copyOf(8), 5)
        val from = System.nanoTime()
        assertThat(mal.first(FrameType.NOTE_OFFER).body.copyOf(8)).isEqualTo(early)
        assertThat((System.nanoTime() - from) / 1_000_000).isLessThan(1_000)
    }

    // ---- everybody at once ----

    @Test fun `one who floods and one who never reads cost the other eight nothing`() = test {
        val hub = host(real = true)
        val others = listOf("Ann", "Bob", "Cid", "Dan", "Eve", "Fay", "Gus", "Hal").map { hub.lets(Somebody(it, real = true)) }
        suspend fun takes(what: String, by: Somebody): Long {
            val from = System.nanoTime()
            by.speak(what, 100); by.send(150_000)
            until { others.all { o -> o.voices().contains(what) } && others.minOf { o -> o.reads().size } == hub.reads().size }
            return (System.nanoTime() - from) / 1_000_000
        }
        takes("first", others[0])
        val alone = List(3) { takes("alone $it", others[it]) }.average()
        // The tenth place, by turns: somebody who asks for everything and takes nothing from the line, and does all that costs something.
        val peer = caller(hub.way())
        val note = hub.engine.notes.notes.value.first { it.kind == Kind.PHOTO }.id
        val random = Random(11)
        hub.send(900_000)
        val last = peer.offered().id
        val flood = thread {
            try {
                repeat(4_000) { n ->
                    when (random.nextInt(7)) {
                        0 -> peer.has(bytes(last), 0)
                        1 -> peer.has(bytes(note), 0)
                        2 -> peer.say(FrameType.NOTE_BURN, bytes(note))
                        3 -> peer.file(random.nextLong(9), 1_500)
                        4 -> peer.part(random.nextLong(9), random.nextInt(4), listOf(byteArrayOf(1)))
                        5 -> { peer.start(n.toLong()); peer.say(FrameType.VOICE, ByteArray(9)) }
                        else -> peer.say(GroupFrames.Hello("Mal", false).frame()!!)
                    }
                }
            } catch (_: java.io.IOException) { }
        }
        val beside = List(3) { takes("beside $it", others[3 + it]) }.average()
        flood.interrupt()
        assertWithMessage("alone $alone ms").that(beside).isLessThan(alone * 4 + 1_500)
        // Nobody was cut off for it.
        assertThat(others.map { it.phone.net.dials }.toSet()).containsExactly(1)
        assertThat(others.all { it.there }).isTrue()
    }

    @Test fun `when the host is back the others do not all call in the same moment, and everybody gets what is there`() = runBlocking { withTimeout(45_000) {
        val hub = host(real = true)
        val others = List(9) { hub.lets(Somebody("Ann $it", real = true)) }
        hub.type("before")
        (listOf(hub) + others).alike(1)
        val called = CopyOnWriteArrayList<Long>()
        val from = System.nanoTime()
        hub.off()
        others.drop(1).forEach { it.phone.net.touched = { what -> if (what == "called") called += (System.nanoTime() - from) / 1_000_000 } }
        // While nobody is there they go on speaking.
        others.forEach { it.type("by ${it.name}") }
        val back = hub.again(real = true).on()
        // Whoever opens the app does not wait for any of this.
        until { others[0].engine.contacts.value.single().status == LinkStatus.RETRYING }
        others[0].engine.hurry()
        withTimeout(3_000) { until { others[0].there } }
        (listOf(back) + others).alike(10)
        val first = called.take(8)
        assertWithMessage("$called").that(first).hasSize(8)
        assertWithMessage("$called").that(first.max() - first.min()).isGreaterThan(2_000)
        assertWithMessage("$called").that(first.max()).isLessThan(14_000)
        assertThat(back.now.present).hasSize(10)
    } }
}
