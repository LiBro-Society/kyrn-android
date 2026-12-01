package com.bitchat.android.courier

import android.os.Build
import com.bitchat.android.mesh.PeerInfo
import com.bitchat.android.model.PeerCapabilities
import com.bitchat.android.noise.CourierNoiseSealer
import com.bitchat.android.noise.NoisePeerIdentity
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.nostr.NostrProtocol
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.CourierEnvelope
import com.bitchat.android.protocol.PrekeyBundle
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.SecureRandom
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], manifest = Config.NONE)
class BridgeCourierServiceTest {

    private val openedDbs = mutableListOf<CourierDatabase>()

    @After
    fun tearDown() {
        BridgeCourierService.setSharedForTests(null)
        PullSyncManager.setShared(null)
        openedDbs.forEach { runCatching { it.close() } }
        openedDbs.clear()
    }

    private fun openTestDb(label: String): CourierDatabase {
        return CourierDatabase(
            RuntimeEnvironment.getApplication(),
            "bridge-test-$label-${System.nanoTime()}.db"
        ).also { openedDbs.add(it) }
    }

    private class MemoryPrekeyStorage : PrekeySecretStorage {
        var json: String? = null
        override fun load(): String? = json
        override fun save(serialized: String?) {
            json = serialized
        }
    }

    private data class DeliveredPM(
        val messageID: String,
        val content: String,
        val isForwardSecret: Boolean
    )

    private inner class PeerHarness(var nowMs: Long) {
        val staticDh = LocalPrekeyStore.generateCurve25519KeyPair()
        val staticPriv = staticDh.first
        val staticPub = staticDh.second
        val peerID = NoisePeerIdentity.derivePeerID(staticPub)!!

        val edPair = Ed25519KeyPairGenerator().apply {
            init(Ed25519KeyGenerationParameters(SecureRandom()))
        }.generateKeyPair()
        val edPriv = edPair.private as Ed25519PrivateKeyParameters
        val edPub = edPair.public as Ed25519PublicKeyParameters

        val peers = mutableMapOf<String, PeerInfo>()
        val directedSends = mutableListOf<Pair<String, com.bitchat.android.protocol.BitchatPacket>>()
        val delivered = mutableListOf<DeliveredPM>()

        val db = openTestDb(peerID)
        val localPrekeys = LocalPrekeyStore(MemoryPrekeyStorage(), clock = { nowMs })
        val prekeyBundles = PrekeyBundleStore(db, clock = { nowMs })
        val courierStore = CourierStore(db, clock = { nowMs })

        val courierService = CourierService(
            localPrekeys = localPrekeys,
            prekeyBundles = prekeyBundles,
            courierStore = courierStore,
            database = db,
            clock = { nowMs },
            isMutualFavoriteOverride = { false },
            favoriteNostrNpubOverride = { null },
            isMutualNostrFollowOverride = { false }
        )

        init {
            courierService.attachHost(object : CourierMeshHost {
                override val myPeerID: String get() = peerID
                override fun getStaticPublicKey(): ByteArray = staticPub
                override fun getSigningPublicKey(): ByteArray = edPub.encoded
                override fun getPeerInfo(peerID: String): PeerInfo? = peers[peerID]
                override fun getConnectedPeers(): List<PeerInfo> = peers.values.filter { it.isConnected }
                override fun getPersistedSigningKey(noisePublicKey: ByteArray): ByteArray? = null
                override fun verifyEd25519(signature: ByteArray, data: ByteArray, publicKey: ByteArray): Boolean = runCatching {
                    val v = Ed25519Signer()
                    v.init(false, Ed25519PublicKeyParameters(publicKey, 0))
                    v.update(data, 0, data.size)
                    v.verifySignature(signature)
                }.getOrDefault(false)

                override fun signData(data: ByteArray): ByteArray {
                    val s = Ed25519Signer()
                    s.init(true, edPriv)
                    s.update(data, 0, data.size)
                    return s.generateSignature()
                }

                override fun signPacket(packet: com.bitchat.android.protocol.BitchatPacket): com.bitchat.android.protocol.BitchatPacket? {
                    val preimage = packet.toBinaryDataForSigning() ?: return null
                    return packet.copy(signature = signData(preimage))
                }

                override fun verifyPacketSignatureStrict(packet: com.bitchat.android.protocol.BitchatPacket, peerID: String): Boolean = true

                override fun sealCourierPayload(payload: ByteArray, recipientStaticKey: ByteArray): ByteArray =
                    CourierNoiseSealer.sealCourierPayload(payload, staticPriv, recipientStaticKey)

                override fun openCourierPayload(ciphertext: ByteArray): CourierNoiseSealer.OpenedCourierPayload =
                    CourierNoiseSealer.openCourierPayload(ciphertext, staticPriv)

                override fun sealPrekeyPayload(payload: ByteArray, recipientPrekey: PrekeyBundle.Prekey): ByteArray =
                    CourierNoiseSealer.sealPrekeyPayload(payload, staticPriv, recipientPrekey)

                override fun openPrekeyPayload(
                    ciphertext: ByteArray,
                    prekeyPrivateKey: ByteArray,
                    prekeyID: UInt
                ): CourierNoiseSealer.OpenedCourierPayload =
                    CourierNoiseSealer.openPrekeyPayload(ciphertext, prekeyPrivateKey, prekeyID)

                override fun broadcastPacket(packet: com.bitchat.android.protocol.BitchatPacket) = Unit

                override fun sendPacketDirected(packet: com.bitchat.android.protocol.BitchatPacket, toPeerID: String): Boolean {
                    directedSends.add(toPeerID to packet)
                    return true
                }

                override fun onGossipPublicPacketSeen(packet: com.bitchat.android.protocol.BitchatPacket) = Unit
                override fun isBlockedFingerprint(fingerprintHex: String): Boolean = false

                override fun deliverOpenedPrivateMessage(
                    senderNoiseKey: ByteArray,
                    senderPeerID: String,
                    messageID: String,
                    content: String,
                    timestampMs: Long,
                    isForwardSecret: Boolean
                ) {
                    delivered.add(DeliveredPM(messageID, content, isForwardSecret))
                }
            })
        }

        fun peerInfo(verifiedNearby: Boolean = true): PeerInfo = PeerInfo(
            id = peerID,
            nickname = "peer-$peerID",
            isConnected = true,
            isDirectConnection = verifiedNearby,
            noisePublicKey = staticPub,
            signingPublicKey = edPub.encoded,
            isVerifiedNickname = true,
            lastSeen = nowMs,
            capabilities = PeerCapabilities.LOCAL_SUPPORTED,
            hasVerifiedAnnouncement = true,
            verifiedAnnouncementNoisePublicKey = staticPub,
            isVerifiedNearby = verifiedNearby
        )
    }

