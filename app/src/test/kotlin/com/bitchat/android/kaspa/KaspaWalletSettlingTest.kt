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
import com.bitchat.android.kaspa.core.TransactionInput
import com.bitchat.android.kaspa.core.TransactionOutput
import com.bitchat.android.kaspa.core.TransactionResponse
import com.bitchat.android.kaspa.core.TransactionsCountResponse
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import com.google.gson.Gson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
class KaspaWalletSettlingTest {

    private class FakeKaspaApi(
        var utxos: MutableList<UtxoEntry> = mutableListOf(),
        var offlineError: Exception? = null,
        var postHandler: ((RawTransaction) -> PostTransactionResponse)? = null
    ) : KaspaApi {
        val knownTxs = mutableMapOf<String, TransactionResponse>()
        val postedTxIds = mutableSetOf<String>()
        var getTransactionsCalls = 0
        var getTransactionsHandler: (suspend (String, Int) -> List<TransactionResponse>)? = null
        var getTransactionsCountHandler: ((String) -> TransactionsCountResponse)? = null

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
        override suspend fun getTransactions(address: String, limit: Int): List<TransactionResponse> {
            getTransactionsCalls++
            getTransactionsHandler?.let { return it(address, limit) }
            return knownTxs.values.toList()
        }
        override suspend fun getTransactionsCount(address: String): TransactionsCountResponse {
            getTransactionsCountHandler?.let { return it(address) }
            return TransactionsCountResponse(knownTxs.size)
        }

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
    fun `offline received coin spent elsewhere with orphan rejection expires and releases other inputs and change`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val spentElsewhereCoin = UtxoEntry(wallet.address, Outpoint("1a".repeat(32), 0), UtxoData(100_000_000L, ScriptPublicKey(spk), 5000, false))
        val stillLiveCoin = UtxoEntry(wallet.address, Outpoint("1b".repeat(32), 0), UtxoData(200_000_000L, ScriptPublicKey(spk), 5001, false))
        val api = FakeKaspaApi(mutableListOf(spentElsewhereCoin, stillLiveCoin))
        var clock = 1_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val queued = engine.sendPayment(recipientAddr, 250_000_000L) as SendOutcome.QueuedOffline
        assertEquals(2, queued.record.inputOutpoints.size)
        assertTrue(db.getPendingChangeKeysForTx(queued.record.txId).isNotEmpty())

        // Back online: spentElsewhereCoin is gone, stillLiveCoin is still on chain, node gives exact orphan error.
        api.offlineError = null
        api.utxos.removeAll { it.outpoint.transactionId == "1a".repeat(32) }
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            throw KaspaHttpException(400, "transaction $id is an orphan where orphan is disallowed")
        }
        clock += 5_000L
        engine.refresh().getOrThrow()

