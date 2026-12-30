package dev.quantumfox.walkie.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Voices and videos from groups that play by themselves, on every phone, all in one line. Whose turn it is [GroupTurns] says; here is what
 * that has to be told, and what becomes of each: heard once all of it has come [out], and otherwise as new as before.
 *
 * One loudspeaker is for contacts and for groups, and contacts go first. So nothing begins here while there is
 * anything of theirs to be heard, and they wait only for the one that has begun: see [contactsWait].
 *
 * What the host passes on while it is still being said, or filmed, is played as it comes: [begun], [more] and [over]. The note itself comes
 * afterwards by its own way, and [came] then makes one of the two.
 *
 * It keeps to the groups' own book of notes. A contact may have given one of theirs the same id, and what is heard of
 * contacts never comes here. From any thread; everything in it goes one after the other.
 */
class GroupVoices(
    private val notes: NoteBook,
    private val records: StateFlow<GroupRecords>,
    /** What [heardAloud] says of a group at this moment. */
    private val aloud: (groupId: String) -> Boolean,
    private val waits: () -> Waits,
    private val out: Loud,
    /** Never goes back. */
    private val elapsedMs: () -> Long,
    private val log: (String) -> Unit = {},
) {
    /** What goes before a voice from a group. [contactSpeaking]: or about to, or in a video that is seen as it is filmed. */
    class Waits(val inCall: Boolean = false, val micOpen: Boolean = false, val keptPlaying: Boolean = false, val contactSpeaking: Boolean = false) {
        internal val any get() = inCall || micOpen || keptPlaying || contactSpeaking
    }

    /**
     * The loudspeaker, one voice at a time, and the place where a video is seen. Each that was begun has its end told to [over], unless it was
     * hushed. While there is a call or the microphone is open a voice holds back by itself, and goes on afterwards; a video is over then.
     */
    interface Loud {
        /** There is nothing to be played, and the last of it has died away. */
        val idle: Boolean
        /** False: it is a video, and not to be seen now. Then nothing of it was begun. [open]: there may be [more] of it, until its [end]. */
        fun begin(note: Note, packets: List<ByteArray>, open: Boolean): Boolean
        /** Of the one that was begun. False: it was given up on as nothing came, and these are not played. */
        fun more(packets: List<ByteArray>): Boolean
        /** [whole]: that was all of it, and otherwise only what there is for now. That is still played. */
        fun end(whole: Boolean)
        /** At once, in the middle of a word. */
        fun hush()
        /** Nothing more for now. Only when it is [idle]. */
        fun rest()
        /** Contacts, who may have waited, need not any longer. */
        fun free()
    }

    private val turns = GroupTurns()

    /**
     * One that comes while it is still being said or filmed. [note] stands in for the one that is not here yet, or not all of it, and is
     * never put into the book. Once that is here this one goes, and what is in line or played is that note, like any other.
     */
    private class Early(var note: Note) {
        val pieces = ArrayList<ByteArray>()
        /** How many of them the loudspeaker was given. */
        var given = 0
        /** Nothing more comes this way. */
        var ended = false
        /** And that was all of it. */
        var whole = false
        /** Its turn is over, and this is what becomes of its note. */
        var then: Then? = null
        /** The note is here already, posted at that time, but this has yet to be over. */
        var postedAt: Long? = null

        fun over(then: Then) { this.then = then; pieces.clear() }
    }
    private enum class Then {
        HEARD,
        /** It broke off. The rest is played as soon as it is here, and of a video all of it. */
        GO_ON,
        /** Nobody heard it, and that is no message coming in. */
        QUIET,
        /** Nobody heard it, and that was not meant. */
        NEWS,
    }
    private val early = LinkedHashMap<String, Early>()
    /** Of those in line that broke off before: the first packet that is still to be heard. */
    private val goOn = HashMap<String, Int>()

    /** Since when a group that has something in line is not to be heard aloud. */
    private val silentSince = HashMap<String, Long>()

    private val _playing = MutableStateFlow<Note?>(null)
    /** The one whose turn it is, also while it is held back. */
    val playing: StateFlow<Note?> = _playing.asStateFlow()
    /** It is being seen to whether one may begin. */
    @Volatile private var taking = false

    private val _awake = MutableStateFlow(false)
    /** Something waits or plays, and [look] has to be asked now and then. */
    val awake: StateFlow<Boolean> = _awake.asStateFlow()

    private val _unplayed = MutableStateFlow<Set<String>>(emptySet())
    /** Those that will not be played by themselves, or were cut off by no one here, and are new. */
    val unplayed: StateFlow<Set<String>> = _unplayed.asStateFlow()

    private val _byItself = MutableStateFlow<Set<String>>(emptySet())
    /** Those that play by themselves: the one being played, and those in line. */
    val byItself: StateFlow<Set<String>> = _byItself.asStateFlow()
    private fun tell() {
        goOn.keys.retainAll(turns.inLine)
        _byItself.value = turns.inLine.toHashSet().apply {
            turns.playing?.let(::add)
            // Neither may they be counted for the moment between being all here and being told of.
            for ((id, one) in early) if (one.then == Then.HEARD || one.then == Then.GO_ON) add(id)
        }
    }

    /** Whether the red number counts [note]: not while it plays by itself or is about to, nor before all of it is here, or the number would go up and down with everything that is said. */
    fun counts(note: Note): Boolean = note.waiting && !(
        note.plays && (!note.whole || note.id in _byItself.value) && records.value.group(note.contactId)?.state == GroupRecord.State.IN
    )

    /** Nothing of a group is in the loudspeaker, or about to be. */
    val quiet: Boolean get() = !taking && _playing.value == null && out.idle

    /** Whether speech from contacts has to be held back. Never in the middle of it: [sounding] says that it can be heard at this moment. */
    fun contactsWait(sounding: Boolean): Boolean = !sounding && !quiet

    /** Whether the coming of [note] is to be told by the sound of a message. Of what plays by itself it is not, nor before that is known. */
    fun announced(note: Note): Boolean = !note.plays || note.id in _unplayed.value

    /** All of [note] is here, with its place in the group, for the first time. [postedAgoMs]: by the host's word, whatever this phone's clock says. */
    @Synchronized fun came(note: Note, postedAgoMs: Long) {
        if (note.mine || !note.plays) return
        val one = early[note.id]
        when {
            one?.then != null -> becomes(one, note, postedAgoMs)
            one != null && _playing.value?.id == note.id -> joins(one, note, postedAgoMs)
            one != null && note.id in turns.inLine -> { early -= note.id; turns.placed(note.id, note.seq, note.durationMs) }
            else -> { early -= note.id; lineUp(note, postedAgoMs) }
        }
        tell()
    }

    private fun lineUp(note: Note, postedAgoMs: Long) {
        val group = note.contactId
        if (stays(note.id) && turns.add(note.id, group, note.seq, postedAgoMs, aloud(group), elapsedMs(), note.author, note.durationMs)) _awake.value = true else isNew(note.id)
    }

    /** All of it is here while its beginning is still played: the loudspeaker gets the rest, if it still takes it. */
    private fun joins(one: Early, note: Note, postedAgoMs: Long) {
        _playing.value = note
        val rest = notes.audio(note.id).drop(one.given)
        if (if (one.ended) rest.isEmpty() else out.more(rest)) {
            if (!one.ended) out.end(whole = true)
            early -= note.id
        } else {
            one.note = note
            one.postedAt = elapsedMs() - postedAgoMs
        }
    }

    /** All of it is here, and its turn was over before that. */
    private fun becomes(one: Early, note: Note, postedAgoMs: Long) {
        early -= note.id
        when {
            one.then == Then.HEARD || one.then == Then.GO_ON && note.count <= one.given -> { notes.heard(note.id); notes.finished(note.id) }
            one.then == Then.GO_ON -> { goOn[note.id] = (one.given - BACK).coerceAtLeast(0); lineUp(note, postedAgoMs) }
            one.then == Then.NEWS -> isNew(note.id)
        }
    }

    // ---- while it is still being said ----

    /** The host has begun to pass on what somebody else says or films. [standIn] says what is known of it, with the id that its note will have. */
    @Synchronized fun begun(standIn: Note) {
        val playing = _playing.value?.id
        if (standIn.id == playing) return
        // All of them are held in memory, and as long as something else is heard there could be any number.
        early.values.filter { it.then == null && it.note.id != playing }.dropLast(MOST_WAITING - 1).forEach { passed(it.note.id) }
        early.values.filter { it.then != null }.dropLast(MOST_REMEMBERED - 1).forEach { early -= it.note.id }
        early[standIn.id] = Early(standIn)
    }

    /** Some more of it, the first of them being number [from], whichever way they came. */
    @Synchronized fun more(id: String, from: Int, pieces: List<ByteArray>) {
        val one = early[id]?.takeIf { it.then == null && !it.ended && from <= it.pieces.size } ?: return
        val new = pieces.drop(one.pieces.size - from)
        if (new.isEmpty()) return
        one.pieces += new
        if (_playing.value?.id == id) { if (out.more(new)) one.given = one.pieces.size }
        // Only now, or one of which nothing comes would keep the others waiting.
        else if (id !in turns.inLine) {
            val group = one.note.contactId
            if (stays(id) && turns.add(id, group, GroupTurns.NO_PLACE, 0, aloud(group), elapsedMs(), one.note.author)) _awake.value = true else early -= id
            tell()
        }
    }

    /** Nothing more of it comes before its note does. */
    @Synchronized fun over(id: String, how: House.End) {
        if (how == House.End.GONE) return burned(id)
        val one = early[id]?.takeIf { it.then == null && !it.ended } ?: return
        one.ended = true
        one.whole = how == House.End.WHOLE
        if (one.whole) one.note = one.note.copy(total = one.pieces.size)
        when {
            _playing.value?.id == id -> { _playing.value = one.note; out.end(one.whole) }
            one.whole -> turns.placed(id, GroupTurns.NO_PLACE, if (one.note.video) 0 else one.pieces.size * Quality.PACKET_MS.toLong())
            // Nobody has heard the beginning, so it can wait for the rest.
            else -> { passed(id); tell() }
        }
    }

    /** The line to the host of [groupId] has gone, or there is another. What was coming over it comes no further before its note. */
    @Synchronized fun lineLost(groupId: String) = early.values.filter { it.note.contactId == groupId }.forEach { over(it.note.id, House.End.CUT) }

    /** Asks [look] for as long as there is a reason to. */
    suspend fun run(everyMs: Long = LOOK_MS): Nothing {
        awake.collectLatest { while (it) { look(); delay(everyMs) } }
        error("A StateFlow has no end")
    }

    /** Sees whether the next may begin, and whether what is played or in line still should be. */
    @Synchronized fun look() {
        _playing.value?.let {
            if (!stays(it.id)) silence()
            // It was there the last time as well, so nobody is about to say that it is over.
            else if (out.idle && lost) over(it.id, whole = false, audible = false)
            else lost = out.idle
        }
        next()
        if (_playing.value == null && turns.inLine.isEmpty() && out.idle) { silentSince.clear(); out.rest(); _awake.value = false }
        tell()
    }
    /** The one that is played has gone from the loudspeaker without a word. */
    private var lost = false
    /** What was stopped is still in the loudspeaker. The next would bring out the last of it. */
    private var closing = false

    private fun next() {
        try {
            turns.inLine.filter { !stays(it) }.forEach { turns.over(it); early -= it }
            leaveTheSilent()
            val before = turns.inLine
            // Whose turn is next is not to be heard just now, and that may be for a moment only.
            val notNow = before.firstOrNull()?.let { groupOf(it) in silentSince } == true
            if (out.idle) closing = false
            val held = _playing.value != null || closing || notNow
            var goesFirst = if (held) Waits() else waits()
            // From here on contacts hold back, and only then is it seen for good whether one is speaking: otherwise both could begin at once.
            if (!held && !goesFirst.any && before.isNotEmpty()) { taking = true; goesFirst = waits() }
            val next = turns.next(elapsedMs(), goesFirst.inCall, goesFirst.micOpen, goesFirst.keptPlaying, held || goesFirst.contactSpeaking)
            (before - turns.inLine.toSet()).forEach { if (it != next) passed(it) }
            next?.let(::begin)
        } catch (e: Exception) {
            // Contacts are not to wait for something that never ends.
            log("Group voices: ${e.javaClass.simpleName}")
            silence()
        } finally {
            if (taking) { taking = false; if (_playing.value == null) out.free() }
        }
    }

    private fun begin(id: String) {
        val one = early[id]
        val note = one?.note ?: notes.of(id)
        val packets = one?.pieces?.toList() ?: if (note == null) emptyList() else notes.audio(id)
        if (note == null || packets.isEmpty() || packets.size < note.count) return passed(id)
        lost = false
        _playing.value = note
        one?.given = packets.size
        if (out.begin(note, packets.drop(goOn.remove(id) ?: 0), open = one?.ended == false)) return
        _playing.value = null
        passed(id)
    }

    /** It will not be played by itself. Of one whose note is not here yet that is seen anew once it is. */
    private fun passed(id: String) {
        turns.over(id)
        if (early.remove(id) == null) isNew(id)
    }

    /** [id] has come to its end, [whole] or not, and [audible] says whether anybody could have heard it. A video that was stopped here is told as one nobody heard, for that is no news. The loudspeaker says so itself, so it is not told to [Loud.rest] here. */
    @Synchronized fun over(id: String, whole: Boolean, audible: Boolean) {
        if (_playing.value?.id != id) return
        val one = early[id]
        // Only now, so that one that is cut off, even by the end of the app, is as new as it was.
        if (one == null) { if (whole && audible) { notes.heard(id); notes.finished(id) } else if (!whole) isNew(id) }
        turns.over(id)
        _playing.value = null
        if (one != null) {
            val video = one.note.video
            one.over(
                when {
                    !audible && (whole || !video) -> Then.QUIET
                    // As if it had not begun, or whoever was shown it live would end up with less than the others.
                    !whole && video && !one.whole -> { one.given = 0; Then.GO_ON }
                    // It could not be played.
                    !whole && one.ended -> Then.NEWS
                    video || one.whole -> Then.HEARD
                    else -> Then.GO_ON
                },
            )
            one.postedAt?.let { becomes(one, one.note, elapsedMs() - it) }
        }
        next()
        tell()
    }

    /** Somebody here wants quiet, from the groups that [which] says or from all. What is in line stays unheard as well, and that is no message coming in. */
    @Synchronized fun hush(which: (groupId: String) -> Boolean = { true }) {
        if (_playing.value?.let { which(it.contactId) } == true) silence()
        for (id in turns.inLine) early[id]?.takeIf { which(it.note.contactId) }?.over(Then.QUIET)
        turns.hush(which)
        tell()
    }

    /** Only the one that is being played: something goes before it. The others keep their turn. */
    @Synchronized fun cut() { silence(); tell() }

    /** Burned here, or before there was a note of it. */
    @Synchronized fun burned(id: String) {
        if (_playing.value?.id == id) silence()
        turns.over(id)
        early -= id
        tell()
    }

    private fun silence() {
        val id = _playing.value?.id ?: return
        out.hush()
        closing = true
        turns.over(id)
        _playing.value = null
        early[id]?.let { if (it.postedAt == null) it.over(Then.QUIET) else early -= id }
    }

    /** Whether it is there and new, in a group that goes on and is not muted. */
    private fun stays(id: String): Boolean {
        val one = early[id]?.note
        val here = notes.of(id)
        // Of one that is still being said there may be nothing in the book, or only a part.
        if (if (one == null) here?.waiting != true else here != null && (here.heard || here.burned)) return false
        val note = one ?: here ?: return false
        return records.value.group(note.contactId)?.let { it.state == GroupRecord.State.IN && !it.muted } == true
    }

    /** With the phone on silent and the app gone from the screen nothing more begins. Not at once, for one screen of the app may have made way for another. */
    private fun leaveTheSilent() {
        val now = elapsedMs()
        val line = turns.inLine.groupBy { groupOf(it).orEmpty() }
        silentSince.keys.retainAll(line.keys)
        for ((group, ids) in line) when {
            aloud(group) -> silentSince.remove(group)
            now - silentSince.getOrPut(group) { now } >= GAP_MS -> ids.forEach(::passed)
        }
    }

    private fun groupOf(id: String) = (early[id]?.note ?: notes.of(id))?.contactId

    private fun isNew(id: String) = _unplayed.update { all -> (all + id).filterTo(HashSet()) { notes.of(it)?.waiting == true } }

    private companion object {
        /** Nothing tells when a call is over. */
        const val LOOK_MS = 200L
        const val GAP_MS = 1_000L
        /** What broke off goes on from a second before that. */
        const val BACK = 1_000 / Quality.PACKET_MS + 1
        /** Of those that come while they are said, and that nothing is heard of yet. */
        const val MOST_WAITING = 2
        /** Of those that were over before their note was here. */
        const val MOST_REMEMBERED = 20
    }
}

