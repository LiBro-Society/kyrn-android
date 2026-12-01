package com.bitchat.android.courier

import android.os.Build
import com.bitchat.android.mesh.PeerInfo
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.PeerCapabilities
import com.bitchat.android.noise.CourierNoiseSealer
import com.bitchat.android.noise.NoisePeerIdentity
import com.bitchat.android.noise.southernstorm.protocol.Noise
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.CourierEnvelope
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.PrekeyBundle
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.SecureRandom
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], manifest = Config.NONE)
class CourierServiceTest {

    private class MemoryPrekeyStorage : PrekeySecretStorage {
        var json: String? = null
        override fun load(): String? = json
        override fun save(serialized: String?) { json = serialized }
    }

    private data class DeliveredPM(
        val messageID: String,
        val content: String,
        val isForwardSecret: Boolean
    )

    private class FakePeerNode(var nowMs: Long) {
        val staticDh = LocalPrekeyStore.generateCurve25519KeyPair()
        val staticPriv = staticDh.first
        val staticPub = staticDh.second
        val peerID = NoisePeerIdentity.derivePeerID(staticPub)!!

        val edGen = Ed25519KeyPairGenerator().apply {
            init(Ed25519KeyGenerationParameters(SecureRandom()))
        }
        val edPair = edGen.generateKeyPair()
        val edPriv = edPair.private as Ed25519PrivateKeyParameters
        val edPub = edPair.public as Ed25519PublicKeyParameters

        val peers = mutableMapOf<String, PeerInfo>()
        val persistedSigningKeys = mutableMapOf<String, ByteArray>()
        val broadcasts = mutableListOf<BitchatPacket>()
        val directedSends = mutableListOf<Pair<String, BitchatPacket>>()
        val delivered = mutableListOf<DeliveredPM>()
        val blockedFingerprints = mutableSetOf<String>()

        fun authenticatePeer(other: FakePeerNode) {
            persistedSigningKeys[other.staticPub.joinToString("") { "%02x".format(it) }] = other.edPub.encoded
        }

        val db = CourierDatabase(RuntimeEnvironment.getApplication(), "svc-test-${peerID}-${System.nanoTime()}.db")
        val prekeysStorage = MemoryPrekeyStorage()
        val localPrekeys = LocalPrekeyStore(prekeysStorage, clock = { nowMs })
        val prekeyBundles = PrekeyBundleStore(db, clock = { nowMs })
        val courierStore = CourierStore(db, clock = { nowMs })

