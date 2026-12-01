package com.bitchat.android.nostr

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.bitchat.android.net.ArtiTorManager
import com.bitchat.android.net.OkHttpProvider
import com.bitchat.android.net.TorMode
import com.bitchat.android.net.TorPreferenceManager
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.EnumMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Active health checker and smoothed scorer for the Nostr relay pool.
 *
 * Probes each pool relay with a minimal NIP-01 subscription (`["REQ","h",{"kinds":[1],"limit":1}]`),
 * measuring time-to-EOSE or failure, and maintains separate EWMA score tables for direct and Tor
 * routes. Probes run only while the app is in the foreground and online, triggered on foreground
 * entry, network changes, Tor route transitions, and every 15 minutes while open, with a hard
 * 5-minute per-relay cooldown.
 */
class RelayHealth internal constructor(
    private val poolProvider: () -> List<String> = { NostrRelayManager.defaultRelays() },
    private val routeProvider: () -> Route = { detectCurrentRoute() },
    private val isRouteReady: (Route) -> Boolean = { route -> defaultIsRouteReady(route) },
    private val prober: suspend (url: String, route: Route) -> ProbeResult = { url, route ->
        probeWebSocket(url = url, route = route)
    },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val minProbeIntervalMs: Long = MIN_PROBE_INTERVAL_MS,
    private val periodicCheckIntervalMs: Long = PERIODIC_CHECK_INTERVAL_MS,
    initialStore: RelayHealthStore? = null,
    private val scope: CoroutineScope = CoroutineScope(
        Dispatchers.IO + SupervisorJob() + CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "Unhandled error in RelayHealth scope: ${e.message}", e)
        }
    )
) {

    enum class Route(val key: String) {
        DIRECT("direct"),
        TOR("tor")
    }

    sealed class ProbeResult {
        data class Success(val latencyMs: Long) : ProbeResult()
        object Failure : ProbeResult()
    }

    data class RelayRecord(
        val url: String,
        val successRate: Double,
        val smoothedLatencyMs: Double?,
        val consecutiveFailures: Int,
        val totalChecks: Int,
        val lastCheckedAtMs: Long
    )

    internal enum class ProbeMessage {
        EOSE,
        CLOSED,
        OTHER
    }

    interface RelayHealthStore {
        fun load(route: Route): Map<String, RelayRecord>
        fun save(route: Route, records: Map<String, RelayRecord>)
        fun clear()
    }

    internal class SharedPreferencesRelayHealthStore(
        private val prefs: SharedPreferences
    ) : RelayHealthStore {
        constructor(context: Context) : this(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        )

        override fun load(route: Route): Map<String, RelayRecord> {
            val raw = try {
                prefs.getString(keyFor(route), null)
            } catch (_: Exception) {
                null
            } ?: return emptyMap()
            return deserializeRecords(raw)
        }

        override fun save(route: Route, records: Map<String, RelayRecord>) {
            try {
                prefs.edit().putString(keyFor(route), serializeRecords(records.values)).apply()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to persist relay health scores: ${e.message}")
            }
        }

        override fun clear() {
            try {
                prefs.edit()
                    .remove(keyFor(Route.DIRECT))
                    .remove(keyFor(Route.TOR))
                    .apply()
            } catch (_: Exception) {
            }
        }

        companion object {
            const val PREFS_NAME = "nostr_relay_health"
            private const val KEY_PREFIX = "scores_v1_"

            internal fun keyFor(route: Route): String = "$KEY_PREFIX${route.key}"

            internal fun serializeRecords(records: Collection<RelayRecord>): String {
                val array = JsonArray()
                records.forEach { rec ->
                    val obj = JsonObject()
                    obj.addProperty("url", rec.url)
                    obj.addProperty("sr", rec.successRate)
                    rec.smoothedLatencyMs?.takeIf { it.isFinite() && it >= 0.0 }?.let {
                        obj.addProperty("lat", it)
                    }
                    obj.addProperty("fail", rec.consecutiveFailures)
                    obj.addProperty("n", rec.totalChecks)
                    obj.addProperty("ts", rec.lastCheckedAtMs)
                    array.add(obj)
                }
                return array.toString()
            }

            internal fun deserializeRecords(raw: String): Map<String, RelayRecord> {
                val element = try {
                    JsonParser.parseString(raw)
                } catch (_: Throwable) {
                    return emptyMap()
                }
                if (!element.isJsonArray) return emptyMap()
                val out = LinkedHashMap<String, RelayRecord>()
                element.asJsonArray.forEach { item ->
                    if (!item.isJsonObject) return@forEach
                    val obj = item.asJsonObject
                    val url = normalizeUrl(
                        try {
                            obj.get("url")?.takeIf { !it.isJsonNull }?.asString
                        } catch (_: Throwable) {
                            null
                        }
                    ) ?: return@forEach
                    val sr = try {
                        obj.get("sr")?.takeIf { !it.isJsonNull }?.asDouble
                    } catch (_: Throwable) {
                        null
                    }?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: return@forEach
                    val lat = try {
                        obj.get("lat")?.takeIf { !it.isJsonNull }?.asDouble
                    } catch (_: Throwable) {
                        null
                    }?.takeIf { it.isFinite() && it >= 0.0 }
                    val fail = try {
                        obj.get("fail")?.takeIf { !it.isJsonNull }?.asInt
                    } catch (_: Throwable) {
                        null
                    }?.coerceAtLeast(0) ?: 0
                    val total = try {
                        obj.get("n")?.takeIf { !it.isJsonNull }?.asInt
                    } catch (_: Throwable) {
                        null
                    }?.coerceAtLeast(0) ?: 0
                    val ts = try {
                        obj.get("ts")?.takeIf { !it.isJsonNull }?.asLong
                    } catch (_: Throwable) {
                        null
                    }?.coerceAtLeast(0L) ?: 0L
                    out[url] = RelayRecord(
                        url = url,
                        successRate = sr,
                        smoothedLatencyMs = lat,
                        consecutiveFailures = fail,
                        totalChecks = total,
                        lastCheckedAtMs = ts
                    )
                }
                return out
            }
        }
    }

    companion object {
        private const val TAG = "RelayHealth"

        const val PROBE_SUB_ID = "h"
        const val PROBE_REQ_JSON = """["REQ","h",{"kinds":[1],"limit":1}]"""
        const val PROBE_CLOSE_JSON = """["CLOSE","h"]"""

        const val MIN_PROBE_INTERVAL_MS = 5 * 60_000L
        const val PERIODIC_CHECK_INTERVAL_MS = 15 * 60_000L
        const val DIRECT_PROBE_TIMEOUT_MS = 5_000L
        const val TOR_PROBE_TIMEOUT_MS = 12_000L

        const val SCORE_SMOOTHING_ALPHA = 0.3
        const val DIRECT_LATENCY_REF_MS = 1_000.0
        const val TOR_LATENCY_REF_MS = 3_000.0
        const val CHOSEN_POOL_SIZE = 4
        const val FAILURE_DROPOUT_THRESHOLD = 3
        const val MIN_ELIGIBLE_RELAYS = 2
        private const val SUCCESS_WEIGHT = 0.6
        private const val LATENCY_WEIGHT = 0.4

        val shared: RelayHealth = RelayHealth()

        fun normalizeUrl(raw: String?): String? {
            val trimmed = raw?.trim() ?: return null
            if (trimmed.isEmpty()) return null
            val lower = trimmed.lowercase(Locale.ROOT)
            if (!lower.startsWith("wss://") && !lower.startsWith("ws://")) return null
            return lower.trimEnd('/')
        }

        fun detectCurrentRoute(): Route {
            val torPrefOn = try {
                TorPreferenceManager.modeFlow.value == TorMode.ON
            } catch (_: Throwable) {
                false
            }
            val socksActive = try {
                ArtiTorManager.getInstance().currentSocksAddress() != null
            } catch (_: Throwable) {
                false
            }
            return if (torPrefOn || socksActive) Route.TOR else Route.DIRECT
        }

        fun defaultIsRouteReady(route: Route): Boolean {
            if (route == Route.DIRECT) return true
            return try {
                ArtiTorManager.getInstance().isProxyEnabled()
            } catch (_: Throwable) {
                false
            }
        }

        fun scoreFor(record: RelayRecord, route: Route): Double {
            val success = record.successRate.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.0
            if (success <= 0.0) return 0.0
            val refMs = if (route == Route.TOR) TOR_LATENCY_REF_MS else DIRECT_LATENCY_REF_MS
            val latencyScore = record.smoothedLatencyMs
                ?.takeIf { it.isFinite() && it >= 0.0 }
                ?.let { ms -> 1.0 / (1.0 + ms / refMs) }
                ?: 0.0
            return (success * (SUCCESS_WEIGHT + LATENCY_WEIGHT * latencyScore)).coerceIn(0.0, 1.0)
        }

        internal fun computeUpdatedRecord(
            url: String,
            previous: RelayRecord?,
            result: ProbeResult,
            checkedAtMs: Long
        ): RelayRecord {
            val prevChecks = previous?.totalChecks ?: 0
            return when (result) {
                is ProbeResult.Success -> {
                    val sampleMs = result.latencyMs.coerceAtLeast(1L).toDouble()
                    val nextSuccessRate = if (prevChecks == 0 || previous == null) {
                        1.0
                    } else {
                        SCORE_SMOOTHING_ALPHA + (1.0 - SCORE_SMOOTHING_ALPHA) * previous.successRate
                    }
                    val nextLatency = if (previous?.smoothedLatencyMs == null) {
                        sampleMs
                    } else {
                        SCORE_SMOOTHING_ALPHA * sampleMs +
                            (1.0 - SCORE_SMOOTHING_ALPHA) * previous.smoothedLatencyMs
                    }
                    RelayRecord(
                        url = url,
                        successRate = nextSuccessRate.coerceIn(0.0, 1.0),
                        smoothedLatencyMs = nextLatency,
                        consecutiveFailures = 0,
                        totalChecks = prevChecks + 1,
                        lastCheckedAtMs = checkedAtMs
                    )
                }

                ProbeResult.Failure -> {
                    val nextSuccessRate = if (prevChecks == 0 || previous == null) {
                        0.0
                    } else {
                        (1.0 - SCORE_SMOOTHING_ALPHA) * previous.successRate
                    }
                    RelayRecord(
                        url = url,
                        successRate = nextSuccessRate.coerceIn(0.0, 1.0),
                        smoothedLatencyMs = previous?.smoothedLatencyMs,
                        consecutiveFailures = (previous?.consecutiveFailures ?: 0) + 1,
                        totalChecks = prevChecks + 1,
                        lastCheckedAtMs = checkedAtMs
                    )
                }
            }
        }

        internal fun parseProbeMessage(text: String): ProbeMessage {
            val element = try {
                JsonParser.parseString(text)
            } catch (_: Throwable) {
                return ProbeMessage.OTHER
            }
            if (!element.isJsonArray) return ProbeMessage.OTHER
            val array = element.asJsonArray
            if (array.size() < 2) return ProbeMessage.OTHER
            val type = try {
                array[0].asString
            } catch (_: Throwable) {
                return ProbeMessage.OTHER
            }
            val subId = try {
                array[1].asString
            } catch (_: Throwable) {
                return ProbeMessage.OTHER
            }
            if (subId != PROBE_SUB_ID) return ProbeMessage.OTHER
            return when (type) {
                "EOSE" -> ProbeMessage.EOSE
                "CLOSED" -> ProbeMessage.CLOSED
                else -> ProbeMessage.OTHER
            }
        }

        internal suspend fun probeWebSocket(
            url: String,
            route: Route,
            clientProvider: () -> OkHttpClient = { OkHttpProvider.webSocketClient() },
            timeoutMs: Long = if (route == Route.TOR) TOR_PROBE_TIMEOUT_MS else DIRECT_PROBE_TIMEOUT_MS,
            nowMs: () -> Long = { System.currentTimeMillis() }
        ): ProbeResult {
            val result = CompletableDeferred<ProbeResult>()
            val startedAtMs = nowMs()
            val closedCleanly = AtomicBoolean(false)
            var webSocket: WebSocket? = null
            try {
                val request = Request.Builder().url(url).build()
                val client = clientProvider()
                webSocket = client.newWebSocket(
                    request,
                    object : WebSocketListener() {
                        override fun onOpen(ws: WebSocket, response: Response) {
                            val sent = runCatching { ws.send(PROBE_REQ_JSON) }.getOrDefault(false)
                            if (!sent) {
                                result.complete(ProbeResult.Failure)
                            }
                        }

                        override fun onMessage(ws: WebSocket, text: String) {
                            when (parseProbeMessage(text)) {
                                ProbeMessage.EOSE -> {
                                    val latencyMs = (nowMs() - startedAtMs).coerceAtLeast(1L)
                                    closedCleanly.set(true)
                                    runCatching { ws.send(PROBE_CLOSE_JSON) }
                                    runCatching { ws.close(1000, "Health check done") }
                                    result.complete(ProbeResult.Success(latencyMs))
                                }

                                ProbeMessage.CLOSED -> {
                                    closedCleanly.set(true)
                                    runCatching { ws.close(1000, "Probe closed") }
                                    result.complete(ProbeResult.Failure)
                                }

                                ProbeMessage.OTHER -> Unit
                            }
                        }

                        override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                            result.complete(ProbeResult.Failure)
                        }

                        override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                            result.complete(ProbeResult.Failure)
                        }
                    }
                )
                return withTimeoutOrNull(timeoutMs) {
                    result.await()
                } ?: ProbeResult.Failure
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return ProbeResult.Failure
            } finally {
                if (!closedCleanly.get()) {
                    runCatching { webSocket?.cancel() }
                }
            }
        }
    }

    private val lock = Any()
    private val recordsByRoute: Map<Route, ConcurrentHashMap<String, RelayRecord>> =
        EnumMap<Route, ConcurrentHashMap<String, RelayRecord>>(Route::class.java).apply {
            Route.entries.forEach { put(it, ConcurrentHashMap()) }
        }
    private val inFlight = HashSet<Pair<Route, String>>()
    private val activeSweepJobs = HashSet<Job>()
    private val updateListeners = ConcurrentHashMap.newKeySet<() -> Unit>()
    private val networkRestoredListeners = ConcurrentHashMap.newKeySet<() -> Unit>()
    private val attached = AtomicBoolean(false)
    private val storeLoaded = AtomicBoolean(false)
    private val syntheticNetworkSeq = AtomicLong(0L)

    private var store: RelayHealthStore? = initialStore
    @Volatile private var isInForeground: Boolean = false
    @Volatile private var isOnline: Boolean = false
    private var lastNetworkSignature: String? = null
    private var periodicJob: Job? = null
    private var routeObserverJob: Job? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    init {
        if (initialStore != null) {
            synchronized(lock) {
                loadFromStoreLocked(initialStore)
                storeLoaded.set(true)
            }
        }
    }

    private val lifecycleObserver = LifecycleEventObserver { _: LifecycleOwner, event: Lifecycle.Event ->
        when (event) {
            Lifecycle.Event.ON_START -> onForeground()
            Lifecycle.Event.ON_STOP -> onBackground()
            else -> Unit
        }
    }

    fun currentRoute(): Route = routeProvider()

    fun recordFor(url: String, route: Route = currentRoute()): RelayRecord? {
        val normalized = normalizeUrl(url) ?: return null
        return recordsByRoute.getValue(route)[normalized]
    }

    fun recordsSnapshot(route: Route = currentRoute()): Map<String, RelayRecord> =
        recordsByRoute.getValue(route).toMap()

    fun score(url: String, route: Route = currentRoute()): Double? {
        val rec = recordFor(url, route) ?: return null
        if (rec.totalChecks <= 0) return null
        return scoreFor(rec, route)
    }

    fun isDroppedOut(url: String, route: Route = currentRoute()): Boolean {
        val rec = recordFor(url, route) ?: return false
        return rec.consecutiveFailures >= FAILURE_DROPOUT_THRESHOLD
    }

    fun hasCompletedInitialChecks(
        pool: List<String>,
        route: Route = currentRoute()
    ): Boolean {
        val normalized = pool.mapNotNull(::normalizeUrl).distinct()
        if (normalized.isEmpty()) return false
        val map = recordsByRoute.getValue(route)
        return normalized.all { (map[it]?.totalChecks ?: 0) > 0 }
    }

    /**
     * Chooses the best [count] scoring relays from [pool] for [route], excluding any relay with
     * [FAILURE_DROPOUT_THRESHOLD] consecutive failures until a later check succeeds.
     *
     * During cold start (before every relay in [pool] has completed at least one check for [route]),
     * returns all eligible pool relays so reads and publishes still fan out across the full pool.
     */
    fun chooseRelays(
        pool: List<String>,
        count: Int = CHOSEN_POOL_SIZE,
        route: Route = currentRoute()
    ): List<String> {
        val normalized = pool.mapNotNull(::normalizeUrl).distinct()
        if (normalized.isEmpty() || count <= 0) return emptyList()
        val snapshot = recordsByRoute.getValue(route).toMap()
        val eligible = normalized.filter { url ->
            (snapshot[url]?.consecutiveFailures ?: 0) < FAILURE_DROPOUT_THRESHOLD
        }
        // Never leave the app without relays: if almost every relay is dropped out (often the
        // phone's own network was bad, not the relays), fall back to the whole pool.
        if (eligible.size < MIN_ELIGIBLE_RELAYS) return normalized

        val initialChecksComplete = normalized.all { (snapshot[it]?.totalChecks ?: 0) > 0 }
        val indexByUrl = normalized.withIndex().associate { it.value to it.index }
        val ranked = eligible.sortedWith(
            compareBy<String>(
                { url ->
                    val rec = snapshot[url]
                    when {
                        rec != null && rec.totalChecks > 0 && rec.smoothedLatencyMs != null -> 0
                        rec == null || rec.totalChecks == 0 -> 1
                        else -> 2
                    }
                }
            ).thenByDescending { url ->
                val rec = snapshot[url]
                if (rec != null && rec.totalChecks > 0) scoreFor(rec, route) else -1.0
            }.thenBy { url ->
                snapshot[url]?.smoothedLatencyMs ?: Double.MAX_VALUE
            }.thenBy { url ->
                indexByUrl[url] ?: Int.MAX_VALUE
            }
        )
        return if (initialChecksComplete) ranked.take(count) else ranked
    }

    fun addUpdateListener(listener: () -> Unit) {
        updateListeners.add(listener)
    }

    fun removeUpdateListener(listener: () -> Unit) {
        updateListeners.remove(listener)
    }

    fun addNetworkRestoredListener(listener: () -> Unit) {
        networkRestoredListeners.add(listener)
    }

    fun removeNetworkRestoredListener(listener: () -> Unit) {
        networkRestoredListeners.remove(listener)
    }

    fun recordResult(
        url: String,
        result: ProbeResult,
        route: Route = currentRoute(),
        checkedAtMs: Long = nowMs()
    ): RelayRecord? {
        val normalized = normalizeUrl(url) ?: return null
        return synchronized(lock) {
            val map = recordsByRoute.getValue(route)
            val next = computeUpdatedRecord(normalized, map[normalized], result, checkedAtMs)
            map[normalized] = next
            store?.save(route, map.toMap())
            next
        }
    }

    /**
     * Loads persisted relay health scores from SharedPreferences once so startup begins with
     * previously known good relays instead of an untested cold-start pool.
     */
    fun ensureLoaded(context: Context) {
        if (storeLoaded.get()) return
        val prefsStore = try {
            SharedPreferencesRelayHealthStore(context.applicationContext)
        } catch (_: Exception) {
            return
        }
        synchronized(lock) {
            if (storeLoaded.get()) return
            store = prefsStore
            loadFromStoreLocked(prefsStore)
            storeLoaded.set(true)
        }
    }

    private fun loadFromStoreLocked(source: RelayHealthStore) {
        Route.entries.forEach { route ->
            val persisted = try {
                source.load(route)
            } catch (_: Exception) {
                emptyMap()
            }
            val map = recordsByRoute.getValue(route)
            persisted.forEach { (url, rec) ->
                map.putIfAbsent(url, rec)
            }
        }
    }

    /**
     * Attaches Android foreground lifecycle, connectivity, and Tor-route observers once.
     * Safe to call repeatedly.
     */
    fun attach(context: Context) {
        val app = context.applicationContext
        ensureLoaded(app)
        if (!attached.compareAndSet(false, true)) return

        try {
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                val (initialOnline, initialSig) = readNetworkState(cm, null)
                synchronized(lock) {
                    isOnline = initialOnline
                    lastNetworkSignature = initialSig
                }
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val (online, sig) = readNetworkState(cm, network)
                        onNetworkStateChanged(online, sig)
                    }

                    override fun onCapabilitiesChanged(
                        network: Network,
                        networkCapabilities: NetworkCapabilities
                    ) {
                        val online = hasValidatedInternet(networkCapabilities)
                        val sig = if (online) networkSignature(network, networkCapabilities) else null
                        onNetworkStateChanged(online, sig)
                    }

                    override fun onLost(network: Network) {
                        val (online, sig) = readNetworkState(cm, null)
                        onNetworkStateChanged(online, sig)
                    }
                }
                cm.registerDefaultNetworkCallback(callback)
                synchronized(lock) {
                    connectivityManager = cm
                    networkCallback = callback
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register relay health connectivity observer: ${e.message}")
        }

        val registerLifecycle = {
            try {
                val lifecycle = ProcessLifecycleOwner.get().lifecycle
                lifecycle.addObserver(lifecycleObserver)
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    onForeground()
                } else {
                    onBackground()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to register relay health lifecycle observer: ${e.message}")
            }
        }
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                registerLifecycle()
            } else {
                Handler(Looper.getMainLooper()).post { registerLifecycle() }
            }
        } catch (_: Exception) {
            // Non-Android JVM test environment
        }

        routeObserverJob = scope.launch {
            var lastReadyRoute: Route? = currentRoute().takeIf { isRouteReady(it) }
            ArtiTorManager.getInstance().statusFlow.collect {
                val route = currentRoute()
                val readyRoute = route.takeIf { isRouteReady(it) }
                if (readyRoute != null && readyRoute != lastReadyRoute) {
                    lastReadyRoute = readyRoute
                    cancelActiveSweeps()
                    triggerCheck()
                } else if (readyRoute == null && lastReadyRoute != null) {
                    lastReadyRoute = null
                    cancelActiveSweeps()
                }
            }
        }
    }

    /** Detaches Android observers and cancels scheduled work. */
    fun detach() {
        val jobsToCancel = mutableListOf<Job>()
        val (cm, cb) = synchronized(lock) {
            isInForeground = false
            periodicJob?.let { jobsToCancel.add(it) }
            periodicJob = null
            routeObserverJob?.let { jobsToCancel.add(it) }
            routeObserverJob = null
            jobsToCancel.addAll(activeSweepJobs)
            activeSweepJobs.clear()
            inFlight.clear()
            val pair = connectivityManager to networkCallback
            connectivityManager = null
            networkCallback = null
            pair
        }
        attached.set(false)
        jobsToCancel.forEach(Job::cancel)
        if (cm != null && cb != null) {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        try {
            val unregister = {
                runCatching { ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver) }
                Unit
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                unregister()
            } else {
                Handler(Looper.getMainLooper()).post { unregister() }
            }
        } catch (_: Exception) {
        }
    }

    /** Called when the app moves into the foreground. */
    fun onForeground() {
        val shouldCheck = synchronized(lock) {
            isInForeground = true
            startPeriodicChecksLocked()
            isOnline
        }
        if (shouldCheck) {
            triggerCheck()
        }
    }

    /** Called when the app moves into the background. Cancels periodic and in-flight probes. */
    fun onBackground() {
        val jobsToCancel = synchronized(lock) {
            isInForeground = false
            val list = mutableListOf<Job>()
            periodicJob?.let { list.add(it) }
            periodicJob = null
            list.addAll(activeSweepJobs)
            activeSweepJobs.clear()
            list
        }
        jobsToCancel.forEach(Job::cancel)
    }

    /**
     * Called when network connectivity changes (e.g., Wi-Fi to mobile, or back online).
     * Passing `online = false` cancels any in-flight probes and suppresses checks while offline.
     */
    fun onNetworkChanged(online: Boolean) {
        val sig = if (online) "net-${syntheticNetworkSeq.incrementAndGet()}" else null
        onNetworkStateChanged(online, sig)
    }

    internal fun onNetworkStateChanged(online: Boolean, networkSignature: String?) {
        var jobsToCancel: List<Job> = emptyList()
        var networkRestored = false
        val shouldCheck = synchronized(lock) {
            val wasOnline = isOnline
            val prevSig = lastNetworkSignature
            isOnline = online
            if (!online) {
                lastNetworkSignature = null
                jobsToCancel = activeSweepJobs.toList()
                activeSweepJobs.clear()
                return@synchronized false
            }
            lastNetworkSignature = networkSignature
            val changed = !wasOnline || (networkSignature != null && networkSignature != prevSig)
            networkRestored = changed
            changed && isInForeground
        }
        jobsToCancel.forEach(Job::cancel)
        if (networkRestored) {
            networkRestoredListeners.forEach { listener ->
                runCatching { listener() }
            }
        }
        if (shouldCheck) {
            triggerCheck()
        }
    }

    /**
     * Launches active probes for all pool relays whose cooldown has elapsed.
     * Never probes in background, while offline, or while Tor is not bootstrapped.
     */
    fun triggerCheck(): Job? {
        val route = currentRoute()
        val due = claimDueRelays(route)
        if (due.isEmpty()) return null
        val launched = synchronized(lock) {
            if (!isInForeground || !isOnline || !isRouteReady(route)) {
                due.forEach { inFlight.remove(route to it) }
                return null
            }
            val job = scope.launch(start = CoroutineStart.LAZY) {
                runProbesForClaimed(route, due)
            }
            job.invokeOnCompletion {
                synchronized(lock) {
                    due.forEach { inFlight.remove(route to it) }
                    activeSweepJobs.remove(job)
                }
            }
            activeSweepJobs.add(job)
            job
        }
        launched.start()
        return launched
    }

    /**
     * Suspends and probes any due pool relays immediately (respecting foreground, online,
     * route-readiness, and 5-minute cooldown guards). Returns the number of relays probed.
     */
    suspend fun checkDueRelaysNow(): Int {
        val route = currentRoute()
        val due = claimDueRelays(route)
        if (due.isEmpty()) return 0
        return try {
            runProbesForClaimed(route, due)
        } finally {
            synchronized(lock) {
                due.forEach { inFlight.remove(route to it) }
            }
        }
    }

    internal fun resetForTests() {
        detach()
        synchronized(lock) {
            recordsByRoute.values.forEach { it.clear() }
            store = null
            storeLoaded.set(false)
            isInForeground = false
            isOnline = false
            lastNetworkSignature = null
        }
    }

    private fun startPeriodicChecksLocked() {
        if (periodicJob?.isActive == true) return
        periodicJob = scope.launch {
            while (isActive) {
                delay(periodicCheckIntervalMs)
                triggerCheck()
            }
        }
    }

    private fun cancelActiveSweeps() {
        val jobsToCancel = synchronized(lock) {
            val snapshot = activeSweepJobs.toList()
            activeSweepJobs.clear()
            snapshot
        }
        jobsToCancel.forEach(Job::cancel)
    }

    private fun claimDueRelays(route: Route): List<String> {
        if (!isRouteReady(route)) return emptyList()
        val pool = poolProvider().mapNotNull(::normalizeUrl).distinct()
        if (pool.isEmpty()) return emptyList()
        val now = nowMs()
        return synchronized(lock) {
            if (!isInForeground || !isOnline || !isRouteReady(route)) {
                return@synchronized emptyList()
            }
            val map = recordsByRoute.getValue(route)
            val due = mutableListOf<String>()
            for (url in pool) {
                val key = route to url
                if (key in inFlight) continue
                val lastChecked = map[url]?.lastCheckedAtMs ?: 0L
                val elapsed = now - lastChecked
                if (lastChecked > 0L && elapsed >= 0L && elapsed < minProbeIntervalMs) {
                    continue
                }
                inFlight.add(key)
                due.add(url)
            }
            due
        }
    }

    private suspend fun runProbesForClaimed(route: Route, relays: List<String>): Int {
        var completed = 0
        coroutineScope {
            relays.map { url ->
                async {
                    try {
                        if (!isInForeground || !isOnline || currentRoute() != route || !isRouteReady(route)) {
                            return@async false
                        }
                        val probeResult = prober(url, route)
                        if (currentRoute() != route) {
                            return@async false
                        }
                        if (probeResult is ProbeResult.Failure && (!isOnline || !isInForeground)) {
                            return@async false
                        }
                        recordResult(url, probeResult, route, checkedAtMs = nowMs())
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        if (isOnline && isInForeground && currentRoute() == route) {
                            recordResult(url, ProbeResult.Failure, route, checkedAtMs = nowMs())
                            true
                        } else {
                            false
                        }
                    } finally {
                        synchronized(lock) {
                            inFlight.remove(route to url)
                        }
                    }
                }
            }.awaitAll().forEach { recorded ->
                if (recorded) completed++
            }
        }
        if (completed > 0) {
            updateListeners.forEach { listener ->
                runCatching { listener() }
            }
        }
        return completed
    }

    private fun hasValidatedInternet(caps: NetworkCapabilities?): Boolean {
        if (caps == null) return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun networkSignature(network: Network, caps: NetworkCapabilities): String {
        val handle = runCatching { network.networkHandle }.getOrDefault(0L)
        val transports = buildString {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) append('W')
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) append('C')
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) append('E')
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) append('V')
        }
        return "$handle:$transports"
    }

    private fun readNetworkState(
        cm: ConnectivityManager,
        network: Network?
    ): Pair<Boolean, String?> {
        return try {
            val active = network ?: cm.activeNetwork ?: return false to null
            val caps = cm.getNetworkCapabilities(active) ?: return false to null
            val online = hasValidatedInternet(caps)
            online to if (online) networkSignature(active, caps) else null
        } catch (_: Exception) {
            false to null
        }
    }
}
