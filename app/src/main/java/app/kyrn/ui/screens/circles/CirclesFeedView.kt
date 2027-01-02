package app.kyrn.ui.screens.circles

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.circles.CircleProtocol
import app.kyrn.shell.AppTheme
import app.kyrn.shell.NearbyRadioState
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.AppSwitch
import app.kyrn.ui.kit.IconButton48
import app.kyrn.ui.kit.PrimaryButton
import app.kyrn.ui.kit.SheetHost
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

data class CircleChipUi(
    val circleId: String,
    val name: String,
    val unreadCount: Int,
    val muted: Boolean,
    val memberCount: Int
)

data class CircleInviteUi(
    val circleId: String,
    val name: String,
    val creatorPubkey: String,
    val creatorName: String,
    val memberCount: Int,
    val previewText: String
)

data class CircleMemberUi(
    val pubkey: String,
    val name: String,
    val handle: String,
    val avatarUrl: String?,
    val isSelf: Boolean,
    val isNearbyNow: Boolean
)

data class CirclePostUi(
    val id: String,
    val pubkey: String,
    val name: String,
    val time: String,
    val text: String,
    val avatarUrl: String? = null,
    val pictures: List<String> = emptyList(),
    val picturesHidden: Boolean = false,
    val video: VideoUi? = null,
    val replyCount: Int = 0
)

data class CirclesFeedUiState(
    val ownPubkey: String,
    val ownName: String?,
    val ownAvatarUrl: String?,
    val circles: List<CircleChipUi> = emptyList(),
    val selectedCircleId: String? = null,
    val selectedCircleName: String = "",
    val selectedMemberCount: Int = 0,
    val selectedMuted: Boolean = false,
    val selectedMembers: List<CircleMemberUi> = emptyList(),
    val invites: List<CircleInviteUi> = emptyList(),
    val posts: List<CirclePostUi> = emptyList(),
    val quickPostExpanded: Boolean = false,
    val quickPostText: String = "",
    val quickPostPhotos: List<String> = emptyList(),
    val quickPostHasVideo: Boolean = false,
    val quickPostVideoThumb: String? = null,
    val quickPostVideoDuration: String? = null,
    val quickPostStatusLabel: String? = null,
    val quickPostStatusProgress: Float? = null,
    val quickPostCanCancelSend: Boolean = false,
    val quickPostMaxChars: Int = CircleProtocol.MAX_CONTENT_CHARS,
    val quickPostSending: Boolean = false,
    val offlineRadioState: NearbyRadioState = NearbyRadioState.READY,
    val playInviteCount: Int = 0
)

data class CirclesFeedActions(
    val onSelectCircle: (String) -> Unit = {},
    val onCreateCircle: () -> Unit = {},
    val onOpenPost: (postId: String) -> Unit = {},
    val onOpenAuthor: (pubkey: String) -> Unit = {},
    val onLoadPictures: (postId: String) -> Unit = {},
    val onPlayVideo: (url: String, posterUrl: String?) -> Unit = { _, _ -> },
    val onQuickPostExpand: () -> Unit = {},
    val onQuickPostCollapse: () -> Unit = {},
    val onQuickPostCancelSend: () -> Unit = {},
    val onQuickPostTextChange: (String) -> Unit = {},
    val onQuickPostAddPhoto: () -> Unit = {},
    val onQuickPostRemovePhoto: (String) -> Unit = {},
    val onQuickPostRemoveVideo: () -> Unit = {},
    val onQuickPostSend: () -> Unit = {},
    val onAcceptInvite: (circleId: String) -> Unit = {},
    val onDeleteInvite: (circleId: String) -> Unit = {},
    val onRenameCircle: (circleId: String, newName: String) -> Unit = { _, _ -> },
    val onToggleMuted: (circleId: String, muted: Boolean) -> Unit = { _, _ -> },
    val onLeaveCircle: (circleId: String) -> Unit = {},
    val onDeletePost: (postId: String) -> Unit = {},
    val onFixRadio: () -> Unit = {},
    val onOpenPlay: () -> Unit = {}
)

