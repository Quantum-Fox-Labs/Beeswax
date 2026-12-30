package dev.quantumfox.walkie.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.security.GeneralSecurityException
import java.security.SecureRandom

/**
 * Something in the vault: a note written or spoken there, a file from the phone, or a copy of a message.
 *
 * A copy has nothing to do with the message any more. It stays when that burns, or the person goes.
 */
data class Kept(
    /** Its own id, and no contact. [Note.at] is when it was said, and [Note.heard] whether a video of theirs has been opened. */
    val note: Note,
    val savedAt: Long,
    /** The name of the other person as it was then. Empty for what was made in the vault. */
    val with: String = "",
    /** The id of the message, so that it is not saved twice. */
    val source: String = "",
    val text: String = "",
    /** How loud a voice is from start to end; see [barsOf]. */
    val wave: String = "",
    /** Of a file: what kind the phone says it is, or its name does. */
    val mime: String = "",
    /** Of a file: what it alone is sealed with; see [SealedFile]. */
    val key: String = "",
) {
    val id get() = note.id
    val kind get() = note.kind
    /** Made here, and not a copy. */
    val own get() = source.isEmpty()

    fun toJson(): JSONObject = JSONObject().put("note", note.toJson()).put("saved", savedAt)
        .put("with", with).put("source", source).put("text", text).put("wave", wave)
        .apply { if (note.file) put("mime", mime).put("key", key) }

    companion object {
        fun fromJson(o: JSONObject) = Kept(
            Note.fromJson(o.getJSONObject("note")), o.getLong("saved"),
            with = o.optString("with"), source = o.optString("source"), text = o.optString("text"), wave = o.optString("wave"),
            mime = o.optString("mime"), key = o.optString("key"),
        )
    }
}

/** Whether a copy can go into the vault. */
val Note.keepable get() = whole && !burned && (count > 0)

interface VaultStore {
    /** Throws when it cannot be opened just now. What is half there from a crash is cleared away. */
    fun load(): List<Kept>
    fun body(id: String): List<ByteArray>
    /** Both last even if the power goes the next moment, and answer whether it was kept. The body goes first. */
    fun saveBody(id: String, packets: List<ByteArray>): Boolean
    fun save(kept: Kept): Boolean
    /** Whether what [save] wrote down can be read again, word for word. */
    fun reads(kept: Kept): Boolean
    /** Where a [SealedFile] belongs. */
    fun file(id: String): File
    fun delete(id: String)
    /** For [more] bytes, with some to spare for the phone. */
    fun hasRoom(more: Long = 0): Boolean
}

/** What somebody wants to keep, on this phone only. Everything here waits for the disk, so it is not for the main thread. */
class Vault(private val store: VaultStore, private val wallMs: () -> Long) {
    /**
     * NOT_KEPT: written down, but it could not be read again, so it is not there. The last three are about a
     * file: it could not be read to its end, there was nothing in it, or somebody said to stop.
     */
    enum class Saved { SAVED, ALREADY, FULL, NOT_KEPT, UNREADABLE, EMPTY, STOPPED }

    private val random = SecureRandom()
    private val _kept = MutableStateFlow<List<Kept>?>(null)
    /** Newest first; null until it has been opened. */
    val kept: StateFlow<List<Kept>?> = _kept.asStateFlow()

    /** Throws when it cannot be opened just now. */
    @Synchronized fun open() { if (_kept.value == null) _kept.value = inOrder(store.load()) }

    fun of(id: String): Kept? = _kept.value?.firstOrNull { it.id == id }
    fun body(id: String): List<ByteArray> = store.body(id)
    fun hasRoom() = store.hasRoom()

    /** A copy of [note]. [text] is for one that was typed, and [packets] for any other. */
    @Synchronized fun keep(note: Note, with: String, packets: List<ByteArray>, text: String = "", wave: String = ""): Saved {
        open()
        if (all.any { it.source == note.id }) return Saved.ALREADY
        val copy = Note(
            newId(), contactId = "", mine = note.mine, at = note.at, quality = note.quality,
            count = note.count, total = note.count, heard = note.mine || note.heard, kind = note.kind, videoMs = note.videoMs,
        )
        return add(Kept(copy, wallMs(), with, note.id, text, wave), packets)
    }

    /**
     * A file, exactly as it is, however large. It is said to be saved only once all of it has been read
     * back and found whole, as the original may well be deleted next.
     *
     * [said]: how large it should be, if anybody knows. [from] is closed here. [going] is told how much
     * of the work is done, counting the reading back, so twice the size in all; false stops it.
     * [source] is the message it came with, if it did. Nothing else waits for it meanwhile.
     */
    fun bring(
        name: String, mime: String, said: Long?, from: () -> InputStream,
        with: String = "", source: String = "", mine: Boolean = true, at: Long = wallMs(), going: (Long) -> Boolean = { true },
    ): Saved {
        open()
        if (source.isNotEmpty() && all.any { it.source == source }) return Saved.ALREADY
        if (!store.hasRoom(said ?: 0)) return Saved.FULL
        val id = newId()
        val key = ByteArray(SealedFile.KEY_BYTES).also(random::nextBytes)
        val to = store.file(id)
        var full = false
        val how = try {
            val stream = try { from() } catch (e: Exception) { throw SealedFile.SourceFailed(e) }
            val size = stream.use { SealedFile.seal(it, to, key, id) { done -> full = !store.hasRoom(); !full && going(done) } }
            when {
                size == null -> if (full) Saved.FULL else Saved.STOPPED
                size == 0L -> Saved.EMPTY
                // Cut short without a word, as by a cloud that lost its line.
                said != null && size < said -> Saved.UNREADABLE
                !SealedFile(to, key, id, size).use { back -> back.copyTo(Nowhere) { going(size + it) } } -> Saved.STOPPED
                else -> {
                    val note = Note(id, contactId = "", mine = mine, at = at, quality = Quality.STANDARD, count = 1, total = 1, heard = true, kind = Kind.FILE, name = name, size = size)
                    addFile(Kept(note, wallMs(), with, source, mime = mime, key = key.joinToString("") { "%02x".format(it) }))
                }
            }
        } catch (_: SealedFile.SourceFailed) {
            Saved.UNREADABLE
        } catch (_: IOException) {
            // This phone's disk, or what came back from it was not what went in.
            Saved.FULL
        } catch (_: GeneralSecurityException) {
            Saved.FULL
        }
        if (how != Saved.SAVED) store.delete(id)
        return how
    }

