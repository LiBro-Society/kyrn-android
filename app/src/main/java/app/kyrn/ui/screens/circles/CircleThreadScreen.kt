package app.kyrn.ui.screens.circles

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.NearbyRadioState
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
import app.kyrn.ui.screens.post.PostPictures
import app.kyrn.ui.screens.post.PostVideo
import app.kyrn.ui.screens.post.VideoUi

data class CircleReplyUi(
    val id: String,
    val pubkey: String,
    val name: String,
    val time: String,
    val text: String,
    val avatarUrl: String? = null,
    val pictures: List<String> = emptyList(),
    val picturesHidden: Boolean = false,
    val video: VideoUi? = null
)

data class CircleThreadUiState(
    val circleName: String,
    val ownPubkey: String = "",
    val parentPost: CirclePostUi?,
    val parentTimestamp: String = "",
    val replies: List<CircleReplyUi> = emptyList(),
    val replyText: String = "",
    val replyPhotos: List<String> = emptyList(),
    val replyHasVideo: Boolean = false,
    val replyVideoThumb: String? = null,
    val replyVideoDuration: String? = null,
    val sendingLabel: String? = null,
    val sendingProgress: Float? = null,
    val canCancelSend: Boolean = false,
    val sending: Boolean = false,
    val offlineRadioState: NearbyRadioState = NearbyRadioState.READY
)

