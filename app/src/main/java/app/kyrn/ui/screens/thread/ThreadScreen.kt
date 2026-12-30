package app.kyrn.ui.screens.thread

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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.NearbyRadioState
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.BackButton
import app.kyrn.ui.kit.IconButton48
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.common.ComposerVideoPreview
import app.kyrn.ui.screens.common.MediaStatusBar
import app.kyrn.ui.screens.common.OfflineRadioStrip
import app.kyrn.ui.screens.common.RemoteImage
import app.kyrn.ui.screens.post.AuthorAvatar
import app.kyrn.ui.screens.post.LinkifiedPostText
import app.kyrn.ui.screens.post.PostAction
import app.kyrn.ui.screens.post.PostActionRow
import app.kyrn.ui.screens.post.PostPictures
import app.kyrn.ui.screens.post.PostUi
import app.kyrn.ui.screens.post.PostVideo
import app.kyrn.ui.screens.post.QuotedPostCard
import app.kyrn.ui.screens.post.TipNote
import app.kyrn.ui.screens.post.TipState
import app.kyrn.ui.screens.post.VideoUi
import app.kyrn.ui.screens.post.postActions

data class ReplyUi(
    val id: String,
    val pubkey: String,
    val name: String,
    val handle: String,
    val time: String,
    val text: String,
    val avatarUrl: String? = null,
    val pictures: List<String> = emptyList(),
    val picturesHidden: Boolean = false,
    val video: VideoUi? = null,
    val status: String? = null,
    val isNearby: Boolean = false,
    val canDelete: Boolean = false
)

data class ThreadUiState(
    val post: PostUi,
    val timestamp: String,
    val replies: List<ReplyUi> = emptyList(),
    val replyText: String = "",
    val replyPhotos: List<String> = emptyList(),
    val replyHasVideo: Boolean = false,
    val replyVideoThumb: String? = null,
    val replyVideoDuration: String? = null,
    val sendingReply: Boolean = false,
    val sendingLabel: String? = null,
    val sendingProgress: Float? = null,
    val canCancelReply: Boolean = false,
    val offlineRadioState: NearbyRadioState = NearbyRadioState.READY
)

data class ThreadActions(
    val onBack: () -> Unit = {},
    val onOpenAuthor: () -> Unit = {},
    val onOpenReplyAuthor: (pubkey: String) -> Unit = {},
    val onOpenQuoted: (postId: String) -> Unit = {},
    val onPostAction: (postId: String, action: PostAction) -> Unit = { _, _ -> },
    val onReplyTextChange: (String) -> Unit = {},
    val onAddReplyMedia: () -> Unit = {},
    val onRemoveReplyPhoto: (String) -> Unit = {},
    val onRemoveReplyVideo: () -> Unit = {},
    val onCancelSendReply: () -> Unit = {},
    val onSendReply: () -> Unit = {},
    val onFixRadio: () -> Unit = {}
)

@Composable
fun ThreadScreen(state: ThreadUiState, on: ThreadActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Column(modifier.fillMaxSize().background(c.bg)) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BackButton(contentDescription = stringResource(R.string.p5_back), onClick = on.onBack)
            Text(
                text = stringResource(R.string.l1_thread_title),
                style = AppTheme.type.title3,
                color = c.text,
                modifier = Modifier.padding(start = 6.dp)
            )
        }
        HorizontalDivider(thickness = 1.dp, color = c.line)
        LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
            item(key = "main-post", contentType = "main-post") { MainPost(state = state, on = on) }
            items(state.replies, key = { it.id }, contentType = { "reply" }) { reply ->
                ReplyRow(
                    reply = reply,
                    onOpenAuthor = { on.onOpenReplyAuthor(reply.pubkey) },
                    onLoadPicture = { on.onPostAction(reply.id, PostAction.LoadPicture) },
                    onPlayVideo = { on.onPostAction(reply.id, PostAction.PlayVideo) },
                    onDelete = { on.onPostAction(reply.id, PostAction.Delete) }
                )
                HorizontalDivider(thickness = 1.dp, color = c.line)
            }
            item(key = "thread-spacer", contentType = "spacer") { Spacer(Modifier.height(24.dp)) }
        }
        HorizontalDivider(thickness = 1.dp, color = c.line)
        if (state.offlineRadioState.isUnavailableForOffline) {
            OfflineRadioStrip(
                radioState = state.offlineRadioState,
                onFix = on.onFixRadio,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
        ReplyBar(
            text = state.replyText,
            photos = state.replyPhotos,
            hasVideo = state.replyHasVideo,
            videoThumb = state.replyVideoThumb,
            videoDuration = state.replyVideoDuration,
            sending = state.sendingReply,
            sendingLabel = state.sendingLabel,
            sendingProgress = state.sendingProgress,
            canCancel = state.canCancelReply,
            onChange = on.onReplyTextChange,
            onAddMedia = on.onAddReplyMedia,
            onRemovePhoto = on.onRemoveReplyPhoto,
            onRemoveVideo = on.onRemoveReplyVideo,
            onCancelSend = on.onCancelSendReply,
            onSend = on.onSendReply
        )
    }
}

