package app.kyrn.nostr

import fr.acinq.secp256k1.Secp256k1
import java.security.MessageDigest
import java.security.SecureRandom

object NostrKeyCrypto {
    const val NIP17_DEFAULT_MAX_PAST_SECONDS = 79_200

    private const val SCALAR_BYTES = 32
    private const val XONLY_PUBKEY_BYTES = 32
    private const val SCHNORR_SIG_BYTES = 64
    private const val COMPRESSED_PUBKEY_BYTES = 33
    private const val UNCOMPRESSED_PUBKEY_BYTES = 65
    private val HEX_DIGITS = "0123456789abcdef".toCharArray()

    private val secureRandom = SecureRandom()

    fun generateKeyPair(): Pair<String, String> {
        val priv = generatePrivateKeyBytes()
        var pub: ByteArray? = null
        try {
            pub = derivePublicKeyBytes(priv)
            return priv.toHexString() to pub.toHexString()
        } finally {
            priv.fill(0)
            pub?.fill(0)
        }
    }

    fun generatePrivateKeyBytes(): ByteArray {
        val candidate = ByteArray(SCALAR_BYTES)
        while (true) {
            secureRandom.nextBytes(candidate)
            if (isValidPrivateKeyBytes(candidate)) {
                return candidate
            }
            candidate.fill(0)
        }
    }

    fun derivePublicKeyBytes(privateKeyBytes: ByteArray): ByteArray {
        require(isValidPrivateKeyBytes(privateKeyBytes)) { "Invalid secp256k1 private key" }
        val point = try {
            Secp256k1.pubkeyCreate(privateKeyBytes)
        } catch (e: Exception) {
            throw IllegalArgumentException("Failed to derive secp256k1 public key", e)
        }
        return try {
            extractXCoordinate(point)
        } finally {
            point.fill(0)
        }
    }

    fun derivePublicKey(privateKeyHex: String): String {
        val priv = decodeHexFixed(privateKeyHex, SCALAR_BYTES)
            ?: throw IllegalArgumentException("Invalid private key hex")
        var pub: ByteArray? = null
        return try {
            pub = derivePublicKeyBytes(priv)
            pub.toHexString()
        } finally {
            priv.fill(0)
            pub?.fill(0)
        }
    }

    fun nip44SharedX(privateKeyBytes: ByteArray, peerXOnly: ByteArray): ByteArray {
        require(isValidPrivateKeyBytes(privateKeyBytes)) { "Invalid secp256k1 private key" }
        require(peerXOnly.size == XONLY_PUBKEY_BYTES) { "Peer x-only public key must be 32 bytes" }

        val compressed = ByteArray(COMPRESSED_PUBKEY_BYTES)
        compressed[0] = 0x02
        System.arraycopy(peerXOnly, 0, compressed, 1, XONLY_PUBKEY_BYTES)

        var parsedPeer: ByteArray? = null
        var sharedPoint: ByteArray? = null
        return try {
            parsedPeer = try {
                Secp256k1.pubkeyParse(compressed)
            } catch (e: Exception) {
                throw IllegalArgumentException("Invalid secp256k1 peer public key", e)
            }
            sharedPoint = try {
                Secp256k1.pubKeyTweakMul(parsedPeer, privateKeyBytes)
            } catch (e: Exception) {
                throw IllegalArgumentException("Invalid secp256k1 ECDH multiplication", e)
            }
            extractXCoordinate(sharedPoint)
        } finally {
            compressed.fill(0)
            parsedPeer?.fill(0)
            sharedPoint?.fill(0)
        }
    }

    fun isValidPrivateKeyBytes(privateKeyBytes: ByteArray): Boolean {
        if (privateKeyBytes.size != SCALAR_BYTES) return false
        return try {
            Secp256k1.secKeyVerify(privateKeyBytes)
        } catch (_: Exception) {
            false
        }
    }

