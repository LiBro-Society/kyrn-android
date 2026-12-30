package app.kyrn.feed.media

import android.view.SurfaceView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import app.kyrn.R
import app.kyrn.net.RouteController
import app.kyrn.net.RouteMode
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.IconButton48
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.common.RemoteImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@Composable
fun FullScreenVideo(url: String, onClose: () -> Unit, posterUrl: String? = null) {
    val youtubeRef = remember(url) { YouTubeUrlParser.parse(url) }
    if (youtubeRef != null) {
        YouTubePlayerDialog(ref = youtubeRef, onClose = onClose)
        return
    }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var foreground by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> foreground = true
                Lifecycle.Event.ON_STOP -> foreground = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val torMode by RouteController.modeFlow.collectAsState()
    val torStatus by RouteController.statusFlow.collectAsState()
    val networkReady = remember(torMode, torStatus) { VideoThumbnails.isTorRouteReady() }
    val currentForeground by rememberUpdatedState(foreground)
    val currentNetworkReady by rememberUpdatedState(networkReady)
    val httpsUrl = remember(url) { BlossomUploader.validateUploadedUrl(url) != null }
    val torWaiting = !networkReady && torMode == RouteMode.TOR

    var session by remember(url) { mutableStateOf(VideoSessionState()) }
    var retryKey by remember(url) { mutableIntStateOf(0) }
    var player by remember(url) { mutableStateOf<ExoPlayer?>(null) }
    var playWhenReady by remember(url) { mutableStateOf(true) }
    var playbackState by remember(url) { mutableIntStateOf(Player.STATE_IDLE) }
    var buffering by remember(url) { mutableStateOf(true) }
    var firstFrameRendered by remember(url) { mutableStateOf(false) }
    var failed by remember(url) { mutableStateOf(false) }
    val effectivePoster = remember(url, posterUrl) {
        posterUrl?.takeIf { it.isNotBlank() } ?: VideoThumbnails.peek(url)?.uri
    }
    var aspect by remember(url) { mutableFloatStateOf(0f) }
    var positionMs by remember(url) { mutableLongStateOf(0L) }
    var durationMs by remember(url) { mutableLongStateOf(0L) }
    var dragFraction by remember(url) { mutableStateOf<Float?>(null) }
    var controlsVisible by remember(url) { mutableStateOf(true) }
    var controlsPoke by remember(url) { mutableIntStateOf(0) }

    val hold = httpsUrl &&
        VideoPlayerRules.shouldHoldPlayer(onScreen = true, appInForeground = foreground, networkReady = networkReady)

    DisposableEffect(url, hold, retryKey) {
        if (!hold) {
            onDispose { }
        } else {
            val p = VideoPlayback.newPlayer(context)
            val listener = object : Player.Listener {
                override fun onPlayWhenReadyChanged(ready: Boolean, reason: Int) {
                    playWhenReady = ready
                }

                override fun onPlaybackStateChanged(state: Int) {
                    playbackState = state
                    buffering = state == Player.STATE_BUFFERING
                    if (state == Player.STATE_READY) durationMs = p.duration.coerceAtLeast(0L)
                }

                override fun onRenderedFirstFrame() {
                    firstFrameRendered = true
                }

                override fun onPlayerError(error: PlaybackException) {
                    failed = true
                    buffering = false
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                    }
                }
            }
            p.addListener(listener)
            failed = false
            buffering = true
            firstFrameRendered = false
            p.volume = VideoPlayerRules.volume(session)
            p.setMediaItem(VideoPlayback.mediaItem(url), session.positionMs)
            p.playWhenReady = session.playWhenReady
            playWhenReady = session.playWhenReady
            p.prepare()
            player = p
            onDispose {
                session = VideoPlayerRules.afterRelease(
                    state = session,
                    positionMs = p.currentPosition,
                    wasPlaying = p.playWhenReady,
                    appInForeground = currentForeground,
                    networkReady = currentNetworkReady
                )
                p.removeListener(listener)
                p.release()
                player = null
                playbackState = Player.STATE_IDLE
                firstFrameRendered = false
            }
        }
    }

    LaunchedEffect(player, playWhenReady) {
        val p = player ?: return@LaunchedEffect
        do {
            positionMs = p.currentPosition.coerceAtLeast(0L)
            if (p.duration > 0L) durationMs = p.duration
            delay(500)
        } while (isActive && playWhenReady)
    }

    val showError = !httpsUrl || failed || (!networkReady && !torWaiting)
    val keepScreenOn = VideoPlayerRules.shouldKeepScreenOn(playWhenReady, playbackState, showError)
    val isPlayingUi = VideoPlayerRules.isPlayingUi(playWhenReady, playbackState)

    LaunchedEffect(controlsVisible, controlsPoke, isPlayingUi, buffering, dragFraction, showError) {
        if (controlsVisible && isPlayingUi && !buffering && dragFraction == null && !showError) {
            delay(3_000L)
            controlsVisible = false
        }
    }
    val showControls = showError || torWaiting || buffering || !isPlayingUi || controlsVisible || dragFraction != null

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    controlsVisible = !controlsVisible
                    controlsPoke++
                }
        ) {
            val p = player
            if (p != null && !showError && !torWaiting) {
                key(p) {
                    AndroidView(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .then(if (aspect > 0f) Modifier.aspectRatio(aspect) else Modifier.fillMaxSize()),
                        factory = { ctx ->
                            SurfaceView(ctx).also { sv ->
                                sv.keepScreenOn = keepScreenOn
                                p.setVideoSurfaceView(sv)
                            }
                        },
                        update = { sv ->
                            sv.keepScreenOn = keepScreenOn
                        },
                        onRelease = { sv ->
                            sv.keepScreenOn = false
                        }
                    )
                }
            }
            if (!firstFrameRendered && !showError && effectivePoster != null) {
                RemoteImage(
                    url = effectivePoster,
                    description = null,
                    modifier = Modifier.fillMaxSize(),
                    userApproved = true,
                    fit = true
                )
            }
            when {
                torWaiting -> Column(
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(color = AppTheme.colors.accent)
                    Text(stringResource(R.string.p5_video_connecting_tor), color = Color.White)
                }
                showError -> Column(
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text(stringResource(R.string.p5_video_failed), color = Color.White)
                    if (httpsUrl) {
                        Box(
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(24.dp))
                                .background(Color.White.copy(alpha = 0.14f))
                                .border(BorderStroke(1.dp, Color.White.copy(alpha = 0.35f)), RoundedCornerShape(24.dp))
                                .clickable(role = Role.Button) {
                                    failed = false
                                    retryKey++
                                }
                                .padding(horizontal = 24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.retry),
                                style = AppTheme.type.bodySemi,
                                color = Color.White,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
                buffering -> CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center),
                    color = AppTheme.colors.accent
                )
            }
            if (p != null && !showError && !torWaiting) {
                AnimatedVisibility(
                    visible = showControls,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier.align(Alignment.BottomCenter)
                ) {
                    VideoControls(
                        playing = isPlayingUi,
                        muted = session.muted,
                        positionMs = positionMs,
                        durationMs = durationMs,
                        dragFraction = dragFraction,
                        onPlayPause = {
                            controlsPoke++
                            if (VideoPlayerRules.isPlayingUi(p.playWhenReady, p.playbackState)) {
                                p.pause()
                            } else {
                                if (p.playbackState == Player.STATE_ENDED) p.seekTo(0L)
                                p.play()
                            }
                        },
                        onMute = {
                            controlsPoke++
                            session = session.copy(muted = !session.muted)
                            p.volume = VideoPlayerRules.volume(session)
                        },
                        onSeekDrag = {
                            controlsPoke++
                            dragFraction = it
                        },
                        onSeekDone = {
                            controlsPoke++
                            dragFraction?.let { f ->
                                val target = VideoPlayerRules.seekTarget(f, durationMs)
                                p.seekTo(target)
                                positionMs = target
                            }
                            dragFraction = null
                        }
                    )
                }
            }
            AnimatedVisibility(
                visible = showControls,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(Color(0x99000000)),
                    contentAlignment = Alignment.Center
                ) {
                    IconButton48(
                        icon = AppIcons.Close,
                        contentDescription = stringResource(R.string.p5_close),
                        onClick = onClose,
                        tint = Color.White
                    )
                }
            }
        }
    }
}

