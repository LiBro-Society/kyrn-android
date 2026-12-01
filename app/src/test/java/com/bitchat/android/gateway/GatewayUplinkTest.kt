package com.bitchat.android.gateway

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.model.LocalGatewayState
import com.bitchat.android.model.PeerCapabilities
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.protocol.NostrCarrierPacket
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GatewayUplinkTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        FeedDatabase.getInstance(app).wipeAll()
        GatewayDatabase.getInstance(app).clearAll()
        GatewayPreferences.resetForPanic(app)
        GatewayPreferences.init(app)
    }

    @After
    fun tearDown() {
        GatewayPreferences.onToggleChanged = null
        GatewayService.shared.setEnabled(true)
        FeedDatabase.getInstance(app).wipeAll()
        GatewayDatabase.getInstance(app).clearAll()
        GatewayPreferences.resetForPanic(app)
        LocalGatewayState.enabled = false
    }

    private fun newKeyPair(): Pair<String, String> = NostrCrypto.generateKeyPair()

    private fun signedEvent(
        kind: Int,
        privHex: String,
        pubHex: String,
        createdAt: Int = 1_750_000_000,
        content: String = "hello mesh",
        tags: List<List<String>> = emptyList()
    ): NostrEvent = NostrEvent(
        pubkey = pubHex,
        createdAt = createdAt,
        kind = kind,
        tags = tags,
        content = content
    ).sign(privHex)

    private fun carrierUplink(event: NostrEvent): ByteArray =
        NostrCarrierPacket.forEvent(
            direction = NostrCarrierPacket.Direction.ACCOUNT_UPLINK,
            eventJson = event.toJsonString().toByteArray(Charsets.UTF_8)
        )!!.encode()!!

    @Test
    fun `accepts all allowed uplink kinds and drops unsupported kinds before signature check`() {
        val nowSec = 1_750_000_000L
        var sigChecks = 0
        val published = mutableListOf<NostrEvent>()
        val (peerPriv, peerPub) = newKeyPair()
        val (ephemeralPriv, ephemeralPub) = newKeyPair()

        val svc = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        svc.signatureVerifier = { sigChecks++; it.isValidSignature() }
        svc.isPeerVerified = { it == "peer1" }
        svc.boundNostrPubkeyHex = { if (it == "peer1") peerPub else null }
        svc.relaysConnected = { true }
        svc.publishToRelays = { ev -> published += ev; listOf("wss://relay.example") }

        val allowedNonGift = listOf(
            NostrKind.METADATA,
            NostrKind.TEXT_NOTE,
            NostrKind.CONTACTS,
            NostrKind.DELETION,
            NostrKind.REPOST,
            NostrKind.REACTION,
            NostrKind.KASPA_TIP_RECEIPT,
            NostrKind.RELAY_LIST
        )
        allowedNonGift.forEachIndexed { idx, kind ->
            val ev = signedEvent(kind, peerPriv, peerPub, createdAt = nowSec.toInt() - idx, content = "ok-$kind")
            assertTrue(svc.handleMeshCarrier(carrierUplink(ev), "peer1", directedToUs = true))
        }

        // Kind 1059 gift-wrap uses an ephemeral throwaway pubkey (!= peer's 0xE2 key) and must pass.
        val gift = signedEvent(NostrKind.GIFT_WRAP, ephemeralPriv, ephemeralPub, createdAt = nowSec.toInt() - 600)
        assertTrue(svc.handleMeshCarrier(carrierUplink(gift), "peer1", directedToUs = true))

        assertEquals(9, published.size)
        val checksBeforeDisallowed = sigChecks

        // Disallowed kinds must be dropped before paying for Schnorr verification.
        for (badKind in listOf(NostrKind.EPHEMERAL_EVENT, NostrKind.GEOHASH_PRESENCE, 4, NostrKind.DIRECT_MESSAGE, 9999)) {
            val ev = signedEvent(badKind, peerPriv, peerPub, createdAt = nowSec.toInt(), content = "bad-$badKind")
            svc.handleMeshCarrier(carrierUplink(ev), "peer1", directedToUs = true)
        }
        assertEquals(9, published.size)
        assertEquals(checksBeforeDisallowed, sigChecks)
    }

    @Test
    fun `enforces 0xE2 pubkey binding except kind 1059 and rejects unverified 1059 depositors`() {
        val nowSec = 1_750_000_000L
        var sigChecks = 0
        val published = mutableListOf<NostrEvent>()
        val (peerPriv, peerPub) = newKeyPair()
        val (otherPriv, otherPub) = newKeyPair()

        val svc = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        svc.signatureVerifier = { sigChecks++; it.isValidSignature() }
        svc.isPeerVerified = { it == "peer1" }
        svc.boundNostrPubkeyHex = { if (it == "peer1") peerPub else null }
        svc.relaysConnected = { true }
        svc.publishToRelays = { ev -> published += ev; listOf("wss://r1.example") }

        // Kind 1 signed by throwaway key (!= peer1's 0xE2) is dropped BEFORE Schnorr check.
        val mismatchedNote = signedEvent(NostrKind.TEXT_NOTE, otherPriv, otherPub, createdAt = nowSec.toInt())
        svc.handleMeshCarrier(carrierUplink(mismatchedNote), "peer1", directedToUs = true)
        assertEquals(0, published.size)
        assertEquals(0, sigChecks)

        // Same peer's kind 1 signed by matching 0xE2 key passes.
        val boundNote = signedEvent(NostrKind.TEXT_NOTE, peerPriv, peerPub, createdAt = nowSec.toInt())
        svc.handleMeshCarrier(carrierUplink(boundNote), "peer1", directedToUs = true)
        assertEquals(1, published.size)
        assertEquals(1, sigChecks)

        // Unverified peer cannot deposit even kind 1059.
        val unknownGift = signedEvent(NostrKind.GIFT_WRAP, otherPriv, otherPub, createdAt = nowSec.toInt())
        svc.handleMeshCarrier(carrierUplink(unknownGift), "stranger", directedToUs = true)
        assertEquals(1, published.size)
        assertEquals(1, sigChecks)
    }

    @Test
    fun `consumes per-depositor rate token before Schnorr verify to stop signature DoS`() {
        val nowSec = 1_750_000_000L
        var sigChecks = 0
        val (_, peerPub) = newKeyPair()

        val svc = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        svc.signatureVerifier = { sigChecks++; false }
        svc.isPeerVerified = { true }
        svc.boundNostrPubkeyHex = { peerPub }
        svc.relaysConnected = { true }

        // Flood 15 distinct forged-signature events in one minute: rate limit is 10/min/depositor,
        // so only 10 Schnorr checks should execute and events 11..15 drop on rate limit first.
        repeat(15) { i ->
            val fake = NostrEvent(
                id = "%064x".format(i + 1),
                pubkey = peerPub,
                createdAt = nowSec.toInt(),
                kind = NostrKind.TEXT_NOTE,
                tags = emptyList(),
                content = "forged-$i",
                sig = "00".repeat(64)
            )
            svc.handleMeshCarrier(carrierUplink(fake), "flooder", directedToUs = true)
        }
        assertEquals(GatewayService.Limits.UPLINK_EVENTS_PER_MIN_PER_DEPOSITOR, sigChecks)
    }

    @Test
    fun `accepts events up to 7 days old and drops older or far-future events`() {
        val nowSec = 1_750_000_000L
        var sigChecks = 0
        val published = mutableListOf<NostrEvent>()
        val (peerPriv, peerPub) = newKeyPair()

        val svc = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        svc.signatureVerifier = { sigChecks++; it.isValidSignature() }
        svc.isPeerVerified = { true }
        svc.boundNostrPubkeyHex = { peerPub }
        svc.relaysConnected = { true }
        svc.publishToRelays = { ev -> published += ev; listOf("wss://r1.example") }

        val tooOld = signedEvent(
            NostrKind.TEXT_NOTE,
            peerPriv,
            peerPub,
            createdAt = (nowSec - GatewayService.Limits.MAX_EVENT_AGE_SECONDS - 1).toInt(),
            content = "too old"
        )
        val farFuture = signedEvent(
            NostrKind.TEXT_NOTE,
            peerPriv,
            peerPub,
            createdAt = (nowSec + GatewayService.Limits.MAX_FUTURE_SKEW_SECONDS + 1).toInt(),
            content = "future"
        )
        svc.handleMeshCarrier(carrierUplink(tooOld), "peer1", directedToUs = true)
        svc.handleMeshCarrier(carrierUplink(farFuture), "peer1", directedToUs = true)
        assertEquals(0, published.size)
        assertEquals(0, sigChecks)

        val sixDaysOld = signedEvent(
            NostrKind.TEXT_NOTE,
            peerPriv,
            peerPub,
            createdAt = (nowSec - 6L * 24L * 3600L).toInt(),
            content = "offline note"
        )
        svc.handleMeshCarrier(carrierUplink(sixDaysOld), "peer1", directedToUs = true)
        assertEquals(1, published.size)
    }

    @Test
    fun `loop prevention blocks re-uplink of carrier-learned and already-published events`() {
        val nowSec = 1_750_000_000L
        val published = mutableListOf<NostrEvent>()
        val sentUplinks = mutableListOf<ByteArray>()
        val (peerPriv, peerPub) = newKeyPair()

        val svc = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        svc.signatureVerifier = { it.isValidSignature() }
        svc.isPeerVerified = { true }
        svc.boundNostrPubkeyHex = { peerPub }
        svc.relaysConnected = { true }
        svc.publishToRelays = { ev -> published += ev; listOf("wss://r1.example") }

        val fromMesh = signedEvent(NostrKind.TEXT_NOTE, peerPriv, peerPub, createdAt = nowSec.toInt(), content = "downlink")
        svc.recordDownlinkEventSeen(fromMesh.id)
        svc.handleMeshCarrier(carrierUplink(fromMesh), "peer1", directedToUs = true)
        assertEquals(0, published.size)

        // Same carrier-learned event on local outbox must not be sent back to a gateway either.
        svc.relaysConnected = { false }
        svc.availableGatewayPeers = { listOf("gw1") }
        svc.pendingOutboxEvents = { listOf(GatewayService.OutboxCandidate(fromMesh)) }
        svc.sendCarrierToPeer = { _, payload, _ -> sentUplinks += payload; true }
        assertEquals(0, svc.uplinkPendingOutbox())
        assertEquals(0, sentUplinks.size)
    }

    @Test
    fun `enforces queue caps of 20 total and 5 per depositor in SQLite store`() {
        val nowMs = 1_750_000_000_000L
        val db = GatewayDatabase.getInstance(app)

        val keysByPeer = (1..6).associate { "peer$it" to newKeyPair() }
        val svc = GatewayService(storage = db, clockMs = { nowMs })
        svc.signatureVerifier = { it.isValidSignature() }
        svc.isPeerVerified = { true }
        svc.boundNostrPubkeyHex = { peer -> keysByPeer[peer]?.second }
        svc.relaysConnected = { false }

        // Depositor 1 sends 7 valid events: cap 5 per depositor rejects #6 and #7.
        val (p1Priv, p1Pub) = keysByPeer.getValue("peer1")
        repeat(7) { idx ->
            val ev = signedEvent(NostrKind.TEXT_NOTE, p1Priv, p1Pub, createdAt = (nowMs / 1000L).toInt() - idx, content = "p1-$idx")
            svc.handleMeshCarrier(carrierUplink(ev), "peer1", directedToUs = true)
        }
        assertEquals(5, db.countForDepositor("peer1"))

        // Remaining 5 depositors each send 4 (= 20 new, 25 total across queue): total capped at 20, oldest evicted.
        for (p in 2..6) {
            val (priv, pub) = keysByPeer.getValue("peer$p")
            repeat(4) { idx ->
                val ev = signedEvent(NostrKind.TEXT_NOTE, priv, pub, createdAt = (nowMs / 1000L).toInt() - idx, content = "p$p-$idx")
                svc.handleMeshCarrier(carrierUplink(ev), "peer$p", directedToUs = true)
            }
        }
        assertEquals(GatewayService.Limits.MAX_QUEUED_UPLINKS, db.countTotal())
        // Earliest 5 items belonged to peer1 and were evicted oldest-first.
        assertEquals(0, db.countForDepositor("peer1"))
    }

    @Test
    fun `offline sender gets Sent via a nearby phone ACK while event remains in outbox until online`() {
        val nowSec = 1_750_000_000L
        val feedDb = FeedDatabase.getInstance(app)
        val gatewayDb = GatewayDatabase.getInstance(app)
        val (senderPriv, senderPub) = newKeyPair()

        val note = signedEvent(NostrKind.TEXT_NOTE, senderPriv, senderPub, createdAt = nowSec.toInt(), content = "posted offline")
        feedDb.enqueuePublish(note, queuedAtMs = nowSec * 1000L)

        // Two isolated instances: offline sender and online gateway connected by in-memory packet pipe.
        lateinit var senderSvc: GatewayService
        lateinit var gatewaySvc: GatewayService

        val relayedToInternet = mutableListOf<NostrEvent>()
        gatewaySvc = GatewayService(storage = gatewayDb, clockMs = { nowSec * 1000L }).apply {
            isPeerVerified = { it == "sender" }
            boundNostrPubkeyHex = { if (it == "sender") senderPub else null }
            relaysConnected = { true }
            publishToRelays = { ev -> relayedToInternet += ev; listOf("wss://relay.damus.io", "wss://relay.primal.net") }
            sendCarrierToPeer = { peerId, payload, _ ->
                if (peerId == "sender") senderSvc.handleMeshCarrier(payload, "gwPeer", directedToUs = true) else false
            }
        }

        senderSvc = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L }).apply {
            relaysConnected = { false }
            availableGatewayPeers = { listOf("gwPeer") }
            pendingOutboxEvents = {
                feedDb.getPendingPublishes(senderPub).map {
                    GatewayService.OutboxCandidate(it.event, it.heldConflict, it.viaGatewayPeerId)
                }
            }
            markOutboxSentViaGateway = { id, gw -> feedDb.markSentViaGateway(id, gw) }
            sendCarrierToPeer = { peerId, payload, _ ->
                if (peerId == "gwPeer") gatewaySvc.handleMeshCarrier(payload, "sender", directedToUs = true) else false
            }
        }

        assertEquals(1, senderSvc.uplinkPendingOutbox())
        assertEquals(1, relayedToInternet.size)

        // Gateway receives OK from relay -> directed ACCOUNT_UPLINK_ACK flows back to offline phone.
        gatewaySvc.reportRelayOk(note.id, "wss://relay.damus.io", accepted = true, message = "")

        val pendingAfterAck = feedDb.getPendingPublishes(senderPub).single()
        assertTrue("ACK must mark Sent via a nearby phone", pendingAfterAck.sentViaGateway)
        assertEquals("gwPeer", pendingAfterAck.viaGatewayPeerId)
        assertEquals(note.id, pendingAfterAck.event.id)

        // Turning off sender's own gateway switch drops only gateway queue, never sender's own outbox.
        senderSvc.setEnabled(false)
        assertEquals(1, feedDb.getPendingPublishes(senderPub).size)

        // When sender later comes online and two relays confirm its own publish, outbox item clears.
        feedDb.recordRelayOk(note.id, "wss://relay.damus.io", accepted = true, message = "duplicate:")
        assertEquals(1, feedDb.getPendingPublishes(senderPub).size)
        feedDb.recordRelayOk(note.id, "wss://relay.primal.net", accepted = true, message = "")
        assertTrue(feedDb.getPendingPublishes(senderPub).isEmpty())
    }

    @Test
    fun `turning gateway switch off defaults to on, withdraws capability and queue, and keeps user outbox`() {
        val nowMs = 1_750_000_000_000L
        val feedDb = FeedDatabase.getInstance(app)
        val gwDb = GatewayDatabase.getInstance(app)
        val (userPriv, userPub) = newKeyPair()
        val (otherPriv, otherPub) = newKeyPair()

        // Default is ON, advertising ACCOUNT_GATEWAY (bit 32) and NOT upstream bitchat GATEWAY (bit 2).
        assertTrue(GatewayPreferences.isEnabled)
        assertTrue(LocalGatewayState.enabled)
        assertTrue(PeerCapabilities.currentLocal().contains(PeerCapabilities.ACCOUNT_GATEWAY))
        assertFalse(PeerCapabilities.currentLocal().contains(PeerCapabilities.GATEWAY))

        // Peer eligibility: iOS-style bit 2 only, or unbound peer, is never picked.
        assertFalse(GatewayService.isEligibleGatewayPeer(PeerCapabilities.GATEWAY, "a".repeat(64), true))
        assertFalse(GatewayService.isEligibleGatewayPeer(PeerCapabilities.ACCOUNT_GATEWAY, null, true))
        assertTrue(GatewayService.isEligibleGatewayPeer(PeerCapabilities.ACCOUNT_GATEWAY, "a".repeat(64), true))

        // User's own outbox item sits in FeedDatabase.
        val ownPost = signedEvent(NostrKind.TEXT_NOTE, userPriv, userPub, createdAt = (nowMs / 1000L).toInt(), content = "my post")
        feedDb.enqueuePublish(ownPost, queuedAtMs = nowMs)

        // Third-party queued item sits in GatewayDatabase.
        val peerPost = signedEvent(NostrKind.TEXT_NOTE, otherPriv, otherPub, createdAt = (nowMs / 1000L).toInt(), content = "peer post")
        assertTrue(gwDb.enqueue("otherPeer", peerPost, nowMs, 20, 5))
        assertEquals(1, gwDb.countTotal())

        GatewayService.shared.attach(app)
        var announcedOff: Boolean? = null
        GatewayPreferences.onToggleChanged = { enabled -> announcedOff = enabled }

        GatewayPreferences.setEnabled(app, false)

        assertFalse(GatewayPreferences.isEnabled)
        assertFalse(LocalGatewayState.enabled)
        assertFalse(PeerCapabilities.currentLocal().contains(PeerCapabilities.ACCOUNT_GATEWAY))
        assertFalse(PeerCapabilities.currentLocal().contains(PeerCapabilities.GATEWAY))
        assertEquals(false, announcedOff)
        // Third-party queue cleared, user's own outbox untouched.
        assertEquals(0, gwDb.countTotal())
        assertEquals(1, feedDb.getPendingPublishes(userPub).size)
        assertNotNull(feedDb.getPendingPublishes(userPub).firstOrNull { it.event.id == ownPost.id })
        assertNull(gwDb.listUplinks().firstOrNull())
    }

    @Test
    fun `skips silent gateway after cooldown and prefers recently acked gateway`() {
        var nowMs = 1_750_000_000_000L
        val (senderPriv, senderPub) = newKeyPair()
        val note1 = signedEvent(NostrKind.TEXT_NOTE, senderPriv, senderPub, createdAt = (nowMs / 1000L).toInt(), content = "first")
        val note2 = signedEvent(NostrKind.TEXT_NOTE, senderPriv, senderPub, createdAt = (nowMs / 1000L).toInt() + 1, content = "second")
        val sentTargets = mutableListOf<String>()

        val pending = mutableListOf(GatewayService.OutboxCandidate(note1))
        val sender = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowMs }).apply {
            relaysConnected = { false }
            availableGatewayPeers = { listOf("gwSilent", "gwHealthy") }
            pendingOutboxEvents = { pending.toList() }
            sendCarrierToPeer = { peerId, _, _ ->
                sentTargets += peerId
                true
            }
        }

        // First send tries gwSilent. gwSilent does not ACK.
        assertEquals(1, sender.uplinkPendingOutbox())
        assertEquals(listOf("gwSilent"), sentTargets)

        // Before cooldown elapses, retry does not re-send.
        nowMs += GatewayService.Limits.SENDER_RETRY_COOLDOWN_MS - 1_000L
        assertEquals(0, sender.uplinkPendingOutbox())

        // Once silent cooldown elapses, gwSilent is skipped and gwHealthy is tried.
        nowMs += 2_000L
        assertEquals(1, sender.uplinkPendingOutbox())
        assertEquals(listOf("gwSilent", "gwHealthy"), sentTargets)

        // gwHealthy responds with an ACK -> mark pending resolved and record ACK freshness on gwHealthy.
        val ackPayload = NostrCarrierPacket.forUplinkAck(note1.id, accepted = true, detail = "ok")!!.encode()!!
        sender.markOutboxSentViaGateway = { id, gw ->
            val idx = pending.indexOfFirst { it.event.id == id }
            if (idx >= 0) pending[idx] = pending[idx].copy(viaGatewayPeerId = gw)
        }
        assertTrue(sender.handleMeshCarrier(ackPayload, "gwHealthy", directedToUs = true))

        // Next pending event prefers gwHealthy first because it ACKed most recently.
        pending += GatewayService.OutboxCandidate(note2)
        assertEquals(1, sender.uplinkPendingOutbox())
        assertEquals(listOf("gwSilent", "gwHealthy", "gwHealthy"), sentTargets)
    }

    @Test
    fun `accepted account uplink invokes local ingest hook only after binding and signature verify`() {
        val nowSec = 1_750_000_000L
        val (peerPriv, peerPub) = newKeyPair()
        val (otherPriv, otherPub) = newKeyPair()
        val ingested = mutableListOf<NostrEvent>()
        val published = mutableListOf<NostrEvent>()

        val svc = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        svc.signatureVerifier = { it.isValidSignature() }
        svc.isPeerVerified = { it == "peer1" }
        svc.boundNostrPubkeyHex = { if (it == "peer1") peerPub else null }
        svc.relaysConnected = { true }
        svc.publishToRelays = { ev -> published += ev; listOf("wss://r1.example") }
        svc.onAcceptedAccountUplink = { ev -> ingested += ev }

        // Wrong pubkey (not bound to peer1) -> rejected before ingest
        val wrongKeyNote = signedEvent(NostrKind.TEXT_NOTE, otherPriv, otherPub, createdAt = nowSec.toInt(), content = "spoof")
        svc.handleMeshCarrier(carrierUplink(wrongKeyNote), "peer1", directedToUs = true)
        assertEquals(0, ingested.size)

        // Tampered signature -> rejected before ingest
        val validNote = signedEvent(NostrKind.TEXT_NOTE, peerPriv, peerPub, createdAt = nowSec.toInt(), content = "real note")
        val forgedNote = validNote.copy(content = "tampered note")
        svc.handleMeshCarrier(carrierUplink(forgedNote), "peer1", directedToUs = true)
        assertEquals(0, ingested.size)

        // Verified bound note -> ingested locally and published
        assertTrue(svc.handleMeshCarrier(carrierUplink(validNote), "peer1", directedToUs = true))
        assertEquals(1, ingested.size)
        assertEquals(validNote.id, ingested.single().id)
        assertEquals(1, published.size)

        // Offline gateway whose per-depositor queue is full (5) rejects the 6th event without local ingest
        svc.relaysConnected = { false }
        val ingestedBeforeOffline = ingested.size
        repeat(GatewayService.Limits.MAX_QUEUED_UPLINKS_PER_DEPOSITOR) { idx ->
            val ev = signedEvent(NostrKind.TEXT_NOTE, peerPriv, peerPub, createdAt = nowSec.toInt() + idx + 1, content = "queued-$idx")
            assertTrue(svc.handleMeshCarrier(carrierUplink(ev), "peer1", directedToUs = true))
        }
        assertEquals(ingestedBeforeOffline + GatewayService.Limits.MAX_QUEUED_UPLINKS_PER_DEPOSITOR, ingested.size)

        val overflow = signedEvent(NostrKind.TEXT_NOTE, peerPriv, peerPub, createdAt = nowSec.toInt() + 99, content = "overflow")
        assertTrue(svc.handleMeshCarrier(carrierUplink(overflow), "peer1", directedToUs = true))
        assertEquals(ingestedBeforeOffline + GatewayService.Limits.MAX_QUEUED_UPLINKS_PER_DEPOSITOR, ingested.size)
    }
}