    fun isValidPrivateKey(privateKeyHex: String): Boolean {
        val bytes = decodeHexFixed(privateKeyHex, SCALAR_BYTES) ?: return false
        return try {
            isValidPrivateKeyBytes(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    fun isValidPublicKey(publicKeyHex: String): Boolean {
        val xOnly = decodeHexFixed(publicKeyHex, XONLY_PUBKEY_BYTES) ?: return false
        val compressed = ByteArray(COMPRESSED_PUBKEY_BYTES)
        compressed[0] = 0x02
        System.arraycopy(xOnly, 0, compressed, 1, XONLY_PUBKEY_BYTES)
        var parsed: ByteArray? = null
        return try {
            parsed = Secp256k1.pubkeyParse(compressed)
            true
        } catch (_: Exception) {
            false
        } finally {
            xOnly.fill(0)
            compressed.fill(0)
            parsed?.fill(0)
        }
    }

    fun schnorrSignBytes(messageHash: ByteArray, privateKeyBytes: ByteArray): ByteArray {
        require(messageHash.size == SCALAR_BYTES) { "Message hash must be 32 bytes" }
        require(isValidPrivateKeyBytes(privateKeyBytes)) { "Invalid secp256k1 private key" }
        val auxRand = ByteArray(SCALAR_BYTES)
        return try {
            secureRandom.nextBytes(auxRand)
            Secp256k1.signSchnorr(messageHash, privateKeyBytes, auxRand)
        } finally {
            auxRand.fill(0)
        }
    }

    fun schnorrSign(messageHash: ByteArray, privateKeyHex: String): String {
        val priv = decodeHexFixed(privateKeyHex, SCALAR_BYTES)
            ?: throw IllegalArgumentException("Invalid private key hex")
        return try {
            schnorrSignBytes(messageHash, priv).toHexString()
        } finally {
            priv.fill(0)
        }
    }

    fun schnorrVerifyBytes(
        messageHash: ByteArray,
        signatureBytes: ByteArray,
        publicKeyBytes: ByteArray
    ): Boolean {
        if (messageHash.size != SCALAR_BYTES) return false
        if (signatureBytes.size != SCHNORR_SIG_BYTES) return false
        if (publicKeyBytes.size != XONLY_PUBKEY_BYTES) return false
        return try {
            Secp256k1.verifySchnorr(signatureBytes, messageHash, publicKeyBytes)
        } catch (_: Exception) {
            false
        }
    }

    fun schnorrVerify(messageHash: ByteArray, signatureHex: String, publicKeyHex: String): Boolean {
        if (messageHash.size != SCALAR_BYTES) return false
        val sig = decodeHexFixed(signatureHex, SCHNORR_SIG_BYTES) ?: return false
        val pub = decodeHexFixed(publicKeyHex, XONLY_PUBKEY_BYTES) ?: return false
        return schnorrVerifyBytes(messageHash, sig, pub)
    }

    fun randomizeTimestampUpToPast(maxPastSeconds: Int = NIP17_DEFAULT_MAX_PAST_SECONDS): Int {
        require(maxPastSeconds >= 0) { "maxPastSeconds must be non-negative" }
        val nowSec = (System.currentTimeMillis() / 1000L).toInt()
        val offset = when (maxPastSeconds) {
            0 -> 0
            Int.MAX_VALUE -> secureRandom.nextInt(Int.MAX_VALUE)
            else -> secureRandom.nextInt(maxPastSeconds + 1)
        }
        return (nowSec - offset).coerceAtLeast(0)
    }

    fun computeEventIdHash(
        pubkey: String,
        createdAt: Int,
        kind: Int,
        tags: List<List<String>>,
        content: String
    ): ByteArray = MessageDigest.getInstance("SHA-256")
        .digest(serializeEventForId(pubkey, createdAt, kind, tags, content).toByteArray(Charsets.UTF_8))

    internal fun serializeEventForId(
        pubkey: String,
        createdAt: Int,
        kind: Int,
        tags: List<List<String>>,
        content: String
    ): String {
        val sb = StringBuilder(128 + content.length)
        sb.append("[0,")
        appendNip01JsonString(sb, pubkey)
        sb.append(',').append(createdAt).append(',').append(kind).append(",[")
        for (i in tags.indices) {
            if (i > 0) sb.append(',')
            val tag = tags[i]
            sb.append('[')
            for (j in tag.indices) {
                if (j > 0) sb.append(',')
                appendNip01JsonString(sb, tag[j])
            }
            sb.append(']')
        }
        sb.append("],")
        appendNip01JsonString(sb, content)
        sb.append(']')
        return sb.toString()
    }

    private fun appendNip01JsonString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (i in 0 until value.length) {
            when (val ch = value[i]) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    val code = ch.code
                    if (code < 0x20) {
                        sb.append("\\u00")
                        sb.append(HEX_DIGITS[code ushr 4])
                        sb.append(HEX_DIGITS[code and 0x0F])
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    private fun extractXCoordinate(encodedPoint: ByteArray): ByteArray {
        val validUncompressed = encodedPoint.size == UNCOMPRESSED_PUBKEY_BYTES && encodedPoint[0] == 0x04.toByte()
        val validCompressed = encodedPoint.size == COMPRESSED_PUBKEY_BYTES &&
            (encodedPoint[0] == 0x02.toByte() || encodedPoint[0] == 0x03.toByte())
        require(validUncompressed || validCompressed) { "Unexpected secp256k1 point encoding" }
        return encodedPoint.copyOfRange(1, 1 + XONLY_PUBKEY_BYTES)
    }

    private fun decodeHexFixed(hex: String, expectedBytes: Int): ByteArray? {
        if (hex.length != expectedBytes * 2) return null
        val out = ByteArray(expectedBytes)
        for (i in 0 until expectedBytes) {
            val hi = hexDigit(hex[i * 2])
            val lo = hexDigit(hex[i * 2 + 1])
            if (hi < 0 || lo < 0) {
                out.fill(0)
                return null
            }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
