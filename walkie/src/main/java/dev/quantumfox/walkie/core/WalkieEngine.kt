package dev.quantumfox.walkie.core

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/** The road between phones. Tor in the app; a loopback in the tests. */
interface OnionNet {
    /** A number while the network is usable, a new one whenever addresses must be published again. */
    val online: StateFlow<Int?>
    /** Goes up when this phone has moved: open lines still work, but better ones can be had now. */
    val moves: StateFlow<Int>
    class Published(val address: String, val key: String)
    suspend fun publish(key: String?, localPort: Int): Published
    suspend fun unpublish(address: String)
    /**
     * Blocking. [opened] gets the socket before the wait, so it can be closed to give up.
     */
    fun dial(address: String, isolation: String, where: Where, opened: (Socket) -> Unit): Socket
    /** There is a line to it, or there was one until now. That a call was answered does not say so: it may only have been to turn this phone away. */
    fun lineTo(address: String) = Unit
    enum class Where {
        /** Go by what is remembered: it was this phone that moved, not the other. Saves seconds. */
        REMEMBERED,
        /** Look the address up again if it has been reached before, as that line has dropped. */
        USUAL,
        /** Look it up again whatever is remembered. */
        AFRESH,
    }
}

/** Where arriving speech goes. */
interface VoiceSink {
    /** Answers whether it will be heard. [note] is what it is kept as, if it is. */
    fun started(contactId: String, note: String?): Boolean
    fun packet(contactId: String, packet: ByteArray)
    fun ended(contactId: String)
    fun dropped(contactId: String)
    object None : VoiceSink {
        override fun started(contactId: String, note: String?) = false
        override fun packet(contactId: String, packet: ByteArray) = Unit
        override fun ended(contactId: String) = Unit
        override fun dropped(contactId: String) = Unit
    }
}

/** Where a video goes that is being recorded on the other phone. Called on the engine's thread, and must not block. */
interface FilmSink {
    fun started(contactId: String, note: String)
    /** The next ones, with none missing before them. */
    fun pieces(contactId: String, note: String, pieces: List<ByteArray>)
    /** Nothing more comes this way. [whole]: that was all of it; if not, the rest is fetched as for any note. */
    fun ended(contactId: String, note: String, whole: Boolean)
    object None : FilmSink {
        override fun started(contactId: String, note: String) = Unit
        override fun pieces(contactId: String, note: String, pieces: List<ByteArray>) = Unit
        override fun ended(contactId: String, note: String, whole: Boolean) = Unit
    }
}

enum class LinkStatus { OFF, WAITING_FOR_NETWORK, INVITE_OPEN, CONNECTING, RETRYING, REFUSED, CONNECTED }

class ContactState(
    val contact: Contact,
    val status: LinkStatus,
    /** One way, roughly; null until measured. */
    val delayMs: Long?,
    /** Connected, but they have not been heard for longer than usual. */
    val quiet: Boolean = false,
    /** It is a group and no person: then all but its name, its id and whether it is muted is in here. */
    val group: GroupPart? = null,
    /** Whether their version knows of groups. Null while they are not there, and until they have said something. */
    val knowsGroups: Boolean? = null,
)

sealed interface WalkieEvent {
    class Met(val contactId: String) : WalkieEvent
    class BurnedByOther(val contactId: String, val name: String) : WalkieEvent
    /** They are ringing this phone, or have stopped. */
    class Ring(val contactId: String, val on: Boolean) : WalkieEvent
    /** About a ring from this phone: it has arrived, or somebody has come to it. */
    class RingAnswer(val contactId: String, val seen: Boolean) : WalkieEvent
}

