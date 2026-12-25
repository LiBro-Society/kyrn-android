package app.kyrn.shell

import app.kyrn.base.BaseConstants
import app.kyrn.base.BaseFeeModel
import app.kyrn.base.BaseFeeQuote
import app.kyrn.base.BasePaymentRecord
import app.kyrn.base.BasePaymentStatus
import app.kyrn.base.BaseSendAmountInput
import app.kyrn.base.BaseSendBlockReason
import app.kyrn.base.BaseSendFailureReason
import app.kyrn.base.BaseSendKind
import app.kyrn.base.BaseSendOutcome
import app.kyrn.base.BaseWalletEngine
import app.kyrn.base.BaseWalletSnapshot
import app.kyrn.base.PriceClient
import app.kyrn.base.PriceSnapshot
import app.kyrn.kaspa.core.KaspaWalletKey
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger

class BaseSendUiLogicTest {
    private companion object {
        const val OWN_ADDR = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val OTHER_ADDR = "0xF278cF59F82eDcf871d630F28EcC8056f25C1cdb"
        const val RECIPIENT = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        const val RECIPIENT_BAD_CHECKSUM = "0xD8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        const val NOW_MS = 2_000_000L
        const val FRESH_AT_MS = NOW_MS - 60_000L
        const val STALE_AT_MS = NOW_MS - PriceClient.FRESH_TTL_MS
    }

