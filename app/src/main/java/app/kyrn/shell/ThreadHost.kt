package app.kyrn.shell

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
import app.kyrn.feed.media.PhotoPostQueue
import app.kyrn.feed.media.PictureSettings
import app.kyrn.feed.media.PostMediaCache
import app.kyrn.feed.ui.PostMapping
import app.kyrn.kaspa.KaspaPreferenceManager
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.ui.kit.BackButton
import app.kyrn.ui.screens.thread.ReplyUi
import app.kyrn.ui.screens.thread.ThreadActions
import app.kyrn.ui.screens.thread.ThreadScreen
import app.kyrn.ui.screens.thread.ThreadUiState
import kotlinx.coroutines.Dispatchers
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
    var sendingReply by remember(postId) { mutableStateOf(false) }
    var loadedPictures by remember(postId) { mutableStateOf(setOf<String>()) }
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
    }
    val waitingLabel = stringResource(R.string.l1_status_waiting)
    val nearbyLabel = stringResource(R.string.l1_status_nearby)
    val photoWaitingLabel = stringResource(R.string.l1_status_photo)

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
        .filter { it.replyToId.equals(root.id, ignoreCase = true) }
        .map { q ->
            ReplyUi(
                id = "photo-reply-${q.id}",
                pubkey = me,
                name = ownMeta?.shownName ?: FeedKeys.shortNpub(me),
                handle = PostMapping.handleFor(ownMeta, me, suppressDuplicateNpub = true),
                time = "",
                text = q.text,
                avatarUrl = PostMapping.httpsUrlOrNull(ownMeta?.picture),
                status = photoWaitingLabel
            )
        }
    val replyUi = mergedReplies.map { item ->
        val r = item.post
        toReplyUi(
            r = r,
            profile = profiles[r.pubkey.lowercase()] ?: profiles[r.pubkey],
            profiles = profiles,
            now = now,
            me = me,
            pending = pendingById[r.id],
            waitingLabel = waitingLabel,
            nearbyLabel = nearbyLabel,
            photoWaitingLabel = photoWaitingLabel,
            isNearby = item.isNearby
        )
    } + queuedReplyUi
    val timestamp = remember(root.id) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(root.createdAt * 1000L))
    }

    Box(insetModifier) {
        ThreadScreen(
            state = ThreadUiState(post = mainUi, timestamp = timestamp, replies = replyUi, replyText = replyText),
            on = ThreadActions(
                onBack = { ShellNavigator.handleBack { false } },
                onOpenAuthor = { openAuthor(root.pubkey, me) },
                onOpenQuoted = { quotedId -> ShellNavigator.openThread(quotedId) },
                onPostAction = postActions.dispatch,
                onReplyTextChange = {
                    val (safe, warn) = FeedKeys.guardPublicInput(it, me)
                    if (warn != null) {
                        replyText = ""
                        ShellToast.show(warn)
                    } else if (safe.length <= 700) {
                        replyText = safe
                    }
                },
                onSendReply = {
                    val textToSend = replyText
                    if (textToSend.isNotBlank() && !sendingReply) {
                        sendingReply = true
                        replyText = ""
                        val appContext = context.applicationContext
                        val expectedPub = me?.trim()?.lowercase()
                        val actionGen = FeedActions.currentGeneration()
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
                            }
                            if (signedEvent == null) {
                                if (replyText.isEmpty()) replyText = textToSend
                                return@launch
                            }
                            if (ComposeLogic.shouldAlsoBroadcastNearby(
                                    online = online,
                                    nearbyOn = NearbyFeedService.tryGetShared() != null,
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
    return ReplyUi(
        id = r.id,
        pubkey = r.pubkey,
        name = profile?.shownName ?: FeedKeys.shortNpub(r.pubkey),
        handle = PostMapping.handleFor(profile, r.pubkey, suppressDuplicateNpub = true),
        time = FeedFormat.age(now, r.createdAt.toLong()),
        text = NostrEntityLinks.formatText(r.text, profiles),
        avatarUrl = PostMapping.httpsUrlOrNull(profile?.picture),
        status = status,
        isNearby = isNearby,
        canDelete = own
    )
}
