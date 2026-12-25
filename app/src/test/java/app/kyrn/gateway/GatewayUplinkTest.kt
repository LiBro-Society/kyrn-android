package app.kyrn.gateway

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.kyrn.feed.FeedDatabase
import app.kyrn.link.crypto.LinkCryptoConstants
import app.kyrn.link.crypto.VerifiedNearbyPeer
import app.kyrn.link.sync.ControlPayload
import app.kyrn.link.sync.LinkFrameCodec
import app.kyrn.link.sync.StoredEnvelope
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.hexToByteArray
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
        GatewayLinkState.enabled = false
    }

    private fun newKeyPair(): Pair<String, String> = NostrKeyCrypto.generateKeyPair()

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

    private fun makeAck(eventIdHex: String, accepted: Boolean = true, detail: String = "ok"): ControlPayload.GatewayUplinkAck =
        ControlPayload.GatewayUplinkAck(
            eventId = eventIdHex.hexToByteArray(),
            accepted = accepted,
            detail = detail
        )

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
            assertTrue(svc.handleAccountUplinkEvent(ev, "peer1"))
        }

        val gift = signedEvent(NostrKind.GIFT_WRAP, ephemeralPriv, ephemeralPub, createdAt = nowSec.toInt() - 600)
        assertTrue(svc.handleAccountUplinkEvent(gift, "peer1"))

        assertEquals(9, published.size)
        val checksBeforeDisallowed = sigChecks

        for (badKind in listOf(NostrKind.EPHEMERAL_EVENT, NostrKind.GEOHASH_PRESENCE, 4, NostrKind.DIRECT_MESSAGE, 9999)) {
            val ev = signedEvent(badKind, peerPriv, peerPub, createdAt = nowSec.toInt(), content = "bad-$badKind")
            assertFalse(svc.handleAccountUplinkEvent(ev, "peer1"))
        }
        assertEquals(9, published.size)
        assertEquals(checksBeforeDisallowed, sigChecks)
    }

    @Test
    fun `enforces pubkey binding except kind 1059 and rejects unverified 1059 depositors`() {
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

        val mismatchedNote = signedEvent(NostrKind.TEXT_NOTE, otherPriv, otherPub, createdAt = nowSec.toInt())
        assertFalse(svc.handleAccountUplinkEvent(mismatchedNote, "peer1"))
        assertEquals(0, published.size)
        assertEquals(0, sigChecks)

        val boundNote = signedEvent(NostrKind.TEXT_NOTE, peerPriv, peerPub, createdAt = nowSec.toInt())
        assertTrue(svc.handleAccountUplinkEvent(boundNote, "peer1"))
        assertEquals(1, published.size)
        assertEquals(1, sigChecks)

        val unknownGift = signedEvent(NostrKind.GIFT_WRAP, otherPriv, otherPub, createdAt = nowSec.toInt())
        assertFalse(svc.handleAccountUplinkEvent(unknownGift, "stranger"))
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
            svc.handleAccountUplinkEvent(fake, "flooder")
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
            NostrKind.TEXT_NOTE, peerPriv, peerPub,
            createdAt = (nowSec - GatewayService.Limits.MAX_EVENT_AGE_SECONDS - 1).toInt(),
            content = "too old"
        )
        val farFuture = signedEvent(
            NostrKind.TEXT_NOTE, peerPriv, peerPub,
            createdAt = (nowSec + GatewayService.Limits.MAX_FUTURE_SKEW_SECONDS + 1).toInt(),
            content = "future"
        )
        assertFalse(svc.handleAccountUplinkEvent(tooOld, "peer1"))
        assertFalse(svc.handleAccountUplinkEvent(farFuture, "peer1"))
        assertEquals(0, published.size)
        assertEquals(0, sigChecks)

        val sixDaysOld = signedEvent(
            NostrKind.TEXT_NOTE, peerPriv, peerPub,
            createdAt = (nowSec - 6L * 24L * 3600L).toInt(),
            content = "offline note"
        )
        assertTrue(svc.handleAccountUplinkEvent(sixDaysOld, "peer1"))
        assertEquals(1, published.size)
    }

    @Test
    fun `loop prevention blocks re-uplink of seen and already-published events`() {
        val nowSec = 1_750_000_000L
        val published = mutableListOf<NostrEvent>()
        val enqueued = mutableListOf<StoredEnvelope>()
        val (peerPriv, peerPub) = newKeyPair()

        val svc = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L })
        svc.signatureVerifier = { it.isValidSignature() }
        svc.isPeerVerified = { true }
        svc.boundNostrPubkeyHex = { peerPub }
        svc.relaysConnected = { true }
        svc.publishToRelays = { ev -> published += ev; listOf("wss://r1.example") }

        val fromMesh = signedEvent(NostrKind.TEXT_NOTE, peerPriv, peerPub, createdAt = nowSec.toInt(), content = "downlink")
        svc.recordDownlinkEventSeen(fromMesh.id)
        assertFalse(svc.handleAccountUplinkEvent(fromMesh, "peer1"))
        assertEquals(0, published.size)

        svc.relaysConnected = { false }
        svc.availableGatewayPeers = { listOf("gw1") }
        svc.pendingOutboxEvents = { listOf(GatewayService.OutboxCandidate(fromMesh)) }
        svc.enqueueEnvelope = { enqueued.add(it); true }
        assertEquals(0, svc.uplinkPendingOutbox())
        assertEquals(0, enqueued.size)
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

        val (p1Priv, p1Pub) = keysByPeer.getValue("peer1")
        repeat(7) { idx ->
            val ev = signedEvent(NostrKind.TEXT_NOTE, p1Priv, p1Pub, createdAt = (nowMs / 1000L).toInt() - idx, content = "p1-$idx")
            svc.handleAccountUplinkEvent(ev, "peer1")
        }
        assertEquals(5, db.countForDepositor("peer1"))

        for (p in 2..6) {
            val (priv, pub) = keysByPeer.getValue("peer$p")
            repeat(4) { idx ->
                val ev = signedEvent(NostrKind.TEXT_NOTE, priv, pub, createdAt = (nowMs / 1000L).toInt() - idx, content = "p$p-$idx")
                svc.handleAccountUplinkEvent(ev, "peer$p")
            }
        }
        assertEquals(GatewayService.Limits.MAX_QUEUED_UPLINKS, db.countTotal())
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

        lateinit var senderSvc: GatewayService
        lateinit var gatewaySvc: GatewayService

        val relayedToInternet = mutableListOf<NostrEvent>()
        gatewaySvc = GatewayService(storage = gatewayDb, clockMs = { nowSec * 1000L }).apply {
            isPeerVerified = { it == "sender" }
            boundNostrPubkeyHex = { if (it == "sender") senderPub else null }
            relaysConnected = { true }
            publishToRelays = { ev -> relayedToInternet += ev; listOf("wss://relay.damus.io", "wss://relay.primal.net") }
            sendControlToPeer = { peerId, control ->
                if (peerId == "sender" && control is ControlPayload.GatewayUplinkAck) {
                    senderSvc.handleAccountUplinkAck(control, "gwPeer")
                } else false
            }
        }

        senderSvc = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowSec * 1000L }).apply {
            relaysConnected = { false }
            isPeerVerifiedNearby = { it == "gwPeer" }
            availableGatewayPeers = { listOf("gwPeer") }
            pendingOutboxEvents = {
                feedDb.getPendingPublishes(senderPub).map {
                    GatewayService.OutboxCandidate(it.event, it.heldConflict, it.viaGatewayPeerId)
                }
            }
            markOutboxSentViaGateway = { id, gw -> feedDb.markSentViaGateway(id, gw) }
            enqueueEnvelope = { env ->
                val ev = NostrEvent.fromJsonString(env.body.toString(Charsets.UTF_8))!!
                gatewaySvc.handleAccountUplinkEvent(ev, "sender")
            }
        }

        assertEquals(1, senderSvc.uplinkPendingOutbox())
        assertEquals(1, relayedToInternet.size)

        gatewaySvc.reportRelayOk(note.id, "wss://relay.damus.io", accepted = true, message = "")

        val pendingAfterAck = feedDb.getPendingPublishes(senderPub).single()
        assertTrue("ACK must mark Sent via a nearby phone", pendingAfterAck.sentViaGateway)
        assertEquals("gwPeer", pendingAfterAck.viaGatewayPeerId)
        assertEquals(note.id, pendingAfterAck.event.id)

        senderSvc.setEnabled(false)
        assertEquals(1, feedDb.getPendingPublishes(senderPub).size)

        feedDb.recordRelayOk(note.id, "wss://relay.damus.io", accepted = true, message = "duplicate:")
        assertEquals(1, feedDb.getPendingPublishes(senderPub).size)
        feedDb.recordRelayOk(note.id, "wss://relay.primal.net", accepted = true, message = "")
        assertTrue(feedDb.getPendingPublishes(senderPub).isEmpty())
    }

    @Test
    fun `turning gateway switch off clears third-party queue and keeps user outbox`() {
        val nowMs = 1_750_000_000_000L
        val feedDb = FeedDatabase.getInstance(app)
        val gwDb = GatewayDatabase.getInstance(app)
        val (userPriv, userPub) = newKeyPair()
        val (otherPriv, otherPub) = newKeyPair()

        assertTrue(GatewayPreferences.isEnabled)
        assertTrue(GatewayLinkState.enabled)

        val validPeer = VerifiedNearbyPeer(
            peerId = "a".repeat(16),
            accountPubkeyHex = "a".repeat(64),
            capabilities = LinkCryptoConstants.CAP_GATEWAY_ONLINE,
            nickname = "gw",
            verifiedAtMs = nowMs
        )
        val nonGwPeer = validPeer.copy(capabilities = 0u)
        assertFalse(GatewayService.isEligibleGatewayPeer(nonGwPeer, requireKaspa = false))
        assertTrue(GatewayService.isEligibleGatewayPeer(validPeer, requireKaspa = false))
        assertFalse(GatewayService.isEligibleGatewayPeer(validPeer, requireKaspa = true))

        val ownPost = signedEvent(NostrKind.TEXT_NOTE, userPriv, userPub, createdAt = (nowMs / 1000L).toInt(), content = "my post")
        feedDb.enqueuePublish(ownPost, queuedAtMs = nowMs)

        val peerPost = signedEvent(NostrKind.TEXT_NOTE, otherPriv, otherPub, createdAt = (nowMs / 1000L).toInt(), content = "peer post")
        assertTrue(gwDb.enqueue("otherPeer", peerPost, nowMs, 20, 5))
        assertEquals(1, gwDb.countTotal())

        GatewayService.shared.attach(app)
        var announcedOff: Boolean? = null
        GatewayPreferences.onToggleChanged = { enabled -> announcedOff = enabled }

        GatewayPreferences.setEnabled(app, false)

        assertFalse(GatewayPreferences.isEnabled)
        assertFalse(GatewayLinkState.enabled)
        assertEquals(false, announcedOff)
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
        val selected = mutableListOf<String>()

        val pending = mutableListOf(GatewayService.OutboxCandidate(note1))
        val sender = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowMs }).apply {
            relaysConnected = { false }
            isPeerVerifiedNearby = { it == "gwSilent" || it == "gwHealthy" }
            availableGatewayPeers = { listOf("gwSilent", "gwHealthy") }
            pendingOutboxEvents = { pending.toList() }
            enqueueEnvelope = {
                selected += selectGatewayPeer() ?: "none"
                true
            }
        }

        assertEquals(1, sender.uplinkPendingOutbox())
        assertEquals(listOf("gwSilent"), selected)

        nowMs += GatewayService.Limits.SENDER_RETRY_COOLDOWN_MS - 1_000L
        assertEquals(0, sender.uplinkPendingOutbox())

        nowMs += 2_000L
        assertEquals(1, sender.uplinkPendingOutbox())
        assertEquals(listOf("gwSilent", "gwHealthy"), selected)

        sender.markOutboxSentViaGateway = { id, gw ->
            val idx = pending.indexOfFirst { it.event.id == id }
            if (idx >= 0) pending[idx] = pending[idx].copy(viaGatewayPeerId = gw)
        }
        assertTrue(sender.handleAccountUplinkAck(makeAck(note1.id), "gwHealthy"))

        pending += GatewayService.OutboxCandidate(note2)
        assertEquals(1, sender.uplinkPendingOutbox())
        assertEquals(listOf("gwSilent", "gwHealthy", "gwHealthy"), selected)
    }

    @Test
    fun `account uplink ACK rejects unverified-nearby, unsolicited, and replayed ACKs`() {
        val nowMs = 1_750_000_000_000L
        val (senderPriv, senderPub) = newKeyPair()
        val note = signedEvent(NostrKind.TEXT_NOTE, senderPriv, senderPub, createdAt = (nowMs / 1000L).toInt(), content = "ack-check")
        val otherNote = signedEvent(NostrKind.TEXT_NOTE, senderPriv, senderPub, createdAt = (nowMs / 1000L).toInt() + 1, content = "unsolicited")
        var ackCallbacks = 0

        val sender = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowMs }).apply {
            relaysConnected = { false }
            isPeerVerifiedNearby = { it == "gwHealthy" }
            availableGatewayPeers = { listOf("gwHealthy") }
            pendingOutboxEvents = { listOf(GatewayService.OutboxCandidate(note)) }
            enqueueEnvelope = { true }
            onUplinkAckReceived = { _, _, _, _ -> ackCallbacks++ }
        }

        assertEquals(1, sender.uplinkPendingOutbox())
        val validAck = makeAck(note.id)
        val unsolicitedAck = makeAck(otherNote.id)

        assertFalse(sender.handleAccountUplinkAck(validAck, "unverifiedPeer"))
        assertEquals(0, ackCallbacks)

        assertFalse(sender.handleAccountUplinkAck(unsolicitedAck, "gwHealthy"))
        assertEquals(0, ackCallbacks)

        assertTrue(sender.handleAccountUplinkAck(validAck, "gwHealthy"))
        assertEquals(1, ackCallbacks)

        assertFalse(sender.handleAccountUplinkAck(validAck, "gwHealthy"))
        assertEquals(1, ackCallbacks)
    }

    @Test
    fun `uplink sliding window cap never self-evicts depositor or bypasses per-minute rate limit`() {
        val nowSec = 1_750_000_000L
        var nowMs = nowSec * 1000L
        val (ephemeralPriv, ephemeralPub) = newKeyPair()
        val published = mutableListOf<NostrEvent>()

        val svc = GatewayService(storage = InMemoryGatewayUplinkStorage(), clockMs = { nowMs }).apply {
            signatureVerifier = { true }
            isPeerVerified = { true }
            relaysConnected = { true }
            publishToRelays = { ev -> published += ev; listOf("wss://r1.example") }
        }

        repeat(GatewayService.Limits.MAX_TRACKED_EVENT_IDS) { idx ->
            nowMs += 1L
            val ev = signedEvent(NostrKind.GIFT_WRAP, ephemeralPriv, ephemeralPub, createdAt = nowSec.toInt(), content = "fill-$idx")
            svc.handleAccountUplinkEvent(ev, "fill-peer-$idx")
        }
        assertEquals(GatewayService.Limits.MAX_TRACKED_EVENT_IDS, published.size)

        val beforeTarget = published.size
        repeat(GatewayService.Limits.UPLINK_EVENTS_PER_MIN_PER_DEPOSITOR + 5) { idx ->
            nowMs += 1L
            val ev = signedEvent(NostrKind.GIFT_WRAP, ephemeralPriv, ephemeralPub, createdAt = nowSec.toInt(), content = "burst-$idx")
            svc.handleAccountUplinkEvent(ev, "target-depositor")
        }
        assertEquals(
            beforeTarget + GatewayService.Limits.UPLINK_EVENTS_PER_MIN_PER_DEPOSITOR,
            published.size
        )
        assertEquals(LinkFrameCodec.ID_BYTES, note32().size)
    }

    private fun note32(): ByteArray = ByteArray(32)
}
