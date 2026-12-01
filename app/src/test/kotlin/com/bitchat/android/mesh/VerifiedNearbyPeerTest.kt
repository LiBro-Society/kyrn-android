package com.bitchat.android.mesh

import com.bitchat.android.crypto.EncryptionService
import com.bitchat.android.model.AuthenticatedPeerState
import com.bitchat.android.model.IdentityAnnouncement
import com.bitchat.android.model.PeerCapabilities
import com.bitchat.android.model.RoutedPacket
import com.bitchat.android.noise.NoiseHandshakeProcessingResult
import com.bitchat.android.noise.NoisePeerIdentity
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.SpecialRecipients
import com.bitchat.android.util.AppConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class VerifiedNearbyPeerTest {

    private class FakeEncryptionService : EncryptionService(RuntimeEnvironment.getApplication()) {
        var nextHandshakeResult: NoiseHandshakeProcessingResult = NoiseHandshakeProcessingResult(null, false)

        override fun initialize() = Unit

        override fun verifyEd25519Signature(signature: ByteArray, data: ByteArray, publicKeyBytes: ByteArray): Boolean = true

        override fun processHandshakeMessageWithResult(data: ByteArray, peerID: String): NoiseHandshakeProcessingResult =
            nextHandshakeResult
    }

    private fun peerBytes(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private class Harness {
        val myPeerID = "1111222233334444"
        val noiseKey = ByteArray(32) { 0x3A }
        val signingKey = ByteArray(32) { 0x4B }
        val peerID = NoisePeerIdentity.derivePeerID(noiseKey)!!
        val sessionToken = ByteArray(32) { 0x5C }

        val encryption = FakeEncryptionService()
        val peerManager = PeerManager()
        val security = SecurityManager(encryption, myPeerID)
        val messageHandler = MessageHandler(myPeerID, RuntimeEnvironment.getApplication())
        private val authScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val authCoordinator = AuthenticatedPeerStateCoordinator(
            scope = authScope,
            authenticatedSessionProvider = { null },
            withAuthenticatedSession = { _, _, _ -> false },
            store = object : AuthenticatedPeerStateStore {
                override fun load(fingerprint: String): AuthenticatedPeerState? = null
                override fun persist(
                    fingerprint: String,
                    state: AuthenticatedPeerState,
                    onCommitted: () -> Unit
                ): Boolean {
                    onCommitted()
                    return true
                }
                override fun isPrivateMediaPinned(fingerprint: String): Boolean = false
            },
            localStateProvider = { AuthenticatedPeerState(PeerCapabilities.LOCAL_SUPPORTED, ByteArray(32) { 1 }) },
            applyAuthenticatedState = peerManager::applyAuthenticatedPeerState,
            sendState = { _, _, _ -> false },
            onResolution = {}
        )

        init {
            encryption.onSessionLost = { id -> peerManager.clearPeerVerifiedNearby(id) }
            messageHandler.delegate = object : MessageHandlerDelegate {
                override fun addOrUpdatePeer(peerID: String, nickname: String): Boolean =
                    peerManager.addOrUpdatePeer(peerID, nickname)

                override fun removePeer(peerID: String) = peerManager.removePeer(peerID)
                override fun updatePeerNickname(peerID: String, nickname: String) {
                    peerManager.addOrUpdatePeer(peerID, nickname)
                }

                override fun getPeerNickname(peerID: String): String? = peerManager.getPeerNickname(peerID)
                override fun getNetworkSize(): Int = peerManager.getActivePeerCount()
                override fun getMyNickname(): String? = "me"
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
                override fun decryptFromPeer(
                    encryptedData: ByteArray,
                    senderPeerID: String
                ): com.bitchat.android.noise.NoiseDecryptionResult? = null
                override fun verifyEd25519Signature(
                    signature: ByteArray,
                    data: ByteArray,
                    publicKey: ByteArray
                ): Boolean = true
                override fun hasNoiseSession(peerID: String): Boolean = false
                override fun initiateNoiseHandshake(peerID: String) = Unit
                override fun processNoiseHandshakeMessage(payload: ByteArray, peerID: String): ByteArray? = null
                override fun decryptChannelMessage(encryptedContent: ByteArray, channel: String): String? = null
                override fun onMessageReceived(message: com.bitchat.android.model.BitchatMessage) = Unit
                override fun onChannelLeave(channel: String, fromPeer: String) = Unit
                override fun onDeliveryAckReceived(messageID: String, peerID: String) = Unit
                override fun onReadReceiptReceived(messageID: String, peerID: String) = Unit
                override fun onVerifyChallengeReceived(peerID: String, payload: ByteArray, timestampMs: Long) = Unit
                override fun onVerifyResponseReceived(peerID: String, payload: ByteArray, timestampMs: Long) = Unit
            }

            security.delegate = object : SecurityManagerDelegate {
                override fun onKeyExchangeCompleted(
                    peerID: String,
                    authenticatedRemoteStaticKey: ByteArray,
                    authenticatedSessionToken: ByteArray,
                    directRelayAddress: String?,
                    ingressLinkID: String?
                ) {
                    authCoordinator.onSessionAuthenticated(peerID, authenticatedRemoteStaticKey, authenticatedSessionToken)
                    if (directRelayAddress != null) {
                        peerManager.markPeerVerifiedNearby(peerID, directRelayAddress, ingressLinkID)
                    }
                }

                override fun sendHandshakeResponse(peerID: String, response: ByteArray) = Unit
                override fun getPeerInfo(peerID: String): PeerInfo? = peerManager.getPeerInfo(peerID)
            }
        }

        fun close() {
            authScope.cancel()
            peerManager.shutdown()
            security.shutdown()
            messageHandler.shutdown()
        }
    }

    @Test
    fun `copied and relayed announces without completed direct handshake never mark peer verified nearby`() = runBlocking {
        val harness = Harness()
        val myPeerID = harness.myPeerID
        val noiseKey = harness.noiseKey
        val signingKey = harness.signingKey
        val peerID = harness.peerID
        val sessionToken = harness.sessionToken
        val encryption = harness.encryption
        val peerManager = harness.peerManager
        val security = harness.security
        val messageHandler = harness.messageHandler

        try {
            val nowMs = System.currentTimeMillis().toULong()
            // 1. Valid signed announce (replayed/copied) arrives WITHOUT any Noise handshake
            val announcePayload = IdentityAnnouncement.forLocalPeer("alice", noiseKey, signingKey).encode()!!
            val copiedAnnounce = BitchatPacket(
                version = 1u,
                type = MessageType.ANNOUNCE.value,
                senderID = peerBytes(peerID),
                recipientID = SpecialRecipients.BROADCAST,
                timestamp = nowMs,
                payload = announcePayload,
                signature = ByteArray(64) { 7 },
                ttl = AppConstants.MESSAGE_TTL_HOPS
            )
            assertTrue(
                messageHandler.handleAnnounceWithResult(
                    RoutedPacket(copiedAnnounce, peerID, relayAddress = "relayed-addr", ingressLinkID = "link-1")
                ) is AnnounceHandlingResult.Accepted
            )
            assertFalse(peerManager.isPeerVerifiedNearby(peerID))
            assertFalse(peerManager.getPeerInfo(peerID)!!.isVerifiedNearby)

            // 2. Relayed handshake (ttl < maxTtl => directRelayAddress == null) does NOT verify nearby
            encryption.nextHandshakeResult = NoiseHandshakeProcessingResult(
                response = null,
                establishedNow = true,
                authenticatedRemoteStaticKey = noiseKey,
                authenticatedSessionToken = sessionToken
            )
            val relayedHandshake = BitchatPacket(
                version = 1u,
                type = MessageType.NOISE_HANDSHAKE.value,
                senderID = peerBytes(peerID),
                recipientID = peerBytes(myPeerID),
                timestamp = 1_001_000UL,
                payload = byteArrayOf(1, 2, 3),
                ttl = (AppConstants.MESSAGE_TTL_HOPS - 1u).toUByte()
            )
            assertTrue(security.handleNoiseHandshake(RoutedPacket(relayedHandshake, peerID, relayAddress = "AA:BB:CC:DD:EE:01")))
            assertFalse(peerManager.isPeerVerifiedNearby(peerID))

            // 3. Direct max-TTL Noise handshake DOES mark peer verified nearby
            val directHandshake = relayedHandshake.copy(
                payload = byteArrayOf(4, 5, 6),
                ttl = AppConstants.MESSAGE_TTL_HOPS
            )
            assertTrue(
                security.handleNoiseHandshake(
                    RoutedPacket(directHandshake, peerID, relayAddress = "AA:BB:CC:DD:EE:01", ingressLinkID = "link-1")
                )
            )
            assertTrue(peerManager.isPeerVerifiedNearby(peerID))
            assertTrue(peerManager.getPeerInfo(peerID)!!.isVerifiedNearby)

            // Subsequent announce refresh retains verified-nearby while session is live
            peerManager.updatePeerInfoFromVerifiedAnnouncement(
                peerID, "alice", noiseKey, signingKey, isVerified = true, capabilities = null
            )
            assertTrue(peerManager.isPeerVerifiedNearby(peerID))

            // 4a. Session loss clears verified-nearby even before peer object is removed
            encryption.removePeer(peerID)
            assertFalse(peerManager.isPeerVerifiedNearby(peerID))
            assertFalse(peerManager.getPeerInfo(peerID)!!.isVerifiedNearby)

            // 4b. Re-establish direct handshake then prune peer -> cleared and stays false on new copied announce
            encryption.nextHandshakeResult = NoiseHandshakeProcessingResult(
                response = null,
                establishedNow = true,
                authenticatedRemoteStaticKey = noiseKey,
                authenticatedSessionToken = sessionToken
            )
            val rehandshaked = directHandshake.copy(payload = byteArrayOf(7, 8, 9))
            assertTrue(
                security.handleNoiseHandshake(
                    RoutedPacket(rehandshaked, peerID, relayAddress = "AA:BB:CC:DD:EE:01", ingressLinkID = "link-2")
                )
            )
            assertTrue(peerManager.isPeerVerifiedNearby(peerID))

            peerManager.removePeer(peerID)
            assertFalse(peerManager.isPeerVerifiedNearby(peerID))

            peerManager.updatePeerInfoFromVerifiedAnnouncement(
                peerID, "alice", noiseKey, signingKey, isVerified = true, capabilities = null
            )
            assertFalse(peerManager.isPeerVerifiedNearby(peerID))
        } finally {
            harness.close()
        }
    }

    @Test
    fun `dropping direct link clears verified nearby while Noise session continues`() = runBlocking {
        val harness = Harness()
        val myPeerID = harness.myPeerID
        val noiseKey = harness.noiseKey
        val signingKey = harness.signingKey
        val peerID = harness.peerID
        val sessionToken = harness.sessionToken
        val peerManager = harness.peerManager
        var isDirect = true
        peerManager.isPeerDirectlyConnected = { id -> id == peerID && isDirect }

        try {
            peerManager.updatePeerInfoFromVerifiedAnnouncement(
                peerID, "alice", noiseKey, signingKey, isVerified = true, capabilities = null
            )
            harness.encryption.nextHandshakeResult = NoiseHandshakeProcessingResult(
                response = null,
                establishedNow = true,
                authenticatedRemoteStaticKey = noiseKey,
                authenticatedSessionToken = sessionToken
            )
            val directHandshake = BitchatPacket(
                version = 1u,
                type = MessageType.NOISE_HANDSHAKE.value,
                senderID = peerBytes(peerID),
                recipientID = peerBytes(myPeerID),
                timestamp = 2_000_000UL,
                payload = byteArrayOf(10, 11, 12),
                ttl = AppConstants.MESSAGE_TTL_HOPS
            )
            assertTrue(
                harness.security.handleNoiseHandshake(
                    RoutedPacket(directHandshake, peerID, relayAddress = "AA:BB:CC:DD:EE:02", ingressLinkID = "link-1")
                )
            )
            assertTrue(peerManager.isPeerVerifiedNearby(peerID))
            assertTrue(peerManager.getPeerInfo(peerID)!!.isVerifiedNearby)
            assertTrue(peerID in peerManager.getVerifiedNearbyPeerIDs())

            // Direct link drops while peer remains connected via multi-hop relay and Noise session stays alive
            isDirect = false
            assertTrue(peerManager.isPeerActive(peerID))
            assertTrue(peerManager.isPeerVerified(peerID))
            assertFalse(peerManager.getPeerInfo(peerID)!!.isDirectConnection)
            assertFalse(peerManager.isPeerVerifiedNearby(peerID))
            assertFalse(peerManager.getPeerInfo(peerID)!!.isVerifiedNearby)
            assertFalse(peerID in peerManager.getVerifiedNearbyPeerIDs())

            // Disconnect callback also clears persisted verified-nearby flag so relayed traffic cannot revive it
            peerManager.clearPeerVerifiedNearby(peerID)
            peerManager.updatePeerInfoFromVerifiedAnnouncement(
                peerID, "alice", noiseKey, signingKey, isVerified = true, capabilities = null
            )
            isDirect = true
            assertFalse(peerManager.isPeerVerifiedNearby(peerID))
            assertFalse(peerManager.getPeerInfo(peerID)!!.isVerifiedNearby)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `two direct links for same peer clear verified nearby when handshake link drops`() = runBlocking {
        val harness = Harness()
        val myPeerID = harness.myPeerID
        val noiseKey = harness.noiseKey
        val signingKey = harness.signingKey
        val peerID = harness.peerID
        val sessionToken = harness.sessionToken
        val peerManager = harness.peerManager
        val linkToPeer = mutableMapOf(
            "AA:BB:CC:DD:EE:01" to peerID,
            "AA:BB:CC:DD:EE:02" to peerID
        )
        peerManager.isPeerDirectlyConnected = { id -> linkToPeer.containsValue(id) }

        try {
            peerManager.updatePeerInfoFromVerifiedAnnouncement(
                peerID, "alice", noiseKey, signingKey, isVerified = true, capabilities = null
            )
            harness.encryption.nextHandshakeResult = NoiseHandshakeProcessingResult(
                response = null,
                establishedNow = true,
                authenticatedRemoteStaticKey = noiseKey,
                authenticatedSessionToken = sessionToken
            )
            val directHandshake = BitchatPacket(
                version = 1u,
                type = MessageType.NOISE_HANDSHAKE.value,
                senderID = peerBytes(peerID),
                recipientID = peerBytes(myPeerID),
                timestamp = 3_000_000UL,
                payload = byteArrayOf(13, 14, 15),
                ttl = AppConstants.MESSAGE_TTL_HOPS
            )
            assertTrue(
                harness.security.handleNoiseHandshake(
                    RoutedPacket(
                        directHandshake,
                        peerID,
                        relayAddress = "AA:BB:CC:DD:EE:01",
                        ingressLinkID = "link-1"
                    )
                )
            )
            assertTrue(peerManager.isPeerVerifiedNearby(peerID))

            // Dropping the other (copied-announce) link keeps verified-nearby because the handshake link is still up
            linkToPeer.remove("AA:BB:CC:DD:EE:02")
            peerManager.onDirectLinkDisconnected(
                deviceAddress = "AA:BB:CC:DD:EE:02",
                linkID = "link-2",
                peerID = peerID,
                hasOtherDirectLink = linkToPeer.containsValue(peerID)
            )
            assertTrue(peerManager.isPeerVerifiedNearby(peerID))

            // Restore second link, then drop the handshake link itself: badge must clear immediately
            linkToPeer["AA:BB:CC:DD:EE:02"] = peerID
            linkToPeer.remove("AA:BB:CC:DD:EE:01")
            peerManager.onDirectLinkDisconnected(
                deviceAddress = "AA:BB:CC:DD:EE:01",
                linkID = "link-1",
                peerID = peerID,
                hasOtherDirectLink = linkToPeer.containsValue(peerID)
            )
            assertTrue(peerManager.getPeerInfo(peerID)!!.isDirectConnection)
            assertFalse(peerManager.isPeerVerifiedNearby(peerID))
            assertFalse(peerManager.getPeerInfo(peerID)!!.isVerifiedNearby)
            assertFalse(peerID in peerManager.getVerifiedNearbyPeerIDs())
        } finally {
            harness.close()
        }
    }
}
