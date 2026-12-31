package dev.quantumfox.walkie.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/**
 * What a note is. In the order in which those that are waiting are sent, which is that in which
 * they were thought of: a version that does not know a kind says nothing when offered one, and
 * would hold up every kind after it.
 */
enum class Kind { VOICE, VIDEO, PHOTO, TEXT, FILE }

/**
 * One press of the button, kept: what is known about it, without the sound. A video, a photo, a typed
 * message or a file is one too: its packets are then an MP4, a JPEG, UTF-8 or whatever the file
 * holds, cut into pieces, and worth nothing until all are here.
 */
data class Note(
    val id: String,
    val contactId: String,
    /** Spoken on this phone. */
    val mine: Boolean,
    val at: Long,
    val quality: Quality,
    /** Packets here so far. */
    val count: Int = 0,
    /** Packets there are in all; -1 while it is still being spoken, or nobody has said. */
    val total: Int = -1,
    /** Mine: the other phone has all of it, or does not want it. */
    val delivered: Boolean = false,
    /** Theirs: it came out of the loudspeaker, or has been played since. */
    val heard: Boolean = false,
    /** Theirs: a voice that nobody here heard as it was spoken, and that was played later. It stays in the conversation. */
    val missed: Boolean = false,
    /** Burned here; kept without sound or date until the other phone has been told. */
    val burned: Boolean = false,
    val kind: Kind = Kind.VOICE,
    /** Of a video. That of a voice follows from its packets, and a photo has none. */
    val videoMs: Long = 0,
    /** Mine: how many packets the other phone has said it has. Not kept between runs. */
    val there: Int = 0,
    /**
     * Mine: when it had arrived there. Theirs: when it had been played here to its end, or [IN_PART]
     * if it has only been begun. 0: by a version that did not write it down, so as it was spoken.
     * Also of one of one's own in a group that never will arrive there: since when that is certain.
     */
    val doneAt: Long = 0,
    /**
     * Theirs: burn it this long after it has been heard, as they asked; 0 if they did not.
     * Burned: what the other phone is to be asked in the same way, instead of to burn it now.
     */
    val fadeMs: Long = 0,
    /** Of a file. Theirs has been through [fileName]. */
    val name: String = "",
    val size: Long = 0,
    /** In a group, as is all that follows: the number of whoever said it, and the name they had then. Written down only when used. */
    val author: Int = 0,
    val from: String = "",
    /** Its place in the order that the host has given. 0: none yet. */
    val seq: Long = 0,
    /** What the other end calls it, where that is not [id]. */
    val wire: String = "",
    /** On the host's phone: the numbers of those who have yet to get it or, once it is burned, to be told so. */
    val owed: Set<Int> = emptySet(),
    /** When the host passed it on. */
    val postedAt: Long = 0,
) {
    val whole get() = total >= 0 && count >= total
    val video get() = kind == Kind.VIDEO
    val photo get() = kind == Kind.PHOTO
    val text get() = kind == Kind.TEXT
    val file get() = kind == Kind.FILE
    /** A file cut up, and not speech. */
    val pieces get() = kind != Kind.VOICE
    /** It has sound, and is played rather than read or opened. */
    val plays get() = kind == Kind.VOICE || video
    val playable get() = count > 0 && (!pieces || whole)
    /** Theirs, with something to hear, and not heard yet: what the red mark counts. */
    val waiting get() = !mine && !heard && !burned && playable
    val durationMs get() = if (pieces) videoMs else count * Quality.PACKET_MS.toLong()

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("contact", contactId).put("mine", mine).put("at", at)
        .put("quality", quality.code.toInt()).put("count", count).put("total", total)
        .put("delivered", delivered).put("heard", heard).put("burned", burned)
        .apply { if (video) put("video", videoMs); if (photo) put("photo", true); if (text) put("text", true); if (file) put("file", name).put("size", size); if (doneAt != 0L) put("done", doneAt); if (fadeMs != 0L) put("fade", fadeMs); if (!mine && kind == Kind.VOICE) put("missed", missed) }
        .apply {
            if (author != 0) put("author", author)
            if (from.isNotEmpty()) put("from", from)
            if (seq != 0L) put("seq", seq)
            if (wire.isNotEmpty()) put("wire", wire)
            if (owed.isNotEmpty()) put("owed", JSONArray(owed.sorted()))
            if (postedAt != 0L) put("postedAt", postedAt)
        }

    companion object {
        const val IN_PART = -1L

        fun fromJson(o: JSONObject) = Note(
            id = o.getString("id"), contactId = o.getString("contact"), mine = o.getBoolean("mine"), at = o.getLong("at"),
            quality = Quality.of(o.getInt("quality").toByte()) ?: Quality.STANDARD,
            count = o.getInt("count"), total = o.getInt("total"),
            delivered = o.getBoolean("delivered"), heard = o.getBoolean("heard"), burned = o.getBoolean("burned"),
            kind = when {
                o.has("video") -> Kind.VIDEO
                o.has("photo") -> Kind.PHOTO
                o.has("text") -> Kind.TEXT
                o.has("file") -> Kind.FILE
                else -> Kind.VOICE
            },
            videoMs = o.optLong("video"), doneAt = o.optLong("done"), fadeMs = o.optLong("fade"), name = o.optString("file"), size = o.optLong("size"),
            author = o.optInt("author"), from = o.optString("from"), seq = o.optLong("seq"), wire = o.optString("wire"),
            owed = o.optJSONArray("owed")?.let { a -> List(a.length(), a::getInt).toSet() }.orEmpty(), postedAt = o.optLong("postedAt"),
        ).let { it.copy(missed = if (o.has("missed")) o.getBoolean("missed") else it.playedLate) }

        /** By a version that did not write down [missed]: one played to its end long after it was spoken had been missed. Long: speech may be [WalkieEngine] MOST_LATE_MS late, and then wait its turn. */
        private val Note.playedLate get() =
            !mine && kind == Kind.VOICE && heard && (doneAt == IN_PART || doneAt > at + durationMs + LATE_MS)
        private const val LATE_MS = 4 * 60_000L

        val BY_TIME: Comparator<Note> = compareBy { it.at }
        /** Of groups: as the host has numbered them, so that they read alike on every phone, and what has no number yet at the end. */
        val AS_POSTED: Comparator<Note> = compareBy<Note> { it.seq == 0L }.thenBy { it.seq }.thenBy { it.at }
    }
}

