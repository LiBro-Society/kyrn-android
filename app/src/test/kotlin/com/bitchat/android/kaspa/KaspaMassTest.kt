package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.KaspaMass
import org.junit.Assert.assertEquals
import org.junit.Test

/** Ported from KaPay-Android (MIT License). */
class KaspaMassTest {

    @Test
    fun matchesRealNetworkReportedMassFor1Input2OutputNoPayloadTx() {
        val mass = KaspaMass.calculateMass(
            numInputs = 1,
            outputScriptLens = listOf(34, 34),
            payloadSize = 0
        )
        assertEquals(2036L, mass)
        assertEquals(203_600L, KaspaMass.calculateFee(mass, quotedFeeRateSompiPerGram = 100L))
    }

    @Test
    fun feeNeverDropsBelowNetworkMinimumEvenIfQuotedRateIsLower() {
        val mass = KaspaMass.calculateMass(numInputs = 1, outputScriptLens = listOf(34, 34), payloadSize = 0)
        assertEquals(203_600L, KaspaMass.calculateFee(mass, quotedFeeRateSompiPerGram = 1L))
        assertEquals(203_600L, KaspaMass.calculateFee(mass, quotedFeeRateSompiPerGram = null))
    }

    @Test
    fun massIncreasesWithPayloadSize() {
        val withoutPayload = KaspaMass.calculateMass(numInputs = 1, outputScriptLens = listOf(34, 34), payloadSize = 0)
        val withPayload = KaspaMass.calculateMass(numInputs = 1, outputScriptLens = listOf(34, 34), payloadSize = 100)
        assertEquals(withoutPayload + 100L, withPayload)
    }

    @Test
    fun largePayloadTransactionsArePricedBy2xByteSize() {
        val mass = KaspaMass.calculateMass(
            numInputs = 1,
            outputScriptLens = listOf(34),
            payloadSize = 28_729
        )
        assertEquals(57_986L, mass)
        assertEquals(5_798_600L, KaspaMass.calculateFee(mass, quotedFeeRateSompiPerGram = 100L))
    }

    @Test
    fun smallTransactionStillPricedByComputeMass() {
        val mass = KaspaMass.calculateMass(numInputs = 1, outputScriptLens = listOf(34, 34), payloadSize = 0)
        assertEquals(2036L, mass)
    }

    @Test
    fun calculateFeeClampsOnOverflowAndQuotedFeeRateCapsAtTenTimesFloor() {
        assertEquals(Long.MAX_VALUE, KaspaMass.calculateFee(Long.MAX_VALUE / 2L, quotedFeeRateSompiPerGram = 100L))
        assertEquals(
            KaspaMass.MAX_NORMAL_FEE_RATE_SOMPI_PER_GRAM,
            KaspaWalletEngine.quotedFeeRate(50_000.0)
        )
        assertEquals(
            50_000L,
            KaspaWalletEngine.quotedFeeRate(50_000.0, allowAboveCap = true)
        )
        assertEquals(
            KaspaMass.MAX_ABSOLUTE_FEE_RATE_SOMPI_PER_GRAM,
            KaspaWalletEngine.quotedFeeRate(4.53014343653e15, allowAboveCap = true)
        )
        assertEquals(101L, KaspaWalletEngine.quotedFeeRate(100.01))
        assertEquals(101L, KaspaWalletEngine.quotedFeeRate(100.9))
        assertEquals(KaspaMass.MAX_NORMAL_FEE_RATE_SOMPI_PER_GRAM, KaspaWalletEngine.quotedFeeRate(1_000.1, allowAboveCap = false))
        assertEquals(1_001L, KaspaWalletEngine.quotedFeeRate(1_000.1, allowAboveCap = true))
        assertEquals(KaspaMass.MAX_ABSOLUTE_FEE_RATE_SOMPI_PER_GRAM, KaspaWalletEngine.quotedFeeRate(Double.MAX_VALUE, allowAboveCap = true))
        assertEquals(KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM, KaspaWalletEngine.quotedFeeRate(Double.NaN))
        assertEquals(KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM, KaspaWalletEngine.quotedFeeRate(Double.POSITIVE_INFINITY))
        assertEquals(true, KaspaWalletEngine.isHighNetworkFeeRate(1_001.0))
        assertEquals(false, KaspaWalletEngine.isHighNetworkFeeRate(1_000.0))
    }

    @Test
    fun utxoSelectorAndSendFeeCheckNeverWrapOverflowOrDropChange() {
        val utxo = com.bitchat.android.kaspa.core.UtxoEntry(
            address = "kaspa:qtest",
            outpoint = com.bitchat.android.kaspa.core.Outpoint("11".repeat(32), 0),
            utxoEntry = com.bitchat.android.kaspa.core.UtxoData(
                amount = 100_000_000_000L,
                scriptPublicKey = com.bitchat.android.kaspa.core.ScriptPublicKey("aa"),
                blockDaaScore = 5000L,
                isCoinbase = false
            )
        )
        // Malicious huge feeRate that previously caused (amountSompi + estimatedFee) to wrap negative
        val sel = com.bitchat.android.kaspa.core.KaspaUtxoSelector.selectUtxosAndCalculateFee(
            utxos = listOf(utxo),
            amountSompi = 100_000_000L,
            feeRateSompiPerGram = 4_530_143_436_530_000L,
            payloadBytes = null,
            recipientScriptLen = 34,
            changeScriptLen = 34
        )
        assertEquals(Long.MAX_VALUE, sel.requiredAmount)
        assertEquals(true, sel.totalSelected < sel.requiredAmount)
        assertEquals(true, sel.changeAmount < 0L)
        assertEquals(
            false,
            com.bitchat.android.kaspa.core.KaspaUtxoSelector.changeIsKeptOrFoldable(
                listOf(100_000_000_000L),
                listOf(100_000_000L),
                -1L
            )
        )

        // SendFeeCheck must not overflow when expectedFeeSompi is near Long.MAX_VALUE
        SendFeeCheck.check(
            inputAmounts = listOf(100_000_000L),
            outputAmounts = listOf(99_000_000L),
            expectedFeeSompi = Long.MAX_VALUE - 500L
        )
    }
}
