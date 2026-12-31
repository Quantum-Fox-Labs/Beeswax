package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Whole phones on one laptop, for tests to build on: real engines and real sockets, with Tor's place taken by a phone book. */
abstract class PhonesTest {

    /** Everybody's published addresses. */
    val directory = ConcurrentHashMap<String, Int>()

    inner class FakeNet : OnionNet {
        override val online = MutableStateFlow<Int?>(1)
        override val moves = MutableStateFlow(0)
        val sockets = CopyOnWriteArrayList<Socket>()
        @Volatile var dials = 0
        val asked = CopyOnWriteArrayList<OnionNet.Where>()
        /** What keeps the ways of one call through Tor apart from those of another. */
        val apart = CopyOnWriteArrayList<String>()
        /** How many calls from now on are never answered, like one to where a phone used to be. */
        val unanswered = AtomicInteger()
        /** How many of the next requests about an address fail, whatever they are. */
        val failing = AtomicInteger()
        /** Told of each use of a socket that can take a while, on the thread that does it. */
        @Volatile var touched: (String) -> Unit = {}
        private inner class Watched : Socket() {
            override fun getInputStream(): InputStream = object : FilterInputStream(super.getInputStream()) {
                override fun read(): Int { touched("read"); return super.read() }
                override fun read(b: ByteArray, off: Int, len: Int): Int { touched("read"); return super.read(b, off, len) }
            }
            override fun getOutputStream(): OutputStream = super.getOutputStream().let { out ->
                object : OutputStream() {
                    override fun write(b: Int) { touched("written"); out.write(b) }
                    override fun write(b: ByteArray, off: Int, len: Int) { touched("written"); out.write(b, off, len) }
                    override fun flush() = out.flush()
                }
            }
        }
        private fun mayFail() { if (failing.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) throw IOException("trouble") }
        override suspend fun publish(key: String?, localPort: Int): OnionNet.Published {
            mayFail()
            val address = key ?: (Base32.encode(Random.nextBytes(35)) + ".onion")
            if (directory.putIfAbsent(address, localPort) != null) throw IOException("collision")
            return OnionNet.Published(address, address)
        }
        override suspend fun unpublish(address: String) { mayFail(); directory.remove(address) }
        override fun dial(address: String, isolation: String, where: OnionNet.Where, opened: (Socket) -> Unit): Socket {
            dials++
            touched("called")
            asked += where
            apart += isolation
            if (unanswered.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) {
                ServerSocket(0).use { nobody -> Socket("127.0.0.1", nobody.localPort).also(opened).use { it.getInputStream().read() } }
                throw IOException("no answer")
            }
            val port = directory[address] ?: throw IOException("not found")
            return Watched().also { opened(it); it.connect(InetSocketAddress("127.0.0.1", port)); sockets += it }
        }
        fun cutEverything() { sockets.forEach { it.close() }; sockets.clear() }
    }