        val rec = db.getPaymentByTxId(queued.record.txId)!!
        assertEquals(PaymentStatus.EXPIRED, rec.status)
        assertEquals(KaspaWalletEngine.SPENT_ELSEWHERE_MESSAGE, rec.statusDetail)
        assertTrue(db.getPendingChangeKeysForTx(rec.txId).isEmpty())
        assertTrue(db.getActiveHeldKeys(clock).isEmpty())
        assertEquals(200_000_000L, engine.state.value.balanceSompi)
    }

    @Test
    fun `two inputs one spent elsewhere with 404 after grace marks EXPIRED and frees live input`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val u1 = UtxoEntry(wallet.address, Outpoint("2a".repeat(32), 0), UtxoData(100_000_000L, ScriptPublicKey(spk), 5000, false))
        val u2 = UtxoEntry(wallet.address, Outpoint("2b".repeat(32), 0), UtxoData(200_000_000L, ScriptPublicKey(spk), 5001, false))
        val api = FakeKaspaApi(mutableListOf(u1, u2))
        var clock = 2_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine.refresh().getOrThrow()

        val sent = engine.sendPayment(recipientAddr, 250_000_000L) as SendOutcome.Sent
        assertEquals(2, sent.record.inputOutpoints.size)

        // After 5+ min: txid returns 404, u1 is gone, u2 is live.
        clock += KaspaWalletEngine.UNKNOWN_GRACE_PERIOD_MS + 1_000L
        api.knownTxs.clear()
        api.utxos.clear()
        api.utxos += u2
        engine.refresh().getOrThrow()

        val rec = db.getPaymentByTxId(sent.record.txId)!!
        assertEquals(PaymentStatus.EXPIRED, rec.status)
        assertEquals(KaspaWalletEngine.SPENT_ELSEWHERE_MESSAGE, rec.statusDetail)
        assertTrue(db.getActiveHeldKeys(clock).isEmpty())
        assertEquals(200_000_000L, engine.state.value.balanceSompi)
    }

    @Test
    fun `all inputs gone and change outpoint listed in getUtxos marks ACCEPTED`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val u1 = UtxoEntry(wallet.address, Outpoint("3a".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(u1))
        var clock = 3_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val queued = engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline
        val changeOutpointKey = db.getPendingChangeKeysForTx(queued.record.txId).single()
        val changeIdx = changeOutpointKey.substringAfter(':').toInt()

        // Mark NOT_CONFIRMED after 404 and all inputs gone (before change appears).
        api.offlineError = null
        api.postHandler = { tx -> PostTransactionResponse(KaspaTransactionId.compute(tx).lowercase()) }
        api.utxos.clear()
        engine.refresh().getOrThrow()
        clock += KaspaWalletEngine.UNKNOWN_GRACE_PERIOD_MS + 1_000L
        engine.refresh().getOrThrow()
        assertEquals(PaymentStatus.NOT_CONFIRMED, db.getPaymentByTxId(queued.record.txId)!!.status)
        assertEquals(0L, engine.state.value.balanceSompi)

        // Later poll: txid lookup still 404, but change outpoint appears in getUtxos -> ACCEPTED!
        val changeOnChain = UtxoEntry(
            wallet.address,
            Outpoint(queued.record.txId, changeIdx),
            UtxoData(899_900_000L, ScriptPublicKey(spk), 5010, false)
        )
        api.utxos += changeOnChain
        clock += 10_000L
        engine.refresh().getOrThrow()

        val finalRec = db.getPaymentByTxId(queued.record.txId)!!
        assertEquals(PaymentStatus.ACCEPTED, finalRec.status)
        assertTrue(finalRec.inputOutpoints.all { it in db.getActiveHeldKeys(clock) })
        assertFalse(engine.spendableLocked(wallet.address, listOf(u1, changeOnChain), clock).any { it.outpoint.transactionId == u1.outpoint.transactionId })
        assertEquals(899_900_000L, engine.state.value.balanceSompi)
    }

    @Test
    fun `all inputs gone with nothing found hides change while NOT_CONFIRMED and expires after 24h`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val u1 = UtxoEntry(wallet.address, Outpoint("4a".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(u1))
        var clock = 4_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val queued = engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline
        assertTrue(engine.state.value.balanceSompi > 0L)

        api.offlineError = null
        api.postHandler = { tx -> PostTransactionResponse(KaspaTransactionId.compute(tx).lowercase()) }
        engine.refresh().getOrThrow()
        val broadcastTime = clock

        // After grace with all inputs gone and nothing found -> NOT_CONFIRMED, change NOT counted in balance.
        clock = broadcastTime + KaspaWalletEngine.UNKNOWN_GRACE_PERIOD_MS + 1_000L
        api.utxos.clear()
        engine.refresh().getOrThrow()
        assertEquals(PaymentStatus.NOT_CONFIRMED, db.getPaymentByTxId(queued.record.txId)!!.status)
        assertEquals(0L, engine.state.value.balanceSompi)

        // Still NOT_CONFIRMED at 23h, expires cleanly at 24h with change deleted.
        clock = broadcastTime + 23 * 60 * 60_000L
        engine.refresh().getOrThrow()
        assertEquals(PaymentStatus.NOT_CONFIRMED, db.getPaymentByTxId(queued.record.txId)!!.status)

        clock = broadcastTime + KaspaWalletEngine.NOT_CONFIRMED_EXPIRY_MS + 1_000L
        engine.refresh().getOrThrow()
        assertEquals(PaymentStatus.EXPIRED, db.getPaymentByTxId(queued.record.txId)!!.status)
        assertTrue(db.getPendingChangeKeysForTx(queued.record.txId).isEmpty())
    }

    @Test
    fun `queued child of confirmed parent with unindexed change stays queued on orphan rejection`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val u1 = UtxoEntry(wallet.address, Outpoint("5a".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(u1))
        var clock = 5_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val parent = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        val child = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record

        // Seed parent as CONFIRMED 1 minute ago while its change UTXO hasn't appeared in getUtxos yet.
        KaspaPaymentLedger(db, nowMs = { clock }).putForTests(
            parent.copy(status = PaymentStatus.CONFIRMED, broadcastAtMs = clock, acceptedAtMs = clock, updatedAtMs = clock)
        )
        clock += 60_000L
        api.offlineError = null
        api.utxos.clear()
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            throw KaspaHttpException(400, "transaction $id is an orphan where orphan is disallowed")
        }
        engine.refresh().getOrThrow()

        assertEquals(PaymentStatus.SIGNED_OFFLINE, db.getPaymentByTxId(child.txId)!!.status)
        assertEquals("Waiting for parent transaction", db.getPaymentByTxId(child.txId)!!.statusDetail)
    }

    @Test
    fun `failing child restores NOT_CONFIRMED parent pending change row without counting in balance`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val u1 = UtxoEntry(wallet.address, Outpoint("6a".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(u1))
        var clock = 6_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val parent = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        val child = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record

        // Simulate parent becoming NOT_CONFIRMED while child rejects cleanly with a non-orphan 400 error.
        KaspaPaymentLedger(db, nowMs = { clock }).putForTests(
            parent.copy(status = PaymentStatus.NOT_CONFIRMED, broadcastAtMs = clock, updatedAtMs = clock)
        )
        api.offlineError = null
        api.utxos.clear()
        api.postHandler = { throw KaspaHttpException(400, "fee below minimum") }
        clock += 10_000L
        engine.refresh().getOrThrow()

        assertEquals(PaymentStatus.FAILED, db.getPaymentByTxId(child.txId)!!.status)
        val parentAfter = db.getPaymentByTxId(parent.txId)!!
        assertEquals(PaymentStatus.NOT_CONFIRMED, parentAfter.status)
        assertTrue(parentAfter.changeUtxo?.outpoint?.transactionId.equals(parent.txId, ignoreCase = true))
        assertFalse(db.getActiveHeldKeys(clock).contains(KaspaWalletEngine.outpointKey(parentAfter.changeUtxo!!.outpoint)))
        assertTrue(db.getPendingChange(wallet.address, clock).isEmpty())
        assertEquals(0L, engine.state.value.balanceSompi)
    }

    @Test
    fun `chained SENT child waiting on unaccepted SENT parent stays SENT with holds kept then reposts when parent lands`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin1 = UtxoEntry(wallet.address, Outpoint("7a".repeat(32), 0), UtxoData(200_000_000L, ScriptPublicKey(spk), 5000, false))
        val coin2 = UtxoEntry(wallet.address, Outpoint("7b".repeat(32), 0), UtxoData(100_000_000L, ScriptPublicKey(spk), 5001, false))
        val api = FakeKaspaApi(mutableListOf(coin1))
        var clock = 7_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine.refresh().getOrThrow()

        val parent = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.Sent).record
        val parentChangeKey = "${parent.txId}:1"
        val parentChangeAmount = 200_000_000L - 100_000_000L - parent.feeSompi

        // Add a second received coin and send a child requiring both parent change and coin2.
        clock += 1_000L
        api.utxos += coin2
        engine.refresh().getOrThrow()
        val child = (engine.sendPayment(recipientAddr, 150_000_000L) as SendOutcome.Sent).record
        assertEquals(2, child.inputOutpoints.size)
        assertTrue(parentChangeKey in child.inputOutpoints)
        assertTrue("${coin2.outpoint.transactionId}:0" in child.inputOutpoints)

        // 6 minutes later: both give 404 (REST mempool invisible), parent change not in getUtxos, coin1 & coin2 live.
        clock += 6 * 60_000L
        api.knownTxs.clear()
        val repostedIds = mutableListOf<String>()
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            repostedIds += id
            PostTransactionResponse(id)
        }
        engine.refresh().getOrThrow()

        val childAfterWait = db.getPaymentByTxId(child.txId)!!
        assertEquals(PaymentStatus.SENT, childAfterWait.status)
        assertTrue(repostedIds.none { it == child.txId })
        assertTrue(db.getActiveHeldKeys(clock).contains("${coin2.outpoint.transactionId}:0"))
        assertFalse(engine.state.value.spendableUtxos.any { it.outpoint.transactionId == coin2.outpoint.transactionId })

        // Now parent is accepted and its change outpoint appears in getUtxos; child still 404s -> child re-posts!
        api.knownTxs[parent.txId] = TransactionResponse(parent.txId, emptyList(), emptyList(), clock, null, isAccepted = true)
        api.utxos.removeAll { it.outpoint.transactionId == coin1.outpoint.transactionId }
        api.utxos += UtxoEntry(wallet.address, Outpoint(parent.txId, 1), UtxoData(parentChangeAmount, ScriptPublicKey(spk), 5010, false))
        repostedIds.clear()
        clock += 10_000L
        engine.refresh().getOrThrow()

        assertEquals(PaymentStatus.ACCEPTED, db.getPaymentByTxId(parent.txId)!!.status)
        assertEquals(PaymentStatus.SENT, db.getPaymentByTxId(child.txId)!!.status)
        assertEquals(listOf(child.txId), repostedIds)
        assertTrue(db.getActiveHeldKeys(clock).contains(parentChangeKey))
        assertTrue(db.getActiveHeldKeys(clock).contains("${coin2.outpoint.transactionId}:0"))
    }

    @Test
    fun `24h NOT_CONFIRMED timeout without change marks EXPIRED and disables Make a new payment`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("8a".repeat(32), 0), UtxoData(100_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        var clock = 8_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine.refresh().getOrThrow()

        // Sweep full coin using exact 1-output fee so there is zero change output.
        val recipientScriptLen = KaspaAddress.getScriptPublicKey(recipientAddr).length / 2
        val feeNoChange = com.bitchat.android.kaspa.core.KaspaMass.calculateFee(
            com.bitchat.android.kaspa.core.KaspaMass.calculateMass(
                numInputs = 1,
                outputScriptLens = listOf(recipientScriptLen),
                payloadSize = 0
            ),
            100L
        )
        val sent = (engine.sendPayment(recipientAddr, coin.utxoEntry.amount - feeNoChange) as SendOutcome.Sent).record
        val broadcastTime = sent.broadcastAtMs!!
        assertTrue(db.getPendingChangeKeysForTx(sent.txId).isEmpty())

        // After 5+ min with all inputs gone -> NOT_CONFIRMED; after 24h -> EXPIRED with no new-payment option.
        api.knownTxs.clear()
        api.utxos.clear()
        clock = broadcastTime + KaspaWalletEngine.UNKNOWN_GRACE_PERIOD_MS + 1_000L
        engine.refresh().getOrThrow()
        assertEquals(PaymentStatus.NOT_CONFIRMED, db.getPaymentByTxId(sent.txId)!!.status)

        clock = broadcastTime + KaspaWalletEngine.NOT_CONFIRMED_EXPIRY_MS + 1_000L
        engine.refresh().getOrThrow()
        val expired = db.getPaymentByTxId(sent.txId)!!
        assertEquals(PaymentStatus.EXPIRED, expired.status)
        assertEquals(KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE, expired.statusDetail)
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(expired))
    }

    @Test
    fun `accepted parent over 30 min with missing change settles chained child as EXPIRED and frees other coin`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin1 = UtxoEntry(wallet.address, Outpoint("9a".repeat(32), 0), UtxoData(200_000_000L, ScriptPublicKey(spk), 5000, false))
        val coin2 = UtxoEntry(wallet.address, Outpoint("9b".repeat(32), 0), UtxoData(100_000_000L, ScriptPublicKey(spk), 5001, false))
        val api = FakeKaspaApi(mutableListOf(coin1))
        var clock = 9_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine.refresh().getOrThrow()

        val parent = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.Sent).record
        clock += 1_000L
        api.utxos += coin2
        engine.refresh().getOrThrow()
        val child = (engine.sendPayment(recipientAddr, 150_000_000L) as SendOutcome.Sent).record
        assertEquals(2, child.inputOutpoints.size)

        // Parent becomes ACCEPTED naturally via refresh while its change is spent elsewhere
        // (so getUtxos never lists parent's change), and child returns 404.
        api.knownTxs.clear()
        api.knownTxs[parent.txId] = TransactionResponse(parent.txId, emptyList(), emptyList(), clock, null, isAccepted = true)
        api.utxos.clear()
        api.utxos += coin2
        clock += 1_000L
        engine.refresh().getOrThrow()
        val acceptedParent = db.getPaymentByTxId(parent.txId)!!
        assertEquals(PaymentStatus.ACCEPTED, acceptedParent.status)
        val acceptedAt = acceptedParent.updatedAtMs

        // Within 30 min grace -> child still waits as SENT.
        clock = acceptedAt + 10 * 60_000L
        engine.refresh().getOrThrow()
        assertEquals(PaymentStatus.SENT, db.getPaymentByTxId(child.txId)!!.status)

        // Past 30 min since parent became ACCEPTED -> child expires ("spent elsewhere") and frees coin2.
        clock = acceptedAt + KaspaWalletEngine.CONFIRMED_PARENT_GRACE_MS + 1_000L
        engine.refresh().getOrThrow()

        val settledChild = db.getPaymentByTxId(child.txId)!!
        assertEquals(PaymentStatus.EXPIRED, settledChild.status)
        assertEquals(KaspaWalletEngine.SPENT_ELSEWHERE_MESSAGE, settledChild.statusDetail)
        assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(settledChild))
        assertFalse(db.getActiveHeldKeys(clock).contains("${coin2.outpoint.transactionId}:0"))
        assertEquals(coin2.utxoEntry.amount, engine.state.value.balanceSompi)
    }

    @Test
    fun `chained child waiting over 24h after broadcastAtMs leaves parent wait and settles normally`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin1 = UtxoEntry(wallet.address, Outpoint("aa".repeat(32), 0), UtxoData(200_000_000L, ScriptPublicKey(spk), 5000, false))
        val coin2 = UtxoEntry(wallet.address, Outpoint("ab".repeat(32), 0), UtxoData(100_000_000L, ScriptPublicKey(spk), 5001, false))
        val api = FakeKaspaApi(mutableListOf(coin1))
        var clock = 10_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine.refresh().getOrThrow()

        val parent = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.Sent).record
        clock += 1_000L
        api.utxos += coin2
        engine.refresh().getOrThrow()
        val child = (engine.sendPayment(recipientAddr, 150_000_000L) as SendOutcome.Sent).record
        val childBroadcastAt = child.broadcastAtMs!!

        // Even if parent stays NOT_CONFIRMED with no change indexed, after 24h from child's broadcastAtMs
        // the child runs normal settling -> EXPIRED (partial spend) and coin2 becomes spendable.
        api.knownTxs.clear()
        api.utxos.clear()
        api.utxos += coin2
        KaspaPaymentLedger(db, nowMs = { clock }).putForTests(
            parent.copy(status = PaymentStatus.NOT_CONFIRMED, broadcastAtMs = clock - 10_000L, updatedAtMs = clock)
        )
        clock = childBroadcastAt + KaspaWalletEngine.NOT_CONFIRMED_EXPIRY_MS + 1_000L
        engine.refresh().getOrThrow()

        val settledChild = db.getPaymentByTxId(child.txId)!!
        assertEquals(PaymentStatus.EXPIRED, settledChild.status)
        assertEquals(PaymentEndReason.UNCERTAIN, settledChild.endReason)
        assertEquals(KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE, settledChild.statusDetail)
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(settledChild))
        assertFalse(db.getActiveHeldKeys(clock).contains("${coin2.outpoint.transactionId}:0"))
        assertEquals(coin2.utxoEntry.amount, engine.state.value.balanceSompi)
    }

    @Test
    fun `single coin offline queued payment with orphan reject and accepted competing spend expires as spent elsewhere`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coinTxId = "c1".repeat(32)
        val coin = UtxoEntry(wallet.address, Outpoint(coinTxId, 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        var clock = 11_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val queued = engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline
        assertEquals(PaymentStatus.SIGNED_OFFLINE, queued.record.status)
        assertNull(queued.record.handedOffAtMs)

        // Back online: coin was already spent by another wallet; node answers orphan and REST lookup is 404.
        api.offlineError = null
        api.utxos.clear()
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            throw KaspaHttpException(400, "Rejected transaction $id: transaction $id is an orphan")
        }
        val competingTx = TransactionResponse(
            transactionId = "d1".repeat(32),
            inputsOrNull = listOf(TransactionInput(previousOutpointHash = coinTxId.uppercase(), previousOutpointIndex = 0)),
            outputs = emptyList(),
            blockTime = clock,
            payload = null,
            acceptingBlockTime = clock,
            isAccepted = true
        )
        api.getTransactionsHandler = { _, _ -> listOf(competingTx) }
        clock += 5_000L
        engine.refresh().getOrThrow()

        val rec = db.getPaymentByTxId(queued.record.txId)!!
        assertEquals(PaymentStatus.EXPIRED, rec.status)
        assertEquals(PaymentEndReason.SPENT_ELSEWHERE, rec.endReason)
        assertEquals("Another wallet already spent it", rec.statusDetail)
        assertNull(rec.rawTxJson)
        assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(rec))
        assertTrue(db.getActiveHeldKeys(clock).isEmpty())
        assertTrue(db.getPendingChangeKeysForTx(rec.txId).isEmpty())
        assertEquals(0L, engine.state.value.balanceSompi)
        assertEquals(1, api.getTransactionsCalls)
    }

    @Test
    fun `handed off single coin offline payment with accepted competing spend expires without clearing leftPhone`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coinTxId = "c2".repeat(32)
        val coin = UtxoEntry(wallet.address, Outpoint(coinTxId, 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        var clock = 12_000_000L
        var clearLeftPhoneCalls = 0
        val trackingLedger = object : KaspaPaymentLedger(db, nowMs = { clock }) {
            override fun clearLeftPhoneNeverConnected(
                txId: String,
                edit: (PaymentRecord) -> PaymentRecord
            ): PaymentRecord {
                clearLeftPhoneCalls++
                return super.clearLeftPhoneNeverConnected(txId, edit)
            }
        }
        val engine = KaspaWalletEngine(
            db = db,
            api = api,
            walletProvider = { wallet },
            nowMs = { clock },
            lookupCheckDelayMs = 0L,
            orphanWaitDelayMs = 0L,
            ledger = trackingLedger
        )
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val queued = engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline
        clock += 1_000L
        engine.markPaymentHandedOff(queued.record.txId, clock)

        api.offlineError = null
        api.utxos.clear()
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            throw KaspaHttpException(400, "Rejected transaction $id: transaction $id is an orphan")
        }
        val competingTx = TransactionResponse(
            transactionId = "d2".repeat(32),
            inputsOrNull = listOf(TransactionInput(previousOutpointHash = coinTxId, previousOutpointIndex = 0)),
            outputs = emptyList(),
            blockTime = clock,
            payload = null,
            acceptingBlockTime = clock,
            isAccepted = true
        )
        api.getTransactionsHandler = { _, _ -> listOf(competingTx) }
        clock += 5_000L
        engine.refresh().getOrThrow()

        val rec = db.getPaymentByTxId(queued.record.txId)!!
        assertEquals(0, clearLeftPhoneCalls)
        assertEquals(PaymentStatus.EXPIRED, rec.status)
        assertEquals(PaymentEndReason.SPENT_ELSEWHERE, rec.endReason)
        assertEquals("Another wallet already spent it", rec.statusDetail)
        assertNull(rec.rawTxJson)
        assertNotNull(rec.handedOffAtMs)
        assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(rec))
    }

    @Test
    fun `handed off offline payment with unaccepted competing tx in history stays NOT_CONFIRMED`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coinTxId = "c3".repeat(32)
        val coin = UtxoEntry(wallet.address, Outpoint(coinTxId, 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        var clock = 13_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val queued = engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline
        clock += 1_000L
        engine.markPaymentHandedOff(queued.record.txId, clock)

        api.offlineError = null
        api.utxos.clear()
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            throw KaspaHttpException(400, "Rejected transaction $id: transaction $id is an orphan")
        }
        val unacceptedFalse = TransactionResponse(
            transactionId = "d3".repeat(32),
            inputsOrNull = listOf(TransactionInput(previousOutpointHash = coinTxId, previousOutpointIndex = 0)),
            outputs = emptyList(),
            blockTime = clock,
            payload = null,
            isAccepted = false
        )
        val unacceptedNull = TransactionResponse(
            transactionId = "d4".repeat(32),
            inputsOrNull = listOf(TransactionInput(previousOutpointHash = coinTxId, previousOutpointIndex = 0)),
            outputs = emptyList(),
            blockTime = clock,
            payload = null,
            isAccepted = null
        )
        api.getTransactionsHandler = { _, _ -> listOf(unacceptedFalse, unacceptedNull) }
        clock += 5_000L
        engine.refresh().getOrThrow()

        val rec = db.getPaymentByTxId(queued.record.txId)!!
        assertEquals(PaymentStatus.NOT_CONFIRMED, rec.status)
        assertNull(rec.endReason)
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(rec))
    }

    @Test
    fun `offline queued payment with orphan reject and no matching history stays NOT_CONFIRMED`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coinTxId = "c4".repeat(32)
        val coin = UtxoEntry(wallet.address, Outpoint(coinTxId, 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        var clock = 14_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val queued = engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline

        api.offlineError = null
        api.utxos.clear()
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            throw KaspaHttpException(400, "Rejected transaction $id: transaction $id is an orphan")
        }
        api.getTransactionsHandler = { _, _ -> emptyList() }
        clock += 5_000L
        engine.refresh().getOrThrow()

        val recEmpty = db.getPaymentByTxId(queued.record.txId)!!
        assertEquals(PaymentStatus.NOT_CONFIRMED, recEmpty.status)
        assertNull(recEmpty.endReason)
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(recEmpty))

        val unrelatedTx = TransactionResponse(
            transactionId = "d5".repeat(32),
            inputsOrNull = listOf(TransactionInput(previousOutpointHash = "ee".repeat(32), previousOutpointIndex = 0)),
            outputs = emptyList(),
            blockTime = clock,
            payload = null,
            acceptingBlockTime = clock,
            isAccepted = true
        )
        api.getTransactionsHandler = { _, _ -> listOf(unrelatedTx) }
        clock += 10_000L
        engine.refresh().getOrThrow()

        val recUnrelated = db.getPaymentByTxId(queued.record.txId)!!
        assertEquals(PaymentStatus.NOT_CONFIRMED, recUnrelated.status)
        assertNull(recUnrelated.endReason)
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(recUnrelated))
    }

    @Test
    fun `history holding unrelated tx and our own accepted tx marks ACCEPTED never SPENT_ELSEWHERE and retries unpublished tip`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)

        // Case A: unrelated accepted tx + our own accepted tx with acceptingBlockTime -> ACCEPTED (never straight to CONFIRMED so unpublished tips retry).
        val dbConfirmed = KaspaDatabase.createInMemoryForTests(ctx)
        val coin1TxId = "c5".repeat(32)
        val coin1 = UtxoEntry(wallet.address, Outpoint(coin1TxId, 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api1 = FakeKaspaApi(mutableListOf(coin1))
        var clock1 = 15_000_000L
        var tipAttempts = 0
        var allowTipPublish = false
        val engine1 = KaspaWalletEngine(
            db = dbConfirmed,
            api = api1,
            walletProvider = { wallet },
            onTipAccepted = { tipAttempts++; allowTipPublish },
            nowMs = { clock1 },
            lookupCheckDelayMs = 0L,
            orphanWaitDelayMs = 0L
        )
        engine1.refresh().getOrThrow()

        api1.offlineError = UnknownHostException("offline")
        val queued1 = engine1.sendPayment(recipientAddr, 100_000_000L, tipRecipientPubkey = "ab".repeat(32)) as SendOutcome.QueuedOffline

        api1.offlineError = null
        api1.utxos.clear()
        api1.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            throw KaspaHttpException(400, "Rejected transaction $id: transaction $id is an orphan")
        }
        val unrelatedTx = TransactionResponse(
            transactionId = "d6".repeat(32),
            inputsOrNull = listOf(TransactionInput(previousOutpointHash = "ef".repeat(32), previousOutpointIndex = 0)),
            outputs = emptyList(),
            blockTime = clock1,
            payload = null,
            acceptingBlockTime = clock1,
            isAccepted = true
        )
        val ownConfirmedTx = TransactionResponse(
            transactionId = queued1.record.txId.uppercase(),
            inputsOrNull = listOf(TransactionInput(previousOutpointHash = coin1TxId, previousOutpointIndex = 0)),
            outputs = emptyList(),
            blockTime = clock1,
            payload = null,
            acceptingBlockTime = clock1,
            isAccepted = true
        )
        api1.getTransactionsHandler = { _, _ -> listOf(unrelatedTx, ownConfirmedTx) }
        clock1 += 5_000L
        engine1.refresh().getOrThrow()

        val rec1 = dbConfirmed.getPaymentByTxId(queued1.record.txId)!!
        assertEquals(PaymentStatus.ACCEPTED, rec1.status)
        assertFalse(rec1.tipPublished)
        assertEquals(1, tipAttempts)
        assertNull(rec1.endReason)
        assertNull(rec1.statusDetail)
        assertNull(rec1.rawTxJson)

        // Normal poll later promotes ACCEPTED -> CONFIRMED and retries the unpublished tip.
        allowTipPublish = true
        api1.knownTxs[queued1.record.txId] = ownConfirmedTx
        clock1 += 5_000L
        engine1.refresh().getOrThrow()

        val rec1Confirmed = dbConfirmed.getPaymentByTxId(queued1.record.txId)!!
        assertEquals(PaymentStatus.CONFIRMED, rec1Confirmed.status)
        assertTrue(rec1Confirmed.tipPublished)
        assertEquals(2, tipAttempts)

        // Case B: competing entry listed BEFORE our own accepted tx without acceptingBlockTime -> ACCEPTED (list order safe).
        val dbAccepted = KaspaDatabase.createInMemoryForTests(ctx)
        val coin2TxId = "c6".repeat(32)
        val coin2 = UtxoEntry(wallet.address, Outpoint(coin2TxId, 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api2 = FakeKaspaApi(mutableListOf(coin2))
        var clock2 = 15_500_000L
        val engine2 = KaspaWalletEngine(dbAccepted, api2, { wallet }, nowMs = { clock2 }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine2.refresh().getOrThrow()

        api2.offlineError = UnknownHostException("offline")
        val queued2 = engine2.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline

        api2.offlineError = null
        api2.utxos.clear()
        api2.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            throw KaspaHttpException(400, "Rejected transaction $id: transaction $id is an orphan")
        }
        val listedFirstTx = TransactionResponse(
            transactionId = "d7".repeat(32),
            inputsOrNull = listOf(TransactionInput(previousOutpointHash = coin2TxId, previousOutpointIndex = 0)),
            outputs = emptyList(),
            blockTime = clock2,
            payload = null,
            isAccepted = true
        )
        val ownAcceptedTx = TransactionResponse(
            transactionId = queued2.record.txId,
            inputsOrNull = listOf(TransactionInput(previousOutpointHash = coin2TxId, previousOutpointIndex = 0)),
            outputs = emptyList(),
            blockTime = clock2,
            payload = null,
            acceptingBlockTime = null,
            isAccepted = true
        )
        api2.getTransactionsHandler = { _, _ -> listOf(listedFirstTx, ownAcceptedTx) }
        clock2 += 5_000L
        engine2.refresh().getOrThrow()

        val rec2 = dbAccepted.getPaymentByTxId(queued2.record.txId)!!
        assertEquals(PaymentStatus.ACCEPTED, rec2.status)
        assertNull(rec2.endReason)
        assertNull(rec2.statusDetail)
        assertNull(rec2.rawTxJson)
    }

    @Test
    fun `history input with null previousOutpointHash causes no exception and no false match`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coinTxId = "c7".repeat(32)
        val coin = UtxoEntry(wallet.address, Outpoint(coinTxId, 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        var clock = 16_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val queued = engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline

        api.offlineError = null
        api.utxos.clear()
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            throw KaspaHttpException(400, "Rejected transaction $id: transaction $id is an orphan")
        }
        val nullInputHashTx = Gson().fromJson(
            """{"transaction_id":"${"d8".repeat(32)}","inputs":[{"previous_outpoint_hash":null,"previous_outpoint_index":0}],"outputs":[],"block_time":$clock,"payload":null,"is_accepted":true}""",
            TransactionResponse::class.java
        )
        val invalidTxIdSpend = TransactionResponse(
            transactionId = "not-a-valid-64-hex-txid",
            inputsOrNull = listOf(TransactionInput(previousOutpointHash = coinTxId, previousOutpointIndex = 0)),
            outputs = emptyList(),
            blockTime = clock,
            payload = null,
            isAccepted = true
        )
        api.getTransactionsHandler = { _, _ -> listOf(nullInputHashTx, invalidTxIdSpend) }
        clock += 5_000L
        engine.refresh().getOrThrow()

        val rec = db.getPaymentByTxId(queued.record.txId)!!
        assertEquals(PaymentStatus.NOT_CONFIRMED, rec.status)
        assertNull(rec.endReason)
    }

    @Test
    fun `wipe or generation bump while history fetch is suspended performs no ledger write`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)

        // Part A: generation bump while suspended -> row stays untouched (no transition written).
        val dbGen = KaspaDatabase.createInMemoryForTests(ctx)
        val coin1TxId = "c8".repeat(32)
        val coin1 = UtxoEntry(wallet.address, Outpoint(coin1TxId, 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api1 = FakeKaspaApi(mutableListOf(coin1))
        var clock1 = 17_000_000L
        val engine1 = KaspaWalletEngine(dbGen, api1, { wallet }, nowMs = { clock1 }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine1.refresh().getOrThrow()

        api1.offlineError = UnknownHostException("offline")
        val queued1 = engine1.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline

        api1.offlineError = null
        api1.utxos.clear()
        api1.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            throw KaspaHttpException(400, "Rejected transaction $id: transaction $id is an orphan")
        }
        val competingTx1 = TransactionResponse(
            transactionId = "d9".repeat(32),
            inputsOrNull = listOf(TransactionInput(previousOutpointHash = coin1TxId, previousOutpointIndex = 0)),
            outputs = emptyList(),
            blockTime = clock1,
            payload = null,
            acceptingBlockTime = clock1,
            isAccepted = true
        )
        val historyStarted1 = CompletableDeferred<Unit>()
        val releaseHistory1 = CompletableDeferred<Unit>()
        api1.getTransactionsHandler = { _, _ ->
            historyStarted1.complete(Unit)
            releaseHistory1.await()
            listOf(competingTx1)
        }
        val refreshJob1 = launch { engine1.refresh().getOrThrow() }
        historyStarted1.await()
        engine1.forceResetForTests()
        releaseHistory1.complete(Unit)
        refreshJob1.join()

        val afterGenBump = dbGen.getPaymentByTxId(queued1.record.txId)!!
        assertEquals(PaymentStatus.SIGNED_OFFLINE, afterGenBump.status)
        assertNull(afterGenBump.endReason)
        assertNull(afterGenBump.statusDetail)

        // Part B: full wipe while suspended -> DB and snapshot remain completely empty.
        val dbWipe = KaspaDatabase.createInMemoryForTests(ctx)
        val coin2TxId = "c9".repeat(32)
        val coin2 = UtxoEntry(wallet.address, Outpoint(coin2TxId, 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api2 = FakeKaspaApi(mutableListOf(coin2))
        var clock2 = 17_500_000L
        val engine2 = KaspaWalletEngine(dbWipe, api2, { wallet }, nowMs = { clock2 }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine2.refresh().getOrThrow()

        api2.offlineError = UnknownHostException("offline")
        engine2.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline

        api2.offlineError = null
        api2.utxos.clear()
        api2.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            throw KaspaHttpException(400, "Rejected transaction $id: transaction $id is an orphan")
        }
        val competingTx2 = TransactionResponse(
            transactionId = "da".repeat(32),
            inputsOrNull = listOf(TransactionInput(previousOutpointHash = coin2TxId, previousOutpointIndex = 0)),
            outputs = emptyList(),
            blockTime = clock2,
            payload = null,
            acceptingBlockTime = clock2,
            isAccepted = true
        )
        val historyStarted2 = CompletableDeferred<Unit>()
        val releaseHistory2 = CompletableDeferred<Unit>()
        api2.getTransactionsHandler = { _, _ ->
            historyStarted2.complete(Unit)
            releaseHistory2.await()
            listOf(competingTx2)
        }
        val refreshJob2 = launch { engine2.refresh().getOrThrow() }
        historyStarted2.await()
        engine2.wipe(dbWipe, lockTimeoutMs = 0L)
        releaseHistory2.complete(Unit)
        refreshJob2.join()

        assertTrue(dbWipe.getPayments().isEmpty())
        assertTrue(engine2.state.value.payments.isEmpty())
    }

    @Test
    fun `chained offline child spending still pending parent stays waiting for parent and never expires`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("ca".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        api.getTransactionsCountHandler = { TransactionsCountResponse(0) }
        var clock = 18_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val parent = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        clock += 1_000L
        val child = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record

        api.offlineError = null
        api.utxos.clear()
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            if (id == child.txId) {
                throw KaspaHttpException(400, "Rejected transaction $id: transaction $id is an orphan")
            }
            api.knownTxs[id] = TransactionResponse(id, emptyList(), emptyList(), clock, null, isAccepted = false)
            PostTransactionResponse(id)
        }
        clock += 5_000L
        engine.refresh().getOrThrow()

        assertEquals(PaymentStatus.SENT, db.getPaymentByTxId(parent.txId)!!.status)
        val childAfter = db.getPaymentByTxId(child.txId)!!
        assertEquals(PaymentStatus.SIGNED_OFFLINE, childAfter.status)
        assertEquals("Waiting for parent transaction", childAfter.statusDetail)
        assertNull(childAfter.endReason)
        assertNotNull(childAfter.rawTxJson)
        assertEquals(0, api.getTransactionsCalls)
    }

    @Test
    fun `5xx or timeout on first offline flush with no competing spend stays OUTCOME_UNKNOWN or NOT_CONFIRMED never EXPIRED`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)

        val verifyLostAnswer: suspend (String, Exception) -> Unit = { coinPrefix, error ->
            val db = KaspaDatabase.createInMemoryForTests(ctx)
            val coin = UtxoEntry(wallet.address, Outpoint(coinPrefix.repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
            val api = FakeKaspaApi(mutableListOf(coin))
            var clock = 19_000_000L
            val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
            engine.refresh().getOrThrow()

            api.offlineError = UnknownHostException("offline")
            val queued = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record

            api.offlineError = null
            api.utxos.clear()
            api.postHandler = { throw error }
            api.getTransactionsHandler = { _, _ -> emptyList() }
            clock += 5_000L
            engine.refresh().getOrThrow()

            val afterFlush = db.getPaymentByTxId(queued.txId)!!
            assertEquals(PaymentStatus.OUTCOME_UNKNOWN, afterFlush.status)
            assertNull(afterFlush.endReason)

            clock += KaspaWalletEngine.UNKNOWN_GRACE_PERIOD_MS + 1_000L
            engine.refresh().getOrThrow()

            val afterGrace = db.getPaymentByTxId(queued.txId)!!
            assertEquals(PaymentStatus.NOT_CONFIRMED, afterGrace.status)
            assertNull(afterGrace.endReason)
            assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(afterGrace))
        }

        verifyLostAnswer("cb", KaspaHttpException(502, "Bad Gateway"))
        verifyLostAnswer("cc", SocketTimeoutException("read timed out"))
    }

    @Test
    fun `normal refresh with no stuck payment makes no extra history call and stuck pass fetches at most once`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)

        // Normal refreshes make zero extra getTransactions calls.
        val dbNormal = KaspaDatabase.createInMemoryForTests(ctx)
        val coin = UtxoEntry(wallet.address, Outpoint("cd".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val apiNormal = FakeKaspaApi(mutableListOf(coin))
        apiNormal.getTransactionsCountHandler = { TransactionsCountResponse(1) }
        apiNormal.getTransactionsHandler = { _, _ -> emptyList() }
        var clock = 20_000_000L
        val engineNormal = KaspaWalletEngine(dbNormal, apiNormal, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)

        engineNormal.refresh().getOrThrow()
        assertEquals(1, apiNormal.getTransactionsCalls)

        clock += 5_000L
        engineNormal.refresh().getOrThrow()
        assertEquals(1, apiNormal.getTransactionsCalls)

        val sent = (engineNormal.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.Sent).record
        assertNotNull(apiNormal.knownTxs[sent.txId])
        clock += 5_000L
        engineNormal.refresh().getOrThrow()
        assertEquals(1, apiNormal.getTransactionsCalls)

        // Multiple stuck payments + syncHistory=true in one refresh pass reuse a single getTransactions fetch.
        val dbStuck = KaspaDatabase.createInMemoryForTests(ctx)
        val in1 = "ce".repeat(32)
        val in2 = "cf".repeat(32)
        val tx1 = "e1".repeat(32)
        val tx2 = "e2".repeat(32)
        val ledger = KaspaPaymentLedger(dbStuck, nowMs = { clock })
        ledger.putForTests(
            PaymentRecord(
                id = tx1,
                txId = tx1,
                fromAddress = wallet.address,
                toAddress = recipientAddr,
                amountSompi = 100_000_000L,
                feeSompi = 2_000L,
                status = PaymentStatus.NOT_CONFIRMED,
                inputOutpoints = listOf("$in1:0"),
                createdAtMs = clock - 60_000L,
                updatedAtMs = clock - 60_000L,
                broadcastAtMs = clock - 60_000L,
                leftPhoneAtMs = clock - 60_000L
            )
        )
        ledger.putForTests(
            PaymentRecord(
                id = tx2,
                txId = tx2,
                fromAddress = wallet.address,
                toAddress = recipientAddr,
                amountSompi = 100_000_000L,
                feeSompi = 2_000L,
                status = PaymentStatus.NOT_CONFIRMED,
                inputOutpoints = listOf("$in2:0"),
                createdAtMs = clock - 50_000L,
                updatedAtMs = clock - 50_000L,
                broadcastAtMs = clock - 50_000L,
                leftPhoneAtMs = clock - 50_000L
            )
        )
        val apiStuck = FakeKaspaApi(mutableListOf())
        apiStuck.getTransactionsCountHandler = { TransactionsCountResponse(2) }
        apiStuck.getTransactionsHandler = { _, _ ->
            listOf(
                TransactionResponse(
                    transactionId = "f1".repeat(32),
                    inputsOrNull = listOf(TransactionInput(previousOutpointHash = in1, previousOutpointIndex = 0)),
                    outputs = emptyList(),
                    blockTime = clock,
                    payload = null,
                    acceptingBlockTime = clock,
                    isAccepted = true
                ),
                TransactionResponse(
                    transactionId = "f2".repeat(32),
                    inputsOrNull = listOf(TransactionInput(previousOutpointHash = in2, previousOutpointIndex = 0)),
                    outputs = emptyList(),
                    blockTime = clock,
                    payload = null,
                    acceptingBlockTime = clock,
                    isAccepted = true
                )
            )
        }
        val engineStuck = KaspaWalletEngine(dbStuck, apiStuck, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engineStuck.refresh(syncHistory = true).getOrThrow()

        val r1 = dbStuck.getPaymentByTxId(tx1)!!
        val r2 = dbStuck.getPaymentByTxId(tx2)!!
        assertEquals(PaymentStatus.EXPIRED, r1.status)
        assertEquals(PaymentEndReason.SPENT_ELSEWHERE, r1.endReason)
        assertEquals("Another wallet already spent it", r1.statusDetail)
        assertEquals(PaymentStatus.EXPIRED, r2.status)
        assertEquals(PaymentEndReason.SPENT_ELSEWHERE, r2.endReason)
        assertEquals("Another wallet already spent it", r2.statusDetail)
        assertEquals(1, apiStuck.getTransactionsCalls)
    }

    @Test
    fun `history input with null or omitted previousOutpointIndex never matches index zero`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coinTxId = "c0".repeat(32)
        val coin = UtxoEntry(wallet.address, Outpoint(coinTxId, 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        var clock = 16_500_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val queued = engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline

        api.offlineError = null
        api.utxos.clear()
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            throw KaspaHttpException(400, "Rejected transaction $id: transaction $id is an orphan")
        }
        val nullIndexTx = TransactionResponse(
            transactionId = "d0".repeat(32),
            inputsOrNull = listOf(TransactionInput(previousOutpointHash = coinTxId, previousOutpointIndex = null)),
            outputs = emptyList(),
            blockTime = clock,
            payload = null,
            acceptingBlockTime = clock,
            isAccepted = true
        )
        val omittedIndexTx = Gson().fromJson(
            """{"transaction_id":"${"de".repeat(32)}","inputs":[{"previous_outpoint_hash":"$coinTxId"}],"outputs":[],"block_time":$clock,"payload":null,"accepting_block_time":$clock,"is_accepted":true}""",
            TransactionResponse::class.java
        )
        val explicitNullJsonTx = Gson().fromJson(
            """{"transaction_id":"${"df".repeat(32)}","inputs":[{"previous_outpoint_hash":"$coinTxId","previous_outpoint_index":null}],"outputs":[],"block_time":$clock,"payload":null,"accepting_block_time":$clock,"is_accepted":true}""",
            TransactionResponse::class.java
        )
        assertNull(omittedIndexTx.inputs.single().previousOutpointIndex)
        assertNull(explicitNullJsonTx.inputs.single().previousOutpointIndex)

        api.getTransactionsHandler = { _, _ -> listOf(nullIndexTx, omittedIndexTx, explicitNullJsonTx) }
        clock += 5_000L
        engine.refresh().getOrThrow()

        val rec = db.getPaymentByTxId(queued.record.txId)!!
        assertEquals(PaymentStatus.NOT_CONFIRMED, rec.status)
        assertNull(rec.endReason)
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(rec))
    }

    @Test
    fun `stuck pass with new receive between early history fetch and count does not advance storedTxCount`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val recipientSpk = KaspaAddress.getScriptPublicKey(recipientAddr)
        val coinTxId = "b1".repeat(32)
        val coin = UtxoEntry(wallet.address, Outpoint(coinTxId, 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        var clock = 22_000_000L
        var currentCount = 1
        var currentHistory: List<TransactionResponse> = emptyList()
        api.getTransactionsCountHandler = { TransactionsCountResponse(currentCount) }
        api.getTransactionsHandler = { _, _ -> currentHistory }
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)

        engine.refresh().getOrThrow()
        assertEquals(1, api.getTransactionsCalls)
        assertEquals(1, db.getWalletState(wallet.address)?.lastTransactionsCount)

        api.offlineError = UnknownHostException("offline")
        val queued = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record

        api.offlineError = null
        api.utxos.clear()
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            throw KaspaHttpException(400, "Rejected transaction $id: transaction $id is an orphan")
        }
        val competingTx = TransactionResponse(
            transactionId = "b2".repeat(32),
            inputsOrNull = listOf(
                TransactionInput(
                    previousOutpointHash = coinTxId,
                    previousOutpointIndex = 0,
                    previousOutpointAddress = wallet.address,
                    previousOutpointAmount = 1_000_000_000L
                )
            ),
            outputs = listOf(
                TransactionOutput(
                    amount = 999_000_000L,
                    scriptPublicKey = recipientSpk,
                    scriptPublicKeyAddress = recipientAddr,
                    index = 0,
                    scriptPublicKeyType = "pubkey"
                )
            ),
            blockTime = clock,
            payload = null,
            subnetworkId = "00".repeat(20),
            acceptingBlockTime = clock,
            isAccepted = true
        )
        val newReceiveTxId = "b3".repeat(32)
        val newReceiveTx = TransactionResponse(
            transactionId = newReceiveTxId,
            inputsOrNull = listOf(
                TransactionInput(
                    previousOutpointHash = "b4".repeat(32),
                    previousOutpointIndex = 0,
                    previousOutpointAddress = recipientAddr,
                    previousOutpointAmount = 300_000_000L
                )
            ),
            outputs = listOf(
                TransactionOutput(
                    amount = 250_000_000L,
                    scriptPublicKey = spk,
                    scriptPublicKeyAddress = wallet.address,
                    index = 0,
                    scriptPublicKeyType = "pubkey"
                )
            ),
            blockTime = clock + 1_000L,
            payload = null,
            subnetworkId = "00".repeat(20),
            acceptingBlockTime = clock + 1_000L,
            isAccepted = true
        )
        currentHistory = listOf(competingTx)
        var receiveArrived = false
        api.getTransactionsCountHandler = {
            if (!receiveArrived) {
                receiveArrived = true
                currentCount = 2
                currentHistory = listOf(competingTx, newReceiveTx)
            }
            TransactionsCountResponse(currentCount)
        }

        clock += 5_000L
        engine.refresh().getOrThrow()

        val expired = db.getPaymentByTxId(queued.txId)!!
        assertEquals(PaymentStatus.EXPIRED, expired.status)
        assertEquals(PaymentEndReason.SPENT_ELSEWHERE, expired.endReason)
        assertEquals(2, api.getTransactionsCalls)
        assertEquals(1, db.getWalletState(wallet.address)?.lastTransactionsCount)
        assertTrue(engine.state.value.receivedPayments.none { it.txId == newReceiveTxId })

        // Next normal refresh sees count 2 != stored 1, fetches fresh history, stores the receive, and advances count.
        clock += 5_000L
        engine.refresh().getOrThrow()
        assertEquals(3, api.getTransactionsCalls)
        assertEquals(2, db.getWalletState(wallet.address)?.lastTransactionsCount)
        assertEquals(listOf(newReceiveTxId), engine.state.value.receivedPayments.map { it.txId })
        assertEquals(250_000_000L, engine.state.value.receivedPayments.single().amountSompi)

        // Subsequent normal refresh with unchanged count makes no extra history call.
        clock += 5_000L
        engine.refresh().getOrThrow()
        assertEquals(3, api.getTransactionsCalls)
    }

    @Test
    fun `early history fetch failure retries once at received-history sync when count succeeds`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        var clock = 23_000_000L
        val ledger = KaspaPaymentLedger(db, nowMs = { clock })
        val tx1 = "b5".repeat(32)
        val tx2 = "b7".repeat(32)
        ledger.putForTests(
            PaymentRecord(
                id = tx1,
                txId = tx1,
                fromAddress = wallet.address,
                toAddress = recipientAddr,
                amountSompi = 100_000_000L,
                feeSompi = 2_000L,
                status = PaymentStatus.NOT_CONFIRMED,
                inputOutpoints = listOf("${"b6".repeat(32)}:0"),
                createdAtMs = clock - 60_000L,
                updatedAtMs = clock - 60_000L,
                broadcastAtMs = clock - 60_000L,
                leftPhoneAtMs = clock - 60_000L
            )
        )
        ledger.putForTests(
            PaymentRecord(
                id = tx2,
                txId = tx2,
                fromAddress = wallet.address,
                toAddress = recipientAddr,
                amountSompi = 100_000_000L,
                feeSompi = 2_000L,
                status = PaymentStatus.NOT_CONFIRMED,
                inputOutpoints = listOf("${"b8".repeat(32)}:0"),
                createdAtMs = clock - 50_000L,
                updatedAtMs = clock - 50_000L,
                broadcastAtMs = clock - 50_000L,
                leftPhoneAtMs = clock - 50_000L
            )
        )
        val receiveTxId = "b9".repeat(32)
        val receiveTx = TransactionResponse(
            transactionId = receiveTxId,
            inputsOrNull = listOf(
                TransactionInput(
                    previousOutpointHash = "ba".repeat(32),
                    previousOutpointIndex = 0,
                    previousOutpointAddress = recipientAddr,
                    previousOutpointAmount = 500_000_000L
                )
            ),
            outputs = listOf(
                TransactionOutput(
                    amount = 400_000_000L,
                    scriptPublicKey = spk,
                    scriptPublicKeyAddress = wallet.address,
                    index = 0,
                    scriptPublicKeyType = "pubkey"
                )
            ),
            blockTime = clock,
            payload = null,
            subnetworkId = "00".repeat(20),
            acceptingBlockTime = clock,
            isAccepted = true
        )
        val api = FakeKaspaApi(mutableListOf())
        api.getTransactionsCountHandler = { TransactionsCountResponse(1) }
        api.getTransactionsHandler = { _, _ ->
            if (api.getTransactionsCalls == 1) {
                throw SocketTimeoutException("transient history timeout")
            }
            listOf(receiveTx)
        }
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)

        engine.refresh().getOrThrow()

        assertEquals(2, api.getTransactionsCalls)
        assertEquals(listOf(receiveTxId), engine.state.value.receivedPayments.map { it.txId })
        assertEquals(400_000_000L, engine.state.value.receivedPayments.single().amountSompi)
        assertEquals(1, db.getWalletState(wallet.address)?.lastTransactionsCount)
        assertEquals(PaymentStatus.NOT_CONFIRMED, db.getPaymentByTxId(tx1)!!.status)
        assertEquals(PaymentStatus.NOT_CONFIRMED, db.getPaymentByTxId(tx2)!!.status)

        // When getTransactionsCount also fails, syncHistory=true does not retry the failed early fetch.
        api.getTransactionsCalls = 0
        api.getTransactionsHandler = { _, _ -> throw SocketTimeoutException("history down") }
        api.getTransactionsCountHandler = { throw SocketTimeoutException("count down") }
        clock += 5_000L
        engine.refresh(syncHistory = true).getOrThrow()
        assertEquals(1, api.getTransactionsCalls)
    }

    @Test
    fun `own late-landed uncertain payment in history promotes old payment and expires repeat with legacy text`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coinTxId = "e3".repeat(32)
        val oldTxId = "e4".repeat(32)
        val coin = UtxoEntry(wallet.address, Outpoint(coinTxId, 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        var clock = 24_000_000L
        val ledger = KaspaPaymentLedger(db, nowMs = { clock })
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L, ledger = ledger)

        ledger.putForTests(
            PaymentRecord(
                id = oldTxId,
                txId = oldTxId,
                fromAddress = wallet.address,
                toAddress = recipientAddr,
                amountSompi = 100_000_000L,
                feeSompi = 2_000L,
                status = PaymentStatus.EXPIRED,
                endReason = PaymentEndReason.UNCERTAIN,
                statusDetail = KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE,
                inputOutpoints = listOf("$coinTxId:0"),
                createdAtMs = clock - 30 * 60_000L,
                updatedAtMs = clock - 10 * 60_000L,
                broadcastAtMs = clock - 30 * 60_000L,
                leftPhoneAtMs = clock - 30 * 60_000L
            )
        )
        // Initial refresh caches coin and records lastUncertainCheckAtMs[oldTxId] so normal recheck backoff is active.
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        clock += 5_000L
        val repeat = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        assertTrue("$coinTxId:0" in repeat.inputOutpoints)
        assertNotEquals(oldTxId, repeat.txId)

        // Still well inside UNCERTAIN_RECHECK_INTERVAL_MS (1h): old payment lands and appears in history.
        clock += 10_000L
        api.offlineError = null
        api.utxos.clear()
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            throw KaspaHttpException(400, "Rejected transaction $id: transaction $id is an orphan")
        }
        val oldAcceptedTx = TransactionResponse(
            transactionId = oldTxId.uppercase(),
            inputsOrNull = listOf(TransactionInput(previousOutpointHash = coinTxId, previousOutpointIndex = 0)),
            outputs = emptyList(),
            blockTime = clock,
            payload = null,
            acceptingBlockTime = clock,
            isAccepted = true
        )
        api.knownTxs[oldTxId] = oldAcceptedTx
        api.getTransactionsHandler = { _, _ -> listOf(oldAcceptedTx) }

        engine.refresh().getOrThrow()

        val oldAfter = db.getPaymentByTxId(oldTxId)!!
        assertEquals(PaymentStatus.CONFIRMED, oldAfter.status)
        assertNull(oldAfter.endReason)

        val repeatAfter = db.getPaymentByTxId(repeat.txId)!!
        assertEquals(PaymentStatus.EXPIRED, repeatAfter.status)
        assertEquals(PaymentEndReason.SPENT_ELSEWHERE, repeatAfter.endReason)
        assertEquals(KaspaWalletEngine.LEGACY_SPENT_ELSEWHERE_MESSAGE, repeatAfter.statusDetail)
        assertNotEquals(KaspaWalletEngine.SPENT_ELSEWHERE_MESSAGE, repeatAfter.statusDetail)
    }

    @Test
    fun `not confirmed chained child spending still pending parent makes no history call and never expires`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("e5".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        api.getTransactionsCountHandler = { TransactionsCountResponse(0) }
        var clock = 25_000_000L
        val ledger = KaspaPaymentLedger(db, nowMs = { clock })
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L, ledger = ledger)
        engine.refresh().getOrThrow()
        assertEquals(0, api.getTransactionsCalls)

        api.offlineError = UnknownHostException("offline")
        val parent = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        clock += 1_000L
        val child = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        val parentChange = parent.changeUtxo!!.outpoint
        assertTrue(KaspaWalletEngine.outpointKey(parentChange) in child.inputOutpoints)

        ledger.putForTests(
            parent.copy(
                status = PaymentStatus.SENT,
                broadcastAtMs = clock,
                leftPhoneAtMs = clock,
                updatedAtMs = clock
            )
        )
        ledger.putForTests(
            child.copy(
                status = PaymentStatus.NOT_CONFIRMED,
                broadcastAtMs = clock,
                leftPhoneAtMs = clock,
                updatedAtMs = clock
            )
        )

        api.offlineError = null
        api.utxos.clear()
        api.knownTxs[parent.txId] = TransactionResponse(parent.txId, emptyList(), emptyList(), clock, null, isAccepted = false)
        api.getTransactionsHandler = { _, _ ->
            listOf(
                TransactionResponse(
                    transactionId = "f9".repeat(32),
                    inputsOrNull = listOf(
                        TransactionInput(
                            previousOutpointHash = parentChange.transactionId,
                            previousOutpointIndex = parentChange.index
                        )
                    ),
                    outputs = emptyList(),
                    blockTime = clock,
                    payload = null,
                    acceptingBlockTime = clock,
                    isAccepted = true
                )
            )
        }
        clock += 60_000L
        engine.refresh().getOrThrow()

        assertEquals(0, api.getTransactionsCalls)
        assertEquals(PaymentStatus.SENT, db.getPaymentByTxId(parent.txId)!!.status)
        val childAfter = db.getPaymentByTxId(child.txId)!!
        assertEquals(PaymentStatus.NOT_CONFIRMED, childAfter.status)
        assertNull(childAfter.endReason)
    }
}
