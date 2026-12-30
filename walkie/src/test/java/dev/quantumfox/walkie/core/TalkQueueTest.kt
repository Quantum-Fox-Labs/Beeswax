package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import kotlin.random.Random

class TalkQueueTest {
    private val queue = TalkQueue()

    /** Something of it has just arrived, once a second, up to [until]. */
    private fun TalkQueue.keepsOn(id: String, from: Long, until: Long): List<String> =
        (from..until step 1_000).flatMap { heard(id, it) }

    @Test fun `alone, it goes out as soon as all of it is here`() {
        assertThat(queue.start("a", 1, 0)).isEmpty()
        assertThat(queue.talking).containsExactly(1)
        assertThat(queue.whole("a", 1, 3_000)).containsExactly("a")
        assertThat(queue.talking).isEmpty()
        assertThat(queue.nextAt).isNull()
    }

    @Test fun `a short one waits for the long one that was begun before it`() {
        queue.start("long", 1, 0)
        queue.start("short", 2, 1_000)
        queue.start("third", 3, 2_000)
        assertThat(queue.talking).containsExactly(1, 2, 3).inOrder()
        assertThat(queue.whole("short", 2, 3_000)).isEmpty()
        assertThat(queue.talking).containsExactly(1, 3).inOrder()
        assertThat(queue.keepsOn("long", 3_000, 20_000)).isEmpty()
        assertThat(queue.whole("third", 3, 11_000)).isEmpty()
        assertThat(queue.whole("long", 1, 20_000)).containsExactly("long", "short", "third").inOrder()
    }

    @Test fun `the host stands in line like anybody else`() {
        queue.start("ann", 4, 0)
        queue.start("host", 1, 500)
        assertThat(queue.whole("host", 1, 2_000)).isEmpty()
        queue.start("ben", 5, 2_500)
        assertThat(queue.whole("ben", 5, 3_000)).isEmpty()
        assertThat(queue.whole("ann", 4, 4_000)).containsExactly("ann", "host", "ben").inOrder()
    }

    @Test fun `the one that goes out as it is said is the first that is not over, with the queue on and off`() {
        for (on in listOf(true, false)) {
            val queue = TalkQueue(on)
            assertThat(queue.front).isNull()
            queue.start("a", 1, 0)
            queue.start("b", 2, 1_000)
            queue.start("c", 3, 2_000)
            assertThat(queue.front).isEqualTo("a")
            // Over before it was its turn, so it never is.
            queue.whole("b", 2, 3_000)
            assertThat(queue.front).isEqualTo("a")
            queue.whole("a", 1, 4_000)
            assertThat(queue.front).isEqualTo("c")
            queue.start("d", 1, 5_000)
            queue.drop("c", 5_000)
            assertThat(queue.front).isEqualTo("d")
            // Nothing came of it for ten seconds.
            queue.tick(15_000)
            assertThat(queue.front).isNull()
            queue.whole("d", 1, 16_000)
            assertThat(queue.front).isNull()
        }
    }

    @Test fun `whoever speaks right after filming does not cut off their own video`() {
        queue.start("film", 1, 0, film = true)
        queue.start("ann", 2, 500)
        queue.start("word", 1, 1_000)
        // They are one, whatever they have under way.
        assertThat(queue.talking).containsExactly(1, 2).inOrder()
        assertThat(queue.front).isEqualTo("film")
        assertThat(queue.whole("word", 1, 2_000)).isEmpty()
        assertThat(queue.whole("film", 1, 3_000, film = true)).containsExactly("film")
        assertThat(queue.whole("ann", 2, 4_000)).containsExactly("ann", "word").inOrder()
        // One more of the same kind does.
        queue.start("film 2", 1, 5_000, film = true)
        queue.start("word 2", 1, 5_000)
        queue.start("film 3", 1, 6_000, film = true)
        assertThat(queue.front).isEqualTo("word 2")
        queue.start("word 3", 1, 7_000)
        assertThat(queue.front).isEqualTo("film 3")
        assertThat(queue.gone(1, 8_000)).isEmpty()
        assertThat(queue.front).isNull()
    }

