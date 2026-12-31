package dev.quantumfox.walkie.audio

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * The loudspeaker, open from the first sound to [close]. [onLost] is called, on the main
 * thread, when a call or another app takes the sound over.
 */
internal class Speaker(
    private val audio: AudioManager, private val onLevel: (Float) -> Unit, onLost: (() -> Unit)? = null,
    private val rate: Int = VoiceFormat.PLAY_RATE,
) {
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes)
        .apply {
            // Only asked to be softer, as for a notification or by our own next Speaker, it plays on.
            if (onLost != null) setOnAudioFocusChangeListener({ change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) onLost()
            }, Handler(Looper.getMainLooper()))
        }
        .build()
    private var track: AudioTrack
    private var rules = Speaker.rules

    init {
        track = open()
        audio.requestAudioFocus(focus)
        try {
            track.play()
        } catch (t: Throwable) {
            // Nobody has this yet, so nobody else could close it.
            close(atOnce = true)
            throw t
        }
    }

    private fun open(): AudioTrack {
        val format = AudioFormat.Builder()
            .setSampleRate(rate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val least = AudioTrack.getMinBufferSize(
            rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        return AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(least, rate * 2 / 4))
            .build()
    }

    /**
     * Android asks only as a sound begins whether other apps may record it. So when that has been
     * switched, this begins anew. What was still in the queue, less than half a second, is lost.
     */
    private fun obey() {
        val now = Speaker.rules
        if (rules == now) return
        rules = now
        val next = open()
        val old = track
        track = next
        before = written
        stamped = false
        stampAskedAt = 0L
        runCatching { old.pause() }
        old.release()
        next.play()
    }

    /** Levels of what is queued but not heard yet, and where in the sound they belong. */
    private val ahead = ArrayDeque<Pair<Long, Float>>()
    private var written = 0L
    /** How much of that went to a track that [obey] has put away. */
    private var before = 0L

    fun write(pcm: ShortArray, level: Float) {
        obey()
        ahead += written to level
        written += pcm.size
        val n = track.write(pcm, 0, pcm.size)
        check(n >= 0) { "The loudspeaker stopped ($n)" }
        tellLevels()
    }

    /** As much of [pcm] after [from] as there is room for, without waiting. Answers how much that was. */
    fun push(pcm: ShortArray, from: Int, level: Float): Int {
        obey()
        val n = track.write(pcm, from, pcm.size - from, AudioTrack.WRITE_NON_BLOCKING)
        check(n >= 0) { "The loudspeaker stopped ($n)" }
        if (n > 0) ahead += written to level
        written += n
        tellLevels()
        return n
    }

    private fun tellLevels() {
        // Shown as it is heard, not a quarter of a second before.
        val heard = head
        while (ahead.isNotEmpty() && ahead.first().first <= heard) onLevel(ahead.removeFirst().second)
    }

    /** Samples Android has taken out of the queue. They are heard a little later. */
    private val head get() = before + (track.playbackHeadPosition.toLong() and 0xFFFFFFFFL)

    /** How long what Android still has in its queue will last. */
    val inHandMs: Long get() = (written - head).coerceAtLeast(0) * 1000 / rate

    private val stamp = AudioTimestamp()
    private var stamped = false
    private var stampAskedAt = 0L
    private var heardMost = 0L

    /**
     * How much of what was written has been heard. It only ever rises, and stands still when
     * there is nothing left to play.
     */
    val heardMs: Long get() {
        val now = System.nanoTime()
        // Costly on some phones, and in between it can be reckoned.
        if (stampAskedAt == 0L || now - stampAskedAt > 100_000_000L) {
            stampAskedAt = now
            stamped = track.getTimestamp(stamp)
        }
        val taken = head
        var heard = taken
        val age = now - stamp.nanoTime
        if (stamped && age in 0..1_000_000_000L) {
            val at = minOf(taken, before + stamp.framePosition + age * rate / 1_000_000_000L)
            // More than a second behind is not a slow headphone but a phone that answers nonsense.
            if (at >= taken - rate) heard = at
        }
        heardMost = maxOf(heardMost, minOf(heard, written))
        return heardMost * 1000 / rate
    }

    /** Lets what is already queued be heard, unless [atOnce]. */
    fun close(atOnce: Boolean = false) {
        runCatching { if (atOnce) track.pause() else { track.stop(); SystemClock.sleep(300) } }
        try { track.release() } finally { audio.abandonAudioFocusRequest(focus) }
    }

    companion object {
        @Volatile private var rules = 0

        /** Whether other apps may record what is heard has been switched, and it is to count for what is playing too. */
        fun rulesChanged() { synchronized(this) { rules++ } }
    }
}
