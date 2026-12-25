package app.kyrn.base

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import app.kyrn.feed.FeedAccount
import app.kyrn.kaspa.TipVerificationRateLimiter
import app.kyrn.net.HttpClientProvider
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigInteger
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BaseTipReceiptVerifierTest {
    private companion object {
        const val KEY_A_ENTROPY_HEX = "68a79eaca2324873eacc50cb9c6eca8cc68ea5d936f98787c60c7ebc74e6ce7c"
        const val KEY_A_PRIV_HEX = "0xd224f35c694af7f12be4ba18ac5a9e1ac774633200ab2302d23839cef0a12f03"
        const val KEY_A_ADDR = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val KEY_B_PRIV_HEX = "0x1053fae1b3ac64f178bcc21026fd06a3f4544ec2f35338b001f02d1d8efa3d5f"
        const val KEY_B_ADDR = "0xF278cF59F82eDcf871d630F28EcC8056f25C1cdb"

        const val RECIPIENT_ADDR = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        const val OTHER_ADDR = "0x5aAeb6053F3E94C9b9A09f33669435E7Ef1BeAed"
        const val FAKE_CONTRACT_ADDR = "0xfB6916095ca1df60bB79Ce92cE3Ea74c37c5d359"

        const val GOLDEN_USDC_TXID =
            "0xabababababababababababababababababababababababababababababababab"
        const val GOLDEN_USDC_SENDER_PUB =
            "1111111111111111111111111111111111111111111111111111111111111111"
        const val GOLDEN_USDC_RECIPIENT_PUB =
            "2222222222222222222222222222222222222222222222222222222222222222"
        const val GOLDEN_USDC_MSG =
            "kyrn-tip-v1:usdc_base:0xabababababababababababababababababababababababababababababababab:1111111111111111111111111111111111111111111111111111111111111111:2222222222222222222222222222222222222222222222222222222222222222:1000000"
        const val GOLDEN_USDC_SIG =
            "0xe6c8e426bfc6bb70fe7070fe4abcb1d20aba549f6f287e16cabce3e53c8b96080e1744c2235ef80881e33311f67224ff21d90fa5302f4299420e42039e8ee0e81c"

        const val GOLDEN_ETH_TXID =
            "0xcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd"
        const val GOLDEN_ETH_SENDER_PUB =
            "3333333333333333333333333333333333333333333333333333333333333333"
        const val GOLDEN_ETH_RECIPIENT_PUB =
            "4444444444444444444444444444444444444444444444444444444444444444"
        const val GOLDEN_ETH_MSG =
            "kyrn-tip-v1:eth_base:0xcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd:3333333333333333333333333333333333333333333333333333333333333333:4444444444444444444444444444444444444444444444444444444444444444:330000000000000"
        const val GOLDEN_ETH_SIG =
            "0x2fa21b807e44c1fc8bf3b3363c7a550d14e6a1557d9753b9e725ff44535ac45569c598a50459df801df700900ba43146e0c2d7fca76d33bfbf0d9d8db367855e1c"

        val SECP256K1_N = BigInteger(
            "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141",
            16
        )
        const val SAMPLE_BLOCK_HASH =
            "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val APPROVAL_TOPIC =
            "0x8c5be1e5ebec7d5bd14f71427d1e84f3dd0314c0f7b2291e5b200ac8c7c3b925"
    }

    private class FakeBaseRpc : BaseRpc {
        val receipts = mutableMapOf<String, BaseTransactionReceipt>()
        val txs = mutableMapOf<String, BaseTransaction>()
        var throwOnReceipt: Throwable? = null
        var throwOnTxByHash: Throwable? = null
        var onReceiptFetch: ((String) -> Unit)? = null
        var receiptCalls: Int = 0
        var txByHashCalls: Int = 0

        override suspend fun chainId(): BigInteger = BaseConstants.CHAIN_ID_BIG
        override suspend fun ethBalance(address: String): BigInteger = BigInteger.ZERO
        override suspend fun usdcBalance(address: String): BigInteger = BigInteger.ZERO
        override suspend fun nonce(address: String, blockTag: BaseBlockTag): BigInteger = BigInteger.ZERO
        override suspend fun estimateGas(
            from: String,
            to: String,
            value: BigInteger,
            data: ByteArray
        ): BigInteger = BaseConstants.ETH_SEND_MIN_GAS_LIMIT

        override suspend fun baseFeePerGas(): BigInteger = BigInteger.valueOf(1_000_000L)
        override suspend fun maxPriorityFeePerGas(): BigInteger = BigInteger.valueOf(1_000_000L)
        override suspend fun l1FeeUpperBound(unsignedTxSizeBytes: Int): BigInteger = BigInteger.ZERO
        override suspend fun l1Fee(unsignedTxBytes: ByteArray): BigInteger = BigInteger.ZERO
        override suspend fun sendRawTransaction(rawTx: ByteArray): BaseSendRawTxResult =
            throw UnsupportedOperationException("not used")

        override suspend fun transactionReceipt(txHash: String): BaseTransactionReceipt? {
            receiptCalls++
            onReceiptFetch?.invoke(txHash)
            throwOnReceipt?.let { throw it }
            return receipts[txHash.lowercase(Locale.ROOT)]
        }

        override suspend fun transactionByHash(txHash: String): BaseTransaction? {
            txByHashCalls++
            throwOnTxByHash?.let { throw it }
            return txs[txHash.lowercase(Locale.ROOT)]
        }

        override suspend fun blockNumber(): BigInteger = BigInteger.valueOf(20_000_000L)
    }

    private lateinit var context: Context
    private lateinit var db: BaseDatabase
    private val trackedClients = mutableListOf<OkHttpClient>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = BaseDatabase.createInMemoryForTests(context)
        BaseTipReceiptVerifier.sharedRateLimiter.reset()
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
        runCatching { BaseWalletRuntime.resetForTests() }
        runCatching { FeedAccount.resetForTests() }
        runCatching { BaseDatabase.closeAndDeleteDatabase(context) }
        BaseTipReceiptVerifier.sharedRateLimiter.reset()
        trackedClients.forEach { client ->
            runCatching { client.dispatcher.cancelAll() }
            runCatching { client.dispatcher.executorService.shutdown() }
            runCatching { client.connectionPool.evictAll() }
        }
        trackedClients.clear()
        runCatching { HttpClientProvider.reset() }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.removePrefix("0x")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun uint256Hex(value: BigInteger): String =
        BaseRpcClient.encodeHexData(Erc20.encodeUint256(value))

    private fun usdcLog(
        contract: String = BaseConstants.USDC_CONTRACT,
        from: String = KEY_A_ADDR,
        to: String = RECIPIENT_ADDR,
        amountUnits: BigInteger,
        removed: Boolean = false
    ): BaseReceiptLog = BaseReceiptLog(
        address = contract,
        topics = listOf(
            BaseConstants.ERC20_TRANSFER_TOPIC,
            BaseOnChainPaymentVerifier.encodeIndexedAddressTopic(from),
            BaseOnChainPaymentVerifier.encodeIndexedAddressTopic(to)
        ),
        dataHex = uint256Hex(amountUnits),
        logIndex = BigInteger.ZERO,
        removed = removed
    )

    private fun usdcReceipt(
        txHash: String,
        from: String = KEY_A_ADDR,
        to: String = BaseConstants.USDC_CONTRACT,
        status: Int = 1,
        logs: List<BaseReceiptLog>
    ): BaseTransactionReceipt = BaseTransactionReceipt(
        transactionHash = txHash.lowercase(Locale.ROOT),
        blockNumber = BigInteger.valueOf(25_000_001L),
        blockHash = SAMPLE_BLOCK_HASH,
        from = from,
        to = to,
        status = status,
        gasUsed = BigInteger.valueOf(55_000L),
        logs = logs
    )

    private fun ethReceiptAndTx(
        txHash: String,
        from: String = KEY_A_ADDR,
        to: String? = RECIPIENT_ADDR,
        valueWei: BigInteger,
        status: Int = 1,
        chainId: BigInteger? = BaseConstants.CHAIN_ID_BIG,
        input: String = "0x"
    ): Pair<BaseTransactionReceipt, BaseTransaction> {
        val cleanHash = txHash.lowercase(Locale.ROOT)
        val blockNum = BigInteger.valueOf(25_000_002L)
        val receipt = BaseTransactionReceipt(
            transactionHash = cleanHash,
            blockNumber = blockNum,
            blockHash = SAMPLE_BLOCK_HASH,
            from = from,
            to = to,
            status = status,
            gasUsed = BigInteger.valueOf(21_000L),
            logs = emptyList()
        )
        val tx = BaseTransaction(
            hash = cleanHash,
            from = from,
            to = to,
            value = valueWei,
            nonce = BigInteger.ONE,
            input = input,
            blockNumber = blockNum,
            blockHash = SAMPLE_BLOCK_HASH,
            chainId = chainId
        )
        return receipt to tx
    }

    private fun signedKind0(
        priv: String,
        pub: String,
        baseAddress: String?,
        createdAt: Int = 1_700_000_000
    ): NostrEvent {
        val content = if (baseAddress != null) {
            """{"name":"recipient","base_address":"$baseAddress"}"""
        } else {
            """{"name":"recipient"}"""
        }
        return NostrEvent.createMetadata(content, pub, priv, createdAt = createdAt)
    }

    private fun txHashOf(index: Int): String =
        "0x" + "%064x".format(Locale.ROOT, index + 1)

    private fun signedTipEvent(
        recipientPubkey: String,
        postId: String? = null,
        asset: AssetId,
        txId: String,
        baseAddress: String,
        amountUnits: BigInteger,
        senderNostrPubkeyHex: String,
        senderNostrPrivateKeyHex: String,
        basePrivateKeyHex: String = KEY_A_PRIV_HEX,
        note: String = "",
        createdAt: Int = 1_700_000_100
    ): NostrEvent {
        val priv = hexToBytes(basePrivateKeyHex)
        return try {
            BaseTipReceipt.buildEvent(
                recipientPubkey = recipientPubkey,
                postId = postId,
                asset = asset,
                txId = txId,
                baseAddress = baseAddress,
                amountUnits = amountUnits,
                note = note,
                senderNostrPubkeyHex = senderNostrPubkeyHex,
                senderNostrPrivateKeyHex = senderNostrPrivateKeyHex,
                basePrivateKey = priv,
                createdAt = createdAt
            )
        } finally {
            priv.fill(0)
        }
    }

    private fun rawTipEvent(
        recipientPubkey: String,
        postId: String? = null,
        assetWire: String = AssetId.USDC_BASE.wireId,
        chainId: String = BaseConstants.CHAIN_ID.toString(),
        txId: String,
        baseAddress: String = RECIPIENT_ADDR,
        amountUnits: String = "1000000",
        evmFrom: String? = null,
        evmSig: String? = null,
        senderNostrPubkeyHex: String,
        senderNostrPrivateKeyHex: String,
        createdAt: Int = 1_700_000_100
    ): NostrEvent {
        val tags = buildList {
            add(listOf("p", recipientPubkey))
            if (postId != null) add(listOf("e", postId))
            add(listOf("asset", assetWire))
            add(listOf("chain_id", chainId))
            add(listOf("txid", txId))
            add(listOf("base_addr", baseAddress))
            add(listOf("amount_units", amountUnits))
            if (evmFrom != null) add(listOf("evm_from", evmFrom))
            if (evmSig != null) add(listOf("evm_sig", evmSig))
        }
        return NostrEvent(
            pubkey = senderNostrPubkeyHex,
            createdAt = createdAt,
            kind = NostrKind.BASE_TIP_RECEIPT,
            tags = tags,
            content = ""
        ).sign(senderNostrPrivateKeyHex)
    }

    @Test
    fun goldenEip191PayerProofVectorsMatchReferenceImplementation() {
        val privA = hexToBytes(KEY_A_PRIV_HEX)
        try {
            val usdcMsg = BaseTipReceipt.payerProofMessage(
                asset = AssetId.USDC_BASE,
                txId = GOLDEN_USDC_TXID,
                senderNostrPubkey = GOLDEN_USDC_SENDER_PUB,
                recipientPubkey = GOLDEN_USDC_RECIPIENT_PUB,
                amountUnits = BigInteger.valueOf(1_000_000L)
            )
            assertEquals(GOLDEN_USDC_MSG, usdcMsg)
            val usdcSig = BaseTipReceipt.signPayerProof(
                asset = AssetId.USDC_BASE,
                txId = GOLDEN_USDC_TXID,
                senderNostrPubkey = GOLDEN_USDC_SENDER_PUB,
                recipientPubkey = GOLDEN_USDC_RECIPIENT_PUB,
                amountUnits = BigInteger.valueOf(1_000_000L),
                basePrivateKey = privA
            )
            assertEquals(GOLDEN_USDC_SIG, usdcSig)
            assertTrue(
                BaseTipReceipt.verifyPayerProof(
                    asset = AssetId.USDC_BASE,
                    txId = GOLDEN_USDC_TXID,
                    senderNostrPubkey = GOLDEN_USDC_SENDER_PUB,
                    recipientPubkey = GOLDEN_USDC_RECIPIENT_PUB,
                    amountUnits = BigInteger.valueOf(1_000_000L),
                    evmFrom = KEY_A_ADDR,
                    evmSig = GOLDEN_USDC_SIG
                )
            )

            val ethMsg = BaseTipReceipt.payerProofMessage(
                asset = AssetId.ETH_BASE,
                txId = GOLDEN_ETH_TXID,
                senderNostrPubkey = GOLDEN_ETH_SENDER_PUB,
                recipientPubkey = GOLDEN_ETH_RECIPIENT_PUB,
                amountUnits = BigInteger.valueOf(330_000_000_000_000L)
            )
            assertEquals(GOLDEN_ETH_MSG, ethMsg)
            val ethSig = BaseTipReceipt.signPayerProof(
                asset = AssetId.ETH_BASE,
                txId = GOLDEN_ETH_TXID,
                senderNostrPubkey = GOLDEN_ETH_SENDER_PUB,
                recipientPubkey = GOLDEN_ETH_RECIPIENT_PUB,
                amountUnits = BigInteger.valueOf(330_000_000_000_000L),
                basePrivateKey = privA
            )
            assertEquals(GOLDEN_ETH_SIG, ethSig)
            assertTrue(
                BaseTipReceipt.verifyPayerProof(
                    asset = AssetId.ETH_BASE,
                    txId = GOLDEN_ETH_TXID,
                    senderNostrPubkey = GOLDEN_ETH_SENDER_PUB,
                    recipientPubkey = GOLDEN_ETH_RECIPIENT_PUB,
                    amountUnits = BigInteger.valueOf(330_000_000_000_000L),
                    evmFrom = KEY_A_ADDR,
                    evmSig = GOLDEN_ETH_SIG
                )
            )

            assertFalse(
                "Cross-asset signature replay must fail",
                BaseTipReceipt.verifyPayerProof(
                    asset = AssetId.ETH_BASE,
                    txId = GOLDEN_USDC_TXID,
                    senderNostrPubkey = GOLDEN_USDC_SENDER_PUB,
                    recipientPubkey = GOLDEN_USDC_RECIPIENT_PUB,
                    amountUnits = BigInteger.valueOf(1_000_000L),
                    evmFrom = KEY_A_ADDR,
                    evmSig = GOLDEN_USDC_SIG
                )
            )
            assertFalse(
                "Amount mutation must fail",
                BaseTipReceipt.verifyPayerProof(
                    asset = AssetId.USDC_BASE,
                    txId = GOLDEN_USDC_TXID,
                    senderNostrPubkey = GOLDEN_USDC_SENDER_PUB,
                    recipientPubkey = GOLDEN_USDC_RECIPIENT_PUB,
                    amountUnits = BigInteger.valueOf(1_000_001L),
                    evmFrom = KEY_A_ADDR,
                    evmSig = GOLDEN_USDC_SIG
                )
            )
            assertFalse(
                "Wrong evm_from must fail",
                BaseTipReceipt.verifyPayerProof(
                    asset = AssetId.USDC_BASE,
                    txId = GOLDEN_USDC_TXID,
                    senderNostrPubkey = GOLDEN_USDC_SENDER_PUB,
                    recipientPubkey = GOLDEN_USDC_RECIPIENT_PUB,
                    amountUnits = BigInteger.valueOf(1_000_000L),
                    evmFrom = KEY_B_ADDR,
                    evmSig = GOLDEN_USDC_SIG
                )
            )
            assertFalse(
                "v outside {27, 28} must fail",
                BaseTipReceipt.verifyPayerProof(
                    asset = AssetId.USDC_BASE,
                    txId = GOLDEN_USDC_TXID,
                    senderNostrPubkey = GOLDEN_USDC_SENDER_PUB,
                    recipientPubkey = GOLDEN_USDC_RECIPIENT_PUB,
                    amountUnits = BigInteger.valueOf(1_000_000L),
                    evmFrom = KEY_A_ADDR,
                    evmSig = GOLDEN_USDC_SIG.dropLast(2) + "1d"
                )
            )
            val rHex = GOLDEN_USDC_SIG.substring(2, 66)
            val sLow = BigInteger(GOLDEN_USDC_SIG.substring(66, 130), 16)
            val sHighHex = SECP256K1_N.subtract(sLow).toString(16).padStart(64, '0')
            val highSSig = "0x$rHex${sHighHex}1b"
            assertFalse(
                "High-S malleable EIP-191 signature must fail",
                BaseTipReceipt.verifyPayerProof(
                    asset = AssetId.USDC_BASE,
                    txId = GOLDEN_USDC_TXID,
                    senderNostrPubkey = GOLDEN_USDC_SENDER_PUB,
                    recipientPubkey = GOLDEN_USDC_RECIPIENT_PUB,
                    amountUnits = BigInteger.valueOf(1_000_000L),
                    evmFrom = KEY_A_ADDR,
                    evmSig = highSSig
                )
            )
        } finally {
            privA.fill(0)
        }
    }

    @Test
    fun buildAndParseKind9737RoundTripsUsdcAndEthAndRejectsMalformedTags() {
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (_, recipientPub) = NostrKeyCrypto.generateKeyPair()
        val postId = "ef".repeat(32)
        val entropyA = hexToBytes(KEY_A_ENTROPY_HEX)

        val usdcEv = BaseTipReceipt.buildEventWithEntropy(
            recipientPubkey = recipientPub,
            postId = postId,
            asset = AssetId.USDC_BASE,
            txId = GOLDEN_USDC_TXID,
            baseAddress = RECIPIENT_ADDR.lowercase(),
            amountUnits = BigInteger.valueOf(2_500_000L),
            note = "",
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            walletEntropy = entropyA,
            createdAt = 1_700_000_100
        )!!
        assertEquals(NostrKind.BASE_TIP_RECEIPT, usdcEv.kind)
        assertTrue(usdcEv.isValidSignature())
        assertTrue(usdcEv.tags.none { it.firstOrNull()?.startsWith("kaspa_") == true })

        val parsedUsdc = BaseTipReceipt.parse(usdcEv)!!
        assertEquals(recipientPub, parsedUsdc.recipientPubkey)
        assertEquals(postId, parsedUsdc.postId)
        assertEquals(AssetId.USDC_BASE, parsedUsdc.asset)
        assertEquals(BaseConstants.CHAIN_ID, parsedUsdc.chainId)
        assertEquals(GOLDEN_USDC_TXID, parsedUsdc.txId)
        assertEquals(RECIPIENT_ADDR, parsedUsdc.baseAddress)
        assertEquals(BigInteger.valueOf(2_500_000L), parsedUsdc.amountUnits)
        assertEquals(AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(2_500_000L)), parsedUsdc.amount)
        assertEquals(KEY_A_ADDR, parsedUsdc.evmFrom)
        assertNotNull(parsedUsdc.evmSig)
        assertTrue(parsedUsdc.hasEvmProof)

        val fifteenEthWei = BigInteger("15000000000000000000")
        val privA = hexToBytes(KEY_A_PRIV_HEX)
        val ethEv = try {
            BaseTipReceipt.buildEvent(
                recipientPubkey = recipientPub,
                postId = null,
                asset = AssetId.ETH_BASE,
                txId = GOLDEN_ETH_TXID,
                baseAddress = RECIPIENT_ADDR,
                amountUnits = fifteenEthWei,
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                basePrivateKey = privA,
                createdAt = 1_700_000_200
            )
        } finally {
            privA.fill(0)
        }
        val parsedEth = BaseTipReceipt.parse(ethEv)!!
        assertNull(parsedEth.postId)
        assertEquals(AssetId.ETH_BASE, parsedEth.asset)
        assertEquals(fifteenEthWei, parsedEth.amountUnits)

        assertNull(BaseTipReceipt.parse(usdcEv.copy(kind = NostrKind.KASPA_TIP_RECEIPT)))

        try {
            BaseTipReceipt.buildEventWithProof(
                recipientPubkey = recipientPub,
                postId = postId,
                asset = AssetId.USDC_BASE,
                txId = GOLDEN_USDC_TXID,
                baseAddress = RECIPIENT_ADDR,
                amountUnits = BigInteger.valueOf(2_500_000L),
                evmFrom = KEY_B_ADDR,
                evmSig = parsedUsdc.evmSig,
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_101
            )
            fail("Expected buildEventWithProof to reject mismatched evm_from/evm_sig")
        } catch (_: IllegalArgumentException) {
        }
        try {
            BaseTipReceipt.buildEventWithProof(
                recipientPubkey = recipientPub,
                postId = postId,
                asset = AssetId.USDC_BASE,
                txId = GOLDEN_USDC_TXID,
                baseAddress = RECIPIENT_ADDR,
                amountUnits = BigInteger.valueOf(2_500_000L),
                evmFrom = "",
                evmSig = "",
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_102
            )
            fail("Expected buildEventWithProof to reject blank evm_from/evm_sig")
        } catch (_: IllegalArgumentException) {
        }
        try {
            BaseTipReceipt.buildTags(
                recipientPubkey = recipientPub,
                postId = postId,
                asset = AssetId.USDC_BASE,
                txId = GOLDEN_USDC_TXID,
                baseAddress = RECIPIENT_ADDR,
                amountUnits = BigInteger.valueOf(1_000_000L),
                evmFrom = BaseConstants.ZERO_ADDRESS,
                evmSig = GOLDEN_USDC_SIG
            )
            fail("Expected buildTags to reject zero evm_from")
        } catch (_: IllegalArgumentException) {
        }
        try {
            BaseTipReceipt.buildTags(
                recipientPubkey = recipientPub,
                postId = postId,
                asset = AssetId.USDC_BASE,
                txId = GOLDEN_USDC_TXID,
                baseAddress = RECIPIENT_ADDR,
                amountUnits = BigInteger.valueOf(1_000_000L),
                evmFrom = KEY_A_ADDR,
                evmSig = "0x1234"
            )
            fail("Expected buildTags to reject malformed evm_sig")
        } catch (_: IllegalArgumentException) {
        }

        val validTags = BaseTipReceipt.buildTags(
            recipientPubkey = recipientPub,
            postId = postId,
            asset = AssetId.USDC_BASE,
            txId = GOLDEN_USDC_TXID,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = BigInteger.valueOf(1_000_000L),
            evmFrom = KEY_A_ADDR,
            evmSig = GOLDEN_USDC_SIG
        )
        val parsedValidTags = BaseTipReceipt.parseTags(validTags)
        assertNotNull(parsedValidTags)
        assertEquals(KEY_A_ADDR, parsedValidTags!!.evmFrom)
        assertEquals(GOLDEN_USDC_SIG, parsedValidTags.evmSig)

        assertTrue(BaseTipReceipt.parseTagsDetailed(validTags.filterNot { it[0] == "evm_from" }) is BaseTipReceipt.ParseResult.Invalid)
        assertTrue(BaseTipReceipt.parseTagsDetailed(validTags.filterNot { it[0] == "evm_sig" }) is BaseTipReceipt.ParseResult.Invalid)
        assertTrue(BaseTipReceipt.parseTagsDetailed(validTags.filterNot { it[0] == "evm_from" || it[0] == "evm_sig" }) is BaseTipReceipt.ParseResult.Invalid)
        assertTrue(BaseTipReceipt.parseTagsDetailed(validTags.map { if (it[0] == "evm_from") listOf("evm_from", "") else it }) is BaseTipReceipt.ParseResult.Invalid)
        assertTrue(BaseTipReceipt.parseTagsDetailed(validTags.map { if (it[0] == "evm_from") listOf("evm_from", BaseConstants.ZERO_ADDRESS) else it }) is BaseTipReceipt.ParseResult.Invalid)
        assertTrue(BaseTipReceipt.parseTagsDetailed(validTags.map { if (it[0] == "evm_from") listOf("evm_from", "0x1DD9058722aBEE7Eb7c24B7270c5F88D342E2e90") else it }) is BaseTipReceipt.ParseResult.Invalid)
        assertTrue(BaseTipReceipt.parseTagsDetailed(validTags.map { if (it[0] == "evm_from") listOf("evm_from") else it }) is BaseTipReceipt.ParseResult.Invalid)
        assertTrue(BaseTipReceipt.parseTagsDetailed(validTags.map { if (it[0] == "evm_sig") listOf("evm_sig", "") else it }) is BaseTipReceipt.ParseResult.Invalid)
        assertTrue(BaseTipReceipt.parseTagsDetailed(validTags.map { if (it[0] == "evm_sig") listOf("evm_sig", GOLDEN_USDC_SIG.removePrefix("0x")) else it }) is BaseTipReceipt.ParseResult.Invalid)
        assertTrue(BaseTipReceipt.parseTagsDetailed(validTags.map { if (it[0] == "evm_sig") listOf("evm_sig", GOLDEN_USDC_SIG.dropLast(2)) else it }) is BaseTipReceipt.ParseResult.Invalid)
        assertTrue(BaseTipReceipt.parseTagsDetailed(validTags.map { if (it[0] == "evm_sig") listOf("evm_sig", GOLDEN_USDC_SIG + "00") else it }) is BaseTipReceipt.ParseResult.Invalid)
        assertTrue(BaseTipReceipt.parseTagsDetailed(validTags.map { if (it[0] == "evm_sig") listOf("evm_sig", GOLDEN_USDC_SIG.dropLast(1) + "z") else it }) is BaseTipReceipt.ParseResult.Invalid)
        assertTrue(BaseTipReceipt.parseTagsDetailed(validTags.map { if (it[0] == "evm_sig") listOf("evm_sig") else it }) is BaseTipReceipt.ParseResult.Invalid)
        assertNull(BaseTipReceipt.parseTags(validTags + listOf(listOf("evm_from", KEY_A_ADDR))))
        assertNull(BaseTipReceipt.parseTags(validTags + listOf(listOf("evm_sig", GOLDEN_USDC_SIG))))

        assertNull(BaseTipReceipt.parseTags(validTags.map { if (it[0] == "chain_id") listOf("chain_id", "1") else it }))
        assertNull(BaseTipReceipt.parseTags(validTags.map { if (it[0] == "chain_id") listOf("chain_id", "0x2105") else it }))
        assertNull(BaseTipReceipt.parseTags(validTags.map { if (it[0] == "asset") listOf("asset", "kas") else it }))
        assertNull(BaseTipReceipt.parseTags(validTags.map { if (it[0] == "txid") listOf("txid", GOLDEN_USDC_TXID.removePrefix("0x")) else it }))
        assertNull(BaseTipReceipt.parseTags(validTags.map { if (it[0] == "base_addr") listOf("base_addr", BaseConstants.ZERO_ADDRESS) else it }))
        assertNull(BaseTipReceipt.parseTags(validTags.map { if (it[0] == "amount_units") listOf("amount_units", "0") else it }))
        assertNull(BaseTipReceipt.parseTags(validTags.map { if (it[0] == "amount_units") listOf("amount_units", "0100") else it }))
        assertNull(BaseTipReceipt.parseTags(validTags.map { if (it[0] == "amount_units") listOf("amount_units", "-5") else it }))
        assertNull(BaseTipReceipt.parseTags(validTags.map { if (it[0] == "amount_units") listOf("amount_units", BaseConstants.MAX_UINT256.add(BigInteger.ONE).toString()) else it }))
        assertNull(BaseTipReceipt.parseTags(validTags + listOf(listOf("amount_units", "9999999"))))
        assertNull(BaseTipReceipt.parseTags(validTags + listOf(listOf("kaspa_txid", "aa".repeat(32)))))
    }

    @Test
    fun verifiesUsdcTransferLogPathCachesInSqliteAndHandlesOverpaymentAndMultiLogReceipts(): Unit = runBlocking {
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (recipPriv, recipPub) = NostrKeyCrypto.generateKeyPair()
        val kind0 = signedKind0(recipPriv, recipPub, RECIPIENT_ADDR)
        val postId = "12".repeat(32)
        val claimedUnits = BigInteger.valueOf(1_500_000L)
        val actualUnits = BigInteger.valueOf(2_000_000L)

        val privA = hexToBytes(KEY_A_PRIV_HEX)
        val ev = try {
            BaseTipReceipt.buildEvent(
                recipientPubkey = recipPub,
                postId = postId,
                asset = AssetId.USDC_BASE,
                txId = GOLDEN_USDC_TXID,
                baseAddress = RECIPIENT_ADDR.lowercase(),
                amountUnits = claimedUnits,
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                basePrivateKey = privA,
                createdAt = 1_700_000_100
            )
        } finally {
            privA.fill(0)
        }

        val rpc = FakeBaseRpc()
        rpc.receipts[GOLDEN_USDC_TXID] = usdcReceipt(
            txHash = GOLDEN_USDC_TXID,
            from = KEY_A_ADDR,
            logs = listOf(
                BaseReceiptLog(
                    address = BaseConstants.USDC_CONTRACT,
                    topics = listOf(
                        APPROVAL_TOPIC,
                        BaseOnChainPaymentVerifier.encodeIndexedAddressTopic(KEY_A_ADDR),
                        BaseOnChainPaymentVerifier.encodeIndexedAddressTopic(RECIPIENT_ADDR)
                    ),
                    dataHex = uint256Hex(actualUnits)
                ),
                usdcLog(from = KEY_A_ADDR, to = RECIPIENT_ADDR, amountUnits = BigInteger.TEN, removed = true),
                usdcLog(from = KEY_A_ADDR, to = RECIPIENT_ADDR, amountUnits = actualUnits)
            )
        )

        var clock = 1_000_000L
        val verifier = BaseTipReceiptVerifier(db, rpc, nowMs = { clock }, rateLimiter = TipVerificationRateLimiter(20))

        val first = verifier.verify(ev) { if (it == recipPub) kind0 else null }
        assertTrue("Expected Verified, got $first", first is BaseTipVerificationResult.Verified)
        val verified = first as BaseTipVerificationResult.Verified
        assertEquals(AssetId.USDC_BASE, verified.asset)
        assertEquals(claimedUnits, verified.amountUnits)
        assertEquals(RECIPIENT_ADDR, verified.recipientAddress)
        assertEquals(KEY_A_ADDR, verified.evmFrom)
        assertTrue(verified.senderVerified)
        assertEquals(1, rpc.receiptCalls)
        assertEquals(0, rpc.txByHashCalls)

        val cached = verifier.verify(ev) { if (it == recipPub) kind0 else null }
        assertEquals(verified, cached)
        assertEquals(1, rpc.receiptCalls)

        val rotatedKind0 = signedKind0(recipPriv, recipPub, OTHER_ADDR, createdAt = 1_700_000_500)
        val afterRotate = verifier.verify(ev) { if (it == recipPub) rotatedKind0 else null }
        assertTrue(afterRotate is BaseTipVerificationResult.Rejected)
        assertEquals(1, rpc.receiptCalls)
    }

    @Test
    fun rejectsMissingOrMalformedEvmFromAndEvmSigWithNoRpcCallAndNoDbRow(): Unit = runBlocking {
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (otherSenderPriv, otherSenderPub) = NostrKeyCrypto.generateKeyPair()
        val (recipPriv, recipPub) = NostrKeyCrypto.generateKeyPair()
        val kind0 = signedKind0(recipPriv, recipPub, RECIPIENT_ADDR)
        val usdcAmount = BigInteger.valueOf(1_000_000L)
        val ethAmount = BigInteger.valueOf(330_000_000_000_000L)
        val usdcTxId = txHashOf(10)
        val ethTxId = txHashOf(11)

        val rpc = FakeBaseRpc()
        rpc.receipts[usdcTxId] = usdcReceipt(
            txHash = usdcTxId,
            from = KEY_A_ADDR,
            logs = listOf(usdcLog(from = KEY_A_ADDR, to = RECIPIENT_ADDR, amountUnits = usdcAmount))
        )
        val (ethRec, ethTx) = ethReceiptAndTx(
            txHash = ethTxId,
            from = KEY_A_ADDR,
            to = RECIPIENT_ADDR,
            valueWei = ethAmount
        )
        rpc.receipts[ethTxId] = ethRec
        rpc.txs[ethTxId] = ethTx

        val privA = hexToBytes(KEY_A_PRIV_HEX)
        val privB = hexToBytes(KEY_B_PRIV_HEX)
        val validUsdcSigForSender: String
        val sigForOtherNostrSender: String
        val sigByWrongEvmKey: String
        val chatPayCrossDomainSig: String
        try {
            validUsdcSigForSender = BaseTipReceipt.signPayerProof(
                asset = AssetId.USDC_BASE,
                txId = usdcTxId,
                senderNostrPubkey = senderPub,
                recipientPubkey = recipPub,
                amountUnits = usdcAmount,
                basePrivateKey = privA
            )
            sigForOtherNostrSender = BaseTipReceipt.signPayerProof(
                asset = AssetId.USDC_BASE,
                txId = usdcTxId,
                senderNostrPubkey = otherSenderPub,
                recipientPubkey = recipPub,
                amountUnits = usdcAmount,
                basePrivateKey = privA
            )
            sigByWrongEvmKey = BaseTipReceipt.signPayerProof(
                asset = AssetId.USDC_BASE,
                txId = usdcTxId,
                senderNostrPubkey = senderPub,
                recipientPubkey = recipPub,
                amountUnits = usdcAmount,
                basePrivateKey = privB
            )
            chatPayCrossDomainSig = BaseChatPaymentProtocol.signPayerProof(
                asset = AssetId.USDC_BASE,
                txId = usdcTxId,
                senderNostrPubkey = senderPub,
                recipientPubkey = recipPub,
                amountUnits = usdcAmount,
                basePrivateKey = privA
            )
        } finally {
            privA.fill(0)
            privB.fill(0)
        }

        val rHex = validUsdcSigForSender.substring(2, 66)
        val sLow = BigInteger(validUsdcSigForSender.substring(66, 130), 16)
        val sHighHex = SECP256K1_N.subtract(sLow).toString(16).padStart(64, '0')
        val origV = validUsdcSigForSender.substring(130, 132)
        val flippedV = if (origV == "1b") "1c" else "1b"
        val highSSig = "0x$rHex$sHighHex$flippedV"
        val badVSig = validUsdcSigForSender.dropLast(2) + "1d"

        val parseRejectedEvents = listOf(
            rawTipEvent(
                recipientPubkey = recipPub,
                txId = usdcTxId,
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_010
            ),
            rawTipEvent(
                recipientPubkey = recipPub,
                txId = usdcTxId,
                evmFrom = KEY_A_ADDR,
                evmSig = null,
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_011
            ),
            rawTipEvent(
                recipientPubkey = recipPub,
                txId = usdcTxId,
                evmFrom = null,
                evmSig = validUsdcSigForSender,
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_012
            ),
            rawTipEvent(
                recipientPubkey = recipPub,
                txId = usdcTxId,
                evmFrom = "",
                evmSig = validUsdcSigForSender,
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_013
            ),
            rawTipEvent(
                recipientPubkey = recipPub,
                txId = usdcTxId,
                evmFrom = BaseConstants.ZERO_ADDRESS,
                evmSig = validUsdcSigForSender,
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_014
            ),
            rawTipEvent(
                recipientPubkey = recipPub,
                txId = usdcTxId,
                evmFrom = "0x1DD9058722aBEE7Eb7c24B7270c5F88D342E2e90",
                evmSig = validUsdcSigForSender,
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_015
            ),
            rawTipEvent(
                recipientPubkey = recipPub,
                txId = usdcTxId,
                evmFrom = KEY_A_ADDR,
                evmSig = "",
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_016
            ),
            rawTipEvent(
                recipientPubkey = recipPub,
                txId = usdcTxId,
                evmFrom = KEY_A_ADDR,
                evmSig = validUsdcSigForSender.removePrefix("0x"),
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_017
            ),
            rawTipEvent(
                recipientPubkey = recipPub,
                txId = usdcTxId,
                evmFrom = KEY_A_ADDR,
                evmSig = "0x1234",
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_018
            ),
            rawTipEvent(
                recipientPubkey = recipPub,
                assetWire = AssetId.ETH_BASE.wireId,
                txId = ethTxId,
                amountUnits = ethAmount.toString(),
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_019
            )
        )

        val proofRejectedEvents = listOf(
            rawTipEvent(
                recipientPubkey = recipPub,
                txId = usdcTxId,
                evmFrom = KEY_A_ADDR,
                evmSig = sigByWrongEvmKey,
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_020
            ),
            rawTipEvent(
                recipientPubkey = recipPub,
                txId = usdcTxId,
                evmFrom = KEY_A_ADDR,
                evmSig = sigForOtherNostrSender,
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_021
            ),
            rawTipEvent(
                recipientPubkey = recipPub,
                txId = usdcTxId,
                evmFrom = KEY_B_ADDR,
                evmSig = sigForOtherNostrSender,
                senderNostrPubkeyHex = otherSenderPub,
                senderNostrPrivateKeyHex = otherSenderPriv,
                createdAt = 1_700_000_022
            ),
            rawTipEvent(
                recipientPubkey = recipPub,
                txId = usdcTxId,
                evmFrom = KEY_A_ADDR,
                evmSig = chatPayCrossDomainSig,
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_023
            ),
            rawTipEvent(
                recipientPubkey = recipPub,
                txId = usdcTxId,
                evmFrom = KEY_A_ADDR,
                evmSig = highSSig,
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_024
            ),
            rawTipEvent(
                recipientPubkey = recipPub,
                txId = usdcTxId,
                evmFrom = KEY_A_ADDR,
                evmSig = badVSig,
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_025
            )
        )

        val verifier = BaseTipReceiptVerifier(db, rpc, nowMs = { 1_000_000L }, rateLimiter = TipVerificationRateLimiter(20))

        for ((idx, ev) in parseRejectedEvents.withIndex()) {
            assertTrue("Expected parseTagsDetailed Invalid for #$idx", BaseTipReceipt.parseTagsDetailed(ev.tags) is BaseTipReceipt.ParseResult.Invalid)
            val res = verifier.verify(ev) { if (it == recipPub) kind0 else null }
            assertTrue("Expected Rejected for missing/malformed proof #$idx, got $res", res is BaseTipVerificationResult.Rejected)
            assertNull("No DB row may be written for missing/malformed proof #$idx", db.getVerifiedTipReceipt(ev.id))
        }
        for ((idx, ev) in proofRejectedEvents.withIndex()) {
            val res = verifier.verify(ev) { if (it == recipPub) kind0 else null }
            assertTrue("Expected Rejected for bad evm_sig #$idx, got $res", res is BaseTipVerificationResult.Rejected)
            assertNull("No DB row may be written for bad evm_sig #$idx", db.getVerifiedTipReceipt(ev.id))
        }

        assertEquals(0, rpc.receiptCalls)
        assertEquals(0, rpc.txByHashCalls)
        assertNull(db.getVerifiedTipReceiptByTxId(usdcTxId))
        assertNull(db.getVerifiedTipReceiptByTxId(ethTxId))
    }

    @Test
    fun unsignedReceiptCannotClaimTxIdNeededByRealTippersSignedReceipt(): Unit = runBlocking {
        val (alicePriv, alicePub) = NostrKeyCrypto.generateKeyPair()
        val (malloryPriv, malloryPub) = NostrKeyCrypto.generateKeyPair()
        val (recipPriv, recipPub) = NostrKeyCrypto.generateKeyPair()
        val kind0 = signedKind0(recipPriv, recipPub, RECIPIENT_ADDR)
        val realPostId = "11".repeat(32)
        val spamPostId = "99".repeat(32)

        val rpc = FakeBaseRpc()
        val verifier = BaseTipReceiptVerifier(db, rpc, nowMs = { 1_000_000L }, rateLimiter = TipVerificationRateLimiter(20))

        val usdcTxId = txHashOf(12)
        val fiftyUsdc = BigInteger.valueOf(50_000_000L)
        rpc.receipts[usdcTxId] = usdcReceipt(
            txHash = usdcTxId,
            from = KEY_A_ADDR,
            logs = listOf(usdcLog(from = KEY_A_ADDR, to = RECIPIENT_ADDR, amountUnits = fiftyUsdc))
        )

        val malloryGriefEv = rawTipEvent(
            recipientPubkey = recipPub,
            postId = spamPostId,
            assetWire = AssetId.USDC_BASE.wireId,
            txId = usdcTxId,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = "1",
            senderNostrPubkeyHex = malloryPub,
            senderNostrPrivateKeyHex = malloryPriv,
            createdAt = 1_700_000_050
        )
        assertTrue(verifier.verify(malloryGriefEv) { if (it == recipPub) kind0 else null } is BaseTipVerificationResult.Rejected)
        assertEquals(0, rpc.receiptCalls)
        assertNull(db.getVerifiedTipReceipt(malloryGriefEv.id))
        assertNull(db.getVerifiedTipReceiptByTxId(usdcTxId))

        val malloryUnsignedFullEv = rawTipEvent(
            recipientPubkey = recipPub,
            postId = realPostId,
            assetWire = AssetId.USDC_BASE.wireId,
            txId = usdcTxId,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = fiftyUsdc.toString(),
            senderNostrPubkeyHex = malloryPub,
            senderNostrPrivateKeyHex = malloryPriv,
            createdAt = 1_700_000_051
        )
        assertTrue(verifier.verify(malloryUnsignedFullEv) { if (it == recipPub) kind0 else null } is BaseTipVerificationResult.Rejected)
        assertEquals(0, rpc.receiptCalls)
        assertNull(db.getVerifiedTipReceipt(malloryUnsignedFullEv.id))
        assertNull(db.getVerifiedTipReceiptByTxId(usdcTxId))

        val mallorySignedEv = signedTipEvent(
            recipientPubkey = recipPub,
            postId = spamPostId,
            asset = AssetId.USDC_BASE,
            txId = usdcTxId,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = fiftyUsdc,
            senderNostrPubkeyHex = malloryPub,
            senderNostrPrivateKeyHex = malloryPriv,
            basePrivateKeyHex = KEY_B_PRIV_HEX,
            createdAt = 1_700_000_052
        )
        assertTrue(verifier.verify(mallorySignedEv) { if (it == recipPub) kind0 else null } is BaseTipVerificationResult.Rejected)
        assertEquals(1, rpc.receiptCalls)
        assertNull(db.getVerifiedTipReceiptByTxId(usdcTxId))

        val aliceUsdcEv = signedTipEvent(
            recipientPubkey = recipPub,
            postId = realPostId,
            asset = AssetId.USDC_BASE,
            txId = usdcTxId,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = fiftyUsdc,
            senderNostrPubkeyHex = alicePub,
            senderNostrPrivateKeyHex = alicePriv,
            basePrivateKeyHex = KEY_A_PRIV_HEX,
            createdAt = 1_700_000_055
        )
        val aliceUsdcRes = verifier.verify(aliceUsdcEv) { if (it == recipPub) kind0 else null }
        assertTrue("Expected Alice's signed USDC tip to verify, got $aliceUsdcRes", aliceUsdcRes is BaseTipVerificationResult.Verified)
        val verifiedUsdc = aliceUsdcRes as BaseTipVerificationResult.Verified
        assertEquals(aliceUsdcEv.id.lowercase(Locale.ROOT), verifiedUsdc.eventId)
        assertEquals(usdcTxId, verifiedUsdc.txId)
        assertEquals(realPostId, verifiedUsdc.postId)
        assertEquals(fiftyUsdc, verifiedUsdc.amountUnits)
        assertEquals(KEY_A_ADDR, verifiedUsdc.evmFrom)
        assertTrue(verifiedUsdc.senderVerified)
        assertEquals(aliceUsdcEv.id.lowercase(Locale.ROOT), db.getVerifiedTipReceiptByTxId(usdcTxId)?.eventId)
        assertTrue(db.getVerifiedTipReceiptByTxId(usdcTxId)!!.senderVerified)

        val ethTxId = txHashOf(13)
        val ethAmount = BigInteger.valueOf(330_000_000_000_000L)
        val (ethRec, ethTx) = ethReceiptAndTx(
            txHash = ethTxId,
            from = KEY_A_ADDR,
            to = RECIPIENT_ADDR,
            valueWei = ethAmount
        )
        rpc.receipts[ethTxId] = ethRec
        rpc.txs[ethTxId] = ethTx

        val rpcCallsBeforeEthUnsigned = rpc.receiptCalls
        val malloryEthUnsigned = rawTipEvent(
            recipientPubkey = recipPub,
            postId = spamPostId,
            assetWire = AssetId.ETH_BASE.wireId,
            txId = ethTxId,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = "1",
            senderNostrPubkeyHex = malloryPub,
            senderNostrPrivateKeyHex = malloryPriv,
            createdAt = 1_700_000_060
        )
        assertTrue(verifier.verify(malloryEthUnsigned) { if (it == recipPub) kind0 else null } is BaseTipVerificationResult.Rejected)
        assertEquals(rpcCallsBeforeEthUnsigned, rpc.receiptCalls)
        assertEquals(0, rpc.txByHashCalls)
        assertNull(db.getVerifiedTipReceipt(malloryEthUnsigned.id))
        assertNull(db.getVerifiedTipReceiptByTxId(ethTxId))

        val aliceEthEv = signedTipEvent(
            recipientPubkey = recipPub,
            postId = realPostId,
            asset = AssetId.ETH_BASE,
            txId = ethTxId,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = ethAmount,
            senderNostrPubkeyHex = alicePub,
            senderNostrPrivateKeyHex = alicePriv,
            basePrivateKeyHex = KEY_A_PRIV_HEX,
            createdAt = 1_700_000_065
        )
        val aliceEthRes = verifier.verify(aliceEthEv) { if (it == recipPub) kind0 else null }
        assertTrue("Expected Alice's signed ETH tip to verify, got $aliceEthRes", aliceEthRes is BaseTipVerificationResult.Verified)
        val verifiedEth = aliceEthRes as BaseTipVerificationResult.Verified
        assertEquals(KEY_A_ADDR, verifiedEth.evmFrom)
        assertTrue(verifiedEth.senderVerified)
        assertEquals(aliceEthEv.id.lowercase(Locale.ROOT), db.getVerifiedTipReceiptByTxId(ethTxId)?.eventId)
    }

    @Test
    fun enforcesUsdcTransferFromMatchesEvmFromOnChain(): Unit = runBlocking {
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (recipPriv, recipPub) = NostrKeyCrypto.generateKeyPair()
        val kind0 = signedKind0(recipPriv, recipPub, RECIPIENT_ADDR)
        val amount = BigInteger.valueOf(1_000_000L)
        val rpc = FakeBaseRpc()
        val verifier = BaseTipReceiptVerifier(db, rpc, nowMs = { 1_000_000L }, rateLimiter = TipVerificationRateLimiter(20))

        val tx1 = txHashOf(14)
        val signedRelayedEv = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = tx1,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = amount,
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            basePrivateKeyHex = KEY_A_PRIV_HEX,
            createdAt = 1_700_000_100
        )
        rpc.receipts[tx1] = usdcReceipt(
            txHash = tx1,
            from = KEY_B_ADDR,
            logs = listOf(usdcLog(from = KEY_A_ADDR, to = RECIPIENT_ADDR, amountUnits = amount))
        )
        val res1 = verifier.verify(signedRelayedEv) { if (it == recipPub) kind0 else null }
        assertTrue("Expected Verified when Transfer.from == evm_from, got $res1", res1 is BaseTipVerificationResult.Verified)
        val verified1 = res1 as BaseTipVerificationResult.Verified
        assertEquals(KEY_A_ADDR, verified1.evmFrom)
        assertTrue(verified1.senderVerified)

        val tx2 = txHashOf(15)
        val wrongLogFromEv = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = tx2,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = amount,
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            basePrivateKeyHex = KEY_A_PRIV_HEX,
            createdAt = 1_700_000_101
        )
        rpc.receipts[tx2] = usdcReceipt(
            txHash = tx2,
            from = KEY_A_ADDR,
            logs = listOf(usdcLog(from = KEY_B_ADDR, to = RECIPIENT_ADDR, amountUnits = amount))
        )
        val res2 = verifier.verify(wrongLogFromEv) { if (it == recipPub) kind0 else null }
        assertTrue("Expected Rejected when Transfer.from != evm_from, got $res2", res2 is BaseTipVerificationResult.Rejected)
        assertNull(db.getVerifiedTipReceiptByTxId(tx2))
    }

    @Test
    fun verifiesEthDirectValuePathAndRejectsContractInternalEth(): Unit = runBlocking {
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (recipPriv, recipPub) = NostrKeyCrypto.generateKeyPair()
        val kind0 = signedKind0(recipPriv, recipPub, RECIPIENT_ADDR)
        val weiAmount = BigInteger.valueOf(330_000_000_000_000L)

        val privA = hexToBytes(KEY_A_PRIV_HEX)
        val validEthEv = try {
            BaseTipReceipt.buildEvent(
                recipientPubkey = recipPub,
                asset = AssetId.ETH_BASE,
                txId = GOLDEN_ETH_TXID,
                baseAddress = RECIPIENT_ADDR,
                amountUnits = weiAmount,
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                basePrivateKey = privA,
                createdAt = 1_700_000_100
            )
        } finally {
            privA.fill(0)
        }

        val rpc = FakeBaseRpc()
        val (receipt, tx) = ethReceiptAndTx(
            txHash = GOLDEN_ETH_TXID,
            from = KEY_A_ADDR,
            to = RECIPIENT_ADDR,
            valueWei = weiAmount.add(BigInteger.ONE)
        )
        rpc.receipts[GOLDEN_ETH_TXID] = receipt
        rpc.txs[GOLDEN_ETH_TXID] = tx

        val verifier = BaseTipReceiptVerifier(db, rpc, nowMs = { 1_000_000L }, rateLimiter = TipVerificationRateLimiter(20))
        val ok = verifier.verify(validEthEv) { if (it == recipPub) kind0 else null }
        assertTrue("Expected Verified, got $ok", ok is BaseTipVerificationResult.Verified)
        val verified = ok as BaseTipVerificationResult.Verified
        assertEquals(AssetId.ETH_BASE, verified.asset)
        assertEquals(weiAmount, verified.amountUnits)
        assertEquals(KEY_A_ADDR, verified.evmFrom)
        assertTrue(verified.senderVerified)
        assertEquals(1, rpc.receiptCalls)
        assertEquals(1, rpc.txByHashCalls)

        val internalTxId = txHashOf(20)
        val internalEv = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.ETH_BASE,
            txId = internalTxId,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = weiAmount,
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_101
        )
        val (internalReceipt, internalTx) = ethReceiptAndTx(
            txHash = internalTxId,
            from = KEY_A_ADDR,
            to = FAKE_CONTRACT_ADDR,
            valueWei = weiAmount,
            input = "0x12345678"
        )
        rpc.receipts[internalTxId] = internalReceipt
        rpc.txs[internalTxId] = internalTx
        val internalRes = verifier.verify(internalEv) { if (it == recipPub) kind0 else null }
        assertTrue("Contract-internal ETH must be rejected, got $internalRes", internalRes is BaseTipVerificationResult.Rejected)
        assertEquals(2, rpc.receiptCalls)
        assertEquals(2, rpc.txByHashCalls)

        val deployTxId = txHashOf(21)
        val deployEv = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.ETH_BASE,
            txId = deployTxId,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = weiAmount,
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_102
        )
        val (deployReceipt, deployTx) = ethReceiptAndTx(
            txHash = deployTxId,
            from = KEY_A_ADDR,
            to = null,
            valueWei = weiAmount
        )
        rpc.receipts[deployTxId] = deployReceipt
        rpc.txs[deployTxId] = deployTx
        assertTrue(verifier.verify(deployEv) { if (it == recipPub) kind0 else null } is BaseTipVerificationResult.Rejected)
        assertEquals(3, rpc.receiptCalls)
        assertEquals(3, rpc.txByHashCalls)

        val wrongFromTxId = txHashOf(22)
        val wrongFromEv = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.ETH_BASE,
            txId = wrongFromTxId,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = weiAmount,
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_103
        )
        val (wfReceipt, wfTx) = ethReceiptAndTx(
            txHash = wrongFromTxId,
            from = KEY_B_ADDR,
            to = RECIPIENT_ADDR,
            valueWei = weiAmount
        )
        rpc.receipts[wrongFromTxId] = wfReceipt
        rpc.txs[wrongFromTxId] = wfTx
        assertTrue(verifier.verify(wrongFromEv) { if (it == recipPub) kind0 else null } is BaseTipVerificationResult.Rejected)
        assertEquals(4, rpc.receiptCalls)
        assertEquals(4, rpc.txByHashCalls)
    }

    @Test
    fun rejectsAddressNotFromValidSignedKind0AndDefersWhenKind0Missing(): Unit = runBlocking {
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (recipPriv, recipPub) = NostrKeyCrypto.generateKeyPair()
        val (otherPriv, otherPub) = NostrKeyCrypto.generateKeyPair()
        val amount = BigInteger.valueOf(1_000_000L)

        val ev = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = GOLDEN_USDC_TXID,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = amount,
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_100
        )
        val rpc = FakeBaseRpc()
        rpc.receipts[GOLDEN_USDC_TXID] = usdcReceipt(
            txHash = GOLDEN_USDC_TXID,
            logs = listOf(usdcLog(to = RECIPIENT_ADDR, amountUnits = amount))
        )
        val verifier = BaseTipReceiptVerifier(db, rpc, nowMs = { 1_000_000L }, rateLimiter = TipVerificationRateLimiter(20))

        assertTrue(verifier.verify(ev) { null } is BaseTipVerificationResult.Deferred)
        assertEquals(0, rpc.receiptCalls)

        val kind1ClaimReply = NostrEvent(
            pubkey = recipPub,
            createdAt = 1_700_000_050,
            kind = NostrKind.TEXT_NOTE,
            tags = emptyList(),
            content = """{"base_address":"$RECIPIENT_ADDR"}"""
        ).sign(recipPriv)
        assertTrue(verifier.verify(ev) { kind1ClaimReply } is BaseTipVerificationResult.Rejected)
        assertEquals(0, rpc.receiptCalls)

        val foreignKind0 = signedKind0(otherPriv, otherPub, RECIPIENT_ADDR)
        assertTrue(verifier.verify(ev) { foreignKind0 } is BaseTipVerificationResult.Rejected)
        assertEquals(0, rpc.receiptCalls)

        val validKind0 = signedKind0(recipPriv, recipPub, OTHER_ADDR)
        val tamperedKind0 = validKind0.copy(content = """{"base_address":"$RECIPIENT_ADDR"}""")
        assertTrue(verifier.verify(ev) { tamperedKind0 } is BaseTipVerificationResult.Rejected)
        assertEquals(0, rpc.receiptCalls)

        val noAddrKind0 = signedKind0(recipPriv, recipPub, baseAddress = null)
        assertTrue(verifier.verify(ev) { noAddrKind0 } is BaseTipVerificationResult.Rejected)
        assertEquals(0, rpc.receiptCalls)

        val badChecksum = "0xD8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        val badAddrKind0 = signedKind0(recipPriv, recipPub, baseAddress = badChecksum)
        assertTrue(verifier.verify(ev) { badAddrKind0 } is BaseTipVerificationResult.Rejected)
        assertEquals(0, rpc.receiptCalls)

        assertTrue(verifier.verify(ev) { validKind0 } is BaseTipVerificationResult.Rejected)
        assertEquals(0, rpc.receiptCalls)
    }

    @Test
    fun rejectsWrongRecipientAmountShortWrongAssetStatusZeroWrongContractWrongChainAndBadEvmSig(): Unit = runBlocking {
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (recipPriv, recipPub) = NostrKeyCrypto.generateKeyPair()
        val kind0 = signedKind0(recipPriv, recipPub, RECIPIENT_ADDR)
        val rpc = FakeBaseRpc()
        val verifier = BaseTipReceiptVerifier(db, rpc, nowMs = { 1_000_000L }, rateLimiter = TipVerificationRateLimiter(50))

        val txWrongRecip = txHashOf(30)
        rpc.receipts[txWrongRecip] = usdcReceipt(
            txHash = txWrongRecip,
            logs = listOf(usdcLog(to = OTHER_ADDR, amountUnits = BigInteger.valueOf(1_000_000L)))
        )
        val evWrongRecip = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = txWrongRecip,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = BigInteger.valueOf(1_000_000L),
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_100
        )
        assertTrue(verifier.verify(evWrongRecip) { kind0 } is BaseTipVerificationResult.Rejected)

        val txShortUsdc = txHashOf(31)
        rpc.receipts[txShortUsdc] = usdcReceipt(
            txHash = txShortUsdc,
            logs = listOf(usdcLog(to = RECIPIENT_ADDR, amountUnits = BigInteger.valueOf(999_999L)))
        )
        val evShortUsdc = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = txShortUsdc,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = BigInteger.valueOf(1_000_000L),
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_101
        )
        assertTrue(verifier.verify(evShortUsdc) { kind0 } is BaseTipVerificationResult.Rejected)

        val txShortEth = txHashOf(32)
        val (shortEthRec, shortEthTx) = ethReceiptAndTx(
            txHash = txShortEth,
            to = RECIPIENT_ADDR,
            valueWei = BigInteger.valueOf(329_999_999_999_999L)
        )
        rpc.receipts[txShortEth] = shortEthRec
        rpc.txs[txShortEth] = shortEthTx
        val evShortEth = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.ETH_BASE,
            txId = txShortEth,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = BigInteger.valueOf(330_000_000_000_000L),
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_102
        )
        assertTrue(verifier.verify(evShortEth) { kind0 } is BaseTipVerificationResult.Rejected)

        val txEthAsUsdc = txHashOf(33)
        val (ethRec, ethTx) = ethReceiptAndTx(txHash = txEthAsUsdc, to = RECIPIENT_ADDR, valueWei = BigInteger.valueOf(1_000_000L))
        rpc.receipts[txEthAsUsdc] = ethRec
        rpc.txs[txEthAsUsdc] = ethTx
        val evEthClaimedUsdc = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = txEthAsUsdc,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = BigInteger.valueOf(1_000_000L),
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_103
        )
        assertTrue(verifier.verify(evEthClaimedUsdc) { kind0 } is BaseTipVerificationResult.Rejected)

        val txUsdcAsEth = txHashOf(34)
        rpc.receipts[txUsdcAsEth] = usdcReceipt(
            txHash = txUsdcAsEth,
            logs = listOf(usdcLog(to = RECIPIENT_ADDR, amountUnits = BigInteger.valueOf(1_000_000L)))
        )
        rpc.txs[txUsdcAsEth] = BaseTransaction(
            hash = txUsdcAsEth,
            from = KEY_A_ADDR,
            to = BaseConstants.USDC_CONTRACT,
            value = BigInteger.ZERO,
            nonce = BigInteger.ZERO,
            input = "0xa9059cbb",
            blockNumber = BigInteger.valueOf(25_000_001L),
            blockHash = SAMPLE_BLOCK_HASH,
            chainId = BaseConstants.CHAIN_ID_BIG
        )
        val evUsdcClaimedEth = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.ETH_BASE,
            txId = txUsdcAsEth,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = BigInteger.valueOf(1_000_000L),
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_104
        )
        assertTrue(verifier.verify(evUsdcClaimedEth) { kind0 } is BaseTipVerificationResult.Rejected)

        val txRevertedUsdc = txHashOf(35)
        rpc.receipts[txRevertedUsdc] = usdcReceipt(
            txHash = txRevertedUsdc,
            status = 0,
            logs = listOf(usdcLog(to = RECIPIENT_ADDR, amountUnits = BigInteger.valueOf(1_000_000L)))
        )
        val evRevUsdc = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = txRevertedUsdc,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = BigInteger.valueOf(1_000_000L),
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_105
        )
        assertTrue(verifier.verify(evRevUsdc) { kind0 } is BaseTipVerificationResult.Rejected)

        val txRevertedEth = txHashOf(36)
        val (revEthRec, revEthTx) = ethReceiptAndTx(
            txHash = txRevertedEth,
            to = RECIPIENT_ADDR,
            valueWei = BigInteger.valueOf(1_000_000L),
            status = 0
        )
        rpc.receipts[txRevertedEth] = revEthRec
        rpc.txs[txRevertedEth] = revEthTx
        val evRevEth = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.ETH_BASE,
            txId = txRevertedEth,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = BigInteger.valueOf(1_000_000L),
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_106
        )
        assertTrue(verifier.verify(evRevEth) { kind0 } is BaseTipVerificationResult.Rejected)

        val txWrongContract = txHashOf(37)
        rpc.receipts[txWrongContract] = usdcReceipt(
            txHash = txWrongContract,
            logs = listOf(
                usdcLog(contract = FAKE_CONTRACT_ADDR, to = RECIPIENT_ADDR, amountUnits = BigInteger.valueOf(1_000_000L)),
                usdcLog(contract = BaseConstants.USDC_CONTRACT, to = RECIPIENT_ADDR, amountUnits = BigInteger.valueOf(1_000_000L), removed = true),
                BaseReceiptLog(
                    address = BaseConstants.USDC_CONTRACT,
                    topics = listOf(
                        BaseConstants.ERC20_TRANSFER_TOPIC,
                        BaseOnChainPaymentVerifier.encodeIndexedAddressTopic(KEY_A_ADDR),
                        "0x000000000000000000000001" + RECIPIENT_ADDR.removePrefix("0x").lowercase()
                    ),
                    dataHex = uint256Hex(BigInteger.valueOf(1_000_000L))
                )
            )
        )
        val evWrongContract = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = txWrongContract,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = BigInteger.valueOf(1_000_000L),
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_107
        )
        assertTrue(verifier.verify(evWrongContract) { kind0 } is BaseTipVerificationResult.Rejected)
        assertEquals(8, rpc.receiptCalls)

        val rpcCallsBeforeLocal = rpc.receiptCalls
        val privAForChain = hexToBytes(KEY_A_PRIV_HEX)
        val wrongChainSig = try {
            BaseTipReceipt.signPayerProof(
                asset = AssetId.USDC_BASE,
                txId = txHashOf(38),
                senderNostrPubkey = senderPub,
                recipientPubkey = recipPub,
                amountUnits = BigInteger.valueOf(1_000_000L),
                basePrivateKey = privAForChain
            )
        } finally {
            privAForChain.fill(0)
        }
        val wrongChainEv = rawTipEvent(
            recipientPubkey = recipPub,
            assetWire = "usdc_base",
            chainId = "84532",
            txId = txHashOf(38),
            baseAddress = RECIPIENT_ADDR,
            amountUnits = "1000000",
            evmFrom = KEY_A_ADDR,
            evmSig = wrongChainSig,
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_108
        )
        val wrongChainRes = verifier.verify(wrongChainEv) { kind0 }
        assertTrue(wrongChainRes is BaseTipVerificationResult.Rejected)
        assertTrue((wrongChainRes as BaseTipVerificationResult.Rejected).reason.contains("chain_id"))
        assertNull(db.getVerifiedTipReceipt(wrongChainEv.id))

        val privB = hexToBytes(KEY_B_PRIV_HEX)
        val wrongKeySig = try {
            BaseTipReceipt.signPayerProof(
                asset = AssetId.USDC_BASE,
                txId = txHashOf(39),
                senderNostrPubkey = senderPub,
                recipientPubkey = recipPub,
                amountUnits = BigInteger.valueOf(1_000_000L),
                basePrivateKey = privB
            )
        } finally {
            privB.fill(0)
        }
        val badSigEv = rawTipEvent(
            recipientPubkey = recipPub,
            txId = txHashOf(39),
            evmFrom = KEY_A_ADDR,
            evmSig = wrongKeySig,
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_109
        )
        assertTrue(verifier.verify(badSigEv) { kind0 } is BaseTipVerificationResult.Rejected)
        assertNull(db.getVerifiedTipReceipt(badSigEv.id))

        val badVSig = GOLDEN_USDC_SIG.dropLast(2) + "1d"
        val badVEv = rawTipEvent(
            recipientPubkey = recipPub,
            txId = GOLDEN_USDC_TXID,
            evmFrom = KEY_A_ADDR,
            evmSig = badVSig,
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_110
        )
        assertTrue(verifier.verify(badVEv) { kind0 } is BaseTipVerificationResult.Rejected)
        assertNull(db.getVerifiedTipReceipt(badVEv.id))

        assertTrue(verifier.verify(evWrongRecip.copy(content = "tampered")) { kind0 } is BaseTipVerificationResult.Rejected)
        assertTrue(verifier.verify(evWrongRecip.copy(kind = NostrKind.KASPA_TIP_RECEIPT)) { kind0 } is BaseTipVerificationResult.Rejected)
        assertEquals(rpcCallsBeforeLocal, rpc.receiptCalls)
    }

    @Test
    fun enforcesSlidingWindowRateLimitOfTwentyChecksPerMinute(): Unit = runBlocking {
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (recipPriv, recipPub) = NostrKeyCrypto.generateKeyPair()
        val kind0 = signedKind0(recipPriv, recipPub, RECIPIENT_ADDR)
        val rpc = FakeBaseRpc()
        var clock = 10_000_000L
        val verifier = BaseTipReceiptVerifier(db, rpc, nowMs = { clock }, rateLimiter = TipVerificationRateLimiter(20))

        for (i in 0 until 20) {
            val txId = txHashOf(100 + i)
            rpc.receipts[txId] = usdcReceipt(
                txHash = txId,
                logs = listOf(usdcLog(to = RECIPIENT_ADDR, amountUnits = BigInteger.valueOf(1_000_000L)))
            )
            val ev = signedTipEvent(
                recipientPubkey = recipPub,
                asset = AssetId.USDC_BASE,
                txId = txId,
                baseAddress = RECIPIENT_ADDR,
                amountUnits = BigInteger.valueOf(1_000_000L),
                senderNostrPubkeyHex = senderPub,
                senderNostrPrivateKeyHex = senderPriv,
                createdAt = 1_700_000_200 + i
            )
            val res = verifier.verify(ev) { kind0 }
            assertTrue("Check $i should verify, got $res", res is BaseTipVerificationResult.Verified)
            assertTrue((res as BaseTipVerificationResult.Verified).senderVerified)
        }
        assertEquals(20, rpc.receiptCalls)

        val tx21 = txHashOf(120)
        rpc.receipts[tx21] = usdcReceipt(
            txHash = tx21,
            logs = listOf(usdcLog(to = RECIPIENT_ADDR, amountUnits = BigInteger.valueOf(1_000_000L)))
        )
        val ev21 = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = tx21,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = BigInteger.valueOf(1_000_000L),
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_220
        )
        assertTrue(verifier.verify(ev21) { kind0 } is BaseTipVerificationResult.Deferred)
        assertEquals(20, rpc.receiptCalls)

        clock += 60_001L
        val res21 = verifier.verify(ev21) { kind0 }
        assertTrue(res21 is BaseTipVerificationResult.Verified)
        assertTrue((res21 as BaseTipVerificationResult.Verified).senderVerified)
        assertEquals(21, rpc.receiptCalls)
    }

    @Test
    fun preventsDoubleCreditAcrossDifferentEventIdsAndFreshVerifierInstances(): Unit = runBlocking {
        val (sender1Priv, sender1Pub) = NostrKeyCrypto.generateKeyPair()
        val (sender2Priv, sender2Pub) = NostrKeyCrypto.generateKeyPair()
        val (recipPriv, recipPub) = NostrKeyCrypto.generateKeyPair()
        val kind0 = signedKind0(recipPriv, recipPub, RECIPIENT_ADDR)
        val amount = BigInteger.valueOf(5_000_000L)
        val sharedTxId = txHashOf(200)

        val rpc = FakeBaseRpc()
        rpc.receipts[sharedTxId] = usdcReceipt(
            txHash = sharedTxId,
            from = KEY_A_ADDR,
            logs = listOf(usdcLog(from = KEY_A_ADDR, to = RECIPIENT_ADDR, amountUnits = amount))
        )

        val ev1 = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = sharedTxId,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = amount,
            senderNostrPubkeyHex = sender1Pub,
            senderNostrPrivateKeyHex = sender1Priv,
            createdAt = 1_700_000_300
        )
        val ev2SameSender = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = sharedTxId,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = amount,
            senderNostrPubkeyHex = sender1Pub,
            senderNostrPrivateKeyHex = sender1Priv,
            createdAt = 1_700_000_301
        )
        val ev3OtherSender = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = sharedTxId,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = amount,
            senderNostrPubkeyHex = sender2Pub,
            senderNostrPrivateKeyHex = sender2Priv,
            createdAt = 1_700_000_302
        )

        val verifier1 = BaseTipReceiptVerifier(db, rpc, nowMs = { 1_000_000L }, rateLimiter = TipVerificationRateLimiter(20))
        val firstRes = verifier1.verify(ev1) { kind0 }
        assertTrue(firstRes is BaseTipVerificationResult.Verified)
        assertTrue((firstRes as BaseTipVerificationResult.Verified).senderVerified)
        assertEquals(1, rpc.receiptCalls)

        val verifier2 = BaseTipReceiptVerifier(db, rpc, nowMs = { 2_000_000L }, rateLimiter = TipVerificationRateLimiter(20))
        assertTrue(verifier2.verify(ev2SameSender) { kind0 } is BaseTipVerificationResult.Rejected)
        assertTrue(verifier2.verify(ev3OtherSender) { kind0 } is BaseTipVerificationResult.Rejected)
        assertEquals(1, rpc.receiptCalls)

        val competingClaim = db.tryClaimVerifiedTipReceipt(
            VerifiedBaseTipReceiptCache(
                eventId = "ff".repeat(32),
                txId = sharedTxId,
                asset = AssetId.USDC_BASE,
                postId = "",
                recipientPubkey = recipPub,
                recipientAddress = RECIPIENT_ADDR,
                amountUnits = amount,
                verified = true,
                checkedAtMs = 3_000_000L,
                evmFrom = KEY_A_ADDR,
                senderVerified = true
            )
        )
        assertFalse(competingClaim)
        assertEquals(ev1.id.lowercase(Locale.ROOT), db.getVerifiedTipReceiptByTxId(sharedTxId)?.eventId)
    }

    @Test
    fun defersOnRpcUnreachableAndUnminedReceiptAndClearsCacheOnWipe(): Unit = runBlocking {
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (recipPriv, recipPub) = NostrKeyCrypto.generateKeyPair()
        val kind0 = signedKind0(recipPriv, recipPub, RECIPIENT_ADDR)
        val amount = BigInteger.valueOf(1_000_000L)
        val txId = txHashOf(300)

        val ev = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = txId,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = amount,
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_400
        )

        val rpc = FakeBaseRpc()
        val verifier = BaseTipReceiptVerifier(db, rpc, nowMs = { 1_000_000L }, rateLimiter = TipVerificationRateLimiter(20))

        rpc.throwOnReceipt = BaseRpcUnavailableException("all endpoints down")
        assertTrue(verifier.verify(ev) { kind0 } is BaseTipVerificationResult.Deferred)
        assertNull(db.getVerifiedTipReceipt(ev.id))

        rpc.throwOnReceipt = null
        assertTrue(verifier.verify(ev) { kind0 } is BaseTipVerificationResult.Deferred)
        assertNull(db.getVerifiedTipReceipt(ev.id))

        rpc.receipts[txId] = usdcReceipt(
            txHash = txId,
            logs = listOf(usdcLog(to = RECIPIENT_ADDR, amountUnits = amount))
        )
        val minedRes = verifier.verify(ev) { kind0 }
        assertTrue(minedRes is BaseTipVerificationResult.Verified)
        assertEquals(KEY_A_ADDR, (minedRes as BaseTipVerificationResult.Verified).evmFrom)
        assertTrue(minedRes.senderVerified)
        assertNotNull(db.getVerifiedTipReceipt(ev.id))

        db.wipeAll()
        assertNull(db.getVerifiedTipReceipt(ev.id))
        assertNull(db.getVerifiedTipReceiptByTxId(txId))
    }

    @Test
    fun endToEndWithBaseRpcClientAndMockWebServerVerifiesUsdcAndEthTips(): Unit = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val client = OkHttpClient().also { trackedClients += it }
            val rpcClient = BaseRpcClient(
                endpoints = listOf(server.url("/").toString()),
                clientProvider = { client },
                ioDispatcher = Dispatchers.IO,
                requestTimeoutMs = 5_000L,
                maxResponseBytes = BaseRpcClient.MAX_RESPONSE_BYTES,
                trackConnectionAdvisor = false
            )

            val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
            val (recipPriv, recipPub) = NostrKeyCrypto.generateKeyPair()
            val kind0 = signedKind0(recipPriv, recipPub, RECIPIENT_ADDR)

            val usdcAmount = BigInteger.valueOf(1_500_000L)
            val ethAmount = BigInteger.valueOf(330_000_000_000_000L)
            val privA = hexToBytes(KEY_A_PRIV_HEX)
            val usdcEv: NostrEvent
            val ethEv: NostrEvent
            try {
                usdcEv = BaseTipReceipt.buildEvent(
                    recipientPubkey = recipPub,
                    asset = AssetId.USDC_BASE,
                    txId = GOLDEN_USDC_TXID,
                    baseAddress = RECIPIENT_ADDR,
                    amountUnits = usdcAmount,
                    senderNostrPubkeyHex = senderPub,
                    senderNostrPrivateKeyHex = senderPriv,
                    basePrivateKey = privA,
                    createdAt = 1_700_000_500
                )
                ethEv = BaseTipReceipt.buildEvent(
                    recipientPubkey = recipPub,
                    asset = AssetId.ETH_BASE,
                    txId = GOLDEN_ETH_TXID,
                    baseAddress = RECIPIENT_ADDR,
                    amountUnits = ethAmount,
                    senderNostrPubkeyHex = senderPub,
                    senderNostrPrivateKeyHex = senderPriv,
                    basePrivateKey = privA,
                    createdAt = 1_700_000_501
                )
            } finally {
                privA.fill(0)
            }

            fun rpcOk(id: Int, resultJson: String): MockResponse =
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Connection", "close")
                    .body("""{"jsonrpc":"2.0","id":$id,"result":$resultJson}""")
                    .build()

            val fromTopic = BaseOnChainPaymentVerifier.encodeIndexedAddressTopic(KEY_A_ADDR)
            val toTopic = BaseOnChainPaymentVerifier.encodeIndexedAddressTopic(RECIPIENT_ADDR)

            server.enqueue(rpcOk(1, """"0x2105""""))
            server.enqueue(
                rpcOk(
                    2,
                    """{
                        "transactionHash":"$GOLDEN_USDC_TXID",
                        "blockNumber":"0x17d7841",
                        "blockHash":"$SAMPLE_BLOCK_HASH",
                        "from":"$KEY_A_ADDR",
                        "to":"${BaseConstants.USDC_CONTRACT}",
                        "status":"0x1",
                        "gasUsed":"0xd6d8",
                        "logs":[{
                            "address":"${BaseConstants.USDC_CONTRACT}",
                            "topics":["${BaseConstants.ERC20_TRANSFER_TOPIC}","$fromTopic","$toTopic"],
                            "data":"${uint256Hex(usdcAmount)}",
                            "logIndex":"0x0",
                            "removed":false
                        }]
                    }"""
                )
            )
            server.enqueue(
                rpcOk(
                    3,
                    """{
                        "transactionHash":"$GOLDEN_ETH_TXID",
                        "blockNumber":"0x17d7842",
                        "blockHash":"$SAMPLE_BLOCK_HASH",
                        "from":"$KEY_A_ADDR",
                        "to":"$RECIPIENT_ADDR",
                        "status":"0x1",
                        "gasUsed":"0x5208",
                        "logs":[]
                    }"""
                )
            )
            server.enqueue(
                rpcOk(
                    4,
                    """{
                        "hash":"$GOLDEN_ETH_TXID",
                        "from":"$KEY_A_ADDR",
                        "to":"$RECIPIENT_ADDR",
                        "value":"${BaseRpcClient.encodeHexQuantity(ethAmount)}",
                        "nonce":"0x1",
                        "input":"0x",
                        "blockNumber":"0x17d7842",
                        "blockHash":"$SAMPLE_BLOCK_HASH",
                        "chainId":"0x2105"
                    }"""
                )
            )

            val verifier = BaseTipReceiptVerifier(db, rpcClient, nowMs = { 1_000_000L }, rateLimiter = TipVerificationRateLimiter(20))

            val usdcRes = verifier.verify(usdcEv) { if (it == recipPub) kind0 else null }
            assertTrue("Expected USDC Verified, got $usdcRes", usdcRes is BaseTipVerificationResult.Verified)
            assertEquals(AssetId.USDC_BASE, (usdcRes as BaseTipVerificationResult.Verified).asset)
            assertEquals(usdcAmount, usdcRes.amountUnits)
            assertEquals(KEY_A_ADDR, usdcRes.evmFrom)
            assertTrue(usdcRes.senderVerified)

            val ethRes = verifier.verify(ethEv) { if (it == recipPub) kind0 else null }
            assertTrue("Expected ETH Verified, got $ethRes", ethRes is BaseTipVerificationResult.Verified)
            assertEquals(AssetId.ETH_BASE, (ethRes as BaseTipVerificationResult.Verified).asset)
            assertEquals(ethAmount, ethRes.amountUnits)
            assertEquals(KEY_A_ADDR, ethRes.evmFrom)
            assertTrue(ethRes.senderVerified)
        } finally {
            server.close()
        }
    }

    @Test
    fun tipVerificationWhoseRpcReturnsAfterWipeWritesNothingAndDoesNotRecreateDatabase(): Unit = runBlocking {
        val dbFile = context.getDatabasePath(BaseDatabase.DB_NAME)
        BaseWalletRuntime.resetAndJoinForTests()
        BaseDatabase.closeAndDeleteDatabase(context)
        assertFalse(dbFile.exists())

        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (recipPriv, recipPub) = NostrKeyCrypto.generateKeyPair()
        val kind0 = signedKind0(recipPriv, recipPub, RECIPIENT_ADDR)
        val amount = BigInteger.valueOf(2_000_000L)

        val txVerified = txHashOf(501)
        val evVerified = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = txVerified,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = amount,
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_601
        )
        val rpc1 = FakeBaseRpc()
        rpc1.receipts[txVerified] = usdcReceipt(
            txHash = txVerified,
            from = KEY_A_ADDR,
            logs = listOf(usdcLog(from = KEY_A_ADDR, to = RECIPIENT_ADDR, amountUnits = amount))
        )
        val rpcEntered1 = CompletableDeferred<Unit>()
        val releaseRpc1 = CountDownLatch(1)
        rpc1.onReceiptFetch = {
            rpcEntered1.complete(Unit)
            releaseRpc1.await(15, TimeUnit.SECONDS)
        }

        val diskDb1 = BaseDatabase.getInstance(context)
        val claimedCount1 = AtomicInteger(0)
        val verifier1 = BaseTipReceiptVerifier(
            db = diskDb1,
            rpc = rpc1,
            nowMs = { 5_000_000L },
            rateLimiter = TipVerificationRateLimiter(20)
        )

        val verifyJob1 = async(Dispatchers.IO) {
            verifier1.verify(
                ev = evVerified,
                onClaimed = { claimedCount1.incrementAndGet() }
            ) { if (it == recipPub) kind0 else null }
        }
        rpcEntered1.await()
        assertTrue(dbFile.exists())

        val wiped1 = try {
            BaseWalletRuntime.wipe(context)
        } finally {
            releaseRpc1.countDown()
        }
        val res1 = verifyJob1.await()

        assertTrue(wiped1)
        assertEquals(BaseTipVerificationResult.Deferred(BaseTipReceiptVerifier.WALLET_WIPED_REASON), res1)
        assertEquals(0, claimedCount1.get())
        assertTrue(diskDb1.isClosedForWipe)
        assertFalse("base_wallet.db must not exist after in-flight verified tip returns post-wipe", dbFile.exists())

        val txRefuted = txHashOf(502)
        val evRefuted = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = txRefuted,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = amount,
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_602
        )
        val rpc2 = FakeBaseRpc()
        rpc2.receipts[txRefuted] = usdcReceipt(
            txHash = txRefuted,
            from = KEY_A_ADDR,
            status = 0,
            logs = listOf(usdcLog(from = KEY_A_ADDR, to = RECIPIENT_ADDR, amountUnits = amount))
        )
        val rpcEntered2 = CompletableDeferred<Unit>()
        val releaseRpc2 = CountDownLatch(1)
        rpc2.onReceiptFetch = {
            rpcEntered2.complete(Unit)
            releaseRpc2.await(15, TimeUnit.SECONDS)
        }

        val diskDb2 = BaseDatabase.getInstance(context)
        val claimedCount2 = AtomicInteger(0)
        val verifier2 = BaseTipReceiptVerifier(
            db = diskDb2,
            rpc = rpc2,
            nowMs = { 5_000_001L },
            rateLimiter = TipVerificationRateLimiter(20)
        )

        val verifyJob2 = async(Dispatchers.IO) {
            verifier2.verify(
                ev = evRefuted,
                onClaimed = { claimedCount2.incrementAndGet() }
            ) { if (it == recipPub) kind0 else null }
        }
        rpcEntered2.await()

        val wiped2 = try {
            BaseWalletRuntime.wipe(context)
        } finally {
            releaseRpc2.countDown()
        }
        val res2 = verifyJob2.await()

        assertTrue(wiped2)
        assertEquals(BaseTipVerificationResult.Deferred(BaseTipReceiptVerifier.WALLET_WIPED_REASON), res2)
        assertEquals(0, claimedCount2.get())
        assertTrue(diskDb2.isClosedForWipe)
        assertFalse("base_wallet.db must not exist after in-flight refuted tip returns post-wipe", dbFile.exists())
    }

    @Test
    fun tipVerificationDefersWithoutWritingWhenWipingFlagActiveOrGenerationChangedOrDbClosed(): Unit = runBlocking {
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (recipPriv, recipPub) = NostrKeyCrypto.generateKeyPair()
        val kind0 = signedKind0(recipPriv, recipPub, RECIPIENT_ADDR)
        val amount = BigInteger.valueOf(1_000_000L)

        val txWiping = txHashOf(510)
        val evWiping = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = txWiping,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = amount,
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_701
        )
        val rpcA = FakeBaseRpc()
        rpcA.receipts[txWiping] = usdcReceipt(
            txHash = txWiping,
            from = KEY_A_ADDR,
            logs = listOf(usdcLog(from = KEY_A_ADDR, to = RECIPIENT_ADDR, amountUnits = amount))
        )
        val rpcEnteredA = CompletableDeferred<Unit>()
        val releaseRpcA = CountDownLatch(1)
        rpcA.onReceiptFetch = {
            rpcEnteredA.complete(Unit)
            releaseRpcA.await(15, TimeUnit.SECONDS)
        }
        val claimedA = AtomicInteger(0)
        val verifierA = BaseTipReceiptVerifier(db, rpcA, nowMs = { 6_000_000L }, rateLimiter = TipVerificationRateLimiter(20))

        val jobA = async(Dispatchers.IO) {
            verifierA.verify(evWiping, onClaimed = { claimedA.incrementAndGet() }) { kind0 }
        }
        rpcEnteredA.await()

        val resA: BaseTipVerificationResult
        FeedAccount.beginExternalPanicWipe()
        try {
            releaseRpcA.countDown()
            resA = jobA.await()
        } finally {
            releaseRpcA.countDown()
            FeedAccount.endExternalPanicWipe()
            FeedAccount.resetForTests()
        }
        assertEquals(BaseTipVerificationResult.Deferred(BaseTipReceiptVerifier.WALLET_WIPED_REASON), resA)
        assertEquals(0, claimedA.get())
        assertNull(db.getVerifiedTipReceipt(evWiping.id))
        assertNull(db.getVerifiedTipReceiptByTxId(txWiping))

        val txWipeAll = txHashOf(511)
        val evWipeAll = signedTipEvent(
            recipientPubkey = recipPub,
            asset = AssetId.USDC_BASE,
            txId = txWipeAll,
            baseAddress = RECIPIENT_ADDR,
            amountUnits = amount,
            senderNostrPubkeyHex = senderPub,
            senderNostrPrivateKeyHex = senderPriv,
            createdAt = 1_700_000_702
        )
        val rpcB = FakeBaseRpc()
        rpcB.receipts[txWipeAll] = usdcReceipt(
            txHash = txWipeAll,
            from = KEY_A_ADDR,
            logs = listOf(usdcLog(from = KEY_A_ADDR, to = RECIPIENT_ADDR, amountUnits = amount))
        )
        val rpcEnteredB = CompletableDeferred<Unit>()
        val releaseRpcB = CountDownLatch(1)
        rpcB.onReceiptFetch = {
            rpcEnteredB.complete(Unit)
            releaseRpcB.await(15, TimeUnit.SECONDS)
        }
        val claimedB = AtomicInteger(0)
        val verifierB = BaseTipReceiptVerifier(db, rpcB, nowMs = { 6_000_001L }, rateLimiter = TipVerificationRateLimiter(20))

        val jobB = async(Dispatchers.IO) {
            verifierB.verify(evWipeAll, onClaimed = { claimedB.incrementAndGet() }) { kind0 }
        }
        rpcEnteredB.await()
        try {
            db.wipeAll()
        } finally {
            releaseRpcB.countDown()
        }
        val resB = jobB.await()
        assertEquals(BaseTipVerificationResult.Deferred(BaseTipReceiptVerifier.WALLET_WIPED_REASON), resB)
        assertEquals(0, claimedB.get())
        assertNull(db.getVerifiedTipReceipt(evWipeAll.id))
        assertNull(db.getVerifiedTipReceiptByTxId(txWipeAll))

        val dbFile = context.getDatabasePath(BaseDatabase.DB_NAME)
        BaseDatabase.closeAndDeleteDatabase(context)
        val closedDb = BaseDatabase.getInstance(context)
        assertTrue(BaseDatabase.closeAndDeleteDatabase(context))
        assertTrue(closedDb.isClosedForWipe)
        assertFalse(dbFile.exists())

        val rpcC = FakeBaseRpc()
        val claimedC = AtomicInteger(0)
        val verifierC = BaseTipReceiptVerifier(closedDb, rpcC, nowMs = { 6_000_002L }, rateLimiter = TipVerificationRateLimiter(20))
        val resC = verifierC.verify(evWipeAll, onClaimed = { claimedC.incrementAndGet() }) { kind0 }
        assertEquals(BaseTipVerificationResult.Deferred(BaseTipReceiptVerifier.WALLET_WIPED_REASON), resC)
        assertEquals(0, claimedC.get())
        assertEquals(0, rpcC.receiptCalls)
        assertFalse(dbFile.exists())

        val throwOnWrite = AtomicBoolean(false)
        val throwingWriteDb = object : BaseDatabase(context, inMemory = true) {
            override fun getWritableDatabase(): SQLiteDatabase {
                if (throwOnWrite.get()) throw BaseDatabaseClosedException()
                return super.getWritableDatabase()
            }
        }
        try {
            val rpcD = FakeBaseRpc()
            rpcD.receipts[txWipeAll] = usdcReceipt(
                txHash = txWipeAll,
                from = KEY_A_ADDR,
                logs = listOf(usdcLog(from = KEY_A_ADDR, to = RECIPIENT_ADDR, amountUnits = amount))
            )
            rpcD.onReceiptFetch = {
                throwOnWrite.set(true)
            }
            val claimedD = AtomicInteger(0)
            val verifierD = BaseTipReceiptVerifier(
                throwingWriteDb,
                rpcD,
                nowMs = { 6_000_003L },
                rateLimiter = TipVerificationRateLimiter(20)
            )
            val resD = verifierD.verify(evWipeAll, onClaimed = { claimedD.incrementAndGet() }) { kind0 }
            assertEquals(BaseTipVerificationResult.Deferred(BaseTipReceiptVerifier.WALLET_WIPED_REASON), resD)
            assertEquals(0, claimedD.get())
            assertEquals(1, rpcD.receiptCalls)
        } finally {
            runCatching { throwingWriteDb.close() }
        }
    }
}
