package app.kyrn.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger

class AssetIdTest {
    @Test
    fun assetIdMetadataAndStrictWireIds() {
        assertEquals(8, AssetId.KAS.decimals)
        assertEquals("kas", AssetId.KAS.wireId)
        assertEquals("KAS", AssetId.KAS.symbol)
        assertEquals(BigInteger("100000000"), AssetId.KAS.unitScale)

        assertEquals(6, AssetId.USDC_BASE.decimals)
        assertEquals("usdc_base", AssetId.USDC_BASE.wireId)
        assertEquals("USDC", AssetId.USDC_BASE.symbol)
        assertEquals(BigInteger("1000000"), AssetId.USDC_BASE.unitScale)

        assertEquals(18, AssetId.ETH_BASE.decimals)
        assertEquals("eth_base", AssetId.ETH_BASE.wireId)
        assertEquals("ETH", AssetId.ETH_BASE.symbol)
        assertEquals(BigInteger("1000000000000000000"), AssetId.ETH_BASE.unitScale)

        assertEquals(AssetId.KAS, AssetId.fromWireId("kas"))
        assertEquals(AssetId.USDC_BASE, AssetId.fromWireId("usdc_base"))
        assertEquals(AssetId.ETH_BASE, AssetId.fromWireId("eth_base"))

        assertNull(AssetId.fromWireId(null))
        assertNull(AssetId.fromWireId(""))
        assertNull(AssetId.fromWireId("KAS"))
        assertNull(AssetId.fromWireId("USDC_BASE"))
        assertNull(AssetId.fromWireId("usdc"))
        assertNull(AssetId.fromWireId("eth"))
        assertNull(AssetId.fromWireId(" usdc_base"))
        assertNull(AssetId.fromWireId("usdc_base "))
        assertNull(AssetId.fromWireId("btc"))
    }

