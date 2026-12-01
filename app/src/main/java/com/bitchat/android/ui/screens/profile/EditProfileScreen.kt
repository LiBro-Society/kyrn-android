package com.bitchat.android.ui.screens.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.AppIcon
import com.bitchat.android.ui.kit.BackButton
import com.bitchat.android.ui.kit.KaspaCoinIcon
import com.bitchat.android.ui.kit.SecondaryButton
import com.bitchat.android.ui.kit.icons.AppIcons
import com.bitchat.android.ui.screens.post.AuthorAvatar

/** Where a save is: nothing sent, sending, or the last try failed. */
enum class SaveState { Idle, Saving, Failed }

/**
 * Edit your profile. [name] and [about] are the field values from the state. [walletAddress] is the
 * short form of your in-app wallet address, or null when there is none yet (then a button offers to use it).
 */
data class EditProfileUiState(
    val avatarPubkey: String,
    val avatarName: String?,
    val avatarUrl: String? = null,
    val bannerUrl: String? = null,
    val name: String = "",
    val about: String = "",
    val walletAddress: String? = null,
    val mismatchedProfileAddress: String? = null,
    val showWalletRow: Boolean = true,
    val updatingWalletAddress: Boolean = false,
    val loading: Boolean = false,
    val save: SaveState = SaveState.Idle
)

data class EditProfileActions(
    val onCancel: () -> Unit = {},
    val onSave: () -> Unit = {},
    val onChangePhoto: () -> Unit = {},
    val onNameChange: (String) -> Unit = {},
    val onAboutChange: (String) -> Unit = {},
    val onUseWalletAddress: () -> Unit = {}
)

@Composable
fun EditProfileScreen(state: EditProfileUiState, on: EditProfileActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val saving = state.save == SaveState.Saving
    val saveDisabled = saving || state.loading
    Column(modifier.fillMaxSize().background(c.bg)) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(start = 8.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BackButton(contentDescription = stringResource(R.string.l1_cancel), onClick = on.onCancel)
                Text(
                    text = stringResource(R.string.l1_edit_profile),
                    style = AppTheme.type.title3,
                    color = c.text,
                    modifier = Modifier.padding(start = 6.dp)
                )
            }
            Box(
                Modifier
                    .height(48.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .clickable(enabled = !saveDisabled, role = Role.Button, onClick = on.onSave),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier
                        .height(36.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(if (saveDisabled) c.surface2 else c.text)
                        .padding(horizontal = 18.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(if (saving) R.string.l1_saving else R.string.l1_save),
                        style = AppTheme.type.smallBold,
                        color = if (saveDisabled) c.muted else c.bg
                    )
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = c.line)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            ProfileBanner(pubkey = state.avatarPubkey, bannerUrl = state.bannerUrl)
            PhotoButton(state = state, onChangePhoto = on.onChangePhoto)
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
                FieldLabel(stringResource(R.string.l1_field_name), top = 22.dp)
                SingleLineField(text = state.name, onChange = on.onNameChange)
                FieldLabel(stringResource(R.string.l1_field_about), top = 14.dp)
                AboutField(text = state.about, onChange = on.onAboutChange)
                if (state.showWalletRow) {
                    WalletRow(
                        walletAddress = state.walletAddress,
                        mismatchedProfileAddress = state.mismatchedProfileAddress,
                        updating = state.updatingWalletAddress,
                        buttonEnabled = !state.updatingWalletAddress && !saving,
                        onUse = on.onUseWalletAddress
                    )
                }
                if (state.save == SaveState.Failed) {
                    Text(
                        text = stringResource(R.string.l1_save_failed),
                        style = AppTheme.type.small,
                        color = c.danger,
                        modifier = Modifier.padding(bottom = 16.dp)
                    )
                }
            }
        }
    }
}

/** The 76 dp avatar overlapping the banner, with an edit badge. The whole avatar is the button. */
@Composable
private fun PhotoButton(state: EditProfileUiState, onChangePhoto: () -> Unit) {
    val c = AppTheme.colors
    val label = stringResource(R.string.l1_change_photo)
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = 20.dp)
            .height(46.dp),
        contentAlignment = Alignment.BottomStart
    ) {
        Box(
            Modifier
                .requiredSize(76.dp)
                .semantics { contentDescription = label }
                .clickable(role = Role.Button, onClick = onChangePhoto)
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .background(c.bg, CircleShape)
                    .padding(4.dp)
                    .clip(CircleShape)
            ) {
                AuthorAvatar(
                    pubkey = state.avatarPubkey,
                    name = state.avatarName,
                    pictureUrl = state.avatarUrl,
                    size = 68.dp
                )
            }
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(c.text, CircleShape)
                    .border(2.dp, c.bg, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                AppIcon(AppIcons.Edit, tint = c.bg, size = 14.dp)
            }
        }
    }
}

