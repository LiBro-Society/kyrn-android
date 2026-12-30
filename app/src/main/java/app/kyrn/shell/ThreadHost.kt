package app.kyrn.shell

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedActions
import app.kyrn.feed.FeedDatabase
import app.kyrn.feed.FeedFormat
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.FeedPost
import app.kyrn.feed.NearbyFeedService
import app.kyrn.feed.NostrEntityLinks
import app.kyrn.feed.OutboxStatus
import app.kyrn.feed.PostStatusKind
import app.kyrn.feed.ProfileMetadata
import app.kyrn.feed.media.ExifStripper
import app.kyrn.feed.media.LocalPictureUris
import app.kyrn.feed.media.NoteMediaExtractor
import app.kyrn.feed.media.PhotoPostLogic
import app.kyrn.feed.media.PhotoPostQueue
import app.kyrn.feed.media.PictureSettings
import app.kyrn.feed.media.PostMediaCache
import app.kyrn.feed.media.VideoPickPreview
import app.kyrn.feed.media.VideoPrepResult
import app.kyrn.feed.media.VideoPreparer
import app.kyrn.feed.media.VideoPreviewResult
import app.kyrn.feed.media.localFileUri
import app.kyrn.feed.ui.PostMapping
import app.kyrn.ui.screens.post.VideoUi
import app.kyrn.kaspa.KaspaPreferenceManager
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.ui.kit.BackButton
import app.kyrn.ui.screens.thread.ReplyUi
import app.kyrn.ui.screens.thread.ThreadActions
import app.kyrn.ui.screens.thread.ThreadScreen
import app.kyrn.ui.screens.thread.ThreadUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import app.kyrn.feed.ProfileData

internal object ThreadReplyMerge {
    data class MergedReply(
        val post: FeedPost,
        val isNearby: Boolean
    )

    fun merge(
        threadRootId: String,
        openedPostId: String,
        relayReplies: List<FeedPost>,
        nearbyReplies: List<FeedPost>
    ): List<MergedReply> {
        val normRoot = threadRootId.trim().lowercase()
        val normOpened = openedPostId.trim().lowercase()
        val matchingNearby = nearbyReplies.filter { r ->
            val rRoot = r.rootId?.trim()?.lowercase()
            val rParent = r.replyToId?.trim()?.lowercase()
            rRoot == normRoot || rParent == normRoot || rRoot == normOpened || rParent == normOpened
        }
        val nearbyIds = matchingNearby.mapTo(HashSet(matchingNearby.size)) { it.id }
        val byId = LinkedHashMap<String, FeedPost>(relayReplies.size + matchingNearby.size)
        for (r in relayReplies) {
            byId.putIfAbsent(r.id, r)
        }
        for (r in matchingNearby) {
            byId.putIfAbsent(r.id, r)
        }
        return byId.values
            .sortedWith(compareBy<FeedPost> { it.createdAt }.thenBy { it.id })
            .map { post -> MergedReply(post = post, isNearby = post.id in nearbyIds) }
    }
}

