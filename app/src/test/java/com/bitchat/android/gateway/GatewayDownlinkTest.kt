package com.bitchat.android.gateway

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.model.LocalGatewayState
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.protocol.NostrCarrierPacket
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
        LocalGatewayState.enabled = false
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
        val (_, peerAPub) = NostrCrypto.generateKeyPair()
        val (_, peerBPub) = NostrCrypto.generateKeyPair()
        val (ephemeralPriv, ephemeralPub) = NostrCrypto.generateKeyPair()

        val subscribedPubkeys = mutableListOf<List<String>>()
        var unsubCalls = 0
        val sentFrames = mutableListOf<Triple<String, ByteArray, Boolean>>()

        val gw = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        gw.relaysConnected = { true }
        // peerA is verified nearby; peerB only announced multi-hop (not verified nearby).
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
        gw.sendCarrierToPeer = { target, payload, allowFallback ->
            sentFrames += Triple(target, payload, allowFallback)
            true
        }

        // Neither peer asked yet (online nearby peers must not leak or push DMs over BLE).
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
        assertTrue(sentFrames.isEmpty())

        // peerA sends directed DM_DOWNLINK_REQUEST (0x15) -> gateway subscribes [peerAPub] and delivers.
        val dmReqPayload = NostrCarrierPacket.forDmDownlinkRequest().encode()!!
        // Unverified / non-nearby peerB cannot trigger subscription.
        assertFalse(gw.handleMeshCarrier(dmReqPayload, "peerB", directedToUs = true))
        assertTrue(subscribedPubkeys.isEmpty())

        assertTrue(gw.handleMeshCarrier(dmReqPayload, "peerA", directedToUs = true))
        assertEquals(listOf(listOf(peerAPub)), subscribedPubkeys)

        // Valid gift-wrap addressed to peerA now delivers directed (never broadcast, no mesh fallback).
        assertTrue(gw.onGatewayGiftWrapEvent(validDmForA))
        assertEquals(1, sentFrames.size)
        assertEquals("peerA", sentFrames[0].first)
        assertFalse(sentFrames[0].third)
        val decoded = NostrCarrierPacket.decode(sentFrames[0].second)!!
        assertEquals(NostrCarrierPacket.Direction.ACCOUNT_DOWNLINK_DM, decoded.direction)
        assertEquals(validDmForA.id, NostrEvent.fromJsonString(decoded.eventJson!!.toString(Charsets.UTF_8))!!.id)

        // Repeat relay delivery to peerA is deduped.
        assertFalse(gw.onGatewayGiftWrapEvent(validDmForA))
        assertEquals(1, sentFrames.size)

        // Gift-wrap addressed to non-nearby peerB is ignored.
        val dmForB = signedEvent(
            kind = NostrKind.GIFT_WRAP,
            privHex = ephemeralPriv,
            pubHex = ephemeralPub,
            createdAt = nowSec.toInt() - 200,
            content = "for-b",
            tags = listOf(listOf("p", peerBPub))
        )
        assertFalse(gw.onGatewayGiftWrapEvent(dmForB))
        assertEquals(1, sentFrames.size)

        // Forged gift-wrap signature for peerA is dropped.
        val forged = validDmForA.copy(content = "tampered")
        assertFalse(gw.onGatewayGiftWrapEvent(forged))
        assertEquals(1, sentFrames.size)

        // After 10 minutes without renewal, peerA's lease expires and gateway unsubscribes.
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
        assertEquals(1, sentFrames.size)
    }

    @Test
    fun `offline phone sends DM downlink request roughly every 2 minutes and uplink renews lease`() {
        var nowSec = 1_750_000_000L
        val (peerPriv, peerPub) = NostrCrypto.generateKeyPair()
        val requestedPayloads = mutableListOf<ByteArray>()

        val offlinePhone = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L }).apply {
            relaysConnected = { false }
            availableGatewayPeers = { listOf("gw1") }
            sendCarrierToPeer = { _, payload, allowFallback ->
                assertFalse(allowFallback)
                requestedPayloads += payload
                true
            }
        }

        // Sends initially while offline, throttles before 2m, sends again after 2m.
        assertTrue(offlinePhone.requestDmDownlinkIfOffline())
        assertEquals(1, requestedPayloads.size)
        assertEquals(
            NostrCarrierPacket.Direction.DM_DOWNLINK_REQUEST,
            NostrCarrierPacket.decode(requestedPayloads.single())!!.direction
        )
        nowSec += 60L
        assertFalse(offlinePhone.requestDmDownlinkIfOffline())
        nowSec += 61L
        assertTrue(offlinePhone.requestDmDownlinkIfOffline())
        assertEquals(2, requestedPayloads.size)

        // Accepted uplink on gateway also grants/renews DM downlink lease for verified nearby peer.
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
        val uplinkPayload = NostrCarrierPacket.forEvent(
            NostrCarrierPacket.Direction.ACCOUNT_UPLINK,
            note.toJsonString().toByteArray(Charsets.UTF_8)
        )!!.encode()!!
        assertTrue(gw.handleMeshCarrier(uplinkPayload, "peer1", directedToUs = true))
        assertEquals(listOf(listOf(peerPub)), subs)
    }

    @Test
    fun `offline receiver verifies Schnorr signature on downlink DM and blocks broadcast or wrong recipient`() {
        val nowSec = 1_750_000_000L
        val (_, selfPub) = NostrCrypto.generateKeyPair()
        val (_, otherPub) = NostrCrypto.generateKeyPair()
        val (ephemeralPriv, ephemeralPub) = NostrCrypto.generateKeyPair()

        val deliveredDms = mutableListOf<NostrEvent>()
        val phone = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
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
        val validPayload = NostrCarrierPacket.forEvent(
            NostrCarrierPacket.Direction.ACCOUNT_DOWNLINK_DM,
            validDm.toJsonString().toByteArray(Charsets.UTF_8)
        )!!.encode()!!

        // Broadcast ACCOUNT_DOWNLINK_DM must be rejected (directed only).
        assertFalse(phone.handleMeshCarrier(validPayload, "gw", directedToUs = false))
        assertTrue(deliveredDms.isEmpty())

        // Altered payload / bad Schnorr signature must fail verification.
        val forgedDm = validDm.copy(content = "evil-tamper")
        val forgedPayload = NostrCarrierPacket.forEvent(
            NostrCarrierPacket.Direction.ACCOUNT_DOWNLINK_DM,
            forgedDm.toJsonString().toByteArray(Charsets.UTF_8)
        )!!.encode()!!
        assertFalse(phone.handleMeshCarrier(forgedPayload, "gw", directedToUs = true))
        assertTrue(deliveredDms.isEmpty())

        // Wrong p-tag recipient rejected.
        val wrongRecipientDm = signedEvent(
            kind = NostrKind.GIFT_WRAP,
            privHex = ephemeralPriv,
            pubHex = ephemeralPub,
            createdAt = nowSec.toInt() - 100,
            content = "other",
            tags = listOf(listOf("p", otherPub))
        )
        val wrongPayload = NostrCarrierPacket.forEvent(
            NostrCarrierPacket.Direction.ACCOUNT_DOWNLINK_DM,
            wrongRecipientDm.toJsonString().toByteArray(Charsets.UTF_8)
        )!!.encode()!!
        assertFalse(phone.handleMeshCarrier(wrongPayload, "gw", directedToUs = true))
        assertTrue(deliveredDms.isEmpty())

        // Missing p-tag must fail closed.
        val missingPTagDm = signedEvent(
            kind = NostrKind.GIFT_WRAP,
            privHex = ephemeralPriv,
            pubHex = ephemeralPub,
            createdAt = nowSec.toInt() - 100,
            content = "no-p-tag",
            tags = emptyList()
        )
        val missingPTagPayload = NostrCarrierPacket.forEvent(
            NostrCarrierPacket.Direction.ACCOUNT_DOWNLINK_DM,
            missingPTagDm.toJsonString().toByteArray(Charsets.UTF_8)
        )!!.encode()!!
        assertFalse(phone.handleMeshCarrier(missingPTagPayload, "gw", directedToUs = true))
        assertTrue(deliveredDms.isEmpty())

        // Missing local account pubkey must fail closed (never accept when expectedSelfPub == null).
        phone.localNostrPubkeyHex = { null }
        assertFalse(phone.handleMeshCarrier(validPayload, "gw", directedToUs = true))
        assertTrue(deliveredDms.isEmpty())
        phone.localNostrPubkeyHex = { selfPub }

        // Valid directed DM passes signature verification and is delivered once.
        assertTrue(phone.handleMeshCarrier(validPayload, "gw", directedToUs = true))
        assertEquals(1, deliveredDms.size)
        assertEquals(validDm.id, deliveredDms[0].id)
    }

    @Test
    fun `offline feed pull caps at 50 authors and 50 notes, directed only, with per-peer rate limit`() {
        val nowSec = 1_750_000_000L
        val followedPairs = (1..75).map { NostrCrypto.generateKeyPair() }
        val followedPubs = followedPairs.map { it.second }

        val sentToGateway = mutableListOf<ByteArray>()
        val offlinePhone = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        offlinePhone.relaysConnected = { false }
        offlinePhone.availableGatewayPeers = { listOf("gw1") }
        offlinePhone.feedFollowAuthors = { followedPubs }
        offlinePhone.feedNewestPostSeconds = { nowSec - 3600L }
        offlinePhone.sendCarrierToPeer = { _, payload, allowFallback ->
            assertFalse(allowFallback)
            sentToGateway += payload
            true
        }

        assertTrue(offlinePhone.requestFeedRefreshViaMesh())
        assertEquals(1, sentToGateway.size)
        val reqCarrier = NostrCarrierPacket.decode(sentToGateway.single())!!
        assertEquals(NostrCarrierPacket.Direction.FEED_PULL_REQUEST, reqCarrier.direction)
        val req = reqCarrier.feedRequest!!
        assertEquals(50, req.authors.size)
        assertEquals(50, req.limit)
        assertEquals(nowSec - 3600L, req.sinceSeconds)

        // Gateway responds directed to verified nearby peer and enforces 50-note + per-peer caps.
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
        val gwSent = mutableListOf<Pair<String, ByteArray>>()
        val gw = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        gw.isPeerVerifiedNearby = { it == "offline1" }
        gw.fetchFeedForPull = { _, _, _, onResult -> onResult(eightyNotes) }
        gw.sendCarrierToPeer = { peer, payload, allowFallback ->
            assertFalse(allowFallback)
            gwSent += peer to payload
            true
        }

        // Stranger / unverified peer pull request rejected.
        assertFalse(gw.handleMeshCarrier(sentToGateway.single(), "unverifiedPeer", directedToUs = true))
        assertEquals(0, gwSent.size)

        // Broadcast pull request rejected.
        assertFalse(gw.handleMeshCarrier(sentToGateway.single(), "offline1", directedToUs = false))
        assertEquals(0, gwSent.size)

        // Verified nearby peer gets at most 50 notes directed back.
        assertTrue(gw.handleMeshCarrier(sentToGateway.single(), "offline1", directedToUs = true))
        assertEquals(50, gwSent.size)
        assertTrue(gwSent.all { it.first == "offline1" })
        assertTrue(
            gwSent.all {
                NostrCarrierPacket.decode(it.second)!!.direction == NostrCarrierPacket.Direction.FEED_PULL_RESPONSE
            }
        )

        // Per-peer downlink cap (60/min) + pull request rate limit (3/min) block flooding.
        val secondReqPayload = NostrCarrierPacket.forFeedPullRequest(
            authors = listOf(authorPub),
            sinceSeconds = nowSec - 3600L,
            limit = 50
        )!!.encode()!!
        // Request #2 hits the 60/min downlink event ceiling after 10 more events (50 + 10 = 60).
        assertTrue(gw.handleMeshCarrier(secondReqPayload, "offline1", directedToUs = true))
        assertEquals(60, gwSent.size)
        // Request #3 sends 0 because downlink events budget is exhausted, request #4 is rejected at pull-request rate cap.
        assertTrue(gw.handleMeshCarrier(secondReqPayload, "offline1", directedToUs = true))
        assertEquals(60, gwSent.size)
        assertFalse(gw.handleMeshCarrier(secondReqPayload, "offline1", directedToUs = true))
    }

    @Test
    fun `offline receiver verifies feed event signatures before storing into FeedDatabase`() {
        val nowSec = (System.currentTimeMillis() / 1000L)
        val (authorPriv, authorPub) = NostrCrypto.generateKeyPair()
        val feedDb = FeedDatabase.getInstance(app)

        val validNote = signedEvent(
            kind = NostrKind.TEXT_NOTE,
            privHex = authorPriv,
            pubHex = authorPub,
            createdAt = (nowSec - 30).toInt(),
            content = "Verified offline feed note"
        )
        val forgedNote = validNote.copy(content = "Tampered offline feed note")
        val validProfile = signedEvent(
            kind = NostrKind.METADATA,
            privHex = authorPriv,
            pubHex = authorPub,
            createdAt = (nowSec - 60).toInt(),
            content = """{"name":"Alice Mesh"}"""
        )

        val receiver = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        receiver.deliverDownlinkFeedEvent = { ev -> FeedNetwork.ingestGatewayEvent(app, ev) }

        val forgedResp = NostrCarrierPacket.forEvent(
            NostrCarrierPacket.Direction.FEED_PULL_RESPONSE,
            forgedNote.toJsonString().toByteArray(Charsets.UTF_8)
        )!!.encode()!!
        assertFalse(receiver.handleMeshCarrier(forgedResp, "gw", directedToUs = true))
        assertTrue(feedDb.getCachedPosts(50).isEmpty())
        assertTrue(FeedNetwork.posts.value.isEmpty())

        val validResp = NostrCarrierPacket.forEvent(
            NostrCarrierPacket.Direction.FEED_PULL_RESPONSE,
            validNote.toJsonString().toByteArray(Charsets.UTF_8)
        )!!.encode()!!
        val profileResp = NostrCarrierPacket.forEvent(
            NostrCarrierPacket.Direction.FEED_PULL_RESPONSE,
            validProfile.toJsonString().toByteArray(Charsets.UTF_8)
        )!!.encode()!!

        assertTrue(receiver.handleMeshCarrier(validResp, "gw", directedToUs = true))
        assertTrue(receiver.handleMeshCarrier(profileResp, "gw", directedToUs = true))

        val cachedPosts = feedDb.getCachedPosts(50)
        assertEquals(1, cachedPosts.size)
        assertEquals("Verified offline feed note", cachedPosts[0].text)
        assertEquals(1, FeedNetwork.posts.value.size)
        assertNotNull(feedDb.getProfileEvent(authorPub))
        assertEquals("Alice Mesh", FeedNetwork.profiles.value[authorPub]?.name)
    }

    @Test
    fun `verified nearby peer connect triggers feed pull request while offline`() {
        val nowSec = 1_750_000_000L
        val (_, authorPub) = NostrCrypto.generateKeyPair()
        val latch = java.util.concurrent.CountDownLatch(1)
        val captured = java.util.concurrent.CopyOnWriteArrayList<Pair<String, NostrCarrierPacket.Direction>>()

        val offlinePhone = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        offlinePhone.relaysConnected = { false }
        offlinePhone.kaspaOnline = { true }
        offlinePhone.availableGatewayPeers = { listOf("gw1") }
        offlinePhone.feedFollowAuthors = { listOf(authorPub) }
        offlinePhone.feedNewestPostSeconds = { nowSec - 1800L }
        offlinePhone.sendCarrierToPeer = { peerId, payload, allowFallback ->
            assertFalse(allowFallback)
            val decoded = NostrCarrierPacket.decode(payload)
            if (decoded != null) {
                captured += peerId to decoded.direction
                if (decoded.direction == NostrCarrierPacket.Direction.FEED_PULL_REQUEST) {
                    latch.countDown()
                }
            }
            true
        }

        offlinePhone.onVerifiedNearbyPeerConnected("gw1")
        assertTrue(
            "expected FEED_PULL_REQUEST to preferred gateway peer",
            latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        )
        assertTrue(captured.any { it.first == "gw1" && it.second == NostrCarrierPacket.Direction.FEED_PULL_REQUEST })
    }

    @Test
    fun `feed pull burst does not starve DM downlink bucket and duplicate feed responses clear gateway silence`() {
        var nowMs = 1_750_000_000_000L
        val nowSec = nowMs / 1000L
        val (authorPriv, authorPub) = NostrCrypto.generateKeyPair()
        val (ephemeralPriv, ephemeralPub) = NostrCrypto.generateKeyPair()
        val (_, peerPub) = NostrCrypto.generateKeyPair()

        // Exhaust feed pull downlink bucket (60 events/min) then verify a DM downlink still delivers.
        val seventyNotes = (1..70).map { idx ->
            signedEvent(
                kind = NostrKind.TEXT_NOTE,
                privHex = authorPriv,
                pubHex = authorPub,
                createdAt = (nowSec - 100 + idx).toInt(),
                content = "feed note $idx"
            )
        }
        val gwSent = mutableListOf<NostrCarrierPacket.Direction>()
        var onRelayDm: ((NostrEvent) -> Unit)? = null
        val gw = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowMs }).apply {
            relaysConnected = { true }
            isPeerVerifiedNearby = { it == "offline1" }
            verifiedNearbyAccountPeers = { listOf(GatewayService.VerifiedNearbyAccountPeer("offline1", peerPub)) }
            fetchFeedForPull = { _, _, _, onResult -> onResult(seventyNotes) }
            subscribeGiftWrapsForPubkeys = { _, _, onEvent -> onRelayDm = onEvent }
            sendCarrierToPeer = { _, payload, _ ->
                NostrCarrierPacket.decode(payload)?.let { gwSent += it.direction }
                true
            }
        }
        val pullReq = NostrCarrierPacket.forFeedPullRequest(
            authors = listOf(authorPub),
            sinceSeconds = nowSec - 3600L,
            limit = 50
        )!!.encode()!!
        assertTrue(gw.handleMeshCarrier(pullReq, "offline1", directedToUs = true))
        assertTrue(gw.handleMeshCarrier(pullReq, "offline1", directedToUs = true))
        assertEquals(60, gwSent.count { it == NostrCarrierPacket.Direction.FEED_PULL_RESPONSE })

        // Even with feed bucket exhausted, DM downlink uses its own bucket and delivers immediately.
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
        assertEquals(1, gwSent.count { it == NostrCarrierPacket.Direction.ACCOUNT_DOWNLINK_DM })

        // Duplicate FEED_PULL_RESPONSE still marks the gateway responsive so it is not flagged silent.
        val offlineSentTargets = mutableListOf<String>()
        val offlinePhone = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowMs }).apply {
            relaysConnected = { false }
            availableGatewayPeers = { listOf("gw1", "gw2") }
            feedFollowAuthors = { listOf(authorPub) }
            feedNewestPostSeconds = { nowSec - 3600L }
            sendCarrierToPeer = { peerId, _, _ ->
                offlineSentTargets += peerId
                true
            }
        }
        val respPacket = NostrCarrierPacket.forEvent(
            NostrCarrierPacket.Direction.FEED_PULL_RESPONSE,
            seventyNotes.first().toJsonString().toByteArray(Charsets.UTF_8)
        )!!.encode()!!

        // First pull + response -> gw1 responds
        assertTrue(offlinePhone.requestFeedRefreshViaMesh())
        assertTrue(offlinePhone.handleMeshCarrier(respPacket, "gw1", directedToUs = true))

        // Second pull after cooldown -> gw1 returns duplicate event -> must still clear silence timer
        nowMs += GatewayDownlinkController.Limits.FEED_PULL_REQUEST_COOLDOWN_MS + 1_000L
        assertTrue(offlinePhone.requestFeedRefreshViaMesh())
        assertTrue(offlinePhone.handleMeshCarrier(respPacket, "gw1", directedToUs = true))

        // Advance past SENDER_RETRY_COOLDOWN_MS: gw1 must STILL be chosen (not marked silent).
        nowMs += GatewayService.Limits.SENDER_RETRY_COOLDOWN_MS + 5_000L
        assertTrue(offlinePhone.requestFeedRefreshViaMesh())
        assertEquals(listOf("gw1", "gw1", "gw1"), offlineSentTargets)
    }

    @Test
    fun `online receiver accepts BLE ACCOUNT_DOWNLINK_DM and transient delivery failure does not poison dedup`() {
        val nowSec = 1_750_000_000L
        val (_, selfPub) = NostrCrypto.generateKeyPair()
        val (ephemeralPriv, ephemeralPub) = NostrCrypto.generateKeyPair()

        var allowDeliver = false
        val delivered = mutableListOf<NostrEvent>()
        val onlineReceiver = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L }).apply {
            relaysConnected = { true }
            kaspaOnline = { true }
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
        val carrierPayload = NostrCarrierPacket.forEvent(
            NostrCarrierPacket.Direction.ACCOUNT_DOWNLINK_DM,
            paymentNoticeDm.toJsonString().toByteArray(Charsets.UTF_8)
        )!!.encode()!!

        // First attempt returns false (e.g. identity not ready): must NOT poison inboundDownlinkIds.
        assertFalse(onlineReceiver.handleMeshCarrier(carrierPayload, "offlineSenderPeer", directedToUs = true))
        assertTrue(delivered.isEmpty())

        // Retry of the exact same gift wrap succeeds once receiver is ready, even while receiver is online.
        allowDeliver = true
        assertTrue(onlineReceiver.handleMeshCarrier(carrierPayload, "offlineSenderPeer", directedToUs = true))
        assertEquals(listOf(paymentNoticeDm.id), delivered.map { it.id })

        // Subsequent BLE confirmation retry of the same gift wrap is cleanly deduplicated.
        assertTrue(onlineReceiver.handleMeshCarrier(carrierPayload, "offlineSenderPeer", directedToUs = true))
        assertEquals(1, delivered.size)
    }
}
