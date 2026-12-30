package app.kyrn.feed.media

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4OrientationData
import androidx.media3.container.Mp4TimestampData
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.InAppMp4Muxer
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

object VideoPrepPolicy {
    const val MAX_INPUT_BYTES: Long = 250L * 1024 * 1024
    const val MAX_OUTPUT_BYTES: Long = 25L * 1024 * 1024
    const val FAST_REMUX_MAX_BYTES: Long = 10L * 1024 * 1024
    const val MAX_DURATION_SECONDS: Int = 180
    const val MAX_SHORT_SIDE_PX: Int = 720
    const val MAX_LONG_SIDE_PX: Int = 1920
    const val TRANSFORM_TIMEOUT_MS: Long = 180_000L
    const val POSTER_MAX_WIDTH_PX: Int = 720
    const val DEFAULT_VIDEO_BITRATE_BPS: Int = 2_200_000
    const val MIN_VIDEO_BITRATE_BPS: Int = 650_000
    private const val AUDIO_AND_CONTAINER_BPS: Long = 128_000L

    private val ALLOWED_INPUT_MIMES = setOf(
        "video/mp4",
        "video/quicktime",
        "video/webm",
        "video/x-m4v",
        "video/3gpp",
        "video/3gpp2",
        "video/mpeg",
        "video/x-matroska"
    )

    fun isAllowedInputScheme(scheme: String?): Boolean =
        scheme != null && scheme.equals("content", ignoreCase = true)

    fun isAllowedMime(mime: String?): Boolean {
        val norm = mime?.trim()?.lowercase()?.substringBefore(';')?.trim() ?: return false
        return norm in ALLOWED_INPUT_MIMES
    }

    fun isVideoMime(mime: String?): Boolean {
        val norm = mime?.trim()?.lowercase()?.substringBefore(';')?.trim() ?: return false
        return norm.startsWith("video/")
    }

    fun validateInput(
        sizeBytes: Long?,
        durationMs: Long?,
        width: Int?,
        height: Int?
    ): String? {
        if (sizeBytes == null || sizeBytes <= 0L) return "Couldn’t verify video file size."
        if (sizeBytes > MAX_INPUT_BYTES) {
            return "Video is too large to prepare (max 250 MB)."
        }
        if (durationMs == null || durationMs <= 0L) return "Couldn’t read video duration."
        if (durationMs > MAX_DURATION_SECONDS * 1000L + 999L) {
            return "Videos can be up to 3 minutes long — trim it and try again."
        }
        if (width == null || height == null || width <= 0 || height <= 0) {
            return "Unsupported video format."
        }
        return null
    }

    fun canFastRemux(
        sizeBytes: Long?,
        width: Int?,
        height: Int?,
        videoTrackMime: String?,
        audioTrackMime: String?,
        videoTrackCount: Int = 1,
        audioTrackCount: Int = if (audioTrackMime != null) 1 else 0,
        otherTrackCount: Int = 0
    ): Boolean {
        if (sizeBytes == null || sizeBytes <= 0L || sizeBytes > FAST_REMUX_MAX_BYTES) return false
        if (width == null || height == null || width <= 0 || height <= 0) return false
        if (minOf(width, height) > MAX_SHORT_SIDE_PX || maxOf(width, height) > MAX_LONG_SIDE_PX) return false
        if (videoTrackCount != 1 || audioTrackCount > 1 || otherTrackCount > 0) return false
        val vMime = videoTrackMime?.trim()?.lowercase() ?: return false
        if (vMime != MimeTypes.VIDEO_H264) return false
        val aMime = audioTrackMime?.trim()?.lowercase()
        return aMime == null || aMime == MimeTypes.AUDIO_AAC
    }

    fun targetShortSide(width: Int, height: Int): Int? {
        if (width <= 0 || height <= 0) return null
        val shortSide = minOf(width, height)
        val longSide = maxOf(width, height)
        val longCapShort = if (longSide > MAX_LONG_SIDE_PX) {
            ((shortSide.toLong() * MAX_LONG_SIDE_PX) / longSide).toInt().coerceAtLeast(16)
        } else {
            shortSide
        }
        val capped = minOf(shortSide, MAX_SHORT_SIDE_PX, longCapShort)
        return capped.takeIf { it < shortSide }
    }

