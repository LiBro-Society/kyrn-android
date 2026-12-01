package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.KaspaUtxoSelector
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.ScriptPublicKey
import com.bitchat.android.kaspa.core.SendFeeModel
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import com.bitchat.android.kaspa.core.UtxoMath
import com.bitchat.android.kaspa.core.UtxoMath.checkedTotalAmount
import com.bitchat.android.kaspa.core.UtxoMath.totalAmount
import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException
import com.google.gson.reflect.TypeToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Ported from KaPay-Android (MIT License). */
class UtxoMathTest {

    private fun utxo(amount: Long, index: Int = 0, daa: Long = 1, coinbase: Boolean = false) = UtxoEntry(
        address = "kaspa:test",
        outpoint = Outpoint(transactionId = "tx$index", index = index),
        utxoEntry = UtxoData(amount = amount, scriptPublicKey = ScriptPublicKey("aa"), blockDaaScore = daa, isCoinbase = coinbase)
    )

    private fun assertInvalid(block: () -> Unit) {
        try {
            block()
            fail("expected invalid UTXO data to be refused")
        } catch (e: IllegalStateException) {
            assertEquals(UtxoMath.INVALID_AMOUNT_MESSAGE, e.message)
        }
    }

    @Test
    fun realAmountsSumExactly() {
        assertEquals(350_000_000L, listOf(utxo(100_000_000L, 0), utxo(250_000_000L, 1)).totalAmount())
        assertEquals(0L, emptyList<UtxoEntry>().totalAmount())
        assertEquals(UtxoMath.MAX_SOMPI, UtxoMath.checkedTotal(listOf(UtxoMath.MAX_SOMPI)))
    }

    @Test
    fun negativeAmountsAreInvalid() {
        assertNull(listOf(utxo(-1L)).checkedTotalAmount())
        assertNull(listOf(utxo(100L, 0), utxo(Long.MIN_VALUE, 1)).checkedTotalAmount())
        assertInvalid { listOf(utxo(-5L)).totalAmount() }
    }

    @Test
    fun amountsAboveSupplyAloneOrSummedAreInvalid() {
        assertNull(listOf(utxo(Long.MAX_VALUE)).checkedTotalAmount())
        assertNull(listOf(utxo(UtxoMath.MAX_SOMPI + 1)).checkedTotalAmount())
        val big = UtxoMath.MAX_SOMPI - 1
        assertNull(listOf(utxo(big, 0), utxo(big, 1), utxo(big, 2), utxo(big, 3)).checkedTotalAmount())
        assertInvalid { UtxoMath.add(UtxoMath.MAX_SOMPI, 1L) }
        assertInvalid { UtxoMath.add(-1L, 1L) }
    }

    @Test
    fun restUtxoGuardRejectsOverflowingOrMissingUtxos() {
        val gson = GsonBuilder().registerTypeAdapterFactory(UtxoMath.RestUtxoGuard).create()
        val type = object : TypeToken<List<UtxoEntry>>() {}.type
        val validJson = gson.toJson(listOf(utxo(100_000_000L, 0)))
        assertEquals(1, gson.fromJson<List<UtxoEntry>>(validJson, type).size)

        val huge = UtxoMath.MAX_SOMPI + 1L
        val invalidJson = gson.toJson(listOf(utxo(huge, 0)))
        assertThrows(JsonParseException::class.java) {
            gson.fromJson<List<UtxoEntry>>(invalidJson, type)
        }
    }

    @Test
    fun coinbaseMaturityTreatsOverflowAndNegativeScoresAsNotMature() {
        val m = 1000L
        assertTrue(UtxoMath.isMatureCoinbase(blockDaaScore = 5_000, maturity = m, virtualDaaScore = 6_001))
        assertFalse(UtxoMath.isMatureCoinbase(blockDaaScore = 5_000, maturity = m, virtualDaaScore = 6_000))
        assertFalse(UtxoMath.isMatureCoinbase(blockDaaScore = Long.MAX_VALUE - 10, maturity = m, virtualDaaScore = 6_000))
        assertFalse(UtxoMath.isMatureCoinbase(blockDaaScore = -1, maturity = m, virtualDaaScore = 6_000))
    }

    @Test
    fun greedySelectorRefusesNonsenseCoin() {
        val utxos = listOf(utxo(Long.MAX_VALUE - 5, 0), utxo(100_000_000L, 1))
        assertInvalid {
            KaspaUtxoSelector.selectUtxosAndCalculateFee(
                utxos, amountSompi = 10_000_000L, feeRateSompiPerGram = 1L,
                payloadBytes = null, recipientScriptLen = 34, changeScriptLen = 34
            )
        }
    }

    @Test
    fun manualSelectorRefusesTotalPastSupply() {
        val big = UtxoMath.MAX_SOMPI - 1
        val utxos = (0 until 4).map { utxo(big, it) }
        assertInvalid {
            KaspaUtxoSelector.selectManualUtxosAndCalculateFee(utxos, 10_000_000L, 1L, 34, 34)
        }
    }

    @Test
    fun feePreviewReturnsNullForNonsenseCoins() {
        val utxos = listOf(utxo(-100L, 0), utxo(100_000_000L, 1))
        assertNull(SendFeeModel.previewAutomaticSelection(utxos, amountSompi = 10_000_000L, feeRateSompiPerGram = 1L))
    }
}
