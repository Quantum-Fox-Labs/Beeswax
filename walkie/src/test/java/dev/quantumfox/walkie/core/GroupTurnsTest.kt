package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import kotlin.random.Random

class GroupTurnsTest {
    private val turns = GroupTurns()
    private var seq = 0L

    private fun add(id: String, now: Long, ago: Long = 0, group: String = "g", number: Long = ++seq, aloud: Boolean = true) =
        turns.add(id, group, number, ago, aloud, now)

    private fun next(now: Long, inCall: Boolean = false, micOpen: Boolean = false, keptPlaying: Boolean = false, contactSpeaking: Boolean = false) =
        turns.next(now, inCall, micOpen, keptPlaying, contactSpeaking)

    @Test fun `one at a time, in order`() {
        add("a", 0); add("b", 0)
        assertThat(next(0)).isEqualTo("a")
        assertThat(turns.playing).isEqualTo("a")
        assertThat(next(1_000)).isNull()
        turns.over("a")
        assertThat(next(2_000)).isEqualTo("b")
        turns.over("b")
        assertThat(next(3_000)).isNull()
        assertThat(turns.playing).isNull()
    }

    @Test fun `the third in a long queue is still played`() {
        // All three were begun at once. The host let the third go after the other two had been said.
        assertThat(add("a", 60_000, ago = 1_000)).isTrue()
        assertThat(add("b", 60_000, ago = 1_000)).isTrue()
        assertThat(add("c", 60_000, ago = 1_000)).isTrue()
        assertThat(next(60_000)).isEqualTo("a")
        turns.over("a")
        assertThat(next(120_000)).isEqualTo("b")
        turns.over("b")
        assertThat(next(180_000)).isEqualTo("c")
    }

    @Test fun `what was posted two minutes ago or more is not played by itself`() {
        assertThat(add("old", 0, ago = 120_000)).isFalse()
        assertThat(add("just", 0, ago = 119_999)).isTrue()
        assertThat(next(0)).isEqualTo("just")
        turns.over("just")
        assertThat(next(0)).isNull()
    }

    @Test fun `one that has no place yet goes last, and where it belongs once it has one`() {
        add("a", 0, number = 5)
        add("live", 0, number = GroupTurns.NO_PLACE); add("live too", 0, number = GroupTurns.NO_PLACE)
        add("other", 0, group = "h", number = 1)
        // Both were posted before those are over, and came later.
        add("b", 0, number = 6); add("d", 0, number = 8)
        assertThat(turns.inLine).containsExactly("a", "b", "d", "live", "live too", "other").inOrder()
        turns.placed("live", 7, 1_000)
        assertThat(turns.inLine).containsExactly("a", "b", "live", "d", "live too", "other").inOrder()
        turns.placed("live too", 9, 1_000); turns.placed("nobody's", 1, 1)
        assertThat(turns.inLine).containsExactly("a", "b", "live", "d", "live too", "other").inOrder()
        // How long it is counts from then on.
        assertThat(turns.add("long", "g", 10, 0, true, 0, lengthMs = GroupTurns.MOST_OF_ONE_MS - 1_500)).isFalse()
        assertThat(turns.add("long", "g", 10, 0, true, 0, lengthMs = GroupTurns.MOST_OF_ONE_MS - 2_000)).isTrue()
    }

    @Test fun `nor is anything from a group that is not to be heard aloud`() {
        assertThat(add("a", 0, aloud = false)).isFalse()
        assertThat(next(0)).isNull()
    }

    @Test fun `it waits for a call, the microphone, something kept, and a contact`() {
        add("a", 0)
        assertThat(next(0, inCall = true)).isNull()
        assertThat(next(0, micOpen = true)).isNull()
        assertThat(next(0, keptPlaying = true)).isNull()
        assertThat(next(0, contactSpeaking = true)).isNull()
        assertThat(turns.playing).isNull()
        assertThat(next(0)).isEqualTo("a")
    }

    @Test fun `what is not reached in five minutes stays new`() {
        add("a", 0); add("b", 60_000)
        assertThat(next(299_999, inCall = true)).isNull()
        assertThat(next(300_000)).isEqualTo("b")
        turns.over("b")
        assertThat(next(300_000)).isNull()
        // The one being played is not cut off by it, however long it is held.
        add("c", 300_000)
        assertThat(next(300_000)).isEqualTo("c")
        next(900_000)
        assertThat(turns.playing).isEqualTo("c")
    }

    @Test fun `by the group's order, though a later one got here first`() {
        add("five", 0, number = 5)
        add("other", 0, group = "h", number = 1)
        add("four", 10, number = 4)
        add("six", 20, number = 6)
        val order = List(4) { next(100).also { turns.over(it!!) } }
        assertThat(order).containsExactly("four", "five", "other", "six").inOrder()
    }

    @Test fun `one that has begun is finished before an earlier one`() {
        add("five", 0, number = 5)
        next(0)
        add("four", 10, number = 4)
        assertThat(next(20)).isNull()
        turns.over("five")
        assertThat(next(30)).isEqualTo("four")
    }

    @Test fun `told of one twice, it is played once`() {
        assertThat(add("a", 0, number = 1)).isTrue()
        assertThat(add("a", 0, number = 1)).isTrue()
        next(0)
        assertThat(add("a", 0, number = 1)).isTrue()
        turns.over("a")
        assertThat(next(0)).isNull()
    }

