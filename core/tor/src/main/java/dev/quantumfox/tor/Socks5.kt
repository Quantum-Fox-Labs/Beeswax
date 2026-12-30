package dev.quantumfox.tor

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Dialling through Tor's SOCKS port.
 *
 * Written out rather than using `java.net.Proxy`, for one reason that matters: the name
 * must be handed to Tor as a name. Anything that resolved it on the phone first would
 * announce the onion address to the network's DNS server.
 */
internal object Socks5 {

    /** Tor's own additions to the SOCKS codes, from its proposal 304. */
    private fun reason(code: Int) = when (code) {
        0xF0 -> "the address is not in the directory"
        0xF2 -> "the other phone did not answer an introduction"
        0xF3 -> "no meeting point"
        0xF6 -> "that is not an onion address"
        0xF7 -> "introduction timed out"
        else -> "code $code"
    }

    /**
     * @param isolation connections with different values never share a circuit, so two
     *   contacts cannot be tied together by the road they were reached on.
     * @param opened called with the socket before anything can block, so that whoever is
     *   waiting has something to close.
     */
    fun connect(
        proxyPort: Int,
        host: String,
        port: Int,
        isolation: String,
        timeoutMs: Int,
        opened: (Socket) -> Unit,
    ): Socket {
        val socket = Socket()
        try {
            opened(socket)
            socket.soTimeout = timeoutMs
            socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), proxyPort), 5_000)
            val out = socket.getOutputStream()
            val input = DataInputStream(socket.getInputStream())

            out.write(byteArrayOf(5, 1, 2)) // version 5, one method: user name and password
            out.flush()
            if (input.readUnsignedByte() != 5 || input.readUnsignedByte() != 2) {
                throw IOException("Unexpected SOCKS greeting")
            }
            val user = isolation.toByteArray(Charsets.UTF_8).also { require(it.size in 1..255) }
            out.write(byteArrayOf(1, user.size.toByte()) + user + byteArrayOf(1, 'x'.code.toByte()))
            out.flush()
            input.readUnsignedByte()
            if (input.readUnsignedByte() != 0) throw IOException("SOCKS sign-in refused")

            val name = host.toByteArray(Charsets.US_ASCII).also { require(it.size in 1..255) }
            out.write(
                byteArrayOf(5, 1, 0, 3, name.size.toByte()) + name +
                    byteArrayOf((port shr 8).toByte(), port.toByte()),
            )
            out.flush()
            input.readUnsignedByte()
            val result = input.readUnsignedByte()
            if (result != 0) throw IOException("Tor could not connect: ${reason(result)}")
            input.readUnsignedByte()
            val skip = when (input.readUnsignedByte()) {
                1 -> 4
                4 -> 16
                3 -> input.readUnsignedByte()
                else -> throw IOException("Unexpected SOCKS answer")
            }
            input.readFully(ByteArray(skip + 2))
            socket.soTimeout = 0
            socket.tcpNoDelay = true
            return socket
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }
}