    fun targetVideoBitrateBps(durationSeconds: Int, maxBytes: Long = MAX_OUTPUT_BYTES): Int {
        val safeDuration = durationSeconds.coerceIn(1, MAX_DURATION_SECONDS).toLong()
        val usableBytes = (maxBytes * 88L) / 100L
        val totalBps = (usableBytes * 8L) / safeDuration
        val videoBps = (totalBps - AUDIO_AND_CONTAINER_BPS).coerceIn(
            MIN_VIDEO_BITRATE_BPS.toLong(),
            DEFAULT_VIDEO_BITRATE_BPS.toLong()
        )
        return videoBps.toInt()
    }

    fun buildVideoImetaTag(
        url: String,
        mime: String,
        sha256: String,
        sizeBytes: Long? = null,
        durationSeconds: Int? = null,
        width: Int? = null,
        height: Int? = null,
        posterUrl: String? = null
    ): List<String> {
        val fields = mutableListOf(
            "imeta",
            "url ${url.trim()}",
            "m ${mime.trim().lowercase()}",
            "x ${sha256.trim().lowercase()}"
        )
        if (sizeBytes != null && sizeBytes > 0L) {
            fields += "size $sizeBytes"
        }
        if (width != null && height != null && width > 0 && height > 0) {
            fields += "dim ${width}x${height}"
        }
        if (durationSeconds != null && durationSeconds >= 0) {
            fields += "duration $durationSeconds"
        }
        val cleanPoster = posterUrl?.trim()?.takeIf { BlossomUploader.validateUploadedUrl(it) != null }
        if (cleanPoster != null) {
            fields += "image $cleanPoster"
        }
        return fields
    }
}

data class VideoPickPreview(
    val uri: Uri,
    val thumbnailUri: String?,
    val durationSeconds: Int?,
    val formattedDuration: String?
)

sealed class VideoPreviewResult {
    data class Ok(val preview: VideoPickPreview) : VideoPreviewResult()
    data class Rejected(val reason: String) : VideoPreviewResult()
}

sealed class VideoPrepResult {
    data class Ok(val media: PreparedMediaFile) : VideoPrepResult()
    data class Failed(val reason: String) : VideoPrepResult()
}

@OptIn(markerClass = [UnstableApi::class])
object VideoPreparer {
    internal const val SCRATCH_DIR_NAME = "video_prep"
    private const val THUMBS_SUBDIR = "thumbs"
    private val transformSemaphore = Semaphore(permits = 1)

    private fun scratchDir(context: Context): File =
        File(context.applicationContext.cacheDir, SCRATCH_DIR_NAME).apply { mkdirs() }

    private fun thumbsDir(context: Context): File =
        File(scratchDir(context), THUMBS_SUBDIR).apply { mkdirs() }

    fun deletePreviewThumbnail(thumbnailUri: String?) {
        val raw = thumbnailUri?.trim()?.takeIf { it.startsWith("file://", ignoreCase = true) } ?: return
        runCatching {
            val file = File(Uri.parse(raw).path ?: return)
            if (file.name.startsWith("prev_") && file.name.endsWith(".jpg")) {
                file.delete()
            }
        }
    }

    fun clearScratch(context: Context) {
        runCatching { File(context.applicationContext.cacheDir, SCRATCH_DIR_NAME).deleteRecursively() }
    }

