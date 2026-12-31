package dev.quantumfox.walkie.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.util.Log
import dev.quantumfox.walkie.core.Quality
import kotlin.concurrent.thread

/** Why the microphone closed, or the camera. NOT_SAVED: what was recorded could not be kept. NO_PHOTO: none was taken. */
enum class MicEnd { LET_GO, MINUTE_UP, MIC_FAILED, VIDEO_FULL, CAMERA_FAILED, NOT_SAVED, NO_PHOTO }

/**
 * In mono and 16 bits. From Android 11 on nobody else records at the same time, not even an assistant or a helper app that may otherwise:
 * they get silence. Android does that by itself only for the source that calls use.
 */
@SuppressLint("MissingPermission")
internal fun microphone(source: Int, rate: Int, bytes: Int): AudioRecord =
    if (Build.VERSION.SDK_INT < 30) AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bytes)
    else AudioRecord.Builder().setAudioSource(source).setBufferSizeInBytes(bytes).setPrivacySensitive(true)
        .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
        .build()

/** The microphone, from the button going down to the button coming up. */
internal class VoiceRecorder(
    private val quality: Quality,
    /** Packets, after which it stops by itself. */
    private val most: Int = MOST_PACKETS,
    private val onLevel: (Float) -> Unit,
    private val onPacket: (ByteArray) -> Unit,
    private val onStopped: (MicEnd) -> Unit,
) {
    @Volatile private var wanted = true

    /** The caller has checked for the microphone permission. */
    @SuppressLint("MissingPermission")
    fun start() {
        thread(name = "walkie-mic") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            var record: AudioRecord? = null
            var end = MicEnd.LET_GO
            try {
                val least = AudioRecord.getMinBufferSize(quality.rate, CHANNEL, ENCODING)
                // The "communication" source is the one that comes with the phone's own
                // noise suppression and level control. On many phones it also cuts the sound
                // down to what a telephone carries, which would make HD pointless.
                val source = if (quality == Quality.HD) MediaRecorder.AudioSource.MIC
                    else MediaRecorder.AudioSource.VOICE_COMMUNICATION
                // Three seconds, so that nothing is lost while a large file is being written down.
                record = microphone(source, quality.rate, maxOf(least, quality.samples * 2 * 50))
                check(record.state == AudioRecord.STATE_INITIALIZED) { "The microphone is not available" }
                record.startRecording()
                val encoder = VoiceEncoder(quality)
                val pcm = ShortArray(quality.samples)
                var packets = 0
                while (wanted) {
                    if (packets == most) { end = MicEnd.MINUTE_UP; break }
                    var have = 0
                    while (have < pcm.size) {
                        val n = record.read(pcm, have, pcm.size - have)
                        check(n > 0) { "The microphone stopped ($n)" }
                        have += n
                    }
                    onLevel(loudness(pcm))
                    onPacket(encoder.encode(pcm))
                    packets++
                }
            } catch (t: Throwable) {
                Log.w("QFWalkie", "Recording failed: ${t.message}")
                end = MicEnd.MIC_FAILED
            } finally {
                runCatching { record?.stop() }
                record?.release()
                onStopped(end)
            }
        }
    }

    fun stop() { wanted = false }

    companion object {
        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        /** One minute. A button held by a pocket must not transmit all afternoon. */
        private const val MOST_PACKETS = 1_000
        const val MOST_MS = MOST_PACKETS * 60L
    }
}