/** What others have left, oldest first. Not one that is still being spoken. */
fun List<Note>.left(speaking: (String) -> Boolean): List<Note> =
    filter { !it.mine && !it.burned && it.playable && !(it.total < 0 && speaking(it.id)) }

/** Where Play begins among what one person has left: the first not heard yet, or else the last. */
fun List<Note>.playFrom(): Note = firstOrNull { it.waiting } ?: last()

/**
 * What belongs in the conversation with one person, oldest first: what was typed, files, photos and
 * videos, from either side, but of voices only what was left by them and missed, also once it has
 * been played. The rest of what was said is in the talk window.
 */
fun List<Note>.conversation(speaking: (String) -> Boolean): List<Note> = filter {
    when {
        it.burned -> false
        it.kind == Kind.VOICE -> !it.mine && it.playable && (it.waiting || it.missed) && !(it.total < 0 && speaking(it.id))
        // How far a file has got is worth seeing.
        else -> it.playable || it.file
    }
}

/** A name from another phone, made fit to be shown and to be saved under: no folders, nothing that cannot be seen. */
fun fileName(said: String): String {
    val bare = said.substringAfterLast('/').substringAfterLast('\\')
        .filter { !it.isISOControl() && it.category != CharCategory.FORMAT && it !in ":*?\"<>|\u2028\u2029" }.trim().trimStart('.')
    // Not through the middle of an emoji.
    fun String.upTo(most: Int) = take(most).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
    val end = bare.substringAfterLast('.', "").upTo(12)
    val start = if (end.isEmpty()) bare else bare.substringBeforeLast('.')
    val short = start.upTo(NAME_MOST)
    return (if (end.isEmpty()) short else "$short.$end").ifBlank { "file" }
}
private const val NAME_MOST = 80

/**
 * The next one after [id] not heard yet; null if there is none, or if [id] has gone. Only what plays:
 * a photo is looked at for as long as somebody likes, so it waits to be opened.
 */
fun List<Note>.following(id: String): Note? =
    indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { at -> drop(at + 1).firstOrNull { it.waiting && it.plays } }

/**
 * Tells what has just come in from what was there: anything they typed or sent, once all of it is
 * here, and of what they said only what nobody heard as it was spoken. Each counts once.
 */
class Arrivals {
    private val known = HashSet<String>()
    private var opened = false

    /** Whether there is a new one among [notes]. Until those from before are here, [opened], nothing counts as new. */
    @Synchronized fun any(notes: List<Note>, opened: Boolean): Boolean {
        val here = notes.filter { !it.mine && it.whole && it.count > 0 && (it.pieces || it.waiting) }.map { it.id }
        val first = !this.opened
        this.opened = opened
        known.retainAll(notes.mapTo(HashSet()) { it.id })
        return known.addAll(here) && opened && !first
    }

    /** Somebody here silenced it as it was spoken. That is no message coming in. */
    @Synchronized fun hushed(id: String) { known += id }

    /** What was silenced went wrong before it had been seen, so it is one after all, once it is here. */
    @Synchronized fun again(id: String) { known -= id }
}

/** Where notes are kept between runs. */
interface NoteStore {
    /** Throws when they cannot be opened just now, as [ContactStore.load] does. */
    fun load(): List<Note>
    fun audio(id: String): List<ByteArray>
    /**
     * Sound is written before [saveNote] speaks of it, so a crash leaves too much and never too
     * little. Both answer whether it was kept. [lasting]: even if the power goes the next moment.
     */
    fun saveAudio(id: String, packets: List<ByteArray>, lasting: Boolean): Boolean
    fun saveNote(note: Note, lasting: Boolean): Boolean
    fun deleteAudio(id: String)
    fun delete(id: String)
    /** Whether there is space to begin another. */
    fun hasRoom(): Boolean
}

