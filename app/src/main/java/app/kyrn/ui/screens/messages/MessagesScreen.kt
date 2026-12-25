package app.kyrn.ui.screens.messages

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.Avatar
import app.kyrn.ui.kit.IconButton48
import app.kyrn.ui.kit.KaspaInlineText
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.common.RemoteImage

data class ConversationRow(
    val id: String,
    val pubkey: String,
    val name: String,
    val lastText: String,
    val time: String,
    val unread: Boolean = false,
    val avatarUrl: String? = null
)

data class MessagesUiState(
    val requestCount: Int = 0,
    val conversations: List<ConversationRow> = emptyList(),
    val phoneNudge: Boolean = false,
    val phoneNudgeBusy: Boolean = false
)

data class MessagesActions(
    val onNewMessage: () -> Unit = {},
    val onOpenRequests: () -> Unit = {},
    val onOpenConversation: (String) -> Unit = {},
    val onLongPressConversation: (String) -> Unit = {},
    val onRestoreBackup: () -> Unit = {},
    val onUseThisPhone: () -> Unit = {}
)

@Composable
internal fun PhoneNudgeCard(
    text: String,
    restoreLabel: String,
    useThisPhoneLabel: String,
    busy: Boolean,
    onRestoreBackup: () -> Unit,
    onUseThisPhone: () -> Unit
) {
    val c = AppTheme.colors
    val cardShape = RoundedCornerShape(16.dp)
    val pill = RoundedCornerShape(24.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .background(c.surface, cardShape)
            .border(1.dp, c.line2, cardShape)
            .padding(14.dp)
    ) {
        Text(text, style = AppTheme.type.small, color = c.text)
        Box(
            Modifier
                .padding(top = 10.dp)
                .heightIn(min = 48.dp)
                .clip(pill)
                .background(c.text, pill)
                .clickable(role = Role.Button, onClick = onRestoreBackup)
                .padding(horizontal = 18.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(restoreLabel, style = AppTheme.type.smallSemi, color = c.bg)
        }
        Box(
            Modifier
                .padding(top = 4.dp)
                .heightIn(min = 48.dp)
                .clip(pill)
                .clickable(enabled = !busy, role = Role.Button, onClick = onUseThisPhone)
                .padding(horizontal = 4.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            Text(
                useThisPhoneLabel,
                style = AppTheme.type.smallSemi,
                color = if (busy) c.muted.copy(alpha = 0.5f) else c.muted
            )
        }
    }
}

@Composable
fun MessagesScreen(
    state: MessagesUiState,
    on: MessagesActions,
    modifier: Modifier = Modifier,
    listState: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState()
) {
    val c = AppTheme.colors
    Column(modifier = modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(54.dp)
                .padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(R.string.l2_messages_title),
                style = AppTheme.type.title2,
                color = c.text,
                modifier = Modifier.weight(1f)
            )
            IconButton48(
                icon = AppIcons.Edit,
                contentDescription = stringResource(R.string.l2_messages_new),
                onClick = on.onNewMessage,
                iconSize = 22.dp
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
        LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
            if (state.phoneNudge) {
                item(key = "phone-nudge", contentType = "phone-nudge") {
                    PhoneNudgeCard(
                        text = stringResource(R.string.pq_owned_elsewhere_nudge),
                        restoreLabel = stringResource(R.string.p5_wallet_restore_backup),
                        useThisPhoneLabel = stringResource(R.string.pq_use_this_phone),
                        busy = state.phoneNudgeBusy,
                        onRestoreBackup = on.onRestoreBackup,
                        onUseThisPhone = on.onUseThisPhone
                    )
                }
            }
            if (state.requestCount > 0) {
                item(key = "requests", contentType = "requests") {
                    RequestsRow(state.requestCount, on.onOpenRequests)
                    Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
                }
            }
            items(state.conversations, key = { it.id }, contentType = { "conversation" }) { conv ->
                ConversationItem(
                    conv = conv,
                    onClick = { on.onOpenConversation(conv.id) },
                    onLongClick = { on.onLongPressConversation(conv.id) }
                )
            }
            if (state.conversations.isEmpty()) {
                item(key = "empty", contentType = "empty") {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 32.dp, vertical = 48.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            Modifier
                                .size(56.dp)
                                .clip(CircleShape)
                                .background(c.surface2),
                            contentAlignment = Alignment.Center
                        ) {
                            AppIcon(AppIcons.Mail, tint = c.muted, size = 24.dp)
                        }
                        Spacer(Modifier.height(14.dp))
                        Text(
                            stringResource(R.string.l2_messages_empty),
                            style = AppTheme.type.small,
                            color = c.muted,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(16.dp))
                        val ctaShape = RoundedCornerShape(20.dp)
                        Box(
                            Modifier
                                .heightIn(min = 48.dp)
                                .clip(ctaShape)
                                .clickable(role = Role.Button, onClick = on.onNewMessage),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                Modifier
                                    .height(40.dp)
                                    .clip(ctaShape)
                                    .background(c.accent, ctaShape)
                                    .padding(horizontal = 20.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    stringResource(R.string.p5_messages_new_cta),
                                    style = AppTheme.type.smallSemi,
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

@Composable
private fun RequestsRow(count: Int, onClick: () -> Unit) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(48.dp).background(c.surface2, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            AppIcon(AppIcons.Mail, tint = c.muted, size = 22.dp)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.l2_requests_row_title), style = AppTheme.type.bodySemi, color = c.text)
            Text(stringResource(R.string.l2_requests_row_sub), style = AppTheme.type.caption, color = c.muted)
        }
        Box(
            Modifier
                .height(22.dp)
                .background(c.accent, RoundedCornerShape(11.dp))
                .padding(horizontal = 7.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(count.toString(), style = AppTheme.type.microBold, color = c.onAccent)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationItem(
    conv: ConversationRow,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {}
) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(role = Role.Button, onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Avatar(
            pubkey = conv.pubkey,
            name = conv.name,
            size = 48.dp,
            picture = conv.avatarUrl?.let { pictureFor(it) }
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    conv.name,
                    style = AppTheme.type.bodySemi,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).padding(end = 8.dp)
                )
                Text(conv.time, style = AppTheme.type.caption, color = c.muted)
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                KaspaInlineText(
                    conv.lastText,
                    style = AppTheme.type.smallMedium,
                    color = if (conv.unread) c.text else c.muted,
                    maxLines = 1,
                    modifier = Modifier.weight(1f)
                )
                if (conv.unread) {
                    Spacer(Modifier.width(8.dp))
                    Box(Modifier.size(10.dp).background(c.accent, CircleShape))
                }
            }
        }
    }
}

private fun pictureFor(url: String): @Composable () -> Unit = { RemoteImage(url, null, Modifier.fillMaxSize()) }

private val sampleConversations = listOf(
    ConversationRow("a", "a".repeat(64), "Ana Lee", "Thanks for the tip!", "2m", unread = true),
    ConversationRow("b", "b".repeat(64), "Ben Okoro", "See you at the rail yard", "1h"),
    ConversationRow("c", "c".repeat(64), "Cam Diaz", "You sent 3 \$KAS", "Mon"),
    ConversationRow("d", "d".repeat(64), "Dee Park", "Thanks, fixed the link.", "Sun")
)

@Preview(name = "Messages, light", showBackground = true, heightDp = 640)
@Composable
private fun MessagesLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        MessagesScreen(MessagesUiState(requestCount = 2, conversations = sampleConversations), MessagesActions())
    }
}

@Preview(name = "Messages, dark", showBackground = true, heightDp = 640)
@Composable
private fun MessagesDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        MessagesScreen(MessagesUiState(requestCount = 2, conversations = sampleConversations), MessagesActions())
    }
}

@Preview(name = "Messages empty, light", showBackground = true, heightDp = 400)
@Composable
private fun MessagesEmptyLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { MessagesScreen(MessagesUiState(), MessagesActions()) }
}

@Preview(name = "Messages empty, dark", showBackground = true, heightDp = 400)
@Composable
private fun MessagesEmptyDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { MessagesScreen(MessagesUiState(), MessagesActions()) }
}
