package com.bitchat.android.protocol

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * Pure Kotlin wire codec for directed single-hop signed Kaspa transaction handoff packets:
 * - [MessageType.KASPA_PAYMENT_HANDOFF] (`0xB6`)
 * - [MessageType.KASPA_PAYMENT_RESULT] (`0xB7`)
 *
 * Kept free of Android/Gson/OkHttp dependencies so `:wear` compiles shared `protocol/` sources.
 * Every decode check fails closed and returns `null`.
 */
sealed class KaspaHandoffPacket {
    abstract val txId: String

    data class Handoff(
        override val txId: String,
        val rawTxJson: ByteArray,
        val version: UByte = VERSION
    ) : KaspaHandoffPacket() {
        val normTxId: String get() = txId.trim().lowercase()

        fun isValid(): Boolean =
            version == VERSION &&
                HEX64.matches(normTxId) &&
                rawTxJson.isNotEmpty() &&
                rawTxJson.size <= MAX_RAW_TX_BYTES &&
                decodeStrictUtf8(rawTxJson) != null

        fun encode(): ByteArray? {
            if (!isValid()) return null
            val out = ByteArray(1 + TX_ID_BYTES + 2 + rawTxJson.size)
            out[0] = version.toByte()
            hexToBytesInto(normTxId, out, 1)
            out[33] = ((rawTxJson.size ushr 8) and 0xFF).toByte()
            out[34] = (rawTxJson.size and 0xFF).toByte()
            System.arraycopy(rawTxJson, 0, out, 35, rawTxJson.size)
            return out
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Handoff) return false
            return version == other.version &&
                normTxId == other.normTxId &&
                rawTxJson.contentEquals(other.rawTxJson)
        }