/**
 * Every voice note on this phone, and how much of each is here.
 *
 * It knows nothing about connections. WalkieEngine tells it what was spoken and what
 * arrived, and asks it what is still missing; see there for how the rest is fetched.
 * [order] is that in which they are shown.
 */
class NoteBook(private val store: NoteStore, private val order: Comparator<Note>, private val wallMs: () -> Long) {
    constructor(store: NoteStore, wallMs: () -> Long) : this(store, Note.BY_TIME, wallMs)

    private val random = SecureRandom()
    private val all = LinkedHashMap<String, Note>()
    /**
     * The sound of notes that are growing, longest open first, and of any that could not be
     * saved. The others are read when wanted.
     */
    private val growing = LinkedHashMap<String, MutableList<ByteArray>>()

    /** When one from a host that is not all here was last offered or grew; see [clear]. Not kept between runs. */
    private val grewAt = HashMap<String, Long>()

    /** Those of [growing] that are being spoken at this moment. */
    private val speaking = HashSet<String>()

    /** Whether what was kept from before is here. Until then notes can come and go all the same. */
    @Volatile var opened = false
        private set
    /** Whose notes went before they could be opened. */
    private val left = HashSet<String>()
    /** Only one at a time opens them. */
    private val loading = Any()
    /** Those that went while they were being opened, and may have been read just before. Null at any other time. */
    private var wentMeanwhile: HashSet<String>? = null
    /** Those of the burned that could not be written down as that for certain; see [burnFor]. */
    private val unsure = HashSet<String>()

    private val _notes = MutableStateFlow<List<Note>>(emptyList())
    /** Oldest first, or as [order] says, burned ones left out. */
    val notes: StateFlow<List<Note>> = _notes.asStateFlow()

    /** There may be thousands to be read. Whoever begins one meanwhile, or only asks for one, does not wait for that. */
    fun load() {
        synchronized(loading) {
            synchronized(this) { wentMeanwhile = HashSet() }
            try {
                val read = store.load()
                synchronized(this) { add(read) }
            } finally { synchronized(this) { wentMeanwhile = null } }
        }
    }

    private fun add(read: List<Note>) {
        val went = wentMeanwhile.orEmpty()
        // On the disk they lie in no order.
        val before = read.filter { it.id !in all && it.id !in went }.sortedBy { it.at }
        for (note in before) {
            if (note.contactId in left) { store.delete(note.id); continue }
            all[note.id] = when {
                // A film without its end is worth nothing. The other phone may have the same part of
                // it, or more, so the id stays until it has been told, even if nothing is here.
                note.mine && note.total < 0 && !note.burned && note.video -> {
                    store.deleteAudio(note.id)
                    note.copy(burned = true, at = 0, count = 0, total = 0).also { store.saveNote(it, lasting = false) }
                }
                // Cut off in the middle of speaking, by a crash or a flat battery. What was
                // written down is the note.
                note.mine && note.total < 0 && !note.burned -> note.copy(total = note.count).also { store.saveNote(it, lasting = false) }
                // It was to be heard as it came in, and the app ended before it had been, as when it waited for a phone call to end.
                !note.mine && !note.burned && note.kind == Kind.VOICE && note.heard && note.doneAt == Note.IN_PART && !note.missed ->
                    note.copy(heard = false, doneAt = 0).also { store.saveNote(it, lasting = false) }
                else -> note
            }
        }
        before.mapNotNull { all[it.id] }.filter { !it.burned && it.mine && it.count == 0 }.forEach { gone(it.id) }
        left.clear()
        show()
        // Last: whoever sees that they are open, without waiting for this, sees them in the list as well.
        opened = true
    }

    // ---- spoken here ----

    /** Speech, or a video that is sent as it is recorded. */
    @Synchronized fun begin(contactId: String, quality: Quality, kind: Kind = Kind.VOICE, at: Long = wallMs()): String {
        val id = newId()
        growing[id] = ArrayList()
        speaking += id
        put(Note(id, contactId, mine = true, at = at, quality = quality, kind = kind))
        return id
    }

    /** How many packets there are in all. None for a button only brushed, which is not kept. */
    @Synchronized fun finish(id: String): Int {
        val note = all[id] ?: return 0
        if (note.count < LEAST) { gone(id); show(); return 0 }
        settle(note.copy(total = note.count))
        return note.count
    }

    /**
     * The last piece of a video has been given to [append]. However short, it was meant. False if it
     * could not be saved; it can still be sent as long as this app runs.
     */
    @Synchronized fun finishFilm(id: String, lengthMs: Long): Boolean {
        val note = all[id]?.takeIf { !it.burned } ?: return true
        if (note.count == 0) { gone(id); show(); return true }
        return settle(note.copy(total = note.count, videoMs = lengthMs))
    }

