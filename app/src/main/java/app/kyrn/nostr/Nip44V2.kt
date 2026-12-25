package app.kyrn.nostr

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.engines.ChaCha7539Engine
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.util.Base64

object Nip44V2 {
    class Nip44Exception(message: String) : Exception(message)

    class MessageKeys(val chachaKey: ByteArray, val chachaNonce: ByteArray, val hmacKey: ByteArray) {
        fun wipe() {
            chachaKey.fill(0)
            chachaNonce.fill(0)
            hmacKey.fill(0)
        }
    }

    const val VERSION = 2
    const val MIN_PLAINTEXT_BYTES = 1
    const val MAX_PLAINTEXT_BYTES = 65_535
    const val MIN_PAYLOAD_CHARS = 132
    const val MAX_PAYLOAD_CHARS = 87_472
    const val MIN_DECODED_BYTES = 99
    const val MAX_DECODED_BYTES = 65_603

    private const val KEY_BYTES = 32
    private const val NONCE_BYTES = 32
    private const val MAC_BYTES = 32
    private val SALT = "nip44-v2".toByteArray(Charsets.UTF_8)
    private val secureRandom = SecureRandom()

    fun conversationKey(sharedX: ByteArray): ByteArray {
        if (sharedX.size != KEY_BYTES) throw Nip44Exception("invalid shared secret length")
        return HKDFBytesGenerator(SHA256Digest()).extractPRK(SALT, sharedX)
    }

    fun messageKeys(conversationKey: ByteArray, nonce: ByteArray): MessageKeys {
        if (conversationKey.size != KEY_BYTES) throw Nip44Exception("invalid conversation key length")
        if (nonce.size != NONCE_BYTES) throw Nip44Exception("invalid nonce length")
        val hkdf = HKDFBytesGenerator(SHA256Digest())
        hkdf.init(HKDFParameters.skipExtractParameters(conversationKey, nonce))
        val okm = ByteArray(76)
        try {
            hkdf.generateBytes(okm, 0, okm.size)
            return MessageKeys(
                chachaKey = okm.copyOfRange(0, 32),
                chachaNonce = okm.copyOfRange(32, 44),
                hmacKey = okm.copyOfRange(44, 76)
            )
        } finally {
            okm.fill(0)
        }
    }

    fun calcPaddedLen(unpaddedLen: Int): Int {
        if (unpaddedLen < MIN_PLAINTEXT_BYTES) throw Nip44Exception("invalid plaintext length")
        if (unpaddedLen <= 32) return 32
        val nextPower = 1 shl (31 - Integer.numberOfLeadingZeros(unpaddedLen - 1) + 1)
        val chunk = if (nextPower <= 256) 32 else nextPower / 8
        return chunk * ((unpaddedLen - 1) / chunk + 1)
    }

    internal fun pad(unpadded: ByteArray): ByteArray {
        val len = unpadded.size
        if (len < MIN_PLAINTEXT_BYTES || len > MAX_PLAINTEXT_BYTES) throw Nip44Exception("invalid plaintext length")
        val out = ByteArray(2 + calcPaddedLen(len))
        out[0] = (len ushr 8).toByte()
        out[1] = len.toByte()
        System.arraycopy(unpadded, 0, out, 2, len)
        return out
    }

    internal fun unpad(padded: ByteArray): ByteArray {
        if (padded.size < 2) throw Nip44Exception("invalid padding")
        val len = ((padded[0].toInt() and 0xff) shl 8) or (padded[1].toInt() and 0xff)
        if (len < MIN_PLAINTEXT_BYTES || 2 + len > padded.size || padded.size != 2 + calcPaddedLen(len)) {
            throw Nip44Exception("invalid padding")
        }
        return padded.copyOfRange(2, 2 + len)
    }

    fun randomNonce(): ByteArray = ByteArray(NONCE_BYTES).also { secureRandom.nextBytes(it) }

    fun encrypt(plaintext: String, conversationKey: ByteArray, nonce: ByteArray = randomNonce()): String {
        val keys = messageKeys(conversationKey, nonce)
        val unpadded = plaintext.toByteArray(Charsets.UTF_8)
        var padded: ByteArray? = null
        try {
            padded = pad(unpadded)
            val ciphertext = chacha20(keys, padded)
            val mac = hmacAad(keys.hmacKey, ciphertext, nonce)
            val out = ByteArray(1 + NONCE_BYTES + ciphertext.size + MAC_BYTES)
            out[0] = VERSION.toByte()
            System.arraycopy(nonce, 0, out, 1, NONCE_BYTES)
            System.arraycopy(ciphertext, 0, out, 1 + NONCE_BYTES, ciphertext.size)
            System.arraycopy(mac, 0, out, 1 + NONCE_BYTES + ciphertext.size, MAC_BYTES)
            return Base64.getEncoder().encodeToString(out)
        } finally {
            keys.wipe()
            unpadded.fill(0)
            padded?.fill(0)
        }
    }

    fun decrypt(payload: String, conversationKey: ByteArray): String {
        if (payload.isEmpty() || payload[0] == '#') throw Nip44Exception("unknown version")
        if (payload.length < MIN_PAYLOAD_CHARS || payload.length > MAX_PAYLOAD_CHARS) {
            throw Nip44Exception("invalid payload size")
        }
        val data = try {
            Base64.getDecoder().decode(payload)
        } catch (_: IllegalArgumentException) {
            throw Nip44Exception("invalid base64")
        }
        if (Base64.getEncoder().encodeToString(data) != payload) throw Nip44Exception("invalid base64")
        if (data.size < MIN_DECODED_BYTES || data.size > MAX_DECODED_BYTES) throw Nip44Exception("invalid data size")
        if (data[0].toInt() != VERSION) throw Nip44Exception("unknown version")
        val nonce = data.copyOfRange(1, 1 + NONCE_BYTES)
        val ciphertext = data.copyOfRange(1 + NONCE_BYTES, data.size - MAC_BYTES)
        val mac = data.copyOfRange(data.size - MAC_BYTES, data.size)
        val keys = messageKeys(conversationKey, nonce)
        var padded: ByteArray? = null
        var unpadded: ByteArray? = null
        try {
            val expected = hmacAad(keys.hmacKey, ciphertext, nonce)
            if (!org.bouncycastle.util.Arrays.constantTimeAreEqual(expected, mac)) throw Nip44Exception("invalid MAC")
            padded = chacha20(keys, ciphertext)
            unpadded = unpad(padded)
            return decodeUtf8Strict(unpadded)
        } finally {
            keys.wipe()
            padded?.fill(0)
            unpadded?.fill(0)
        }
    }

    private fun chacha20(keys: MessageKeys, input: ByteArray): ByteArray {
        val engine = ChaCha7539Engine()
        engine.init(true, ParametersWithIV(KeyParameter(keys.chachaKey), keys.chachaNonce))
        val out = ByteArray(input.size)
        engine.processBytes(input, 0, input.size, out, 0)
        return out
    }

    private fun hmacAad(hmacKey: ByteArray, message: ByteArray, aad: ByteArray): ByteArray {
        if (aad.size != NONCE_BYTES) throw Nip44Exception("invalid AAD length")
        val hmac = HMac(SHA256Digest())
        hmac.init(KeyParameter(hmacKey))
        hmac.update(aad, 0, aad.size)
        hmac.update(message, 0, message.size)
        val out = ByteArray(MAC_BYTES)
        hmac.doFinal(out, 0)
        return out
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        throw Nip44Exception("invalid UTF-8")
    }
}
