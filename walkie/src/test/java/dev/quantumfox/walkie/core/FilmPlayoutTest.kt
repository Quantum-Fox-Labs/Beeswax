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
