package app.kyrn.gateway

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.kyrn.kaspa.KaspaApi
import app.kyrn.kaspa.KaspaDatabase
import app.kyrn.kaspa.KaspaHttpException
import app.kyrn.kaspa.KaspaPaymentLedger
import app.kyrn.kaspa.KaspaPaymentLifecycle
import app.kyrn.kaspa.KaspaWalletEngine
import app.kyrn.kaspa.KaspaWitnessClient
import app.kyrn.kaspa.KaspaWitnessEndpoint
import app.kyrn.kaspa.KaspaWitnessPolicy
import app.kyrn.kaspa.KaspaWitnessReceipt
import app.kyrn.kaspa.KaspaWitnessReceiptCodec
import app.kyrn.kaspa.OkHttpKaspaApiClient
import app.kyrn.kaspa.PaymentEndReason
import app.kyrn.kaspa.PaymentStatus
import app.kyrn.kaspa.SendOutcome
import app.kyrn.kaspa.WitnessFetchResult
import app.kyrn.kaspa.core.BalanceResponse
import app.kyrn.kaspa.core.FeeBucket
import app.kyrn.kaspa.core.FeeEstimateResponse
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.KaspaTransactionId
import app.kyrn.kaspa.core.KaspaTransactionSigner
import app.kyrn.kaspa.core.KaspaWalletKey
import app.kyrn.kaspa.core.Outpoint
import app.kyrn.kaspa.core.PostTransactionResponse
import app.kyrn.kaspa.core.RawInput
import app.kyrn.kaspa.core.RawOutputWithVersion
import app.kyrn.kaspa.core.RawTransaction
import app.kyrn.kaspa.core.Schnorr
import app.kyrn.kaspa.core.ScriptPublicKey
import app.kyrn.kaspa.core.ScriptPublicKeyWithVersion
import app.kyrn.kaspa.core.TransactionAcceptanceResponse
import app.kyrn.kaspa.core.TransactionResponse
import app.kyrn.kaspa.core.TransactionsCountResponse
import app.kyrn.kaspa.core.UtxoData
import app.kyrn.kaspa.core.UtxoEntry
import app.kyrn.link.crypto.LinkCryptoConstants
import app.kyrn.link.crypto.VerifiedNearbyPeer
import app.kyrn.link.sync.LinkEnvelope
import app.kyrn.nostr.hexToByteArray
import app.kyrn.nostr.toHexString
import app.kyrn.protocol.KaspaHandoffPacket
import com.google.gson.Gson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import app.kyrn.kaspa.PaymentRecord

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GatewayKaspaHandoffTest {
    private enum class MessageType { KASPA_PAYMENT_HANDOFF, KASPA_PAYMENT_RESULT }

    private fun GatewayService.wireKaspaSend(handler: (peerId: String, type: MessageType, bytes: ByteArray) -> Boolean) {
        enqueueEnvelope = { env ->
            if (env.envType != LinkEnvelope.ENV_KASPA_HANDOFF_OR_RECEIPT || env.body.size < 2) {
                false
            } else {
                val sub = env.body[0].toUByte()
                val inner = env.body.copyOfRange(1, env.body.size)
                when (sub) {
                    LinkEnvelope.KASPA_SUB_HANDOFF -> {
                        val handoff = KaspaHandoffPacket.decodeHandoff(inner)
                        val peer = handoff?.let { lastKaspaGatewayForTx(it.normTxId) }
                            ?: availableGatewayPeers().firstOrNull()
                            ?: gatewayPeerId
                        handler(peer, MessageType.KASPA_PAYMENT_HANDOFF, inner)
                    }
                    LinkEnvelope.KASPA_SUB_RESULT -> {
                        handler(payerPeerId, MessageType.KASPA_PAYMENT_RESULT, inner)
                    }
                    else -> false
                }
            }
        }
    }

    private fun GatewayService.handleKaspaHandoff(
        type: MessageType,
        payload: ByteArray,
        fromPeerID: String,
        directedToUs: Boolean
    ): Boolean {
        if (!directedToUs) return false
        return when (type) {
            MessageType.KASPA_PAYMENT_HANDOFF -> {
                val pkt = KaspaHandoffPacket.decodeHandoff(payload) ?: return false
                handleIncomingKaspaHandoff(pkt, fromPeerID)
            }
            MessageType.KASPA_PAYMENT_RESULT -> {
                val res = KaspaHandoffPacket.decodeResult(payload) ?: return false
                val parsedReceipts = res.witnessReceiptsJson
                    ?.let { KaspaWitnessReceiptCodec.parseReceiptsTagJson(it) }
                    .orEmpty()
                handleIncomingKaspaResult(res, parsedReceipts, fromPeerID)
            }
        }
    }

    private lateinit var app: Application
    private val payerWallet = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!
    private val recipientAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
    private val gatewayPeerId = "aa".repeat(8)
    private val payerPeerId = "bb".repeat(8)
    private val stockPeerId = "cc".repeat(8)

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        GatewayDatabase.getInstance(app).clearAll()
        GatewayPreferences.resetForPanic(app)
        GatewayPreferences.init(app)
    }

    @After
    fun tearDown() {
        GatewayDatabase.getInstance(app).clearAll()
        GatewayPreferences.resetForPanic(app)
    }

    private fun buildSignedTx(utxoHex: String = "f1".repeat(32), amountSompi: Long = 100_000_000L): RawTransaction {
        val spk = KaspaAddress.getScriptPublicKey(payerWallet.address)
        val recSpk = KaspaAddress.getScriptPublicKey(recipientAddr)
        val utxo = UtxoEntry(
            address = payerWallet.address,
            outpoint = Outpoint(utxoHex, 0),
            utxoEntry = UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000L, false)
        )
        val raw = RawTransaction(
            inputs = listOf(RawInput(utxo.outpoint, "")),
            outputs = listOf(
                RawOutputWithVersion(amountSompi, ScriptPublicKeyWithVersion(recSpk, 0)),
                RawOutputWithVersion(1_000_000_000L - amountSompi - 2_500L, ScriptPublicKeyWithVersion(spk, 0))
            )
        )
        return KaspaTransactionSigner.signTransaction(raw, listOf(utxo), payerWallet.privateKey)
    }

    @Test
    fun `offline payer marks handed off before send, gateway submits over OkHttp without storing, answer only triggers early poll`() =
        runBlocking {
            val db = KaspaDatabase.createInMemoryForTests(app)
            val server = MockWebServer()
            server.start()
            val httpClient = OkHttpClient()
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val gatewayRestClient = OkHttpKaspaApiClient(
                    baseUrl = baseUrl,
                    clientProvider = { httpClient },
                    trackConnectionAdvisor = false,
                    fallbackBaseUrl = null,
                    maxResponseBytes = OkHttpKaspaApiClient.MAX_RESPONSE_BYTES
                )
                val spk = KaspaAddress.getScriptPublicKey(payerWallet.address)
                val coin = UtxoEntry(
                    payerWallet.address,
                    Outpoint("a1".repeat(32), 0),
                    UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000L, false)
                )
                val payerApi = OkHttpKaspaApiClient(
                    baseUrl = baseUrl,
                    clientProvider = { httpClient },
                    trackConnectionAdvisor = false,
                    fallbackBaseUrl = null,
                    maxResponseBytes = OkHttpKaspaApiClient.MAX_RESPONSE_BYTES
                )
                var offline = false
                var clock = 10_000_000L
                val ledger = KaspaPaymentLedger(db, nowMs = { clock })
                val payerEngine = KaspaWalletEngine(
                    db = db,
                    api = payerApi,
                    walletProvider = { payerWallet },
                    nowMs = { clock },
                    lookupCheckDelayMs = 0L,
                    orphanWaitDelayMs = 0L,
                    ledger = ledger
                )

                server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body(Gson().toJson(listOf(coin))).build())
                server.enqueue(
                    MockResponse.Builder().code(200).addHeader("Connection", "close").body(
                        """{"transaction_id":"${coin.outpoint.transactionId}","inputs":[],"outputs":[{"amount":${coin.utxoEntry.amount},"script_public_key":"$spk","script_public_key_address":"${payerWallet.address}","index":0,"script_public_key_type":"pubkey"}],"is_accepted":true}"""
                    ).build()
                )
                server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"priorityBucket":{"feerate":100.0,"estimatedSeconds":1},"normalBuckets":[{"feerate":100.0,"estimatedSeconds":2}],"lowBuckets":[]}""").build())
                server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"total":0}""").build())
                payerEngine.refresh().getOrThrow()

                offline = true
                server.enqueue(MockResponse.Builder().code(503).addHeader("Connection", "close").body("offline").build())
                val outcome = payerEngine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L)
                assertTrue(outcome is SendOutcome.QueuedOffline)
                val queued = (outcome as SendOutcome.QueuedOffline).record
                assertNull(queued.handedOffAtMs)
                assertEquals("Signed (waiting for internet)", KaspaPaymentLifecycle.statusDescription(queued))

                val payerGateway = GatewayService(InMemoryGatewayUplinkStorage()) { clock }
                val onlineGatewayStorage = InMemoryGatewayUplinkStorage()
                val onlineGateway = GatewayService(onlineGatewayStorage) { clock }

                val sentToGateway = Collections.synchronizedList(mutableListOf<Pair<MessageType, ByteArray>>())
                val sentBackToPayer = Collections.synchronizedList(mutableListOf<Pair<MessageType, ByteArray>>())
                val earlyPolledTxIds = Collections.synchronizedList(mutableListOf<String>())
                var markSetBeforeSend = false

                payerGateway.kaspaOnline = { !offline }
                payerGateway.availableGatewayPeers = { listOf(gatewayPeerId) }
                payerGateway.pendingKaspaPayments = {
                    payerEngine.pendingOfflineHandoffs(KaspaHandoffPacket.MAX_RAW_TX_BYTES)
                        .map { GatewayService.KaspaHandoffCandidate(it.txId, it.rawTxJson) }
                }
                payerGateway.markKaspaPaymentHandedOff = { txId, atMs ->
                    val updated = payerEngine.markPaymentHandedOff(txId, atMs)
                    updated != null && updated.status == PaymentStatus.SIGNED_OFFLINE && updated.handedOffAtMs != null
                }
                payerGateway.wireKaspaSend { peerId, type, bytes ->
                    assertEquals(gatewayPeerId, peerId)
                    markSetBeforeSend = db.getPaymentByTxId(queued.txId)?.handedOffAtMs != null
                    sentToGateway += type to bytes
                    true
                }
                payerGateway.isPeerVerifiedNearby = { it == gatewayPeerId }
                payerGateway.triggerKaspaEarlyPoll = { txId -> earlyPolledTxIds += txId }

                assertEquals(1, payerGateway.handoffPendingKaspaPayments())
                assertTrue("markHandedOff must be persisted BEFORE sending to gateway", markSetBeforeSend)
                assertEquals(1, sentToGateway.size)
                assertEquals(MessageType.KASPA_PAYMENT_HANDOFF, sentToGateway.single().first)

                val afterHandoff = db.getPaymentByTxId(queued.txId)!!
                assertEquals(PaymentStatus.SIGNED_OFFLINE, afterHandoff.status)
                assertNotNull(afterHandoff.handedOffAtMs)
                assertNotNull(afterHandoff.rawTxJson)
                assertEquals("Sent offline", KaspaPaymentLifecycle.statusLabel(afterHandoff))
                assertEquals("Sent offline", KaspaPaymentLifecycle.statusDescription(afterHandoff))
                assertEquals(
                    "Sent offline",
                    KaspaPaymentLifecycle.statusLabel(payerEngine.state.value.payments.single { it.txId == queued.txId })
                )

                assertEquals(0, payerGateway.handoffPendingKaspaPayments())

                onlineGateway.setEnabled(true)
                onlineGateway.kaspaOnline = { true }
                onlineGateway.isPeerVerifiedNearby = { it == payerPeerId }
                onlineGateway.submitKaspaTransaction = { rawTx -> gatewayRestClient.postTransaction(rawTx) }
                onlineGateway.wireKaspaSend { peerId, type, bytes ->
                    assertEquals(payerPeerId, peerId)
                    sentBackToPayer += type to bytes
                    true
                }
                server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"transactionId":"${queued.txId}"}""").build())

                assertTrue(
                    onlineGateway.handleKaspaHandoff(
                        type = MessageType.KASPA_PAYMENT_HANDOFF,
                        payload = sentToGateway.single().second,
                        fromPeerID = payerPeerId,
                        directedToUs = true
                    )
                )
                onlineGateway.awaitPendingKaspaSubmits()

                assertTrue(onlineGatewayStorage.listUplinks().isEmpty())
                assertTrue(onlineGateway.queuedUplinksSnapshot().isEmpty())
                assertTrue(GatewayDatabase.getInstance(app).listUplinks().isEmpty())
                assertEquals(1, sentBackToPayer.size)
                assertEquals(MessageType.KASPA_PAYMENT_RESULT, sentBackToPayer.single().first)
                val decodedResult = KaspaHandoffPacket.decodeResult(sentBackToPayer.single().second)!!
                assertEquals(queued.txId, decodedResult.txId)
                assertTrue(decodedResult.accepted)

                val fakeRejectPayload = KaspaHandoffPacket.Result(queued.txId, accepted = false, detail = "rejected (400)").encode()!!
                assertTrue(
                    payerGateway.handleKaspaHandoff(
                        type = MessageType.KASPA_PAYMENT_RESULT,
                        payload = fakeRejectPayload,
                        fromPeerID = gatewayPeerId,
                        directedToUs = true
                    )
                )
                assertEquals(listOf(queued.txId), earlyPolledTxIds)
                assertEquals(PaymentStatus.SIGNED_OFFLINE, db.getPaymentByTxId(queued.txId)!!.status)
                assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(db.getPaymentByTxId(queued.txId)!!))

                offline = false
                server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("[]").build())
                server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"priorityBucket":{"feerate":100.0,"estimatedSeconds":1},"normalBuckets":[{"feerate":100.0,"estimatedSeconds":2}],"lowBuckets":[]}""").build())
                server.enqueue(MockResponse.Builder().code(404).addHeader("Connection", "close").build())
                server.enqueue(MockResponse.Builder().code(400).addHeader("Connection", "close").body("""{"error":"transaction ${queued.txId} was already accepted"}""").build())
                server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"is_accepted":true}""").build())
                server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"transaction_id":"${queued.txId}","inputs":[],"outputs":[],"block_time":null,"payload":null,"is_accepted":true}""").build())
                server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"total":0}""").build())

                clock += 5_000L
                payerEngine.refresh().getOrThrow()

                val settled = db.getPaymentByTxId(queued.txId)!!
                assertEquals(PaymentStatus.ACCEPTED, settled.status)
                assertNotNull(settled.handedOffAtMs)
            } finally {
                db.close()
                httpClient.connectionPool.evictAll()
                server.close()
            }
        }

    @Test
    fun `failed handoff transport write never clears markHandedOff`() = runBlocking {
        val db = KaspaDatabase.createInMemoryForTests(app)
        try {
            val spk = KaspaAddress.getScriptPublicKey(payerWallet.address)
            val coin = UtxoEntry(payerWallet.address, Outpoint("c1".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000L, false))
            var clock = 5_000_000L
            val ledger = KaspaPaymentLedger(db, nowMs = { clock })
            val offlineApi = object : KaspaApi {
                override suspend fun getBalance(address: String) = throw UnknownHostException("offline")
                override suspend fun getUtxos(address: String) = throw UnknownHostException("offline")
                override suspend fun getFeeEstimate() = throw UnknownHostException("offline")
                override suspend fun getVirtualDaaScore(): Long? = null
                override suspend fun getTransaction(txId: String): TransactionResponse? = null
                override suspend fun getTransactionAcceptance(txId: String) = null
                override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
                override suspend fun getTransactionsCount(address: String) = throw UnknownHostException("offline")
                override suspend fun postTransaction(transaction: RawTransaction) = throw UnknownHostException("offline")
            }
            val engine = KaspaWalletEngine(db, offlineApi, { payerWallet }, nowMs = { clock }, ledger = ledger)
            db.replaceCachedUtxos(payerWallet.address, listOf(coin), clock)
            db.putUtxoCovenantCheck(payerWallet.address, KaspaWalletEngine.outpointKey(coin.outpoint), isPlainKas = true, nowMs = clock)
            val queued = (engine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L) as SendOutcome.QueuedOffline).record

            val gw = GatewayService(InMemoryGatewayUplinkStorage()) { clock }
            gw.kaspaOnline = { false }
            gw.availableGatewayPeers = { listOf(gatewayPeerId) }
            gw.pendingKaspaPayments = {
                engine.pendingOfflineHandoffs(KaspaHandoffPacket.MAX_RAW_TX_BYTES)
                    .map { GatewayService.KaspaHandoffCandidate(it.txId, it.rawTxJson) }
            }
            gw.markKaspaPaymentHandedOff = { txId, atMs ->
                val updated = engine.markPaymentHandedOff(txId, atMs)
                updated != null && updated.status == PaymentStatus.SIGNED_OFFLINE && updated.handedOffAtMs != null
            }
            gw.wireKaspaSend { _, _, _ -> false }

            assertEquals(0, gw.handoffPendingKaspaPayments())
            val after = db.getPaymentByTxId(queued.txId)!!
            assertEquals(PaymentStatus.SIGNED_OFFLINE, after.status)
            assertNotNull("handedOffAtMs must stay set even when send fails", after.handedOffAtMs)
            assertEquals("Sent offline", KaspaPaymentLifecycle.statusLabel(after))
        } finally {
            db.close()
        }
    }

    @Test
    fun `gateway rejects disabled mode, unverified peers, broadcast, mismatched txId, unsigned tx, oversize, and rate limit`() =
        runBlocking {
            var now = 20_000_000L
            val gw = GatewayService(InMemoryGatewayUplinkStorage()) { now }
            gw.kaspaOnline = { true }
            gw.isPeerVerifiedNearby = { it == payerPeerId }
            val submitCount = AtomicInteger(0)
            gw.submitKaspaTransaction = { tx ->
                submitCount.incrementAndGet()
                PostTransactionResponse(KaspaTransactionId.compute(tx))
            }
            val results = Collections.synchronizedList(mutableListOf<KaspaHandoffPacket.Result>())
            gw.wireKaspaSend { _, _, bytes ->
                KaspaHandoffPacket.decodeResult(bytes)?.let { results += it }
                true
            }

            val signed = buildSignedTx()
            val validTxId = KaspaTransactionId.compute(signed).lowercase()
            val gson = Gson()
            val validPayload = KaspaHandoffPacket.Handoff(validTxId, gson.toJson(signed).toByteArray()).encode()!!

            gw.setEnabled(false)
            assertFalse(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, validPayload, payerPeerId, directedToUs = true))
            gw.setEnabled(true)

            assertFalse(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, validPayload, stockPeerId, directedToUs = true))

            assertFalse(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, validPayload, payerPeerId, directedToUs = false))

            val wrongIdPayload = KaspaHandoffPacket.Handoff("ee".repeat(32), gson.toJson(signed).toByteArray()).encode()!!
            assertFalse(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, wrongIdPayload, payerPeerId, directedToUs = true))

            val unsignedTx = signed.copy(inputs = signed.inputs.map { it.copy(signatureScript = "") })
            val unsignedTxId = KaspaTransactionId.compute(unsignedTx).lowercase()
            val unsignedPayload = KaspaHandoffPacket.Handoff(unsignedTxId, gson.toJson(unsignedTx).toByteArray()).encode()!!
            assertFalse(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, unsignedPayload, payerPeerId, directedToUs = true))

            val oversized = KaspaHandoffPacket.Handoff(validTxId, ByteArray(32 * 1024 + 1) { 'x'.code.toByte() })
            assertNull(oversized.encode())

            now += 61_000L
            val firstTxs = (1..11).map { idx ->
                val tx = buildSignedTx(utxoHex = "%02x".format(idx).repeat(32), amountSompi = 50_000_000L + idx)
                val id = KaspaTransactionId.compute(tx).lowercase()
                KaspaHandoffPacket.Handoff(id, gson.toJson(tx).toByteArray()).encode()!!
            }
            for (i in 0 until GatewayService.Limits.KASPA_HANDOFFS_PER_MIN_PER_DEPOSITOR) {
                assertTrue(
                    "Deposit $i should pass rate limit",
                    gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, firstTxs[i], payerPeerId, directedToUs = true)
                )
                gw.awaitPendingKaspaSubmits()
            }
            assertFalse(
                "11th deposit inside 60s must be rate-limited",
                gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, firstTxs[10], payerPeerId, directedToUs = true)
            )

            gw.awaitPendingKaspaSubmits()
            assertEquals(10, submitCount.get())
            assertEquals(10, results.size)

            assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, firstTxs[0], payerPeerId, directedToUs = true))
            gw.awaitPendingKaspaSubmits()
            assertEquals(10, submitCount.get())
        }

    @Test
    fun `stock peer without ACCOUNT_GATEWAY capability is never selected and never receives 0xB6`() {
        assertFalse(
            GatewayService.isEligibleGatewayPeer(
                VerifiedNearbyPeer(
                    peerId = stockPeerId,
                    accountPubkeyHex = "aa".repeat(32),
                    capabilities = 0u,
                    nickname = "stock",
                    verifiedAtMs = 0L
                )
            )
        )
        assertTrue(
            GatewayService.isEligibleGatewayPeer(
                VerifiedNearbyPeer(
                    peerId = gatewayPeerId,
                    accountPubkeyHex = "aa".repeat(32),
                    capabilities = LinkCryptoConstants.CAP_GATEWAY_ONLINE,
                    nickname = "gw",
                    verifiedAtMs = 0L
                )
            )
        )

        val gw = GatewayService(InMemoryGatewayUplinkStorage()) { 1_000_000L }
        val signed = buildSignedTx()
        val txId = KaspaTransactionId.compute(signed).lowercase()
        var marked = false
        var sentCount = 0

        gw.kaspaOnline = { false }
        gw.availableGatewayPeers = { emptyList() }
        gw.pendingKaspaPayments = { listOf(GatewayService.KaspaHandoffCandidate(txId, Gson().toJson(signed))) }
        gw.markKaspaPaymentHandedOff = { _, _ -> marked = true; true }
        gw.wireKaspaSend { _, _, _ -> sentCount++; true }

        assertEquals(0, gw.handoffPendingKaspaPayments())
        assertFalse(marked)
        assertEquals(0, sentCount)
    }

    @Test
    fun `gateway maps already-accepted and mempool errors on submit to accepted result`() = runBlocking {
        val gw = GatewayService(InMemoryGatewayUplinkStorage()) { 30_000_000L }
        gw.kaspaOnline = { true }
        gw.isPeerVerifiedNearby = { it == payerPeerId }

        val tx1 = buildSignedTx(utxoHex = "d1".repeat(32), amountSompi = 60_000_000L)
        val id1 = KaspaTransactionId.compute(tx1).lowercase()
        val tx2 = buildSignedTx(utxoHex = "d2".repeat(32), amountSompi = 61_000_000L)
        val id2 = KaspaTransactionId.compute(tx2).lowercase()

        gw.submitKaspaTransaction = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            if (id == id1) {
                throw KaspaHttpException(400, """{"error":"transaction $id was already accepted"}""")
            } else {
                throw KaspaHttpException(400, """{"error":"transaction $id is already in the mempool"}""")
            }
        }
        val sentResults = Collections.synchronizedList(mutableListOf<KaspaHandoffPacket.Result>())
        gw.wireKaspaSend { _, _, bytes ->
            sentResults += KaspaHandoffPacket.decodeResult(bytes)!!
            true
        }

        val gson = Gson()
        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, KaspaHandoffPacket.Handoff(id1, gson.toJson(tx1).toByteArray()).encode()!!, payerPeerId, true))
        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, KaspaHandoffPacket.Handoff(id2, gson.toJson(tx2).toByteArray()).encode()!!, payerPeerId, true))
        gw.awaitPendingKaspaSubmits()

        assertEquals(2, sentResults.size)
        assertTrue(sentResults.all { it.accepted })
    }

    @Test
    fun `handed-off offline payment remains eligible with 5m per-tx cooldown, preserves first handedOffAtMs, and retries after transport drop`() =
        runBlocking {
            val db = KaspaDatabase.createInMemoryForTests(app)
            try {
                val spk = KaspaAddress.getScriptPublicKey(payerWallet.address)
                val coin = UtxoEntry(payerWallet.address, Outpoint("e0".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000L, false))
                var clock = 10_000_000L
                val ledger = KaspaPaymentLedger(db, nowMs = { clock })
                val offlineApi = object : KaspaApi {
                    override suspend fun getBalance(address: String) = throw UnknownHostException("offline")
                    override suspend fun getUtxos(address: String) = throw UnknownHostException("offline")
                    override suspend fun getFeeEstimate() = throw UnknownHostException("offline")
                    override suspend fun getVirtualDaaScore(): Long? = null
                    override suspend fun getTransaction(txId: String): TransactionResponse? = null
                    override suspend fun getTransactionAcceptance(txId: String) = null
                    override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
                    override suspend fun getTransactionsCount(address: String) = throw UnknownHostException("offline")
                    override suspend fun postTransaction(transaction: RawTransaction) = throw UnknownHostException("offline")
                }
                val engine = KaspaWalletEngine(db, offlineApi, { payerWallet }, nowMs = { clock }, ledger = ledger)
                db.replaceCachedUtxos(payerWallet.address, listOf(coin), clock)
                db.putUtxoCovenantCheck(payerWallet.address, KaspaWalletEngine.outpointKey(coin.outpoint), isPlainKas = true, nowMs = clock)
                val queued = (engine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L) as SendOutcome.QueuedOffline).record

                val gateway2 = "dd".repeat(8)
                val gateway3 = "ee".repeat(8)
                val deliveredPeers = mutableListOf<String>()
                var currentPeers = listOf(gatewayPeerId, gateway2)

                val gw = GatewayService(InMemoryGatewayUplinkStorage()) { clock }
                gw.kaspaOnline = { false }
                gw.availableGatewayPeers = { currentPeers }
                gw.pendingKaspaPayments = {
                    engine.pendingOfflineHandoffs(KaspaHandoffPacket.MAX_RAW_TX_BYTES)
                        .map { GatewayService.KaspaHandoffCandidate(it.txId, it.rawTxJson) }
                }
                gw.markKaspaPaymentHandedOff = { txId, atMs ->
                val updated = engine.markPaymentHandedOff(txId, atMs)
                updated != null && updated.status == PaymentStatus.SIGNED_OFFLINE && updated.handedOffAtMs != null
            }
                gw.wireKaspaSend { peerId, _, _ ->
                    if (peerId == gatewayPeerId) {
                        false
                    } else {
                        deliveredPeers += peerId
                        true
                    }
                }

                assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = gatewayPeerId))
                assertEquals(10_000_000L, db.getPaymentByTxId(queued.txId)!!.handedOffAtMs)
                assertEquals(listOf(queued.txId), engine.pendingOfflineHandoffs(KaspaHandoffPacket.MAX_RAW_TX_BYTES).map { it.txId })

                clock += 1_000L
                assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = gateway2))
                assertEquals(listOf(gateway2), deliveredPeers)
                assertEquals(10_000_000L, db.getPaymentByTxId(queued.txId)!!.handedOffAtMs)

                currentPeers = listOf(gateway3)
                clock += 2 * 60_000L
                assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = gateway3))
                assertEquals(listOf(gateway2), deliveredPeers)

                clock += 3 * 60_000L + 1_000L
                assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = gateway3))
                assertEquals(listOf(gateway2, gateway3), deliveredPeers)
                assertEquals(10_000_000L, db.getPaymentByTxId(queued.txId)!!.handedOffAtMs)
            } finally {
                db.close()
            }
        }

    @Test
    fun `gateway serializes per-depositor handoffs FIFO and allows retry after orphan rejection`() =
        runBlocking {
            val gw = GatewayService(InMemoryGatewayUplinkStorage()) { 40_000_000L }
            gw.kaspaOnline = { true }
            gw.isPeerVerifiedNearby = { it == payerPeerId }

            val parentTx = buildSignedTx(utxoHex = "e1".repeat(32), amountSompi = 50_000_000L)
            val parentId = KaspaTransactionId.compute(parentTx).lowercase()
            val childTx = buildSignedTx(utxoHex = "e2".repeat(32), amountSompi = 51_000_000L)
            val childId = KaspaTransactionId.compute(childTx).lowercase()
            val orphanTx = buildSignedTx(utxoHex = "e3".repeat(32), amountSompi = 52_000_000L)
            val orphanId = KaspaTransactionId.compute(orphanTx).lowercase()

            val order = Collections.synchronizedList(mutableListOf<String>())
            val orphanAttempts = AtomicInteger(0)
            gw.submitKaspaTransaction = { tx ->
                val id = KaspaTransactionId.compute(tx).lowercase()
                order += "start:$id"
                if (id == parentId) {
                    delay(40)
                }
                if (id == orphanId && orphanAttempts.incrementAndGet() == 1) {
                    order += "orphan:$id"
                    throw KaspaHttpException(400, "transaction $id is an orphan where orphan is disallowed")
                }
                order += "end:$id"
                PostTransactionResponse(id)
            }
            val sentResults = Collections.synchronizedList(mutableListOf<KaspaHandoffPacket.Result>())
            gw.wireKaspaSend { _, _, bytes ->
                KaspaHandoffPacket.decodeResult(bytes)?.let { sentResults += it }
                true
            }

            val gson = Gson()
            val pBytes = KaspaHandoffPacket.Handoff(parentId, gson.toJson(parentTx).toByteArray()).encode()!!
            val cBytes = KaspaHandoffPacket.Handoff(childId, gson.toJson(childTx).toByteArray()).encode()!!
            assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, pBytes, payerPeerId, directedToUs = true))
            assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, cBytes, payerPeerId, directedToUs = true))
            gw.awaitPendingKaspaSubmits()

            assertEquals(
                listOf("start:$parentId", "end:$parentId", "start:$childId", "end:$childId"),
                order.toList()
            )
            assertEquals(2, sentResults.size)
            assertTrue(sentResults.all { it.accepted })

            sentResults.clear()
            val oBytes = KaspaHandoffPacket.Handoff(orphanId, gson.toJson(orphanTx).toByteArray()).encode()!!
            assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, oBytes, payerPeerId, directedToUs = true))
            gw.awaitPendingKaspaSubmits()
            assertEquals(1, orphanAttempts.get())
            assertEquals(1, sentResults.size)
            assertFalse(sentResults[0].accepted)
            assertEquals("orphan", sentResults[0].detail)

            assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, oBytes, payerPeerId, directedToUs = true))
            gw.awaitPendingKaspaSubmits()
            assertEquals(2, orphanAttempts.get())
            assertEquals(2, sentResults.size)
            assertTrue(sentResults[1].accepted)
        }

    @Test
    fun `handoff does not send 0xB6 when markKaspaPaymentHandedOff fails or row transitioned out of SIGNED_OFFLINE`() =
        runBlocking {
            val db = KaspaDatabase.createInMemoryForTests(app)
            try {
                val clock = 50_000_000L
                val spk = KaspaAddress.getScriptPublicKey(payerWallet.address)
                val coin = UtxoEntry(
                    payerWallet.address,
                    Outpoint("f1".repeat(32), 0),
                    UtxoData(200_000_000L, ScriptPublicKey(spk), 100L, false)
                )
                val offlineApi = object : KaspaApi {
                    override suspend fun getBalance(address: String) = throw java.net.UnknownHostException("offline")
                    override suspend fun getUtxos(address: String) = throw java.net.UnknownHostException("offline")
                    override suspend fun getFeeEstimate() = throw java.net.UnknownHostException("offline")
                    override suspend fun getVirtualDaaScore(): Long? = null
                    override suspend fun getTransaction(txId: String): TransactionResponse? = null
                    override suspend fun getTransactionAcceptance(txId: String) = null
                    override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
                    override suspend fun getTransactionsCount(address: String) = throw java.net.UnknownHostException("offline")
                    override suspend fun postTransaction(transaction: RawTransaction) = throw java.net.UnknownHostException("offline")
                }
                var activeWallet: KaspaWalletKey.DerivedWallet? = payerWallet
                val ledger = KaspaPaymentLedger(db, nowMs = { clock })
                val engine = KaspaWalletEngine(db, offlineApi, { activeWallet }, nowMs = { clock }, ledger = ledger)
                db.replaceCachedUtxos(payerWallet.address, listOf(coin), clock)
                db.putUtxoCovenantCheck(payerWallet.address, KaspaWalletEngine.outpointKey(coin.outpoint), isPlainKas = true, nowMs = clock)
                val queued = (engine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L) as SendOutcome.QueuedOffline).record
                val rawTxJson = queued.rawTxJson!!

                val sentCount = AtomicInteger(0)
                val gw = GatewayService(InMemoryGatewayUplinkStorage()) { clock }
                gw.kaspaOnline = { false }
                gw.availableGatewayPeers = { listOf(gatewayPeerId) }
                gw.wireKaspaSend { _, _, _ -> sentCount.incrementAndGet(); true }

                activeWallet = null
                gw.pendingKaspaPayments = { listOf(GatewayService.KaspaHandoffCandidate(queued.txId, rawTxJson)) }
                gw.markKaspaPaymentHandedOff = { txId, atMs ->
                    val updated = engine.markPaymentHandedOff(txId, atMs)
                    updated != null && updated.status == PaymentStatus.SIGNED_OFFLINE && updated.handedOffAtMs != null
                }
                assertEquals(0, gw.handoffPendingKaspaPayments())
                assertEquals(0, sentCount.get())
                assertNull(db.getPaymentByTxId(queued.txId)!!.handedOffAtMs)

                activeWallet = payerWallet
                ledger.transition(queued.txId, PaymentStatus.FAILED, PaymentEndReason.CLEAN_REJECT) {
                    it.copy(rawTxJson = null, updatedAtMs = clock + 10L)
                }
                assertEquals(0, gw.handoffPendingKaspaPayments())
                assertEquals(0, sentCount.get())
                val failedRow = db.getPaymentByTxId(queued.txId)!!
                assertEquals(PaymentStatus.FAILED, failedRow.status)
                assertNull("markPaymentHandedOff must not stamp a FAILED row", failedRow.handedOffAtMs)
                assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(failedRow))
            } finally {
                db.close()
            }
        }

    @Test
    fun `enforces rate limit before parse, per-depositor cap, total queue cap, and concurrency cap`() =
        runBlocking {
            var now = 60_000_000L
            val gw = GatewayService(InMemoryGatewayUplinkStorage()) { now }
            gw.kaspaOnline = { true }
            gw.isPeerVerifiedNearby = { true }
            val gson = Gson()

            val sampleTx = buildSignedTx(utxoHex = "a1".repeat(32), amountSompi = 50_000_000L)
            val sampleJsonBytes = gson.toJson(sampleTx).toByteArray()
            for (i in 0 until GatewayService.Limits.KASPA_HANDOFFS_PER_MIN_PER_DEPOSITOR) {
                val bogusId = "%02x".format(i + 1).repeat(32)
                val bogus = KaspaHandoffPacket.Handoff(bogusId, sampleJsonBytes).encode()!!
                assertFalse(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, bogus, payerPeerId, directedToUs = true))
            }
            val validAfterFlood = KaspaHandoffPacket.Handoff(
                KaspaTransactionId.compute(sampleTx).lowercase(),
                sampleJsonBytes
            ).encode()!!
            assertFalse(
                "Valid handoff after 10 invalid attempts in same minute must be rate-limited",
                gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, validAfterFlood, payerPeerId, directedToUs = true)
            )

            now += 61_000L
            val gate = CompletableDeferred<Unit>()
            val activeSubmits = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val firstStarted = CompletableDeferred<Unit>()
            gw.submitKaspaTransaction = { tx ->
                val cur = activeSubmits.incrementAndGet()
                maxConcurrent.accumulateAndGet(cur) { prev, next -> maxOf(prev, next) }
                firstStarted.complete(Unit)
                gate.await()
                activeSubmits.decrementAndGet()
                PostTransactionResponse(KaspaTransactionId.compute(tx))
            }
            gw.wireKaspaSend { _, _, _ -> true }

            fun makeHandoff(seedByte: Int, amount: Long): ByteArray {
                val tx = buildSignedTx(utxoHex = "%02x".format(seedByte).repeat(32), amountSompi = amount)
                return KaspaHandoffPacket.Handoff(
                    KaspaTransactionId.compute(tx).lowercase(),
                    gson.toJson(tx).toByteArray()
                ).encode()!!
            }

            val peer0 = "10".repeat(8)
            assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, makeHandoff(1, 50_000_001L), peer0, directedToUs = true))
            firstStarted.await()

            for (i in 2..6) {
                assertTrue(
                    "Queued item $i for peer0 should be accepted",
                    gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, makeHandoff(i, 50_000_000L + i), peer0, directedToUs = true)
                )
            }
            assertFalse(
                "6th queued item for peer0 must exceed per-depositor queue cap",
                gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, makeHandoff(7, 50_000_007L), peer0, directedToUs = true)
            )

            var seed = 10
            var totalCapHit = false
            for (p in 1..6) {
                val peer = "%02x".format(0x20 + p).repeat(8)
                for (j in 0 until GatewayService.Limits.MAX_QUEUED_KASPA_PER_DEPOSITOR) {
                    val accepted = gw.handleKaspaHandoff(
                        MessageType.KASPA_PAYMENT_HANDOFF,
                        makeHandoff(seed++, 60_000_000L + seed),
                        peer,
                        directedToUs = true
                    )
                    if (!accepted) {
                        totalCapHit = true
                        break
                    }
                }
                if (totalCapHit) break
            }
            assertTrue("Total Kaspa queue cap (${GatewayService.Limits.MAX_QUEUED_KASPA_TOTAL}) must reject excess handoffs", totalCapHit)

            delay(50L)
            assertTrue(
                "Concurrent outbound Kaspa submits must not exceed ${GatewayService.Limits.MAX_CONCURRENT_KASPA_SUBMITS} (was ${maxConcurrent.get()})",
                maxConcurrent.get() <= GatewayService.Limits.MAX_CONCURRENT_KASPA_SUBMITS
            )

            gate.complete(Unit)
            gw.awaitPendingKaspaSubmits()
        }

    @Test
    fun `offline peer omits ACCOUNT_GATEWAY capability and gateway offline result deprioritizes peer`() {
        val prevEnabled = GatewayLinkState.enabled
        val prevProvider = GatewayLinkState.isOnlineProvider
        try {
            GatewayLinkState.enabled = true
            GatewayLinkState.isOnlineProvider = { false }
            assertFalse(
                "Offline phone must not advertise gateway",
                GatewayLinkState.isAdvertisingGateway()
            )
            GatewayLinkState.isOnlineProvider = { true }
            assertTrue(
                "Online phone with gateway enabled must advertise gateway",
                GatewayLinkState.isAdvertisingGateway()
            )
        } finally {
            GatewayLinkState.enabled = prevEnabled
            GatewayLinkState.isOnlineProvider = prevProvider
        }

        var now = 70_000_000L
        val offlinePeer = "b1".repeat(8)
        val onlinePeer = "b2".repeat(8)
        val storage = InMemoryGatewayUplinkStorage()
        storage.addKaspaHandoffGateway("cc".repeat(32), offlinePeer)
        val gw = GatewayService(storage) { now }
        gw.isPeerVerifiedNearby = { it == offlinePeer || it == onlinePeer }
        gw.availableGatewayPeers = { listOf(offlinePeer, onlinePeer) }

        gw.recordGatewayResponse(offlinePeer)
        assertEquals(offlinePeer, gw.selectGatewayPeer())

        now += 1_000L
        val offlineReply = KaspaHandoffPacket.Result(
            txId = "cc".repeat(32),
            accepted = false,
            detail = "gateway offline"
        ).encode()!!
        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_RESULT, offlineReply, offlinePeer, directedToUs = true))

        assertEquals(
            "Online gateway must be selected ahead of peer that answered gateway offline",
            onlinePeer,
            gw.selectGatewayPeer()
        )
        assertEquals(
            "Even when preferred, peer in offline cooldown should yield to online peer",
            onlinePeer,
            gw.selectGatewayPeer(preferredGatewayPeerId = offlinePeer)
        )
    }

    @Test
    fun `concurrent handoffPendingKaspaPayments sends each tx to at most one gateway`() = runBlocking {
        val signed = buildSignedTx(utxoHex = "c9".repeat(32), amountSompi = 55_000_000L)
        val txId = KaspaTransactionId.compute(signed).lowercase()
        val rawJson = Gson().toJson(signed)

        val gw = GatewayService(InMemoryGatewayUplinkStorage()) { 80_000_000L }
        val peerA = "c1".repeat(8)
        val peerB = "c2".repeat(8)
        val deliveredPeers = Collections.synchronizedList(mutableListOf<String>())
        val markGate = java.util.concurrent.CountDownLatch(1)

        gw.kaspaOnline = { false }
        gw.availableGatewayPeers = { listOf(peerA, peerB) }
        gw.pendingKaspaPayments = { listOf(GatewayService.KaspaHandoffCandidate(txId, rawJson)) }
        gw.markKaspaPaymentHandedOff = { _, _ ->
            markGate.await(2, java.util.concurrent.TimeUnit.SECONDS)
            true
        }
        gw.wireKaspaSend { peerId, _, _ ->
            deliveredPeers += peerId
            true
        }

        val t1 = Thread { gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA) }
        val t2 = Thread { gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerB) }
        t1.start()
        Thread.sleep(30)
        t2.start()
        Thread.sleep(30)
        markGate.countDown()
        t1.join(3_000)
        t2.join(3_000)

        assertEquals("Concurrent handoffs must send to at most one gateway", 1, deliveredPeers.size)
    }

    @Test
    fun `NEVER_LEFT refuses canMakeNewPayment if leftPhoneAtMs or handedOffAtMs is set`() {
        val base = PaymentRecord(
            id = "never-left",
            txId = "d9".repeat(32),
            fromAddress = payerWallet.address,
            toAddress = recipientAddr,
            amountSompi = 10_000_000L,
            feeSompi = 1_000L,
            status = PaymentStatus.EXPIRED,
            createdAtMs = 1_000L,
            updatedAtMs = 2_000L,
            endReason = PaymentEndReason.NEVER_LEFT
        )
        assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(base))
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(base.copy(handedOffAtMs = 1_500L)))
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(base.copy(leftPhoneAtMs = 1_500L)))
    }

    @Test
    fun `exception from markKaspaPaymentHandedOff rolls back cooldown reservation and allows retry`() {
        var now = 1_000_000L
        val gw = GatewayService(InMemoryGatewayUplinkStorage()) { now }
        val signed = buildSignedTx()
        val txId = KaspaTransactionId.compute(signed).lowercase()
        val rawJson = Gson().toJson(signed)
        val peerA = "1111111111111111"
        var shouldThrow = true
        var sentCount = 0

        gw.kaspaOnline = { false }
        gw.availableGatewayPeers = { listOf(peerA) }
        gw.pendingKaspaPayments = { listOf(GatewayService.KaspaHandoffCandidate(txId, rawJson)) }
        gw.markKaspaPaymentHandedOff = { _, _ ->
            if (shouldThrow) throw IllegalStateException("sqlite busy")
            true
        }
        gw.wireKaspaSend { _, _, _ ->
            sentCount++
            true
        }

        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        assertEquals(0, sentCount)

        shouldThrow = false
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        assertEquals(1, sentCount)
    }

    @Test
    fun `caps distinct nearby gateways per offline payment at two and failed send does not burn a slot`() {
        var now = 1_000_000L
        val gw = GatewayService(InMemoryGatewayUplinkStorage()) { now }
        val signed = buildSignedTx()
        val txId = KaspaTransactionId.compute(signed).lowercase()
        val rawJson = Gson().toJson(signed)
        val peerA = "1111111111111111"
        val peerB = "2222222222222222"
        val peerC = "3333333333333333"
        val peerD = "4444444444444444"
        val delivered = mutableListOf<String>()
        var failPeer: String? = peerA

        gw.kaspaOnline = { false }
        gw.availableGatewayPeers = { listOf(peerA, peerB, peerC, peerD) }
        gw.pendingKaspaPayments = { listOf(GatewayService.KaspaHandoffCandidate(txId, rawJson)) }
        gw.markKaspaPaymentHandedOff = { _, _ -> true }
        gw.wireKaspaSend { peerId, _, _ ->
            if (peerId == failPeer) {
                false
            } else {
                delivered += peerId
                true
            }
        }

        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        failPeer = null

        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerB))
        assertEquals(listOf(peerB), delivered)

        now += GatewayService.Limits.KASPA_TX_HANDOFF_COOLDOWN_MS + 1_000L
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerC))
        assertEquals(listOf(peerB, peerC), delivered)

        now += GatewayService.Limits.KASPA_TX_HANDOFF_COOLDOWN_MS + 1_000L
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerD))
        assertEquals(listOf(peerB, peerC), delivered)

        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerB))
        assertEquals(listOf(peerB, peerC, peerB), delivered)
    }

    @Test
    fun `distinct gateway cap persists across GatewayService restart and setEnabled false`() {
        var now = 1_000_000L
        val sharedStorage = InMemoryGatewayUplinkStorage()
        val signed = buildSignedTx()
        val txId = KaspaTransactionId.compute(signed).lowercase()
        val rawJson = Gson().toJson(signed)
        val peerA = "1111111111111111"
        val peerB = "2222222222222222"
        val peerC = "3333333333333333"
        val delivered = mutableListOf<String>()

        fun makeService(): GatewayService = GatewayService(sharedStorage) { now }.apply {
            kaspaOnline = { false }
            availableGatewayPeers = { listOf(peerA, peerB, peerC) }
            pendingKaspaPayments = { listOf(GatewayService.KaspaHandoffCandidate(txId, rawJson)) }
            markKaspaPaymentHandedOff = { _, _ -> true }
            wireKaspaSend { peerId, _, _ ->
                delivered += peerId
                true
            }
        }

        val gw1 = makeService()
        assertEquals(1, gw1.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        now += GatewayService.Limits.KASPA_TX_HANDOFF_COOLDOWN_MS + 1_000L
        assertEquals(1, gw1.handoffPendingKaspaPayments(preferredGatewayPeerId = peerB))
        gw1.setEnabled(false)

        now += GatewayService.Limits.KASPA_TX_HANDOFF_COOLDOWN_MS + 1_000L
        val gw2 = makeService()
        assertEquals("3rd distinct peer must still be refused after restart", 0, gw2.handoffPendingKaspaPayments(preferredGatewayPeerId = peerC))
        assertEquals(listOf(peerA, peerB), delivered)
    }

    @Test
    fun `throwing sendKaspaPacketToPeer keeps reservation and continues remaining payments`() {
        val now = 1_000_000L
        val gw = GatewayService(InMemoryGatewayUplinkStorage()) { now }
        val tx1 = buildSignedTx(utxoHex = "11".repeat(32), amountSompi = 50_000_000L)
        val tx2 = buildSignedTx(utxoHex = "22".repeat(32), amountSompi = 60_000_000L)
        val txId1 = KaspaTransactionId.compute(tx1).lowercase()
        val txId2 = KaspaTransactionId.compute(tx2).lowercase()
        val peerA = "1111111111111111"
        val deliveredTxIds = mutableListOf<String>()

        gw.kaspaOnline = { false }
        gw.availableGatewayPeers = { listOf(peerA) }
        gw.pendingKaspaPayments = {
            listOf(
                GatewayService.KaspaHandoffCandidate(txId1, Gson().toJson(tx1)),
                GatewayService.KaspaHandoffCandidate(txId2, Gson().toJson(tx2))
            )
        }
        gw.markKaspaPaymentHandedOff = { _, _ -> true }
        var call = 0
        gw.wireKaspaSend { _, _, payload ->
            call++
            if (call == 1) throw RuntimeException("ble write error")
            val decoded = KaspaHandoffPacket.decodeHandoff(payload)!!
            deliveredTxIds += decoded.txId
            true
        }

        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        assertEquals(listOf(txId2), deliveredTxIds)
    }

    @Test
    fun `unready kaspa gateway peer does not burn permanent handedOffAtMs mark`() {
        val now = 2_000_000L
        val gw = GatewayService(InMemoryGatewayUplinkStorage()) { now }
        val tx = buildSignedTx(utxoHex = "33".repeat(32), amountSompi = 50_000_000L)
        val txId = KaspaTransactionId.compute(tx).lowercase()
        val unreadyPeer = "1111111111111111"
        val readyPeer = "2222222222222222"
        var markCalls = 0
        val delivered = mutableListOf<String>()

        gw.kaspaOnline = { false }
        gw.availableGatewayPeers = { listOf(unreadyPeer) }
        gw.canSendKaspaToPeer = { it == readyPeer }
        gw.pendingKaspaPayments = { listOf(GatewayService.KaspaHandoffCandidate(txId, Gson().toJson(tx))) }
        gw.markKaspaPaymentHandedOff = { _, _ -> markCalls++; true }
        gw.wireKaspaSend { peerId, _, _ -> delivered += peerId; true }

        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = unreadyPeer))
        assertEquals(0, markCalls)
        assertTrue(delivered.isEmpty())

        gw.availableGatewayPeers = { listOf(unreadyPeer, readyPeer) }
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = unreadyPeer))
        assertEquals(1, markCalls)
        assertEquals(listOf(readyPeer), delivered)
    }

    @Test
    fun `getKaspaHandoffGateways read failure fails closed and panic wipe blocks stale rollback`() {
        val delegate = InMemoryGatewayUplinkStorage()
        var failReads = true
        val storage = object : GatewayUplinkStorage by delegate {
            override fun getKaspaHandoffGateways(txId: String): Set<String> {
                if (failReads) throw IllegalStateException("sqlite busy")
                return delegate.getKaspaHandoffGateways(txId)
            }
        }
        var now = 3_000_000L
        val gw = GatewayService(storage) { now }
        val tx = buildSignedTx(utxoHex = "44".repeat(32), amountSompi = 50_000_000L)
        val txId = KaspaTransactionId.compute(tx).lowercase()
        val peerA = "1111111111111111"
        val peerB = "2222222222222222"
        val peerC = "3333333333333333"
        delegate.addKaspaHandoffGateway(txId, peerA)
        delegate.addKaspaHandoffGateway(txId, peerB)

        var markCalls = 0
        val delivered = mutableListOf<String>()
        gw.kaspaOnline = { false }
        gw.availableGatewayPeers = { listOf(peerC) }
        gw.pendingKaspaPayments = { listOf(GatewayService.KaspaHandoffCandidate(txId, Gson().toJson(tx))) }
        gw.markKaspaPaymentHandedOff = { _, _ -> markCalls++; true }
        gw.wireKaspaSend { peerId, _, _ -> delivered += peerId; true }

        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerC))
        assertEquals(0, markCalls)
        assertTrue(delivered.isEmpty())
        assertEquals(setOf(peerA, peerB), delegate.getKaspaHandoffGateways(txId))

        failReads = false
        val tx2 = buildSignedTx(utxoHex = "55".repeat(32), amountSompi = 50_000_000L)
        val txId2 = KaspaTransactionId.compute(tx2).lowercase()
        gw.availableGatewayPeers = { listOf(peerA) }
        gw.pendingKaspaPayments = { listOf(GatewayService.KaspaHandoffCandidate(txId2, Gson().toJson(tx2))) }
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        now += GatewayService.Limits.KASPA_TX_HANDOFF_COOLDOWN_MS + 1_000L
        gw.wireKaspaSend { _, _, _ ->
            gw.wipeForPanic(null)
            false
        }
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        gw.wireKaspaSend { peerId, _, _ -> delivered += peerId; true }
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
    }

    @Test
    fun `sendKaspaResult transport throw does not kill depositor worker`() = runBlocking {
        val gw = GatewayService(InMemoryGatewayUplinkStorage()) { 60_000_000L }
        gw.kaspaOnline = { true }
        gw.isPeerVerifiedNearby = { it == payerPeerId }

        val tx1 = buildSignedTx(utxoHex = "66".repeat(32), amountSompi = 50_000_000L)
        val txId1 = KaspaTransactionId.compute(tx1).lowercase()
        val tx2 = buildSignedTx(utxoHex = "77".repeat(32), amountSompi = 51_000_000L)
        val txId2 = KaspaTransactionId.compute(tx2).lowercase()

        val submitted = Collections.synchronizedList(mutableListOf<String>())
        gw.submitKaspaTransaction = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            submitted += id
            PostTransactionResponse(id)
        }
        var resultCall = 0
        val sentResults = Collections.synchronizedList(mutableListOf<String>())
        gw.wireKaspaSend { _, _, bytes ->
            resultCall++
            if (resultCall == 1) throw RuntimeException("ble notify failed")
            KaspaHandoffPacket.decodeResult(bytes)?.let { sentResults += it.normTxId }
            true
        }

        val gson = Gson()
        val b1 = KaspaHandoffPacket.Handoff(txId1, gson.toJson(tx1).toByteArray()).encode()!!
        val b2 = KaspaHandoffPacket.Handoff(txId2, gson.toJson(tx2).toByteArray()).encode()!!
        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, b1, payerPeerId, directedToUs = true))
        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, b2, payerPeerId, directedToUs = true))
        gw.awaitPendingKaspaSubmits()

        assertEquals(listOf(txId1, txId2), submitted.toList())
        assertEquals(listOf(txId2), sentResults.toList())
    }

    @Test
    fun `unacked same-gateway handoff retries after 30s while acked handoff holds 5m cooldown and preserves two-gateway cap`() {
        var now = 1_000_000L
        val gw = GatewayService(InMemoryGatewayUplinkStorage()) { now }
        val signed = buildSignedTx(utxoHex = "88".repeat(32), amountSompi = 55_000_000L)
        val txId = KaspaTransactionId.compute(signed).lowercase()
        val rawJson = Gson().toJson(signed)
        val peerA = "1111111111111111"
        val peerB = "2222222222222222"
        val peerC = "3333333333333333"
        val delivered = mutableListOf<String>()

        gw.kaspaOnline = { false }
        gw.isPeerVerifiedNearby = { it == peerA || it == peerB || it == peerC }
        gw.availableGatewayPeers = { listOf(peerA, peerB, peerC) }
        gw.pendingKaspaPayments = { listOf(GatewayService.KaspaHandoffCandidate(txId, rawJson)) }
        gw.markKaspaPaymentHandedOff = { _, _ -> true }
        gw.wireKaspaSend { peerId, _, _ ->
            delivered += peerId
            true
        }

        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        assertEquals(listOf(peerA), delivered)

        now += GatewayService.Limits.SENDER_RETRY_COOLDOWN_MS - 1_000L
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))

        now += 1_000L
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = null))
        assertEquals(listOf(peerA, peerA), delivered)

        now += GatewayService.Limits.SENDER_RETRY_COOLDOWN_MS
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        assertEquals(listOf(peerA, peerA, peerA), delivered)

        now += 5_000L
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerB))
        assertEquals(listOf(peerA, peerA, peerA), delivered)

        val ackPayload = KaspaHandoffPacket.Result(txId, accepted = true, detail = null).encode()!!
        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_RESULT, ackPayload, peerA, directedToUs = true))

        now += GatewayService.Limits.SENDER_RETRY_COOLDOWN_MS + 1_000L
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        assertEquals(listOf(peerA, peerA, peerA), delivered)

        now += GatewayService.Limits.KASPA_TX_HANDOFF_COOLDOWN_MS
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerB))
        assertEquals(listOf(peerA, peerA, peerA, peerB), delivered)

        now += GatewayService.Limits.KASPA_TX_HANDOFF_COOLDOWN_MS + 1_000L
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerC))
        assertEquals(listOf(peerA, peerA, peerA, peerB), delivered)

        gw.wipeForPanic(null)
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerC))
        assertEquals(listOf(peerA, peerA, peerA, peerB, peerC), delivered)
    }

    @Test
    fun `unsolicited and duplicate 0xB7 cannot poison or extend cooldown and cycle 2 gets fresh retry`() {
        var now = 2_000_000L
        val gw = GatewayService(InMemoryGatewayUplinkStorage()) { now }
        val signed = buildSignedTx(utxoHex = "89".repeat(32), amountSompi = 56_000_000L)
        val txId = KaspaTransactionId.compute(signed).lowercase()
        val rawJson = Gson().toJson(signed)
        val peerA = "1111111111111111"
        val delivered = mutableListOf<String>()

        gw.kaspaOnline = { false }
        gw.isPeerVerifiedNearby = { it == peerA }
        gw.availableGatewayPeers = { listOf(peerA) }
        gw.pendingKaspaPayments = { listOf(GatewayService.KaspaHandoffCandidate(txId, rawJson)) }
        gw.markKaspaPaymentHandedOff = { _, _ -> true }
        gw.wireKaspaSend { peerId, _, _ ->
            delivered += peerId
            true
        }

        val ackBytes = KaspaHandoffPacket.Result(txId, accepted = true, detail = null).encode()!!
        assertFalse(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_RESULT, ackBytes, peerA, directedToUs = true))

        now += 1_000L
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        now += GatewayService.Limits.SENDER_RETRY_COOLDOWN_MS
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        assertEquals(listOf(peerA, peerA), delivered)

        val ackAt = now + 1_000L
        now = ackAt
        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_RESULT, ackBytes, peerA, directedToUs = true))

        now = ackAt + 2 * 60_000L
        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_RESULT, ackBytes, peerA, directedToUs = true))
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))

        now = ackAt + GatewayService.Limits.KASPA_TX_HANDOFF_COOLDOWN_MS + 1_000L
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        assertEquals(listOf(peerA, peerA, peerA), delivered)

        now += GatewayService.Limits.SENDER_RETRY_COOLDOWN_MS
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        assertEquals(listOf(peerA, peerA, peerA, peerA), delivered)
    }

    @Test
    fun `lost 0xB7 resends cached result on 0xB6 retry without re-submitting to Kaspa REST`() = runBlocking {
        val now = 3_000_000L
        val gw = GatewayService(InMemoryGatewayUplinkStorage()) { now }
        gw.kaspaOnline = { true }
        gw.isPeerVerifiedNearby = { it == payerPeerId }

        val txOk = buildSignedTx(utxoHex = "94".repeat(32), amountSompi = 53_000_000L)
        val idOk = KaspaTransactionId.compute(txOk).lowercase()
        val txReject = buildSignedTx(utxoHex = "95".repeat(32), amountSompi = 54_000_000L)
        val idReject = KaspaTransactionId.compute(txReject).lowercase()

        val submitCounts = Collections.synchronizedMap(HashMap<String, Int>())
        gw.submitKaspaTransaction = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            submitCounts[id] = (submitCounts[id] ?: 0) + 1
            if (id == idOk) {
                PostTransactionResponse(id)
            } else {
                throw KaspaHttpException(400, """{"error":"invalid script"}""")
            }
        }
        val sentResults = Collections.synchronizedList(mutableListOf<KaspaHandoffPacket.Result>())
        gw.wireKaspaSend { _, _, bytes ->
            KaspaHandoffPacket.decodeResult(bytes)?.let { sentResults += it }
            true
        }

        val gson = Gson()
        val okBytes = KaspaHandoffPacket.Handoff(idOk, gson.toJson(txOk).toByteArray()).encode()!!
        val rejectBytes = KaspaHandoffPacket.Handoff(idReject, gson.toJson(txReject).toByteArray()).encode()!!

        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, okBytes, payerPeerId, directedToUs = true))
        gw.awaitPendingKaspaSubmits()
        assertEquals(1, submitCounts[idOk])
        assertEquals(1, sentResults.size)
        assertTrue(sentResults.single().accepted)
        sentResults.clear()

        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, okBytes, payerPeerId, directedToUs = true))
        gw.awaitPendingKaspaSubmits()
        assertEquals(1, submitCounts[idOk])
        assertEquals(1, sentResults.size)
        assertEquals(idOk, sentResults.single().normTxId)
        assertTrue(sentResults.single().accepted)

        sentResults.clear()
        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, rejectBytes, payerPeerId, directedToUs = true))
        gw.awaitPendingKaspaSubmits()
        assertEquals(1, submitCounts[idReject])
        assertEquals(1, sentResults.size)
        assertFalse(sentResults.single().accepted)
        assertEquals("rejected (400)", sentResults.single().detail)
        sentResults.clear()

        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, rejectBytes, payerPeerId, directedToUs = true))
        gw.awaitPendingKaspaSubmits()
        assertEquals(1, submitCounts[idReject])
        assertEquals(1, sentResults.size)
        assertFalse(sentResults.single().accepted)
        assertEquals("rejected (400)", sentResults.single().detail)
    }

    @Test
    fun `gateway submitKaspaTxAsync invokes onGatewayKaspaTxAccepted only on accepted or idempotent accepted and survives hook throw`() =
        runBlocking {
            val gw = GatewayService(InMemoryGatewayUplinkStorage()) { 70_000_000L }
            gw.kaspaOnline = { true }
            gw.isPeerVerifiedNearby = { it == payerPeerId }

            val txAccepted = buildSignedTx(utxoHex = "91".repeat(32), amountSompi = 50_000_000L)
            val idAccepted = KaspaTransactionId.compute(txAccepted).lowercase()
            val txDuplicate = buildSignedTx(utxoHex = "92".repeat(32), amountSompi = 51_000_000L)
            val idDuplicate = KaspaTransactionId.compute(txDuplicate).lowercase()
            val txRejected = buildSignedTx(utxoHex = "93".repeat(32), amountSompi = 52_000_000L)
            val idRejected = KaspaTransactionId.compute(txRejected).lowercase()

            gw.submitKaspaTransaction = { tx ->
                when (val id = KaspaTransactionId.compute(tx).lowercase()) {
                    idAccepted -> PostTransactionResponse(id)
                    idDuplicate -> throw KaspaHttpException(400, """{"error":"transaction $id was already accepted"}""")
                    else -> throw KaspaHttpException(400, """{"error":"invalid signature"}""")
                }
            }
            gw.wireKaspaSend { _, _, _ -> true }

            val notifiedTxIds = Collections.synchronizedList(mutableListOf<String>())
            gw.onGatewayKaspaTxAccepted = { txId, _ ->
                notifiedTxIds += txId
                if (txId == idAccepted) throw RuntimeException("hook error")
            }

            val gson = Gson()
            assertTrue(
                gw.handleKaspaHandoff(
                    MessageType.KASPA_PAYMENT_HANDOFF,
                    KaspaHandoffPacket.Handoff(idAccepted, gson.toJson(txAccepted).toByteArray()).encode()!!,
                    payerPeerId,
                    directedToUs = true
                )
            )
            assertTrue(
                gw.handleKaspaHandoff(
                    MessageType.KASPA_PAYMENT_HANDOFF,
                    KaspaHandoffPacket.Handoff(idRejected, gson.toJson(txRejected).toByteArray()).encode()!!,
                    payerPeerId,
                    directedToUs = true
                )
            )
            assertTrue(
                gw.handleKaspaHandoff(
                    MessageType.KASPA_PAYMENT_HANDOFF,
                    KaspaHandoffPacket.Handoff(idDuplicate, gson.toJson(txDuplicate).toByteArray()).encode()!!,
                    payerPeerId,
                    directedToUs = true
                )
            )
            gw.awaitPendingKaspaSubmits()

            assertEquals(listOf(idAccepted, idDuplicate), notifiedTxIds.toList())
        }

    private fun signWitnessReceipt(
        privKey: ByteArray,
        txId: String,
        address: String,
        amountSompi: Long,
        blueScore: Long = 500_000_001L
    ): KaspaWitnessReceipt {
        val pubHex = Schnorr.publicKeyXOnly(privKey).toHexString()
        val unsigned = KaspaWitnessReceipt(
            version = 1,
            txId = txId.lowercase(),
            address = address.lowercase(),
            amountSompi = amountSompi,
            blueScore = blueScore,
            witnessPubkey = pubHex,
            sig = "00".repeat(64)
        )
        val sigHex = Schnorr.sign(KaspaWitnessReceiptCodec.canonicalDigest(unsigned), privKey).toHexString()
        return unsigned.copy(sig = sigHex)
    }

    @Test
    fun `gateway fetches witness receipts for 1-output and 2-output txs, attaches to 0xB7, caches for retries, and falls back on timeout`() =
        runBlocking {
            val witnessPriv = "55".repeat(32).hexToByteArray()
            val witnessPub = Schnorr.publicKeyXOnly(witnessPriv).toHexString()
            val policy = KaspaWitnessPolicy(
                requiredQuorum = 1,
                witnesses = listOf(KaspaWitnessEndpoint("w1", "https://witness.example.invalid", witnessPub))
            )

            val twoOutTx = buildSignedTx(utxoHex = "a5".repeat(32), amountSompi = 120_000_000L)
            val twoOutTxId = KaspaTransactionId.compute(twoOutTx).lowercase()
            val changeAmount = 1_000_000_000L - 120_000_000L - 2_500L
            val targets2 = GatewayService.extractWitnessTargetOutputs(twoOutTx)
            assertEquals(2, targets2.size)
            assertEquals(recipientAddr.lowercase(), targets2[0].address)
            assertEquals(120_000_000L, targets2[0].amountSompi)
            assertEquals(payerWallet.address.lowercase(), targets2[1].address)
            assertEquals(changeAmount, targets2[1].amountSompi)

            val spkPayer = KaspaAddress.getScriptPublicKey(payerWallet.address)
            val spkRec = KaspaAddress.getScriptPublicKey(recipientAddr)
            val sweepUtxo = UtxoEntry(
                address = payerWallet.address,
                outpoint = Outpoint("a6".repeat(32), 0),
                utxoEntry = UtxoData(300_000_000L, ScriptPublicKey(spkPayer), 5000L, false)
            )
            val oneOutTx = KaspaTransactionSigner.signTransaction(
                RawTransaction(
                    inputs = listOf(RawInput(sweepUtxo.outpoint, "")),
                    outputs = listOf(RawOutputWithVersion(299_000_000L, ScriptPublicKeyWithVersion(spkRec, 0)))
                ),
                listOf(sweepUtxo),
                payerWallet.privateKey
            )
            val oneOutTxId = KaspaTransactionId.compute(oneOutTx).lowercase()
            val targets1 = GatewayService.extractWitnessTargetOutputs(oneOutTx)
            assertEquals(1, targets1.size)
            assertEquals(recipientAddr.lowercase(), targets1[0].address)
            assertEquals(299_000_000L, targets1[0].amountSompi)

            val rTwoRecipient = signWitnessReceipt(witnessPriv, twoOutTxId, recipientAddr, 120_000_000L)
            val rTwoChange = signWitnessReceipt(witnessPriv, twoOutTxId, payerWallet.address, changeAmount)
            val rOneRecipient = signWitnessReceipt(witnessPriv, oneOutTxId, recipientAddr, 299_000_000L)

            val fakeWitnessClient = object : KaspaWitnessClient {
                override suspend fun fetchReceipt(
                    endpoint: KaspaWitnessEndpoint,
                    txId: String,
                    address: String
                ): WitnessFetchResult = when {
                    txId == twoOutTxId && address.equals(recipientAddr, ignoreCase = true) ->
                        WitnessFetchResult.Success(rTwoRecipient)
                    txId == twoOutTxId && address.equals(payerWallet.address, ignoreCase = true) ->
                        WitnessFetchResult.Success(rTwoChange)
                    txId == oneOutTxId && address.equals(recipientAddr, ignoreCase = true) ->
                        WitnessFetchResult.Success(rOneRecipient)
                    else -> WitnessFetchResult.Failed("unknown")
                }
            }

            val hungClient = object : KaspaWitnessClient {
                override suspend fun fetchReceipt(
                    endpoint: KaspaWitnessEndpoint,
                    txId: String,
                    address: String
                ): WitnessFetchResult {
                    delay(10_000L)
                    return WitnessFetchResult.Failed("late")
                }
            }
            val timedOut = GatewayService.fetchWitnessReceiptsForHandoffTx(
                txId = oneOutTxId,
                tx = oneOutTx,
                client = hungClient,
                policy = policy,
                retryDelayMs = 0L,
                totalTimeoutMs = 50L
            )
            assertTrue(timedOut.isEmpty())

            val gw = GatewayService(InMemoryGatewayUplinkStorage()) { 80_000_000L }
            gw.kaspaOnline = { true }
            gw.isPeerVerifiedNearby = { it == payerPeerId }

            val fallbackTx = buildSignedTx(utxoHex = "a7".repeat(32), amountSompi = 130_000_000L)
            val fallbackTxId = KaspaTransactionId.compute(fallbackTx).lowercase()
            val witnessFetchCalls = AtomicInteger(0)

            gw.submitKaspaTransaction = { tx ->
                when (val id = KaspaTransactionId.compute(tx).lowercase()) {
                    oneOutTxId -> throw KaspaHttpException(400, """{"error":"transaction $id was already accepted"}""")
                    else -> PostTransactionResponse(id)
                }
            }
            gw.fetchKaspaWitnessReceipts = { txId, tx ->
                witnessFetchCalls.incrementAndGet()
                if (txId == fallbackTxId) {
                    throw IOException("witness unreachable")
                } else {
                    GatewayService.fetchWitnessReceiptsForHandoffTx(
                        txId = txId,
                        tx = tx,
                        client = fakeWitnessClient,
                        policy = policy,
                        retryDelayMs = 0L,
                        totalTimeoutMs = 2_000L
                    )
                }
            }
            val sentResults = Collections.synchronizedList(mutableListOf<KaspaHandoffPacket.Result>())
            gw.wireKaspaSend { _, type, bytes ->
                assertEquals(MessageType.KASPA_PAYMENT_RESULT, type)
                sentResults += KaspaHandoffPacket.decodeResult(bytes)!!
                true
            }

            val gson = Gson()
            val twoOutHandoff = KaspaHandoffPacket.Handoff(twoOutTxId, gson.toJson(twoOutTx).toByteArray()).encode()!!
            val oneOutHandoff = KaspaHandoffPacket.Handoff(oneOutTxId, gson.toJson(oneOutTx).toByteArray()).encode()!!
            val fallbackHandoff = KaspaHandoffPacket.Handoff(fallbackTxId, gson.toJson(fallbackTx).toByteArray()).encode()!!

            assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, twoOutHandoff, payerPeerId, true))
            assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, oneOutHandoff, payerPeerId, true))
            assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, fallbackHandoff, payerPeerId, true))
            gw.awaitPendingKaspaSubmits()

            assertEquals(3, sentResults.size)
            assertEquals(3, witnessFetchCalls.get())

            val twoRes = sentResults.first { it.normTxId == twoOutTxId }
            assertEquals(KaspaHandoffPacket.VERSION_V2, twoRes.version)
            assertTrue(twoRes.accepted)
            val parsedTwo = KaspaWitnessReceiptCodec.parseReceiptsTagJson(twoRes.witnessReceiptsJson!!)
            assertEquals(listOf(rTwoRecipient, rTwoChange), parsedTwo)

            val oneRes = sentResults.first { it.normTxId == oneOutTxId }
            assertEquals(KaspaHandoffPacket.VERSION_V2, oneRes.version)
            assertTrue(oneRes.accepted)
            assertEquals(listOf(rOneRecipient), KaspaWitnessReceiptCodec.parseReceiptsTagJson(oneRes.witnessReceiptsJson!!))

            val fbRes = sentResults.first { it.normTxId == fallbackTxId }
            assertEquals(KaspaHandoffPacket.VERSION, fbRes.version)
            assertTrue(fbRes.accepted)
            assertNull(fbRes.witnessReceiptsJson)

            assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, twoOutHandoff, payerPeerId, true))
            assertEquals(4, sentResults.size)
            assertEquals(3, witnessFetchCalls.get())
            assertEquals(twoRes.witnessReceiptsJson, sentResults.last().witnessReceiptsJson)
        }

    @Test
    fun `offline sender verifies 0xB7 witness receipt via BIP-340, fails closed on bad receipts, upgrades online, and revokes on persistent 404`() =
        runBlocking {
            val witnessPriv = "66".repeat(32).hexToByteArray()
            val witnessPub = Schnorr.publicKeyXOnly(witnessPriv).toHexString()
            val unpinnedPriv = "77".repeat(32).hexToByteArray()
            val policy = KaspaWitnessPolicy(
                requiredQuorum = 1,
                witnesses = listOf(KaspaWitnessEndpoint("w1", "https://witness.example.invalid", witnessPub))
            )

            val db = KaspaDatabase.createInMemoryForTests(app)
            val spk = KaspaAddress.getScriptPublicKey(payerWallet.address)
            val coin1 = UtxoEntry(
                payerWallet.address,
                Outpoint("b1".repeat(32), 0),
                UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000L, false)
            )
            val coin2 = UtxoEntry(
                payerWallet.address,
                Outpoint("b2".repeat(32), 0),
                UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000L, false)
            )
            db.replaceCachedUtxos(payerWallet.address, listOf(coin1, coin2), 10_000_000L)
            db.putUtxoCovenantCheck(payerWallet.address, "${coin1.outpoint.transactionId}:0", isPlainKas = true, nowMs = 10_000_000L)
            db.putUtxoCovenantCheck(payerWallet.address, "${coin2.outpoint.transactionId}:0", isPlainKas = true, nowMs = 10_000_000L)

            var clock = 10_000_000L
            var online = false
            var txLookupMode = "not_found"
            var confirmedTxId: String? = null
            var postThrowsTimeout = false

            val fakeApi = object : KaspaApi {
                override suspend fun getBalance(address: String) = BalanceResponse(address, 0L)
                override suspend fun getUtxos(address: String): List<UtxoEntry> {
                    if (!online) throw UnknownHostException("offline")
                    return listOf(coin1, coin2)
                }
                override suspend fun getFeeEstimate() =
                    FeeEstimateResponse(FeeBucket(100.0, 1.0), listOf(FeeBucket(100.0, 1.0)), emptyList())
                override suspend fun getVirtualDaaScore(): Long? = 100_000L
                override suspend fun getTransaction(txId: String): TransactionResponse? {
                    if (!online) throw UnknownHostException("offline")
                    if (confirmedTxId != null && txId.equals(confirmedTxId, ignoreCase = true)) {
                        return TransactionResponse(
                            transactionId = confirmedTxId!!,
                            inputsOrNull = emptyList(),
                            outputs = emptyList(),
                            blockTime = clock,
                            payload = null,
                            acceptingBlockTime = clock,
                            isAccepted = true
                        )
                    }
                    return when (txLookupMode) {
                        "io_error" -> throw IOException("transient blip")
                        else -> null
                    }
                }
                override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? {
                    if (confirmedTxId != null && txId.equals(confirmedTxId, ignoreCase = true)) {
                        return TransactionAcceptanceResponse(isAccepted = true, transactionId = confirmedTxId)
                    }
                    return TransactionAcceptanceResponse(isAccepted = false, transactionId = txId)
                }
                override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
                override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(0)
                override suspend fun postTransaction(transaction: RawTransaction): PostTransactionResponse {
                    if (!online) throw UnknownHostException("offline")
                    if (postThrowsTimeout) throw SocketTimeoutException("read timed out")
                    return PostTransactionResponse(KaspaTransactionId.compute(transaction).lowercase())
                }
            }

            val engine = KaspaWalletEngine(
                db = db,
                api = fakeApi,
                walletProvider = { payerWallet },
                nowMs = { clock },
                lookupCheckDelayMs = 0L,
                orphanWaitDelayMs = 0L,
                isDeviceOnline = { online }
            )

            val out1 = engine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L)
            assertTrue(out1 is SendOutcome.QueuedOffline)
            val rec1 = (out1 as SendOutcome.QueuedOffline).record
            engine.markPaymentHandedOff(rec1.txId, clock)
            val heldBefore = db.getActiveHeldKeys(clock)
            val pendingChangeBefore = db.getPendingChange(payerWallet.address, clock)

            val payerStorage = InMemoryGatewayUplinkStorage()
            payerStorage.addKaspaHandoffGateway(rec1.txId, gatewayPeerId)
            val payerGw = GatewayService(payerStorage) { clock }
            payerGw.isPeerVerifiedNearby = { it == gatewayPeerId }
            var witnessCallbackCalls = 0
            payerGw.onKaspaHandoffWitnessReceipts = { _, txId, receipts ->
                witnessCallbackCalls++
                engine.verifyAndRecordRelayReceipts(txId, receipts, policy)
            }

            val v1Ack = KaspaHandoffPacket.Result(rec1.txId, accepted = true, detail = null).encode()!!
            assertTrue(payerGw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_RESULT, v1Ack, gatewayPeerId, true))
            assertEquals(0, witnessCallbackCalls)
            assertFalse(db.getPaymentByTxId(rec1.txId)!!.isRelayVerified)
            assertEquals(PaymentStatus.SIGNED_OFFLINE, db.getPaymentByTxId(rec1.txId)!!.status)

            val valid1 = signWitnessReceipt(witnessPriv, rec1.txId, recipientAddr, rec1.amountSompi)
            val badReceipts = listOf(
                valid1.copy(sig = "ff".repeat(64)),
                signWitnessReceipt(unpinnedPriv, rec1.txId, recipientAddr, rec1.amountSompi),
                signWitnessReceipt(witnessPriv, rec1.txId, recipientAddr, rec1.amountSompi - 1L),
                signWitnessReceipt(witnessPriv, rec1.txId, payerWallet.address, rec1.amountSompi),
                signWitnessReceipt(witnessPriv, "ee".repeat(32), recipientAddr, rec1.amountSompi)
            )
            for (bad in badReceipts) {
                val ackBytes = KaspaHandoffPacket.Result(
                    txId = rec1.txId,
                    accepted = true,
                    witnessReceiptsJson = KaspaWitnessReceiptCodec.encodeReceiptsTagJson(listOf(bad))
                ).encode()!!
                assertTrue(payerGw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_RESULT, ackBytes, gatewayPeerId, true))
                assertFalse(db.getPaymentByTxId(rec1.txId)!!.isRelayVerified)
            }

            val changeReceipt1 = signWitnessReceipt(witnessPriv, rec1.txId, payerWallet.address, rec1.changeUtxo!!.utxoEntry.amount)
            val validAck = KaspaHandoffPacket.Result(
                txId = rec1.txId,
                accepted = true,
                witnessReceiptsJson = KaspaWitnessReceiptCodec.encodeReceiptsTagJson(listOf(valid1, changeReceipt1))
            ).encode()!!
            assertTrue(payerGw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_RESULT, validAck, gatewayPeerId, true))
            val afterRelay = db.getPaymentByTxId(rec1.txId)!!
            assertTrue(afterRelay.isRelayVerified)
            assertNotNull(afterRelay.relayVerifiedAtMs)
            assertFalse(afterRelay.relayRefuted)
            assertEquals(PaymentStatus.SIGNED_OFFLINE, afterRelay.status)
            assertEquals(heldBefore, db.getActiveHeldKeys(clock))
            assertEquals(pendingChangeBefore.map { it.outpoint }, db.getPendingChange(payerWallet.address, clock).map { it.outpoint })
            assertTrue(engine.pendingOfflineHandoffs(KaspaHandoffPacket.MAX_RAW_TX_BYTES).none { it.txId == rec1.txId })

            online = true
            confirmedTxId = rec1.txId
            engine.refresh(forceFeeFetch = false).getOrThrow()
            val afterDirect = db.getPaymentByTxId(rec1.txId)!!
            assertEquals(PaymentStatus.CONFIRMED, afterDirect.status)
            assertFalse(afterDirect.isRelayVerified)
            assertNull(afterDirect.relayVerifiedAtMs)
            assertFalse(afterDirect.relayRefuted)

            online = false
            val out2 = engine.sendPayment(recipientAddr, 110_000_000L, feeRateOverride = 100L)
            assertTrue(out2 is SendOutcome.QueuedOffline)
            val rec2 = (out2 as SendOutcome.QueuedOffline).record
            engine.markPaymentHandedOff(rec2.txId, clock)
            val valid2 = signWitnessReceipt(witnessPriv, rec2.txId, recipientAddr, rec2.amountSompi)
            assertTrue(engine.verifyAndRecordRelayReceipts(rec2.txId, listOf(valid2), policy))
            assertTrue(db.getPaymentByTxId(rec2.txId)!!.isRelayVerified)

            online = true
            postThrowsTimeout = true
            txLookupMode = "not_found"
            engine.refresh(forceFeeFetch = false).getOrThrow()
            val afterFirst404 = db.getPaymentByTxId(rec2.txId)!!
            assertEquals(PaymentStatus.OUTCOME_UNKNOWN, afterFirst404.status)
            assertTrue(afterFirst404.isRelayVerified)

            clock += 10_000L
            txLookupMode = "io_error"
            engine.refresh(forceFeeFetch = false).getOrThrow()
            assertTrue(db.getPaymentByTxId(rec2.txId)!!.isRelayVerified)

            clock += KaspaWalletEngine.RELAY_REFUTATION_NOT_FOUND_TTL_MS
            txLookupMode = "not_found"
            engine.refresh(forceFeeFetch = false).getOrThrow()
            val afterRefute = db.getPaymentByTxId(rec2.txId)!!
            assertFalse(afterRefute.isRelayVerified)
            assertNull(afterRefute.relayVerifiedAtMs)
            assertTrue(afterRefute.relayRefuted)

            assertFalse(engine.verifyAndRecordRelayReceipts(rec2.txId, listOf(valid2), policy))
            assertFalse(db.getPaymentByTxId(rec2.txId)!!.isRelayVerified)

            online = false
            val out3 = engine.sendPayment(recipientAddr, 105_000_000L, feeRateOverride = 100L)
            assertTrue(out3 is SendOutcome.QueuedOffline)
            val rec3 = (out3 as SendOutcome.QueuedOffline).record
            val valid3 = signWitnessReceipt(witnessPriv, rec3.txId, recipientAddr, rec3.amountSompi)
            assertTrue(engine.verifyAndRecordRelayReceipts(rec3.txId, listOf(valid3), policy))
            assertFalse(engine.verifyAndRecordRelayReceipts(rec3.txId, listOf(valid3), policy))
            assertTrue(payerWallet.privateKey.any { it != 0.toByte() })
        }

    @Test
    fun `gateway setEnabled false mid-witness does not cache null receipts and 0xB7 receipt callback is rate-limited`() =
        runBlocking {
            val witnessPriv = "68".repeat(32).hexToByteArray()
            val tx = buildSignedTx(utxoHex = "c8".repeat(32), amountSompi = 125_000_000L)
            val txId = KaspaTransactionId.compute(tx).lowercase()
            val receipt = signWitnessReceipt(witnessPriv, txId, recipientAddr, 125_000_000L)

            val witnessStarted = CompletableDeferred<Unit>()
            val allowWitnessFinish = CompletableDeferred<Unit>()
            val witnessFirstExited = CompletableDeferred<Unit>()
            val witnessCalls = AtomicInteger(0)

            var nowMs = 90_000_000L
            val storage = InMemoryGatewayUplinkStorage()
            storage.addKaspaHandoffGateway(txId, gatewayPeerId)
            val gw = GatewayService(storage) { nowMs }
            gw.kaspaOnline = { true }
            gw.isPeerVerifiedNearby = { it == payerPeerId || it == gatewayPeerId }
            gw.submitKaspaTransaction = { PostTransactionResponse(txId) }
            gw.fetchKaspaWitnessReceipts = { _, _ ->
                if (witnessCalls.incrementAndGet() == 1) {
                    try {
                        witnessStarted.complete(Unit)
                        allowWitnessFinish.await()
                    } finally {
                        witnessFirstExited.complete(Unit)
                    }
                }
                listOf(receipt)
            }
            val sentResults = Collections.synchronizedList(mutableListOf<KaspaHandoffPacket.Result>())
            gw.wireKaspaSend { _, _, bytes ->
                KaspaHandoffPacket.decodeResult(bytes)?.let { sentResults += it }
                true
            }

            val handoffBytes = KaspaHandoffPacket.Handoff(txId, Gson().toJson(tx).toByteArray()).encode()!!
            assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, handoffBytes, payerPeerId, true))
            witnessStarted.await()

            gw.setEnabled(false)
            allowWitnessFinish.complete(Unit)
            witnessFirstExited.await()
            gw.awaitPendingKaspaSubmits()
            assertTrue(sentResults.isEmpty())

            gw.setEnabled(true)
            assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, handoffBytes, payerPeerId, true))
            gw.awaitPendingKaspaSubmits()
            assertEquals(1, sentResults.size)
            assertEquals(KaspaHandoffPacket.VERSION_V2, sentResults.single().version)
            assertNotNull(sentResults.single().witnessReceiptsJson)

            val callbackCount = AtomicInteger(0)
            gw.onKaspaHandoffWitnessReceipts = { _, _, _ -> callbackCount.incrementAndGet() }
            val v2Ack = KaspaHandoffPacket.Result(
                txId = txId,
                accepted = true,
                witnessReceiptsJson = KaspaWitnessReceiptCodec.encodeReceiptsTagJson(listOf(receipt))
            ).encode()!!
            repeat(GatewayService.Limits.KASPA_HANDOFFS_PER_MIN_PER_DEPOSITOR + 5) {
                assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_RESULT, v2Ack, gatewayPeerId, true))
            }
            assertEquals(GatewayService.Limits.KASPA_HANDOFFS_PER_MIN_PER_DEPOSITOR, callbackCount.get())
        }

    @Test
    fun `gateway treats HTTP 403 as retryable rather than terminal clean rejection`() = runBlocking {
        val tx = buildSignedTx(utxoHex = "c9".repeat(32), amountSompi = 125_000_000L)
        val txId = KaspaTransactionId.compute(tx).lowercase()
        var nowMs = 95_000_000L
        val gw = GatewayService(InMemoryGatewayUplinkStorage()) { nowMs }
        gw.kaspaOnline = { true }
        gw.isPeerVerifiedNearby = { it == payerPeerId }
        val attempts = AtomicInteger(0)
        gw.submitKaspaTransaction = {
            if (attempts.incrementAndGet() == 1) {
                throw KaspaHttpException(403, "Cloudflare WAF block")
            }
            PostTransactionResponse(txId)
        }
        val sentResults = Collections.synchronizedList(mutableListOf<KaspaHandoffPacket.Result>())
        gw.wireKaspaSend { _, _, bytes ->
            KaspaHandoffPacket.decodeResult(bytes)?.let { sentResults += it }
            true
        }

        val handoffBytes = KaspaHandoffPacket.Handoff(txId, Gson().toJson(tx).toByteArray()).encode()!!
        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, handoffBytes, payerPeerId, true))
        gw.awaitPendingKaspaSubmits()
        assertEquals(1, sentResults.size)
        assertFalse(sentResults[0].accepted)

        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, handoffBytes, payerPeerId, true))
        gw.awaitPendingKaspaSubmits()
        assertEquals(2, attempts.get())
        assertEquals(2, sentResults.size)
        assertTrue(sentResults[1].accepted)
    }
}
