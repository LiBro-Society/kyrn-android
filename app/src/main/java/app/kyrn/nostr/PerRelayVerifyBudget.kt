package app.kyrn.nostr

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class PerRelayVerifyBudget(
    private val perRelayMax: Int,
    private val globalMax: Int
) {
    private val seenByRelay = ConcurrentHashMap.newKeySet<String>()
    private val verifiedIds = ConcurrentHashMap.newKeySet<String>()
    private val perRelayCounts = ConcurrentHashMap<String, AtomicInteger>()
    private val cappedRelaysSet = ConcurrentHashMap.newKeySet<String>()
    private val totalCount = AtomicInteger(0)
    private val globalCapHit = AtomicBoolean(false)

    init {
        require(perRelayMax >= 1) { "perRelayMax must be >= 1" }
        require(globalMax >= 1) { "globalMax must be >= 1" }
    }

    fun tryAcquire(relayUrl: String, eventId: String): Boolean {
        if (globalCapHit.get() || relayUrl in cappedRelaysSet) return false
        if (eventId.length > 128) {
            val badCount = perRelayCounts.computeIfAbsent(relayUrl) { AtomicInteger(0) }.incrementAndGet()
            if (badCount > perRelayMax) cappedRelaysSet.add(relayUrl)
            return false
        }
        val id = eventId.trim().lowercase()
        if (!HEX64.matches(id)) {
            val badCount = perRelayCounts.computeIfAbsent(relayUrl) { AtomicInteger(0) }.incrementAndGet()
            if (badCount > perRelayMax) cappedRelaysSet.add(relayUrl)
            return false
        }
        if (id in verifiedIds) return false
        val key = "$relayUrl\u0000$id"
        if (!seenByRelay.add(key)) return false
        val relayCount = perRelayCounts.computeIfAbsent(relayUrl) { AtomicInteger(0) }.incrementAndGet()
        if (relayCount > perRelayMax) {
            cappedRelaysSet.add(relayUrl)
            return false
        }
        if (totalCount.incrementAndGet() > globalMax) {
            globalCapHit.set(true)
            return false
        }
        return true
    }

    fun markVerified(eventId: String) {
        if (eventId.length > 128) return
        val id = eventId.trim().lowercase()
        if (HEX64.matches(id)) verifiedIds.add(id)
    }

    fun isRelayCapped(relayUrl: String): Boolean = relayUrl in cappedRelaysSet

    fun cappedRelays(): Set<String> = cappedRelaysSet.toSet()

    fun wasGlobalCapHit(): Boolean = globalCapHit.get()

    internal fun seenSizeForTests(): Int = seenByRelay.size

    companion object {
        private val HEX64 = Regex("^[0-9a-f]{64}$")
    }
}
