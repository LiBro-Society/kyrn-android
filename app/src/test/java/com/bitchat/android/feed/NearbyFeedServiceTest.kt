package com.bitchat.android.feed

import android.content.Context
import android.os.Build
import com.bitchat.android.board.BoardItem
import com.bitchat.android.board.BoardSource
import com.bitchat.android.board.BoardWire
import com.bitchat.android.feed.ui.PostMapping
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.mesh.PacketProcessor
import com.bitchat.android.mesh.PacketProcessorDelegate
import com.bitchat.android.mesh.PeerInfo
import com.bitchat.android.model.LocalAccountBinding
import com.bitchat.android.model.RoutedPacket
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.SpecialRecipients
import com.bitchat.android.shell.ComposeLogic
import com.bitchat.android.shell.ThreadReplyMerge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], manifest = Config.NONE)
class NearbyFeedServiceTest {

    private lateinit var context: Context
    private lateinit var db: FeedDatabase
    private val processors = mutableListOf<PacketProcessor>()

    private val myPeerId = "1111111111111111"
    private val peerAId = "2222222222222222"
    private val peerBId = "3333333333333333"
    private var nowMs = 1_800_000_000_000L

    private class FakeNearbyMeshHost(
        override val myPeerID: String,
        var peers: MutableMap<String, PeerInfo> = LinkedHashMap(),
        var verifyStrict: Boolean = true
    ) : NearbyFeedMeshHost {
        val broadcasts = mutableListOf<BitchatPacket>()
        val directed = mutableListOf<Pair<String, BitchatPacket>>()

        override fun signPacket(packet: BitchatPacket): BitchatPacket =
            packet.copy(signature = ByteArray(64) { 0x5A })

        override fun broadcastPacket(packet: BitchatPacket): Boolean {
            broadcasts += packet
            return true
        }

        override fun sendPacketDirected(packet: BitchatPacket, toPeerID: String): Boolean {
            directed += toPeerID to packet
            return true
        }

        override fun verifyPacketSignatureStrict(packet: BitchatPacket, peerID: String): Boolean =
            verifyStrict && packet.signature?.size == 64

        override fun getPeerInfo(peerID: String): PeerInfo? = peers[peerID]
    }

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        FeedNetwork.offlineForTests = true
        FeedAccount.secureProvider = { ctx ->
            SecureIdentityStateManager(
                ctx.getSharedPreferences("nearby_feed_test_prefs", Context.MODE_PRIVATE),
                testOnly = true
            )
        }
        context.getSharedPreferences("nearby_feed_test_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.resetForTests()
        db = FeedDatabase.getInstance(context)
        db.wipeAll()
        FeedNetwork.wipe(context)
        NearbyFeedService.setShared(null)
    }

