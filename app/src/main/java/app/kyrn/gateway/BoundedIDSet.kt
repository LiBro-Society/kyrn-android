package app.kyrn.gateway

internal class BoundedIDSet(val capacity: Int) {
    private val seen = LinkedHashSet<String>(minOf(capacity, 64))

    init {
        require(capacity > 0) { "Capacity must be positive" }
    }

    @Synchronized
    fun contains(id: String): Boolean = id in seen

    @Synchronized
    fun insert(id: String): Boolean {
        if (id in seen) return false
        if (seen.size >= capacity) {
            val eldest = seen.iterator()
            if (eldest.hasNext()) {
                eldest.next()
                eldest.remove()
            }
        }
        seen.add(id)
        return true
    }

    @Synchronized
    fun clear() {
        seen.clear()
    }

    @Synchronized
    fun size(): Int = seen.size
}
