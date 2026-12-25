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
import java.net.SocketTimeoutException

@RunWith(RobolectricTestRunner::class)
class KaspaWalletMempoolRepostTest {
    private class FakeKaspaApi(
        var utxos: MutableList<UtxoEntry> = mutableListOf(),
        var postHandler: ((RawTransaction) -> PostTransactionResponse)? = null
    ) : KaspaApi {
        val knownTxs = mutableMapOf<String, TransactionResponse>()
        val postedTxIds = mutableSetOf<String>()
        var postCalls = 0
        var lastPostedTx: RawTransaction? = null

        override suspend fun getBalance(address: String): BalanceResponse =
            BalanceResponse(address, utxos.filter { it.address.equals(address, ignoreCase = true) }.sumOf { it.utxoEntry.amount })

        override suspend fun getUtxos(address: String): List<UtxoEntry> =
            utxos.filter { it.address.equals(address, ignoreCase = true) }

        override suspend fun getFeeEstimate(): FeeEstimateResponse =
            FeeEstimateResponse(FeeBucket(100.0, 1.0), listOf(FeeBucket(100.0, 2.0)), listOf(FeeBucket(100.0, 5.0)))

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
            postCalls++
            lastPostedTx = transaction
            val txId = KaspaTransactionId.compute(transaction).lowercase()
            postedTxIds += txId
            postHandler?.let { return it(transaction) }
            return PostTransactionResponse(txId)
        }
    }

    private val testSeedHex = "11".repeat(32)
    private val recipientAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address

    @Test
    fun `sent payment waiting in mempool after 6 min reposts gets already in mempool stays SENT and keeps holds`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("7a".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        var clock = 1_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine.refresh().getOrThrow()

        val sent = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.Sent).record
        val initialBroadcastAt = sent.broadcastAtMs!!
        assertNotNull(db.getPaymentByTxId(sent.txId)!!.rawTxJson)
        val initialPost = api.lastPostedTx!!

        clock += 6 * 60_000L
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            throw KaspaHttpException(400, "Rejected transaction: transaction $id is already in the mempool")
        }
        engine.refresh().getOrThrow()

        assertEquals(2, api.postCalls)
        assertEquals(initialPost, api.lastPostedTx)
        val updated = db.getPaymentByTxId(sent.txId)!!
        assertEquals(PaymentStatus.SENT, updated.status)
        assertEquals(initialBroadcastAt, updated.broadcastAtMs)
        assertEquals(clock, updated.updatedAtMs)
        assertNotNull(updated.rawTxJson)
        assertTrue(db.getActiveHeldKeys(clock).contains("${"7a".repeat(32)}:0"))

        clock += 60_000L
        engine.refresh().getOrThrow()
        assertEquals(2, api.postCalls)

        api.knownTxs[sent.txId] = TransactionResponse(sent.txId, emptyList(), emptyList(), clock, null, isAccepted = true)
        engine.refresh().getOrThrow()
        val accepted = db.getPaymentByTxId(sent.txId)!!
        assertEquals(PaymentStatus.ACCEPTED, accepted.status)
        assertNull(accepted.rawTxJson)
    }

    @Test
    fun `dropped mempool payment reposts successfully and stays SENT`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("8a".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        var clock = 2_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine.refresh().getOrThrow()

        val sent = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.Sent).record
        val initialBroadcastAt = sent.broadcastAtMs!!

        clock += 6 * 60_000L
        engine.refresh().getOrThrow()

        assertEquals(2, api.postCalls)
        val updated = db.getPaymentByTxId(sent.txId)!!
        assertEquals(PaymentStatus.SENT, updated.status)
        assertEquals(initialBroadcastAt, updated.broadcastAtMs)
        assertEquals(clock, updated.updatedAtMs)
        assertNotNull(updated.rawTxJson)
        assertTrue(db.getActiveHeldKeys(clock).contains("${"8a".repeat(32)}:0"))
    }

    @Test
    fun `repost clean 4xx rejection marks FAILED and releases holds while 5xx or timeout leaves untouched`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("9a".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        var clock = 3_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine.refresh().getOrThrow()

        api.postHandler = { throw SocketTimeoutException("timeout on submit") }
        val unknown = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.OutcomeUnknown).record
        assertNotNull(unknown.rawTxJson)

        clock += 6 * 60_000L
        api.postHandler = { throw KaspaHttpException(503, "Service Unavailable") }
        engine.refresh().getOrThrow()
        assertEquals(PaymentStatus.OUTCOME_UNKNOWN, db.getPaymentByTxId(unknown.txId)!!.status)
        assertTrue(db.getActiveHeldKeys(clock).contains("${"9a".repeat(32)}:0"))

        clock += 10_000L
        api.postHandler = { throw KaspaHttpException(400, "Rejected transaction: storage mass exceeds limit") }
        engine.refresh().getOrThrow()
        val failed = db.getPaymentByTxId(unknown.txId)!!
        assertEquals(PaymentStatus.FAILED, failed.status)
        assertNull(failed.rawTxJson)
        assertFalse(db.getActiveHeldKeys(clock).contains("${"9a".repeat(32)}:0"))
        assertEquals(1_000_000_000L, engine.state.value.balanceSompi)
    }
}
