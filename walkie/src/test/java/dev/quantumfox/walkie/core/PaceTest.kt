package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.random.Random

/** What goes in pieces, over lines that take as long as those of Tor do: how fast, how much of it at once, and nothing twice. */
class PaceTest : GroupPhonesTest() {

    // ---- the sum of it, by a clock of its own ----

    private var now = 0L
    private val pace = Pace { now }
    private fun Pace.lot(until: Int) = sent("a", until, FULL)

    @Test fun `answers that say what they should let the next go on after the last one sent`() {
        pace.offered("a")
        assertThat(pace.answered("a", 0)).isEqualTo(0)
        pace.lot(16); pace.lot(32); pace.lot(48)
        assertThat(pace.bytes).isEqualTo(3 * FULL)
        assertThat(pace.answered("a", 16)).isEqualTo(48)
        assertThat(pace.answered("a", 32)).isEqualTo(48)
        assertThat(pace.answered("a", 48)).isEqualTo(48)
        assertThat(pace.bytes).isEqualTo(0)
    }

    @Test fun `after a gap it goes on once, from what the last answer says`() {
        for (n in 1..4) pace.lot(16 * n)
        assertThat(pace.answered("a", 16)).isEqualTo(64)
        assertThat(pace.answered("a", 5)).isNull()
        assertThat(pace.answered("a", 5)).isNull()
        assertThat(pace.answered("a", 5)).isEqualTo(5)
        pace.lot(21)
        assertThat(pace.answered("a", 21)).isEqualTo(21)
    }

    @Test fun `once offered again only the answer to that counts, and one that never came is not waited for`() {
        pace.lot(16); pace.lot(32)
        pace.offered("a")
        assertThat(pace.answered("a", 16)).isNull()
        assertThat(pace.answered("a", 32)).isNull()
        assertThat(pace.answered("a", 32)).isEqualTo(32)
        repeat(3) { pace.offered("b") }
        assertThat(pace.answered("b", 7)).isEqualTo(7)
    }

    /** What a line has on its way at each answer to a file of three megabytes, and how much goes over it in a second. [width]: how many bytes in a millisecond, by how much has gone. */
    private fun over(thereAndBack: Long = 1_200, width: (Int) -> Int): Pair<List<Int>, Int> {
        now = 0
        val pace = Pace { now }
        val answers = ArrayDeque<Pair<Long, Int>>()
        val under = ArrayList<Int>()
        var free = 0L; var sent = 0; var from: Int? = 0
        while (true) {
            while (sent < 100 && from != null && (pace.bytes == 0 || pace.room)) {
                pace.lot(++sent)
                free = maxOf(free, now) + FULL / width(sent)
                answers += free + thereAndBack to sent
            }
            under += pace.bytes / FULL
            val (at, count) = answers.removeFirstOrNull() ?: break
            now = at
            from = pace.answered("a", count)
        }
        return under to (100L * FULL * 1000 / now).toInt()
    }

    @Test fun `a wide line is filled and a slow one is not stuffed`() {
        val (wide, fast) = over { 1_000 }
        assertThat(wide.max()).isEqualTo(6)
        assertThat(fast).isAtLeast(110_000)
        // Ten kilobytes in a second: it is busy all the time, with six seconds of it on its way at most.
        val (narrow, slow) = over { 10 }
        assertThat(narrow.max()).isAtMost(2)
        assertThat(slow).isAtLeast(9_000)
        assertThat(over { 30 }.first.max()).isAtMost(3)
    }

    @Test fun `when a line becomes slow there is less on its way, and more again once it is not`() {
        val under = over { if (it in 40..60) 5 else 1_000 }.first
        assertThat(under[30]).isEqualTo(6)
        assertThat(under[58]).isAtMost(2)
        assertThat(under[90]).isEqualTo(6)
    }

    /** Several lines to the same phone's connection, on which [width] bytes go in a millisecond, all together; a hundred lots for each. [starts]: when each is offered it. */
    private inner class Shared(private val width: Int, starts: List<Long>, private val thereAndBack: Long = 1_200, private val one: Boolean = false) {
        /** The longest that anything had to wait behind the rest, and how long all of it took. */
        var queue = 0L
        var took = 0L
        /** The most that was under way, in lots, on each line. */
        val most = IntArray(starts.size)
        init {
            now = 0
            val lines = ArrayList<Pace>()
            repeat(starts.size) { lines += Pace({ lines }) { now } }
            val sent = IntArray(starts.size)
            // When, on which line, and what is said; -1 for its beginning.
            val events = java.util.PriorityQueue<Triple<Long, Int, Int>>(compareBy({ it.first }, { it.second }, { it.third }))
            starts.forEachIndexed { n, at -> events += Triple(at, n, -1) }
            var free = 0L
            while (true) {
                val (at, n, count) = events.poll() ?: break
                now = at
                val pace = lines[n]
                if (count < 0) { pace.offered("a"); events += Triple(maxOf(free, now) + thereAndBack, n, 0); continue }
                if (pace.answered("a", count) == null) continue
                while (sent[n] < 100 && (pace.bytes == 0 || !one && pace.room)) {
                    pace.lot(++sent[n])
                    free = maxOf(free, now) + FULL / width
                    queue = maxOf(queue, free - now)
                    most[n] = maxOf(most[n], pace.bytes / FULL)
                    events += Triple(free + thereAndBack, n, sent[n])
                }
            }
            took = now
        }
    }

