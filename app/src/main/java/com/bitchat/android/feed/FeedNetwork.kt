package com.bitchat.android.feed

import android.content.Context
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrFilter
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.nostr.NostrRelayManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** One verified text note or reply ready to show. */
data class FeedPost(
    val id: String,
    val pubkey: String,
    val createdAt: Int,
    val text: String,
    val replyToId: String? = null,
    val rootId: String? = null,
    val replyToPubkey: String? = null,
    val repostedByPubkey: String? = null,
    val repostedAt: Int? = null
) {
    val isReply: Boolean get() = replyToId != null
    val sortTime: Int get() = maxOf(createdAt, repostedAt ?: 0)
}

/** Result of looking up someone's newest profile on the feed relays. */
data class ProfileFetch(
    /** Newest verified kind 0, or null if none was found. */
    val event: NostrEvent?,
    /** Number of different verified versions seen (newest wins). */
    val versionsSeen: Int,
    /** Target relays that were connected when the wait ended. */
    val relaysConnected: Int,
    /** Number of target relays that returned EOSE. */
    val eoseReceived: Int = 0
) {
    val failed: Boolean get() = event == null && relaysConnected == 0 && eoseReceived == 0
}

enum class FollowResult {
    UPDATED,
    CHECKING,
    FAILED,
    INVALID_KEY
}

/**
 * All network use of the feed. Every call passes an explicit relay list so feed traffic uses only the feed relay pool.
 * Subscriptions use the owner tag [OWNER] so they can all be closed together.
 */
object FeedNetwork {
    const val OWNER = "feed"

    /** Shared pool of default feed relays. */
    val relays: List<String> get() = NostrRelayManager.defaultRelays()

    /** Index/directory relays consulted alongside [relays] for kind-0 profile metadata lookups. */
    val directoryRelays: List<String> = listOf("wss://purplepag.es")

    val profileRelays: List<String> get() = (relays + directoryRelays).distinct()

    /**
     * Pool relays selected by active health scoring: best 4 scoring relays once initial checks
     * finish, all 8 on cold start, never relays with 3 consecutive failures.
     */
    internal fun chosenPoolRelays(context: Context? = appContext): List<String> {
        context?.let { com.bitchat.android.nostr.RelayHealth.shared.ensureLoaded(it.applicationContext) }
        return com.bitchat.android.nostr.RelayHealth.shared.chooseRelays(relays)
    }

    private fun profileRelaysForRead(context: Context? = appContext): List<String> =
        (chosenPoolRelays(context) + directoryRelays).distinct()

    val STARTER_FOLLOWS: List<String> get() = StarterPacks.currentStarterFollows(appContext)

    internal const val READ_EOSE_QUORUM = 2
    internal const val READ_DONE_TIMEOUT_MS = 2_500L

    /**
     * Tracks completion of a multi-relay read: finishes as soon as [eoseQuorum] distinct relays
     * send EOSE, [completeEarly] is called, or [timeoutMs] elapses — whichever comes first.
     */
    internal class ReadDoneTracker(
        private val eoseQuorum: Int = READ_EOSE_QUORUM
    ) {
        private val eoseRelays = ConcurrentHashMap.newKeySet<String>()
        private val done = CompletableDeferred<Unit>()

        fun onEose(relayUrl: String) {
            val normalized = Nip65RelayList.normalizeRelayUrl(relayUrl)
                ?: relayUrl.trim().lowercase().trimEnd('/')
            if (normalized.isEmpty()) return
            eoseRelays.add(normalized)
            if (eoseQuorum <= 0 || eoseRelays.size >= eoseQuorum) {
                done.complete(Unit)
            }
        }

        fun completeEarly() {
            done.complete(Unit)
        }

        fun eoseCount(): Int = eoseRelays.size

        fun eoseRelayUrls(): Set<String> = eoseRelays.toSet()

        suspend fun awaitDone(timeoutMs: Long = READ_DONE_TIMEOUT_MS): Boolean {
            if (eoseQuorum <= 0 || eoseRelays.size >= eoseQuorum) return true
            if (timeoutMs <= 0L) return done.isCompleted
            return withTimeoutOrNull(timeoutMs) {
                done.await()
                true
            } ?: false
        }
    }

    internal fun readQuorumFor(targetRelays: Collection<String>): Int =
        minOf(READ_EOSE_QUORUM, targetRelays.size)

    internal fun homePerAuthorCap(followCount: Int): Int =
        (MAX_POSTS / maxOf(followCount, 1)).coerceIn(MIN_POSTS_PER_AUTHOR, MAX_POSTS_PER_AUTHOR)

    internal fun homeRequestLimit(followCount: Int): Int =
        if (followCount < LOW_FOLLOWS_THRESHOLD) HOME_LIMIT_LOW_FOLLOWS else HOME_LIMIT

    private fun currentHomePerAuthorCap(): Int = homePerAuthorCap(_follows.value.size)

    private fun homeAuthors(follows: Set<String> = _follows.value): List<String> {
        val me = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
        return (follows + listOfNotNull(me))
            .map { it.trim().lowercase() }
            .filter { HEX64.matches(it) }
            .distinct()
            .take(200)
    }

    internal fun buildHomeFilter(
        authors: List<String>,
        limit: Int,
        until: Int? = null
    ): NostrFilter = if (authors.isNotEmpty()) {
        NostrFilter(
            authors = authors,
            kinds = listOf(NostrKind.TEXT_NOTE, NostrKind.REPOST, NostrKind.GENERIC_REPOST),
            until = until,
            limit = limit
        )
    } else {
        NostrFilter(
            kinds = listOf(NostrKind.TEXT_NOTE),
            until = until,
            limit = limit
        )
    }

