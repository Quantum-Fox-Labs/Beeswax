package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.junit.Test
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

/** Several people who call one address, each with a key of their own. */
class ReceptionTest : PhonesTest() {

    private val address = Base32.encode(Random(1).nextBytes(35)) + ".onion"
    private val expires = System.currentTimeMillis() + 60 * 60 * 1000L
    private fun secret(n: Int) = Random(100 + n).nextBytes(32)
    private fun id(n: Int) = "guest$n"

    private fun invited(n: Int, hybrid: Boolean = true) =
        Contact(id(n), "Guest $n", Role.HOST, address, address, secret(n), inviteExpiresAt = expires, hybrid = hybrid)

    /** Otherwise a line that is quiet for a twentieth of a second is taken for silent and another is tried, which a busy computer is enough for. */
    private fun ping(patient: Boolean) = if (patient) 2_000L else 50L
    private fun dead(patient: Boolean) = if (patient) 20_000L else 600L

    /** A phone with invites for [guests] people, all to one address. Nothing in the app makes these yet. */
    private suspend fun host(guests: Int = 3, doors: Int = 6, io: CoroutineDispatcher = Dispatchers.IO, patient: Boolean = false, hybrid: (Int) -> Boolean = { true }): Phone {
        return Phone(MemoryStore(List(guests) { invited(it, hybrid(it)) }), doors = doors, io = io, pingEveryMs = ping(patient), deadAfterMs = dead(patient)).also { host ->
            host.engine.start()
            until { host.engine.contacts.value.all { it.status == LinkStatus.INVITE_OPEN } }
        }
    }

    private suspend fun guest(n: Int, patient: Boolean = false) = Phone(pingEveryMs = ping(patient), deadAfterMs = dead(patient)).also {
        it.engine.start()
        assertThat(it.engine.join(Invite(address, secret(n), expires), "Host").problem).isNull()
    }

    private suspend fun allConnected(host: Phone, guests: List<Phone>) = until {
        host.engine.contacts.value.let { l -> l.size == guests.size && l.all { it.status == LinkStatus.CONNECTED } } &&
            guests.all { it.only.status == LinkStatus.CONNECTED && it.store.saved.single().oldKey == null }
    }

    private suspend fun three(patient: Boolean = false): Pair<Phone, List<Phone>> {
        val host = host(patient = patient); val guests = List(3) { guest(it, patient) }
        allConnected(host, guests)
        return host to guests
    }

    private fun Phone.about(n: Int) = engine.contacts.value.single { it.contact.id == id(n) }
    private fun WalkieEngine.Talk.say(words: List<String>) { words.forEach { packet(it.toByteArray()) }; end() }

    /** They hear each other, and the host knows who it was. */
    private suspend fun talk(host: Phone, guest: Phone, n: Int, word: String) {
        val up = List(40) { "$word $it from $n" }; val down = List(40) { "$word $it to $n" }
        guest.engine.talk(guest.only.contact.id)!!.say(up)
        host.engine.talk(id(n))!!.say(down)
        fun Phone.has(contact: String, words: List<String>) = engine.notes.notes.value.any { note ->
            !note.mine && note.whole && note.contactId == contact && notes.sound[note.id]?.map { String(it) } == words
        }
        until { host.has(id(n), up) && guest.has(guest.only.contact.id, down) }
        assertThat(guest.engine.notes.notes.value.count { !it.mine }).isEqualTo(host.engine.notes.notes.value.count { it.mine && it.contactId == id(n) })
    }

    /** Runs [block] where the engine does its work, with what lets one more in at an address that is already there. */
    private suspend fun WalkieEngine.inside(block: suspend (add: (Contact) -> Unit) -> Unit) {
        fun Class<*>.hidden(name: String) = getDeclaredField(name).apply { isAccessible = true }
        val add = javaClass.getDeclaredMethod("add", Contact::class.java).apply { isAccessible = true }
        withContext(javaClass.hidden("serial").get(this) as CoroutineDispatcher) { block { add.invoke(this@inside, it) } }
    }

    /** A call that shows it has the key, and then says no more. */
    private fun stall(n: Int) = socket().also { s ->
        val end = runCatching { s.call(secret(n)) { throw IllegalStateException("no more") } }.exceptionOrNull()
        assertThat(end).isInstanceOf(IllegalStateException::class.java)
    }
    private fun Socket.shownOut(): Boolean {
        soTimeout = 300
        return runCatching { getInputStream().read() }.exceptionOrNull() !is SocketTimeoutException
    }

    private fun socket() = Socket("127.0.0.1", directory[address]!!).apply { soTimeout = 10_000 }
    private fun Socket.call(key: ByteArray, hybrid: Boolean = true, agreed: (Session) -> Unit = {}) =
        Handshake.call(getInputStream(), getOutputStream(), key, hybrid, agreed)
    private fun refuses(key: ByteArray, hybrid: Boolean = true) =
        socket().use { s -> runCatching { s.call(key, hybrid) }.exceptionOrNull() is RefusedException }

