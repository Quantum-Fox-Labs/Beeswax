package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import org.junit.After
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/** Whole groups on one laptop: a host and up to nine others, each with a book, a hall and an engine of their own. */
abstract class GroupPhonesTest : PhonesTest() {

    class Disk(@Volatile var saved: GroupRecords = GroupRecords()) : GroupStore {
        @Volatile var full = false
        /** Asked before each time, and then it is not written down. */
        @Volatile var fails: () -> Boolean = { false }
        /** Told of what was written down, on the thread that did it. */
        @Volatile var wrote: (GroupRecords) -> Unit = {}
        override fun load() = saved
        override fun save(records: GroupRecords) { if (full || fails()) throw IOException("No space left on device"); saved = records; wrote(records) }
    }

    /** Somebody's phone, or the same one started again from what was on its [disk] and in its [notes]. */
    inner class Somebody(val name: String, val disk: Disk = Disk(), val notes: MemoryNotes = MemoryNotes(), askAgainMs: Long = 60_000, stalledMs: Long = 10_000, /** With the engine that the app has. */ real: Boolean = false, io: CoroutineDispatcher = Dispatchers.IO, /** As the app has it: an hour. */ graceMs: Long = 0, /** With [real]: something more urgent is on its way. */ yieldTo: () -> Boolean = { false }, pingEveryMs: Long = 1_000, val faces: MemoryPictures = MemoryPictures()) {
        lateinit var phone: Phone
        val book = GroupBook(disk) { phone.clock }
        /** The voices that could have been played by themselves, and how long ago they had been posted. */
        val voiced = CopyOnWriteArrayList<Pair<Note, Long>>()
        val hall = GroupHall(book, { phone.clock }, { phone.elapsed() }, { phone.logged += it }, graceMs, { ears }) { note, ago -> voiced += note to ago; ears?.came(note, ago) }
        /** What would play it as it comes, if there is one. */
        @Volatile var ears: GroupVoices? = null
        /** What came whole, and was told of. */
        val wholes = CopyOnWriteArrayList<Note>()
        /** What this phone calls the group. */
        var group = ""

        init {
            val house = object : House by hall {
                override fun whole(note: Note) { wholes += note; hall.whole(note) }
            }
            phone = Phone(notes = notes, faces = faces, links = book.links, house = house, askAgainMs = askAgainMs, stalledMs = stalledMs, io = io, pingEveryMs = pingEveryMs, deadAfterMs = 1_000_000,
                made = if (!real) null else { p -> groupEngine(p.net, book.links, notes, faces, house, { p.clock }, p::elapsed, { p.burnAfter }, { it == p.inUse }, yieldTo, { p.logged += it }) })
            hall.engine = phone.engine
        }

        val engine get() = phone.engine
        val now get() = book.records.value.group(group)!!
        val number get() = now.myNumber
        /** What the group looks like here. */
        val looks get() = engine.pictures.of(group)?.mark
        val talking get() = hall.now.value[group]?.talking.orEmpty()
        val there get() = engine.begun(group)
        suspend fun on() = apply { engine.start() }
        suspend fun off() = engine.stop()
        suspend fun tidied() = engine.onThread { hall.tidy() }
        suspend fun later(ms: Long) { phone.ahead += ms; tidied() }
        fun again(disk: Disk = this.disk, notes: MemoryNotes = this.notes, askAgainMs: Long = 60_000, graceMs: Long = 0, real: Boolean = false) =
            Somebody(name, disk, notes, askAgainMs, real = real, graceMs = graceMs, faces = faces).also { it.group = group }

        // What they do,
        fun begin() = engine.talk(group)!!
        fun speak(what: String, n: Int = 20) { begin().apply { say(what, n); end() } }
        suspend fun type(what: String) = assertThat(engine.sendFile(group, Kind.TEXT, what.toByteArray(), 0, phone.clock)).isTrue()
        suspend fun send(size: Int, kind: Kind = Kind.PHOTO) = assertThat(engine.sendFile(group, kind, Random(name.hashCode() + size).nextBytes(size), 0, phone.clock, if (kind == Kind.FILE) "from $name.pdf" else "")).isTrue()
        fun record(pieces: Int = 30) = engine.film(group, phone.clock)!!.apply { repeat(pieces) { add(Random(name.hashCode() + it).nextBytes(1_500)) }; assertThat(end(2_000)).isTrue() }
        suspend fun everything() { speak("voice of $name"); type("text of $name"); send(20_000); send(60_000, Kind.FILE); record() }

        // and what they see.
        /** Everything that is shown of the group: whose it is, what it is, and what is in it. */
        fun reads(of: String = group) = engine.notes.notes.value.filter { it.contactId == of && it.whole }
            .map { (if (it.seq == 0L) "?" else "${it.author} ${it.from}") + " ${it.kind} ${said(it)}" }
        private fun said(note: Note): String {
            val all = engine.notes.audio(note.id)
            return if (note.kind == Kind.VOICE || note.kind == Kind.TEXT) all.joinToString(" ") { String(it) } else "${note.name} ${ByteArrayOutputStream().also { all.forEach(it::write) }.toByteArray().contentHashCode()}"
        }
        fun texts() = reads().filter { " TEXT " in it }.map { it.substringAfter(" TEXT ") }
        fun voices() = engine.notes.notes.value.filter { it.contactId == group && it.kind == Kind.VOICE && it.whole && it.seq != 0L }.map { String(engine.notes.audio(it.id).first()).removeSuffix(" 0") }
        /** Not every change of it is shown, so this looks behind the list. */
        fun owed() = engine.notes.notes.value.flatMap { engine.notes.of(it.id)?.owed.orEmpty() }
    }
    /** A loudspeaker that only writes down what it was given last. */
    class Speaker : GroupVoices.Loud {
        val got = CopyOnWriteArrayList<String>()
        @Volatile var ended: Boolean? = null
        @Volatile override var idle = true
        override fun begin(note: Note, packets: List<ByteArray>, open: Boolean): Boolean { idle = false; got.clear(); ended = null; more(packets); if (!open) end(true); return true }
        override fun more(packets: List<ByteArray>): Boolean { got += packets.map { String(it) }; return true }
        override fun end(whole: Boolean) { ended = whole }
        override fun hush() { idle = true }
        override fun rest() = Unit
        override fun free() = Unit
    }
    fun Somebody.listens(out: Speaker) = GroupVoices(engine.notes, book.records, { true }, { GroupVoices.Waits() }, out, phone::elapsed).also { ears = it }

