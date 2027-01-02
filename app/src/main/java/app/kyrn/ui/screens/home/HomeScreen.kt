package app.kyrn.ui.screens.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.StatusPill
import app.kyrn.ui.kit.icons.AppIcons
import kotlinx.coroutines.launch
import app.kyrn.ui.screens.post.PostAction
import app.kyrn.ui.screens.post.PostCard
import app.kyrn.ui.screens.post.PostUi
import app.kyrn.ui.screens.post.postActions
import app.kyrn.ui.screens.post.AuthorAvatar
import app.kyrn.ui.screens.post.TipState
import app.kyrn.ui.screens.post.PostStatus

enum class FeedTab { Following, ForYou, Circles }

enum class NetworkNote { Online, OfflineNearby, OfflinePeers, BluetoothOff, NearbyOff, Offline }

enum class FeedContent { Loading, Empty, List }

data class HomeUiState(
    val avatarPubkey: String,
    val avatarName: String?,
    val avatarUrl: String? = null,
    val tab: FeedTab = FeedTab.Following,
    val network: NetworkNote = NetworkNote.Online,
    val content: FeedContent = FeedContent.List,
    val posts: List<PostUi> = emptyList(),
    val newPostsCount: Int = 0,
    val refreshing: Boolean = false,
    val loadingMore: Boolean = false,
    val canLoadMore: Boolean = false,
    val circlesUnreadCount: Int = 0,
    val playInviteCount: Int = 0
)

data class HomeActions(
    val onOpenMenu: () -> Unit = {},
    val onTab: (FeedTab) -> Unit = {},
    val onNetworkNote: () -> Unit = {},
    val onRefresh: () -> Unit = {},
    val onShowNewPosts: () -> Unit = {},
    val onLoadMore: () -> Unit = {},
    val onPostAction: (postId: String, action: PostAction) -> Unit = { _, _ -> },
    val onDeleteNearbyPost: (postId: String) -> Unit = {},
    val onOpenPlay: () -> Unit = {}
)

private val TopBarHeight = 54.dp
private val TabHeight = 48.dp
private const val LOAD_MORE_PREFETCH_DISTANCE = 5

