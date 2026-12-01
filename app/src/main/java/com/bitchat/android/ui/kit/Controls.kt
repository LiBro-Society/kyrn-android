package com.bitchat.android.ui.kit

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animate
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.ui.kit.icons.AppIcons
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * The design's switch: 50 x 30 track, accent when on and line2 when off, white 24 dp knob.
 * The touch target is 48 dp high ([label] is read by screen readers).
 */
@Composable
fun AppSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    label: String,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    val knobOffset by animateDpAsState(if (checked) 20.dp else 0.dp, label = "switch-knob")
    val rowModifier = if (onCheckedChange != null) {
        modifier
            .sizeIn(minWidth = 50.dp, minHeight = 48.dp)
            .semantics(mergeDescendants = true) {
                role = Role.Switch
                contentDescription = label
                stateDescription = if (checked) "On" else "Off"
            }
            .clickable(role = Role.Switch) { onCheckedChange(!checked) }
    } else {
        modifier.sizeIn(minWidth = 50.dp, minHeight = 48.dp)
    }
    Box(
        modifier = rowModifier,
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier
                .size(width = 50.dp, height = 30.dp)
                .clip(RoundedCornerShape(15.dp))
                .background(if (checked) c.accent else c.line2)
                .padding(3.dp)
        ) {
            Box(
                Modifier
                    .offset(x = knobOffset)
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(Color.White)
            )
        }
    }
}

/**
 * Equal-width segments in a surface tray; the selected one sits on the background colour
 * (the design's System / Dark / Light picker). [options] are the visible labels.
 */
@Composable
fun SegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(c.surface)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        options.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (selected) c.bg else Color.Transparent)
                    .semantics { this.selected = selected }
                    .clickable(role = Role.Tab) { onSelect(index) },
                contentAlignment = Alignment.Center
            ) {
                Text(label, style = AppTheme.type.smallSemi, color = if (selected) c.text else c.muted)
            }
        }
    }
}

/**
 * Bottom sheet content: surface background, 26 dp top corners, grabber, 20 dp side padding.
 * Place it at the bottom of a full-size [Box] (see [SheetHost]); it scrolls when taller than 92% of the screen.
 * Swiping down on the grabber or pulling past the top edge invokes [onDismiss] when provided.
 */
