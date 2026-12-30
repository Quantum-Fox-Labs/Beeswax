package dev.quantumfox.walkie.core

import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import java.io.IOException
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.MessageDigest
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * An invite handed from one member of a group to another, through the host's phone, without the
 * host's phone being able to read it.
 *
 *     asker → allower   a P-256 key and an ML-KEM key, made for this one question
 *     allower → asker   a P-256 key made for this one answer, a second secret sealed to the
 *                       ML-KEM key, and the invite sealed with what comes from the two
 *
 * The key is mixed as in [Handshake], in two steps, so it stays unknown to anybody who is missing
 * either secret. Which question it was, and the numbers of the two in the group, go into the key
 * as well: an answer opens for the one question it was given to and for nothing else.
 *
 * There is no secret the two already share. A host with a changed app can put keys of its own in
 * the place of theirs, and nothing here can tell. The numbers the two compare afterwards do.
 */
internal object Handover {
    /** What an asker sends. */
    const val PUBLIC = Handshake.POINT + MlKem.PUBLIC
    /** The body of an [Invite] with its checksum. That it is a post-quantum one goes without saying. */
    const val INVITE = 76
    private const val TAG = 16
    /** What comes back. */
    const val ANSWER = Handshake.POINT + MlKem.SEALED + INVITE + TAG
    /** The id of a question. */
    const val ID = 8

    private const val SEED = 64
    private val LABEL = "qfox walkie ask 1".toByteArray()

    /** The keys for one question. Not to be used for a second one. */
    class Keys internal constructor(internal val point: KeyPair, internal val kem: MlKem.KeyPair) {
        val public: ByteArray get() = Handshake.encode(point.public as ECPublicKey) + kem.public

        /** All of it, the private halves too: only for the sealed file. See [keys]. */
        fun stored(): ByteArray = Handshake.encode(point.public as ECPublicKey) + kem.private.seed + point.private.encoded
    }

    fun newKeys() = Keys(Handshake.newKeyPair(), MlKem.newKeyPair())

    /** What [Keys.stored] gave. */
    fun keys(stored: ByteArray): Keys = orUnusable {
        if (stored.size <= Handshake.POINT + SEED) throw IOException("Unusable key")
        val factory = KeyFactory.getInstance("EC")
        val private = factory.generatePrivate(PKCS8EncodedKeySpec(stored.copyOfRange(Handshake.POINT + SEED, stored.size))) as ECPrivateKey
        val place = ECPoint(BigInteger(1, stored.copyOfRange(1, 33)), BigInteger(1, stored.copyOfRange(33, 65)))
        val public = factory.generatePublic(ECPublicKeySpec(place, private.params))
        val kem = MLKEMPrivateKeyParameters(MlKem.PARAMETERS, stored.copyOfRange(Handshake.POINT, Handshake.POINT + SEED))
        Keys(KeyPair(public, private), MlKem.KeyPair(kem.publicKey, kem))
    }

    /**
     * Seals [invite] for whoever asked with [public]. Every call makes another answer, so it is
     * done once, and what comes out is kept and sent again as it is.
     *
     * @param ask the question's id.
     * @param asker the number in the group of who asked, and [allower] of who answers.
     */
    fun seal(ask: ByteArray, asker: Int, allower: Int, public: ByteArray, invite: ByteArray): ByteArray = orUnusable {
        if (ask.size != ID || public.size != PUBLIC || invite.size != INVITE) throw IOException("Not the right size")
        val mine = Handshake.newKeyPair()
        val point = Handshake.encode(mine.public as ECPublicKey)
        val shared = Handshake.agree(mine, public.copyOf(Handshake.POINT))
        val (extra, box) = MlKem.seal(public.copyOfRange(Handshake.POINT, PUBLIC))
        val key = mix(said(ask, asker, allower, public, point), shared, box, extra)
        point + box + cipher(Cipher.ENCRYPT_MODE, key).doFinal(invite)
    }

    /** The invite in [sealed]. Throws if that is not the answer to this very question. */
    fun open(ask: ByteArray, asker: Int, allower: Int, keys: Keys, sealed: ByteArray): ByteArray = orUnusable {
        if (ask.size != ID || sealed.size != ANSWER) throw IOException("Not the right size")
        val point = sealed.copyOf(Handshake.POINT)
        val box = sealed.copyOfRange(Handshake.POINT, Handshake.POINT + MlKem.SEALED)
        val key = mix(said(ask, asker, allower, keys.public, point), Handshake.agree(keys.point, point), box, keys.kem.open(box))
        cipher(Cipher.DECRYPT_MODE, key).doFinal(sealed, Handshake.POINT + MlKem.SEALED, INVITE + TAG)
    }

    /** Every part is of one length, so it can be read in one way only. */
    private fun said(ask: ByteArray, asker: Int, allower: Int, public: ByteArray, point: ByteArray) =
        LABEL + ask + ByteBuffer.allocate(8).putInt(asker).putInt(allower).array() + public + point

    /** Two steps, the second on top of the first one's outcome, as in [Handshake]. Then the key itself. */
    private fun mix(said: ByteArray, shared: ByteArray, box: ByteArray, extra: ByteArray): ByteArray {
        val first = Handshake.hmac(LABEL, shared + sha256(said))
        val root = Handshake.hmac(first, extra + sha256(said + box))
        return Handshake.hmac(root, LABEL + 1)
    }

    private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)

    /** The nonce is nothing but zeros, because each key seals one invite and never another. */
    private fun cipher(mode: Int, key: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG * 8, ByteArray(12))) }

    /** Whatever is wrong with something from another phone, it comes out as one kind of exception. */
    private inline fun <T> orUnusable(work: () -> T): T = try {
        work()
    } catch (e: GeneralSecurityException) {
        throw IOException("It did not open", e)
    } catch (e: IllegalArgumentException) {
        throw IOException("Unusable key", e)
    }
}
