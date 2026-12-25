package app.kyrn.base

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import app.kyrn.kaspa.ChatPaymentProtocol
import app.kyrn.kaspa.TipVerificationRateLimiter
import app.kyrn.kaspa.core.KaspaWalletKey
import app.kyrn.net.HttpClientProvider
import app.kyrn.nostr.NostrKind
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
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
import java.math.BigInteger
import java.util.Locale
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BaseChatPaymentProtocolTest {
    private companion object {
        const val KEY_A_ENTROPY_HEX = "68a79eaca2324873eacc50cb9c6eca8cc68ea5d936f98787c60c7ebc74e6ce7c"
        const val KEY_A_PRIV_HEX = "0xd224f35c694af7f12be4ba18ac5a9e1ac774633200ab2302d23839cef0a12f03"
        const val PAYER_ADDR = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val KEY_B_PRIV_HEX = "0x1053fae1b3ac64f178bcc21026fd06a3f4544ec2f35338b001f02d1d8efa3d5f"
        const val KEY_B_ADDR = "0xF278cF59F82eDcf871d630F28EcC8056f25C1cdb"

        const val OWN_ADDR = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        const val OTHER_ADDR = "0x5aAeb6053F3E94C9b9A09f33669435E7Ef1BeAed"
        const val FAKE_CONTRACT = "0xfB6916095ca1df60bB79Ce92cE3Ea74c37c5d359"

        const val SENDER_PUB =
            "1111111111111111111111111111111111111111111111111111111111111111"
        const val RECIPIENT_PUB =
            "2222222222222222222222222222222222222222222222222222222222222222"
        const val OTHER_SENDER_PUB =
            "3333333333333333333333333333333333333333333333333333333333333333"
        const val OTHER_RECIPIENT_PUB =
            "4444444444444444444444444444444444444444444444444444444444444444"

        const val USDC_TXID =
            "0xabababababababababababababababababababababababababababababababab"
        const val ETH_TXID =
            "0xcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd"
        const val SAMPLE_BLOCK_HASH =
            "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

        val SECP256K1_N = BigInteger(
            "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141",
            16
        )
    }

    private class FakeBaseRpc : BaseRpc {
        val receipts = mutableMapOf<String, BaseTransactionReceipt>()
        val txs = mutableMapOf<String, BaseTransaction>()
        var throwOnReceipt: Throwable? = null
        var throwOnTxByHash: Throwable? = null
        var onReceiptFetch: ((String) -> Unit)? = null
        var receiptCalls = 0
        var txByHashCalls = 0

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

        override suspend fun blockNumber(): BigInteger = BigInteger.valueOf(25_000_000L)
    }

    private lateinit var context: Context
    private lateinit var db: BaseDatabase
    private val trackedClients = mutableListOf<OkHttpClient>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = BaseDatabase.createInMemoryForTests(context)
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
        runCatching { BaseDatabase.closeAndDeleteDatabase(context) }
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

    private fun signedPayload(
        txId: String,
        asset: AssetId,
        amountUnits: BigInteger,
        baseAddress: String = OWN_ADDR,
        senderNostrPubkey: String = SENDER_PUB,
        recipientPubkey: String = RECIPIENT_PUB,
        privateKeyHex: String = KEY_A_PRIV_HEX,
        isTipNotice: Boolean = false
    ): BaseChatPaymentTagPayload {
        val priv = hexToBytes(privateKeyHex)
        val tags = try {
            BaseChatPaymentProtocol.buildExtraTags(
                txId = txId,
                asset = asset,
                amountUnits = amountUnits,
                baseAddress = baseAddress,
                senderNostrPubkey = senderNostrPubkey,
                recipientPubkey = recipientPubkey,
                basePrivateKey = priv,
                isTipNotice = isTipNotice
            )
        } finally {
            priv.fill(0)
        }
        return BaseChatPaymentProtocol.parseRumorTags(tags)!!
    }

    private fun uint256Hex(value: BigInteger): String =
        BaseRpcClient.encodeHexData(Erc20.encodeUint256(value))

    private fun usdcReceipt(
        txHash: String,
        contract: String = BaseConstants.USDC_CONTRACT,
        from: String = PAYER_ADDR,
        to: String = OWN_ADDR,
        amountUnits: BigInteger,
        status: Int = 1
    ): BaseTransactionReceipt = BaseTransactionReceipt(
        transactionHash = txHash.lowercase(Locale.ROOT),
        blockNumber = BigInteger.valueOf(25_000_100L),
        blockHash = SAMPLE_BLOCK_HASH,
        from = from,
        to = BaseConstants.USDC_CONTRACT,
        status = status,
        gasUsed = BigInteger.valueOf(55_000L),
        logs = listOf(
            BaseReceiptLog(
                address = contract,
                topics = listOf(
                    BaseConstants.ERC20_TRANSFER_TOPIC,
                    BaseOnChainPaymentVerifier.encodeIndexedAddressTopic(from),
                    BaseOnChainPaymentVerifier.encodeIndexedAddressTopic(to)
                ),
                dataHex = uint256Hex(amountUnits),
                logIndex = BigInteger.ZERO,
                removed = false
            )
        )
    )

    private fun ethReceiptAndTx(
        txHash: String,
        from: String = PAYER_ADDR,
        to: String? = OWN_ADDR,
        valueWei: BigInteger,
        status: Int = 1
    ): Pair<BaseTransactionReceipt, BaseTransaction> {
        val cleanHash = txHash.lowercase(Locale.ROOT)
        val blockNum = BigInteger.valueOf(25_000_101L)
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
            nonce = BigInteger.TWO,
            input = "0x",
            blockNumber = blockNum,
            blockHash = SAMPLE_BLOCK_HASH,
            chainId = BaseConstants.CHAIN_ID_BIG
        )
        return receipt to tx
    }

    @Test
    fun exactSignedTextAndEip191DigestForFixedInput() {
        val usdcAmount = BigInteger.valueOf(1_500_000L)
        val expectedUsdcText =
            "kyrn-chat-pay-v1:usdc_base:$USDC_TXID:$SENDER_PUB:$RECIPIENT_PUB:1500000"
        val actualUsdcText = BaseChatPaymentProtocol.payerProofMessage(
            asset = AssetId.USDC_BASE,
            txId = USDC_TXID.uppercase(Locale.ROOT).replace("0X", "0x"),
            senderNostrPubkey = SENDER_PUB.uppercase(Locale.ROOT),
            recipientPubkey = RECIPIENT_PUB.uppercase(Locale.ROOT),
            amountUnits = usdcAmount
        )
        assertEquals(expectedUsdcText, actualUsdcText)

        val ethAmount = BigInteger.valueOf(330_000_000_000_000L)
        val expectedEthText =
            "kyrn-chat-pay-v1:eth_base:$ETH_TXID:$SENDER_PUB:$RECIPIENT_PUB:330000000000000"
        val actualEthText = BaseChatPaymentProtocol.payerProofMessage(
            asset = AssetId.ETH_BASE,
            txId = ETH_TXID,
            senderNostrPubkey = SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            amountUnits = ethAmount
        )
        assertEquals(expectedEthText, actualEthText)

        val expectedUsdcDigest = BaseSigner.eip191Digest(expectedUsdcText)
        val expectedEthDigest = BaseSigner.eip191Digest(expectedEthText)

        val privA = hexToBytes(KEY_A_PRIV_HEX)
        try {
            val usdcSigHex = BaseChatPaymentProtocol.signPayerProof(
                asset = AssetId.USDC_BASE,
                txId = USDC_TXID,
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                amountUnits = usdcAmount,
                basePrivateKey = privA
            )
            val usdcSig65 = BaseTipReceipt.decodeStrictSig65(usdcSigHex)!!
            val usdcV = usdcSig65[64].toInt() and 0xff
            assertTrue("Expected v in {27, 28}, got $usdcV", usdcV == 27 || usdcV == 28)
            assertEquals(
                PAYER_ADDR,
                BaseSigner.recoverAddressFromDigest(
                    digest32 = expectedUsdcDigest,
                    r32 = usdcSig65.copyOfRange(0, 32),
                    s32 = usdcSig65.copyOfRange(32, 64),
                    yParity = usdcV - 27
                )
            )
            assertEquals(PAYER_ADDR, BaseSigner.recoverPersonalSigner(expectedUsdcText, usdcSig65))
            assertTrue(
                BaseChatPaymentProtocol.verifyPayerProof(
                    asset = AssetId.USDC_BASE,
                    txId = USDC_TXID,
                    senderNostrPubkey = SENDER_PUB,
                    recipientPubkey = RECIPIENT_PUB,
                    amountUnits = usdcAmount,
                    evmFrom = PAYER_ADDR,
                    evmSig = usdcSigHex
                )
            )

            val ethSigHex = BaseChatPaymentProtocol.signPayerProof(
                asset = AssetId.ETH_BASE,
                txId = ETH_TXID,
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                amountUnits = ethAmount,
                basePrivateKey = privA
            )
            val ethSig65 = BaseTipReceipt.decodeStrictSig65(ethSigHex)!!
            val ethV = ethSig65[64].toInt() and 0xff
            assertTrue("Expected v in {27, 28}, got $ethV", ethV == 27 || ethV == 28)
            assertEquals(
                PAYER_ADDR,
                BaseSigner.recoverAddressFromDigest(
                    digest32 = expectedEthDigest,
                    r32 = ethSig65.copyOfRange(0, 32),
                    s32 = ethSig65.copyOfRange(32, 64),
                    yParity = ethV - 27
                )
            )

            val tipSigHex = BaseTipReceipt.signPayerProof(
                asset = AssetId.USDC_BASE,
                txId = USDC_TXID,
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                amountUnits = usdcAmount,
                basePrivateKey = privA
            )
            assertNotEquals(tipSigHex, usdcSigHex)
            assertFalse(
                BaseChatPaymentProtocol.verifyPayerProof(
                    asset = AssetId.USDC_BASE,
                    txId = USDC_TXID,
                    senderNostrPubkey = SENDER_PUB,
                    recipientPubkey = RECIPIENT_PUB,
                    amountUnits = usdcAmount,
                    evmFrom = PAYER_ADDR,
                    evmSig = tipSigHex
                )
            )
        } finally {
            privA.fill(0)
        }
    }

    @Test
    fun buildAndParseUsdcAndEthChatPaymentTagsAndRejectMalformedInputs() {
        val entropyA = hexToBytes(KEY_A_ENTROPY_HEX)
        val usdcAmount = BigInteger.valueOf(1_500_000L)
        val usdcExtra = BaseChatPaymentProtocol.buildExtraTagsWithEntropy(
            txId = USDC_TXID.uppercase(Locale.ROOT).replace("0X", "0x"),
            asset = AssetId.USDC_BASE,
            amountUnits = usdcAmount,
            baseAddress = OWN_ADDR.lowercase(Locale.ROOT),
            senderNostrPubkey = SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            walletEntropy = entropyA,
            isTipNotice = true
        )
        assertNotNull(usdcExtra)
        val usdcTags = listOf(listOf("p", RECIPIENT_PUB)) + usdcExtra!!
        val parsedUsdc = BaseChatPaymentProtocol.parseRumorTags(usdcTags)
        assertNotNull(parsedUsdc)
        assertEquals(USDC_TXID, parsedUsdc!!.txId)
        assertEquals(AssetId.USDC_BASE, parsedUsdc.asset)
        assertEquals(usdcAmount, parsedUsdc.amountUnits)
        assertEquals(AssetAmount(AssetId.USDC_BASE, usdcAmount), parsedUsdc.amount)
        assertEquals(OWN_ADDR, parsedUsdc.baseAddress)
        assertEquals(PAYER_ADDR, parsedUsdc.evmFrom)
        assertEquals(132, parsedUsdc.evmSig.length)
        assertEquals(BaseConstants.CHAIN_ID, parsedUsdc.chainId)
        assertTrue(parsedUsdc.isTipNotice)
        assertTrue(
            BaseChatPaymentProtocol.verifyPayerProof(
                asset = parsedUsdc.asset,
                txId = parsedUsdc.txId,
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                amountUnits = parsedUsdc.amountUnits,
                evmFrom = parsedUsdc.evmFrom,
                evmSig = parsedUsdc.evmSig
            )
        )

        val ethAmount = BigInteger("15000000000000000000")
        val ethTags = BaseChatPaymentProtocol.buildExtraTagsWithEntropy(
            txId = ETH_TXID,
            amount = AssetAmount(AssetId.ETH_BASE, ethAmount),
            baseAddress = OWN_ADDR,
            senderNostrPubkey = SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            walletEntropy = entropyA,
            isTipNotice = false
        )!!
        val parsedEth = BaseChatPaymentProtocol.parseRumorTags(ethTags)!!
        assertEquals(ETH_TXID, parsedEth.txId)
        assertEquals(AssetId.ETH_BASE, parsedEth.asset)
        assertEquals(ethAmount, parsedEth.amountUnits)
        assertEquals(PAYER_ADDR, parsedEth.evmFrom)
        assertFalse(parsedEth.isTipNotice)
        assertTrue(
            BaseChatPaymentProtocol.verifyPayerProof(
                asset = parsedEth.asset,
                txId = parsedEth.txId,
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                amountUnits = parsedEth.amountUnits,
                evmFrom = parsedEth.evmFrom,
                evmSig = parsedEth.evmSig
            )
        )

        assertNull(
            BaseChatPaymentProtocol.buildExtraTagsWithEntropy(
                txId = ETH_TXID,
                asset = AssetId.ETH_BASE,
                amountUnits = ethAmount,
                baseAddress = OWN_ADDR,
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                walletEntropy = ByteArray(16)
            )
        )

        var leakedPriv: ByteArray? = null
        val scopedTags = BaseKeyDerivation.useBaseSigningKey(entropyA) { priv, addr ->
            leakedPriv = priv
            assertEquals(PAYER_ADDR, addr)
            BaseChatPaymentProtocol.buildExtraTags(
                txId = USDC_TXID,
                asset = AssetId.USDC_BASE,
                amountUnits = usdcAmount,
                baseAddress = OWN_ADDR,
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                basePrivateKey = priv
            )
        }
        assertNotNull(scopedTags)
        assertTrue("Derived Base private key must be zeroed after use", leakedPriv!!.all { it == 0.toByte() })

        try {
            BaseChatPaymentProtocol.buildExtraTagsWithProof(
                txId = USDC_TXID,
                asset = AssetId.USDC_BASE,
                amountUnits = usdcAmount,
                baseAddress = OWN_ADDR,
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                evmFrom = KEY_B_ADDR,
                evmSig = parsedUsdc.evmSig
            )
            fail("Expected mismatched evmFrom/evmSig to be rejected")
        } catch (_: IllegalArgumentException) {
        }

        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.filterNot { it[0] == "evm_from" }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.filterNot { it[0] == "evm_sig" }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.filterNot { it[0] == "evm_from" || it[0] == "evm_sig" }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "evm_from") listOf("evm_from", BaseConstants.ZERO_ADDRESS) else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "evm_from") listOf("evm_from", "0x1DD9058722aBEE7Eb7c24B7270c5F88D342E2e90") else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "evm_from") listOf("evm_from", "not-an-address") else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "evm_from") listOf("evm_from") else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "evm_sig") listOf("evm_sig", "") else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "evm_sig") listOf("evm_sig", parsedEth.evmSig.removePrefix("0x")) else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "evm_sig") listOf("evm_sig", parsedEth.evmSig.dropLast(2)) else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "evm_sig") listOf("evm_sig", parsedEth.evmSig + "00") else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "evm_sig") listOf("evm_sig", parsedEth.evmSig.dropLast(1) + "z") else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "evm_sig") listOf("evm_sig") else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags + listOf(listOf("evm_from", PAYER_ADDR))))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags + listOf(listOf("evm_sig", parsedEth.evmSig))))

        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.filterNot { it[0] == "base_txid" }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "chain_id") listOf("chain_id", "1") else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "asset") listOf("asset", "kas") else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "amount_units") listOf("amount_units", "0") else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "amount_units") listOf("amount_units", "0123") else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "amount_units") listOf("amount_units", "-1") else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "amount_units") listOf("amount_units", BaseConstants.MAX_UINT256.add(BigInteger.ONE).toString()) else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "base_addr") listOf("base_addr", BaseConstants.ZERO_ADDRESS) else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags.map { if (it[0] == "base_txid") listOf("base_txid", "1234") else it }))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags + listOf(listOf("base_tip_notice", "0"))))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags + listOf(listOf("amount_units", "1"))))
        assertNull(BaseChatPaymentProtocol.parseRumorTags(ethTags + listOf(listOf("kaspa_txid", "aa".repeat(32)))))
    }

    @Test
    fun readableContentFormatsPlainAmountsWithoutRoundingUp() {
        assertEquals("Sent 1.50 USDC", BaseChatPaymentProtocol.readableContent(AssetId.USDC_BASE, BigInteger.valueOf(1_500_000L)))
        assertEquals("Sent 1.00 USDC", BaseChatPaymentProtocol.readableContent(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L)))
        assertEquals("Sent 0.25 USDC", BaseChatPaymentProtocol.readableContent(AssetId.USDC_BASE, BigInteger.valueOf(250_000L)))
        assertEquals("Sent 1.999999 USDC", BaseChatPaymentProtocol.readableContent(AssetId.USDC_BASE, BigInteger.valueOf(1_999_999L)))
        assertEquals("Sent 0.000001 USDC", BaseChatPaymentProtocol.readableContent(AssetId.USDC_BASE, BigInteger.ONE))

        assertEquals("Sent 0.00033 ETH", BaseChatPaymentProtocol.readableContent(AssetId.ETH_BASE, BigInteger.valueOf(330_000_000_000_000L)))
        assertEquals("Sent 1 ETH", BaseChatPaymentProtocol.readableContent(AssetId.ETH_BASE, BigInteger("1000000000000000000")))
        assertEquals("Sent 0.999999999999999999 ETH", BaseChatPaymentProtocol.readableContent(AssetId.ETH_BASE, BigInteger("999999999999999999")))
        assertEquals("Sent 0.000000000000000001 ETH", BaseChatPaymentProtocol.readableContent(AssetId.ETH_BASE, BigInteger.ONE))
    }

    @Test
    fun v10KaspaParserIgnoresBaseChatPaymentTagsAndEmitsNoKaspaTagNames() {
        val entropyA = hexToBytes(KEY_A_ENTROPY_HEX)
        val usdcTags = listOf(listOf("p", RECIPIENT_PUB)) + BaseChatPaymentProtocol.buildExtraTagsWithEntropy(
            txId = USDC_TXID,
            asset = AssetId.USDC_BASE,
            amountUnits = BigInteger.valueOf(1_500_000L),
            baseAddress = OWN_ADDR,
            senderNostrPubkey = SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            walletEntropy = entropyA,
            isTipNotice = true
        )!!
        val ethTags = listOf(listOf("p", RECIPIENT_PUB)) + BaseChatPaymentProtocol.buildExtraTagsWithEntropy(
            txId = ETH_TXID,
            asset = AssetId.ETH_BASE,
            amountUnits = BigInteger.valueOf(330_000_000_000_000L),
            baseAddress = OWN_ADDR,
            senderNostrPubkey = SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            walletEntropy = entropyA
        )!!

        assertTrue(usdcTags.none { it.firstOrNull()?.startsWith("kaspa_") == true })
        assertTrue(ethTags.none { it.firstOrNull()?.startsWith("kaspa_") == true })

        assertNull(ChatPaymentProtocol.parseRumorTags(usdcTags))
        assertNull(ChatPaymentProtocol.parseRumorTags(ethTags))

        val kaspaAddr = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
        val kaspaTags = ChatPaymentProtocol.buildExtraTags(
            txId = "aa".repeat(32),
            amountSompi = 100_000_000L,
            address = kaspaAddr
        )
        assertNull(BaseChatPaymentProtocol.parseRumorTags(kaspaTags))
    }

    @Test
    fun eligibilityAndTargetsDifferentWalletRules() {
        val pubA = "aa".repeat(32)
        val pubB = "bb".repeat(32)
        val tags = listOf(listOf("p", pubA))

        assertTrue(
            BaseChatPaymentProtocol.isEligibleAccountPaymentRumor(
                geohash = "",
                rumorKind = NostrKind.DIRECT_MESSAGE,
                rumorTags = tags,
                identityPubkeyHex = pubA,
                activeAccountPubkeyHex = pubA
            )
        )
        assertFalse(
            BaseChatPaymentProtocol.isEligibleAccountPaymentRumor(
                geohash = "u4pruy",
                rumorKind = NostrKind.DIRECT_MESSAGE,
                rumorTags = tags,
                identityPubkeyHex = pubA,
                activeAccountPubkeyHex = pubA
            )
        )
        assertFalse(
            BaseChatPaymentProtocol.isEligibleAccountPaymentRumor(
                geohash = "",
                rumorKind = NostrKind.TEXT_NOTE,
                rumorTags = tags,
                identityPubkeyHex = pubA,
                activeAccountPubkeyHex = pubA
            )
        )
        assertFalse(
            BaseChatPaymentProtocol.isEligibleAccountPaymentRumor(
                geohash = "",
                rumorKind = NostrKind.DIRECT_MESSAGE,
                rumorTags = tags,
                identityPubkeyHex = pubA,
                activeAccountPubkeyHex = pubB
            )
        )

        assertFalse(BaseChatPaymentProtocol.targetsDifferentWallet(OWN_ADDR.lowercase(), OWN_ADDR))
        assertTrue(BaseChatPaymentProtocol.targetsDifferentWallet(OTHER_ADDR, OWN_ADDR))
        assertFalse(BaseChatPaymentProtocol.targetsDifferentWallet(OWN_ADDR, null))
    }

    @Test
    fun payerProofRejectsMissingMalformedWrongKeyWrongPubkeyAndCrossDomainWithoutRpcCalls(): Unit = runBlocking {
        val rpc = FakeBaseRpc()
        val usdcUnits = BigInteger.valueOf(1_500_000L)
        rpc.receipts[USDC_TXID] = usdcReceipt(
            txHash = USDC_TXID,
            from = PAYER_ADDR,
            to = OWN_ADDR,
            amountUnits = usdcUnits
        )
        val valid = signedPayload(
            txId = USDC_TXID,
            asset = AssetId.USDC_BASE,
            amountUnits = usdcUnits
        )

        val privB = hexToBytes(KEY_B_PRIV_HEX)
        val otherKeySig = try {
            BaseChatPaymentProtocol.signPayerProof(
                asset = AssetId.USDC_BASE,
                txId = USDC_TXID,
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                amountUnits = usdcUnits,
                basePrivateKey = privB
            )
        } finally {
            privB.fill(0)
        }

        val privA = hexToBytes(KEY_A_PRIV_HEX)
        val tipDomainSig = try {
            BaseTipReceipt.signPayerProof(
                asset = AssetId.USDC_BASE,
                txId = USDC_TXID,
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                amountUnits = usdcUnits,
                basePrivateKey = privA
            )
        } finally {
            privA.fill(0)
        }

        val rHex = valid.evmSig.substring(2, 66)
        val sLow = BigInteger(valid.evmSig.substring(66, 130), 16)
        val sHighHex = SECP256K1_N.subtract(sLow).toString(16).padStart(64, '0')
        val origV = valid.evmSig.substring(130, 132)
        val flippedV = if (origV == "1b") "1c" else "1b"
        val highSSig = "0x$rHex$sHighHex$flippedV"
        val badVSig = valid.evmSig.dropLast(2) + "1d"

        val badPayloads = listOf(
            valid.copy(evmSig = ""),
            valid.copy(evmSig = "0x1234"),
            valid.copy(evmSig = valid.evmSig.removePrefix("0x")),
            valid.copy(evmSig = badVSig),
            valid.copy(evmSig = highSSig),
            valid.copy(evmFrom = ""),
            valid.copy(evmFrom = BaseConstants.ZERO_ADDRESS),
            valid.copy(evmSig = otherKeySig),
            valid.copy(evmFrom = KEY_B_ADDR),
            valid.copy(evmSig = tipDomainSig)
        )

        for ((idx, bad) in badPayloads.withIndex()) {
            val res = BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = bad,
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                ownBaseAddress = OWN_ADDR,
                messageId = "bad-proof-$idx",
                db = db,
                rpc = rpc
            )
            assertTrue("Expected Refuted for bad payload #$idx, got $res", res is BaseChatPaymentCheckResult.Refuted)
        }

        assertTrue(
            BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = valid,
                senderNostrPubkey = OTHER_SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                ownBaseAddress = OWN_ADDR,
                messageId = "wrong-sender",
                db = db,
                rpc = rpc
            ) is BaseChatPaymentCheckResult.Refuted
        )
        assertTrue(
            BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = valid,
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = OTHER_RECIPIENT_PUB,
                ownBaseAddress = OWN_ADDR,
                messageId = "wrong-recipient",
                db = db,
                rpc = rpc
            ) is BaseChatPaymentCheckResult.Refuted
        )
        assertTrue(
            BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = valid,
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                ownBaseAddress = OWN_ADDR,
                messageId = "   ",
                db = db,
                rpc = rpc
            ) is BaseChatPaymentCheckResult.Refuted
        )

        assertEquals(0, rpc.receiptCalls)
        assertEquals(0, rpc.txByHashCalls)
        assertNull(db.getVerifiedChatPaymentByTxId(USDC_TXID))
    }

    @Test
    fun refutesOnChainTransferFromDifferentSenderForUsdcAndEth(): Unit = runBlocking {
        val rpc = FakeBaseRpc()

        val usdcUnits = BigInteger.valueOf(50_000_000L)
        rpc.receipts[USDC_TXID] = usdcReceipt(
            txHash = USDC_TXID,
            from = PAYER_ADDR,
            to = OWN_ADDR,
            amountUnits = usdcUnits
        )
        val attackerUsdc = signedPayload(
            txId = USDC_TXID,
            asset = AssetId.USDC_BASE,
            amountUnits = usdcUnits,
            senderNostrPubkey = OTHER_SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            privateKeyHex = KEY_B_PRIV_HEX
        )
        val attackerUsdcRes = BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
            payload = attackerUsdc,
            senderNostrPubkey = OTHER_SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            ownBaseAddress = OWN_ADDR,
            messageId = "attacker-usdc-msg",
            db = db,
            rpc = rpc
        )
        assertTrue("Expected Refuted for USDC sender mismatch, got $attackerUsdcRes", attackerUsdcRes is BaseChatPaymentCheckResult.Refuted)
        assertNull("Refuted claim must not lock tx_id", db.getVerifiedChatPaymentByTxId(USDC_TXID))

        val payerUsdc = signedPayload(
            txId = USDC_TXID,
            asset = AssetId.USDC_BASE,
            amountUnits = usdcUnits,
            senderNostrPubkey = SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            privateKeyHex = KEY_A_PRIV_HEX
        )
        val payerUsdcRes = BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
            payload = payerUsdc,
            senderNostrPubkey = SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            ownBaseAddress = OWN_ADDR,
            messageId = "payer-usdc-msg",
            db = db,
            rpc = rpc
        )
        assertEquals(BaseChatPaymentCheckResult.Verified(AssetId.USDC_BASE, usdcUnits), payerUsdcRes)

        val ethWei = BigInteger.valueOf(330_000_000_000_000L)
        val (ethRec, ethTx) = ethReceiptAndTx(txHash = ETH_TXID, from = PAYER_ADDR, to = OWN_ADDR, valueWei = ethWei)
        rpc.receipts[ETH_TXID] = ethRec
        rpc.txs[ETH_TXID] = ethTx
        val attackerEth = signedPayload(
            txId = ETH_TXID,
            asset = AssetId.ETH_BASE,
            amountUnits = ethWei,
            senderNostrPubkey = OTHER_SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            privateKeyHex = KEY_B_PRIV_HEX
        )
        val attackerEthRes = BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
            payload = attackerEth,
            senderNostrPubkey = OTHER_SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            ownBaseAddress = OWN_ADDR,
            messageId = "attacker-eth-msg",
            db = db,
            rpc = rpc
        )
        assertTrue("Expected Refuted for ETH sender mismatch, got $attackerEthRes", attackerEthRes is BaseChatPaymentCheckResult.Refuted)
        assertNull("Refuted ETH claim must not lock tx_id", db.getVerifiedChatPaymentByTxId(ETH_TXID))

        val payerEth = signedPayload(
            txId = ETH_TXID,
            asset = AssetId.ETH_BASE,
            amountUnits = ethWei,
            senderNostrPubkey = SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            privateKeyHex = KEY_A_PRIV_HEX
        )
        val payerEthRes = BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
            payload = payerEth,
            senderNostrPubkey = SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            ownBaseAddress = OWN_ADDR,
            messageId = "payer-eth-msg",
            db = db,
            rpc = rpc
        )
        assertEquals(BaseChatPaymentCheckResult.Verified(AssetId.ETH_BASE, ethWei), payerEthRes)
    }

    @Test
    fun enforcesOneCreditPerTxidAllowsSameMessageRecheckAndWipesWithDatabase(): Unit = runBlocking {
        val rpc = FakeBaseRpc()
        val usdcUnits = BigInteger.valueOf(10_000_000L)
        rpc.receipts[USDC_TXID] = usdcReceipt(
            txHash = USDC_TXID,
            from = PAYER_ADDR,
            to = OWN_ADDR,
            amountUnits = usdcUnits
        )
        val payload = signedPayload(
            txId = USDC_TXID,
            asset = AssetId.USDC_BASE,
            amountUnits = usdcUnits
        )

        var clock = 1_000_000L
        val first = BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
            payload = payload,
            senderNostrPubkey = SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            ownBaseAddress = OWN_ADDR,
            messageId = "msg-1",
            db = db,
            rpc = rpc,
            nowMs = { clock }
        )
        assertEquals(BaseChatPaymentCheckResult.Verified(AssetId.USDC_BASE, usdcUnits), first)
        assertEquals(1, rpc.receiptCalls)

        val stored = db.getVerifiedChatPaymentByTxId(USDC_TXID)
        assertNotNull(stored)
        assertEquals(USDC_TXID, stored!!.txId)
        assertEquals(AssetId.USDC_BASE, stored.asset)
        assertEquals(usdcUnits, stored.amountUnits)
        assertEquals(SENDER_PUB, stored.senderPubkey)
        assertEquals("msg-1", stored.messageId)
        assertEquals(1_000_000L, stored.checkedAtMs)

        clock = 2_000_000L
        val recheck = BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
            payload = payload,
            senderNostrPubkey = SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            ownBaseAddress = OWN_ADDR,
            messageId = "msg-1",
            db = db,
            rpc = rpc,
            nowMs = { clock }
        )
        assertEquals(BaseChatPaymentCheckResult.Verified(AssetId.USDC_BASE, usdcUnits), recheck)
        assertEquals(1, rpc.receiptCalls)

        val replaySameSender = BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
            payload = payload,
            senderNostrPubkey = SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            ownBaseAddress = OWN_ADDR,
            messageId = "msg-2",
            db = db,
            rpc = rpc,
            nowMs = { clock }
        )
        assertEquals(
            BaseChatPaymentCheckResult.Refuted(BaseChatPaymentProtocol.ALREADY_CREDITED_REASON),
            replaySameSender
        )
        assertEquals(1, rpc.receiptCalls)

        val otherSenderPayload = signedPayload(
            txId = USDC_TXID,
            asset = AssetId.USDC_BASE,
            amountUnits = usdcUnits,
            senderNostrPubkey = OTHER_SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            privateKeyHex = KEY_A_PRIV_HEX
        )
        val replayOtherSender = BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
            payload = otherSenderPayload,
            senderNostrPubkey = OTHER_SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            ownBaseAddress = OWN_ADDR,
            messageId = "msg-3",
            db = db,
            rpc = rpc,
            nowMs = { clock }
        )
        assertEquals(
            BaseChatPaymentCheckResult.Refuted(BaseChatPaymentProtocol.ALREADY_CREDITED_REASON),
            replayOtherSender
        )
        assertEquals(1, rpc.receiptCalls)

        assertTrue(db.tryClaimVerifiedChatPayment(stored.copy(checkedAtMs = 3_000_000L)))
        assertFalse(db.tryClaimVerifiedChatPayment(stored.copy(messageId = "msg-competing")))
        assertEquals("msg-1", db.getVerifiedChatPaymentByTxId(USDC_TXID)?.messageId)

        val raceTxId = "0x" + "55".repeat(32)
        rpc.receipts[raceTxId] = usdcReceipt(
            txHash = raceTxId,
            from = PAYER_ADDR,
            to = OWN_ADDR,
            amountUnits = usdcUnits
        )
        rpc.onReceiptFetch = {
            assertTrue(
                db.tryClaimVerifiedChatPayment(
                    VerifiedBaseChatPaymentClaim(
                        txId = raceTxId,
                        asset = AssetId.USDC_BASE,
                        amountUnits = usdcUnits,
                        senderPubkey = SENDER_PUB,
                        messageId = "msg-race-winner",
                        checkedAtMs = 4_000_000L,
                        ownerAddress = OWN_ADDR
                    )
                )
            )
        }
        val raceLoser = BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
            payload = signedPayload(raceTxId, AssetId.USDC_BASE, usdcUnits),
            senderNostrPubkey = SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            ownBaseAddress = OWN_ADDR,
            messageId = "msg-race-loser",
            db = db,
            rpc = rpc,
            nowMs = { 4_000_001L }
        )
        rpc.onReceiptFetch = null
        assertEquals(
            BaseChatPaymentCheckResult.Refuted(BaseChatPaymentProtocol.ALREADY_CREDITED_REASON),
            raceLoser
        )
        assertEquals("msg-race-winner", db.getVerifiedChatPaymentByTxId(raceTxId)?.messageId)

        db.wipeAll()
        assertNull(db.getVerifiedChatPaymentByTxId(USDC_TXID))
        assertNull(db.getVerifiedChatPaymentByTxId(raceTxId))

        BaseDatabase.closeAndDeleteDatabase(context)
        val diskDb = BaseDatabase.getInstance(context)
        assertTrue(diskDb.tryClaimVerifiedChatPayment(stored))
        assertNotNull(diskDb.getVerifiedChatPaymentByTxId(USDC_TXID))
        assertTrue(BaseDatabase.closeAndDeleteDatabase(context))
        assertFalse(context.getDatabasePath(BaseDatabase.DB_NAME).exists())
        val reopened = BaseDatabase.getInstance(context)
        assertNull(reopened.getVerifiedChatPaymentByTxId(USDC_TXID))
    }

    @Test
    fun databaseUpgradeFromV3ToV4CreatesChatPaymentClaimsTableAndPreservesExistingData() {
        val dbName = "test_base_v3_upgrade_${UUID.randomUUID()}.db"
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        val tipEventId = "ee".repeat(32)
        val tipTxId = "0x" + "77".repeat(32)
        val unsignedTipEventId = "ef".repeat(32)
        val unsignedTipTxId = "0x" + "78".repeat(32)
        var migratedDb: BaseDatabase? = null
        try {
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { raw ->
                raw.execSQL(
                    """
                    CREATE TABLE base_payments (
                        tx_hash TEXT PRIMARY KEY,
                        chain_id INTEGER NOT NULL,
                        asset TEXT NOT NULL,
                        kind TEXT NOT NULL,
                        nonce TEXT NOT NULL,
                        raw_tx TEXT NOT NULL,
                        from_addr TEXT NOT NULL,
                        to_addr TEXT NOT NULL,
                        amount_units TEXT NOT NULL,
                        gas_limit TEXT NOT NULL,
                        max_fee_per_gas TEXT NOT NULL,
                        max_priority_fee_per_gas TEXT NOT NULL,
                        l1_fee_ceiling_wei TEXT NOT NULL,
                        max_fee_wei TEXT NOT NULL,
                        status TEXT NOT NULL,
                        status_detail TEXT,
                        replaced_by_tx_hash TEXT,
                        peer_pubkey TEXT,
                        post_id TEXT,
                        fee_spent INTEGER NOT NULL DEFAULT 0,
                        unknown_since_ms INTEGER,
                        rebroadcast_count INTEGER NOT NULL DEFAULT 0,
                        below_base_fee_since_ms INTEGER,
                        created_at_ms INTEGER NOT NULL,
                        updated_at_ms INTEGER NOT NULL,
                        ever_broadcast INTEGER NOT NULL DEFAULT 0,
                        nonce_passed_since_ms INTEGER,
                        nonce_passed_checks INTEGER NOT NULL DEFAULT 0,
                        underpriced_max_fee_per_gas TEXT,
                        underpriced_priority_fee_per_gas TEXT
                    )
                    """.trimIndent()
                )
                raw.execSQL(
                    """
                    CREATE TABLE verified_base_tip_receipts (
                        event_id TEXT PRIMARY KEY,
                        tx_id TEXT NOT NULL,
                        asset TEXT NOT NULL,
                        chain_id INTEGER NOT NULL,
                        post_id TEXT NOT NULL,
                        recipient_pubkey TEXT NOT NULL,
                        recipient_address TEXT NOT NULL,
                        amount_units TEXT NOT NULL,
                        verified INTEGER NOT NULL,
                        checked_at_ms INTEGER NOT NULL,
                        evm_from TEXT,
                        sender_verified INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
                raw.execSQL(
                    """
                    INSERT INTO verified_base_tip_receipts (
                        event_id, tx_id, asset, chain_id, post_id, recipient_pubkey,
                        recipient_address, amount_units, verified, checked_at_ms, evm_from, sender_verified
                    ) VALUES (?, ?, 'usdc_base', 8453, '', ?, ?, '1000000', 1, 5000, ?, 1)
                    """.trimIndent(),
                    arrayOf<Any>(tipEventId, tipTxId, RECIPIENT_PUB, OWN_ADDR, PAYER_ADDR)
                )
                raw.execSQL(
                    """
                    INSERT INTO verified_base_tip_receipts (
                        event_id, tx_id, asset, chain_id, post_id, recipient_pubkey,
                        recipient_address, amount_units, verified, checked_at_ms, evm_from, sender_verified
                    ) VALUES (?, ?, 'usdc_base', 8453, '', ?, ?, '1000000', 1, 5000, NULL, 0)
                    """.trimIndent(),
                    arrayOf<Any>(unsignedTipEventId, unsignedTipTxId, RECIPIENT_PUB, OWN_ADDR)
                )
                raw.version = 3
            }

            migratedDb = BaseDatabase.openAtPathForTests(context, dbName)
            assertNotNull(migratedDb.getVerifiedTipReceipt(tipEventId))
            assertNull(migratedDb.getVerifiedTipReceipt(unsignedTipEventId))

            val claim = VerifiedBaseChatPaymentClaim(
                txId = USDC_TXID,
                asset = AssetId.USDC_BASE,
                amountUnits = BigInteger.valueOf(2_000_000L),
                senderPubkey = SENDER_PUB,
                messageId = "migrated-msg-1",
                checkedAtMs = 9_000L,
                ownerAddress = OWN_ADDR
            )
            assertTrue(migratedDb.tryClaimVerifiedChatPayment(claim))
            assertTrue(migratedDb.tryClaimVerifiedChatPayment(claim))
            assertFalse(migratedDb.tryClaimVerifiedChatPayment(claim.copy(messageId = "migrated-msg-2")))
            assertEquals(claim, migratedDb.getVerifiedChatPaymentByTxId(USDC_TXID))

            migratedDb.wipeAll()
            assertNull(migratedDb.getVerifiedChatPaymentByTxId(USDC_TXID))
            assertNull(migratedDb.getVerifiedTipReceipt(tipEventId))
        } finally {
            runCatching { migratedDb?.close() }
            runCatching { context.deleteDatabase(dbName) }
        }
    }

    @Test
    fun receiverVerificationCoversVerifiedRefutedNotFoundAndUnresolvedOutcomes(): Unit = runBlocking {
        val rpc = FakeBaseRpc()

        val usdcAmount = BigInteger.valueOf(1_500_000L)
        val usdcPayload = signedPayload(
            txId = USDC_TXID,
            asset = AssetId.USDC_BASE,
            amountUnits = usdcAmount,
            baseAddress = OWN_ADDR.lowercase(Locale.ROOT)
        )
        rpc.receipts[USDC_TXID] = usdcReceipt(
            txHash = USDC_TXID,
            from = PAYER_ADDR,
            to = OWN_ADDR,
            amountUnits = usdcAmount
        )
        val usdcVerified = BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
            payload = usdcPayload,
            senderNostrPubkey = SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            ownBaseAddress = OWN_ADDR,
            messageId = "msg-usdc-1",
            db = db,
            rpc = rpc
        )
        assertTrue("Expected Verified, got $usdcVerified", usdcVerified is BaseChatPaymentCheckResult.Verified)
        assertEquals(AssetId.USDC_BASE, (usdcVerified as BaseChatPaymentCheckResult.Verified).asset)
        assertEquals(usdcAmount, usdcVerified.verifiedAmountUnits)

        val ethWei = BigInteger.valueOf(330_000_000_000_000L)
        val ethPayload = signedPayload(
            txId = ETH_TXID,
            asset = AssetId.ETH_BASE,
            amountUnits = ethWei,
            baseAddress = OWN_ADDR
        )
        val (ethRec, ethTx) = ethReceiptAndTx(txHash = ETH_TXID, from = PAYER_ADDR, to = OWN_ADDR, valueWei = ethWei)
        rpc.receipts[ETH_TXID] = ethRec
        rpc.txs[ETH_TXID] = ethTx
        val ethVerified = BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
            payload = ethPayload,
            senderNostrPubkey = SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            ownBaseAddress = OWN_ADDR,
            messageId = "msg-eth-1",
            db = db,
            rpc = rpc
        )
        assertTrue("Expected ETH Verified, got $ethVerified", ethVerified is BaseChatPaymentCheckResult.Verified)
        assertEquals(AssetId.ETH_BASE, (ethVerified as BaseChatPaymentCheckResult.Verified).asset)
        assertEquals(ethWei, ethVerified.verifiedAmountUnits)

        val callsBeforeMismatch = rpc.receiptCalls
        val otherWalletTxId = "0x" + "09".repeat(32)
        val otherWalletPayload = signedPayload(
            txId = otherWalletTxId,
            asset = AssetId.USDC_BASE,
            amountUnits = usdcAmount,
            baseAddress = OTHER_ADDR
        )
        assertTrue(
            BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = otherWalletPayload,
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                ownBaseAddress = OWN_ADDR,
                messageId = "msg-mismatch",
                db = db,
                rpc = rpc
            ) is BaseChatPaymentCheckResult.Refuted
        )
        assertEquals(callsBeforeMismatch, rpc.receiptCalls)

        assertTrue(
            BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = usdcPayload,
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                ownBaseAddress = null,
                messageId = "msg-no-own",
                db = db,
                rpc = rpc
            ) is BaseChatPaymentCheckResult.Unresolved
        )
        assertEquals(callsBeforeMismatch, rpc.receiptCalls)

        val revertedTxId = "0x" + "10".repeat(32)
        rpc.receipts[revertedTxId] = usdcReceipt(
            txHash = revertedTxId,
            from = PAYER_ADDR,
            to = OWN_ADDR,
            amountUnits = usdcAmount,
            status = 0
        )
        assertTrue(
            BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = signedPayload(revertedTxId, AssetId.USDC_BASE, usdcAmount),
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                ownBaseAddress = OWN_ADDR,
                messageId = "msg-reverted",
                db = db,
                rpc = rpc
            ) is BaseChatPaymentCheckResult.Refuted
        )

        val fakeContractTxId = "0x" + "11".repeat(32)
        rpc.receipts[fakeContractTxId] = usdcReceipt(
            txHash = fakeContractTxId,
            contract = FAKE_CONTRACT,
            from = PAYER_ADDR,
            to = OWN_ADDR,
            amountUnits = usdcAmount
        )
        assertTrue(
            BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = signedPayload(fakeContractTxId, AssetId.USDC_BASE, usdcAmount),
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                ownBaseAddress = OWN_ADDR,
                messageId = "msg-fake-contract",
                db = db,
                rpc = rpc
            ) is BaseChatPaymentCheckResult.Refuted
        )

        val shortTxId = "0x" + "12".repeat(32)
        rpc.receipts[shortTxId] = usdcReceipt(
            txHash = shortTxId,
            from = PAYER_ADDR,
            to = OWN_ADDR,
            amountUnits = BigInteger.valueOf(1_499_999L)
        )
        assertTrue(
            BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = signedPayload(shortTxId, AssetId.USDC_BASE, usdcAmount),
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                ownBaseAddress = OWN_ADDR,
                messageId = "msg-short",
                db = db,
                rpc = rpc
            ) is BaseChatPaymentCheckResult.Refuted
        )

        val internalEthTxId = "0x" + "13".repeat(32)
        val (intRec, intTx) = ethReceiptAndTx(
            txHash = internalEthTxId,
            from = PAYER_ADDR,
            to = FAKE_CONTRACT,
            valueWei = ethWei
        )
        rpc.receipts[internalEthTxId] = intRec
        rpc.txs[internalEthTxId] = intTx
        assertTrue(
            BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = signedPayload(internalEthTxId, AssetId.ETH_BASE, ethWei),
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                ownBaseAddress = OWN_ADDR,
                messageId = "msg-internal-eth",
                db = db,
                rpc = rpc
            ) is BaseChatPaymentCheckResult.Refuted
        )

        val missingTxId = "0x" + "14".repeat(32)
        assertEquals(
            BaseChatPaymentCheckResult.NotFound,
            BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = signedPayload(missingTxId, AssetId.USDC_BASE, usdcAmount),
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                ownBaseAddress = OWN_ADDR,
                messageId = "msg-missing",
                db = db,
                rpc = rpc
            )
        )

        val pendingTxId = "0x" + "15".repeat(32)
        rpc.txs[pendingTxId] = BaseTransaction(
            hash = pendingTxId,
            from = PAYER_ADDR,
            to = OWN_ADDR,
            value = ethWei,
            nonce = BigInteger.TEN,
            input = "0x",
            blockNumber = null,
            blockHash = null,
            chainId = BaseConstants.CHAIN_ID_BIG
        )
        assertTrue(
            BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = signedPayload(pendingTxId, AssetId.ETH_BASE, ethWei),
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                ownBaseAddress = OWN_ADDR,
                messageId = "msg-pending",
                db = db,
                rpc = rpc
            ) is BaseChatPaymentCheckResult.Unresolved
        )

        val downTxId = "0x" + "16".repeat(32)
        rpc.throwOnReceipt = BaseRpcUnavailableException("down")
        assertTrue(
            BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = signedPayload(downTxId, AssetId.USDC_BASE, usdcAmount),
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                ownBaseAddress = OWN_ADDR,
                messageId = "msg-down",
                db = db,
                rpc = rpc
            ) is BaseChatPaymentCheckResult.Unresolved
        )
        rpc.throwOnReceipt = null

        val limitedTxId = "0x" + "17".repeat(32)
        val tinyLimiter = TipVerificationRateLimiter(maxChecksPerMinute = 1)
        assertTrue(tinyLimiter.tryAcquire(1_000L))
        val callsBeforeRateLimit = rpc.receiptCalls
        assertTrue(
            BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = signedPayload(limitedTxId, AssetId.USDC_BASE, usdcAmount),
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                ownBaseAddress = OWN_ADDR,
                messageId = "msg-rate-limited",
                db = db,
                rpc = rpc,
                rateLimiter = tinyLimiter,
                nowMs = { 2_000L }
            ) is BaseChatPaymentCheckResult.Unresolved
        )
        assertEquals(callsBeforeRateLimit, rpc.receiptCalls)
    }

    @Test
    fun receiverVerificationEndToEndWithBaseRpcClientAndMockWebServer(): Unit = runBlocking {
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

            fun rpcOk(id: Int, resultJson: String): MockResponse =
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Connection", "close")
                    .body("""{"jsonrpc":"2.0","id":$id,"result":$resultJson}""")
                    .build()

            val usdcUnits = BigInteger.valueOf(2_000_000L)
            val fromTopic = BaseOnChainPaymentVerifier.encodeIndexedAddressTopic(PAYER_ADDR)
            val toTopic = BaseOnChainPaymentVerifier.encodeIndexedAddressTopic(OWN_ADDR)

            server.enqueue(rpcOk(1, """"0x2105""""))
            server.enqueue(
                rpcOk(
                    2,
                    """{
                        "transactionHash":"$USDC_TXID",
                        "blockNumber":"0x17d7841",
                        "blockHash":"$SAMPLE_BLOCK_HASH",
                        "from":"$PAYER_ADDR",
                        "to":"${BaseConstants.USDC_CONTRACT}",
                        "status":"0x1",
                        "gasUsed":"0xd6d8",
                        "logs":[{
                            "address":"${BaseConstants.USDC_CONTRACT}",
                            "topics":["${BaseConstants.ERC20_TRANSFER_TOPIC}","$fromTopic","$toTopic"],
                            "data":"${uint256Hex(usdcUnits)}",
                            "logIndex":"0x0",
                            "removed":false
                        }]
                    }"""
                )
            )
            val missingTxId = "0x" + "99".repeat(32)
            server.enqueue(rpcOk(3, "null"))
            server.enqueue(rpcOk(4, "null"))
            val unavailableTxId = "0x" + "88".repeat(32)
            server.enqueue(
                MockResponse.Builder()
                    .code(503)
                    .addHeader("Connection", "close")
                    .body("service unavailable")
                    .build()
            )

            val payload = signedPayload(
                txId = USDC_TXID,
                asset = AssetId.USDC_BASE,
                amountUnits = usdcUnits
            )
            val ok = BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = payload,
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                ownBaseAddress = OWN_ADDR,
                messageId = "msg-e2e-1",
                db = db,
                rpc = rpcClient
            )
            assertEquals(BaseChatPaymentCheckResult.Verified(AssetId.USDC_BASE, usdcUnits), ok)

            assertEquals(
                BaseChatPaymentCheckResult.Verified(AssetId.USDC_BASE, usdcUnits),
                BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                    payload = payload,
                    senderNostrPubkey = SENDER_PUB,
                    recipientPubkey = RECIPIENT_PUB,
                    ownBaseAddress = OWN_ADDR,
                    messageId = "msg-e2e-1",
                    db = db,
                    rpc = rpcClient
                )
            )
            assertEquals(
                BaseChatPaymentCheckResult.Refuted(BaseChatPaymentProtocol.ALREADY_CREDITED_REASON),
                BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                    payload = payload,
                    senderNostrPubkey = SENDER_PUB,
                    recipientPubkey = RECIPIENT_PUB,
                    ownBaseAddress = OWN_ADDR,
                    messageId = "msg-e2e-replay",
                    db = db,
                    rpc = rpcClient
                )
            )

            val notFound = BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = signedPayload(missingTxId, AssetId.USDC_BASE, usdcUnits),
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                ownBaseAddress = OWN_ADDR,
                messageId = "msg-e2e-missing",
                db = db,
                rpc = rpcClient
            )
            assertEquals(BaseChatPaymentCheckResult.NotFound, notFound)

            val unresolved = BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = signedPayload(unavailableTxId, AssetId.USDC_BASE, usdcUnits),
                senderNostrPubkey = SENDER_PUB,
                recipientPubkey = RECIPIENT_PUB,
                ownBaseAddress = OWN_ADDR,
                messageId = "msg-e2e-503",
                db = db,
                rpc = rpcClient
            )
            assertTrue("Expected Unresolved on HTTP 503, got $unresolved", unresolved is BaseChatPaymentCheckResult.Unresolved)
        } finally {
            server.close()
        }
    }

    @Test
    fun chatPaymentClaimsOfAnotherWalletArePurgedAndAWipeDuringTheCheckIsUnresolved() = runBlocking {
        val usdcUnits = BigInteger.valueOf(2_000_000L)
        val otherOwner = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"

        val mine = VerifiedBaseChatPaymentClaim(
            txId = "0x" + "61".repeat(32),
            asset = AssetId.USDC_BASE,
            amountUnits = usdcUnits,
            senderPubkey = SENDER_PUB,
            messageId = "msg-mine",
            checkedAtMs = 1_000L,
            ownerAddress = OWN_ADDR
        )
        val theirs = mine.copy(txId = "0x" + "62".repeat(32), messageId = "msg-theirs", ownerAddress = otherOwner)
        assertTrue(db.tryClaimVerifiedChatPayment(mine))
        assertTrue(db.tryClaimVerifiedChatPayment(theirs))
        db.purgeOtherAddresses(OWN_ADDR)
        assertEquals(mine, db.getVerifiedChatPaymentByTxId(mine.txId))
        assertNull(db.getVerifiedChatPaymentByTxId(theirs.txId))

        val wipeTxId = "0x" + "63".repeat(32)
        val rpc = FakeBaseRpc()
        rpc.receipts[wipeTxId] = usdcReceipt(
            txHash = wipeTxId,
            from = PAYER_ADDR,
            to = OWN_ADDR,
            amountUnits = usdcUnits
        )
        rpc.onReceiptFetch = { db.wipeAll() }
        val res = BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
            payload = signedPayload(wipeTxId, AssetId.USDC_BASE, usdcUnits),
            senderNostrPubkey = SENDER_PUB,
            recipientPubkey = RECIPIENT_PUB,
            ownBaseAddress = OWN_ADDR,
            messageId = "msg-wipe",
            db = db,
            rpc = rpc,
            nowMs = { 5_000_000L }
        )
        rpc.onReceiptFetch = null
        assertEquals(BaseChatPaymentCheckResult.Unresolved(BaseChatPaymentProtocol.WALLET_WIPED_REASON), res)
        assertNull(db.getVerifiedChatPaymentByTxId(wipeTxId))
    }
}
