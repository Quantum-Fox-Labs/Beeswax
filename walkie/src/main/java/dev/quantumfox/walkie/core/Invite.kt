package dev.quantumfox.walkie.core

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64

/**
 * What one person hands another to open a channel: where to call, and a secret that
 * works once. Whoever uses it first is the other end, and it is worthless afterwards.
 */
class Invite(
    val address: String,
    val secret: ByteArray,
    val expiresAtMs: Long,
    /** Whoever made it does the post-quantum exchange; see [Contact.hybrid]. */
    val hybrid: Boolean = true,
    /** It was written as a way into a group, whose host is no contact. */
    val forGroup: Boolean = false,
) {

    fun encode(): String = PREFIX + letters() + if (hybrid) HYBRID else ""

    /** The same for a way into a group: one use, and nothing in it says which group. */
    fun encodeForGroup(): String = GROUP_PREFIX + letters() + HYBRID

    private fun letters() = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes())

    /** [BYTES] of them. That its maker does the post-quantum exchange is not in there. */
    fun bytes(): ByteArray {
        val body = ByteBuffer.allocate(BODY)
            .put(VERSION)
            .put(Base32.decode(address.removeSuffix(".onion")))
            .put(secret)
            .putInt((expiresAtMs / 1000).toInt())
            .array()
        return body + checksum(body)
    }

    companion object {
        const val PREFIX = "beeswax://join/"
        /** Another word, so that a version from before groups does not take the host for a contact. */
        const val GROUP_PREFIX = "beeswax://group/"
        const val SECRET_BYTES = 32
        /** Comes after the code, where versions that do not know it stop reading. */
        private const val HYBRID = ".2"
        private const val VERSION: Byte = 1
        private const val ADDRESS_BYTES = 35
        private const val BODY = 1 + ADDRESS_BYTES + SECRET_BYTES + 4
        private const val CHECK = 4
        const val BYTES = BODY + CHECK

        /**
         * Finds an invite in [text], which may be the whole message it was pasted with.
         * Null when there is none, or when a character of it was lost on the way.
         */
        fun parse(text: String): Invite? = find(PREFIX, text)

        /** Of either kind, for whoever was sent one cannot know which: see [forGroup]. If there are several, the first that is whole. */
        fun any(text: String): Invite? {
            val (contact, group) = text.indexOf(PREFIX) to text.indexOf(GROUP_PREFIX)
            return if (group < 0 || contact in 0..<group) parse(text) ?: parseForGroup(text) else parseForGroup(text) ?: parse(text)
        }

        /** The same for a way into a group. No group is older than the post-quantum exchange, so a link that does not promise it has lost its end. */
        fun parseForGroup(text: String): Invite? = find(GROUP_PREFIX, text)?.takeIf { it.hybrid }

        private fun find(prefix: String, text: String): Invite? {
            val at = text.indexOf(prefix)
            if (at < 0) return null
            val code = text.substring(at + prefix.length)
                .takeWhile { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
            val bytes = try {
                Base64.getUrlDecoder().decode(code)
            } catch (_: IllegalArgumentException) {
                return null
            }
            return of(bytes, hybrid = text.startsWith(HYBRID, at + prefix.length + code.length), forGroup = prefix == GROUP_PREFIX)
        }

        /** What [bytes] gave. Null if it is not all there or not as it was. */
        fun of(bytes: ByteArray, hybrid: Boolean = true, forGroup: Boolean = false): Invite? {
            if (bytes.size != BYTES || bytes[0] != VERSION) return null
            val body = bytes.copyOf(BODY)
            if (!checksum(body).contentEquals(bytes.copyOfRange(BODY, bytes.size))) return null
            val buffer = ByteBuffer.wrap(body).apply { get() }
            val address = ByteArray(ADDRESS_BYTES).also { buffer.get(it) }
            val secret = ByteArray(SECRET_BYTES).also { buffer.get(it) }
            val expires = (buffer.int.toLong() and 0xffffffffL) * 1000
            return Invite(Base32.encode(address) + ".onion", secret, expires, hybrid, forGroup)
        }

        private fun checksum(body: ByteArray) =
            MessageDigest.getInstance("SHA-256").digest(body).copyOf(CHECK)
    }
}

/** The lower-case, unpadded base 32 that onion addresses are written in. */
internal object Base32 {
    private const val LETTERS = "abcdefghijklmnopqrstuvwxyz234567"

    fun encode(bytes: ByteArray): String = buildString {
        var bits = 0
        var held = 0
        for (b in bytes) {
            held = (held shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                append(LETTERS[(held shr bits) and 31])
            }
            held = held and ((1 shl bits) - 1)
        }
        if (bits > 0) append(LETTERS[(held shl (5 - bits)) and 31])
    }

    fun decode(text: String): ByteArray {
        val out = ByteArray(text.length * 5 / 8)
        var bits = 0
        var held = 0
        var n = 0
        for (c in text) {
            val value = LETTERS.indexOf(c)
            require(value >= 0) { "Not an onion address" }
            held = (held shl 5) or value
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out[n++] = (held shr bits).toByte()
                held = held and ((1 shl bits) - 1)
            }
        }
        return out
    }
}
