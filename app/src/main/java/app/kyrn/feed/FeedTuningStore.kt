package app.kyrn.feed

import android.content.Context
import android.util.Log
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrFilter
import app.kyrn.nostr.RelayPool
import app.kyrn.nostr.PerRelayVerifyBudget
import app.kyrn.nostr.RelayListConfig
import app.kyrn.nostr.RelayListLogic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

class FeedTuningState(
    private val storage: Storage,
    private val pinnedKeys: () -> Collection<String> = { FeedTuningConfig.SIGNER_PUBKEYS },
    private val nowSec: () -> Long = { System.currentTimeMillis() / 1000 },
    private val minCreatedAt: Long = FeedTuningConfig.MIN_CREATED_AT
) {
    interface Storage {
        fun read(): String?
        fun write(json: String?)
    }

    private val lock = Any()
    private var accepted: FeedTuningConfig.Result.Accepted? = null
    private var highWaterCreatedAt: Long = 0L
    private val _effective = MutableStateFlow(FeedTuning.DEFAULT)
    val effective: StateFlow<FeedTuning> = _effective.asStateFlow()

    fun load() = synchronized(lock) {
        val json = try { storage.read() } catch (_: Exception) { null }
        val pinned = pinnedKeys()
        val result = if (json == null) null else FeedTuningConfig.parse(json, pinned, nowSec(), minCreatedAt)
        val ok = result as? FeedTuningConfig.Result.Accepted
        accepted = ok
        if (ok != null) {
            if (ok.createdAt > highWaterCreatedAt) highWaterCreatedAt = ok.createdAt
            _effective.value = ok.tuning
        } else {
            if (json != null && result is FeedTuningConfig.Result.Rejected && result.reason == FeedTuningConfig.Reason.IN_FUTURE) {
                val futureOk = FeedTuningConfig.parse(json, pinned, Int.MAX_VALUE.toLong(), minCreatedAt) as? FeedTuningConfig.Result.Accepted
                if (futureOk != null && futureOk.createdAt > highWaterCreatedAt) {
                    highWaterCreatedAt = futureOk.createdAt
                }
            }
            _effective.value = FeedTuning.DEFAULT
        }
    }

    fun offer(eventJson: String): Boolean = synchronized(lock) {
        val result = FeedTuningConfig.parse(eventJson, pinnedKeys(), nowSec(), minCreatedAt)
        val incoming = result as? FeedTuningConfig.Result.Accepted ?: return false
        if (incoming.createdAt <= highWaterCreatedAt) return false
        if (!FeedTuningConfig.shouldReplace(accepted, incoming)) return false
        val written = try {
            storage.write(eventJson)
            true
        } catch (e: Exception) {
            Log.w("FeedTuningState", "storage write failed: ${e.javaClass.simpleName}")
            false
        }
        if (!written) return false
        highWaterCreatedAt = incoming.createdAt
        accepted = incoming
        _effective.value = incoming.tuning
        true
    }

    fun wipe() = synchronized(lock) {
        try { storage.write(null) } catch (_: Exception) { }
        highWaterCreatedAt = 0L
        accepted = null
        _effective.value = FeedTuning.DEFAULT
    }
}

object FeedTuningStore {
    private const val PREFS_NAME = "feed_tuning_store"
    private const val KEY_EVENT_JSON = "signed_event_json"

    @Volatile
    private var state: FeedTuningState? = null

    private fun ensure(context: Context): FeedTuningState {
        return state ?: synchronized(this) {
            state ?: run {
                val app = context.applicationContext
                val storage = object : FeedTuningState.Storage {
                    override fun read(): String? =
                        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_EVENT_JSON, null)

                    override fun write(json: String?) {
                        val editor = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                        if (json == null) editor.remove(KEY_EVENT_JSON) else editor.putString(KEY_EVENT_JSON, json)
                        if (!editor.commit()) {
                            throw java.io.IOException("Failed to persist feed tuning preferences")
                        }
                    }
                }
                FeedTuningState(storage).also {
                    it.load()
                    state = it
                }
            }
        }
    }

    fun current(context: Context? = null): FeedTuning {
        if (context != null) return ensure(context).effective.value
        return state?.effective?.value ?: FeedTuning.DEFAULT
    }

    fun offer(context: Context, event: NostrEvent): Boolean =
        ensure(context).offer(FeedTuningConfig.toJson(event))

    fun wipe(context: Context) {
        ensure(context).wipe()
    }
}