    @Test
    fun kind1401DropUsesThrowawaySchnorrKeyMatchesAdjacentDayTagsAndOpensForRecipient() {
        val tAlice = 1_700_000_000_000L // UTC epoch day 19675
        val tBob = tAlice + 4L * 3600L * 1000L // crosses UTC midnight -> day 19676
        val alice = PeerHarness(tAlice)
        val bob = PeerHarness(tBob)

        val published = mutableListOf<NostrEvent>()
        val aliceBridge = BridgeCourierService(BridgeDropDedupStore(alice.db, clock = { alice.nowMs }), clock = { alice.nowMs }).apply {
            relaysConnected = { true }
            myNoiseKey = { alice.staticPub }
            sealBridgeEnvelope = { content, msgId, recip ->
                alice.courierService.sealBridgeCourierEnvelope(content, msgId, recip)?.first
            }
            publishEvent = { ev, cb ->
                published.add(ev)
                cb(true)
            }
        }
        BridgeCourierService.setSharedForTests(aliceBridge)

        // Alice deposits via CourierService while zero physical peers are nearby -> relay drop still fires.
        val alreadyDeposited = mutableSetOf<String>()
        alice.courierService.depositOutboundMessage("secret drop", "msg-drop-1", bob.staticPub, alreadyDeposited)
        aliceBridge.depositDrop("second drop", "msg-drop-2", bob.staticPub)

        assertEquals(2, published.size)
        val ev1 = published[0]
        val ev2 = published[1]
        assertEquals(NostrKind.COURIER_DROP, ev1.kind)
        assertTrue(ev1.isValidSignature())
        assertTrue(ev2.isValidSignature())
        // Each kind-1401 drop uses a fresh throwaway Schnorr key unrelated to sender Noise/Nostr keys.
        assertNotEquals(ev1.pubkey, ev2.pubkey)
        assertNotEquals(bytesToHex(alice.staticPub), ev1.pubkey)

        val xTag1 = ev1.tags.firstOrNull { it.firstOrNull() == "x" }?.getOrNull(1)
        val expTag1 = ev1.tags.firstOrNull { it.firstOrNull() == "expiration" }?.getOrNull(1)?.toLongOrNull()
        val env1 = CourierEnvelope.decode(Base64.getDecoder().decode(ev1.content))!!
        assertEquals(bytesToHex(env1.recipientTag), xTag1)
        assertEquals((env1.expiry.toLong() / 1000L), expTag1)
        assertEquals(1, env1.copies)

        var subscribedTags = emptyList<String>()
        val bobBridge = BridgeCourierService(BridgeDropDedupStore(bob.db, clock = { bob.nowMs }), clock = { bob.nowMs }).apply {
            relaysConnected = { true }
            myNoiseKey = { bob.staticPub }
            openSubscription = { tags -> subscribedTags = tags }
            openEnvelope = { env -> bob.courierService.openBridgedCourierEnvelope(env) }
        }
        bobBridge.refresh()
        assertTrue(xTag1!! in subscribedTags) // Bob on day+1 subscribes to [day-1, day, day+1]

        // Duplicate delivery of the same event ID delivers only once.
        bobBridge.handleDropEvent(ev1)
        bobBridge.handleDropEvent(ev1)
        assertEquals(1, bob.delivered.size)
        assertEquals("msg-drop-1", bob.delivered.single().messageID)
        assertEquals("secret drop", bob.delivered.single().content)
    }

