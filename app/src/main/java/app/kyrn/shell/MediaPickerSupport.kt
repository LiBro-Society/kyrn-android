package app.kyrn.shell

import android.content.Context
import android.net.Uri
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.media.BlossomUploader
import app.kyrn.feed.media.PreparedMediaFile
import app.kyrn.feed.media.UploadResult
import app.kyrn.feed.media.UserBlossomServers
import app.kyrn.feed.media.VideoPrepPolicy
import app.kyrn.feed.media.VideoPrepResult
import app.kyrn.feed.media.VideoPreparer
import app.kyrn.feed.media.uploadFileWithThrowawayKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

internal sealed class PickedMediaSelection {
    data object Empty : PickedMediaSelection()
    data class Photos(val uris: List<Uri>) : PickedMediaSelection()
    data class Video(val uri: Uri, val droppedOthers: Boolean) : PickedMediaSelection()
}

internal object MediaPickerLogic {
    const val MAX_PHOTOS = 4

    fun classify(uris: List<Uri>, mimeLookup: (Uri) -> String?): PickedMediaSelection {
        if (uris.isEmpty()) return PickedMediaSelection.Empty
        val distinct = uris.distinct()
        val videos = ArrayList<Uri>()
        val photos = ArrayList<Uri>()
        for (uri in distinct) {
            if (VideoPrepPolicy.isVideoMime(mimeLookup(uri))) {
                videos += uri
            } else {
                photos += uri
            }
        }
        return if (videos.isNotEmpty()) {
            PickedMediaSelection.Video(
                uri = videos.first(),
                droppedOthers = videos.size > 1 || photos.isNotEmpty()
            )
        } else {
            PickedMediaSelection.Photos(photos.take(MAX_PHOTOS))
        }
    }

    fun resolveMime(context: Context, uri: Uri): String? =
        runCatching { context.applicationContext.contentResolver.getType(uri) }.getOrNull()

    fun formatPercentLabel(baseLabel: String, percent: Int?): String =
        if (percent != null && percent in 1..99) "$baseLabel $percent%" else baseLabel
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class VideoPrePrepSession(
    val uri: Uri,
    private val previewThumbnailUri: String?,
    context: Context,
    scope: CoroutineScope,
    prepareBlock: suspend (onProgress: (Int) -> Unit) -> VideoPrepResult = { cb ->
        VideoPreparer.prepare(context.applicationContext, uri, cb)
    }
) {
    private val discarded = AtomicBoolean(false)
    private val handedOffToQueue = AtomicBoolean(false)
    private val _progress = MutableStateFlow<Int?>(null)
    val progress: StateFlow<Int?> = _progress

    private val deferred: Deferred<VideoPrepResult> = scope.async(Dispatchers.IO) {
        val res = prepareBlock { pct -> _progress.value = pct }
        if (discarded.get() && !handedOffToQueue.get() && res is VideoPrepResult.Ok) {
            runCatching { res.media.file.delete() }
        }
        res
    }

    init {
        deferred.invokeOnCompletion { cause ->
            if (cause == null && discarded.get() && !handedOffToQueue.get()) {
                val res = runCatching { deferred.getCompleted() }.getOrNull()
                if (res is VideoPrepResult.Ok) {
                    runCatching { res.media.file.delete() }
                }
            }
        }
    }

    suspend fun awaitPrepared(): VideoPrepResult {
        if (discarded.get()) return VideoPrepResult.Failed("Video attachment was removed.")
        val result = deferred.await()
        if (discarded.get()) {
            if (result is VideoPrepResult.Ok && !handedOffToQueue.get()) {
                runCatching { result.media.file.delete() }
            }
            return VideoPrepResult.Failed("Video attachment was removed.")
        }
        return result
    }

    fun markHandedOffToQueue() {
        handedOffToQueue.set(true)
        discarded.set(true)
        VideoPreparer.deletePreviewThumbnail(previewThumbnailUri)
    }

    fun discard() {
        val alreadyDiscarded = discarded.getAndSet(true)
        if (!alreadyDiscarded) {
            VideoPreparer.deletePreviewThumbnail(previewThumbnailUri)
            if (deferred.isCompleted) {
                if (!handedOffToQueue.get()) {
                    val res = runCatching { deferred.getCompleted() }.getOrNull()
                    if (res is VideoPrepResult.Ok) {
                        runCatching { res.media.file.delete() }
                    }
                }
            } else {
                deferred.cancel()
            }
        }
    }
}

internal sealed class PrivateVideoUploadOutcome {
    data class Ok(val url: String) : PrivateVideoUploadOutcome()
    data class Failed(val reason: String?) : PrivateVideoUploadOutcome()
}

internal suspend fun uploadPreparedPrivateVideo(
    context: Context,
    prepared: PreparedMediaFile,
    onProgress: ((Int?) -> Unit)? = null
): PrivateVideoUploadOutcome {
    val app = context.applicationContext
    return withContext(Dispatchers.IO) {
        val ownPub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
        if (UserBlossomServers.cached().isEmpty() && !ownPub.isNullOrEmpty()) {
            runCatching { UserBlossomServers.refresh(app, ownPub) }
        }
        when (
            val uploadRes = uploadFileWithThrowawayKey(
                media = prepared,
                userServers = UserBlossomServers.cached()
            ) { media, servers, pub, priv ->
                BlossomUploader.uploadFileSuspend(app, media, servers, pub, priv, onProgress = onProgress)
            }
        ) {
            is UploadResult.Ok -> PrivateVideoUploadOutcome.Ok(uploadRes.url)
            is UploadResult.Failed -> PrivateVideoUploadOutcome.Failed(null)
        }
    }
}
