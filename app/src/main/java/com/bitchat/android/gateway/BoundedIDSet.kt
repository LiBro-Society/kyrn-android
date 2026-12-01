// Portions ported from bitchat (iOS), released under the Unlicense; distributed here under GPL-3.0.

package com.bitchat.android.gateway

/**
 * Insertion-ordered string set with a fixed capacity; the oldest entry is evicted when full.
 * Shared by the gateway and bridge loop-prevention caches.
 */
internal class BoundedIDSet(val capacity: Int) {
    private val members = LinkedHashSet<String>(minOf(capacity, 64))

    init {
        require(capacity > 0) { "Capacity must be positive" }
    }

    @Synchronized
    fun contains(id: String): Boolean = members.contains(id)

    /** Inserts [id] if absent. Returns false when [id] was already present. */
    @Synchronized
    fun insert(id: String): Boolean {
        if (members.contains(id)) return false
        if (members.size >= capacity) {
            val iterator = members.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
        members.add(id)
        return true
    }

    @Synchronized
    fun clear() {
        members.clear()
    }

    @Synchronized
    fun size(): Int = members.size
}