    @Test
    fun pendingDropsCapAt20FlushOnReconnectPersistDedupAcrossRestartAndRejectOversize() {
        var nowMs = 1_700_000_000_000L
        var relaysOnline = false
        val alice = PeerHarness(nowMs)
        val bob = PeerHarness(nowMs)
        val db = openTestDb("persist")

        val published = mutableListOf<NostrEvent>()
        val results = mutableMapOf<Int, Boolean>()
        val bridge1 = BridgeCourierService(BridgeDropDedupStore(db, clock = { nowMs }), clock = { nowMs }).apply {
            relaysConnected = { relaysOnline }
            myNoiseKey = { alice.staticPub }
            sealBridgeEnvelope = { content, msgId, recip ->
                alice.courierService.sealBridgeCourierEnvelope(content, msgId, recip)?.first
            }
            publishEvent = { ev, cb ->
                published.add(ev)
                cb(true)
            }
        }

        // Queue 25 drops offline -> FIFO cap keeps newest 20 and fails oldest 5.
        for (i in 0 until 25) {
            bridge1.depositDrop("msg-$i", "id-$i", bob.staticPub) { ok ->
                results[i] = ok
            }
        }
        assertEquals(20, bridge1.pendingDropCount())
        for (i in 0 until 5) {
            assertEquals(false, results[i])
        }

        // Oversized payload (> 20 KiB) is rejected without entering queue.
        val oversized = "x".repeat(BridgeCourierService.Limits.MAX_DROP_ENVELOPE_BYTES + 1024)
        var oversizeOk: Boolean? = null
        bridge1.depositDrop(oversized, "id-oversize", bob.staticPub) { oversizeOk = it }
        assertEquals(false, oversizeOk)
        assertEquals(20, bridge1.pendingDropCount())

        // Relays come online -> refresh flushes the 20 queued drops.
        relaysOnline = true
        bridge1.refresh()
        assertEquals(0, bridge1.pendingDropCount())
        assertEquals(20, published.size)
        for (i in 5 until 25) {
            assertEquals(true, results[i])
        }

        // Recreate BridgeCourierService from the same SQLite database (simulated app restart).
        published.clear()
        val bridgeRestarted = BridgeCourierService(BridgeDropDedupStore(db, clock = { nowMs }), clock = { nowMs }).apply {
            relaysConnected = { true }
            myNoiseKey = { alice.staticPub }
            sealBridgeEnvelope = { content, msgId, recip ->
                alice.courierService.sealBridgeCourierEnvelope(content, msgId, recip)?.first
            }
            publishEvent = { ev, cb ->
                published.add(ev)
                cb(true)
            }
        }
        var dupOk: Boolean? = null
        bridgeRestarted.depositDrop("msg-10", "id-10", bob.staticPub) { dupOk = it }
        assertEquals(false, dupOk)
        assertTrue(published.isEmpty())

        // Verify seen event dedup also persists across restarts.
        val bobSeenDb = openTestDb("bob-seen")
        val dedupA = BridgeDropDedupStore(bobSeenDb, clock = { nowMs })
        val bobBridge1 = BridgeCourierService(dedupA, clock = { nowMs }).apply {
            relaysConnected = { true }
            myNoiseKey = { bob.staticPub }
            openEnvelope = { env -> bob.courierService.openBridgedCourierEnvelope(env) }
        }
        bobBridge1.refresh()
        val env = alice.courierService.sealBridgeCourierEnvelope("persist-check", "id-p1", bob.staticPub)!!.first
        val dropEv = NostrProtocol.createCourierDropEvent(
            envelopeBytes = env.encode()!!,
            recipientTagHex = bytesToHex(env.recipientTag),
            expiresAtSeconds = env.expiry.toLong() / 1000L,
            createdAtSeconds = nowMs / 1000L
        )
        bobBridge1.handleDropEvent(dropEv)
        assertEquals(1, bob.delivered.size)

        val bobBridge2 = BridgeCourierService(BridgeDropDedupStore(bobSeenDb, clock = { nowMs }), clock = { nowMs }).apply {
            relaysConnected = { true }
            myNoiseKey = { bob.staticPub }
            openEnvelope = { e -> bob.courierService.openBridgedCourierEnvelope(e) }
        }
        bobBridge2.refresh()
        bobBridge2.handleDropEvent(dropEv)
        assertEquals(1, bob.delivered.size)
    }

