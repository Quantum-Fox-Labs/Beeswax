package dev.quantumfox.walkie.core

/**
 * When to have Tor forget what it knows about finding other phones, so that it looks afresh.
 *
 * Tor has one command for that and it is a blunt one. It makes a phone findable again that
 * has been off or has moved, which Tor by itself would not see for up to a quarter of an
 * hour. But it also spoils every call that is still on its way, to anybody, and has Tor pick
 * new relays for a part of its paths that are meant to stay the same for days. So: not while
 * somebody else is being called, and seldom for somebody who has been gone for long. Of four
 * calls to one person side by side, the first and the third look: a phone that has moved may
 * not have said so yet when the first goes out, and the last then has a clear way.
 *
 * The host of a group may be away for the night, or for good, and all the others go on calling. That has time, so with
 * those, [patient], it is done far more seldom once they have been gone for long, and nobody else then waits for a call to
 * them to be over. Still at once when their line has just dropped, or if this phone's owner or its network gives a reason.
 */
class Lookups(private val nowMs: () -> Long, private val patient: (address: String) -> Boolean = { false }, private val forget: () -> Unit) {

    /** So many calls to one person, the first of them made at [since]. */
    private class Calls(val since: Long) { var going = 0 }
    private val calling = HashMap<String, Calls>()
    /** What is known of them led nowhere, or is about a line that has dropped; since when. */
    private val stale = HashMap<String, Long>()
    /** Who has answered, or had a line, and when. */
    private val reached = HashMap<String, Long>()
    /** When the line to a [patient] one was found to have dropped. It is quick about that one alone, and not about everybody. */
    private val droppedAt = HashMap<String, Long>()
    private var lastAt = Long.MIN_VALUE / 2
    /** Since when it has been waiting for calls to others to be over. */
    private var putOffAt: Long? = null
    private var keenUntil = Long.MIN_VALUE / 2

    /** Somebody is waiting, or something has just changed: be quick about it for a while. */
    @Synchronized fun keen() { keenUntil = nowMs() + KEEN_FOR_MS }

    /** Before each call. [ended] has to follow it. */
    fun begin(address: String, where: OnionNet.Where) {
        val now = nowMs()
        val doIt = synchronized(this) {
            val hasTime = patient(address)
            // Reached before, so that line has dropped, and quite possibly because the other
            // phone restarted. The directions Tor remembers would then lead nowhere.
            reached.remove(address)?.let { at ->
                if (!hasTime) { stale.putIfAbsent(address, now); keenUntil = now + KEEN_FOR_MS }
                // Without a [lineTo] them it was only to turn this phone away, and they are as gone as before. But it would have called again long before this.
                else if (address !in stale || now - at >= STAYED_MS) { stale[address] = now; droppedAt[address] = now }
            }
            if (where == OnionNet.Where.AFRESH) stale.putIfAbsent(address, now)
            val since = stale[address]
            val gap = when {
                now < keenUntil || droppedAt[address].let { it != null && now - it < KEEN_FOR_MS } -> 10_000L // Tor itself does not do it more often
                longGone(address, now) -> if (hasTime) 30 * 60_000L else 5 * 60_000L
                else -> 2 * 60_000L
            }
            val due = where != OnionNet.Where.REMEMBERED && since != null && now - lastAt >= gap
            val waited = if (due && calling.any { (other, calls) -> other != address && (hasTime || mayAnswer(other, calls, now)) }) now - (putOffAt ?: now.also { putOffAt = it }) else null
            val wanted = due && (waited == null || waited >= PATIENCE_MS)
            if (wanted) { lastAt = now; putOffAt = null }
            calling.getOrPut(address) { Calls(now) }.going++
            wanted
        }
        if (doIt) forget()
    }

    @Synchronized fun ended(address: String, answered: Boolean) {
        if (calling[address]?.let { --it.going > 0 } != true) calling -= address
        if (calling.isEmpty()) putOffAt = null
        when {
            // Of calls side by side the others end as soon as one of them is answered.
            !answered -> if (address !in reached || !patient(address)) stale.putIfAbsent(address, nowMs())
            patient(address) -> reached[address] = nowMs()
            else -> { stale -= address; reached[address] = nowMs() }
        }
    }

    /** See [OnionNet.lineTo]. Of anybody but a [patient] one the answer has said as much. */
    @Synchronized fun lineTo(address: String) { if (patient(address)) { stale -= address; reached[address] = nowMs() } }

    private fun longGone(address: String, now: Long) = stale[address].let { it != null && now - it > LONG_GONE_MS }

    /** Whether a contact waits for these [calls]. Not for those to a host who has been gone for long, or would have answered by now. */
    private fun mayAnswer(address: String, calls: Calls, now: Long) = !patient(address) || !longGone(address, now) && now - calls.since < PATIENCE_MS

    private companion object {
        const val KEEN_FOR_MS = 5 * 60_000L
        const val LONG_GONE_MS = 60 * 60_000L
        /** Longer than the longest pause between two calls. */
        const val STAYED_MS = 10 * 60_000L
        /** With somebody always being called, those calls cannot be waited for for ever. */
        const val PATIENCE_MS = 45_000L
    }
}
