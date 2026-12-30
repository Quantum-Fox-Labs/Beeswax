package dev.quantumfox.walkie.video

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import dev.quantumfox.walkie.audio.loudness
import dev.quantumfox.walkie.core.Cutter
import dev.quantumfox.walkie.core.FilmWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Records one video and hands it out piece by piece while it is being recorded, where Android's
 * own recorder has nothing to give before the end. The pieces put together are an ordinary MP4.
 *
 * Ready once it is made: it throws if no encoder takes it. The camera draws on [surface], which
 * stays good until [release], as a camera gives up altogether when it is taken away too early.
 *
 * [onBroken] and all that is given to [start] are called on threads of its own. It never ends by
 * itself: also when it is full or broken it waits for [stop], or for [release].
 */
internal class FilmRecorder(private val size: Size, fps: Int, private val onBroken: (String) -> Unit) {

    val surface: Surface
    private val video: MediaCodec
    private val sound: MediaCodec

    init {
        val (encoder, onto) = pictureEncoder(size, fps)
        video = encoder
        surface = onto
        sound = try { soundEncoder() } catch (e: Exception) { encoder.release(); onto.release(); throw e }
    }

    /** What the encoders made, on its way to the one thread that writes. */
    private sealed interface Made {
        class PictureHeading(val bytes: ByteArray) : Made
        class SoundHeading(val bytes: ByteArray) : Made
        class Picture(val bytes: ByteArray, val key: Boolean, val timeUs: Long) : Made
        class Sound(val bytes: ByteArray) : Made
        /** One of the two encoders has nothing more. */
        data object Ended : Made
    }
    private val queue = LinkedBlockingQueue<Made>()

    private lateinit var onLevel: (Float) -> Unit
    private lateinit var onPiece: (ByteArray) -> Unit
    private lateinit var onFull: () -> Unit
    private lateinit var onDone: (Long, Boolean?) -> Unit
    private var startedAt = 0L
    private var turn = 0

    private var started = false
    private var finished = false
    private var released = false
    private var freed = false
    private val broken = AtomicBoolean()
    private val stopped = CountDownLatch(1)
    /** Until when the encoders may still give their last. 0 while recording. */
    @Volatile private var stopBy = 0L
    /** When the first picture was taken, by [System.nanoTime]: where the video begins. */
    @Volatile private var zeroNs = NOT_YET

    /**
     * Once only. [turn]: by how much the camera's picture is to be turned to be seen upright, the same for all of it. Whatever goes wrong comes through [onBroken]. The caller has checked for the microphone permission.
     * [onDone] says whether the encoders did well. False: nothing came of it, though it was held long
     * enough. Null: too short to tell, or [onBroken] has said so.
     */
    @Synchronized
    fun start(turn: Int, onLevel: (Float) -> Unit, onPiece: (ByteArray) -> Unit, onFull: () -> Unit, onDone: (lengthMs: Long, well: Boolean?) -> Unit) {
        check(!started && !released) { "Used already" }
        this.turn = turn
        this.onLevel = onLevel; this.onPiece = onPiece; this.onFull = onFull; this.onDone = onDone
        started = true
        startedAt = SystemClock.elapsedRealtime()
        val makers = listOf(thread(name = "walkie-film-picture") { watch() }, thread(name = "walkie-film-sound") { listen() })
        // Apart from the other two, so that neither the disk nor the line holds up what is seen and heard.
        thread(name = "walkie-film") {
            write()
            makers.forEach { it.join(FINISH_MS) }
            synchronized(this) { finished = true; if (released) free() }
        }
    }

    /** onDone follows, within about half a second, after the last piece. */
    @Synchronized
    fun stop() {
        if (!started || stopBy != 0L) return
        stopBy = SystemClock.elapsedRealtime() + FINISH_MS
        stopped.countDown()
    }

    /** Not to be used after this. While it is still finishing, it goes as soon as it has. */
    @Synchronized
    fun release() {
        stop()
        released = true
        if (!started || finished) free()
    }