    inner class Phone(
        val store: MemoryStore = MemoryStore(), val notes: MemoryNotes = MemoryNotes(), val faces: MemoryPictures = MemoryPictures(),
        openingMs: Long = 20_000, stalledMs: Long = 10_000, io: CoroutineDispatcher = Dispatchers.IO, doors: Int = 6, tellForMs: Long = WEEK_MS,
        house: House? = null, aside: Aside = Aside.None, askAgainMs: Long = 60_000, fileMost: Int = NoteBook.FILE_MOST, pingEveryMs: Long = 50, deadAfterMs: Long = 600, callAgainMs: Long = 150,
        /** In the place of [store]. */
        links: ContactStore? = null,
        dayMost: Long = Allowance.MOST_A_DAY,
        /** In the place of the one below, which is impatient. */
        made: ((Phone) -> WalkieEngine)? = null,
    ) {
        val net = FakeNet()
        val ear = Ear()
        val screen = Screen()
        /** What it would have written in its log. */
        val logged = CopyOnWriteArrayList<String>()
        /** Told of it as well, on the thread that does. */
        @Volatile var logs: (String) -> Unit = {}
        @Volatile var clock = System.currentTimeMillis()
        /** How much later it is than it really is, by the clock that never goes back. */
        @Volatile var ahead = 0L
        fun elapsed() = System.nanoTime() / 1_000_000 + ahead
        @Volatile var burnAfter = 0L
        @Volatile var startsAt = Quality.STANDARD
        @Volatile var inUse: String? = null
        val engine = made?.invoke(this) ?: WalkieEngine(
            net, links ?: store, notes, ear, faces, wallMs = { clock }, elapsedMs = ::elapsed, pingEveryMs = pingEveryMs, deadAfterMs = deadAfterMs,
            newBackoff = { Backoff(firstMs = 20, mostMs = 100) }, callAgainMs = callAgainMs,
            openingMs = openingMs, stalledMs = stalledMs,
            startQuality = { startsAt }, burnAfterMs = { burnAfter }, inUse = { it == inUse }, film = screen,
            io = io, doors = doors, tellForMs = tellForMs, house = house, aside = aside, askAgainMs = askAgainMs, fileMost = fileMost, dayMost = dayMost, log = { logged += it; logs(it) },
        )
        init { phones += this }
        val only get() = engine.contacts.value.single()
        suspend fun connected() = engine.contacts.first { l -> l.any { it.status == LinkStatus.CONNECTED } }
        suspend fun invite(): Invite {
            val id = engine.invite("Other")
            val text = engine.contacts.value.first { it.contact.id == id }.contact.invite.encode()
            engine.contacts.first { l -> l.first { it.contact.id == id }.status == LinkStatus.INVITE_OPEN }
            return Invite.parse(text)!!
        }
    }

    val phones = mutableListOf<Phone>()

    @After fun off() = runBlocking { phones.forEach { it.engine.stop() } }

    fun test(block: suspend () -> Unit) = runBlocking { withTimeout(20_000) { block() } }

    suspend fun pair(callAgainMs: Long = 150, new: () -> Phone = { Phone(callAgainMs = callAgainMs) }): Pair<Phone, Phone> {
        val a = new(); val b = new()
        a.engine.start(); b.engine.start()
        assertThat(b.engine.join(a.invite(), "First").problem).isNull()
        a.connected(); b.connected()
        until { b.store.saved.single().oldKey == null }
        return a to b
    }

    suspend fun until(what: () -> Boolean) { while (!what()) delay(5) }

    /** How much is waiting in there or being done. Nobody outside may make that more and more. */
    fun WalkieEngine.underWay(): Int = WalkieEngine::class.java.getDeclaredField("running")
        .run { isAccessible = true; get(this@underWay) as CoroutineScope }.coroutineContext[Job]!!.children.count()

