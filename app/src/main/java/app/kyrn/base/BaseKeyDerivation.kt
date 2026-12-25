package app.kyrn.base

import app.kyrn.kaspa.core.Bip32
import app.kyrn.kaspa.core.Bip39
import fr.acinq.secp256k1.Secp256k1 as NativeSecp256k1
import java.util.Locale

object BaseKeyDerivation {
    const val DERIVATION_PATH: String = BaseConstants.DERIVATION_PATH

    @PublishedApi
    internal class DerivedBaseKey(
        val privateKey: ByteArray,
        val address: String
    ) {
        fun zeroize() {
            privateKey.fill(0)
        }

        override fun toString(): String = "DerivedBaseKey(address=$address)"
    }

    fun addressFromEntropy(
        entropy: ByteArray?,
        path: String = DERIVATION_PATH
    ): String? {
        if (entropy == null || entropy.size != 32) return null
        return useBaseSigningKey(entropy, path = path) { _, address -> address }
    }

    fun addressFromMnemonic(
        words: List<String>,
        path: String = DERIVATION_PATH
    ): String = useBaseSigningKeyFromMnemonic(words, path = path) { _, address -> address }

    inline fun <T> useBaseSigningKey(
        entropy: ByteArray?,
        path: String = DERIVATION_PATH,
        block: (privateKey: ByteArray, address: String) -> T
    ): T? {
        val derived = deriveFromEntropyInternal(entropy, path) ?: return null
        return try {
            block(derived.privateKey, derived.address)
        } finally {
            derived.zeroize()
        }
    }

    inline fun <T> useBaseSigningKeyFromMnemonic(
        words: List<String>,
        path: String = DERIVATION_PATH,
        block: (privateKey: ByteArray, address: String) -> T
    ): T {
        val derived = deriveFromMnemonicInternal(words, path)
        return try {
            block(derived.privateKey, derived.address)
        } finally {
            derived.zeroize()
        }
    }

    @PublishedApi
    internal fun deriveFromEntropyInternal(
        entropy: ByteArray?,
        path: String = DERIVATION_PATH
    ): DerivedBaseKey? {
        if (entropy == null || entropy.size != 32) return null
        return try {
            val words = Bip39.entropyToMnemonic(entropy)
            deriveFromMnemonicInternal(words, path)
        } catch (_: Exception) {
            null
        }
    }

    @PublishedApi
    internal fun deriveFromMnemonicInternal(
        words: List<String>,
        path: String = DERIVATION_PATH
    ): DerivedBaseKey {
        val normalizedWords = words.map { it.trim().lowercase(Locale.ROOT) }
        require(Bip39.isValidMnemonic(normalizedWords)) { "Invalid BIP-39 mnemonic" }
        val seed = Bip39.mnemonicToSeed(normalizedWords, "")
        var master: Bip32.ExtendedKey? = null
        var child: Bip32.ExtendedKey? = null
        var priv: ByteArray? = null
        return try {
            master = Bip32.fromSeed(seed)
            child = master.derivePath(path)
            val derivedPriv = child.privateKey?.copyOf() ?: error("Expected private key at $path")
            priv = derivedPriv
            val address = addressFromPrivateKey(derivedPriv)
            DerivedBaseKey(privateKey = derivedPriv, address = address)
        } catch (t: Throwable) {
            priv?.fill(0)
            throw t
        } finally {
            seed.fill(0)
            master?.zeroize()
            child?.zeroize()
        }
    }

    internal fun uncompressedPublicKey(privateKey: ByteArray): ByteArray {
        require(privateKey.size == 32 && NativeSecp256k1.secKeyVerify(privateKey)) {
            "Invalid secp256k1 private key"
        }
        val uncompressed = NativeSecp256k1.pubkeyCreate(privateKey)
        if (uncompressed.size != 65 || uncompressed[0] != 0x04.toByte()) {
            uncompressed.fill(0)
            error("Unexpected secp256k1 uncompressed public key encoding")
        }
        return uncompressed
    }

    internal fun compressedPublicKey(privateKey: ByteArray): ByteArray {
        val uncompressed = uncompressedPublicKey(privateKey)
        return try {
            NativeSecp256k1.pubKeyCompress(uncompressed)
        } finally {
            uncompressed.fill(0)
        }
    }

    internal fun addressFromPrivateKey(privateKey: ByteArray): String {
        val uncompressed = uncompressedPublicKey(privateKey)
        return try {
            addressFromUncompressedPublicKey(uncompressed)
        } finally {
            uncompressed.fill(0)
        }
    }

    internal fun addressFromUncompressedPublicKey(uncompressed65: ByteArray): String {
        require(uncompressed65.size == 65 && uncompressed65[0] == 0x04.toByte()) {
            "Expected 65-byte uncompressed secp256k1 public key"
        }
        val hash = Keccak.keccak256(uncompressed65, 1, 64)
        val addr20 = hash.copyOfRange(12, 32)
        return Eip55.checksum(addr20)
    }
}
