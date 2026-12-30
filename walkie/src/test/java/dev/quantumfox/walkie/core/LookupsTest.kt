package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import dev.quantumfox.walkie.core.OnionNet.Where
import org.junit.Test

class LookupsTest {
    private var now = 0L
    private var times = 0
    private val lookups = Lookups({ now }) { times++ }
    private fun fail(address: String, where: Where = Where.USUAL) { lookups.begin(address, where); lookups.ended(address, false) }
    private fun reach(address: String) { lookups.begin(address, Where.USUAL); lookups.ended(address, true) }

    @Test fun `the first call to anybody goes by what is known`() { reach("a"); assertThat(times).isEqualTo(0) }

    @Test fun `a dropped line is looked up at once`() {
        reach("a"); lookups.begin("a", Where.USUAL)
        assertThat(times).isEqualTo(1)
    }

    @Test fun `right after a move the old directions are tried first`() {
        reach("a"); lookups.begin("a", Where.REMEMBERED)
        assertThat(times).isEqualTo(0)
        now += 7_000; lookups.begin("a", Where.AFRESH)
        assertThat(times).isEqualTo(1)
    }

    @Test fun `of calls side by side the first and the third look, and the last is left alone`() {
        reach("a"); lookups.begin("a", Where.USUAL)
        val after = List(3) { now += 7_000; lookups.begin("a", Where.AFRESH); times }
        assertThat(after).containsExactly(1, 2, 2).inOrder()
        repeat(4) { lookups.ended("a", false) }
        now += 11_000; lookups.begin("a", Where.USUAL)
        assertThat(times).isEqualTo(3)
    }

    @Test fun `somebody away does not spoil the call to somebody else`() {
        lookups.keen(); fail("away"); now += 20_000
        lookups.begin("here", Where.USUAL)
        now += 5_000; fail("away")
        assertThat(times).isEqualTo(0)
        lookups.ended("here", true)
        now += 5_000; fail("away")
        assertThat(times).isEqualTo(1)
    }

    @Test fun `but is not put off for ever`() {
        lookups.keen(); fail("away"); fail("away"); assertThat(times).isEqualTo(1)
        lookups.begin("also away", Where.USUAL)
        now += 11_000; fail("away")
        assertThat(times).isEqualTo(1)
        now += 45_000; fail("away")
        assertThat(times).isEqualTo(2)
    }

    @Test fun `somebody gone for a day costs little, and opening the app looks again at once`() {
        while (now < 24 * 60 * 60_000L) { fail("gone"); fail("gone", Where.AFRESH); now += 90_000 }
        assertThat(times).isAtMost(330)
        val before = times
        now += 15_000; lookups.keen(); fail("gone")
        assertThat(times).isEqualTo(before + 1)
    }
}
