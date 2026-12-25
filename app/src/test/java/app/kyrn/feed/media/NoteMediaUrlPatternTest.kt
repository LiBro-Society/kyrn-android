package app.kyrn.feed.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteMediaUrlPatternTest {
    @Test
    fun suffixOnLastPathPartMarksImage() {
        assertTrue(NoteMediaExtractor.isImageUrl("https://cdn.bsky.app/img/feed_fullsize/plain/did:plc:abc123/bafkreiabc@jpeg"))
        assertTrue(NoteMediaExtractor.isImageUrl("https://cdn.bsky.app/img/feed_fullsize/plain/did:plc:abc123/bafkreiabc@jpg"))
        assertTrue(NoteMediaExtractor.isImageUrl("https://cdn.bsky.app/img/feed_fullsize/plain/did:plc:abc123/bafkreiabc@png"))
        assertTrue(NoteMediaExtractor.isImageUrl("https://cdn.bsky.app/img/feed_fullsize/plain/did:plc:abc123/bafkreiabc@webp"))
        assertTrue(NoteMediaExtractor.isImageUrl("https://cdn.bsky.app/img/feed_fullsize/plain/did:plc:abc123/bafkreiabc@gif"))
        assertTrue(NoteMediaExtractor.isImageUrl("https://example.com/media/abc@png"))
    }

    @Test
    fun suffixMatchIsCaseInsensitive() {
        assertTrue(NoteMediaExtractor.isImageUrl("https://example.com/media/abc@JPEG"))
    }

    @Test
    fun extensionlessBlueskyFeedImagesAreImages() {
        assertTrue(NoteMediaExtractor.isImageUrl("https://cdn.bsky.app/img/feed_fullsize/plain/did:plc:abc/bafkreixyz"))
        assertTrue(NoteMediaExtractor.isImageUrl("https://cdn.bsky.app/img/feed_thumbnail/plain/did:plc:abc/bafkreixyz"))
    }

    @Test
    fun otherBlueskyCdnPathsAreNotImages() {
        assertFalse(NoteMediaExtractor.isImageUrl("https://cdn.bsky.app/img/avatar/plain/did:plc:abc/bafk"))
    }

    @Test
    fun feedPathOnAnotherHostIsNotAnImage() {
        assertFalse(NoteMediaExtractor.isImageUrl("https://evil.example/img/feed_fullsize/plain/x/y"))
    }

    @Test
    fun formatQueryNamingAnImageTypeMarksImage() {
        assertTrue(NoteMediaExtractor.isImageUrl("https://example.com/media/abc?format=jpg"))
        assertTrue(NoteMediaExtractor.isImageUrl("https://example.com/media/abc?format=jpeg"))
        assertTrue(NoteMediaExtractor.isImageUrl("https://example.com/media/abc?format=png"))
        assertTrue(NoteMediaExtractor.isImageUrl("https://example.com/media/abc?format=webp"))
        assertTrue(NoteMediaExtractor.isImageUrl("https://example.com/media/abc?format=gif"))
    }

    @Test
    fun formatQueryAmongOtherParamsMarksImage() {
        assertTrue(NoteMediaExtractor.isImageUrl("https://pbs.example.com/media/abc?name=large&format=png"))
        assertTrue(NoteMediaExtractor.isImageUrl("https://pbs.example.com/media/abc?format=png&name=large"))
    }

    @Test
    fun formatQueryKeyAndValueAreCaseInsensitive() {
        assertTrue(NoteMediaExtractor.isImageUrl("https://pbs.example.com/media/abc?FORMAT=PNG"))
    }

    @Test
    fun nonImageFormatsAndPagesAreNotImages() {
        assertFalse(NoteMediaExtractor.isImageUrl("https://example.com/media/abc?format=mp4"))
        assertFalse(NoteMediaExtractor.isImageUrl("https://example.com/media/abc?format=json"))
        assertFalse(NoteMediaExtractor.isImageUrl("https://example.com/media/abc?xformat=jpg"))
        assertFalse(NoteMediaExtractor.isImageUrl("https://example.com/post/123"))
    }

    @Test
    fun atSuffixWithVideoTypeIsNotAnImage() {
        assertFalse(NoteMediaExtractor.isImageUrl("https://example.com/clip@mp4"))
    }

    @Test
    fun classicExtensionsStillMarkImages() {
        assertTrue(NoteMediaExtractor.isImageUrl("https://example.com/a.jpg"))
        assertTrue(NoteMediaExtractor.isImageUrl("https://example.com/a.webp?x=1"))
    }

    @Test
    fun inlineJpegSuffixUrlBecomesPictureAndIsHiddenFromText() {
        val m = NoteMediaExtractor.extract("look https://cdn.bsky.app/img/feed_fullsize/plain/did:plc:abc/bafkreixyz@jpeg nice")
        assertEquals(1, m.pictures.size)
        assertEquals("https://cdn.bsky.app/img/feed_fullsize/plain/did:plc:abc/bafkreixyz@jpeg", m.pictures[0].url)
        assertEquals("look nice", m.text)
    }

    @Test
    fun imetaWithoutMimeUsesUrlFormatToFindPicture() {
        val tags = listOf(listOf("imeta", "url https://example.com/img?format=webp", "alt a cat"))
        val m = NoteMediaExtractor.extract("", tags)
        assertEquals(1, m.pictures.size)
        assertEquals("https://example.com/img?format=webp", m.pictures[0].url)
    }

    @Test
    fun plainHttpSuffixLinkStaysAsTextWithNoPicture() {
        val content = "see http://example.com/p/abc@jpeg"
        val m = NoteMediaExtractor.extract(content)
        assertTrue(m.pictures.isEmpty())
        assertEquals(content, m.text)
    }

    @Test
    fun trailingPeriodIsTrimmedFromSuffixUrl() {
        val m = NoteMediaExtractor.extract("see https://x.example/p/abc@jpeg.")
        assertEquals(1, m.pictures.size)
        assertEquals("https://x.example/p/abc@jpeg", m.pictures[0].url)
        assertFalse(m.text.contains("https"))
        assertTrue(m.text.endsWith("."))
    }
}
