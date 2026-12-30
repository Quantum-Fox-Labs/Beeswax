package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import java.io.IOException
import java.math.BigInteger
import java.security.KeyPair
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

class HandoverTest {
    private val ask = Random(1).nextBytes(8)
    private val invite = Random(2).nextBytes(Handover.INVITE)
    private val keys = Handover.newKeys()
    private val sealed = Handover.seal(ask, 3, 7, keys.public, invite)

    private fun refused(why: String, work: () -> Unit) {
        val e = runCatching(work).exceptionOrNull()
        assertWithMessage(why).that(e).isInstanceOf(IOException::class.java)
    }

    private fun ByteArray.with(at: Int, bit: Int = 0) = clone().also { it[at] = (it[at].toInt() xor (1 shl bit)).toByte() }

    @Test fun `there and back, in the sizes that the frames count on`() {
        assertThat(keys.public).hasLength(1_249)
        assertThat(sealed).hasLength(1_245)
        assertThat(Handover.PUBLIC).isEqualTo(1_249)
        assertThat(Handover.ANSWER).isEqualTo(1_245)
        assertThat(Handover.open(ask, 3, 7, keys, sealed)).isEqualTo(invite)
        // It is sent again as it is, and opens again.
        assertThat(Handover.open(ask, 3, 7, keys, sealed)).isEqualTo(invite)
    }

    @Test fun `a hundred of them, all different`() {
        val answers = List(100) { n ->
            val keys = Handover.newKeys()
            val some = Random(n).nextBytes(Handover.INVITE)
            Handover.seal(ask, n, n + 1, keys.public, some).also { assertThat(Handover.open(ask, n, n + 1, keys, it)).isEqualTo(some) }
        }
        assertThat(answers.map { it.toList() }.toSet()).hasSize(100)
    }

    @Test fun `the same invite sealed twice for the same keys has nothing in common`() {
        val again = Handover.seal(ask, 3, 7, keys.public, invite)
        for ((from, to) in listOf(1 to 65, 65 to 1_153, 1_153 to 1_245)) {
            assertThat(again.copyOfRange(from, to)).isNotEqualTo(sealed.copyOfRange(from, to))
        }
        assertThat(Handover.open(ask, 3, 7, keys, again)).isEqualTo(invite)
    }

    @Test fun `the keys are the same after they were written down`() {
        val back = Handover.keys(keys.stored())
        assertThat(back.public).isEqualTo(keys.public)
        assertThat(Handover.open(ask, 3, 7, back, sealed)).isEqualTo(invite)
        assertThat(back.stored()).isEqualTo(keys.stored())
    }

    @Test fun `keys that were written down only in part are an ordinary error`() {
        val stored = keys.stored()
        for (size in listOf(0, 1, 64, 65, 128, 129, 130, stored.size - 1)) refused("$size bytes") { Handover.keys(stored.copyOf(size)) }
    }

    @Test fun `with any byte of the answer changed it does not open`() {
        for (at in sealed.indices) refused("byte $at") { Handover.open(ask, 3, 7, keys, sealed.with(at, at % 8)) }
    }

    @Test fun `with any byte of the question's keys changed on the way it does not open`() {
        for (at in keys.public.indices) refused("byte $at") {
            Handover.open(ask, 3, 7, keys, Handover.seal(ask, 3, 7, keys.public.with(at, at % 8), invite))
        }
    }

    @Test fun `an answer to another question, or between two others, does not open`() {
        for (at in ask.indices) refused("id, byte $at") { Handover.open(ask.with(at), 3, 7, keys, sealed) }
        for ((asker, allower) in listOf(4 to 7, 3 to 8, 7 to 3, 3 to 3, 7 to 7, 3 + 65_536 to 7, 3 to 7 + 65_536, 0 to 0, -1 to 7)) {
            refused("$asker and $allower") { Handover.open(ask, asker, allower, keys, sealed) }
        }
    }

    @Test fun `nobody else's keys open it, nor either half of them`() {
        val others = Handover.newKeys()
        refused("others") { Handover.open(ask, 3, 7, others, sealed) }
        refused("P-256 alone") { Handover.open(ask, 3, 7, Handover.Keys(keys.point, others.kem), sealed) }
        refused("ML-KEM alone") { Handover.open(ask, 3, 7, Handover.Keys(others.point, keys.kem), sealed) }
        // And with the right public halves said, as somebody would who saw the question go by.
        refused("P-256 without the ML-KEM secret") {
            Handover.open(ask, 3, 7, Handover.Keys(keys.point, MlKem.KeyPair(keys.kem.public, others.kem.private)), sealed)
        }
        refused("ML-KEM without the P-256 secret") {
            Handover.open(ask, 3, 7, Handover.Keys(KeyPair(keys.point.public, others.point.private), keys.kem), sealed)
        }
    }

    /** P-256's prime, and a point that is on the curve: its base. */
    private val p = BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
    private val gx = BigInteger("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296", 16)
    private val gy = BigInteger("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5", 16)

