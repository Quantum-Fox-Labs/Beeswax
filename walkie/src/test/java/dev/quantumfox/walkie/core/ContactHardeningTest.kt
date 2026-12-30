package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/** Whatever goes wrong on the line of one contact ends that line at most. For groups see [HouseTest]. */
class ContactHardeningTest : PhonesTest() {

    /** What would have ended the app. */
    private val escaped = CopyOnWriteArrayList<Throwable>()
    private var before: Thread.UncaughtExceptionHandler? = null
    @Before fun watch() {
        before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> escaped += e }
    }
    @After fun unwatch() = Thread.setDefaultUncaughtExceptionHandler(before)

    /** Long enough to be kept. */
    private fun Phone.speak(id: String, what: String) = engine.talk(id)!!.apply { repeat(20) { packet(what.toByteArray()) }; end() }
    private fun Phone.trouble() = logged.filter { it.startsWith("Contact:") || it.startsWith("Call lost") }

    @Test fun `every frame may be cut short anywhere, or be nonsense`() = test {
        withPeer { a, peer ->
            val random = Random(3)
            // A burn has nothing in it that could be wrong.
            for (type in FrameType.entries) if (type != FrameType.PING && type != FrameType.BURN) {
                for (size in 0..40) peer.say(type, random.nextBytes(size))
                repeat(5) { peer.say(type, random.nextBytes(MOST_BODY)) }
            }
            peer.answers(peer::any)
            assertThat(a.trouble()).isEmpty()
            assertThat(a.only.status).isEqualTo(LinkStatus.CONNECTED)
        }
        assertThat(escaped).isEmpty()
    }

    @Test fun `a frame that something goes wrong about ends only that line, and it is dialled again`() = test {
        // One phone that calls two others.
        val a = Phone(); val b = Phone(); val c = Phone()
        phones.forEach { it.engine.start() }
        val toA = b.engine.join(a.invite(), "A").contactId!!
        val toC = b.engine.join(c.invite(), "C").contactId!!
        until { b.engine.contacts.value.count { it.status == LinkStatus.CONNECTED } == 2 && b.store.saved.all { it.oldKey == null } }
        a.connected(); c.connected()
        fun callsTo(id: String) = b.net.apart.count { it.startsWith(id) }
        val callsToC = callsTo(toC)
        b.ear.failsAt = "bad"
        val before = callsTo(toA)
        a.speak(a.only.contact.id, "bad")
        until { b.trouble().isNotEmpty() && callsTo(toA) > before }
        until { b.engine.connected(toA) && a.only.status == LinkStatus.CONNECTED }
        assertThat(b.trouble().toSet()).containsExactly("Contact: IllegalStateException")
        a.speak(a.only.contact.id, "good")
        until { "good" in b.ear.heard }
        // The other one has not noticed.
        assertThat(b.engine.connected(toC)).isTrue()
        assertThat(callsTo(toC)).isEqualTo(callsToC)
        assertThat(escaped).isEmpty()
    }

    @Test fun `running out of memory is only a lost line as well, on either side`() = test {
        for (hostIsShort in listOf(true, false)) {
            val (a, b) = pair()
            val short = if (hostIsShort) a else b
            val other = if (hostIsShort) b else a
            val before = b.net.dials
            short.notes.refuses = { throw OutOfMemoryError() }
            other.speak(other.only.contact.id, "much")
            until { "Call lost: OutOfMemoryError" in short.logged }
            short.notes.refuses = { false }
            until { b.net.dials > before && a.only.status == LinkStatus.CONNECTED && b.only.status == LinkStatus.CONNECTED }
            until { short.engine.notes.notes.value.any { it.whole } }
            a.engine.stop(); b.engine.stop()
        }
        assertThat(escaped).isEmpty()
    }

    @Test fun `what goes wrong on every new line is not tried without a pause`() = test {
        val (a, b) = pair()
        b.net.online.value = null
        until { b.only.status != LinkStatus.CONNECTED }
        // It waits for the line, and each time something goes wrong about it.
        assertThat(a.engine.sendFile(a.only.contact.id, Kind.TEXT, "poison".toByteArray(), 0, a.clock)).isTrue()
        b.notes.refuses = { error("no") }
        b.net.online.value = 2
        until { b.trouble().size >= 5 }
        val before = b.net.dials
        delay(1_000)
        // Up to a tenth of a second between two, see [Phone]; without a pause there would be hundreds.
        assertThat(b.net.dials - before).isIn(2..30)
        b.notes.refuses = { false }
        until { b.engine.notes.notes.value.any { it.whole } }
        assertThat(escaped).isEmpty()
    }

    @Test fun `looking after what is kept may go wrong too`() = test {
        val (a, b) = pair()
        a.speak(a.only.contact.id, "old")
        until { a.engine.notes.notes.value.any { it.delivered } }
        a.engine.stop()
        val a2 = Phone(a.store, a.notes).apply { burnAfter = 1; clock += 24 * 60 * 60 * 1000L }
        a2.notes.refuses = { error("no") }
        a2.engine.start()
        until { a2.trouble().isNotEmpty() }
        a2.notes.refuses = { false }
        a2.connected(); b.connected()
        assertThat(escaped).isEmpty()
    }

    // ---- burning ----

    @Test fun `it is not said to be burned before that is written down`() = test {
        withPeer { a, peer ->
            val key = a.only.contact.key
            a.store.full = true
            peer.say(FrameType.BURN)
            val came = ArrayList<FrameType>()
            assertThat(runCatching { while (true) came += peer.any().type }.exceptionOrNull()).isInstanceOf(IOException::class.java)
            assertThat(came).doesNotContain(FrameType.BURNED)
            assertThat(a.store.saved).hasSize(1)
            a.store.full = false
            Peer(a, key).use { again ->
                again.say(FrameType.BURN)
                assertThat(again.next().type).isEqualTo(FrameType.BURNED)
                assertThat(a.store.saved).isEmpty()
                assertThat(a.engine.contacts.value).isEmpty()
            }
        }
    }

    @Test fun `burned while the other phone is full, it goes from both once there is room, and that is told once`() = test {
        for (hostBurns in listOf(true, false)) {
            val (a, b) = pair()
            val burner = if (hostBurns) a else b
            val other = if (hostBurns) b else a
            val told = CopyOnWriteArrayList<WalkieEvent>()
            val listening = CoroutineScope(Dispatchers.Default)
            listening.launch { other.engine.events.collect { if (it is WalkieEvent.BurnedByOther) told += it } }
            delay(50)
            other.store.full = true
            burner.engine.burn(burner.only.contact.id)
            until { other.store.lost.get() >= 2 }
            assertThat(burner.store.saved).hasSize(1)
            other.store.full = false
            until { a.store.saved.isEmpty() && b.store.saved.isEmpty() && told.isNotEmpty() }
            delay(100)
            assertThat(told).hasSize(1)
            listening.cancel()
            a.engine.stop(); b.engine.stop()
        }
    }

    @Test fun `a phone that dies before the burn is written down hears of it again`() = test {
        for (hostBurns in listOf(true, false)) {
            val (a, b) = pair()
            val burner = if (hostBurns) a else b
            val other = if (hostBurns) b else a
            other.store.full = true
            burner.engine.burn(burner.only.contact.id)
            until { other.store.lost.get() > 0 }
            other.engine.stop()
            other.store.full = false
            assertThat(other.store.saved).hasSize(1)
            Phone(other.store, other.notes).engine.start()
            until { a.store.saved.isEmpty() && b.store.saved.isEmpty() }
            burner.engine.stop()
        }
    }
}
