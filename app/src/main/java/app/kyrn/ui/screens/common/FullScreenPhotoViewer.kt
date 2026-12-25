package app.kyrn.ui.screens.common

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animate
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.DarkAppColors
import app.kyrn.shell.LocalAppColors
import app.kyrn.ui.kit.IconButton48
import app.kyrn.ui.kit.icons.AppIcons
import kotlin.math.abs

private val ViewerScrimFill = Color(0x99000000)

@Composable
internal fun FullScreenPhotoViewer(
    pictures: List<String>,
    initialPage: Int,
    onDismiss: () -> Unit
) {
    if (pictures.isEmpty()) return
    val pager = rememberPagerState(
        initialPage = initialPage.coerceIn(0, (pictures.size - 1).coerceAtLeast(0)),
        pageCount = { pictures.size }
    )
    var zoomedPage by remember { mutableStateOf<Int?>(null) }
    var showChrome by remember { mutableStateOf(true) }
    var verticalDismissOffset by remember { mutableFloatStateOf(0f) }
    var snappingBack by remember { mutableStateOf(false) }
    val dismissThresholdPx = with(LocalDensity.current) { 120.dp.toPx() }
    val bgAlpha = (1f - (abs(verticalDismissOffset) / (dismissThresholdPx * 3f)).coerceIn(0f, 0.65f))

    LaunchedEffect(snappingBack) {
        if (snappingBack) {
            animate(verticalDismissOffset, 0f) { value, _ ->
                verticalDismissOffset = value
            }
            snappingBack = false
        }
    }

    LaunchedEffect(pager.currentPage) {
        if (zoomedPage != pager.currentPage) {
            zoomedPage = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = bgAlpha))
        ) {
            HorizontalPager(
                state = pager,
                userScrollEnabled = zoomedPage != pager.currentPage,
                modifier = Modifier.fillMaxSize()
            ) { page ->
                var scale by remember(page) { mutableFloatStateOf(1f) }
                var offset by remember(page) { mutableStateOf(Offset.Zero) }
                var boxSize by remember { mutableStateOf(IntSize.Zero) }
                var loaded by remember(page) { mutableStateOf(false) }

                LaunchedEffect(pager.currentPage) {
                    if (pager.currentPage != page && scale != 1f) {
                        scale = 1f
                        offset = Offset.Zero
                    }
                }

                CompositionLocalProvider(LocalAppColors provides DarkAppColors) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .onSizeChanged { boxSize = it }
                            .pointerInput(page) {
                                detectTapGestures(
                                    onTap = { showChrome = !showChrome },
                                    onDoubleTap = {
                                        if (scale > 1.05f) {
                                            scale = 1f
                                            offset = Offset.Zero
                                            if (zoomedPage == page) zoomedPage = null
                                        } else {
                                            scale = 2.5f
                                            zoomedPage = page
                                        }
                                    }
                                )
                            }
                            .pointerInput(page) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false)
                                    var isVerticalDismiss = false
                                    do {
                                        val event = awaitPointerEvent()
                                        val pressedCount = event.changes.count { it.pressed }
                                        if (pressedCount >= 2) {
                                            val zoom = event.calculateZoom()
                                            val pan = event.calculatePan()
                                            val nextScale = (scale * zoom).coerceIn(1f, 4f)
                                            scale = nextScale
                                            if (nextScale > 1.05f) {
                                                zoomedPage = page
                                                val maxX = (boxSize.width * (nextScale - 1f)) / 2f
                                                val maxY = (boxSize.height * (nextScale - 1f)) / 2f
                                                offset = Offset(
                                                    x = (offset.x + pan.x).coerceIn(-maxX, maxX),
                                                    y = (offset.y + pan.y).coerceIn(-maxY, maxY)
                                                )
                                            } else {
                                                offset = Offset.Zero
                                                if (zoomedPage == page) zoomedPage = null
                                            }
                                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                                        } else if (pressedCount == 1) {
                                            val pan = event.calculatePan()
                                            if (scale > 1.05f) {
                                                val maxX = (boxSize.width * (scale - 1f)) / 2f
                                                val maxY = (boxSize.height * (scale - 1f)) / 2f
                                                offset = Offset(
                                                    x = (offset.x + pan.x).coerceIn(-maxX, maxX),
                                                    y = (offset.y + pan.y).coerceIn(-maxY, maxY)
                                                )
                                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                                            } else {
                                                if (!isVerticalDismiss && pan.y > 4f && abs(pan.y) > abs(pan.x)) {
                                                    isVerticalDismiss = true
                                                    snappingBack = false
                                                }
                                                if (isVerticalDismiss) {
                                                    verticalDismissOffset = (verticalDismissOffset + pan.y).coerceAtLeast(0f)
                                                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                                                }
                                            }
                                        }
                                    } while (event.changes.any { it.pressed })

                                    if (isVerticalDismiss) {
                                        if (verticalDismissOffset > dismissThresholdPx) {
                                            onDismiss()
                                        } else {
                                            snappingBack = true
                                        }
                                    }
                                }
                            }
                    ) {
                        if (!loaded) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .size(28.dp),
                                color = AppTheme.colors.muted,
                                strokeWidth = 2.5.dp
                            )
                        }
                        RemoteImage(
                            url = pictures[page],
                            description = null,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    scaleX = scale
                                    scaleY = scale
                                    translationX = offset.x
                                    translationY = offset.y + verticalDismissOffset
                                },
                            userApproved = true,
                            fit = true,
                            offlinePlaceholder = true,
                            onLoadedChange = { loaded = it }
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = showChrome && pictures.size > 1,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(start = 16.dp, top = 12.dp)
            ) {
                Box(
                    Modifier
                        .height(26.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(ViewerScrimFill)
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("${pager.currentPage + 1}/${pictures.size}", style = AppTheme.type.badge, color = Color.White)
                }
            }
            AnimatedVisibility(
                visible = showChrome,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(end = 8.dp, top = 4.dp)
            ) {
                IconButton48(
                    icon = AppIcons.Close,
                    contentDescription = stringResource(R.string.l1_cancel),
                    onClick = onDismiss,
                    tint = Color.White
                )
            }
        }
    }
}
