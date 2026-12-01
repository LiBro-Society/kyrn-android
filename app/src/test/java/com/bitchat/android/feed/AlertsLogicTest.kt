package com.bitchat.android.feed

import com.bitchat.android.nostr.NostrKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertsLogicTest {
    private fun alert(id: String, actor: String, kind: Int, target: String? = null, text: String = "", at: Int = 1) =
        FeedDatabase.FeedAlert(id, actor, kind, target, text, at)

    private val t = AlertTemplates(
        liked = "%1\$s liked your post",
        likedOthers = "%1\$s and %2\$d others liked your post",
        reposted = "%1\$s reposted your post",
        repostedOthers = "%1\$s and %2\$d others reposted your post",
        replied = "%1\$s replied to you",
        mentioned = "%1\$s mentioned you",
        tipped = "%1\$s tipped you %2\$s \$KAS"
    )

    @Test
    fun likesOnTheSamePostAreGroupedNewestActorFirst() {
        val groups = AlertsLogic.group(
            listOf(
                alert("1", "jon", NostrKind.REACTION, "p1", at = 10),
                alert("2", "ana", NostrKind.REACTION, "p1", at = 30),
                alert("3", "kim", NostrKind.REACTION, "p1", at = 20),
                alert("4", "lee", NostrKind.REACTION, "p1", at = 5)
            ),
            seenAt = 0
        )
        assertEquals(1, groups.size)
        assertEquals(listOf("ana", "kim", "jon", "lee"), groups[0].actors)
        assertEquals("ana and 3 others liked your post", AlertsLogic.sentence(groups[0], "ana", t))
    }

    @Test
    fun likesAndRepostsOnDifferentPostsStaySeparate() {
        val groups = AlertsLogic.group(
            listOf(
                alert("1", "a", NostrKind.REACTION, "p1", at = 3),
                alert("2", "b", NostrKind.REACTION, "p2", at = 2),
                alert("3", "c", NostrKind.REPOST, "p1", at = 1)
            ), 0
        )
        assertEquals(3, groups.size)
        assertEquals("a liked your post", AlertsLogic.sentence(groups[0], "a", t))
    }

    @Test
    fun repliesMentionsAndTipsAreSingleRows() {
        val groups = AlertsLogic.group(
            listOf(
                alert("r", "a", NostrKind.TEXT_NOTE, "p1", "nice", at = 3),
                alert("m", "b", NostrKind.TEXT_NOTE, null, "hey @you", at = 2),
                alert("t", "c", NostrKind.KASPA_TIP_RECEIPT, "p1", "Tipped you 5 KAS", at = 1)
            ), 0
        )
        assertEquals(listOf(AlertGroupKind.REPLY, AlertGroupKind.MENTION, AlertGroupKind.TIP), groups.map { it.kind })
        assertEquals("5", groups[2].amountText)
        assertEquals("c tipped you 5 \$KAS", AlertsLogic.sentence(groups[2], "c", t))
        assertNull(groups[2].snippet)
        assertEquals("nice", groups[0].snippet)
    }

    @Test
    fun mentionsTabKeepsRepliesAndMentionsOnly() {
        val groups = AlertsLogic.group(
            listOf(
                alert("r", "a", NostrKind.TEXT_NOTE, "p1", "x", 3),
                alert("l", "b", NostrKind.REACTION, "p1", at = 2),
                alert("t", "c", NostrKind.KASPA_TIP_RECEIPT, "p1", "Tipped you 1 KAS", 1)
            ), 0
        )
        assertEquals(listOf(AlertGroupKind.REPLY), AlertsLogic.mentionsOnly(groups).map { it.kind })
    }

    @Test
    fun unreadMeansNewerThanTheLastVisit() {
        val groups = AlertsLogic.group(listOf(alert("a", "x", NostrKind.TEXT_NOTE, "p", "t", 100), alert("b", "y", NostrKind.TEXT_NOTE, "p", "t", 50)), seenAt = 60)
        assertTrue(groups.first { it.id == "a" }.unread)
        assertFalse(groups.first { it.id == "b" }.unread)
    }

    @Test
    fun unknownKindsAreDropped() {
        assertEquals(0, AlertsLogic.group(listOf(alert("z", "a", 9999)), 0).size)
    }

    @Test
    fun followAlertsGroupThoseWhoFollowedSinceTheLastVisit() {
        val followers = listOf("ana" to 300, "kim" to 200, "old" to 50)
        val g = AlertsLogic.followGroup(followers, seenAt = 100)!!
        assertEquals(AlertGroupKind.FOLLOW, g.kind)
        assertEquals(listOf("ana", "kim"), g.actors)
        assertNull(g.targetPostId) // tapping opens the profile
        assertTrue(g.unread)
        assertEquals("ana and 1 others followed you", AlertsLogic.sentence(g, "ana", t.copy(followed = "%1\$s followed you", followedOthers = "%1\$s and %2\$d others followed you")))
        assertEquals("ana followed you", AlertsLogic.sentence(AlertsLogic.followGroup(listOf("ana" to 300), 100)!!, "ana", t.copy(followed = "%1\$s followed you")))
    }

    @Test
    fun noNewFollowersMeansNoRow() {
        assertNull(AlertsLogic.followGroup(listOf("old" to 50), seenAt = 100))
        assertNull(AlertsLogic.followGroup(emptyList(), 0))
    }

    @Test
    fun theFollowRowSitsAmongTheOthersByTime() {
        val others = AlertsLogic.group(listOf(alert("r", "a", NostrKind.TEXT_NOTE, "p1", "x", at = 500), alert("l", "b", NostrKind.REACTION, "p1", at = 100)), 0)
        val merged = AlertsLogic.withFollows(others, AlertsLogic.followGroup(listOf("ana" to 300), 0))
        assertEquals(listOf(AlertGroupKind.REPLY, AlertGroupKind.FOLLOW, AlertGroupKind.LIKE), merged.map { it.kind })
    }

    @Test
    fun theFollowRowIsNotOnTheMentionsTab() {
        val merged = AlertsLogic.withFollows(emptyList(), AlertsLogic.followGroup(listOf("ana" to 300), 0))
        assertEquals(0, AlertsLogic.mentionsOnly(merged).size)
    }
}
