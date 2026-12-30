package dev.quantumfox.walkie.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class TapsTest {
    private var now = 10_000L
    private var waits: Pair<Runnable, Long>? = null
    private val done = mutableListOf<String>()
    private val taps = Taps(300, { what, ms -> waits = what to now + ms }, { if (waits?.first === it) waits = null })

    private fun pass(ms: Long) {
        now += ms
        waits?.takeIf { it.second <= now }?.let { waits = null; it.first.run() }
    }
    private fun click(who: String) = taps.tapped(who, { done += "one $who" }, { done += "two $who" })
    private fun press(who: String) { taps.down(who, now); pass(60); taps.up(now) }
    private fun tap(who: String) { press(who); click(who) }
    private fun did(vararg what: String) { pass(2_000); assertEquals(what.toList(), done) }

    @Test fun `one tap is one, once no other can come`() {
        tap("Sam")
        pass(290)
        assertEquals(emptyList<String>(), done)
        pass(10)
        assertEquals(listOf("one Sam"), done)
        did("one Sam")
    }

    @Test fun `two quick ones are two, and not one as well`() { tap("Sam"); pass(100); tap("Sam"); did("two Sam") }
    @Test fun `also if the second is held a little`() { tap("Sam"); pass(250); taps.down("Sam", now); pass(400); taps.up(now); click("Sam"); did("two Sam") }
    @Test fun `two slow ones are one each`() { tap("Sam"); pass(310); tap("Sam"); did("one Sam", "one Sam") }
    @Test fun `a third begins anew`() { repeat(3) { tap("Sam"); pass(80) }; did("two Sam", "one Sam") }
    @Test fun `four are twice two`() { repeat(4) { tap("Sam"); pass(80) }; did("two Sam", "two Sam") }
    @Test fun `on two people it is one tap on the second`() { tap("Sam"); pass(80); tap("Cora"); did("one Cora") }

    @Test fun `on a busy phone it is said late what was tapped`() {
        // The finger is down again before the first is told of,
        press("Sam"); pass(50); taps.down("Sam", now); click("Sam"); pass(60); taps.up(now); click("Sam")
        did("two Sam")
        // or both come at the end.
        done.clear()
        press("Sam"); pass(50); press("Sam"); click("Sam"); click("Sam")
        did("two Sam")
        done.clear()
        press("Sam"); pass(50); press("Cora"); click("Sam"); click("Cora")
        did("one Cora")
        // Two slow ones do not become quick by that. The first is forgotten.
        done.clear()
        press("Sam"); pass(500); press("Sam"); click("Sam"); click("Sam")
        did("one Sam")
    }

    @Test fun `what turns into scrolling opens nothing, nor makes the next tap a second`() {
        tap("Sam"); pass(100); taps.down("Sam", now); taps.cancelled()
        did()
        tap("Sam")
        did("one Sam")
    }

    @Test fun `a finger that slides off the row leaves nothing behind`() {
        press("Sam"); pass(1_500)
        tap("Cora"); did("one Cora")
        tap("Cora"); pass(100); tap("Cora"); did("one Cora", "two Cora")
    }

    @Test fun `what is forgotten does not open, nor count as a first tap`() {
        tap("Sam"); pass(100); taps.forget()
        did()
        tap("Sam"); pass(100); taps.forget(); tap("Sam")
        did("one Sam")
    }

    @Test fun `without a finger nothing waits`() {
        click("Sam"); click("Sam")
        assertEquals(listOf("one Sam", "one Sam"), done)
        // Nor does what waits come after it.
        tap("Cora"); click("Sam")
        did("one Sam", "one Sam", "one Sam")
    }
}
