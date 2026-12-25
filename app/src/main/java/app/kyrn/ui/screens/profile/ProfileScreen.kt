package app.kyrn.ui.screens.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.post.PostAction
import app.kyrn.ui.screens.post.PostCard
import app.kyrn.ui.screens.post.PostUi
import app.kyrn.ui.screens.post.postActions

data class ProfileUiState(
    val header: ProfileHeader,
    val isFollowing: Boolean = false,
    val canMessage: Boolean = true,
    val canTip: Boolean = false,
    val tab: ProfileTab = ProfileTab.Posts,
    val items: List<PostUi> = emptyList()
)

data class ProfileActions(
    val onBack: () -> Unit = {},
    val onMessage: () -> Unit = {},
    val onTip: () -> Unit = {},
    val onToggleFollow: () -> Unit = {},
    val onTab: (ProfileTab) -> Unit = {},
    val onPostAction: (postId: String, action: PostAction) -> Unit = { _, _ -> },
    val onOpenFollowing: () -> Unit = {},
    val onOpenFollowers: () -> Unit = {}
)

@Composable
fun ProfileScreen(state: ProfileUiState, on: ProfileActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val header = state.header
    Column(modifier.fillMaxSize().background(c.bg)) {
        ProfileTopBar(name = header.name, postCount = header.postCount, onBack = on.onBack)
        LazyColumn(Modifier.fillMaxSize()) {
            item(key = "header") {
                Column {
                    ProfileBanner(pubkey = header.pubkey, bannerUrl = header.bannerUrl)
                    ProfileAvatarRow(pubkey = header.pubkey, name = header.name, avatarUrl = header.avatarUrl) {
                        if (state.canMessage) {
                            ProfileRoundButton(
                                icon = AppIcons.Mail,
                                description = stringResource(R.string.l1_action_message),
                                tint = c.text,
                                onClick = on.onMessage
                            )
                        }
                        if (state.canTip) {
                            ProfileRoundButton(
                                icon = AppIcons.DollarCoin,
                                description = stringResource(R.string.l1_action_tip_profile),
                                tint = c.text,
                                onClick = on.onTip
                            )
                        }
                        FollowButton(following = state.isFollowing, onClick = on.onToggleFollow)
                    }
                    ProfileNameBlock(header = header)
                    FollowCounts(
                        following = header.following,
                        followers = header.followers,
                        followersCapped = header.followersCapped,
                        onFollowing = on.onOpenFollowing,
                        onFollowers = on.onOpenFollowers
                    )
                    ProfileTabRow(selected = state.tab, onSelect = on.onTab)
                }
            }
            if (state.items.isEmpty()) {
                item(key = "empty") { ProfileEmptyTab(tab = state.tab) }
            } else {
                items(state.items, key = { it.id }) { post ->
                    PostCard(post = post, on = postActions(post.id, on.onPostAction))
                }
            }
            item(key = "bottom") { Spacer(Modifier.height(96.dp)) }
        }
    }
}

