package app.kyrn.base

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigInteger
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BaseWalletCancelTest {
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

    private sealed class RlpNode {
        data class Bytes(val value: ByteArray) : RlpNode()
        data class ListNode(val items: List<RlpNode>) : RlpNode()
    }

    private data class DecodedEip1559Tx(
        val chainId: BigInteger,
        val nonce: BigInteger,
        val maxPriorityFeePerGas: BigInteger,
        val maxFeePerGas: BigInteger,
        val gasLimit: BigInteger,
        val toAddress: String,
        val valueWei: BigInteger,
        val data: ByteArray,
        val accessListSize: Int,
        val yParity: Int,
        val r32: ByteArray,
        val s32: ByteArray,
        val recoveredSender: String
    )

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.removePrefix("0x")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun txHashOf(rawTx: ByteArray): String =
        "0x" + Keccak.keccak256(rawTx).joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun decodeRlp(bytes: ByteArray, start: Int): Pair<RlpNode, Int> {
        val prefix = bytes[start].toInt() and 0xff
        return when {
            prefix <= 0x7f -> RlpNode.Bytes(byteArrayOf(prefix.toByte())) to (start + 1)
            prefix <= 0xb7 -> {
                val len = prefix - 0x80
                val from = start + 1
                RlpNode.Bytes(bytes.copyOfRange(from, from + len)) to (from + len)
            }
            prefix <= 0xbf -> {
                val lenOfLen = prefix - 0xb7
                var len = 0
                for (i in 0 until lenOfLen) {
                    len = (len shl 8) or (bytes[start + 1 + i].toInt() and 0xff)
                }
                val from = start + 1 + lenOfLen
                RlpNode.Bytes(bytes.copyOfRange(from, from + len)) to (from + len)
            }
            prefix <= 0xf7 -> {
                val len = prefix - 0xc0
                val end = start + 1 + len
                val items = mutableListOf<RlpNode>()
                var cursor = start + 1
                while (cursor < end) {
                    val (child, next) = decodeRlp(bytes, cursor)
                    items += child
                    cursor = next
                }
                require(cursor == end) { "RLP short list overran end" }
                RlpNode.ListNode(items) to end
            }
            else -> {
                val lenOfLen = prefix - 0xf7
                var len = 0
                for (i in 0 until lenOfLen) {
                    len = (len shl 8) or (bytes[start + 1 + i].toInt() and 0xff)
                }
                val bodyStart = start + 1 + lenOfLen
                val end = bodyStart + len
                val items = mutableListOf<RlpNode>()
                var cursor = bodyStart
                while (cursor < end) {
                    val (child, next) = decodeRlp(bytes, cursor)
                    items += child
                    cursor = next
                }
                require(cursor == end) { "RLP long list overran end" }
                RlpNode.ListNode(items) to end
            }
        }
    }

    private fun rlpBigInt(node: RlpNode): BigInteger {
        val bytes = (node as RlpNode.Bytes).value
        return if (bytes.isEmpty()) BigInteger.ZERO else BigInteger(1, bytes)
    }

    private fun leftPad32(bytes: ByteArray): ByteArray {
        require(bytes.size <= 32) { "Expected <= 32 bytes, got ${bytes.size}" }
        val out = ByteArray(32)
        System.arraycopy(bytes, 0, out, 32 - bytes.size, bytes.size)
        return out
    }

    private fun decodeSignedEip1559(rawTx: ByteArray): DecodedEip1559Tx {
        assertTrue("Expected non-empty EIP-1559 tx", rawTx.isNotEmpty())
        assertEquals(0x02, rawTx[0].toInt() and 0xff)
        val (root, end) = decodeRlp(rawTx, 1)
        assertEquals(rawTx.size, end)
        val items = (root as RlpNode.ListNode).items
        assertEquals(12, items.size)

        val chainId = rlpBigInt(items[0])
        val nonce = rlpBigInt(items[1])
        val maxPriority = rlpBigInt(items[2])
        val maxFee = rlpBigInt(items[3])
        val gasLimit = rlpBigInt(items[4])
        val toBytes = (items[5] as RlpNode.Bytes).value
        assertEquals(Eip55.ADDRESS_BYTES, toBytes.size)
        val toAddress = Eip55.checksum(toBytes)
        val valueWei = rlpBigInt(items[6])
        val data = (items[7] as RlpNode.Bytes).value
        val accessList = (items[8] as RlpNode.ListNode).items
        val yParity = rlpBigInt(items[9]).toInt()
        val r32 = leftPad32((items[10] as RlpNode.Bytes).value)
        val s32 = leftPad32((items[11] as RlpNode.Bytes).value)

        val unsigned = BaseSigner.encodeUnsignedEip1559(
            chainId = chainId,
            nonce = nonce,
            maxPriorityFeePerGas = maxPriority,
            maxFeePerGas = maxFee,
            gasLimit = gasLimit,
            to20 = toBytes,
            valueWei = valueWei,
            data = data
        )
        val digest = Keccak.keccak256(unsigned)
        val recovered = BaseSigner.recoverAddressFromDigest(digest, r32, s32, yParity)
        assertNotNull("Expected valid signature recovery", recovered)

        return DecodedEip1559Tx(
            chainId = chainId,
            nonce = nonce,
            maxPriorityFeePerGas = maxPriority,
            maxFeePerGas = maxFee,
            gasLimit = gasLimit,
            toAddress = toAddress,
            valueWei = valueWei,
            data = data,
            accessListSize = accessList.size,
            yParity = yParity,
            r32 = r32,
            s32 = s32,
            recoveredSender = recovered!!
        )
    }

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
        var nonceHandler: ((String, BaseBlockTag) -> BigInteger)? = null
        var baseFeeHandler: (() -> BigInteger)? = null
        var priorityFeeHandler: (() -> BigInteger)? = null
        var l1UpperBoundHandler: ((Int) -> BigInteger)? = null
        var receiptHandler: ((String) -> BaseTransactionReceipt?)? = null
        var sendRawTxHandler: (ByteArray) -> BaseSendRawTxResult = { raw ->
            val hash = "0x" + Keccak.keccak256(raw).joinToString("") { "%02x".format(Locale.ROOT, it) }
            BaseSendRawTxResult.Accepted(hash)
        }

        override suspend fun chainId(): BigInteger = BaseConstants.CHAIN_ID_BIG
        override suspend fun ethBalance(address: String): BigInteger = ethBalanceWei
        override suspend fun usdcBalance(address: String): BigInteger = usdcBalanceUnits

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

        override suspend fun baseFeePerGas(): BigInteger = baseFeeHandler?.invoke() ?: baseFeeWei
        override suspend fun maxPriorityFeePerGas(): BigInteger = priorityFeeHandler?.invoke() ?: priorityFeeWei
        override suspend fun l1FeeUpperBound(unsignedTxSizeBytes: Int): BigInteger =
            l1UpperBoundHandler?.invoke(unsignedTxSizeBytes) ?: l1UpperBoundWei
        override suspend fun l1Fee(unsignedTxBytes: ByteArray): BigInteger = l1FallbackWei

        override suspend fun sendRawTransaction(rawTx: ByteArray): BaseSendRawTxResult {
            broadcastedRawTxs += rawTx.copyOf()
            return sendRawTxHandler(rawTx)
        }

        override suspend fun transactionReceipt(txHash: String): BaseTransactionReceipt? =
            if (receiptHandler != null) {
                receiptHandler!!.invoke(txHash)
            } else {
                receipts[txHash.lowercase(Locale.ROOT)]
            }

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
        addressProvider: () -> String? = { ADDR_A }
    ): BaseWalletEngine = BaseWalletEngine(
        ledger = ledger,
        rpc = rpc,
        seedProvider = seedProviderForA(),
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
        val signed = if (privateKeyHex != null) {
            val priv = hexToBytes(privateKeyHex)
            try {
                BaseSigner.sign(req, priv) as BaseSignResult.Signed
            } finally {
                priv.fill(0)
            }
        } else {
            seedProviderForA().useSeedBytes { entropy ->
                BaseKeyDerivation.useBaseSigningKey(entropy) { priv, _ ->
                    BaseSigner.sign(req, priv) as BaseSignResult.Signed
                }
            }!!
        }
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
    fun sendPaymentRefusesCancelKindWithInvalidAmountAndZeroBroadcasts() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        val nonZero = engine.sendPayment(
            toAddress = ADDR_A,
            amount = AssetAmount(AssetId.ETH_BASE, BigInteger.ONE),
            kind = BaseSendKind.CANCEL
        ) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.INVALID_AMOUNT, nonZero.reason)
        assertEquals(BaseWalletEngine.CANCEL_VIA_SEND_MESSAGE, nonZero.message)

        val zero = engine.sendPayment(
            toAddress = ADDR_A,
            amount = AssetAmount(AssetId.ETH_BASE, BigInteger.ZERO),
            kind = BaseSendKind.CANCEL
        ) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.INVALID_AMOUNT, zero.reason)
        assertEquals(BaseWalletEngine.CANCEL_VIA_SEND_MESSAGE, zero.message)

        assertTrue(rpc.broadcastedRawTxs.isEmpty())
        assertTrue(ledger.getAllPayments().isEmpty())
    }

    @Test
    fun cancelSignsZeroValueSelfSendWithBumpedFeesWritesBeforeBroadcastAndDecodesSignedTx() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(
            baseFeeWei = BigInteger.valueOf(5_000_000L),
            priorityFeeWei = BigInteger.valueOf(1_000_000L),
            l1UpperBoundWei = BigInteger.valueOf(1_000_000_000_000L)
        )
        val engine = newEngine(rpc, ledger)

        val orig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, FIVE_USDC)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[orig.txHash] = pendingTxFor(orig)
        assertEquals(BigInteger.ZERO, orig.nonce)
        assertEquals(BigInteger.valueOf(11_000_000L), orig.maxFeePerGas)
        assertEquals(BigInteger.valueOf(1_000_000L), orig.maxPriorityFeePerGas)

        rpc.baseFeeWei = BigInteger.valueOf(1_000_000L)
        rpc.priorityFeeWei = BigInteger.valueOf(500_000L)
        var rowSeenBeforeBroadcast: BasePaymentRecord? = null
        rpc.sendRawTxHandler = { raw ->
            val hash = txHashOf(raw)
            val stored = ledger.getByTxHash(hash)
            rowSeenBeforeBroadcast = stored
            assertNotNull("CANCEL row must be written in SUBMITTING before broadcast", stored)
            assertEquals(BasePaymentStatus.SUBMITTING, stored!!.status)
            assertEquals(BaseSendKind.CANCEL, stored.kind)
            assertEquals(AssetId.ETH_BASE, stored.asset)
            assertEquals(BigInteger.ZERO, stored.amountUnits)
            assertEquals(ADDR_A, stored.fromAddr)
            assertEquals(ADDR_A, stored.toAddr)
            assertEquals(orig.txHash, stored.cancelOfTxHash)
            assertArrayEquals(raw, stored.rawTxBytes())
            BaseSendRawTxResult.Accepted(hash)
        }

        val cancelOutcome = engine.cancelPayment(orig.txHash)
        assertTrue("Expected Pending cancel outcome, got $cancelOutcome", cancelOutcome is BaseSendOutcome.Pending)
        val cancelRec = (cancelOutcome as BaseSendOutcome.Pending).record
        assertNotNull(rowSeenBeforeBroadcast)
        assertEquals(rowSeenBeforeBroadcast!!.txHash, cancelRec.txHash)
        assertEquals(BasePaymentStatus.PENDING, cancelRec.status)
        assertTrue(cancelRec.everBroadcast)
        assertEquals(BaseSendKind.CANCEL, cancelRec.kind)
        assertEquals(AssetId.ETH_BASE, cancelRec.asset)
        assertEquals(BigInteger.ZERO, cancelRec.amountUnits)
        assertEquals(ADDR_A, cancelRec.toAddr)
        assertEquals(orig.nonce, cancelRec.nonce)
        assertEquals(orig.txHash, cancelRec.cancelOfTxHash)
        assertEquals(BaseConstants.ETH_SEND_MIN_GAS_LIMIT, cancelRec.gasLimit)
        assertEquals(BigInteger.valueOf(1_125_000L), cancelRec.maxPriorityFeePerGas)
        assertEquals(BigInteger.valueOf(12_375_000L), cancelRec.maxFeePerGas)
        assertTrue(cancelRec.maxFeeWei <= BaseConstants.MAX_TOTAL_FEE_WEI)

        val decoded = decodeSignedEip1559(rpc.broadcastedRawTxs.last())
        assertEquals(BaseConstants.CHAIN_ID_BIG, decoded.chainId)
        assertEquals(BigInteger.ZERO, decoded.nonce)
        assertEquals(BigInteger.valueOf(1_125_000L), decoded.maxPriorityFeePerGas)
        assertEquals(BigInteger.valueOf(12_375_000L), decoded.maxFeePerGas)
        assertEquals(BaseConstants.ETH_SEND_MIN_GAS_LIMIT, decoded.gasLimit)
        assertEquals(ADDR_A, decoded.toAddress)
        assertEquals(BigInteger.ZERO, decoded.valueWei)
        assertEquals(0, decoded.data.size)
        assertEquals(0, decoded.accessListSize)
        assertEquals(ADDR_A, decoded.recoveredSender)

        rpc.receipts[cancelRec.txHash] = receiptFor(cancelRec.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        engine.refresh().getOrThrow()

        rpc.sendRawTxHandler = { raw -> BaseSendRawTxResult.Accepted(txHashOf(raw)) }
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
        ledger.transition(bump1.txHash, BasePaymentStatus.PENDING)
        rpc.txsByHash[bump1.txHash] = pendingTxFor(bump1)

        rpc.baseFeeWei = BigInteger.valueOf(10_000_000L)
        rpc.priorityFeeWei = BigInteger.valueOf(2_000_000L)
        val cancel1 = (engine.cancelPayment(orig1.txHash) as BaseSendOutcome.Pending).record
        assertEquals(BigInteger.valueOf(4_500_000L), cancel1.maxPriorityFeePerGas)
        assertEquals(BigInteger.valueOf(45_000_000L), cancel1.maxFeePerGas)

        rpc.receipts[cancel1.txHash] = receiptFor(cancel1.txHash, status = 1)
        rpc.latestNonce = BigInteger.valueOf(2L)
        rpc.pendingNonce = BigInteger.valueOf(2L)
        engine.refresh().getOrThrow()

        rpc.baseFeeWei = BigInteger.valueOf(5_000_000L)
        rpc.priorityFeeWei = BigInteger.valueOf(1_000_000L)
        val orig2 = (engine.sendPayment(RECIPIENT_DEAD, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[orig2.txHash] = pendingTxFor(orig2)

        rpc.baseFeeWei = BigInteger.valueOf(50_000_000L)
        rpc.priorityFeeWei = BigInteger.valueOf(6_000_000L)
        val cancel2 = (engine.cancelPayment(orig2.txHash) as BaseSendOutcome.Pending).record
        assertEquals(BigInteger.valueOf(6_000_000L), cancel2.maxPriorityFeePerGas)
        assertEquals(BigInteger.valueOf(106_000_000L), cancel2.maxFeePerGas)
    }

    @Test
    fun cancelRefusesNeverBroadcastMinedNonceForeignConfirmedCancelDuplicateAndRpcErrors() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        val missing = engine.cancelPayment("0x" + "aa".repeat(32)) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.CANNOT_CANCEL, missing.reason)
        assertEquals(BaseCancelPolicy.PAYMENT_NOT_FOUND_MESSAGE, missing.message)

        val malformed = engine.cancelPayment("not-a-tx-hash") as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.CANNOT_CANCEL, malformed.reason)

        val neverSent = ledger.createSubmitting(signedUsdcRecord(nonce = BigInteger.ZERO))
        assertFalse(neverSent.everBroadcast)
        val neverSentOutcome = engine.cancelPayment(neverSent.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.CANNOT_CANCEL, neverSentOutcome.reason)
        assertEquals(BaseCancelPolicy.NEVER_BROADCAST_MESSAGE, neverSentOutcome.message)
        assertEquals(0, rpc.broadcastedRawTxs.size)
        assertFalse(ledger.getByTxHash(neverSent.txHash)!!.everBroadcast)

        val foreignRow = ledger.createSubmitting(
            signedUsdcRecord(
                privateKeyHex = KEY_B_HEX,
                fromAddr = ADDR_B,
                nonce = BigInteger.ZERO
            )
        )
        ledger.transition(foreignRow.txHash, BasePaymentStatus.PENDING)
        val foreignOutcome = engine.cancelPayment(foreignRow.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.CANNOT_CANCEL, foreignOutcome.reason)
        assertEquals(BaseCancelPolicy.NOT_OWN_PAYMENT_MESSAGE, foreignOutcome.message)
        assertEquals(0, rpc.broadcastedRawTxs.size)

        ledger.transition(neverSent.txHash, BasePaymentStatus.PENDING)
        rpc.txsByHash[neverSent.txHash] = pendingTxFor(neverSent)

        rpc.latestNonce = BigInteger.ONE
        val nonceUsedOutcome = engine.cancelPayment(neverSent.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.CANNOT_CANCEL, nonceUsedOutcome.reason)
        assertEquals(BaseCancelPolicy.NONCE_ALREADY_USED_MESSAGE, nonceUsedOutcome.message)
        assertEquals(0, rpc.broadcastedRawTxs.size)
        assertEquals(1, ledger.getPaymentsForAddress(ADDR_A).size)
        rpc.latestNonce = BigInteger.ZERO

        rpc.nonceHandler = { _, tag ->
            if (tag == BaseBlockTag.LATEST) throw BaseRpcUnavailableException("node unreachable")
            rpc.pendingNonce
        }
        val nonceRpcFail = engine.cancelPayment(neverSent.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.RPC_UNAVAILABLE, nonceRpcFail.reason)
        assertEquals(0, rpc.broadcastedRawTxs.size)
        rpc.nonceHandler = null

        rpc.baseFeeHandler = { throw BaseRpcUnavailableException("fee endpoint down") }
        val feeQuoteFail = engine.cancelPayment(neverSent.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.FEE_QUOTE_UNAVAILABLE, feeQuoteFail.reason)
        assertEquals(0, rpc.broadcastedRawTxs.size)
        rpc.baseFeeHandler = null

        val openCancel = (engine.cancelPayment(neverSent.txHash) as BaseSendOutcome.Pending).record
        assertEquals(1, rpc.broadcastedRawTxs.size)

        val cancelTheCancel = engine.cancelPayment(openCancel.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.CANNOT_CANCEL, cancelTheCancel.reason)
        assertEquals(BaseCancelPolicy.CANNOT_CANCEL_A_CANCEL_MESSAGE, cancelTheCancel.message)

        val secondCancel = engine.cancelPayment(neverSent.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.CANNOT_CANCEL, secondCancel.reason)
        assertEquals(BaseCancelPolicy.CANCEL_ALREADY_OPEN_MESSAGE, secondCancel.message)
        assertEquals(1, rpc.broadcastedRawTxs.size)

        rpc.receipts[openCancel.txHash] = receiptFor(openCancel.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        engine.refresh().getOrThrow()
        val confirmedCancelOutcome = engine.cancelPayment(neverSent.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.CANNOT_CANCEL, confirmedCancelOutcome.reason)
        assertEquals(BaseCancelPolicy.ALREADY_CONFIRMED_OR_REPLACED_MESSAGE, confirmedCancelOutcome.message)

        val pending1 = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending).record
        val broadcastsBefore = rpc.broadcastedRawTxs.size
        rpc.receipts[pending1.txHash] = receiptFor(pending1.txHash, status = 1)
        val justConfirmed = engine.cancelPayment(pending1.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.CANNOT_CANCEL, justConfirmed.reason)
        assertEquals(BaseCancelPolicy.ALREADY_CONFIRMED_OR_REPLACED_MESSAGE, justConfirmed.message)
        assertEquals(broadcastsBefore, rpc.broadcastedRawTxs.size)
        assertEquals(BasePaymentStatus.CONFIRMED, ledger.getByTxHash(pending1.txHash)?.status)
    }

    @Test
    fun cancelRefusesOverCeilingFeeAndInsufficientAvailableEth() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(
            ethBalanceWei = ONE_ETH,
            baseFeeWei = BigInteger.valueOf(5_000_000L),
            priorityFeeWei = BigInteger.valueOf(1_000_000L),
            l1UpperBoundWei = BigInteger.valueOf(1_000_000_000_000L)
        )
        val engine = newEngine(rpc, ledger)

        val ethPrincipal = BigInteger("10000000000000000")
        val orig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.ETH_BASE, ethPrincipal)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[orig.txHash] = pendingTxFor(orig)
        val broadcastsAfterOrig = rpc.broadcastedRawTxs.size

        rpc.l1UpperBoundWei = BaseConstants.MAX_TOTAL_FEE_WEI
        val tooHigh = engine.cancelPayment(orig.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.FEES_TOO_HIGH, tooHigh.reason)
        assertEquals(BaseConstants.FEES_TOO_HIGH_MESSAGE, tooHigh.message)
        assertEquals(broadcastsAfterOrig, rpc.broadcastedRawTxs.size)
        assertEquals(1, ledger.getPaymentsForAddress(ADDR_A).size)

        rpc.l1UpperBoundWei = BigInteger.valueOf(1_000_000_000_000L)
        val expectedCancelMaxFee = BasePaymentLedger.bumpCancelFee(orig.maxFeePerGas)
        val expectedCancelFeeCeiling = BaseConstants.ETH_SEND_MIN_GAS_LIMIT
            .multiply(expectedCancelMaxFee)
            .add(rpc.l1UpperBoundWei)
        val exactRequiredEth = ethPrincipal.add(orig.maxFeeWei).add(expectedCancelFeeCeiling)

        rpc.ethBalanceWei = exactRequiredEth.subtract(BigInteger.ONE)
        val shortEth = engine.cancelPayment(orig.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.INSUFFICIENT_ETH_FOR_FEE, shortEth.reason)
        assertEquals(broadcastsAfterOrig, rpc.broadcastedRawTxs.size)
        assertEquals(1, ledger.getPaymentsForAddress(ADDR_A).size)

        rpc.ethBalanceWei = exactRequiredEth
        val ok = engine.cancelPayment(orig.txHash)
        assertTrue("Expected Pending cancel at exact ETH balance, got $ok", ok is BaseSendOutcome.Pending)
        assertEquals(broadcastsAfterOrig + 1, rpc.broadcastedRawTxs.size)
    }

    @Test
    fun cancelAllowedForUnresolvedDroppedRowAndResolvingMarksDroppedReplacedAsCancelled() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        val original = ledger.createSubmitting(signedUsdcRecord(nonce = BigInteger.ZERO))
        val dropped = ledger.markDropped(
            droppedTxHash = original.txHash,
            statusDetail = "intrinsic gas too low",
            rebroadcastCount = 2,
            updatedAtMs = clockMs + 31L * 60_000L
        )
        assertEquals(BasePaymentStatus.DROPPED, dropped.status)
        assertTrue(BaseCancelPolicy.canOfferCancel(dropped, ADDR_A, listOf(dropped)))

        val cancelOutcome = engine.cancelPayment(dropped.txHash)
        assertTrue("Expected Pending cancel for unresolved DROPPED row, got $cancelOutcome", cancelOutcome is BaseSendOutcome.Pending)
        val cancelRec = (cancelOutcome as BaseSendOutcome.Pending).record
        assertEquals(BaseSendKind.CANCEL, cancelRec.kind)
        assertEquals(dropped.txHash, cancelRec.cancelOfTxHash)
        assertEquals(BigInteger.ZERO, cancelRec.nonce)

        rpc.receipts[cancelRec.txHash] = receiptFor(cancelRec.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        engine.refresh().getOrThrow()

        val finalOrig = ledger.getByTxHash(dropped.txHash)!!
        val finalCancel = ledger.getByTxHash(cancelRec.txHash)!!
        assertEquals(BasePaymentStatus.CONFIRMED, finalCancel.status)
        assertTrue(finalCancel.feeSpent)
        assertEquals(BasePaymentStatus.REPLACED, finalOrig.status)
        assertEquals(finalCancel.txHash, finalOrig.replacedByTxHash)
        assertFalse(finalOrig.feeSpent)
        assertEquals(
            BasePaymentLabels.CANCELLED_LABEL,
            BasePaymentLabels.statusLabel(finalOrig, listOf(finalOrig, finalCancel))
        )
        assertTrue(ledger.getUnresolvedDroppedPaymentsForAddress(ADDR_A).isEmpty())
    }

    @Test
    fun secondCancelAfterDroppedCancelOutbidsItInsteadOfRepeatingIt() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        val original = ledger.createSubmitting(signedUsdcRecord(nonce = BigInteger.ZERO))
        val dropped = ledger.markDropped(
            droppedTxHash = original.txHash,
            statusDetail = "intrinsic gas too low",
            rebroadcastCount = 2,
            updatedAtMs = clockMs + 31L * 60_000L
        )

        rpc.sendRawTxHandler = {
            BaseSendRawTxResult.Rejected(
                reason = BaseTxRejectionReason.INSUFFICIENT_FUNDS,
                nonceConsumed = null,
                rpcErrorCode = -32000,
                rpcErrorMessage = "insufficient funds"
            )
        }
        val first = engine.cancelPayment(dropped.txHash)
        assertTrue("Expected Checking for first cancel, got $first", first is BaseSendOutcome.Checking)
        val cancel1 = (first as BaseSendOutcome.Checking).record
        assertEquals(BigInteger.valueOf(12_375_000L), cancel1.maxFeePerGas)
        assertEquals(BigInteger.valueOf(1_125_000L), cancel1.maxPriorityFeePerGas)
        val droppedCancel = ledger.markDropped(
            droppedTxHash = cancel1.txHash,
            statusDetail = "insufficient funds",
            rebroadcastCount = 2,
            updatedAtMs = clockMs + 62L * 60_000L
        )
        assertEquals(BasePaymentStatus.DROPPED, droppedCancel.status)

        rpc.sendRawTxHandler = { raw ->
            BaseSendRawTxResult.Accepted(
                "0x" + Keccak.keccak256(raw).joinToString("") { "%02x".format(Locale.ROOT, it) }
            )
        }
        val second = engine.cancelPayment(dropped.txHash)
        assertTrue("Expected Pending second cancel, got $second", second is BaseSendOutcome.Pending)
        val cancel2 = (second as BaseSendOutcome.Pending).record
        assertTrue(cancel2.txHash != cancel1.txHash)
        assertEquals(BigInteger.valueOf(13_921_875L), cancel2.maxFeePerGas)
        assertEquals(BigInteger.valueOf(1_265_625L), cancel2.maxPriorityFeePerGas)
        assertEquals(dropped.txHash, cancel2.cancelOfTxHash)
    }

    @Test
    fun cancelMinedAndOriginalMinedResolutionAndPendingBalances() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc()
        val engine = newEngine(rpc, ledger)

        val ethAmount = BigInteger("10000000000000000")
        val ethOrig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.ETH_BASE, ethAmount)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[ethOrig.txHash] = pendingTxFor(ethOrig)

        val ethCancel = (engine.cancelPayment(ethOrig.txHash) as BaseSendOutcome.Pending).record
        val bothOpenEthSnap = engine.state.value
        assertEquals(ethAmount, bothOpenEthSnap.pendingEthPrincipalWei)
        assertEquals(ethOrig.maxFeeWei.add(ethCancel.maxFeeWei), bothOpenEthSnap.pendingEthFeeWei)
        assertEquals(ethAmount.add(ethOrig.maxFeeWei).add(ethCancel.maxFeeWei), bothOpenEthSnap.totalPendingEthWei)

        rpc.receipts[ethCancel.txHash] = receiptFor(ethCancel.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        engine.refresh().getOrThrow()

        val ethOrigFinal = ledger.getByTxHash(ethOrig.txHash)!!
        val ethCancelFinal = ledger.getByTxHash(ethCancel.txHash)!!
        assertEquals(BasePaymentStatus.CONFIRMED, ethCancelFinal.status)
        assertTrue(ethCancelFinal.feeSpent)
        assertEquals(BasePaymentStatus.REPLACED, ethOrigFinal.status)
        assertEquals(ethCancelFinal.txHash, ethOrigFinal.replacedByTxHash)
        assertFalse(ethOrigFinal.feeSpent)
        assertEquals(
            BasePaymentLabels.CANCELLED_LABEL,
            BasePaymentLabels.statusLabel(ethOrigFinal, listOf(ethOrigFinal, ethCancelFinal))
        )
        assertEquals(BigInteger.ZERO, engine.state.value.totalPendingEthWei)

        val usdcOrig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, FIVE_USDC)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[usdcOrig.txHash] = pendingTxFor(usdcOrig)

        val usdcCancel = (engine.cancelPayment(usdcOrig.txHash) as BaseSendOutcome.Pending).record
        val bothOpenUsdcSnap = engine.state.value
        assertEquals(FIVE_USDC, bothOpenUsdcSnap.pendingUsdcUnits)
        assertEquals(BigInteger.ZERO, bothOpenUsdcSnap.pendingEthPrincipalWei)
        assertEquals(usdcOrig.maxFeeWei.add(usdcCancel.maxFeeWei), bothOpenUsdcSnap.pendingEthFeeWei)

        rpc.receipts[usdcOrig.txHash] = receiptFor(usdcOrig.txHash, status = 1, to = BaseConstants.USDC_CONTRACT)
        rpc.latestNonce = BigInteger.valueOf(2L)
        rpc.pendingNonce = BigInteger.valueOf(2L)
        engine.refresh().getOrThrow()

        val usdcOrigFinal = ledger.getByTxHash(usdcOrig.txHash)!!
        val usdcCancelFinal = ledger.getByTxHash(usdcCancel.txHash)!!
        assertEquals(BasePaymentStatus.CONFIRMED, usdcOrigFinal.status)
        assertTrue(usdcOrigFinal.feeSpent)
        assertEquals(BasePaymentStatus.REPLACED, usdcCancelFinal.status)
        assertEquals(usdcOrigFinal.txHash, usdcCancelFinal.replacedByTxHash)
        assertFalse(usdcCancelFinal.feeSpent)
        assertEquals(
            BasePaymentStatus.CONFIRMED.label,
            BasePaymentLabels.statusLabel(usdcOrigFinal, listOf(usdcOrigFinal, usdcCancelFinal))
        )
        assertEquals(
            BasePaymentStatus.REPLACED.label,
            BasePaymentLabels.statusLabel(usdcCancelFinal, listOf(usdcOrigFinal, usdcCancelFinal))
        )
        assertEquals(BigInteger.ZERO, engine.state.value.pendingUsdcUnits)
        assertEquals(BigInteger.ZERO, engine.state.value.totalPendingEthWei)

        val raceOrig = (engine.sendPayment(RECIPIENT_DEAD, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[raceOrig.txHash] = pendingTxFor(raceOrig)
        rpc.sendRawTxHandler = {
            rpc.receipts[raceOrig.txHash] = receiptFor(raceOrig.txHash, status = 1, to = BaseConstants.USDC_CONTRACT)
            rpc.latestNonce = BigInteger.valueOf(3L)
            rpc.pendingNonce = BigInteger.valueOf(3L)
            BaseSendRawTxResult.Rejected(
                reason = BaseTxRejectionReason.NONCE_TOO_LOW,
                nonceConsumed = true,
                rpcErrorCode = -32000,
                rpcErrorMessage = "nonce too low"
            )
        }
        val raceOutcome = engine.cancelPayment(raceOrig.txHash) as BaseSendOutcome.Failed
        assertEquals(BaseSendFailureReason.REJECTED, raceOutcome.reason)
        assertEquals(BasePaymentStatus.REPLACED, raceOutcome.record!!.status)
        assertEquals(raceOrig.txHash, raceOutcome.record!!.replacedByTxHash)
        assertFalse(raceOutcome.record!!.feeSpent)
        assertEquals(BasePaymentStatus.CONFIRMED, ledger.getByTxHash(raceOrig.txHash)?.status)
    }

    @Test
    fun automaticFeeBumpOnStuckCancelRowResignsAsZeroValueSelfSendCancel() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(
            baseFeeWei = BigInteger.valueOf(5_000_000L),
            priorityFeeWei = BigInteger.valueOf(1_000_000L)
        )
        val engine = newEngine(rpc, ledger)

        val orig = (engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, FIVE_USDC)) as BaseSendOutcome.Pending).record
        rpc.txsByHash[orig.txHash] = pendingTxFor(orig)

        val cancel1 = (engine.cancelPayment(orig.txHash) as BaseSendOutcome.Pending).record
        rpc.txsByHash[cancel1.txHash] = pendingTxFor(cancel1)

        rpc.baseFeeWei = BigInteger.valueOf(25_000_000L)
        rpc.priorityFeeWei = BigInteger.valueOf(2_000_000L)
        clockMs += 60_000L
        engine.refresh().getOrThrow()
        assertNotNull(ledger.getByTxHash(cancel1.txHash)?.belowBaseFeeSinceMs)

        clockMs += BaseWalletEngine.STUCK_BELOW_BASE_FEE_MS
        engine.refresh().getOrThrow()

        val allRows = ledger.getPaymentsForNonce(ADDR_A, BigInteger.ZERO)
        val cancels = allRows.filter { it.kind == BaseSendKind.CANCEL }
        assertEquals("Expected original cancel + fee-bumped cancel", 2, cancels.size)
        assertEquals("Original payment must not be fee-bumped once a cancel is open", 1, allRows.count { it.kind != BaseSendKind.CANCEL })

        val cancel2 = cancels.first { it.txHash != cancel1.txHash }
        assertEquals(BasePaymentStatus.PENDING, cancel2.status)
        assertEquals(AssetId.ETH_BASE, cancel2.asset)
        assertEquals(BigInteger.ZERO, cancel2.amountUnits)
        assertEquals(ADDR_A, cancel2.toAddr)
        assertEquals(BaseConstants.ETH_SEND_MIN_GAS_LIMIT, cancel2.gasLimit)
        assertEquals(orig.txHash, cancel2.cancelOfTxHash)
        assertEquals(cancel2.txHash, ledger.getByTxHash(cancel1.txHash)?.replacedByTxHash)
        assertTrue(cancel2.maxFeePerGas >= BasePaymentLedger.bumpFeeAtLeast10Percent(cancel1.maxFeePerGas))
        assertTrue(cancel2.maxPriorityFeePerGas >= BasePaymentLedger.bumpFeeAtLeast10Percent(cancel1.maxPriorityFeePerGas))

        val decodedBump = decodeSignedEip1559(cancel2.rawTxBytes())
        assertEquals(ADDR_A, decodedBump.toAddress)
        assertEquals(BigInteger.ZERO, decodedBump.valueWei)
        assertEquals(BaseConstants.ETH_SEND_MIN_GAS_LIMIT, decodedBump.gasLimit)
        assertEquals(0, decodedBump.data.size)
        assertEquals(ADDR_A, decodedBump.recoveredSender)

        rpc.receipts[cancel2.txHash] = receiptFor(cancel2.txHash, status = 1)
        rpc.latestNonce = BigInteger.ONE
        rpc.pendingNonce = BigInteger.ONE
        engine.refresh().getOrThrow()

        val finalRows = ledger.getPaymentsForNonce(ADDR_A, BigInteger.ZERO)
        val finalOrig = finalRows.first { it.txHash == orig.txHash }
        val finalCancel1 = finalRows.first { it.txHash == cancel1.txHash }
        val finalCancel2 = finalRows.first { it.txHash == cancel2.txHash }
        assertEquals(BasePaymentStatus.CONFIRMED, finalCancel2.status)
        assertEquals(BasePaymentStatus.REPLACED, finalOrig.status)
        assertEquals(BasePaymentStatus.REPLACED, finalCancel1.status)
        assertEquals(BasePaymentLabels.CANCELLED_LABEL, BasePaymentLabels.statusLabel(finalOrig, finalRows))
        assertEquals(BasePaymentStatus.REPLACED.label, BasePaymentLabels.statusLabel(finalCancel1, finalRows))
    }

    @Test
    fun wipeDuringCancelWritesNothingAndReturnsWiped() = runBlocking {
        BaseDatabase.closeAndDeleteDatabase(context)
        val fileDbA = BaseDatabase.getInstance(context)
        val ledgerA = BasePaymentLedger(fileDbA, nowMs = { clockMs })
        val rpcA = FakeBaseRpc()
        val engineA = newEngine(rpcA, ledgerA)

        val origA = (engineA.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending).record
        rpcA.txsByHash[origA.txHash] = pendingTxFor(origA)
        val broadcastsBeforeA = rpcA.broadcastedRawTxs.size

        val feeQuoteEntered = CompletableDeferred<Unit>()
        val releaseFeeQuote = CountDownLatch(1)
        rpcA.baseFeeHandler = {
            feeQuoteEntered.complete(Unit)
            releaseFeeQuote.await(15, TimeUnit.SECONDS)
            BigInteger.valueOf(5_000_000L)
        }

        val cancelJobA = async(Dispatchers.IO) { engineA.cancelPayment(origA.txHash) }
        feeQuoteEntered.await()
        val wipedA = try {
            engineA.wipe(
                lockTimeoutMs = 50L,
                deleteDatabase = { BaseDatabase.closeAndDeleteDatabase(context) }
            )
        } finally {
            releaseFeeQuote.countDown()
        }
        val outcomeA = cancelJobA.await()

        assertTrue(wipedA)
        assertTrue("Expected Failed(WIPED), got $outcomeA", outcomeA is BaseSendOutcome.Failed)
        assertEquals(BaseSendFailureReason.WIPED, (outcomeA as BaseSendOutcome.Failed).reason)
        assertEquals(broadcastsBeforeA, rpcA.broadcastedRawTxs.size)
        assertFalse("DB must not be recreated after wipe", context.getDatabasePath(BaseDatabase.DB_NAME).exists())
        assertEquals(BaseWalletSnapshot(), engineA.state.value)

        val fileDbB = BaseDatabase.getInstance(context)
        val ledgerB = BasePaymentLedger(fileDbB, nowMs = { clockMs })
        val rpcB = FakeBaseRpc()
        val engineB = newEngine(rpcB, ledgerB)

        val origB = (engineB.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending).record
        rpcB.txsByHash[origB.txHash] = pendingTxFor(origB)

        val broadcastEntered = CompletableDeferred<Unit>()
        val releaseBroadcast = CountDownLatch(1)
        rpcB.sendRawTxHandler = { raw ->
            broadcastEntered.complete(Unit)
            releaseBroadcast.await(15, TimeUnit.SECONDS)
            BaseSendRawTxResult.Accepted(txHashOf(raw))
        }

        val cancelJobB = async(Dispatchers.IO) { engineB.cancelPayment(origB.txHash) }
        broadcastEntered.await()
        val wipedB = try {
            engineB.wipe(
                lockTimeoutMs = 50L,
                deleteDatabase = { BaseDatabase.closeAndDeleteDatabase(context) }
            )
        } finally {
            releaseBroadcast.countDown()
        }
        val outcomeB = cancelJobB.await()

        assertTrue(wipedB)
        assertTrue("Expected Failed(WIPED) on wipe mid-broadcast, got $outcomeB", outcomeB is BaseSendOutcome.Failed)
        assertEquals(BaseSendFailureReason.WIPED, (outcomeB as BaseSendOutcome.Failed).reason)
        assertFalse("DB must not be recreated after mid-broadcast wipe", context.getDatabasePath(BaseDatabase.DB_NAME).exists())
        assertEquals(BaseWalletSnapshot(), engineB.state.value)

        val dbC = BaseDatabase.createInMemoryForTests(context)
        try {
            val ledgerC = BasePaymentLedger(dbC, nowMs = { clockMs })
            val rpcC = FakeBaseRpc()
            var activeAddr = ADDR_A
            val engineC = newEngine(rpcC, ledgerC, addressProvider = { activeAddr })
            val origC = (engineC.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, ONE_USDC)) as BaseSendOutcome.Pending).record
            rpcC.txsByHash[origC.txHash] = pendingTxFor(origC)
            val broadcastsBeforeC = rpcC.broadcastedRawTxs.size

            rpcC.baseFeeHandler = {
                activeAddr = ADDR_B
                BigInteger.valueOf(5_000_000L)
            }
            val outcomeC = engineC.cancelPayment(origC.txHash)
            assertTrue("Expected Failed(WIPED) on account switch, got $outcomeC", outcomeC is BaseSendOutcome.Failed)
            assertEquals(BaseSendFailureReason.WIPED, (outcomeC as BaseSendOutcome.Failed).reason)
            assertEquals(broadcastsBeforeC, rpcC.broadcastedRawTxs.size)
            assertEquals(1, ledgerC.getPaymentsForAddress(ADDR_A).size)
        } finally {
            dbC.close()
        }
    }

    @Test
    fun l5FirstSendNonceTooLowRetriesOnceImmediatelyWhenNoOtherRowAtNonce() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(pendingNonce = BigInteger.ZERO, latestNonce = BigInteger.ZERO)
        val engine = newEngine(rpc, ledger)

        val sendCalls = AtomicInteger(0)
        rpc.sendRawTxHandler = { raw ->
            val call = sendCalls.incrementAndGet()
            if (call == 1) {
                rpc.pendingNonce = BigInteger.ONE
                rpc.latestNonce = BigInteger.ONE
                BaseSendRawTxResult.Rejected(
                    reason = BaseTxRejectionReason.NONCE_TOO_LOW,
                    nonceConsumed = true,
                    rpcErrorCode = -32000,
                    rpcErrorMessage = "nonce too low"
                )
            } else {
                BaseSendRawTxResult.Accepted(txHashOf(raw))
            }
        }

        val outcome = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, FIVE_USDC))
        assertTrue("Expected immediate L5 retry to succeed with Pending, got $outcome", outcome is BaseSendOutcome.Pending)
        val pendingRec = (outcome as BaseSendOutcome.Pending).record
        assertEquals(BigInteger.ONE, pendingRec.nonce)
        assertEquals(BasePaymentStatus.PENDING, pendingRec.status)
        assertEquals(2, sendCalls.get())
        assertEquals(2, rpc.broadcastedRawTxs.size)

        val allRows = ledger.getPaymentsForAddress(ADDR_A)
        assertEquals(2, allRows.size)
        val failedFirst = allRows.first { it.nonce == BigInteger.ZERO }
        assertEquals(BasePaymentStatus.FAILED, failedFirst.status)
        assertFalse(failedFirst.feeSpent)
        assertEquals(BaseWalletEngine.NONCE_TOO_LOW_RETRIED_DETAIL, failedFirst.statusDetail)
    }

    @Test
    fun l5SecondNonceTooLowFallsBackToCheckingWithoutThirdBroadcast() = runBlocking {
        val ledger = BasePaymentLedger(db, nowMs = { clockMs })
        val rpc = FakeBaseRpc(pendingNonce = BigInteger.ZERO, latestNonce = BigInteger.ZERO)
        val engine = newEngine(rpc, ledger)

        val sendCalls = AtomicInteger(0)
        rpc.sendRawTxHandler = {
            val call = sendCalls.incrementAndGet()
            val next = BigInteger.valueOf(call.toLong())
            rpc.pendingNonce = next
            rpc.latestNonce = next
            BaseSendRawTxResult.Rejected(
                reason = BaseTxRejectionReason.NONCE_TOO_LOW,
                nonceConsumed = true,
                rpcErrorCode = -32000,
                rpcErrorMessage = "nonce too low"
            )
        }

        val outcome = engine.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, FIVE_USDC))
        assertTrue("Expected Checking after second NONCE_TOO_LOW, got $outcome", outcome is BaseSendOutcome.Checking)
        val checkingRec = (outcome as BaseSendOutcome.Checking).record
        assertEquals(BigInteger.ONE, checkingRec.nonce)
        assertEquals(BasePaymentStatus.SUBMITTING, checkingRec.status)
        assertEquals(1, checkingRec.noncePassedChecks)
        assertEquals("Must not broadcast a 3rd time", 2, sendCalls.get())

        val failedFirst = ledger.getPaymentsForNonce(ADDR_A, BigInteger.ZERO).single()
        assertEquals(BasePaymentStatus.FAILED, failedFirst.status)
        assertFalse(failedFirst.feeSpent)
    }

    @Test
    fun l5DoesNotRetryWhenAnotherRowExistsAtNonceOrReceiptLookupFailsOrSelfMined() = runBlocking {
        val ledgerA = BasePaymentLedger(db, nowMs = { clockMs })
        val rpcA = FakeBaseRpc(pendingNonce = BigInteger.ZERO, latestNonce = BigInteger.ZERO)
        val engineA = newEngine(rpcA, ledgerA)

        val priorFailed = ledgerA.createSubmitting(
            signedUsdcRecord(toAddr = RECIPIENT_DEAD, amountUnits = ONE_USDC, nonce = BigInteger.ZERO)
        )
        ledgerA.transition(priorFailed.txHash, BasePaymentStatus.FAILED) { it.copy(feeSpent = false) }

        rpcA.sendRawTxHandler = {
            rpcA.pendingNonce = BigInteger.ONE
            rpcA.latestNonce = BigInteger.ONE
            BaseSendRawTxResult.Rejected(
                reason = BaseTxRejectionReason.NONCE_TOO_LOW,
                nonceConsumed = true,
                rpcErrorCode = -32000,
                rpcErrorMessage = "nonce too low"
            )
        }
        val outcomeA = engineA.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, FIVE_USDC))
        assertTrue("Expected Checking when another ledger row exists at nonce, got $outcomeA", outcomeA is BaseSendOutcome.Checking)
        assertEquals(1, rpcA.broadcastedRawTxs.size)

        val dbB = BaseDatabase.createInMemoryForTests(context)
        try {
            val ledgerB = BasePaymentLedger(dbB, nowMs = { clockMs })
            val rpcB = FakeBaseRpc(pendingNonce = BigInteger.ZERO, latestNonce = BigInteger.ZERO)
            val engineB = newEngine(rpcB, ledgerB)

            rpcB.sendRawTxHandler = {
                rpcB.pendingNonce = BigInteger.ONE
                rpcB.latestNonce = BigInteger.ONE
                rpcB.receiptHandler = { throw BaseRpcUnavailableException("receipt lookup unavailable") }
                BaseSendRawTxResult.Rejected(
                    reason = BaseTxRejectionReason.NONCE_TOO_LOW,
                    nonceConsumed = true,
                    rpcErrorCode = -32000,
                    rpcErrorMessage = "nonce too low"
                )
            }
            val outcomeB = engineB.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, FIVE_USDC))
            assertTrue("Expected Checking when receipt lookup fails, got $outcomeB", outcomeB is BaseSendOutcome.Checking)
            assertEquals(1, rpcB.broadcastedRawTxs.size)
        } finally {
            dbB.close()
        }

        val dbC = BaseDatabase.createInMemoryForTests(context)
        try {
            val ledgerC = BasePaymentLedger(dbC, nowMs = { clockMs })
            val rpcC = FakeBaseRpc(pendingNonce = BigInteger.ZERO, latestNonce = BigInteger.ZERO)
            val engineC = newEngine(rpcC, ledgerC)

            rpcC.sendRawTxHandler = { raw ->
                val hash = txHashOf(raw)
                rpcC.receipts[hash] = receiptFor(hash, status = 1, to = BaseConstants.USDC_CONTRACT)
                rpcC.pendingNonce = BigInteger.ONE
                rpcC.latestNonce = BigInteger.ONE
                BaseSendRawTxResult.Rejected(
                    reason = BaseTxRejectionReason.NONCE_TOO_LOW,
                    nonceConsumed = true,
                    rpcErrorCode = -32000,
                    rpcErrorMessage = "nonce too low"
                )
            }
            val outcomeC = engineC.sendPayment(RECIPIENT_V, AssetAmount(AssetId.USDC_BASE, FIVE_USDC))
            assertTrue("Expected Confirmed when own receipt exists, got $outcomeC", outcomeC is BaseSendOutcome.Confirmed)
            assertEquals(1, rpcC.broadcastedRawTxs.size)
        } finally {
            dbC.close()
        }
    }
}
