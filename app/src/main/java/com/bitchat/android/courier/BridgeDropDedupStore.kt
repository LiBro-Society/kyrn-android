// Portions ported from bitchat (iOS), released under the Unlicense; distributed here under GPL-3.0.
package com.bitchat.android.courier

import com.bitchat.android.protocol.CourierEnvelope

/**
 * Bounded ID set with per-entry expiry timestamps.
 */
class ExpiringIDSet(
    private val capacity: Int,
    private val lifetimeMs: Long,
    initialEntries: Map<String, Long> = emptyMap(),
    nowMs: Long = System.currentTimeMillis()
) {
    private val entries = LinkedHashMap<String, Long>(initialEntries)

    init {
        prune(nowMs)
    }

    fun contains(id: String, nowMs: Long): Boolean {
        val recorded = entries[id] ?: return false
        return nowMs - recorded <= lifetimeMs
    }

    fun insert(id: String, nowMs: Long): Boolean {
        if (contains(id, nowMs)) return false
        entries[id] = nowMs
        prune(nowMs)
        return true
    }

    fun snapshot(nowMs: Long): Map<String, Long> {
        prune(nowMs)
        return LinkedHashMap(entries)
    }

    fun clear() {
        entries.clear()
    }

    private fun prune(nowMs: Long) {
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            if (nowMs - iter.next().value > lifetimeMs) {
                iter.remove()
            }
        }
        val overflow = entries.size - capacity
        if (overflow > 0) {
            entries.entries
                .sortedBy { it.value }
                .take(overflow)
                .forEach { entries.remove(it.key) }
        }
    }
}

/**
 * SQLite-backed persistence for bridge drop deduplication (`publishedDropKeys` and
 * `seenDropEventIDs`) across app restarts within the 24-hour courier window.
 */
class BridgeDropDedupStore(
    private val database: CourierDatabase? = null,
    private val capacity: Int = MAX_TRACKED_IDS,
    private val lifetimeMs: Long = CourierEnvelope.MAX_LIFETIME_MS,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val publishedDropKeys: ExpiringIDSet
    private val seenDropEventIDs: ExpiringIDSet

    init {
        val nowMs = clock()
        val loaded = database?.loadBridgeDropDedup(nowMs, lifetimeMs).orEmpty()
        publishedDropKeys = ExpiringIDSet(
            capacity = capacity,
            lifetimeMs = lifetimeMs,
            initialEntries = loaded[TYPE_PUBLISHED].orEmpty(),
            nowMs = nowMs
        )
        seenDropEventIDs = ExpiringIDSet(
            capacity = capacity,
            lifetimeMs = lifetimeMs,
            initialEntries = loaded[TYPE_SEEN].orEmpty(),
            nowMs = nowMs
        )
    }

    fun hasPublished(key: String, nowMs: Long = clock()): Boolean = synchronized(lock) {
        publishedDropKeys.contains(key, nowMs)
    }

    fun markPublished(key: String, nowMs: Long = clock()) = synchronized(lock) {
        if (publishedDropKeys.insert(key, nowMs)) {
            database?.upsertBridgeDropDedup(TYPE_PUBLISHED, key, nowMs)
        }
    }

    fun hasSeenEvent(eventId: String, nowMs: Long = clock()): Boolean = synchronized(lock) {
        seenDropEventIDs.contains(eventId, nowMs)
    }

    fun markSeenEvent(eventId: String, nowMs: Long = clock()) = synchronized(lock) {
        if (seenDropEventIDs.insert(eventId, nowMs)) {
            database?.upsertBridgeDropDedup(TYPE_SEEN, eventId, nowMs)
        }
    }

    fun wipe() {
        synchronized(lock) {
            publishedDropKeys.clear()
            seenDropEventIDs.clear()
            database?.clearBridgeDropDedup()
        }
    }

    companion object {
        const val MAX_TRACKED_IDS = 512
        private const val TYPE_PUBLISHED = "published"
        private const val TYPE_SEEN = "seen"
    }
}
