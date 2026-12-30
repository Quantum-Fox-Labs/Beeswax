package dev.quantumfox.walkie.core

/**
 * The photos that lie over the top of one talk window, one after the other, because they came in while it was open. Each
 * goes by itself once it is no longer new: put away there, opened in the list below, or burned by whoever sent it.
 * [kept] and [gone]: of the same window, before the screen was made anew.
 */
class PhotoPile(kept: Collection<String> = emptyList(), gone: Int = 0, private val wallMs: () -> Long) {
    /** The new ones there were at the last look. Null before the first: what is there by then was there before the window. */
    private var before: Set<String>? = null
    private val pile = HashSet(kept)
    val ids: List<String> get() = pile.toList()

    /** How many were put away since the pile was last empty. */
    var gone = gone
        private set

    /** [notes]: all there are with that person or group. Answers with the pile, oldest first. One that comes while they are [muted] never gets there. */
    fun look(notes: List<Note>, muted: Boolean): List<Note> {
        val new = notes.filter { it.photo && it.waiting }
        val was = before
        val now = new.mapTo(HashSet()) { it.id }
        before = now
        pile.retainAll(now)
        if (pile.isEmpty()) gone = 0
        if (was != null && !muted) for (one in new) if (one.id !in was && pile.size < MOST && wallMs() - (if (one.postedAt != 0L) one.postedAt else one.at) < LATE_MS) pile += one.id
        return new.filter { it.id in pile }
    }

    fun away(id: String) { if (pile.remove(id)) gone++ }

    companion object {
        const val MOST = 9
        /** After an absence everything comes at once, and none of that is to pop up. */
        const val LATE_MS = 2 * 60_000L
    }
}
