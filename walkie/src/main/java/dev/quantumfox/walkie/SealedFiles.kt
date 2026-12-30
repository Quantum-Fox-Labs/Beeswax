package dev.quantumfox.walkie

import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Files in one folder, sealed with a key that is itself sealed by one in the phone's
 * keystore. The keystore is too slow to seal sound with while somebody is speaking.
 */
internal class SealedFiles(private val dir: File, alias: String) {

    private val random = SecureRandom()
    private val keystore = KeystoreKey(alias)
    /** Fails when the keystore does, and is then tried again at the next use. */
    private val key: SecretKeySpec by lazy(::openKey)

    init {
        // Left by a crash in the middle of a write. Nothing else would ever remove them.
        dir.listFiles { f -> f.name.endsWith(NEW) }?.forEach { it.delete() }
    }

    /** Throws if nothing here can be opened just now. That may pass. */
    fun ready() { check(key.encoded.size == KEY_BYTES) }

    /**
     * Answers whether it was kept. The file's name is sealed in with it, so one cannot be
     * passed off as another. [lasting]: safe from a flat battery too once this returns, which
     * takes longer.
     */
    fun write(name: String, plain: ByteArray, lasting: Boolean = false): Boolean {
        val fresh = File(dir, name + NEW)
        // A full disk must not end the conversation: the file is lost, the talk is not.
        return runCatching {
            val iv = ByteArray(IV).also(random::nextBytes)
            val sealed = cipher(Cipher.ENCRYPT_MODE, key, iv, name).doFinal(plain)
            fresh.outputStream().use { it.write(iv); it.write(sealed); if (lasting) it.fd.sync() }
            if (!fresh.renameTo(File(dir, name))) throw IOException("rename")
            // Or the new name could be gone with the power. Not every phone can do this for a folder.
            if (lasting) runCatching { Os.open(dir.path, OsConstants.O_RDONLY, 0).let { try { Os.fsync(it) } finally { Os.close(it) } } }
        }.onFailure {
            Log.e(TAG, "A file could not be saved: ${it.javaClass.simpleName}")
            fresh.delete()
        }.isSuccess
    }

    fun read(name: String): ByteArray {
        val bytes = File(dir, name).readBytes()
        return cipher(Cipher.DECRYPT_MODE, key, bytes.copyOf(IV), name).doFinal(bytes, IV, bytes.size - IV)
    }

    fun delete(name: String) { File(dir, name).delete(); File(dir, name + NEW).delete() }

    private fun cipher(mode: Int, key: SecretKey, iv: ByteArray, name: String) = Cipher.getInstance(CIPHER).apply {
        init(mode, key, GCMParameterSpec(128, iv))
        updateAAD(name.toByteArray())
    }

    private fun openKey(): SecretKeySpec {
        val file = File(dir, "key")
        val whole = AtomicFile(file)
        if (file.exists() || File(dir, "key.bak").exists()) {
            try {
                return SecretKeySpec(keystore.open(whole.readFully()), "AES")
            } catch (e: UnreadableException) {
                Log.e(TAG, "The key to ${dir.name} could not be opened: ${e.message}")
                setAside(file)
            }
        }
        val fresh = ByteArray(KEY_BYTES).also(random::nextBytes)
        whole.replace(keystore.seal(fresh))
        return SecretKeySpec(fresh, "AES")
    }

    private companion object {
        const val TAG = "QFWalkie"
        const val CIPHER = "AES/GCM/NoPadding"
        const val IV = 12
        const val KEY_BYTES = 32
        const val NEW = ".new"
    }
}

/** Never to be opened again: altered, cut short, or its key is gone. Any other error may pass. */
internal class UnreadableException(why: String) : IOException(why)

/**
 * A key that lives in the phone's keystore and cannot be copied off it. The keystore can be
 * out of order for a moment, most of all while the phone starts, and is then fine again. So
 * no error of its own is taken to mean that what was sealed with this key is lost.
 */
internal class KeystoreKey(private val alias: String) {
    private var goneSince: Long? = null

    fun open(sealed: ByteArray): ByteArray {
        if (sealed.size < IV + TAG_BYTES) throw UnreadableException("cut short")
        val key = findSurely() ?: throw UnreadableException("its key is gone")
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(8 * TAG_BYTES, sealed, 0, IV))
        try {
            return cipher.doFinal(sealed, IV, sealed.size - IV)
        } catch (_: AEADBadTagException) {
            throw UnreadableException("altered, or another key")
        }
    }

    /** [replacing]: something sealed with this key is still there, so another is not made lightly. */
    fun seal(plain: ByteArray, replacing: Boolean = false): ByteArray {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, (if (replacing) findSurely() else find()) ?: make())
        check(cipher.iv.size == IV)
        return cipher.iv + cipher.doFinal(plain)
    }

    private fun find(): SecretKey? =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias, null) as? SecretKey

    /** Null only once it has been missing for a while: "no such key" is also a way of failing. */
    @Synchronized private fun findSurely(): SecretKey? {
        find()?.let { goneSince = null; return it }
        val now = SystemClock.elapsedRealtime()
        val since = goneSince ?: now.also { goneSince = it }
        if (now - since < SURE_AFTER_MS) throw IOException("No key just now")
        return null
    }

    private fun make(): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }

    private companion object {
        const val CIPHER = "AES/GCM/NoPadding"
        const val IV = 12
        const val TAG_BYTES = 16
        const val SURE_AFTER_MS = 5_000L
    }
}

/** All of it or none, also when the power goes. Throws if it is not there afterwards. */
internal fun AtomicFile.replace(bytes: ByteArray) {
    val out = startWrite()
    try {
        out.write(bytes)
        // finishWrite does this too, but only logs it when it fails.
        out.fd.sync()
        finishWrite(out)
    } catch (t: Throwable) {
        failWrite(out)
        throw t
    }
    if (!readFully().contentEquals(bytes)) throw IOException("Not written")
}

/** Out of the way, in case it can be opened another day, and never over an earlier one. */
internal fun setAside(file: File) {
    var to = File(file.path + UNREADABLE)
    var n = 2
    while (to.exists()) to = File(file.path + UNREADABLE + "." + n++)
    // Left where it is, the next save would destroy it.
    if (!file.renameTo(to)) throw IOException("rename")
}

/** What [setAside] has done with [file] before, the last written first. */
internal fun wereSetAside(file: File): List<File> =
    file.parentFile?.listFiles { f -> f.name.startsWith(file.name + UNREADABLE) }.orEmpty().sortedByDescending { it.lastModified() }

private const val UNREADABLE = ".unreadable"