    @Test
    fun gatewayModeCaps16WatchedPeersDeliversDirectedAndStarts30MinCooldownOnlyAfterOk() {
        var nowMs = 1_700_000_000_000L
        val gateway = PeerHarness(nowMs)
        val localPeers = (1..18).map { PeerHarness(nowMs) }
        localPeers.forEach { gateway.peers[it.peerID] = it.peerInfo(verifiedNearby = true) }

        val subscribedTags = linkedSetOf<String>()
        val published = mutableListOf<NostrEvent>()
        var relayAcceptsOk = false
        var localDeliveriesAllow = false

        val bridge = BridgeCourierService(BridgeDropDedupStore(gateway.db, clock = { nowMs }), clock = { nowMs }).apply {
            gatewayEnabled = { true }
            relaysConnected = { true }
            myNoiseKey = { gateway.staticPub }
            localVerifiedPeers = {
                localPeers.map { BridgeCourierService.VerifiedLocalPeer(it.peerID, it.staticPub) }
            }
            openSubscription = { tags ->
                subscribedTags.clear()
                subscribedTags.addAll(tags)
            }
            heldEnvelopes = { cooldown -> gateway.courierStore.envelopesForBridgePublish(cooldown, nowMs) }
            markHeldEnvelopePublished = { env -> gateway.courierStore.markBridgePublished(env, nowMs) }
            publishEvent = { ev, cb ->
                published.add(ev)
                cb(relayAcceptsOk)
            }
            deliverToPeer = { env, peerID ->
                if (!localDeliveriesAllow) false
                else gateway.courierService.deliverBridgedEnvelope(env, peerID)
            }
        }

        // Deposit one carried envelope for peer #17 from a trusted depositor.
        val externalSender = PeerHarness(nowMs)
        val heldEnv = externalSender.courierService.sealCourierPayloadForTest(
            content = "held-for-peer17",
            messageID = "held-17",
            senderPriv = externalSender.staticPriv,
            recipientPub = localPeers[16].staticPub,
            nowMs = nowMs
        )
        assertTrue(gateway.courierStore.deposit(heldEnv, localPeers[0].staticPub, CourierDepositTier.VERIFIED, nowMs))

        // First refresh: watches max 16 peers; relay rejects publish -> cooldown MUST NOT start.
        bridge.refresh()
        assertEquals(16, bridge.watchedPeerCount())
        val peer1Tag = bytesToHex(CourierEnvelope.recipientTag(localPeers[0].staticPub, CourierEnvelope.epochDay(nowMs)))
        val peer17Tag = bytesToHex(CourierEnvelope.recipientTag(localPeers[16].staticPub, CourierEnvelope.epochDay(nowMs)))
        assertTrue(peer1Tag in subscribedTags)
        assertFalse(peer17Tag in subscribedTags)
        assertEquals(1, published.size)

        // Second refresh immediately retries because prior publish did not receive relay OK.
        relayAcceptsOk = true
        bridge.refresh()
        assertEquals(2, published.size)

        // Cooldown is now active: +29 min skips publish, +31 min publishes again.
        nowMs += 29L * 60L * 1000L
        bridge.refresh()
        assertEquals(2, published.size)

        nowMs += 2L * 60L * 1000L
        bridge.refresh()
        assertEquals(3, published.size)

        // Inbound drop for watched peer #1: delivery fails first (not poisoned), succeeds on retry with copies=1.
        val dropForPeer1 = NostrProtocol.createCourierDropEvent(
            envelopeBytes = externalSender.courierService.sealCourierPayloadForTest(
                content = "inbound-for-peer1",
                messageID = "in-1",
                senderPriv = externalSender.staticPriv,
                recipientPub = localPeers[0].staticPub,
                nowMs = nowMs
            ).encode()!!,
            recipientTagHex = bytesToHex(CourierEnvelope.recipientTag(localPeers[0].staticPub, CourierEnvelope.epochDay(nowMs))),
            expiresAtSeconds = (nowMs + CourierEnvelope.MAX_LIFETIME_MS) / 1000L,
            createdAtSeconds = nowMs / 1000L
        )
        bridge.handleDropEvent(dropForPeer1)
        assertTrue(gateway.directedSends.isEmpty())

        localDeliveriesAllow = true
        bridge.handleDropEvent(dropForPeer1)
        assertEquals(1, gateway.directedSends.size)
        assertEquals(localPeers[0].peerID, gateway.directedSends.single().first)
        val deliveredEnv = CourierEnvelope.decode(gateway.directedSends.single().second.payload)!!
        assertEquals(1, deliveredEnv.copies)
    }

