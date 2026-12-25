package app.kyrn.base

import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

class BaseFeeModelTest {
    @Test
    fun usdcQuoteComputesMaxFeeGasLimitCeilingAndLikelyFeeWithUpperBound() {
        val baseFee = BigInteger.valueOf(5_000_000L)
        val priority = BigInteger.valueOf(1_000_000L)
        val l1Upper = BigInteger.valueOf(2_000_000_000_000L)
        val l1Estimate = BigInteger.valueOf(1_500_000_000_000L)

        assertEquals(
            BigInteger.valueOf(66_000L),
            BaseFeeModel.computeGasLimit(AssetId.USDC_BASE, BigInteger.valueOf(55_000L))
        )
        assertEquals(
            BigInteger.valueOf(66_002L),
            BaseFeeModel.computeGasLimit(AssetId.USDC_BASE, BigInteger.valueOf(55_001L))
        )
        assertEquals(
            BigInteger.valueOf(66_005L),
            BaseFeeModel.computeGasLimit(AssetId.USDC_BASE, BigInteger.valueOf(55_004L))
        )

        val quote = BaseFeeModel.quote(
            asset = AssetId.USDC_BASE,
            baseFeePerGas = baseFee,
            maxPriorityFeePerGas = priority,
            estimatedGas = BigInteger.valueOf(55_001L),
            l1FeeUpperBoundWei = l1Upper,
            l1FeeWei = l1Estimate
        )

        assertEquals(BigInteger.valueOf(11_000_000L), quote.maxFeePerGas)
        assertEquals(BigInteger.valueOf(66_002L), quote.gasLimit)
        assertEquals(l1Upper, quote.l1FeeCeilingWei)
        assertEquals(l1Estimate, quote.l1FeeEstimateWei)
        assertEquals(BigInteger.valueOf(2_726_022_000_000L), quote.feeCeilingWei)
        assertEquals(AssetAmount(AssetId.ETH_BASE, BigInteger.valueOf(2_726_022_000_000L)), quote.feeCeiling)
        assertEquals(BigInteger.valueOf(1_896_012_000_000L), quote.likelyFeeWei)
        assertEquals(AssetAmount(AssetId.ETH_BASE, BigInteger.valueOf(1_896_012_000_000L)), quote.likelyFee)
        assertFalse(quote.exceedsMaxTotalFee)

        val upperOnly = BaseFeeModel.quote(
            asset = AssetId.USDC_BASE,
            baseFeePerGas = baseFee,
            maxPriorityFeePerGas = priority,
            estimatedGas = BigInteger.valueOf(55_000L),
            l1FeeUpperBoundWei = l1Upper
        )
        assertEquals(l1Upper, upperOnly.l1FeeEstimateWei)
        assertEquals(BigInteger.valueOf(66_000L * 6_000_000L + 2_000_000_000_000L), upperOnly.likelyFeeWei)
    }

