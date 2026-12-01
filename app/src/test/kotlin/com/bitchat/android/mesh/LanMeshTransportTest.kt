package com.bitchat.android.mesh

import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.bitchat.android.model.RoutedPacket
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.SpecialRecipients
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], manifest = Config.NONE)
class LanMeshTransportTest {

    private val transports = mutableListOf<LanMeshTransport>()

    @After
    fun tearDown() {
        transports.forEach { runCatching { it.stop() } }
        transports.clear()
    }

    private class MemoryDiscoveryHub {
        private data class Entry(
            val endpoint: DiscoveredLanEndpoint,
            val onFound: (DiscoveredLanEndpoint) -> Unit,
            val onLost: (String) -> Unit
        )

        private val lock = Any()
        private val active = linkedMapOf<String, Entry>()

        fun adapterFor(autoDiscoverAll: Boolean = true): LanDiscoveryAdapter = object : LanDiscoveryAdapter {
            private var registeredName: String? = null

            override fun start(
                instanceName: String,
                port: Int,
                onPeerDiscovered: (DiscoveredLanEndpoint) -> Unit,
                onPeerLost: (serviceName: String) -> Unit
            ) {
                val endpoint = DiscoveredLanEndpoint(
                    host = InetAddress.getLoopbackAddress(),
                    port = port,
                    serviceName = instanceName
                )
                val snapshot: List<Entry>
                synchronized(lock) {
                    registeredName = instanceName
                    active[instanceName] = Entry(endpoint, onPeerDiscovered, onPeerLost)
                    snapshot = active.values.toList()
                }
                if (!autoDiscoverAll) return
                snapshot.filter { it.endpoint.serviceName != instanceName }.forEach { other ->
                    onPeerDiscovered(other.endpoint)
                    other.onFound(endpoint)
                }
            }

            override fun stop() {
                val removedName = registeredName ?: return
                val peers: List<Entry>
                synchronized(lock) {
                    active.remove(removedName)
                    peers = active.values.toList()
                }
                peers.forEach { it.onLost(removedName) }
            }
        }
    }

