package app.kyrn.feed.media

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import app.kyrn.net.HttpClientProvider
import app.kyrn.net.RouteController
import app.kyrn.net.RouteMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object VideoThumbnailCacheKey {
    fun forUrl(videoUrl: String): String {
        val normalized = videoUrl.trim()
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(Locale.US, it) }
    }
}

data class ExtractedVideoFrame(
    val jpegBytes: ByteArray,
    val durationSeconds: Int?
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ExtractedVideoFrame) return false
        return jpegBytes.contentEquals(other.jpegBytes) && durationSeconds == other.durationSeconds
    }

    override fun hashCode(): Int = 31 * jpegBytes.contentHashCode() + (durationSeconds ?: 0)
}

interface VideoFrameExtractor {
    fun extract(
        localVideoFile: File,
        maxWidthPx: Int = PicturePolicy.MAX_VIDEO_THUMBNAIL_WIDTH
    ): ExtractedVideoFrame?
}

data class VideoThumbnail(
    val file: File,
    val durationSeconds: Int?
) {
    val uri: String get() = localFileUri(file)

    val formattedDuration: String? get() = formatVideoDuration(durationSeconds)
}

sealed class VideoThumbnailPlan {
    data class UseImeta(val posterUrl: String) : VideoThumbnailPlan()

    data class Extract(val videoUrl: String) : VideoThumbnailPlan()

    object Skip : VideoThumbnailPlan()
}

sealed class ResolvedVideoThumbnail {
    data class Imeta(val posterUrl: String) : ResolvedVideoThumbnail()
    data class Extracted(val thumbnail: VideoThumbnail) : ResolvedVideoThumbnail()
    object None : ResolvedVideoThumbnail()
}

object VideoThumbnailPolicy {
    fun choose(
        imetaThumbnailUrl: String?,
        videoUrl: String?,
        autoLoadPictures: Boolean,
        dataSaverActive: Boolean = false,
        torReady: Boolean = true,
        allowInsecureForTests: Boolean = false
    ): VideoThumbnailPlan {
        val poster = imetaThumbnailUrl?.trim()?.takeIf { isAllowedUrl(it, allowInsecureForTests) }
        if (poster != null) return VideoThumbnailPlan.UseImeta(poster)

        if (!canExtract(autoLoadPictures, dataSaverActive, torReady)) return VideoThumbnailPlan.Skip

        val video = videoUrl?.trim()?.takeIf {
            isAllowedUrl(it, allowInsecureForTests) &&
                !isHlsPlaylist(it) &&
                YouTubeUrlParser.parse(it) == null
        } ?: return VideoThumbnailPlan.Skip
        return VideoThumbnailPlan.Extract(video)
    }

    fun isHlsPlaylist(url: String): Boolean = NoteMediaExtractor.extensionOf(url.trim()) == "m3u8"

    fun canExtract(
        autoLoadPictures: Boolean,
        dataSaverActive: Boolean,
        torReady: Boolean
    ): Boolean = autoLoadPictures && !dataSaverActive && torReady

    fun isAllowedUrl(url: String, allowInsecureForTests: Boolean = false): Boolean =
        url.startsWith("https://", ignoreCase = true) ||
            (allowInsecureForTests && url.startsWith("http://", ignoreCase = true))
}

internal fun targetThumbnailSize(
    width: Int,
    height: Int,
    maxWidth: Int = PicturePolicy.MAX_VIDEO_THUMBNAIL_WIDTH
): Pair<Int, Int> {
    if (width <= 0 || height <= 0 || maxWidth <= 0) {
        return width.coerceAtLeast(1) to height.coerceAtLeast(1)
    }
    if (width <= maxWidth) return width to height
    val scale = maxWidth.toDouble() / width.toDouble()
    val targetH = Math.round(height * scale).toInt().coerceAtLeast(1)
    return maxWidth to targetH
}

internal fun durationMsToSeconds(durationMs: Long): Int? {
    if (durationMs <= 0L) return null
    val rounded = ((durationMs + 500L) / 1000L).toInt()
    return rounded.coerceAtLeast(1)
}

internal fun formatVideoDuration(seconds: Int?): String? {
    if (seconds == null || seconds < 0) return null
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%d:%02d", m, s)
    }
}

internal fun localFileUri(file: File): String {
    val raw = file.toURI().toString()
    return if (raw.startsWith("file:/") && !raw.startsWith("file://")) {
        "file://" + raw.removePrefix("file:")
    } else {
        raw
    }
}

