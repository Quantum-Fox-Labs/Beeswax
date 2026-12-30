package dev.quantumfox.walkie.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Plays kept notes, one or several in a row. Live speech goes before it: see Walkie. */
internal class NotePlayer(context: Context) {
    /** [part] is how far along it is, 0 to 1. [film] is there for a video, which waits for [picture] before it begins. */
    class Playing(val noteId: String, val part: Float, val film: Size? = null)

    /** Where that video is to be seen, by note. The screen sets it when [Playing] says there is one. */
    @Volatile var picture: Pair<String, Surface>? = null

    private val app = context.applicationContext
    private val audio = context.getSystemService(AudioManager::class.java)
    /** At zero nothing of it was heard, whatever the bar showed. */
    private val audible get() = audio.getStreamVolume(AudioManager.STREAM_MUSIC) != 0
    private class Turn { @Volatile var wanted = true }
    private var turn: Turn? = null

    private val _playing = MutableStateFlow<Playing?>(null)
    val playing: StateFlow<Playing?> = _playing.asStateFlow()

    /**
     * [heard] is told of each note once some of it has come out, and [finished] when all of it has,
     * with how many packets that was. [next] says what follows the
     * one that has just ended, asked only then: more may have arrived meanwhile.
     */
    @Synchronized fun play(noteId: String, soundOf: (String) -> List<ByteArray>, isVideo: (String) -> Boolean, heard: (String) -> Unit, finished: (String, Int) -> Unit, next: (String) -> String?) {
        stop()
        val mine = Turn().also { turn = it }
        _playing.value = Playing(noteId, 0f)
        thread(name = "walkie-note") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            var speaker: Speaker? = null
            // The headphones have gone, and the sound is about to come out of the loudspeaker.
            val unplugged = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = stop(mine)
            }
            try {
                app.registerReceiver(unplugged, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
                speaker = Speaker(audio, onLevel = {}, onLost = { stop(mine) })
                var id: String? = noteId
                while (id != null && mine.wanted) {
                    val packets = soundOf(id)
                    val decoder = VoiceDecoder()
                    if (isVideo(id)) {
                        // One that this phone cannot show must not keep the next from being played.
                        try { if (watch(mine, id, packets, heard) && audible) finished(id, packets.size) } catch (e: Exception) { Log.w("QFWalkie", "Video: ${e.message}") }
                    } else {
                        for ((i, packet) in packets.withIndex()) {
                            if (!mine.wanted) break
                            decoder.decode(packet)?.let { speaker.write(it, 0f) }
                            if (i % 4 == 0) show(mine, Playing(id, i.toFloat() / packets.size))
                            if (i == minOf(HEARD_AFTER, packets.size - 1)) heard(id)
                        }
                        if (mine.wanted && packets.isNotEmpty() && audible) finished(id, packets.size)
                    }
                    id = if (mine.wanted) next(id) else null
                    // A breath, so that one is not taken for part of the other.
                    if (id != null) repeat(BREATH) { if (mine.wanted) speaker.write(ShortArray(VoiceFormat.PLAY_RATE / 20), 0f) }
                }
            } catch (t: Throwable) {
                Log.w("QFWalkie", "Playing a note failed: ${t.message}")
            } finally {
                runCatching { app.unregisterReceiver(unplugged) }
                runCatching { speaker?.close(atOnce = !mine.wanted) }
                show(mine, null)
            }
        }
    }

    /** From memory, so that nothing unsealed is written down. Returns when it is over: true if it was seen to its end. */
    private fun watch(mine: Turn, id: String, pieces: List<ByteArray>, heard: (String) -> Unit): Boolean {
        val film = ByteArray(pieces.sumOf { it.size })
        pieces.fold(0) { at, piece -> piece.copyInto(film, at); at + piece.size }
        val over = AtomicBoolean()
        val broke = AtomicBoolean()
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build(),
            )
            player.setOnCompletionListener { over.set(true) }
            player.setOnErrorListener { _, what, more -> Log.w("QFWalkie", "Video: $what, $more"); broke.set(true); over.set(true); true }
            player.setDataSource(InMemory(film))
            player.prepare()
            val size = Size(player.videoWidth, player.videoHeight)
            show(mine, Playing(id, 0f, size))
            val until = SystemClock.elapsedRealtime() + PICTURE_WITHIN_MS
            while (picture?.first != id && mine.wanted && SystemClock.elapsedRealtime() < until) SystemClock.sleep(20)
            // Nobody there to see it, so it has not been seen.
            player.setSurface(picture?.takeIf { it.first == id }?.second ?: return false)
            player.start()
            val length = player.duration.coerceAtLeast(1)
            var told = false
            while (mine.wanted && !over.get()) {
                SystemClock.sleep(50)
                val at = player.currentPosition
                if (!told && at > SEEN_AFTER_MS) { told = true; heard(id) }
                show(mine, Playing(id, (at.toFloat() / length).coerceIn(0f, 1f), size))
            }
            val whole = mine.wanted && !broke.get()
            if (whole && !told) heard(id)
            return whole
        } finally {
            player.release()
        }
    }

    @Synchronized fun stop() {
        turn?.wanted = false
        turn = null
        _playing.value = null
    }

    /** Only that turn, and not one that has taken its place. */
    @Synchronized private fun stop(which: Turn) { if (turn === which) stop() }

    /** A turn that has been replaced has nothing more to say. */
    @Synchronized private fun show(by: Turn, what: Playing?) {
        if (turn !== by) return
        _playing.value = what
        if (what == null) turn = null
    }

    private companion object {
        /** Packets: by then the first of it has left the loudspeaker's queue. */
        const val HEARD_AFTER = 4
        /** Twentieths of a second. */
        const val BREATH = 8
        const val PICTURE_WITHIN_MS = 3_000L
        const val SEEN_AFTER_MS = 300
    }
}

/** A video that is never in a file, for the parts of Android that want to read one. */
internal class InMemory(private val film: ByteArray) : MediaDataSource() {
    override fun getSize() = film.size.toLong()
    override fun readAt(position: Long, into: ByteArray, offset: Int, size: Int): Int {
        if (position >= film.size) return -1
        val n = minOf(size, film.size - position.toInt())
        film.copyInto(into, offset, position.toInt(), position.toInt() + n)
        return n
    }
    override fun close() = Unit
}
