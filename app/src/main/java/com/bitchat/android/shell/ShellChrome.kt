package com.bitchat.android.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.ui.kit.Avatar
import com.bitchat.android.ui.kit.AppIcon
import com.bitchat.android.ui.kit.KaspaCoinIcon
import com.bitchat.android.ui.kit.KaspaInlineText
import com.bitchat.android.ui.kit.StatusPill
import com.bitchat.android.ui.kit.ToastController
import com.bitchat.android.ui.kit.icons.AppIcons

/** One place any screen can raise a toast from: `ShellToast.show("...")`. Drawn by the shell. */
object ShellToast {
    val controller = ToastController()

    fun show(
        message: String,
        actionLabel: String? = null,
        durationMs: Long? = null,
        onAction: (() -> Unit)? = null
    ): Int = controller.show(message, actionLabel, durationMs, onAction)

    fun dismissIfSerial(expectedSerial: Int) = controller.dismissIfSerial(expectedSerial)
}

private data class TabSpec(
    val tab: Tab,
    val labelRes: Int,
    val icon: ImageVector,
    val activeIcon: ImageVector
)

private val TAB_SPECS = listOf(
    TabSpec(Tab.HOME, R.string.p5_tab_home, AppIcons.Home, AppIcons.HomeFilled),
    TabSpec(Tab.SEARCH, R.string.p5_tab_search, AppIcons.Search, AppIcons.SearchActive),
    TabSpec(Tab.NEARBY, R.string.p5_tab_nearby, AppIcons.Nearby, AppIcons.NearbyActive),
    TabSpec(Tab.ALERTS, R.string.p5_tab_alerts, AppIcons.Bell, AppIcons.BellFilled),
    TabSpec(Tab.MESSAGES, R.string.p5_tab_messages, AppIcons.Mail, AppIcons.MailActive)
)

/**
 * Five icon-only tabs (design TAB BAR): active state, a count badge on Alerts and Messages, and a
 * small dot on Nearby. 60 dp high plus the navigation-bar inset; every tab is a 56 x 48 dp target.
 */
@Composable
fun AppTabBar(
    selected: Tab,
    alertsCount: Int,
    messagesCount: Int,
    nearbyDot: Boolean,
    onSelect: (Tab) -> Unit
) {
    val c = AppTheme.colors
    Column(Modifier.background(c.bg).navigationBarsPadding()) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
        Row(
            Modifier.fillMaxWidth().height(59.dp),
            horizontalArrangement = Arrangement.SpaceAround,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TAB_SPECS.forEach { spec ->
                val isSelected = spec.tab == selected
                val badge = when (spec.tab) {
                    Tab.ALERTS -> ShellHints.badgeText(alertsCount)
                    Tab.MESSAGES -> ShellHints.badgeText(messagesCount)
                    else -> null
                }
                val label = when (spec.tab) {
                    Tab.ALERTS -> if (alertsCount > 0) stringResource(R.string.p5_tab_alerts_unread, alertsCount) else stringResource(spec.labelRes)
                    Tab.MESSAGES -> if (messagesCount > 0) stringResource(R.string.p5_tab_messages_unread, messagesCount) else stringResource(spec.labelRes)
                    else -> stringResource(spec.labelRes)
                }
                Box(
                    modifier = Modifier
                        .size(width = 56.dp, height = 48.dp)
                        .clip(CircleShape)
                        .semantics { role = Role.Tab; this.selected = isSelected; contentDescription = label }
                        .clickable { onSelect(spec.tab) },
                    contentAlignment = Alignment.Center
                ) {
                    AppIcon(
                        icon = if (isSelected) spec.activeIcon else spec.icon,
                        tint = if (isSelected) c.text else c.muted,
                        size = 26.dp
                    )
                    if (badge != null) {
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .offset(x = (-8).dp, y = 5.dp)
                                .heightIn(min = 18.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(c.accent)
                                .padding(horizontal = 5.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(badge, style = AppTheme.type.badge, color = c.onAccent, maxLines = 1)
                        }
                    }
                    if (spec.tab == Tab.NEARBY && nearbyDot) {
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .offset(x = (-12).dp, y = 9.dp)
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(c.accent)
                                .border(2.dp, c.bg, CircleShape)
                        )
                    }
                }
            }
        }
    }
}

/** The 58 dp compose button (design FAB). Place it at the bottom end of the content area. */
@Composable
fun BoxScope.ComposeFab(bottomPadding: androidx.compose.ui.unit.Dp, onClick: () -> Unit) {
    val c = AppTheme.colors
    val newPost = stringResource(R.string.p5_new_post)
    Box(
        Modifier
            .align(Alignment.BottomEnd)
            .padding(end = 16.dp, bottom = bottomPadding)
            .size(58.dp)
            .shadow(8.dp, CircleShape)
            .clip(CircleShape)
            .background(c.accent)
            .semantics { role = Role.Button; contentDescription = newPost }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        AppIcon(AppIcons.Plus, tint = c.onAccent, size = 26.dp)
    }
}

/** App mark: an accent ring with a centre dot. */
@Composable
fun AppMark(size: androidx.compose.ui.unit.Dp = 28.dp, modifier: Modifier = Modifier) {
    val accent = AppTheme.colors.accent
    Canvas(modifier.size(size)) {
        val k = this.size.width / 28f
        drawCircle(accent, radius = 10.5f * k, center = Offset(14f * k, 14f * k), style = Stroke(width = 2.6f * k))
        drawCircle(accent, radius = 3.4f * k, center = Offset(14f * k, 14f * k))
    }
}

