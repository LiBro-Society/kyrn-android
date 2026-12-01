package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaWalletKey
import com.bitchat.android.kaspa.core.TransactionInput
import com.bitchat.android.kaspa.core.TransactionOutput
import com.bitchat.android.kaspa.core.TransactionResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KaspaRestHardeningTest {

    @Test
    fun transactionFeeSompiReturnsNullOnOverflowOrNegativeAmounts() {
        val overflowIn = TransactionResponse(
            transactionId = "11".repeat(32),
            inputsOrNull = listOf(
                TransactionInput("aa".repeat(32), 0, previousOutpointAmount = Long.MAX_VALUE),
                TransactionInput("bb".repeat(32), 0, previousOutpointAmount = 1L)
            ),
            outputs = listOf(TransactionOutput(100L, "00")),
            blockTime = 1_000L,
            payload = null,
            isAccepted = true
        )
        assertNull(overflowIn.feeSompi)

        val overflowOut = TransactionResponse(
            transactionId = "22".repeat(32),
            inputsOrNull = listOf(
                TransactionInput("aa".repeat(32), 0, previousOutpointAmount = Long.MAX_VALUE)
            ),
            outputs = listOf(
                TransactionOutput(Long.MAX_VALUE, "00"),
                TransactionOutput(1L, "00")
            ),
            blockTime = 1_000L,
            payload = null,
            isAccepted = true
        )
        assertNull(overflowOut.feeSompi)

        val negativeOut = TransactionResponse(
            transactionId = "33".repeat(32),
            inputsOrNull = listOf(
                TransactionInput("aa".repeat(32), 0, previousOutpointAmount = 1_000L)
            ),
            outputs = listOf(TransactionOutput(-1L, "00")),
            blockTime = 1_000L,
            payload = null,
            isAccepted = true
        )
        assertNull(negativeOut.feeSompi)
    }

    @Test
    fun sumOutputsToAddressFailsClosedOnOverflow() {
        val addr = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
        val scriptHex = KaspaAddress.getScriptPublicKey(addr)
        val tx = TransactionResponse(
            transactionId = "44".repeat(32),
            inputsOrNull = emptyList(),
            outputs = listOf(
                TransactionOutput(Long.MAX_VALUE, scriptHex, scriptPublicKeyAddress = addr),
                TransactionOutput(10L, scriptHex, scriptPublicKeyAddress = addr)
            ),
            blockTime = 1_000L,
            payload = null,
            isAccepted = true
        )
        assertEquals(0L, KaspaTipReceiptVerifier.sumOutputsToAddress(tx, addr))
    }

    @Test
    fun filterReceivedTransactionsSkipsOverflowingOutputsOrInputs() {
        val ownAddr = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
        val senderAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val ownScript = KaspaAddress.getScriptPublicKey(ownAddr)
        val overflowTx = TransactionResponse(
            transactionId = "55".repeat(32),
            inputsOrNull = listOf(
                TransactionInput("aa".repeat(32), 0, previousOutpointAddress = senderAddr, previousOutpointAmount = 1_000L)
            ),
            outputs = listOf(
                TransactionOutput(Long.MAX_VALUE, ownScript, scriptPublicKeyAddress = ownAddr),
                TransactionOutput(10L, ownScript, scriptPublicKeyAddress = ownAddr)
            ),
            blockTime = 1_000L,
            payload = null,
            isAccepted = true
        )
        val res = KaspaWalletEngine.filterReceivedTransactionsWithStatus(
            address = ownAddr,
            txs = listOf(overflowTx),
            knownSentTxIds = emptySet(),
            ownScriptHex = ownScript
        )
        assertTrue(res.records.isEmpty())
    }

    @Test
    fun pollBackoffRampsFromFiveSecondsToFiveMinutesAndAcceptedExpiresAfterOneHour() {
        assertEquals(5_000L, KaspaWalletEngine.pollBackoffMs(0))
        assertEquals(5_000L, KaspaWalletEngine.pollBackoffMs(1))
        assertEquals(10_000L, KaspaWalletEngine.pollBackoffMs(2))
        assertEquals(20_000L, KaspaWalletEngine.pollBackoffMs(3))
        assertEquals(40_000L, KaspaWalletEngine.pollBackoffMs(4))
        assertEquals(300_000L, KaspaWalletEngine.pollBackoffMs(7))
        assertEquals(300_000L, KaspaWalletEngine.pollBackoffMs(20))

        val accepted = PaymentRecord(
            id = "p1",
            txId = "aa".repeat(32),
            fromAddress = "kaspa:q1",
            toAddress = "kaspa:q2",
            amountSompi = 100_000_000L,
            feeSompi = 203_600L,
            status = PaymentStatus.ACCEPTED,
            createdAtMs = 1_000L,
            updatedAtMs = 2_000L,
            acceptedAtMs = 2_000L
        )
        assertTrue(KaspaWalletEngine.isRecordActiveForPolling(accepted, 2_000L + 59 * 60_000L))
        assertEquals(false, KaspaWalletEngine.isRecordActiveForPolling(accepted, 2_000L + 60 * 60_000L))

        val sent = accepted.copy(status = PaymentStatus.SENT, acceptedAtMs = null)
        assertTrue(KaspaWalletEngine.isRecordActiveForPolling(sent, 2_000L + 120 * 60_000L))
    }
}
