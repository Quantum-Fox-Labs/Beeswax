package dev.quantumfox.walkie

import android.content.Context
import android.util.Log
import dev.quantumfox.walkie.core.Note
import dev.quantumfox.walkie.core.NoteStore
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer

/**
 * Notes of every kind, two sealed files each: what is known about it, and its sound or whatever it holds. Kept out of
 * backups. [keyName] is that of the key in the phone's keystore; each folder has one of its own. Nothing more is taken in once
 * there are only [leastFree] bytes left.
 */
internal class EncryptedNoteStore(context: Context, folder: String = "walkie/notes", keyName: String = "walkie-notes", private val leastFree: Long = LEAST_FREE) : NoteStore {

    private val dir = File(context.noBackupFilesDir, folder).apply { mkdirs() }
    private val files = SealedFiles(dir, keyName)

    override fun load(): List<Note> {
        val kept = dir.listFiles { f -> f.name.endsWith(ABOUT) }.orEmpty()
        // Without the key each of them would seem to be damaged.
        if (kept.isNotEmpty()) files.ready()
        return kept.mapNotNull { file ->
            runCatching { Note.fromJson(JSONObject(String(files.read(file.name), Charsets.UTF_8))) }
                .onFailure { Log.e(TAG, "A note could not be opened: ${it.javaClass.simpleName}") }
                .getOrNull()
        }
    }

    override fun audio(id: String): List<ByteArray> = runCatching {
        unpacked(files.read(id + SOUND))
    }.getOrElse { emptyList() }

    override fun saveAudio(id: String, packets: List<ByteArray>, lasting: Boolean) = files.write(id + SOUND, packed(packets), lasting)

    override fun saveNote(note: Note, lasting: Boolean) = files.write(note.id + ABOUT, note.toJson().toString().toByteArray(), lasting)
    override fun deleteAudio(id: String) = files.delete(id + SOUND)
    override fun delete(id: String) { deleteAudio(id); files.delete(id + ABOUT) }
    override fun hasRoom() = dir.usableSpace > leastFree
    /** In bytes, with all that is known about it. */
    fun sizeOf(id: String) = File(dir, id + ABOUT).length() + File(dir, id + SOUND).length()

    companion object {
        private const val TAG = "QFWalkie"
        private const val ABOUT = ".note"
        private const val SOUND = ".sound"
        /** Four of the largest files. The phone needs some of what is left for itself. */
        const val LEAST_FREE = 40L * 1024 * 1024
        /** Of groups. More is left, so that they never take the last room from contacts. */
        const val LEAST_FREE_OF_GROUPS = 100L * 1024 * 1024
    }
}

/** Packets one after the other, each behind its length. */
internal fun packed(packets: List<ByteArray>): ByteArray {
    val all = ByteArrayOutputStream(packets.sumOf { it.size + 2 })
    DataOutputStream(all).run { packets.forEach { writeShort(it.size); write(it) } }
    return all.toByteArray()
}

internal fun unpacked(bytes: ByteArray): List<ByteArray> {
    val all = ByteBuffer.wrap(bytes)
    val packets = ArrayList<ByteArray>()
    while (all.remaining() >= 2) packets += ByteArray(all.short.toInt()).also { all.get(it) }
    return packets
}
