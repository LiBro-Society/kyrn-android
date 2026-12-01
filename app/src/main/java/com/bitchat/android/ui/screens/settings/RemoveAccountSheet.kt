package com.bitchat.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.AppTextButton
import com.bitchat.android.ui.kit.PrimaryButton
import com.bitchat.android.ui.kit.appendKaspaInline
import com.bitchat.android.ui.kit.kaspaInlineContent

/**
 * Balance on this phone's wallet, already formatted (for example "42.50").
 * When [warningMessage] is set (for example from KaspaWalletGuard for unconfirmed payments or an
 * unreadable wallet), it is shown directly in place of the balance-only copy.
 */
data class RemoveAccountUiState(
    val balance: String = "",
    val warningMessage: String? = null,
    val removing: Boolean = false
)

data class RemoveAccountActions(
    val onSaveBackup: () -> Unit = {},
    val onRemoveAnyway: () -> Unit = {}
)

/** Content of the remove-account sheet. Put it inside [com.bitchat.android.ui.kit.AppBottomSheet]. */
@Composable
fun RemoveAccountSheet(state: RemoveAccountUiState, on: RemoveAccountActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            stringResource(R.string.l2_remove_title),
            style = AppTheme.type.title2,
            color = c.text
        )
        val warning = state.warningMessage?.takeIf { it.isNotBlank() }
            ?: if (state.balance.isNotEmpty()) stringResource(R.string.l2_remove_text, state.balance)
            else stringResource(R.string.p5_remove_no_balance_text)
        val start = if (state.warningMessage == null && state.balance.isNotEmpty()) warning.indexOf(state.balance) else -1
        Text(
            buildAnnotatedString {
                appendKaspaInline(warning)
                if (start >= 0) {
                    addStyle(SpanStyle(fontWeight = FontWeight.Bold), start, start + state.balance.length)
                }
            },
            inlineContent = kaspaInlineContent(AppTheme.type.small.fontSize),
            style = AppTheme.type.small,
            color = c.text,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp)
                .background(c.bg, RoundedCornerShape(14.dp))
                .border(1.dp, c.line2, RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp)
        )
        PrimaryButton(
            text = stringResource(R.string.l2_remove_save),
            onClick = on.onSaveBackup,
            enabled = !state.removing,
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp)
        )
        AppTextButton(
            text = stringResource(R.string.l2_remove_anyway),
            onClick = { if (!state.removing) on.onRemoveAnyway() },
            color = c.danger,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
        )
    }
}

// ----- Previews -----

@Preview(name = "Remove account, light", showBackground = true, heightDp = 420)
@Composable
private fun RemoveLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { RemoveAccountSheet(RemoveAccountUiState("42.50"), RemoveAccountActions()) }
}

@Preview(name = "Remove account, dark", showBackground = true, heightDp = 420)
@Composable
private fun RemoveDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { RemoveAccountSheet(RemoveAccountUiState("42.50"), RemoveAccountActions()) }
}
