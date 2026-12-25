package app.kyrn.shell

import app.kyrn.base.BaseCancelFeeQuote
import app.kyrn.base.BaseConstants
import app.kyrn.base.BaseFeeQuote
import app.kyrn.base.BaseHistoryDirection
import app.kyrn.base.BaseHistoryTransfer
import app.kyrn.base.BasePaymentRecord
import app.kyrn.base.BasePaymentStatus
import app.kyrn.base.BaseRpcUnavailableException
import app.kyrn.base.BaseSendFailureReason
import app.kyrn.base.BaseSendKind
import app.kyrn.base.BaseSendOutcome
import app.kyrn.base.BaseWalletSnapshot
import app.kyrn.base.PriceClient
import app.kyrn.base.PriceSnapshot
import app.kyrn.feed.FeedDatabase
import app.kyrn.kaspa.PaymentHistoryItem
import app.kyrn.kaspa.PaymentRecord
import app.kyrn.kaspa.PaymentStatus
import app.kyrn.kaspa.ReceivedPaymentRecord
import app.kyrn.kaspa.core.KaspaWalletKey
import app.kyrn.nostr.NostrKind
import app.kyrn.ui.screens.chat.PaymentState
import app.kyrn.ui.screens.wallet.ActivityStatusTone
import app.kyrn.ui.screens.wallet.BaseCancelQuoteState
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger

class BaseWalletUiLogicTest {
    private companion object {
        const val ADDR_A = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val ADDR_B = "0xF278cF59F82eDcf871d630F28EcC8056f25C1cdb"
        const val RECIPIENT = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        const val NOW_MS = 2_000_000L
        const val FRESH_AT_MS = NOW_MS - 60_000L
        const val STALE_AT_MS = NOW_MS - PriceClient.FRESH_TTL_MS
        const val RAW_TX = "0x02f86b"
        val GAS_LIMIT_USDC: BigInteger = BigInteger.valueOf(72_000L)
        val GAS_LIMIT_ETH: BigInteger = BigInteger.valueOf(21_000L)
        val MAX_FEE_GAS: BigInteger = BigInteger.valueOf(11_000_000L)
        val PRIORITY_GAS: BigInteger = BigInteger.valueOf(1_000_000L)
        val L1_CEILING: BigInteger = BigInteger.valueOf(1_000_000_000_000L)
    }

    private fun hash(byteHex: String): String = "0x" + byteHex.repeat(32)

    private fun freshPrices(
        kasUsd: String = "0.028",
        ethUsd: String = "3000"
    ): PriceSnapshot = PriceSnapshot(
        kasUsd = BigDecimal(kasUsd),
        ethUsd = BigDecimal(ethUsd),
        kasUpdatedAtMs = FRESH_AT_MS,
        ethUpdatedAtMs = FRESH_AT_MS
    )

