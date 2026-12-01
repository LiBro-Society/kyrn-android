package com.bitchat.android.ui.screens.profile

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
import com.bitchat.android.R
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.KaspaCoinIcon
import com.bitchat.android.ui.kit.icons.AppIcons
import com.bitchat.android.ui.screens.post.PostAction
import com.bitchat.android.ui.screens.post.PostCard
import com.bitchat.android.ui.screens.post.PostUi
import com.bitchat.android.ui.screens.post.postActions

/**
 * Another person's profile. [items] are the posts, replies or media for [tab] (the caller filters).
 * [isFollowing] switches the follow button between Follow and Following.
 */
data class ProfileUiState(
    val header: ProfileHeader,
    val isFollowing: Boolean = false,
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
                        ProfileRoundButton(
                            icon = AppIcons.Mail,
                            description = stringResource(R.string.l1_action_message),
                            tint = c.text,
                            onClick = on.onMessage
                        )
                        ProfileRoundButton(
                            description = stringResource(R.string.l1_action_tip_profile),
                            onClick = on.onTip,
                            iconContent = { KaspaCoinIcon(size = 20.dp) }
                        )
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

/** Follow / Following pill. Following is outlined; Follow is filled. */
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

// ---------- previews (fake data only) ----------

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
    ProfileScreen(ProfileUiState(previewHeader, items = listOf(previewPost)), ProfileActions())
}

@Preview(name = "Profile · following, light", heightDp = 844, widthDp = 390)
@Composable
private fun ProfileFollowingLight() = PreviewFrame(false) {
    ProfileScreen(ProfileUiState(previewHeader.copy(nearbyNow = false), isFollowing = true, items = listOf(previewPost)), ProfileActions())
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
