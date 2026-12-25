package app.kyrn.nostr

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

object PqWrap {
    const val PREFIX = Nip17Cipher.PQ1_PREFIX
    const val KEM_CT_BYTES = 1088
    const val MIN_DECODED_BYTES = KEM_CT_BYTES + Nip44V2.MIN_DECODED_BYTES
    const val MAX_DECODED_BYTES = KEM_CT_BYTES + Nip44V2.MAX_DECODED_BYTES

    const val MAX_CONTENT_CHARS = PREFIX.length + 4 * ((MAX_DECODED_BYTES + 2) / 3)
    private const val MIN_CONTENT_CHARS = PREFIX.length + 4 * ((MIN_DECODED_BYTES + 2) / 3)

    private const val KEY_BYTES = 32
    private const val XONLY_BYTES = 32
    private val SALT = "pqdm-v1".toByteArray(Charsets.UTF_8)
    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val secureRandom = SecureRandom()

    class PqWrapException(message: String) : Exception(message)

    class Parsed internal constructor(val kemCt: ByteArray, val inner: ByteArray)

    fun parse(content: String?): Parsed? {
        if (content == null) return null
        if (content.length < MIN_CONTENT_CHARS || content.length > MAX_CONTENT_CHARS) return null
        if (!content.startsWith(PREFIX)) return null
        val body = content.substring(PREFIX.length)
        if (body.length % 4 != 0) return null
        val data = try {
            Base64.getDecoder().decode(body)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (Base64.getEncoder().encodeToString(data) != body) return null
        if (data.size < MIN_DECODED_BYTES || data.size > MAX_DECODED_BYTES) return null
        if (data[KEM_CT_BYTES].toInt() != Nip44V2.VERSION) return null
        return Parsed(data.copyOfRange(0, KEM_CT_BYTES), data.copyOfRange(KEM_CT_BYTES, data.size))
    }

    fun encrypt(
        plaintext: String,
        wrapSigner: NostrEventSigner,
        recipientHex: String,
        ek: MLKEMPublicKeyParameters
    ): String {
        val m = ByteArray(KEY_BYTES).also { secureRandom.nextBytes(it) }
        try {
            return encryptWith(plaintext, wrapSigner, recipientHex, ek, m, Nip44V2.randomNonce())
        } finally {
            m.fill(0)
        }
    }

    internal fun encryptWith(
        plaintext: String,
        wrapSigner: NostrEventSigner,
        recipientHex: String,
        ek: MLKEMPublicKeyParameters,
        m: ByteArray,
        nonce: ByteArray
    ): String {
        val recipient = xOnly(recipientHex) ?: throw PqWrapException("invalid recipient")
        val ePub = xOnly(wrapSigner.pubkeyHex) ?: throw PqWrapException("invalid wrap key")
        require(m.size == KEY_BYTES) { "encapsulation randomness must be 32 bytes" }
        val encapsulated = MLKEMGenerator.internalGenerateEncapsulated(ek, m)
        val kemCt = encapsulated.encapsulation
        val ssPq = encapsulated.secret
        var ckClassic: ByteArray? = null
        var ck: ByteArray? = null
        try {
            if (kemCt.size != KEM_CT_BYTES || ssPq.size != KEY_BYTES) throw PqWrapException("unexpected KEM sizes")
            ckClassic = wrapSigner.nip44ConversationKey(recipientHex)
            ck = deriveKey(ssPq, ckClassic, kemCt, ePub, recipient)
            val inner = Base64.getDecoder().decode(Nip44V2.encrypt(plaintext, ck, nonce))
            val out = ByteArray(kemCt.size + inner.size)
            System.arraycopy(kemCt, 0, out, 0, kemCt.size)
            System.arraycopy(inner, 0, out, kemCt.size, inner.size)
            return PREFIX + Base64.getEncoder().encodeToString(out)
        } finally {
            ssPq.fill(0)
            ckClassic?.fill(0)
            ck?.fill(0)
            try { encapsulated.destroy() } catch (_: Exception) { }
        }
    }

    fun decrypt(
        content: String?,
        wrapPubkeyHex: String?,
        recipientSigner: NostrEventSigner,
        sk: MLKEMPrivateKeyParameters
    ): String? {
        val parsed = parse(content) ?: return null
        val ePub = wrapPubkeyHex?.let(::xOnly) ?: return null
        val recipient = xOnly(recipientSigner.pubkeyHex) ?: return null
        var ssPq: ByteArray? = null
        var ckClassic: ByteArray? = null
        var ck: ByteArray? = null
        return try {
            ssPq = MLKEMExtractor(sk).extractSecret(parsed.kemCt)
            if (ssPq.size != KEY_BYTES) return null
            ckClassic = recipientSigner.nip44ConversationKey(wrapPubkeyHex)
            ck = deriveKey(ssPq, ckClassic, parsed.kemCt, ePub, recipient)
            Nip44V2.decrypt(Base64.getEncoder().encodeToString(parsed.inner), ck)
        } catch (_: Exception) {
            null
        } finally {
            ssPq?.fill(0)
            ckClassic?.fill(0)
            ck?.fill(0)
        }
    }

    internal fun deriveKey(
        ssPq: ByteArray,
        ckClassic: ByteArray,
        kemCt: ByteArray,
        ePub: ByteArray,
        recipient: ByteArray
    ): ByteArray {
        require(ssPq.size == KEY_BYTES && ckClassic.size == KEY_BYTES) { "secrets must be 32 bytes" }
        require(kemCt.size == KEM_CT_BYTES) { "KEM ciphertext must be 1,088 bytes" }
        require(ePub.size == XONLY_BYTES && recipient.size == XONLY_BYTES) { "keys must be 32 bytes" }
        val ikm = ByteArray(KEY_BYTES * 2)
        try {
            System.arraycopy(ssPq, 0, ikm, 0, KEY_BYTES)
            System.arraycopy(ckClassic, 0, ikm, KEY_BYTES, KEY_BYTES)
            val info = MessageDigest.getInstance("SHA-256").digest(kemCt) + ePub + recipient
            val out = ByteArray(KEY_BYTES)
            val hkdf = HKDFBytesGenerator(SHA256Digest())
            hkdf.init(HKDFParameters(ikm, SALT, info))
            hkdf.generateBytes(out, 0, out.size)
            return out
        } finally {
            ikm.fill(0)
        }
    }

    private fun xOnly(hex: String): ByteArray? = if (HEX64.matches(hex)) hex.hexToByteArray() else null
}
