package dev.quantumfox.walkie

import android.content.Context
import android.util.Log
import dev.quantumfox.walkie.core.PictureStore
import java.io.File

/** Pictures of people, or of groups, sealed, and kept out of backups. */
internal class EncryptedPictureStore(context: Context, where: String = "walkie/pictures", alias: String = "walkie-pictures") : PictureStore {

    private val dir = File(context.noBackupFilesDir, where).apply { mkdirs() }
    private val files = SealedFiles(dir, alias)

    override fun load(): Map<String, ByteArray> {
        val kept = dir.listFiles { f -> f.name.endsWith(PICTURE) }.orEmpty()
        if (kept.isNotEmpty()) files.ready()
        return kept.mapNotNull { file ->
            runCatching { file.name.removeSuffix(PICTURE) to files.read(file.name) }
                .onFailure { Log.e("QFWalkie", "A picture could not be opened: ${it.javaClass.simpleName}") }
                .getOrNull()
        }.toMap()
    }

    override fun save(id: String, jpeg: ByteArray): Boolean = files.write(id + PICTURE, jpeg)
    override fun delete(id: String) = files.delete(id + PICTURE)

    private companion object { const val PICTURE = ".picture" }
}
