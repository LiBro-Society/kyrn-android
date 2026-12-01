package com.bitchat.android.mesh

import com.bitchat.android.model.RoutedPacket
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.SpecialRecipients
import com.bitchat.android.service.TransportBridgeService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
class NonBlockingRelayTest {

    private val myPeerID = "1111111111111111"
    private val senderPeerID = "2222222222222222"
    private val senderBytes = ByteArray(8) { 0x22 }

    private val processors = mutableListOf<PacketProcessor>()
    private val registeredBridgeIds = mutableListOf<String>()

    @After
    fun tearDown() {
        registeredBridgeIds.forEach(TransportBridgeService::unregister)
        registeredBridgeIds.clear()
        processors.forEach(PacketProcessor::shutdown)
        processors.clear()
    }

    @Test
    fun `slow bridged relay does not block subsequent incoming packets on receive pipeline`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val db = MeshCustodyDatabase.createInMemoryForTests(ctx)
        val sfm = StoreForwardManager(ctx, custodyDb = db)
        val relayScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val relayJobs = Collections.synchronizedList(mutableListOf<Job>())

        val firstBridgeEntered = CompletableDeferred<Unit>()
        val bridgeGate = CompletableDeferred<Boolean>()
        val bridgeId = "TEST_SLOW_BRIDGE_${System.nanoTime()}"
        registeredBridgeIds += bridgeId
        TransportBridgeService.register(bridgeId, object : TransportBridgeService.TransportLayer {
            override fun send(packet: RoutedPacket) = Unit

            override suspend fun sendAndReport(packet: RoutedPacket): Boolean {
                firstBridgeEntered.complete(Unit)
                return bridgeGate.await()
            }
        })

        val secondHandled = CompletableDeferred<Unit>()
        val secondRelayScheduled = CompletableDeferred<Unit>()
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
                override suspend fun handleMessage(routed: RoutedPacket) {
                    if (routed.packet.timestamp == 2UL) {
                        secondHandled.complete(Unit)
                    }
                }

                override suspend fun handleLeave(routed: RoutedPacket) = Unit
                override fun handleFragment(packet: BitchatPacket): BitchatPacket? = null
                override fun handleRequestSync(routed: RoutedPacket) = Unit
                override fun sendAnnouncementToPeer(peerID: String) = Unit
                override fun relayPacket(routed: RoutedPacket) {
                    val job = relayScope.launchRelayOrHold(
                        transportId = "TEST_SRC",
                        routed = routed,
                        storeForwardManager = sfm,
                        hasLocalForwardLink = { false },
                        sendLocalAndBridge = { false }
                    )
                    synchronized(relayJobs) {
                        relayJobs.add(job)
                    }
                    if (routed.packet.timestamp == 2UL) {
                        secondRelayScheduled.complete(Unit)
                    }
                }

                override fun sendToPeer(peerID: String, routed: RoutedPacket): Boolean = false
            }
        }

        try {
            val pkt1 = BitchatPacket(
                version = 1u,
                type = MessageType.MESSAGE.value,
                senderID = senderBytes,
                recipientID = SpecialRecipients.BROADCAST,
                timestamp = 1UL,
                payload = "first".toByteArray(),
                ttl = 5u
            )
            val pkt2 = BitchatPacket(
                version = 1u,
                type = MessageType.MESSAGE.value,
                senderID = senderBytes,
                recipientID = SpecialRecipients.BROADCAST,
                timestamp = 2UL,
                payload = "second".toByteArray(),
                ttl = 5u
            )

            // Enqueue first packet from senderPeerID and wait until the slow bridge is suspended mid-flight
            processor.processPacket(RoutedPacket(pkt1, senderPeerID))
            withTimeout(2_000) { firstBridgeEntered.await() }

            // Same senderPeerID hits the exact same PacketProcessor FIFO worker queue:
            // packet 2 MUST be processed immediately while packet 1's slow bridge is still suspended.
            processor.processPacket(RoutedPacket(pkt2, senderPeerID))
            withTimeout(1_000) { secondHandled.await() }
            withTimeout(1_000) { secondRelayScheduled.await() }

            // Unblock slow bridge with false -> both packets fall back to relay custody
            bridgeGate.complete(false)
            val scheduledJobs = synchronized(relayJobs) { relayJobs.toList() }
            assertEquals(2, scheduledJobs.size)
            scheduledJobs.forEach { job -> withTimeout(2_000) { job.join() } }
            assertEquals(2, sfm.getRelayCustodyCount())
        } finally {
            bridgeGate.complete(false)
            relayScope.cancel()
            sfm.shutdown()
            db.close()
        }
    }

    @Test
    fun `successful local forward skips bridge report and custody hold`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val db = MeshCustodyDatabase.createInMemoryForTests(ctx)
        val sfm = StoreForwardManager(ctx, custodyDb = db)
        val relayScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        var reportCalls = 0
        val bridgeId = "TEST_FAST_BRIDGE_${System.nanoTime()}"
        registeredBridgeIds += bridgeId
        TransportBridgeService.register(bridgeId, object : TransportBridgeService.TransportLayer {
            override fun send(packet: RoutedPacket) = Unit
            override suspend fun sendAndReport(packet: RoutedPacket): Boolean {
                reportCalls++
                return true
            }
        })

        try {
            val pkt = BitchatPacket(
                version = 1u,
                type = MessageType.MESSAGE.value,
                senderID = senderBytes,
                recipientID = SpecialRecipients.BROADCAST,
                timestamp = 99UL,
                payload = "local-ok".toByteArray(),
                ttl = 4u
            )
            val job = relayScope.launchRelayOrHold(
                transportId = "TEST_SRC",
                routed = RoutedPacket(pkt, senderPeerID),
                storeForwardManager = sfm,
                hasLocalForwardLink = { true },
                sendLocalAndBridge = { true }
            )
            withTimeout(2_000) { job.join() }
            assertEquals(0, reportCalls)
            assertEquals(0, sfm.getRelayCustodyCount())
            assertTrue(sfm.getRelayCustodyPackets().isEmpty())
        } finally {
            relayScope.cancel()
            sfm.shutdown()
            db.close()
        }
    }
}
