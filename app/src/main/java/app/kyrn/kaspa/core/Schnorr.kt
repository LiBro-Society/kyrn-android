package app.kyrn.kaspa.core

import fr.acinq.secp256k1.Secp256k1 as NativeSecp256k1
import java.security.SecureRandom

object Schnorr {
    private val secureRandom = SecureRandom()

    fun sign(message: ByteArray, privateKey: ByteArray): ByteArray {
        require(message.size == 32) { "BIP-340 message must be 32 bytes" }
        require(privateKey.size == 32 && NativeSecp256k1.secKeyVerify(privateKey)) {
            "Invalid secp256k1 private key"
        }
        val auxRand = ByteArray(32)
        return try {
            secureRandom.nextBytes(auxRand)
            NativeSecp256k1.signSchnorr(message, privateKey, auxRand)
        } finally {
            auxRand.fill(0)
        }
    }

    fun publicKeyXOnly(privateKey: ByteArray): ByteArray {
        require(privateKey.size == 32 && NativeSecp256k1.secKeyVerify(privateKey)) {
            "Invalid secp256k1 private key"
        }
        val uncompressed = NativeSecp256k1.pubkeyCreate(privateKey)
        return try {
            require(uncompressed.size == 65 && uncompressed[0] == 0x04.toByte()) {
                "Unexpected secp256k1 public key encoding"
            }
            uncompressed.copyOfRange(1, 33)
        } finally {
            uncompressed.fill(0)
        }
    }

    fun verify(message: ByteArray, signature: ByteArray, pubKeyXOnly: ByteArray): Boolean {
        if (message.size != 32 || signature.size != 64 || pubKeyXOnly.size != 32) return false
        return try {
            NativeSecp256k1.verifySchnorr(signature, message, pubKeyXOnly)
        } catch (_: Exception) {
            false
        }
    }
}
