package dev.quantumfox.walkie.core

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The other end hung up on our opening message: it does not know the key we used. */
class RefusedException : IOException("The other phone refused the key")

/** What both ends hold once they have proved themselves to each other. */
class Session(
    val sendKey: ByteArray,
    val receiveKey: ByteArray,
    /** Replaces the invite's secret after the first meeting. */
    val channelKey: ByteArray,
    /** Twenty digits that match on both phones only if nobody is standing in between. */
    val code: String,
    /** The keys also rest on ML-KEM, so both phones have a version that can do that. */
    val hybrid: Boolean,
)

/**
 * Two ends that share a secret agree on fresh keys and prove to each other that they
 * hold it. The same shape as TLS 1.3 resuming with a pre-shared key: an ephemeral
 * Diffie-Hellman exchange, bound to the secret, with a proof from each side over
 * everything said so far.
 *
 *     caller → host   "QFW2", caller's one-time key, proof of the secret
 *     host → caller   host's one-time key, its one-time ML-KEM key, proof over all so far
 *     caller → host   a second secret sealed to that ML-KEM key, proof over everything
 *
 * The keys come from three things together: the shared secret, P-256 and ML-KEM-768. A
 * quantum computer would undo P-256, and the shared secret came from an invite somebody
 * may have copied; recorded traffic stays closed as long as any one of the three holds.
 * This happens on every connection, because the shared secret stays the same after the
 * first meeting and would otherwise open all the later ones.
 *
 * "QFW1" is the same without ML-KEM, for versions from before ML-KEM was added. Such a
 * host checks the opening, which is alike in both, and hangs up at the "2"; the caller
 * then calls again the old way ([call] with hybrid = false). Once two phones have done it
 * the new way neither will go back; see [Contact.hybrid].
 *
 * Tor already encrypts an onion connection end to end. This is on top, so that knowing
 * the address is not enough to get in, and so that a stolen secret does not open
 * conversations that have already happened.
 *
 * P-256, HMAC-SHA-256 and AES-GCM because every Android this app runs on has them built
 * in; X25519 and ChaCha20 only arrive in later versions.
 */
object Handshake {

    private val OLD_MAGIC = "QFW1".toByteArray()
    private val MAGIC = "QFW2".toByteArray()
    internal const val POINT = 65
    private const val PROOF = 32

    /**
     * @param agreed called once the host has proved itself and *before* our own proof is
     *   sent. The host switches to the new key on receiving that proof, so ours has to be
     *   written down first or a crash in between would leave the two with no key in common.
     */
    fun call(input: InputStream, output: OutputStream, secret: ByteArray, hybrid: Boolean = true, agreed: (Session) -> Unit = {}): Session {
        val data = DataInputStream(input)
        val mine = newKeyPair()
        val opening = (if (hybrid) MAGIC else OLD_MAGIC) + encode(mine.public as ECPublicKey)
        output.write(opening + hmac(derive(secret, "opening"), opening))
        output.flush()

        val theirs = ByteArray(POINT)
        val proof = ByteArray(PROOF)
        val first = data.read()
        if (first < 0) throw RefusedException()
        theirs[0] = first.toByte()
        data.readFully(theirs, 1, POINT - 1)
        val theirKem = ByteArray(if (hybrid) MlKem.PUBLIC else 0).also { data.readFully(it) }
        data.readFully(proof)

        val said = opening + theirs + theirKem
        var schedule = Schedule(secret, agree(mine, theirs), said, hybrid)
        if (!MessageDigest.isEqual(proof, schedule.hostProof)) throw IOException("The other phone could not prove itself")
        var sealed = ByteArray(0)
        if (hybrid) {
            val (extra, box) = MlKem.seal(theirKem)
            sealed = box
            schedule = Schedule(schedule.root, extra, said + sealed, true)
        }
        val session = schedule.session(caller = true)
        agreed(session)
        output.write(sealed + schedule.callerProof)
        output.flush()
        return session
    }

    /** [onlyHybrid]: turn away a caller who has this [secret] and wants to leave ML-KEM out. */
    class Key(val secret: ByteArray, val onlyHybrid: Boolean)

    /** With one key and no other. */
    fun answer(input: InputStream, output: OutputStream, secret: ByteArray, onlyHybrid: Boolean = false, proven: () -> Unit = {}): Session =
        answer(input, output, listOf(Key(secret, onlyHybrid))) { proven() }.first

