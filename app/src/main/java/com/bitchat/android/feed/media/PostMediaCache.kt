package com.bitchat.android.feed.media

import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.nostr.NostrEvent

/**
 * Remembers the `imeta` tags of notes (picture and video descriptions) by post id, so the screens can
 * show media without reading the stored event every time. Filled whenever a post is stored
 * ([FeedDatabase.putPost]); on a miss the stored event is read once.
 */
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

    /** Non-blocking memory-only lookup for [postId], or null on cache miss. */
    fun imetaIfCached(postId: String): List<List<String>>? =
        synchronized(cache) { cache[postId] }

    /**
     * Pre-warms missing `imeta` entries from [db] off the main thread.
     * Returns `true` if at least one newly loaded entry had non-empty `imeta` tags.
     */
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

    /** imeta tags for [postId], or empty. Never throws. */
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
