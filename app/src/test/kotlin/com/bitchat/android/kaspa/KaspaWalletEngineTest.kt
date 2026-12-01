package com.bitchat.android.kaspa

import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.kaspa.core.BalanceResponse
import com.bitchat.android.kaspa.core.FeeBucket
import com.bitchat.android.kaspa.core.FeeEstimateResponse
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaTransactionId
import com.bitchat.android.kaspa.core.KaspaTransactionSigner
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
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Ported UTXO reconciliation tests from KaPay-Android (MIT) plus integration tests
 * for REST broadcast, offline signing/queueing, unknown-outcome txId-only
 * resolution, EXPIRED offline detection, and simultaneous double-spend concurrency guard.
 */
@RunWith(RobolectricTestRunner::class)
class KaspaWalletEngineTest {

    private val testSeedHex = "11".repeat(32)
    private val testWallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
    private val testAddr = testWallet.address
    private val testSpk = KaspaAddress.getScriptPublicKey(testAddr)
    private val recipientAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address

    private fun sampleUtxo(
        txId: String,
        index: Int,
        amount: Long = 1_000_000L,
        address: String = testAddr,
        spk: String = testSpk
    ) =
        UtxoEntry(
            address = address,
            outpoint = Outpoint(transactionId = txId, index = index),
            utxoEntry = UtxoData(
                amount = amount,
                scriptPublicKey = ScriptPublicKey(spk),
                blockDaaScore = 0,
                isCoinbase = false
            )
        )

    private fun markPlainChecked(db: KaspaDatabase, vararg utxos: UtxoEntry, nowMs: Long = 1_000L) {
        for (u in utxos) {
            db.putUtxoCovenantCheck(u.address, KaspaWalletEngine.outpointKey(u.outpoint), isPlainKas = true, nowMs = nowMs)
        }
    }

    private fun plainFundingTxJson(utxo: UtxoEntry): String =
        """{"transaction_id":"${utxo.outpoint.transactionId.lowercase()}","inputs":[],"outputs":[{"amount":${utxo.utxoEntry.amount},"script_public_key":"${utxo.utxoEntry.scriptPublicKey.scriptPublicKey}","script_public_key_address":"${utxo.address}","index":${utxo.outpoint.index},"script_public_key_type":"pubkey"}],"is_accepted":true}"""

    private class FakeKaspaApi(
        var utxos: MutableList<UtxoEntry> = mutableListOf(),
        var feeRate: Double = 100.0,
        var virtualDaaScore: Long? = 10_000L,
        var offlineError: Exception? = null,
        var postHandler: ((RawTransaction) -> PostTransactionResponse)? = null,
        var getTransactionHandler: ((String) -> TransactionResponse?)? = null,
        var getTransactionAcceptanceHandler: ((String) -> TransactionAcceptanceResponse?)? = null,
        var getTransactionsHandler: ((String) -> List<TransactionResponse>)? = null,
        var getTransactionsCountHandler: ((String) -> TransactionsCountResponse)? = null
    ) : KaspaApi {
        val postedTxs = mutableListOf<RawTransaction>()
        val postedTxIds = mutableSetOf<String>()
        val knownTxs = mutableMapOf<String, TransactionResponse>()
        var getTransactionsCalls = 0
        var getUtxoCalls = 0
        var getUtxosHook: (() -> Unit)? = null

        override suspend fun getBalance(address: String): BalanceResponse {
            offlineError?.let { throw it }
            return BalanceResponse(address, utxos.filter { it.address == address }.sumOf { it.utxoEntry.amount })
        }

        override suspend fun getUtxos(address: String): List<UtxoEntry> {
            getUtxoCalls++
            getUtxosHook?.invoke()
            offlineError?.let { throw it }
            return utxos.filter { it.address.equals(address, ignoreCase = true) }
        }

        override suspend fun getFeeEstimate(): FeeEstimateResponse {
            offlineError?.let { throw it }
            return FeeEstimateResponse(
                FeeBucket(feeRate, 1.0),
                listOf(FeeBucket(feeRate, 2.0)),
                listOf(FeeBucket(feeRate, 5.0))
            )
        }

        override suspend fun getVirtualDaaScore(): Long? = virtualDaaScore

        override suspend fun getTransaction(txId: String): TransactionResponse? {
            val clean = txId.lowercase()
            getTransactionHandler?.let { return it(clean) }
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

        override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? {
            getTransactionAcceptanceHandler?.let { return it(txId.lowercase()) }
            return knownTxs[txId.lowercase()]?.let { TransactionAcceptanceResponse(it.isAccepted, it.transactionId) }
        }

        override suspend fun getTransactions(address: String, limit: Int): List<TransactionResponse> {
            getTransactionsCalls++
            getTransactionsHandler?.let { return it(address) }
            return knownTxs.values.toList()
        }

        override suspend fun getTransactionsCount(address: String): TransactionsCountResponse {
            getTransactionsCountHandler?.let { return it(address) }
            return TransactionsCountResponse(if (utxos.isNotEmpty() || knownTxs.isNotEmpty()) 1 else 0)
        }

        override suspend fun postTransaction(transaction: RawTransaction): PostTransactionResponse {
            offlineError?.let { throw it }
            val txId = KaspaTransactionId.compute(transaction).lowercase()
            postedTxIds += txId
            postHandler?.let { return it(transaction) }
            postedTxs.add(transaction)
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

    // --- Pure KaPay reconciliation unit tests (all 8 original tests verbatim) ---------

    private fun seedLedgerRow(
        db: KaspaDatabase,
        txId: String,
        address: String,
        status: PaymentStatus,
        inputs: List<UtxoEntry>,
        changeUtxo: UtxoEntry? = null,
        nowMs: Long = 1_000L
    ) {
        KaspaPaymentLedger(db, nowMs = { nowMs }).putForTests(
            PaymentRecord(
                id = txId,
                txId = txId,
                fromAddress = address,
                toAddress = recipientAddr,
                amountSompi = 500_000L,
                feeSompi = 1_000L,
                status = status,
                inputOutpoints = inputs.map { KaspaWalletEngine.outpointKey(it.outpoint) },
                changeUtxo = changeUtxo,
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
                acceptedAtMs = if (status == PaymentStatus.ACCEPTED || status == PaymentStatus.CONFIRMED) nowMs else null
            )
        )
    }

    @Test
    fun `a UTXO we know we just spent is excluded even though the fresh fetch still has it`() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val engine = KaspaWalletEngine(db, FakeKaspaApi(), { null })
        val stale = sampleUtxo("spent-tx", 0)
        val other = sampleUtxo("other-tx", 0)
        val fresh = listOf(stale, other)
        markPlainChecked(db, stale, other)
        seedLedgerRow(db, "tx-1", testAddr, PaymentStatus.SENT, listOf(stale))

        val result = engine.spendableLocked(testAddr, fresh, now = 1_000L)

        assertEquals(1, result.size)
        assertEquals("other-tx", result[0].outpoint.transactionId)
    }

    @Test
    fun `pending spend stays out after one fetch stops listing it, for a lagging fetch after`() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val engine = KaspaWalletEngine(db, FakeKaspaApi(), { null })
        val gone = sampleUtxo("gone-tx", 0)
        val other = sampleUtxo("other-tx", 0)
        markPlainChecked(db, gone, other)
        seedLedgerRow(db, "tx-1", testAddr, PaymentStatus.SENT, listOf(gone))

        engine.spendableLocked(testAddr, listOf(other), now = 1_000L)
        val lagging = engine.spendableLocked(testAddr, listOf(gone, other), now = 2_000L)

        assertTrue(KaspaWalletEngine.outpointKey(gone.outpoint) in db.getActiveHeldKeys(2_000L))
        assertEquals(listOf("other-tx"), lagging.map { it.outpoint.transactionId })
    }

    @Test
    fun `our own pending change output is available even before the fresh fetch indexes it`() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val engine = KaspaWalletEngine(db, FakeKaspaApi(), { null })
        val change = sampleUtxo("our-new-tx", 1, amount = 500_000L)
        val unrelated = sampleUtxo("unrelated-tx", 0)
        markPlainChecked(db, unrelated)
        seedLedgerRow(db, "our-new-tx", testAddr, PaymentStatus.SENT, listOf(sampleUtxo("funded-tx", 0)), changeUtxo = change)
        val fresh = listOf(unrelated)

        val result = engine.spendableLocked(testAddr, fresh, now = 1_000L)

        assertEquals(2, result.size)
        assertTrue(result.any { it.outpoint.transactionId == "our-new-tx" })
    }

    @Test
    fun `a pending change coin locked to another address is never offered`() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val ownSpk = KaspaAddress.getScriptPublicKey(wallet.address)
        val engine = KaspaWalletEngine(db, FakeKaspaApi(), { wallet })
        val own = UtxoEntry(
            address = wallet.address,
            outpoint = Outpoint(transactionId = "own-change", index = 1),
            utxoEntry = UtxoData(amount = 1_000_000L, scriptPublicKey = ScriptPublicKey(ownSpk), blockDaaScore = 0, isCoinbase = false)
        )
        val foreign = UtxoEntry(
            address = recipientAddr,
            outpoint = Outpoint(transactionId = "foreign-change", index = 1),
            utxoEntry = UtxoData(amount = 1_000_000L, scriptPublicKey = ScriptPublicKey("bb"), blockDaaScore = 0, isCoinbase = false)
        )
        val confirmedForeign = UtxoEntry(
            address = wallet.address,
            outpoint = Outpoint(transactionId = "confirmed", index = 0),
            utxoEntry = UtxoData(amount = 1_000_000L, scriptPublicKey = ScriptPublicKey("bb"), blockDaaScore = 5, isCoinbase = false)
        )
        seedLedgerRow(db, "own-change", wallet.address, PaymentStatus.SENT, listOf(sampleUtxo("f1", 0, address = wallet.address)), changeUtxo = own)
        seedLedgerRow(db, "foreign-change", wallet.address, PaymentStatus.SENT, listOf(sampleUtxo("f2", 0, address = wallet.address)), changeUtxo = foreign)

