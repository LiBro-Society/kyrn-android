package com.bitchat.android.feed

import android.os.Build
import com.bitchat.android.board.BoardItem
import com.bitchat.android.board.BoardMeshHost
import com.bitchat.android.board.BoardService
import com.bitchat.android.board.BoardSource
import com.bitchat.android.board.BoardStore
import com.bitchat.android.board.BoardWire
import com.bitchat.android.board.DAY_MS
import com.bitchat.android.board.IngestResult
import com.bitchat.android.board.TestAuthor
import com.bitchat.android.board.boardPacket
import com.bitchat.android.board.peerIdBytes
import com.bitchat.android.feed.ui.PostMapping
import com.bitchat.android.mesh.PeerInfo
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.SpecialRecipients
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
class HomeFeedMergeTest {

    private val me = "a".repeat(64)
    private val alice = "b".repeat(64)
    private val bob = "c".repeat(64)
    private val t0Sec = 1_800_000_000L

    private val stores = mutableListOf<BoardStore>()
    private val services = mutableListOf<BoardService>()

    @After
    fun tearDown() {
        services.forEach { it.stop() }
        services.clear()
        stores.forEach { it.close() }
        stores.clear()
    }

    private fun nostrPost(
        id: String,
        pubkey: String,
        createdAtSec: Long,
        text: String
    ) = FeedPost(
        id = id,
        pubkey = pubkey,
        createdAt = createdAtSec.toInt(),
        text = text
    )

    private fun boardItem(
        id: String,
        timeSec: Long,
        text: String,
        accountKey: String? = null,
        senderPeer: String? = "1122334455667788",
        nickname: String = "peer",
        isOwn: Boolean = false,
        source: BoardSource = BoardSource.BOARD
    ) = BoardItem(
        id = id,
        source = source,
        senderPeer = senderPeer,
        accountKey = accountKey,
        nickname = nickname,
        text = text,
        timeMs = timeSec * 1000L,
        isOwn = isOwn
    )

    private class FakeBoardHost(
        private val author: TestAuthor,
        override val myPeerID: String = "1111111111111111",
        var peers: List<PeerInfo> = emptyList()
    ) : BoardMeshHost {
        override fun signingPublicKey(): ByteArray = author.publicKey
        override fun signData(data: ByteArray): ByteArray = author.sign(data)
        override fun signPacket(packet: BitchatPacket): BitchatPacket = packet
        override fun broadcastPacket(packet: BitchatPacket) = Unit
        override fun sendPacketDirected(packet: BitchatPacket, toPeerID: String): Boolean = true
        override fun sendPublicMessage(text: String) = Unit
        override fun verifiedPeers(): List<PeerInfo> = peers
        override fun myNickname(): String = "anon1234"
    }

    @Test
    fun mergesNostrAndNearbyPostsChronologicallyNewestFirst() {
        val nostr = listOf(
            nostrPost("n1", alice, t0Sec - 300, "older nostr"),
            nostrPost("n2", alice, t0Sec - 60, "newer nostr")
        )
        val board = listOf(
            boardItem("b:1", t0Sec - 180, "middle nearby", accountKey = bob),
            boardItem("b:2", t0Sec - 10, "newest nearby", accountKey = null, senderPeer = "peer1", nickname = "Sam")
        )

        val merged = HomeFeedMerge.mergeFollowing(nostr, board, me)

        assertEquals(listOf("b:2", "n2", "b:1", "n1"), merged.map { it.id })
        assertTrue(merged[0] is HomeFeedItem.Nearby && merged[0].isNearby)
        assertTrue(merged[1] is HomeFeedItem.Nostr && !merged[1].isNearby)
        assertTrue(merged[2] is HomeFeedItem.Nearby && merged[2].isNearby)
        assertTrue(merged[3] is HomeFeedItem.Nostr && !merged[3].isNearby)
    }