    /** Recorded already, all of it. Null if it could not be kept, or there is nothing in it, or far too much. */
    @Synchronized fun file(contactId: String, kind: Kind, file: ByteArray, lengthMs: Long, at: Long, name: String = ""): String? {
        val pieces = file.indices.step(PIECE).map { file.copyOfRange(it, minOf(it + PIECE, file.size)) }
        if (pieces.size !in 1..mostOf(kind)) return null
        val id = newId()
        val note = Note(id, contactId, mine = true, at = at, quality = Quality.STANDARD, count = pieces.size, total = pieces.size, kind = kind, videoMs = lengthMs, name = name, size = if (kind == Kind.FILE) file.size.toLong() else 0)
        if (!store.saveAudio(id, pieces, lasting = true) || !put(note, lasting = true)) { gone(id); show(); return null }
        return id
    }

    @Synchronized fun reached(id: String, count: Int) { all[id]?.takeIf { it.mine && it.there != count }?.let { all[id] = it.copy(there = count); show() } }

    @Synchronized fun delivered(id: String) {
        val note = all[id]?.takeIf { it.mine && !it.delivered } ?: return
        update(note.copy(delivered = true, doneAt = wallMs()))
        // Still not saved, the disk says that it was cut off. [load] would then take it from the other phone too.
        if (note.video && id in growing) store.delete(id)
    }

    /** Oldest first, also those that could only be opened late. */
    @Synchronized fun undelivered(contactId: String): List<Note> =
        all.values.filter { it.contactId == contactId && it.mine && !it.burned && !it.delivered && it.total > 0 }.sortedBy { it.at }

    // ---- spoken there ----

    /**
     * False when that id is known already, or there is no room for another: the disk is nearly
     * full, or they have begun a great many and finished none. The sender keeps it, and asks
     * again on the next line. What comes after [size] is what a group's host says of it; see [Note].
     */
    @Synchronized fun incoming(id: String, contactId: String, quality: Quality, at: Long, heard: Boolean, kind: Kind = Kind.VOICE, videoMs: Long = 0, name: String = "", size: Long = 0,
        wire: String = "", author: Int = 0, from: String = "", seq: Long = 0, postedAt: Long = 0): Boolean {
        if (id in all || !store.hasRoom()) return false
        if (unfinished(contactId) >= MOST_UNFINISHED) return false
        growing[id] = ArrayList()
        speaking += id
        put(Note(id, contactId, mine = false, at = at, quality = quality, heard = heard, doneAt = if (heard) Note.IN_PART else 0, kind = kind, videoMs = videoMs, name = name, size = size, wire = wire, author = author, from = from, seq = seq, postedAt = postedAt))
        closeOldest(contactId, but = id)
        return true
    }

    /**
     * All of it has been said. Answers with how much of it is here, or null if that could not
     * be saved: then nobody may be told that it has arrived. It can be played meanwhile, and
     * the sender's next offer tries again. [lengthMs]: of a video, which was not known while it came in live.
     * In a group the first to say how much there is decides. Said once more it is only a question, and the disk is
     * left in peace, or a few bytes could have a whole file written, as often as somebody likes.
     */
    @Synchronized fun ended(id: String, total: Int, lengthMs: Long = 0): Int? {
        val note = all[id]?.takeIf { !it.burned && !it.mine } ?: return GONE
        if (note.wire.isNotEmpty() && note.total >= 0 && !(note.whole && id in growing)) {
            if (note.postedAt != 0L && !note.whole) grewAt[id] = wallMs()
            return if (total == note.total) note.count else GONE
        }
        if (total !in (if (note.pieces) 1 else LEAST)..mostOf(note.kind)) { gone(id); show(); return GONE }
        if (note.postedAt != 0L) grewAt[id] = wallMs()
        return if (settle(note.copy(total = total, videoMs = if (note.video && lengthMs > 0) lengthMs else note.videoMs))) note.count.coerceAtMost(total) else null
    }

    /**
     * More of one that was cut off. [start] must be exactly where it stops, or it is ignored.
     * Null as for [ended]. [live]: it is a video being recorded at this moment, so nobody has said
     * how much there will be, and whoever is watching has not missed anything.
     */
    @Synchronized fun more(id: String, contactId: String, start: Int, packets: List<ByteArray>, live: Boolean = false): Int? {
        val note = theirs(id, contactId) ?: return GONE
        if (note.postedAt != 0L) grewAt[id] = wallMs()
        if (note.total < 0 && !live) return note.count
        if (note.whole) return if (id !in growing || settle(note)) note.count else null
        if (note.count != start || packets.isEmpty() && note.wire.isNotEmpty()) return note.count
        val sound = growing[id] ?: audio(id).toMutableList().also { growing[id] = it; closeOldest(contactId, but = id) }
        // Less could be read than was written down. What follows would then be in the wrong place.
        if (sound.size < note.count) { all[id] = note.copy(count = sound.size); return sound.size }
        sound += packets.take((if (note.total < 0) mostOf(note.kind) else note.total) - note.count)
        val now = note.copy(count = sound.size, heard = live && note.heard, doneAt = if (live) note.doneAt else 0)
        if (now.whole) return if (settle(now)) now.count else null
        keep(now)
        return now.count
    }