    @Synchronized private fun addFile(new: Kept): Saved =
        if (new.source.isNotEmpty() && all.any { it.source == new.source }) Saved.ALREADY else add(new, null)

    /** A file, to be read. Throws if it cannot be. To be closed by whoever asked. */
    fun openFile(id: String): SealedFile {
        val kept = of(id)?.takeIf { it.note.file } ?: throw IOException("Not there")
        return SealedFile(store.file(id), kept.key.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), id, kept.note.size)
    }

    private object Nowhere : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

    /** Spoken here, for nobody else. */
    @Synchronized fun speak(packets: List<ByteArray>, quality: Quality, at: Long, wave: String): Saved {
        open()
        return add(Kept(Note(newId(), "", mine = true, at = at, quality = quality, count = packets.size, total = packets.size, heard = true), wallMs(), wave = wave), packets)
    }

    /** Written here: a new one, or [id] with other words. One that has been deleted meanwhile is new again. */
    @Synchronized fun write(id: String?, text: String): Saved {
        open()
        val now = wallMs()
        val was = all.firstOrNull { it.id == id && it.own && it.kind == Kind.TEXT }
        if (was == null) {
            return add(Kept(Note(newId(), "", mine = true, at = now, quality = Quality.STANDARD, count = 1, total = 1, heard = true, kind = Kind.TEXT), now, text = text), null)
        }
        if (was.text == text) return Saved.SAVED
        return change(was.copy(note = was.note.copy(at = now), savedAt = now, text = text))
    }

    /** A video of theirs has been opened, so its first picture may be shown from now on. */
    @Synchronized fun opened(id: String) { of(id)?.takeIf { !it.note.heard }?.let { change(it.copy(note = it.note.copy(heard = true))) } }

    @Synchronized fun delete(id: String) {
        open()
        store.delete(id)
        _kept.value = all.filter { it.id != id }
    }

    private val all get() = _kept.value.orEmpty()

    private fun add(new: Kept, body: List<ByteArray>?): Saved {
        if (!store.hasRoom() || body != null && new.kind != Kind.TEXT && !store.saveBody(new.id, body) || !store.save(new)) {
            store.delete(new.id)
            return Saved.FULL
        }
        // As with a file: the message may well be burned next, so it is only saved once it can be read again.
        // Twice, as a phone short of memory may fail once.
        if (!reads(new, body) && !reads(new, body)) {
            store.delete(new.id)
            return Saved.NOT_KEPT
        }
        _kept.value = inOrder(all + new)
        return Saved.SAVED
    }

    private fun reads(new: Kept, body: List<ByteArray>?): Boolean = store.reads(new) &&
        (body == null || new.kind == Kind.TEXT || store.body(new.id).let { it.size == body.size && it.zip(body).all { (a, b) -> a.contentEquals(b) } })

    private fun change(now: Kept): Saved {
        if (!store.save(now)) return Saved.FULL
        _kept.value = inOrder(all.filter { it.id != now.id } + now)
        return Saved.SAVED
    }

    private fun inOrder(some: List<Kept>) = some.sortedByDescending { it.savedAt }
    private fun newId() = ByteArray(8).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    companion object {
        /** Letters in a written note. */
        const val TEXT_MOST = 20_000
    }
}

/** A plain text file in words, or null if it is not one after all. */
fun plainText(bytes: ByteArray): String? {
    fun starts(vararg mark: Int) = bytes.size >= mark.size && mark.indices.all { bytes[it] == mark[it].toByte() }
    val (kind, from) = when {
        starts(0xEF, 0xBB, 0xBF) -> Charsets.UTF_8 to 3
        starts(0xFF, 0xFE) -> Charsets.UTF_16LE to 2
        starts(0xFE, 0xFF) -> Charsets.UTF_16BE to 2
        else -> Charsets.UTF_8 to 0
    }
    val text = try { kind.newDecoder().decode(ByteBuffer.wrap(bytes, from, bytes.size - from)).toString() } catch (_: CharacterCodingException) { return null }
    return text.takeIf { '\u0000' !in it }
}

/** A voice as [count] bars, each as loud as the loudest moment in its part. */
fun barsOf(loud: List<Float>, count: Int): FloatArray {
    if (loud.isEmpty()) return FloatArray(count)
    return FloatArray(count) { bar ->
        val from = bar * loud.size / count
        loud.subList(from, ((bar + 1) * loud.size / count).coerceIn(from + 1, loud.size)).max()
    }
}

/** Two letters to a bar. */
fun written(bars: FloatArray): String = bars.joinToString("") { "%02x".format((it.coerceIn(0f, 1f) * 255).toInt()) }
fun barsFrom(written: String): FloatArray = written.chunked(2).map { (it.toIntOrNull(16) ?: 0) / 255f }.toFloatArray()
