package com.bitchat.android.mesh

import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.FragmentPayload
import com.bitchat.android.model.NoisePayload
import com.bitchat.android.model.NoisePayloadType
import com.bitchat.android.model.PeerCapabilities
import com.bitchat.android.model.RoutedPacket
import com.bitchat.android.noise.AuthenticatedNoiseSession
import com.bitchat.android.noise.NoiseDecryptionResult
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.KaspaHandoffPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.SpecialRecipients
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class PacketProcessorKaspaHandoffTest {

    private val myPeerID = "1111111111111111"
    private val senderPeerID = "2222222222222222"
    private val otherPeerID = "3333333333333333"

    private val processors = mutableListOf<PacketProcessor>()

    @After
    fun tearDown() {
        processors.forEach(PacketProcessor::shutdown)
        processors.clear()
    }

    private fun hexBytes(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun `directed kaspa handoff and result go only to local handler and are never relayed or cached`() =
        runBlocking {
            val handledTypes = mutableListOf<UByte>()
            val relayed = mutableListOf<BitchatPacket>()
            var lastHandled = CompletableDeferred<Unit>()

            val relayManager = PacketRelayManager(myPeerID).also { rm ->
                rm.delegate = object : PacketRelayManagerDelegate {
                    override fun getNetworkSize(): Int = 2
                    override fun getBroadcastRecipient(): ByteArray = SpecialRecipients.BROADCAST
                    override fun broadcastPacket(routed: RoutedPacket) {
                        relayed += routed.packet
                    }
                    override fun sendToPeer(peerID: String, routed: RoutedPacket): Boolean = false
                }
            }

            val processor = PacketProcessor(myPeerID).also { p ->
                processors += p
                p.delegate = object : PacketProcessorDelegate {
                    override fun validatePacketSecurity(packet: BitchatPacket, peerID: String): Boolean = true
                    override fun updatePeerLastSeen(peerID: String) = Unit
                    override fun getPeerNickname(peerID: String): String? = null
                    override fun getNetworkSize(): Int = 2
                    override fun getBroadcastRecipient(): ByteArray = SpecialRecipients.BROADCAST
                    override fun handleNoiseHandshake(routed: RoutedPacket): Boolean = false
                    override fun handleNoiseEncrypted(routed: RoutedPacket): Boolean = false
                    override suspend fun handleAnnounce(routed: RoutedPacket): Boolean = true
                    override suspend fun handleMessage(routed: RoutedPacket) = Unit
                    override fun handleKaspaHandoff(routed: RoutedPacket): Boolean {
                        handledTypes += routed.packet.type
                        lastHandled.complete(Unit)
                        return true
                    }
                    override suspend fun handleLeave(routed: RoutedPacket) = Unit
                    override fun handleFragment(packet: BitchatPacket): BitchatPacket? = null
                    override fun handleRequestSync(routed: RoutedPacket) = Unit
                    override fun sendAnnouncementToPeer(peerID: String) = Unit
                    override fun relayPacket(routed: RoutedPacket) {
                        relayed += routed.packet
                    }
                    override fun sendToPeer(peerID: String, routed: RoutedPacket): Boolean = false
                }
            }

            val txId = "aa".repeat(32)
            val handoffBytes = KaspaHandoffPacket.Handoff(txId, """{"version":0}""".toByteArray()).encode()!!
            val resultBytes = KaspaHandoffPacket.Result(txId, accepted = true, detail = "ok").encode()!!

            val handoffToMe = BitchatPacket(
                version = 1u,
                type = MessageType.KASPA_PAYMENT_HANDOFF.value,
                senderID = hexBytes(senderPeerID),
                recipientID = hexBytes(myPeerID),
                timestamp = 1UL,
                payload = handoffBytes,
                ttl = 1u
            )
            processor.processPacket(RoutedPacket(handoffToMe, peerID = senderPeerID))
            withTimeout(2_000) { lastHandled.await() }

            lastHandled = CompletableDeferred()
            val resultToMe = BitchatPacket(
                version = 1u,
                type = MessageType.KASPA_PAYMENT_RESULT.value,
                senderID = hexBytes(senderPeerID),
                recipientID = hexBytes(myPeerID),
                timestamp = 2UL,
                payload = resultBytes,
                ttl = 1u
            )
            processor.processPacket(RoutedPacket(resultToMe, peerID = senderPeerID))
            withTimeout(2_000) { lastHandled.await() }

            assertEquals(
                listOf(MessageType.KASPA_PAYMENT_HANDOFF.value, MessageType.KASPA_PAYMENT_RESULT.value),
                handledTypes
            )
            assertTrue(relayed.isEmpty())

            // Even with TTL=7 and small network, another peer's or broadcast 0xB6/0xB7 is never handled or relayed.
            val foreignHandoff = handoffToMe.copy(recipientID = hexBytes(otherPeerID), ttl = 7u)
            val broadcastResult = resultToMe.copy(recipientID = SpecialRecipients.BROADCAST, ttl = 7u)
            relayManager.handlePacketRelay(RoutedPacket(foreignHandoff, peerID = senderPeerID))
            relayManager.handlePacketRelay(RoutedPacket(broadcastResult, peerID = senderPeerID))
            processor.processPacket(RoutedPacket(foreignHandoff, peerID = senderPeerID))
            processor.processPacket(RoutedPacket(broadcastResult, peerID = senderPeerID))
            delay(150)

            assertEquals(2, handledTypes.size)
            assertTrue(relayed.isEmpty())
            relayManager.shutdown()

            // Store-and-forward relay custody never accepts 0xB6 or 0xB7.
            val ctx = RuntimeEnvironment.getApplication()
            val db = MeshCustodyDatabase.openNamedForTests(ctx, "kaspa_custody_excl_${UUID.randomUUID()}.db")
            val sfm = StoreForwardManager(ctx, custodyDb = db)
            try {
                assertFalse(sfm.holdRelayPacket(handoffToMe.copy(ttl = 3u)))
                assertFalse(sfm.holdRelayPacket(resultToMe.copy(ttl = 3u)))
                assertEquals(0, sfm.getRelayCustodyCount())
            } finally {
                sfm.shutdown()
                db.close()
            }
        }

    @Test
    fun `e2 fragmented 0xB6 and 0xB7 packets are never relayed or held in custody`() = runBlocking {
        val relayed = mutableListOf<BitchatPacket>()
        val relayManager = PacketRelayManager(myPeerID).also { rm ->
            rm.delegate = object : PacketRelayManagerDelegate {
                override fun getNetworkSize(): Int = 2
                override fun getBroadcastRecipient(): ByteArray = SpecialRecipients.BROADCAST
                override fun broadcastPacket(routed: RoutedPacket) {
                    relayed += routed.packet
                }
                override fun sendToPeer(peerID: String, routed: RoutedPacket): Boolean = false
            }
        }

        val handoffFragPayload = FragmentPayload(
            fragmentID = FragmentPayload.generateFragmentID(),
            index = 0,
            total = 2,
            originalType = MessageType.KASPA_PAYMENT_HANDOFF.value,
            data = ByteArray(100) { 0x11 }
        ).encode()
        val resultFragPayload = FragmentPayload(
            fragmentID = FragmentPayload.generateFragmentID(),
            index = 0,
            total = 2,
            originalType = MessageType.KASPA_PAYMENT_RESULT.value,
            data = ByteArray(100) { 0x22 }
        ).encode()

        val handoffFragTtl1 = BitchatPacket(
            version = 1u,
            type = MessageType.FRAGMENT.value,
            senderID = hexBytes(senderPeerID),
            recipientID = hexBytes(otherPeerID),
            timestamp = 10UL,
            payload = handoffFragPayload,
            ttl = 1u
        )
        val handoffFragTtl3 = handoffFragTtl1.copy(ttl = 3u)
        val resultFragBroadcast = BitchatPacket(
            version = 1u,
            type = MessageType.FRAGMENT.value,
            senderID = hexBytes(senderPeerID),
            recipientID = SpecialRecipients.BROADCAST,
            timestamp = 11UL,
            payload = resultFragPayload,
            ttl = 3u
        )

        assertTrue(PacketRelayManager.isSingleHopKaspaPacket(handoffFragTtl1))
        assertTrue(PacketRelayManager.isSingleHopKaspaPacket(resultFragBroadcast))

        relayManager.handlePacketRelay(RoutedPacket(handoffFragTtl1, peerID = senderPeerID))
        relayManager.handlePacketRelay(RoutedPacket(handoffFragTtl3, peerID = senderPeerID))
        relayManager.handlePacketRelay(RoutedPacket(resultFragBroadcast, peerID = senderPeerID))
        assertTrue("Fragmented 0xB6/0xB7 must never be relayed", relayed.isEmpty())
        relayManager.shutdown()

        val ctx = RuntimeEnvironment.getApplication()
        val db = MeshCustodyDatabase.openNamedForTests(ctx, "kaspa_frag_custody_${UUID.randomUUID()}.db")
        val sfm = StoreForwardManager(ctx, custodyDb = db)
        try {
            assertFalse(sfm.holdRelayPacket(handoffFragTtl3))
            assertFalse(sfm.holdRelayPacket(resultFragBroadcast))
            assertEquals(0, sfm.getRelayCustodyCount())
        } finally {
            sfm.shutdown()
            db.close()
        }
    }

    @Test
    fun `e3 Noise-encrypted 0xB6 and 0xB7 payloads dispatch to onKaspaHandoffReceived and fail closed on decrypt failure`() =
        runBlocking {
            val received = mutableListOf<Triple<String, MessageType, ByteArray>>()
            val txId = "bb".repeat(32)
            val handoffBytes = KaspaHandoffPacket.Handoff(txId, """{"version":0}""".toByteArray()).encode()!!
            val resultBytes = KaspaHandoffPacket.Result(txId, accepted = true, detail = "ok").encode()!!

            val handoffNoise = NoisePayload(NoisePayloadType.KASPA_PAYMENT_HANDOFF, handoffBytes).encode()
            val resultNoise = NoisePayload(NoisePayloadType.KASPA_PAYMENT_RESULT, resultBytes).encode()
            assertEquals(NoisePayloadType.KASPA_PAYMENT_HANDOFF, NoisePayload.decode(handoffNoise)?.type)
            assertEquals(NoisePayloadType.KASPA_PAYMENT_RESULT, NoisePayload.decode(resultNoise)?.type)

            val fakeSession = AuthenticatedNoiseSession(ByteArray(32) { 1 }, ByteArray(32) { 2 })
            var decryptMap = mapOf(
                "cipher-handoff" to handoffNoise,
                "cipher-result" to resultNoise
            )

            val handler = MessageHandler(myPeerID, RuntimeEnvironment.getApplication())
            handler.delegate = object : MessageHandlerDelegate {
                override fun addOrUpdatePeer(peerID: String, nickname: String): Boolean = true
                override fun removePeer(peerID: String) = Unit
                override fun updatePeerNickname(peerID: String, nickname: String) = Unit
                override fun getPeerNickname(peerID: String): String? = null
                override fun getNetworkSize(): Int = 2
                override fun getMyNickname(): String? = "me"
                override fun getPeerInfo(peerID: String): PeerInfo? = null
                override fun updatePeerInfoFromVerifiedAnnouncement(
                    peerID: String,
                    nickname: String,
                    noisePublicKey: ByteArray,
                    signingPublicKey: ByteArray,
                    isVerified: Boolean,
                    capabilities: PeerCapabilities?
                ): Boolean = true
                override fun sendPacket(packet: BitchatPacket) = Unit
                override fun relayPacket(routed: RoutedPacket) = Unit
                override fun getBroadcastRecipient(): ByteArray = SpecialRecipients.BROADCAST
                override fun verifySignature(packet: BitchatPacket, peerID: String): Boolean = true
                override fun encryptForPeer(data: ByteArray, recipientPeerID: String): ByteArray? = null
                override fun decryptFromPeer(encryptedData: ByteArray, senderPeerID: String): NoiseDecryptionResult? {
                    val plain = decryptMap[String(encryptedData, Charsets.UTF_8)] ?: return null
                    return NoiseDecryptionResult(plain, fakeSession)
                }
                override fun verifyEd25519Signature(signature: ByteArray, data: ByteArray, publicKey: ByteArray): Boolean = true
                override fun hasNoiseSession(peerID: String): Boolean = true
                override fun initiateNoiseHandshake(peerID: String) = Unit
                override fun processNoiseHandshakeMessage(payload: ByteArray, peerID: String): ByteArray? = null
                override fun decryptChannelMessage(encryptedContent: ByteArray, channel: String): String? = null
                override fun onMessageReceived(message: BitchatMessage) = Unit
                override fun onChannelLeave(channel: String, fromPeer: String) = Unit
                override fun onDeliveryAckReceived(messageID: String, peerID: String) = Unit
                override fun onReadReceiptReceived(messageID: String, peerID: String) = Unit
                override fun onVerifyChallengeReceived(peerID: String, payload: ByteArray, timestampMs: Long) = Unit
                override fun onVerifyResponseReceived(peerID: String, payload: ByteArray, timestampMs: Long) = Unit
                override fun onKaspaHandoffReceived(peerID: String, type: MessageType, payload: ByteArray) {
                    received += Triple(peerID, type, payload)
                }
            }

            val pktHandoff = BitchatPacket(
                version = 1u,
                type = MessageType.NOISE_ENCRYPTED.value,
                senderID = hexBytes(senderPeerID),
                recipientID = hexBytes(myPeerID),
                timestamp = 100UL,
                payload = "cipher-handoff".toByteArray(),
                ttl = 0u
            )
            val pktResult = pktHandoff.copy(timestamp = 101UL, payload = "cipher-result".toByteArray())
            val pktBad = pktHandoff.copy(timestamp = 102UL, payload = "bad-cipher".toByteArray())

            assertTrue(handler.handleNoiseEncrypted(RoutedPacket(pktHandoff, peerID = senderPeerID)))
            assertTrue(handler.handleNoiseEncrypted(RoutedPacket(pktResult, peerID = senderPeerID)))
            assertFalse(handler.handleNoiseEncrypted(RoutedPacket(pktBad, peerID = senderPeerID)))

            assertEquals(2, received.size)
            assertEquals(senderPeerID, received[0].first)
            assertEquals(MessageType.KASPA_PAYMENT_HANDOFF, received[0].second)
            assertTrue(received[0].third.contentEquals(handoffBytes))
            assertEquals(MessageType.KASPA_PAYMENT_RESULT, received[1].second)
            assertTrue(received[1].third.contentEquals(resultBytes))
        }
}
