package dev.quantumfox.walkie.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SlideTest {
    @Test fun `a little is nothing yet`() {
        assertEquals(null, Slide.sideways(0f, 0f, 30))
        assertEquals(null, Slide.sideways(-30f, 29f, 30))
    }

    @Test fun `sideways, also in an arc`() {
        assertEquals(true, Slide.sideways(-31f, 0f, 30))
        assertEquals(true, Slide.sideways(60f, 35f, 30))
    }

    @Test fun `up, down and slanting are not`() {
        assertEquals(false, Slide.sideways(0f, 31f, 30))
        assertEquals(false, Slide.sideways(35f, 34f, 30))
        assertEquals(false, Slide.sideways(-20f, -40f, 30))
    }

    private fun lands(dx: Float, speed: Float = 0f) = Slide.lands(dx, speed, 900, 800f)

    @Test fun `far enough turns the page, either way`() {
        assertEquals(true, lands(-301f))
        assertEquals(true, lands(301f))
        assertEquals(false, lands(-299f))
        assertEquals(false, lands(0f, -5_000f))
    }

    @Test fun `a flick need not go far`() {
        assertEquals(true, lands(-40f, -900f))
        assertEquals(true, lands(40f, 900f))
        assertEquals(false, lands(40f, 700f))
    }

    @Test fun `flicked back it stays, however far it was`() {
        assertEquals(false, lands(-600f, 900f))
        assertEquals(false, lands(600f, -900f))
    }
}
