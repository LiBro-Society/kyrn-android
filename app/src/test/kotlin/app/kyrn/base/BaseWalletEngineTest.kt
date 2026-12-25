package app.kyrn.base

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
class BaseWalletEngineTest {
    private companion object {
        const val ENTROPY_A_HEX = "0x68a79eaca2324873eacc50cb9c6eca8cc68ea5d936f98787c60c7ebc74e6ce7c"
        const val ADDR_A = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val RECIPIENT_V = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        const val RECIPIENT_DEAD = "0x000000000000000000000000000000000000dEaD"
        val ONE_ETH = BigInteger("1000000000000000000")
        val ONE_USDC = BigInteger.valueOf(1_000_000L)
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
        var l1FallbackWei: BigInteger = BigInteger.valueOf(800_000_000_000L),
        var l1UpperBoundThrowsJsonError: Boolean = false
    ) : BaseRpc {
        val receipts = mutableMapOf<String, BaseTransactionReceipt?>()
        val txsByHash = mutableMapOf<String, BaseTransaction?>()
        val broadcastedRawTxs = mutableListOf<ByteArray>()
        val estimateGasTargets = mutableListOf<String>()
        var ethBalanceCalls = 0
        var usdcBalanceCalls = 0
        var l1UpperBoundCalculator: ((Int) -> BigInteger)? = null
        var l1FallbackCalculator: ((ByteArray) -> BigInteger)? = null
        var sendRawTxHandler: (ByteArray) -> BaseSendRawTxResult = { raw ->
            val hash = "0x" + Keccak.keccak256(raw).joinToString("") { "%02x".format(Locale.ROOT, it) }
            BaseSendRawTxResult.Accepted(hash)
        }

        override suspend fun chainId(): BigInteger = BaseConstants.CHAIN_ID_BIG

        override suspend fun ethBalance(address: String): BigInteger {
            ethBalanceCalls++
            return ethBalanceWei
        }

        override suspend fun usdcBalance(address: String): BigInteger {
            usdcBalanceCalls++
            return usdcBalanceUnits
        }

        override suspend fun nonce(address: String, blockTag: BaseBlockTag): BigInteger = when (blockTag) {
            BaseBlockTag.PENDING -> pendingNonce
            BaseBlockTag.LATEST -> latestNonce
        }

        override suspend fun estimateGas(
            from: String,
            to: String,
            value: BigInteger,
            data: ByteArray
        ): BigInteger {
            estimateGasTargets += to
            return if (to.equals(BaseConstants.USDC_CONTRACT, ignoreCase = true)) {
                usdcEstimatedGas
            } else {
                ethEstimatedGas
            }
        }

        override suspend fun baseFeePerGas(): BigInteger = baseFeeWei

        override suspend fun maxPriorityFeePerGas(): BigInteger = priorityFeeWei

        override suspend fun l1FeeUpperBound(unsignedTxSizeBytes: Int): BigInteger {
            if (l1UpperBoundThrowsJsonError) {
                throw BaseRpcJsonErrorException(-32000, "execution reverted")
            }
            return l1UpperBoundCalculator?.invoke(unsignedTxSizeBytes) ?: l1UpperBoundWei
        }

        override suspend fun l1Fee(unsignedTxBytes: ByteArray): BigInteger =
            l1FallbackCalculator?.invoke(unsignedTxBytes) ?: l1FallbackWei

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

    private fun signedUsdcRecordForA(
        toAddr: String = RECIPIENT_V,
        amountUnits: BigInteger = ONE_USDC,
        nonce: BigInteger = BigInteger.ZERO,
        gasLimit: BigInteger = BigInteger.valueOf(72_000L),
        maxPriorityFeePerGas: BigInteger = BigInteger.valueOf(1_000_000L),
        maxFeePerGas: BigInteger = BigInteger.valueOf(11_000_000L),
        l1FeeCeilingWei: BigInteger = BigInteger.valueOf(1_000_000_000_000L),
        status: BasePaymentStatus = BasePaymentStatus.SUBMITTING,
        createdAtMs: Long = clockMs
    ): BasePaymentRecord {
        val signed = seedProviderForA().useSeedBytes { entropy ->
            BaseKeyDerivation.useBaseSigningKey(entropy) { priv, addr ->
                BaseSigner.sign(
                    BaseSignRequest.UsdcTransfer(
                        recipient = toAddr,
                        amountUnits = amountUnits,
                        expectedFrom = addr,
                        nonce = nonce,
                        maxPriorityFeePerGas = maxPriorityFeePerGas,
                        maxFeePerGas = maxFeePerGas,
                        gasLimit = gasLimit,
                        l1FeeCeilingWei = l1FeeCeilingWei
                    ),
                    priv
                ) as BaseSignResult.Signed
            }
        }!!
        return BasePaymentRecord(
            txHash = signed.txHash,
            chainId = BaseConstants.CHAIN_ID,
            asset = AssetId.USDC_BASE,
            kind = BaseSendKind.SEND,
            nonce = signed.nonce,
            rawTxHex = BaseRpcClient.encodeHexData(signed.rawTx),
            fromAddr = signed.from,
            toAddr = toAddr,
            amountUnits = amountUnits,
            gasLimit = gasLimit,
            maxFeePerGas = maxFeePerGas,
            maxPriorityFeePerGas = maxPriorityFeePerGas,
            l1FeeCeilingWei = l1FeeCeilingWei,
            maxFeeWei = signed.totalFeeCeilingWei,
            status = status,
            createdAtMs = createdAtMs,
            updatedAtMs = createdAtMs
        )
    }

    @Test
    fun sendPaymentWritesSubmittingRowWithRawTxStrictlyBeforeBroadcast() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        var rowSeenBeforeBroadcast: BasePaymentRecord? = null

        rpc.sendRawTxHandler = { raw ->
            val hash = txHashOf(raw)
            val stored = ledger.getByTxHash(hash)
            rowSeenBeforeBroadcast = stored
            assertNotNull("Expected SUBMITTING row persisted before broadcast", stored)
            assertEquals(BasePaymentStatus.SUBMITTING, stored!!.status)
            assertArrayEquals(raw, stored.rawTxBytes())
            BaseSendRawTxResult.Accepted(hash)
        }

        val engine = newEngine(rpc, ledger)
        val outcome = engine.sendPayment(
            toAddress = RECIPIENT_V,
            amount = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(2_500_000L)),
            kind = BaseSendKind.TIP,
            peerPubkey = "aa".repeat(32),
            postId = "bb".repeat(32)
        )

