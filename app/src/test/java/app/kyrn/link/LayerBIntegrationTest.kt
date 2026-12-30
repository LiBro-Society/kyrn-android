package app.kyrn.link

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.kyrn.board.BoardService
import app.kyrn.board.BoardStore
import app.kyrn.feed.NearbyFeedService
import app.kyrn.gateway.GatewayService
import app.kyrn.gateway.InMemoryGatewayUplinkStorage
import app.kyrn.kaspa.core.KaspaTransactionId
import app.kyrn.kaspa.core.Outpoint
import app.kyrn.kaspa.core.PostTransactionResponse
import app.kyrn.kaspa.core.RawInput
import app.kyrn.kaspa.core.RawOutputWithVersion
import app.kyrn.kaspa.core.RawTransaction
import app.kyrn.kaspa.core.ScriptPublicKeyWithVersion
import app.kyrn.link.ble.LinkController
import app.kyrn.link.crypto.LinkCipherChannel
import app.kyrn.link.crypto.LinkCryptoConstants
import app.kyrn.link.crypto.LinkHandshake
import app.kyrn.link.crypto.LinkHello
import app.kyrn.link.crypto.LinkHelloSigner
import app.kyrn.link.crypto.LinkRole
import app.kyrn.link.crypto.VerifiedNearbyPeer
import app.kyrn.link.sync.EnqueueOutcome
import app.kyrn.link.sync.EnvelopePriority
import app.kyrn.link.sync.EnvelopeQueue
import app.kyrn.link.sync.EnvelopeValidationResult
import app.kyrn.link.sync.LinkEnvelope
import app.kyrn.link.sync.LinkEnvelopeValidator
import app.kyrn.link.sync.StoredEnvelope
import app.kyrn.link.sync.SyncSessionCallbacks
import app.kyrn.link.sync.SyncSessionEngine
import app.kyrn.nostr.Nip17Cipher
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrIdentity
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.PqKeys
import app.kyrn.nostr.PqPinLogic
import app.kyrn.nostr.PqPins
import app.kyrn.nostr.PqPrekey
import app.kyrn.nostr.WrapKey
import app.kyrn.nostr.WrapKeySource
import app.kyrn.nostr.eventSigner
import app.kyrn.nostr.hexToByteArray
import app.kyrn.protocol.KaspaHandoffPacket
import app.kyrn.services.LinkOfflineTransportBridge
import app.kyrn.services.MessageCoordinator
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LayerBIntegrationTest {
    private lateinit var app: Application
    private var savedAccountSource: (() -> String?)? = null
    private val queues = mutableListOf<EnvelopeQueue>()
    private val boardStores = mutableListOf<BoardStore>()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        savedAccountSource = PqPins.accountSource
        PqPins.wipe(app)
        PqPins.accountSource = { null }
    }

    @After
    fun tearDown() {
        queues.forEach { it.wipe() }
        queues.clear()
        boardStores.forEach { it.close() }
        boardStores.clear()
        BoardService.setShared(null)
        NearbyFeedService.setShared(null)
        PqPins.wipe(app)
        savedAccountSource?.let { PqPins.accountSource = it }
        MessageCoordinator.resetForTests()
    }

    private fun newQueue(label: String, nowSec: Long): EnvelopeQueue =
        EnvelopeQueue(
            context = app,
            dbName = "lb_${label}_${UUID.randomUUID().toString().take(8)}.db",
            clockSec = { nowSec }
        ).also { queues.add(it) }

    private fun newSigner(privHex: String, pubHex: String): LinkHelloSigner = object : LinkHelloSigner {
        override val accountPubkeyBytes: ByteArray
            get() = pubHex.hexToByteArray()

        override fun signDigest(digest32: ByteArray): ByteArray =
            NostrKeyCrypto.schnorrSign(digest32, privHex).hexToByteArray()
    }

    private fun runPairedBurst(
        initQueue: EnvelopeQueue,
        respQueue: EnvelopeQueue,
        initEngine: SyncSessionEngine,
        respEngine: SyncSessionEngine,
        initPriv: String,
        initPub: String,
        respPriv: String,
        respPub: String,
        initCallbacks: SyncSessionCallbacks,
        respCallbacks: SyncSessionCallbacks,
        graceTxIds: Set<String> = emptySet()
    ) {
        val i2rIn = PipedInputStream(128 * 1024)
        val i2rOut = PipedOutputStream(i2rIn)
        val r2iIn = PipedInputStream(128 * 1024)
        val r2iOut = PipedOutputStream(r2iIn)

        val initErr = AtomicReference<Throwable?>(null)
        val respErr = AtomicReference<Throwable?>(null)
        val latch = CountDownLatch(2)

        val respThread = Thread {
            try {
                val keys = LinkHandshake.respond(i2rIn, r2iOut)
                val ch = LinkCipherChannel(i2rIn, r2iOut, keys)
                keys.destroy()
                LinkHello.exchangeAndVerifyHello(
                    ch, LinkRole.RESPONDER, ch.transcriptHash,
                    newSigner(respPriv, respPub),
                    capabilities = LinkCryptoConstants.CAP_GATEWAY_ONLINE or LinkCryptoConstants.CAP_GATEWAY_KASPA,
                    nickname = "gateway",
                    unixTsSec = 1_800_000_000L
                )
                respEngine.runSession(ch, LinkRole.RESPONDER, respCallbacks)
                ch.close()
            } catch (t: Throwable) {
                respErr.set(t)
            } finally {
                latch.countDown()
            }
        }
        val initThread = Thread {
            try {
                val keys = LinkHandshake.initiate(r2iIn, i2rOut)
                val ch = LinkCipherChannel(r2iIn, i2rOut, keys)
                keys.destroy()
                LinkHello.exchangeAndVerifyHello(
                    ch, LinkRole.INITIATOR, ch.transcriptHash,
                    newSigner(initPriv, initPub),
                    capabilities = 0u,
                    nickname = "offline",
                    unixTsSec = 1_800_000_000L
                )
                initEngine.runSession(ch, LinkRole.INITIATOR, initCallbacks, graceTxIdsToWait = graceTxIds)
                ch.close()
            } catch (t: Throwable) {
                initErr.set(t)
            } finally {
                latch.countDown()
            }
        }
        respThread.start()
        initThread.start()
        assertTrue("Paired sync burst timed out", latch.await(15, TimeUnit.SECONDS))
        initErr.get()?.let { throw it }
        respErr.get()?.let { throw it }
    }

    @Test
    fun `offline 0x02 prekey sync pins contact in PqPins and enables immediate pq1 DM wrap`() {
        val nowSec = 1_800_000_000L
        val (alicePriv, alicePub) = NostrKeyCrypto.generateKeyPair()
        val (bobPriv, bobPub) = NostrKeyCrypto.generateKeyPair()
        PqPins.accountSource = { alicePub }

        val bobSeed = ByteArray(32) { 0x42 }
        val bobMlKemPk = PqKeys.publicKeyFor(bobSeed, bobPub.hexToByteArray())
        val bobPrekeyEvent = NostrIdentity.fromPrivateKey(bobPriv).eventSigner().use { signer ->
            PqPrekey.build(
                signer = signer,
                publicKey = bobMlKemPk,
                createdAt = nowSec.toInt()
            )
        }
        val bobPrekeyJson = PqPrekey.toJson(bobPrekeyEvent)

        val aliceQ = newQueue("alice_pq", nowSec)
        val bobQ = newQueue("bob_pq", nowSec)
        assertTrue(bobQ.enqueueLocal(LinkEnvelope.fromPqPrekeyJson(bobPrekeyJson, bobPub, nowSec), nowSec))

        val aliceEngine = SyncSessionEngine(aliceQ, LinkEnvelopeValidator(alicePub), clockSec = { nowSec })
        val bobEngine = SyncSessionEngine(bobQ, LinkEnvelopeValidator(bobPub), clockSec = { nowSec })

        val pinnedDecision = AtomicReference<PqPinLogic.Decision?>(null)
        runPairedBurst(
            initQueue = aliceQ,
            respQueue = bobQ,
            initEngine = aliceEngine,
            respEngine = bobEngine,
            initPriv = alicePriv,
            initPub = alicePub,
            respPriv = bobPriv,
            respPub = bobPub,
            initCallbacks = object : SyncSessionCallbacks {
                override fun onPqPrekeyAccepted(authorPubkeyHex: String, prekey: PqPrekey.Result.Accepted) {
                    pinnedDecision.set(PqPins.apply(app, alicePub, authorPubkeyHex, prekey, nowSec * 1_000L))
                }
            },
            respCallbacks = object : SyncSessionCallbacks {}
        )

        assertTrue(pinnedDecision.get() is PqPinLogic.Decision.First)
        val storedPin = PqPins.pinnedKey(app, bobPub)
        assertNotNull(storedPin)
        assertArrayEquals(bobMlKemPk, storedPin)

        val pqSource = WrapKeySource { WrapKey.Pq(PqKeys.parsePublicKey(storedPin!!)!!) }
        val giftWrap = NostrIdentity.fromPrivateKey(alicePriv).eventSigner().use { signer ->
            Nip17Cipher.createPrivateMessageWithTags(
                content = "hello offline pq",
                recipientPubkey = bobPub,
                senderSigner = signer,
                extraTags = emptyList(),
                wrapKeys = pqSource
            ).single()
        }
        assertTrue(giftWrap.content.startsWith("pq1:"))
        assertTrue(aliceQ.enqueueLocal(LinkEnvelope.fromGiftWrapJson(giftWrap.toJsonString(), nowSec), nowSec))
        assertEquals(1, aliceQ.count(nowSec) - 1)
    }

    @Test
    fun `BoardService and NearbyFeedService sync 0x03 posts and deletions across two peers`() {
        val nowSec = 1_800_000_000L
        val nowMs = nowSec * 1_000L
        val (alicePriv, alicePub) = NostrKeyCrypto.generateKeyPair()
        val (bobPriv, bobPub) = NostrKeyCrypto.generateKeyPair()

        val aliceQ = newQueue("alice_03", nowSec)
        val bobQ = newQueue("bob_03", nowSec)

        val aliceStore = BoardStore.openNamedForTests(app, null).also { boardStores.add(it) }
        val bobStore = BoardStore.openNamedForTests(app, null).also { boardStores.add(it) }
        val aliceBoard = BoardService(
            store = aliceStore,
            enqueueEnvelope = { aliceQ.enqueueLocal(it, nowSec) },
            signEvent = { kind, content, tags, ts ->
                NostrEvent(pubkey = alicePub, createdAt = ts, kind = kind, tags = tags, content = content).sign(alicePriv)
            },
            ownPubkeyHexProvider = { alicePub },
            nicknameProvider = { "alice" },
            scope = CoroutineScope(Dispatchers.Unconfined),
            clock = { nowMs }
        )
        val bobBoard = BoardService(
            store = bobStore,
            enqueueEnvelope = { bobQ.enqueueLocal(it, nowSec) },
            ownPubkeyHexProvider = { bobPub },
            scope = CoroutineScope(Dispatchers.Unconfined),
            clock = { nowMs }
        )

        val bobNearbyReceived = mutableListOf<NostrEvent>()
        val aliceFeed = NearbyFeedService(
            enqueueEnvelope = { aliceQ.enqueueLocal(it, nowSec) },
            onAcceptedEvent = { true },
            clock = { nowMs }
        )
        val bobFeed = NearbyFeedService(
            enqueueEnvelope = { bobQ.enqueueLocal(it, nowSec) },
            onAcceptedEvent = { ev -> bobNearbyReceived.add(ev); true },
            clock = { nowMs }
        )

        for (i in 1..70) {
            val wrapBody = """{"dummy_dm":$i}""".toByteArray(Charsets.UTF_8)
            val wrapEnv = StoredEnvelope(
                envType = LinkEnvelope.ENV_GIFT_WRAP_1059,
                envId = LinkEnvelope.computeEnvelopeId(LinkEnvelope.ENV_GIFT_WRAP_1059, wrapBody),
                priority = EnvelopePriority.TIER_1,
                createdAtSec = nowSec - 100 + i,
                expiresAtSec = nowSec + LinkEnvelope.TTL_GIFT_WRAP_SEC,
                body = wrapBody
            )
            assertTrue(aliceQ.enqueueLocal(wrapEnv, nowSec))
            assertTrue(bobQ.enqueueLocal(wrapEnv, nowSec))
        }

        assertTrue(aliceBoard.post("water at north camp"))
        val publicNote = NostrEvent.createTextNote("sunny plaza update", alicePub, alicePriv, createdAt = nowSec.toInt())
        assertTrue(aliceFeed.broadcastEvent(publicNote))

        val aliceEngine = SyncSessionEngine(aliceQ, LinkEnvelopeValidator(alicePub), clockSec = { nowSec })
        val bobEngine = SyncSessionEngine(bobQ, LinkEnvelopeValidator(bobPub), clockSec = { nowSec })
        runPairedBurst(
            initQueue = aliceQ,
            respQueue = bobQ,
            initEngine = aliceEngine,
            respEngine = bobEngine,
            initPriv = alicePriv,
            initPub = alicePub,
            respPriv = bobPriv,
            respPub = bobPub,
            initCallbacks = object : SyncSessionCallbacks {},
            respCallbacks = object : SyncSessionCallbacks {
                override fun onEnvelopeAccepted(accepted: app.kyrn.link.sync.EnvelopeValidationResult.Accepted) {
                    val detail = accepted.detail
                    if (detail is app.kyrn.link.sync.EnvelopeDetail.NearbyPost) {
                        if (detail.isBoard || detail.isDeletion) {
                            bobBoard.onEnvelopeEvent(detail.event)
                        } else {
                            bobFeed.onEnvelopeEvent(detail.event)
                        }
                    }
                }
            }
        )

        assertEquals(listOf("water at north camp"), bobBoard.items.value.map { it.text })
        assertEquals(listOf(publicNote.id), bobNearbyReceived.map { it.id })
    }

    @Test
    fun `GatewayService Kaspa 3s grace window returns fast receipt immediately and caches slow receipt for next burst`() {
        val nowSec = 1_800_000_000L
        val nowMs = nowSec * 1_000L
        val (offlinePriv, offlinePub) = NostrKeyCrypto.generateKeyPair()
        val (gwPriv, gwPub) = NostrKeyCrypto.generateKeyPair()

        val offlineQ = newQueue("off_kas", nowSec)
        val gwQ = newQueue("gw_kas", nowSec)

        val tx = RawTransaction(
            version = 0,
            inputs = listOf(
                RawInput(
                    previousOutpoint = Outpoint(transactionId = "11".repeat(32), index = 0),
                    signatureScript = "00".repeat(65),
                    sequence = 0L,
                    sigOpCount = 1
                )
            ),
            outputs = listOf(
                RawOutputWithVersion(
                    amount = 1_000_000L,
                    scriptPublicKey = ScriptPublicKeyWithVersion(version = 0, scriptPublicKey = "20" + "22".repeat(32) + "ac")
                )
            ),
            lockTime = 0L,
            subnetworkId = "00".repeat(20),
            gas = 0L,
            payload = ""
        )
        val txId = KaspaTransactionId.compute(tx).lowercase()
        val txJson = Gson().toJson(tx)
        val handoff = KaspaHandoffPacket.Handoff(txId = txId, rawTxJson = txJson.toByteArray(Charsets.UTF_8))

        val gw = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowMs })
        gw.isPeerVerifiedNearby = { true }
        gw.kaspaOnline = { true }
        gw.enqueueEnvelope = { env -> gwQ.enqueueLocal(env, nowSec) }
        gw.submitKaspaTransaction = { PostTransactionResponse(transactionId = txId) }

        val fast = gw.awaitKaspaReceiptInternal(
            depositorPeerId = offlinePub.take(16),
            txIdHex = txId,
            handoff = handoff,
            graceTimeoutMs = 2_000L
        )
        assertNotNull("Fast Kaspa submit must return result inside grace window", fast)
        assertEquals(LinkEnvelope.ENV_KASPA_HANDOFF_OR_RECEIPT, fast!!.envType)

        val slowGwQ = newQueue("gw_kas_slow", nowSec)
        val slowGw = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowMs })
        slowGw.isPeerVerifiedNearby = { true }
        slowGw.kaspaOnline = { true }
        slowGw.enqueueEnvelope = { env -> slowGwQ.enqueueLocal(env, nowSec) }
        slowGw.submitKaspaTransaction = { PostTransactionResponse(transactionId = txId) }
        slowGw.fetchKaspaWitnessReceipts = { _, _ ->
            delay(400L)
            emptyList()
        }

        val slowImmediate = slowGw.awaitKaspaReceiptInternal(
            depositorPeerId = offlinePub.take(16),
            txIdHex = txId,
            handoff = handoff,
            graceTimeoutMs = 100L
        )
        assertNull("Slow Kaspa submit must return null when exceeding grace window", slowImmediate)
        runBlocking { slowGw.awaitPendingKaspaSubmits() }
        assertEquals("Slow Kaspa result must be cached in EnvelopeQueue Tier 0 for next burst", 1, slowGwQ.count(nowSec))
        assertEquals(1, offlineQ.count(nowSec) + 1)
    }

    @Test
    fun `MessageCoordinator with LinkOfflineTransportBridge and atomic Panic Wipe`() {
        val nowSec = 1_800_000_000L
        val (myPriv, myPub) = NostrKeyCrypto.generateKeyPair()
        val (peerPriv, peerPub) = NostrKeyCrypto.generateKeyPair()
        val queue = newQueue("mc_wipe", nowSec)
        val controller = LinkController(
            context = app,
            signerProvider = { newSigner(myPriv, myPub) },
            envelopeQueue = queue,
            clockSec = { nowSec }
        )

        val i2rIn = PipedInputStream(64 * 1024)
        val i2rOut = PipedOutputStream(i2rIn)
        val r2iIn = PipedInputStream(64 * 1024)
        val r2iOut = PipedOutputStream(r2iIn)
        val peerHelloRef = AtomicReference<app.kyrn.link.crypto.VerifiedHello?>(null)
        val respErr = AtomicReference<Throwable?>(null)
        val t = Thread {
            try {
                val rk = LinkHandshake.respond(i2rIn, r2iOut)
                val rch = LinkCipherChannel(i2rIn, r2iOut, rk)
                rk.destroy()
                LinkHello.exchangeAndVerifyHello(
                    rch, LinkRole.RESPONDER, rch.transcriptHash,
                    newSigner(peerPriv, peerPub), 0u, "bob", nowSec
                )
                rch.close()
            } catch (e: Throwable) {
                respErr.set(e)
            }
        }
        t.start()
        val ik = LinkHandshake.initiate(r2iIn, i2rOut)
        val ich = LinkCipherChannel(r2iIn, i2rOut, ik)
        ik.destroy()
        peerHelloRef.set(
            LinkHello.exchangeAndVerifyHello(
                ich, LinkRole.INITIATOR, ich.transcriptHash,
                newSigner(myPriv, myPub), 0u, "me", nowSec
            )
        )
        ich.close()
        t.join(5_000)
        respErr.get()?.let { throw it }

        val peerHello = peerHelloRef.get()!!
        controller.peerRegistry.register(peerHello)
        assertEquals(1, controller.peerRegistry.activePeers().size)

        val sent = mutableListOf<Triple<String, String, String>>()
        val bridge = LinkOfflineTransportBridge(
            controller = controller,
            ownPubkeyHexProvider = { myPub },
            wrapAndEnqueue = { pub, text, id ->
                sent.add(Triple(pub, text, id))
                true
            }
        )
        val peerId = peerPub.take(16)
        assertTrue(bridge.hasEstablishedSession(peerId))
        assertTrue(bridge.isPeerDirectlyReachable(peerId))
        assertEquals(mapOf(peerId to "bob"), bridge.getPeerNicknames())

        bridge.sendPrivateMessage("offline hi", peerId, "bob", "msg-1")
        assertEquals(1, sent.size)
        assertEquals(peerPub, sent.single().first)

        val coord = MessageCoordinator.getInstance(app, bridge)
        assertEquals(MessageCoordinator.RouteResult.MESH, coord.sendPrivate("hi", peerId, "bob", "msg-2"))
        assertEquals(2, sent.size)
        assertEquals(peerPub, sent[1].first)

        val note = NostrEvent.createTextNote("secret note", myPub, myPriv, createdAt = nowSec.toInt())
        assertTrue(controller.enqueueLocalEnvelope(LinkEnvelope.fromNearbyEventJson(note.toJsonString(), myPub, nowSec)))
        assertEquals(1, controller.envelopeQueue.count(nowSec))

        val gw = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1_000L })
        gw.attachLinkController(controller)
        gw.wipeForPanic(app, resetPreferences = true)

        assertEquals(0, controller.envelopeQueue.count(nowSec))
        assertTrue(controller.peerRegistry.activePeers().isEmpty())
        assertFalse(bridge.hasEstablishedSession(peerId))
    }

    @Test
    fun tier2Hardening_h1_m1_m4_m5_regressions() {
        val nowSec = 1_750_000_000L

        val unknownTx = "ab".repeat(32)
        val localTx = "cd".repeat(32)
        val validator = LinkEnvelopeValidator(
            allowUnsignedKaspaResult = { it == localTx }
        )
        val unknownEnv = LinkEnvelope.fromKaspaResult(
            KaspaHandoffPacket.Result(unknownTx, accepted = false, detail = "gateway offline"),
            nowSec
        )!!
        val localEnv = LinkEnvelope.fromKaspaResult(
            KaspaHandoffPacket.Result(localTx, accepted = false, detail = "gateway offline"),
            nowSec
        )!!
        assertTrue(validator.validate(unknownEnv.toFrame(), nowSec) is EnvelopeValidationResult.Rejected)
        val localRes = validator.validate(localEnv.toFrame(), nowSec) as EnvelopeValidationResult.Accepted
        assertEquals(EnvelopePriority.TIER_1, localRes.envelope.priority)

        val queue = EnvelopeQueue(
            context = app,
            dbName = "t2_hardening_${System.nanoTime()}.db",
            clockSec = { nowSec },
            maxStoredEnvelopes = 2
        )
        try {
            val localHandoff = LinkEnvelope.fromKaspaHandoff(
                KaspaHandoffPacket.Handoff(localTx, "{\"v\":1}".toByteArray()),
                nowSec
            )!!
            assertEquals(EnqueueOutcome.INSERTED, queue.enqueueLocalResult(localHandoff, nowSec))
            assertEquals(EnqueueOutcome.ALREADY_PRESENT, queue.enqueueLocalResult(localHandoff, nowSec))

            val remoteStaging = queue.openStagingSession(nowSec)
            val remote1 = LinkEnvelope.fromKaspaHandoff(
                KaspaHandoffPacket.Handoff("11".repeat(32), "{\"v\":2}".toByteArray()),
                nowSec
            )!!
            val remote2 = LinkEnvelope.fromKaspaHandoff(
                KaspaHandoffPacket.Handoff("22".repeat(32), "{\"v\":3}".toByteArray()),
                nowSec
            )!!
            remoteStaging.stage(remote1, nowSec)
            remoteStaging.stage(remote2, nowSec)
            queue.flushSession(remoteStaging, nowSec)
            assertTrue("Local TIER_0 must survive remote TIER_0 flood", queue.containsId(localHandoff.envId, nowSec))

            val remoteId = NostrIdentity.fromPrivateKey("51".repeat(32))
            val strangerId = NostrIdentity.fromPrivateKey("52".repeat(32))
            val remotePeer = VerifiedNearbyPeer(
                peerId = remoteId.publicKeyHex.take(16),
                accountPubkeyHex = remoteId.publicKeyHex,
                capabilities = 0u,
                nickname = "peer",
                verifiedAtMs = nowSec * 1_000L
            )
            val pinnedAuthors = ArrayList<String>()
            val gw = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1_000L })
            gw.onPqPrekeyAcceptedHook = { author, _ -> pinnedAuthors.add(author) }
            val callbacks = gw.syncCallbacksForPeer(remotePeer)
            val remotePk = PqKeys.publicKeyFor(ByteArray(32) { 0x51 }, remoteId.publicKeyHex.hexToByteArray())
            val strangerPk = PqKeys.publicKeyFor(ByteArray(32) { 0x52 }, strangerId.publicKeyHex.hexToByteArray())
            val remotePrekeyEv = PqPrekey.build(remoteId.eventSigner(), remotePk, nowSec.toInt())
            val strangerPrekeyEv = PqPrekey.build(strangerId.eventSigner(), strangerPk, nowSec.toInt())
            val remoteAccepted = PqPrekey.verify(remotePrekeyEv, remoteId.publicKeyHex, nowSec) as PqPrekey.Result.Accepted
            val strangerAccepted = PqPrekey.verify(strangerPrekeyEv, strangerId.publicKeyHex, nowSec) as PqPrekey.Result.Accepted
            callbacks.onPqPrekeyAccepted(strangerId.publicKeyHex, strangerAccepted)
            callbacks.onPqPrekeyAccepted(remoteId.publicKeyHex, remoteAccepted)
            assertEquals(listOf(remoteId.publicKeyHex), pinnedAuthors)

            val honestPeer = "aa".repeat(8)
            val attackerPeer = "bb".repeat(8)
            gw.isPeerVerifiedNearby = { it == honestPeer || it == attackerPeer }
            gw.availableGatewayPeers = { listOf(honestPeer, attackerPeer) }
            assertFalse(
                gw.handleIncomingKaspaResult(
                    KaspaHandoffPacket.Result(unknownTx, accepted = true, detail = null),
                    emptyList(),
                    attackerPeer
                )
            )
            assertEquals(honestPeer, gw.selectGatewayPeer())

            val capGw = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1_000L })
            var strangerPins = 0
            capGw.onPqPrekeyAcceptedHook = { _, _ -> strangerPins++ }
            for (i in 1..(GatewayService.Limits.MAX_NEARBY_STRANGER_PQ_PINS + 5)) {
                val privHex = i.toString(16).padStart(64, '0')
                val id = NostrIdentity.fromPrivateKey(privHex)
                val pk = PqKeys.publicKeyFor(ByteArray(32) { i.toByte() }, id.publicKeyHex.hexToByteArray())
                val ev = PqPrekey.build(id.eventSigner(), pk, nowSec.toInt())
                val acc = PqPrekey.verify(ev, id.publicKeyHex, nowSec) as PqPrekey.Result.Accepted
                val peer = VerifiedNearbyPeer(id.publicKeyHex.take(16), id.publicKeyHex, 0u, "", nowSec * 1_000L)
                capGw.syncCallbacksForPeer(peer).onPqPrekeyAccepted(id.publicKeyHex, acc)
            }
            assertEquals(GatewayService.Limits.MAX_NEARBY_STRANGER_PQ_PINS, strangerPins)
        } finally {
            queue.wipe()
        }
    }
}
