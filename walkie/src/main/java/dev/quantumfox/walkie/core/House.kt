package dev.quantumfox.walkie.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi

/**
 * Whoever decides about groups, for a [WalkieEngine] that keeps their lines. The engine carries
 * notes: from one of the others to the host, and from there to whoever it is owed to. Who that is,
 * in what order, and who is in a group at all, is decided here.
 *
 * Everything but [seat] is called on the engine's one thread, one after the other, between [opened]
 * and the engine's end, and must neither wait nor block it. From there the engine may be asked back at once:
 * [WalkieEngine.begin], [WalkieEngine.say] and the others beside them. What this throws closes the
 * one line it is about.
 *
 * A link is given as the engine has it, with the group and the number that [GroupBook] wrote into it.
 * On the phone of one who has joined, the id of the link is that of the group.
 */
interface House {
    /** [number]: this phone's own, 0 until the host has said it. [quality]: how its owner's voice goes out there. */
    class Seat(val hosting: Boolean, val number: Int, val quality: Quality = Quality.STANDARD)

    /**
     * Whether something can be said in that group from this phone: it is one's own, or one is in it, also if
     * the host has yet to be reached. From any thread, and at any time, also from inside the calls below.
     */
    fun seat(groupId: String): Seat?

    /** The groups whose picture may be on this phone. Asked once, when what is kept is opened. */
    fun pictured(): Set<String> = emptySet()

    /** The links and notes are here, and no line has begun. After each start; whatever was under way before is not. */
    fun opened()

    /** Every half minute. */
    fun tidy()

    /**
     * There is a line. If it takes the place of another, that has not been said to have gone. Answers with
     * what is to be said first. No notes go over it before [WalkieEngine.begin].
     */
    fun lineUp(link: Contact): Frame?
    fun lineDown(link: Contact)

    /**
     * About the group and not a note: GROUP_HELLO and PICTURE_WANT on the host's phone; GROUP_IS, GROUP_TALKING, GROUP_OUT, PICTURE_IS
     * and PICTURE_PART on the others'; GROUP_ASK and BURNED on both. As it came, so it may not make sense, and may come before the greeting.
     */
    fun frame(link: Contact, frame: Frame)

    /** They have answered [WalkieEngine.ask], and everything they had said before that has been here first. */
    fun answered(link: Contact, number: Long) = Unit

    /** BURN has come: they leave the group, or, on their phone, its messages are to go. The engine has done nothing about it, nor answered. */
    fun left(link: Contact)

    /** On the host's phone: somebody has begun to speak, or to film what can be seen as it comes. [Note.contactId] is their link, or the group for the host. */
    fun started(note: Note)
    /** Some more of it has come. Also if it is not, or no longer, waited for. */
    fun packet(noteId: String)
    /** It comes no further for now, or was not meant. It may still be [whole] later. */
    fun stopped(noteId: String)

    /**
     * On the host's phone: one that is to be posted, of any kind; [Note.contactId] is as for [started]. Those of others are
     * on the disk, and their author knows. Of the host's own that is only certain once [NoteBook.post] says so.
     * On the others' phones: one that has been posted has come. Each is told once after [opened].
     */
    fun whole(note: Note)

    /** On the others' phones: the host offers one of somebody else's, and says how long ago it was posted. It may be here already, or a part of it, or come later. */
    fun offered(noteId: String, postedAgoMs: Long) = Unit

    // What the host passes on while it is still being said or filmed. There is no note of it, or not all of one. On the host's phone it is told
    // of what the others say as well, for that is heard there in the same way: see [WalkieEngine.air].

    /** [note] is not in the book, and only says what is known. Answers whether it is from somebody else who is there. If not, nothing more is said of it. */
    fun aheadBegun(note: Note): Boolean = false
    /** Some more, without a gap from [from] on. Told as well of what comes with a note, whether or not any of it came before. */
    fun ahead(noteId: String, from: Int, pieces: List<ByteArray>) = Unit
    fun aheadOver(noteId: String, how: End) = Unit
    enum class End {
        WHOLE,
        /** No more for now. All of it may come later. */
        CUT,
        /** It is not to be heard. */
        GONE,
    }

    /**
     * On the host's phone: this one is to go from everybody's phone. [by] is its author, or null for the host. One that has
     * not been posted has nobody to be told. Answers whether that is certain, so that they may be told that it is done.
     */
    fun burnAsked(note: Note, by: Contact?): Boolean
}

/**
 * What contacts say about groups, on the thread of the engine that keeps the contacts, which must
 * not be kept waiting: see [GroupInvites]. What there is to say goes back through [WalkieEngine.tellPair].
 */
interface Aside {
    /** Whether that contact's version knows of groups. Said once on every new line, by those that say it at all. */
    fun canGroups(contactId: String, yes: Boolean)
    /** GROUP_INVITE or GROUP_REPLY, as it came. */
    fun frame(contactId: String, frame: Frame)
    object None : Aside {
        override fun canGroups(contactId: String, yes: Boolean) = Unit
        override fun frame(contactId: String, frame: Frame) = Unit
    }
}

