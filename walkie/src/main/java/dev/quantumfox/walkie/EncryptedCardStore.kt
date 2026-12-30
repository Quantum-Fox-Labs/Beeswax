package dev.quantumfox.walkie

import android.content.Context
import android.util.Log
import dev.quantumfox.walkie.core.CardStore
import java.io.File
import java.io.IOException

/** What is written about contacts and groups, each in a file of its own, sealed and kept out of backups. */
internal class EncryptedCardStore(context: Context) : CardStore {

    private val dir = File(context.noBackupFilesDir, "walkie/cards").apply { mkdirs() }
    private val files = SealedFiles(dir, "walkie-cards")

    // Also of those of which nothing is left but what was set aside.
    override fun keys(): Set<String> = dir.list().orEmpty().filter { CARD in it }.mapTo(HashSet()) { it.substringBefore(CARD) }

    override fun read(key: String): ByteArray? {
        val file = File(dir, key + CARD)
        if (!file.exists()) return null
        // Whatever is wrong with the keystore is thrown here, and may pass.
        files.ready()
        return try { files.read(file.name) } catch (e: IOException) { throw e } catch (e: Exception) {
            Log.e("QFWalkie", "A card could not be opened: ${e.javaClass.simpleName}")
            setAside(file)
            null
        }
    }

    override fun write(key: String, bytes: ByteArray) = files.write(key + CARD, bytes, lasting = true)

    override fun delete(key: String) {
        files.delete(key + CARD)
        wereSetAside(File(dir, key + CARD)).forEach { it.delete() }
    }

    private companion object { const val CARD = ".card" }
}
