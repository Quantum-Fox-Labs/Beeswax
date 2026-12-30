package dev.quantumfox.walkie.core

/**
 * On a member's phone: what the host has passed on of voices and videos while they were still being said or filmed. It is held here, in memory
 * only, until the note is offered, and is then the beginning of that. One for each host, whichever line it comes by.
 *
 * The host may be a stranger, so it is little that is held, and not for long. Used on the engine's thread only.
 */
internal class Ahead(private val elapsedMs: () -> Long) {
    class Held(val id: String, val kind: Kind, internal val since: Long) { val pieces = ArrayList<ByteArray>() }

    private val all = ArrayList<Held>()

    /** The one that still comes in. There is only ever one. */
    var open: Held? = null
        private set

    /** Whether [open] comes in over the line there is now. */
    val comes get() = open != null && here
    private var here = false

    fun of(id: String): Held? { tidy(); return all.firstOrNull { it.id == id } }

    fun begin(id: String, kind: Kind) {
        tidy()
        while (all.size >= MOST) all.removeAt(0)
        open = Held(id, kind, elapsedMs()).also { all += it }
        here = true
    }

    /** Answers with those that were taken: none if some are missing before them, for those come only with the note. */
    fun more(id: String, from: Int, pieces: List<ByteArray>): List<ByteArray> {
        tidy()
        val held = open?.takeIf { it.id == id && it.pieces.size == from } ?: return emptyList()
        here = true
        return pieces.take(NoteBook.MOST - from).also { held.pieces += it }
    }

    /** No more of it comes this way. */
    fun shut(id: String): Held? = open?.takeIf { it.id == id }?.also { open = null }

    fun lineLost() { here = false }

    fun forget(id: String) { all.removeAll { it.id == id }; shut(id) }
    fun clear() { all.clear(); open = null }

    fun tidy() { elapsedMs().let { now -> all.removeAll { now - it.since >= HOLD_MS } }; if (open !in all) open = null }

    private companion object {
        const val MOST = 2
        const val HOLD_MS = 5 * 60_000L
    }
}
