package app.kyrn.nostr

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

object RelayListFetcher {
    private const val TAG = "RelayListFetcher"

    internal const val MAX_CHECKS_PER_RELAY = 32
    private const val MAX_CHECKS_PER_FETCH = 200

    private var job: Job? = null

    @Synchronized
    fun start(manager: RelayPool, scope: CoroutineScope) {
        if (pinnedKeys().isEmpty()) return
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive) {
                manager.isConnected.first { it }
                waitForPoolRelays(manager)
                try {
                    fetchOnce(manager)
                    RelayListStore.recheck()
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.w(TAG, "Relay list fetch failed: ${e.javaClass.simpleName}")
                }
                delay(RelayListConfig.FETCH_INTERVAL_MS)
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
        RelayListConfig.SIGNER_PUBKEYS.map { it.trim().lowercase() }.filter { it.length == 64 }.distinct()

    private suspend fun fetchOnce(manager: RelayPool) {
        val keys = pinnedKeys()
        if (keys.isEmpty()) return
        val pool = RelayPool.defaultRelays().toSet()
        val targets = manager.relays.value.filter { it.isConnected && it.url in pool }.map { it.url }
        if (targets.isEmpty()) return

        val filter = NostrFilter.Builder()
            .authors(*keys.toTypedArray())
            .kinds(RemoteRelayList.KIND)
            .tag("d", RemoteRelayList.D_TAG)
            .limit(10)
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
                    val result = RemoteRelayList.parse(ev, keys, nowSec, RelayListConfig.MIN_CREATED_AT)
                    if (result is RemoteRelayList.Result.Accepted) {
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
            while (waited < RelayListConfig.FETCH_TIMEOUT_MS) {
                delay(200)
                waited += 200
                if (eose.size >= targets.size) break
            }
        } finally {
            try { manager.unsubscribe(subId) } catch (_: Exception) { }
        }
        best.get()?.let { RelayListStore.offer(it) }
    }
}
