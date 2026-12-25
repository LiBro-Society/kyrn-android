package app.kyrn.ui.screens.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.Avatar
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.common.RemoteImage

data class RecipientOption(
    val pubkey: String,
    val name: String,
    val subtitle: String,
    val avatarUrl: String? = null,
    val isRecent: Boolean = false,
    val isTypedKey: Boolean = false
)

@Composable
fun RecipientPickerSheet(
    query: String,
    onQueryChange: (String) -> Unit,
    rows: List<RecipientOption>,
    onPick: (String) -> Unit
) {
    val c = AppTheme.colors
    val recentLabel = stringResource(R.string.c3_recipient_recent)
    val typedName = stringResource(R.string.c3_recipient_typed_name)
    Column(Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.c3_recipient_title),
            style = AppTheme.type.title3,
            color = c.text
        )
        Spacer(Modifier.height(12.dp))
        RecipientSearchField(query = query, onQueryChange = onQueryChange)
        Spacer(Modifier.height(12.dp))
        if (rows.isEmpty()) {
            Text(
                text = stringResource(R.string.c3_recipient_empty),
                style = AppTheme.type.small,
                color = c.muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 32.dp)
            )
        } else {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                rows.forEachIndexed { index, row ->
                    val startsRecent = row.isRecent && (index == 0 || !rows[index - 1].isRecent)
                    if (startsRecent) {
                        item(key = "label-recent") {
                            Text(
                                text = recentLabel,
                                style = AppTheme.type.caption,
                                color = c.muted,
                                modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp)
                            )
                        }
                    }
                    item(key = row.pubkey) {
                        RecipientItem(
                            row = row,
                            label = if (row.isTypedKey) typedName else row.name,
                            onClick = { onPick(row.pubkey) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RecipientSearchField(query: String, onQueryChange: (String) -> Unit) {
    val c = AppTheme.colors
    val placeholder = stringResource(R.string.c3_recipient_placeholder)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(c.surface, RoundedCornerShape(22.dp))
            .border(1.dp, c.line, RoundedCornerShape(22.dp))
            .padding(start = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AppIcon(AppIcons.Search, tint = c.muted, size = 18.dp)
        Spacer(Modifier.width(8.dp))
        Box(Modifier.fillMaxWidth()) {
            if (query.isEmpty()) {
                Text(placeholder, style = AppTheme.type.body, color = c.muted)
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = AppTheme.type.body.copy(color = c.text),
                cursorBrush = SolidColor(c.accent),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = placeholder }
            )
        }
    }
}

@Composable
private fun RecipientItem(row: RecipientOption, label: String, onClick: () -> Unit) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Avatar(
            pubkey = row.pubkey,
            name = row.name,
            size = 40.dp,
            picture = row.avatarUrl?.let { sheetPictureFor(it) }
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                label,
                style = AppTheme.type.bodySemi,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                row.subtitle,
                style = AppTheme.type.caption,
                color = c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun sheetPictureFor(url: String): @Composable () -> Unit = { RemoteImage(url, null, Modifier.fillMaxSize()) }

private val sampleRecipients = listOf(
    RecipientOption("a".repeat(64), "Ana Lee", "npub1anaqx7...k2d9", isRecent = true),
    RecipientOption("b".repeat(64), "Ben Okoro", "npub1benz4v...8wq1", isRecent = true),
    RecipientOption("c".repeat(64), "Cam Diaz", "npub1camt9e...5rr0"),
    RecipientOption("d".repeat(64), "Dee Park", "npub1deep2m...h7aa")
)

private val sampleTypedKey = listOf(
    RecipientOption("e".repeat(64), "npub1typed...x0ld", "npub1typed...x0ld", isTypedKey = true)
) + sampleRecipients

@Preview(name = "Recipient picker, light", showBackground = true, heightDp = 640)
@Composable
private fun RecipientPickerLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        RecipientPickerSheet(query = "", onQueryChange = {}, rows = sampleTypedKey, onPick = {})
    }
}

@Preview(name = "Recipient picker, dark", showBackground = true, heightDp = 640)
@Composable
private fun RecipientPickerDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        RecipientPickerSheet(query = "", onQueryChange = {}, rows = sampleTypedKey, onPick = {})
    }
}

@Preview(name = "Recipient picker empty, light", showBackground = true, heightDp = 320)
@Composable
private fun RecipientPickerEmptyLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        RecipientPickerSheet(query = "", onQueryChange = {}, rows = emptyList(), onPick = {})
    }
}

@Preview(name = "Recipient picker empty, dark", showBackground = true, heightDp = 320)
@Composable
private fun RecipientPickerEmptyDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        RecipientPickerSheet(query = "", onQueryChange = {}, rows = emptyList(), onPick = {})
    }
}
