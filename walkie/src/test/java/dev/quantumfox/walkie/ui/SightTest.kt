package dev.quantumfox.walkie.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SightTest {
    /** A phone held upright, whose view is as wide as the picture and cuts nothing off. */
    private fun upright(x: Float, y: Float, turned: Int = 90) = Sight.onSensor(x, y, 720, 1280, 720, 1280, turned)

    @Test fun `the middle is the middle however the phone is held`() {
        for (turned in listOf(0, 90, 180, 270)) assertEquals(0 to 0, upright(360f, 640f, turned))
    }

    @Test fun `the corners of the screen are found on a sensor that lies on its side`() {
        // Upright, the top of the picture is the left of the sensor, and its right the top.
        assertEquals(-1000 to 1000, upright(0f, 0f))
        assertEquals(-1000 to -1000, upright(720f, 0f))
        assertEquals(1000 to -1000, upright(720f, 1280f))
        assertEquals(1000 to 1000, upright(0f, 1280f))
    }

    @Test fun `the other ways of holding it`() {
        assertEquals(-1000 to -1000, upright(0f, 0f, 0))
        assertEquals(1000 to 1000, upright(0f, 0f, 180))
        assertEquals(1000 to -1000, upright(0f, 0f, 270))
    }

    @Test fun `what is cut off at the sides is counted`() {
        // The picture is twice as wide as the view, so the view's edge is half way to the picture's.
        assertEquals(-500 to 0, Sight.onSensor(0f, 500f, 500, 1000, 1000, 1000, 0))
        assertEquals(500 to 1000, Sight.onSensor(500f, 1000f, 500, 1000, 1000, 1000, 0))
    }

    @Test fun `the place to focus on stays on the sensor`() {
        assertEquals(-120..120, Sight.around(0))
        assertEquals(-1000..-760, Sight.around(-1000))
        assertEquals(760..1000, Sight.around(990))
    }

    @Test fun `the camera's step is never closer than wanted`() {
        val ratios = listOf(100, 120, 150, 200, 300, 800)
        assertEquals(0, Sight.step(ratios, 1f))
        assertEquals(1, Sight.step(ratios, 1.49f))
        assertEquals(3, Sight.step(ratios, 2f))
        assertEquals(4, Sight.step(ratios, 4f))
        assertEquals(0, Sight.step(emptyList(), 2f))
        assertEquals(0, Sight.step(listOf(110, 200), 1f))
    }

    @Test fun `the button goes one, two, three and back`() {
        assertEquals(2f, Sight.next(1f, 4f))
        assertEquals(3f, Sight.next(2f, 4f))
        assertEquals(1f, Sight.next(3f, 4f))
        assertEquals(2f, Sight.next(1.7f, 4f))
        assertEquals(1f, Sight.next(4f, 4f))
        assertEquals(1f, Sight.next(2f, 2f))
        assertEquals(1f, Sight.next(1f, 1.5f))
    }
}
