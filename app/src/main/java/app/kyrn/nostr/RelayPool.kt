package app.kyrn.nostr

import android.content.Context
import android.util.Log
import app.kyrn.net.HttpClientProvider
import app.kyrn.net.RouteController
import app.kyrn.net.RouteMode
import app.kyrn.net.RouteState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToLong

class ReconnectBackoff(
    private val jitterFraction: Double = DEFAULT_JITTER_FRACTION,
    private val randomDouble: () -> Double = { secureRandom.nextDouble() }
) {
    companion object {
        val SCHEDULE_MS: LongArray = longArrayOf(
            1_000L,
            2_000L,
            5_000L,
            15_000L,
            30_000L,
            60_000L
        )
        const val MAX_RECONNECT_ATTEMPTS: Int = 12
        const val DEFAULT_JITTER_FRACTION: Double = 0.20
        private val secureRandom = SecureRandom()
    }

    fun shouldRetry(attemptsSoFar: Int): Boolean =
        attemptsSoFar in 0 until MAX_RECONNECT_ATTEMPTS

    fun nextDelayMs(attemptIndex: Int): Long {
        val clampedIndex = attemptIndex.coerceIn(0, SCHEDULE_MS.lastIndex)
        val base = SCHEDULE_MS[clampedIndex]
        val factor = 1.0 + ((randomDouble().coerceIn(0.0, 1.0) * 2.0) - 1.0) * jitterFraction.coerceIn(0.0, 0.5)
        return (base * factor).roundToLong().coerceAtLeast(500L)
    }
}

class EventDedupRing(
    private val capacity: Int = DEFAULT_CAPACITY
) {
    companion object {
        const val DEFAULT_CAPACITY: Int = 10_000
        const val MAX_CAPACITY: Int = 20_000
    }

    init {
        require(capacity in 1..MAX_CAPACITY) { "capacity must be in 1..$MAX_CAPACITY" }
    }

    private val lock = Any()
    private val entries = LinkedHashSet<String>(minOf(capacity, 256))

    fun contains(eventId: String): Boolean = synchronized(lock) {
        eventId in entries
    }

    fun record(eventId: String): Boolean {
        if (eventId.isBlank()) return false
        return synchronized(lock) {
            if (eventId in entries) {
                false
            } else {
                entries.add(eventId)
                while (entries.size > capacity) {
                    val eldest = entries.iterator()
                    if (eldest.hasNext()) {
                        eldest.next()
                        eldest.remove()
                    } else {
                        break
                    }
                }
                true
            }
        }
    }

    fun size(): Int = synchronized(lock) { entries.size }

    fun clear() = synchronized(lock) { entries.clear() }
}

class VerifiedEventGate(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val verify: (NostrEvent) -> Boolean = NostrEvent::isValidSignature
) {
    companion object {
        const val DEFAULT_CAPACITY: Int = 20_000
    }

    init {
        require(capacity >= 1) { "capacity must be >= 1" }
    }

    private val lock = Any()
    private val admitted = LinkedHashMap<String, String>()

    fun admit(event: NostrEvent): Boolean {
        val sig = event.sig?.takeIf { it.isNotBlank() } ?: return false
        if (event.id.isBlank()) return false
        synchronized(lock) {
            if (event.id in admitted) return false
        }
        val valid = try {
            verify(event)
        } catch (_: Exception) {
            false
        }
        if (!valid) return false
        synchronized(lock) {
            if (event.id in admitted) return false
            admitted[event.id] = sig
            while (admitted.size > capacity) {
                val eldest = admitted.keys.iterator()
                if (eldest.hasNext()) {
                    eldest.next()
                    eldest.remove()
                } else {
                    break
                }
            }
            return true
        }
    }

    fun isVerifiedEvent(event: NostrEvent): Boolean {
        val sig = event.sig?.takeIf { it.isNotBlank() } ?: return false
        val expectedSig = synchronized(lock) { admitted[event.id] } ?: return false
        return sig == expectedSig && event.computeEventIdHex() == event.id
    }

    fun clear() = synchronized(lock) { admitted.clear() }
}

class PendingPublishQueue(
    private val maxEntries: Int = MAX_QUEUED_EVENTS,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val MAX_QUEUED_EVENTS: Int = 500
        const val DEFAULT_TTL_MS: Long = 10L * 60L * 1000L
    }

    data class PendingItem(
        val event: NostrEvent,
        val targetRelays: Set<String>?,
        val enqueuedAtMs: Long
    )

    private val lock = Any()
    private val queue = ArrayDeque<PendingItem>()

    fun enqueue(event: NostrEvent, targetRelays: Set<String>?) {
        val now = nowMs()
        synchronized(lock) {
            pruneExpiredLocked(now)
            queue.addLast(PendingItem(event, targetRelays, now))
            while (queue.size > maxEntries) {
                queue.removeFirst()
            }
        }
    }

    fun drainForRelay(relayUrl: String): List<NostrEvent> {
        val now = nowMs()
        return synchronized(lock) {
            pruneExpiredLocked(now)
            if (queue.isEmpty()) return emptyList()
            val ready = ArrayList<NostrEvent>()
            val remaining = ArrayDeque<PendingItem>(queue.size)
            while (queue.isNotEmpty()) {
                val item = queue.removeFirst()
                val targets = item.targetRelays
                when {
                    targets == null -> ready.add(item.event)
                    relayUrl in targets -> {
                        ready.add(item.event)
                        val rest = targets - relayUrl
                        if (rest.isNotEmpty()) {
                            remaining.addLast(item.copy(targetRelays = rest))
                        }
                    }
                    else -> remaining.addLast(item)
                }
            }
            queue.addAll(remaining)
            ready
        }
    }

    fun size(): Int = synchronized(lock) {
        pruneExpiredLocked(nowMs())
        queue.size
    }

    fun clear() = synchronized(lock) { queue.clear() }

    private fun pruneExpiredLocked(now: Long) {
        while (queue.isNotEmpty()) {
            val age = now - queue.first().enqueuedAtMs
            if (age < 0L || age > ttlMs) {
                queue.removeFirst()
            } else {
                break
            }
        }
    }
}

