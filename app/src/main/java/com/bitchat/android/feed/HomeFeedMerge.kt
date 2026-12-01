package com.bitchat.android.feed

import com.bitchat.android.board.BoardItem
import kotlin.math.abs

/**
 * One item in the merged Home feed: either a verified Nostr post (optionally also heard nearby)
 * or a nearby-only board/public-mesh post with no matching Nostr event yet.
 */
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

/**
 * Pure merge, de-duplication, and spam-guard rules for showing nearby board posts inside Home.
 * Reads only [FeedPost]s and [BoardItem]s — never private conversations or DMs.
 */
object HomeFeedMerge {
    /** Two copies of the same post within 10 minutes collapse into one Nostr card. */
    const val DEDUP_WINDOW_SECONDS: Long = 600L

    /** Maximum nearby posts per nearby author in the visible Home list. */
    const val MAX_NEARBY_PER_AUTHOR: Int = 3

    /** Maximum nearby posts in total in the Home list so a busy crowd cannot flood Home. */
    const val MAX_NEARBY_TOTAL: Int = 20

    private val HEX64 = Regex("^[0-9a-f]{64}$")

    /** True when [key] is a 64-hex Nostr public key. */
    fun isAccountKey(key: String?): Boolean =
        key != null && HEX64.matches(key.trim().lowercase())

    /** Resolved Nostr account key for [item], falling back to [me] for own posts. */
    fun resolvedAccountKey(item: BoardItem, me: String?): String? {
        val bound = item.accountKey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (bound != null) return bound
        return if (item.isOwn) me?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } else null
    }

    /** Stable author bucket used to enforce [MAX_NEARBY_PER_AUTHOR]. */
    fun nearbyAuthorKey(item: BoardItem, me: String?): String {
        val acct = resolvedAccountKey(item, me)
        if (acct != null) return "acct:$acct"
        if (item.isOwn) return "own"
        val peer = item.senderPeer?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (peer != null) return "peer:$peer"
        return "nick:${item.nickname.trim().lowercase()}"
    }

    /**
     * True when [post] and [item] are the same author's post with identical trimmed text within
     * ±[DEDUP_WINDOW_SECONDS]. Unbound mesh peers never collapse onto Nostr accounts.
     */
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

    /**
     * Merges Following [nostrPosts], mesh-received signed [nearbyNostrPosts], and [boardItems]
     * chronologically (newest first):
     * 1. Exact-id de-dups [nearbyNostrPosts] with Following [nostrPosts] (stays one Nostr card
     *    with `isNearby = true`).
     * 2. Collapses board items matching any Following or nearby Nostr post (same author, same
     *    trimmed text, ±10 min) so the board copy never renders as a second item.
     * 3. Caps nearby posts (unfollowed signed nearby posts + unmatched board items, plus up to
     *    [MAX_NEARBY_PER_AUTHOR] per matched Following author) at [MAX_NEARBY_PER_AUTHOR] per
     *    author and [MAX_NEARBY_TOTAL] total (keeping the newest; never drops Following posts).
     */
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

    /**
     * Upgrades any board-only [HomeFeedItem.Nearby] items already on screen to full
     * [HomeFeedItem.Nostr] items (`isNearby = true`) when their matching signed nearby Nostr event
     * arrives shortly afterward, without disturbing scroll position or duplicating existing ids.
     */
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

    /**
     * Appends older Nostr posts onto a frozen [shown] list without duplicating existing Nostr IDs.
     * If an older Nostr post matches a nearby-only item already in [shown], that item is upgraded
     * in place to a deduped Nostr item with `isNearby = true`.
     */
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

    /**
     * Drops any nearby-only item from [shown] that is no longer present in [liveBoardItems]
     * (deleted via tombstone or expired after 7 days), without disturbing scroll order or Nostr posts.
     */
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

    /** Live items that are not on screen and are newer than the newest item currently shown. */
    fun newCount(onScreen: List<HomeFeedItem>, live: List<HomeFeedItem>): Int {
        if (onScreen.isEmpty()) return 0
        val ids = onScreen.mapTo(HashSet(onScreen.size)) { it.id }
        val newestShown = onScreen.maxOf { it.sortTimeSeconds }
        return live.count { it.id !in ids && it.sortTimeSeconds > newestShown }
    }
}
