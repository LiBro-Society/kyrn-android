// Portions ported from bitchat (iOS), released under the Unlicense; distributed here under GPL-3.0.
package com.bitchat.android.courier

import com.bitchat.android.protocol.PrekeyBundle

/**
 * Persisted cache of verified peer [PrekeyBundle]s with monotonic ingest (`generatedAt`),
 * `MAX_PEERS = 200` LRU eviction, `MAX_SEALING_AGE_MS = 7 d` staleness guard, and stable
 * per-`messageID` prekey assignments so retries and multiple couriers consume only one prekey.
 */
class PrekeyBundleStore(
    private val database: CourierDatabase? = null,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    data class StoredBundle(
        val noiseKey: ByteArray,
        val prekeys: List<PrekeyBundle.Prekey>,
        val generatedAt: ULong,
        var updatedAtMs: Long,
        val assignments: LinkedHashMap<String, UInt> = LinkedHashMap()
    )

    private val lock = Any()
    private val bundles = LinkedHashMap<String, StoredBundle>()

    init {
        database?.loadAllPrekeyBundles()?.forEach { row ->
            val noiseKey = hexToBytes(row.noiseKeyHex) ?: return@forEach
            val stored = StoredBundle(
                noiseKey = noiseKey,
                prekeys = row.prekeys,
                generatedAt = row.generatedAt,
                updatedAtMs = row.updatedAtMs,
                assignments = LinkedHashMap(row.assignments)
            )
            bundles[row.noiseKeyHex] = stored
        }
    }

    /** Record a signature-verified bundle when strictly newer (`generatedAt`) and within clock skew bounds. */
    fun ingest(bundle: PrekeyBundle, nowMs: Long = clock()): Boolean = synchronized(lock) {
        if (bundle.noiseStaticPublicKey.size != PrekeyBundle.KEY_LENGTH) return false
        if (bundle.prekeys.isEmpty() || bundle.prekeys.size > PrekeyBundle.MAX_PREKEYS) return false
        val maxGeneratedAt = (nowMs.coerceAtLeast(0L)).toULong() + MAX_FUTURE_SKEW_MS.toULong()
        if (bundle.generatedAt > maxGeneratedAt) return false

        val keyHex = bytesToHex(bundle.noiseStaticPublicKey)
        val existing = bundles[keyHex]
        if (existing != null && bundle.generatedAt <= existing.generatedAt) {
            return false
        }

        val liveIds = bundle.prekeys.mapTo(HashSet()) { it.id }
        val retainedAssignments = LinkedHashMap<String, UInt>()
        existing?.assignments?.forEach { (msgId, prekeyId) ->
            if (prekeyId in liveIds) {
                retainedAssignments[msgId] = prekeyId
            }
        }

        val stored = StoredBundle(
            noiseKey = bundle.noiseStaticPublicKey.copyOf(),
            prekeys = bundle.prekeys.map { PrekeyBundle.Prekey(it.id, it.publicKey.copyOf()) },
            generatedAt = bundle.generatedAt,
            updatedAtMs = nowMs,
            assignments = retainedAssignments
        )
        bundles[keyHex] = stored
        val evicted = enforceCapLocked()
        database?.upsertPrekeyBundle(stored.toRow(keyHex))
        if (evicted.isNotEmpty()) database?.deletePrekeyBundles(evicted)
        true
    }

    /**
     * Select or reuse a prekey for sealing [messageID] to [recipientNoiseKey]. Returns `null` if no
     * fresh (`<= 7 d`) bundle with prekeys is known.
     */
    fun assignPrekey(
        messageID: String,
        recipientNoiseKey: ByteArray,
        nowMs: Long = clock()
    ): PrekeyBundle.Prekey? = synchronized(lock) {
        val keyHex = bytesToHex(recipientNoiseKey)
        val stored = bundles[keyHex] ?: return null
        if (stored.prekeys.isEmpty()) return null
        if (nowMs - stored.updatedAtMs > MAX_SEALING_AGE_MS) return null

        val existingAssignedId = stored.assignments[messageID]
        if (existingAssignedId != null) {
            stored.prekeys.firstOrNull { it.id == existingAssignedId }?.let { return it }
        }

        val assignedSet = stored.assignments.values.toHashSet()
        val chosen = stored.prekeys.firstOrNull { it.id !in assignedSet }
            ?: stored.prekeys.firstOrNull()
            ?: return null

        stored.assignments[messageID] = chosen.id
        while (stored.assignments.size > MAX_ASSIGNMENTS_PER_PEER) {
            val oldest = stored.assignments.entries.firstOrNull()?.key ?: break
            stored.assignments.remove(oldest)
        }
        database?.upsertPrekeyBundle(stored.toRow(keyHex))
        chosen
    }

    /** Forget assignment for [messageID] after delivery or expiration. */
    fun clearAssignment(messageID: String, recipientNoiseKey: ByteArray? = null) = synchronized(lock) {
        if (recipientNoiseKey != null) {
            val keyHex = bytesToHex(recipientNoiseKey)
            val stored = bundles[keyHex] ?: return
            if (stored.assignments.remove(messageID) != null) {
                database?.upsertPrekeyBundle(stored.toRow(keyHex))
            }
            return
        }
        bundles.forEach { (keyHex, stored) ->
            if (stored.assignments.remove(messageID) != null) {
                database?.upsertPrekeyBundle(stored.toRow(keyHex))
            }
        }
    }

    fun bundleFor(noiseKey: ByteArray): StoredBundle? = synchronized(lock) {
        bundles[bytesToHex(noiseKey)]
    }

    fun peerCount(): Int = synchronized(lock) { bundles.size }

    /** Panic wipe: drop all cached peer prekey bundles. */
    fun wipe() {
        synchronized(lock) {
            bundles.clear()
            database?.clearPrekeyBundles()
        }
    }

    private fun enforceCapLocked(): List<String> {
        val evicted = mutableListOf<String>()
        while (bundles.size > MAX_PEERS) {
            val victim = bundles.entries.minByOrNull { it.value.updatedAtMs } ?: break
            bundles.remove(victim.key)
            evicted += victim.key
        }
        return evicted
    }

    private fun StoredBundle.toRow(keyHex: String) = CourierDatabase.StoredPrekeyBundleRow(
        noiseKeyHex = keyHex,
        prekeys = prekeys,
        generatedAt = generatedAt,
        updatedAtMs = updatedAtMs,
        assignments = assignments
    )

    companion object {
        const val MAX_PEERS = 200
        const val MAX_SEALING_AGE_MS = 7L * 24L * 3600L * 1000L
        const val MAX_FUTURE_SKEW_MS = 10L * 60L * 1000L
        private const val MAX_ASSIGNMENTS_PER_PEER = 256

        private fun bytesToHex(bytes: ByteArray): String =
            bytes.joinToString("") { "%02x".format(it) }

        private fun hexToBytes(hex: String): ByteArray? {
            if (hex.length % 2 != 0) return null
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val b = hex.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
                out[i] = b.toByte()
            }
            return out
        }
    }
}
