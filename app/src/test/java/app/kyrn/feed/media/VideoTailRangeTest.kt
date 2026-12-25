package app.kyrn.feed.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoTailRangeTest {
    private fun imetaTag(vararg fields: String) = listOf("imeta") + fields.toList()

    @Test
    fun parseContentRangeReadsFirstLastAndTotal() {
        assertEquals(ByteContentRange(0, 1023, 4096), VideoTailRange.parseContentRange("bytes 0-1023/4096"))
    }

    @Test
    fun parseContentRangeIsCaseInsensitiveAndAllowsSurroundingSpaces() {
        assertEquals(ByteContentRange(0, 0, 1), VideoTailRange.parseContentRange("Bytes 0-0/1"))
        assertEquals(ByteContentRange(0, 1023, 4096), VideoTailRange.parseContentRange("  bytes 0-1023/4096  "))
    }

    @Test
    fun parseContentRangeRejectsUnusableHeaders() {
        assertNull(VideoTailRange.parseContentRange(null))
        assertNull(VideoTailRange.parseContentRange(""))
        assertNull(VideoTailRange.parseContentRange("bytes */4096"))
        assertNull(VideoTailRange.parseContentRange("bytes 0-1023/*"))
        assertNull(VideoTailRange.parseContentRange("bytes 10-5/100"))
        assertNull(VideoTailRange.parseContentRange("bytes 0-100/100"))
        assertNull(VideoTailRange.parseContentRange("items 0-1/2"))
        assertNull(VideoTailRange.parseContentRange("bytes a-b/c"))
    }

    @Test
    fun tailRequestRangeAsksForTheLastBytesAfterThePrefix() {
        assertEquals(3584L..4095L, VideoTailRange.tailRequestRange(1024L, 4096L, 512L))
        assertEquals(1024L..1299L, VideoTailRange.tailRequestRange(1024L, 1300L, 512L))
        assertEquals(1024L..4095L, VideoTailRange.tailRequestRange(1024L, 4096L, 5000L))
    }

    @Test
    fun tailRequestRangeIsNullWhenNothingIsMissingOrTheTotalIsUnusable() {
        assertNull(VideoTailRange.tailRequestRange(1024L, null, 512L))
        assertNull(VideoTailRange.tailRequestRange(1024L, 1024L, 512L))
        assertNull(VideoTailRange.tailRequestRange(1024L, 1000L, 512L))
        assertNull(VideoTailRange.tailRequestRange(1024L, 4096L, 0L))
        assertNull(VideoTailRange.tailRequestRange(1024L, 4096L, -1L))
        assertNull(VideoTailRange.tailRequestRange(0L, 4096L, 512L))
        assertNull(VideoTailRange.tailRequestRange(-1L, 4096L, 512L))
        assertNull(VideoTailRange.tailRequestRange(1024L, VideoTailRange.MAX_TOTAL_BYTES + 1, 512L))
    }

    @Test
    fun tailRequestRangeAllowsAFileOfExactlyMaxTotalBytes() {
        val max = VideoTailRange.MAX_TOTAL_BYTES
        assertEquals((max - 512)..(max - 1), VideoTailRange.tailRequestRange(1024L, max, 512L))
    }

    @Test
    fun hlsPlaylistsAreDetectedByExtensionIgnoringCaseAndQuery() {
        assertTrue(VideoThumbnailPolicy.isHlsPlaylist("https://video.test/p/a.m3u8"))
        assertTrue(VideoThumbnailPolicy.isHlsPlaylist("https://video.test/p/A.M3U8"))
        assertTrue(VideoThumbnailPolicy.isHlsPlaylist("https://video.test/p/a.m3u8?x=1"))
        assertFalse(VideoThumbnailPolicy.isHlsPlaylist("https://video.test/p/a.mp4"))
    }

    @Test
    fun plainM3u8LinkInTheTextIsTheVideo() {
        val media = NoteMediaExtractor.extract("https://video.test/p/playlist.m3u8")
        assertEquals("https://video.test/p/playlist.m3u8", media.video?.url)
        assertTrue(media.pictures.isEmpty())
    }

    @Test
    fun imetaWithXMpegurlMimeIsAVideoNotAPicture() {
        val tags = listOf(imetaTag("url https://cdn.video.test/hls/one", "m application/x-mpegurl"))
        val media = NoteMediaExtractor.extract("clip", tags)
        assertEquals("https://cdn.video.test/hls/one", media.video?.url)
        assertTrue(media.pictures.isEmpty())
    }

    @Test
    fun imetaWithVndAppleMpegurlMimeAndNoExtensionIsAVideoNotAPicture() {
        val tags = listOf(imetaTag("url https://cdn.video.test/hls/two", "m application/vnd.apple.mpegurl"))
        val media = NoteMediaExtractor.extract("clip", tags)
        assertEquals("https://cdn.video.test/hls/two", media.video?.url)
        assertTrue(media.pictures.isEmpty())
    }
}
