package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import dev.quantumfox.walkie.core.FilmPlayout.Next
import org.junit.Test

class FilmPlayoutTest {
    private val out = FilmPlayout()
    private fun next(playedMs: Long, now: Long, othersWait: Boolean = false) = out.next(playedMs, now, othersWait)

    @Test fun `it starts with a second and a half in hand`() {
        assertThat(next(0, 0)).isEqualTo(Next.WAIT)
        out.arrived(1_499, 100)
        assertThat(next(0, 100)).isEqualTo(Next.WAIT)
        out.arrived(1_500, 200)
        assertThat(next(0, 200)).isEqualTo(Next.PLAY)
        // Once it runs, it runs until there is nothing left.
        assertThat(next(1_499, 1_700)).isEqualTo(Next.PLAY)
    }

    // ---- as groups have it: two and a half seconds, or one and a half if it comes as fast as it plays ----

    private fun soon() = FilmPlayout(startWithMs = 2_500, soonMs = 1_500)
    /** When it would begin, of a film that comes at [part] of the speed at which it plays, in steps of [stepMs]. */
    private fun begins(part: Double, stepMs: Long = 60, lengthMs: Long = 20_000): Long {
        val out = soon()
        for (here in stepMs..lengthMs step stepMs) {
            val now = 5_000 + (here / part).toLong()
            out.arrived(here, now)
            if (out.next(0, now, false) == Next.PLAY) return here
        }
        return -1
    }

    @Test fun `it starts sooner if it has come as fast as it plays`() {
        for (part in listOf(1.0, .95)) assertThat(begins(part)).isEqualTo(1_500)
        // Faster than that it is watched for a second before it is believed, or has two and a half in hand by then.
        for (part in listOf(4.0, 2.0, 1.5)) assertThat(begins(part) / part).isLessThan(1_100.0)
        for (part in listOf(.85, .6, .3, .15)) assertThat(begins(part)).isEqualTo(2_520)
        // Nothing is known of how fast it comes if that much was here at once.
        assertThat(soon().apply { arrived(1_500, 0) }.next(0, 0, false)).isEqualTo(Next.WAIT)
        assertThat(soon().apply { arrived(2_500, 0) }.next(0, 0, false)).isEqualTo(Next.PLAY)
        assertThat(soon().apply { arrived(700, 0); ended(whole = true) }.next(0, 0, false)).isEqualTo(Next.PLAY)
    }

    @Test fun `what had gathered while a voice was played is not taken for speed`() {
        // Two seconds of a film that comes at four fifths, decoded in a quarter of a second, and then the rest as it comes.
        val out = soon()
        for (n in 1..5) out.arrived(320L * n, 50L * n)
        assertThat(out.next(0, 250, false)).isEqualTo(Next.WAIT)
        var here = 1_600L; var now = 250L
        while (true) { here += 48; now += 60; out.arrived(here, now); if (out.next(0, now, false) == Next.PLAY) break }
        assertThat(here).isAtLeast(2_500)
        // The same at the speed at which it plays.
        val quick = soon()
        for (n in 1..5) quick.arrived(320L * n, 50L * n)
        here = 1_600; now = 250
        while (true) { here += 60; now += 60; quick.arrived(here, now); if (quick.next(0, now, false) == Next.PLAY) break }
        assertThat(here).isLessThan(2_500)
    }

    @Test fun `one that stood still is not taken for quick, and one that catches up is`() {
        val out = soon()
        out.arrived(100, 0); out.arrived(1_400, 1_300)
        assertThat(out.next(0, 1_300, false)).isEqualTo(Next.WAIT)
        out.arrived(1_600, 2_600)
        assertThat(out.next(0, 2_600, false)).isEqualTo(Next.WAIT)
        out.arrived(2_400, 2_620)
        assertThat(out.next(0, 2_620, false)).isEqualTo(Next.WAIT)
        out.arrived(2_460, 2_621)
        assertThat(out.next(0, 2_621, false)).isEqualTo(Next.PLAY)
    }

    @Test fun `run dry it waits for two and a half seconds however fast it came at first`() {
        val out = soon()
        out.arrived(100, 0); out.arrived(1_600, 1_500)
        assertThat(out.next(0, 1_500, false)).isEqualTo(Next.PLAY)
        assertThat(out.next(1_600, 3_100, false)).isEqualTo(Next.WAIT)
        out.arrived(4_000, 3_200)
        assertThat(out.next(1_600, 3_200, false)).isEqualTo(Next.WAIT)
        out.arrived(4_100, 3_210)
        assertThat(out.next(1_600, 3_210, false)).isEqualTo(Next.PLAY)
    }

    @Test fun `it waited for somebody's voice, and then goes by how it came until now`() {
        val out = soon()
        out.arrived(100, 0); out.arrived(4_100, 4_000)
        assertThat(out.next(0, 9_000, true)).isEqualTo(Next.PLAY)
    }