internal object AndroidVideoFrameExtractor : VideoFrameExtractor {
    private const val JPEG_QUALITY = 80
    private const val PREFERRED_TIME_US = 1_000_000L

    val startFrame: VideoFrameExtractor = object : VideoFrameExtractor {
        override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame? =
            extractFrame(localVideoFile, maxWidthPx, startOnly = true)
    }

    override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame? =
        extractFrame(localVideoFile, maxWidthPx, startOnly = false)

    private fun extractFrame(localVideoFile: File, maxWidthPx: Int, startOnly: Boolean): ExtractedVideoFrame? {
        if (!localVideoFile.exists() || localVideoFile.length() <= 0L) return null
        val retriever = MediaMetadataRetriever()
        var decoded: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            FileInputStream(localVideoFile).use { fis ->
                retriever.setDataSource(fis.fd)
                val durationMs = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                    ?.takeIf { it > 0L }
                val durationSeconds = durationMs?.let(::durationMsToSeconds)

                val raw = decodeFrame(retriever, durationMs, maxWidthPx, startOnly) ?: return null
                decoded = raw
                val (targetW, targetH) = targetThumbnailSize(raw.width, raw.height, maxWidthPx)
                val outputBitmap = if (targetW != raw.width || targetH != raw.height) {
                    Bitmap.createScaledBitmap(raw, targetW, targetH, true).also { scaled = it }
                } else {
                    raw
                }
                val out = ByteArrayOutputStream()
                if (!outputBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                    return null
                }
                val bytes = out.toByteArray()
                if (bytes.isEmpty()) return null
                ExtractedVideoFrame(jpegBytes = bytes, durationSeconds = durationSeconds)
            }
        } catch (_: Throwable) {
            null
        } finally {
            if (scaled != null && scaled !== decoded) {
                runCatching { scaled?.recycle() }
            }
            runCatching { decoded?.recycle() }
            runCatching { retriever.release() }
        }
    }

    private fun decodeFrame(
        retriever: MediaMetadataRetriever,
        durationMs: Long?,
        maxWidthPx: Int,
        startOnly: Boolean
    ): Bitmap? {
        val maxHeightPx = maxWidthPx * 2
        val preferStart = startOnly || (durationMs != null && durationMs < 1_000L)
        val attempts: List<Pair<Long, Int>> = if (preferStart) {
            listOf(
                0L to MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                0L to MediaMetadataRetriever.OPTION_CLOSEST
            )
        } else {
            listOf(
                PREFERRED_TIME_US to MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                0L to MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            )
        }
        for ((timeUs, option) in attempts) {
            val frame = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(timeUs, option, maxWidthPx, maxHeightPx)
                } else {
                    retriever.getFrameAtTime(timeUs, option)
                }
            }.getOrNull()
            if (frame != null) return frame
        }
        if (startOnly) return null
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    -1L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxWidthPx,
                    maxHeightPx
                )
            } else {
                retriever.getFrameAtTime(-1L)
            }
        }.getOrNull()
    }
}

internal data class ByteContentRange(val first: Long, val last: Long, val total: Long)

internal object VideoTailRange {
    const val MAX_TOTAL_BYTES: Long = 256L * 1024 * 1024

    private val CONTENT_RANGE = Regex("""^\s*bytes\s+(\d+)-(\d+)/(\d+)\s*$""", RegexOption.IGNORE_CASE)

    fun parseContentRange(header: String?): ByteContentRange? {
        val m = CONTENT_RANGE.matchEntire(header ?: return null) ?: return null
        val first = m.groupValues[1].toLongOrNull() ?: return null
        val last = m.groupValues[2].toLongOrNull() ?: return null
        val total = m.groupValues[3].toLongOrNull() ?: return null
        if (first > last || last >= total) return null
        return ByteContentRange(first, last, total)
    }

    fun tailRequestRange(prefixBytes: Long, totalBytes: Long?, maxTailBytes: Long): LongRange? {
        if (totalBytes == null || maxTailBytes <= 0L || prefixBytes <= 0L) return null
        if (totalBytes <= prefixBytes || totalBytes > MAX_TOTAL_BYTES) return null
        val first = maxOf(prefixBytes, totalBytes - maxTailBytes)
        return first..(totalBytes - 1)
    }
}