    /** Whether more of it from [start] on means that all there is of it is first read from the disk again. */
    @Synchronized fun putAway(id: String, start: Int): Boolean =
        all[id]?.let { !it.mine && !it.burned && !it.whole && it.count == start && start > 0 } == true && id !in growing

    /** The line went while it was coming in. */
    @Synchronized fun interrupted(id: String) { all[id]?.takeIf { !it.burned }?.let { settle(it) } }

    /** The line has gone, and nothing more of what was being fetched from them comes for now. */
    @Synchronized fun lineEnded(contactId: String) {
        open(contactId).filter { it.total >= 0 }.forEach { settle(it) }
    }

    private fun open(contactId: String) = growing.keys.mapNotNull { all[it] }.filter { !it.mine && it.contactId == contactId }

    /**
     * How many are begun is up to the sender, so only a few of one person's stay in memory.
     * Not one, for an earlier version sends all it has side by side, and each would then be
     * read again for every few packets.
     */
    private fun closeOldest(contactId: String, but: String) {
        while (true) {
            val others = open(contactId).filter { it.id != but }
            if (others.size < MOST_OPEN) return
            val note = others.firstOrNull { it.total >= 0 } ?: others.first()
            // One that cannot be saved is forgotten; the sender still has it, and offers it again.
            if (!settle(note)) { gone(note.id); show() }
        }
    }

    // ---- both ----

    /** Whether anything new is taken in. */
    @Synchronized fun hasRoom(): Boolean = store.hasRoom()

    @Synchronized fun append(id: String, packet: ByteArray) {
        val sound = growing[id] ?: return
        val note = all[id] ?: return
        if (sound.size >= MOST) return
        sound += packet
        keep(note.copy(count = sound.size))
    }

    /**
     * When something they typed was sent, going by how long ago they say. That is only as good as the
     * line is even, and a message must not move in front of the one before it.
     */
    @Synchronized fun afterTheLast(contactId: String, at: Long): Long {
        val last = all.values.filter { it.contactId == contactId && !it.mine && it.text && !it.burned }.maxOfOrNull { it.at } ?: return at
        return if (last >= at && last - at < UNEVEN_MS) last + 1 else at
    }

    @Synchronized fun of(id: String): Note? = all[id]
    /** How many of theirs have been begun and are not all here. */
    @Synchronized fun unfinished(contactId: String): Int = all.values.count { it.contactId == contactId && !it.mine && !it.burned && !it.whole }
    @Synchronized fun theirs(id: String, contactId: String) =
        all[id]?.takeIf { !it.mine && !it.burned && it.contactId == contactId }

    @Synchronized fun audio(id: String): List<ByteArray> {
        val note = all[id]?.takeIf { !it.burned } ?: return emptyList()
        return (growing[id]?.toList() ?: store.audio(id)).take(note.count)
    }

    /** The same from [start] on, for whoever asks at every packet: while it grows only the new ones are looked at, and with nothing new the disk is left in peace. */
    @Synchronized fun from(id: String, start: Int): List<ByteArray> {
        val count = all[id]?.takeIf { !it.burned }?.count ?: 0
        return if (count <= start) emptyList() else growing[id]?.subList(start, count)?.toList() ?: audio(id).drop(start)
    }

    /** Some of it has come out: it is no longer new. */
    @Synchronized fun heard(id: String) { all[id]?.takeIf { !it.mine && !it.heard }?.let { update(it.copy(heard = true, doneAt = Note.IN_PART, missed = it.kind == Kind.VOICE)) } }

    /** And now the end of it, with [played] packets of it: only from here on does its time run. */
    @Synchronized fun finished(id: String, played: Int = Int.MAX_VALUE) {
        all[id]?.takeIf { !it.mine && it.heard && it.doneAt == Note.IN_PART && played >= it.count }?.let { update(it.copy(doneAt = wallMs())) }
    }

    /** It was going to be heard, and then was silenced. */
    @Synchronized fun unheard(id: String) { all[id]?.takeIf { !it.mine && it.heard && !it.burned }?.let { update(it.copy(heard = false, doneAt = 0)) } }

    /**
     * Whose time is up, with [burnAfterMs] as this phone's own setting, or 0 for none. Never one
     * that has yet to be heard here to its end, or to reach the other phone, however old it is, or
     * that a host has yet to hand to somebody.
     */
    @Synchronized fun due(burnAfterMs: Long): List<Note> {
        val now = wallMs()
        return all.values.filter { note ->
            val after = listOf(burnAfterMs, if (note.mine) 0 else note.fadeMs).filter { it > 0 }.minOrNull() ?: return@filter false
            val done = if (note.mine) !note.toArrive else note.heard && note.doneAt != Note.IN_PART
            done && note.whole && !note.burned && note.owed.isEmpty() && now - (if (note.doneAt != 0L) note.doneAt else note.at) >= after
        }
    }

