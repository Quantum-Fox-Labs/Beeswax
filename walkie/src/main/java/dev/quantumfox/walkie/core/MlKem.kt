package dev.quantumfox.walkie.core

import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.MLKEMKeyGenerationParameters
import org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import java.io.IOException
import java.security.SecureRandom

/**
 * ML-KEM-768 (FIPS 203), the key agreement meant to hold against a quantum computer. One
 * phone makes a [KeyPair] and sends the public half; the other seals a fresh secret to it.
 *
 * Bouncy Castle does the work, because most Android versions this app runs on have none of their own. Only
 * the classes named here and what they need end up in the app: see `proguard-rules.pro`
 * in `:app`.
 */
internal object MlKem {
    const val PUBLIC = 1184
    const val SEALED = 1088
    internal val PARAMETERS = MLKEMParameters.ml_kem_768

    class KeyPair internal constructor(val public: ByteArray, internal val private: MLKEMPrivateKeyParameters) {
        /** Never fails for something altered on the way: it gives a secret nobody else has. */
        fun open(sealed: ByteArray): ByteArray = MLKEMExtractor(private).extractSecret(sealed)
    }

    fun newKeyPair(random: SecureRandom = SecureRandom()): KeyPair {
        val pair = MLKEMKeyPairGenerator().run { init(MLKEMKeyGenerationParameters(random, PARAMETERS)); generateKeyPair() }
        return KeyPair((pair.public as MLKEMPublicKeyParameters).encoded, pair.private as MLKEMPrivateKeyParameters)
    }

    /** A new secret, and the form of it that only the holder of [public]'s other half can open. */
    fun seal(public: ByteArray, random: SecureRandom = SecureRandom()): Pair<ByteArray, ByteArray> = try {
        val made = MLKEMGenerator(random).generateEncapsulated(MLKEMPublicKeyParameters(PARAMETERS, public))
        made.secret to made.encapsulation
    } catch (e: IllegalArgumentException) {
        throw IOException("Unusable key", e)
    }
}
