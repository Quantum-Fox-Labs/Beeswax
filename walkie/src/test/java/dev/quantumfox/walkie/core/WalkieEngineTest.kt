package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Two whole engines talking over real sockets, with Tor's place taken by a phone book. */
class WalkieEngineTest : PhonesTest() {

    private fun picture(size: Int) = Picture.of(byteArrayOf(-1, 0xD8.toByte(), -1) + Random.nextBytes(size - 3))!!
    private fun Phone.sees() = engine.pictures.of(only.contact.id)?.mark

    @Test fun `a picture reaches the other phone, changes, and is taken away`() = test {
        val (a, b) = pair()
        val first = picture(Picture.MOST_BYTES); val second = picture(1_900); val theirs = picture(5_000)
        a.engine.setPicture(first); until { b.sees() == first.mark }
        assertThat(b.faces.saved[b.only.contact.id]).isEqualTo(first.jpeg)
        assertThat(a.sees()).isNull()
        b.engine.setPicture(theirs); until { a.sees() == theirs.mark }
        a.engine.setPicture(second); until { b.sees() == second.mark }
        a.engine.setPicture(null); until { b.sees() == null }
        assertThat(b.faces.saved.keys).containsExactly(PictureBook.ME)
    }

    @Test fun `a picture chosen while apart arrives on the next line, and stays after a restart`() = test {
        val (a, b) = pair()
        b.engine.stop()
        val face = picture(20_000)
        a.engine.setPicture(face)
        val b2 = Phone(b.store, b.notes, b.faces)
        b2.engine.start(); until { b2.sees() == face.mark }
        b2.engine.stop()
        val b3 = Phone(b.store, b.notes, b.faces)
        b3.engine.load()
        assertThat(b3.sees()).isEqualTo(face.mark)
    }

    @Test fun `a picture that cannot be opened at first is not taken away from the other phone`() = test {
        val (a, b) = pair()
        val face = picture(20_000)
        a.engine.setPicture(face); until { b.sees() == face.mark }
        a.engine.stop()
        a.faces.closed.set(1_000)
        val again = Phone(a.store, a.notes, a.faces)
        again.engine.start(); again.connected(); b.connected()
        delay(100)
        assertThat(again.engine.pictures.mine).isNull()
        assertThat(b.sees()).isEqualTo(face.mark)
        a.faces.closed.set(0)
        // What it does every half a minute.
        again.engine.onThread { WalkieEngine::class.java.getDeclaredMethod("tidy").run { isAccessible = true; invoke(again.engine) }; Unit }
        until { again.engine.pictures.mine?.mark == face.mark }
        assertThat(b.sees()).isEqualTo(face.mark)
    }

    @Test fun `burning a channel takes the picture from both phones`() = test {
        val (a, b) = pair()
        val pa = picture(3_000); val pb = picture(3_000)
        a.engine.setPicture(pa); b.engine.setPicture(pb)
        until { a.sees() == pb.mark && b.sees() == pa.mark }
        a.engine.burn(a.only.contact.id)
        until { b.store.saved.isEmpty() && a.store.saved.isEmpty() }
        assertThat(a.faces.saved.keys).containsExactly(PictureBook.ME)
        assertThat(b.faces.saved.keys).containsExactly(PictureBook.ME)
    }

    @Test fun `an invite makes a channel with matching codes and a new key`() = test {
        val (a, b) = pair()
        val ca = a.only.contact; val cb = b.only.contact
        assertThat(ca.met && cb.met).isTrue()
        assertThat(ca.code).isEqualTo(cb.code)
        assertThat(ca.key).isEqualTo(cb.key)
    }

    @Test fun `speech arrives in order in both directions and measures the delay`() = test {
        val (a, b) = pair()
        val talk = a.engine.talk(a.only.contact.id)!!
        val words = List(200) { "w$it" }
        words.forEach { talk.packet(it.toByteArray()) }
        talk.end()
        until { b.ear.heard.lastOrNull() == "end" }
        assertThat(b.ear.heard).containsExactlyElementsIn(listOf("start") + words + "end").inOrder()
        b.engine.talk(b.only.contact.id)!!.apply { packet("hi".toByteArray()); end() }
        until { a.ear.heard.toList() == listOf("start", "hi", "end") }
        until { a.only.delayMs != null && b.only.delayMs != null }
    }

    @Test fun `an invite works once`() = test {
        val a = Phone(); val b = Phone(); val c = Phone()
        phones.forEach { it.engine.start() }
        val invite = a.invite()
        b.engine.join(invite, "A"); a.connected(); b.connected()
        c.engine.join(invite, "A")
        c.engine.contacts.first { it.single().status == LinkStatus.REFUSED }
        assertThat(c.only.contact.met).isFalse()
        assertThat(a.only.status).isEqualTo(LinkStatus.CONNECTED)
    }

    @Test fun `an old or own invite is turned down`() = test {
        val a = Phone(); val b = Phone()
        a.engine.start(); b.engine.start()
        val invite = a.invite()
        assertThat(a.engine.join(invite, "me").problem).isEqualTo(WalkieEngine.JoinProblem.OWN)
        b.clock += WalkieEngine.INVITE_LIFE_MS + 1000
        assertThat(b.engine.join(invite, "late").problem).isEqualTo(WalkieEngine.JoinProblem.EXPIRED)
    }

    @Test fun `a dropped line is dialled again`() = test {
        val (a, b) = pair()
        repeat(3) {
            val before = b.net.dials
            b.net.cutEverything()
            until { b.net.dials > before }
            until { a.only.status == LinkStatus.CONNECTED && b.only.status == LinkStatus.CONNECTED }
        }
        val talk = b.engine.talk(b.only.contact.id)!!
        talk.packet("still here".toByteArray())
        talk.end()
        until { "still here" in a.ear.heard }
    }

    @Test fun `a call that is never answered does not hold up the next`() = test {
        // Long enough for the call that is answered to come about before the next would be made, also on a busy machine.
        val (a, b) = pair(callAgainMs = 1_000)
        b.net.unanswered.set(2)
        val before = b.net.dials
        b.net.cutEverything()
        until { b.net.dials == before + 3 }
        until { a.only.status == LinkStatus.CONNECTED && b.only.status == LinkStatus.CONNECTED }
        // The two that were left hanging have been hung up, and nobody calls any more.
        delay(1_500)
        assertThat(b.net.dials).isEqualTo(before + 3)
        a.engine.talk(a.only.contact.id)!!.apply { packet("hi".toByteArray()); end() }
        until { b.ear.heard.contains("hi") }
    }

    @Test fun `losing the network ends the line and getting it back restores it`() = test {
        val (a, b) = pair()
        b.net.online.value = null
        b.engine.contacts.first { it.single().status == LinkStatus.WAITING_FOR_NETWORK }
        b.net.online.value = 1
        b.connected(); a.connected()
    }

    @Test fun `a caller back on a network goes by what it knew, and soon looks again if that fails`() = test {
        val (_, b) = pair()
        b.net.asked.clear()
        b.net.online.value = null
        b.engine.contacts.first { it.single().status == LinkStatus.WAITING_FOR_NETWORK }
        b.net.unanswered.set(1)
        b.net.online.value = 1
        b.connected()
        assertThat(b.net.asked).containsExactly(OnionNet.Where.REMEMBERED, OnionNet.Where.AFRESH).inOrder()
    }

    @Test fun `tor restarting on the host publishes the address again`() = test {
        val (a, b) = pair()
        a.net.online.value = null
        directory.clear()
        b.net.cutEverything()
        a.net.online.value = 2
        until { directory.isNotEmpty() }
        until { a.only.status == LinkStatus.CONNECTED && b.only.status == LinkStatus.CONNECTED }
    }

    @Test fun `both phones restarting find each other again`() = test {
        val (a, b) = pair()
        a.engine.stop(); b.engine.stop()
        val a2 = Phone(a.store); val b2 = Phone(b.store)
        a2.engine.start(); b2.engine.start()
        a2.connected(); b2.connected()
    }

    @Test fun `a first meeting cut off before the host heard the end is finished later`() = test {
        val (a, b) = pair()
        a.engine.stop(); b.engine.stop()
        // Exactly what is on disk if the last message of the first meeting was lost: the
        // caller has moved on to a new key, the host still has the invite's.
        val invited = ByteArray(32) { 9 }
        val host = MemoryStore(a.store.saved.map { it.copy(key = invited, met = false, inviteExpiresAt = System.currentTimeMillis() + 60_000) })
        val caller = MemoryStore(b.store.saved.map { it.copy(oldKey = invited) })
        val a2 = Phone(host); val b2 = Phone(caller)
        a2.engine.start(); b2.engine.start()
        a2.connected(); b2.connected()
        until { b2.only.contact.oldKey == null }
        assertThat(a2.only.contact.key).isEqualTo(b2.only.contact.key)
        assertThat(a2.only.contact.code).isEqualTo(b2.only.contact.code)
        // And the key must not move again on the next call.
        val key = b2.only.contact.key
        val before = b2.net.dials
        b2.net.cutEverything()
        until { b2.net.dials > before }
        until { a2.only.status == LinkStatus.CONNECTED && b2.only.status == LinkStatus.CONNECTED }
        assertThat(b2.only.contact.key).isEqualTo(key)
    }

    /** Contacts from before ML-KEM have no word of it on disk; they must not have to pair again. */
    @Test fun `contacts from an earlier version move to post-quantum by themselves`() = test {
        val (a, b) = pair()
        assertThat(a.only.contact.hybrid && b.only.contact.hybrid).isTrue()
        a.engine.stop(); b.engine.stop()
        fun early(s: MemoryStore) = MemoryStore(s.saved.map { Contact.fromJson(it.toJson().apply { remove("hybrid") }) })
        val a2 = Phone(early(a.store)); val b2 = Phone(early(b.store))
        assertThat(a2.store.saved.single().hybrid || b2.store.saved.single().hybrid).isFalse()
        a2.engine.start(); until { directory.isNotEmpty() }; b2.engine.start()
        a2.connected(); b2.connected()
        until { a2.store.saved.single().hybrid && b2.store.saved.single().hybrid }
        assertThat(b2.net.dials).isEqualTo(1)
        assertThat(b2.only.contact.key).isEqualTo(b.store.saved.single().key)
        assertThat(b2.only.contact.code).isEqualTo(a2.only.contact.code)
    }