    private const val HOME_LIMIT = 50
    private const val HOME_LIMIT_LOW_FOLLOWS = 100
    private const val HOME_PAGE_LIMIT = 50
    private const val LOW_FOLLOWS_THRESHOLD = 50
    private const val THREAD_WINDOW_MS = 20_000L
    private const val MAX_POSTS = 100
    private const val MAX_NEARBY_POSTS = 100
    private const val MAX_NEARBY_PER_AUTHOR = 5
    private const val MAX_NEARBY_REPLIES = 200
    private const val MAX_NEARBY_REPLIES_PER_AUTHOR = 15
    private const val MAX_OLDER_POSTS = 500
    private const val MIN_POSTS_PER_AUTHOR = 3
    private const val MAX_POSTS_PER_AUTHOR = 10
    private const val MAX_SEEN_IDS = 2_000
    private const val MAX_PENDING_VERIFY = 300
    private const val MAX_PROFILES = 500
    private const val FUTURE_SLACK_SECONDS = 300
    private const val MAX_TEXT_CHARS = 700
    private const val PROFILE_BATCH = 40
    private const val PROFILE_RETRY_COOLDOWN_MS = 60_000L
    private const val PROFILE_REFRESH_TTL_MS = 5 * 60_000L
    private const val FEED_PULL_LOOKBACK_SECONDS = 6L * 3600L
    private const val MAX_QUOTED_POSTS = 200
    private const val QUOTED_BATCH = 30
    private const val QUOTED_RETRY_COOLDOWN_MS = 60_000L
    private const val OUTBOX_FLUSH_COOLDOWN_MS = 10_000L
    private const val MAX_PENDING_DELETIONS = 500
    private const val MAX_PENDING_DELETION_ACTORS = 8
    private const val MAX_PENDING_DELETIONS_PER_EVENT = 50

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, _ -> }
    )

    private val postsStateLock = Any()
    private val pendingDeletionsLock = Any()
    private val pendingDeletions = LinkedHashMap<String, MutableSet<String>>()
    private var homeHeadPosts: List<FeedPost> = emptyList()
    private val _homeOlderPosts = MutableStateFlow<List<FeedPost>>(emptyList())
    val homeOlderPosts: StateFlow<List<FeedPost>> = _homeOlderPosts

    private val _posts = MutableStateFlow<List<FeedPost>>(emptyList())
    val posts: StateFlow<List<FeedPost>> = _posts

    private val _nearbyPosts = MutableStateFlow<List<FeedPost>>(emptyList())
    /** Signed kind-1 root posts received over the local nearby mesh (persisted up to 7 days). */
    val nearbyPosts: StateFlow<List<FeedPost>> = _nearbyPosts

    private val _nearbyReplies = MutableStateFlow<List<FeedPost>>(emptyList())
    /** Signed kind-1 replies received over the local nearby mesh (persisted up to 7 days). */
    val nearbyReplies: StateFlow<List<FeedPost>> = _nearbyReplies

    private val _profiles = MutableStateFlow<Map<String, ProfileData>>(emptyMap())
    /** Verified profiles of authors seen in the feed (memory + SQLite backed). */
    val profiles: StateFlow<Map<String, ProfileData>> = _profiles

    private val _quotedPosts = MutableStateFlow<Map<String, FeedPost>>(emptyMap())
    /** Verified quoted kind-1 posts resolved for inline quote cards (bounded to [MAX_QUOTED_POSTS]). */
    val quotedPosts: StateFlow<Map<String, FeedPost>> = _quotedPosts

    private val _follows = MutableStateFlow<Set<String>>(emptySet())
    val follows: StateFlow<Set<String>> = _follows

    private val _followSyncing = MutableStateFlow(false)
    val followSyncing: StateFlow<Boolean> = _followSyncing

    private val _followError = MutableStateFlow<String?>(null)
    val followError: StateFlow<String?> = _followError

    private val _stats = MutableStateFlow<Map<String, FeedDatabase.PostStats>>(emptyMap())
    val stats: StateFlow<Map<String, FeedDatabase.PostStats>> = _stats

    private val _threadReplies = MutableStateFlow<List<FeedPost>>(emptyList())
    val threadReplies: StateFlow<List<FeedPost>> = _threadReplies

    private val _deletedPostIds = MutableStateFlow<Set<String>>(emptySet())
    val deletedPostIds: StateFlow<Set<String>> = _deletedPostIds

    private val _alerts = MutableStateFlow<List<FeedDatabase.FeedAlert>>(emptyList())
    val alerts: StateFlow<List<FeedDatabase.FeedAlert>> = _alerts

    private val _homeLoading = MutableStateFlow(false)
    val homeLoading: StateFlow<Boolean> = _homeLoading

    private val homePager = HomePager()
    val homeLoadingMore: StateFlow<Boolean> = homePager.loadingMore
    val homeHasMore: StateFlow<Boolean> = homePager.hasMore

    private val _threadLoading = MutableStateFlow(false)
    val threadLoading: StateFlow<Boolean> = _threadLoading

    private val _alertsLoading = MutableStateFlow(false)
    val alertsLoading: StateFlow<Boolean> = _alertsLoading

    private val _profileConflict = MutableStateFlow<FeedDatabase.PendingPublish?>(null)
    val profileConflict: StateFlow<FeedDatabase.PendingPublish?> = _profileConflict

    private val _pendingPublishes = MutableStateFlow<List<FeedDatabase.PendingPublish>>(emptyList())
    val pendingPublishes: StateFlow<List<FeedDatabase.PendingPublish>> = _pendingPublishes

    private val flushMutex = Mutex()

    private val seenIds = ConcurrentHashMap.newKeySet<String>()
    private val profileEvents = ConcurrentHashMap<String, NostrEvent>()
    private val profileAttemptedAtMs = ConcurrentHashMap<String, Long>()
    private val profileFetchedFromRelayAtMs = ConcurrentHashMap<String, Long>()
    private val quotedPostQueue = ConcurrentHashMap.newKeySet<String>()
    private val quotedAttemptedAtMs = ConcurrentHashMap<String, Long>()
    private val requestedFollowerChecks = ConcurrentHashMap.newKeySet<String>()
    private val relayLists = ConcurrentHashMap<String, List<Nip65RelayList.RelayEntry>>()
    private val requestedRelayLists = ConcurrentHashMap.newKeySet<String>()
    private val autoRelayListPublishedFor = ConcurrentHashMap.newKeySet<String>()
    private val pendingVerify = AtomicInteger(0)

    private val hydrated = AtomicBoolean(false)
    private val okListenerInstalled = AtomicBoolean(false)
    private val relayObserverInstalled = AtomicBoolean(false)
    private val recentOkAccepted = ConcurrentHashMap.newKeySet<String>()
    private val okWaiters = ConcurrentHashMap<String, AtomicBoolean>()
    private val lastFlushMs = ConcurrentHashMap<String, Long>()
    private val lastRelayErrors = ConcurrentHashMap<String, String>()
    @Volatile private var lastConnectedRelays: Set<String> = emptySet()

    @Volatile private var homeSubId: String? = null
    private var homeJob: Job? = null
    private var homeLoadMoreJob: Job? = null
    private var profileJob: Job? = null
    private var quotedPostsJob: Job? = null
    private var statsJob: Job? = null
    private var threadSubId: String? = null
    private var threadJob: Job? = null
    private var alertsSubId: String? = null
    private var alertsJob: Job? = null
    private val homeLock = Any()
    private val homeLoadMoreLock = Any()
    private val threadLock = Any()
    private val alertsLock = Any()
    private val contactsSyncMutex = Mutex()
    @Volatile internal var offlineForTests: Boolean = false
    @Volatile internal var fetchLatestProfileOverrideForTests: ((String) -> ProfileFetch)? = null
    @Volatile internal var fetchOlderHomePageOverrideForTests: (suspend (Int) -> List<FeedPost>)? = null
    private val tipVerifyLock = Any()

    private fun combineHomePages(head: List<FeedPost>, older: List<FeedPost>): List<FeedPost> {
        if (older.isEmpty()) return head
        val headIds = head.mapTo(HashSet(head.size)) { it.id }
        return head + older.filter { it.id !in headIds }
    }

    private val homePostBatchLock = Any()
    private val pendingHomePosts = ArrayList<FeedPost>()
    private var homePostFlushJob: Job? = null
    private const val HOME_POST_BATCH_MS = 120L

    private fun updateHomeHead(transform: (List<FeedPost>) -> List<FeedPost>) {
        synchronized(postsStateLock) {
            homeHeadPosts = transform(homeHeadPosts)
            _posts.value = combineHomePages(homeHeadPosts, _homeOlderPosts.value)
        }
    }

    /**
     * Coalesces bursts of incoming relay posts into a single sorted [_posts] emission every
     * [HOME_POST_BATCH_MS], while flushing immediately when the feed is currently empty so
     * first paint has zero artificial delay.
     */
    private fun enqueueHomePost(post: FeedPost) {
        _homeLoading.value = false
        val isFirst = synchronized(postsStateLock) { homeHeadPosts.isEmpty() }
        if (isFirst) {
            updateHomeHead { old ->
                val merged = old.filterNot { it.id == post.id } + post
                PostFilter.capPerAuthor(merged.sortedByDescending { it.sortTime }, currentHomePerAuthorCap()).take(MAX_POSTS)
            }
            return
        }
        synchronized(homePostBatchLock) {
            pendingHomePosts.add(post)
            if (homePostFlushJob?.isActive != true) {
                homePostFlushJob = scope.launch(Dispatchers.Default) {
                    delay(HOME_POST_BATCH_MS)
                    flushPendingHomePosts()
                }
            }
        }
    }

    private fun flushPendingHomePosts() {
        val batch = synchronized(homePostBatchLock) {
            if (pendingHomePosts.isEmpty()) return
            val copy = pendingHomePosts.toList()
            pendingHomePosts.clear()
            copy
        }
        updateHomeHead { old ->
            val byId = LinkedHashMap<String, FeedPost>(old.size + batch.size)
            for (p in old) byId[p.id] = p
            for (p in batch) {
                val existing = byId[p.id]
                // Prefer newer sortTime (e.g. a repost bumping an existing note) or keep first seen.
                if (existing == null || p.sortTime >= existing.sortTime) {
                    byId[p.id] = p
                }
            }
            PostFilter.capPerAuthor(
                byId.values.sortedByDescending { it.sortTime },
                currentHomePerAuthorCap()
            ).take(MAX_POSTS)
        }
    }

    private fun appendHomeOlderPage(page: List<FeedPost>): List<FeedPost> {
        if (page.isEmpty()) return emptyList()
        synchronized(postsStateLock) {
            val currentOlder = _homeOlderPosts.value
            val remainingCapacity = (MAX_OLDER_POSTS - currentOlder.size).coerceAtLeast(0)
            if (remainingCapacity == 0) return emptyList()
            val olderIds = currentOlder.mapTo(HashSet(currentOlder.size)) { it.id }
            val fresh = page.filter { olderIds.add(it.id) }.take(remainingCapacity)
            if (fresh.isEmpty()) return emptyList()
            val updatedOlder = currentOlder + fresh
            _homeOlderPosts.value = updatedOlder
            _posts.value = combineHomePages(homeHeadPosts, updatedOlder)
            return fresh
        }
    }

    private fun cancelHomeLoadMore(resetPaging: Boolean) {
        synchronized(homeLoadMoreLock) {
            homeLoadMoreJob?.cancel()
            homeLoadMoreJob = null
        }
        if (resetPaging) {
            synchronized(postsStateLock) {
                if (_homeOlderPosts.value.isNotEmpty()) {
                    _homeOlderPosts.value = emptyList()
                    _posts.value = homeHeadPosts
                }
            }
            homePager.reset()
        } else {
            homePager.cancelInFlight()
        }
    }

    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val HEX128 = Regex("^[0-9a-f]{128}$")

    private fun manager(context: Context, targetRelays: List<String> = relays): NostrRelayManager {
        val m = NostrRelayManager.getInstance(context)
        m.connect()
        m.connectToRelays(targetRelays)
        return m
    }

    /**
     * Extracts NIP-10 `(replyToId, rootId, replyToPubkey)` from `"e"` and `"p"` tags.
     */
    fun parseTags(ev: NostrEvent): Triple<String?, String?, String?> {
        val eTags = ev.tags.filter { it.size >= 2 && it[0] == "e" && it[1].isNotBlank() }
        val pTags = ev.tags.filter { it.size >= 2 && it[0] == "p" && it[1].isNotBlank() }
        val replyToPubkey = pTags.lastOrNull()?.get(1)?.lowercase()
        if (eTags.isEmpty()) return Triple(null, null, replyToPubkey)

        val markedRoot = eTags.firstOrNull { it.size >= 4 && it[3] == "root" }?.get(1)
        val markedReply = eTags.firstOrNull { it.size >= 4 && it[3] == "reply" }?.get(1)
        if (markedRoot != null || markedReply != null) {
            val root = markedRoot ?: markedReply!!
            val reply = markedReply ?: markedRoot!!
            return Triple(reply, root, replyToPubkey)
        }
        val nonMention = eTags.filter { it.size < 4 || it[3] != "mention" }
        if (nonMention.isEmpty()) return Triple(null, null, replyToPubkey)
        val root = nonMention.first()[1]
        val reply = nonMention.last()[1]
        return Triple(reply, root, replyToPubkey)
    }

    // ---------------------------------------------------------------- Hydration & Outbox

    /** Home and AppShell call this with the application context to hydrate SQLite cache and flush outbox. */
    fun attach(context: Context) {
        val app = context.applicationContext
        appContext = app
        ConnectionAdvisor.torEnabledProvider = {
            com.bitchat.android.net.TorPreferenceManager.modeFlow.value == com.bitchat.android.net.TorMode.ON
        }
        if (offlineForTests) return
        com.bitchat.android.nostr.RelayHealth.shared.attach(app)
        val relayManager = NostrRelayManager.getInstance(app)

        if (okListenerInstalled.compareAndSet(false, true)) {
            relayManager.addOkListener { relayUrl, eventId, accepted, message ->
                if (accepted) {
                    if (recentOkAccepted.size > 500) recentOkAccepted.clear()
                    recentOkAccepted.add(eventId)
                    okWaiters[eventId]?.set(true)
                    ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.FEED_RELAYS)
                    ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.MESSAGES)
                } else if (!FeedDatabase.isPermanentRelayRejection(message)) {
                    ConnectionAdvisor.recordFailure(
                        lane = ConnectionAdvisor.Lane.FEED_RELAYS,
                        anyRelayWorking = anyFeedRelayConnected(app)
                    ) { flushOutbox(app) }
                }
                try {
                    val db = FeedDatabase.getInstance(app)
                    db.recordRelayOk(eventId, relayUrl, accepted, message)
                    _pendingPublishes.value = db.getPendingPublishes()
                } catch (_: Exception) { }
            }
        }

        if (relayObserverInstalled.compareAndSet(false, true)) {
            scope.launch(Dispatchers.IO) {
                relayManager.relays.collect { statuses ->
                    val connected = statuses.filter { it.isConnected }.map { it.url }.toSet()
                    val feedRelaysSet = chosenPoolRelays().toSet()
                    val hadFeedRelay = lastConnectedRelays.any { it in feedRelaysSet }
                    val newlyConnected = connected - lastConnectedRelays
                    lastConnectedRelays = connected
                    val feedWorking = connected.any { it in feedRelaysSet }
                    if (newlyConnected.isNotEmpty()) {
                        flushOutbox(app)
                        if (!hadFeedRelay && feedWorking) {
                            if (!refreshHomeIfActive(app)) {
                                queueProfiles(_follows.value + _posts.value.map { it.pubkey })
                            }
                        } else if (newlyConnected.any { it in profileRelaysForRead() }) {
                            retryMissingProfiles()
                        }
                        if (!FeedAccount.state.value.createdHere && !FeedAccount.isFollowsSynced(app)) {
                            scope.launch(Dispatchers.IO) { syncOwnContactList(app) }
                        }
                        if (!FeedAccount.state.value.createdHere && !FeedAccount.isRelayListSynced(app)) {
                            FeedAccount.state.value.publicKeyHex?.let { myPub ->
                                scope.launch(Dispatchers.IO) { fetchRelayList(app, myPub) }
                            }
                        }
                    }
                    statuses.forEach { st ->
                        val err = st.lastError?.let { t -> t.message?.takeIf { it.isNotBlank() } ?: t.toString() }
                        if (!err.isNullOrBlank()) {
                            val prevErr = lastRelayErrors.put(st.url, err)
                            if (prevErr != err) {
                                ConnectionAdvisor.recordFailure(
                                    lane = ConnectionAdvisor.Lane.FEED_RELAYS,
                                    anyRelayWorking = feedWorking
                                ) {
                                    refreshHome(app)
                                    flushOutbox(app)
                                }
                            }
                        } else {
                            lastRelayErrors.remove(st.url)
                        }
                    }
                }
            }
        }

        if (hydrated.compareAndSet(false, true)) {
            scope.launch(Dispatchers.IO) {
                try {
                    FeedAccount.ensureInit(app)
                    val db = FeedDatabase.getInstance(app)
                    val storedFollows = db.getFollows()
                    val isCreatedHere = FeedAccount.state.value.createdHere
                    val followsSynced = FeedAccount.isFollowsSynced(app)
                    val initialStarter = StarterPacks.currentStarterFollows(app)
                    val resolvedFollows = when {
                        storedFollows.isNotEmpty() -> storedFollows
                        isCreatedHere -> {
                            db.setFollows(initialStarter)
                            initialStarter.toSet()
                        }
                        else -> emptySet()
                    }
                    _follows.value = resolvedFollows
                    if (homeSubId != null && resolvedFollows.isNotEmpty()) {
                        refreshHome(app)
                    }
                    if (isCreatedHere && !offlineForTests) {
                        scope.launch(Dispatchers.IO) { refreshStarterPackIfEligible(app) }
                    }
                    if (!isCreatedHere && !followsSynced) {
                        scope.launch(Dispatchers.IO) { syncOwnContactList(app) }
                    }
                    if (!isCreatedHere && !FeedAccount.isRelayListSynced(app)) {
                        FeedAccount.state.value.publicKeyHex?.let { myPub ->
                            scope.launch(Dispatchers.IO) { fetchRelayList(app, myPub) }
                        }
                    }

                    val cachedProfiles = db.getAllProfiles()
                    if (cachedProfiles.isNotEmpty()) {
                        val parsedMap = HashMap<String, ProfileData>(cachedProfiles.size)
                        cachedProfiles.forEach { (pub, ev) ->
                            val winner = profileEvents.compute(pub) { _, cur -> ProfileVerifier.newer(cur, ev) } ?: ev
                            ProfileMetadata.parse(winner.content)?.let { parsedMap[pub] = it }
                        }
                        if (parsedMap.isNotEmpty()) {
                            _profiles.update { cur -> parsedMap + cur }
                        }
                    }

                    val deletedIds = db.getDeletedPostIds()
                    if (deletedIds.isNotEmpty()) {
                        _deletedPostIds.update { it + deletedIds }
                    }

                    val cachedPosts = db.getCachedPosts(MAX_POSTS)
                    if (cachedPosts.isNotEmpty()) {
                        seenIds.addAll(cachedPosts.map { it.id })
                        val cap = homePerAuthorCap(resolvedFollows.size)
                        updateHomeHead { cur ->
                            PostFilter.capPerAuthor(
                                (cur + cachedPosts).distinctBy { it.id }.sortedByDescending { it.createdAt },
                                cap
                            ).take(MAX_POSTS)
                        }
                        refreshStatsLocked(app, _posts.value.map { it.id })
                    }

                    val cachedNearby = db.getNearbyPosts(limit = MAX_NEARBY_POSTS)
                    if (cachedNearby.isNotEmpty()) {
                        _nearbyPosts.value = cachedNearby
                        refreshStatsLocked(app, cachedNearby.map { it.id })
                    }

                    val cachedNearbyReplies = db.getAllNearbyReplies(limit = MAX_NEARBY_REPLIES)
                    if (cachedNearbyReplies.isNotEmpty()) {
                        _nearbyReplies.value = capNearbyReplies(cachedNearbyReplies)
                        refreshStatsLocked(
                            app,
                            cachedNearbyReplies.flatMap { listOfNotNull(it.rootId, it.replyToId, it.id) }.distinct()
                        )
                    }

                    queueProfiles(
                        resolvedFollows +
                            cachedPosts.map { it.pubkey } +
                            cachedNearby.map { it.pubkey } +
                            cachedNearbyReplies.map { it.pubkey }
                    )

                    _alerts.value = db.getAlerts()
                    db.getAllRelayLists().forEach { (pk, ev) ->
                        relayLists[pk] = Nip65RelayList.parse(ev)
                    }
                    val initialPending = db.getPendingPublishes()
                    _pendingPublishes.value = initialPending
                    initialPending.firstOrNull { it.heldConflict }?.let { _profileConflict.value = it }
                } catch (_: Exception) { }
                flushOutbox(app)
            }
        }
    }

    internal fun checkPendingProfileConflict(
        context: Context,
        item: FeedDatabase.PendingPublish,
        serverEvent: NostrEvent?
    ): Boolean {
        if (item.event.kind != NostrKind.METADATA) return false
        if (serverEvent == null || serverEvent.id == item.event.id) return false
        if (serverEvent.createdAt <= item.baseCreatedAt) return false
        val db = FeedDatabase.getInstance(context)
        try {
            db.markProfileConflict(item.event.id, serverEvent)
            db.putProfileIfNewer(serverEvent)
        } catch (_: Exception) { }
        _profileConflict.value = item.copy(heldConflict = true, serverEvent = serverEvent)
        return true
    }

    fun resolveProfileConflict(context: Context, keepLocal: Boolean) {
        val conflict = _profileConflict.value ?: return
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            val db = FeedDatabase.getInstance(app)
            val serverEv = conflict.serverEvent
            if (!keepLocal) {
                try { db.clearPendingPublish(conflict.event.id) } catch (_: Exception) { }
                _pendingPublishes.value = try { db.getPendingPublishes() } catch (_: Exception) { emptyList() }
                if (serverEv != null) {
                    try {
                        db.putProfileIfNewer(serverEv)
                        FeedAccount.saveOwnProfile(app, serverEv.content, serverEv.createdAt)
                        ProfileMetadata.parse(serverEv.content)?.let { parsed ->
                            _profiles.update { cur -> cur + (serverEv.pubkey to parsed) }
                        }
                    } catch (_: Exception) { }
                }
                _profileConflict.value = null
            } else {
                val pub = FeedAccount.state.value.publicKeyHex ?: conflict.event.pubkey
                val priv = FeedAccount.privateKeyHex(app) ?: run {
                    _profileConflict.value = null
                    return@launch
                }
                val newBase = serverEv?.createdAt ?: conflict.baseCreatedAt
                val now = (System.currentTimeMillis() / 1000).toInt()
                val newCreatedAt = maxOf(now, newBase + 1)
                val fresh = try {
                    NostrEvent.createMetadata(conflict.event.content, pub, priv, newCreatedAt)
                } catch (_: Exception) {
                    null
                }
                if (fresh != null && isVerifiedEvent(fresh)) {
                    FeedAccount.saveOwnProfile(app, fresh.content, fresh.createdAt)
                    try { db.putProfileIfNewer(fresh) } catch (_: Exception) { }
                    try { db.clearPendingPublish(conflict.event.id) } catch (_: Exception) { }
                    _profileConflict.value = null
                    publish(app, fresh, baseCreatedAt = newBase)
                }
            }
        }
    }

    fun refreshPendingOutbox(context: Context) {
        try {
            _pendingPublishes.value = FeedDatabase.getInstance(context).getPendingPublishes()
        } catch (_: Exception) { }
    }

    fun markSentViaGateway(context: Context, eventId: String, gatewayPeerId: String): Boolean {
        return try {
            val db = FeedDatabase.getInstance(context)
            val updated = db.markSentViaGateway(eventId, gatewayPeerId)
            _pendingPublishes.value = db.getPendingPublishes()
            updated
        } catch (_: Exception) {
            false
        }
    }

    fun enqueueExternalOutboxEvent(context: Context, event: NostrEvent) {
        enqueueExternalOutboxEvents(context, listOf(event))
    }

    fun enqueueExternalOutboxEvents(context: Context, events: List<NostrEvent>) {
        if (events.isEmpty()) return
        try {
            val db = FeedDatabase.getInstance(context)
            db.enqueuePublishBatch(events)
            _pendingPublishes.value = db.getPendingPublishes()
            com.bitchat.android.gateway.GatewayService.shared.onOutboxUpdated()
        } catch (_: Exception) { }
    }

    private fun healthyPoolRelays(context: Context): List<String> {
        com.bitchat.android.nostr.RelayHealth.shared.ensureLoaded(context.applicationContext)
        return relays.filterNot { com.bitchat.android.nostr.RelayHealth.shared.isDroppedOut(it) }
            .ifEmpty { chosenPoolRelays(context) }
    }

    private fun publishTargetsForEvent(context: Context, kind: Int): List<String> {
        val base = ownPublishRelays(context, kind)
        // Fan out kind-0 profile updates and kind-1 notes across every non-dropped-out pool relay
        // so phones with different top-4 rankings never miss posts or read stale kaspa_address.
        return if (kind == NostrKind.METADATA || kind == NostrKind.TEXT_NOTE) {
            (base + healthyPoolRelays(context)).distinct()
        } else {
            base
        }
    }

    fun publishRelaysForAuthor(context: Context, pubkeyHex: String, kind: Int): List<String> {
        val entries = relayEntriesFor(context, pubkeyHex)
        val base = Nip65RelayList.targetRelaysForOwnPublish(kind, chosenPoolRelays(context), directoryRelays, entries)
        return if (kind == NostrKind.METADATA || kind == NostrKind.TEXT_NOTE) {
            (base + healthyPoolRelays(context)).distinct()
        } else {
            base
        }
    }

    /** Retries any pending publishes queued in SQLite against relays that have not ACKed yet. */
    fun flushOutbox(context: Context) {
        if (offlineForTests) return
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            flushMutex.withLock {
                val db = FeedDatabase.getInstance(app)
                try { db.pruneExpiredOutbox() } catch (_: Exception) { }
                val pending = try {
                    db.getPendingPublishes()
                } catch (_: Exception) {
                    return@withLock
                }
                _pendingPublishes.value = pending
                if (pending.isEmpty()) return@withLock

                val nowMs = System.currentTimeMillis()
                for (item in pending) {
                    if (item.event.kind == NostrKind.METADATA) {
                        if (item.heldConflict) {
                            _profileConflict.value = item
                            continue
                        }
                        val fetch = try {
                            fetchLatestProfile(app, item.event.pubkey)
                        } catch (_: Exception) {
                            continue
                        }
                        if (fetch.failed) continue
                        if (checkPendingProfileConflict(app, item, fetch.event)) continue
                    }
                    val prev = lastFlushMs[item.event.id]
                    if (prev != null && nowMs - prev < OUTBOX_FLUSH_COOLDOWN_MS) continue
                    lastFlushMs[item.event.id] = nowMs
                    val allTargets = publishTargetsForEvent(app, item.event.kind)
                    val remaining = allTargets.filter { it !in item.acceptedRelays && it !in item.rejectedRelays }
                    if (remaining.isNotEmpty()) {
                        manager(app, remaining).sendEvent(item.event, remaining)
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- Home

    private fun anyFeedRelayConnected(context: Context): Boolean {
        val m = NostrRelayManager.getInstance(context)
        val feedSet = chosenPoolRelays().toSet()
        return m.relays.value.any { it.url in feedSet && it.isConnected }
    }

    /** Starts a bounded read of recent public notes. Call only while Home is visible. */
    fun startHome(context: Context) {
        attach(context)
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) { flushOutbox(app) }
        queueAuthorRelayLists(app, _follows.value)
        synchronized(homeLock) {
            if (homeSubId != null || homeJob?.isActive == true) return
            _homeLoading.value = true
            ConnectionAdvisor.onWaitStarted(ConnectionAdvisor.Lane.FEED_RELAYS) { refreshHome(app) }
            homeJob = scope.launch(Dispatchers.IO) {
                val target = feedReadRelays(app)
                val m = manager(app, target)
                if (!isActive) return@launch
                if (m.relays.value.none { it.isConnected }) {
                    com.bitchat.android.gateway.GatewayService.shared.requestFeedRefreshViaMesh()
                }
                val followsSnapshot = _follows.value
                val homeFilter = buildHomeFilter(
                    authors = homeAuthors(followsSnapshot),
                    limit = homeRequestLimit(followsSnapshot.size)
                )
                val tracker = ReadDoneTracker(readQuorumFor(target))
                val subscribed = synchronized(homeLock) {
                    if (!isActive || homeSubId != null) {
                        false
                    } else {
                        homeSubId = m.subscribe(
                            filter = homeFilter,
                            handler = { ev -> onPostEvent(ev) },
                            targetRelayUrls = target,
                            owner = OWNER,
                            observeOnly = true,
                            onEose = { relayUrl ->
                                ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.FEED_RELAYS)
                                tracker.onEose(relayUrl)
                                flushPendingHomePosts()
                                _homeLoading.value = false
                            }
                        )
                        true
                    }
                }
                if (!subscribed) return@launch
                val startedAtMs = System.currentTimeMillis()
                tracker.awaitDone(READ_DONE_TIMEOUT_MS)
                _homeLoading.value = false
                val elapsedMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
                val stallRemainingMs = (ConnectionAdvisor.SILENCE_STALL_MS - elapsedMs).coerceAtLeast(0L)
                if (stallRemainingMs > 0L) delay(stallRemainingMs)
                ConnectionAdvisor.checkStall { lane ->
                    lane == ConnectionAdvisor.Lane.FEED_RELAYS && anyFeedRelayConnected(app)
                }
            }
        }
    }

    /** Stops reading. Call when Home is hidden. */
    fun stopHome(context: Context) {
        cancelHomeLoadMore(resetPaging = false)
        synchronized(homeLock) {
            val id = homeSubId
            val job = homeJob
            if (id == null && job == null) {
                _homeLoading.value = false
                return
            }
            homeSubId = null
            job?.cancel()
            homeJob = null
            if (id != null) {
                try { NostrRelayManager.getInstance(context).unsubscribe(id) } catch (e: Exception) { }
            }
            _homeLoading.value = false
            ConnectionAdvisor.onWindowEnded(ConnectionAdvisor.Lane.FEED_RELAYS)
        }
    }

    fun refreshHome(context: Context) {
        cancelHomeLoadMore(resetPaging = true)
        stopHome(context)
        retryMissingProfiles()
        startHome(context)
    }

    /** Refreshes Home only if Home is still actively subscribed under [homeLock] (never resurrects after [stopHome]). */
    private fun refreshHomeIfActive(context: Context): Boolean {
        val active = synchronized(homeLock) { homeSubId != null || homeJob?.isActive == true }
        if (!active) return false
        cancelHomeLoadMore(resetPaging = true)
        retryMissingProfiles()
        synchronized(homeLock) {
            val id = homeSubId
            val job = homeJob
            if (id == null && job == null) return false
            homeSubId = null
            job?.cancel()
            homeJob = null
            if (id != null) {
                try { NostrRelayManager.getInstance(context).unsubscribe(id) } catch (_: Exception) { }
            }
            _homeLoading.value = false
            ConnectionAdvisor.onWindowEnded(ConnectionAdvisor.Lane.FEED_RELAYS)
            startHome(context)
            return true
        }
    }

    /**
     * Loads one page of older Home posts before the oldest post in [shown].
     * Never runs more than one request in flight; stops once a page returns nothing new.
     */
    fun loadOlderHomePosts(context: Context, shown: List<FeedPost> = _posts.value) {
        attach(context)
        if (shown.isEmpty() || !homePager.hasMore.value || homePager.loadingMore.value) return
        if (_homeOlderPosts.value.size >= MAX_OLDER_POSTS) {
            homePager.markExhausted()
            return
        }
        val app = context.applicationContext
        synchronized(homeLoadMoreLock) {
            if (homeLoadMoreJob?.isActive == true) return
            homeLoadMoreJob = scope.launch(Dispatchers.IO) {
                try {
                    loadOlderHomePostsSuspend(app, shown)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    internal suspend fun loadOlderHomePostsSuspend(
        context: Context,
        shown: List<FeedPost> = _posts.value
    ): List<FeedPost> {
        val app = context.applicationContext
        attach(app)
        if (_homeOlderPosts.value.size >= MAX_OLDER_POSTS) {
            homePager.markExhausted()
            return emptyList()
        }
        val followsSnapshot = _follows.value
        val perAuthorCap = homePerAuthorCap(followsSnapshot.size)
        val existingIds = synchronized(postsStateLock) {
            HashSet<String>(shown.size + _homeOlderPosts.value.size).apply {
                shown.forEach { add(it.id) }
                _homeOlderPosts.value.forEach { add(it.id) }
            }
        }
        val override = fetchOlderHomePageOverrideForTests
        return homePager.loadNextPage(
            shown = shown,
            existingIds = existingIds,
            perAuthorCap = perAuthorCap,
            fetch = { until ->
                if (override != null) {
                    override(until)
                } else {
                    fetchOlderHomeCandidates(app, followsSnapshot, until)
                }
            },
            onPage = { page ->
                val appended = appendHomeOlderPage(page)
                if (appended.isEmpty() || _homeOlderPosts.value.size >= MAX_OLDER_POSTS) {
                    homePager.markExhausted()
                }
                if (appended.isNotEmpty()) {
                    if (seenIds.size > MAX_SEEN_IDS) seenIds.clear()
                    appended.forEach { seenIds.add(it.id) }
                    queueProfiles(appended.flatMap { listOfNotNull(it.pubkey, it.repostedByPubkey) })
                    refreshStatsLocked(app, appended.map { it.id })
                    if (!offlineForTests) {
                        requestStats(appended.map { it.id })
                    }
                }
            }
        )
    }

    private suspend fun fetchOlderHomeCandidates(
        app: Context,
        followsSnapshot: Set<String>,
        until: Int
    ): List<FeedPost> {
        if (offlineForTests) return emptyList()
        val target = feedReadRelays(app)
        if (target.isEmpty()) return emptyList()
        val authors = homeAuthors(followsSnapshot)
        val authorSet = authors.toHashSet()
        val filter = buildHomeFilter(
            authors = authors,
            limit = HOME_PAGE_LIMIT,
            until = until
        )
        val m = manager(app, target)
        val tracker = ReadDoneTracker(readQuorumFor(target))
        val rawEvents = ConcurrentHashMap<String, NostrEvent>()
        val nowSeconds = (System.currentTimeMillis() / 1000).toInt()
        val subId = m.subscribe(
            filter = filter,
            handler = { ev ->
                if (isPageEventCandidate(ev, authorSet, until, nowSeconds)) {
                    rawEvents.putIfAbsent(ev.id, ev)
                }
            },
            targetRelayUrls = target,
            owner = OWNER,
            observeOnly = true,
            onEose = { relayUrl ->
                ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.FEED_RELAYS)
                tracker.onEose(relayUrl)
            }
        )
        try {
            tracker.awaitDone(READ_DONE_TIMEOUT_MS)
        } finally {
            try { m.unsubscribe(subId) } catch (_: Exception) { }
        }
        return verifyAndConvertPageEvents(app, rawEvents.values, authorSet, until, nowSeconds)
    }

    private fun isTextNoteRepost(ev: NostrEvent): Boolean = when (ev.kind) {
        NostrKind.REPOST -> true
        NostrKind.GENERIC_REPOST -> {
            val kTag = ev.tags.firstOrNull { it.size >= 2 && it[0] == "k" }?.get(1)?.trim()
            kTag == null || kTag == NostrKind.TEXT_NOTE.toString()
        }
        else -> false
    }

    private fun isPageEventCandidate(
        ev: NostrEvent,
        authorSet: Set<String>,
        until: Int,
        nowSeconds: Int
    ): Boolean {
        if (ev.id.length != 64) return false
        if (ev.createdAt <= 0 || ev.createdAt > nowSeconds + FUTURE_SLACK_SECONDS) return false
        if (ev.createdAt > until) return false
        if (authorSet.isNotEmpty() && ev.pubkey.trim().lowercase() !in authorSet) return false
        return when (ev.kind) {
            NostrKind.TEXT_NOTE -> {
                ev.content.isNotBlank() &&
                    PostFilter.isReadable(ev.content) &&
                    ev.tags.none { it.firstOrNull() == "e" }
            }
            NostrKind.REPOST, NostrKind.GENERIC_REPOST -> isTextNoteRepost(ev)
            else -> false
        }
    }

    private suspend fun verifyAndConvertPageEvents(
        app: Context,
        events: Collection<NostrEvent>,
        authorSet: Set<String>,
        until: Int,
        nowSeconds: Int
    ): List<FeedPost> {
        val db = try { FeedDatabase.getInstance(app) } catch (_: Exception) { null }
        val out = ArrayList<FeedPost>(events.size)
        val missingReposts = ArrayList<Pair<NostrEvent, String>>()
        for (ev in events) {
            if (!isPageEventCandidate(ev, authorSet, until, nowSeconds)) continue
            if (!isVerifiedEvent(ev)) continue
            ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.FEED_RELAYS)
            when (ev.kind) {
                NostrKind.TEXT_NOTE -> {
                    if (isDeletedForAuthor(app, ev.id, ev.pubkey)) continue
                    NostrEntityLinks.rememberTags(ev)
                    val text = if (ev.content.length > MAX_TEXT_CHARS) ev.content.take(MAX_TEXT_CHARS) + "…" else ev.content
                    val post = FeedPost(ev.id, ev.pubkey, ev.createdAt, text)
                    try { db?.putPost(post, ev) } catch (_: Exception) { }
                    out.add(post)
                }
                NostrKind.REPOST, NostrKind.GENERIC_REPOST -> {
                    val embedded = ev.content.trim().takeIf { it.startsWith("{") }?.let { raw ->
                        NostrEvent.fromJsonString(raw)?.takeIf { inner ->
                            inner.kind == NostrKind.TEXT_NOTE &&
                                inner.content.isNotBlank() &&
                                PostFilter.isReadable(inner.content) &&
                                inner.createdAt in 1..(nowSeconds + FUTURE_SLACK_SECONDS) &&
                                isVerifiedEvent(inner)
                        }
                    }
                    val basePost = if (embedded != null) {
                        if (isDeletedForAuthor(app, embedded.id, embedded.pubkey)) continue
                        NostrEntityLinks.rememberTags(embedded)
                        val text = if (embedded.content.length > MAX_TEXT_CHARS) embedded.content.take(MAX_TEXT_CHARS) + "…" else embedded.content
                        val p = FeedPost(embedded.id, embedded.pubkey, embedded.createdAt, text)
                        try { db?.putPost(p, embedded) } catch (_: Exception) { }
                        p
                    } else {
                        val targetId = ev.tags.firstOrNull { it.size >= 2 && it[0] == "e" }?.get(1)?.trim()?.lowercase()
                            ?.takeIf { HEX64.matches(it) }
                            ?: continue
                        if (isPostDeleted(app, targetId)) continue
                        val local = findPostById(app, targetId)
                        if (local == null) {
                            missingReposts.add(ev to targetId)
                            continue
                        }
                        local.takeIf { !it.isReply && PostFilter.isReadable(it.text) } ?: continue
                    }
                    try {
                        db?.recordInteraction(ev.id, basePost.id, ev.pubkey, NostrKind.REPOST, "", ev.createdAt)
                    } catch (_: Exception) { }
                    out.add(basePost.copy(repostedByPubkey = ev.pubkey, repostedAt = ev.createdAt))
                }
            }
        }
        if (missingReposts.isNotEmpty() && !offlineForTests) {
            val missingIds = missingReposts.map { it.second }.distinct()
            val fetched = HashMap<String, FeedPost>(missingIds.size)
            for (chunk in missingIds.chunked(QUOTED_BATCH)) {
                fetched.putAll(fetchPostsByIds(app, chunk))
            }
            for ((ev, targetId) in missingReposts) {
                val basePost = fetched[targetId]?.takeIf { !it.isReply && PostFilter.isReadable(it.text) } ?: continue
                try {
                    db?.recordInteraction(ev.id, basePost.id, ev.pubkey, NostrKind.REPOST, "", ev.createdAt)
                } catch (_: Exception) { }
                out.add(basePost.copy(repostedByPubkey = ev.pubkey, repostedAt = ev.createdAt))
            }
        }
        return out
    }

    private fun onPostEvent(ev: NostrEvent) {
        if (ev.kind == NostrKind.REPOST || ev.kind == NostrKind.GENERIC_REPOST) {
            if (isTextNoteRepost(ev)) onRepostFeedEvent(ev)
            return
        }
        // Cheap checks first, on the socket thread; signature check later, off it.
        if (ev.kind != NostrKind.TEXT_NOTE) return
        if (ev.content.isBlank()) return
        if (!PostFilter.isReadable(ev.content)) return // junk blocks of encoded data / raw JSON
        if (ev.tags.any { it.firstOrNull() == "e" }) return // replies are loaded inside threads
        val now = (System.currentTimeMillis() / 1000).toInt()
        if (ev.createdAt > now + FUTURE_SLACK_SECONDS || ev.createdAt <= 0) return
        if (ev.id.length != 64) return
        if (ev.id.trim().lowercase() in _deletedPostIds.value) return
        if (seenIds.size > MAX_SEEN_IDS) seenIds.clear()
        if (!seenIds.add(ev.id)) return
        if (pendingVerify.get() >= MAX_PENDING_VERIFY) return
        pendingVerify.incrementAndGet()
        scope.launch {
            try {
                if (isPostDeleted(appContext, ev.id)) return@launch
                if (!isVerifiedEvent(ev)) return@launch
                if (isDeletedForAuthor(appContext, ev.id, ev.pubkey)) return@launch
                ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.FEED_RELAYS)
                NostrEntityLinks.rememberTags(ev)
                val text = if (ev.content.length > MAX_TEXT_CHARS) ev.content.take(MAX_TEXT_CHARS) + "…" else ev.content
                val post = FeedPost(ev.id, ev.pubkey, ev.createdAt, text)
                appContext?.let { ctx ->
                    try { FeedDatabase.getInstance(ctx).putPost(post, ev) } catch (_: Exception) { }
                }
                enqueueHomePost(post)
                queueProfile(ev.pubkey)
                queueStatsSync(ev.id)
            } finally {
                pendingVerify.decrementAndGet()
            }
        }
    }

    private fun onRepostFeedEvent(ev: NostrEvent) {
        val now = (System.currentTimeMillis() / 1000).toInt()
        if (ev.createdAt > now + FUTURE_SLACK_SECONDS || ev.createdAt <= 0) return
        if (ev.id.length != 64) return
        if (seenIds.size > MAX_SEEN_IDS) seenIds.clear()
        if (!seenIds.add(ev.id)) return
        if (pendingVerify.get() >= MAX_PENDING_VERIFY) return
        pendingVerify.incrementAndGet()
        scope.launch {
            try {
                if (!isVerifiedEvent(ev)) return@launch
                ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.FEED_RELAYS)
                val ctx = appContext ?: return@launch
                val embedded = ev.content.trim().takeIf { it.startsWith("{") }?.let { raw ->
                    NostrEvent.fromJsonString(raw)?.takeIf { inner ->
                        inner.kind == NostrKind.TEXT_NOTE &&
                            inner.content.isNotBlank() &&
                            PostFilter.isReadable(inner.content) &&
                            isVerifiedEvent(inner)
                    }
                }
                val basePost = if (embedded != null) {
                    if (isDeletedForAuthor(ctx, embedded.id, embedded.pubkey)) return@launch
                    NostrEntityLinks.rememberTags(embedded)
                    val text = if (embedded.content.length > MAX_TEXT_CHARS) embedded.content.take(MAX_TEXT_CHARS) + "…" else embedded.content
                    val p = FeedPost(embedded.id, embedded.pubkey, embedded.createdAt, text)
                    try { FeedDatabase.getInstance(ctx).putPost(p, embedded) } catch (_: Exception) { }
                    p
                } else {
                    val targetId = ev.tags.firstOrNull { it.size >= 2 && it[0] == "e" }?.get(1)?.trim()?.lowercase()
                        ?: return@launch
                    if (isPostDeleted(ctx, targetId)) return@launch
                    fetchPostById(ctx, targetId) ?: return@launch
                }
                try {
                    FeedDatabase.getInstance(ctx).recordInteraction(ev.id, basePost.id, ev.pubkey, NostrKind.REPOST, "", ev.createdAt)
                    refreshStatsLocked(ctx, listOf(basePost.id))
                } catch (_: Exception) { }
                val reposted = basePost.copy(repostedByPubkey = ev.pubkey, repostedAt = ev.createdAt)
                enqueueHomePost(reposted)
                queueProfile(ev.pubkey)
                queueProfile(basePost.pubkey)
                queueStatsSync(basePost.id)
            } finally {
                pendingVerify.decrementAndGet()
            }
        }
    }

    internal fun isVerifiedEvent(ev: NostrEvent): Boolean {
        if (!HEX64.matches(ev.pubkey)) return false
        val sig = ev.sig ?: return false
        if (!HEX128.matches(sig)) return false
        return ev.isValidSignature()
    }

    /** Records a verified local kind-0 profile event into the in-memory profile flow immediately. */
    fun recordLocalProfile(event: NostrEvent) {
        val normPub = event.pubkey.trim().lowercase()
        if (!ProfileVerifier.isAcceptable(event, normPub)) return
        val best = profileEvents.compute(normPub) { _, cur -> ProfileVerifier.newer(cur, event) } ?: return
        val parsed = ProfileMetadata.parse(best.content) ?: return
        _profiles.update { old ->
            val m = if (old.size >= MAX_PROFILES) old.entries.drop(old.size / 2).associate { it.key to it.value } else old
            m + (normPub to parsed)
        }
    }

    /**
     * Verifies and stores a signed kind-1 root text post or NIP-10 reply received over the local
     * nearby mesh.
     * - Root posts are stored in [FeedDatabase], exposed via [nearbyPosts], and also update [posts]
     *   if the author is followed or ourselves.
     * - Replies are stored in [FeedDatabase] and exposed ONLY via [nearbyReplies] so they merge
     *   into threads and NEVER enter Home Following (`nearbyPosts` / `posts`).
     */
    fun ingestNearbyPost(
        context: Context,
        ev: NostrEvent,
        heardAtMs: Long = System.currentTimeMillis()
    ): Boolean {
        val app = context.applicationContext
        appContext = app
        if (ev.kind != NostrKind.TEXT_NOTE) return false
        if (ev.content.isBlank() || !PostFilter.isReadable(ev.content)) return false
        val nowSec = (heardAtMs / 1000L).toInt()
        if (ev.createdAt <= 0 || ev.createdAt > nowSec + FUTURE_SLACK_SECONDS) return false
        val oldestAllowed = (heardAtMs - com.bitchat.android.board.BoardWire.MAX_LIFETIME_MS) / 1000L
        if (ev.createdAt.toLong() < oldestAllowed) return false
        if (!HEX64.matches(ev.id)) return false
        if (isPostDeleted(app, ev.id)) return false
        val replyTags = NearbyFeedService.validateTagsAndExtractReply(ev) ?: return false
        if (!isVerifiedEvent(ev)) return false
        if (isDeletedForAuthor(app, ev.id, ev.pubkey)) return false

        val normPub = ev.pubkey.trim().lowercase()
        val text = if (ev.content.length > MAX_TEXT_CHARS) ev.content.take(MAX_TEXT_CHARS) + "…" else ev.content
        val post = FeedPost(
            id = ev.id,
            pubkey = normPub,
            createdAt = ev.createdAt,
            text = text,
            replyToId = replyTags.replyToId,
            rootId = replyTags.rootId,
            replyToPubkey = replyTags.replyToPubkey
        )
        val me = FeedAccount.state.value.publicKeyHex?.lowercase()
        val isOwnOrFollowed = normPub in _follows.value || (me != null && normPub == me)
        try {
            val db = FeedDatabase.getInstance(app)
            db.putNearbyPost(post, ev, heardAtMs = heardAtMs, isOwnOrFollowed = isOwnOrFollowed)
        } catch (_: Exception) { }

        if (post.isReply) {
            _nearbyReplies.update { old ->
                capNearbyReplies(listOf(post) + old.filterNot { it.id == post.id })
            }
            refreshStatsLocked(app, listOfNotNull(post.rootId, post.replyToId, post.id).distinct())
        } else {
            _nearbyPosts.update { old ->
                capNearbyPosts(listOf(post) + old.filterNot { it.id == post.id })
            }

            if (isOwnOrFollowed) {
                updateHomeHead { old ->
                    PostFilter.capPerAuthor(
                        (old + post).distinctBy { it.id }.sortedByDescending { it.sortTime },
                        currentHomePerAuthorCap()
                    ).take(MAX_POSTS)
                }
            }
            refreshStatsLocked(app, listOf(post.id))
        }
        queueProfile(normPub)
        return true
    }

    internal fun hydrateNearbyFromDb(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val app = context.applicationContext
        val cached = try {
            FeedDatabase.getInstance(app).getNearbyPosts(nowMs = nowMs, limit = MAX_NEARBY_POSTS)
        } catch (_: Exception) {
            emptyList()
        }
        _nearbyPosts.value = capNearbyPosts(cached)
        if (cached.isNotEmpty()) {
            refreshStatsLocked(app, cached.map { it.id })
        }
        val cachedReplies = try {
            FeedDatabase.getInstance(app).getAllNearbyReplies(nowMs = nowMs, limit = MAX_NEARBY_REPLIES)
        } catch (_: Exception) {
            emptyList()
        }
        _nearbyReplies.value = capNearbyReplies(cachedReplies)
        if (cachedReplies.isNotEmpty()) {
            refreshStatsLocked(
                app,
                cachedReplies.flatMap { listOfNotNull(it.rootId, it.replyToId, it.id) }.distinct()
            )
        }
    }

    private fun capNearbyPosts(posts: List<FeedPost>): List<FeedPost> {
        val sorted = posts
            .filterNot { it.isReply }
            .distinctBy { it.id }
            .sortedWith(compareByDescending<FeedPost> { it.createdAt }.thenBy { it.id })
        val perAuthor = HashMap<String, Int>()
        val kept = ArrayList<FeedPost>(minOf(sorted.size, MAX_NEARBY_POSTS))
        for (post in sorted) {
            if (kept.size >= MAX_NEARBY_POSTS) break
            val key = post.pubkey.trim().lowercase()
            val count = perAuthor[key] ?: 0
            if (count >= MAX_NEARBY_PER_AUTHOR) continue
            perAuthor[key] = count + 1
            kept.add(post)
        }
        return kept
    }

    private fun capNearbyReplies(replies: List<FeedPost>): List<FeedPost> {
        val sortedNewest = replies
            .filter { it.isReply }
            .distinctBy { it.id }
            .sortedWith(compareByDescending<FeedPost> { it.createdAt }.thenBy { it.id })
        val perAuthor = HashMap<String, Int>()
        val kept = ArrayList<FeedPost>(minOf(sortedNewest.size, MAX_NEARBY_REPLIES))
        for (reply in sortedNewest) {
            if (kept.size >= MAX_NEARBY_REPLIES) break
            val key = reply.pubkey.trim().lowercase()
            val count = perAuthor[key] ?: 0
            if (count >= MAX_NEARBY_REPLIES_PER_AUTHOR) continue
            perAuthor[key] = count + 1
            kept.add(reply)
        }
        return kept.sortedWith(compareBy<FeedPost> { it.createdAt }.thenBy { it.id })
    }

    /** Newest cached post created_at timestamp in seconds (0 if empty). */
    fun newestCachedPostTimestamp(context: Context): Long {
        val memMax = _posts.value.maxOfOrNull { it.createdAt.toLong() } ?: 0L
        if (memMax > 0L) return memMax
        return try {
            FeedDatabase.getInstance(context).getCachedPosts(1).firstOrNull()?.createdAt?.toLong() ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    /**
     * Lookback `since` timestamp for offline gateway feed pulls: subtracts [FEED_PULL_LOOKBACK_SECONDS]
     * so a phone's own recent offline post or a newer starter post never hides friends' online posts.
     */
    internal fun feedPullSinceTimestamp(context: Context): Long {
        val newest = newestCachedPostTimestamp(context)
        return if (newest > 0L) (newest - FEED_PULL_LOOKBACK_SECONDS).coerceAtLeast(0L) else 0L
    }

    /**
     * Verifies and ingests a gateway-carried kind-1 note or kind-0 profile event into SQLite and
     * the live feed flows using the exact same checks as relay events.
     */
    fun ingestGatewayEvent(context: Context, ev: NostrEvent): Boolean {
        val app = context.applicationContext
        appContext = app
        if (ev.kind == NostrKind.METADATA) {
            val normPub = ev.pubkey.trim().lowercase()
            if (!ProfileVerifier.isAcceptable(ev, normPub)) return false
            val best = profileEvents.compute(normPub) { _, cur -> ProfileVerifier.newer(cur, ev) } ?: return false
            if (best.id != ev.id) return false
            try { FeedDatabase.getInstance(app).putProfileIfNewer(best) } catch (_: Exception) { }
            val parsed = ProfileMetadata.parse(best.content) ?: return false
            _profiles.update { old ->
                val m = if (old.size >= MAX_PROFILES) old.entries.drop(old.size / 2).associate { it.key to it.value } else old
                m + (normPub to parsed)
            }
            return true
        }
        if (ev.kind != NostrKind.TEXT_NOTE) return false
        if (ev.content.isBlank() || !PostFilter.isReadable(ev.content)) return false
        if (ev.tags.any { it.firstOrNull() == "e" }) return false
        val now = (System.currentTimeMillis() / 1000).toInt()
        if (ev.createdAt > now + FUTURE_SLACK_SECONDS || ev.createdAt <= 0) return false
        if (ev.id.length != 64) return false
        if (isPostDeleted(app, ev.id)) return false
        if (!isVerifiedEvent(ev)) return false
        if (isDeletedForAuthor(app, ev.id, ev.pubkey)) return false

        if (seenIds.size > MAX_SEEN_IDS) seenIds.clear()
        seenIds.add(ev.id)

        val text = if (ev.content.length > MAX_TEXT_CHARS) ev.content.take(MAX_TEXT_CHARS) + "…" else ev.content
        val post = FeedPost(ev.id, ev.pubkey, ev.createdAt, text)
        try { FeedDatabase.getInstance(app).putPost(post, ev) } catch (_: Exception) { }
        updateHomeHead { old ->
            PostFilter.capPerAuthor(
                (old + post).distinctBy { it.id }.sortedByDescending { it.createdAt },
                currentHomePerAuthorCap()
            ).take(MAX_POSTS)
        }
        return true
    }

    /**
     * Queries connected feed relays on behalf of a verified-nearby offline peer for up to [limit]
     * verified root notes from [authors] since [sinceSeconds], plus matching author profiles.
     */
    fun queryRelaysForGatewayPull(
        context: Context,
        authors: List<String>,
        sinceSeconds: Long,
        limit: Int,
        onResult: (List<NostrEvent>) -> Unit
    ) {
        val cleanAuthors = authors.map { it.trim().lowercase() }.filter { HEX64.matches(it) }.distinct().take(50)
        val cappedLimit = limit.coerceIn(1, 50)
        if (offlineForTests || cleanAuthors.isEmpty()) {
            onResult(emptyList())
            return
        }
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            val target = (healthyPoolRelays(app) + feedReadRelays(app)).distinct()
            if (target.isEmpty()) {
                onResult(emptyList())
                return@launch
            }
            val cleanAuthorSet = cleanAuthors.toSet()
            val localNotes = LinkedHashMap<String, NostrEvent>()
            val notes = ConcurrentHashMap<String, NostrEvent>()
            val db = try { FeedDatabase.getInstance(app) } catch (_: Exception) { null }
            // Collect verified root notes already cached on the gateway (including its own recent
            // posts) separately so local cache hits never short-circuit relay quorum via completeEarly().
            if (db != null) {
                try {
                    val localMatches = db.getCachedPosts(120)
                        .asSequence()
                        .filter {
                            !it.isReply &&
                                it.pubkey.lowercase() in cleanAuthorSet &&
                                it.createdAt.toLong() >= sinceSeconds
                        }
                        .take(cappedLimit)
                        .toList()
                    for (post in localMatches) {
                        val ev = db.getPostEvent(post.id) ?: continue
                        if (ev.kind == NostrKind.TEXT_NOTE &&
                            ev.pubkey.lowercase() in cleanAuthorSet &&
                            ev.content.isNotBlank() &&
                            PostFilter.isReadable(ev.content) &&
                            ev.tags.none { it.firstOrNull() == "e" } &&
                            isVerifiedEvent(ev)
                        ) {
                            localNotes[ev.id] = ev
                        }
                    }
                } catch (_: Exception) { }
            }
            val m = manager(app, target)
            val notesTracker = ReadDoneTracker(readQuorumFor(target))
            val filter = NostrFilter.textNotesFrom(
                authors = cleanAuthors,
                since = sinceSeconds.takeIf { it > 0L }?.times(1000L),
                limit = cappedLimit
            )
            val subId = m.subscribe(
                filter = filter,
                handler = { ev ->
                    if (ev.kind == NostrKind.TEXT_NOTE &&
                        ev.pubkey.lowercase() in cleanAuthorSet &&
                        ev.content.isNotBlank() &&
                        PostFilter.isReadable(ev.content) &&
                        ev.tags.none { it.firstOrNull() == "e" } &&
                        isVerifiedEvent(ev)
                    ) {
                        notes[ev.id] = ev
                        if (notes.size >= cappedLimit && notesTracker.eoseCount() >= 1) {
                            notesTracker.completeEarly()
                        }
                    }
                },
                targetRelayUrls = target,
                owner = OWNER,
                observeOnly = true,
                onEose = { r ->
                    notesTracker.onEose(r)
                    if (notes.size >= cappedLimit) {
                        notesTracker.completeEarly()
                    }
                }
            )
            try {
                notesTracker.awaitDone(READ_DONE_TIMEOUT_MS)
            } finally {
                try { m.unsubscribe(subId) } catch (_: Exception) { }
            }

            val mergedNotes = LinkedHashMap<String, NostrEvent>(localNotes.size + notes.size)
            mergedNotes.putAll(localNotes)
            mergedNotes.putAll(notes)
            val topNotes = mergedNotes.values
                .sortedByDescending { it.createdAt }
                .take(cappedLimit)
            val resultAuthors = topNotes.map { it.pubkey }.distinct()
            val profilesToSend = ArrayList<NostrEvent>(resultAuthors.size)
            val missingProfileAuthors = ArrayList<String>()
            for (author in resultAuthors) {
                val cached = profileEvents[author]
                    ?: db?.getProfileEvent(author)?.takeIf { ProfileVerifier.isAcceptable(it, author) }
                if (cached != null) {
                    profilesToSend += cached
                } else {
                    missingProfileAuthors += author
                }
            }
            if (missingProfileAuthors.isNotEmpty()) {
                val profTarget = profileRelaysForRead()
                m.connectToRelays(profTarget)
                val profFound = ConcurrentHashMap<String, NostrEvent>()
                val profTracker = ReadDoneTracker(readQuorumFor(profTarget))
                val profSubId = m.subscribe(
                    filter = NostrFilter(authors = missingProfileAuthors, kinds = listOf(NostrKind.METADATA), limit = missingProfileAuthors.size * 2),
                    handler = { ev ->
                        if (ev.kind == NostrKind.METADATA && ProfileVerifier.isAcceptable(ev, ev.pubkey)) {
                            profFound.compute(ev.pubkey) { _, cur -> ProfileVerifier.newer(cur, ev) }
                        }
                    },
                    targetRelayUrls = profTarget,
                    owner = OWNER,
                    observeOnly = true,
                    onEose = { r -> profTracker.onEose(r) }
                )
                try {
                    profTracker.awaitDone(READ_DONE_TIMEOUT_MS)
                } finally {
                    try { m.unsubscribe(profSubId) } catch (_: Exception) { }
                }
                profilesToSend += profFound.values
            }
            onResult(topNotes + profilesToSend)
        }
    }

    // ---------------------------------------------------- Post / Reply / Social Actions

    fun findPostById(context: Context, postId: String): FeedPost? {
        val norm = postId.trim().lowercase()
        return _posts.value.firstOrNull { it.id == postId }
            ?: _nearbyPosts.value.firstOrNull { it.id == postId }
            ?: _nearbyReplies.value.firstOrNull { it.id == postId }
            ?: _threadReplies.value.firstOrNull { it.id == postId }
            ?: _quotedPosts.value[norm]
            ?: try { FeedDatabase.getInstance(context).getPost(postId) } catch (_: Exception) { null }
    }

    fun getPostsByAuthor(context: Context, pubkey: String): List<FeedPost> {
        val norm = pubkey.trim().lowercase()
        val deleted = _deletedPostIds.value
        val cached = try { FeedDatabase.getInstance(context).getPostsByAuthor(norm) } catch (_: Exception) { emptyList() }
        val inMemory = _posts.value.filter { it.pubkey.equals(norm, ignoreCase = true) } +
            _nearbyPosts.value.filter { it.pubkey.equals(norm, ignoreCase = true) }
        return (cached + inMemory)
            .filterNot { it.id.trim().lowercase() in deleted }
            .distinctBy { it.id }
            .sortedByDescending { it.createdAt }
    }

    /**
     * Publishes a note. [mediaUrls] (uploaded pictures) are appended on their own lines after the text, and
     * [imetaTags] describe them (NIP-92); both are outside the text length cap so a link is never cut.
     */
    fun publishNote(
        context: Context,
        content: String,
        replyTo: FeedPost? = null,
        mediaUrls: List<String> = emptyList(),
        imetaTags: List<List<String>> = emptyList()
    ): Boolean = publishNoteReturningEvent(context, content, replyTo, mediaUrls, imetaTags) != null

    /**
     * Signs, stores, and queues a new public note or NIP-10 reply, returning the signed
     * [NostrEvent] on success or `null` if empty/unsigned.
     */
    fun publishNoteReturningEvent(
        context: Context,
        content: String,
        replyTo: FeedPost? = null,
        mediaUrls: List<String> = emptyList(),
        imetaTags: List<List<String>> = emptyList()
    ): NostrEvent? {
        val body = content.trim().take(MAX_TEXT_CHARS)
        val nl = "\n"
        val trimmed = if (mediaUrls.isEmpty()) body else (if (body.isEmpty()) "" else body + nl) + mediaUrls.joinToString(nl)
        if (trimmed.isEmpty()) return null
        attach(context)
        val pub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase() ?: return null
        val priv = FeedAccount.privateKeyHex(context) ?: return null
        val createdAt = (System.currentTimeMillis() / 1000).toInt()

        return if (replyTo == null) {
            val ev = NostrEvent.createTextNote(trimmed, pub, priv, imetaTags, createdAt)
            if (!isVerifiedEvent(ev)) return null
            val post = FeedPost(ev.id, pub, createdAt, trimmed)
            try { FeedDatabase.getInstance(context).putPost(post, ev) } catch (_: Exception) { }
            updateHomeHead { old -> (listOf(post) + old).distinctBy { it.id }.sortedByDescending { it.createdAt }.take(MAX_POSTS) }
            refreshStatsLocked(context, listOf(post.id))
            publish(context, ev)
            ev
        } else {
            val rootId = replyTo.rootId ?: replyTo.id
            val ev = NostrEvent.createReply(trimmed, rootId, replyTo.id, replyTo.pubkey, pub, priv, createdAt, imetaTags)
            if (!isVerifiedEvent(ev)) return null
            val reply = FeedPost(ev.id, pub, createdAt, trimmed, replyToId = replyTo.id, rootId = rootId, replyToPubkey = replyTo.pubkey)
            try { FeedDatabase.getInstance(context).putPost(reply, ev) } catch (_: Exception) { }
            _threadReplies.update { old -> (old + reply).distinctBy { it.id }.sortedBy { it.createdAt } }
            refreshStatsLocked(context, listOf(rootId, replyTo.id, reply.id))
            publish(context, ev)
            ev
        }
    }

    fun toggleLike(context: Context, post: FeedPost): Boolean {
        attach(context)
        val pub = FeedAccount.state.value.publicKeyHex ?: return false
        val priv = FeedAccount.privateKeyHex(context) ?: return false
        if (_stats.value[post.id]?.likedByMe == true) {
            val removedIds = try {
                FeedDatabase.getInstance(context).removeInteraction(post.id, pub, NostrKind.REACTION)
            } catch (_: Exception) {
                emptyList()
            }
            refreshStatsLocked(context, listOf(post.id))
            if (removedIds.isNotEmpty()) {
                val delEv = NostrEvent.createDeletion(removedIds, NostrKind.REACTION, "", pub, priv)
                if (isVerifiedEvent(delEv)) publish(context, delEv)
            }
            return false
        }
        val createdAt = (System.currentTimeMillis() / 1000).toInt()
        val ev = NostrEvent.createReaction(post.id, post.pubkey, "+", pub, priv, createdAt)
        if (!isVerifiedEvent(ev)) return false
        try {
            FeedDatabase.getInstance(context).recordInteraction(ev.id, post.id, pub, NostrKind.REACTION, "+", createdAt)
        } catch (_: Exception) { }
        refreshStatsLocked(context, listOf(post.id))
        publish(context, ev)
        return true
    }

    internal fun validatedRepostContent(rawEventJson: String?): String {
        val raw = rawEventJson?.trim()?.takeIf { it.isNotEmpty() } ?: return ""
        val parsed = try { NostrEvent.fromJsonString(raw) } catch (_: Exception) { null } ?: return ""
        if (parsed.sig.isNullOrBlank() || !isVerifiedEvent(parsed)) return ""
        return raw
    }

    fun repost(context: Context, post: FeedPost): Boolean {
        attach(context)
        val pub = FeedAccount.state.value.publicKeyHex ?: return false
        val priv = FeedAccount.privateKeyHex(context) ?: return false
        if (_stats.value[post.id]?.repostedByMe == true) {
            val removedIds = try {
                FeedDatabase.getInstance(context).removeInteraction(post.id, pub, NostrKind.REPOST)
            } catch (_: Exception) {
                emptyList()
            }
            refreshStatsLocked(context, listOf(post.id))
            stripRepostBannerFromMemory(post.id, pub)
            if (removedIds.isNotEmpty()) {
                val delEv = NostrEvent.createDeletion(removedIds, NostrKind.REPOST, "", pub, priv)
                if (isVerifiedEvent(delEv)) publish(context, delEv)
            }
            return false
        }
        val createdAt = (System.currentTimeMillis() / 1000).toInt()
        val rawStored = try { FeedDatabase.getInstance(context).getPostEventJson(post.id) } catch (_: Exception) { null }
        val rawEventJson = validatedRepostContent(rawStored)
        val ev = NostrEvent.createRepost(post.id, post.pubkey, rawEventJson, pub, priv, createdAt)
        if (!isVerifiedEvent(ev)) return false
        try {
            FeedDatabase.getInstance(context).recordInteraction(ev.id, post.id, pub, NostrKind.REPOST, "", createdAt)
        } catch (_: Exception) { }
        refreshStatsLocked(context, listOf(post.id))
        val reposted = post.copy(repostedByPubkey = pub, repostedAt = createdAt)
        updateHomeHead { old ->
            val merged = old.filterNot { it.id == reposted.id } + reposted
            PostFilter.capPerAuthor(merged.sortedByDescending { it.sortTime }, currentHomePerAuthorCap()).take(MAX_POSTS)
        }
        publish(context, ev)
        return true
    }

    private fun isPostDeleted(context: Context?, postId: String): Boolean {
        val normId = postId.trim().lowercase()
        if (normId.isEmpty()) return false
        if (normId in _deletedPostIds.value) return true
        val ctx = context ?: appContext ?: return false
        return try {
            FeedDatabase.getInstance(ctx).isPostDeleted(normId)
        } catch (_: Exception) {
            false
        }
    }

    private fun recordPendingDeletion(targetId: String, actorPubkey: String) {
        val normId = targetId.trim().lowercase()
        val normActor = actorPubkey.trim().lowercase()
        if (!HEX64.matches(normId) || !HEX64.matches(normActor)) return
        synchronized(pendingDeletionsLock) {
            if (normId !in pendingDeletions && pendingDeletions.size >= MAX_PENDING_DELETIONS) {
                val it = pendingDeletions.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
            val actors = pendingDeletions.getOrPut(normId) { linkedSetOf() }
            if (actors.size < MAX_PENDING_DELETION_ACTORS) {
                actors.add(normActor)
            }
        }
    }

    /**
     * Checks both permanent tombstones and pending kind-5 deletions that arrived before the post
     * was seen. Must only be called with a verified event's [authorPubkey] so an unverified event
     * cannot promote a pending deletion into a permanent tombstone.
     */
    private fun isDeletedForAuthor(context: Context?, postId: String, authorPubkey: String?): Boolean {
        if (isPostDeleted(context, postId)) return true
        val normId = postId.trim().lowercase()
        val normAuthor = authorPubkey?.trim()?.lowercase().orEmpty()
        if (normId.isEmpty() || normAuthor.isEmpty()) return false
        val matched = synchronized(pendingDeletionsLock) {
            val hit = pendingDeletions[normId]?.contains(normAuthor) == true
            if (hit) {
                // Mark deleted before the pending entry goes, so a concurrent ingest of the
                // same post sees one or the other.
                _deletedPostIds.update { it + normId }
                pendingDeletions.remove(normId)
            }
            hit
        }
        if (!matched) return false
        (context ?: appContext)?.let { ctx ->
            try { FeedDatabase.getInstance(ctx).recordDeletedPost(normId) } catch (_: Exception) { }
        }
        return true
    }

    private fun stripRepostBannerFromMemory(targetPostId: String, actorPubkey: String) {
        val normTarget = targetPostId.trim().lowercase()
        val normActor = actorPubkey.trim().lowercase()
        if (normTarget.isEmpty() || normActor.isEmpty()) return
        fun strip(item: FeedPost): FeedPost =
            if (item.id.trim().equals(normTarget, ignoreCase = true) &&
                item.repostedByPubkey?.trim().equals(normActor, ignoreCase = true)
            ) {
                item.copy(repostedByPubkey = null, repostedAt = null)
            } else item
        synchronized(homePostBatchLock) {
            if (pendingHomePosts.isNotEmpty()) {
                for (i in pendingHomePosts.indices) {
                    pendingHomePosts[i] = strip(pendingHomePosts[i])
                }
            }
        }
        synchronized(postsStateLock) {
            homeHeadPosts = homeHeadPosts.map(::strip).sortedByDescending { it.sortTime }
            _homeOlderPosts.value = _homeOlderPosts.value.map(::strip)
            _posts.value = combineHomePages(homeHeadPosts, _homeOlderPosts.value)
        }
    }

    private fun findInMemoryPost(normId: String): FeedPost? {
        val match: (FeedPost) -> Boolean = { it.id.trim().lowercase() == normId }
        return _posts.value.firstOrNull(match)
            ?: _nearbyPosts.value.firstOrNull(match)
            ?: _nearbyReplies.value.firstOrNull(match)
            ?: _threadReplies.value.firstOrNull(match)
            ?: _quotedPosts.value[normId]
            ?: _quotedPosts.value.entries.firstOrNull { it.key.trim().lowercase() == normId }?.value
            ?: ForYouFeed.posts.value.firstOrNull(match)
    }

    private fun removePostFromMemory(
        normId: String,
        deletedPost: FeedPost? = null,
        context: Context? = appContext
    ) {
        _deletedPostIds.update { it + normId }
        seenIds.remove(normId)
        synchronized(homePostBatchLock) {
            pendingHomePosts.removeAll { it.id.trim().lowercase() == normId }
        }
        synchronized(postsStateLock) {
            homeHeadPosts = homeHeadPosts.filterNot { it.id.trim().lowercase() == normId }
            _homeOlderPosts.update { old -> old.filterNot { it.id.trim().lowercase() == normId } }
            _posts.value = combineHomePages(homeHeadPosts, _homeOlderPosts.value)
        }
        _nearbyPosts.update { old -> old.filterNot { it.id.trim().lowercase() == normId } }
        _nearbyReplies.update { old -> old.filterNot { it.id.trim().lowercase() == normId } }
        _threadReplies.update { old -> old.filterNot { it.id.trim().lowercase() == normId } }
        _quotedPosts.update { old ->
            val matchingKeys = old.keys.filter { it.trim().lowercase() == normId }
            if (matchingKeys.isEmpty()) old else old - matchingKeys.toSet()
        }
        _stats.update { cur ->
            val matchingKeys = cur.keys.filter { it.trim().lowercase() == normId }
            if (matchingKeys.isEmpty()) cur else cur - matchingKeys.toSet()
        }
        ForYouFeed.removePost(normId)
        try { NearbyFeedService.tryGetShared()?.forgetOwnBroadcast(normId) } catch (_: Exception) { }
        (context ?: appContext)?.let { ctx ->
            val parentIds = listOfNotNull(deletedPost?.rootId, deletedPost?.replyToId)
                .filter { !it.trim().equals(normId, ignoreCase = true) }
                .distinct()
            if (parentIds.isNotEmpty()) {
                refreshStatsLocked(ctx, parentIds)
            }
            try { _pendingPublishes.value = FeedDatabase.getInstance(ctx).getPendingPublishes() } catch (_: Exception) { }
        }
    }

    /**
     * Deletes one of the signed-in user's own Nostr posts locally and publishes a NIP-09 kind-5
     * deletion request to relays.
     */
    suspend fun deletePost(context: Context, postId: String): Boolean = withContext(Dispatchers.IO) {
        val normId = postId.trim().lowercase()
        if (normId.isEmpty()) return@withContext false
        val app = context.applicationContext
        attach(app)
        FeedAccount.ensureInit(app)
        val pub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase() ?: return@withContext false
        val priv = FeedAccount.privateKeyHex(app) ?: return@withContext false

        val db = FeedDatabase.getInstance(app)
        val cachedPost = try { db.getPost(normId) ?: db.getPost(postId) } catch (_: Exception) { null }
        val memPost = findInMemoryPost(normId)
        val targetPost = cachedPost ?: memPost
        if (targetPost != null && !targetPost.pubkey.trim().equals(pub, ignoreCase = true)) {
            return@withContext false
        }

        // Sign and check the relay deletion request first, so a signing failure leaves the
        // post untouched instead of deleting it only on this phone.
        val delEv = try {
            NostrEvent.createDeletion(listOf(normId), NostrKind.TEXT_NOTE, "", pub, priv)
        } catch (_: Exception) {
            return@withContext false
        }
        if (!isVerifiedEvent(delEv)) return@withContext false

        val deletedFromDb = try {
            db.deletePostIfAuthor(normId, pub)
        } catch (_: Exception) {
            false
        }
        if (!deletedFromDb) {
            if (memPost == null) return@withContext false
            try { db.recordDeletedPost(normId) } catch (_: Exception) { }
            try { db.clearPendingPublish(memPost.id) } catch (_: Exception) { }
        }

        removePostFromMemory(normId, targetPost, app)

        if (targetPost != null && !targetPost.isReply) {
            runCatching {
                com.bitchat.android.board.BoardService.deleteMatchingOwnPosts(app) { item ->
                    HomeFeedMerge.matchesNostrPost(targetPost, item, pub)
                }
            }
        }

        publish(app, delEv)
        true
    }

    /**
     * Publishes a Kaspa tip receipt only when backed by a verified 64-hex broadcast [txId].
     * External wallet launches (null txId) do not fabricate unverified receipts.
     */
    fun recordTipSent(
        context: Context,
        postId: String?,
        recipientPubkey: String,
        address: String,
        amountSompi: Long?,
        txId: String? = null,
        kaspaSigHex: String? = null
    ): Boolean {
        val cleanTxId = txId?.trim()?.lowercase()?.takeIf { HEX64.matches(it) } ?: return false
        attach(context)
        val pub = FeedAccount.state.value.publicKeyHex ?: return false
        val priv = FeedAccount.privateKeyHex(context) ?: return false
        val createdAt = (System.currentTimeMillis() / 1000).toInt()
        val ev = NostrEvent.createKaspaTipReceipt(
            targetEventId = postId,
            recipientPubkey = recipientPubkey,
            address = address,
            amountSompi = amountSompi,
            txId = cleanTxId,
            note = "",
            publicKeyHex = pub,
            privateKeyHex = priv,
            createdAt = createdAt,
            kaspaSigHex = kaspaSigHex
        )
        if (!isVerifiedEvent(ev)) return false
        if (!postId.isNullOrBlank()) {
            try {
                FeedDatabase.getInstance(context).recordInteraction(
                    ev.id,
                    postId,
                    pub,
                    NostrKind.KASPA_TIP_RECEIPT,
                    amountSompi?.toString() ?: "",
                    createdAt
                )
            } catch (_: Exception) { }
            refreshStatsLocked(context, listOf(postId))
        }
        publish(context, ev)
        return true
    }

    /** Called by [FeedAccount] when creating/importing/restoring an account so all in-memory feed state resets cleanly before re-hydrating. */
    fun onAccountChanged(context: Context) {
        val app = context.applicationContext
        appContext = app
        val wasHomeActive = synchronized(homeLock) { homeSubId != null || homeJob?.isActive == true }
        clearInMemoryFeedState(app)
        val db = try { FeedDatabase.getInstance(app) } catch (_: Exception) { null }
        _follows.value = try { db?.getFollows().orEmpty() } catch (_: Exception) { emptySet() }
        _nearbyPosts.value = try { db?.getNearbyPosts(limit = MAX_NEARBY_POSTS).orEmpty() } catch (_: Exception) { emptyList() }
        _nearbyReplies.value = try {
            db?.getAllNearbyReplies(limit = MAX_NEARBY_REPLIES)?.let(::capNearbyReplies).orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        _alerts.value = try { db?.getAlerts().orEmpty() } catch (_: Exception) { emptyList() }
        _deletedPostIds.value = try { db?.getDeletedPostIds().orEmpty() } catch (_: Exception) { emptySet() }
        _pendingPublishes.value = try { db?.getPendingPublishes().orEmpty() } catch (_: Exception) { emptyList() }
        queueProfiles(_follows.value + _nearbyPosts.value.map { it.pubkey } + _nearbyReplies.value.map { it.pubkey })
        refreshStatsLocked(app, _posts.value.map { it.id } + _nearbyPosts.value.map { it.id })
        if (wasHomeActive && !offlineForTests) {
            startHome(app)
        }
        if (!FeedAccount.state.value.createdHere) {
            scope.launch(Dispatchers.IO) { syncOwnContactList(app) }
            if (!FeedAccount.isRelayListSynced(app)) {
                FeedAccount.state.value.publicKeyHex?.let { myPub ->
                    scope.launch(Dispatchers.IO) { fetchRelayList(app, myPub) }
                }
            }
        } else if (!offlineForTests) {
            scope.launch(Dispatchers.IO) { refreshStarterPackIfEligible(app) }
        }
    }

    /**
     * Best-effort NIP-51 kind 39089 starter pack refresh for locally created accounts.
     * Times out after [StarterPacks.FETCH_TIMEOUT_MS] and silently keeps the built-in fallback.
     * Never drops real friends the user already followed (including offline mesh peers).
     */
    private suspend fun refreshStarterPackIfEligible(app: Context) {
        if (offlineForTests || !FeedAccount.state.value.createdHere) return
        val fetched = try {
            StarterPacks.fetchFromRelays(app, chosenPoolRelays())
        } catch (_: Exception) {
            null
        } ?: return
        val db = FeedDatabase.getInstance(app)
        val current = db.getFollows().ifEmpty { _follows.value }
        val fallback = StarterPacks.fallbackFor(StarterPacks.resolveDeviceRegion())
        val merged = StarterPacks.mergeWithExistingFollows(
            existingFollows = current,
            previousFallback = fallback,
            fetchedPack = fetched,
            ownPubkeyHex = FeedAccount.state.value.publicKeyHex
        ) ?: return
        try { db.setFollows(merged) } catch (_: Exception) { }
        _follows.value = merged
        queueProfiles(merged)
        refreshHome(app)
    }

    /**
     * Downloads the newest verified kind-3 contact list for an imported account from relays before
     * any follow change is allowed to publish a replacement kind-3 event.
     */
    suspend fun syncOwnContactList(context: Context, timeoutMs: Long = 8_000): Boolean {
        val app = context.applicationContext
        FeedAccount.ensureInit(app)
        if (FeedAccount.isFollowsSynced(app)) return true
        if (offlineForTests) return false
        val pub = FeedAccount.state.value.publicKeyHex ?: return false

        return contactsSyncMutex.withLock {
            if (FeedAccount.isFollowsSynced(app)) return@withLock true
            if (relayLists[pub] == null) {
                try {
                    fetchRelayList(app, pub, timeoutMs = 3_500)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { }
            }
            val target = ownPublishRelays(app, NostrKind.CONTACTS)
            val m = manager(app, target)
            val best = AtomicReference<NostrEvent?>(null)
            val eoseRelays = ConcurrentHashMap.newKeySet<String>()
            val subId = m.subscribe(
                filter = NostrFilter(authors = listOf(pub), kinds = listOf(NostrKind.CONTACTS), limit = 5),
                handler = { ev ->
                    if (ev.pubkey.equals(pub, ignoreCase = true) && ev.kind == NostrKind.CONTACTS && isVerifiedEvent(ev)) {
                        best.updateAndGet { cur ->
                            if (cur == null || ev.createdAt > cur.createdAt || (ev.createdAt == cur.createdAt && ev.id < cur.id)) ev else cur
                        }
                    }
                },
                targetRelayUrls = target,
                owner = OWNER,
                observeOnly = true,
                onEose = { relay -> eoseRelays.add(relay) }
            )
            try {
                var waited = 0L
                var firstAt = -1L
                while (waited < timeoutMs) {
                    delay(200)
                    waited += 200
                    if (best.get() != null && firstAt < 0) firstAt = waited
                    if (best.get() != null && eoseRelays.size >= 2) break
                    if (firstAt >= 0 && waited - firstAt >= 2_500) break
                    if (best.get() == null && waited >= 1_500 && canConfirmEmptyContactList(target, eoseRelays)) break
                }
            } finally {
                try { m.unsubscribe(subId) } catch (_: Exception) { }
            }

            val winner = best.get()
            if (winner != null) {
                if (winner.createdAt >= FeedAccount.ownContactsCreatedAt(app)) {
                    val pList = winner.tags
                        .filter { it.size >= 2 && it[0] == "p" }
                        .map { it[1].trim().lowercase() }
                        .filter { HEX64.matches(it) }
                        .distinct()
                    val db = FeedDatabase.getInstance(app)
                    db.setFollows(pList)
                    val updatedFollows = db.getFollows()
                    _follows.value = updatedFollows
                    homePager.allowMore()
                    queueProfiles(updatedFollows)
                    FeedAccount.saveOwnContactsEvent(app, winner.toJsonString(), winner.createdAt)
                }
                FeedAccount.markFollowsSynced(app, true)
                return@withLock true
            }

            if (canConfirmEmptyContactList(target, eoseRelays)) {
                FeedAccount.markFollowsSynced(app, true)
                return@withLock true
            }
            false
        }
    }

    internal fun canConfirmEmptyContactList(
        targetRelays: Collection<String>,
        eoseRelays: Set<String>,
        directoryRelays: Collection<String> = this.directoryRelays
    ): Boolean {
        val normEose = eoseRelays.mapNotNull { Nip65RelayList.normalizeRelayUrl(it) }.toSet()
        val normDir = directoryRelays.mapNotNull { Nip65RelayList.normalizeRelayUrl(it) }
        val normTarget = targetRelays.mapNotNull { Nip65RelayList.normalizeRelayUrl(it) }
        if (normDir.any { it in normEose }) return true
        return normTarget.isNotEmpty() && normEose.containsAll(normTarget)
    }

    fun toggleFollow(context: Context, targetPubkey: String): FollowResult {
        val norm = targetPubkey.trim().lowercase()
        if (!HEX64.matches(norm)) return FollowResult.INVALID_KEY
        attach(context)
        _followError.value = null
        if (!FeedAccount.isFollowsSynced(context)) {
            if (_followSyncing.value) return FollowResult.CHECKING
            _followSyncing.value = true
            scope.launch(Dispatchers.IO) {
                try {
                    if (!syncOwnContactList(context)) {
                        _followError.value = "Can't reach servers. Try again in a moment."
                        return@launch
                    }
                    _followError.value = null
                    applyAndPublishFollowToggle(context, norm)
                } finally {
                    _followSyncing.value = false
                }
            }
            return FollowResult.CHECKING
        }
        return if (applyAndPublishFollowToggle(context, norm)) FollowResult.UPDATED else FollowResult.FAILED
    }

    private fun applyAndPublishFollowToggle(context: Context, norm: String): Boolean {
        val pub = FeedAccount.state.value.publicKeyHex ?: return false
        val priv = FeedAccount.privateKeyHex(context) ?: return false
        val db = FeedDatabase.getInstance(context)
        if (db.isFollowing(norm)) {
            db.removeFollow(norm)
        } else {
            db.addFollow(norm)
            queueProfile(norm)
        }
        val updated = db.getFollows()
        _follows.value = updated
        homePager.allowMore()

        val baseEvent = FeedAccount.ownContactsEventJson(context)?.let { NostrEvent.fromJsonString(it) }
        val createdAt = (System.currentTimeMillis() / 1000).toInt()
        val ev = NostrEvent.createContactList(updated, pub, priv, createdAt, baseEvent = baseEvent)
        if (!isVerifiedEvent(ev)) return false
        FeedAccount.saveOwnContactsEvent(context, ev.toJsonString(), ev.createdAt)
        publish(context, ev)
        return true
    }

    // ---------------------------------------------------- Threads & Interaction Stats

    private val statsQueue = ConcurrentHashMap.newKeySet<String>()

    /** Asks the relays for the likes, reposts and tips of these posts (batched; results land in the local cache). */
    fun requestStats(postIds: Collection<String>) {
        postIds.forEach { queueStatsSync(it) }
    }

    private fun queueStatsSync(postId: String) {
        statsQueue.add(postId)
        val appCtx = appContext ?: return
        if (statsJob?.isActive == true) return
        statsJob = scope.launch(Dispatchers.IO) {
            delay(400)
            while (statsQueue.isNotEmpty()) {
                val batch = statsQueue.take(60)
                statsQueue.removeAll(batch.toSet())
                fetchStatsBatch(appCtx, batch)
            }
        }
    }

    private suspend fun fetchStatsBatch(context: Context, postIds: List<String>) {
        if (postIds.isEmpty()) return
        val target = chosenPoolRelays()
        if (target.isEmpty()) return
        val m = manager(context, target)
        val filter = NostrFilter.Builder()
            .kinds(
                NostrKind.TEXT_NOTE,
                NostrKind.REACTION,
                NostrKind.REPOST,
                NostrKind.DELETION,
                NostrKind.KASPA_TIP_RECEIPT
            )
            .tagE(*postIds.toTypedArray())
            .limit(120)
            .build()
        val tipBatch = mutableListOf<NostrEvent>()
        var tipBatchFlushed = false
        val tipBatchLock = Any()
        fun drainTipBatch(): List<NostrEvent> = synchronized(tipBatchLock) {
            tipBatchFlushed = true
            val out = tipBatch.toList()
            tipBatch.clear()
            out
        }
        val tracker = ReadDoneTracker(readQuorumFor(target))
        val id = m.subscribe(
            filter = filter,
            handler = { ev ->
                if (ev.kind == NostrKind.KASPA_TIP_RECEIPT) {
                    val immediate = synchronized(tipBatchLock) {
                        if (!tipBatchFlushed) {
                            tipBatch += ev
                            false
                        } else true
                    }
                    if (immediate) onInteractionOrReplyEvent(context, ev, null)
                } else {
                    onInteractionOrReplyEvent(context, ev, null)
                }
            },
            targetRelayUrls = target,
            owner = OWNER,
            observeOnly = true,
            onEose = { r -> tracker.onEose(r) }
        )
        val knownInteractionIds = try {
            FeedDatabase.getInstance(context).getInteractionEventIds(postIds).take(100)
        } catch (_: Exception) {
            emptyList()
        }
        val delSubId = if (knownInteractionIds.isNotEmpty()) {
            m.subscribe(
                filter = NostrFilter.Builder()
                    .kinds(NostrKind.DELETION)
                    .tagE(*knownInteractionIds.toTypedArray())
                    .limit(100)
                    .build(),
                handler = { ev -> onInteractionOrReplyEvent(context, ev, null) },
                targetRelayUrls = target,
                owner = OWNER,
                observeOnly = true
            )
        } else {
            null
        }
        try {
            tracker.awaitDone(READ_DONE_TIMEOUT_MS)
        } finally {
            val remainingTips = drainTipBatch()
            if (remainingTips.isNotEmpty()) {
                processTipReceiptBatch(context, remainingTips, recordAsAlert = false)
            }
            try { m.unsubscribe(id) } catch (_: Exception) { }
            delSubId?.let { try { m.unsubscribe(it) } catch (_: Exception) { } }
        }
    }

    fun openThread(context: Context, rootPost: FeedPost) {
        attach(context)
        val threadRootId = rootPost.rootId ?: rootPost.id
        synchronized(threadLock) {
            threadJob?.cancel()
            threadSubId?.let { oldId -> try { NostrRelayManager.getInstance(context).unsubscribe(oldId) } catch (_: Exception) { } }
            _threadLoading.value = true
            val cachedReplies = try { FeedDatabase.getInstance(context).getRepliesForThread(threadRootId) } catch (_: Exception) { emptyList() }
            _threadReplies.value = cachedReplies.sortedBy { it.createdAt }
            cachedReplies.forEach { queueProfile(it.pubkey) }
            refreshStatsLocked(context, listOf(threadRootId) + cachedReplies.map { it.id })

            val target = chosenPoolRelays()
            val m = manager(context, target)
            val tracker = ReadDoneTracker(readQuorumFor(target))
            val filter = NostrFilter.Builder()
                .kinds(
                    NostrKind.TEXT_NOTE,
                    NostrKind.REACTION,
                    NostrKind.REPOST,
                    NostrKind.DELETION,
                    NostrKind.KASPA_TIP_RECEIPT
                )
                .tagE(threadRootId, rootPost.id)
                .limit(120)
                .build()
            threadSubId = m.subscribe(
                filter = filter,
                handler = { ev -> onInteractionOrReplyEvent(context, ev, threadRootId) },
                targetRelayUrls = target,
                owner = OWNER,
                observeOnly = true,
                onEose = { r -> tracker.onEose(r) }
            )
            threadJob = scope.launch {
                val startedAtMs = System.currentTimeMillis()
                tracker.awaitDone(READ_DONE_TIMEOUT_MS)
                _threadLoading.value = false
                val elapsedMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
                val remainingMs = (THREAD_WINDOW_MS - elapsedMs).coerceAtLeast(0L)
                if (remainingMs > 0L) delay(remainingMs)
                closeThread(context)
            }
        }
    }

    fun closeThread(context: Context) {
        synchronized(threadLock) {
            val id = threadSubId ?: run { _threadLoading.value = false; return }
            threadSubId = null
            threadJob?.cancel()
            threadJob = null
            try { NostrRelayManager.getInstance(context).unsubscribe(id) } catch (_: Exception) { }
            _threadLoading.value = false
        }
    }

    private fun onInteractionOrReplyEvent(context: Context, ev: NostrEvent, activeThreadRootId: String?) {
        val now = (System.currentTimeMillis() / 1000).toInt()
        if (ev.createdAt > now + FUTURE_SLACK_SECONDS || ev.createdAt <= 0) return
        if (ev.id.length != 64) return
        scope.launch(Dispatchers.IO) {
            processInteractionOrReplyEvent(context, ev, activeThreadRootId)
        }
    }

    internal fun processInteractionOrReplyEvent(context: Context, ev: NostrEvent, activeThreadRootId: String?) {
        val now = (System.currentTimeMillis() / 1000).toInt()
        if (ev.createdAt > now + FUTURE_SLACK_SECONDS || ev.createdAt <= 0) return
        if (ev.id.length != 64) return
        if (!isVerifiedEvent(ev)) return
        val db = FeedDatabase.getInstance(context)
        when (ev.kind) {
            NostrKind.TEXT_NOTE -> {
                if (ev.content.isBlank() || !PostFilter.isReadable(ev.content)) return
                if (isDeletedForAuthor(context, ev.id, ev.pubkey)) return
                val (replyToId, rootId, replyToPub) = parseTags(ev)
                if (replyToId == null) return
                val text = if (ev.content.length > MAX_TEXT_CHARS) ev.content.take(MAX_TEXT_CHARS) + "…" else ev.content
                val reply = FeedPost(ev.id, ev.pubkey, ev.createdAt, text, replyToId, rootId, replyToPub)
                db.putPost(reply, ev)
                queueProfile(ev.pubkey)
                if (activeThreadRootId != null && (rootId == activeThreadRootId || replyToId == activeThreadRootId)) {
                    _threadReplies.update { old -> (old + reply).distinctBy { it.id }.sortedBy { it.createdAt } }
                }
                refreshStatsLocked(context, listOfNotNull(rootId, replyToId, ev.id))
            }
            NostrKind.REACTION, NostrKind.REPOST -> {
                val targetId = ev.tags.lastOrNull { it.size >= 2 && it[0] == "e" }?.get(1) ?: return
                db.recordInteraction(ev.id, targetId, ev.pubkey, ev.kind, ev.content, ev.createdAt)
                refreshStatsLocked(context, listOf(targetId))
            }
            NostrKind.DELETION -> {
                val actor = ev.pubkey.trim().lowercase()
                val targetIds = ev.tags
                    .filter { it.size >= 2 && it[0] == "e" }
                    .map { it[1].trim().lowercase() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                val kTags = ev.tags
                    .filter { it.size >= 2 && it[0] == "k" }
                    .map { it[1].trim() }
                val mayTargetTextNote = kTags.isEmpty() || NostrKind.TEXT_NOTE.toString() in kTags
                val touchedPosts = ArrayList<String>()
                var alertsChanged = false
                var pendingRecorded = 0
                for (targetId in targetIds) {
                    val removedInteraction = db.removeInteractionByEventIdIfAuthorDetailed(targetId, actor)
                    if (removedInteraction != null) {
                        touchedPosts += removedInteraction.targetPostId
                        if (removedInteraction.kind == NostrKind.REPOST) {
                            stripRepostBannerFromMemory(removedInteraction.targetPostId, actor)
                        }
                        if (db.removeAlertByEventId(targetId)) alertsChanged = true
                    }
                    if (mayTargetTextNote) {
                        val memPost = findInMemoryPost(targetId)
                        val existingPost = memPost ?: try { db.getPost(targetId) } catch (_: Exception) { null }
                        val dbDeleted = db.deletePostIfAuthor(targetId, actor)
                        val memDeleted = memPost != null && memPost.pubkey.trim().equals(actor, ignoreCase = true)
                        if (dbDeleted || memDeleted) {
                            if (!dbDeleted) {
                                db.recordDeletedPost(targetId)
                            }
                            if (db.removeAlertByEventId(targetId)) alertsChanged = true
                            removePostFromMemory(targetId, existingPost, context)
                            if (existingPost != null) {
                                existingPost.rootId?.let { touchedPosts += it }
                                existingPost.replyToId?.let { touchedPosts += it }
                            }
                        } else if (existingPost == null && pendingRecorded < MAX_PENDING_DELETIONS_PER_EVENT) {
                            recordPendingDeletion(targetId, actor)
                            pendingRecorded++
                        }
                    }
                }
                if (alertsChanged) {
                    _alerts.value = db.getAlerts()
                }
                if (touchedPosts.isNotEmpty()) {
                    refreshStatsLocked(context, touchedPosts.distinct())
                }
            }
            NostrKind.KASPA_TIP_RECEIPT -> {
                verifyAndRecordIncomingTip(context, ev, recordAsAlert = false)
            }
        }
    }

    internal fun processTipReceiptBatch(
        context: Context,
        events: Collection<NostrEvent>,
        recordAsAlert: Boolean
    ) {
        val now = (System.currentTimeMillis() / 1000).toInt()
        val ordered = events
            .asSequence()
            .filter { it.kind == NostrKind.KASPA_TIP_RECEIPT }
            .filter { it.createdAt in 1..(now + FUTURE_SLACK_SECONDS) && it.id.length == 64 }
            .filter { isVerifiedEvent(it) }
            .sortedWith(
                compareBy<NostrEvent>(
                    { ev -> if (ev.tags.any { it.size >= 2 && it[0] == "kaspa_sig" && it[1].isNotBlank() }) 0 else 1 },
                    { it.createdAt },
                    { it.id }
                )
            )
            .toList()
        for (ev in ordered) {
            verifyAndRecordIncomingTip(context, ev, recordAsAlert = recordAsAlert)
        }
    }

    internal fun shouldCountTipOnPost(postAuthorPubkey: String?, receiptRecipientPubkey: String): Boolean =
        !postAuthorPubkey.isNullOrBlank() &&
            postAuthorPubkey.trim().equals(receiptRecipientPubkey.trim(), ignoreCase = true)

    private fun verifyAndRecordIncomingTip(
        context: Context,
        ev: NostrEvent,
        recordAsAlert: Boolean
    ): com.bitchat.android.kaspa.TipVerificationResult.Verified? {
        val db = FeedDatabase.getInstance(context)
        val pTag = ev.tags.firstOrNull { it.size >= 2 && it[0] == "p" }?.get(1)?.trim()?.lowercase()
        if (pTag != null) queueProfile(pTag)

        val api = com.bitchat.android.kaspa.KaspaTipReceiptVerifier.apiOverrideForTests
            ?: com.bitchat.android.kaspa.OkHttpKaspaApiClient()
        val verifier = com.bitchat.android.kaspa.KaspaTipReceiptVerifier(
            db = com.bitchat.android.kaspa.KaspaDatabase.getInstance(context),
            api = api
        )

        val result = kotlinx.coroutines.runBlocking {
            verifier.verify(
                ev = ev,
                claimLock = tipVerifyLock,
                onClaimed = { verified ->
                    val postsToRefresh = mutableListOf<String>()
                    verified.supersededEventId?.let { oldId ->
                        db.removeTipInteractionByEventId(oldId)?.let { postsToRefresh += it }
                        if (db.removeAlertByEventId(oldId) && !recordAsAlert) {
                            _alerts.value = db.getAlerts()
                        }
                    }
                    if (verified.postId != null) {
                        val postAuthor = findPostById(context, verified.postId)?.pubkey
                        if (shouldCountTipOnPost(postAuthor, verified.recipientPubkey)) {
                            db.recordInteraction(
                                ev.id,
                                verified.postId,
                                ev.pubkey,
                                NostrKind.KASPA_TIP_RECEIPT,
                                verified.amountSompi.toString(),
                                ev.createdAt
                            )
                            postsToRefresh += verified.postId
                        }
                    }
                    if (postsToRefresh.isNotEmpty()) {
                        refreshStatsLocked(context, postsToRefresh.distinct())
                    }
                    if (recordAsAlert) {
                        val alertActor = if (verified.senderVerified) ev.pubkey else ""
                        val alert = FeedDatabase.FeedAlert(
                            id = ev.id,
                            actorPubkey = alertActor,
                            kind = ev.kind,
                            targetPostId = verified.postId,
                            text = "Tipped you ${com.bitchat.android.kaspa.core.KaspaUnit.plain(verified.amountSompi)} KAS",
                            createdAt = ev.createdAt
                        )
                        db.putAlert(alert)
                        _alerts.value = db.getAlerts()
                        if (verified.senderVerified) queueProfile(ev.pubkey)
                    }
                }
            ) { pubkeyHex ->
                val norm = pubkeyHex.trim().lowercase()
                _profiles.value[norm]?.kaspaAddress
                    ?: db.getProfileEvent(norm)?.let { ProfileMetadata.parse(it.content)?.kaspaAddress }
                    ?: if (norm == FeedAccount.state.value.publicKeyHex?.lowercase()) {
                        FeedAccount.walletAddress(context)
                    } else null
            }
        }
        return result as? com.bitchat.android.kaspa.TipVerificationResult.Verified
    }

    private fun refreshStatsLocked(context: Context, postIds: Collection<String>) {
        if (postIds.isEmpty()) return
        val viewer = FeedAccount.state.value.publicKeyHex
        val updated = try {
            FeedDatabase.getInstance(context).getPostStats(postIds, viewer)
        } catch (_: Exception) {
            return
        }
        if (updated.isNotEmpty()) {
            _stats.update { cur -> cur + updated }
        }
    }

    // ---------------------------------------------------- Alerts (Mentions / Replies / Likes / Reposts / Tips)

    fun refreshAlerts(context: Context) {
        attach(context)
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            _alerts.value = try { FeedDatabase.getInstance(app).getAlerts() } catch (_: Exception) { emptyList() }
        }
        val myPub = FeedAccount.state.value.publicKeyHex ?: return
        synchronized(alertsLock) {
            alertsJob?.cancel()
            alertsSubId?.let { oldId -> try { NostrRelayManager.getInstance(app).unsubscribe(oldId) } catch (_: Exception) { } }
            _alertsLoading.value = true
            val target = chosenPoolRelays()
            val m = manager(app, target)
            val tracker = ReadDoneTracker(readQuorumFor(target))
            val filter = NostrFilter.Builder()
                .kinds(NostrKind.TEXT_NOTE, NostrKind.REACTION, NostrKind.REPOST, NostrKind.KASPA_TIP_RECEIPT)
                .tagP(myPub)
                .limit(60)
                .build()
            val alertTipBatch = mutableListOf<NostrEvent>()
            var alertTipFlushed = false
            val alertTipLock = Any()
            fun drainAlertTipBatch(): List<NostrEvent> = synchronized(alertTipLock) {
                alertTipFlushed = true
                val out = alertTipBatch.toList()
                alertTipBatch.clear()
                out
            }
            alertsSubId = m.subscribe(
                filter = filter,
                handler = { ev ->
                    if (ev.kind == NostrKind.KASPA_TIP_RECEIPT && !ev.pubkey.equals(myPub, ignoreCase = true)) {
                        val immediate = synchronized(alertTipLock) {
                            if (!alertTipFlushed) {
                                alertTipBatch += ev
                                false
                            } else true
                        }
                        if (immediate) onAlertEvent(app, ev, myPub)
                    } else {
                        onAlertEvent(app, ev, myPub)
                    }
                },
                targetRelayUrls = target,
                owner = OWNER,
                observeOnly = true,
                onEose = { r -> tracker.onEose(r) }
            )
            alertsJob = scope.launch {
                try {
                    tracker.awaitDone(READ_DONE_TIMEOUT_MS)
                } finally {
                    val remaining = drainAlertTipBatch()
                    if (remaining.isNotEmpty()) processTipReceiptBatch(app, remaining, recordAsAlert = true)
                }
                stopAlerts(app)
            }
        }
    }

    fun stopAlerts(context: Context) {
        synchronized(alertsLock) {
            val id = alertsSubId ?: run { _alertsLoading.value = false; return }
            alertsSubId = null
            alertsJob?.cancel()
            alertsJob = null
            try { NostrRelayManager.getInstance(context).unsubscribe(id) } catch (_: Exception) { }
            _alertsLoading.value = false
        }
    }

    private fun onAlertEvent(context: Context, ev: NostrEvent, myPub: String) {
        if (ev.pubkey.equals(myPub, ignoreCase = true)) return
        val now = (System.currentTimeMillis() / 1000).toInt()
        if (ev.createdAt > now + FUTURE_SLACK_SECONDS || ev.createdAt <= 0) return
        if (ev.id.length != 64) return
        scope.launch(Dispatchers.IO) {
            if (!isVerifiedEvent(ev)) return@launch
            if (isDeletedForAuthor(context, ev.id, ev.pubkey)) return@launch
            val targetPostId = ev.tags.lastOrNull { it.size >= 2 && it[0] == "e" }?.get(1)
            val summaryText = when (ev.kind) {
                NostrKind.TEXT_NOTE -> {
                    if (!PostFilter.isReadable(ev.content)) return@launch
                    ev.content.trim().take(240)
                }
                NostrKind.REACTION -> if (ev.content.isBlank() || ev.content == "+") "Liked your post" else "Reacted ${ev.content.take(8)}"
                NostrKind.REPOST -> "Reposted your post"
                NostrKind.KASPA_TIP_RECEIPT -> {
                    verifyAndRecordIncomingTip(context, ev, recordAsAlert = true)
                    return@launch
                }
                else -> return@launch
            }
            val alert = FeedDatabase.FeedAlert(
                id = ev.id,
                actorPubkey = ev.pubkey,
                kind = ev.kind,
                targetPostId = targetPostId,
                text = summaryText,
                createdAt = ev.createdAt
            )
            val db = FeedDatabase.getInstance(context)
            db.putAlert(alert)
            if (ev.kind == NostrKind.TEXT_NOTE && ev.content.isNotBlank()) {
                val (replyToId, rootId, replyToPub) = parseTags(ev)
                db.putPost(
                    FeedPost(ev.id, ev.pubkey, ev.createdAt, ev.content.take(MAX_TEXT_CHARS), replyToId, rootId, replyToPub),
                    ev
                )
            }
            _alerts.value = db.getAlerts()
            queueProfile(ev.pubkey)
        }
    }

    // ---------------------------------------------------- Profiles in the feed

    private val profileQueue = ConcurrentHashMap.newKeySet<String>()

    fun queueProfiles(pubkeys: Collection<String>) {
        pubkeys.forEach { queueProfile(it) }
    }

    internal fun queuedProfilePubkeysForTests(): Set<String> = profileQueue.toSet()

    private fun isProfileFresh(normPubkey: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val fetchedAt = profileFetchedFromRelayAtMs[normPubkey] ?: return false
        return nowMs - fetchedAt < PROFILE_REFRESH_TTL_MS
    }

    fun queueProfile(pubkey: String) {
        val norm = pubkey.trim().lowercase()
        if (!HEX64.matches(norm)) return
        val nowMs = System.currentTimeMillis()
        if (profileEvents.containsKey(norm) && (offlineForTests || isProfileFresh(norm, nowMs))) return
        val lastAttempt = profileAttemptedAtMs[norm]
        if (lastAttempt != null && nowMs - lastAttempt < PROFILE_RETRY_COOLDOWN_MS) return
        profileQueue.add(norm)
        if (offlineForTests) return
        val appCtx = appContext ?: return
        if (profileJob?.isActive == true) return
        profileJob = scope.launch {
            delay(1_200) // gather a batch
            while (profileQueue.isNotEmpty()) {
                val batch = profileQueue.take(PROFILE_BATCH)
                profileQueue.removeAll(batch.toSet())
                val now = System.currentTimeMillis()
                batch.forEach { profileAttemptedAtMs[it] = now }
                fetchProfilesBatch(appCtx, batch)
            }
        }
    }

    /** Forces a fresh kind-0 relay check for [pubkeys] even if an older profile is cached locally. */
    fun refreshProfiles(pubkeys: Collection<String>) {
        if (pubkeys.isEmpty() || offlineForTests) return
        val normalized = pubkeys.asSequence()
            .map { it.trim().lowercase() }
            .filter { HEX64.matches(it) }
            .distinct()
            .toList()
        if (normalized.isEmpty()) return
        normalized.forEach { norm ->
            profileFetchedFromRelayAtMs.remove(norm)
            profileAttemptedAtMs.remove(norm)
        }
        queueProfiles(normalized)
    }

    /** Retries profile metadata fetches for visible feed/follow authors whose kind-0 hasn't arrived yet. */
    fun retryMissingProfiles() {
        val missing = buildSet {
            addAll(_follows.value)
            _posts.value.forEach { add(it.pubkey) }
            ForYouFeed.posts.value.forEach { add(it.pubkey) }
        }.map { it.trim().lowercase() }
            .filter { HEX64.matches(it) && (!profileEvents.containsKey(it) || !isProfileFresh(it)) }
        if (missing.isEmpty()) return
        missing.forEach { profileAttemptedAtMs.remove(it) }
        queueProfiles(missing)
    }

    @Volatile private var appContext: Context? = null

    private suspend fun fetchProfilesBatch(context: Context, authors: List<String>) {
        val target = profileRelaysForRead()
        val m = manager(context, target)
        val wanted = authors.toSet()
        // Wait for up to 4 EOSEs (bounded by READ_DONE_TIMEOUT_MS) so 2 stale relays cannot cut
        // off purplepag.es or updated relays carrying a newer kind-0 kaspa_address.
        val profileQuorum = minOf(target.size, maxOf(READ_EOSE_QUORUM, 4))
        val tracker = ReadDoneTracker(profileQuorum)
        val id = m.subscribe(
            filter = NostrFilter(authors = authors, kinds = listOf(NostrKind.METADATA), limit = authors.size * 2),
            handler = { ev -> onProfileEvent(ev, wanted) },
            targetRelayUrls = target,
            owner = OWNER,
            observeOnly = true,
            onEose = { relay -> tracker.onEose(relay) }
        )
        try {
            tracker.awaitDone(READ_DONE_TIMEOUT_MS)
        } finally {
            try { m.unsubscribe(id) } catch (e: Exception) { }
            // If no relay replied at all (e.g. still connecting or offline), allow immediate retry once online.
            if (tracker.eoseCount() == 0) {
                authors.forEach { profileAttemptedAtMs.remove(it) }
            } else {
                val now = System.currentTimeMillis()
                authors.forEach { profileFetchedFromRelayAtMs[it] = now }
            }
        }
    }

    private fun onProfileEvent(ev: NostrEvent, wanted: Set<String>) {
        if (ev.pubkey !in wanted) return
        scope.launch {
            if (!ProfileVerifier.isAcceptable(ev, ev.pubkey)) return@launch
            val best = profileEvents.compute(ev.pubkey) { _, cur -> ProfileVerifier.newer(cur, ev) } ?: return@launch
            if (best.id != ev.id) return@launch
            appContext?.let { ctx ->
                try { FeedDatabase.getInstance(ctx).putProfileIfNewer(best) } catch (_: Exception) { }
            }
            val parsed = ProfileMetadata.parse(best.content) ?: return@launch
            _profiles.update { old ->
                val m = if (old.size >= MAX_PROFILES) old.entries.drop(old.size / 2).associate { it.key to it.value } else old
                m + (ev.pubkey to parsed)
            }
        }
    }

    /**
     * Checks [authorPubkeyHex]'s latest verified kind-3 contact list once per session when we
     * already follow them and don't yet have a mutual-follow record, caching follow-back status
     * in [FeedDatabase].
     */
    fun checkFollowerStatusIfFollowed(context: Context, authorPubkeyHex: String) {
        val norm = authorPubkeyHex.trim().lowercase()
        if (!HEX64.matches(norm) || offlineForTests) return
        val app = context.applicationContext
        val ownPub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase() ?: return
        if (norm == ownPub) return
        val db = try { FeedDatabase.getInstance(app) } catch (_: Exception) { return }
        if (!db.isFollowing(norm)) return
        if (!requestedFollowerChecks.add(norm)) return

        scope.launch(Dispatchers.IO) {
            try {
                val target = chosenPoolRelays()
                if (target.isEmpty()) return@launch
                val m = manager(app, target)
                val best = AtomicReference<NostrEvent?>(null)
                val tracker = ReadDoneTracker(readQuorumFor(target))
                val subId = m.subscribe(
                    filter = NostrFilter(authors = listOf(norm), kinds = listOf(NostrKind.CONTACTS), limit = 3),
                    handler = { ev ->
                        if (ev.pubkey.equals(norm, ignoreCase = true) && ev.kind == NostrKind.CONTACTS && isVerifiedEvent(ev)) {
                            best.updateAndGet { cur ->
                                if (cur == null || ev.createdAt > cur.createdAt || (ev.createdAt == cur.createdAt && ev.id < cur.id)) ev else cur
                            }
                            if (tracker.eoseCount() >= 1) tracker.completeEarly()
                        }
                    },
                    targetRelayUrls = target,
                    owner = OWNER,
                    observeOnly = true,
                    onEose = { relay ->
                        tracker.onEose(relay)
                        if (best.get() != null) tracker.completeEarly()
                    }
                )
                try {
                    tracker.awaitDone(READ_DONE_TIMEOUT_MS)
                } finally {
                    try { m.unsubscribe(subId) } catch (_: Exception) { }
                }
                val winner = best.get() ?: return@launch
                val followed = winner.tags
                    .filter { it.size >= 2 && it[0] == "p" }
                    .map { it[1].trim().lowercase() }
                    .filter { HEX64.matches(it) }
                db.recordContactListFollowCheck(
                    authorPubkeyHex = norm,
                    followedPubkeys = followed,
                    ownPubkeyHex = ownPub,
                    observedAtMs = winner.createdAt.toLong() * 1000L
                )
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------- NIP-65 Relay Lists (kind 10002)

    fun ownWriteRelays(context: Context): List<String> {
        val pub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase() ?: return emptyList()
        val entries = relayEntriesFor(context, pub)
        return Nip65RelayList.ownWriteRelays(entries)
    }

    fun ownPublishRelays(context: Context, kind: Int): List<String> {
        val pub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
        val entries = if (pub != null) relayEntriesFor(context, pub) else emptyList()
        return Nip65RelayList.targetRelaysForOwnPublish(kind, chosenPoolRelays(context), directoryRelays, entries)
    }

    fun feedReadRelays(context: Context): List<String> {
        val chosenPool = chosenPoolRelays(context)
        val follows = _follows.value.ifEmpty {
            try { FeedDatabase.getInstance(context).getFollows() } catch (_: Exception) { emptySet() }
        }
        val followRelayLists = HashMap<String, List<Nip65RelayList.RelayEntry>>(relayLists)
        follows.forEach { pk ->
            val norm = pk.trim().lowercase()
            if (!followRelayLists.containsKey(norm)) {
                val entries = relayEntriesFor(context, norm)
                if (entries.isNotEmpty()) followRelayLists[norm] = entries
            }
        }
        val base = Nip65RelayList.targetRelaysForFeedRead(chosenPool, followRelayLists, follows)
            .filterNot { com.bitchat.android.nostr.RelayHealth.shared.isDroppedOut(it) }
        return try {
            NostrRelayManager.getInstance(context).rankRelaysByLatency(base)
        } catch (_: Exception) {
            base
        }
    }

    private fun relayEntriesFor(context: Context, pubkeyHex: String): List<Nip65RelayList.RelayEntry> {
        val norm = pubkeyHex.trim().lowercase()
        relayLists[norm]?.let { return it }
        val cached = try { FeedDatabase.getInstance(context).getRelayListEvent(norm) } catch (_: Exception) { null }
            ?: return emptyList()
        val parsed = Nip65RelayList.parse(cached)
        relayLists[norm] = parsed
        return parsed
    }

    internal fun canConfirmEmptyRelayList(
        targetRelays: Collection<String>,
        eoseRelays: Set<String>,
        directoryRelays: Collection<String> = this.directoryRelays
    ): Boolean = canConfirmEmptyContactList(targetRelays, eoseRelays, directoryRelays)

    internal fun shouldPublishDefaultRelayList(context: Context, pubkeyHex: String): Boolean {
        val norm = pubkeyHex.trim().lowercase()
        if (!HEX64.matches(norm)) return false
        if (!FeedAccount.isRelayListSynced(context)) return false
        if (relayLists[norm]?.isNotEmpty() == true) return false
        val existing = try { FeedDatabase.getInstance(context).getRelayListEvent(norm) } catch (_: Exception) { null }
        return existing == null
    }

    suspend fun fetchRelayList(context: Context, pubkeyHex: String, timeoutMs: Long = 4_500): List<Nip65RelayList.RelayEntry> {
        val norm = pubkeyHex.trim().lowercase()
        if (!HEX64.matches(norm) || offlineForTests) return emptyList()
        val app = context.applicationContext
        val isOwn = norm.equals(FeedAccount.state.value.publicKeyHex, ignoreCase = true)
        val target = profileRelaysForRead()
        val m = manager(app, target)
        val best = AtomicReference<NostrEvent?>(null)
        val eoseRelays = ConcurrentHashMap.newKeySet<String>()
        val tracker = ReadDoneTracker(readQuorumFor(target))
        val subId = m.subscribe(
            filter = NostrFilter(authors = listOf(norm), kinds = listOf(NostrKind.RELAY_LIST), limit = 3),
            handler = { ev ->
                if (ev.pubkey.equals(norm, ignoreCase = true) && ev.kind == NostrKind.RELAY_LIST && isVerifiedEvent(ev)) {
                    best.updateAndGet { cur -> ProfileVerifier.newer(cur, ev) }
                    if (!isOwn && tracker.eoseCount() >= 1) tracker.completeEarly()
                }
            },
            targetRelayUrls = target,
            owner = OWNER,
            observeOnly = true,
            onEose = { r ->
                eoseRelays.add(r)
                tracker.onEose(r)
                if (!isOwn && best.get() != null) tracker.completeEarly()
            }
        )
        try {
            if (isOwn) {
                var waited = 0L
                while (waited < timeoutMs) {
                    delay(200)
                    waited += 200
                    if (best.get() != null && eoseRelays.isNotEmpty() && waited >= 1_200) break
                    if (best.get() == null && waited >= 1_200 && canConfirmEmptyRelayList(target, eoseRelays)) break
                }
            } else {
                tracker.awaitDone(minOf(timeoutMs, READ_DONE_TIMEOUT_MS))
            }
        } finally {
            try { m.unsubscribe(subId) } catch (_: Exception) { }
        }
        val winner = best.get()
        if (winner == null) {
            if (isOwn && canConfirmEmptyRelayList(target, eoseRelays)) {
                FeedAccount.markRelayListSynced(app, true)
            } else if (!isOwn && eoseRelays.isNotEmpty()) {
                // Remember empty NIP-65 lookup for this session so authors without kind-10002
                // don't incur repeated serial lookup latency before every profile/tip fetch.
                relayLists.putIfAbsent(norm, emptyList())
            }
            return relayEntriesFor(app, norm)
        }
        val stored = try { FeedDatabase.getInstance(app).putRelayListIfNewer(winner) } catch (_: Exception) { winner }
        val parsed = Nip65RelayList.parse(stored)
        relayLists[norm] = parsed
        if (isOwn) FeedAccount.markRelayListSynced(app, true)
        return parsed
    }

    private fun queueAuthorRelayLists(context: Context, authors: Collection<String>) {
        if (offlineForTests || authors.isEmpty()) return
        val missing = authors.map { it.trim().lowercase() }
            .filter { HEX64.matches(it) && !relayLists.containsKey(it) && requestedRelayLists.add(it) }
            .take(30)
        if (missing.isEmpty()) return
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            val target = profileRelaysForRead()
            val m = manager(app, target)
            val beforeReadRelays = feedReadRelays(app).toSet()
            val discoveredAny = AtomicBoolean(false)
            val pendingJobs = CopyOnWriteArrayList<Job>()
            val tracker = ReadDoneTracker(readQuorumFor(target))
            val id = m.subscribe(
                filter = NostrFilter(authors = missing, kinds = listOf(NostrKind.RELAY_LIST), limit = missing.size * 2),
                handler = { ev ->
                    if (ev.kind == NostrKind.RELAY_LIST && ev.pubkey in missing && isVerifiedEvent(ev)) {
                        pendingJobs += scope.launch(Dispatchers.IO) {
                            val winner = try { FeedDatabase.getInstance(app).putRelayListIfNewer(ev) } catch (_: Exception) { ev }
                            val parsed = Nip65RelayList.parse(winner)
                            relayLists[ev.pubkey.lowercase()] = parsed
                            if (parsed.any { it.write && it.url !in beforeReadRelays }) {
                                discoveredAny.set(true)
                            }
                        }
                    }
                },
                targetRelayUrls = target,
                owner = OWNER,
                observeOnly = true,
                onEose = { r -> tracker.onEose(r) }
            )
            try {
                tracker.awaitDone(READ_DONE_TIMEOUT_MS)
            } finally {
                try { m.unsubscribe(id) } catch (_: Exception) { }
                if (tracker.eoseCount() == 0) {
                    // Offline or unreachable relays: allow retry once connectivity returns.
                    missing.forEach { requestedRelayLists.remove(it) }
                }
            }
            pendingJobs.forEach { job ->
                try { job.join() } catch (_: Exception) { }
            }
            if (discoveredAny.get()) {
                refreshHomeIfActive(app)
            }
        }
    }

    // ------------------------------------------------- Single profile & author notes lookup

    /**
     * Looks up the newest verified kind 0 of [pubkeyHex] on the feed and directory relays.
     * Waits up to [timeoutMs]; finishes early once EOSE confirms responses across relays.
     */
    suspend fun fetchLatestProfile(context: Context, pubkeyHex: String, timeoutMs: Long = 10_000): ProfileFetch =
        withContext(Dispatchers.IO) {
            attach(context)
            val norm = pubkeyHex.trim().lowercase()
            fetchLatestProfileOverrideForTests?.invoke(norm)?.let { return@withContext it }
            if (offlineForTests) return@withContext ProfileFetch(null, 0, 0, 0)
            val deadlineMs = System.currentTimeMillis() + timeoutMs.coerceAtLeast(500L)
            // For short-timeout pre-tip checks (<= 3s), skip serial NIP-65 lookup so the full
            // budget goes directly to querying all healthy pool relays + directory relays in parallel.
            if (relayLists[norm] == null && timeoutMs > 3_000L) {
                try {
                    fetchRelayList(context, norm, timeoutMs = minOf(1_500L, timeoutMs / 3))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { }
            }
            val app = context.applicationContext
            val profRelays = (healthyPoolRelays(context) + directoryRelays).distinct()
            val authorWrite = Nip65RelayList.capAuthorWriteRelays(relayEntriesFor(context, norm), profRelays)
            val target = (profRelays + authorWrite).distinct()
            val m = manager(context, target)
            val best = AtomicReference<NostrEvent?>(null)
            val versions = ConcurrentHashMap.newKeySet<String>()
            val eoseRelays = ConcurrentHashMap.newKeySet<String>()
            val subId = m.subscribe(
                filter = NostrFilter(authors = listOf(norm), kinds = listOf(NostrKind.METADATA), limit = 5),
                handler = { ev ->
                    if (ProfileVerifier.isAcceptable(ev, norm)) {
                        versions.add(ev.id)
                        best.updateAndGet { cur -> ProfileVerifier.newer(cur, ev) }
                        // Publish strictly newer verified profiles immediately so pre-tip checks
                        // don't wait for slower relays or full EOSE quorum.
                        val chosen = profileEvents.compute(norm) { _, cur -> ProfileVerifier.newer(cur, ev) }
                        if (chosen != null && chosen.id == ev.id) {
                            scope.launch(Dispatchers.IO) {
                                try { FeedDatabase.getInstance(app).putProfileIfNewer(chosen) } catch (_: Exception) { }
                            }
                            ProfileMetadata.parse(chosen.content)?.let { parsed ->
                                _profiles.update { old -> old + (norm to parsed) }
                            }
                        }
                    }
                },
                targetRelayUrls = target,
                owner = OWNER,
                observeOnly = true,
                onEose = { relay -> eoseRelays.add(relay) }
            )
            try {
                var waited = 0L
                var firstAt = -1L
                val desiredQuorum = minOf(target.size, 4)
                while (System.currentTimeMillis() < deadlineMs) {
                    val remaining = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
                    if (remaining == 0L) break
                    val step = minOf(250L, remaining)
                    delay(step)
                    waited += step
                    if (best.get() != null && firstAt < 0) firstAt = waited
                    if (best.get() != null && eoseRelays.size >= desiredQuorum) break
                    if (firstAt >= 0 && waited - firstAt >= 3_000) break
                    val connectedNow = m.relays.value.count { it.url in target && it.isConnected }
                    if (connectedNow > 0 && eoseRelays.size >= connectedNow && waited >= 1_500) break
                }
            } finally {
                try { m.unsubscribe(subId) } catch (e: Exception) { }
            }
            val winner = best.get()
            if (winner != null || eoseRelays.isNotEmpty()) {
                profileFetchedFromRelayAtMs[norm] = System.currentTimeMillis()
            }
            if (winner != null) {
                val chosen = profileEvents.compute(norm) { _, cur -> ProfileVerifier.newer(cur, winner) } ?: winner
                try { FeedDatabase.getInstance(app).putProfileIfNewer(chosen) } catch (_: Exception) { }
                ProfileMetadata.parse(chosen.content)?.let { parsed ->
                    _profiles.update { old -> old + (norm to parsed) }
                }
            }
            val connected = m.relays.value.count { r -> r.url in target && r.isConnected }
            ProfileFetch(winner, versions.size, connected, eoseRelays.size)
        }

    /** Fetches recent public notes for a single author. */
    suspend fun fetchAuthorPosts(context: Context, pubkeyHex: String, timeoutMs: Long = READ_DONE_TIMEOUT_MS): List<FeedPost> =
        withContext(Dispatchers.IO) {
            attach(context)
            val norm = pubkeyHex.trim().lowercase()
            queueProfile(norm)
            if (!offlineForTests && relayLists[norm] == null) {
                try {
                    fetchRelayList(context, norm, timeoutMs = 2_000)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { }
            }
            val pool = healthyPoolRelays(context)
            val authorWrite = Nip65RelayList.capAuthorWriteRelays(relayEntriesFor(context, norm), pool)
            val target = (pool + authorWrite).distinct()
            val m = manager(context, target)
            val found = ConcurrentHashMap<String, NostrEvent>()
            val tracker = ReadDoneTracker(readQuorumFor(target))
            val subId = m.subscribe(
                filter = NostrFilter.textNotesFrom(listOf(norm), limit = 25),
                handler = { ev ->
                    if (ev.pubkey.equals(norm, ignoreCase = true) && ev.kind == NostrKind.TEXT_NOTE && ev.content.isNotBlank() && PostFilter.isReadable(ev.content)) {
                        found[ev.id] = ev
                    }
                },
                targetRelayUrls = target,
                owner = OWNER,
                observeOnly = true,
                onEose = { r -> tracker.onEose(r) }
            )
            try {
                tracker.awaitDone(minOf(timeoutMs, READ_DONE_TIMEOUT_MS))
            } finally {
                try { m.unsubscribe(subId) } catch (_: Exception) { }
            }
            val db = FeedDatabase.getInstance(context)
            found.values.forEach { ev ->
                if (isVerifiedEvent(ev)) {
                    if (isDeletedForAuthor(context, ev.id, ev.pubkey)) return@forEach
                    NostrEntityLinks.rememberTags(ev)
                    val (replyToId, rootId, replyToPub) = parseTags(ev)
                    val post = FeedPost(ev.id, ev.pubkey, ev.createdAt, ev.content.take(MAX_TEXT_CHARS), replyToId, rootId, replyToPub)
                    try { db.putPost(post, ev) } catch (_: Exception) { }
                }
            }
            val list = getPostsByAuthor(context, pubkeyHex)
            refreshStatsLocked(context, list.map { it.id })
            list
        }

    /** Fetches a single post by event ID from relays and caches it locally. */
    suspend fun fetchPostById(context: Context, postId: String, timeoutMs: Long = READ_DONE_TIMEOUT_MS): FeedPost? =
        withContext(Dispatchers.IO) {
            val cleanId = postId.trim().lowercase()
            if (cleanId.isEmpty()) return@withContext null
            if (isPostDeleted(context, cleanId)) return@withContext null
            findPostById(context, cleanId)?.let { return@withContext it }
            if (offlineForTests) return@withContext null
            attach(context)
            val target = chosenPoolRelays()
            val m = manager(context, target)
            val found = java.util.concurrent.atomic.AtomicReference<NostrEvent?>(null)
            val tracker = ReadDoneTracker(readQuorumFor(target))
            val subId = m.subscribe(
                filter = NostrFilter.forEvents(listOf(cleanId)),
                handler = { ev ->
                    if (ev.id.equals(cleanId, ignoreCase = true) && ev.kind == NostrKind.TEXT_NOTE &&
                        ev.content.isNotBlank() && isVerifiedEvent(ev)
                    ) {
                        if (found.compareAndSet(null, ev)) {
                            tracker.completeEarly()
                        }
                    }
                },
                targetRelayUrls = target,
                owner = OWNER,
                observeOnly = true,
                onEose = { r -> tracker.onEose(r) }
            )
            try {
                tracker.awaitDone(minOf(timeoutMs, READ_DONE_TIMEOUT_MS))
            } finally {
                try { m.unsubscribe(subId) } catch (_: Exception) { }
            }
            val ev = found.get() ?: return@withContext null
            if (isDeletedForAuthor(context, ev.id, ev.pubkey)) return@withContext null
            NostrEntityLinks.rememberTags(ev)
            val (replyToId, rootId, replyToPub) = parseTags(ev)
            val post = FeedPost(ev.id, ev.pubkey, ev.createdAt, ev.content.take(MAX_TEXT_CHARS), replyToId, rootId, replyToPub)
            try { FeedDatabase.getInstance(context).putPost(post, ev) } catch (_: Exception) { }
            queueProfile(post.pubkey)
            refreshStatsLocked(context, listOf(post.id))
            post
        }

    /**
     * Resolves quoted event IDs for inline quote cards (from memory, SQLite, or batched relay
     * lookup), verifying every fetched event via [isVerifiedEvent] and keeping [quotedPosts]
     * bounded to [MAX_QUOTED_POSTS].
     */
    fun queueQuotedPosts(context: Context, ids: Collection<String>) {
        if (ids.isEmpty()) return
        val app = context.applicationContext
        appContext = app
        val nowMs = System.currentTimeMillis()
        var queuedAny = false
        for (raw in ids) {
            val norm = raw.trim().lowercase()
            if (!HEX64.matches(norm)) continue
            if (_quotedPosts.value.containsKey(norm)) continue
            val inMemory = _posts.value.firstOrNull { it.id.equals(norm, ignoreCase = true) }
                ?: _nearbyPosts.value.firstOrNull { it.id.equals(norm, ignoreCase = true) }
                ?: _threadReplies.value.firstOrNull { it.id.equals(norm, ignoreCase = true) }
            if (inMemory != null) {
                recordQuotedPost(inMemory)
                queueProfile(inMemory.pubkey)
                continue
            }
            val lastAttempt = quotedAttemptedAtMs[norm]
            if (lastAttempt != null && nowMs - lastAttempt < QUOTED_RETRY_COOLDOWN_MS) continue
            if (quotedPostQueue.add(norm)) queuedAny = true
        }
        if (!queuedAny && quotedPostQueue.isEmpty()) return
        if (quotedPostsJob?.isActive == true) return
        quotedPostsJob = scope.launch(Dispatchers.IO) {
            delay(250)
            while (quotedPostQueue.isNotEmpty()) {
                val batch = quotedPostQueue.take(QUOTED_BATCH)
                quotedPostQueue.removeAll(batch.toSet())
                val db = try { FeedDatabase.getInstance(app) } catch (_: Exception) { null }
                val missing = ArrayList<String>(batch.size)
                for (id in batch) {
                    if (_quotedPosts.value.containsKey(id)) continue
                    val cached = try { db?.getPost(id) } catch (_: Exception) { null }
                    if (cached != null) {
                        recordQuotedPost(cached)
                        queueProfile(cached.pubkey)
                    } else {
                        missing.add(id)
                    }
                }
                if (missing.isEmpty() || offlineForTests) continue
                val attemptNow = System.currentTimeMillis()
                missing.forEach { quotedAttemptedAtMs[it] = attemptNow }
                val fetched = fetchPostsByIds(app, missing, clearAttemptOnZeroEose = true)
                fetched.values.forEach { post ->
                    recordQuotedPost(post)
                    queueProfile(post.pubkey)
                }
            }
        }
    }

    private fun recordQuotedPost(post: FeedPost) {
        val normId = post.id.trim().lowercase()
        if (!HEX64.matches(normId)) return
        _quotedPosts.update { old ->
            if (old[normId] == post) return@update old
            val updated = if (old.size >= MAX_QUOTED_POSTS && !old.containsKey(normId)) {
                val trimmed = LinkedHashMap<String, FeedPost>(MAX_QUOTED_POSTS)
                old.entries.drop(old.size - MAX_QUOTED_POSTS + 1).forEach { trimmed[it.key] = it.value }
                trimmed
            } else {
                LinkedHashMap(old)
            }
            updated[normId] = post
            updated
        }
    }

    private suspend fun fetchPostsByIds(
        context: Context,
        ids: List<String>,
        timeoutMs: Long = READ_DONE_TIMEOUT_MS,
        clearAttemptOnZeroEose: Boolean = false
    ): Map<String, FeedPost> = withContext(Dispatchers.IO) {
        val cleanIds = ids.map { it.trim().lowercase() }.filter { HEX64.matches(it) }.distinct().take(QUOTED_BATCH)
        if (cleanIds.isEmpty() || offlineForTests) return@withContext emptyMap()
        attach(context)
        val target = chosenPoolRelays(context)
        if (target.isEmpty()) return@withContext emptyMap()
        val m = manager(context, target)
        val wanted = cleanIds.toHashSet()
        val found = ConcurrentHashMap<String, NostrEvent>()
        val tracker = ReadDoneTracker(readQuorumFor(target))
        val nowSeconds = (System.currentTimeMillis() / 1000).toInt()
        val subId = m.subscribe(
            filter = NostrFilter(ids = cleanIds, kinds = listOf(NostrKind.TEXT_NOTE), limit = cleanIds.size),
            handler = { ev ->
                val normId = ev.id.trim().lowercase()
                if (normId in wanted &&
                    ev.kind == NostrKind.TEXT_NOTE &&
                    ev.content.isNotBlank() &&
                    PostFilter.isReadable(ev.content) &&
                    ev.createdAt in 1..(nowSeconds + FUTURE_SLACK_SECONDS) &&
                    isVerifiedEvent(ev)
                ) {
                    found.putIfAbsent(normId, ev)
                    if (found.size >= wanted.size) tracker.completeEarly()
                }
            },
            targetRelayUrls = target,
            owner = OWNER,
            observeOnly = true,
            onEose = { r -> tracker.onEose(r) }
        )
        try {
            tracker.awaitDone(minOf(timeoutMs, READ_DONE_TIMEOUT_MS))
        } finally {
            try { m.unsubscribe(subId) } catch (_: Exception) { }
            if (clearAttemptOnZeroEose && tracker.eoseCount() == 0) {
                cleanIds.forEach { quotedAttemptedAtMs.remove(it) }
            }
        }
        if (found.isEmpty()) return@withContext emptyMap()
        val db = try { FeedDatabase.getInstance(context) } catch (_: Exception) { null }
        val result = HashMap<String, FeedPost>(found.size)
        for ((normId, ev) in found) {
            if (isDeletedForAuthor(context, normId, ev.pubkey)) continue
            NostrEntityLinks.rememberTags(ev)
            val (replyToId, rootId, replyToPub) = parseTags(ev)
            val text = if (ev.content.length > MAX_TEXT_CHARS) ev.content.take(MAX_TEXT_CHARS) + "…" else ev.content
            val post = FeedPost(ev.id, ev.pubkey, ev.createdAt, text, replyToId, rootId, replyToPub)
            try { db?.putPost(post, ev) } catch (_: Exception) { }
            result[normId] = post
        }
        result
    }

    /** Fetches recent kind-1 posts tagged with `#<hashtag>` from feed relays. */
    suspend fun fetchPostsByHashtag(context: Context, hashtag: String, timeoutMs: Long = READ_DONE_TIMEOUT_MS): List<FeedPost> =
        withContext(Dispatchers.IO) {
            val cleanTag = hashtag.trim().removePrefix("#").lowercase()
            if (cleanTag.isEmpty() || offlineForTests) return@withContext emptyList()
            attach(context)
            val target = chosenPoolRelays()
            val m = manager(context, target)
            val found = ConcurrentHashMap<String, NostrEvent>()
            val tracker = ReadDoneTracker(readQuorumFor(target))
            val subId = m.subscribe(
                filter = NostrFilter.hashtagNotes(cleanTag, limit = 25),
                handler = { ev ->
                    if (ev.kind == NostrKind.TEXT_NOTE && ev.content.isNotBlank() &&
                        PostFilter.isReadable(ev.content) && isVerifiedEvent(ev)
                    ) {
                        found[ev.id] = ev
                    }
                },
                targetRelayUrls = target,
                owner = OWNER,
                observeOnly = true,
                onEose = { r -> tracker.onEose(r) }
            )
            try {
                tracker.awaitDone(minOf(timeoutMs, READ_DONE_TIMEOUT_MS))
            } finally {
                try { m.unsubscribe(subId) } catch (_: Exception) { }
            }
            val db = FeedDatabase.getInstance(context)
            val results = found.values
                .filterNot { isDeletedForAuthor(context, it.id, it.pubkey) }
                .map { ev ->
                    val (replyToId, rootId, replyToPub) = parseTags(ev)
                    val post = FeedPost(ev.id, ev.pubkey, ev.createdAt, ev.content.take(MAX_TEXT_CHARS), replyToId, rootId, replyToPub)
                    try { db.putPost(post, ev) } catch (_: Exception) { }
                    post
                }.sortedByDescending { it.createdAt }
            queueProfiles(results.map { it.pubkey }.distinct())
            results
        }

    // ------------------------------------------------------------ Publishing

    /** Queues [event] durably in SQLite and sends it to the feed/profile/write relays. */
    fun publish(context: Context, event: NostrEvent, baseCreatedAt: Int = 0) {
        attach(context)
        val db = FeedDatabase.getInstance(context)
        try {
            db.enqueuePublish(event, baseCreatedAt)
            _pendingPublishes.value = db.getPendingPublishes()
        } catch (_: Exception) { }

        // Only publish a default NIP-65 kind-10002 relay list once this account is confirmed to have none.
        if (event.kind != NostrKind.RELAY_LIST) {
            val myPub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
            if (myPub != null &&
                event.pubkey.equals(myPub, ignoreCase = true) &&
                shouldPublishDefaultRelayList(context, myPub) &&
                autoRelayListPublishedFor.add(myPub)
            ) {
                val priv = FeedAccount.privateKeyHex(context)
                if (priv != null) {
                    val defaultList = chosenPoolRelays().ifEmpty { relays }
                    val rlEv = NostrEvent.createRelayList(defaultList.map { it to null }, myPub, priv)
                    if (isVerifiedEvent(rlEv)) {
                        try { db.putRelayListIfNewer(rlEv) } catch (_: Exception) { }
                        relayLists[myPub] = Nip65RelayList.parse(rlEv)
                        try {
                            db.enqueuePublish(rlEv)
                            _pendingPublishes.value = db.getPendingPublishes()
                        } catch (_: Exception) { }
                        if (!offlineForTests) {
                            val profTargets = profileRelaysForRead()
                            manager(context, profTargets).sendEvent(rlEv, profTargets)
                        }
                    }
                }
            }
        }

        if (offlineForTests) return
        val target = publishTargetsForEvent(context, event.kind)
        val m = manager(context, target)
        // For profile updates, do not enqueue into NostrRelayManager's blind memory queue when offline;
        // let flushOutbox verify against servers on reconnect first so a newer server copy is never overwritten.
        if (event.kind == NostrKind.METADATA && m.relays.value.none { it.url in target && it.isConnected }) {
            com.bitchat.android.gateway.GatewayService.shared.onOutboxUpdated()
            return
        }
        m.sendEvent(event, target)
        if (m.relays.value.none { it.isConnected }) {
            com.bitchat.android.gateway.GatewayService.shared.onOutboxUpdated()
        }
    }

    /** After publishing: true if any relay accepted it via OK or echoed it within [timeoutMs]. */
    suspend fun confirmSeen(context: Context, pubkeyHex: String, eventId: String, timeoutMs: Long = 9_000): Boolean {
        attach(context)
        if (offlineForTests) return false
        if (recentOkAccepted.contains(eventId)) return true
        val okFlag = okWaiters.computeIfAbsent(eventId) { AtomicBoolean(false) }
        val target = profileRelaysForRead()
        val m = manager(context, target)
        val seen = AtomicBoolean(false)
        val subId = m.subscribe(
            filter = NostrFilter(authors = listOf(pubkeyHex), kinds = listOf(NostrKind.METADATA), limit = 5),
            handler = { ev -> if (ev.id == eventId) seen.set(true) },
            targetRelayUrls = target,
            owner = OWNER,
            observeOnly = true
        )
        try {
            var waited = 0L
            while (waited < timeoutMs && !seen.get() && !okFlag.get() && !recentOkAccepted.contains(eventId)) {
                delay(100)
                waited += 100
            }
        } finally {
            okWaiters.remove(eventId)
            try { m.unsubscribe(subId) } catch (e: Exception) { }
        }
        return seen.get() || okFlag.get() || recentOkAccepted.contains(eventId)
    }

    // ------------------------------------------------------------------ Wipe

    private fun clearInMemoryFeedState(context: Context) {
        cancelHomeLoadMore(resetPaging = true)
        synchronized(homeLock) {
            homeJob?.cancel()
            homeJob = null
            homeSubId = null
        }
        profileJob?.cancel()
        quotedPostsJob?.cancel()
        statsJob?.cancel()
        synchronized(threadLock) {
            threadJob?.cancel()
            threadJob = null
            threadSubId = null
        }
        synchronized(alertsLock) {
            alertsJob?.cancel()
            alertsJob = null
            alertsSubId = null
        }
        if (!offlineForTests) {
            try { NostrRelayManager.getInstance(context).unsubscribeOwner(OWNER) } catch (_: Exception) { }
        }
        seenIds.clear()
        try { com.bitchat.android.feed.media.PhotoPostQueue.wipe(context) } catch (_: Exception) { }
        com.bitchat.android.feed.media.PostMediaCache.clear()
        ForYouFeed.clear()
        try { com.bitchat.android.shell.InboxPrefs.wipe(context) } catch (_: Exception) { }
        com.bitchat.android.services.RequestGate.clear()
        profileEvents.clear()
        profileAttemptedAtMs.clear()
        profileFetchedFromRelayAtMs.clear()
        quotedPostQueue.clear()
        quotedAttemptedAtMs.clear()
        NostrEntityLinks.clearCache()
        requestedFollowerChecks.clear()
        relayLists.clear()
        requestedRelayLists.clear()
        autoRelayListPublishedFor.clear()
        profileQueue.clear()
        statsQueue.clear()
        recentOkAccepted.clear()
        okWaiters.clear()
        lastFlushMs.clear()
        synchronized(pendingDeletionsLock) {
            pendingDeletions.clear()
        }
        synchronized(homePostBatchLock) {
            homePostFlushJob?.cancel()
            homePostFlushJob = null
            pendingHomePosts.clear()
        }
        synchronized(postsStateLock) {
            homeHeadPosts = emptyList()
            _homeOlderPosts.value = emptyList()
            _posts.value = emptyList()
        }
        _nearbyPosts.value = emptyList()
        _nearbyReplies.value = emptyList()
        _profiles.value = emptyMap()
        _quotedPosts.value = emptyMap()
        _follows.value = emptySet()
        _followSyncing.value = false
        _followError.value = null
        _stats.value = emptyMap()
        _threadReplies.value = emptyList()
        _deletedPostIds.value = emptySet()
        _alerts.value = emptyList()
        _homeLoading.value = false
        _threadLoading.value = false
        _alertsLoading.value = false
        _profileConflict.value = null
        _pendingPublishes.value = emptyList()
    }

    /** Closes every feed subscription and forgets cached posts, profiles, follows, and alerts. */
    fun wipe(context: Context) {
        clearInMemoryFeedState(context)
        try { com.bitchat.android.services.VerifiedAccountBindings.wipe(context) } catch (_: Exception) { }
        try { com.bitchat.android.feed.media.PictureLoader.clear(context) } catch (_: Exception) { }
        try { com.bitchat.android.board.BoardService.wipeForPanic(context) } catch (_: Exception) { }
        try { NearbyFeedService.tryGetShared()?.wipe() } catch (_: Exception) { }
        hydrated.set(false)
    }
}