@Composable
fun CirclesFeedView(
    state: CirclesFeedUiState,
    on: CirclesFeedActions,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    var showInvitesSheet by remember { mutableStateOf(false) }
    var showInfoSheet by remember { mutableStateOf(false) }
    var confirmLeaveCircleId by remember { mutableStateOf<String?>(null) }
    var confirmDeletePostId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(state.invites.isEmpty()) {
        if (state.invites.isEmpty()) showInvitesSheet = false
    }

    BackHandler(enabled = showInvitesSheet) { showInvitesSheet = false }
    BackHandler(enabled = showInfoSheet) { showInfoSheet = false }

    Box(modifier.fillMaxSize().background(c.bg)) {
        if (state.circles.isEmpty()) {
            Column(Modifier.fillMaxSize()) {
                if (state.invites.isNotEmpty()) {
                    InvitesBanner(
                        count = state.invites.size,
                        onClick = { showInvitesSheet = true }
                    )
                }
                CirclesEmptyState(
                    onCreateCircle = on.onCreateCircle,
                    modifier = Modifier.weight(1f).fillMaxWidth()
                )
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                if (state.invites.isNotEmpty()) {
                    InvitesBanner(
                        count = state.invites.size,
                        onClick = { showInvitesSheet = true }
                    )
                }

                CircleChipsRow(
                    circles = state.circles,
                    selectedId = state.selectedCircleId,
                    onSelect = on.onSelectCircle,
                    onCreate = on.onCreateCircle
                )

                CircleE2eBar(
                    memberCount = state.selectedMemberCount,
                    muted = state.selectedMuted,
                    playInviteCount = state.playInviteCount,
                    onOpenPlay = on.onOpenPlay,
                    onOpenInfo = { showInfoSheet = true }
                )

                HorizontalDivider(thickness = 1.dp, color = c.line)

                if (state.offlineRadioState.isUnavailableForOffline) {
                    OfflineRadioStrip(
                        radioState = state.offlineRadioState,
                        onFix = on.onFixRadio,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }

                LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    item(key = "quick-post-bar", contentType = "quick-post-bar") {
                        QuickPostBar(
                            circleName = state.selectedCircleName,
                            ownPubkey = state.ownPubkey,
                            ownName = state.ownName,
                            ownAvatarUrl = state.ownAvatarUrl,
                            expanded = state.quickPostExpanded,
                            text = state.quickPostText,
                            photos = state.quickPostPhotos,
                            hasVideo = state.quickPostHasVideo,
                            videoThumb = state.quickPostVideoThumb,
                            videoDuration = state.quickPostVideoDuration,
                            statusLabel = state.quickPostStatusLabel,
                            statusProgress = state.quickPostStatusProgress,
                            canCancelSend = state.quickPostCanCancelSend,
                            maxChars = state.quickPostMaxChars,
                            sending = state.quickPostSending,
                            onExpand = on.onQuickPostExpand,
                            onCollapse = on.onQuickPostCollapse,
                            onCancelSend = on.onQuickPostCancelSend,
                            onTextChange = on.onQuickPostTextChange,
                            onAddPhoto = on.onQuickPostAddPhoto,
                            onRemovePhoto = on.onQuickPostRemovePhoto,
                            onRemoveVideo = on.onQuickPostRemoveVideo,
                            onSend = on.onQuickPostSend
                        )
                        HorizontalDivider(thickness = 1.dp, color = c.line)
                    }

                    if (state.posts.isEmpty()) {
                        item(key = "empty-circle-prompt", contentType = "empty") {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 32.dp, vertical = 48.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = stringResource(R.string.p5_circles_first_post_prompt),
                                    style = AppTheme.type.small,
                                    color = c.muted,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    } else {
                        items(state.posts, key = { it.id }, contentType = { "circle-post" }) { post ->
                            CirclePostCard(
                                post = post,
                                isOwn = post.pubkey.equals(state.ownPubkey, ignoreCase = true),
                                onOpenThread = { on.onOpenPost(post.id) },
                                onOpenAuthor = { on.onOpenAuthor(post.pubkey) },
                                onLoadPictures = { on.onLoadPictures(post.id) },
                                onPlayVideo = { url, poster -> on.onPlayVideo(url, poster) },
                                onDelete = { confirmDeletePostId = post.id }
                            )
                            HorizontalDivider(thickness = 1.dp, color = c.line)
                        }
                    }

                    item(key = "circles-bottom-spacer", contentType = "spacer") { Spacer(Modifier.height(96.dp)) }
                }
            }
        }

        SheetHost(
            visible = showInvitesSheet && state.invites.isNotEmpty(),
            onDismiss = { showInvitesSheet = false },
            scrimDescription = stringResource(R.string.p5_close)
        ) {
            CircleInvitesSheetContent(
                invites = state.invites,
                onAccept = { id ->
                    on.onAcceptInvite(id)
                    if (state.invites.size <= 1) showInvitesSheet = false
                },
                onDelete = { id ->
                    on.onDeleteInvite(id)
                    if (state.invites.size <= 1) showInvitesSheet = false
                }
            )
        }

        SheetHost(
            visible = showInfoSheet && state.selectedCircleId != null,
            onDismiss = { showInfoSheet = false },
            scrimDescription = stringResource(R.string.p5_close)
        ) {
            val circleId = state.selectedCircleId
            if (circleId != null) {
                CircleInfoSheetContent(
                    circleId = circleId,
                    circleName = state.selectedCircleName,
                    members = state.selectedMembers,
                    muted = state.selectedMuted,
                    onOpenMember = { pubkey ->
                        showInfoSheet = false
                        on.onOpenAuthor(pubkey)
                    },
                    onRename = { newName ->
                        on.onRenameCircle(circleId, newName)
                    },
                    onToggleMuted = { muted ->
                        on.onToggleMuted(circleId, muted)
                    },
                    onLeaveClick = {
                        showInfoSheet = false
                        confirmLeaveCircleId = circleId
                    }
                )
            }
        }
    }

    confirmLeaveCircleId?.let { leavingId ->
        val leavingName = state.circles.firstOrNull { it.circleId == leavingId }?.name
            ?: state.selectedCircleName
        AlertDialog(
            onDismissRequest = { confirmLeaveCircleId = null },
            title = {
                Text(
                    text = stringResource(R.string.p5_circles_leave_title, leavingName),
                    style = AppTheme.type.title3,
                    color = c.text
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.p5_circles_leave_body),
                    style = AppTheme.type.small,
                    color = c.muted
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmLeaveCircleId = null
                        on.onLeaveCircle(leavingId)
                    }
                ) {
                    Text(
                        text = stringResource(R.string.p5_circles_leave_confirm),
                        style = AppTheme.type.smallBold,
                        color = c.danger
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmLeaveCircleId = null }) {
                    Text(
                        text = stringResource(R.string.p5_cancel),
                        style = AppTheme.type.smallSemi,
                        color = c.muted
                    )
                }
            }
        )
    }

    confirmDeletePostId?.let { deletingPostId ->
        AlertDialog(
            onDismissRequest = { confirmDeletePostId = null },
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
                        confirmDeletePostId = null
                        on.onDeletePost(deletingPostId)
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
                TextButton(onClick = { confirmDeletePostId = null }) {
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

@Composable
private fun CirclesEmptyState(
    onCreateCircle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    Column(
        modifier = modifier.padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(c.accentSoft),
            contentAlignment = Alignment.Center
        ) {
            AppIcon(AppIcons.ShieldCheck, tint = c.accent, size = 30.dp)
        }
        Spacer(Modifier.height(18.dp))
        Text(
            text = stringResource(R.string.p5_circles_empty_title),
            style = AppTheme.type.title2,
            color = c.text,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.p5_circles_empty_body),
            style = AppTheme.type.small,
            color = c.muted,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(22.dp))
        PrimaryButton(
            text = stringResource(R.string.p5_circles_create_button),
            onClick = onCreateCircle
        )
    }
}

@Composable
private fun InvitesBanner(count: Int, onClick: () -> Unit) {
    val c = AppTheme.colors
    val label = if (count == 1) {
        stringResource(R.string.p5_circles_invites_banner_one)
    } else {
        stringResource(R.string.p5_circles_invites_banner_many, count)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(c.surface)
            .border(1.dp, c.line, RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AppIcon(AppIcons.Mail, tint = c.muted, size = 18.dp)
            Text(text = label, style = AppTheme.type.smallSemi, color = c.text)
        }
        AppIcon(AppIcons.ChevronRight, tint = c.muted, size = 18.dp)
    }
}

@Composable
private fun CircleChipsRow(
    circles: List<CircleChipUi>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    onCreate: () -> Unit
) {
    val c = AppTheme.colors
    LazyRow(
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(circles, key = { it.circleId }) { chip ->
            val selected = chip.circleId == selectedId
            val shape = RoundedCornerShape(18.dp)
            Box(
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(shape)
                    .clickable(role = Role.Tab) { onSelect(chip.circleId) },
                contentAlignment = Alignment.Center
            ) {
                Row(
                    Modifier
                        .heightIn(min = 36.dp)
                        .clip(shape)
                        .background(if (selected) c.accentSoft else c.surface)
                        .border(
                            width = 1.dp,
                            color = if (selected) c.accent else c.line,
                            shape = shape
                        )
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = chip.name,
                        style = AppTheme.type.smallSemi.copy(
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                        ),
                        color = if (selected) c.accent else c.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (chip.unreadCount > 0 && !chip.muted) {
                        Box(
                            Modifier
                                .heightIn(min = 18.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(c.accent)
                                .padding(horizontal = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (chip.unreadCount > 99) "99+" else chip.unreadCount.toString(),
                                style = AppTheme.type.badge,
                                color = c.onAccent
                            )
                        }
                    }
                }
            }
        }
        item(key = "create-circle-chip") {
            val shape = RoundedCornerShape(18.dp)
            Box(
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(shape)
                    .clickable(role = Role.Button, onClick = onCreate),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    Modifier
                        .heightIn(min = 36.dp)
                        .clip(shape)
                        .background(c.surface)
                        .border(1.dp, c.line2, shape)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    AppIcon(AppIcons.Plus, tint = c.accent, size = 15.dp)
                    Text(
                        text = stringResource(R.string.p5_circles_new_chip),
                        style = AppTheme.type.smallSemi,
                        color = c.accent
                    )
                }
            }
        }
    }
}

@Composable
private fun CircleE2eBar(
    memberCount: Int,
    muted: Boolean,
    playInviteCount: Int = 0,
    onOpenPlay: () -> Unit,
    onOpenInfo: () -> Unit
) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            AppIcon(AppIcons.ShieldCheck, tint = c.accent, size = 15.dp)
            val baseText = stringResource(R.string.p5_circles_e2e_bar, memberCount)
            val label = if (muted) "$baseText · ${stringResource(R.string.p5_circles_muted_tag)}" else baseText
            Text(
                text = label,
                style = AppTheme.type.microMedium,
                color = c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button, onClick = onOpenPlay)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                AppIcon(AppIcons.Play, tint = c.accent, size = 14.dp)
                Text(
                    text = stringResource(R.string.play_title),
                    style = AppTheme.type.captionSemi,
                    color = c.accent
                )
                if (playInviteCount > 0) {
                    Box(
                        Modifier
                            .clip(CircleShape)
                            .background(c.accent)
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (playInviteCount > 9) "9+" else playInviteCount.toString(),
                            style = AppTheme.type.micro,
                            color = c.onAccent
                        )
                    }
                }
            }
            Box(
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button, onClick = onOpenInfo)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.p5_circles_info),
                    style = AppTheme.type.captionSemi,
                    color = c.accent
                )
            }
        }
    }
}

