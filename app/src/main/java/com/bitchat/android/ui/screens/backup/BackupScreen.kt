package com.bitchat.android.ui.screens.backup

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.feed.ui.NoPersonalizedLearning
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.AppIcon
import com.bitchat.android.ui.kit.BackButton
import com.bitchat.android.ui.kit.PrimaryButton
import com.bitchat.android.ui.kit.icons.AppIcons

/** The live hint under the password fields. [MoreChars] carries how many characters are still missing. */
sealed interface PasswordHint {
    data object None : PasswordHint
    data class MoreChars(val count: Int) : PasswordHint
    data object Mismatch : PasswordHint
    data object Good : PasswordHint
}

/**
 * Display state for Back up account. The password itself is held by the wiring; this layout only
 * shows its length and whether the two fields match. [canSave] needs at least 10 characters and a match.
 */
data class BackupUiState(
    val password: String = "",
    val repeatPassword: String = "",
    val saving: Boolean = false
) {
    val hint: PasswordHint
        get() = when {
            password.isEmpty() -> PasswordHint.None
            password.length < MIN_LENGTH -> PasswordHint.MoreChars(MIN_LENGTH - password.length)
            repeatPassword.isNotEmpty() && password != repeatPassword -> PasswordHint.Mismatch
            password == repeatPassword -> PasswordHint.Good
            else -> PasswordHint.None
        }
    val canSave: Boolean get() = password.length >= MIN_LENGTH && password == repeatPassword

    companion object {
        const val MIN_LENGTH = 10
    }
}

data class BackupActions(
    val onBack: () -> Unit = {},
    val onPasswordChange: (String) -> Unit = {},
    val onRepeatChange: (String) -> Unit = {},
    val onSave: () -> Unit = {}
)

@Composable
fun BackupScreen(state: BackupUiState, on: BackupActions, modifier: Modifier = Modifier) {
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
            Text(stringResource(R.string.l2_backup_title), style = AppTheme.type.title3, color = c.text)
        }
        HorizontalDivider(thickness = 1.dp, color = c.line)
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(20.dp)
        ) {
            Box(
                Modifier.size(52.dp).background(c.accentSoft, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                AppIcon(AppIcons.Shield, tint = c.accent, size = 26.dp)
            }
            Text(
                stringResource(R.string.l2_backup_head),
                style = AppTheme.type.title2,
                color = c.text,
                modifier = Modifier.padding(top = 16.dp)
            )
            Text(
                stringResource(R.string.l2_backup_body),
                style = AppTheme.type.body,
                color = c.muted,
                modifier = Modifier.padding(top = 6.dp)
            )
            Text(
                stringResource(R.string.l2_backup_pw1),
                style = AppTheme.type.captionSemi,
                color = c.muted,
                modifier = Modifier.padding(top = 22.dp, bottom = 6.dp)
            )
            PasswordField(state.password, on.onPasswordChange)
            Text(
                stringResource(R.string.l2_backup_pw2),
                style = AppTheme.type.captionSemi,
                color = c.muted,
                modifier = Modifier.padding(top = 14.dp, bottom = 6.dp)
            )
            PasswordField(state.repeatPassword, on.onRepeatChange)
            HintLine(state.hint)
            Text(
                stringResource(R.string.l2_backup_restore),
                style = AppTheme.type.micro,
                color = c.muted,
                modifier = Modifier.padding(top = 14.dp)
            )
        }
        PrimaryButton(
            text = stringResource(R.string.l2_backup_save),
            onClick = on.onSave,
            enabled = state.canSave && !state.saving,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 18.dp)
        )
    }
}

@Composable
private fun PasswordField(value: String, onChange: (String) -> Unit) {
    val c = AppTheme.colors
    NoPersonalizedLearning {
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            visualTransformation = PasswordVisualTransformation(),
            textStyle = AppTheme.type.body.copy(color = c.text),
            cursorBrush = SolidColor(c.accent),
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .background(c.surface, RoundedCornerShape(14.dp))
                .border(1.dp, c.line2, RoundedCornerShape(14.dp)),
            decorationBox = { inner ->
                Box(Modifier.fillMaxSize().padding(horizontal = 14.dp), contentAlignment = Alignment.CenterStart) {
                    inner()
                }
            }
        )
    }
}

@Composable
private fun HintLine(hint: PasswordHint) {
    val c = AppTheme.colors
    val (text, color) = when (hint) {
        PasswordHint.None -> "" to c.muted
        is PasswordHint.MoreChars -> stringResource(R.string.l2_hint_more_chars, hint.count) to c.muted
        PasswordHint.Mismatch -> stringResource(R.string.l2_hint_mismatch) to c.danger
        PasswordHint.Good -> stringResource(R.string.l2_hint_good) to c.accent
    }
    Text(
        text,
        style = AppTheme.type.caption,
        color = color,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(18.dp)
    )
}

// ----- Previews -----

@Preview(name = "Backup empty, light", showBackground = true, heightDp = 680)
@Composable
private fun BackupEmptyLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { BackupScreen(BackupUiState(), BackupActions()) }
}

@Preview(name = "Backup empty, dark", showBackground = true, heightDp = 680)
@Composable
private fun BackupEmptyDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { BackupScreen(BackupUiState(), BackupActions()) }
}

@Preview(name = "Backup matching, light", showBackground = true, heightDp = 680)
@Composable
private fun BackupMatchingLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        BackupScreen(BackupUiState("correct horse", "correct horse"), BackupActions())
    }
}

@Preview(name = "Backup matching, dark", showBackground = true, heightDp = 680)
@Composable
private fun BackupMatchingDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        BackupScreen(BackupUiState("correct horse battery", "correct horse battery"), BackupActions())
    }
}
