package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** What goes on to the others as it is said, with nobody on the line. */
class AirTest {
    private val said = HashMap<String, ArrayList<ByteArray>>()
    private val air = Air { id, start -> said[id].orEmpty().drop(start) }

    /** Takes down what it is told; after [most] times it has no more room for a while. */
    private class Ear(val far: Boolean = true, var most: Int = Int.MAX_VALUE) {
        val got = ArrayList<String>()
        val hearer = Air.Hearer(far) { live ->
            (got.size < most).also {
                if (it) got += when (live) {
                    is GroupFrames.Live.Begun -> "begun ${live.id} by ${live.author}"
                    is GroupFrames.Live.Pieces -> "${live.from}+${live.pieces.size}"
                    is GroupFrames.Live.Whole -> "whole ${live.total}"
                    else -> live::class.java.simpleName
                }
            }
        }
        fun new() = got.toList().also { got.clear() }
    }

    private fun note(id: String, quality: Quality = Quality.STANDARD) = Note(id, "g", mine = false, at = 0, quality = quality)
    private fun say(id: String, n: Int, size: Int = 60) { repeat(n) { said.getOrPut(id, ::ArrayList) += ByteArray(size) }; air.pour(id) }

    @Test fun `it begins with the fifth packet, and goes on in writes of the same size as the speaker's`() {
        val ear = Ear()
        air.begin(note(A), 2, listOf(ear.hearer))
        say(A, 4)
        assertThat(ear.new()).isEmpty()
        say(A, 1)
        assertThat(ear.new()).containsExactly("begun $A by 2", "0+5").inOrder()
        say(A, 2)
        assertThat(ear.new()).isEmpty()
        say(A, 1); air.pour(A)
        assertThat(ear.new()).containsExactly("5+3")
        say(A, 1)
        air.end(A, House.End.WHOLE)
        assertThat(ear.new()).containsExactly("8+1", "whole 9").inOrder()
        // It is over.
        say(A, 9); air.end(A, House.End.CUT)
        assertThat(ear.new()).isEmpty()
        for (quality in Quality.entries) {
            val id = "%016x".format(quality.code + 20)
            air.begin(note(id, quality), 2, listOf(ear.hearer)); say(id, 5); ear.new()
            repeat(12) { say(id, 1) }
            assertThat(ear.got.drop(if (quality.perWrite > 5) 1 else 0).all { it.endsWith("+${quality.perWrite}") }).isTrue()
            air.end(id, House.End.CUT); ear.new()
        }
    }

    @Test fun `a button that was only touched is nobody's business, however it ends`() {
        val ear = Ear()
        for (how in House.End.entries) { said.clear(); air.begin(note(A), 2, listOf(ear.hearer)); say(A, 4); air.end(A, how) }
        assertThat(ear.got).isEmpty()
        assertThat(air.live).isEmpty()
    }

    @Test fun `what waited is there at once, in as few frames as it fits into`() {
        val ear = Ear()
        said[A] = ArrayList(List(50) { ByteArray(100) })
        air.begin(note(A), 3, listOf(ear.hearer))
        assertThat(ear.new()).containsExactly("begun $A by 3", "0+18", "18+18", "36+14").inOrder()
        air.end(A, House.End.CUT)
        assertThat(ear.new()).containsExactly("Cut")
    }

    @Test fun `one whose line is full has the rest with the note, and nobody else notices`() {
        val slow = Ear(most = 2); val other = Ear(); val never = Ear(most = 0)
        air.begin(note(A), 2, listOf(slow.hearer, other.hearer, never.hearer))
        say(A, 5); repeat(3) { say(A, 3) }
        assertThat(slow.got).containsExactly("begun $A by 2", "0+5").inOrder()
        assertThat(other.got).containsExactly("begun $A by 2", "0+5", "5+3", "8+3", "11+3").inOrder()
        // There is room again, but what comes next would be in the wrong place. Only its end is told.
        slow.most = 99
        say(A, 3)
        air.end(A, House.End.WHOLE)
        assertThat(slow.got.drop(2)).containsExactly("whole 17")
        assertThat(other.got.takeLast(2)).containsExactly("14+3", "whole 17").inOrder()
        assertThat(never.got).isEmpty()
    }

