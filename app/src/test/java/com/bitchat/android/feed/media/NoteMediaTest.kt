package com.bitchat.android.feed.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteMediaTest {
    private fun imeta(vararg fields: String) = listOf("imeta") + fields.toList()

    @Test
    fun plainTextHasNoMedia() {
        val m = NoteMediaExtractor.extract("Just words, and a link https://example.com/page")
        assertFalse(m.hasMedia)
        assertEquals("Just words, and a link https://example.com/page", m.text)
    }

    @Test
    fun pictureUrlsInTextAreFoundForTheFiveExtensions() {
        val text = "a https://x.org/1.jpg b https://x.org/2.JPEG c https://x.org/3.png d https://x.org/4.webp"
        val m = NoteMediaExtractor.extract(text)
        assertEquals(4, m.pictures.size)
        assertEquals("https://x.org/2.JPEG", m.pictures[1].url)
        val gif = NoteMediaExtractor.extract("https://x.org/a.gif")
        assertEquals(1, gif.pictures.size)
    }

    @Test
    fun shownUrlsAreHiddenFromTheText() {
        val m = NoteMediaExtractor.extract("Look at this https://x.org/cat.jpg isn't it great")
        assertEquals(1, m.pictures.size)
        assertEquals("Look at this isn't it great", m.text)
    }

    @Test
    fun aNoteWithOnlyAPictureLeavesNoText() {
        val m = NoteMediaExtractor.extract("https://x.org/cat.png")
        assertEquals("", m.text)
    }

    @Test
    fun atMostFourPicturesAndTheExtraUrlStaysInTheText() {
        val urls = (1..6).map { "https://x.org/$it.jpg" }
        val m = NoteMediaExtractor.extract(urls.joinToString(" "))
        assertEquals(4, m.pictures.size)
        assertEquals(urls.take(4), m.pictures.map { it.url })
        assertEquals("https://x.org/5.jpg https://x.org/6.jpg", m.text)
    }

    @Test
    fun imetaPicturesAreUsedEvenWithoutAnExtension() {
        val tags = listOf(imeta("url https://cdn.example/abc123", "m image/jpeg", "alt A red door"))
        val m = NoteMediaExtractor.extract("hello", tags)
        assertEquals(1, m.pictures.size)
        assertEquals("A red door", m.pictures[0].alt)
        assertEquals("hello", m.text)
    }

    @Test
    fun theSamePictureInImetaAndTextCountsOnceAndIsHidden() {
        val tags = listOf(imeta("url https://x.org/a.jpg", "m image/jpeg"))
        val m = NoteMediaExtractor.extract("pic https://x.org/a.jpg", tags)
        assertEquals(1, m.pictures.size)
        assertEquals("pic", m.text)
    }

    @Test
    fun trailingPunctuationIsNotPartOfTheUrl() {
        val m = NoteMediaExtractor.extract("(see https://x.org/a.jpg).")
        assertEquals("https://x.org/a.jpg", m.pictures.single().url)
        assertEquals("(see ).", m.text)
    }

    @Test
    fun queryStringsDoNotHideTheExtension() {
        val m = NoteMediaExtractor.extract("https://x.org/a.jpg?w=400")
        assertEquals(1, m.pictures.size)
    }

    @Test
    fun videoNeverBecomesAPictureAndKeepsItsDuration() {
        val tags = listOf(imeta("url https://x.org/v.mp4", "m video/mp4", "duration 10.4", "image https://x.org/v.jpg"))
        val m = NoteMediaExtractor.extract("river", tags)
        assertTrue(m.pictures.isEmpty())
        assertEquals("https://x.org/v.mp4", m.video?.url)
        assertEquals(10, m.video?.durationSeconds)
        assertEquals("https://x.org/v.jpg", m.video?.posterUrl)
    }

    @Test
    fun videoUrlInTextIsFoundAndHidden() {
        val m = NoteMediaExtractor.extract("watch https://x.org/v.webm now")
        assertEquals("https://x.org/v.webm", m.video?.url)
        assertNull(m.video?.durationSeconds)
        assertEquals("watch now", m.text)
    }

    @Test
    fun onlyTheFirstVideoCountsAndTheSecondUrlStays() {
        val m = NoteMediaExtractor.extract("https://x.org/a.mp4 https://x.org/b.mp4")
        assertEquals("https://x.org/a.mp4", m.video?.url)
        assertEquals("https://x.org/b.mp4", m.text)
    }

    @Test
    fun plainHttpLinksStayAsTextAndAreNeverLoaded() {
        val m = NoteMediaExtractor.extract("see http://x.org/a.jpg and http://x.org/v.mp4", listOf(imeta("url http://x.org/b.png", "m image/png")))
        assertFalse(m.hasMedia)
        assertEquals("see http://x.org/a.jpg and http://x.org/v.mp4", m.text)
    }

    @Test
    fun onlyHttpsLinksCount() {
        val tags = listOf(imeta("url file:///sdcard/a.jpg", "m image/jpeg"), imeta("url javascript:alert(1)", "m image/png"))
        val m = NoteMediaExtractor.extract("data:image/png;base64,AAAA ftp://x.org/a.jpg", tags)
        assertFalse(m.hasMedia)
    }
}