    @Test
    fun gatewayDisabledStopsThirdPartyBridgeWhileKeepingOwnDropsWorking() {
        val nowMs = 1_700_000_000_000L
        val me = PeerHarness(nowMs)
        val nearby = PeerHarness(nowMs)
        val remoteFriend = PeerHarness(nowMs)
        me.peers[nearby.peerID] = nearby.peerInfo(verifiedNearby = true)

        var gatewayOn = true
        val subscribedTags = linkedSetOf<String>()
        val published = mutableListOf<NostrEvent>()
        val bridge = BridgeCourierService(BridgeDropDedupStore(me.db, clock = { nowMs }), clock = { nowMs }).apply {
            gatewayEnabled = { gatewayOn }
            relaysConnected = { true }
            myNoiseKey = { me.staticPub }
            localVerifiedPeers = { listOf(BridgeCourierService.VerifiedLocalPeer(nearby.peerID, nearby.staticPub)) }
            sealBridgeEnvelope = { c, id, r -> me.courierService.sealBridgeCourierEnvelope(c, id, r)?.first }
            openEnvelope = { env -> me.courierService.openBridgedCourierEnvelope(env) }
            heldEnvelopes = { cooldown -> me.courierStore.envelopesForBridgePublish(cooldown, nowMs) }
            markHeldEnvelopePublished = { env -> me.courierStore.markBridgePublished(env, nowMs) }
            publishEvent = { ev, cb -> published.add(ev); cb(true) }
            openSubscription = { tags ->
                subscribedTags.clear()
                subscribedTags.addAll(tags)
            }
            deliverToPeer = { env, pid -> me.courierService.deliverBridgedEnvelope(env, pid) }
        }

        // Held third-party envelope in store + Gateway OFF (G1 separation).
        val heldEnv = remoteFriend.courierService.sealCourierPayloadForTest(
            "third-party", "held-tp-1", remoteFriend.staticPriv, nearby.staticPub, nowMs
        )
        assertTrue(me.courierStore.deposit(heldEnv, nearby.staticPub, CourierDepositTier.VERIFIED, nowMs))

        gatewayOn = false
        bridge.refresh()

        assertEquals(0, bridge.watchedPeerCount())
        val nearbyTag = bytesToHex(CourierEnvelope.recipientTag(nearby.staticPub, CourierEnvelope.epochDay(nowMs)))
        val myTag = bytesToHex(CourierEnvelope.recipientTag(me.staticPub, CourierEnvelope.epochDay(nowMs)))
        assertTrue(myTag in subscribedTags)
        assertFalse(nearbyTag in subscribedTags)
        assertTrue(published.isEmpty()) // Third-party held envelopes are NOT published when gateway OFF.

        // Inbound drop for nearby peer is ignored when gateway OFF.
        val nearbyDrop = NostrProtocol.createCourierDropEvent(
            envelopeBytes = heldEnv.encode()!!,
            recipientTagHex = nearbyTag,
            expiresAtSeconds = (nowMs + CourierEnvelope.MAX_LIFETIME_MS) / 1000L,
            createdAtSeconds = nowMs / 1000L
        )
        bridge.handleDropEvent(nearbyDrop)
        assertTrue(me.directedSends.isEmpty())

        // Own outbound drop STILL publishes & own inbound drop STILL delivers when gateway OFF.
        var ownDropOk: Boolean? = null
        bridge.depositDrop("own-outbound", "own-out-1", remoteFriend.staticPub) { ownDropOk = it }
        assertEquals(true, ownDropOk)
        assertEquals(1, published.size)

        val toMeEnv = remoteFriend.courierService.sealCourierPayloadForTest(
            "own-inbound", "own-in-1", remoteFriend.staticPriv, me.staticPub, nowMs
        )
        val toMeDrop = NostrProtocol.createCourierDropEvent(
            envelopeBytes = toMeEnv.encode()!!,
            recipientTagHex = myTag,
            expiresAtSeconds = (nowMs + CourierEnvelope.MAX_LIFETIME_MS) / 1000L,
            createdAtSeconds = nowMs / 1000L
        )
        bridge.handleDropEvent(toMeDrop)
        assertEquals(1, me.delivered.size)
        assertEquals("own-inbound", me.delivered.single().content)
    }

