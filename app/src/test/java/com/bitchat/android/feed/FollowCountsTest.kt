package com.bitchat.android.feed

import com.bitchat.android.nostr.NostrEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowCountsTest {
    private fun hex(c: Char) = c.toString().repeat(64)
    private val me = hex('a')

    private fun list(author: String, at: Int, vararg followed: String, id: String = "id$at$author".take(8)) = NostrEvent(
        id = id, pubkey = author, createdAt = at, kind = 3,
        tags = followed.map { listOf("p", it) }, content = "", sig = "s"
    )

    @Test
    fun followingCountsDistinctValidPeopleInTheNewestList() {
        val old = list(me, 1, hex('b'))
        val new = list(me, 5, hex('b'), hex('b'), hex('c'), "not-a-key", me)
        assertEquals(2, FollowCounts.followingCount(listOf(old, new), me)) // b, c; not itself, not duplicates, not junk
    }

    @Test
    fun followingIsNullWithoutAContactList() {
        assertNull(FollowCounts.followingCount(emptyList(), me))
    }

    @Test
    fun followersCountDistinctAuthorsListingTheTarget() {
        val lists = listOf(list(hex('b'), 1, me), list(hex('c'), 1, me, hex('d')), list(hex('e'), 1, hex('d')))
        assertEquals(FollowerCount(2, capped = false), FollowCounts.followerCount(lists, me))
    }

    @Test
    fun anAuthorsNewestListDecides() {
        val dropped = listOf(list(hex('b'), 1, me), list(hex('b'), 9, hex('d')))
        assertEquals(0, FollowCounts.followerCount(dropped, me).count)
        val refollowed = listOf(list(hex('b'), 1, hex('d')), list(hex('b'), 9, me))
        assertEquals(1, FollowCounts.followerCount(refollowed, me).count)
    }

    @Test
    fun theTargetDoesNotCountItself() {
        assertEquals(0, FollowCounts.followerCount(listOf(list(me, 1, me)), me).count)
    }

    @Test
    fun reachingTheQueryLimitMarksTheCountAsCapped() {
        val lists = (0 until 3).map { list(hex('b'), it, me, id = "i$it") }
        assertTrue(FollowCounts.followerCount(lists, me, limit = 3).capped)
        assertFalse(FollowCounts.followerCount(lists, me, limit = 4).capped)
    }

    @Test
    fun countsAreFormattedWithThousandsSeparators() {
        assertEquals("0", FollowCounts.format(0))
        assertEquals("54", FollowCounts.format(54))
        assertEquals("1,204", FollowCounts.format(1204))
        assertEquals("500+", FollowCounts.format(500, capped = true))
    }

    @Test
    fun newFollowersAreTheNewestListsThatNameYou() {
        val lists = listOf(
            list(hex('b'), 1, me), list(hex('b'), 9, hex('d')), // b unfollowed
            list(hex('c'), 5, me), // c follows
            list(me, 7, me), // yourself never counts
            list(hex('e'), 3, hex('d'))
        )
        assertEquals(listOf(hex('c') to 5), FollowCounts.newFollowers(lists, me))
    }
}