        val service = CourierService(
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
            service.attachHost(object : CourierMeshHost {
                override val myPeerID: String get() = peerID
                override fun getStaticPublicKey(): ByteArray = staticPub
                override fun getSigningPublicKey(): ByteArray = edPub.encoded
                override fun getPeerInfo(peerID: String): PeerInfo? = peers[peerID]
                override fun getConnectedPeers(): List<PeerInfo> = peers.values.filter { it.isConnected }
                override fun getPersistedSigningKey(noisePublicKey: ByteArray): ByteArray? =
                    persistedSigningKeys[noisePublicKey.joinToString("") { "%02x".format(it) }]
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

                override fun signPacket(packet: BitchatPacket): BitchatPacket? {
                    val preimage = packet.toBinaryDataForSigning() ?: return null
                    return packet.copy(signature = signData(preimage))
                }

                override fun verifyPacketSignatureStrict(packet: BitchatPacket, peerID: String): Boolean {
                    val sig = packet.signature ?: return false
                    val preimage = packet.toBinaryDataForSigning() ?: return false
                    val pub = peers[peerID]?.signingPublicKey ?: return false
                    return verifyEd25519(sig, preimage, pub)
                }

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

                override fun broadcastPacket(packet: BitchatPacket) {
                    broadcasts.add(packet)
                }

                override fun sendPacketDirected(packet: BitchatPacket, toPeerID: String): Boolean {
                    directedSends.add(toPeerID to packet)
                    return true
                }

                override fun onGossipPublicPacketSeen(packet: BitchatPacket) = Unit
                override fun isBlockedFingerprint(fingerprintHex: String): Boolean = fingerprintHex in blockedFingerprints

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

        fun peerInfoSnapshot(isVerifiedNearby: Boolean = true): PeerInfo = PeerInfo(
            id = peerID,
            nickname = "peer-$peerID",
            isConnected = true,
            isDirectConnection = isVerifiedNearby,
            noisePublicKey = staticPub,
            signingPublicKey = edPub.encoded,
            isVerifiedNickname = true,
            lastSeen = nowMs,
            capabilities = PeerCapabilities.LOCAL_SUPPORTED,
            hasVerifiedAnnouncement = true,
            verifiedAnnouncementNoisePublicKey = staticPub,
            isVerifiedNearby = isVerifiedNearby
        )

        fun cleanup() {
            db.destroyStorage()
        }
    }

    private val createdNodes = mutableListOf<FakePeerNode>()

    @After
    fun tearDown() {
        createdNodes.forEach { it.cleanup() }
        createdNodes.clear()
    }

    @Test
    fun `prekey bundle 0x24 seals forward-secret 0x04 with fallback when unavailable and marks non-forward-secret`() {
        val nowMs = 1_800_000_000_000L
        val alice = FakePeerNode(nowMs).also { createdNodes.add(it) }
        val bob = FakePeerNode(nowMs).also { createdNodes.add(it) }
        val courier = FakePeerNode(nowMs).also { createdNodes.add(it) }

        // Bob broadcasts 0x24 prekey bundle BEFORE Alice receives Bob's announce:
        // Alice buffers it and drains once Bob's announce lands.
        assertTrue(bob.service.maybeBroadcastPrekeyBundle(force = true))
        val bobBundlePkt = bob.broadcasts.single()
        assertEquals(MessageType.PREKEY_BUNDLE.value, bobBundlePkt.type)
        assertFalse(alice.service.handlePrekeyBundle(bobBundlePkt, courier.peerID))

        // Alice learns Bob's verified announce and completes 0x21 -> drains pending bundle.
        alice.peers[bob.peerID] = bob.peerInfoSnapshot(isVerifiedNearby = false)
        alice.authenticatePeer(bob)
        alice.service.drainPendingPrekeyBundles(bob.peerID)
        assertNotNull(alice.prekeyBundles.bundleFor(bob.staticPub))

        // Alice learns courier (verified nearby) and deposits message msg-fs via courier.
        alice.peers[courier.peerID] = courier.peerInfoSnapshot(isVerifiedNearby = true)
        courier.peers[alice.peerID] = alice.peerInfoSnapshot(isVerifiedNearby = true)

        val deposited = mutableSetOf<String>()
        val (sentCount, isFs) = alice.service.depositOutboundMessage(
            content = "secret offline hi",
            messageID = "msg-fs-1",
            recipientNoiseKey = bob.staticPub,
            alreadyDepositedNoiseKeysHex = deposited
        )
        assertEquals(1, sentCount)
        assertEquals(true, isFs)

        // Courier accepts the deposit into its store.
        val depositPkt = alice.directedSends.single().second
        assertEquals(MessageType.COURIER_ENVELOPE.value, depositPkt.type)
        assertTrue(
            courier.service.handleCourierEnvelope(
                CourierService.RoutedPacketLike(depositPkt, alice.peerID, isDirectLink = true)
            )
        )
        assertEquals(1, courier.courierStore.carriedCount.value)

        // Bob opens the forward-secret envelope; duplicate opening is ignored.
        bob.service.handleCourierEnvelope(depositPkt, courier.peerID)
        bob.service.handleCourierEnvelope(depositPkt, courier.peerID)
        assertEquals(1, bob.delivered.size)
        assertEquals("secret offline hi", bob.delivered.single().content)
        assertTrue(bob.delivered.single().isForwardSecret)

        // Carol has never published prekeys -> fallback to static sealing (not forward-secret).
        val carol = FakePeerNode(nowMs).also { createdNodes.add(it) }
        val (fallbackEnv, fallbackIsFs) = alice.service.sealEnvelope(
            content = "static fallback msg",
            messageID = "msg-static-1",
            recipientNoiseKey = carol.staticPub
        )!!
        assertEquals(false, fallbackIsFs)
        assertNull(fallbackEnv.prekeyID)

        assertTrue(carol.service.openCourierEnvelope(fallbackEnv))
        assertEquals(1, carol.delivered.size)
        assertFalse(carol.delivered.single().isForwardSecret)
    }

    @Test
    fun `panic wipe erases prekeys cached bundles and carried mail`() {
        val nowMs = 1_800_000_000_000L
        val alice = FakePeerNode(nowMs).also { createdNodes.add(it) }
        val bob = FakePeerNode(nowMs).also { createdNodes.add(it) }
        bob.service.maybeBroadcastPrekeyBundle(force = true)

        alice.peers[bob.peerID] = bob.peerInfoSnapshot()
        alice.authenticatePeer(bob)
        assertTrue(alice.service.handlePrekeyBundle(bob.broadcasts.single(), bob.peerID))
        assertEquals(1, alice.prekeyBundles.peerCount())

        val (env, _) = alice.service.sealEnvelope("hi", "m1", bob.staticPub)!!
        alice.courierStore.deposit(env, bob.staticPub, CourierDepositTier.VERIFIED, nowMs)
        assertEquals(1, alice.courierStore.carriedCount.value)

        assertTrue(alice.service.wipeForPanic())
        assertEquals(0, alice.prekeyBundles.peerCount())
        assertEquals(0, alice.courierStore.carriedCount.value)
        assertNull(alice.prekeysStorage.json)
    }

    @Test
    fun `unauthenticated announce without 0x21 persisted signing key buffers prekey bundle until 0x21 completes`() {
        val nowMs = 1_800_000_000_000L
        val alice = FakePeerNode(nowMs).also { createdNodes.add(it) }
        val bob = FakePeerNode(nowMs).also { createdNodes.add(it) }
        assertTrue(bob.service.maybeBroadcastPrekeyBundle(force = true))
        val bundlePkt = bob.broadcasts.single()

        // An unauthenticated ANNOUNCE populates PeerInfo in memory, but 0x21 has not proven Bob's Ed key yet.
        alice.peers[bob.peerID] = bob.peerInfoSnapshot(isVerifiedNearby = false)
        assertFalse(alice.service.handlePrekeyBundle(bundlePkt, bob.peerID))
        assertNull(alice.prekeyBundles.bundleFor(bob.staticPub))

        // Calling drain before 0x21 still refuses to accept the unauthenticated PeerInfo signing key.
        alice.service.drainPendingPrekeyBundles(bob.peerID)
        assertNull(alice.prekeyBundles.bundleFor(bob.staticPub))

        // The early drain must keep the bundle buffered; no re-send is needed. Proving Bob's
        // Ed key via 0x21 -> onVerifiedNearbyPeerReady then drains and ingests the same bundle.
        alice.authenticatePeer(bob)
        alice.service.onVerifiedNearbyPeerReady(bob.peerID)
        assertNotNull(alice.prekeyBundles.bundleFor(bob.staticPub))
    }

    @Test
    fun `prekey bundle store rejects future generatedAt beyond skew tolerance`() {
        val nowMs = 1_800_000_000_000L
        val alice = FakePeerNode(nowMs).also { createdNodes.add(it) }
        val futureMs = nowMs + PrekeyBundleStore.MAX_FUTURE_SKEW_MS + 1_000L
        val bob = FakePeerNode(futureMs).also { createdNodes.add(it) }
        assertTrue(bob.service.maybeBroadcastPrekeyBundle(force = true))
        val futurePkt = bob.broadcasts.single()
        val bundle = PrekeyBundle.decode(futurePkt.payload)!!

        assertFalse(alice.prekeyBundles.ingest(bundle, nowMs))
        assertNull(alice.prekeyBundles.bundleFor(bob.staticPub))
    }
}
