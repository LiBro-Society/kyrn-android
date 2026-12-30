package app.kyrn.feed.media

import app.kyrn.shell.DmMessage
import app.kyrn.shell.DmRoute
import app.kyrn.shell.InboxLogic
import app.kyrn.shell.MediaPickerLogic
import app.kyrn.shell.MergedConversation
import app.kyrn.shell.buildChatBubbleItem
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random

class VideoAttachmentAndMalformedInputTest {
    @Test
    fun videoPrepPolicyEnforcesSchemeMimeSizeAndDurationBoundsFailClosed() {
        assertTrue(VideoPrepPolicy.isAllowedInputScheme("content"))
        assertTrue(VideoPrepPolicy.isAllowedInputScheme("CONTENT"))
        assertFalse(VideoPrepPolicy.isAllowedInputScheme("file"))
        assertFalse(VideoPrepPolicy.isAllowedInputScheme("https"))
        assertFalse(VideoPrepPolicy.isAllowedInputScheme(null))

        assertTrue(VideoPrepPolicy.isAllowedMime("video/mp4"))
        assertTrue(VideoPrepPolicy.isAllowedMime("video/quicktime"))
        assertTrue(VideoPrepPolicy.isAllowedMime("video/webm; codecs=vp9"))
        assertFalse(VideoPrepPolicy.isAllowedMime("image/jpeg"))
        assertFalse(VideoPrepPolicy.isAllowedMime("text/html"))
        assertFalse(VideoPrepPolicy.isAllowedMime(null))

        assertNull(VideoPrepPolicy.validateInput(1024L, 15_000L, 1280, 720))
        assertNull(VideoPrepPolicy.validateInput(VideoPrepPolicy.MAX_INPUT_BYTES, 180_000L, 1920, 1080))
        assertNotNull(VideoPrepPolicy.validateInput(null, 5_000L, 640, 480))
        assertNotNull(VideoPrepPolicy.validateInput(1024L, null, 640, 480))
        assertNotNull(VideoPrepPolicy.validateInput(1024L, 5_000L, null, 480))
        assertNotNull(VideoPrepPolicy.validateInput(1024L, 5_000L, 640, null))
        assertNotNull(VideoPrepPolicy.validateInput(0L, 5_000L, 640, 480))
        assertNotNull(VideoPrepPolicy.validateInput(-1L, 5_000L, 640, 480))
        assertNotNull(VideoPrepPolicy.validateInput(VideoPrepPolicy.MAX_INPUT_BYTES + 1L, 5_000L, 640, 480))
        assertNotNull(VideoPrepPolicy.validateInput(1024L, 0L, 640, 480))
        assertNotNull(VideoPrepPolicy.validateInput(1024L, -100L, 640, 480))
        assertNotNull(VideoPrepPolicy.validateInput(1024L, 181_000L, 640, 480))
        assertNotNull(VideoPrepPolicy.validateInput(1024L, 5_000L, 0, 720))
        assertNotNull(VideoPrepPolicy.validateInput(1024L, 5_000L, 640, -10))
    }

    @Test
    fun canFastRemuxOnlyForSmall720pSingleTrackH264AacOrSilentClips() {
        assertTrue(VideoPrepPolicy.canFastRemux(3_000_000L, 1280, 720, "video/avc", "audio/mp4a-latm"))
        assertTrue(VideoPrepPolicy.canFastRemux(5_000_000L, 720, 1280, "video/avc", null))
        assertTrue(VideoPrepPolicy.canFastRemux(VideoPrepPolicy.FAST_REMUX_MAX_BYTES, 640, 360, "video/avc", "audio/mp4a-latm"))

        assertFalse(VideoPrepPolicy.canFastRemux(VideoPrepPolicy.FAST_REMUX_MAX_BYTES + 1L, 1280, 720, "video/avc", "audio/mp4a-latm"))
        assertFalse(VideoPrepPolicy.canFastRemux(3_000_000L, 1920, 1080, "video/avc", "audio/mp4a-latm"))
        assertFalse(VideoPrepPolicy.canFastRemux(3_000_000L, 2560, 720, "video/avc", "audio/mp4a-latm"))
        assertFalse(VideoPrepPolicy.canFastRemux(3_000_000L, 1280, 720, "video/avc", "audio/mp4a-latm", videoTrackCount = 2, audioTrackCount = 1))
        assertFalse(VideoPrepPolicy.canFastRemux(3_000_000L, 1280, 720, "video/avc", "audio/mp4a-latm", videoTrackCount = 1, audioTrackCount = 2))
        assertFalse(VideoPrepPolicy.canFastRemux(3_000_000L, 1280, 720, "video/avc", "audio/mp4a-latm", otherTrackCount = 1))
        assertFalse(VideoPrepPolicy.canFastRemux(3_000_000L, 1280, 720, "video/hevc", "audio/mp4a-latm"))
        assertFalse(VideoPrepPolicy.canFastRemux(3_000_000L, 1280, 720, "video/avc", "audio/opus"))
        assertFalse(VideoPrepPolicy.canFastRemux(null, 1280, 720, "video/avc", "audio/mp4a-latm"))
    }