@Composable
internal fun VideoControls(
    playing: Boolean,
    muted: Boolean,
    positionMs: Long,
    durationMs: Long,
    dragFraction: Float?,
    onPlayPause: () -> Unit,
    onMute: () -> Unit,
    onSeekDrag: (Float) -> Unit,
    onSeekDone: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    val seekLabel = stringResource(R.string.l1_video_seek)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.55f))
            .navigationBarsPadding()
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton48(
            icon = if (playing) AppIcons.Pause else AppIcons.Play,
            contentDescription = stringResource(if (playing) R.string.l1_video_pause else R.string.l1_play_video),
            onClick = onPlayPause,
            tint = Color.White
        )
        val shownMs = dragFraction?.let { VideoPlayerRules.seekTarget(it, durationMs) } ?: positionMs
        val timeText = if (durationMs > 0L) {
            stringResource(
                R.string.l1_video_time,
                VideoPlayerRules.formatTime(shownMs),
                VideoPlayerRules.formatTime(durationMs)
            )
        } else {
            VideoPlayerRules.formatTime(shownMs)
        }
        Text(
            text = timeText,
            color = Color.White,
            fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
        Slider(
            value = dragFraction ?: VideoPlayerRules.progress(positionMs, durationMs),
            onValueChange = onSeekDrag,
            onValueChangeFinished = onSeekDone,
            enabled = durationMs > 0L,
            colors = SliderDefaults.colors(
                thumbColor = c.accent,
                activeTrackColor = c.accent,
                inactiveTrackColor = Color.White.copy(alpha = 0.3f)
            ),
            modifier = Modifier.weight(1f).semantics {
                contentDescription = seekLabel
                stateDescription = timeText
            }
        )
        IconButton48(
            icon = if (muted) AppIcons.VolumeOff else AppIcons.Volume,
            contentDescription = stringResource(if (muted) R.string.l1_video_unmute else R.string.l1_video_mute),
            onClick = onMute,
            tint = Color.White
        )
    }
}

