package dev.quantumfox.walkie.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SidewaysTest {
    @Test fun `the turn is the one a screen would take`() {
        assertEquals(0, heldTurn(0, null))
        assertEquals(0, heldTurn(350, null))
        // Clockwise, so a screen would turn its picture the other way.
        assertEquals(270, heldTurn(90, null))
        assertEquals(180, heldTurn(180, null))
        assertEquals(90, heldTurn(270, null))
    }

    @Test fun `held askew it stays as it was, from every side`() {
        for (before in listOf(0, 90, 180, 270)) {
            val middle = (360 - before) % 360
            for (off in -60..60) assertEquals(before, heldTurn((middle + off + 360) % 360, before))
            assertEquals((before + 270) % 360, heldTurn((middle + 61) % 360, before))
            assertEquals((before + 90) % 360, heldTurn((middle + 299) % 360, before))
        }
    }

    @Test fun `lying flat says nothing`() {
        assertEquals(90, heldTurn(-1, 90))
        assertNull(heldTurn(-1, null))
    }

    @Test fun `an upright picture is seen whole`() {
        assertEquals(150 to 200, shownIn(344, 200, 960, 1280))
        assertEquals(200 to 200, shownIn(344, 200, 500, 500))
    }

    @Test fun `a wide one fills the box`() {
        assertEquals(344 to 258, shownIn(344, 178, 1280, 960))
        assertEquals(344 to 258, shownIn(344, 178, 320, 240))
        // The lowest box there is, that of a group, on the widest phone.
        assertEquals(390 to 293, shownIn(390, 141, 1280, 960))
        // Wider than the box: it is cut at its ends.
        assertEquals(356 to 178, shownIn(344, 178, 1000, 500))
    }

    @Test fun `nearly half of it is seen at least`() {
        // A tablet: 220 by 165 would be all of it.
        assertEquals(489 to 367, shownIn(760, 165, 1280, 960))
        assertEquals(764 to 96, shownIn(344, 178, 8000, 1000))
    }
}