    @Test
    fun dedupsSameAuthorAndTrimmedTextWithinTenMinutes() {
        val nostr = listOf(
            nostrPost("n_alice", alice, t0Sec, "  Generator running until 9  "),
            nostrPost("n_me", me, t0Sec - 100, "Road closed on Main St")
        )
        val board = listOf(
            // Exact 600s boundary + uppercase account key + different outer whitespace
            boardItem("b:alice", t0Sec + 600, "Generator running until 9", accountKey = alice.uppercase()),
            // Own board item without accountKey matches via isOwn + me
            boardItem("b:mine", t0Sec - 400, "  Road closed on Main St ", accountKey = null, isOwn = true)
        )

        val merged = HomeFeedMerge.mergeFollowing(nostr, board, me)

        assertEquals(2, merged.size)
        assertEquals(listOf("n_alice", "n_me"), merged.map { it.id })
        assertTrue(merged.all { it is HomeFeedItem.Nostr && it.isNearby })
    }

    @Test
    fun doesNotDedupDifferentAuthorDifferentTextUnboundPeerOrBeyondTenMinutes() {
        val nostr = listOf(
            nostrPost("n1", alice, t0Sec, "Same text"),
            nostrPost("n2", alice, t0Sec - 2000, "Old text")
        )
        val board = listOf(
            // Different author, same text, same time
            boardItem("b:other_author", t0Sec, "Same text", accountKey = bob),
            // Unbound mesh peer, same text, same time (must never collapse onto Alice)
            boardItem("b:unbound", t0Sec, "Same text", accountKey = null, senderPeer = "peer_x", nickname = "Alice"),
            // Same author, different text, same time
            boardItem("b:diff_text", t0Sec, "Different text", accountKey = alice),
            // Same author, same text, 601 seconds apart (outside ±10 min window)
            boardItem("b:too_far", t0Sec - 2000 + 601, "Old text", accountKey = alice)
        )

        val merged = HomeFeedMerge.mergeFollowing(nostr, board, me)

        assertEquals(6, merged.size)
        val nostrItems = merged.filterIsInstance<HomeFeedItem.Nostr>()
        assertEquals(2, nostrItems.size)
        assertTrue(nostrItems.none { it.isNearby })
        assertEquals(4, merged.filterIsInstance<HomeFeedItem.Nearby>().size)
    }

    @Test
    fun capsNearbyPostsAtThreePerAuthorKeepingNewest() {
        // 5 posts from one account-bound peer, 5 from one mesh-only peer, 5 from one relayed nickname-only author
        val board = buildList {
            for (i in 1..5) {
                add(boardItem("b:acct_$i", t0Sec + i * 10L, "acct post $i", accountKey = bob))
                add(boardItem("b:peer_$i", t0Sec + i * 10L, "peer post $i", accountKey = null, senderPeer = "p_spam", nickname = "PeerSpam"))
                add(boardItem("b:nick_$i", t0Sec + i * 10L, "nick post $i", accountKey = null, senderPeer = null, nickname = "RelaySpam"))
            }
        }

        val merged = HomeFeedMerge.mergeFollowing(emptyList(), board, me)

        assertEquals(9, merged.size)
        assertEquals(
            listOf("b:acct_5", "b:acct_4", "b:acct_3"),
            merged.filter { it.id.startsWith("b:acct_") }.map { it.id }
        )
        assertEquals(
            listOf("b:peer_5", "b:peer_4", "b:peer_3"),
            merged.filter { it.id.startsWith("b:peer_") }.map { it.id }
        )
        assertEquals(
            listOf("b:nick_5", "b:nick_4", "b:nick_3"),
            merged.filter { it.id.startsWith("b:nick_") }.map { it.id }
        )
    }

    @Test
    fun perAuthorCapCountsDedupedNearbyPostWithoutDroppingNostrPosts() {
        val nostr = listOf(nostrPost("n_bob", bob, t0Sec + 50, "bob synced"))
        val board = listOf(
            boardItem("b:bob_sync", t0Sec + 50, "bob synced", accountKey = bob),
            boardItem("b:bob_4", t0Sec + 400, "bob 4", accountKey = bob),
            boardItem("b:bob_3", t0Sec + 300, "bob 3", accountKey = bob),
            boardItem("b:bob_2", t0Sec + 200, "bob 2", accountKey = bob),
            boardItem("b:bob_1", t0Sec + 100, "bob 1", accountKey = bob)
        )

        val merged = HomeFeedMerge.mergeFollowing(nostr, board, me)

        // 1 deduped Nostr post + 2 newest nearby-only posts = 3 nearby posts total for bob
        assertEquals(3, merged.size)
        assertEquals(listOf("b:bob_4", "b:bob_3", "n_bob"), merged.map { it.id })
        assertTrue(merged.all { it.isNearby })
    }

