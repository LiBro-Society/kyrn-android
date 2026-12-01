package com.bitchat.android.ui.screens.messages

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.Avatar
import com.bitchat.android.ui.kit.BackButton
import com.bitchat.android.ui.screens.common.RemoteImage

/** One message request. [text] is the first message, already formatted. */
data class MessageRequestRow(
    val id: String,
    val pubkey: String,
    val name: String,
    val handle: String,
    val text: String,
    val avatarUrl: String? = null
)

data class RequestsUiState(val rows: List<MessageRequestRow> = emptyList())

data class RequestsActions(
    val onBack: () -> Unit = {},
    val onAccept: (String) -> Unit = {},
    val onDelete: (String) -> Unit = {}
)

@Composable
fun RequestsScreen(state: RequestsUiState, on: RequestsActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Column(modifier = modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BackButton(stringResource(R.string.l2_back), on.onBack)
            Text(
                stringResource(R.string.l2_requests_title),
                style = AppTheme.type.title3,
                color = c.text
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
        LazyColumn(Modifier.weight(1f)) {
            item(key = "explainer") {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        stringResource(R.string.l2_requests_explainer),
                        style = AppTheme.type.caption,
                        color = c.muted,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                    )
                    Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
                }
            }
            if (state.rows.isEmpty()) {
                item(key = "none") {
                    Text(
                        stringResource(R.string.l2_requests_none),
                        style = AppTheme.type.small,
                        color = c.muted,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp, horizontal = 16.dp)
                    )
                }
            }
            items(state.rows, key = { it.id }) { row ->
                RequestItem(row, on)
                Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
            }
        }
    }
}

@Composable
private fun RequestItem(row: MessageRequestRow, on: RequestsActions) {
    val c = AppTheme.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            Avatar(
                pubkey = row.pubkey,
                name = row.name,
                size = 44.dp,
                picture = row.avatarUrl?.let { pictureFor(it) }
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        row.name,
                        style = AppTheme.type.bodySemi,
                        color = c.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        row.handle,
                        style = AppTheme.type.body,
                        color = c.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(row.text, style = AppTheme.type.small, color = c.text, modifier = Modifier.padding(top = 2.dp))
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 56.dp, top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ActionPill(
                label = stringResource(R.string.l2_requests_accept),
                filled = true,
                onClick = { on.onAccept(row.id) },
                modifier = Modifier.weight(1f)
            )
            ActionPill(
                label = stringResource(R.string.l2_requests_delete),
                filled = false,
                onClick = { on.onDelete(row.id) },
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun ActionPill(label: String, filled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(21.dp)
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(42.dp)
                .clip(shape)
                .background(if (filled) c.accent else Color.Transparent, shape)
                .then(if (filled) Modifier else Modifier.border(1.dp, c.line2, shape)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                label,
                style = AppTheme.type.smallSemi,
                color = if (filled) c.onAccent else c.text
            )
        }
    }
}

/** Picture slot for an avatar: the remote image for a URL. */
private fun pictureFor(url: String): @Composable () -> Unit = { RemoteImage(url, null, Modifier.fillMaxSize()) }

// ----- Previews -----

private val sampleRequests = listOf(
    MessageRequestRow(
        "r1", "e".repeat(64), "Eli Stone", "@eli",
        "Hi, are you the one organising the charging point? I can bring a second generator."
    ),
    MessageRequestRow(
        "r2", "f".repeat(64), "Fay Moreau", "@fay",
        "We saw your post about the water point. Want to coordinate on Saturday?"
    )
)

@Preview(name = "Requests, light", showBackground = true, heightDp = 640)
@Composable
private fun RequestsLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { RequestsScreen(RequestsUiState(sampleRequests), RequestsActions()) }
}

@Preview(name = "Requests, dark", showBackground = true, heightDp = 640)
@Composable
private fun RequestsDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { RequestsScreen(RequestsUiState(sampleRequests), RequestsActions()) }
}

@Preview(name = "Requests empty, light", showBackground = true, heightDp = 360)
@Composable
private fun RequestsEmptyLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { RequestsScreen(RequestsUiState(), RequestsActions()) }
}

@Preview(name = "Requests empty, dark", showBackground = true, heightDp = 360)
@Composable
private fun RequestsEmptyDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { RequestsScreen(RequestsUiState(), RequestsActions()) }
}
