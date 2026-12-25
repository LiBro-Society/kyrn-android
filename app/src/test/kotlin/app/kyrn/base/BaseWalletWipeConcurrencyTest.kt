package app.kyrn.base

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.board.BoardService
import app.kyrn.circles.CircleDatabase
import app.kyrn.circles.CircleService
import app.kyrn.feed.ConnectionAdvisor
import app.kyrn.feed.CrashReporter
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedDatabase
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.NearbyFeedService
import app.kyrn.feed.PortableBackup
import app.kyrn.gateway.GatewayDatabase
import app.kyrn.gateway.GatewayPreferences
import app.kyrn.kaspa.KaspaDatabase
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.net.HttpClientProvider
import app.kyrn.nostr.AccountAliasRegistry
import app.kyrn.nostr.OnlineDmService
import app.kyrn.nostr.RelayPool
import app.kyrn.services.ChatStateHub
import app.kyrn.services.ChatStore
import app.kyrn.services.ChatListPreferences
import app.kyrn.services.MessageOutboxDatabase
import app.kyrn.services.SeenMessageLedger
import app.kyrn.services.VerifiedAccountBindings
import app.kyrn.shell.AlertsSeen
import app.kyrn.services.SimpleSpamGuard
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BaseWalletWipeConcurrencyTest {
    private companion object {
        const val ENTROPY_B_HEX = "68a79eaca2324873eacc50cb9c6eca8cc68ea5d936f98787c60c7ebc74e6ce7c"
        const val ADDR_B = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val RECIPIENT_V = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        val ONE_ETH = BigInteger("1000000000000000000")
        val ONE_USDC = BigInteger.valueOf(1_000_000L)
        val HUNDRED_USDC = BigInteger.valueOf(100_000_000L)
    }

    private lateinit var context: Context
    private lateinit var securePrefsName: String

    private fun txHashOf(rawTx: ByteArray): String =
        "0x" + Keccak.keccak256(rawTx).joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.removePrefix("0x")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private open class StubBaseRpc : BaseRpc {
        override suspend fun chainId(): BigInteger = BaseConstants.CHAIN_ID_BIG
        override suspend fun ethBalance(address: String): BigInteger = ONE_ETH
        override suspend fun usdcBalance(address: String): BigInteger = HUNDRED_USDC
        override suspend fun nonce(address: String, blockTag: BaseBlockTag): BigInteger = BigInteger.ZERO
        override suspend fun estimateGas(
            from: String,
            to: String,
            value: BigInteger,
            data: ByteArray
        ): BigInteger = if (to.equals(BaseConstants.USDC_CONTRACT, ignoreCase = true)) {
            BigInteger.valueOf(60_000L)
        } else {
            BigInteger.valueOf(21_000L)
        }
        override suspend fun baseFeePerGas(): BigInteger = BigInteger.valueOf(5_000_000L)
        override suspend fun maxPriorityFeePerGas(): BigInteger = BigInteger.valueOf(1_000_000L)
        override suspend fun l1FeeUpperBound(unsignedTxSizeBytes: Int): BigInteger = BigInteger.valueOf(1_000_000_000_000L)
        override suspend fun l1Fee(unsignedTxBytes: ByteArray): BigInteger = BigInteger.valueOf(800_000_000_000L)
        override suspend fun sendRawTransaction(rawTx: ByteArray): BaseSendRawTxResult =
            BaseSendRawTxResult.Accepted(
                "0x" + Keccak.keccak256(rawTx).joinToString("") { "%02x".format(Locale.ROOT, it) }
            )
        override suspend fun transactionReceipt(txHash: String): BaseTransactionReceipt? = null
        override suspend fun transactionByHash(txHash: String): BaseTransaction? = null
        override suspend fun blockNumber(): BigInteger = BigInteger.valueOf(25_000_000L)
    }

    private fun clearSharedPrefs(name: String) {
        runCatching {
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    private fun clearPriceCachePrefs() {
        runCatching {
            context.getSharedPreferences(PriceClient.PREFS_NAME, Context.MODE_PRIVATE)
                .takeIf { it.all.isNotEmpty() }
                ?.edit()?.clear()?.commit()
        }
        runCatching {
            context.deleteSharedPreferences(PriceClient.PREFS_NAME)
        }
    }

    @Before
    fun setUp() {
        runBlocking {
            context = ApplicationProvider.getApplicationContext()
            securePrefsName = "test-secure-prefs-base-wipe-${UUID.randomUUID()}"
            BaseWalletRuntime.resetAndJoinForTests()
            BaseDatabase.closeAndDeleteDatabase(context)
            clearPriceCachePrefs()
            KaspaWalletRuntime.resetForTests()
            KaspaDatabase.getInstance(context).wipeAll()
            FeedNetwork.offlineForTests = true
            FeedAccount.useInMemoryVaultsForTests(context, namespace = securePrefsName)
            FeedAccount.beforeWalletSeedWriteHookForTests = null
            FeedAccount.monotonicClockForTests = null
            CircleService.resetForTests()
            CircleDatabase.resetInstanceForTests()
            ChatStateHub.setChatStoreForTest(null)
            ChatStateHub.clear()
            ChatStateHub.resumePrivateConversationsAfterPanic()
            SimpleSpamGuard.shared.reset()
            NearbyFeedService.setShared(null)
            HttpClientProvider.reset()
            ConnectionAdvisor.reset()
            clearSharedPrefs(securePrefsName)
            FeedAccount.resetForTests()
            FeedDatabase.getInstance(context).wipeAll()
            FeedNetwork.wipe(context)
            GatewayDatabase.getInstance(context).clearAll()
            GatewayDatabase.getInstance(context).clearKaspaHandoffGateways()
            context.deleteDatabase(CircleDatabase.DATABASE_NAME)
            BoardService.wipeForPanic(context)
            VerifiedAccountBindings.wipe(context)
            AlertsSeen.clear(context)
            CrashReporter.dismiss(context)
            AccountAliasRegistry.initialize(context)
            AccountAliasRegistry.clear()
            GatewayPreferences.resetForPanic(context)
            context.deleteDatabase(MessageOutboxDatabase.DEFAULT_DATABASE_NAME)
            context.deleteDatabase(ChatStore.DB_NAME)
            context.deleteDatabase("board.db")
            clearSharedPrefs("kyrn_chat_prefs")
            clearSharedPrefs("kyrn_shell")
            clearSharedPrefs("kyrn_chat_payments")
            clearSharedPrefs("peer_availability_notifications")
        }
    }

    @After
    fun tearDown() {
        runBlocking {
            try {
                BaseWalletRuntime.resetAndJoinForTests()
                runCatching { BaseDatabase.closeAndDeleteDatabase(context) }
                clearPriceCachePrefs()
                runCatching { KaspaWalletRuntime.resetForTests() }
                runCatching { KaspaDatabase.getInstance(context).wipeAll() }
                runCatching { FeedAccount.wipe(context) }
            } finally {
                runCatching { BaseWalletRuntime.resetAndJoinForTests() }
                runCatching { BaseDatabase.closeAndDeleteDatabase(context) }
                clearPriceCachePrefs()
                runCatching { FeedNetwork.wipe(context) }
                runCatching { NearbyFeedService.setShared(null) }
                runCatching { FeedAccount.resetForTests() }
                FeedAccount.accountVaultProvider = null
                FeedAccount.walletVaultProvider = null
                FeedAccount.beforeWalletSeedWriteHookForTests = null
                FeedAccount.monotonicClockForTests = null
                FeedNetwork.offlineForTests = false
                runCatching { KaspaWalletRuntime.resetForTests() }
                runCatching { KaspaDatabase.closeAndDeleteDatabase(context) }
                runCatching { CircleService.resetForTests() }
                runCatching { CircleDatabase.resetInstanceForTests() }
                runCatching { context.deleteDatabase(CircleDatabase.DATABASE_NAME) }
                runCatching { GatewayDatabase.getInstance(context).clearAll() }
                runCatching { GatewayDatabase.getInstance(context).clearKaspaHandoffGateways() }
                runCatching { BoardService.wipeForPanic(context) }
                runCatching { VerifiedAccountBindings.wipe(context) }
                runCatching { AlertsSeen.clear(context) }
                runCatching { CrashReporter.dismiss(context) }
                runCatching { AccountAliasRegistry.clear() }
                runCatching { GatewayPreferences.resetForPanic(context) }
                runCatching { OnlineDmService.clearState() }
                runCatching { RelayPool.getInstance(context).clearAllOnPanic() }
                runCatching { ChatStateHub.setChatStoreForTest(null) }
                runCatching { ChatStateHub.clear() }
                runCatching { ChatStateHub.resumePrivateConversationsAfterPanic() }
                runCatching {
                    SimpleSpamGuard.shared.reset()
                }
                runCatching { HttpClientProvider.reset() }
                runCatching { ConnectionAdvisor.reset() }
                runCatching { FeedDatabase.getInstance(context).wipeAll() }
                runCatching { context.deleteDatabase(MessageOutboxDatabase.DEFAULT_DATABASE_NAME) }
                runCatching { context.deleteDatabase(ChatStore.DB_NAME) }
                runCatching { context.deleteDatabase("board.db") }
                clearSharedPrefs(securePrefsName)
                runCatching { context.deleteSharedPreferences(securePrefsName) }
                clearSharedPrefs("kyrn_chat_prefs")
                clearSharedPrefs("kyrn_shell")
                clearSharedPrefs("kyrn_chat_payments")
                clearSharedPrefs("peer_availability_notifications")
            }
        }
    }

    @Test
    fun wipeAndAccountRemoveSucceedWhenBaseWasNeverUsedAndOnRepeatedWipes() = runBlocking {
        val dbFile = context.getDatabasePath(BaseDatabase.DB_NAME)
        assertFalse(dbFile.exists())
        val prefsFile = context.applicationInfo?.dataDir?.let {
            java.io.File(it, "shared_prefs/${PriceClient.PREFS_NAME}.xml")
        }
        assertFalse(prefsFile?.exists() == true)

        assertTrue(BaseWalletRuntime.wipe(context))
        assertFalse(dbFile.exists())
        assertFalse(prefsFile?.exists() == true)

        assertTrue(BaseWalletRuntime.wipe(context))
        assertFalse(dbFile.exists())
        assertFalse(prefsFile?.exists() == true)

        assertTrue(FeedAccount.createNew(context))
        assertTrue(FeedAccount.remove(context))
        assertFalse(dbFile.exists())
        assertFalse(prefsFile?.exists() == true)
    }

    @Test
    fun feedAccountWipeDeletesBaseDatabasePricePrefsAndCancelsRefreshJobs() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        val baseAddr = BaseWalletRuntime.baseAddress(context)
        assertNotNull(baseAddr)

        val recentPriceTimestampMs = System.currentTimeMillis() - 1_000L
        SharedPreferencesPriceCacheStore(context).save(
            PriceSnapshot(
                kasUsd = BigDecimal("0.05"),
                ethUsd = BigDecimal("2500"),
                updatedAtMs = recentPriceTimestampMs
            )
        )
        val priceClient = BaseWalletRuntime.priceClient(context)
        assertEquals(BigDecimal("2500"), priceClient.loadCached().ethUsd)

        val refreshEntered = CompletableDeferred<Unit>()
        var hangOnEthBalance = false
        BaseWalletRuntime.rpcForTests = object : StubBaseRpc() {
            override suspend fun ethBalance(address: String): BigInteger {
                if (hangOnEthBalance) {
                    refreshEntered.complete(Unit)
                    delay(30_000L)
                }
                return ONE_ETH
            }
        }
        val engine = BaseWalletRuntime.engine(context)!!
        val sendOutcome = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(sendOutcome is BaseSendOutcome.Pending)
        assertTrue(context.getDatabasePath(BaseDatabase.DB_NAME).exists())

        hangOnEthBalance = true
        BaseWalletRuntime.triggerBackgroundRefresh(context, force = true)
        refreshEntered.await()

        val startNs = System.nanoTime()
        val wiped = FeedAccount.wipe(context)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

        assertTrue(wiped)
        assertTrue("Expected cancelled Base refresh to unblock wipe quickly, took ${elapsedMs}ms", elapsedMs < 2_500L)
        assertFalse(context.getDatabasePath(BaseDatabase.DB_NAME).exists())
        assertTrue(context.getSharedPreferences(PriceClient.PREFS_NAME, Context.MODE_PRIVATE).all.isEmpty())
        assertEquals(PriceSnapshot(), priceClient.prices.value)
        assertNull(BaseWalletRuntime.baseAddress(context))
        assertEquals(BaseWalletSnapshot(), engine.state.value)
    }

    @Test
    fun wipeDuringPreBroadcastSendBlocksSigningBroadcastAndWritesNothing() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        val nonceEntered = CompletableDeferred<Unit>()
        val releaseNonce = CountDownLatch(1)
        val broadcastCount = AtomicInteger(0)

        BaseWalletRuntime.rpcForTests = object : StubBaseRpc() {
            override suspend fun nonce(address: String, blockTag: BaseBlockTag): BigInteger {
                nonceEntered.complete(Unit)
                releaseNonce.await(15, TimeUnit.SECONDS)
                return BigInteger.ZERO
            }

            override suspend fun sendRawTransaction(rawTx: ByteArray): BaseSendRawTxResult {
                broadcastCount.incrementAndGet()
                return super.sendRawTransaction(rawTx)
            }
        }

        val engine = BaseWalletRuntime.engine(context)!!
        val inFlightSend = async(Dispatchers.IO) {
            engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        }
        nonceEntered.await()

        val wiped = try {
            FeedAccount.wipe(context)
        } finally {
            releaseNonce.countDown()
        }
        val outcome = inFlightSend.await()

        assertTrue(wiped)
        assertTrue(outcome is BaseSendOutcome.Failed)
        assertEquals(BaseSendFailureReason.WIPED, (outcome as BaseSendOutcome.Failed).reason)
        assertEquals(0, broadcastCount.get())
        assertFalse(context.getDatabasePath(BaseDatabase.DB_NAME).exists())
        assertEquals(BaseWalletSnapshot(), engine.state.value)
    }

    @Test
    fun wipeDuringInFlightBroadcastLeavesNoRowAndNoWriteAfterWipe() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        val sendEntered = CompletableDeferred<Unit>()
        val releaseSend = CountDownLatch(1)

        BaseWalletRuntime.rpcForTests = object : StubBaseRpc() {
            override suspend fun sendRawTransaction(rawTx: ByteArray): BaseSendRawTxResult {
                sendEntered.complete(Unit)
                releaseSend.await(15, TimeUnit.SECONDS)
                return BaseSendRawTxResult.Accepted(txHashOf(rawTx))
            }
        }

        val engine = BaseWalletRuntime.engine(context)!!
        val inFlightSend = async(Dispatchers.IO) {
            engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        }
        sendEntered.await()

        assertTrue(context.getDatabasePath(BaseDatabase.DB_NAME).exists())

        val wiped = try {
            FeedAccount.wipe(context).also {
                assertTrue(it)
                assertFalse(context.getDatabasePath(BaseDatabase.DB_NAME).exists())
                assertEquals(BaseWalletSnapshot(), engine.state.value)
            }
        } finally {
            releaseSend.countDown()
        }
        val outcome = inFlightSend.await()

        assertTrue(wiped)
        assertTrue(outcome is BaseSendOutcome.Checking)
        assertFalse(context.getDatabasePath(BaseDatabase.DB_NAME).exists())
        assertEquals(BaseWalletSnapshot(), engine.state.value)
    }

    @Test
    fun restoreBackupToDifferentSeedPurgesPreviousAccountBaseRowsAndPriceCache() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        val addrA = BaseWalletRuntime.baseAddress(context)!!
        assertNotEquals(ADDR_B, addrA)

        BaseWalletRuntime.rpcForTests = StubBaseRpc()
        val engine = BaseWalletRuntime.engine(context)!!
        val sentA = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(sentA is BaseSendOutcome.Pending)
        val txHashA = (sentA as BaseSendOutcome.Pending).record.txHash
        assertNotNull(BaseDatabase.getInstance(context).getPaymentByTxHash(txHashA))

        SharedPreferencesPriceCacheStore(context).save(
            PriceSnapshot(
                kasUsd = BigDecimal("0.04"),
                ethUsd = BigDecimal("3000"),
                updatedAtMs = System.currentTimeMillis() - 1_000L
            )
        )
        val priceClient = BaseWalletRuntime.priceClient(context)
        assertEquals(BigDecimal("3000"), priceClient.loadCached().ethUsd)

        val restored = FeedAccount.restoreBackup(
            context = context,
            restored = PortableBackup.RestoreResult.Ok(
                accountPrivateKeyHex = "11".repeat(32),
                walletSeedHex = ENTROPY_B_HEX,
                createdAt = 1_700_000_000L
            )
        )
        assertTrue(restored)

        assertEquals(ADDR_B, BaseWalletRuntime.baseAddress(context))
        assertNull(BaseDatabase.getInstance(context).getPaymentByTxHash(txHashA))
        assertTrue(BaseDatabase.getInstance(context).getAllPayments().isEmpty())
        assertEquals(ADDR_B, BaseWalletRuntime.engine(context)!!.state.value.address)
        assertEquals(PriceSnapshot(), priceClient.prices.value)
        assertTrue(context.getSharedPreferences(PriceClient.PREFS_NAME, Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test
    fun reloadFromDiskKeepsLedgerWhenKeyTemporarilyUnavailableAndWipesWhenConfirmedAbsent() = runBlocking {
        val inMemoryDb = BaseDatabase.createInMemoryForTests(context)
        try {
            val ledger = BasePaymentLedger(inMemoryDb, nowMs = { 10_000L })
            val entropyB = hexToBytes(ENTROPY_B_HEX)
            val signed = try {
                BaseKeyDerivation.useBaseSigningKey(entropyB) { priv, addr ->
                    BaseSigner.sign(
                        BaseSignRequest.UsdcTransfer(
                            recipient = RECIPIENT_V,
                            amountUnits = ONE_USDC,
                            expectedFrom = addr,
                            nonce = BigInteger.ZERO,
                            maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                            maxFeePerGas = BigInteger.valueOf(11_000_000L),
                            gasLimit = BigInteger.valueOf(65_000L),
                            l1FeeCeilingWei = BigInteger.valueOf(1_000_000_000_000L)
                        ),
                        priv
                    ) as BaseSignResult.Signed
                }!!
            } finally {
                entropyB.fill(0)
            }
            ledger.createSubmitting(
                BasePaymentRecord(
                    txHash = signed.txHash,
                    asset = AssetId.USDC_BASE,
                    kind = BaseSendKind.SEND,
                    nonce = signed.nonce,
                    rawTxHex = BaseRpcClient.encodeHexData(signed.rawTx),
                    fromAddr = signed.from,
                    toAddr = RECIPIENT_V,
                    amountUnits = ONE_USDC,
                    gasLimit = BigInteger.valueOf(65_000L),
                    maxFeePerGas = BigInteger.valueOf(11_000_000L),
                    maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                    l1FeeCeilingWei = BigInteger.valueOf(1_000_000_000_000L),
                    maxFeeWei = signed.totalFeeCeilingWei,
                    status = BasePaymentStatus.SUBMITTING,
                    createdAtMs = 10_000L
                )
            )

            val emptySeedProvider = object : BaseSeedProvider {
                override fun <T> useSeedBytes(block: (ByteArray) -> T): T? = null
            }

            val engineUnavailable = BaseWalletEngine(
                ledger = ledger,
                rpc = StubBaseRpc(),
                seedProvider = emptySeedProvider,
                addressProvider = { null },
                walletConfirmedAbsent = { false }
            )
            engineUnavailable.reloadFromDisk(purgeOtherAddresses = true)
            assertEquals(1, ledger.getAllPayments().size)

            val engineAbsent = BaseWalletEngine(
                ledger = ledger,
                rpc = StubBaseRpc(),
                seedProvider = emptySeedProvider,
                addressProvider = { null },
                walletConfirmedAbsent = { true }
            )
            engineAbsent.reloadFromDisk(purgeOtherAddresses = true)
            assertTrue(ledger.getAllPayments().isEmpty())
        } finally {
            inMemoryDb.close()
        }
    }

    @Test
    fun closedBaseDatabaseRefusesReopenAndTracksProcessWideWipeGeneration() {
        val dbFile = context.getDatabasePath(BaseDatabase.DB_NAME)
        assertFalse(dbFile.exists())

        val db = BaseDatabase.getInstance(context)
        val ledger = BasePaymentLedger(db, nowMs = { 10_000L })
        val entropyB = hexToBytes(ENTROPY_B_HEX)
        val signed = try {
            BaseKeyDerivation.useBaseSigningKey(entropyB) { priv, addr ->
                BaseSigner.sign(
                    BaseSignRequest.UsdcTransfer(
                        recipient = RECIPIENT_V,
                        amountUnits = ONE_USDC,
                        expectedFrom = addr,
                        nonce = BigInteger.ZERO,
                        maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                        maxFeePerGas = BigInteger.valueOf(11_000_000L),
                        gasLimit = BigInteger.valueOf(65_000L),
                        l1FeeCeilingWei = BigInteger.valueOf(1_000_000_000_000L)
                    ),
                    priv
                ) as BaseSignResult.Signed
            }!!
        } finally {
            entropyB.fill(0)
        }
        ledger.createSubmitting(
            BasePaymentRecord(
                txHash = signed.txHash,
                asset = AssetId.USDC_BASE,
                kind = BaseSendKind.SEND,
                nonce = signed.nonce,
                rawTxHex = BaseRpcClient.encodeHexData(signed.rawTx),
                fromAddr = signed.from,
                toAddr = RECIPIENT_V,
                amountUnits = ONE_USDC,
                gasLimit = BigInteger.valueOf(65_000L),
                maxFeePerGas = BigInteger.valueOf(11_000_000L),
                maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                l1FeeCeilingWei = BigInteger.valueOf(1_000_000_000_000L),
                maxFeeWei = signed.totalFeeCeilingWei,
                status = BasePaymentStatus.SUBMITTING,
                createdAtMs = 10_000L
            )
        )
        assertTrue(dbFile.exists())
        assertFalse(db.isClosedForWipe)

        val genBeforeWipeAll = BaseDatabase.currentWipeGeneration()
        db.wipeAll()
        val genAfterWipeAll = BaseDatabase.currentWipeGeneration()
        assertTrue("Expected wipeAll() to increment wipe generation", genAfterWipeAll > genBeforeWipeAll)

        assertTrue(BaseDatabase.closeAndDeleteDatabase(context))
        val genAfterCloseDelete = BaseDatabase.currentWipeGeneration()
        assertTrue(
            "Expected closeAndDeleteDatabase() to increment wipe generation",
            genAfterCloseDelete > genAfterWipeAll
        )
        assertTrue(db.isClosedForWipe)
        assertFalse(dbFile.exists())

        try {
            db.readableDatabase
            fail("Expected readableDatabase on closed BaseDatabase to throw BaseDatabaseClosedException")
        } catch (_: BaseDatabaseClosedException) {
        }
        try {
            db.writableDatabase
            fail("Expected writableDatabase on closed BaseDatabase to throw BaseDatabaseClosedException")
        } catch (_: BaseDatabaseClosedException) {
        }
        try {
            db.getAllPayments()
            fail("Expected query on closed BaseDatabase to throw BaseDatabaseClosedException")
        } catch (_: BaseDatabaseClosedException) {
        }
        try {
            db.wipeAll()
            fail("Expected wipeAll on closed BaseDatabase to throw BaseDatabaseClosedException")
        } catch (_: BaseDatabaseClosedException) {
        }
        assertFalse("Closed BaseDatabase handle must never recreate base_wallet.db", dbFile.exists())
    }

    @Test
    fun quoteFeeAndUsdcReferenceQuoteDuringAndAfterWipeDoNotRecreateDatabase() = runBlocking {
        val dbFile = context.getDatabasePath(BaseDatabase.DB_NAME)

        val dbA = BaseDatabase.getInstance(context)
        val ledgerA = BasePaymentLedger(dbA, nowMs = { 10_000L })
        val entropyB = hexToBytes(ENTROPY_B_HEX)
        val signed = try {
            BaseKeyDerivation.useBaseSigningKey(entropyB) { priv, addr ->
                BaseSigner.sign(
                    BaseSignRequest.UsdcTransfer(
                        recipient = RECIPIENT_V,
                        amountUnits = ONE_USDC,
                        expectedFrom = addr,
                        nonce = BigInteger.ZERO,
                        maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                        maxFeePerGas = BigInteger.valueOf(11_000_000L),
                        gasLimit = BigInteger.valueOf(65_000L),
                        l1FeeCeilingWei = BigInteger.valueOf(1_000_000_000_000L)
                    ),
                    priv
                ) as BaseSignResult.Signed
            }!!
        } finally {
            entropyB.fill(0)
        }
        ledgerA.createSubmitting(
            BasePaymentRecord(
                txHash = signed.txHash,
                asset = AssetId.USDC_BASE,
                kind = BaseSendKind.SEND,
                nonce = signed.nonce,
                rawTxHex = BaseRpcClient.encodeHexData(signed.rawTx),
                fromAddr = signed.from,
                toAddr = RECIPIENT_V,
                amountUnits = ONE_USDC,
                gasLimit = BigInteger.valueOf(65_000L),
                maxFeePerGas = BigInteger.valueOf(11_000_000L),
                maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                l1FeeCeilingWei = BigInteger.valueOf(1_000_000_000_000L),
                maxFeeWei = signed.totalFeeCeilingWei,
                status = BasePaymentStatus.SUBMITTING,
                createdAtMs = 10_000L
            )
        )
        assertTrue(dbFile.exists())

        val addressReadEntered = CompletableDeferred<Unit>()
        val releaseAddressRead = CountDownLatch(1)
        val blockFirstAddressRead = AtomicBoolean(true)
        val rpcCalls = AtomicInteger(0)
        val countingRpc = object : StubBaseRpc() {
            override suspend fun baseFeePerGas(): BigInteger {
                rpcCalls.incrementAndGet()
                return super.baseFeePerGas()
            }
        }
        val emptySeedProvider = object : BaseSeedProvider {
            override fun <T> useSeedBytes(block: (ByteArray) -> T): T? = null
        }
        val directEngine = BaseWalletEngine(
            ledger = ledgerA,
            rpc = countingRpc,
            seedProvider = emptySeedProvider,
            addressProvider = {
                if (blockFirstAddressRead.compareAndSet(true, false)) {
                    addressReadEntered.complete(Unit)
                    releaseAddressRead.await(15, TimeUnit.SECONDS)
                }
                ADDR_B
            }
        )

        val racingQuote = async(Dispatchers.IO) {
            directEngine.quoteFee(AssetId.USDC_BASE, RECIPIENT_V, ONE_USDC)
        }
        addressReadEntered.await()

        val directWiped = try {
            directEngine.wipe(deleteDatabase = { BaseDatabase.closeAndDeleteDatabase(context) })
        } finally {
            releaseAddressRead.countDown()
        }
        val racingQuoteResult = racingQuote.await()

        assertTrue(directWiped)
        assertTrue("Expected quoteFee racing wipe to return failure", racingQuoteResult.isFailure)
        assertEquals(0, rpcCalls.get())
        assertFalse("quoteFee during wipe must not recreate base_wallet.db", dbFile.exists())

        assertTrue(directEngine.quoteFee(AssetId.USDC_BASE, RECIPIENT_V, ONE_USDC).isFailure)
        assertTrue(directEngine.quoteUsdcReferenceFee().isFailure)
        assertEquals(0, rpcCalls.get())
        assertFalse(dbFile.exists())

        assertTrue(FeedAccount.createNew(context))
        val rpcEntered = CompletableDeferred<Unit>()
        val releaseRpc = CountDownLatch(1)
        val pauseInBaseFee = AtomicBoolean(false)
        BaseWalletRuntime.rpcForTests = object : StubBaseRpc() {
            override suspend fun baseFeePerGas(): BigInteger {
                if (pauseInBaseFee.compareAndSet(true, false)) {
                    rpcEntered.complete(Unit)
                    releaseRpc.await(15, TimeUnit.SECONDS)
                }
                return super.baseFeePerGas()
            }
        }
        val runtimeEngine = BaseWalletRuntime.engine(context)!!
        val seeded = runtimeEngine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(seeded is BaseSendOutcome.Pending)
        assertTrue(dbFile.exists())

        pauseInBaseFee.set(true)
        val inFlightQuote = async(Dispatchers.IO) {
            runtimeEngine.quoteUsdcReferenceFee()
        }
        rpcEntered.await()

        val wiped = try {
            FeedAccount.wipe(context)
        } finally {
            releaseRpc.countDown()
        }
        val inFlightResult = inFlightQuote.await()

        assertTrue(wiped)
        assertTrue("Expected in-flight quoteUsdcReferenceFee to fail after wipe", inFlightResult.isFailure)
        assertFalse(dbFile.exists())
        assertTrue(runtimeEngine.quoteFee(AssetId.ETH_BASE, RECIPIENT_V, BigInteger.valueOf(1_000_000_000_000L)).isFailure)
        assertFalse(dbFile.exists())
    }

    @Test
    fun reloadFromDiskAfterAndDuringWipeDoesNotRecreateDatabase() = runBlocking {
        val dbFile = context.getDatabasePath(BaseDatabase.DB_NAME)

        assertTrue(FeedAccount.createNew(context))
        BaseWalletRuntime.rpcForTests = StubBaseRpc()
        val runtimeEngine = BaseWalletRuntime.engine(context)!!
        val sent = runtimeEngine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(sent is BaseSendOutcome.Pending)
        assertTrue(dbFile.exists())

        assertTrue(FeedAccount.wipe(context))
        assertFalse(dbFile.exists())

        runtimeEngine.reloadFromDisk(purgeOtherAddresses = true)
        assertFalse("reloadFromDisk after wipe must not recreate base_wallet.db", dbFile.exists())
        assertEquals(BaseWalletSnapshot(), runtimeEngine.state.value)

        val emptySeedProvider = object : BaseSeedProvider {
            override fun <T> useSeedBytes(block: (ByteArray) -> T): T? = null
        }
        val freshDb = BaseDatabase.getInstance(context)
        val absentEngine = BaseWalletEngine(
            ledger = BasePaymentLedger(freshDb, nowMs = { 20_000L }),
            rpc = StubBaseRpc(),
            seedProvider = emptySeedProvider,
            addressProvider = { null },
            walletConfirmedAbsent = { true }
        )
        assertFalse(dbFile.exists())
        absentEngine.reloadFromDisk(purgeOtherAddresses = true)
        assertFalse("reloadFromDisk on absent DB must skip wipeAll and not create base_wallet.db", dbFile.exists())

        assertTrue(FeedAccount.createNew(context))
        val refreshEntered = CompletableDeferred<Unit>()
        val releaseRefresh = CountDownLatch(1)
        val pauseEthBalance = AtomicBoolean(false)
        BaseWalletRuntime.rpcForTests = object : StubBaseRpc() {
            override suspend fun ethBalance(address: String): BigInteger {
                if (pauseEthBalance.compareAndSet(true, false)) {
                    refreshEntered.complete(Unit)
                    releaseRefresh.await(15, TimeUnit.SECONDS)
                }
                return super.ethBalance(address)
            }
        }
        val racingEngine = BaseWalletRuntime.engine(context)!!
        assertTrue(racingEngine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) is BaseSendOutcome.Pending)
        assertTrue(dbFile.exists())

        pauseEthBalance.set(true)
        val blockingRefresh = async(Dispatchers.IO) { racingEngine.refresh(force = true) }
        refreshEntered.await()

        val queuedReload = async(start = CoroutineStart.UNDISPATCHED) {
            racingEngine.reloadFromDisk(purgeOtherAddresses = true)
        }

        val forcedWipe = try {
            racingEngine.wipe(
                lockTimeoutMs = 50L,
                deleteDatabase = { BaseDatabase.closeAndDeleteDatabase(context) }
            )
        } finally {
            releaseRefresh.countDown()
        }
        blockingRefresh.await()
        queuedReload.await()

        assertTrue(forcedWipe)
        assertFalse("Queued reloadFromDisk after wipe must not recreate base_wallet.db", dbFile.exists())
        assertEquals(BaseWalletSnapshot(), racingEngine.state.value)
    }

    @Test
    fun engineReturnsNullWhileWipingAndDoesNotCreateDatabase() = runBlocking {
        val dbFile = context.getDatabasePath(BaseDatabase.DB_NAME)
        assertFalse(dbFile.exists())

        FeedAccount.beginExternalPanicWipe()
        try {
            assertTrue(FeedAccount.state.value.wiping)
            assertNull(BaseWalletRuntime.engine(context))
            assertFalse(dbFile.exists())

            BaseWalletRuntime.triggerBackgroundRefresh(context, force = true).join()
            assertNull(BaseWalletRuntime.engine(context))
            assertFalse(dbFile.exists())
        } finally {
            FeedAccount.endExternalPanicWipe()
        }
        assertFalse(FeedAccount.state.value.wiping)

        assertTrue(FeedAccount.createNew(context))
        val created = BaseWalletRuntime.engine(context)
        assertNotNull(created)

        FeedAccount.beginExternalPanicWipe()
        try {
            assertTrue(FeedAccount.state.value.wiping)
            assertNull(BaseWalletRuntime.engine(context))
        } finally {
            FeedAccount.endExternalPanicWipe()
        }
    }

    @Test
    fun baseAddressCacheStaysEmptyAfterWipeRacingDerivation() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        BaseWalletRuntime.resetForTests()
        assertNull(BaseWalletRuntime.cachedBaseAddressForTests())

        val readyToStoreA = CompletableDeferred<Unit>()
        val wipeDoneA = CountDownLatch(1)
        val hookArmedA = AtomicBoolean(true)
        BaseWalletRuntime.beforeAddressCacheStoreHookForTests = {
            if (hookArmedA.compareAndSet(true, false)) {
                readyToStoreA.complete(Unit)
                wipeDoneA.await(15, TimeUnit.SECONDS)
            }
        }

        val deriveA = async(Dispatchers.IO) { BaseWalletRuntime.baseAddress(context) }
        readyToStoreA.await()

        val wipedA = try {
            FeedAccount.wipe(context)
        } finally {
            BaseWalletRuntime.beforeAddressCacheStoreHookForTests = null
            wipeDoneA.countDown()
        }
        val derivedAfterFullWipe = deriveA.await()

        assertTrue(wipedA)
        assertNull("Expected racing baseAddress() after FeedAccount.wipe to return null", derivedAfterFullWipe)
        assertNull("Address cache must stay empty after FeedAccount.wipe race", BaseWalletRuntime.cachedBaseAddressForTests())
        assertNull(BaseWalletRuntime.baseAddress(context))

        assertTrue(FeedAccount.createNew(context))
        BaseWalletRuntime.resetForTests()
        assertNull(BaseWalletRuntime.cachedBaseAddressForTests())

        val readyToStoreB = CompletableDeferred<Unit>()
        val wipeDoneB = CountDownLatch(1)
        val hookArmedB = AtomicBoolean(true)
        BaseWalletRuntime.beforeAddressCacheStoreHookForTests = {
            if (hookArmedB.compareAndSet(true, false)) {
                readyToStoreB.complete(Unit)
                wipeDoneB.await(15, TimeUnit.SECONDS)
            }
        }

        val deriveB = async(Dispatchers.IO) { BaseWalletRuntime.baseAddress(context) }
        readyToStoreB.await()

        val wipedB = try {
            BaseWalletRuntime.wipe(context)
        } finally {
            BaseWalletRuntime.beforeAddressCacheStoreHookForTests = null
            wipeDoneB.countDown()
        }
        val derivedAfterEpochBump = deriveB.await()

        assertTrue(wipedB)
        assertTrue(FeedAccount.state.value.hasAccount)
        assertFalse(FeedAccount.state.value.wiping)
        assertNull("Expected addressCacheEpoch mismatch to reject stale derivation", derivedAfterEpochBump)
        assertNull("Address cache must remain empty after epoch bump", BaseWalletRuntime.cachedBaseAddressForTests())
    }
}
