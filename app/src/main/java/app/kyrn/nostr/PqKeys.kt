package app.kyrn.nostr

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters

object PqKeys {
    const val WALLET_SEED_BYTES = 32
    const val XONLY_BYTES = 32
    const val SEED_BYTES = 64
    const val PUBLIC_KEY_BYTES = 1184

    private val SALT = "pqdm-mlkem768-v1".toByteArray(Charsets.UTF_8)
    private val PARAMS: MLKEMParameters = MLKEMParameters.ml_kem_768

    fun deriveSeed64(walletSeed: ByteArray, ownXOnly: ByteArray): ByteArray {
        require(walletSeed.size == WALLET_SEED_BYTES) { "wallet seed must be 32 bytes" }
        require(ownXOnly.size == XONLY_BYTES) { "public key must be 32 bytes" }
        val out = ByteArray(SEED_BYTES)
        val hkdf = HKDFBytesGenerator(SHA256Digest())
        hkdf.init(HKDFParameters(walletSeed, SALT, ownXOnly))
        hkdf.generateBytes(out, 0, out.size)
        return out
    }

    fun privateKeyFromSeed64(seed64: ByteArray): MLKEMPrivateKeyParameters {
        require(seed64.size == SEED_BYTES) { "seed must be 64 bytes" }
        return MLKEMPrivateKeyParameters(PARAMS, seed64)
    }

    fun publicKeyFor(walletSeed: ByteArray, ownXOnly: ByteArray): ByteArray {
        val seed64 = deriveSeed64(walletSeed, ownXOnly)
        var sk: MLKEMPrivateKeyParameters? = null
        try {
            sk = privateKeyFromSeed64(seed64)
            return sk.publicKey
        } finally {
            seed64.fill(0)
            try { sk?.destroy() } catch (_: Exception) { }
        }
    }

    fun <T> withPrivateKey(walletSeed: ByteArray, ownXOnly: ByteArray, block: (MLKEMPrivateKeyParameters) -> T): T {
        val seed64 = deriveSeed64(walletSeed, ownXOnly)
        var sk: MLKEMPrivateKeyParameters? = null
        try {
            sk = privateKeyFromSeed64(seed64)
            return block(sk)
        } finally {
            seed64.fill(0)
            try { sk?.destroy() } catch (_: Exception) { }
        }
    }

    fun parsePublicKey(bytes: ByteArray?): MLKEMPublicKeyParameters? {
        if (bytes == null || bytes.size != PUBLIC_KEY_BYTES) return null
        return try {
            MLKEMPublicKeyParameters(PARAMS, bytes)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