    @Test fun `what is burned while it waits is not played`() {
        add("a", 0); add("b", 0)
        turns.over("a")
        assertThat(next(0)).isEqualTo("b")
        turns.over("something else")
        assertThat(turns.playing).isEqualTo("b")
    }

    @Test fun `quiet from one group, or from all`() {
        add("a", 0); add("b", 0); add("c", 0, group = "h"); add("d", 0, group = "h")
        next(0)
        turns.hush { it == "g" }
        assertThat(turns.playing).isNull()
        assertThat(next(0)).isEqualTo("c")
        turns.hush { it == "g" }
        assertThat(turns.playing).isEqualTo("c")
        turns.hush()
        assertThat(turns.playing).isNull()
        assertThat(next(0)).isNull()
    }

    /** With the loudspeaker's own [Playout], as they will work together. */
    @Test fun `two contacts who speak while a minute from a group is played are both heard, before the next one`() {
        val out = Playout()
        val heard = ArrayList<String>()
        val speech = ByteArray(1)
        val minute = 60_000 / Quality.PACKET_MS
        add("one", 0); add("two", 0)
        val contacts = setOf("ann", "ben")
        val said = HashMap(contacts.associateWith { 0 })
        var now = 0L
        while (now < 200_000) {
            // Ann from the tenth second and Ben from the eleventh, five seconds each.
            for ((who, from) in listOf("ann" to 10_020L, "ben" to 11_040L)) {
                if (now == from) out.start(who, now)
                if (now in from until from + 5_040) { out.packet(who, speech, now); said.merge(who, 1, Int::plus) }
                if (now == from + 5_040) out.end(who)
            }
            // Whatever is in the loudspeaker and is not from a group is a contact's.
            next(now, contactSpeaking = !out.empty)?.let { id ->
                out.start("g/$id", now, id)
                repeat(minute) { out.packet("g/$id", speech, now) }
                out.end("g/$id")
            }
            when (val it = out.next(now)) {
                is Playout.Next.Play -> heard += it.contactId
                is Playout.Next.Finished -> it.note?.let(turns::over)
                else -> Unit
            }
            now += Quality.PACKET_MS
        }
        val order = heard.fold(ArrayList<String>()) { all, who -> all.apply { if (lastOrNull() != who) add(who) } }
        assertThat(order).containsExactly("g/one", "ann", "ben", "g/two").inOrder()
        for (who in contacts) assertThat(heard.count { it == who }).isEqualTo(said[who])
        assertThat(heard.count { it == "g/one" }).isEqualTo(minute)
        assertThat(heard.count { it == "g/two" }).isEqualTo(minute)
    }

    @Test fun `something kept that is being played is not cut off`() {
        add("a", 0)
        // From the first second to the thirtieth, asked all the while.
        for (now in 0L..30_000L step 500) assertThat(next(now, keptPlaying = true)).isNull()
        assertThat(next(30_500)).isEqualTo("a")
    }

    @Test fun `a hundred random runs with nothing played twice, at a wrong time, or left waiting`() {
        repeat(100) { seed ->
            val random = Random(seed)
            val turns = GroupTurns()
            var now = random.nextLong(1_000_000)
            val inLine = HashMap<String, Pair<Long, Long>>()
            val group = HashMap<String, String>()
            val played = HashSet<String>()
            var made = 0
            fun next(busy: Int) = turns.next(now, busy == 0, busy == 1, busy == 2, busy == 3)
            repeat(400) {
                now += random.nextLong(20_000)
                when (random.nextInt(8)) {
                    in 0..2 -> {
                        val id = "n${made++}"
                        val ago = random.nextLong(180_000)
                        val aloud = random.nextInt(5) != 0
                        val number = made + random.nextLong(3)
                        val g = "g${random.nextInt(3)}"
                        val added = turns.add(id, g, number, ago, aloud, now)
                        assertWithMessage("run $seed, $id").that(added).isEqualTo(aloud && ago < 120_000)
                        if (added) { inLine[id] = now to number; group[id] = g }
                    }
                    in 3..5 -> {
                        val was = turns.playing
                        val busy = random.nextInt(8)
                        val id = next(busy)
                        inLine.values.removeAll { now - it.first >= 300_000 }
                        if (was != null || busy < 4) assertThat(id).isNull() else {
                            assertWithMessage("run $seed").that(id == null).isEqualTo(inLine.isEmpty())
                            if (id != null) {
                                assertWithMessage("run $seed, $id").that(played.add(id)).isTrue()
                                val (_, number) = inLine.remove(id)!!
                                for ((other, its) in inLine) if (group[other] == group[id]) assertThat(its.second).isAtLeast(number)
                            }
                        }
                    }
                    6 -> turns.playing?.let(turns::over)
                    else -> inLine.keys.randomOrNull(random)?.takeIf { random.nextInt(3) == 0 }?.let { turns.over(it); inLine -= it }
                }
            }
            // Left alone, it comes to its end.
            turns.playing?.let(turns::over)
            while (true) { val id = next(9) ?: break; assertThat(played.add(id)).isTrue(); inLine -= id; turns.over(id) }
            inLine.values.removeAll { now - it.first >= 300_000 }
            assertWithMessage("run $seed").that(inLine).isEmpty()
            assertThat(played.size).isGreaterThan(10)
        }
    }
}
