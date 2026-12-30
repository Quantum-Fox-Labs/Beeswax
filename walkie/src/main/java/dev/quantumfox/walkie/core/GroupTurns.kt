package dev.quantumfox.walkie.core

/**
 * On every phone: which speech from a group comes out of the loudspeaker next. One loudspeaker, so
 * one of these for all groups together. A video that is seen by itself is speech like any other.
 *
 * Nothing is lost by waiting, also of speech that is still being said: it is held here from its beginning. It lets
 * everything else go first: a call, one's own microphone, something kept that is being played, and
 * a contact who is speaking, whose words come as they are spoken. One at a time is given out by
 * [next], so that a contact never has to wait for more than the one being played.
 *
 * What does not get its turn stays as it is, new and not heard. It holds ids only, and is told the
 * time, by a clock that never goes back. For one thread at a time.
 */
class GroupTurns {

    private class Turn(val id: String, val group: String, var seq: Long, val since: Long, val author: Int, var lengthMs: Long)

    private val line = ArrayList<Turn>()
    private var current: Turn? = null

    /** The one that was given out, until [over]. */
    val playing: String? get() = current?.id
    /** Those that wait, the next in front. */
    val inLine: List<String> get() = line.map { it.id }

    /**
     * Speech has arrived, all of it. Answers whether it is in line to be played.
     *
     * @param seq its number in the group, by which every phone plays; a later one that got here
     *   first and has not begun yet lets it go before. [NO_PLACE] if it has none yet, see [placed].
     * @param postedAgoMs since the host posted it, and not since it was spoken: it may have waited
     *   long for its turn there, and that is no fault of its own.
     * @param aloud what [heardAloud] says of the group.
     * @param author their number in the group. No more of one person's is in line than [MOST_OF_ONE_MS], or by going on
     *   they could keep everybody else's waiting until it is too late for it.
     */
    fun add(id: String, group: String, seq: Long, postedAgoMs: Long, aloud: Boolean, now: Long, author: Int = 0, lengthMs: Long = 0): Boolean {
        if (current?.id == id || line.any { it.id == id }) return true
        if (!aloud || postedAgoMs >= FRESH_MS) return false
        if (lengthMs + line.sumOf { if (it.group == group && it.author == author) it.lengthMs else 0 } > MOST_OF_ONE_MS) return false
        val before = line.indexOfFirst { it.group == group && it.seq > seq }
        line.add(if (before < 0) line.size else before, Turn(id, group, seq, now, author, lengthMs))
        return true
    }

    /** Now it is known what its number is, or how long it is. */
    fun placed(id: String, seq: Long, lengthMs: Long) {
        val at = line.indexOfFirst { it.id == id }
        if (at < 0) return
        val turn = line.removeAt(at)
        turn.seq = seq
        turn.lengthMs = lengthMs
        val before = line.indexOfFirst { it.group == turn.group && it.seq > seq }
        line.add(if (before in 0 until at) before else at, turn)
    }

    /**
     * The one to play now, or null. Ask again when something was added, when one is [over], and
     * when any of what it waits for has changed. Whoever takes one has to say when it is [over].
     */
    fun next(now: Long, inCall: Boolean, micOpen: Boolean, keptPlaying: Boolean, contactSpeaking: Boolean): String? {
        line.removeAll { now - it.since >= PATIENCE_MS }
        if (current != null || inCall || micOpen || keptPlaying || contactSpeaking) return null
        current = line.removeFirstOrNull()
        return playing
    }

    /** It was played, or cut off, or could not be played; or it was burned, its turn or not. */
    fun over(id: String) {
        if (current?.id == id) current = null
        line.removeAll { it.id == id }
    }

    /** Quiet, from the groups that [which] says, or from all. The one being played is over too. */
    fun hush(which: (group: String) -> Boolean = { true }) {
        if (current?.let { which(it.group) } == true) current = null
        line.removeAll { which(it.group) }
    }

    companion object {
        /** Whatever has a place goes before it. */
        const val NO_PLACE = Long.MAX_VALUE
        /** Posted longer ago than this, it is no longer talk but a message. */
        const val FRESH_MS = 2 * 60_000L
        /** What has not been reached after this long in line is not played by itself any more. */
        const val PATIENCE_MS = 5 * 60_000L
        /** With the one that is played, a minute, that is [PATIENCE_MS]. */
        const val MOST_OF_ONE_MS = 4 * 60_000L
    }
}