    @Test fun `many lines over one narrow connection do not take each other's queue for their own pace`() {
        for ((lines, width) in listOf(9 to 30, 9 to 82, 3 to 30)) {
            val before = Shared(width, List(lines) { 0 }, one = true)
            val after = Shared(width, List(lines) { 0 })
            println("$lines lines, $width kB/s: ${before.took} ms and ${before.queue} waiting before, ${after.took} and ${after.queue} now, ${after.most.toList()}")
            // It was full with one lot for each, so there is nothing to gain, and nothing said meanwhile is to wait for it.
            assertThat(after.took).isAtMost(before.took * 102 / 100)
            assertThat(after.queue).isAtMost(before.queue + 2 * FULL / width)
        }
        // Nor when the first had it to itself for a while.
        val late = Shared(30, listOf(0, 20_000, 40_000))
        println("3 lines one after the other, 30 kB/s: ${late.took} ms and ${late.queue} waiting, ${late.most.toList()}")
        assertThat(late.queue).isAtMost(5_000)
    }

    @Test fun `many lines over a wide connection are filled, also one that begins later`() {
        for (starts in listOf(List(9) { 0L }, listOf(0L, 5_000L), listOf(0L, 5_000L, 9_000L))) {
            val before = Shared(1_000, starts, one = true)
            val after = Shared(1_000, starts)
            println("${starts.size} lines, 1000 kB/s: ${before.took} ms before, ${after.took} now, ${after.most.toList()}")
            // Nine have what there may be on all lines together, which is two lots for each.
            assertThat(after.took).isLessThan(before.took * 55 / 100)
        }
    }

    @Test fun `what is never answered on one line does not keep the others back for ever`() {
        now = 0
        val lines = ArrayList<Pace>()
        repeat(5) { lines += Pace({ lines }) { now } }
        fun Pace.fill(): Int { while (room) lot(1); return bytes / FULL }
        // One after the other, so that each gets as wide as one may be.
        for (line in lines) {
            repeat(8) { line.fill(); while (line.has("a")) line.answered("a", 1) }
            assertThat(line.fill()).isEqualTo(6)
            while (line.has("a")) line.answered("a", 1)
        }
        for (line in lines.take(3)) assertThat(line.fill()).isEqualTo(6)
        assertThat(lines[3].fill()).isEqualTo(1)
        now += 10_001
        assertThat(lines[4].fill()).isEqualTo(6)
        // But their own line still knows of it.
        assertThat(lines[0].room).isFalse()
    }

    @Test fun `all that is lost with one line counts once, and what is sent again is still bounded`() {
        val allowance = Allowance { 5 }
        var from = 0
        /** So many frames at once as long as they may have them. Says how many they got. */
        fun lots(id: String, count: Int, frames: Int): Int { var n = 0; while (n < count && allowance.maySend(id, from)) { from += frames; allowance.sent(id, from); n++ }; return n }
        // Every time six lots are lost, and once more in small ones, as while somebody speaks.
        for (frames in listOf(16, 4)) repeat(Allowance.MOST_AGAIN / 2) {
            from = 0
            assertThat(lots("a", 96 / frames, frames)).isEqualTo(96 / frames)
        }
        from = 0
        assertThat(lots("b", 5, 16)).isEqualTo(5)
        // The very first was new to them, so there is one left; and with that no more than what can have been lost.
        from = 0
        assertThat(lots("b", 5, 16)).isEqualTo(5)
        from = 0
        assertThat(lots("b", 5, 16)).isEqualTo(0)
        from = 16
        assertThat(lots("b", 5, 16)).isEqualTo(0)
        // Nor does one that is paid for go on without an end.
        val other = Allowance { 5 }
        other.sent("a", 1_000)
        var again = 0
        for (n in 0 until 1_000) if (other.maySend("a", n)) { other.sent("a", n + 1); again++ }
        assertThat(again).isEqualTo(1_000)
        repeat(Allowance.MOST_AGAIN) { other.maySend("a", 0) }
        assertThat(other.maySend("a", 0)).isFalse()
        assertThat(Allowance.MOST_AGAIN * (Allowance.AT_ONCE + 16L) * NoteBook.PIECE).isLessThan(70_000_000)
    }

    // ---- whole phones on slow lines ----

