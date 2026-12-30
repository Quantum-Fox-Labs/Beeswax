package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Random

class IncognitoTest {

    @Test fun `made-up names are plain, and hold as they are`() {
        val (how, who) = MadeUpNames.HOW to MadeUpNames.WHO
        assertThat(how).containsNoDuplicates(); assertThat(who).containsNoDuplicates()
        assertThat(how.intersect(who.toSet())).isEmpty()
        for (word in how + who) assertThat(word).matches("[A-Z][a-z]{2,11}")
        // Of nine people two are hardly ever alike.
        assertThat(how.size * who.size).isAtLeast(9_000)
        for (h in how) for (w in who) assertThat(cleanName("$h $w")).isEqualTo("$h $w")
    }

    @Test fun `those who were there incognito and have gone are said only where there are any`() {
        val group = GroupFrames.Group("Hiking", 2, listOf(GroupFrames.Person(1, "Sam", host = true), GroupFrames.Person(2, "Ann")), true, true)
        for (missed in listOf(0L, 5L)) {
            val plain = group.copy(missed = missed).frame()!!.body
            for (gone in listOf(setOf(3), setOf(7, 65_535, 300), (3..202).toSet())) {
                val body = group.copy(missed = missed, gone = gone).frame()!!.body
                assertThat(GroupFrames.Group.of(body)).isEqualTo(group.copy(missed = missed, gone = gone))
                // An app that does not know of it reads what it did before.
                assertThat(body.size).isEqualTo(plain.size + 1 + 2 * gone.size)
                assertThat(body.copyOf(plain.size).also { it[1] = plain[1] }).isEqualTo(plain)
                for (size in plain.size until body.size) assertThat(GroupFrames.Group.of(body.copyOf(size))).isNull()
            }
        }
        // Nor does it keep the longest names there can be from fitting.
        val longest = "\u8a9e".repeat(40)
        assertThat(GroupFrames.Group(longest, 1, List(10) { GroupFrames.Person(it, longest) }, true, true, missed = 5, gone = (20..219).toSet()).frame()).isNotNull()
    }

    @Test fun `another is always another`() {
        val names = generateSequence(MadeUpNames.one()) { MadeUpNames.one(but = it) }.take(2_000).toList()
        assertThat(names.zipWithNext().none { (a, b) -> a == b }).isTrue()
        assertThat(names.toSet().size).isGreaterThan(1_500)
        assertThat(names.map { it.split(" ") }.all { (h, w) -> h in MadeUpNames.HOW && w in MadeUpNames.WHO }).isTrue()
        // Also if chance would have it that it is the same.
        val twice = object : Random() { var n = 0; override fun nextInt(bound: Int) = if (n++ < 4) 0 else 1 }
        val first = MadeUpNames.one(random = twice)
        assertThat(MadeUpNames.one(but = first, random = twice)).isEqualTo("${MadeUpNames.HOW[1]} ${MadeUpNames.WHO[1]}")
    }

    private fun box(type: String, vararg of: ByteArray, long: Boolean = false): ByteArray {
        val inside = of.fold(ByteArray(0), ByteArray::plus)
        return if (long) ByteBuffer.allocate(16 + inside.size).putInt(1).put(type.toByteArray()).putLong(16L + inside.size).put(inside).array()
        else ByteBuffer.allocate(8 + inside.size).putInt(8 + inside.size).put(type.toByteArray()).put(inside).array()
    }
    private fun head(version: Int, date: Long) = if (version == 0) ByteBuffer.allocate(16).putInt(0).putInt(date.toInt()).putInt(date.toInt()).putInt(1_000).array()
        else ByteBuffer.allocate(24).putInt(0x01000000).putLong(date).putLong(date).putInt(1_000).array()

    private fun film(date: Long, meta: ByteArray, version: Int = 0, long: Boolean = false) = box("ftyp", "mp42".toByteArray()) + box("mdat", ByteArray(500) { it.toByte() }, long = long) +
        box("moov", box("mvhd", head(version, date)), meta, box("trak", box("tkhd", head(version, date)), box("mdia", box("mdhd", head(version, date)), box("minf", "udta stays".toByteArray()))))

    @Test fun `a film does not say when it was made, nor on what`() {
        for (version in 0..1) for (long in listOf(true, false)) {
            val now = 3_900_000_000L
            val made = film(now, box("meta", "com.android.version 14".toByteArray()), version, long)
            val before = made.copyOf()
            assertThat(withoutDates(made)).isEqualTo(film(0, box("free", ByteArray(22)), version, long))
            // Not in the bytes somebody else may still hold.
            assertThat(made).isEqualTo(before)
        }
    }

    @Test fun `what is no film stays as it is`() {
        val random = Random(1)
        for (n in 0..200) ByteArray(n).also(random::nextBytes).let { assertThat(withoutDates(it)).isEqualTo(it) }
        val whole = film(5, box("udta", ByteArray(4) { 7 }))
        for (n in whole.indices) assertThat(withoutDates(whole.copyOf(n))).hasLength(n)
    }

    @Test fun `what this app itself records is not touched`() {
        val made = film(0, ByteArray(0))
        assertThat(withoutDates(made)).isEqualTo(made)
    }
}
