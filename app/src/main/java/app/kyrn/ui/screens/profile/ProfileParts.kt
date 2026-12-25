package app.kyrn.ui.screens.profile

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.AvatarLogic
import app.kyrn.ui.kit.BackButton
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.common.RemoteImage
import app.kyrn.ui.screens.post.AuthorAvatar

enum class ProfileTab { Posts, Replies, Media }

data class ProfileHeader(
    val pubkey: String,
    val name: String,
    val handle: String,
    val bio: String,
    val avatarUrl: String? = null,
    val bannerUrl: String? = null,
    val postCount: Int = 0,
    val following: Int = 0,
    val followers: Int = 0,
    val followersCapped: Boolean = false,
    val nearbyNow: Boolean = false,
    val sourceLabel: String? = null,
    val verifiedNip05: String? = null
)

@Composable
internal fun ProfileTopBar(name: String, postCount: Int, onBack: () -> Unit) {
    val c = AppTheme.colors
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BackButton(contentDescription = stringResource(R.string.p5_back), onClick = onBack)
            Column(Modifier.weight(1f).padding(start = 6.dp, end = 8.dp)) {
                Text(
                    text = name,
                    style = AppTheme.type.name,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = pluralStringResource(R.plurals.l1_posts_count, postCount, postCount),
                    style = AppTheme.type.micro,
                    color = c.muted
                )
            }
        }
        HorizontalDivider(thickness = 1.dp, color = c.line)
    }
}

@Composable
internal fun ProfileBanner(pubkey: String, bannerUrl: String?) {
    val c = AppTheme.colors
    Box(Modifier.fillMaxWidth().height(112.dp).background(c.surface2)) {
        if (bannerUrl != null) {
            RemoteImage(bannerUrl, null, Modifier.fillMaxSize())
        } else {
            Box(
                Modifier
                    .fillMaxSize()
                    .alpha(0.4f)
                    .background(Color(AvatarLogic.colorFor(pubkey)))
            )
        }
    }
}

@Composable
internal fun ProfileAvatarRow(
    pubkey: String,
    name: String,
    avatarUrl: String?,
    actions: @Composable RowScope.() -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(44.dp),
        verticalAlignment = Alignment.Bottom
    ) {
        Box(
            Modifier
                .requiredSize(80.dp)
                .clip(CircleShape)
                .background(AppTheme.colors.bg)
                .padding(4.dp)
        ) {
            AuthorAvatar(pubkey = pubkey, name = name, pictureUrl = avatarUrl, size = 72.dp)
        }
        Spacer(Modifier.weight(1f))
        actions()
    }
}

@Composable
internal fun ProfileNameBlock(header: ProfileHeader) {
    val c = AppTheme.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 10.dp)) {
        Text(text = header.name, style = AppTheme.type.title2, color = c.text)
        if (!header.verifiedNip05.isNullOrBlank()) {
            Row(
                modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Box(
                    Modifier
                        .size(15.dp)
                        .clip(CircleShape)
                        .background(c.accent, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    AppIcon(
                        AppIcons.Check,
                        tint = c.onAccent,
                        size = 10.dp,
                        contentDescription = stringResource(R.string.l1_nip05_verified)
                    )
                }
                Text(
                    text = header.verifiedNip05,
                    style = AppTheme.type.small,
                    color = c.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(text = header.handle, style = AppTheme.type.small, color = c.muted)
            header.sourceLabel?.let { label ->
                Text(text = "· $label", style = AppTheme.type.small, color = c.muted)
            }
            if (header.nearbyNow) {
                Box(
                    Modifier
                        .height(20.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(c.accentSoft)
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.l1_nearby_now),
                        style = AppTheme.type.badge,
                        color = c.accent
                    )
                }
            }
        }
        if (header.bio.isNotBlank()) {
            Text(
                text = header.bio,
                style = AppTheme.type.body,
                color = c.text,
                modifier = Modifier.padding(top = 10.dp)
            )
        }
    }
}

@Composable
internal fun FollowCounts(
    following: Int,
    followers: Int,
    followersCapped: Boolean = false,
    onFollowing: (() -> Unit)? = null,
    onFollowers: (() -> Unit)? = null
) {
    val c = AppTheme.colors
    val followingLabel = stringResource(R.string.l1_following)
    val followersLabel = stringResource(R.string.l1_followers)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(top = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        val followingMod = if (onFollowing != null) {
            Modifier
                .heightIn(min = 36.dp)
                .clip(RoundedCornerShape(10.dp))
                .clickable(role = Role.Button, onClick = onFollowing)
                .padding(horizontal = 4.dp, vertical = 6.dp)
        } else {
            Modifier.padding(vertical = 6.dp)
        }
        Box(followingMod, contentAlignment = Alignment.CenterStart) {
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = c.text)) { append(following.toString()) }
                    withStyle(SpanStyle(color = c.muted)) { append(" $followingLabel") }
                },
                style = AppTheme.type.smallSemi
            )
        }
        val followersMod = if (onFollowers != null) {
            Modifier
                .heightIn(min = 36.dp)
                .clip(RoundedCornerShape(10.dp))
                .clickable(role = Role.Button, onClick = onFollowers)
                .padding(horizontal = 4.dp, vertical = 6.dp)
        } else {
            Modifier.padding(vertical = 6.dp)
        }
        Box(followersMod, contentAlignment = Alignment.CenterStart) {
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = c.text)) {
                        append(followers.toString() + if (followersCapped) "+" else "")
                    }
                    withStyle(SpanStyle(color = c.muted)) { append(" $followersLabel") }
                },
                style = AppTheme.type.smallSemi
            )
        }
    }
}

