package com.bitchat.android.feed.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoPostQueueLogicTest {
    private val parentKey = "b".repeat(64)

    private fun queued(
        reply: String? = null,
        pubkey: String? = null,
        root: String? = null
    ) = PendingPhotoPost(
        id = "q1", text = "hi", replyToId = reply, files = emptyList(), createdAtMs = 1L,
        replyToPubkey = pubkey, rootId = root
    )

    @Test
    fun aTopLevelPostHasNoReply() {
        assertTrue(PhotoPostLogic.replyOf(queued()) is PhotoPostLogic.ReplyOf.None)
    }

    @Test
    fun aStoredReplyKeepsEverythingTheTagsNeed() {
        val r = PhotoPostLogic.replyOf(queued(reply = "parent", pubkey = parentKey, root = "root")) as PhotoPostLogic.ReplyOf.Reply
        assertEquals(PhotoPostLogic.ReplyRef("parent", parentKey, "root"), r.ref)
        assertEquals(
            listOf(listOf("e", "root", "", "root"), listOf("e", "parent", "", "reply"), listOf("p", parentKey)),
            PhotoPostLogic.replyTags(r.ref)
        )
    }

    @Test
    fun aDirectReplyToTheRootHasOneETag() {
        val r = PhotoPostLogic.replyOf(queued(reply = "root", pubkey = parentKey)) as PhotoPostLogic.ReplyOf.Reply
        assertEquals("root", r.ref.rootId)
        assertEquals(listOf(listOf("e", "root", "", "root"), listOf("p", parentKey)), PhotoPostLogic.replyTags(r.ref))
    }

    @Test
    fun aReplyMissingItsParentAuthorMustWaitAndNeverBecomesTopLevel() {
        val r = PhotoPostLogic.replyOf(queued(reply = "parent"))
        assertTrue(r is PhotoPostLogic.ReplyOf.ReplyIncomplete)
        assertEquals("parent", (r as PhotoPostLogic.ReplyOf.ReplyIncomplete).parentId)
    }

    @Test
    fun theParentStubCarriesIdAuthorAndRoot() {
        val stub = PhotoPostLogic.parentStub(PhotoPostLogic.ReplyRef("parent", parentKey, "root"))
        assertEquals("parent", stub.id)
        assertEquals(parentKey, stub.pubkey)
        assertEquals("root", stub.rootId)
        assertNull(PhotoPostLogic.parentStub(PhotoPostLogic.ReplyRef("root", parentKey, "root")).rootId)
    }

    @Test
    fun retryBackoffIs30sThen2minThen10minThenEvery30min() {
        assertEquals(30_000L, PhotoRetry.delayMs(0))
        assertEquals(120_000L, PhotoRetry.delayMs(1))
        assertEquals(600_000L, PhotoRetry.delayMs(2))
        assertEquals(1_800_000L, PhotoRetry.delayMs(3))
        assertEquals(1_800_000L, PhotoRetry.delayMs(50))
    }
}
