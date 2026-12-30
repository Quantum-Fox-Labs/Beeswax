package dev.quantumfox.walkie.core

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A file of any size, sealed in pieces, so that it never has to be in memory whole and can be read
 * from anywhere in the middle.
 *
 * Every file has a [key] of its own, used for nothing else, so a piece's number is all its nonce has
 * to be, and pieces cannot be put in another order. That none is missing at the end shows from
 * [size], which is kept, sealed, together with the key.
 */
class SealedFile(file: File, key: ByteArray, id: String, val size: Long) : Closeable {
    private val from = RandomAccessFile(file, "r")
    private val seal = Seal(key, id)
    private var held = -1L
    private var piece = ByteArray(0)

    init {
        if (from.length() != sealedLength(size)) { from.close(); throw IOException("Not whole") }
    }

    /** How much there was from [offset] on, up to [most]; 0 at the end. Throws if it was altered. */
    @Synchronized fun read(offset: Long, into: ByteArray, at: Int = 0, most: Int = into.size - at): Int {
        var done = 0
        while (done < most && offset + done < size) {
            val here = offset + done
            take(here / PIECE)
            val start = (here % PIECE).toInt()
            val n = minOf(most - done, piece.size - start)
            piece.copyInto(into, at + done, start, start + n)
            done += n
        }
        return done
    }

    private fun take(number: Long) {
        if (number == held) return
        held = -1
        val sealed = ByteArray(minOf(PIECE.toLong(), size - number * PIECE).toInt() + TAG)
        from.seek(number * (PIECE + TAG))
        from.readFully(sealed)
        piece = seal.run(Cipher.DECRYPT_MODE, number, sealed, sealed.size)
        held = number
    }

    /** All of it, a piece at a time. [going] is told how much there has been, and stops it by saying false. */
    fun copyTo(to: OutputStream, going: (Long) -> Boolean = { true }): Boolean {
        val some = ByteArray(PIECE)
        var done = 0L
        while (done < size) {
            val n = read(done, some)
            to.write(some, 0, n)
            done += n
            if (!going(done)) return false
        }
        return true
    }

    fun bytes(): ByteArray = ByteArray(Math.toIntExact(size)).also { read(0, it) }

    override fun close() = from.close()

    /** What was to be read could not be, which has nothing to do with this phone's disk. */
    class SourceFailed(why: Throwable) : IOException(why)

    companion object {
        const val PIECE = 256 * 1024
        const val KEY_BYTES = 32
        private const val TAG = 16

        internal fun sealedLength(size: Long) = size + (size + PIECE - 1) / PIECE * TAG

        /**
         * Seals all that comes out of [from] into [to], and answers how much that was, or null if
         * [going] said to stop. It is safe on the disk once this returns.
         */
        fun seal(from: InputStream, to: File, key: ByteArray, id: String, going: (Long) -> Boolean): Long? {
            val seal = Seal(key, id)
            val some = ByteArray(PIECE)
            var size = 0L
            FileOutputStream(to).use { out ->
                while (true) {
                    val n = try { fill(some, from) } catch (e: Exception) { throw SourceFailed(e) }
                    if (n == 0) break
                    out.write(seal.run(Cipher.ENCRYPT_MODE, size / PIECE, some, n))
                    size += n
                    if (!going(size)) return null
                    if (n < PIECE) break
                }
                out.fd.sync()
            }
            return size
        }

        /** A stream may give less than there is, so it is asked until this is full or nothing is left. */
        private fun fill(some: ByteArray, from: InputStream): Int {
            var n = 0
            while (n < some.size) { val more = from.read(some, n, some.size - n); if (more < 0) break; n += more }
            return n
        }
    }

    private class Seal(key: ByteArray, id: String) {
        private val key = SecretKeySpec(key, "AES")
        private val id = id.toByteArray()
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")

        fun run(mode: Int, number: Long, bytes: ByteArray, count: Int): ByteArray {
            cipher.init(mode, key, GCMParameterSpec(8 * TAG, ByteBuffer.allocate(12).putInt(0).putLong(number).array()))
            cipher.updateAAD(id)
            return cipher.doFinal(bytes, 0, count)
        }
    }
}