@Composable
internal fun ProfileTabRow(selected: ProfileTab, onSelect: (ProfileTab) -> Unit) {
    val c = AppTheme.colors
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(top = 12.dp)) {
            ProfileTabItem(
                label = stringResource(R.string.l1_tab_posts),
                selected = selected == ProfileTab.Posts,
                modifier = Modifier.weight(1f),
                onClick = { onSelect(ProfileTab.Posts) }
            )
            ProfileTabItem(
                label = stringResource(R.string.l1_tab_replies),
                selected = selected == ProfileTab.Replies,
                modifier = Modifier.weight(1f),
                onClick = { onSelect(ProfileTab.Replies) }
            )
            ProfileTabItem(
                label = stringResource(R.string.l1_tab_media),
                selected = selected == ProfileTab.Media,
                modifier = Modifier.weight(1f),
                onClick = { onSelect(ProfileTab.Media) }
            )
        }
        HorizontalDivider(thickness = 1.dp, color = c.line)
    }
}

@Composable
private fun ProfileTabItem(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val textColor by animateColorAsState(if (selected) c.text else c.muted, label = "profile-tab-text")
    val barColor by animateColorAsState(if (selected) c.accent else Color.Transparent, label = "profile-tab-bar")
    Box(
        modifier
            .height(48.dp)
            .selectable(selected = selected, onClick = onClick, role = Role.Tab),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = AppTheme.type.smallBold.copy(fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal),
            color = textColor
        )
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .width(44.dp)
                .height(3.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(barColor)
        )
    }
}

@Composable
internal fun ProfileEmptyTab(tab: ProfileTab) {
    val text = when (tab) {
        ProfileTab.Posts -> stringResource(R.string.l1_profile_empty_posts)
        ProfileTab.Replies -> stringResource(R.string.l1_profile_empty_replies)
        ProfileTab.Media -> stringResource(R.string.l1_profile_empty_media)
    }
    Box(Modifier.fillMaxWidth().padding(vertical = 40.dp), contentAlignment = Alignment.Center) {
        Text(text = text, style = AppTheme.type.small, color = AppTheme.colors.muted)
    }
}

@Composable
internal fun ProfileRoundButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    description: String,
    tint: Color = AppTheme.colors.text,
    onClick: () -> Unit,
    iconContent: (@Composable () -> Unit)? = null
) {
    val c = AppTheme.colors
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .semantics { contentDescription = description }
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .border(1.dp, c.line2, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            if (iconContent != null) {
                iconContent()
            } else if (icon != null) {
                AppIcon(icon, tint = tint, size = 18.dp)
            }
        }
    }
}

@Composable
internal fun TipsToWalletLine(modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        AppIcon(AppIcons.DollarCoin, tint = c.muted, size = 16.dp)
        Text(
            text = stringResource(R.string.l1_tips_in_wallet),
            style = AppTheme.type.caption,
            color = c.muted
        )
    }
}
