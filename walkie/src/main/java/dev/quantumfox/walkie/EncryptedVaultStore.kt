package dev.quantumfox.walkie

import android.content.Context
import android.util.Log
import dev.quantumfox.walkie.core.Kept
import dev.quantumfox.walkie.core.VaultStore
import org.json.JSONObject
import java.io.File

/** The vault, sealed with a key of its own and kept out of backups. What is typed is in the first file, sound and pictures are in a second, and a file is in one of its own kind. */
internal class EncryptedVaultStore(context: Context) : VaultStore {

    private val dir = File(context.noBackupFilesDir, "walkie/vault").apply { mkdirs() }
    private val files = SealedFiles(dir, "walkie-vault")

    override fun load(): List<Kept> {
        val names = dir.list().orEmpty().toSet()
        // Without the key each of them would seem to be damaged. With none there yet it is asked for all the same, or
        // a keystore that fails would look like a full phone; on one that is full no key can be made.
        if (names.any { it.endsWith(ABOUT) } || hasRoom()) files.ready()
        // Of these nobody knows any more what they are.
        for (end in listOf(BODY, FILE)) names.filter { it.endsWith(end) && it.removeSuffix(end) + ABOUT !in names }.forEach(files::delete)
        return names.filter { it.endsWith(ABOUT) }.mapNotNull { name ->
            runCatching { Kept.fromJson(JSONObject(String(files.read(name)))) }
                .onFailure { Log.e(TAG, "Something in the vault could not be opened: ${it.javaClass.simpleName}") }
                .getOrNull()
        }
    }

    override fun body(id: String): List<ByteArray> = runCatching { unpacked(files.read(id + BODY)) }.getOrElse { emptyList() }
    override fun saveBody(id: String, packets: List<ByteArray>) = files.write(id + BODY, packed(packets), lasting = true)
    override fun save(kept: Kept) = files.write(kept.id + ABOUT, kept.toJson().toString().toByteArray(), lasting = true)
    override fun reads(kept: Kept) = runCatching { String(files.read(kept.id + ABOUT)) == kept.toJson().toString() }.getOrDefault(false)
    /** What says that it is there goes first. */
    override fun delete(id: String) { files.delete(id + ABOUT); files.delete(id + BODY); files.delete(id + FILE) }
    override fun file(id: String) = File(dir, id + FILE)
    override fun hasRoom(more: Long) = dir.usableSpace - more > EncryptedNoteStore.LEAST_FREE

    /** What the vault still has to say about files; see [dev.quantumfox.walkie.core.Errands]. */
    fun errands(): String? = if (File(dir, ERRANDS).exists()) String(files.read(ERRANDS)) else null
    fun saveErrands(text: String?) { if (text == null) files.delete(ERRANDS) else files.write(ERRANDS, text.toByteArray(), lasting = true) }

    private companion object {
        const val TAG = "QFWalkie"
        const val ERRANDS = "errands"
        const val ABOUT = ".kept"
        const val BODY = ".body"
        const val FILE = ".file"
    }
}