    @Test
    fun usdcQuoteFallsBackToFiveFourthsL1FeeRoundedUpWhenUpperBoundUnavailable() {
        assertEquals(BigInteger.ZERO, BaseFeeModel.l1FeeCeilingFromEstimate(BigInteger.ZERO))
        assertEquals(BigInteger.valueOf(2L), BaseFeeModel.l1FeeCeilingFromEstimate(BigInteger.ONE))
        assertEquals(BigInteger.valueOf(5L), BaseFeeModel.l1FeeCeilingFromEstimate(BigInteger.valueOf(4L)))
        assertEquals(BigInteger.valueOf(7L), BaseFeeModel.l1FeeCeilingFromEstimate(BigInteger.valueOf(5L)))
        assertEquals(BigInteger.valueOf(9L), BaseFeeModel.l1FeeCeilingFromEstimate(BigInteger.valueOf(7L)))
        assertEquals(
            BigInteger.valueOf(1_250_000_000_002L),
            BaseFeeModel.l1FeeCeilingFromEstimate(BigInteger.valueOf(1_000_000_000_001L))
        )

        val quote = BaseFeeModel.quote(
            asset = AssetId.USDC_BASE,
            baseFeePerGas = BigInteger.valueOf(5_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
            estimatedGas = BigInteger.valueOf(50_000L),
            l1FeeUpperBoundWei = null,
            l1FeeWei = BigInteger.valueOf(1_000_000_000_001L)
        )

        assertEquals(BigInteger.valueOf(60_000L), quote.gasLimit)
        assertEquals(BigInteger.valueOf(1_250_000_000_002L), quote.l1FeeCeilingWei)
        assertEquals(BigInteger.valueOf(1_000_000_000_001L), quote.l1FeeEstimateWei)
        assertEquals(BigInteger.valueOf(1_910_000_000_002L), quote.feeCeilingWei)
        assertEquals(BigInteger.valueOf(1_360_000_000_001L), quote.likelyFeeWei)
    }

    @Test
    fun ethQuoteUsesEstimateWithMinimum21000GasLimit() {
        val belowFloor = BaseFeeModel.quote(
            asset = AssetId.ETH_BASE,
            baseFeePerGas = BigInteger.valueOf(4_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
            estimatedGas = BigInteger.valueOf(15_000L),
            l1FeeUpperBoundWei = BigInteger.valueOf(500_000_000_000L)
        )
        assertEquals(BaseConstants.ETH_SEND_MIN_GAS_LIMIT, belowFloor.gasLimit)
        assertEquals(BigInteger.valueOf(9_000_000L), belowFloor.maxFeePerGas)
        assertEquals(
            BigInteger.valueOf(21_000L * 9_000_000L + 500_000_000_000L),
            belowFloor.feeCeilingWei
        )

        val exactFloor = BaseFeeModel.quote(
            asset = AssetId.ETH_BASE,
            baseFeePerGas = BigInteger.valueOf(4_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
            estimatedGas = BigInteger.valueOf(21_000L),
            l1FeeUpperBoundWei = BigInteger.ZERO
        )
        assertEquals(BigInteger.valueOf(21_000L), exactFloor.gasLimit)

        val aboveFloor = BaseFeeModel.quote(
            asset = AssetId.ETH_BASE,
            baseFeePerGas = BigInteger.valueOf(4_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
            estimatedGas = BigInteger.valueOf(35_000L),
            l1FeeUpperBoundWei = BigInteger.ZERO
        )
        assertEquals(BigInteger.valueOf(35_000L), aboveFloor.gasLimit)
    }

    @Test
    fun quoteRejectsInvalidOrMissingInputsFailClosed() {
        val valid = BigInteger.valueOf(1_000_000L)
        val gas = BigInteger.valueOf(50_000L)

        assertThrowsIllegalArgument {
            BaseFeeModel.quote(AssetId.KAS, valid, valid, gas, l1FeeUpperBoundWei = BigInteger.ZERO)
        }
        assertThrowsIllegalArgument {
            BaseFeeModel.quote(AssetId.USDC_BASE, valid, valid, gas, l1FeeUpperBoundWei = null, l1FeeWei = null)
        }
        assertThrowsIllegalArgument {
            BaseFeeModel.quote(
                AssetId.ETH_BASE,
                BigInteger.ZERO,
                BigInteger.ZERO,
                gas,
                l1FeeUpperBoundWei = BigInteger.ZERO
            )
        }
        assertThrowsIllegalArgument {
            BaseFeeModel.quote(AssetId.ETH_BASE, valid, valid, BigInteger.ZERO, l1FeeUpperBoundWei = BigInteger.ZERO)
        }
        assertThrowsIllegalArgument {
            BaseFeeModel.quote(AssetId.ETH_BASE, valid, valid, BigInteger.valueOf(-1L), l1FeeUpperBoundWei = BigInteger.ZERO)
        }
        assertThrowsIllegalArgument {
            BaseFeeModel.quote(AssetId.USDC_BASE, BigInteger.valueOf(-1L), valid, gas, l1FeeUpperBoundWei = BigInteger.ZERO)
        }
        assertThrowsIllegalArgument {
            BaseFeeModel.quote(AssetId.USDC_BASE, valid, BigInteger.valueOf(-1L), gas, l1FeeUpperBoundWei = BigInteger.ZERO)
        }
        assertThrowsIllegalArgument {
            BaseFeeModel.quote(AssetId.USDC_BASE, valid, valid, gas, l1FeeUpperBoundWei = BigInteger.valueOf(-1L))
        }
        assertThrowsIllegalArgument {
            BaseFeeModel.quote(AssetId.USDC_BASE, valid, valid, gas, l1FeeWei = BigInteger.valueOf(-1L))
        }
        assertThrowsIllegalArgument {
            BaseFeeQuote(
                baseFeePerGas = valid,
                maxPriorityFeePerGas = BigInteger.valueOf(20L),
                maxFeePerGas = BigInteger.valueOf(10L),
                gasLimit = gas,
                l1FeeCeilingWei = BigInteger.ZERO
            )
        }
        assertThrowsIllegalArgument {
            BaseFeeQuote(
                baseFeePerGas = valid,
                maxPriorityFeePerGas = BigInteger.ZERO,
                maxFeePerGas = valid,
                gasLimit = gas,
                l1FeeCeilingWei = BigInteger.valueOf(100L),
                l1FeeEstimateWei = BigInteger.valueOf(101L)
            )
        }
    }

    @Test
    fun feeCeilingBoundaryAtExactMaxTotalFeeWeiAndOneWeiAbove() {
        val gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT
        val maxFee = BigInteger.valueOf(1_000_000_000L)
        val l2Ceiling = gasLimit.multiply(maxFee)
        val exactL1 = BaseConstants.MAX_TOTAL_FEE_WEI.subtract(l2Ceiling)

        val atCeiling = BaseFeeQuote(
            baseFeePerGas = BigInteger.valueOf(400_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(200_000_000L),
            maxFeePerGas = maxFee,
            gasLimit = gasLimit,
            l1FeeCeilingWei = exactL1
        )
        assertEquals(BaseConstants.MAX_TOTAL_FEE_WEI, atCeiling.feeCeilingWei)
        assertFalse(atCeiling.exceedsMaxTotalFee)

        val oneWeiOver = atCeiling.copy(l1FeeCeilingWei = exactL1.add(BigInteger.ONE), l1FeeEstimateWei = exactL1)
        assertEquals(BaseConstants.MAX_TOTAL_FEE_WEI.add(BigInteger.ONE), oneWeiOver.feeCeilingWei)
        assertTrue(oneWeiOver.exceedsMaxTotalFee)
    }

    @Test
    fun ethReserveUsesTwiceUsdcCeilingWithMinFloor() {
        val floor = BaseConstants.MIN_ETH_RESERVE_WEI
        assertEquals(floor, BaseFeeModel.ethFeeReserveWei(BigInteger.ZERO))
        assertEquals(floor, BaseFeeModel.ethFeeReserveWei(BigInteger.valueOf(5_000_000_000_000L)))
        assertEquals(floor, BaseFeeModel.ethFeeReserveWei(BigInteger.valueOf(10_000_000_000_000L)))
        assertEquals(
            BigInteger.valueOf(20_000_000_000_002L),
            BaseFeeModel.ethFeeReserveWei(BigInteger.valueOf(10_000_000_000_001L))
        )
        assertEquals(
            BigInteger.valueOf(60_000_000_000_000L),
            BaseFeeModel.ethFeeReserveWei(BigInteger.valueOf(30_000_000_000_000L))
        )
    }

    @Test
    fun lowEthWarningTriggersBelowThreeUsdcTransfersAndClearsAtExactThreshold() {
        val usdcCeiling = BigInteger.valueOf(12_000_000_000_000L)
        val threshold = BigInteger.valueOf(36_000_000_000_000L)

        assertEquals(threshold, BaseFeeModel.lowEthWarningThresholdWei(usdcCeiling))
        assertTrue(BaseFeeModel.isLowEthWarning(BigInteger.ZERO, usdcCeiling))
        assertTrue(BaseFeeModel.isLowEthWarning(threshold.subtract(BigInteger.ONE), usdcCeiling))
        assertFalse(BaseFeeModel.isLowEthWarning(threshold, usdcCeiling))
        assertFalse(BaseFeeModel.isLowEthWarning(threshold.add(BigInteger.ONE), usdcCeiling))
    }

    @Test
    fun maxSendComputesEthMinusFeeMinusReserveAndWholeUsdcBalance() {
        val ethQuote = BaseFeeQuote(
            baseFeePerGas = BigInteger.valueOf(1_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
            maxFeePerGas = BigInteger.valueOf(3_000_000L),
            gasLimit = BigInteger.valueOf(21_000L),
            l1FeeCeilingWei = BigInteger.valueOf(4_937_000_000_000L)
        )
        assertEquals(BigInteger.valueOf(5_000_000_000_000L), ethQuote.feeCeilingWei)

        val usdcQuote = BaseFeeQuote(
            baseFeePerGas = BigInteger.valueOf(1_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
            maxFeePerGas = BigInteger.valueOf(3_000_000L),
            gasLimit = BigInteger.valueOf(60_000L),
            l1FeeCeilingWei = BigInteger.valueOf(14_820_000_000_000L)
        )
        assertEquals(BigInteger.valueOf(15_000_000_000_000L), usdcQuote.feeCeilingWei)

        val ethBalance = AssetAmount(AssetId.ETH_BASE, BigInteger.valueOf(100_000_000_000_000L))
        val usdcBalance = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(5_500_000L))

        val ethMax = BaseFeeModel.maxSendAmount(
            asset = AssetId.ETH_BASE,
            ethBalance = ethBalance,
            usdcBalance = usdcBalance,
            sendFeeQuote = ethQuote,
            usdcFeeQuote = usdcQuote
        )
        assertEquals(AssetAmount(AssetId.ETH_BASE, BigInteger.valueOf(65_000_000_000_000L)), ethMax)

        assertEquals(
            BigInteger.ZERO,
            BaseFeeModel.maxEthSendWei(
                ethBalanceWei = BigInteger.valueOf(35_000_000_000_000L),
                ethFeeCeilingWei = ethQuote.feeCeilingWei,
                usdcFeeCeilingWei = usdcQuote.feeCeilingWei
            )
        )
        assertEquals(
            BigInteger.ZERO,
            BaseFeeModel.maxEthSendWei(
                ethBalanceWei = BigInteger.valueOf(1_000_000_000_000L),
                ethFeeCeilingWei = ethQuote.feeCeilingWei,
                usdcFeeCeilingWei = usdcQuote.feeCeilingWei
            )
        )

        val usdcMax = BaseFeeModel.maxSendAmount(
            asset = AssetId.USDC_BASE,
            ethBalance = AssetAmount.zero(AssetId.ETH_BASE),
            usdcBalance = usdcBalance,
            sendFeeQuote = usdcQuote
        )
        assertEquals(usdcBalance, usdcMax)
    }

    @Test
    fun unitMixingThrowsAcrossFeeModelHelpers() {
        val usdcQuote = BaseFeeQuote(
            baseFeePerGas = BigInteger.valueOf(1_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
            maxFeePerGas = BigInteger.valueOf(3_000_000L),
            gasLimit = BigInteger.valueOf(60_000L),
            l1FeeCeilingWei = BigInteger.valueOf(1_000_000_000_000L)
        )
        val ethAmt = AssetAmount(AssetId.ETH_BASE, BigInteger.valueOf(1_000_000_000_000_000L))
        val usdcAmt = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))
        val kasAmt = AssetAmount(AssetId.KAS, BigInteger.valueOf(100_000_000L))

        assertThrowsIllegalArgument {
            BaseFeeModel.maxSendAmount(AssetId.USDC_BASE, ethBalance = usdcAmt, usdcBalance = usdcAmt, sendFeeQuote = usdcQuote)
        }
        assertThrowsIllegalArgument {
            BaseFeeModel.maxSendAmount(AssetId.ETH_BASE, ethBalance = ethAmt, usdcBalance = ethAmt, sendFeeQuote = usdcQuote)
        }
        assertThrowsIllegalArgument {
            BaseFeeModel.maxSendAmount(AssetId.KAS, ethBalance = ethAmt, usdcBalance = usdcAmt, sendFeeQuote = usdcQuote)
        }
        assertThrowsIllegalArgument {
            BaseFeeModel.maxSendAmount(AssetId.ETH_BASE, ethBalance = kasAmt, usdcBalance = usdcAmt, sendFeeQuote = usdcQuote)
        }
        assertThrowsIllegalArgument {
            BaseFeeModel.isLowEthWarning(usdcAmt, usdcQuote)
        }
        assertThrowsIllegalArgument {
            BaseFeeModel.isLowEthWarning(kasAmt, usdcQuote)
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
