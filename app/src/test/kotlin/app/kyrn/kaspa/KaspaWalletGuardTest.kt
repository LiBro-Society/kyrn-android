package app.kyrn.kaspa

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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class KaspaWalletGuardTest {
    @Test
    fun balanceWarningAppearsWhenFundedOrPendingAndNotWhenEmpty() {
        val empty = WalletUiSnapshot(balanceSompi = 0L, payments = emptyList())
        assertNull(KaspaWalletGuard.warningMessageOrNull(empty))

        val funded = WalletUiSnapshot(balanceSompi = 250_000_000L)
        val msg = KaspaWalletGuard.warningMessageOrNull(funded)
        assertNotNull(msg)
        assertTrue(msg!!.contains("2.5 KAS"))

        val offlineQueued = WalletUiSnapshot(
            balanceSompi = 0L,
            payments = listOf(
                PaymentRecord(
                    id = "1",
                    txId = "a".repeat(64),
                    fromAddress = "kaspa:a",
                    toAddress = "kaspa:b",
                    amountSompi = 100_000_000L,
                    feeSompi = 203_600L,
                    status = PaymentStatus.SIGNED_OFFLINE
                )
            )
        )
        val queuedMsg = KaspaWalletGuard.warningMessageOrNull(offlineQueued)
        assertNotNull(queuedMsg)
        assertTrue(queuedMsg!!.contains("1 KAS"))

        val confirmedOnly = offlineQueued.copy(
            payments = listOf(offlineQueued.payments.first().copy(status = PaymentStatus.CONFIRMED))
        )
        assertNull(KaspaWalletGuard.warningMessageOrNull(confirmedOnly))

        val notConfirmed = offlineQueued.copy(
            payments = listOf(offlineQueued.payments.first().copy(status = PaymentStatus.NOT_CONFIRMED))
        )
        assertNotNull(KaspaWalletGuard.warningMessageOrNull(notConfirmed))
    }

    @Test
    fun simultaneousBurstSendsNeverDoubleSpendSameInputOutpoint() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!
        val dest = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val utxos = listOf(
            UtxoEntry(wallet.address, Outpoint("11".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false)),
            UtxoEntry(wallet.address, Outpoint("22".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        )
        val seenInputs = mutableSetOf<String>()
        var duplicateDetected = false
        val api = object : KaspaApi {
            override suspend fun getBalance(address: String) = BalanceResponse(address, utxos.sumOf { it.utxoEntry.amount })
            override suspend fun getUtxos(address: String): List<UtxoEntry> {
                delay(15)
                return utxos
            }
            override suspend fun getFeeEstimate() = FeeEstimateResponse(FeeBucket(100.0, 1.0), listOf(FeeBucket(100.0, 2.0)), emptyList())
            override suspend fun getVirtualDaaScore(): Long? = 10_000L
            override suspend fun getTransaction(txId: String): TransactionResponse? {
                val matching = utxos.filter { it.outpoint.transactionId.equals(txId, ignoreCase = true) }
                if (matching.isEmpty()) return null
                return TransactionResponse(
                    transactionId = txId.lowercase(),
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
            override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
            override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
            override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(1)
            override suspend fun postTransaction(transaction: RawTransaction): PostTransactionResponse {
                for (inp in transaction.inputs) {
                    val k = "${inp.previousOutpoint.transactionId}:${inp.previousOutpoint.index}"
                    if (!seenInputs.add(k)) duplicateDetected = true
                }
                return PostTransactionResponse(KaspaTransactionId.compute(transaction))
            }
        }

        val engine = KaspaWalletEngine(db, api, { wallet }, lookupCheckDelayMs = 0L)
        val outcomes = (1..5).map {
            async { engine.sendPayment(dest, 100_000_000L) }
        }.awaitAll()

        assertTrue(outcomes.all { it is SendOutcome.Sent })
        assertEquals(5, seenInputs.size)
        assertEquals(false, duplicateDetected)
    }

    @Test
    fun emptyCacheRefreshesLiveBalanceAndShowsWarningWhenFunded() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val liveUtxo = UtxoEntry(wallet.address, Outpoint("ab".repeat(32), 0), UtxoData(150_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = object : KaspaApi {
            override suspend fun getBalance(address: String) = BalanceResponse(address, 150_000_000L)
            override suspend fun getUtxos(address: String) = listOf(liveUtxo)
            override suspend fun getFeeEstimate() = FeeEstimateResponse(FeeBucket(100.0, 1.0), emptyList(), emptyList())
            override suspend fun getVirtualDaaScore(): Long? = 10_000L
            override suspend fun getTransaction(txId: String): TransactionResponse? {
                if (!liveUtxo.outpoint.transactionId.equals(txId, ignoreCase = true)) return null
                return TransactionResponse(
                    transactionId = txId.lowercase(),
                    inputsOrNull = emptyList(),
                    outputs = listOf(
                        TransactionOutput(
                            amount = liveUtxo.utxoEntry.amount,
                            scriptPublicKey = liveUtxo.utxoEntry.scriptPublicKey.scriptPublicKey,
                            scriptPublicKeyAddress = liveUtxo.address,
                            index = liveUtxo.outpoint.index,
                            scriptPublicKeyType = "pubkey"
                        )
                    ),
                    blockTime = 1_000L,
                    payload = null,
                    isAccepted = true
                )
            }
            override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
            override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
            override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(1)
            override suspend fun postTransaction(transaction: RawTransaction) = PostTransactionResponse("")
        }
        val engine = KaspaWalletEngine(db, api, { wallet }, lookupCheckDelayMs = 0L)
        assertNull(KaspaWalletGuard.warningMessageOrNull(engine.state.value, walletBackedUp = true))

        val warning = KaspaWalletGuard.checkWarningBeforeOverwrite(
            engine = engine,
            walletBackedUp = true,
            allowRefresh = true,
            timeoutMs = 5_000L
        )
        assertNotNull(warning)
        assertTrue(warning!!.contains("1.5 KAS"))
    }

    @Test
    fun unbackedUpWalletWithReceivedHistoryWarnsEvenAtZeroCurrentBalance() {
        val zeroWithHistory = WalletUiSnapshot(balanceSompi = 0L, hasReceivedFunds = true)
        val msg = KaspaWalletGuard.warningMessageOrNull(zeroWithHistory, walletBackedUp = false)
        assertEquals(
            "This phone's wallet has received KAS and has no backup. Save its backup first, or any money in it is lost.",
            msg
        )
        assertNull(KaspaWalletGuard.warningMessageOrNull(zeroWithHistory, walletBackedUp = true))
    }

    @Test
    fun refreshFailureOrTimeoutWarnsWhenWalletNotBackedUp() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex("33".repeat(32))!!

        val failingApi = object : KaspaApi {
            override suspend fun getBalance(address: String) = throw java.io.IOException("offline")
            override suspend fun getUtxos(address: String): List<UtxoEntry> = throw java.io.IOException("offline")
            override suspend fun getFeeEstimate() = throw java.io.IOException("offline")
            override suspend fun getVirtualDaaScore(): Long? = null
            override suspend fun getTransaction(txId: String): TransactionResponse? = null
            override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
            override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
            override suspend fun getTransactionsCount(address: String) = throw java.io.IOException("offline")
            override suspend fun postTransaction(transaction: RawTransaction) = PostTransactionResponse("")
        }
        val failingEngine = KaspaWalletEngine(db, failingApi, { wallet }, lookupCheckDelayMs = 0L)

        assertEquals(
            "Couldn't check this wallet's balance. Save its backup first.",
            KaspaWalletGuard.checkWarningBeforeOverwrite(failingEngine, walletBackedUp = false, timeoutMs = 1_000L)
        )
        assertNull(
            KaspaWalletGuard.checkWarningBeforeOverwrite(failingEngine, walletBackedUp = true, timeoutMs = 1_000L)
        )

        val slowApi = object : KaspaApi by failingApi {
            override suspend fun getUtxos(address: String): List<UtxoEntry> {
                delay(2_000L)
                return emptyList()
            }
        }
        val slowEngine = KaspaWalletEngine(db, slowApi, { wallet }, lookupCheckDelayMs = 0L)
        assertEquals(
            "Couldn't check this wallet's balance. Save its backup first.",
            KaspaWalletGuard.checkWarningBeforeOverwrite(slowEngine, walletBackedUp = false, timeoutMs = 50L)
        )
    }

    @Test
    fun warningIncludesBaseUsdcAndEthBalances() {
        val zeroKas = WalletUiSnapshot(balanceSompi = 0L)
        val usdcOnly = app.kyrn.base.BaseWalletSnapshot(
            confirmedUsdcUnits = java.math.BigInteger.valueOf(12_500_000L)
        )
        val msgUsdc = KaspaWalletGuard.warningMessageOrNull(zeroKas, baseWallet = usdcOnly)
        assertNotNull(msgUsdc)
        assertTrue(msgUsdc!!.contains("12.50 USDC"))

        val fundedKas = WalletUiSnapshot(balanceSompi = 350_000_000L)
        val usdcAndEth = app.kyrn.base.BaseWalletSnapshot(
            confirmedUsdcUnits = java.math.BigInteger.valueOf(5_000_000L),
            confirmedEthWei = java.math.BigInteger("10000000000000000")
        )
        val msgAll = KaspaWalletGuard.warningMessageOrNull(fundedKas, baseWallet = usdcAndEth)
        assertNotNull(msgAll)
        assertTrue(msgAll!!.contains("3.5 KAS"))
        assertTrue(msgAll.contains("5.00 USDC"))
        assertTrue(msgAll.contains("0.01 ETH"))
    }

    @Test
    fun baseRefreshFailureAndOfflineDeviceWarnWhenUnbackedUp() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val kasDb = KaspaDatabase.createInMemoryForTests(ctx)
        val baseDb = app.kyrn.base.BaseDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex("44".repeat(32))!!

        val zeroKasApi = object : KaspaApi {
            override suspend fun getBalance(address: String) = BalanceResponse(address, 0L)
            override suspend fun getUtxos(address: String): List<UtxoEntry> = emptyList()
            override suspend fun getFeeEstimate() = FeeEstimateResponse(FeeBucket(100.0, 1.0), emptyList(), emptyList())
            override suspend fun getVirtualDaaScore(): Long? = null
            override suspend fun getTransaction(txId: String): TransactionResponse? = null
            override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
            override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
            override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(0)
            override suspend fun postTransaction(transaction: RawTransaction) = PostTransactionResponse("")
        }
        val kasEngine = KaspaWalletEngine(kasDb, zeroKasApi, { wallet }, lookupCheckDelayMs = 0L)

        val failingBaseRpc = object : app.kyrn.base.BaseRpc {
            override suspend fun chainId(): java.math.BigInteger = throw java.io.IOException("base offline")
            override suspend fun ethBalance(address: String): java.math.BigInteger = throw java.io.IOException("base offline")
            override suspend fun usdcBalance(address: String): java.math.BigInteger = throw java.io.IOException("base offline")
            override suspend fun nonce(address: String, blockTag: app.kyrn.base.BaseBlockTag): java.math.BigInteger = throw java.io.IOException("base offline")
            override suspend fun estimateGas(from: String, to: String, value: java.math.BigInteger, data: ByteArray): java.math.BigInteger = throw java.io.IOException("base offline")
            override suspend fun baseFeePerGas(): java.math.BigInteger = throw java.io.IOException("base offline")
            override suspend fun maxPriorityFeePerGas(): java.math.BigInteger = throw java.io.IOException("base offline")
            override suspend fun l1FeeUpperBound(unsignedTxSizeBytes: Int): java.math.BigInteger = throw java.io.IOException("base offline")
            override suspend fun l1Fee(unsignedTxBytes: ByteArray): java.math.BigInteger = throw java.io.IOException("base offline")
            override suspend fun sendRawTransaction(rawTx: ByteArray): app.kyrn.base.BaseSendRawTxResult = throw java.io.IOException("base offline")
            override suspend fun transactionReceipt(txHash: String): app.kyrn.base.BaseTransactionReceipt? = throw java.io.IOException("base offline")
            override suspend fun transactionByHash(txHash: String): app.kyrn.base.BaseTransaction? = throw java.io.IOException("base offline")
            override suspend fun blockNumber(): java.math.BigInteger = throw java.io.IOException("base offline")
        }
        val failingBaseEngine = app.kyrn.base.BaseWalletEngine(
            ledger = app.kyrn.base.BasePaymentLedger(baseDb),
            rpc = failingBaseRpc,
            seedProvider = object : app.kyrn.base.BaseSeedProvider {
                override fun <T> useSeedBytes(block: (ByteArray) -> T): T? = null
            },
            addressProvider = { "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90" }
        )

        try {
            assertEquals(
                KaspaWalletGuard.UNVERIFIED_BALANCE_WARNING,
                KaspaWalletGuard.checkWarningBeforeOverwrite(
                    engine = kasEngine,
                    walletBackedUp = false,
                    allowRefresh = true,
                    timeoutMs = 1_000L,
                    baseEngine = failingBaseEngine
                )
            )
            assertEquals(
                KaspaWalletGuard.UNVERIFIED_BALANCE_WARNING,
                KaspaWalletGuard.checkWarningBeforeOverwrite(
                    engine = kasEngine,
                    walletBackedUp = false,
                    allowRefresh = false,
                    baseEngine = failingBaseEngine,
                    deviceOffline = true
                )
            )
            assertNull(
                KaspaWalletGuard.checkWarningBeforeOverwrite(
                    engine = kasEngine,
                    walletBackedUp = true,
                    allowRefresh = false,
                    baseEngine = failingBaseEngine,
                    deviceOffline = true
                )
            )
        } finally {
            runCatching { baseDb.close() }
        }
    }
}
