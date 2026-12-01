package com.bitchat.android.mesh

import com.bitchat.android.crypto.EncryptionService
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.PeerCapabilities
import com.bitchat.android.model.RoutedPacket
import com.bitchat.android.noise.NoiseDecryptionResult
import com.bitchat.android.noise.NoisePeerIdentity
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.SpecialRecipients
import com.bitchat.android.util.AppConstants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.security.SecureRandom
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
class KeepaliveTtlTest {
    private val processors = mutableListOf<PacketProcessor>()

    private class Ed25519EncryptionService : EncryptionService(RuntimeEnvironment.getApplication()) {
        override fun initialize() = Unit

        override fun verifyEd25519Signature(
            signature: ByteArray,
            data: ByteArray,
            publicKeyBytes: ByteArray
        ): Boolean = try {
            val signer = Ed25519Signer()
            signer.init(false, Ed25519PublicKeyParameters(publicKeyBytes, 0))
            signer.update(data, 0, data.size)
            signer.verifySignature(signature)
        } catch (_: Exception) {
            false
        }
    }

    @After
    fun tearDown() {
        processors.forEach(PacketProcessor::shutdown)
    }

    @Test
    fun `keepalive ANNOUNCE uses TTL 0 and receiving peer processes without relaying`() = runBlocking {
        assertEquals(0u.toUByte(), AppConstants.SYNC_TTL_HOPS)

        val gen = Ed25519KeyPairGenerator().apply { init(Ed25519KeyGenerationParameters(SecureRandom())) }
        val keyPair = gen.generateKeyPair()
        val privKey = keyPair.private as Ed25519PrivateKeyParameters
        val signingPub = (keyPair.public as Ed25519PublicKeyParameters).encoded
        val staticNoisePub = ByteArray(32) { 0x42 }
        val senderPeerID = NoisePeerIdentity.derivePeerID(staticNoisePub)!!
        val receiverPeerID = "9988776655443322"

        val sign: (ByteArray) -> ByteArray = { data ->
            Ed25519Signer().apply {
                init(true, privKey)
                update(data, 0, data.size)
            }.generateSignature()
        }

        val now = System.currentTimeMillis().toULong()
        val keepalive1 = DirectLinkAnnouncementPolicy.buildSignedAnnouncePacket(
            senderPeerID = senderPeerID,
            nickname = "alice",
            staticPublicKey = staticNoisePub,
            signingPublicKey = signingPub,
            ttl = AppConstants.SYNC_TTL_HOPS,
            timestampMs = now,
            sign = sign
        )!!
        val keepalive2 = DirectLinkAnnouncementPolicy.buildSignedAnnouncePacket(
            senderPeerID = senderPeerID,
            nickname = "alice",
            staticPublicKey = staticNoisePub,
            signingPublicKey = signingPub,
            ttl = AppConstants.SYNC_TTL_HOPS,
            timestampMs = now + 30_000UL,
            sign = sign
        )!!
        assertEquals(0u.toUByte(), keepalive1.ttl)
        assertEquals(0u.toUByte(), keepalive2.ttl)

        val encryption = Ed25519EncryptionService()
        val securityManager = SecurityManager(encryption, receiverPeerID)
        val peerManager = PeerManager()
        val messageHandler = MessageHandler(receiverPeerID, RuntimeEnvironment.getApplication())
        messageHandler.delegate = object : MessageHandlerDelegate {
            override fun addOrUpdatePeer(peerID: String, nickname: String): Boolean =
                peerManager.addOrUpdatePeer(peerID, nickname)

            override fun removePeer(peerID: String) = peerManager.removePeer(peerID)
            override fun updatePeerNickname(peerID: String, nickname: String) {
                peerManager.addOrUpdatePeer(peerID, nickname)
            }

            override fun getPeerNickname(peerID: String): String? = peerManager.getPeerNickname(peerID)
            override fun getNetworkSize(): Int = peerManager.getActivePeerCount()
            override fun getMyNickname(): String? = "bob"
            override fun getPeerInfo(peerID: String): PeerInfo? = peerManager.getPeerInfo(peerID)
            override fun updatePeerInfoFromVerifiedAnnouncement(
                peerID: String,
                nickname: String,
                noisePublicKey: ByteArray,
                signingPublicKey: ByteArray,
                isVerified: Boolean,
                capabilities: PeerCapabilities?
            ): Boolean = peerManager.updatePeerInfoFromVerifiedAnnouncement(
                peerID,
                nickname,
                noisePublicKey,
                signingPublicKey,
                isVerified,
                capabilities
            )

            override fun sendPacket(packet: BitchatPacket) = Unit
            override fun relayPacket(routed: RoutedPacket) = Unit
            override fun getBroadcastRecipient(): ByteArray = SpecialRecipients.BROADCAST
            override fun verifySignature(packet: BitchatPacket, peerID: String): Boolean = true
            override fun encryptForPeer(data: ByteArray, recipientPeerID: String): ByteArray? = null
            override fun decryptFromPeer(encryptedData: ByteArray, senderPeerID: String): NoiseDecryptionResult? = null
            override fun verifyEd25519Signature(signature: ByteArray, data: ByteArray, publicKey: ByteArray): Boolean = true
            override fun hasNoiseSession(peerID: String): Boolean = false
            override fun initiateNoiseHandshake(peerID: String) = Unit
            override fun processNoiseHandshakeMessage(payload: ByteArray, peerID: String): ByteArray? = null
            override fun decryptChannelMessage(encryptedContent: ByteArray, channel: String): String? = null
            override fun onMessageReceived(message: BitchatMessage) = Unit
            override fun onChannelLeave(channel: String, fromPeer: String) = Unit
            override fun onDeliveryAckReceived(messageID: String, peerID: String) = Unit
            override fun onReadReceiptReceived(messageID: String, peerID: String) = Unit
            override fun onVerifyChallengeReceived(peerID: String, payload: ByteArray, timestampMs: Long) = Unit
            override fun onVerifyResponseReceived(peerID: String, payload: ByteArray, timestampMs: Long) = Unit
        }

        val relayed = Collections.synchronizedList(mutableListOf<RoutedPacket>())
        val relaySignal = CompletableDeferred<RoutedPacket>()
        val lastSeenSignals = ArrayDeque<CompletableDeferred<String>>().apply {
            addLast(CompletableDeferred())
            addLast(CompletableDeferred())
            addLast(CompletableDeferred())
        }
        val processor = PacketProcessor(receiverPeerID).also {
            processors += it
            it.delegate = object : PacketProcessorDelegate {
                override fun validatePacketSecurity(packet: BitchatPacket, peerID: String): Boolean =
                    securityManager.validatePacket(packet, peerID)

                override fun updatePeerLastSeen(peerID: String) {
                    peerManager.updatePeerLastSeen(peerID)
                    synchronized(lastSeenSignals) {
                        lastSeenSignals.removeFirstOrNull()
                    }?.complete(peerID)
                }

                override fun getPeerNickname(peerID: String): String? = peerManager.getPeerNickname(peerID)
                override fun getNetworkSize(): Int = peerManager.getActivePeerCount().coerceAtLeast(1)
                override fun getBroadcastRecipient(): ByteArray = SpecialRecipients.BROADCAST
                override fun handleNoiseHandshake(routed: RoutedPacket): Boolean = false
                override fun handleNoiseEncrypted(routed: RoutedPacket): Boolean = false
                override suspend fun handleAnnounce(routed: RoutedPacket): Boolean =
                    messageHandler.handleAnnounceWithResult(routed) is AnnounceHandlingResult.Accepted

                override suspend fun handleMessage(routed: RoutedPacket) = Unit
                override suspend fun handleLeave(routed: RoutedPacket) = Unit
                override fun handleFragment(packet: BitchatPacket): BitchatPacket? = null
                override fun handleRequestSync(routed: RoutedPacket) = Unit
                override fun sendAnnouncementToPeer(peerID: String) = Unit
                override fun relayPacket(routed: RoutedPacket) {
                    relayed.add(routed)
                    relaySignal.complete(routed)
                }

                override fun sendToPeer(peerID: String, routed: RoutedPacket): Boolean = false
            }
        }

        val sig1 = lastSeenSignals[0]
        val sig2 = lastSeenSignals[1]
        val sig3 = lastSeenSignals[2]

        processor.processPacket(RoutedPacket(keepalive1, senderPeerID, "ble-addr"))
        assertEquals(senderPeerID, withTimeout(1_000) { sig1.await() })
        assertNotNull(peerManager.getPeerInfo(senderPeerID))
        assertEquals("alice", peerManager.getPeerNickname(senderPeerID))

        processor.processPacket(RoutedPacket(keepalive2, senderPeerID, "ble-addr"))
        assertEquals(senderPeerID, withTimeout(1_000) { sig2.await() })

        // Same FIFO peer worker finishes handlePacketRelay for keepalive1 & keepalive2 before regularAnnounce runs;
        // once regularAnnounce relays, only it may be present.
        val regularAnnounce = DirectLinkAnnouncementPolicy.buildSignedAnnouncePacket(
            senderPeerID = senderPeerID,
            nickname = "alice",
            staticPublicKey = staticNoisePub,
            signingPublicKey = signingPub,
            ttl = AppConstants.MESSAGE_TTL_HOPS,
            timestampMs = now + 60_000UL,
            sign = sign
        )!!
        processor.processPacket(RoutedPacket(regularAnnounce, senderPeerID, "ble-addr"))
        assertEquals(senderPeerID, withTimeout(1_000) { sig3.await() })
        val relayedFirst = withTimeout(1_000) { relaySignal.await() }
        assertEquals(1, relayed.size)
        assertEquals((AppConstants.MESSAGE_TTL_HOPS - 1u).toUByte(), relayedFirst.packet.ttl)
        assertEquals(now + 60_000UL, relayedFirst.packet.timestamp)
        assertTrue(
            "Keepalives with TTL=0 must not be relayed",
            relayed.none { it.packet.timestamp == now || it.packet.timestamp == now + 30_000UL }
        )
    }
}
