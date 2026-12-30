package dev.quantumfox.walkie.core

import kotlin.random.Random

/** How long to wait before trying again: a little longer after each failure, up to a limit. */
class Backoff(
    private val firstMs: Long = 2_000,
    private val mostMs: Long = 120_000,
    private val random: Random = Random.Default,
) {
    private var failures = 0

    fun next(): Long {
        val base = (firstMs shl failures.coerceAtMost(20)).coerceAtMost(mostMs)
        failures++
        // Not exactly on the beat, so that two phones cannot fall into step.
        return (base * random.nextDouble(0.85, 1.15)).toLong()
    }

    fun reset() { failures = 0 }
}