    private fun point(x: BigInteger, y: BigInteger, first: Int = 4): ByteArray =
        byteArrayOf(first.toByte()) + listOf(x, y).map { n -> n.toByteArray().takeLast(32).toByteArray().let { ByteArray(32 - it.size) + it } }.reduce(ByteArray::plus)

    @Test fun `a point that is no key is refused by both`() {
        val hostile = mapOf(
            "nothing" to ByteArray(65),
            "zero" to point(BigInteger.ZERO, BigInteger.ZERO),
            "beside the curve" to point(gx, gy + BigInteger.ONE),
            "the two swapped" to point(gy, gx),
            "x as large as the prime" to point(p, gy),
            "y as large as the prime" to point(gx, p),
            "all ones" to ByteArray(65) { -1 }.also { it[0] = 4 },
            "the short form" to point(gx, gy, first = 2),
            "the other short form" to point(gx, gy, first = 3),
            "the mixed form" to point(gx, gy, first = 7),
        )
        for ((what, bad) in hostile) {
            refused("$what, asked with") { Handover.seal(ask, 3, 7, bad + keys.kem.public, invite) }
            refused("$what, answered with") { Handover.open(ask, 3, 7, keys, bad + sealed.copyOfRange(65, sealed.size)) }
        }
        // The point these were made from is good, so it was not for something else that they were refused.
        Handover.seal(ask, 3, 7, point(gx, gy) + keys.kem.public, invite)
    }

    @Test fun `an ML-KEM key that is none is refused`() {
        val point = keys.public.copyOf(65)
        refused("all ones") { Handover.seal(ask, 3, 7, point + ByteArray(MlKem.PUBLIC) { -1 }, invite) }
        // One number of it just too large: 3329, of which only what is below counts.
        val large = keys.kem.public.clone().also { it[0] = 0x01; it[1] = ((it[1].toInt() and 0xf0) or 0x0d).toByte() }
        refused("one too large") { Handover.seal(ask, 3, 7, point + large, invite) }
    }

    @Test fun `anything of another size is an ordinary error`() {
        for (size in listOf(0, 1, 64, 65, 1_248, 1_250, 2_031)) refused("keys of $size") { Handover.seal(ask, 3, 7, ByteArray(size) { 4 }, invite) }
        for (size in listOf(0, 75, 77)) refused("an invite of $size") { Handover.seal(ask, 3, 7, keys.public, ByteArray(size)) }
        for (size in 0 until sealed.size) refused("an answer of $size") { Handover.open(ask, 3, 7, keys, sealed.copyOf(size)) }
        refused("an answer too long") { Handover.open(ask, 3, 7, keys, sealed + 0) }
        for (size in listOf(0, 7, 9)) {
            refused("an id of $size") { Handover.seal(ByteArray(size), 3, 7, keys.public, invite) }
            refused("an id of $size") { Handover.open(ByteArray(size), 3, 7, keys, sealed) }
        }
    }

    @Test fun `random bytes never open and never throw anything else`() {
        val random = Random(9)
        repeat(200) {
            refused("answer $it") { Handover.open(ask, 3, 7, keys, random.nextBytes(Handover.ANSWER).also { b -> b[0] = 4 }) }
            refused("keys $it") { Handover.seal(ask, 3, 7, random.nextBytes(Handover.PUBLIC).also { b -> b[0] = 4 }, invite) }
            refused("stored $it") { Handover.keys(random.nextBytes(random.nextInt(300))) }
        }
    }

    /**
     * The asker's side worked out once more from the description alone. Two phones with different
     * versions have to agree on this, so if it fails, it is the app that has to change back.
     */
    @Test fun `the key is made as it was first described`() {
        fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
        fun hmac(key: ByteArray, b: ByteArray) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(b) }
        val label = "qfox walkie ask 1".toByteArray()
        val (point, box, closed) = listOf(0 to 65, 65 to 1_153, 1_153 to 1_245).map { (from, to) -> sealed.copyOfRange(from, to) }
        val said = label + ask + byteArrayOf(0, 0, 0, 3) + byteArrayOf(0, 0, 0, 7) + keys.public + point
        val first = hmac(label, Handshake.agree(keys.point, point) + sha256(said))
        val root = hmac(first, keys.kem.open(box) + sha256(said + box))
        val key = SecretKeySpec(hmac(root, label + byteArrayOf(1)), "AES")
        val opened = Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, ByteArray(12))); doFinal(closed) }
        assertThat(opened).isEqualTo(invite)
    }

    /** What the invite in the answer is: the body and checksum of an ordinary one. */
    @Test fun `an invite is as large as this takes it to be`() {
        val code = Invite(Base32.encode(Random(3).nextBytes(35)) + ".onion", Random(4).nextBytes(32), 1_800_000_000_000).encode()
        val bytes = Base64.getUrlDecoder().decode(code.removePrefix(Invite.PREFIX).substringBefore('.'))
        assertThat(bytes).hasLength(Handover.INVITE)
        assertThat(Handover.open(ask, 3, 7, keys, Handover.seal(ask, 3, 7, keys.public, bytes))).isEqualTo(bytes)
    }
}