class RelayPool internal constructor(
    private val clientProvider: () -> OkHttpClient = { HttpClientProvider.webSocketClient() },
    private val backoff: ReconnectBackoff = ReconnectBackoff(),
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val verifyDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(2)
) {
    companion object {
        private const val TAG = "RelayPool"
        const val OWNER_DEFAULT = "default"
        const val OWNER_BACKGROUND = "background"

        const val MAX_RELAY_FRAME_CHARS: Int = 512 * 1024
        const val MAX_SUBS_PER_RELAY: Int = 32
        const val MAX_GLOBAL_SUBSCRIPTIONS: Int = 256
        const val MAX_SUB_ID_LEN: Int = 64
        private const val MAX_PENDING_GIFT_WRAPS: Int = 1_000
        private const val REMOVED_RELAY_GRACE_MS: Long = 90_000L
        private const val NORMAL_CLOSE_CODE: Int = 1000
        private const val VERIFY_WINDOW_MS: Long = 60_000L
        private const val VERIFY_PER_RELAY_PER_WINDOW: Int = 256
        private const val VERIFY_GLOBAL_PER_WINDOW: Int = 2_048
        private const val MAX_IN_FLIGHT_VERIFY_PER_RELAY: Int = 64

        @JvmStatic
        val shared: RelayPool = RelayPool()

        fun getInstance(context: Context): RelayPool {
            val app = context.applicationContext
            shared.appContext = app
            RelayHealth.shared.ensureLoaded(app)
            RelayListStore.ensureLoaded(app)
            shared.startObserversIfNeeded()
            return shared
        }

        fun defaultRelays(): List<String> = RelayListStore.pool()

        fun dmInboxRelays(): List<String> = RelayListStore.inbox()

        fun isValidSubId(subId: String): Boolean {
            if (subId.isEmpty() || subId.length > MAX_SUB_ID_LEN) return false
            for (ch in subId) {
                if (ch.code !in 0x21..0x7E) return false
            }
            return true
        }

        fun parseRelayResponse(rawFrame: String): NostrResponse? {
            if (rawFrame.isEmpty() || rawFrame.length > MAX_RELAY_FRAME_CHARS) return null
            val parsed = try {
                NostrResponse.parseStrict(rawFrame)
            } catch (_: Throwable) {
                null
            } ?: return null

            return when (parsed) {
                is NostrResponse.Event -> if (isValidSubId(parsed.subscriptionId)) parsed else null
                is NostrResponse.EndOfStoredEvents -> if (isValidSubId(parsed.subscriptionId)) parsed else null
                is NostrResponse.Closed -> if (isValidSubId(parsed.subscriptionId)) parsed else null
                is NostrResponse.Ok -> parsed
                is NostrResponse.Notice -> parsed
                is NostrResponse.Unknown -> null
            }
        }

        private val pendingGiftWrapLock = Any()
        private val pendingGiftWrapIds = LinkedHashSet<String>()

        fun registerPendingGiftWrap(id: String) {
            if (id.isBlank()) return
            synchronized(pendingGiftWrapLock) {
                pendingGiftWrapIds.remove(id)
                pendingGiftWrapIds.add(id)
                while (pendingGiftWrapIds.size > MAX_PENDING_GIFT_WRAPS) {
                    val it = pendingGiftWrapIds.iterator()
                    if (it.hasNext()) {
                        it.next()
                        it.remove()
                    } else {
                        break
                    }
                }
            }
        }

        internal fun consumePendingGiftWrap(id: String): Boolean = synchronized(pendingGiftWrapLock) {
            pendingGiftWrapIds.remove(id)
        }

        internal fun clearPendingGiftWraps() = synchronized(pendingGiftWrapLock) {
            pendingGiftWrapIds.clear()
        }
    }

    data class RelayStatus(
        val url: String,
        @Volatile var isConnected: Boolean = false,
        @Volatile var lastError: Throwable? = null,
        @Volatile var lastConnectedAt: Long? = null,
        @Volatile var messagesSent: Int = 0,
        @Volatile var messagesReceived: Int = 0,
        @Volatile var reconnectAttempts: Int = 0,
        @Volatile var lastDisconnectedAt: Long? = null,
        @Volatile var nextReconnectTime: Long? = null
    )

    internal data class SubscriptionRecord(
        val id: String,
        val filter: NostrFilter,
        val handler: (NostrEvent) -> Unit,
        val targetRelays: Set<String>?,
        val owner: String,
        val observeOnly: Boolean,
        val ownRelaysOnly: Boolean,
        val onEose: ((String) -> Unit)?,
        val onRelayEvent: ((String, NostrEvent) -> Unit)?,
        val createdAtMs: Long
    )

    private val scope = CoroutineScope(
        Dispatchers.IO + SupervisorJob() + CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "Unhandled RelayPool error: ${e.javaClass.simpleName}")
        }
    )
    private val verifyScope = CoroutineScope(
        verifyDispatcher + SupervisorJob() + CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "RelayPool verify error: ${e.javaClass.simpleName}")
        }
    )

    @Volatile
    private var appContext: Context? = null

    private val stateLock = Any()
    private val socketOpenLock = Any()
    private val verifyBudgetLock = Any()
    private val verifyWaitersLock = Any()
    private val panicEpoch = AtomicLong(0L)
    private val relayStatuses = LinkedHashMap<String, RelayStatus>()
    private val activeSockets = ConcurrentHashMap<String, WebSocket>()
    private val reconnectJobs = ConcurrentHashMap<String, Job>()
    private val extraRelayRefs = HashMap<String, Int>()
    private val graceReleaseJobs = ConcurrentHashMap<String, Job>()

    private val subscriptions = LinkedHashMap<String, SubscriptionRecord>()
    private val subsByRelay = HashMap<String, LinkedHashSet<String>>()
    private val evictedSubsByRelay = HashMap<String, MutableSet<String>>()

    private val dedupRing = EventDedupRing()
    private val verifiedGate = VerifiedEventGate()
    private val inFlightVerifyWaiters = HashMap<String, MutableList<Pair<String, SubscriptionRecord>>>()
    private var verifyWindowStartMs: Long = nowMs()
    private var verifyBudget: PerRelayVerifyBudget =
        PerRelayVerifyBudget(VERIFY_PER_RELAY_PER_WINDOW, VERIFY_GLOBAL_PER_WINDOW)
    private val inFlightVerifyByRelay = ConcurrentHashMap<String, AtomicInteger>()
    private val pendingQueue = PendingPublishQueue(nowMs = nowMs)
    private val okListeners = CopyOnWriteArrayList<(relayUrl: String, eventId: String, accepted: Boolean, message: String) -> Unit>()

    private val connectedFlag = AtomicBoolean(false)
    private val observersStarted = AtomicBoolean(false)

    private val _relays = MutableStateFlow<List<RelayStatus>>(emptyList())
    val relays: StateFlow<List<RelayStatus>> = _relays.asStateFlow()

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val ownExtraInboxRelays = LinkedHashSet<String>()

    private fun startObserversIfNeeded() {
        if (!observersStarted.compareAndSet(false, true)) return

        scope.launch {
            RouteController.statusFlow
                .map { Pair(it.mode, it.state == RouteState.RUNNING) }
                .distinctUntilChanged()
                .collectLatest { (mode, running) ->
                    if (!connectedFlag.get()) return@collectLatest
                    if (mode == RouteMode.TOR && !running) {
                        closeAllSocketsForFailClosed()
                    } else if (mode == RouteMode.DIRECT || running) {
                        resetAllConnections()
                    }
                }
        }

        scope.launch {
            var previous = RelayListLogic.relaysOf(RelayListStore.effective.value)
            RelayListStore.effective.collectLatest { effective ->
                val current = RelayListLogic.relaysOf(effective)
                val diff = RelayListLogic.change(previous, current)
                previous = current
                if (diff == null || !connectedFlag.get()) return@collectLatest

                diff.added.forEach { url ->
                    ensureRelayRegistered(url)
                    openRelaySocket(url)
                }
                diff.removed.forEach { url ->
                    scheduleRemovedRelayRelease(url)
                }
            }
        }
    }

    fun registerOwnExtraInboxRelays(urls: Collection<String>) {
        val normalized = urls.mapNotNull(RelayUrlRule::normalize).distinct().take(Nip17InboxRelays.MAX_RELAYS)
        val removed: List<String>
        val added: List<String>
        synchronized(stateLock) {
            val nextSet = normalized.toSet()
            removed = ownExtraInboxRelays.filter { it !in nextSet }
            added = normalized.filter { it !in ownExtraInboxRelays }
            ownExtraInboxRelays.clear()
            ownExtraInboxRelays.addAll(normalized)
        }
        removed.forEach { scheduleRemovedRelayRelease(it) }
        if (added.isNotEmpty()) {
            connectToRelays(added)
        }
    }

    fun ownInboxRelaySet(): Set<String> {
        val out = LinkedHashSet<String>()
        defaultRelays().mapNotNull(RelayUrlRule::normalize).forEach(out::add)
        dmInboxRelays().mapNotNull(RelayUrlRule::normalize).forEach(out::add)
        synchronized(stateLock) {
            out.addAll(ownExtraInboxRelays)
        }
        return out
    }

    fun connect() {
        startObserversIfNeeded()
        connectedFlag.set(true)
        val targets = ownInboxRelaySet()
        targets.forEach { url ->
            ensureRelayRegistered(url)
            openRelaySocket(url)
        }
        publishRelaySnapshot()
    }

    fun disconnect() {
        connectedFlag.set(false)
        cancelAllReconnects()
        val sockets = synchronized(socketOpenLock) {
            val list = activeSockets.values.toList()
            activeSockets.clear()
            list
        }
        sockets.forEach { ws -> runCatching { ws.close(NORMAL_CLOSE_CODE, "disconnect") } }
        synchronized(stateLock) {
            relayStatuses.values.forEach { status ->
                status.isConnected = false
                status.nextReconnectTime = null
            }
            subsByRelay.clear()
            evictedSubsByRelay.clear()
        }
        publishRelaySnapshot()
    }

    internal fun closeAllSocketsForFailClosed() {
        cancelAllReconnects()
        val sockets = synchronized(socketOpenLock) {
            val list = activeSockets.values.toList()
            activeSockets.clear()
            list
        }
        synchronized(stateLock) {
            relayStatuses.values.forEach { status ->
                status.isConnected = false
                status.nextReconnectTime = null
            }
            subsByRelay.clear()
            evictedSubsByRelay.clear()
        }
        sockets.forEach { ws -> runCatching { ws.close(NORMAL_CLOSE_CODE, "tor_fail_closed") } }
        publishRelaySnapshot()
    }

    @Volatile
    private var lastResetAllAtMs: Long = 0L

    fun resetAllConnections(coalesceWindowMs: Long = 0L) {
        if (!connectedFlag.get()) return
        if (RouteController.isFailClosedBlocked()) {
            closeAllSocketsForFailClosed()
            return
        }
        val now = nowMs()
        if (coalesceWindowMs > 0L && now - lastResetAllAtMs in 0L until coalesceWindowMs) {
            return
        }
        lastResetAllAtMs = now
        cancelAllReconnects()
        val sockets = synchronized(socketOpenLock) {
            val list = activeSockets.values.toList()
            activeSockets.clear()
            list
        }
        val urlsToReconnect = synchronized(stateLock) {
            relayStatuses.values.forEach { status ->
                status.isConnected = false
                status.reconnectAttempts = 0
                status.nextReconnectTime = null
            }
            subsByRelay.clear()
            evictedSubsByRelay.clear()
            (ownInboxRelaySet() + extraRelayRefs.keys).toList()
        }
        sockets.forEach { ws -> runCatching { ws.close(NORMAL_CLOSE_CODE, "reset") } }
        publishRelaySnapshot()
        urlsToReconnect.forEach { url ->
            ensureRelayRegistered(url)
            openRelaySocket(url)
        }
    }

    fun reconnectDisconnectedRelays() {
        if (!connectedFlag.get()) return
        if (RouteController.isFailClosedBlocked()) {
            closeAllSocketsForFailClosed()
            return
        }
        val toOpen = synchronized(stateLock) {
            val desired = (ownInboxRelaySet() + extraRelayRefs.keys).distinct()
            desired.filter { url ->
                val status = relayStatuses[url]
                status == null || (!status.isConnected && !activeSockets.containsKey(url))
            }.also { targets ->
                targets.forEach { url ->
                    relayStatuses[url]?.let { status ->
                        status.reconnectAttempts = 0
                        status.nextReconnectTime = null
                    }
                }
            }
        }
        if (toOpen.isEmpty()) return
        toOpen.forEach { url ->
            reconnectJobs.remove(url)?.cancel()
            ensureRelayRegistered(url)
            openRelaySocket(url)
        }
        publishRelaySnapshot()
    }

    fun ensureConnectedOnForeground(
        backgroundDurationMs: Long,
        staleAfterMs: Long = 3L * 60L * 1000L
    ) {
        if (!connectedFlag.get()) return
        if (RouteController.isFailClosedBlocked()) {
            closeAllSocketsForFailClosed()
            return
        }
        if (backgroundDurationMs >= staleAfterMs) {
            resetAllConnections(coalesceWindowMs = 2_000L)
        } else {
            reconnectDisconnectedRelays()
        }
    }

    fun connectToRelays(urls: Collection<String>) {
        val valid = urls.mapNotNull(RelayUrlRule::normalize).distinct()
        if (valid.isEmpty()) return
        val toOpen = ArrayList<String>()
        synchronized(stateLock) {
            val core = ownInboxRelaySet()
            valid.forEach { url ->
                graceReleaseJobs.remove(url)?.cancel()
                if (url !in core) {
                    extraRelayRefs[url] = (extraRelayRefs[url] ?: 0) + 1
                }
                if (url !in relayStatuses) {
                    relayStatuses[url] = RelayStatus(url = url)
                }
                toOpen.add(url)
            }
        }
        publishRelaySnapshot()
        if (connectedFlag.get()) {
            toOpen.forEach { openRelaySocket(it) }
        }
    }

    fun releaseRelays(urls: Collection<String>) {
        val valid = urls.mapNotNull(RelayUrlRule::normalize).distinct()
        if (valid.isEmpty()) return
        val toClose = ArrayList<String>()
        synchronized(stateLock) {
            val core = ownInboxRelaySet()
            valid.forEach { url ->
                if (url in core) return@forEach
                val count = (extraRelayRefs[url] ?: 0) - 1
                if (count <= 0) {
                    extraRelayRefs.remove(url)
                    relayStatuses.remove(url)
                    subsByRelay.remove(url)
                    toClose.add(url)
                } else {
                    extraRelayRefs[url] = count
                }
            }
        }
        toClose.forEach { url ->
            reconnectJobs.remove(url)?.cancel()
            activeSockets.remove(url)?.let { ws -> runCatching { ws.close(NORMAL_CLOSE_CODE, "released") } }
        }
        if (toClose.isNotEmpty()) {
            publishRelaySnapshot()
        }
    }

    fun sendEvent(event: NostrEvent, relayUrls: List<String>? = null) {
        val normalizedTargets = relayUrls?.mapNotNull(RelayUrlRule::normalize)?.distinct()
        if (relayUrls != null && normalizedTargets.isNullOrEmpty()) return

        val frame = NostrRequest.toJson(NostrRequest.Event(event))
        val candidateUrls = normalizedTargets ?: choosePoolRelays()
        val offlineTargets = LinkedHashSet<String>()

        candidateUrls.forEach { url ->
            val socket = activeSockets[url]
            if (socket != null && isRelayOpen(url)) {
                val sent = runCatching { socket.send(frame) }.getOrDefault(false)
                if (sent) {
                    incrementSent(url)
                } else {
                    offlineTargets.add(url)
                }
            } else {
                offlineTargets.add(url)
            }
        }

        if (offlineTargets.isNotEmpty()) {
            pendingQueue.enqueue(event, offlineTargets)
        }
    }

    fun subscribe(
        filter: NostrFilter,
        id: String = UUID.randomUUID().toString().replace("-", "").take(24),
        handler: (NostrEvent) -> Unit,
        targetRelayUrls: List<String>? = null,
        owner: String = OWNER_DEFAULT,
        observeOnly: Boolean = false,
        ownRelaysOnly: Boolean = false,
        onEose: ((String) -> Unit)? = null,
        onRelayEvent: ((String, NostrEvent) -> Unit)? = null
    ): String {
        val safeId = if (isValidSubId(id)) id else UUID.randomUUID().toString().replace("-", "").take(24)
        val normalizedTargets = targetRelayUrls?.mapNotNull(RelayUrlRule::normalize)?.toSet()
        val effectiveTargets = if (ownRelaysOnly) {
            val ownSet = ownInboxRelaySet()
            if (normalizedTargets != null) normalizedTargets.intersect(ownSet) else ownSet
        } else {
            normalizedTargets
        }

        val record = SubscriptionRecord(
            id = safeId,
            filter = filter,
            handler = handler,
            targetRelays = effectiveTargets,
            owner = owner,
            observeOnly = observeOnly,
            ownRelaysOnly = ownRelaysOnly,
            onEose = onEose,
            onRelayEvent = onRelayEvent,
            createdAtMs = nowMs()
        )

        val replacedRelays: List<String>
        val evictedGlobalCloses = ArrayList<Pair<String, String>>()
        val relaysToSend: List<String>
        synchronized(stateLock) {
            replacedRelays = subsByRelay.entries
                .filter { safeId in it.value }
                .map { it.key }
            replacedRelays.forEach { subsByRelay[it]?.remove(safeId) }
            evictedSubsByRelay.values.forEach { it.remove(safeId) }

            if (safeId !in subscriptions && subscriptions.size >= MAX_GLOBAL_SUBSCRIPTIONS) {
                val victimId = subscriptions.values.firstOrNull { !it.ownRelaysOnly }?.id
                if (victimId != null) {
                    subscriptions.remove(victimId)
                    subsByRelay.entries.forEach { (rUrl, set) ->
                        if (set.remove(victimId)) evictedGlobalCloses.add(rUrl to victimId)
                    }
                    evictedSubsByRelay.values.forEach { it.remove(victimId) }
                }
            }

            subscriptions[safeId] = record
            relaysToSend = eligibleConnectedRelaysLocked(record)
        }

        replacedRelays.forEach { url -> sendCloseFrame(url, safeId) }
        evictedGlobalCloses.forEach { (url, vid) -> sendCloseFrame(url, vid) }
        relaysToSend.forEach { url -> sendReqWithCap(url, record) }
        return safeId
    }

    fun repairMissingSubscriptions() {
        val missing = ArrayList<Pair<String, SubscriptionRecord>>()
        synchronized(stateLock) {
            relayStatuses.values.filter { it.isConnected }.forEach { status ->
                val attached = subsByRelay[status.url].orEmpty()
                val evicted = evictedSubsByRelay[status.url].orEmpty()
                subscriptions.values.forEach { rec ->
                    if (rec.id !in attached && rec.id !in evicted && isRelayEligibleLocked(status.url, rec)) {
                        missing.add(status.url to rec)
                    }
                }
            }
        }
        missing.forEach { (url, rec) -> sendReqWithCap(url, rec) }
    }

    fun unsubscribe(id: String) {
        val relaysHolding: List<String>
        synchronized(stateLock) {
            subscriptions.remove(id)
            relaysHolding = subsByRelay.entries
                .filter { id in it.value }
                .map { it.key }
            relaysHolding.forEach { subsByRelay[it]?.remove(id) }
            evictedSubsByRelay.values.forEach { it.remove(id) }
        }
        relaysHolding.forEach { url -> sendCloseFrame(url, id) }
    }

    fun unsubscribeOwner(owner: String) {
        val ids = synchronized(stateLock) {
            subscriptions.values.filter { it.owner == owner }.map { it.id }
        }
        ids.forEach { unsubscribe(it) }
    }

    fun addOkListener(listener: (relayUrl: String, eventId: String, accepted: Boolean, message: String) -> Unit) {
        okListeners.add(listener)
    }

    fun removeOkListener(listener: (relayUrl: String, eventId: String, accepted: Boolean, message: String) -> Unit) {
        okListeners.remove(listener)
    }

    fun choosePoolRelays(): List<String> {
        val pool = defaultRelays()
        val clean = pool.mapNotNull(RelayUrlRule::normalize).distinct()
        if (clean.size <= 1) return clean
        return try {
            RelayHealth.shared.chooseRelays(pool = clean, count = clean.size)
        } catch (_: Exception) {
            clean
        }
    }

    fun rankRelaysByLatency(candidates: List<String>): List<String> {
        val clean = candidates.mapNotNull(RelayUrlRule::normalize).distinct()
        if (clean.size <= 1) return clean
        return try {
            val (dropped, eligible) = clean.partition { RelayHealth.shared.isDroppedOut(it) }
            val rankedEligible = if (eligible.size <= 1) {
                eligible
            } else {
                RelayHealth.shared.chooseRelays(pool = eligible, count = eligible.size)
            }
            rankedEligible + dropped
        } catch (_: Exception) {
            clean
        }
    }

    fun clearAllOnPanic() {
        panicEpoch.incrementAndGet()
        connectedFlag.set(false)
        cancelAllReconnects()
        verifyScope.coroutineContext[Job]?.children?.forEach { it.cancel() }
        graceReleaseJobs.values.forEach { it.cancel() }
        graceReleaseJobs.clear()

        val sockets = synchronized(socketOpenLock) {
            val list = activeSockets.values.toList()
            activeSockets.clear()
            list
        }

        synchronized(stateLock) {
            subscriptions.clear()
            subsByRelay.clear()
            evictedSubsByRelay.clear()
            extraRelayRefs.clear()
            ownExtraInboxRelays.clear()
            relayStatuses.clear()
        }
        synchronized(verifyWaitersLock) {
            inFlightVerifyWaiters.clear()
        }
        dedupRing.clear()
        verifiedGate.clear()
        inFlightVerifyByRelay.clear()
        synchronized(verifyBudgetLock) {
            verifyWindowStartMs = nowMs()
            verifyBudget = PerRelayVerifyBudget(VERIFY_PER_RELAY_PER_WINDOW, VERIFY_GLOBAL_PER_WINDOW)
        }
        pendingQueue.clear()
        clearPendingGiftWraps()

        sockets.forEach { ws -> runCatching { ws.close(NORMAL_CLOSE_CODE, "panic") } }
        publishRelaySnapshot()
    }

    internal fun attachSubscriptionForTest(relayUrl: String, subId: String) = synchronized(stateLock) {
        subsByRelay.getOrPut(relayUrl) { LinkedHashSet() }.add(subId)
    }

    internal fun activeSubscriptionsForRelay(relayUrl: String): Set<String> = synchronized(stateLock) {
        subsByRelay[relayUrl]?.toSet() ?: emptySet()
    }

    internal fun isEligibleForSubscription(relayUrl: String, subId: String): Boolean = synchronized(stateLock) {
        val record = subscriptions[subId] ?: return false
        isRelayEligibleLocked(relayUrl, record)
    }

    private fun ensureRelayRegistered(url: String) {
        synchronized(stateLock) {
            if (url !in relayStatuses) {
                relayStatuses[url] = RelayStatus(url = url)
            }
        }
    }

    private fun isRelayOpen(url: String): Boolean = synchronized(stateLock) {
        relayStatuses[url]?.isConnected == true
    }

    private fun incrementSent(url: String) {
        synchronized(stateLock) {
            relayStatuses[url]?.let { it.messagesSent += 1 }
        }
    }

    private fun isRelayEligibleLocked(relayUrl: String, record: SubscriptionRecord): Boolean {
        if (record.ownRelaysOnly) {
            val ownSet = ownInboxRelaySet()
            if (relayUrl !in ownSet) return false
        }
        val targets = record.targetRelays
        return targets == null || relayUrl in targets
    }

    private fun eligibleConnectedRelaysLocked(record: SubscriptionRecord): List<String> =
        relayStatuses.values
            .filter { it.isConnected && isRelayEligibleLocked(it.url, record) }
            .map { it.url }

    private fun sendReqWithCap(relayUrl: String, record: SubscriptionRecord) {
        val socket = activeSockets[relayUrl] ?: return
        var evictedSubId: String? = null
        val allowed = synchronized(stateLock) {
            val set = subsByRelay.getOrPut(relayUrl) { LinkedHashSet() }
            if (record.id !in set && set.size >= MAX_SUBS_PER_RELAY) {
                val victim = set.firstOrNull { id -> subscriptions[id]?.ownRelaysOnly != true }
                if (victim != null) {
                    set.remove(victim)
                    evictedSubsByRelay.getOrPut(relayUrl) { LinkedHashSet() }.add(victim)
                    evictedSubId = victim
                } else {
                    return@synchronized false
                }
            }
            evictedSubsByRelay[relayUrl]?.remove(record.id)
            set.add(record.id)
            true
        }
        if (!allowed) {
            Log.w(TAG, "Subscription cap ($MAX_SUBS_PER_RELAY) reached; skipping new subscription")
            return
        }
        evictedSubId?.let { sendCloseFrame(relayUrl, it) }
        val reqJson = NostrRequest.toJson(NostrRequest.Subscribe(record.id, listOf(record.filter)))
        if (runCatching { socket.send(reqJson) }.getOrDefault(false)) {
            incrementSent(relayUrl)
        }
    }

    private fun sendCloseFrame(relayUrl: String, subId: String) {
        val socket = activeSockets[relayUrl] ?: return
        val closeJson = NostrRequest.toJson(NostrRequest.Close(subId))
        runCatching { socket.send(closeJson) }
    }

    private fun openRelaySocket(url: String) {
        if (!connectedFlag.get()) return
        if (RouteController.isFailClosedBlocked()) return
        if (activeSockets.containsKey(url)) return

        val client = try {
            clientProvider()
        } catch (e: Exception) {
            Log.w(TAG, "WebSocket client unavailable: ${e.javaClass.simpleName}")
            return
        }
        val request = try {
            Request.Builder().url(url).build()
        } catch (_: Exception) {
            return
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val isActive = synchronized(socketOpenLock) { activeSockets[url] === webSocket }
                if (!isActive) {
                    runCatching { webSocket.close(NORMAL_CLOSE_CODE, "superseded") }
                    return
                }
                reconnectJobs.remove(url)?.cancel()
                val subsToRestore: List<SubscriptionRecord>
                synchronized(stateLock) {
                    val status = relayStatuses.getOrPut(url) { RelayStatus(url = url) }
                    status.isConnected = true
                    status.lastConnectedAt = nowMs()
                    status.lastError = null
                    status.reconnectAttempts = 0
                    status.nextReconnectTime = null
                    subsByRelay.remove(url)
                    evictedSubsByRelay.remove(url)
                    subsToRestore = subscriptions.values.filter { isRelayEligibleLocked(url, it) }
                }
                publishRelaySnapshot()

                subsToRestore.forEach { rec -> sendReqWithCap(url, rec) }
                pendingQueue.drainForRelay(url).forEach { ev ->
                    val frame = NostrRequest.toJson(NostrRequest.Event(ev))
                    if (runCatching { webSocket.send(frame) }.getOrDefault(false)) {
                        incrementSent(url)
                    } else {
                        pendingQueue.enqueue(ev, setOf(url))
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (activeSockets[url] !== webSocket) return
                handleIncomingFrame(url, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { webSocket.close(NORMAL_CLOSE_CODE, null) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleSocketClosed(url, webSocket, error = null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handleSocketClosed(url, webSocket, error = t)
            }
        }

        try {
            var duplicate: WebSocket? = null
            synchronized(socketOpenLock) {
                if (!connectedFlag.get() || RouteController.isFailClosedBlocked()) return
                if (activeSockets.containsKey(url)) return
                val ws = client.newWebSocket(request, listener)
                val prev = activeSockets.putIfAbsent(url, ws)
                if (prev != null) duplicate = ws
            }
            duplicate?.let { runCatching { it.close(NORMAL_CLOSE_CODE, "duplicate") } }
        } catch (e: Exception) {
            scheduleReconnect(url, e)
        }
    }

    private fun activeVerifyBudget(): PerRelayVerifyBudget = synchronized(verifyBudgetLock) {
        val now = nowMs()
        if (now - verifyWindowStartMs >= VERIFY_WINDOW_MS || now < verifyWindowStartMs) {
            verifyWindowStartMs = now
            verifyBudget = PerRelayVerifyBudget(VERIFY_PER_RELAY_PER_WINDOW, VERIFY_GLOBAL_PER_WINDOW)
        }
        verifyBudget
    }

    internal fun handleIncomingFrame(relayUrl: String, rawText: String) {
        val response = parseRelayResponse(rawText) ?: return
        synchronized(stateLock) {
            relayStatuses[relayUrl]?.let { it.messagesReceived += 1 }
        }
        when (response) {
            is NostrResponse.Event -> dispatchEvent(relayUrl, response.subscriptionId, response.event)
            is NostrResponse.EndOfStoredEvents -> {
                val sub = synchronized(stateLock) {
                    val attached = subsByRelay[relayUrl]
                    if (attached == null || response.subscriptionId !in attached) return@synchronized null
                    val record = subscriptions[response.subscriptionId] ?: return@synchronized null
                    if (!isRelayEligibleLocked(relayUrl, record)) return@synchronized null
                    record
                }
                if (sub != null) {
                    resetBackoff(relayUrl)
                    runCatching { sub.onEose?.invoke(relayUrl) }
                }
            }
            is NostrResponse.Ok -> {
                resetBackoff(relayUrl)
                consumePendingGiftWrap(response.eventId)
                val msg = response.message.orEmpty()
                okListeners.forEach { listener ->
                    runCatching { listener(relayUrl, response.eventId, response.accepted, msg) }
                }
            }
            is NostrResponse.Closed -> {
                synchronized(stateLock) {
                    subsByRelay[relayUrl]?.remove(response.subscriptionId)
                }
            }
            is NostrResponse.Notice -> Unit
            is NostrResponse.Unknown -> Unit
        }
    }

    private fun dispatchEvent(relayUrl: String, subId: String, event: NostrEvent) {
        val sub = synchronized(stateLock) {
            val attached = subsByRelay[relayUrl]
            if (attached == null || subId !in attached) return@synchronized null
            val record = subscriptions[subId] ?: return@synchronized null
            if (!isRelayEligibleLocked(relayUrl, record)) return@synchronized null
            record
        } ?: return

        if (!sub.filter.matches(event)) return

        if (sub.observeOnly) {
            sub.onRelayEvent?.let { cb -> runCatching { cb(relayUrl, event) } }
            runCatching { sub.handler(event) }
            return
        }

        val dedupKey = "$subId\u0000${event.id}"
        if (dedupRing.contains(dedupKey)) return

        if (verifiedGate.isVerifiedEvent(event)) {
            if (!dedupRing.record(dedupKey)) return
            sub.onRelayEvent?.let { cb -> runCatching { cb(relayUrl, event) } }
            runCatching { sub.handler(event) }
            return
        }

        val waiterKey = "$relayUrl\u0000${event.id}"
        var fastPathVerified = false
        var waiterList: MutableList<Pair<String, SubscriptionRecord>>? = null
        val isLeader = synchronized(verifyWaitersLock) {
            if (verifiedGate.isVerifiedEvent(event)) {
                fastPathVerified = true
                false
            } else {
                val existing = inFlightVerifyWaiters[waiterKey]
                if (existing != null) {
                    if (existing.size < MAX_SUBS_PER_RELAY && existing.none { it.second.id == subId && it.first == relayUrl }) {
                        existing.add(relayUrl to sub)
                    }
                    false
                } else {
                    val created = mutableListOf(relayUrl to sub)
                    inFlightVerifyWaiters[waiterKey] = created
                    waiterList = created
                    true
                }
            }
        }
        if (fastPathVerified) {
            if (!dedupRing.record(dedupKey)) return
            sub.onRelayEvent?.let { cb -> runCatching { cb(relayUrl, event) } }
            runCatching { sub.handler(event) }
            return
        }
        if (!isLeader) return
        val ownedList = waiterList ?: return

        val counter = inFlightVerifyByRelay.computeIfAbsent(relayUrl) { AtomicInteger(0) }
        var inFlightAcquired = false
        while (true) {
            val cur = counter.get()
            if (cur >= MAX_IN_FLIGHT_VERIFY_PER_RELAY) break
            if (counter.compareAndSet(cur, cur + 1)) {
                inFlightAcquired = true
                break
            }
        }
        if (!inFlightAcquired) {
            synchronized(verifyWaitersLock) {
                if (inFlightVerifyWaiters[waiterKey] === ownedList) inFlightVerifyWaiters.remove(waiterKey)
            }
            return
        }

        val budget = activeVerifyBudget()
        if (!budget.tryAcquire(relayUrl, event.id)) {
            counter.decrementAndGet()
            val waiters = synchronized(verifyWaitersLock) {
                if (inFlightVerifyWaiters[waiterKey] === ownedList) {
                    inFlightVerifyWaiters.remove(waiterKey)?.toList().orEmpty()
                } else {
                    emptyList()
                }
            }
            if (verifiedGate.isVerifiedEvent(event)) {
                waiters.forEach { (wRelay, wSub) ->
                    if (!wSub.filter.matches(event)) return@forEach
                    val wDedupKey = "${wSub.id}\u0000${event.id}"
                    if (!dedupRing.record(wDedupKey)) return@forEach
                    wSub.onRelayEvent?.let { cb -> runCatching { cb(wRelay, event) } }
                    runCatching { wSub.handler(event) }
                }
            }
            return
        }

        val epoch = panicEpoch.get()
        verifyScope.launch {
            try {
                if (panicEpoch.get() != epoch) return@launch
                val verified = verifiedGate.isVerifiedEvent(event) || verifiedGate.admit(event)
                if (!verified) return@launch
                budget.markVerified(event.id)
                val waiters = synchronized(verifyWaitersLock) {
                    if (inFlightVerifyWaiters[waiterKey] === ownedList) {
                        inFlightVerifyWaiters.remove(waiterKey)?.toList().orEmpty()
                    } else {
                        emptyList()
                    }
                }
                if (panicEpoch.get() != epoch) return@launch
                waiters.forEach { (wRelay, wSub) ->
                    val stillLive = synchronized(stateLock) {
                        subscriptions[wSub.id] === wSub &&
                            wSub.id in subsByRelay[wRelay].orEmpty() &&
                            isRelayEligibleLocked(wRelay, wSub)
                    }
                    if (!stillLive || panicEpoch.get() != epoch) return@forEach
                    if (!wSub.filter.matches(event)) return@forEach
                    val wDedupKey = "${wSub.id}\u0000${event.id}"
                    if (!dedupRing.record(wDedupKey)) return@forEach
                    wSub.onRelayEvent?.let { cb -> runCatching { cb(wRelay, event) } }
                    runCatching { wSub.handler(event) }
                }
            } finally {
                synchronized(verifyWaitersLock) {
                    if (inFlightVerifyWaiters[waiterKey] === ownedList) inFlightVerifyWaiters.remove(waiterKey)
                }
                counter.decrementAndGet()
            }
        }
    }

    private fun resetBackoff(relayUrl: String) {
        synchronized(stateLock) {
            relayStatuses[relayUrl]?.let {
                it.reconnectAttempts = 0
                it.nextReconnectTime = null
            }
        }
    }

    private fun handleSocketClosed(url: String, ws: WebSocket, error: Throwable?) {
        if (!activeSockets.remove(url, ws)) return
        synchronized(stateLock) {
            subsByRelay.remove(url)
            relayStatuses[url]?.let { status ->
                status.isConnected = false
                status.lastDisconnectedAt = nowMs()
                if (error != null) status.lastError = error
            }
        }
        publishRelaySnapshot()
        if (connectedFlag.get()) {
            scheduleReconnect(url, error)
        }
    }

    private fun scheduleReconnect(url: String, error: Throwable?) {
        val attempt: Int
        val delayMs: Long
        synchronized(stateLock) {
            val status = relayStatuses[url] ?: return
            if (error != null) status.lastError = error
            if (!backoff.shouldRetry(status.reconnectAttempts)) {
                status.nextReconnectTime = null
                return
            }
            attempt = status.reconnectAttempts
            status.reconnectAttempts = attempt + 1
            delayMs = backoff.nextDelayMs(attempt)
            status.nextReconnectTime = nowMs() + delayMs
        }
        publishRelaySnapshot()

        reconnectJobs.remove(url)?.cancel()
        reconnectJobs[url] = scope.launch {
            delay(delayMs)
            reconnectJobs.remove(url)
            if (connectedFlag.get()) {
                val stillRegistered = synchronized(stateLock) { url in relayStatuses }
                if (stillRegistered) openRelaySocket(url)
            }
        }
    }

    private fun scheduleRemovedRelayRelease(url: String) {
        graceReleaseJobs.remove(url)?.cancel()
        graceReleaseJobs[url] = scope.launch {
            delay(REMOVED_RELAY_GRACE_MS)
            graceReleaseJobs.remove(url)
            val shouldClose = synchronized(stateLock) {
                val core = ownInboxRelaySet()
                if (url in core || (extraRelayRefs[url] ?: 0) > 0) {
                    false
                } else {
                    relayStatuses.remove(url)
                    subsByRelay.remove(url)
                    true
                }
            }
            if (shouldClose) {
                reconnectJobs.remove(url)?.cancel()
                activeSockets.remove(url)?.let { ws -> runCatching { ws.close(NORMAL_CLOSE_CODE, "removed") } }
                publishRelaySnapshot()
            }
        }
    }

    private fun cancelAllReconnects() {
        val jobs = reconnectJobs.values.toList()
        reconnectJobs.clear()
        jobs.forEach { it.cancel() }
    }

    private fun publishRelaySnapshot() {
        val snapshot = synchronized(stateLock) {
            relayStatuses.values.map { it.copy() }
        }
        _relays.value = snapshot
        _isConnected.value = snapshot.any { it.isConnected }
    }
}