    @Test
    fun panicWipeClearsPersistentDedupPendingDropsAndSubscription() {
        val nowMs = 1_700_000_000_000L
        val alice = PeerHarness(nowMs)
        val bob = PeerHarness(nowMs)
        val db = openTestDb("panic")

        var closedCount = 0
        var relaysOnline = true
        val bridge = BridgeCourierService(BridgeDropDedupStore(db, clock = { nowMs }), clock = { nowMs }).apply {
            relaysConnected = { relaysOnline }
            myNoiseKey = { alice.staticPub }
            sealBridgeEnvelope = { c, id, r -> alice.courierService.sealBridgeCourierEnvelope(c, id, r)?.first }
            openEnvelope = { env -> alice.courierService.openBridgedCourierEnvelope(env) }
            publishEvent = { _, cb -> cb(true) }
            closeSubscription = { closedCount++ }
        }
        bridge.refresh()
        var publishedOk: Boolean? = null
        bridge.depositDrop("sent", "wipe-1", bob.staticPub) { publishedOk = it }
        assertEquals(true, publishedOk)

        // Go offline and queue one pending drop.
        relaysOnline = false
        var queuedResult: Boolean? = null
        bridge.depositDrop("queued", "wipe-2", bob.staticPub) { queuedResult = it }
        assertEquals(1, bridge.pendingDropCount())

        // Record a seen drop event ID as well.
        val dedup = BridgeDropDedupStore(db, clock = { nowMs })
        dedup.markSeenEvent("seen-event-1", nowMs)

        bridge.wipe()
        assertEquals(0, bridge.pendingDropCount())
        assertEquals(false, queuedResult)
        assertTrue(closedCount >= 1)

        // Fresh dedup store from same SQLite database sees zero surviving entries.
        val afterDb = BridgeDropDedupStore(db, clock = { nowMs })
        val key1 = BridgeCourierService.senderDropKey("wipe-1", bob.staticPub)
        assertFalse(afterDb.hasPublished(key1, nowMs))
        assertFalse(afterDb.hasSeenEvent("seen-event-1", nowMs))
    }