/**
 * How much of the host's phone one of a group may use, for what they send costs it that and nine times
 * as much again. Only what is new counts: one that was cut off can always be finished. And [ofHost], how much
 * of another's phone the host may use, who may be a stranger: far more, for after an absence it all comes at once.
 *
 * Nothing is lost by any of these: what is too much is answered with "not now". All is counted anew when this phone starts again.
 */
internal class Allowance(private val mostADay: Long = MOST_A_DAY, private val ofHost: Boolean = false, private val nowMs: () -> Long) {
    private val lately = ArrayDeque<Long>()
    private var dayAt = nowMs()
    private var bytes = 0L
    private var notes = 0
    private var reopened = 0
    /** How far each note has been sent to them, on whichever line. */
    private val sent = HashMap<String, Int>()
    /** How often today they were sent what they had been sent before. */
    private var again = 0
    /** Of each note, up to [end] what goes again has been counted, as long as it goes on from [next]: where the last of it ended. */
    private class Counted(val end: Int) { var next: Int? = null }
    private val counted = HashMap<String, Counted>()

    /** With so many of theirs [unfinished]. */
    fun mayBegin(unfinished: Int): Boolean {
        val now = nowMs()
        while (lately.isNotEmpty() && now - lately.first() >= MINUTE_MS) lately.removeFirst()
        newDay()
        return if (ofHost) unfinished < NoteBook.MOST_UNFINISHED && lately.size < HOST_A_MINUTE && notes < HOST_NOTES_A_DAY && bytes < HOST_A_DAY
        else unfinished < MOST_UNFINISHED && lately.size < MOST_A_MINUTE && notes < MOST_NOTES_A_DAY && bytes < mostADay
    }
    fun begun() { lately += nowMs(); notes++ }
    fun came(size: Int) { bytes += size }

    /** Whether one of theirs may once more be read back from the disk to go on with it. That costs all there is of it, however little comes. */
    fun mayReopen(): Boolean {
        newDay()
        return (reopened < MOST_REOPENED).also { if (it) reopened++ }
    }

    /**
     * The other way: whether they may have the next few pieces of [id], from there on. What they were sent
     * before may have been lost with the line, but nobody loses the same again and again. All that can be lost
     * at once counts once, if it goes on from there without a gap.
     */
    fun maySend(id: String, from: Int): Boolean {
        newDay()
        if (from >= (sent[id] ?: 0) || counted[id].let { it != null && from == it.next && from < it.end }) return true
        return (again < MOST_AGAIN).also { if (it) { again++; counted[id] = Counted(from + AT_ONCE) } }
    }
    fun sent(id: String, until: Int) {
        if (until > (sent[id] ?: 0)) sent[id] = until
        counted[id]?.next = until
    }
    /** Nothing of it has been sent to them. */
    fun none(id: String): Boolean = id !in sent
    fun done(id: String) { sent -= id; counted -= id }

    private fun newDay() { nowMs().let { if (it - dayAt >= DAY_MS) { dayAt = it; bytes = 0; notes = 0; reopened = 0; again = 0 } } }

    companion object {
        const val MOST_UNFINISHED = 8
        const val MOST_A_MINUTE = 20
        const val MOST_A_DAY = 300L * 1024 * 1024
        /** More than anybody says, and few enough for a phone to keep. */
        const val MOST_NOTES_A_DAY = 500
        const val HOST_A_MINUTE = 200
        const val HOST_A_DAY = 1024L * 1024 * 1024
        const val HOST_NOTES_A_DAY = 5_000
        /** Four of them are held open, so it takes a new line, or somebody who does it on purpose. */
        const val MOST_REOPENED = 300
        /** Of [AT_ONCE] at most, so that is some sixty megabytes. */
        const val MOST_AGAIN = 300
        /** Pieces that can be on their way on one line; see [Pace.MOST]. */
        const val AT_ONCE = Pace.MOST / NoteBook.PIECE
        private const val MINUTE_MS = 60_000L
        private const val DAY_MS = 24 * 60 * MINUTE_MS
    }
}

/** The engine for groups: many lines, most of them quiet, so each costs as little as it can. */
@OptIn(ExperimentalCoroutinesApi::class)
fun groupEngine(
    net: OnionNet, links: ContactStore, notes: NoteStore, pictures: PictureStore, house: House,
    wallMs: () -> Long, elapsedMs: () -> Long, burnAfterMs: () -> Long, inUse: (String) -> Boolean, yieldTo: () -> Boolean, log: (String) -> Unit,
    elsewhere: () -> List<Long> = { emptyList() },
) = WalkieEngine(
    net, links, notes, VoiceSink.None, pictures, wallMs, elapsedMs,
    pingEveryMs = 20_000, deadAfterMs = 70_000, newBackoff = { Backoff(mostMs = 5 * 60_000) },
    burnAfterMs = burnAfterMs, inUse = inUse,
    // Each open line holds a thread, and another while somebody slow is sent something.
    io = Dispatchers.IO.limitedParallelism(100), doors = 24, tellForMs = GroupBook.TELL_FOR_MS,
    house = house, yieldTo = yieldTo, fileMost = GROUP_FILE_MOST, spreadMs = 10_000, log = log, elsewhere = elsewhere,
)

/** It is sent once for each of the others. */
const val GROUP_FILE_MOST = 3 * 1024 * 1024