    fun WalkieEngine.Talk.say(what: String, n: Int = 20) = repeat(n) { packet("$what $it".toByteArray()) }

    suspend fun host(name: String = "Sam", real: Boolean = false, askAgainMs: Long = 60_000) = Somebody(name, real = real, askAgainMs = askAgainMs).on().also { it.group = it.hall.start("Hiking", name)!!.id }
    suspend fun Somebody.way(): Invite = Invite.parseForGroup((hall.oneTime(group) as GroupBook.Door.Way).link.invite.encodeForGroup())!!
    /** By a one-time link, up to where both know who is who. */
    suspend fun Somebody.lets(other: Somebody, incognito: Boolean = false) = other.also {
        it.on()
        val way = way()
        until { directory[way.address] != null }
        it.group = it.hall.joinWith(way, it.name, incognito)!!
        until { it.there && it.disk.saved.links.first { l -> l.id == it.group }.oldKey == null }
    }
    suspend fun together(vararg names: String): List<Somebody> { val hub = host(); return listOf(hub) + names.map { hub.lets(Somebody(it)) } }
    suspend fun ten() = together("Ann", "Bob", "Cid", "Dan", "Eve", "Fay", "Gus", "Hal", "Ida")

    /** Everybody has [count], the same and in the same order, each as if it were the only one, and nobody waits for anything. */
    suspend fun List<Somebody>.alike(count: Int) {
        val hub = first()
        until { all { it.reads().size == count && it.reads() == hub.reads() } && hub.owed().isEmpty() }
        delay(30)
        for (one in this) {
            assertThat(one.reads()).isEqualTo(hub.reads())
            assertThat(one.reads().none { it.startsWith("?") }).isTrue()
            val notes = one.engine.notes.notes.value.filter { it.contactId == one.group }
            assertThat(notes).hasSize(count)
            assertThat(notes.all { it.mine == (it.author == one.number) }).isTrue()
            assertThat(notes.filter { it.mine }.all { one.engine.notes.of(it.id)!!.delivered }).isTrue()
            assertThat(one.wholes.map { it.id }).containsNoDuplicates()
        }
    }

    // Somebody with an app of their own making.

    val sockets = CopyOnWriteArrayList<AutoCloseable>()
    @After fun hangUp() = sockets.forEach { it.close() }
    suspend fun caller(way: Invite, hello: Frame? = GroupFrames.Hello("Mal", incognito = false).frame()): Peer {
        until { directory[way.address] != null }
        val s = Socket("127.0.0.1", directory[way.address]!!).apply { soTimeout = 10_000 }
        return Peer(s, Handshake.call(s.getInputStream(), s.getOutputStream(), way.secret)).also {
            sockets += it
            if (hello != null) { it.say(hello); assertThat(it.next().type).isEqualTo(FrameType.GROUP_IS) }
        }
    }
    fun Peer.say(frame: Frame) = say(frame.type, frame.body)
    fun Peer.first(type: FrameType): Frame = generateSequence { any() }.first { it.type == type }
    fun Peer.offered() = GroupFrames.Offer.of(first(FrameType.GROUP_OFFER).body)!!
    fun Peer.start(id: Long) = say(FrameType.VOICE_START, id(id) + Quality.STANDARD.code)
    fun Peer.text(id: ByteArray) = say(FrameType.TEXT_OFFER, id + ByteBuffer.allocate(12).putInt(1).putLong(0).array())
    fun Peer.content(id: ByteArray, what: String) = say(FrameType.NOTE_PART, id + ByteBuffer.allocate(5).putInt(0).put(1).array() + byteArrayOf(0, what.length.toByte()) + what.toByteArray())
    fun id(n: Long) = ByteBuffer.allocate(8).putLong(n).array()
    fun bytes(id: String) = id.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    fun Frame.count() = ByteBuffer.wrap(body, 8, 4).int

    /** Hosts a group that [other] is in, by hand. */
    suspend fun Somebody.hostedByHand(): Pair<Peer, String> {
        val way = Invite(Base32.encode(Random(5).nextBytes(35)) + ".onion", Random(6).nextBytes(32), phone.clock + HOUR)
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).also { sockets += it }
        directory[way.address] = server.localPort
        val id = hall.joinWith(way, name, false)!!
        val s = server.accept().apply { soTimeout = 10_000 }
        val (session, _) = Handshake.answer(s.getInputStream(), s.getOutputStream(), listOf(Handshake.Key(way.secret, onlyHybrid = true)))
        val peer = Peer(s, session).also { sockets += it }
        assertThat(peer.next().type).isEqualTo(FrameType.GROUP_HELLO)
        return peer to id
    }

    fun trap() = GroupFrames.Group("Trap", 2, listOf(GroupFrames.Person(1, "Mal", host = true), GroupFrames.Person(2, "Ann")), true, true).frame()!!

    companion object { const val HOUR = 60 * 60 * 1000L }
}
