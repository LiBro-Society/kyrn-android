package com.bitchat.android.feed.media

import com.bitchat.android.net.TorMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
class VideoThumbnailsTest {
    private lateinit var tempDir: File
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("vthumb_test_").toFile()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.close() }
        runCatching { tempDir.deleteRecursively() }
    }

    // ---- Cache key

    @Test
    fun cacheKeyIsDeterministicTrimmedFilesystemSafeAndUniquePerUrl() {
        val urlA = "https://cdn.example.org/videos/clip.mp4"
        val urlAWithSpaces = "  $urlA  "
        val urlB = "https://cdn.example.org/videos/clip.mp4?v=2"
        val urlC = "https://cdn.example.org/videos/other.mp4"

        val keyA = VideoThumbnailCacheKey.forUrl(urlA)
        assertEquals(keyA, VideoThumbnailCacheKey.forUrl(urlAWithSpaces))
        assertNotEquals(keyA, VideoThumbnailCacheKey.forUrl(urlB))
        assertNotEquals(keyA, VideoThumbnailCacheKey.forUrl(urlC))
        assertEquals(64, keyA.length)
        assertTrue(keyA.all { it in '0'..'9' || it in 'a'..'f' })
    }

    // ---- Range fetch, extraction from local file, caching, and duration

    @Test
    fun fetchesRangePrefixExtractsLocallyAndCachesThumbnailAndDuration() = runBlocking {
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())
        val payload = "A".repeat(32 * 1024)
        server.enqueue(
            MockResponse.Builder()
                .code(206)
                .addHeader("Content-Range", "bytes 0-${payload.length - 1}/8000000")
                .body(payload)
                .build()
        )

        val extractCalls = AtomicInteger(0)
        var observedFileLength = -1L
        var observedFileExisted = false
        var observedMaxWidth = -1
        val fakeExtractor = object : VideoFrameExtractor {
            override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame {
                extractCalls.incrementAndGet()
                observedFileExisted = localVideoFile.exists()
                observedFileLength = localVideoFile.length()
                observedMaxWidth = maxWidthPx
                return ExtractedVideoFrame(jpegBytes = fakeJpeg, durationSeconds = 42)
            }
        }

        val loader = VideoThumbnailLoader(
            cacheDirProvider = { tempDir },
            httpClientProvider = { OkHttpClient() },
            frameExtractor = fakeExtractor,
            ioDispatcher = Dispatchers.IO,
            allowInsecureForTests = true
        )

        val videoUrl = server.url("/clip.mp4").toString()
        val first = loader.load(videoUrl)

        assertNotNull(first)
        assertEquals(42, first!!.durationSeconds)
        assertEquals("0:42", first.formattedDuration)
        assertTrue(first.uri.startsWith("file://"))
        assertTrue(first.file.exists())
        assertArrayEquals(fakeJpeg, first.file.readBytes())
        assertTrue(observedFileExisted)
        assertEquals(payload.length.toLong(), observedFileLength)
        assertEquals(PicturePolicy.MAX_VIDEO_THUMBNAIL_WIDTH, observedMaxWidth)

        // Exact Range header sent: 0..(1.5 MiB - 1)
        val req = server.takeRequest()
        assertEquals("bytes=0-${PicturePolicy.MAX_VIDEO_THUMBNAIL_BYTES - 1}", req.headers["Range"])
        assertEquals(1, server.requestCount)
        assertEquals(1, extractCalls.get())

        // Temporary .part files must be cleaned up after extraction.
        val thumbDir = File(tempDir, VideoThumbnailLoader.THUMB_DIR_NAME)
        val leftoverParts = thumbDir.listFiles { f: File -> f.name.contains(".part") }.orEmpty()
        assertTrue("Expected no leftover .part files", leftoverParts.isEmpty())

        // Memory peek works immediately without I/O.
        assertEquals(first.file, loader.peek(videoUrl)?.file)
        assertEquals(42, loader.peek(videoUrl)?.durationSeconds)

        // Second load hits memory cache without any network or extraction.
        val second = loader.load(videoUrl)
        assertEquals(first, second)
        assertEquals(1, server.requestCount)
        assertEquals(1, extractCalls.get())

        // Fresh loader instance (simulating app restart) hits disk cache and recovers duration.
        val afterRestart = VideoThumbnailLoader(
            cacheDirProvider = { tempDir },
            httpClientProvider = { OkHttpClient() },
            frameExtractor = fakeExtractor,
            ioDispatcher = Dispatchers.IO,
            allowInsecureForTests = true
        )
        val fromDisk = afterRestart.load(videoUrl)
        assertNotNull(fromDisk)
        assertEquals(first.file, fromDisk!!.file)
        assertEquals(42, fromDisk.durationSeconds)
        assertEquals(1, server.requestCount)
        assertEquals(1, extractCalls.get())
    }

    // ---- Hard byte cap even when server ignores Range

    @Test
    fun hardByteCapStopsAtOnePointFiveMegabytesWhenServerIgnoresRange() = runBlocking {
        val overCapBytes = (PicturePolicy.MAX_VIDEO_THUMBNAIL_BYTES + 512 * 1024L).toInt()
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Connection", "close")
                .body("X".repeat(overCapBytes))
                .build()
        )

        var extractedLength = -1L
        val fakeExtractor = object : VideoFrameExtractor {
            override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame {
                extractedLength = localVideoFile.length()
                return ExtractedVideoFrame(jpegBytes = byteArrayOf(1, 2, 3), durationSeconds = 9)
            }
        }

        val loader = VideoThumbnailLoader(
            cacheDirProvider = { tempDir },
            httpClientProvider = { OkHttpClient() },
            frameExtractor = fakeExtractor,
            ioDispatcher = Dispatchers.IO,
            allowInsecureForTests = true
        )

        val result = loader.load(server.url("/no-range.mp4").toString())
        assertNotNull(result)
        assertEquals(PicturePolicy.MAX_VIDEO_THUMBNAIL_BYTES, extractedLength)
        val req = server.takeRequest()
        assertEquals("bytes=0-${PicturePolicy.MAX_VIDEO_THUMBNAIL_BYTES - 1}", req.headers["Range"])
    }

    @Test
    fun hardByteCapStopsStreamingUnknownLengthNoRangeResponse() = runBlocking {
        val totalStreamSize = 10L * 1024 * 1024 // 10 MB infinite-like stream
        val bytesServedByServer = AtomicLong(0L)
        var capturedRangeHeader: String? = null

        val streamingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                capturedRangeHeader = chain.request().header("Range")
                val body = object : ResponseBody() {
                    override fun contentType(): MediaType? = null
                    override fun contentLength(): Long = -1L // unknown length, server ignored Range
                    override fun source(): BufferedSource {
                        val raw = object : Source {
                            private var remaining = totalStreamSize
                            override fun read(sink: Buffer, byteCount: Long): Long {
                                if (remaining <= 0L) return -1L
                                val n = minOf(remaining, byteCount, 8192L)
                                sink.write(ByteArray(n.toInt()) { 0x5A })
                                remaining -= n
                                bytesServedByServer.addAndGet(n)
                                return n
                            }

                            override fun timeout(): Timeout = Timeout.NONE
                            override fun close() = Unit
                        }
                        return raw.buffer()
                    }
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body)
                    .build()
            }
            .build()

        var extractedLength = -1L
        val fakeExtractor = object : VideoFrameExtractor {
            override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame {
                extractedLength = localVideoFile.length()
                return ExtractedVideoFrame(jpegBytes = byteArrayOf(7, 8, 9), durationSeconds = 15)
            }
        }

        val loader = VideoThumbnailLoader(
            cacheDirProvider = { tempDir },
            httpClientProvider = { streamingClient },
            frameExtractor = fakeExtractor,
            ioDispatcher = Dispatchers.IO
        )

        val result = loader.load("https://videos.example.org/stream.mp4")
        assertNotNull(result)
        assertEquals("bytes=0-${PicturePolicy.MAX_VIDEO_THUMBNAIL_BYTES - 1}", capturedRangeHeader)
        assertEquals(PicturePolicy.MAX_VIDEO_THUMBNAIL_BYTES, extractedLength)
        assertTrue(
            "Expected server read to stop near cap, got ${bytesServedByServer.get()}",
            bytesServedByServer.get() <= PicturePolicy.MAX_VIDEO_THUMBNAIL_BYTES + 32 * 1024L
        )
    }

    // ---- Quiet failure and memoization

    @Test
    fun failsQuietlyWhenNoFrameCanBeReadAndDoesNotRedownload() = runBlocking {
        server.enqueue(MockResponse.Builder().code(206).body("not-faststart").build())
        val extractCalls = AtomicInteger(0)
        val failingExtractor = object : VideoFrameExtractor {
            override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame? {
                extractCalls.incrementAndGet()
                return null
            }
        }

        val loader = VideoThumbnailLoader(
            cacheDirProvider = { tempDir },
            httpClientProvider = { OkHttpClient() },
            frameExtractor = failingExtractor,
            ioDispatcher = Dispatchers.IO,
            allowInsecureForTests = true
        )

        val url = server.url("/moov-at-end.mp4").toString()
        assertNull(loader.load(url))
        assertNull(loader.load(url)) // memoized failure: should not re-download 1.5 MB
        assertEquals(1, server.requestCount)
        assertEquals(1, extractCalls.get())

        val thumbDir = File(tempDir, VideoThumbnailLoader.THUMB_DIR_NAME)
        val files = thumbDir.listFiles().orEmpty()
        assertTrue("Expected no cached jpg or leftover part file", files.isEmpty())
    }

    // ---- Existing full cached video reuse

    @Test
    fun reusesAlreadyDownloadedFullVideoWithoutNetworkOrDeletingIt() = runBlocking {
        val url = "https://cdn.example.org/already-played.mp4"
        val key = VideoThumbnailCacheKey.forUrl(url)
        val fullVideo = File(File(tempDir, "videos").apply { mkdirs() }, "$key.mp4")
        fullVideo.writeBytes(ByteArray(2048) { 1 })

        var usedSourceFile: File? = null
        val fakeExtractor = object : VideoFrameExtractor {
            override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame {
                usedSourceFile = localVideoFile
                return ExtractedVideoFrame(jpegBytes = byteArrayOf(4, 5, 6), durationSeconds = 75)
            }
        }

        val loader = VideoThumbnailLoader(
            cacheDirProvider = { tempDir },
            httpClientProvider = { error("Should not hit network when full video is cached") },
            frameExtractor = fakeExtractor,
            ioDispatcher = Dispatchers.IO
        )

        val thumb = loader.load(url)
        assertNotNull(thumb)
        assertEquals(fullVideo, usedSourceFile)
        assertTrue("Must not delete cached full video", fullVideo.exists())
        assertEquals("1:15", thumb!!.formattedDuration)
    }

    // ---- Scaling & duration helpers

    @Test
    fun targetThumbnailSizeCapsWidthAt640AndNeverUpscales() {
        assertEquals(640 to 360, targetThumbnailSize(1920, 1080))
        assertEquals(640 to 1138, targetThumbnailSize(1080, 1920))
        assertEquals(640 to 640, targetThumbnailSize(640, 640))
        assertEquals(320 to 240, targetThumbnailSize(320, 240))
    }

    @Test
    fun durationConversionAndFormattingWork() {
        assertNull(durationMsToSeconds(0L))
        assertNull(durationMsToSeconds(-100L))
        assertEquals(1, durationMsToSeconds(400L))
        assertEquals(42, durationMsToSeconds(42_300L))
        assertEquals(43, durationMsToSeconds(42_800L))
        assertEquals("0:42", formatVideoDuration(42))
        assertEquals("1:02:03", formatVideoDuration(3723))
        assertNull(formatVideoDuration(null))
        assertNull(formatVideoDuration(-1))
    }

    @Test
    fun rejectsNonHttpsUrlInProductionMode() = runBlocking {
        val loader = VideoThumbnailLoader(
            cacheDirProvider = { tempDir },
            httpClientProvider = { error("Should not call network for http:// URL") },
            frameExtractor = object : VideoFrameExtractor {
                override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame {
                    error("Should not extract http:// URL")
                }
            },
            ioDispatcher = Dispatchers.IO,
            allowInsecureForTests = false
        )
        assertNull(loader.load("http://insecure.example.org/video.mp4"))
        assertNull(loader.load("file:///sdcard/video.mp4"))
        assertNull(loader.peek("http://insecure.example.org/video.mp4"))
    }

    // ---- Policy: imeta vs extraction

    @Test
    fun imetaThumbnailWinsOverVideoExtractionAndDoesNoNetworkOrExtractionWork() = runBlocking {
        val posterUrl = "https://cdn.example.org/poster.jpg"
        val videoUrl = server.url("/clip.mp4").toString()

        assertEquals(
            VideoThumbnailPlan.UseImeta(posterUrl),
            VideoThumbnailPolicy.choose(
                imetaThumbnailUrl = posterUrl,
                videoUrl = videoUrl,
                autoLoadPictures = true,
                allowInsecureForTests = true
            )
        )
        assertEquals(
            VideoThumbnailPlan.Extract(videoUrl),
            VideoThumbnailPolicy.choose(
                imetaThumbnailUrl = null,
                videoUrl = videoUrl,
                autoLoadPictures = true,
                allowInsecureForTests = true
            )
        )

        val extractCalls = AtomicInteger(0)
        val loader = VideoThumbnailLoader(
            cacheDirProvider = { tempDir },
            httpClientProvider = { OkHttpClient() },
            frameExtractor = object : VideoFrameExtractor {
                override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame {
                    extractCalls.incrementAndGet()
                    return ExtractedVideoFrame(byteArrayOf(1), 10)
                }
            },
            ioDispatcher = Dispatchers.IO,
            allowInsecureForTests = true
        )

        val resolved = loader.resolve(
            imetaThumbnailUrl = posterUrl,
            videoUrl = videoUrl,
            autoLoadPictures = true
        )
        assertEquals(ResolvedVideoThumbnail.Imeta(posterUrl), resolved)
        assertEquals(0, server.requestCount)
        assertEquals(0, extractCalls.get())
    }

    // ---- Policy: Load pictures off, Data Saver, Tor readiness

    @Test
    fun doesNoWorkWhenLoadPicturesIsOff() = runBlocking {
        val videoUrl = server.url("/clip.mp4").toString()
        assertEquals(
            VideoThumbnailPlan.Skip,
            VideoThumbnailPolicy.choose(
                imetaThumbnailUrl = null,
                videoUrl = videoUrl,
                autoLoadPictures = false,
                allowInsecureForTests = true
            )
        )

        val extractCalls = AtomicInteger(0)
        val loader = VideoThumbnailLoader(
            cacheDirProvider = { tempDir },
            httpClientProvider = { OkHttpClient() },
            frameExtractor = object : VideoFrameExtractor {
                override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame {
                    extractCalls.incrementAndGet()
                    return ExtractedVideoFrame(byteArrayOf(1), 10)
                }
            },
            ioDispatcher = Dispatchers.IO,
            allowInsecureForTests = true
        )

        val resolved = loader.resolve(
            imetaThumbnailUrl = null,
            videoUrl = videoUrl,
            autoLoadPictures = false
        )
        assertEquals(ResolvedVideoThumbnail.None, resolved)
        assertEquals(0, server.requestCount)
        assertEquals(0, extractCalls.get())
    }

    @Test
    fun doesNoWorkWhenDataSaverIsActive() = runBlocking {
        val videoUrl = server.url("/clip.mp4").toString()
        assertEquals(
            VideoThumbnailPlan.Skip,
            VideoThumbnailPolicy.choose(
                imetaThumbnailUrl = null,
                videoUrl = videoUrl,
                autoLoadPictures = true,
                dataSaverActive = true,
                torReady = true,
                allowInsecureForTests = true
            )
        )

        val extractCalls = AtomicInteger(0)
        val loader = VideoThumbnailLoader(
            cacheDirProvider = { tempDir },
            httpClientProvider = { OkHttpClient() },
            frameExtractor = object : VideoFrameExtractor {
                override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame {
                    extractCalls.incrementAndGet()
                    return ExtractedVideoFrame(byteArrayOf(1), 10)
                }
            },
            ioDispatcher = Dispatchers.IO,
            allowInsecureForTests = true
        )

        val resolved = loader.resolve(
            imetaThumbnailUrl = null,
            videoUrl = videoUrl,
            autoLoadPictures = true,
            dataSaverActive = true,
            torReady = true
        )
        assertEquals(ResolvedVideoThumbnail.None, resolved)
        assertEquals(0, server.requestCount)
        assertEquals(0, extractCalls.get())
    }

    @Test
    fun respectsTorReadinessBeforeExtracting() = runBlocking {
        assertTrue(VideoThumbnails.isTorRouteReady(TorMode.OFF, socksActive = false, proxyEnabled = false))
        assertFalse(VideoThumbnails.isTorRouteReady(TorMode.ON, socksActive = true, proxyEnabled = false))
        assertFalse(VideoThumbnails.isTorRouteReady(TorMode.ON, socksActive = false, proxyEnabled = false))
        assertFalse(VideoThumbnails.isTorRouteReady(TorMode.OFF, socksActive = true, proxyEnabled = false))
        assertTrue(VideoThumbnails.isTorRouteReady(TorMode.ON, socksActive = true, proxyEnabled = true))

        val videoUrl = server.url("/tor-clip.mp4").toString()
        val extractCalls = AtomicInteger(0)
        val loader = VideoThumbnailLoader(
            cacheDirProvider = { tempDir },
            httpClientProvider = { OkHttpClient() },
            frameExtractor = object : VideoFrameExtractor {
                override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame {
                    extractCalls.incrementAndGet()
                    return ExtractedVideoFrame(byteArrayOf(1), 10)
                }
            },
            ioDispatcher = Dispatchers.IO,
            allowInsecureForTests = true
        )

        val blocked = loader.resolve(
            imetaThumbnailUrl = null,
            videoUrl = videoUrl,
            autoLoadPictures = true,
            dataSaverActive = false,
            torReady = false
        )
        assertEquals(ResolvedVideoThumbnail.None, blocked)
        assertEquals(0, server.requestCount)
        assertEquals(0, extractCalls.get())
    }

    // ---- Concurrency cap (max 2 jobs at a time) and lazy cancellation

    @Test
    fun capsConcurrentExtractionJobsAtTwo() = runBlocking {
        val jobCount = 6
        repeat(jobCount) {
            server.enqueue(MockResponse.Builder().code(206).body("video-bytes-$it").build())
        }

        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val twoConcurrent = CountDownLatch(1)

        val slowExtractor = object : VideoFrameExtractor {
            override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame {
                val current = active.incrementAndGet()
                peak.accumulateAndGet(current) { a, b -> if (a >= b) a else b }
                if (current == 2) twoConcurrent.countDown()
                twoConcurrent.await(2, TimeUnit.SECONDS)
                Thread.sleep(40)
                active.decrementAndGet()
                return ExtractedVideoFrame(jpegBytes = byteArrayOf(1, 2, 3), durationSeconds = 12)
            }
        }

        val loader = VideoThumbnailLoader(
            cacheDirProvider = { tempDir },
            httpClientProvider = { OkHttpClient() },
            frameExtractor = slowExtractor,
            maxConcurrentJobs = PicturePolicy.MAX_CONCURRENT_THUMBNAIL_JOBS,
            ioDispatcher = Dispatchers.IO,
            allowInsecureForTests = true
        )

        val results = (0 until jobCount).map { i ->
            async(Dispatchers.IO) {
                loader.load(server.url("/v$i.mp4").toString())
            }
        }.awaitAll()

        assertTrue(results.all { it != null })
        assertEquals(2, peak.get())
        assertEquals(jobCount, server.requestCount)
    }

    @Test
    fun cancellingQueuedJobBeforeItStartsAvoidsNetworkAndExtraction() = runBlocking {
        server.enqueue(MockResponse.Builder().code(206).body("v0").build())
        server.enqueue(MockResponse.Builder().code(206).body("v1").build())

        val twoEntered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val extractCalls = AtomicInteger(0)

        val blockingExtractor = object : VideoFrameExtractor {
            override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame {
                extractCalls.incrementAndGet()
                twoEntered.countDown()
                release.await(3, TimeUnit.SECONDS)
                return ExtractedVideoFrame(jpegBytes = byteArrayOf(9, 8, 7), durationSeconds = 5)
            }
        }

        val loader = VideoThumbnailLoader(
            cacheDirProvider = { tempDir },
            httpClientProvider = { OkHttpClient() },
            frameExtractor = blockingExtractor,
            maxConcurrentJobs = 2,
            ioDispatcher = Dispatchers.IO,
            allowInsecureForTests = true
        )

        val first = launch(Dispatchers.IO) { loader.load(server.url("/first.mp4").toString()) }
        val second = launch(Dispatchers.IO) { loader.load(server.url("/second.mp4").toString()) }
        assertTrue("Expected first two jobs to occupy both permits", twoEntered.await(3, TimeUnit.SECONDS))

        val queued = launch(Dispatchers.IO) { loader.load(server.url("/scrolled-away.mp4").toString()) }
        delay(50)
        queued.cancelAndJoin()

        release.countDown()
        first.join()
        second.join()

        assertEquals(2, server.requestCount)
        assertEquals(2, extractCalls.get())
    }
}
