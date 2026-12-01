package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.KaspaMass
import com.bitchat.android.kaspa.core.KaspaUtxoSelector
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.ScriptPublicKey
import com.bitchat.android.kaspa.core.SendFeeModel
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ported from KaPay-Android (MIT License). */
class KaspaUtxoSelectorTest {

    private fun utxo(amount: Long, txId: String = "a", index: Int = 0) = UtxoEntry(
        address = "kaspa:test",
        outpoint = Outpoint(transactionId = txId + index, index = index),
        utxoEntry = UtxoData(amount = amount, scriptPublicKey = ScriptPublicKey("aa"), blockDaaScore = 0, isCoinbase = false)
    )

    @Test
    fun selectsFewestLargeUtxosNeededToCoverAmountPlusFee() {
        val utxos = listOf(utxo(100_000_000L, "a"), utxo(50_000_000L, "b"), utxo(10_000_000L, "c"))
        val result = KaspaUtxoSelector.selectUtxosAndCalculateFee(
            utxos, amountSompi = 30_000_000L, feeRateSompiPerGram = 100L,
            payloadBytes = null, recipientScriptLen = 34, changeScriptLen = 34
        )
        assertEquals(1, result.selectedUtxos.size)
        assertEquals(100_000_000L, result.totalSelected)
    }

    @Test
    fun changeEqualsTotalMinusFinalAmountMinusFee() {
        val utxos = listOf(utxo(100_000_000L))
        val result = KaspaUtxoSelector.selectUtxosAndCalculateFee(
            utxos, amountSompi = 10_000_000L, feeRateSompiPerGram = 100L,
            payloadBytes = null, recipientScriptLen = 34, changeScriptLen = 34
        )
        assertEquals(result.totalSelected - result.finalAmount - result.estimatedFee, result.changeAmount)
    }

    @Test
    fun insufficientFundsReportsRequiredGreaterThanAvailable() {
        val utxos = listOf(utxo(1_000L))
        val result = KaspaUtxoSelector.selectUtxosAndCalculateFee(
            utxos, amountSompi = 10_000_000L, feeRateSompiPerGram = 100L,
            payloadBytes = null, recipientScriptLen = 34, changeScriptLen = 34
        )
        assertTrue(result.totalSelected < result.requiredAmount)
    }

    @Test
    fun payloadIncreasesEstimatedFee() {
        val utxos = listOf(utxo(100_000_000L))
        val withoutPayload = KaspaUtxoSelector.selectUtxosAndCalculateFee(
            utxos, amountSompi = 0L, feeRateSompiPerGram = 100L,
            payloadBytes = null, recipientScriptLen = 34, changeScriptLen = 34
        )
        val withPayload = KaspaUtxoSelector.selectUtxosAndCalculateFee(
            utxos, amountSompi = 0L, feeRateSompiPerGram = 100L,
            payloadBytes = ByteArray(500), recipientScriptLen = 34, changeScriptLen = 34
        )
        assertTrue(withPayload.estimatedFee > withoutPayload.estimatedFee)
    }

    @Test
    fun zeroAmountSendPricesSingleChangeOutput() {
        val utxos = listOf(utxo(100_000_000L))
        val result = KaspaUtxoSelector.selectUtxosAndCalculateFee(
            utxos, amountSompi = 0L, feeRateSompiPerGram = 100L,
            payloadBytes = null, recipientScriptLen = 34, changeScriptLen = 34
        )
        assertEquals(162_400L, result.estimatedFee)
    }

    @Test
    fun realPaymentPricesBothRecipientAndChangeOutputs() {
        val utxos = listOf(utxo(100_000_000L))
        val result = KaspaUtxoSelector.selectUtxosAndCalculateFee(
            utxos, amountSompi = 10_000_000L, feeRateSompiPerGram = 100L,
            payloadBytes = null, recipientScriptLen = 34, changeScriptLen = 34
        )
        assertEquals(203_600L, result.estimatedFee)
    }

    @Test
    fun smallSendFromOneBigCoinIsRefusedRatherThanPayingChangeAsFee() {
        val result = KaspaUtxoSelector.selectUtxosAndCalculateFee(
            listOf(utxo(1_010_000_000L, "big")), amountSompi = 9_990_000L, feeRateSompiPerGram = 1L,
            payloadBytes = null, recipientScriptLen = 34, changeScriptLen = 34
        )
        assertTrue(result.storageMassBlocked)
        assertTrue(result.changeAmount > KaspaUtxoSelector.MAX_FOLDED_CHANGE_SOMPI)
    }

    @Test
    fun smallerSecondCoinBringsMassUnderAndChangeIsKept() {
        val result = KaspaUtxoSelector.selectUtxosAndCalculateFee(
            listOf(utxo(1_010_000_000L, "big"), utxo(50_000_000L, "small")), amountSompi = 9_990_000L, feeRateSompiPerGram = 1L,
            payloadBytes = null, recipientScriptLen = 34, changeScriptLen = 34
        )
        assertTrue(!result.storageMassBlocked)
        assertEquals(2, result.selectedUtxos.size)
        assertTrue(
            KaspaMass.fitsStorageMass(result.selectedUtxos.map { it.utxoEntry.amount }, listOf(9_990_000L, result.changeAmount))
        )
    }

