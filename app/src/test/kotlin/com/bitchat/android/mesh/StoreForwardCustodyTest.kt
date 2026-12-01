package com.bitchat.android.mesh

import com.bitchat.android.model.RoutedPacket
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.SpecialRecipients
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class StoreForwardCustodyTest {

    private fun peerBytes(fill: Int): ByteArray = ByteArray(8) { fill.toByte() }
    private fun peerHex(fill: Int): String = "%02x".format(fill).repeat(8)

    private fun testPacket(
        type: UByte = MessageType.MESSAGE.value,
        sender: Int = 0x11,
        recipient: ByteArray? = SpecialRecipients.BROADCAST,
        payloadSize: Int = 16,
        ttl: UByte = 4u,
        ts: ULong = 1_000_000UL
    ): BitchatPacket = BitchatPacket(
        version = 1u,
        type = type,
        senderID = peerBytes(sender),
        recipientID = recipient,
        timestamp = ts,
        payload = ByteArray(payloadSize) { (it + ts.toInt()).toByte() },
        signature = null,
        ttl = ttl
    )

    @Test
    fun `relay custody survives restart with hop count and seenBy intact`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "custody_restart_${UUID.randomUUID()}.db"
        var clock = 10_000L
        val firstRelayPeer = peerHex(0x33)
        val newPeer = peerHex(0x44)

        val db1 = MeshCustodyDatabase.openNamedForTests(ctx, dbName)
        val sfm1 = StoreForwardManager(ctx, custodyDb = db1, nowMs = { clock })
        try {
            // Hold an unknown extension packet (0xB5) and a broadcast packet in relay custody
            val custodyPkt = testPacket(
                type = 0xB5u,
                sender = 0x11,
                recipient = SpecialRecipients.BROADCAST,
                ttl = 3u,
                ts = 102UL
            )
            assertTrue(sfm1.holdRelayPacket(custodyPkt, seenBy = listOf(firstRelayPeer)))
            assertEquals(1, sfm1.getRelayCustodyCount())
        } finally {
            sfm1.shutdown()
            db1.close()
        }

        // Recreate fresh DB + StoreForwardManager instance to simulate process restart
        clock += 5_000L
        val db2 = MeshCustodyDatabase.openNamedForTests(ctx, dbName)
        val sfm2 = StoreForwardManager(ctx, custodyDb = db2, nowMs = { clock })
        val forwardedTo = mutableListOf<Pair<String, BitchatPacket>>()
        sfm2.delegate = object : StoreForwardManagerDelegate {
            override fun sendRelayPacketToPeer(peerID: String, packet: BitchatPacket): Boolean {
                forwardedTo += peerID to packet
                return true
            }
        }
        try {
            // Relay custody survived restart with hop count=3 and seenBy={0x11..., 0x33...}
            val custodyBefore = sfm2.getRelayCustodyPackets()
            assertEquals(1, custodyBefore.size)
            assertEquals(3, custodyBefore.single().hopCount)
            assertTrue(firstRelayPeer in custodyBefore.single().seenBy)

            // Already-seen peer is skipped
            assertEquals(0, sfm2.flushRelayCustodyForPeer(firstRelayPeer))
            // Origin peer is skipped
            assertEquals(0, sfm2.flushRelayCustodyForPeer(peerHex(0x11)))

            // New peer link opens -> forwarded with exact hop count preserved and added to seenBy
            assertEquals(1, sfm2.flushRelayCustodyForPeer(newPeer))
            assertEquals(1, forwardedTo.size)
            assertEquals(newPeer, forwardedTo.single().first)
            assertEquals(3u.toUByte(), forwardedTo.single().second.ttl)
            assertEquals(0, sfm2.flushRelayCustodyForPeer(newPeer))
        } finally {
            sfm2.shutdown()
            db2.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test
    fun `expired relay custody entries are dropped`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val db = MeshCustodyDatabase.createInMemoryForTests(ctx)
        var clock = 1_000_000L
        val caps = CustodyCaps(relayTtlMs = 15_000L)
        val sfm = StoreForwardManager(ctx, custodyDb = db, caps = caps, nowMs = { clock })
        sfm.delegate = object : StoreForwardManagerDelegate {
            override fun sendRelayPacketToPeer(peerID: String, packet: BitchatPacket): Boolean = false
        }
        try {
            assertTrue(sfm.holdRelayPacket(testPacket(sender = 0x11, ts = 2UL)))
            assertEquals(1, sfm.getRelayCustodyCount())

            // Before expiry: still retained
            clock += 11_000L
            assertEquals(1, sfm.getRelayCustodyCount())

            // Relay expires at +15s
            clock += 5_000L
            assertEquals(0, sfm.getRelayCustodyCount())
            assertEquals(0, sfm.flushRelayCustodyForPeer(peerHex(0x33)))
        } finally {
            sfm.shutdown()
            db.close()
        }
    }

    @Test
    fun `custody caps drop oldest overall and per-origin while preserving other origins`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val db = MeshCustodyDatabase.createInMemoryForTests(ctx)
        var clock = 50_000L
        val pktOneBytes = testPacket(sender = 0x11, payloadSize = 20, ts = 1UL).toBinaryData(padding = false)!!.size.toLong()
        val caps = CustodyCaps(
            maxRelayCount = 3,
            maxRelayBytes = pktOneBytes * 2 + 5L,
            maxRelayPerOrigin = 2
        )
        val sfm = StoreForwardManager(ctx, custodyDb = db, caps = caps, nowMs = { clock })
        try {
            // Per-origin cap (2): insert 3 from origin 0x11, oldest (ts=1) dropped, ts=2 & ts=3 kept
            sfm.holdRelayPacket(testPacket(sender = 0x11, payloadSize = 10, ttl = 5u, ts = 1UL))
            clock += 100L
            sfm.holdRelayPacket(testPacket(sender = 0x11, payloadSize = 10, ttl = 5u, ts = 2UL))
            clock += 100L
            sfm.holdRelayPacket(testPacket(sender = 0x11, payloadSize = 10, ttl = 5u, ts = 3UL))
            clock += 100L

            var held = sfm.getRelayCustodyPackets()
            assertEquals(listOf(2UL, 3UL), held.map { it.packet.timestamp })

            // Total byte cap (~2 large packets): insert larger packet from origin 0x22 -> oldest overall (ts=2) dropped
            sfm.holdRelayPacket(testPacket(sender = 0x22, payloadSize = 20, ttl = 5u, ts = 4UL))
            clock += 100L
            sfm.holdRelayPacket(testPacket(sender = 0x22, payloadSize = 20, ttl = 5u, ts = 5UL))
            held = sfm.getRelayCustodyPackets()
            assertTrue(sfm.getRelayCustodyBytes() <= caps.maxRelayBytes)
            assertEquals(listOf(4UL, 5UL), held.map { it.packet.timestamp })

            // Single packet exceeding maxRelayBytes is rejected cleanly
            assertFalse(sfm.holdRelayPacket(testPacket(sender = 0x33, payloadSize = 200, ttl = 5u, ts = 6UL)))
            assertEquals(listOf(4UL, 5UL), sfm.getRelayCustodyPackets().map { it.packet.timestamp })
        } finally {
            sfm.shutdown()
            db.close()
        }
    }

    @Test
    fun `stock PacketRelayManager relays unknown packet types not addressed to self`() = runBlocking {
        val myPeer = peerHex(0x11)
        val relay = PacketRelayManager(myPeer)
        val delegate: PacketRelayManagerDelegate = mock()
        whenever(delegate.getNetworkSize()).thenReturn(2)
        whenever(delegate.getBroadcastRecipient()).thenReturn(SpecialRecipients.BROADCAST)
        relay.delegate = delegate

        val unknownTypePkt = testPacket(
            type = 0xB4u,
            sender = 0x22,
            recipient = SpecialRecipients.BROADCAST,
            ttl = 5u
        )
        relay.handlePacketRelay(RoutedPacket(unknownTypePkt, peerHex(0x22)))
        val captor = argumentCaptor<RoutedPacket>()
        verify(delegate).broadcastPacket(captor.capture())
        assertEquals(0xB4u.toUByte(), captor.firstValue.packet.type)
        assertEquals(4u.toUByte(), captor.firstValue.packet.ttl)
    }
}
