package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Provider
import java.security.SecureRandomSpi
import java.security.Security
import java.security.spec.AlgorithmParameterSpec
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger

/**
 * The bytes of a handshake where nothing is left to chance, held against those of an earlier version,
 * when a phone still tried one key only. If this fails, it is the app that has to change back.
 */
class HandshakeBytesTest {

    @Test fun `a handshake with one key says the same bytes as before there could be several`() {
        assertThat(listOf(recorded(hybrid = true), recorded(hybrid = false))).containsExactly(NOW, EARLY).inOrder()
    }

    private fun recorded(hybrid: Boolean): String {
        val secret = ByteArray(32) { (it * 7 + 1).toByte() }
        val chance = NoChance()
        Security.insertProviderAt(chance, 1)
        try {
            val toHost = PipedOutputStream(); val hostIn = PipedInputStream(toHost, 4096)
            val toCaller = PipedOutputStream(); val callerIn = PipedInputStream(toCaller, 4096)
            val fromHost = Copied(toCaller); val fromCaller = Copied(toHost)
            val host = CompletableFuture.supplyAsync { Handshake.answer(hostIn, fromHost, secret) }
            val caller = Handshake.call(callerIn, fromCaller, secret, hybrid)
            val sessions = listOf(caller, host.get())
            return "caller ${fromCaller.said}, host ${fromHost.said}, " +
                sessions.joinToString { sum(it.sendKey + it.receiveKey + it.channelKey) + " " + it.code + " " + it.hybrid }
        } finally {
            Security.removeProvider(chance.name)
        }
    }

    private class Copied(private val to: OutputStream) : OutputStream() {
        private var all = ByteArray(0)
        val said get() = "${all.size} bytes ${sum(all)}"
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))
        override fun write(b: ByteArray, off: Int, len: Int) { all += b.copyOfRange(off, off + len); to.write(b, off, len) }
        override fun flush() = to.flush()
    }

    /** Two pairs of keys, the caller's and then the host's, and random bytes that count from zero. */
    @Suppress("DEPRECATION")
    private class NoChance : Provider("NoChance", 1.0, "for one test") {
        private val made = AtomicInteger()

        init {
            putService(object : Service(this, "KeyPairGenerator", "EC", "none", null, null) {
                override fun newInstance(parameter: Any?): Any = Fixed()
            })
            putService(object : Service(this, "SecureRandom", "Counting", "none", null, null) {
                override fun newInstance(parameter: Any?): Any = Counting()
            })
        }

        private inner class Fixed : KeyPairGenerator("EC") {
            override fun initialize(params: AlgorithmParameterSpec?) = Unit
            override fun generateKeyPair() = PAIRS[made.getAndIncrement()]
        }

        private class Counting : SecureRandomSpi() {
            private var n = 0
            override fun engineSetSeed(seed: ByteArray?) = Unit
            override fun engineNextBytes(bytes: ByteArray) { for (i in bytes.indices) bytes[i] = n++.toByte() }
            override fun engineGenerateSeed(size: Int) = ByteArray(size)
        }
    }

    private companion object {
        fun sum(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).take(8).joinToString("") { "%02x".format(it) }

        /** From RFC 5903, 8.1. */
        val PAIRS = listOf(
            pair(
                "C88F01F510D9AC3F70A292DAA2316DE544E9AAB8AFE84049C62A9C57862D1433",
                "DAD0B65394221CF9B051E1FECA5787D098DFE637FC90B9EF945D0C3772581180",
                "5271A0461CDB8252D61F1C456FA3E59AB1F45B33ACCF5F58389E0577B8990BB3",
            ),
            pair(
                "C6EF9C5D78AE012A011164ACB397CE2088685D8F06BF9BE0B283AB46476BEE53",
                "D12DFB5289C8D4F81208B70270398C342296970A0BCCB74C736FC7554494BF63",
                "56FBF3CA366CC23E8157854C13C58D6AAC23F046ADA30F8353E74F33039872AB",
            ),
        )

        fun pair(d: String, x: String, y: String): KeyPair {
            val curve = AlgorithmParameters.getInstance("EC").run { init(ECGenParameterSpec("secp256r1")); getParameterSpec(ECParameterSpec::class.java) }
            val keys = KeyFactory.getInstance("EC")
            return KeyPair(
                keys.generatePublic(ECPublicKeySpec(ECPoint(BigInteger(x, 16), BigInteger(y, 16)), curve)),
                keys.generatePrivate(ECPrivateKeySpec(BigInteger(d, 16), curve)),
            )
        }

        const val NOW = "caller 1221 bytes 6e7dcc8eb447607f, host 1281 bytes 5737178813fd1fae, " +
            "ff720f67277920ba 90272198875501879511 true, 2296f0bc64fdbcbc 90272198875501879511 true"
        const val EARLY = "caller 133 bytes c7700147aad5962e, host 97 bytes 4bc8098c3b55f4a7, " +
            "02dbf55ef349d3c7 28431994505125106732 false, 639d7a2753607d5b 28431994505125106732 false"
    }
}
