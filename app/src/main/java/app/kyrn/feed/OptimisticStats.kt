package app.kyrn.feed

internal object OptimisticStats {
    fun like(cur: Map<String, FeedDatabase.PostStats>, postId: String, liked: Boolean): Map<String, FeedDatabase.PostStats> {
        val s = cur[postId] ?: FeedDatabase.PostStats()
        if (s.likedByMe == liked) return cur
        val count = (s.likeCount + if (liked) 1 else -1).coerceAtLeast(0)
        return cur + (postId to s.copy(likedByMe = liked, likeCount = count))
    }

    fun repost(cur: Map<String, FeedDatabase.PostStats>, postId: String, reposted: Boolean): Map<String, FeedDatabase.PostStats> {
        val s = cur[postId] ?: FeedDatabase.PostStats()
        if (s.repostedByMe == reposted) return cur
        val count = (s.repostCount + if (reposted) 1 else -1).coerceAtLeast(0)
        return cur + (postId to s.copy(repostedByMe = reposted, repostCount = count))
    }

    fun follow(cur: Set<String>, pubkey: String): Set<String> = if (pubkey in cur) cur - pubkey else cur + pubkey
}
