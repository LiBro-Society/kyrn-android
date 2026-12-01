package com.bitchat.android.gateway

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.kaspa.KaspaApi
import com.bitchat.android.kaspa.KaspaDatabase
import com.bitchat.android.kaspa.KaspaHttpException
import com.bitchat.android.kaspa.KaspaPaymentLedger
import com.bitchat.android.kaspa.KaspaPaymentLifecycle
import com.bitchat.android.kaspa.KaspaWalletEngine
import com.bitchat.android.kaspa.KaspaWitnessClient
import com.bitchat.android.kaspa.KaspaWitnessEndpoint
import com.bitchat.android.kaspa.KaspaWitnessPolicy
import com.bitchat.android.kaspa.KaspaWitnessReceipt
import com.bitchat.android.kaspa.KaspaWitnessReceiptCodec
import com.bitchat.android.kaspa.OkHttpKaspaApiClient
import com.bitchat.android.kaspa.PaymentEndReason
import com.bitchat.android.kaspa.PaymentStatus
import com.bitchat.android.kaspa.SendOutcome
import com.bitchat.android.kaspa.WitnessFetchResult
import com.bitchat.android.kaspa.core.BalanceResponse
import com.bitchat.android.kaspa.core.FeeBucket
import com.bitchat.android.kaspa.core.FeeEstimateResponse
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaTransactionId
import com.bitchat.android.kaspa.core.KaspaTransactionSigner
import com.bitchat.android.kaspa.core.KaspaWalletKey
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.PostTransactionResponse
import com.bitchat.android.kaspa.core.RawInput
import com.bitchat.android.kaspa.core.RawOutputWithVersion
import com.bitchat.android.kaspa.core.RawTransaction
import com.bitchat.android.kaspa.core.Schnorr
import com.bitchat.android.kaspa.core.ScriptPublicKey
import com.bitchat.android.kaspa.core.ScriptPublicKeyWithVersion
import com.bitchat.android.kaspa.core.TransactionAcceptanceResponse
import com.bitchat.android.kaspa.core.TransactionResponse
import com.bitchat.android.kaspa.core.TransactionsCountResponse
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import com.bitchat.android.model.LocalGatewayState
import com.bitchat.android.model.PeerCapabilities
import com.bitchat.android.nostr.hexToByteArray
import com.bitchat.android.nostr.toHexString
import com.bitchat.android.protocol.KaspaHandoffPacket
import com.bitchat.android.protocol.MessageType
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GatewayKaspaHandoffTest {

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
                    trackConnectionAdvisor = false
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
                    trackConnectionAdvisor = false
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

                // Initial online refresh caches coin
                server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body(Gson().toJson(listOf(coin))).build())
                server.enqueue(
                    MockResponse.Builder().code(200).addHeader("Connection", "close").body(
                        """{"transaction_id":"${coin.outpoint.transactionId}","inputs":[],"outputs":[{"amount":${coin.utxoEntry.amount},"script_public_key":"$spk","script_public_key_address":"${payerWallet.address}","index":0,"script_public_key_type":"pubkey"}],"is_accepted":true}"""
                    ).build()
                )
                server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"priorityBucket":{"feerate":100.0,"estimatedSeconds":1},"normalBuckets":[{"feerate":100.0,"estimatedSeconds":2}],"lowBuckets":[]}""").build())
                server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"total":0}""").build())
                payerEngine.refresh().getOrThrow()

                // Queue offline payment while shut off from network
                offline = true
                // OfflineClient uses cached UTXO when getUtxos throws IOException: force offline send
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
                payerGateway.sendKaspaPacketToPeer = { peerId, type, bytes ->
                    assertEquals(gatewayPeerId, peerId)
                    // Requirement: markHandedOff must already be committed BEFORE packet is sent.
                    markSetBeforeSend = db.getPaymentByTxId(queued.txId)?.handedOffAtMs != null
                    sentToGateway += type to bytes
                    true
                }
                payerGateway.isPeerVerifiedNearby = { it == gatewayPeerId }
                payerGateway.triggerKaspaEarlyPoll = { txId -> earlyPolledTxIds += txId }

                // Step 1: offline payer hands signed tx to verified nearby gateway
                assertEquals(1, payerGateway.handoffPendingKaspaPayments())
                assertTrue("markHandedOff must be persisted BEFORE sending to gateway", markSetBeforeSend)
                assertEquals(1, sentToGateway.size)
                assertEquals(MessageType.KASPA_PAYMENT_HANDOFF, sentToGateway.single().first)

                // Card shows "Sent offline", rawTxJson still preserved, handedOffAtMs set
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

                // Second sweep while still offline does not re-send already handed-off payment
                assertEquals(0, payerGateway.handoffPendingKaspaPayments())

                // Step 2: online gateway verifies depositor + txid, submits via OkHttp REST API, stores nothing!
                onlineGateway.setEnabled(true)
                onlineGateway.kaspaOnline = { true }
                onlineGateway.isPeerVerifiedNearby = { it == payerPeerId }
                onlineGateway.submitKaspaTransaction = { rawTx -> gatewayRestClient.postTransaction(rawTx) }
                onlineGateway.sendKaspaPacketToPeer = { peerId, type, bytes ->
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

                // Gateway stores zero transactions after submit
                assertTrue(onlineGatewayStorage.listUplinks().isEmpty())
                assertTrue(onlineGateway.queuedUplinksSnapshot().isEmpty())
                assertTrue(GatewayDatabase.getInstance(app).listUplinks().isEmpty())
                assertEquals(1, sentBackToPayer.size)
                assertEquals(MessageType.KASPA_PAYMENT_RESULT, sentBackToPayer.single().first)
                val decodedResult = KaspaHandoffPacket.decodeResult(sentBackToPayer.single().second)!!
                assertEquals(queued.txId, decodedResult.txId)
                assertTrue(decodedResult.accepted)

                // Step 3: Even a rejected answer (accepted=false) from gateway NEVER alters payment state;
                // it only triggers an earlier poll hook!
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

                // Step 4: Payer comes back online and submits the same transaction itself.
                // Mock node returns 400 "was already accepted" on POST, then acceptance check succeeds -> NOT Failed!
                offline = false
                server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("[]").build()) // refresh getUtxos
                server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"priorityBucket":{"feerate":100.0,"estimatedSeconds":1},"normalBuckets":[{"feerate":100.0,"estimatedSeconds":2}],"lowBuckets":[]}""").build())
                server.enqueue(MockResponse.Builder().code(404).addHeader("Connection", "close").build()) // isKnownViaRest in flush -> 404 so POST runs
                server.enqueue(MockResponse.Builder().code(400).addHeader("Connection", "close").body("""{"error":"transaction ${queued.txId} was already accepted"}""").build())
                server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"is_accepted":true}""").build()) // checkSinglePaymentAcceptanceLocked
                server.enqueue(MockResponse.Builder().code(200).addHeader("Connection", "close").body("""{"transaction_id":"${queued.txId}","inputs":[],"outputs":[],"block_time":null,"payload":null,"is_accepted":true}""").build()) // pollActivePayments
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
            val offlineApi = object : com.bitchat.android.kaspa.KaspaApi {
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
            gw.sendKaspaPacketToPeer = { _, _, _ -> false } // simulate radio drop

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
                com.bitchat.android.kaspa.core.PostTransactionResponse(KaspaTransactionId.compute(tx))
            }
            val results = Collections.synchronizedList(mutableListOf<KaspaHandoffPacket.Result>())
            gw.sendKaspaPacketToPeer = { _, _, bytes ->
                KaspaHandoffPacket.decodeResult(bytes)?.let { results += it }
                true
            }

            val signed = buildSignedTx()
            val validTxId = KaspaTransactionId.compute(signed).lowercase()
            val gson = Gson()
            val validPayload = KaspaHandoffPacket.Handoff(validTxId, gson.toJson(signed).toByteArray()).encode()!!

            // 1. Gateway off -> rejected
            gw.setEnabled(false)
            assertFalse(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, validPayload, payerPeerId, directedToUs = true))
            gw.setEnabled(true)

            // 2. Non-verified nearby peer (stock/unverified) -> rejected
            assertFalse(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, validPayload, stockPeerId, directedToUs = true))

            // 3. Not directed to us (broadcast / other peer) -> rejected
            assertFalse(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, validPayload, payerPeerId, directedToUs = false))

            // 4. Mismatched txId -> fails closed
            val wrongIdPayload = KaspaHandoffPacket.Handoff("ee".repeat(32), gson.toJson(signed).toByteArray()).encode()!!
            assertFalse(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, wrongIdPayload, payerPeerId, directedToUs = true))

            // 5. Unsigned transaction -> fails closed
            val unsignedTx = signed.copy(inputs = signed.inputs.map { it.copy(signatureScript = "") })
            val unsignedTxId = KaspaTransactionId.compute(unsignedTx).lowercase()
            val unsignedPayload = KaspaHandoffPacket.Handoff(unsignedTxId, gson.toJson(unsignedTx).toByteArray()).encode()!!
            assertFalse(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, unsignedPayload, payerPeerId, directedToUs = true))

            // 6. Oversize payload (>32 KiB) -> decode returns null -> rejected
            val oversized = KaspaHandoffPacket.Handoff(validTxId, ByteArray(32 * 1024 + 1) { 'x'.code.toByte() })
            assertNull(oversized.encode())

            // 7. Rate limit: 10 distinct valid handoffs per minute allowed, 11th rejected
            // Advance past the 60s window used by invalid attempts above (rate-limited before parse).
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

            // Duplicate submission of already-submitted tx does not invoke submitKaspaTransaction again
            assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, firstTxs[0], payerPeerId, directedToUs = true))
            gw.awaitPendingKaspaSubmits()
            assertEquals(10, submitCount.get())
        }

    @Test
    fun `stock peer without ACCOUNT_GATEWAY capability is never selected and never receives 0xB6`() {
        assertFalse(
            GatewayService.isEligibleGatewayPeer(
                capabilities = PeerCapabilities.LOCAL_SUPPORTED,
                boundNostrPubkeyHex = "aa".repeat(32),
                isVerifiedNearby = true
            )
        )
        assertTrue(
            GatewayService.isEligibleGatewayPeer(
                capabilities = PeerCapabilities.currentLocal(),
                boundNostrPubkeyHex = "aa".repeat(32),
                isVerifiedNearby = true
            )
        )

        val gw = GatewayService(InMemoryGatewayUplinkStorage()) { 1_000_000L }
        val signed = buildSignedTx()
        val txId = KaspaTransactionId.compute(signed).lowercase()
        var marked = false
        var sentCount = 0

        gw.kaspaOnline = { false }
        gw.availableGatewayPeers = { emptyList() } // filtered by BluetoothMeshService via isEligibleGatewayPeer
        gw.pendingKaspaPayments = { listOf(GatewayService.KaspaHandoffCandidate(txId, Gson().toJson(signed))) }
        gw.markKaspaPaymentHandedOff = { _, _ -> marked = true; true }
        gw.sendKaspaPacketToPeer = { _, _, _ -> sentCount++; true }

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
        gw.sendKaspaPacketToPeer = { _, _, bytes ->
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
                val offlineApi = object : com.bitchat.android.kaspa.KaspaApi {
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
                gw.sendKaspaPacketToPeer = { peerId, _, _ ->
                    if (peerId == gatewayPeerId) {
                        false
                    } else {
                        deliveredPeers += peerId
                        true
                    }
                }

                // Attempt 1 to gatewayPeerId drops on transport -> returns 0, marks handedOffAtMs, does not start 5m tx cooldown.
                assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = gatewayPeerId))
                assertEquals(10_000_000L, db.getPaymentByTxId(queued.txId)!!.handedOffAtMs)
                assertEquals(listOf(queued.txId), engine.pendingOfflineHandoffs(KaspaHandoffPacket.MAX_RAW_TX_BYTES).map { it.txId })

                // Immediately switching to gateway2 succeeds without waiting 5 minutes.
                clock += 1_000L
                assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = gateway2))
                assertEquals(listOf(gateway2), deliveredPeers)
                assertEquals(10_000_000L, db.getPaymentByTxId(queued.txId)!!.handedOffAtMs)

                // Even with gateway3 available 2 minutes later, 5m per-tx cooldown prevents double-handoff.
                currentPeers = listOf(gateway3)
                clock += 2 * 60_000L
                assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = gateway3))
                assertEquals(listOf(gateway2), deliveredPeers)

                // After 5m from the successful handoff, gateway3 receives retry and original handedOffAtMs stays unchanged.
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
                com.bitchat.android.kaspa.core.PostTransactionResponse(id)
            }
            val sentResults = Collections.synchronizedList(mutableListOf<KaspaHandoffPacket.Result>())
            gw.sendKaspaPacketToPeer = { _, _, bytes ->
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

            // Orphan rejection must NOT mark orphanId finished, so re-handoff submits again and succeeds.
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
                val offlineApi = object : com.bitchat.android.kaspa.KaspaApi {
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
                gw.sendKaspaPacketToPeer = { _, _, _ -> sentCount.incrementAndGet(); true }

                // Case 1: wallet unloaded (markPaymentHandedOff returns null) -> must not send 0xB6
                activeWallet = null
                gw.pendingKaspaPayments = { listOf(GatewayService.KaspaHandoffCandidate(queued.txId, rawTxJson)) }
                gw.markKaspaPaymentHandedOff = { txId, atMs ->
                    val updated = engine.markPaymentHandedOff(txId, atMs)
                    updated != null && updated.status == PaymentStatus.SIGNED_OFFLINE && updated.handedOffAtMs != null
                }
                assertEquals(0, gw.handoffPendingKaspaPayments())
                assertEquals(0, sentCount.get())
                assertNull(db.getPaymentByTxId(queued.txId)!!.handedOffAtMs)

                // Case 2: row concurrently transitioned to FAILED / CLEAN_REJECT after pendingKaspaPayments() read it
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

            // 1. Invalid-txId flood consumes rate-limit tokens BEFORE parse/hash.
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

            // 2. Per-depositor cap (5 queued), total cap (20 queued), and global concurrency cap (4).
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
                com.bitchat.android.kaspa.core.PostTransactionResponse(KaspaTransactionId.compute(tx))
            }
            gw.sendKaspaPacketToPeer = { _, _, _ -> true }

            fun makeHandoff(seedByte: Int, amount: Long): ByteArray {
                val tx = buildSignedTx(utxoHex = "%02x".format(seedByte).repeat(32), amountSompi = amount)
                return KaspaHandoffPacket.Handoff(
                    KaspaTransactionId.compute(tx).lowercase(),
                    gson.toJson(tx).toByteArray()
                ).encode()!!
            }

            // First item for peer0 starts executing on worker (popped from queue), leaving queue at 0.
            val peer0 = "10".repeat(8)
            assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, makeHandoff(1, 50_000_001L), peer0, directedToUs = true))
            firstStarted.await()

            // Next 5 items fill peer0's queue to MAX_QUEUED_KASPA_PER_DEPOSITOR (5); 6th queued item is rejected.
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

            // Fill remaining total queue capacity across more peers until MAX_QUEUED_KASPA_TOTAL (20) is hit.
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

            // Wait briefly for workers to reach the concurrency limit, then verify cap.
            delay(50L)
            assertTrue(
                "Concurrent outbound Kaspa submits must not exceed ${GatewayService.Limits.MAX_CONCURRENT_KASPA_SUBMITS} (was ${maxConcurrent.get()})",
                maxConcurrent.get() <= GatewayService.Limits.MAX_CONCURRENT_KASPA_SUBMITS
            )

            // Unblock all submits and drain cleanly.
            gate.complete(Unit)
            gw.awaitPendingKaspaSubmits()
        }

    @Test
    fun `offline peer omits ACCOUNT_GATEWAY capability and gateway offline result deprioritizes peer`() {
        val prevEnabled = LocalGatewayState.enabled
        val prevProvider = LocalGatewayState.isOnlineProvider
        try {
            LocalGatewayState.enabled = true
            LocalGatewayState.isOnlineProvider = { false }
            assertFalse(
                "Offline phone must not advertise ACCOUNT_GATEWAY",
                PeerCapabilities.currentLocal().contains(PeerCapabilities.ACCOUNT_GATEWAY)
            )
            LocalGatewayState.isOnlineProvider = { true }
            assertTrue(
                "Online phone with gateway enabled must advertise ACCOUNT_GATEWAY",
                PeerCapabilities.currentLocal().contains(PeerCapabilities.ACCOUNT_GATEWAY)
            )
        } finally {
            LocalGatewayState.enabled = prevEnabled
            LocalGatewayState.isOnlineProvider = prevProvider
        }

        var now = 70_000_000L
        val offlinePeer = "b1".repeat(8)
        val onlinePeer = "b2".repeat(8)
        val gw = GatewayService(InMemoryGatewayUplinkStorage()) { now }
        gw.isPeerVerifiedNearby = { it == offlinePeer || it == onlinePeer }
        gw.availableGatewayPeers = { listOf(offlinePeer, onlinePeer) }

        // Even if offlinePeer previously had a fresh ack, a "gateway offline" 0xB7 deprioritizes it.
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
        gw.sendKaspaPacketToPeer = { peerId, _, _ ->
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
        val base = com.bitchat.android.kaspa.PaymentRecord(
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
        gw.sendKaspaPacketToPeer = { _, _, _ ->
            sentCount++
            true
        }

        // First call throws during mark -> must not throw out, must not send, and must roll back reservation
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        assertEquals(0, sentCount)

        // Immediate retry once DB recovers succeeds without waiting for cooldown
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
        gw.sendKaspaPacketToPeer = { peerId, _, _ ->
            if (peerId == failPeer) {
                false
            } else {
                delivered += peerId
                true
            }
        }

        // Failed send to peerA does not consume one of the 2 distinct gateway slots
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        failPeer = null

        // Gateway #1 (peerB) succeeds
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerB))
        assertEquals(listOf(peerB), delivered)

        // Advance past 5m cooldown: Gateway #2 (peerC) succeeds
        now += GatewayService.Limits.KASPA_TX_HANDOFF_COOLDOWN_MS + 1_000L
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerC))
        assertEquals(listOf(peerB, peerC), delivered)

        // Advance past 5m cooldown: 3rd distinct gateway (peerD) is blocked by the 2-gateway cap
        now += GatewayService.Limits.KASPA_TX_HANDOFF_COOLDOWN_MS + 1_000L
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerD))
        assertEquals(listOf(peerB, peerC), delivered)

        // Retrying one of the already-used 2 gateways (peerB) after cooldown still works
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
            sendKaspaPacketToPeer = { peerId, _, _ ->
                delivered += peerId
                true
            }
        }

        val gw1 = makeService()
        assertEquals(1, gw1.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        now += GatewayService.Limits.KASPA_TX_HANDOFF_COOLDOWN_MS + 1_000L
        assertEquals(1, gw1.handoffPendingKaspaPayments(preferredGatewayPeerId = peerB))
        // Disabling gateway mode for third-party traffic must NOT clear our own payment cap
        gw1.setEnabled(false)

        // Simulate app restart with fresh GatewayService over the same persistent storage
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
        gw.sendKaspaPacketToPeer = { _, _, payload ->
            call++
            if (call == 1) throw RuntimeException("ble write error")
            val decoded = KaspaHandoffPacket.decodeHandoff(payload)!!
            deliveredTxIds += decoded.txId
            true
        }

        // First payment throws, second payment still sends in the same pass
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
        gw.sendKaspaPacketToPeer = { peerId, _, _ -> delivered += peerId; true }

        // Only unready peer present -> must NOT call markKaspaPaymentHandedOff or send.
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = unreadyPeer))
        assertEquals(0, markCalls)
        assertTrue(delivered.isEmpty())

        // Once a ready peer is present alongside the unready one, it skips unreadyPeer and sends to readyPeer.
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
        // Pre-populate 2 gateways so the 2-gateway cap is already reached.
        delegate.addKaspaHandoffGateway(txId, peerA)
        delegate.addKaspaHandoffGateway(txId, peerB)

        var markCalls = 0
        val delivered = mutableListOf<String>()
        gw.kaspaOnline = { false }
        gw.availableGatewayPeers = { listOf(peerC) }
        gw.pendingKaspaPayments = { listOf(GatewayService.KaspaHandoffCandidate(txId, Gson().toJson(tx))) }
        gw.markKaspaPaymentHandedOff = { _, _ -> markCalls++; true }
        gw.sendKaspaPacketToPeer = { peerId, _, _ -> delivered += peerId; true }

        // 1. Read failure must fail closed — must NOT treat seenGateways as empty and send to 3rd peerC.
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerC))
        assertEquals(0, markCalls)
        assertTrue(delivered.isEmpty())
        assertEquals(setOf(peerA, peerB), delegate.getKaspaHandoffGateways(txId))

        // 2. Panic wipe during an in-flight failed handoff must NOT re-insert pre-panic cooldowns.
        failReads = false
        val tx2 = buildSignedTx(utxoHex = "55".repeat(32), amountSompi = 50_000_000L)
        val txId2 = KaspaTransactionId.compute(tx2).lowercase()
        gw.availableGatewayPeers = { listOf(peerA) }
        gw.pendingKaspaPayments = { listOf(GatewayService.KaspaHandoffCandidate(txId2, Gson().toJson(tx2))) }
        // First handoff succeeds at t = 3_000_000L so prevTxHandoff is non-null.
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        // Advance past cooldown and start a second handoff where wipeForPanic runs before send returns false.
        now += GatewayService.Limits.KASPA_TX_HANDOFF_COOLDOWN_MS + 1_000L
        gw.sendKaspaPacketToPeer = { _, _, _ ->
            gw.wipeForPanic(null)
            false
        }
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        // Immediately after wipeForPanic (without advancing clock), txId2 must NOT be blocked by restored pre-panic cooldown.
        gw.sendKaspaPacketToPeer = { peerId, _, _ -> delivered += peerId; true }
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
            com.bitchat.android.kaspa.core.PostTransactionResponse(id)
        }
        var resultCall = 0
        val sentResults = Collections.synchronizedList(mutableListOf<String>())
        gw.sendKaspaPacketToPeer = { _, _, bytes ->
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
        gw.sendKaspaPacketToPeer = { peerId, _, _ ->
            delivered += peerId
            true
        }

        // Initial handoff to peerA succeeds.
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        assertEquals(listOf(peerA), delivered)

        // Before 30s, same unacked gateway is still cooled down.
        now += GatewayService.Limits.SENDER_RETRY_COOLDOWN_MS - 1_000L
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))

        // At 30s with no 0xB7 ack, retrying the SAME gateway succeeds even while peerB & peerC are nearby,
        // both with preferredGatewayPeerId = null (periodic sweep) and preferredGatewayPeerId = peerA.
        now += 1_000L
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = null))
        assertEquals(listOf(peerA, peerA), delivered)

        now += GatewayService.Limits.SENDER_RETRY_COOLDOWN_MS
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        assertEquals(listOf(peerA, peerA, peerA), delivered)

        // Cross-gateway switch to peerB before 5m is still blocked.
        now += 5_000L
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerB))
        assertEquals(listOf(peerA, peerA, peerA), delivered)

        // Once peerA returns a 0xB7 result ack, peerA must hold the full 5m cooldown (no 30s retry).
        val ackPayload = KaspaHandoffPacket.Result(txId, accepted = true, detail = null).encode()!!
        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_RESULT, ackPayload, peerA, directedToUs = true))

        now += GatewayService.Limits.SENDER_RETRY_COOLDOWN_MS + 1_000L
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        assertEquals(listOf(peerA, peerA, peerA), delivered)

        // Past 5m cooldown from ack, switching to 2nd distinct gateway peerB succeeds.
        now += GatewayService.Limits.KASPA_TX_HANDOFF_COOLDOWN_MS
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerB))
        assertEquals(listOf(peerA, peerA, peerA, peerB), delivered)

        // Past 5m cooldown again, 3rd distinct gateway peerC is still blocked by the 2-gateway cap.
        now += GatewayService.Limits.KASPA_TX_HANDOFF_COOLDOWN_MS + 1_000L
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerC))
        assertEquals(listOf(peerA, peerA, peerA, peerB), delivered)

        // wipeForPanic clears ack, gateway set, and cooldowns cleanly.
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
        gw.sendKaspaPacketToPeer = { peerId, _, _ ->
            delivered += peerId
            true
        }

        // Unsolicited 0xB7 before any handoff attempt must NOT pre-poison peerA.
        val ackBytes = KaspaHandoffPacket.Result(txId, accepted = true, detail = null).encode()!!
        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_RESULT, ackBytes, peerA, directedToUs = true))

        // Cycle 1 initial send succeeds and remains unacked -> 30s retry still works.
        now += 1_000L
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        now += GatewayService.Limits.SENDER_RETRY_COOLDOWN_MS
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        assertEquals(listOf(peerA, peerA), delivered)

        // First valid 0xB7 for Cycle 1 acks the cycle at ackAt.
        val ackAt = now + 1_000L
        now = ackAt
        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_RESULT, ackBytes, peerA, directedToUs = true))

        // Duplicate 0xB7 2 minutes later must NOT extend the 5m cooldown window.
        now = ackAt + 2 * 60_000L
        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_RESULT, ackBytes, peerA, directedToUs = true))
        assertEquals(0, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))

        // At ackAt + 5m + 1s (only 3m after the duplicate), Cycle 2 starts cleanly.
        now = ackAt + GatewayService.Limits.KASPA_TX_HANDOFF_COOLDOWN_MS + 1_000L
        assertEquals(1, gw.handoffPendingKaspaPayments(preferredGatewayPeerId = peerA))
        assertEquals(listOf(peerA, peerA, peerA), delivered)

        // Cycle 2 has fresh unacked state, so a 30s retry works again until Cycle 2 is acked.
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
                com.bitchat.android.kaspa.core.PostTransactionResponse(id)
            } else {
                throw KaspaHttpException(400, """{"error":"invalid script"}""")
            }
        }
        val sentResults = Collections.synchronizedList(mutableListOf<KaspaHandoffPacket.Result>())
        gw.sendKaspaPacketToPeer = { _, _, bytes ->
            KaspaHandoffPacket.decodeResult(bytes)?.let { sentResults += it }
            true
        }

        val gson = Gson()
        val okBytes = KaspaHandoffPacket.Handoff(idOk, gson.toJson(txOk).toByteArray()).encode()!!
        val rejectBytes = KaspaHandoffPacket.Handoff(idReject, gson.toJson(txReject).toByteArray()).encode()!!

        // Initial submit succeeds and sends 0xB7(accepted=true); simulate lost 0xB7 by clearing list.
        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, okBytes, payerPeerId, directedToUs = true))
        gw.awaitPendingKaspaSubmits()
        assertEquals(1, submitCounts[idOk])
        assertEquals(1, sentResults.size)
        assertTrue(sentResults.single().accepted)
        sentResults.clear()

        // Retry of already-processed 0xB6 re-sends cached 0xB7 without calling submitKaspaTransaction again.
        assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, okBytes, payerPeerId, directedToUs = true))
        gw.awaitPendingKaspaSubmits()
        assertEquals(1, submitCounts[idOk])
        assertEquals(1, sentResults.size)
        assertEquals(idOk, sentResults.single().normTxId)
        assertTrue(sentResults.single().accepted)

        // Terminal 4xx rejection also caches outcome and re-sends cached 0xB7 without REST re-submit.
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
                    idAccepted -> com.bitchat.android.kaspa.core.PostTransactionResponse(id)
                    idDuplicate -> throw KaspaHttpException(400, """{"error":"transaction $id was already accepted"}""")
                    else -> throw KaspaHttpException(400, """{"error":"invalid signature"}""")
                }
            }
            gw.sendKaspaPacketToPeer = { _, _, _ -> true }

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

            // 2-output payment + change tx
            val twoOutTx = buildSignedTx(utxoHex = "a5".repeat(32), amountSompi = 120_000_000L)
            val twoOutTxId = KaspaTransactionId.compute(twoOutTx).lowercase()
            val changeAmount = 1_000_000_000L - 120_000_000L - 2_500L
            val targets2 = GatewayService.extractWitnessTargetOutputs(twoOutTx)
            assertEquals(2, targets2.size)
            assertEquals(recipientAddr.lowercase(), targets2[0].address)
            assertEquals(120_000_000L, targets2[0].amountSompi)
            assertEquals(payerWallet.address.lowercase(), targets2[1].address)
            assertEquals(changeAmount, targets2[1].amountSompi)

            // 1-output sweep tx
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

            // Timeout fallback: hung witness returns emptyList cleanly without hanging.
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

            // Full gateway flow: 2-output accepted -> 0xB7 v2 with receipts -> duplicate 0xB6 resends cached receipts;
            // duplicate-rejection accepted -> also fetches receipts; witness failure -> clean v1 fallback.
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
            gw.sendKaspaPacketToPeer = { _, type, bytes ->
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

            // Idempotent duplicate rejection still fetches and attaches witness receipt for 1-output tx.
            val oneRes = sentResults.first { it.normTxId == oneOutTxId }
            assertEquals(KaspaHandoffPacket.VERSION_V2, oneRes.version)
            assertTrue(oneRes.accepted)
            assertEquals(listOf(rOneRecipient), KaspaWitnessReceiptCodec.parseReceiptsTagJson(oneRes.witnessReceiptsJson!!))

            // Witness error falls back cleanly to v1 0xB7 without receipts.
            val fbRes = sentResults.first { it.normTxId == fallbackTxId }
            assertEquals(KaspaHandoffPacket.VERSION, fbRes.version)
            assertTrue(fbRes.accepted)
            assertNull(fbRes.witnessReceiptsJson)

            // Re-transmitted 0xB6 resends cached 0xB7 v2 receipts without re-fetching witness.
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
            var txLookupMode = "not_found" // "not_found" | "io_error" | "confirmed"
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

            // Queue payment #1 offline and mark handed off.
            val out1 = engine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L)
            assertTrue(out1 is SendOutcome.QueuedOffline)
            val rec1 = (out1 as SendOutcome.QueuedOffline).record
            engine.markPaymentHandedOff(rec1.txId, clock)
            val heldBefore = db.getActiveHeldKeys(clock)
            val pendingChangeBefore = db.getPendingChange(payerWallet.address, clock)

            // Wire offline sender GatewayService -> engine.verifyAndRecordRelayReceipts.
            val payerGw = GatewayService(InMemoryGatewayUplinkStorage()) { clock }
            payerGw.isPeerVerifiedNearby = { it == gatewayPeerId }
            var witnessCallbackCalls = 0
            payerGw.onKaspaHandoffWitnessReceipts = { _, txId, receipts ->
                witnessCallbackCalls++
                engine.verifyAndRecordRelayReceipts(txId, receipts, policy)
            }

            // 1) accepted = true with NO receipt -> fail closed (remains Sent offline).
            val v1Ack = KaspaHandoffPacket.Result(rec1.txId, accepted = true, detail = null).encode()!!
            assertTrue(payerGw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_RESULT, v1Ack, gatewayPeerId, true))
            assertEquals(0, witnessCallbackCalls)
            assertFalse(db.getPaymentByTxId(rec1.txId)!!.isRelayVerified)
            assertEquals(PaymentStatus.SIGNED_OFFLINE, db.getPaymentByTxId(rec1.txId)!!.status)

            // 2) Forged / unpinned / mismatched amount / wrong address receipts -> fail closed.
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

            // 3) Valid 0xB7 v2 carrying recipient + change receipts -> BIP-340 passes, persists relayVerifiedAtMs,
            //    never mutates PaymentStatus, UTXO holds, or pending change.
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

            // 4) Sender goes online -> direct Kaspa confirmation upgrades payment #1 cleanly to CONFIRMED.
            online = true
            confirmedTxId = rec1.txId
            engine.refresh(forceFeeFetch = false).getOrThrow()
            val afterDirect = db.getPaymentByTxId(rec1.txId)!!
            assertEquals(PaymentStatus.CONFIRMED, afterDirect.status)
            assertFalse(afterDirect.isRelayVerified)
            assertNull(afterDirect.relayVerifiedAtMs)
            assertFalse(afterDirect.relayRefuted)

            // 5) Payment #2: relay-verified offline, then goes online where Kaspa REST persistently 404s.
            online = false
            val out2 = engine.sendPayment(recipientAddr, 110_000_000L, feeRateOverride = 100L)
            assertTrue(out2 is SendOutcome.QueuedOffline)
            val rec2 = (out2 as SendOutcome.QueuedOffline).record
            engine.markPaymentHandedOff(rec2.txId, clock)
            val valid2 = signWitnessReceipt(witnessPriv, rec2.txId, recipientAddr, rec2.amountSompi)
            assertTrue(engine.verifyAndRecordRelayReceipts(rec2.txId, listOf(valid2), policy))
            assertTrue(db.getPaymentByTxId(rec2.txId)!!.isRelayVerified)

            // First online 404 + lost submit -> transitions to OUTCOME_UNKNOWN, stays relay-verified within 30s grace.
            online = true
            postThrowsTimeout = true
            txLookupMode = "not_found"
            engine.refresh(forceFeeFetch = false).getOrThrow()
            val afterFirst404 = db.getPaymentByTxId(rec2.txId)!!
            assertEquals(PaymentStatus.OUTCOME_UNKNOWN, afterFirst404.status)
            assertTrue(afterFirst404.isRelayVerified)

            // Transient IOException after 10s must NOT refute relay verification.
            clock += 10_000L
            txLookupMode = "io_error"
            engine.refresh(forceFeeFetch = false).getOrThrow()
            assertTrue(db.getPaymentByTxId(rec2.txId)!!.isRelayVerified)

            // Persistent genuine 404 after >= RELAY_REFUTATION_NOT_FOUND_TTL_MS revokes & latches relayRefuted.
            clock += KaspaWalletEngine.RELAY_REFUTATION_NOT_FOUND_TTL_MS
            txLookupMode = "not_found"
            engine.refresh(forceFeeFetch = false).getOrThrow()
            val afterRefute = db.getPaymentByTxId(rec2.txId)!!
            assertFalse(afterRefute.isRelayVerified)
            assertNull(afterRefute.relayVerifiedAtMs)
            assertTrue(afterRefute.relayRefuted)

            // Replay of the exact same valid BIP-340 receipt is permanently blocked by relayRefuted latch.
            assertFalse(engine.verifyAndRecordRelayReceipts(rec2.txId, listOf(valid2), policy))
            assertFalse(db.getPaymentByTxId(rec2.txId)!!.isRelayVerified)

            // Duplicate valid receipt on an already relay-verified payment short-circuits (returns false).
            online = false
            val out3 = engine.sendPayment(recipientAddr, 105_000_000L, feeRateOverride = 100L)
            assertTrue(out3 is SendOutcome.QueuedOffline)
            val rec3 = (out3 as SendOutcome.QueuedOffline).record
            val valid3 = signWitnessReceipt(witnessPriv, rec3.txId, recipientAddr, rec3.amountSompi)
            assertTrue(engine.verifyAndRecordRelayReceipts(rec3.txId, listOf(valid3), policy))
            assertFalse(engine.verifyAndRecordRelayReceipts(rec3.txId, listOf(valid3), policy))
            // Wallet private key must remain intact after address lookups.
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
            val gw = GatewayService(InMemoryGatewayUplinkStorage()) { nowMs }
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
            gw.sendKaspaPacketToPeer = { _, _, bytes ->
                KaspaHandoffPacket.decodeResult(bytes)?.let { sentResults += it }
                true
            }

            val handoffBytes = KaspaHandoffPacket.Handoff(txId, Gson().toJson(tx).toByteArray()).encode()!!
            assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, handoffBytes, payerPeerId, true))
            witnessStarted.await()

            // Disabling gateway mid-witness cancels job without caching a null-receipt entry.
            gw.setEnabled(false)
            allowWitnessFinish.complete(Unit)
            witnessFirstExited.await()
            gw.awaitPendingKaspaSubmits()
            assertTrue(sentResults.isEmpty())

            // Re-enabling and re-submitting 0xB6 runs witness fetch cleanly and attaches receipts.
            gw.setEnabled(true)
            assertTrue(gw.handleKaspaHandoff(MessageType.KASPA_PAYMENT_HANDOFF, handoffBytes, payerPeerId, true))
            gw.awaitPendingKaspaSubmits()
            assertEquals(1, sentResults.size)
            assertEquals(KaspaHandoffPacket.VERSION_V2, sentResults.single().version)
            assertNotNull(sentResults.single().witnessReceiptsJson)

            // Per-peer sliding-window rate limit caps incoming 0xB7 receipt callbacks.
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
}
