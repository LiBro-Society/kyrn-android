package com.bitchat.android.protocol

import java.io.ByteArrayOutputStream

/**
 * Binary TLV codecs for pull-sync extension packets `0xB0`–`0xB3` (`PULL_INVENTORY`, `PULL_WANT`,
 * `PULL_ENVELOPE`, `PULL_ACK`). Pure Kotlin, safe for both `:app` and `:wear`.
 */
object PullSyncPacket {
    const val ID_BYTES = 32
    const val MAX_IDS = 128
    const val MAX_ENVELOPE_BYTES = 20 * 1024

    private const val TAG_IDS = 0x01
    private const val TAG_ENVELOPE_ID = 0x01
    private const val TAG_ENVELOPE_BYTES = 0x02

    data class IdList(val ids: List<ByteArray>) {
        fun encode(allowEmpty: Boolean = true): ByteArray? {
            if (!allowEmpty && ids.isEmpty()) return null
            if (ids.size > MAX_IDS) return null
            val packed = ByteArrayOutputStream(ids.size * ID_BYTES)
            for (id in ids) {
                if (id.size != ID_BYTES) return null
                packed.write(id)
            }
            val bytes = packed.toByteArray()
            val out = ByteArrayOutputStream(3 + bytes.size)
            writeTlv(TAG_IDS, bytes, out)
            return out.toByteArray()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is IdList) return false
            if (ids.size != other.ids.size) return false
            return ids.indices.all { ids[it].contentEquals(other.ids[it]) }
        }

        override fun hashCode(): Int {
            var h = 1
            ids.forEach { h = 31 * h + it.contentHashCode() }
            return h
        }
    }

    data class EnvelopeTransfer(
        val id: ByteArray,
        val envelopeBytes: ByteArray
    ) {
        fun encode(): ByteArray? {
            if (id.size != ID_BYTES) return null
            if (envelopeBytes.isEmpty() || envelopeBytes.size > MAX_ENVELOPE_BYTES) return null
            val out = ByteArrayOutputStream(6 + id.size + envelopeBytes.size)
            writeTlv(TAG_ENVELOPE_ID, id, out)
            writeTlv(TAG_ENVELOPE_BYTES, envelopeBytes, out)
            return out.toByteArray()
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is EnvelopeTransfer) return false
            return id.contentEquals(other.id) && envelopeBytes.contentEquals(other.envelopeBytes)
        }

        override fun hashCode(): Int {
            var h = id.contentHashCode()
            h = 31 * h + envelopeBytes.contentHashCode()
            return h
        }
    }

    fun decodeIdList(data: ByteArray, allowEmpty: Boolean = true): IdList? {
        var offset = 0
        var ids: List<ByteArray>? = null
        while (offset < data.size) {
            if (offset + 3 > data.size) return null
            val type = data[offset].toInt() and 0xFF
            val len = ((data[offset + 1].toInt() and 0xFF) shl 8) or (data[offset + 2].toInt() and 0xFF)
            offset += 3
            if (offset + len > data.size) return null
            val value = data.copyOfRange(offset, offset + len)
            offset += len

            if (type == TAG_IDS) {
                if (value.size % ID_BYTES != 0) return null
                val count = value.size / ID_BYTES
                if (count > MAX_IDS || (!allowEmpty && count == 0)) return null
                val list = ArrayList<ByteArray>(count)
                var pos = 0
                repeat(count) {
                    list.add(value.copyOfRange(pos, pos + ID_BYTES))
                    pos += ID_BYTES
                }
                ids = list
            }
        }
        val parsed = ids ?: if (allowEmpty) emptyList() else return null
        if (!allowEmpty && parsed.isEmpty()) return null
        return IdList(parsed)
    }

    fun decodeEnvelopeTransfer(data: ByteArray): EnvelopeTransfer? {
        if (data.isEmpty()) return null
        var offset = 0
        var id: ByteArray? = null
        var envelopeBytes: ByteArray? = null

        while (offset < data.size) {
            if (offset + 3 > data.size) return null
            val type = data[offset].toInt() and 0xFF
            val len = ((data[offset + 1].toInt() and 0xFF) shl 8) or (data[offset + 2].toInt() and 0xFF)
            offset += 3
            if (offset + len > data.size) return null
            val value = data.copyOfRange(offset, offset + len)
            offset += len

            when (type) {
                TAG_ENVELOPE_ID -> {
                    if (value.size != ID_BYTES) return null
                    id = value
                }
                TAG_ENVELOPE_BYTES -> {
                    if (value.isEmpty() || value.size > MAX_ENVELOPE_BYTES) return null
                    envelopeBytes = value
                }
            }
        }
        return if (id != null && envelopeBytes != null) EnvelopeTransfer(id, envelopeBytes) else null
    }

    private fun writeTlv(tag: Int, value: ByteArray, out: ByteArrayOutputStream) {
        out.write(tag and 0xFF)
        out.write((value.size ushr 8) and 0xFF)
        out.write(value.size and 0xFF)
        out.write(value)
    }
}
