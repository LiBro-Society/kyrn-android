package com.bitchat.android.shell

import com.bitchat.android.feed.FeedPost
import com.bitchat.android.ui.screens.compose.ComposeNote
import com.bitchat.android.ui.screens.profile.ProfileTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposeAndProfileLogicTest {
    private fun post(id: String, at: Int, reply: String? = null, text: String = "t") =
        FeedPost(id = id, pubkey = "p", createdAt = at, text = text, replyToId = reply)

    @Test
    fun composeNoteFollowsTheNetworkState() {
        assertEquals(ComposeNote.None, ComposeLogic.note(OfflinePill.HIDDEN))
        assertEquals(ComposeNote.NearbyPhone, ComposeLogic.note(OfflinePill.VIA_NEARBY))
        assertEquals(ComposeNote.Offline, ComposeLogic.note(OfflinePill.OFFLINE))
    }

    @Test
    fun postedToastFollowsTheNetworkState() {
        assertEquals(ComposeLogic.PostedToast.POSTED, ComposeLogic.postedToast(OfflinePill.HIDDEN))
        assertEquals(ComposeLogic.PostedToast.HANDED_NEARBY, ComposeLogic.postedToast(OfflinePill.VIA_NEARBY))
        assertEquals(ComposeLogic.PostedToast.SAVED_OFFLINE, ComposeLogic.postedToast(OfflinePill.OFFLINE))
    }

    @Test
    fun postNeedsWordsOrAPicture() {
        assertFalse(ComposeLogic.canPost("   ", 0))
        assertTrue(ComposeLogic.canPost("hi", 0))
        assertTrue(ComposeLogic.canPost("", 2))
    }

    @Test
    fun offlineRootTextPostWithNearbyOnAlsoPostsToBoard() {
        assertTrue(
            ComposeLogic.shouldAlsoPostToBoard(
                online = false,
                nearbyOn = true,
                hasPhotos = false,
                isReply = false,
                text = "Power out on 4th Ave",
                ownPublicKeyHex = null
            )
        )
        // Exact 512 UTF-8 byte boundary is allowed
        assertTrue(
            ComposeLogic.shouldAlsoPostToBoard(
                online = false,
                nearbyOn = true,
                hasPhotos = false,
                isReply = false,
                text = "a".repeat(512),
                ownPublicKeyHex = null
            )
        )
        // Online posting must stay unchanged (never mirrored to board)
        assertFalse(
            ComposeLogic.shouldAlsoPostToBoard(
                online = true,
                nearbyOn = true,
                hasPhotos = false,
                isReply = false,
                text = "Online note",
                ownPublicKeyHex = null
            )
        )
        // Nearby off, photos, replies, blank, or >512 UTF-8 bytes are not mirrored
        assertFalse(ComposeLogic.shouldAlsoPostToBoard(false, false, false, false, "hi", null))
        assertFalse(ComposeLogic.shouldAlsoPostToBoard(false, true, true, false, "hi", null))
        assertFalse(ComposeLogic.shouldAlsoPostToBoard(false, true, false, true, "hi", null))
        assertFalse(ComposeLogic.shouldAlsoPostToBoard(false, true, false, false, "   ", null))
        assertFalse(ComposeLogic.shouldAlsoPostToBoard(false, true, false, false, "a".repeat(513), null))
        assertTrue(ComposeLogic.shouldAlsoPostToBoard(false, true, false, false, "\u00E9".repeat(256), null))
        assertFalse(ComposeLogic.shouldAlsoPostToBoard(false, true, false, false, "\u00E9".repeat(257), null))
    }

    @Test
    fun secretKeysAreNeverMirroredToBoard() {
        val nip19Nsec = "nsec1vl029mgpspedva04g90vltkh6fvh240zqtv9k0t9af8935ke9laqsnlfe5"
        val nip19NsecHex = "67dea2ed018072d675f5415ecfaed7d2597555e202d85b3d65ea4e58d2d92ffa"
        val nip19NpubHex = "7e7e9c42a91bfef19fa929e5fda1b72e0ebc1a4c1141673e2794234d86addf4e"
        assertFalse(
            ComposeLogic.shouldAlsoPostToBoard(
                online = false,
                nearbyOn = true,
                hasPhotos = false,
                isReply = false,
                text = nip19Nsec,
                ownPublicKeyHex = nip19NpubHex
            )
        )
        assertFalse(
            ComposeLogic.shouldAlsoPostToBoard(
                online = false,
                nearbyOn = true,
                hasPhotos = false,
                isReply = false,
                text = nip19NsecHex,
                ownPublicKeyHex = nip19NpubHex
            )
        )
    }

    @Test
    fun profileTabsFilterPostsRepliesAndMedia() {
        val posts = listOf(post("a", 1), post("b", 3, reply = "root"), post("c", 2), post("d", 5, text = "pic"))
        val hasMedia = { p: FeedPost -> p.text == "pic" }
        assertEquals(listOf("d", "c", "a"), ProfileLogic.itemsFor(ProfileTab.Posts, posts, hasMedia).map { it.id })
        assertEquals(listOf("b"), ProfileLogic.itemsFor(ProfileTab.Replies, posts, hasMedia).map { it.id })
        assertEquals(listOf("d"), ProfileLogic.itemsFor(ProfileTab.Media, posts, hasMedia).map { it.id })
        assertEquals(3, ProfileLogic.postCount(posts))
    }
}
