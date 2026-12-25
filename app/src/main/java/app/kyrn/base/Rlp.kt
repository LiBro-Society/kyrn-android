package app.kyrn.base

import java.math.BigInteger

object Rlp {
    private const val SHORT_MAX_LEN = 55
    private const val SHORT_STRING_OFFSET = 0x80
    private const val LONG_STRING_OFFSET = 0xb7
    private const val SHORT_LIST_OFFSET = 0xc0
    private const val LONG_LIST_OFFSET = 0xf7

    fun encodeBytes(bytes: ByteArray): ByteArray {
        if (bytes.size == 1 && (bytes[0].toInt() and 0xff) < SHORT_STRING_OFFSET) {
            return byteArrayOf(bytes[0])
        }
        if (bytes.size <= SHORT_MAX_LEN) {
            val out = ByteArray(1 + bytes.size)
            out[0] = (SHORT_STRING_OFFSET + bytes.size).toByte()
            bytes.copyInto(out, 1)
            return out
        }
        val lenBytes = minimalPositiveIntBytes(bytes.size)
        val out = ByteArray(1 + lenBytes.size + bytes.size)
        out[0] = (LONG_STRING_OFFSET + lenBytes.size).toByte()
        lenBytes.copyInto(out, 1)
        bytes.copyInto(out, 1 + lenBytes.size)
        return out
    }

    fun encodeBigInteger(value: BigInteger): ByteArray {
        require(value >= BigInteger.ZERO) { "RLP unsigned integer cannot be negative" }
        if (value == BigInteger.ZERO) {
            return byteArrayOf(SHORT_STRING_OFFSET.toByte())
        }
        val raw = value.toByteArray()
        var start = 0
        while (start < raw.size && raw[start] == 0.toByte()) {
            start++
        }
        val minimal = if (start == 0) raw else raw.copyOfRange(start, raw.size)
        return encodeBytes(minimal)
    }

    fun encodeLong(value: Long): ByteArray {
        require(value >= 0L) { "RLP unsigned integer cannot be negative" }
        return encodeBigInteger(BigInteger.valueOf(value))
    }

    fun encodeInt(value: Int): ByteArray {
        require(value >= 0) { "RLP unsigned integer cannot be negative" }
        return encodeBigInteger(BigInteger.valueOf(value.toLong()))
    }

    fun encodeList(encodedItems: List<ByteArray>): ByteArray {
        var totalLen = 0
        for (item in encodedItems) {
            require(item.size <= Int.MAX_VALUE - totalLen) { "RLP list payload too large" }
            totalLen += item.size
        }
        val out: ByteArray
        var pos: Int
        if (totalLen <= SHORT_MAX_LEN) {
            out = ByteArray(1 + totalLen)
            out[0] = (SHORT_LIST_OFFSET + totalLen).toByte()
            pos = 1
        } else {
            val lenBytes = minimalPositiveIntBytes(totalLen)
            out = ByteArray(1 + lenBytes.size + totalLen)
            out[0] = (LONG_LIST_OFFSET + lenBytes.size).toByte()
            lenBytes.copyInto(out, 1)
            pos = 1 + lenBytes.size
        }
        for (item in encodedItems) {
            item.copyInto(out, pos)
            pos += item.size
        }
        return out
    }

    fun encodeList(vararg encodedItems: ByteArray): ByteArray =
        encodeList(encodedItems.asList())

    private fun minimalPositiveIntBytes(value: Int): ByteArray {
        require(value > 0) { "Length must be positive" }
        return when {
            value <= 0xff -> byteArrayOf(value.toByte())
            value <= 0xffff -> byteArrayOf((value ushr 8).toByte(), value.toByte())
            value <= 0xffffff -> byteArrayOf(
                (value ushr 16).toByte(),
                (value ushr 8).toByte(),
                value.toByte()
            )
            else -> byteArrayOf(
                (value ushr 24).toByte(),
                (value ushr 16).toByte(),
                (value ushr 8).toByte(),
                value.toByte()
            )
        }
    }
}