/** What the side menu shows; everything is plain data so the menu stays a dumb view. */
data class SideMenuState(
    val avatarPubkey: String,
    val name: String,
    val handle: String,
    val followingCount: Int?,
    val followersText: String? = null,
    val balanceText: String?,
    val backupPending: Boolean,
    val avatarUrl: String? = null
)

/** Left side menu (design DRAWER): scrim, 304 dp panel, four items. */
@Composable
fun BoxScope.SideMenu(
    visible: Boolean,
    state: SideMenuState,
    onClose: () -> Unit,
    onProfile: () -> Unit,
    onWallet: () -> Unit,
    onBackup: () -> Unit,
    onSettings: () -> Unit,
    onFollowing: () -> Unit = {},
    onFollowers: () -> Unit = {}
) {
    val c = AppTheme.colors
    val closeMenu = stringResource(R.string.p5_close_menu)
    AnimatedVisibility(visible = visible, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.matchParentSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(c.scrim)
                .semantics { role = Role.Button; contentDescription = closeMenu }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClose
                )
        )
    }
    AnimatedVisibility(
        visible = visible,
        enter = slideInHorizontally { -it },
        exit = slideOutHorizontally { -it },
        modifier = Modifier.align(Alignment.CenterStart)
    ) {
        val dismissThresholdPx = with(LocalDensity.current) { 80.dp.toPx() }
        val dragX = remember { mutableFloatStateOf(0f) }
        val currentVisible by rememberUpdatedState(visible)
        val currentOnClose by rememberUpdatedState(onClose)
        LaunchedEffect(visible) {
            if (visible) dragX.floatValue = 0f
        }
        Row(
            Modifier
                .fillMaxHeight()
                .width(305.dp)
                .offset { IntOffset(dragX.floatValue.roundToInt(), 0) }
                .pointerInput(dismissThresholdPx) {
                    var dismissed = false
                    try {
                        detectHorizontalDragGestures(
                            onDragEnd = {
                                if (dragX.floatValue <= -dismissThresholdPx) {
                                    dismissed = true
                                    currentOnClose()
                                } else {
                                    dragX.floatValue = 0f
                                }
                            },
                            onDragCancel = {
                                if (!dismissed) dragX.floatValue = 0f
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                dragX.floatValue = (dragX.floatValue + dragAmount).coerceAtMost(0f)
                            }
                        )
                    } finally {
                        if (!dismissed && currentVisible) dragX.floatValue = 0f
                    }
                }
        ) {
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(c.bg)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 8.dp, end = 8.dp, top = 22.dp, bottom = 18.dp)
            ) {
                Column(Modifier.padding(horizontal = 14.dp)) {
                    Avatar(
                        pubkey = state.avatarPubkey,
                        name = state.name,
                        size = 48.dp,
                        picture = state.avatarUrl?.let { url ->
                            { com.bitchat.android.ui.screens.common.RemoteImage(url, null, Modifier.fillMaxSize()) }
                        }
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(state.name, style = AppTheme.type.title3, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(state.handle, style = AppTheme.type.small, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (state.followingCount != null) {
                        Spacer(Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                Modifier
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable(role = Role.Button, onClick = onFollowing)
                                    .padding(horizontal = 4.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(state.followingCount.toString(), style = AppTheme.type.smallBold, color = c.text)
                                Text(" " + stringResource(R.string.p5_menu_following), style = AppTheme.type.small, color = c.muted)
                            }
                            if (state.followersText != null) {
                                Row(
                                    Modifier
                                        .heightIn(min = 48.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable(role = Role.Button, onClick = onFollowers)
                                        .padding(horizontal = 4.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(state.followersText, style = AppTheme.type.smallBold, color = c.text)
                                    Text(" " + stringResource(R.string.p5_menu_followers), style = AppTheme.type.small, color = c.muted)
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                MenuRow(AppIcons.Person, stringResource(R.string.p5_menu_profile), onProfile)
                MenuRow(
                    icon = null,
                    label = stringResource(R.string.p5_menu_wallet),
                    onClick = onWallet,
                    iconContent = { KaspaCoinIcon(size = 24.dp) },
                    trailing = {
                        if (state.balanceText != null) {
                            KaspaInlineText(
                                stringResource(R.string.p5_menu_balance, state.balanceText),
                                style = AppTheme.type.smallMedium,
                                color = c.muted
                            )
                        }
                    }
                )
                MenuRow(
                    AppIcons.Shield,
                    stringResource(R.string.p5_menu_backup),
                    onBackup,
                    trailing = {
                        if (state.backupPending) {
                            Box(Modifier.size(9.dp).clip(CircleShape).background(c.warn))
                        }
                    }
                )
                MenuRow(AppIcons.Settings, stringResource(R.string.p5_menu_settings), onSettings)
            }
            Box(Modifier.fillMaxHeight().width(1.dp).background(c.line))
        }
    }
}

@Composable
private fun MenuRow(
    icon: ImageVector?,
    label: String,
    onClick: () -> Unit,
    iconContent: (@Composable () -> Unit)? = null,
    trailing: @Composable () -> Unit = {}
) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .height(54.dp)
            .clip(RoundedCornerShape(12.dp))
            .semantics { role = Role.Button }
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        if (iconContent != null) {
            iconContent()
        } else if (icon != null) {
            AppIcon(icon, tint = c.text, size = 24.dp)
        }
        Text(label, style = AppTheme.type.menuItem, color = c.text, modifier = Modifier.weight(1f))
        trailing()
    }
}