@Composable
private fun FollowButton(following: Boolean, onClick: () -> Unit) {
    val c = AppTheme.colors
    val label = stringResource(if (following) R.string.l1_following else R.string.l1_follow)
    val fill = if (following) Color.Transparent else c.text
    val content = if (following) c.text else c.bg
    val edge = if (following) c.line2 else c.text
    Box(
        Modifier
            .height(48.dp)
            .clip(RoundedCornerShape(20.dp))
            .semantics { contentDescription = label }
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier
                .height(40.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(fill)
                .border(1.dp, edge, RoundedCornerShape(20.dp))
                .padding(horizontal = 18.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(text = label, style = AppTheme.type.smallSemi, color = content)
        }
    }
}

private const val PREVIEW_KEY = "a1b2c3d4e5f60718293a4b5c6d7e8f9011223344556677889900aabbccddeeff"

private val previewHeader = ProfileHeader(
    pubkey = PREVIEW_KEY,
    name = "Lina Park",
    handle = "@lina",
    bio = "Notes from the bus stop and the hill road. Fog most mornings.",
    postCount = 49,
    following = 128,
    followers = 301,
    nearbyNow = true
)

private val previewPost = PostUi(
    id = "p6", pubkey = PREVIEW_KEY, name = "Lina Park", handle = "@lina", time = "8h",
    text = "Fog on the hill road this morning.", pictures = listOf("preview://hill"),
    replies = "4", reposts = "2", likes = "27", tipCount = "3"
)

@Composable
private fun PreviewFrame(dark: Boolean, content: @Composable () -> Unit) {
    ShellThemeFor(dark = dark, applyToWindow = false) { content() }
}

@Preview(name = "Profile · posts · dark", heightDp = 844, widthDp = 390)
@Composable
private fun ProfileDark() = PreviewFrame(true) {
    ProfileScreen(ProfileUiState(previewHeader, canTip = true, items = listOf(previewPost)), ProfileActions())
}

@Preview(name = "Profile · following · light", heightDp = 844, widthDp = 390)
@Composable
private fun ProfileFollowingLight() = PreviewFrame(false) {
    ProfileScreen(
        ProfileUiState(previewHeader.copy(nearbyNow = false), isFollowing = true, canTip = true, items = listOf(previewPost)),
        ProfileActions()
    )
}

@Preview(name = "Profile · bridged from Bluesky · light", heightDp = 844, widthDp = 390)
@Composable
private fun ProfileBridgedLight() = PreviewFrame(false) {
    ProfileScreen(
        ProfileUiState(
            header = previewHeader.copy(name = "Sam Rivera", handle = "@sam", nearbyNow = false, sourceLabel = "Bluesky"),
            items = listOf(previewPost)
        ),
        ProfileActions()
    )
}

@Preview(name = "Profile · bridged from Bluesky · dark", heightDp = 844, widthDp = 390)
@Composable
private fun ProfileBridgedDark() = PreviewFrame(true) {
    ProfileScreen(
        ProfileUiState(
            header = previewHeader.copy(name = "Sam Rivera", handle = "@sam", nearbyNow = false, sourceLabel = "Bluesky"),
            items = listOf(previewPost)
        ),
        ProfileActions()
    )
}

@Preview(name = "Profile · Base-only tippable · light", heightDp = 844, widthDp = 390)
@Composable
private fun ProfileBaseOnlyLight() = PreviewFrame(false) {
    ProfileScreen(
        ProfileUiState(
            header = previewHeader.copy(name = "Maya Okafor", handle = "@maya", nearbyNow = false),
            canTip = true,
            items = listOf(previewPost)
        ),
        ProfileActions()
    )
}

@Preview(name = "Profile · Base-only tippable · dark", heightDp = 844, widthDp = 390)
@Composable
private fun ProfileBaseOnlyDark() = PreviewFrame(true) {
    ProfileScreen(
        ProfileUiState(
            header = previewHeader.copy(name = "Maya Okafor", handle = "@maya", nearbyNow = false),
            canTip = true,
            items = listOf(previewPost)
        ),
        ProfileActions()
    )
}

@Preview(name = "Profile · bridged tip hidden · dark", heightDp = 844, widthDp = 390)
@Composable
private fun ProfileBridgedHiddenDark() = PreviewFrame(true) {
    ProfileScreen(
        ProfileUiState(
            header = previewHeader.copy(bio = "Bridged from Bluesky"),
            canTip = false
        ),
        ProfileActions()
    )
}

@Preview(name = "Profile · replies empty · dark", heightDp = 844, widthDp = 390)
@Composable
private fun ProfileRepliesEmptyDark() = PreviewFrame(true) {
    ProfileScreen(ProfileUiState(previewHeader, tab = ProfileTab.Replies), ProfileActions())
}

@Preview(name = "Profile · media empty · light", heightDp = 844, widthDp = 390)
@Composable
private fun ProfileMediaEmptyLight() = PreviewFrame(false) {
    ProfileScreen(ProfileUiState(previewHeader, tab = ProfileTab.Media), ProfileActions())
}
