// Portions ported from bitchat (iOS), released under the Unlicense; distributed here under GPL-3.0.
package com.bitchat.android.protocol

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Sealed store-and-forward payload carried under [MessageType.COURIER_ENVELOPE] (`0x04`).
 * Wire encoding, expiry units (milliseconds), copy clamping, and daily recipient-tag HMAC derivation
 * match upstream bitchat byte-for-byte.
 */
class CourierEnvelope(
    val recipientTag: ByteArray,
    val expiry: ULong,
    val ciphertext: ByteArray,
    copies: Int = 1,
    val prekeyID: UInt? = null
) {
    /** Remaining spray-and-wait copy budget, clamped into `1..MAX_COPIES` on construct/decode. */
    val copies: Int = copies.coerceIn(1, MAX_COPIES)

    fun withCopies(newCopies: Int): CourierEnvelope =
        CourierEnvelope(
            recipientTag = recipientTag.copyOf(),
            expiry = expiry,
            ciphertext = ciphertext.copyOf(),
            copies = newCopies,
            prekeyID = prekeyID
        )

    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (nowMs < 0L) return false
        return expiry <= nowMs.toULong()
    }

    /** Encode to canonical TLV bytes (`0x01..0x05`), or null if fields violate wire limits. */
    fun encode(): ByteArray? {
        if (recipientTag.size != TAG_LENGTH) return null
        if (ciphertext.isEmpty() || ciphertext.size > MAX_CIPHERTEXT_BYTES) return null

        val out = ByteArrayOutputStream()
        writeTlv(TAG_RECIPIENT_TAG, recipientTag, out)

        val expiryBuf = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        expiryBuf.putLong(expiry.toLong())
        writeTlv(TAG_EXPIRY, expiryBuf.array(), out)

        writeTlv(TAG_CIPHERTEXT, ciphertext, out)

        if (copies > 1) {
            writeTlv(TAG_COPIES, byteArrayOf((copies and 0xFF).toByte()), out)
        }
        prekeyID?.let { id ->
            val prekeyBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
            prekeyBuf.putInt(id.toInt())
            writeTlv(TAG_PREKEY_ID, prekeyBuf.array(), out)
        }
        return out.toByteArray()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CourierEnvelope) return false
        return recipientTag.contentEquals(other.recipientTag) &&
            expiry == other.expiry &&
            ciphertext.contentEquals(other.ciphertext) &&
            copies == other.copies &&
            prekeyID == other.prekeyID
    }

    override fun hashCode(): Int {
        var result = recipientTag.contentHashCode()
        result = 31 * result + expiry.hashCode()
        result = 31 * result + ciphertext.contentHashCode()
        result = 31 * result + copies
        result = 31 * result + (prekeyID?.hashCode() ?: 0)
        return result
    }

    companion object {
        const val TAG_LENGTH = 16
        const val MAX_CIPHERTEXT_BYTES = 16 * 1024
        const val MAX_LIFETIME_MS = 24L * 3600L * 1000L
        const val MAX_COPIES = 8
        const val SECONDS_PER_DAY = 86_400L
        const val TAG_CONTEXT = "bitchat-courier-tag-v1"

        private const val TAG_RECIPIENT_TAG = 0x01
        private const val TAG_EXPIRY = 0x02
        private const val TAG_CIPHERTEXT = 0x03
        private const val TAG_COPIES = 0x04
        private const val TAG_PREKEY_ID = 0x05

        /** Decode TLV payload into a [CourierEnvelope], skipping unknown TLVs. */
        fun decode(data: ByteArray): CourierEnvelope? {
            if (data.isEmpty()) return null
            var offset = 0
            var recipientTag: ByteArray? = null
            var expiry: ULong? = null
            var ciphertext: ByteArray? = null
            var copies = 1
            var prekeyID: UInt? = null

            while (offset < data.size) {
                if (offset + 3 > data.size) return null
                val type = data[offset].toInt() and 0xFF
                val length = ((data[offset + 1].toInt() and 0xFF) shl 8) or
                    (data[offset + 2].toInt() and 0xFF)
                offset += 3
                if (offset + length > data.size) return null
                val value = data.copyOfRange(offset, offset + length)
                offset += length

                when (type) {
                    TAG_RECIPIENT_TAG -> {
                        if (value.size != TAG_LENGTH) return null
                        recipientTag = value
                    }
                    TAG_EXPIRY -> {
                        if (value.size != 8) return null
                        expiry = ByteBuffer.wrap(value)
                            .order(ByteOrder.BIG_ENDIAN)
                            .long
                            .toULong()
                    }
                    TAG_CIPHERTEXT -> {
                        if (value.isEmpty() || value.size > MAX_CIPHERTEXT_BYTES) return null
                        ciphertext = value
                    }
                    TAG_COPIES -> {
                        if (value.size != 1) return null
                        copies = (value[0].toInt() and 0xFF).coerceIn(1, MAX_COPIES)
                    }
                    TAG_PREKEY_ID -> {
                        if (value.size != 4) return null
                        prekeyID = ByteBuffer.wrap(value)
                            .order(ByteOrder.BIG_ENDIAN)
                            .int
                            .toUInt()
                    }
                    else -> {
                        // Skip unknown TLVs for forward compatibility.
                    }
                }
            }

            if (recipientTag == null || expiry == null || ciphertext == null) return null
            return CourierEnvelope(
                recipientTag = recipientTag,
                expiry = expiry,
                ciphertext = ciphertext,
                copies = copies,
                prekeyID = prekeyID
            )
        }

        /** Epoch day (`floor(unixSeconds / 86400)`) used to rotate daily courier tags. */
        fun epochDay(nowMs: Long = System.currentTimeMillis()): UInt {
            val seconds = Math.floorDiv(nowMs, 1000L)
            return Math.floorDiv(seconds, SECONDS_PER_DAY).coerceAtLeast(0L).toUInt()
        }

        /** `HMAC-SHA256(noiseStaticKey, "bitchat-courier-tag-v1" || BE32(epochDay))` truncated to 16 B. */
        fun recipientTag(noiseStaticKey: ByteArray, epochDay: UInt): ByteArray {
            val contextBytes = TAG_CONTEXT.toByteArray(Charsets.UTF_8)
            val msg = ByteBuffer.allocate(contextBytes.size + 4)
                .order(ByteOrder.BIG_ENDIAN)
                .put(contextBytes)
                .putInt(epochDay.toInt())
                .array()
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(noiseStaticKey, "HmacSHA256"))
            return mac.doFinal(msg).copyOf(TAG_LENGTH)
        }

        /** Candidate tags for `[day - 1 (when > 0), day, day + 1]` to handle midnight boundaries. */
        fun candidateTags(noiseStaticKey: ByteArray, nowMs: Long = System.currentTimeMillis()): List<ByteArray> {
            val day = epochDay(nowMs)
            val days = buildList {
                if (day > 0u) add(day - 1u)
                add(day)
                if (day < UInt.MAX_VALUE) add(day + 1u)
            }
            return days.map { recipientTag(noiseStaticKey, it) }
        }

        private fun writeTlv(tag: Int, value: ByteArray, out: ByteArrayOutputStream) {
            out.write(tag and 0xFF)
            out.write((value.size ushr 8) and 0xFF)
            out.write(value.size and 0xFF)
            out.write(value)
        }
    }
}
