package com.bitchat.android.feed

import android.content.Context
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HomeFeedCapTest {

    private lateinit var context: Context
    private lateinit var db: FeedDatabase

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        FeedNetwork.offlineForTests = true
        FeedAccount.secureProvider = { ctx ->
            SecureIdentityStateManager(
                ctx.getSharedPreferences("test_home_feed_cap_prefs", Context.MODE_PRIVATE),
                testOnly = true
            )
        }
        context.getSharedPreferences("test_home_feed_cap_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.resetForTests()
        db = FeedDatabase.getInstance(context)
        db.wipeAll()
        FeedNetwork.wipe(context)
    }

    @After
    fun tearDown() = runBlocking {
        FeedNetwork.wipe(context)
        FeedAccount.wipe(context)
        FeedAccount.resetForTests()
        context.getSharedPreferences("test_home_feed_cap_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.secureProvider = null
        FeedNetwork.offlineForTests = false
        db.wipeAll()
    }

    @Test
    fun perAuthorCapScalesWithFollowCount() {
        assertEquals(10, FeedNetwork.homePerAuthorCap(0))
        assertEquals(10, FeedNetwork.homePerAuthorCap(1))
        assertEquals(10, FeedNetwork.homePerAuthorCap(10))
        assertEquals(5, FeedNetwork.homePerAuthorCap(18))
        assertEquals(3, FeedNetwork.homePerAuthorCap(34))
        assertEquals(3, FeedNetwork.homePerAuthorCap(200))
    }

    @Test
    fun homeRequestLimitRaisesBelowFiftyFollows() {
        assertEquals(100, FeedNetwork.homeRequestLimit(0))
        assertEquals(100, FeedNetwork.homeRequestLimit(1))
        assertEquals(100, FeedNetwork.homeRequestLimit(18))
        assertEquals(100, FeedNetwork.homeRequestLimit(49))
        assertEquals(50, FeedNetwork.homeRequestLimit(50))
        assertEquals(50, FeedNetwork.homeRequestLimit(200))

        val authors = listOf("a".repeat(64), "b".repeat(64))
        val lowFollowFilter = FeedNetwork.buildHomeFilter(authors, FeedNetwork.homeRequestLimit(18))
        assertEquals(authors, lowFollowFilter.authors)
        assertEquals(listOf(NostrKind.TEXT_NOTE, NostrKind.REPOST, NostrKind.GENERIC_REPOST), lowFollowFilter.kinds)
        assertEquals(100, lowFollowFilter.limit)
        assertNull(lowFollowFilter.until)

        val highFollowFilter = FeedNetwork.buildHomeFilter(authors, FeedNetwork.homeRequestLimit(50))
        assertEquals(50, highFollowFilter.limit)

        val emptyAuthorsFilter = FeedNetwork.buildHomeFilter(emptyList(), FeedNetwork.homeRequestLimit(0))
        assertNull(emptyAuthorsFilter.authors)
        assertEquals(listOf(NostrKind.TEXT_NOTE), emptyAuthorsFilter.kinds)
        assertEquals(100, emptyAuthorsFilter.limit)
    }

    @Test
    fun homeFeedIngestionAppliesScaledPerAuthorCap() {
        val (authorPriv, authorPub) = NostrCrypto.generateKeyPair()
        val now = (System.currentTimeMillis() / 1000).toInt()
        val extraFollows = (1..33).map { it.toString(16).padStart(64, '0') }

        // 18 follows -> cap is 5 per author
        db.setFollows(listOf(authorPub) + extraFollows.take(17))
        FeedNetwork.onAccountChanged(context)
        assertEquals(18, FeedNetwork.follows.value.size)

        val events = (1..7).map { idx ->
            NostrEvent.createTextNote(
                content = "Starter follow note number $idx",
                publicKeyHex = authorPub,
                privateKeyHex = authorPriv,
                createdAt = now - (100 - idx)
            )
        }
        events.forEach { ev -> assertTrue(FeedNetwork.ingestGatewayEvent(context, ev)) }
        val postsAt18 = FeedNetwork.posts.value.filter { it.pubkey == authorPub }
        assertEquals(5, postsAt18.size)
        assertEquals(events.takeLast(5).reversed().map { it.id }, postsAt18.map { it.id })

        // 34 follows -> cap drops back to 3 per author
        FeedNetwork.wipe(context)
        db.wipeAll()
        db.setFollows(listOf(authorPub) + extraFollows)
        FeedNetwork.onAccountChanged(context)
        assertEquals(34, FeedNetwork.follows.value.size)

        events.forEach { ev -> assertTrue(FeedNetwork.ingestGatewayEvent(context, ev)) }
        val postsAt34 = FeedNetwork.posts.value.filter { it.pubkey == authorPub }
        assertEquals(3, postsAt34.size)
        assertEquals(events.takeLast(3).reversed().map { it.id }, postsAt34.map { it.id })
    }
}