@Composable
private fun MainPost(state: ThreadUiState, on: ThreadActions) {
    val c = AppTheme.colors
    val post = state.post
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, top = 14.dp, end = 16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .clickable(role = Role.Button, onClick = on.onOpenAuthor),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                AuthorAvatar(pubkey = post.pubkey, name = post.name, pictureUrl = post.avatarUrl, size = 46.dp)
                Column {
                    Text(
                        text = post.name,
                        style = AppTheme.type.bodySemi.copy(fontSize = 16.sp),
                        color = c.text
                    )
                    if (post.handle.isNotBlank()) {
                        Text(text = post.handle, style = AppTheme.type.small, color = c.muted)
                    }
                }
            }
            if (post.canDelete) {
                IconButton48(
                    icon = AppIcons.Close,
                    contentDescription = stringResource(R.string.p5_delete_post),
                    onClick = { on.onPostAction(post.id, PostAction.Delete) },
                    tint = c.muted,
                    iconSize = 18.dp
                )
            }
        }
        LinkifiedPostText(
            text = post.text,
            style = AppTheme.type.title3.copy(fontWeight = FontWeight.Normal, lineHeight = 26.sp),
            color = c.text,
            onTextClick = null,
            modifier = Modifier.padding(top = 12.dp)
        )
        PostPictures(
            pictures = post.pictures,
            hidden = post.picturesHidden,
            onOpen = {},
            onLoad = { on.onPostAction(post.id, PostAction.LoadPicture) },
            modifier = Modifier.padding(top = 12.dp)
        )
        post.video?.let { video ->
            PostVideo(
                video = video,
                onPlay = { on.onPostAction(post.id, PostAction.PlayVideo) },
                modifier = Modifier.padding(top = 12.dp),
                allowSyntheticThirdPartyThumb = !post.isNearbyOnly
            )
        }
        post.quotedPost?.let { quoted ->
            QuotedPostCard(
                quoted = quoted,
                onClick = { on.onOpenQuoted(quoted.id) },
                modifier = Modifier.padding(top = 12.dp)
            )
        }
        Text(
            text = state.timestamp,
            style = AppTheme.type.small,
            color = c.muted,
            modifier = Modifier.padding(top = 12.dp)
        )
        HorizontalDivider(
            thickness = 1.dp,
            color = c.line,
            modifier = Modifier.padding(top = 12.dp)
        )
        StatsRow(post = post)
        HorizontalDivider(thickness = 1.dp, color = c.line)
        PostActionRow(
            post = post,
            on = postActions(post.id, on.onPostAction),
            showCounts = false,
            iconSize = 20.dp,
            arrangement = Arrangement.SpaceAround,
            modifier = Modifier.padding(vertical = 2.dp)
        )
        HorizontalDivider(thickness = 1.dp, color = c.line)
        if (post.tipState == TipState.Queued || post.tipState == TipState.Handed) {
            TipNote(post = post, plain = true)
        }
    }
}

@Composable
private fun StatsRow(post: PostUi) {
    val c = AppTheme.colors
    val reposts = stringResource(R.string.l1_stat_reposts)
    val likes = stringResource(R.string.l1_stat_likes)
    val inTips = stringResource(R.string.l1_stat_tips)
    val tipsWord = stringResource(R.string.l1_stat_tip_count)
    val statStyle = AppTheme.type.small
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = buildAnnotatedString {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = c.text)) { append(post.reposts) }
                withStyle(SpanStyle(color = c.muted)) { append(" $reposts") }
            },
            style = statStyle
        )
        Text(
            text = buildAnnotatedString {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = c.text)) { append(post.likes) }
                withStyle(SpanStyle(color = c.muted)) { append(" $likes") }
            },
            style = statStyle
        )
        if (post.tipState == TipState.Own || post.canTip) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = post.tipCount,
                    style = statStyle.copy(fontWeight = FontWeight.Bold),
                    color = c.accent
                )
                Icon(
                    imageVector = AppIcons.DollarCoin,
                    contentDescription = null,
                    tint = c.accent,
                    modifier = Modifier.size(15.dp)
                )
                Text(
                    text = if (post.tipsAreCount) tipsWord else inTips,
                    style = statStyle,
                    color = c.muted
                )
            }
        }
    }
}

