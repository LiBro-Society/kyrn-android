package com.bitchat.android.board

import android.os.Build
import com.bitchat.android.mesh.PeerInfo
import com.bitchat.android.model.RequestSyncPacket
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.SpecialRecipients
import com.bitchat.android.sync.GCSFilter
import com.bitchat.android.sync.PacketIdUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertArrayEquals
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], manifest = Config.NONE)
class BoardServiceTest {

    private val me = TestAuthor(1)
    private val myPeer = "1111111111111111"
    private val bob = TestAuthor(60)
    private val bobPeer = "b0b0b0b0b0b0b0b0"
    private val eve = TestAuthor(90)
    private val evePeer = "eeeeeeeeeeeeeeee"

    private var now = 1_800_000_000_000L
    private val stores = mutableListOf<BoardStore>()

    private inner class FakeHost : BoardMeshHost {
        var peers: List<PeerInfo> = emptyList()
        val broadcasts = mutableListOf<BitchatPacket>()
        val directed = mutableListOf<Pair<String, BitchatPacket>>()
        val publicMessages = mutableListOf<String>()
        override val myPeerID: String = myPeer
        override fun signingPublicKey(): ByteArray? = me.publicKey
        override fun signData(data: ByteArray): ByteArray? = me.sign(data)
        override fun signPacket(packet: BitchatPacket): BitchatPacket? = packet
        override fun broadcastPacket(packet: BitchatPacket) { broadcasts += packet }
        override fun sendPacketDirected(packet: BitchatPacket, toPeerID: String): Boolean {
            directed += toPeerID to packet
            return true
        }
        override fun sendPublicMessage(text: String) { publicMessages += text }
        override fun verifiedPeers(): List<PeerInfo> = peers
        override fun myNickname(): String = "me"
    }

    private val host = FakeHost()

    private fun service(): BoardService {
        val store = BoardStore.openNamedForTests(RuntimeEnvironment.getApplication(), null)
        stores += store
        return BoardService(
            store = store,
            hostProvider = { host },
            scope = CoroutineScope(Dispatchers.Unconfined),
            clock = { now },
            random = SecureRandom(),
            replyPacingMs = 0
        ).also { services += it }
    }

    private val services = mutableListOf<BoardService>()

    @After
    fun tearDown() {
        services.forEach { it.stop() }
        stores.forEach { it.close() }
    }

    private fun publicMessage(text: String, senderHex: String, ts: Long = now, recipient: ByteArray? = SpecialRecipients.BROADCAST) =
        BitchatPacket(
            version = 1u,
            type = MessageType.MESSAGE.value,
            senderID = peerIdBytes(senderHex),
            recipientID = recipient,
            timestamp = ts.toULong(),
            payload = text.toByteArray(Charsets.UTF_8),
            signature = null,
            ttl = 7u
        )

    private fun bobPost(text: String, n: Int = 1, created: Long = now) =
        boardPacket(bob.post(text, created, n, nickname = "bob").encode(), bobPeer, created)

    private fun request(types: Long?, ids: List<ByteArray> = emptyList()): RequestSyncPacket {
        // a tiny false-positive rate keeps these tests deterministic
        val f = GCSFilter.buildFilter(ids, 256, 0.0001)
        return RequestSyncPacket(f.p, f.m.coerceAtLeast(1), f.data, types)
    }

    // ----------------------------------------------------------------------------- posting

    @Test
    fun `posting sends a board packet and a public mesh message and shows one item`() {
        val s = service()
        s.start()
        assertTrue(s.post("  anyone at the market?  "))

        assertEquals(1, host.broadcasts.size)
        val pkt = host.broadcasts[0]
        assertEquals(MessageType.BOARD_POST.value, pkt.type)
        assertNull(pkt.recipientID)
        val post = BoardWire.decode(pkt.payload) as BoardWire.Post
        assertTrue(post.verifySignature())
        assertEquals("anyone at the market?", post.content)
        assertEquals("", post.geohash)
        assertEquals(post.createdAtMs + BoardWire.MAX_LIFETIME_MS, post.expiresAtMs)
        assertArrayEquals(me.publicKey, post.authorSigningKey)

        assertEquals(listOf("anyone at the market?"), host.publicMessages)

        val items = s.items.value
        assertEquals(1, items.size)
        assertEquals(BoardSource.BOARD, items[0].source)
        assertTrue(items[0].isOwn)
        assertEquals(myPeer, items[0].senderPeer)
    }

