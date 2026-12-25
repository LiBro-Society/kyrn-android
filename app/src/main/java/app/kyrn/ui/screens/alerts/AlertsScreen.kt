package app.kyrn.ui.screens.alerts

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.Avatar
import app.kyrn.ui.kit.appendKaspaInline
import app.kyrn.ui.kit.kaspaInlineContent
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.common.RemoteImage

enum class AlertsTab { ALL, MENTIONS }

enum class AlertKind { TIP, LIKE, REPOST, REPLY, MENTION, FOLLOW }

enum class AlertCheckedNetwork { NONE, KASPA, BASE }

data class AlertRow(
    val id: String,
    val pubkey: String,
    val name: String,
    val kind: AlertKind,
    val text: String,
    val sub: String? = null,
    val time: String,
    val unread: Boolean = false,
    val checkedOnNetwork: Boolean = false,
    val checkedNetwork: AlertCheckedNetwork = if (checkedOnNetwork) AlertCheckedNetwork.KASPA else AlertCheckedNetwork.NONE,
    val avatarUrl: String? = null
)

data class AlertsUiState(
    val tab: AlertsTab = AlertsTab.ALL,
    val rows: List<AlertRow> = emptyList()
)

data class AlertsActions(
    val onTab: (AlertsTab) -> Unit = {},
    val onOpenRow: (String) -> Unit = {}
)

@Composable
fun AlertsScreen(
    state: AlertsUiState,
    on: AlertsActions,
    modifier: Modifier = Modifier,
    listState: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState()
) {
    val c = AppTheme.colors
    Column(modifier = modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                Text(stringResource(R.string.l2_alerts_title), style = AppTheme.type.title2, color = c.text)
            }
            Row(Modifier.fillMaxWidth()) {
                TabButton(
                    label = stringResource(R.string.l2_alerts_tab_all),
                    selected = state.tab == AlertsTab.ALL,
                    barWidth = 36.dp,
                    onClick = { on.onTab(AlertsTab.ALL) },
                    modifier = Modifier.weight(1f)
                )
                TabButton(
                    label = stringResource(R.string.l2_alerts_tab_mentions),
                    selected = state.tab == AlertsTab.MENTIONS,
                    barWidth = 68.dp,
                    onClick = { on.onTab(AlertsTab.MENTIONS) },
                    modifier = Modifier.weight(1f)
                )
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
        }
        LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
            items(state.rows, key = { it.id }, contentType = { "alert" }) { row ->
                AlertItem(row, onClick = { on.onOpenRow(row.id) })
                HorizontalDivider(thickness = 1.dp, color = c.line)
            }
            if (state.rows.isEmpty()) {
                item(key = "empty", contentType = "empty") {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 32.dp, vertical = 52.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            Modifier
                                .size(56.dp)
                                .clip(CircleShape)
                                .background(c.surface2),
                            contentAlignment = Alignment.Center
                        ) {
                            AppIcon(AppIcons.Bell, tint = c.muted, size = 24.dp)
                        }
                        Text(
                            stringResource(R.string.l2_alerts_empty),
                            style = AppTheme.type.small,
                            color = c.muted,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TabButton(
    label: String,
    selected: Boolean,
    barWidth: androidx.compose.ui.unit.Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    val textColor by animateColorAsState(if (selected) c.text else c.muted, label = "alerts-tab-text")
    val barColor by animateColorAsState(if (selected) c.accent else Color.Transparent, label = "alerts-tab-bar")
    Box(
        modifier
            .height(48.dp)
            .clickable(role = Role.Tab, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            style = if (selected) AppTheme.type.bodyBold else AppTheme.type.bodyMedium,
            color = textColor
        )
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .size(width = barWidth, height = 3.dp)
                .background(barColor, RoundedCornerShape(2.dp))
        )
    }
}

@Composable
private fun AlertItem(row: AlertRow, onClick: () -> Unit) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (row.unread) c.accentSoft else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(Modifier.width(28.dp).padding(top = 4.dp), contentAlignment = Alignment.TopCenter) {
            val (icon, tint) = iconFor(row.kind)
            AppIcon(icon, tint = tint, size = 22.dp)
        }
        Column(Modifier.weight(1f)) {
            Avatar(
                pubkey = row.pubkey,
                name = row.name,
                size = 32.dp,
                picture = row.avatarUrl?.let { pictureFor(it) }
            )
            Spacer(Modifier.height(6.dp))
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(row.name) }
                    append(" ")
                    appendKaspaInline(row.text)
                },
                inlineContent = kaspaInlineContent(AppTheme.type.body.fontSize),
                style = AppTheme.type.body,
                color = c.text
            )
            val checkedLabel = when (row.checkedNetwork) {
                AlertCheckedNetwork.NONE -> null
                AlertCheckedNetwork.KASPA -> stringResource(R.string.l2_checked_on_network)
                AlertCheckedNetwork.BASE -> stringResource(R.string.p5_chat_pay_base_checked)
            }
            if (checkedLabel != null) {
                val badgeFg = if (c.isDark) c.accent else Color(0xFF076258)
                Row(
                    Modifier
                        .padding(top = 4.dp)
                        .height(20.dp)
                        .background(c.accentSoft, RoundedCornerShape(10.dp))
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    AppIcon(AppIcons.Check, tint = badgeFg, size = 11.dp)
                    Text(
                        checkedLabel,
                        style = AppTheme.type.badge,
                        color = badgeFg
                    )
                }
            }
            row.sub?.let {
                Text(
                    it,
                    style = AppTheme.type.small,
                    color = c.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
        Text(row.time, style = AppTheme.type.caption, color = c.muted)
    }
}

