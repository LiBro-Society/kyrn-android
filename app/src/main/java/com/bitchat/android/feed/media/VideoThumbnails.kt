package com.bitchat.android.feed.media

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import com.bitchat.android.net.ArtiTorManager
import com.bitchat.android.net.OkHttpProvider
import com.bitchat.android.net.TorMode
import com.bitchat.android.net.TorPreferenceManager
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
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Deterministic, filesystem-safe cache key for a video URL. */
object VideoThumbnailCacheKey {
    fun forUrl(videoUrl: String): String {
        val normalized = videoUrl.trim()
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(Locale.US, it) }
    }
}

/** Result of extracting a preview frame and optional duration from a local video file. */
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

/**
 * Extracts a JPEG thumbnail and optional duration from a LOCAL video file on disk.
 * Never pass a remote URL: network fetches must go through [OkHttpProvider] so Tor applies.
 */
interface VideoFrameExtractor {
    fun extract(
        localVideoFile: File,
        maxWidthPx: Int = PicturePolicy.MAX_VIDEO_THUMBNAIL_WIDTH
    ): ExtractedVideoFrame?
}

/** Cached or extracted video preview on disk. */
data class VideoThumbnail(
    val file: File,
    val durationSeconds: Int?
) {
    /** Local `file://` URI accepted by Coil and [ProvideRemoteImages]. */
    val uri: String get() = localFileUri(file)

    /** Formatted badge duration ("0:42", "1:02:03"), or null when unknown. */
    val formattedDuration: String? get() = formatVideoDuration(durationSeconds)
}

/** Pure decision for how a video card obtains its preview image. */
sealed class VideoThumbnailPlan {
    /** Use the `imeta` poster URL directly; never download or extract the video. */
    data class UseImeta(val posterUrl: String) : VideoThumbnailPlan()

    /** Extract a thumbnail from the first ~1.5 MB of [videoUrl]. */
    data class Extract(val videoUrl: String) : VideoThumbnailPlan()

    /** Do nothing and keep the grey placeholder box. */
    object Skip : VideoThumbnailPlan()
}

/** Outcome of resolving a video card's thumbnail according to [VideoThumbnailPolicy]. */
sealed class ResolvedVideoThumbnail {
    data class Imeta(val posterUrl: String) : ResolvedVideoThumbnail()
    data class Extracted(val thumbnail: VideoThumbnail) : ResolvedVideoThumbnail()
    object None : ResolvedVideoThumbnail()
}

/** Pure loading rules for video thumbnails. */
object VideoThumbnailPolicy {
    /**
     * Decides whether to use an `imeta` poster, extract a local thumbnail, or skip.
     *
     * 1. An `imeta` poster URL always wins — never extract when one is present.
     * 2. Extraction runs only when "Load pictures" is on, Data Saver is off, and Tor (if required) is ready.
     * 3. Otherwise skip and keep the grey box.
     */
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

        val video = videoUrl?.trim()?.takeIf { isAllowedUrl(it, allowInsecureForTests) }
            ?: return VideoThumbnailPlan.Skip
        return VideoThumbnailPlan.Extract(video)
    }

    /** True only when settings, data saver, and Tor readiness all allow fetching a video prefix. */
    fun canExtract(
        autoLoadPictures: Boolean,
        dataSaverActive: Boolean,
        torReady: Boolean
    ): Boolean = autoLoadPictures && !dataSaverActive && torReady

    fun isAllowedUrl(url: String, allowInsecureForTests: Boolean = false): Boolean =
        url.startsWith("https://", ignoreCase = true) ||
            (allowInsecureForTests && url.startsWith("http://", ignoreCase = true))
}

/** Scales [width] x [height] down so width is at most [maxWidth], keeping aspect ratio; never upscales. */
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

/** Converts duration metadata in milliseconds to whole seconds, or null if non-positive. */
internal fun durationMsToSeconds(durationMs: Long): Int? {
    if (durationMs <= 0L) return null
    val rounded = ((durationMs + 500L) / 1000L).toInt()
    return rounded.coerceAtLeast(1)
}

/** Formats seconds as "0:42" or "1:02:03". */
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

/** Builds a `file://` URI that works on Android and JVM tests. */
internal fun localFileUri(file: File): String {
    val raw = file.toURI().toString()
    return if (raw.startsWith("file:/") && !raw.startsWith("file://")) {
        "file://" + raw.removePrefix("file:")
    } else {
        raw
    }
}

/**
 * Platform [VideoFrameExtractor] using [MediaMetadataRetriever] strictly on a local file descriptor.
 * Never opens network connections.
 */
internal object AndroidVideoFrameExtractor : VideoFrameExtractor {
    private const val JPEG_QUALITY = 80
    private const val PREFERRED_TIME_US = 1_000_000L // 1 second

    override fun extract(localVideoFile: File, maxWidthPx: Int): ExtractedVideoFrame? {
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

                val raw = decodeFrame(retriever, durationMs, maxWidthPx) ?: return null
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
        maxWidthPx: Int
    ): Bitmap? {
        val maxHeightPx = maxWidthPx * 2
        val preferStart = durationMs != null && durationMs < 1_000L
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
        return runCatching { retriever.getFrameAtTime(-1L) }.getOrNull()
    }
}

/**
 * Fetches at most [maxFetchBytes] from a video URL via the app's OkHttp client, extracts a local
 * JPEG thumbnail and duration via [frameExtractor], and caches the result on disk and in memory.
 * Limits concurrent extraction jobs to [maxConcurrentJobs].
 */
