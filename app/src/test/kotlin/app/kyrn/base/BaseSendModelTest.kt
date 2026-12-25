package app.kyrn.base

import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger

class BaseSendModelTest {
    private fun eth(wei: Long) = AssetAmount(AssetId.ETH_BASE, BigInteger.valueOf(wei))
    private fun usdc(units: Long) = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(units))

    private fun quoteWithExactCeiling(asset: AssetId, ceilingWei: Long): BaseFeeQuote {
        val gasLimit = if (asset == AssetId.ETH_BASE) {
            BigInteger.valueOf(21_000L)
        } else {
            BigInteger.valueOf(60_000L)
        }
        val baseFee = BigInteger.valueOf(5_000_000L)
        val priority = BigInteger.valueOf(1_000_000L)
        val maxFee = BigInteger.valueOf(11_000_000L)
        val l2Ceiling = gasLimit.multiply(maxFee)
        val l1Ceiling = BigInteger.valueOf(ceilingWei).subtract(l2Ceiling)
        require(l1Ceiling >= BigInteger.ZERO) { "Test ceiling too small for fixed L2 portion" }
        return BaseFeeQuote(
            baseFeePerGas = baseFee,
            maxPriorityFeePerGas = priority,
            maxFeePerGas = maxFee,
            gasLimit = gasLimit,
            l1FeeCeilingWei = l1Ceiling
        )
    }

    @Test
    fun feesTooHighAllowsExactCeilingAndRefusesOneWeiAbove() {
        val exactMaxWei = BaseConstants.MAX_TOTAL_FEE_WEI.toLong()
        val richEth = eth(1_000_000_000_000_000L)
        val tenUsdc = usdc(10_000_000L)

        val usdcAtLimit = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Typed("1.50"),
            ethBalance = richEth,
            usdcBalance = tenUsdc,
            feeQuote = quoteWithExactCeiling(AssetId.USDC_BASE, exactMaxWei)
        )
        assertNull(usdcAtLimit.blockReason)
        assertTrue(usdcAtLimit.canSend)
        assertNull(usdcAtLimit.feesTooHighMessage)

        val usdcOverLimit = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Typed("1.50"),
            ethBalance = richEth,
            usdcBalance = tenUsdc,
            feeQuote = quoteWithExactCeiling(AssetId.USDC_BASE, exactMaxWei + 1L)
        )
        assertEquals(BaseSendBlockReason.FEES_TOO_HIGH, usdcOverLimit.blockReason)
        assertFalse(usdcOverLimit.canSend)
        assertEquals(
            "Network fees are unusually high right now. Try again later.",
            usdcOverLimit.feesTooHighMessage
        )
        assertFalse(usdcOverLimit.showHowToGetEth)

        val ethAtLimit = BaseSendModel.evaluate(
            asset = AssetId.ETH_BASE,
            amountInput = BaseSendAmountInput.Typed("0.0001"),
            ethBalance = richEth,
            usdcBalance = tenUsdc,
            feeQuote = quoteWithExactCeiling(AssetId.ETH_BASE, exactMaxWei)
        )
        assertNull(ethAtLimit.blockReason)
        assertTrue(ethAtLimit.canSend)

        val ethOverLimit = BaseSendModel.evaluate(
            asset = AssetId.ETH_BASE,
            amountInput = BaseSendAmountInput.Typed("0.0001"),
            ethBalance = richEth,
            usdcBalance = tenUsdc,
            feeQuote = quoteWithExactCeiling(AssetId.ETH_BASE, exactMaxWei + 1L)
        )
        assertEquals(BaseSendBlockReason.FEES_TOO_HIGH, ethOverLimit.blockReason)
        assertFalse(ethOverLimit.canSend)
        assertEquals(
            "Network fees are unusually high right now. Try again later.",
            ethOverLimit.feesTooHighMessage
        )
    }

    @Test
    fun noFeeQuoteBlocksSendAndClearsFeeAndWarningFields() {
        val usdcEval = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Typed("5"),
            ethBalance = eth(500_000_000_000_000L),
            usdcBalance = usdc(10_000_000L),
            feeQuote = null,
            prices = PriceSnapshot(kasUsd = BigDecimal("0.03"), ethUsd = BigDecimal("2500"), updatedAtMs = 1_000L)
        )
        assertEquals(BaseSendBlockReason.NO_FEE_QUOTE, usdcEval.blockReason)
        assertFalse(usdcEval.canSend)
        assertEquals(usdc(5_000_000L), usdcEval.amountToSend)
        assertNull(usdcEval.feeCeilingEth)
        assertNull(usdcEval.feeCeilingUsd)
        assertNull(usdcEval.feeLikelyEth)
        assertNull(usdcEval.feeLikelyUsd)
        assertFalse(usdcEval.lowEthWarning)
        assertFalse(usdcEval.showHowToGetEth)

        val ethMaxEval = BaseSendModel.evaluate(
            asset = AssetId.ETH_BASE,
            amountInput = BaseSendAmountInput.Max,
            ethBalance = eth(500_000_000_000_000L),
            usdcBalance = usdc(0L),
            feeQuote = null
        )
        assertEquals(BaseSendBlockReason.NO_FEE_QUOTE, ethMaxEval.blockReason)
        assertNull(ethMaxEval.amountToSend)
        assertFalse(ethMaxEval.canSend)
    }

    @Test
    fun usdcSendWithNoEthBlocksWithInsufficientEthForFeeAndShowsHint() {
        val usdcQuote = quoteWithExactCeiling(AssetId.USDC_BASE, 10_000_000_000_000L)

        val zeroEth = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Typed("25"),
            ethBalance = AssetAmount.zero(AssetId.ETH_BASE),
            usdcBalance = usdc(50_000_000L),
            feeQuote = usdcQuote
        )
        assertEquals(BaseSendBlockReason.INSUFFICIENT_ETH_FOR_FEE, zeroEth.blockReason)
        assertFalse(zeroEth.canSend)
        assertTrue(zeroEth.lowEthWarning)
        assertTrue(zeroEth.showHowToGetEth)
        assertEquals(AssetAmount.zero(AssetId.ETH_BASE), zeroEth.ethForFeesBalance)

        val oneWeiShort = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Typed("25"),
            ethBalance = eth(9_999_999_999_999L),
            usdcBalance = usdc(50_000_000L),
            feeQuote = usdcQuote
        )
        assertEquals(BaseSendBlockReason.INSUFFICIENT_ETH_FOR_FEE, oneWeiShort.blockReason)
        assertTrue(oneWeiShort.showHowToGetEth)

        val exactFee = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Typed("25"),
            ethBalance = eth(10_000_000_000_000L),
            usdcBalance = usdc(50_000_000L),
            feeQuote = usdcQuote
        )
        assertNull(exactFee.blockReason)
        assertTrue(exactFee.canSend)
        assertEquals(AssetAmount.zero(AssetId.ETH_BASE), exactFee.remainingEthAfterSend)
        assertTrue(exactFee.lowEthWarning)
        assertTrue(exactFee.showHowToGetEth)
    }

    @Test
    fun usdcSendMaxSendsWholeBalanceAndChecksEthFeeSeparately() {
        val usdcQuote = quoteWithExactCeiling(AssetId.USDC_BASE, 10_000_000_000_000L)
        val balance = usdc(12_345_678L)

        val ok = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Max,
            ethBalance = eth(100_000_000_000_000L),
            usdcBalance = balance,
            feeQuote = usdcQuote
        )
        assertNull(ok.blockReason)
        assertTrue(ok.canSend)
        assertEquals(balance, ok.amountToSend)
        assertFalse(ok.lowEthWarning)

        val noEth = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Max,
            ethBalance = AssetAmount.zero(AssetId.ETH_BASE),
            usdcBalance = balance,
            feeQuote = usdcQuote
        )
        assertEquals(balance, noEth.amountToSend)
        assertEquals(BaseSendBlockReason.INSUFFICIENT_ETH_FOR_FEE, noEth.blockReason)
        assertTrue(noEth.showHowToGetEth)

        val zeroUsdc = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Max,
            ethBalance = eth(100_000_000_000_000L),
            usdcBalance = AssetAmount.zero(AssetId.USDC_BASE),
            feeQuote = usdcQuote
        )
        assertEquals(AssetAmount.zero(AssetId.USDC_BASE), zeroUsdc.amountToSend)
        assertEquals(BaseSendBlockReason.INSUFFICIENT_BALANCE, zeroUsdc.blockReason)
    }

    @Test
    fun ethSendMaxSubtractsFeeAndReserveAndBlocksWhenNothingLeft() {
        val ethQuote = quoteWithExactCeiling(AssetId.ETH_BASE, 5_000_000_000_000L)

        val lowUsdcQuote = quoteWithExactCeiling(AssetId.USDC_BASE, 5_000_000_000_000L)
        val evalFloor = BaseSendModel.evaluate(
            asset = AssetId.ETH_BASE,
            amountInput = BaseSendAmountInput.Max,
            ethBalance = eth(100_000_000_000_000L),
            usdcBalance = AssetAmount.zero(AssetId.USDC_BASE),
            feeQuote = ethQuote,
            usdcFeeQuote = lowUsdcQuote
        )
        assertNull(evalFloor.blockReason)
        assertTrue(evalFloor.canSend)
        assertEquals(eth(20_000_000_000_000L), evalFloor.ethReserve)
        assertEquals(eth(75_000_000_000_000L), evalFloor.amountToSend)
        assertEquals(eth(20_000_000_000_000L), evalFloor.remainingEthAfterSend)
        assertFalse(evalFloor.lowEthWarning)

        val highUsdcQuote = quoteWithExactCeiling(AssetId.USDC_BASE, 15_000_000_000_000L)
        val evalDynamic = BaseSendModel.evaluate(
            asset = AssetId.ETH_BASE,
            amountInput = BaseSendAmountInput.Max,
            ethBalance = eth(100_000_000_000_000L),
            usdcBalance = AssetAmount.zero(AssetId.USDC_BASE),
            feeQuote = ethQuote,
            usdcFeeQuote = highUsdcQuote
        )
        assertNull(evalDynamic.blockReason)
        assertEquals(eth(30_000_000_000_000L), evalDynamic.ethReserve)
        assertEquals(eth(65_000_000_000_000L), evalDynamic.amountToSend)
        assertEquals(eth(30_000_000_000_000L), evalDynamic.remainingEthAfterSend)
        assertTrue(evalDynamic.lowEthWarning)
        assertTrue(evalDynamic.showHowToGetEth)

        val cantMax = BaseSendModel.evaluate(
            asset = AssetId.ETH_BASE,
            amountInput = BaseSendAmountInput.Max,
            ethBalance = eth(35_000_000_000_000L),
            usdcBalance = AssetAmount.zero(AssetId.USDC_BASE),
            feeQuote = ethQuote,
            usdcFeeQuote = highUsdcQuote
        )
        assertEquals(AssetAmount.zero(AssetId.ETH_BASE), cantMax.amountToSend)
        assertEquals(BaseSendBlockReason.INSUFFICIENT_BALANCE, cantMax.blockReason)
        assertFalse(cantMax.canSend)

        val belowFee = BaseSendModel.evaluate(
            asset = AssetId.ETH_BASE,
            amountInput = BaseSendAmountInput.Max,
            ethBalance = eth(4_999_999_999_999L),
            usdcBalance = AssetAmount.zero(AssetId.USDC_BASE),
            feeQuote = ethQuote,
            usdcFeeQuote = highUsdcQuote
        )
        assertEquals(BaseSendBlockReason.INSUFFICIENT_ETH_FOR_FEE, belowFee.blockReason)
        assertTrue(belowFee.showHowToGetEth)
    }

    @Test
    fun ethReserveAppliesToTipsChatPayAndMaxButNotRegularTypedSend() {
        val ethQuote = quoteWithExactCeiling(AssetId.ETH_BASE, 5_000_000_000_000L)
        val usdcQuote = quoteWithExactCeiling(AssetId.USDC_BASE, 10_000_000_000_000L)
        val balance = eth(50_000_000_000_000L)

        val typed45 = BaseSendAmountInput.Exact(eth(45_000_000_000_000L))
        val regularSend = BaseSendModel.evaluate(
            asset = AssetId.ETH_BASE,
            amountInput = typed45,
            ethBalance = balance,
            usdcBalance = AssetAmount.zero(AssetId.USDC_BASE),
            feeQuote = ethQuote,
            usdcFeeQuote = usdcQuote,
            sendKind = BaseSendKind.SEND
        )
        assertNull(regularSend.blockReason)
        assertTrue(regularSend.canSend)
        assertNull(regularSend.ethReserve)
        assertEquals(AssetAmount.zero(AssetId.ETH_BASE), regularSend.remainingEthAfterSend)
        assertTrue(regularSend.lowEthWarning)
        assertTrue(regularSend.showHowToGetEth)

        for (kind in listOf(BaseSendKind.TIP, BaseSendKind.CHAT_PAY)) {
            val allowed = BaseSendModel.evaluate(
                asset = AssetId.ETH_BASE,
                amountInput = BaseSendAmountInput.Exact(eth(25_000_000_000_000L)),
                ethBalance = balance,
                usdcBalance = AssetAmount.zero(AssetId.USDC_BASE),
                feeQuote = ethQuote,
                usdcFeeQuote = usdcQuote,
                sendKind = kind
            )
            assertNull("Expected $kind at reserve edge to pass", allowed.blockReason)
            assertEquals(eth(20_000_000_000_000L), allowed.ethReserve)

            val blocked = BaseSendModel.evaluate(
                asset = AssetId.ETH_BASE,
                amountInput = BaseSendAmountInput.Exact(eth(25_000_000_000_001L)),
                ethBalance = balance,
                usdcBalance = AssetAmount.zero(AssetId.USDC_BASE),
                feeQuote = ethQuote,
                usdcFeeQuote = usdcQuote,
                sendKind = kind
            )
            assertEquals(BaseSendBlockReason.INSUFFICIENT_BALANCE, blocked.blockReason)
            assertFalse(blocked.canSend)
        }
    }

    @Test
    fun lowEthWarningThresholdEdgesForUsdcAndEthSends() {
        val usdcQuote = quoteWithExactCeiling(AssetId.USDC_BASE, 10_000_000_000_000L)
        val ethQuote = quoteWithExactCeiling(AssetId.ETH_BASE, 5_000_000_000_000L)

        val usdcExact = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Typed("1"),
            ethBalance = eth(40_000_000_000_000L),
            usdcBalance = usdc(10_000_000L),
            feeQuote = usdcQuote
        )
        assertFalse(usdcExact.lowEthWarning)
        assertFalse(usdcExact.showHowToGetEth)

        val usdcJustBelow = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Typed("1"),
            ethBalance = eth(39_999_999_999_999L),
            usdcBalance = usdc(10_000_000L),
            feeQuote = usdcQuote
        )
        assertNull(usdcJustBelow.blockReason)
        assertTrue(usdcJustBelow.lowEthWarning)
        assertTrue(usdcJustBelow.showHowToGetEth)

        val ethExact = BaseSendModel.evaluate(
            asset = AssetId.ETH_BASE,
            amountInput = BaseSendAmountInput.Exact(eth(100_000_000_000_000L)),
            ethBalance = eth(135_000_000_000_000L),
            usdcBalance = AssetAmount.zero(AssetId.USDC_BASE),
            feeQuote = ethQuote,
            usdcFeeQuote = usdcQuote
        )
        assertFalse(ethExact.lowEthWarning)
        assertFalse(ethExact.showHowToGetEth)

        val ethJustBelow = BaseSendModel.evaluate(
            asset = AssetId.ETH_BASE,
            amountInput = BaseSendAmountInput.Exact(eth(100_000_000_000_001L)),
            ethBalance = eth(135_000_000_000_000L),
            usdcBalance = AssetAmount.zero(AssetId.USDC_BASE),
            feeQuote = ethQuote,
            usdcFeeQuote = usdcQuote
        )
        assertNull(ethJustBelow.blockReason)
        assertTrue(ethJustBelow.lowEthWarning)
        assertTrue(ethJustBelow.showHowToGetEth)

        val ethOverspendRich = BaseSendModel.evaluate(
            asset = AssetId.ETH_BASE,
            amountInput = BaseSendAmountInput.Typed("2"),
            ethBalance = AssetAmount.parse(AssetId.ETH_BASE, "1")!!,
            usdcBalance = AssetAmount.zero(AssetId.USDC_BASE),
            feeQuote = ethQuote,
            usdcFeeQuote = usdcQuote
        )
        assertEquals(BaseSendBlockReason.INSUFFICIENT_BALANCE, ethOverspendRich.blockReason)
        assertFalse(ethOverspendRich.lowEthWarning)
        assertFalse(ethOverspendRich.showHowToGetEth)
    }

    @Test
    fun amountTooSmallAndInsufficientBalanceValidation() {
        val usdcQuote = quoteWithExactCeiling(AssetId.USDC_BASE, 10_000_000_000_000L)
        val richEth = eth(500_000_000_000_000L)
        val tenUsdc = usdc(10_000_000L)

        for (bad in listOf("", "   ", "0", "0.000000", "-1", "1e2", "1.0000001", "abc")) {
            val res = BaseSendModel.evaluate(
                asset = AssetId.USDC_BASE,
                amountInput = BaseSendAmountInput.Typed(bad),
                ethBalance = richEth,
                usdcBalance = tenUsdc,
                feeQuote = usdcQuote
            )
            assertEquals("Expected AMOUNT_TOO_SMALL for '$bad'", BaseSendBlockReason.AMOUNT_TOO_SMALL, res.blockReason)
            assertFalse(res.canSend)
        }

        val zeroExact = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Exact(AssetAmount.zero(AssetId.USDC_BASE)),
            ethBalance = richEth,
            usdcBalance = tenUsdc,
            feeQuote = usdcQuote
        )
        assertEquals(BaseSendBlockReason.AMOUNT_TOO_SMALL, zeroExact.blockReason)

        val overBalance = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Typed("10.000001"),
            ethBalance = richEth,
            usdcBalance = tenUsdc,
            feeQuote = usdcQuote
        )
        assertEquals(BaseSendBlockReason.INSUFFICIENT_BALANCE, overBalance.blockReason)
        assertFalse(overBalance.canSend)
    }

    @Test
    fun unitMixingThrowsIllegalArgumentException() {
        val quote = quoteWithExactCeiling(AssetId.USDC_BASE, 10_000_000_000_000L)
        val ethBal = eth(500_000_000_000_000L)
        val usdcBal = usdc(10_000_000L)
        val kasBal = AssetAmount(AssetId.KAS, BigInteger.valueOf(100_000_000L))

        assertThrowsIllegalArgument {
            BaseSendModel.evaluate(AssetId.KAS, BaseSendAmountInput.Typed("1"), ethBal, usdcBal, quote)
        }
        assertThrowsIllegalArgument {
            BaseSendModel.evaluate(AssetId.USDC_BASE, BaseSendAmountInput.Typed("1"), usdcBal, usdcBal, quote)
        }
        assertThrowsIllegalArgument {
            BaseSendModel.evaluate(AssetId.USDC_BASE, BaseSendAmountInput.Typed("1"), ethBal, ethBal, quote)
        }
        assertThrowsIllegalArgument {
            BaseSendModel.evaluate(AssetId.ETH_BASE, BaseSendAmountInput.Typed("0.0001"), kasBal, usdcBal, quote)
        }
        assertThrowsIllegalArgument {
            BaseSendModel.evaluate(
                AssetId.USDC_BASE,
                BaseSendAmountInput.Exact(eth(1_000_000L)),
                ethBal,
                usdcBal,
                quote
            )
        }
        assertThrowsIllegalArgument {
            BaseSendModel.evaluate(
                AssetId.ETH_BASE,
                BaseSendAmountInput.Exact(usdc(1_000_000L)),
                ethBal,
                usdcBal,
                quote
            )
        }
        assertThrowsIllegalArgument {
            BaseSendModel.evaluate(
                AssetId.ETH_BASE,
                BaseSendAmountInput.Exact(eth(1_000_000L)),
                ethBal,
                usdcBal,
                quote,
                sendKind = BaseSendKind.CANCEL
            )
        }
    }

    @Test
    fun noPricePathShowsNullDollarsAndNeverBlocksOrChangesSend() {
        val usdcQuote = quoteWithExactCeiling(AssetId.USDC_BASE, 10_000_000_000_000L)
        val ethBal = eth(200_000_000_000_000L)
        val usdcBal = usdc(5_000_000L)
        val now = 100_000_000L

        val noPrices = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Typed("2.50"),
            ethBalance = ethBal,
            usdcBalance = usdcBal,
            feeQuote = usdcQuote,
            prices = null,
            nowMs = now
        )
        val expiredPrices = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Typed("2.50"),
            ethBalance = ethBal,
            usdcBalance = usdcBal,
            feeQuote = usdcQuote,
            prices = PriceSnapshot(
                kasUsd = BigDecimal("0.03"),
                ethUsd = BigDecimal("2500"),
                updatedAtMs = now - PriceClient.MAX_DISPLAY_AGE_MS - 1L
            ),
            nowMs = now
        )
        val livePrices = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Typed("2.50"),
            ethBalance = ethBal,
            usdcBalance = usdcBal,
            feeQuote = usdcQuote,
            prices = PriceSnapshot(
                kasUsd = BigDecimal("0.03"),
                ethUsd = BigDecimal("2500"),
                updatedAtMs = now
            ),
            nowMs = now
        )
        val extremePrices = BaseSendModel.evaluate(
            asset = AssetId.USDC_BASE,
            amountInput = BaseSendAmountInput.Typed("2.50"),
            ethBalance = ethBal,
            usdcBalance = usdcBal,
            feeQuote = usdcQuote,
            prices = PriceSnapshot(
                kasUsd = BigDecimal("9999"),
                ethUsd = BigDecimal("500000"),
                updatedAtMs = now
            ),
            nowMs = now
        )

        for (other in listOf(expiredPrices, livePrices, extremePrices)) {
            assertEquals(noPrices.canSend, other.canSend)
            assertEquals(noPrices.blockReason, other.blockReason)
            assertEquals(noPrices.amountToSend, other.amountToSend)
            assertEquals(noPrices.feeCeilingEth, other.feeCeilingEth)
            assertEquals(noPrices.feeLikelyEth, other.feeLikelyEth)
            assertEquals(noPrices.ethForFeesBalance, other.ethForFeesBalance)
            assertEquals(noPrices.ethReserve, other.ethReserve)
            assertEquals(noPrices.remainingEthAfterSend, other.remainingEthAfterSend)
            assertEquals(noPrices.lowEthWarning, other.lowEthWarning)
            assertEquals(noPrices.showHowToGetEth, other.showHowToGetEth)
        }

        assertTrue(noPrices.canSend)
        assertNull(noPrices.amountUsd)
        assertNull(noPrices.amountUsdText)
        assertNull(noPrices.feeCeilingUsd)
        assertNull(noPrices.feeCeilingUsdText)
        assertNull(noPrices.feeLikelyUsd)
        assertNull(noPrices.feeLikelyUsdText)
        assertNull(noPrices.ethForFeesUsd)
        assertNull(noPrices.ethForFeesUsdText)

        assertNull(expiredPrices.feeCeilingUsd)
        assertNull(expiredPrices.feeCeilingUsdText)
        assertNull(expiredPrices.ethForFeesUsd)
        assertNull(expiredPrices.ethForFeesUsdText)
        assertEquals("$2.50", expiredPrices.amountUsdText)

        assertEquals(0, BigDecimal("0.025").compareTo(livePrices.feeCeilingUsd))
        assertEquals("$0.03", livePrices.feeCeilingUsdText)
        assertEquals(0, BigDecimal("0.50").compareTo(livePrices.ethForFeesUsd))
        assertEquals("$0.50", livePrices.ethForFeesUsdText)
        assertEquals("$2.50", livePrices.amountUsdText)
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