    /** On the line in the place of the contact a phone was paired with, saying what it is told to. */
    inner class Peer internal constructor(private val socket: Socket, session: Session) : AutoCloseable {
        private constructor(socket: Socket, key: ByteArray) : this(socket, Handshake.call(socket.getInputStream(), socket.getOutputStream(), key))
        /** Calls [phone]. */
        constructor(phone: Phone, key: ByteArray) : this(Socket("127.0.0.1", directory[phone.only.contact.address]!!).apply { soTimeout = 10_000 }, key)

        private val writer = FrameWriter(socket.getOutputStream(), session.sendKey)
        private val reader = FrameReader(socket.getInputStream(), session.receiveKey)

        /** Pings keep coming, so waiting for something that never does would not end by itself. */
        private val patience = System.nanoTime() + 15_000_000_000

        fun say(type: FrameType, body: ByteArray = Frame.EMPTY) = synchronized(writer) { writer.write(Frame(type, body)) }

        /** Told of everything that comes, signs of life as well. */
        var hears: (Frame) -> Unit = {}

        /** The next that is not about the line itself nor what every line begins with. */
        fun next(): Frame {
            while (true) any().let { if (it.type != FrameType.PICTURE_IS && it.type != FrameType.CAN) return it }
        }

        /** The next but for signs of life, which are answered meanwhile. */
        fun any(): Frame {
            while (true) {
                check(System.nanoTime() < patience) { "It never came" }
                val frame = reader.read() ?: continue
                hears(frame)
                when (frame.type) {
                    FrameType.PING -> say(FrameType.PONG, frame.body)
                    FrameType.PONG -> if (frame.body.contentEquals(MARK)) return frame
                    else -> return frame
                }
            }
        }

        /** What the phone says its clock is. */
        fun clock(): Long {
            while (true) reader.read()?.let { if (it.type == FrameType.PING) return ByteBuffer.wrap(it.body).long }
        }

        /** Until everything said so far has been dealt with. Answers with what was said back. */
        fun answers(next: () -> Frame = ::next): List<Frame> {
            say(FrameType.PING, MARK)
            return generateSequence { next().takeIf { it.type != FrameType.PONG } }.toList()
        }

        fun offer(id: Long, total: Int) =
            say(FrameType.NOTE_OFFER, ByteBuffer.allocate(21).putLong(id).putInt(total).put(Quality.STANDARD.code).putLong(0).array())
        fun part(id: Long, start: Int, packets: List<ByteArray>) =
            say(FrameType.NOTE_PART, ByteBuffer.allocate(13 + packets.sumOf { 2 + it.size }).putLong(id).putInt(start).put(1)
                .apply { packets.forEach { putShort(it.size.toShort()).put(it) } }.array())
        /** A video as it is recorded, and then its end. */
        fun film(id: Long, format: Int = 1) =
            say(FrameType.VIDEO_LIVE, ByteBuffer.allocate(17).putLong(id).putLong(0).put(format.toByte()).array())
        fun filmed(id: Long, total: Int) =
            say(FrameType.VIDEO_OFFER, ByteBuffer.allocate(24).putLong(id).putInt(total).putLong(0).putInt(5_000).array())
        /** As a version that takes videos as they are recorded. */
        suspend fun canWatch(phone: Phone) {
            // First no: the phone it was paired with before had said yes, and might be the one still remembered.
            for (yes in listOf(false, true)) {
                say(FrameType.CAN, byteArrayOf(if (yes) 1 else 0))
                until { phone.engine.takesLive(phone.only.contact.id) == yes }
            }
        }
        /** Everything that comes until nothing more does. */
        suspend fun rest(): List<Frame> = List(12) { delay(15); answers() }.flatten()
        fun has(id: ByteArray, count: Int) = say(FrameType.NOTE_HAVE, id + ByteBuffer.allocate(4).putInt(count).array())
        override fun close() = socket.close()
    }

    /** One phone, with a [Peer] on the line where the other was. */
    suspend fun withPeer(phone: Phone = Phone(), block: suspend (Phone, Peer) -> Unit) {
        val b = Phone()
        phone.engine.start(); b.engine.start()
        b.engine.join(phone.invite(), "A")
        phone.connected(); b.connected()
        until { b.store.saved.single().oldKey == null }
        b.engine.stop()
        until { phone.only.status != LinkStatus.CONNECTED }
        Peer(phone, b.store.saved.single().key).use { peer ->
            phone.connected()
            block(phone, peer)
        }
    }

    private companion object {
        val MARK = ByteArray(8) { 7 }
        const val WEEK_MS = 7 * 24 * 60 * 60 * 1000L
    }
}