internal class VideoThumbnailLoader(
    private val cacheDirProvider: () -> File,
    private val httpClientProvider: () -> OkHttpClient = { OkHttpProvider.httpClient() },
    private val frameExtractor: VideoFrameExtractor = AndroidVideoFrameExtractor,
    private val maxFetchBytes: Long = PicturePolicy.MAX_VIDEO_THUMBNAIL_BYTES,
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
        data class Ok(val bytesWritten: Long) : FetchResult()
        object PermanentFailure : FetchResult()
        object TransientFailure : FetchResult()
    }

    private val memoryCache = ConcurrentHashMap<String, VideoThumbnail>()
    private val failedKeys = ConcurrentHashMap.newKeySet<String>()
    private val keyLocks = HashMap<String, KeyLock>()
    private val extractionSemaphore = Semaphore(permits = maxConcurrentJobs.coerceAtLeast(1))

    /** Main-thread-safe memory lookup. Never touches disk or network. */
    fun peek(videoUrl: String): VideoThumbnail? {
        val trimmed = videoUrl.trim()
        if (!VideoThumbnailPolicy.isAllowedUrl(trimmed, allowInsecureForTests)) return null
        return memoryCache[VideoThumbnailCacheKey.forUrl(trimmed)]
    }

    /**
     * Resolves a video card's thumbnail obeying [VideoThumbnailPolicy]: `imeta` always stays first,
     * and fallback extraction does zero work when pictures are off, Data Saver is active, or Tor
     * is required but not ready.
     */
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

    /**
     * Returns a cached thumbnail for [videoUrl] or fetches the first [maxFetchBytes] bytes and
     * extracts one locally (at most [maxConcurrentJobs] jobs at a time). Returns null quietly on
     * failure or when [canProceed] returns false.
     */
    suspend fun load(
        videoUrl: String,
        canProceed: () -> Boolean = { true }
    ): VideoThumbnail? {
        if (!canProceed()) return null
        val trimmed = videoUrl.trim()
        if (!VideoThumbnailPolicy.isAllowedUrl(trimmed, allowInsecureForTests)) return null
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
            val localSource: File = if (existingFullVideo.exists() && existingFullVideo.length() > 0L) {
                existingFullVideo
            } else {
                if (!canProceed()) return@withContext null
                val part = File(thumbDir, "$key.part.${System.nanoTime()}")
                partialFile = part
                when (fetchPrefix(url, part)) {
                    is FetchResult.Ok -> part
                    FetchResult.PermanentFailure -> {
                        rememberFailed(key)
                        return@withContext null
                    }
                    FetchResult.TransientFailure -> return@withContext null
                }
            }

            val extracted = frameExtractor.extract(localSource, maxWidthPx)
            if (extracted == null || extracted.jpegBytes.isEmpty()) {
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
            // Always clean up temporary partial video files; never keep 1.5 MB .part files around.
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
            val resp = call.execute()
            try {
                if (!resp.isSuccessful) {
                    val permanent = resp.code in 400..499 && resp.code != 408 && resp.code != 429
                    return@withContext if (permanent) FetchResult.PermanentFailure else FetchResult.TransientFailure
                }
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
                    // If the server ignored Range (200 OK full body or chunked stream), cancel immediately
                    // so OkHttp does not drain excess bytes trying to reuse the socket.
                    if (hitCap && declaredLength != maxFetchBytes) {
                        runCatching { call.cancel() }
                    }
                } finally {
                    runCatching { input.close() }
                }
            } finally {
                runCatching { resp.close() }
            }
            if (total <= 0L) FetchResult.PermanentFailure else FetchResult.Ok(total)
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

/** App-wide video thumbnail extractor and cache. */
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

    /**
     * True when media requests may proceed under the current Tor setting:
     * - Tor OFF and no active SOCKS route -> ready.
     * - Tor ON or SOCKS route active -> ready only once Arti is fully bootstrapped.
     */
    fun isTorRouteReady(
        torMode: TorMode = readTorMode(),
        socksActive: Boolean = readSocksActive(),
        proxyEnabled: Boolean = readProxyEnabled()
    ): Boolean {
        val torRequired = torMode == TorMode.ON || socksActive
        return if (torRequired) proxyEnabled else true
    }

    private fun readTorMode(): TorMode = try {
        TorPreferenceManager.modeFlow.value
    } catch (_: Throwable) {
        TorMode.OFF
    }

    private fun readSocksActive(): Boolean = try {
        ArtiTorManager.getInstance().currentSocksAddress() != null
    } catch (_: Throwable) {
        false
    }

    private fun readProxyEnabled(): Boolean = try {
        ArtiTorManager.getInstance().isProxyEnabled()
    } catch (_: Throwable) {
        false
    }

    /** Fast, main-thread-safe memory lookup. Never touches disk or network. */
    fun peek(videoUrl: String): VideoThumbnail? = sharedLoader?.peek(videoUrl)

    /**
     * Extracts or reads the cached thumbnail for [videoUrl] when the live loading rules allow it.
     * Returns null quietly on failure or when blocked by settings, Data Saver, or Tor readiness.
     */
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

    /** Drops cached thumbnails from memory and disk (panic wipe). */
    fun clear(context: Context) {
        sharedLoader?.clearMemory()
        runCatching {
            File(context.applicationContext.cacheDir, VideoThumbnailLoader.THUMB_DIR_NAME).deleteRecursively()
        }
    }
}
