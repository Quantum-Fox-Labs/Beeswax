package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import dev.quantumfox.walkie.audio.VoiceEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.lang.reflect.InvocationTargetException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.sin
import kotlin.random.Random

/**
 * Up to nine made-up members on this laptop, in a group that a real phone hosts, over real Tor. It is no test but a tool, and
 * skipped unless BEESWAX_LOAD_DIR names a folder; see [Load] for what it does there. BEESWAX_LOAD_SOCKS is the port of a Tor's
 * SOCKS proxy on 127.0.0.1, and BEESWAX_LOAD_CONTROL that of its control port, one that asks for no password: without it members come
 * back later than phones would, see [Load]. Gradle does not know of any of them, so it has to be told to run this again:
 *
 *     BEESWAX_LOAD_DIR=C:/some/new/folder BEESWAX_LOAD_SOCKS=9050 BEESWAX_LOAD_CONTROL=9051 ./gradlew :walkie:testDebugUnitTest --rerun --tests '*GroupLoadTest.members*' --console=plain
 */
class GroupLoadTest : GroupPhonesTest() {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `members on this laptop join a real host over Tor and do as they are told`() {
        val dir = System.getenv("BEESWAX_LOAD_DIR").orEmpty()
        assumeTrue("Only a tool", dir.isNotEmpty())
        fun port(name: String) = System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }?.let { requireNotNull(it.toIntOrNull()?.takeIf { n -> n in 1..65_535 }) { "$name is not a port" } }
        val socks = requireNotNull(port("BEESWAX_LOAD_SOCKS")) { "BEESWAX_LOAD_SOCKS is needed" }
        runBlocking { Load(File(dir), socks, port("BEESWAX_LOAD_CONTROL")).run() }
    }

    @Test fun `the tool for load says who had what and when`() = test {
        val hub = host(real = true)
        val links = List(3) { hub.way().encodeForGroup() }
        val address = Invite.parseForGroup(links[0])!!.address
        until { directory[address] != null }
        val proxy = TinySocks()
        val dir = folder.newFolder()
        val control = TinyControl()
        val load = Load(dir, proxy.port, control.port, settleMs = 100)
        fun tell(line: String) = File(dir, "commands.txt").appendText(line + "\n")
        fun lines() = File(dir, "log.txt").takeIf { it.exists() }?.readText()?.lines().orEmpty().filter { it.isNotEmpty() }
        /** What the one line about it says, by its names. */
        fun sums(what: String) = lines().map { it.split(" ").drop(2) }.filter { it[0] == "SUM" && what in it }
            .map { words -> words.filter { "=" in it }.associate { it.substringBefore("=") to it.substringAfter("=") } }
        coroutineScope {
            val running = launch(Dispatchers.Default) { load.run() }
            listOf("Ann", "Bob", "Cid").forEachIndexed { n, name -> tell("join $name ${links[n]}") }
            until { lines().count { " in as number " in it } == 3 }
            tell("talk Ann 0.6"); tell("text Bob hello there"); tell("file Cid 50000"); tell("video Bob 1 30000"); tell("photo Ann 5000")
            hub.type("from the phone")
            until { lines().count { " SUM " in it } == 6 }

            for ((what, by) in listOf("voice" to "Ann", "text" to "Bob", "file" to "Cid", "video" to "Bob", "photo" to "Ann", "text" to "host")) {
                val sum = sums(what).single { it["by"] == by }
                val others = if (by == "host") 3 else 2
                assertThat(sum["have"]).isEqualTo("$others")
                assertThat(sum["of"]).isEqualTo("$others")
                assertThat(sum["missing"]).isEqualTo("0")
                if (by != "host") assertThat(sum["told"]!!.toLong()).isAtLeast(0)
                val times = listOf("first", "middle", "last").map { sum[it]!!.substringBefore("(").toLong() }
                assertThat(times).isInOrder()
                assertThat(times.first()).isAtLeast(0)
            }
            // Ten packets of what the app really sends.
            assertThat(sums("voice").single()["bytes"]).isEqualTo("1200")
            assertThat(sums("voice").single()["length"]).isEqualTo("600")
            assertThat(sums("video").single()["length"]).isEqualTo("1000")
            assertThat(sums("file").single()["bytes"]).isEqualTo("50000")
            assertThat(lines().single { "video" in it && "meanwhile" in it }).contains("went out meanwhile")
            // The phone that hosts has them as they were sent, and knows whose they are.
            until { hub.reads().size == 6 }
            assertThat(hub.texts()).containsExactly("hello there", "from the phone")

            // The host goes and comes back, and one of them was away on purpose.
            tell("drop Cid")
            until { lines().any { "Cid is off" in it } }
            hub.off()
            until { lines().count { "line lost" in it } == 2 }
            hub.on()
            until { directory[address] != null }
            // As if the app were opened. Otherwise it would be up to twelve seconds.
            until { load.hurry(); lines().any { " BACK " in it } }
            assertThat(lines().single { " BACK " in it }).contains("lost=2 of=2 ")
            tell("back Cid")
            until { lines().any { "Cid is back" in it } }
            tell("leave Cid"); tell("quiet 0.002"); tell("nonsense ${links[0]}")
            until { lines().any { "Cid has left" in it } && lines().any { "quiet is over" in it } }
            tell("stop")
            running.join()
        }
        assertThat(lines().last()).contains("stopped")
        assertThat(lines().single { " TOTAL voice " in it }).contains("notes=1 whole=1 missing=0")
        val bytes = Regex("TOTAL bytes out=(\\d+) in=(\\d+)").find(lines().single { "TOTAL bytes" in it })!!.groupValues.drop(1).map { it.toLong() }
        // What was sent once, and what two of them got of it.
        assertThat(bytes[0]).isIn(86_000L..150_000L)
        assertThat(bytes[1]).isIn(172_000L..300_000L)
        lines().forEach { assertThat(it).matches("\\d+ \\d\\d:\\d\\d:\\d\\d\\.\\d{3} .+") }
        val all = lines().joinToString("\n")
        for (secret in (links.map { it.substringAfter("group/") } + address).flatMap { it.windowed(8, 4) } + "hello") assertThat(all).doesNotContain(secret)
        assertThat(all).doesNotContain("DAMAGED")
        // Their lines had dropped, so it was looked up again, and not once for each of them.
        assertThat(control.told).containsExactly("AUTHENTICATE", "SIGNAL NEWNYM").inOrder()
        // Each of them by ways of their own.
        assertThat(proxy.users.map { it.substringBefore("/") }.toSet()).hasSize(3)
        assertThat(proxy.asked).containsExactly("$address:7070")
    }

    /** Does as it is told, as the control port of a Tor would. */
    private inner class TinyControl {
        val told = CopyOnWriteArrayList<String>()
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { sockets += it }
        val port = server.localPort
        init { thread(isDaemon = true) { runCatching { while (true) server.accept().use { s -> s.getInputStream().bufferedReader().forEachLine { told += it; s.getOutputStream().write("250 OK\r\n".toByteArray()) } } } } }
    }

    /** Leads to whoever has published an address on this laptop, as a Tor would. */
    private inner class TinySocks {
        val users: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val asked: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { sockets += it }
        val port = server.localPort
        init { thread(isDaemon = true) { runCatching { while (true) server.accept().let { s -> sockets += s; thread(isDaemon = true) { s.use { runCatching { serve(s) } } } } } } }

        private fun serve(s: Socket) {
            val input = DataInputStream(s.getInputStream())
            val out = s.getOutputStream()
            fun some() = ByteArray(input.readUnsignedByte()).also(input::readFully)
            check(input.readByte().toInt() == 5 && 2 in some()); out.write(byteArrayOf(5, 2))
            input.readByte(); users += String(some()); some(); out.write(byteArrayOf(1, 0))
            input.readFully(ByteArray(3))
            check(input.readByte().toInt() == 3)
            val name = String(some())
            asked += "$name:${input.readUnsignedShort()}"
            val there = directory[name] ?: return out.write(byteArrayOf(5, 0xF0.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
            Socket("127.0.0.1", there).use { host ->
                out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                val back = thread(isDaemon = true) { runCatching { host.getInputStream().copyTo(out) }; s.close() }
                runCatching { input.copyTo(host.getOutputStream()) }
                host.close()
                back.join()
            }
        }
    }
}

/**
 * Does what is appended to commands.txt in [dir], line by line, and appends what happens to log.txt there: milliseconds
 * since the start, the time of day, and what it is. Never a link, an address or a key, and of a text only its length.
 *
 *     join NAME LINK                a new member, by a one-time link
 *     talk NAME SECONDS             text NAME words      photo NAME BYTES      file NAME BYTES
 *     video NAME SECONDS BYTES      filmed in that time, and sent meanwhile where the app would
 *     drop NAME     back NAME       off, and on again     leave NAME           for good
 *     quiet MINUTES                 marks both ends       who                  how each is just now
 *     stop
 *
 * With a [controlPort] the Tor here looks addresses up afresh whenever theirs would.
 *
 * Everybody has an engine, a hall and a book of their own, as the app makes them. What was said is known by the number the
 * host gives it, which is the same on every phone, and until there is one by what is in it.
 */
private class Load(
    private val dir: File, private val socksPort: Int, private val controlPort: Int? = null,
    /**
     * How long after the first line was lost the others may take to notice. The engine for groups calls one dead when nothing was
     * heard for 70 s, looks every 20 s, and what was heard last can be 20 s older on one line than on another.
     */
    private val settleMs: Long = 110_000,
    private val mostMs: Long = 3 * 60 * 60_000L,
    /** Then the one line about a note is written, whoever is still without it. */
    private val longEnoughMs: Long = 10 * 60_000L,
) {
    private val startNs = System.nanoTime()
    private val startWall = System.currentTimeMillis()
    /** Milliseconds since the start. The same for all of them. */
    private fun now() = (System.nanoTime() - startNs) / 1_000_000
    private fun wall() = startWall + now()
    private val out = File(dir.also { it.mkdirs() }, "log.txt")
    private val usedBefore = out.exists()
    private val log = FileOutputStream(out, true)

    private var closed = false

    /** From any thread. One that comes too late has nowhere to go. */
    private fun say(what: String) = synchronized(log) {
        if (closed) return@synchronized
        val at = now()
        log.write("$at ${"%tT.%<tL".format(Instant.ofEpochMilli(startWall + at).atZone(ZoneId.systemDefault()))} $what\n".toByteArray())
        log.flush()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val members = LinkedHashMap<String, Member>()
    private val everybody = CopyOnWriteArrayList<Member>()
    private val tally = Tally()

    // ---- one of them ----

    private inner class Member(val name: String, val room: String) {
        // Changed by the tally only.
        var asked = 0L
        var line = false
        var begun = false
        var inAt: Long? = null
        var off = false
        var left = false
        var number = 0

        val bytesOut = AtomicLong()
        val bytesIn = AtomicLong()
        val calls = AtomicInteger()
        /** The way out on which the host was first heard most recently: that of the next line to come up. */
        @Volatile var answered: Counted? = null
        /** That of the line there is, or was. The tally's as well. */
        var road: Counted? = null
        /** Nobody speaks and films at once. */
        val hands = Mutex()

        @Volatile var group = ""
        private val book = GroupBook(GroupPhonesTest.Disk(), ::wall)
        val hall = GroupHall(book, ::wall, ::now, { say("$name: $it") })
        private val house = object : House by hall {
            override fun lineUp(link: Contact): Frame? { tally.up(this@Member); return hall.lineUp(link) }
            override fun lineDown(link: Contact) { hall.lineDown(link); tally.down(this@Member) }
            override fun frame(link: Contact, frame: Frame) {
                hall.frame(link, frame)
                if (engine.begun(link.id)) tally.inside(this@Member, book.records.value.group(link.id)?.myNumber ?: 0)
            }
            override fun whole(note: Note) {
                hall.whole(note)
                // As if it had been played.
                if (note.kind == Kind.VOICE) { engine.notes.heard(note.id); engine.notes.finished(note.id) }
            }
        }
        val engine: WalkieEngine = groupEngine(
            Road(this), book.links, Kept(this), MemoryPictures(), house, ::wall, ::now,
            burnAfterMs = { 0 }, inUse = { false }, yieldTo = { false }, log = { say("$name: $it") },
        ).also { hall.engine = it }

        /** Until its only link is gone, for whatever reason. */
        suspend fun watch() {
            var status: LinkStatus? = null
            var had = false
            engine.contacts.collect { all ->
                val link = all.singleOrNull()
                if (link != null) had = true
                if (link?.status != status && link?.status == LinkStatus.REFUSED) say("$name is turned away by the host")
                status = link?.status
                if (had && link == null) {
                    tally.over(this)
                    // The last word may still have to get out.
                    delay(6_000)
                    engine.stop()
                }
            }
        }
    }

    /**
     * Has the Tor here look addresses up afresh when the app on one of their phones would have its own do so. Left to itself it goes by
     * what it knows of a phone that has started anew since, and once it has asked all six directories in vain it does not ask again for a quarter of
     * an hour. They share one Tor, and each time spoils the calls of all that are on their way, so what one of them has just had done does for the others.
     */
    private inner class Afresh(private val port: Int) {
        private var lastAt = -SPARED_MS
        @Synchronized fun look() {
            if (now() - lastAt < SPARED_MS) return
            lastAt = now()
            try {
                Socket(InetAddress.getByName("127.0.0.1"), port).use { s ->
                    s.soTimeout = 5_000
                    val answers = s.getInputStream().bufferedReader()
                    for (what in listOf("AUTHENTICATE", "SIGNAL NEWNYM")) {
                        s.getOutputStream().write("$what\r\n".toByteArray())
                        if (answers.readLine()?.startsWith("250") != true) return say("the control port refuses $what")
                    }
                }
                say("the Tor here looks addresses up afresh")
            } catch (e: IOException) { say("the control port does not answer: ${e.javaClass.simpleName}") }
        }
    }
    private val afresh = controlPort?.let { Afresh(it) }

    /** Out through the SOCKS proxy with the app's own code for it. Nobody calls here. */
    private inner class Road(private val who: Member) : OnionNet {
        /** When to do so, as in the app, where the host of a group is one that is waited for with patience. */
        private val lookups = Lookups(::now, { true }) { afresh?.look() }
        override val online = MutableStateFlow<Int?>(1)
        override val moves = MutableStateFlow(0)
        override suspend fun publish(key: String?, localPort: Int): OnionNet.Published = throw IOException("Nobody is hosted here")
        override suspend fun unpublish(address: String) = Unit
        override fun dial(address: String, isolation: String, where: OnionNet.Where, opened: (Socket) -> Unit): Socket {
            val from = now()
            var answered = false
            who.calls.incrementAndGet()
            lookups.begin(address, where)
            try {
                val socket = connect(socksPort, address, isolation, opened)
                answered = true
                say("${who.name}: call answered after ${now() - from} ms")
                return Counted(socket, who)
            } catch (e: IOException) {
                // Only what Socks5 says itself, which has no address in it.
                val why = e.message?.takeIf { it.startsWith("Tor could not connect") || it.contains("SOCKS") } ?: e.javaClass.simpleName
                say("${who.name}: call given up after ${now() - from} ms: $why")
                throw e
            } finally {
                lookups.ended(address, answered)
            }
        }
        override fun lineTo(address: String) = lookups.lineTo(address)
    }

    private inner class Counted(private val socket: Socket, private val who: Member) : Socket() {
        /** When the host was last heard on it. 0: never. */
        @Volatile var heardAt = 0L
            private set
        override fun getInputStream(): InputStream = object : InputStream() {
            private val from = socket.getInputStream()
            override fun read(): Int = from.read().also { if (it >= 0) came(1) }
            override fun read(b: ByteArray, off: Int, len: Int): Int = from.read(b, off, len).also { if (it > 0) came(it) }
            private fun came(n: Int) {
                who.bytesIn.addAndGet(n.toLong())
                if (heardAt == 0L) who.answered = this@Counted
                heardAt = now()
            }
        }
        override fun getOutputStream(): OutputStream = object : OutputStream() {
            private val to = socket.getOutputStream()
            override fun write(b: Int) { to.write(b); who.bytesOut.incrementAndGet() }
            override fun write(b: ByteArray, off: Int, len: Int) { to.write(b, off, len); who.bytesOut.addAndGet(len.toLong()) }
            override fun flush() = to.flush()
        }
        override fun setSoTimeout(timeout: Int) { socket.soTimeout = timeout }
        override fun getSoTimeout(): Int = socket.soTimeout
        override fun isClosed() = socket.isClosed
        override fun close() = socket.close()
    }

    /** The notes of one of them. Of what has arrived the sound is let go, or a few hours of it would not fit in here nine times. */
    private inner class Kept(private val who: Member) : NoteStore {
        private val about = ConcurrentHashMap<String, Note>()
        private val sound = ConcurrentHashMap<String, List<ByteArray>>()
        override fun load() = about.values.toList()
        override fun audio(id: String) = sound[id].orEmpty()
        override fun saveAudio(id: String, packets: List<ByteArray>, lasting: Boolean): Boolean { sound[id] = packets.toList(); return true }
        override fun saveNote(note: Note, lasting: Boolean): Boolean {
            about[note.id] = note
            if (!note.burned) tally.saved(who, note, sound[note.id].orEmpty())
            if (if (note.mine) note.delivered else note.whole && note.seq != 0L) sound.remove(note.id)
            return true
        }
        override fun deleteAudio(id: String) { sound.remove(id) }
        override fun delete(id: String) { deleteAudio(id); about.remove(id); tally.gone(id) }
        override fun hasRoom() = true
    }

    // ---- who had what and when ----

    /** One note, on all phones. */
    private class Sent(val id: Int, val room: String, val kind: Kind, val by: Member?, val author: String) {
        var seq = 0L
        var bytes = 0
        var lengthMs = 0L
        var mark = ""
        /** Let go, or sent. Of one from another phone: when the host passed it on, by its word. */
        var at: Long? = null
        var told: Long? = null
        /** Who is to get it. */
        var due = emptySet<Member>()
        val have = LinkedHashMap<Member, Long>()
        var summed = false
        val whole get() = have.keys.containsAll(due.filter { !it.left }) && (told != null || by == null)
        val missing get() = due.filter { it !in have && !it.left }
        fun times() = have.values.map { (it - (at ?: it)).coerceAtLeast(0) }.sorted()
        override fun toString() = "$author's ${kind.name.lowercase()} #$id"
    }

    /** From the first line that is lost until everybody is back. */
    private class Outage(var from: Long, val of: Int) { val lost = LinkedHashMap<Member, Lost>() }
    private class Lost(val at: Long, val heardAt: Long) { var back: Long? = null }

    /** Told from all threads, some of which hold a book of notes, so it asks nobody anything. */
    private inner class Tally {
        private val all = ArrayList<Sent>()
        private val own = HashMap<String, Sent>()
        private val outages = HashMap<String, Outage>()
        private var count = 0

        private fun there(room: String) = everybody.filter { it.room == room && it.inAt != null && !it.left }

        // Lines.

        @Synchronized fun asks(m: Member) { m.asked = now(); m.off = false }
        @Synchronized fun up(m: Member) {
            val heardAt = m.road?.heardAt ?: now()
            m.road = m.answered
            m.begun = false
            if (!m.line) {
                m.line = true
                return say("${m.name} line up" + if (m.inAt == null) ", ${now() - m.asked} ms after the join" else "")
            }
            say("${m.name} has a new line in the place of the old one, ${now() - heardAt} ms after anything was last heard on that")
            // The host was gone, and is back before the old line counted as dead. Otherwise it only had them call again.
            if (now() - heardAt >= SILENT_MS) lost(m, heardAt, heardAt)
        }
        @Synchronized fun inside(m: Member, number: Int) {
            if (m.begun) return
            m.begun = true
            m.number = number
            val first = m.inAt == null
            if (first) { m.inAt = now(); say("${m.name} in as number $number, ${now() - m.asked} ms after the join") }
            val lost = outages[m.room]?.lost?.get(m)?.takeIf { it.back == null }
            if (lost != null) { lost.back = now(); say("${m.name} is back, ${now() - lost.at} ms after its line was lost and ${now() - lost.heardAt} ms after anything was last heard on it") }
            else if (!first && m.asked > 0) say("${m.name} is back, ${now() - m.asked} ms after it was switched on")
            m.asked = 0
        }
        @Synchronized fun down(m: Member) {
            m.line = false
            m.begun = false
            if (m.off || m.left) return say("${m.name} line down, as told")
            val heardAt = m.road?.heardAt ?: now()
            say("${m.name} line lost, ${now() - heardAt} ms after anything was last heard on it")
            lost(m, now(), heardAt)
        }
        private fun lost(m: Member, at: Long, heardAt: Long) {
            if (m.inAt == null) return
            val outage = outages.getOrPut(m.room) { Outage(at, there(m.room).count { !it.off }) }
            outage.from = minOf(outage.from, at)
            // Lost once more before all are back, it counts from the first time.
            outage.lost.getOrPut(m) { Lost(at, heardAt) }.back = null
        }
        @Synchronized fun off(m: Member) { m.off = true; outages[m.room]?.lost?.remove(m) }
        @Synchronized fun leaves(m: Member) {
            if (m.left) return
            m.left = true
            outages[m.room]?.lost?.remove(m)
            all.forEach(::look)
        }
        /** Its link is no longer there. */
        @Synchronized fun over(m: Member) {
            say(if (m.left && m.inAt == null) "${m.name} has left, and had never been in" else if (m.left) "${m.name} has left, and the host knows since ${now() - m.asked} ms after that was said" else "${m.name} has been put out, or the group has ended")
            leaves(m)
        }

        // Notes.

        @Synchronized fun saved(m: Member, note: Note, sound: List<ByteArray>) {
            if (note.mine) ofTheirOwn(m, note, sound) else if (note.seq != 0L) ofAnother(m, note, sound)
        }

        private fun ofTheirOwn(m: Member, note: Note, sound: List<ByteArray>) {
            val sent = own.getOrPut(note.id) {
                Sent(++count, m.room, note.kind, m, m.name).also {
                    all += it
                    // Whoever joins while somebody speaks does not get it.
                    it.due = there(m.room).toSet() - m
                    if (note.total < 0) say("$it begun")
                }
            }
            if (sent.at == null && note.total >= 0) {
                sent.at = now()
                if (note.kind != Kind.VOICE) sent.due = there(m.room).toSet() - m
                measure(sent, note, sound)
                say("$sent ${if (note.kind == Kind.VOICE || note.video) "let go" else "sent"}: ${sent.bytes} bytes, ${sent.lengthMs} ms long, for ${sent.due.size} others" + if (m.line) "" else ", without a line")
            }
            if (sent.told == null && (note.delivered || note.seq != 0L)) { sent.told = now(); say("$sent is with the host, as ${m.name} hears after ${now() - (sent.at ?: now())} ms") }
            if (note.seq != 0L && sent.seq == 0L && all.none { it.room == m.room && it.seq == note.seq }) sent.seq = note.seq
            look(sent)
        }

        private fun ofAnother(m: Member, note: Note, sound: List<ByteArray>) {
            val mark = if (note.whole && sound.isNotEmpty()) mark(sound) else ""
            var sent = all.firstOrNull { it.room == m.room && it.seq == note.seq }
            val author = everybody.lastOrNull { it.room == m.room && it.number == note.author }
            if (sent == null && author != null) {
                // Its author has not heard its number yet. There may be several, so they are told apart by what is in them.
                if (!note.whole) return
                val open = all.filter { it.by === author && it.seq == 0L && it.at != null && it.kind == note.kind }
                sent = (open.firstOrNull { it.mark == mark } ?: open.firstOrNull())?.also { it.seq = note.seq }
            }
            val posted = note.postedAt - startWall
            if (sent == null) {
                val since = if (note.kind == Kind.VOICE) note.at - startWall else posted
                sent = Sent(++count, m.room, note.kind, null, if (note.author == GroupBook.HOST) "host" else "number-${note.author}").also {
                    it.seq = note.seq
                    it.due = there(m.room).filterTo(HashSet()) { one -> one.inAt!! <= since }
                    all += it
                }
            }
            // By the host's word, and that takes a while to get here, so the earliest is the best.
            if (sent.by == null) sent.at = minOf(sent.at ?: posted, posted)
            if (!note.whole || m in sent.have) return
            if (sent.mark.isEmpty()) measure(sent, note, sound)
            sent.have[m] = now()
            say("${m.name} has $sent whole, ${now() - sent.at!!} ms after ${if (sent.by == null) "the host passed it on" else "that"}" + (if (sent.summed) ", late" else "") + if (mark != sent.mark) ", DAMAGED" else "")
            look(sent)
        }

        private fun measure(sent: Sent, note: Note, sound: List<ByteArray>) {
            sent.bytes = sound.sumOf { it.size }
            sent.lengthMs = note.durationMs
            sent.mark = mark(sound)
        }
        private fun mark(sound: List<ByteArray>) = MessageDigest.getInstance("SHA-256").also { d -> sound.forEach(d::update) }.digest().joinToString("") { "%02x".format(it) }

        /** Deleted. A button only brushed is no note. */
        @Synchronized fun gone(id: String) { own[id]?.takeIf { it.at == null }?.let { all -= it; own -= id; say("$it was too short, or cut off, and is not kept") } }

        private fun look(sent: Sent) { if (!sent.summed && sent.at != null && sent.whole) sum(sent) }

        private fun sum(sent: Sent) {
            sent.summed = true
            val first = sent.have.minByOrNull { it.value }?.key
            val last = sent.have.maxByOrNull { it.value }?.key
            val times = sent.times()
            fun Long?.or() = this?.toString() ?: "-"
            say(
                "SUM #${sent.id} ${sent.kind.name.lowercase()} bytes=${sent.bytes} length=${sent.lengthMs} by=${sent.author} told=${sent.told?.let { it - sent.at!! }.or()} " +
                    "first=${times.firstOrNull().or()}${first?.let { "(${it.name})" }.orEmpty()} middle=${times.middle().or()} last=${times.lastOrNull().or()}${last?.let { "(${it.name})" }.orEmpty()} " +
                    "have=${sent.have.size} of=${sent.have.size + sent.missing.size} missing=${sent.missing.size}" + if (sent.missing.isEmpty()) "" else " without=" + sent.missing.joinToString(",") { it.name },
            )
        }

        /** Now and then. */
        @Synchronized fun tick() {
            all.filter { !it.summed && now() - (it.at ?: now()) >= longEnoughMs }.forEach(::sum)
            for ((room, outage) in outages.entries.toList()) {
                if (outage.lost.values.any { it.back == null } || outage.lost.isNotEmpty() && now() - outage.from < settleMs) continue
                outages -= room
                if (outage.lost.isNotEmpty()) back(outage)
            }
        }

        private fun back(outage: Outage) {
            val back = outage.lost.entries.filter { it.value.back != null }.sortedBy { it.value.back!! - it.value.at }
            val times = back.map { it.value.back!! - it.value.at }
            val heard = back.map { it.value.back!! - it.value.heardAt }.sorted()
            say(
                "BACK lost=${outage.lost.size} of=${outage.of} back=${back.size}" + (if (back.isEmpty()) "" else
                    " first=${times.first()}(${back.first().key.name}) middle=${times.middle()} last=${times.last()}(${back.last().key.name})" +
                        " sinceHeard=${heard.first()}/${heard.middle()}/${heard.last()} sinceFirstLost=${back.maxOf { it.value.back!! } - outage.from}") +
                    if (back.size == outage.lost.size) "" else " without=" + outage.lost.filter { it.value.back == null }.keys.joinToString(",") { it.name },
            )
        }

        @Synchronized fun who() {
            val named = everybody.filter { !it.left }
            say("WHO there are ${named.size}, in ${Runtime.getRuntime().run { "${(totalMemory() - freeMemory()) shr 20} of ${maxMemory() shr 20}" }} MB")
            named.forEach { m ->
                val waits = all.count { it.by === m && it.at != null && it.told == null }
                say("WHO ${m.name} number=${m.number} ${if (m.off) "off" else if (m.begun) "in" else if (m.line) "line" else "no-line"} calls=${m.calls} out=${m.bytesOut} in=${m.bytesIn} waiting=$waits missing=${all.count { m in it.missing && it.at != null }}")
            }
        }

        /** Before they are all turned off, and it no longer matters who is not back. */
        @Synchronized fun lastOutages() {
            outages.values.filter { it.lost.isNotEmpty() }.forEach(::back)
            outages.clear()
        }

        @Synchronized fun last() {
            all.filter { !it.summed && it.at != null }.forEach(::sum)
            for ((kind, some) in all.filter { it.at != null }.groupBy { it.kind }) {
                fun list(name: String, times: List<Long>) = " $name=${if (times.isEmpty()) "-" else times.sorted().let { "${it.middle()}/${it.last()}" }}"
                say(
                    "TOTAL ${kind.name.lowercase()} notes=${some.size} whole=${some.count { it.whole }} missing=${some.sumOf { it.missing.size }}" +
                        list("told", some.mapNotNull { s -> s.told?.let { it - s.at!! } }) + list("first", some.mapNotNull { it.times().firstOrNull() }) +
                        list("middle", some.mapNotNull { it.times().middle() }) + list("last", some.mapNotNull { it.times().lastOrNull() }) + " (middle/worst)",
                )
            }
        }
    }

    // ---- what they are told ----

    /** Until it is told to stop, or for [mostMs]. */
    suspend fun run() {
        val commands = File(dir, "commands.txt")
        var at = 0L
        if (usedBefore) { at = commands.length(); say("this folder was used before: the ${commands.takeIf { it.exists() }?.readLines()?.size ?: 0} commands in it are passed over") }
        say("started; a voice is ${voice[0].size} bytes for every ${Quality.PACKET_MS} ms")
        if (controlPort == null) say("without a control port: after the host was gone, members may take up to a quarter of an hour longer to come back than phones would")
        val rest = ByteArrayOutputStream()
        var roundAt = now()
        try {
            while (now() < mostMs) {
                if (now() - roundAt > STOOD_STILL_MS) say("everything here stood still for up to ${now() - roundAt} ms: times around it are not to be trusted")
                roundAt = now()
                val length = commands.length()
                if (length < at && commands.exists()) { say("commands.txt was written anew, and is read from its start"); at = 0; rest.reset() }
                if (length > at) {
                    // Whoever writes it may keep others out for a moment.
                    val more = try { RandomAccessFile(commands, "r").use { f -> f.seek(at); ByteArray((length - at).toInt()).also(f::readFully) } } catch (_: IOException) { ByteArray(0) }
                    at += more.size
                    for (b in more) {
                        if (b != '\n'.code.toByte()) { rest.write(b.toInt()); continue }
                        val line = rest.toString("UTF-8").removePrefix("\uFEFF").trim()
                        rest.reset()
                        if (line == "stop") return
                        if (line.isNotEmpty()) obey(line)
                    }
                }
                tally.tick()
                delay(200)
            }
            say("that is as long as this runs")
        } finally {
            stop()
        }
    }

    private suspend fun stop() = withContext(NonCancellable) {
        say("stopping")
        withTimeoutOrNull(STOP_MS) { scope.coroutineContext.job.cancelAndJoin() } ?: say("not everything that was begun came to an end")
        tally.lastOutages()
        // Also one that is off: it may have been about to go when this ended.
        coroutineScope { for (m in everybody) launch(Dispatchers.Default) { tally.off(m); withTimeoutOrNull(STOP_MS) { m.engine.stop() } ?: say("${m.name} did not come to an end") } }
        tally.last()
        say("TOTAL ${traffic()} calls=${everybody.sumOf { it.calls.get() }}")
        say("stopped")
        synchronized(log) { closed = true; log.close() }
    }

    private fun traffic(before: Pair<Long, Long> = 0L to 0L) = sofar().let { (out, into) -> "bytes out=${out - before.first} in=${into - before.second}" }
    private fun sofar() = everybody.sumOf { it.bytesOut.get() } to everybody.sumOf { it.bytesIn.get() }

    /** As if the app were opened on each of them. */
    fun hurry() = everybody.forEach { it.engine.hurry() }

    /** Begins it, and does not wait for its end. What it says of a line that makes no sense has nothing of that in it. */
    private fun obey(line: String) {
        val words = line.split(Regex("\\s+"))
        val what = words[0]
        fun number(n: Int, among: ClosedFloatingPointRange<Double>) = words.getOrNull(n)?.toDoubleOrNull()?.takeIf { it in among }
        when (what) {
            "who" -> return tally.who()
            "quiet" -> {
                val ms = ((number(1, 0.0..180.0) ?: return say("$what: minutes?")) * 60_000).toLong()
                val before = sofar()
                say("quiet for $ms ms")
                scope.launch { delay(ms); say("quiet is over: ${traffic(before)}") }
                return
            }
            "join", "talk", "text", "photo", "file", "video", "drop", "back", "leave" -> Unit
            else -> return say("not understood")
        }
        val name = words.getOrNull(1)?.takeIf { it.matches(Regex("[A-Za-z0-9-]{1,20}")) } ?: return say("$what: a name has 1 to 20 letters, digits and dashes")
        if (what == "join") return join(name, words.getOrNull(2).orEmpty())
        val m = members[name]?.takeIf { !it.left } ?: return say("$what: there is no $name")
        val most = NoteBook.MOST * NoteBook.PIECE
        when (what) {
            "talk" -> m.does(what) { talk(m, number(2, 0.3..60.0) ?: return@does say("$name talk: 0.3 to 60 seconds")) }
            "video" -> m.does(what) {
                film(m, number(2, 0.5..20.0) ?: return@does say("$name video: 0.5 to 20 seconds"), number(3, 1.0..most.toDouble())?.toInt() ?: return@does say("$name video: at most $most bytes"))
            }
            "text" -> m.does(what) { send(m, Kind.TEXT, line.split(Regex("\\s+"), 3).getOrElse(2) { "" }.take(NoteBook.TEXT_MOST).toByteArray()) }
            "photo" -> m.does(what) { send(m, Kind.PHOTO, Random.nextBytes(number(2, 1.0..most.toDouble())?.toInt() ?: return@does say("$name photo: at most $most bytes"))) }
            "file" -> m.does(what) { send(m, Kind.FILE, Random.nextBytes(number(2, 1.0..GROUP_FILE_MOST.toDouble())?.toInt() ?: return@does say("$name file: at most $GROUP_FILE_MOST bytes")), "from $name.bin") }
            "drop" -> m.switched(what) { if (m.off) say("$name is off already") else { tally.off(m); m.engine.stop(); say("$name is off") } }
            "back" -> m.switched(what) { if (!m.off) say("$name is on already") else { say("$name is switched on"); tally.asks(m); m.engine.start() } }
            "leave" -> m.does(what) {
                if (m.off) return@does say("$name is off, and the host would not hear of it: first back")
                say("$name leaves")
                tally.asks(m)
                tally.leaves(m)
                if (!m.hall.leave(m.group, delete = true)) say("$name could not leave")
            }
        }
    }

    private fun Member.does(what: String, how: suspend () -> Unit): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        try { how() } catch (e: Exception) { if (e is CancellationException) throw e; say("$name $what failed: ${e.javaClass.simpleName}") }
    }
    private val switches = ConcurrentHashMap<Member, Mutex>()
    /** One after the other, as they were told. */
    private fun Member.switched(what: String, how: suspend () -> Unit) = does(what) { switches.getOrPut(this) { Mutex() }.withLock { how() } }

    private fun join(name: String, link: String) {
        val way = Invite.parseForGroup(link) ?: return say("join: $name was given no whole link")
        if (members[name]?.left == false) return say("join: there is a $name already")
        if (members.values.count { !it.left } >= MOST_MEMBERS) return say("join: there are $MOST_MEMBERS already")
        val m = Member(name, way.address)
        members[name] = m
        everybody += m
        say("$name joins")
        tally.asks(m)
        m.does("join") {
            m.engine.start()
            val joined = m.hall.join(way, name, incognito = false)
            if (joined.groupId == null) { say("$name cannot join: ${joined.problem}"); tally.leaves(m); return@does m.engine.stop() }
            m.group = joined.groupId
            m.watch()
        }
    }

    /** What the app would send, as one voice after another that is not quite the same. The pieces have the size they really have. */
    private val voice: List<ByteArray> = VoiceEncoder(Quality.STANDARD).let { opus ->
        val q = Quality.STANDARD
        val chance = Random(7)
        List(50) { n -> opus.encode(ShortArray(q.samples) { i -> val t = (n * q.samples + i).toDouble() / q.rate; ((sin(t * 2 * Math.PI * (180 + 40 * sin(t * 9))) * 2_500 + chance.nextInt(-900, 900)) * (0.6 + 0.4 * sin(t * 20))).toInt().toShort() }) }
    }

    /** Waits until so long after [fromNs], however late the last was. Answers how late it is now. */
    private suspend fun until(fromNs: Long, ms: Long): Long {
        val rest = ms - (System.nanoTime() - fromNs) / 1_000_000
        if (rest > 0) delay(rest)
        return (System.nanoTime() - fromNs) / 1_000_000 - ms
    }

    private suspend fun talk(m: Member, seconds: Double) = m.hands.withLock {
        val talk = m.engine.talk(m.group) ?: return@withLock say("${m.name} cannot speak")
        check(talk.quality == Quality.STANDARD)
        val from = System.nanoTime()
        val first = Random.nextInt(voice.size)
        var late = 0L
        // Each is ready when its sixty milliseconds are over.
        for (n in 0 until (seconds * 1000 / Quality.PACKET_MS).toInt().coerceAtLeast(NoteBook.LEAST)) {
            late = maxOf(late, until(from, (n + 1L) * Quality.PACKET_MS))
            talk.packet(voice[(first + n) % voice.size])
        }
        talk.end()
        if (late > LATE_MS) say("${m.name} spoke up to $late ms late: this laptop is busy")
    }

    /** As the camera does it: the pieces come as they are filmed, and the engine sends them meanwhile if it can. */
    private suspend fun film(m: Member, seconds: Double, bytes: Int) = m.hands.withLock {
        val at = wall()
        val from = System.nanoTime()
        val lengthMs = (seconds * 1000).toLong()
        val pieces = Random.nextBytes(bytes).let { all -> all.indices.step(NoteBook.PIECE).map { all.copyOfRange(it, minOf(it + NoteBook.PIECE, all.size)) } }
        var film: WalkieEngine.Film? = null
        var live = false
        pieces.forEachIndexed { n, piece ->
            until(from, lengthMs * (n + 1) / pieces.size)
            (film ?: m.engine.film(m.group, at).also { film = it } ?: return@withLock say("${m.name} cannot film")).add(piece)
            live = live || m.engine.goesLive(m.group)
        }
        val still = m.engine.goesLive(m.group)
        film!!.end(lengthMs)
        say("${m.name}'s video ${if (still) "went out meanwhile" else if (live) "went out meanwhile in part, and the rest goes now" else "was not sent meanwhile, and goes now"}")
    }

    private suspend fun send(m: Member, kind: Kind, what: ByteArray, name: String = "") {
        if (what.isEmpty()) return say("${m.name}: nothing to send")
        if (m.group.isEmpty() || !m.engine.sendFile(m.group, kind, what, 0, wall(), name)) say("${m.name}: ${kind.name.lowercase()} not taken")
    }

    private companion object {
        const val MOST_MEMBERS = 9
        const val LATE_MS = 100L
        const val STOOD_STILL_MS = 1_000L
        const val STOP_MS = 20_000L
        /** On a line that is well something is heard every twenty seconds. After a little more than this the engine makes another beside it. */
        const val SILENT_MS = 22_000L
        /** Long enough for a call to get through. */
        const val SPARED_MS = 20_000L
        /** As in the app; both are private there. */
        const val ONION_PORT = 7070
        const val PATIENCE_MS = 40_000

        /** Of several the upper one of the two in the middle. */
        fun List<Long>.middle(): Long? = getOrNull(size / 2)

        /** Socks5 of core:tor is not to be seen from here, but it is there, and what is measured is then what the app does. */
        private val socks = Class.forName("dev.quantumfox.tor.Socks5")
        private val connect = socks.methods.single { it.name == "connect" }
        fun connect(proxyPort: Int, host: String, isolation: String, opened: (Socket) -> Unit): Socket = try {
            connect.invoke(socks.getField("INSTANCE").get(null), proxyPort, host, ONION_PORT, isolation, PATIENCE_MS, opened) as Socket
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }
}
