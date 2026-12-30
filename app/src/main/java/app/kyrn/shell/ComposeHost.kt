package app.kyrn.shell

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import app.kyrn.R
import app.kyrn.board.BoardService
import app.kyrn.board.BoardLimits
import app.kyrn.circles.CircleProtocol
import app.kyrn.circles.CircleService
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedActions
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.NearbyFeedService
import app.kyrn.feed.ProfileMetadata
import app.kyrn.feed.media.ExifStripper
import app.kyrn.feed.media.LocalPictureUris
import app.kyrn.feed.media.NoteMediaExtractor
import app.kyrn.feed.media.PhotoPostLogic
import app.kyrn.feed.media.PhotoPostQueue
import app.kyrn.feed.media.PreparedImage
import app.kyrn.feed.media.VideoPickPreview
import app.kyrn.feed.media.VideoPrepResult
import app.kyrn.feed.media.VideoPreparer
import app.kyrn.feed.media.VideoPreviewResult
import app.kyrn.ui.screens.compose.ComposeActions
import app.kyrn.ui.screens.compose.ComposeAudienceOption
import app.kyrn.ui.screens.compose.ComposeNote
import app.kyrn.ui.screens.compose.ComposeScreen
import app.kyrn.ui.screens.compose.ComposeUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.kyrn.feed.ui.PostMapping

object HomeSignals {
    var refreeze by mutableIntStateOf(0)
        private set

    fun requestRefreeze() {
        refreeze += 1
    }
}

object ComposeLogic {
    const val MAX_TEXT = 700
    const val MAX_PHOTO_INPUT_BYTES = 25L * 1024 * 1024

    fun note(
        pill: OfflinePill,
        radioState: NearbyRadioState = NearbyRadioState.READY
    ): ComposeNote = when {
        pill == OfflinePill.HIDDEN -> ComposeNote.None
        pill == OfflinePill.VIA_NEARBY -> ComposeNote.NearbyPhone
        radioState == NearbyRadioState.NOT_SUPPORTED -> ComposeNote.NotSupported
        radioState == NearbyRadioState.LOCATION_OFF -> ComposeNote.LocationOff
        radioState == NearbyRadioState.NEEDS_PERMISSION -> ComposeNote.NeedsPermission
        pill == OfflinePill.BLUETOOTH_OFF || radioState == NearbyRadioState.BLUETOOTH_OFF -> ComposeNote.BluetoothOff
        pill == OfflinePill.NEARBY_OFF || radioState == NearbyRadioState.STOPPED_BY_USER -> ComposeNote.NearbyOff
        else -> ComposeNote.Offline
    }

    enum class PostedToast { POSTED, HANDED_NEARBY, SAVED_OFFLINE, SAVED_NO_RADIO }

    fun postedToast(
        pill: OfflinePill,
        radioState: NearbyRadioState = NearbyRadioState.READY
    ): PostedToast = when {
        pill == OfflinePill.HIDDEN -> PostedToast.POSTED
        pill == OfflinePill.VIA_NEARBY -> PostedToast.HANDED_NEARBY
        radioState == NearbyRadioState.NOT_SUPPORTED -> PostedToast.SAVED_NO_RADIO
        pill == OfflinePill.BLUETOOTH_OFF || pill == OfflinePill.NEARBY_OFF -> PostedToast.SAVED_NO_RADIO
        else -> PostedToast.SAVED_OFFLINE
    }

    fun canPost(text: String, photoCount: Int, hasVideo: Boolean = false): Boolean =
        text.isNotBlank() || photoCount > 0 || hasVideo

    fun cleanText(text: String): String = NoteMediaExtractor.extract(text).text.ifBlank { text.trim() }

    fun shouldAlsoPostToBoard(
        online: Boolean,
        nearbyOn: Boolean,
        hasPhotos: Boolean,
        isReply: Boolean,
        text: String,
        ownPublicKeyHex: String?
    ): Boolean {
        if (online || !nearbyOn || hasPhotos || isReply) return false
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.toByteArray(Charsets.UTF_8).size > BoardLimits.MAX_CONTENT_BYTES) return false
        if (FeedKeys.isSecretKeyInput(trimmed, ownPublicKeyHex)) return false
        return true
    }

    fun shouldAlsoBroadcastNearby(
        online: Boolean,
        nearbyOn: Boolean,
        hasPhotos: Boolean,
        text: String,
        ownPublicKeyHex: String?
    ): Boolean {
        if (!nearbyOn || hasPhotos) return false
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.toByteArray(Charsets.UTF_8).size > NearbyFeedService.MAX_CONTENT_BYTES) return false
        if (FeedKeys.isSecretKeyInput(trimmed, ownPublicKeyHex)) return false
        return true
    }
}

