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
import app.kyrn.ui.screens.compose.ComposeActions
import app.kyrn.ui.screens.compose.ComposeAudienceOption
import app.kyrn.ui.screens.compose.ComposeNote
import app.kyrn.ui.screens.compose.ComposeScreen
import app.kyrn.ui.screens.compose.ComposeUiState
import kotlinx.coroutines.Dispatchers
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

    fun note(pill: OfflinePill): ComposeNote = when (pill) {
        OfflinePill.HIDDEN -> ComposeNote.None
        OfflinePill.VIA_NEARBY -> ComposeNote.NearbyPhone
        OfflinePill.OFFLINE -> ComposeNote.Offline
    }

    enum class PostedToast { POSTED, HANDED_NEARBY, SAVED_OFFLINE }

    fun postedToast(pill: OfflinePill): PostedToast = when (pill) {
        OfflinePill.HIDDEN -> PostedToast.POSTED
        OfflinePill.VIA_NEARBY -> PostedToast.HANDED_NEARBY
        OfflinePill.OFFLINE -> PostedToast.SAVED_OFFLINE
    }

    fun canPost(text: String, photoCount: Int): Boolean = text.isNotBlank() || photoCount > 0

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
    val nearbyGateway = rememberNearbyGateway(active = !online)
    val pill = ShellHints.pill(online, nearbyGateway)

    val replyToId = ShellNavigator.replyToPostId
    val initialText = ShellNavigator.composeInitialText
    val replyTarget = remember(replyToId) { replyToId?.let { FeedNetwork.findPostById(context, it) } }
    var text by remember(replyToId, initialText) { mutableStateOf(initialText.orEmpty()) }
    var photos by remember { mutableStateOf(listOf<Uri>()) }
    var busy by remember { mutableStateOf(false) }
    var selectedCircleId by remember(replyToId) { mutableStateOf<String?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(4)) { uris ->
        LocalPictureUris.rememberPicked(uris)
        photos = (photos + uris).distinct().take(4)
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
    val photosOffline = context.getString(R.string.p5_toast_photos_offline)
    val circlePhotosOnlineOnly = context.getString(R.string.p5_circles_toast_photos_online_only)
    val circleTextTooLong = context.getString(R.string.p5_circles_toast_text_too_long)
    val circleSendFailed = context.getString(R.string.p5_circles_toast_send_failed)
    val photoUploadFailed = context.getString(R.string.p5_photo_upload_failed)
    val signFailed = context.getString(R.string.p5_toast_could_not_sign)

    Box(Modifier.fillMaxSize()) {
        ComposeScreen(
            modifier = Modifier.statusBarsPadding().navigationBarsPadding().imePadding(),
            state = ComposeUiState(
                avatarPubkey = pub,
                avatarName = meta?.shownName,
                avatarUrl = PostMapping.httpsUrlOrNull(meta?.picture),
                text = text,
                note = ComposeLogic.note(pill),
                photos = photos.map { it.toString() },
                audienceOptions = audienceOptions,
                selectedCircleId = activeCircleId,
                busy = busy
            ),
            on = ComposeActions(
                onCancel = { ShellNavigator.handleBack { false } },
                onSelectAudience = { circleId ->
                    selectedCircleId = circleId
                    if (circleId == null && text.length > ComposeLogic.MAX_TEXT) {
                        text = text.take(ComposeLogic.MAX_TEXT)
                    }
                },
                onTextChange = {
                    val maxLen = if (activeCircleId != null) {
                        CircleProtocol.maxCaptionChars(photos.size)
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
                        ShellToast.show(circlePhotosOnlineOnly)
                    } else {
                        if (!online) ShellToast.show(photosOffline)
                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }
                },
                onRemovePhoto = { url -> photos = photos.filterNot { it.toString() == url } },
                onPost = {
                    if (!busy && ComposeLogic.canPost(text, photos.size)) {
                        busy = true
                        val hasPhotos = photos.isNotEmpty()
                        val postText = text
                        val isReply = replyToId != null
                        val targetCircleId = activeCircleId
                        scope.launch {
                            if (targetCircleId != null) {
                                if (hasPhotos && !online) {
                                    busy = false
                                    ShellToast.show(circlePhotosOnlineOnly)
                                    return@launch
                                }
                                if (postText.trim().length > CircleProtocol.maxCaptionChars(photos.size)) {
                                    busy = false
                                    ShellToast.show(circleTextTooLong)
                                    return@launch
                                }
                                val uploadedUrls = if (hasPhotos) {
                                    uploadCirclePhotos(context, photos)
                                } else {
                                    emptyList()
                                }
                                if (uploadedUrls == null) {
                                    busy = false
                                    ShellToast.show(photoUploadFailed)
                                    return@launch
                                }
                                val sent = withContext(Dispatchers.IO) {
                                    CircleService.sendPost(context, targetCircleId, postText, uploadedUrls)
                                }
                                busy = false
                                if (sent != null) {
                                    val targetName = audienceOptions
                                        .firstOrNull { it.circleId == targetCircleId }
                                        ?.label
                                        .orEmpty()
                                    val toast = if (online) {
                                        context.getString(R.string.p5_circles_toast_sent, targetName)
                                    } else {
                                        context.getString(R.string.p5_circles_toast_sent_offline, targetName)
                                    }
                                    ShellToast.show(toast)
                                    ShellNavigator.closeOverlay()
                                } else {
                                    ShellToast.show(circleSendFailed)
                                }
                                return@launch
                            }
                            val ok = if (!hasPhotos) {
                                val appContext = context.applicationContext
                                val expectedPub = account.publicKeyHex?.trim()?.lowercase()
                                val actionGen = FeedActions.currentGeneration()
                                val signedEvent = FeedActions.run {
                                    if (!FeedActions.isStillCurrent(actionGen, expectedPub)) null
                                    else FeedNetwork.publishNoteReturningEvent(
                                        appContext, postText, replyTarget,
                                        expectedGeneration = actionGen,
                                        expectedPub = expectedPub
                                    )
                                }
                                if (signedEvent != null) {
                                    val mirrorBoard = ComposeLogic.shouldAlsoPostToBoard(
                                        online = online,
                                        nearbyOn = nearbyOn,
                                        hasPhotos = false,
                                        isReply = isReply,
                                        text = postText,
                                        ownPublicKeyHex = account.publicKeyHex
                                    )
                                    val broadcastNearby = ComposeLogic.shouldAlsoBroadcastNearby(
                                        online = online,
                                        nearbyOn = nearbyOn,
                                        hasPhotos = false,
                                        text = postText,
                                        ownPublicKeyHex = account.publicKeyHex
                                    )
                                    if (mirrorBoard || broadcastNearby) {
                                        FeedActions.background {
                                            if (!FeedActions.isStillCurrent(actionGen, expectedPub)) return@background
                                            if (mirrorBoard) {
                                                runCatching { BoardService.tryGetShared()?.post(postText) }
                                            }
                                            if (broadcastNearby) {
                                                val sentSigned = runCatching {
                                                    NearbyFeedService.tryGetShared()?.broadcastEvent(signedEvent) == true
                                                }.getOrDefault(false)
                                                if (!online && sentSigned && FeedActions.isStillCurrent(actionGen, expectedPub)) {
                                                    runCatching { FeedNetwork.ingestNearbyPost(appContext, signedEvent) }
                                                }
                                            }
                                        }
                                    }
                                }
                                signedEvent != null
                            } else {
                                val images = readPicked(context, photos)
                                if (images.isEmpty()) false else {
                                    PhotoPostQueue.enqueue(
                                        context, postText,
                                        replyTarget?.let { PhotoPostLogic.ReplyRef(it.id, it.pubkey, it.rootId ?: it.id) },
                                        images
                                    )
                                    true
                                }
                            }
                            busy = false
                            if (ok) {
                                HomeSignals.requestRefreeze()
                                ShellToast.show(
                                    if (hasPhotos && !online) {
                                        photosOffline
                                    } else {
                                        when (ComposeLogic.postedToast(pill)) {
                                            ComposeLogic.PostedToast.POSTED -> posted
                                            ComposeLogic.PostedToast.HANDED_NEARBY -> handed
                                            ComposeLogic.PostedToast.SAVED_OFFLINE -> saved
                                        }
                                    }
                                )
                                ShellNavigator.closeOverlay()
                            } else {
                                ShellToast.show(signFailed)
                            }
                        }
                    }
                }
            )
        )
    }
}