    @Test fun `three people are connected over one address at once, each with a key of their own`() = test {
        val (host, guests) = three(patient = true)
        assertThat(directory.keys).containsExactly(address)
        guests.forEachIndexed { n, guest ->
            assertThat(guest.only.contact.key).isEqualTo(host.about(n).contact.key)
            assertThat(guest.only.contact.code).isEqualTo(host.about(n).contact.code)
            assertThat(guest.net.dials).isEqualTo(1)
        }
        assertThat(host.store.saved.map { it.key.toList() }.distinct()).hasSize(3)
        guests.forEachIndexed { n, guest -> talk(host, guest, n, "hello") }
    }

    @Test fun `people go one by one without disturbing the rest, and the address goes with the last`() = test {
        val (host, guests) = three(patient = true)
        val keys = host.store.saved.map { it.key }
        // The host ends it with one,
        host.engine.burn(id(0))
        until { guests[0].store.saved.isEmpty() && host.store.saved.size == 2 }
        assertThat(refuses(keys[0])).isTrue()
        for (n in 1..2) talk(host, guests[n], n, "still here")
        // the next one goes by themselves, whose line the host lets go of only five seconds later,
        guests[1].engine.burn(guests[1].only.contact.id)
        until { guests[1].store.saved.isEmpty() && host.store.saved.size == 1 }
        delay(5_300)
        assertThat(refuses(keys[1])).isTrue()
        talk(host, guests[2], 2, "alone")
        assertThat(guests.drop(1).map { it.net.dials }).containsExactly(1, 1)
        assertThat(directory.keys).containsExactly(address)
        // and then there is nobody left.
        host.engine.burn(id(2))
        until { directory.isEmpty() }
        assertThat(host.store.saved).isEmpty()
    }

    @Test fun `whoever is removed is hung up on, and an invite that is taken back opens nothing`() = test {
        val host = host(); val other = guest(1)
        socket().use { s ->
            val peer = Peer(s, s.call(secret(0)))
            until { host.about(0).status == LinkStatus.CONNECTED && host.about(1).status == LinkStatus.CONNECTED }
            host.engine.burn(id(2))
            assertThat(refuses(secret(2))).isTrue()
            host.engine.burn(id(0))
            assertThat(peer.next().type).isEqualTo(FrameType.BURN)
            peer.say(FrameType.BURNED)
            val end = runCatching { while (true) peer.any() }.exceptionOrNull()
            assertThat(end).isInstanceOf(IOException::class.java)
            assertThat(end).isNotInstanceOf(SocketTimeoutException::class.java)
        }
        talk(host, other, 1, "still here")
        assertThat(other.net.dials).isEqualTo(1)
        assertThat(host.store.saved.map { it.id }).containsExactly(id(1))
    }

    @Test fun `one line that breaks, however badly, leaves the others up`() = test {
        val (host, guests) = three()
        guests[0].net.cutEverything()
        until { guests[0].net.dials == 2 }
        allConnected(host, guests)
        assertThat(host.logged.filter { it.startsWith("Call lost") }).isEmpty()
        // Something goes wrong here that is not about the line at all.
        host.ear.failsAt = "bad"
        guests[0].engine.talk(guests[0].only.contact.id)!!.say(listOf("bad"))
        until { guests[0].net.dials == 3 }
        allConnected(host, guests)
        guests.forEachIndexed { n, guest -> talk(host, guest, n, "still here") }
        assertThat(guests.map { it.net.dials }).containsExactly(3, 1, 1).inOrder()
        assertThat(host.logged.filter { it.startsWith("Call lost") || it.startsWith("Contact:") }).containsExactly("Contact: IllegalStateException")
        assertThat(host.logged.none { id(0) in it }).isTrue()
    }

    @Test fun `after a restart they are all back`() = test {
        val (host, guests) = three()
        val before = host.store.saved
        host.engine.stop()
        assertThat(directory).isEmpty()
        until { guests.all { it.only.status != LinkStatus.CONNECTED } }
        host.engine.start()
        allConnected(host, guests)
        host.engine.stop()
        until { guests.all { it.only.status != LinkStatus.CONNECTED } }
        val again = Phone(host.store, host.notes, host.faces)
        again.engine.start()
        allConnected(again, guests)
        assertThat(directory.keys).containsExactly(address)
        assertThat(again.store.saved.map { it.key.toList() }).isEqualTo(before.map { it.key.toList() })
        guests.forEachIndexed { n, guest -> talk(again, guest, n, "back") }
    }

    @Test fun `without a network all of them wait, and when it is back the address is there again`() = test {
        val host = host()
        host.net.online.value = null
        until { host.engine.contacts.value.all { it.status == LinkStatus.WAITING_FOR_NETWORK } }
        directory.clear()
        host.net.online.value = 2
        until { host.engine.contacts.value.all { it.status == LinkStatus.INVITE_OPEN } }
        assertThat(directory.keys).containsExactly(address)
        val guests = List(3) { guest(it) }
        allConnected(host, guests)
    }