    @Test
    fun `posting rejects empty and oversized text and sends nothing`() {
        val s = service()
        assertFalse(s.post("   "))
        assertFalse(s.post("a".repeat(513)))
        assertTrue(host.broadcasts.isEmpty())
        assertTrue(host.publicMessages.isEmpty())
        assertTrue(s.post("a".repeat(512)))
    }

    @Test
    fun `deleting an own post sends a signed tombstone and removes it`() {
        val s = service()
        s.start()
        s.post("temp")
        val id = s.items.value[0].id
        assertTrue(s.deletePost(id))
        assertTrue(s.items.value.isEmpty())
        val tomb = BoardWire.decode(host.broadcasts.last().payload) as BoardWire.Tombstone
        assertTrue(tomb.verifySignature())
        assertFalse(s.deletePost(id)) // nothing left to delete
    }

    @Test
    fun `deleting an own post while mesh host is offline drops it locally and blocks re-sync`() {
        val store = BoardStore.openNamedForTests(RuntimeEnvironment.getApplication(), null)
        stores += store
        var activeHost: BoardMeshHost? = host
        val s = BoardService(
            store = store,
            hostProvider = { activeHost },
            scope = CoroutineScope(Dispatchers.Unconfined),
            clock = { now },
            random = SecureRandom(),
            replyPacingMs = 0
        ).also { services += it }
        s.start()

        assertTrue(s.post("offline temp"))
        val ownId = s.items.value.single().id
        val postPkt = host.broadcasts.single()

        host.peers = listOf(bob.peerInfo(bobPeer))
        assertTrue(s.handleBoardPacket(bobPost("bob stays"), bobPeer))
        val bobId = s.items.value.first { !it.isOwn }.id

        // Nearby turns off: hostProvider() returns null.
        activeHost = null

        assertFalse(s.deletePost(bobId))
        assertTrue(s.deletePost(ownId))
        assertEquals(listOf(bobId), s.items.value.map { it.id })
        assertFalse(s.deletePost(ownId))
        assertTrue(store.syncPackets(now).all { it.isNotEmpty() })

        // When Nearby comes back on, a peer syncing the old post back cannot resurrect it.
        activeHost = host
        host.peers = listOf(me.peerInfo(myPeer), bob.peerInfo(bobPeer))
        s.handleBoardPacket(postPkt, bobPeer)
        assertTrue(s.items.value.none { it.id == ownId })
    }

    @Test
    fun `a post echoed back by the mesh is not shown twice`() {
        val s = service()
        s.start()
        s.post("echo")
        val ours = host.broadcasts[0]
        host.peers = listOf(me.peerInfo(myPeer))
        s.handleBoardPacket(ours, bobPeer)
        assertEquals(1, s.items.value.size)
    }

    // ----------------------------------------------------------------------------- receiving

    @Test
    fun `a stock peer's public message shows in the list`() {
        val s = service()
        s.start()
        val peer = bob.peerInfo(bobPeer, nickname = "bob", account = "npub-bob")
        assertEquals(IngestResult.ACCEPTED, s.onPublicMessage(publicMessage("hello from stock", bobPeer), peer))
        val item = s.items.value.single()
        assertEquals(BoardSource.PUBLIC_MESH, item.source)
        assertEquals("hello from stock", item.text)
        assertEquals("bob", item.nickname)
        assertEquals(bobPeer, item.senderPeer)
        assertEquals("npub-bob", item.accountKey)
        assertFalse(item.isOwn)
    }