/**
 * Everybody we have a channel with, and the job of keeping each channel open.
 *
 * Whoever made the invite answers on an onion address made for that one person; the other
 * phone calls it, and calls again whenever the line drops. A contact therefore learns
 * nothing that could be compared with what another contact knows.
 *
 * No Android in here. All changes to who is known happen on one thread ([serial]), and are
 * saved before anything else is told about them.
 *
 * With a [house] it keeps the lines of groups instead, and only those: see [House] for how they
 * differ. Without one, which is how contacts have it, nothing here does anything for groups.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WalkieEngine(
    private val net: OnionNet,
    private val store: ContactStore,
    noteStore: NoteStore,
    private val voice: VoiceSink,
    pictureStore: PictureStore,
    private val wallMs: () -> Long = System::currentTimeMillis,
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val pingEveryMs: Long = 5_000,
    private val deadAfterMs: Long = 25_000,
    private val newBackoff: () -> Backoff = { Backoff() },
    /** How long a call may go unanswered before another is made beside it. */
    private val callAgainMs: Long = 7_000,
    /** How long somebody who calls here may take to show that they know the key. */
    private val openingMs: Long = 20_000,
    /** How long a note on its way may stand still before others need not wait for it. */
    private val stalledMs: Long = 10_000,
    /** How this phone sends to somebody new, until it is set for them. */
    private val startQuality: () -> Quality = { Quality.STANDARD },
    /** How long after they are done with notes burn by themselves; 0 for never. */
    private val burnAfterMs: () -> Long = { 0 },
    /** Whether that note is being played, and has to wait. */
    private val inUse: (String) -> Boolean = { false },
    private val film: FilmSink = FilmSink.None,
    /** Where sockets are waited for. Each open line holds a thread of it. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** How many may be shaking hands on one address at once. */
    private val doors: Int = 6,
    /** How long a burned channel is kept, out of sight, for the other phone to be told. */
    private val tellForMs: Long = 7 * 24 * 60 * 60 * 1000L,
    private val house: House? = null,
    /** What contacts say about groups goes there, and that they know of them. */
    private val aside: Aside = Aside.None,
    /** Whether something more urgent is on its way by another engine, so that this one sends less at once. */
    private val yieldTo: () -> Boolean = { false },
    /** In a group: how long after a "not now" to ask again. */
    private val askAgainMs: Long = 60_000,
    /** In a group: the largest file, in bytes. */
    private val fileMost: Int = NoteBook.FILE_MOST,
    /** In a group: how much one of the others may send in a day, in bytes. */
    private val dayMost: Long = Allowance.MOST_A_DAY,
    /** After a line has dropped, up to so much longer before calling again, by chance: whoever was called may have lost others as well. */
    private val spreadMs: Long = 0,
    /** Never given a name, an address or a key. */
    private val log: (String) -> Unit = {},
    /** How long the lines of another engine on this phone take there and back, for [log]. */
    private val elsewhere: () -> List<Long> = { emptyList() },
) {
    private val serial = Dispatchers.Default.limitedParallelism(1)
    private val random = SecureRandom()

    /** What is known about one contact while running; the lasting part is [contact]. */
    private inner class Entry(@Volatile var contact: Contact) {
        /** Calls them. For those who call here there is the [Reception]. */
        var job: Job? = null
        @Volatile var link: Link? = null
        @Volatile var status = LinkStatus.OFF
        @Volatile var delayMs: Long? = null
        /** Nothing has come over [link] for longer than usual. */
        val silent = MutableStateFlow(false)
        /** [link] still works, but another is wanted in its place. */
        val replace = MutableStateFlow(false)
        /** For [replace]: they asked for it, and not this phone. */
        @Volatile var theyAsked = false
        /** This phone is talking to them. */
        @Volatile var speaking = false
        /** In a group: and what is said is going out over [link], none of it missing. */
        @Volatile var saysLive = false
        /** The note coming in over [link] as it is spoken. */
        @Volatile var receiving: String? = null
        /** The video this phone is recording for them, on the line or not. */
        @Volatile var filming: String? = null
        /** The one that goes out over [link] as it is recorded. */
        @Volatile var goingLive: String? = null
        /** It is being recorded, and goes out as it is. */
        val filmsLive get() = filming.let { it != null && it == goingLive }
        /** They have said that they take a video as it is recorded. Still known when the line has gone, so that the camera can be made ready. */
        @Volatile var takesLive = false
        /** In a group: they have said in their greeting on [link] that they take what is said as it is said. */
        @Volatile var hearsLive = false
        /** Or, as its host, that they pass it on like that. */
        @Volatile var passesOn = false
        /** What the host of a group has passed on that is not a note yet. Lasts from line to line. */
        val ahead = Ahead(elapsedMs)
        /** The video coming in over [link] as it is recorded. */
        @Volatile var watching: String? = null
        /** [watching] is of a kind this version knows, so [film] has been told of it. */
        var showing = false
        /** Their picture, on its way over [link]. */
        var picture: PictureComing? = null
        /** What is going out over [link]. */
        var outbox = Outboxes()
        /** Since the caller's loop last looked. */
        @Volatile var lineWasUp = false
        /** In a group: both sides know who is who on [link], so notes may go over it. */
        @Volatile var begun = false
        /** In a group: what they call the voice they have begun to send, also if it was not taken. */
        var saying: String? = null
        /** This is the phone of a group's host, and at the other end is one of its members. */
        val isMember get() = house != null && contact.role == Role.HOST
        /** What they may still ask of this phone, as somebody in a group or its host. Lasts from line to line. */
        val allowance = Allowance(dayMost, ofHost = contact.role == Role.CALLER, elapsedMs)
        /** Whether they know of groups, as a contact. Null until they have said so on [link]. */
        @Volatile var knowsGroups: Boolean? = null
        /** Poked to cut a wait short. */
        val hurry = Channel<Unit>(1, BufferOverflow.DROP_OLDEST)
    }

    /** For the screens and the loudspeaker there is [Notebooks]. */
    internal val notes = if (house == null) NoteBook(noteStore, wallMs) else NoteBook(noteStore, Note.AS_POSTED, wallMs)
    val pictures = PictureBook(pictureStore)


    /**
     * One for what was recorded, one for what was typed and one for files: a message must not wait
     * minutes behind a file, nor for ever behind a video that an earlier version says nothing about.
     * In a group voices have one of their own, as there whoever does not hear them as they are said waits for all of it.
     */
    private inner class Outboxes {
        val notes = Outbox()
        val texts = Outbox()
        val files = Outbox()
        val voices = Outbox()
        val all = listOf(voices, notes, texts, files)
        val pace: Pace = Pace({ entries.values.map { it.outbox.pace } }, stalledMs, elapsedMs)
        /** In a group: burned ones they had no room to be told of, and are told of again in a while. */
        val retold = HashSet<String>()
        /** Something is on its way that should not wait behind more than one lot of what is in [box]. Files hold up nothing. */
        fun hurried(box: Outbox) = all.any { it !== files && it !== box && !it.freeFor("") }
        fun of(kind: Kind) = when (kind) { Kind.TEXT -> texts; Kind.FILE -> files; Kind.VOICE -> if (house == null) notes else voices; else -> notes }
        fun done(id: String) = all.forEach { it.done(id) }
        fun forget() { notes.sound = null; texts.sound = null; files.sound = null; notes.live = null }
    }

    /**
     * What goes out over one line besides speech. One note at a time, so that speech begun
     * meanwhile waits behind what is on its way of it and not of each. Used on [serial] only.
     */
    private inner class Outbox {
        /** The note being sent. */
        val note = MutableStateFlow<String?>(null)
        /** How much of it they have said they have, and when that last changed. */
        private var there = -1
        private var movedAt = 0L
        /** Its sound, read once and not again for every few packets. */
        var sound: Pair<String, List<ByteArray>>? = null
        /** The video going out as it is recorded, until they have answered its offer. */
        var live: Film? = null
        /** Offered on this line, or waiting to be. */
        val asked = HashSet<String>()
        /** Offered on this line. */
        val offered = HashSet<String>()
        /** They have said "not now", so until then nothing is offered. */
        var restUntil = Long.MIN_VALUE / 2
        /** How often in a row nothing has come of it. */
        private var inVain = 0
        /** In a group: not to be sent just now, and offered again in a while. Those after them do not wait for that. */
        val aside = HashSet<String>()

        /** An earlier version never answers about a video, and must not hold up the rest. */
        fun freeFor(id: String) = note.value.let { it == null || it == id } || waiting == null && elapsedMs() - movedAt > stalledMs

        fun begun(id: String) { if (note.value != id) { since = elapsedMs(); had = -1 }; note.value = id; there = -1; movedAt = elapsedMs() }
        /** Since when [note] has been on its way. */
        var since = 0L
            private set
        /** How much of it they had when they first said so; -1 until then. */
        var had = -1

        /** In a group: the note whose next lot is held back for something more urgent. */
        var waiting: String? = null

        /** In a group: how long to wait before asking again. Somebody whose phone is full may not see to it for days. */
        fun pause(): Long = askAgainMs * PAUSES[inVain.coerceAtMost(PAUSES.lastIndex)].also { inVain++ }
        /** Said again while it rests, as of each thing spoken meanwhile, it was not asked in vain once more. */
        fun rest() { if (elapsedMs() >= restUntil) restUntil = elapsedMs() + pause() }
        /** They have taken something, or have room again. */
        fun taken() { inVain = 0; restUntil = minOf(restUntil, elapsedMs()) }

        /** False if another has taken its place meanwhile: then it has to wait again. */
        fun answered(id: String, count: Int): Boolean {
            if (note.value != id) { if (freeFor(id)) begun(id) else return false }
            if (count != there) { there = count; movedAt = elapsedMs() }
            return true
        }

        /** They have it, or it has gone. */
        fun done(id: String) {
            if (sound?.first == id) sound = null
            if (live?.note == id) live = null
            if (waiting == id) waiting = null
            if (note.value == id) note.value = null
        }
    }

    /**
     * One address, and everybody who calls it, each with a key of their own. It is there as long
     * as there is one of them; for a contact there is only ever that one. Used on [serial] only.
     */
    private class Reception(val address: String, val onionKey: String?) {
        val guests = ArrayList<Entry>()
        var job: Job? = null
        /** Held while the address is answered, so that a new [job] waits until the last one has taken it down. */
        val hosting = Mutex()
    }

    private val receptions = HashMap<String, Reception>()

    private val entries = LinkedHashMap<String, Entry>()
    private val loading = Mutex()
    private var loaded = false
    /** Somebody changed since the contacts could last be written down. */
    private var unsaved = false
    private var running: CoroutineScope? = null
    /** In a group: the [house] has set things in order, and lines may begin. */
    private var opened = false

    private val _contacts = MutableStateFlow<List<ContactState>>(emptyList())
    val contacts: StateFlow<List<ContactState>> = _contacts.asStateFlow()

    private val _events = MutableSharedFlow<WalkieEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<WalkieEvent> = _events.asSharedFlow()

    private val _stuck = MutableStateFlow(false)
    /** The contacts have not opened for a good while, so that nobody being shown does not mean there is nobody. */
    val stuck: StateFlow<Boolean> = _stuck.asStateFlow()

    private val _anybody = MutableStateFlow(false)
    /** Whether there is anybody to keep a line to, or who has yet to be told that their channel is gone. */
    val anybody: StateFlow<Boolean> = _anybody.asStateFlow()

    // ---- on and off ----

    /** Returns once it is known who there is, which can take a while when the keystore is out of order. */
    suspend fun load() = withContext(serial) {
        loading.withLock {
            if (loaded) return@withLock
            // Not without them, however long it takes: the next save would be of nobody at all,
            // and their pictures would be taken for strays.
            val known = opened("Contacts", Int.MAX_VALUE) { store.load() }.orEmpty()
            _stuck.value = false
            synchronized(entries) { known.forEach { entries[it.id] = Entry(it) } }
            // If this fails, [tidy] goes on trying.
            opened("Notes", 3) { notes.load() }
            opened("Pictures", 3, ::openPictures)
            loaded = true
            show()
        }
    }

    private fun openPictures() = pictures.load(house?.pictured() ?: entries.values.filter { it.contact.burnedAt == 0L }.mapTo(HashSet()) { it.contact.id })

    /** Null if it could not be opened in so many [tries]. */
    private suspend fun <T> opened(what: String, tries: Int, open: () -> T): T? {
        val backoff = newBackoff()
        for (n in 1..tries) {
            try {
                return open()
            } catch (e: Exception) {
                log("$what not opened: ${e.javaClass.simpleName}")
            }
            if (n == LONG_WAITED) _stuck.value = true
            if (n < tries) delay(backoff.next().coerceAtMost(KEEN_PAUSE_MS))
        }
        return null
    }

    suspend fun start() {
        load()
        withContext(serial) {
            if (running != null) return@withContext
            // What goes wrong about one of them must not take the others with it, nor the app.
            val scope = CoroutineScope(SupervisorJob() + serial + CoroutineExceptionHandler { _, e -> wentWrong(e) })
            running = scope
            if (house == null) entries.values.forEach { run(it) } else openHouse()
            scope.launch {
                while (true) {
                    try { tidy() } catch (e: CancellationException) { throw e } catch (e: Throwable) { wentWrong(e) }
                    delay(30_000)
                }
            }
            // The network coming back is a better reason to try than the clock.
            scope.launch { net.online.filterNotNull().collect { hurry() } }
            if (house == null) scope.launch { net.moves.drop(1).collect { entries.values.forEach { moved(it) } } }
            // All of a group calling at once would be more than a phone that has just moved can answer.
            else scope.launch { net.moves.drop(1).collectLatest { for (entry in entries.values.toList()) if (moved(entry)) delay(APART_MS) } }
        }
    }

    suspend fun stop() = withContext(serial) {
        val scope = running ?: return@withContext
        running = null
        scope.coroutineContext[Job]!!.cancelAndJoin()
        receptions.clear()
        opened = false
        wholes.clear()
        sounds.clear()
        entries.values.forEach { it.link = null; it.job = null; it.status = LinkStatus.OFF; it.delayMs = null }
        safely(null) { air.clear() }
        if (unsaved) save()
        show()
    }

    /** Only the one who calls can make a new line; the other one asks for it. Answers whether it was asked for. */
    private fun moved(entry: Entry): Boolean {
        val link = entry.link ?: return false
        if (entry.contact.role == Role.CALLER) { entry.replace.value = true; return false }
        return link.send(Frame(FrameType.CALL_AGAIN))
    }

    /** Try everybody now instead of waiting out the current pause. */
    fun hurry() { synchronized(entries) { entries.values.toList() }.forEach { it.hurry.trySend(Unit) } }

    // ---- people ----

    /**
     * Make a new address for one person and an invite to it, good for [lifeMs]. Needs the network. Throws
     * [NotSavedException] if it could not be kept; trying again at once is then no use.
     * [ask] and [through]: for somebody of a group, see [Contact.ask]. Their version does the post-quantum exchange, or they could not have asked.
     */
    suspend fun invite(name: String, lifeMs: Long = INVITE_LIFE_MS, ask: String = "", through: String = ""): String = withContext(serial) {
        val made = freshAddress()
        add(
            Contact(
                id = newId(), name = name, role = Role.HOST, address = made.address, onionKey = made.key,
                key = ByteArray(Invite.SECRET_BYTES).also(random::nextBytes),
                inviteExpiresAt = wallMs() + lifeMs, quality = startQuality(), hybrid = ask.isNotEmpty(), ask = ask, through = through,
            ),
        )
    }

    private suspend fun freshAddress(): OnionNet.Published {
        val scope = running ?: throw IOException("The walkie-talkie is off")
        // Published once to be given an address and key; the contact's own job then
        // publishes it again, pointing at itself.
        val made = net.publish(null, 1)
        net.unpublish(made.address)
        if (running !== scope) throw IOException("The walkie-talkie is off")
        return made
    }

    /** OF_GROUP: it leads into a group, and its host is not to become a contact by it; see [GroupDesk.join]. */
    enum class JoinProblem { EXPIRED, OWN, ALREADY_USED, OF_GROUP }
    class JoinResult(val contactId: String?, val problem: JoinProblem?)

    /** Throws [NotSavedException] if it could not be kept. [ask] and [through] as with [invite]. */
    suspend fun join(invite: Invite, name: String, ask: String = "", through: String = ""): JoinResult = withContext(serial) {
        load()
        // All of a group have one address, and somebody who was removed may be let in again while the
        // old link still waits to hear of it. Only the same secret is then the same way in.
        val same = entries.values.map { it.contact }.firstOrNull {
            it.address == invite.address && (house == null || it.role == Role.HOST || it.key.contentEquals(invite.secret) || it.oldKey.contentEquals(invite.secret))
        }
        when {
            house == null && invite.forGroup -> JoinResult(null, JoinProblem.OF_GROUP)
            same?.role == Role.HOST -> JoinResult(null, JoinProblem.OWN)
            same != null -> JoinResult(null, JoinProblem.ALREADY_USED)
            invite.expiresAtMs < wallMs() -> JoinResult(null, JoinProblem.EXPIRED)
            else -> JoinResult(
                add(
                    Contact(
                        id = newId(), name = name, role = Role.CALLER, address = invite.address, onionKey = null,
                        key = invite.secret, inviteExpiresAt = invite.expiresAtMs, hybrid = invite.hybrid, quality = startQuality(), ask = ask, through = through,
                    ),
                ),
                null,
            )
        }
    }

    suspend fun rename(id: String, name: String) = change(id) { it.copy(name = name) }
    suspend fun setMuted(id: String, muted: Boolean) = change(id) { it.copy(muted = muted) }
    suspend fun setCodeChecked(id: String) = change(id) { it.copy(codeChecked = true) }
    suspend fun clearMissed(id: String) = change(id) { it.copy(missedRings = 0) }
    suspend fun noteMissed(id: String) = change(id) { it.copy(missedRings = it.missedRings + 1) }

    /**
     * End a channel for both sides. It is gone from this phone's screen at once. If the
     * other phone cannot be told now, what is needed to tell it is kept, out of sight, for
     * as long as [tellForMs]. Seen through also when the screen that asked for it is gone.
     */
    suspend fun burn(id: String) = withContext(NonCancellable + serial) {
        val entry = entries[id]?.takeIf { house == null } ?: return@withContext
        voice.dropped(id)
        cutFilm(entry)
        if (!entry.contact.met) {
            // Possibly mid-meeting on the other side; an invite that is gone simply refuses.
            remove(entry)
            return@withContext
        }
        notes.forgetAll(id)
        entry.outbox.forget()
        pictures.set(id, null)
        change(id) { it.copy(burnedAt = wallMs(), name = "") }
        entry.link?.send(Frame(FrameType.BURN))
        entry.hurry.trySend(Unit)
        Unit
    }

    /** Nobody is going to call by this invite any more. Unlike [burn] it leaves whoever has met alone. */
    internal suspend fun giveUp(id: String) = withContext(serial) { entries[id]?.takeIf { !it.contact.met }?.let(::remove); Unit }

    /**
     * How this phone sends to that person. What they send is up to them; each note says what
     * it is in, so neither phone needs to know the other's setting.
     */
    suspend fun setQuality(id: String, quality: Quality) = change(id) { it.copy(quality = quality) }

    /**
     * One note, from both phones; from the other one when it is next there. In a group from everybody's
     * if it is one's own or one is the host, and otherwise only from this one, once all of it is here.
     */
    suspend fun burnNote(noteId: String) = withContext(serial) { if (house == null) burnNow(noteId, 0) else burnInGroup(noteId) }

    /**
     * Burn the notes whose time is up. [tidy] does it while this is on; from outside it is for
     * when it is off. What was heard here goes from both phones. Of what was said here nobody
     * knows whether it has been heard there, so that phone is asked to wait until it has.
     */
    suspend fun burnDue() = withContext(serial) { burnOld() }

    private fun burnOld() {
        val after = burnAfterMs()
        // A group's would go from everybody's phone, only because this one has had it for long.
        if (house != null) { if (dropping?.isActive != true) dropOld(notes.due(after)) }
        else for (note in notes.due(after)) if (!inUse(note.id)) burnNow(note.id, if (note.mine) after else 0)
    }

    /** The rest of what is [due] in a group is still to go. */
    private var dropping: Job? = null
    /** Each is written down for good, and thousands of them would keep this thread from everything else, down to the pings. So it is some at a time. */
    private fun dropOld(due: List<Note>) {
        val some = if (running == null) due.size else DROPPED_AT_ONCE
        for (note in due.take(some)) if (!inUse(note.id)) dropHere(note, quiet = true)
        notes.catchUp()
        if (due.size > some) dropping = after(BETWEEN_DROPS_MS) { if (burnAfterMs() > 0) dropOld(due.drop(some)) }
    }

    private fun burnNow(noteId: String, fadeMs: Long) {
        val note = notes.of(noteId) ?: return
        if (notes.burn(noteId, fadeMs)) entries[note.contactId]?.let { entry ->
            entry.outbox.done(noteId)
            // Before both know who is who it would not be heeded; it is said once they do.
            if (house == null || entry.begun) entry.link?.let { tellBurned(it, noteId, fadeMs) }
        }
    }

    /** What this phone has kept for them: at the start of a line, or once it could be opened. */
    private fun tellAll(entry: Entry, link: Link) {
        if (house != null) {
            toTell(entry).forEach { tellBurned(link, wireOf(entry, it), 0) }
            return fill(entry)
        }
        val id = entry.contact.id
        // An earlier version does not answer about those that only fade, so they pile up, and there
        // is room for only so many: what is to go now goes first.
        notes.burned(id).sortedBy { it.fadeMs }.forEach { tellBurned(link, it.id, it.fadeMs) }
        // Videos and photos last: they take longest, and an earlier version does not answer about them.
        notes.undelivered(id).sortedBy { it.kind }.forEach { offerWhenPossible(entry, it.id) }
    }

    private fun tellBurned(link: Link, noteId: String, fadeMs: Long) {
        link.send(
            if (fadeMs == 0L) Frame(FrameType.NOTE_BURN, bytes(noteId))
            else Frame(FrameType.NOTE_FADE, ByteBuffer.allocate(16).put(bytes(noteId)).putLong(fadeMs).array()),
        )
    }

    // ---- pictures ----
    //
    // Each phone says on every new line which picture it has, and the other asks for it if
    // that is news. One cut off by the line starts again on the next. That of a group its host
    // says in the same way, to each of the others: see [GroupHall].

    /** This phone's own, for everybody it is paired with to see. Null takes it away from them. */
    suspend fun setPicture(picture: Picture?) = withContext(serial) {
        load()
        pictures.set(PictureBook.ME, picture)
        sayPictures()
    }

    private fun sayPictures() = entries.values.forEach { entry -> if (entry.contact.met && entry.contact.burnedAt == 0L) entry.link?.let(::sayPicture) }

    private fun sayPicture(link: Link) {
        // Not that there is none, before that is known: they would throw away the one they have.
        if (house != null || !pictures.opened && pictures.mine == null) return
        link.send(Picture.said(pictures.mine))
    }

    private fun aboutPicture(entry: Entry, link: Link, frame: Frame) {
        val id = entry.contact.id
        if (frame.type == FrameType.PICTURE_IS && frame.body.isEmpty()) {
            entry.picture = null
            if (pictures.of(id) != null) pictures.set(id, null)
            return
        }
        val mark = Picture.markIn(frame) ?: return
        when (frame.type) {
            FrameType.PICTURE_IS -> {
                entry.picture = null
                if (pictures.of(id)?.mark == mark) return
                entry.picture = PictureComing(mark)
                link.send(Picture.want(frame))
            }
            // One at a time, so that speech or a ping can slip in between.
            FrameType.PICTURE_WANT -> pictures.mine?.takeIf { it.mark == mark }?.parts()?.forEach(link::send)
            FrameType.PICTURE_PART -> {
                val coming = entry.picture ?: return
                coming.more(frame)?.let { pictures.set(id, it) }
                if (coming.over) entry.picture = null
            }
            else -> Unit
        }
    }

    // ---- ringing ----

    /** False when there is nobody on the line. How long it rings is up to the other phone. */
    fun ring(id: String, on: Boolean): Boolean = tell(id, FrameType.RING, on)

    /** [seen]: somebody has come to it, and not only that it has arrived. */
    fun answerRing(id: String, seen: Boolean) { tell(id, FrameType.RING_ANSWER, seen) }

    private fun tell(id: String, what: FrameType, yes: Boolean): Boolean {
        if (house != null) return false
        val entry = entry(id)?.takeIf { it.status == LinkStatus.CONNECTED && it.contact.burnedAt == 0L } ?: return false
        return entry.link?.send(Frame(what, byteArrayOf(if (yes) 1 else 0))) == true
    }

    // ---- talking ----

    /** Null when there is nobody on the line. For a group nobody need be, only this phone's owner in it. */
    fun talk(id: String): Talk? {
        if (house != null) return talkToGroup(house, id)
        val entry = entry(id)?.takeIf { it.status == LinkStatus.CONNECTED && it.contact.burnedAt == 0L } ?: return null
        val link = entry.link ?: return null
        val quality = entry.contact.quality
        val note = notes.begin(id, quality)
        // The channel was burned at this very moment, and all its notes had gone but this one.
        if (entry(id) !== entry || entry.contact.burnedAt != 0L) { notes.forget(note, id); return null }
        val at = ByteBuffer.allocate(8).putLong(notes.of(note)?.at ?: wallMs()).array()
        if (!link.send(Frame(FrameType.VOICE_START, bytes(note) + quality.code + at))) {
            notes.finish(note)
            return null
        }
        entry.speaking = true
        return Talk(id, link, note, quality)
    }

    /** [id] is a group's. No time is said on the line: how far this clock is off would show who somebody is who does not want that known. */
    private fun talkToGroup(house: House, id: String): Talk? {
        val seat = house.seat(id) ?: return null
        val hosting = seat.hosting
        val entry = entry(id)
        if (!hosting && entry == null) return null
        val quality = seat.quality
        val note = notes.begin(id, quality)
        // It was over at this very moment, and all its notes had gone but this one.
        if (house.seat(id) == null) { notes.forget(note, id); return null }
        if (hosting) { inHouse { notes.of(note)?.let(it::started) }; return Talk(id, null, note, quality, hosted = true) }
        val link = entry?.link?.takeIf { entry.begun && it.send(Frame(FrameType.VOICE_START, bytes(note) + quality.code)) }
        if (link != null) {
            entry.speaking = true
            entry.saysLive = true
            // On its way already, and not to be offered besides.
            running?.launch { if (entry.link === link) entry.outbox.voices.let { it.asked += note; it.offered += note } }
        }
        return Talk(id, link, note, quality)
    }

    /** One press of the button. Used from one thread, the microphone's. */
    inner class Talk internal constructor(
        private val contactId: String, private val link: Link?, private val note: String, val quality: Quality,
        /** To a group of this phone's own, which it need not be sent to. */
        private val hosted: Boolean = false,
    ) {
        private val together = ArrayList<Frame>()
        private var live = link != null

        /**
         * Kept whatever happens to the line. Once a single packet could not be sent, the
         * rest waits for the end: the other phone counts, and a gap would spoil the count.
         */
        fun packet(opus: ByteArray) {
            notes.append(note, opus)
            if (hosted) inHouse { it.packet(note) }
            if (!live) return
            together += Frame(FrameType.VOICE, opus)
            if (together.size >= quality.perWrite) flush()
        }

        fun end() {
            val total = notes.finish(note)
            if (hosted) { if (total > 0) inHouse { whole(note) } else inHouse { it.stopped(note) }; return }
            together += Frame(FrameType.VOICE_END, ByteBuffer.allocate(4).putInt(total).array())
            if (live) flush()
            entry(contactId)?.let { it.speaking = false; it.saysLive = false }
            // Also if another line has taken this one's place: what was sent last may not arrive.
            if (total > 0) entry(contactId)?.let {
                if (live && it.link === link) return
                if (house == null) offerWhenPossible(it, note) else running?.launch { offerAgain(it, note) }
            }
        }

        private fun flush() {
            // In a group it may have ended for either side meanwhile, and then nobody there is to hear any more of it.
            live = (house == null || entry(contactId)?.let { it.begun && it.link === link } == true) && link!!.send(together.toList())
            if (!live) entry(contactId)?.saysLive = false
            together.clear()
        }
    }

    // ---- videos, photos, typed messages and files ----

    /** Whether somebody is on the line, as they must be to begin recording for them. For a group nobody need be. */
    fun connected(id: String) = if (house != null) house.seat(id) != null else entry(id)?.let { it.status == LinkStatus.CONNECTED && it.contact.burnedAt == 0L } == true

    /**
     * There already, all of it, and on its way from here on as any note that has not arrived is:
     * now, or when there is a line. False if it could not be kept, most likely because the phone
     * is full: then it is lost.
     */
    suspend fun sendFile(id: String, kind: Kind, file: ByteArray, lengthMs: Long, at: Long, name: String = ""): Boolean = withContext(serial) {
        load()
        if (house != null) {
            val hosting = (house.seat(id) ?: return@withContext true).hosting
            if (kind == Kind.FILE && file.size > fileMost) return@withContext false
            val note = notes.file(id, kind, file, lengthMs, at, name) ?: return@withContext false
            if (hosting) inHouse { whole(note) } else entries[id]?.let(::fill)
            return@withContext true
        }
        // Nobody is left to miss it.
        val entry = entries[id]?.takeIf { it.contact.burnedAt == 0L } ?: return@withContext true
        val note = notes.file(id, kind, file, lengthMs, at, name) ?: return@withContext false
        offerWhenPossible(entry, note)
        true
    }

    // ---- videos sent as they are recorded ----
    //
    // The pieces go out as they are made, so many ahead of what the other phone says it has. Only
    // the answer to the offer at the end counts: whatever went wrong before, or could not be sent,
    // is then put right as for any other note.

    /** Whether they would see a video as it is recorded. As last heard, if there is no line now. */
    fun takesLive(id: String): Boolean = entry(id)?.takesLive == true
    /** In a group: whether whoever is at the other end of that link is to be passed what is said as it is said. */
    internal fun hearsLive(linkId: String): Boolean = entry(linkId)?.hearsLive == true
    /** Whether the host of that group does so. */
    internal fun passesOn(groupId: String): Boolean = entry(groupId)?.passesOn == true

    /** Whether what is being recorded for them is on its way at this moment. */
    fun goesLive(id: String): Boolean = entry(id)?.filmsLive == true

    /** Begun [at]. Null when that person is gone. Nobody need be on the line. */
    fun film(id: String, at: Long): Film? {
        if (house != null && (house.seat(id) ?: return null).hosting) {
            val note = notes.begin(id, Quality.STANDARD, Kind.VIDEO, at)
            if (house.seat(id) == null) { notes.forget(note, id); return null }
            inHouse { notes.of(note)?.let(it::started) }
            return Film(id, note, hosted = true)
        }
        val who = entry(id)?.takeIf { it.contact.burnedAt == 0L } ?: return null
        val note = notes.begin(id, Quality.STANDARD, Kind.VIDEO, at)
        // Burned at this very moment, and all notes with it but this one.
        if (entry(id) !== who || who.contact.burnedAt != 0L || house != null && house.seat(id) == null) { notes.forget(note, id); return null }
        who.filming = note
        return Film(id, note)
    }

    /** One video being recorded. [add] and [end] are called from one thread, the recorder's. */
    inner class Film internal constructor(private val contactId: String, internal val note: String, private val hosted: Boolean = false) {
        /** Under its own lock. */
        internal val pieces = ArrayList<ByteArray>()
        @Volatile internal var over = false

        // The rest is used on [serial] only.
        /** The one line it went out over as it was recorded. */
        internal var link: Link? = null
        internal var sent = 0
        internal var had = 0
        internal var lastAsk = 0
        /** What each answer still to come should say, in order; [OFFER] for that to the offer. */
        internal val asks = ArrayDeque<Int>()
        /** The rest waits for the offer. */
        internal var stopped = false
        internal var offered = false
        /** It is a note like any other from here on. */
        internal var handed = false
        /** How often it had to wait for the line. */
        internal var waits = 0
        internal var begunAt = 0L

        /** Kept whatever happens to the line. */
        fun add(piece: ByteArray) {
            notes.append(note, piece)
            if (hosted) return inHouse { it.packet(note) }
            synchronized(pieces) { pieces += piece }
            poke()
        }

        /** False if it could not be saved here. It is sent all the same. */
        fun end(lengthMs: Long): Boolean {
            val saved = notes.finishFilm(note, lengthMs)
            if (hosted) { inHouse { if (notes.of(note) == null) it.stopped(note) else whole(note) }; return saved }
            over = true
            // The next may have begun while this one was being finished.
            entry(contactId)?.let { if (it.filming == note) it.filming = null }
            poke()
            return saved
        }

        private fun poke() { running?.launch { entry(contactId)?.let { pump(it, this@Film) } } }
    }

    /** Sends what can go now. At each piece, each answer and the end; on [serial]. */
    private fun pump(entry: Entry, film: Film) {
        if (film.handed) return
        // Before anything else is looked at: once it is true, the note and the pieces are complete.
        val over = film.over
        val about = notes.of(film.note)?.takeIf { !it.burned } ?: return
        val box = entry.outbox.notes
        if (box.live !== film) {
            if (over) { film.handed = true; return offerWhenPossible(entry, film.note) }
            val link = entry.link ?: return
            // Finished, and not said so yet: a new line may have offered it already.
            if (about.total >= 0) return
            // Once only: after a break the rest goes at the end, as it does for speech.
            if (film.link != null || !entry.takesLive || house != null && !entry.begun || entry.contact.burnedAt != 0L || !box.freeFor(film.note)) return
            // One whose offer they never answered must not keep all others back. An answer still to come about a part of it could be mistaken.
            box.live?.let { if (it.asks.singleOrNull() != OFFER) return }
            val ago = (wallMs() - about.at).coerceAtLeast(0)
            if (!link.send(Frame(FrameType.VIDEO_LIVE, ByteBuffer.allocate(17).put(bytes(about.id)).putLong(ago).put(LIVE_FORMAT).array()))) return
            film.link = link
            film.begunAt = elapsedMs()
            entry.goingLive = film.note
            box.live = film
            box.asked += film.note
            box.begun(film.note)
        }
        val link = film.link ?: return
        val all = synchronized(film.pieces) { film.pieces.toList() }
        while (!film.stopped && film.sent < all.size) {
            // An answer is on its way then, as every few pieces ask for one, and it comes back here.
            if (film.sent - film.had >= (if (entry.speaking) PARTS_AT_ONCE else LIVE_AHEAD)) { film.waits++; return }
            val next = fitting(all, film.sent)
            val ask = next == all.size || next - film.lastAsk >= PARTS_AT_ONCE
            if (next == film.sent || !link.send(part(film.note, all, film.sent, next, ask))) { film.stopped = true; entry.goingLive = null; break }
            film.sent = next
            if (ask) { film.asks += next; film.lastAsk = next }
        }
        if (over && !film.offered) {
            if (offer(entry, link, about)) {
                film.offered = true
                film.asks += OFFER
                box.offered += film.note
                log("Live video offered: ${all.size} pieces, ${film.sent} sent, ${film.had} there, waited ${film.waits} times")
            } else running?.launch { delay(1_000); pump(entry, film) }
        }
    }

    // ---- whole notes ----
    //
    // Speech is sent as it is spoken, and kept on both phones. At the end the speaker says
    // how much there was and the listener answers how much it has; whatever is missing is
    // then sent, a few packets at a time. Each lot is counted there, and of what is large several
    // are on their way at once; see Pace.
    // When the line drops, the same question is asked at the start of the next one. Notes
    // that are waiting go one after the other; see Outbox.

    /**
     * Once it is this one's turn, and the line is not too far behind to take even this. When
     * that line goes, or none is up, converse() asks on the next.
     */
    private fun offerWhenPossible(entry: Entry, noteId: String) { if (house == null) offerInTurn(entry, noteId) else fill(entry) }

    private fun offerInTurn(entry: Entry, noteId: String) {
        running?.launch {
            val link = entry.link ?: return@launch
            val box = entry.outbox.of(notes.of(noteId)?.kind ?: return@launch)
            if (!box.asked.add(noteId)) return@launch
            while (entry.link === link) {
                val note = notes.of(noteId)?.takeIf { owes(entry, it) }
                if (note == null) {
                    // It has gone while it waited, and makes room for another.
                    if (house != null) { box.asked -= noteId; fill(entry) }
                    return@launch
                }
                val rest = box.restUntil - elapsedMs()
                // It may be cut short; see [Outbox.taken].
                if (rest > 0) { delay(minOf(rest, askAgainMs)); continue }
                // What is typed has to come in the order it was typed in, and in a group what is said as well.
                val before = (note.text || house != null && note.kind == Kind.VOICE) && noteId !in box.offered &&
                    owing(entry).firstOrNull { it.kind == note.kind && it.id in box.asked && it.id !in box.offered }.let { it != null && it.id != noteId }
                if (before || !box.freeFor(noteId)) {
                    if (before) delay(20)
                    withTimeoutOrNull(stalledMs / 10) { box.note.first { it == null } }
                    continue
                }
                if (offer(entry, link, note)) {
                    box.offered += noteId
                    entry.outbox.pace.offered(wireOf(entry, note))
                    box.begun(noteId)
                    // Another may get in line, in case this one is never answered.
                    if (house != null) fill(entry)
                    if (firstWith(entry, note)) {
                        // The others are offered it first: an offer behind which nothing waits says how long a line takes.
                        yield()
                        val still = entry.link === link && box.note.value == noteId && noteId in box.offered && entry.outbox.pace.offering(wireOf(entry, note))
                        notes.of(noteId)?.takeIf { still && owes(entry, it) && firstWith(entry, it) }?.let { lot(entry, link, it, shared(it), 0, FILE_PARTS_AT_ONCE) }
                    }
                    return@launch
                }
                delay(1_000)
            }
        }
    }

    /** Whether it is being spoken or recorded on the other phone right now. */
    fun isReceiving(noteId: String) = synchronized(entries) { entries.values.any { it.receiving == noteId || it.watching == noteId } }

    /** It has lost its turn. Not if it is waiting for one already. */
    private fun offerAgain(entry: Entry, noteId: String) {
        val box = entry.outbox.of(notes.of(noteId)?.kind ?: return)
        if (!box.offered.remove(noteId) && noteId in box.asked) return
        box.asked -= noteId
        offerWhenPossible(entry, noteId)
    }

    private fun offer(entry: Entry, link: Link, note: Note): Boolean = if (entry.isMember) offerToMember(entry, link, note) else link.send(
        when (note.kind) {
            Kind.VIDEO -> Frame(
                FrameType.VIDEO_OFFER,
                ByteBuffer.allocate(24).put(bytes(note.id)).putInt(note.total)
                    .putLong((wallMs() - note.at).coerceAtLeast(0)).putInt(note.videoMs.toInt()).array(),
            )
            Kind.PHOTO -> Frame(
                FrameType.PHOTO_OFFER,
                ByteBuffer.allocate(20).put(bytes(note.id)).putInt(note.total).putLong((wallMs() - note.at).coerceAtLeast(0)).array(),
            )
            Kind.TEXT -> Frame(
                FrameType.TEXT_OFFER,
                ByteBuffer.allocate(20).put(bytes(note.id)).putInt(note.total).putLong((wallMs() - note.at).coerceAtLeast(0)).array(),
            )
            Kind.FILE -> note.name.toByteArray().let { name ->
                Frame(
                    FrameType.FILE_OFFER,
                    ByteBuffer.allocate(28 + name.size).put(bytes(note.id)).putInt(note.total)
                        .putLong((wallMs() - note.at).coerceAtLeast(0)).putLong(note.size).put(name).array(),
                )
            }
            Kind.VOICE -> Frame(
                FrameType.NOTE_OFFER,
                ByteBuffer.allocate(21).put(bytes(note.id)).putInt(note.total).put(note.quality.code)
                    .putLong((wallMs() - note.at).coerceAtLeast(0)).array(),
            )
        },
    )

    /**
     * Nothing is said when [said] is null: it is here, but could not be saved, and is not to be counted as arrived.
     * Lines of a group are meant to stay up for days, so there they are told to ask again.
     */
    private fun have(link: Link, noteId: String, said: Int?) {
        val count = said ?: if (house == null) null else NOT_NOW
        if (count != null) link.send(Frame(FrameType.NOTE_HAVE, ByteBuffer.allocate(12).put(bytes(noteId)).putInt(count).array()))
    }

    private fun part(noteId: String, sound: List<ByteArray>, from: Int, until: Int, ask: Boolean): Frame {
        val body = ByteBuffer.allocate(13 + (from until until).sumOf { 2 + sound[it].size }).put(bytes(noteId)).putInt(from).put(if (ask) 1 else 0)
        for (i in from until until) body.putShort(sound[i].size.toShort()).put(sound[i])
        return Frame(FrameType.NOTE_PART, body.array())
    }

    /**
     * Somebody is heard as they speak, over the same connection. In a group that slows down only what is large: whoever has speech and
     * texts as notes would fall further and further behind the others.
     */
    private fun urgent(note: Note) = yieldTo() || note.pieces && note.kind != Kind.TEXT && air.live.isNotEmpty()

    /** As many lots of it as may go now, from [start] on. Every answer to one of them comes back here. */
    private fun sendFrom(entry: Entry, link: Link, note: Note, start: Int) {
        val out = entry.outbox
        val box = out.of(note.kind)
        val wire = wireOf(entry, note)
        val urgent = urgent(note)
        // Whatever is more urgent waits behind one lot at most, once those that went out before it are there. What is said
        // to somebody else, or filmed for them, goes out over the same connection.
        val one = !note.pieces || urgent || entries.values.any { it.speaking || it.filmsLive } || entry.receiving != null || out.hurried(box)
        if (one && out.pace.has(wire)) return
        if (house != null && urgent && entries.values.sumOf { it.outbox.pace.lots(stalledMs) } >= LOTS_AT_ONCE) return giveWay(entry, link, box, note.id, start)
        val sound = if (house != null) shared(note) else box.sound?.takeIf { it.first == note.id }?.second ?: notes.audio(note.id).also { box.sound = note.id to it }
        // It cannot be read, so the next one may go.
        if (start >= sound.size && !out.pace.has(wire)) return box.done(note.id)
        val most = when {
            // Whoever waits for a group's hears it when all of it is there: ten seconds then go in one lot.
            !note.pieces && house == null || urgent -> PARTS_AT_ONCE
            // It has minutes. Somebody speaking, or something else on its way, has not.
            note.file && (entry.speaking || entry.receiving != null || out.hurried(box)) -> PARTS_AT_ONCE
            else -> FILE_PARTS_AT_ONCE
        }
        var next = start
        while (next < sound.size) {
            val more = out.pace.has(wire)
            // Each has one lot on its way whatever the others do, so it is never left without an answer that lets it go on.
            if (more && (one || !out.pace.room)) return
            if (house != null) {
                if (!entry.allowance.maySend(note.id, next)) return if (more) Unit else putAside(entry, link, box, note.id)
                box.taken()
            }
            // Too far behind. The one that asks for an answer has to get out, or it would end here.
            val until = lot(entry, link, note, sound, next, most) ?: return offerAgain(entry, note.id)
            if (until == next) return
            next = until
        }
    }

    /** One lot of it, of [most] frames from [start] on. Up to where that went, or null if the line is too far behind for all of it. */
    private fun lot(entry: Entry, link: Link, note: Note, sound: List<ByteArray>, start: Int, most: Int): Int? {
        val wire = wireOf(entry, note)
        var next = start
        var size = 0
        // One at a time, so that speech or a ping can slip in between.
        for (n in 1..most) {
            val first = next
            next = fitting(sound, first)
            if (next == first) return start
            val last = n == most || next == sound.size
            val frame = part(wire, sound, first, next, ask = last)
            if (!link.send(frame)) return null
            size += frame.body.size
            if (house != null) entry.allowance.sent(note.id, next)
            if (last) break
        }
        entry.outbox.pace.sent(wire, next, size)
        return next
    }

    /**
     * In a group: whether the first lot goes right behind the offer, without the time there and back that the answer takes. Only of a
     * photo just made and never sent to them, so they can have nothing of it, and only while nothing more urgent is on its way. If
     * they do not want it, that lot was for nothing.
     */
    private fun firstWith(entry: Entry, note: Note): Boolean {
        val out = entry.outbox
        return house != null && note.kind == Kind.PHOTO && wallMs() - maxOf(note.at, note.postedAt) in 0..JUST_MADE_MS && entry.allowance.none(note.id) &&
            // Whoever made it is only told of its place.
            !(entry.isMember && note.author == entry.contact.number) &&
            out.pace.room && !urgent(note) && entry.receiving == null && !out.hurried(out.of(note.kind)) && entries.values.none { it.speaking || it.filmsLive }
    }

    /**
     * How fast something large went, and how long this line and the phone's others take there and back at that time: if all are slow it is
     * the connection of this phone, and if not it is the way of this one line. Not whose line, nor what it was called or said.
     */
    private fun went(entry: Entry, what: String, bytes: Int, tookMs: Long) {
        val took = tookMs.coerceAtLeast(1)
        // Neither how many there are nor in which order: that would tell who is there.
        val others = (roundTrips(entry) + elsewhere()).sorted()
        log("$what: ${bytes / 1000} kB there in $took ms, ${bytes / took} kB/s. There and back ${entry.delayMs?.times(2) ?: "?"} ms, other lines ${if (others.isEmpty()) "?" else others[others.size / 2]}")
    }

    private fun roundTrips(but: Entry?): List<Long> = synchronized(entries) { entries.values.mapNotNull { e -> e.delayMs?.takeIf { e !== but && e.link != null }?.times(2) } }
    /** How long each line takes there and back, as last measured. From any thread. */
    fun roundTrips(): List<Long> = roundTrips(null)

    /**
     * Something more urgent goes out over the same connection, and smaller lots are not enough where nine lines each have one. So there
     * are only so many on their way on all of them together, and the others look now and then whether it is their turn.
     */
    private fun giveWay(entry: Entry, link: Link, box: Outbox, id: String, start: Int) {
        // However often they ask for it, it waits once.
        if (box.waiting == id) return
        box.waiting = id
        after(GIVE_WAY_MS) {
            if (entry.link !== link || box.waiting != id) return@after
            box.waiting = null
            val note = notes.of(id)?.takeIf { owes(entry, it) } ?: return@after box.done(id)
            box.begun(id)
            sendFrom(entry, link, note, start)
        }
    }

    private suspend fun aboutNotes(entry: Entry, link: Link, frame: Frame) {
        val contactId = entry.contact.id
        val body = ByteBuffer.wrap(frame.body)
        if (body.remaining() < 8) return
        val wire = ByteArray(8).also { body.get(it) }.joinToString("") { "%02x".format(it) }
        val id = when {
            house == null -> wire
            // About one there is, perhaps of this phone's own.
            frame.type == FrameType.NOTE_HAVE || frame.type == FrameType.NOTE_BURN -> named(entry, wire)
            // Theirs, whatever they call it: so nobody can aim at one from somewhere else.
            else -> hereId(contactId, wire)
        }
        when (frame.type) {
            FrameType.NOTE_OFFER -> {
                if (body.remaining() < 13) return
                val total = body.int
                val quality = Quality.of(body.get()) ?: Quality.STANDARD
                val ago = body.long.coerceIn(0, MOST_AGO_MS)
                if (entry.receiving == id) {
                    // Its own end could not be fitted onto the line.
                    entry.receiving = null
                    voice.ended(contactId)
                }
                // No room: say nothing, not even that it is not wanted, and it stays with them.
                if (notes.of(id) == null && !takeIn(entry, id, wire, quality, wallMs() - ago)) return have(link, wire, null)
                // Also when it was known already: this may be the first we hear of its length.
                haveNow(entry, link, id, wire, here(id, contactId, total))
            }
            FrameType.VIDEO_OFFER, FrameType.PHOTO_OFFER -> {
                val video = frame.type == FrameType.VIDEO_OFFER
                if (body.remaining() < (if (video) 16 else 12)) return
                val total = body.int
                val ago = body.long.coerceIn(0, MOST_AGO_MS)
                val lengthMs = if (video) body.int.toLong().coerceIn(0, 60_000) else 0
                if (notes.of(id) == null && !takeIn(entry, id, wire, Quality.STANDARD, wallMs() - ago, if (video) Kind.VIDEO else Kind.PHOTO, lengthMs)) return have(link, wire, null)
                val count = here(id, contactId, total, lengthMs)
                haveNow(entry, link, id, wire, count)
                if (entry.watching == id) {
                    entry.watching = null
                    if (entry.showing) film.ended(contactId, id, whole = notes.of(id)?.whole == true)
                    if (count == NoteBook.GONE) house?.stopped(id)
                }
            }
            FrameType.VIDEO_LIVE -> {
                if (body.remaining() < 9 || notes.of(id) != null) return
                val ago = body.long.coerceIn(0, MOST_AGO_MS)
                val format = body.get()
                cutFilm(entry)
                // No room: say nothing. It is offered at its end like any other.
                if (!takeIn(entry, id, wire, Quality.STANDARD, wallMs() - ago, Kind.VIDEO)) return
                entry.watching = id
                entry.showing = format == LIVE_FORMAT
                if (entry.showing) { film.started(contactId, id); if (house != null) notes.of(id)?.let(house::started) }
            }
            FrameType.TEXT_OFFER, FrameType.FILE_OFFER -> {
                val file = frame.type == FrameType.FILE_OFFER
                if (body.remaining() < (if (file) 20 else 12)) return
                val total = body.int
                val ago = body.long.coerceIn(0, MOST_AGO_MS)
                val size = if (file) body.long.coerceIn(0, NoteBook.FILE_MOST.toLong()) else 0
                val name = if (file) fileName(String(ByteArray(body.remaining()).also { body.get(it) })) else ""
                // Not now and not later either.
                if (file && tooLarge(total)) return have(link, wire, NoteBook.GONE)
                if (notes.of(id) == null && !takeIn(entry, id, wire, Quality.STANDARD, if (file) wallMs() - ago else notes.afterTheLast(contactId, wallMs() - ago), if (file) Kind.FILE else Kind.TEXT, 0, name, size)) return have(link, wire, null)
                haveNow(entry, link, id, wire, here(id, contactId, total))
            }
            FrameType.NOTE_PART -> {
                if (body.remaining() < 5) return
                val start = body.int
                val answer = body.get().toInt() == 1
                val packets = ArrayList<ByteArray>()
                while (body.remaining() >= 2) {
                    val size = body.short.toInt()
                    if (size !in 1..body.remaining()) return
                    // Some would fit in here, but not be passed on in what others are sent.
                    if (house != null && size > NoteBook.PIECE) return
                    packets += ByteArray(size).also { body.get(it) }
                }
                val live = entry.watching == id
                val fresh = live && entry.showing && packets.isNotEmpty() && notes.of(id)?.count == start
                val before = if (house == null) null else notes.of(id)
                // One that had to be let go, as it could not be saved, is still wanted.
                val count = if (house != null && (before == null || packets.isNotEmpty() && notes.putAway(id, start) && !entry.allowance.mayReopen())) null
                else notes.more(id, contactId, start, packets, live)
                if (answer) have(link, wire, count)
                // Before the house hears that all of it is here.
                if (before?.plays == true && !entry.isMember && before.count == start && count != null && count > start) house?.ahead(id, start, packets.take(count - start))
                if (before != null) grown(entry, before, count, packets.sumOf { it.size })
                if (fresh && count == start + packets.size) film.pieces(contactId, id, packets)
            }
            FrameType.NOTE_HAVE -> {
                if (body.remaining() < 4) return
                val count = body.int
                val box = entry.outbox.notes
                box.live?.takeIf { it.note == id }?.let { live ->
                    // They come in the order they were asked for. Taken for answers about any note,
                    // each would start sending the rest anew, and "gone" from a phone that had no
                    // room when it began would count as arrived.
                    val expected = live.asks.removeFirstOrNull() ?: return
                    if (expected != OFFER) {
                        if (count == expected) {
                            live.had = count
                            notes.reached(id, count)
                            box.answered(id, count)
                        } else { live.stopped = true; if (entry.goingLive == id) entry.goingLive = null }
                        return pump(entry, live)
                    }
                    box.live = null
                    if (count > 0) went(entry, "Live video", synchronized(live.pieces) { live.pieces.take(count).sumOf { it.size } }, elapsedMs() - live.begunAt)
                }
                // Also if it has gone meanwhile: it is one answer less to come.
                val from = entry.outbox.pace.answered(wire, count)
                if (house != null) return haveInGroup(entry, link, wire, id, count, from)
                val note = notes.of(id)?.takeIf { it.contactId == contactId } ?: return
                when {
                    note.burned -> if (count < 0) notes.forget(id, contactId)
                    !note.mine || note.total < 0 -> Unit
                    count < 0 || count >= note.total -> {
                        if (note.pieces && !note.delivered) log("${note.kind} of ${note.total} pieces arrived ${wallMs() - note.at - note.videoMs} ms after its end")
                        notes.delivered(id)
                        entry.outbox.done(id)
                    }
                    else -> {
                        notes.reached(id, count)
                        val its = entry.outbox.of(note.kind)
                        when {
                            // Another answer is to come, and that one counts; or it waits for its turn to be offered again.
                            from == null || id in its.asked && id !in its.offered -> Unit
                            // One at a time, also when the one before it comes back to life.
                            its.answered(id, count) -> sendFrom(entry, link, note, from)
                            else -> offerAgain(entry, id)
                        }
                    }
                }
            }
            FrameType.NOTE_BURN -> {
                if (entry.isMember) burnAsked(entry, link, wire, id)
                // Only then, or to the others it would have broken off.
                if (entry.watching == id) cutFilm(entry)
                if (entry.isMember) return
                notes.forget(id, contactId)
                if (house != null) goneAhead(house, entry, id)
                sounds -= id
                entry.outbox.done(id)
                have(link, wire, NoteBook.GONE)
                if (house != null) fill(entry)
            }
            FrameType.NOTE_FADE -> {
                if (body.remaining() < 8) return
                // The answer means that they need not ask again, not that it has gone.
                if (notes.fade(id, contactId, body.long)) have(link, id, NoteBook.GONE)
            }
            else -> Unit
        }
    }

    /** They say of one that is known here that there are [total] pieces of it. Answers as [NoteBook.ended]. */
    private fun here(id: String, contactId: String, total: Int, lengthMs: Long = 0): Int? = when {
        notes.theirs(id, contactId) == null -> NoteBook.GONE
        // Whatever it is offered as this time.
        notes.of(id)?.file == true && tooLarge(total) -> NoteBook.GONE
        else -> notes.ended(id, total, lengthMs)
    }

    /** Of a file in a group. */
    private fun tooLarge(total: Int) = house != null && total > (fileMost + NoteBook.PIECE - 1) / NoteBook.PIECE

    // ---- groups ----
    //
    // Only with a [house]. On the host's phone each of the others has a line of their own, and a
    // note lies there once, with a list of who has yet to get it. What one of them sends is filed
    // under the id of their link until the house gives it its place among the group's.

    /** Whose whole notes the house has been told of since it opened: each once. */
    private val wholes = HashSet<String>()
    /** Of the notes being sent, for all lines together: the same one goes out to nine people, and to each one of every sort at a time. */
    private val sounds = LinkedHashMap<String, List<ByteArray>>(8, 0.75f, true)
    private fun shared(note: Note) = sounds[note.id] ?: notes.audio(note.id).also { if (it.size >= note.total) { sounds[note.id] = it; letSounds() } }

    /** Those that no line is sending go, and if there are too many the one that was needed longest ago. */
    private fun letSounds() {
        sounds.keys.retainAll(entries.values.flatMapTo(HashSet()) { e -> e.outbox.all.mapNotNull { it.note.value } })
        var bytes = sounds.values.sumOf { s -> s.sumOf { it.size.toLong() } }
        while (bytes > SOUNDS_MOST && sounds.size > 1) { val first = sounds.keys.first(); bytes -= sounds.remove(first)!!.sumOf { it.size.toLong() } }
    }

    /** Once the notes are open: before that nobody could say what is here already, or whom it has yet to reach. */
    private fun openHouse() {
        if (house == null || opened || !notes.opened) return
        // What came in before is no news.
        notes.notes.value.forEach { if (!it.mine && it.whole && entries[it.contactId]?.contact?.role == Role.CALLER) wholes += it.id }
        safely(null) { house.opened() }
        opened = true
        entries.values.toList().forEach { run(it) }
    }

    /** Whatever goes wrong, and somebody else's app may be the cause, ends [link] at most, and no other. */
    private inline fun safely(link: Link?, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            wentWrong(e)
            link?.close()
        }
    }

    /** Never what the exception says, for that could be about somebody. */
    private fun wentWrong(e: Throwable) = log("${if (house == null) "Contact" else "Group"}: ${e.javaClass.simpleName}")

    /** From any thread, and in the order in which it is asked for. What is said before the house has opened it finds there. */
    private fun inHouse(what: (House) -> Unit) { running?.launch { if (house != null && opened) safely(null) { what(house) } } }

    /** One of this phone's own is ready to be given its place. */
    private fun whole(noteId: String) { notes.of(noteId)?.takeIf { it.seq == 0L && it.whole && !it.burned && wholes.add(noteId) }?.let { house?.whole(it) } }

    /** On the host's phone only what the group's order says is owed to them, and on any other what the host does not have yet. */
    private fun owes(entry: Entry, note: Note): Boolean = !note.burned && when {
        house == null -> !note.delivered
        entry.contact.parting != Parting.NONE -> false
        entry.isMember -> note.contactId == entry.contact.group && entry.contact.number in note.owed
        else -> note.contactId == entry.contact.id && note.mine && note.total > 0 && !note.delivered
    }
    private fun owing(entry: Entry): List<Note> =
        if (entry.isMember) notes.owedTo(entry.contact.group, entry.contact.number).filter { !it.burned } else notes.undelivered(entry.contact.id)
    /** Burned, and they have yet to hear of it. */
    private fun toTell(entry: Entry): List<Note> =
        if (entry.isMember) notes.owedTo(entry.contact.group, entry.contact.number).filter { it.burned } else notes.burned(entry.contact.id).filter { it.mine }
    /** Whether that [burned] one is among those. One of somebody else's that is only gone from here is nobody's business. */
    private fun tells(entry: Entry, burned: Note) = if (entry.isMember) entry.contact.number in burned.owed else burned.mine

    /** What [note] is called on this line: by its author as they called it, and otherwise as on the host's phone. */
    private fun wireOf(entry: Entry, note: Note) = if (note.wire.isEmpty() || entry.isMember && note.author != entry.contact.number) note.id else note.wire
    /** The other way round, for one that is here already. */
    private fun named(entry: Entry, wire: String): String {
        val contact = entry.contact
        val direct = notes.of(wire)?.let { if (entry.isMember) it.contactId == contact.group && it.seq != 0L else it.contactId == contact.id && it.mine } == true
        return if (direct) wire else hereId(contact.id, wire)
    }

    /**
     * The next few that wait have themselves offered. Not all of them: somebody who has been away for
     * long may have hundreds waiting, and each looks around whenever another is done.
     */
    private fun fill(entry: Entry) {
        if (!entry.begun) return
        val owing = owing(entry)
        for (box in entry.outbox.all) {
            val room = IN_LINE - box.asked.count { it !in box.offered }
            owing.filter { entry.outbox.of(it.kind) === box && it.id !in box.asked && it.id !in box.aside }.take(room.coerceAtLeast(0)).forEach { offerInTurn(entry, it.id) }
        }
    }

    private fun offerToMember(entry: Entry, link: Link, note: Note): Boolean {
        val now = wallMs()
        val frame = GroupFrames.Offer(
            wireOf(entry, note), note.kind, note.total, now - note.at, now - note.postedAt, note.seq, note.author, note.from,
            note.quality, note.videoMs.toInt(), note.size, note.name,
        ).frame()
        // Trying again would not help, and the others need not wait for it.
        if (frame == null) log("Group: cannot be offered")
        return frame == null || link.send(frame)
    }

    /** Whether something new is taken in from them. The id is not known here. */
    private fun takeIn(entry: Entry, id: String, wire: String, quality: Quality, at: Long, kind: Kind = Kind.VOICE, lengthMs: Long = 0, name: String = "", size: Long = 0): Boolean {
        val contactId = entry.contact.id
        if (house == null) return notes.incoming(id, contactId, quality, at, heard = false, kind, lengthMs, name, size)
        // Whoever began one and was cut off may have nothing of it any more, and never offer it. Those must not add up. If they do have it, they offer it again.
        if (notes.unfinished(contactId) >= Allowance.MOST_UNFINISHED) notes.notes.value
            .firstOrNull { it.contactId == contactId && !it.mine && it.total < 0 && it.id != entry.receiving && it.id != entry.watching }
            ?.let { notes.forget(it.id, contactId) }
        if (!entry.allowance.mayBegin(notes.unfinished(contactId))) return false
        return notes.incoming(id, contactId, quality, at, heard = false, kind, lengthMs, name, size, wire).also { if (it) entry.allowance.begun() }
    }

    private fun haveNow(entry: Entry, link: Link, id: String, wire: String, count: Int?) {
        have(link, wire, count)
        if (house != null) arrived(entry, id, count)
    }

    /** They know now how much of it is here, [count]. If that is all of it, and for good, so does the house. */
    private fun arrived(entry: Entry, id: String, count: Int?) {
        val note = notes.of(id)?.takeIf { !it.mine && !it.burned && it.whole && it.contactId == entry.contact.id } ?: return
        if (count != null && wholes.add(id)) house?.whole(note)
    }

    /** Some more of [before] has come, or was said to. */
    private fun grown(entry: Entry, before: Note, count: Int?, bytes: Int) {
        if (count != null && count > before.count) {
            entry.allowance.came(bytes)
            // Of what is still being filmed nobody has said how much there will be.
            if (entry.isMember && before.plays && (before.total < 0 || count < before.total)) house?.packet(before.id)
        }
        arrived(entry, before.id, count)
    }

    /** What they say they have of one of these, or want of it. [from]: as [Pace.answered] has it. */
    private fun haveInGroup(entry: Entry, link: Link, wire: String, id: String, count: Int, from: Int?) {
        val contact = entry.contact
        val note = notes.of(id)?.takeIf { it.contactId == if (entry.isMember) contact.group else contact.id } ?: return
        val box = entry.outbox.of(note.kind)
        if (box.note.value == id && box.had < 0 && count >= 0) box.had = count
        when {
            note.burned -> when {
                !tells(entry, note) -> Unit
                count == NOT_NOW -> entry.outbox.retold.let { waiting ->
                    // However often they say so, it waits only once.
                    if (waiting.add(id)) after(askAgainMs) { waiting -= id; if (entry.link === link && notes.of(id)?.let { it.burned && tells(entry, it) } == true) tellBurned(link, wire, 0) }
                }
                count < 0 -> if (entry.isMember) notes.told(id, contact.number) else notes.forget(id, contact.id)
            }
            // Nobody gets what was not meant for them, whoever told them what it is called.
            !owes(entry, note) -> Unit
            count != NOT_NOW && (count < 0 || count >= note.total) -> {
                // What went over an earlier line does not count, and nor does the place that somebody's own was given.
                if (note.kind == Kind.PHOTO && count == note.total && box.note.value == id && box.had in 0 until count) sounds[id]?.let { all -> went(entry, "Photo", all.drop(box.had).sumOf { it.size }, elapsedMs() - box.since) }
                if (entry.isMember) notes.handed(id, contact.number) else notes.delivered(id)
                entry.allowance.done(id)
                box.done(id)
                box.taken()
                fill(entry)
            }
            // It waits to be offered again already. Each time they say so would otherwise have one more wait.
            id !in box.offered -> Unit
            count == NOT_NOW -> if (!entry.outbox.pace.offering(wire)) notNow(entry, box, id)
            else -> {
                if (!entry.isMember) notes.reached(id, count)
                if (from == null) return
                if (box.answered(id, count)) sendFrom(entry, link, note, from) else offerAgain(entry, id)
            }
        }
    }

    /** They have had this one too often for today. What they have not had goes on, so it alone is offered again in a while. */
    private fun putAside(entry: Entry, link: Link, box: Outbox, id: String) {
        box.done(id)
        box.offered -= id
        box.asked -= id
        if (box.aside.add(id)) after(box.pause()) { box.aside -= id; if (entry.link === link) fill(entry) }
        fill(entry)
    }

    /** It is offered again in a while, and until then nothing of its sort is. */
    private fun notNow(entry: Entry, box: Outbox, id: String) {
        box.done(id)
        box.offered -= id
        box.asked -= id
        box.rest()
        fill(entry)
    }

    /** They have said that they have room again, so nothing waits any longer than it does the first time. */
    internal fun askAgain(linkId: String) { entries[linkId]?.outbox?.all?.forEach { it.taken() } }

    /** From the host: one of somebody else's, or the place that one of this phone's own was given. */
    private fun offered(house: House, entry: Entry, link: Link, offer: GroupFrames.Offer) {
        val group = entry.contact.id
        val now = wallMs()
        val mine = notes.of(offer.id)?.takeIf { it.mine && it.contactId == group }
        if (mine != null) {
            val kept = mine.burned || notes.post(mine.id, group, offer.author, offer.authorName, offer.order, postedAt = now - offer.postedAgoMs)
            have(link, offer.id, if (kept) offer.packets else null)
            // The host has it, or could not have offered it.
            if (kept) { entry.outbox.done(mine.id); fill(entry) }
            return
        }
        // It has gone from here since.
        if (offer.author == house.seat(group)?.number) return have(link, offer.id, offer.packets)
        val id = hereId(group, offer.id)
        if (offer.kind == Kind.FILE && tooLarge(offer.packets)) return have(link, offer.id, NoteBook.GONE)
        // Then it was counted when it began.
        val ahead = entry.ahead.of(id)
        if (notes.of(id) == null) {
            val taken = (ahead != null || entry.allowance.mayBegin(notes.unfinished(group))) && notes.incoming(
                id, group, offer.quality, now - offer.agoMs, heard = false, offer.kind, offer.lengthMs.toLong(), offer.fileName, offer.size,
                wire = offer.id, author = offer.author, from = offer.authorName, seq = offer.order, postedAt = now - offer.postedAgoMs,
            )
            if (!taken) return have(link, offer.id, null)
            if (ahead == null) entry.allowance.begun()
        }
        house.offered(id, offer.postedAgoMs)
        // It is another thing than was said.
        if (ahead != null && ahead.kind != offer.kind) goneAhead(house, entry, id)
        else if (ahead != null && notes.of(id)?.count == 0) {
            notes.ended(id, offer.packets, offer.lengthMs.toLong())
            // If it cannot be saved it is offered once more.
            if (notes.more(id, group, 0, ahead.pieces) != null) entry.ahead.forget(id)
        }
        haveNow(entry, link, id, offer.id, here(id, group, offer.packets, offer.lengthMs.toLong()))
    }

    /** From the host: one of somebody else's while it is still being said or filmed. There is no note of it before [offered]; see [Ahead]. */
    private fun aboutLive(house: House, entry: Entry, link: Link, live: GroupFrames.Live) {
        // From one of the others it can only be an answer.
        if (entry.isMember) { if (live is GroupFrames.Live.Have) air.answered(live.id, entry.contact.id, live.count); return }
        val group = entry.contact.id
        val id = hereId(group, live.id)
        val ahead = entry.ahead
        when (live) {
            is GroupFrames.Live.Begun -> {
                // The end of the last one could not be fitted onto the line.
                ahead.open?.let { ahead.shut(it.id); house.aheadOver(it.id, House.End.CUT) }
                if (live.kind == Kind.VIDEO && live.format != LIVE_FORMAT || notes.of(id) != null || ahead.of(id) != null) return
                // No room: say nothing. It is offered like any other.
                if (!notes.hasRoom() || !entry.allowance.mayBegin(notes.unfinished(group))) return
                if (!house.aheadBegun(standIn(id, group, live))) return
                entry.allowance.begun()
                ahead.begin(id, live.kind)
            }
            is GroupFrames.Live.Pieces -> {
                val taken = ahead.more(id, live.from, live.pieces)
                if (taken.isNotEmpty()) { entry.allowance.came(taken.sumOf { it.size }); house.ahead(id, live.from, taken) }
                if (live.ask) ahead.of(id)?.let { GroupFrames.Live.Have(live.id, it.pieces.size).frame()?.let(link::send) }
            }
            // With some of it missing it is not over: the rest comes with the note, which is offered now.
            is GroupFrames.Live.Whole -> ahead.shut(id)?.let { if (it.pieces.size >= live.total) house.aheadOver(id, House.End.WHOLE) }
            is GroupFrames.Live.Cut -> ahead.shut(id)?.let { house.aheadOver(id, House.End.CUT) }
            is GroupFrames.Live.Gone -> goneAhead(house, entry, id)
            is GroupFrames.Live.Have -> Unit
        }
    }

    /** For one of which there is no note, or not yet one that is the group's. */
    private fun standIn(id: String, group: String, live: GroupFrames.Live.Begun) = Note(id, group, mine = false, at = wallMs(), quality = live.quality, kind = live.kind, author = live.author)

    private fun goneAhead(house: House, entry: Entry, id: String) { entry.ahead.forget(id); house.aheadOver(id, House.End.GONE) }

    // What is said goes on to the others as it comes, one at a time in each group. It is only a faster way: the note is offered
    // to them afterwards all the same, and they answer that they have it, or how much of it.

    private val air = Air(elapsedMs, stalledMs, yieldTo) { id, start -> notes.from(id, start) }

    /** On the host's phone: from now on whoever is [to] hear [note], and is there and can, is passed it as it comes. By [author], in [group]. */
    internal fun air(note: Note, group: String, author: Int, to: Set<Int>) {
        val house = house ?: return
        val hearers = membersOf(group).filter { it.hearsLive && it.contact.number in to }.map(::hearer)
        air.begin(note, author, if (GroupBook.HOST in to) hearers + ear(house, group) else hearers)
    }
    /** Some more of it is here. */
    internal fun pour(noteId: String) = air.pour(noteId)
    internal fun offAir(noteId: String, how: House.End) = air.end(noteId, how)

    /** Over the line that is there now, and no other: nobody knows what was lost with it. But that it is over they hear on any. */
    private fun hearer(entry: Entry): Air.Hearer {
        val link = entry.link
        return Air.Hearer(who = entry.contact.id) { live ->
            val goesOn = live is GroupFrames.Live.Begun || live is GroupFrames.Live.Pieces
            val here = entries[entry.contact.id] === entry && entry.begun && entry.hearsLive && (!goesOn || entry.link === link)
            here && live.frame()?.let { entry.link?.send(it) } == true
        }
    }

    /** This phone's own. */
    private fun ear(house: House, group: String) = Air.Hearer(far = false) { live ->
        when (live) {
            is GroupFrames.Live.Begun -> return@Hearer house.aheadBegun(standIn(live.id, group, live))
            is GroupFrames.Live.Pieces -> house.ahead(live.id, live.from, live.pieces)
            is GroupFrames.Live.Whole -> house.aheadOver(live.id, House.End.WHOLE)
            is GroupFrames.Live.Cut -> house.aheadOver(live.id, House.End.CUT)
            is GroupFrames.Live.Gone -> house.aheadOver(live.id, House.End.GONE)
            is GroupFrames.Live.Have -> Unit
        }
        true
    }

    /** In a group: whether what this phone's owner says or films there goes on to somebody as it comes, unless it has to wait for others. From any thread. */
    internal fun passedOn(groupId: String): Boolean =
        if (house?.seat(groupId)?.hosting == true) air.live.any { it.mine && it.contactId == groupId }
        else entry(groupId)?.let { it.passesOn && (it.saysLive || it.filmsLive) } == true

    /** Speech for a group. */
    private fun aboutVoice(house: House, entry: Entry, link: Link, frame: Frame) {
        val body = frame.body
        when (frame.type) {
            FrameType.VOICE_START -> {
                if (body.size < 9) return
                val wire = body.copyOf(8).joinToString("") { "%02x".format(it) }
                val id = hereId(entry.contact.id, wire)
                cutShort(entry)
                entry.saying = wire
                // One there is already is not begun again. Its end is answered with "not now", and then it is offered.
                if (notes.of(id) != null || !takeIn(entry, id, wire, Quality.of(body[8]) ?: Quality.STANDARD, wallMs())) return
                entry.receiving = id
                notes.of(id)?.let(house::started)
            }
            FrameType.VOICE -> {
                val id = entry.receiving ?: return
                // Neither would fit into what the others are sent.
                if (body.size !in 1..NoteBook.PIECE) return
                notes.append(id, body)
                entry.allowance.came(body.size)
                house.packet(id)
            }
            else -> {
                val wire = entry.saying ?: return
                val id = entry.receiving
                entry.saying = null
                entry.receiving = null
                if (body.size < 4) { if (id != null) { notes.interrupted(id); house.stopped(id) }; return }
                // Not taken, or let go meanwhile as it could not be saved: it is still wanted.
                if (id == null || notes.of(id) == null) { if (id != null) house.stopped(id); return have(link, wire, null) }
                val count = notes.ended(id, ByteBuffer.wrap(body).int)
                if (count == NoteBook.GONE) house.stopped(id)
                haveNow(entry, link, id, wire, count)
            }
        }
    }

    private suspend fun receivedInGroup(house: House, entry: Entry, link: Link, frame: Frame) {
        val id = entry.contact.id
        if (entries[id] !== entry) return
        // As for a contact: the host has moved on to the new key.
        if (entry.contact.oldKey != null) change(id) { it.copy(oldKey = null) }
        val contact = entry.contact
        if (!GroupFrames.permitted(frame.type, fromHost = contact.role == Role.CALLER)) return
        // Then the line is only there for its end to be told, by either side.
        val parting = contact.parting != Parting.NONE
        when (frame.type) {
            FrameType.PING -> Unit
            FrameType.PONG -> {
                if (frame.body.size == ASKED_BYTES && !parting) house.answered(contact, ByteBuffer.wrap(frame.body, 1, 8).long)
                // How long each of the others' lines takes is shown nowhere, and there may be many.
                if (!entry.isMember) show()
            }
            FrameType.CAN -> {
                val bits = (frame.body.firstOrNull() ?: 0).toInt()
                entry.takesLive = bits and TAKES_LIVE.toInt() != 0
                entry.passesOn = bits and PASSES_ON.toInt() != 0
            }
            FrameType.CALL_AGAIN -> { entry.theyAsked = true; entry.replace.value = true }
            FrameType.BURN -> house.left(contact)
            FrameType.BURNED, FrameType.GROUP_OUT -> house.frame(contact, frame)
            FrameType.GROUP_HELLO, FrameType.GROUP_IS, FrameType.GROUP_TALKING, FrameType.GROUP_ASK, FrameType.PICTURE_IS, FrameType.PICTURE_PART -> if (!parting) house.frame(contact, frame)
            FrameType.PICTURE_WANT -> if (entry.begun && !parting) house.frame(contact, frame)
            FrameType.GROUP_OFFER -> if (entry.begun && !parting) offered(house, entry, link, GroupFrames.Offer.of(frame.body) ?: return)
            FrameType.GROUP_LIVE -> if (entry.begun && !parting) aboutLive(house, entry, link, GroupFrames.Live.of(frame.body) ?: return)
            FrameType.VOICE_START, FrameType.VOICE, FrameType.VOICE_END -> if (entry.begun && !parting) aboutVoice(house, entry, link, frame)
            // Said right before the last word there is no greeting. Whoever is out can burn nothing, but may still hear what was.
            FrameType.NOTE_BURN -> if (!parting || !entry.isMember) aboutNotes(entry, link, frame)
            else -> if (entry.begun && !parting) aboutNotes(entry, link, frame)
        }
    }

    /** One of the others wants one gone: from everybody's phone if it is theirs, and otherwise they only do without it. */
    private fun burnAsked(entry: Entry, link: Link, wire: String, id: String) {
        val contact = entry.contact
        val note = notes.of(id)
        val done = when {
            note == null -> true
            note.contactId == contact.id || note.author == contact.number -> burnForAll(note, contact.group, contact)
            else -> {
                if (note.burned) notes.told(id, contact.number) else notes.handed(id, contact.number)
                entry.outbox.done(id)
                true
            }
        }
        have(link, wire, if (done) NoteBook.GONE else null)
        fill(entry)
    }

    private fun burnForAll(note: Note, group: String, by: Contact?): Boolean {
        // Asked once more: whoever is there has been told, and whoever is not hears it on their next line.
        if (note.burned && !notes.isUnsure(note.id)) return true
        if (house?.burnAsked(note, by) != true) return false
        sounds -= note.id
        val burned = notes.of(note.id)?.takeIf { it.burned }
        for (entry in membersOf(group)) {
            entry.outbox.done(note.id)
            entry.allowance.done(note.id)
            if (burned != null && entry.contact.number in burned.owed) entry.link?.let { tellBurned(it, wireOf(entry, burned), 0) }
            fill(entry)
        }
        return true
    }

    private fun burnInGroup(noteId: String) {
        val note = notes.of(noteId) ?: return
        when {
            house?.seat(note.contactId)?.hosting == true -> burnForAll(note, note.contactId, null)
            // No longer in it, so there is nobody to tell.
            note.contactId !in entries || house?.seat(note.contactId) == null -> { notes.forget(noteId, note.contactId); sounds -= noteId }
            note.mine -> burnNow(noteId, 0)
            else -> dropHere(note)
        }
    }

    /** From this phone alone. Where there is a host, they may not have heard yet that it was here. */
    private fun dropHere(note: Note, quiet: Boolean = false) = notes.dropHere(note.id, offered = note.contactId in entries && house?.seat(note.contactId) != null, quiet)

    /** Those who are there and have said who they are. */
    private fun membersOf(group: String) = entries.values.filter { it.isMember && it.begun && it.contact.group == group }

    // What the house may ask for. All but the first and [newAddress] are for the engine's own thread, on
    // which the house is told things, and change or say something before they return.

    /** Does [block] on the thread that everything here happens on. Not before the links are loaded. */
    internal suspend fun <T> onThread(block: suspend () -> T): T = withContext(serial) { load(); block() }

    /** Does [block] in so many [ms], unless this is stopped before. */
    internal fun after(ms: Long, block: () -> Unit): Job? = running?.launch { delay(ms); safely(null, block) }

    /** The same for something that waits for others. Null if this is not running, and it ends when this is stopped. */
    internal fun meanwhile(block: suspend () -> Unit): Job? = running?.launch { block() }

    /** Where a group will be called. It is there once somebody has a link to it: see [adopt]. Needs the network. */
    internal suspend fun newAddress(): OnionNet.Published = withContext(serial) { freshAddress() }

    /**
     * A link that [GroupBook] has made, or has changed: only what it says of the group is then taken over.
     * A new one is called or answered from now on. Throws [NotSavedException] if the book does not know it.
     */
    internal fun adopt(link: Contact) {
        val entry = entries[link.id]
        if (entry == null) add(link)
        else { entry.contact = entry.contact.copy(group = link.group, number = link.number, parting = link.parting, partingAt = link.partingAt); show() }
    }

    /**
     * What [GroupBook] says of [link] now is that it is over, and it is only there for that to be told. [words] are said next if
     * there is a line, instead of everything that was about to be, and nothing that is said in the group goes over it any more.
     */
    internal fun part(link: Contact, words: List<Frame>) {
        val entry = entries[link.id] ?: return
        adopt(link)
        entry.begun = false
        entry.saying = null
        entry.goingLive = null
        entry.ahead.clear()
        entry.outbox = Outboxes()
        cutShort(entry)
        cutFilm(entry)
        if (words.isNotEmpty()) entry.link?.sendInstead(words)
        entry.hurry.trySend(Unit)
    }

    /**
     * This link is over: nobody is called or answered for it any more. No note goes with it. With [last] words the
     * line stays until those have got out, before anything else that waits. Nothing that still comes over it is heeded.
     */
    internal fun drop(linkId: String, last: List<Frame> = emptyList()) {
        val entry = entries[linkId] ?: return
        entry.ahead.clear()
        if (last.isEmpty() || entry.link?.sendInstead(last) != true) return drop(entry)
        synchronized(entries) { entries.remove(linkId) }
        save()
        show()
        letGoLater(entry)
    }

    /** Once the last word on that line has got out, however much is ahead of it: whoever has heard it hangs up. */
    private fun letGoLater(entry: Entry) {
        running?.launch {
            delay(LAST_WORD_MS)
            withTimeoutOrNull(LAST_WORD_MOST_MS - LAST_WORD_MS) { while (entry.link != null) delay(200) }
            letGo(entry)
        }
    }

    /** Everything said in that group, or come by that link, goes from this phone, and nobody is told. [telling]: of what is burned already they still are. */
    internal fun forget(id: String, telling: Boolean = false) {
        sounds.keys.removeAll { notes.of(it)?.contactId == id }
        wholes.removeAll { notes.of(it)?.contactId == id }
        notes.forgetAll(id, telling)
    }

    /** What is burned and whoever is at the other end has yet to hear of, to be said before the last word on that link. */
    internal fun burns(linkId: String): List<Frame> =
        entries[linkId]?.let { entry -> toTell(entry).map { Frame(FrameType.NOTE_BURN, bytes(wireOf(entry, it))) } }.orEmpty()

    /** Whether there is a network, by which the others could be here. */
    internal val online: Boolean get() = net.online.value != null

    /**
     * Both know who is who on this line: [first] is said, and from now on notes go over it. If they do
     * already it is only said. False if there is no line. [hearsLive]: they have said that they take what is said as it is said.
     */
    internal fun begin(linkId: String, vararg first: Frame, hearsLive: Boolean = false): Boolean {
        val entry = entries[linkId] ?: return false
        val link = entry.link ?: return false
        if (!entry.begun && entry.isMember) link.send(Frame(FrameType.CAN, byteArrayOf((TAKES_LIVE + PASSES_ON).toByte())))
        if (hearsLive) entry.hearsLive = true
        first.forEach(link::send)
        if (!entry.begun) { entry.begun = true; tellAll(entry, link) }
        return true
    }
    internal fun begun(linkId: String): Boolean = entries[linkId]?.begun == true

    /** Whether or not notes go over it yet. False if there is no line, or it is too far behind. */
    internal fun say(linkId: String, frame: Frame): Boolean = say(linkId, listOf(frame))
    internal fun say(linkId: String, frames: List<Frame>): Boolean = entries[linkId]?.link?.send(frames) == true

    /**
     * A question to the other end of a line on which both know who is who, which every version answers. By the time the house has the answer, see
     * [House.answered], it has heard all that they had to say before they were asked. False if there is no such line.
     */
    internal fun ask(linkId: String, number: Long): Boolean =
        entries[linkId]?.takeIf { it.begun }?.link?.send(Frame(FrameType.PING, ByteBuffer.allocate(ASKED_BYTES).put(0).putLong(number).array())) == true

    /**
     * Calls whoever answers at [way] for as long and as often as somebody would who has just been given it, until they take its secret or this is called off.
     * After each try it is [said] whether they did, or null if they could not be reached. Then the way in is used up, and to them it is as if somebody had come
     * through the door and lost the line. That it will be has to be written down before, by [agreed]: if it throws, the way in stays as good as it was.
     */
    internal fun knock(way: Invite, agreed: () -> Unit, said: (Boolean?) -> Unit): Job? = running?.launch {
        val nobody = Contact(newId(), "", Role.CALLER, way.address, null, way.secret, inviteExpiresAt = way.expiresAtMs, hybrid = true)
        val backoff = newBackoff()
        val keenUntil = elapsedMs() + KEEN_FOR_MS
        while (true) {
            net.online.filterNotNull().first()
            var taken: Boolean? = null
            whileOnline { try { taken = takes(nobody, agreed) } catch (e: CancellationException) { throw e } catch (e: Exception) { log("Call failed: ${e.javaClass.simpleName}") } }
            safely(null) { said(taken) }
            if (taken == true) return@launch
            delay(backoff.next().coerceAtMost(if (taken == null && elapsedMs() < keenUntil) KEEN_PAUSE_MS else Long.MAX_VALUE))
        }
    }

    private suspend fun takes(who: Contact, agreed: () -> Unit): Boolean = holding(null) { hold ->
        val socket = reach(who, OnionNet.Where.USUAL, hold)
        withContext(io) {
            socket.soTimeout = HANDSHAKE_MS
            try { Handshake.call(socket.getInputStream(), socket.getOutputStream(), who.key, hybrid = true) { agreed() }; true } catch (_: RefusedException) { false }
        }
    }

    /** Something was posted in [group], so everybody who is there is offered it. */
    internal fun passOn(group: String) = membersOf(group).forEach(::fill)

    /** To a contact, about groups. False if they are not there, or their version does not know of groups. From any thread. */
    internal fun tellPair(contactId: String, frame: Frame): Boolean =
        entry(contactId)?.takeIf { house == null && it.knowsGroups == true && it.contact.burnedAt == 0L }?.link?.send(frame) == true

    // ---- one contact's connection ----

    private fun run(entry: Entry) {
        val scope = running ?: return
        if (house != null && !opened) return
        if (entry.contact.role == Role.CALLER) { entry.job = scope.launch { call(entry) }; return }
        val address = entry.contact.address
        val reception = receptions.getOrPut(address) { Reception(address, entry.contact.onionKey) }
        reception.guests += entry
        if (reception.job?.isActive == true) {
            // Whoever is there when the address is published, or the network goes, is told by [host].
            val run = net.online.value
            if (run == null || publishedIn[address] == run) status(entry, idleStatus(entry))
        } else {
            reception.job = scope.launch { reception.hosting.withLock { keepHosting(reception) } }
        }
    }

    /** Nobody is called or answered for it any more. Others at the same address do not notice. */
    private fun letGo(entry: Entry) {
        entry.job?.cancel()
        val reception = receptions[entry.contact.address] ?: return
        if (!reception.guests.remove(entry)) return
        if (reception.guests.isEmpty()) {
            reception.job?.cancel()
            // Not forgotten before it has ended: somebody new may come to the same address meanwhile.
            running?.launch {
                reception.hosting.withLock {
                    if (reception.guests.isEmpty() && receptions[reception.address] === reception) receptions.remove(reception.address)
                }
            }
        } else {
            // A call still at the door ends in [answer], where it is looked at again.
            entry.link?.close()
        }
    }

    /** Whatever goes wrong with it, the other phone can only get through if somebody answers. */
    private suspend fun keepHosting(reception: Reception) {
        val backoff = newBackoff()
        while (true) {
            val startedAt = elapsedMs()
            try { host(reception) } catch (e: CancellationException) { throw e } catch (e: Throwable) { log("Not answering: ${e.javaClass.simpleName}") }
            // Being told to stop closes the socket too, and looks the same from here.
            currentCoroutineContext().ensureActive()
            reception.guests.forEach { status(it, LinkStatus.RETRYING) }
            if (elapsedMs() - startedAt > 30_000) backoff.reset()
            delay(backoff.next())
        }
    }

    /** Somebody who has called and not yet shaken hands, nor said which guest they are. */
    private inner class Door(val socket: Socket) {
        /** They hold the secret of this one, so it is no stranger. */
        val proven = CompletableDeferred<Entry>()
    }

    /**
     * Who has to go when all doors are [taken]; null for whoever has just come. Whoever has seen
     * an old invite knows the address, and must not be able to keep the real one out, so the
     * stranger longest at a door goes. But before that a guest who has several gives up the oldest,
     * or one of them could keep out the others. Where there are no others, all may be theirs.
     */
    private fun toShowOut(taken: List<Door>, guests: List<Entry>): Door? {
        val most = taken.filter { it.proven.isCompleted }.groupBy { it.proven.getCompleted() }.maxByOrNull { it.value.size }
        if (most != null && most.value.size > 1 && guests.any { it !== most.key }) return most.value.first()
        return taken.firstOrNull { !it.proven.isCompleted }
    }

    private suspend fun host(reception: Reception) = coroutineScope {
        val server = withContext(io) { ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) }
        launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { server.close() } }
        launch {
            net.online.collectLatest { run ->
                if (run == null) {
                    for (entry in reception.guests) if (entry.link == null) status(entry, LinkStatus.WAITING_FOR_NETWORK)
                    return@collectLatest
                }
                val backoff = newBackoff()
                while (true) {
                    try {
                        if (publishedIn[reception.address] != run) {
                            net.publish(reception.onionKey, server.localPort)
                            publishedIn[reception.address] = run
                        }
                        break
                    } catch (_: IOException) {
                        // Possibly because an interrupted try did get through, in which
                        // case Tor refuses a second one until the first is taken down.
                        net.unpublish(reception.address)
                        delay(backoff.next())
                    }
                }
                for (entry in reception.guests) if (entry.link == null) status(entry, idleStatus(entry))
            }
        }
        try {
            val taken = ArrayList<Door>()
            while (true) {
                val door = Door(runInterruptible(io) { server.accept() })
                if (taken.size >= doors) {
                    val out = toShowOut(taken, reception.guests)
                    runCatching { (out ?: door).socket.close() }
                    if (out == null) continue
                    taken -= out
                }
                taken += door
                launch {
                    try {
                        answer(reception, door) { taken -= door }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // One call gone wrong, however badly, must not end the answering of others.
                        log("Call lost: ${e.javaClass.simpleName}")
                    } finally {
                        taken -= door
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                if (publishedIn.remove(reception.address) != null) net.unpublish(reception.address)
            }
        }
    }

    /** The Tor run each hosted address was last published in. Touched on [serial] only. */
    private val publishedIn = HashMap<String, Int>()

    /** [inside]: the handshake is over, and the door free for somebody else. */
    private suspend fun answer(reception: Reception, door: Door, inside: () -> Unit) = holding(door.socket) {
        val socket = door.socket
        val guests = reception.guests.toList()
        val keys = guests.map { Handshake.Key(it.contact.key, onlyHybrid = it.contact.hybrid) }
        val (session, which) = try {
            coroutineScope {
                // The socket's own timeout is for each read, and starts again at every byte.
                val late = launch {
                    if (withTimeoutOrNull(openingMs) { door.proven.await() } != null) delay(HANDSHAKE_MS.toLong())
                    runCatching { socket.close() }
                }
                try {
                    withContext(io) {
                        socket.soTimeout = HANDSHAKE_MS
                        Handshake.answer(socket.getInputStream(), socket.getOutputStream(), keys) {
                            door.proven.complete(guests[it])
                        }
                    }
                } finally {
                    late.cancel()
                }
            }
        } catch (_: IOException) {
            return@holding
        }
        inside()
        val entry = guests[which]
        // Two callers with the same invite could both get this far. The first one through
        // here changes the key; the second no longer matches it.
        if (!entry.contact.key.contentEquals(keys[which].secret) || entries[entry.contact.id] !== entry) return@holding
        if (!entry.contact.met) {
            if (entry.contact.inviteExpiresAt < wallMs()) return@holding
            // Not with a key that is only in memory. The caller lets go of the old one as soon as
            // it hears from us, and a restart here would leave the two with nothing in common.
            try {
                changeForSure(entry.contact.id) { it.copy(key = session.channelKey, met = true, code = session.code, hybrid = session.hybrid) }
            } catch (_: NotSavedException) {
                return@holding
            }
            _events.tryEmit(WalkieEvent.Met(entry.contact.id))
        } else if (session.hybrid && !entry.contact.hybrid) {
            change(entry.contact.id) { it.copy(hybrid = true) }
        } else if (entry.contact.hybrid && !session.hybrid) {
            return@holding // the other way was settled while this call was still shaking hands
        }
        converse(entry, socket, session)
    }

    private suspend fun call(entry: Entry) {
        val backoff = newBackoff()
        var useOldKey = false
        var moved = false
        var refusals = 0
        // The other phone is most likely to turn up soon after the line was lost, or after
        // one of the two has got its network back. Until this moment the pauses stay short.
        var keenUntil = elapsedMs() + KEEN_FOR_MS
        while (true) {
            if (net.online.value == null) {
                status(entry, LinkStatus.WAITING_FOR_NETWORK)
                net.online.filterNotNull().first()
                moved = true
                backoff.reset()
                keenUntil = elapsedMs() + KEEN_FOR_MS
            }
            if (!entry.contact.met && entry.contact.inviteExpiresAt < wallMs()) {
                status(entry, LinkStatus.REFUSED)
                return
            }
            if (entry.status != LinkStatus.REFUSED) status(entry, LinkStatus.CONNECTING)
            var refused = false
            val where = if (moved) OnionNet.Where.REMEMBERED else OnionNet.Where.USUAL
            moved = false
            val startedAt = elapsedMs()
            // Losing the network ends the attempt or the connection now, not in a minute.
            whileOnline {
                try {
                    attempt(entry, useOldKey, where)
                } catch (_: RefusedException) {
                    refused = true
                } catch (e: IOException) {
                    log("Call failed: ${if (house == null) e.message else e.javaClass.simpleName}")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // As where calls are answered: however badly it went, this is only a line that was lost.
                    log("Call lost: ${e.javaClass.simpleName}")
                }
            }
            if (refused && entry.contact.oldKey != null) {
                // The host may have missed our last word the first time we met, and still
                // be holding the invite's key. Try the other one straight away, once.
                useOldKey = !useOldKey
                if (useOldKey) continue
            }
            // Over, and the last word of it has got out.
            if (house != null && entries[entry.contact.id] !== entry) return
            var spread = 0L
            if (entry.lineWasUp) {
                entry.lineWasUp = false
                net.lineTo(entry.contact.address)
                useOldKey = false
                if (spreadMs > 0) spread = Random.nextLong(spreadMs)
                if (elapsedMs() - startedAt > 30_000) { backoff.reset(); keenUntil = elapsedMs() + KEEN_FOR_MS }
            }
            // A line that breaks before the first answer looks like a refusal too. So somebody
            // we have met is not said to have forgotten us until it has happened a few times.
            refusals = if (refused) refusals + 1 else 0
            val turnedDown = refused && (!entry.contact.met || refusals >= SURELY_REFUSED)
            status(entry, if (turnedDown) LinkStatus.REFUSED else LinkStatus.RETRYING)
            val soon = !turnedDown && (refused || elapsedMs() < keenUntil)
            val pause = backoff.next().coerceAtMost(if (soon) KEEN_PAUSE_MS else Long.MAX_VALUE)
            withTimeoutOrNull(pause + spread) { entry.hurry.receive() }?.let {
                backoff.reset()
                keenUntil = elapsedMs() + KEEN_FOR_MS
            }
        }
    }

    /** Dial, meet, and stay until the line drops and no other could be had in its place. */
    private suspend fun attempt(entry: Entry, useOldKey: Boolean, where: OnionNet.Where) = coroutineScope {
        var line: Line? = meet(entry, useOldKey, where)
        var spareSocket: Socket? = null
        var askedAt: Long? = null
        try {
            while (line != null) {
                val now: Line = line
                entry.silent.value = false
                entry.replace.value = false
                entry.theyAsked = false
                val talking = async { holding(now.socket) { converse(entry, now.socket, now.session) } }
                // A line gone silent may only be slow, and one from before a change of network
                // may last a while yet, so it is left alone while another is tried. The other phone drops the old one when the new one reaches it.
                var trying = false
                val spare = async {
                    while (true) {
                        combine(entry.silent, entry.replace) { silent, replace -> silent || replace }.first { it }
                        if (entry.contact.oldKey != null || entry.contact.burnedAt != 0L) awaitCancellation()
                        // Who moves asks once. One that asks again and again would have this phone do nothing else.
                        if (entry.theyAsked && !entry.silent.value) {
                            val rest = (askedAt ?: (elapsedMs() - ASKED_APART_MS)) + ASKED_APART_MS - elapsedMs()
                            if (rest > 0) withTimeoutOrNull(rest) { entry.silent.first { it } }
                            askedAt = elapsedMs()
                            // Trying again for the same is up to this phone.
                            entry.theyAsked = false
                        }
                        val works = entry.replace.value && !entry.silent.value
                        // The change would cut off whoever is speaking, or a video on its way as it is recorded.
                        if (works) withTimeoutOrNull(LET_FINISH_MS) {
                            while ((entry.speaking || entry.filming != null || entry.receiving != null || entry.watching != null || entry.ahead.comes) && !entry.silent.value) delay(pingEveryMs / 20)
                        }
                        log(if (works) "Moved, making a new line" else "Line silent, trying another")
                        trying = true
                        val another = try { meet(entry, false, OnionNet.Where.USUAL, unless = entry.silent.takeIf { !works }) } catch (_: IOException) { null }
                        trying = false
                        if (another != null) { spareSocket = another.socket; return@async another }
                        if (talking.isCompleted) return@async null
                        delay(KEEN_PAUSE_MS / 4)
                    }
                    @Suppress("UNREACHABLE_CODE") null
                }
                line = select {
                    spare.onAwait { it }
                    talking.onAwait {
                        if (trying) {
                            // Most likely the other phone let go because it has the new line, which
                            // is then here in a moment, and there is no gap to speak of.
                            if (withTimeoutOrNull(HANDOVER_MS) { spare.join() } == null) status(entry, LinkStatus.CONNECTING)
                            spare.await()
                        } else { spare.cancel(); null }
                    }
                }
            }
        } finally {
            // In case this was called off just as another line had been found.
            spareSocket?.let { runCatching { it.close() } }
        }
    }

    private class Line(val socket: Socket, val session: Session)

    /**
     * Dial and shake hands. Null when [unless] turned false first: the line this was to
     * replace is alive after all. Not once the other phone has picked up, for by then it is
     * letting go of that line itself.
     */
    private suspend fun meet(entry: Entry, useOldKey: Boolean, where: OnionNet.Where, unless: StateFlow<Boolean>? = null): Line? =
        try {
            meet(entry, useOldKey, where, unless, hybrid = true)
        } catch (e: RefusedException) {
            // Either the key is wrong or their version is from before ML-KEM. It cannot say
            // which, so while they have never been seen to do it, ask again without.
            if (entry.contact.hybrid) throw e
            meet(entry, useOldKey, where, unless, hybrid = false)
        }

    private suspend fun meet(entry: Entry, useOldKey: Boolean, where: OnionNet.Where, unless: StateFlow<Boolean>?, hybrid: Boolean): Line? = holding(null) { hold ->
        val contact = entry.contact
        val old = if (useOldKey) contact.oldKey else null
        val secret = old ?: contact.key
        // Only then does the host change keys too. Changing ours at any other time
        // would leave the two phones with nothing in common.
        val firstMeeting = !contact.met || old != null
        val socket = coroutineScope {
            val dialling = async { reach(contact, where, hold) }
            val called = unless?.let { launch { it.first { still -> !still }; dialling.cancel() } }
            try { dialling.await() } catch (e: CancellationException) { currentCoroutineContext().ensureActive(); null } finally { called?.cancel() }
        } ?: return@holding null
        val session = withContext(io) {
            socket.soTimeout = HANDSHAKE_MS
            Handshake.call(socket.getInputStream(), socket.getOutputStream(), secret, hybrid) { agreed ->
                // Fails if it cannot be saved, and then our proof is not sent.
                if (firstMeeting) kotlinx.coroutines.runBlocking {
                    changeForSure(contact.id) {
                        it.copy(
                            key = agreed.channelKey, oldKey = secret, met = true, code = agreed.code, codeChecked = false,
                            hybrid = it.hybrid || agreed.hybrid,
                        )
                    }
                } else if (hybrid && !contact.hybrid) kotlinx.coroutines.runBlocking {
                    change(contact.id) { it.copy(hybrid = true) }
                }
            }
        }
        if (entries[contact.id] !== entry) return@holding null
        if (!contact.met) _events.tryEmit(WalkieEvent.Met(contact.id))
        hold(null) // the line has it now
        Line(socket, session)
    }

    /**
     * Call, and while there is no answer call again beside it, by another road and with the
     * address looked up afresh. A phone that has just moved can be found at its new place
     * seconds after a call to its old one set out, and that call would take most of a minute
     * to fail. Only the first to be answered goes any further, and [hold] is given its socket.
     */
    private suspend fun reach(contact: Contact, where: OnionNet.Where, hold: (Socket?) -> Unit): Socket = coroutineScope {
        val answered = CompletableDeferred<Socket>()
        val calls = launch {
            var why: IOException? = null
            val made = ArrayList<Job>()
            for (n in 0 until CALLS_AT_ONCE) {
                val call = launch {
                    try {
                        holding(null) { mine ->
                            val socket = withContext(io) { net.dial(contact.address, "${contact.id}/$n", if (n == 0) where else OnionNet.Where.AFRESH) { mine(it) } }
                            if (answered.complete(socket)) { hold(socket); mine(null) }
                        }
                    } catch (e: IOException) {
                        why = e
                    }
                }
                made += call
                // One that is turned down at once says there is no use in another just yet.
                // What is remembered is only a guess, so that failing says nothing.
                val guess = n == 0 && where == OnionNet.Where.REMEMBERED
                if (withTimeoutOrNull(callAgainMs) { call.join() } != null && !guess) break
                if (answered.isCompleted) break
            }
            made.joinAll()
            answered.completeExceptionally(why ?: IOException("No answer"))
        }
        answered.await().also { calls.cancel() }
    }

    private suspend fun converse(entry: Entry, socket: Socket, session: Session) {
        socket.soTimeout = 0
        val id = entry.contact.id
        lateinit var link: Link
        link = Link(
            socket, session, elapsedMs, pingEveryMs, deadAfterMs,
            onFrame = { frame -> withContext(serial) { if (entry.link === link) safely(link) { if (house == null) received(entry, link, frame) else receivedInGroup(house, entry, link, frame) } } },
            onDelay = { if (entry.link === link) entry.delayMs = it },
            // Only the caller can do anything about a dead line, so only it is quick to suspect one.
            watchful = entry.contact.role == Role.CALLER,
            onQuiet = { if (entry.link === link) { entry.silent.value = it; show() } },
            io = io,
            calm = entry.isMember,
        )
        // The other phone would not call again if it still had the last connection. The caller
        // leaves it to the other to hang up the old one, as that shows it has the new one: it
        // could hear of the end of the old line first, and take it for being cut off.
        entry.link?.let { old ->
            voice.ended(id)
            if (entry.contact.role == Role.HOST) old.close() else running?.launch { delay(OLD_LINE_MS); old.close() }
        }
        // Before there is the new one: [talk] looks at both from another thread, and must not speak on it before the greeting.
        entry.begun = false
        entry.link = link
        entry.delayMs = null
        entry.silent.value = false
        entry.lineWasUp = true
        if (entry.contact.role == Role.CALLER) net.lineTo(entry.contact.address)
        log(if (session.hybrid) "Line up, post-quantum" else "Line up, their version has no post-quantum")
        entry.picture = null
        entry.outbox = Outboxes()
        entry.goingLive = null
        entry.takesLive = false
        entry.hearsLive = false
        entry.passesOn = false
        entry.saying = null
        entry.knowsGroups = null
        entry.ahead.lineLost()
        cutShort(entry)
        cutFilm(entry)
        notes.lineEnded(id)
        status(entry, LinkStatus.CONNECTED)
        safely(link) {
            if (house != null) {
                house.lineUp(entry.contact)?.let(link::send)
            } else if (entry.contact.burnedAt != 0L) {
                link.send(Frame(FrameType.BURN))
            } else {
                link.send(Frame(FrameType.CAN, byteArrayOf(if (aside === Aside.None) TAKES_LIVE else (TAKES_LIVE + KNOWS_GROUPS).toByte())))
                sayPicture(link)
                tellAll(entry, link)
            }
        }
        try {
            link.run()
        } finally {
            if (entry.link === link) {
                entry.link = null
                entry.delayMs = null
                voice.ended(id)
                entry.ahead.lineLost()
                cutShort(entry)
                cutFilm(entry)
                notes.lineEnded(id)
                entry.outbox = Outboxes()
                entry.goingLive = null
                entry.begun = false
                entry.saying = null
                entry.knowsGroups = null
                if (house != null) safely(null) { house.lineDown(entry.contact) }
                if (entry.contact.role == Role.HOST && entries[id] === entry) status(entry, idleStatus(entry))
            }
        }
    }

    private suspend fun received(entry: Entry, link: Link, frame: Frame) {
        val id = entry.contact.id
        // They have burned the channel, and the line is only still there for our answer.
        if (entries[id] !== entry) return
        // Anything at all that opens proves the host has moved on to the new key.
        if (entry.contact.oldKey != null) change(id) { it.copy(oldKey = null) }
        val silent = entry.contact.burnedAt != 0L
        // Those that say what they can do say it first of all.
        if (frame.type != FrameType.CAN && entry.knowsGroups == null && aside !== Aside.None) { entry.knowsGroups = false; show() }
        when (frame.type) {
            FrameType.PING -> Unit
            FrameType.PONG -> show()
            FrameType.VOICE_START -> if (!silent) {
                val note = frame.body.takeIf { it.size >= 9 }?.copyOf(8)?.joinToString("") { "%02x".format(it) }
                val heard = voice.started(id, note)
                cutShort(entry)
                if (note != null) {
                    val quality = Quality.of(frame.body[8]) ?: Quality.STANDARD
                    entry.receiving = note
                    if (!notes.incoming(note, id, quality, spokenAt(frame.body), heard)) entry.receiving = null
                }
            }
            FrameType.VOICE -> if (!silent) {
                entry.receiving?.let { notes.append(it, frame.body) }
                voice.packet(id, frame.body)
            }
            FrameType.VOICE_END -> if (!silent) {
                voice.ended(id)
                val note = entry.receiving
                entry.receiving = null
                if (note != null && frame.body.size == 4) have(link, note, notes.ended(note, ByteBuffer.wrap(frame.body).int))
            }
            FrameType.CAN -> if (!silent) {
                val bits = (frame.body.firstOrNull() ?: 0).toInt()
                entry.takesLive = bits and TAKES_LIVE.toInt() != 0
                val knows = bits and KNOWS_GROUPS.toInt() != 0
                val news = entry.knowsGroups != knows
                entry.knowsGroups = knows
                aside.canGroups(id, knows)
                if (news) show()
            }
            FrameType.NOTE_OFFER, FrameType.VIDEO_OFFER, FrameType.VIDEO_LIVE, FrameType.PHOTO_OFFER, FrameType.TEXT_OFFER, FrameType.FILE_OFFER, FrameType.NOTE_HAVE, FrameType.NOTE_PART, FrameType.NOTE_BURN, FrameType.NOTE_FADE ->
                if (!silent) aboutNotes(entry, link, frame)
            FrameType.PICTURE_IS, FrameType.PICTURE_WANT, FrameType.PICTURE_PART ->
                if (!silent) aboutPicture(entry, link, frame)
            FrameType.BURN -> {
                val name = entry.contact.name
                voice.dropped(id)
                cutFilm(entry)
                notes.forgetAll(id)
                pictures.set(id, null)
                // Once they have the answer they never say it again, so it is written down first. If that
                // cannot be done the line ends here, and they say it once more on the next.
                saveForSure(without = entry)
                synchronized(entries) { entries.remove(id) }
                // Whatever was begun meanwhile. After this nothing more can be.
                notes.forgetAll(id)
                link.sendInstead(listOf(Frame(FrameType.BURNED)))
                show()
                if (!silent) _events.tryEmit(WalkieEvent.BurnedByOther(id, name))
                letGoLater(entry)
            }
            FrameType.BURNED -> if (silent) remove(entry)
            FrameType.CALL_AGAIN -> { entry.theyAsked = true; entry.replace.value = true }
            FrameType.RING -> if (!silent) _events.tryEmit(WalkieEvent.Ring(id, frame.body.firstOrNull() == 1.toByte()))
            FrameType.RING_ANSWER -> if (!silent) _events.tryEmit(WalkieEvent.RingAnswer(id, frame.body.firstOrNull() == 1.toByte()))
            FrameType.GROUP_INVITE, FrameType.GROUP_REPLY -> if (!silent) aside.frame(id, frame)
            // Passed over, as by a version that does not know them.
            FrameType.GROUP_HELLO, FrameType.GROUP_IS,
            FrameType.GROUP_OFFER, FrameType.GROUP_TALKING, FrameType.GROUP_ASK, FrameType.GROUP_OUT, FrameType.GROUP_LIVE -> Unit
        }
    }

    /**
     * When the button went down over there, by that phone's clock. Tor can hold speech up and
     * then deliver several notes at once, which would otherwise all get the time they landed.
     * Where the two clocks plainly disagree, or an older version does not say, it is now.
     */
    private fun spokenAt(voiceStart: ByteArray): Long {
        val now = wallMs()
        if (voiceStart.size < 17) return now
        val said = ByteBuffer.wrap(voiceStart, 9, 8).long
        return if (said in now - MOST_LATE_MS..now) said else now
    }

    /** Whatever was coming in stops here, for now. */
    private fun cutShort(entry: Entry) {
        val note = entry.receiving ?: return
        entry.receiving = null
        notes.interrupted(note)
        if (house != null) safely(null) { house.stopped(note) }
    }

    /** The same for a video. Not when they begin to speak: the end of it may still be on its way then. */
    private fun cutFilm(entry: Entry) {
        val note = entry.watching ?: return
        entry.watching = null
        notes.interrupted(note)
        if (entry.showing) film.ended(entry.contact.id, note, whole = false)
        if (house != null) safely(null) { house.stopped(note) }
    }

    // ---- the small print ----

    /**
     * Run [block], closing the socket it holds as soon as this is cancelled or done. Holding
     * null instead leaves the last one open, for whoever has taken it over.
     */
    private suspend fun <T> holding(first: Socket?, block: suspend ((Socket?) -> Unit) -> T): T = coroutineScope {
        val lock = Any()
        var held = first
        var over = false
        val guard = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally {
                synchronized(lock) { over = true; runCatching { held?.close() } }
            }
        }
        try {
            block { socket -> synchronized(lock) { held = socket; if (over) runCatching { socket?.close() } } }
        } finally {
            guard.cancel()
        }
    }

    private suspend fun whileOnline(block: suspend () -> Unit) = coroutineScope {
        val work = launch { block() }
        val watch = launch { net.online.first { it == null }; work.cancel() }
        work.join()
        watch.cancel()
    }

    private fun idleStatus(entry: Entry) = when {
        net.online.value == null -> LinkStatus.WAITING_FOR_NETWORK
        !entry.contact.met -> LinkStatus.INVITE_OPEN
        else -> LinkStatus.CONNECTING
    }

    private fun entry(id: String): Entry? = synchronized(entries) { entries[id] }

    private fun add(contact: Contact): String {
        val entry = Entry(contact)
        synchronized(entries) { entries[contact.id] = entry }
        try {
            saveForSure()
        } catch (e: NotSavedException) {
            synchronized(entries) { entries.remove(contact.id) }
            throw e
        }
        run(entry)
        show()
        return contact.id
    }

    private fun remove(entry: Entry) {
        synchronized(entries) { entries.remove(entry.contact.id) }
        save()
        notes.forgetAll(entry.contact.id)
        pictures.set(entry.contact.id, null)
        letGo(entry)
        show()
    }

    /** The link alone. What was said stays, for that is of the whole group, or its messages are to be kept. */
    private fun drop(entry: Entry) {
        synchronized(entries) { entries.remove(entry.contact.id) }
        save()
        letGo(entry)
        show()
    }

    private suspend fun change(id: String, edit: (Contact) -> Contact) = withContext(serial) {
        val entry = entries[id] ?: return@withContext
        entry.contact = edit(entry.contact)
        save()
        show()
    }

    /** The same, but it has to be on disk before anything rests on it: if it cannot be, nothing has changed. */
    private suspend fun changeForSure(id: String, edit: (Contact) -> Contact) = withContext(serial) {
        val entry = entries[id] ?: return@withContext
        val before = entry.contact
        entry.contact = edit(before)
        try { saveForSure() } catch (e: NotSavedException) { entry.contact = before; throw e }
        show()
    }

    private fun tidy() {
        val now = wallMs()
        // Of a group's links the house knows when each has had its time.
        if (house == null) entries.values.toList().forEach { entry ->
            val c = entry.contact
            val lapsed = !c.met && c.role == Role.HOST && c.inviteExpiresAt < now
            val burnedLongAgo = c.burnedAt != 0L && now - c.burnedAt > tellForMs
            // By asking in a group, and the other phone was never reached in time, or does not know this one after all. Nobody chose to call them, so nobody is left with it.
            val nobody = c.throughGroup && c.role == Role.CALLER && c.inviteExpiresAt < now && (!c.met || c.oldKey != null && entry.status == LinkStatus.REFUSED)
            if (lapsed || burnedLongAgo || nobody) remove(entry)
        }
        if (unsaved) save()
        if (!notes.opened && runCatching { notes.load() }.isSuccess) {
            if (house != null) openHouse()
            else for (entry in entries.values) if (entry.contact.burnedAt == 0L) entry.link?.let { tellAll(entry, it) }
        }
        if (!pictures.opened && runCatching { openPictures() }.isSuccess && house == null) sayPictures()
        burnOld()
        if (house != null) { letSounds(); entries.values.forEach { it.ahead.tidy() } }
        if (house != null && opened) safely(null) { house.tidy() }
    }

    private fun status(entry: Entry, status: LinkStatus) {
        entry.status = status
        show()
    }

    /** A full disk must not end a conversation, nor the app. [tidy] tries again. */
    private fun save() { try { saveForSure() } catch (_: NotSavedException) { } }

    /** [without]: as it will be when that one has gone. */
    private fun saveForSure(without: Entry? = null) {
        try {
            store.save(entries.values.filter { it !== without }.map { it.contact })
            unsaved = false
        } catch (e: Exception) {
            unsaved = true
            log("Contacts not saved: ${e.javaClass.simpleName}")
            throw NotSavedException()
        }
    }

    private fun show() {
        _anybody.value = entries.isNotEmpty()
        _contacts.value = entries.values.filter { it.contact.burnedAt == 0L }
            .map { ContactState(it.contact, it.status, it.delayMs, it.silent.value && it.status == LinkStatus.CONNECTED, knowsGroups = it.knowsGroups) }
    }

    private fun newId() = ByteArray(8).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    companion object {
        const val INVITE_LIFE_MS = 24 * 60 * 60 * 1000L
        /** After the opening, which has less. A bridge can be slow. */
        private const val HANDSHAKE_MS = 45_000
        /** So many refusals one after the other are no accident. */
        private const val SURELY_REFUSED = 3
        private const val CALLS_AT_ONCE = 4
        private const val HANDOVER_MS = 400L
        private const val OLD_LINE_MS = 3_000L
        private const val KEEN_FOR_MS = 5 * 60_000L
        private const val KEEN_PAUSE_MS = 8_000L
        /** So many tries come to about half a minute. */
        private const val LONG_WAITED = 6
        /** Android keeps a network it is leaving for half a minute; by then the new line must be there. */
        private const val LET_FINISH_MS = 12_000L
        /** How often another phone may have this one call it again while the line is fine. */
        private const val ASKED_APART_MS = 20_000L
        /** What fits in a frame, less its own heading. */
        private const val PART_BYTES = 1_900
        internal const val PARTS_AT_ONCE = 4
        /** Far more to move: thirty kilobytes, and several of these at once when nothing is urgent; see [Pace]. */
        private const val FILE_PARTS_AT_ONCE = 16
        /** A photo no older than this can only be on its way for the first time. */
        private const val JUST_MADE_MS = 30_000L
        /**
         * Pieces of a video being recorded that may be on their way unanswered: some 70 kB, enough for
         * 28 kB/s with two and a half seconds there and back. Worked out, not measured.
         */
        internal const val LIVE_AHEAD = 40
        /** The one kind of file that can be watched while it comes in; see FilmFile. */
        internal const val LIVE_FORMAT: Byte = 1
        /** In a [FrameType.CAN]. */
        private const val TAKES_LIVE: Byte = 1
        private const val KNOWS_GROUPS: Byte = 2
        /** From the host of a group: what is said goes on to the others as it comes. */
        private const val PASSES_ON: Byte = 4
        /** In a [FrameType.NOTE_HAVE] on a group's line: there is no room, so ask again later. */
        internal const val NOT_NOW = -2
        /** A ping of this length is no sign of life but a question; see [ask]. Those that measure the line have eight. */
        private const val ASKED_BYTES = 9
        /** Between one "not now" and asking again, in times [askAgainMs]. The first may only be a minute in which too much came. */
        private val PAUSES = intArrayOf(1, 1, 2, 4, 8, 15)
        /** Of a group's, on all lines together, while something more urgent is on its way; see [giveWay]. */
        private const val LOTS_AT_ONCE = 2
        private const val GIVE_WAY_MS = 200L
        private const val DROPPED_AT_ONCE = 50
        private const val BETWEEN_DROPS_MS = 50L
        /** Some of the largest files, and hundreds of voices. */
        private const val SOUNDS_MOST = 24L * 1024 * 1024
        /** How many wait to be offered at once, of each sort. */
        private const val IN_LINE = 3
        /** Long enough for it to get out before the line goes, and as long as that may take behind all that is on its way. */
        private const val LAST_WORD_MS = 5_000L
        private const val LAST_WORD_MOST_MS = 20_000L
        /** Between asking one of a group to call again and asking the next. */
        private const val APART_MS = 400L
        /** In [Film.asks], where the others are counts. */
        private const val OFFER = -2
        /** Longer than a line can be silent without being given up on. */
        private const val MOST_LATE_MS = 2 * 60_000L
        private const val MOST_AGO_MS = 365 * 24 * 60 * 60 * 1000L

        /** Up to where the pieces from [from] on go into one frame; [from] itself if not even that one does. */
        internal fun fitting(sound: List<ByteArray>, from: Int): Int {
            var next = from
            var size = 0
            while (next < sound.size && size + 2 + sound[next].size <= PART_BYTES) { size += 2 + sound[next].size; next++ }
            return next
        }

        private fun bytes(id: String) = ByteArray(id.length / 2) { id.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
