package dev.quantumfox.walkie.audio

import dev.quantumfox.walkie.core.Quality
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import io.github.jaredmdobson.concentus.OpusSignal

/** What comes out of the loudspeaker, whatever [Quality] it was sent in. Opus sees to that. */
object VoiceFormat {
    const val PLAY_RATE = 48_000
}

/** How loud a stretch of sound is, 0 to 1, on the scale an ear uses rather than a ruler. */
fun loudness(pcm: ShortArray): Float {
    if (pcm.isEmpty()) return 0f
    val rms = kotlin.math.sqrt(pcm.sumOf { it.toDouble() * it } / pcm.size)
    val db = 20 * kotlin.math.log10((rms / Short.MAX_VALUE).coerceAtLeast(1e-6))
    return ((db + 50) / 40).coerceIn(0.0, 1.0).toFloat()
}

/**
 * At a constant rate, so that every packet of a quality is the same size. That matters more
 * than the bytes it wastes: with a variable rate the sizes follow the speech, and enough of
 * the speech can be guessed back from them.
 */
class VoiceEncoder(private val quality: Quality) {
    private val opus = OpusEncoder(quality.rate, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
        bitrate = quality.bitrate
        useVBR = false
        complexity = 5
        signalType = OpusSignal.OPUS_SIGNAL_VOICE
    }
    private val out = ByteArray(1275)

    /** [pcm] holds exactly [Quality.samples]. */
    fun encode(pcm: ShortArray): ByteArray =
        out.copyOf(opus.encode(pcm, 0, quality.samples, out, 0, out.size))
}

class VoiceDecoder {
    private val opus = OpusDecoder(VoiceFormat.PLAY_RATE, 1)
    /** A longer one is none of ours: how long something lasts is told by the number of its packets. */
    private val out = ShortArray(VoiceFormat.PLAY_RATE * Quality.PACKET_MS / 1000)

    /** Null for a packet that is not Opus: it came from outside, so it may be anything. */
    fun decode(packet: ByteArray): ShortArray? = runCatching {
        out.copyOf(opus.decode(packet, 0, packet.size, out, 0, out.size, false))
    }.getOrNull()
}
