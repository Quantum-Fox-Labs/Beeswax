package dev.quantumfox.walkie.core

/**
 * How often one person can make this phone ring. Muting them does not stop a ring, so this
 * is what keeps it from being a nuisance. It is kept here, by the phone that rings: the
 * other one might not hold itself to anything.
 */
class RingLimit(
    private val apartMs: Long = 45_000,
    private val most: Int = 5,
    private val withinMs: Long = 60 * 60_000L,
) {
    private val rang = HashMap<String, ArrayDeque<Long>>()

    /** Whether this ring may make a sound. Only those that do are counted. */
    @Synchronized fun allow(contactId: String, now: Long): Boolean {
        val times = rang.getOrPut(contactId) { ArrayDeque() }
        while (times.isNotEmpty() && now - times.first() >= withinMs) times.removeFirst()
        if (times.size >= most || times.isNotEmpty() && now - times.last() < apartMs) return false
        times += now
        return true
    }
}
