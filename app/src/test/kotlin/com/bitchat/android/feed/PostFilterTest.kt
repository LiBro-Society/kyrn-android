package com.bitchat.android.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.Random

class PostFilterTest {
    private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { Random(42).nextBytes(it) }

    @Test fun hidesLongBase64Blob() {
        assertFalse(PostFilter.isReadable(Base64.getEncoder().encodeToString(randomBytes(300))))
        assertFalse(PostFilter.isReadable(Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(200))))
    }

    @Test fun hidesLongHexBlob() {
        val hex = randomBytes(120).joinToString("") { "%02x".format(it) }
        assertFalse(PostFilter.isReadable(hex))
    }

    @Test fun hidesBlobHiddenInsideNormalWords() {
        val blob = Base64.getEncoder().encodeToString(randomBytes(150))
        assertFalse(PostFilter.isReadable("look at this $blob thanks"))
    }

    @Test fun hidesBlobBrokenIntoVeryLongLinesWithoutSpaces() {
        val blob = Base64.getEncoder().encodeToString(randomBytes(400)).replace("=", "")
        assertFalse(PostFilter.isReadable(blob))
    }

    @Test fun showsNormalPostsShortAndLong() {
        assertTrue(PostFilter.isReadable("gm"))
        assertTrue(PostFilter.isReadable("Just had a great coffee, anyone going to the meetup tomorrow? #coffee"))
        assertTrue(PostFilter.isReadable(("This is an ordinary longer post with many separate words. ").repeat(20)))
    }

    @Test fun showsLongLinks() {
        val url = "https://example.com/" + "a1B2c3".repeat(40)
        assertTrue(PostFilter.isReadable("read this $url"))
        assertTrue(PostFilter.isReadable(url))
        assertTrue(PostFilter.isReadable("nostr:" + "q".repeat(150)))
    }

    @Test fun showsLightningInvoice() {
        assertTrue(PostFilter.isReadable("pay me lnbc" + "1pj9k2".repeat(30)))
    }

    @Test fun showsLanguagesWithoutSpaces() {
        assertTrue(PostFilter.isReadable("今日は天気がいいので散歩に行きました。".repeat(15)))
        assertTrue(PostFilter.isReadable("今天天气很好，我们一起去公园散步吧。".repeat(15)))
        assertTrue(PostFilter.isReadable("วันนี้อากาศดีมากเราไปเดินเล่นกันที่สวนสาธารณะ".repeat(10)))
        assertTrue(PostFilter.isReadable("Привет, как дела? ".repeat(30)))
    }

    @Test fun showsLongTextWithHashtagsAndEmoji() {
        assertTrue(PostFilter.isReadable("Great day 😀 #bitcoin #nostr #kaspa ".repeat(10)))
    }

    @Test fun emptyIsNotShown() {
        assertFalse(PostFilter.isReadable("   "))
    }

    @Test fun hidesRawJsonObjectsAndArrays() {
        assertFalse(PostFilter.isReadable("""{"type":"ping","v":1}"""))
        assertFalse(PostFilter.isReadable("""[{"id":1}]"""))
        assertTrue(PostFilter.isReadable("[gm] have a great day [gn]"))
    }

    @Test fun capsPostsPerAuthorKeepingNewest() {
        val posts = (1..6).map { FeedPost("id$it", if (it % 2 == 0) "a" else "b", 100 - it, "t") }
        val capped = PostFilter.capPerAuthor(posts, 2)
        assertEquals(listOf("id1", "id2", "id3", "id4"), capped.map { it.id })
    }

    @Test fun hidesDottedMachineTokensAndBotSelftestsWhileKeepingImageUrls() {
        assertFalse(
            PostFilter.isReadable(
                "sp_4c43ef89ac684f00112233445566.11.MSRC2BPAWKIM77889900AABBCCDD.drift.gits.net"
            )
        )
        assertFalse(PostFilter.isReadable("relay-ops selftest f158e6a95a9a"))
        assertTrue(PostFilter.isReadable("https://nostr.media/example/photo.jpg"))
        assertTrue(PostFilter.isReadable("Coffee time! Check out https://nostr.media/abc.jpg"))
    }
}