    @Test fun `a video holds the others up for 45 seconds, and without a place it waits for nobody`() {
        queue.start("film", 1, 0, film = true)
        queue.start("ann", 2, 1_000)
        queue.whole("ann", 2, 2_000)
        assertThat(queue.keepsOn("film", 2_000, 44_000)).isEmpty()
        assertThat(queue.nextAt).isEqualTo(45_000)
        queue.start("bob", 3, 44_000)
        assertThat(queue.tick(45_000)).containsExactly("ann")
        assertThat(queue.talking).containsExactly(3)
        assertThat(queue.whole("film", 1, 46_000, film = true)).containsExactly("film")
        assertThat(queue.whole("another", 2, 47_000, film = true)).containsExactly("another")
        assertThat(queue.front).isEqualTo("bob")
        // Nor for longer than ten without a word.
        queue.start("still", 2, 48_000, film = true)
        queue.whole("bob", 3, 49_000)
        assertThat(queue.tick(58_000)).isEmpty()
        assertThat(queue.front).isNull()
    }

    @Test fun `ten seconds of silence lose the place, and what is finished later comes in at the end`() {
        queue.start("a", 1, 0)
        queue.start("b", 2, 1_000)
        queue.whole("b", 2, 2_000)
        assertThat(queue.nextAt).isEqualTo(10_000)
        assertThat(queue.tick(9_999)).isEmpty()
        assertThat(queue.tick(10_000)).containsExactly("b")
        assertThat(queue.talking).isEmpty()
        queue.start("c", 3, 11_000)
        // More of it does not win the place back, nor does it count as speaking.
        assertThat(queue.heard("a", 12_000)).isEmpty()
        assertThat(queue.talking).containsExactly(3)
        assertThat(queue.whole("a", 1, 13_000)).isEmpty()
        assertThat(queue.whole("c", 3, 14_000)).containsExactly("c", "a").inOrder()
    }

    @Test fun `silence is seen by whatever happens next, not only by a tick`() {
        queue.start("a", 1, 0)
        queue.start("b", 2, 0)
        assertThat(queue.whole("b", 2, 10_000)).containsExactly("b")
        queue.start("c", 1, 20_000)
        assertThat(queue.whole("c", 1, 30_000)).containsExactly("c")
        // Nor does its own end, or more of it, come in time only because nobody had looked.
        for (more in listOf(true, false)) {
            val queue = TalkQueue()
            queue.start("a", 1, 0)
            queue.start("b", 2, 9_000)
            queue.whole("b", 2, 9_000)
            if (more) assertThat(queue.heard("a", 10_000)).containsExactly("b")
            else assertThat(queue.whole("a", 1, 10_000)).containsExactly("b", "a").inOrder()
        }
    }

    @Test fun `a packet every nine seconds holds the place for 75 seconds and no longer`() {
        queue.start("slow", 1, 0)
        queue.start("b", 2, 1_000)
        queue.whole("b", 2, 2_000)
        for (at in 9_000L..72_000L step 9_000) assertThat(queue.heard("slow", at)).isEmpty()
        assertThat(queue.nextAt).isEqualTo(75_000)
        assertThat(queue.tick(74_999)).isEmpty()
        assertThat(queue.tick(75_000)).containsExactly("b")
        assertThat(queue.heard("slow", 81_000)).isEmpty()
        assertThat(queue.talking).isEmpty()
    }

    @Test fun `what is whole never loses its place, however long it waits`() {
        queue.start("first", 1, 0)
        queue.start("b", 2, 0)
        queue.whole("b", 2, 1_000)
        assertThat(queue.keepsOn("first", 1_000, 74_000)).isEmpty()
        assertThat(queue.whole("first", 1, 74_500)).containsExactly("first", "b").inOrder()
    }

    @Test fun `a line that goes takes what was being said out of the line, and not what was finished`() {
        queue.start("a", 1, 0)
        queue.start("b", 2, 0)
        queue.whole("b", 2, 1_000)
        queue.start("b2", 2, 2_000)
        queue.start("c", 3, 2_500)
        queue.whole("c", 3, 3_000)
        assertThat(queue.gone(2, 3_500)).isEmpty()
        assertThat(queue.talking).containsExactly(1)
        assertThat(queue.gone(1, 4_000)).containsExactly("b", "c").inOrder()
        // It comes back and sends the rest.
        assertThat(queue.whole("b2", 2, 60_000)).containsExactly("b2")
    }

