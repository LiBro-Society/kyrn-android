package com.bitchat.android.shell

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
import com.bitchat.android.R
import com.bitchat.android.board.BoardService
import com.bitchat.android.board.BoardWire
import com.bitchat.android.circles.CircleProtocol
import com.bitchat.android.circles.CircleService
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.feed.NearbyFeedService
import com.bitchat.android.feed.ProfileMetadata
import com.bitchat.android.feed.media.ExifStripper
import com.bitchat.android.feed.media.NoteMediaExtractor
import com.bitchat.android.feed.media.PhotoPostLogic
import com.bitchat.android.feed.media.PhotoPostQueue
import com.bitchat.android.feed.media.PreparedImage
import com.bitchat.android.ui.screens.compose.ComposeActions
import com.bitchat.android.ui.screens.compose.ComposeAudienceOption
import com.bitchat.android.ui.screens.compose.ComposeNote
import com.bitchat.android.ui.screens.compose.ComposeScreen
import com.bitchat.android.ui.screens.compose.ComposeUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Lets other screens ask Home to rebuild its list (after you post, your post must be at the top). */
object HomeSignals {
    var refreeze by mutableIntStateOf(0)
        private set

    fun requestRefreeze() {
        refreeze += 1
    }
}

/** Pure rules of the compose screen. */
object ComposeLogic {
    const val MAX_TEXT = 700
    const val MAX_PHOTO_INPUT_BYTES = 25L * 1024 * 1024

    fun note(pill: OfflinePill): ComposeNote = when (pill) {
        OfflinePill.HIDDEN -> ComposeNote.None
        OfflinePill.VIA_NEARBY -> ComposeNote.NearbyPhone
        OfflinePill.OFFLINE -> ComposeNote.Offline
    }

    /** Which toast follows Post. */
    enum class PostedToast { POSTED, HANDED_NEARBY, SAVED_OFFLINE }

    fun postedToast(pill: OfflinePill): PostedToast = when (pill) {
        OfflinePill.HIDDEN -> PostedToast.POSTED
        OfflinePill.VIA_NEARBY -> PostedToast.HANDED_NEARBY
        OfflinePill.OFFLINE -> PostedToast.SAVED_OFFLINE
    }

    /** Post is allowed with words, or with at least one picture. */
    fun canPost(text: String, photoCount: Int): Boolean = text.isNotBlank() || photoCount > 0

    /** Photos stay out of a note's text; keep only the words. */
    fun cleanText(text: String): String = NoteMediaExtractor.extract(text).text.ifBlank { text.trim() }

    /**
     * Whether a Compose post should also be broadcast to the local nearby board (`0x23`).
     * True only for offline, public, text-only root posts with Nearby on, within the board wire
     * byte limit, and never containing a secret key. Online posting is unchanged.
     */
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
        if (trimmed.toByteArray(Charsets.UTF_8).size > BoardWire.CONTENT_MAX_BYTES) return false
        if (FeedKeys.isSecretKeyInput(trimmed, ownPublicKeyHex)) return false
        return true
    }

    /**
     * Whether a Compose post or reply should also be broadcast over `0xB8` (`NearbyFeedService`).
     * True for public, text-only root posts and replies with Nearby on (both online and offline),
     * within the nearby wire byte limit, and never containing a secret key — so nearby offline
     * peers hear online posts in real time as well.
     */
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

/** Compose, live: text, up to four photos (EXIF stripped), the offline notes, and the Posted toasts. */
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

    Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        ComposeScreen(
            state = ComposeUiState(
                avatarPubkey = pub,
                avatarName = meta?.shownName,
                avatarUrl = com.bitchat.android.feed.ui.PostMapping.httpsUrlOrNull(meta?.picture),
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
                                // Private E2E Circle post: NEVER publish kind 1 or mirror to board/0xB8.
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
                                val signedEvent = FeedNetwork.publishNoteReturningEvent(context, postText, replyTarget)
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
                                        withContext(Dispatchers.IO) {
                                            if (mirrorBoard) {
                                                runCatching { BoardService.tryGetShared()?.post(postText) }
                                            }
                                            if (broadcastNearby) {
                                                val sentSigned = runCatching {
                                                    NearbyFeedService.tryGetShared()?.broadcastEvent(signedEvent) == true
                                                }.getOrDefault(false)
                                                if (!online && sentSigned) {
                                                    runCatching { FeedNetwork.ingestNearbyPost(context, signedEvent) }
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
                                    // Let AppShell's LaunchedEffect flush PhotoPostQueue without racing scope disposal.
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
