package app.kyrn.kaspa

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.kaspa.core.BalanceResponse
import app.kyrn.kaspa.core.FeeBucket
import app.kyrn.kaspa.core.FeeEstimateResponse
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.KaspaTransactionId
import app.kyrn.kaspa.core.KaspaWalletKey
import app.kyrn.kaspa.core.Outpoint
import app.kyrn.kaspa.core.PostTransactionResponse
import app.kyrn.kaspa.core.RawTransaction
import app.kyrn.kaspa.core.ScriptPublicKey
import app.kyrn.kaspa.core.TransactionAcceptanceResponse
import app.kyrn.kaspa.core.TransactionOutput
import app.kyrn.kaspa.core.TransactionResponse
import app.kyrn.kaspa.core.TransactionsCountResponse
import app.kyrn.kaspa.core.UtxoData
import app.kyrn.kaspa.core.UtxoEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
class KaspaWalletResubmitTest {
    private class FakeKaspaApi(
        var utxos: MutableList<UtxoEntry> = mutableListOf(),
        var offlineError: Exception? = null,
        var postHandler: ((RawTransaction) -> PostTransactionResponse)? = null
    ) : KaspaApi {
        val knownTxs = mutableMapOf<String, TransactionResponse>()
        val postedTxIds = mutableSetOf<String>()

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
        override suspend fun getTransactions(address: String, limit: Int): List<TransactionResponse> = knownTxs.values.toList()
        override suspend fun getTransactionsCount(address: String): TransactionsCountResponse = TransactionsCountResponse(knownTxs.size)

        override suspend fun postTransaction(transaction: RawTransaction): PostTransactionResponse {
            offlineError?.let { throw it }
            val txId = KaspaTransactionId.compute(transaction).lowercase()
            postedTxIds += txId
            postHandler?.let { return it(transaction) }
            knownTxs[txId] = TransactionResponse(txId, emptyList(), emptyList(), System.currentTimeMillis(), null, isAccepted = false)
            return PostTransactionResponse(txId)
        }
    }

    private val testSeedHex = "11".repeat(32)
    private val recipientAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address

    @Test
    fun `resubmitting accepted payment after 120s memory gets orphan with 404 and becomes NOT_CONFIRMED then ACCEPTED when change appears`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("3a".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        var clock = 1_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val queued = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        val changeKey = db.getPendingChangeKeysForTx(queued.txId).single()
        val changeIdx = changeKey.substringAfter(':').toInt()
        val expectedChange = 1_000_000_000L - 100_000_000L - queued.feeSompi

        clock += 180_000L
        api.offlineError = null
        api.utxos.clear()
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            throw KaspaHttpException(400, """{"error":"transaction $id is an orphan where orphan is disallowed (input already spent)"}""")
        }
        engine.refresh().getOrThrow()