@Composable
private fun ReplyRow(
    reply: ReplyUi,
    onOpenAuthor: () -> Unit = {},
    onLoadPicture: () -> Unit = {},
    onPlayVideo: () -> Unit = {},
    onDelete: () -> Unit = {}
) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(Modifier.clickable(role = Role.Button, onClick = onOpenAuthor)) {
            AuthorAvatar(pubkey = reply.pubkey, name = reply.name, pictureUrl = reply.avatarUrl, size = 38.dp)
        }
        Column(Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clickable(role = Role.Button, onClick = onOpenAuthor),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = reply.name,
                        style = AppTheme.type.smallSemi,
                        color = c.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = when {
                            reply.handle.isBlank() -> reply.time
                            reply.time.isBlank() -> reply.handle
                            else -> stringResource(R.string.l1_handle_time, reply.handle, reply.time)
                        },
                        style = AppTheme.type.small,
                        color = c.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (reply.isNearby) {
                        NearbyReplyBadge()
                    }
                }
                if (reply.canDelete) {
                    IconButton48(
                        icon = AppIcons.Close,
                        contentDescription = stringResource(R.string.p5_delete_post),
                        onClick = onDelete,
                        tint = c.muted,
                        iconSize = 16.dp
                    )
                }
            }
            if (reply.text.isNotBlank()) {
                LinkifiedPostText(
                    text = reply.text,
                    style = AppTheme.type.body,
                    color = c.text,
                    onTextClick = null,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            if (reply.pictures.isNotEmpty()) {
                PostPictures(
                    pictures = reply.pictures,
                    hidden = reply.picturesHidden,
                    onOpen = {},
                    onLoad = onLoadPicture,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
            reply.video?.let { video ->
                PostVideo(
                    video = video,
                    onPlay = onPlayVideo,
                    modifier = Modifier.padding(top = 8.dp),
                    allowSyntheticThirdPartyThumb = !reply.isNearby
                )
            }
            reply.status?.let { status ->
                Text(
                    text = status,
                    style = AppTheme.type.micro,
                    color = c.warn,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
    }
}

@Composable
private fun NearbyReplyBadge() {
    val c = AppTheme.colors
    Box(
        Modifier
            .height(20.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(c.accentSoft)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = stringResource(R.string.l1_badge_nearby),
            style = AppTheme.type.badge,
            color = c.accent,
            maxLines = 1
        )
    }
}

@Composable
private fun ReplyBar(
    text: String,
    photos: List<String>,
    hasVideo: Boolean,
    videoThumb: String?,
    videoDuration: String?,
    sending: Boolean,
    sendingLabel: String?,
    sendingProgress: Float?,
    canCancel: Boolean,
    onChange: (String) -> Unit,
    onAddMedia: () -> Unit,
    onRemovePhoto: (String) -> Unit,
    onRemoveVideo: () -> Unit,
    onCancelSend: () -> Unit,
    onSend: () -> Unit
) {
    val c = AppTheme.colors
    val canSend = !sending && (text.isNotBlank() || photos.isNotEmpty() || hasVideo)
    val placeholder = stringResource(R.string.l1_reply_placeholder)
    Column(
        Modifier
            .fillMaxWidth()
            .background(c.bg)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (photos.isNotEmpty()) {
            val removeDesc = stringResource(R.string.l1_remove_photo)
            LazyRow(
                Modifier.padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(photos, key = { it }) { uri ->
                    Box(Modifier.size(64.dp)) {
                        RemoteImage(
                            url = uri,
                            description = null,
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(10.dp))
                                .border(1.dp, c.line, RoundedCornerShape(10.dp)),
                            userApproved = true
                        )
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .offset(x = 12.dp, y = (-12).dp)
                                .size(48.dp)
                                .clip(CircleShape)
                                .semantics { contentDescription = removeDesc }
                                .clickable(enabled = !sending, role = Role.Button) { onRemovePhoto(uri) },
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                Modifier
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .background(Color(0x99000000)),
                                contentAlignment = Alignment.Center
                            ) {
                                AppIcon(AppIcons.Close, tint = Color.White, size = 12.dp)
                            }
                        }
                    }
                }
            }
        }
        if (hasVideo) {
            ComposerVideoPreview(
                thumbnailUri = videoThumb,
                duration = videoDuration,
                onRemove = onRemoveVideo,
                width = 112.dp,
                height = 72.dp,
                enabled = !sending,
                modifier = Modifier.padding(horizontal = 8.dp)
            )
        }
        if (sending && !sendingLabel.isNullOrBlank()) {
            MediaStatusBar(
                label = sendingLabel,
                progress = sendingProgress,
                canCancel = canCancel,
                onCancel = onCancelSend
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            IconButton48(
                icon = AppIcons.Image,
                contentDescription = stringResource(R.string.l1_add_media),
                onClick = onAddMedia,
                tint = c.accent,
                iconSize = 20.dp,
                enabled = !sending
            )
            BasicTextField(
                value = text,
                onValueChange = onChange,
                singleLine = false,
                maxLines = 4,
                textStyle = AppTheme.type.body.copy(color = c.text),
                cursorBrush = SolidColor(c.accent),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 44.dp, max = 112.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .border(1.dp, c.line2, RoundedCornerShape(22.dp))
                    .background(c.surface)
                    .padding(horizontal = 16.dp, vertical = 10.dp)
                    .semantics { contentDescription = placeholder },
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (text.isEmpty()) {
                            Text(text = placeholder, style = AppTheme.type.body, color = c.muted)
                        }
                        inner()
                    }
                }
            )
            Box(
                Modifier
                    .height(48.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .clickable(enabled = canSend, role = Role.Button, onClick = onSend),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier
                        .height(40.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(if (canSend || sending) c.accent else c.surface2, RoundedCornerShape(20.dp))
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (sending) {
                        CircularProgressIndicator(
                            color = c.onAccent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp)
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.l1_reply_button),
                            style = AppTheme.type.smallSemi,
                            color = if (canSend) c.onAccent else c.muted
                        )
                    }
                }
            }
        }
    }
}

