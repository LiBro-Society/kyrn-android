package com.bitchat.android.kaspa

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.kaspa.core.BalanceResponse
import com.bitchat.android.kaspa.core.FeeBucket
import com.bitchat.android.kaspa.core.FeeEstimateResponse
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaTransactionId
import com.bitchat.android.kaspa.core.KaspaWalletKey
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.PostTransactionResponse
import com.bitchat.android.kaspa.core.RawTransaction
import com.bitchat.android.kaspa.core.ScriptPublicKey
import com.bitchat.android.kaspa.core.TransactionAcceptanceResponse
import com.bitchat.android.kaspa.core.TransactionOutput
import com.bitchat.android.kaspa.core.TransactionResponse
import com.bitchat.android.kaspa.core.TransactionsCountResponse
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
class KaspaWalletPostSubmitTest {

    private class PostSubmitFailingLedger(
        db: KaspaDatabase,
        nowMs: () -> Long,
        var failNextSentTransition: Boolean = false
    ) : KaspaPaymentLedger(db, nowMs) {
        override fun transition(
            txId: String,
            to: PaymentStatus,
            reason: PaymentEndReason?,
            edit: (PaymentRecord) -> PaymentRecord
        ): PaymentRecord {
            if (failNextSentTransition && to == PaymentStatus.SENT) {
                failNextSentTransition = false
                throw IllegalStateException("simulated post-submit DB failure")
            }
            return super.transition(txId, to, reason, edit)
        }
    }

    private class SimpleFakeApi(
        var utxos: MutableList<UtxoEntry> = mutableListOf(),
        var offlineError: Exception? = null
    ) : KaspaApi {
        val knownTxs = mutableMapOf<String, TransactionResponse>()
        val postedTxIds = mutableSetOf<String>()
        val postedTxs = mutableListOf<RawTransaction>()

        override suspend fun getBalance(address: String): BalanceResponse {
            offlineError?.let { throw it }
            return BalanceResponse(address, utxos.filter { it.address.equals(address, ignoreCase = true) }.sumOf { it.utxoEntry.amount })
        }

        override suspend fun getUtxos(address: String): List<UtxoEntry> {
            offlineError?.let { throw it }
            return utxos.filter { it.address.equals(address, ignoreCase = true) }
        }

        override suspend fun getFeeEstimate(): FeeEstimateResponse {
            offlineError?.let { throw it }
            return FeeEstimateResponse(FeeBucket(100.0, 1.0), listOf(FeeBucket(100.0, 2.0)), listOf(FeeBucket(100.0, 5.0)))
        }

        override suspend fun getVirtualDaaScore(): Long = 10_000L

        override suspend fun getTransaction(txId: String): TransactionResponse? {
            val clean = txId.lowercase()
            knownTxs[clean]?.let { return it }
            if (clean !in postedTxIds) {
                val matching = utxos.filter { it.outpoint.transactionId.equals(clean, ignoreCase = true) }
                if (matching.isNotEmpty()) {
                    return TransactionResponse(
                        transactionId = clean,
                        inputsOrNull = emptyList(),
                        outputs = matching.map { u ->
                            TransactionOutput(
                                amount = u.utxoEntry.amount,
                                scriptPublicKey = u.utxoEntry.scriptPublicKey.scriptPublicKey,
                                scriptPublicKeyAddress = u.address,
                                index = u.outpoint.index,
                                scriptPublicKeyType = "pubkey"
                            )
                        },
                        blockTime = 1_000L,
                        payload = null,
                        isAccepted = true
                    )
                }
            }
            return null
        }

        override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? =
            knownTxs[txId.lowercase()]?.let { TransactionAcceptanceResponse(it.isAccepted, it.transactionId) }

        override suspend fun getTransactions(address: String, limit: Int): List<TransactionResponse> =
            knownTxs.values.toList()

        override suspend fun getTransactionsCount(address: String): TransactionsCountResponse =
            TransactionsCountResponse(knownTxs.size)

        override suspend fun postTransaction(transaction: RawTransaction): PostTransactionResponse {
            offlineError?.let { throw it }
            val txId = KaspaTransactionId.compute(transaction).lowercase()
            postedTxIds += txId
            postedTxs += transaction
            knownTxs[txId] = TransactionResponse(
                transactionId = txId,
                inputsOrNull = emptyList(),
                outputs = emptyList(),
                blockTime = System.currentTimeMillis(),
                payload = null,
                isAccepted = false
            )
            return PostTransactionResponse(txId)
        }
    }

    private val testSeedHex = "11".repeat(32)
    private val recipientAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address

