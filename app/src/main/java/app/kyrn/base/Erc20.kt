package app.kyrn.base

import java.math.BigInteger

object Erc20 {
    const val UINT256_BYTES: Int = 32
    const val TRANSFER_CALLDATA_BYTES: Int = 4 + 32 + 32
    const val BALANCE_OF_CALLDATA_BYTES: Int = 4 + 32
    private const val UINT256_HEX_LENGTH: Int = 2 + UINT256_BYTES * 2

    fun transferCalldata(to20: ByteArray, amount: BigInteger): ByteArray {
        require(to20.size == Eip55.ADDRESS_BYTES) {
            "Recipient address must be ${Eip55.ADDRESS_BYTES} bytes, got ${to20.size}"
        }
        require(amount > BigInteger.ZERO && amount <= BaseConstants.MAX_UINT256) {
            "ERC-20 transfer amount must be strictly positive and fit in uint256"
        }
        val out = ByteArray(TRANSFER_CALLDATA_BYTES)
        BaseConstants.transferSelectorBytes().copyInto(out, 0)
        to20.copyInto(out, 4 + 12)
        encodeUint256(amount).copyInto(out, 4 + 32)
        return out
    }

    fun balanceOfCalldata(owner20: ByteArray): ByteArray {
        require(owner20.size == Eip55.ADDRESS_BYTES) {
            "Owner address must be ${Eip55.ADDRESS_BYTES} bytes, got ${owner20.size}"
        }
        val out = ByteArray(BALANCE_OF_CALLDATA_BYTES)
        BaseConstants.balanceOfSelectorBytes().copyInto(out, 0)
        owner20.copyInto(out, 4 + 12)
        return out
    }

    fun encodeUint256(value: BigInteger): ByteArray {
        require(value >= BigInteger.ZERO && value <= BaseConstants.MAX_UINT256) {
            "uint256 value out of range"
        }
        val out = ByteArray(UINT256_BYTES)
        if (value == BigInteger.ZERO) return out
        val raw = value.toByteArray()
        val srcOffset = if (raw.size > 1 && raw[0] == 0.toByte()) 1 else 0
        val len = raw.size - srcOffset
        check(len in 1..UINT256_BYTES) { "Unexpected uint256 byte length: $len" }
        System.arraycopy(raw, srcOffset, out, UINT256_BYTES - len, len)
        return out
    }

    fun decodeUint256(bytes: ByteArray): BigInteger? {
        if (bytes.size != UINT256_BYTES) return null
        return BigInteger(1, bytes)
    }

    fun decodeUint256Hex(hex: String): BigInteger? {
        if (hex.length != UINT256_HEX_LENGTH || hex[0] != '0' || hex[1] != 'x') return null
        val bytes = ByteArray(UINT256_BYTES)
        for (i in 0 until UINT256_BYTES) {
            val hi = hexNibble(hex[2 + i * 2])
            val lo = hexNibble(hex[2 + i * 2 + 1])
            if (hi < 0 || lo < 0) return null
            bytes[i] = ((hi shl 4) or lo).toByte()
        }
        return BigInteger(1, bytes)
    }

    private fun hexNibble(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