@Composable
private fun QuickPostBar(
    circleName: String,
    ownPubkey: String,
    ownName: String?,
    ownAvatarUrl: String?,
    expanded: Boolean,
    text: String,
    photos: List<String>,
    hasVideo: Boolean,
    videoThumb: String?,
    videoDuration: String?,
    statusLabel: String?,
    statusProgress: Float?,
    canCancelSend: Boolean,
    maxChars: Int,
    sending: Boolean,
    onExpand: () -> Unit,
    onCollapse: () -> Unit,
    onCancelSend: () -> Unit,
    onTextChange: (String) -> Unit,
    onAddPhoto: () -> Unit,
    onRemovePhoto: (String) -> Unit,
    onRemoveVideo: () -> Unit,
    onSend: () -> Unit
) {
    val c = AppTheme.colors
    val placeholder = stringResource(R.string.p5_circles_quick_placeholder, circleName)

    if (!expanded) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClick = onExpand)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            AuthorAvatar(
                pubkey = ownPubkey,
                name = ownName,
                pictureUrl = ownAvatarUrl,
                size = 32.dp
            )
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = 38.dp)
                    .clip(RoundedCornerShape(19.dp))
                    .background(c.surface)
                    .border(1.dp, c.line, RoundedCornerShape(19.dp))
                    .padding(horizontal = 14.dp, vertical = 9.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                Text(
                    text = placeholder,
                    style = AppTheme.type.small,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    } else {
        val canSend = !sending && (text.isNotBlank() || photos.isNotEmpty() || hasVideo)
        Column(
            Modifier
                .fillMaxWidth()
                .background(c.surface)
                .padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top
            ) {
                AuthorAvatar(
                    pubkey = ownPubkey,
                    name = ownName,
                    pictureUrl = ownAvatarUrl,
                    size = 34.dp
                )
                BasicTextField(
                    value = text,
                    onValueChange = onTextChange,
                    textStyle = AppTheme.type.body.copy(color = c.text),
                    cursorBrush = SolidColor(c.accent),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 64.dp)
                        .semantics { contentDescription = placeholder },
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.TopStart) {
                            if (text.isEmpty()) {
                                Text(text = placeholder, style = AppTheme.type.body, color = c.muted)
                            }
                            inner()
                        }
                    }
                )
            }

            if (photos.isNotEmpty()) {
                val removeDesc = stringResource(R.string.l1_remove_photo)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(photos, key = { it }) { uri ->
                        Box(Modifier.size(72.dp)) {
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
                                        .size(24.dp)
                                        .clip(CircleShape)
                                        .background(Color(0x99000000)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    AppIcon(AppIcons.Close, tint = Color.White, size = 14.dp)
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
                    enabled = !sending
                )
            }
            if (sending && !statusLabel.isNullOrBlank()) {
                MediaStatusBar(
                    label = statusLabel,
                    progress = statusProgress,
                    canCancel = canCancelSend,
                    onCancel = onCancelSend
                )
            }

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton48(
                        icon = AppIcons.Image,
                        contentDescription = stringResource(R.string.l1_add_media),
                        onClick = onAddPhoto,
                        tint = c.accent,
                        iconSize = 20.dp,
                        enabled = !sending
                    )
                    Text(
                        text = "${text.length}/$maxChars",
                        style = AppTheme.type.micro,
                        color = c.muted
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        Modifier
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .clickable(enabled = !sending, role = Role.Button, onClick = onCollapse)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.p5_cancel),
                            style = AppTheme.type.smallSemi,
                            color = c.muted
                        )
                    }
                    Box(
                        Modifier
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .clickable(enabled = canSend, role = Role.Button, onClick = onSend),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            Modifier
                                .heightIn(min = 36.dp)
                                .clip(RoundedCornerShape(18.dp))
                                .background(if (canSend) c.accent else c.accent.copy(alpha = 0.4f))
                                .padding(horizontal = 16.dp, vertical = 8.dp),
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
                                    text = stringResource(R.string.p5_circles_send),
                                    style = AppTheme.type.smallBold,
                                    color = c.onAccent
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CirclePostCard(
    post: CirclePostUi,
    isOwn: Boolean,
    onOpenThread: () -> Unit,
    onOpenAuthor: () -> Unit,
    onLoadPictures: () -> Unit,
    onPlayVideo: (url: String, posterUrl: String?) -> Unit,
    onDelete: () -> Unit
) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(role = Role.Button, onClick = onOpenThread, onLongClick = onDelete)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            Modifier
                .clickable(role = Role.Button, onClick = onOpenAuthor)
        ) {
            AuthorAvatar(
                pubkey = post.pubkey,
                name = post.name,
                pictureUrl = post.avatarUrl,
                size = 38.dp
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
                        text = post.name,
                        style = AppTheme.type.bodySemi,
                        color = c.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Text(
                        text = "· ${post.time}",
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
            if (post.text.isNotBlank()) {
                LinkifiedPostText(
                    text = post.text,
                    style = AppTheme.type.body,
                    color = c.text,
                    onTextClick = onOpenThread,
                    onLongPress = onDelete,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            if (post.pictures.isNotEmpty()) {
                PostPictures(
                    pictures = post.pictures,
                    hidden = post.picturesHidden,
                    onOpen = {},
                    onLoad = onLoadPictures,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
            post.video?.let { video ->
                PostVideo(
                    video = video,
                    onPlay = { video.videoUrl?.let { url -> onPlayVideo(url, video.thumbnailUrl) } },
                    onLongClick = onDelete,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
            Spacer(Modifier.height(8.dp))
            val replyLabel = when (post.replyCount) {
                0 -> stringResource(R.string.p5_circles_reply_zero)
                1 -> stringResource(R.string.p5_circles_reply_one)
                else -> stringResource(R.string.p5_circles_reply_many, post.replyCount)
            }
            Row(
                Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (post.replyCount > 0) c.accentSoft else c.surface)
                    .border(
                        BorderStroke(1.dp, if (post.replyCount > 0) c.accent.copy(alpha = 0.35f) else c.line),
                        RoundedCornerShape(14.dp)
                    )
                    .clickable(role = Role.Button, onClick = onOpenThread)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                AppIcon(
                    AppIcons.Reply,
                    tint = if (post.replyCount > 0) c.accent else c.muted,
                    size = 14.dp
                )
                Text(
                    text = replyLabel,
                    style = AppTheme.type.microMedium,
                    color = if (post.replyCount > 0) c.accent else c.muted
                )
            }
        }
    }
}

@Composable
private fun CircleInvitesSheetContent(
    invites: List<CircleInviteUi>,
    onAccept: (String) -> Unit,
    onDelete: (String) -> Unit
) {
    val c = AppTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = stringResource(R.string.p5_circles_invites_title),
            style = AppTheme.type.title2,
            color = c.text
        )
        Text(
            text = stringResource(R.string.p5_circles_invites_note),
            style = AppTheme.type.caption,
            color = c.muted
        )
        invites.forEach { invite ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(c.bg)
                    .border(1.dp, c.line, RoundedCornerShape(14.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    AuthorAvatar(
                        pubkey = invite.creatorPubkey,
                        name = invite.creatorName,
                        pictureUrl = null,
                        size = 38.dp
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = invite.name,
                            style = AppTheme.type.bodyBold,
                            color = c.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = stringResource(
                                R.string.p5_circles_invite_from,
                                invite.creatorName,
                                invite.memberCount
                            ),
                            style = AppTheme.type.caption,
                            color = c.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (invite.previewText.isNotBlank()) {
                    Text(
                        text = invite.previewText,
                        style = AppTheme.type.small,
                        color = c.text,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(21.dp))
                            .clickable(role = Role.Button) { onAccept(invite.circleId) },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 42.dp)
                                .clip(RoundedCornerShape(21.dp))
                                .background(c.accent),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.p5_circles_accept),
                                style = AppTheme.type.smallBold,
                                color = c.onAccent
                            )
                        }
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(21.dp))
                            .clickable(role = Role.Button) { onDelete(invite.circleId) },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 42.dp)
                                .clip(RoundedCornerShape(21.dp))
                                .border(1.dp, c.line2, RoundedCornerShape(21.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.p5_circles_delete),
                                style = AppTheme.type.smallSemi,
                                color = c.danger
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CircleInfoSheetContent(
    circleId: String,
    circleName: String,
    members: List<CircleMemberUi>,
    muted: Boolean,
    onOpenMember: (String) -> Unit,
    onRename: (String) -> Unit,
    onToggleMuted: (Boolean) -> Unit,
    onLeaveClick: () -> Unit
) {
    val c = AppTheme.colors
    var editedName by remember(circleId, circleName) { mutableStateOf(circleName) }
    val trimmedName = editedName.trim()
    val canSaveName = trimmedName.isNotEmpty() && trimmedName != circleName

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(text = circleName, style = AppTheme.type.title2, color = c.text)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AppIcon(AppIcons.ShieldCheck, tint = c.accent, size = 15.dp)
                Text(
                    text = stringResource(R.string.p5_circles_e2e_bar, members.size),
                    style = AppTheme.type.caption,
                    color = c.muted
                )
            }
            Text(
                text = stringResource(R.string.p5_circles_info_fixed_note),
                style = AppTheme.type.caption,
                color = c.muted
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.p5_circles_rename_label),
                style = AppTheme.type.captionSemi,
                color = c.muted
            )
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.bg)
                        .border(1.dp, c.line2, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    BasicTextField(
                        value = editedName,
                        onValueChange = { if (it.length <= CircleProtocol.MAX_SUBJECT_CHARS) editedName = it },
                        singleLine = true,
                        textStyle = AppTheme.type.body.copy(color = c.text),
                        cursorBrush = SolidColor(c.accent),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Box(
                    Modifier
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (canSaveName) c.accent else c.line)
                        .clickable(enabled = canSaveName, role = Role.Button) { onRename(trimmedName) }
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.p5_circles_rename_save),
                        style = AppTheme.type.smallBold,
                        color = if (canSaveName) c.onAccent else c.muted
                    )
                }
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(R.string.p5_circles_mute_alerts),
                style = AppTheme.type.bodySemi,
                color = c.text
            )
            AppSwitch(
                checked = muted,
                onCheckedChange = onToggleMuted,
                label = stringResource(R.string.p5_circles_mute_alerts)
            )
        }

        HorizontalDivider(thickness = 1.dp, color = c.line)

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = stringResource(R.string.p5_circles_info_members, members.size),
                style = AppTheme.type.captionSemi,
                color = c.muted
            )
            members.forEach { member ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(role = Role.Button) { onOpenMember(member.pubkey) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    AuthorAvatar(
                        pubkey = member.pubkey,
                        name = member.name,
                        pictureUrl = member.avatarUrl,
                        size = 36.dp
                    )
                    Column(Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = member.name,
                                style = AppTheme.type.bodySemi,
                                color = c.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (member.isSelf) {
                                Text(
                                    text = stringResource(R.string.p5_circles_member_you),
                                    style = AppTheme.type.microMedium,
                                    color = c.muted
                                )
                            }
                        }
                        if (member.handle.isNotBlank()) {
                            Text(
                                text = member.handle,
                                style = AppTheme.type.micro,
                                color = c.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (member.isNearbyNow) {
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(c.accentSoft)
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Box(
                                Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(c.accent)
                            )
                            Text(
                                text = stringResource(R.string.p5_circles_member_nearby),
                                style = AppTheme.type.badge,
                                color = c.accent
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(thickness = 1.dp, color = c.line)

        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(14.dp))
                .border(1.dp, c.danger.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                .clickable(role = Role.Button, onClick = onLeaveClick),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = stringResource(R.string.p5_circles_leave_quietly),
                style = AppTheme.type.bodySemi,
                color = c.danger
            )
        }
    }
}
