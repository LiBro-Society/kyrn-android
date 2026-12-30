package app.kyrn.feed

import android.content.Context
import app.kyrn.net.RouteController
import app.kyrn.net.RouteMode
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.RelayHealth
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HomeFollowingHydrationTest {
    private lateinit var context: Context
    private lateinit var db: FeedDatabase

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        RouteController.setMode(context, RouteMode.DIRECT)
        FeedNetwork.offlineForTests = true
        RelayHealth.shared.resetForTests()
        FeedAccount.useInMemoryVaultsForTests(context)
        FeedAccount.resetForTests()
        db = FeedDatabase.getInstance(context)
        db.wipeAll()
        FeedNetwork.wipe(context)
    }

    @After
    fun tearDown() = runBlocking {
        RelayHealth.shared.resetForTests()
        FeedNetwork.wipe(context)
        FeedAccount.wipe(context)
        FeedAccount.resetForTests()
        FeedAccount.accountVaultProvider = null
        FeedAccount.walletVaultProvider = null
        FeedNetwork.offlineForTests = false
        db.wipeAll()
    }

    private fun storeNote(
        priv: String,
        pub: String,
        text: String,
        createdAt: Int
    ): NostrEvent {
        val ev = NostrEvent.createTextNote(text, pub, priv, createdAt = createdAt)
        db.putPost(FeedPost(ev.id, pub, createdAt, text), ev)
        return ev
    }

    @Test
    fun `own posts hydrate on Following with zero follows even after 150 newer For You posts`() {
        val (myPriv, myPub) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(myPriv) as FeedKeys.ParseResult.Ok))

        val now = (System.currentTimeMillis() / 1000).toInt()
        val oldOwn1 = storeNote(myPriv, myPub, "Kyrn older announcement one", now - 86_400)
        val oldOwn2 = storeNote(myPriv, myPub, "Kyrn older announcement two", now - 43_200)
        val ownReplyEv = NostrEvent.createReply(
            content = "Own thread reply",
            rootId = oldOwn1.id,
            replyToId = oldOwn1.id,
            replyToPubkey = myPub,
            publicKeyHex = myPub,
            privateKeyHex = myPriv,
            createdAt = now - 30
        )
        db.putPost(
            FeedPost(
                id = ownReplyEv.id,
                pubkey = myPub,
                createdAt = ownReplyEv.createdAt,
                text = ownReplyEv.content,
                replyToId = oldOwn1.id,
                rootId = oldOwn1.id,
                replyToPubkey = myPub
            ),
            ownReplyEv
        )

        repeat(150) { idx ->
            val (strangerPriv, strangerPub) = NostrKeyCrypto.generateKeyPair()
            storeNote(strangerPriv, strangerPub, "For You stranger post #$idx", now - 150 + idx)
        }

        val globalTop = db.getCachedPosts(100)
        assertEquals(100, globalTop.size)
        assertTrue(globalTop.none { it.pubkey == myPub })

        val hydrated = FeedNetwork.hydrateFollowingFromCache(context, emptySet())
        assertEquals(listOf(oldOwn2.id, oldOwn1.id), hydrated.map { it.id })
        assertEquals(listOf(oldOwn2.id, oldOwn1.id), FeedNetwork.posts.value.map { it.id })
        assertTrue(FeedNetwork.posts.value.none { it.id == ownReplyEv.id })
    }

    @Test
    fun `getCachedPostsForAuthors chunks over 400 authors and excludes unfollowed authors`() {
        val (followPriv, followPub) = NostrKeyCrypto.generateKeyPair()
        val (strangerPriv, strangerPub) = NostrKeyCrypto.generateKeyPair()
        val now = (System.currentTimeMillis() / 1000).toInt()

        val followedEv = storeNote(followPriv, followPub, "Followed post in second chunk", now - 200)
        storeNote(strangerPriv, strangerPub, "Unfollowed newer post", now - 10)

        val largeAuthors = (1..449).map { it.toString(16).padStart(64, '0') } + followPub
        val result = db.getCachedPostsForAuthors(largeAuthors, limit = 100)
        assertEquals(listOf(followedEv.id), result.map { it.id })
    }

    @Test
    fun `rehydrating after unfollow drops stale unfollowed posts and keeps own posts`() {
        val (myPriv, myPub) = NostrKeyCrypto.generateKeyPair()
        val (alicePriv, alicePub) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(myPriv) as FeedKeys.ParseResult.Ok))

        val now = (System.currentTimeMillis() / 1000).toInt()
        val myPost = storeNote(myPriv, myPub, "My own post", now - 1_000)
        val alicePost = storeNote(alicePriv, alicePub, "Alice post", now - 10)

        db.setFollows(listOf(alicePub))
        FeedNetwork.onAccountChanged(context)
        assertEquals(listOf(alicePost.id, myPost.id), FeedNetwork.posts.value.map { it.id })

        db.removeFollow(alicePub)
        FeedNetwork.hydrateFollowingFromCache(context, emptySet())
        assertEquals(listOf(myPost.id), FeedNetwork.posts.value.map { it.id })
    }

    @Test
    fun `feedReadRelays includes own NIP-65 write relays even when follows are empty`() {
        val (myPriv, myPub) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(myPriv) as FeedKeys.ParseResult.Ok))

        val ownRl = NostrEvent.createRelayList(
            entries = listOf(
                "wss://own-write.example" to "write",
                "wss://own-read-only.example" to "read"
            ),
            publicKeyHex = myPub,
            privateKeyHex = myPriv,
            createdAt = 1_700_000_200
        )
        db.putRelayListIfNewer(ownRl)

        val readRelays = FeedNetwork.feedReadRelays(context)
        assertTrue("wss://own-write.example" in readRelays)
        assertFalse("wss://own-read-only.example" in readRelays)
    }
}
