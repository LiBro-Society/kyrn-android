package app.kyrn.link.crypto

object LinkCryptoConstants {
    val MAGIC: ByteArray
        get() = byteArrayOf(0x4B, 0x59, 0x52, 0x4E)

    const val MAGIC_BYTES = 4
    const val HANDSHAKE_HEADER_BYTES = 6

    const val PROTO_VERSION: UByte = 0x01u
    const val SUITE_ID: UByte = 0x01u

    const val ROLE_INITIATOR: UByte = 0x01u
    const val ROLE_RESPONDER: UByte = 0x02u

    const val DIRECTION_I2R: UByte = 0x01u
    const val DIRECTION_R2I: UByte = 0x02u

    const val HANDSHAKE_NONCE_BYTES = 32
    const val X25519_KEY_BYTES = 32
    const val MLKEM768_EK_BYTES = 1_184
    const val MLKEM768_CT_BYTES = 1_088
    const val SHARED_SECRET_BYTES = 32
    const val SESSION_KEY_BYTES = 32
    const val TRANSCRIPT_HASH_BYTES = 32

    const val CLIENT_INIT_BYTES = 1_254

    const val SERVER_RESP_BYTES = 1_158

    const val RECORD_LENGTH_PREFIX_BYTES = 4
    const val AEAD_NONCE_BYTES = 12
    const val AEAD_TAG_BYTES = 16
    const val RECORD_AAD_BYTES = 15

    const val MIN_RECORD_PLAINTEXT_BYTES = 1
    const val MAX_RECORD_CIPHERTEXT_BYTES = 36_864
    const val MIN_RECORD_CIPHERTEXT_BYTES = MIN_RECORD_PLAINTEXT_BYTES + AEAD_TAG_BYTES
    const val MAX_RECORD_PLAINTEXT_BYTES = MAX_RECORD_CIPHERTEXT_BYTES - AEAD_TAG_BYTES
    const val MAX_RECORDS_PER_LINK = 16_384L

    const val OUTBOUND_CONNECT_TIMEOUT_MS = 5_000L
    const val HANDSHAKE_TIMEOUT_MS = 3_000L
    const val BURST_TIMEOUT_MS = 10_000L

    const val FRAME_HEADER_BYTES = 6
    const val FRAME_VERSION: UByte = 0x01u
    const val FRAME_TYPE_HELLO: UByte = 0x01u
    const val MAX_FRAME_PAYLOAD_BYTES = 36_000

    const val HELLO_VERSION: UByte = 0x01u
    const val HELLO_SUITE_BIP340: UByte = 0x01u
    const val HELLO_PUBKEY_BYTES = 32
    const val HELLO_SIG_BYTES = 64
    const val HELLO_MIN_BYTES = 110
    const val HELLO_MAX_NICKNAME_BYTES = 48
    const val HELLO_MAX_BYTES = HELLO_MIN_BYTES + HELLO_MAX_NICKNAME_BYTES

    const val CAP_GATEWAY_ONLINE: UByte = 0x01u
    const val CAP_GATEWAY_KASPA: UByte = 0x02u
    const val CAP_KNOWN_MASK: UByte = 0x03u

    const val LABEL_HANDSHAKE = "kyrn-link-hs-v1"
    const val LABEL_KEY_I2R = "kyrn-link-key-i2r-v1"
    const val LABEL_KEY_R2I = "kyrn-link-key-r2i-v1"
    const val LABEL_HELLO = "kyrn-ble-hello-v1"

    internal fun putIntBE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value ushr 24).toByte()
        dst[offset + 1] = (value ushr 16).toByte()
        dst[offset + 2] = (value ushr 8).toByte()
        dst[offset + 3] = value.toByte()
    }

    internal fun getIntBE(src: ByteArray, offset: Int): Int =
        ((src[offset].toInt() and 0xFF) shl 24) or
            ((src[offset + 1].toInt() and 0xFF) shl 16) or
            ((src[offset + 2].toInt() and 0xFF) shl 8) or
            (src[offset + 3].toInt() and 0xFF)

    internal fun putLongBE(dst: ByteArray, offset: Int, value: Long) {
        dst[offset] = (value ushr 56).toByte()
        dst[offset + 1] = (value ushr 48).toByte()
        dst[offset + 2] = (value ushr 40).toByte()
        dst[offset + 3] = (value ushr 32).toByte()
        dst[offset + 4] = (value ushr 24).toByte()
        dst[offset + 5] = (value ushr 16).toByte()
        dst[offset + 6] = (value ushr 8).toByte()
        dst[offset + 7] = value.toByte()
    }

    internal fun getLongBE(src: ByteArray, offset: Int): Long =
        ((src[offset].toLong() and 0xFFL) shl 56) or
            ((src[offset + 1].toLong() and 0xFFL) shl 48) or
            ((src[offset + 2].toLong() and 0xFFL) shl 40) or
            ((src[offset + 3].toLong() and 0xFFL) shl 32) or
            ((src[offset + 4].toLong() and 0xFFL) shl 24) or
            ((src[offset + 5].toLong() and 0xFFL) shl 16) or
            ((src[offset + 6].toLong() and 0xFFL) shl 8) or
            (src[offset + 7].toLong() and 0xFFL)

    internal fun putUShortBE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value ushr 8).toByte()
        dst[offset + 1] = value.toByte()
    }

    internal fun getUShortBE(src: ByteArray, offset: Int): Int =
        ((src[offset].toInt() and 0xFF) shl 8) or (src[offset + 1].toInt() and 0xFF)
}

open class LinkCryptoException(message: String, cause: Throwable? = null) : Exception(message, cause)

open class LinkHandshakeException(message: String, cause: Throwable? = null) : LinkCryptoException(message, cause)

class LinkThrottleRejectedException(message: String) : LinkHandshakeException(message)

class LinkChannelException(message: String, cause: Throwable? = null) : LinkCryptoException(message, cause)

class LinkHelloException(message: String, cause: Throwable? = null) : LinkCryptoException(message, cause)

enum class LinkRole(
    val wireByte: UByte,
    val sendDirection: UByte,
    val recvDirection: UByte
) {
    INITIATOR(
        wireByte = LinkCryptoConstants.ROLE_INITIATOR,
        sendDirection = LinkCryptoConstants.DIRECTION_I2R,
        recvDirection = LinkCryptoConstants.DIRECTION_R2I
    ),
    RESPONDER(
        wireByte = LinkCryptoConstants.ROLE_RESPONDER,
        sendDirection = LinkCryptoConstants.DIRECTION_R2I,
        recvDirection = LinkCryptoConstants.DIRECTION_I2R
    );

    val expectedRemoteRole: LinkRole
        get() = when (this) {
            INITIATOR -> RESPONDER
            RESPONDER -> INITIATOR
        }
}