    @Test
    fun ordinarySendIsNotBlocked() {
        val result = KaspaUtxoSelector.selectUtxosAndCalculateFee(
            listOf(utxo(1_010_000_000L, "big")), amountSompi = 100_000_000L, feeRateSompiPerGram = 1L,
            payloadBytes = null, recipientScriptLen = 34, changeScriptLen = 34
        )
        assertTrue(!result.storageMassBlocked)
        assertEquals(1, result.selectedUtxos.size)
    }

    @Test
    fun extraFeePaidExactlyOnTopOfMassPricedFee() {
        val utxos = listOf(utxo(100_000_000L, "a"), utxo(50_000_000L, "b"))
        val extra = 12_345L
        fun greedy(x: Long) = KaspaUtxoSelector.selectUtxosAndCalculateFee(
            utxos, amountSompi = 30_000_000L, feeRateSompiPerGram = 100L,
            payloadBytes = null, recipientScriptLen = 34, changeScriptLen = 34, extraFeeSompi = x
        )
        fun manual(x: Long) = KaspaUtxoSelector.selectManualUtxosAndCalculateFee(
            utxos, amountSompi = 30_000_000L, feeRateSompiPerGram = 100L,
            recipientScriptLen = 34, changeScriptLen = 34, extraFeeSompi = x
        )
        for ((base, withExtra) in listOf(greedy(0) to greedy(extra), manual(0) to manual(extra))) {
            assertEquals(base.selectedUtxos, withExtra.selectedUtxos)
            assertEquals(base.estimatedFee + extra, withExtra.estimatedFee)
            assertEquals(base.finalAmount, withExtra.finalAmount)
            assertEquals(base.changeAmount - extra, withExtra.changeAmount)
        }
    }

    @Test
    fun coinControlSpendsExactCoinsAndPricesPayload() {
        val picked = listOf(utxo(50_000_000L, "b"), utxo(10_000_000L, "c"))
        val plain = KaspaUtxoSelector.selectManualUtxosAndCalculateFee(
            picked, amountSompi = 30_000_000L, feeRateSompiPerGram = 100L,
            recipientScriptLen = 34, changeScriptLen = 34
        )
        val withMemo = KaspaUtxoSelector.selectManualUtxosAndCalculateFee(
            picked, amountSompi = 30_000_000L, feeRateSompiPerGram = 100L,
            recipientScriptLen = 34, changeScriptLen = 34, payloadBytes = ByteArray(200)
        )
        assertEquals(picked, withMemo.selectedUtxos)
        assertEquals(60_000_000L, withMemo.totalSelected)
        assertTrue(withMemo.estimatedFee > plain.estimatedFee)
        assertEquals(withMemo.totalSelected - withMemo.finalAmount - withMemo.estimatedFee, withMemo.changeAmount)
    }

    private val rate = KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM
    private val coin = 100_000_000L
    private val feeWithChange = KaspaMass.calculateFee(KaspaMass.calculateMass(1, listOf(34, 34), 0), rate)
    private val feeNoChange = KaspaMass.calculateFee(KaspaMass.calculateMass(1, listOf(34), 0), rate)

    @Test
    fun gapUnderChangeOutputCostIsPricedWithoutOneAndFolded() {
        val amount = coin - feeWithChange + 1_000L
        val greedy = KaspaUtxoSelector.selectUtxosAndCalculateFee(listOf(utxo(coin)), amount, rate, null, 34, 34)
        val manual = KaspaUtxoSelector.selectManualUtxosAndCalculateFee(listOf(utxo(coin)), amount, rate, 34, 34)
        for (r in listOf(greedy, manual)) {
            assertEquals(amount, r.finalAmount)
            assertTrue(r.totalSelected >= r.requiredAmount)
            assertTrue(!r.changeOutputPriced)
            assertTrue(!r.storageMassBlocked)
            assertEquals(feeNoChange, r.estimatedFee)
            assertEquals(coin - amount - feeNoChange, r.foldedChangeSompi)
            assertEquals(coin - amount, r.estimatedFee + r.foldedChangeSompi)
        }
    }

    @Test
    fun amountCoinsCannotCoverStaysShortNotCut() {
        val amount = coin - feeNoChange + 1L
        val greedy = KaspaUtxoSelector.selectUtxosAndCalculateFee(listOf(utxo(coin)), amount, rate, null, 34, 34)
        val manual = KaspaUtxoSelector.selectManualUtxosAndCalculateFee(listOf(utxo(coin)), amount, rate, 34, 34)
        for (r in listOf(greedy, manual)) {
            assertEquals(amount, r.finalAmount)
            assertTrue(r.totalSelected < r.requiredAmount)
        }
    }

    @Test
    fun ordinarySendPricesAndKeepsChangeOutput() {
        val r = KaspaUtxoSelector.selectUtxosAndCalculateFee(listOf(utxo(coin)), 30_000_000L, rate, null, 34, 35)
        assertTrue(r.changeOutputPriced)
        assertEquals(KaspaMass.calculateFee(KaspaMass.calculateMass(1, listOf(34, 35), 0), rate), r.estimatedFee)
        assertEquals(0L, r.foldedChangeSompi)
    }
}
