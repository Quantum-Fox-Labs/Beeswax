package dev.quantumfox.walkie.audio

import android.content.Context
import android.media.AudioManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dev.quantumfox.walkie.core.Playout
import dev.quantumfox.walkie.core.Quality
import dev.quantumfox.walkie.core.VoiceSink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin

/**
 * Plays what arrives, out loud, as a walkie-talkie does.
 *
 * It holds back while [holdWhile] says so (this phone is talking, or in a call) and plays
 * what it held afterwards. Whether somebody should be heard at all is asked once, as they
 * start: see [allowed]. [onOver] is told of each note once its turn is over, and whether all of
 * it came out: not if nothing more arrived for too long, or the phone could not play it. Also whether
 * it was audible, and not played with the volume at zero.
 */
internal class VoicePlayer(
    context: Context,
    private val allowed: (String) -> Boolean,
    private val onLevel: (Float) -> Unit,
    private val onOver: (noteId: String, whole: Boolean, audible: Boolean) -> Unit,
    /** After [hush] not even what the loudspeaker has in hand, half a second, is heard. */
    private val sharp: Boolean = false,
    /** Somebody's speech, heard elsewhere, waits for this to be over, so it is not to stand still for long. */
    private val othersWait: () -> Boolean = { false },
    private val holdWhile: () -> Boolean,
) : VoiceSink {

    private val audio = context.getSystemService(AudioManager::class.java)
    private val playout = Playout()
    private val skipping = HashSet<String>()
    private val lock = Object()
    private var worker: Thread? = null
    @Volatile private var wanted = false
    @Volatile private var hushed = false

    private val _playing = MutableStateFlow<String?>(null)
    /** Whose voice is coming out of the loudspeaker. */
    val playing: StateFlow<String?> = _playing.asStateFlow()

    /** Nobody to be played nor expected, and the last one, with the beep after it, has died away. */
    val idle: Boolean get() = playout.empty && _playing.value == null

    /** Packets still to be played. */
    val waiting: Int get() = playout.waiting

    /** See [Playout.expects]. */
    fun expects(contactId: String): Boolean = playout.expects(contactId)

    fun start() = synchronized(lock) {
        if (worker != null) return
        wanted = true
        worker = thread(name = "walkie-speaker") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            loop()
        }
    }

    fun stop() {
        val old = synchronized(lock) {
            wanted = false
            lock.notifyAll()
            worker.also { worker = null }
        }
        old?.join(2_000)
    }

    override fun started(contactId: String, note: String?): Boolean {
        // With a minute and more still to be played, it is better kept whole for later.
        val heard = allowed(contactId) && playout.waiting < MOST_WAITING
        if (heard) {
            hushed = false
            synchronized(lock) { skipping -= contactId }
            playout.start(contactId, now(), note)
        } else {
            synchronized(lock) { skipping += contactId }
        }
        wake()
        // With the volume at zero it is played, as somebody may turn it up, but it stays new.
        return heard && audible
    }

    override fun packet(contactId: String, packet: ByteArray) {
        if (synchronized(lock) { contactId in skipping }) return
        playout.packet(contactId, packet, now())
        wake()
    }

    override fun ended(contactId: String) { playout.end(contactId); wake() }
    override fun dropped(contactId: String) { playout.drop(contactId); wake() }

    /** Quiet at once, from one person or from everybody. See [Playout.hush]. */
    fun hush(contactId: String?): List<String> { hushed = true; return playout.hush(contactId).also { wake() } }

    /** Quiet at once from everybody but [contactId]. */
    fun hushOthers(contactId: String?): List<String> = playout.hushOthers(contactId).also { wake() }

    private val audible get() = audio.getStreamVolume(AudioManager.STREAM_MUSIC) != 0

    private fun now() = SystemClock.elapsedRealtime()

    /** Look again now: something has arrived, or [holdWhile] may have changed its mind. */
    fun wake() = synchronized(lock) { lock.notifyAll() }

    private fun loop() {
        var out: Speaker? = null
        var decoder: VoiceDecoder? = null
        var current: String? = null
        var failed = false
        // For the log only: how often nothing was heard in the middle for want of more, and how long at most.
        var heard = false
        var silentFrom: Long? = null
        var gaps = 0
        var longest = 0L
        fun quiet() {
            if (out != null) onLevel(0f)
            out?.close(atOnce = sharp && hushed)
            out = null
            _playing.value = null
        }
        while (wanted) {
            try {
                // Nothing to play comes first: a call can last an hour.
                if (!playout.empty && holdWhile()) {
                    quiet()
                    synchronized(lock) { if (wanted) lock.wait(HOLD_MS) }
                    continue
                }
                when (val next = playout.next(now(), othersWait())) {
                    is Playout.Next.Play -> {
                        val speaker = out ?: Speaker(audio, onLevel).also { out = it }
                        if (current != next.contactId || decoder == null) {
                            current = next.contactId
                            decoder = VoiceDecoder()
                        }
                        _playing.value = next.contactId
                        silentFrom?.let { val silent = now() - it; if (silent > 0) { gaps++; longest = maxOf(longest, silent) } }
                        silentFrom = null
                        heard = true
                        decoder.decode(next.packet)?.let { speaker.write(it, loudness(it)) }
                    }
                    is Playout.Next.Finished -> {
                        current = null
                        decoder = null
                        val whole = !next.cutOff && !failed
                        failed = false
                        if (heard) Log.i("QFWalkie", "Voice played: ${if (whole) "whole" else "cut off"}, $gaps gaps, $longest ms at most")
                        heard = false; silentFrom = null; gaps = 0; longest = 0
                        next.note?.let { onOver(it, whole, audible) }
                        // "Over": the beep that says it is your turn.
                        out?.write(OVER, 0f)
                    }
                    Playout.Next.Wait -> {
                        if (heard && silentFrom == null) silentFrom = now() + (out?.inHandMs ?: 0)
                        synchronized(lock) { if (wanted) lock.wait(30) }
                    }
                    Playout.Next.Idle -> {
                        quiet()
                        // Woken by the next thing to arrive; the timeout is only in case
                        // it arrived between asking and waiting.
                        synchronized(lock) { if (wanted) lock.wait(500) }
                    }
                }
            } catch (t: Throwable) {
                Log.w("QFWalkie", "Playing failed: ${t.message}")
                failed = true
                runCatching { out?.close() }
                out = null
                SystemClock.sleep(200)
            }
        }
        runCatching { out?.close() }
        _playing.value = null
    }

    private companion object {
        /** Packets: a little over a minute. */
        const val MOST_WAITING = 70_000 / Quality.PACKET_MS

        /** How often to ask whether a call is over: nothing tells us. */
        const val HOLD_MS = 200L

        /** A short, soft tone with its ends rounded off, then a breath of silence. */
        val OVER = ShortArray(VoiceFormat.PLAY_RATE / 5).also { pcm ->
            val tone = VoiceFormat.PLAY_RATE / 12
            for (i in 0 until tone) {
                val shape = sin(PI * i / tone)
                pcm[i] = (sin(2 * PI * 1_050 * i / VoiceFormat.PLAY_RATE) * shape * 5_000).toInt().toShort()
            }
        }
    }
}