    @After
    fun tearDown() = runBlocking {
        processors.forEach(PacketProcessor::shutdown)
        processors.clear()
        NearbyFeedService.setShared(null)
        FeedAccount.wipe(context)
        FeedAccount.resetForTests()
        context.getSharedPreferences("nearby_feed_test_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.secureProvider = null
        FeedNetwork.offlineForTests = false
        db.wipeAll()
        Unit
    }

    private fun peerInfo(peerId: String, boundPubkey: String?, nickname: String = "Peer") = PeerInfo(
        id = peerId,
        nickname = nickname,
        isConnected = true,
        isDirectConnection = true,
        noisePublicKey = ByteArray(32) { 1 },
        signingPublicKey = ByteArray(32) { 2 },
        isVerifiedNickname = true,
        lastSeen = nowMs,
        boundNostrPubkeyHex = boundPubkey
    )

    private fun hexBytes(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun makePacket(
        event: NostrEvent,
        senderPeerId: String = peerAId,
        recipientId: ByteArray? = null,
        type: UByte = MessageType.NEARBY_FEED_EVENT.value,
        sig: ByteArray? = ByteArray(64) { 0x42 }
    ): BitchatPacket = BitchatPacket(
        version = 1u,
        type = type,
        senderID = hexBytes(senderPeerId),
        recipientID = recipientId,
        timestamp = nowMs.toULong(),
        payload = event.toJsonString().toByteArray(Charsets.UTF_8),
        signature = sig,
        ttl = NearbyFeedService.NEARBY_FEED_TTL_HOPS
    )

    @Test
    fun validSignedKind1FromBoundPeerIsAcceptedPersistedAndSurvivesHydration() {
        val (alicePriv, alicePub) = NostrCrypto.generateKeyPair()
        val host = FakeNearbyMeshHost(
            myPeerID = myPeerId,
            peers = linkedMapOf(peerAId to peerInfo(peerAId, alicePub, "Alice"))
        )
        val service = NearbyFeedService(
            hostProvider = { host },
            onAcceptedEvent = { ev -> FeedNetwork.ingestNearbyPost(context, ev, heardAtMs = nowMs) },
            clock = { nowMs }
        )

        val ev = NostrEvent.createTextNote(
            content = "Water station open at north gate",
            publicKeyHex = alicePub,
            privateKeyHex = alicePriv,
            createdAt = (nowMs / 1000L - 120L).toInt()
        )
        assertTrue(service.handlePacket(makePacket(ev, senderPeerId = peerAId), peerAId))

        // Stored like a normal post in FeedDatabase (with full signed event JSON) and in nearbyPosts flow.
        val storedPost = db.getPost(ev.id)
        assertNotNull(storedPost)
        assertEquals(alicePub, storedPost!!.pubkey)
        assertEquals("Water station open at north gate", storedPost.text)
        assertEquals(ev.sig, db.getPostEvent(ev.id)?.sig)
        assertEquals(listOf(ev.id), FeedNetwork.nearbyPosts.value.map { it.id })

        // Duplicate delivery is accepted as valid without duplicating storage.
        assertTrue(service.handlePacket(makePacket(ev, senderPeerId = peerAId), peerAId))
        assertEquals(1, FeedNetwork.nearbyPosts.value.size)

        // Hydrates cleanly from SQLite (simulating restart while offline).
        FeedNetwork.hydrateNearbyFromDb(context, nowMs = nowMs)
        assertEquals(listOf(ev.id), FeedNetwork.nearbyPosts.value.map { it.id })

        // Expires after 7 days (matching board lifetime).
        FeedNetwork.hydrateNearbyFromDb(context, nowMs = nowMs + BoardWire.MAX_LIFETIME_MS + 1_000L)
        assertTrue(FeedNetwork.nearbyPosts.value.isEmpty())
    }

    @Test
    fun broadcastEventSendsSignedTtlLimitedPacketAndDeliversOnceToNewDirectPeer() {
        val (mePriv, mePub) = NostrCrypto.generateKeyPair()
        val (_, peerBPub) = NostrCrypto.generateKeyPair()
        val host = FakeNearbyMeshHost(
            myPeerID = myPeerId,
            peers = linkedMapOf(peerBId to peerInfo(peerBId, peerBPub, "Bob"))
        )
        val service = NearbyFeedService(
            hostProvider = { host },
            onAcceptedEvent = { true },
            clock = { nowMs }
        )

        val ev = NostrEvent.createTextNote(
            content = "Offline update from plaza",
            publicKeyHex = mePub,
            privateKeyHex = mePriv,
            createdAt = (nowMs / 1000L).toInt()
        )
        assertTrue(service.broadcastEvent(ev))
        assertEquals(1, host.broadcasts.size)
        val sent = host.broadcasts.single()
        assertEquals(MessageType.NEARBY_FEED_EVENT.value, sent.type)
        assertEquals(null, sent.recipientID)
        assertEquals(NearbyFeedService.NEARBY_FEED_TTL_HOPS, sent.ttl)
        assertEquals(64, sent.signature?.size)
        val decoded = NostrEvent.fromJsonString(sent.payload.toString(Charsets.UTF_8))
        assertEquals(ev, decoded)

        // Newly connected verified direct peer receives the recent own event once.
        service.onVerifiedDirectPeer(peerBId)
        assertEquals(1, host.directed.size)
        assertEquals(peerBId, host.directed.single().first)
        service.onVerifiedDirectPeer(peerBId)
        assertEquals(1, host.directed.size)
    }

    @Test
    fun rejectsWrongPubkeyUnboundPeerBadSigTamperedEventAndForgedIdDoesNotBlockGenuine() {
        val (alicePriv, alicePub) = NostrCrypto.generateKeyPair()
        val (bobPriv, bobPub) = NostrCrypto.generateKeyPair()
        val accepted = mutableListOf<NostrEvent>()
        val host = FakeNearbyMeshHost(
            myPeerID = myPeerId,
            peers = linkedMapOf(
                peerAId to peerInfo(peerAId, alicePub, "Alice"),
                peerBId to peerInfo(peerBId, null, "Unbound")
            )
        )
        val service = NearbyFeedService(
            hostProvider = { host },
            onAcceptedEvent = { ev -> accepted.add(ev); true },
            clock = { nowMs }
        )
        val createdAt = (nowMs / 1000L - 30L).toInt()

        // 1. Wrong pubkey: peer bound to Alice sends Bob's genuinely signed event -> rejected.
        val bobEvent = NostrEvent.createTextNote("I am Bob", bobPub, bobPriv, createdAt = createdAt)
        assertFalse(service.handlePacket(makePacket(bobEvent, senderPeerId = peerAId), peerAId))

        // 2. Unbound peer: peer with no verified 0xE2/0xE3 binding -> rejected.
        assertFalse(service.handlePacket(makePacket(bobEvent, senderPeerId = peerBId), peerBId))

        // 3. Bad Nostr signature on Alice's genuine event id -> rejected.
        val genuine = NostrEvent.createTextNote("Genuine Alice note", alicePub, alicePriv, createdAt = createdAt)
        val badSig = genuine.copy(sig = "00".repeat(64))
        assertFalse(service.handlePacket(makePacket(badSig, senderPeerId = peerAId), peerAId))

        // 4. Tampered content keeping original id/sig -> rejected.
        val tamperedContent = genuine.copy(content = "Tampered text")
        assertFalse(service.handlePacket(makePacket(tamperedContent, senderPeerId = peerAId), peerAId))

        // 5. Tampered id -> rejected.
        val tamperedId = genuine.copy(id = "f".repeat(64))
        assertFalse(service.handlePacket(makePacket(tamperedId, senderPeerId = peerAId), peerAId))

        // 6. Missing sig -> rejected.
        val noSig = genuine.copy(sig = null)
        assertFalse(service.handlePacket(makePacket(noSig, senderPeerId = peerAId), peerAId))

        // 7. Directed (non-broadcast) packet -> rejected.
        assertFalse(service.handlePacket(makePacket(genuine, senderPeerId = peerAId, recipientId = hexBytes(myPeerId)), peerAId))

        // 8. Bad outer mesh Ed25519 signature -> rejected.
        host.verifyStrict = false
        assertFalse(service.handlePacket(makePacket(genuine, senderPeerId = peerAId), peerAId))
        host.verifyStrict = true

        assertTrue("No rejected event may be accepted", accepted.isEmpty())

        // 9. Genuine event with the SAME id as the earlier forged copy MUST still be accepted!
        assertTrue(service.handlePacket(makePacket(genuine, senderPeerId = peerAId), peerAId))
        assertEquals(listOf(genuine.id), accepted.map { it.id })
    }

    @Test
    fun rejectsAllNonKind1DmsPrivateKindsMalformedETagsAndOversizeOnBothReceiveAndSend() {
        val (alicePriv, alicePub) = NostrCrypto.generateKeyPair()
        val accepted = mutableListOf<NostrEvent>()
        val host = FakeNearbyMeshHost(
            myPeerID = myPeerId,
            peers = linkedMapOf(peerAId to peerInfo(peerAId, alicePub, "Alice"))
        )
        val service = NearbyFeedService(
            hostProvider = { host },
            onAcceptedEvent = { ev -> accepted.add(ev); true },
            clock = { nowMs }
        )
        val createdAt = (nowMs / 1000L - 10L).toInt()

        // Non-kind-1 events including every DM / private kind (4, 13, 14, 15, 1059) and other feed kinds.
        val disallowedKinds = listOf(
            4, // legacy NIP-04 DM
            NostrKind.SEAL, // 13
            NostrKind.DIRECT_MESSAGE, // 14
            NostrKind.FILE_MESSAGE, // 15
            NostrKind.GIFT_WRAP, // 1059
            NostrKind.METADATA, // 0
            NostrKind.CONTACTS, // 3
            NostrKind.DELETION, // 5
            NostrKind.REPOST, // 6
            NostrKind.REACTION, // 7
            NostrKind.KASPA_TIP_RECEIPT, // 9736
            NostrKind.COURIER_DROP // 1401
        )
        for (kind in disallowedKinds) {
            val ev = NostrEvent(
                pubkey = alicePub,
                createdAt = createdAt,
                kind = kind,
                tags = emptyList(),
                content = "private or non-kind-1 payload $kind"
            ).sign(alicePriv)
            assertFalse("kind $kind must be rejected on receive", service.handlePacket(makePacket(ev), peerAId))
            assertFalse("kind $kind must be rejected on broadcast", service.broadcastEvent(ev))
        }

        // Malformed e-tags / markers / mention-only / excess e-tags / malformed p-tags rejected on both paths.
        val validTarget = "a".repeat(64)
        val badTagEvents = listOf(
            // non-64-hex e-tag
            NostrEvent(pubkey = alicePub, createdAt = createdAt, kind = NostrKind.TEXT_NOTE, tags = listOf(listOf("e", "not-a-hex-id", "", "root")), content = "Bad e hex").sign(alicePriv),
            // uppercase hex e-tag
            NostrEvent(pubkey = alicePub, createdAt = createdAt, kind = NostrKind.TEXT_NOTE, tags = listOf(listOf("e", "A".repeat(64), "", "root")), content = "Uppercase e hex").sign(alicePriv),
            // empty e-tag
            NostrEvent(pubkey = alicePub, createdAt = createdAt, kind = NostrKind.TEXT_NOTE, tags = listOf(listOf("e")), content = "Empty e tag").sign(alicePriv),
            // invalid NIP-10 marker
            NostrEvent(pubkey = alicePub, createdAt = createdAt, kind = NostrKind.TEXT_NOTE, tags = listOf(listOf("e", validTarget, "", "bogus")), content = "Bad marker").sign(alicePriv),
            // mention-only e-tag (no reply target)
            NostrEvent(pubkey = alicePub, createdAt = createdAt, kind = NostrKind.TEXT_NOTE, tags = listOf(listOf("e", validTarget, "", "mention")), content = "Mention only").sign(alicePriv),
            // duplicate root markers
            NostrEvent(
                pubkey = alicePub,
                createdAt = createdAt,
                kind = NostrKind.TEXT_NOTE,
                tags = listOf(listOf("e", "a".repeat(64), "", "root"), listOf("e", "b".repeat(64), "", "root")),
                content = "Two roots"
            ).sign(alicePriv),
            // too many e-tags (> MAX_E_TAGS)
            NostrEvent(
                pubkey = alicePub,
                createdAt = createdAt,
                kind = NostrKind.TEXT_NOTE,
                tags = (1..(NearbyFeedService.MAX_E_TAGS + 1)).map { i -> listOf("e", "%064x".format(i)) },
                content = "Too many e tags"
            ).sign(alicePriv),
            // malformed p-tag
            NostrEvent(
                pubkey = alicePub,
                createdAt = createdAt,
                kind = NostrKind.TEXT_NOTE,
                tags = listOf(listOf("e", validTarget, "", "root"), listOf("p", "invalid-pubkey")),
                content = "Bad p tag"
            ).sign(alicePriv)
        )
        for (bad in badTagEvents) {
            assertFalse("malformed tag event '${bad.content}' must be rejected on receive", service.handlePacket(makePacket(bad), peerAId))
            assertFalse("malformed tag event '${bad.content}' must be rejected on broadcast", service.broadcastEvent(bad))
        }

        // Self-reply loop (e-tag == event id) must be rejected even before signature check.
        val selfLoopId = "c".repeat(64)
        val selfLoop = NostrEvent(
            id = selfLoopId,
            pubkey = alicePub,
            createdAt = createdAt,
            kind = NostrKind.TEXT_NOTE,
            tags = listOf(listOf("e", selfLoopId, "", "root")),
            content = "Self reply loop",
            sig = "ab".repeat(64)
        )
        val lenientSigService = NearbyFeedService(
            hostProvider = { host },
            onAcceptedEvent = { ev -> accepted.add(ev); true },
            clock = { nowMs },
            eventVerifier = { true }
        )
        assertFalse(lenientSigService.handlePacket(makePacket(selfLoop), peerAId))
        assertFalse(lenientSigService.broadcastEvent(selfLoop))

        // Secret key content must never broadcast.
        val secretNote = NostrEvent.createTextNote(
            content = FeedKeys.nsecOf(alicePriv),
            publicKeyHex = alicePub,
            privateKeyHex = alicePriv,
            createdAt = createdAt
        )
        assertFalse(service.broadcastEvent(secretNote))

        // Oversize content (>512 UTF-8 bytes) rejected on both paths.
        val oversize = NostrEvent.createTextNote(
            content = "x".repeat(BoardWire.CONTENT_MAX_BYTES + 1),
            publicKeyHex = alicePub,
            privateKeyHex = alicePriv,
            createdAt = createdAt
        )
        assertFalse(service.handlePacket(makePacket(oversize), peerAId))
        assertFalse(service.broadcastEvent(oversize))

        // Wrong outer packet types (DM/carrier/courier/public message) rejected even with valid kind-1 JSON.
        val validNote = NostrEvent.createTextNote("Public note", alicePub, alicePriv, createdAt = createdAt)
        for (wrongType in listOf(
            MessageType.NOISE_ENCRYPTED.value,
            MessageType.COURIER_ENVELOPE.value,
            MessageType.NOSTR_CARRIER.value,
            MessageType.MESSAGE.value
        )) {
            assertFalse(service.handlePacket(makePacket(validNote, type = wrongType), peerAId))
        }

        assertTrue(accepted.isEmpty())
        assertTrue(host.broadcasts.isEmpty())
    }

    @Test
    fun endToEndBoardCollapseSameIdRelayDedupAndOfflineActionsWork() {
        val (mePriv, mePub) = NostrCrypto.generateKeyPair()
        val (alicePriv, alicePub) = NostrCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(mePriv) as FeedKeys.ParseResult.Ok))

        val host = FakeNearbyMeshHost(
            myPeerID = myPeerId,
            peers = linkedMapOf(peerAId to peerInfo(peerAId, alicePub, "Alice"))
        )
        val service = NearbyFeedService(
            hostProvider = { host },
            onAcceptedEvent = { ev -> FeedNetwork.ingestNearbyPost(context, ev, heardAtMs = nowMs) },
            clock = { nowMs }
        )

        val postSec = (nowMs / 1000L) - 120L
        val ev = NostrEvent.createTextNote(
            content = "Coffee ready at camp B",
            publicKeyHex = alicePub,
            privateKeyHex = alicePriv,
            createdAt = postSec.toInt()
        )
        assertTrue(service.handlePacket(makePacket(ev, senderPeerId = peerAId), peerAId))

        val boardCopy = BoardItem(
            id = "b:copy1",
            source = BoardSource.BOARD,
            senderPeer = peerAId,
            accountKey = alicePub,
            nickname = "anon9999",
            text = "Coffee ready at camp B",
            timeMs = postSec * 1000L,
            isOwn = false
        )

        // 1. Receiver does NOT follow Alice -> still sees ONE full Nostr card with Nearby badge, no board duplicate.
        val offlineMerged = HomeFeedMerge.mergeFollowing(
            nostrPosts = emptyList(),
            boardItems = listOf(boardCopy),
            me = mePub,
            nearbyNostrPosts = FeedNetwork.nearbyPosts.value
        )
        assertEquals(1, offlineMerged.size)
        val item = offlineMerged.single() as HomeFeedItem.Nostr
        assertEquals(ev.id, item.id)
        assertTrue(item.isNearby)

        val aliceProfile = ProfileMetadata.parse("""{"name":"alice","display_name":"Alice Lin"}""")
        val ui = PostMapping.toUi(
            post = item.post,
            profile = aliceProfile,
            stats = FeedDatabase.PostStats(),
            me = mePub,
            nowSeconds = nowMs / 1000L,
            imeta = emptyList(),
            picturesHiddenByUser = false,
            pending = null,
            isNearby = item.isNearby
        )
        assertTrue(ui.isNearby)
        assertFalse(ui.isNearbyOnly)
        assertEquals("Alice Lin", ui.name)
        assertEquals("@alice", ui.handle)
        assertEquals("2m", ui.time)

        // 2. Offline actions (like, repost, reply) work on the mesh-received post and queue in SQLite outbox.
        val found = FeedNetwork.findPostById(context, ev.id)
        assertNotNull(found)
        assertTrue(FeedNetwork.toggleLike(context, found!!))
        assertTrue(FeedNetwork.repost(context, found))
        val replyEv = FeedNetwork.publishNoteReturningEvent(context, "On my way!", replyTo = found)
        assertNotNull(replyEv)
        val pendingKinds = db.getPendingPublishes(mePub).map { it.event.kind }.toSet()
        assertTrue(NostrKind.REACTION in pendingKinds)
        assertTrue(NostrKind.REPOST in pendingKinds)
        assertTrue(NostrKind.TEXT_NOTE in pendingKinds)

        // 3. When the SAME event later arrives from relays (same id), Home Following still shows strictly ONE post.
        val relayCopy = FeedPost(ev.id, alicePub, ev.createdAt, ev.content)
        val afterRelayMerged = HomeFeedMerge.mergeFollowing(
            nostrPosts = listOf(relayCopy),
            boardItems = listOf(boardCopy),
            me = mePub,
            nearbyNostrPosts = FeedNetwork.nearbyPosts.value
        )
        assertEquals(1, afterRelayMerged.size)
        assertEquals(ev.id, afterRelayMerged.single().id)
        assertTrue(afterRelayMerged.single().isNearby)
    }

