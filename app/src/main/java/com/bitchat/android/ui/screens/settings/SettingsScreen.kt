package com.bitchat.android.ui.screens.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.AppIcon
import com.bitchat.android.ui.kit.AppSwitch
import com.bitchat.android.ui.kit.BackButton
import com.bitchat.android.ui.kit.SegmentedControl
import com.bitchat.android.ui.kit.icons.AppIcons

/** Appearance: index 0 = System, 1 = Dark, 2 = Light. The three switches are the only settings in the design. */
data class SettingsUiState(
    val themeIndex: Int = 0,
    val loadPictures: Boolean = false,
    val useTor: Boolean = false,
    val helpNearby: Boolean = false
)

data class SettingsActions(
    val onBack: () -> Unit = {},
    val onThemeChange: (Int) -> Unit = {},
    val onLoadPicturesChange: (Boolean) -> Unit = {},
    val onUseTorChange: (Boolean) -> Unit = {},
    val onHelpNearbyChange: (Boolean) -> Unit = {},
    val onEditProfile: () -> Unit = {},
    val onBackUp: () -> Unit = {},
    val onRecoveryWords: () -> Unit = {},
    val onRemoveAccount: () -> Unit = {}
)

@Composable
fun SettingsScreen(state: SettingsUiState, on: SettingsActions, modifier: Modifier = Modifier) {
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
            Text(stringResource(R.string.l2_settings_title), style = AppTheme.type.title3, color = c.text)
        }
        HorizontalDivider(thickness = 1.dp, color = c.line)
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp)
        ) {
            SectionHeader(stringResource(R.string.l2_settings_appearance), top = 18.dp)
            SegmentedControl(
                options = listOf(
                    stringResource(R.string.l2_theme_system),
                    stringResource(R.string.l2_theme_dark),
                    stringResource(R.string.l2_theme_light)
                ),
                selectedIndex = state.themeIndex,
                onSelect = on.onThemeChange,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
            )
            SectionHeader(stringResource(R.string.l2_settings_general), top = 22.dp)
            SwitchRow(
                title = stringResource(R.string.l2_pics_title),
                sub = stringResource(R.string.l2_pics_sub),
                checked = state.loadPictures,
                onChange = on.onLoadPicturesChange
            )
            SwitchRow(
                title = stringResource(R.string.l2_tor_title),
                sub = stringResource(R.string.l2_tor_sub),
                checked = state.useTor,
                onChange = on.onUseTorChange
            )
            SectionHeader(stringResource(R.string.l2_settings_account), top = 22.dp)
            LinkRow(stringResource(R.string.l2_edit_profile), on.onEditProfile)
            LinkRow(stringResource(R.string.l2_back_up_account), on.onBackUp)
            LinkRow(stringResource(R.string.l2_recovery_words), on.onRecoveryWords)
            DangerRow(stringResource(R.string.l2_remove_account), on.onRemoveAccount)
        }
    }
}

@Composable
private fun SectionHeader(text: String, top: androidx.compose.ui.unit.Dp) {
    val c = AppTheme.colors
    Text(
        text,
        style = AppTheme.type.captionSemi,
        color = c.muted,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = top, bottom = 8.dp)
    )
}

@Composable
private fun SwitchRow(title: String, sub: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = AppTheme.type.bodyMedium, color = c.text)
            if (!sub.isNullOrBlank()) {
                Text(sub, style = AppTheme.type.caption, color = c.muted, modifier = Modifier.padding(top = 2.dp))
            }
        }
        AppSwitch(checked = checked, onCheckedChange = null, label = title)
    }
}

@Composable
private fun LinkRow(label: String, onClick: () -> Unit) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = AppTheme.type.bodyMedium, color = c.text)
        AppIcon(AppIcons.ChevronRight, tint = c.muted, size = 18.dp)
    }
}

@Composable
private fun DangerRow(label: String, onClick: () -> Unit) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = AppTheme.type.bodyMedium, color = c.danger)
    }
}

// ----- Previews -----

private val settingsDefault = SettingsUiState(themeIndex = 0, loadPictures = true, useTor = false, helpNearby = true)

@Preview(name = "Settings, light", showBackground = true, heightDp = 760)
@Composable
private fun SettingsLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { SettingsScreen(settingsDefault, SettingsActions()) }
}

@Preview(name = "Settings, dark", showBackground = true, heightDp = 760)
@Composable
private fun SettingsDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { SettingsScreen(settingsDefault, SettingsActions()) }
}

@Preview(name = "Settings Tor on, light", showBackground = true, heightDp = 760)
@Composable
private fun SettingsTorLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        SettingsScreen(settingsDefault.copy(themeIndex = 2, useTor = true), SettingsActions())
    }
}

@Preview(name = "Settings Tor on, dark", showBackground = true, heightDp = 760)
@Composable
private fun SettingsTorDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        SettingsScreen(settingsDefault.copy(themeIndex = 1, useTor = true), SettingsActions())
    }
}
