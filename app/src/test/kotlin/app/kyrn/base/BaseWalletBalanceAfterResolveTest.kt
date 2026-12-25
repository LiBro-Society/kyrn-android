package app.kyrn.base

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigInteger
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BaseWalletBalanceAfterResolveTest {
    private companion object {
        const val ENTROPY_A_HEX = "0x68a79eaca2324873eacc50cb9c6eca8cc68ea5d936f98787c60c7ebc74e6ce7c"
        const val ADDR_A = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val RECIPIENT_V = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        const val RECIPIENT_DEAD = "0x000000000000000000000000000000000000dEaD"
        val ONE_ETH = BigInteger("1000000000000000000")
        val FEE_SPENT_WEI = BigInteger("1500000000000")
        val ONE_USDC = BigInteger.valueOf(1_000_000L)
        val FIVE_USDC = BigInteger.valueOf(5_000_000L)
        val TWENTY_USDC = BigInteger.valueOf(20_000_000L)
        val FIFTY_USDC = BigInteger.valueOf(50_000_000L)
        val SEVENTY_USDC = BigInteger.valueOf(70_000_000L)
        val EIGHTY_USDC = BigInteger.valueOf(80_000_000L)
        val HUNDRED_USDC = BigInteger.valueOf(100_000_000L)
    }

    private lateinit var context: Context
    private lateinit var db: BaseDatabase
    private var clockMs: Long = 1_000_000L

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.removePrefix("0x")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun txHashOf(rawTx: ByteArray): String =
        "0x" + Keccak.keccak256(rawTx).joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun seedProviderForA(): BaseSeedProvider {
        val master = hexToBytes(ENTROPY_A_HEX)
        return object : BaseSeedProvider {
            override fun <T> useSeedBytes(block: (ByteArray) -> T): T? {
                val copy = master.copyOf()
                return try {
                    block(copy)
                } finally {
                    copy.fill(0)
                }
            }
        }
    }

    private fun receiptFor(txHash: String, status: Int, to: String? = BaseConstants.USDC_CONTRACT) =
        BaseTransactionReceipt(
            transactionHash = txHash,
            blockNumber = BigInteger.valueOf(25_000_000L),
            blockHash = "0x" + "11".repeat(32),
            from = ADDR_A,
            to = to,
            status = status,
            gasUsed = BigInteger.valueOf(50_000L)
        )

    private fun pendingTxFor(record: BasePaymentRecord) = BaseTransaction(
        hash = record.txHash,
        from = record.fromAddr,
        to = if (record.asset == AssetId.USDC_BASE) BaseConstants.USDC_CONTRACT else record.toAddr,
        value = if (record.asset == AssetId.ETH_BASE) record.amountUnits else BigInteger.ZERO,
        nonce = record.nonce,
        input = "0x"
    )

    private class FakeBaseRpc(
        var ethBalanceWei: BigInteger = ONE_ETH,
        var usdcBalanceUnits: BigInteger = HUNDRED_USDC,
        var pendingNonce: BigInteger = BigInteger.ZERO,
        var latestNonce: BigInteger = BigInteger.ZERO,
        var baseFeeWei: BigInteger = BigInteger.valueOf(5_000_000L),
        var priorityFeeWei: BigInteger = BigInteger.valueOf(1_000_000L),
        var usdcEstimatedGas: BigInteger = BigInteger.valueOf(60_000L),
        var ethEstimatedGas: BigInteger = BigInteger.valueOf(21_000L),
        var l1UpperBoundWei: BigInteger = BigInteger.valueOf(1_000_000_000_000L),
        var l1FallbackWei: BigInteger = BigInteger.valueOf(800_000_000_000L)
    ) : BaseRpc {
        val receipts = mutableMapOf<String, BaseTransactionReceipt?>()
        val txsByHash = mutableMapOf<String, BaseTransaction?>()
        val broadcastedRawTxs = mutableListOf<ByteArray>()
        var ethBalanceCalls = 0
        var usdcBalanceCalls = 0
        var ethBalanceHandler: ((String) -> BigInteger)? = null
        var usdcBalanceHandler: ((String) -> BigInteger)? = null
        var nonceHandler: ((String, BaseBlockTag) -> BigInteger)? = null
        var sendRawTxHandler: (ByteArray) -> BaseSendRawTxResult = { raw ->
            val hash = "0x" + Keccak.keccak256(raw).joinToString("") { "%02x".format(Locale.ROOT, it) }
            BaseSendRawTxResult.Accepted(hash)
        }

        override suspend fun chainId(): BigInteger = BaseConstants.CHAIN_ID_BIG

        override suspend fun ethBalance(address: String): BigInteger {
            ethBalanceCalls++
            return ethBalanceHandler?.invoke(address) ?: ethBalanceWei
        }

        override suspend fun usdcBalance(address: String): BigInteger {
            usdcBalanceCalls++
            return usdcBalanceHandler?.invoke(address) ?: usdcBalanceUnits
        }

        override suspend fun nonce(address: String, blockTag: BaseBlockTag): BigInteger =
            nonceHandler?.invoke(address, blockTag) ?: when (blockTag) {
                BaseBlockTag.PENDING -> pendingNonce
                BaseBlockTag.LATEST -> latestNonce
            }

        override suspend fun estimateGas(
            from: String,
            to: String,
            value: BigInteger,
            data: ByteArray
        ): BigInteger = if (to.equals(BaseConstants.USDC_CONTRACT, ignoreCase = true)) {
            usdcEstimatedGas
        } else {
            ethEstimatedGas
        }

        override suspend fun baseFeePerGas(): BigInteger = baseFeeWei
        override suspend fun maxPriorityFeePerGas(): BigInteger = priorityFeeWei
        override suspend fun l1FeeUpperBound(unsignedTxSizeBytes: Int): BigInteger = l1UpperBoundWei
        override suspend fun l1Fee(unsignedTxBytes: ByteArray): BigInteger = l1FallbackWei

        override suspend fun sendRawTransaction(rawTx: ByteArray): BaseSendRawTxResult {
            broadcastedRawTxs += rawTx.copyOf()
            return sendRawTxHandler(rawTx)
        }

        override suspend fun transactionReceipt(txHash: String): BaseTransactionReceipt? =
            receipts[txHash.lowercase(Locale.ROOT)]

        override suspend fun transactionByHash(txHash: String): BaseTransaction? =
            txsByHash[txHash.lowercase(Locale.ROOT)]

        override suspend fun blockNumber(): BigInteger = BigInteger.valueOf(25_000_000L)
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = BaseDatabase.createInMemoryForTests(context)
        clockMs = 1_000_000L
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
        runCatching { BaseWalletRuntime.resetForTests() }
        runCatching { BaseDatabase.closeAndDeleteDatabase(context) }
    }

    private fun newEngine(
        rpc: FakeBaseRpc,
        ledger: BasePaymentLedger = BasePaymentLedger(db, nowMs = { clockMs }),
        balanceCacheTtlMs: Long = BaseWalletEngine.DEFAULT_BALANCE_CACHE_TTL_MS
    ): BaseWalletEngine = BaseWalletEngine(
        ledger = ledger,
        rpc = rpc,
        seedProvider = seedProviderForA(),
        addressProvider = { ADDR_A },
        nowMs = { clockMs },
        balanceCacheTtlMs = balanceCacheTtlMs
    )

    @Test
    fun cancelPaymentReloadsBalancesWhenResolveMarksOriginalConfirmed() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(ethBalanceWei = ONE_ETH, usdcBalanceUnits = HUNDRED_USDC)
        val engine = newEngine(rpc, ledger)

        val sendTimeMs = clockMs
        val orig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, EIGHTY_USDC)) as BaseSendOutcome.Pending).record
        assertEquals(TWENTY_USDC, engine.state.value.availableUsdcUnits)
        assertEquals(sendTimeMs, engine.state.value.balancesUpdatedAtMs)

        clockMs += 3_000L
        val expectedEthWei = ONE_ETH.subtract(FEE_SPENT_WEI)
        val expectedUsdcUnits = TWENTY_USDC
        rpc.receipts[orig.txHash] = receiptFor(orig.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        rpc.ethBalanceWei = expectedEthWei
        rpc.usdcBalanceUnits = expectedUsdcUnits

        val cancelOutcome = engine.cancelPayment(orig.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.CANNOT_CANCEL, cancelOutcome.reason)
        assertEquals(BaseCancelPolicy.ALREADY_CONFIRMED_OR_REPLACED_MESSAGE, cancelOutcome.message)
        assertEquals(BasePaymentStatus.CONFIRMED, ledger.getByTxHash(orig.txHash)?.status)

        val snap = engine.state.value
        assertEquals(BigInteger.ZERO, snap.pendingUsdcUnits)
        assertEquals(BigInteger.ZERO, snap.totalPendingEthWei)
        assertEquals(AssetAmount(AssetId.USDC_BASE, expectedUsdcUnits), snap.availableUsdc)
        assertEquals(AssetAmount(AssetId.ETH_BASE, expectedEthWei), snap.availableEth)
        assertEquals(clockMs, snap.balancesUpdatedAtMs)
    }

    @Test
    fun cancelPaymentBalanceReloadFailureFailsClosedAndRefreshInsideTtlFetches() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(ethBalanceWei = ONE_ETH, usdcBalanceUnits = HUNDRED_USDC)
        val engine = newEngine(rpc, ledger, balanceCacheTtlMs = 15_000L)

        val orig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, EIGHTY_USDC)) as BaseSendOutcome.Pending).record

        clockMs += 3_000L
        val expectedEthWei = ONE_ETH.subtract(FEE_SPENT_WEI)
        val expectedUsdcUnits = TWENTY_USDC
        rpc.receipts[orig.txHash] = receiptFor(orig.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        rpc.ethBalanceWei = expectedEthWei
        rpc.usdcBalanceUnits = expectedUsdcUnits
        rpc.ethBalanceHandler = { throw BaseRpcUnavailableException("balance rpc unavailable") }

        val cancelOutcome = engine.cancelPayment(orig.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.CANNOT_CANCEL, cancelOutcome.reason)
        assertEquals(BaseCancelPolicy.ALREADY_CONFIRMED_OR_REPLACED_MESSAGE, cancelOutcome.message)
        assertEquals(BasePaymentStatus.CONFIRMED, ledger.getByTxHash(orig.txHash)?.status)

        val failedClosedSnap = engine.state.value
        assertEquals(AssetAmount.zero(AssetId.USDC_BASE), failedClosedSnap.availableUsdc)
        assertEquals(AssetAmount.zero(AssetId.ETH_BASE), failedClosedSnap.availableEth)
        assertEquals(0L, failedClosedSnap.balancesUpdatedAtMs)

        rpc.ethBalanceHandler = null
        val ethCallsBefore = rpc.ethBalanceCalls
        val usdcCallsBefore = rpc.usdcBalanceCalls
        clockMs += 2_000L

        val refreshed = engine.refresh(force = false).getOrThrow()
        assertEquals(ethCallsBefore + 1, rpc.ethBalanceCalls)
        assertEquals(usdcCallsBefore + 1, rpc.usdcBalanceCalls)
        assertEquals(AssetAmount(AssetId.USDC_BASE, expectedUsdcUnits), refreshed.availableUsdc)
        assertEquals(AssetAmount(AssetId.ETH_BASE, expectedEthWei), refreshed.availableEth)
        assertEquals(clockMs, refreshed.balancesUpdatedAtMs)
    }

    @Test
    fun sendPaymentReloadsBalancesWhenStep1ResolvesMinedRowBeforeEarlyReturn() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(ethBalanceWei = ONE_ETH, usdcBalanceUnits = HUNDRED_USDC)
        val engine = newEngine(rpc, ledger)

        val first = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, EIGHTY_USDC)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[first.txHash] = pendingTxFor(first)

        rpc.sendRawTxHandler = { BaseSendRawTxResult.Ambiguous("timeout") }
        val second = (engine.sendPayment(RECIPIENT_DEAD, AssetAmount(AssetId.USDC_BASE, FIVE_USDC)) as BaseSendOutcome.Checking).record
        assertEquals(BigInteger.ONE, second.nonce)
        assertEquals(BasePaymentStatus.SUBMITTING, second.status)

        clockMs += 3_000L
        val expectedConfirmedEthWei = ONE_ETH.subtract(FEE_SPENT_WEI)
        val expectedConfirmedUsdcUnits = TWENTY_USDC
        rpc.receipts[first.txHash] = receiptFor(first.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        rpc.ethBalanceWei = expectedConfirmedEthWei
        rpc.usdcBalanceUnits = expectedConfirmedUsdcUnits

        val blocked = engine.sendPayment(RECIPIENT_DEAD, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.PREVIOUS_PAYMENT_PENDING, blocked.reason)
        assertEquals(BasePaymentStatus.CONFIRMED, ledger.getByTxHash(first.txHash)?.status)
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(second.txHash)?.status)

        val expectedAvailableUsdc = expectedConfirmedUsdcUnits.subtract(FIVE_USDC)
        val expectedAvailableEth = expectedConfirmedEthWei.subtract(second.maxFeeWei)
        val snap = engine.state.value
        assertEquals(expectedConfirmedUsdcUnits, snap.confirmedUsdcUnits)
        assertEquals(FIVE_USDC, snap.pendingUsdcUnits)
        assertEquals(AssetAmount(AssetId.USDC_BASE, expectedAvailableUsdc), snap.availableUsdc)
        assertEquals(expectedConfirmedEthWei, snap.confirmedEthWei)
        assertEquals(second.maxFeeWei, snap.totalPendingEthWei)
        assertEquals(AssetAmount(AssetId.ETH_BASE, expectedAvailableEth), snap.availableEth)
        assertEquals(clockMs, snap.balancesUpdatedAtMs)
    }

    @Test
    fun cancelNonceTooLowWhenOriginalMinedReloadsBalances() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(ethBalanceWei = ONE_ETH, usdcBalanceUnits = HUNDRED_USDC)
        val engine = newEngine(rpc, ledger)

        val orig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, EIGHTY_USDC)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[orig.txHash] = pendingTxFor(orig)

        clockMs += 3_000L
        val expectedEthWei = ONE_ETH.subtract(FEE_SPENT_WEI)
        val expectedUsdcUnits = TWENTY_USDC
        rpc.sendRawTxHandler = {
            rpc.receipts[orig.txHash] = receiptFor(orig.txHash, status = 1)
            rpc.latestNonce = BigInteger.ONE
            rpc.pendingNonce = BigInteger.ONE
            rpc.ethBalanceWei = expectedEthWei
            rpc.usdcBalanceUnits = expectedUsdcUnits
            clockMs += 1_000L
            BaseSendRawTxResult.Rejected(
                reason = BaseTxRejectionReason.NONCE_TOO_LOW,
                nonceConsumed = true,
                rpcErrorCode = -32000,
                rpcErrorMessage = "nonce too low"
            )
        }

        val outcome = engine.cancelPayment(orig.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.REJECTED, outcome.reason)
        assertEquals(BasePaymentStatus.REPLACED, outcome.record!!.status)
        assertEquals(orig.txHash, outcome.record!!.replacedByTxHash)
        assertEquals(BasePaymentStatus.CONFIRMED, ledger.getByTxHash(orig.txHash)?.status)

        val snap = engine.state.value
        assertEquals(BigInteger.ZERO, snap.pendingUsdcUnits)
        assertEquals(BigInteger.ZERO, snap.totalPendingEthWei)
        assertEquals(AssetAmount(AssetId.USDC_BASE, expectedUsdcUnits), snap.availableUsdc)
        assertEquals(AssetAmount(AssetId.ETH_BASE, expectedEthWei), snap.availableEth)
        assertEquals(clockMs, snap.balancesUpdatedAtMs)
    }

    @Test
    fun l5MinedSelfReloadsBalances() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(
            ethBalanceWei = ONE_ETH,
            usdcBalanceUnits = HUNDRED_USDC,
            pendingNonce = BigInteger.ZERO,
            latestNonce = BigInteger.ZERO
        )
        val engine = newEngine(rpc, ledger)

        val expectedEthWei = ONE_ETH.subtract(FEE_SPENT_WEI)
        val expectedUsdcUnits = TWENTY_USDC
        rpc.sendRawTxHandler = { raw ->
            val hash = txHashOf(raw)
            rpc.receipts[hash] = receiptFor(hash, status = 1)
            rpc.latestNonce = BigInteger.ONE
            rpc.pendingNonce = BigInteger.ONE
            rpc.ethBalanceWei = expectedEthWei
            rpc.usdcBalanceUnits = expectedUsdcUnits
            clockMs += 1_000L
            BaseSendRawTxResult.Rejected(
                reason = BaseTxRejectionReason.NONCE_TOO_LOW,
                nonceConsumed = true,
                rpcErrorCode = -32000,
                rpcErrorMessage = "nonce too low"
            )
        }

        val outcome = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, EIGHTY_USDC))
        assertTrue("Expected Confirmed via L5 MinedSelf, got $outcome", outcome is BaseSendOutcome.Confirmed)
        assertEquals(1, rpc.broadcastedRawTxs.size)

        val snap = engine.state.value
        assertEquals(BigInteger.ZERO, snap.pendingUsdcUnits)
        assertEquals(BigInteger.ZERO, snap.totalPendingEthWei)
        assertEquals(AssetAmount(AssetId.USDC_BASE, expectedUsdcUnits), snap.availableUsdc)
        assertEquals(AssetAmount(AssetId.ETH_BASE, expectedEthWei), snap.availableEth)
        assertEquals(clockMs, snap.balancesUpdatedAtMs)
    }

    @Test
    fun l5MinedSelfReloadFailureKeepsConfirmedOutcomeAndFailsClosedBalances() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(
            ethBalanceWei = ONE_ETH,
            usdcBalanceUnits = HUNDRED_USDC,
            pendingNonce = BigInteger.ZERO,
            latestNonce = BigInteger.ZERO
        )
        val engine = newEngine(rpc, ledger, balanceCacheTtlMs = 15_000L)

        val expectedEthWei = ONE_ETH.subtract(FEE_SPENT_WEI)
        val expectedUsdcUnits = TWENTY_USDC
        rpc.sendRawTxHandler = { raw ->
            val hash = txHashOf(raw)
            rpc.receipts[hash] = receiptFor(hash, status = 1)
            rpc.latestNonce = BigInteger.ONE
            rpc.pendingNonce = BigInteger.ONE
            rpc.ethBalanceWei = expectedEthWei
            rpc.usdcBalanceUnits = expectedUsdcUnits
            rpc.usdcBalanceHandler = { throw BaseRpcUnavailableException("usdc balance rpc unavailable") }
            BaseSendRawTxResult.Rejected(
                reason = BaseTxRejectionReason.NONCE_TOO_LOW,
                nonceConsumed = true,
                rpcErrorCode = -32000,
                rpcErrorMessage = "nonce too low"
            )
        }

        val outcome = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, EIGHTY_USDC))
        assertTrue("Reload failure must not alter Confirmed outcome, got $outcome", outcome is BaseSendOutcome.Confirmed)

        val failedClosedSnap = engine.state.value
        assertEquals(AssetAmount.zero(AssetId.USDC_BASE), failedClosedSnap.availableUsdc)
        assertEquals(AssetAmount.zero(AssetId.ETH_BASE), failedClosedSnap.availableEth)
        assertEquals(0L, failedClosedSnap.balancesUpdatedAtMs)

        rpc.usdcBalanceHandler = null
        val ethCallsBefore = rpc.ethBalanceCalls
        val usdcCallsBefore = rpc.usdcBalanceCalls
        clockMs += 2_000L

        val refreshed = engine.refresh(force = false).getOrThrow()
        assertEquals(ethCallsBefore + 1, rpc.ethBalanceCalls)
        assertEquals(usdcCallsBefore + 1, rpc.usdcBalanceCalls)
        assertEquals(AssetAmount(AssetId.USDC_BASE, expectedUsdcUnits), refreshed.availableUsdc)
        assertEquals(AssetAmount(AssetId.ETH_BASE, expectedEthWei), refreshed.availableEth)
    }

    @Test
    fun externalReplacementAfterNonceTooLowReloadsBalances() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(ethBalanceWei = ONE_ETH, usdcBalanceUnits = HUNDRED_USDC)
        val engine = newEngine(rpc, ledger)

        val orig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, FIFTY_USDC)) as BaseSendOutcome.Pending).record

        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        engine.refresh().getOrThrow()
        assertEquals(1, ledger.getByTxHash(orig.txHash)?.noncePassedChecks)

        clockMs += 25_000L
        var latestNonceCalls = 0
        rpc.nonceHandler = { _, tag ->
            if (tag == BaseBlockTag.LATEST) {
                latestNonceCalls++
                if (latestNonceCalls == 2) BigInteger.ZERO else BigInteger.ONE
            } else {
                BigInteger.ONE
            }
        }
        val expectedEthWei = ONE_ETH.subtract(FEE_SPENT_WEI)
        val expectedUsdcUnits = SEVENTY_USDC
        rpc.sendRawTxHandler = {
            rpc.ethBalanceWei = expectedEthWei
            rpc.usdcBalanceUnits = expectedUsdcUnits
            clockMs += 1_000L
            BaseSendRawTxResult.Rejected(
                reason = BaseTxRejectionReason.NONCE_TOO_LOW,
                nonceConsumed = true,
                rpcErrorCode = -32000,
                rpcErrorMessage = "nonce too low"
            )
        }

        val outcome = engine.cancelPayment(orig.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.REJECTED, outcome.reason)
        assertEquals(BaseWalletEngine.EXTERNAL_REPLACEMENT_DETAIL, outcome.message)
        assertEquals(BasePaymentStatus.REPLACED, outcome.record!!.status)
        assertEquals(BasePaymentStatus.REPLACED, ledger.getByTxHash(orig.txHash)?.status)

        val snap = engine.state.value
        assertEquals(BigInteger.ZERO, snap.pendingUsdcUnits)
        assertEquals(BigInteger.ZERO, snap.totalPendingEthWei)
        assertEquals(AssetAmount(AssetId.USDC_BASE, expectedUsdcUnits), snap.availableUsdc)
        assertEquals(AssetAmount(AssetId.ETH_BASE, expectedEthWei), snap.availableEth)
        assertEquals(clockMs, snap.balancesUpdatedAtMs)
    }

    @Test
    fun cancelStep5UpdatesEthAndUsdcBalanceCacheBeforeAvailableEthCheck() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(ethBalanceWei = ONE_ETH, usdcBalanceUnits = HUNDRED_USDC)
        val engine = newEngine(rpc, ledger)

        val orig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, TWENTY_USDC)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[orig.txHash] = pendingTxFor(orig)

        clockMs += 3_000L
        val updatedUsdcUnits = BigInteger.valueOf(150_000_000L)
        rpc.usdcBalanceUnits = updatedUsdcUnits
        rpc.ethBalanceWei = orig.maxFeeWei

        val outcome = engine.cancelPayment(orig.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.INSUFFICIENT_ETH_FOR_FEE, outcome.reason)

        val snap = engine.state.value
        assertEquals(orig.maxFeeWei, snap.confirmedEthWei)
        assertEquals(AssetAmount.zero(AssetId.ETH_BASE), snap.availableEth)
        assertEquals(updatedUsdcUnits, snap.confirmedUsdcUnits)
        assertEquals(TWENTY_USDC, snap.pendingUsdcUnits)
        assertEquals(AssetAmount(AssetId.USDC_BASE, updatedUsdcUnits.subtract(TWENTY_USDC)), snap.availableUsdc)
        assertEquals(clockMs, snap.balancesUpdatedAtMs)
    }
    @Test
    fun cancelStillSendsWhenOnlyTheUsdcBalanceReadFails() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(ethBalanceWei = ONE_ETH, usdcBalanceUnits = HUNDRED_USDC)
        val engine = newEngine(rpc, ledger)

        val orig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, TWENTY_USDC)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[orig.txHash] = pendingTxFor(orig)
        val cachedUsdc = engine.state.value.confirmedUsdcUnits

        clockMs += 3_000L
        rpc.usdcBalanceHandler = { throw BaseRpcUnavailableException("usdc balance rpc unavailable") }

        val outcome = engine.cancelPayment(orig.txHash)
        assertTrue("Expected Pending cancel, got $outcome", outcome is BaseSendOutcome.Pending)
        assertEquals(BaseSendKind.CANCEL, (outcome as BaseSendOutcome.Pending).record.kind)
        assertEquals(cachedUsdc, engine.state.value.confirmedUsdcUnits)
    }
    @Test
    fun refreshAfterAFailedBalanceFetchStillFetchesOnceAPaymentResolved() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(ethBalanceWei = ONE_ETH, usdcBalanceUnits = HUNDRED_USDC)
        val engine = newEngine(rpc, ledger)

        val orig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, TWENTY_USDC)) as BaseSendOutcome.Pending).record

        clockMs += 3_000L
        val expectedUsdcUnits = HUNDRED_USDC.subtract(TWENTY_USDC)
        val expectedEthWei = ONE_ETH.subtract(FEE_SPENT_WEI)
        rpc.receipts[orig.txHash] = receiptFor(orig.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        rpc.usdcBalanceUnits = expectedUsdcUnits
        rpc.ethBalanceWei = expectedEthWei
        rpc.ethBalanceHandler = { throw BaseRpcUnavailableException("balance rpc unavailable") }
        assertTrue(engine.refresh(force = false).isFailure)
        assertEquals(BasePaymentStatus.CONFIRMED, ledger.getByTxHash(orig.txHash)?.status)

        assertEquals(AssetAmount.zero(AssetId.USDC_BASE), engine.state.value.availableUsdc)
        assertEquals(AssetAmount.zero(AssetId.ETH_BASE), engine.state.value.availableEth)
        assertEquals(0L, engine.state.value.balancesUpdatedAtMs)

        rpc.ethBalanceHandler = null
        val ethCallsBefore = rpc.ethBalanceCalls
        clockMs += 2_000L
        val refreshed = engine.refresh(force = false).getOrThrow()
        assertEquals(ethCallsBefore + 1, rpc.ethBalanceCalls)
        assertEquals(AssetAmount(AssetId.USDC_BASE, expectedUsdcUnits), refreshed.availableUsdc)
        assertEquals(AssetAmount(AssetId.ETH_BASE, expectedEthWei), refreshed.availableEth)
    }
}