    private fun eth(wei: Long) = AssetAmount(AssetId.ETH_BASE, BigInteger.valueOf(wei))
    private fun usdc(units: Long) = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(units))

    private fun freshPrices(ethUsd: String = "3000"): PriceSnapshot = PriceSnapshot(
        kasUsd = BigDecimal("0.028"),
        ethUsd = BigDecimal(ethUsd),
        kasUpdatedAtMs = FRESH_AT_MS,
        ethUpdatedAtMs = FRESH_AT_MS
    )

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

    private fun sampleSnapshot(
        ethWei: BigInteger = BigInteger("4200000000000000"),
        usdcUnits: BigInteger = BigInteger.valueOf(24_000_000L),
        pendingEthFeeWei: BigInteger = BigInteger.ZERO,
        pendingUsdcUnits: BigInteger = BigInteger.ZERO
    ) = BaseWalletSnapshot(
        address = OWN_ADDR,
        confirmedEthWei = ethWei,
        confirmedUsdcUnits = usdcUnits,
        pendingEthFeeWei = pendingEthFeeWei,
        pendingUsdcUnits = pendingUsdcUnits,
        balancesUpdatedAtMs = FRESH_AT_MS
    )

    private fun samplePaymentRecord() = BasePaymentRecord(
        txHash = "0x" + "ab".repeat(32),
        asset = AssetId.USDC_BASE,
        kind = BaseSendKind.SEND,
        nonce = BigInteger.ZERO,
        rawTxHex = "0x02f86b",
        fromAddr = OWN_ADDR,
        toAddr = RECIPIENT,
        amountUnits = BigInteger.valueOf(5_000_000L),
        gasLimit = BigInteger.valueOf(60_000L),
        maxFeePerGas = BigInteger.valueOf(11_000_000L),
        maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
        l1FeeCeilingWei = BigInteger.valueOf(1_000_000_000_000L),
        maxFeeWei = BigInteger.valueOf(1_660_000_000_000L),
        status = BasePaymentStatus.PENDING,
        createdAtMs = NOW_MS - 10_000L,
        updatedAtMs = NOW_MS - 10_000L
    )

    @Test
    fun recipientValidationTableCoversValidInvalidZeroContractOwnAndWhitespace() {
        assertEquals(BaseRecipientValidation.Empty, BaseSendUiLogic.validateBaseRecipient("", OWN_ADDR))
        assertEquals(BaseRecipientValidation.Empty, BaseSendUiLogic.validateBaseRecipient("   \t\n ", OWN_ADDR))
        assertNull(BaseSendUiLogic.validateBaseRecipient("", OWN_ADDR).errorMessage)

        val lower = RECIPIENT.lowercase()
        val upper = "0x" + RECIPIENT.drop(2).uppercase()
        for (input in listOf(lower, upper, RECIPIENT, "  $lower \n", "\t$RECIPIENT  ")) {
            assertEquals(
                "Expected valid checksummed address for '$input'",
                BaseRecipientValidation.Ok(RECIPIENT),
                BaseSendUiLogic.validateBaseRecipient(input, OWN_ADDR)
            )
        }

        val badInputs = listOf(
            RECIPIENT_BAD_CHECKSUM,
            "0x1234",
            RECIPIENT + "00",
            "0x" + "g".repeat(40),
            RECIPIENT.drop(2),
            "0X" + RECIPIENT.drop(2).uppercase(),
            "kaspa:qrx7w3n0ze5k8h2v6l4c9tq3pd0mxa7y2cg9fd2m4",
            "not-an-address"
        )
        for (bad in badInputs) {
            assertEquals(
                "Expected invalid Base address for '$bad'",
                BaseRecipientValidation.Invalid(BaseSendUiLogic.INVALID_RECIPIENT_MESSAGE),
                BaseSendUiLogic.validateBaseRecipient(bad, OWN_ADDR)
            )
        }

        for (zero in listOf(BaseConstants.ZERO_ADDRESS, "  ${BaseConstants.ZERO_ADDRESS}  ")) {
            assertEquals(
                BaseRecipientValidation.Invalid(BaseSendUiLogic.ZERO_ADDRESS_MESSAGE),
                BaseSendUiLogic.validateBaseRecipient(zero, OWN_ADDR)
            )
        }

        val usdcCases = listOf(
            BaseConstants.USDC_CONTRACT,
            BaseConstants.USDC_CONTRACT.lowercase(),
            "0x" + BaseConstants.USDC_CONTRACT.drop(2).uppercase(),
            "  ${BaseConstants.USDC_CONTRACT.lowercase()}  "
        )
        for (usdcAddr in usdcCases) {
            assertEquals(
                "Expected USDC contract refusal for '$usdcAddr'",
                BaseRecipientValidation.Invalid(BaseSendUiLogic.USDC_CONTRACT_MESSAGE),
                BaseSendUiLogic.validateBaseRecipient(usdcAddr, OWN_ADDR)
            )
        }

        val ownCases = listOf(
            OWN_ADDR,
            OWN_ADDR.lowercase(),
            "0x" + OWN_ADDR.drop(2).uppercase(),
            "  $OWN_ADDR  "
        )
        for (own in ownCases) {
            assertEquals(
                "Expected own address refusal for '$own'",
                BaseRecipientValidation.Invalid(BaseSendUiLogic.OWN_ADDRESS_MESSAGE),
                BaseSendUiLogic.validateBaseRecipient(own, OWN_ADDR.lowercase())
            )
        }

        assertEquals(
            BaseRecipientValidation.Ok(OWN_ADDR),
            BaseSendUiLogic.validateBaseRecipient(OWN_ADDR, ownAddress = null)
        )
    }

    @Test
    fun parseScannedBaseHandlesPlainAndEip681AndRejectsOtherSchemes() {
        val lower = RECIPIENT.lowercase()
        val upper = "0x" + RECIPIENT.drop(2).uppercase()

        assertEquals(RECIPIENT, BaseSendUiLogic.parseScannedBase(RECIPIENT))
        assertEquals(RECIPIENT, BaseSendUiLogic.parseScannedBase("  $lower  "))
        assertEquals(RECIPIENT, BaseSendUiLogic.parseScannedBase(upper))
        assertEquals(RECIPIENT, BaseSendUiLogic.parseScannedBase("ethereum:$RECIPIENT"))
        assertEquals(RECIPIENT, BaseSendUiLogic.parseScannedBase("ETHEREUM:$lower"))
        assertEquals(RECIPIENT, BaseSendUiLogic.parseScannedBase("ethereum:$RECIPIENT@8453"))
        assertEquals(RECIPIENT, BaseSendUiLogic.parseScannedBase("ethereum:$RECIPIENT?value=1e18"))
        assertEquals(RECIPIENT, BaseSendUiLogic.parseScannedBase("ethereum:$RECIPIENT@8453?value=1e18&gas=21000"))

        assertEquals(
            RECIPIENT,
            BaseSendUiLogic.parseScannedBase("ethereum:$RECIPIENT/transfer?address=$OTHER_ADDR&uint256=1000000")
        )
        assertEquals(
            BaseConstants.USDC_CONTRACT,
            BaseSendUiLogic.parseScannedBase(
                "ethereum:${BaseConstants.USDC_CONTRACT}@8453/transfer?address=$OTHER_ADDR&uint256=1000000"
            )
        )

        val kasAddr = requireNotNull(KaspaWalletKey.fromWalletSeedHex("11".repeat(32))).address
        assertNull(BaseSendUiLogic.parseScannedBase("bitcoin:bc1qxy2kgdygjrsqtzq2n0yrf2493p83kkfjhx0wlh"))
        assertNull(BaseSendUiLogic.parseScannedBase("kaspa:$kasAddr"))
        assertNull(BaseSendUiLogic.parseScannedBase(kasAddr))
        assertNull(BaseSendUiLogic.parseScannedBase("ethereum:$RECIPIENT_BAD_CHECKSUM"))
        assertNull(BaseSendUiLogic.parseScannedBase("ethereum://$RECIPIENT"))
        assertNull(BaseSendUiLogic.parseScannedBase("ethereum:"))
        assertNull(BaseSendUiLogic.parseScannedBase("https://basescan.org/address/$RECIPIENT"))
        assertNull(BaseSendUiLogic.parseScannedBase(""))
        assertNull(BaseSendUiLogic.parseScannedBase("   "))
    }

    @Test
    fun evaluateScreenStateDisablesReviewAndMapsEveryBlockReason() {
        val normalUsdcQuote = quoteWithExactCeiling(AssetId.USDC_BASE, 10_000_000_000_000L)
        val overLimitQuote = quoteWithExactCeiling(
            AssetId.USDC_BASE,
            BaseConstants.MAX_TOTAL_FEE_WEI.toLong() + 1L
        )
        val prices = freshPrices(ethUsd = "3000")
        val snap = sampleSnapshot()

        val noQuote = BaseSendUiLogic.evaluateScreenState(
            asset = AssetId.USDC_BASE,
            toText = RECIPIENT,
            ownAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Typed("10"),
            snapshot = snap,
            feeQuote = null,
            prices = prices,
            usdcReferenceQuote = normalUsdcQuote,
            nowMs = NOW_MS
        )
        assertEquals(BaseSendBlockReason.NO_FEE_QUOTE, noQuote.evaluation.blockReason)
        assertFalse(noQuote.uiState.reviewEnabled)
        assertEquals(BaseSendUiLogic.BLOCK_CHECKING_FEE, noQuote.uiState.blockText)
        assertFalse(noQuote.uiState.blockIsError)
        assertEquals("Checking\u2026", noQuote.uiState.networkFeeText)

        val failedQuote = BaseSendUiLogic.evaluateScreenState(
            asset = AssetId.USDC_BASE,
            toText = RECIPIENT,
            ownAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Typed("10"),
            snapshot = snap,
            feeQuote = null,
            prices = prices,
            usdcReferenceQuote = normalUsdcQuote,
            nowMs = NOW_MS,
            feeQuoteFailed = true
        )
        assertFalse(failedQuote.uiState.reviewEnabled)
        assertEquals(BaseSendUiLogic.QUOTE_ERROR_MESSAGE, failedQuote.uiState.blockText)
        assertTrue(failedQuote.uiState.blockIsError)
        assertEquals("Unavailable", failedQuote.uiState.networkFeeText)

        val highFee = BaseSendUiLogic.evaluateScreenState(
            asset = AssetId.USDC_BASE,
            toText = RECIPIENT,
            ownAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Typed("10"),
            snapshot = snap,
            feeQuote = overLimitQuote,
            prices = prices,
            usdcReferenceQuote = overLimitQuote,
            nowMs = NOW_MS
        )
        assertEquals(BaseSendBlockReason.FEES_TOO_HIGH, highFee.evaluation.blockReason)
        assertFalse(highFee.uiState.reviewEnabled)
        assertEquals(BaseConstants.FEES_TOO_HIGH_MESSAGE, highFee.uiState.blockText)
        assertTrue(highFee.uiState.blockIsError)
        assertTrue(highFee.uiState.blockIsHighFee)

        val noEth = BaseSendUiLogic.evaluateScreenState(
            asset = AssetId.USDC_BASE,
            toText = RECIPIENT,
            ownAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Typed("10"),
            snapshot = sampleSnapshot(ethWei = BigInteger.ZERO),
            feeQuote = normalUsdcQuote,
            prices = prices,
            usdcReferenceQuote = normalUsdcQuote,
            nowMs = NOW_MS
        )
        assertEquals(BaseSendBlockReason.INSUFFICIENT_ETH_FOR_FEE, noEth.evaluation.blockReason)
        assertFalse(noEth.uiState.reviewEnabled)
        assertEquals(BaseSendUiLogic.BLOCK_INSUFFICIENT_ETH_FOR_FEE, noEth.uiState.blockText)
        assertTrue(noEth.uiState.lowEthWarning)
        assertTrue(noEth.uiState.showHowToGetEth)
        assertEquals(
            "Not enough for another USDC payment. Base fees are paid in ETH.",
            noEth.uiState.lowEthBody
        )

        val overBalance = BaseSendUiLogic.evaluateScreenState(
            asset = AssetId.USDC_BASE,
            toText = RECIPIENT,
            ownAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Typed("50"),
            snapshot = snap,
            feeQuote = normalUsdcQuote,
            prices = prices,
            usdcReferenceQuote = normalUsdcQuote,
            nowMs = NOW_MS
        )
        assertEquals(BaseSendBlockReason.INSUFFICIENT_BALANCE, overBalance.evaluation.blockReason)
        assertFalse(overBalance.uiState.reviewEnabled)
        assertEquals(BaseSendUiLogic.BLOCK_INSUFFICIENT_BALANCE, overBalance.uiState.blockText)

        val zeroTyped = BaseSendUiLogic.evaluateScreenState(
            asset = AssetId.USDC_BASE,
            toText = RECIPIENT,
            ownAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Typed("0"),
            snapshot = snap,
            feeQuote = normalUsdcQuote,
            prices = prices,
            usdcReferenceQuote = normalUsdcQuote,
            nowMs = NOW_MS
        )
        assertEquals(BaseSendBlockReason.AMOUNT_TOO_SMALL, zeroTyped.evaluation.blockReason)
        assertFalse(zeroTyped.uiState.reviewEnabled)
        assertEquals(BaseSendUiLogic.BLOCK_AMOUNT_TOO_SMALL, zeroTyped.uiState.blockText)

        val blankTyped = BaseSendUiLogic.evaluateScreenState(
            asset = AssetId.USDC_BASE,
            toText = RECIPIENT,
            ownAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Typed(""),
            snapshot = snap,
            feeQuote = normalUsdcQuote,
            prices = prices,
            usdcReferenceQuote = normalUsdcQuote,
            nowMs = NOW_MS
        )
        assertEquals(BaseSendBlockReason.AMOUNT_TOO_SMALL, blankTyped.evaluation.blockReason)
        assertFalse(blankTyped.uiState.reviewEnabled)
        assertNull(blankTyped.uiState.blockText)
        assertEquals(BaseSendUiLogic.BLOCK_AMOUNT_TOO_SMALL, BaseSendUiLogic.blockText(blankTyped.evaluation))

        val ready = BaseSendUiLogic.evaluateScreenState(
            asset = AssetId.USDC_BASE,
            toText = RECIPIENT,
            ownAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Typed("10"),
            snapshot = snap,
            feeQuote = normalUsdcQuote,
            prices = prices,
            usdcReferenceQuote = normalUsdcQuote,
            nowMs = NOW_MS
        )
        assertNull(ready.evaluation.blockReason)
        assertTrue(ready.uiState.reviewEnabled)
        assertNull(ready.uiState.blockText)
        assertEquals("\$10.00 \u00B7 you have 24.00 USDC", ready.uiState.amountSubline)
        assertEquals("about \$0.03", ready.uiState.networkFeeText)
        assertEquals("0.0042 ETH \u00B7 \$12.60", ready.uiState.ethForFeesText)

        val badRecipient = BaseSendUiLogic.evaluateScreenState(
            asset = AssetId.USDC_BASE,
            toText = BaseConstants.USDC_CONTRACT,
            ownAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Typed("10"),
            snapshot = snap,
            feeQuote = normalUsdcQuote,
            prices = prices,
            usdcReferenceQuote = normalUsdcQuote,
            nowMs = NOW_MS
        )
        assertTrue(badRecipient.evaluation.canSend)
        assertFalse(badRecipient.uiState.reviewEnabled)
        assertEquals(BaseSendUiLogic.USDC_CONTRACT_MESSAGE, badRecipient.uiState.recipientError)

        val noPrices = BaseSendUiLogic.evaluateScreenState(
            asset = AssetId.USDC_BASE,
            toText = RECIPIENT,
            ownAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Typed("10"),
            snapshot = snap,
            feeQuote = normalUsdcQuote,
            prices = null,
            usdcReferenceQuote = normalUsdcQuote,
            nowMs = NOW_MS
        )
        assertTrue(noPrices.uiState.reviewEnabled)
        assertEquals("you have 24.00 USDC", noPrices.uiState.amountSubline)
        assertEquals("about 0.00001 ETH", noPrices.uiState.networkFeeText)
        assertEquals("0.0042 ETH", noPrices.uiState.ethForFeesText)
    }

    @Test
    fun maxSendLeavesReserveForEthAndSendsAllAvailableUsdc() {
        val ethQuote = quoteWithExactCeiling(AssetId.ETH_BASE, 5_000_000_000_000L)

        val lowUsdcRef = quoteWithExactCeiling(AssetId.USDC_BASE, 5_000_000_000_000L)
        val snapEth = sampleSnapshot(ethWei = BigInteger.valueOf(100_000_000_000_000L))
        val ethMaxFloor = BaseSendUiLogic.evaluateScreenState(
            asset = AssetId.ETH_BASE,
            toText = RECIPIENT,
            ownAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Max,
            snapshot = snapEth,
            feeQuote = ethQuote,
            prices = freshPrices(),
            usdcReferenceQuote = lowUsdcRef,
            nowMs = NOW_MS
        )
        val expectedFloorReserve = BaseFeeModel.ethFeeReserve(lowUsdcRef)
        assertEquals(eth(20_000_000_000_000L), expectedFloorReserve)
        assertEquals(eth(75_000_000_000_000L), ethMaxFloor.evaluation.amountToSend)
        assertEquals(expectedFloorReserve, ethMaxFloor.evaluation.ethReserve)
        assertEquals(expectedFloorReserve, ethMaxFloor.evaluation.remainingEthAfterSend)
        assertTrue(ethMaxFloor.uiState.reviewEnabled)
        assertTrue(ethMaxFloor.uiState.isMaxSelected)
        assertEquals("0.000075", ethMaxFloor.uiState.amountText)

        val highUsdcRef = quoteWithExactCeiling(AssetId.USDC_BASE, 15_000_000_000_000L)
        val ethMaxDynamic = BaseSendUiLogic.evaluateScreenState(
            asset = AssetId.ETH_BASE,
            toText = RECIPIENT,
            ownAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Max,
            snapshot = snapEth,
            feeQuote = ethQuote,
            prices = freshPrices(),
            usdcReferenceQuote = highUsdcRef,
            nowMs = NOW_MS
        )
        val expectedDynamicReserve = BaseFeeModel.ethFeeReserve(highUsdcRef)
        assertEquals(eth(30_000_000_000_000L), expectedDynamicReserve)
        assertEquals(eth(65_000_000_000_000L), ethMaxDynamic.evaluation.amountToSend)
        assertEquals(expectedDynamicReserve, ethMaxDynamic.evaluation.remainingEthAfterSend)
        assertTrue(ethMaxDynamic.uiState.reviewEnabled)

        val usdcQuote = quoteWithExactCeiling(AssetId.USDC_BASE, 10_000_000_000_000L)
        val snapUsdc = sampleSnapshot(
            usdcUnits = BigInteger.valueOf(26_543_210L),
            pendingUsdcUnits = BigInteger.valueOf(1_000_000L)
        )
        val usdcMax = BaseSendUiLogic.evaluateScreenState(
            asset = AssetId.USDC_BASE,
            toText = RECIPIENT,
            ownAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Max,
            snapshot = snapUsdc,
            feeQuote = usdcQuote,
            prices = freshPrices(),
            usdcReferenceQuote = usdcQuote,
            nowMs = NOW_MS
        )
        assertEquals(snapUsdc.availableUsdc, usdcMax.evaluation.amountToSend)
        assertEquals(usdc(25_543_210L), usdcMax.evaluation.amountToSend)
        assertTrue(usdcMax.uiState.reviewEnabled)
        assertTrue(usdcMax.uiState.isMaxSelected)
        assertEquals("25.54321", usdcMax.uiState.amountText)
    }

    @Test
    fun reviewRequoteUpdatesFeeCeilingEthTotalAndBlocksFeesTooHigh() {
        val snap = sampleSnapshot(ethWei = BigInteger("5000000000000000"))
        val prices = freshPrices(ethUsd = "2500")
        val usdcRef = quoteWithExactCeiling(AssetId.USDC_BASE, 10_000_000_000_000L)
        val quoteLow = quoteWithExactCeiling(AssetId.ETH_BASE, 4_000_000_000_000L)
        val quoteHigh = quoteWithExactCeiling(AssetId.ETH_BASE, 10_000_000_000_000L)
        val quoteOverLimit = quoteWithExactCeiling(
            AssetId.ETH_BASE,
            BaseConstants.MAX_TOTAL_FEE_WEI.toLong() + 1L
        )
        val initialAmount = eth(1_000_000_000_000_000L)

        val quoting = BaseSendUiLogic.buildReviewState(
            asset = AssetId.ETH_BASE,
            recipientAddress = RECIPIENT.lowercase(),
            amountInput = BaseSendAmountInput.Typed("0.001"),
            fallbackAmount = initialAmount,
            snapshot = snap,
            feeQuote = null,
            prices = prices,
            usdcReferenceQuote = usdcRef,
            nowMs = NOW_MS,
            quoting = true
        )
        assertFalse(quoting.uiState.confirmEnabled)
        assertTrue(quoting.uiState.quoting)
        assertNull(quoting.uiState.feeCeilingText)
        assertNull(quoting.uiState.totalText)
        assertEquals(RECIPIENT, quoting.uiState.recipientAddress)

        val first = BaseSendUiLogic.buildReviewState(
            asset = AssetId.ETH_BASE,
            recipientAddress = RECIPIENT,
            amountInput = BaseSendAmountInput.Typed("0.001"),
            fallbackAmount = initialAmount,
            snapshot = snap,
            feeQuote = quoteLow,
            prices = prices,
            usdcReferenceQuote = usdcRef,
            nowMs = NOW_MS
        )
        assertTrue(first.uiState.confirmEnabled)
        assertEquals("ETH on Base", first.uiState.assetLabel)
        assertEquals("0.001 ETH", first.uiState.amountText)
        assertEquals("\$2.50", first.uiState.amountUsdText)
        assertEquals("0.000004 ETH \u00B7 \$0.01", first.uiState.feeCeilingText)
        assertEquals("0.001004 ETH \u00B7 \$2.51", first.uiState.totalText)
        assertNull(first.uiState.blockText)

        val second = BaseSendUiLogic.buildReviewState(
            asset = AssetId.ETH_BASE,
            recipientAddress = RECIPIENT,
            amountInput = BaseSendAmountInput.Typed("0.001"),
            fallbackAmount = initialAmount,
            snapshot = snap,
            feeQuote = quoteHigh,
            prices = prices,
            usdcReferenceQuote = usdcRef,
            nowMs = NOW_MS
        )
        assertTrue(second.uiState.confirmEnabled)
        assertEquals("0.00001 ETH \u00B7 \$0.03", second.uiState.feeCeilingText)
        assertEquals("0.00101 ETH \u00B7 \$2.53", second.uiState.totalText)
        assertNotEquals(first.uiState.feeCeilingText, second.uiState.feeCeilingText)
        assertNotEquals(first.uiState.totalText, second.uiState.totalText)

        val blocked = BaseSendUiLogic.buildReviewState(
            asset = AssetId.ETH_BASE,
            recipientAddress = RECIPIENT,
            amountInput = BaseSendAmountInput.Typed("0.001"),
            fallbackAmount = initialAmount,
            snapshot = snap,
            feeQuote = quoteOverLimit,
            prices = prices,
            usdcReferenceQuote = usdcRef,
            nowMs = NOW_MS
        )
        assertFalse(blocked.uiState.confirmEnabled)
        assertEquals(BaseConstants.FEES_TOO_HIGH_MESSAGE, blocked.uiState.blockText)
        assertTrue(blocked.uiState.canRetryQuote)

        val usdcReview = BaseSendUiLogic.buildReviewState(
            asset = AssetId.USDC_BASE,
            recipientAddress = RECIPIENT,
            amountInput = BaseSendAmountInput.Typed("10"),
            fallbackAmount = usdc(10_000_000L),
            snapshot = snap,
            feeQuote = usdcRef,
            prices = prices,
            usdcReferenceQuote = usdcRef,
            nowMs = NOW_MS
        )
        assertTrue(usdcReview.uiState.confirmEnabled)
        assertEquals("USDC on Base", usdcReview.uiState.assetLabel)
        assertEquals("10.00 USDC", usdcReview.uiState.amountText)
        assertEquals("\$10.00", usdcReview.uiState.amountUsdText)
        assertNull(usdcReview.uiState.totalText)

        val stalePrices = PriceSnapshot(
            kasUsd = BigDecimal("0.028"),
            ethUsd = BigDecimal("2500"),
            kasUpdatedAtMs = STALE_AT_MS,
            ethUpdatedAtMs = STALE_AT_MS
        )
        val staleEthReview = BaseSendUiLogic.buildReviewState(
            asset = AssetId.ETH_BASE,
            recipientAddress = RECIPIENT,
            amountInput = BaseSendAmountInput.Typed("0.001"),
            fallbackAmount = initialAmount,
            snapshot = snap,
            feeQuote = quoteLow,
            prices = stalePrices,
            usdcReferenceQuote = usdcRef,
            nowMs = NOW_MS
        )
        assertTrue(staleEthReview.uiState.confirmEnabled)
        assertNull(staleEthReview.uiState.amountUsdText)
        assertEquals("0.001004 ETH", staleEthReview.uiState.totalText)

        val terminal = BaseSendUiLogic.buildReviewState(
            asset = AssetId.USDC_BASE,
            recipientAddress = RECIPIENT,
            amountInput = BaseSendAmountInput.Typed("10"),
            fallbackAmount = usdc(10_000_000L),
            snapshot = snap,
            feeQuote = usdcRef,
            prices = prices,
            usdcReferenceQuote = usdcRef,
            nowMs = NOW_MS,
            failureText = BaseWalletEngine.PREVIOUS_PAYMENT_PENDING_MESSAGE,
            terminalFailure = true
        )
        assertFalse(terminal.uiState.confirmEnabled)
        assertFalse(terminal.uiState.canRetryQuote)
        assertTrue(terminal.uiState.terminalFailure)
    }

    @Test
    fun usdcPaymentsLeftHandlesZeroOneManyOverflowAndUnknownQuote() {
        val quote = quoteWithExactCeiling(AssetId.USDC_BASE, 10_000_000_000_000L)

        assertNull(BaseSendUiLogic.usdcPaymentsLeft(eth(50_000_000_000_000L), null))
        assertEquals("Base fees are paid in ETH.", BaseSendUiLogic.lowEthWarningBody(null))

        assertEquals(0, BaseSendUiLogic.usdcPaymentsLeft(AssetAmount.zero(AssetId.ETH_BASE), quote))
        assertEquals(0, BaseSendUiLogic.usdcPaymentsLeft(eth(9_999_999_999_999L), quote))
        assertEquals(
            "Not enough for another USDC payment. Base fees are paid in ETH.",
            BaseSendUiLogic.lowEthWarningBody(0)
        )

        assertEquals(1, BaseSendUiLogic.usdcPaymentsLeft(eth(10_000_000_000_000L), quote))
        assertEquals(1, BaseSendUiLogic.usdcPaymentsLeft(eth(19_999_999_999_999L), quote))
        assertEquals(
            "Enough for about 1 more USDC payment. Base fees are paid in ETH.",
            BaseSendUiLogic.lowEthWarningBody(1)
        )

        assertEquals(2, BaseSendUiLogic.usdcPaymentsLeft(eth(25_000_000_000_000L), quote))
        assertEquals(42, BaseSendUiLogic.usdcPaymentsLeft(eth(420_000_000_000_000L), quote))
        assertEquals(
            "Enough for about 2 more USDC payments. Base fees are paid in ETH.",
            BaseSendUiLogic.lowEthWarningBody(2)
        )

        val hugeEth = AssetAmount(AssetId.ETH_BASE, BigInteger("1000000000000000000000000"))
        assertEquals(Int.MAX_VALUE, BaseSendUiLogic.usdcPaymentsLeft(hugeEth, quote))
    }

    @Test
    fun sendOutcomeTextAndRetryPolicyCoverEveryReason() {
        val rec = samplePaymentRecord()
        assertEquals("Sent", BaseSendUiLogic.outcomeText(BaseSendOutcome.Confirmed(rec)))
        assertEquals("Sent. Waiting for the network.", BaseSendUiLogic.outcomeText(BaseSendOutcome.Pending(rec)))
        assertEquals(
            "Checking on Base",
            BaseSendUiLogic.outcomeText(BaseSendOutcome.Checking(rec, "Checking on Base"))
        )
        assertEquals(
            BaseWalletEngine.SENDING_CHECKING_MESSAGE,
            BaseSendUiLogic.outcomeText(BaseSendOutcome.Checking(rec, "   "))
        )
        assertEquals(
            BaseConstants.FEES_TOO_HIGH_MESSAGE,
            BaseSendUiLogic.outcomeText(BaseSendOutcome.Failed(BaseSendFailureReason.FEES_TOO_HIGH, ""))
        )

        val retryable = setOf(
            BaseSendFailureReason.FEE_QUOTE_UNAVAILABLE,
            BaseSendFailureReason.RPC_UNAVAILABLE,
            BaseSendFailureReason.FEES_TOO_HIGH,
            BaseSendFailureReason.INSUFFICIENT_BALANCE,
            BaseSendFailureReason.INSUFFICIENT_ETH_FOR_FEE
        )
        for (reason in BaseSendFailureReason.entries) {
            assertEquals(
                "Unexpected retry policy for $reason",
                reason in retryable,
                BaseSendUiLogic.canRetryAfterFailure(reason)
            )
            assertTrue(
                "Expected non-blank outcome text for $reason",
                BaseSendUiLogic.outcomeText(BaseSendOutcome.Failed(reason, "")).isNotBlank()
            )
        }
    }

    @Test
    fun assetSwitchRetentionSanitizationAndQuoteRequest() {
        val kasAddr = requireNotNull(KaspaWalletKey.fromWalletSeedHex("22".repeat(32))).address

        assertEquals(RECIPIENT, BaseSendUiLogic.toTextAfterAssetSwitch(RECIPIENT, AssetId.ETH_BASE, OWN_ADDR))
        assertEquals("", BaseSendUiLogic.toTextAfterAssetSwitch(OWN_ADDR, AssetId.ETH_BASE, OWN_ADDR))
        assertEquals("", BaseSendUiLogic.toTextAfterAssetSwitch(kasAddr, AssetId.USDC_BASE, OWN_ADDR))
        assertEquals("", BaseSendUiLogic.toTextAfterAssetSwitch("0x123", AssetId.USDC_BASE, OWN_ADDR))

        assertEquals(kasAddr, BaseSendUiLogic.toTextAfterAssetSwitch(kasAddr, AssetId.KAS, OWN_ADDR))
        assertEquals("", BaseSendUiLogic.toTextAfterAssetSwitch(RECIPIENT, AssetId.KAS, OWN_ADDR))

        assertEquals("12.345678", BaseSendUiLogic.sanitizeAmountInput("12,34567899", AssetId.USDC_BASE))
        assertEquals("0.123456789012345678", BaseSendUiLogic.sanitizeAmountInput("0.123456789012345678999", AssetId.ETH_BASE))
        assertEquals("10.59", BaseSendUiLogic.sanitizeAmountInput("abc10.5.9xyz", AssetId.USDC_BASE))

        val snap = sampleSnapshot(usdcUnits = BigInteger.valueOf(24_000_000L))
        val emptyReq = BaseSendUiLogic.quoteRequestForSend(
            asset = AssetId.USDC_BASE,
            toText = "",
            ownBaseAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Typed(""),
            snapshot = snap
        )
        assertNotNull(emptyReq)
        assertEquals(OWN_ADDR, emptyReq?.toAddress)
        assertEquals(BigInteger.ONE, emptyReq?.amountUnits)
        assertFalse(emptyReq?.exceedsAvailable == true)

        val validReq = BaseSendUiLogic.quoteRequestForSend(
            asset = AssetId.USDC_BASE,
            toText = RECIPIENT.lowercase(),
            ownBaseAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Typed("10"),
            snapshot = snap
        )
        assertEquals(RECIPIENT, validReq?.toAddress)
        assertEquals(BigInteger.valueOf(10_000_000L), validReq?.amountUnits)
        assertFalse(validReq?.exceedsAvailable == true)

        val overReq = BaseSendUiLogic.quoteRequestForSend(
            asset = AssetId.USDC_BASE,
            toText = RECIPIENT,
            ownBaseAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Typed("30"),
            snapshot = snap
        )
        assertTrue(overReq?.exceedsAvailable == true)

        val ethMaxReq = BaseSendUiLogic.quoteRequestForSend(
            asset = AssetId.ETH_BASE,
            toText = RECIPIENT,
            ownBaseAddress = OWN_ADDR,
            amountInput = BaseSendAmountInput.Max,
            snapshot = snap
        )
        assertEquals(BigInteger.ONE, ethMaxReq?.amountUnits)
    }
}
