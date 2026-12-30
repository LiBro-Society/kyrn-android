package app.kyrn.gateway

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.kyrn.feed.FeedDatabase
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.NearbyFeedService
import app.kyrn.link.crypto.VerifiedNearbyPeer
import app.kyrn.link.sync.ControlPayload
import app.kyrn.link.sync.EnvelopeDetail
import app.kyrn.link.sync.EnvelopeValidationResult
import app.kyrn.link.sync.LinkEnvelope
import app.kyrn.link.sync.LinkFrameCodec
import app.kyrn.link.sync.StoredEnvelope
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.hexToByteArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GatewayDownlinkTest {
    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        FeedNetwork.offlineForTests = true
        FeedNetwork.wipe(app)
        FeedDatabase.getInstance(app).wipeAll()
        GatewayDatabase.getInstance(app).clearAll()
        GatewayPreferences.resetForPanic(app)
        GatewayPreferences.init(app)
    }

    @After
    fun tearDown() {
        FeedNetwork.wipe(app)
        FeedNetwork.offlineForTests = false
        GatewayPreferences.onToggleChanged = null
        GatewayService.shared.setEnabled(true)
        FeedDatabase.getInstance(app).wipeAll()
        GatewayDatabase.getInstance(app).clearAll()
        GatewayPreferences.resetForPanic(app)
        GatewayLinkState.enabled = false
    }

    private fun signedEvent(
        kind: Int,
        privHex: String,
        pubHex: String,
        createdAt: Int,
        content: String,
        tags: List<List<String>> = emptyList()
    ): NostrEvent = NostrEvent(
        pubkey = pubHex,
        createdAt = createdAt,
        kind = kind,
        tags = tags,
        content = content
    ).sign(privHex)

    @Test
    fun `gateway subscribes kind 1059 p-tagged only for verified nearby peers that asked and expires after 10 minutes`() {
        var nowSec = 1_750_000_000L
        val (_, peerAPub) = NostrKeyCrypto.generateKeyPair()
        val (_, peerBPub) = NostrKeyCrypto.generateKeyPair()
        val (ephemeralPriv, ephemeralPub) = NostrKeyCrypto.generateKeyPair()

        val subscribedPubkeys = mutableListOf<List<String>>()
        var unsubCalls = 0
        val enqueued = mutableListOf<StoredEnvelope>()

        val gw = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        gw.relaysConnected = { true }
        gw.isPeerVerifiedNearby = { it == "peerA" }
        gw.verifiedNearbyAccountPeers = {
            listOf(
                GatewayService.VerifiedNearbyAccountPeer("peerA", peerAPub),
                GatewayService.VerifiedNearbyAccountPeer("peerB", peerBPub)
            )
        }
        gw.subscribeGiftWrapsForPubkeys = { pubkeys, _, _ ->
            subscribedPubkeys += pubkeys
        }
        gw.unsubscribeGiftWraps = { unsubCalls++ }
        gw.enqueueEnvelope = { env ->
            enqueued += env
            true
        }

        gw.syncVerifiedNearbyDms()
        assertTrue(subscribedPubkeys.isEmpty())

        val validDmForA = signedEvent(
            kind = NostrKind.GIFT_WRAP,
            privHex = ephemeralPriv,
            pubHex = ephemeralPub,
            createdAt = nowSec.toInt() - 300,
            content = "sealed-payload",
            tags = listOf(listOf("p", peerAPub))
        )
        assertFalse(gw.onGatewayGiftWrapEvent(validDmForA))
        assertTrue(enqueued.isEmpty())

        assertFalse(gw.handleIncomingControl(ControlPayload.DmDownlinkRequest, "peerB"))
        assertTrue(subscribedPubkeys.isEmpty())

        assertTrue(gw.handleIncomingControl(ControlPayload.DmDownlinkRequest, "peerA"))
        assertEquals(listOf(listOf(peerAPub)), subscribedPubkeys)

        assertTrue(gw.onGatewayGiftWrapEvent(validDmForA))
        assertEquals(1, enqueued.size)
        assertEquals(LinkEnvelope.ENV_GIFT_WRAP_1059, enqueued[0].envType)
        assertEquals(validDmForA.id, NostrEvent.fromJsonString(enqueued[0].body.toString(Charsets.UTF_8))!!.id)

        assertFalse(gw.onGatewayGiftWrapEvent(validDmForA))
        assertEquals(1, enqueued.size)

        val dmForB = signedEvent(
            kind = NostrKind.GIFT_WRAP,
            privHex = ephemeralPriv,
            pubHex = ephemeralPub,
            createdAt = nowSec.toInt() - 200,
            content = "for-b",
            tags = listOf(listOf("p", peerBPub))
        )
        assertFalse(gw.onGatewayGiftWrapEvent(dmForB))
        assertEquals(1, enqueued.size)

        val forged = validDmForA.copy(content = "tampered")
        assertFalse(gw.onGatewayGiftWrapEvent(forged))
        assertEquals(1, enqueued.size)

        nowSec += 10L * 60L + 1L
        gw.syncVerifiedNearbyDms()
        assertEquals(1, unsubCalls)
        val freshDmForA = signedEvent(
            kind = NostrKind.GIFT_WRAP,
            privHex = ephemeralPriv,
            pubHex = ephemeralPub,
            createdAt = nowSec.toInt(),
            content = "after-expiry",
            tags = listOf(listOf("p", peerAPub))
        )
        assertFalse(gw.onGatewayGiftWrapEvent(freshDmForA))
        assertEquals(1, enqueued.size)
    }

    @Test
    fun `offline phone sends DM downlink request roughly every 2 minutes and uplink renews lease`() {
        var nowSec = 1_750_000_000L
        val (peerPriv, peerPub) = NostrKeyCrypto.generateKeyPair()
        val requestedControls = mutableListOf<ControlPayload>()

        val offlinePhone = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L }).apply {
            relaysConnected = { false }
            availableGatewayPeers = { listOf("gw1") }
            sendControlToPeer = { _, control ->
                requestedControls += control
                true
            }
        }

        assertTrue(offlinePhone.requestDmDownlinkIfOffline())
        assertEquals(1, requestedControls.size)
        assertEquals(ControlPayload.DmDownlinkRequest, requestedControls.single())
        nowSec += 60L
        assertFalse(offlinePhone.requestDmDownlinkIfOffline())
        nowSec += 61L
        assertTrue(offlinePhone.requestDmDownlinkIfOffline())
        assertEquals(2, requestedControls.size)

        val subs = mutableListOf<List<String>>()
        val gw = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L }).apply {
            relaysConnected = { true }
            isPeerVerified = { it == "peer1" }
            isPeerVerifiedNearby = { it == "peer1" }
            boundNostrPubkeyHex = { if (it == "peer1") peerPub else null }
            verifiedNearbyAccountPeers = { listOf(GatewayService.VerifiedNearbyAccountPeer("peer1", peerPub)) }
            subscribeGiftWrapsForPubkeys = { pubkeys, _, _ -> subs += pubkeys }
        }
        val note = signedEvent(NostrKind.TEXT_NOTE, peerPriv, peerPub, createdAt = nowSec.toInt(), content = "uplink")
        assertTrue(gw.handleAccountUplinkEvent(note, "peer1"))
        assertEquals(listOf(listOf(peerPub)), subs)
    }

    @Test
    fun `offline receiver verifies Schnorr signature on downlink DM and blocks wrong recipient or unverified peer`() {
        val nowSec = 1_750_000_000L
        val (_, selfPub) = NostrKeyCrypto.generateKeyPair()
        val (_, otherPub) = NostrKeyCrypto.generateKeyPair()
        val (ephemeralPriv, ephemeralPub) = NostrKeyCrypto.generateKeyPair()

        val deliveredDms = mutableListOf<NostrEvent>()
        val phone = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        phone.isPeerVerifiedNearby = { it == "gw" }
        phone.localNostrPubkeyHex = { selfPub }
        phone.deliverDownlinkDm = { ev -> deliveredDms += ev; true }

        val validDm = signedEvent(
            kind = NostrKind.GIFT_WRAP,
            privHex = ephemeralPriv,
            pubHex = ephemeralPub,
            createdAt = nowSec.toInt() - 100,
            content = "encrypted-dm",
            tags = listOf(listOf("p", selfPub))
        )

        val forgedDm = validDm.copy(content = "evil-tamper")
        assertFalse(phone.handleIncomingGiftWrapEnvelope(forgedDm, "gw"))
        assertTrue(deliveredDms.isEmpty())

        val wrongRecipientDm = signedEvent(
            kind = NostrKind.GIFT_WRAP,
            privHex = ephemeralPriv,
            pubHex = ephemeralPub,
            createdAt = nowSec.toInt() - 100,
            content = "other",
            tags = listOf(listOf("p", otherPub))
        )
        assertFalse(phone.handleIncomingGiftWrapEnvelope(wrongRecipientDm, "gw"))
        assertTrue(deliveredDms.isEmpty())

        val missingPTagDm = signedEvent(
            kind = NostrKind.GIFT_WRAP,
            privHex = ephemeralPriv,
            pubHex = ephemeralPub,
            createdAt = nowSec.toInt() - 100,
            content = "no-p-tag",
            tags = emptyList()
        )
        assertFalse(phone.handleIncomingGiftWrapEnvelope(missingPTagDm, "gw"))
        assertTrue(deliveredDms.isEmpty())

        phone.localNostrPubkeyHex = { null }
        assertFalse(phone.handleIncomingGiftWrapEnvelope(validDm, "gw"))
        assertTrue(deliveredDms.isEmpty())
        phone.localNostrPubkeyHex = { selfPub }

        assertFalse(phone.handleIncomingGiftWrapEnvelope(validDm, "unverifiedGw"))
        assertTrue(deliveredDms.isEmpty())

        assertTrue(phone.handleIncomingGiftWrapEnvelope(validDm, "gw"))
        assertEquals(1, deliveredDms.size)
        assertEquals(validDm.id, deliveredDms[0].id)
    }

    @Test
    fun `offline feed pull caps at 50 authors and 50 notes with per-peer rate limit`() {
        val nowSec = 1_750_000_000L
        val followedPairs = (1..75).map { NostrKeyCrypto.generateKeyPair() }
        val followedPubs = followedPairs.map { it.second }

        val sentToGateway = mutableListOf<ControlPayload>()
        val offlinePhone = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        offlinePhone.relaysConnected = { false }
        offlinePhone.availableGatewayPeers = { listOf("gw1") }
        offlinePhone.feedFollowAuthors = { followedPubs }
        offlinePhone.feedNewestPostSeconds = { nowSec - 3600L }
        offlinePhone.sendControlToPeer = { _, control ->
            sentToGateway += control
            true
        }

        assertTrue(offlinePhone.requestFeedRefreshViaMesh())
        assertEquals(1, sentToGateway.size)
        val req = sentToGateway.single() as ControlPayload.FeedPullRequest
        assertEquals(LinkFrameCodec.MAX_FEED_PULL_AUTHORS, req.authorPubkeys.size)
        assertEquals(LinkFrameCodec.MAX_FEED_PULL_LIMIT, req.limit)
        assertEquals(nowSec - 3600L, req.sinceSec)

        val (authorPriv, authorPub) = followedPairs.first()
        val eightyNotes = (1..80).map { idx ->
            signedEvent(
                kind = NostrKind.TEXT_NOTE,
                privHex = authorPriv,
                pubHex = authorPub,
                createdAt = (nowSec - 100 + idx).toInt(),
                content = "note #$idx"
            )
        }
        val gwEnqueued = mutableListOf<StoredEnvelope>()
        val gw = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        gw.isPeerVerifiedNearby = { it == "offline1" }
        gw.fetchFeedForPull = { _, _, _, onResult -> onResult(eightyNotes) }
        gw.enqueueEnvelope = { env ->
            gwEnqueued += env
            true
        }

        assertFalse(gw.handleIncomingControl(req, "unverifiedPeer"))
        assertEquals(0, gwEnqueued.size)

        assertTrue(gw.handleIncomingControl(req, "offline1"))
        assertEquals(50, gwEnqueued.size)
        assertTrue(gwEnqueued.all { it.envType == LinkEnvelope.ENV_NEARBY_POST_KIND1 })

        val secondReq = ControlPayload.FeedPullRequest(
            sinceSec = nowSec - 3600L,
            limit = 50,
            authorPubkeys = listOf(authorPub.hexToByteArray())
        )
        assertTrue(gw.handleIncomingControl(secondReq, "offline1"))
        assertEquals(60, gwEnqueued.size)
        assertTrue(gw.handleIncomingControl(secondReq, "offline1"))
        assertEquals(60, gwEnqueued.size)
        assertFalse(gw.handleIncomingControl(secondReq, "offline1"))
    }

    @Test
    fun `offline receiver verifies feed event signatures before storing into FeedDatabase`() {
        val nowSec = (System.currentTimeMillis() / 1000L)
        val (authorPriv, authorPub) = NostrKeyCrypto.generateKeyPair()
        val feedDb = FeedDatabase.getInstance(app)

        val validNote = signedEvent(
            kind = NostrKind.TEXT_NOTE,
            privHex = authorPriv,
            pubHex = authorPub,
            createdAt = (nowSec - 30).toInt(),
            content = "Verified offline feed note"
        )
        val forgedNote = validNote.copy(content = "Tampered offline feed note")
        val wrongKindProfile = signedEvent(
            kind = NostrKind.METADATA,
            privHex = authorPriv,
            pubHex = authorPub,
            createdAt = (nowSec - 60).toInt(),
            content = """{"name":"Alice Mesh"}"""
        )

        val receiver = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L }).apply {
            relaysConnected = { false }
            isPeerVerifiedNearby = { it == "gw" }
            availableGatewayPeers = { listOf("gw") }
            feedFollowAuthors = { listOf(authorPub) }
            sendControlToPeer = { _, _ -> true }
            deliverDownlinkFeedEvent = { ev -> FeedNetwork.ingestGatewayEvent(app, ev) }
        }
        assertTrue(receiver.requestFeedRefreshViaMesh())

        val (strangerPriv, strangerPub) = NostrKeyCrypto.generateKeyPair()
        val strangerNote = signedEvent(
            kind = NostrKind.TEXT_NOTE,
            privHex = strangerPriv,
            pubHex = strangerPub,
            createdAt = (nowSec - 20).toInt(),
            content = "Unsolicited stranger spam"
        )
        assertFalse(receiver.handleIncomingFeedNoteEnvelope(strangerNote, "gw"))
        assertFalse(receiver.handleIncomingFeedNoteEnvelope(strangerNote, "otherGw"))

        assertFalse(receiver.handleIncomingFeedNoteEnvelope(forgedNote, "gw"))
        assertFalse(receiver.handleIncomingFeedNoteEnvelope(wrongKindProfile, "gw"))
        assertTrue(feedDb.getCachedPosts(50).isEmpty())
        assertTrue(FeedNetwork.posts.value.isEmpty())

        assertTrue(receiver.handleIncomingFeedNoteEnvelope(validNote, "gw"))

        val cachedPosts = feedDb.getCachedPosts(50)
        assertEquals(1, cachedPosts.size)
        assertEquals("Verified offline feed note", cachedPosts[0].text)
        assertEquals(1, FeedNetwork.posts.value.size)
    }

    @Test
    fun `verified nearby peer connect triggers feed pull request while offline`() {
        val nowSec = 1_750_000_000L
        val (_, authorPub) = NostrKeyCrypto.generateKeyPair()
        val latch = java.util.concurrent.CountDownLatch(1)
        val captured = java.util.concurrent.CopyOnWriteArrayList<Pair<String, ControlPayload>>()

        val offlinePhone = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        offlinePhone.relaysConnected = { false }
        offlinePhone.kaspaOnline = { true }
        offlinePhone.availableGatewayPeers = { listOf("gw1") }
        offlinePhone.feedFollowAuthors = { listOf(authorPub) }
        offlinePhone.feedNewestPostSeconds = { nowSec - 1800L }
        offlinePhone.sendControlToPeer = { peerId, control ->
            captured += peerId to control
            if (control is ControlPayload.FeedPullRequest) {
                latch.countDown()
            }
            true
        }

        offlinePhone.onVerifiedNearbyPeerConnected("gw1")
        assertTrue(
            "expected FEED_PULL_REQUEST to preferred gateway peer",
            latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        )
        assertTrue(captured.any { it.first == "gw1" && it.second is ControlPayload.FeedPullRequest })
    }

    @Test
    fun `feed pull burst does not starve DM downlink bucket and duplicate feed responses clear gateway silence`() {
        var nowMs = 1_750_000_000_000L
        val nowSec = nowMs / 1000L
        val (authorPriv, authorPub) = NostrKeyCrypto.generateKeyPair()
        val (ephemeralPriv, ephemeralPub) = NostrKeyCrypto.generateKeyPair()
        val (_, peerPub) = NostrKeyCrypto.generateKeyPair()

        val seventyNotes = (1..70).map { idx ->
            signedEvent(
                kind = NostrKind.TEXT_NOTE,
                privHex = authorPriv,
                pubHex = authorPub,
                createdAt = (nowSec - 100 + idx).toInt(),
                content = "feed note $idx"
            )
        }
        val gwSent = mutableListOf<UByte>()
        var onRelayDm: ((NostrEvent) -> Unit)? = null
        val gw = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowMs }).apply {
            relaysConnected = { true }
            isPeerVerifiedNearby = { it == "offline1" }
            verifiedNearbyAccountPeers = { listOf(GatewayService.VerifiedNearbyAccountPeer("offline1", peerPub)) }
            fetchFeedForPull = { _, _, _, onResult -> onResult(seventyNotes) }
            subscribeGiftWrapsForPubkeys = { _, _, onEvent -> onRelayDm = onEvent }
            enqueueEnvelope = { env ->
                gwSent += env.envType
                true
            }
        }
        val pullReq = ControlPayload.FeedPullRequest(
            sinceSec = nowSec - 3600L,
            limit = 50,
            authorPubkeys = listOf(authorPub.hexToByteArray())
        )
        assertTrue(gw.handleIncomingControl(pullReq, "offline1"))
        assertTrue(gw.handleIncomingControl(pullReq, "offline1"))
        assertEquals(60, gwSent.count { it == LinkEnvelope.ENV_NEARBY_POST_KIND1 })

        val dm = signedEvent(
            kind = NostrKind.GIFT_WRAP,
            privHex = ephemeralPriv,
            pubHex = ephemeralPub,
            createdAt = nowSec.toInt() - 30,
            content = "ciphertext",
            tags = listOf(listOf("p", peerPub))
        )
        assertNotNull(onRelayDm)
        onRelayDm!!.invoke(dm)
        assertEquals(1, gwSent.count { it == LinkEnvelope.ENV_GIFT_WRAP_1059 })

        val offlineSentTargets = mutableListOf<String>()
        val offlinePhone = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowMs }).apply {
            relaysConnected = { false }
            isPeerVerifiedNearby = { it == "gw1" || it == "gw2" }
            availableGatewayPeers = { listOf("gw1", "gw2") }
            feedFollowAuthors = { listOf(authorPub) }
            feedNewestPostSeconds = { nowSec - 3600L }
            sendControlToPeer = { peerId, _ ->
                offlineSentTargets += peerId
                true
            }
        }
        val respNote = seventyNotes.first()

        assertTrue(offlinePhone.requestFeedRefreshViaMesh())
        assertTrue(offlinePhone.handleIncomingFeedNoteEnvelope(respNote, "gw1"))

        nowMs += GatewayDownlinkController.Limits.FEED_PULL_REQUEST_COOLDOWN_MS + 1_000L
        assertTrue(offlinePhone.requestFeedRefreshViaMesh())
        assertTrue(offlinePhone.handleIncomingFeedNoteEnvelope(respNote, "gw1"))

        nowMs += GatewayService.Limits.SENDER_RETRY_COOLDOWN_MS + 5_000L
        assertTrue(offlinePhone.requestFeedRefreshViaMesh())
        assertEquals(listOf("gw1", "gw1", "gw1"), offlineSentTargets)
    }

    @Test
    fun `online receiver accepts BLE gift wrap DM and transient delivery failure does not poison dedup`() {
        val nowSec = 1_750_000_000L
        val (_, selfPub) = NostrKeyCrypto.generateKeyPair()
        val (ephemeralPriv, ephemeralPub) = NostrKeyCrypto.generateKeyPair()

        var allowDeliver = false
        val delivered = mutableListOf<NostrEvent>()
        val onlineReceiver = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L }).apply {
            relaysConnected = { true }
            kaspaOnline = { true }
            isPeerVerifiedNearby = { it == "offlineSenderPeer" }
            localNostrPubkeyHex = { selfPub }
            deliverDownlinkDm = { ev ->
                if (!allowDeliver) {
                    false
                } else {
                    delivered += ev
                    true
                }
            }
        }

        val paymentNoticeDm = signedEvent(
            kind = NostrKind.GIFT_WRAP,
            privHex = ephemeralPriv,
            pubHex = ephemeralPub,
            createdAt = nowSec.toInt() - 60,
            content = "encrypted-payment-notice",
            tags = listOf(listOf("p", selfPub))
        )

        assertFalse(onlineReceiver.handleIncomingGiftWrapEnvelope(paymentNoticeDm, "offlineSenderPeer"))
        assertTrue(delivered.isEmpty())

        allowDeliver = true
        assertTrue(onlineReceiver.handleIncomingGiftWrapEnvelope(paymentNoticeDm, "offlineSenderPeer"))
        assertEquals(listOf(paymentNoticeDm.id), delivered.map { it.id })

        assertTrue(onlineReceiver.handleIncomingGiftWrapEnvelope(paymentNoticeDm, "offlineSenderPeer"))
        assertEquals(1, delivered.size)
    }

    @Test
    fun `downlink feed note never leaks to nearby or bounces back`() {
        val nowSec = 1_750_000_000L
        val (authorPriv, authorPub) = NostrKeyCrypto.generateKeyPair()
        val (peerPriv, peerPub) = NostrKeyCrypto.generateKeyPair()
        val note = signedEvent(
            kind = NostrKind.TEXT_NOTE,
            privHex = authorPriv,
            pubHex = authorPub,
            createdAt = (nowSec - 30).toInt(),
            content = "Online relay post fetched for peer"
        )
        val env = LinkEnvelope.fromNearbyEventJson(
            json = note.toJsonString(),
            authorPubkeyHex = authorPub,
            createdAtSec = nowSec
        )
        val accepted = EnvelopeValidationResult.Accepted(
            envelope = env,
            detail = EnvelopeDetail.NearbyPost(
                event = note,
                isBoard = false,
                isDeletion = false
            )
        )
        val remotePeer = VerifiedNearbyPeer(
            peerId = peerPub.take(16),
            accountPubkeyHex = peerPub,
            capabilities = 0u,
            nickname = "peer",
            verifiedAtMs = nowSec * 1000L
        )
        var nearbyIngested = 0
        NearbyFeedService.setShared(
            NearbyFeedService(
                enqueueEnvelope = { true },
                onAcceptedEvent = {
                    nearbyIngested++
                    true
                }
            )
        )
        try {
            val gw = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L }).apply {
                relaysConnected = { true }
                isPeerVerifiedNearby = { it == remotePeer.peerId }
            }
            gw.recordDownlinkEventSeen(note.id)
            assertTrue(gw.syncCallbacksForPeer(remotePeer).shouldMarkNoReGossip(accepted))
            gw.handleAcceptedEnvelope(accepted, remotePeer)
            assertEquals(0, nearbyIngested)
            assertTrue(gw.queuedUplinksSnapshot().isEmpty())
        } finally {
            NearbyFeedService.setShared(null)
        }
    }

    @Test
    fun `online gateway clears stale feed pull state and never swallows replies as downlinks`() {
        val nowSec = 1_750_000_000L
        val (peerPriv, peerPub) = NostrKeyCrypto.generateKeyPair()
        val peerId = peerPub.take(16)
        var online = false
        val published = mutableListOf<NostrEvent>()
        val nearbyAccepted = mutableListOf<NostrEvent>()

        val gw = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L }).apply {
            relaysConnected = { online }
            isPeerVerified = { it == peerId }
            isPeerVerifiedNearby = { it == peerId }
            boundNostrPubkeyHex = { if (it == peerId) peerPub else null }
            availableGatewayPeers = { listOf(peerId) }
            feedFollowAuthors = { listOf(peerPub) }
            sendControlToPeer = { _, _ -> true }
            publishToRelays = { ev ->
                published += ev
                listOf("wss://relay.example")
            }
        }

        assertTrue(gw.requestFeedRefreshViaMesh())

        val rootId = "11".repeat(32)
        val replyNote = signedEvent(
            kind = NostrKind.TEXT_NOTE,
            privHex = peerPriv,
            pubHex = peerPub,
            createdAt = (nowSec - 5).toInt(),
            content = "Offline reply over Bluetooth",
            tags = listOf(listOf("e", rootId, "", "root"), listOf("p", peerPub))
        )
        assertFalse(gw.handleIncomingFeedNoteEnvelope(replyNote, peerId))

        online = true
        val rootNote = signedEvent(
            kind = NostrKind.TEXT_NOTE,
            privHex = peerPriv,
            pubHex = peerPub,
            createdAt = (nowSec - 2).toInt(),
            content = "Offline post sent to online gateway"
        )
        val accepted = EnvelopeValidationResult.Accepted(
            envelope = LinkEnvelope.fromNearbyEventJson(rootNote.toJsonString(), peerPub, nowSec),
            detail = EnvelopeDetail.NearbyPost(event = rootNote, isBoard = false, isDeletion = false)
        )
        val remotePeer = VerifiedNearbyPeer(
            peerId = peerId,
            accountPubkeyHex = peerPub,
            capabilities = 0u,
            nickname = "peer",
            verifiedAtMs = nowSec * 1000L
        )
        NearbyFeedService.setShared(
            NearbyFeedService(
                enqueueEnvelope = { true },
                onAcceptedEvent = { ev ->
                    nearbyAccepted += ev
                    true
                },
                clock = { nowSec * 1000L }
            )
        )
        try {
            assertFalse(gw.syncCallbacksForPeer(remotePeer).shouldMarkNoReGossip(accepted))
            gw.handleAcceptedEnvelope(accepted, remotePeer)
            assertEquals(listOf(rootNote.id), nearbyAccepted.map { it.id })
            assertEquals(listOf(rootNote.id), published.map { it.id })

            val stagedDownlinkNote = signedEvent(
                kind = NostrKind.TEXT_NOTE,
                privHex = peerPriv,
                pubHex = peerPub,
                createdAt = (nowSec - 1).toInt(),
                content = "Staged downlink note"
            )
            val stagedDownlinkAccepted = EnvelopeValidationResult.Accepted(
                envelope = LinkEnvelope.fromNearbyEventJson(stagedDownlinkNote.toJsonString(), peerPub, nowSec)
                    .withRouting(noReGossip = true),
                detail = EnvelopeDetail.NearbyPost(event = stagedDownlinkNote, isBoard = false, isDeletion = false)
            )
            gw.handleAcceptedEnvelope(stagedDownlinkAccepted, remotePeer)
            assertEquals(1, nearbyAccepted.size)
            assertEquals(1, published.size)
        } finally {
            NearbyFeedService.setShared(null)
        }
    }
}