@Composable
private fun FieldLabel(text: String, top: androidx.compose.ui.unit.Dp = 18.dp) {
    Text(
        text = text,
        style = AppTheme.type.caption.copy(fontWeight = FontWeight.SemiBold),
        color = AppTheme.colors.muted,
        modifier = Modifier.padding(top = top, bottom = 6.dp)
    )
}

@Composable
private fun SingleLineField(text: String, onChange: (String) -> Unit) {
    val c = AppTheme.colors
    BasicTextField(
        value = text,
        onValueChange = onChange,
        singleLine = true,
        textStyle = AppTheme.type.body.copy(color = c.text),
        cursorBrush = SolidColor(c.accent),
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(14.dp))
            .border(1.dp, c.line2, RoundedCornerShape(14.dp))
            .background(c.surface)
            .padding(horizontal = 14.dp),
        decorationBox = { inner ->
            Box(contentAlignment = Alignment.CenterStart) { inner() }
        }
    )
}

@Composable
private fun AboutField(text: String, onChange: (String) -> Unit) {
    val c = AppTheme.colors
    BasicTextField(
        value = text,
        onValueChange = onChange,
        textStyle = AppTheme.type.body.copy(color = c.text),
        cursorBrush = SolidColor(c.accent),
        modifier = Modifier
            .fillMaxWidth()
            .height(90.dp)
            .clip(RoundedCornerShape(14.dp))
            .border(1.dp, c.line2, RoundedCornerShape(14.dp))
            .background(c.surface)
            .padding(horizontal = 14.dp, vertical = 12.dp)
    )
}

/**
 * "Tips go to your in-app wallet" (read-only), with the address under it when there is one.
 * With no address, the button below offers to use the in-app wallet address.
 */
@Composable
private fun WalletRow(
    walletAddress: String?,
    mismatchedProfileAddress: String?,
    updating: Boolean,
    buttonEnabled: Boolean,
    onUse: () -> Unit
) {
    val c = AppTheme.colors
    val isMismatch = walletAddress == null && mismatchedProfileAddress != null
    val borderColor = if (isMismatch) c.warn else c.line
    val titleRes = when {
        walletAddress != null -> R.string.l1_tips_in_wallet
        isMismatch -> R.string.p5_edit_profile_different_wallet
        else -> R.string.p5_edit_profile_no_wallet
    }
    val subtitle = walletAddress ?: mismatchedProfileAddress
    Column(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 24.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .border(1.dp, borderColor, RoundedCornerShape(14.dp))
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            KaspaCoinIcon(size = 22.dp)
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(titleRes),
                    style = AppTheme.type.body,
                    color = c.text
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = AppTheme.type.micro,
                        color = if (isMismatch) c.warn else c.muted,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
            if (walletAddress != null) {
                AppIcon(AppIcons.Check, tint = c.accent, size = 18.dp)
            }
        }
        if (walletAddress == null) {
            SecondaryButton(
                text = stringResource(if (updating) R.string.p5_wallet_switching else R.string.l1_use_wallet_address),
                onClick = onUse,
                enabled = buttonEnabled,
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
            )
        }
    }
}

// ---------- previews (fake data only) ----------

private const val PREVIEW_KEY = "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"

private val previewState = EditProfileUiState(
    avatarPubkey = PREVIEW_KEY,
    avatarName = "Maya Okafor",
    name = "Maya Okafor",
    about = "Water, power and the farmers market.",
    walletAddress = "kaspa:qrx7w3…9fd2m4"
)

@Composable
private fun PreviewFrame(dark: Boolean, content: @Composable () -> Unit) {
    ShellThemeFor(dark = dark, applyToWindow = false) { content() }
}

@Preview(name = "Edit profile · dark", heightDp = 844, widthDp = 390)
@Composable
private fun EditProfileDark() = PreviewFrame(true) { EditProfileScreen(previewState, EditProfileActions()) }

@Preview(name = "Edit profile · light, no wallet address", heightDp = 844, widthDp = 390)
@Composable
private fun EditProfileNoAddressLight() = PreviewFrame(false) {
    EditProfileScreen(previewState.copy(walletAddress = null), EditProfileActions())
}

@Preview(name = "Edit profile · saving · dark", heightDp = 844, widthDp = 390)
@Composable
private fun EditProfileSavingDark() = PreviewFrame(true) {
    EditProfileScreen(previewState.copy(save = SaveState.Saving), EditProfileActions())
}

@Preview(name = "Edit profile · save failed · light", heightDp = 844, widthDp = 390)
@Composable
private fun EditProfileFailedLight() = PreviewFrame(false) {
    EditProfileScreen(previewState.copy(save = SaveState.Failed), EditProfileActions())
}
