package app.kyrn.feed.media

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import app.kyrn.shell.MediaPickerLogic
import app.kyrn.shell.PickedMediaSelection
import app.kyrn.shell.VideoPrePrepSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BlossomVideoUploadTest {
    private val pubkey = "11".repeat(32)
    private val privkey = "22".repeat(32)
    private lateinit var tempFiles: MutableList<File>

    @Before
    fun setUp() {
        BlossomUploader.clearUploadedUrlCache()
        tempFiles = mutableListOf()
    }

    @After
    fun tearDown() {
        BlossomUploader.clearUploadedUrlCache()
        tempFiles.forEach { runCatching { it.delete() } }
    }

    private fun makeMediaFile(sizeBytes: Int = 96 * 1024): PreparedMediaFile {
        val f = File.createTempFile("kyrn_blossom_vid_", ".mp4").also { tempFiles += it }
        val payload = ByteArray(sizeBytes) { (it * 17 + 3).toByte() }
        f.writeBytes(payload)
        return PreparedMediaFile(
            file = f,
            mime = "video/mp4",
            sha256 = ExifStripper.sha256Hex(payload),
            sizeBytes = payload.size.toLong(),
            durationSeconds = 8,
            width = 720,
            height = 1280
        )
    }

    private fun clientWithInterceptor(handler: (Request, ByteArray?) -> Response): OkHttpClient =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val bodyBytes = req.body?.let { body ->
                    val buf = Buffer()
                    body.writeTo(buf)
                    buf.readByteArray()
                }
                handler(req, bodyBytes)
            })
            .build()

    private fun okResponse(req: Request, code: Int, body: String, contentType: String = "application/json"): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("Status $code")
            .header("Content-Type", contentType)
            .body(body.toResponseBody(contentType.toMediaType()))
            .build()

    @Test
    fun uploadFileStreamsWithProgressAndVerifiesAuthHeaders() {
        val media = makeMediaFile()
        val seenProgress = CopyOnWriteArrayList<Int?>()
        var capturedAuth: String? = null
        var capturedSha: String? = null
        var capturedSize = 0

        val client = clientWithInterceptor { req, bodyBytes ->
            capturedAuth = req.header("Authorization")
            capturedSha = req.header("X-SHA-256")
            capturedSize = bodyBytes?.size ?: 0
            okResponse(
                req,
                200,
                """{"url":"https://blossom.test.example/${media.sha256}.mp4","sha256":"${media.sha256}"}"""
            )
        }

        val res = BlossomUploader.uploadFileWithClient(
            media = media,
            servers = listOf("https://blossom.test.example"),
            pubkey = pubkey,
            privateKey = privkey,
            client = client,
            onProgress = { seenProgress += it }
        )

        assertTrue(res is UploadResult.Ok)
        assertEquals("https://blossom.test.example/${media.sha256}.mp4", (res as UploadResult.Ok).url)
        assertTrue(capturedAuth.orEmpty().startsWith("Nostr "))
        assertEquals(media.sha256, capturedSha)
        assertEquals(media.sizeBytes.toInt(), capturedSize)
        val nonNull = seenProgress.filterNotNull()
        assertTrue("Expected progress callbacks", nonNull.isNotEmpty())
        assertEquals(100, nonNull.last())
        assertEquals(nonNull.sorted(), nonNull)
    }

    @Test
    fun uploadFileDoesNotFollow307RedirectAndNeverLeaksAuthToOtherHost() {
        val media = makeMediaFile(4096)
        val requestedHosts = CopyOnWriteArrayList<String>()

        val client = clientWithInterceptor { req, _ ->
            requestedHosts += req.url.host
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(307)
                .message("Temporary Redirect")
                .header("Location", "https://attacker.example/steal")
                .body("redirect".toResponseBody("text/plain".toMediaType()))
                .build()
        }

        val res = BlossomUploader.uploadFileWithClient(
            media = media,
            servers = listOf("https://blossom.test.example"),
            pubkey = pubkey,
            privateKey = privkey,
            client = client
        )

        assertTrue(res is UploadResult.Failed)
        assertEquals(listOf("blossom.test.example"), requestedHosts)
    }

    @Test
    fun uploadFileRejectsOversizedDescriptorAndSha256Mismatch() {
        val media = makeMediaFile(4096)

        val oversizedClient = clientWithInterceptor { req, _ ->
            val huge = "x".repeat(70 * 1024)
            okResponse(req, 200, """{"url":"https://blossom.test.example/${media.sha256}.mp4","sha256":"${media.sha256}","pad":"$huge"}""")
        }
        val oversized = BlossomUploader.uploadFileWithClient(
            media = media,
            servers = listOf("https://blossom.test.example"),
            pubkey = pubkey,
            privateKey = privkey,
            client = oversizedClient
        )
        assertTrue(oversized is UploadResult.Failed)

        val mismatchClient = clientWithInterceptor { req, _ ->
            okResponse(req, 200, """{"url":"https://blossom.test.example/evil.mp4","sha256":"${"ff".repeat(32)}"}""")
        }
        val mismatch = BlossomUploader.uploadFileWithClient(
            media = media,
            servers = listOf("https://blossom.test.example"),
            pubkey = pubkey,
            privateKey = privkey,
            client = mismatchClient
        )
        assertTrue(mismatch is UploadResult.Failed)
    }

    @Test
    fun uploadFile409HeadProbeValidatesContentTypeFailClosed() {
        val media = makeMediaFile(4096)

        val htmlClient = clientWithInterceptor { req, _ ->
            if (req.method == "PUT") {
                okResponse(req, 409, "exists", "text/plain")
            } else {
                okResponse(req, 200, "", "text/html; charset=utf-8")
            }
        }
        val rejected = BlossomUploader.uploadFileWithClient(
            media = media,
            servers = listOf("https://blossom.test.example"),
            pubkey = pubkey,
            privateKey = privkey,
            client = htmlClient
        )
        assertTrue(rejected is UploadResult.Failed)

        val missingCtClient = clientWithInterceptor { req, _ ->
            if (req.method == "PUT") {
                okResponse(req, 409, "exists", "text/plain")
            } else {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("".toResponseBody(null))
                    .build()
            }
        }
        val missingCt = BlossomUploader.uploadFileWithClient(
            media = media,
            servers = listOf("https://blossom.test.example"),
            pubkey = pubkey,
            privateKey = privkey,
            client = missingCtClient
        )
        assertTrue(missingCt is UploadResult.Failed)

        val videoClient = clientWithInterceptor { req, _ ->
            if (req.method == "PUT") {
                okResponse(req, 409, "exists", "text/plain")
            } else {
                okResponse(req, 200, "", "video/mp4")
            }
        }
        val accepted = BlossomUploader.uploadFileWithClient(
            media = media,
            servers = listOf("https://blossom.test.example"),
            pubkey = pubkey,
            privateKey = privkey,
            client = videoClient
        )
        assertTrue(accepted is UploadResult.Ok)
        assertEquals("https://blossom.test.example/${media.sha256}.mp4", (accepted as UploadResult.Ok).url)
    }

    @Test
    fun uploadFileSuspendResetsProgressOnFallbackAndThrowawayKeyUsesEphemeralSigner() = runBlocking {
        val media = makeMediaFile(32 * 1024)
        val events = CopyOnWriteArrayList<Int?>()
        val seenServers = CopyOnWriteArrayList<String>()

        val client = clientWithInterceptor { req, _ ->
            seenServers += req.url.host
            if (req.url.host == "primary.test.example") {
                okResponse(req, 500, "down", "text/plain")
            } else {
                okResponse(req, 200, """{"url":"https://backup.test.example/${media.sha256}.mp4","sha256":"${media.sha256}"}""")
            }
        }

        val res = BlossomUploader.uploadFileSuspendWithClient(
            media = media,
            servers = listOf("https://primary.test.example", "https://backup.test.example"),
            pubkey = pubkey,
            privateKey = privkey,
            client = client,
            onProgress = { events += it }
        )
        assertTrue(res is UploadResult.Ok)
        assertEquals(listOf("primary.test.example", "backup.test.example"), seenServers)
        assertTrue("Expected null progress reset between server attempts", events.contains(null))
        assertEquals(100, events.last())

        val missing = PreparedMediaFile(File(media.file.parentFile, "missing_${System.nanoTime()}.mp4"), "video/mp4", "00".repeat(32), 0L)
        val missingRes = BlossomUploader.uploadFileSuspendWithClient(missing, listOf("https://backup.test.example"), pubkey, privkey, client)
        assertTrue(missingRes is UploadResult.Failed)

        var usedServers: List<String> = emptyList()
        var usedPub = ""
        val throwaway = uploadFileWithThrowawayKey(
            media = media,
            userServers = listOf("https://personal.test.example")
        ) { _, servers, pub, _ ->
            usedServers = servers
            usedPub = pub
            UploadResult.Ok("https://personal.test.example/${media.sha256}.mp4", media.sha256)
        }
        assertTrue(throwaway is UploadResult.Ok)
        assertEquals(64, usedPub.length)
        assertNotEquals(pubkey, usedPub)
        assertEquals("https://personal.test.example", usedServers.first())
        assertTrue(usedServers.containsAll(BlossomServers.DEFAULTS))
    }

    @Test
    fun uploadFileSuspendCancelsInFlightHeadProbeAndLocalUriScopeDeniesVideoPrepRoot() = runBlocking {
        val media = makeMediaFile(4096)
        val headStarted = CountDownLatch(1)
        val headCancelled = AtomicBoolean(false)

        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (req.method == "PUT") {
                    okResponse(req, 409, "exists", "text/plain")
                } else {
                    headStarted.countDown()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!chain.call().isCanceled() && System.nanoTime() < deadline) {
                        Thread.sleep(10)
                    }
                    headCancelled.set(chain.call().isCanceled())
                    throw IOException("canceled")
                }
            })
            .build()

        val job = launch(Dispatchers.IO) {
            BlossomUploader.uploadFileSuspendWithClient(
                media = media,
                servers = listOf("https://blossom.test.example"),
                pubkey = pubkey,
                privateKey = privkey,
                client = client
            )
        }
        assertTrue("HEAD probe should start after 409", headStarted.await(3, TimeUnit.SECONDS))
        job.cancel()
        withTimeout(3_000L) { job.join() }
        var waited = 0
        while (!headCancelled.get() && waited < 50) {
            delay(20)
            waited++
        }
        assertTrue("Cancelling upload coroutine must cancel in-flight HEAD OkHttp call", headCancelled.get())

        val ctx: Context = ApplicationProvider.getApplicationContext()
        val prepRoot = File(ctx.cacheDir, "video_prep").apply { mkdirs() }
        val thumbsDir = File(prepRoot, "thumbs").apply { mkdirs() }
        val rawMp4 = File(prepRoot, "secret.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)); tempFiles += this }
        val thumbJpg = File(thumbsDir, "preview.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)); tempFiles += this }
        assertFalse(LocalPictureUris.isAllowed(ctx, Uri.fromFile(rawMp4).toString()))
        if (File.separatorChar == '/') {
            assertTrue(LocalPictureUris.isAllowed(ctx, Uri.fromFile(thumbJpg).toString()))
        } else {
            assertTrue(thumbJpg.canonicalPath.startsWith(thumbsDir.canonicalPath + File.separator))
            assertFalse(rawMp4.canonicalPath.startsWith(thumbsDir.canonicalPath + File.separator))
        }
    }

    @Test
    fun mediaPickerLogicClassifiesMixedPhotosVideosDuplicatesAndMalformedMimes() {
        val u1 = Uri.parse("content://media/1")
        val u2 = Uri.parse("content://media/2")
        val u3 = Uri.parse("content://media/3")
        val u4 = Uri.parse("content://media/4")
        val u5 = Uri.parse("content://media/5")
        val v1 = Uri.parse("content://media/v1")
        val v2 = Uri.parse("content://media/v2")

        assertEquals(PickedMediaSelection.Empty, MediaPickerLogic.classify(emptyList()) { null })

        val mixed = MediaPickerLogic.classify(listOf(u1, v1, u2)) {
            if (it == v1) "video/mp4" else "image/jpeg"
        }
        assertEquals(PickedMediaSelection.Video(v1, droppedOthers = true), mixed)

        val twoVideos = MediaPickerLogic.classify(listOf(v1, v2)) { "video/quicktime" }
        assertEquals(PickedMediaSelection.Video(v1, droppedOthers = true), twoVideos)

        val oneVideo = MediaPickerLogic.classify(listOf(v1, v1)) { "video/mp4; codecs=avc1" }
        assertEquals(PickedMediaSelection.Video(v1, droppedOthers = false), oneVideo)

        val fivePhotos = MediaPickerLogic.classify(listOf(u1, u1, u2, u3, u4, u5)) {
            if (it == u3) null else "image/png"
        }
        assertEquals(PickedMediaSelection.Photos(listOf(u1, u2, u3, u4)), fivePhotos)
    }

    @Test
    fun videoPrePrepSessionRetainsForRetryAndCleansUpOnDiscardOrRace() = runBlocking {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val media1 = makeMediaFile(1024)
            val s1 = VideoPrePrepSession(
                uri = Uri.parse("content://media/v1"),
                previewThumbnailUri = null,
                context = ctx,
                scope = scope
            ) { onProgress ->
                onProgress(50)
                VideoPrepResult.Ok(media1)
            }
            assertTrue(s1.awaitPrepared() is VideoPrepResult.Ok)
            assertTrue("Prepared file should stay alive for retry", media1.file.exists())
            assertTrue(s1.awaitPrepared() is VideoPrepResult.Ok)
            assertTrue(media1.file.exists())
            s1.discard()
            assertFalse("Prepared file must be deleted on discard()", media1.file.exists())

            val media2 = makeMediaFile(1024)
            val s2 = VideoPrePrepSession(
                uri = Uri.parse("content://media/v2"),
                previewThumbnailUri = null,
                context = ctx,
                scope = scope
            ) { VideoPrepResult.Ok(media2) }
            assertTrue(s2.awaitPrepared() is VideoPrepResult.Ok)
            s2.markHandedOffToQueue()
            s2.discard()
            assertTrue("Handed-off queue file must not be deleted", media2.file.exists())

            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val finished = CompletableDeferred<Unit>()
            val media3 = makeMediaFile(1024)
            val s3 = VideoPrePrepSession(
                uri = Uri.parse("content://media/v3"),
                previewThumbnailUri = null,
                context = ctx,
                scope = scope
            ) {
                started.complete(Unit)
                try {
                    gate.await()
                } catch (_: Throwable) {
                }
                finished.complete(Unit)
                VideoPrepResult.Ok(media3)
            }
            withTimeout(3_000L) { started.await() }
            s3.discard()
            gate.complete(Unit)
            withTimeout(3_000L) { finished.await() }
            var tries = 0
            while (media3.file.exists() && tries < 50) {
                delay(20)
                tries++
            }
            assertFalse("Scratch file produced during/after discard() must be deleted", media3.file.exists())
            assertTrue(s3.awaitPrepared() is VideoPrepResult.Failed)
        } finally {
            scope.cancel()
        }
    }
}