private const val PREVIEW_KEY = "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"
private const val PREVIEW_KEY_2 = "a1b2c3d4e5f60718293a4b5c6d7e8f9011223344556677889900aabbccddeeff"

private val previewPost = PostUi(
    id = "p2", pubkey = PREVIEW_KEY, name = "Maya Okafor", handle = "@maya", time = "2h",
    text = "Water point at the school gym is open till 8 tonight. Bring your own bottles.",
    pictures = listOf("preview://one", "preview://two"),
    replies = "2", reposts = "6", likes = "48", tipCount = "14", tipState = TipState.Ready
)

private val previewReplies = listOf(
    ReplyUi(
        id = "r1", pubkey = PREVIEW_KEY_2, name = "Jon Reyes", handle = "@jon", time = "1h",
        text = "Same on our side. The gym has power if anyone needs to charge."
    ),
    ReplyUi(
        id = "r2", pubkey = PREVIEW_KEY, name = "Maya Okafor", handle = "@maya", time = "now",
        text = "Thanks, see you there.", status = "Queued offline"
    )
)

@Composable
private fun PreviewFrame(dark: Boolean, content: @Composable () -> Unit) {
    ShellThemeFor(dark = dark, applyToWindow = false) { content() }
}

@Preview(name = "Thread · dark", heightDp = 844, widthDp = 390)
@Composable
private fun ThreadDark() = PreviewFrame(true) {
    ThreadScreen(ThreadUiState(previewPost, "2:14 PM · Nov 18", previewReplies), ThreadActions())
}

@Preview(name = "Thread · light, reply typed", heightDp = 844, widthDp = 390)
@Composable
private fun ThreadLightTyped() = PreviewFrame(false) {
    ThreadScreen(ThreadUiState(previewPost, "2:14 PM · Nov 18", previewReplies, replyText = "On my way"), ThreadActions())
}

@Preview(name = "Thread · dark, tip queued offline", heightDp = 844, widthDp = 390)
@Composable
private fun ThreadQueuedDark() = PreviewFrame(true) {
    ThreadScreen(
        ThreadUiState(previewPost.copy(tipState = TipState.Queued), "2:14 PM · Nov 18", emptyList()),
        ThreadActions()
    )
}

@Preview(name = "Thread · dark, tipped", heightDp = 844, widthDp = 390)
@Composable
private fun ThreadTippedDark() = PreviewFrame(true) {
    ThreadScreen(
        ThreadUiState(previewPost.copy(tipState = TipState.Sent), "2:14 PM · Nov 18", previewReplies),
        ThreadActions()
    )
}

@Preview(name = "Thread · light, tipped", heightDp = 844, widthDp = 390)
@Composable
private fun ThreadTippedLight() = PreviewFrame(false) {
    ThreadScreen(
        ThreadUiState(previewPost.copy(tipState = TipState.Sent), "2:14 PM · Nov 18", previewReplies),
        ThreadActions()
    )
}

@Preview(name = "Thread · light, no replies", heightDp = 844, widthDp = 390)
@Composable
private fun ThreadEmptyLight() = PreviewFrame(false) {
    ThreadScreen(
        ThreadUiState(previewPost.copy(tipState = TipState.Own), "2:14 PM · Nov 18"),
        ThreadActions()
    )
}
