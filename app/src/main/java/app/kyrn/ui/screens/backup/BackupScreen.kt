package app.kyrn.ui.screens.backup

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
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
import app.kyrn.R
import app.kyrn.feed.ui.NoPersonalizedLearning
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.BackButton
import app.kyrn.ui.kit.PrimaryButton
import app.kyrn.ui.kit.icons.AppIcons

sealed interface PasswordHint {
    data object None : PasswordHint
    data class MoreChars(val count: Int) : PasswordHint
    data object Mismatch : PasswordHint
    data object Good : PasswordHint
}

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
    val focus = LocalFocusManager.current
    var showPasswords by rememberSaveable { mutableStateOf(false) }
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
            PasswordField(
                value = state.password,
                onChange = on.onPasswordChange,
                placeholder = stringResource(R.string.c3_backup_pw_placeholder),
                visible = showPasswords,
                onToggleVisible = { showPasswords = !showPasswords },
                imeAction = ImeAction.Next,
                onImeAction = { focus.moveFocus(FocusDirection.Down) }
            )
            Text(
                stringResource(R.string.l2_backup_pw2),
                style = AppTheme.type.captionSemi,
                color = c.muted,
                modifier = Modifier.padding(top = 14.dp, bottom = 6.dp)
            )
            PasswordField(
                value = state.repeatPassword,
                onChange = on.onRepeatChange,
                placeholder = stringResource(R.string.c3_backup_pw2_placeholder),
                visible = showPasswords,
                onToggleVisible = { showPasswords = !showPasswords },
                imeAction = ImeAction.Done,
                onImeAction = {
                    focus.clearFocus()
                    if (state.canSave && !state.saving) on.onSave()
                }
            )
            HintLine(state.hint)
            Text(
                stringResource(R.string.l2_backup_restore),
                style = AppTheme.type.micro,
                color = c.muted,
                modifier = Modifier.padding(top = 14.dp)
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 18.dp),
            contentAlignment = Alignment.Center
        ) {
            val savingText = stringResource(R.string.c3_backup_saving)
            PrimaryButton(
                text = if (state.saving) "" else stringResource(R.string.l2_backup_save),
                onClick = on.onSave,
                enabled = state.canSave && !state.saving,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { if (state.saving) contentDescription = savingText }
            )
            if (state.saving) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), color = c.onAccent, strokeWidth = 2.dp)
                    Text(savingText, style = AppTheme.type.button, color = c.onAccent)
                }
            }
        }
    }
}

@Composable
private fun PasswordField(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    visible: Boolean,
    onToggleVisible: () -> Unit,
    imeAction: ImeAction,
    onImeAction: () -> Unit
) {
    val c = AppTheme.colors
    val toggleText = stringResource(if (visible) R.string.c3_password_hide else R.string.c3_password_show)
    val toggleDesc = stringResource(if (visible) R.string.c3_password_hide_desc else R.string.c3_password_show_desc)
    NoPersonalizedLearning {
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = imeAction),
            keyboardActions = KeyboardActions(onNext = { onImeAction() }, onDone = { onImeAction() }),
            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
            textStyle = AppTheme.type.body.copy(color = c.text),
            cursorBrush = SolidColor(c.accent),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 50.dp)
                .background(c.surface, RoundedCornerShape(14.dp))
                .border(1.dp, c.line2, RoundedCornerShape(14.dp)),
            decorationBox = { inner ->
                Row(Modifier.fillMaxWidth().padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f).padding(vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) {
                            Text(placeholder, style = AppTheme.type.body, color = c.muted)
                        }
                        inner()
                    }
                    Box(
                        Modifier
                            .heightIn(min = 48.dp)
                            .widthIn(min = 64.dp)
                            .clickable(role = Role.Button, onClick = onToggleVisible)
                            .semantics { contentDescription = toggleDesc }
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(toggleText, style = AppTheme.type.smallSemi, color = c.accent)
                    }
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
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 20.dp)
    )
}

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

@Preview(name = "Backup saving, light", showBackground = true, heightDp = 680)
@Composable
private fun BackupSavingLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        BackupScreen(BackupUiState("correct horse", "correct horse", saving = true), BackupActions())
    }
}

@Preview(name = "Backup saving, dark", showBackground = true, heightDp = 680)
@Composable
private fun BackupSavingDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        BackupScreen(BackupUiState("correct horse", "correct horse", saving = true), BackupActions())
    }
}

@Preview(name = "Backup matching, dark", showBackground = true, heightDp = 680)
@Composable
private fun BackupMatchingDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        BackupScreen(BackupUiState("correct horse battery", "correct horse battery"), BackupActions())
    }
}
