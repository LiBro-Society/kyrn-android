package com.bitchat.android.mesh

import com.bitchat.android.model.AuthenticatedPeerState
import com.bitchat.android.model.PeerCapabilities
import com.bitchat.android.model.RoutedPacket
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.NostrCarrierPacket
import com.bitchat.android.protocol.SpecialRecipients
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PacketProcessorNostrCarrierTest {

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
    fun `NOSTR_CARRIER routes directed-to-me locally, relays other-directed without handling, and handles+relays broadcast`() =
        runBlocking {
            val handledPayloads = mutableListOf<ByteArray>()
            val relayedPayloads = mutableListOf<ByteArray>()
            var lastHandled = CompletableDeferred<Unit>()
            var lastRelayed = CompletableDeferred<Unit>()

            val processor = PacketProcessor(myPeerID).also {
                processors += it
                it.delegate = object : PacketProcessorDelegate {
                    override fun validatePacketSecurity(packet: BitchatPacket, peerID: String): Boolean = true
                    override fun updatePeerLastSeen(peerID: String) = Unit
                    override fun getPeerNickname(peerID: String): String? = null
                    override fun getNetworkSize(): Int = 1
                    override fun getBroadcastRecipient(): ByteArray = SpecialRecipients.BROADCAST
                    override fun handleNoiseHandshake(routed: RoutedPacket): Boolean = false
                    override fun handleNoiseEncrypted(routed: RoutedPacket): Boolean = false
                    override suspend fun handleAnnounce(routed: RoutedPacket): Boolean = true
                    override suspend fun handleMessage(routed: RoutedPacket) = Unit
                    override fun handleNostrCarrier(routed: RoutedPacket): Boolean {
                        handledPayloads += routed.packet.payload
                        lastHandled.complete(Unit)
                        return true
                    }
                    override suspend fun handleLeave(routed: RoutedPacket) = Unit
                    override fun handleFragment(packet: BitchatPacket): BitchatPacket? = null
                    override fun handleRequestSync(routed: RoutedPacket) = Unit
                    override fun sendAnnouncementToPeer(peerID: String) = Unit
                    override fun relayPacket(routed: RoutedPacket) {
                        relayedPayloads += routed.packet.payload
                        lastRelayed.complete(Unit)
                    }
                    override fun sendToPeer(peerID: String, routed: RoutedPacket): Boolean = false
                }
            }

            val carrierToMe = NostrCarrierPacket.forEvent(
                NostrCarrierPacket.Direction.ACCOUNT_UPLINK,
                """{"id":"1"}""".toByteArray()
            )!!.encode()!!
            val carrierToOther = NostrCarrierPacket.forEvent(
                NostrCarrierPacket.Direction.ACCOUNT_UPLINK,
                """{"id":"2"}""".toByteArray()
            )!!.encode()!!
            val carrierBroadcast = NostrCarrierPacket.forLegacyChannel(
                NostrCarrierPacket.Direction.FROM_GATEWAY,
                "9q8yy",
                """{"id":"3"}""".toByteArray()
            )!!.encode()!!

            // 1. Addressed to me -> handled, NOT relayed.
            processor.processPacket(
                RoutedPacket(
                    BitchatPacket(
                        version = 1u,
                        type = MessageType.NOSTR_CARRIER.value,
                        senderID = hexBytes(senderPeerID),
                        recipientID = hexBytes(myPeerID),
                        timestamp = 1UL,
                        payload = carrierToMe,
                        ttl = 5u
                    ),
                    peerID = senderPeerID
                )
            )
            withTimeout(5_000) { lastHandled.await() }
            delay(50)
            assertEquals(1, handledPayloads.size)
            assertEquals(0, relayedPayloads.size)

            // 2. Addressed to someone else -> relayed, NOT handled.
            processor.processPacket(
                RoutedPacket(
                    BitchatPacket(
                        version = 1u,
                        type = MessageType.NOSTR_CARRIER.value,
                        senderID = hexBytes(senderPeerID),
                        recipientID = hexBytes(otherPeerID),
                        timestamp = 2UL,
                        payload = carrierToOther,
                        ttl = 5u
                    ),
                    peerID = senderPeerID
                )
            )
            withTimeout(5_000) { lastRelayed.await() }
            delay(50)
            assertEquals(1, handledPayloads.size)
            assertEquals(1, relayedPayloads.size)

            // 3. Broadcast -> handled AND relayed.
            lastHandled = CompletableDeferred()
            lastRelayed = CompletableDeferred()
            processor.processPacket(
                RoutedPacket(
                    BitchatPacket(
                        version = 1u,
                        type = MessageType.NOSTR_CARRIER.value,
                        senderID = hexBytes(senderPeerID),
                        recipientID = SpecialRecipients.BROADCAST,
                        timestamp = 3UL,
                        payload = carrierBroadcast,
                        ttl = 5u
                    ),
                    peerID = senderPeerID
                )
            )
            withTimeout(5_000) {
                lastHandled.await()
                lastRelayed.await()
            }
            assertEquals(2, handledPayloads.size)
            assertEquals(2, relayedPayloads.size)
        }

    @Test
    fun `PeerManager preserves bound 0xE2 pubkey when keys match and clears on key mismatch`() {
        val pm = PeerManager()
        val noise = ByteArray(32) { 0x1A }
        val signing = ByteArray(32) { 0x2B }
        val nostrPub = "a".repeat(64)

        pm.updatePeerInfoFromVerifiedAnnouncement(
            peerID = senderPeerID,
            nickname = "alice",
            noisePublicKey = noise,
            signingPublicKey = signing,
            isVerified = true,
            capabilities = PeerCapabilities.LOCAL_SUPPORTED
        )
        pm.setPeerBoundNostrPubkey(senderPeerID, nostrPub)
        assertEquals(nostrPub, pm.getPeerInfo(senderPeerID)?.boundNostrPubkeyHex)

        // Repeat verified announce or authenticated peer state with matching keys preserves binding.
        pm.applyAuthenticatedPeerState(
            peerID = senderPeerID,
            authenticatedNoisePublicKey = noise,
            state = AuthenticatedPeerState(PeerCapabilities.GATEWAY, signing)
        )
        assertEquals(nostrPub, pm.getPeerInfo(senderPeerID)?.boundNostrPubkeyHex)

        // Changing signing key clears stale binding.
        val otherSigning = ByteArray(32) { 0x3C }
        pm.updatePeerInfoFromVerifiedAnnouncement(
            peerID = senderPeerID,
            nickname = "alice",
            noisePublicKey = noise,
            signingPublicKey = otherSigning,
            isVerified = true,
            capabilities = PeerCapabilities.LOCAL_SUPPORTED
        )
        assertNull(pm.getPeerInfo(senderPeerID)?.boundNostrPubkeyHex)
    }
}