    @Test
    fun capsTotalNearbyPostsAtTwentyWhilePreservingAllNostrPosts() {
        val nostr = (1..5).map { i ->
            nostrPost("n_$i", alice, t0Sec + i * 100L, "nostr $i")
        }
        val crowd = (1..25).map { i ->
            boardItem(
                id = "b:crowd_${i.toString().padStart(2, '0')}",
                timeSec = t0Sec + i * 10L,
                text = "crowd post $i",
                accountKey = null,
                senderPeer = "peer_${i.toString().padStart(2, '0')}",
                nickname = "User$i"
            )
        }

        val merged = HomeFeedMerge.mergeFollowing(nostr, crowd, me)

        assertEquals(5, merged.filterIsInstance<HomeFeedItem.Nostr>().size)
        val nearby = merged.filterIsInstance<HomeFeedItem.Nearby>()
        assertEquals(HomeFeedMerge.MAX_NEARBY_TOTAL, nearby.size)
        // Newest 20 (crowd_25 down to crowd_06) are kept; oldest 5 (crowd_01..crowd_05) are dropped
        assertEquals("b:crowd_25", nearby.first().id)
        assertEquals("b:crowd_06", nearby.last().id)
        assertFalse(nearby.any { it.id == "b:crowd_05" })
    }

    @Test
    fun capsBusyCrowdWithManyAuthorsAndMultiplePostsPerAuthor() {
        // 10 authors * 5 posts each = 50 items; per-author cap = 3 -> 30 candidates -> total cap = 20
        val board = buildList {
            for (author in 1..10) {
                for (postNum in 1..5) {
                    add(
                        boardItem(
                            id = "b:a${author}_p$postNum",
                            timeSec = t0Sec + (postNum * 100L) + author,
                            text = "author $author post $postNum",
                            accountKey = null,
                            senderPeer = "peer_$author",
                            nickname = "Author$author"
                        )
                    )
                }
            }
        }

        val merged = HomeFeedMerge.mergeFollowing(emptyList(), board, me)
        val nearby = merged.filterIsInstance<HomeFeedItem.Nearby>()

        assertEquals(HomeFeedMerge.MAX_NEARBY_TOTAL, nearby.size)
        val countsByPeer = nearby.groupingBy { it.item.senderPeer }.eachCount()
        assertTrue(countsByPeer.values.all { it <= HomeFeedMerge.MAX_NEARBY_PER_AUTHOR })
    }