    private fun readHoldReasons(db: KaspaDatabase, txId: String): List<String> {
        val rec = db.getPaymentByTxId(txId.lowercase()) ?: return emptyList()
        return if (rec.status != PaymentStatus.FAILED && rec.status != PaymentStatus.EXPIRED) {
            listOf(rec.status.name)
        } else {
            emptyList()
        }
    }

    @Test
    fun `online send bookkeeping failure keeps SENT with broadcastAtMs and SENT holds`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("a1".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = SimpleFakeApi(mutableListOf(coin))
        var clock = 1_000_000L
        val ledger = PostSubmitFailingLedger(db, nowMs = { clock })
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, ledger = ledger)
        engine.refresh().getOrThrow()

        ledger.failNextSentTransition = true
        val outcome = engine.sendPayment(recipientAddr, 100_000_000L)

        assertTrue("Expected SendOutcome.Sent even when bookkeeping threw, got $outcome", outcome is SendOutcome.Sent)
        val sent = (outcome as SendOutcome.Sent).record
        assertEquals(PaymentStatus.SENT, sent.status)
        assertNotNull(sent.broadcastAtMs)
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(sent))

        val stored = db.getPaymentByTxId(sent.txId)!!
        assertEquals(PaymentStatus.SENT, stored.status)
        assertNotNull(stored.broadcastAtMs)
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(stored))
        assertEquals(listOf("SENT"), readHoldReasons(db, sent.txId))
        assertTrue(db.getActiveHeldKeys(clock + 1_000_000L).contains("${"a1".repeat(32)}:0"))
    }

    @Test
    fun `flush bookkeeping failure keeps SENT with broadcastAtMs and SENT holds`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("b2".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = SimpleFakeApi(mutableListOf(coin))
        var clock = 2_000_000L
        val ledger = PostSubmitFailingLedger(db, nowMs = { clock })
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, ledger = ledger)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val queued = engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline

        api.offlineError = null
        clock += 10_000L
        ledger.failNextSentTransition = true
        engine.refresh().getOrThrow()

        val stored = db.getPaymentByTxId(queued.record.txId)!!
        assertEquals(PaymentStatus.SENT, stored.status)
        assertNotNull(stored.broadcastAtMs)
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(stored))
        assertEquals(listOf("SENT"), readHoldReasons(db, queued.record.txId))
        assertTrue(db.getActiveHeldKeys(clock + 1_000_000L).contains("${"b2".repeat(32)}:0"))
    }

    @Test
    fun `throwing onTipAccepted leaves tipPublished false, polls remaining payments, and retries later`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin1 = UtxoEntry(wallet.address, Outpoint("c1".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val coin2 = UtxoEntry(wallet.address, Outpoint("c2".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = SimpleFakeApi(mutableListOf(coin1, coin2))
        var clock = 3_000_000L
        var failForTxId: String? = null
        val engine = KaspaWalletEngine(
            db = db,
            api = api,
            walletProvider = { wallet },
            onTipAccepted = { rec ->
                if (rec.txId == failForTxId) {
                    throw RuntimeException("simulated nostr publish error")
                }
                true
            },
            nowMs = { clock },
            lookupCheckDelayMs = 0L
        )
        engine.refresh().getOrThrow()

        val p1 = (engine.sendPayment(recipientAddr, 100_000_000L, tipPostId = "post1", tipRecipientPubkey = "aa".repeat(32)) as SendOutcome.Sent).record
        val p2 = (engine.sendPayment(recipientAddr, 100_000_000L, tipPostId = "post2", tipRecipientPubkey = "bb".repeat(32)) as SendOutcome.Sent).record

        failForTxId = p1.txId
        api.knownTxs[p1.txId] = TransactionResponse(p1.txId, emptyList(), emptyList(), clock, null, isAccepted = true, acceptingBlockTime = null)
        api.knownTxs[p2.txId] = TransactionResponse(p2.txId, emptyList(), emptyList(), clock, null, isAccepted = true, acceptingBlockTime = null)
        api.utxos.clear()

        engine.refresh().getOrThrow()

        val afterFirstPoll1 = db.getPaymentByTxId(p1.txId)!!
        val afterFirstPoll2 = db.getPaymentByTxId(p2.txId)!!
        assertEquals(PaymentStatus.ACCEPTED, afterFirstPoll1.status)
        assertFalse(afterFirstPoll1.tipPublished)
        assertEquals(PaymentStatus.ACCEPTED, afterFirstPoll2.status)
        assertTrue(afterFirstPoll2.tipPublished)

        // Next poll recovers and publishes p1's tip receipt cleanly.
        failForTxId = null
        clock += 5_000L
        engine.refresh().getOrThrow()
        assertTrue(db.getPaymentByTxId(p1.txId)!!.tipPublished)
    }
}
