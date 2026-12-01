package com.bitchat.android.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchLogicTest {
    private fun post(id: String, text: String, at: Int = 1) = FeedPost(id, "p", at, text)

    @Test
    fun hashQueryIsAHashtagSearch() {
        assertTrue(SearchLogic.isHashtagQuery("#power"))
        assertTrue(SearchLogic.isHashtagQuery("  #Power "))
        assertFalse(SearchLogic.isHashtagQuery("#"))
        assertFalse(SearchLogic.isHashtagQuery("power"))
        assertEquals("power", SearchLogic.hashtagOf(" #Power"))
    }

    @Test
    fun tagsAreFoundOnceAndLowerCased() {
        assertEquals(setOf("power", "nostr"), SearchLogic.tagsIn("Out #Power #nostr and #power again"))
        assertEquals(emptySet<String>(), SearchLogic.tagsIn("price is #1 or a#b"))
    }

    @Test
    fun topicsAreCountedNotInvented() {
        val posts = listOf(post("1", "#power #market"), post("2", "#power"), post("3", "#nostr #market #power"), post("4", "no tags"))
        assertEquals(listOf("#power", "#market", "#nostr"), SearchLogic.topTopics(posts))
        assertEquals(listOf("#power"), SearchLogic.topTopics(posts, limit = 1))
        assertEquals(emptyList<String>(), SearchLogic.topTopics(listOf(post("1", "plain"))))
    }

    @Test
    fun hashtagSearchMatchesWholeTagsOnly() {
        val posts = listOf(post("1", "all #power out", 5), post("2", "#powerful words", 9), post("3", "no", 1))
        assertEquals(listOf("1"), SearchLogic.matchPosts("#power", posts).map { it.id })
    }

    @Test
    fun textSearchFindsSubstringsNewestFirst() {
        val posts = listOf(post("a", "Market on Saturday", 1), post("b", "the MARKET moved", 9), post("c", "other", 5))
        assertEquals(listOf("b", "a"), SearchLogic.matchPosts("market", posts).map { it.id })
        assertEquals(emptyList<String>(), SearchLogic.matchPosts("  ", posts).map { it.id })
    }
}