        override fun hashCode(): Int {
            var result = version.hashCode()
            result = 31 * result + normTxId.hashCode()
            result = 31 * result + rawTxJson.contentHashCode()
            return result
        }
    }

    data class Result(
        override val txId: String,
        val accepted: Boolean,
        val detail: String? = null,
        val witnessReceiptsJson: String? = null,
        val version: UByte = if (witnessReceiptsJson.isNullOrEmpty()) VERSION else VERSION_V2
    ) : KaspaHandoffPacket() {
        val normTxId: String get() = txId.trim().lowercase()

        fun isValid(): Boolean {
            if (!HEX64.matches(normTxId)) return false
            val d = detail
            if (d != null && d.toByteArray(Charsets.UTF_8).size > MAX_DETAIL_BYTES) return false
            val receipts = witnessReceiptsJson
            return when (version) {
                VERSION -> receipts.isNullOrEmpty()
                VERSION_V2 -> {
                    if (!receipts.isNullOrEmpty()) {
                        if (!accepted) return false
                        if (receipts.isBlank()) return false
                        if (receipts.toByteArray(Charsets.UTF_8).size > MAX_WITNESS_RECEIPTS_BYTES) return false
                    }
                    true
                }
                else -> false
            }
        }

        fun encode(): ByteArray? {
            if (!isValid()) return null
            val cleanDetail = detail?.takeIf { it.isNotEmpty() }
            val detailBytes = cleanDetail?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
            if (detailBytes.size > MAX_DETAIL_BYTES) return null
            if (version == VERSION) {
                val out = ByteArray(1 + TX_ID_BYTES + 1 + 2 + detailBytes.size)
                out[0] = version.toByte()
                hexToBytesInto(normTxId, out, 1)
                out[33] = if (accepted) 1 else 0
                out[34] = ((detailBytes.size ushr 8) and 0xFF).toByte()
                out[35] = (detailBytes.size and 0xFF).toByte()
                if (detailBytes.isNotEmpty()) {
                    System.arraycopy(detailBytes, 0, out, 36, detailBytes.size)
                }
                return out
            }
            val cleanReceipts = witnessReceiptsJson?.takeIf { it.isNotEmpty() }
            val receiptsBytes = cleanReceipts?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
            if (receiptsBytes.size > MAX_WITNESS_RECEIPTS_BYTES) return null
            val out = ByteArray(1 + TX_ID_BYTES + 1 + 2 + detailBytes.size + 2 + receiptsBytes.size)
            out[0] = VERSION_V2.toByte()
            hexToBytesInto(normTxId, out, 1)
            out[33] = if (accepted) 1 else 0
            out[34] = ((detailBytes.size ushr 8) and 0xFF).toByte()
            out[35] = (detailBytes.size and 0xFF).toByte()
            if (detailBytes.isNotEmpty()) {
                System.arraycopy(detailBytes, 0, out, 36, detailBytes.size)
            }
            val receiptsLenOffset = 36 + detailBytes.size
            out[receiptsLenOffset] = ((receiptsBytes.size ushr 8) and 0xFF).toByte()
            out[receiptsLenOffset + 1] = (receiptsBytes.size and 0xFF).toByte()
            if (receiptsBytes.isNotEmpty()) {
                System.arraycopy(receiptsBytes, 0, out, receiptsLenOffset + 2, receiptsBytes.size)
            }
            return out
        }
    }

    companion object {
        const val VERSION: UByte = 1u
        const val VERSION_V2: UByte = 2u
        const val TX_ID_BYTES = 32
        const val MAX_RAW_TX_BYTES = 32 * 1024
        const val MAX_DETAIL_BYTES = 256
        const val MAX_WITNESS_RECEIPTS_BYTES = 4_096
        const val MIN_HANDOFF_BYTES = 1 + TX_ID_BYTES + 2 + 1
        const val MIN_RESULT_BYTES = 1 + TX_ID_BYTES + 1 + 2
        const val MIN_RESULT_V2_BYTES = MIN_RESULT_BYTES + 2

        private val HEX64 = Regex("^[0-9a-f]{64}$")

        fun decodeHandoff(data: ByteArray): Handoff? {
            if (data.size < MIN_HANDOFF_BYTES) return null
            val ver = data[0].toUByte()
            if (ver != VERSION) return null
            val txId = bytesToHex(data, 1, TX_ID_BYTES)
            val jsonLen = ((data[33].toInt() and 0xFF) shl 8) or (data[34].toInt() and 0xFF)
            if (jsonLen < 1 || jsonLen > MAX_RAW_TX_BYTES) return null
            if (data.size != 35 + jsonLen) return null
            val rawJson = data.copyOfRange(35, data.size)
            if (decodeStrictUtf8(rawJson) == null) return null
            return Handoff(txId = txId, rawTxJson = rawJson, version = ver)
        }

        fun decodeResult(data: ByteArray): Result? {
            if (data.size < MIN_RESULT_BYTES) return null
            val ver = data[0].toUByte()
            if (ver != VERSION && ver != VERSION_V2) return null
            val txId = bytesToHex(data, 1, TX_ID_BYTES)
            val accepted = when (data[33].toInt() and 0xFF) {
                0 -> false
                1 -> true
                else -> return null
            }
            val detailLen = ((data[34].toInt() and 0xFF) shl 8) or (data[35].toInt() and 0xFF)
            if (detailLen < 0 || detailLen > MAX_DETAIL_BYTES) return null
            if (ver == VERSION) {
                if (data.size != 36 + detailLen) return null
                val detail = if (detailLen == 0) {
                    null
                } else {
                    val decoded = decodeStrictUtf8(data.copyOfRange(36, data.size)) ?: return null
                    decoded.takeIf { it.isNotEmpty() }
                }
                return Result(
                    txId = txId,
                    accepted = accepted,
                    detail = detail,
                    witnessReceiptsJson = null,
                    version = ver
                )
            }
            val receiptsLenOffset = 36 + detailLen
            if (data.size < receiptsLenOffset + 2) return null
            val receiptsLen = ((data[receiptsLenOffset].toInt() and 0xFF) shl 8) or
                (data[receiptsLenOffset + 1].toInt() and 0xFF)
            if (receiptsLen < 0 || receiptsLen > MAX_WITNESS_RECEIPTS_BYTES) return null
            if (data.size != receiptsLenOffset + 2 + receiptsLen) return null
            val detail = if (detailLen == 0) {
                null
            } else {
                val decoded = decodeStrictUtf8(data.copyOfRange(36, receiptsLenOffset)) ?: return null
                decoded.takeIf { it.isNotEmpty() }
            }
            val witnessReceiptsJson = if (receiptsLen == 0) {
                null
            } else {
                if (!accepted) return null
                val decoded = decodeStrictUtf8(data.copyOfRange(receiptsLenOffset + 2, data.size)) ?: return null
                if (decoded.isBlank()) return null
                decoded
            }
            return Result(
                txId = txId,
                accepted = accepted,
                detail = detail,
                witnessReceiptsJson = witnessReceiptsJson,
                version = ver
            )
        }

        internal fun decodeStrictUtf8(bytes: ByteArray): String? = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Exception) {
            null
        }

        private fun hexToBytesInto(hex: String, dst: ByteArray, offset: Int) {
            for (i in 0 until TX_ID_BYTES) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                dst[offset + i] = ((hi shl 4) or lo).toByte()
            }
        }

        private fun bytesToHex(src: ByteArray, offset: Int, len: Int): String {
            val hex = "0123456789abcdef"
            val chars = CharArray(len * 2)
            for (i in 0 until len) {
                val b = src[offset + i].toInt() and 0xFF
                chars[i * 2] = hex[b ushr 4]
                chars[i * 2 + 1] = hex[b and 0x0F]
            }
            return String(chars)
        }
    }
}