    /**
     * They want it burned [ms] after it has been heard. If it is not known when that was, from now:
     * nobody here has been asked, as they are when it is this phone's own setting. False if that could not be written down, and is to be said again.
     */
    @Synchronized fun fade(id: String, contactId: String, ms: Long): Boolean {
        if (!opened) return false
        val note = theirs(id, contactId) ?: return true
        val after = ms.coerceAtLeast(1)
        return put(note.copy(fadeMs = if (note.fadeMs == 0L) after else minOf(note.fadeMs, after), doneAt = if (note.heard && note.doneAt == 0L) wallMs() else note.doneAt), lasting = true)
    }

    /**
     * The sound goes now. The id stays until the other phone has said that it is gone there too,
     * or, with [fadeMs], that it will go that long after it has been heard there.
     */
    @Synchronized fun burn(id: String, fadeMs: Long = 0): Boolean {
        val note = all[id]?.takeIf { !it.burned && id !in speaking } ?: return false
        growing.remove(id)
        store.deleteAudio(id)
        put(note.copy(burned = true, at = 0, count = 0, total = 0, doneAt = 0, fadeMs = fadeMs))
        return true
    }

    @Synchronized fun burned(contactId: String): List<Note> =
        all.values.filter { it.contactId == contactId && it.burned }

    /** Burned by the other phone, or here and they have been told. */
    @Synchronized fun forget(id: String, contactId: String) {
        val note = all[id]
        if (note == null && !opened) { store.delete(id); wentMeanwhile?.add(id) }
        if (note?.contactId == contactId) { gone(id); show() }
    }

    /** [telling]: as for [close], and of those that stay only the bare id does. */
    @Synchronized fun forgetAll(contactId: String, telling: Boolean = false) {
        if (!opened) left += contactId
        for (note in all.values.filter { it.contactId == contactId }) {
            if (!telling || !note.toTell) { gone(note.id); continue }
            val bare = note.emptied().copy(doneAt = note.doneAt)
            if (bare != note) put(bare, lasting = true, quiet = true)
        }
        show()
    }

    // ---- groups ----

    /**
     * On the host's phone: from now on it is one of [group]'s, and [owed] are to get it. Until then
     * one of somebody else's lies under the id of their link. On its author's phone: this is the
     * place it was given. [seq] is that place, never 0. False if that could not be written down;
     * then nothing has changed, and nobody may be offered it.
     */
    @Synchronized fun post(id: String, group: String, author: Int, from: String, seq: Long, owed: Set<Int> = emptySet(), postedAt: Long = wallMs()): Boolean {
        val note = all[id]?.takeIf { it.whole && !it.burned } ?: return false
        if (note.seq != 0L) return true
        // It had been spoken here, and could not be saved until now.
        val sound = growing[id]
        if (sound != null && !store.saveAudio(id, sound, lasting = true)) return false
        val posted = note.copy(contactId = group, author = author, from = from, seq = seq, postedAt = postedAt).owedTo(owed)
        if (!store.saveNote(posted, lasting = true)) return false
        growing.remove(id)
        all[id] = posted
        show()
        return true
    }

    /** The next place in [group]'s order. Always after the last one here, also if this phone's clock was put back. */
    @Synchronized fun nextSeq(group: String): Long =
        maxOf(wallMs(), 1 + (all.values.filter { it.contactId == group }.maxOfOrNull { it.seq } ?: 0))

    /** What [number] of [group] has yet to get, in order, and of what is burned, what they have yet to be told. */
    @Synchronized fun owedTo(group: String, number: Int): List<Note> =
        all.values.filter { it.contactId == group && number in it.owed }.sortedWith(Note.AS_POSTED)

    /**
     * [number] has all of it. If this is lost they are offered it once more, and say so again, so
     * it is not worth the wait for the disk. Nor is every one of many shown at once; see [catchUp].
     */
    @Synchronized fun handed(id: String, number: Int) {
        val note = all[id]?.takeIf { !it.burned && number in it.owed } ?: return
        put(note.owedTo(note.owed - number), quiet = true)
        val now = wallMs()
        if (now - drawnAt in 0 until DRAW_EVERY_MS) undrawn = true else { drawnAt = now; show() }
    }

    /** Shows what [handed] has left out. To be called now and then. */
    @Synchronized fun catchUp() { if (undrawn) { drawnAt = wallMs(); show() } }

    /** [number] knows that it is burned. Once all do, nothing is left of it. */
    @Synchronized fun told(id: String, number: Int) { all[id]?.takeIf { it.burned && number in it.owed }?.let { owedNoMore(it, setOf(number)) } }

    /** [number] is no longer in [group], so nothing waits for them; without [burned], only what is burned still does, for they are to be told that. */
    fun strike(group: String, number: Int, burned: Boolean = true) {
        fun waits(note: Note) = note.contactId == group && number in note.owed && (burned || !note.burned)
        // They may be thousands, and others want to look something up in between.
        for ((n, some) in synchronized(this) { all.values.filter(::waits).map { it.id } }.chunked(SOME).withIndex()) {
            // Without a pause this thread would most likely be the next one again.
            if (n > 0) Thread.sleep(1)
            synchronized(this) { some.mapNotNull { all[it] }.filter(::waits).forEach { owedNoMore(it, setOf(number), quiet = true) } }
        }
        synchronized(this) { show() }
    }

