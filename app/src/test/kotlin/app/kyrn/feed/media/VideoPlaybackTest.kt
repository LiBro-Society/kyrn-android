package app.kyrn.feed.media

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import app.kyrn.net.HttpClientProvider
import kotlin.io.readText
import kotlin.io.walkTopDown
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
@RunWith(RobolectricTestRunner::class)
class VideoPlaybackTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.close() }
        runCatching { HttpClientProvider.reset() }
    }

    @Test
    fun `networkDataSourceFactory reads the body through the given call factory`() {
        server.enqueue(MockResponse.Builder().code(200).body("hello").build())
        val url = server.url("/v.mp4").toString()

        val callCount = AtomicInteger(0)
        val recordedRequests = mutableListOf<Request>()
        val plainClient = OkHttpClient()
        val recorder = object : Call.Factory {
            override fun newCall(request: Request): Call {
                callCount.incrementAndGet()
                recordedRequests.add(request)
                return plainClient.newCall(request)
            }
        }

        val dataSource = VideoPlayback.networkDataSourceFactory(recorder).createDataSource()
        dataSource.open(DataSpec(Uri.parse(url)))
        val body = ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        while (true) {
            val read = dataSource.read(buffer, 0, buffer.size)
            if (read == C.RESULT_END_OF_INPUT) break
            body.write(buffer, 0, read)
        }
        dataSource.close()

        assertEquals("hello", body.toString(Charsets.UTF_8.name()))
        assertEquals(1, callCount.get())
        assertEquals(url, recordedRequests.single().url.toString())

        val userAgent = server.takeRequest().headers["User-Agent"].orEmpty()
        assertFalse("Video requests must not send Kyrn User-Agent", userAgent.contains("kyrn", ignoreCase = true))
        assertFalse("Video requests must not send bitchat User-Agent", userAgent.contains("bitchat", ignoreCase = true))
    }

    @Test
    fun `networkDataSourceFactory is an OkHttpDataSource factory`() {
        assertTrue(VideoPlayback.networkDataSourceFactory() is OkHttpDataSource.Factory)
    }

    @Test
    fun `main sources never use DefaultHttpDataSource and VideoPlayback uses OkHttpDataSource`() {
        val mainRoot = File("src/main").takeIf { it.isDirectory } ?: File("app/src/main")
        assertTrue("Main source folder not found: ${mainRoot.path}", mainRoot.isDirectory)

        val sourceFiles = mainRoot.walkTopDown()
            .filter { it.isFile && it.extension in setOf("kt", "java", "xml") }
            .toList()
        assertTrue("Expected main source files under ${mainRoot.path}", sourceFiles.isNotEmpty())

        sourceFiles.forEach { file ->
            assertFalse(
                "DefaultHttpDataSource found in ${file.path}",
                file.readText().contains("DefaultHttpDataSource")
            )
        }

        val videoPlaybackFile = sourceFiles.first { it.name == "VideoPlayback.kt" }
        assertTrue(
            "VideoPlayback.kt must use OkHttpDataSource",
            videoPlaybackFile.readText().contains("OkHttpDataSource")
        )
    }

    @Test
    fun `mediaItem marks HLS playlists and leaves other links without a mime type`() {
        val playlistUrl = "https://x.test/a/playlist.m3u8"
        val fileUrl = "https://x.test/a.mp4"

        val playlist = VideoPlayback.mediaItem(playlistUrl)
        assertEquals(MimeTypes.APPLICATION_M3U8, playlist.localConfiguration!!.mimeType)
        assertEquals(playlistUrl, playlist.localConfiguration!!.uri.toString())

        val file = VideoPlayback.mediaItem(fileUrl)
        assertNull(file.localConfiguration!!.mimeType)
        assertEquals(fileUrl, file.localConfiguration!!.uri.toString())
    }

    @Test
    fun `shouldHoldPlayer is true only when on screen, in foreground and network ready`() {
        assertTrue(VideoPlayerRules.shouldHoldPlayer(onScreen = true, appInForeground = true, networkReady = true))
        assertFalse(VideoPlayerRules.shouldHoldPlayer(onScreen = false, appInForeground = true, networkReady = true))
        assertFalse(VideoPlayerRules.shouldHoldPlayer(onScreen = true, appInForeground = false, networkReady = true))
        assertFalse(VideoPlayerRules.shouldHoldPlayer(onScreen = true, appInForeground = true, networkReady = false))
        assertFalse(VideoPlayerRules.shouldHoldPlayer(onScreen = false, appInForeground = false, networkReady = true))
        assertFalse(VideoPlayerRules.shouldHoldPlayer(onScreen = false, appInForeground = true, networkReady = false))
        assertFalse(VideoPlayerRules.shouldHoldPlayer(onScreen = true, appInForeground = false, networkReady = false))
        assertFalse(VideoPlayerRules.shouldHoldPlayer(onScreen = false, appInForeground = false, networkReady = false))
    }

    @Test
    fun `afterRelease keeps the position and mute and resumes only when playing in foreground with network`() {
        val state = VideoSessionState(positionMs = 0L, playWhenReady = false, muted = true)

        val playing = VideoPlayerRules.afterRelease(
            state, positionMs = 12_345L, wasPlaying = true, appInForeground = true, networkReady = true
        )
        assertEquals(12_345L, playing.positionMs)
        assertTrue(playing.muted)
        assertTrue(playing.playWhenReady)

        val backgrounded = VideoPlayerRules.afterRelease(
            state, positionMs = 500L, wasPlaying = true, appInForeground = false, networkReady = true
        )
        assertFalse(backgrounded.playWhenReady)

        val routeLost = VideoPlayerRules.afterRelease(
            state, positionMs = 500L, wasPlaying = true, appInForeground = true, networkReady = false
        )
        assertFalse(routeLost.playWhenReady)

        val paused = VideoPlayerRules.afterRelease(
            state, positionMs = 500L, wasPlaying = false, appInForeground = true, networkReady = true
        )
        assertFalse(paused.playWhenReady)

        val negative = VideoPlayerRules.afterRelease(
            state, positionMs = -5L, wasPlaying = false, appInForeground = true, networkReady = true
        )
        assertEquals(0L, negative.positionMs)
        assertTrue(negative.muted)
    }

    @Test
    fun `volume is 0 when muted and 1 otherwise`() {
        assertEquals(0f, VideoPlayerRules.volume(VideoSessionState(muted = true)), 0f)
        assertEquals(1f, VideoPlayerRules.volume(VideoSessionState(muted = false)), 0f)
    }

    @Test
    fun `progress is 0 for unknown length, a fraction when known, and clamped to 0 through 1`() {
        assertEquals(0f, VideoPlayerRules.progress(positionMs = 50L, durationMs = 0L), 0f)
        assertEquals(0f, VideoPlayerRules.progress(positionMs = 50L, durationMs = -1L), 0f)
        assertEquals(0.5f, VideoPlayerRules.progress(positionMs = 50L, durationMs = 100L), 1e-6f)
        assertEquals(1f, VideoPlayerRules.progress(positionMs = 150L, durationMs = 100L), 0f)
        assertEquals(0f, VideoPlayerRules.progress(positionMs = -20L, durationMs = 100L), 0f)
    }

    @Test
    fun `seekTarget is 0 for unknown length and maps and clamps the fraction`() {
        assertEquals(0L, VideoPlayerRules.seekTarget(fraction = 0.5f, durationMs = 0L))
        assertEquals(100_000L, VideoPlayerRules.seekTarget(fraction = 0.5f, durationMs = 200_000L))
        assertEquals(0L, VideoPlayerRules.seekTarget(fraction = -1f, durationMs = 200_000L))
        assertEquals(200_000L, VideoPlayerRules.seekTarget(fraction = 2f, durationMs = 200_000L))
    }

    @Test
    fun `formatTime gives m_ss, or h_mm_ss from one hour, and 0_00 for negative`() {
        assertEquals("0:00", VideoPlayerRules.formatTime(0L))
        assertEquals("0:05", VideoPlayerRules.formatTime(5_000L))
        assertEquals("1:05", VideoPlayerRules.formatTime(65_000L))
        assertEquals("10:00", VideoPlayerRules.formatTime(600_000L))
        assertEquals("1:00:00", VideoPlayerRules.formatTime(3_600_000L))
        assertEquals("1:02:05", VideoPlayerRules.formatTime(3_725_000L))
        assertEquals("0:00", VideoPlayerRules.formatTime(-1_000L))
    }

    @Test
    fun `VideoSessionState defaults to position 0, playing on tap, not muted`() {
        val state = VideoSessionState()
        assertEquals(0L, state.positionMs)
        assertTrue(state.playWhenReady)
        assertFalse(state.muted)
    }

    @Test
    fun `shouldKeepScreenOn is true only while actively playing or buffering without error`() {
        assertTrue(VideoPlayerRules.shouldKeepScreenOn(playWhenReady = true, playbackState = Player.STATE_READY, failed = false))
        assertTrue(VideoPlayerRules.shouldKeepScreenOn(playWhenReady = true, playbackState = Player.STATE_BUFFERING, failed = false))
        assertFalse(VideoPlayerRules.shouldKeepScreenOn(playWhenReady = false, playbackState = Player.STATE_READY, failed = false))
        assertFalse(VideoPlayerRules.shouldKeepScreenOn(playWhenReady = true, playbackState = Player.STATE_ENDED, failed = false))
        assertFalse(VideoPlayerRules.shouldKeepScreenOn(playWhenReady = true, playbackState = Player.STATE_IDLE, failed = false))
        assertFalse(VideoPlayerRules.shouldKeepScreenOn(playWhenReady = true, playbackState = Player.STATE_READY, failed = true))
    }

    @Test
    fun `isPlayingUi is false at STATE_ENDED so replay takes one tap`() {
        assertTrue(VideoPlayerRules.isPlayingUi(playWhenReady = true, playbackState = Player.STATE_READY))
        assertTrue(VideoPlayerRules.isPlayingUi(playWhenReady = true, playbackState = Player.STATE_BUFFERING))
        assertFalse(VideoPlayerRules.isPlayingUi(playWhenReady = false, playbackState = Player.STATE_READY))
        assertFalse(VideoPlayerRules.isPlayingUi(playWhenReady = true, playbackState = Player.STATE_ENDED))
    }
}
