package com.bitchat.android.ui.screens.wallet

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.AppIcon
import com.bitchat.android.ui.kit.AppTextButton
import com.bitchat.android.ui.kit.PrimaryButton
import com.bitchat.android.ui.kit.icons.AppIcons

/** The warning sheet has no display values of its own; kept as a state type so every screen has the same shape. */
class RecoveryWordsGateUiState

data class RecoveryWordsGateActions(
    val onShowWords: () -> Unit = {},
    val onNotNow: () -> Unit = {}
)

/** Content of the warning sheet shown before the words. Put it inside [com.bitchat.android.ui.kit.AppBottomSheet]. */
@Composable
fun RecoveryWordsGateSheet(
    state: RecoveryWordsGateUiState,
    on: RecoveryWordsGateActions,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    Column(modifier = modifier.fillMaxWidth()) {
        Box(
            Modifier
                .size(48.dp)
                .background(c.bg, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            AppIcon(AppIcons.Key, tint = c.warn, size = 24.dp)
        }
        Text(
            stringResource(R.string.l2_gate_title),
            style = AppTheme.type.title2,
            color = c.text,
            modifier = Modifier.padding(top = 14.dp)
        )
        Text(
            stringResource(R.string.l2_gate_text),
            style = AppTheme.type.body,
            color = c.muted,
            modifier = Modifier.padding(top = 6.dp)
        )
        PrimaryButton(
            text = stringResource(R.string.l2_gate_show),
            onClick = on.onShowWords,
            modifier = Modifier.fillMaxWidth().padding(top = 18.dp)
        )
        AppTextButton(
            text = stringResource(R.string.l2_gate_not_now),
            onClick = on.onNotNow,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
        )
    }
}

// ----- Previews -----

@Preview(name = "Recovery gate, light", showBackground = true, heightDp = 420)
@Composable
private fun RecoveryGateLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { RecoveryWordsGateSheet(RecoveryWordsGateUiState(), RecoveryWordsGateActions()) }
}

@Preview(name = "Recovery gate, dark", showBackground = true, heightDp = 420)
@Composable
private fun RecoveryGateDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { RecoveryWordsGateSheet(RecoveryWordsGateUiState(), RecoveryWordsGateActions()) }
}
