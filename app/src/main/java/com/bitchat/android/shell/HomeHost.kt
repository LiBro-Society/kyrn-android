package com.bitchat.android.shell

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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.bitchat.android.R
import com.bitchat.android.board.BoardService
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.feed.FeedPost
import com.bitchat.android.feed.ForYouFeed
import com.bitchat.android.feed.HomeFeedItem
import com.bitchat.android.feed.HomeFeedMerge
import com.bitchat.android.feed.NostrEntityLinks
import com.bitchat.android.feed.media.PictureSettings
import com.bitchat.android.feed.media.PostMediaCache
import com.bitchat.android.feed.ui.PostMapping
import com.bitchat.android.kaspa.KaspaPreferenceManager
import com.bitchat.android.kaspa.KaspaWalletRuntime
import com.bitchat.android.ui.screens.home.FeedContent
import com.bitchat.android.ui.screens.home.FeedTab
import com.bitchat.android.ui.screens.home.HomeActions
import com.bitchat.android.ui.screens.home.HomeScreen
import com.bitchat.android.ui.screens.home.HomeUiState
import com.bitchat.android.ui.screens.home.NetworkNote
import com.bitchat.android.ui.screens.post.PostAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the tip sheet is opened for. */
internal data class TipTarget(val post: FeedPost, val recipientName: String, val kaspaAddress: String)

/** Copies text to the clipboard. */
internal fun copyText(context: Context, label: String, text: String) {
    try {
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
            ?.setPrimaryClip(ClipData.newPlainText(label, text))
    } catch (_: Exception) {
    }
}

/** Link text for a post: its id as a `nostr:` reference other Nostr apps open. */
internal fun postLink(postId: String): String = "nostr:" + FeedKeys.noteIdOf(postId)

/**
 * Home, live: reads the feed state and hands the new Home layout plain values. Following shows the
 * accounts you follow, yourself, and local nearby board posts (sorted by time, de-duplicated and
 * capped); For You is ranked by [ForYouFeed]. The list on screen is built on refresh, tab change
 * and when the "New posts" pill is tapped, so posts arriving above never move it.
 */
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
    val circlesUnread by com.bitchat.android.circles.CircleService.totalUnreadCount.collectAsState()
    val autoLoadPictures by PictureSettings.autoLoad.collectAsState()
    val ownJson by FeedAccount.ownProfileJson.collectAsState()
    val online = rememberIsOnline()
    val nearbyGateway = rememberNearbyGateway(active = !online)

    val board = remember(meshReady) { BoardService.tryGetShared() } ?: BoardService.tryGetShared()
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
    var loadedPictures by remember { mutableStateOf(setOf<String>()) }
    var refreshing by remember { mutableStateOf(false) }

    fun isFollowingPost(p: FeedPost): Boolean =
        p.pubkey in follows ||
            p.pubkey.equals(me, ignoreCase = true) ||
            (p.repostedByPubkey != null && (p.repostedByPubkey in follows || p.repostedByPubkey.equals(me, ignoreCase = true)))

    // The live list for the selected tab.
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
    // The list on screen: initialized from live immediately so scroll state survives overlay round-trips.
    var shown by remember { mutableStateOf(live) }
    var shownTab by remember { mutableStateOf(activeTab) }
    LaunchedEffect(activeTab, live) {
        val atTopOfFeed = when (activeTab) {
            FeedTab.Following -> followingListState.firstVisibleItemIndex == 0 &&
                followingListState.firstVisibleItemScrollOffset == 0
            FeedTab.ForYou -> forYouListState.firstVisibleItemIndex == 0 &&
                forYouListState.firstVisibleItemScrollOffset == 0
            FeedTab.Circles -> true
        }
        if (shownTab != activeTab || shown.isEmpty() || atTopOfFeed) {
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
    val walletEngine = remember(context) { KaspaWalletRuntime.engine(context) }
    val walletState by walletEngine.state.collectAsState()
    val defaultTipSompi by KaspaPreferenceManager.defaultAmountFlow.collectAsState()
    val nowSeconds = System.currentTimeMillis() / 1000
    val pendingById = remember(pending) { pending.associateBy { it.event.id } }

    val ownMeta = remember(ownJson) { ownJson?.let { com.bitchat.android.feed.ProfileMetadata.parse(it) } }
    val ownName = ownMeta?.shownName
    val ownPicture = PostMapping.httpsUrlOrNull(ownMeta?.picture)

    val shownNostr = remember(shown) { shown.mapNotNull { (it as? HomeFeedItem.Nostr)?.post } }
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
        postActions.pendingTipPostIds, walletState.payments, defaultTipSompi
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
                    PostMapping.toUi(
                        post = p,
                        profile = authorProfile,
                        stats = statsMap[p.id] ?: FeedDatabase.PostStats(),
                        me = me,
                        nowSeconds = nowSeconds,
                        imeta = PostMediaCache.imetaIfCached(p.id).orEmpty(),
                        picturesHiddenByUser = !autoLoadPictures && p.id !in loadedPictures,
                        pending = pendingById[p.id],
                        tipStateOverride = TipHostLogic.tipStateForPost(isOwn, p.id, postActions.pendingTipPostIds, walletState.payments),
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

    val queued by com.bitchat.android.feed.media.PhotoPostQueue.pending.collectAsState()
    val queuedUi = remember(activeTab, queued, me, ownMeta, ownName, ownPicture) {
        if (activeTab != FeedTab.Following || me == null) emptyList() else queued.filter { it.replyToId == null }.map { q ->
            com.bitchat.android.ui.screens.post.PostUi(
                id = "photo-" + q.id,
                pubkey = me,
                name = ownName ?: FeedKeys.shortNpub(me),
                handle = PostMapping.handleFor(ownMeta, me, suppressDuplicateNpub = true),
                time = "",
                text = q.text,
                avatarUrl = ownPicture,
                pictures = q.files.map { e ->
                    com.bitchat.android.feed.media.PhotoPostQueue.file(context, q, e).toURI().toString()
                },
                status = com.bitchat.android.ui.screens.post.PostStatus.WaitingToUploadPhoto,
                tipState = com.bitchat.android.ui.screens.post.TipState.Own
            )
        }
    }
    val allUi = queuedUi + uiPosts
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
                network = when (ShellHints.pill(online, nearbyGateway)) {
                    OfflinePill.HIDDEN -> NetworkNote.Online
                    OfflinePill.VIA_NEARBY -> NetworkNote.OfflineNearby
                    OfflinePill.OFFLINE -> NetworkNote.Offline
                },
                content = content,
                posts = allUi,
                newPostsCount = newCount,
                refreshing = refreshing,
                loadingMore = loadingMore,
                canLoadMore = canLoadMore,
                circlesUnreadCount = circlesUnread
            ),
            on = HomeActions(
                onOpenMenu = { ShellNavigator.drawerOpen = true },
                onTab = { next ->
                    if (onTabChange != null) onTabChange(next) else localTab = next
                },
                onNetworkNote = { ShellNavigator.select(Tab.NEARBY) },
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
                    if (nearby != null) {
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
            circlesContent = { CirclesFeedHost(meshReady = meshReady) }
        )
    }

}

/** Your own profile for your own key, someone else's otherwise. */
internal fun openAuthor(pubkey: String, me: String?) {
    if (me != null && pubkey.equals(me, ignoreCase = true)) ShellNavigator.open(Overlay.MY_PROFILE)
    else ShellNavigator.openViewer(pubkey)
}