    /**
     * Burned for everybody, on the host's phone: the sound goes now, and the id stays until all of
     * [tell] know. False if it is still being spoken, or that could not be written down; then
     * whoever asked is not to be told that it is done.
     */
    @Synchronized fun burnFor(id: String, tell: Set<Int>): Boolean {
        val note = all[id] ?: return true
        if (id in speaking) return false
        // Asked once more. If that is because it could not be saved, it is tried again.
        if (note.burned) return !isUnsure(id) || put(note, lasting = true, quiet = true)
        if (tell.isEmpty()) { gone(id); show(); return true }
        growing.remove(id)
        store.deleteAudio(id)
        // [Note.doneAt] is when it was burned, for [clear].
        return put(note.emptied().copy(owed = tell), lasting = true)
    }

    /** It is burned, but if the power went now it might not be. */
    @Synchronized fun isUnsure(id: String): Boolean = id in unsure

    private fun Note.emptied() = copy(burned = true, at = 0, count = 0, total = 0, videoMs = 0, doneAt = wallMs(), fadeMs = 0, from = "", name = "", size = 0, postedAt = 0)

    /**
     * Gone from this phone alone: nobody is told, and no id stays. Never while somebody has yet to
     * get it from here, or not all of it is here, for then it would only come again. False if so.
     * [offered]: the host may not have heard that it is here and offer somebody else's once more, so
     * that one is known again its id does stay, until [clear]. [quiet]: one of many, and [catchUp] is to follow.
     */
    @Synchronized fun dropHere(id: String, offered: Boolean = false, quiet: Boolean = false): Boolean {
        val note = all[id] ?: return true
        if (note.burned || !note.whole || id in speaking || note.owed.isNotEmpty() || note.mine && note.toArrive) return false
        if (offered && !note.mine) {
            growing.remove(id)
            store.deleteAudio(id)
            // If it cannot be written down, then at least nothing is left to be shown after a restart.
            if (!put(note.emptied(), lasting = true, quiet = quiet)) store.delete(id)
        } else {
            gone(id)
            if (!quiet) show()
        }
        if (quiet) undrawn = true
        return true
    }

    /**
     * [group] is over on this phone: nothing of it comes or goes any more. What somebody else said and is not
     * all here goes, and so does the word that one is burned, unless there is still somebody to be told, [telling].
     * One's own that has not arrived never will, and from here on its time runs.
     */
    @Synchronized fun close(group: String, telling: Boolean = false) {
        for (note in all.values.filter { it.contactId == group && !(it.mine && it.id in speaking) }) when {
            telling && note.toTell -> Unit
            note.burned || !note.mine && !note.whole -> gone(note.id)
            note.mine && note.toArrive -> update(note.copy(doneAt = wallMs()))
        }
        show()
    }

    /** Burned, and another phone has yet to hear so. */
    private val Note.toTell get() = burned && (mine || owed.isNotEmpty())

    /** Still on its way, or about to be. */
    private val Note.toArrive get() = !delivered && doneAt == 0L

    /** Waited for longer than it may, to be given or told to somebody. */
    private fun lapsed(note: Note) = note.owed.isNotEmpty() &&
        wallMs() - (if (note.burned) note.doneAt else note.postedAt) > (if (note.burned) TELL_FOR_MS else KEEP_FOR_MS)

    /**
     * Whom [clear] is about to leave without a note, by group and number, and the place of the last such one. Its
     * author, who only waits for that place, has not missed it.
     */
    @Synchronized fun missing(): Map<String, Map<Int, Long>> {
        val missing = HashMap<String, HashMap<Int, Long>>()
        for (note in all.values.filter { !it.burned && lapsed(it) }) for (number in note.owed - note.author) missing.getOrPut(note.contactId, ::HashMap).merge(number, note.seq, ::maxOf)
        return missing
    }

    /**
     * What has waited too long waits no more: a note for [KEEP_FOR_MS], and the word that one is burned
     * for [TELL_FOR_MS]. Answers with who has missed a note by that, by group.
     *
     * On the others' phones, what is not all here goes when it has not come any further for as long as that: a host who
     * was away offers it later than that, and then it is old, and still on its way. The ids of those that went by
     * [dropHere] go as well, and one's own that the host has, and whose place was never heard, is put where it most
     * likely is; but not before the host of that group has had the chance to offer them, [offered].
     */
    @Synchronized fun clear(offered: (String) -> Boolean = { true }): Map<String, Set<Int>> {
        val now = wallMs()
        val missed = HashMap<String, Set<Int>>()
        grewAt.keys.retainAll { all[it]?.whole == false }
        grewAt.replaceAll { _, at -> minOf(at, now) }
        // This phone's clock was ahead, and was put right: their time begins now, or they would wait for all of that as well.
        for (note in all.values.toList()) if (note.burned || note.seq == 0L) { if (note.doneAt > now) put(note.copy(doneAt = now), quiet = true) }
            else if ((note.owed.isNotEmpty() || !note.whole) && note.postedAt > now) put(note.copy(postedAt = now), quiet = true)
        for (note in all.values.filter(::lapsed)) {
            if (!note.burned) missed[note.contactId] = missed[note.contactId].orEmpty() + note.owed
            owedNoMore(note, note.owed, quiet = true)
        }
        for (note in all.values.toList()) when {
            note.owed.isNotEmpty() -> Unit
            note.burned && !note.mine && now - note.doneAt > KEEP_FOR_MS -> if (offered(note.contactId)) gone(note.id)
            !note.burned && !note.mine && !note.whole && note.postedAt != 0L && now - maxOf(note.postedAt, grewAt[note.id] ?: 0) > KEEP_FOR_MS -> gone(note.id)
            // The host counts in milliseconds too.
            !note.burned && note.delivered && note.seq == 0L && now - note.doneAt > KEEP_FOR_MS -> if (offered(note.contactId)) put(note.copy(seq = note.doneAt))
        }
        show()
        return missed
    }