@Composable
fun BoxScope.AppBottomSheet(
    modifier: Modifier = Modifier,
    onDismiss: (() -> Unit)? = null,
    visible: Boolean = true,
    dismissible: Boolean = true,
    scrollable: Boolean = true,
    content: @Composable () -> Unit
) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
    val scrollState = rememberScrollState()
    val dismissThresholdPx = with(LocalDensity.current) { 96.dp.toPx() }
    var dragOffsetPx by remember { mutableFloatStateOf(0f) }
    var settleJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val currentVisible by rememberUpdatedState(visible)
    val currentDismissible by rememberUpdatedState(dismissible)
    val canDragToDismiss = dismissible && onDismiss != null

    fun updateDragOffset(next: Float) {
        settleJob?.cancel()
        settleJob = null
        dragOffsetPx = next.coerceAtLeast(0f)
    }

    fun settleBackToZero() {
        settleJob?.cancel()
        val start = dragOffsetPx
        if (start <= 0f) {
            dragOffsetPx = 0f
            settleJob = null
            return
        }
        settleJob = scope.launch {
            try {
                animate(initialValue = start, targetValue = 0f) { value, _ ->
                    dragOffsetPx = value
                }
                dragOffsetPx = 0f
            } finally {
                if (dragOffsetPx < 0.5f) dragOffsetPx = 0f
            }
        }
    }

    fun handleRelease(velocityY: Float = 0f) {
        val dismissCb = currentOnDismiss
        if (currentDismissible && dismissCb != null && (dragOffsetPx > dismissThresholdPx || velocityY > 900f)) {
            dismissCb()
            settleJob?.cancel()
            settleJob = scope.launch {
                withFrameNanos { }
                if (currentVisible && dragOffsetPx > 0f) {
                    val start = dragOffsetPx
                    animate(initialValue = start, targetValue = 0f) { value, _ ->
                        dragOffsetPx = value
                    }
                    dragOffsetPx = 0f
                }
            }
        } else {
            settleBackToZero()
        }
    }

    LaunchedEffect(visible) {
        if (visible) {
            settleJob?.cancel()
            settleJob = null
            dragOffsetPx = 0f
        }
    }
    LaunchedEffect(dismissible) {
        if (!dismissible && currentVisible && dragOffsetPx > 0f) {
            settleBackToZero()
        }
    }

    val nestedScrollConnection = remember(dismissThresholdPx) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (!currentDismissible || currentOnDismiss == null || source != NestedScrollSource.UserInput) {
                    return Offset.Zero
                }
                if (dragOffsetPx > 0f && available.y < 0f) {
                    val next = (dragOffsetPx + available.y).coerceAtLeast(0f)
                    val consumed = next - dragOffsetPx
                    updateDragOffset(next)
                    return Offset(0f, consumed)
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (!currentDismissible || currentOnDismiss == null || source != NestedScrollSource.UserInput) {
                    return Offset.Zero
                }
                if (available.y > 0f && scrollState.value == 0) {
                    updateDragOffset(dragOffsetPx + available.y)
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (dragOffsetPx > 0f) {
                    handleRelease(velocityY = available.y)
                    return available
                }
                return Velocity.Zero
            }
        }
    }
    val grabberDragModifier = if (canDragToDismiss) {
        Modifier
            .fillMaxWidth()
            .pointerInput(canDragToDismiss, dismissThresholdPx) {
                try {
                    detectVerticalDragGestures(
                        onDragEnd = { handleRelease() },
                        onDragCancel = { settleBackToZero() },
                        onVerticalDrag = { change, dragAmount ->
                            change.consume()
                            updateDragOffset(dragOffsetPx + dragAmount)
                        }
                    )
                } finally {
                    if (currentVisible && dragOffsetPx > 0f) {
                        settleBackToZero()
                    }
                }
            }
    } else {
        Modifier.fillMaxWidth()
    }

    Column(
        modifier = modifier
            .align(Alignment.BottomCenter)
            .imePadding()
            .offset { IntOffset(0, dragOffsetPx.roundToInt()) }
            .fillMaxWidth()
            .nestedScroll(nestedScrollConnection)
            .layout { measurable, constraints ->
                val cap = (constraints.maxHeight * 0.92f).toInt()
                val p = measurable.measure(constraints.copy(maxHeight = cap))
                layout(p.width, p.height) { p.place(0, 0) }
            }
            .shadow(24.dp, shape, clip = false)
            .clip(shape)
            .background(c.surface)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {}
            )
            .windowInsetsPadding(WindowInsets.navigationBars.exclude(WindowInsets.ime).only(WindowInsetsSides.Bottom))
            .then(if (scrollable) Modifier.verticalScroll(scrollState) else Modifier)
            .padding(start = 20.dp, end = 20.dp, top = 0.dp, bottom = 24.dp)
    ) {
        Box(
            grabberDragModifier.padding(top = 10.dp, bottom = 16.dp),
            contentAlignment = Alignment.Center
        ) {
            Box(
                Modifier
                    .size(width = 38.dp, height = 4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(c.line2)
            )
        }
        content()
    }
}

/**
 * Scrim plus sheet. Tapping the scrim calls [onDismiss]; [scrimDescription] is its accessibility label
 * ("Close"). Put it last in a full-screen Box so it covers everything below.
 */