    private fun hexToBytes8(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private fun makePacket(
        senderPeerID: String,
        recipientPeerID: String? = null,
        type: MessageType = MessageType.MESSAGE,
        payload: ByteArray = "hello-lan".toByteArray(),
        ttl: UByte = 7u
    ): BitchatPacket = BitchatPacket(
        version = 1u,
        type = type.value,
        senderID = hexToBytes8(senderPeerID),
        recipientID = recipientPeerID?.let(::hexToBytes8) ?: SpecialRecipients.BROADCAST,
        timestamp = 1_700_000_000_000uL,
        payload = payload,
        signature = null,
        ttl = ttl
    )

    @Test
    fun `discovery policy stays off on validated internet Wi-Fi and activates on hotspot or offline Wi-Fi`() {
        assertFalse(LanDiscoveryPolicy.shouldRunDiscovery(isHostingHotspot = false, hasWifiTransport = true, hasValidatedWifiInternet = true))
        assertFalse(LanDiscoveryPolicy.shouldRunDiscovery(isHostingHotspot = false, hasWifiTransport = false, hasValidatedWifiInternet = false))
        assertTrue(LanDiscoveryPolicy.shouldRunDiscovery(isHostingHotspot = false, hasWifiTransport = true, hasValidatedWifiInternet = false))
        assertTrue(LanDiscoveryPolicy.shouldRunDiscovery(isHostingHotspot = true, hasWifiTransport = false, hasValidatedWifiInternet = false))
        assertTrue(LanDiscoveryPolicy.shouldRunDiscovery(isHostingHotspot = true, hasWifiTransport = true, hasValidatedWifiInternet = true))

        var eligible = false
        val startCount = AtomicInteger(0)
        val stopCount = AtomicInteger(0)
        val adapter = object : LanDiscoveryAdapter {
            override fun start(instanceName: String, port: Int, onPeerDiscovered: (DiscoveredLanEndpoint) -> Unit, onPeerLost: (String) -> Unit) {
                startCount.incrementAndGet()
            }
            override fun stop() {
                stopCount.incrementAndGet()
            }
        }
        val transport = LanMeshTransport(
            context = null,
            myPeerID = "00000000000000aa",
            discoveryAdapterFactory = { adapter },
            discoveryEligibilityProvider = { eligible }
        ).also { transports += it }

        assertTrue(transport.start())
        assertEquals(0, startCount.get())
        assertFalse(transport.isDiscoveryActive())

        // Transitioning to offline Wi-Fi / hotspot enables NSD; regaining internet disables it.
        eligible = true
        transport.refreshDiscoveryState()
        assertEquals(1, startCount.get())
        assertTrue(transport.isDiscoveryActive())

        eligible = false
        transport.refreshDiscoveryState()
        assertEquals(1, stopCount.get())
        assertFalse(transport.isDiscoveryActive())
    }

    @Test
    fun `NSD service info uses neutral service type, random instance name, and omits app name and peer ID`() {
        val mockNsd: NsdManager = mock()
        val adapter = NsdLanDiscoveryAdapter(RuntimeEnvironment.getApplication()) { mockNsd }
        val peerId = "a1b2c3d4e5f60718"
        val instanceA = LanMeshTransport.randomInstanceName()
        val instanceB = LanMeshTransport.randomInstanceName()

        adapter.start(
            instanceName = instanceA,
            port = 41234,
            onPeerDiscovered = {},
            onPeerLost = {}
        )
        val infoCaptor = argumentCaptor<NsdServiceInfo>()
        verify(mockNsd).registerService(infoCaptor.capture(), eq(NsdManager.PROTOCOL_DNS_SD), org.mockito.kotlin.any())
        val registered = infoCaptor.firstValue

        assertEquals("_p2pmesh._tcp.", registered.serviceType)
        assertEquals(instanceA, registered.serviceName)
        assertFalse(registered.serviceType.contains("kyrn", ignoreCase = true))
        assertFalse(registered.serviceType.contains("bitchat", ignoreCase = true))
        assertFalse(registered.serviceName.contains("kyrn", ignoreCase = true))
        assertFalse(registered.serviceName.contains(peerId, ignoreCase = true))
        assertFalse(registered.serviceName.contains(peerId.take(8), ignoreCase = true))
        assertTrue(registered.attributes.isEmpty())
        assertFalse(instanceA == instanceB)
        adapter.stop()
    }

    @Test
    fun `frame codec round-trips payload, handles 0-length keepalive, returns null on EOF, and rejects oversize`() {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        LanFrameCodec.writeFrame(dos, ByteArray(0))
        LanFrameCodec.writeFrame(dos, "mesh-payload".toByteArray())

        val dis = DataInputStream(ByteArrayInputStream(baos.toByteArray()))
        assertEquals(0, LanFrameCodec.readFrame(dis)!!.size)
        assertArrayEquals("mesh-payload".toByteArray(), LanFrameCodec.readFrame(dis))
        assertNull(LanFrameCodec.readFrame(dis))

        for (badLen in listOf(-1, LanFrameCodec.MAX_FRAME_BYTES + 1)) {
            val badOut = ByteArrayOutputStream()
            DataOutputStream(badOut).writeInt(badLen)
            try {
                LanFrameCodec.readFrame(DataInputStream(ByteArrayInputStream(badOut.toByteArray())))
                fail("Expected IOException for length=$badLen")
            } catch (_: IOException) {
                // expected
            }
        }
    }

    @Test
    fun `parseValidPeerId normalizes valid 16-hex ids and rejects invalid values`() {
        assertEquals("0123456789abcdef", LanMeshTransport.parseValidPeerId("0123456789ABCDEF"))
        assertNull(LanMeshTransport.parseValidPeerId(null))
        assertNull(LanMeshTransport.parseValidPeerId("012345"))
        assertNull(LanMeshTransport.parseValidPeerId("zzzzzzzzzzzzzzzz"))
    }

    @Test
    fun `loopback discovery connects once, promotes after announce, exchanges identical packets, and excludes ingress on broadcast`() {
        val hub = MemoryDiscoveryHub()
        val peerAId = "000000000000000a"
        val peerBId = "000000000000000b"
        val peerCId = "000000000000000c"

        val receivedA = CopyOnWriteArrayList<Pair<String, BitchatPacket>>()
        val receivedB = CopyOnWriteArrayList<Pair<String, BitchatPacket>>()
        val receivedC = CopyOnWriteArrayList<Pair<String, BitchatPacket>>()
        val connectedAB = CountDownLatch(2)
        val connectedC = CountDownLatch(1)
        val disconnectedA = CountDownLatch(1)

        val transportA = LanMeshTransport(null, peerAId, { hub.adapterFor() }, { true }).also { transports += it }
        val transportB = LanMeshTransport(null, peerBId, { hub.adapterFor() }, { true }).also { transports += it }

        transportA.delegate = object : LanTransportDelegate {
            override fun buildInitialAnnouncePacket() = makePacket(peerAId, type = MessageType.ANNOUNCE, payload = "A".toByteArray())
            override fun onLanPacketReceived(packet: BitchatPacket, peerID: String, relayAddress: String, ingressLinkID: String) {
                receivedA += ingressLinkID to packet
                if (packet.type == MessageType.ANNOUNCE.value) {
                    transportA.promotePeerLink(ingressLinkID, packet.senderID.hex())
                }
            }
            override fun onLanPeerConnected(peerID: String, linkID: String) {
                if (peerID == peerBId) connectedAB.countDown()
                if (peerID == peerCId) connectedC.countDown()
            }
            override fun onLanPeerDisconnected(linkID: String, relayAddress: String, peerID: String?) {
                if (peerID == peerBId) disconnectedA.countDown()
            }
        }
        transportB.delegate = object : LanTransportDelegate {
            override fun buildInitialAnnouncePacket() = makePacket(peerBId, type = MessageType.ANNOUNCE, payload = "B".toByteArray())
            override fun onLanPacketReceived(packet: BitchatPacket, peerID: String, relayAddress: String, ingressLinkID: String) {
                receivedB += ingressLinkID to packet
                if (packet.type == MessageType.ANNOUNCE.value) {
                    transportB.promotePeerLink(ingressLinkID, packet.senderID.hex())
                }
            }
            override fun onLanPeerConnected(peerID: String, linkID: String) {
                if (peerID == peerAId) connectedAB.countDown()
            }
            override fun onLanPeerDisconnected(linkID: String, relayAddress: String, peerID: String?) = Unit
        }

        assertTrue(transportA.start())
        assertTrue(transportB.start())
        assertTrue("Expected A<->B LAN promotion", connectedAB.await(5, TimeUnit.SECONDS))
        assertEquals(1, transportA.activeLinkCount())
        assertEquals(1, transportB.activeLinkCount())
        assertTrue(transportA.isPeerConnected(peerBId))
        assertTrue(transportB.isPeerConnected(peerAId))

        // Directed Noise-style packet from A to B arrives with identical decoded payload.
        val msgDone = CountDownLatch(1)
        transportB.delegate = object : LanTransportDelegate {
            override fun buildInitialAnnouncePacket() = null
            override fun onLanPacketReceived(packet: BitchatPacket, peerID: String, relayAddress: String, ingressLinkID: String) {
                receivedB += ingressLinkID to packet
                if (packet.type == MessageType.NOISE_ENCRYPTED.value) msgDone.countDown()
            }
            override fun onLanPeerConnected(peerID: String, linkID: String) = Unit
            override fun onLanPeerDisconnected(linkID: String, relayAddress: String, peerID: String?) = Unit
        }
        val noiseBytes = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)
        assertTrue(transportA.sendToPeer(peerBId, makePacket(peerAId, peerBId, MessageType.NOISE_ENCRYPTED, noiseBytes)))
        assertTrue(msgDone.await(5, TimeUnit.SECONDS))
        val delivered = receivedB.map { it.second }.last { it.type == MessageType.NOISE_ENCRYPTED.value }
        assertArrayEquals(noiseBytes, delivered.payload)
        assertEquals(peerAId, delivered.senderID.hex())

        // Connect C to A; verify broadcast from ingress link (B->A) relays to C but never back to B.
        val discLatch = CountDownLatch(1)
        val cDirect = LanMeshTransport(null, peerCId, discoveryAdapterFactory = {
            object : LanDiscoveryAdapter {
                override fun start(instanceName: String, port: Int, onPeerDiscovered: (DiscoveredLanEndpoint) -> Unit, onPeerLost: (String) -> Unit) {
                    onPeerDiscovered(DiscoveredLanEndpoint(InetAddress.getLoopbackAddress(), transportA.localPort, "a-target"))
                    discLatch.countDown()
                }
                override fun stop() = Unit
            }
        }, discoveryEligibilityProvider = { true }, reverseDialDelayMs = 50L).also { transports += it }
        val cGotRelay = CountDownLatch(1)
        cDirect.delegate = object : LanTransportDelegate {
            override fun buildInitialAnnouncePacket() = makePacket(peerCId, type = MessageType.ANNOUNCE, payload = "C2".toByteArray())
            override fun onLanPacketReceived(packet: BitchatPacket, peerID: String, relayAddress: String, ingressLinkID: String) {
                receivedC += ingressLinkID to packet
                if (packet.type == MessageType.ANNOUNCE.value) cDirect.promotePeerLink(ingressLinkID, packet.senderID.hex())
                if (packet.type == MessageType.MESSAGE.value) cGotRelay.countDown()
            }
            override fun onLanPeerConnected(peerID: String, linkID: String) = Unit
            override fun onLanPeerDisconnected(linkID: String, relayAddress: String, peerID: String?) = Unit
        }
        cDirect.start()
        assertTrue(discLatch.await(3, TimeUnit.SECONDS))
        assertTrue("Expected A<-C LAN promotion", connectedC.await(5, TimeUnit.SECONDS))

        val bIngressLinkId = receivedA.first { it.second.senderID.hex() == peerBId }.first
        val bOriginPkt = makePacket(peerBId, type = MessageType.MESSAGE, payload = "relay-from-b".toByteArray(), ttl = 6u)
        val routedFromB = RoutedPacket(bOriginPkt, peerBId, "lan:$bIngressLinkId", ingressLinkID = bIngressLinkId)
        assertTrue(transportA.hasForwardLink(routedFromB))
        assertTrue(transportA.broadcastPacket(routedFromB))
        assertTrue(cGotRelay.await(5, TimeUnit.SECONDS))
        assertTrue(receivedB.none { it.second.type == MessageType.MESSAGE.value })

        transportB.stop()
        assertTrue(disconnectedA.await(5, TimeUnit.SECONDS))
        assertFalse(transportA.isPeerConnected(peerBId))
    }