    /** In the place of the one straight to [port]: everything takes [oneWay] ms, and no more than [width] bytes go in a millisecond, each way. */
    private inner class SlowLine(private val port: Int, private val oneWay: Long, private val width: Int = 1_000) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val open = CopyOnWriteArrayList<Socket>()
        /** Both ways together. */
        val carried = AtomicLong()
        val localPort get() = server.localPort
        init {
            sockets += this
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val here = server.accept(); val there = Socket("127.0.0.1", port)
                        open += here; open += there
                        carry(here, there); carry(there, here)
                    }
                }
            }
        }
        private fun carry(from: Socket, to: Socket) {
            val under = LinkedBlockingQueue<Pair<Long, ByteArray>>()
            thread(isDaemon = true) {
                var free = 0L
                runCatching {
                    val buffer = ByteArray(8_000)
                    while (true) {
                        val n = from.getInputStream().read(buffer)
                        if (n < 0) break
                        carried.addAndGet(n.toLong())
                        free = maxOf(free, System.nanoTime()) + n * 1_000_000L / width
                        under += free + oneWay * 1_000_000 to buffer.copyOf(n)
                    }
                }
                under += 0L to ByteArray(0)
            }
            thread(isDaemon = true) {
                val out: OutputStream = to.getOutputStream()
                runCatching {
                    while (true) {
                        val (at, what) = under.take()
                        if (what.isEmpty()) break
                        ((at - System.nanoTime()) / 1_000_000).let { if (it > 0) Thread.sleep(it) }
                        out.write(what); out.flush()
                    }
                }
                from.close(); to.close()
            }
        }
        fun cut() { open.forEach { it.close() }; open.clear() }
        override fun close() { server.close(); cut() }
    }

    private fun patient(pings: Long = 5_000) = Phone(pingEveryMs = pings, deadAfterMs = 25_000, callAgainMs = 7_000)

    /** The second calls the first. */
    private suspend fun apart(oneWay: Long): Triple<Phone, Phone, SlowLine> {
        val a = patient(); val b = patient()
        a.engine.start(); b.engine.start()
        val way = a.invite()
        val line = SlowLine(directory[way.address]!!, oneWay)
        directory[way.address] = line.localPort
        assertThat(b.engine.join(way, "First").problem).isNull()
        a.connected(); b.connected()
        until { b.store.saved.single().oldKey == null }
        return Triple(a, b, line)
    }

    private fun Phone.has(kind: Kind) = engine.notes.notes.value.any { it.kind == kind && it.whole }
    private fun Phone.content(kind: Kind) = engine.notes.notes.value.single { it.kind == kind }.let { engine.notes.audio(it.id) }.fold(java.io.ByteArrayOutputStream()) { all, some -> all.apply { write(some) } }.toByteArray()
    private fun ms(from: Long) = (System.nanoTime() - from) / 1_000_000

    @Test fun `three megabytes with one point two seconds there and back take less than a third of the time`() = runBlocking {
        withTimeout(90_000) {
            val (a, b, line) = apart(oneWay = 600)
            val file = Random.nextBytes(3_000_000)
            val before = line.carried.get()
            val from = System.nanoTime()
            a.engine.sendFile(a.only.contact.id, Kind.FILE, file, 0, a.clock, "long.pdf")
            until { a.engine.notes.notes.value.single().delivered }
            val took = ms(from)
            println("3 MB with 1.2 s there and back: $took ms, ${line.carried.get() - before} bytes")
            // A hundred lots, one after the other, were 120 seconds.
            assertThat(took).isLessThan(36_000)
            assertThat(b.content(Kind.FILE)).isEqualTo(file)
            // What is around it is some two in a hundred.
            assertThat(line.carried.get() - before).isLessThan(3_100_000)
        }
    }

    @Test fun `a member's file to the host, and from there to the others, takes less than a third of the time as well`() = runBlocking {
        withTimeout(60_000) {
            val hub = host(real = true)
            val all = listOf("Ann", "Bob").map { Somebody(it, real = true) }
            var straight = 0
            val lines = all.map { one ->
                one.on()
                val way = hub.way()
                until { directory[way.address] != null }
                // They call the same address.
                if (straight == 0) straight = directory[way.address]!!
                val line = SlowLine(straight, oneWay = 150)
                directory[way.address] = line.localPort
                one.group = one.hall.joinWith(way, one.name, false)!!
                until { one.there && one.disk.saved.links.single().oldKey == null }
                line
            }
            val before = lines.map { it.carried.get() }
            val from = System.nanoTime()
            all[0].send(3_000_000, Kind.FILE)
            until { hub.reads().size == 1 }
            val there = ms(from)
            until { all[1].reads().size == 1 && hub.owed().isEmpty() }
            println("3 MB with 0.3 s there and back: $there ms to the host, ${ms(from)} ms to the other")
            // Each was thirty seconds.
            assertThat(there).isLessThan(10_000)
            assertThat(ms(from)).isLessThan(20_000)
            assertThat(all[1].reads()).isEqualTo(hub.reads())
            for ((n, line) in lines.withIndex()) assertThat(line.carried.get() - before[n]).isLessThan(3_100_000)
        }
    }

    @Test fun `cut in the middle it goes on, and only what was on its way goes twice`() = runBlocking {
        withTimeout(60_000) {
            val (a, b, line) = apart(oneWay = 100)
            val file = Random.nextBytes(2_000_000)
            val before = line.carried.get()
            a.engine.sendFile(a.only.contact.id, Kind.FILE, file, 0, a.clock, "long.pdf")
            until { b.engine.notes.notes.value.any { it.count > 300 } }
            line.cut()
            until { a.engine.notes.notes.value.single().delivered }
            assertThat(b.content(Kind.FILE)).isEqualTo(file)
            assertThat(line.carried.get() - before).isLessThan(2_060_000 + Pace.MOST + 20_000)
        }
    }

    @Test fun `a photo, a file and a message at once all come, each once`() = runBlocking {
        withTimeout(60_000) {
            val (a, b, line) = apart(oneWay = 150)
            val photo = Random.nextBytes(400_000); val file = Random.nextBytes(1_500_000)
            val before = line.carried.get()
            val id = a.only.contact.id
            a.engine.sendFile(id, Kind.FILE, file, 0, a.clock, "long.pdf")
            until { b.engine.notes.notes.value.any { it.count > 100 } }
            a.engine.sendFile(id, Kind.PHOTO, photo, 0, a.clock)
            a.engine.sendFile(id, Kind.TEXT, "look".toByteArray(), 0, a.clock)
            until { b.has(Kind.TEXT) }
            assertThat(b.has(Kind.PHOTO)).isFalse()
            until { b.has(Kind.PHOTO) }
            assertThat(b.has(Kind.FILE)).isFalse()
            until { a.engine.notes.notes.value.all { it.delivered } }
            assertThat(b.content(Kind.PHOTO)).isEqualTo(photo)
            assertThat(b.content(Kind.FILE)).isEqualTo(file)
            assertThat(line.carried.get() - before).isLessThan(1_970_000)
        }
    }

    // ---- by hand ----

    /** Somebody who counts as every version has done: more of it only if it begins where theirs ends, and an answer whenever one is asked for. */
    private class Taker(val peer: Peer, val id: ByteArray) {
        var held = 0
        /** What to answer, in order. */
        val due = ArrayDeque<Int>()
        /** Pieces of it that came, and of those that were here already. */
        var came = 0
        var twice = 0
        var bytes = 0
        fun takes(frame: Frame) {
            if (frame.type != FrameType.NOTE_PART || !frame.body.copyOf(8).contentEquals(id)) return
            val body = ByteBuffer.wrap(frame.body, 8, frame.body.size - 8)
            val start = body.int; val asks = body.get() == 1.toByte()
            var n = 0
            while (body.remaining() >= 2) { val size = body.short.toInt(); body.position(body.position() + size); n++ }
            came += n; bytes += frame.body.size
            twice += (held - start).coerceIn(0, n)
            if (start == held) held += n
            if (asks) due += held
        }
        /** Everything there is by now. */
        fun hears(): List<Frame> = peer.answers(peer::any).onEach(::takes)
        fun says(count: Int = due.removeFirst()): List<Frame> { peer.has(id, count); return hears() }
        /** Until so many lots are on their way. */
        fun opens(lots: Int) = apply { while (due.size < lots) says() }
        fun rest() = apply { while (due.isNotEmpty()) says() }
    }
    private fun Peer.taker(type: FrameType = FrameType.FILE_OFFER) = Taker(this, first(type).body.copyOf(8)).also { it.says(0) }
    private suspend fun Phone.file(size: Int, name: String = "f") = engine.sendFile(only.contact.id, Kind.FILE, Random.nextBytes(size), 0, clock.also { clock++ }, name)

    @Test fun `an earlier version gets each piece once, in order, and never more than fits`() = test {
        withPeer(patient()) { a, peer ->
            a.file(3_000_000)
            val taker = peer.taker()
            assertThat(taker.due).hasSize(1)
            var most = 0
            while (taker.due.isNotEmpty()) { most = maxOf(most, taker.due.size); taker.says() }
            assertThat(most).isEqualTo(6)
            assertThat(taker.held).isEqualTo((3_000_000 + NoteBook.PIECE - 1) / NoteBook.PIECE)
            assertThat(taker.came).isEqualTo(taker.held)
            until { a.engine.notes.notes.value.single().delivered }
        }
    }

    @Test fun `less there than was thought brings it back to that place, once`() = test {
        withPeer(patient()) { a, peer ->
            a.file(1_000_000)
            val taker = peer.taker().opens(4)
            // As when less could be read there than had been written: all that is on its way is passed over.
            val under = taker.due.size
            val held = taker.due.first() - 10
            taker.due.clear()
            repeat(under - 1) { assertThat(taker.says(held)).isEmpty() }
            taker.held = held
            val before = taker.came
            taker.says(held)
            assertThat(taker.due.first()).isEqualTo(held + 16)
            taker.rest()
            assertThat(taker.came - before).isEqualTo(taker.held - held)
            assertThat(taker.twice).isEqualTo(0)
            until { a.engine.notes.notes.value.single().delivered }
        }
    }

    @Test fun `refused in the middle nothing more of it goes, and the next one does`() = test {
        withPeer(patient()) { a, peer ->
            a.file(1_000_000, "one"); a.file(300_000, "two")
            val taker = peer.taker().opens(4)
            val after = taker.says(NoteBook.GONE)
            // To each that was still on its way they say the same.
            repeat(taker.due.size - 1) { peer.has(taker.id, NoteBook.GONE) }
            until { a.engine.notes.notes.value.first().delivered }
            val offer = (after + peer.answers()).single()
            assertThat(offer.type).isEqualTo(FrameType.FILE_OFFER)
            val next = Taker(peer, offer.body.copyOf(8)).also { it.says(0) }
            assertThat(next.opens(3).rest().came).isEqualTo(159)
            until { a.engine.notes.notes.value.all { it.delivered } }
            assertThat(taker.twice + next.twice).isEqualTo(0)
        }
    }

    @Test fun `burned in the middle it goes, and what is still said about it changes nothing`() = test {
        withPeer(patient()) { a, peer ->
            a.file(1_000_000)
            val taker = peer.taker().opens(4)
            a.engine.burnNote(a.note().id)
            val heard = taker.hears()
            assertThat(heard.map { it.type }).containsExactly(FrameType.NOTE_BURN)
            while (taker.due.isNotEmpty()) assertThat(taker.says()).isEmpty()
            assertThat(taker.says(NoteBook.GONE)).isEmpty()
            until { a.notes.about.isEmpty() }
        }
    }

    @Test fun `once somebody speaks only four frames are on their way, and afterwards more again`() = test {
        withPeer(patient()) { a, peer ->
            a.file(3_000_000)
            val taker = peer.taker().opens(5)
            val talk = a.engine.talk(a.only.contact.id)!!
            repeat(20) { talk.packet("word $it".toByteArray()) }
            assertThat(taker.hears().first().type).isEqualTo(FrameType.VOICE_START)
            // What was on its way is counted first, and nothing is added to it.
            while (taker.due.size > 1) assertThat(taker.says()).isEmpty()
            repeat(5) { assertThat(taker.says()).hasSize(4); assertThat(taker.due).hasSize(1) }
            talk.end()
            taker.hears()
            taker.opens(5).rest()
            assertThat(taker.twice).isEqualTo(0)
            until { a.engine.notes.notes.value.single { it.file }.delivered }
        }
    }

    @Test fun `while somebody else is spoken to one lot at a time goes out, as it did before`() = test {
        withPeer(patient()) { a, peer ->
            a.file(3_000_000)
            val taker = peer.taker().opens(5)
            val c = patient()
            val id = a.engine.invite("Second")
            val text = a.engine.contacts.value.first { it.contact.id == id }.contact.invite.encode()
            a.engine.contacts.first { l -> l.first { it.contact.id == id }.status == LinkStatus.INVITE_OPEN }
            c.engine.start()
            c.engine.join(Invite.parse(text)!!, "A")
            until { a.engine.connected(id) }
            val talk = a.engine.talk(id)!!
            while (taker.due.size > 1) assertThat(taker.says()).isEmpty()
            repeat(5) { assertThat(taker.says()).hasSize(16) }
            repeat(20) { talk.packet("word $it".toByteArray()) }
            talk.end()
            taker.opens(5).rest()
            assertThat(taker.twice).isEqualTo(0)
        }
    }

    @Test fun `while a video goes out live to somebody else one lot at a time goes out as well`() = test {
        withPeer(patient()) { a, peer ->
            a.file(3_000_000)
            val taker = peer.taker().opens(5)
            val c = patient()
            val id = a.engine.invite("Second")
            val text = a.engine.contacts.value.first { it.contact.id == id }.contact.invite.encode()
            a.engine.contacts.first { l -> l.first { it.contact.id == id }.status == LinkStatus.INVITE_OPEN }
            c.engine.start()
            c.engine.join(Invite.parse(text)!!, "A")
            until { a.engine.takesLive(id) }
            val film = a.engine.film(id, a.clock)!!
            repeat(5) { film.add(ByteArray(1_500)) }
            until { a.engine.goesLive(id) }
            while (taker.due.size > 1) assertThat(taker.says()).isEmpty()
            repeat(5) { assertThat(taker.says()).hasSize(16) }
            film.end(1_000)
            // Only until the button is let go, however long the rest of it takes.
            until { !a.engine.goesLive(id) }
            taker.opens(5).rest()
            assertThat(taker.twice).isEqualTo(0)
        }
    }

    @Test fun `a photo they never say anything about does not keep the lots of a file small`() = test {
        withPeer(Phone(pingEveryMs = 5_000, deadAfterMs = 25_000, stalledMs = 500)) { a, peer ->
            a.file(3_000_000)
            val taker = peer.taker().opens(3)
            a.engine.sendFile(a.only.contact.id, Kind.PHOTO, Random.nextBytes(400_000), 0, a.clock)
            peer.first(FrameType.PHOTO_OFFER)
            while (taker.due.size > 1) assertThat(taker.says()).isEmpty()
            assertThat(taker.says()).hasSize(4)
            delay(600)
            assertThat(taker.says().size % 16).isEqualTo(0)
            taker.opens(5)
            taker.rest()
            assertThat(taker.twice).isEqualTo(0)
            until { a.engine.notes.notes.value.single { it.file }.delivered }
        }
    }

    @Test fun `the line stays until the last word on it has been heard, however long that takes`() = test {
        val hub = host()
        val member = caller(hub.way())
        withPeer(patient()) { a, contact ->
            for (peer in listOf(contact, member)) {
                peer.say(FrameType.BURN)
                peer.first(FrameType.BURNED)
            }
            until { a.engine.contacts.value.isEmpty() && hub.engine.contacts.value.isEmpty() }
            // Five seconds were all there was, and more than that can be ahead of it.
            delay(6_500)
            for (peer in listOf(contact, member)) assertThat(peer.answers(peer::any)).isEmpty()
            contact.close(); member.close()
        }
    }

    @Test fun `while they speak, or a photo or a message is on its way, a file does not fill the line either`() = test {
        withPeer(patient()) { a, peer ->
            a.file(3_000_000)
            val taker = peer.taker().opens(5)
            fun small() { while (taker.due.size > 1) assertThat(taker.says()).isEmpty(); taker.says(); assertThat(taker.due).hasSize(1) }
            peer.say(FrameType.VOICE_START, ByteBuffer.allocate(9).putLong(9).put(Quality.STANDARD.code).array())
            small()
            peer.say(FrameType.VOICE_END, ByteBuffer.allocate(4).putInt(0).array())
            taker.hears()
            taker.opens(5)
            a.engine.sendFile(a.only.contact.id, Kind.TEXT, "hello".toByteArray(), 0, a.clock)
            val text = peer.first(FrameType.TEXT_OFFER).body.copyOf(8)
            small()
            peer.has(text, 1)
            taker.opens(5)
            a.engine.sendFile(a.only.contact.id, Kind.PHOTO, Random.nextBytes(400_000), 0, a.clock)
            val photo = Taker(peer, peer.first(FrameType.PHOTO_OFFER).body.copyOf(8))
            small()
            assertThat(taker.says()).hasSize(4)
            // The photo itself need not wait for the file.
            photo.says(0)
            photo.opens(4).rest()
            taker.opens(5).rest()
            assertThat(taker.twice + photo.twice).isEqualTo(0)
            until { a.engine.notes.notes.value.all { it.delivered } }
        }
    }

    @Test fun `not now in the middle has it offered again once, and it goes on where it was`() = test {
        val hub = host(askAgainMs = 400)
        val peer = caller(hub.way())
        hub.send(1_000_000, Kind.FILE)
        val taker = Taker(peer, bytes(peer.offered().id)).also { it.says(0) }.opens(4)
        val held = taker.due.first()
        // The first could not be kept, and those behind it are then in the wrong place.
        val under = taker.due.size
        taker.due.clear()
        assertThat(taker.says(WalkieEngine.NOT_NOW)).isEmpty()
        repeat(under - 1) { assertThat(taker.says(held)).isEmpty() }
        delay(600)
        taker.held = held
        assertThat(peer.answers(peer::any).map { it.type }).containsExactly(FrameType.GROUP_OFFER)
        val before = taker.came
        assertThat(taker.says(held)).isNotEmpty()
        taker.rest()
        assertThat(taker.came - before).isEqualTo(taker.held - held)
        until { hub.owed().isEmpty() }
    }

    @Test fun `answers to what went out before not now do not put it off once more`() = test {
        val hub = host(askAgainMs = 300)
        val peer = caller(hub.way())
        hub.send(1_000_000, Kind.FILE)
        val taker = Taker(peer, bytes(peer.offered().id)).also { it.says(0) }.opens(3)
        val under = taker.due.size
        taker.due.clear()
        assertThat(taker.says(WalkieEngine.NOT_NOW)).isEmpty()
        delay(500)
        // It has been offered again, and only now come the answers to the rest of it.
        assertThat(peer.answers(peer::any).map { it.type }).containsExactly(FrameType.GROUP_OFFER)
        repeat(under - 1) { assertThat(taker.says(WalkieEngine.NOT_NOW)).isEmpty() }
        assertThat(taker.says(taker.held)).isNotEmpty()
        taker.rest()
        assertThat(taker.twice).isEqualTo(0)
        until { hub.owed().isEmpty() }
    }

    @Test fun `nine at once have no more on their way than one phone can bear, and a slow one keeps nobody waiting`() = test {
        val hub = host(real = true)
        val peers = List(9) { caller(hub.way()) }
        hub.send(3_000_000, Kind.FILE)
        val takers = peers.map { Taker(it, bytes(it.offered().id)).also { t -> t.says(0) } }
        // Each answers in turn, so all want as much as there may be.
        repeat(8) { takers.forEach { it.says() } }
        val under = takers.sumOf { it.hears(); it.due.size }
        println("Nine at once: $under lots, ${takers.map { it.due.size }}")
        assertThat(under * FULL).isAtMost(Pace.MOST_IN_ALL)
        assertThat(under).isAtLeast(17)
        assertThat(takers.minOf { it.due.size }).isAtLeast(1)
        // The slow one says nothing at all until the others have everything.
        coroutineScope { takers.drop(1).map { async(Dispatchers.IO) { it.rest() } }.awaitAll() }
        for (one in takers.drop(1)) { assertThat(one.held).isEqualTo(1_581); assertThat(one.came).isEqualTo(1_581) }
        assertThat(takers[0].due.size).isAtMost(6)
        takers[0].rest()
        assertThat(takers[0].came).isEqualTo(1_581)
        until { hub.owed().isEmpty() }
    }

    @Test fun `when a contact speaks the groups let what is on its way run out, and then send two lots between them`() = test {
        val busy = AtomicBoolean()
        val hub = Somebody("Sam", real = true, yieldTo = busy::get).on().also { it.group = it.hall.start("Hiking", "Sam")!!.id }
        val peers = List(4) { caller(hub.way()) }
        hub.send(3_000_000, Kind.FILE)
        val takers = peers.map { Taker(it, bytes(it.offered().id)).also { t -> t.says(0) }.opens(3) }
        busy.set(true)
        for (one in takers) while (one.due.isNotEmpty()) one.says().let { assertThat(it.size).isAtMost(4) }
        delay(500)
        takers.forEach { it.hears() }
        assertThat(takers.sumOf { it.due.size }).isEqualTo(2)
        busy.set(false)
        delay(400)
        takers.forEach { it.hears() }
        coroutineScope { takers.map { async(Dispatchers.IO) { it.rest() } }.awaitAll() }
        for (one in takers) assertThat(one.came).isEqualTo(1_581)
        until { hub.owed().isEmpty() }
    }

    @Test fun `nobody is sent more than three hundred lots again in a day, however many go at once`() = test {
        val hub = host()
        val peer = caller(hub.way())
        hub.send(1_000_000, Kind.FILE)
        val id = bytes(peer.offered().id)
        val lots = AtomicInteger()
        // Always from the beginning, and one answer for each that asks.
        var due = 1
        while (due > 0) {
            repeat(due) { peer.has(id, 0) }
            due = peer.answers(peer::any).count { it.type == FrameType.NOTE_PART && it.body[12] == 1.toByte() }
            lots.addAndGet(due)
        }
        assertThat(lots.get()).isIn(300..340)
    }

    // ---- a photo in a group: its first lot goes with the offer ----

    private fun Peer.now() = answers(::any).map { it.type }.filter { it == FrameType.GROUP_OFFER || it == FrameType.NOTE_PART }
    /** The next one offered, with what comes behind it up to the first that asks for an answer; what is sent goes out in its own time. */
    private fun Peer.together(): List<Frame> {
        val all = ArrayList<Frame>()
        do { any().let { if (it.type == FrameType.GROUP_OFFER || it.type == FrameType.NOTE_PART) all += it } } while (all.lastOrNull().let { it?.type != FrameType.NOTE_PART || it.body[12] != 1.toByte() })
        assertThat(all.map { it.type }).isEqualTo(listOf(FrameType.GROUP_OFFER) + List(all.size - 1) { FrameType.NOTE_PART })
        return all
    }
    /** That there is no more than the offer, also after a while. */
    private suspend fun Peer.alone() { offered(); delay(150); assertThat(now()).isEmpty() }

    @Test fun `the first lot of a new photo comes right behind its offer, and nothing of it twice`() = test {
        val hub = host()
        val peer = caller(hub.way())
        hub.send(90_000)
        val all = peer.together()
        assertThat(all).hasSize(17)
        val taker = Taker(peer, bytes(GroupFrames.Offer.of(all.first { it.type == FrameType.GROUP_OFFER }.body)!!.id))
        all.forEach(taker::takes)
        assertThat(taker.held).isEqualTo(16)
        // No more until that lot is answered, whatever they say to the offer.
        assertThat(taker.says(0).map { it.type }).doesNotContain(FrameType.NOTE_PART)
        assertThat(taker.says()).isNotEmpty()
        taker.rest()
        assertThat(taker.held).isEqualTo(48)
        assertThat(taker.twice).isEqualTo(0)
        until { hub.owed().isEmpty() }
    }

    @Test fun `on a line that is known to be wide the rest goes as soon as the offer is answered`() = test {
        val hub = host()
        val peer = caller(hub.way())
        for (n in 0..1) {
            hub.send(300_000 + n)
            val all = peer.together()
            val taker = Taker(peer, bytes(GroupFrames.Offer.of(all.first().body)!!.id)); all.forEach(taker::takes)
            assertThat(taker.held).isEqualTo(16)
            assertThat(taker.says(0).count { it.type == FrameType.NOTE_PART }).isEqualTo(if (n == 0) 0 else taker.held - 16)
            if (n == 1) assertThat(taker.held).isGreaterThan(16)
            taker.rest()
            assertThat(taker.held).isEqualTo(159)
            assertThat(taker.twice).isEqualTo(0)
            until { hub.owed().isEmpty() }
        }
    }

    @Test fun `with several there everybody is offered it before the first lot goes to anybody`() = test {
        val hub = host()
        val order = CopyOnWriteArrayList<FrameType>()
        val peers = List(4) { caller(hub.way()) }
        hub.send(300_000)
        val takers = peers.map { peer -> val all = peer.together(); order += all.first().type; Taker(peer, bytes(GroupFrames.Offer.of(all.first().body)!!.id)).also { all.forEach(it::takes) } }
        // Each answers quickly but for the last, whose line has to be known by its own time and not by theirs.
        for (one in takers.dropLast(1)) one.says(0)
        delay(1_200)
        takers.last().says(0)
        for (one in takers.dropLast(1)) one.rest()
        repeat(6) { delay(400); takers.last().says() }
        assertThat(takers.last().due.size).isAtLeast(2)
        takers.last().rest()
        for (one in takers) { assertThat(one.held).isEqualTo(159); assertThat(one.twice).isEqualTo(0) }
        until { hub.owed().isEmpty() }
    }

    @Test fun `a small one is all there with its offer`() = test {
        val hub = host()
        val peer = caller(hub.way())
        hub.send(5_000)
        val all = peer.together()
        val taker = Taker(peer, bytes(GroupFrames.Offer.of(all.first { it.type == FrameType.GROUP_OFFER }.body)!!.id))
        all.forEach(taker::takes)
        assertThat(taker.held).isEqualTo(3)
        assertThat(taker.says(0).map { it.type }).doesNotContain(FrameType.NOTE_PART)
        taker.rest()
        assertThat(taker.came).isEqualTo(3)
        until { hub.owed().isEmpty() }
    }

    @Test fun `files, texts and a photo that is not new wait for the answer`() = test {
        val hub = host()
        val peer = caller(hub.way())
        hub.send(80_000, Kind.FILE); peer.alone()
        hub.type("words"); peer.alone()
        // It waited for the host, who may have some of it from an earlier line.
        val ann = Somebody("Ann").on()
        val (host, group) = ann.hostedByHand()
        host.say(trap())
        until { ann.engine.begun(group) }
        for (ago in listOf(40_000L, 0L)) {
            assertThat(ann.engine.sendFile(group, Kind.PHOTO, Random.nextBytes(90_000), 0, ann.phone.clock - ago)).isTrue()
            val id = host.first(FrameType.PHOTO_OFFER).body.copyOf(8)
            delay(150)
            assertThat(host.now()).hasSize(if (ago == 0L) 16 else 0)
            repeat(2) { host.has(id, 48) }
        }
    }

    @Test fun `they have no room, and it is offered again without it`() = test {
        val hub = host(askAgainMs = 300)
        val peer = caller(hub.way())
        hub.send(90_000)
        val first = peer.together()
        val id = bytes(GroupFrames.Offer.of(first.first { it.type == FrameType.GROUP_OFFER }.body)!!.id)
        // Once for the offer and once for the lot, as every version does.
        repeat(2) { peer.has(id, WalkieEngine.NOT_NOW) }
        assertThat(peer.now()).isEmpty()
        delay(500)
        assertThat(peer.now()).containsExactly(FrameType.GROUP_OFFER)
        val taker = Taker(peer, id).also { it.says(0) }.rest()
        assertThat(taker.held).isEqualTo(48)
        assertThat(taker.twice).isEqualTo(0)
        until { hub.owed().isEmpty() }
    }

    @Test fun `they have it already or do not want it, and the next one goes`() = test {
        val hub = host()
        val peer = caller(hub.way())
        for (says in listOf(NoteBook.GONE, 48)) {
            hub.send(90_000 + says)
            val all = peer.together()
            assertThat(all).hasSize(17)
            val id = bytes(GroupFrames.Offer.of(all.first { it.type == FrameType.GROUP_OFFER }.body)!!.id)
            repeat(2) { peer.has(id, says) }
            assertThat(peer.now()).isEmpty()
            until { hub.owed().isEmpty() }
        }
    }

    @Test fun `burned before they have said anything`() = test {
        val hub = host()
        val peer = caller(hub.way())
        hub.send(90_000)
        val all = peer.together()
        val offer = GroupFrames.Offer.of(all.first { it.type == FrameType.GROUP_OFFER }.body)!!
        hub.engine.burnNote(hub.engine.notes.notes.value.single().id)
        val taker = Taker(peer, bytes(offer.id)); all.forEach(taker::takes)
        assertThat(taker.says(0).map { it.type }).doesNotContain(FrameType.NOTE_PART)
        while (taker.due.isNotEmpty()) assertThat(taker.says().map { it.type }).doesNotContain(FrameType.NOTE_PART)
        hub.send(80_000)
        assertThat(peer.together()).hasSize(17)
    }

    @Test fun `while something more urgent is on its way it waits for the answer`() = test {
        val busy = AtomicBoolean(true)
        val hub = Somebody("Sam", real = true, yieldTo = busy::get).on().also { it.group = it.hall.start("Hiking", "Sam")!!.id }
        val peer = caller(hub.way())
        hub.send(90_000)
        peer.alone()
    }

    @Test fun `whoever made it is only told of its place, and the others get it at once`() = test {
        val hub = host()
        val peer = caller(hub.way()); val other = caller(hub.way())
        val pieces = List(48) { Random.nextBytes(NoteBook.PIECE) }
        peer.say(FrameType.PHOTO_OFFER, id(7) + ByteBuffer.allocate(12).putInt(48).putLong(0).array())
        for (n in pieces.indices) peer.part(7, n, listOf(pieces[n]))
        until { hub.reads().size == 1 }
        peer.alone()
        assertThat(other.together()).hasSize(17)
    }

    @Test fun `the line goes after the first lot, and on the next one it goes on from there`() = runBlocking {
        withTimeout(60_000) {
            val hub = host()
            val one = Somebody("Ann").on()
            val way = hub.way()
            until { directory[way.address] != null }
            val line = SlowLine(directory[way.address]!!, oneWay = 100, width = 60)
            directory[way.address] = line.localPort
            one.group = one.hall.joinWith(way, "Ann", false)!!
            until { one.there && one.disk.saved.links.single().oldKey == null }
            for (n in 0 until 6) {
                val before = line.carried.get()
                hub.send(150_000 + n)
                val cutAt = 100L + 90 * n
                delay(cutAt)
                line.cut()
                until { one.reads().size == n + 1 && hub.owed().isEmpty() }
                assertThat(one.reads()).isEqualTo(hub.reads())
                // Lost is what was on its way, by now up to three lots, but not what was there before the line went: 60 bytes in a millisecond, 100 ms later at the
                // earliest. The rest is for a new line, and for a busy computer.
                assertThat(line.carried.get() - before).isLessThan(153_000 + 3 * Pace.LOT + 6_000 - 60 * (cutAt - 250).coerceAtLeast(0))
            }
        }
    }

    /** As over Tor: some 0.7 s there and back, and 65 kB in a second. */
    @Test fun `a member's photo is with the others one time there and back sooner on each line`() = runBlocking {
        withTimeout(60_000) {
            val hub = host(real = true)
            val all = listOf("Ann", "Bob").map { Somebody(it, real = true) }
            var straight = 0
            for (one in all) {
                one.on()
                val way = hub.way()
                until { directory[way.address] != null }
                if (straight == 0) straight = directory[way.address]!!
                directory[way.address] = SlowLine(straight, oneWay = 350, width = 65).localPort
                one.group = one.hall.joinWith(way, one.name, false)!!
                until { one.there && one.disk.saved.links.single().oldKey == null }
            }
            val from = System.nanoTime()
            all[0].send(90_000)
            until { hub.reads().size == 1 }
            val there = ms(from)
            until { all[1].reads().size == 1 && hub.owed().isEmpty() && all[0].engine.notes.notes.value.single().delivered }
            println("A photo of 90 kB: $there ms to the host, ${ms(from)} ms to the other")
            until { hub.phone.logged.any { it.startsWith("Photo: ") } && all[0].phone.logged.any { it.startsWith("Photo: ") } }
            // Nothing of whose it was, nor what it is called.
            val said = (hub.phone.logged + all[0].phone.logged).filter { it.startsWith("Photo: ") }
            println(said)
            for (line in said) assertThat(line).matches("Photo: 90 kB there in \\d+ ms, \\d+ kB/s. There and back (\\d+|\\?) ms, other lines (\\d+|\\?)")
            assertThat(said).hasSize(2)
        }
    }

    private fun Phone.note() = engine.notes.notes.value.single()

    private companion object { const val FULL = 16 * (NoteBook.PIECE + 2 + 13) }
}
