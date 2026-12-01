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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.AppIcon
import com.bitchat.android.ui.kit.icons.AppIcons
import com.bitchat.android.ui.screens.post.PostAction
import com.bitchat.android.ui.screens.post.PostCard
import com.bitchat.android.ui.screens.post.PostUi
import com.bitchat.android.ui.screens.post.postActions

/**
 * Your own profile. Same sections as another person's, with Edit profile in place of the
 * follow buttons, your npub (copy on tap) and the line that tips go to your in-app wallet.
 */
data class OwnProfileUiState(
    val header: ProfileHeader,
    /** Your npub, already shortened for display ("npub1x7q…k3q9"). */
    val npub: String,
    val tab: ProfileTab = ProfileTab.Posts,
    val items: List<PostUi> = emptyList(),
    val tipsGoToInAppWallet: Boolean = true
)

data class OwnProfileActions(
    val onBack: () -> Unit = {},
    val onEditProfile: () -> Unit = {},
    val onCopyNpub: () -> Unit = {},
    val onTab: (ProfileTab) -> Unit = {},
    val onPostAction: (postId: String, action: PostAction) -> Unit = { _, _ -> },
    val onOpenFollowing: () -> Unit = {},
    val onOpenFollowers: () -> Unit = {}
)

@Composable
fun OwnProfileScreen(state: OwnProfileUiState, on: OwnProfileActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val header = state.header
    Column(modifier.fillMaxSize().background(c.bg)) {
        ProfileTopBar(name = header.name, postCount = header.postCount, onBack = on.onBack)
        LazyColumn(Modifier.fillMaxSize()) {
            item(key = "header") {
                Column {
                    ProfileBanner(pubkey = header.pubkey, bannerUrl = header.bannerUrl)
                    ProfileAvatarRow(pubkey = header.pubkey, name = header.name, avatarUrl = header.avatarUrl) {
                        EditProfileButton(onClick = on.onEditProfile)
                    }
                    ProfileNameBlock(header = header)
                    NpubChip(npub = state.npub, onCopy = on.onCopyNpub)
                    if (state.tipsGoToInAppWallet) {
                        TipsToWalletLine(Modifier.padding(start = 16.dp, top = 4.dp))
                    }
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
private fun EditProfileButton(onClick: () -> Unit) {
    val c = AppTheme.colors
    val label = stringResource(R.string.l1_edit_profile)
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
                .border(1.dp, c.line2, RoundedCornerShape(20.dp))
                .padding(horizontal = 18.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(text = label, style = AppTheme.type.smallSemi, color = c.text)
        }
    }
}

/** Your npub in a small outlined pill with a copy icon. Tapping copies it. */
@Composable
private fun NpubChip(npub: String, onCopy: () -> Unit) {
    val c = AppTheme.colors
    val copy = stringResource(R.string.l1_copy_npub)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, top = 6.dp)
    ) {
        Box(
            Modifier
                .heightIn(min = 38.dp)
                .clip(RoundedCornerShape(15.dp))
                .semantics { contentDescription = copy }
                .clickable(role = Role.Button, onClick = onCopy),
            contentAlignment = Alignment.Center
        ) {
            Row(
                Modifier
                    .height(30.dp)
                    .clip(RoundedCornerShape(15.dp))
                    .border(1.dp, c.line2, RoundedCornerShape(15.dp))
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AppIcon(AppIcons.Copy, tint = c.muted, size = 14.dp)
                Text(text = npub, style = AppTheme.type.micro, color = c.muted)
            }
        }
    }
}

// ---------- previews (fake data only) ----------

private const val PREVIEW_KEY = "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"

private val previewHeader = ProfileHeader(
    pubkey = PREVIEW_KEY,
    name = "Maya Okafor",
    handle = "@maya",
    bio = "Water, power and the farmers market. Ask me anything about the bus stop.",
    postCount = 37,
    following = 84,
    followers = 212
)

private val previewPost = PostUi(
    id = "m1", pubkey = PREVIEW_KEY, name = "Maya Okafor", handle = "@maya", time = "1d",
    text = "Water point at the school gym is open till 8 tonight. Bring your own bottles.",
    replies = "6", reposts = "11", likes = "34", tipCount = "4"
)

@Composable
private fun PreviewFrame(dark: Boolean, content: @Composable () -> Unit) {
    ShellThemeFor(dark = dark, applyToWindow = false) { content() }
}

@Preview(name = "Own profile · posts · dark", heightDp = 844, widthDp = 390)
@Composable
private fun OwnProfileDark() = PreviewFrame(true) {
    OwnProfileScreen(
        OwnProfileUiState(previewHeader, npub = "npub1x7q…k3q9", items = listOf(previewPost)),
        OwnProfileActions()
    )
}

@Preview(name = "Own profile · no posts · light", heightDp = 844, widthDp = 390)
@Composable
private fun OwnProfileEmptyLight() = PreviewFrame(false) {
    OwnProfileScreen(OwnProfileUiState(previewHeader, npub = "npub1x7q…k3q9"), OwnProfileActions())
}