    @Test
    fun `reverse dial fallback connects when smaller peer does not initiate`() {
        val smallId = "111111111111111a"
        val largeId = "fffffffffffffffb"
        val connected = CountDownLatch(2)

        val small = LanMeshTransport(null, smallId, discoveryEligibilityProvider = { true }).also { transports += it }
        small.delegate = object : LanTransportDelegate {
            override fun buildInitialAnnouncePacket() = makePacket(smallId, type = MessageType.ANNOUNCE, payload = "S".toByteArray())
            override fun onLanPacketReceived(packet: BitchatPacket, peerID: String, relayAddress: String, ingressLinkID: String) {
                if (packet.type == MessageType.ANNOUNCE.value) small.promotePeerLink(ingressLinkID, packet.senderID.hex())
            }
            override fun onLanPeerConnected(peerID: String, linkID: String) {
                if (peerID == largeId) connected.countDown()
            }
            override fun onLanPeerDisconnected(linkID: String, relayAddress: String, peerID: String?) = Unit
        }
        assertTrue(small.start())

        val large = LanMeshTransport(
            context = null,
            myPeerID = largeId,
            discoveryAdapterFactory = {
                object : LanDiscoveryAdapter {
                    override fun start(instanceName: String, port: Int, onPeerDiscovered: (DiscoveredLanEndpoint) -> Unit, onPeerLost: (String) -> Unit) {
                        // 'a-peer' < 'm-...' so large ALWAYS uses the reverse-dial fallback timer.
                        onPeerDiscovered(DiscoveredLanEndpoint(InetAddress.getLoopbackAddress(), small.localPort, "a-peer"))
                    }
                    override fun stop() = Unit
                }
            },
            discoveryEligibilityProvider = { true },
            reverseDialDelayMs = 100L
        ).also { transports += it }
        large.delegate = object : LanTransportDelegate {
            override fun buildInitialAnnouncePacket() = makePacket(largeId, type = MessageType.ANNOUNCE, payload = "L".toByteArray())
            override fun onLanPacketReceived(packet: BitchatPacket, peerID: String, relayAddress: String, ingressLinkID: String) {
                if (packet.type == MessageType.ANNOUNCE.value) large.promotePeerLink(ingressLinkID, packet.senderID.hex())
            }
            override fun onLanPeerConnected(peerID: String, linkID: String) {
                if (peerID == smallId) connected.countDown()
            }
            override fun onLanPeerDisconnected(linkID: String, relayAddress: String, peerID: String?) = Unit
        }
        assertTrue(large.start())
        assertTrue("Expected reverse-dial fallback connection", connected.await(5, TimeUnit.SECONDS))
        assertTrue(small.isPeerConnected(largeId))
        assertTrue(large.isPeerConnected(smallId))
    }

