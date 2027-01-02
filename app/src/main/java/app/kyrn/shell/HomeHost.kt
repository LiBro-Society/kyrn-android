package app.kyrn.shell

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.kyrn.R
import app.kyrn.board.BoardService
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedActions
import app.kyrn.feed.FeedDatabase
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.FeedPost
import app.kyrn.feed.ForYouFeed
import app.kyrn.feed.ForYouTopics
import app.kyrn.feed.HomeFeedItem
import app.kyrn.feed.HomeFeedMerge
import app.kyrn.feed.LocalSignalKind
import app.kyrn.feed.NostrEntityLinks
import app.kyrn.feed.media.PictureSettings
import app.kyrn.feed.media.PostMediaCache
import app.kyrn.feed.ui.PostMapping
import app.kyrn.kaspa.KaspaPreferenceManager
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.ui.screens.home.FeedContent
import app.kyrn.ui.screens.home.FeedTab
import app.kyrn.ui.screens.home.HomeActions
import app.kyrn.ui.screens.home.HomeScreen
import app.kyrn.ui.screens.home.HomeUiState
import app.kyrn.ui.screens.home.NetworkNote
import app.kyrn.ui.screens.post.PostAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.kyrn.circles.CircleService
import app.kyrn.feed.ProfileMetadata
import app.kyrn.feed.media.PhotoPostQueue
import app.kyrn.feed.media.localFileUri
import app.kyrn.ui.screens.post.PostStatus
import app.kyrn.ui.screens.post.PostUi
import app.kyrn.ui.screens.post.TipState

internal data class TipTarget(val post: FeedPost, val recipientName: String, val kaspaAddress: String)

internal fun copyText(context: Context, label: String, text: String) {
    try {
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
            ?.setPrimaryClip(ClipData.newPlainText(label, text))
    } catch (_: Exception) {
    }
}

internal fun postLink(postId: String): String = "nostr:" + FeedKeys.noteIdOf(postId)

