package com.bitchat.android.courier

import android.os.Build
import com.bitchat.android.mesh.PeerInfo
import com.bitchat.android.model.PeerCapabilities
import com.bitchat.android.noise.CourierNoiseSealer
import com.bitchat.android.noise.NoisePeerIdentity
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.CourierEnvelope
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.PrekeyBundle
import com.bitchat.android.protocol.PullSyncPacket
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.SecureRandom

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], manifest = Config.NONE)
class PullSyncManagerTest {

    private class MemoryStorage : PrekeySecretStorage {
        var data: String? = null
        override fun load(): String? = data
        override fun save(serialized: String?) { data = serialized }
    }

    private class TestNode(
        var nowMs: Long,
        val supportsPullSync: Boolean = true
    ) {
        val dh = LocalPrekeyStore.generateCurve25519KeyPair()
        val staticPriv = dh.first
        val staticPub = dh.second
        val peerID = NoisePeerIdentity.derivePeerID(staticPub)!!

        val edPair = Ed25519KeyPairGenerator().apply {
            init(Ed25519KeyGenerationParameters(SecureRandom()))
        }.generateKeyPair()
        val edPriv = edPair.private as Ed25519PrivateKeyParameters
        val edPub = edPair.public as Ed25519PublicKeyParameters

        val peers = mutableMapOf<String, PeerInfo>()
        val sentPackets = mutableListOf<Pair<String, BitchatPacket>>()
        val openedContents = mutableListOf<String>()
        val ackedMessageIds = mutableListOf<String>()

        val db = CourierDatabase(RuntimeEnvironment.getApplication(), "pull-${peerID}-${System.nanoTime()}.db")
        val courier = CourierService(
            localPrekeys = LocalPrekeyStore(MemoryStorage(), clock = { nowMs }),
            prekeyBundles = PrekeyBundleStore(db, clock = { nowMs }),
            courierStore = CourierStore(db, clock = { nowMs }),
            database = db,
            clock = { nowMs },
            isMutualFavoriteOverride = { false },
            favoriteNostrNpubOverride = { null },
            isMutualNostrFollowOverride = { false }
        )

        lateinit var pullSync: PullSyncManager

        val host = object : CourierMeshHost {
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

            override fun signPacket(packet: BitchatPacket): BitchatPacket? =
                packet.toBinaryDataForSigning()?.let { packet.copy(signature = signData(it)) }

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

            override fun openPrekeyPayload(ciphertext: ByteArray, prekeyPrivateKey: ByteArray, prekeyID: UInt) =
                CourierNoiseSealer.openPrekeyPayload(ciphertext, prekeyPrivateKey, prekeyID)

            override fun broadcastPacket(packet: BitchatPacket) = Unit
            override fun sendPacketDirected(packet: BitchatPacket, toPeerID: String): Boolean {
                sentPackets.add(toPeerID to packet)
                return true
            }

            override fun onGossipPublicPacketSeen(packet: BitchatPacket) = Unit
            override fun isBlockedFingerprint(fingerprintHex: String): Boolean = false
            override fun deliverOpenedPrivateMessage(
                senderNoiseKey: ByteArray,
                senderPeerID: String,
                messageID: String,
                content: String,
                timestampMs: Long,
                isForwardSecret: Boolean
            ) {
                openedContents.add(content)
            }
        }

        init {
            courier.attachHost(host)
            pullSync = PullSyncManager(
                courierService = courier,
                hostProvider = { host },
                clock = { nowMs },
                onOutboundAcked = { ackedMessageIds.add(it) }
            )
        }

        fun snapshot(): PeerInfo {
            val caps = if (supportsPullSync) {
                PeerCapabilities.LOCAL_SUPPORTED
            } else {
                PeerCapabilities(PeerCapabilities.PREKEYS.rawValue or PeerCapabilities.PRIVATE_MEDIA.rawValue)
            }
            return PeerInfo(
                id = peerID,
                nickname = "node-$peerID",
                isConnected = true,
                isDirectConnection = true,
                noisePublicKey = staticPub,
                signingPublicKey = edPub.encoded,
                isVerifiedNickname = true,
                lastSeen = nowMs,
                capabilities = caps,
                hasVerifiedAnnouncement = true,
                verifiedAnnouncementNoisePublicKey = staticPub,
                isVerifiedNearby = true
            )
        }

        fun cleanup() {
            pullSync.wipe()
            db.destroyStorage()
        }
    }

