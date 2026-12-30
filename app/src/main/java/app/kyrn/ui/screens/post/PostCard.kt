package app.kyrn.ui.screens.post

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.feed.media.YouTubeEmbedPolicy
import app.kyrn.feed.media.YouTubePlayerDialog
import app.kyrn.feed.media.YouTubeUrlParser
import app.kyrn.feed.media.YouTubeVideoRef
import app.kyrn.net.RouteController
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.shell.TipHostLogic
import app.kyrn.ui.kit.Avatar
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.KaspaInlineText
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.common.FullScreenPhotoViewer
import app.kyrn.ui.screens.common.RemoteImage
import app.kyrn.ui.kit.IconButton48

enum class TipState { Ready, Pending, Sent, Handed, Queued, Failed, Own }

enum class PostStatus { SentViaNearby, WaitingToSend, WaitingToUploadPhoto, WaitingToUploadVideo }

@Immutable
data class VideoUi(
    val thumbnailUrl: String?,
    val duration: String?,
    val videoUrl: String? = null
)

@Immutable
data class QuotedPostUi(
    val id: String,
    val pubkey: String,
    val name: String,
    val handle: String,
    val time: String,
    val text: String,
    val avatarUrl: String? = null,
    val pictureUrl: String? = null,
    val picturesHidden: Boolean = false,
    val video: VideoUi? = null
)

data class VideoPreview(
    val thumbnailUri: String,
    val duration: String? = null
)

interface VideoThumbnailProvider {
    val canExtract: Boolean get() = false

    fun peek(videoUrl: String): VideoPreview? = null

    suspend fun load(videoUrl: String): VideoPreview? = null
}

private object NoOpVideoThumbnailProvider : VideoThumbnailProvider

val LocalVideoThumbnailProvider = compositionLocalOf<VideoThumbnailProvider> {
    NoOpVideoThumbnailProvider
}

@Immutable
data class PostUi(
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
    val status: PostStatus? = null,
    val replies: String = "0",
    val reposts: String = "0",
    val reposted: Boolean = false,
    val likes: String = "0",
    val liked: Boolean = false,
    val tipCount: String = "0",
    val tipsAreCount: Boolean = false,
    val tipState: TipState = TipState.Ready,
    val tipAmount: String = "1",
    val canTip: Boolean = true,
    val repostedBy: String? = null,
    val isNearby: Boolean = false,
    val isNearbyOnly: Boolean = false,
    val canOpenAuthor: Boolean = true,
    val canDeleteNearby: Boolean = false,
    val canDelete: Boolean = false,
    val quotedPost: QuotedPostUi? = null,
    val showLessOption: Boolean = false,
    val followedTopics: Set<String> = emptySet()
)

@Immutable
data class PostActions(
    val onOpen: () -> Unit = {},
    val onOpenAuthor: () -> Unit = {},
    val onReply: () -> Unit = {},
    val onRepost: () -> Unit = {},
    val onQuote: () -> Unit = {},
    val onLike: () -> Unit = {},
    val onTip: () -> Unit = {},
    val onTipLongPress: () -> Unit = {},
    val onShare: () -> Unit = {},
    val onPlayVideo: () -> Unit = {},
    val onLoadPicture: () -> Unit = {},
    val onDelete: () -> Unit = {},
    val onOpenQuoted: (String) -> Unit = {},
    val onShowLessAuthor: () -> Unit = {},
    val onShowLessTopic: (String) -> Unit = {},
    val onToggleFollowTopic: (String) -> Unit = {}
)

sealed class PostAction {
    data object Open : PostAction()
    data object OpenAuthor : PostAction()
    data object Reply : PostAction()
    data object Repost : PostAction()
    data object Quote : PostAction()
    data object Like : PostAction()
    data object Tip : PostAction()
    data object TipLongPress : PostAction()
    data object Share : PostAction()
    data object PlayVideo : PostAction()
    data object LoadPicture : PostAction()
    data object Delete : PostAction()
    data class OpenQuoted(val postId: String) : PostAction()
    data object ShowLessAuthor : PostAction()
    data class ShowLessTopic(val topic: String) : PostAction()
    data class ToggleFollowTopic(val topic: String) : PostAction()
}

fun postActions(postId: String, dispatch: (String, PostAction) -> Unit): PostActions = PostActions(
    onOpen = { dispatch(postId, PostAction.Open) },
    onOpenAuthor = { dispatch(postId, PostAction.OpenAuthor) },
    onReply = { dispatch(postId, PostAction.Reply) },
    onRepost = { dispatch(postId, PostAction.Repost) },
    onQuote = { dispatch(postId, PostAction.Quote) },
    onLike = { dispatch(postId, PostAction.Like) },
    onTip = { dispatch(postId, PostAction.Tip) },
    onTipLongPress = { dispatch(postId, PostAction.TipLongPress) },
    onShare = { dispatch(postId, PostAction.Share) },
    onPlayVideo = { dispatch(postId, PostAction.PlayVideo) },
    onLoadPicture = { dispatch(postId, PostAction.LoadPicture) },
    onDelete = { dispatch(postId, PostAction.Delete) },
    onOpenQuoted = { quotedId -> dispatch(postId, PostAction.OpenQuoted(quotedId)) },
    onShowLessAuthor = { dispatch(postId, PostAction.ShowLessAuthor) },
    onShowLessTopic = { topic -> dispatch(postId, PostAction.ShowLessTopic(topic)) },
    onToggleFollowTopic = { topic -> dispatch(postId, PostAction.ToggleFollowTopic(topic)) }
)