@Composable
fun HomeHost(
    tab: FeedTab = FeedTab.Following,
    onTabChange: ((FeedTab) -> Unit)? = null,
    followingListState: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState(),
    forYouListState: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState(),
    meshReady: Boolean = false
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    DisposableEffect(owner) {
        FeedNetwork.attach(context)
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> FeedNetwork.startHome(context)
                Lifecycle.Event.ON_PAUSE -> FeedNetwork.stopHome(context)
                else -> {}
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            FeedNetwork.stopHome(context)
        }
    }

    val account by FeedAccount.state.collectAsState()
    val posts by FeedNetwork.posts.collectAsState()
    val nearbyNostrPosts by FeedNetwork.nearbyPosts.collectAsState()
    val deletedPostIds by FeedNetwork.deletedPostIds.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val quotedPosts by FeedNetwork.quotedPosts.collectAsState()
    val follows by FeedNetwork.follows.collectAsState()
    val statsMap by FeedNetwork.stats.collectAsState()
    val pending by FeedNetwork.pendingPublishes.collectAsState()
    val homeLoading by FeedNetwork.homeLoading.collectAsState()
    val olderPosts by FeedNetwork.homeOlderPosts.collectAsState()
    val homeLoadingMore by FeedNetwork.homeLoadingMore.collectAsState()
    val homeHasMore by FeedNetwork.homeHasMore.collectAsState()
    val forYou by ForYouFeed.posts.collectAsState()
    val forYouLoading by ForYouFeed.loading.collectAsState()
    val circlesUnread by CircleService.totalUnreadCount.collectAsState()
    val autoLoadPictures by PictureSettings.autoLoad.collectAsState()
    val ownJson by FeedAccount.ownProfileJson.collectAsState()
    val online = rememberIsOnline()
    val radioState by NearbyRadio.state.collectAsState()
    val nearbyGateway = rememberNearbyGateway(active = !online && radioState.isReady)

    val linkController by app.kyrn.service.LinkServiceHolder.controllerFlow.collectAsState()
    val hasVerifiedNearbyPeers by remember(linkController, online, radioState) {
        val ctrl = linkController
        if (online || !radioState.isReady || ctrl == null) {
            flowOf(false)
        } else {
            ctrl.verifiedPeers.map { it.isNotEmpty() }.distinctUntilChanged()
        }
    }.collectAsState(initial = false)
    val board = remember(meshReady, linkController) { BoardService.tryGetShared() } ?: BoardService.tryGetShared()
    val boardItems = board?.items?.collectAsState()?.value.orEmpty()
    val nearbyProfileKeys = remember(boardItems, nearbyNostrPosts) {
        (boardItems.mapNotNull { item ->
            HomeFeedMerge.resolvedAccountKey(item, me = null)?.takeIf { HomeFeedMerge.isAccountKey(it) }
        } + nearbyNostrPosts.map { it.pubkey.trim().lowercase() }.filter { HomeFeedMerge.isAccountKey(it) }).distinct()
    }
    LaunchedEffect(nearbyProfileKeys) {
        if (nearbyProfileKeys.isNotEmpty()) FeedNetwork.queueProfiles(nearbyProfileKeys)
    }

    val me = account.publicKeyHex?.lowercase()
    var localTab by rememberSaveable { mutableStateOf(tab) }
    val activeTab = if (onTabChange != null) tab else localTab
    var loadedPictures by remember(me) { mutableStateOf(setOf<String>()) }
    var refreshing by remember { mutableStateOf(false) }

    fun isFollowingPost(p: FeedPost): Boolean =
        p.pubkey in follows ||
            p.pubkey.equals(me, ignoreCase = true) ||
            (p.repostedByPubkey != null && (p.repostedByPubkey in follows || p.repostedByPubkey.equals(me, ignoreCase = true)))

    val live: List<HomeFeedItem> by remember(activeTab, posts, nearbyNostrPosts, boardItems, follows, forYou, me) {
        derivedStateOf<List<HomeFeedItem>> {
            when (activeTab) {
                FeedTab.Following -> HomeFeedMerge.mergeFollowing(
                    nostrPosts = posts.filter { isFollowingPost(it) },
                    boardItems = boardItems,
                    me = me,
                    nearbyNostrPosts = nearbyNostrPosts
                )
                FeedTab.ForYou -> forYou.map { HomeFeedItem.Nostr(it) }
                FeedTab.Circles -> emptyList<HomeFeedItem>()
            }
        }
    }
    var shown by remember(me) { mutableStateOf(if (account.wiping || me == null) emptyList() else live) }
    var shownTab by remember(me) { mutableStateOf(activeTab) }
    LaunchedEffect(activeTab, live, me, account.wiping) {
        val atTopOfFeed = when (activeTab) {
            FeedTab.Following -> followingListState.firstVisibleItemIndex == 0 &&
                followingListState.firstVisibleItemScrollOffset == 0
            FeedTab.ForYou -> forYouListState.firstVisibleItemIndex == 0 &&
                forYouListState.firstVisibleItemScrollOffset == 0
            FeedTab.Circles -> true
        }
        if (account.wiping || me == null) {
            shown = emptyList()
            shownTab = activeTab
        } else if (live.isEmpty() || shownTab != activeTab || shown.isEmpty() || atTopOfFeed) {
            shown = live
            shownTab = activeTab
        }
    }
    LaunchedEffect(activeTab, nearbyNostrPosts, me) {
        if (activeTab == FeedTab.Following && shownTab == FeedTab.Following && shown.isNotEmpty() && nearbyNostrPosts.isNotEmpty()) {
            val upgraded = HomeFeedMerge.upgradeNearbyInPlace(shown, nearbyNostrPosts, me)
            if (upgraded !== shown) {
                shown = upgraded
            }
        }
    }
    LaunchedEffect(activeTab, boardItems) {
        if (activeTab == FeedTab.Following && shownTab == FeedTab.Following && shown.isNotEmpty()) {
            val pruned = HomeFeedMerge.pruneRemovedNearby(shown, boardItems)
            if (pruned.size != shown.size) {
                shown = pruned
            }
        }
    }
    LaunchedEffect(activeTab, deletedPostIds) {
        if (deletedPostIds.isNotEmpty() && shown.isNotEmpty()) {
            val pruned = shown.filterNot { entry ->
                entry is HomeFeedItem.Nostr && entry.post.id.trim().lowercase() in deletedPostIds
            }
            if (pruned.size != shown.size) {
                shown = pruned
            }
        }
    }
    LaunchedEffect(activeTab, olderPosts, follows, me) {
        if (activeTab == FeedTab.Following && shownTab == FeedTab.Following && shown.isNotEmpty() && olderPosts.isNotEmpty()) {
            val matchingOlder = olderPosts.filter { isFollowingPost(it) }
            val updated = HomeFeedMerge.appendOlderNostr(shown, matchingOlder, me)
            if (updated != shown) {
                shown = updated
            }
        }
    }
    var consumedRefreeze by remember { mutableStateOf(HomeSignals.refreeze) }
    LaunchedEffect(HomeSignals.refreeze, live) {
        if (HomeSignals.refreeze != consumedRefreeze) {
            consumedRefreeze = HomeSignals.refreeze
            shown = live
        }
    }
    val newCount = remember(shown, live) { HomeFeedMerge.newCount(shown, live) }

    LaunchedEffect(activeTab, follows) {
        if (activeTab == FeedTab.ForYou) ForYouFeed.refresh(context)
    }

    val db = remember(context) { FeedDatabase.getInstance(context) }
    var followedTopics by remember(me) { mutableStateOf<Set<String>>(emptySet()) }
    var topicRefreshTick by remember(me) { mutableStateOf(0) }
    LaunchedEffect(me, topicRefreshTick) {
        val acct = me
        followedTopics = if (acct == null) {
            emptySet()
        } else {
            withContext(Dispatchers.IO) {
                runCatching { db.loadPersonalSignals(acct).followedTopics }.getOrDefault(emptySet())
            }
        }
    }
    val interactedForYouIds = remember(me) { java.util.Collections.synchronizedSet(HashSet<String>()) }
    val scrollPastRecordedIds = remember(me) { java.util.Collections.synchronizedSet(HashSet<String>()) }
    val seenForYouIndices = remember(me) { HashMap<String, Int>() }
    val walletEngine = remember(context) { KaspaWalletRuntime.engine(context) }
    val walletState by walletEngine.state.collectAsState()
    val basePayments = rememberBasePayments()
    val defaultTipSompi by KaspaPreferenceManager.defaultAmountFlow.collectAsState()
    val nowSeconds = System.currentTimeMillis() / 1000
    val pendingById = remember(pending) { pending.associateBy { it.event.id } }

    val ownMeta = remember(ownJson) { ownJson?.let { ProfileMetadata.parse(it) } }
    val ownName = ownMeta?.shownName
    val ownPicture = PostMapping.httpsUrlOrNull(ownMeta?.picture)

    val shownNostr = remember(shown) { shown.mapNotNull { (it as? HomeFeedItem.Nostr)?.post } }
    LaunchedEffect(activeTab, me, shownNostr) {
        if (activeTab != FeedTab.ForYou || me == null || shownNostr.isEmpty()) return@LaunchedEffect
        val acct = me
        snapshotFlow { forYouListState.firstVisibleItemIndex to forYouListState.layoutInfo.visibleItemsInfo.map { it.index } }
            .collect { (firstIdx, visibleIndices) ->
                for (idx in visibleIndices) {
                    val post = shownNostr.getOrNull(idx) ?: continue
                    seenForYouIndices.putIfAbsent(post.id, idx)
                }
                if (firstIdx > 0) {
                    val passed = shownNostr.take(firstIdx)
                    val batch = ArrayList<Pair<String, List<String>>>()
                    for (post in passed) {
                        if (post.pubkey.equals(acct, ignoreCase = true)) continue
                        if (post.id !in seenForYouIndices) continue
                        if (post.id in interactedForYouIds) continue
                        if (scrollPastRecordedIds.add(post.id)) {
                            batch.add(post.pubkey to ForYouTopics.extractHashtags(post.text))
                        }
                    }
                    if (batch.isNotEmpty()) {
                        val gen = FeedActions.currentGeneration()
                        FeedActions.background {
                            runCatching {
                                db.recordForYouSignalsBatch(
                                    accountPubkey = acct,
                                    entries = batch,
                                    kind = LocalSignalKind.SCROLL_PAST,
                                    isAllowed = { FeedActions.isStillCurrent(gen, acct) }
                                )
                            }
                        }
                    }
                }
            }
    }
    var quoteIdsByPostId by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var mediaWarmTick by remember { mutableStateOf(0) }
    LaunchedEffect(shownNostr) {
        if (shownNostr.isEmpty()) {
            quoteIdsByPostId = emptyMap()
            return@LaunchedEffect
        }
        val (resolvedQuotes, warmedMedia) = withContext(Dispatchers.IO) {
            val quotes = buildMap {
                for (post in shownNostr) {
                    val qid = NostrEntityLinks.quotedEventId(post, db)
                    if (qid != null) put(post.id, qid)
                }
            }
            val warmed = PostMediaCache.warmUp(db, shownNostr.map { it.id } + quotes.values)
            quotes to warmed
        }
        quoteIdsByPostId = resolvedQuotes
        if (warmedMedia) mediaWarmTick++
        val quoteIds = resolvedQuotes.values.distinct()
        if (quoteIds.isNotEmpty()) FeedNetwork.queueQuotedPosts(context, quoteIds)
        val mentioned = shownNostr.flatMap { NostrEntityLinks.extractMentionedPubkeys(it.text) }.distinct()
        if (mentioned.isNotEmpty()) FeedNetwork.queueProfiles(mentioned)
    }
    val nearbyById = remember(shown) {
        shown.mapNotNull { it as? HomeFeedItem.Nearby }.associate { it.id to it.item }
    }

    val postActions = rememberPostActions(
        lookup = { id -> shownNostr.firstOrNull { it.id == id } },
        profiles = profiles,
        me = me,
        onLoadPicture = { loadedPictures = loadedPictures + it }
    )

    val uiPosts = remember(
        shown, profiles, quotedPosts, quoteIdsByPostId, mediaWarmTick, ownMeta, statsMap, pendingById, autoLoadPictures, loadedPictures, me,
        followedTopics, postActions.pendingTipPostIds, walletState.payments, basePayments, defaultTipSompi
    ) {
        shown.map { entry ->
            when (entry) {
                is HomeFeedItem.Nostr -> {
                    val p = entry.post
                    val isOwn = me != null && p.pubkey.equals(me, ignoreCase = true)
                    val pubLower = p.pubkey.lowercase()
                    val authorProfile = if (isOwn) {
                        profiles[pubLower] ?: profiles[p.pubkey] ?: ownMeta
                    } else {
                        profiles[pubLower] ?: profiles[p.pubkey]
                    }
                    val quoteId = quoteIdsByPostId[p.id] ?: NostrEntityLinks.quotedEventId(p)
                    val postStats = statsMap[p.id] ?: FeedDatabase.PostStats()
                    PostMapping.toUi(
                        post = p,
                        profile = authorProfile,
                        stats = postStats,
                        me = me,
                        nowSeconds = nowSeconds,
                        imeta = PostMediaCache.imetaIfCached(p.id).orEmpty(),
                        picturesHiddenByUser = !autoLoadPictures && p.id !in loadedPictures,
                        pending = pendingById[p.id],
                        tipStateOverride = TipHostLogic.tipStateForPost(
                            isOwn = isOwn,
                            postId = p.id,
                            pendingUndoPostIds = postActions.pendingTipPostIds,
                            payments = walletState.payments,
                            basePayments = basePayments,
                            tippedByMe = postStats.tippedByMe
                        ),
                        tipAmountLabel = TipHostLogic.tipAmountLabelForPost(p.id, walletState.payments, defaultTipSompi),
                        repostedByName = p.repostedByPubkey?.let { rp ->
                            if (me != null && rp.equals(me, ignoreCase = true)) {
                                ownMeta?.shownName ?: FeedKeys.shortNpub(rp)
                            } else {
                                profiles[rp]?.shownName ?: FeedKeys.shortNpub(rp)
                            }
                        },
                        isNearby = entry.isNearby,
                        quotedPosts = quotedPosts,
                        profiles = profiles,
                        quotedEventId = quoteId,
                        quotedImeta = quoteId?.let { PostMediaCache.imetaIfCached(it) }.orEmpty()
                    ).copy(
                        showLessOption = activeTab == FeedTab.ForYou && me != null && !isOwn,
                        followedTopics = followedTopics
                    )
                }
                is HomeFeedItem.Nearby -> PostMapping.nearbyToUi(
                    item = entry.item,
                    profiles = profiles,
                    ownProfile = ownMeta,
                    me = me,
                    nowSeconds = nowSeconds
                )
            }
        }
    }

    val queued by PhotoPostQueue.pending.collectAsState()
    val queuedUi = remember(activeTab, queued, me, ownMeta, ownName, ownPicture) {
        if (activeTab != FeedTab.Following || me == null) emptyList() else queued
            .filter { q ->
                q.replyToId == null &&
                    (q.authorPubkey.isNullOrBlank() || q.authorPubkey.equals(me, ignoreCase = true))
            }
            .map { q ->
            PostUi(
                id = "photo-" + q.id,
                pubkey = me,
                name = ownName ?: FeedKeys.shortNpub(me),
                handle = PostMapping.handleFor(ownMeta, me, suppressDuplicateNpub = true),
                time = "",
                text = q.text,
                avatarUrl = ownPicture,
                pictures = if (q.hasVideo) {
                    emptyList()
                } else {
                    q.files.map { e -> localFileUri(PhotoPostQueue.file(context, q, e)) }
                },
                video = q.video?.let { v ->
                    app.kyrn.ui.screens.post.VideoUi(
                        thumbnailUrl = PhotoPostQueue.videoPosterFile(context, q)?.let(::localFileUri),
                        duration = PostMapping.duration(v.durationSeconds),
                        videoUrl = null
                    )
                },
                status = if (q.hasVideo) PostStatus.WaitingToUploadVideo else PostStatus.WaitingToUploadPhoto,
                tipState = TipState.Own,
                canDelete = true
            )
        }
    }
    val allUi = remember(queuedUi, uiPosts) {
        if (queuedUi.isEmpty()) uiPosts else queuedUi + uiPosts
    }
    val content = when {
        allUi.isNotEmpty() -> FeedContent.List
        activeTab == FeedTab.ForYou && forYouLoading -> FeedContent.Loading
        activeTab == FeedTab.Following && homeLoading -> FeedContent.Loading
        else -> FeedContent.Empty
    }

    fun refresh() {
        refreshing = true
        FeedNetwork.refreshHome(context)
        scope.launch {
            if (activeTab == FeedTab.ForYou) {
                ForYouFeed.refresh(context)
                shown = ForYouFeed.posts.value.map { HomeFeedItem.Nostr(it) }
            } else {
                val currentBoard = BoardService.tryGetShared()?.items?.value.orEmpty()
                shown = HomeFeedMerge.mergeFollowing(
                    nostrPosts = FeedNetwork.posts.value.filter { isFollowingPost(it) },
                    boardItems = currentBoard,
                    me = me,
                    nearbyNostrPosts = FeedNetwork.nearbyPosts.value
                )
            }
            refreshing = false
        }
    }

    val loadingMore = activeTab == FeedTab.Following && homeLoadingMore
    val canLoadMore = activeTab == FeedTab.Following &&
        online &&
        !homeLoading &&
        !refreshing &&
        homeHasMore &&
        !homeLoadingMore &&
        shownNostr.isNotEmpty()

    val activeListState = if (activeTab == FeedTab.Following) followingListState else forYouListState
    Box(Modifier.fillMaxSize().statusBarsPadding()) {
        HomeScreen(
            state = HomeUiState(
                avatarPubkey = me ?: "",
                avatarName = ownName,
                avatarUrl = ownPicture,
                tab = activeTab,
                network = when (
                    ShellHints.pill(
                        online = online,
                        nearbyGateway = nearbyGateway,
                        nearbyPeers = hasVerifiedNearbyPeers,
                        radioState = radioState
                    )
                ) {
                    OfflinePill.HIDDEN -> NetworkNote.Online
                    OfflinePill.VIA_NEARBY -> NetworkNote.OfflineNearby
                    OfflinePill.NEARBY_PEERS -> NetworkNote.OfflinePeers
                    OfflinePill.BLUETOOTH_OFF -> NetworkNote.BluetoothOff
                    OfflinePill.NEARBY_OFF -> NetworkNote.NearbyOff
                    OfflinePill.OFFLINE -> NetworkNote.Offline
                },
                content = content,
                posts = allUi,
                newPostsCount = newCount,
                refreshing = refreshing,
                loadingMore = loadingMore,
                canLoadMore = canLoadMore,
                circlesUnreadCount = circlesUnread,
                playInviteCount = app.kyrn.play.core.PlayService.pendingIncomingInvites(
                    app.kyrn.play.core.PlayService.sessions.collectAsState().value,
                    me
                ).size
            ),
            on = HomeActions(
                onOpenMenu = { ShellNavigator.drawerOpen = true },
                onTab = { next ->
                    if (onTabChange != null) onTabChange(next) else localTab = next
                },
                onNetworkNote = { ShellNavigator.select(Tab.NEARBY) },
                onOpenPlay = { ShellNavigator.openPlay() },
                onRefresh = { refresh() },
                onShowNewPosts = {
                    shown = live
                    scope.launch { activeListState.animateScrollToItem(0) }
                },
                onLoadMore = {
                    if (canLoadMore) {
                        FeedNetwork.loadOlderHomePosts(context, shownNostr)
                    }
                },
                onPostAction = { id, action ->
                    val nearby = nearbyById[id]
                    if (action == PostAction.Delete && id.startsWith("photo-")) {
                        val rawQueueId = id.removePrefix("photo-")
                        scope.launch { PhotoPostQueue.remove(context, rawQueueId) }
                    } else if (nearby != null) {
                        when (action) {
                            PostAction.OpenAuthor -> {
                                val key = HomeFeedMerge.resolvedAccountKey(nearby, me)
                                    ?.takeIf { HomeFeedMerge.isAccountKey(it) }
                                if (key != null) openAuthor(key, me)
                            }
                            PostAction.Share -> {
                                val shareText = nearby.text.trim()
                                if (shareText.isNotEmpty()) {
                                    val launched = try {
                                        val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(android.content.Intent.EXTRA_TEXT, shareText)
                                        }
                                        val chooser = android.content.Intent.createChooser(send, null)
                                        if (context !is android.app.Activity) {
                                            chooser.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                        context.startActivity(chooser)
                                        true
                                    } catch (_: Exception) {
                                        false
                                    }
                                    if (!launched) {
                                        copyText(context, "post", shareText)
                                        ShellToast.show(context.getString(R.string.p5_toast_post_copied))
                                    }
                                }
                            }
                            else -> Unit
                        }
                    } else {
                        if (activeTab == FeedTab.ForYou && action !is PostAction.ShowLessAuthor && action !is PostAction.ShowLessTopic) {
                            interactedForYouIds.add(id)
                        }
                        if (action is PostAction.ShowLessAuthor) {
                            val targetAuthor = shownNostr.firstOrNull { it.id == id }?.pubkey?.lowercase()
                            if (targetAuthor != null) {
                                shown = shown.filterNot { entry ->
                                    entry is HomeFeedItem.Nostr && entry.post.pubkey.equals(targetAuthor, ignoreCase = true)
                                }
                            }
                        } else if (action is PostAction.ShowLessTopic) {
                            val normTopic = ForYouTopics.normalizeTopic(action.topic)
                            if (normTopic != null) {
                                shown = shown.filterNot { entry ->
                                    entry is HomeFeedItem.Nostr && normTopic in ForYouTopics.extractHashtags(entry.post.text)
                                }
                            }
                        } else if (action is PostAction.ToggleFollowTopic) {
                            val normTopic = ForYouTopics.normalizeTopic(action.topic)
                            if (normTopic != null) {
                                followedTopics = if (normTopic in followedTopics) {
                                    followedTopics - normTopic
                                } else {
                                    followedTopics + normTopic
                                }
                                topicRefreshTick++
                            }
                        }
                        postActions.dispatch(id, action)
                    }
                },
                onDeleteNearbyPost = { id ->
                    scope.launch(Dispatchers.IO) {
                        runCatching { BoardService.tryGetShared()?.deletePost(id) }
                    }
                }
            ),
            listState = activeListState,
            followingListState = followingListState,
            forYouListState = forYouListState,
            circlesContent = { CirclesFeedHost(meshReady = meshReady) }
        )
    }
}

internal fun openAuthor(pubkey: String, me: String?) {
    if (me != null && pubkey.equals(me, ignoreCase = true)) ShellNavigator.open(Overlay.MY_PROFILE)
    else ShellNavigator.openViewer(pubkey)
}