    @Test
    fun targetShortSideNeverUpscalesClampsLongEdgeAndFits25MbBudget() {
        assertEquals(720, VideoPrepPolicy.targetShortSide(3840, 2160))
        assertEquals(720, VideoPrepPolicy.targetShortSide(1080, 1920))
        assertEquals(540, VideoPrepPolicy.targetShortSide(3840, 1080))
        assertEquals(540, VideoPrepPolicy.targetShortSide(2560, 720))
        assertNull(VideoPrepPolicy.targetShortSide(1280, 720))
        assertNull(VideoPrepPolicy.targetShortSide(480, 640))

        for (sec in listOf(1, 5, 15, 30, 60, 120, 180)) {
            val videoBps = VideoPrepPolicy.targetVideoBitrateBps(sec)
            assertTrue("Bitrate below floor for ${sec}s", videoBps >= VideoPrepPolicy.MIN_VIDEO_BITRATE_BPS)
            assertTrue("Bitrate above default for ${sec}s", videoBps <= VideoPrepPolicy.DEFAULT_VIDEO_BITRATE_BPS)
            val estTotalBytes = ((videoBps.toLong() + 128_000L) * sec.toLong()) / 8L
            assertTrue(
                "Estimated size $estTotalBytes exceeds 25 MB cap for ${sec}s",
                estTotalBytes <= VideoPrepPolicy.MAX_OUTPUT_BYTES
            )
        }
    }

    @Test
    fun buildVideoImetaTagEmitsCanonicalFieldsAndRejectsUnsafePosterUrls() {
        val sha = "ab".repeat(32)
        val tag = VideoPrepPolicy.buildVideoImetaTag(
            url = "https://blossom.nostr.build/$sha.mp4",
            mime = "video/mp4",
            sha256 = sha,
            sizeBytes = 4_200_000L,
            durationSeconds = 18,
            width = 720,
            height = 1280,
            posterUrl = "https://blossom.nostr.build/poster.jpg"
        )
        assertEquals(
            listOf(
                "imeta",
                "url https://blossom.nostr.build/$sha.mp4",
                "m video/mp4",
                "x $sha",
                "size 4200000",
                "dim 720x1280",
                "duration 18",
                "image https://blossom.nostr.build/poster.jpg"
            ),
            tag
        )

        val unsafe = VideoPrepPolicy.buildVideoImetaTag(
            url = "https://blossom.nostr.build/$sha.mp4",
            mime = "video/mp4",
            sha256 = sha,
            posterUrl = "http://127.0.0.1/evil.jpg"
        )
        assertFalse(unsafe.any { it.startsWith("image ") })
    }

    @Test
    fun noteMediaExtractorParsesVideoImetaAndRejectsCraftedTags() {
        val sha = "ef".repeat(32)
        val url = "https://blossom.nostr.build/$sha.mp4"
        val poster = "https://blossom.nostr.build/poster.jpg"
        val validTag = VideoPrepPolicy.buildVideoImetaTag(
            url = url,
            mime = "video/mp4",
            sha256 = sha,
            sizeBytes = 1_500_000L,
            durationSeconds = 42,
            width = 720,
            height = 1280,
            posterUrl = poster
        )
        val extracted = NoteMediaExtractor.extract("Hello world\n$url", listOf(validTag))
        assertEquals(url, extracted.video?.url)
        assertEquals(poster, extracted.video?.posterUrl)
        assertEquals(42, extracted.video?.durationSeconds)
        assertTrue(extracted.pictures.isEmpty())

        val crafted = NoteMediaExtractor.extract(
            "check",
            listOf(
                listOf("imeta", "url http://127.0.0.1/bad.mp4", "m video/mp4", "duration NaN", "image javascript:alert(1)"),
                listOf("imeta", "url $url", "m video/mp4", "image http://192.168.1.1/p.jpg", "duration -999999999999")
            )
        )
        assertEquals(url, crafted.video?.url)
        assertNull(crafted.video?.posterUrl)
        assertNull(crafted.video?.durationSeconds)
    }