object FeedTuningFetcher {
    private const val TAG = "FeedTuningFetcher"
    internal const val MAX_CHECKS_PER_RELAY = 16
    private const val MAX_CHECKS_PER_FETCH = 64

    private var job: Job? = null

    @Synchronized
    fun start(context: Context, manager: RelayPool, scope: CoroutineScope) {
        if (pinnedKeys().isEmpty()) return
        if (job?.isActive == true) return
        val app = context.applicationContext
        job = scope.launch {
            while (isActive) {
                manager.isConnected.first { it }
                waitForPoolRelays(manager)
                try {
                    fetchOnce(app, manager)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.w(TAG, "Feed tuning fetch failed: ${e.javaClass.simpleName}")
                }
                delay(FeedTuningConfig.FETCH_INTERVAL_MS)
            }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun waitForPoolRelays(manager: RelayPool) {
        withTimeoutOrNull(RelayListConfig.FETCH_WAIT_FOR_RELAYS_MS) {
            manager.relays.first { relays ->
                val pool = RelayPool.defaultRelays()
                val connected = relays.filter { it.isConnected }.map { it.url }
                RelayListLogic.connectedPoolCount(connected, pool) >= RelayListLogic.fetchQuorum(pool.size)
            }
        }
    }

    private fun pinnedKeys(): List<String> =
        FeedTuningConfig.SIGNER_PUBKEYS.map { it.trim().lowercase() }.filter { it.length == 64 }.distinct()

    private suspend fun fetchOnce(context: Context, manager: RelayPool) {
        val keys = pinnedKeys()
        if (keys.isEmpty()) return
        val pool = RelayPool.defaultRelays().toSet()
        val targets = manager.relays.value.filter { it.isConnected && it.url in pool }.map { it.url }
        if (targets.isEmpty()) return

        val filter = NostrFilter.Builder()
            .authors(*keys.toTypedArray())
            .kinds(FeedTuningConfig.KIND)
            .tag("d", FeedTuningConfig.D_TAG)
            .limit(8)
            .build()
        val best = AtomicReference<NostrEvent?>(null)
        val bestCreatedAt = AtomicReference(Long.MIN_VALUE)
        val budget = PerRelayVerifyBudget(
            perRelayMax = MAX_CHECKS_PER_RELAY,
            globalMax = maxOf(MAX_CHECKS_PER_FETCH, targets.size * MAX_CHECKS_PER_RELAY)
        )
        val eose = ConcurrentHashMap.newKeySet<String>()
        val nowSec = System.currentTimeMillis() / 1000

        val subId = manager.subscribe(
            filter = filter,
            handler = {},
            targetRelayUrls = targets,
            observeOnly = true,
            onEose = { relay -> eose.add(relay) },
            onRelayEvent = { relayUrl, ev ->
                if (budget.tryAcquire(relayUrl, ev.id)) {
                    val result = FeedTuningConfig.parse(ev, keys, nowSec)
                    if (result is FeedTuningConfig.Result.Accepted) {
                        budget.markVerified(ev.id)
                        synchronized(best) {
                            if (result.createdAt > bestCreatedAt.get()) {
                                bestCreatedAt.set(result.createdAt)
                                best.set(ev)
                            }
                        }
                    }
                }
            }
        )
        try {
            var waited = 0L
            while (waited < FeedTuningConfig.FETCH_TIMEOUT_MS) {
                delay(200)
                waited += 200
                if (eose.size >= targets.size) break
            }
        } finally {
            try { manager.unsubscribe(subId) } catch (_: Exception) { }
        }
        best.get()?.let { FeedTuningStore.offer(context, it) }
    }
}