    @Test
    fun assetAmountSameAssetArithmeticAndComparison() {
        val zeroUsdc = AssetAmount.zero(AssetId.USDC_BASE)
        val oneUsdc = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))
        val halfUsdc = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(500_000L))

        assertTrue(zeroUsdc.isZero)
        assertFalse(zeroUsdc.isPositive)
        assertFalse(oneUsdc.isZero)
        assertTrue(oneUsdc.isPositive)

        assertEquals(AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_500_000L)), oneUsdc + halfUsdc)
        assertEquals(halfUsdc, oneUsdc - halfUsdc)
        assertEquals(zeroUsdc, oneUsdc - oneUsdc)
        assertTrue(oneUsdc > halfUsdc)
        assertTrue(halfUsdc < oneUsdc)
        assertEquals(0, oneUsdc.compareTo(AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))))

        assertThrowsIllegalArgument { AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(-1L)) }
        assertThrowsIllegalArgument { halfUsdc - oneUsdc }
    }

    @Test
    fun assetAmountRefusesCrossAssetMixing() {
        val kas = AssetAmount(AssetId.KAS, BigInteger.ONE)
        val usdc = AssetAmount(AssetId.USDC_BASE, BigInteger.ONE)
        val eth = AssetAmount(AssetId.ETH_BASE, BigInteger.ONE)

        val pairs = listOf(
            kas to usdc,
            usdc to eth,
            kas to eth,
            usdc to kas,
            eth to usdc,
            eth to kas
        )
        for ((a, b) in pairs) {
            assertThrowsIllegalArgument { a + b }
            assertThrowsIllegalArgument { a - b }
            assertThrowsIllegalArgument { a.compareTo(b) }
            assertNotEquals(a, b)
        }

        assertNotEquals(AssetAmount.zero(AssetId.USDC_BASE), AssetAmount.zero(AssetId.ETH_BASE))
        assertNotEquals(AssetAmount.zero(AssetId.KAS), AssetAmount.zero(AssetId.USDC_BASE))
    }

    @Test
    fun assetAmountPlainDecimalFormattingNeverRoundsOrUsesScientificNotation() {
        assertEquals("0", AssetAmount.zero(AssetId.USDC_BASE).toPlainDecimal())
        assertEquals("0.00", AssetAmount.zero(AssetId.USDC_BASE).toPlainDecimal(minFractionDigits = 2))
        assertEquals("1.50", AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_500_000L)).toPlainDecimal(2))
        assertEquals("1.5", AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_500_000L)).toPlainDecimal())
        assertEquals(
            "1.500001",
            AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_500_001L)).toPlainDecimal(2)
        )
        assertEquals(
            "0.999999",
            AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(999_999L)).toPlainDecimal(2)
        )

        assertEquals(
            "0.00033",
            AssetAmount(AssetId.ETH_BASE, BigInteger.valueOf(330_000_000_000_000L)).toPlainDecimal()
        )
        assertEquals(
            "0.000000000000000001",
            AssetAmount(AssetId.ETH_BASE, BigInteger.ONE).toPlainDecimal()
        )
        val largeEthWei = BigInteger("12345678901234567890123456789")
        assertEquals(
            "12345678901.234567890123456789",
            AssetAmount(AssetId.ETH_BASE, largeEthWei).toPlainDecimal()
        )

        assertEquals(
            "0.00000001",
            AssetAmount(AssetId.KAS, BigInteger.ONE).toPlainDecimal()
        )
        assertEquals(
            "10.50",
            AssetAmount(AssetId.KAS, BigInteger.valueOf(1_050_000_000L)).toPlainDecimal(2)
        )

        assertEquals(
            0,
            BigDecimal("1.5").compareTo(
                AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_500_000L)).toBigDecimal()
            )
        )

        assertThrowsIllegalArgument {
            AssetAmount.zero(AssetId.USDC_BASE).toPlainDecimal(minFractionDigits = -1)
        }
        assertThrowsIllegalArgument {
            AssetAmount.zero(AssetId.USDC_BASE).toPlainDecimal(minFractionDigits = 7)
        }
    }

    @Test
    fun assetAmountStrictDecimalParsingAndRejection() {
        assertEquals(
            AssetAmount(AssetId.USDC_BASE, BigInteger.ZERO),
            AssetAmount.parse(AssetId.USDC_BASE, "0")
        )
        assertEquals(
            AssetAmount(AssetId.USDC_BASE, BigInteger.ZERO),
            AssetAmount.parse(AssetId.USDC_BASE, "0.000000")
        )
        assertEquals(
            AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_500_000L)),
            AssetAmount.parse(AssetId.USDC_BASE, "1.50")
        )
        assertEquals(
            AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(500_000L)),
            AssetAmount.parse(AssetId.USDC_BASE, ".5")
        )
        assertEquals(
            AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(2_000_000L)),
            AssetAmount.parse(AssetId.USDC_BASE, " 2. ")
        )
        assertEquals(
            AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_234_567L)),
            AssetAmount.parse(AssetId.USDC_BASE, "1.234567")
        )
        assertEquals(
            AssetAmount(AssetId.ETH_BASE, BigInteger.ONE),
            AssetAmount.parse(AssetId.ETH_BASE, "0.000000000000000001")
        )
        assertEquals(
            AssetAmount(AssetId.ETH_BASE, BigInteger("100000000000000000000")),
            AssetAmount.parse(AssetId.ETH_BASE, "100")
        )
        assertEquals(
            AssetAmount(AssetId.KAS, BigInteger.valueOf(123_456_789L)),
            AssetAmount.parse(AssetId.KAS, "1.23456789")
        )

        val roundTrips = listOf(
            AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_500_001L)),
            AssetAmount(AssetId.ETH_BASE, BigInteger("330000000000000")),
            AssetAmount(AssetId.ETH_BASE, BigInteger.ONE),
            AssetAmount(AssetId.KAS, BigInteger.valueOf(25_000_000_001L))
        )
        for (amt in roundTrips) {
            assertEquals(amt, AssetAmount.parse(amt.asset, amt.toPlainDecimal()))
        }

        assertNull(AssetAmount.parse(AssetId.USDC_BASE, "1.0000001"))
        assertNull(AssetAmount.parse(AssetId.USDC_BASE, "1.0000000"))
        assertNull(AssetAmount.parse(AssetId.KAS, "0.000000001"))
        assertNull(AssetAmount.parse(AssetId.ETH_BASE, "0.0000000000000000001"))

        val invalid = listOf(
            "",
            "   ",
            ".",
            "..",
            "1.2.3",
            "-1",
            "-0",
            "-0.5",
            "+1",
            "+0.5",
            "1e6",
            "1E6",
            "1e-2",
            "1E+2",
            "1,000",
            "1_000",
            "1 0",
            "NaN",
            "Infinity",
            "-Infinity",
            "0x10",
            "abc",
            "\u0661.\u0665",
            "1".repeat(129)
        )
        for (bad in invalid) {
            assertNull("Expected null for '$bad'", AssetAmount.parse(AssetId.USDC_BASE, bad))
        }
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