    @Test
    fun expiryAndTombstoneRemoveNearbyItemsFromMergedFeed() {
        var nowMs = t0Sec * 1000L
        val meAuthor = TestAuthor(1)
        val remoteAuthor = TestAuthor(2)
        val remotePeer = "2222222222222222"
        val host = FakeBoardHost(
            author = meAuthor,
            peers = listOf(remoteAuthor.peerInfo(remotePeer, nickname = "Remote", account = bob))
        )
        val store = BoardStore.openNamedForTests(RuntimeEnvironment.getApplication(), null).also { stores += it }
        val service = BoardService(
            store = store,
            hostProvider = { host },
            scope = CoroutineScope(Dispatchers.Unconfined),
            clock = { nowMs },
            random = SecureRandom(),
            replyPacingMs = 0
        ).also { services += it }
        service.start()

        // 1. Own post -> appears in merge, then deleting via tombstone removes it
        assertTrue(service.post("Corner shop has water"))
        val ownId = service.items.value.single().id
        val nostr = listOf(nostrPost("n1", alice, t0Sec - 10, "normal nostr post"))
        val beforeDelete = HomeFeedMerge.mergeFollowing(nostr, service.items.value, me)
        assertTrue(beforeDelete.any { it.id == ownId })

        assertTrue(service.deletePost(ownId))
        val afterDelete = HomeFeedMerge.mergeFollowing(nostr, service.items.value, me)
        assertFalse(afterDelete.any { it.id == ownId })
        val prunedAfterDelete = HomeFeedMerge.pruneRemovedNearby(beforeDelete, service.items.value)
        assertEquals(listOf("n1"), prunedAfterDelete.map { it.id })

        // 2. Remote 0x23 board post -> appears in merge, then disappears after 7-day expiry sweep
        val remotePost = remoteAuthor.post("Water station open", nowMs, n = 1, nickname = "Remote")
        assertTrue(service.handleBoardPacket(boardPacket(remotePost.encode(), remotePeer, nowMs), remotePeer))
        val remoteId = service.items.value.single().id
        val beforeExpiry = HomeFeedMerge.mergeFollowing(nostr, service.items.value, me)
        assertTrue(beforeExpiry.any { it.id == remoteId })

        nowMs += BoardWire.MAX_LIFETIME_MS + 1_000L
        store.sweep(nowMs)

        assertTrue(service.items.value.isEmpty())
        val afterExpiry = HomeFeedMerge.mergeFollowing(nostr, service.items.value, me)
        assertFalse(afterExpiry.any { it.id == remoteId })
        val prunedAfterExpiry = HomeFeedMerge.pruneRemovedNearby(beforeExpiry, service.items.value)
        assertEquals(listOf("n1"), prunedAfterExpiry.map { it.id })
    }

    @Test
    fun privateAndDirectedDmPacketsNeverEnterBoardOrHomeFeed() {
        val nowMs = t0Sec * 1000L
        val meAuthor = TestAuthor(10)
        val peerAuthor = TestAuthor(20)
        val bobPeer = "b0b0b0b0b0b0b0b0"
        val myPeer = "1111111111111111"
        val bobInfo = peerAuthor.peerInfo(bobPeer, nickname = "Bob", account = bob)
        val host = FakeBoardHost(author = meAuthor, myPeerID = myPeer, peers = listOf(bobInfo))
        val store = BoardStore.openNamedForTests(RuntimeEnvironment.getApplication(), null).also { stores += it }
        val service = BoardService(
            store = store,
            hostProvider = { host },
            scope = CoroutineScope(Dispatchers.Unconfined),
            clock = { nowMs },
            random = SecureRandom(),
            replyPacingMs = 0
        ).also { services += it }
        service.start()

        // Directed private DM packet (non-broadcast recipientID)
        val directedDm = BitchatPacket(
            version = 1u,
            type = MessageType.MESSAGE.value,
            senderID = peerIdBytes(bobPeer),
            recipientID = peerIdBytes(myPeer),
            timestamp = nowMs.toULong(),
            payload = "private direct message".toByteArray(Charsets.UTF_8),
            signature = null,
            ttl = 7u
        )
        // Noise-encrypted DM packet
        val noiseDm = BitchatPacket(
            version = 1u,
            type = MessageType.NOISE_ENCRYPTED.value,
            senderID = peerIdBytes(bobPeer),
            recipientID = SpecialRecipients.BROADCAST,
            timestamp = nowMs.toULong(),
            payload = "private noise dm".toByteArray(Charsets.UTF_8),
            signature = null,
            ttl = 7u
        )
        // Nostr carrier (could wrap a NIP-17 DM)
        val nostrCarrier = BitchatPacket(
            version = 1u,
            type = MessageType.NOSTR_CARRIER.value,
            senderID = peerIdBytes(bobPeer),
            recipientID = SpecialRecipients.BROADCAST,
            timestamp = nowMs.toULong(),
            payload = "private nostr carrier".toByteArray(Charsets.UTF_8),
            signature = null,
            ttl = 7u
        )
        // File transfer packet
        val filePacket = BitchatPacket(
            version = 1u,
            type = MessageType.FILE_TRANSFER.value,
            senderID = peerIdBytes(bobPeer),
            recipientID = SpecialRecipients.BROADCAST,
            timestamp = nowMs.toULong(),
            payload = "private file".toByteArray(Charsets.UTF_8),
            signature = null,
            ttl = 7u
        )

        assertEquals(IngestResult.REJECTED, service.onPublicMessage(directedDm, bobInfo))
        assertEquals(IngestResult.REJECTED, service.onPublicMessage(noiseDm, bobInfo))
        assertEquals(IngestResult.REJECTED, service.onPublicMessage(nostrCarrier, bobInfo))
        assertEquals(IngestResult.REJECTED, service.onPublicMessage(filePacket, bobInfo))
        assertFalse(service.handleBoardPacket(directedDm, bobPeer))

        assertTrue(service.items.value.isEmpty())
        assertTrue(HomeFeedMerge.mergeFollowing(emptyList(), service.items.value, me).isEmpty())

        // A genuine public broadcast message still enters normally; no DM text leaks alongside it
        val publicMsg = BitchatPacket(
            version = 1u,
            type = MessageType.MESSAGE.value,
            senderID = peerIdBytes(bobPeer),
            recipientID = SpecialRecipients.BROADCAST,
            timestamp = (nowMs + 1_000L).toULong(),
            payload = "Public market update".toByteArray(Charsets.UTF_8),
            signature = null,
            ttl = 7u
        )
        assertEquals(IngestResult.ACCEPTED, service.onPublicMessage(publicMsg, bobInfo))

        val merged = HomeFeedMerge.mergeFollowing(emptyList(), service.items.value, me)
        assertEquals(1, merged.size)
        val only = merged.single() as HomeFeedItem.Nearby
        assertEquals("Public market update", only.item.text)
    }

