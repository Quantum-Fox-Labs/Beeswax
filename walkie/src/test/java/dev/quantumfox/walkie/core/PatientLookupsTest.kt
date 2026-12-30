package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.quantumfox.walkie.core.OnionNet.Where
import org.junit.Test
import kotlin.random.Random

/** [Lookups] with the hosts of groups, who have time, beside contacts. For contacts alone there is [LookupsTest]. */
class PatientLookupsTest {
    private var now = 0L
    private var times = 0
    private val lookups = Lookups({ now }, { it.startsWith("host") }) { times++ }
    private val hour = 60 * 60_000L

    private fun fail(address: String, where: Where = Where.USUAL) { lookups.begin(address, where); lookups.ended(address, false) }
    private fun reach(address: String) { lookups.begin(address, Where.USUAL); lookups.ended(address, true) }

    /** As the engine calls somebody who is away: up to four calls side by side, seven seconds apart, which fail after a while. */
    private fun round(address: String) {
        lookups.begin(address, Where.USUAL)
        repeat(3) { now += 7_000; lookups.begin(address, Where.AFRESH) }
        now += 20_000
        repeat(4) { lookups.ended(address, false) }
    }

    /** For so long, with the pauses that the groups' engine makes. */
    private fun away(address: String, ms: Long, random: Random) {
        val until = now + ms
        val from = now
        val backoff = Backoff(mostMs = 5 * 60_000, random = random)
        while (now < until) { round(address); now += backoff.next().coerceAtMost(if (now - from < 5 * 60_000) 8_000 else Long.MAX_VALUE) }
    }

    @Test fun `a host away for three days costs a look every half hour, and every phone still calls as often`() {
        for (seed in 0..19) {
            reach("host"); now += 3 * hour; times = 0
            away("host", hour, Random(seed))
            val first = times
            // At once, and then for as long as they may only have started again.
            assertWithMessage("run $seed").that(first).isIn(10..45)
            away("host", 71 * hour, Random(seed))
            assertWithMessage("run $seed").that(times - first).isIn(120..143)
        }
    }

    @Test fun `the first call after a line has dropped looks at once, also after a night away`() {
        reach("host"); now += 3 * hour
        lookups.begin("host", Where.USUAL); lookups.ended("host", false)
        assertThat(times).isEqualTo(1)
        away("host", 8 * hour, Random(1))
        reach("host"); now += hour
        times = 0
        lookups.begin("host", Where.USUAL)
        assertThat(times).isEqualTo(1)
    }

    @Test fun `opening the app or another network looks again at once, however long they have been gone`() {
        away("host", 10 * hour, Random(2))
        times = 0
        now += 11_000; fail("host")
        assertThat(times).isEqualTo(0)
        lookups.keen(); fail("host")
        assertThat(times).isEqualTo(1)
    }

    @Test fun `a host who picks up only to turn this phone away is as gone as before`() {
        reach("host")
        repeat(12) { now += 5 * 60_000; reach("host") }
        times = 0
        // For two more days.
        repeat(2 * 24 * 12) { now += 5 * 60_000; reach("host") }
        assertThat(times).isAtMost(2 * 48)
    }

    @Test fun `a contact does not wait for calls to hosts who are away, and ten of those change nothing for them`() {
        fail("ann")
        repeat(10) { lookups.begin("host $it", Where.USUAL) }
        now += 2 * 60_000
        times = 0
        fail("ann")
        assertThat(times).isEqualTo(1)
        repeat(10) { lookups.ended("host $it", false) }
        // Nor is there more of it for them, or sooner, because the line to a host has dropped.
        reach("host 11"); now += 11 * 60_000; lookups.begin("host 11", Where.USUAL)
        assertThat(times).isEqualTo(2)
        now += 11_000; fail("ann")
        assertThat(times).isEqualTo(2)
    }

    @Test fun `a host waits for a contact who is being called`() {
        fail("host")
        lookups.begin("ann", Where.USUAL)
        now += 2 * 60_000; fail("host")
        assertThat(times).isEqualTo(0)
        lookups.ended("ann", true)
        fail("host")
        assertThat(times).isEqualTo(1)
    }

    @Test fun `the calls that end because another was answered do not count as gone`() {
        lookups.begin("host", Where.USUAL); lookups.begin("host", Where.USUAL)
        lookups.ended("host", true); lookups.ended("host", false)
        // Two minutes later it drops, for the first time: that is looked up at once, and again soon.
        now += 2 * 60_000; fail("host"); now += 10_000; fail("host")
        assertThat(times).isEqualTo(2)
    }

    @Test fun `a host back after a night whose line drops again within minutes is looked up at once, and soon again`() {
        for (minutes in listOf(1, 6, 9, 50)) {
            away("host", 9 * hour, Random(minutes))
            reach("host"); lookups.lineTo("host")
            now += minutes * 60_000
            lookups.lineTo("host")
            times = 0
            fail("host"); now += 11_000; fail("host"); now += 11_000; fail("host")
            assertWithMessage("$minutes minutes").that(times).isEqualTo(3)
        }
    }

    @Test fun `another call beside a line that is up does not make its host one who has been gone since then`() {
        reach("host"); lookups.lineTo("host")
        now += hour; fail("host")
        now += 9 * hour
        lookups.lineTo("host")
        times = 0
        fail("host"); now += 11_000; fail("host")
        assertThat(times).isEqualTo(2)
    }

    @Test fun `with contacts a line changes nothing`() {
        fail("ann"); lookups.lineTo("ann")
        now += 2 * 60_000; fail("ann")
        assertThat(times).isEqualTo(1)
    }

    @Test fun `a contact who is away waits for the call to a host who may be there, but not for long`() {
        lookups.keen(); fail("ann"); now += 11_000
        lookups.begin("host", Where.USUAL)
        fail("ann"); now += 14_000; fail("ann")
        assertThat(times).isEqualTo(0)
        // Answered, and nobody is in the way.
        lookups.ended("host", true); lookups.lineTo("host")
        fail("ann")
        assertThat(times).isEqualTo(1)
        // Dropped just now, so they may be back in a moment.
        lookups.lineTo("host"); now += 11_000
        lookups.begin("host", Where.USUAL)
        times = 0
        now += 11_000; fail("ann")
        assertThat(times).isEqualTo(0)
        now += 34_000; fail("ann")
        assertThat(times).isEqualTo(1)
    }

    @Test fun `for a host who has been gone for long a contact does not wait at all`() {
        away("host", 2 * hour, Random(3))
        fail("ann"); now += 2 * 60_000
        lookups.begin("host", Where.REMEMBERED)
        times = 0
        fail("ann")
        assertThat(times).isEqualTo(1)
    }
}