private suspend fun readPicked(context: Context, uris: List<Uri>): List<PreparedImage> = withContext(Dispatchers.IO) {
    uris.mapNotNull { uri ->
        try {
            val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > ComposeLogic.MAX_PHOTO_INPUT_BYTES) return@use null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            bytes?.let { ExifStripper.prepare(it) }
        } catch (_: Exception) {
            null
        }
    }
}

@Composable
fun ComposeHost(nearbyOn: Boolean = false) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val account by FeedAccount.state.collectAsState()
    val ownJson by FeedAccount.ownProfileJson.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val acceptedCircles by CircleService.circles.collectAsState()
    val online = rememberIsOnline()
    val radioState by NearbyRadio.state.collectAsState()
    val nearbyGateway = rememberNearbyGateway(active = !online && radioState.isReady)
    val pill = ShellHints.pill(online = online, nearbyGateway = nearbyGateway, radioState = radioState)

    val replyToId = ShellNavigator.replyToPostId
    val initialText = ShellNavigator.composeInitialText
    val accountKey = account.publicKeyHex?.trim()?.lowercase().orEmpty()
    val replyTarget = remember(replyToId) { replyToId?.let { FeedNetwork.findPostById(context, it) } }
    var text by remember(replyToId, initialText, accountKey) { mutableStateOf(initialText.orEmpty()) }
    var photos by remember(accountKey) { mutableStateOf(listOf<Uri>()) }
    var pickedVideo by remember(accountKey) { mutableStateOf<VideoPickPreview?>(null) }
    var videoPrePrep by remember(accountKey) { mutableStateOf<VideoPrePrepSession?>(null) }
    var sendJob by remember(accountKey) { mutableStateOf<Job?>(null) }
    var pickSeq by remember(accountKey) { mutableIntStateOf(0) }
    var busy by remember(accountKey) { mutableStateOf(false) }
    var busyLabelBase by remember(accountKey) { mutableStateOf<String?>(null) }
    var uploadPct by remember(accountKey) { mutableStateOf<Int?>(null) }
    var selectedCircleId by remember(replyToId, accountKey) { mutableStateOf<String?>(null) }

    val prePrepProgress by (videoPrePrep?.progress?.collectAsState() ?: remember { mutableStateOf(null) })

    DisposableEffect(accountKey) {
        onDispose {
            sendJob?.cancel()
            videoPrePrep?.discard()
        }
    }

    val mediaExclusiveHint = context.getString(R.string.p5_media_exclusive_hint)
    val switchedPhotosHint = context.getString(R.string.p5_media_switched_photos)
    val preparingBase = context.getString(R.string.p5_video_preparing)
    val uploadingBase = context.getString(R.string.p5_video_uploading)
    val videoUploadFailed = context.getString(R.string.p5_video_upload_failed)
    val videoQueueFull = context.getString(R.string.p5_video_queue_full)

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(4)) { uris ->
        if (busy) return@rememberLauncherForActivityResult
        when (val selection = MediaPickerLogic.classify(uris) { MediaPickerLogic.resolveMime(context, it) }) {
            PickedMediaSelection.Empty -> Unit
            is PickedMediaSelection.Photos -> {
                pickSeq++
                val hadVideo = pickedVideo != null
                videoPrePrep?.discard()
                videoPrePrep = null
                pickedVideo = null
                LocalPictureUris.rememberPicked(selection.uris)
                photos = (photos + selection.uris).distinct().take(4)
                if (hadVideo) ShellToast.show(switchedPhotosHint)
            }
            is PickedMediaSelection.Video -> {
                val reqSeq = ++pickSeq
                val hadPhotos = photos.isNotEmpty()
                scope.launch {
                    when (val preview = VideoPreparer.inspectForPreview(context, selection.uri)) {
                        is VideoPreviewResult.Rejected -> {
                            if (pickSeq == reqSeq) ShellToast.show(preview.reason)
                        }
                        is VideoPreviewResult.Ok -> {
                            if (pickSeq != reqSeq || busy) {
                                VideoPreparer.deletePreviewThumbnail(preview.preview.thumbnailUri)
                                return@launch
                            }
                            photos = emptyList()
                            videoPrePrep?.discard()
                            pickedVideo = preview.preview
                            videoPrePrep = VideoPrePrepSession(
                                uri = selection.uri,
                                previewThumbnailUri = preview.preview.thumbnailUri,
                                context = context,
                                scope = scope
                            )
                            if (selection.droppedOthers || hadPhotos) {
                                ShellToast.show(mediaExclusiveHint)
                            }
                        }
                    }
                }
            }
        }
    }

    val pub = account.publicKeyHex ?: ""
    val meta = ownJson?.let { ProfileMetadata.parse(it) }
    val activeCircleId = selectedCircleId?.takeIf { id ->
        replyToId == null && acceptedCircles.any { it.circleId == id }
    }
    val publicAudienceLabel = context.getString(R.string.p5_compose_audience_public)
    val audienceOptions = remember(replyToId, acceptedCircles, profiles, meta, publicAudienceLabel) {
        if (replyToId != null || acceptedCircles.isEmpty()) {
            emptyList()
        } else {
            listOf(ComposeAudienceOption(circleId = null, label = publicAudienceLabel)) +
                acceptedCircles.map { circle ->
                    ComposeAudienceOption(
                        circleId = circle.circleId,
                        label = CircleService.displayNameFor(circle, profiles, meta?.shownName),
                        memberCount = circle.members.size
                    )
                }
        }
    }
    val posted = context.getString(R.string.p5_toast_posted)
    val handed = context.getString(R.string.p5_toast_posted_nearby)
    val saved = context.getString(R.string.p5_toast_posted_offline)
    val savedNoRadio = context.getString(R.string.p5_toast_posted_saved_no_radio)
    val mediaOffline = context.getString(R.string.p5_toast_media_offline)
    val circleMediaOnlineOnly = context.getString(R.string.p5_circles_toast_media_online_only)
    val circleTextTooLong = context.getString(R.string.p5_circles_toast_text_too_long)
    val circleSendFailed = context.getString(R.string.p5_circles_toast_send_failed)
    val photoUploadFailed = context.getString(R.string.p5_photo_upload_failed)
    val signFailed = context.getString(R.string.p5_toast_could_not_sign)

    val activePct = if (busy && busyLabelBase == preparingBase) prePrepProgress else uploadPct
    val effectiveBusyLabel = if (busy && busyLabelBase != null) {
        MediaPickerLogic.formatPercentLabel(busyLabelBase!!, activePct)
    } else {
        null
    }

    Box(Modifier.fillMaxSize()) {
        ComposeScreen(
            modifier = Modifier.statusBarsPadding().navigationBarsPadding().imePadding(),
            state = ComposeUiState(
                avatarPubkey = pub,
                avatarName = meta?.shownName,
                avatarUrl = PostMapping.httpsUrlOrNull(meta?.picture),
                text = text,
                note = ComposeLogic.note(pill, radioState),
                photos = photos.map { it.toString() },
                hasVideo = pickedVideo != null,
                videoThumbnailUrl = pickedVideo?.thumbnailUri,
                videoDuration = pickedVideo?.formattedDuration,
                statusLabel = effectiveBusyLabel,
                statusProgress = activePct?.let { it / 100f },
                canCancelSend = sendJob?.isActive == true && pickedVideo != null,
                audienceOptions = audienceOptions,
                selectedCircleId = activeCircleId,
                busy = busy
            ),
            on = ComposeActions(
                onCancel = {
                    sendJob?.cancel()
                    videoPrePrep?.discard()
                    videoPrePrep = null
                    ShellNavigator.handleBack { false }
                },
                onCancelSend = {
                    sendJob?.cancel()
                },
                onSelectAudience = { circleId ->
                    selectedCircleId = circleId
                    if (circleId == null && text.length > ComposeLogic.MAX_TEXT) {
                        text = text.take(ComposeLogic.MAX_TEXT)
                    }
                },
                onFixRadio = { NearbyRadio.onFix?.invoke() },
                onTextChange = {
                    val mediaCount = if (pickedVideo != null) 1 else photos.size
                    val maxLen = if (activeCircleId != null) {
                        CircleProtocol.maxCaptionChars(mediaCount)
                    } else {
                        ComposeLogic.MAX_TEXT
                    }
                    val (safe, warn) = FeedKeys.guardPublicInput(it, account.publicKeyHex)
                    if (warn != null) {
                        text = ""
                        ShellToast.show(warn)
                    } else if (safe.length <= maxLen || safe.length < text.length) {
                        text = safe
                    }
                },
                onAddPhoto = {
                    if (activeCircleId != null && !online) {
                        ShellToast.show(circleMediaOnlineOnly)
                    } else {
                        if (!online) ShellToast.show(mediaOffline)
                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                    }
                },
                onRemovePhoto = { url -> photos = photos.filterNot { it.toString() == url } },
                onRemoveVideo = {
                    pickSeq++
                    videoPrePrep?.discard()
                    videoPrePrep = null
                    pickedVideo = null
                },
                onPost = {
                    val hasVideo = pickedVideo != null
                    if (!busy && ComposeLogic.canPost(text, photos.size, hasVideo)) {
                        busy = true
                        busyLabelBase = if (hasVideo) preparingBase else null
                        uploadPct = null
                        val hasPhotos = photos.isNotEmpty()
                        val postText = text
                        val isReply = replyToId != null
                        val targetCircleId = activeCircleId
                        val mediaCount = if (hasVideo) 1 else photos.size
                        val currentPrePrep = videoPrePrep
                        val currentVideo = pickedVideo
                        val expectedPub = account.publicKeyHex?.trim()?.lowercase()
                        val actionGen = FeedActions.currentGeneration()
                        lateinit var jobRef: Job
                        jobRef = scope.launch {
                            try {
                                if (targetCircleId != null) {
                                    if ((hasPhotos || hasVideo) && !online) {
                                        ShellToast.show(circleMediaOnlineOnly)
                                        return@launch
                                    }
                                    if (postText.trim().length > CircleProtocol.maxCaptionChars(mediaCount)) {
                                        ShellToast.show(circleTextTooLong)
                                        return@launch
                                    }
                                    val uploadedUrls: List<String>? = when {
                                        hasVideo && currentVideo != null -> {
                                            val session = currentPrePrep ?: VideoPrePrepSession(
                                                uri = currentVideo.uri,
                                                previewThumbnailUri = currentVideo.thumbnailUri,
                                                context = context,
                                                scope = scope
                                            ).also { videoPrePrep = it }
                                            val prepRes = session.awaitPrepared()
                                            if (!FeedActions.isStillCurrent(actionGen, expectedPub)) return@launch
                                            when (prepRes) {
                                                is VideoPrepResult.Failed -> {
                                                    videoPrePrep = null
                                                    ShellToast.show(prepRes.reason)
                                                    return@launch
                                                }
                                                is VideoPrepResult.Ok -> {
                                                    busyLabelBase = uploadingBase
                                                    uploadPct = null
                                                    when (
                                                        val up = uploadPreparedPrivateVideo(context, prepRes.media) { pct ->
                                                            uploadPct = pct
                                                        }
                                                    ) {
                                                        is PrivateVideoUploadOutcome.Ok -> listOf(up.url)
                                                        is PrivateVideoUploadOutcome.Failed -> {
                                                            ShellToast.show(up.reason ?: videoUploadFailed)
                                                            return@launch
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        hasPhotos -> uploadCirclePhotos(context, photos)
                                        else -> emptyList()
                                    }
                                    if (!FeedActions.isStillCurrent(actionGen, expectedPub)) return@launch
                                    if (uploadedUrls == null) {
                                        ShellToast.show(photoUploadFailed)
                                        return@launch
                                    }
                                    val sent = withContext(Dispatchers.IO) {
                                        CircleService.sendPost(context, targetCircleId, postText, uploadedUrls)
                                    }
                                    if (sent != null) {
                                        videoPrePrep?.discard()
                                        videoPrePrep = null
                                        val targetName = audienceOptions
                                            .firstOrNull { it.circleId == targetCircleId }
                                            ?.label
                                            .orEmpty()
                                        val toast = when {
                                            online -> context.getString(R.string.p5_circles_toast_sent, targetName)
                                            radioState.isReady -> context.getString(R.string.p5_circles_toast_sent_offline, targetName)
                                            else -> context.getString(R.string.p5_circles_toast_sent_saved_no_radio, targetName)
                                        }
                                        ShellToast.show(toast)
                                        ShellNavigator.closeOverlay()
                                    } else {
                                        ShellToast.show(circleSendFailed)
                                    }
                                    return@launch
                                }
                                val ok = if (!hasPhotos && !hasVideo) {
                                    val appContext = context.applicationContext
                                    val signedEvent = FeedActions.run {
                                        if (!FeedActions.isStillCurrent(actionGen, expectedPub)) null
                                        else FeedNetwork.publishNoteReturningEvent(
                                            appContext, postText, replyTarget,
                                            expectedGeneration = actionGen,
                                            expectedPub = expectedPub
                                        )
                                    }
                                    if (signedEvent != null) {
                                        val effectiveNearbyOn = nearbyOn &&
                                            !app.kyrn.service.SyncForegroundService.userStoppedNearby
                                        val mirrorBoard = ComposeLogic.shouldAlsoPostToBoard(
                                            online = online,
                                            nearbyOn = effectiveNearbyOn,
                                            hasPhotos = false,
                                            isReply = isReply,
                                            text = postText,
                                            ownPublicKeyHex = account.publicKeyHex
                                        )
                                        val broadcastNearby = ComposeLogic.shouldAlsoBroadcastNearby(
                                            online = online,
                                            nearbyOn = effectiveNearbyOn,
                                            hasPhotos = false,
                                            text = postText,
                                            ownPublicKeyHex = account.publicKeyHex
                                        )
                                        if (mirrorBoard || broadcastNearby) {
                                            FeedActions.background {
                                                if (!FeedActions.isStillCurrent(actionGen, expectedPub)) return@background
                                                if (broadcastNearby) {
                                                    val sentSigned = runCatching {
                                                        NearbyFeedService.tryGetShared()?.broadcastEvent(signedEvent) == true
                                                    }.getOrDefault(false)
                                                    if (!online && sentSigned && FeedActions.isStillCurrent(actionGen, expectedPub)) {
                                                        runCatching { FeedNetwork.ingestNearbyPost(appContext, signedEvent) }
                                                    }
                                                }
                                                if (mirrorBoard) {
                                                    runCatching { BoardService.tryGetShared()?.post(postText) }
                                                }
                                            }
                                        }
                                    }
                                    signedEvent != null
                                } else if (hasVideo && currentVideo != null) {
                                    val session = currentPrePrep ?: VideoPrePrepSession(
                                        uri = currentVideo.uri,
                                        previewThumbnailUri = currentVideo.thumbnailUri,
                                        context = context,
                                        scope = scope
                                    ).also { videoPrePrep = it }
                                    val prepRes = session.awaitPrepared()
                                    if (!FeedActions.isStillCurrent(actionGen, expectedPub)) return@launch
                                    when (prepRes) {
                                        is VideoPrepResult.Failed -> {
                                            videoPrePrep = null
                                            ShellToast.show(prepRes.reason)
                                            return@launch
                                        }
                                        is VideoPrepResult.Ok -> {
                                            val enqueued = PhotoPostQueue.enqueueVideo(
                                                context = context,
                                                text = postText,
                                                reply = replyTarget?.let { PhotoPostLogic.ReplyRef(it.id, it.pubkey, it.rootId ?: it.id) },
                                                media = prepRes.media,
                                                expectedAuthorPubkey = expectedPub
                                            )
                                            if (enqueued == null) {
                                                ShellToast.show(videoQueueFull)
                                                return@launch
                                            }
                                            session.markHandedOffToQueue()
                                            videoPrePrep = null
                                            true
                                        }
                                    }
                                } else {
                                    val images = readPicked(context, photos)
                                    if (images.isEmpty() || !FeedActions.isStillCurrent(actionGen, expectedPub)) {
                                        false
                                    } else {
                                        PhotoPostQueue.enqueue(
                                            context = context,
                                            text = postText,
                                            reply = replyTarget?.let { PhotoPostLogic.ReplyRef(it.id, it.pubkey, it.rootId ?: it.id) },
                                            images = images,
                                            expectedAuthorPubkey = expectedPub
                                        ) != null
                                    }
                                }
                                if (ok) {
                                    HomeSignals.requestRefreeze()
                                    ShellToast.show(
                                        if ((hasPhotos || hasVideo) && !online) {
                                            mediaOffline
                                        } else {
                                            when (ComposeLogic.postedToast(pill, radioState)) {
                                                ComposeLogic.PostedToast.POSTED -> posted
                                                ComposeLogic.PostedToast.HANDED_NEARBY -> handed
                                                ComposeLogic.PostedToast.SAVED_OFFLINE -> saved
                                                ComposeLogic.PostedToast.SAVED_NO_RADIO -> savedNoRadio
                                            }
                                        }
                                    )
                                    ShellNavigator.closeOverlay()
                                } else {
                                    ShellToast.show(signFailed)
                                }
                            } finally {
                                if (sendJob === jobRef) {
                                    busy = false
                                    busyLabelBase = null
                                    uploadPct = null
                                    sendJob = null
                                }
                            }
                        }
                        sendJob = jobRef
                    }
                }
            )
        )
    }
}
