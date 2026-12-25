package app.kyrn.feed.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class VideoThumbnailTailTest {
    private lateinit var tempDir: File
    private lateinit var server: MockWebServer

    private val video = ByteArray(4096) { (it % 251).toByte() }

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("vthumb_tail_test_").toFile()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.close() }
        runCatching { tempDir.deleteRecursively() }
    }

    private fun reply(code: Int, contentRange: String?, body: ByteArray): MockResponse {
        var builder = MockResponse.Builder().code(code)
        if (contentRange != null) builder = builder.addHeader("Content-Range", contentRange)
        return builder.body(Buffer().write(body)).build()
    }

    private fun loader(first: VideoFrameExtractor, tail: VideoFrameExtractor) = VideoThumbnailLoader(
        cacheDirProvider = { tempDir },
        httpClientProvider = { OkHttpClient() },
        frameExtractor = first,
        tailFrameExtractor = tail,
        maxFetchBytes = 1024L,
        maxTailBytes = 512L,
        ioDispatcher = Dispatchers.IO,
        allowInsecureForTests = true
    )

    private class FailingExtractor : VideoFrameExtractor {
        val calls = AtomicInteger(0)

        override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame? {
            calls.incrementAndGet()
            return null
        }
    }

    private class RecordingExtractor(private val succeed: Boolean) : VideoFrameExtractor {
        val calls = AtomicInteger(0)
        var seenLength = -1L
        var seenBytes = ByteArray(0)

        override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame? {
            calls.incrementAndGet()
            seenLength = localVideoFile.length()
            seenBytes = localVideoFile.readBytes()
            return if (succeed) ExtractedVideoFrame(jpegBytes = byteArrayOf(1, 2, 3), durationSeconds = 42) else null
        }
    }

    @Test
    fun tailSuccessFetchesTheEndAndExtractsFromTheWholeFile() {
        server.enqueue(reply(206, "bytes 0-1023/4096", video.copyOfRange(0, 1024)))
        server.enqueue(reply(206, "bytes 3584-4095/4096", video.copyOfRange(3584, 4096)))
        val tail = RecordingExtractor(succeed = true)
        val loader = loader(FailingExtractor(), tail)

        val thumb = runBlocking { loader.load(server.url("/clip.mp4").toString()) }

        assertNotNull(thumb)
        assertEquals(42, thumb!!.durationSeconds)
        assertEquals(2, server.requestCount)
        assertEquals("bytes=0-1023", server.takeRequest().headers["Range"])
        assertEquals("bytes=3584-4095", server.takeRequest().headers["Range"])
        assertEquals(1, tail.calls.get())
        assertEquals(4096L, tail.seenLength)
        assertArrayEquals(video.copyOfRange(0, 1024), tail.seenBytes.copyOfRange(0, 1024))
        assertArrayEquals(ByteArray(2560), tail.seenBytes.copyOfRange(1024, 3584))
        assertArrayEquals(video.copyOfRange(3584, 4096), tail.seenBytes.copyOfRange(3584, 4096))
    }

    @Test
    fun tailStartsRightAfterThePrefixWhenTheFileIsShorterThanPrefixPlusTail() {
        val short = ByteArray(1300) { (it % 251).toByte() }
        server.enqueue(reply(206, "bytes 0-1023/1300", short.copyOfRange(0, 1024)))
        server.enqueue(reply(206, "bytes 1024-1299/1300", short.copyOfRange(1024, 1300)))
        val tail = RecordingExtractor(succeed = true)
        val loader = loader(FailingExtractor(), tail)

        val thumb = runBlocking { loader.load(server.url("/short.mp4").toString()) }

        assertNotNull(thumb)
        assertEquals("bytes=0-1023", server.takeRequest().headers["Range"])
        assertEquals("bytes=1024-1299", server.takeRequest().headers["Range"])
        assertEquals(1300L, tail.seenLength)
        assertArrayEquals(short.copyOfRange(1024, 1300), tail.seenBytes.copyOfRange(1024, 1300))
    }

    @Test
    fun transientTailFailureReturnsNullAndTheNextLoadTriesTheNetworkAgain() {
        val url = server.url("/flaky.mp4").toString()
        server.enqueue(reply(206, "bytes 0-1023/4096", video.copyOfRange(0, 1024)))
        server.enqueue(MockResponse.Builder().code(503).build())
        val tail = RecordingExtractor(succeed = true)
        val loader = loader(FailingExtractor(), tail)

        assertNull(runBlocking { loader.load(url) })
        assertEquals(2, server.requestCount)
        assertEquals(0, tail.calls.get())

        server.enqueue(reply(206, "bytes 0-1023/4096", video.copyOfRange(0, 1024)))
        server.enqueue(reply(206, "bytes 3584-4095/4096", video.copyOfRange(3584, 4096)))
        assertNotNull(runBlocking { loader.load(url) })
        assertEquals(4, server.requestCount)
        assertEquals(1, tail.calls.get())
    }

    @Test
    fun tailIgnoredByServerIsAPermanentFailureWithNoRetry() {
        val url = server.url("/no-range-support.mp4").toString()
        server.enqueue(reply(206, "bytes 0-1023/4096", video.copyOfRange(0, 1024)))
        server.enqueue(reply(200, null, video))
        val tail = RecordingExtractor(succeed = true)
        val loader = loader(FailingExtractor(), tail)

        assertNull(runBlocking { loader.load(url) })
        assertEquals(2, server.requestCount)
        assertNull(runBlocking { loader.load(url) })
        assertEquals(2, server.requestCount)
        assertEquals(0, tail.calls.get())
    }

    @Test
    fun tailWithADifferentRangeIsAPermanentFailureWithNoRetry() {
        val url = server.url("/wrong-range.mp4").toString()
        server.enqueue(reply(206, "bytes 0-1023/4096", video.copyOfRange(0, 1024)))
        server.enqueue(reply(206, "bytes 0-511/4096", video.copyOfRange(0, 512)))
        val tail = RecordingExtractor(succeed = true)
        val loader = loader(FailingExtractor(), tail)

        assertNull(runBlocking { loader.load(url) })
        assertEquals(2, server.requestCount)
        assertNull(runBlocking { loader.load(url) })
        assertEquals(2, server.requestCount)
        assertEquals(0, tail.calls.get())
    }

    @Test
    fun extractionStillFailingAfterAGoodTailIsAFailedMarkWithNoRetry() {
        val url = server.url("/no-frame.mp4").toString()
        server.enqueue(reply(206, "bytes 0-1023/4096", video.copyOfRange(0, 1024)))
        server.enqueue(reply(206, "bytes 3584-4095/4096", video.copyOfRange(3584, 4096)))
        val tail = RecordingExtractor(succeed = false)
        val loader = loader(FailingExtractor(), tail)

        assertNull(runBlocking { loader.load(url) })
        assertEquals(2, server.requestCount)
        assertEquals(1, tail.calls.get())
        assertNull(runBlocking { loader.load(url) })
        assertEquals(2, server.requestCount)
        assertEquals(1, tail.calls.get())
    }

    @Test
    fun prefixWithoutContentRangeMeansNoTailRequest() {
        server.enqueue(reply(200, null, video.copyOfRange(0, 1024)))
        val tail = RecordingExtractor(succeed = true)
        val loader = loader(FailingExtractor(), tail)

        assertNull(runBlocking { loader.load(server.url("/no-total.mp4").toString()) })
        assertEquals(1, server.requestCount)
        assertEquals(0, tail.calls.get())
    }

    @Test
    fun hlsPlaylistIsNotFetchedAtAll() {
        val first = FailingExtractor()
        val tail = RecordingExtractor(succeed = true)
        val loader = loader(first, tail)

        assertNull(runBlocking { loader.load(server.url("/v.m3u8").toString()) })
        assertEquals(0, server.requestCount)
        assertEquals(0, first.calls.get())
        assertEquals(0, tail.calls.get())
    }
}
