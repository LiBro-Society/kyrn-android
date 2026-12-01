package com.bitchat.android.feed

import android.content.Context
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrFilter
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.nostr.NostrRelayManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * The follow graph one step out: for some of the accounts you follow, who they follow (their kind 3).
 * Fetched in small batches, newest list per author, signatures checked, kept in memory for [TTL_MS].
 */
object FollowGraph {
    /** At most this many of your follows are looked at. */
    const val MAX_AUTHORS = 40
    private const val TTL_MS = 30 * 60 * 1000L
    private const val OWNER = "follow-graph"

    private class Entry(val follows: Set<String>, val fetchedAtMs: Long)

    private val cache = ConcurrentHashMap<String, Entry>()

    /** Lists known so far (possibly stale), without fetching. */
    fun cached(): Map<String, Set<String>> = cache.mapValues { it.value.follows }

    suspend fun load(context: Context, authors: Collection<String>, timeoutMs: Long = 7_000): Map<String, Set<String>> =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val wanted = authors.map { it.lowercase() }.distinct().take(MAX_AUTHORS)
            val missing = wanted.filter { (cache[it]?.fetchedAtMs ?: 0L) + TTL_MS < now }
            if (missing.isNotEmpty()) fetch(context, missing, timeoutMs, now)
            wanted.mapNotNull { a -> cache[a]?.let { a to it.follows } }.toMap()
        }

    private suspend fun fetch(context: Context, authors: List<String>, timeoutMs: Long, now: Long) {
        val m = NostrRelayManager.getInstance(context)
        val relays = FeedNetwork.feedReadRelays(context)
        val newest = ConcurrentHashMap<String, NostrEvent>()
        val eose = ConcurrentHashMap.newKeySet<String>()
        val subId = m.subscribe(
            filter = NostrFilter(authors = authors, kinds = listOf(NostrKind.CONTACTS), limit = authors.size * 2),
            handler = { ev ->
                // Verify signature before comparing createdAt so forged high-timestamp events cannot DoS.
                if (ev.kind == NostrKind.CONTACTS && ev.sig != null && ev.isValidSignature()) {
                    val a = ev.pubkey.lowercase()
                    newest.merge(a, ev) { old, new -> if (new.createdAt > old.createdAt) new else old }
                }
            },
            targetRelayUrls = relays,
            owner = OWNER,
            observeOnly = true,
            onEose = { r -> eose.add(r) }
        )
        try {
            var waited = 0L
            while (waited < timeoutMs) {
                delay(250)
                waited += 250
                val connected = m.relays.value.count { it.url in relays && it.isConnected }
                if (waited >= 1_250 && connected > 0 && eose.size >= connected) break
            }
        } finally {
            try { m.unsubscribe(subId) } catch (_: Exception) { }
        }
        for ((author, ev) in newest) {
            if (ev.sig != null && ev.isValidSignature()) {
                cache[author] = Entry(FollowCounts.followedBy(ev), now)
            }
        }
    }

    fun clear() = cache.clear()
}

/**
 * The For You list: starter pack plus follow-of-follow authors, ranked by [ForYouRanker].
 * [refresh] fetches the best-ranked authors' latest posts into the local cache first.
 */
object ForYouFeed {
    /** Authors whose posts are fetched on a refresh. */
    private const val FETCH_AUTHORS = 12
    private const val MAX_POSTS = 60
    private const val ENGAGEMENT_WAIT_MS = 2_000L

    private val _posts = MutableStateFlow<List<FeedPost>>(emptyList())
    val posts: StateFlow<List<FeedPost>> = _posts

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading

    /** Follow-of-follow suggestions from the last refresh (for Search). */
    private val _suggestions = MutableStateFlow<List<String>>(emptyList())
    val suggestions: StateFlow<List<String>> = _suggestions

    suspend fun refresh(context: Context) {
        if (_loading.value) return
        _loading.value = true
        try {
            val me = FeedAccount.state.value.publicKeyHex?.lowercase()
            val follows = FeedNetwork.follows.value
            val lists = FollowGraph.load(context, follows)
            val starter = StarterPacks.currentStarterFollows(context)
            val weights = ForYouRanker.authorWeights(starter, follows, lists, me)
            _suggestions.value = ForYouRanker.suggestions(follows, lists, me)
            val authors = weights.entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .take(FETCH_AUTHORS)
                .map { it.key }
            FeedNetwork.queueProfiles(authors + _suggestions.value)
            val gate = Semaphore(4)
            coroutineScope {
                authors.map { a -> async { gate.withPermit { FeedNetwork.fetchAuthorPosts(context, a) } } }.awaitAll()
            }
            val candidates = authors.flatMap { FeedNetwork.getPostsByAuthor(context, it) }
            val nowSec = System.currentTimeMillis() / 1000
            val initialEngagement = FeedDatabase.getInstance(context).getEngagement(candidates.map { it.id })
            _posts.value = ForYouRanker.rank(
                candidates, starter, follows, lists, me,
                engagement = initialEngagement,
                nowSeconds = nowSec
            ).take(MAX_POSTS)
            // Ask the relays what people did with these posts, then refine ranking as engagement arrives.
            FeedNetwork.requestStats(candidates.map { it.id })
            delay(ENGAGEMENT_WAIT_MS)
            val engagement = FeedDatabase.getInstance(context).getEngagement(candidates.map { it.id })
            _posts.value = ForYouRanker.rank(
                candidates, starter, follows, lists, me,
                engagement = engagement,
                nowSeconds = System.currentTimeMillis() / 1000
            ).take(MAX_POSTS)
        } catch (_: Exception) {
        } finally {
            _loading.value = false
        }
    }

    internal fun removePost(postId: String) {
        val normId = postId.trim().lowercase()
        if (normId.isEmpty()) return
        _posts.update { old -> old.filterNot { it.id.trim().lowercase() == normId } }
    }

    fun clear() {
        _posts.value = emptyList()
        _suggestions.value = emptyList()
        FollowGraph.clear()
    }
}