    private fun free() {
        if (freed) return
        freed = true
        runCatching { video.release() }
        surface.release()
        // Otherwise the thread that used it has done so.
        if (!started) runCatching { sound.release() }
    }

    private fun late() = stopBy.let { it != 0L && SystemClock.elapsedRealtime() >= it }

    private fun broke(why: Throwable) {
        Log.w(TAG, "Film: ${why.javaClass.simpleName}: ${why.message}")
        if (stopBy == 0L && broken.compareAndSet(false, true)) onBroken("film: ${why.message}")
    }

    /** What an encoder has ready. True once it has given its last. */
    private inline fun MediaCodec.collect(info: MediaCodec.BufferInfo, waitUs: Long, heading: (ByteArray) -> Unit, each: (ByteArray) -> Unit): Boolean {
        while (true) {
            val at = dequeueOutputBuffer(info, waitUs)
            if (at == MediaCodec.INFO_TRY_AGAIN_LATER) return false
            // Some encoders give their heading with the format, some as a buffer, most in both ways.
            if (at == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = outputFormat
                val parts = listOf("csd-0", "csd-1").mapNotNull { format.getByteBuffer(it)?.duplicate()?.copied() }
                if (parts.isNotEmpty()) heading(parts.reduce { all, part -> all + part })
            }
            if (at < 0) continue
            val bytes = if (info.size > 0) getOutputBuffer(at)!!.copied() else ByteArray(0)
            val flags = info.flags
            releaseOutputBuffer(at, false)
            if (bytes.isNotEmpty()) if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) heading(bytes) else each(bytes)
            if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
        }
    }

    // ---- pictures ----

    private fun watch() {
        try {
            val info = MediaCodec.BufferInfo()
            val began = SystemClock.elapsedRealtime()
            var told = false
            var lastUs = -LEAST_APART_US
            while (!late()) {
                if (stopBy != 0L && !told) { video.signalEndOfInputStream(); told = true }
                val over = video.collect(info, WAIT_US, { queue += Made.PictureHeading(it) }) { bytes ->
                    val takenNs = takenNs(info.presentationTimeUs)
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 || nalsIn(bytes).any { it.type == NAL_KEY }
                    if (zeroNs == NOT_YET && key) zeroNs = takenNs
                    // Nothing can be made of what comes before the first whole picture.
                    if (zeroNs != NOT_YET) {
                        lastUs = maxOf((takenNs - zeroNs) / 1_000, lastUs + LEAST_APART_US)
                        queue += Made.Picture(bytes, key, lastUs)
                    }
                }
                if (over) { check(told) { "The pictures ended" }; break }
                check(told || zeroNs != NOT_YET || SystemClock.elapsedRealtime() - began < FIRST_WITHIN_MS) { "No picture came" }
            }
        } catch (t: Throwable) {
            broke(t)
        } finally {
            queue += Made.Ended
        }
    }

    /** What to add to the camera's stamps to have them by [System.nanoTime]. Null until the first. */
    private var apartNs: Long? = null
    private var byArrival = false

    /** Phones stamp pictures by one of two clocks, and a few by neither: then it is when they come out of the encoder. */
    private fun takenNs(stampUs: Long): Long {
        val now = System.nanoTime()
        val stamp = stampUs * 1_000
        fun fits(apart: Long) = abs(stamp + apart - now) < CLOCKS_APART_NS
        val apart = apartNs ?: listOf(0L, now - SystemClock.elapsedRealtimeNanos()).firstOrNull(::fits).also { apartNs = it }
        if (apart == null || !fits(apart)) byArrival = true
        return if (byArrival || apart == null) now else stamp + apart
    }

    // ---- sound ----

    private val soundInfo = MediaCodec.BufferInfo()
    private var fed = 0L
    /** How much had been [fed] when the encoder last gave something back. */
    private var fedThen = 0L

    @SuppressLint("MissingPermission")
    private fun listen() {
        var mic: AudioRecord? = null
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val least = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val on = AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(least, RATE * 2 * 3)).also { mic = it }
            check(on.state == AudioRecord.STATE_INITIALIZED) { "The microphone is not available" }
            on.startRecording()
            val pcm = ShortArray(FRAME)
            /** Heard before it was known when the first picture was taken. */
            val early = ArrayList<ShortArray>()
            var read = 0L
            /** Which sample goes with the first picture. */
            var first = NOT_YET
            while (stopBy == 0L) {
                val n = on.read(pcm, 0, pcm.size)
                check(n > 0) { "The microphone stopped ($n)" }
                read += n
                val heard = pcm.copyOf(n)
                onLevel(loudness(heard))
                if (first != NOT_YET) { encode(heard, first - (read - n)); continue }
                early += heard
                if (zeroNs == NOT_YET) continue
                first = firstSample(on, read, System.nanoTime())
                // The microphone came on after the camera did.
                if (first < 0) { encode(ShortArray(-first.toInt()), 0); first = 0 }
                var at = 0L
                for (one in early) { encode(one, first - at); at += one.size }
                early.clear()
            }
            runCatching { on.stop() }
            if (fed > 0) endSound()
        } catch (t: Throwable) {
            broke(t)
        } finally {
            mic?.release()
            runCatching { sound.release() }
            queue += Made.Ended
        }
    }

    /** [read] samples have been taken from the microphone, the last just now. Before the first there was: below zero. */
    private fun firstSample(mic: AudioRecord, read: Long, now: Long): Long {
        val wanted = zeroNs + SOUND_EARLY_US * 1_000
        val byReading = read + (wanted - now) * RATE / 1_000_000_000
        val stamp = AudioTimestamp()
        val known = mic.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
        val byStamp = if (known) stamp.framePosition + (wanted - stamp.nanoTime) * RATE / 1_000_000_000 else byReading
        // Some phones make their stamps up.
        return (if (abs(byStamp - byReading) < RATE / 2) byStamp else byReading).coerceIn(-3L * RATE, read + RATE)
    }

    /** All but the first [without] samples. From here on time is only counted, in samples. */
    private fun encode(pcm: ShortArray, without: Long) {
        var at = without.coerceIn(0, pcm.size.toLong()).toInt()
        val since = SystemClock.elapsedRealtime()
        while (at < pcm.size && !late()) {
            val into = sound.dequeueInputBuffer(WAIT_US)
            if (into >= 0) {
                val buffer = sound.getInputBuffer(into)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
                val n = minOf(FRAME, pcm.size - at, buffer.remaining())
                buffer.put(pcm, at, n)
                sound.queueInputBuffer(into, 0, n * 2, fed * 1_000_000 / RATE, 0)
                at += n
                fed += n
            }
            collectSound(0)
            // Without it there is no heading, and all of the video would be lost without a word.
            check(fed - fedThen < FIRST_WITHIN_MS * RATE / 1_000 + pcm.size && SystemClock.elapsedRealtime() - since < FIRST_WITHIN_MS) { "The sound does not come out" }
        }
    }

    private fun endSound() {
        var told = false
        while (!late()) {
            if (!told) {
                val into = sound.dequeueInputBuffer(WAIT_US)
                if (into >= 0) { sound.queueInputBuffer(into, 0, 0, fed * 1_000_000 / RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM); told = true }
            }
            if (collectSound(WAIT_US)) return
        }
    }

    private fun collectSound(waitUs: Long) = sound.collect(soundInfo, waitUs, { queue += Made.SoundHeading(it) }) { fedThen = fed; queue += Made.Sound(it) }

    // ---- writing ----

    private var film: FilmWriter? = null
    private var aac: ByteArray? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    /** Made before the heading could be written. */
    private val waiting = ArrayDeque<Made>()
    private val cutter = Cutter()
    /** Cut, and not handed out yet. */
    private val ready = ArrayDeque<ByteArray>()
    private var written = 0
    private var given = 0
    private var givenAt = 0L
    private var pictures = 0
    private var sounds = 0L
    private var lengthUs = 0L
    private var full = false

    private fun write() {
        try {
            var ended = 0
            while (true) {
                val last = stopBy != 0L && (ended == 2 || late())
                val next = if (last) queue.poll() else queue.poll(20, TimeUnit.MILLISECONDS)
                if (next == null) { if (last) break else continue }
                if (next === Made.Ended) ended++ else take(next)
            }
        } catch (t: Throwable) {
            broke(t)
        }
        stopped.await()
        // Also over what there is of one that broke off: that much can be watched.
        try { end() } catch (t: Throwable) { broke(t) }
        val heldMs = stopBy - FINISH_MS - startedAt
        val well = when { broken.get() -> null; pictures > 0 -> true; heldMs >= SURELY_MS -> false; else -> null }
        onDone((lengthUs / 1_000).coerceAtMost(VideoCamera.MOST_MS), well)
    }

    private fun take(next: Made) {
        when (next) {
            is Made.PictureHeading -> heading(next.bytes)
            is Made.SoundHeading -> if (aac == null) aac = next.bytes
            // The heading should have come before it, but may also be in front of the picture itself.
            is Made.Picture -> { if (next.key && (sps == null || pps == null)) heading(next.bytes); waiting += next }
            else -> waiting += next
        }
        val on = film ?: FilmWriter(size.width, size.height, turn, RATE, 1, aac ?: return, sps ?: return, pps ?: return).also { film = it; give(it.heading()) }
        while (waiting.isNotEmpty()) add(on, waiting.removeFirst())
    }

    private fun heading(annexB: ByteArray) = nalsIn(annexB).forEach {
        if (it.type == NAL_SPS && sps == null) sps = it
        if (it.type == NAL_PPS && pps == null) pps = it
    }

    private fun add(on: FilmWriter, next: Made) {
        if (full) return
        val timeUs = if (next is Made.Picture) next.timeUs else sounds * FRAME * 1_000_000 / RATE
        val bytes = when (next) { is Made.Picture -> next.bytes.size; is Made.Sound -> next.bytes.size; else -> return }
        if (timeUs >= VideoCamera.MOST_MS * 1_000 || written + bytes > MOST_BYTES || given + ready.size >= MOST_PIECES) {
            full = true
            if (stopBy == 0L) onFull()
            return
        }
        if (next is Made.Picture) {
            val box = on.picture(next.bytes, next.key, timeUs) ?: return
            pictures++
            lengthUs = maxOf(lengthUs, timeUs)
            give(box)
        } else if (next is Made.Sound) {
            val box = on.sound(next.bytes)
            sounds++
            lengthUs = maxOf(lengthUs, sounds * FRAME * 1_000_000 / RATE)
            give(box)
        }
    }

    /** Whether it is long enough to have been meant. Until then nothing goes out. */
    private fun meant() = pictures > 0 && lengthUs >= LEAST_US

    private fun give(bytes: ByteArray) {
        written += bytes.size
        ready += cutter.add(bytes)
        if (!meant()) return
        // Whole pieces cost the least, but they must not wait long for the rest of one.
        if (ready.isEmpty() && SystemClock.elapsedRealtime() - givenAt >= EVERY_MS) cutter.flush()?.let { ready += it }
        handOut()
    }

    private fun handOut() {
        if (ready.isEmpty()) return
        // Taken off first, so that none goes twice when one of them could not be kept.
        while (ready.isNotEmpty()) { given++; onPiece(ready.removeFirst()) }
        givenAt = SystemClock.elapsedRealtime()
    }

    private fun end() {
        val on = film ?: return
        if (!meant()) return
        give(on.end())
        cutter.flush()?.let { ready += it }
        handOut()
        Log.i(TAG, "Film: $written bytes in $given pieces, $pictures pictures, ${lengthUs / 1_000} ms")
    }

    private companion object {
        const val TAG = "QFWalkie"
        /** Held for that long, there is always a picture in it. */
        const val SURELY_MS = 1_000L
        const val AVC = MediaFormat.MIMETYPE_VIDEO_AVC
        const val AAC = MediaFormat.MIMETYPE_AUDIO_AAC
        const val VIDEO_BITS = 200_000
        const val SOUND_BITS = 24_000
        const val RATE = 16_000
        /** Samples in one packet of AAC. */
        const val FRAME = 1_024
        /**
         * An AAC encoder puts a little silence in front of the first sound, so that much less is
         * recorded there. A guess at about half of what is usual: to be measured by filming a clap.
         */
        const val SOUND_EARLY_US = 64_000L
        /** With the index and the last piece this stays within what a note can hold. */
        const val MOST_PIECES = 1_080
        const val MOST_BYTES = 1_400_000
        const val LEAST_US = 500_000L
        const val EVERY_MS = 200L
        const val FINISH_MS = 500L
        const val FIRST_WITHIN_MS = 3_000L
        const val WAIT_US = 10_000L
        const val LEAST_APART_US = 1_000L
        const val CLOCKS_APART_NS = 2_000_000_000L
        const val NOT_YET = Long.MIN_VALUE
        const val NAL_KEY = 5
        const val NAL_SPS = 7
        const val NAL_PPS = 8

        val ByteArray.type get() = this[0].toInt() and 31

        fun ByteBuffer.copied() = ByteArray(remaining()).also { get(it) }

        /** What is between the start codes, without them. */
        fun nalsIn(annexB: ByteArray): List<ByteArray> {
            val starts = ArrayList<Int>()
            var i = 0
            while (i + 2 < annexB.size) {
                if (annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0 && annexB[i + 2].toInt() == 1) { i += 3; starts += i } else i++
            }
            return starts.mapIndexedNotNull { n, from ->
                // A zero before the next start code belongs to that, or is padding.
                var to = if (n + 1 < starts.size) starts[n + 1] - 3 else annexB.size
                while (to > from && annexB[to - 1].toInt() == 0) to--
                if (to > from) annexB.copyOfRange(from, to) else null
            }
        }

        /** Encoders differ in what they put up with, so each time with less asked of them. Started already, as some only refuse then. */
        fun pictureEncoder(size: Size, fps: Int): Pair<MediaCodec, Surface> {
            var why: Exception? = null
            for (step in 1..3) {
                val codec = MediaCodec.createEncoderByType(AVC)
                var onto: Surface? = null
                try {
                    codec.configure(pictureFormat(codec, size, fps, step), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    val made = codec.createInputSurface()
                    onto = made
                    codec.start()
                    return codec to made
                } catch (e: Exception) {
                    Log.w(TAG, "Film encoder, step $step: ${e.javaClass.simpleName}: ${e.message}")
                    why = e
                    codec.release()
                    onto?.release()
                }
            }
            throw IllegalStateException("No encoder for ${size.width}x${size.height}", why)
        }

        private fun pictureFormat(codec: MediaCodec, size: Size, fps: Int, step: Int) = MediaFormat.createVideoFormat(AVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITS)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            if (step <= 2) {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            if (step == 1) {
                // Android takes no profile without a level. This one has room for 640 x 480 at 30.
                setInteger(MediaFormat.KEY_PROFILE, CodecProfileLevel.AVCProfileBaseline)
                setInteger(MediaFormat.KEY_LEVEL, CodecProfileLevel.AVCLevel3)
                setInteger(MediaFormat.KEY_LATENCY, 1)
                val offers = codec.codecInfo.getCapabilitiesForType(AVC).encoderCapabilities
                if (offers?.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_CBR) == true) setInteger(MediaFormat.KEY_BITRATE_MODE, EncoderCapabilities.BITRATE_MODE_CBR)
            }
        }

        fun soundEncoder(): MediaCodec {
            val format = MediaFormat.createAudioFormat(AAC, RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, SOUND_BITS)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME * 2)
            }
            val codec = MediaCodec.createEncoderByType(AAC)
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                return codec
            } catch (e: Exception) { codec.release(); throw e }
        }
    }
}