    @Test
    fun ownBoardPostResolvesOwnProfileAndNeverShowsAnonName() {
        val ownProfile = ProfileMetadata.parse("""{"name":"maya","display_name":"Maya Okafor","picture":"https://cdn.example/maya.jpg"}""")
        val bobProfile = ProfileMetadata.parse("""{"name":"bob","display_name":"Bob Kato"}""")
        val profiles = mapOf(me to ownProfile!!, bob to bobProfile!!)

        val ownItem = boardItem(
            id = "b:own1",
            timeSec = t0Sec - 120,
            text = "Power back on here",
            accountKey = me,
            nickname = "anon42ef",
            isOwn = true,
            source = BoardSource.BOARD
        )

        // 1. Own profile json wins
        val uiFromOwn = PostMapping.nearbyToUi(ownItem, emptyMap(), ownProfile, me, t0Sec)
        assertEquals("Maya Okafor", uiFromOwn.name)
        assertEquals("@maya", uiFromOwn.handle)
        assertEquals("https://cdn.example/maya.jpg", uiFromOwn.avatarUrl)
        assertTrue(uiFromOwn.isNearby)
        assertTrue(uiFromOwn.isNearbyOnly)
        assertTrue(uiFromOwn.canOpenAuthor)
        assertTrue(uiFromOwn.canDeleteNearby)

        // 2. Falls back to profiles[me] when ownProfile is null
        val uiFromMap = PostMapping.nearbyToUi(ownItem, profiles, null, me, t0Sec)
        assertEquals("Maya Okafor", uiFromMap.name)

        // 3. When no profile exists yet, never falls back to anonXXXX — uses shortNpub instead
        val uiNoProfile = PostMapping.nearbyToUi(ownItem, emptyMap(), null, me, t0Sec)
        assertEquals(FeedKeys.shortNpub(me), uiNoProfile.name)
        assertFalse(uiNoProfile.name.startsWith("anon", ignoreCase = true))

        // 4. Verified bound peer resolves profile and opens author profile, not deletable
        val bobItem = boardItem(
            id = "b:bob1",
            timeSec = t0Sec - 60,
            text = "Hello from Bob",
            accountKey = bob,
            nickname = "anon9999",
            isOwn = false
        )
        val uiBob = PostMapping.nearbyToUi(bobItem, profiles, ownProfile, me, t0Sec)
        assertEquals("Bob Kato", uiBob.name)
        assertEquals("@bob", uiBob.handle)
        assertTrue(uiBob.canOpenAuthor)
        assertFalse(uiBob.canDeleteNearby)

        // 5. Mesh-only peer shows nickname and disables profile/delete actions
        val meshOnly = boardItem(
            id = "p:mesh1",
            timeSec = t0Sec - 30,
            text = "Anyone nearby?",
            accountKey = null,
            senderPeer = "deadbeef12345678",
            nickname = "walkie",
            isOwn = false,
            source = BoardSource.PUBLIC_MESH
        )
        val uiMesh = PostMapping.nearbyToUi(meshOnly, profiles, ownProfile, me, t0Sec)
        assertEquals("walkie", uiMesh.name)
        assertEquals("", uiMesh.handle)
        assertTrue(uiMesh.isNearby)
        assertTrue(uiMesh.isNearbyOnly)
        assertFalse(uiMesh.canOpenAuthor)
        assertFalse(uiMesh.canDeleteNearby)
    }