    @Test
    fun packetProcessorHandlesAndRelaysValidBroadcast0xB8AndDropsDirectedOrRejected() = runBlocking {
        var allowNext = true
        val handled = mutableListOf<ByteArray>()
        val relayed = mutableListOf<ByteArray>()
        var onHandled = CompletableDeferred<Unit>()
        var onRelayed = CompletableDeferred<Unit>()

        val processor = PacketProcessor(myPeerId).also {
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
                override fun handleNearbyFeedEvent(routed: RoutedPacket): Boolean {
                    handled += routed.packet.payload
                    onHandled.complete(Unit)
                    return allowNext
                }
                override suspend fun handleLeave(routed: RoutedPacket) = Unit
                override fun handleFragment(packet: BitchatPacket): BitchatPacket? = null
                override fun handleRequestSync(routed: RoutedPacket) = Unit
                override fun sendAnnouncementToPeer(peerID: String) = Unit
                override fun relayPacket(routed: RoutedPacket) {
                    relayed += routed.packet.payload
                    onRelayed.complete(Unit)
                }
                override fun sendToPeer(peerID: String, routed: RoutedPacket): Boolean = false
            }
        }

        val payload1 = """{"id":"1"}""".toByteArray()
        processor.processPacket(
            RoutedPacket(
                BitchatPacket(
                    version = 1u,
                    type = MessageType.NEARBY_FEED_EVENT.value,
                    senderID = hexBytes(peerAId),
                    recipientID = null,
                    timestamp = 1UL,
                    payload = payload1,
                    ttl = 3u
                ),
                peerID = peerAId
            )
        )
        withTimeout(5_000) {
            onHandled.await()
            onRelayed.await()
        }
        assertEquals(1, handled.size)
        assertEquals(1, relayed.size)