    /**
     * Answers with the place in [keys] of the one that fitted.
     *
     * @param proven called with that place once the opening has shown that the caller holds the secret.
     */
    fun answer(input: InputStream, output: OutputStream, keys: List<Key>, proven: (Int) -> Unit = {}): Pair<Session, Int> {
        val data = DataInputStream(input)
        val opening = ByteArray(MAGIC.size + POINT).also { data.readFully(it) }
        val openingProof = ByteArray(PROOF).also { data.readFully(it) }
        // Checked before any other work, so a stranger who learned the address costs
        // nothing and learns nothing: the line just goes dead. All of the keys are tried
        // before any is looked at, so how long it takes does not tell which one fitted.
        val fits = keys.map { MessageDigest.isEqual(openingProof, hmac(derive(it.secret, "opening"), opening)) }
        val which = fits.indexOf(true)
        if (which < 0) throw RefusedException()
        val secret = keys[which].secret
        val magic = opening.copyOf(MAGIC.size)
        val hybrid = magic.contentEquals(MAGIC)
        if (!hybrid && !magic.contentEquals(OLD_MAGIC)) throw IOException("Not a walkie-talkie")
        if (!hybrid && keys[which].onlyHybrid) throw RefusedException()
        proven(which)

        val mine = newKeyPair()
        val myPoint = encode(mine.public as ECPublicKey)
        val myKem = if (hybrid) MlKem.newKeyPair() else null
        val offer = myPoint + (myKem?.public ?: ByteArray(0))
        var schedule = Schedule(secret, agree(mine, opening.copyOfRange(MAGIC.size, opening.size)), opening + offer, hybrid)
        output.write(offer + schedule.hostProof)
        output.flush()
        if (myKem != null) {
            val sealed = ByteArray(MlKem.SEALED).also { data.readFully(it) }
            schedule = Schedule(schedule.root, myKem.open(sealed), opening + offer + sealed, true)
        }
        val callerProof = ByteArray(PROOF).also { data.readFully(it) }
        if (!MessageDigest.isEqual(callerProof, schedule.callerProof)) throw RefusedException()
        return schedule.session(caller = false) to which
    }

    /**
     * One step of mixing what the two have in common into keys. ML-KEM is a second step on
     * top of the first one's [root], the way TLS 1.3 chains its secrets, so what comes out
     * is unknown to anybody who is missing either.
     */
    private class Schedule(secret: ByteArray, shared: ByteArray, transcript: ByteArray, private val hybrid: Boolean) {
        private fun derive(key: ByteArray, label: String) = derive(key, label, if (hybrid) 2 else 1)
        val root = hmac(secret, shared + MessageDigest.getInstance("SHA-256").digest(transcript))
        val hostProof = derive(root, "host proof")
        val callerProof = derive(root, "caller proof")

        fun session(caller: Boolean): Session {
            val fromCaller = derive(root, "caller to host")
            val fromHost = derive(root, "host to caller")
            return Session(
                sendKey = if (caller) fromCaller else fromHost,
                receiveKey = if (caller) fromHost else fromCaller,
                channelKey = derive(root, "channel key"),
                code = BigInteger(1, derive(root, "code")).mod(BigInteger.TEN.pow(20)).toString().padStart(20, '0'),
                hybrid = hybrid,
            )
        }
    }

    /** HKDF's expand step for one block, which is all any of these keys needs. */
    private fun derive(key: ByteArray, label: String, version: Int = 1) = hmac(key, "qfox walkie $version $label".toByteArray() + 1)

    internal fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    internal fun newKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").run { initialize(ECGenParameterSpec("secp256r1")); generateKeyPair() }

    internal fun encode(key: ECPublicKey): ByteArray = byteArrayOf(4) + fixed(key.w.affineX) + fixed(key.w.affineY)

    private fun fixed(n: BigInteger): ByteArray {
        val raw = n.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        return ByteArray(32 - raw.size) + raw
    }

    internal fun agree(mine: KeyPair, theirs: ByteArray): ByteArray {
        val params = (mine.public as ECPublicKey).params
        if (theirs[0] != 4.toByte()) throw IOException("Unusable key")
        val point = ECPoint(BigInteger(1, theirs.copyOfRange(1, 33)), BigInteger(1, theirs.copyOfRange(33, 65)))
        requireOnCurve(point, params)
        val key = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params))
        return KeyAgreement.getInstance("ECDH").run { init(mine.private); doPhase(key, true); generateSecret() }
    }

    /** A point off the curve can be chosen to give a private key away; not every provider checks. */
    private fun requireOnCurve(point: ECPoint, params: ECParameterSpec) {
        val p = (params.curve.field as ECFieldFp).p
        val (x, y) = point.affineX to point.affineY
        if (x >= p || y >= p) throw IOException("Unusable key")
        val right = x.pow(3).add(params.curve.a.multiply(x)).add(params.curve.b).mod(p)
        if (y.pow(2).mod(p) != right) throw IOException("Unusable key")
    }
}