    /** What an earlier version does with the new opening: checks it, and hangs up. */
    @Test fun `an earlier version on the other phone is still reached, until it is known to do better`() = test {
        val (a, b) = pair()
        a.engine.stop()
        val key = b.only.contact.key
        val met = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        java.net.ServerSocket(0).use { early ->
            kotlin.concurrent.thread(isDaemon = true) {
                runCatching {
                    while (true) early.accept().use { s ->
                        val input = java.io.PushbackInputStream(s.getInputStream(), 101)
                        val opening = ByteArray(101).also { java.io.DataInputStream(input).readFully(it) }
                        if (opening[3] == '1'.code.toByte()) {
                            input.unread(opening)
                            met += runCatching { Handshake.answer(input, s.getOutputStream(), key) }.isSuccess
                            Thread.sleep(200)
                        }
                    }
                }
            }
            directory[b.only.contact.address] = early.localPort
            // Known to do ML-KEM: only refusals, however often it calls.
            b.net.cutEverything()
            b.engine.contacts.first { it.single().status == LinkStatus.REFUSED }
            assertThat(met).isEmpty()
            b.engine.stop()
            // Not known to: the second call gets through.
            val b2 = Phone(MemoryStore(b.store.saved.map { it.copy(hybrid = false) }))
            b2.engine.start(); b2.connected()
            assertThat(met.poll(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue()
            assertThat(b2.only.contact.hybrid).isFalse()
        }
    }

    @Test fun `either side can burn, and it goes from both`() = test {
        for (hostBurns in listOf(true, false)) {
            val (a, b) = pair()
            val burner = if (hostBurns) a else b
            burner.engine.burn(burner.only.contact.id)
            until { a.store.saved.isEmpty() && b.store.saved.isEmpty() }
            assertThat(a.engine.contacts.value).isEmpty()
            assertThat(b.engine.contacts.value).isEmpty()
            a.engine.stop(); b.engine.stop()
        }
    }

    @Test fun `a burn is seen through when the screen that asked for it is gone`() = test {
        for (late in listOf(false, true)) {
            val (a, b) = pair()
            a.engine.talk(a.only.contact.id)!!.apply { words(20).forEach { packet(it.toByteArray()) }; end() }
            until { b.engine.notes.notes.value.any { it.whole } }
            val screen = CoroutineScope(Dispatchers.Default)
            // Before it has begun, or in the middle of the deleting.
            val busy = java.util.concurrent.CountDownLatch(1)
            val id = a.only.contact.id
            if (late) a.notes.deleted = { screen.cancel() }
            else CoroutineScope(Dispatchers.Default).launch { a.engine.onThread { busy.await() } }.also { delay(100) }
            screen.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { a.engine.burn(id) }
            if (!late) { screen.cancel(); busy.countDown() }
            until { a.store.saved.isEmpty() && b.store.saved.isEmpty() }
            assertThat(a.notes.about).isEmpty(); assertThat(b.notes.about).isEmpty()
            a.engine.stop(); b.engine.stop()
        }
    }

    @Test fun `what is begun just as the other phone burns does not stay behind`() = test {
        val (a, b) = pair()
        val id = b.only.contact.id
        a.engine.talk(a.only.contact.id)!!.apply { words(20).forEach { packet(it.toByteArray()) }; end() }
        until { b.engine.notes.notes.value.any { it.whole } }
        val pressed = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        val said = java.util.concurrent.CopyOnWriteArrayList<WalkieEngine.Talk>()
        // It has to wait until the others are deleted, and is then the only one.
        b.notes.deleted = { if (pressed.isEmpty()) pressed += kotlin.concurrent.thread { b.engine.talk(id)?.let(said::add) }.also { Thread.sleep(100) } }
        b.store.saving = { pressed.forEach { it.join(5_000) } }
        a.engine.burn(a.only.contact.id)
        until { b.store.saved.isEmpty() && pressed.isNotEmpty() }
        said.forEach { talk -> words(20).forEach { talk.packet(it.toByteArray()) }; talk.end() }
        delay(200)
        assertThat(b.notes.about).isEmpty()
        assertThat(b.engine.notes.notes.value).isEmpty()
    }

    @Test fun `one that asks to be called again and again is called again once in a while`() = test {
        // Slow to call a line dead, or a computer that is busy for a moment would be a reason to call too.
        fun patient() = Phone(pingEveryMs = 2_000, deadAfterMs = 60_000)
        val (a, b) = pair(new = ::patient)
        suspend fun asks(ms: Long) { val until = System.nanoTime() + ms * 1_000_000; while (System.nanoTime() < until) { a.net.moves.value++; delay(50) } }
        asks(2_000)
        // At once the first time, as when somebody moves.
        assertThat(b.net.sockets).hasSize(2)
        assertThat(b.only.status).isEqualTo(LinkStatus.CONNECTED)
        // Somebody who moves twice in one evening is called at once both times.
        val (c, d) = pair(new = ::patient)
        for (n in 2..3) { c.net.moves.value++; until { d.net.sockets.size == n }; d.ahead += 21_000 }
        d.connected()
    }

    @Test fun `a phone that was off learns of the burn when it is back`() = test {
        val (a, b) = pair()
        a.engine.stop()
        b.engine.burn(b.only.contact.id)
        assertThat(b.engine.contacts.value).isEmpty()
        assertThat(b.store.saved.single().name).isEmpty()
        val a2 = Phone(a.store)
        a2.engine.start()
        until { a2.store.saved.isEmpty() && b.store.saved.isEmpty() }
    }

    @Test fun `a phone that never comes back is told for as long as was set, and no longer`() = test {
        val (a, b) = pair()
        a.engine.stop()
        b.engine.burn(b.only.contact.id)
        b.engine.stop()
        val day = 24 * hour
        // Started anew each time, as that is when it looks.
        suspend fun later(after: Long, tellForMs: Long) = Phone(MemoryStore(b.store.saved), tellForMs = tellForMs).also { it.clock = b.clock + after; it.engine.start() }
        val still = listOf(later(6 * day, tellForMs = 7 * day), later(8 * day, tellForMs = 30 * day))
        later(8 * day, tellForMs = 7 * day).let { until { it.store.saved.isEmpty() } }
        later(31 * day, tellForMs = 30 * day).let { until { it.store.saved.isEmpty() } }
        delay(300)
        assertThat(still.map { it.store.saved.size }).containsExactly(1, 1)
    }

    @Test fun `a line that goes quiet without closing is noticed`() = test {
        val (a, b) = pair()
        // The host stops without its sockets closing, as when a phone loses power: a
        // stand-in that accepts and says nothing.
        a.engine.stop()
        java.net.ServerSocket(0).use { silent ->
            directory[b.only.contact.address] = silent.localPort
            b.net.cutEverything()
            b.engine.contacts.first { it.single().status != LinkStatus.CONNECTED }
            assertThat(b.engine.talk(b.only.contact.id)).isNull()
        }
    }

    /** Passes everything on until it is told to stop, without ever closing. */
    private class Stall(private val to: Int) : AutoCloseable {
        private val server = java.net.ServerSocket(0)
        val port get() = server.localPort
        @Volatile var stalled = false
        init {
            kotlin.concurrent.thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val near = server.accept()
                        val far = Socket("127.0.0.1", to)
                        pass(near, far); pass(far, near)
                    }
                }
            }
        }
        private fun pass(from: Socket, into: Socket) = kotlin.concurrent.thread(isDaemon = true) {
            runCatching {
                val some = ByteArray(4096)
                while (true) {
                    val n = from.getInputStream().read(some)
                    if (n < 0) break
                    while (stalled) Thread.sleep(2)
                    into.getOutputStream().write(some, 0, n)
                }
            }
            runCatching { from.close(); into.close() }
        }
        override fun close() { stalled = false; server.close() }
    }

    @Test fun `a stalled line is called weak first, then well again or lost`() = test {
        val (_, b) = pair()
        val address = b.only.contact.address
        Stall(directory[address]!!).use { line ->
            directory[address] = line.port
            b.net.cutEverything()
            b.engine.contacts.first { it.single().status != LinkStatus.CONNECTED }
            b.connected()
            assertThat(b.only.quiet).isFalse()

            line.stalled = true
            b.engine.contacts.first { it.single().quiet }
            assertThat(b.only.status).isEqualTo(LinkStatus.CONNECTED)
            line.stalled = false
            b.engine.contacts.first { !it.single().quiet }
            assertThat(b.only.status).isEqualTo(LinkStatus.CONNECTED)

            line.stalled = true
            b.engine.contacts.first { it.single().status != LinkStatus.CONNECTED }
            assertThat(b.only.quiet).isFalse()
        }
    }

    @Test fun `a silent line is replaced by a new one without being cut first`() = test {
        val (a, b) = pair()
        val address = b.only.contact.address
        val real = directory[address]!!
        Stall(real).use { line ->
            directory[address] = line.port
            b.net.cutEverything()
            b.engine.contacts.first { it.single().status != LinkStatus.CONNECTED }
            b.connected(); a.connected()
            directory[address] = real
            line.stalled = true
            b.engine.contacts.first { it.single().quiet }
            // Never anything but connected on the way to the new line.
            val seen = b.engine.contacts.first { l -> l.single().let { !it.quiet || it.status != LinkStatus.CONNECTED } }
            assertThat(seen.single().status).isEqualTo(LinkStatus.CONNECTED)
            b.engine.talk(b.only.contact.id)!!.apply { packet("still here".toByteArray()); end() }
            until { a.ear.heard.contains("still here") }
        }
    }

    @Test fun `a line that was only slow is kept, and the call for another given up`() = test {
        val (_, b) = pair()
        val address = b.only.contact.address
        Stall(directory[address]!!).use { line ->
            directory[address] = line.port
            b.net.cutEverything()
            b.engine.contacts.first { it.single().status != LinkStatus.CONNECTED }
            b.connected()
            val before = b.net.dials
            b.net.unanswered.set(100)
            line.stalled = true
            until { b.net.dials > before }
            line.stalled = false
            b.engine.contacts.first { !it.single().quiet }
            val then = b.net.dials
            delay(700)
            assertThat(b.net.dials).isEqualTo(then)
            assertThat(b.only.status).isEqualTo(LinkStatus.CONNECTED)
        }
    }

    /** Every status seen on either phone until [phone] has a new line. */
    private suspend fun moves(mover: Phone, caller: Phone, other: Phone) {
        val seen = CopyOnWriteArrayList<LinkStatus>()
        val watching = listOf(caller, other).map { p -> CoroutineScope(Dispatchers.Default).launch { p.engine.contacts.collect { l -> seen += l.single().status } } }
        val before = caller.net.dials
        mover.net.moves.value++
        until { caller.net.sockets.size == 2 }
        until { caller.net.sockets.first().isClosed }
        caller.engine.talk(caller.only.contact.id)!!.apply { packet("after".toByteArray()); end() }
        until { other.ear.heard.contains("after") }
        watching.forEach { it.cancel() }
        assertThat(caller.net.dials).isGreaterThan(before)
        assertThat(seen.toSet()).containsExactly(LinkStatus.CONNECTED)
    }

    @Test fun `a caller that moves changes lines without being cut off`() = test { val (a, b) = pair(); moves(b, b, a) }

    @Test fun `a host that moves is called again without being cut off`() = test { val (a, b) = pair(); moves(a, b, a) }

    @Test fun `a move waits for whoever is speaking`() = test {
        val (a, b) = pair()
        val talk = a.engine.talk(a.only.contact.id)!!
        talk.packet("one".toByteArray())
        until { b.ear.heard.contains("start") }
        a.net.moves.value++
        delay(300)
        assertThat(b.net.sockets).hasSize(1)
        talk.packet("two".toByteArray())
        talk.end()
        until { b.net.sockets.size == 2 }
        assertThat(b.ear.heard.toList()).containsAtLeast("start", "one", "two", "end").inOrder()
    }

    // ---- voice notes ----

    private fun words(n: Int, size: Int = 60) = List(n) { i -> "w$i-".padEnd(size, 'x') }
    private fun Phone.said(): List<List<String>> =
        engine.notes.notes.value.map { n -> engine.notes.audio(n.id).map { String(it) } }
    private fun Phone.note() = engine.notes.notes.value.single()
    private suspend fun arrived(from: Phone, to: Phone, words: List<String>) {
        until { from.engine.notes.notes.value.isNotEmpty() && from.engine.notes.notes.value.all { it.delivered } }
        assertThat(to.said()).containsExactly(words)
        assertThat(to.note().whole).isTrue()
        assertThat(from.said()).containsExactly(words)
    }

    @Test fun `what is said is kept whole on both phones`() = test {
        val (a, b) = pair()
        val words = words(100)
        a.engine.talk(a.only.contact.id)!!.apply { words.forEach { packet(it.toByteArray()) }; end() }
        arrived(a, b, words)
        assertThat(b.note().heard).isTrue()
        assertThat(b.note().mine).isFalse()
    }

    @Test fun `a note cut off by the line is made whole on the next one`() = test {
        val (a, b) = pair()
        for ((from, to) in listOf(a to b, b to a)) {
            val words = words(700, 120)
            val talk = from.engine.talk(from.only.contact.id)!!
            words.forEachIndexed { i, w ->
                if (i == 300) { until { to.engine.notes.notes.value.any { !it.mine && it.count > 50 } }; b.net.cutEverything() }
                talk.packet(w.toByteArray())
            }
            talk.end()
            arrived(from, to, words)
            // The end was not heard as it was spoken, so it counts as new.
            assertThat(to.note().heard).isFalse()
            from.engine.burnNote(from.note().id)
            until { a.notes.about.isEmpty() && b.notes.about.isEmpty() }
        }
    }

    private suspend fun Phone.send(film: ByteArray) = engine.sendFile(only.contact.id, Kind.VIDEO, film, 9_000, clock)
    private fun Phone.film(id: String) = engine.notes.audio(id).fold(ByteArray(0)) { all, piece -> all + piece }

    @Test fun `a video arrives whole, is new until watched, and burns on both phones`() = test {
        val (a, b) = pair()
        val film = Random.nextBytes(400_000)
        a.send(film)
        until { a.note().delivered }
        val theirs = b.note()
        assertThat(b.film(theirs.id)).isEqualTo(film)
        assertThat(theirs.video && theirs.whole && theirs.waiting).isTrue()
        assertThat(theirs.durationMs).isEqualTo(9_000)
        assertThat(b.ear.heard).isEmpty()
        b.engine.burnNote(theirs.id)
        until { a.notes.about.isEmpty() && b.notes.about.isEmpty() }
    }

    private suspend fun Phone.sendPhoto(file: ByteArray) = engine.sendFile(only.contact.id, Kind.PHOTO, file, 0, clock)

    @Test fun `a photo arrives whole and as a photo, is new until opened, and burns on both phones`() = test {
        val (a, b) = pair()
        val file = Random.nextBytes(180_000)
        a.sendPhoto(file)
        until { a.note().delivered }
        val theirs = b.note()
        assertThat(b.film(theirs.id)).isEqualTo(file)
        assertThat(theirs.photo && !theirs.video && theirs.whole && theirs.waiting).isTrue()
        assertThat(theirs.durationMs).isEqualTo(0)
        assertThat(b.ear.heard).isEmpty()
        // Also after a restart.
        val b2 = Phone(b.store, b.notes); b.engine.stop(); b2.engine.load()
        assertThat(b2.note()).isEqualTo(theirs)
        b2.engine.start()
        b2.connected()
        b2.engine.burnNote(theirs.id)
        until { a.notes.about.isEmpty() && b.notes.about.isEmpty() }
    }

    private suspend fun Phone.type(text: String) = engine.sendFile(only.contact.id, Kind.TEXT, text.toByteArray(), 0, clock)
    private fun Phone.read(id: String) = String(film(id))

    @Test fun `what is typed arrives as it was typed, in order, new until read, and burns on both phones`() = test {
        val (a, b) = pair()
        val long = "Žluťoučký 🐝 ".repeat(300)
        a.type("One\nline"); a.clock++; a.type(long); a.clock++; a.type("Three")
        until { a.engine.notes.notes.value.count { it.delivered } == 3 }
        val theirs = b.engine.notes.notes.value
        assertThat(theirs.map { b.read(it.id) }).containsExactly("One\nline", long, "Three").inOrder()
        assertThat(theirs.all { it.text && it.waiting && it.whole }).isTrue()
        assertThat(b.ear.heard).isEmpty()
        b.engine.burnNote(theirs[0].id)
        until { a.engine.notes.notes.value.size == 2 }
    }

    @Test fun `typed with nobody on the line, it goes on the next one`() = test {
        val (a, b) = pair()
        b.engine.stop()
        until { a.only.status != LinkStatus.CONNECTED }
        a.type("Later")
        val b2 = Phone(b.store, b.notes); b2.engine.load(); b2.engine.start()
        until { b2.notes.about.isNotEmpty() && a.note().delivered }
        assertThat(b2.read(b2.note().id)).isEqualTo("Later")
    }

    @Test fun `what waits to be sent goes in the order it was typed, also after a restart of this phone`() = test {
        val (a, b) = pair()
        a.engine.stop()
        val typed = List(12) { "Line $it" }
        typed.forEach { a.type(it); a.clock += 1_000 }
        // From the disk it comes in no order at all.
        val a2 = Phone(a.store, a.notes); a2.clock = a.clock
        a2.engine.load(); a2.engine.start()
        until { a2.engine.notes.notes.value.let { l -> l.size == typed.size && l.all { it.delivered } } }
        assertThat(b.engine.notes.notes.value.map { b.read(it.id) }).containsExactlyElementsIn(typed).inOrder()
    }

    @Test fun `typed before the contacts are open, it is kept and not thrown away`() = test {
        val (a, _) = pair()
        val id = a.only.contact.id
        a.engine.stop()
        a.store.closed.set(1)
        val a2 = Phone(a.store, a.notes)
        assertThat(a2.engine.sendFile(id, Kind.TEXT, "Early".toByteArray(), 0, a2.clock)).isTrue()
        assertThat(a2.read(a2.note().id)).isEqualTo("Early")
    }

    @Test fun `of two files one is on its way at a time, also when the first stood still for a while`() = test {
        withPeer(Phone(stalledMs = 300)) { a, peer ->
            val files = List(2) { Random.nextBytes(400_000) }
            files.forEachIndexed { i, file -> a.engine.sendFile(a.only.contact.id, Kind.FILE, file, 0, a.clock + i, "f$i") }
            val held = LinkedHashMap<String, Int>()
            val order = ArrayList<String>()
            var stood = false
            while (a.engine.notes.notes.value.any { !it.delivered }) {
                val frame = peer.next()
                val key = frame.body.copyOf(8)
                val id = key.joinToString("") { "%02x".format(it) }
                if (frame.type == FrameType.FILE_OFFER) {
                    peer.has(key, held.getOrPut(id) { 0 })
                    // The answer about the first comes only now that the second is on its way.
                    if (held.size == 2 && !stood) { stood = true; held.keys.first().let { peer.has(it.chunked(2).map { h -> h.toInt(16).toByte() }.toByteArray(), held.getValue(it)) } }
                } else if (frame.type == FrameType.NOTE_PART) {
                    val body = ByteBuffer.wrap(frame.body, 8, frame.body.size - 8)
                    val start = body.int; val answer = body.get() == 1.toByte()
                    var n = 0
                    while (body.remaining() >= 2) { val size = body.short.toInt(); body.position(body.position() + size); n++ }
                    if (start == held[id]) held[id] = start + n
                    if (order.lastOrNull() != id) order += id
                    if (answer && (stood || held.size > 1 || held.getValue(id) < 60)) peer.has(key, held.getValue(id))
                }
                if (held.isNotEmpty() && held.values.all { it >= 211 }) { peer.answers(); break }
            }
            assertThat(stood).isTrue()
            // The first, the second to its end, and then the rest of the first.
            assertThat(order).hasSize(3)
            assertThat(a.notes.reads.get()).isAtMost(4)
        }
    }

    @Test fun `a file arrives whole with its name, and what is typed meanwhile does not wait for it`() = test {
        val (a, b) = pair()
        val file = Random.nextBytes(3_000_000)
        a.engine.sendFile(a.only.contact.id, Kind.FILE, file, 0, a.clock, "Report final.pdf")
        a.type("Here it comes")
        until { b.engine.notes.notes.value.any { it.text && it.whole } }
        assertThat(b.engine.notes.notes.value.any { it.file && it.whole }).isFalse()
        until { b.engine.notes.notes.value.any { it.file && it.whole } && a.engine.notes.notes.value.all { it.delivered } }
        val theirs = b.engine.notes.notes.value.single { it.file }
        assertThat(theirs.name).isEqualTo("Report final.pdf")
        assertThat(theirs.size).isEqualTo(3_000_000)
        assertThat(b.film(theirs.id)).isEqualTo(file)
        // And after a restart.
        val b2 = Phone(b.store, b.notes); b.engine.stop(); b2.engine.load()
        assertThat(b2.engine.notes.of(theirs.id)).isEqualTo(theirs)
    }

    @Test fun `too large a file is not taken, from here or from there`() = test {
        val (a, b) = pair()
        assertThat(a.engine.sendFile(a.only.contact.id, Kind.FILE, ByteArray(NoteBook.FILE_MOST + 4_000), 0, a.clock, "x")).isFalse()
        assertThat(a.engine.notes.notes.value).isEmpty()
        val id = "0102030405060708"
        assertThat(b.engine.notes.incoming(id, b.only.contact.id, Quality.STANDARD, 0, heard = false, Kind.FILE, 0, "x", 5)).isTrue()
        assertThat(b.engine.notes.ended(id, 1_000_000)).isEqualTo(NoteBook.GONE)
        assertThat(b.engine.notes.of(id)).isNull()
    }

    @Test fun `a photo that has been opened burns by itself in time, and one that has not stays`() = test {
        val (a, b) = pair()
        repeat(2) { a.sendPhoto(Random.nextBytes(3_000)) }
        until { b.engine.notes.notes.value.count { it.whole } == 2 }
        val (seen, unseen) = b.engine.notes.notes.value.map { it.id }
        b.engine.notes.heard(seen); b.engine.notes.finished(seen)
        b.burnAfter = hour; b.clock += 2 * hour
        b.engine.burnDue()
        assertThat(b.engine.notes.notes.value.map { it.id }).containsExactly(unseen)
    }

    @Test fun `on a new line a photo goes last, as a version from before says nothing about it`() = test {
        val (a, b) = pair()
        b.engine.stop()
        until { a.only.status != LinkStatus.CONNECTED }
        a.sendPhoto(Random.nextBytes(5_000)); a.send(Random.nextBytes(5_000))
        assertThat(a.engine.notes.undelivered(a.only.contact.id).sortedBy { it.kind }.map { it.kind }).containsExactly(Kind.VIDEO, Kind.PHOTO).inOrder()
        Peer(a, b.store.saved.single().key).use { peer -> assertThat(peer.next().type).isEqualTo(FrameType.VIDEO_OFFER) }
    }

    @Test fun `a video cut off goes on where it stopped, and does not count until all of it is here`() = test {
        val (a, b) = pair()
        val film = Random.nextBytes(1_400_000)
        // On a fast computer all of it could be here between two looks, so nothing more is read until the line is cut.
        val cut = CountDownLatch(1)
        b.net.touched = { if (it == "read" && b.engine.notes.notes.value.any { n -> n.count >= 60 }) cut.await(10, TimeUnit.SECONDS) }
        a.send(film)
        until { b.engine.notes.notes.value.any { it.count >= 60 } }
        val part = b.note()
        assertThat(part.whole).isFalse()
        assertThat(part.waiting || part.playable).isFalse()
        assertThat(b.engine.notes.notes.value.left { false }).isEmpty()
        b.net.cutEverything()
        b.net.touched = {}
        cut.countDown()
        until { a.note().delivered }
        assertThat(b.film(b.note().id)).isEqualTo(film)
        val b2 = Phone(b.store, b.notes); b.engine.stop(); b2.engine.load()
        assertThat(b2.note().waiting).isTrue()
    }

    @Test fun `speech gets through while a video is on its way, and a tiny one is kept`() = test {
        val (a, b) = pair()
        val film = Random.nextBytes(1_400_000)
        a.send(film); a.send(Random.nextBytes(700))
        val words = words(40)
        a.engine.talk(a.only.contact.id)!!.apply { words.forEach { packet(it.toByteArray()) }; end() }
        until { a.engine.notes.notes.value.let { l -> l.size == 3 && l.all { it.delivered } } }
        assertThat(b.engine.notes.notes.value.count { it.whole }).isEqualTo(3)
        // On a busy computer the line may be replaced afterwards, and that says "end" once more.
        assertThat(b.ear.heard.take(words.size + 2)).containsExactlyElementsIn(listOf("start") + words + "end").inOrder()
    }

    @Test fun `a line that keeps dropping still delivers in the end`() = test {
        val (a, b) = pair()
        val words = words(1_000, 420)
        val talk = b.engine.talk(b.only.contact.id)!!
        words.forEachIndexed { i, w -> if (i == 100) b.net.cutEverything(); talk.packet(w.toByteArray()) }
        talk.end()
        repeat(5) { delay(60); b.net.cutEverything() }
        arrived(b, a, words)
    }

    @Test fun `a note is finished after both phones have been restarted`() = test {
        val (a, b) = pair()
        val words = words(200)
        val talk = b.engine.talk(b.only.contact.id)!!
        words.forEachIndexed { i, w -> if (i == 120) a.engine.stop(); talk.packet(w.toByteArray()) }
        talk.end()
        b.engine.stop()
        assertThat(b.note().delivered).isFalse()
        val a2 = Phone(a.store, a.notes); val b2 = Phone(b.store, b.notes)
        a2.engine.start(); b2.engine.start()
        arrived(b2, a2, words)
    }

    @Test fun `a note nobody was listening to is kept as new`() = test {
        val (a, b) = pair()
        b.ear.listening = false
        a.engine.talk(a.only.contact.id)!!.apply { words(20).forEach { packet(it.toByteArray()) }; end() }
        until { b.engine.notes.notes.value.singleOrNull()?.whole == true }
        assertThat(b.note().heard).isFalse()
        b.engine.notes.heard(b.note().id)
        assertThat(b.note().heard).isTrue()
    }

    @Test fun `notes held up on the way keep the time each was spoken`() = test {
        val (a, b) = pair()
        val start = b.clock
        for (i in 1..3) {
            a.clock = start + i * 7_000
            b.clock = start + 30_000 // they all land half a minute later, together
            a.engine.talk(a.only.contact.id)!!.apply { words(20).forEach { packet(it.toByteArray()) }; end() }
        }
        until { b.engine.notes.notes.value.count { it.whole } == 3 }
        assertThat(b.engine.notes.notes.value.map { it.at }).containsExactly(start + 7_000, start + 14_000, start + 21_000).inOrder()
        assertThat(a.engine.notes.notes.value.map { it.at }).isEqualTo(b.engine.notes.notes.value.map { it.at })
    }

    @Test fun `a phone whose clock is wrong does not put its time on notes here`() = test {
        val (a, b) = pair()
        a.clock = b.clock + 3 * 3_600_000
        a.engine.talk(a.only.contact.id)!!.apply { words(20).forEach { packet(it.toByteArray()) }; end() }
        until { b.engine.notes.notes.value.singleOrNull()?.whole == true }
        assertThat(b.note().at).isEqualTo(b.clock)
    }

    @Test fun `a button only brushed leaves nothing`() = test {
        val (a, b) = pair()
        a.engine.talk(a.only.contact.id)!!.apply { packet(ByteArray(9)); end() }
        until { "end" in b.ear.heard }
        until { a.notes.about.isEmpty() && b.notes.about.isEmpty() }
    }

    @Test fun `a note burned while the other phone is off goes when it is back`() = test {
        val (a, b) = pair()
        val words = words(30)
        a.engine.talk(a.only.contact.id)!!.apply { words.forEach { packet(it.toByteArray()) }; end() }
        arrived(a, b, words)
        a.engine.stop()
        b.engine.burnNote(b.note().id)
        assertThat(b.engine.notes.notes.value).isEmpty()
        assertThat(b.notes.sound).isEmpty()
        val a2 = Phone(a.store, a.notes)
        a2.engine.start()
        until { a2.notes.about.isEmpty() && b.notes.about.isEmpty() }
        assertThat(a2.notes.sound).isEmpty()
    }

    private val hour = 3_600_000L
    private fun Phone.say() = engine.talk(only.contact.id)!!.apply { words(20).forEach { packet(it.toByteArray()) }; end() }

    @Test fun `with a time set a note heard goes from both phones once it is up, and not before`() = test {
        val (a, b) = pair()
        a.say(); arrived(a, b, words(20))
        b.burnAfter = hour
        // Taken in to be heard at once, but held back, by a phone call say.
        b.clock += 100 * hour; b.engine.burnDue()
        assertThat(b.said()).hasSize(1)
        b.engine.notes.finished(b.note().id)
        b.clock += hour - 60_000; b.engine.burnDue()
        assertThat(b.said()).hasSize(1)
        b.clock += 120_000
        b.inUse = b.note().id; b.engine.burnDue()
        assertThat(b.said()).hasSize(1)
        b.inUse = null; b.engine.burnDue()
        until { a.notes.about.isEmpty() && b.notes.about.isEmpty() }
        assertThat(a.notes.sound.isEmpty() && b.notes.sound.isEmpty()).isTrue()
    }

    @Test fun `one not heard yet waits, and its time begins when it is played`() = test {
        val (a, b) = pair()
        b.ear.listening = false
        a.say(); until { a.note().delivered && b.note().whole }
        for (phone in listOf(a, b)) { phone.clock += 100 * hour }
        b.burnAfter = hour; b.engine.burnDue()
        assertThat(b.note().waiting).isTrue()
        b.engine.notes.heard(b.note().id); b.clock += 100 * hour; b.engine.burnDue()
        assertThat(b.said()).hasSize(1)
        b.engine.notes.finished(b.note().id); b.engine.burnDue()
        assertThat(b.said()).hasSize(1)
        b.clock += hour; b.engine.burnDue()
        until { a.notes.about.isEmpty() && b.notes.about.isEmpty() }
    }

    @Test fun `what was said here goes from here, and from there only once it has been heard`() = test {
        val (a, b) = pair()
        b.ear.listening = false
        a.say(); until { a.note().delivered && b.note().whole }
        a.burnAfter = hour; a.clock += hour; b.clock += 50 * hour
        a.engine.burnDue()
        // Written down there, so nothing is left to tell.
        until { a.notes.about.isEmpty() && b.note().fadeMs == hour }
        b.engine.burnDue()
        assertThat(b.said()).containsExactly(words(20))
        // Also after a restart, and with nothing set on that phone.
        b.engine.stop()
        val b2 = Phone(b.store, b.notes); b2.clock = b.clock
        b2.engine.start(); b2.connected()
        b2.engine.notes.heard(b2.note().id); b2.engine.notes.finished(b2.note().id); b2.engine.burnDue()
        assertThat(b2.said()).hasSize(1)
        b2.clock += hour; b2.engine.burnDue()
        until { b2.notes.about.isEmpty() && a.notes.about.isEmpty() }
    }

    @Test fun `one that has not arrived is kept, and a phone that was off is told later`() = test {
        val (a, b) = pair()
        a.say(); arrived(a, b, words(20))
        a.burnAfter = hour
        b.engine.stop()
        until { a.only.status != LinkStatus.CONNECTED }
        val waiting = a.engine.notes.file(a.only.contact.id, Kind.VIDEO, ByteArray(900), 1_000, a.clock)!!
        a.clock += 100 * hour; a.engine.burnDue()
        assertThat(a.engine.notes.notes.value.map { it.id }).containsExactly(waiting)
        val b2 = Phone(b.store, b.notes); b2.clock = b.clock + 100 * hour
        b2.engine.start()
        until { a.engine.notes.notes.value.single().delivered && b2.engine.notes.notes.value.size == 2 }
        until { b2.engine.notes.notes.value.any { it.fadeMs == hour } }
        // The phone went off before it had been heard to its end, so it is new again, and its time only runs once it has been.
        val spoken = b2.engine.notes.notes.value.single { it.kind == Kind.VOICE }
        assertThat(spoken.waiting).isTrue()
        b2.engine.notes.heard(spoken.id); b2.engine.notes.finished(spoken.id)
        b2.clock += hour; b2.engine.burnDue()
        until { b2.engine.notes.notes.value.map { it.id } == listOf(waiting) && a.notes.about.keys == setOf(waiting) }
    }

    @Test fun `with nothing set no note ever goes by itself`() = test {
        val (a, b) = pair()
        a.say(); arrived(a, b, words(20))
        for (phone in listOf(a, b)) { phone.clock += 100_000 * hour; phone.engine.burnDue() }
        assertThat(a.said().size + b.said().size).isEqualTo(2)
    }

    @Test fun `the starting quality is for new contacts, invited or joined, and leaves the others alone`() = test {
        val a = Phone(); val b = Phone()
        a.engine.start(); b.engine.start()
        a.startsAt = Quality.HD; b.startsAt = Quality.SAVER
        b.engine.join(a.invite(), "A"); a.connected(); b.connected()
        assertThat(a.only.contact.quality).isEqualTo(Quality.HD)
        assertThat(b.only.contact.quality).isEqualTo(Quality.SAVER)
        a.startsAt = Quality.STANDARD; a.engine.invite("Next")
        assertThat(a.engine.contacts.value.map { it.contact.quality }).containsExactly(Quality.HD, Quality.STANDARD).inOrder()
    }

    @Test fun `burning a channel takes its notes from both phones`() = test {
        val (a, b) = pair()
        val words = words(30)
        a.engine.talk(a.only.contact.id)!!.apply { words.forEach { packet(it.toByteArray()) }; end() }
        arrived(a, b, words)
        a.engine.burn(a.only.contact.id)
        until { a.notes.about.isEmpty() && b.notes.about.isEmpty() && b.store.saved.isEmpty() }
    }

    @Test fun `two people speaking to one phone at once each arrive whole and apart`() = test {
        val hub = Phone(); val b = Phone(); val c = Phone()
        phones.forEach { it.engine.start() }
        for (other in listOf(b, c)) { other.engine.join(hub.invite(), "Hub"); other.connected() }
        until { hub.engine.contacts.value.count { it.status == LinkStatus.CONNECTED } == 2 }
        val said = listOf(b to words(200), c to words(200, 250))
        val talks = said.map { (p, w) -> p.engine.talk(p.only.contact.id)!! to w }
        for (i in 0 until 200) talks.forEach { (talk, w) -> talk.packet(w[i].toByteArray()) }
        talks.forEach { it.first.end() }
        until { hub.engine.notes.notes.value.let { l -> l.size == 2 && l.all { it.whole } } }
        val kept = hub.engine.notes.notes.value.map { n -> hub.engine.notes.audio(n.id).map { String(it) } }
        assertThat(kept).containsExactly(said[0].second, said[1].second)
    }

    @Test fun `a ring arrives, is answered, and can be called off`() = test {
        val (a, b) = pair()
        val toB = CopyOnWriteArrayList<String>(); val toA = CopyOnWriteArrayList<String>()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        scope.launch { b.engine.events.collect { if (it is WalkieEvent.Ring) toB += "ring ${it.on}" } }
        scope.launch { a.engine.events.collect { if (it is WalkieEvent.RingAnswer) toA += "seen ${it.seen}" } }
        delay(50)
        assertThat(a.engine.ring(a.only.contact.id, true)).isTrue()
        until { toB.size == 1 }
        b.engine.answerRing(b.only.contact.id, seen = false)
        b.engine.answerRing(b.only.contact.id, seen = true)
        until { toA.size == 2 }
        a.engine.ring(a.only.contact.id, false)
        until { toB.size == 2 }
        assertThat(toB).containsExactly("ring true", "ring false").inOrder()
        assertThat(toA).containsExactly("seen false", "seen true").inOrder()
        b.engine.stop()
        until { a.only.status != LinkStatus.CONNECTED }
        assertThat(a.engine.ring(a.only.contact.id, true)).isFalse()
        scope.cancel()
    }

    @Test fun `each phone sends in its own quality, and turning one dial leaves the other alone`() = test {
        val (a, b) = pair()
        a.engine.setQuality(a.only.contact.id, Quality.HD)
        b.engine.setQuality(b.only.contact.id, Quality.SAVER)
        for (phone in listOf(a, b)) {
            val talk = phone.engine.talk(phone.only.contact.id)!!
            assertThat(talk.quality).isEqualTo(phone.only.contact.quality)
            words(20).forEach { talk.packet(it.toByteArray()) }
            talk.end()
        }
        until { listOf(a, b).all { p -> p.engine.notes.notes.value.count { it.whole } == 2 } }
        fun Phone.qualities() = engine.notes.notes.value.associate { it.mine to it.quality }
        assertThat(a.qualities()).containsExactly(true, Quality.HD, false, Quality.SAVER)
        assertThat(b.qualities()).containsExactly(true, Quality.SAVER, false, Quality.HD)
        assertThat(a.only.contact.quality).isEqualTo(Quality.HD)
        assertThat(b.only.contact.quality).isEqualTo(Quality.SAVER)
        assertThat(a.store.saved.single().quality).isEqualTo(Quality.HD)
    }

    // ---- when the phone is full, or its keystore out of order ----

    @Test fun `contacts that cannot be opened at first are waited for, and nothing of theirs is lost`() = test {
        val (a, b) = pair()
        val face = picture(3_000)
        a.engine.setPicture(face); until { b.sees() == face.mark }
        a.engine.talk(a.only.contact.id)!!.apply { words(20).forEach { packet(it.toByteArray()) }; end() }
        until { b.engine.notes.notes.value.singleOrNull()?.whole == true }
        b.engine.stop()
        val b2 = Phone(b.store.apply { closed.set(3) }, b.notes.apply { closed.set(2) }, b.faces)
        b2.engine.start(); b2.connected()
        assertThat(b2.sees()).isEqualTo(face.mark)
        assertThat(b2.note().whole).isTrue()
        assertThat(b2.store.saved.single().key).isEqualTo(a.only.contact.key)
    }

    @Test fun `somebody added while the contacts are not open yet does not take the place of the rest`() = test {
        val (a, b) = pair()
        val c = Phone(); c.engine.start()
        a.engine.stop()
        val a2 = Phone(a.store.apply { closed.set(3) })
        assertThat(a2.engine.join(c.invite(), "C").problem).isNull()
        assertThat(a2.store.saved).hasSize(2)
        assertThat(a2.store.saved.first().key).isEqualTo(b.only.contact.key)
    }

    @Test fun `a full phone keeps talking, and writes down later what changed`() = test {
        val (a, b) = pair()
        a.store.full = true
        val dials = b.net.dials
        b.engine.talk(b.only.contact.id)!!.apply { words(20).forEach { packet(it.toByteArray()) }; end() }
        until { "end" in a.ear.heard }
        for (quality in listOf(Quality.HIGH, Quality.HD)) a.engine.setQuality(a.only.contact.id, quality)
        assertThat(a.store.lost.get()).isAtLeast(2)
        assertThat(b.net.dials).isEqualTo(dials)
        assertThat(a.only.status).isEqualTo(LinkStatus.CONNECTED)
        assertThat(a.store.saved.single().quality).isEqualTo(Quality.STANDARD)
        a.store.full = false
        a.engine.stop()
        assertThat(a.store.saved.single().quality).isEqualTo(Quality.HD)
    }

    @Test fun `a lapsed invite on a full phone goes all the same`() = test {
        val a = Phone(); a.engine.start(); a.invite(); a.engine.stop()
        val a2 = Phone(a.store.apply { full = true }).apply { clock += WalkieEngine.INVITE_LIFE_MS + 1_000 }
        a2.engine.start()
        until { a2.store.lost.get() > 0 && a2.engine.contacts.value.isEmpty() }
        a2.store.full = false
        a2.engine.stop()
        assertThat(a2.store.saved).isEmpty()
    }

    @Test fun `somebody who could not be saved is not added`() = test {
        val a = Phone(); val b = Phone()
        a.engine.start(); b.engine.start()
        val invite = a.invite()
        a.store.full = true; b.store.full = true
        repeat(2) { assertThat(runCatching { a.engine.invite("X") }.exceptionOrNull()).isInstanceOf(NotSavedException::class.java) }
        assertThat(a.engine.contacts.value).hasSize(1)
        assertThat(runCatching { b.engine.join(invite, "A") }.exceptionOrNull()).isInstanceOf(NotSavedException::class.java)
        assertThat(b.engine.contacts.value).isEmpty()
        a.store.full = false; b.store.full = false
        // And the same invite can still be used.
        assertThat(b.engine.join(invite, "A").problem).isNull()
        a.connected(); b.connected()
    }

    /** Neither may go on with a key that is not on its disk; see [Handshake.call]. */
    @Test fun `a first meeting that cannot be saved is finished once it can`() = test {
        for (hostIsFull in listOf(true, false)) {
            val a = Phone(); val b = Phone()
            a.engine.start(); b.engine.start()
            val invite = a.invite()
            val invited = a.only.contact.key
            // Joined, and full only then.
            b.net.online.value = null
            b.engine.join(invite, "A")
            val full = if (hostIsFull) a else b
            full.store.full = true
            b.net.online.value = 2
            until { full.store.lost.get() >= 2 }
            assertThat(full.only.contact.met).isFalse()
            assertThat(a.store.saved.single().key).isEqualTo(invited)
            full.store.full = false
            until { a.store.saved.single().met && b.store.saved.single().let { it.met && it.oldKey == null } }
            assertThat(a.store.saved.single().key).isEqualTo(b.store.saved.single().key)
            a.connected(); b.connected()
            a.engine.stop(); b.engine.stop()
        }
    }

    @Test fun `a note that could not be saved is not said to have arrived until it is`() = test {
        val (a, b) = pair()
        val words = words(40)
        b.notes.full = true
        a.engine.talk(a.only.contact.id)!!.apply { words.forEach { packet(it.toByteArray()) }; end() }
        until { b.engine.notes.notes.value.singleOrNull()?.whole == true }
        // Whatever b has said about it comes before this.
        b.engine.talk(b.only.contact.id)!!.apply { packet("hi".toByteArray()); end() }
        until { "hi" in a.ear.heard }
        assertThat(a.engine.notes.notes.value.single { it.mine }.delivered).isFalse()
        assertThat(b.said()).containsExactly(words)
        b.notes.full = false
        b.net.cutEverything()
        until { a.engine.notes.notes.value.singleOrNull()?.delivered == true }
        assertThat(b.notes.sound[b.note().id]!!.map { String(it) }).isEqualTo(words)
        assertThat(b.notes.about[b.note().id]!!.whole).isTrue()
    }

    @Test fun `a video there is no space for is said to be lost, and leaves nothing`() = test {
        val (a, _) = pair()
        a.notes.full = true
        assertThat(a.send(Random.nextBytes(5_000))).isFalse()
        assertThat(a.engine.notes.notes.value).isEmpty()
        a.notes.full = false
        assertThat(a.send(Random.nextBytes(5_000))).isTrue()
        until { a.note().delivered }
    }

    // ---- strangers and accidents at the door ----

    @Test fun `six strangers who dawdle do not keep the other phone out`() = test {
        val (a, b) = pair()
        val strangers = List(6) { Socket("127.0.0.1", directory[a.only.contact.address]!!).apply { getOutputStream().write('Q'.code) } }
        val seen = CopyOnWriteArrayList<LinkStatus>()
        val watching = CoroutineScope(Dispatchers.Default).launch { b.engine.contacts.collect { l -> seen += l.single().status } }
        repeat(3) {
            val before = b.net.dials
            b.net.cutEverything()
            until { b.net.dials > before && b.only.status == LinkStatus.CONNECTED && a.only.status == LinkStatus.CONNECTED }
        }
        watching.cancel()
        assertThat(seen).doesNotContain(LinkStatus.REFUSED)
        strangers.forEach { it.close() }
    }

    @Test fun `when all doors are taken the stranger longest at one goes`() = test {
        val a = Phone(doors = 2); a.engine.start()
        val address = a.invite().address
        fun stranger() = Socket("127.0.0.1", directory[address]!!).apply { soTimeout = 300; getOutputStream().write('Q'.code) }
        fun Socket.shownOut() = runCatching { getInputStream().read() }.let { it.exceptionOrNull() !is java.net.SocketTimeoutException }
        val first = stranger(); val second = stranger()
        assertThat(first.shownOut()).isFalse()
        val third = stranger()
        first.soTimeout = 10_000
        assertThat(first.shownOut()).isTrue()
        assertThat(second.shownOut() || third.shownOut()).isFalse()
        listOf(first, second, third).forEach { it.close() }
    }

    @Test fun `sockets are waited for only on the threads given for it`() = test {
        val names = AtomicInteger()
        val threads = java.util.concurrent.Executors.newCachedThreadPool { Thread(it, "$WAITING${names.incrementAndGet()}").apply { isDaemon = true } }.asCoroutineDispatcher()
        val a = Phone(); val b = Phone(io = threads)
        // Whoever has one of its sockets in hand, to read from it, to write to it or to call.
        val seen = ConcurrentHashMap.newKeySet<String>()
        b.net.touched = { seen += it + " on " + Thread.currentThread().name.let { name -> if (name.startsWith(WAITING)) "its own" else name } }
        a.engine.start(); b.engine.start()
        b.engine.join(a.invite(), "First")
        b.connected()
        b.engine.talk(b.only.contact.id)!!.apply { packet("hi".toByteArray()); end() }
        until { a.ear.heard.contains("hi") }
        assertThat(seen).containsExactly("called on its own", "read on its own", "written on its own")
    }

    @Test fun `a stranger who sends a byte now and then is still shown out`() = test {
        val a = Phone(openingMs = 150); a.engine.start()
        val invite = a.invite()
        Socket("127.0.0.1", directory[invite.address]!!).use { s ->
            s.soTimeout = 10_000
            val dripping = kotlin.concurrent.thread(isDaemon = true) { runCatching { repeat(100) { s.getOutputStream().write(1); Thread.sleep(20) } } }
            // Hung up on, one way or the other, and not left waiting until our own patience ends.
            val end = runCatching { s.getInputStream().read() }
            assertThat(end.exceptionOrNull()).isNotInstanceOf(java.net.SocketTimeoutException::class.java)
            assertThat(end.getOrDefault(-1)).isEqualTo(-1)
            dripping.join()
        }
        assertThat(a.only.status).isEqualTo(LinkStatus.INVITE_OPEN)
    }

    @Test fun `six calls at once by somebody who has the key are all answered`() = test {
        val (a, b) = pair()
        val contact = b.only.contact
        b.engine.stop()
        val sockets = List(6) { Socket("127.0.0.1", directory[contact.address]!!).apply { soTimeout = 10_000 } }
        // One thread each, so that all six are at the door together.
        val met = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        sockets.forEach { s ->
            kotlin.concurrent.thread(isDaemon = true) { met += runCatching { Handshake.call(s.getInputStream(), s.getOutputStream(), contact.key) }.isSuccess }
        }
        repeat(6) { assertThat(met.poll(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue() }
        a.connected()
        sockets.forEach { it.close() }
    }

    /** Takes calls in place of the real phone, and hangs up on each once its opening is in. */
    private inner class HangsUp(private val address: String, private val times: Int) : AutoCloseable {
        private val server = ServerSocket(0)
        private val real = directory[address]
        val calls = AtomicInteger()
        init {
            directory[address] = server.localPort
            kotlin.concurrent.thread(isDaemon = true) {
                runCatching {
                    while (true) server.accept().use { s ->
                        java.io.DataInputStream(s.getInputStream()).readFully(ByteArray(101))
                        if (calls.incrementAndGet() == times && real != null) directory[address] = real
                    }
                }
            }
        }
        override fun close() = server.close()
    }

    @Test fun `a line that breaks before the first answer is not called a refusal`() = test {
        val (a, b) = pair()
        val seen = CopyOnWriteArrayList<LinkStatus>()
        HangsUp(b.only.contact.address, times = 2).use { door ->
            val watching = CoroutineScope(Dispatchers.Default).launch { b.engine.contacts.collect { l -> seen += l.single().status } }
            b.net.cutEverything()
            until { door.calls.get() == 2 }
            until { a.only.status == LinkStatus.CONNECTED && b.only.status == LinkStatus.CONNECTED }
            watching.cancel()
        }
        assertThat(seen).contains(LinkStatus.RETRYING)
        assertThat(seen).doesNotContain(LinkStatus.REFUSED)
    }

    @Test fun `refused again and again, it is said`() = test {
        val (_, b) = pair()
        HangsUp(b.only.contact.address, times = -1).use { door ->
            b.net.cutEverything()
            b.engine.contacts.first { it.single().status == LinkStatus.REFUSED }
            assertThat(door.calls.get()).isAtLeast(3)
        }
    }

    @Test fun `a hosted channel comes back after something goes wrong with it`() = test {
        val (a, b) = pair()
        a.net.online.value = null
        directory.clear()
        b.net.cutEverything()
        // Publishing, making room to publish again, and taking down on the way out.
        a.net.failing.set(3)
        a.net.online.value = 2
        until { a.net.failing.get() == 0 && directory.isNotEmpty() }
        until { a.only.status == LinkStatus.CONNECTED && b.only.status == LinkStatus.CONNECTED }
    }

    // ---- a phone that does not play by the rules ----

    @Test fun `nobody is told how long this phone has been on`() = runBlocking {
        withPeer { _, peer ->
            val here = System.nanoTime() / 1_000_000
            // Chance alone would come within a hundred years of it about once in three million times.
            assertThat(kotlin.math.abs(peer.clock() - here)).isGreaterThan(100L * 365 * 24 * 3_600_000)
        }
    }

    private fun counts(frames: List<Frame>) = frames.filter { it.type == FrameType.NOTE_HAVE }.map { ByteBuffer.wrap(it.body, 8, 4).int }

    @Test fun `notes begun and never finished are taken only up to a point, and speech is still heard`() = test {
        withPeer { a, peer ->
            for (id in 1L..NoteBook.MOST_UNFINISHED + 20L) peer.offer(id, 9)
            assertThat(counts(peer.answers())).hasSize(NoteBook.MOST_UNFINISHED)
            assertThat(a.engine.notes.notes.value).hasSize(NoteBook.MOST_UNFINISHED)
            peer.say(FrameType.VOICE_START, ByteBuffer.allocate(9).putLong(999).put(Quality.STANDARD.code).array())
            peer.say(FrameType.VOICE, "heard".toByteArray())
            peer.say(FrameType.VOICE_END, ByteBuffer.allocate(4).putInt(1).array())
            assertThat(counts(peer.answers()).filter { it > 0 }).isEmpty()
            assertThat(a.ear.heard.toList()).containsAtLeast("start", "heard", "end").inOrder()
            assertThat(a.engine.notes.notes.value).hasSize(NoteBook.MOST_UNFINISHED)
            // One finished makes room for one more.
            peer.part(1, 0, List(9) { byteArrayOf(1) })
            peer.offer(500, 9)
            assertThat(counts(peer.answers())).containsExactly(9, 0).inOrder()
        }
    }

    @Test fun `with hardly any space left nothing new is begun, and what was begun is finished`() = test {
        withPeer { a, peer ->
            peer.offer(1, 9)
            peer.answers()
            a.notes.room = false
            peer.offer(2, 9)
            peer.offer(1, 9)
            peer.part(1, 0, List(9) { byteArrayOf(1) })
            // Not a word about the second: "gone" would make them throw it away.
            assertThat(counts(peer.answers())).containsExactly(0, 9).inOrder()
            assertThat(a.note().whole).isTrue()
        }
    }

    @Test fun `packets of nothing and lengths that change are harmless`() = test {
        withPeer { a, peer ->
            peer.offer(1, 1_000)
            peer.part(1, 0, List(500) { ByteArray(0) })
            peer.answers()
            assertThat(a.note().count).isEqualTo(0)
            peer.part(1, 0, List(50) { byteArrayOf(1) })
            peer.offer(1, 20)
            peer.part(1, 50, List(5) { byteArrayOf(1) })
            peer.answers()
            assertThat(a.only.status).isEqualTo(LinkStatus.CONNECTED)
            assertThat(a.engine.notes.audio(a.note().id)).hasSize(50)
        }
    }

    @Test fun `nothing sent after a burn stays behind`() = test {
        withPeer { a, peer ->
            peer.say(FrameType.BURN)
            peer.offer(1, 9)
            peer.part(1, 0, List(5) { byteArrayOf(1) })
            peer.say(FrameType.VOICE_START, ByteBuffer.allocate(9).putLong(2).put(Quality.STANDARD.code).array())
            peer.say(FrameType.VOICE, "x".toByteArray())
            assertThat(peer.answers().map { it.type }).containsExactly(FrameType.BURNED)
            assertThat(a.store.saved).isEmpty()
            assertThat(a.notes.about).isEmpty()
            assertThat(a.notes.sound).isEmpty()
        }
    }

    @Test fun `videos go one after the other, each read from disk once`() = test {
        withPeer { a, peer ->
            repeat(2) { a.send(Random.nextBytes(100_000)) }
            val order = ArrayList<String>()
            var held = 0; var total = 0
            while (order.size < 4) {
                val frame = peer.next()
                val id = frame.body.copyOf(8)
                if (frame.type == FrameType.VIDEO_OFFER) {
                    order += "offered"; held = 0; total = ByteBuffer.wrap(frame.body, 8, 4).int
                    peer.has(id, 0)
                } else if (frame.type == FrameType.NOTE_PART) {
                    held++
                    if (held == total) order += "whole"
                    if (frame.body[12] == 1.toByte()) peer.has(id, held)
                }
            }
            assertThat(order).containsExactly("offered", "whole", "offered", "whole").inOrder()
            until { a.engine.notes.notes.value.all { it.delivered } }
            assertThat(a.notes.reads.get()).isEqualTo(2)
        }
    }

    @Test fun `a version that says nothing about videos does not hold up the rest`() = test {
        withPeer(Phone(stalledMs = 100)) { a, peer ->
            repeat(3) { a.send(Random.nextBytes(5_000)) }
            // All three in the end, though not one is answered.
            val asked = HashSet<String>()
            while (asked.size < 3) peer.next().let { if (it.type == FrameType.VIDEO_OFFER) asked += it.body.copyOf(8).joinToString() }
            assertThat(a.engine.notes.notes.value.none { it.delivered }).isTrue()
        }
    }

    @Test fun `on a new line voices are offered before videos`() = test {
        val (a, b) = pair()
        b.engine.stop()
        until { a.only.status != LinkStatus.CONNECTED }
        a.send(Random.nextBytes(5_000))
        val voice = a.engine.notes.begin(a.only.contact.id, Quality.STANDARD)
        words(10).forEach { a.engine.notes.append(voice, it.toByteArray()) }
        a.engine.notes.finish(voice)
        Peer(a, b.store.saved.single().key).use { peer -> assertThat(peer.next().type).isEqualTo(FrameType.NOTE_OFFER) }
    }

    // ---- videos sent as they are recorded ----

    private fun raw(n: Int, size: Int = NoteBook.PIECE) = List(n) { Random.nextBytes(size) }
    private fun List<ByteArray>.joined() = fold(ByteArray(0)) { all, piece -> all + piece }
    private fun Phone.record() = engine.film(only.contact.id, clock)!!
    private suspend fun Phone.ready() = until { engine.takesLive(only.contact.id) }

    /** What a [FrameType.NOTE_PART] says. */
    private class Part(frame: Frame) {
        private val body = ByteBuffer.wrap(frame.body, 8, frame.body.size - 8)
        val start = body.int
        val asks = body.get() == 1.toByte()
        val until: Int = run {
            var n = start
            while (body.remaining() >= 2) { val size = body.short.toInt(); body.position(body.position() + size); n++ }
            n
        }
    }
    private fun parts(frames: List<Frame>) = frames.filter { it.type == FrameType.NOTE_PART }.map(::Part)

    @Test fun `a video is seen before it has ended, and both phones keep the same`() = test {
        val (a, b) = pair()
        a.ready()
        val pieces = raw(200)
        val film = a.record()
        pieces.take(100).forEach(film::add)
        until { b.screen.got.size == 100 }
        val coming = b.engine.notes.of(film.note)!!
        assertThat(coming.total).isEqualTo(-1)
        assertThat(coming.at).isEqualTo(b.clock - (a.clock - a.note().at))
        assertThat(b.engine.isReceiving(film.note)).isTrue()
        assertThat(b.screen.seen.toList()).containsExactly("start")
        pieces.drop(100).forEach(film::add)
        film.end(9_000)
        until { a.note().delivered && b.screen.seen.size == 2 }
        assertThat(b.screen.seen.toList()).containsExactly("start", "whole").inOrder()
        assertThat(b.screen.got.toList().joined()).isEqualTo(pieces.joined())
        assertThat(b.film(film.note)).isEqualTo(pieces.joined())
        assertThat(a.film(film.note)).isEqualTo(pieces.joined())
        assertThat(b.note().waiting).isTrue()
        assertThat(b.note().durationMs).isEqualTo(9_000)
        assertThat(b.engine.isReceiving(film.note)).isFalse()
        assertThat(b.ear.heard).doesNotContain("start")
    }

    @Test fun `a version that does not take them live is offered the whole video once`() = test {
        withPeer { a, peer ->
            until { !a.engine.takesLive(a.only.contact.id) }
            val film = a.record()
            raw(20).forEach(film::add)
            assertThat(peer.rest()).isEmpty()
            film.end(5_000)
            assertThat(peer.rest().map { it.type }).containsExactly(FrameType.VIDEO_OFFER)
            peer.has(a.note().id.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), 20)
            until { a.note().delivered }
        }
    }

    @Test fun `only so much goes out ahead of the answers, and less while speaking`() = test {
        withPeer { a, peer ->
            peer.canWatch(a)
            val film = a.record()
            raw(100).forEach(film::add)
            val first = peer.rest()
            assertThat(first.first().type).isEqualTo(FrameType.VIDEO_LIVE)
            assertThat(parts(first).last().until).isEqualTo(40)
            val talk = a.engine.talk(a.only.contact.id)!!
            val id = first.first().body.copyOf(8)
            parts(first).filter { it.asks }.forEach { peer.has(id, it.until) }
            // Not every piece asks, so the last few may have gone unanswered.
            assertThat(parts(peer.rest()).last().until).isEqualTo(parts(first).last { it.asks }.until + 4)
            talk.end()
        }
    }

    @Test fun `answers still on their way at the end do not make anything go out twice`() = test {
        withPeer { a, peer ->
            peer.canWatch(a)
            val film = a.record()
            raw(30).forEach(film::add)
            // Had it ended before a word of it was out, it would only be offered.
            val live = peer.rest()
            film.end(5_000)
            val frames = live + peer.rest()
            assertThat(frames.last().type).isEqualTo(FrameType.VIDEO_OFFER)
            assertThat(ByteBuffer.wrap(frames.last().body, 8, 4).int).isEqualTo(30)
            assertThat(parts(frames).map { it.start }).isEqualTo((0 until 30).toList())
            val id = frames.last().body.copyOf(8)
            parts(frames).filter { it.asks }.forEach { peer.has(id, it.until) }
            assertThat(peer.rest()).isEmpty()
            assertThat(a.note().delivered).isFalse()
            peer.has(id, 30)
            until { a.note().delivered }
            assertThat(peer.rest()).isEmpty()
        }
    }

    @Test fun `a video cut off as it is recorded is made whole on the next line, and is new`() = test {
        val (a, b) = pair()
        for ((from, to) in listOf(a to b, b to a)) {
            from.ready()
            val pieces = raw(300)
            val film = from.record()
            pieces.take(100).forEach(film::add)
            until { to.screen.got.size >= 50 }
            to.engine.notes.heard(film.note)
            b.net.cutEverything()
            until { "cut" in to.screen.seen }
            pieces.drop(100).forEach(film::add)
            film.end(9_000)
            until { from.note().delivered }
            assertThat(to.film(film.note)).isEqualTo(pieces.joined())
            assertThat(to.note().waiting).isTrue()
            assertThat(to.note().durationMs).isEqualTo(9_000)
            // The rest is not shown: nobody waits for it any more.
            assertThat(to.screen.seen.toList()).containsExactly("start", "cut").inOrder()
            assertThat(to.screen.got.size).isAtMost(100)
            from.engine.burnNote(film.note)
            until { a.notes.about.isEmpty() && b.notes.about.isEmpty() }
        }
    }

    @Test fun `a video there was no room for at first still arrives`() = test {
        val (a, b) = pair()
        a.ready()
        b.notes.room = false
        val pieces = raw(60)
        val film = a.record()
        pieces.take(30).forEach(film::add)
        delay(200)
        assertThat(b.notes.about).isEmpty()
        b.notes.room = true
        pieces.drop(30).forEach(film::add)
        film.end(5_000)
        until { a.note().delivered }
        assertThat(b.film(film.note)).isEqualTo(pieces.joined())
        assertThat(b.screen.seen).isEmpty()
    }

    @Test fun `gone, said about a part sent live, does not count as arrived`() = test {
        withPeer { a, peer ->
            peer.canWatch(a)
            val film = a.record()
            raw(20).forEach(film::add)
            val frames = peer.rest()
            val id = frames.first().body.copyOf(8)
            film.end(5_000)
            val asked = parts(frames).count { it.asks }
            repeat(asked) { peer.has(id, NoteBook.GONE) }
            assertThat(peer.rest().map { it.type }).containsExactly(FrameType.VIDEO_OFFER)
            assertThat(a.note().delivered).isFalse()
            peer.has(id, 0)
            assertThat(parts(peer.rest()).first().start).isEqualTo(0)
            peer.has(id, 20)
            until { a.note().delivered }
        }
    }

    @Test fun `a video whose offer is never answered does not keep the next from going live`() = test {
        withPeer(Phone(stalledMs = 300)) { a, peer ->
            peer.canWatch(a)
            val id = a.only.contact.id
            val first = a.record()
            raw(4).forEach(first::add)
            val frames = peer.rest()
            assertThat(a.engine.goesLive(id)).isTrue()
            // They have no room.
            parts(frames).filter { it.asks }.forEach { _ -> peer.has(frames.first().body.copyOf(8), NoteBook.GONE) }
            peer.rest()
            assertThat(a.engine.goesLive(id)).isFalse()
            first.end(900)
            assertThat(peer.rest().map { it.type }).containsExactly(FrameType.VIDEO_OFFER)
            delay(400)
            val second = a.record()
            raw(4).forEach(second::add)
            assertThat(peer.rest().first().type).isEqualTo(FrameType.VIDEO_LIVE)
            assertThat(a.engine.goesLive(id)).isTrue()
            // Late, but still an answer.
            peer.has(frames.first().body.copyOf(8), 4)
            until { a.engine.notes.of(first.note)!!.delivered }
            assertThat(a.engine.goesLive(id)).isTrue()
        }
    }

    @Test fun `speech right after a video does not wait for all that is left of it`() = test {
        withPeer { a, peer ->
            peer.canWatch(a)
            val film = a.record()
            raw(200).forEach(film::add)
            val before = ArrayList(peer.rest())
            film.end(9_000)
            a.engine.talk(a.only.contact.id)!!.apply { words(20).forEach { packet(it.toByteArray()) }; end() }
            while (true) { val frame = peer.next(); if (frame.type == FrameType.VOICE_END) break; before += frame }
            assertThat(parts(before).last().until).isEqualTo(40)
            // And then the rest of it comes all the same.
            val id = before.first().body.copyOf(8)
            parts(before).filter { it.asks }.forEach { peer.has(id, it.until) }
            var held = 40
            while (true) {
                val frame = peer.next()
                if (frame.type == FrameType.VIDEO_OFFER) break
                if (frame.type != FrameType.NOTE_PART) continue
                val part = Part(frame)
                assertThat(part.start).isEqualTo(held)
                held = part.until
                if (part.asks) peer.has(id, held)
            }
            assertThat(held).isEqualTo(200)
            peer.has(id, held)
            until { a.engine.notes.of(film.note)!!.delivered }
        }
    }

    @Test fun `a second video begun before the first has arrived does not spoil either`() = test {
        val (a, b) = pair()
        a.ready()
        val films = listOf(raw(400), raw(80))
        val ids = films.map { pieces ->
            val film = a.record()
            pieces.forEach(film::add)
            film.end(5_000)
            a.clock += 1_000
            film.note
        }
        until { a.engine.notes.notes.value.let { l -> l.size == 2 && l.all { it.delivered } } }
        ids.zip(films).forEach { (id, pieces) -> assertThat(b.film(id)).isEqualTo(pieces.joined()) }
        assertThat(a.engine.notes.notes.value.map { it.id }).isEqualTo(ids)
    }

    @Test fun `burned while the end of it is on its way, a video goes from both phones`() = test {
        val (a, b) = pair()
        a.ready()
        val film = a.record()
        raw(400).forEach(film::add)
        until { b.screen.got.isNotEmpty() }
        film.end(5_000)
        a.engine.burnNote(film.note)
        until { a.notes.about.isEmpty() && b.notes.about.isEmpty() }
        delay(200)
        assertThat(a.notes.about.isEmpty() && b.notes.about.isEmpty()).isTrue()
        assertThat(a.notes.sound.isEmpty() && b.notes.sound.isEmpty()).isTrue()
        assertThat(b.screen.seen).hasSize(2)
    }

    @Test fun `a channel burned while a video is being recorded leaves nothing of it`() = test {
        for (filmerBurns in listOf(true, false)) {
            val (a, b) = pair()
            a.ready()
            val film = a.record()
            raw(60).forEach(film::add)
            until { b.screen.got.size == 60 }
            val burner = if (filmerBurns) a else b
            burner.engine.burn(burner.only.contact.id)
            raw(60).forEach(film::add)
            until { a.store.saved.isEmpty() && b.store.saved.isEmpty() }
            film.end(5_000)
            delay(50)
            assertThat(a.notes.about.isEmpty() && b.notes.about.isEmpty()).isTrue()
            assertThat(a.notes.sound.isEmpty() && b.notes.sound.isEmpty()).isTrue()
            assertThat(b.screen.seen.toList()).containsExactly("start", "cut").inOrder()
            a.engine.stop(); b.engine.stop()
        }
    }

    @Test fun `recorded with nobody on the line, or with this phone off at the end, it goes on the next`() = test {
        val (a, b) = pair()
        a.ready()
        b.engine.stop()
        until { a.only.status != LinkStatus.CONNECTED }
        // Still known, so that the camera can be made ready for it.
        assertThat(a.engine.takesLive(a.only.contact.id)).isTrue()
        val pieces = raw(50)
        val film = a.record()
        pieces.take(25).forEach(film::add)
        a.engine.stop()
        pieces.drop(25).forEach(film::add)
        film.end(5_000)
        val a2 = Phone(a.store, a.notes); val b2 = Phone(b.store, b.notes)
        a2.engine.start(); b2.engine.start()
        until { a2.engine.notes.notes.value.singleOrNull()?.delivered == true }
        assertThat(b2.film(film.note)).isEqualTo(pieces.joined())
        assertThat(b2.screen.seen).isEmpty()
    }

    @Test fun `live videos of an unknown kind, known already or two at once are harmless`() = test {
        withPeer { a, peer ->
            // Not to be played, and kept all the same.
            peer.film(1, format = 9)
            peer.part(1, 0, raw(1)); peer.part(1, 1, raw(1))
            peer.filmed(1, 2)
            assertThat(counts(peer.answers())).containsExactly(1, 2, 2).inOrder()
            assertThat(a.screen.seen.isEmpty() && a.screen.got.isEmpty()).isTrue()
            assertThat(a.note().let { it.video && it.whole && it.durationMs == 5_000L }).isTrue()

            peer.film(1)
            peer.answers()
            assertThat(a.screen.seen).isEmpty()

            peer.film(2)
            peer.part(2, 0, raw(1))
            // Out of its place, and said again.
            peer.part(2, 5, raw(1)); peer.part(2, 0, raw(1))
            assertThat(counts(peer.answers())).containsExactly(1, 1, 1).inOrder()
            assertThat(a.screen.got).hasSize(1)
            peer.film(3)
            peer.part(2, 1, raw(1)); peer.part(3, 0, raw(1))
            assertThat(counts(peer.answers())).containsExactly(1, 1).inOrder()
            assertThat(a.screen.seen.toList()).containsExactly("start", "cut", "start").inOrder()

            // They burn it while it is being watched.
            peer.say(FrameType.NOTE_BURN, ByteBuffer.allocate(8).putLong(3).array())
            assertThat(counts(peer.answers())).containsExactly(NoteBook.GONE)
            assertThat(a.screen.seen.last()).isEqualTo("cut")
            peer.say(FrameType.VIDEO_LIVE, ByteArray(9)); peer.say(FrameType.CAN); peer.say(FrameType.CAN, ByteArray(40) { -1 })
            peer.answers()
            assertThat(a.engine.takesLive(a.only.contact.id)).isTrue()
            assertThat(a.engine.notes.notes.value).hasSize(2)
        }
    }

    private companion object { const val WAITING = "waiting " }
}