    private val nodes = mutableListOf<TestNode>()

    @After
    fun tearDown() {
        nodes.forEach { it.cleanup() }
        nodes.clear()
    }

    @Test
    fun `missing one of three envelopes transfers only that one and ack deletes from sender retry list`() {
        val nowMs = 1_800_000_000_000L
        val sender = TestNode(nowMs, supportsPullSync = true).also { nodes.add(it) }
        val peer = TestNode(nowMs, supportsPullSync = true).also { nodes.add(it) }
        val stockBitchat = TestNode(nowMs, supportsPullSync = false).also { nodes.add(it) }

        sender.peers[peer.peerID] = peer.snapshot()
        sender.peers[stockBitchat.peerID] = stockBitchat.snapshot()
        peer.peers[sender.peerID] = sender.snapshot()

        // Seal 3 outbound envelopes at sender (one addressed to peer, two to third-party recipients).
        val thirdPartyA = LocalPrekeyStore.generateCurve25519KeyPair().second
        val thirdPartyB = LocalPrekeyStore.generateCurve25519KeyPair().second

        val env1 = sender.courier.sealEnvelope("held-1", "msg-1", thirdPartyA, nowMs = nowMs)!!.first
        val env2 = sender.courier.sealEnvelope("held-2", "msg-2", thirdPartyB, nowMs = nowMs)!!.first
        val env3ForPeer = sender.courier.sealEnvelope("secret missing one", "msg-3", peer.staticPub, nowMs = nowMs)!!.first

        sender.pullSync.recordOutboundEnvelope("msg-1", env1, nowMs)
        sender.pullSync.recordOutboundEnvelope("msg-2", env2, nowMs)
        sender.pullSync.recordOutboundEnvelope("msg-3", env3ForPeer, nowMs)
        assertEquals(3, sender.pullSync.outboundCount(nowMs))

        // Peer already holds env1 and env2 in its CourierStore, missing only env3.
        assertTrue(peer.courier.courierStore.deposit(env1, sender.staticPub, CourierDepositTier.VERIFIED, nowMs))
        assertTrue(peer.courier.courierStore.deposit(env2, sender.staticPub, CourierDepositTier.VERIFIED, nowMs))

        // Step 1: Sender syncs -> must send 0xB0 ONLY to pull-sync peer, NEVER to stock bitchat peer.
        assertEquals(1, sender.pullSync.syncConnectedPeers(nowMs))
        assertTrue(sender.sentPackets.none { it.first == stockBitchat.peerID })
        val invPkt = sender.sentPackets.single { it.first == peer.peerID }.second
        assertEquals(MessageType.PULL_INVENTORY.value, invPkt.type)
        sender.sentPackets.clear()

        // Step 2: Peer receives inventory -> sends PULL_WANT requesting ONLY the 1 missing ID!
        assertTrue(peer.pullSync.handlePacket(invPkt, sender.peerID))
        val wantPkt = peer.sentPackets.single().second
        assertEquals(MessageType.PULL_WANT.value, wantPkt.type)
        val wantedList = PullSyncPacket.decodeIdList(wantPkt.payload, allowEmpty = false)!!
        assertEquals(1, wantedList.ids.size)
        peer.sentPackets.clear()

        // Step 3: Sender handles PULL_WANT -> transfers ONLY that 1 PULL_ENVELOPE.
        assertTrue(sender.pullSync.handlePacket(wantPkt, peer.peerID))
        val transferPkts = sender.sentPackets.filter { it.second.type == MessageType.PULL_ENVELOPE.value }
        assertEquals(1, transferPkts.size)
        val envPkt = transferPkts.single().second
        sender.sentPackets.clear()

        // Step 4: Peer handles PULL_ENVELOPE -> opens DM and sends PULL_ACK.
        assertTrue(peer.pullSync.handlePacket(envPkt, sender.peerID))
        assertEquals(listOf("secret missing one"), peer.openedContents)
        val ackPkt = peer.sentPackets.single().second
        assertEquals(MessageType.PULL_ACK.value, ackPkt.type)
        peer.sentPackets.clear()

        // Step 5: Sender handles PULL_ACK -> removes msg-3 from its retry list while keeping msg-1, msg-2!
        assertTrue(sender.pullSync.handlePacket(ackPkt, peer.peerID))
        assertEquals(listOf("msg-3"), sender.ackedMessageIds)
        assertFalse(sender.pullSync.hasOutboundMessage("msg-3", nowMs))
        assertEquals(2, sender.pullSync.outboundCount(nowMs))
    }