    @Test fun `whoever starts again has lost the place of what was still open`() {
        queue.start("a", 1, 0)
        queue.start("b", 2, 1_000)
        queue.whole("b", 2, 2_000)
        assertThat(queue.start("a2", 1, 3_000)).containsExactly("b")
        assertThat(queue.talking).containsExactly(1)
        assertThat(queue.whole("a", 1, 4_000)).isEmpty()
        assertThat(queue.whole("a2", 1, 5_000)).containsExactly("a2", "a").inOrder()
    }

    @Test fun `a start said twice does not make the place last longer`() {
        queue.start("a", 1, 0)
        queue.start("a", 1, 9_000)
        assertThat(queue.talking).containsExactly(1)
        assertThat(queue.nextAt).isEqualTo(10_000)
        queue.whole("a", 1, 9_500).let { assertThat(it).containsExactly("a") }
    }

    @Test fun `what is dropped lets the others go`() {
        queue.start("a", 1, 0)
        queue.start("b", 2, 0)
        queue.whole("b", 2, 1_000)
        assertThat(queue.drop("a", 2_000)).containsExactly("b")
        queue.start("c", 1, 3_000)
        queue.start("d", 2, 3_000)
        queue.whole("d", 2, 4_000)
        assertThat(queue.drop("d", 4_500)).isEmpty()
        assertThat(queue.whole("c", 1, 5_000)).containsExactly("c")
        assertThat(queue.drop("never heard of", 5_000)).isEmpty()
    }

    @Test fun `whoever leaves has what they finished posted first, whoever is removed has not`() {
        fun three() = TalkQueue().apply {
            start("a", 1, 0); start("b", 2, 0); start("c", 3, 0)
            whole("b", 2, 1_000); whole("c", 3, 1_000)
            start("b2", 2, 2_000)
        }
        three().let {
            assertThat(it.left(2, 3_000)).containsExactly("b")
            assertThat(it.talking).containsExactly(1)
            assertThat(it.whole("a", 1, 4_000)).containsExactly("a", "c").inOrder()
        }
        three().let {
            assertThat(it.removed(2, 3_000)).isEmpty()
            assertThat(it.talking).containsExactly(1)
            assertThat(it.removed(1, 4_000)).containsExactly("c")
        }
    }

    @Test fun `switched off, whoever is finished first goes out first, and it still tells who speaks`() {
        val queue = TalkQueue(on = false)
        queue.start("long", 1, 0)
        queue.start("short", 2, 1_000)
        assertThat(queue.whole("short", 2, 2_000)).containsExactly("short")
        assertThat(queue.talking).containsExactly(1)
        assertThat(queue.keepsOn("long", 2_000, 5_000)).isEmpty()
        assertThat(queue.whole("long", 1, 5_000)).containsExactly("long")
        queue.start("quiet", 3, 6_000)
        queue.tick(16_000)
        assertThat(queue.talking).isEmpty()
    }

    @Test fun `switched off halfway, all that is whole goes out in the order in which it was begun`() {
        queue.start("a", 1, 0)
        queue.start("b", 2, 100)
        queue.start("c", 3, 200)
        queue.start("d", 4, 300)
        queue.whole("d", 4, 1_000)
        queue.whole("b", 2, 2_000)
        assertThat(queue.turn(false, 3_000)).containsExactly("b", "d").inOrder()
        assertThat(queue.whole("c", 3, 4_000)).containsExactly("c")
        // And on again, with one still speaking.
        assertThat(queue.turn(true, 5_000)).isEmpty()
        queue.start("e", 2, 5_000)
        assertThat(queue.whole("e", 2, 6_000)).isEmpty()
        assertThat(queue.whole("a", 1, 7_000)).containsExactly("a", "e").inOrder()
    }

    /** What the test itself knows of one speech. */
    private class Said(val id: String, val who: Int, val startedAt: Long, var turn: Int) {
        var lastAt = startedAt
        var place = true
        var wholeAt = -1L
        var postedAt = -1L
        var dropped = false
        val waits get() = place && !dropped && postedAt < 0
    }

    @Test fun `a hundred random runs with nothing left over, nothing twice, and nobody waiting for too long`() {
        repeat(100) { seed -> randomRun(seed) }
    }

