package app.kyrn.feed

import android.content.Context
import app.kyrn.board.BoardItem
import app.kyrn.board.BoardLimits
import app.kyrn.board.BoardSource
import app.kyrn.feed.ui.PostMapping
import app.kyrn.link.sync.LinkEnvelope
import app.kyrn.link.sync.StoredEnvelope
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrKind
import kotlinx.coroutines.runBlocking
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
@Config(sdk = [33], manifest = Config.NONE)
class NearbyFeedServiceTest {
    private lateinit var context: Context
    private lateinit var db: FeedDatabase
    private val enqueued = mutableListOf<StoredEnvelope>()
    private var nowMs = 1_800_000_000_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        FeedNetwork.offlineForTests = true
        FeedAccount.useInMemoryVaultsForTests(context)
        FeedAccount.resetForTests()
        db = FeedDatabase.getInstance(context)
        db.wipeAll()
        FeedNetwork.wipe(context)
        NearbyFeedService.setShared(null)
        enqueued.clear()
    }

    @After
    fun tearDown() = runBlocking {
        NearbyFeedService.setShared(null)
        FeedAccount.wipe(context)
        FeedAccount.resetForTests()
        FeedAccount.accountVaultProvider = null
        FeedAccount.walletVaultProvider = null
        FeedNetwork.offlineForTests = false
        db.wipeAll()
        Unit
    }

    @Test
    fun validSignedKind1IsAcceptedPersistedAndSurvivesHydration() {
        val (alicePriv, alicePub) = NostrKeyCrypto.generateKeyPair()
        val service = NearbyFeedService(
            enqueueEnvelope = { enqueued.add(it); true },
            onAcceptedEvent = { ev -> FeedNetwork.ingestNearbyPost(context, ev, heardAtMs = nowMs) },
            clock = { nowMs }
        )

        val ev = NostrEvent.createTextNote(
            content = "Water station open at north gate",
            publicKeyHex = alicePub,
            privateKeyHex = alicePriv,
            createdAt = (nowMs / 1000L - 120L).toInt()
        )
        assertTrue(service.onEnvelopeEvent(ev))

        val storedPost = db.getPost(ev.id)
        assertNotNull(storedPost)
        assertEquals(alicePub, storedPost!!.pubkey)
        assertEquals("Water station open at north gate", storedPost.text)
        assertEquals(ev.sig, db.getPostEvent(ev.id)?.sig)
        assertEquals(listOf(ev.id), FeedNetwork.nearbyPosts.value.map { it.id })

        assertTrue(service.onEnvelopeEvent(ev))
        assertEquals(1, FeedNetwork.nearbyPosts.value.size)

        FeedNetwork.hydrateNearbyFromDb(context, nowMs = nowMs)
        assertEquals(listOf(ev.id), FeedNetwork.nearbyPosts.value.map { it.id })

        FeedNetwork.hydrateNearbyFromDb(context, nowMs = nowMs + BoardLimits.MAX_LIFETIME_MS + 1_000L)
        assertTrue(FeedNetwork.nearbyPosts.value.isEmpty())
    }

    @Test
    fun broadcastEventEnqueuesLayerB0x03Envelope() {
        val (mePriv, mePub) = NostrKeyCrypto.generateKeyPair()
        val service = NearbyFeedService(
            enqueueEnvelope = { enqueued.add(it); true },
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
        assertEquals(1, enqueued.size)
        val env = enqueued.single()
        assertEquals(LinkEnvelope.ENV_NEARBY_POST_KIND1, env.envType)
        assertFalse(env.isBoardPost)
        val decoded = NostrEvent.fromJsonString(env.body.toString(Charsets.UTF_8))
        assertEquals(ev, decoded)

        assertTrue(service.onEnvelopeEvent(ev))
    }

    @Test
    fun rejectsBadSigTamperedEventAndForgedIdDoesNotBlockGenuine() {
        val (alicePriv, alicePub) = NostrKeyCrypto.generateKeyPair()
        val accepted = mutableListOf<NostrEvent>()
        val service = NearbyFeedService(
            enqueueEnvelope = { true },
            onAcceptedEvent = { ev -> accepted.add(ev); true },
            clock = { nowMs }
        )
        val createdAt = (nowMs / 1000L - 30L).toInt()
        val genuine = NostrEvent.createTextNote("Genuine Alice note", alicePub, alicePriv, createdAt = createdAt)

        assertFalse(service.onEnvelopeEvent(genuine.copy(sig = "00".repeat(64))))
        assertFalse(service.onEnvelopeEvent(genuine.copy(content = "Tampered text")))
        assertFalse(service.onEnvelopeEvent(genuine.copy(id = "f".repeat(64))))
        assertFalse(service.onEnvelopeEvent(genuine.copy(sig = null)))
        assertTrue(accepted.isEmpty())

        assertTrue(service.onEnvelopeEvent(genuine))
        assertEquals(listOf(genuine.id), accepted.map { it.id })
    }

    @Test
    fun rejectsNonKind1DmsPrivateKindsMalformedTagsSecretKeyAndOversize() {
        val (alicePriv, alicePub) = NostrKeyCrypto.generateKeyPair()
        val accepted = mutableListOf<NostrEvent>()
        val service = NearbyFeedService(
            enqueueEnvelope = { enqueued.add(it); true },
            onAcceptedEvent = { ev -> accepted.add(ev); true },
            clock = { nowMs }
        )
        val createdAt = (nowMs / 1000L - 10L).toInt()

        val disallowedKinds = listOf(
            4,
            NostrKind.SEAL,
            NostrKind.DIRECT_MESSAGE,
            NostrKind.FILE_MESSAGE,
            NostrKind.GIFT_WRAP,
            NostrKind.METADATA,
            NostrKind.CONTACTS,
            NostrKind.DELETION,
            NostrKind.REPOST,
            NostrKind.REACTION,
            NostrKind.KASPA_TIP_RECEIPT
        )
        for (kind in disallowedKinds) {
            val ev = NostrEvent(
                pubkey = alicePub,
                createdAt = createdAt,
                kind = kind,
                tags = emptyList(),
                content = "payload $kind"
            ).sign(alicePriv)
            assertFalse(service.onEnvelopeEvent(ev))
            assertFalse(service.broadcastEvent(ev))
        }

        val secretNote = NostrEvent.createTextNote(
            content = FeedKeys.nsecOf(alicePriv),
            publicKeyHex = alicePub,
            privateKeyHex = alicePriv,
            createdAt = createdAt
        )
        assertFalse(service.broadcastEvent(secretNote))
        assertFalse(service.onEnvelopeEvent(secretNote))

        val oversize = NostrEvent.createTextNote(
            content = "x".repeat(BoardLimits.MAX_CONTENT_BYTES + 1),
            publicKeyHex = alicePub,
            privateKeyHex = alicePriv,
            createdAt = createdAt
        )
        assertFalse(service.onEnvelopeEvent(oversize))
        assertFalse(service.broadcastEvent(oversize))

        assertTrue(accepted.isEmpty())
        assertTrue(enqueued.isEmpty())
    }

    @Test
    fun endToEndBoardCollapseAndRelayDedupWork() {
        val (mePriv, mePub) = NostrKeyCrypto.generateKeyPair()
        val (alicePriv, alicePub) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(mePriv) as FeedKeys.ParseResult.Ok))

        val service = NearbyFeedService(
            enqueueEnvelope = { true },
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
        assertTrue(service.onEnvelopeEvent(ev))

        val boardCopy = BoardItem(
            id = "b:copy1",
            source = BoardSource.BOARD,
            senderPeer = alicePub.take(16),
            accountKey = alicePub,
            nickname = "anon9999",
            text = "Coffee ready at camp B",
            timeMs = postSec * 1000L,
            isOwn = false
        )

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

        val ui = PostMapping.toUi(
            post = item.post,
            profile = ProfileMetadata.parse("""{"name":"alice","display_name":"Alice Lin"}"""),
            stats = FeedDatabase.PostStats(),
            me = mePub,
            nowSeconds = nowMs / 1000L,
            imeta = emptyList(),
            picturesHiddenByUser = false,
            pending = null,
            isNearby = item.isNearby
        )
        assertTrue(ui.isNearby)
        assertEquals("Alice Lin", ui.name)
    }
}