@Composable
private fun ControlsPreviewFrame(dark: Boolean, content: @Composable () -> Unit) {
    ShellThemeFor(dark = dark, applyToWindow = false) {
        Box(Modifier.fillMaxWidth().background(Color.Black)) { content() }
    }
}

@Composable
private fun PreviewControls(playing: Boolean, muted: Boolean, durationMs: Long) = VideoControls(
    playing = playing,
    muted = muted,
    positionMs = 42_000L,
    durationMs = durationMs,
    dragFraction = null,
    onPlayPause = {},
    onMute = {},
    onSeekDrag = {},
    onSeekDone = {}
)

@Preview(name = "Video controls · playing · dark")
@Composable
private fun VideoControlsPlayingDark() = ControlsPreviewFrame(true) { PreviewControls(true, false, 95_000L) }

@Preview(name = "Video controls · playing · light")
@Composable
private fun VideoControlsPlayingLight() = ControlsPreviewFrame(false) { PreviewControls(true, false, 95_000L) }

@Preview(name = "Video controls · paused, muted · dark")
@Composable
private fun VideoControlsPausedDark() = ControlsPreviewFrame(true) { PreviewControls(false, true, 95_000L) }

@Preview(name = "Video controls · paused, muted · light")
@Composable
private fun VideoControlsPausedLight() = ControlsPreviewFrame(false) { PreviewControls(false, true, 95_000L) }

@Preview(name = "Video controls · live, no length · dark")
@Composable
private fun VideoControlsLiveDark() = ControlsPreviewFrame(true) { PreviewControls(true, false, 0L) }

@Preview(name = "Video controls · live, no length · light")
@Composable
private fun VideoControlsLiveLight() = ControlsPreviewFrame(false) { PreviewControls(true, false, 0L) }