        val result = engine.spendableLocked(wallet.address, listOf(confirmedForeign), now = 1_000L)

        assertEquals(listOf("own-change"), result.map { it.outpoint.transactionId })
    }

    @Test
    fun `pending change tracking is dropped once the fresh fetch has indexed it, without duplicating it`() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val engine = KaspaWalletEngine(db, FakeKaspaApi(), { null })
        val change = sampleUtxo("our-new-tx", 1, amount = 500_000L)
        seedLedgerRow(db, "our-new-tx", testAddr, PaymentStatus.SENT, listOf(sampleUtxo("funded-tx", 0)), changeUtxo = change)
        val fresh = listOf(change)

        val result = engine.spendableLocked(testAddr, fresh, now = 1_000L)

        assertEquals(1, result.size)
        assertTrue(
            KaspaPaymentLedger.pendingChangeFromRows(
                db.getAllPaymentsForAddress(testAddr),
                fresh.map { KaspaWalletEngine.outpointKey(it.outpoint) }.toSet(),
                db.getActiveHeldKeys(1_000L),
                1_000L
            ).isEmpty()
        )
    }

    @Test
    fun `the exact orphan-rejection scenario is fixed - two rapid sends never select the same input`() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val engine = KaspaWalletEngine(db, FakeKaspaApi(), { null })
        val utxoA = sampleUtxo("shared-input", 0, amount = 20_000_000L)
        val changeB = sampleUtxo("send-1-tx", 0, amount = 19_500_000L)
        markPlainChecked(db, utxoA)

        val send1Available = engine.spendableLocked(testAddr, listOf(utxoA), now = 1_000L)
        assertEquals(listOf(utxoA), send1Available)
        seedLedgerRow(db, "send-1-tx", testAddr, PaymentStatus.SENT, listOf(utxoA), changeUtxo = changeB)

        val send2Available = engine.spendableLocked(testAddr, listOf(utxoA), now = 1_000L)

        assertEquals(listOf(changeB), send2Available)
    }

    @Test
    fun `spendableLocked drops a just-spent change UTXO from pending change immediately`() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val engine = KaspaWalletEngine(db, FakeKaspaApi(), { null })
        val changeB = sampleUtxo("send-1-tx", 0, amount = 19_500_000L)
        val changeC = sampleUtxo("send-2-tx", 0, amount = 19_000_000L)
        seedLedgerRow(db, "send-1-tx", testAddr, PaymentStatus.SENT, listOf(sampleUtxo("root", 0)), changeUtxo = changeB, nowMs = 1_000L)
        seedLedgerRow(db, "send-2-tx", testAddr, PaymentStatus.SENT, listOf(changeB), changeUtxo = changeC, nowMs = 2_000L)

        val available = engine.spendableLocked(testAddr, emptyList(), now = 2_000L)

        assertTrue(KaspaWalletEngine.outpointKey(changeB.outpoint) in db.getActiveHeldKeys(2_000L))
        assertEquals(listOf(changeC), available)
    }

    @Test
    fun `a chain of ten rapid sends never re-offers an already-spent change UTXO`() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val engine = KaspaWalletEngine(db, FakeKaspaApi(), { null })
        var current = sampleUtxo("genesis", 0, amount = 20_000_000L)
        markPlainChecked(db, current)
        val freshFromRest = listOf(current)

        repeat(10) { i ->
            val now = 1_000L + i
            val available = engine.spendableLocked(testAddr, freshFromRest, now = now)
            assertEquals("send #$i should see exactly one available UTXO", 1, available.size)
            assertEquals(current.outpoint.transactionId, available[0].outpoint.transactionId)

            val next = sampleUtxo("send-$i-change", 0, amount = current.utxoEntry.amount - 500_000L)
            seedLedgerRow(db, "send-$i-change", testAddr, PaymentStatus.SENT, listOf(available[0]), changeUtxo = next, nowMs = now)
            current = next
        }
    }

    // --- Wallet Engine + Persistence + Concurrency Tests -----------------------

    @Test
    fun onlineSendAcceptancePublishesTipOnceAndOfflineQueueFlushesExactSignedTx() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val utxo1 = UtxoEntry(wallet.address, Outpoint("aa".repeat(32), 0), UtxoData(5_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val utxo2 = UtxoEntry(wallet.address, Outpoint("bb".repeat(32), 0), UtxoData(3_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(utxo1, utxo2))

        val acceptedTips = mutableListOf<String>()
        var clock = 1_000_000L
        val engine = KaspaWalletEngine(
            db = db,
            api = api,
            walletProvider = { wallet },
            onTipAccepted = { rec -> acceptedTips += rec.txId; true },
            nowMs = { clock },
            lookupCheckDelayMs = 0L
        )

        engine.refresh().getOrThrow()
        assertEquals(8_000_000_000L, engine.state.value.balanceSompi)

        // Go offline -> sign & queue offline
        api.offlineError = UnknownHostException("no internet")
        val offlineRes = engine.sendPayment(
            toAddress = recipientAddr,
            amountSompi = 100_000_000L,
            tipPostId = "post123",
            tipRecipientPubkey = "ab".repeat(32)
        )
        assertTrue(offlineRes is SendOutcome.QueuedOffline)
        val queuedRec = (offlineRes as SendOutcome.QueuedOffline).record
        assertEquals(PaymentStatus.SIGNED_OFFLINE, queuedRec.status)
        assertTrue(acceptedTips.isEmpty())

        // Recreate engine from same DB (simulating app restart while offline) -> inputs still held
        val restoredEngine = KaspaWalletEngine(
            db = db,
            api = api,
            walletProvider = { wallet },
            onTipAccepted = { rec -> acceptedTips += rec.txId; true },
            nowMs = { clock },
            lookupCheckDelayMs = 0L
        )
        restoredEngine.loadSnapshotFromDisk()
        assertEquals(1, restoredEngine.state.value.payments.size)
        assertEquals(PaymentStatus.SIGNED_OFFLINE, restoredEngine.state.value.payments[0].status)

        // Come back online -> exact signed tx flushed, tip NOT published until is_accepted == true
        api.offlineError = null
        restoredEngine.refresh().getOrThrow()
        assertEquals(1, api.postedTxs.size)
        assertEquals(queuedRec.txId, KaspaTransactionId.compute(api.postedTxs[0]).lowercase())
        assertTrue(acceptedTips.isEmpty())

        // Network marks tx accepted -> next refresh transitions to ACCEPTED and publishes tip once
        api.knownTxs[queuedRec.txId] = api.knownTxs[queuedRec.txId]!!.copy(isAccepted = true, acceptingBlockTime = clock + 1000)
        restoredEngine.refresh().getOrThrow()
        assertEquals(listOf(queuedRec.txId), acceptedTips)
        val finalRec = db.getPaymentByTxId(queuedRec.txId)!!
        assertEquals(PaymentStatus.ACCEPTED, finalRec.status)
        assertTrue(finalRec.tipPublished)

        // Subsequent poll does NOT double-publish tip and moves to CONFIRMED
        restoredEngine.refresh().getOrThrow()
        assertEquals(1, acceptedTips.size)
        assertEquals(PaymentStatus.CONFIRMED, db.getPaymentByTxId(queuedRec.txId)!!.status)
    }

    @Test
    fun offlineQueuedTxWhoseInputWasSpentElsewhereMarksExpired() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val singleCoin = UtxoEntry(wallet.address, Outpoint("cc".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(singleCoin))
        val engine = KaspaWalletEngine(db, api, { wallet }, lookupCheckDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("airplane mode")
        val queued = engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline

        // Another device spent singleCoin before reconnect; network rejects our queued tx & doesn't have singleCoin
        api.offlineError = null
        api.utxos.clear()
        api.postHandler = { throw KaspaHttpException(400, "Rejected transaction: missing input") }
        engine.refresh().getOrThrow()

        val rec = db.getPaymentByTxId(queued.record.txId)!!
        assertEquals(PaymentStatus.EXPIRED, rec.status)
    }

    @Test
    fun unknownOutcomeKeepsExactInputsReservedAndResolvesByTxIdLookupOnly() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin1 = UtxoEntry(wallet.address, Outpoint("11".repeat(32), 0), UtxoData(2_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val coin2 = UtxoEntry(wallet.address, Outpoint("22".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin1, coin2))
        api.postHandler = { tx ->
            api.postedTxs += tx
            throw SocketTimeoutException("read timed out")
        }

        var clock = 1_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)

        val outcome = engine.sendPayment(recipientAddr, 500_000_000L)
        assertTrue(outcome is SendOutcome.OutcomeUnknown)
        val unknownRec = (outcome as SendOutcome.OutcomeUnknown).record
        assertEquals(PaymentStatus.OUTCOME_UNKNOWN, unknownRec.status)
        assertEquals(1, api.postedTxs.size)

        // Exact input (coin1, largest-first) is persistently held — second send cannot touch coin1!
        val heldKeys = db.getActiveHeldKeys(clock)
        assertTrue(heldKeys.contains("${"11".repeat(32)}:0"))
        assertFalse(heldKeys.contains("${"22".repeat(32)}:0"))

        // Second send uses coin2 (never coin1) even before resolution
        api.postHandler = null
        val second = engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.Sent
        assertNotEquals(unknownRec.txId, second.record.txId)

        // Resolution looks up exact txId and never rebuilds unknown tx
        val prevPosts = api.postedTxs.size
        api.knownTxs[unknownRec.txId] = TransactionResponse(
            unknownRec.txId, emptyList(), emptyList(), clock + 2000L, null, isAccepted = true
        )
        engine.refresh().getOrThrow()
        assertEquals(prevPosts, api.postedTxs.size) // NEVER reposted/rebuilt!
        assertEquals(PaymentStatus.ACCEPTED, db.getPaymentByTxId(unknownRec.txId)!!.status)
    }

    @Test
    fun concurrentSendsNeverSelectSameUtxo() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val singleCoin = UtxoEntry(wallet.address, Outpoint("dd".repeat(32), 0), UtxoData(10_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(singleCoin))
        val engine = KaspaWalletEngine(db, api, { wallet }, lookupCheckDelayMs = 0L)

        val results = listOf(
            async { engine.sendPayment(recipientAddr, 100_000_000L) },
            async { engine.sendPayment(recipientAddr, 100_000_000L) }
        ).awaitAll()

        assertTrue(results.all { it is SendOutcome.Sent })
        assertEquals(2, api.postedTxs.size)
        val firstInput = KaspaWalletEngine.outpointKey(api.postedTxs[0].inputs.single().previousOutpoint)
        val secondInput = KaspaWalletEngine.outpointKey(api.postedTxs[1].inputs.single().previousOutpoint)
        // Second transaction chained onto the first's change output rather than double-spending singleCoin!
        assertNotEquals(firstInput, secondInput)
    }

    @Test
    fun offlinePaymentFlushedTenMinutesLaterStaysSentWhenInitialLookupReturns404() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val singleCoin = UtxoEntry(wallet.address, Outpoint("e1".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(singleCoin))
        var clock = 1_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val queued = engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline

        // 10 minutes pass while offline; come online and flush, but node hasn't indexed yet (returns 404).
        clock += 10 * 60_000L
        api.offlineError = null
        api.postHandler = { tx ->
            api.postedTxs += tx
            PostTransactionResponse(KaspaTransactionId.compute(tx).lowercase())
        }
        api.getTransactionHandler = { null } // HTTP 404
        engine.refresh().getOrThrow()

        val rec = db.getPaymentByTxId(queued.record.txId)!!
        assertEquals(PaymentStatus.SENT, rec.status)
        assertEquals(clock, rec.broadcastAtMs)
    }

    @Test
    fun pollingErrorsNeverChangePaymentStatusAndAcceptedNeverDowngrades() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin1 = UtxoEntry(wallet.address, Outpoint("e2".repeat(32), 0), UtxoData(2_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin1))
        var clock = 1_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine.refresh().getOrThrow()

        val sent = engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.Sent
        val accepted = engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.Sent
        KaspaPaymentLedger(db, nowMs = { clock }).putForTests(accepted.record.copy(status = PaymentStatus.ACCEPTED, broadcastAtMs = clock, acceptedAtMs = clock))

        // 10 minutes pass; inputs already gone from UTXO list, but lookups throw (500 / timeout) -> zero changes!
        clock += 10 * 60_000L
        api.utxos.clear()
        api.getTransactionHandler = { throw KaspaHttpException(502, "Bad Gateway") }
        engine.refresh().getOrThrow()

        assertEquals(PaymentStatus.SENT, db.getPaymentByTxId(sent.record.txId)!!.status)
        assertEquals(PaymentStatus.ACCEPTED, db.getPaymentByTxId(accepted.record.txId)!!.status)

        // Even a genuine 404 on an ACCEPTED record never downgrades ACCEPTED!
        api.getTransactionHandler = { txId ->
            if (txId == accepted.record.txId) null else api.knownTxs[txId]
        }
        engine.refresh().getOrThrow()
        assertEquals(PaymentStatus.ACCEPTED, db.getPaymentByTxId(accepted.record.txId)!!.status)
    }

    @Test
    fun broadcastRecordWithMissingInputsAfterGraceBecomesNotConfirmedAndKeepsHolds() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val singleCoin = UtxoEntry(wallet.address, Outpoint("e3".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(singleCoin))
        var clock = 1_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine.refresh().getOrThrow()

        val sent = engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.Sent
        val txId = sent.record.txId

        // After 5+ minutes, UTXO is gone and node returns genuine 404 -> NOT_CONFIRMED, holds kept, no new-payment button
        clock += KaspaWalletEngine.UNKNOWN_GRACE_PERIOD_MS + 1_000L
        api.utxos.clear()
        api.getTransactionHandler = { null }
        engine.refresh().getOrThrow()

        val rec = db.getPaymentByTxId(txId)!!
        assertEquals(PaymentStatus.NOT_CONFIRMED, rec.status)
        assertEquals(SendOutcomeUnknownException.MESSAGE, rec.statusDetail)
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(rec))
        assertTrue(db.getActiveHeldKeys(clock).contains("${"e3".repeat(32)}:0"))
    }

    @Test
    fun secondChainedSendGetsOneOrphanRejectionThenSucceeds() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val singleCoin = UtxoEntry(wallet.address, Outpoint("f1".repeat(32), 0), UtxoData(5_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(singleCoin))
        val engine = KaspaWalletEngine(db, api, { wallet }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)

        val first = engine.sendPayment(recipientAddr, 100_000_000L)
        assertTrue(first is SendOutcome.Sent)

        var orphanOnce = true
        api.postHandler = { tx ->
            if (orphanOnce) {
                orphanOnce = false
                throw KaspaHttpException(400, "Rejected transaction: orphan missing parent")
            }
            val id = KaspaTransactionId.compute(tx).lowercase()
            api.postedTxs += tx
            api.knownTxs[id] = TransactionResponse(id, emptyList(), emptyList(), 1L, null, isAccepted = false)
            PostTransactionResponse(id)
        }

        val second = engine.sendPayment(recipientAddr, 100_000_000L)
        assertTrue("Second chained send should succeed after parent wait retry, got $second", second is SendOutcome.Sent)
        assertEquals(PaymentStatus.SENT, db.getPaymentByTxId((first as SendOutcome.Sent).record.txId)!!.status)
        assertEquals(PaymentStatus.SENT, db.getPaymentByTxId((second as SendOutcome.Sent).record.txId)!!.status)
    }

    @Test
    fun offlineChainOrphanRejectionKeepsChildQueuedWithRawTxAndFlushesNextRefresh() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val singleCoin = UtxoEntry(wallet.address, Outpoint("f2".repeat(32), 0), UtxoData(5_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(singleCoin))
        var clock = 1_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val a = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        clock += 1_000L
        val b = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        assertNotEquals(a.txId, b.txId)

        // Back online: A lands, B rejects as orphan (parent A's change isn't in api.utxos yet).
        api.offlineError = null
        api.utxos.clear()
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            if (id == b.txId) {
                throw KaspaHttpException(400, "Rejected: orphan")
            }
            api.postedTxs += tx
            api.knownTxs[id] = TransactionResponse(id, emptyList(), emptyList(), clock, null, isAccepted = false)
            PostTransactionResponse(id)
        }
        engine.refresh().getOrThrow()

        assertEquals(PaymentStatus.SENT, db.getPaymentByTxId(a.txId)!!.status)
        val bAfterOrphan = db.getPaymentByTxId(b.txId)!!
        assertEquals(PaymentStatus.SIGNED_OFFLINE, bAfterOrphan.status)
        assertTrue(!bAfterOrphan.rawTxJson.isNullOrBlank())

        // Next refresh when parent is indexed: B flushes cleanly using its preserved rawTxJson!
        api.postHandler = null
        clock += 1_000L
        engine.refresh().getOrThrow()
        assertEquals(PaymentStatus.SENT, db.getPaymentByTxId(b.txId)!!.status)
    }

    @Test
    fun profileTipPublishesReceiptWithNoETagAfterAcceptance() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        com.bitchat.android.feed.FeedNetwork.offlineForTests = true
        com.bitchat.android.feed.FeedAccount.secureProvider = { c ->
            com.bitchat.android.identity.SecureIdentityStateManager(
                c.getSharedPreferences("test_secure_prefs_profile_tip", android.content.Context.MODE_PRIVATE),
                testOnly = true
            )
        }
        ctx.getSharedPreferences("test_secure_prefs_profile_tip", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        com.bitchat.android.feed.FeedAccount.resetForTests()
        val feedDb = com.bitchat.android.feed.FeedDatabase.getInstance(ctx)
        feedDb.wipeAll()

        try {
            assertTrue(com.bitchat.android.feed.FeedAccount.createNew(ctx))
            val myPub = com.bitchat.android.feed.FeedAccount.state.value.publicKeyHex!!
            val targetPub = "ab".repeat(32)

            val db = KaspaDatabase.createInMemoryForTests(ctx)
            val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
            val spk = KaspaAddress.getScriptPublicKey(wallet.address)
            val coin = UtxoEntry(wallet.address, Outpoint("f3".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
            val api = FakeKaspaApi(mutableListOf(coin))
            val engine = KaspaWalletEngine(
                db = db,
                api = api,
                walletProvider = { wallet },
                onTipAccepted = { rec ->
                    com.bitchat.android.feed.FeedNetwork.recordTipSent(
                        context = ctx,
                        postId = rec.tipPostId,
                        recipientPubkey = rec.tipRecipientPubkey!!,
                        address = rec.toAddress,
                        amountSompi = rec.amountSompi,
                        txId = rec.txId
                    )
                },
                lookupCheckDelayMs = 0L,
                orphanWaitDelayMs = 0L
            )

            val sent = engine.sendPayment(
                toAddress = recipientAddr,
                amountSompi = 100_000_000L,
                tipPostId = null,
                tipRecipientPubkey = targetPub
            ) as SendOutcome.Sent
            assertTrue(feedDb.getPendingPublishes(myPub).none { it.event.kind == com.bitchat.android.nostr.NostrKind.KASPA_TIP_RECEIPT })

            // Once accepted -> receipt publishes with txid & p tag, and NO e tag
            api.knownTxs[sent.record.txId] = api.knownTxs[sent.record.txId]!!.copy(isAccepted = true)
            engine.refresh().getOrThrow()

            val receiptEvents = feedDb.getPendingPublishes(myPub)
                .map { it.event }
                .filter { it.kind == com.bitchat.android.nostr.NostrKind.KASPA_TIP_RECEIPT }
            assertEquals(1, receiptEvents.size)
            val ev = receiptEvents.single()
            assertTrue(ev.tags.none { it.firstOrNull() == "e" })
            assertEquals(targetPub, ev.tags.firstOrNull { it.firstOrNull() == "p" }?.getOrNull(1))
            assertEquals(sent.record.txId, ev.tags.firstOrNull { it.firstOrNull() == "txid" }?.getOrNull(1))
            assertTrue(db.getPaymentByTxId(sent.record.txId)!!.tipPublished)
        } finally {
            com.bitchat.android.feed.FeedAccount.wipe(ctx)
            com.bitchat.android.feed.FeedAccount.resetForTests()
            ctx.getSharedPreferences("test_secure_prefs_profile_tip", android.content.Context.MODE_PRIVATE).edit().clear().commit()
            com.bitchat.android.feed.FeedAccount.secureProvider = null
            com.bitchat.android.feed.FeedNetwork.offlineForTests = false
            feedDb.wipeAll()
        }
    }

    @Test
    fun paymentListFiltersByCurrentWalletAddress() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val walletA = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val walletB = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!
        val spkA = KaspaAddress.getScriptPublicKey(walletA.address)
        val coinA = UtxoEntry(walletA.address, Outpoint("c1".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spkA), 5000, false))

        KaspaPaymentLedger(db).putForTests(
            PaymentRecord(
                id = "pay-a",
                txId = "a1".repeat(32),
                fromAddress = walletA.address,
                toAddress = recipientAddr,
                amountSompi = 50_000_000L,
                feeSompi = 2_000L,
                status = PaymentStatus.CONFIRMED,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L
            )
        )
        KaspaPaymentLedger(db).putForTests(
            PaymentRecord(
                id = "pay-b",
                txId = "b1".repeat(32),
                fromAddress = walletB.address,
                toAddress = recipientAddr,
                amountSompi = 60_000_000L,
                feeSompi = 2_000L,
                status = PaymentStatus.CONFIRMED,
                createdAtMs = 2_000L,
                updatedAtMs = 2_000L
            )
        )

        var activeWallet = walletA
        val api = FakeKaspaApi(mutableListOf(coinA))
        val engine = KaspaWalletEngine(
            db = db,
            api = api,
            walletProvider = { activeWallet },
            lookupCheckDelayMs = 0L,
            orphanWaitDelayMs = 0L
        )

        engine.loadSnapshotFromDisk()
        assertEquals(listOf("pay-a"), engine.state.value.payments.map { it.id })

        engine.refresh().getOrThrow()
        assertEquals(listOf("pay-a"), engine.state.value.payments.map { it.id })

        api.offlineError = UnknownHostException("offline")
        val offlineRes = engine.sendPayment(recipientAddr, 100_000_000L)
        assertTrue(offlineRes is SendOutcome.QueuedOffline)
        assertTrue(engine.state.value.payments.all { it.fromAddress.equals(walletA.address, ignoreCase = true) })
        assertTrue(engine.state.value.payments.none { it.id == "pay-b" })

        activeWallet = walletB
        engine.resetMemoryState()
        engine.loadSnapshotFromDisk()
        assertEquals(listOf("pay-b"), engine.state.value.payments.map { it.id })
    }

    @Test
    fun failedOfflineParentRemovesPhantomChangeFromBalanceAndFailsDependentChildWithReleasedHolds() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val singleCoin = UtxoEntry(wallet.address, Outpoint("d1".repeat(32), 0), UtxoData(5_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(singleCoin))
        var clock = 1_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val a = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        assertTrue(db.getPendingChange(wallet.address).any { it.outpoint.transactionId.equals(a.txId, ignoreCase = true) })
        clock += 1_000L
        val b = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        assertTrue(db.getPendingChange(wallet.address).any { it.outpoint.transactionId.equals(b.txId, ignoreCase = true) })

        api.offlineError = null
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            if (id == a.txId) {
                throw KaspaHttpException(400, "Rejected: invalid signature")
            }
            api.postedTxs += tx
            PostTransactionResponse(id)
        }
        engine.refresh().getOrThrow()

        assertEquals(PaymentStatus.FAILED, db.getPaymentByTxId(a.txId)!!.status)
        val bAfter = db.getPaymentByTxId(b.txId)!!
        assertEquals(PaymentStatus.FAILED, bAfter.status)
        assertEquals(KaspaWalletEngine.DEPENDENCY_FAILED_MESSAGE, bAfter.statusDetail)
        assertTrue(bAfter.broadcastAtMs == null)
        assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(bAfter))
        assertTrue(db.getPendingChange(wallet.address).isEmpty())
        assertTrue(db.getActiveHeldKeys(clock).isEmpty())
        assertEquals(5_000_000_000L, engine.state.value.balanceSompi)
        assertEquals(listOf(singleCoin.outpoint.transactionId), engine.state.value.spendableUtxos.map { it.outpoint.transactionId })
    }

    @Test
    fun queuedChildWithNonOrphanRejectionWhileParentIsSentBecomesFailedNotExpiredOrQueued() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val singleCoin = UtxoEntry(wallet.address, Outpoint("d2".repeat(32), 0), UtxoData(5_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(singleCoin))
        var clock = 1_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val a = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        clock += 1_000L
        val b = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record

        api.offlineError = null
        api.utxos.clear()
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            if (id == b.txId) {
                throw KaspaHttpException(400, "Rejected: storage mass limit exceeded")
            }
            api.postedTxs += tx
            api.knownTxs[id] = TransactionResponse(id, emptyList(), emptyList(), clock, null, isAccepted = false)
            PostTransactionResponse(id)
        }
        engine.refresh().getOrThrow()

        assertEquals(PaymentStatus.SENT, db.getPaymentByTxId(a.txId)!!.status)
        val bAfter = db.getPaymentByTxId(b.txId)!!
        assertEquals(PaymentStatus.FAILED, bAfter.status)
        assertTrue(bAfter.rawTxJson == null)
        // Parent a is still SENT (unaccepted), so its own input holds remain until ACCEPTED; failed child b released its change spend.
        assertTrue(db.getActiveHeldKeys(clock).contains(KaspaWalletEngine.outpointKey(singleCoin.outpoint)))
        assertTrue(db.getPendingChange(wallet.address).none { it.outpoint.transactionId.equals(b.txId, ignoreCase = true) })
        assertTrue(db.getPendingChange(wallet.address).any { it.outpoint.transactionId.equals(a.txId, ignoreCase = true) })
        assertTrue(engine.state.value.spendableUtxos.any { it.outpoint.transactionId.equals(a.txId, ignoreCase = true) })
    }

    @Test
    fun receivedHistoryCoversOutputsSumExternalSpendSkipMissingAddressCoinbaseRestoreCountAndBalanceIsolation() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val walletB = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!
        val ourAddr = wallet.address
        val ourSpk = KaspaAddress.getScriptPublicKey(ourAddr)
        val otherSpk = KaspaAddress.getScriptPublicKey(recipientAddr)
        val coin = UtxoEntry(ourAddr, Outpoint("e1".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(ourSpk), 5000, false))

        // Known sent tx in payment_records -> must never appear as received
        val ownSentTxId = "a0".repeat(32)
        KaspaPaymentLedger(db).putForTests(
            PaymentRecord(
                id = "sent-1",
                txId = ownSentTxId,
                fromAddress = ourAddr,
                toAddress = recipientAddr,
                amountSompi = 100_000_000L,
                feeSompi = 2_000L,
                status = PaymentStatus.CONFIRMED,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L
            )
        )

        val externalSenderInput = com.bitchat.android.kaspa.core.TransactionInput("11".repeat(32), 0, recipientAddr, 500_000_000L)
        val multiOutTxId = "b0".repeat(32)
        val kaspiumSelfSendTxId = "c0".repeat(32)
        val incompleteTxId = "d0".repeat(32)
        val unacceptedCoinbaseId = "e0".repeat(32)

        val txMultiOut = TransactionResponse(
            transactionId = multiOutTxId,
            inputsOrNull = listOf(externalSenderInput),
            outputs = listOf(
                com.bitchat.android.kaspa.core.TransactionOutput(120_000_000L, ourSpk, ourAddr, 0),
                com.bitchat.android.kaspa.core.TransactionOutput(80_000_000L, ourSpk, ourAddr, 1),
                com.bitchat.android.kaspa.core.TransactionOutput(299_000_000L, otherSpk, recipientAddr, 2)
            ),
            blockTime = 5_000L,
            payload = null,
            subnetworkId = "00".repeat(20),
            isAccepted = true
        )
        // Kaspium spend from same 24 words: not in payment_records, spends 10 KAS from us, sends 9 KAS change back -> net <= 0 -> no row
        val txKaspiumSelfSend = TransactionResponse(
            transactionId = kaspiumSelfSendTxId,
            inputsOrNull = listOf(com.bitchat.android.kaspa.core.TransactionInput("22".repeat(32), 0, ourAddr, 1_000_000_000L)),
            outputs = listOf(
                com.bitchat.android.kaspa.core.TransactionOutput(99_000_000L, otherSpk, recipientAddr, 0),
                com.bitchat.android.kaspa.core.TransactionOutput(900_000_000L, ourSpk, ourAddr, 1)
            ),
            blockTime = 6_000L,
            payload = null,
            subnetworkId = "00".repeat(20),
            isAccepted = true
        )
        val txAlreadySent = TransactionResponse(
            transactionId = ownSentTxId,
            inputsOrNull = listOf(externalSenderInput),
            outputs = listOf(com.bitchat.android.kaspa.core.TransactionOutput(50_000_000L, ourSpk, ourAddr, 0)),
            blockTime = 7_000L,
            payload = null,
            subnetworkId = "00".repeat(20),
            isAccepted = true
        )
        val txMissingAddr = TransactionResponse(
            transactionId = incompleteTxId,
            inputsOrNull = listOf(com.bitchat.android.kaspa.core.TransactionInput("33".repeat(32), 0, null, 200_000_000L)),
            outputs = listOf(com.bitchat.android.kaspa.core.TransactionOutput(150_000_000L, ourSpk, ourAddr, 0)),
            blockTime = 8_000L,
            payload = null,
            subnetworkId = "00".repeat(20),
            isAccepted = true
        )
        val txUnacceptedCoinbase = TransactionResponse(
            transactionId = unacceptedCoinbaseId,
            inputsOrNull = emptyList(),
            outputs = listOf(com.bitchat.android.kaspa.core.TransactionOutput(500_000_000L, ourSpk, ourAddr, 0)),
            blockTime = 9_000L,
            payload = null,
            subnetworkId = TransactionResponse.COINBASE_SUBNETWORK_ID,
            isAccepted = false
        )

        var txListForOurAddr = listOf(txMultiOut, txKaspiumSelfSend, txAlreadySent, txMissingAddr, txUnacceptedCoinbase)
        var txCount = 5
        var activeWallet = wallet
        val api = FakeKaspaApi(
            utxos = mutableListOf(coin),
            getTransactionsHandler = { addr ->
                if (addr.equals(ourAddr, ignoreCase = true)) txListForOurAddr else emptyList()
            },
            getTransactionsCountHandler = { TransactionsCountResponse(txCount) }
        )
        val engine = KaspaWalletEngine(db, api, { activeWallet }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)

        // Check baseline balance & UTXOs before any received rows
        engine.refresh(syncHistory = true).getOrThrow()
        assertEquals(1_000_000_000L, engine.state.value.balanceSompi)
        assertEquals(listOf(coin.outpoint.transactionId), engine.state.value.spendableUtxos.map { it.outpoint.transactionId })

        // 1, 2, 3, 4 (part 1), 5: only multi-output receive kept; skipped incomplete tx does not cache txCount
        val received1 = engine.state.value.receivedPayments
        assertEquals(listOf(multiOutTxId), received1.map { it.txId })
        assertEquals(200_000_000L, received1.single().amountSompi)
        assertEquals(1, api.getTransactionsCalls)
        assertEquals(null, db.getWalletState(ourAddr)?.lastTransactionsCount)

        // 4 (part 2): Once missing input address is filled in, plain refresh() retries even with same txCount
        txListForOurAddr = txListForOurAddr.map {
            if (it.transactionId == incompleteTxId) {
                it.copy(inputsOrNull = listOf(com.bitchat.android.kaspa.core.TransactionInput("33".repeat(32), 0, recipientAddr, 200_000_000L)))
            } else it
        }
        engine.refresh().getOrThrow()
        assertEquals(2, api.getTransactionsCalls)
        assertEquals(setOf(multiOutTxId, incompleteTxId), engine.state.value.receivedPayments.map { it.txId }.toSet())

        // 7: Second refresh with same count after all inputs resolved -> zero extra getTransactions calls!
        engine.refresh().getOrThrow()
        assertEquals(2, api.getTransactionsCalls)

        // 8: Balance & spendable UTXOs stay identical even with display-only received rows stored
        assertEquals(1_000_000_000L, engine.state.value.balanceSompi)
        assertEquals(listOf(coin.outpoint.transactionId), engine.state.value.spendableUtxos.map { it.outpoint.transactionId })

        // 6: Restore to wallet B -> only B's received rows show (none of wallet A's)
        activeWallet = walletB
        engine.resetMemoryState()
        engine.loadSnapshotFromDisk()
        assertTrue(engine.state.value.receivedPayments.isEmpty())
    }

    @Test
    fun visibleRefreshLoopPicksUpBalanceChangeSkipsOverlapAndStopsOnCancel() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin1 = UtxoEntry(wallet.address, Outpoint("f4".repeat(32), 0), UtxoData(100_000_000L, ScriptPublicKey(spk), 5000, false))
        val coin2 = UtxoEntry(wallet.address, Outpoint("f5".repeat(32), 0), UtxoData(200_000_000L, ScriptPublicKey(spk), 5001, false))
        val api = FakeKaspaApi(mutableListOf(coin1))
        val engine = KaspaWalletEngine(db, api, { wallet }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)

        engine.refresh(syncHistory = true).getOrThrow()
        assertEquals(100_000_000L, engine.state.value.balanceSompi)
        val initialCalls = api.getUtxoCalls

        // Incoming payment arrives remotely without manual refresh
        api.utxos += coin2
        val loopJob = launch { engine.runVisibleRefreshLoop(intervalMs = 20L) }
        var attempts = 0
        while (attempts < 100 && engine.state.value.balanceSompi != 300_000_000L) {
            delay(20L)
            attempts++
        }
        assertEquals(300_000_000L, engine.state.value.balanceSompi)
        assertTrue(api.getUtxoCalls > initialCalls)

        // When scope is cancelled, no further refresh calls occur
        loopJob.cancelAndJoin()
        val callsAtCancel = api.getUtxoCalls
        delay(100L)
        assertEquals(callsAtCancel, api.getUtxoCalls)
        // Overlapping ticks skip cleanly when a refresh is already running on slow Tor
        val inSlowRefresh = java.util.concurrent.CountDownLatch(1)
        val releaseSlowRefresh = java.util.concurrent.CountDownLatch(1)
        api.getUtxosHook = {
            if (inSlowRefresh.count > 0) {
                inSlowRefresh.countDown()
                releaseSlowRefresh.await(2, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        val manualSlow = launch(kotlinx.coroutines.Dispatchers.IO) { engine.refresh(forceFeeFetch = false) }
        assertTrue(inSlowRefresh.await(2, java.util.concurrent.TimeUnit.SECONDS))
        val callsDuringSlow = api.getUtxoCalls
        val overlapLoop = launch(kotlinx.coroutines.Dispatchers.IO) { engine.runVisibleRefreshLoop(intervalMs = 15L) }
        delay(80L)
        assertEquals(callsDuringSlow, api.getUtxoCalls)
        overlapLoop.cancelAndJoin()
        releaseSlowRefresh.countDown()
        manualSlow.join()
        api.getUtxosHook = null
    }

    @Test
    fun queuedChildFailureAfterRestartRestoresActiveParentChange() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val singleCoin = UtxoEntry(wallet.address, Outpoint("f6".repeat(32), 0), UtxoData(5_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(singleCoin))
        var clock = 2_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        // Parent sent online (change not yet indexed on-chain) -> child queued offline spending parent's change
        val a = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.Sent).record
        api.utxos.clear()
        api.knownTxs[a.txId] = TransactionResponse(a.txId, emptyList(), emptyList(), clock, null, isAccepted = false)

        api.offlineError = UnknownHostException("offline")
        clock += 1_000L
        val b = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        assertTrue(db.getPendingChange(wallet.address).none { it.outpoint.transactionId.equals(a.txId, ignoreCase = true) })

        // Simulate app restart before flushing offline queue, then reject queued child while parent stays SENT
        engine.resetMemoryState()
        engine.loadSnapshotFromDisk()
        api.offlineError = null
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            if (id == b.txId) throw KaspaHttpException(400, "Rejected: storage mass limit exceeded")
            PostTransactionResponse(id)
        }
        engine.refresh().getOrThrow()

        assertEquals(PaymentStatus.SENT, db.getPaymentByTxId(a.txId)!!.status)
        assertEquals(PaymentStatus.FAILED, db.getPaymentByTxId(b.txId)!!.status)
        assertTrue(db.getPendingChange(wallet.address).any { it.outpoint.transactionId.equals(a.txId, ignoreCase = true) })
        assertTrue(engine.state.value.spendableUtxos.any { it.outpoint.transactionId.equals(a.txId, ignoreCase = true) })
    }

    @Test
    fun sendPaymentFailsWithoutPostingOrHoldingWhenSignatureFailsSelfVerification() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("fe".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        val engine = KaspaWalletEngine(db, api, { wallet }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        KaspaTransactionSigner.signDigestForTests = { _, _ -> ByteArray(64) { 0x11 } }
        val outcome = try {
            engine.sendPayment(recipientAddr, 100_000_000L)
        } finally {
            KaspaTransactionSigner.signDigestForTests = null
        }

        assertTrue(outcome is SendOutcome.Failed)
        assertTrue(api.postedTxs.isEmpty())
        assertTrue(db.getPayments().isEmpty())
        assertTrue(db.getActiveHeldKeys().isEmpty())
    }

    @Test
    fun sendPaymentTreats200BrokenBodyFromOkHttpAsOutcomeUnknownNotFailed() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("fd".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))

        val server = MockWebServer()
        server.start()
        val httpClient = OkHttpClient()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val api = OkHttpKaspaApiClient(
                baseUrl = baseUrl,
                clientProvider = { httpClient },
                trackConnectionAdvisor = false
            )
            // 1) GET /addresses/{addr}/utxos in sendPayment
            server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body(Gson().toJson(listOf(coin))).build())
            // 2) GET /transactions/{txId} for covenant verification of coin
            server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body(plainFundingTxJson(coin)).build())
            // 3) POST /transactions -> HTTP 200 with non-object JSON body (throws non-IO JsonSyntaxException/IllegalStateException)
            server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("[]").build())
            // 4) GET /transactions/{txId} from SubmitConfirmation.isKnownAfterRejection
            server.enqueue(MockResponse.Builder().code(404).addHeader("Connection", "close").build())

            val engine = KaspaWalletEngine(db, api, { wallet }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
            val outcome = engine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L)

            assertTrue("Expected OutcomeUnknown but got $outcome", outcome is SendOutcome.OutcomeUnknown)
            val rec = (outcome as SendOutcome.OutcomeUnknown).record
            val persisted = db.getPaymentByTxId(rec.txId)!!
            assertEquals(PaymentStatus.OUTCOME_UNKNOWN, persisted.status)
            assertTrue(persisted.leftPhoneAtMs != null)
            assertTrue(persisted.rawTxJson != null)
            assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(persisted))
            assertTrue(engine.state.value.spendableUtxos.none { it.outpoint == coin.outpoint })
            assertEquals(4, server.requestCount)

            // Also verify 200 with truncated/malformed JSON syntax (MalformedJsonException cause) yields OutcomeUnknown.
            val coin2 = UtxoEntry(wallet.address, Outpoint("fb".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
            server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body(Gson().toJson(listOf(coin2))).build())
            server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body(plainFundingTxJson(coin2)).build())
            server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("{not valid json").build())
            repeat(1 + SubmitConfirmation.LOST_ANSWER_CHECKS) {
                server.enqueue(MockResponse.Builder().code(404).addHeader("Connection", "close").build())
            }
            val outcome2 = engine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L)
            assertTrue("Expected OutcomeUnknown for truncated JSON but got $outcome2", outcome2 is SendOutcome.OutcomeUnknown)
            assertEquals(PaymentStatus.OUTCOME_UNKNOWN, db.getPaymentByTxId((outcome2 as SendOutcome.OutcomeUnknown).record.txId)!!.status)
        } finally {
            db.close()
            httpClient.connectionPool.evictAll()
            server.close()
        }
    }

    @Test
    fun flushOfflineQueueTreatsNon4xxPostParseExceptionAsOutcomeUnknownNotFailed() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
            val spk = KaspaAddress.getScriptPublicKey(wallet.address)
            val coin = UtxoEntry(wallet.address, Outpoint("fc".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
            val api = FakeKaspaApi(mutableListOf(coin))
            val engine = KaspaWalletEngine(db, api, { wallet }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
            engine.refresh().getOrThrow()

            api.offlineError = UnknownHostException("offline")
            val queued = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record

            api.offlineError = null
            api.postHandler = { throw JsonSyntaxException("truncated 200 body") }
            engine.refresh().getOrThrow()

            val persisted = db.getPaymentByTxId(queued.txId)!!
            assertEquals(PaymentStatus.OUTCOME_UNKNOWN, persisted.status)
            assertTrue(persisted.leftPhoneAtMs != null)
            assertTrue(persisted.rawTxJson != null)
            assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(persisted))
            assertTrue(engine.state.value.spendableUtxos.none { it.outpoint == coin.outpoint })
        } finally {
            db.close()
        }
    }

    @Test
    fun onlinePayerResubmitsHandedOffPaymentAndTreatsAlreadyAcceptedAndMempoolAsSuccess() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin1 = UtxoEntry(wallet.address, Outpoint("aa".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val coin2 = UtxoEntry(wallet.address, Outpoint("bb".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5001, false))

        val server = MockWebServer()
        server.start()
        val httpClient = OkHttpClient()
        try {
            val api = OkHttpKaspaApiClient(
                baseUrl = server.url("/").toString().trimEnd('/'),
                clientProvider = { httpClient },
                trackConnectionAdvisor = false
            )
            var clock = 1_000_000L
            val ledger = KaspaPaymentLedger(db, nowMs = { clock })
            val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L, ledger = ledger)

            // Seed UTXOs via online refresh
            server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body(Gson().toJson(listOf(coin1, coin2))).build())
            server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body(plainFundingTxJson(coin1)).build())
            server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body(plainFundingTxJson(coin2)).build())
            server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"total":0}""").build())
            engine.refresh(forceFeeFetch = false).getOrThrow()

            // Queue two payments offline and mark both handed off to nearby phone
            server.enqueue(MockResponse.Builder().code(503).addHeader("Connection", "close").body("offline").build())
            val out1 = (engine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L) as SendOutcome.QueuedOffline).record
            clock += 5_000L
            server.enqueue(MockResponse.Builder().code(503).addHeader("Connection", "close").body("offline").build())
            val out2 = (engine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L) as SendOutcome.QueuedOffline).record
            engine.markPaymentHandedOff(out1.txId, clock)
            engine.markPaymentHandedOff(out2.txId, clock)

            // Reconnect: node answers "was already accepted" for out1 and "is already in the mempool" for out2.
            server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("[]").build())
            server.enqueue(MockResponse.Builder().code(404).addHeader("Connection", "close").build())
            server.enqueue(MockResponse.Builder().code(400).addHeader("Connection", "close").body("""{"error":"transaction ${out1.txId} was already accepted"}""").build())
            server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"is_accepted":true}""").build())
            server.enqueue(MockResponse.Builder().code(404).addHeader("Connection", "close").build())
            server.enqueue(MockResponse.Builder().code(400).addHeader("Connection", "close").body("""{"error":"transaction ${out2.txId} is already in the mempool"}""").build())
            server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"is_accepted":false}""").build())
            server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"transaction_id":"${out1.txId}","inputs":[],"outputs":[],"block_time":null,"payload":null,"is_accepted":true}""").build())
            server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"transaction_id":"${out2.txId}","inputs":[],"outputs":[],"block_time":null,"payload":null,"is_accepted":false}""").build())
            server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"total":0}""").build())

            engine.refresh(forceFeeFetch = false).getOrThrow()

            val p1 = db.getPaymentByTxId(out1.txId)!!
            val p2 = db.getPaymentByTxId(out2.txId)!!
            assertEquals(PaymentStatus.ACCEPTED, p1.status)
            assertEquals(PaymentStatus.SENT, p2.status)
            assertTrue(p1.handedOffAtMs != null && p2.handedOffAtMs != null)
            assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(p1))
            assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(p2))
        } finally {
            db.close()
            httpClient.connectionPool.evictAll()
            server.close()
        }
    }

    @Test
    fun highNetworkFeeBlocksUnconfirmedUpdatesSnapshotAndSucceedsAfterConfirm() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("aa".repeat(32), 0), UtxoData(5_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin), feeRate = 100.0)
        val engine = KaspaWalletEngine(db, api, { wallet }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)

        // Initial refresh at normal fee
        engine.refresh(forceFeeFetch = true).getOrThrow()
        assertFalse(engine.state.value.highNetworkFee)
        assertEquals(100L, engine.state.value.feeRateSompiPerGram)

        // Fee spikes to 2x cap (2,000 sompi/gram) before user taps Send
        val highRate = com.bitchat.android.kaspa.core.KaspaMass.MAX_NORMAL_FEE_RATE_SOMPI_PER_GRAM * 2L
        api.feeRate = highRate.toDouble()
        val refused = engine.sendPayment(
            toAddress = recipientAddr,
            amountSompi = 100_000_000L,
            allowHighFeeRate = false
        )
        assertTrue(refused is SendOutcome.Failed)
        assertEquals(KaspaWalletEngine.HIGH_NETWORK_FEE_MESSAGE, (refused as SendOutcome.Failed).message)
        assertTrue("snapshot must flip highNetworkFee=true on refused send", engine.state.value.highNetworkFee)
        assertEquals("snapshot must carry real high rate for accurate fee preview", highRate, engine.state.value.feeRateSompiPerGram)

        // Preview uses the real high rate from state and confirmed send passes SendFeeCheck
        val (previewFee, warn) = KaspaWalletUiModel.previewSendFee(
            engine.state.value.spendableUtxos,
            "1",
            engine.state.value.feeRateSompiPerGram,
            recipientAddr
        )
        assertEquals(null, warn)
        val confirmed = engine.sendPayment(
            toAddress = recipientAddr,
            amountSompi = 100_000_000L,
            expectedFeeSompi = previewFee,
            allowHighFeeRate = true
        )
        assertTrue("confirmed send at 2x cap must succeed, got $confirmed", confirmed is SendOutcome.Sent)

        // Forced refresh during a spike stores raw high rate in live state and capped rate on disk,
        // and an offline send after the spike signs at the capped cached rate.
        val spikeRate = com.bitchat.android.kaspa.core.KaspaMass.MAX_NORMAL_FEE_RATE_SOMPI_PER_GRAM * 3L
        api.feeRate = spikeRate.toDouble()
        engine.refresh(forceFeeFetch = true).getOrThrow()
        assertTrue(engine.state.value.highNetworkFee)
        assertEquals(spikeRate, engine.state.value.feeRateSompiPerGram)
        assertEquals(
            com.bitchat.android.kaspa.core.KaspaMass.MAX_NORMAL_FEE_RATE_SOMPI_PER_GRAM,
            db.getWalletState(wallet.address)?.cachedFeeRate
        )

        // Fee rises R -> R+5 between quote and send -> fee-changed updates live state so next retry succeeds
        val (stalePreview, _) = KaspaWalletUiModel.previewSendFee(
            engine.state.value.spendableUtxos,
            "1",
            engine.state.value.feeRateSompiPerGram,
            recipientAddr
        )
        api.feeRate = (spikeRate + 5L).toDouble()
        val feeChanged = engine.sendPayment(
            toAddress = recipientAddr,
            amountSompi = 100_000_000L,
            expectedFeeSompi = stalePreview,
            allowHighFeeRate = true
        )
        assertTrue("expected fee-changed failure, got $feeChanged", feeChanged is SendOutcome.Failed)
        assertEquals(spikeRate + 5L, engine.state.value.feeRateSompiPerGram)

        val (freshPreview, _) = KaspaWalletUiModel.previewSendFee(
            engine.state.value.spendableUtxos,
            "1",
            engine.state.value.feeRateSompiPerGram,
            recipientAddr
        )
        val retryAfterUpdate = engine.sendPayment(
            toAddress = recipientAddr,
            amountSompi = 100_000_000L,
            expectedFeeSompi = freshPreview,
            allowHighFeeRate = true
        )
        assertTrue("retry after updated state fee must succeed, got $retryAfterUpdate", retryAfterUpdate is SendOutcome.Sent)

        // Offline send after spike uses capped cached fee rate (1,000 sompi/gram), not spikeRate
        api.offlineError = java.io.IOException("offline")
        val offlineRes = engine.sendPayment(
            toAddress = recipientAddr,
            amountSompi = 100_000_000L,
            allowOfflineQueue = true
        )
        assertTrue("offline send must queue, got $offlineRes", offlineRes is SendOutcome.QueuedOffline)
        val cappedExpectedFee = com.bitchat.android.kaspa.core.SendFeeModel.baseFee(
            1,
            com.bitchat.android.kaspa.core.KaspaMass.MAX_NORMAL_FEE_RATE_SOMPI_PER_GRAM
        )
        assertEquals(cappedExpectedFee, (offlineRes as SendOutcome.QueuedOffline).record.feeSompi)
    }

    @Test
    fun manualRefreshStillConfirmsAcceptedPaymentOlderThanOneHourAndStatusTransitionResetsBackoff() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("aa".repeat(32), 0), UtxoData(5_000_000_000L, ScriptPublicKey(spk), 5000, false))
        var clock = 1_000_000L
        val api = FakeKaspaApi(mutableListOf(coin), feeRate = 100.0)
        val ledger = KaspaPaymentLedger(db, nowMs = { clock })
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L, ledger = ledger)

        val sent = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.Sent).record
        val txId = sent.txId.lowercase()

        // 1. Two unaccepted background checks raise backoff from 5s -> 10s -> 20s
        api.knownTxs[txId] = TransactionResponse(txId, emptyList(), emptyList(), null, null, isAccepted = false)
        engine.refresh(forceFeeFetch = false, respectPollBackoff = true).getOrThrow()
        assertEquals(5_000L, engine.nextBackgroundPollDelayMs(clock))
        clock += 5_000L
        engine.refresh(forceFeeFetch = false, respectPollBackoff = true).getOrThrow()
        assertEquals(10_000L, engine.nextBackgroundPollDelayMs(clock))

        // 2. Status transition SENT -> ACCEPTED resets backoff cleanly to 5s
        clock += 10_000L
        api.knownTxs[txId] = TransactionResponse(txId, emptyList(), emptyList(), null, null, isAccepted = true, acceptingBlockTime = null)
        engine.refresh(forceFeeFetch = false, respectPollBackoff = true).getOrThrow()
        assertEquals(PaymentStatus.ACCEPTED, db.getPaymentByTxId(txId)!!.status)
        assertEquals(5_000L, engine.nextBackgroundPollDelayMs(clock))

        // 3. After >1 hour in ACCEPTED, background poll skips it, but manual refresh still confirms it
        clock += KaspaWalletEngine.ACCEPTED_ACTIVE_WINDOW_MS + 60_000L
        api.knownTxs[txId] = TransactionResponse(txId, emptyList(), emptyList(), clock, null, isAccepted = true, acceptingBlockTime = clock)
        engine.refresh(forceFeeFetch = false, respectPollBackoff = true).getOrThrow()
        assertEquals(PaymentStatus.ACCEPTED, db.getPaymentByTxId(txId)!!.status)

        engine.refresh(forceFeeFetch = false, respectPollBackoff = false).getOrThrow()
        assertEquals(PaymentStatus.CONFIRMED, db.getPaymentByTxId(txId)!!.status)
    }

    @Test
    fun sendPaymentSyncsFreshUtxosIntoStateSoUtxoDrivenFeeChangeRecoversOnRetry() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val singleBigCoin = UtxoEntry(wallet.address, Outpoint("11".repeat(32), 0), UtxoData(500_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(singleBigCoin), feeRate = 100.0)
        val engine = KaspaWalletEngine(db, api, { wallet }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)

        // Initial refresh sees 1 big coin -> 1-input fee preview
        engine.refresh(forceFeeFetch = true).getOrThrow()
        val initialEval = KaspaTipSheetModel.evaluate(
            engine.state.value.spendableUtxos,
            100_000_000L,
            engine.state.value.feeRateSompiPerGram,
            recipientAddr
        )

        // Before Send, UTXO set changes to two smaller coins (requiring 2 inputs -> higher fee)
        val small1 = UtxoEntry(wallet.address, Outpoint("22".repeat(32), 0), UtxoData(70_000_000L, ScriptPublicKey(spk), 5001, false))
        val small2 = UtxoEntry(wallet.address, Outpoint("33".repeat(32), 0), UtxoData(70_000_000L, ScriptPublicKey(spk), 5002, false))
        api.utxos = mutableListOf(small1, small2)

        val firstAttempt = engine.sendPayment(
            toAddress = recipientAddr,
            amountSompi = 100_000_000L,
            expectedFeeSompi = initialEval.estimatedFeeSompi
        )
        assertTrue("Expected fee-changed failure when extra input is needed", firstAttempt is SendOutcome.Failed)
        assertEquals(140_000_000L, engine.state.value.balanceSompi)
        assertEquals(2, engine.state.value.spendableUtxos.size)

        // Re-evaluate against updated live state -> retry succeeds
        val refreshedEval = KaspaTipSheetModel.evaluate(
            engine.state.value.spendableUtxos,
            100_000_000L,
            engine.state.value.feeRateSompiPerGram,
            recipientAddr
        )
        val retry = engine.sendPayment(
            toAddress = recipientAddr,
            amountSompi = 100_000_000L,
            expectedFeeSompi = refreshedEval.estimatedFeeSompi
        )
        assertTrue("Retry with synced spendableUtxos must succeed, got $retry", retry is SendOutcome.Sent)
    }

    @Test
    fun pollActivePaymentsIgnoresMismatchedTransactionIdAndBacksOff() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("44".repeat(32), 0), UtxoData(500_000_000L, ScriptPublicKey(spk), 5000, false))
        var clock = 1_000_000L
        var tipPublishedCount = 0
        val api = FakeKaspaApi(mutableListOf(coin))
        val ledger = KaspaPaymentLedger(db, nowMs = { clock })
        val engine = KaspaWalletEngine(
            db = db,
            api = api,
            walletProvider = { wallet },
            onTipAccepted = { tipPublishedCount++; true },
            nowMs = { clock },
            lookupCheckDelayMs = 0L,
            orphanWaitDelayMs = 0L,
            ledger = ledger
        )

        val sent = (engine.sendPayment(recipientAddr, 100_000_000L, tipRecipientPubkey = "ab".repeat(32)) as SendOutcome.Sent).record
        val txId = sent.txId.lowercase()
        val wrongTxId = "99".repeat(32)

        // Malicious/faulty mirror returns a DIFFERENT accepted txId for our queried txId.
        api.knownTxs[txId] = TransactionResponse(
            transactionId = wrongTxId,
            inputsOrNull = emptyList(),
            outputs = emptyList(),
            blockTime = clock,
            payload = null,
            isAccepted = true,
            acceptingBlockTime = clock
        )
        // Advance past grace period to prove mismatch is NOT treated as 404/EXPIRED either.
        clock += KaspaWalletEngine.UNKNOWN_GRACE_PERIOD_MS + 60_000L
        engine.refresh(forceFeeFetch = false, respectPollBackoff = true).getOrThrow()

        val after = db.getPaymentByTxId(txId)!!
        assertEquals(PaymentStatus.SENT, after.status)
        assertEquals(0, tipPublishedCount)
        assertEquals(5_000L, engine.nextBackgroundPollDelayMs(clock))
    }

    @Test
    fun pollUncertainLateLandingIgnoresMismatchedTransactionId() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("55".repeat(32), 0), UtxoData(500_000_000L, ScriptPublicKey(spk), 5000, false))
        var clock = 2_000_000L
        val api = FakeKaspaApi(mutableListOf(coin))
        val ledger = KaspaPaymentLedger(db, nowMs = { clock })
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L, ledger = ledger)

        val oldTxId = "aa".repeat(32)
        val repeatTxId = "bb".repeat(32)
        val wrongTxId = "cc".repeat(32)
        val inputKey = "${"55".repeat(32)}:0"

        // Seed an EXPIRED UNCERTAIN payment and an active replacement sharing the same input.
        ledger.putForTests(
            PaymentRecord(
                id = oldTxId,
                txId = oldTxId,
                fromAddress = wallet.address,
                toAddress = recipientAddr,
                amountSompi = 100_000_000L,
                feeSompi = 200_000L,
                status = PaymentStatus.EXPIRED,
                endReason = PaymentEndReason.UNCERTAIN,
                inputOutpoints = listOf(inputKey),
                createdAtMs = clock - 10_000L,
                updatedAtMs = clock - 5_000L,
                broadcastAtMs = clock - 10_000L,
                leftPhoneAtMs = clock - 10_000L
            )
        )
        ledger.putForTests(
            PaymentRecord(
                id = repeatTxId,
                txId = repeatTxId,
                fromAddress = wallet.address,
                toAddress = recipientAddr,
                amountSompi = 100_000_000L,
                feeSompi = 200_000L,
                status = PaymentStatus.SENT,
                inputOutpoints = listOf(inputKey),
                createdAtMs = clock - 2_000L,
                updatedAtMs = clock - 2_000L,
                broadcastAtMs = clock - 2_000L,
                leftPhoneAtMs = clock - 2_000L
            )
        )

        api.knownTxs[oldTxId] = TransactionResponse(
            transactionId = wrongTxId,
            inputsOrNull = emptyList(),
            outputs = emptyList(),
            blockTime = clock,
            payload = null,
            isAccepted = true,
            acceptingBlockTime = clock
        )
        api.knownTxs[repeatTxId] = TransactionResponse(
            transactionId = repeatTxId,
            inputsOrNull = emptyList(),
            outputs = emptyList(),
            blockTime = clock,
            payload = null,
            isAccepted = false
        )

        engine.refresh(forceFeeFetch = false, respectPollBackoff = false).getOrThrow()

        assertEquals(PaymentStatus.EXPIRED, db.getPaymentByTxId(oldTxId)!!.status)
        assertEquals(PaymentStatus.SENT, db.getPaymentByTxId(repeatTxId)!!.status)
    }

    @Test
    fun okHttpGetTransactionRejectsMismatchedOrMissingTransactionId() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val api = OkHttpKaspaApiClient(
                clientProvider = { OkHttpClient() },
                baseUrl = server.url("").toString().trimEnd('/'),
                trackConnectionAdvisor = false
            )
            val queriedTxId = "12".repeat(32)
            val wrongTxId = "34".repeat(32)

            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Connection", "close")
                    .body("""{"transaction_id":"$wrongTxId","inputs":[],"outputs":[],"is_accepted":true}""")
                    .build()
            )
            var mismatchThrew = false
            try {
                api.getTransaction(queriedTxId)
            } catch (_: java.io.IOException) {
                mismatchThrew = true
            }
            assertTrue("Expected IOException on mismatched transaction_id", mismatchThrew)

            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Connection", "close")
                    .body("""{"transaction_id":null,"inputs":[],"outputs":[],"is_accepted":true}""")
                    .build()
            )
            var nullThrew = false
            try {
                api.getTransaction(queriedTxId)
            } catch (_: java.io.IOException) {
                nullThrew = true
            }
            assertTrue("Expected IOException on null transaction_id", nullThrew)

            // getTransactionAcceptance must also require a non-blank matching transaction_id
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Connection", "close")
                    .body("""{"is_accepted":true}""")
                    .build()
            )
            var accMissingThrew = false
            try {
                api.getTransactionAcceptance(queriedTxId)
            } catch (_: java.io.IOException) {
                accMissingThrew = true
            }
            assertTrue("Expected IOException on missing transaction_id in acceptance response", accMissingThrew)

            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Connection", "close")
                    .body("""{"transaction_id":"$wrongTxId","is_accepted":true}""")
                    .build()
            )
            var accMismatchThrew = false
            try {
                api.getTransactionAcceptance(queriedTxId)
            } catch (_: java.io.IOException) {
                accMismatchThrew = true
            }
            assertTrue("Expected IOException on mismatched transaction_id in acceptance response", accMismatchThrew)

            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Connection", "close")
                    .body("""{"transaction_id":"$queriedTxId","is_accepted":true}""")
                    .build()
            )
            val validAcc = api.getTransactionAcceptance(queriedTxId)
            assertEquals(true, validAcc?.isAccepted)
            assertEquals(queriedTxId, validAcc?.transactionId)
        } finally {
            server.close()
        }
    }

    @Test
    fun checkSinglePaymentAcceptanceIgnoresMissingTransactionId() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("45".repeat(32), 0), UtxoData(500_000_000L, ScriptPublicKey(spk), 5000, false))
        var tipPublishedCount = 0
        val api = FakeKaspaApi(
            utxos = mutableListOf(coin),
            getTransactionAcceptanceHandler = { TransactionAcceptanceResponse(isAccepted = true, transactionId = null) }
        )
        val engine = KaspaWalletEngine(
            db = db,
            api = api,
            walletProvider = { wallet },
            onTipAccepted = { tipPublishedCount++; true },
            lookupCheckDelayMs = 0L,
            orphanWaitDelayMs = 0L
        )

        val outcome = engine.sendPayment(recipientAddr, 100_000_000L, tipRecipientPubkey = "ab".repeat(32))
        assertTrue(outcome is SendOutcome.Sent)
        val rec = (outcome as SendOutcome.Sent).record
        assertEquals(PaymentStatus.SENT, rec.status)
        assertEquals(0, tipPublishedCount)
    }

    @Test
    fun refreshRethrowsCancellationFromTransactionCountAndHistoryFetches() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("71".repeat(32), 0), UtxoData(500_000_000L, ScriptPublicKey(spk), 5000, false))

        val apiCountCancel = FakeKaspaApi(mutableListOf(coin)).apply {
            getTransactionsCountHandler = { throw kotlinx.coroutines.CancellationException("cancelled count") }
        }
        val engine1 = KaspaWalletEngine(db, apiCountCancel, { wallet }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        var countCancelled = false
        try {
            engine1.refresh(forceFeeFetch = false, syncHistory = true)
        } catch (_: kotlinx.coroutines.CancellationException) {
            countCancelled = true
        }
        assertTrue("Expected CancellationException to propagate from getTransactionsCount", countCancelled)
        assertEquals(0L, engine1.state.value.balanceSompi)

        val apiHistoryCancel = FakeKaspaApi(mutableListOf(coin)).apply {
            getTransactionsCountHandler = { TransactionsCountResponse(2) }
            getTransactionsHandler = { throw kotlinx.coroutines.CancellationException("cancelled history") }
        }
        val engine2 = KaspaWalletEngine(db, apiHistoryCancel, { wallet }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        var historyCancelled = false
        try {
            engine2.refresh(forceFeeFetch = false, syncHistory = true)
        } catch (_: kotlinx.coroutines.CancellationException) {
            historyCancelled = true
        }
        assertTrue("Expected CancellationException to propagate from getTransactions", historyCancelled)
        assertEquals(0L, engine2.state.value.balanceSompi)
    }

    @Test
    fun backgroundPollDelaySuspendsWhenIdleAndWakesForNewPaymentDespiteBackoff() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin1 = UtxoEntry(wallet.address, Outpoint("81".repeat(32), 0), UtxoData(500_000_000L, ScriptPublicKey(spk), 5000, false))
        val coin2 = UtxoEntry(wallet.address, Outpoint("82".repeat(32), 0), UtxoData(500_000_000L, ScriptPublicKey(spk), 5001, false))
        var clock = 5_000_000L
        var wakeCalls = 0
        val api = FakeKaspaApi(mutableListOf(coin1, coin2))
        val ledger = KaspaPaymentLedger(db, nowMs = { clock })
        val engine = KaspaWalletEngine(
            db = db,
            api = api,
            walletProvider = { wallet },
            nowMs = { clock },
            lookupCheckDelayMs = 0L,
            orphanWaitDelayMs = 0L,
            ledger = ledger,
            onPaymentActivity = { wakeCalls++ }
        )

        // With zero active payments, background loop should suspend cleanly (delay == null).
        engine.refresh(forceFeeFetch = false).getOrThrow()
        assertEquals(null, engine.nextBackgroundPollDelayMsOrNull(clock))

        // Send first payment -> triggers onPaymentActivity and starts at 5s poll delay.
        val first = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.Sent).record
        assertEquals(1, wakeCalls)
        assertEquals(5_000L, engine.nextBackgroundPollDelayMsOrNull(clock))

        // Drive first payment backoff up to 5 minutes (MAX_POLL_BACKOFF_MS).
        api.knownTxs[first.txId.lowercase()] = TransactionResponse(first.txId.lowercase(), emptyList(), emptyList(), null, null, isAccepted = false)
        repeat(8) {
            val step = engine.nextBackgroundPollDelayMsOrNull(clock)!!
            clock += step
            engine.refresh(forceFeeFetch = false, respectPollBackoff = true).getOrThrow()
        }
        assertEquals(KaspaWalletEngine.MAX_POLL_BACKOFF_MS, engine.nextBackgroundPollDelayMsOrNull(clock))

        // Sending a second payment wakes the loop and drops the next delay back to 5s.
        val second = engine.sendPayment(recipientAddr, 100_000_000L)
        assertTrue(second is SendOutcome.Sent)
        assertEquals(2, wakeCalls)
        assertEquals(5_000L, engine.nextBackgroundPollDelayMsOrNull(clock))
    }

    @Test
    fun lateLandingToAcceptedDuringRefreshWakesIdleBackgroundPollLoop() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("83".repeat(32), 0), UtxoData(500_000_000L, ScriptPublicKey(spk), 5000, false))
        var clock = 10_000_000L
        var wakeCalls = 0
        val api = FakeKaspaApi(mutableListOf(coin))
        val ledger = KaspaPaymentLedger(db, nowMs = { clock })
        val engine = KaspaWalletEngine(
            db = db,
            api = api,
            walletProvider = { wallet },
            nowMs = { clock },
            lookupCheckDelayMs = 0L,
            orphanWaitDelayMs = 0L,
            ledger = ledger,
            onPaymentActivity = { wakeCalls++ }
        )

        val txId = "84".repeat(32)
        ledger.putForTests(
            PaymentRecord(
                id = txId,
                txId = txId,
                fromAddress = wallet.address,
                toAddress = recipientAddr,
                amountSompi = 100_000_000L,
                feeSompi = 200_000L,
                status = PaymentStatus.EXPIRED,
                endReason = PaymentEndReason.UNCERTAIN,
                inputOutpoints = listOf("${"83".repeat(32)}:0"),
                createdAtMs = clock - 600_000L,
                updatedAtMs = clock - 60_000L,
                broadcastAtMs = clock - 600_000L,
                leftPhoneAtMs = clock - 600_000L
            )
        )

        // Initially idle: no active payments, loop would suspend.
        engine.loadSnapshotFromDisk()
        assertEquals(null, engine.nextBackgroundPollDelayMsOrNull(clock))
        assertEquals(0, wakeCalls)

        // Late landing appears as ACCEPTED (without acceptingBlockTime yet) during a visible-screen refresh.
        api.knownTxs[txId] = TransactionResponse(
            transactionId = txId,
            inputsOrNull = emptyList(),
            outputs = emptyList(),
            blockTime = clock,
            payload = null,
            isAccepted = true,
            acceptingBlockTime = null
        )
        engine.refresh(forceFeeFetch = false, respectPollBackoff = false).getOrThrow()

        assertEquals(PaymentStatus.ACCEPTED, db.getPaymentByTxId(txId)!!.status)
        assertEquals(1, wakeCalls)
        assertEquals(5_000L, engine.nextBackgroundPollDelayMsOrNull(clock))
    }
}