    @Test
    fun `public messages from unverified peers, private messages and non-text are not shown`() {
        val s = service()
        s.start()
        assertEquals(
            IngestResult.REJECTED,
            s.onPublicMessage(publicMessage("x", bobPeer), bob.peerInfo(bobPeer, verified = false))
        )
        assertEquals(
            IngestResult.REJECTED,
            s.onPublicMessage(publicMessage("x", bobPeer, recipient = peerIdBytes(myPeer)), bob.peerInfo(bobPeer))
        )
        val badUtf8 = publicMessage("x", bobPeer).copy(payload = byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
        assertEquals(IngestResult.REJECTED, s.onPublicMessage(badUtf8, bob.peerInfo(bobPeer)))
        val wrongType = publicMessage("x", bobPeer).copy(type = MessageType.ANNOUNCE.value)
        assertEquals(IngestResult.REJECTED, s.onPublicMessage(wrongType, bob.peerInfo(bobPeer)))
        assertTrue(s.items.value.isEmpty())
    }

    @Test
    fun `a valid board packet is stored, attributed by signing key and relayed`() {
        val s = service()
        s.start()
        host.peers = listOf(bob.peerInfo(bobPeer, nickname = "bob", account = "npub-bob"))
        assertTrue(s.handleBoardPacket(bobPost("market opens at nine"), bobPeer))
        val item = s.items.value.single()
        assertEquals(BoardSource.BOARD, item.source)
        assertEquals("market opens at nine", item.text)
        assertEquals(bobPeer, item.senderPeer)
        assertEquals("npub-bob", item.accountKey)
    }

    @Test
    fun `attribution comes from the signing key, not from the packet's sender id`() {
        val s = service()
        s.start()
        host.peers = listOf(bob.peerInfo(bobPeer), eve.peerInfo(evePeer))
        // bob's signed post, but the packet claims to come from eve
        assertTrue(s.handleBoardPacket(boardPacket(bob.post("who am i", now).encode(), evePeer, now), evePeer))
        assertEquals(bobPeer, s.items.value.single().senderPeer)
    }

    @Test
    fun `a board post by an unknown key is kept with no peer`() {
        val s = service()
        s.start()
        host.peers = emptyList()
        assertTrue(s.handleBoardPacket(bobPost("stranger"), bobPeer))
        assertNull(s.items.value.single().senderPeer)
    }

    @Test
    fun `bad signature and truncated or garbage payloads are dropped and not relayed`() {
        val s = service()
        s.start()
        host.peers = listOf(bob.peerInfo(bobPeer))
        val good = bob.post("real", now, 1).encode()
        val badSig = good.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertFalse(s.handleBoardPacket(boardPacket(badSig, bobPeer, now), bobPeer))
        assertFalse(s.handleBoardPacket(boardPacket(good.copyOf(good.size - 10), bobPeer, now), bobPeer))
        assertFalse(s.handleBoardPacket(boardPacket(ByteArray(40) { it.toByte() }, bobPeer, now), bobPeer))
        assertFalse(s.handleBoardPacket(boardPacket(ByteArray(0), bobPeer, now), bobPeer))
        assertTrue(s.items.value.isEmpty())
        assertFalse(s.hasBoardEvidence(bobPeer))
    }

    @Test
    fun `an expired or far-future post is dropped, and a deleted post cannot come back`() {
        val s = service()
        s.start()
        host.peers = listOf(bob.peerInfo(bobPeer))
        assertFalse(s.handleBoardPacket(bobPost("old", created = now - 8 * DAY_MS), bobPeer))
        assertFalse(s.handleBoardPacket(bobPost("future", n = 2, created = now + 3 * 60 * 60 * 1000L), bobPeer))

        assertTrue(s.handleBoardPacket(bobPost("keep"), bobPeer))
        val tomb = bob.tombstone(bob.postId(1), now + 10)
        now += 10
        assertTrue(s.handleBoardPacket(boardPacket(tomb.encode(), bobPeer, now), bobPeer))
        assertTrue(s.items.value.isEmpty())
        assertFalse(s.handleBoardPacket(bobPost("keep"), bobPeer))
        // a tombstone with a bad signature does nothing
        val forged = BoardWire.Tombstone(bob.postId(5), bob.publicKey, now, ByteArray(64))
        assertFalse(s.handleBoardPacket(boardPacket(forged.encode(), bobPeer, now), bobPeer))
    }

    @Test
    fun `a board post and the same text as a public message are one item`() {
        val s = service()
        s.start()
        val peer = bob.peerInfo(bobPeer)
        host.peers = listOf(peer)
        s.handleBoardPacket(bobPost("both ways"), bobPeer)
        s.onPublicMessage(publicMessage("both ways", bobPeer, ts = now + 1000), peer)
        assertEquals(1, s.items.value.size)
        assertEquals(BoardSource.BOARD, s.items.value[0].source)
    }

    // --------------------------------------------------------------------------------- sync

    private fun directBob() = bob.peerInfo(bobPeer, connected = true, direct = true)

    @Test
    fun `no board request goes to a peer with no board evidence`() {
        val s = service()
        s.start()
        host.peers = listOf(directBob(), eve.peerInfo(evePeer))
        assertEquals(0, s.syncWithNeighbours())
        assertFalse(s.requestBoardSync(bobPeer))
        assertTrue(host.directed.isEmpty())
        assertTrue(host.broadcasts.isEmpty())
    }

    @Test
    fun `a valid board post from a neighbour is evidence, then requests go to it directly`() {
        val s = service()
        s.start()
        host.peers = listOf(directBob(), eve.peerInfo(evePeer))
        s.handleBoardPacket(bobPost("hi"), bobPeer)
        assertTrue(s.hasBoardEvidence(bobPeer))
        assertFalse(s.hasBoardEvidence(evePeer))

        assertEquals(1, s.syncWithNeighbours())
        assertEquals(1, host.directed.size)
        val (to, pkt) = host.directed[0]
        assertEquals(bobPeer, to)
        assertEquals(MessageType.REQUEST_SYNC.value, pkt.type)
        assertArrayEquals(peerIdBytes(bobPeer), pkt.recipientID) // never a broadcast
        assertEquals(0u.toUByte(), pkt.ttl)
        val req = RequestSyncPacket.decode(pkt.payload)!!
        assertTrue(req.wantsBoard)
        assertTrue(req.isBoardOnly)
        assertTrue(host.broadcasts.isEmpty())
    }

    @Test
    fun `evidence alone is not enough, the peer must be a connected direct neighbour`() {
        val s = service()
        s.start()
        host.peers = listOf(bob.peerInfo(bobPeer, connected = true, direct = false))
        s.handleBoardPacket(bobPost("relayed"), bobPeer)
        assertTrue(s.hasBoardEvidence(bobPeer))
        assertEquals(0, s.syncWithNeighbours())
        host.peers = listOf(bob.peerInfo(bobPeer, connected = false, direct = true))
        assertEquals(0, s.syncWithNeighbours())
        assertTrue(host.directed.isEmpty())
    }

    @Test
    fun `a board-type request from a peer is evidence too`() {
        val s = service()
        s.start()
        host.peers = listOf(directBob())
        s.handleBoardSyncRequest(bobPeer, request(RequestSyncPacket.TYPE_BOARD))
        assertTrue(s.hasBoardEvidence(bobPeer))
        assertEquals(1, s.syncWithNeighbours())
    }

    @Test
    fun `a plain request is not a board request and gets no board packets`() {
        val s = service()
        s.start()
        s.post("secret board text")
        host.directed.clear()
        assertEquals(0, s.handleBoardSyncRequest(bobPeer, request(null)))
        assertEquals(0, s.handleBoardSyncRequest(bobPeer, request(0x03L)))
        assertFalse(s.hasBoardEvidence(bobPeer))
        assertTrue(host.directed.isEmpty())
    }

    @Test
    fun `board request is answered with only the packets the filter lacks, ttl 0, directed`() {
        val s = service()
        s.start()
        host.peers = listOf(bob.peerInfo(bobPeer))
        s.handleBoardPacket(bobPost("one", 1), bobPeer)
        s.handleBoardPacket(bobPost("two", 2), bobPeer)
        s.handleBoardPacket(bobPost("three", 3), bobPeer)
        // the asker already has "one": send exactly the other two
        val have = PacketIdUtil.computeIdBytes(bobPost("one", 1))
        assertEquals(2, s.handleBoardSyncRequest(evePeer, request(RequestSyncPacket.TYPE_BOARD, listOf(have))))
        assertEquals(2, host.directed.size)
        for ((to, pkt) in host.directed) {
            assertEquals(evePeer, to)
            assertEquals(MessageType.BOARD_POST.value, pkt.type)
            assertEquals(0u.toUByte(), pkt.ttl)
            assertTrue((BoardWire.decode(pkt.payload) as BoardWire.Post).verifySignature())
        }
        val texts = host.directed.map { (BoardWire.decode(it.second.payload) as BoardWire.Post).content }.toSet()
        assertEquals(setOf("two", "three"), texts)
    }

    @Test
    fun `at most one board reply per peer per 30 seconds`() {
        val s = service()
        s.start()
        host.peers = listOf(bob.peerInfo(bobPeer))
        s.handleBoardPacket(bobPost("one"), bobPeer)
        val req = request(RequestSyncPacket.TYPE_BOARD)
        assertEquals(1, s.handleBoardSyncRequest(evePeer, req))
        now += 29_999
        assertEquals(0, s.handleBoardSyncRequest(evePeer, req))
        // another peer is not limited by eve's reply
        assertEquals(1, s.handleBoardSyncRequest("cccccccccccccccc", req))
        now += 1
        assertEquals(1, s.handleBoardSyncRequest(evePeer, req))
        assertEquals(3, host.directed.size)
    }

    @Test
    fun `a reply carries at most 200 packets`() {
        val s = service()
        s.start()
        // 200 stored posts (the cap) plus 20 orphan tombstones = 220 offerable packets
        for (a in 1..40) {
            val author = TestAuthor(200 + a * 2)
            for (k in 1..5) {
                val post = author.post("p$a-$k", now - (a * 5 + k) * 1000L, a * 10 + k)
                val bytes = boardPacket(post.encode(), bobPeer, now).toBinaryData(false)!!
                s.store.ingestPost(post, bytes, null, null, false, now)
            }
        }
        // orphan tombstones are capped at 5 per author, so four authors give 20
        for (a in 1..4) {
            val t = TestAuthor(500 + a * 2)
            for (i in 1..5) {
                val tomb = t.tombstone(t.postId(i), now - (a * 5 + i) * 1000L)
                val bytes = boardPacket(tomb.encode(), bobPeer, now).toBinaryData(false)!!
                s.store.ingestTombstone(tomb, bytes, now)
            }
        }
        assertEquals(220, s.store.syncPackets(now).size)
        assertEquals(BoardService.MAX_REPLY_PACKETS, s.handleBoardSyncRequest(evePeer, request(RequestSyncPacket.TYPE_BOARD)))
        assertEquals(200, host.directed.size)
    }

    @Test
    fun `second request to the same neighbour waits 30 seconds`() {
        val s = service()
        s.start()
        host.peers = listOf(directBob())
        s.handleBoardPacket(bobPost("hi"), bobPeer)
        assertEquals(1, s.syncWithNeighbours())
        now += 10_000
        assertEquals(0, s.syncWithNeighbours())
        now += 20_000
        assertEquals(1, s.syncWithNeighbours())
    }

    @Test
    fun `sync loop fixes a missing post across two services`() {
        // alice has a post; bob's service asks and receives it
        val aliceHost = host
        val alice = service()
        alice.start()
        aliceHost.peers = listOf(bob.peerInfo(bobPeer))
        alice.post("from alice")
        val packets = aliceHost.broadcasts.toList()
        assertEquals(1, packets.size)

        val reply = alice.handleBoardSyncRequest(bobPeer, request(RequestSyncPacket.TYPE_BOARD))
        assertEquals(1, reply)
        val sent = aliceHost.directed.single().second
        // the receiving side ingests what was sent
        val other = service()
        other.start()
        aliceHost.peers = listOf(me.peerInfo(myPeer))
        assertTrue(other.handleBoardPacket(sent, myPeer))
        assertEquals("from alice", other.items.value.single().text)
        assertNotNull(other.items.value.single().senderPeer)
    }

    @Test
    fun `handleBoardPacket drops non-broadcast packets and rate limits packet floods per peer`() {
        val s = service()
        s.start()
        host.peers = listOf(bob.peerInfo(bobPeer))

        val directed = bobPost("directed", n = 1).copy(recipientID = peerIdBytes(myPeer))
        assertFalse(s.handleBoardPacket(directed, bobPeer))

        for (i in 1..BoardService.MAX_BROADCAST_PACKETS_PER_WINDOW) {
            assertTrue(
                "Packet $i within limit should pass",
                s.handleBoardPacket(bobPost("msg-$i", n = i), bobPeer)
            )
        }
        assertFalse(
            "Flood beyond MAX_BROADCAST_PACKETS_PER_WINDOW must be dropped",
            s.handleBoardPacket(bobPost("flood", n = 999), bobPeer)
        )
        now += BoardService.PACKET_RATE_WINDOW_MS + 1L
        assertTrue(s.handleBoardPacket(bobPost("after-window", n = 1000), bobPeer))
    }
}
