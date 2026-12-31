package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** What becomes of speech that stops arriving. The rest of [Playout] is in CorePiecesTest. */
class PlayoutTest {
    private val p = byteArrayOf(1)

    private fun Playout.finished(now: Long) = next(now) as Playout.Next.Finished

    @Test fun `a talk that is given up on says which note was cut off`() {
        val out = Playout(startWith = 1, giveUpAfterMs = 1000)
        out.start("a", 0, "note-a"); out.packet("a", p, 0)
        assertThat(out.next(0)).isInstanceOf(Playout.Next.Play::class.java)
        assertThat(out.next(1000)).isEqualTo(Playout.Next.Wait)
        out.finished(1001).let { assertThat(it.note).isEqualTo("note-a"); assertThat(it.cutOff).isTrue() }
        // The rest, when it does come, is for the note alone.
        out.packet("a", p, 1100); out.end("a")
        assertThat(out.next(1100)).isEqualTo(Playout.Next.Idle)
    }

    @Test fun `so does one that still had a little in hand`() {
        val out = Playout(startWith = 3, giveUpAfterMs = 1000)
        out.start("a", 0, "note-a"); repeat(2) { out.packet("a", p, 0) }
        assertThat(out.expects("a")).isTrue()
        repeat(2) { assertThat(out.next(1500)).isInstanceOf(Playout.Next.Play::class.java); assertThat(out.expects("a")).isFalse() }
        out.finished(1500).let { assertThat(it.note).isEqualTo("note-a"); assertThat(it.cutOff).isTrue() }
    }

    @Test fun `one silenced after it was given up on is given back once`() {
        val out = Playout(startWith = 3, giveUpAfterMs = 1000)
        out.start("a", 0, "note-a"); repeat(2) { out.packet("a", p, 0) }
        assertThat(out.next(1500)).isInstanceOf(Playout.Next.Play::class.java)
        assertThat(out.hush("a")).containsExactly("note-a")
        assertThat(out.next(1500)).isEqualTo(Playout.Next.Idle)
    }

    @Test fun `a talk heard to its end was not cut off, however late that is`() {
        val out = Playout(giveUpAfterMs = 1000)
        out.start("a", 0, "note-a"); out.packet("a", p, 0); out.end("a")
        assertThat(out.next(5000)).isInstanceOf(Playout.Next.Play::class.java)
        out.finished(5000).let { assertThat(it.note).isEqualTo("note-a"); assertThat(it.cutOff).isFalse() }
    }

    @Test fun `a stall that is over in time cuts nothing off`() {
        val out = Playout(startWith = 1, resumeWith = 1, giveUpAfterMs = 1000)
        out.start("a", 0, "note-a"); out.packet("a", p, 0)
        assertThat(out.next(0)).isInstanceOf(Playout.Next.Play::class.java)
        assertThat(out.next(900)).isEqualTo(Playout.Next.Wait)
        out.packet("a", p, 950); out.end("a")
        assertThat(out.next(1500)).isInstanceOf(Playout.Next.Play::class.java)
        assertThat(out.finished(1500).cutOff).isFalse()
    }

    @Test fun `with somebody else waiting it may stand still for three seconds, also when a little keeps coming`() {
        val out = Playout(startWith = 1, resumeWith = 6)
        out.start("a", 0, "note-a"); out.packet("a", p, 0)
        assertThat(out.next(0, othersWait = true)).isInstanceOf(Playout.Next.Play::class.java)
        assertThat(out.next(1_000, othersWait = true)).isEqualTo(Playout.Next.Wait)
        for (at in 2_000L..3_000L step 500) { out.packet("a", p, at); assertThat(out.next(at, othersWait = true)).isEqualTo(Playout.Next.Wait) }
        // With nobody waiting it stands still for as long as ever.
        assertThat(out.next(4_000)).isEqualTo(Playout.Next.Wait)
        // What is in hand is heard first.
        repeat(3) { assertThat(out.next(4_000, othersWait = true)).isInstanceOf(Playout.Next.Play::class.java) }
        (out.next(4_000, othersWait = true) as Playout.Next.Finished).let { assertThat(it.note).isEqualTo("note-a"); assertThat(it.cutOff).isTrue() }
        // One that goes on is not cut off, however long ago the last of it came.
        out.start("b", 5_000, "note-b"); repeat(100) { out.packet("b", p, 5_000) }
        for (n in 0 until 100) assertThat(out.next(5_000L + 60 * n, othersWait = true)).isInstanceOf(Playout.Next.Play::class.java)
        assertThat(out.next(11_000, othersWait = true)).isEqualTo(Playout.Next.Wait)
        assertThat(out.next(13_999, othersWait = true)).isEqualTo(Playout.Next.Wait)
        assertThat(out.next(14_000, othersWait = true)).isInstanceOf(Playout.Next.Finished::class.java)
    }

    @Test fun `one that never ends does not keep the others waiting for ever`() {
        val out = Playout()
        out.start("a", 0, "note-a")
        out.start("b", 1_000, "note-b"); repeat(20) { out.packet("b", p, 1_000) }; out.end("b")
        var now = 0L
        var over: Playout.Next.Finished? = null
        // Something every fourteen seconds, for an hour.
        while (over == null && now < 3_600_000) {
            now += 14_000
            out.packet("a", p, now)
            repeat(3) { (out.next(now) as? Playout.Next.Finished)?.let { over = it } }
        }
        assertThat(over!!.note).isEqualTo("note-a"); assertThat(over!!.cutOff).isTrue()
        assertThat(now).isIn(com.google.common.collect.Range.closed(180_000L, 200_000L))
        assertThat(out.expects("a")).isFalse()
        assertThat((out.next(now) as Playout.Next.Play).contactId).isEqualTo("b")
    }

    @Test fun `a minute that a slow line needs nearly three for is heard to its end`() {
        val out = Playout()
        out.start("a", 0, "note-a")
        var played = 0
        for (n in 1..1_000) { out.packet("a", p, n * 170L); if (out.next(n * 170L) is Playout.Next.Play) played++ }
        out.end("a")
        while (true) { val next = out.next(170_000); if (next is Playout.Next.Play) played++ else { assertThat((next as Playout.Next.Finished).cutOff).isFalse(); break } }
        assertThat(played).isEqualTo(1_000)
    }

    @Test fun `it is empty only with nobody to be played or expected`() {
        val out = Playout(startWith = 1)
        assertThat(out.empty).isTrue()
        out.start("a", 0)
        assertThat(out.empty).isFalse()
        out.packet("a", p, 0); out.end("a")
        out.next(0)
        assertThat(out.empty).isFalse()
        out.next(0)
        assertThat(out.empty).isTrue()
        out.start("a", 0); out.drop("a")
        assertThat(out.empty).isTrue()
    }
}