private fun pictureFor(url: String): @Composable () -> Unit = { RemoteImage(url, null, Modifier.fillMaxSize()) }

@Composable
private fun iconFor(kind: AlertKind): Pair<androidx.compose.ui.graphics.vector.ImageVector, Color> {
    val c = AppTheme.colors
    return when (kind) {
        AlertKind.TIP -> AppIcons.DollarCoin to c.accent
        AlertKind.LIKE -> AppIcons.HeartFilled to c.like
        AlertKind.REPOST -> AppIcons.Repost to c.accent
        AlertKind.REPLY -> AppIcons.Reply to c.muted
        AlertKind.MENTION -> AppIcons.Reply to c.muted
        AlertKind.FOLLOW -> AppIcons.Person to c.accent
    }
}

private val sampleRows = listOf(
    AlertRow("1", "a".repeat(64), "Ana Lee", AlertKind.TIP, "tipped you 2 \$KAS",
        sub = "on “Water point at the school gym…”", time = "5m", unread = true, checkedOnNetwork = true),
    AlertRow("2", "b".repeat(64), "Ben Okoro", AlertKind.REPLY, "replied to you",
        sub = "“I’ll bring the folding table.”", time = "20m", unread = true),
    AlertRow("3", "c".repeat(64), "Cam Diaz", AlertKind.LIKE, "and 3 others liked your post",
        sub = "“Water point at the school gym…”", time = "1h", unread = true),
    AlertRow("4", "d".repeat(64), "Dee Park", AlertKind.FOLLOW, "followed you", time = "3h")
)

private val allState = AlertsUiState(AlertsTab.ALL, sampleRows)
private val mentionsState = AlertsUiState(
    AlertsTab.MENTIONS,
    sampleRows.filter { it.kind == AlertKind.REPLY || it.kind == AlertKind.MENTION }
)

@Preview(name = "Alerts all, light", showBackground = true, heightDp = 760)
@Composable
private fun AlertsAllLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { AlertsScreen(allState, AlertsActions()) }
}

@Preview(name = "Alerts all, dark", showBackground = true, heightDp = 760)
@Composable
private fun AlertsAllDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { AlertsScreen(allState, AlertsActions()) }
}

@Preview(name = "Alerts mentions, light", showBackground = true, heightDp = 400)
@Composable
private fun AlertsMentionsLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { AlertsScreen(mentionsState, AlertsActions()) }
}

@Preview(name = "Alerts mentions, dark", showBackground = true, heightDp = 400)
@Composable
private fun AlertsMentionsDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { AlertsScreen(mentionsState, AlertsActions()) }
}