    @Test
    fun `stock peers without PULL_SYNC never receive 0xB0 inventory 0xB1 want 0xB2 envelope or 0xB3 ack`() {
        val nowMs = 1_800_000_000_000L
        val sender = TestNode(nowMs, supportsPullSync = true).also { nodes.add(it) }
        val stockWithOtherBits = TestNode(nowMs, supportsPullSync = false).also { nodes.add(it) }
        val stockLegacyNullCaps = TestNode(nowMs, supportsPullSync = false).also { nodes.add(it) }

        sender.peers[stockWithOtherBits.peerID] = stockWithOtherBits.snapshot()
        sender.peers[stockLegacyNullCaps.peerID] = stockLegacyNullCaps.snapshot().copy(capabilities = null)
        stockWithOtherBits.peers[sender.peerID] = sender.snapshot()
        stockLegacyNullCaps.peers[sender.peerID] = sender.snapshot()

        val thirdParty = LocalPrekeyStore.generateCurve25519KeyPair().second
        val env = sender.courier.sealEnvelope("secret-1", "msg-stock-1", thirdParty, nowMs = nowMs)!!.first
        sender.pullSync.recordOutboundEnvelope("msg-stock-1", env, nowMs)
        val envBytes = env.encode()!!
        val envId = java.security.MessageDigest.getInstance("SHA-256").digest(env.ciphertext)

        // 1. Neither periodic sweep nor targeted sync emits 0xB0 PULL_INVENTORY to stock peers.
        assertEquals(0, sender.pullSync.syncConnectedPeers(nowMs))
        assertFalse(sender.pullSync.syncWithPeer(stockWithOtherBits.peerID, nowMs))
        assertFalse(sender.pullSync.syncWithPeer(stockLegacyNullCaps.peerID, nowMs))
        assertTrue(sender.sentPackets.isEmpty())

        fun signedPullPacket(from: TestNode, toPeerID: String, type: MessageType, payload: ByteArray): BitchatPacket {
            val raw = BitchatPacket(
                version = 1u,
                type = type.value,
                senderID = from.peerID.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
                recipientID = toPeerID.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
                timestamp = nowMs.toULong(),
                payload = payload,
                signature = null,
                ttl = 1u
            )
            return from.host.signPacket(raw)!!
        }

        // 2. Even if a stock peer sends 0xB0, 0xB1, or 0xB2, sender refuses them and never sends 0xB1, 0xB2, or 0xB3.
        val fakeInv = PullSyncPacket.IdList(listOf(ByteArray(32) { 0x42 })).encode(allowEmpty = true)!!
        val fakeWant = PullSyncPacket.IdList(listOf(envId)).encode(allowEmpty = false)!!
        val fakeEnvTransfer = PullSyncPacket.EnvelopeTransfer(envId, envBytes).encode()!!

        for (stock in listOf(stockWithOtherBits, stockLegacyNullCaps)) {
            assertFalse(sender.pullSync.handlePacket(signedPullPacket(stock, sender.peerID, MessageType.PULL_INVENTORY, fakeInv), stock.peerID))
            assertFalse(sender.pullSync.handlePacket(signedPullPacket(stock, sender.peerID, MessageType.PULL_WANT, fakeWant), stock.peerID))
            assertFalse(sender.pullSync.handlePacket(signedPullPacket(stock, sender.peerID, MessageType.PULL_ENVELOPE, fakeEnvTransfer), stock.peerID))
        }
        assertTrue(sender.sentPackets.isEmpty())
    }
}
