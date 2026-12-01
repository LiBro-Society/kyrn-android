package com.bitchat.android.feed

/** Pure rules for Search. */
object SearchLogic {
    private val TAG_REGEX = Regex("""(?<![\p{L}\p{N}_&])#([\p{L}\p{N}_]{2,32})""")

    /** A query that starts with `#` is a hashtag search. */
    fun isHashtagQuery(query: String): Boolean = query.trim().startsWith("#") && query.trim().length > 1

    /** Lower-case tag without the `#`. */
    fun hashtagOf(query: String): String = query.trim().removePrefix("#").lowercase()

    /** Hashtags in a text, lower case, without the `#`, each once. */
    fun tagsIn(text: String): Set<String> =
        TAG_REGEX.findAll(text).map { it.groupValues[1].lowercase() }.toSet()

    /** The most used tags in the given posts, as "#tag", most used first then alphabetical. No invented trending: only counted. */
    fun topTopics(posts: List<FeedPost>, limit: Int = 8): List<String> {
        val counts = HashMap<String, Int>()
        for (p in posts) for (t in tagsIn(p.text)) counts[t] = (counts[t] ?: 0) + 1
        return counts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(limit)
            .map { "#" + it.key }
    }

    /** Posts for the query: a hashtag query needs the tag as a whole tag; any other query is a substring match. */
    fun matchPosts(query: String, posts: List<FeedPost>, limit: Int = 30): List<FeedPost> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val hits = if (isHashtagQuery(q)) {
            val tag = hashtagOf(q)
            posts.filter { tag in tagsIn(it.text) }
        } else {
            val lower = q.lowercase()
            posts.filter { it.text.lowercase().contains(lower) }
        }
        return hits.distinctBy { it.id }.sortedByDescending { it.createdAt }.take(limit)
    }

    /** People whose key, npub, name, handle or bio contains the query (cached profiles). With no query: nobody. */
    fun matchPeople(query: String, profiles: Map<String, ProfileData>, limit: Int = 15): List<String> {
        val q = query.trim().lowercase()
        if (q.isEmpty() || isHashtagQuery(q)) return emptyList()
        val bare = q.removePrefix("@")
        return profiles.entries.filter { (pub, data) ->
            pub.contains(q) ||
                FeedKeys.npubOf(pub).contains(q) ||
                data.shownName?.lowercase()?.contains(q) == true ||
                data.shownHandle?.lowercase()?.contains(q) == true ||
                (bare.isNotEmpty() && data.name?.lowercase()?.contains(bare) == true) ||
                data.about?.lowercase()?.contains(q) == true
        }.map { it.key }.take(limit)
    }
}