@Composable
fun BoxScope.SheetHost(
    visible: Boolean,
    onDismiss: () -> Unit,
    scrimDescription: String,
    dismissible: Boolean = true,
    content: @Composable () -> Unit
) {
    AnimatedVisibility(visible = visible, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.matchParentSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(AppTheme.colors.scrim)
                .semantics { contentDescription = scrimDescription; role = Role.Button }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = dismissible,
                    onClick = onDismiss
                )
        )
    }
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically { it },
        exit = slideOutVertically { it },
        modifier = Modifier.align(Alignment.BottomCenter)
    ) {
        Box(Modifier.fillMaxWidth()) {
            AppBottomSheet(
                onDismiss = onDismiss,
                visible = visible,
                dismissible = dismissible,
                content = content
            )
        }
    }
}

/** One toast message, with an optional action such as Undo. */
@Immutable
data class ToastData(
    val message: String,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
    val durationMs: Long? = null
)

/** Holds the current toast; show a new one with [show] (it replaces any visible toast). */
@Stable
class ToastController {
    internal var current by mutableStateOf<ToastData?>(null)
        private set
    internal var serial by mutableStateOf(0)
        private set

    fun show(
        message: String,
        actionLabel: String? = null,
        durationMs: Long? = null,
        onAction: (() -> Unit)? = null
    ): Int {
        current = ToastData(message, actionLabel, onAction, durationMs)
        serial += 1
        return serial
    }

    fun dismiss() {
        current = null
    }

    /** Dismisses the toast only if [expectedSerial] is still the active toast. */
    fun dismissIfSerial(expectedSerial: Int) {
        if (serial == expectedSerial) {
            current = null
        }
    }

    companion object {
        /** The design's visible time: 3.2 s with an action, 2.8 s without. */
        fun durationMillis(hasAction: Boolean): Long = if (hasAction) 3200L else 2800L
    }
}

/** The toast bubble: inverted colours (text on background), 14 dp corners, action as an underlined bold label. */
@Composable
fun AppToast(
    message: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    val c = AppTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .shadow(8.dp, RoundedCornerShape(14.dp))
            .clip(RoundedCornerShape(14.dp))
            .background(c.text)
            .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        KaspaInlineText(
            message,
            style = AppTheme.type.small,
            color = c.bg,
            modifier = Modifier.weight(1f)
        )
        if (actionLabel != null) {
            Box(
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button) { onAction?.invoke() }
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    actionLabel,
                    style = AppTheme.type.smallBold,
                    color = c.bg,
                    textDecoration = TextDecoration.Underline
                )
            }
        }
    }
}

/**
 * Shows [controller]'s toast at the bottom of the enclosing Box, [bottomPadding] above the edge
 * (the design uses 74 dp above the tab bar, 20 dp elsewhere), and hides it after its time.
 * Pressing the action runs it and closes the toast.
 */
@Composable
fun BoxScope.ToastHost(
    controller: ToastController,
    modifier: Modifier = Modifier,
    bottomPadding: Dp = 74.dp
) {
    val data = controller.current
    LaunchedEffect(controller.serial) {
        val shown = controller.current ?: return@LaunchedEffect
        delay(shown.durationMs ?: ToastController.durationMillis(shown.actionLabel != null))
        controller.dismiss()
    }
    AnimatedVisibility(
        visible = data != null,
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut(),
        modifier = modifier
            .align(Alignment.BottomCenter)
            .padding(start = 12.dp, end = 12.dp, bottom = bottomPadding)
    ) {
        // Keep the last message while fading out.
        val last = data ?: return@AnimatedVisibility
        AppToast(
            message = last.message,
            actionLabel = last.actionLabel,
            onAction = {
                controller.dismiss()
                last.onAction?.invoke()
            }
        )
    }
}

/** Back arrow icon button used in the design's top bars (48 dp target, 22 dp arrow). */
@Composable
fun BackButton(contentDescription: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    IconButton48(
        icon = AppIcons.Back,
        contentDescription = contentDescription,
        onClick = onClick,
        modifier = modifier,
        iconSize = 22.dp
    )
}
