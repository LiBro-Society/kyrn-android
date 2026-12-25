package app.kyrn.base

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigInteger
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BaseWalletQuoteCancelFeeTest {
    private companion object {
        const val ENTROPY_A_HEX = "0x68a79eaca2324873eacc50cb9c6eca8cc68ea5d936f98787c60c7ebc74e6ce7c"
        const val ADDR_A = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val KEY_B_HEX = "0x1053fae1b3ac64f178bcc21026fd06a3f4544ec2f35338b001f02d1d8efa3d5f"
        const val ADDR_B = "0xF278cF59F82eDcf871d630F28EcC8056f25C1cdb"
        const val RECIPIENT_V = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        const val RECIPIENT_DEAD = "0x000000000000000000000000000000000000dEaD"
        val ONE_ETH = BigInteger("1000000000000000000")
        val ONE_USDC = BigInteger.valueOf(1_000_000L)
        val FIVE_USDC = BigInteger.valueOf(5_000_000L)
        val HUNDRED_USDC = BigInteger.valueOf(100_000_000L)
    }

    private lateinit var context: Context
    private lateinit var db: BaseDatabase
    private var clockMs: Long = 1_000_000L
    private lateinit var seedReads: AtomicInteger

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.removePrefix("0x")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun txHashOf(rawTx: ByteArray): String =
        "0x" + Keccak.keccak256(rawTx).joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun countingSeedProviderForA(): BaseSeedProvider {
        val master = hexToBytes(ENTROPY_A_HEX)
        return object : BaseSeedProvider {
            override fun <T> useSeedBytes(block: (ByteArray) -> T): T? {
                seedReads.incrementAndGet()
                val copy = master.copyOf()
                return try {
                    block(copy)
                } finally {
                    copy.fill(0)
                }
            }
        }
    }

    private fun receiptFor(txHash: String, status: Int, to: String? = ADDR_A) =
        BaseTransactionReceipt(
            transactionHash = txHash,
            blockNumber = BigInteger.valueOf(25_000_000L),
            blockHash = "0x" + "11".repeat(32),
            from = ADDR_A,
            to = to,
            status = status,
            gasUsed = BigInteger.valueOf(21_000L)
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
        var baseFeeHandler: (() -> BigInteger)? = null
        var sendRawTxHandler: (ByteArray) -> BaseSendRawTxResult = { raw ->
            val hash = "0x" + Keccak.keccak256(raw).joinToString("") { "%02x".format(Locale.ROOT, it) }
            BaseSendRawTxResult.Accepted(hash)
        }

        override suspend fun chainId(): BigInteger = BaseConstants.CHAIN_ID_BIG
        override suspend fun ethBalance(address: String): BigInteger = ethBalanceWei
        override suspend fun usdcBalance(address: String): BigInteger = usdcBalanceUnits

        override suspend fun nonce(address: String, blockTag: BaseBlockTag): BigInteger =
            when (blockTag) {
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

        override suspend fun baseFeePerGas(): BigInteger = baseFeeHandler?.invoke() ?: baseFeeWei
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
        seedReads = AtomicInteger(0)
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
        addressProvider: () -> String? = { ADDR_A }
    ): BaseWalletEngine = BaseWalletEngine(
        ledger = ledger,
        rpc = rpc,
        seedProvider = countingSeedProviderForA(),
        addressProvider = addressProvider,
        nowMs = { clockMs }
    )

    private fun signedUsdcRecord(
        privateKeyHex: String? = null,
        fromAddr: String = ADDR_A,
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
        val req = BaseSignRequest.UsdcTransfer(
            recipient = toAddr,
            amountUnits = amountUnits,
            expectedFrom = fromAddr,
            nonce = nonce,
            maxPriorityFeePerGas = maxPriorityFeePerGas,
            maxFeePerGas = maxFeePerGas,
            gasLimit = gasLimit,
            l1FeeCeilingWei = l1FeeCeilingWei
        )
        val signed: BaseSignResult.Signed = requireNotNull(if (privateKeyHex != null) {
            val priv = hexToBytes(privateKeyHex)
            try {
                BaseSigner.sign(req, priv) as BaseSignResult.Signed
            } finally {
                priv.fill(0)
            }
        } else {
            val master = hexToBytes(ENTROPY_A_HEX)
            try {
                BaseKeyDerivation.useBaseSigningKey(master) { priv, _ ->
                    BaseSigner.sign(req, priv) as BaseSignResult.Signed
                }
            } finally {
                master.fill(0)
            }
        }) { "test signing key unavailable" }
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
    fun quoteCancelFeeMatchesCancelPaymentWithoutSigningWritingOrBroadcasting() = runTest {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(
            baseFeeWei = BigInteger.valueOf(5_000_000L),
            priorityFeeWei = BigInteger.valueOf(1_000_000L),
            l1UpperBoundWei = BigInteger.valueOf(1_000_000_000_000L)
        )
        val engine = newEngine(rpc, ledger)

        val orig0 = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, FIVE_USDC)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[orig0.txHash] = pendingTxFor(orig0)

        rpc.baseFeeWei = BigInteger.valueOf(1_000_000L)
        rpc.priorityFeeWei = BigInteger.valueOf(500_000L)
        val rowsBeforeA = ledger.getAllPayments()
        val broadcastsBeforeA = rpc.broadcastedRawTxs.size
        seedReads.set(0)

        val quoteA = engine.quoteCancelFee(orig0.txHash).getOrThrow()
        assertEquals("quoteCancelFee must never read the seed or sign", 0, seedReads.get())
        assertEquals("quoteCancelFee must not write to the ledger", rowsBeforeA, ledger.getAllPayments())
        assertEquals("quoteCancelFee must not broadcast", broadcastsBeforeA, rpc.broadcastedRawTxs.size)
        assertFalse(quoteA.overLimit)

        val cancelA = (engine.cancelPayment(orig0.txHash) as BaseSendOutcome.Pending).record
        assertEquals(quoteA.maxFeePerGas, cancelA.maxFeePerGas)
        assertEquals(quoteA.maxPriorityFeePerGas, cancelA.maxPriorityFeePerGas)
        assertEquals(quoteA.l1FeeCeilingWei, cancelA.l1FeeCeilingWei)
        assertEquals(quoteA.totalCeilingWei, cancelA.maxFeeWei)

        rpc.receipts[cancelA.txHash] = receiptFor(cancelA.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        engine.refresh().getOrThrow()

        rpc.baseFeeWei = BigInteger.valueOf(5_000_000L)
        rpc.priorityFeeWei = BigInteger.valueOf(1_000_000L)
        val orig1 = (engine.sendPayment(RECIPIENT_DEAD, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending).record
        val bump1 = signedUsdcRecord(
            toAddr = RECIPIENT_DEAD,
            amountUnits = ONE_USDC,
            nonce = BigInteger.ONE,
            maxPriorityFeePerGas = BigInteger.valueOf(4_000_000L),
            maxFeePerGas = BigInteger.valueOf(40_000_000L),
            createdAtMs = clockMs + 1_000L
        )
        ledger.createReplacement(orig1.txHash, bump1)
        ledger.transition(bump1.txHash, BasePaymentStatus.PENDING) {
            it.copy(
                underpricedMaxFeePerGas = BigInteger.valueOf(60_000_000L),
                underpricedPriorityFeePerGas = BigInteger.valueOf(5_000_000L)
            )
        }
        rpc.txsByHash[bump1.txHash] = pendingTxFor(bump1)

        rpc.baseFeeWei = BigInteger.valueOf(10_000_000L)
        rpc.priorityFeeWei = BigInteger.valueOf(2_000_000L)
        val rowsBeforeB = ledger.getAllPayments()
        val broadcastsBeforeB = rpc.broadcastedRawTxs.size
        seedReads.set(0)

        val quoteB = engine.quoteCancelFee(orig1.txHash).getOrThrow()
        assertEquals(0, seedReads.get())
        assertEquals(rowsBeforeB, ledger.getAllPayments())
        assertEquals(broadcastsBeforeB, rpc.broadcastedRawTxs.size)
        assertFalse(quoteB.overLimit)

        val cancelB = (engine.cancelPayment(orig1.txHash) as BaseSendOutcome.Pending).record
        assertEquals(quoteB.maxFeePerGas, cancelB.maxFeePerGas)
        assertEquals(quoteB.maxPriorityFeePerGas, cancelB.maxPriorityFeePerGas)
        assertEquals(quoteB.l1FeeCeilingWei, cancelB.l1FeeCeilingWei)
        assertEquals(quoteB.totalCeilingWei, cancelB.maxFeeWei)

        rpc.receipts[cancelB.txHash] = receiptFor(cancelB.txHash, status = 1)
        rpc.latestNonce = BigInteger.valueOf(2L)
        rpc.pendingNonce = BigInteger.valueOf(2L)
        engine.refresh().getOrThrow()

        rpc.baseFeeWei = BigInteger.valueOf(5_000_000L)
        rpc.priorityFeeWei = BigInteger.valueOf(1_000_000L)
        val orig2 = (engine.sendPayment(RECIPIENT_DEAD, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[orig2.txHash] = pendingTxFor(orig2)

        rpc.baseFeeWei = BigInteger.valueOf(50_000_000L)
        rpc.priorityFeeWei = BigInteger.valueOf(6_000_000L)
        val rowsBeforeC = ledger.getAllPayments()
        val broadcastsBeforeC = rpc.broadcastedRawTxs.size
        seedReads.set(0)

        val quoteC = engine.quoteCancelFee(orig2.txHash).getOrThrow()
        assertEquals(0, seedReads.get())
        assertEquals(rowsBeforeC, ledger.getAllPayments())
        assertEquals(broadcastsBeforeC, rpc.broadcastedRawTxs.size)

        val cancelC = (engine.cancelPayment(orig2.txHash) as BaseSendOutcome.Pending).record
        assertEquals(quoteC.maxFeePerGas, cancelC.maxFeePerGas)
        assertEquals(quoteC.maxPriorityFeePerGas, cancelC.maxPriorityFeePerGas)
        assertEquals(quoteC.l1FeeCeilingWei, cancelC.l1FeeCeilingWei)
        assertEquals(quoteC.totalCeilingWei, cancelC.maxFeeWei)
    }

    @Test
    fun quoteCancelFeeRejectsIneligibleRowsAndRpcFailuresWithZeroSideEffects() = runTest {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        assertTrue(engine.quoteCancelFee("0x" + "aa".repeat(32)).isFailure)
        assertTrue(engine.quoteCancelFee("not-a-hash").isFailure)

        val neverSent = ledger.createSubmitting(signedUsdcRecord(nonce = BigInteger.ZERO))
        assertTrue(engine.quoteCancelFee(neverSent.txHash).isFailure)

        val foreignRow = ledger.createSubmitting(
            signedUsdcRecord(privateKeyHex = KEY_B_HEX, fromAddr = ADDR_B, nonce = BigInteger.ZERO)
        )
        ledger.transition(foreignRow.txHash, BasePaymentStatus.PENDING)
        assertTrue(engine.quoteCancelFee(foreignRow.txHash).isFailure)

        ledger.transition(neverSent.txHash, BasePaymentStatus.PENDING)
        rpc.txsByHash[neverSent.txHash] = pendingTxFor(neverSent)

        rpc.baseFeeHandler = { throw BaseRpcUnavailableException("rpc down") }
        val rpcFail = engine.quoteCancelFee(neverSent.txHash)
        assertTrue(rpcFail.isFailure)
        assertTrue(rpcFail.exceptionOrNull() is BaseRpcUnavailableException)
        rpc.baseFeeHandler = null

        val unavailableEngine = newEngine(rpc, ledger, addressProvider = { null })
        assertTrue(unavailableEngine.quoteCancelFee(neverSent.txHash).isFailure)

        assertEquals(0, seedReads.get())
        assertEquals(0, rpc.broadcastedRawTxs.size)

        val openCancel = (engine.cancelPayment(neverSent.txHash) as BaseSendOutcome.Pending).record
        val rowsAfterCancel = ledger.getAllPayments()
        val broadcastsAfterCancel = rpc.broadcastedRawTxs.size
        seedReads.set(0)

        assertTrue(engine.quoteCancelFee(neverSent.txHash).isFailure)
        assertTrue(engine.quoteCancelFee(openCancel.txHash).isFailure)

        rpc.receipts[openCancel.txHash] = receiptFor(openCancel.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        engine.refresh().getOrThrow()
        assertTrue(engine.quoteCancelFee(neverSent.txHash).isFailure)
        assertTrue(engine.quoteCancelFee(openCancel.txHash).isFailure)

        assertEquals(0, seedReads.get())
        assertEquals(broadcastsAfterCancel, rpc.broadcastedRawTxs.size)
        assertEquals(rowsAfterCancel.size, ledger.getAllPayments().size)
    }

    @Test
    fun quoteCancelFeeAllowsUnresolvedDroppedAndRejectsResolvedDropped() = runTest {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        val dropped = ledger.createSubmitting(signedUsdcRecord(nonce = BigInteger.ZERO))
        ledger.markDropped(dropped.txHash, statusDetail = "dropped", rebroadcastCount = 1)

        val rowsBefore = ledger.getAllPayments()
        seedReads.set(0)
        val quoteResult = engine.quoteCancelFee(dropped.txHash)
        assertTrue("Expected unresolved DROPPED row to be quotable", quoteResult.isSuccess)
        assertEquals(0, seedReads.get())
        assertEquals(rowsBefore, ledger.getAllPayments())
        assertEquals(0, rpc.broadcastedRawTxs.size)

        val sibling = ledger.createSubmitting(
            signedUsdcRecord(
                toAddr = RECIPIENT_DEAD,
                amountUnits = FIVE_USDC,
                nonce = BigInteger.ZERO,
                createdAtMs = clockMs + 5_000L
            )
        )
        ledger.resolveNonceWinner(
            winningTxHash = sibling.txHash,
            winningStatus = BasePaymentStatus.CONFIRMED,
            feeSpent = true
        )
        assertTrue(engine.quoteCancelFee(dropped.txHash).isFailure)
        assertEquals(0, seedReads.get())
        assertEquals(0, rpc.broadcastedRawTxs.size)
    }

    @Test
    fun quoteCancelFeeMarksOverLimitWithoutSigningWritingOrBroadcasting() = runTest {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(
            baseFeeWei = BigInteger.valueOf(5_000_000L),
            priorityFeeWei = BigInteger.valueOf(1_000_000L),
            l1UpperBoundWei = BigInteger.valueOf(1_000_000_000_000L)
        )
        val engine = newEngine(rpc, ledger)

        val orig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, FIVE_USDC)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[orig.txHash] = pendingTxFor(orig)

        rpc.l1UpperBoundWei = BaseConstants.MAX_TOTAL_FEE_WEI
        val rowsBefore = ledger.getAllPayments()
        val broadcastsBefore = rpc.broadcastedRawTxs.size
        seedReads.set(0)

        val quote = engine.quoteCancelFee(orig.txHash).getOrThrow()
        assertTrue(quote.overLimit)
        assertTrue(quote.totalCeilingWei > BaseConstants.MAX_TOTAL_FEE_WEI)
        assertEquals(0, seedReads.get())
        assertEquals(rowsBefore, ledger.getAllPayments())
        assertEquals(broadcastsBefore, rpc.broadcastedRawTxs.size)

        val outcome = engine.cancelPayment(orig.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.FEES_TOO_HIGH, outcome.reason)
        assertEquals(BaseConstants.FEES_TOO_HIGH_MESSAGE, outcome.message)
        assertEquals(0, seedReads.get())
        assertEquals(rowsBefore, ledger.getAllPayments())
        assertEquals(broadcastsBefore, rpc.broadcastedRawTxs.size)
    }
}
