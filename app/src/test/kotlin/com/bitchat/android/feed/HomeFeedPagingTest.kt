package com.bitchat.android.feed

import android.content.Context
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HomeFeedPagingTest {

    private lateinit var context: Context
    private lateinit var db: FeedDatabase

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        FeedNetwork.offlineForTests = true
        FeedNetwork.fetchOlderHomePageOverrideForTests = null
        FeedAccount.secureProvider = { ctx ->
            SecureIdentityStateManager(
                ctx.getSharedPreferences("test_home_feed_paging_prefs", Context.MODE_PRIVATE),
                testOnly = true
            )
        }
        context.getSharedPreferences("test_home_feed_paging_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.resetForTests()
        db = FeedDatabase.getInstance(context)
        db.wipeAll()
        FeedNetwork.wipe(context)
    }

    @After
    fun tearDown() = runBlocking {
        FeedNetwork.fetchOlderHomePageOverrideForTests = null
        FeedNetwork.wipe(context)
        FeedAccount.wipe(context)
        FeedAccount.resetForTests()
        context.getSharedPreferences("test_home_feed_paging_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.secureProvider = null
        FeedNetwork.offlineForTests = false
        db.wipeAll()
    }

    private fun post(
        id: String,
        author: String,
        at: Int,
        text: String = "hello $id",
        replyToId: String? = null,
        repostedBy: String? = null,
        repostedAt: Int? = null
    ) = FeedPost(
        id = id,
        pubkey = author,
        createdAt = at,
        text = text,
        replyToId = replyToId,
        repostedByPubkey = repostedBy,
        repostedAt = repostedAt
    )

    @Test
    fun nextUntilUsesOldestShownTimestampMinusOne() {
        assertNull(HomePager.nextUntil(emptyList()))
        assertNull(HomePager.nextUntil(listOf(post("epoch", "a", 1))))

        val normal = listOf(
            post("p1", "a", 1_000),
            post("p2", "b", 800),
            post("p3", "c", 600)
        )
        assertEquals(599, HomePager.nextUntil(normal))

        // A recent repost of an old post must not jump the cursor back to the original createdAt
        val withRecentRepostOfOldNote = listOf(
            post("repost_top", "old_author", 100, repostedBy = "friend", repostedAt = 950),
            post("p2", "b", 800)
        )
        assertEquals(799, HomePager.nextUntil(withRecentRepostOfOldNote))

        // When the repost itself is the oldest item in the feed, cursor steps back from repostedAt
        val withOldestRepost = listOf(
            post("p1", "b", 800),
            post("repost_bottom", "old_author", 100, repostedBy = "friend", repostedAt = 500)
        )
        assertEquals(499, HomePager.nextUntil(withOldestRepost))
    }

    @Test
    fun preparePageDeduplicatesFiltersAndCapsPerAuthorPerPage() {
        val existingIds = setOf("already_shown")
        val junkBlob = "A".repeat(400)
        val candidates = listOf(
            post("already_shown", "alice", 595),
            post("too_new", "alice", 605),
            post("reply", "alice", 594, replyToId = "root"),
            post("junk", "alice", 593, text = junkBlob),
            post("blank", "alice", 592, text = "   "),
            post("a1", "alice", 590),
            post("a1", "alice", 590), // duplicate within the same page
            post("a2", "alice", 580),
            post("a3", "alice", 570),
            post("a4_over_cap", "alice", 560),
            post("b1", "bob", 585),
            post("b2", "bob", 575)
        )

        val page = HomePager.preparePage(
            candidates = candidates,
            existingIds = existingIds,
            perAuthorCap = 3,
            until = 599
        )

        assertEquals(listOf("a1", "b1", "a2", "b2", "a3"), page.map { it.id })
    }

    @Test
    fun loadNextPageStopsWhenPageBringsNothingNew() = runTest {
        val pager = HomePager()
        val shown = listOf(post("p1", "alice", 1_000), post("p2", "bob", 900))
        var fetchCalls = 0
        var lastUntil: Int? = null

        val emptyResult = pager.loadNextPage(
            shown = shown,
            existingIds = shown.map { it.id }.toSet(),
            perAuthorCap = 5,
            fetch = { until ->
                fetchCalls++
                lastUntil = until
                emptyList()
            },
            onPage = { }
        )
        assertTrue(emptyResult.isEmpty())
        assertEquals(899, lastUntil)
        assertEquals(1, fetchCalls)
        assertFalse(pager.hasMore.value)
        assertFalse(pager.loadingMore.value)

        // Exhausted pager must not fire again
        val skipped = pager.loadNextPage(
            shown = shown,
            existingIds = shown.map { it.id }.toSet(),
            perAuthorCap = 5,
            fetch = {
                fetchCalls++
                listOf(post("should_not_run", "alice", 800))
            },
            onPage = { }
        )
        assertTrue(skipped.isEmpty())
        assertEquals(1, fetchCalls)

        // After reset, duplicate-only page also stops further loads
        pager.reset()
        assertTrue(pager.hasMore.value)
        val duplicateOnly = pager.loadNextPage(
            shown = shown,
            existingIds = shown.map { it.id }.toSet(),
            perAuthorCap = 5,
            fetch = {
                fetchCalls++
                listOf(
                    post("p1", "alice", 850),
                    post("reply", "alice", 840, replyToId = "root")
                )
            },
            onPage = { }
        )
        assertTrue(duplicateOnly.isEmpty())
        assertEquals(2, fetchCalls)
        assertFalse(pager.hasMore.value)
    }

    @Test
    fun loadNextPageEnforcesSingleInFlightRequest() = runTest {
        val pager = HomePager()
        val shown = listOf(post("p1", "alice", 1_000), post("p2", "bob", 900))
        val gate = CompletableDeferred<List<FeedPost>>()
        var fetchCalls = 0
        val delivered = mutableListOf<FeedPost>()

        val first = async {
            pager.loadNextPage(
                shown = shown,
                existingIds = shown.map { it.id }.toSet(),
                perAuthorCap = 5,
                fetch = {
                    fetchCalls++
                    gate.await()
                },
                onPage = { delivered.addAll(it) }
            )
        }

        runCurrent()
        assertTrue(pager.loadingMore.value)
        assertEquals(1, fetchCalls)

        // Concurrent calls while first is still in flight must be ignored
        val second = async {
            pager.loadNextPage(
                shown = shown,
                existingIds = shown.map { it.id }.toSet(),
                perAuthorCap = 5,
                fetch = {
                    fetchCalls++
                    listOf(post("unexpected", "alice", 800))
                },
                onPage = { delivered.addAll(it) }
            )
        }
        runCurrent()
        assertTrue(second.await().isEmpty())
        assertEquals(1, fetchCalls)
        assertTrue(pager.loadingMore.value)

        // Complete first request
        gate.complete(listOf(post("p3", "alice", 800), post("p4", "bob", 700)))
        val firstPage = first.await()
        assertEquals(listOf("p3", "p4"), firstPage.map { it.id })
        assertEquals(listOf("p3", "p4"), delivered.map { it.id })
        assertFalse(pager.loadingMore.value)
        assertTrue(pager.hasMore.value)

        // Next sequential request runs normally with updated cursor
        val updatedShown = shown + firstPage
        var nextUntilSeen: Int? = null
        val nextPage = pager.loadNextPage(
            shown = updatedShown,
            existingIds = updatedShown.map { it.id }.toSet(),
            perAuthorCap = 5,
            fetch = { until ->
                fetchCalls++
                nextUntilSeen = until
                listOf(post("p5", "alice", 600))
            },
            onPage = { delivered.addAll(it) }
        )
        assertEquals(2, fetchCalls)
        assertEquals(699, nextUntilSeen)
        assertEquals(listOf("p5"), nextPage.map { it.id })
    }

    @Test
    fun resetWhileInFlightDiscardsStaleResponseAndKeepsNewRequestState() = runTest {
        val pager = HomePager()
        val shown = listOf(post("p1", "alice", 1_000))
        val staleGate = CompletableDeferred<List<FeedPost>>()
        val freshGate = CompletableDeferred<List<FeedPost>>()
        val delivered = mutableListOf<FeedPost>()

        val stale = async {
            pager.loadNextPage(
                shown = shown,
                existingIds = setOf("p1"),
                perAuthorCap = 5,
                fetch = { staleGate.await() },
                onPage = { delivered.addAll(it) }
            )
        }
        runCurrent()
        assertTrue(pager.loadingMore.value)

        pager.reset()
        assertFalse(pager.loadingMore.value)
        assertTrue(pager.hasMore.value)

        val fresh = async {
            pager.loadNextPage(
                shown = shown,
                existingIds = setOf("p1"),
                perAuthorCap = 5,
                fetch = { freshGate.await() },
                onPage = { delivered.addAll(it) }
            )
        }
        runCurrent()
        assertTrue(pager.loadingMore.value)

        staleGate.complete(listOf(post("stale_post", "alice", 900)))
        runCurrent()
        assertTrue(stale.await().isEmpty())
        assertTrue(delivered.isEmpty())
        assertTrue("stale completion must not clear newer in-flight state", pager.loadingMore.value)

        freshGate.complete(listOf(post("fresh_post", "alice", 850)))
        assertEquals(listOf("fresh_post"), fresh.await().map { it.id })
        assertEquals(listOf("fresh_post"), delivered.map { it.id })
        assertFalse(pager.loadingMore.value)
    }

    @Test
    fun nearEndTriggerAndAppendUniqueBehaveCorrectly() {
        assertFalse(HomePager.shouldTriggerLoadMore(lastVisibleIndex = 0, totalItems = 0))
        assertFalse(HomePager.shouldTriggerLoadMore(lastVisibleIndex = -1, totalItems = 3))
        assertFalse(HomePager.shouldTriggerLoadMore(lastVisibleIndex = 13, totalItems = 20, prefetchDistance = 5))
        assertTrue(HomePager.shouldTriggerLoadMore(lastVisibleIndex = 14, totalItems = 20, prefetchDistance = 5))
        assertTrue(HomePager.shouldTriggerLoadMore(lastVisibleIndex = 20, totalItems = 20, prefetchDistance = 5))

        val shown = listOf(post("p1", "a", 100), post("p2", "b", 90))
        val older = listOf(post("p2", "b", 90), post("p3", "a", 80), post("p4", "c", 70), post("p3", "a", 80))
        val combined = HomePager.appendUnique(shown, older)
        assertEquals(listOf("p1", "p2", "p3", "p4"), combined.map { it.id })
    }

    @Test
    fun feedNetworkPagingAppendsPerPagePreservesOlderOnLiveUpdateAndResets() = runBlocking {
        val (authorPriv, authorPub) = NostrCrypto.generateKeyPair()
        val now = (System.currentTimeMillis() / 1000).toInt()
        val extraFollows = (1..17).map { it.toString(16).padStart(64, '0') }
        db.setFollows(listOf(authorPub) + extraFollows)
        FeedNetwork.onAccountChanged(context)
        assertEquals(18, FeedNetwork.follows.value.size)

        // Verify paging filter uses limit 50, until, and the same Home kinds
        val pageFilter = FeedNetwork.buildHomeFilter(
            authors = listOf(authorPub),
            limit = 50,
            until = 12_345
        )
        assertEquals(listOf(authorPub), pageFilter.authors)
        assertEquals(listOf(NostrKind.TEXT_NOTE, NostrKind.REPOST, NostrKind.GENERIC_REPOST), pageFilter.kinds)
        assertEquals(50, pageFilter.limit)
        assertEquals(12_345, pageFilter.until)

        // Fill initial head page with 5 posts from authorPub (cap for 18 follows is 5)
        val headEvents = (1..5).map { idx ->
            NostrEvent.createTextNote(
                content = "Head post $idx",
                publicKeyHex = authorPub,
                privateKeyHex = authorPriv,
                createdAt = now - 60 + idx * 10
            )
        }
        headEvents.forEach { assertTrue(FeedNetwork.ingestGatewayEvent(context, it)) }
        assertEquals(5, FeedNetwork.posts.value.size)
        val oldestHeadCreatedAt = headEvents.first().createdAt

        // Load page 2: 6 older posts from the SAME author + 1 duplicate of an existing head post
        var requestedUntil: Int? = null
        val olderCandidates = (1..6).map { idx ->
            post(
                id = "older_${idx}".padEnd(64, '0'),
                author = authorPub,
                at = oldestHeadCreatedAt - idx * 10,
                text = "Older post $idx"
            )
        } + post(
            id = headEvents.first().id,
            author = authorPub,
            at = oldestHeadCreatedAt - 5,
            text = "Duplicate head post"
        )
        FeedNetwork.fetchOlderHomePageOverrideForTests = { until ->
            requestedUntil = until
            olderCandidates
        }

        val page2 = FeedNetwork.loadOlderHomePostsSuspend(context)
        assertEquals(oldestHeadCreatedAt - 1, requestedUntil)
        // Per-author cap (5) applies to page 2 independently of page 1; duplicate and 6th are dropped
        assertEquals(5, page2.size)
        assertEquals(5, FeedNetwork.homeOlderPosts.value.size)
        assertEquals(10, FeedNetwork.posts.value.size)
        assertTrue(FeedNetwork.homeHasMore.value)

        // A new live post arriving in head must not wipe out the older loaded page
        val newerLive = NostrEvent.createTextNote(
            content = "Brand new live post",
            publicKeyHex = authorPub,
            privateKeyHex = authorPriv,
            createdAt = now - 1
        )
        assertTrue(FeedNetwork.ingestGatewayEvent(context, newerLive))
        assertEquals(5, FeedNetwork.homeOlderPosts.value.size)
        assertEquals(10, FeedNetwork.posts.value.size)
        assertTrue(FeedNetwork.posts.value.any { it.id == newerLive.id })
        assertTrue(FeedNetwork.posts.value.any { it.id == page2.last().id })

        // Empty page stops further paging
        var emptyFetchCalls = 0
        FeedNetwork.fetchOlderHomePageOverrideForTests = {
            emptyFetchCalls++
            emptyList()
        }
        assertTrue(FeedNetwork.loadOlderHomePostsSuspend(context).isEmpty())
        assertFalse(FeedNetwork.homeHasMore.value)
        assertTrue(FeedNetwork.loadOlderHomePostsSuspend(context).isEmpty())
        assertEquals(1, emptyFetchCalls)

        // Account change / reset clears older pages and re-enables paging
        FeedNetwork.onAccountChanged(context)
        assertTrue(FeedNetwork.homeOlderPosts.value.isEmpty())
        assertTrue(FeedNetwork.homeHasMore.value)
    }
}
