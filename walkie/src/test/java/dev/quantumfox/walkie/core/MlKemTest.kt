package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom

class MlKemTest {

    /** Gives out the numbers from [next] upwards, in place of chance. */
    private class Counting(private var next: Int) : SecureRandom() {
        override fun nextBytes(bytes: ByteArray) { for (i in bytes.indices) bytes[i] = next++.toByte() }
    }

    private fun sha256(b: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(b))
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /**
     * The same sums done by OpenSSL 3.5.7, which shares no code with Bouncy Castle:
     *
     *     openssl genpkey -algorithm ML-KEM-768 -pkeyopt hexseed:000102…3f
     *     openssl pkeyutl -encap -pkeyopt hexikme:646566…83
     */
    @Test fun `agrees with OpenSSL to the last byte`() {
        val pair = MlKem.newKeyPair(Counting(0))
        assertThat(sha256(pair.public)).isEqualTo("0b7934c83125c788995e2ba6bd761e33046b3e40571be53e023309a29f398cc9")
        val (secret, sealed) = MlKem.seal(pair.public, Counting(100))
        assertThat(sha256(sealed)).isEqualTo("57fe559432dbb3c5547c73f155820622f7efdd532e4330360a36ebf7d2ddec55")
        assertThat(hex(secret)).isEqualTo("c5a74110c158acbaf9c01deb86fa6cc10c14533feda54bec1fdd000d61f07e4e")
        assertThat(pair.open(sealed)).isEqualTo(secret)
    }

    @Test fun `what was altered opens to something else, and nonsense is no key`() {
        val pair = MlKem.newKeyPair()
        assertThat(pair.public).hasLength(MlKem.PUBLIC)
        val (secret, sealed) = MlKem.seal(pair.public)
        assertThat(sealed).hasLength(MlKem.SEALED)
        sealed[3] = (sealed[3] + 1).toByte()
        assertThat(pair.open(sealed)).isNotEqualTo(secret)
        assertThrows(IOException::class.java) { MlKem.seal(ByteArray(MlKem.PUBLIC) { -1 }) }
    }
}
