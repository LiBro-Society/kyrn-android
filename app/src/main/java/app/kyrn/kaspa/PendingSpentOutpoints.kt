package app.kyrn.kaspa

import app.kyrn.kaspa.core.Outpoint
import app.kyrn.kaspa.core.UtxoEntry

class PendingSpentOutpoints(
    private val ttlMs: Long = TTL_MS,
    private val now: () -> Long = System::currentTimeMillis
) {
    private val spentByAddress = HashMap<String, MutableMap<String, Long>>()

    @Synchronized
    fun filter(address: String, fresh: List<UtxoEntry>): List<UtxoEntry> {
        val active = pruneAndGet(address) ?: return fresh
        return fresh.filterNot { outpointKey(it.outpoint) in active }
    }

    @Synchronized
    fun record(address: String, outpoints: List<Outpoint>) {
        if (outpoints.isEmpty()) return
        val timestamp = now()
        val bucket = spentByAddress.getOrPut(normalizeAddress(address)) { HashMap() }
        for (outpoint in outpoints) {
            bucket[outpointKey(outpoint)] = timestamp
        }
    }

    @Synchronized
    fun pendingCount(address: String): Int = pruneAndGet(address)?.size ?: 0

    @Synchronized
    fun clear() {
        spentByAddress.clear()
    }

    private fun pruneAndGet(address: String): Map<String, Long>? {
        val addrKey = normalizeAddress(address)
        val bucket = spentByAddress[addrKey] ?: return null
        val expiryCutoff = now() - ttlMs
        val iter = bucket.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value < expiryCutoff) {
                iter.remove()
            }
        }
        if (bucket.isEmpty()) {
            spentByAddress.remove(addrKey)
            return null
        }
        return bucket
    }

    private fun normalizeAddress(address: String): String = address.trim().lowercase()

    companion object {
        const val TTL_MS = 120_000L

        internal fun outpointKey(outpoint: Outpoint): String =
            "${outpoint.transactionId.trim().lowercase()}:${outpoint.index}"
    }
}
