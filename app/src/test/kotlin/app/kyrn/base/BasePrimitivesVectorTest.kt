package app.kyrn.base

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.util.Locale

class BasePrimitivesVectorTest {
    private fun String.hexToBytes(): ByteArray {
        val clean = removePrefix("0x")
        if (clean.isEmpty()) return ByteArray(0)
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun ByteArray.toHex0x(): String =
        "0x" + joinToString("") { "%02x".format(Locale.ROOT, it) }

    @Test
    fun keccak256MatchesEthersVectorsAndBaseSelectors() {
        val vectors = listOf(
            "" to "0xc5d2460186f7233c927e7db2dcc703c0e500b653ca82273b7bfad8045d85a470",
            "abc" to "0x4e03657aea45a94fc7d47ba826c8d667c0d1e6e33a64a036ec44f58fa12d6c45",
            "transfer(address,uint256)" to
                "0xa9059cbb2ab09eb219583f4a59a5d0623ade346d962bcd4e46b11da047c9049b",
            "Transfer(address,address,uint256)" to
                "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"
        )
        for ((utf8, expected) in vectors) {
            val actual = Keccak.keccak256(utf8.toByteArray(Charsets.UTF_8)).toHex0x()
            assertEquals("Keccak mismatch for '$utf8'", expected, actual)
        }

        assertNotEquals(
            "0xa7ffc6f8bf1ed76651c14756a061d662f580ff4de43b49fa82d80a4b80f8434a",
            Keccak.keccak256(ByteArray(0)).toHex0x()
        )

        assertEquals(
            BaseConstants.SELECTOR_TRANSFER,
            Keccak.keccak256("transfer(address,uint256)".toByteArray(Charsets.UTF_8))
                .copyOfRange(0, 4).toHex0x()
        )
        assertArrayEquals(
            BaseConstants.SELECTOR_TRANSFER.hexToBytes(),
            BaseConstants.transferSelectorBytes()
        )

        assertEquals(
            BaseConstants.SELECTOR_BALANCE_OF,
            Keccak.keccak256("balanceOf(address)".toByteArray(Charsets.UTF_8))
                .copyOfRange(0, 4).toHex0x()
        )
        assertArrayEquals(
            BaseConstants.SELECTOR_BALANCE_OF.hexToBytes(),
            BaseConstants.balanceOfSelectorBytes()
        )

        assertEquals(
            BaseConstants.SELECTOR_GET_L1_FEE,
            Keccak.keccak256("getL1Fee(bytes)".toByteArray(Charsets.UTF_8))
                .copyOfRange(0, 4).toHex0x()
        )
        assertArrayEquals(
            BaseConstants.SELECTOR_GET_L1_FEE.hexToBytes(),
            BaseConstants.getL1FeeSelectorBytes()
        )

        assertEquals(
            BaseConstants.SELECTOR_GET_L1_FEE_UPPER_BOUND,
            Keccak.keccak256("getL1FeeUpperBound(uint256)".toByteArray(Charsets.UTF_8))
                .copyOfRange(0, 4).toHex0x()
        )
        assertArrayEquals(
            BaseConstants.SELECTOR_GET_L1_FEE_UPPER_BOUND.hexToBytes(),
            BaseConstants.getL1FeeUpperBoundSelectorBytes()
        )

        assertEquals(
            BaseConstants.ERC20_TRANSFER_TOPIC,
            Keccak.keccak256("Transfer(address,address,uint256)".toByteArray(Charsets.UTF_8))
                .toHex0x()
        )

        val padded = byteArrayOf(0x01, 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte(), 0x02)
        assertEquals(
            "0x4e03657aea45a94fc7d47ba826c8d667c0d1e6e33a64a036ec44f58fa12d6c45",
            Keccak.keccak256(padded, 1, 3).toHex0x()
        )
        assertThrowsIllegalArgument { Keccak.keccak256(padded, -1, 1) }
        assertThrowsIllegalArgument { Keccak.keccak256(padded, 0, -1) }
        assertThrowsIllegalArgument { Keccak.keccak256(padded, 3, 3) }
        assertThrowsIllegalArgument { Keccak.keccak256(padded, 1, Int.MAX_VALUE) }
    }

    @Test
    fun eip55MatchesAllEthersVectorsAndStrictParsingRules() {
        val vectors = listOf(
            "0x5aaeb6053f3e94c9b9a09f33669435e7ef1beaed" to "0x5aAeb6053F3E94C9b9A09f33669435E7Ef1BeAed",
            "0xfb6916095ca1df60bb79ce92ce3ea74c37c5d359" to "0xfB6916095ca1df60bB79Ce92cE3Ea74c37c5d359",
            "0xdbf03b407c01e7cd3cbea99509d93f8dddc8c6fb" to "0xdbF03B407c01E7cD3CBea99509d93f8DDDC8C6FB",
            "0xd1220a0cf47c7b9be7a2e6ba89f429762e7b9adb" to "0xD1220A0cf47c7B9Be7A2E6BA89F429762e7b9aDb",
            "0x833589fcd6edb6e08f4c7c32d4f71b54bda02913" to "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913",
            "0x0000000000000000000000000000000000000000" to "0x0000000000000000000000000000000000000000"
        )

        for ((lower, checksummed) in vectors) {
            val expectedBytes = lower.hexToBytes()
            assertEquals(checksummed, Eip55.checksum(expectedBytes))
            assertArrayEquals(expectedBytes, Eip55.parse(lower))
            assertArrayEquals(expectedBytes, Eip55.parse(checksummed))

            val allUpper = "0x" + lower.removePrefix("0x").uppercase(Locale.ROOT)
            assertArrayEquals(expectedBytes, Eip55.parse(allUpper))
            assertEquals(checksummed, Eip55.normalize(lower))
            assertEquals(checksummed, Eip55.normalize(allUpper))
            assertEquals(checksummed, Eip55.normalize(checksummed))
        }

        assertNull(Eip55.parse("0x5aAeb6053F3E94C9b9A09f33669435E7Ef1BeAeD"))
        assertNull(Eip55.parse("0x833589FCD6eDb6E08f4c7C32D4f71b54bdA02913"))

        assertNull(Eip55.parse("5aAeb6053F3E94C9b9A09f33669435E7Ef1BeAed"))
        assertNull(Eip55.parse("0X5aaeb6053f3e94c9b9a09f33669435e7ef1beaed"))
        assertNull(Eip55.parse("0x5aaeb6053f3e94c9b9a09f33669435e7ef1beae"))
        assertNull(Eip55.parse("0x5aaeb6053f3e94c9b9a09f33669435e7ef1beaed0"))
        assertNull(Eip55.parse(" 0x5aaeb6053f3e94c9b9a09f33669435e7ef1beaed"))
        assertNull(Eip55.parse("0x5aaeb6053f3e94c9b9a09f33669435e7ef1beaed "))
        assertNull(Eip55.parse("0x5aaeb6053f3e94c9b9a09f33669435e7ef1beaeg"))
        assertNull(Eip55.parse(""))

        assertTrue(Eip55.isZeroAddress(ByteArray(20)))
        assertTrue(Eip55.isZeroAddress(BaseConstants.ZERO_ADDRESS))
        assertFalse(Eip55.isZeroAddress(Eip55.parse(BaseConstants.USDC_CONTRACT)!!))
        assertFalse(Eip55.isZeroAddress(BaseConstants.USDC_CONTRACT))
        assertFalse(Eip55.isZeroAddress("invalid"))
        assertThrowsIllegalArgument { Eip55.checksum(ByteArray(19)) }
        assertThrowsIllegalArgument { Eip55.checksum(ByteArray(21)) }
        assertThrowsIllegalArgument { Eip55.isZeroAddress(ByteArray(19)) }
    }

    @Test
    fun rlpEncodesByteStringsIntegersAndListsCanonically() {
        assertEquals("0x80", Rlp.encodeBytes(ByteArray(0)).toHex0x())
        assertEquals("0x00", Rlp.encodeBytes(byteArrayOf(0x00)).toHex0x())
        assertEquals("0x7f", Rlp.encodeBytes(byteArrayOf(0x7f)).toHex0x())
        assertEquals("0x8180", Rlp.encodeBytes(byteArrayOf(0x80.toByte())).toHex0x())
        assertEquals("0x81ff", Rlp.encodeBytes(byteArrayOf(0xff.toByte())).toHex0x())
        assertEquals("0x83646f67", Rlp.encodeBytes("dog".toByteArray(Charsets.US_ASCII)).toHex0x())

        val bytes55 = ByteArray(55) { 0x61 }
        val enc55 = Rlp.encodeBytes(bytes55)
        assertEquals(56, enc55.size)
        assertEquals(0xb7.toByte(), enc55[0])

        val bytes56 = ByteArray(56) { 0x61 }
        val enc56 = Rlp.encodeBytes(bytes56)
        assertEquals(58, enc56.size)
        assertEquals(0xb8.toByte(), enc56[0])
        assertEquals(0x38.toByte(), enc56[1])

        val bytes256 = ByteArray(256) { 0x42 }
        val enc256 = Rlp.encodeBytes(bytes256)
        assertEquals(259, enc256.size)
        assertEquals(0xb9.toByte(), enc256[0])
        assertEquals(0x01.toByte(), enc256[1])
        assertEquals(0x00.toByte(), enc256[2])

        assertEquals("0x80", Rlp.encodeBigInteger(BigInteger.ZERO).toHex0x())
        assertEquals("0x80", Rlp.encodeLong(0L).toHex0x())
        assertEquals("0x80", Rlp.encodeInt(0).toHex0x())
        assertEquals("0x01", Rlp.encodeInt(1).toHex0x())
        assertEquals("0x7f", Rlp.encodeInt(127).toHex0x())
        assertEquals("0x8180", Rlp.encodeInt(128).toHex0x())
        assertEquals("0x81ff", Rlp.encodeInt(255).toHex0x())
        assertEquals("0x820100", Rlp.encodeInt(256).toHex0x())
        assertEquals("0x822105", Rlp.encodeLong(BaseConstants.CHAIN_ID).toHex0x())
        assertEquals("0x83100000", Rlp.encodeLong(1_048_576L).toHex0x())
        assertEquals("0x880de0b6b3a7640000", Rlp.encodeBigInteger(BigInteger("1000000000000000000")).toHex0x())

        assertThrowsIllegalArgument { Rlp.encodeBigInteger(BigInteger.valueOf(-1L)) }
        assertThrowsIllegalArgument { Rlp.encodeLong(-1L) }
        assertThrowsIllegalArgument { Rlp.encodeInt(-1) }

        assertEquals("0xc0", Rlp.encodeList().toHex0x())
        assertEquals(
            "0xc88363617483646f67",
            Rlp.encodeList(
                Rlp.encodeBytes("cat".toByteArray(Charsets.US_ASCII)),
                Rlp.encodeBytes("dog".toByteArray(Charsets.US_ASCII))
            ).toHex0x()
        )
        val emptyList = Rlp.encodeList()
        val nested1 = Rlp.encodeList(emptyList)
        val nested2 = Rlp.encodeList(emptyList, nested1)
        assertEquals("0xc7c0c1c0c3c0c1c0", Rlp.encodeList(emptyList, nested1, nested2).toHex0x())

        val longList = Rlp.encodeList(enc56)
        assertEquals(2 + enc56.size, longList.size)
        assertEquals(0xf8.toByte(), longList[0])
        assertEquals(enc56.size.toByte(), longList[1])
    }

    @Test
    fun erc20TransferMatchesAllEthersVectorsAndRejectsOutOfRangeAmounts() {
        val vectors = listOf(
            Triple(
                "0x000000000000000000000000000000000000dEaD",
                "0",
                "0xa9059cbb000000000000000000000000000000000000000000000000000000000000dead0000000000000000000000000000000000000000000000000000000000000000"
            ),
            Triple(
                "0x000000000000000000000000000000000000dEaD",
                "1",
                "0xa9059cbb000000000000000000000000000000000000000000000000000000000000dead0000000000000000000000000000000000000000000000000000000000000001"
            ),
            Triple(
                "0x000000000000000000000000000000000000dEaD",
                "1000000",
                "0xa9059cbb000000000000000000000000000000000000000000000000000000000000dead00000000000000000000000000000000000000000000000000000000000f4240"
            ),
            Triple(
                "0x000000000000000000000000000000000000dEaD",
                "123456789",
                "0xa9059cbb000000000000000000000000000000000000000000000000000000000000dead00000000000000000000000000000000000000000000000000000000075bcd15"
            ),
            Triple(
                "0x000000000000000000000000000000000000dEaD",
                "115792089237316195423570985008687907853269984665640564039457584007913129639935",
                "0xa9059cbb000000000000000000000000000000000000000000000000000000000000deadffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"
            ),
            Triple(
                "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045",
                "0",
                "0xa9059cbb000000000000000000000000d8da6bf26964af9d7eed9e03e53415d37aa960450000000000000000000000000000000000000000000000000000000000000000"
            ),
            Triple(
                "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045",
                "1",
                "0xa9059cbb000000000000000000000000d8da6bf26964af9d7eed9e03e53415d37aa960450000000000000000000000000000000000000000000000000000000000000001"
            ),
            Triple(
                "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045",
                "1000000",
                "0xa9059cbb000000000000000000000000d8da6bf26964af9d7eed9e03e53415d37aa9604500000000000000000000000000000000000000000000000000000000000f4240"
            ),
            Triple(
                "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045",
                "123456789",
                "0xa9059cbb000000000000000000000000d8da6bf26964af9d7eed9e03e53415d37aa9604500000000000000000000000000000000000000000000000000000000075bcd15"
            ),
            Triple(
                "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045",
                "115792089237316195423570985008687907853269984665640564039457584007913129639935",
                "0xa9059cbb000000000000000000000000d8da6bf26964af9d7eed9e03e53415d37aa96045ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"
            ),
            Triple(
                "0xFFfFfFffFFfffFFfFFfFFFFFffFFFffffFfFFFfF",
                "0",
                "0xa9059cbb000000000000000000000000ffffffffffffffffffffffffffffffffffffffff0000000000000000000000000000000000000000000000000000000000000000"
            ),
            Triple(
                "0xFFfFfFffFFfffFFfFFfFFFFFffFFFffffFfFFFfF",
                "1",
                "0xa9059cbb000000000000000000000000ffffffffffffffffffffffffffffffffffffffff0000000000000000000000000000000000000000000000000000000000000001"
            ),
            Triple(
                "0xFFfFfFffFFfffFFfFFfFFFFFffFFFffffFfFFFfF",
                "1000000",
                "0xa9059cbb000000000000000000000000ffffffffffffffffffffffffffffffffffffffff00000000000000000000000000000000000000000000000000000000000f4240"
            ),
            Triple(
                "0xFFfFfFffFFfffFFfFFfFFFFFffFFFffffFfFFFfF",
                "123456789",
                "0xa9059cbb000000000000000000000000ffffffffffffffffffffffffffffffffffffffff00000000000000000000000000000000000000000000000000000000075bcd15"
            ),
            Triple(
                "0xFFfFfFffFFfffFFfFFfFFFFFffFFFffffFfFFFfF",
                "115792089237316195423570985008687907853269984665640564039457584007913129639935",
                "0xa9059cbb000000000000000000000000ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"
            )
        )

        for ((to, amountStr, expectedCalldata) in vectors) {
            val to20 = Eip55.parse(to)!!
            val amount = BigInteger(amountStr)
            if (amount == BigInteger.ZERO) {
                assertThrowsIllegalArgument { Erc20.transferCalldata(to20, BigInteger.ZERO) }
                val rawZeroCalldata = BaseConstants.transferSelectorBytes() +
                    ByteArray(12) +
                    to20 +
                    Erc20.encodeUint256(BigInteger.ZERO)
                assertEquals(expectedCalldata, rawZeroCalldata.toHex0x())
            } else {
                val actual = Erc20.transferCalldata(to20, amount)
                assertEquals(Erc20.TRANSFER_CALLDATA_BYTES, actual.size)
                assertEquals("transferCalldata mismatch for $to / $amountStr", expectedCalldata, actual.toHex0x())
            }
        }

        val validTo = Eip55.parse("0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045")!!
        assertThrowsIllegalArgument { Erc20.transferCalldata(validTo, BigInteger.valueOf(-1L)) }
        assertThrowsIllegalArgument {
            Erc20.transferCalldata(validTo, BaseConstants.MAX_UINT256.add(BigInteger.ONE))
        }
        assertThrowsIllegalArgument { Erc20.transferCalldata(ByteArray(19), BigInteger.ONE) }
        assertThrowsIllegalArgument { Erc20.transferCalldata(ByteArray(21), BigInteger.ONE) }
    }

    @Test
    fun erc20BalanceOfOracleUpperBoundAndUint256Codec() {
        val owner20 = Eip55.parse("0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045")!!
        val balanceOf = Erc20.balanceOfCalldata(owner20)
        assertEquals(Erc20.BALANCE_OF_CALLDATA_BYTES, balanceOf.size)
        assertEquals(
            "0x70a08231000000000000000000000000d8da6bf26964af9d7eed9e03e53415d37aa96045",
            balanceOf.toHex0x()
        )
        assertThrowsIllegalArgument { Erc20.balanceOfCalldata(ByteArray(19)) }

        val upperBoundCalldata = BaseConstants.getL1FeeUpperBoundSelectorBytes() +
            Erc20.encodeUint256(BigInteger.valueOf(150L))
        assertEquals(
            "0xf1c7a58b0000000000000000000000000000000000000000000000000000000000000096",
            upperBoundCalldata.toHex0x()
        )

        val uintValues = listOf(
            BigInteger.ZERO,
            BigInteger.ONE,
            BigInteger.valueOf(128L),
            BigInteger.valueOf(1_000_000L),
            BigInteger("123456789012345678901234567890"),
            BaseConstants.MAX_UINT256
        )
        for (value in uintValues) {
            val encoded = Erc20.encodeUint256(value)
            assertEquals(Erc20.UINT256_BYTES, encoded.size)
            assertEquals(value, Erc20.decodeUint256(encoded))
            val hexLower = encoded.toHex0x()
            val hexUpper = "0x" + hexLower.removePrefix("0x").uppercase(Locale.ROOT)
            assertEquals(value, Erc20.decodeUint256Hex(hexLower))
            assertEquals(value, Erc20.decodeUint256Hex(hexUpper))
        }

        assertThrowsIllegalArgument { Erc20.encodeUint256(BigInteger.valueOf(-1L)) }
        assertThrowsIllegalArgument { Erc20.encodeUint256(BaseConstants.MAX_UINT256.add(BigInteger.ONE)) }

        assertNull(Erc20.decodeUint256(ByteArray(0)))
        assertNull(Erc20.decodeUint256(ByteArray(31)))
        assertNull(Erc20.decodeUint256(ByteArray(33)))

        assertNull(Erc20.decodeUint256Hex(""))
        assertNull(Erc20.decodeUint256Hex("0x"))
        assertNull(Erc20.decodeUint256Hex("0x0"))
        assertNull(Erc20.decodeUint256Hex("0x01"))
        assertNull(Erc20.decodeUint256Hex("00".repeat(32)))
        assertNull(Erc20.decodeUint256Hex("0X" + "00".repeat(32)))
        assertNull(Erc20.decodeUint256Hex("0x" + "00".repeat(31)))
        assertNull(Erc20.decodeUint256Hex("0x" + "00".repeat(33)))
        assertNull(Erc20.decodeUint256Hex("0x" + "00".repeat(31) + "0g"))
        assertNull(Erc20.decodeUint256Hex(" 0x" + "00".repeat(32)))
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected IllegalArgumentException", threw)
    }
}
