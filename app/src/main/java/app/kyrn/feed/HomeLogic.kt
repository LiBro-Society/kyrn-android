package app.kyrn.feed

import app.kyrn.feed.FeedDatabase.PendingPublish
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

enum class EngagementKind { LIKE, REPOST, TIP }

data class Engagement(val actor: String, val kind: EngagementKind)

object Popularity {
    const val HALF_LIFE_SECONDS = 12 * 3600L

    const val LIKE_POINTS = 1
    const val REPOST_POINTS = 2
    const val TIP_POINTS = 3

    const val AUTHOR_BOOST = 0.25

    fun decay(ageSeconds: Long, halfLifeHours: Double = HALF_LIFE_SECONDS / 3600.0): Double {
        val halfLifeSec = (halfLifeHours.coerceIn(2.0, 72.0)) * 3600.0
        return 0.5.pow(maxOf(0L, ageSeconds).toDouble() / halfLifeSec)
    }

    fun network(follows: Set<String>, followLists: Map<String, Set<String>>, me: String?): Set<String> {
        val out = HashSet<String>(follows)
        for (f in follows) out += followLists[f].orEmpty()
        if (me != null) out.remove(me)
        return out
    }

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

    fun score(
        ageSeconds: Long,
        engagement: Int,
        authorWeight: Int,
        halfLifeHours: Double = HALF_LIFE_SECONDS / 3600.0
    ): Double =
        decay(ageSeconds, halfLifeHours) * (1 + engagement) * (1 + AUTHOR_BOOST * (maxOf(1, authorWeight) - 1))
}

object ForYouRanker {
    const val MIN_FOLLOWERS_AMONG_FOLLOWS = 2
    const val MAX_POSTS_PER_AUTHOR = 3

    internal const val STARTER_WEIGHT = 1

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

    fun rank(
        posts: List<FeedPost>,
        starterPack: Collection<String>,
        follows: Set<String>,
        followLists: Map<String, Set<String>>,
        me: String?,
        engagement: Map<String, List<Engagement>> = emptyMap(),
        nowSeconds: Long? = null,
        personalSignals: PersonalSignals = PersonalSignals.EMPTY,
        discoveryAuthors: Collection<String> = emptyList(),
        tuning: FeedTuning = FeedTuning.DEFAULT
    ): List<FeedPost> {
        val normMe = me?.trim()?.lowercase(Locale.ROOT)
        val muted = personalSignals.mutedAuthors
        val baseWeights = authorWeights(starterPack, follows, followLists, normMe)
        val network = Popularity.network(follows, followLists, normMe)

        val weights = HashMap<String, Int>(baseWeights)
        val normDiscovery = discoveryAuthors.asSequence()
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() && it != normMe && it !in muted }
            .toSet()
        for (d in normDiscovery) {
            weights.putIfAbsent(d, STARTER_WEIGHT)
        }
        for ((author, counts) in personalSignals.authorSignals) {
            val normAuthor = author.trim().lowercase(Locale.ROOT)
            if (normAuthor == normMe || normAuthor in muted || normAuthor in follows) continue
            if (positiveScore(counts, tuning) > 0.0) {
                weights.putIfAbsent(normAuthor, STARTER_WEIGHT)
            }
        }
        muted.forEach { weights.remove(it) }

        val now = nowSeconds ?: (posts.maxOfOrNull { it.createdAt.toLong() } ?: 0L)
        val eligible = posts
            .asSequence()
            .filter { p ->
                val pk = p.pubkey.trim().lowercase(Locale.ROOT)
                pk != normMe && pk !in muted && pk in weights && !p.isReply
            }
            .filter { PostFilter.isReadable(it.text) }
            .distinctBy { it.id }
            .toList()

