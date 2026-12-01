package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.KaspaMass
import com.bitchat.android.kaspa.core.KaspaUtxoSelector
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.ScriptPublicKey
import com.bitchat.android.kaspa.core.SendFeeModel
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ported from KaPay-Android (MIT License). */
class SendFeeModelTest {

    private fun utxo(amount: Long, index: Int) = UtxoEntry(
        address = "kaspa:test",
        outpoint = Outpoint(transactionId = "tx$index", index = index),
        utxoEntry = UtxoData(amount = amount, scriptPublicKey = ScriptPublicKey("aa"), blockDaaScore = 0, isCoinbase = false)
    )

    private val rate = KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM
    private val kas = 100_000_000L
    private val twentyCoins = (0 until 20).map { utxo(5 * kas, it) }
    private val amountNeedingAll = 96 * kas

    private fun enginePays(utxos: List<UtxoEntry>, amount: Long, rateSompiPerGram: Long, extraFeeSompi: Long) =
        KaspaUtxoSelector.selectUtxosAndCalculateFee(
            utxos = utxos,
            amountSompi = amount,
            feeRateSompiPerGram = rateSompiPerGram,
            payloadBytes = null,
            recipientScriptLen = 34,
            changeScriptLen = 34,
            extraFeeSompi = extraFeeSompi
        )

    @Test
    fun twentyInputsWithCustomFeePaysExactTotal() {
        val normal = SendFeeModel.previewAutomaticSelection(twentyCoins, amountNeedingAll, rate)
        assertNotNull(normal)
        assertEquals(20, normal!!.utxos.size)
        val typedTotal = kas / 10
        val customExtra = typedTotal - normal.baseFeeSompi

        val custom = SendFeeModel.previewAutomaticSelection(twentyCoins, amountNeedingAll, rate, customExtraFeeSompi = customExtra)!!
        assertEquals(typedTotal, custom.totalFeeSompi)

        val paid = enginePays(twentyCoins, amountNeedingAll, rate, custom.extraFeeSompi)
        assertEquals(20, paid.selectedUtxos.size)
        assertEquals(typedTotal, paid.estimatedFee)

        val oneInputMass = KaspaMass.calculateMass(numInputs = 1, outputScriptLens = listOf(34, 34), payloadSize = 0)
        val oldRate = kotlin.math.ceil(typedTotal.toDouble() / oneInputMass).toLong()
        val oldPaid = enginePays(twentyCoins, amountNeedingAll, oldRate, 0L)
        assertTrue("old model paid ${oldPaid.estimatedFee}", oldPaid.estimatedFee > 110_000_000L)
    }

    @Test
    fun priorityIsFiveTimesBasePricedOnRealInputs() {
        val preview = SendFeeModel.previewAutomaticSelection(twentyCoins, amountNeedingAll, rate, feeMultiplier = 5)!!
        val twentyInputBase = SendFeeModel.baseFee(20, rate)
        assertEquals(twentyInputBase, preview.baseFeeSompi)
        assertEquals(4 * twentyInputBase, preview.extraFeeSompi)

        val paid = enginePays(twentyCoins, amountNeedingAll, rate, preview.extraFeeSompi)
        assertEquals(preview.utxos.size, paid.selectedUtxos.size)
        assertEquals(preview.totalFeeSompi, paid.estimatedFee)
    }

    @Test
    fun previewSettlesExtraThatPullsInAnotherInput() {
        val coins = listOf(utxo(kas, 0), utxo(kas, 1))
        val amount = kas - SendFeeModel.baseFee(1, rate) - 1_000L
        val preview = SendFeeModel.previewAutomaticSelection(coins, amount, rate, feeMultiplier = 5)!!
        assertEquals(2, preview.utxos.size)
        assertEquals(SendFeeModel.baseFee(2, rate), preview.baseFeeSompi)
        val paid = enginePays(coins, amount, rate, preview.extraFeeSompi)
        assertEquals(2, paid.selectedUtxos.size)
        assertEquals(preview.totalFeeSompi, paid.estimatedFee)
    }

    @Test
    fun maxLeavesRoomForFlatExtra() {
        for (multiplier in listOf(1L, 2L, 5L)) {
            val max = SendFeeModel.maxAfterFees(twentyCoins.sumOf { it.utxoEntry.amount }, 20, rate, multiplier)
            val base = SendFeeModel.baseFee(20, rate)
            assertEquals(100 * kas - base * multiplier, max)
            val preview = SendFeeModel.previewAutomaticSelection(twentyCoins, max, rate, feeMultiplier = multiplier)
            assertNotNull("multiplier $multiplier", preview)
            val paid = enginePays(twentyCoins, max, rate, preview!!.extraFeeSompi)
            assertTrue(paid.totalSelected >= paid.requiredAmount)
            assertEquals(max, paid.finalAmount)
        }
    }

    @Test
    fun maxWithP2shChangeSlotSendsFullMax() {
        val max = SendFeeModel.maxAfterFees(twentyCoins.sumOf { it.utxoEntry.amount }, 20, rate)
        val paid = KaspaUtxoSelector.selectUtxosAndCalculateFee(
            twentyCoins, max, rate, null, recipientScriptLen = 34, changeScriptLen = SendFeeModel.P2SH_SCRIPT_LEN
        )
        assertEquals(max, paid.finalAmount)
        assertTrue(paid.totalSelected >= paid.requiredAmount)
        assertTrue(!paid.changeOutputPriced)
        assertEquals(100 * kas - max, paid.estimatedFee + paid.foldedChangeSompi)
        val preview = SendFeeModel.previewAutomaticSelection(twentyCoins, max, rate, changeScriptLen = SendFeeModel.P2SH_SCRIPT_LEN)!!
        assertEquals(100 * kas - max, preview.totalFeeSompi + preview.foldedChangeSompi)
    }

    @Test
    fun maxSubtractsCustomExtraFlat() {
        val base = SendFeeModel.baseFee(3, rate)
        assertEquals(10 * kas - base - 5_000_000L, SendFeeModel.maxAfterFees(10 * kas, 3, rate, feeMultiplier = 5, customExtraFeeSompi = 5_000_000L))
        assertEquals(0L, SendFeeModel.maxAfterFees(base, 3, rate))
    }

    @Test
    fun only80LargestCoinsCountWhenMore() {
        val coins = (0 until 150).map { utxo((it + 1) * 1_000_000L, it) }
        val capped = SendFeeModel.largestSpendable(coins)
        assertEquals(KaspaUtxoSelector.MAX_INPUTS_PER_TRANSACTION, capped.size)
        assertEquals((71..150).sumOf { it * 1_000_000L }, capped.sumOf { it.utxoEntry.amount })
        assertEquals(coins.take(10), SendFeeModel.largestSpendable(coins.take(10)))
    }

    @Test
    fun extraIsCustomExtraElseSpeedShareOfBase() {
        assertEquals(0L, SendFeeModel.extraFee(1_000L, 1L, null))
        assertEquals(1_000L, SendFeeModel.extraFee(1_000L, 2L, null))
        assertEquals(4_000L, SendFeeModel.extraFee(1_000L, 5L, null))
        assertEquals(7L, SendFeeModel.extraFee(1_000L, 5L, 7L))
    }
}