    suspend fun inspectForPreview(context: Context, uri: Uri): VideoPreviewResult =
        withContext(Dispatchers.IO) {
            if (!VideoPrepPolicy.isAllowedInputScheme(uri.scheme)) {
                return@withContext VideoPreviewResult.Rejected("Unsupported video source.")
            }
            val app = context.applicationContext
            val mime = runCatching { app.contentResolver.getType(uri) }.getOrNull()
            if (mime != null && !VideoPrepPolicy.isAllowedMime(mime)) {
                return@withContext VideoPreviewResult.Rejected("Unsupported video format.")
            }
            val declaredSize = runCatching {
                app.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length.takeIf { l -> l >= 0L } }
            }.getOrNull()
            val retriever = MediaMetadataRetriever()
            try {
                app.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    val statSize = pfd.statSize.takeIf { it >= 0L }
                    val effectiveSize = listOfNotNull(declaredSize, statSize).maxOrNull()
                    retriever.setDataSource(pfd.fileDescriptor)
                    val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
                    if (!hasVideo.equals("yes", ignoreCase = true)) {
                        return@withContext VideoPreviewResult.Rejected("Selected file has no video track.")
                    }
                    val durationMs = retriever
                        .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull()
                    val rawW = retriever
                        .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                        ?.toIntOrNull()
                    val rawH = retriever
                        .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                        ?.toIntOrNull()
                    VideoPrepPolicy.validateInput(effectiveSize, durationMs, rawW, rawH)?.let { err ->
                        return@withContext VideoPreviewResult.Rejected(err)
                    }
                    val durationSec = durationMs?.let(::durationMsToSeconds)
                    val thumbUri = extractPreviewThumbUri(app, retriever, durationMs)
                    VideoPreviewResult.Ok(
                        VideoPickPreview(
                            uri = uri,
                            thumbnailUri = thumbUri,
                            durationSeconds = durationSec,
                            formattedDuration = formatVideoDuration(durationSec)
                        )
                    )
                } ?: VideoPreviewResult.Rejected("Couldn’t open the selected video.")
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                VideoPreviewResult.Rejected("Couldn’t read the selected video.")
            } finally {
                runCatching { retriever.release() }
            }
        }

    suspend fun prepare(
        context: Context,
        uri: Uri,
        onProgress: ((Int) -> Unit)? = null
    ): VideoPrepResult {
        val app = context.applicationContext
        if (!VideoPrepPolicy.isAllowedInputScheme(uri.scheme)) {
            return VideoPrepResult.Failed("Unsupported video source.")
        }
        val probe = withContext(Dispatchers.IO) { probeSource(app, uri) }
        if (probe.error != null) {
            return VideoPrepResult.Failed(probe.error)
        }
        val outFile = withContext(Dispatchers.IO) {
            File(scratchDir(app), "vid_${UUID.randomUUID()}.mp4")
        }
        val durationSec = probe.durationSeconds ?: 10
        val fastRemux = VideoPrepPolicy.canFastRemux(
            sizeBytes = probe.sizeBytes,
            width = probe.width,
            height = probe.height,
            videoTrackMime = probe.videoTrackMime,
            audioTrackMime = probe.audioTrackMime,
            videoTrackCount = probe.videoTrackCount,
            audioTrackCount = probe.audioTrackCount,
            otherTrackCount = probe.otherTrackCount
        )
        val bitrate = if (fastRemux) null else VideoPrepPolicy.targetVideoBitrateBps(durationSec)
        val shortSideCap = if (fastRemux) {
            null
        } else if (probe.width != null && probe.height != null) {
            VideoPrepPolicy.targetShortSide(probe.width, probe.height)
        } else {
            VideoPrepPolicy.MAX_SHORT_SIDE_PX
        }

        var handoff = false
        try {
            val exportError = transformSemaphore.withPermit {
                val timedOut = withTimeoutOrNull(VideoPrepPolicy.TRANSFORM_TIMEOUT_MS) {
                    runMedia3Transform(
                        app = app,
                        uri = uri,
                        outFile = outFile,
                        targetBitrateBps = bitrate,
                        targetShortSidePx = shortSideCap,
                        fastRemux = fastRemux,
                        onProgress = onProgress
                    ) ?: ""
                }
                when {
                    timedOut == null -> "Video preparation timed out. Try a shorter clip."
                    timedOut.isNotEmpty() -> timedOut
                    else -> null
                }
            }
            if (exportError != null) {
                return VideoPrepResult.Failed(exportError)
            }

            return withContext(Dispatchers.IO) {
                coroutineContext.ensureActive()
                if (!outFile.isFile || outFile.length() <= 0L) {
                    return@withContext VideoPrepResult.Failed("Couldn’t prepare video.")
                }
                if (outFile.length() > VideoPrepPolicy.MAX_OUTPUT_BYTES) {
                    return@withContext VideoPrepResult.Failed("Video is still over 25 MB after compression. Try a shorter clip.")
                }
                val sha256 = ExifStripper.sha256Hex(outFile)
                coroutineContext.ensureActive()
                val extracted = AndroidVideoFrameExtractor.extract(
                    localVideoFile = outFile,
                    maxWidthPx = VideoPrepPolicy.POSTER_MAX_WIDTH_PX
                )
                coroutineContext.ensureActive()
                val posterJpeg = extracted?.jpegBytes?.takeIf { it.isNotEmpty() }?.let { bytes ->
                    PreparedImage(bytes = bytes, mime = "image/jpeg", sha256 = ExifStripper.sha256Hex(bytes))
                }
                val outDims = readDisplayDimensions(outFile)
                val finalDuration = extracted?.durationSeconds ?: probe.durationSeconds
                val prepared = PreparedMediaFile(
                    file = outFile,
                    mime = "video/mp4",
                    sha256 = sha256,
                    sizeBytes = outFile.length(),
                    durationSeconds = finalDuration,
                    width = outDims?.first ?: probe.width,
                    height = outDims?.second ?: probe.height,
                    posterJpeg = posterJpeg
                )
                handoff = true
                VideoPrepResult.Ok(prepared)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return VideoPrepResult.Failed("Couldn’t prepare video.")
        } finally {
            if (!handoff) {
                runCatching { outFile.delete() }
            }
        }
    }

    private data class SourceProbe(
        val sizeBytes: Long? = null,
        val durationSeconds: Int? = null,
        val width: Int? = null,
        val height: Int? = null,
        val videoTrackMime: String? = null,
        val audioTrackMime: String? = null,
        val videoTrackCount: Int = 0,
        val audioTrackCount: Int = 0,
        val otherTrackCount: Int = 0,
        val error: String? = null
    )

    private data class TrackInfo(
        val videoMime: String? = null,
        val audioMime: String? = null,
        val videoCount: Int = 0,
        val audioCount: Int = 0,
        val otherCount: Int = 0
    )

    private fun probeTrackMimes(app: Context, uri: Uri): TrackInfo {
        val extractor = MediaExtractor()
        return try {
            app.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                extractor.setDataSource(pfd.fileDescriptor)
                var videoMime: String? = null
                var audioMime: String? = null
                var videoCount = 0
                var audioCount = 0
                var otherCount = 0
                for (i in 0 until extractor.trackCount) {
                    val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                    if (mime == null) {
                        otherCount++
                        continue
                    }
                    if (mime.startsWith("video/", ignoreCase = true)) {
                        videoCount++
                        if (videoMime == null) videoMime = mime
                    } else if (mime.startsWith("audio/", ignoreCase = true)) {
                        audioCount++
                        if (audioMime == null) audioMime = mime
                    } else {
                        otherCount++
                    }
                }
                TrackInfo(videoMime, audioMime, videoCount, audioCount, otherCount)
            } ?: TrackInfo()
        } catch (_: Throwable) {
            TrackInfo()
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun probeSource(app: Context, uri: Uri): SourceProbe {
        val mime = runCatching { app.contentResolver.getType(uri) }.getOrNull()
        if (mime != null && !VideoPrepPolicy.isAllowedMime(mime)) {
            return SourceProbe(error = "Unsupported video format.")
        }
        val declaredSize = runCatching {
            app.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length.takeIf { l -> l >= 0L } }
        }.getOrNull()
        val retriever = MediaMetadataRetriever()
        return try {
            app.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val statSize = pfd.statSize.takeIf { it >= 0L }
                val effectiveSize = listOfNotNull(declaredSize, statSize).maxOrNull()
                retriever.setDataSource(pfd.fileDescriptor)
                val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
                if (!hasVideo.equals("yes", ignoreCase = true)) {
                    return SourceProbe(error = "Selected file has no video track.")
                }
                val durationMs = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                val rawW = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull()
                val rawH = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull()
                val rot = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
                val err = VideoPrepPolicy.validateInput(effectiveSize, durationMs, rawW, rawH)
                if (err != null) return SourceProbe(error = err)
                val (dispW, dispH) = if (rawW != null && rawH != null && (rot == 90 || rot == 270)) {
                    rawH to rawW
                } else {
                    rawW to rawH
                }
                val tracks = probeTrackMimes(app, uri)
                SourceProbe(
                    sizeBytes = effectiveSize,
                    durationSeconds = durationMs?.let(::durationMsToSeconds),
                    width = dispW,
                    height = dispH,
                    videoTrackMime = tracks.videoMime,
                    audioTrackMime = tracks.audioMime,
                    videoTrackCount = tracks.videoCount,
                    audioTrackCount = tracks.audioCount,
                    otherTrackCount = tracks.otherCount
                )
            } ?: SourceProbe(error = "Couldn’t open the selected video.")
        } catch (_: Throwable) {
            SourceProbe(error = "Couldn’t read the selected video.")
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun readDisplayDimensions(file: File): Pair<Int, Int>? {
        val retriever = MediaMetadataRetriever()
        return try {
            file.inputStream().use { fis ->
                retriever.setDataSource(fis.fd)
                val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
                    ?: return null
                val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
                    ?: return null
                val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
                    ?: 0
                if (w <= 0 || h <= 0) null
                else if (rot == 90 || rot == 270) h to w
                else w to h
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractPreviewThumbUri(
        app: Context,
        retriever: MediaMetadataRetriever,
        durationMs: Long?
    ): String? {
        var bmp: android.graphics.Bitmap? = null
        return try {
            val timeUs = if (durationMs != null && durationMs >= 1_000L) 1_000_000L else 0L
            bmp = runCatching {
                retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480)
            }.getOrNull() ?: runCatching {
                retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480)
            }.getOrNull() ?: return null
            val out = File(thumbsDir(app), "prev_${UUID.randomUUID()}.jpg")
            out.outputStream().use { fos ->
                if (!bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, fos)) {
                    runCatching { out.delete() }
                    return null
                }
            }
            localFileUri(out)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { bmp?.recycle() }
        }
    }

    private suspend fun runMedia3Transform(
        app: Context,
        uri: Uri,
        outFile: File,
        targetBitrateBps: Int?,
        targetShortSidePx: Int?,
        fastRemux: Boolean,
        onProgress: ((Int) -> Unit)?
    ): String? = suspendCancellableCoroutine { cont ->
        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.post {
            if (!cont.isActive) return@post
            try {
                val muxerFactory = InAppMp4Muxer.Factory(
                    InAppMp4Muxer.MetadataProvider { entries ->
                        entries.removeAll { it !is Mp4OrientationData }
                        entries.add(Mp4TimestampData(0L, 0L))
                    }
                )
                val videoEffects = mutableListOf<Effect>()
                if (targetShortSidePx != null) {
                    videoEffects += Presentation.createForShortSide(targetShortSidePx)
                }
                val editedItem = EditedMediaItem.Builder(MediaItem.fromUri(uri))
                    .apply {
                        if (videoEffects.isNotEmpty()) {
                            setEffects(Effects( emptyList(), videoEffects))
                        }
                    }
                    .build()

                val progressHolder = ProgressHolder()
                var progressPoll: Runnable? = null

                val builder = Transformer.Builder(app)
                    .setLooper(Looper.getMainLooper())
                    .setMuxerFactory(muxerFactory)

                if (!fastRemux) {
                    val encoderFactory = DefaultEncoderFactory.Builder(app)
                        .apply {
                            if (targetBitrateBps != null) {
                                setRequestedVideoEncoderSettings(
                                    VideoEncoderSettings.Builder()
                                        .setBitrate(targetBitrateBps)
                                        .build()
                                )
                            }
                        }
                        .setEnableFallback(true)
                        .build()
                    builder
                        .setVideoMimeType(MimeTypes.VIDEO_H264)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .setEncoderFactory(encoderFactory)
                }

                val transformer = builder
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            progressPoll?.let { mainHandler.removeCallbacks(it) }
                            onProgress?.invoke(100)
                            if (cont.isActive) cont.resume(null)
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            progressPoll?.let { mainHandler.removeCallbacks(it) }
                            if (cont.isActive) cont.resume("Couldn’t prepare video. Try a different clip.")
                        }
                    })
                    .build()

                if (onProgress != null) {
                    var lastReported = -1
                    val poll = object : Runnable {
                        override fun run() {
                            if (!cont.isActive) return
                            val state = transformer.getProgress(progressHolder)
                            if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                                val pct = progressHolder.progress.coerceIn(0, 99)
                                if (pct != lastReported) {
                                    lastReported = pct
                                    onProgress(pct)
                                }
                            }
                            mainHandler.postDelayed(this, 150L)
                        }
                    }
                    progressPoll = poll
                    mainHandler.postDelayed(poll, 150L)
                }

                cont.invokeOnCancellation {
                    mainHandler.post {
                        progressPoll?.let { mainHandler.removeCallbacks(it) }
                        runCatching { transformer.cancel() }
                        runCatching { outFile.delete() }
                    }
                }
                transformer.start(editedItem, outFile.absolutePath)
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume("Couldn’t prepare video.")
            }
        }
    }
}
