package dev.quantumfox.walkie

import dev.quantumfox.walkie.Lending.BETWEEN_MS
import dev.quantumfox.walkie.Lending.PAUSED_MS
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LendingTest {
    private val at = 5_000L

    @Test fun `nothing lent keeps nothing awake`() = assertFalse(Lending.inUse(open = 0, touched = 0, now = 10))

    @Test fun `there is a minute to choose the app, and between two openings`() {
        assertTrue(Lending.inUse(0, at, at + BETWEEN_MS - 1))
        assertFalse(Lending.inUse(0, at, at + BETWEEN_MS))
    }

    @Test fun `a video that is open may pause, but not for good`() {
        assertTrue(Lending.inUse(1, at, at + PAUSED_MS - 1))
        assertFalse(Lending.inUse(1, at, at + PAUSED_MS))
    }
}
