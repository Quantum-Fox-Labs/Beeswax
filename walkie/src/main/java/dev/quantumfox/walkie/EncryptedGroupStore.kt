package dev.quantumfox.walkie

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import dev.quantumfox.walkie.core.DamagedException
import dev.quantumfox.walkie.core.GroupDisk
import dev.quantumfox.walkie.core.GroupFile
import dev.quantumfox.walkie.core.GroupStore
import java.io.File

/**
 * Groups, who is in them and the links to them, in one file, sealed and kept out of backups as
 * contacts are. What becomes of a file that cannot be read is decided in [GroupFile].
 */
internal class EncryptedGroupStore private constructor(private val disk: Sealed) : GroupStore by GroupFile(disk) {
    constructor(context: Context) : this(Sealed(context))

    /** As with contacts. */
    val exists get() = disk.exists

    private class Sealed(context: Context) : GroupDisk {
        private val dir = File(context.noBackupFilesDir, "walkie/groups").apply { mkdirs() }
        private val plainName = File(dir, "groups")
        private val file = AtomicFile(plainName)
        private val key = KeystoreKey("walkie-groups")

        val exists get() = plainName.exists() || File(dir, "groups.bak").exists()

        override fun read(): ByteArray? {
            if (!exists) return null
            return try { key.open(file.readFully()) } catch (e: UnreadableException) { throw DamagedException(e.message.orEmpty()) }
        }

        override fun setAside() {
            Log.e("QFWalkie", "Saved groups could not be opened")
            setAside(plainName)
        }

        override fun write(bytes: ByteArray) = file.replace(key.seal(bytes, replacing = exists || wereSetAside(plainName).isNotEmpty()))
    }
}
