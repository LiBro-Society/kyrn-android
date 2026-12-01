package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.KaspaMass
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.ScriptPublicKey
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KaspaTipSheetTest {

    private fun utxo(amount: Long, tx: String = "aa") = UtxoEntry(
        address = "kaspa:qz7ulu4c25dh7fzec9zjyrmlhnkzrg4wmf89q7gzr3gfrsj3uz6xjellj43pf",
        outpoint = Outpoint(tx.repeat(32), 0),
        utxoEntry = UtxoData(amount, ScriptPublicKey("20" + "11".repeat(32) + "ac"), 5000L, false)
    )

    @Test
    fun rememberedDefaultChipPlacedFirstWithoutDuplicates() {
        val chips = KaspaTipSheetModel.amountChips(rememberedDefaultSompi = 500_000_000L)
        assertEquals(500_000_000L, chips.first())
        assertEquals(chips.size, chips.distinct().size)

        val customChips = KaspaTipSheetModel.amountChips(rememberedDefaultSompi = 300_000_000L)
        assertEquals(300_000_000L, customChips.first())
        assertEquals(4, customChips.size)
    }

    @Test
    fun emptyOrLowBalanceReportsNotEnoughKas() {
        val emptyEval = KaspaTipSheetModel.evaluate(emptyList(), 100_000_000L, KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM)
        assertFalse(emptyEval.canSend)
        assertTrue(emptyEval.issue is TipIssue.NotEnoughKas)

        val lowEval = KaspaTipSheetModel.evaluate(listOf(utxo(50_000_000L)), 100_000_000L, KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM)
        assertFalse(lowEval.canSend)
        assertTrue(lowEval.issue is TipIssue.NotEnoughKas)
    }

    @Test
    fun tinyTipFromLargeCoinTriggersStorageMassMinimum() {
        // 10.1 KAS coin trying to send 0.09 KAS -> change is ~10 KAS and recipient output exceeds KIP-9 storage mass
        val bigCoin = listOf(utxo(1_010_000_000L))
        val eval = KaspaTipSheetModel.evaluate(bigCoin, 9_000_000L, KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM)
        assertFalse(eval.canSend)
        assertTrue(eval.issue is TipIssue.StorageMassTooSmall)
        val min = (eval.issue as TipIssue.StorageMassTooSmall).minimumTipSompi
        assertTrue(min >= 20_000_000L)
    }

    @Test
    fun fundedNormalTipEvaluatesReadyToSendWithExactFee() {
        val coins = listOf(utxo(500_000_000L))
        val eval = KaspaTipSheetModel.evaluate(coins, 100_000_000L, KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM)
        assertTrue(eval.canSend)
        assertNull(eval.issue)
        assertEquals(203_600L, eval.estimatedFeeSompi)
    }
}