private val PictureShape = RoundedCornerShape(16.dp)
private val ScrimFill = Color(0x99000000)

@Composable
fun PostCard(post: PostUi, on: PostActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val openProfile = stringResource(R.string.l1_open_profile_of, post.name)
    Column(modifier.fillMaxWidth()) {
        if (!post.repostedBy.isNullOrBlank()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 46.dp, top = 10.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AppIcon(AppIcons.Repost, tint = c.muted, size = 14.dp)
                Text(
                    text = stringResource(R.string.p5_reposted_by, post.repostedBy),
                    style = AppTheme.type.caption,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .then(if (post.isNearbyOnly) Modifier else Modifier.clickable(onClick = on.onOpen))
                .padding(
                    start = 16.dp,
                    top = if (post.repostedBy.isNullOrBlank()) 12.dp else 4.dp,
                    end = 16.dp,
                    bottom = if (post.isNearbyOnly) 12.dp else 4.dp
                ),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val avatarModifier = if (post.canOpenAuthor) {
                Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .semantics { contentDescription = openProfile }
                    .clickable(role = Role.Button, onClick = on.onOpenAuthor)
            } else {
                Modifier.size(48.dp)
            }
            Box(
                avatarModifier,
                contentAlignment = Alignment.Center
            ) {
                AuthorAvatar(
                    pubkey = post.pubkey,
                    name = post.name,
                    pictureUrl = post.avatarUrl,
                    size = 42.dp
                )
            }
            Column(Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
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
                        if (post.handle.isNotBlank()) {
                            Text(
                                text = post.handle,
                                style = AppTheme.type.body,
                                color = c.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                        }
                        if (post.time.isNotBlank()) {
                            Text(
                                text = stringResource(R.string.l1_time_dot, post.time),
                                style = AppTheme.type.body,
                                color = c.muted,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                        if (post.isNearby) {
                            NearbyBadge()
                        }
                    }
                    if (post.canDeleteNearby || post.canDelete) {
                        IconButton48(
                            icon = AppIcons.Close,
                            contentDescription = stringResource(R.string.p5_delete_post),
                            onClick = on.onDelete,
                            tint = c.muted,
                            iconSize = 16.dp
                        )
                    } else if (post.showLessOption && !post.isNearbyOnly) {
                        var showMoreSheet by remember(post.id) { mutableStateOf(false) }
                        IconButton48(
                            icon = AppIcons.More,
                            contentDescription = stringResource(R.string.l1_post_more),
                            onClick = { showMoreSheet = true },
                            tint = c.muted,
                            iconSize = 18.dp
                        )
                        if (showMoreSheet) {
                            val postTopics = remember(post.id, post.text) {
                                app.kyrn.feed.ForYouTopics.extractHashtags(post.text).take(3)
                            }
                            @OptIn(ExperimentalMaterial3Api::class)
                            ModalBottomSheet(
                                onDismissRequest = { showMoreSheet = false },
                                containerColor = c.surface,
                                contentColor = c.text
                            ) {
                                PostMoreSheetContent(
                                    postTopics = postTopics,
                                    followedTopics = post.followedTopics,
                                    onShowLessAuthor = {
                                        showMoreSheet = false
                                        on.onShowLessAuthor()
                                    },
                                    onToggleFollowTopic = { topic ->
                                        showMoreSheet = false
                                        on.onToggleFollowTopic(topic)
                                    },
                                    onShowLessTopic = { topic ->
                                        showMoreSheet = false
                                        on.onShowLessTopic(topic)
                                    }
                                )
                            }
                        }
                    }
                }
                if (post.text.isNotBlank() || post.quotedPost == null) {
                    LinkifiedPostText(
                        text = post.text,
                        style = AppTheme.type.body,
                        color = c.text,
                        onTextClick = if (post.isNearbyOnly) null else on.onOpen,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp)
                    )
                }
                if (post.status != null) {
                    StatusLine(text = statusText(post.status), color = statusColor(post.status), top = 6.dp)
                }
                PostPictures(
                    pictures = post.pictures,
                    hidden = post.picturesHidden,
                    onOpen = on.onOpen,
                    onLoad = on.onLoadPicture,
                    modifier = Modifier.padding(top = 10.dp)
                )
                post.video?.let { video ->
                    PostVideo(
                        video = video,
                        onPlay = on.onPlayVideo,
                        modifier = Modifier.padding(top = 10.dp),
                        allowSyntheticThirdPartyThumb = !post.isNearbyOnly
                    )
                }
                post.quotedPost?.let { quoted ->
                    QuotedPostCard(
                        quoted = quoted,
                        onClick = { on.onOpenQuoted(quoted.id) },
                        modifier = Modifier.padding(top = 10.dp)
                    )
                }
                if (!post.isNearbyOnly) {
                    PostActionRow(post = post, on = on, showCounts = true, modifier = Modifier.padding(top = 2.dp))
                    if (post.tipState == TipState.Queued || post.tipState == TipState.Handed) {
                        TipNote(post = post)
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ActionSlot(
                            icon = AppIcons.Share,
                            description = stringResource(R.string.l1_action_share),
                            tint = c.muted,
                            count = null,
                            onClick = on.onShare,
                            iconSize = 19.dp
                        )
                    }
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = c.line)
    }
}

private const val URL_ANNOTATION_TAG = "POST_URL"

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LinkifiedPostText(
    text: String,
    style: TextStyle,
    color: Color,
    onTextClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    linkColor: Color = AppTheme.colors.accent,
    onLongPress: (() -> Unit)? = null,
    longPressHandledByParent: Boolean = false
) {
    val linkContext = LocalContext.current
    var youtubeRef by remember(text) { mutableStateOf<YouTubeVideoRef?>(null) }
    val (annotated, hasLinks) = remember(text, linkColor) {
        val links = PostLinks.find(text)
        if (links.isEmpty()) {
            null to false
        } else {
            val built = buildAnnotatedString {
                var cursor = 0
                for (link in links) {
                    val start = link.start
                    val end = link.end
                    if (start > cursor) append(text.substring(cursor, start))
                    pushStringAnnotation(tag = URL_ANNOTATION_TAG, annotation = link.url)
                    pushStyle(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline))
                    append(link.url)
                    pop()
                    pop()
                    cursor = end
                }
                if (cursor < text.length) append(text.substring(cursor))
            }
            built to true
        }
    }
    if (!hasLinks || annotated == null) {
        val plainModifier = when {
            onLongPress != null && !(onTextClick == null && longPressHandledByParent) -> modifier.combinedClickable(
                role = if (onTextClick != null) Role.Button else null,
                onLongClick = onLongPress,
                onClick = { onTextClick?.invoke() }
            )
            onTextClick != null -> modifier.clickable(role = Role.Button, onClick = onTextClick)
            else -> modifier
        }
        Text(
            text = text,
            style = style,
            color = color,
            modifier = plainModifier
        )
        return
    }
    var layoutResult by remember(text) { mutableStateOf<TextLayoutResult?>(null) }
    val onLongPressCallback: ((Offset) -> Unit)? = remember(onLongPress) {
        onLongPress?.let { handler -> { _ -> handler() } }
    }
    Text(
        text = annotated,
        style = style,
        color = color,
        onTextLayout = { layoutResult = it },
        modifier = modifier.pointerInput(annotated, onTextClick, onLongPressCallback) {
            detectTapGestures(
                onLongPress = onLongPressCallback,
                onTap = { offset ->
                    val charIndex = layoutResult?.getOffsetForPosition(offset)
                    val url = charIndex?.let {
                        annotated.getStringAnnotations(URL_ANNOTATION_TAG, it, it).firstOrNull()?.item
                    }
                    if (url != null) {
                        val parsedYt = YouTubeUrlParser.parse(url)
                        if (parsedYt != null) {
                            youtubeRef = parsedYt
                        } else {
                            runCatching { PostLinks.browserIntent(url)?.let(linkContext::startActivity) }
                        }
                    } else {
                        onTextClick?.invoke()
                    }
                }
            )
        }
    )
    youtubeRef?.let { ref ->
        YouTubePlayerDialog(ref = ref, onClose = { youtubeRef = null })
    }
}

@Composable
internal fun QuotedPostCard(
    quoted: QuotedPostUi,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    val cardShape = RoundedCornerShape(14.dp)
    val mediaShape = RoundedCornerShape(10.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .border(1.dp, c.line, cardShape)
            .background(c.surface)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            AuthorAvatar(
                pubkey = quoted.pubkey,
                name = quoted.name,
                pictureUrl = quoted.avatarUrl,
                size = 18.dp
            )
            Text(
                text = quoted.name,
                style = AppTheme.type.smallSemi,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (quoted.handle.isNotBlank()) {
                Text(
                    text = quoted.handle,
                    style = AppTheme.type.small,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
            }
            if (quoted.time.isNotBlank()) {
                Text(
                    text = stringResource(R.string.l1_time_dot, quoted.time),
                    style = AppTheme.type.small,
                    color = c.muted,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
        if (quoted.text.isNotBlank()) {
            Text(
                text = quoted.text,
                style = AppTheme.type.small,
                color = c.text,
                maxLines = 5,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp)
            )
        }
        if (quoted.pictureUrl != null && !quoted.picturesHidden) {
            Box(
                Modifier
                    .padding(top = 8.dp)
                    .fillMaxWidth()
                    .heightIn(min = 100.dp, max = 180.dp)
                    .clip(mediaShape)
                    .border(1.dp, c.line, mediaShape)
                    .background(c.surface2)
            ) {
                RemoteImage(
                    url = quoted.pictureUrl,
                    description = null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 100.dp, max = 180.dp)
                )
            }
        } else if (quoted.video != null) {
            val video = quoted.video
            val thumb = video.thumbnailUrl?.takeIf { it.isNotBlank() }
            Box(
                Modifier
                    .padding(top = 8.dp)
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(mediaShape)
                    .border(1.dp, c.line, mediaShape)
            ) {
                if (thumb != null) {
                    RemoteImage(thumb, null, Modifier.fillMaxSize())
                } else {
                    Box(Modifier.fillMaxSize().background(c.surface2))
                }
                Box(
                    Modifier
                        .align(Alignment.Center)
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(ScrimFill),
                    contentAlignment = Alignment.Center
                ) {
                    AppIcon(AppIcons.Play, tint = Color.White, size = 16.dp)
                }
                video.duration?.let { dur ->
                    Box(
                        Modifier
                            .align(Alignment.BottomStart)
                            .padding(8.dp)
                            .height(20.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(ScrimFill)
                            .padding(horizontal = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.l1_video_length, dur),
                            style = AppTheme.type.badge,
                            color = Color.White
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NearbyBadge() {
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
internal fun AuthorAvatar(
    pubkey: String,
    name: String?,
    pictureUrl: String?,
    size: Dp,
    modifier: Modifier = Modifier
) {
    if (pictureUrl == null) {
        Avatar(pubkey = pubkey, name = name, modifier = modifier, size = size)
    } else {
        Avatar(
            pubkey = pubkey,
            name = name,
            modifier = modifier,
            size = size,
            picture = { RemoteImage(pictureUrl, null, Modifier.fillMaxSize()) }
        )
    }
}

@Composable
internal fun PostPictures(
    pictures: List<String>,
    hidden: Boolean,
    onOpen: () -> Unit,
    onLoad: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (pictures.isEmpty()) return
    val c = AppTheme.colors
    if (hidden) {
        Box(
            modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(PictureShape)
                .border(1.dp, c.line, PictureShape)
                .background(c.surface)
                .clickable(role = Role.Button, onClick = onLoad),
            contentAlignment = Alignment.Center
        ) {
            Text(stringResource(R.string.l1_tap_to_load_picture), style = AppTheme.type.small, color = c.muted)
        }
        return
    }
    val openPhoto = stringResource(R.string.l1_open_photo)
    val viewerStartPage = androidx.compose.runtime.remember(pictures) {
        androidx.compose.runtime.mutableStateOf<Int?>(null)
    }
    viewerStartPage.value?.let { startPage ->
        FullScreenPhotoViewer(
            pictures = pictures,
            initialPage = startPage,
            onDismiss = { viewerStartPage.value = null }
        )
    }
    val tileGap = 2.dp
    when (pictures.size) {
        1 -> {
            var loaded by remember(pictures[0], 0) { mutableStateOf(false) }
            Box(
                modifier
                    .fillMaxWidth()
                    .heightIn(min = 180.dp, max = 420.dp)
                    .clip(PictureShape)
                    .border(1.dp, c.line, PictureShape)
                    .background(c.surface)
                    .then(
                        if (loaded) {
                            Modifier
                                .semantics { contentDescription = openPhoto }
                                .clickable(role = Role.Button, onClick = { viewerStartPage.value = 0 })
                        } else {
                            Modifier
                        }
                    )
            ) {
                RemoteImage(
                    url = pictures[0],
                    description = null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 420.dp),
                    userApproved = true,
                    fit = true,
                    offlinePlaceholder = true,
                    onLoadedChange = { loaded = it }
                )
            }
        }
        2 -> {
            Row(
                modifier
                    .fillMaxWidth()
                    .height(260.dp)
                    .clip(PictureShape)
                    .border(1.dp, c.line, PictureShape),
                horizontalArrangement = Arrangement.spacedBy(tileGap)
            ) {
                pictures.forEachIndexed { idx, url ->
                    PostPictureTile(
                        url = url,
                        index = idx,
                        openPhotoLabel = openPhoto,
                        onOpenPage = { viewerStartPage.value = it },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxSize()
                    )
                }
            }
        }
        3 -> {
            Row(
                modifier
                    .fillMaxWidth()
                    .height(320.dp)
                    .clip(PictureShape)
                    .border(1.dp, c.line, PictureShape),
                horizontalArrangement = Arrangement.spacedBy(tileGap)
            ) {
                PostPictureTile(
                    url = pictures[0],
                    index = 0,
                    openPhotoLabel = openPhoto,
                    onOpenPage = { viewerStartPage.value = it },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                )
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(tileGap)
                ) {
                    PostPictureTile(
                        url = pictures[1],
                        index = 1,
                        openPhotoLabel = openPhoto,
                        onOpenPage = { viewerStartPage.value = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                    )
                    PostPictureTile(
                        url = pictures[2],
                        index = 2,
                        openPhotoLabel = openPhoto,
                        onOpenPage = { viewerStartPage.value = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                    )
                }
            }
        }
        else -> {
            Column(
                modifier
                    .fillMaxWidth()
                    .height(300.dp)
                    .clip(PictureShape)
                    .border(1.dp, c.line, PictureShape),
                verticalArrangement = Arrangement.spacedBy(tileGap)
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(tileGap)
                ) {
                    PostPictureTile(
                        url = pictures[0],
                        index = 0,
                        openPhotoLabel = openPhoto,
                        onOpenPage = { viewerStartPage.value = it },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxSize()
                    )
                    PostPictureTile(
                        url = pictures[1],
                        index = 1,
                        openPhotoLabel = openPhoto,
                        onOpenPage = { viewerStartPage.value = it },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxSize()
                    )
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(tileGap)
                ) {
                    PostPictureTile(
                        url = pictures[2],
                        index = 2,
                        openPhotoLabel = openPhoto,
                        onOpenPage = { viewerStartPage.value = it },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxSize()
                    )
                    PostPictureTile(
                        url = pictures[3],
                        index = 3,
                        openPhotoLabel = openPhoto,
                        onOpenPage = { viewerStartPage.value = it },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxSize(),
                        overlay = if (pictures.size > 4) {
                            {
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .background(ScrimFill),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "+${pictures.size - 4}",
                                        style = AppTheme.type.title2,
                                        color = Color.White
                                    )
                                }
                            }
                        } else {
                            null
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun PostPictureTile(
    url: String,
    index: Int,
    openPhotoLabel: String,
    onOpenPage: (Int) -> Unit,
    modifier: Modifier = Modifier,
    overlay: (@Composable () -> Unit)? = null
) {
    var loaded by remember(url, index) { mutableStateOf(false) }
    val clickModifier = if (loaded) {
        Modifier.clickable(role = Role.Button) { onOpenPage(index) }
    } else {
        Modifier
    }
    if (overlay == null) {
        RemoteImage(
            url = url,
            description = if (loaded) openPhotoLabel else null,
            modifier = modifier.then(clickModifier),
            userApproved = true,
            offlinePlaceholder = true,
            onLoadedChange = { loaded = it }
        )
    } else {
        Box(modifier.then(clickModifier)) {
            RemoteImage(
                url = url,
                description = if (loaded) openPhotoLabel else null,
                modifier = Modifier.fillMaxSize(),
                userApproved = true,
                offlinePlaceholder = true,
                onLoadedChange = { loaded = it }
            )
            overlay()
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PostVideo(
    video: VideoUi,
    onPlay: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    allowSyntheticThirdPartyThumb: Boolean = false
) {
    val c = AppTheme.colors
    val context = LocalContext.current
    val playDescription = stringResource(R.string.l1_play_video)
    val thumbProvider = LocalVideoThumbnailProvider.current
    val torMode by RouteController.modeFlow.collectAsState()
    val torStatus by RouteController.statusFlow.collectAsState()
    val persistedTorMode = remember(context) { RouteController.getMode(context) }
    val ytRef = remember(video.videoUrl) { video.videoUrl?.let(YouTubeUrlParser::parse) }
    val imetaThumb = video.thumbnailUrl?.takeIf { it.isNotBlank() }
    val syntheticYtThumb = if (allowSyntheticThirdPartyThumb &&
        imetaThumb == null &&
        ytRef != null &&
        thumbProvider.canExtract &&
        YouTubeEmbedPolicy.shouldAllowWebView(torMode, torStatus.mode) &&
        YouTubeEmbedPolicy.shouldAllowWebView(persistedTorMode)
    ) {
        ytRef.thumbnailUrl
    } else {
        null
    }
    val fallbackUrl = if (imetaThumb == null && ytRef == null) video.videoUrl?.takeIf { it.isNotBlank() } else null
    var extracted by remember(fallbackUrl, thumbProvider) {
        mutableStateOf(
            if (fallbackUrl != null && thumbProvider.canExtract) thumbProvider.peek(fallbackUrl) else null
        )
    }
    LaunchedEffect(fallbackUrl, thumbProvider) {
        if (fallbackUrl == null || !thumbProvider.canExtract) {
            extracted = null
            return@LaunchedEffect
        }
        if (extracted == null) {
            extracted = thumbProvider.load(fallbackUrl)
        }
    }
    val effectiveThumb = imetaThumb ?: syntheticYtThumb ?: extracted?.thumbnailUri
    val effectiveDuration = video.duration ?: extracted?.duration
    val isPlayable = !video.videoUrl.isNullOrBlank()
    val a11yLabel = if (isPlayable) {
        if (!effectiveDuration.isNullOrBlank()) "$playDescription, $effectiveDuration" else playDescription
    } else {
        stringResource(R.string.l1_video_waiting_badge)
    }
    Box(
        modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(PictureShape)
            .border(1.dp, c.line, PictureShape)
            .semantics { contentDescription = a11yLabel }
            .then(
                when {
                    isPlayable && onLongClick != null -> Modifier.combinedClickable(
                        role = Role.Button,
                        onClick = onPlay,
                        onLongClick = onLongClick
                    )
                    isPlayable -> Modifier.clickable(role = Role.Button, onClick = onPlay)
                    onLongClick != null -> Modifier.combinedClickable(onClick = {}, onLongClick = onLongClick)
                    else -> Modifier
                }
            )
    ) {
        if (effectiveThumb != null) {
            RemoteImage(effectiveThumb, null, Modifier.fillMaxSize())
        } else if (ytRef != null) {
            Box(Modifier.fillMaxSize().background(Color(0xFF141418))) {
                Text(
                    text = "youtu.be/${ytRef.videoId}",
                    style = AppTheme.type.small,
                    color = Color.White.copy(alpha = 0.68f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                )
            }
        } else {
            Box(Modifier.fillMaxSize().background(c.surface2))
        }
        if (isPlayable) {
            Box(
                Modifier
                    .align(Alignment.Center)
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(ScrimFill),
                contentAlignment = Alignment.Center
            ) {
                AppIcon(AppIcons.Play, tint = Color.White, size = 22.dp)
            }
        }
        Box(
            Modifier
                .align(Alignment.BottomStart)
                .padding(10.dp)
                .height(22.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(ScrimFill)
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            val label = if (!isPlayable) {
                effectiveDuration?.let { "$it · ${stringResource(R.string.l1_video_waiting_badge)}" }
                    ?: stringResource(R.string.l1_video_waiting_badge)
            } else if (ytRef != null) {
                stringResource(if (ytRef.isShort) R.string.youtube_badge_shorts else R.string.youtube_badge)
            } else {
                effectiveDuration?.let { stringResource(R.string.l1_video_length, it) }
                    ?: stringResource(R.string.l1_tap_to_play)
            }
            Text(label, style = AppTheme.type.badge, color = Color.White)
        }
    }
}

internal fun isZeroTipCount(tipCount: String): Boolean {
    val trimmed = tipCount.trim()
    return trimmed.isEmpty() || trimmed == "0"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PostActionRow(
    post: PostUi,
    on: PostActions,
    showCounts: Boolean,
    modifier: Modifier = Modifier,
    iconSize: Dp = 18.dp,
    arrangement: Arrangement.Horizontal = Arrangement.SpaceBetween
) {
    val c = AppTheme.colors
    var showRepostSheet by remember { mutableStateOf(false) }
    val bumped = TipHostLogic.isTippedMark(post.tipState)
    val tipTint = when (post.tipState) {
        TipState.Own, TipState.Ready -> c.muted
        TipState.Failed -> c.danger
        else -> c.accent
    }
    val countOrNull: (String) -> String? = { if (showCounts) it else null }
    val tipLabel = if (!showCounts) {
        null
    } else if (isZeroTipCount(post.tipCount)) {
        stringResource(R.string.l2_tip_word)
    } else {
        post.tipCount
    }
    val showTipAction = post.tipState == TipState.Own || post.canTip
    val showThreadTipRing = !showCounts && bumped
    Row(
        modifier
            .layout { measurable, constraints ->
                val inset = 10.dp.roundToPx()
                val wider = constraints.maxWidth + 2 * inset
                val placeable = measurable.measure(
                    constraints.copy(minWidth = wider, maxWidth = wider)
                )
                layout(constraints.maxWidth, placeable.height) { placeable.place(-inset, 0) }
            }
            .fillMaxWidth(),
        horizontalArrangement = arrangement,
        verticalAlignment = Alignment.CenterVertically
    ) {
        ActionSlot(
            icon = AppIcons.Reply,
            description = stringResource(R.string.l1_action_reply),
            tint = c.muted,
            count = countOrNull(post.replies),
            onClick = on.onReply,
            iconSize = iconSize
        )
        ActionSlot(
            icon = AppIcons.Repost,
            description = stringResource(R.string.l1_action_repost),
            tint = if (post.reposted) c.accent else c.muted,
            count = countOrNull(post.reposts),
            onClick = { if (post.isNearbyOnly) on.onRepost() else showRepostSheet = true },
            iconSize = iconSize
        )
        ActionSlot(
            icon = if (post.liked) AppIcons.HeartFilled else AppIcons.Heart,
            description = stringResource(R.string.l1_action_like),
            tint = if (post.liked) c.like else c.muted,
            count = countOrNull(post.likes),
            onClick = on.onLike,
            iconSize = iconSize
        )
        if (showTipAction) {
            val tipIcon = if (bumped) AppIcons.DollarCoinActive else AppIcons.DollarCoin
            val tipIconSize = iconSize + 2.dp
            ActionSlot(
                icon = null,
                description = stringResource(R.string.l1_action_tip),
                tint = tipTint,
                count = tipLabel,
                onClick = on.onTip,
                onLongClick = on.onTipLongPress,
                enabled = post.tipState != TipState.Pending,
                countBold = bumped,
                fillBackground = if (showCounts && bumped && post.tipState != TipState.Pending) c.accentSoft else null,
                iconSize = tipIconSize,
                iconContent = {
                    if (showThreadTipRing) {
                        Box(
                            modifier = Modifier
                                .size(tipIconSize + 10.dp)
                                .clip(CircleShape)
                                .background(if (post.tipState == TipState.Pending) Color.Transparent else c.accentSoft)
                                .border(1.5.dp, c.accent, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            AppIcon(tipIcon, tint = tipTint, size = tipIconSize)
                        }
                    } else {
                        AppIcon(tipIcon, tint = tipTint, size = tipIconSize)
                    }
                }
            )
        }
        ActionSlot(
            icon = AppIcons.Share,
            description = stringResource(R.string.l1_action_share),
            tint = c.muted,
            count = null,
            onClick = on.onShare,
            iconSize = iconSize
        )
    }
    if (showRepostSheet) {
        ModalBottomSheet(
            onDismissRequest = { showRepostSheet = false },
            containerColor = c.surface,
            contentColor = c.text
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 24.dp)
            ) {
                RepostSheetRow(
                    icon = AppIcons.Repost,
                    label = stringResource(if (post.reposted) R.string.p5_undo_repost else R.string.p5_repost),
                    tint = if (post.reposted) c.accent else c.text,
                    onClick = {
                        showRepostSheet = false
                        on.onRepost()
                    }
                )
                RepostSheetRow(
                    icon = AppIcons.Edit,
                    label = stringResource(R.string.p5_quote),
                    tint = c.text,
                    onClick = {
                        showRepostSheet = false
                        on.onQuote()
                    }
                )
            }
        }
    }
}

@Composable
private fun RepostSheetRow(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        AppIcon(icon, tint = tint, size = 20.dp)
        Text(text = label, style = AppTheme.type.bodySemi, color = tint)
    }
}

@Composable
internal fun PostMoreSheetContent(
    postTopics: List<String>,
    followedTopics: Set<String>,
    onShowLessAuthor: () -> Unit,
    onToggleFollowTopic: (String) -> Unit,
    onShowLessTopic: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    Column(
        modifier
            .fillMaxWidth()
            .padding(bottom = 24.dp)
    ) {
        RepostSheetRow(
            icon = AppIcons.Close,
            label = stringResource(R.string.l1_show_less_author),
            tint = c.text,
            onClick = onShowLessAuthor
        )
        for (topic in postTopics) {
            val isFollowed = topic in followedTopics
            RepostSheetRow(
                icon = if (isFollowed) AppIcons.Check else AppIcons.Plus,
                label = stringResource(
                    if (isFollowed) R.string.l1_unfollow_topic_private else R.string.l1_follow_topic_private,
                    topic
                ),
                tint = if (isFollowed) c.accent else c.text,
                onClick = { onToggleFollowTopic(topic) }
            )
            RepostSheetRow(
                icon = AppIcons.Close,
                label = stringResource(R.string.l1_show_less_topic, topic),
                tint = c.muted,
                onClick = { onShowLessTopic(topic) }
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ActionSlot(
    icon: ImageVector?,
    description: String,
    tint: Color,
    count: String?,
    onClick: () -> Unit,
    iconSize: Dp,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    countBold: Boolean = false,
    fillBackground: Color? = null,
    iconContent: (@Composable () -> Unit)? = null
) {
    val c = AppTheme.colors
    Row(
        modifier
            .heightIn(min = 48.dp)
            .defaultMinSize(minWidth = 48.dp)
            .semantics { contentDescription = description }
            .combinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick, role = Role.Button)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (fillBackground != null) {
                Box(Modifier.size(iconSize * (17f / 24f)).clip(CircleShape).background(fillBackground))
            }
            if (iconContent != null) {
                iconContent()
            } else if (icon != null) {
                AppIcon(icon, tint = tint, size = iconSize)
            }
        }
        if (count != null) {
            Text(
                text = count,
                style = AppTheme.type.caption,
                color = tint,
                fontWeight = if (countBold) FontWeight.Bold else FontWeight.Normal
            )
        }
    }
}

@Composable
private fun StatusLine(text: String, color: Color, top: Dp, modifier: Modifier = Modifier) {
    Row(
        modifier.padding(top = top),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        AppIcon(AppIcons.Clock, tint = color, size = 14.dp)
        KaspaInlineText(text, style = AppTheme.type.micro, color = color)
    }
}

@Composable
internal fun TipNote(post: PostUi, plain: Boolean = false) {
    val queued = post.tipState == TipState.Queued
    val text = if (queued) {
        stringResource(R.string.l1_tip_note_queued, post.tipAmount)
    } else {
        stringResource(R.string.l1_tip_note_handed, post.tipAmount)
    }
    val color = if (queued) AppTheme.colors.warn else AppTheme.colors.accent
    if (plain) {
        KaspaInlineText(text, style = AppTheme.type.micro, color = color, modifier = Modifier.padding(vertical = 8.dp))
    } else {
        StatusLine(text = text, color = color, top = 0.dp, modifier = Modifier.padding(bottom = 8.dp))
    }
}

@Composable
private fun statusText(status: PostStatus): String = when (status) {
    PostStatus.SentViaNearby -> stringResource(R.string.l1_status_nearby)
    PostStatus.WaitingToSend -> stringResource(R.string.l1_status_waiting)
    PostStatus.WaitingToUploadPhoto -> stringResource(R.string.l1_status_photo)
    PostStatus.WaitingToUploadVideo -> stringResource(R.string.l1_status_video)
}

@Composable
private fun statusColor(status: PostStatus): Color = when (status) {
    PostStatus.SentViaNearby -> AppTheme.colors.accent
    else -> AppTheme.colors.warn
}

private const val PREVIEW_KEY = "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"

private fun previewPost(
    text: String = "Water point at the school gym is open till 8 tonight. Bring your own bottles.",
    tip: TipState = TipState.Ready,
    status: PostStatus? = null,
    pictures: List<String> = emptyList(),
    hidden: Boolean = false,
    video: VideoUi? = null
) = PostUi(
    id = "preview-$tip-${pictures.size}-$hidden-${video != null}",
    pubkey = PREVIEW_KEY,
    name = "Maya Okafor",
    handle = "@maya",
    time = "2h",
    text = text,
    pictures = pictures,
    picturesHidden = hidden,
    video = video,
    status = status,
    replies = "12",
    reposts = "6",
    reposted = tip == TipState.Sent,
    likes = "48",
    liked = tip == TipState.Pending,
    tipCount = if (tip == TipState.Ready) "14" else "15",
    tipState = tip
)

@Composable
private fun PreviewFrame(dark: Boolean, content: @Composable () -> Unit) {
    ShellThemeFor(dark = dark, applyToWindow = false) {
        Column(Modifier.fillMaxWidth().background(AppTheme.colors.bg)) { content() }
    }
}

@Preview(name = "Post · ready · dark")
@Composable
private fun PostReadyDark() = PreviewFrame(true) { PostCard(previewPost(), PostActions()) }

@Preview(name = "Post · ready · light")
@Composable
private fun PostReadyLight() = PreviewFrame(false) { PostCard(previewPost(), PostActions()) }

@Preview(name = "Post · zero tips · dark")
@Composable
private fun PostZeroTipsDark() = PreviewFrame(true) {
    PostCard(previewPost(tip = TipState.Ready).copy(tipCount = "0"), PostActions())
}

@Preview(name = "Post · zero tips · light")
@Composable
private fun PostZeroTipsLight() = PreviewFrame(false) {
    PostCard(previewPost(tip = TipState.Ready).copy(tipCount = "0"), PostActions())
}

@Preview(name = "Post · pending undo · dark")
@Composable
private fun PostPendingDark() = PreviewFrame(true) { PostCard(previewPost(tip = TipState.Pending), PostActions()) }

@Preview(name = "Post · pending undo · light")
@Composable
private fun PostPendingLight() = PreviewFrame(false) { PostCard(previewPost(tip = TipState.Pending), PostActions()) }

@Preview(name = "Post · sent · dark")
@Composable
private fun PostSentDark() = PreviewFrame(true) { PostCard(previewPost(tip = TipState.Sent), PostActions()) }

@Preview(name = "Post · sent · light")
@Composable
private fun PostSentLight() = PreviewFrame(false) { PostCard(previewPost(tip = TipState.Sent), PostActions()) }

@Preview(name = "Post · tip hidden · dark")
@Composable
private fun PostHiddenTipDark() = PreviewFrame(true) {
    PostCard(previewPost(tip = TipState.Ready).copy(canTip = false), PostActions())
}

@Preview(name = "Post · tip hidden · light")
@Composable
private fun PostHiddenTipLight() = PreviewFrame(false) {
    PostCard(previewPost(tip = TipState.Ready).copy(canTip = false), PostActions())
}

@Preview(name = "Post · handed to nearby phone · dark")
@Composable
private fun PostHandedDark() = PreviewFrame(true) { PostCard(previewPost(tip = TipState.Handed), PostActions()) }

@Preview(name = "Post · queued offline · light")
@Composable
private fun PostQueuedLight() = PreviewFrame(false) { PostCard(previewPost(tip = TipState.Queued), PostActions()) }

@Preview(name = "Post · tip failed · dark")
@Composable
private fun PostFailedDark() = PreviewFrame(true) { PostCard(previewPost(tip = TipState.Failed), PostActions()) }

@Preview(name = "Post · own post · light")
@Composable
private fun PostOwnLight() = PreviewFrame(false) {
    PostCard(previewPost(tip = TipState.Own, status = PostStatus.WaitingToSend), PostActions())
}

@Preview(name = "Post · own, sent via nearby phone · dark")
@Composable
private fun PostNearbyDark() = PreviewFrame(true) {
    PostCard(previewPost(tip = TipState.Own, status = PostStatus.SentViaNearby), PostActions())
}

@Preview(name = "Post · photo waiting to upload · light")
@Composable
private fun PostPhotoWaitingLight() = PreviewFrame(false) {
    PostCard(previewPost(tip = TipState.Own, status = PostStatus.WaitingToUploadPhoto), PostActions())
}

@Preview(name = "Post · one picture · dark")
@Composable
private fun PostOnePictureDark() = PreviewFrame(true) {
    PostCard(previewPost(pictures = listOf("preview://one")), PostActions())
}

@Preview(name = "Post · carousel · light")
@Composable
private fun PostCarouselLight() = PreviewFrame(false) {
    PostCard(previewPost(pictures = listOf("preview://a", "preview://b")), PostActions())
}

@Preview(name = "Post · pictures off · dark")
@Composable
private fun PostPicturesOffDark() = PreviewFrame(true) {
    PostCard(previewPost(pictures = listOf("preview://one"), hidden = true), PostActions())
}

@Preview(name = "Post · video with duration · light")
@Composable
private fun PostVideoLight() = PreviewFrame(false) {
    PostCard(previewPost(video = VideoUi(thumbnailUrl = null, duration = "0:10")), PostActions())
}

@Preview(name = "Post · video, no duration · dark")
@Composable
private fun PostVideoDark() = PreviewFrame(true) {
    PostCard(previewPost(video = VideoUi(thumbnailUrl = null, duration = null)), PostActions())
}

@Preview(name = "Post · nearby · light")
@Composable
private fun PostNearbyBadgeLight() = PreviewFrame(false) {
    PostCard(previewPost().copy(isNearby = true, isNearbyOnly = true, canDeleteNearby = true), PostActions())
}