        // Rejected broadcast must NOT relay.
        allowNext = false
        onHandled = CompletableDeferred()
        processor.processPacket(
            RoutedPacket(
                BitchatPacket(
                    version = 1u,
                    type = MessageType.NEARBY_FEED_EVENT.value,
                    senderID = hexBytes(peerAId),
                    recipientID = SpecialRecipients.BROADCAST,
                    timestamp = 2UL,
                    payload = """{"id":"2"}""".toByteArray(),
                    ttl = 3u
                ),
                peerID = peerAId
            )
        )
        withTimeout(5_000) { onHandled.await() }
        delay(50)
        assertEquals(2, handled.size)
        assertEquals(1, relayed.size)

        // Directed 0xB8 must be dropped without handling or relaying.
        allowNext = true
        processor.processPacket(
            RoutedPacket(
                BitchatPacket(
                    version = 1u,
                    type = MessageType.NEARBY_FEED_EVENT.value,
                    senderID = hexBytes(peerAId),
                    recipientID = hexBytes(myPeerId),
                    timestamp = 3UL,
                    payload = """{"id":"3"}""".toByteArray(),
                    ttl = 3u
                ),
                peerID = peerAId
            )
        )
        delay(80)
        assertEquals(2, handled.size)
        assertEquals(1, relayed.size)
    }

    @Test
    fun relayedNearbyPacketFromForwardingLanPeerVerifiesOriginSignatureAndBinding() {
        val (alicePriv, alicePub) = NostrCrypto.generateKeyPair()
        val (_, bobPub) = NostrCrypto.generateKeyPair()
        val checkedPeers = mutableListOf<String>()
        val accepted = mutableListOf<NostrEvent>()
        val host = object : NearbyFeedMeshHost {
            override val myPeerID: String = myPeerId
            var allowPeerASig = true
            val peers = linkedMapOf(
                peerAId to peerInfo(peerAId, alicePub, "Alice"),
                peerBId to peerInfo(peerBId, bobPub, "BobRelay")
            )
            override fun signPacket(packet: BitchatPacket): BitchatPacket = packet
            override fun broadcastPacket(packet: BitchatPacket): Boolean = true
            override fun sendPacketDirected(packet: BitchatPacket, toPeerID: String): Boolean = true
            override fun verifyPacketSignatureStrict(packet: BitchatPacket, peerID: String): Boolean {
                checkedPeers += peerID
                return peerID == peerAId && allowPeerASig && packet.signature?.size == 64
            }
            override fun getPeerInfo(peerID: String): PeerInfo? = peers[peerID]
        }
        val service = NearbyFeedService(
            hostProvider = { host },
            onAcceptedEvent = { ev -> accepted += ev; true },
            clock = { nowMs }
        )
        val ev = NostrEvent.createTextNote(
            content = "Relayed over LAN hop",
            publicKeyHex = alicePub,
            privateKeyHex = alicePriv,
            createdAt = (nowMs / 1000L - 20L).toInt()
        )
        // Packet originated from peerAId, forwarded over peerBId's verified LAN link.
        assertTrue(service.handlePacket(makePacket(ev, senderPeerId = peerAId), fromPeerID = peerBId))
        assertEquals(listOf(peerAId), checkedPeers)
        assertEquals(listOf(ev.id), accepted.map { it.id })

        // Forged/invalid origin signature must be rejected even if forwarding peerBId is valid.
        host.allowPeerASig = false
        val ev2 = NostrEvent.createTextNote(
            content = "Tampered relay attempt",
            publicKeyHex = alicePub,
            privateKeyHex = alicePriv,
            createdAt = (nowMs / 1000L - 10L).toInt()
        )
        assertFalse(service.handlePacket(makePacket(ev2, senderPeerId = peerAId), fromPeerID = peerBId))
        assertEquals(1, accepted.size)
    }

    @Test
    fun attachRegistersAccountBindingVerifierWhenPreviouslyCleared() {
        val (alicePriv, alicePub) = NostrCrypto.generateKeyPair()
        val noisePub = ByteArray(32) { 0x11 }
        val signPub = ByteArray(32) { 0x22 }
        val proof = AccountBinding.create(peerAId, noisePub, signPub, alicePriv)
        assertNotNull(proof)

        LocalAccountBinding.verifier = null
        val host = FakeNearbyMeshHost(myPeerID = myPeerId)
        NearbyFeedService.attach(context, host)
        try {
            val verifier = LocalAccountBinding.verifier
            assertNotNull("attach must install LocalAccountBinding.verifier", verifier)
            val verifiedPub = verifier!!.invoke(
                peerAId,
                noisePub,
                signPub,
                proof!!.nostrPubkeyBytes,
                proof.schnorrProofBytes
            )
            assertEquals(alicePub, verifiedPub)
        } finally {
            NearbyFeedService.detach(host)
        }
    }

    @Test
    fun onVerifiedDirectPeerRetriesOnceAfterHandshakeWithoutSpamming() {
        val (mePriv, mePub) = NostrCrypto.generateKeyPair()
        val (_, bobPub) = NostrCrypto.generateKeyPair()
        val host = FakeNearbyMeshHost(
            myPeerID = myPeerId,
            peers = linkedMapOf(peerBId to peerInfo(peerBId, bobPub, "Bob"))
        )
        val service = NearbyFeedService(
            hostProvider = { host },
            onAcceptedEvent = { true },
            clock = { nowMs }
        )
        val ev = NostrEvent.createTextNote("Catch-up note", mePub, mePriv, createdAt = (nowMs / 1000L).toInt())
        assertTrue(service.broadcastEvent(ev))

        // First announce-settled catch-up sends once; repeated announce does not resend.
        service.onVerifiedDirectPeer(peerBId, afterHandshake = false)
        assertEquals(1, host.directed.size)
        service.onVerifiedDirectPeer(peerBId, afterHandshake = false)
        assertEquals(1, host.directed.size)

        // Post-handshake retry sends once (recovering if first raced before peer had our ANNOUNCE),
        // then neither handshake nor announce resends again.
        service.onVerifiedDirectPeer(peerBId, afterHandshake = true)
        assertEquals(2, host.directed.size)
        service.onVerifiedDirectPeer(peerBId, afterHandshake = true)
        assertEquals(2, host.directed.size)
        service.onVerifiedDirectPeer(peerBId, afterHandshake = false)
        assertEquals(2, host.directed.size)
    }

    @Test
    fun nearbyPostsSurviveOnlineCacheChurnAndCapNoisyBoundPeerPerAuthor() {
        val (alicePriv, alicePub) = NostrCrypto.generateKeyPair()
        val (bobPriv, bobPub) = NostrCrypto.generateKeyPair()
        val (_, onlinePub) = NostrCrypto.generateKeyPair()
        val baseSec = (nowMs / 1000L - 3600L).toInt()

        // 1. Ingest a verified nearby post from Alice.
        val aliceEv = NostrEvent.createTextNote("Alice nearby note", alicePub, alicePriv, createdAt = baseSec)
        assertTrue(FeedNetwork.ingestNearbyPost(context, aliceEv, heardAtMs = nowMs))

        // 2. Churn >400 newer online posts through putPost: Alice's nearby post must NOT be evicted.
        val onlineIds = ArrayList<String>(410)
        for (i in 1..410) {
            val id = "%064x".format(i)
            val created = baseSec + 100 + i
            val ev = NostrEvent(
                id = id,
                pubkey = onlinePub,
                createdAt = created,
                kind = NostrKind.TEXT_NOTE,
                tags = emptyList(),
                content = "Online relay note $i",
                sig = "aa".repeat(64)
            )
            db.putPost(FeedPost(id, onlinePub, created, ev.content), ev)
            onlineIds += id
        }
        assertNotNull("Active nearby post must survive >400 online posts", db.getPost(aliceEv.id))
        assertTrue(db.getNearbyPosts(nowMs = nowMs).any { it.id == aliceEv.id })

        // 3. Noisy unfollowed bound peer Bob sends 8 newer nearby posts -> capped at 5 per author,
        // Alice's nearby post stays intact, and Bob's over-cap posts do not evict online cached posts.
        val bobEvents = (1..8).map { i ->
            NostrEvent.createTextNote(
                content = "Bob burst $i",
                publicKeyHex = bobPub,
                privateKeyHex = bobPriv,
                createdAt = baseSec + 600 + i
            )
        }
        for (ev in bobEvents) {
            assertTrue(FeedNetwork.ingestNearbyPost(context, ev, heardAtMs = nowMs))
        }

        val inMemoryBob = FeedNetwork.nearbyPosts.value.filter { it.pubkey == bobPub }
        val inDbBob = db.getNearbyPosts(nowMs = nowMs).filter { it.pubkey == bobPub }
        assertEquals(5, inMemoryBob.size)
        assertEquals(5, inDbBob.size)
        assertEquals(bobEvents.takeLast(5).map { it.id }.reversed(), inDbBob.map { it.id })
        assertTrue(db.getNearbyPosts(nowMs = nowMs).any { it.id == aliceEv.id })
        // The 400 newest online posts must still be present (oldest 10 of 410 pruned by 400 cap, none by Bob).
        assertNotNull(db.getPost(onlineIds[10]))
        assertNotNull(db.getPost(onlineIds.last()))
    }

    @Test
    fun rateLimitPeerTrackerRemainsBoundedUnderBurstOfDistinctPeers() {
        val peers = LinkedHashMap<String, PeerInfo>()
        val events = ArrayList<Pair<String, NostrEvent>>(270)
        val createdAt = (nowMs / 1000L - 5L).toInt()
        for (i in 1..270) {
            val pid = "%016x".format(0x4000L + i)
            val pub = "%064x".format(0x5000L + i)
            val id = "%064x".format(0x6000L + i)
            peers[pid] = peerInfo(pid, pub, "Peer$i")
            events += pid to NostrEvent(
                id = id,
                pubkey = pub,
                createdAt = createdAt,
                kind = NostrKind.TEXT_NOTE,
                tags = emptyList(),
                content = "Note $i",
                sig = "ab".repeat(64)
            )
        }
        val host = FakeNearbyMeshHost(myPeerID = myPeerId, peers = peers)
        val service = NearbyFeedService(
            hostProvider = { host },
            onAcceptedEvent = { true },
            clock = { nowMs },
            eventVerifier = { true }
        )
        for ((pid, ev) in events) {
            assertTrue(service.handlePacket(makePacket(ev, senderPeerId = pid), pid))
        }
        assertTrue(
            "verifyTimesByPeer must remain bounded to <= 256 active peers",
            service.trackedRateLimitPeerCountForTest() <= 256
        )
    }

    @Test
    fun validSignedKind1NearbyRepliesAcceptedStoredHydratedAndIsolatedFromHomeFollowing() {
        val (alicePriv, alicePub) = NostrCrypto.generateKeyPair()
        val (bobPriv, bobPub) = NostrCrypto.generateKeyPair()
        val host = FakeNearbyMeshHost(
            myPeerID = myPeerId,
            peers = linkedMapOf(
                peerAId to peerInfo(peerAId, alicePub, "Alice"),
                peerBId to peerInfo(peerBId, bobPub, "Bob")
            )
        )
        val service = NearbyFeedService(
            hostProvider = { host },
            onAcceptedEvent = { ev -> FeedNetwork.ingestNearbyPost(context, ev, heardAtMs = nowMs) },
            clock = { nowMs }
        )

        val baseSec = (nowMs / 1000L - 120L).toInt()
        val rootEv = NostrEvent.createTextNote("Camp water status", alicePub, alicePriv, createdAt = baseSec)
        assertTrue(service.handlePacket(makePacket(rootEv, senderPeerId = peerAId), peerAId))

        // Direct reply to root + nested reply referencing root and direct reply.
        val directReply = NostrEvent.createReply(
            content = "Filter is working great",
            rootId = rootEv.id,
            replyToId = rootEv.id,
            replyToPubkey = alicePub,
            publicKeyHex = bobPub,
            privateKeyHex = bobPriv,
            createdAt = baseSec + 30
        )
        val nestedReply = NostrEvent.createReply(
            content = "Bringing two more jugs",
            rootId = rootEv.id,
            replyToId = directReply.id,
            replyToPubkey = bobPub,
            publicKeyHex = alicePub,
            privateKeyHex = alicePriv,
            createdAt = baseSec + 60
        )

        // Both broadcast and receive paths accept valid signed NIP-10 replies.
        assertTrue(service.broadcastEvent(directReply))
        assertTrue(service.handlePacket(makePacket(directReply, senderPeerId = peerBId), peerBId))
        assertTrue(service.handlePacket(makePacket(nestedReply, senderPeerId = peerAId), peerAId))

        // Stored in FeedDatabase with reply metadata and exposed in nearbyReplies.
        assertEquals(listOf(directReply.id, nestedReply.id), db.getNearbyReplies(rootEv.id, nowMs = nowMs).map { it.id })
        assertEquals(listOf(directReply.id, nestedReply.id), FeedNetwork.nearbyReplies.value.map { it.id })
        val storedNested = db.getPost(nestedReply.id)
        assertNotNull(storedNested)
        assertEquals(directReply.id, storedNested!!.replyToId)
        assertEquals(rootEv.id, storedNested.rootId)
        assertEquals(bobPub, storedNested.replyToPubkey)

        // Nearby replies MUST NEVER enter Home Following (nearbyPosts, getNearbyPosts, getCachedPosts, posts, HomeFeedMerge).
        assertEquals(listOf(rootEv.id), FeedNetwork.nearbyPosts.value.map { it.id })
        assertEquals(listOf(rootEv.id), db.getNearbyPosts(nowMs = nowMs).map { it.id })
        assertEquals(listOf(rootEv.id), db.getCachedPosts().map { it.id })
        val mergedHome = HomeFeedMerge.mergeFollowing(
            nostrPosts = FeedNetwork.posts.value,
            boardItems = emptyList(),
            me = null,
            nearbyNostrPosts = FeedNetwork.nearbyPosts.value
        )
        assertEquals(listOf(rootEv.id), mergedHome.map { it.id })

        // Hydrates cleanly from SQLite and expires after 7 days.
        FeedNetwork.hydrateNearbyFromDb(context, nowMs = nowMs)
        assertEquals(listOf(directReply.id, nestedReply.id), FeedNetwork.nearbyReplies.value.map { it.id })
        FeedNetwork.hydrateNearbyFromDb(context, nowMs = nowMs + BoardWire.MAX_LIFETIME_MS + 1_000L)
        assertTrue(FeedNetwork.nearbyReplies.value.isEmpty())

        // Re-ingest and verify panic wipe clears nearbyReplies.
        assertTrue(FeedNetwork.ingestNearbyPost(context, directReply, heardAtMs = nowMs))
        assertEquals(1, FeedNetwork.nearbyReplies.value.size)
        FeedNetwork.wipe(context)
        assertTrue(FeedNetwork.nearbyReplies.value.isEmpty())
    }

    @Test
    fun nearbyRepliesDoNotEvictRootNearbyPostsAndRespectPerAuthorCap() {
        val (alicePriv, alicePub) = NostrCrypto.generateKeyPair()
        val (bobPriv, bobPub) = NostrCrypto.generateKeyPair()
        val baseSec = (nowMs / 1000L - 3600L).toInt()

        val root1 = NostrEvent.createTextNote("Root post 1", alicePub, alicePriv, createdAt = baseSec)
        val root2 = NostrEvent.createTextNote("Root post 2", alicePub, alicePriv, createdAt = baseSec + 10)
        assertTrue(FeedNetwork.ingestNearbyPost(context, root1, heardAtMs = nowMs))
        assertTrue(FeedNetwork.ingestNearbyPost(context, root2, heardAtMs = nowMs))

        // Noisy peer Bob sends 20 replies -> capped at 15 per author, never evicting Alice's root posts.
        val bobReplies = (1..20).map { i ->
            NostrEvent.createReply(
                content = "Bob reply $i",
                rootId = root1.id,
                replyToId = root1.id,
                replyToPubkey = alicePub,
                publicKeyHex = bobPub,
                privateKeyHex = bobPriv,
                createdAt = baseSec + 100 + i
            )
        }
        for (ev in bobReplies) {
            assertTrue(FeedNetwork.ingestNearbyPost(context, ev, heardAtMs = nowMs))
        }

        val dbBobReplies = db.getNearbyReplies(root1.id, nowMs = nowMs)
        assertEquals(15, dbBobReplies.size)
        assertEquals(15, FeedNetwork.nearbyReplies.value.size)
        assertEquals(bobReplies.takeLast(15).map { it.id }, dbBobReplies.map { it.id })

        // Root nearby posts remain completely intact.
        assertEquals(setOf(root1.id, root2.id), db.getNearbyPosts(nowMs = nowMs).map { it.id }.toSet())
        assertEquals(setOf(root1.id, root2.id), FeedNetwork.nearbyPosts.value.map { it.id }.toSet())
    }

    @Test
    fun threadReplyMergeDedupesNearbyAndRelayRepliesAndSortsChronologically() {
        val rootId = "1".repeat(64)
        val otherRootId = "2".repeat(64)
        val rRelayOnly = FeedPost("a".repeat(64), "p".repeat(64), 100, "From relay", replyToId = rootId, rootId = rootId)
        val rShared = FeedPost("b".repeat(64), "p".repeat(64), 200, "From both", replyToId = rootId, rootId = rootId)
        val rNearbyOnly = FeedPost("c".repeat(64), "q".repeat(64), 150, "From mesh", replyToId = rootId, rootId = rootId)
        val rOtherThread = FeedPost("d".repeat(64), "q".repeat(64), 175, "Wrong thread", replyToId = otherRootId, rootId = otherRootId)

        val merged = ThreadReplyMerge.merge(
            threadRootId = rootId,
            openedPostId = rootId,
            relayReplies = listOf(rShared, rRelayOnly),
            nearbyReplies = listOf(rShared, rNearbyOnly, rOtherThread)
        )
        assertEquals(listOf(rRelayOnly.id, rNearbyOnly.id, rShared.id), merged.map { it.post.id })
        assertFalse(merged[0].isNearby)
        assertTrue(merged[1].isNearby)
        assertTrue(merged[2].isNearby)
    }

    @Test
    fun composeLogicKeepsBoardRootOnlyWhileAllowingOfflineNearbyReplies() {
        val (priv, pub) = NostrCrypto.generateKeyPair()
        // Root post offline + nearby -> allowed on BOTH 0x23 board and 0xB8 nearby feed.
        assertTrue(ComposeLogic.shouldAlsoPostToBoard(online = false, nearbyOn = true, hasPhotos = false, isReply = false, text = "Hello", ownPublicKeyHex = pub))
        assertTrue(ComposeLogic.shouldAlsoBroadcastNearby(online = false, nearbyOn = true, hasPhotos = false, text = "Hello", ownPublicKeyHex = pub))

        // Reply offline + nearby -> NEVER allowed on 0x23 board, ALLOWED on 0xB8 nearby feed.
        assertFalse(ComposeLogic.shouldAlsoPostToBoard(online = false, nearbyOn = true, hasPhotos = false, isReply = true, text = "Reply", ownPublicKeyHex = pub))
        assertTrue(ComposeLogic.shouldAlsoBroadcastNearby(online = false, nearbyOn = true, hasPhotos = false, text = "Reply", ownPublicKeyHex = pub))

        // Online + nearby mirrors text posts/replies over 0xB8 (but never 0x23 board) so nearby offline peers see them in real time.
        assertFalse(ComposeLogic.shouldAlsoPostToBoard(online = true, nearbyOn = true, hasPhotos = false, isReply = false, text = "Hello", ownPublicKeyHex = pub))
        assertTrue(ComposeLogic.shouldAlsoBroadcastNearby(online = true, nearbyOn = true, hasPhotos = false, text = "Reply", ownPublicKeyHex = pub))

        // Guard rails: nearbyOff, photos, oversize, secret key all rejected.
        assertFalse(ComposeLogic.shouldAlsoBroadcastNearby(online = false, nearbyOn = false, hasPhotos = false, text = "Reply", ownPublicKeyHex = pub))
        assertFalse(ComposeLogic.shouldAlsoBroadcastNearby(online = false, nearbyOn = true, hasPhotos = true, text = "Reply", ownPublicKeyHex = pub))
        assertFalse(ComposeLogic.shouldAlsoBroadcastNearby(online = false, nearbyOn = true, hasPhotos = false, text = "x".repeat(NearbyFeedService.MAX_CONTENT_BYTES + 1), ownPublicKeyHex = pub))
        assertFalse(ComposeLogic.shouldAlsoBroadcastNearby(online = false, nearbyOn = true, hasPhotos = false, text = FeedKeys.nsecOf(priv), ownPublicKeyHex = pub))
    }
}
