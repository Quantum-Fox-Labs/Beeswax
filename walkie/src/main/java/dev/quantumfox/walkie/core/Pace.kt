package dev.quantumfox.walkie.core

/**
 * What has gone out over one line in pieces and has yet to be answered, and how much that may be.
 *
 * Every lot of pieces asks how much of the note is there, and the answers come in the order of the lots. As long as
 * each says what it should, the next lot goes on after the last one sent. If one does not, those behind it were passed over as
 * well: the last answer then says where to go on from, and until it has come nothing more is sent.
 *
 * It begins with one lot. While the last that may go is answered about as soon as one alone there may be one more, and
 * when an answer takes twice as long, one less: then they only wait behind each other. [all]: those of every line, which go
 * out over the same connection, so what waits behind theirs says nothing of how long this line takes. Used on one thread.
 */
internal class Pace(private val all: () -> Collection<Pace> = { emptyList() }, private val stalledMs: Long = 10_000, private val elapsedMs: () -> Long) {
    /** [until]: what its answer should say. [behind]: how much was on its way already. [alone]: nothing was, on any line. */
    private class Lot(val until: Int, val bytes: Int, val at: Long, val behind: Int, val alone: Boolean)

    /** By what the note is called on this line. Also an offer, which has [OFFER] for its end. */
    private val asked = HashMap<String, ArrayDeque<Lot>>()
    private var most = LOT
    /** How long an answer takes when it waits behind nothing. Null until that has been seen. */
    private var best: Long? = null

    /** On its way, as far as is known. */
    val bytes: Int get() = asked.values.sumOf { lots -> lots.sumOf { it.bytes } }
    /** Whether another lot may go besides those. */
    val room: Boolean get() = bytes + LOT <= most && lately + others + LOT <= MOST_IN_ALL
    /** What was never answered does not count for the other lines, or one phone could keep all of them back for days. */
    private val lately: Int get() = asked.values.sumOf { lots -> lots.sumOf { if (elapsedMs() - it.at <= stalledMs) it.bytes else 0 } }
    private val others: Int get() = all().sumOf { if (it === this) 0 else it.lately }
    /** Those that went out no longer ago than [ms]. */
    fun lots(ms: Long): Int = asked.values.sumOf { lots -> lots.count { it.until != OFFER && elapsedMs() - it.at <= ms } }
    /** Whether there are any of that note. */
    fun has(wire: String): Boolean = asked[wire]?.any { it.until != OFFER } == true
    /** It has been offered since, and nothing but the answer to that counts. */
    fun offering(wire: String): Boolean = asked[wire]?.any { it.until == OFFER } == true

    /** An earlier version may never have answered the offer before. */
    fun offered(wire: String) { asked.getOrPut(wire, ::ArrayDeque).run { removeAll { it.until == OFFER }; add(lot(OFFER, 0)) } }

    fun sent(wire: String, until: Int, size: Int) { val lot = lot(until, size); asked.getOrPut(wire, ::ArrayDeque).add(lot) }
    private fun lot(until: Int, size: Int) = bytes.let { Lot(until, size, elapsedMs(), it, alone = it == 0 && others == 0) }

    /** They have [count] of it. From where to go on, or null if there is an answer to come that will say so. */
    fun answered(wire: String, count: Int): Int? {
        val lots = asked[wire] ?: return count
        val at = lots.indexOfFirst { it.until == count && count >= 0 }
        // Then its first lot went with the offer, and is still to be answered.
        val offer = count == 0 && at < 0 && lots.first().until == OFFER
        if (at >= 0) measure(lots[at])
        // So small that nothing of what has gone out since can have held it up. The first lot that goes alone says it better.
        else if (lots.first().run { until == OFFER && alone }) best = elapsedMs() - lots.first().at
        repeat(maxOf(at, 0) + 1) { lots.removeFirst() }
        if (lots.isEmpty()) asked -= wire
        return when {
            offering(wire) -> null
            lots.isEmpty() -> count
            at >= 0 || offer -> lots.last().until
            else -> null
        }
    }

    private fun measure(lot: Lot) {
        // A short one is there sooner, and says nothing about the others.
        if (lot.bytes < LOT / 2) return
        val took = elapsedMs() - lot.at
        if (lot.alone && others == 0 || best.let { it != null && took < it }) best = took
        // Not known yet, as others were being sent to already: then it is like the quickest of theirs.
        val best = best ?: all().mapNotNull { it.best }.minOrNull() ?: 0
        if (took <= best * 5 / 4 + SLACK_MS) { if (lot.behind + 2 * LOT > most) most = (most + LOT).coerceAtMost(MOST) }
        else if (took > best * 2 + SLACK_MS) most = (most - LOT).coerceAtLeast(LOT)
    }

    companion object {
        /** Sixteen frames, as they are at most. */
        const val LOT = 31_000
        /** On one line: enough for 160 kB/s with 1.2 seconds there and back. */
        const val MOST = 200_000
        /** On all lines together: in a group the same goes to nine people, and whatever is said next waits behind it. */
        const val MOST_IN_ALL = 600_000
        private const val SLACK_MS = 200L
        private const val OFFER = -2
    }
}