        val hasPersonal = !personalSignals.isEmpty() || personalSignals.preferredLanguage != null
        val scored = eligible.associateWith { p ->
            val pk = p.pubkey.trim().lowercase(Locale.ROOT)
            val base = Popularity.score(
                ageSeconds = now - p.createdAt,
                engagement = Popularity.engagementPoints(engagement[p.id].orEmpty(), network),
                authorWeight = weights[pk] ?: STARTER_WEIGHT,
                halfLifeHours = tuning.halfLifeHours
            )
            val mult = if (hasPersonal) personalMultiplier(p, pk, personalSignals, tuning) else 1.0
            val total = base * mult
            if (total.isFinite()) total else 0.0
        }

        val best = eligible
            .sortedWith(compareByDescending<FeedPost> { scored[it] ?: 0.0 }.thenByDescending { it.createdAt })
            .let { PostFilter.capPerAuthor(it, MAX_POSTS_PER_AUTHOR) }
        val ordered = best.sortedWith(
            compareByDescending<FeedPost> { scored[it] ?: 0.0 }
                .thenByDescending { weights[it.pubkey.trim().lowercase(Locale.ROOT)] ?: 0 }
                .thenByDescending { it.createdAt }
        )

        if (normDiscovery.isEmpty() && !hasPersonal) return ordered
        return mixDiscovery(
            ordered = ordered,
            isDiscovery = { p ->
                val pk = p.pubkey.trim().lowercase(Locale.ROOT)
                pk !in network && (pk in normDiscovery || pk !in personalSignals.authorSignals)
            },
            discoveryShare = tuning.discoveryShare
        )
    }

    private fun positiveScore(counts: SignalCounts, tuning: FeedTuning): Double =
        counts.likes * tuning.likeWeight +
            counts.replies * tuning.replyWeight +
            counts.reposts * tuning.repostWeight +
            counts.tips * tuning.tipWeight +
            counts.opens * tuning.openWeight

    internal fun personalMultiplier(
        post: FeedPost,
        normPubkey: String,
        signals: PersonalSignals,
        tuning: FeedTuning
    ): Double {
        var mult = 1.0

        val authorSig = signals.authorSignals[normPubkey]
        if (authorSig != null) {
            val pos = positiveScore(authorSig, tuning)
            if (pos > 0.0) {
                mult *= 1.0 + 0.35 * ln(1.0 + pos)
            } else if (authorSig.scrollPasts >= 3 && tuning.scrollPastPenalty > 0.0) {
                val excess = minOf(authorSig.scrollPasts - 2, 10)
                mult /= 1.0 + tuning.scrollPastPenalty * excess
            }
        }

        val hashtags = ForYouTopics.extractHashtags(post.text)
        if (hashtags.isNotEmpty()) {
            val followedHits = hashtags.count { it in signals.followedTopics }
            if (followedHits > 0) {
                mult *= 1.0 + minOf(followedHits, 2) * tuning.topicBoost
            }
            var topicPos = 0.0
            for (tag in hashtags) {
                val ts = signals.topicSignals[tag] ?: continue
                topicPos += positiveScore(ts, tuning)
            }
            if (topicPos > 0.0) {
                mult *= 1.0 + minOf(1.0, 0.20 * ln(1.0 + topicPos))
            }
        }

        val prefLang = signals.preferredLanguage
        if (!prefLang.isNullOrBlank() && tuning.languageBoost > 0.0) {
            val detected = ForYouTopics.detectLanguageHint(post.text)
            if (detected == prefLang) {
                mult *= 1.0 + tuning.languageBoost
            }
        }

        val showLessMatch = normPubkey in signals.showLessAuthors ||
            hashtags.any { it in signals.showLessTopics }
        if (showLessMatch) {
            mult *= (1.0 - tuning.showLessPenalty).coerceIn(0.05, 0.80)
        }

        return mult.coerceIn(0.10, 4.0)
    }

    internal fun mixDiscovery(
        ordered: List<FeedPost>,
        isDiscovery: (FeedPost) -> Boolean,
        discoveryShare: Double
    ): List<FeedPost> {
        if (ordered.size < 2) return ordered
        val discovery = ArrayDeque<FeedPost>()
        val main = ArrayDeque<FeedPost>()
        for (p in ordered) {
            if (isDiscovery(p)) discovery.addLast(p) else main.addLast(p)
        }
        if (discovery.isEmpty() || main.isEmpty()) return ordered

        val stride = (1.0 / discoveryShare.coerceIn(FeedTuningConfig.MIN_DISCOVERY_SHARE, FeedTuningConfig.MAX_DISCOVERY_SHARE))
            .roundToInt()
            .coerceIn(2, 5)
        val out = ArrayList<FeedPost>(ordered.size)
        var slot = 0
        while (main.isNotEmpty() || discovery.isNotEmpty()) {
            val wantDiscovery = (slot + 1) % stride == 0
            if (wantDiscovery && discovery.isNotEmpty()) {
                out.add(discovery.removeFirst())
            } else if (main.isNotEmpty()) {
                out.add(main.removeFirst())
            } else {
                out.add(discovery.removeFirst())
            }
            slot++
        }
        return out
    }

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