    @Test
    fun rejectsWrongKindBadSignatureMismatchedXTagExpiredAndOversizedDropEvents() {
        val nowMs = 1_700_000_000_000L
        val alice = PeerHarness(nowMs)
        val bob = PeerHarness(nowMs)
        val db = openTestDb("reject")
        val bridge = BridgeCourierService(BridgeDropDedupStore(db, clock = { nowMs }), clock = { nowMs }).apply {
            relaysConnected = { true }
            myNoiseKey = { bob.staticPub }
            openEnvelope = { env -> bob.courierService.openBridgedCourierEnvelope(env) }
        }
        bridge.refresh()

        val validEnv = alice.courierService.sealCourierPayloadForTest(
            "hi", "valid-1", alice.staticPriv, bob.staticPub, nowMs
        )
        val validTagHex = bytesToHex(validEnv.recipientTag)
        val validEv = NostrProtocol.createCourierDropEvent(
            envelopeBytes = validEnv.encode()!!,
            recipientTagHex = validTagHex,
            expiresAtSeconds = (nowMs + CourierEnvelope.MAX_LIFETIME_MS) / 1000L,
            createdAtSeconds = nowMs / 1000L
        )

        // 1. Wrong kind
        bridge.handleDropEvent(validEv.copy(kind = NostrKind.GIFT_WRAP))
        // 2. Bad Schnorr signature
        bridge.handleDropEvent(validEv.copy(sig = "0".repeat(128)))
        // 3. Mismatched #x tag (valid signature, wrong x tag)
        val mismatchedXEv = NostrProtocol.createCourierDropEvent(
            envelopeBytes = validEnv.encode()!!,
            recipientTagHex = "ff".repeat(32),
            expiresAtSeconds = (nowMs + CourierEnvelope.MAX_LIFETIME_MS) / 1000L,
            createdAtSeconds = nowMs / 1000L
        )
        bridge.handleDropEvent(mismatchedXEv)
        // 4. Expired envelope
        val expiredEnv = CourierEnvelope(
            recipientTag = validEnv.recipientTag,
            expiry = (nowMs - 1_000L).toULong(),
            ciphertext = validEnv.ciphertext,
            copies = validEnv.copies,
            prekeyID = validEnv.prekeyID
        )
        val expiredEv = NostrProtocol.createCourierDropEvent(
            envelopeBytes = expiredEnv.encode()!!,
            recipientTagHex = validTagHex,
            expiresAtSeconds = (nowMs - 1_000L) / 1000L,
            createdAtSeconds = nowMs / 1000L
        )
        bridge.handleDropEvent(expiredEv)
        // 5. Oversized payload (> 20 KiB)
        val oversizedBytes = ByteArray(BridgeCourierService.Limits.MAX_DROP_ENVELOPE_BYTES + 128)
        val oversizedEv = NostrProtocol.createCourierDropEvent(
            envelopeBytes = oversizedBytes,
            recipientTagHex = validTagHex,
            expiresAtSeconds = (nowMs + 60_000L) / 1000L,
            createdAtSeconds = nowMs / 1000L
        )
        bridge.handleDropEvent(oversizedEv)

        assertTrue(bob.delivered.isEmpty())
    }

    @Test
    fun `handleRelayOk waits for all relays to reject before failing and wipe fails pending`() {
        val bridge = BridgeCourierService(BridgeDropDedupStore(openTestDb("ok-wait")))
        var res1: Boolean? = null
        bridge.registerPendingOk("ev-1", setOf("wss://r1", "wss://r2")) { res1 = it }
        bridge.handleRelayOk("wss://r1", "ev-1", accepted = false)
        assertEquals(null, res1)
        bridge.handleRelayOk("wss://r2", "ev-1", accepted = false)
        assertEquals(false, res1)

        var res2: Boolean? = null
        bridge.registerPendingOk("ev-2", setOf("wss://r1", "wss://r2")) { res2 = it }
        bridge.handleRelayOk("wss://r1", "ev-2", accepted = true)
        assertEquals(true, res2)

        var res3: Boolean? = null
        bridge.registerPendingOk("ev-3", setOf("wss://r1")) { res3 = it }
        bridge.wipe()
        assertEquals(false, res3)
    }

    private fun CourierService.sealCourierPayloadForTest(
        content: String,
        messageID: String,
        senderPriv: ByteArray,
        recipientPub: ByteArray,
        nowMs: Long
    ): CourierEnvelope {
        val pm = com.bitchat.android.model.PrivateMessagePacket(messageID = messageID, content = content).encode()!!
        val typed = com.bitchat.android.model.NoisePayload(
            com.bitchat.android.model.NoisePayloadType.PRIVATE_MESSAGE,
            pm
        ).encode()
        val ciphertext = CourierNoiseSealer.sealCourierPayload(typed, senderPriv, recipientPub)
        return CourierEnvelope(
            recipientTag = CourierEnvelope.recipientTag(recipientPub, CourierEnvelope.epochDay(nowMs)),
            expiry = (nowMs + CourierEnvelope.MAX_LIFETIME_MS).toULong(),
            ciphertext = ciphertext,
            copies = 1,
            prekeyID = null
        )
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }
}