    @Test
    fun `oversized raw TCP frame closes offending socket without affecting transport`() {
        val peerId = "00000000000000aa"
        val transport = LanMeshTransport(null, peerId, discoveryEligibilityProvider = { true }).also { transports += it }
        assertTrue(transport.start())

        val rogue = Socket(InetAddress.getLoopbackAddress(), transport.localPort)
        val out = DataOutputStream(rogue.getOutputStream())
        out.writeInt(LanFrameCodec.MAX_FRAME_BYTES + 10)
        out.flush()

        val eofOrReset = try {
            val inp = DataInputStream(rogue.getInputStream())
            while (LanFrameCodec.readFrame(inp) != null) {
                // drain until server closes socket
            }
            true
        } catch (_: IOException) {
            true
        } finally {
            runCatching { rogue.close() }
        }
        assertTrue(eofOrReset)
        assertTrue(transport.isRunning())
    }

    @Test
    fun `unverified silent link is closed after timeout even if it sends empty keepalives`() {
        assertEquals(10_000L, LanMeshTransport.UNVERIFIED_ANNOUNCE_TIMEOUT_MS)
        val transport = LanMeshTransport(
            context = null,
            myPeerID = "00000000000000aa",
            discoveryEligibilityProvider = { true },
            unverifiedAnnounceTimeoutMs = 200L
        ).also { transports += it }
        assertTrue(transport.start())

        val client = Socket(InetAddress.getLoopbackAddress(), transport.localPort)
        client.soTimeout = 3_000
        try {
            val out = DataOutputStream(client.getOutputStream())
            val inp = DataInputStream(client.getInputStream())
            // Send empty keepalive frames repeatedly; must NOT extend unverified deadline.
            for (i in 0 until 6) {
                runCatching { LanFrameCodec.writeFrame(out, ByteArray(0)) }
                Thread.sleep(60L)
            }
            val firstByteOrEof = try {
                inp.read()
            } catch (_: IOException) {
                -1
            }
            assertEquals("Expected zero bytes from server before close", -1, firstByteOrEof)
            val deadline = System.currentTimeMillis() + 2_000L
            while (transport.activeLinkCount() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(25L)
            }
            assertEquals(0, transport.activeLinkCount())
        } finally {
            runCatching { client.close() }
        }
    }