/**
 * When a message that has come in can be told by its sound: as soon as nothing is [busy] and there is no call, and within [lateMs]
 * or not at all. The time in which voices from groups play by themselves, [fromGroups], does not count. They may be many, one
 * straight after the other, and nobody could be told of anything else.
 */
internal class Moment(
    lateMs: Long,
    private val busy: StateFlow<Boolean>,
    /** Then it is [busy] as well. */
    private val fromGroups: StateFlow<Boolean>,
    private val inCall: () -> Boolean,
    /** Never goes back. */
    private val elapsedMs: () -> Long,
) {
    private var late = elapsedMs() + lateMs

    /** Waits for it. False: it is too late. May be asked again if the sound was broken off. */
    suspend fun comes(): Boolean {
        while (true) {
            val from = elapsedMs()
            fromGroups.first { !it }
            late += elapsedMs() - from
            val free = withTimeoutOrNull(late - elapsedMs()) { isFree() } ?: return false
            if (free) return true
        }
    }

    /** False as soon as one from a group plays. */
    private suspend fun isFree(): Boolean {
        val change = joined(busy, fromGroups) { !busy.value || fromGroups.value }
        while (true) {
            change.first { it }
            if (fromGroups.value) return false
            // Nothing says when a call is over, on older phones.
            if (!inCall()) return true
            delay(500)
        }
    }
}