@Composable
fun ThreadHost() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val online = rememberIsOnline()
    val postId = ShellNavigator.threadPostId
    val posts by FeedNetwork.posts.collectAsState()
    val nearbyPosts by FeedNetwork.nearbyPosts.collectAsState()
    val nearbyReplies by FeedNetwork.nearbyReplies.collectAsState()
    val replies by FeedNetwork.threadReplies.collectAsState()
    val deletedPostIds by FeedNetwork.deletedPostIds.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val quotedPosts by FeedNetwork.quotedPosts.collectAsState()
    val statsMap by FeedNetwork.stats.collectAsState()
    val pending by FeedNetwork.pendingPublishes.collectAsState()
    val queuedPhotos by PhotoPostQueue.pending.collectAsState()
    val account by FeedAccount.state.collectAsState()
    val ownJson by FeedAccount.ownProfileJson.collectAsState()
    val autoLoad by PictureSettings.autoLoad.collectAsState()
    var replyText by remember(postId) { mutableStateOf("") }
    var replyPhotos by remember(postId) { mutableStateOf<List<Uri>>(emptyList()) }
    var replyVideo by remember(postId) { mutableStateOf<VideoPickPreview?>(null) }
    var replyVideoPrePrep by remember(postId) { mutableStateOf<VideoPrePrepSession?>(null) }
    var sendJob by remember(postId) { mutableStateOf<Job?>(null) }
    var pickSeq by remember(postId) { mutableStateOf(0) }
    var sendingReply by remember(postId) { mutableStateOf(false) }
    var sendingLabel by remember(postId) { mutableStateOf<String?>(null) }
    var imetaVersion by remember(postId) { mutableStateOf(0) }
    var loadedPictures by remember(postId) { mutableStateOf(setOf<String>()) }

    val replyPrePrepProgress by (replyVideoPrePrep?.progress?.collectAsState() ?: remember { mutableStateOf(null) })

    DisposableEffect(postId) {
        onDispose {
            sendJob?.cancel()
            replyVideoPrePrep?.discard()
        }
    }

    val mediaExclusiveHint = context.getString(R.string.p5_media_exclusive_hint)
    val switchedPhotosHint = context.getString(R.string.p5_media_switched_photos)
    val mediaOfflineToast = context.getString(R.string.p5_toast_media_offline)
    val preparingBase = context.getString(R.string.p5_video_preparing)
    val videoQueueFull = context.getString(R.string.p5_video_queue_full)

    val replyMediaPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(4)) { uris ->
        if (sendingReply) return@rememberLauncherForActivityResult
        when (val selection = MediaPickerLogic.classify(uris) { MediaPickerLogic.resolveMime(context, it) }) {
            PickedMediaSelection.Empty -> Unit
            is PickedMediaSelection.Photos -> {
                pickSeq++
                val hadVideo = replyVideo != null
                replyVideoPrePrep?.discard()
                replyVideoPrePrep = null
                replyVideo = null
                LocalPictureUris.rememberPicked(selection.uris)
                replyPhotos = (replyPhotos + selection.uris).distinct().take(4)
                if (hadVideo) ShellToast.show(switchedPhotosHint)
            }
            is PickedMediaSelection.Video -> {
                val reqSeq = ++pickSeq
                val hadPhotos = replyPhotos.isNotEmpty()
                scope.launch {
                    when (val preview = VideoPreparer.inspectForPreview(context, selection.uri)) {
                        is VideoPreviewResult.Rejected -> {
                            if (pickSeq == reqSeq) ShellToast.show(preview.reason)
                        }
                        is VideoPreviewResult.Ok -> {
                            if (pickSeq != reqSeq || sendingReply) {
                                VideoPreparer.deletePreviewThumbnail(preview.preview.thumbnailUri)
                                return@launch
                            }
                            replyPhotos = emptyList()
                            replyVideoPrePrep?.discard()
                            replyVideo = preview.preview
                            replyVideoPrePrep = VideoPrePrepSession(
                                uri = selection.uri,
                                previewThumbnailUri = preview.preview.thumbnailUri,
                                context = context,
                                scope = scope
                            )
                            if (selection.droppedOthers || hadPhotos) ShellToast.show(mediaExclusiveHint)
                        }
                    }
                }
            }
        }
    }
    var fetchedRoot by remember(postId) { mutableStateOf<FeedPost?>(null) }
    var fetchingRoot by remember(postId) { mutableStateOf(false) }
    var wasLoadedRoot by remember(postId) { mutableStateOf(false) }
    val isDeletedRoot = postId != null && postId.trim().lowercase() in deletedPostIds

    val localRoot = remember(postId, posts, nearbyPosts, nearbyReplies, replies, quotedPosts) {
        if (postId == null) null
        else {
            val norm = postId.trim().lowercase()
            posts.firstOrNull { it.id == postId }
                ?: nearbyPosts.firstOrNull { it.id == postId }
                ?: nearbyReplies.firstOrNull { it.id == postId }
                ?: replies.firstOrNull { it.id == postId }
                ?: quotedPosts[norm]
        }
    }
    val root = if (isDeletedRoot) null else (localRoot ?: fetchedRoot)
    if (root != null) wasLoadedRoot = true

    LaunchedEffect(isDeletedRoot, wasLoadedRoot) {
        if (isDeletedRoot && wasLoadedRoot) {
            ShellNavigator.closeOverlay()
        }
    }

    LaunchedEffect(postId, localRoot == null, isDeletedRoot) {
        if (postId != null && localRoot == null && !isDeletedRoot) {
            fetchingRoot = true
            val cached = withContext(Dispatchers.IO) {
                try { FeedDatabase.getInstance(context).getPost(postId) } catch (_: Exception) { null }
            }
            fetchedRoot = cached ?: FeedNetwork.fetchPostById(context, postId)
            fetchingRoot = false
        }
    }

    DisposableEffect(root?.id) {
        if (root != null) FeedNetwork.openThread(context, root)
        onDispose { FeedNetwork.closeThread(context) }
    }

    val insetModifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()
    if (root == null) {
        val c = AppTheme.colors
        if (isDeletedRoot && wasLoadedRoot) {
            Box(insetModifier.background(c.bg))
            return
        }
        Column(insetModifier.background(c.bg)) {
            Row(
                Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BackButton(
                    contentDescription = stringResource(R.string.l2_back),
                    onClick = { ShellNavigator.handleBack { false } }
                )
                Text(stringResource(R.string.l1_thread_title), style = AppTheme.type.title2, color = c.text)
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (fetchingRoot) {
                    CircularProgressIndicator(color = c.accent)
                } else {
                    Text(stringResource(R.string.p5_post_not_found), style = AppTheme.type.body, color = c.muted)
                }
            }
        }
        return
    }

    val me = account.publicKeyHex?.lowercase()
    val db = remember(context) { FeedDatabase.getInstance(context) }
    val walletEngine = remember(context) { KaspaWalletRuntime.engine(context) }
    val walletState by walletEngine.state.collectAsState()
    val basePayments = rememberBasePayments()
    val defaultTipSompi by KaspaPreferenceManager.defaultAmountFlow.collectAsState()
    val now = System.currentTimeMillis() / 1000
    val pendingById = remember(pending) { pending.associateBy { it.event.id } }
    val threadRootId = root.rootId ?: root.id
    val mergedReplies = remember(threadRootId, root.id, replies, nearbyReplies) {
        ThreadReplyMerge.merge(
            threadRootId = threadRootId,
            openedPostId = root.id,
            relayReplies = replies,
            nearbyReplies = nearbyReplies
        )
    }
    val nearbyReplyAuthors = remember(mergedReplies) {
        mergedReplies.asSequence().filter { it.isNearby }.map { it.post.pubkey }.distinct().toList()
    }
    val all = remember(root, mergedReplies) { listOf(root) + mergedReplies.map { it.post } }
    var resolvedRootQuoteId by remember(root.id) { mutableStateOf(NostrEntityLinks.quotedEventId(root)) }
    LaunchedEffect(root.id, mergedReplies, nearbyReplyAuthors) {
        if (nearbyReplyAuthors.isNotEmpty()) {
            FeedNetwork.queueProfiles(nearbyReplyAuthors)
        }
        val quoteId = withContext(Dispatchers.IO) { NostrEntityLinks.quotedEventId(root, db) }
        resolvedRootQuoteId = quoteId
        if (quoteId != null) FeedNetwork.queueQuotedPosts(context, listOf(quoteId))
        val mentioned = all.flatMap { NostrEntityLinks.extractMentionedPubkeys(it.text) }.distinct()
        if (mentioned.isNotEmpty()) FeedNetwork.queueProfiles(mentioned)
        val warmed = withContext(Dispatchers.IO) {
            PostMediaCache.warmUp(db, all.map { it.id })
        }
        if (warmed) imetaVersion++
    }
    val waitingLabel = stringResource(R.string.l1_status_waiting)
    val nearbyLabel = stringResource(R.string.l1_status_nearby)
    val photoWaitingLabel = stringResource(R.string.l1_status_photo)
    val videoWaitingLabel = stringResource(R.string.l1_status_video)

    val postActions = rememberPostActions(
        lookup = { id -> all.firstOrNull { it.id == id } },
        profiles = profiles,
        me = me,
        onLoadPicture = { loadedPictures = loadedPictures + it },
        onReply = { ShellNavigator.openCompose(it) },
        onOpen = { }
    )

    val ownMeta = ownJson?.let { ProfileMetadata.parse(it) }
    val rootIsOwn = me != null && root.pubkey.equals(me, ignoreCase = true)
    val rootPubLower = root.pubkey.lowercase()
    val rootProfile = if (rootIsOwn) {
        profiles[rootPubLower] ?: profiles[root.pubkey] ?: ownMeta
    } else {
        profiles[rootPubLower] ?: profiles[root.pubkey]
    }
    val rootQuoteId = resolvedRootQuoteId ?: NostrEntityLinks.quotedEventId(root)
    val rootIsNearby = remember(root.id, nearbyPosts, nearbyReplies) {
        val normRootId = root.id.trim().lowercase()
        nearbyPosts.any { it.id.trim().lowercase() == normRootId } ||
            nearbyReplies.any { it.id.trim().lowercase() == normRootId }
    }
    val rootStats = statsMap[root.id] ?: FeedDatabase.PostStats()
    val mainUi = PostMapping.toUi(
        post = root,
        profile = rootProfile,
        stats = rootStats,
        me = me,
        nowSeconds = now,
        imeta = PostMediaCache.imeta(db, root.id),
        picturesHiddenByUser = !autoLoad && root.id !in loadedPictures,
        pending = pendingById[root.id],
        isNearby = rootIsNearby,
        tipStateOverride = TipHostLogic.tipStateForPost(
            isOwn = rootIsOwn,
            postId = root.id,
            pendingUndoPostIds = postActions.pendingTipPostIds,
            payments = walletState.payments,
            basePayments = basePayments,
            tippedByMe = rootStats.tippedByMe
        ),
        tipAmountLabel = TipHostLogic.tipAmountLabelForPost(root.id, walletState.payments, defaultTipSompi),
        quotedPosts = quotedPosts,
        profiles = profiles,
        quotedEventId = rootQuoteId,
        quotedImeta = rootQuoteId?.let { PostMediaCache.imeta(db, it) }.orEmpty()
    )
    val queuedReplyUi = if (me == null) emptyList() else queuedPhotos
        .filter { q ->
            q.replyToId.equals(root.id, ignoreCase = true) &&
                (q.authorPubkey.isNullOrBlank() || q.authorPubkey.equals(me, ignoreCase = true))
        }
        .map { q ->
            ReplyUi(
                id = "photo-reply-${q.id}",
                pubkey = me,
                name = ownMeta?.shownName ?: FeedKeys.shortNpub(me),
                handle = PostMapping.handleFor(ownMeta, me, suppressDuplicateNpub = true),
                time = "",
                text = q.text,
                avatarUrl = PostMapping.httpsUrlOrNull(ownMeta?.picture),
                pictures = if (q.hasVideo) {
                    emptyList()
                } else {
                    q.files.map { e -> localFileUri(PhotoPostQueue.file(context, q, e)) }
                },
                video = q.video?.let { v ->
                    VideoUi(
                        thumbnailUrl = PhotoPostQueue.videoPosterFile(context, q)?.let(::localFileUri),
                        duration = PostMapping.duration(v.durationSeconds),
                        videoUrl = null
                    )
                },
                status = if (q.hasVideo) videoWaitingLabel else photoWaitingLabel,
                canDelete = true
            )
        }
    val replyUi = remember(mergedReplies, profiles, now, me, pendingById, autoLoad, loadedPictures, imetaVersion) {
        mergedReplies.map { item ->
            val r = item.post
            toReplyUi(
                r = r,
                profile = profiles[r.pubkey.lowercase()] ?: profiles[r.pubkey],
                profiles = profiles,
                now = now,
                me = me,
                imeta = PostMediaCache.imetaIfCached(r.id).orEmpty(),
                picturesHiddenByUser = !autoLoad && r.id !in loadedPictures,
                pending = pendingById[r.id],
                waitingLabel = waitingLabel,
                nearbyLabel = nearbyLabel,
                photoWaitingLabel = photoWaitingLabel,
                isNearby = item.isNearby
            )
        }
    } + queuedReplyUi
    val timestamp = remember(root.id) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(root.createdAt * 1000L))
    }

    val radioState by NearbyRadio.state.collectAsState()
    val effectiveSendingLabel = if (sendingReply && replyVideo != null && sendingLabel == preparingBase) {
        MediaPickerLogic.formatPercentLabel(preparingBase, replyPrePrepProgress)
    } else {
        sendingLabel
    }

    Box(insetModifier) {
        ThreadScreen(
            state = ThreadUiState(
                post = mainUi,
                timestamp = timestamp,
                replies = replyUi,
                replyText = replyText,
                replyPhotos = replyPhotos.map { it.toString() },
                replyHasVideo = replyVideo != null,
                replyVideoThumb = replyVideo?.thumbnailUri,
                replyVideoDuration = replyVideo?.formattedDuration,
                sendingReply = sendingReply,
                sendingLabel = effectiveSendingLabel,
                sendingProgress = replyPrePrepProgress?.let { it / 100f },
                canCancelReply = sendJob?.isActive == true && replyVideo != null,
                offlineRadioState = if (online) NearbyRadioState.READY else radioState
            ),
            on = ThreadActions(
                onBack = {
                    sendJob?.cancel()
                    replyVideoPrePrep?.discard()
                    replyVideoPrePrep = null
                    ShellNavigator.handleBack { false }
                },
                onFixRadio = { NearbyRadio.onFix?.invoke() },
                onOpenAuthor = { openAuthor(root.pubkey, me) },
                onOpenReplyAuthor = { pubkey -> openAuthor(pubkey, me) },
                onOpenQuoted = { quotedId -> ShellNavigator.openThread(quotedId) },
                onPostAction = { id, action ->
                    if (action == app.kyrn.ui.screens.post.PostAction.Delete && id.startsWith("photo-reply-")) {
                        val rawQueueId = id.removePrefix("photo-reply-")
                        scope.launch { PhotoPostQueue.remove(context, rawQueueId) }
                    } else {
                        postActions.dispatch(id, action)
                    }
                },
                onReplyTextChange = {
                    val (safe, warn) = FeedKeys.guardPublicInput(it, me)
                    if (warn != null) {
                        replyText = ""
                        ShellToast.show(warn)
                    } else if (safe.length <= 700) {
                        replyText = safe
                    }
                },
                onAddReplyMedia = {
                    if (!online) ShellToast.show(mediaOfflineToast)
                    replyMediaPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                },
                onRemoveReplyPhoto = { uriStr ->
                    replyPhotos = replyPhotos.filterNot { it.toString() == uriStr }
                },
                onRemoveReplyVideo = {
                    pickSeq++
                    replyVideoPrePrep?.discard()
                    replyVideoPrePrep = null
                    replyVideo = null
                },
                onCancelSendReply = {
                    sendJob?.cancel()
                },
                onSendReply = {
                    val textToSend = replyText
                    val photosToSend = replyPhotos
                    val videoToSend = replyVideo
                    val currentPrePrep = replyVideoPrePrep
                    val hasMedia = photosToSend.isNotEmpty() || videoToSend != null
                    if ((textToSend.isNotBlank() || hasMedia) && !sendingReply) {
                        sendingReply = true
                        sendingLabel = if (videoToSend != null) preparingBase else null
                        val appContext = context.applicationContext
                        val expectedPub = me?.trim()?.lowercase()
                        val actionGen = FeedActions.currentGeneration()
                        val replyRef = PhotoPostLogic.ReplyRef(root.id, root.pubkey, root.rootId ?: root.id)
                        if (!hasMedia) {
                            replyText = ""
                            scope.launch {
                                val signedEvent = try {
                                    FeedActions.run {
                                        if (!FeedActions.isStillCurrent(actionGen, expectedPub)) null
                                        else FeedNetwork.publishNoteReturningEvent(
                                            appContext, textToSend, root,
                                            expectedGeneration = actionGen,
                                            expectedPub = expectedPub
                                        )
                                    }
                                } catch (_: Exception) {
                                    null
                                } finally {
                                    sendingReply = false
                                    sendingLabel = null
                                }
                                if (signedEvent == null) {
                                    if (replyText.isEmpty()) replyText = textToSend
                                    return@launch
                                }
                                if (!online) {
                                    val toast = if (radioState.isReady) {
                                        appContext.getString(R.string.p5_toast_posted_offline)
                                    } else {
                                        appContext.getString(R.string.p5_toast_posted_saved_no_radio)
                                    }
                                    ShellToast.show(toast)
                                }
                                if (ComposeLogic.shouldAlsoBroadcastNearby(
                                        online = online,
                                        nearbyOn = NearbyFeedService.tryGetShared() != null &&
                                            !app.kyrn.service.SyncForegroundService.userStoppedNearby,
                                        hasPhotos = false,
                                        text = textToSend,
                                        ownPublicKeyHex = me
                                    )
                                ) {
                                    FeedActions.background {
                                        if (!FeedActions.isStillCurrent(actionGen, expectedPub)) return@background
                                        val sentSigned = runCatching {
                                            NearbyFeedService.tryGetShared()?.broadcastEvent(signedEvent) == true
                                        }.getOrDefault(false)
                                        if (sentSigned && FeedActions.isStillCurrent(actionGen, expectedPub)) {
                                            runCatching { FeedNetwork.ingestNearbyPost(appContext, signedEvent) }
                                        }
                                    }
                                }
                            }
                        } else if (videoToSend != null) {
                            lateinit var jobRef: Job
                            jobRef = scope.launch {
                                try {
                                    val session = currentPrePrep ?: VideoPrePrepSession(
                                        uri = videoToSend.uri,
                                        previewThumbnailUri = videoToSend.thumbnailUri,
                                        context = appContext,
                                        scope = scope
                                    ).also { replyVideoPrePrep = it }
                                    val prepRes = session.awaitPrepared()
                                    if (!FeedActions.isStillCurrent(actionGen, expectedPub)) return@launch
                                    when (prepRes) {
                                        is VideoPrepResult.Failed -> {
                                            replyVideoPrePrep = null
                                            ShellToast.show(prepRes.reason)
                                        }
                                        is VideoPrepResult.Ok -> {
                                            val enqueued = PhotoPostQueue.enqueueVideo(
                                                context = appContext,
                                                text = textToSend,
                                                reply = replyRef,
                                                media = prepRes.media,
                                                expectedAuthorPubkey = expectedPub
                                            )
                                            if (enqueued != null) {
                                                session.markHandedOffToQueue()
                                                replyText = ""
                                                replyVideo = null
                                                replyVideoPrePrep = null
                                                if (!online) ShellToast.show(mediaOfflineToast)
                                            } else {
                                                ShellToast.show(videoQueueFull)
                                            }
                                        }
                                    }
                                } finally {
                                    if (sendJob === jobRef) {
                                        sendingReply = false
                                        sendingLabel = null
                                        sendJob = null
                                    }
                                }
                            }
                            sendJob = jobRef
                        } else {
                            scope.launch {
                                val images = withContext(Dispatchers.IO) {
                                    photosToSend.mapNotNull { uri ->
                                        try {
                                            val bytes = appContext.contentResolver.openInputStream(uri)?.use { input ->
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
                                sendingReply = false
                                sendingLabel = null
                                if (images.isNotEmpty() && FeedActions.isStillCurrent(actionGen, expectedPub)) {
                                    val enqueued = PhotoPostQueue.enqueue(
                                        context = appContext,
                                        text = textToSend,
                                        reply = replyRef,
                                        images = images,
                                        expectedAuthorPubkey = expectedPub
                                    )
                                    if (enqueued != null) {
                                        replyText = ""
                                        replyPhotos = emptyList()
                                        if (!online) ShellToast.show(mediaOfflineToast)
                                    }
                                }
                            }
                        }
                    }
                }
            )
        )
    }
}

private fun toReplyUi(
    r: FeedPost,
    profile: ProfileData?,
    profiles: Map<String, ProfileData>,
    now: Long,
    me: String?,
    imeta: List<List<String>>,
    picturesHiddenByUser: Boolean,
    pending: FeedDatabase.PendingPublish?,
    waitingLabel: String,
    nearbyLabel: String,
    photoWaitingLabel: String,
    isNearby: Boolean = false
): ReplyUi {
    val own = me != null && r.pubkey.equals(me, ignoreCase = true)
    val status = if (!own) null else when (OutboxStatus.statusFor(pending, isNearby = isNearby)) {
        PostStatusKind.WAITING -> waitingLabel
        PostStatusKind.VIA_NEARBY -> nearbyLabel
        PostStatusKind.WAITING_FOR_PHOTO -> photoWaitingLabel
        PostStatusKind.NONE -> null
    }
    val media = NoteMediaExtractor.extract(r.text, imeta)
    return ReplyUi(
        id = r.id,
        pubkey = r.pubkey,
        name = profile?.shownName ?: FeedKeys.shortNpub(r.pubkey),
        handle = PostMapping.handleFor(profile, r.pubkey, suppressDuplicateNpub = true),
        time = FeedFormat.age(now, r.createdAt.toLong()),
        text = NostrEntityLinks.formatText(media.text, profiles),
        avatarUrl = PostMapping.httpsUrlOrNull(profile?.picture),
        pictures = media.pictures.map { it.url },
        picturesHidden = picturesHiddenByUser && media.pictures.isNotEmpty(),
        video = media.video?.let { VideoUi(it.posterUrl, PostMapping.duration(it.durationSeconds), it.url) },
        status = status,
        isNearby = isNearby,
        canDelete = own
    )
}