    private fun randomRun(seed: Int) {
        val random = Random(seed)
        val queue = TalkQueue(on = random.nextInt(4) != 0)
        val all = LinkedHashMap<String, Said>()
        var now = random.nextLong(1_000_000)
        var turns = 0
        var made = 0
        val hint = "run $seed"

        fun open(who: Int) = all.values.firstOrNull { it.who == who && it.waits && it.wholeAt < 0 }
        fun expire() = all.values.filter { it.waits && it.wholeAt < 0 && (now - it.lastAt >= 10_000 || now - it.startedAt >= 75_000) }.forEach { it.place = false }

        /** Holds what came out against what the test knows. */
        fun check(posted: List<String>, before: List<String> = emptyList()) {
            expire()
            for (id in posted) {
                val said = all.getValue(id)
                assertWithMessage("$hint, $id was whole").that(said.wholeAt).isAtLeast(0)
                assertWithMessage("$hint, $id once").that(said.postedAt).isLessThan(0)
                assertWithMessage("$hint, $id dropped").that(said.dropped).isFalse()
                assertWithMessage("$hint, $id waited").that(now - said.wholeAt).isAtMost(75_000)
                if (id !in before) {
                    val ahead = all.values.filter { it.waits && it.turn < said.turn && (queue.on || it.wholeAt >= 0) }.map { it.id }
                    assertWithMessage("$hint, ahead of $id").that(ahead).isEmpty()
                }
                said.postedAt = now
            }
            val first = all.values.filter { it.waits }.sortedBy { it.turn }
            val late = if (queue.on) first.takeWhile { it.wholeAt >= 0 } else first.filter { it.wholeAt >= 0 }
            assertWithMessage("$hint, left over").that(late.map { it.id }).isEmpty()
            assertWithMessage("$hint, talking").that(queue.talking).containsExactlyElementsIn(first.filter { it.wholeAt < 0 }.map { it.who }).inOrder()
        }

        fun pass(ms: Long) {
            val until = now + ms
            while (true) {
                val at = queue.nextAt?.takeIf { it <= until } ?: break
                now = maxOf(now, at)
                check(queue.tick(now))
            }
            now = until
        }

        fun finish(said: Said) {
            expire()
            said.wholeAt = now
            if (!said.place) { said.place = true; said.turn = turns++ }
            check(queue.whole(said.id, said.who, now))
        }

        repeat(400) {
            pass(random.nextLong(4_000))
            val who = 1 + random.nextInt(10)
            val open = open(who)
            when (random.nextInt(20)) {
                in 0..4 -> {
                    open?.place = false
                    val said = Said("n${made++}", who, now, turns++)
                    all[said.id] = said
                    check(queue.start(said.id, who, now))
                }
                in 5..11 -> open?.let { it.lastAt = now; check(queue.heard(it.id, now)) }
                in 12..15 -> open?.let(::finish)
                // The rest of something that lost its place comes after all.
                16 -> all.values.filter { !it.place && it.wholeAt < 0 && !it.dropped }.randomOrNull(random)?.let(::finish)
                17 -> { open?.place = false; check(queue.gone(who, now)) }
                18 -> when (random.nextInt(3)) {
                    0 -> all.values.filter { it.waits }.randomOrNull(random)?.let { it.dropped = true; check(queue.drop(it.id, now)) }
                    1 -> {
                        val theirs = all.values.filter { it.who == who && it.waits }
                        theirs.forEach { it.dropped = true }
                        check(queue.removed(who, now))
                    }
                    else -> {
                        val theirs = all.values.filter { it.who == who && it.waits && it.wholeAt >= 0 }.map { it.id }
                        open?.place = false
                        val posted = queue.left(who, now)
                        assertWithMessage("$hint, left").that(posted.take(theirs.size)).containsExactlyElementsIn(theirs)
                        check(posted, before = theirs)
                    }
                }
                else -> check(queue.turn(random.nextBoolean(), now))
            }
        }
        // Nobody says anything more.
        pass(75_000)
        assertWithMessage(hint).that(queue.nextAt).isNull()
        assertWithMessage(hint).that(queue.talking).isEmpty()
        for (said in all.values) {
            assertWithMessage("$hint, ${said.id} went out").that(said.postedAt >= 0).isEqualTo(said.wholeAt >= 0 && !said.dropped)
        }
        assertWithMessage(hint).that(all.values.count { it.postedAt >= 0 }).isGreaterThan(10)
    }
}