    @Test
    fun `unverified connection caps enforce max 2 per IP and max 4 total until a link verifies`() {
        assertEquals(4, LanMeshTransport.MAX_UNVERIFIED_LINKS)
        assertEquals(2, LanMeshTransport.MAX_UNVERIFIED_LINKS_PER_IP)

        // Part 1: Per-IP cap (2 max from same IP on real loopback).
        val perIpTransport = LanMeshTransport(
            context = null,
            myPeerID = "00000000000000ab",
            discoveryEligibilityProvider = { true },
            unverifiedAnnounceTimeoutMs = 30_000L
        ).also { transports += it }
        assertTrue(perIpTransport.start())

        val sameIpSockets = mutableListOf<Socket>()
        try {
            sameIpSockets += Socket(InetAddress.getLoopbackAddress(), perIpTransport.localPort)
            sameIpSockets += Socket(InetAddress.getLoopbackAddress(), perIpTransport.localPort)
            val deadline2 = System.currentTimeMillis() + 2_000L
            while (perIpTransport.activeLinkCount() < 2 && System.currentTimeMillis() < deadline2) {
                Thread.sleep(20L)
            }
            assertEquals(2, perIpTransport.activeLinkCount())

            // 3rd unverified socket from same IP is rejected immediately.
            val rejectedThird = Socket(InetAddress.getLoopbackAddress(), perIpTransport.localPort).apply {
                soTimeout = 2_000
                sameIpSockets += this
            }
            val closed3 = try {
                val inp = DataInputStream(rejectedThird.getInputStream())
                LanFrameCodec.readFrame(inp) == null
            } catch (_: IOException) {
                true
            }
            assertTrue("Expected 3rd unverified connection from same IP to be refused", closed3)
            assertEquals(2, perIpTransport.activeLinkCount())
        } finally {
            sameIpSockets.forEach { runCatching { it.close() } }
        }

        // Part 2: Global unverified cap (4 max across distinct IPs, 5th refused).
        val ipSeq = AtomicInteger(0)
        val firstFourLinkIds = CopyOnWriteArrayList<String>()
        val globalCapTransport = LanMeshTransport(
            context = null,
            myPeerID = "00000000000000ac",
            discoveryEligibilityProvider = { true },
            unverifiedAnnounceTimeoutMs = 30_000L,
            remoteIpProvider = { "10.0.0.${ipSeq.incrementAndGet()}" }
        ).also { transports += it }
        globalCapTransport.delegate = object : LanTransportDelegate {
            override fun buildInitialAnnouncePacket() = null
            override fun onLanPacketReceived(packet: BitchatPacket, peerID: String, relayAddress: String, ingressLinkID: String) {
                firstFourLinkIds += ingressLinkID
            }
            override fun onLanPeerConnected(peerID: String, linkID: String) = Unit
            override fun onLanPeerDisconnected(linkID: String, relayAddress: String, peerID: String?) = Unit
        }
        assertTrue(globalCapTransport.start())

        val clients = mutableListOf<Socket>()
        try {
            repeat(4) { idx ->
                val s = Socket(InetAddress.getLoopbackAddress(), globalCapTransport.localPort)
                clients += s
                // Send non-ANNOUNCE packet so reader records linkID while link stays unverified.
                val pkt = makePacket("100000000000000${idx + 1}", type = MessageType.MESSAGE)
                LanFrameCodec.writeFrame(DataOutputStream(s.getOutputStream()), pkt.toBinaryData()!!)
            }
            val deadline4 = System.currentTimeMillis() + 2_000L
            while (firstFourLinkIds.size < 4 && System.currentTimeMillis() < deadline4) {
                Thread.sleep(20L)
            }
            assertEquals(4, globalCapTransport.activeLinkCount())

            // 5th unverified socket while 4 are pending is refused.
            val rejectedFifth = Socket(InetAddress.getLoopbackAddress(), globalCapTransport.localPort).apply {
                soTimeout = 2_000
                clients += this
            }
            val closed5 = try {
                val inp = DataInputStream(rejectedFifth.getInputStream())
                LanFrameCodec.readFrame(inp) == null
            } catch (_: IOException) {
                true
            }
            assertTrue("Expected 5th unverified connection to be refused while 4 are pending", closed5)
            assertEquals(4, globalCapTransport.activeLinkCount())

            // Promoting 1 link frees an unverified slot so another peer can connect.
            assertTrue(globalCapTransport.promotePeerLink(firstFourLinkIds.first(), "1000000000000001"))
            val acceptedAfterPromote = Socket(InetAddress.getLoopbackAddress(), globalCapTransport.localPort)
            clients += acceptedAfterPromote
            val deadline5 = System.currentTimeMillis() + 2_000L
            while (globalCapTransport.activeLinkCount() < 5 && System.currentTimeMillis() < deadline5) {
                Thread.sleep(20L)
            }
            assertEquals(5, globalCapTransport.activeLinkCount())
        } finally {
            clients.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun `server socket opens only while discovery is active and closing closes port and unverified links while keeping verified links`() {
        var eligible = false
        val serverPeerId = "00000000000000ad"
        val clientPeerId = "00000000000000ae"
        val verifiedLatch = CountDownLatch(1)
        val receivedAfterStop = CountDownLatch(1)

        val server = LanMeshTransport(
            context = null,
            myPeerID = serverPeerId,
            discoveryEligibilityProvider = { eligible },
            unverifiedAnnounceTimeoutMs = 30_000L,
            remoteIpProvider = { "10.1.0.${it.port}" }
        ).also { transports += it }
        server.delegate = object : LanTransportDelegate {
            override fun buildInitialAnnouncePacket() = makePacket(serverPeerId, type = MessageType.ANNOUNCE, payload = "srv".toByteArray())
            override fun onLanPacketReceived(packet: BitchatPacket, peerID: String, relayAddress: String, ingressLinkID: String) {
                if (packet.type == MessageType.ANNOUNCE.value) {
                    server.promotePeerLink(ingressLinkID, packet.senderID.hex())
                } else if (packet.type == MessageType.MESSAGE.value) {
                    receivedAfterStop.countDown()
                }
            }
            override fun onLanPeerConnected(peerID: String, linkID: String) {
                if (peerID == clientPeerId) verifiedLatch.countDown()
            }
            override fun onLanPeerDisconnected(linkID: String, relayAddress: String, peerID: String?) = Unit
        }

        // Discovery off -> no ServerSocket bound or accepting connections.
        assertTrue(server.start())
        assertFalse(server.isDiscoveryActive())
        assertEquals(-1, server.localPort)

        // Enable discovery -> ServerSocket binds cleanly.
        eligible = true
        server.refreshDiscoveryState()
        assertTrue(server.isDiscoveryActive())
        val openPort = server.localPort
        assertTrue(openPort > 0)

        val verifiedClient = Socket(InetAddress.getLoopbackAddress(), openPort)
        val unverifiedClient = Socket(InetAddress.getLoopbackAddress(), openPort)
        unverifiedClient.soTimeout = 2_000
        try {
            // Verify one client, leave second client unverified.
            LanFrameCodec.writeFrame(
                DataOutputStream(verifiedClient.getOutputStream()),
                makePacket(clientPeerId, type = MessageType.ANNOUNCE, payload = "cli".toByteArray()).toBinaryData()!!
            )
            assertTrue("Expected verified client promotion", verifiedLatch.await(3, TimeUnit.SECONDS))
            val deadline2 = System.currentTimeMillis() + 2_000L
            while (server.activeLinkCount() < 2 && System.currentTimeMillis() < deadline2) {
                Thread.sleep(20L)
            }
            assertEquals(2, server.activeLinkCount())

            // Turn discovery off -> ServerSocket closes, unverified client closed, verified link stays alive!
            eligible = false
            server.refreshDiscoveryState()
            assertFalse(server.isDiscoveryActive())
            assertEquals(-1, server.localPort)

            val closeDeadline = System.currentTimeMillis() + 1_500L
            var dialRefused = false
            while (System.currentTimeMillis() < closeDeadline) {
                dialRefused = try {
                    Socket(InetAddress.getLoopbackAddress(), openPort).close()
                    false
                } catch (_: IOException) {
                    true
                }
                if (dialRefused) break
                Thread.sleep(20L)
            }
            assertTrue("Expected closed ServerSocket to refuse new connections", dialRefused)
            assertEquals(-1, unverifiedClient.getInputStream().read())
            assertTrue(server.isPeerConnected(clientPeerId))
            assertEquals(1, server.activeLinkCount())

            // Verified client can still exchange packets after discovery stopped.
            LanFrameCodec.writeFrame(
                DataOutputStream(verifiedClient.getOutputStream()),
                makePacket(clientPeerId, type = MessageType.MESSAGE, payload = "still-alive".toByteArray()).toBinaryData()!!
            )
            assertTrue(receivedAfterStop.await(3, TimeUnit.SECONDS))
        } finally {
            runCatching { verifiedClient.close() }
            runCatching { unverifiedClient.close() }
        }
    }

    @Test
    fun `inbound connection that sends nothing or garbage receives zero bytes before 10s close`() {
        val serverPeerId = "00000000000000af"
        val server = LanMeshTransport(
            context = null,
            myPeerID = serverPeerId,
            discoveryEligibilityProvider = { true },
            unverifiedAnnounceTimeoutMs = 200L
        ).also { transports += it }
        server.delegate = object : LanTransportDelegate {
            override fun buildInitialAnnouncePacket() = makePacket(serverPeerId, type = MessageType.ANNOUNCE, payload = "secret-id".toByteArray())
            override fun onLanPacketReceived(packet: BitchatPacket, peerID: String, relayAddress: String, ingressLinkID: String) = Unit
            override fun onLanPeerConnected(peerID: String, linkID: String) = Unit
            override fun onLanPeerDisconnected(linkID: String, relayAddress: String, peerID: String?) = Unit
        }
        assertTrue(server.start())

        val silent = Socket(InetAddress.getLoopbackAddress(), server.localPort).apply { soTimeout = 3_000 }
        val garbage = Socket(InetAddress.getLoopbackAddress(), server.localPort).apply { soTimeout = 3_000 }
        try {
            // Second socket sends unparseable garbage payload.
            LanFrameCodec.writeFrame(DataOutputStream(garbage.getOutputStream()), byteArrayOf(0x01, 0x02, 0x03, 0x04))

            assertEquals("Silent inbound client must receive 0 bytes before close", -1, silent.getInputStream().read())
            assertEquals("Garbage inbound client must receive 0 bytes before close", -1, garbage.getInputStream().read())
        } finally {
            runCatching { silent.close() }
            runCatching { garbage.close() }
        }
    }

    @Test
    fun `discovery activates by next keepalive tick when eligibility becomes true without network callback`() {
        var eligible = false
        val startCount = AtomicInteger(0)
        val adapter = object : LanDiscoveryAdapter {
            override fun start(instanceName: String, port: Int, onPeerDiscovered: (DiscoveredLanEndpoint) -> Unit, onPeerLost: (String) -> Unit) {
                startCount.incrementAndGet()
            }
            override fun stop() = Unit
        }
        val transport = LanMeshTransport(
            context = null,
            myPeerID = "00000000000000b0",
            discoveryAdapterFactory = { adapter },
            discoveryEligibilityProvider = { eligible },
            keepAliveIntervalMs = 75L
        ).also { transports += it }

        assertTrue(transport.start())
        assertFalse(transport.isDiscoveryActive())
        assertEquals(0, startCount.get())

        // Flip eligibility (simulating hotspot activation on mobile data / offline) with no callback.
        eligible = true
        val deadline = System.currentTimeMillis() + 2_000L
        while (!transport.isDiscoveryActive() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L)
        }
        assertTrue("Expected discovery to start on next keepalive tick", transport.isDiscoveryActive())
        assertEquals(1, startCount.get())
        assertTrue(transport.localPort > 0)
    }

    @Test
    fun `WIFI_AP_STATE_CHANGED broadcast triggers discovery refresh`() {
        var eligible = false
        val startCount = AtomicInteger(0)
        val adapter = object : LanDiscoveryAdapter {
            override fun start(instanceName: String, port: Int, onPeerDiscovered: (DiscoveredLanEndpoint) -> Unit, onPeerLost: (String) -> Unit) {
                startCount.incrementAndGet()
            }
            override fun stop() = Unit
        }
        val ctx = RuntimeEnvironment.getApplication()
        val transport = LanMeshTransport(
            context = ctx,
            myPeerID = "00000000000000b1",
            discoveryAdapterFactory = { adapter },
            discoveryEligibilityProvider = { eligible },
            keepAliveIntervalMs = 60_000L
        ).also { transports += it }

        assertTrue(transport.start())
        assertFalse(transport.isDiscoveryActive())

        eligible = true
        ctx.sendBroadcast(android.content.Intent(LanMeshTransport.ACTION_WIFI_AP_STATE_CHANGED))
        val deadline = System.currentTimeMillis() + 2_000L
        while (!transport.isDiscoveryActive() && System.currentTimeMillis() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(20L)
        }
        assertTrue("Expected discovery to start after WIFI_AP_STATE_CHANGED broadcast", transport.isDiscoveryActive())
        assertEquals(1, startCount.get())
    }

    @Test
    fun `Wi-Fi loss stops LAN discovery and Wi-Fi returning on a new network restarts it cleanly`() {
        var eligible = true
        val startCount = AtomicInteger(0)
        val stopCount = AtomicInteger(0)
        val adapter = object : LanDiscoveryAdapter {
            override fun start(instanceName: String, port: Int, onPeerDiscovered: (DiscoveredLanEndpoint) -> Unit, onPeerLost: (String) -> Unit) {
                startCount.incrementAndGet()
            }
            override fun stop() {
                stopCount.incrementAndGet()
            }
        }
        val transport = LanMeshTransport(
            context = null,
            myPeerID = "00000000000000b2",
            discoveryAdapterFactory = { adapter },
            discoveryEligibilityProvider = { eligible },
            keepAliveIntervalMs = 60_000L
        ).also { transports += it }

        val firstNet: Network = mock()
        val secondNet: Network = mock()
        val thirdNet: Network = mock()

        assertTrue(transport.start())
        assertEquals(1, startCount.get())
        assertTrue(transport.isDiscoveryActive())

        // Initial availability for the already-active Wi-Fi network does not churn discovery.
        transport.onWifiNetworkAvailable(firstNet)
        assertEquals(1, startCount.get())
        assertEquals(0, stopCount.get())

        // Airplane mode drops Wi-Fi -> discovery stops cleanly.
        eligible = false
        transport.onWifiNetworkLost(firstNet)
        assertFalse(transport.isDiscoveryActive())
        assertEquals(1, stopCount.get())

        // Wi-Fi comes back after airplane mode -> fresh NSD discovery starts.
        eligible = true
        transport.onWifiNetworkAvailable(secondNet)
        assertTrue(transport.isDiscoveryActive())
        assertEquals(2, startCount.get())
        assertTrue(transport.localPort > 0)

        // Switching to a new Wi-Fi network while discovery stayed marked active restarts stale NSD.
        transport.onWifiNetworkAvailable(thirdNet)
        assertTrue(transport.isDiscoveryActive())
        assertEquals(2, stopCount.get())
        assertEquals(3, startCount.get())
    }

    @Test
    fun `enforces max 2 verified LAN links per remote IP and closes third verified link`() {
        assertEquals(2, LanMeshTransport.MAX_VERIFIED_LINKS_PER_IP)
        val ownPeer = "1000000000000001"
        val peer1 = "2000000000000001"
        val peer2 = "2000000000000002"
        val peer3 = "2000000000000003"

        val transport = LanMeshTransport(
            context = null,
            myPeerID = ownPeer,
            discoveryEligibilityProvider = { true }
        ).also { transports += it }

        transport.delegate = object : LanTransportDelegate {
            override fun onLanPacketReceived(
                packet: BitchatPacket,
                peerID: String,
                relayAddress: String,
                ingressLinkID: String
            ) {
                if (packet.type == MessageType.ANNOUNCE.value) {
                    transport.promotePeerLink(ingressLinkID, peerID)
                }
            }
            override fun onLanPeerConnected(peerID: String, linkID: String) = Unit
            override fun onLanPeerDisconnected(linkID: String, relayAddress: String, peerID: String?) = Unit
            override fun buildInitialAnnouncePacket(): BitchatPacket =
                makePacket(ownPeer, type = MessageType.ANNOUNCE, payload = byteArrayOf(0))
        }

        assertTrue(transport.start())
        val portDeadline = System.currentTimeMillis() + 2_000L
        while (transport.localPort <= 0 && System.currentTimeMillis() < portDeadline) {
            Thread.sleep(20L)
        }
        assertTrue(transport.localPort > 0)

        val clients = mutableListOf<Socket>()
        try {
            val c1 = Socket(InetAddress.getLoopbackAddress(), transport.localPort).apply { soTimeout = 2_000 }
            clients += c1
            LanFrameCodec.writeFrame(
                DataOutputStream(c1.getOutputStream()),
                makePacket(peer1, type = MessageType.ANNOUNCE, payload = byteArrayOf(1, 2, 3)).toBinaryData()!!
            )

            val c2 = Socket(InetAddress.getLoopbackAddress(), transport.localPort).apply { soTimeout = 2_000 }
            clients += c2
            LanFrameCodec.writeFrame(
                DataOutputStream(c2.getOutputStream()),
                makePacket(peer2, type = MessageType.ANNOUNCE, payload = byteArrayOf(1, 2, 3)).toBinaryData()!!
            )

            val firstTwoDeadline = System.currentTimeMillis() + 3_000L
            while ((!transport.isPeerConnected(peer1) || !transport.isPeerConnected(peer2)) &&
                System.currentTimeMillis() < firstTwoDeadline
            ) {
                Thread.sleep(20L)
            }
            assertTrue("Expected peer1 verified and connected", transport.isPeerConnected(peer1))
            assertTrue("Expected peer2 verified and connected", transport.isPeerConnected(peer2))
            assertEquals(2, transport.activeLinkCount())

            // Connect a 3rd client from loopback attempting to verify as peer3.
            val c3 = Socket(InetAddress.getLoopbackAddress(), transport.localPort).apply { soTimeout = 200 }
            clients += c3
            LanFrameCodec.writeFrame(
                DataOutputStream(c3.getOutputStream()),
                makePacket(peer3, type = MessageType.ANNOUNCE, payload = byteArrayOf(1, 2, 3)).toBinaryData()!!
            )

            val thirdCloseDeadline = System.currentTimeMillis() + 3_000L
            var c3Closed = false
            while (System.currentTimeMillis() < thirdCloseDeadline) {
                try {
                    val b = c3.getInputStream().read()
                    if (b == -1) {
                        c3Closed = true
                        break
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    // Keep waiting for server close
                } catch (_: IOException) {
                    c3Closed = true
                    break
                }
            }
            assertTrue("Expected third verified link from same IP to be closed", c3Closed)
            assertFalse("Third peer should not remain connected", transport.isPeerConnected(peer3))
            assertTrue(transport.isPeerConnected(peer1))
            assertTrue(transport.isPeerConnected(peer2))
            assertEquals(2, transport.activeLinkCount())
        } finally {
            clients.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun `oversize packet over 64 KiB returns false without crashing or closing healthy peer link`() {
        val hub = MemoryDiscoveryHub()
        val peerAId = "000000000000001a"
        val peerBId = "000000000000001b"
        val connectedAB = CountDownLatch(2)
        val receivedB = CopyOnWriteArrayList<BitchatPacket>()
        val smallReceived = CountDownLatch(1)

        val transportA = LanMeshTransport(null, peerAId, { hub.adapterFor() }, { true }, keepAliveIntervalMs = 60_000L)
            .also { transports += it }
        val transportB = LanMeshTransport(null, peerBId, { hub.adapterFor() }, { true }, keepAliveIntervalMs = 60_000L)
            .also { transports += it }

        transportA.delegate = object : LanTransportDelegate {
            override fun buildInitialAnnouncePacket() = makePacket(peerAId, type = MessageType.ANNOUNCE, payload = "A".toByteArray())
            override fun onLanPacketReceived(packet: BitchatPacket, peerID: String, relayAddress: String, ingressLinkID: String) {
                if (packet.type == MessageType.ANNOUNCE.value) transportA.promotePeerLink(ingressLinkID, packet.senderID.hex())
            }
            override fun onLanPeerConnected(peerID: String, linkID: String) {
                if (peerID == peerBId) connectedAB.countDown()
            }
            override fun onLanPeerDisconnected(linkID: String, relayAddress: String, peerID: String?) = Unit
        }
        transportB.delegate = object : LanTransportDelegate {
            override fun buildInitialAnnouncePacket() = makePacket(peerBId, type = MessageType.ANNOUNCE, payload = "B".toByteArray())
            override fun onLanPacketReceived(packet: BitchatPacket, peerID: String, relayAddress: String, ingressLinkID: String) {
                receivedB += packet
                if (packet.type == MessageType.ANNOUNCE.value) transportB.promotePeerLink(ingressLinkID, packet.senderID.hex())
                if (packet.type == MessageType.NOISE_ENCRYPTED.value) smallReceived.countDown()
            }
            override fun onLanPeerConnected(peerID: String, linkID: String) {
                if (peerID == peerAId) connectedAB.countDown()
            }
            override fun onLanPeerDisconnected(linkID: String, relayAddress: String, peerID: String?) = Unit
        }

        assertTrue(transportA.start())
        assertTrue(transportB.start())
        assertTrue("Expected A<->B LAN promotion", connectedAB.await(5, TimeUnit.SECONDS))

        val oversizePayload = ByteArray(LanFrameCodec.MAX_FRAME_BYTES + 256).also { java.util.Random(42).nextBytes(it) }
        val oversize = BitchatPacket(
            version = 2u,
            type = MessageType.NOISE_ENCRYPTED.value,
            senderID = hexToBytes8(peerAId),
            recipientID = hexToBytes8(peerBId),
            timestamp = 1_700_000_000_000uL,
            payload = oversizePayload,
            signature = null,
            ttl = 7u
        )
        assertTrue(oversize.toBinaryData(padding = true)!!.size > LanFrameCodec.MAX_FRAME_BYTES)
        assertFalse(transportA.sendToPeer(peerBId, oversize))
        assertTrue("Healthy LAN link must remain connected after oversize reject", transportA.isPeerConnected(peerBId))

        // Unfragmented oversize broadcastPacket also returns false without closing link
        assertFalse(transportA.broadcastPacket(RoutedPacket(oversize)))
        assertTrue("Healthy LAN link must remain connected after oversize broadcast reject", transportA.isPeerConnected(peerBId))

        // Healthy link still delivers subsequent packets
        val smallPayload = byteArrayOf(0x09, 0x08, 0x07)
        assertTrue(transportA.sendToPeer(peerBId, makePacket(peerAId, peerBId, MessageType.NOISE_ENCRYPTED, smallPayload)))
        assertTrue(smallReceived.await(5, TimeUnit.SECONDS))
        assertArrayEquals(smallPayload, receivedB.last { it.type == MessageType.NOISE_ENCRYPTED.value }.payload)
    }

    @Test
    fun `broadcastPacket sends preparedPackets fragments when full packet exceeds 64 KiB`() {
        val hub = MemoryDiscoveryHub()
        val peerAId = "000000000000002a"
        val peerBId = "000000000000002b"
        val connectedAB = CountDownLatch(2)
        val receivedFragments = CopyOnWriteArrayList<BitchatPacket>()
        val fragsDone = CountDownLatch(2)

        val transportA = LanMeshTransport(null, peerAId, { hub.adapterFor() }, { true }, keepAliveIntervalMs = 60_000L)
            .also { transports += it }
        val transportB = LanMeshTransport(null, peerBId, { hub.adapterFor() }, { true }, keepAliveIntervalMs = 60_000L)
            .also { transports += it }

        transportA.delegate = object : LanTransportDelegate {
            override fun buildInitialAnnouncePacket() = makePacket(peerAId, type = MessageType.ANNOUNCE, payload = "A".toByteArray())
            override fun onLanPacketReceived(packet: BitchatPacket, peerID: String, relayAddress: String, ingressLinkID: String) {
                if (packet.type == MessageType.ANNOUNCE.value) transportA.promotePeerLink(ingressLinkID, packet.senderID.hex())
            }
            override fun onLanPeerConnected(peerID: String, linkID: String) {
                if (peerID == peerBId) connectedAB.countDown()
            }
            override fun onLanPeerDisconnected(linkID: String, relayAddress: String, peerID: String?) = Unit
        }
        transportB.delegate = object : LanTransportDelegate {
            override fun buildInitialAnnouncePacket() = makePacket(peerBId, type = MessageType.ANNOUNCE, payload = "B".toByteArray())
            override fun onLanPacketReceived(packet: BitchatPacket, peerID: String, relayAddress: String, ingressLinkID: String) {
                if (packet.type == MessageType.ANNOUNCE.value) {
                    transportB.promotePeerLink(ingressLinkID, packet.senderID.hex())
                } else if (packet.type == MessageType.FRAGMENT.value) {
                    receivedFragments += packet
                    fragsDone.countDown()
                }
            }
            override fun onLanPeerConnected(peerID: String, linkID: String) {
                if (peerID == peerAId) connectedAB.countDown()
            }
            override fun onLanPeerDisconnected(linkID: String, relayAddress: String, peerID: String?) = Unit
        }

        assertTrue(transportA.start())
        assertTrue(transportB.start())
        assertTrue("Expected A<->B LAN promotion", connectedAB.await(5, TimeUnit.SECONDS))

        val oversizePayload = ByteArray(LanFrameCodec.MAX_FRAME_BYTES + 256).also { java.util.Random(99).nextBytes(it) }
        val oversize = BitchatPacket(
            version = 2u,
            type = MessageType.NOISE_ENCRYPTED.value,
            senderID = hexToBytes8(peerAId),
            recipientID = hexToBytes8(peerBId),
            timestamp = 1_700_000_000_000uL,
            payload = oversizePayload,
            signature = null,
            ttl = 7u
        )
        assertTrue(oversize.toBinaryData(padding = true)!!.size > LanFrameCodec.MAX_FRAME_BYTES)
        val frag1 = makePacket(peerAId, peerBId, MessageType.FRAGMENT, byteArrayOf(1, 2, 3))
        val frag2 = makePacket(peerAId, peerBId, MessageType.FRAGMENT, byteArrayOf(4, 5, 6))

        assertTrue(transportA.broadcastPacket(RoutedPacket(oversize, preparedPackets = listOf(frag1, frag2))))
        assertTrue(fragsDone.await(5, TimeUnit.SECONDS))
        assertEquals(2, receivedFragments.size)
        assertArrayEquals(byteArrayOf(1, 2, 3), receivedFragments[0].payload)
        assertArrayEquals(byteArrayOf(4, 5, 6), receivedFragments[1].payload)
    }
}