    @Test
    fun fixedSeedMalformedVideoPolicyInputsNeverThrowAndFailClosed() {
        val rng = Random(0x5649_4445_4F31L)
        val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789.:/-_;?@#\r\n\t \u202E"
        repeat(250) {
            val s = buildString {
                repeat(rng.nextInt(100)) { append(alphabet[rng.nextInt(alphabet.length)]) }
            }
            VideoPrepPolicy.isAllowedInputScheme(s)
            VideoPrepPolicy.isAllowedMime(s)
            VideoPrepPolicy.isVideoMime(s)
            VideoPrepPolicy.validateInput(
                sizeBytes = rng.nextLong(),
                durationMs = rng.nextLong(),
                width = rng.nextInt(5000) - 500,
                height = rng.nextInt(5000) - 500
            )
            VideoPrepPolicy.canFastRemux(
                sizeBytes = rng.nextLong(),
                width = rng.nextInt(5000) - 500,
                height = rng.nextInt(5000) - 500,
                videoTrackMime = s,
                audioTrackMime = s,
                videoTrackCount = rng.nextInt(4),
                audioTrackCount = rng.nextInt(4)
            )
            val tag = VideoPrepPolicy.buildVideoImetaTag(
                url = "https://blossom.nostr.build/clip.mp4",
                mime = "video/mp4",
                sha256 = "cd".repeat(32),
                posterUrl = s
            )
            tag.firstOrNull { it.startsWith("image ") }?.let { img ->
                val poster = img.removePrefix("image ")
                assertTrue(poster.startsWith("https://"))
                assertTrue(poster.none { it.isWhitespace() || Character.isISOControl(it) })
            }
        }
    }

    @Test
    fun streamingSha256MatchesByteArraySha256() {
        val tmp = File.createTempFile("kyrn_vid_test_", ".mp4")
        try {
            val payload = ByteArray(128 * 1024) { (it * 31).toByte() }
            tmp.writeBytes(payload)
            assertEquals(ExifStripper.sha256Hex(payload), ExifStripper.sha256Hex(tmp))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun pendingPhotoPostGsonBackwardCompatibleAndVideoRoundTrips() {
        val gson = Gson()
        val legacyJson = """{"id":"old1","text":"hi","replyToId":null,"files":[],"createdAtMs":10}"""
        val legacy = gson.fromJson(legacyJson, PendingPhotoPost::class.java)
        assertNull(legacy.video)
        assertFalse(legacy.hasVideo)

        val videoPost = PendingPhotoPost(
            id = "v1",
            text = "clip",
            replyToId = "parent1",
            files = emptyList(),
            createdAtMs = 20L,
            replyToPubkey = "b".repeat(64),
            rootId = "root1",
            authorPubkey = "a".repeat(64),
            video = PendingPhotoPost.VideoEntry(
                name = "video.mp4",
                mime = "video/mp4",
                sha256 = "ef".repeat(32),
                sizeBytes = 1_234_567L,
                durationSeconds = 12,
                width = 720,
                height = 1280,
                posterName = "poster.jpg",
                posterMime = "image/jpeg",
                posterSha256 = "12".repeat(32)
            )
        )
        val restored = gson.fromJson(gson.toJson(videoPost), PendingPhotoPost::class.java)
        assertTrue(restored.hasVideo)
        assertEquals(12, restored.video?.durationSeconds)
        assertEquals("poster.jpg", restored.video?.posterName)
        assertEquals(720, restored.video?.width)
        assertEquals(1280, restored.video?.height)
    }

    @Test
    fun dmBubbleAndInboxPreviewHandleVideoAndGateStrangerRequests() {
        val videoUrl = "https://blossom.nostr.build/demo_clip.mp4"
        val msg = DmMessage("m1", 100L, fromMe = false, text = videoUrl, route = DmRoute.NOSTR)
        val conv = MergedConversation("acct:${"a".repeat(64)}", "a".repeat(64), null, emptySet(), listOf(msg))

        assertEquals("Video", InboxLogic.preview(conv, photoLabel = "Photo", videoLabel = "Video"))
        val captioned = msg.copy(text = "Check this out\n$videoUrl")
        assertEquals(
            "Check this out",
            InboxLogic.preview(conv.copy(messages = listOf(captioned)), photoLabel = "Photo", videoLabel = "Video")
        )

        val acceptedBubble = buildChatBubbleItem(
            m = msg,
            isRequest = false,
            photoLabel = "Photo",
            isAllowedLocalImage = { false },
            status = null
        )
        assertEquals("", acceptedBubble.text)
        assertEquals(videoUrl, acceptedBubble.video?.videoUrl)

        val requestBubble = buildChatBubbleItem(
            m = msg,
            isRequest = true,
            photoLabel = "Photo",
            isAllowedLocalImage = { false },
            status = null
        )
        assertNull(requestBubble.video)
        assertTrue(requestBubble.pictures.isEmpty())
    }

    @Test
    fun mediaPickerPercentFormattingAndMimeExtensions() {
        assertEquals("Preparing video…", MediaPickerLogic.formatPercentLabel("Preparing video…", null))
        assertEquals("Preparing video…", MediaPickerLogic.formatPercentLabel("Preparing video…", 0))
        assertEquals("Preparing video… 62%", MediaPickerLogic.formatPercentLabel("Preparing video…", 62))
        assertEquals("Uploading video…", MediaPickerLogic.formatPercentLabel("Uploading video…", 100))

        assertEquals(".mp4", BlossomUploader.extensionForMime("video/mp4"))
        assertEquals(".mov", BlossomUploader.extensionForMime("video/quicktime"))
        assertEquals(".webm", BlossomUploader.extensionForMime("video/webm"))
        assertEquals(".jpg", BlossomUploader.extensionForMime("image/jpeg"))
    }
}
