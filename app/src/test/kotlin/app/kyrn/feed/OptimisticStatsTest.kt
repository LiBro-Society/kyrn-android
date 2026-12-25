package app.kyrn.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class OptimisticStatsTest {
    private val postId = "post-a"

    private fun stats(
        replyCount: Int = 0,
        repostCount: Int = 0,
        likeCount: Int = 0,
        tipCount: Int = 0,
        tipTotalSompi: Long = 0L,
        baseTipCount: Int = 0,
        likedByMe: Boolean = false,
        repostedByMe: Boolean = false,
        tippedByMe: Boolean = false
    ) = FeedDatabase.PostStats(
        replyCount = replyCount,
        repostCount = repostCount,
        likeCount = likeCount,
        tipCount = tipCount,
        tipTotalSompi = tipTotalSompi,
        baseTipCount = baseTipCount,
        likedByMe = likedByMe,
        repostedByMe = repostedByMe,
        tippedByMe = tippedByMe
    )

    @Test
    fun likeOnMissingPostSetsLikedAndCountOne() {
        val result = OptimisticStats.like(emptyMap(), postId, liked = true)
        val s = result.getValue(postId)
        assertTrue(s.likedByMe)
        assertEquals(1, s.likeCount)
    }

    @Test
    fun unlikeFromThreeGivesTwoAndNotLiked() {
        val cur = mapOf(postId to stats(likeCount = 3, likedByMe = true))
        val s = OptimisticStats.like(cur, postId, liked = false).getValue(postId)
        assertFalse(s.likedByMe)
        assertEquals(2, s.likeCount)
    }

    @Test
    fun likeWhenAlreadyLikedReturnsSameMap() {
        val cur = mapOf(postId to stats(likeCount = 2, likedByMe = true))
        assertSame(cur, OptimisticStats.like(cur, postId, liked = true))
    }

    @Test
    fun unlikeOnMissingPostReturnsSameMap() {
        val cur = emptyMap<String, FeedDatabase.PostStats>()
        assertSame(cur, OptimisticStats.like(cur, postId, liked = false))
    }

    @Test
    fun unlikeAtZeroCountStaysZero() {
        val cur = mapOf(postId to stats(likeCount = 0, likedByMe = true))
        val s = OptimisticStats.like(cur, postId, liked = false).getValue(postId)
        assertFalse(s.likedByMe)
        assertEquals(0, s.likeCount)
    }

    @Test
    fun likeKeepsOtherFieldsOfThePost() {
        val original = stats(
            replyCount = 4,
            repostCount = 2,
            likeCount = 1,
            tipCount = 5,
            tipTotalSompi = 900L,
            baseTipCount = 2,
            repostedByMe = true,
            tippedByMe = true
        )
        val s = OptimisticStats.like(mapOf(postId to original), postId, liked = true).getValue(postId)
        assertEquals(original.copy(likedByMe = true, likeCount = 2), s)
    }

    @Test
    fun likeLeavesOtherPostsUnchanged() {
        val other = stats(likeCount = 7, likedByMe = true)
        val cur = mapOf("post-b" to other)
        val result = OptimisticStats.like(cur, postId, liked = true)
        assertEquals(2, result.size)
        assertSame(other, result.getValue("post-b"))
    }

    @Test
    fun repostOnMissingPostSetsRepostedAndCountOne() {
        val s = OptimisticStats.repost(emptyMap(), postId, reposted = true).getValue(postId)
        assertTrue(s.repostedByMe)
        assertEquals(1, s.repostCount)
    }

    @Test
    fun unrepostFromThreeGivesTwoAndNotReposted() {
        val cur = mapOf(postId to stats(repostCount = 3, repostedByMe = true))
        val s = OptimisticStats.repost(cur, postId, reposted = false).getValue(postId)
        assertFalse(s.repostedByMe)
        assertEquals(2, s.repostCount)
    }

    @Test
    fun repostWhenAlreadyRepostedReturnsSameMap() {
        val cur = mapOf(postId to stats(repostCount = 2, repostedByMe = true))
        assertSame(cur, OptimisticStats.repost(cur, postId, reposted = true))
    }

    @Test
    fun unrepostAtZeroCountStaysZero() {
        val cur = mapOf(postId to stats(repostCount = 0, repostedByMe = true))
        val s = OptimisticStats.repost(cur, postId, reposted = false).getValue(postId)
        assertFalse(s.repostedByMe)
        assertEquals(0, s.repostCount)
    }

    @Test
    fun repostKeepsOtherFieldsOfThePost() {
        val original = stats(
            replyCount = 4,
            repostCount = 2,
            likeCount = 6,
            tipCount = 5,
            tipTotalSompi = 900L,
            baseTipCount = 2,
            likedByMe = true,
            tippedByMe = true
        )
        val s = OptimisticStats.repost(mapOf(postId to original), postId, reposted = true).getValue(postId)
        assertEquals(original.copy(repostedByMe = true, repostCount = 3), s)
    }

    @Test
    fun repostLeavesOtherPostsUnchanged() {
        val other = stats(repostCount = 7, repostedByMe = true)
        val cur = mapOf("post-b" to other)
        val result = OptimisticStats.repost(cur, postId, reposted = true)
        assertEquals(2, result.size)
        assertSame(other, result.getValue("post-b"))
    }

    @Test
    fun followAddsMissingKey() {
        val result = OptimisticStats.follow(setOf("alice", "bob"), "carol")
        assertEquals(setOf("alice", "bob", "carol"), result)
    }

    @Test
    fun followRemovesPresentKey() {
        val result = OptimisticStats.follow(setOf("alice", "bob"), "alice")
        assertEquals(setOf("bob"), result)
    }

    @Test
    fun followKeepsOtherKeys() {
        val result = OptimisticStats.follow(setOf("alice", "bob", "carol"), "bob")
        assertEquals(setOf("alice", "carol"), result)
    }
}
