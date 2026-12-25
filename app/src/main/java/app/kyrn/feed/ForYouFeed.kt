package app.kyrn.feed

import android.content.Context
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrFilter
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.RelayPool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object FollowGraph {
    const val MAX_AUTHORS = 40
    private const val TTL_MS = 30 * 60 * 1000L
    private const val OWNER = "follow-graph"

    private class Entry(val follows: Set<String>, val fetchedAtMs: Long)

    private val cache = ConcurrentHashMap<String, Entry>()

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
        val m = RelayPool.getInstance(context)
        val relays = FeedNetwork.feedReadRelays(context)
        val newest = ConcurrentHashMap<String, NostrEvent>()
        val eose = ConcurrentHashMap.newKeySet<String>()
        val subId = m.subscribe(
            filter = NostrFilter(authors = authors, kinds = listOf(NostrKind.CONTACTS), limit = authors.size * 2),
            handler = { ev ->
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

object ForYouFeed {
    internal const val FETCH_AUTHORS = 25
    internal const val RESERVED_PACK_SLOTS = 3
    private const val PACK_ROTATION_MS = 60 * 60 * 1000L
    private const val MAX_POSTS = 60
    private const val ENGAGEMENT_WAIT_MS = 2_000L

    private val _posts = MutableStateFlow<List<FeedPost>>(emptyList())
    val posts: StateFlow<List<FeedPost>> = _posts

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading

    private val _suggestions = MutableStateFlow<List<String>>(emptyList())
    val suggestions: StateFlow<List<String>> = _suggestions

    @Volatile
    private var seenIds: List<String> = emptyList()
    @Volatile
    private var lastCuratedPosts: List<FeedPost> = emptyList()
    private val epoch = java.util.concurrent.atomic.AtomicLong(0L)

    private fun isStillCurrent(startEpoch: Long, me: String?): Boolean {
        if (epoch.get() != startEpoch) return false
        val state = FeedAccount.state.value
        if (state.wiping) return false
        return state.publicKeyHex?.lowercase() == me
    }

    suspend fun refresh(context: Context) {
        if (_loading.value) return
        _loading.value = true
        val startEpoch = epoch.get()
        try {
            val me = FeedAccount.state.value.publicKeyHex?.lowercase()
            seenIds = ForYouFreshness.remember(seenIds, _posts.value)
            val seen = seenIds.toSet()
            if (_posts.value.isEmpty() && isStillCurrent(startEpoch, me)) showCached(context, me, seen, startEpoch)
            if (StarterPacks.isCacheStale(context)) FeedNetwork.refreshStarterPack(context, alwaysFetch = true)
            if (CategoryPacks.isCacheStale(context)) {
                runCatching { CategoryPacks.fetchFromRelays(context, FeedNetwork.feedReadRelays(context)) }
            }
            if (!isStillCurrent(startEpoch, me)) return
            val follows = FeedNetwork.follows.value
            val lists = FollowGraph.load(context, follows)
            if (!isStillCurrent(startEpoch, me)) return
            val starter = StarterPacks.currentStarterFollows(context)
            val discovery = CategoryPacks.discoveryAuthors(context)
            val db = FeedDatabase.getInstance(context)
            val personal = db.loadPersonalSignals(
                accountPubkey = me,
                preferredLanguage = Locale.getDefault().language
            )
            val tuning = FeedTuningStore.current(context)
            val weights = ForYouRanker.authorWeights(starter, follows, lists, me)
            val suggestions = ForYouRanker.suggestions(follows, lists, me)
            if (!isStillCurrent(startEpoch, me)) return
            _suggestions.value = suggestions
            val fetchPool = (starter + discovery).distinct()
            val authors = pickFetchAuthors(
                weights = weights,
                packCreators = fetchPool,
                ownPubkeyHex = me,
                rotation = (System.currentTimeMillis() / PACK_ROTATION_MS).toInt()
            )
            FeedNetwork.queueProfiles(authors + suggestions)
            val curatedPosts = coroutineScope {
                val authorsDeferred = async { FeedNetwork.fetchForYouAuthorPosts(context, authors) }
                val curatedDeferred = async {
                    runCatching { FeedNetwork.fetchCuratedStreamPosts(context) }.getOrDefault(emptyList())
                }
                authorsDeferred.await()
                curatedDeferred.await()
            }
            if (!isStillCurrent(startEpoch, me)) return
            lastCuratedPosts = curatedPosts
            val curatedAuthors = curatedPosts.map { it.pubkey }.distinct()
            if (curatedAuthors.isNotEmpty()) {
                FeedNetwork.queueProfiles(curatedAuthors)
            }
            val authorCandidates = authors.flatMap { FeedNetwork.getPostsByAuthor(context, it) }
            val candidates = mergeAndDedupeCandidates(authorCandidates, curatedPosts)
            val effectiveDiscovery = (discovery + curatedAuthors).distinct()
            val nowSec = System.currentTimeMillis() / 1000
            val initialEngagement = db.getEngagement(candidates.map { it.id })
            if (!isStillCurrent(startEpoch, me)) return
            _posts.value = ForYouFreshness.order(
                ForYouRanker.rank(
                    candidates, starter, follows, lists, me,
                    engagement = initialEngagement,
                    nowSeconds = nowSec,
                    personalSignals = personal,
                    discoveryAuthors = effectiveDiscovery,
                    tuning = tuning
                ),
                seen
            ).take(MAX_POSTS)
            FeedNetwork.requestStats(candidates.map { it.id })
            delay(ENGAGEMENT_WAIT_MS)
            if (!isStillCurrent(startEpoch, me)) return
            val engagement = db.getEngagement(candidates.map { it.id })
            if (!isStillCurrent(startEpoch, me)) return
            _posts.value = ForYouFreshness.order(
                ForYouRanker.rank(
                    candidates, starter, follows, lists, me,
                    engagement = engagement,
                    nowSeconds = System.currentTimeMillis() / 1000,
                    personalSignals = personal,
                    discoveryAuthors = effectiveDiscovery,
                    tuning = tuning
                ),
                seen
            ).take(MAX_POSTS)
        } catch (_: Exception) {
        } finally {
            _loading.value = false
        }
    }

    private suspend fun showCached(context: Context, me: String?, seen: Set<String>, startEpoch: Long) {
        withContext(Dispatchers.IO) {
            try {
                if (!isStillCurrent(startEpoch, me)) return@withContext
                val follows = FeedNetwork.follows.value
                val lists = FollowGraph.cached()
                val starter = StarterPacks.currentStarterFollows(context)
                val discovery = CategoryPacks.discoveryAuthors(context)
                val db = FeedDatabase.getInstance(context)
                val personal = db.loadPersonalSignals(
                    accountPubkey = me,
                    preferredLanguage = Locale.getDefault().language
                )
                val tuning = FeedTuningStore.current(context)
                val authors = pickFetchAuthors(
                    weights = ForYouRanker.authorWeights(starter, follows, lists, me),
                    packCreators = (starter + discovery).distinct(),
                    ownPubkeyHex = me,
                    rotation = (System.currentTimeMillis() / PACK_ROTATION_MS).toInt()
                )
                val cachedCurated = lastCuratedPosts
                val candidates = mergeAndDedupeCandidates(
                    authors.flatMap { FeedNetwork.getPostsByAuthor(context, it) },
                    cachedCurated
                )
                if (candidates.isEmpty() || !isStillCurrent(startEpoch, me)) return@withContext
                val effectiveDiscovery = (discovery + cachedCurated.map { it.pubkey }).distinct()
                val engagement = db.getEngagement(candidates.map { it.id })
                val ranked = ForYouFreshness.order(
                    ForYouRanker.rank(
                        candidates, starter, follows, lists, me,
                        engagement = engagement,
                        nowSeconds = System.currentTimeMillis() / 1000,
                        personalSignals = personal,
                        discoveryAuthors = effectiveDiscovery,
                        tuning = tuning
                    ),
                    seen
                ).take(MAX_POSTS)
                if (ranked.isNotEmpty() && _posts.value.isEmpty() && isStillCurrent(startEpoch, me)) _posts.value = ranked
            } catch (_: Exception) {
            }
        }
    }

    internal fun pickFetchAuthors(
        weights: Map<String, Int>,
        packCreators: List<String>,
        ownPubkeyHex: String?,
        total: Int = FETCH_AUTHORS,
        reserved: Int = RESERVED_PACK_SLOTS,
        rotation: Int = 0
    ): List<String> {
        if (total <= 0) return emptyList()
        val me = ownPubkeyHex?.trim()?.lowercase()
        val ranked = weights.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key.trim().lowercase() }
            .filter { it != me }
            .distinct()
        val reserve = reserved.coerceIn(0, total)
        val picked = LinkedHashSet(ranked.take(total - reserve))
        val pack = packCreators.map { it.trim().lowercase() }.filter { it.isNotEmpty() && it != me }.distinct()
        if (pack.isNotEmpty()) {
            val start = Math.floorMod(rotation, pack.size)
            (pack.drop(start) + pack.take(start)).filter { it !in picked }.take(reserve).forEach { picked.add(it) }
        }
        for (a in ranked) {
            if (picked.size >= total) break
            picked.add(a)
        }
        return picked.toList()
    }

    internal fun mergeAndDedupeCandidates(
        authorPosts: List<FeedPost>,
        curatedPosts: List<FeedPost>
    ): List<FeedPost> {
        if (curatedPosts.isEmpty()) return authorPosts.distinctBy { it.id.trim().lowercase() }
        if (authorPosts.isEmpty()) return curatedPosts.distinctBy { it.id.trim().lowercase() }
        val seen = LinkedHashSet<String>(authorPosts.size + curatedPosts.size)
        val out = ArrayList<FeedPost>(authorPosts.size + curatedPosts.size)
        for (p in authorPosts) {
            if (seen.add(p.id.trim().lowercase())) out.add(p)
        }
        for (p in curatedPosts) {
            if (seen.add(p.id.trim().lowercase())) out.add(p)
        }
        return out
    }

    internal fun removePost(postId: String) {
        val normId = postId.trim().lowercase()
        if (normId.isEmpty()) return
        lastCuratedPosts = lastCuratedPosts.filterNot { it.id.trim().lowercase() == normId }
        _posts.update { old -> old.filterNot { it.id.trim().lowercase() == normId } }
    }

    internal fun removePostsByAuthor(authorPubkey: String) {
        val norm = authorPubkey.trim().lowercase()
        if (norm.isEmpty()) return
        lastCuratedPosts = lastCuratedPosts.filterNot { it.pubkey.trim().lowercase() == norm }
        _posts.update { old -> old.filterNot { it.pubkey.trim().lowercase() == norm } }
    }

    internal fun removePostsByTopic(topic: String) {
        val norm = ForYouTopics.normalizeTopic(topic) ?: return
        lastCuratedPosts = lastCuratedPosts.filterNot { norm in ForYouTopics.extractHashtags(it.text) }
        _posts.update { old -> old.filterNot { norm in ForYouTopics.extractHashtags(it.text) } }
    }

    fun clear() {
        epoch.incrementAndGet()
        _posts.value = emptyList()
        _suggestions.value = emptyList()
        seenIds = emptyList()
        lastCuratedPosts = emptyList()
        FollowGraph.clear()
    }
}

internal object ForYouFreshness {
    const val SEEN_TOP = 12
    const val MAX_SEEN = 500

    fun order(ranked: List<FeedPost>, seen: Set<String>): List<FeedPost> {
        if (seen.isEmpty()) return ranked
        val (old, fresh) = ranked.partition { it.id.trim().lowercase() in seen }
        return fresh + old
    }

    fun remember(
        seen: List<String>,
        shown: List<FeedPost>,
        top: Int = SEEN_TOP,
        max: Int = MAX_SEEN
    ): List<String> {
        val merged = LinkedHashSet(seen)
        shown.take(top.coerceAtLeast(0)).forEach {
            val id = it.id.trim().lowercase()
            merged.remove(id)
            merged.add(id)
        }
        val list = merged.toList()
        return if (list.size > max) list.takeLast(max.coerceAtLeast(0)) else list
    }
}
