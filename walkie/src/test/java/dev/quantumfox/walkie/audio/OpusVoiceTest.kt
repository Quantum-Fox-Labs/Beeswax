package dev.quantumfox.walkie.audio

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.quantumfox.walkie.core.Quality
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class OpusVoiceTest {
    private fun tone(q: Quality, n: Int, hz: Int = 440) =
        ShortArray(q.samples) { i -> (sin(2 * PI * hz * (n * q.samples + i) / q.rate) * 9000).toInt().toShort() }

    @Test fun `sound comes back as the same sound in every quality`() {
        for (q in Quality.entries) {
            val enc = VoiceEncoder(q); val dec = VoiceDecoder()
            var last = ShortArray(0)
            repeat(20) { last = dec.decode(enc.encode(tone(q, it)))!! }
            assertThat(last).hasLength(VoiceFormat.PLAY_RATE * Quality.PACKET_MS / 1000)
            val loud = sqrt(last.sumOf { it.toDouble() * it } / last.size)
            assertWithMessage("$q").that(loud).isWithin(2000.0).of(9000 / sqrt(2.0))
            // 440 Hz crosses zero going up about 26 times in 60 ms.
            val rises = (1 until last.size).count { last[it - 1] < 0 && last[it] >= 0 }
            assertWithMessage("$q").that(rises).isIn(25..28)
        }
    }

    @Test fun `only the better qualities carry the high notes`() {
        fun left(q: Quality, hz: Int): Double {
            val enc = VoiceEncoder(q); val dec = VoiceDecoder()
            var last = ShortArray(0)
            repeat(20) { last = dec.decode(enc.encode(tone(q, it, hz)))!! }
            return sqrt(last.sumOf { it.toDouble() * it } / last.size)
        }
        assertThat(left(Quality.HD, 14_000)).isGreaterThan(3000.0)
        assertThat(left(Quality.HIGH, 9_000)).isGreaterThan(2000.0)
    }

    @Test fun `silence and noise make packets of one size, and a write fits in one Tor cell`() {
        val random = java.util.Random(1)
        for (q in Quality.entries) {
            val enc = VoiceEncoder(q)
            val sizes = (0 until 60).map { n ->
                enc.encode(
                    when (n / 20) {
                        0 -> ShortArray(q.samples)
                        1 -> tone(q, n)
                        else -> ShortArray(q.samples) { (random.nextGaussian() * 4000).toInt().toShort() }
                    },
                ).size
            }.toSet()
            assertWithMessage("$q").that(sizes).containsExactly(q.bitrate * Quality.PACKET_MS / 8000)
            // Two bytes of length, one of type, sixteen of seal; a cell carries 498.
            assertWithMessage("$q").that((sizes.single() + 19) * q.perWrite).isAtMost(498)
        }
        assertThat(Quality.entries.map { it.lineKbit }).isInStrictOrder()
    }

    @Test fun `rubbish from outside is ignored`() {
        val dec = VoiceDecoder()
        val random = java.util.Random(2)
        repeat(2000) { dec.decode(ByteArray(random.nextInt(200)).also(random::nextBytes)) }
        assertThat(dec.decode(VoiceEncoder(Quality.STANDARD).encode(tone(Quality.STANDARD, 0)))).isNotNull()
    }

    @Test fun `the level follows how loud the voice is`() {
        fun tone(peak: Int) = ShortArray(960) { (kotlin.math.sin(it * .2) * peak).toInt().toShort() }
        org.junit.Assert.assertEquals(0f, loudness(ShortArray(960)), 0f)
        val levels = listOf(100, 600, 3_000, 12_000).map { loudness(tone(it)) }
        org.junit.Assert.assertEquals(levels.sorted(), levels)
        org.junit.Assert.assertTrue("$levels", levels.first() < .1f && levels.last() > .9f)
        org.junit.Assert.assertEquals(1f, loudness(tone(32_000)), 0f)
    }
}