    @Test fun `of two callers with one secret only the first gets in`() = test {
        val host = host()
        // Both have the host's proof before either sends its own, so that both keys were good.
        val both = CyclicBarrier(2)
        val met = LinkedBlockingQueue<Pair<Session, Boolean>>()
        val sockets = List(2) { socket() }
        sockets.forEach { s ->
            thread(isDaemon = true) {
                val session = s.call(secret(0)) { both.await(10, TimeUnit.SECONDS) }
                met += session to runCatching { Peer(s, session).any() }.isSuccess
            }
        }
        val calls = List(2) { met.poll(10, TimeUnit.SECONDS)!! }
        val (first) = calls.single { (_, inside) -> inside }
        until { host.about(0).status == LinkStatus.CONNECTED }
        assertThat(host.store.saved[0].key).isEqualTo(first.channelKey)
        assertThat(host.store.saved.map { it.met }).containsExactly(true, false, false).inOrder()
        assertThat(refuses(secret(0))).isTrue()
        sockets.forEach { it.close() }
    }

    @Test fun `the old way in is closed to whoever is known to do better, and to nobody else`() = test {
        val host = host(guests = 2) { it == 0 }
        assertThat(refuses(secret(0), hybrid = false)).isTrue()
        socket().use { s ->
            s.call(secret(1), hybrid = false)
            until { host.about(1).status == LinkStatus.CONNECTED }
        }
        assertThat(host.store.saved.map { it.met }).containsExactly(false, true).inOrder()
        assertThat(refuses(secret(0))).isFalse()
    }

    @Test fun `one guest at all the doors does not keep out another`() = test {
        val host = host(doors = 2)
        val stalled = List(2) { stall(0) }
        val other = guest(1)
        until { host.about(1).status == LinkStatus.CONNECTED && other.only.status == LinkStatus.CONNECTED }
        assertThat(other.net.dials).isEqualTo(1)
        assertThat(stalled.map { it.shownOut() }).containsExactly(true, false).inOrder()
        stalled.forEach { it.close() }
    }

    @Test fun `one guest who goes on calling does not push out another who has not said who they are`() = test {
        val host = host(doors = 3)
        val stalled = List(3) { stall(0) }.toMutableList()
        socket().use { other ->
            repeat(5) { stalled += stall(0) }
            other.call(secret(1))
            until { host.about(1).status == LinkStatus.CONNECTED }
        }
        stalled.forEach { it.close() }
    }

    @Test fun `nobody has to go who has one door only, nor the one whom alone the address is for`() = test {
        val host = host(guests = 3, doors = 2)
        val each = List(2) { stall(it) }
        assertThat(socket().use { it.shownOut() }).isTrue()
        assertThat(each.map { it.shownOut() }).containsExactly(false, false)
        each.forEach { it.close() }
        host.engine.stop()
        host(guests = 1, doors = 2)
        val both = List(2) { stall(0) }
        assertThat(socket().use { it.shownOut() }).isTrue()
        assertThat(both.map { it.shownOut() }).containsExactly(false, false)
        both.forEach { it.close() }
    }

    @Test fun `whoever is added to an address that is there is told how things are at once`() = test {
        val host = host(guests = 1)
        host.engine.inside { add -> add(invited(1)) }
        assertThat(host.about(1).status).isEqualTo(LinkStatus.INVITE_OPEN)
        val other = guest(1)
        until { other.only.status == LinkStatus.CONNECTED && host.about(1).status == LinkStatus.CONNECTED }
        host.net.online.value = null
        until { host.about(0).status == LinkStatus.WAITING_FOR_NETWORK }
        host.engine.inside { add -> add(invited(2)) }
        assertThat(host.about(2).status).isEqualTo(LinkStatus.WAITING_FOR_NETWORK)
    }

    @Test fun `somebody new right after the last one has gone finds the address there`() = test {
        // What waits for the first call is held back, and with it the end of answering for the first guest.
        val asked = AtomicInteger(); val held = AtomicReference<Runnable>()
        val io = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) =
                if (asked.incrementAndGet() == 2) held.set(block) else Dispatchers.IO.dispatch(context, block)
        }
        val host = host(guests = 1, io = io)
        until { held.get() != null }
        host.engine.inside { add -> host.engine.burn(id(0)); add(invited(1)) }
        // More than enough for the next one to be answered for, if nothing kept that waiting.
        delay(200)
        held.get().run()
        until { host.about(1).status == LinkStatus.INVITE_OPEN }
        delay(50)
        assertThat(directory.keys).containsExactly(address)
        assertThat(refuses(secret(0))).isTrue()
        allConnected(host, listOf(guest(1)))
        host.engine.burn(id(1))
        until { directory.isEmpty() }
    }
}
