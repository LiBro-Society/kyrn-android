package app.kyrn.ui.screens.post

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PostLinksTest {
    private fun urls(text: String) = PostLinks.find(text).map { it.url }

    @Test
    fun plainLinksAndTrailingPunctuation() {
        assertEquals(listOf("https://example.com/a?b=1"), urls("see https://example.com/a?b=1."))
        assertEquals(listOf("http://a.example", "https://b.example/x"), urls("http://a.example, https://b.example/x!"))
        assertEquals(listOf("https://x.example/p"), urls("(https://x.example/p)"))
        assertEquals(emptyList<String>(), urls("no links here, ftp://x.example, javascript:alert(1)"))
        assertEquals(emptyList<String>(), urls("https://... and http://"))
    }

    @Test
    fun rangesMatchTheText() {
        val text = "a https://one.example b https://two.example/c."
        for (link in PostLinks.find(text)) assertEquals(link.url, text.substring(link.start, link.end))
    }

    @Test
    fun javascriptPrefixYieldsOnlyTheHttpsPart() {
        val links = urls("javascript:alert(1)//https://x.example")
        assertEquals(listOf("https://x.example"), links)
        assertEquals("https", PostLinks.openable(links.single())!!.scheme)
    }

    @Test
    fun linkEndsAtBidiAndFormatCharacters() {
        val format = listOf(0x200E, 0x200F, 0x061C, 0x202A, 0x202B, 0x202C, 0x202D, 0x202E, 0x2066, 0x2067, 0x2068, 0x2069, 0x200B, 0x200D, 0xFEFF)
        for (cp in format) {
            val text = "https://good.example" + String(Character.toChars(cp)) + "evil.example/x"
            assertEquals("U+%04X".format(cp), listOf("https://good.example"), urls(text))
        }
        assertEquals(listOf("https://bank.example"), urls("https://bank.example\u202Elpmaxe.live//:sptth"))
    }

    @Test
    fun openableTable() {
        assertNotNull(PostLinks.openable("https://example.com"))
        assertNotNull(PostLinks.openable("http://example.com/a"))
        assertNotNull(PostLinks.openable("HTTPS://Example.com"))
        assertNull(PostLinks.openable("https://"))
        assertNull(PostLinks.openable("https:///path"))
        assertNull(PostLinks.openable("javascript:alert(1)//https://x"))
        assertNull(PostLinks.openable("intent://scan/#Intent;scheme=zxing;end"))
        assertNull(PostLinks.openable("content://app.provider/x"))
        assertNull(PostLinks.openable("file:///data/data/x"))
        assertNull(PostLinks.openable("bitchat://verify?x=1"))
        assertNull(PostLinks.openable(""))
    }

    @Test
    fun browserIntentIsViewAndBrowsable() {
        val intent = PostLinks.browserIntent("https://example.com/a")!!
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertEquals("https://example.com/a", intent.data.toString())
        assertNull(intent.component)
        assertNull(PostLinks.browserIntent("javascript:alert(1)"))
    }

    @Test
    fun malformedInputFixedSeed() {
        val random = Random(0x5EED_1C)
        val pieces = listOf(
            "https://", "http://", "HTTPS://", "javascript:", "intent://", "content://", "file://", "//", ":", "@",
            "example.com", "a", "/", "?", "#", ".", ",", ")", "]", "\"", "'", "<", ">", " ", "\n", "\t",
            "\u200E", "\u200F", "\u061C", "\u202A", "\u202E", "\u2066", "\u2069", "\u200B", "\uFEFF", "\u00A0",
            "%00", "%2F", "..", "127.0.0.1", "[::1]", "xn--", "\uD83D\uDE00", "\u0000", "\\",
        )
        repeat(5_000) {
            val text = buildString { repeat(random.nextInt(1, 14)) { append(pieces[random.nextInt(pieces.size)]) } }
            for (link in PostLinks.find(text)) {
                assertEquals(link.url, text.substring(link.start, link.end))
                assertTrue(link.url, link.url.startsWith("http://") || link.url.startsWith("https://"))
                assertTrue(link.url, link.url.none { Character.getType(it) == Character.FORMAT.toInt() || it in " \t\n\r\u000B\u000C" })
                val uri = PostLinks.openable(link.url)
                if (uri != null) {
                    assertTrue(uri.scheme == "http" || uri.scheme == "https")
                    assertTrue(!uri.host.isNullOrEmpty())
                }
            }
        }
    }
}