    @Test fun `speech that waited goes out only a little ahead of the clock, but on this phone at once`() {
        val far = Ear(); val here = Ear(far = false)
        fun Ear.packets() = new().filter { '+' in it }.sumOf { it.substringAfter('+').toInt() }
        said[A] = ArrayList(List(900) { ByteArray(420) })
        films.begin(note(A, Quality.HD), 2, listOf(far.hearer, here.hearer))
        assertThat(listOf(far, here).map { it.packets() }).containsExactly(50, 900).inOrder()
        now += 600; films.pour(A)
        assertThat(far.packets()).isEqualTo(10)
        // With a contact speaking not even that much.
        busy = true; now += 1_200; films.pour(A)
        assertThat(far.packets()).isEqualTo(0)
        now += 1_200; films.pour(A)
        assertThat(far.packets()).isEqualTo(6)
        // The rest comes with the note, and they hear how much that is.
        films.end(A, House.End.WHOLE)
        assertThat(far.new()).containsExactly("whole 900")
        assertThat(here.new()).containsExactly("whole 900")
        // As it is said, nothing holds it back.
        busy = false
        val other = Ear(); films.begin(note(B, Quality.HD), 2, listOf(other.hearer))
        repeat(200) { now += 60; said.getOrPut(B, ::ArrayList) += ByteArray(420); films.pour(B) }
        assertThat(other.packets()).isEqualTo(200)
    }

    @Test fun `packets larger than their quality makes go no further than this phone`() {
        for (quality in Quality.entries) {
            val id = "%016x".format(quality.code + 40)
            val far = Ear(); val here = Ear(far = false)
            air.begin(note(id, quality), 2, listOf(far.hearer, here.hearer))
            val size = quality.bitrate * Quality.PACKET_MS / 8000
            say(id, 6, size)
            assertThat(far.new()).hasSize(if (quality.perWrite == 1) 3 else 2)
            say(id, 1, size + 1); say(id, 6, size)
            assertThat(far.new()).containsExactly("Cut")
            assertThat(air.live).isEmpty()
            air.end(id, House.End.WHOLE)
            assertThat(here.new().filter { '+' in it }.sumOf { it.substringAfter('+').toInt() }).isEqualTo(13)
        }
    }

    @Test fun `burned, no more of it goes out`() {
        val ear = Ear()
        air.begin(note(A), 2, listOf(ear.hearer))
        say(A, 7); ear.new()
        air.end(A, House.End.GONE)
        assertThat(ear.got).containsExactly("Gone")
    }

    @Test fun `it is known whether anybody elsewhere hears it, and two groups do not touch each other`() {
        val here = Ear(far = false); val far = Ear()
        air.begin(note(A), 2, listOf(here.hearer))
        say(A, 5)
        assertThat(air.live).isEmpty()
        air.begin(note(B), 2, emptyList())
        assertThat(air.live).isEmpty()
        air.begin(note(B), 3, listOf(far.hearer))
        say(B, 5)
        assertThat(air.live.map { it.id }).containsExactly(B)
        assertThat(here.got + far.got).containsExactly("begun $A by 2", "0+5", "begun $B by 3", "0+5").inOrder()
        far.most = 0
        say(B, 3)
        assertThat(air.live).isEmpty()
        air.clear()
        assertThat(here.got.last()).isEqualTo("Cut")
    }

    // ---- videos ----

    private var now = 0L
    private var busy = false
    private val films = Air({ now }, 10_000, { busy }) { id, start -> said[id].orEmpty().drop(start) }

    /** Somebody who is shown videos, and answers when they are asked, unless they are [silent]. */
    private inner class Watcher(val name: String, var silent: Boolean = false) {
        val got = ArrayList<String>()
        /** How many of it there are. */
        var here = 0
        private var last = ""
        private var owes: Int? = null
        fun hearer() = Air.Hearer(who = name) { live ->
            last = live.id
            when (live) {
                is GroupFrames.Live.Begun -> { got += "begun as ${live.kind} ${live.format}"; here = 0 }
                is GroupFrames.Live.Pieces -> { assertThat(live.from).isEqualTo(here); here += live.pieces.size; if (live.ask) owes = here }
                else -> got += live::class.java.simpleName
            }
            true
        }
        fun answers(count: Int? = owes) { if (count != null) { owes = null; films.answered(last, name, count) } }
    }
    private fun film(id: String, n: Int, vararg who: Watcher) = repeat(n) {
        said.getOrPut(id, ::ArrayList) += ByteArray(1_500); films.pour(id)
        who.forEach { if (!it.silent) it.answers() }
    }
    private fun shot(id: String) = note(id).copy(kind = Kind.VIDEO)

    @Test fun `a video goes to three of nine, and the next one to three others`() {
        val nine = (1..9).map { Watcher("w$it") }
        val rounds = (0 until 4).map { round ->
            val id = "%016x".format(round + 1); val here = Ear(far = false)
            films.begin(shot(id), 2, nine.map { it.hearer() } + here.hearer)
            film(id, 9, *nine.toTypedArray())
            films.end(id, House.End.WHOLE)
            // This phone's own needs no line.
            assertThat(here.got).hasSize(11)
            nine.filter { it.here == 9 }.map { it.name }.also { nine.forEach { w -> w.here = 0 } }
        }
        assertThat(rounds).containsExactly(listOf("w1", "w2", "w3"), listOf("w4", "w5", "w6"), listOf("w7", "w8", "w9"), listOf("w1", "w2", "w3")).inOrder()
        assertThat(nine.first().got).containsExactly("begun as VIDEO 1", "Whole", "begun as VIDEO 1", "Whole").inOrder()
    }

