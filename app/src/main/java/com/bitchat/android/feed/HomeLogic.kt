package com.bitchat.android.feed

import com.bitchat.android.feed.FeedDatabase.PendingPublish
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** What kind of interaction a post got. */
enum class EngagementKind { LIKE, REPOST, TIP }

/** One interaction on a post by [actor]. Tips are only ever recorded after the receipt was verified. */
data class Engagement(val actor: String, val kind: EngagementKind)

/** The simple popularity maths of For You. Pure. */
object Popularity {
    /** A post loses half of its weight every 12 hours. */
    const val HALF_LIFE_SECONDS = 12 * 3600L

    /** Points per kind of interaction. */
    const val LIKE_POINTS = 1
    const val REPOST_POINTS = 2
    const val TIP_POINTS = 3

    /** Each step of author weight above the starter weight adds this fraction (a follow-of-follow author with 3 supporters gets +50%). */
    const val AUTHOR_BOOST = 0.25

    /** 1.0 for a new post, 0.5 after one half-life, and so on. Posts dated in the future count as new. */
    fun decay(ageSeconds: Long): Double = Math.pow(0.5, maxOf(0L, ageSeconds).toDouble() / HALF_LIFE_SECONDS)

    /** People within two steps of you: your follows and the people they follow. Never yourself. */
    fun network(follows: Set<String>, followLists: Map<String, Set<String>>, me: String?): Set<String> {
        val out = HashSet<String>(follows)
        for (f in follows) out += followLists[f].orEmpty()
        if (me != null) out.remove(me)
        return out
    }

    /** Points from interactions by people in [network]; each person counts once per kind. */
    fun engagementPoints(engagement: List<Engagement>, network: Set<String>): Int =
        engagement.asSequence()
            .filter { it.actor in network }
            .distinctBy { it.actor to it.kind }
            .sumOf {
                when (it.kind) {
                    EngagementKind.LIKE -> LIKE_POINTS
                    EngagementKind.REPOST -> REPOST_POINTS
                    EngagementKind.TIP -> TIP_POINTS
                }
            }

    fun score(ageSeconds: Long, engagement: Int, authorWeight: Int): Double =
        decay(ageSeconds) * (1 + engagement) * (1 + AUTHOR_BOOST * (maxOf(1, authorWeight) - 1))
}

/**
 * For You: who is eligible and in what order. Pure, so the rules can be tested.
 *
 * - Start from the starter pack: its authors are always eligible (a new account with no follows still sees them).
 * - Add follow-of-follow authors followed by at least [MIN_FOLLOWERS_AMONG_FOLLOWS] of your follows,
 *   and rank them first, the more of your follows follow them the higher.
 * - Never your own posts. Posts must pass [PostFilter.isReadable]. At most [MAX_POSTS_PER_AUTHOR] per author
 *   (the newest ones).
 * - Within the same weight, newest first.
 */
object ForYouRanker {
    const val MIN_FOLLOWERS_AMONG_FOLLOWS = 2
    const val MAX_POSTS_PER_AUTHOR = 3

    /** Weight of a starter-pack author with no follow-of-follow support. Below any real follow-of-follow weight. */
    internal const val STARTER_WEIGHT = 1

    /**
     * @param follows the accounts you follow
     * @param followLists for each of your follows, the accounts that person follows (their kind 3). Missing entries count as empty.
     */
    fun authorWeights(
        starterPack: Collection<String>,
        follows: Set<String>,
        followLists: Map<String, Set<String>>,
        me: String?
    ): Map<String, Int> {
        val counts = HashMap<String, Int>()
        for (f in follows) {
            for (target in followLists[f].orEmpty()) {
                if (target == me || target in follows) continue
                counts[target] = (counts[target] ?: 0) + 1
            }
        }
        val weights = HashMap<String, Int>()
        for (s in starterPack) if (s != me) weights[s] = STARTER_WEIGHT
        for ((author, n) in counts) {
            if (n >= MIN_FOLLOWERS_AMONG_FOLLOWS) weights[author] = maxOf(weights[author] ?: 0, n)
        }
        return weights
    }

