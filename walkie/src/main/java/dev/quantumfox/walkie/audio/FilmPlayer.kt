package dev.quantumfox.walkie.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioFormat
import android.media.AudioManager
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import dev.quantumfox.walkie.core.FilmPlayout
import dev.quantumfox.walkie.core.FilmReader
import dev.quantumfox.walkie.core.FilmSink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * Plays a video while it is still being recorded on the other phone, or one of the same make that is here already.
 *
 * Whether it is shown at all is asked once, as it starts: [claim]. It begins when [voiceIdle] says
 * that nobody's speech is being played or waiting, and from then on speech waits for it, by way of
 * [sounding]. It does not ask again, so the two can never wait for each other.
 *
 * [onShown] is told once some of it has been seen, and [onOver] once for every video that was
 * claimed, when everything it used has been let go. Both come on the thread that plays.
 */
internal class FilmPlayer(
    context: Context,
    private val claim: (contactId: String, note: String) -> Boolean,
    private val voiceIdle: () -> Boolean,
    private val onLevel: (Float) -> Unit,
    private val onShown: (note: String) -> Unit,
    private val onOver: (note: String, how: Over) -> Unit,
    /** Somebody's speech waits for this to be over, so it is not to stand still for long. Asked as well while it has not [begun] to sound. */
    private val othersWait: (begun: Boolean) -> Boolean = { begun -> begun && !voiceIdle() },
    /** How much has to be in hand before it begins. */
    private val startWithMs: Long = 1_500,
    /** Or this much, if it comes as fast as it plays. */
    private val soonMs: Long = startWithMs,
) : FilmSink {

    enum class Over {
        /** To its end. Whether the volume was at zero is for whoever is told to ask. */
        WATCHED,
        /** Somebody or something on this phone ended it. */
        STOPPED,
        /** The line, or this phone, could not manage it. */
        BROKEN,
    }

    /** [size] is as it is to be seen, turned upright; null until its first bytes are here. [stalled]: it waits for the line. */
    class Live(val contactId: String, val noteId: String, val size: Size?, val stalled: Boolean)

    private val _live = MutableStateFlow<Live?>(null)
    val live: StateFlow<Live?> = _live.asStateFlow()

    private val _sounding = MutableStateFlow<String?>(null)
    /** Whose video is coming out of the loudspeaker, also while it waits for the line halfway. */
    val sounding: StateFlow<String?> = _sounding.asStateFlow()

    /** How much of the one that is [sounding] has been heard. */
    @Volatile var heardMs = 0L
        private set

    /** There is none, nor one of which it is being asked whether it is to be shown. */
    val idle: Boolean get() = synchronized(lock) { clips.isEmpty() }

    /** Where it is to be seen, by note. The screen sets it when [live] has a size, and takes it away when that view goes. */
    @Volatile var picture: Pair<String, Surface>? = null

    private val app = context.applicationContext
    private val audio = context.getSystemService(AudioManager::class.java)

    /** All but [stopped] only under [lock]. */
    private class Clip(val contactId: String, val note: String) {
        val pieces = ArrayList<ByteArray>()
        var claimed = false
        var ended = false
        var whole = false
        @Volatile var stopped = false
    }

    private class Chunk(val pcm: ShortArray, val level: Float)

    private val lock = Object()
    private val clips = ArrayDeque<Clip>()
    private var worker: Thread? = null

    override fun started(contactId: String, note: String) {
        val clip = Clip(contactId, note)
        synchronized(lock) {
            val first = clips.firstOrNull()
            if (first != null && (clips.size >= MOST_CLIPS || first.contactId != contactId || !(first.ended || first.stopped))) return
            clips += clip
        }
        // Already in the list, so that a stop() that comes while this is being asked counts for it too.
        var claimed = false
        try {
            claimed = claim(contactId, note)
        } finally {
            synchronized(lock) {
                if (claimed) {
                    clip.claimed = true
                    if (clips.first() === clip) show(clip, null, false)
                    if (worker == null) worker = thread(name = "walkie-live") { work() }
                } else {
                    clips.remove(clip)
                }
            }
        }
    }

    override fun pieces(contactId: String, note: String, pieces: List<ByteArray>) {
        synchronized(lock) {
            val clip = clips.firstOrNull { it.note == note && !it.stopped && !it.ended } ?: return
            clip.pieces += pieces
            lock.notifyAll()
        }
    }

    override fun ended(contactId: String, note: String, whole: Boolean) {
        synchronized(lock) {
            val clip = clips.firstOrNull { it.note == note && !it.ended } ?: return
            clip.ended = true
            clip.whole = whole
            lock.notifyAll()
        }
    }

    /** Off the screen now, and quiet a moment later: what one person sent, or everything. */
    fun stop(contactId: String? = null) {
        synchronized(lock) {
            for (clip in clips) if (contactId == null || clip.contactId == contactId) {
                clip.stopped = true
                clip.pieces.clear()
                if (_live.value?.noteId == clip.note) _live.value = null
            }
            lock.notifyAll()
        }
    }

    /** Everything, but only if it is still this one that plays. */
    private fun stop(which: Clip) {
        synchronized(lock) { if (clips.firstOrNull() === which) stop() }
    }

    /** Never after it has been stopped. */
    private fun show(clip: Clip, size: Size?, stalled: Boolean) {
        synchronized(lock) { if (!clip.stopped) _live.value = Live(clip.contactId, clip.note, size, stalled) }
    }

    private fun work() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        while (true) {
            val clip = synchronized(lock) {
                val next = clips.firstOrNull { it.claimed }
                if (next == null) worker = null
                else if (_live.value?.noteId != next.note) show(next, null, false)
                next
            } ?: return
            val how = Turn(clip).play()
            synchronized(lock) {
                clips.remove(clip)
                if (_live.value?.noteId == clip.note) _live.value = null
            }
            runCatching { onOver(clip.note, how) }.onFailure { Log.w(TAG, "Live video: ${it.message}") }
        }
    }

    /** One video, from its first byte to its end. Used on the worker only. */
    private inner class Turn(private val clip: Clip) {
        private val since = now()
        private val reader = FilmReader()
        private val playout = FilmPlayout(startWithMs, soonMs = soonMs)
        private val info = MediaCodec.BufferInfo()
        private var heading: FilmReader.Part.Heading? = null
        private var size: Size? = null
        private var stalled = false
        /** The end of the file has been reached, whether or not they have said so yet. */
        private var complete = false
        /** Nothing more is coming, for one reason or the other. */
        private var closed = false
        private var endTold = false
        private var callAskedAt = 0L

        // The sound. All of it is decoded as it comes: a whole video is less than a megabyte.
        private var ear: MediaCodec? = null
        private val frames = ArrayDeque<FilmReader.Part.Sound>()
        private val chunks = ArrayDeque<Chunk>()
        private var rate = 0
        private var channels = 0
        /** Samples decoded, samples given to the loudspeaker, and how many of those are of the first chunk. */
        private var decoded = 0L
        private var pushed = 0L
        private var from = 0
        private var earClosed = false
        private var earDone = false
        private var earAt = 0L

        // The pictures.
        private var eye: MediaCodec? = null
        private var onto: Surface? = null
        private val pictures = ArrayDeque<FilmReader.Part.Picture>()
        /** Given to the decoder since the last key picture: another decoder would have to begin with them. */
        private val sinceKey = ArrayList<FilmReader.Part.Picture>()
        private var lastPictureMs = 0L
        private var eyeClosed = false
        private var held = -1
        private var heldUs = 0L
        private var nowhereSince = 0L
        private var tries = 0
        private var tryAt = 0L

        // The clock, which is the loudspeaker.
        private var speaker: Speaker? = null
        private var hereMs = 0L
        private var heardMs = 0L
        private var movedAt = 0L
        private var voiceSince = 0L
        private var told = false

        private var begunAfter = 0L
        private var stalls = 0
        private var seen = 0
        private var late = 0

        fun play(): Over {
            // The headphones have gone, and the sound is about to come out of the loudspeaker.
            val unplugged = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = stop(clip)
            }
            var how = Over.STOPPED
            try {
                app.registerReceiver(unplugged, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
                while (!clip.stopped) {
                    val over = step(now())
                    if (over != null) { how = over; break }
                    synchronized(lock) { if (!clip.stopped && clip.pieces.isEmpty()) lock.wait(if (speaker != null) BUSY_MS else IDLE_MS) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Live video: ${t.javaClass.simpleName}: ${t.message}")
                how = if (clip.stopped) Over.STOPPED else Over.BROKEN
            } finally {
                close()
                runCatching { app.unregisterReceiver(unplugged) }
            }
            Log.i(TAG, "Live video: $how, begun after $begunAfter ms, $heardMs ms heard, $stalls stalls, $seen pictures shown, $late late")
            return how
        }

        /** Nothing in here waits for anything. Answers once it is over. */
        private fun step(now: Long): Over? {
            // Nothing tells us of a call, on older phones.
            if (now - callAskedAt >= CALL_MS) {
                callAskedAt = now
                if (audio.mode != AudioManager.MODE_NORMAL) { stop(clip); return Over.STOPPED }
            }
            val news = take(now)
            hear(now)
            see(now)
            reckon(now, news)

            val next = playout.next(played(now), now, othersWait = othersWait(speaker != null))
            when (next) {
                FilmPlayout.Next.OVER -> {
                    // Whole, and yet there was nothing in it that could be played.
                    if (speaker == null) return Over.BROKEN
                    if (!told) { told = true; onShown(clip.note) }
                    return Over.WATCHED
                }
                FilmPlayout.Next.GIVE_UP -> return Over.BROKEN
                FilmPlayout.Next.WAIT -> movedAt = now
                FilmPlayout.Next.PLAY -> {
                    if (speaker == null) begin(now)
                    push(now)
                }
            }
            if (!told && heardMs >= SHOWN_AFTER_MS) { told = true; onShown(clip.note) }

            // At its very end there is nothing more to wait for, only their word that this was all.
            val waits = next == FilmPlayout.Next.WAIT && !complete && (speaker != null || now - since > SLOW_MS)
            if (waits != stalled) {
                stalled = waits
                if (waits && speaker != null) { stalls++; onLevel(0f) }
                show(clip, size, stalled)
            }
            return null
        }

        private fun take(now: Long): Boolean {
            val (pieces, ended) = synchronized(lock) { clip.pieces.toList().also { clip.pieces.clear() } to clip.ended }
            for (piece in pieces) {
                if (complete) break
                for (part in reader.feed(piece)) when (part) {
                    is FilmReader.Part.Heading -> {
                        heading = part
                        ear = decoder(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, part.rate, part.channels).apply {
                            setByteBuffer("csd-0", ByteBuffer.wrap(part.aac))
                            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MOST_SOUND)
                        }, null)
                        nowhereSince = now
                        size = (if (part.turn % 180 == 0) Size(part.width, part.height) else Size(part.height, part.width)).also { show(clip, it, stalled) }
                    }
                    is FilmReader.Part.Picture -> { pictures += part; lastPictureMs = part.timeUs / 1000 }
                    is FilmReader.Part.Sound -> frames += part
                    FilmReader.Part.End -> complete = true
                }
            }
            closed = complete || ended
            return pieces.isNotEmpty()
        }

        // ---- sound ----

        private fun hear(now: Long) {
            val ear = ear ?: return
            if (earDone) return
            while (frames.isNotEmpty()) {
                val i = ear.dequeueInputBuffer(0)
                if (i < 0) break
                val next = frames.removeFirst()
                ear.give(i, next.frame, next.timeUs, 0)
            }
            if (closed && !earClosed && frames.isEmpty() && ear.giveEnd()) { earClosed = true; earAt = now }
            while (true) {
                val i = ear.dequeueOutputBuffer(info, 0)
                if (i == MediaCodec.INFO_TRY_AGAIN_LATER) break
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) comesAs(ear.outputFormat)
                if (i < 0) continue
                earAt = now
                if (rate == 0) comesAs(ear.outputFormat)
                if (info.size > 0) {
                    val sound = ear.getOutputBuffer(i)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
                    val pcm = ShortArray(sound.remaining() / channels) {
                        var sum = 0
                        repeat(channels) { sum += sound.get() }
                        (sum / channels).toShort()
                    }
                    if (pcm.isNotEmpty()) { chunks += Chunk(pcm, loudness(pcm)); decoded += pcm.size }
                    // Little of a file can be hours of silence. What this app records is far shorter.
                    check(ms(decoded) <= MOST_SOUND_MS) { "Too much sound" }
                }
                ear.releaseOutputBuffer(i, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { earDone = true; break }
            }
            // Not every decoder says that it has come to the end.
            if (earClosed && now - earAt > LAST_SOUND_MS) earDone = true
        }

        /** What the decoder makes of it, which need not be what the file says. */
        private fun comesAs(format: MediaFormat) {
            val newRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val newChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            check(newRate > 0 && newChannels > 0) { "No such sound" }
            check(decoded == 0L || newRate == rate) { "The sound changed halfway" }
            check(!format.containsKey(MediaFormat.KEY_PCM_ENCODING) || format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT) { "Not 16 bits" }
            rate = newRate
            channels = newChannels
        }

        /** Everything there will ever be has been decoded. */
        private val soundDone get() = closed && (heading == null || earDone)

        private fun ms(samples: Long) = if (rate == 0) 0L else samples * 1000 / rate

        /** Tells [playout] how much is here: as far as there are both sound and pictures, or at the end, all the sound. */
        private fun reckon(now: Long, news: Boolean) {
            val here = if (soundDone) ms(decoded) else minOf(ms(decoded), lastPictureMs)
            if (news || here != hereMs) playout.arrived(here, now)
            hereMs = here
            if (endTold || !soundDone) return
            val (ended, whole) = synchronized(lock) { clip.ended to clip.whole }
            if (!ended) return
            endTold = true
            playout.ended(whole && complete)
        }

        /** The next to go to the loudspeaker. No further than there are pictures to go with it. */
        private fun due(): Chunk? = chunks.firstOrNull()?.takeIf { soundDone || ms(pushed - from + it.pcm.size) <= hereMs }

        /** How far it has been heard. [heardMs] is that to the letter, and the clock for the pictures. */
        private fun played(now: Long): Long {
            val speaker = speaker ?: return 0
            val heard = minOf(speaker.heardMs, ms(pushed))
            if (heard != heardMs) { heardMs = heard; this@FilmPlayer.heardMs = heard; movedAt = now }
            // Android leaves the last few milliseconds lying until more comes, so nothing left to give it counts as run dry.
            val dry = due() == null && (heard >= ms(pushed) - TAIL_MS || now - movedAt > STUCK_MS)
            return if (dry) hereMs else heard
        }

        private fun begin(now: Long) {
            if (eye == null || clip.stopped) return
            if (!voiceIdle()) {
                if (voiceSince == 0L) voiceSince = now
                check(now - voiceSince <= VOICE_WITHIN_MS) { "Somebody went on speaking" }
                return
            }
            this@FilmPlayer.heardMs = 0
            // First this, so that speech arriving from here on waits. What came just before it goes first.
            _sounding.value = clip.contactId
            if (!voiceIdle()) { _sounding.value = null; return }
            speaker = Speaker(audio, onLevel, onLost = { stop(clip) }, rate = rate)
            movedAt = now
            begunAfter = now - since
        }

        private fun push(now: Long) {
            val speaker = speaker ?: return
            while (true) {
                val next = due() ?: break
                val n = speaker.push(next.pcm, from, next.level)
                from += n
                pushed += n
                if (from < next.pcm.size) break
                chunks.removeFirst()
                from = 0
            }
            // Silence behind the last of it, or a loudspeaker that waits until its queue is full would keep it.
            if (soundDone && chunks.isEmpty()) speaker.push(SILENCE, 0, 0f)
            check(now - movedAt <= STANDS_STILL_MS) { "The loudspeaker stands still" }
        }

        // ---- pictures ----

        /**
         * The view it is shown in may go at any moment, and another may come: then so does the
         * decoder, and the sound just goes on. One that is still busy with a view that has gone
         * fails, which is no reason to give up as long as there may be another.
         */
        private fun see(now: Long) {
            if (heading == null) return
            val there = picture?.takeIf { it.first == clip.note }?.second
            if (there !== onto) {
                blind()
                onto = there
                nowhereSince = now
                tries = 0
                tryAt = 0
            }
            if (there == null) return check(now - nowhereSince <= SURFACE_WITHIN_MS) { "Nowhere to show it" }
            if (eye == null && now < tryAt) return
            try {
                val using = eye ?: open(there).also { eye = it }
                feed(using)
                render(using)
            } catch (e: Exception) {
                blind()
                if (++tries >= MOST_TRIES) throw e
                tryAt = now + TRY_AGAIN_MS
            }
        }

        private fun open(there: Surface): MediaCodec {
            val about = heading!!
            // After a while without a view: no need to decode more than leads up to now.
            val start = pictures.indexOfLast { it.key && it.timeUs <= heardMs * 1000 }
            if (start > 0) repeat(start) { pictures.removeFirst() }
            return decoder(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, about.width, about.height).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(START + about.sps))
                setByteBuffer("csd-1", ByteBuffer.wrap(START + about.pps))
                setInteger(MediaFormat.KEY_ROTATION, about.turn)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MOST_PICTURE)
            }, there)
        }

        private fun feed(eye: MediaCodec) {
            while (pictures.isNotEmpty()) {
                val next = pictures.first()
                // Without a key picture before it, it is only smears.
                if (!next.key && sinceKey.isEmpty()) { pictures.removeFirst(); continue }
                val i = eye.dequeueInputBuffer(0)
                if (i < 0) return
                pictures.removeFirst()
                if (next.key) sinceKey.clear()
                sinceKey += next
                eye.give(i, next.annexB, next.timeUs, if (next.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            }
            if (closed && !eyeClosed) eyeClosed = eye.giveEnd()
        }

        private fun render(eye: MediaCodec) {
            while (true) {
                if (held < 0) {
                    val i = eye.dequeueOutputBuffer(info, 0)
                    if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return
                    if (i < 0) continue
                    if (info.size == 0 && info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return eye.releaseOutputBuffer(i, false)
                    held = i
                    heldUs = info.presentationTimeUs
                }
                val lateUs = heardMs * 1000 - heldUs
                if (speaker == null || lateUs < 0) return
                val i = held
                held = -1
                val inTime = lateUs <= LATE_US
                if (inTime) seen++ else late++
                eye.releaseOutputBuffer(i, inTime)
            }
        }

        /** Without a decoder, but with all that the next one needs. */
        private fun blind() {
            val old = eye ?: return
            eye = null
            held = -1
            eyeClosed = false
            pictures.addAll(0, sinceKey)
            sinceKey.clear()
            runCatching { old.release() }
        }

        // ----

        /** The sound first: that is what somebody who stops it is waiting for. */
        private fun close() {
            speaker?.let { out ->
                runCatching { onLevel(0f) }
                runCatching { out.close(atOnce = clip.stopped) }
            }
            speaker = null
            _sounding.value = null
            blind()
            runCatching { ear?.release() }
            ear = null
        }
    }

    private fun now() = SystemClock.elapsedRealtime()

    private fun decoder(format: MediaFormat, onto: Surface?): MediaCodec {
        val made = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        try {
            made.configure(format, onto, null, 0)
            made.start()
        } catch (t: Throwable) {
            runCatching { made.release() }
            throw t
        }
        return made
    }

    private fun MediaCodec.give(i: Int, bytes: ByteArray, timeUs: Long, flags: Int) {
        val into = getInputBuffer(i)!!
        check(into.remaining() >= bytes.size) { "Too large for the decoder" }
        into.put(bytes)
        queueInputBuffer(i, 0, bytes.size, timeUs, flags)
    }

    /** False if there is no room for it yet. */
    private fun MediaCodec.giveEnd(): Boolean {
        val i = dequeueInputBuffer(0)
        if (i >= 0) queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        return i >= 0
    }

    private companion object {
        const val TAG = "QFWalkie"
        /** The one that plays and one after it, from the same person. */
        const val MOST_CLIPS = 2
        const val BUSY_MS = 5L
        const val IDLE_MS = 20L
        const val CALL_MS = 200L
        const val SHOWN_AFTER_MS = 300L
        /** Before it has begun, that much waiting is still nothing to speak of. */
        const val SLOW_MS = 4_000L
        const val SURFACE_WITHIN_MS = 3_000L
        const val VOICE_WITHIN_MS = 30_000L
        const val TAIL_MS = 60L
        const val STUCK_MS = 500L
        const val STANDS_STILL_MS = 5_000L
        const val LAST_SOUND_MS = 1_000L
        private const val MOST_SOUND_MS = 65_000L
        const val LATE_US = 60_000L
        const val MOST_TRIES = 3
        const val TRY_AGAIN_MS = 500L
        /** As much as FilmReader lets through, and some. */
        const val MOST_SOUND = 8 * 1024
        const val MOST_PICTURE = 300 * 1024
        val START = byteArrayOf(0, 0, 0, 1)
        val SILENCE = ShortArray(1024)
    }
}