data class CircleThreadActions(
    val onBack: () -> Unit = {},
    val onOpenAuthor: (String) -> Unit = {},
    val onLoadPictures: (String) -> Unit = {},
    val onPlayVideo: (url: String, posterUrl: String?) -> Unit = { _, _ -> },
    val onReplyTextChange: (String) -> Unit = {},
    val onAddPhoto: () -> Unit = {},
    val onRemovePhoto: (String) -> Unit = {},
    val onRemoveVideo: () -> Unit = {},
    val onCancelSend: () -> Unit = {},
    val onSendReply: () -> Unit = {},
    val onDeleteMessage: (String) -> Unit = {},
    val onFixRadio: () -> Unit = {}
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CircleThreadScreen(
    state: CircleThreadUiState,
    on: CircleThreadActions,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    var confirmDeleteMessageId by remember { mutableStateOf<String?>(null) }
    Column(modifier.fillMaxSize().background(c.bg)) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BackButton(
                contentDescription = stringResource(R.string.p5_back),
                onClick = on.onBack
            )
            Column(Modifier.weight(1f).padding(start = 6.dp)) {
                Text(
                    text = state.circleName,
                    style = AppTheme.type.title3,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    AppIcon(AppIcons.ShieldCheck, tint = c.accent, size = 13.dp)
                    Text(
                        text = stringResource(R.string.p5_circles_thread_subtitle),
                        style = AppTheme.type.micro,
                        color = c.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = c.line)

        val parent = state.parentPost
        if (parent == null) {
            Box(
                Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.p5_post_not_found),
                    style = AppTheme.type.small,
                    color = c.muted
                )
            }
        } else {
            LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                item(key = "parent-post", contentType = "parent-post") {
                    val parentIsOwn = parent.pubkey.equals(state.ownPubkey, ignoreCase = true)
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                onClick = {},
                                onLongClick = { confirmDeleteMessageId = parent.id }
                            )
                            .padding(horizontal = 16.dp, vertical = 14.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                Modifier
                                    .weight(1f)
                                    .clickable(role = Role.Button) { on.onOpenAuthor(parent.pubkey) },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                AuthorAvatar(
                                    pubkey = parent.pubkey,
                                    name = parent.name,
                                    pictureUrl = parent.avatarUrl,
                                    size = 44.dp
                                )
                                Column {
                                    Text(
                                        text = parent.name,
                                        style = AppTheme.type.bodySemi.copy(fontSize = 16.sp),
                                        color = c.text
                                    )
                                    if (state.parentTimestamp.isNotBlank()) {
                                        Text(
                                            text = state.parentTimestamp,
                                            style = AppTheme.type.micro,
                                            color = c.muted
                                        )
                                    }
                                }
                            }
                            if (parentIsOwn) {
                                IconButton48(
                                    icon = AppIcons.Close,
                                    contentDescription = stringResource(R.string.p5_delete_post),
                                    onClick = { confirmDeleteMessageId = parent.id },
                                    tint = c.muted,
                                    iconSize = 16.dp
                                )
                            }
                        }
                        if (parent.text.isNotBlank()) {
                            LinkifiedPostText(
                                text = parent.text,
                                style = AppTheme.type.title3.copy(
                                    fontWeight = FontWeight.Normal,
                                    lineHeight = 25.sp
                                ),
                                color = c.text,
                                onTextClick = null,
                                onLongPress = { confirmDeleteMessageId = parent.id },
                                longPressHandledByParent = true,
                                modifier = Modifier.padding(top = 12.dp)
                            )
                        }
                        if (parent.pictures.isNotEmpty()) {
                            PostPictures(
                                pictures = parent.pictures,
                                hidden = parent.picturesHidden,
                                onOpen = {},
                                onLoad = { on.onLoadPictures(parent.id) },
                                modifier = Modifier.padding(top = 12.dp)
                            )
                        }
                        parent.video?.let { video ->
                            PostVideo(
                                video = video,
                                onPlay = { video.videoUrl?.let { url -> on.onPlayVideo(url, video.thumbnailUrl) } },
                                onLongClick = { confirmDeleteMessageId = parent.id },
                                modifier = Modifier.padding(top = 12.dp)
                            )
                        }
                    }
                    HorizontalDivider(thickness = 1.dp, color = c.line)
                }

                if (state.replies.isEmpty()) {
                    item(key = "no-replies", contentType = "empty") {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 28.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.p5_circles_thread_no_replies),
                                style = AppTheme.type.small,
                                color = c.muted
                            )
                        }
                    }
                } else {
                    items(state.replies, key = { it.id }, contentType = { "circle-reply" }) { reply ->
                        CircleReplyRow(
                            reply = reply,
                            isOwn = reply.pubkey.equals(state.ownPubkey, ignoreCase = true),
                            onOpenAuthor = { on.onOpenAuthor(reply.pubkey) },
                            onLoadPictures = { on.onLoadPictures(reply.id) },
                            onPlayVideo = { url, poster -> on.onPlayVideo(url, poster) },
                            onDelete = { confirmDeleteMessageId = reply.id }
                        )
                        HorizontalDivider(thickness = 1.dp, color = c.line)
                    }
                }

                item(key = "thread-bottom-spacer", contentType = "spacer") { Spacer(Modifier.height(16.dp)) }
            }

            HorizontalDivider(thickness = 1.dp, color = c.line)
            if (state.offlineRadioState.isUnavailableForOffline) {
                OfflineRadioStrip(
                    radioState = state.offlineRadioState,
                    onFix = on.onFixRadio,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
            CircleReplyComposer(
                text = state.replyText,
                photos = state.replyPhotos,
                hasVideo = state.replyHasVideo,
                videoThumb = state.replyVideoThumb,
                videoDuration = state.replyVideoDuration,
                sendingLabel = state.sendingLabel,
                sendingProgress = state.sendingProgress,
                canCancelSend = state.canCancelSend,
                sending = state.sending,
                onTextChange = on.onReplyTextChange,
                onAddPhoto = on.onAddPhoto,
                onRemovePhoto = on.onRemovePhoto,
                onRemoveVideo = on.onRemoveVideo,
                onCancelSend = on.onCancelSend,
                onSend = on.onSendReply
            )
        }
    }

    confirmDeleteMessageId?.let { deletingId ->
        AlertDialog(
            onDismissRequest = { confirmDeleteMessageId = null },
            containerColor = c.surface,
            title = {
                Text(
                    text = stringResource(R.string.p5_circles_delete_msg_title),
                    style = AppTheme.type.title3,
                    color = c.text
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.p5_circles_delete_msg_body),
                    style = AppTheme.type.small,
                    color = c.muted
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDeleteMessageId = null
                        on.onDeleteMessage(deletingId)
                    }
                ) {
                    Text(
                        text = stringResource(R.string.p5_circles_delete),
                        style = AppTheme.type.smallBold,
                        color = c.danger
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteMessageId = null }) {
                    Text(
                        text = stringResource(R.string.p5_cancel),
                        style = AppTheme.type.smallSemi,
                        color = c.muted
                    )
                }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CircleReplyRow(
    reply: CircleReplyUi,
    isOwn: Boolean,
    onOpenAuthor: () -> Unit,
    onLoadPictures: () -> Unit,
    onPlayVideo: (url: String, posterUrl: String?) -> Unit,
    onDelete: () -> Unit
) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = {}, onLongClick = onDelete)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(Modifier.clickable(role = Role.Button, onClick = onOpenAuthor)) {
            AuthorAvatar(
                pubkey = reply.pubkey,
                name = reply.name,
                pictureUrl = reply.avatarUrl,
                size = 34.dp
            )
        }
        Column(Modifier.weight(1f)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = reply.name,
                        style = AppTheme.type.smallBold,
                        color = c.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Text(
                        text = "· ${reply.time}",
                        style = AppTheme.type.micro,
                        color = c.muted,
                        maxLines = 1
                    )
                }
                if (isOwn) {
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
                    onLongPress = onDelete,
                    longPressHandledByParent = true,
                    modifier = Modifier.padding(top = 3.dp)
                )
            }
            if (reply.pictures.isNotEmpty()) {
                PostPictures(
                    pictures = reply.pictures,
                    hidden = reply.picturesHidden,
                    onOpen = {},
                    onLoad = onLoadPictures,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
            reply.video?.let { video ->
                PostVideo(
                    video = video,
                    onPlay = { video.videoUrl?.let { url -> onPlayVideo(url, video.thumbnailUrl) } },
                    onLongClick = onDelete,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun CircleReplyComposer(
    text: String,
    photos: List<String>,
    hasVideo: Boolean,
    videoThumb: String?,
    videoDuration: String?,
    sendingLabel: String?,
    sendingProgress: Float?,
    canCancelSend: Boolean,
    sending: Boolean,
    onTextChange: (String) -> Unit,
    onAddPhoto: () -> Unit,
    onRemovePhoto: (String) -> Unit,
    onRemoveVideo: () -> Unit,
    onCancelSend: () -> Unit,
    onSend: () -> Unit
) {
    val c = AppTheme.colors
    val hint = stringResource(R.string.p5_circles_thread_reply_hint)
    val canSend = !sending && (text.isNotBlank() || photos.isNotEmpty() || hasVideo)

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
                                .clickable(role = Role.Button) { onRemovePhoto(uri) },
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
                canCancel = canCancelSend,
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
                onClick = onAddPhoto,
                tint = c.accent,
                iconSize = 20.dp,
                enabled = !sending
            )
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = 42.dp)
                    .clip(RoundedCornerShape(21.dp))
                    .background(c.surface)
                    .border(1.dp, c.line, RoundedCornerShape(21.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                BasicTextField(
                    value = text,
                    onValueChange = onTextChange,
                    textStyle = AppTheme.type.body.copy(color = c.text),
                    cursorBrush = SolidColor(c.accent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = hint },
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (text.isEmpty()) {
                                Text(text = hint, style = AppTheme.type.body, color = c.muted)
                            }
                            inner()
                        }
                    }
                )
            }
            Box(
                Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(if (canSend) c.accent else c.accent.copy(alpha = 0.35f))
                    .clickable(enabled = canSend, role = Role.Button, onClick = onSend),
                contentAlignment = Alignment.Center
            ) {
                if (sending) {
                    CircularProgressIndicator(
                        color = c.onAccent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp)
                    )
                } else {
                    AppIcon(
                        AppIcons.Send,
                        tint = c.onAccent,
                        size = 18.dp,
                        contentDescription = stringResource(R.string.p5_circles_send)
                    )
                }
            }
        }
    }
}
