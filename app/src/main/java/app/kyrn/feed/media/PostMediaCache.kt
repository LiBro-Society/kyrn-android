package app.kyrn.feed.media

import app.kyrn.feed.FeedDatabase
import app.kyrn.nostr.NostrEvent

object PostMediaCache {
    private const val MAX_ENTRIES = 600
    private val cache = object : LinkedHashMap<String, List<List<String>>>(MAX_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<List<String>>>?): Boolean {
            return size > MAX_ENTRIES
        }
    }

    fun remember(event: NostrEvent) {
        val tags = event.tags.filter { it.firstOrNull() == "imeta" }
        synchronized(cache) {
            cache[event.id] = tags
        }
    }

    fun imetaIfCached(postId: String): List<List<String>>? =
        synchronized(cache) { cache[postId] }

    fun warmUp(db: FeedDatabase, postIds: Collection<String>): Boolean {
        val missing = synchronized(cache) {
            postIds.distinct().filter { it !in cache }
        }
        if (missing.isEmpty()) return false
        var loadedNonEmpty = false
        for (id in missing) {
            val tags = try {
                db.getPostEvent(id)?.tags.orEmpty().filter { it.firstOrNull() == "imeta" }
            } catch (_: Exception) {
                emptyList()
            }
            if (tags.isNotEmpty()) loadedNonEmpty = true
            synchronized(cache) {
                cache[id] = tags
            }
        }
        return loadedNonEmpty
    }

    fun imeta(db: FeedDatabase, postId: String): List<List<String>> {
        synchronized(cache) {
            cache[postId]?.let { return it }
        }
        val tags = try {
            db.getPostEvent(postId)?.tags.orEmpty().filter { it.firstOrNull() == "imeta" }
        } catch (_: Exception) {
            emptyList()
        }
        synchronized(cache) {
            cache[postId] = tags
        }
        return tags
    }

    fun clear() {
        synchronized(cache) {
            cache.clear()
        }
    }
}
