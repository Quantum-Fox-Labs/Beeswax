package dev.quantumfox.walkie

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import dev.quantumfox.walkie.core.Kept
import dev.quantumfox.walkie.core.SealedFile
import java.io.FileNotFoundException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

/** The one file of the vault that another app may read just now, because this phone's owner said so. In memory only. */
internal object Lending {
    class Loan(val name: String, val mime: String, val size: Long, val open: () -> SealedFile) { val video get() = mime.startsWith("video/") }

    private var loan: Pair<String, Loan>? = null

    @Synchronized fun of(context: Context, kept: Kept, open: () -> SealedFile): Uri {
        val word = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        loan = word to Loan(kept.note.name, kept.mime, kept.note.size, open)
        // The name at the end is for apps that go by it.
        return Uri.Builder().scheme("content").authority(context.packageName + ".vault").appendPath(word).appendPath(kept.note.name).build()
    }

    @Synchronized fun find(uri: Uri): Loan? = loan?.takeIf { it.first == uri.pathSegments.firstOrNull() }?.second
    @Synchronized fun end() { loan = null }

    // ---- a video that is being watched there; see [LendService] ----

    private val watched = AtomicInteger()
    @Volatile private var touched = 0L

    fun touch() { touched = SystemClock.elapsedRealtime() }
    fun opened() { touch(); watched.incrementAndGet() }
    fun closed() { touch(); watched.decrementAndGet() }

    fun inUse() = inUse(watched.get(), touched, SystemClock.elapsedRealtime())

    /** [open]: how often another app has it open. A minute to choose the app, or to go on to it again; and if it is open but nothing is read, it has been paused for good. */
    internal fun inUse(open: Int, touched: Long, now: Long) = touched > 0 && now - touched < if (open > 0) PAUSED_MS else BETWEEN_MS

    internal const val BETWEEN_MS = 60_000L
    internal const val PAUSED_MS = 10 * 60_000L
}

/**
 * Hands a file of the vault to another app, unsealing it piece by piece as that app reads it, so
 * that no unsealed copy is ever on the disk. Closed to everybody but the app that was chosen.
 */
class VaultProvider : ContentProvider() {

    override fun onCreate() = true

    private fun loan(uri: Uri) = Lending.find(uri) ?: throw FileNotFoundException()

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Only to be read")
        val loan = loan(uri)
        val file = try { loan.open() } catch (e: Exception) { throw FileNotFoundException(e.javaClass.simpleName) }
        val storage = context!!.getSystemService(StorageManager::class.java)
        try {
            return storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, object : ProxyFileDescriptorCallback() {
                override fun onGetSize() = file.size
                override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                    if (loan.video) {
                        val again = !Lending.inUse()
                        Lending.touch()
                        // Played on after a long pause. Android may not allow it from here.
                        if (again) Walkie.get(context!!).keepPlaying()
                    }
                    return try { file.read(offset, data, most = size) } catch (_: Exception) { throw ErrnoException("read", OsConstants.EIO) }
                }
                override fun onRelease() { if (loan.video) Lending.closed(); file.close() }
            }, reader).also {
                if (loan.video) { Lending.opened(); Walkie.get(context!!).keepPlaying() }
            }
        } catch (e: Exception) {
            file.close()
            throw FileNotFoundException(e.javaClass.simpleName)
        }
    }

    override fun getType(uri: Uri): String? = Lending.find(uri)?.mime

    override fun query(uri: Uri, columns: Array<out String>?, where: String?, args: Array<out String>?, order: String?): Cursor? {
        val loan = Lending.find(uri) ?: return null
        val names = (columns ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }
        return MatrixCursor(names.toTypedArray(), 1).apply { addRow(names.map { if (it == OpenableColumns.SIZE) loan.size else loan.name }) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, where: String?, args: Array<out String>?) = 0

    private companion object {
        /** Not the main thread: whoever reads waits for it, and it for the disk. */
        val reader by lazy { Handler(HandlerThread("vault-reader").apply { start() }.looper) }
    }
}
