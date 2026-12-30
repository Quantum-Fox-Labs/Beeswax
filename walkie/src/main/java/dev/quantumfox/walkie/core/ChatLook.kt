package dev.quantumfox.walkie.core

// What a conversation shows at one moment, and where its list goes for it. With a contact nobody speaks there and
// nothing glows, so it is the notes alone.

/** One bubble: a [note], or somebody who speaks. */
class ChatRow(val note: Note? = null, val talker: Talker? = null) {
    override fun toString() = "ChatRow" // never a name
}

/** Its bubbles are in [rows]: [notes], and one for each of [talkers], whoever began first in front. */
data class ChatLook(
    val notes: List<Note> = emptyList(),
    /** All of these glow. */
    val talkers: List<Talker> = emptyList(),
    /** And of [notes] these voices. */
    val glowing: Set<String> = emptySet(),
) {
    /**
     * From the top. Whoever speaks is under the last of the notes. Only what this phone's owner has said since then, and has to
     * wait for them, is further down: there it stays when their voice takes the place of their bubble.
     */
    val rows: List<ChatRow> = buildList {
        val left = talkers.toMutableList()
        for (note in notes) {
            repeat(if (left.isEmpty()) 0 else left.indexOfLast { note.id in it.goesBefore } + 1) { add(ChatRow(talker = left.removeAt(0))) }
            add(ChatRow(note))
        }
        left.forEach { add(ChatRow(talker = it)) }
    }
    val size get() = rows.size

    override fun toString() = "ChatLook" // never a name
}

/**
 * One conversation, looked at again and again. Whoever speaks has a bubble that glows. It turns into that of their voice, which
 * glows for as long as it is heard. There are never both, and between the two there is light as well: see [handed].
 *
 * It is told the time, by a clock that never goes back. For one thread.
 */
class ChatWatch {
    var look = ChatLook()
        private set

    /**
     * What goes on glowing for now without being heard. What somebody said whose bubble was there a moment ago, for it is likely to be
     * played: that is reckoned anew once it is [whole]. And what has just been played, until it is known whether it is still new.
     */
    private class Handed(var until: Long, var whole: Boolean)
    private val handed = HashMap<String, Handed>()
    private var sounded: String? = null

    /** Since when a voice is held back that is here although its author is said to be still speaking. Which of the two is out of date is known in a moment. */
    private val unclear = HashMap<String, Long>()

    /** When to look again if nothing changes. */
    val nextAt: Long? get() = (handed.values.map { it.until } + unclear.values.map { it + UNCLEAR_MS }).minOrNull()

    /** [talkers] has to be asked for before [notes]: whoever is not in it any more has what they said in there. [heard]: the note that can be heard at this moment, if it is one of these. */
    fun see(notes: List<Note>, talkers: List<Talker>, heard: String?, now: Long): ChatLook {
        val here = withoutUnclear(notes, talkers, now)
        if (look.talkers.isNotEmpty()) {
            val there = look.notes.mapTo(HashSet()) { it.id }
            for (note in here) if (note.waiting && note.id !in there && look.talkers.any { note.isOf(it.number) }) handed[note.id] = Handed(now + COMING_MS, whole = false)
        }
        val sounds = here.firstOrNull { it.id == heard && it.kind == Kind.VOICE }?.id
        sounded?.let { if (it != sounds) handed[it] = Handed(now + UNCLEAR_MS, whole = true) }
        sounded = sounds
        handed.entries.removeAll { (id, it) ->
            val note = here.firstOrNull { note -> note.id == id }
            if (note?.whole == true && !it.whole) { it.whole = true; it.until = now + SOON_MS }
            note?.waiting != true || id == heard || now >= it.until
        }
        look = ChatLook(here, talkers.notYetIn(here), if (sounds == null) handed.keys.toSet() else handed.keys + sounds)
        return look
    }

    private fun withoutUnclear(notes: List<Note>, talkers: List<Talker>, now: Long): List<Note> {
        val speaking = talkers.filter { it.speaking }
        if (speaking.isEmpty()) { unclear.clear(); return notes }
        val there = look.notes.mapTo(HashSet()) { it.id }
        val may = notes.filter { note -> note.id !in there && speaking.any { it.isNew(note) } }.mapTo(HashSet()) { it.id }
        unclear.keys.retainAll(may)
        may.forEach { unclear.putIfAbsent(it, now) }
        unclear.values.removeAll { now - it >= UNCLEAR_MS }
        return if (unclear.isEmpty()) notes else notes.filter { it.id !in unclear }
    }

    internal companion object {
        /** From a voice being all here to its being heard, if it is played by itself. */
        const val SOON_MS = 1_000L
        /** For the rest of it to come. After that it is a voice like any other that is not all here. */
        const val COMING_MS = 15_000L
        const val UNCLEAR_MS = 200L
    }
}

/** Where a list goes: to the note [to], or else to its end. */
data class Go(val to: String? = null)

/** When the list of a conversation goes somewhere by itself. */
class ChatScroll {
    private var opened = false
    private var wanted = true

    /** What was just sent is wanted on the screen, wherever the list is. */
    fun sent() { wanted = true }

    /**
     * Null: it stays where it is. [atEnd]: the last of it could be seen until now. [picking]: messages are being chosen in a group, and
     * nothing is to move from under the finger.
     */
    fun after(before: ChatLook, now: ChatLook, atEnd: Boolean, picking: Boolean = false): Go? {
        val more = now.notes.lastOrNull()?.id != before.notes.lastOrNull()?.id
        val first = !opened && now.size > 0
        if (first || more && wanted) {
            wanted = false
            // Opened, it begins at the first that has not been read or heard.
            val new = if (opened) null else now.notes.firstOrNull { it.waiting }
            opened = true
            return Go(new?.id)
        }
        val begun = now.talkers.any { one -> before.talkers.none { it.number == one.number } }
        return if ((more || begun) && atEnd && !picking) Go() else null
    }
}

/** Whoever has begun to speak since the last time, to be said to somebody who cannot see it. Each once. */
class Begun {
    private var before = emptySet<Int>()

    fun of(talkers: List<Talker>): List<Talker> {
        val now = talkers.filter { it.speaking }
        return now.filter { it.number !in before }.also { before = now.mapTo(HashSet()) { it.number } }
    }
}