    @Test
    fun appendOlderNostrUpgradesMatchingNearbyAndNewCountTracksNewerItems() {
        val existingNostr = nostrPost("n_new", alice, t0Sec, "new nostr")
        val existingNearby = boardItem("b:old", t0Sec - 500, "older post", accountKey = bob)
        val shown = listOf(
            HomeFeedItem.Nostr(existingNostr, isNearby = false),
            HomeFeedItem.Nearby(existingNearby)
        )

        val olderMatching = nostrPost("n_old_match", bob, t0Sec - 490, "older post")
        val olderSeparate = nostrPost("n_older", alice, t0Sec - 900, "way older")
        val appended = HomeFeedMerge.appendOlderNostr(shown, listOf(existingNostr, olderMatching, olderSeparate), me)

        assertEquals(listOf("n_new", "n_old_match", "n_older"), appended.map { it.id })
        assertTrue((appended[1] as HomeFeedItem.Nostr).isNearby)
        assertFalse((appended[2] as HomeFeedItem.Nostr).isNearby)

        val incomingNearby = HomeFeedItem.Nearby(boardItem("b:fresh", t0Sec + 30, "just arrived", accountKey = bob))
        val live = listOf(incomingNearby) + shown
        assertEquals(1, HomeFeedMerge.newCount(shown, live))
        assertEquals(0, HomeFeedMerge.newCount(emptyList(), live))
    }

    @Test
    fun olderThanSevenDaysBoardItemFromStoreIsNotIncluded() {
        val expiredNowMs = t0Sec * 1000L
        val author = TestAuthor(33)
        val peer = "3333333333333333"
        val store = BoardStore.openNamedForTests(RuntimeEnvironment.getApplication(), null).also { stores += it }
        val post = author.post("Seven days old", expiredNowMs - 8L * DAY_MS, n = 1, lifetimeMs = BoardWire.MAX_LIFETIME_MS)
        assertEquals(IngestResult.REJECTED, store.ingestPost(post, byteArrayOf(1), peer, bob, false, expiredNowMs))
        assertTrue(HomeFeedMerge.mergeFollowing(emptyList(), store.items.value, me).isEmpty())
    }

    @Test
    fun nearbyNostrPostsDedupSameIdWithRelaysAndCollapseBoardTwins() {
        val evAlice = nostrPost("ev_alice_1", alice, t0Sec - 60, "Power back on Elm St")
        val evBob = nostrPost("ev_bob_1", bob, t0Sec - 30, "Shelter open at gym")
        val boardAlice = boardItem("b:alice_1", t0Sec - 58, "Power back on Elm St", accountKey = alice)
        val boardBob = boardItem("b:bob_1", t0Sec - 29, "Shelter open at gym", accountKey = bob)
        val boardUnbound = boardItem("b:unbound_1", t0Sec - 10, "Plain mesh peer", accountKey = null, senderPeer = "peer_plain", nickname = "Sam")

        // Alice is followed (relay copy arrived with same id); Bob is NOT followed (only mesh signed event + board twin).
        val merged = HomeFeedMerge.mergeFollowing(
            nostrPosts = listOf(evAlice),
            boardItems = listOf(boardAlice, boardBob, boardUnbound),
            me = me,
            nearbyNostrPosts = listOf(evAlice, evBob)
        )

        assertEquals(listOf("b:unbound_1", "ev_bob_1", "ev_alice_1"), merged.map { it.id })
        assertTrue(merged[0] is HomeFeedItem.Nearby && merged[0].isNearby)
        assertTrue(merged[1] is HomeFeedItem.Nostr && merged[1].isNearby)
        assertTrue(merged[2] is HomeFeedItem.Nostr && merged[2].isNearby)
    }

