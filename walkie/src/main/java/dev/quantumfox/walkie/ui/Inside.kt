package dev.quantumfox.walkie.ui

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.util.LruCache
import dev.quantumfox.walkie.Walkie
import dev.quantumfox.walkie.audio.InMemory
import dev.quantumfox.walkie.audio.VoiceDecoder
import dev.quantumfox.walkie.audio.loudness
import dev.quantumfox.walkie.core.Note
import dev.quantumfox.walkie.core.barsOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * What notes hold, read and worked out once, away from the screen, and kept in memory only. Asked
 * for something it does not have yet, it answers with [nothing] and calls back when it has it.
 */
internal class Inside<T : Any>(private val scope: CoroutineScope, most: Int, private val nothing: T, private val weigh: (T) -> Int = { 1 }, private val read: (Note) -> T?) {
    private val ready = object : LruCache<String, T>(most) {
        override fun sizeOf(key: String, value: T) = weigh(value)
    }
    /** Whose it is belongs to it: a contact may use an id that a group has as well. */
    private fun keyOf(note: Note) = "${note.contactId} ${note.id}"
    private val coming = HashMap<String, MutableSet<() -> Unit>>()
    /** One at a time: some of them are large while they are being opened. */
    private val turn = Mutex()

    /** On the screen's own thread only. */
    fun of(note: Note, whenThere: () -> Unit): T {
        val key = keyOf(note)
        ready.get(key)?.let { return it }
        coming[key]?.let { it += whenThere; return nothing }
        val waiting: MutableSet<() -> Unit> = hashSetOf(whenThere)
        coming[key] = waiting
        scope.launch {
            val made = turn.withLock { withContext(Dispatchers.IO) { runCatching { read(note) }.getOrNull() } }
            // Burned while it was being read.
            if (coming[key] !== waiting) return@launch
            ready.put(key, made ?: nothing)
            coming.remove(key)
            waiting.forEach { it() }
        }
        return nothing
    }

    /** Whether [of] answers with what is in it, also if it could not be read. */
    fun has(note: Note) = ready.get(keyOf(note)) != null

    /** Burned: it is not to stay here either. */
    fun keepOnly(notes: Collection<Note>) {
        val keys = notes.mapTo(HashSet(), ::keyOf)
        ready.snapshot().keys.forEach { if (it !in keys) ready.remove(it) }
        coming.keys.retainAll(keys)
    }
}

/** What is typed. */
internal fun textsOf(scope: CoroutineScope, file: (String) -> ByteArray) = Inside(scope, 500, "") { String(file(it.id)) }

/** Photos and videos, small, for the conversation and the vault; there also files that are a [picture]. A video of theirs only once it has been opened: nothing of it is touched before that. */
internal fun stillsOf(scope: CoroutineScope, file: (String) -> ByteArray, picture: (ByteArray) -> Bitmap? = { null }): Inside<Bitmap> {
    val none = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    return Inside(scope, 24 shl 20, none, Bitmap::getByteCount) { note ->
        val bytes = file(note.id)
        when { note.photo -> Photo.open(bytes, STILL_SIDE); note.file -> picture(bytes); else -> firstOf(bytes) }
    }
}

internal const val STILL_SIDE = 480

private fun firstOf(film: ByteArray): Bitmap? {
    val reader = MediaMetadataRetriever()
    try {
        reader.setDataSource(InMemory(film))
        val whole = reader.getFrameAtTime(0) ?: return null
        val by = STILL_SIDE.toFloat() / maxOf(whole.width, whole.height)
        return if (by >= 1) whole else Bitmap.createScaledBitmap(whole, (whole.width * by).toInt().coerceAtLeast(1), (whole.height * by).toInt().coerceAtLeast(1), true)
    } finally {
        reader.release()
    }
}

/** How loud a voice is from its start to its end, in [Wave.BARS] steps. */
internal fun wavesOf(walkie: Walkie, scope: CoroutineScope) = Inside(scope, 200, FloatArray(0)) { note ->
    val packets = walkie.notes.audio(note.id)
    val voice = VoiceDecoder()
    barsOf(packets.map { packet -> voice.decode(packet)?.let(::loudness) ?: 0f }, Wave.BARS)
}
