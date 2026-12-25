package app.kyrn.base

object Eip55 {
    const val ADDRESS_BYTES: Int = 20
    const val ADDRESS_HEX_LENGTH: Int = 42
    private val HEX_LOWER = "0123456789abcdef".toCharArray()

    fun checksum(addr20: ByteArray): String {
        require(addr20.size == ADDRESS_BYTES) {
            "Expected $ADDRESS_BYTES-byte address, got ${addr20.size}"
        }
        val lower = CharArray(ADDRESS_BYTES * 2)
        val ascii = ByteArray(ADDRESS_BYTES * 2)
        for (i in 0 until ADDRESS_BYTES) {
            val v = addr20[i].toInt() and 0xff
            val hi = HEX_LOWER[v ushr 4]
            val lo = HEX_LOWER[v and 0x0f]
            lower[i * 2] = hi
            lower[i * 2 + 1] = lo
            ascii[i * 2] = hi.code.toByte()
            ascii[i * 2 + 1] = lo.code.toByte()
        }
        val hash = Keccak.keccak256(ascii)
        val out = CharArray(ADDRESS_HEX_LENGTH)
        out[0] = '0'
        out[1] = 'x'
        for (i in 0 until ADDRESS_BYTES * 2) {
            val c = lower[i]
            if (c in 'a'..'f') {
                val hashByte = hash[i ushr 1].toInt() and 0xff
                val nibble = if ((i and 1) == 0) (hashByte ushr 4) else (hashByte and 0x0f)
                out[i + 2] = if (nibble >= 8) (c.code - 32).toChar() else c
            } else {
                out[i + 2] = c
            }
        }
        return String(out)
    }

    fun parse(text: String): ByteArray? {
        if (text.length != ADDRESS_HEX_LENGTH || text[0] != '0' || text[1] != 'x') {
            return null
        }
        var hasLower = false
        var hasUpper = false
        val out = ByteArray(ADDRESS_BYTES)
        for (i in 0 until ADDRESS_BYTES) {
            val cHi = text[2 + i * 2]
            val cLo = text[2 + i * 2 + 1]
            val hi = hexNibble(cHi)
            val lo = hexNibble(cLo)
            if (hi < 0 || lo < 0) return null
            if (cHi in 'a'..'f' || cLo in 'a'..'f') hasLower = true
            if (cHi in 'A'..'F' || cLo in 'A'..'F') hasUpper = true
            out[i] = ((hi shl 4) or lo).toByte()
        }
        if (hasLower && hasUpper && checksum(out) != text) {
            return null
        }
        return out
    }

    fun normalize(text: String): String? = parse(text)?.let(::checksum)

    fun isZeroAddress(addr20: ByteArray): Boolean {
        require(addr20.size == ADDRESS_BYTES) {
            "Expected $ADDRESS_BYTES-byte address, got ${addr20.size}"
        }
        var acc = 0
        for (b in addr20) {
            acc = acc or (b.toInt() and 0xff)
        }
        return acc == 0
    }

    fun isZeroAddress(address: String): Boolean = parse(address)?.let(::isZeroAddress) == true

    private fun hexNibble(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