    @Test fun `one that is over before that starts at once`() {
        out.arrived(700, 0)
        assertThat(next(0, 0)).isEqualTo(Next.WAIT)
        out.ended(whole = true)
        assertThat(next(0, 10)).isEqualTo(Next.PLAY)
        assertThat(next(700, 710)).isEqualTo(Next.OVER)
        assertThat(next(720, 730)).isEqualTo(Next.OVER)
    }

    @Test fun `run dry, it waits for more than at the start`() {
        out.arrived(1_500, 0)
        assertThat(next(0, 0)).isEqualTo(Next.PLAY)
        assertThat(next(1_500, 1_500)).isEqualTo(Next.WAIT)
        out.arrived(3_999, 2_000)
        assertThat(next(1_500, 2_000)).isEqualTo(Next.WAIT)
        out.arrived(4_000, 2_100)
        assertThat(next(1_500, 2_100)).isEqualTo(Next.PLAY)
        // The second time as well.
        assertThat(next(4_000, 4_600)).isEqualTo(Next.WAIT)
        out.arrived(5_600, 4_700)
        assertThat(next(4_000, 4_700)).isEqualTo(Next.WAIT)
        out.ended(whole = true)
        assertThat(next(4_000, 4_800)).isEqualTo(Next.PLAY)
        assertThat(next(5_600, 6_400)).isEqualTo(Next.OVER)
    }

    @Test fun `one that was cut off is played as far as it goes, and is not over`() {
        out.arrived(3_000, 0)
        assertThat(next(0, 0)).isEqualTo(Next.PLAY)
        out.ended(whole = false)
        assertThat(next(2_999, 3_000)).isEqualTo(Next.PLAY)
        assertThat(next(3_000, 3_001)).isEqualTo(Next.GIVE_UP)
    }

    @Test fun `one that ended with nothing in it`() {
        out.ended(whole = false)
        assertThat(next(0, 0)).isEqualTo(Next.GIVE_UP)
    }

    @Test fun `nothing new for ten seconds is given up on`() {
        out.arrived(1_500, 1_000)
        assertThat(next(0, 1_000)).isEqualTo(Next.PLAY)
        assertThat(next(1_500, 10_999)).isEqualTo(Next.WAIT)
        assertThat(next(1_500, 11_000)).isEqualTo(Next.GIVE_UP)
    }

    @Test fun `and one that never began`() {
        assertThat(next(0, 50_000)).isEqualTo(Next.WAIT)
        assertThat(next(0, 59_999)).isEqualTo(Next.WAIT)
        assertThat(next(0, 60_000)).isEqualTo(Next.GIVE_UP)
    }

    @Test fun `with speech waiting it is three`() {
        out.arrived(1_500, 0)
        assertThat(next(0, 0, othersWait = true)).isEqualTo(Next.PLAY)
        assertThat(next(1_500, 2_999, othersWait = true)).isEqualTo(Next.WAIT)
        assertThat(next(1_500, 3_000)).isEqualTo(Next.WAIT)
        assertThat(next(1_500, 3_000, othersWait = true)).isEqualTo(Next.GIVE_UP)
    }

    @Test fun `speech waits three seconds also when a little keeps coming`() {
        out.arrived(1_500, 0)
        assertThat(next(0, 0)).isEqualTo(Next.PLAY)
        assertThat(next(1_500, 1_500)).isEqualTo(Next.WAIT)
        // Nobody waits: it may take as long as it needs.
        out.arrived(1_750, 3_000)
        out.arrived(2_000, 4_500)
        assertThat(next(1_500, 5_000)).isEqualTo(Next.WAIT)
        assertThat(next(1_500, 5_100, othersWait = true)).isEqualTo(Next.WAIT)
        out.arrived(2_250, 6_000)
        out.arrived(2_500, 7_500)
        assertThat(next(1_500, 8_099, othersWait = true)).isEqualTo(Next.WAIT)
        assertThat(next(1_500, 8_100, othersWait = true)).isEqualTo(Next.GIVE_UP)
    }

    @Test fun `anything new begins the wait again, the same said twice does not`() {
        out.arrived(1_000, 0)
        out.arrived(1_100, 9_000)
        assertThat(next(0, 18_999)).isEqualTo(Next.WAIT)
        out.arrived(1_100, 18_999)
        out.arrived(900, 18_999)
        assertThat(next(0, 19_000)).isEqualTo(Next.GIVE_UP)
    }

    @Test fun `what is in hand is played however long nothing came`() {
        out.arrived(15_000, 0)
        assertThat(next(0, 0)).isEqualTo(Next.PLAY)
        assertThat(next(14_000, 14_000, othersWait = true)).isEqualTo(Next.PLAY)
        assertThat(next(15_000, 15_000)).isEqualTo(Next.GIVE_UP)
    }
}