internal class VideoThumbnailLoader(
    private val cacheDirProvider: () -> File,
    private val httpClientProvider: () -> OkHttpClient = { HttpClientProvider.mediaClient() },
    private val frameExtractor: VideoFrameExtractor = AndroidVideoFrameExtractor,
    private val tailFrameExtractor: VideoFrameExtractor =
        if (frameExtractor === AndroidVideoFrameExtractor) AndroidVideoFrameExtractor.startFrame else frameExtractor,
    private val maxFetchBytes: Long = PicturePolicy.MAX_VIDEO_THUMBNAIL_BYTES,
    private val maxTailBytes: Long = PicturePolicy.MAX_VIDEO_THUMBNAIL_TAIL_BYTES,
    private val maxWidthPx: Int = PicturePolicy.MAX_VIDEO_THUMBNAIL_WIDTH,
    private val maxConcurrentJobs: Int = PicturePolicy.MAX_CONCURRENT_THUMBNAIL_JOBS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val allowInsecureForTests: Boolean = false
) {
    companion object {
        internal const val THUMB_DIR_NAME = "video_thumbs"
        private const val VIDEOS_DIR_NAME = "videos"
        private const val MAX_MEMORY_ENTRIES = 500
        private const val MAX_FAILED_ENTRIES = 1000
        private const val MAX_DISK_THUMBNAILS = 500
        private const val MAX_DISK_BYTES = 20L * 1024 * 1024
    }

    private class KeyLock {
        val mutex = Mutex()
        var refs = 0
    }

    private sealed class FetchResult {
        data class Ok(val bytesWritten: Long, val totalBytes: Long? = null) : FetchResult()
        object PermanentFailure : FetchResult()
        object TransientFailure : FetchResult()
    }

    private val memoryCache = ConcurrentHashMap<String, VideoThumbnail>()
    private val failedKeys = ConcurrentHashMap.newKeySet<String>()
    private val keyLocks = HashMap<String, KeyLock>()
    private val extractionSemaphore = Semaphore(permits = maxConcurrentJobs.coerceAtLeast(1))

    fun peek(videoUrl: String): VideoThumbnail? {
        val trimmed = videoUrl.trim()
        if (!VideoThumbnailPolicy.isAllowedUrl(trimmed, allowInsecureForTests)) return null
        if (VideoThumbnailPolicy.isHlsPlaylist(trimmed)) return null
        if (YouTubeUrlParser.parse(trimmed) != null) return null
        return memoryCache[VideoThumbnailCacheKey.forUrl(trimmed)]
    }

    suspend fun resolve(
        imetaThumbnailUrl: String?,
        videoUrl: String?,
        autoLoadPictures: Boolean,
        dataSaverActive: Boolean = false,
        torReady: Boolean = true
    ): ResolvedVideoThumbnail {
        return when (
            val plan = VideoThumbnailPolicy.choose(
                imetaThumbnailUrl = imetaThumbnailUrl,
                videoUrl = videoUrl,
                autoLoadPictures = autoLoadPictures,
                dataSaverActive = dataSaverActive,
                torReady = torReady,
                allowInsecureForTests = allowInsecureForTests
            )
        ) {
            is VideoThumbnailPlan.UseImeta -> ResolvedVideoThumbnail.Imeta(plan.posterUrl)
            is VideoThumbnailPlan.Skip -> ResolvedVideoThumbnail.None
            is VideoThumbnailPlan.Extract -> {
                val extracted = load(plan.videoUrl) {
                    VideoThumbnailPolicy.canExtract(autoLoadPictures, dataSaverActive, torReady)
                }
                if (extracted != null) ResolvedVideoThumbnail.Extracted(extracted) else ResolvedVideoThumbnail.None
            }
        }
    }

    suspend fun load(
        videoUrl: String,
        canProceed: () -> Boolean = { true }
    ): VideoThumbnail? {
        if (!canProceed()) return null
        val trimmed = videoUrl.trim()
        if (!VideoThumbnailPolicy.isAllowedUrl(trimmed, allowInsecureForTests)) return null
        if (VideoThumbnailPolicy.isHlsPlaylist(trimmed)) return null
        if (YouTubeUrlParser.parse(trimmed) != null) return null
        val key = VideoThumbnailCacheKey.forUrl(trimmed)

        memoryCache[key]?.let { cached ->
            if (cached.file.exists() && cached.file.length() > 0L) return cached
            memoryCache.remove(key)
        }
        if (failedKeys.contains(key)) return null

        return withKeyLock(key) {
            if (!canProceed()) return@withKeyLock null
            memoryCache[key]?.let { cached ->
                if (cached.file.exists() && cached.file.length() > 0L) return@withKeyLock cached
                memoryCache.remove(key)
            }
            if (failedKeys.contains(key)) return@withKeyLock null

            readFromDisk(key)?.let { disk ->
                rememberInMemory(key, disk)
                return@withKeyLock disk
            }

            extractionSemaphore.withPermit {
                if (!canProceed()) return@withPermit null
                fetchAndExtract(trimmed, key, canProceed)
            }
        }
    }

    fun clearMemory() {
        memoryCache.clear()
        failedKeys.clear()
    }

    fun clearAll() {
        clearMemory()
        runCatching { File(cacheDirProvider(), THUMB_DIR_NAME).deleteRecursively() }
    }

    private suspend fun fetchAndExtract(
        url: String,
        key: String,
        canProceed: () -> Boolean
    ): VideoThumbnail? = withContext(ioDispatcher) {
        if (!canProceed()) return@withContext null
        val rootCache = cacheDirProvider()
        val thumbDir = File(rootCache, THUMB_DIR_NAME).apply { mkdirs() }
        val existingFullVideo = File(File(rootCache, VIDEOS_DIR_NAME), "$key.mp4")

        var partialFile: File? = null
        try {
            var prefix: FetchResult.Ok? = null
            val localSource: File = if (existingFullVideo.exists() && existingFullVideo.length() > 0L) {
                existingFullVideo
            } else {
                if (!canProceed()) return@withContext null
                val part = File(thumbDir, "$key.part.${System.nanoTime()}")
                partialFile = part
                when (val fetched = fetchPrefix(url, part)) {
                    is FetchResult.Ok -> {
                        prefix = fetched
                        part
                    }
                    FetchResult.PermanentFailure -> {
                        rememberFailed(key)
                        return@withContext null
                    }
                    FetchResult.TransientFailure -> return@withContext null
                }
            }

            var extracted = frameExtractor.extract(localSource, maxWidthPx)?.takeIf { it.jpegBytes.isNotEmpty() }
            if (extracted == null && prefix != null) {
                val range = VideoTailRange.tailRequestRange(prefix.bytesWritten, prefix.totalBytes, maxTailBytes)
                if (range != null) {
                    if (!canProceed()) return@withContext null
                    when (fetchTail(url, localSource, range, prefix.totalBytes ?: return@withContext null)) {
                        FetchResult.TransientFailure -> return@withContext null
                        FetchResult.PermanentFailure -> Unit
                        is FetchResult.Ok -> extracted = tailFrameExtractor.extract(localSource, maxWidthPx)
                            ?.takeIf { it.jpegBytes.isNotEmpty() }
                    }
                }
            }
            if (extracted == null) {
                rememberFailed(key)
                return@withContext null
            }

            val jpgFile = File(thumbDir, "$key.jpg")
            if (!writeAtomically(jpgFile, extracted.jpegBytes)) {
                return@withContext null
            }
            val durFile = File(thumbDir, "$key.dur")
            val durationSeconds = extracted.durationSeconds?.takeIf { it >= 0 }
            if (durationSeconds != null) {
                writeAtomically(durFile, durationSeconds.toString().toByteArray(Charsets.UTF_8))
            } else if (durFile.exists()) {
                runCatching { durFile.delete() }
            }

            trimCacheIfNeeded(thumbDir)
            val result = VideoThumbnail(file = jpgFile, durationSeconds = durationSeconds)
            rememberInMemory(key, result)
            result
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } finally {
            partialFile?.let { runCatching { it.delete() } }
        }
    }

    private suspend fun fetchPrefix(url: String, destFile: File): FetchResult = withContext(ioDispatcher) {
        val request = Request.Builder()
            .url(url)
            .header("Range", "bytes=0-${maxFetchBytes - 1}")
            .build()
        val call = httpClientProvider().newCall(request)
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                runCatching { call.cancel() }
            }
        }
        try {
            var total = 0L
            var hitCap = false
            var contentRange: ByteContentRange? = null
            val resp = call.execute()
            try {
                if (!resp.isSuccessful) {
                    val permanent = resp.code in 400..499 && resp.code != 408 && resp.code != 429
                    return@withContext if (permanent) FetchResult.PermanentFailure else FetchResult.TransientFailure
                }
                if (resp.code == 206) contentRange = VideoTailRange.parseContentRange(resp.header("Content-Range"))
                val body = resp.body
                val declaredLength = body.contentLength()
                val input = body.byteStream()
                try {
                    destFile.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (total < maxFetchBytes) {
                            if (!coroutineContext.isActive) {
                                runCatching { call.cancel() }
                                throw CancellationException("Thumbnail fetch cancelled")
                            }
                            val toRead = minOf(buf.size.toLong(), maxFetchBytes - total).toInt()
                            val n = input.read(buf, 0, toRead)
                            if (n < 0) break
                            if (n > 0) {
                                out.write(buf, 0, n)
                                total += n
                            }
                        }
                        if (total >= maxFetchBytes) {
                            hitCap = true
                        }
                    }
                    if (hitCap && declaredLength != maxFetchBytes) {
                        runCatching { call.cancel() }
                    }
                } finally {
                    runCatching { input.close() }
                }
            } finally {
                runCatching { resp.close() }
            }
            if (total <= 0L) {
                FetchResult.PermanentFailure
            } else {
                val served = contentRange
                FetchResult.Ok(total, totalBytes = served?.takeIf { it.first == 0L }?.total)
            }
        } catch (ce: CancellationException) {
            runCatching { call.cancel() }
            throw ce
        } catch (_: Exception) {
            if (!coroutineContext.isActive) {
                throw CancellationException("Thumbnail fetch cancelled")
            }
            FetchResult.TransientFailure
        } finally {
            cancelHandle?.dispose()
        }
    }

    private suspend fun fetchTail(
        url: String,
        destFile: File,
        range: LongRange,
        totalBytes: Long
    ): FetchResult = withContext(ioDispatcher) {
        val request = Request.Builder()
            .url(url)
            .header("Range", "bytes=${range.first}-${range.last}")
            .build()
        val call = httpClientProvider().newCall(request)
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                runCatching { call.cancel() }
            }
        }
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val permanent = resp.code in 400..499 && resp.code != 408 && resp.code != 429
                    return@withContext if (permanent) FetchResult.PermanentFailure else FetchResult.TransientFailure
                }
                val served = VideoTailRange.parseContentRange(resp.header("Content-Range"))
                if (resp.code != 206 || served == null || served.first != range.first ||
                    served.last != range.last || served.total != totalBytes
                ) {
                    runCatching { call.cancel() }
                    return@withContext FetchResult.PermanentFailure
                }
                val expected = range.last - range.first + 1
                if (expected <= 0L || expected > 4L * 1024 * 1024) {
                    runCatching { call.cancel() }
                    return@withContext FetchResult.PermanentFailure
                }
                val expectedInt = expected.toInt()
                val tailBuffer = ByteArray(expectedInt)
                var readBytes = 0
                resp.body.byteStream().use { input ->
                    while (readBytes < expectedInt) {
                        if (!coroutineContext.isActive) {
                            runCatching { call.cancel() }
                            throw CancellationException("Thumbnail fetch cancelled")
                        }
                        val n = input.read(tailBuffer, readBytes, expectedInt - readBytes)
                        if (n < 0) break
                        if (n > 0) readBytes += n
                    }
                }
                if (readBytes < expectedInt) {
                    return@withContext FetchResult.TransientFailure
                }
                RandomAccessFile(destFile, "rw").use { out ->
                    out.setLength(totalBytes)
                    out.seek(range.first)
                    out.write(tailBuffer, 0, readBytes)
                }
                FetchResult.Ok(readBytes.toLong(), totalBytes)
            }
        } catch (ce: CancellationException) {
            runCatching { call.cancel() }
            throw ce
        } catch (_: Exception) {
            if (!coroutineContext.isActive) {
                throw CancellationException("Thumbnail fetch cancelled")
            }
            FetchResult.TransientFailure
        } finally {
            cancelHandle?.dispose()
        }
    }

    private suspend fun readFromDisk(key: String): VideoThumbnail? = withContext(ioDispatcher) {
        val thumbDir = File(cacheDirProvider(), THUMB_DIR_NAME)
        val jpgFile = File(thumbDir, "$key.jpg")
        if (!jpgFile.exists() || jpgFile.length() <= 0L) return@withContext null
        val durFile = File(thumbDir, "$key.dur")
        val durationSeconds = if (durFile.exists()) {
            runCatching { durFile.readText(Charsets.UTF_8).trim().toIntOrNull()?.takeIf { it >= 0 } }.getOrNull()
        } else {
            null
        }
        VideoThumbnail(file = jpgFile, durationSeconds = durationSeconds)
    }

    private suspend fun <T> withKeyLock(key: String, block: suspend () -> T): T {
        val lock = synchronized(keyLocks) {
            keyLocks.getOrPut(key) { KeyLock() }.also { it.refs++ }
        }
        return try {
            lock.mutex.withLock { block() }
        } finally {
            synchronized(keyLocks) {
                lock.refs--
                if (lock.refs <= 0) keyLocks.remove(key)
            }
        }
    }

    private fun rememberInMemory(key: String, thumbnail: VideoThumbnail) {
        if (memoryCache.size >= MAX_MEMORY_ENTRIES) memoryCache.clear()
        memoryCache[key] = thumbnail
    }

    private fun rememberFailed(key: String) {
        if (failedKeys.size >= MAX_FAILED_ENTRIES) failedKeys.clear()
        failedKeys.add(key)
    }

    private fun writeAtomically(destFile: File, bytes: ByteArray): Boolean {
        val tmp = File(destFile.parentFile, "${destFile.name}.tmp.${System.nanoTime()}")
        return try {
            tmp.outputStream().use { it.write(bytes) }
            if (tmp.renameTo(destFile)) {
                true
            } else {
                destFile.delete()
                tmp.renameTo(destFile)
            }
        } catch (_: Exception) {
            false
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    private fun trimCacheIfNeeded(dir: File) {
        val nowMs = System.currentTimeMillis()
        dir.listFiles { f: File ->
            f.isFile && (f.name.contains(".part.") || f.name.contains(".tmp.")) &&
                (nowMs - f.lastModified() > 5L * 60L * 1000L)
        }?.forEach { stale -> runCatching { stale.delete() } }

        val jpgs = dir.listFiles { f: File -> f.isFile && f.name.endsWith(".jpg") } ?: return
        val totalBytes = jpgs.sumOf { it.length() }
        if (jpgs.size <= MAX_DISK_THUMBNAILS && totalBytes <= MAX_DISK_BYTES) return

        val sorted = jpgs.sortedBy { it.lastModified() }
        var remainingCount = sorted.size
        var remainingBytes = totalBytes
        for (file in sorted) {
            if (remainingCount <= MAX_DISK_THUMBNAILS && remainingBytes <= MAX_DISK_BYTES) break
            val size = file.length()
            val key = file.name.removeSuffix(".jpg")
            runCatching { file.delete() }
            runCatching { File(dir, "$key.dur").delete() }
            memoryCache.remove(key)
            remainingCount--
            remainingBytes -= size
        }
    }
}

object VideoThumbnails {
    @Volatile
    private var sharedLoader: VideoThumbnailLoader? = null

    private fun loader(context: Context): VideoThumbnailLoader {
        sharedLoader?.let { return it }
        return synchronized(this) {
            sharedLoader ?: VideoThumbnailLoader(
                cacheDirProvider = { context.applicationContext.cacheDir }
            ).also { sharedLoader = it }
        }
    }

    fun isTorRouteReady(
        torMode: RouteMode = readTorMode(),
        socksActive: Boolean = readSocksActive(),
        proxyEnabled: Boolean = readProxyEnabled()
    ): Boolean {
        val torRequired = torMode == RouteMode.TOR || socksActive
        return if (torRequired) proxyEnabled else true
    }

    private fun readTorMode(): RouteMode = try {
        RouteController.modeFlow.value
    } catch (_: Throwable) {
        RouteMode.DIRECT
    }

    private fun readSocksActive(): Boolean = try {
        RouteController.activeSocksProxyOrNull() != null
    } catch (_: Throwable) {
        false
    }

    private fun readProxyEnabled(): Boolean = try {
        RouteController.activeSocksProxyOrNull() != null
    } catch (_: Throwable) {
        false
    }

    fun peek(videoUrl: String): VideoThumbnail? = sharedLoader?.peek(videoUrl)

    suspend fun load(
        context: Context,
        videoUrl: String,
        autoLoadPictures: () -> Boolean = { PictureSettings.autoLoad.value },
        dataSaverActive: () -> Boolean = { isDataSaverBlocking(context) },
        torReady: () -> Boolean = { isTorRouteReady() }
    ): VideoThumbnail? = loader(context).load(videoUrl) {
        VideoThumbnailPolicy.canExtract(
            autoLoadPictures = autoLoadPictures(),
            dataSaverActive = dataSaverActive(),
            torReady = torReady()
        )
    }

    fun clear(context: Context) {
        sharedLoader?.clearMemory()
        runCatching {
            File(context.applicationContext.cacheDir, VideoThumbnailLoader.THUMB_DIR_NAME).deleteRecursively()
        }
    }
}
