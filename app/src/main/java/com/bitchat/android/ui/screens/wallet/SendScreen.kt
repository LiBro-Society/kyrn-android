package com.bitchat.android.ui.screens.wallet

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bitchat.android.R
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.Avatar
import com.bitchat.android.ui.kit.BackButton
import com.bitchat.android.ui.kit.IconButton48
import com.bitchat.android.ui.kit.KaspaCoinIcon
import com.bitchat.android.ui.kit.KaspaInlineText
import com.bitchat.android.ui.kit.PrimaryButton
import com.bitchat.android.ui.kit.icons.AppIcons
import com.bitchat.android.ui.screens.common.RemoteImage

/** A recent person to pick from. */
data class SendRecent(val pubkey: String, val name: String, val shortName: String, val avatarUrl: String? = null)

/** The four amount shortcuts. Max is worked out by the wiring, which knows the balance. */
enum class AmountPreset { ONE, FIVE, TEN, MAX }

/**
 * Display state for Send. [amountText] and [toText] are what the user typed.
 * [insufficient] shows the "Not enough" line. [reviewEnabled] turns Review on.
 */
data class SendUiState(
    val toText: String = "",
    val recents: List<SendRecent> = emptyList(),
    val amountText: String = "",
    val fee: String = "",
    val balance: String = "",
    val insufficient: Boolean = false,
    val reviewEnabled: Boolean = false,
    val warningText: String? = null,
    val foldedChangeNotice: String? = null,
    val highNetworkFee: Boolean = false
)