        assertNotNull(rowSeenBeforeBroadcast)
        assertTrue(outcome is BaseSendOutcome.Pending)
        val pending = (outcome as BaseSendOutcome.Pending).record
        assertEquals(rowSeenBeforeBroadcast!!.txHash, pending.txHash)
        assertEquals(BasePaymentStatus.PENDING, pending.status)
        assertEquals(BaseSendKind.TIP, pending.kind)
        assertEquals("aa".repeat(32), pending.peerPubkey)
        assertEquals("bb".repeat(32), pending.postId)
        assertEquals(BasePaymentStatus.PENDING, ledger.getByTxHash(pending.txHash)?.status)
    }

    @Test
    fun sendPaymentHandlesEveryBroadcastOutcomeAccurately() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        rpc.pendingNonce = BigInteger.ZERO
        rpc.sendRawTxHandler = { raw -> BaseSendRawTxResult.AlreadyKnown(txHashOf(raw)) }
        val knownOutcome = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(knownOutcome is BaseSendOutcome.Pending)
        val knownRec = (knownOutcome as BaseSendOutcome.Pending).record
        assertEquals(BasePaymentStatus.PENDING, ledger.getByTxHash(knownRec.txHash)?.status)
        rpc.receipts[knownRec.txHash] = receiptFor(knownRec.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE

        rpc.sendRawTxHandler = {
            BaseSendRawTxResult.Rejected(
                reason = BaseTxRejectionReason.INSUFFICIENT_FUNDS,
                nonceConsumed = false,
                rpcErrorCode = -32000,
                rpcErrorMessage = "insufficient funds for gas * price + value"
            )
        }
        val rejectedOutcome = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(rejectedOutcome is BaseSendOutcome.Failed)
        val rejectedFailed = rejectedOutcome as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.REJECTED, rejectedFailed.reason)
        assertEquals(BasePaymentStatus.FAILED, rejectedFailed.record!!.status)
        assertFalse(rejectedFailed.record!!.feeSpent)

        rpc.sendRawTxHandler = { BaseSendRawTxResult.Ambiguous("Socket timeout after write") }
        val ambOutcome = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(ambOutcome is BaseSendOutcome.Checking)
        val checking = ambOutcome as BaseSendOutcome.Checking
        assertEquals(BaseWalletEngine.SENDING_CHECKING_MESSAGE, checking.message)
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(checking.record.txHash)?.status)
        rpc.receipts[checking.record.txHash] = receiptFor(checking.record.txHash, status = 1)
        rpc.latestNonce = BigInteger.valueOf(2L)
        rpc.pendingNonce = BigInteger.valueOf(2L)

        rpc.sendRawTxHandler = { raw ->
            val hash = txHashOf(raw)
            rpc.receipts[hash] = receiptFor(hash, status = 1)
            BaseSendRawTxResult.Rejected(
                reason = BaseTxRejectionReason.NONCE_TOO_LOW,
                nonceConsumed = true,
                rpcErrorCode = -32000,
                rpcErrorMessage = "nonce too low"
            )
        }
        val minedOnNonceLow = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(minedOnNonceLow is BaseSendOutcome.Confirmed)
        assertEquals(BasePaymentStatus.CONFIRMED, (minedOnNonceLow as BaseSendOutcome.Confirmed).record.status)
        rpc.latestNonce = BigInteger.valueOf(3L)
        rpc.pendingNonce = BigInteger.valueOf(3L)

        rpc.sendRawTxHandler = {
            rpc.latestNonce = BigInteger.valueOf(4L)
            BaseSendRawTxResult.Rejected(
                reason = BaseTxRejectionReason.NONCE_TOO_LOW,
                nonceConsumed = true,
                rpcErrorCode = -32000,
                rpcErrorMessage = "nonce too low"
            )
        }
        val replacedOnNonceLow = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(replacedOnNonceLow is BaseSendOutcome.Checking)
        val waitingRec = (replacedOnNonceLow as BaseSendOutcome.Checking).record
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(waitingRec.txHash)?.status)
        assertEquals(1, ledger.getByTxHash(waitingRec.txHash)?.noncePassedChecks)

        clockMs += 10_000L
        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(waitingRec.txHash)?.status)
        assertEquals(2, ledger.getByTxHash(waitingRec.txHash)?.noncePassedChecks)

        clockMs += 10_000L
        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.REPLACED, ledger.getByTxHash(waitingRec.txHash)?.status)

        rpc.pendingNonce = BigInteger.valueOf(4L)
        rpc.sendRawTxHandler = {
            BaseSendRawTxResult.Rejected(
                reason = BaseTxRejectionReason.REPLACEMENT_UNDERPRICED,
                nonceConsumed = null,
                rpcErrorCode = -32000,
                rpcErrorMessage = "replacement transaction underpriced"
            )
        }
        val underpricedOutcome = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(underpricedOutcome is BaseSendOutcome.Checking)
        assertEquals(
            BasePaymentStatus.SUBMITTING,
            ledger.getByTxHash((underpricedOutcome as BaseSendOutcome.Checking).record.txHash)?.status
        )
    }

    @Test
    fun sendPaymentAppliesNextNonceRuleAndNeverSignsDifferentPaymentAtOpenNonce() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(pendingNonce = BigInteger.valueOf(7L), latestNonce = BigInteger.valueOf(7L))
        val engine = newEngine(rpc, ledger)

        val first = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending
        assertEquals(BigInteger.valueOf(7L), first.record.nonce)
        rpc.txsByHash[first.record.txHash] = pendingTxFor(first.record)

        val second = engine.sendPayment(RECIPIENT_DEAD, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending
        assertEquals(BigInteger.valueOf(8L), second.record.nonce)
        assertNotEquals(first.record.nonce, second.record.nonce)
        rpc.txsByHash[second.record.txHash] = pendingTxFor(second.record)

        rpc.pendingNonce = BigInteger.valueOf(12L)
        val third = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.ETH_BASE, BigInteger.valueOf(10_000_000_000_000L))) as BaseSendOutcome.Pending
        assertEquals(BigInteger.valueOf(12L), third.record.nonce)
    }

    @Test
    fun sendPaymentRefusesFeesAboveCeilingWithExactMessageAndNoBroadcast() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(
            baseFeeWei = BigInteger.valueOf(1_000_000_000L),
            priorityFeeWei = BigInteger.valueOf(100_000_000L)
        )
        val engine = newEngine(rpc, ledger)

        val outcome = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(outcome is BaseSendOutcome.Failed)
        val failed = outcome as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.FEES_TOO_HIGH, failed.reason)
        assertEquals(BaseConstants.FEES_TOO_HIGH_MESSAGE, failed.message)
        assertTrue(rpc.broadcastedRawTxs.isEmpty())
        assertTrue(ledger.getAllPayments().isEmpty())
    }

    @Test
    fun ethTipEnforcesEthFeeReserveWithoutCallingEstimateGasOnUsdcWhenUsdcBalanceIsZero() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(
            ethBalanceWei = BigInteger.valueOf(50_000_000_000_000L),
            usdcBalanceUnits = BigInteger.ZERO
        )
        val engine = newEngine(rpc, ledger)

        val blocked = engine.sendPayment(
            toAddress = RECIPIENT_V,
            amount = AssetAmount(AssetId.ETH_BASE, BigInteger.valueOf(40_000_000_000_000L)),
            kind = BaseSendKind.TIP
        )
        assertTrue(blocked is BaseSendOutcome.Failed)
        assertEquals(BaseSendFailureReason.INSUFFICIENT_BALANCE, (blocked as BaseSendOutcome.Failed).reason)
        assertTrue(rpc.broadcastedRawTxs.isEmpty())
        assertTrue(
            "ETH tip must not call estimateGas on USDC contract when wallet holds 0 USDC",
            rpc.estimateGasTargets.none { it.equals(BaseConstants.USDC_CONTRACT, ignoreCase = true) }
        )

        val ok = engine.sendPayment(
            toAddress = RECIPIENT_V,
            amount = AssetAmount(AssetId.ETH_BASE, BigInteger.valueOf(20_000_000_000_000L)),
            kind = BaseSendKind.TIP
        )
        assertTrue(ok is BaseSendOutcome.Pending)
        assertTrue(
            rpc.estimateGasTargets.none { it.equals(BaseConstants.USDC_CONTRACT, ignoreCase = true) }
        )
    }

    @Test
    fun l1FeeFallsBackToGetL1FeeWithFiveFourthsCeilingWhenUpperBoundReverts() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(
            l1UpperBoundThrowsJsonError = true,
            l1FallbackWei = BigInteger.valueOf(800_000_000_000L)
        )
        val engine = newEngine(rpc, ledger)

        val outcome = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(outcome is BaseSendOutcome.Pending)
        val rec = (outcome as BaseSendOutcome.Pending).record
        assertEquals(BigInteger.valueOf(1_000_000_000_000L), rec.l1FeeCeilingWei)
    }

    @Test
    fun ambiguousRowResolvesAsConfirmedOrRevertedOnRefresh() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        rpc.sendRawTxHandler = { BaseSendRawTxResult.Ambiguous("connection reset") }
        val checking1 = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(10_000_000L))) as BaseSendOutcome.Checking
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(checking1.record.txHash)?.status)

        rpc.receipts[checking1.record.txHash] = receiptFor(checking1.record.txHash, status = 1)
        rpc.usdcBalanceUnits = BigInteger.valueOf(90_000_000L)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE

        val snap1 = engine.refresh().getOrThrow()
        val confirmed = ledger.getByTxHash(checking1.record.txHash)!!
        assertEquals(BasePaymentStatus.CONFIRMED, confirmed.status)
        assertTrue(confirmed.feeSpent)
        assertEquals(BigInteger.valueOf(90_000_000L), snap1.confirmedUsdcUnits)
        assertEquals(BigInteger.ZERO, snap1.pendingUsdcUnits)
        assertEquals(BigInteger.valueOf(90_000_000L), snap1.availableUsdcUnits)

        val checking2 = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Checking
        rpc.receipts[checking2.record.txHash] = receiptFor(checking2.record.txHash, status = 0)
        rpc.latestNonce = BigInteger.valueOf(2L)
        rpc.pendingNonce = BigInteger.valueOf(2L)

        engine.refresh().getOrThrow()
        val reverted = ledger.getByTxHash(checking2.record.txHash)!!
        assertEquals(BasePaymentStatus.FAILED, reverted.status)
        assertTrue(reverted.feeSpent)
    }

    @Test
    fun ambiguousUnknownRowRebroadcastsExactSameRawTxWhenNonceUnused() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        rpc.sendRawTxHandler = { BaseSendRawTxResult.Ambiguous("timed out") }
        val checking = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Checking
        assertEquals(1, rpc.broadcastedRawTxs.size)
        val originalRawTx = rpc.broadcastedRawTxs[0].copyOf()

        rpc.sendRawTxHandler = { raw -> BaseSendRawTxResult.Accepted(txHashOf(raw)) }
        clockMs += 60_000L
        engine.refresh().getOrThrow()

        assertEquals(2, rpc.broadcastedRawTxs.size)
        assertArrayEquals(originalRawTx, rpc.broadcastedRawTxs[1])
        val updated = ledger.getByTxHash(checking.record.txHash)!!
        assertEquals(BasePaymentStatus.PENDING, updated.status)
        assertEquals(1, updated.rebroadcastCount)
        assertNull(updated.unknownSinceMs)
    }

    @Test
    fun ambiguousUnknownRowMarkedReplacedWhenLatestNonceAdvances() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(pendingNonce = BigInteger.valueOf(3L), latestNonce = BigInteger.valueOf(3L))
        val engine = newEngine(rpc, ledger)

        rpc.sendRawTxHandler = { BaseSendRawTxResult.Ambiguous("dropped connection") }
        val checking = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Checking
        assertEquals(1, rpc.broadcastedRawTxs.size)

        rpc.latestNonce = BigInteger.valueOf(4L)
        rpc.pendingNonce = BigInteger.valueOf(4L)
        clockMs += 10_000L
        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(checking.record.txHash)?.status)

        clockMs += 10_000L
        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(checking.record.txHash)?.status)

        clockMs += 10_000L
        engine.refresh().getOrThrow()

        assertEquals(1, rpc.broadcastedRawTxs.size)
        val replaced = ledger.getByTxHash(checking.record.txHash)!!
        assertEquals(BasePaymentStatus.REPLACED, replaced.status)
        assertFalse(replaced.feeSpent)
        assertEquals(BaseWalletEngine.EXTERNAL_REPLACEMENT_DETAIL, replaced.statusDetail)
    }

    @Test
    fun externallyReplacedRowIsWatchedForALateReceiptFor24Hours() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(pendingNonce = BigInteger.valueOf(3L), latestNonce = BigInteger.valueOf(3L))
        val engine = newEngine(rpc, ledger)

        rpc.sendRawTxHandler = { BaseSendRawTxResult.Ambiguous("dropped connection") }
        val first = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Checking

        rpc.latestNonce = BigInteger.valueOf(4L)
        rpc.pendingNonce = BigInteger.valueOf(4L)
        repeat(3) {
            clockMs += 10_000L
            engine.refresh().getOrThrow()
        }
        assertEquals(BasePaymentStatus.REPLACED, ledger.getByTxHash(first.record.txHash)?.status)

        clockMs += 60L * 60_000L
        rpc.receipts[first.record.txHash] = receiptFor(first.record.txHash, status = 1)
        engine.refresh().getOrThrow()
        val late = ledger.getByTxHash(first.record.txHash)!!
        assertEquals(BasePaymentStatus.CONFIRMED, late.status)
        assertTrue(late.feeSpent)

        rpc.sendRawTxHandler = { BaseSendRawTxResult.Ambiguous("dropped connection") }
        val second = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Checking
        assertEquals(BigInteger.valueOf(4L), second.record.nonce)
        rpc.latestNonce = BigInteger.valueOf(5L)
        rpc.pendingNonce = BigInteger.valueOf(5L)
        repeat(3) {
            clockMs += 10_000L
            engine.refresh().getOrThrow()
        }
        assertEquals(BasePaymentStatus.REPLACED, ledger.getByTxHash(second.record.txHash)?.status)
        clockMs += BasePaymentLedger.LATE_RECEIPT_WATCH_MS + 60_000L
        rpc.receipts[second.record.txHash] = receiptFor(second.record.txHash, status = 1)
        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.REPLACED, ledger.getByTxHash(second.record.txHash)?.status)
    }

    @Test
    fun unknownRowDropsOnlyPast30MinAfterRepeatedRebroadcastsAndDefinitiveNodeRejection() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        val neverSent = ledger.createSubmitting(signedUsdcRecordForA(nonce = BigInteger.ZERO))
        val consensusReject = BaseSendRawTxResult.Rejected(
            reason = BaseTxRejectionReason.INTRINSIC_GAS_TOO_LOW,
            nonceConsumed = false,
            rpcErrorCode = -32000,
            rpcErrorMessage = "intrinsic gas too low"
        )

        clockMs += 5L * 60_000L
        rpc.sendRawTxHandler = { consensusReject }
        engine.refresh().getOrThrow()
        val after1 = ledger.getByTxHash(neverSent.txHash)!!
        assertEquals(BasePaymentStatus.SUBMITTING, after1.status)
        assertEquals(1, after1.rebroadcastCount)
        assertEquals(clockMs, after1.unknownSinceMs)

        clockMs += 15L * 60_000L
        engine.refresh().getOrThrow()
        val after2 = ledger.getByTxHash(neverSent.txHash)!!
        assertEquals(BasePaymentStatus.SUBMITTING, after2.status)
        assertEquals(2, after2.rebroadcastCount)

        clockMs += 16L * 60_000L
        engine.refresh().getOrThrow()
        val dropped = ledger.getByTxHash(neverSent.txHash)!!
        assertEquals(BasePaymentStatus.DROPPED, dropped.status)
        assertFalse(dropped.feeSpent)
        assertEquals(3, dropped.rebroadcastCount)

        rpc.sendRawTxHandler = { BaseSendRawTxResult.Ambiguous("read timeout") }
        val checking = engine.sendPayment(
            RECIPIENT_DEAD,
            AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(2_000_000L))
        ) as BaseSendOutcome.Checking
        assertTrue(ledger.getByTxHash(checking.record.txHash)!!.everBroadcast)

        rpc.sendRawTxHandler = { consensusReject }
        clockMs += 5L * 60_000L
        engine.refresh().getOrThrow()
        clockMs += 40L * 60_000L
        engine.refresh().getOrThrow()
        val stillOpen = ledger.getByTxHash(checking.record.txHash)!!
        assertEquals(BasePaymentStatus.SUBMITTING, stillOpen.status)
        assertEquals(2, stillOpen.rebroadcastCount)
    }

    @Test
    fun stuckBelowBaseFeeFor10MinBumpsFeesLinksOldRowNeverDoubleCountsAndResolvesReplacementWin() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(
            baseFeeWei = BigInteger.valueOf(5_000_000L),
            priorityFeeWei = BigInteger.valueOf(1_000_000L)
        )
        val engine = newEngine(rpc, ledger)

        val tenUsdc = BigInteger.valueOf(10_000_000L)
        val orig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, tenUsdc)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[orig.txHash] = pendingTxFor(orig)

        rpc.baseFeeWei = BigInteger.valueOf(20_000_000L)
        rpc.priorityFeeWei = BigInteger.valueOf(2_000_000L)

        clockMs += 60_000L
        engine.refresh().getOrThrow()
        assertEquals(1, rpc.broadcastedRawTxs.size)
        assertEquals(clockMs, ledger.getByTxHash(orig.txHash)?.belowBaseFeeSinceMs)

        clockMs += 9L * 60_000L
        engine.refresh().getOrThrow()
        assertEquals(1, rpc.broadcastedRawTxs.size)

        var replacementSeenBeforeBroadcast: BasePaymentRecord? = null
        var oldLinkSeenBeforeBroadcast: String? = null
        rpc.sendRawTxHandler = { raw ->
            val hash = txHashOf(raw)
            replacementSeenBeforeBroadcast = ledger.getByTxHash(hash)
            oldLinkSeenBeforeBroadcast = ledger.getByTxHash(orig.txHash)?.replacedByTxHash
            BaseSendRawTxResult.Accepted(hash)
        }

        clockMs += 60_000L
        val snapAfterBump = engine.refresh().getOrThrow()

        assertEquals(2, rpc.broadcastedRawTxs.size)
        assertNotNull("Replacement row must be persisted before broadcast", replacementSeenBeforeBroadcast)
        assertEquals(BasePaymentStatus.SUBMITTING, replacementSeenBeforeBroadcast!!.status)
        assertEquals(replacementSeenBeforeBroadcast!!.txHash, oldLinkSeenBeforeBroadcast)

        val repl = ledger.getByTxHash(replacementSeenBeforeBroadcast!!.txHash)!!
        assertEquals(BasePaymentStatus.PENDING, repl.status)
        assertEquals(orig.nonce, repl.nonce)
        assertEquals(orig.toAddr, repl.toAddr)
        assertEquals(orig.amountUnits, repl.amountUnits)
        assertEquals(orig.asset, repl.asset)
        assertTrue(repl.maxFeePerGas >= BasePaymentLedger.bumpFeeAtLeast10Percent(orig.maxFeePerGas))
        assertTrue(repl.maxPriorityFeePerGas >= BasePaymentLedger.bumpFeeAtLeast10Percent(orig.maxPriorityFeePerGas))
        assertTrue(repl.maxFeeWei <= BaseConstants.MAX_TOTAL_FEE_WEI)

        assertEquals(tenUsdc, snapAfterBump.pendingUsdcUnits)
        assertEquals(repl.maxFeeWei, snapAfterBump.pendingEthFeeWei)
        assertEquals(HUNDRED_USDC.subtract(tenUsdc), snapAfterBump.availableUsdcUnits)

        rpc.receipts[repl.txHash] = receiptFor(repl.txHash, status = 1)
        rpc.usdcBalanceUnits = HUNDRED_USDC.subtract(tenUsdc)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE

        val snapConfirmed = engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.CONFIRMED, ledger.getByTxHash(repl.txHash)?.status)
        assertEquals(BasePaymentStatus.REPLACED, ledger.getByTxHash(orig.txHash)?.status)
        assertEquals(repl.txHash, ledger.getByTxHash(orig.txHash)?.replacedByTxHash)
        assertEquals(BigInteger.ZERO, snapConfirmed.pendingUsdcUnits)
        assertEquals(BigInteger.ZERO, snapConfirmed.pendingEthFeeWei)
        assertEquals(HUNDRED_USDC.subtract(tenUsdc), snapConfirmed.availableUsdcUnits)
    }

    @Test
    fun stuckFeeBumpWhenOriginalConfirmsInsteadMarksReplacementReplaced() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(
            baseFeeWei = BigInteger.valueOf(5_000_000L),
            priorityFeeWei = BigInteger.valueOf(1_000_000L)
        )
        val engine = newEngine(rpc, ledger)

        val orig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(5_000_000L))) as BaseSendOutcome.Pending).record
        rpc.txsByHash[orig.txHash] = pendingTxFor(orig)

        rpc.baseFeeWei = BigInteger.valueOf(20_000_000L)
        rpc.priorityFeeWei = BigInteger.valueOf(2_000_000L)
        clockMs += 60_000L
        engine.refresh().getOrThrow()
        clockMs += BaseWalletEngine.STUCK_BELOW_BASE_FEE_MS
        engine.refresh().getOrThrow()

        val replHash = ledger.getByTxHash(orig.txHash)!!.replacedByTxHash!!
        assertNotNull(ledger.getByTxHash(replHash))

        rpc.receipts[orig.txHash] = receiptFor(orig.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE

        engine.refresh().getOrThrow()
        val finalOrig = ledger.getByTxHash(orig.txHash)!!
        val finalRepl = ledger.getByTxHash(replHash)!!
        assertEquals(BasePaymentStatus.CONFIRMED, finalOrig.status)
        assertTrue(finalOrig.feeSpent)
        assertNull(finalOrig.replacedByTxHash)
        assertEquals(BasePaymentStatus.REPLACED, finalRepl.status)
        assertFalse(finalRepl.feeSpent)
        assertEquals(orig.txHash, finalRepl.replacedByTxHash)
    }

    @Test
    fun stuckFeeBumpFailsClosedWhenBumpedFeeExceedsMaxTotalFeeCeiling() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(
            baseFeeWei = BigInteger.valueOf(5_000_000L),
            priorityFeeWei = BigInteger.valueOf(1_000_000L)
        )
        val engine = newEngine(rpc, ledger)

        val orig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[orig.txHash] = pendingTxFor(orig)

        rpc.baseFeeWei = BigInteger.valueOf(2_000_000_000L)
        clockMs += 60_000L
        engine.refresh().getOrThrow()
        clockMs += BaseWalletEngine.STUCK_BELOW_BASE_FEE_MS
        engine.refresh().getOrThrow()

        assertEquals(1, rpc.broadcastedRawTxs.size)
        val stillOrig = ledger.getByTxHash(orig.txHash)!!
        assertEquals(BasePaymentStatus.PENDING, stillOrig.status)
        assertNull(stillOrig.replacedByTxHash)
        assertEquals(BaseConstants.FEES_TOO_HIGH_MESSAGE, stillOrig.statusDetail)
    }

    @Test
    fun refreshCachesBalancesWithinTtlAndNeverDoubleSubtractsPendingAmount() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(
            ethBalanceWei = ONE_ETH,
            usdcBalanceUnits = HUNDRED_USDC
        )
        val engine = newEngine(rpc, ledger, balanceCacheTtlMs = 15_000L)

        val snap1 = engine.refresh(force = false).getOrThrow()
        assertEquals(1, rpc.ethBalanceCalls)
        assertEquals(1, rpc.usdcBalanceCalls)
        assertEquals(HUNDRED_USDC, snap1.confirmedUsdcUnits)
        assertEquals(HUNDRED_USDC, snap1.availableUsdcUnits)

        clockMs += 5_000L
        engine.refresh(force = false).getOrThrow()
        assertEquals(1, rpc.ethBalanceCalls)
        assertEquals(1, rpc.usdcBalanceCalls)

        clockMs += 15_000L
        engine.refresh(force = false).getOrThrow()
        assertEquals(2, rpc.ethBalanceCalls)
        assertEquals(2, rpc.usdcBalanceCalls)

        val twentyFiveUsdc = BigInteger.valueOf(25_000_000L)
        val sent = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, twentyFiveUsdc)) as BaseSendOutcome.Pending).record
        val snapPending = engine.state.value
        assertEquals(HUNDRED_USDC, snapPending.confirmedUsdcUnits)
        assertEquals(twentyFiveUsdc, snapPending.pendingUsdcUnits)
        assertEquals(BigInteger.valueOf(75_000_000L), snapPending.availableUsdcUnits)

        rpc.receipts[sent.txHash] = receiptFor(sent.txHash, status = 1)
        rpc.usdcBalanceUnits = BigInteger.valueOf(75_000_000L)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        val snapConfirmed = engine.refresh(force = false).getOrThrow()
        assertEquals(BigInteger.valueOf(75_000_000L), snapConfirmed.confirmedUsdcUnits)
        assertEquals(BigInteger.ZERO, snapConfirmed.pendingUsdcUnits)
        assertEquals(BigInteger.valueOf(75_000_000L), snapConfirmed.availableUsdcUnits)
    }

    @Test
    fun deterministicRetryAfterCleanRejectionReusesSingleRowAndRevertedRowNeverReused() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        rpc.sendRawTxHandler = {
            BaseSendRawTxResult.Rejected(
                reason = BaseTxRejectionReason.INSUFFICIENT_FUNDS,
                nonceConsumed = false,
                rpcErrorCode = -32000,
                rpcErrorMessage = "insufficient funds for gas * price + value"
            )
        }
        val firstOutcome = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(firstOutcome is BaseSendOutcome.Failed)
        val failedRec = (firstOutcome as BaseSendOutcome.Failed).record!!
        assertEquals(BasePaymentStatus.FAILED, failedRec.status)
        assertFalse(failedRec.feeSpent)
        assertEquals(clockMs, failedRec.createdAtMs)
        assertEquals(1, ledger.getAllPayments().size)

        clockMs += 45_000L
        var statusSeenBeforeBroadcast: BasePaymentStatus? = null
        rpc.sendRawTxHandler = { raw ->
            val hash = txHashOf(raw)
            statusSeenBeforeBroadcast = ledger.getByTxHash(hash)?.status
            BaseSendRawTxResult.Accepted(hash)
        }
        val retryOutcome = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(retryOutcome is BaseSendOutcome.Pending)
        val pendingRec = (retryOutcome as BaseSendOutcome.Pending).record
        assertEquals(failedRec.txHash, pendingRec.txHash)
        assertEquals(BasePaymentStatus.SUBMITTING, statusSeenBeforeBroadcast)
        assertEquals(BasePaymentStatus.PENDING, pendingRec.status)
        assertNull(pendingRec.statusDetail)
        assertEquals(clockMs, pendingRec.createdAtMs)
        assertEquals(clockMs, pendingRec.updatedAtMs)
        assertEquals(1, ledger.getAllPayments().size)

        rpc.receipts[pendingRec.txHash] = receiptFor(pendingRec.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.CONFIRMED, ledger.getByTxHash(pendingRec.txHash)?.status)
        assertTrue(ledger.getByTxHash(pendingRec.txHash)!!.feeSpent)

        clockMs += 10_000L
        rpc.sendRawTxHandler = { BaseSendRawTxResult.Ambiguous("timeout") }
        val checkingReverted = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Checking
        rpc.receipts[checkingReverted.record.txHash] = receiptFor(checkingReverted.record.txHash, status = 0)
        rpc.latestNonce = BigInteger.valueOf(2L)
        rpc.pendingNonce = BigInteger.valueOf(2L)
        engine.refresh().getOrThrow()
        val revertedRec = ledger.getByTxHash(checkingReverted.record.txHash)!!
        assertEquals(BasePaymentStatus.FAILED, revertedRec.status)
        assertTrue(revertedRec.feeSpent)

        var threwOnFeeSpentReuse = false
        try {
            ledger.createSubmitting(
                revertedRec.copy(
                    status = BasePaymentStatus.SUBMITTING,
                    feeSpent = false,
                    statusDetail = null,
                    createdAtMs = clockMs + 5_000L,
                    updatedAtMs = clockMs + 5_000L
                )
            )
        } catch (_: IllegalStateException) {
            threwOnFeeSpentReuse = true
        }
        assertTrue("Expected ledger to refuse reusing FAILED(feeSpent=true) row", threwOnFeeSpentReuse)
        assertEquals(BasePaymentStatus.FAILED, ledger.getByTxHash(revertedRec.txHash)?.status)
        assertTrue(ledger.getByTxHash(revertedRec.txHash)!!.feeSpent)
    }

    @Test
    fun neverSentRowRefusedForLackOfEthBlocksSendsWithEthMessageThenDropsAfter30MinAndFreesSends() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        val neverSent = ledger.createSubmitting(signedUsdcRecordForA(nonce = BigInteger.ZERO))
        assertFalse(neverSent.everBroadcast)
        val insufficientFundsReject = BaseSendRawTxResult.Rejected(
            reason = BaseTxRejectionReason.INSUFFICIENT_FUNDS,
            nonceConsumed = false,
            rpcErrorCode = -32000,
            rpcErrorMessage = "insufficient funds for gas * price + value"
        )
        rpc.sendRawTxHandler = { insufficientFundsReject }

        clockMs += 5L * 60_000L
        val blocked = engine.sendPayment(
            RECIPIENT_DEAD,
            AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))
        ) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.PREVIOUS_PAYMENT_PENDING, blocked.reason)
        assertEquals(BaseWalletEngine.PREVIOUS_PAYMENT_NEEDS_ETH_MESSAGE, blocked.message)
        val stillOpen = ledger.getByTxHash(neverSent.txHash)!!
        assertEquals(BasePaymentStatus.SUBMITTING, stillOpen.status)
        assertTrue(stillOpen.statusDetail!!.startsWith(BaseWalletEngine.NOT_ENOUGH_ETH_TO_FINISH_DETAIL))

        clockMs += 15L * 60_000L
        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(neverSent.txHash)?.status)

        clockMs += 16L * 60_000L
        engine.refresh().getOrThrow()
        val dropped = ledger.getByTxHash(neverSent.txHash)!!
        assertEquals(BasePaymentStatus.DROPPED, dropped.status)
        assertFalse(dropped.feeSpent)

        rpc.sendRawTxHandler = { raw -> BaseSendRawTxResult.Accepted(txHashOf(raw)) }
        val next = engine.sendPayment(
            RECIPIENT_DEAD,
            AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))
        )
        assertTrue("Expected the new send to go out, got $next", next is BaseSendOutcome.Pending)
    }

    @Test
    fun newSendWaitsWhileADroppedRowsNonceIsQueuedButNotYetUsedOnChain() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        val neverSent = ledger.createSubmitting(signedUsdcRecordForA(nonce = BigInteger.ZERO))
        rpc.sendRawTxHandler = {
            BaseSendRawTxResult.Rejected(
                reason = BaseTxRejectionReason.INSUFFICIENT_FUNDS,
                nonceConsumed = false,
                rpcErrorCode = -32000,
                rpcErrorMessage = "insufficient funds for gas * price + value"
            )
        }
        for (stepMinutes in listOf(5L, 15L, 16L)) {
            clockMs += stepMinutes * 60_000L
            engine.refresh().getOrThrow()
        }
        assertEquals(BasePaymentStatus.DROPPED, ledger.getByTxHash(neverSent.txHash)?.status)

        rpc.pendingNonce = BigInteger.ONE
        rpc.latestNonce = BigInteger.ZERO
        rpc.sendRawTxHandler = { raw -> BaseSendRawTxResult.Accepted(txHashOf(raw)) }
        val blocked = engine.sendPayment(
            RECIPIENT_DEAD,
            AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))
        ) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.PREVIOUS_PAYMENT_PENDING, blocked.reason)

        rpc.latestNonce = BigInteger.ONE
        val next = engine.sendPayment(
            RECIPIENT_DEAD,
            AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))
        )
        assertTrue("Expected the new send to go out, got $next", next is BaseSendOutcome.Pending)
        assertEquals(BigInteger.ONE, (next as BaseSendOutcome.Pending).record.nonce)
    }

    @Test
    fun broadcastCutOffByCancellationIsRecordedAsPossiblySent() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        rpc.sendRawTxHandler = { throw kotlinx.coroutines.CancellationException("cancelled mid-send") }
        var cancelled = false
        try {
            engine.sendPayment(RECIPIENT_DEAD, AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L)))
        } catch (_: kotlinx.coroutines.CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        val row = ledger.getOpenPaymentsForAddress(ADDR_A).single()
        assertEquals(BasePaymentStatus.SUBMITTING, row.status)
        assertTrue("A cut-off broadcast must count as possibly sent", row.everBroadcast)
    }

    @Test
    fun broadcastRowRefusedForLackOfEthStaysOpenAndNewSendsSayEthIsNeeded() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        rpc.sendRawTxHandler = { BaseSendRawTxResult.Ambiguous("read timeout") }
        val checking = engine.sendPayment(
            RECIPIENT_V,
            AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(2_000_000L))
        ) as BaseSendOutcome.Checking

        rpc.sendRawTxHandler = {
            BaseSendRawTxResult.Rejected(
                reason = BaseTxRejectionReason.INSUFFICIENT_FUNDS,
                nonceConsumed = false,
                rpcErrorCode = -32000,
                rpcErrorMessage = "insufficient funds for gas * price + value"
            )
        }
        for (stepMinutes in listOf(5L, 20L, 20L)) {
            clockMs += stepMinutes * 60_000L
            engine.refresh().getOrThrow()
        }
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(checking.record.txHash)?.status)

        val blocked = engine.sendPayment(
            RECIPIENT_DEAD,
            AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))
        ) as BaseSendOutcome.Failed
        assertEquals(BaseWalletEngine.PREVIOUS_PAYMENT_NEEDS_ETH_MESSAGE, blocked.message)
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(checking.record.txHash)?.status)
    }

    @Test
    fun feeCapAndInsufficientFundsRebroadcastRejectionsFor40MinStayOpenAndFeeCapLeadsToBump() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(
            baseFeeWei = BigInteger.valueOf(5_000_000L),
            priorityFeeWei = BigInteger.valueOf(1_000_000L)
        )
        val engine = newEngine(rpc, ledger)

        val tenUsdc = BigInteger.valueOf(10_000_000L)
        rpc.sendRawTxHandler = { BaseSendRawTxResult.Ambiguous("read timeout") }
        val ambChecking = engine.sendPayment(
            RECIPIENT_V,
            AssetAmount(AssetId.USDC_BASE, tenUsdc)
        ) as BaseSendOutcome.Checking
        val ambHash = ambChecking.record.txHash

        val insufficientFundsReject = BaseSendRawTxResult.Rejected(
            reason = BaseTxRejectionReason.INSUFFICIENT_FUNDS,
            nonceConsumed = false,
            rpcErrorCode = -32000,
            rpcErrorMessage = "insufficient funds for gas * price + value"
        )
        rpc.sendRawTxHandler = { insufficientFundsReject }
        for (stepMinutes in listOf(5L, 15L, 25L)) {
            clockMs += stepMinutes * 60_000L
            engine.refresh().getOrThrow()
        }
        val after45MinInsufficient = ledger.getByTxHash(ambHash)!!
        assertEquals(BasePaymentStatus.SUBMITTING, after45MinInsufficient.status)
        assertEquals(3, after45MinInsufficient.rebroadcastCount)
        assertEquals(tenUsdc, engine.state.value.pendingUsdcUnits)
        assertEquals(BigInteger.ONE, BasePaymentLedger.nextNonce(BigInteger.ZERO, ledger.getHighestOpenOrMinedNonce(ADDR_A)))

        rpc.receipts[ambHash] = receiptFor(ambHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.CONFIRMED, ledger.getByTxHash(ambHash)?.status)

        rpc.sendRawTxHandler = { raw -> BaseSendRawTxResult.Accepted(txHashOf(raw)) }
        val origPending = (engine.sendPayment(
            RECIPIENT_DEAD,
            AssetAmount(AssetId.USDC_BASE, tenUsdc)
        ) as BaseSendOutcome.Pending).record
        val origRaw = origPending.rawTxBytes()

        val feeCapReject = BaseSendRawTxResult.Rejected(
            reason = BaseTxRejectionReason.FEE_CAP_BELOW_BASE_FEE,
            nonceConsumed = false,
            rpcErrorCode = -32000,
            rpcErrorMessage = "max fee per gas less than block base fee"
        )
        rpc.sendRawTxHandler = { raw ->
            if (raw.contentEquals(origRaw)) {
                feeCapReject
            } else {
                BaseSendRawTxResult.Accepted(txHashOf(raw))
            }
        }

        rpc.baseFeeWei = BigInteger.valueOf(2_000_000_000L)
        clockMs += 5L * 60_000L
        engine.refresh().getOrThrow()
        clockMs += 15L * 60_000L
        engine.refresh().getOrThrow()
        clockMs += 30L * 60_000L
        val snapAfter45MinFeeCap = engine.refresh().getOrThrow()

        val stillPending = ledger.getByTxHash(origPending.txHash)!!
        assertEquals(BasePaymentStatus.PENDING, stillPending.status)
        assertNull(stillPending.replacedByTxHash)
        assertEquals(BaseConstants.FEES_TOO_HIGH_MESSAGE, stillPending.statusDetail)
        assertEquals(3, stillPending.rebroadcastCount)
        assertEquals(tenUsdc, snapAfter45MinFeeCap.pendingUsdcUnits)

        rpc.baseFeeWei = BigInteger.valueOf(20_000_000L)
        rpc.priorityFeeWei = BigInteger.valueOf(2_000_000L)
        clockMs += 60_000L
        engine.refresh().getOrThrow()

        val bumpedOrig = ledger.getByTxHash(origPending.txHash)!!
        val replHash = bumpedOrig.replacedByTxHash
        assertNotNull("Expected FEE_CAP_BELOW_BASE_FEE to trigger fee bump", replHash)
        val repl = ledger.getByTxHash(replHash!!)!!
        assertEquals(BasePaymentStatus.PENDING, repl.status)
        assertEquals(origPending.nonce, repl.nonce)
        assertTrue(repl.maxFeePerGas >= BasePaymentLedger.bumpFeeAtLeast10Percent(origPending.maxFeePerGas))
        assertTrue(repl.maxFeeWei <= BaseConstants.MAX_TOTAL_FEE_WEI)
    }

    @Test
    fun droppedRowSeenMinedLaterBecomesConfirmedOrFeeSpentFailed() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        val droppedRow0 = ledger.createSubmitting(signedUsdcRecordForA(nonce = BigInteger.ZERO))
        ledger.markDropped(droppedRow0.txHash, "intrinsic gas too low", rebroadcastCount = 2, updatedAtMs = clockMs)
        assertEquals(BasePaymentStatus.DROPPED, ledger.getByTxHash(droppedRow0.txHash)?.status)

        rpc.receipts[droppedRow0.txHash] = receiptFor(droppedRow0.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        engine.refresh(force = false).getOrThrow()

        val confirmed0 = ledger.getByTxHash(droppedRow0.txHash)!!
        assertEquals(BasePaymentStatus.CONFIRMED, confirmed0.status)
        assertTrue(confirmed0.feeSpent)

        val droppedRow1 = ledger.createSubmitting(signedUsdcRecordForA(nonce = BigInteger.ONE))
        ledger.markDropped(droppedRow1.txHash, "intrinsic gas too low", rebroadcastCount = 2, updatedAtMs = clockMs)
        rpc.receipts[droppedRow1.txHash] = receiptFor(droppedRow1.txHash, status = 0)
        rpc.latestNonce = BigInteger.valueOf(2L)
        rpc.pendingNonce = BigInteger.valueOf(2L)
        engine.refresh(force = false).getOrThrow()

        val reverted1 = ledger.getByTxHash(droppedRow1.txHash)!!
        assertEquals(BasePaymentStatus.FAILED, reverted1.status)
        assertTrue(reverted1.feeSpent)

        val openOrig2 = ledger.createSubmitting(signedUsdcRecordForA(nonce = BigInteger.valueOf(2L)))
        ledger.transition(openOrig2.txHash, BasePaymentStatus.PENDING)
        val droppedRepl2 = ledger.createReplacement(
            openOrig2.txHash,
            signedUsdcRecordForA(
                nonce = BigInteger.valueOf(2L),
                maxPriorityFeePerGas = BigInteger.valueOf(2_000_000L),
                maxFeePerGas = BigInteger.valueOf(24_000_000L)
            )
        )
        ledger.markDropped(droppedRepl2.txHash, "intrinsic gas too low", rebroadcastCount = 2, updatedAtMs = clockMs)
        assertEquals(BasePaymentStatus.DROPPED, ledger.getByTxHash(droppedRepl2.txHash)?.status)

        rpc.receipts[droppedRepl2.txHash] = receiptFor(droppedRepl2.txHash, status = 1)
        rpc.latestNonce = BigInteger.valueOf(3L)
        rpc.pendingNonce = BigInteger.valueOf(3L)
        engine.refresh().getOrThrow()

        assertEquals(BasePaymentStatus.CONFIRMED, ledger.getByTxHash(droppedRepl2.txHash)?.status)
        assertTrue(ledger.getByTxHash(droppedRepl2.txHash)!!.feeSpent)
        assertEquals(BasePaymentStatus.REPLACED, ledger.getByTxHash(openOrig2.txHash)?.status)
        assertEquals(droppedRepl2.txHash, ledger.getByTxHash(openOrig2.txHash)?.replacedByTxHash)
    }

    @Test
    fun sameHashRetryAfterConfirmedOrDroppedReturnsCleanRefusalWithoutException() = runBlocking {
        val rpc = FakeBaseRpc()

        var suppressMinedNonceQuery = false
        val ledger = object : BasePaymentLedger(db, nowMs = { clockMs }) {
            override fun getHighestOpenOrMinedNonce(address: String): BigInteger? =
                if (suppressMinedNonceQuery) null else super.getHighestOpenOrMinedNonce(address)
        }
        val engine = newEngine(rpc, ledger)

        val first = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending).record
        rpc.receipts[first.txHash] = receiptFor(first.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.CONFIRMED, ledger.getByTxHash(first.txHash)?.status)
        assertEquals(1, rpc.broadcastedRawTxs.size)

        rpc.pendingNonce = BigInteger.ZERO
        suppressMinedNonceQuery = true
        val dupOutcome = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        suppressMinedNonceQuery = false

        assertTrue("Expected clean Failed refusal, got $dupOutcome", dupOutcome is BaseSendOutcome.Failed)
        val dupFailed = dupOutcome as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.DUPLICATE_PAYMENT, dupFailed.reason)
        assertEquals(first.txHash, dupFailed.record?.txHash)
        assertEquals(1, rpc.broadcastedRawTxs.size)
        assertEquals(1, ledger.getAllPayments().size)
        assertEquals(BasePaymentStatus.CONFIRMED, ledger.getByTxHash(first.txHash)?.status)

        rpc.pendingNonce = BigInteger.ONE
        val droppedRec = ledger.createSubmitting(signedUsdcRecordForA(nonce = BigInteger.ONE))
        ledger.markDropped(droppedRec.txHash, "intrinsic gas too low", rebroadcastCount = 2, updatedAtMs = clockMs)
        val dupDroppedOutcome = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(dupDroppedOutcome is BaseSendOutcome.Failed)
        assertEquals(BaseSendFailureReason.DUPLICATE_PAYMENT, (dupDroppedOutcome as BaseSendOutcome.Failed).reason)
        assertEquals(1, rpc.broadcastedRawTxs.size)
        assertEquals(BasePaymentStatus.DROPPED, ledger.getByTxHash(droppedRec.txHash)?.status)
    }

    @Test
    fun laggingReplicaNonceAfterConfirmationDoesNotReuseMinedNonce() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(pendingNonce = BigInteger.ZERO, latestNonce = BigInteger.ZERO)
        val engine = newEngine(rpc, ledger)

        val first = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending).record
        assertEquals(BigInteger.ZERO, first.nonce)
        rpc.receipts[first.txHash] = receiptFor(first.txHash, status = 1)
        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.CONFIRMED, ledger.getByTxHash(first.txHash)?.status)

        rpc.pendingNonce = BigInteger.ZERO
        rpc.latestNonce = BigInteger.ZERO
        val second = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue("Expected second send to succeed at nonce 1, got $second", second is BaseSendOutcome.Pending)
        val secondRec = (second as BaseSendOutcome.Pending).record
        assertEquals(BigInteger.ONE, secondRec.nonce)
        assertNotEquals(first.txHash, secondRec.txHash)

        rpc.receipts[secondRec.txHash] = receiptFor(secondRec.txHash, status = 0)
        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.FAILED, ledger.getByTxHash(secondRec.txHash)?.status)
        assertTrue(ledger.getByTxHash(secondRec.txHash)!!.feeSpent)

        val third = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(third is BaseSendOutcome.Pending)
        assertEquals(BigInteger.valueOf(2L), (third as BaseSendOutcome.Pending).record.nonce)
    }

    @Test
    fun submittingRowOrNonceGapBlocksNewSendWithClearRefusal() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(pendingNonce = BigInteger.ZERO, latestNonce = BigInteger.ZERO)
        val engine = newEngine(rpc, ledger)

        rpc.sendRawTxHandler = { BaseSendRawTxResult.Ambiguous("connection reset") }
        val first = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(first is BaseSendOutcome.Checking)
        val firstRec = (first as BaseSendOutcome.Checking).record
        assertEquals(BasePaymentStatus.SUBMITTING, ledger.getByTxHash(firstRec.txHash)?.status)
        assertEquals(1, rpc.broadcastedRawTxs.size)

        val blockedBySubmitting = engine.sendPayment(RECIPIENT_DEAD, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(blockedBySubmitting is BaseSendOutcome.Failed)
        val failedSub = blockedBySubmitting as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.PREVIOUS_PAYMENT_PENDING, failedSub.reason)
        assertEquals(BaseWalletEngine.PREVIOUS_PAYMENT_PENDING_MESSAGE, failedSub.message)
        assertEquals(1, ledger.getAllPayments().size)

        rpc.receipts[firstRec.txHash] = receiptFor(firstRec.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        engine.refresh().getOrThrow()

        val gappedPending = ledger.createSubmitting(signedUsdcRecordForA(nonce = BigInteger.valueOf(5L)))
        ledger.transition(gappedPending.txHash, BasePaymentStatus.PENDING)
        rpc.txsByHash[gappedPending.txHash] = pendingTxFor(gappedPending)
        rpc.pendingNonce = BigInteger.valueOf(4L)
        rpc.latestNonce = BigInteger.valueOf(4L)
        val broadcastsBeforeGapSend = rpc.broadcastedRawTxs.size

        val blockedByGap = engine.sendPayment(RECIPIENT_DEAD, AssetAmount(AssetId.USDC_BASE, ONE_USDC))
        assertTrue(blockedByGap is BaseSendOutcome.Failed)
        assertEquals(BaseSendFailureReason.PREVIOUS_PAYMENT_PENDING, (blockedByGap as BaseSendOutcome.Failed).reason)
        assertEquals(BaseWalletEngine.PREVIOUS_PAYMENT_PENDING_MESSAGE, blockedByGap.message)
        assertEquals(broadcastsBeforeGapSend, rpc.broadcastedRawTxs.size)
        assertEquals(2, ledger.getAllPayments().size)
    }

    @Test
    fun underpricedReplacementUnlinksAndNextBumpStepsHigherEvenWhenBaseFeeFalls() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(
            baseFeeWei = BigInteger.valueOf(5_000_000L),
            priorityFeeWei = BigInteger.valueOf(1_000_000L)
        )
        val engine = newEngine(rpc, ledger)

        val orig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[orig.txHash] = pendingTxFor(orig)

        rpc.baseFeeWei = BigInteger.valueOf(20_000_000L)
        rpc.priorityFeeWei = BigInteger.valueOf(2_000_000L)
        clockMs += 60_000L
        engine.refresh().getOrThrow()

        var rejectedBumpHash: String? = null
        rpc.sendRawTxHandler = { raw ->
            rejectedBumpHash = txHashOf(raw)
            BaseSendRawTxResult.Rejected(
                reason = BaseTxRejectionReason.REPLACEMENT_UNDERPRICED,
                nonceConsumed = null,
                rpcErrorCode = -32000,
                rpcErrorMessage = "replacement transaction underpriced"
            )
        }
        clockMs += BaseWalletEngine.STUCK_BELOW_BASE_FEE_MS
        engine.refresh().getOrThrow()

        assertNotNull("Expected Bump 1 to be attempted", rejectedBumpHash)
        val repl1 = ledger.getByTxHash(rejectedBumpHash!!)!!
        assertEquals(BasePaymentStatus.FAILED, repl1.status)
        assertFalse(repl1.feeSpent)

        val origAfterReject = ledger.getByTxHash(orig.txHash)!!
        assertEquals(BasePaymentStatus.PENDING, origAfterReject.status)
        assertNull(origAfterReject.replacedByTxHash)
        assertEquals(repl1.maxFeePerGas, origAfterReject.underpricedMaxFeePerGas)
        assertEquals(repl1.maxPriorityFeePerGas, origAfterReject.underpricedPriorityFeePerGas)

        rpc.baseFeeWei = BigInteger.valueOf(5_000_000L)
        rpc.priorityFeeWei = BigInteger.valueOf(1_000_000L)
        rpc.sendRawTxHandler = { raw -> BaseSendRawTxResult.Accepted(txHashOf(raw)) }
        clockMs += 60_000L
        engine.refresh().getOrThrow()

        val origAfterBump2 = ledger.getByTxHash(orig.txHash)!!
        val repl2Hash = origAfterBump2.replacedByTxHash
        assertNotNull("Expected second bump to succeed and link from original", repl2Hash)
        assertNotEquals(repl1.txHash, repl2Hash)
        val repl2 = ledger.getByTxHash(repl2Hash!!)!!
        assertEquals(BasePaymentStatus.PENDING, repl2.status)
        assertEquals(orig.nonce, repl2.nonce)
        assertTrue(
            "Expected repl2.maxFeePerGas (${repl2.maxFeePerGas}) >= +10% over repl1 (${repl1.maxFeePerGas})",
            repl2.maxFeePerGas >= BasePaymentLedger.bumpFeeAtLeast10Percent(repl1.maxFeePerGas)
        )
        assertTrue(
            "Expected repl2.maxPriorityFeePerGas (${repl2.maxPriorityFeePerGas}) >= +10% over repl1 (${repl1.maxPriorityFeePerGas})",
            repl2.maxPriorityFeePerGas >= BasePaymentLedger.bumpFeeAtLeast10Percent(repl1.maxPriorityFeePerGas)
        )
        assertTrue(repl2.maxFeeWei <= BaseConstants.MAX_TOTAL_FEE_WEI)
    }

    @Test
    fun replicaLagGraceWindowRequiresThreeChecksOverTwentySecondsAndReceiptInWindowConfirms() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(pendingNonce = BigInteger.ZERO, latestNonce = BigInteger.ZERO)
        val engine = newEngine(rpc, ledger)

        val tx1 = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending).record
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE

        engine.refresh().getOrThrow()
        val afterObs1 = ledger.getByTxHash(tx1.txHash)!!
        assertEquals(BasePaymentStatus.PENDING, afterObs1.status)
        assertEquals(1, afterObs1.noncePassedChecks)
        assertEquals(clockMs, afterObs1.noncePassedSinceMs)

        clockMs += 12_000L
        engine.refresh().getOrThrow()
        val afterObs2 = ledger.getByTxHash(tx1.txHash)!!
        assertEquals(BasePaymentStatus.PENDING, afterObs2.status)
        assertEquals(2, afterObs2.noncePassedChecks)

        clockMs += 6_000L
        rpc.receipts[tx1.txHash] = receiptFor(tx1.txHash, status = 1)
        engine.refresh().getOrThrow()
        val confirmedTx1 = ledger.getByTxHash(tx1.txHash)!!
        assertEquals(BasePaymentStatus.CONFIRMED, confirmedTx1.status)
        assertTrue(confirmedTx1.feeSpent)
        assertEquals(0, confirmedTx1.noncePassedChecks)
        assertNull(confirmedTx1.noncePassedSinceMs)

        val tx2 = (engine.sendPayment(RECIPIENT_DEAD, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending).record
        assertEquals(BigInteger.ONE, tx2.nonce)
        rpc.latestNonce = BigInteger.valueOf(2L)
        rpc.pendingNonce = BigInteger.valueOf(2L)

        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.PENDING, ledger.getByTxHash(tx2.txHash)?.status)
        assertEquals(1, ledger.getByTxHash(tx2.txHash)?.noncePassedChecks)

        clockMs += 10_000L
        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.PENDING, ledger.getByTxHash(tx2.txHash)?.status)
        assertEquals(2, ledger.getByTxHash(tx2.txHash)?.noncePassedChecks)

        clockMs += 9_000L
        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.PENDING, ledger.getByTxHash(tx2.txHash)?.status)
        assertEquals(3, ledger.getByTxHash(tx2.txHash)?.noncePassedChecks)

        clockMs += 1_000L
        engine.refresh().getOrThrow()
        val replacedTx2 = ledger.getByTxHash(tx2.txHash)!!
        assertEquals(BasePaymentStatus.REPLACED, replacedTx2.status)
        assertFalse(replacedTx2.feeSpent)
        assertEquals(BaseWalletEngine.EXTERNAL_REPLACEMENT_DETAIL, replacedTx2.statusDetail)

        val tx3 = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending).record
        assertEquals(BigInteger.valueOf(2L), tx3.nonce)
        rpc.latestNonce = BigInteger.valueOf(3L)
        rpc.pendingNonce = BigInteger.valueOf(3L)

        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.PENDING, ledger.getByTxHash(tx3.txHash)?.status)
        clockMs += 10_000L
        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.PENDING, ledger.getByTxHash(tx3.txHash)?.status)
        clockMs += 10_000L
        engine.refresh().getOrThrow()
        assertEquals(BasePaymentStatus.REPLACED, ledger.getByTxHash(tx3.txHash)?.status)
    }

    @Test
    fun quoteFeeAndUsdcReferenceUseWorstCaseNonceSoSendMaxSucceedsAtNonce300() = runBlocking {
        val maxNonceSigned = seedProviderForA().useSeedBytes { entropy ->
            BaseKeyDerivation.useBaseSigningKey(entropy) { priv, addr ->
                BaseSigner.sign(
                    BaseSignRequest.EthSend(
                        recipient = RECIPIENT_V,
                        valueWei = BigInteger.ONE,
                        expectedFrom = addr,
                        nonce = BaseWalletEngine.QUOTE_MAX_NONCE,
                        maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                        maxFeePerGas = BigInteger.valueOf(11_000_000L),
                        gasLimit = BigInteger.valueOf(21_000L),
                        l1FeeCeilingWei = BigInteger.ZERO
                    ),
                    priv
                )
            }
        }
        assertTrue("Expected BaseSigner to accept QUOTE_MAX_NONCE", maxNonceSigned is BaseSignResult.Signed)
        val overMaxNonce = seedProviderForA().useSeedBytes { entropy ->
            BaseKeyDerivation.useBaseSigningKey(entropy) { priv, addr ->
                BaseSigner.sign(
                    BaseSignRequest.EthSend(
                        recipient = RECIPIENT_V,
                        valueWei = BigInteger.ONE,
                        expectedFrom = addr,
                        nonce = BaseWalletEngine.QUOTE_MAX_NONCE.add(BigInteger.ONE),
                        maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
                        maxFeePerGas = BigInteger.valueOf(11_000_000L),
                        gasLimit = BigInteger.valueOf(21_000L),
                        l1FeeCeilingWei = BigInteger.ZERO
                    ),
                    priv
                )
            }
        }
        assertEquals(BaseSignResult.Refused(BaseSignRefusal.INVALID_NONCE), overMaxNonce)

        val ethBalanceWei = BigInteger.valueOf(500_000_000_000_000L)
        val recordedL1Sizes = mutableListOf<Int>()
        val l1PerByteWei = BigInteger.valueOf(200_000_000_000L)
        val rpc = FakeBaseRpc(
            ethBalanceWei = ethBalanceWei,
            usdcBalanceUnits = HUNDRED_USDC,
            pendingNonce = BigInteger.valueOf(300L),
            latestNonce = BigInteger.valueOf(300L)
        ).apply {
            l1UpperBoundCalculator = { sizeBytes ->
                recordedL1Sizes += sizeBytes
                BigInteger.valueOf(sizeBytes.toLong()).multiply(l1PerByteWei)
            }
        }
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val engine = newEngine(rpc, ledger)

        val ethQuote = engine.quoteFee(AssetId.ETH_BASE, RECIPIENT_V, ethBalanceWei).getOrThrow()
        val usdcRefQuote = engine.quoteUsdcReferenceFee().getOrThrow()
        assertEquals(2, recordedL1Sizes.size)
        val quotedEthTxSize = recordedL1Sizes[0]
        val quotedUsdcRefTxSize = recordedL1Sizes[1]

        val evaluation = BaseSendModel.evaluate(
            asset = AssetId.ETH_BASE,
            amountInput = BaseSendAmountInput.Max,
            ethBalance = AssetAmount(AssetId.ETH_BASE, ethBalanceWei),
            usdcBalance = AssetAmount(AssetId.USDC_BASE, HUNDRED_USDC),
            feeQuote = ethQuote,
            prices = null,
            usdcFeeQuote = usdcRefQuote,
            sendKind = BaseSendKind.TIP
        )
        assertTrue("Expected send-max evaluation to be sendable", evaluation.canSend)
        val maxEth = evaluation.amountToSend!!
        assertTrue(maxEth.isPositive)

        val ethOutcome = engine.sendPayment(
            toAddress = RECIPIENT_V,
            amount = maxEth,
            kind = BaseSendKind.TIP
        )
        assertTrue(
            "Expected send-max from quoteFee to succeed at nonce 300, got $ethOutcome",
            ethOutcome is BaseSendOutcome.Pending
        )
        val sentEth = (ethOutcome as BaseSendOutcome.Pending).record
        assertEquals(BigInteger.valueOf(300L), sentEth.nonce)
        assertEquals(maxEth.units, sentEth.amountUnits)
        assertEquals(4, recordedL1Sizes.size)
        assertTrue(
            "quoteFee unsigned size ($quotedEthTxSize) must exceed nonce-300 size (${recordedL1Sizes[2]})",
            quotedEthTxSize > recordedL1Sizes[2]
        )
        assertTrue(
            "quoteUsdcReferenceFee unsigned size ($quotedUsdcRefTxSize) must exceed nonce-300 size (${recordedL1Sizes[3]})",
            quotedUsdcRefTxSize > recordedL1Sizes[3]
        )
        assertTrue(
            "quoteFee ceiling (${ethQuote.feeCeilingWei}) must be >= sendPayment maxFeeWei (${sentEth.maxFeeWei})",
            ethQuote.feeCeilingWei >= sentEth.maxFeeWei
        )

        val db2 = BaseDatabase.createInMemoryForTests(context)
        try {
            val usdcL1Sizes = mutableListOf<Int>()
            val rpc2 = FakeBaseRpc(
                ethBalanceWei = BigInteger.ZERO,
                usdcBalanceUnits = HUNDRED_USDC,
                pendingNonce = BigInteger.valueOf(300L),
                latestNonce = BigInteger.valueOf(300L)
            ).apply {
                l1UpperBoundCalculator = { sizeBytes ->
                    usdcL1Sizes += sizeBytes
                    BigInteger.valueOf(sizeBytes.toLong()).multiply(l1PerByteWei)
                }
            }
            val engine2 = newEngine(rpc2, BasePaymentLedger(db2, nowMs = { clockMs }))
            val usdcQuote = engine2.quoteFee(AssetId.USDC_BASE, RECIPIENT_V, HUNDRED_USDC).getOrThrow()
            rpc2.ethBalanceWei = usdcQuote.feeCeilingWei

            val usdcEval = BaseSendModel.evaluate(
                asset = AssetId.USDC_BASE,
                amountInput = BaseSendAmountInput.Max,
                ethBalance = usdcQuote.feeCeiling,
                usdcBalance = AssetAmount(AssetId.USDC_BASE, HUNDRED_USDC),
                feeQuote = usdcQuote
            )
            assertTrue(usdcEval.canSend)
            val usdcOutcome = engine2.sendPayment(RECIPIENT_V, usdcEval.amountToSend!!)
            assertTrue(
                "Expected USDC send-max at exact quoted ETH ceiling to succeed at nonce 300, got $usdcOutcome",
                usdcOutcome is BaseSendOutcome.Pending
            )
            val sentUsdc = (usdcOutcome as BaseSendOutcome.Pending).record
            assertEquals(BigInteger.valueOf(300L), sentUsdc.nonce)
            assertEquals(2, usdcL1Sizes.size)
            assertTrue(usdcL1Sizes[0] > usdcL1Sizes[1])
            assertTrue(usdcQuote.feeCeilingWei >= sentUsdc.maxFeeWei)
        } finally {
            runCatching { db2.close() }
        }
    }
}