class MemoryStore(@Volatile var saved: List<Contact> = emptyList()) : ContactStore {
    /** How many times it cannot be opened, as when the keystore is not itself yet. */
    val closed = AtomicInteger()
    @Volatile var full = false
    /** Saves that failed. */
    val lost = AtomicInteger()
    /** Told before each time it is written down, on the thread that does it. */
    @Volatile var saving: () -> Unit = {}
    override fun load(): List<Contact> {
        if (closed.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) throw java.security.ProviderException("busy")
        return saved
    }
    override fun save(contacts: List<Contact>) {
        saving()
        if (full) { lost.incrementAndGet(); throw IOException("No space left on device") }
        saved = contacts.toList()
    }
}

/** Keeps what a phone would have on its disk, so it can be started again from it. */
class MemoryNotes : NoteStore {
    val about = ConcurrentHashMap<String, Note>()
    val sound = ConcurrentHashMap<String, List<ByteArray>>()
    /** Nothing can be written. */
    @Volatile var full = false
    /** There is space to begin another. */
    @Volatile var room = true
    val closed = AtomicInteger()
    val reads = AtomicInteger()
    /** Asked about each note before it is written down, and told of it just after, on the thread that does it. */
    @Volatile var refuses: (Note) -> Boolean = { false }
    @Volatile var saved: (Note) -> Unit = {}
    /** Told of each that has been deleted, in the same way. */
    @Volatile var deleted: (String) -> Unit = {}
    /** Told after each change of a file, of whatever sort: a note has two, and both go one after the other. */
    @Volatile var wrote: () -> Unit = {}
    /** Asked before each file is written, and then it is not. */
    @Volatile var fails: () -> Boolean = { false }
    /** As the disk is now, for another phone to go on from. */
    fun copy() = MemoryNotes().also { it.about += about; it.sound += sound }
    override fun load(): List<Note> {
        if (closed.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) throw java.security.ProviderException("busy")
        return about.values.toList()
    }
    override fun audio(id: String): List<ByteArray> { reads.incrementAndGet(); return sound[id].orEmpty() }
    override fun saveAudio(id: String, packets: List<ByteArray>, lasting: Boolean): Boolean {
        if (full || fails()) return false
        sound[id] = packets.toList()
        wrote()
        return true
    }
    override fun saveNote(note: Note, lasting: Boolean): Boolean {
        if (refuses(note) || full || fails()) return false
        about[note.id] = note
        saved(note)
        wrote()
        return true
    }
    override fun hasRoom() = room
    override fun deleteAudio(id: String) { sound.remove(id); wrote() }
    override fun delete(id: String) { deleteAudio(id); about.remove(id); deleted(id); wrote() }
}

class MemoryPictures : PictureStore {
    val saved = ConcurrentHashMap<String, ByteArray>()
    /** How many times they cannot be opened. */
    val closed = AtomicInteger()
    override fun load(): Map<String, ByteArray> {
        if (closed.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) throw java.security.ProviderException("busy")
        return saved.toMap()
    }
    @Volatile var full = false
    override fun save(id: String, jpeg: ByteArray): Boolean { if (!full) saved[id] = jpeg; return !full }
    override fun delete(id: String) { saved.remove(id) }
}

class Ear : VoiceSink {
    val heard = CopyOnWriteArrayList<String>()
    @Volatile var listening = true
    /** The packet that nobody has thought of. */
    @Volatile var failsAt: String? = null
    override fun started(contactId: String, note: String?): Boolean { heard += "start"; return listening }
    override fun packet(contactId: String, packet: ByteArray) {
        check(String(packet) != failsAt) { "about $contactId" }
        heard += String(packet)
    }
    override fun ended(contactId: String) { heard += "end" }
    override fun dropped(contactId: String) { heard += "dropped" }
}

class Screen : FilmSink {
    val seen = CopyOnWriteArrayList<String>()
    val got = CopyOnWriteArrayList<ByteArray>()
    override fun started(contactId: String, note: String) { seen += "start" }
    override fun pieces(contactId: String, note: String, pieces: List<ByteArray>) { got.addAll(pieces) }
    override fun ended(contactId: String, note: String, whole: Boolean) { seen += if (whole) "whole" else "cut" }
}