@Composable
fun HomeScreen(
    state: HomeUiState,
    on: HomeActions,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    followingListState: LazyListState = listState,
    forYouListState: LazyListState = listState,
    circlesContent: (@Composable () -> Unit)? = null
) {
    val c = AppTheme.colors
    val scope = rememberCoroutineScope()
    val currentFeedListState = if (state.tab == FeedTab.ForYou) forYouListState else followingListState
    Column(modifier.fillMaxSize().background(c.bg)) {
        HomeTopBar(
            state = state,
            on = on,
            onLogoClick = {
                if (state.tab != FeedTab.Circles) {
                    scope.launch { currentFeedListState.animateScrollToItem(0) }
                    on.onRefresh()
                }
            }
        )
        FeedTabs(
            selected = state.tab,
            circlesUnreadCount = state.circlesUnreadCount,
            playInviteCount = state.playInviteCount,
            onSelect = { tab ->
                if (tab == state.tab && tab != FeedTab.Circles) {
                    scope.launch { currentFeedListState.animateScrollToItem(0) }
                } else {
                    on.onTab(tab)
                }
            },
            onOpenPlay = on.onOpenPlay
        )
        HorizontalDivider(thickness = 1.dp, color = c.line)
        Crossfade(
            targetState = state.tab,
            animationSpec = tween(150),
            label = "home-tab-crossfade",
            modifier = Modifier.fillMaxWidth().weight(1f)
        ) { tab ->
            Box(Modifier.fillMaxSize()) {
                if (tab == FeedTab.Circles && circlesContent != null) {
                    circlesContent()
                } else {
                    val tabListState = if (tab == FeedTab.ForYou) forYouListState else followingListState
                    when (state.content) {
                        FeedContent.Loading -> FeedLoadingSkeleton()
                        FeedContent.Empty -> FeedEmptyState()
                        FeedContent.List -> FeedList(state = state, on = on, listState = tabListState)
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeTopBar(
    state: HomeUiState,
    on: HomeActions,
    onLogoClick: () -> Unit
) {
    val c = AppTheme.colors
    val description = stringResource(R.string.l1_open_menu)
    Row(
        Modifier
            .fillMaxWidth()
            .height(TopBarHeight)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            Box(
                Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .semantics { contentDescription = description }
                    .clickable(role = Role.Button, onClick = on.onOpenMenu),
                contentAlignment = Alignment.Center
            ) {
                AuthorAvatar(
                    pubkey = state.avatarPubkey,
                    name = state.avatarName,
                    pictureUrl = state.avatarUrl,
                    size = 32.dp
                )
            }
        }
        LogoMark(onClick = onLogoClick)
        Box(Modifier.weight(1f).padding(end = 6.dp), contentAlignment = Alignment.CenterEnd) {
            when (state.network) {
                NetworkNote.Online -> Unit
                NetworkNote.OfflineNearby -> NetworkPill(
                    text = stringResource(R.string.l1_offline_nearby),
                    dotColor = c.accent,
                    onClick = on.onNetworkNote
                )
                NetworkNote.OfflinePeers -> NetworkPill(
                    text = stringResource(R.string.l1_offline_peers),
                    dotColor = c.accent,
                    onClick = on.onNetworkNote
                )
                NetworkNote.BluetoothOff -> NetworkPill(
                    text = stringResource(R.string.l1_offline_bt_off),
                    dotColor = c.warn,
                    onClick = on.onNetworkNote
                )
                NetworkNote.NearbyOff -> NetworkPill(
                    text = stringResource(R.string.l1_offline_nearby_off),
                    dotColor = c.warn,
                    onClick = on.onNetworkNote
                )
                NetworkNote.Offline -> NetworkPill(
                    text = stringResource(R.string.l1_offline),
                    dotColor = c.warn,
                    onClick = on.onNetworkNote
                )
            }
        }
    }
}

@Composable
private fun NetworkPill(text: String, dotColor: Color, onClick: () -> Unit) {
    Box(
        Modifier
            .height(48.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        StatusPill(text = text, dotColor = dotColor)
    }
}

@Composable
private fun LogoMark(onClick: () -> Unit) {
    val name = stringResource(R.string.app_name)
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .semantics { contentDescription = name }
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Image(
            painter = painterResource(R.drawable.ic_kyrn_mark),
            contentDescription = null,
            modifier = Modifier.size(28.dp)
        )
    }
}

@Composable
private fun FeedTabs(
    selected: FeedTab,
    circlesUnreadCount: Int,
    playInviteCount: Int = 0,
    onSelect: (FeedTab) -> Unit,
    onOpenPlay: () -> Unit
) {
    Row(Modifier.fillMaxWidth()) {
        FeedTabItem(
            label = stringResource(R.string.l1_tab_following),
            selected = selected == FeedTab.Following,
            barWidth = 64.dp,
            onClick = { onSelect(FeedTab.Following) },
            modifier = Modifier.weight(1f)
        )
        FeedTabItem(
            label = stringResource(R.string.l1_tab_for_you),
            selected = selected == FeedTab.ForYou,
            barWidth = 56.dp,
            onClick = { onSelect(FeedTab.ForYou) },
            modifier = Modifier.weight(1f)
        )
        FeedTabItem(
            label = stringResource(R.string.p5_tab_circles),
            selected = selected == FeedTab.Circles,
            barWidth = 56.dp,
            badgeCount = circlesUnreadCount,
            onClick = { onSelect(FeedTab.Circles) },
            modifier = Modifier.weight(1f)
        )
        FeedTabItem(
            label = stringResource(R.string.play_title),
            selected = false,
            barWidth = 44.dp,
            badgeCount = playInviteCount,
            onClick = onOpenPlay,
            role = Role.Button,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun FeedTabItem(
    label: String,
    selected: Boolean,
    barWidth: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    badgeCount: Int = 0,
    role: Role = Role.Tab
) {
    val c = AppTheme.colors
    val textColor by animateColorAsState(if (selected) c.text else c.muted, label = "tab-text-color")
    val barColor by animateColorAsState(if (selected) c.accent else Color.Transparent, label = "tab-bar-color")
    Box(
        modifier
            .height(TabHeight)
            .selectable(selected = selected, onClick = onClick, role = role)
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(
                text = label,
                style = AppTheme.type.body.copy(fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium),
                color = textColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            if (badgeCount > 0) {
                Box(
                    Modifier
                        .defaultMinSize(minWidth = 18.dp, minHeight = 18.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(c.accent)
                        .padding(horizontal = 5.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (badgeCount > 99) "99+" else badgeCount.toString(),
                        style = AppTheme.type.badge,
                        color = c.onAccent
                    )
                }
            }
        }
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .width(barWidth)
                .height(3.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(barColor)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FeedList(state: HomeUiState, on: HomeActions, listState: LazyListState) {
    val c = AppTheme.colors
    val nearEnd by remember(listState, state.posts.size) {
        derivedStateOf {
            val totalPosts = state.posts.size
            if (totalPosts <= 0) {
                false
            } else {
                val lastVisibleIndex = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                lastVisibleIndex >= 0 && lastVisibleIndex >= totalPosts - 1 - LOAD_MORE_PREFETCH_DISTANCE
            }
        }
    }
    val currentOnLoadMore by rememberUpdatedState(on.onLoadMore)
    LaunchedEffect(nearEnd, state.posts.size, state.tab, state.canLoadMore) {
        if (nearEnd && state.canLoadMore) {
            currentOnLoadMore()
        }
    }
    Box(Modifier.fillMaxSize()) {
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = on.onRefresh,
            modifier = Modifier.fillMaxSize()
        ) {
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                items(state.posts, key = { it.id }, contentType = { "post" }) { post ->
                    val cardActions = remember(post.id, post.canDeleteNearby, on.onPostAction, on.onDeleteNearbyPost) {
                        val base = postActions(post.id, on.onPostAction)
                        if (post.canDeleteNearby) {
                            base.copy(onDelete = { on.onDeleteNearbyPost(post.id) })
                        } else {
                            base
                        }
                    }
                    PostCard(post = post, on = cardActions)
                }
                if (state.loadingMore) {
                    item(key = "home-loading-more", contentType = "loading-more") {
                        LoadMoreRow()
                    }
                }
                item(key = "home-bottom-spacer", contentType = "spacer") { Spacer(Modifier.height(96.dp)) }
            }
        }
        AnimatedVisibility(
            visible = state.newPostsCount > 0,
            enter = fadeIn() + slideInVertically { -it / 2 },
            exit = fadeOut() + slideOutVertically { -it / 2 },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 8.dp)
        ) {
            val pillShape = RoundedCornerShape(18.dp)
            Box(
                Modifier
                    .height(48.dp)
                    .clip(pillShape)
                    .clickable(role = Role.Button, onClick = on.onShowNewPosts),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier
                        .height(36.dp)
                        .shadow(6.dp, pillShape, clip = false)
                        .clip(pillShape)
                        .background(c.accent)
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.l1_new_posts),
                        style = AppTheme.type.smallSemi,
                        color = c.onAccent
                    )
                }
            }
        }
    }
}

@Composable
private fun FeedLoadingSkeleton() {
    val c = AppTheme.colors
    Column(Modifier.fillMaxSize()) {
        repeat(3) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(Modifier.size(42.dp).clip(CircleShape).background(c.surface2))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.width(96.dp).height(13.dp).clip(RoundedCornerShape(6.dp)).background(c.surface2))
                        Box(Modifier.width(56.dp).height(13.dp).clip(RoundedCornerShape(6.dp)).background(c.surface2))
                    }
                    Box(Modifier.fillMaxWidth(0.92f).height(13.dp).clip(RoundedCornerShape(6.dp)).background(c.surface2))
                    Box(Modifier.fillMaxWidth(0.68f).height(13.dp).clip(RoundedCornerShape(6.dp)).background(c.surface2))
                }
            }
            HorizontalDivider(thickness = 1.dp, color = c.line)
        }
    }
}

@Composable
private fun FeedEmptyState() {
    val c = AppTheme.colors
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(c.surface2),
            contentAlignment = Alignment.Center
        ) {
            AppIcon(AppIcons.Home, tint = c.muted, size = 24.dp)
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = stringResource(R.string.l1_feed_empty),
            style = AppTheme.type.small,
            color = c.muted,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun LoadMoreRow() {
    val c = AppTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircularProgressIndicator(
            color = c.accent,
            strokeWidth = 2.dp,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = stringResource(R.string.p5_loading),
            style = AppTheme.type.small,
            color = c.muted
        )
    }
}

private const val PREVIEW_KEY = "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"
private const val PREVIEW_KEY_2 = "a1b2c3d4e5f60718293a4b5c6d7e8f9011223344556677889900aabbccddeeff"

private val previewPosts = listOf(
    PostUi(
        id = "p1", pubkey = PREVIEW_KEY_2, name = "Jon Reyes", handle = "@jon", time = "4h",
        text = "Farmers market moves to the old rail yard this Saturday, 9 to 2. Cash or \$KAS both fine.",
        pictures = listOf("preview://a", "preview://b"), replies = "5", reposts = "9", likes = "61",
        tipCount = "22", tipState = TipState.Ready
    ),
    PostUi(
        id = "p2", pubkey = PREVIEW_KEY, name = "Maya Okafor", handle = "@maya", time = "2h",
        text = "Power has been out on our street since noon. This is going out through a neighbour’s phone.",
        pictures = listOf("preview://one"), replies = "12", reposts = "6", likes = "48", tipCount = "14",
        tipState = TipState.Handed
    ),
    PostUi(
        id = "p3", pubkey = PREVIEW_KEY, name = "Maya Okafor", handle = "@maya", time = "1m",
        text = "Waiting for the photo to upload.", replies = "0", reposts = "0", likes = "0", tipCount = "0",
        tipState = TipState.Own, status = PostStatus.WaitingToUploadPhoto
    )
)

private val previewState = HomeUiState(
    avatarPubkey = PREVIEW_KEY,
    avatarName = "Maya Okafor",
    posts = previewPosts
)

@Composable
private fun PreviewFrame(dark: Boolean, content: @Composable () -> Unit) {
    ShellThemeFor(dark = dark, applyToWindow = false) { content() }
}

@Preview(name = "Home · list · dark", heightDp = 844, widthDp = 390)
@Composable
private fun HomeListDark() = PreviewFrame(true) { HomeScreen(previewState, HomeActions()) }

@Preview(name = "Home · list · light", heightDp = 844, widthDp = 390)
@Composable
private fun HomeListLight() = PreviewFrame(false) { HomeScreen(previewState, HomeActions()) }

@Preview(name = "Home · For You · dark", heightDp = 844, widthDp = 390)
@Composable
private fun HomeForYouDark() = PreviewFrame(true) {
    HomeScreen(previewState.copy(tab = FeedTab.ForYou, newPostsCount = 3), HomeActions())
}

@Preview(name = "Home · offline, via nearby · light", heightDp = 844, widthDp = 390)
@Composable
private fun HomeOfflineNearbyLight() = PreviewFrame(false) {
    HomeScreen(previewState.copy(network = NetworkNote.OfflineNearby), HomeActions())
}

@Preview(name = "Home · offline · dark", heightDp = 844, widthDp = 390)
@Composable
private fun HomeOfflineDark() = PreviewFrame(true) {
    HomeScreen(previewState.copy(network = NetworkNote.Offline), HomeActions())
}

@Preview(name = "Home · loading · light", heightDp = 844, widthDp = 390)
@Composable
private fun HomeLoadingLight() = PreviewFrame(false) {
    HomeScreen(previewState.copy(content = FeedContent.Loading, posts = emptyList()), HomeActions())
}

@Preview(name = "Home · empty · dark", heightDp = 844, widthDp = 390)
@Composable
private fun HomeEmptyDark() = PreviewFrame(true) {
    HomeScreen(previewState.copy(content = FeedContent.Empty, posts = emptyList()), HomeActions())
}