enum class PostStatusKind { NONE, WAITING, VIA_NEARBY, WAITING_FOR_PHOTO }

object OutboxStatus {
    fun statusFor(
        pending: PendingPublish?,
        waitingForPhoto: Boolean = false,
        isNearby: Boolean = false
    ): PostStatusKind = when {
        waitingForPhoto -> PostStatusKind.WAITING_FOR_PHOTO
        pending == null -> PostStatusKind.NONE
        pending.heldConflict -> PostStatusKind.NONE
        pending.sentViaGateway -> PostStatusKind.VIA_NEARBY
        pending.acceptedRelays.isNotEmpty() -> PostStatusKind.NONE
        isNearby -> PostStatusKind.NONE
        else -> PostStatusKind.WAITING
    }
}

object TipTotals {
    data class Receipt(val postId: String, val amountSompi: Long, val verified: Boolean)

    fun perPost(receipts: List<Receipt>): Map<String, Long> {
        val out = HashMap<String, Long>()
        for (r in receipts) {
            if (!r.verified || r.amountSompi <= 0) continue
            val prev = out[r.postId] ?: 0L
            out[r.postId] = if (prev > Long.MAX_VALUE - r.amountSompi) Long.MAX_VALUE else prev + r.amountSompi
        }
        return out
    }

    fun showsCount(baseTipCount: Int): Boolean = baseTipCount > 0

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

object NewPostsLogic {
    fun newCount(onScreen: List<FeedPost>, live: List<FeedPost>): Int {
        if (onScreen.isEmpty()) return 0
        val ids = onScreen.mapTo(HashSet()) { it.id }
        val newestShown = onScreen.maxOf { it.createdAt }
        return live.count { it.id !in ids && it.createdAt > newestShown }
    }
}

class HomePager {
    private val activeToken = AtomicReference<Any?>(null)
    private val generation = AtomicInteger(0)

    private val _loadingMore = MutableStateFlow(false)
    val loadingMore: StateFlow<Boolean> = _loadingMore

    private val _hasMore = MutableStateFlow(true)
    val hasMore: StateFlow<Boolean> = _hasMore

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

    fun cancelInFlight() {
        generation.incrementAndGet()
        activeToken.set(null)
        _loadingMore.value = false
    }

    fun markExhausted() {
        _hasMore.value = false
    }

    fun allowMore() {
        _hasMore.value = true
    }

    fun reset() {
        generation.incrementAndGet()
        activeToken.set(null)
        _hasMore.value = true
        _loadingMore.value = false
    }

    companion object {
        const val DEFAULT_PREFETCH_DISTANCE = 5

        fun nextUntil(posts: List<FeedPost>): Int? {
            val oldest = posts.minOfOrNull { it.sortTime } ?: return null
            return (oldest - 1).takeIf { it > 0 }
        }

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

        fun appendUnique(shown: List<FeedPost>, older: List<FeedPost>): List<FeedPost> {
            if (older.isEmpty()) return shown
            val seen = shown.mapTo(HashSet(shown.size)) { it.id }
            val extra = older.filter { seen.add(it.id) }
            return if (extra.isEmpty()) shown else shown + extra
        }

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
