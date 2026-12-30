package app.kyrn.feed.media

import app.kyrn.net.RouteMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class YouTubeUrlParserAndPolicyTest {
    private val sampleId = "dQw4w9WgXcQ"

    @Test
    fun parsesSupportedYouTubeHostsAndPaths() {
        val watch = YouTubeUrlParser.parse("https://www.youtube.com/watch?v=$sampleId&t=42s")
        assertNotNull(watch)
        assertEquals(sampleId, watch!!.videoId)
        assertFalse(watch.isShort)
        assertEquals("https://www.youtube.com/watch?v=$sampleId", watch.canonicalWatchUrl)
        assertEquals("https://i.ytimg.com/vi/$sampleId/hqdefault.jpg", watch.thumbnailUrl)
        assertTrue(watch.embedUrl.startsWith("https://www.youtube-nocookie.com/embed/$sampleId?"))

        val mobile = YouTubeUrlParser.parse("https://m.youtube.com/watch?feature=share&v=$sampleId")
        assertNotNull(mobile)
        assertEquals(sampleId, mobile!!.videoId)
        assertFalse(mobile.isShort)

        val shortLink = YouTubeUrlParser.parse("https://youtu.be/$sampleId?si=abc123")
        assertNotNull(shortLink)
        assertEquals(sampleId, shortLink!!.videoId)
        assertFalse(shortLink.isShort)

        val shortLinkSlash = YouTubeUrlParser.parse("https://www.youtu.be/$sampleId/")
        assertNotNull(shortLinkSlash)
        assertEquals(sampleId, shortLinkSlash!!.videoId)

        val shorts = YouTubeUrlParser.parse("https://www.youtube.com/shorts/$sampleId")
        assertNotNull(shorts)
        assertEquals(sampleId, shorts!!.videoId)
        assertTrue(shorts.isShort)
        assertEquals("https://www.youtube.com/shorts/$sampleId", shorts.canonicalWatchUrl)

        val shortsSlash = YouTubeUrlParser.parse("https://youtube.com/shorts/$sampleId/")
        assertNotNull(shortsSlash)
        assertTrue(shortsSlash!!.isShort)

        val nocookie = YouTubeUrlParser.parse("https://www.youtube-nocookie.com/embed/$sampleId")
        assertNotNull(nocookie)
        assertEquals(sampleId, nocookie!!.videoId)
        assertFalse(nocookie.isShort)

        val embed = YouTubeUrlParser.parse("https://youtube.com/embed/$sampleId/")
        assertNotNull(embed)
        assertEquals(sampleId, embed!!.videoId)
        assertFalse(embed.isShort)

        val live = YouTubeUrlParser.parse("https://www.youtube.com/live/$sampleId?si=zJDjC9YGy8OKSUL3")
        assertNotNull(live)
        assertEquals(sampleId, live!!.videoId)
        assertFalse(live.isShort)
        assertEquals("https://www.youtube.com/watch?v=$sampleId", live.canonicalWatchUrl)

        val liveSlash = YouTubeUrlParser.parse("https://m.youtube.com/live/$sampleId/")
        assertNotNull(liveSlash)
        assertEquals(sampleId, liveSlash!!.videoId)
        assertFalse(liveSlash.isShort)
    }

    @Test
    fun rejectsLookalikesNonHttpsUserinfoPortsAndTraversal() {
        val bad = listOf(
            "http://www.youtube.com/watch?v=$sampleId",
            "javascript:alert(1)",
            "file:///sdcard/watch?v=$sampleId",
            "intent://www.youtube.com/watch?v=$sampleId",
            "https://youtube.com.evil.com/watch?v=$sampleId",
            "https://evil-youtu.be/$sampleId",
            "https://notyoutube.com/watch?v=$sampleId",
            "https://youtube.com@evil.com/watch?v=$sampleId",
            "https://www.youtube.com:8443/watch?v=$sampleId",
            "https://www.youtube.com:443/watch?v=$sampleId",
            "https://www.youtube.com/shorts/$sampleId/extra",
            "https://www.youtube.com/live/$sampleId/extra",
            "https://www.youtube.com/live/short",
            "https://youtu.be/$sampleId/extra",
            "https://www.youtube.com/shorts/../watch?v=$sampleId",
            "https://www.youtube.com/watch?v=short",
            "https://www.youtube.com/watch?v=toolong123456",
            "https://www.youtube.com/watch?v=$sampleId&v=abcdefghijk",
            "https://www.youtube.com/watch?v=$sampleId\r\nX-Injected: 1",
            "https://www.youtube.com/watch?v=${sampleId}\u202E",
            "https://www.youtube.com/watch?v=$sampleId&a=" + "x".repeat(2100)
        )
        for (url in bad) {
            assertNull("Expected reject for: $url", YouTubeUrlParser.parse(url))
        }
    }

    @Test
    fun noteMediaExtractorHandlesYouTubeAndDeduplicatesThumbnail() {
        val ytUrl = "https://youtu.be/$sampleId"
        val plain = NoteMediaExtractor.extract("Check this out $ytUrl cool")
        assertEquals("https://www.youtube.com/watch?v=$sampleId", plain.video?.url)
        assertNull(plain.video?.posterUrl)
        assertTrue(plain.pictures.isEmpty())
        assertEquals("Check this out cool", plain.text)

        val customThumb = "https://i.ytimg.com/vi/$sampleId/maxresdefault.jpg"
        val realPic = "https://example.org/photo.jpg"
        val withThumb = NoteMediaExtractor.extract("look $realPic $customThumb $ytUrl")
        assertEquals(listOf(NotePicture(realPic)), withThumb.pictures)
        assertEquals(customThumb, withThumb.video?.posterUrl)
        assertEquals("look", withThumb.text)

        assertFalse(YouTubeUrlParser.isYouTubeThumbnailUrl("https://i.ytimg.com/other/pixel.jpg"))
        assertTrue(YouTubeUrlParser.isYouTubeThumbnailUrl(customThumb))

        val directMp4 = "https://cdn.example.org/clip.mp4"
        val withMp4 = NoteMediaExtractor.extract("$directMp4 and $ytUrl")
        assertEquals(directMp4, withMp4.video?.url)
        assertTrue(withMp4.text.contains(ytUrl))
    }

    @Test
    fun videoThumbnailPolicyNeverExtractsYouTubeUrls() {
        val ytWatch = "https://www.youtube.com/watch?v=$sampleId"
        val ytThumb = "https://i.ytimg.com/vi/$sampleId/hqdefault.jpg"
        assertEquals(
            VideoThumbnailPlan.Skip,
            VideoThumbnailPolicy.choose(
                imetaThumbnailUrl = null,
                videoUrl = ytWatch,
                autoLoadPictures = true,
                dataSaverActive = false,
                torReady = true
            )
        )
        assertEquals(
            VideoThumbnailPlan.UseImeta(ytThumb),
            VideoThumbnailPolicy.choose(
                imetaThumbnailUrl = ytThumb,
                videoUrl = ytWatch,
                autoLoadPictures = true,
                dataSaverActive = false,
                torReady = true
            )
        )
    }

    @Test
    fun embedPolicyEnforcesTorBlockCspAndResourceAllowList() {
        assertFalse(YouTubeEmbedPolicy.shouldAllowWebView(RouteMode.TOR))
        assertFalse(YouTubeEmbedPolicy.shouldAllowWebView(RouteMode.DIRECT, RouteMode.TOR))
        assertFalse(YouTubeEmbedPolicy.shouldAllowWebView(RouteMode.TOR, RouteMode.DIRECT))
        assertTrue(YouTubeEmbedPolicy.shouldAllowWebView(RouteMode.DIRECT))
        assertTrue(YouTubeEmbedPolicy.shouldAllowWebView(RouteMode.DIRECT, RouteMode.DIRECT))

        val otherId = "ZzYyXx98765"
        assertTrue(YouTubeEmbedPolicy.isAllowedEmbedUrl("https://www.youtube-nocookie.com/embed/$sampleId?rel=0&playsinline=1", expectedVideoId = sampleId))
        assertFalse(YouTubeEmbedPolicy.isAllowedEmbedUrl("https://www.youtube-nocookie.com/embed/$otherId?rel=0&playsinline=1", expectedVideoId = sampleId))

        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://kyrn.app/", isForMainFrame = true))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://kyrn.app", isForMainFrame = true))
        assertTrue(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.youtube-nocookie.com/embed/$sampleId?rel=0&playsinline=1", isForMainFrame = true, expectedVideoId = sampleId))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.youtube-nocookie.com/embed/$otherId?rel=0&playsinline=1", isForMainFrame = true, expectedVideoId = sampleId))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.youtube-nocookie.com/watch?v=$sampleId", isForMainFrame = true))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://kyrn.app/other", isForMainFrame = true))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.youtube.com/", isForMainFrame = true))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("http://kyrn.app/", isForMainFrame = true))

        assertTrue(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.youtube-nocookie.com/embed/$sampleId", false))
        assertTrue(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.youtube.com/s/player/abc/base.js", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://youtube.com/watch?v=$sampleId", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.youtube.com/redirect?q=https://evil.com", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.youtube.com/attribution_link?u=x", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.youtube.com/ptracking?v=1", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.youtube.com/api/stats/watchtime", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.youtube.com/log_event", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.youtube.com/%72edirect?q=https://evil.com", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.youtube.com//redirect?q=https://evil.com", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.youtube.com/./redirect?q=https://evil.com", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.youtube.com/csi_204", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.youtube-nocookie.com/api/stats/qoe", false))
        assertTrue(YouTubeEmbedPolicy.isAllowedResourceUrl("https://i.ytimg.com/vi/$sampleId/hqdefault.jpg", false))
        assertTrue(YouTubeEmbedPolicy.isAllowedResourceUrl("https://rr3---sn-abc.googlevideo.com/videoplayback?expire=1", false))
        assertTrue(YouTubeEmbedPolicy.isAllowedResourceUrl("https://yt3.ggpht.com/avatar", false))
        assertTrue(YouTubeEmbedPolicy.isAllowedResourceUrl("https://jnn-pa.googleapis.com/$sampleId", false))
        assertTrue(YouTubeEmbedPolicy.isAllowedResourceUrl("https://apis.google.com/js/api.js", false))
        assertTrue(YouTubeEmbedPolicy.isAllowedResourceUrl("https://ssl.gstatic.com/accounts/static/x.js", false))
        assertTrue(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.google.com/js/th/abc.js", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.google.com/search?q=kyrn", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.google.com/url?q=https://evil.com", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.google.com/%6as/th/abc.js", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://www.google.com//js/th/abc.js", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("http://i.ytimg.com/vi/$sampleId/hqdefault.jpg", false))

        assertTrue(YouTubeEmbedPolicy.isAllowedHttpMethod("GET"))
        assertTrue(YouTubeEmbedPolicy.isAllowedHttpMethod("post"))
        assertTrue(YouTubeEmbedPolicy.isAllowedHttpMethod("OPTIONS"))
        assertTrue(YouTubeEmbedPolicy.isAllowedHttpMethod("HEAD"))
        assertFalse(YouTubeEmbedPolicy.isAllowedHttpMethod("PUT"))
        assertFalse(YouTubeEmbedPolicy.isAllowedHttpMethod("DELETE"))
        assertFalse(YouTubeEmbedPolicy.isAllowedHttpMethod("TRACE"))
        assertFalse(YouTubeEmbedPolicy.isAllowedHttpMethod(null))

        assertTrue(YouTubeEmbedPolicy.isAllowedSubframeNavigation("https://www.youtube-nocookie.com/embed/$sampleId?rel=0&playsinline=1"))
        assertTrue(YouTubeEmbedPolicy.isAllowedSubframeNavigation("https://www.youtube-nocookie.com/embed/$sampleId/"))
        assertFalse(YouTubeEmbedPolicy.isAllowedSubframeNavigation("https://www.youtube.com/watch?v=$sampleId"))
        assertFalse(YouTubeEmbedPolicy.isAllowedSubframeNavigation("https://www.youtube-nocookie.com/embed/$sampleId/extra"))
        assertFalse(YouTubeEmbedPolicy.isAllowedSubframeNavigation("https://www.youtube-nocookie.com/embed/short"))
        assertFalse(YouTubeEmbedPolicy.isAllowedSubframeNavigation("https://evil.com/embed/$sampleId"))
        assertFalse(YouTubeEmbedPolicy.isAllowedSubframeNavigation("intent://www.youtube.com/watch?v=$sampleId"))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://evil.com/tracker.js", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://youtube.com.evil.com/x", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("https://127.0.0.1/x", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("file:///etc/passwd", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("content://media/1", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("intent://evil", false))
        assertFalse(YouTubeEmbedPolicy.isAllowedResourceUrl("javascript:alert(1)", false))
    }

    @Test
    fun fixedSeedMalformedInputFuzzNeverCrashesOrAcceptsInvalidUrls() {
        val rng = Random(0x5954_1218L)
        val schemes = listOf("https://", "http://", "javascript:", "file://", "content://", "intent://", "ftp://", "")
        val hosts = listOf(
            "youtube.com", "www.youtube.com", "youtu.be", "youtube-nocookie.com",
            "youtube.com.evil.com", "evil-youtu.be", "youtube.com@evil.com", "127.0.0.1",
            "www.youtube.com:443", "googlevideo.com", "evil.com"
        )
        val gadgets = listOf(
            "\r\n", "\u0000", "\u202E", "\u200B", "\t", " ", "..", "%2e%2e", "%2f", "\\", "@", "#", "?"
        )
        val idRegex = Regex("^[A-Za-z0-9_-]{11}$")

        repeat(300) { i ->
            val raw = when (i % 4) {
                0 -> buildString {
                    append(schemes[rng.nextInt(schemes.size)])
                    append(hosts[rng.nextInt(hosts.size)])
                    append("/")
                    repeat(rng.nextInt(1, 20)) {
                        append(gadgets[rng.nextInt(gadgets.size)])
                        append(('a' + rng.nextInt(26)))
                    }
                }
                1 -> "https://www.youtube.com/watch?v=" + "A".repeat(rng.nextInt(0, 25)) + gadgets[rng.nextInt(gadgets.size)]
                2 -> "https://evil.test/" + "z".repeat(rng.nextInt(2500, 4500))
                else -> buildString {
                    repeat(rng.nextInt(0, 80)) {
                        val c = rng.nextInt(0, 0x2070)
                        append(c.toChar())
                    }
                }
            }

            val parsed = YouTubeUrlParser.parse(raw)
            if (parsed != null) {
                assertTrue("Accepted invalid ID: ${parsed.videoId}", idRegex.matches(parsed.videoId))
                assertTrue("Accepted non-https canonical URL", parsed.canonicalWatchUrl.startsWith("https://www.youtube.com/"))
                assertTrue("Accepted oversized URL", raw.length <= YouTubeUrlParser.MAX_URL_LENGTH)
                assertFalse("Accepted forbidden char", YouTubeUrlParser.hasForbiddenChars(raw))
            }

            val mainAllowed = YouTubeEmbedPolicy.isAllowedResourceUrl(raw, isForMainFrame = true)
            assertFalse("Fuzz input should never be allowed as main frame: $raw", mainAllowed)

            val subAllowed = YouTubeEmbedPolicy.isAllowedResourceUrl(raw, isForMainFrame = false)
            if (subAllowed) {
                assertTrue(raw.startsWith("https://", ignoreCase = true))
                assertFalse(YouTubeUrlParser.hasForbiddenChars(raw))
                assertTrue(raw.length <= 4096)
            }
        }
    }
}