        val afterResubmit = db.getPaymentByTxId(queued.txId)!!
        assertEquals(PaymentStatus.NOT_CONFIRMED, afterResubmit.status)
        assertNotNull(afterResubmit.broadcastAtMs)
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(afterResubmit))
        assertEquals(0L, engine.state.value.balanceSompi)

        api.utxos += UtxoEntry(wallet.address, Outpoint(queued.txId, changeIdx), UtxoData(expectedChange, ScriptPublicKey(spk), 5010, false))
        clock += 5_000L
        engine.refresh().getOrThrow()

        val accepted = db.getPaymentByTxId(queued.txId)!!
        assertEquals(PaymentStatus.ACCEPTED, accepted.status)
        assertEquals(expectedChange, engine.state.value.balanceSompi)
        assertTrue(accepted.inputOutpoints.all { it in db.getActiveHeldKeys(clock) })
        assertFalse(engine.spendableLocked(wallet.address, listOf(coin) + api.utxos, clock).any { KaspaWalletEngine.outpointKey(it.outpoint) in accepted.inputOutpoints })
    }

    @Test
    fun `flush rejection of already-broadcast payment keeps broadcastAtMs non-null while clean first 4xx allows new payment`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin1 = UtxoEntry(wallet.address, Outpoint("4a".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val coin2 = UtxoEntry(wallet.address, Outpoint("4b".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5001, false))
        val api = FakeKaspaApi(mutableListOf(coin1, coin2))
        var clock = 2_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val firstEver = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        val alreadyAttempted = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        KaspaPaymentLedger(db, nowMs = { clock }).markLeftPhone(alreadyAttempted.txId, atMs = clock - 1_000L)

        api.offlineError = null
        api.postHandler = { throw KaspaHttpException(400, "Rejected: mass exceeds limit") }
        clock += 5_000L
        engine.refresh().getOrThrow()

        val firstRec = db.getPaymentByTxId(firstEver.txId)!!
        assertEquals(PaymentStatus.FAILED, firstRec.status)
        assertNull(firstRec.broadcastAtMs)
        assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(firstRec))

        val prevAttemptedRec = db.getPaymentByTxId(alreadyAttempted.txId)!!
        assertEquals(PaymentStatus.FAILED, prevAttemptedRec.status)
        assertNotNull(prevAttemptedRec.broadcastAtMs)
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(prevAttemptedRec))
    }

    @Test
    fun `chained online send getting orphan twice queues offline with no-expiry holds and posts on next refresh`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin1 = UtxoEntry(wallet.address, Outpoint("5a".repeat(32), 0), UtxoData(200_000_000L, ScriptPublicKey(spk), 5000, false))
        val coin2 = UtxoEntry(wallet.address, Outpoint("5b".repeat(32), 0), UtxoData(100_000_000L, ScriptPublicKey(spk), 5001, false))
        val api = FakeKaspaApi(mutableListOf(coin1))
        var clock = 3_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        val parent = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.Sent).record
        api.knownTxs[parent.txId] = TransactionResponse(parent.txId, emptyList(), emptyList(), clock, null, isAccepted = false)
        clock += 1_000L
        api.utxos += coin2
        engine.refresh().getOrThrow()

        var orphanAttempts = 0
        val postedTxIds = mutableListOf<String>()
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            orphanAttempts++
            throw KaspaHttpException(400, """{"error":"transaction $id is an orphan where orphan is disallowed"}""")
        }

        val outcome = engine.sendPayment(recipientAddr, 150_000_000L)

        assertTrue("Expected QueuedOffline rather than Failed, got $outcome", outcome is SendOutcome.QueuedOffline)
        assertEquals(2, orphanAttempts)
        val queuedRec = (outcome as SendOutcome.QueuedOffline).record
        assertEquals(PaymentStatus.SIGNED_OFFLINE, queuedRec.status)
        assertNotNull(queuedRec.broadcastAtMs)
        assertNotNull(queuedRec.rawTxJson)
        val coin2Key = "${coin2.outpoint.transactionId}:0"
        assertTrue(coin2Key in queuedRec.inputOutpoints)

        clock += 121_000L
        assertTrue(db.getActiveHeldKeys(clock).contains(coin2Key))
        assertTrue(db.getActiveHeldKeys(clock + 86_400_000L).contains(coin2Key))
        engine.loadSnapshotFromDisk()
        assertFalse(engine.state.value.spendableUtxos.any { KaspaWalletEngine.outpointKey(it.outpoint) == coin2Key })

        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            postedTxIds += id
            api.knownTxs[id] = TransactionResponse(id, emptyList(), emptyList(), clock, null, isAccepted = false)
            PostTransactionResponse(id)
        }
        clock += 5_000L
        engine.refresh().getOrThrow()

        assertTrue(queuedRec.txId in postedTxIds)
        assertEquals(PaymentStatus.SENT, db.getPaymentByTxId(queuedRec.txId)!!.status)
    }
}