    /**
     * Orders the For You candidates by what is popular in your network.
     *
     * Eligible posts keep every earlier rule (starter pack, follow-of-follow authors followed by at least
     * [MIN_FOLLOWERS_AMONG_FOLLOWS] of your follows, readable text, no replies, never your own, at most
     * [MAX_POSTS_PER_AUTHOR] per author). A post's score is
     *
     *     decay(age) * (1 + engagement) * (1 + AUTHOR_BOOST * (authorWeight - 1))
     *
     * where engagement counts likes (1), reposts (2) and verified tips (3) made by people within two steps of you
     * (your follows and the people they follow; never you, never anyone outside), each person and kind once per post.
     * See [Popularity] for the decay. Per author the best [MAX_POSTS_PER_AUTHOR] by score are kept; the list is
     * ordered by score, then author weight, then newest.
     *
     * @param engagement likes, reposts and verified tips seen for each post id (any author of the interaction)
     * @param nowSeconds the clock for the decay; defaults to the newest candidate so the order does not depend on it in tests
     */
    fun rank(
        posts: List<FeedPost>,
        starterPack: Collection<String>,
        follows: Set<String>,
        followLists: Map<String, Set<String>>,
        me: String?,
        engagement: Map<String, List<Engagement>> = emptyMap(),
        nowSeconds: Long? = null
    ): List<FeedPost> {
        val weights = authorWeights(starterPack, follows, followLists, me)
        val network = Popularity.network(follows, followLists, me)
        val now = nowSeconds ?: (posts.maxOfOrNull { it.createdAt.toLong() } ?: 0L)
        val eligible = posts
            .asSequence()
            .filter { it.pubkey in weights && !it.isReply }
            .filter { PostFilter.isReadable(it.text) }
            .distinctBy { it.id }
            .toList()
        val scored = eligible.associateWith { p ->
            Popularity.score(
                ageSeconds = now - p.createdAt,
                engagement = Popularity.engagementPoints(engagement[p.id].orEmpty(), network),
                authorWeight = weights[p.pubkey] ?: STARTER_WEIGHT
            )
        }
        val best = eligible
            .sortedWith(compareByDescending<FeedPost> { scored[it] ?: 0.0 }.thenByDescending { it.createdAt })
            .let { PostFilter.capPerAuthor(it, MAX_POSTS_PER_AUTHOR) }
        return best.sortedWith(
            compareByDescending<FeedPost> { scored[it] ?: 0.0 }
                .thenByDescending { weights[it.pubkey] ?: 0 }
                .thenByDescending { it.createdAt }
        )
    }

    /** Follow-of-follow suggestions for Search: the best-supported authors you do not follow yet. */
    fun suggestions(
        follows: Set<String>,
        followLists: Map<String, Set<String>>,
        me: String?,
        limit: Int = 3
    ): List<String> =
        authorWeights(emptyList(), follows, followLists, me).entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(limit)
            .map { it.key }
}

/** What the status line under one of your own posts says. */
enum class PostStatusKind { NONE, WAITING, VIA_NEARBY, WAITING_FOR_PHOTO }

/** Maps outbox state to the status line under an own post. */
object OutboxStatus {
    /**
     * @param pending the outbox row for the post, or null when it is not in the outbox (posted)
     * @param waitingForPhoto true when the post has a photo that is not uploaded yet
     */
    fun statusFor(pending: PendingPublish?, waitingForPhoto: Boolean = false): PostStatusKind = when {
        waitingForPhoto -> PostStatusKind.WAITING_FOR_PHOTO
        pending == null -> PostStatusKind.NONE
        pending.heldConflict -> PostStatusKind.NONE // a held profile edit is not a post
        pending.sentViaGateway -> PostStatusKind.VIA_NEARBY
        pending.acceptedRelays.isNotEmpty() -> PostStatusKind.NONE // a relay has it
        else -> PostStatusKind.WAITING
    }
}

/** Tip totals on posts. Only verified receipts count. */
object TipTotals {
    /** One tip receipt as the feed knows it. */
    data class Receipt(val postId: String, val amountSompi: Long, val verified: Boolean)

    /** Sum of verified receipts per post. Unverified receipts add nothing. Overflow-safe: a post total saturates. */
    fun perPost(receipts: List<Receipt>): Map<String, Long> {
        val out = HashMap<String, Long>()
        for (r in receipts) {
            if (!r.verified || r.amountSompi <= 0) continue
            val prev = out[r.postId] ?: 0L
            out[r.postId] = if (prev > Long.MAX_VALUE - r.amountSompi) Long.MAX_VALUE else prev + r.amountSompi
        }
        return out
    }

    /** "12.5" style text for a total in sompi, up to two decimals, no trailing zeros ("0" for none). */
    fun text(sompi: Long): String {
        val whole = sompi / 100_000_000L
        val hundredths = ((sompi % 100_000_000L) / 1_000_000L).toInt()
        return when {
            hundredths == 0 -> whole.toString()
            hundredths % 10 == 0 -> "$whole.${hundredths / 10}"
            else -> "$whole.${hundredths.toString().padStart(2, '0')}"
        }
    }
}

/** The "New posts" pill: posts that arrived after the list on screen was built. */
object NewPostsLogic {
    /** Live posts that are not on screen and are newer than the newest one on screen. */
    fun newCount(onScreen: List<FeedPost>, live: List<FeedPost>): Int {
        if (onScreen.isEmpty()) return 0
        val ids = onScreen.mapTo(HashSet()) { it.id }
        val newestShown = onScreen.maxOf { it.createdAt }
        return live.count { it.id !in ids && it.createdAt > newestShown }
    }
}