data class SendActions(
    val onToChange: (String) -> Unit = {},
    val onScan: () -> Unit = {},
    val onPickRecent: (String) -> Unit = {},
    val onAmountChange: (String) -> Unit = {},
    val onPreset: (AmountPreset) -> Unit = {},
    val onReview: () -> Unit = {},
    val onBack: () -> Unit = {}
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SendScreen(state: SendUiState, on: SendActions, modifier: Modifier = Modifier) {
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
            KaspaInlineText(stringResource(R.string.l2_send_title), style = AppTheme.type.title3, color = c.text)
        }
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 18.dp)
        ) {
            Text(stringResource(R.string.l2_send_to), style = AppTheme.type.captionSemi, color = c.muted)
            Row(
                Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val fieldShape = RoundedCornerShape(14.dp)
                BasicTextField(
                    value = state.toText,
                    onValueChange = on.onToChange,
                    singleLine = true,
                    textStyle = AppTheme.type.body.copy(color = c.text),
                    cursorBrush = SolidColor(c.accent),
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .clip(fieldShape)
                        .background(c.surface, fieldShape)
                        .border(1.dp, c.line2, fieldShape),
                    decorationBox = { inner ->
                        Box(Modifier.fillMaxSize().padding(horizontal = 14.dp), contentAlignment = Alignment.CenterStart) {
                            if (state.toText.isEmpty()) {
                                Text(
                                    stringResource(R.string.l2_send_to_hint),
                                    style = AppTheme.type.body,
                                    color = c.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            inner()
                        }
                    }
                )
                IconButton48(
                    icon = AppIcons.Scan,
                    contentDescription = stringResource(R.string.l2_send_scan),
                    onClick = on.onScan,
                    iconSize = 22.dp
                )
            }
            FlowRow(
                Modifier.fillMaxWidth().padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                state.recents.forEach { r ->
                    val recentShape = RoundedCornerShape(18.dp)
                    Row(
                        Modifier
                            .height(36.dp)
                            .clip(recentShape)
                            .border(1.dp, c.line2, recentShape)
                            .clickable(role = Role.Button) { on.onPickRecent(r.pubkey) }
                            .padding(start = 4.dp, end = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Avatar(
                            pubkey = r.pubkey,
                            name = r.name,
                            size = 28.dp,
                            picture = pictureFor(r.avatarUrl)
                        )
                        Text(
                            r.shortName,
                            style = AppTheme.type.caption,
                            color = c.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            Text(
                stringResource(R.string.l2_send_amount),
                style = AppTheme.type.captionSemi,
                color = c.muted,
                modifier = Modifier.padding(top = 26.dp)
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                BasicTextField(
                    value = state.amountText,
                    onValueChange = on.onAmountChange,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    textStyle = AppTheme.type.display.copy(fontSize = 40.sp, color = c.text),
                    cursorBrush = SolidColor(c.accent),
                    modifier = Modifier.weight(1f).padding(bottom = 4.dp),
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (state.amountText.isEmpty()) {
                                Text("0", style = AppTheme.type.display.copy(fontSize = 40.sp), color = c.muted)
                            }
                            inner()
                        }
                    }
                )
                KaspaCoinIcon(size = 24.dp, modifier = Modifier.padding(bottom = 8.dp))
            }
            Box(Modifier.fillMaxWidth().height(2.dp).background(c.accent))
            Row(
                Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PresetChip("1", AmountPreset.ONE, on)
                PresetChip("5", AmountPreset.FIVE, on)
                PresetChip("10", AmountPreset.TEN, on)
                PresetChip(stringResource(R.string.l2_send_chip_max), AmountPreset.MAX, on)
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 18.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                KaspaInlineText(stringResource(R.string.l2_send_fee_line, state.fee), style = AppTheme.type.caption, color = c.muted)
                KaspaInlineText(stringResource(R.string.l2_send_balance, state.balance), style = AppTheme.type.caption, color = c.muted)
            }
            if (state.insufficient) {
                KaspaInlineText(
                    stringResource(R.string.l2_send_short),
                    style = AppTheme.type.caption,
                    color = c.danger,
                    modifier = Modifier.padding(top = 10.dp)
                )
            }
            state.warningText?.let { warn ->
                Text(
                    warn,
                    style = AppTheme.type.caption,
                    color = c.danger,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
            state.foldedChangeNotice?.let { notice ->
                Text(
                    notice,
                    style = AppTheme.type.caption,
                    color = c.warn,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
            if (state.highNetworkFee) {
                Text(
                    stringResource(R.string.p5_wallet_high_fee),
                    style = AppTheme.type.captionSemi,
                    color = c.danger,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
        PrimaryButton(
            text = stringResource(R.string.l2_send_review),
            onClick = on.onReview,
            enabled = state.reviewEnabled,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 18.dp)
        )
    }
}

/** Picture slot for an avatar: the remote image when there is a URL, initials otherwise. */
private fun pictureFor(url: String?): (@Composable () -> Unit)? {
    if (url == null) return null
    return { RemoteImage(url, null, Modifier.fillMaxSize()) }
}

@Composable
private fun PresetChip(label: String, preset: AmountPreset, on: SendActions) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(18.dp)
    Box(
        Modifier
            .height(36.dp)
            .clip(shape)
            .border(1.dp, c.line2, shape)
            .clickable(role = Role.Button) { on.onPreset(preset) }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, style = AppTheme.type.smallSemi, color = c.text)
    }
}

// ----- Previews -----

private val recents = listOf(
    SendRecent("a".repeat(64), "Ana Lee", "Ana"),
    SendRecent("b".repeat(64), "Ben Okoro", "Ben"),
    SendRecent("c".repeat(64), "Cam Diaz", "Cam")
)

@Preview(name = "Send empty, light", showBackground = true, heightDp = 640)
@Composable
private fun SendEmptyLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        SendScreen(SendUiState(recents = recents, fee = "0.002 \$KAS", balance = "42.50"), SendActions())
    }
}

@Preview(name = "Send empty, dark", showBackground = true, heightDp = 640)
@Composable
private fun SendEmptyDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        SendScreen(SendUiState(recents = recents, fee = "0.002 \$KAS", balance = "42.50"), SendActions())
    }
}

@Preview(name = "Send filled, light", showBackground = true, heightDp = 640)
@Composable
private fun SendFilledLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        SendScreen(
            SendUiState(toText = "Ana Lee", recents = recents, amountText = "5", fee = "0.002 \$KAS", balance = "42.50", reviewEnabled = true),
            SendActions()
        )
    }
}

@Preview(name = "Send not enough, dark", showBackground = true, heightDp = 640)
@Composable
private fun SendShortDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        SendScreen(
            SendUiState(toText = "Ana Lee", recents = recents, amountText = "50", fee = "0.002 \$KAS", balance = "42.50", insufficient = true),
            SendActions()
        )
    }
}