    /** This phone's clock was behind, and all that was dated [then] is really [by] later. */
    @Synchronized fun redate(then: LongRange, by: Long) {
        fun Long.right() = if (this in then) this + by else this
        for (note in all.values.toList()) note.copy(doneAt = note.doneAt.right(), postedAt = note.postedAt.right()).let { if (it != note) update(it) }
    }

    private fun owedNoMore(note: Note, who: Set<Int>, quiet: Boolean = false) {
        val less = note.owedTo(note.owed - who)
        if (!less.burned || less.owed.isNotEmpty()) { put(less, quiet = quiet); return }
        gone(note.id)
        if (!quiet) show()
    }

    /** One's own that nobody waits for any more has arrived, and from here on its time runs. */
    private fun Note.owedTo(who: Set<Int>) =
        if (mine && !burned && !delivered && who.isEmpty()) copy(owed = who, delivered = true, doneAt = wallMs()) else copy(owed = who)

    private var undrawn = false
    private var drawnAt = 0L

    private fun newId() = ByteArray(8).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    private fun put(note: Note, lasting: Boolean = false, quiet: Boolean = false): Boolean {
        all[note.id] = note
        val kept = store.saveNote(note, lasting)
        if (note.burned) { if (!kept) unsure += note.id else if (lasting) unsure -= note.id }
        if (!quiet) show()
        return kept
    }

    /** Something else about it has changed. If its sound could not be saved, that goes first. */
    private fun update(note: Note) { if (note.total >= 0 && note.id in growing) settle(note) else put(note) }

    /** Written down every few seconds as it grows, not at every packet. */
    private fun keep(note: Note) {
        all[note.id] = note
        // All of it is written each time, so what is large is written less often.
        if (note.count % (if (note.file) 40 * SAVE_EVERY else SAVE_EVERY) == 0 && store.saveAudio(note.id, growing.getValue(note.id), lasting = false)) store.saveNote(note, lasting = false)
        // What somebody sends to a group's host has no place yet, and nobody sees it before it has.
        if (note.count % SHOW_EVERY == 0 && (note.wire.isEmpty() || note.seq != 0L)) show()
    }

    /** Saved for good. False if that failed, and then its sound stays in memory. */
    private fun settle(note: Note): Boolean {
        speaking -= note.id
        all[note.id] = note
        val sound = growing[note.id]
        val kept = (sound == null || store.saveAudio(note.id, sound, lasting = true)) && store.saveNote(note, lasting = true)
        if (kept) growing.remove(note.id)
        show()
        return kept
    }

    private fun gone(id: String) { all.remove(id); growing.remove(id); speaking.remove(id); unsure.remove(id); store.delete(id); wentMeanwhile?.add(id) }

    private fun show() {
        undrawn = false
        _notes.value = all.values.filter { !it.burned }.sortedWith(order)
    }

    companion object {
        const val GONE = -1
        /** A third of a second: shorter than that was not meant. */
        const val LEAST = 5
        /** A little over the minute that a press can last. Of a video or a photo, two megabytes. */
        const val MOST = 1_100
        /** What fits in one frame, with the length and heading it gets there. */
        const val PIECE = 1_898
        /** Ten megabytes: some minutes through Tor, and still held in memory whole. */
        const val FILE_MOST = 10 * 1024 * 1024
        const val TEXT_MOST = 4_000
        private fun mostOf(kind: Kind) = when (kind) {
            Kind.FILE -> (FILE_MOST + PIECE - 1) / PIECE
            // No letter takes more than four bytes.
            Kind.TEXT -> (4 * TEXT_MOST + PIECE - 1) / PIECE
            else -> MOST
        }
        /** Of one person's, in memory at once. */
        private const val MOST_OPEN = 4
        /** Of one person's, not all here yet. */
        const val MOST_UNFINISHED = 50
        private const val UNEVEN_MS = 60_000L
        private const val SAVE_EVERY = 50
        private const val SHOW_EVERY = 8
        /** For somebody of a group who is away. */
        const val KEEP_FOR_MS = 14 * 24 * 60 * 60 * 1000L
        const val TELL_FOR_MS = 30 * 24 * 60 * 60 * 1000L
        private const val DRAW_EVERY_MS = 500L
        private const val SOME = 50
    }
}