/**
 * Paging state and pure page-building rules for loading older Home posts.
 * Guarantees at most one page request in flight and stops when a page brings nothing new.
 */
class HomePager {
    private val activeToken = AtomicReference<Any?>(null)
    private val generation = AtomicInteger(0)

    private val _loadingMore = MutableStateFlow(false)
    val loadingMore: StateFlow<Boolean> = _loadingMore

    private val _hasMore = MutableStateFlow(true)
    val hasMore: StateFlow<Boolean> = _hasMore

    /**
     * Loads one older page using `until = nextUntil(shown)`.
     * Returns the newly accepted posts (filtered, de-duplicated, and capped per author for this page),
     * or an empty list if skipped (already in flight, exhausted, empty list) or if the page brought nothing new.
     */
    suspend fun loadNextPage(
        shown: List<FeedPost>,
        existingIds: Set<String>,
        perAuthorCap: Int,
        fetch: suspend (until: Int) -> List<FeedPost>,
        onPage: (List<FeedPost>) -> Unit
    ): List<FeedPost> {
        if (shown.isEmpty() || !_hasMore.value) return emptyList()
        val until = nextUntil(shown) ?: run {
            _hasMore.value = false
            return emptyList()
        }
        val token = Any()
        if (!activeToken.compareAndSet(null, token)) return emptyList()
        val gen = generation.get()
        _loadingMore.value = true
        try {
            val candidates = fetch(until)
            if (generation.get() != gen) return emptyList()
            val page = preparePage(
                candidates = candidates,
                existingIds = existingIds,
                perAuthorCap = perAuthorCap,
                until = until
            )
            if (generation.get() != gen) return emptyList()
            if (page.isEmpty()) {
                _hasMore.value = false
            } else {
                onPage(page)
            }
            return page
        } finally {
            if (activeToken.compareAndSet(token, null)) {
                _loadingMore.value = false
            }
        }
    }

    /** Cancels in-flight tracking without clearing [hasMore] (e.g. when Home leaves the screen). */
    fun cancelInFlight() {
        generation.incrementAndGet()
        activeToken.set(null)
        _loadingMore.value = false
    }

    /** Marks the feed as exhausted so no further pages are requested until reset. */
    fun markExhausted() {
        _hasMore.value = false
    }

    /** Re-enables paging after follow list changes without discarding already loaded pages. */
    fun allowMore() {
        _hasMore.value = true
    }

    /** Full reset for pull-to-refresh, account switch, or wipe. */
    fun reset() {
        generation.incrementAndGet()
        activeToken.set(null)
        _hasMore.value = true
        _loadingMore.value = false
    }

    companion object {
        const val DEFAULT_PREFETCH_DISTANCE = 5

        /** `until` timestamp for the next older page: oldest shown post's timestamp minus 1, or null if none. */
        fun nextUntil(posts: List<FeedPost>): Int? {
            val oldest = posts.minOfOrNull { it.sortTime } ?: return null
            return (oldest - 1).takeIf { it > 0 }
        }

        /**
         * Filters, de-duplicates against [existingIds] and within the page, sorts newest-first,
         * and applies [perAuthorCap] to this page alone.
         */
        fun preparePage(
            candidates: List<FeedPost>,
            existingIds: Set<String>,
            perAuthorCap: Int,
            until: Int? = null
        ): List<FeedPost> {
            if (perAuthorCap <= 0) return emptyList()
            val filtered = candidates
                .asSequence()
                .filter { !it.isReply && it.createdAt > 0 && it.text.isNotBlank() }
                .filter { PostFilter.isReadable(it.text) }
                .filter { until == null || it.sortTime <= until }
                .filter { it.id !in existingIds }
                .sortedByDescending { it.sortTime }
                .distinctBy { it.id }
                .toList()
            return PostFilter.capPerAuthor(filtered, perAuthorCap)
        }

        /** Appends posts from [older] whose ids are not already in [shown], preserving [shown] order. */
        fun appendUnique(shown: List<FeedPost>, older: List<FeedPost>): List<FeedPost> {
            if (older.isEmpty()) return shown
            val seen = shown.mapTo(HashSet(shown.size)) { it.id }
            val extra = older.filter { seen.add(it.id) }
            return if (extra.isEmpty()) shown else shown + extra
        }

        /** True when [lastVisibleIndex] is within [prefetchDistance] items of the end of a non-empty list. */
        fun shouldTriggerLoadMore(
            lastVisibleIndex: Int,
            totalItems: Int,
            prefetchDistance: Int = DEFAULT_PREFETCH_DISTANCE
        ): Boolean {
            if (totalItems <= 0 || lastVisibleIndex < 0) return false
            return lastVisibleIndex >= totalItems - 1 - prefetchDistance
        }
    }
}