    private fun referenceUsdcFeeQuote(feeCeilingWei: BigInteger): BaseFeeQuote {
        val gasLimit = BigInteger.valueOf(72_000L)
        val maxFeePerGas = BigInteger.valueOf(10_000_000L)
        val l1Ceiling = feeCeilingWei.subtract(gasLimit.multiply(maxFeePerGas)).max(BigInteger.ZERO)
        return BaseFeeQuote(
            baseFeePerGas = BigInteger.valueOf(4_500_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
            maxFeePerGas = maxFeePerGas,
            gasLimit = gasLimit,
            l1FeeCeilingWei = l1Ceiling
        )
    }

    private fun paymentRecord(
        txHash: String = hash("aa"),
        asset: AssetId = AssetId.USDC_BASE,
        kind: BaseSendKind = BaseSendKind.SEND,
        nonce: BigInteger = BigInteger.ZERO,
        fromAddr: String = ADDR_A,
        toAddr: String = RECIPIENT,
        amountUnits: BigInteger = BigInteger.valueOf(5_000_000L),
        gasLimit: BigInteger = if (asset == AssetId.USDC_BASE) GAS_LIMIT_USDC else GAS_LIMIT_ETH,
        maxFeePerGas: BigInteger = MAX_FEE_GAS,
        maxPriorityFeePerGas: BigInteger = PRIORITY_GAS,
        l1FeeCeilingWei: BigInteger = L1_CEILING,
        status: BasePaymentStatus = BasePaymentStatus.PENDING,
        replacedByTxHash: String? = null,
        feeSpent: Boolean = false,
        belowBaseFeeSinceMs: Long? = null,
        createdAtMs: Long = NOW_MS - 120_000L,
        updatedAtMs: Long = createdAtMs,
        everBroadcast: Boolean = true,
        cancelOfTxHash: String? = null
    ): BasePaymentRecord {
        val resolvedTo = if (kind == BaseSendKind.CANCEL) fromAddr else toAddr
        val resolvedAsset = if (kind == BaseSendKind.CANCEL) AssetId.ETH_BASE else asset
        val resolvedAmount = if (kind == BaseSendKind.CANCEL) BigInteger.ZERO else amountUnits
        val resolvedGasLimit = if (kind == BaseSendKind.CANCEL) GAS_LIMIT_ETH else gasLimit
        val maxFeeWei = resolvedGasLimit.multiply(maxFeePerGas).add(l1FeeCeilingWei)
        return BasePaymentRecord(
            txHash = txHash,
            asset = resolvedAsset,
            kind = kind,
            nonce = nonce,
            rawTxHex = RAW_TX,
            fromAddr = fromAddr,
            toAddr = resolvedTo,
            amountUnits = resolvedAmount,
            gasLimit = resolvedGasLimit,
            maxFeePerGas = maxFeePerGas,
            maxPriorityFeePerGas = maxPriorityFeePerGas,
            l1FeeCeilingWei = l1FeeCeilingWei,
            maxFeeWei = maxFeeWei,
            status = status,
            replacedByTxHash = replacedByTxHash,
            feeSpent = feeSpent,
            belowBaseFeeSinceMs = belowBaseFeeSinceMs,
            createdAtMs = createdAtMs,
            updatedAtMs = updatedAtMs,
            everBroadcast = everBroadcast,
            cancelOfTxHash = cancelOfTxHash
        )
    }

    @Test
    fun assetRowsOrderAndAvailableBalancesWithPendingAndFreshPrices() {
        val snapshot = BaseWalletSnapshot(
            address = ADDR_A,
            confirmedUsdcUnits = BigInteger.valueOf(26_000_000L),
            pendingUsdcUnits = BigInteger.valueOf(1_000_000L),
            confirmedEthWei = BigInteger("5400000000000000"),
            pendingEthPrincipalWei = BigInteger("400000000000000"),
            pendingEthFeeWei = BigInteger("100000000000000"),
            balancesUpdatedAtMs = FRESH_AT_MS
        )

        val rows = BaseWalletUiLogic.assetRows(
            kasBalanceSompi = 124_050_000_000L,
            base = snapshot,
            baseAvailable = true,
            prices = freshPrices(),
            nowMs = NOW_MS
        )

        assertEquals(listOf(AssetId.USDC_BASE, AssetId.KAS, AssetId.ETH_BASE), rows.map { it.asset })

        val usdc = rows[0]
        assertEquals("25.00 USDC", usdc.amountText)
        assertEquals("$25.00", usdc.usdText)
        assertEquals("1.00 pending", usdc.pendingText)
        assertFalse(usdc.unavailable)
        assertFalse(usdc.lowEthNote)

        val kas = rows[1]
        assertEquals("1240.50 \$KAS", kas.amountText)
        assertEquals("$34.73", kas.usdText)
        assertNull(kas.pendingText)
        assertFalse(kas.unavailable)
        assertFalse(kas.lowEthNote)

        val eth = rows[2]
        assertEquals("0.0049 ETH", eth.amountText)
        assertEquals("$14.70", eth.usdText)
        assertEquals("0.0005 pending", eth.pendingText)
        assertFalse(eth.unavailable)
        assertFalse(eth.lowEthNote)
    }

    @Test
    fun assetRowsShowsUnavailableNeverZeroWhenBaseNullOrUnavailable() {
        val nonNullBase = BaseWalletSnapshot(
            address = ADDR_A,
            confirmedUsdcUnits = BigInteger.valueOf(25_000_000L),
            confirmedEthWei = BigInteger("5000000000000000"),
            balancesUpdatedAtMs = FRESH_AT_MS
        )

        for ((base, available) in listOf(null to true, null to false, nonNullBase to false)) {
            val rows = BaseWalletUiLogic.assetRows(
                kasBalanceSompi = 500_000_000L,
                base = base,
                baseAvailable = available,
                prices = freshPrices(),
                nowMs = NOW_MS
            )
            assertEquals(3, rows.size)
            assertFalse(rows[1].unavailable)
            assertEquals("5.00 \$KAS", rows[1].amountText)

            for (idx in listOf(0, 2)) {
                assertTrue(rows[idx].unavailable)
                assertNull(rows[idx].amountText)
                assertNull(rows[idx].usdText)
                assertNull(rows[idx].pendingText)
                assertFalse(rows[idx].lowEthNote)
            }
        }
    }

    @Test
    fun assetRowsHidesUsdWhenPriceStaleOrMissingAndKeepsUsdcUsd() {
        val snapshot = BaseWalletSnapshot(
            address = ADDR_A,
            confirmedUsdcUnits = BigInteger.valueOf(25_000_000L),
            confirmedEthWei = BigInteger("5000000000000000"),
            balancesUpdatedAtMs = FRESH_AT_MS
        )
        val stalePrices = PriceSnapshot(
            kasUsd = BigDecimal("0.028"),
            ethUsd = BigDecimal("3000"),
            kasUpdatedAtMs = STALE_AT_MS,
            ethUpdatedAtMs = STALE_AT_MS
        )

        val rows = BaseWalletUiLogic.assetRows(
            kasBalanceSompi = 10_000_000_000L,
            base = snapshot,
            baseAvailable = true,
            prices = stalePrices,
            nowMs = NOW_MS
        )
        assertEquals("$25.00", rows[0].usdText)
        assertNull(rows[1].usdText)
        assertNull(rows[2].usdText)

        val futurePrices = PriceSnapshot(
            kasUsd = BigDecimal("0.028"),
            ethUsd = BigDecimal("3000"),
            kasUpdatedAtMs = NOW_MS + 1_000L,
            ethUpdatedAtMs = NOW_MS + 1_000L
        )
        val futureRows = BaseWalletUiLogic.assetRows(
            kasBalanceSompi = 10_000_000_000L,
            base = snapshot,
            baseAvailable = true,
            prices = futurePrices,
            nowMs = NOW_MS
        )
        assertEquals("$25.00", futureRows[0].usdText)
        assertNull(futureRows[1].usdText)
        assertNull(futureRows[2].usdText)
    }

    @Test
    fun assetRowsHidesPendingWhenZeroAndFormatsSubPrecisionPending() {
        val noPending = BaseWalletSnapshot(
            address = ADDR_A,
            confirmedUsdcUnits = BigInteger.valueOf(10_000_000L),
            confirmedEthWei = BigInteger("1000000000000000"),
            balancesUpdatedAtMs = FRESH_AT_MS
        )
        val rowsNoPending = BaseWalletUiLogic.assetRows(
            kasBalanceSompi = 0L,
            base = noPending,
            baseAvailable = true,
            prices = freshPrices(),
            nowMs = NOW_MS
        )
        assertNull(rowsNoPending[0].pendingText)
        assertNull(rowsNoPending[2].pendingText)

        val tinyPending = BaseWalletSnapshot(
            address = ADDR_A,
            confirmedUsdcUnits = BigInteger.valueOf(10_000_000L),
            pendingUsdcUnits = BigInteger.valueOf(500L),
            confirmedEthWei = BigInteger("1000000000000000"),
            pendingEthFeeWei = BigInteger.valueOf(100L),
            balancesUpdatedAtMs = FRESH_AT_MS
        )
        val rowsTinyPending = BaseWalletUiLogic.assetRows(
            kasBalanceSompi = 0L,
            base = tinyPending,
            baseAvailable = true,
            prices = freshPrices(),
            nowMs = NOW_MS
        )
        assertEquals("<0.01 pending", rowsTinyPending[0].pendingText)
        assertEquals("<0.000001 pending", rowsTinyPending[2].pendingText)
    }

    @Test
    fun balanceFormattingRoundsDownNeverUpAndFeeCeilingRoundsUp() {
        assertEquals("0.00", BaseWalletUiLogic.formatUsdcPlain(BigInteger.ZERO))
        assertEquals("0.00", BaseWalletUiLogic.formatUsdcPlain(BigInteger.valueOf(9_999L)))
        assertEquals("1.23", BaseWalletUiLogic.formatUsdcPlain(BigInteger.valueOf(1_239_999L)))
        assertEquals("25.00", BaseWalletUiLogic.formatUsdcPlain(BigInteger.valueOf(25_000_000L)))

        assertEquals("0", BaseWalletUiLogic.formatEthPlain(BigInteger.ZERO))
        assertEquals("0", BaseWalletUiLogic.formatEthPlain(BigInteger.valueOf(999_999_999_999L)))
        assertEquals("0.000001", BaseWalletUiLogic.formatEthPlain(BigInteger.valueOf(1_999_999_999_999L)))
        assertEquals("1.5", BaseWalletUiLogic.formatEthPlain(BigInteger("1500000000000000000")))
        assertEquals("10", BaseWalletUiLogic.formatEthPlain(BigInteger("10000000000000000000")))

        assertEquals("0", BaseWalletUiLogic.formatEthCeilingPlain(BigInteger.ZERO))
        assertEquals("0.000001", BaseWalletUiLogic.formatEthCeilingPlain(BigInteger.valueOf(731_000_000_000L)))
        assertEquals("0.000004", BaseWalletUiLogic.formatEthCeilingPlain(BigInteger.valueOf(4_000_000_000_000L)))
        assertEquals("0.000005", BaseWalletUiLogic.formatEthCeilingPlain(BigInteger.valueOf(4_000_000_000_001L)))

        val prices = freshPrices(ethUsd = "2500")
        assertEquals(
            "0.000004 ETH \u00B7 \$0.01",
            BaseWalletUiLogic.formatFeeCeiling(BigInteger.valueOf(4_000_000_000_000L), prices, NOW_MS)
        )
        assertEquals(
            "0.000001 ETH \u00B7 <\$0.01",
            BaseWalletUiLogic.formatFeeCeiling(BigInteger.valueOf(731_000_000_000L), prices, NOW_MS)
        )
        assertEquals(
            "0.000005 ETH",
            BaseWalletUiLogic.formatFeeCeiling(
                BigInteger.valueOf(4_000_000_000_001L),
                PriceSnapshot(),
                NOW_MS
            )
        )
    }

    @Test
    fun lowEthNoteOnlyWhenUsdcPositiveQuoteKnownAndBelowThreshold() {
        val feeQuote = referenceUsdcFeeQuote(BigInteger.valueOf(10_000_000_000_000L))
        val lowEthWithUsdc = BaseWalletSnapshot(
            address = ADDR_A,
            confirmedUsdcUnits = BigInteger.valueOf(5_000_000L),
            confirmedEthWei = BigInteger.valueOf(29_999_999_999_999L),
            balancesUpdatedAtMs = FRESH_AT_MS
        )
        val enoughEthWithUsdc = lowEthWithUsdc.copy(
            confirmedEthWei = BigInteger.valueOf(30_000_000_000_000L)
        )
        val lowEthZeroUsdc = lowEthWithUsdc.copy(confirmedUsdcUnits = BigInteger.ZERO)

        assertTrue(BaseWalletUiLogic.isLowEthForFees(lowEthWithUsdc, feeQuote))
        assertFalse(BaseWalletUiLogic.isLowEthForFees(enoughEthWithUsdc, feeQuote))
        assertFalse(BaseWalletUiLogic.isLowEthForFees(lowEthZeroUsdc, feeQuote))
        assertFalse(BaseWalletUiLogic.isLowEthForFees(lowEthWithUsdc, null))

        val rowsLow = BaseWalletUiLogic.assetRows(
            kasBalanceSompi = 0L,
            base = lowEthWithUsdc,
            baseAvailable = true,
            prices = freshPrices(),
            nowMs = NOW_MS,
            usdcReferenceFeeQuote = feeQuote
        )
        assertFalse(rowsLow[0].lowEthNote)
        assertFalse(rowsLow[1].lowEthNote)
        assertTrue(rowsLow[2].lowEthNote)
    }

    @Test
    fun totalUsdSumsFreshAvailableValuesAndHidesWhenAnyNonZeroAssetLacksFreshPrice() {
        val snapshot = BaseWalletSnapshot(
            address = ADDR_A,
            confirmedUsdcUnits = BigInteger.valueOf(26_000_000L),
            pendingUsdcUnits = BigInteger.valueOf(1_000_000L),
            confirmedEthWei = BigInteger("4900000000000000"),
            balancesUpdatedAtMs = FRESH_AT_MS
        )

        assertEquals(
            "$74.43",
            BaseWalletUiLogic.totalUsdText(
                kasBalanceSompi = 124_050_000_000L,
                kasLoaded = true,
                base = snapshot,
                baseAvailable = true,
                baseLoaded = true,
                prices = freshPrices(),
                nowMs = NOW_MS
            )
        )

        val staleEthPrices = PriceSnapshot(
            kasUsd = BigDecimal("0.028"),
            ethUsd = BigDecimal("3000"),
            kasUpdatedAtMs = FRESH_AT_MS,
            ethUpdatedAtMs = STALE_AT_MS
        )
        assertNull(
            BaseWalletUiLogic.totalUsdText(
                kasBalanceSompi = 124_050_000_000L,
                kasLoaded = true,
                base = snapshot,
                baseAvailable = true,
                baseLoaded = true,
                prices = staleEthPrices,
                nowMs = NOW_MS
            )
        )

        val pendingOnlyEth = BaseWalletSnapshot(
            address = ADDR_A,
            confirmedUsdcUnits = BigInteger.valueOf(25_000_000L),
            confirmedEthWei = BigInteger("1000000000000000"),
            pendingEthPrincipalWei = BigInteger("1000000000000000"),
            balancesUpdatedAtMs = FRESH_AT_MS
        )
        assertNull(
            BaseWalletUiLogic.totalUsdText(
                kasBalanceSompi = 0L,
                kasLoaded = true,
                base = pendingOnlyEth,
                baseAvailable = true,
                baseLoaded = true,
                prices = staleEthPrices,
                nowMs = NOW_MS
            )
        )

        val staleKasPrices = PriceSnapshot(
            kasUsd = BigDecimal("0.028"),
            ethUsd = BigDecimal("3000"),
            kasUpdatedAtMs = STALE_AT_MS,
            ethUpdatedAtMs = FRESH_AT_MS
        )
        assertNull(
            BaseWalletUiLogic.totalUsdText(
                kasBalanceSompi = 0L,
                kasPendingSompi = 100_000_000L,
                kasLoaded = true,
                base = snapshot,
                baseAvailable = true,
                baseLoaded = true,
                prices = staleKasPrices,
                nowMs = NOW_MS
            )
        )

        val usdcOnly = BaseWalletSnapshot(
            address = ADDR_A,
            confirmedUsdcUnits = BigInteger.valueOf(25_000_000L),
            balancesUpdatedAtMs = FRESH_AT_MS
        )
        assertEquals(
            "$25.00",
            BaseWalletUiLogic.totalUsdText(
                kasBalanceSompi = 0L,
                kasLoaded = true,
                base = usdcOnly,
                baseAvailable = true,
                baseLoaded = true,
                prices = PriceSnapshot(),
                nowMs = NOW_MS
            )
        )

        assertNull(
            BaseWalletUiLogic.totalUsdText(
                kasBalanceSompi = 100_000_000L,
                kasLoaded = true,
                base = snapshot,
                baseAvailable = false,
                baseLoaded = true,
                prices = freshPrices(),
                nowMs = NOW_MS
            )
        )
        assertNull(
            BaseWalletUiLogic.totalUsdText(
                kasBalanceSompi = 100_000_000L,
                kasLoaded = false,
                base = snapshot,
                baseAvailable = true,
                baseLoaded = true,
                prices = freshPrices(),
                nowMs = NOW_MS
            )
        )
        assertNull(
            BaseWalletUiLogic.totalUsdText(
                kasBalanceSompi = 100_000_000L,
                kasLoaded = true,
                base = snapshot,
                baseAvailable = true,
                baseLoaded = false,
                prices = freshPrices(),
                nowMs = NOW_MS
            )
        )
    }

    @Test
    fun baseActivityRowsHidesCancelRowsAndShowsCancelledAndMinedCancelFeeInDetail() {
        val origHash = hash("11")
        val cancelHash = hash("22")
        val original = paymentRecord(
            txHash = origHash,
            nonce = BigInteger.ONE,
            status = BasePaymentStatus.REPLACED,
            replacedByTxHash = cancelHash,
            createdAtMs = NOW_MS - 300_000L
        )
        val cancelMined = paymentRecord(
            txHash = cancelHash,
            kind = BaseSendKind.CANCEL,
            nonce = BigInteger.ONE,
            status = BasePaymentStatus.CONFIRMED,
            feeSpent = true,
            l1FeeCeilingWei = BigInteger.valueOf(2_000_000_000_000L),
            createdAtMs = NOW_MS - 100_000L,
            cancelOfTxHash = origHash
        )
        val payments = listOf(original, cancelMined)

        val rows = BaseWalletUiLogic.baseActivityRows(payments, NOW_MS)
        assertEquals(1, rows.size)
        assertEquals(origHash, rows[0].baseTxHash)
        assertEquals("Cancelled", rows[0].row.statusLabelOverride)
        assertEquals(ActivityStatusTone.MUTED, rows[0].row.statusTone)

        val detail = BaseWalletUiLogic.basePaymentDetailOf(
            record = original,
            allPayments = payments,
            currentBaseAddress = ADDR_A,
            prices = freshPrices(ethUsd = "3000"),
            nowMs = NOW_MS,
            sentTimeText = "Today 14:02"
        )
        assertEquals("Cancelled", detail.statusLabel)
        assertEquals("Confirmed", detail.cancelRowStatusLabel)
        assertNotNull(detail.cancelRowFeeCeilingText)
        assertFalse(detail.canCancel)

        val originalWon = paymentRecord(
            txHash = hash("33"),
            nonce = BigInteger.valueOf(2L),
            status = BasePaymentStatus.CONFIRMED,
            feeSpent = true,
            createdAtMs = NOW_MS - 200_000L
        )
        val cancelReplaced = paymentRecord(
            txHash = hash("44"),
            kind = BaseSendKind.CANCEL,
            nonce = BigInteger.valueOf(2L),
            status = BasePaymentStatus.REPLACED,
            replacedByTxHash = hash("33"),
            createdAtMs = NOW_MS - 150_000L,
            cancelOfTxHash = hash("33")
        )
        val wonDetail = BaseWalletUiLogic.basePaymentDetailOf(
            record = originalWon,
            allPayments = listOf(originalWon, cancelReplaced),
            currentBaseAddress = ADDR_A,
            prices = freshPrices(),
            nowMs = NOW_MS,
            sentTimeText = "Today 14:05"
        )
        assertEquals("Confirmed", wonDetail.statusLabel)
        assertNull(wonDetail.cancelRowStatusLabel)
        assertNull(wonDetail.cancelRowFeeCeilingText)
    }

    @Test
    fun baseActivityRowsCollapsesFeeBumpSiblingsMinedThenNewestOpenThenNewest() {
        val n1Mined = paymentRecord(
            txHash = hash("a1"),
            nonce = BigInteger.ONE,
            status = BasePaymentStatus.CONFIRMED,
            feeSpent = true,
            createdAtMs = NOW_MS - 500_000L
        )
        val n1BumpReplaced = paymentRecord(
            txHash = hash("a2"),
            nonce = BigInteger.ONE,
            status = BasePaymentStatus.REPLACED,
            replacedByTxHash = hash("a1"),
            createdAtMs = NOW_MS - 400_000L
        )

        val n2OldOpen = paymentRecord(
            txHash = hash("b1"),
            nonce = BigInteger.valueOf(2L),
            status = BasePaymentStatus.PENDING,
            createdAtMs = NOW_MS - 350_000L
        )
        val n2NewOpen = paymentRecord(
            txHash = hash("b2"),
            nonce = BigInteger.valueOf(2L),
            status = BasePaymentStatus.PENDING,
            createdAtMs = NOW_MS - 250_000L
        )
        val n2Dropped = paymentRecord(
            txHash = hash("b3"),
            nonce = BigInteger.valueOf(2L),
            status = BasePaymentStatus.DROPPED,
            createdAtMs = NOW_MS - 200_000L
        )

        val n3OldFailed = paymentRecord(
            txHash = hash("c1"),
            nonce = BigInteger.valueOf(3L),
            status = BasePaymentStatus.FAILED,
            createdAtMs = NOW_MS - 180_000L
        )
        val n3NewFailed = paymentRecord(
            txHash = hash("c2"),
            nonce = BigInteger.valueOf(3L),
            status = BasePaymentStatus.FAILED,
            createdAtMs = NOW_MS - 120_000L
        )

        val rows = BaseWalletUiLogic.baseActivityRows(
            payments = listOf(n1Mined, n1BumpReplaced, n2OldOpen, n2NewOpen, n2Dropped, n3OldFailed, n3NewFailed),
            nowMs = NOW_MS
        )
        assertEquals(3, rows.size)
        assertEquals(listOf(hash("c2"), hash("b2"), hash("a1")), rows.map { it.baseTxHash })
        assertEquals("Failed", rows[0].row.statusLabelOverride)
        assertEquals(ActivityStatusTone.DANGER, rows[0].row.statusTone)
        assertEquals("Pending", rows[1].row.statusLabelOverride)
        assertEquals("Confirmed", rows[2].row.statusLabelOverride)
        assertEquals(ActivityStatusTone.ACCENT, rows[2].row.statusTone)
    }

    @Test
    fun baseActivityRowsShowsNeedsEthToFinishOnlyWhenOpenAndBelowBaseFee() {
        val stuckOpen = paymentRecord(
            txHash = hash("d1"),
            nonce = BigInteger.ONE,
            status = BasePaymentStatus.PENDING,
            belowBaseFeeSinceMs = NOW_MS - 60_000L,
            createdAtMs = NOW_MS - 100_000L
        )
        val normalOpen = paymentRecord(
            txHash = hash("d2"),
            nonce = BigInteger.valueOf(2L),
            status = BasePaymentStatus.PENDING,
            belowBaseFeeSinceMs = null,
            createdAtMs = NOW_MS - 200_000L
        )
        val terminalWithFlag = paymentRecord(
            txHash = hash("d3"),
            nonce = BigInteger.valueOf(3L),
            status = BasePaymentStatus.CONFIRMED,
            feeSpent = true,
            belowBaseFeeSinceMs = NOW_MS - 60_000L,
            createdAtMs = NOW_MS - 300_000L
        )

        val rows = BaseWalletUiLogic.baseActivityRows(
            payments = listOf(stuckOpen, normalOpen, terminalWithFlag),
            nowMs = NOW_MS
        )
        assertEquals("Needs ETH to finish", rows[0].row.statusLabelOverride)
        assertEquals(ActivityStatusTone.WARN, rows[0].row.statusTone)
        assertEquals("Pending", rows[1].row.statusLabelOverride)
        assertEquals(ActivityStatusTone.NORMAL, rows[1].row.statusTone)
        assertEquals("Confirmed", rows[2].row.statusLabelOverride)
        assertEquals(ActivityStatusTone.ACCENT, rows[2].row.statusTone)

        assertTrue(BaseWalletUiLogic.isNeedsEthToFinish(stuckOpen))
        assertFalse(BaseWalletUiLogic.isNeedsEthToFinish(normalOpen))
        assertFalse(BaseWalletUiLogic.isNeedsEthToFinish(terminalWithFlag))
    }

    @Test
    fun baseActivityRowsFormatsTitlesByKindAndUsesMinusSignWithAsset() {
        val send = paymentRecord(
            txHash = hash("e1"),
            asset = AssetId.USDC_BASE,
            kind = BaseSendKind.SEND,
            nonce = BigInteger.ONE,
            amountUnits = BigInteger.valueOf(5_000_000L),
            createdAtMs = NOW_MS - 10_000L
        )
        val tipNamed = paymentRecord(
            txHash = hash("e2"),
            asset = AssetId.ETH_BASE,
            kind = BaseSendKind.TIP,
            nonce = BigInteger.valueOf(2L),
            amountUnits = BigInteger("5000000000000000"),
            createdAtMs = NOW_MS - 20_000L
        )
        val chatNamed = paymentRecord(
            txHash = hash("e3"),
            asset = AssetId.USDC_BASE,
            kind = BaseSendKind.CHAT_PAY,
            nonce = BigInteger.valueOf(3L),
            amountUnits = BigInteger.valueOf(12_500_000L),
            createdAtMs = NOW_MS - 30_000L
        )
        val tipUnnamed = paymentRecord(
            txHash = hash("e4"),
            asset = AssetId.USDC_BASE,
            kind = BaseSendKind.TIP,
            nonce = BigInteger.valueOf(4L),
            amountUnits = BigInteger.valueOf(1_000_000L),
            createdAtMs = NOW_MS - 40_000L
        )

        val rows = BaseWalletUiLogic.baseActivityRows(
            payments = listOf(send, tipNamed, chatNamed, tipUnnamed),
            nowMs = NOW_MS,
            peerNameFor = { rec ->
                when (rec.txHash) {
                    hash("e2") -> "Maya Lin"
                    hash("e3") -> "Jon Reyes"
                    else -> null
                }
            }
        )

        assertEquals("Sent to 0xd8dA\u20266045", rows[0].row.title)
        assertEquals("\u22125.00 USDC", rows[0].row.amountLabel)
        assertEquals(AssetId.USDC_BASE, rows[0].row.asset)

        assertEquals("Tip to Maya Lin", rows[1].row.title)
        assertEquals("\u22120.005 ETH", rows[1].row.amountLabel)
        assertEquals(AssetId.ETH_BASE, rows[1].row.asset)

        assertEquals("Paid Jon Reyes in chat", rows[2].row.title)
        assertEquals("\u221212.50 USDC", rows[2].row.amountLabel)
        assertEquals(AssetId.USDC_BASE, rows[2].row.asset)

        assertEquals("Tip to 0xd8dA\u20266045", rows[3].row.title)
    }

    @Test
    fun mergeHistorySortsNewestFirstAndPreservesAssetAndStability() {
        val kasAddrA = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
        val kasAddrB = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val kasOld = BaseWalletUiLogic.kasTimedActivityRow(
            item = PaymentHistoryItem.Sent(
                PaymentRecord(
                    id = "11".repeat(32),
                    txId = "11".repeat(32),
                    fromAddress = kasAddrA,
                    toAddress = kasAddrB,
                    amountSompi = 200_000_000L,
                    feeSompi = 20_000L,
                    status = PaymentStatus.CONFIRMED,
                    recipientName = "Ana",
                    createdAtMs = 1_000_000L,
                    updatedAtMs = 1_000_000L
                )
            ),
            nowSec = NOW_MS / 1000L
        )
        val kasTied = BaseWalletUiLogic.kasTimedActivityRow(
            item = PaymentHistoryItem.Received(
                record = ReceivedPaymentRecord(
                    txId = "22".repeat(32),
                    address = kasAddrA,
                    amountSompi = 500_000_000L,
                    senderAddress = kasAddrB,
                    blockTimeMs = 1_500_000L,
                    isAccepted = true
                ),
                displayTitle = "Tip from Sam"
            ),
            nowSec = NOW_MS / 1000L
        )
        val baseTied = BaseWalletUiLogic.baseActivityRows(
            payments = listOf(
                paymentRecord(txHash = hash("f1"), nonce = BigInteger.ONE, createdAtMs = 1_500_000L),
                paymentRecord(
                    txHash = hash("f2"),
                    asset = AssetId.ETH_BASE,
                    nonce = BigInteger.valueOf(2L),
                    amountUnits = BigInteger("1000000000000000"),
                    createdAtMs = 1_800_000L
                )
            ),
            nowMs = NOW_MS
        )

        val merged = BaseWalletUiLogic.mergeHistory(listOf(kasOld, kasTied), baseTied)
        assertEquals(4, merged.size)
        assertEquals(hash("f2"), merged[0].baseTxHash)
        assertEquals(AssetId.ETH_BASE, merged[0].row.asset)

        assertNull(merged[1].baseTxHash)
        assertEquals(AssetId.KAS, merged[1].row.asset)
        assertTrue(merged[1].row.amountLabel.endsWith(" \$KAS"))

        assertEquals(hash("f1"), merged[2].baseTxHash)
        assertEquals(AssetId.USDC_BASE, merged[2].row.asset)

        assertNull(merged[3].baseTxHash)
        assertEquals(AssetId.KAS, merged[3].row.asset)
        assertTrue(merged[3].row.amountLabel.endsWith(" \$KAS"))
    }

    @Test
    fun cancelVisibleFollowsBaseCancelPolicyExclusively() {
        val pendingBroadcast = paymentRecord(
            txHash = hash("01"),
            status = BasePaymentStatus.PENDING,
            everBroadcast = true
        )
        val submittingBroadcast = paymentRecord(
            txHash = hash("02"),
            status = BasePaymentStatus.SUBMITTING,
            everBroadcast = true
        )
        val neverBroadcast = paymentRecord(
            txHash = hash("03"),
            status = BasePaymentStatus.SUBMITTING,
            everBroadcast = false
        )
        val confirmed = paymentRecord(
            txHash = hash("04"),
            status = BasePaymentStatus.CONFIRMED,
            feeSpent = true,
            everBroadcast = true
        )
        val unresolvedDropped = paymentRecord(
            txHash = hash("05"),
            status = BasePaymentStatus.DROPPED,
            everBroadcast = false
        )
        val foreignRow = paymentRecord(
            txHash = hash("06"),
            fromAddr = ADDR_B,
            status = BasePaymentStatus.PENDING,
            everBroadcast = true
        )
        val openCancelSibling = paymentRecord(
            txHash = hash("07"),
            kind = BaseSendKind.CANCEL,
            nonce = pendingBroadcast.nonce,
            status = BasePaymentStatus.PENDING,
            everBroadcast = true,
            cancelOfTxHash = pendingBroadcast.txHash
        )

        assertTrue(BaseWalletUiLogic.cancelVisible(pendingBroadcast, ADDR_A, listOf(pendingBroadcast)))
        assertTrue(BaseWalletUiLogic.cancelVisible(submittingBroadcast, ADDR_A, listOf(submittingBroadcast)))
        assertTrue(BaseWalletUiLogic.cancelVisible(unresolvedDropped, ADDR_A, listOf(unresolvedDropped)))

        assertFalse(BaseWalletUiLogic.cancelVisible(neverBroadcast, ADDR_A, listOf(neverBroadcast)))
        assertFalse(BaseWalletUiLogic.cancelVisible(confirmed, ADDR_A, listOf(confirmed)))
        assertFalse(BaseWalletUiLogic.cancelVisible(foreignRow, ADDR_A, listOf(foreignRow)))
        assertFalse(BaseWalletUiLogic.cancelVisible(pendingBroadcast, null, listOf(pendingBroadcast)))
        assertFalse(BaseWalletUiLogic.cancelVisible(openCancelSibling, ADDR_A, listOf(pendingBroadcast, openCancelSibling)))
        assertFalse(BaseWalletUiLogic.cancelVisible(pendingBroadcast, ADDR_A, listOf(pendingBroadcast, openCancelSibling)))
    }

    @Test
    fun failureTextAndCancelOutcomeTextCoverEveryReasonAndExactFeesTooHigh() {
        assertEquals(
            BaseConstants.FEES_TOO_HIGH_MESSAGE,
            BaseWalletUiLogic.failureText(
                BaseSendOutcome.Failed(BaseSendFailureReason.FEES_TOO_HIGH, "")
            )
        )
        assertEquals(
            BaseConstants.FEES_TOO_HIGH_MESSAGE,
            BaseWalletUiLogic.failureText(
                BaseSendOutcome.Failed(BaseSendFailureReason.FEES_TOO_HIGH, "Some other text")
            )
        )

        assertEquals(
            "Insufficient ETH for network fee",
            BaseWalletUiLogic.failureText(
                BaseSendOutcome.Failed(
                    BaseSendFailureReason.INSUFFICIENT_ETH_FOR_FEE,
                    "Insufficient ETH for network fee"
                )
            )
        )

        for (reason in BaseSendFailureReason.entries) {
            val fallback = BaseWalletUiLogic.failureText(BaseSendOutcome.Failed(reason, "   "))
            assertTrue("Expected non-blank fallback for $reason", fallback.isNotBlank())
        }

        val rec = paymentRecord(txHash = hash("77"))
        assertEquals("Cancelled", BaseWalletUiLogic.cancelOutcomeText(BaseSendOutcome.Confirmed(rec)))
        assertEquals(
            "Cancel sent. Waiting for the network.",
            BaseWalletUiLogic.cancelOutcomeText(BaseSendOutcome.Pending(rec))
        )
        assertEquals(
            "Still checking on Base",
            BaseWalletUiLogic.cancelOutcomeText(BaseSendOutcome.Checking(rec, "Still checking on Base"))
        )
        assertEquals(
            BaseConstants.FEES_TOO_HIGH_MESSAGE,
            BaseWalletUiLogic.cancelOutcomeText(
                BaseSendOutcome.Failed(BaseSendFailureReason.FEES_TOO_HIGH, "")
            )
        )
    }

    @Test
    fun cancelQuoteUiStateAndBasescanTxUrlValidation() {
        val underLimit = BaseCancelFeeQuote(
            maxFeePerGas = BigInteger.valueOf(20_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
            l1FeeCeilingWei = BigInteger.valueOf(3_580_000_000_000L),
            totalCeilingWei = BigInteger.valueOf(4_000_000_000_000L)
        )
        val overLimitTotal = BigInteger.valueOf(21_000L)
            .multiply(BigInteger.valueOf(5_000_000_000L))
            .add(BigInteger.valueOf(1_000_000_000_000L))
        val overLimit = BaseCancelFeeQuote(
            maxFeePerGas = BigInteger.valueOf(5_000_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_000_000_000L),
            l1FeeCeilingWei = BigInteger.valueOf(1_000_000_000_000L),
            totalCeilingWei = overLimitTotal
        )
        assertTrue(overLimit.overLimit)

        assertEquals(
            BaseCancelQuoteState.Loading,
            BaseWalletUiLogic.cancelQuoteUiState(null, null, freshPrices(), NOW_MS)
        )
        assertEquals(
            BaseCancelQuoteState.Error(BaseConstants.FEES_TOO_HIGH_MESSAGE),
            BaseWalletUiLogic.cancelQuoteUiState(overLimit, null, freshPrices(), NOW_MS)
        )
        assertEquals(
            BaseCancelQuoteState.Ready("0.000004 ETH \u00B7 \$0.01"),
            BaseWalletUiLogic.cancelQuoteUiState(underLimit, null, freshPrices(ethUsd = "2500"), NOW_MS)
        )
        assertEquals(
            BaseCancelQuoteState.Ready("0.000004 ETH"),
            BaseWalletUiLogic.cancelQuoteUiState(underLimit, null, PriceSnapshot(), NOW_MS)
        )
        assertEquals(
            "Couldn\u2019t check network fees right now. Try again.",
            BaseWalletUiLogic.cancelQuoteErrorText(BaseRpcUnavailableException("timeout"))
        )

        val validHash = hash("ab")
        assertEquals(
            "https://basescan.org/tx/$validHash",
            BaseWalletUiLogic.basescanTxUrl("0x" + validHash.drop(2).uppercase())
        )
        assertNull(BaseWalletUiLogic.basescanTxUrl("0x1234"))
        assertNull(BaseWalletUiLogic.basescanTxUrl("https://evil.example/$validHash"))
    }

    private fun historyTransfer(
        txHash: String = hash("c1"),
        asset: AssetId = AssetId.USDC_BASE,
        units: BigInteger = BigInteger.valueOf(5_000_000L),
        from: String = ADDR_B,
        to: String = ADDR_A,
        direction: BaseHistoryDirection = BaseHistoryDirection.INCOMING,
        blockNumber: BigInteger? = BigInteger.valueOf(100L),
        timestampMs: Long? = NOW_MS - 30_000L,
        logIndex: Int? = 0,
        feeWei: BigInteger? = null
    ): BaseHistoryTransfer = BaseHistoryTransfer(
        txHash = txHash,
        asset = asset,
        amount = AssetAmount(asset, units),
        from = from,
        to = to,
        direction = direction,
        blockNumber = blockNumber,
        timestampMs = timestampMs,
        logIndex = logIndex,
        feeWei = feeWei
    )

    @Test
    fun baseHistoryActivityRowsDeduplicatesLedgerAndSelfTransfersAndFormatsDirections() {
        val ledgerHash = hash("aa")
        val ledgerRow = paymentRecord(txHash = ledgerHash, status = BasePaymentStatus.CONFIRMED)
        val duplicateOfLedgerUpper = historyTransfer(
            txHash = "0x" + ledgerHash.drop(2).uppercase(),
            direction = BaseHistoryDirection.OUTGOING,
            from = ADDR_A,
            to = RECIPIENT
        )
        val incomingUsdc = historyTransfer(
            txHash = hash("b1"),
            asset = AssetId.USDC_BASE,
            units = BigInteger.valueOf(5_000_000L),
            from = ADDR_B,
            to = ADDR_A,
            direction = BaseHistoryDirection.INCOMING,
            logIndex = 3
        )
        val incomingUsdcDuplicate = incomingUsdc.copy(txHash = "0x" + hash("b1").drop(2).uppercase())
        val incomingEth = historyTransfer(
            txHash = hash("b2"),
            asset = AssetId.ETH_BASE,
            units = BigInteger.valueOf(1_000_000_000_000_000L),
            from = RECIPIENT,
            to = ADDR_A,
            direction = BaseHistoryDirection.INCOMING,
            logIndex = null
        )
        val outgoingUsdc = historyTransfer(
            txHash = hash("b3"),
            asset = AssetId.USDC_BASE,
            units = BigInteger.valueOf(2_000_000L),
            from = ADDR_A,
            to = RECIPIENT,
            direction = BaseHistoryDirection.OUTGOING,
            logIndex = 1
        )
        val selfEth = historyTransfer(
            txHash = hash("b4"),
            asset = AssetId.ETH_BASE,
            units = BigInteger.valueOf(500_000_000_000_000L),
            from = ADDR_A,
            to = ADDR_A,
            direction = BaseHistoryDirection.SELF,
            logIndex = null
        )

        val rows = BaseWalletUiLogic.baseHistoryActivityRows(
            transfers = listOf(
                duplicateOfLedgerUpper,
                incomingUsdc,
                incomingUsdcDuplicate,
                incomingEth,
                outgoingUsdc,
                selfEth
            ),
            ledgerPayments = listOf(ledgerRow),
            nowMs = NOW_MS,
            peerNameForAddress = { addr -> if (addr.equals(ADDR_B, ignoreCase = true)) "Alice" else null }
        )

        assertEquals(4, rows.size)

        val usdcIn = rows[0]
        assertEquals("basehist:usdc_base:${hash("b1")}:3", usdcIn.row.id)
        assertEquals("Received from Alice", usdcIn.row.title)
        assertEquals("+5.00 USDC", usdcIn.row.amountLabel)
        assertFalse(usdcIn.row.outgoing)
        assertEquals(PaymentState.CONFIRMED, usdcIn.row.state)
        assertEquals(AssetId.USDC_BASE, usdcIn.row.asset)
        assertEquals("Confirmed", usdcIn.row.statusLabelOverride)
        assertEquals(ActivityStatusTone.ACCENT, usdcIn.row.statusTone)

        val ethIn = rows[1]
        assertEquals("basehist:eth_base:${hash("b2")}:-1", ethIn.row.id)
        assertEquals("Received from 0xd8dA\u20266045", ethIn.row.title)
        assertEquals("+0.001 ETH", ethIn.row.amountLabel)
        assertFalse(ethIn.row.outgoing)

        val usdcOut = rows[2]
        assertEquals("Sent to 0xd8dA\u20266045", usdcOut.row.title)
        assertEquals("${BaseWalletUiLogic.MINUS_SIGN}2.00 USDC", usdcOut.row.amountLabel)
        assertTrue(usdcOut.row.outgoing)

        val ethSelf = rows[3]
        assertEquals("Sent to self", ethSelf.row.title)
        assertEquals("+0.0005 ETH", ethSelf.row.amountLabel)
        assertFalse(ethSelf.row.outgoing)
    }

    @Test
    fun mergeHistoryCombinesKaspaBaseLedgerAndBaseHistoryNewestFirst() {
        val kasAddrA = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
        val kasAddrB = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val kasItem = PaymentHistoryItem.Sent(
            PaymentRecord(
                id = "33".repeat(32),
                txId = "33".repeat(32),
                fromAddress = kasAddrA,
                toAddress = kasAddrB,
                amountSompi = 100_000_000L,
                feeSompi = 20_000L,
                status = PaymentStatus.CONFIRMED,
                createdAtMs = NOW_MS - 20_000L,
                updatedAtMs = NOW_MS - 20_000L
            )
        )
        val kasRows = listOf(BaseWalletUiLogic.kasTimedActivityRow(kasItem, NOW_MS / 1000L))
        val ledgerRows = BaseWalletUiLogic.baseActivityRows(
            payments = listOf(paymentRecord(txHash = hash("11"), createdAtMs = NOW_MS - 40_000L)),
            nowMs = NOW_MS
        )
        val historyRows = BaseWalletUiLogic.baseHistoryActivityRows(
            transfers = listOf(historyTransfer(txHash = hash("22"), timestampMs = NOW_MS - 10_000L)),
            ledgerPayments = emptyList(),
            nowMs = NOW_MS
        )

        val merged = BaseWalletUiLogic.mergeHistory(kasRows, ledgerRows + historyRows)
        assertEquals(3, merged.size)
        assertEquals("basehist:usdc_base:${hash("22")}:0", merged[0].row.id)
        assertEquals(AssetId.KAS, merged[1].row.asset)
        assertEquals("base:${hash("11")}", merged[2].row.id)
    }

    @Test
    fun baseHistoryDetailOfBuildsReadOnlyConfirmedStateWithFreshUsdAndBasescanUrl() {
        val incoming = historyTransfer(
            txHash = hash("d1"),
            asset = AssetId.USDC_BASE,
            units = BigInteger.valueOf(5_000_000L),
            from = ADDR_B,
            to = ADDR_A,
            direction = BaseHistoryDirection.INCOMING,
            feeWei = null
        )

        val freshDetail = BaseWalletUiLogic.baseHistoryDetailOf(
            transfer = incoming,
            peerName = "Alice",
            prices = freshPrices(),
            nowMs = NOW_MS
        )
        assertFalse(freshDetail.canCancel)
        assertTrue(freshDetail.isIncoming)
        assertFalse(freshDetail.needsEthToFinish)
        assertEquals("Received from Alice", freshDetail.title)
        assertEquals("5.00", freshDetail.amountNumber)
        assertEquals("USDC", freshDetail.assetSymbol)
        assertEquals("Confirmed", freshDetail.statusLabel)
        assertEquals(ActivityStatusTone.ACCENT, freshDetail.statusTone)
        assertEquals("USDC on Base \u00B7 \$5.00", freshDetail.coinText)
        assertEquals("\u2014", freshDetail.feeCeilingText)
        assertEquals(BaseWalletUiLogic.shortEip55Address(ADDR_B), freshDetail.toShortAddress)
        assertEquals(ADDR_B, freshDetail.toFullAddress)
        assertEquals(BaseWalletUiLogic.shortTxHash(hash("d1")), freshDetail.shortTxHash)
        assertEquals("https://basescan.org/tx/${hash("d1")}", BaseWalletUiLogic.basescanTxUrl(freshDetail.txHash))
        assertNull(freshDetail.cancelRowStatusLabel)
        assertNull(freshDetail.cancelRowFeeCeilingText)

        val ethIncoming = historyTransfer(
            txHash = hash("d2"),
            asset = AssetId.ETH_BASE,
            units = BigInteger.valueOf(1_000_000_000_000_000L),
            from = ADDR_B,
            to = ADDR_A,
            direction = BaseHistoryDirection.INCOMING,
            feeWei = null
        )
        val staleDetail = BaseWalletUiLogic.baseHistoryDetailOf(
            transfer = ethIncoming,
            peerName = null,
            prices = PriceSnapshot(
                kasUsd = BigDecimal("0.028"),
                ethUsd = BigDecimal("3000"),
                kasUpdatedAtMs = STALE_AT_MS,
                ethUpdatedAtMs = STALE_AT_MS
            ),
            nowMs = NOW_MS
        )
        assertEquals("ETH on Base", staleDetail.coinText)
        assertEquals("Received from ${BaseWalletUiLogic.shortEip55Address(ADDR_B)}", staleDetail.title)
    }

    @Test
    fun verifiedIncomingBaseChatTransfersFiltersStrictlyAndDedupesAgainstExplorerHistory() {
        val owner = "1".repeat(64)
        val otherOwner = "2".repeat(64)
        val peer = "a".repeat(64)
        val okUsdc = BaseChatPaymentEntry(
            txHash = hash("e1"),
            peerPubkey = peer,
            outgoing = false,
            asset = AssetId.USDC_BASE.wireId,
            amountUnits = "2500000",
            address = ADDR_A.lowercase(),
            timestampMs = NOW_MS - 30_000L,
            ownerPubkey = owner,
            verified = true,
            refuted = false,
            evmFrom = ADDR_B
        )
        val okEth = BaseChatPaymentEntry(
            txHash = hash("e2"),
            peerPubkey = peer,
            outgoing = false,
            asset = AssetId.ETH_BASE.wireId,
            amountUnits = "673000000000000",
            address = ADDR_A,
            timestampMs = NOW_MS - 15_000L,
            ownerPubkey = owner,
            verified = true,
            refuted = false,
            evmFrom = null
        )
        val unverified = okUsdc.copy(txHash = hash("e3"), verified = false)
        val refuted = okUsdc.copy(txHash = hash("e4"), refuted = true)
        val outgoing = okUsdc.copy(txHash = hash("e5"), outgoing = true)
        val wrongOwner = okUsdc.copy(txHash = hash("e6"), ownerPubkey = otherOwner)
        val wrongWallet = okUsdc.copy(txHash = hash("e7"), address = ADDR_B)

        val transfers = BaseWalletUiLogic.verifiedIncomingBaseChatTransfers(
            entries = listOf(okUsdc, okEth, unverified, refuted, outgoing, wrongOwner, wrongWallet),
            ownerPubkey = owner,
            ownBaseAddress = ADDR_A
        )
        assertEquals(2, transfers.size)
        assertEquals(hash("e1"), transfers[0].txHash)
        assertEquals(AssetId.USDC_BASE, transfers[0].asset)
        assertEquals(BaseHistoryDirection.INCOMING, transfers[0].direction)
        assertEquals(ADDR_B, transfers[0].from)
        assertEquals(ADDR_A, transfers[0].to)
        assertEquals(hash("e2"), transfers[1].txHash)
        assertEquals("", transfers[1].from)

        val dupExplorer = historyTransfer(
            txHash = hash("e1"),
            asset = AssetId.USDC_BASE,
            units = BigInteger.valueOf(2_500_000L),
            from = ADDR_B,
            to = ADDR_A,
            direction = BaseHistoryDirection.INCOMING,
            logIndex = 3
        )
        val rows = BaseWalletUiLogic.baseHistoryActivityRows(
            transfers = transfers + dupExplorer,
            ledgerPayments = emptyList(),
            nowMs = NOW_MS,
            peerNameForTransfer = { if (it.txHash == hash("e1")) "Alice" else null }
        )
        assertEquals(2, rows.size)
        assertEquals("Received from Alice", rows[0].row.title)
        assertEquals("+2.50 USDC", rows[0].row.amountLabel)
        assertEquals("Received", rows[1].row.title)
        assertEquals("+0.000673 ETH", rows[1].row.amountLabel)
    }

    @Test
    fun verifiedIncomingBaseTipRowsMapsUsdcAndEthTipAlertsOnly() {
        val alice = "a".repeat(64)
        val bob = "b".repeat(64)
        val alerts = listOf(
            FeedDatabase.FeedAlert(
                id = "ev1",
                actorPubkey = alice,
                kind = NostrKind.BASE_TIP_RECEIPT,
                targetPostId = "post1",
                text = "Tipped you 5.00 USDC",
                createdAt = ((NOW_MS - 60_000L) / 1000L).toInt()
            ),
            FeedDatabase.FeedAlert(
                id = "ev2",
                actorPubkey = bob,
                kind = NostrKind.BASE_TIP_RECEIPT,
                targetPostId = "post2",
                text = "Tipped you 0.0004 ETH",
                createdAt = ((NOW_MS - 120_000L) / 1000L).toInt()
            ),
            FeedDatabase.FeedAlert(
                id = "ev3",
                actorPubkey = alice,
                kind = NostrKind.KASPA_TIP_RECEIPT,
                targetPostId = "post3",
                text = "Tipped you 10 KAS",
                createdAt = ((NOW_MS - 10_000L) / 1000L).toInt()
            )
        )

        val rows = BaseWalletUiLogic.verifiedIncomingBaseTipRows(
            alerts = alerts,
            nowMs = NOW_MS,
            peerNameForPubkey = { if (it == alice) "Alice" else null }
        )
        assertEquals(2, rows.size)
        assertEquals("basetip:ev1", rows[0].row.id)
        assertEquals("Tip from Alice", rows[0].row.title)
        assertEquals("+5.00 USDC", rows[0].row.amountLabel)
        assertEquals(AssetId.USDC_BASE, rows[0].row.asset)
        assertFalse(rows[0].row.outgoing)
        assertEquals("basetip:ev2", rows[1].row.id)
        assertEquals("Tip received", rows[1].row.title)
        assertEquals("+0.0004 ETH", rows[1].row.amountLabel)
        assertEquals(AssetId.ETH_BASE, rows[1].row.asset)
    }
}