    @Test
    fun nearbyNostrPostsObeyPerAuthorThreeAndTotalTwentyCapsWithoutBoardTwinBypass() {
        // Unfollowed Bob sends 5 signed nearby posts + 5 matching board copies -> capped at newest 3, board twins stay collapsed.
        val bobEvents = (1..5).map { i -> nostrPost("ev_bob_$i", bob, t0Sec + i * 10L, "bob msg $i") }
        val bobBoards = (1..5).map { i -> boardItem("b:bob_$i", t0Sec + i * 10L, "bob msg $i", accountKey = bob) }

        val perAuthorMerged = HomeFeedMerge.mergeFollowing(
            nostrPosts = emptyList(),
            boardItems = bobBoards,
            me = me,
            nearbyNostrPosts = bobEvents
        )
        assertEquals(listOf("ev_bob_5", "ev_bob_4", "ev_bob_3"), perAuthorMerged.map { it.id })
        assertTrue(perAuthorMerged.all { it is HomeFeedItem.Nostr && it.isNearby })

        // Busy crowd: 15 unfollowed signed nearby peers + 15 plain board peers -> newest 20 total kept, Following preserved.
        val following = listOf(nostrPost("n_follow", alice, t0Sec, "followed post"))
        val crowdEvents = (1..15).map { i ->
            nostrPost("ev_crowd_${i.toString().padStart(2, '0')}", "%064x".format(i), t0Sec + i * 10L, "signed $i")
        }
        val crowdBoards = (16..30).map { i ->
            boardItem("b:crowd_$i", t0Sec + i * 10L, "board $i", accountKey = null, senderPeer = "peer_$i", nickname = "U$i")
        }
        val crowdMerged = HomeFeedMerge.mergeFollowing(
            nostrPosts = following,
            boardItems = crowdBoards,
            me = me,
            nearbyNostrPosts = crowdEvents
        )
        assertEquals(1 + HomeFeedMerge.MAX_NEARBY_TOTAL, crowdMerged.size)
        assertTrue(crowdMerged.any { it.id == "n_follow" && !it.isNearby })
        val nearbyOnly = crowdMerged.filter { it.isNearby }
        assertEquals(HomeFeedMerge.MAX_NEARBY_TOTAL, nearbyOnly.size)
        // Newest 15 board posts (16..30) + newest 5 signed posts (11..15) = 20 total.
        assertTrue(nearbyOnly.any { it.id == "ev_crowd_15" })
        assertTrue(nearbyOnly.any { it.id == "ev_crowd_11" })
        assertFalse(nearbyOnly.any { it.id == "ev_crowd_10" })
    }

    @Test
    fun upgradeNearbyInPlaceReplacesMatchingBoardCardWithoutDuplicating() {
        val boardBob = boardItem("b:bob_1", t0Sec - 60, "Hello nearby", accountKey = bob)
        val boardPlain = boardItem("b:plain_1", t0Sec - 30, "Mesh only", accountKey = null, senderPeer = "peer_p", nickname = "Sam")
        val shown = listOf(HomeFeedItem.Nearby(boardPlain), HomeFeedItem.Nearby(boardBob))

        val signedBob = nostrPost("ev_bob_1", bob, t0Sec - 60, "Hello nearby")
        val upgraded = HomeFeedMerge.upgradeNearbyInPlace(shown, listOf(signedBob), me)

        assertEquals(listOf("b:plain_1", "ev_bob_1"), upgraded.map { it.id })
        assertTrue(upgraded[0] is HomeFeedItem.Nearby)
        assertTrue(upgraded[1] is HomeFeedItem.Nostr && upgraded[1].isNearby)

        // Calling again with same signed event does not duplicate or alter the list.
        val second = HomeFeedMerge.upgradeNearbyInPlace(upgraded, listOf(signedBob), me)
        assertEquals(upgraded, second)
    }
}
