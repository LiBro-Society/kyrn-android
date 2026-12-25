package app.kyrn.feed

import app.kyrn.board.BoardItem
import kotlin.math.abs

sealed class HomeFeedItem {
    abstract val id: String
    abstract val sortTimeSeconds: Long
    abstract val isNearby: Boolean

    data class Nostr(
        val post: FeedPost,
        override val isNearby: Boolean = false
    ) : HomeFeedItem() {
        override val id: String get() = post.id
        override val sortTimeSeconds: Long get() = post.sortTime.toLong()
    }

    data class Nearby(
        val item: BoardItem
    ) : HomeFeedItem() {
        override val id: String get() = item.id
        override val sortTimeSeconds: Long get() = item.timeMs / 1000L
        override val isNearby: Boolean get() = true
    }
}

object HomeFeedMerge {
    const val DEDUP_WINDOW_SECONDS: Long = 600L

    const val MAX_NEARBY_PER_AUTHOR: Int = 3

    const val MAX_NEARBY_TOTAL: Int = 20

    private val HEX64 = Regex("^[0-9a-f]{64}$")

    fun isAccountKey(key: String?): Boolean =
        key != null && HEX64.matches(key.trim().lowercase())

    fun resolvedAccountKey(item: BoardItem, me: String?): String? {
        val bound = item.accountKey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (bound != null) return bound
        return if (item.isOwn) me?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } else null
    }

    fun nearbyAuthorKey(item: BoardItem, me: String?): String {
        val acct = resolvedAccountKey(item, me)
        if (acct != null) return "acct:$acct"
        if (item.isOwn) return "own"
        val peer = item.senderPeer?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (peer != null) return "peer:$peer"
        return "nick:${item.nickname.trim().lowercase()}"
    }

    fun matchesNostrPost(post: FeedPost, item: BoardItem, me: String?): Boolean {
        val boardText = item.text.trim()
        if (boardText.isEmpty()) return false
        if (post.text.trim() != boardText) return false
        val boardAuthor = resolvedAccountKey(item, me) ?: return false
        val nostrAuthor = post.pubkey.trim().lowercase()
        if (boardAuthor != nostrAuthor) return false
        val boardTimeSec = item.timeMs / 1000L
        return abs(post.createdAt.toLong() - boardTimeSec) <= DEDUP_WINDOW_SECONDS
    }

    fun mergeFollowing(
        nostrPosts: List<FeedPost>,
        boardItems: List<BoardItem>,
        me: String?,
        nearbyNostrPosts: List<FeedPost> = emptyList()
    ): List<HomeFeedItem> {
        val uniqueNostr = nostrPosts.distinctBy { it.id }
        val followingIds = uniqueNostr.mapTo(HashSet(uniqueNostr.size)) { it.id }

        val sortedNearbyNostr = nearbyNostrPosts
            .asSequence()
            .filter { it.text.isNotBlank() }
            .distinctBy { it.id }
            .sortedWith(compareByDescending<FeedPost> { it.sortTime }.thenBy { it.id })
            .toList()
        val nearbyNostrIds = sortedNearbyNostr.mapTo(HashSet(sortedNearbyNostr.size)) { it.id }
        val unfollowedNearbyNostr = sortedNearbyNostr.filter { it.id !in followingIds }

        val sortedBoard = boardItems
            .asSequence()
            .filter { it.text.isNotBlank() }
            .distinctBy { it.id }
            .sortedWith(compareByDescending<BoardItem> { it.timeMs }.thenBy { it.id })
            .toList()

        val matchedFollowing = BooleanArray(uniqueNostr.size) { idx ->
            uniqueNostr[idx].id in nearbyNostrIds
        }
        val unmatchedBoard = ArrayList<BoardItem>(sortedBoard.size)

        for (item in sortedBoard) {
            val boardTimeSec = item.timeMs / 1000L
            var bestIdx = -1
            var bestDelta = Long.MAX_VALUE
            for (i in uniqueNostr.indices) {
                val post = uniqueNostr[i]
                if (!matchesNostrPost(post, item, me)) continue
                val delta = abs(post.createdAt.toLong() - boardTimeSec)
                if (delta < bestDelta) {
                    bestDelta = delta
                    bestIdx = i
                }
            }
            if (bestIdx >= 0) {
                matchedFollowing[bestIdx] = true
                continue
            }
            val matchesUnfollowedNearby = unfollowedNearbyNostr.any { post ->
                matchesNostrPost(post, item, me)
            }
            if (!matchesUnfollowedNearby) {
                unmatchedBoard.add(item)
            }
        }

        val nearbyPerAuthor = HashMap<String, Int>()
        var nearbyTotal = 0
        for (i in uniqueNostr.indices) {
            if (!matchedFollowing[i]) continue
            val authorKey = "acct:${uniqueNostr[i].pubkey.trim().lowercase()}"
            val prev = nearbyPerAuthor[authorKey] ?: 0
            if (prev < MAX_NEARBY_PER_AUTHOR) {
                nearbyPerAuthor[authorKey] = prev + 1
                nearbyTotal += 1
            }
        }

        val candidates = ArrayList<HomeFeedItem>(unfollowedNearbyNostr.size + unmatchedBoard.size)
        unfollowedNearbyNostr.forEach { candidates.add(HomeFeedItem.Nostr(it, isNearby = true)) }
        unmatchedBoard.forEach { candidates.add(HomeFeedItem.Nearby(it)) }
        candidates.sortWith(
            compareByDescending<HomeFeedItem> { it.sortTimeSeconds }
                .thenBy { if (it is HomeFeedItem.Nostr) 0 else 1 }
                .thenBy { it.id }
        )

        val admittedNearby = ArrayList<HomeFeedItem>()
        for (candidate in candidates) {
            if (nearbyTotal >= MAX_NEARBY_TOTAL) break
            val authorKey = when (candidate) {
                is HomeFeedItem.Nostr -> "acct:${candidate.post.pubkey.trim().lowercase()}"
                is HomeFeedItem.Nearby -> nearbyAuthorKey(candidate.item, me)
            }
            val count = nearbyPerAuthor[authorKey] ?: 0
            if (count >= MAX_NEARBY_PER_AUTHOR) continue
            nearbyPerAuthor[authorKey] = count + 1
            nearbyTotal += 1
            admittedNearby.add(candidate)
        }

        val merged = ArrayList<HomeFeedItem>(uniqueNostr.size + admittedNearby.size)
        uniqueNostr.forEachIndexed { idx, post ->
            merged.add(HomeFeedItem.Nostr(post, isNearby = matchedFollowing[idx]))
        }
        merged.addAll(admittedNearby)
        merged.sortWith(
            compareByDescending<HomeFeedItem> { it.sortTimeSeconds }
                .thenBy { if (it is HomeFeedItem.Nostr) 0 else 1 }
                .thenBy { it.id }
        )
        return merged
    }

    fun upgradeNearbyInPlace(
        shown: List<HomeFeedItem>,
        nearbyNostrPosts: List<FeedPost>,
        me: String?
    ): List<HomeFeedItem> {
        if (nearbyNostrPosts.isEmpty() || shown.none { it is HomeFeedItem.Nearby }) return shown
        val seenNostrIds = shown.mapNotNullTo(HashSet()) { (it as? HomeFeedItem.Nostr)?.post?.id }
        val result = shown.toMutableList()
        var changed = false
        for (i in result.indices) {
            val entry = result[i] as? HomeFeedItem.Nearby ?: continue
            val boardTimeSec = entry.item.timeMs / 1000L
            val match = nearbyNostrPosts
                .asSequence()
                .filter { it.id !in seenNostrIds && matchesNostrPost(it, entry.item, me) }
                .minByOrNull { abs(it.createdAt.toLong() - boardTimeSec) }
                ?: continue
            seenNostrIds.add(match.id)
            result[i] = HomeFeedItem.Nostr(match, isNearby = true)
            changed = true
        }
        return if (changed) result else shown
    }

    fun appendOlderNostr(
        shown: List<HomeFeedItem>,
        olderPosts: List<FeedPost>,
        me: String?
    ): List<HomeFeedItem> {
        if (olderPosts.isEmpty()) return shown
        val seenNostrIds = shown.mapNotNullTo(HashSet()) { (it as? HomeFeedItem.Nostr)?.post?.id }
        val result = shown.toMutableList()
        var changed = false
        for (post in olderPosts) {
            if (!seenNostrIds.add(post.id)) continue
            val matchIdx = result.indexOfFirst { entry ->
                entry is HomeFeedItem.Nearby && matchesNostrPost(post, entry.item, me)
            }
            if (matchIdx >= 0) {
                result[matchIdx] = HomeFeedItem.Nostr(post, isNearby = true)
            } else {
                result.add(HomeFeedItem.Nostr(post, isNearby = false))
            }
            changed = true
        }
        return if (changed) result else shown
    }

    fun pruneRemovedNearby(
        shown: List<HomeFeedItem>,
        liveBoardItems: List<BoardItem>
    ): List<HomeFeedItem> {
        if (shown.none { it is HomeFeedItem.Nearby }) return shown
        val liveIds = liveBoardItems.mapTo(HashSet(liveBoardItems.size)) { it.id }
        val filtered = shown.filter { entry ->
            entry !is HomeFeedItem.Nearby || entry.id in liveIds
        }
        return if (filtered.size == shown.size) shown else filtered
    }

    fun newCount(onScreen: List<HomeFeedItem>, live: List<HomeFeedItem>): Int {
        if (onScreen.isEmpty()) return 0
        val ids = onScreen.mapTo(HashSet(onScreen.size)) { it.id }
        val newestShown = onScreen.maxOf { it.sortTimeSeconds }
        return live.count { it.id !in ids && it.sortTimeSeconds > newestShown }
    }
}