    @Test fun `it is three over all groups, and one who falls out makes room for another`() {
        val a = Watcher("a"); val b = Watcher("b", silent = true); val c = Watcher("c"); val d = Watcher("d"); val e = Watcher("e")
        films.begin(shot(A), 2, listOf(a, b).map { it.hearer() })
        film(A, 4, a, b)
        films.begin(shot(B), 2, listOf(c, d).map { it.hearer() })
        film(B, 1)
        assertThat(listOf(c, d).map { it.here }).containsExactly(1, 0).inOrder()
        // Speech is little, and goes to everybody.
        val ears = List(5) { Ear() }
        films.begin(note(C), 2, ears.map { it.hearer }); repeat(5) { said.getOrPut(C, ::ArrayList) += ByteArray(60) }; films.pour(C)
        assertThat(ears.all { it.got.size == 2 }).isTrue()
        now += 10_000
        film(A, 1, a, b)
        films.end(B, House.End.WHOLE)
        films.begin(shot(D), 2, listOf(c, d, e).map { it.hearer() })
        film(D, 1)
        assertThat(listOf(d, e).map { it.got.count { said -> said.startsWith("begun") } }).containsExactly(1, 1)
        assertThat(c.got).containsExactly("begun as VIDEO 1", "Whole")
    }

    @Test fun `no more than forty pieces of it are on their way to one of them, and none to one who does not answer`() {
        val quick = Watcher("quick"); val slow = Watcher("slow", silent = true); val here = Ear(far = false)
        films.begin(shot(A), 2, listOf(quick.hearer(), slow.hearer(), here.hearer))
        film(A, 60, quick)
        assertThat(listOf(quick.here, slow.here)).containsExactly(60, 40).inOrder()
        assertThat(here.got.last()).isEqualTo("59+1")
        // They may say what they like, and it is worth no more than what they were asked.
        slow.answers(41); slow.answers(-1); slow.answers(0)
        assertThat(slow.here).isEqualTo(40)
        now += 9_000
        slow.answers(8)
        assertThat(slow.here).isEqualTo(48)
        now += 9_999
        film(A, 1, quick)
        slow.answers(12)
        assertThat(slow.here).isEqualTo(52)
        // Ten seconds without a word, and the rest comes with the note.
        now += 10_000
        film(A, 1, quick)
        slow.answers(52)
        assertThat(slow.here).isEqualTo(52)
        // And they need not wait for it.
        assertThat(slow.got.last()).isEqualTo("Cut")
        assertThat(quick.here).isEqualTo(62)
        assertThat(films.live.map { it.id }).containsExactly(A)
        // What is still to go does not go all at once at the end.
        quick.silent = true; film(A, 50, quick)
        films.end(A, House.End.WHOLE)
        assertThat(quick.here).isAtMost(102)
        assertThat(quick.got.last()).isEqualTo("Whole")
    }

    @Test fun `with a contact on the line nobody elsewhere is shown any`() {
        val far = Watcher("far"); val here = Ear(far = false)
        busy = true
        films.begin(shot(A), 2, listOf(far.hearer(), here.hearer))
        film(A, 3, far)
        assertThat(films.live).isEmpty()
        assertThat(far.got).isEmpty()
        busy = false
        films.begin(shot(B), 2, listOf(far.hearer(), here.hearer))
        film(B, 3, far)
        busy = true
        film(B, 3, far)
        assertThat(far.here).isEqualTo(3)
        assertThat(far.got.last()).isEqualTo("Cut")
        assertThat(films.live).isEmpty()
        assertThat(here.got.last()).isEqualTo("5+1")
        films.end(B, House.End.CUT)
        assertThat(far.got.last()).isEqualTo("Cut")
    }

    @Test fun `while somebody elsewhere hears speech only four pieces of a video are on their way`() {
        val eye = Watcher("eye", silent = true); val ear = Ear()
        films.begin(shot(A), 2, listOf(eye.hearer()))
        films.begin(note(B), 3, listOf(ear.hearer))
        repeat(5) { said.getOrPut(B, ::ArrayList) += ByteArray(60) }; films.pour(B)
        film(A, 20, eye)
        assertThat(eye.here).isEqualTo(4)
        eye.answers()
        assertThat(eye.here).isEqualTo(8)
        films.end(B, House.End.WHOLE)
        eye.silent = false; eye.answers(); film(A, 30, eye)
        assertThat(eye.here).isEqualTo(50)
    }

    private companion object { const val C = "00000000000000cc"; const val D = "00000000000000dd"; const val A = "00000000000000aa"; const val B = "00000000000000bb" }
}
