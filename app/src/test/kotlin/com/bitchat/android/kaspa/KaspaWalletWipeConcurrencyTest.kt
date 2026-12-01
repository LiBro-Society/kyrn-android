package com.bitchat.android.kaspa

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.identity.SecureIdentityStateManager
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
import com.bitchat.android.kaspa.core.TransactionResponse
import com.bitchat.android.kaspa.core.TransactionsCountResponse
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class KaspaWalletWipeConcurrencyTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        KaspaWalletRuntime.resetForTests()
        KaspaDatabase.getInstance(context).wipeAll()
        FeedNetwork.offlineForTests = true
        FeedAccount.secureProvider = { ctx ->
            SecureIdentityStateManager(
                ctx.getSharedPreferences("test_secure_prefs_wipe", Context.MODE_PRIVATE),
                testOnly = true
            )
        }
        context.getSharedPreferences("test_secure_prefs_wipe", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.resetForTests()
        FeedDatabase.getInstance(context).wipeAll()
    }

    @After
    fun tearDown() = runBlocking {
        KaspaWalletRuntime.resetForTests()
        KaspaDatabase.getInstance(context).wipeAll()
        FeedAccount.wipe(context)
        FeedAccount.resetForTests()
        context.getSharedPreferences("test_secure_prefs_wipe", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.secureProvider = null
        FeedNetwork.offlineForTests = false
        FeedDatabase.getInstance(context).wipeAll()
    }

    private fun seedWalletData(db: KaspaDatabase, address: String, now: Long): UtxoEntry {
        val spk = KaspaAddress.getScriptPublicKey(address)
        val recipient = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val coin = UtxoEntry(
            address = address,
            outpoint = Outpoint("a1".repeat(32), 0),
            utxoEntry = UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false)
        )
        val change = UtxoEntry(
            address = address,
            outpoint = Outpoint("b2".repeat(32), 1),
            utxoEntry = UtxoData(400_000_000L, ScriptPublicKey(spk), 5001, false)
        )
        db.replaceCachedUtxos(address, listOf(coin), now)
        db.putUtxoCovenantCheck(address, KaspaWalletEngine.outpointKey(coin.outpoint), isPlainKas = true, nowMs = now)
        KaspaPaymentLedger(db, nowMs = { now }).putForTests(
            PaymentRecord(
                id = "seeded-pay",
                txId = "c3".repeat(32),
                fromAddress = address,
                toAddress = recipient,
                amountSompi = 500_000_000L,
                feeSompi = 2_000L,
                status = PaymentStatus.SENT,
                inputOutpoints = listOf("${coin.outpoint.transactionId}:0"),
                changeUtxo = change,
                createdAtMs = now,
                updatedAtMs = now,
                broadcastAtMs = now,
                leftPhoneAtMs = now
            )
        )
        db.updateWalletState(address, 1_000_000_000L, 1L, true, now, 1)
        return coin
    }

    @Test
    fun `panic wipe finishes within 4s while getUtxos hangs and leaves no wallet rows`() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        val walletAddr = FeedAccount.walletAddress(context)!!
        val db = KaspaDatabase.getInstance(context)
        val seededCoin = seedWalletData(db, walletAddr, 1_000_000L)

        val utxosEntered = CompletableDeferred<Unit>()
        val releaseUtxos = CountDownLatch(1)
        val fakeApi = object : KaspaApi {
            override suspend fun getBalance(address: String) = BalanceResponse(address, 0L)
            override suspend fun getUtxos(address: String): List<UtxoEntry> {
                utxosEntered.complete(Unit)
                releaseUtxos.await(15, TimeUnit.SECONDS)
                return listOf(seededCoin)
            }
            override suspend fun getFeeEstimate() =
                FeeEstimateResponse(FeeBucket(100.0, 1.0), listOf(FeeBucket(100.0, 2.0)), listOf(FeeBucket(100.0, 5.0)))
            override suspend fun getVirtualDaaScore(): Long = 10_000L
            override suspend fun getTransaction(txId: String): TransactionResponse? = null
            override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
            override suspend fun getTransactions(address: String, limit: Int): List<TransactionResponse> = emptyList()
            override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(0)
            override suspend fun postTransaction(transaction: RawTransaction) =
                PostTransactionResponse(KaspaTransactionId.compute(transaction).lowercase())
        }
        KaspaWalletRuntime.apiForTests = fakeApi

        val engine = KaspaWalletRuntime.engine(context)
        val hungRefresh = launch(Dispatchers.IO) { engine.refresh() }
        utxosEntered.await()

        val startNs = System.nanoTime()
        var elapsedMs = 0L
        val wiped = try {
            FeedAccount.wipe(context).also {
                elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                assertTrue("Expected panic wipe to finish within 4000ms, took ${elapsedMs}ms", elapsedMs < 4_000L)
                assertTrue(db.getPayments(100).isEmpty())
                assertTrue(db.getCachedUtxos(walletAddr).isEmpty())
                assertNull(db.getUtxoCovenantCheck(walletAddr, KaspaWalletEngine.outpointKey(seededCoin.outpoint)))
                assertTrue(db.getPendingChange(walletAddr).isEmpty())
                assertTrue(db.getActiveHeldKeys(0L).isEmpty())
                assertNull(db.getWalletState(walletAddr))
                assertTrue(db.getReceivedPaymentsForAddress(walletAddr).isEmpty())
                assertEquals(WalletUiSnapshot(), engine.state.value)
            }
        } finally {
            releaseUtxos.countDown()
        }
        hungRefresh.join()

        assertTrue(wiped)
        assertTrue(db.getPayments(100).isEmpty())
        assertTrue(db.getCachedUtxos(walletAddr).isEmpty())
        assertTrue(db.getPendingChange(walletAddr).isEmpty())
        assertTrue(db.getActiveHeldKeys(0L).isEmpty())
        assertNull(db.getWalletState(walletAddr))
        assertTrue(db.getReceivedPaymentsForAddress(walletAddr).isEmpty())
        assertEquals(WalletUiSnapshot(), engine.state.value)
    }

    @Test
    fun `wipe blocks in-flight sendPayment whose getUtxos hung from posting or writing rows back`() = runBlocking {
        val db = KaspaDatabase.createInMemoryForTests(context)
        val wallet = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!
        val recipient = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val seededCoin = seedWalletData(db, wallet.address, 2_000_000L)

        val utxosEntered = CompletableDeferred<Unit>()
        val releaseUtxos = CountDownLatch(1)
        val postedTxs = mutableListOf<RawTransaction>()
        val fakeApi = object : KaspaApi {
            override suspend fun getBalance(address: String) = BalanceResponse(address, 1_000_000_000L)
            override suspend fun getUtxos(address: String): List<UtxoEntry> {
                utxosEntered.complete(Unit)
                releaseUtxos.await(15, TimeUnit.SECONDS)
                return listOf(seededCoin)
            }
            override suspend fun getFeeEstimate() =
                FeeEstimateResponse(FeeBucket(100.0, 1.0), listOf(FeeBucket(100.0, 2.0)), listOf(FeeBucket(100.0, 5.0)))
            override suspend fun getVirtualDaaScore(): Long = 10_000L
            override suspend fun getTransaction(txId: String): TransactionResponse? = null
            override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
            override suspend fun getTransactions(address: String, limit: Int): List<TransactionResponse> = emptyList()
            override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(0)
            override suspend fun postTransaction(transaction: RawTransaction): PostTransactionResponse {
                postedTxs += transaction
                return PostTransactionResponse(KaspaTransactionId.compute(transaction).lowercase())
            }
        }
        val engine = KaspaWalletEngine(db, fakeApi, { wallet }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)

        val inFlightSend = async(Dispatchers.IO) { engine.sendPayment(recipient, 100_000_000L) }
        utxosEntered.await()

        val startNs = System.nanoTime()
        engine.wipe(db)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        releaseUtxos.countDown()
        val outcome = inFlightSend.await()

        assertTrue("Expected wipe to finish within 4000ms, took ${elapsedMs}ms", elapsedMs < 4_000L)
        assertTrue(outcome is SendOutcome.Failed)
        assertTrue(postedTxs.isEmpty())
        assertTrue(db.getPayments(100).isEmpty())
        assertTrue(db.getCachedUtxos(wallet.address).isEmpty())
        assertTrue(db.getPendingChange(wallet.address).isEmpty())
        assertTrue(db.getActiveHeldKeys(0L).isEmpty())
        assertNull(db.getWalletState(wallet.address))
        assertEquals(WalletUiSnapshot(), engine.state.value)
    }

    @Test
    fun `wipe cancels running runtime refresh job promptly without waiting full lock timeout`() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        val walletAddr = FeedAccount.walletAddress(context)!!
        val db = KaspaDatabase.getInstance(context)
        seedWalletData(db, walletAddr, 3_000_000L)

        val utxosEntered = CompletableDeferred<Unit>()
        KaspaWalletRuntime.apiForTests = object : KaspaApi {
            override suspend fun getBalance(address: String) = BalanceResponse(address, 0L)
            override suspend fun getUtxos(address: String): List<UtxoEntry> {
                utxosEntered.complete(Unit)
                delay(30_000L)
                return emptyList()
            }
            override suspend fun getFeeEstimate() =
                FeeEstimateResponse(FeeBucket(100.0, 1.0), listOf(FeeBucket(100.0, 2.0)), listOf(FeeBucket(100.0, 5.0)))
            override suspend fun getVirtualDaaScore(): Long = 10_000L
            override suspend fun getTransaction(txId: String): TransactionResponse? = null
            override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
            override suspend fun getTransactions(address: String, limit: Int): List<TransactionResponse> = emptyList()
            override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(0)
            override suspend fun postTransaction(transaction: RawTransaction) =
                PostTransactionResponse(KaspaTransactionId.compute(transaction).lowercase())
        }

        KaspaWalletRuntime.triggerBackgroundRefresh(context)
        utxosEntered.await()

        val startNs = System.nanoTime()
        assertTrue(FeedAccount.wipe(context))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

        assertTrue("Expected cancelled runtime refresh to unblock wipe quickly, took ${elapsedMs}ms", elapsedMs < 2_000L)
        assertTrue(db.getPayments(100).isEmpty())
        assertTrue(db.getCachedUtxos(walletAddr).isEmpty())
        assertTrue(db.getPendingChange(walletAddr).isEmpty())
        assertTrue(db.getActiveHeldKeys(0L).isEmpty())
        assertNull(db.getWalletState(walletAddr))
    }

    private fun seedPurgeFixture(): Pair<KaspaDatabase, KaspaApi> {
        val db = KaspaDatabase.createInMemoryForTests(context)
        val wallet = purgeWallet
        seedWalletData(db, wallet.address, 4_000_000L)
        db.putVerifiedReceipt(
            VerifiedTipReceiptCache(
                eventId = "e2".repeat(32),
                txId = "f2".repeat(32),
                postId = "d2".repeat(32),
                recipientPubkey = "aa".repeat(32),
                recipientAddress = wallet.address,
                amountSompi = 50_000_000L,
                verified = true,
                checkedAtMs = 4_000_000L
            )
        )
        val fakeApi = object : KaspaApi {
            override suspend fun getBalance(address: String) = BalanceResponse(address, 0L)
            override suspend fun getUtxos(address: String): List<UtxoEntry> = emptyList()
            override suspend fun getFeeEstimate() =
                FeeEstimateResponse(FeeBucket(100.0, 1.0), emptyList(), emptyList())
            override suspend fun getVirtualDaaScore(): Long? = null
            override suspend fun getTransaction(txId: String): TransactionResponse? = null
            override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
            override suspend fun getTransactions(address: String, limit: Int): List<TransactionResponse> = emptyList()
            override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(0)
            override suspend fun postTransaction(transaction: RawTransaction) = PostTransactionResponse("")
        }
        return db to fakeApi
    }

    private val purgeWallet = KaspaWalletKey.fromWalletSeedHex("44".repeat(32))!!

    @Test
    fun `reloadFromDisk with purgeOtherAddresses keeps the ledger when the wallet key is only temporarily unavailable`() = runBlocking {
        val (db, fakeApi) = seedPurgeFixture()
        val wallet = purgeWallet
        val paymentsBefore = db.getPayments(100).size
        // A null wallet key alone (Keystore glitch, wordlist failure) must not wipe the ledger.
        val engine = KaspaWalletEngine(db, fakeApi, { null }, lookupCheckDelayMs = 0L)
        engine.reloadFromDisk(purgeOtherAddresses = true)

        assertTrue(paymentsBefore > 0)
        assertEquals(paymentsBefore, db.getPayments(100).size)
        assertTrue(db.getCachedUtxos(wallet.address).isNotEmpty())
        assertTrue(db.getVerifiedReceipt("e2".repeat(32)) != null)
        assertTrue(KaspaWalletRuntime.wipe(context))
    }

    @Test
    fun `reloadFromDisk with purgeOtherAddresses and confirmed absent wallet wipes wallet private tables while preserving verified tips`() = runBlocking {
        val (db, fakeApi) = seedPurgeFixture()
        val wallet = purgeWallet
        val engine = KaspaWalletEngine(
            db,
            fakeApi,
            { null },
            lookupCheckDelayMs = 0L,
            walletConfirmedAbsent = { true }
        )
        engine.reloadFromDisk(purgeOtherAddresses = true)

        assertTrue(db.getCachedUtxos(wallet.address).isEmpty())
        assertTrue(db.getPayments(100).isEmpty())
        assertNull(db.getWalletState(wallet.address))
        assertTrue(db.getReceivedPaymentsForAddress(wallet.address).isEmpty())
        assertTrue(db.getVerifiedReceipt("e2".repeat(32)) != null)
        assertTrue(KaspaWalletRuntime.wipe(context))
    }
}
