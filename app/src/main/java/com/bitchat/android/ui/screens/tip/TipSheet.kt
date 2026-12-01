package com.bitchat.android.ui.screens.tip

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.Avatar
import com.bitchat.android.ui.kit.KaspaInlineText
import com.bitchat.android.ui.kit.PrimaryButton
import com.bitchat.android.ui.kit.appendKaspaInline
import com.bitchat.android.ui.kit.kaspaInlineContent
import com.bitchat.android.ui.screens.common.RemoteImage
import com.bitchat.android.ui.screens.wallet.OfflineNote

/** Tip sheet opened from a post or profile ("Tip Name") or from a chat ("Send to Name"). */
enum class TipKind { TIP, SEND_IN_CHAT }

/**
 * Display state for the tip sheet. All amounts are preformatted strings from the wiring.
 * [selectedAmount] is the chip picked, for example "1", "5", "10", "50" or the one-tap amount such as "0.5".
 * [fee] is the network fee, [smallestTip] the minimum tip, [balance] the wallet balance.
 * [enough] false shows the "Not enough $KAS" state instead of the button.
 * [firstTipNote] shows the one-tap explanation on the first tip.
 */
data class TipUiState(
    val kind: TipKind = TipKind.TIP,
    val name: String,
    val pubkey: String,
    val avatarUrl: String? = null,
    val address: String,
    val selectedAmount: String = "1",
    val fee: String = "",
    val balance: String = "",
    val smallestTip: String = "",
    val enough: Boolean = true,
    val firstTipNote: Boolean = false,
    val offline: OfflineNote = OfflineNote.NONE,
    val highNetworkFee: Boolean = false,
    val highFeeConfirmed: Boolean = false,
    val foldedChangeNotice: String? = null,
    val priorPaymentWarning: String? = null,
    val warningText: String? = null,
    val sending: Boolean = false,
    val canConfirm: Boolean = true
) {
    companion object {
        /** The four amount chips, as the wiring passes them back. */
        val CHIPS = listOf("1", "5", "10", "50")
    }
}

data class TipActions(
    val onPickAmount: (String) -> Unit = {},
    val onConfirm: () -> Unit = {},
    val onAddKas: () -> Unit = {},
    val onUseWalletApp: () -> Unit = {}
)

@Composable
fun TipSheet(state: TipUiState, on: TipActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Column(modifier = modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(
                pubkey = state.pubkey,
                name = state.name,
                size = 46.dp,
                picture = pictureFor(state.avatarUrl)
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    if (state.kind == TipKind.SEND_IN_CHAT) stringResource(R.string.l2_tip_send_to_title, state.name)
                    else stringResource(R.string.l2_tip_title, state.name),
                    style = AppTheme.type.title3,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    state.address,
                    style = AppTheme.type.caption,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TipUiState.CHIPS.forEach { amount ->
                AmountChip(
                    amount = amount,
                    selected = amount == state.selectedAmount,
                    on = on,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        LineRow(stringResource(R.string.l2_tip_fee), state.fee)
        LineRow(stringResource(R.string.l2_tip_balance), stringResource(R.string.l2_amount_kas, state.balance))
        if (state.enough) {
            state.priorPaymentWarning?.let { prior ->
                Text(
                    prior,
                    style = AppTheme.type.captionSemi,
                    color = c.warn,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
            }
            state.foldedChangeNotice?.let { notice ->
                Text(
                    notice,
                    style = AppTheme.type.caption,
                    color = c.warn,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
            }
            if (state.highNetworkFee) {
                Text(
                    stringResource(R.string.p5_tip_high_fee_note),
                    style = AppTheme.type.captionSemi,
                    color = c.danger,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
            }
            state.warningText?.let { warn ->
                Text(
                    warn,
                    style = AppTheme.type.caption,
                    color = c.danger,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
            }
            val ctaText = when {
                state.highNetworkFee && !state.highFeeConfirmed -> stringResource(R.string.p5_wallet_high_fee)
                state.kind == TipKind.SEND_IN_CHAT -> stringResource(R.string.l2_tip_send_cta, state.selectedAmount)
                else -> stringResource(R.string.l2_tip_cta, state.selectedAmount)
            }
            if (state.sending) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp)
                        .height(50.dp)
                        .clip(RoundedCornerShape(25.dp))
                        .background(c.surface2, RoundedCornerShape(25.dp)),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    CircularProgressIndicator(
                        color = c.accent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        stringResource(R.string.p5_tip_sending),
                        style = AppTheme.type.button,
                        color = c.muted
                    )
                }
            } else {
                PrimaryButton(
                    text = ctaText,
                    onClick = on.onConfirm,
                    enabled = state.canConfirm,
                    modifier = Modifier.fillMaxWidth().padding(top = 16.dp)
                )
            }
            if (state.firstTipNote) {
                Text(
                    firstTipText(state.selectedAmount),
                    inlineContent = kaspaInlineContent(AppTheme.type.caption.fontSize),
                    style = AppTheme.type.caption,
                    color = c.muted,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
                )
            }
            val offlineText = when (state.offline) {
                OfflineNote.NONE -> null
                OfflineNote.SIGNED_ONLINE -> stringResource(R.string.l2_offline_signed_online)
                OfflineNote.HANDED_NEARBY -> stringResource(R.string.l2_offline_handed_nearby)
            }
            if (offlineText != null) {
                Text(
                    offlineText,
                    style = AppTheme.type.caption,
                    color = c.warn,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
                )
            }
        } else {
            NotEnoughBlock(state.selectedAmount, on)
        }
        KaspaInlineText(
            stringResource(R.string.l2_tip_smallest, state.smallestTip),
            style = AppTheme.type.micro,
            color = c.muted,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
        )
    }
}

/** Picture slot for an avatar: the remote image when there is a URL, initials otherwise. */
private fun pictureFor(url: String?): (@Composable () -> Unit)? {
    if (url == null) return null
    return { RemoteImage(url, null, Modifier.fillMaxSize()) }
}

/** The one-tap explanation. The word "Tip" is bold, as in the design. */
@Composable
private fun firstTipText(amount: String): AnnotatedString {
    val c = AppTheme.colors
    return buildAnnotatedString {
        append(stringResource(R.string.l2_tip_first_before))
        withStyle(SpanStyle(color = c.text, fontWeight = FontWeight.Bold)) {
            append(stringResource(R.string.l2_tip_word))
        }
        appendKaspaInline(stringResource(R.string.l2_tip_first_after, amount))
    }
}

@Composable
private fun AmountChip(amount: String, selected: Boolean, on: TipActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier
            .height(52.dp)
            .clip(shape)
            .background(if (selected) c.accentSoft else Color.Transparent, shape)
            .border(2.dp, if (selected) c.accent else c.line2, shape)
            .clickable(role = Role.Button) { on.onPickAmount(amount) },
        contentAlignment = Alignment.Center
    ) {
        Text(amount, style = AppTheme.type.name, color = c.text)
    }
}

@Composable
private fun LineRow(label: String, value: String) {
    val c = AppTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        KaspaInlineText(label, style = AppTheme.type.caption, color = c.muted)
        KaspaInlineText(value, style = AppTheme.type.caption, color = c.muted)
    }
}

@Composable
private fun NotEnoughBlock(amount: String, on: TipActions) {
    val c = AppTheme.colors
    Column(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        KaspaInlineText(
            stringResource(R.string.l2_tip_short, amount),
            style = AppTheme.type.small,
            color = c.danger,
            modifier = Modifier
                .fillMaxWidth()
                .background(c.bg, RoundedCornerShape(14.dp))
                .border(1.dp, c.line2, RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp)
        )
        Row(
            Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FilledPill(stringResource(R.string.l2_tip_add), on.onAddKas, Modifier.weight(1f))
            OutlinePill(stringResource(R.string.l2_tip_wallet_app), on.onUseWalletApp, Modifier.weight(1f))
        }
    }
}

@Composable
private fun FilledPill(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(25.dp)
    Box(
        modifier
            .height(50.dp)
            .clip(shape)
            .background(c.accent, shape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        KaspaInlineText(label, style = AppTheme.type.bodySemi, color = c.onAccent)
    }
}

@Composable
private fun OutlinePill(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(25.dp)
    Box(
        modifier
            .height(50.dp)
            .clip(shape)
            .border(1.dp, c.line2, shape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(label, style = AppTheme.type.bodySemi, color = c.text)
    }
}

// ----- Previews -----

private val tipNormal = TipUiState(
    kind = TipKind.TIP,
    name = "Ana Lee",
    pubkey = "a".repeat(64),
    address = "kaspa:qrx7w3n0ze5k8h2v6l4c9tq3pd0mxa7y2cg9fd2m4",
    selectedAmount = "5",
    fee = "0.002 \$KAS",
    balance = "42.50",
    smallestTip = "0.2"
)

@Preview(name = "Tip normal, light", showBackground = true, heightDp = 520)
@Composable
private fun TipNormalLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { TipSheet(tipNormal, TipActions()) }
}

@Preview(name = "Tip normal, dark", showBackground = true, heightDp = 520)
@Composable
private fun TipNormalDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { TipSheet(tipNormal, TipActions()) }
}

@Preview(name = "Tip first time, light", showBackground = true, heightDp = 600)
@Composable
private fun TipFirstLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        TipSheet(tipNormal.copy(selectedAmount = "1", firstTipNote = true), TipActions())
    }
}

@Preview(name = "Tip first time, dark", showBackground = true, heightDp = 600)
@Composable
private fun TipFirstDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        TipSheet(tipNormal.copy(selectedAmount = "1", firstTipNote = true), TipActions())
    }
}

@Preview(name = "Tip one-tap amount 0.5, light", showBackground = true, heightDp = 520)
@Composable
private fun TipOneTapLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        TipSheet(tipNormal.copy(selectedAmount = "0.5"), TipActions())
    }
}

@Preview(name = "Tip not enough, light", showBackground = true, heightDp = 520)
@Composable
private fun TipShortLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        TipSheet(tipNormal.copy(selectedAmount = "50", balance = "3.00", enough = false), TipActions())
    }
}

@Preview(name = "Tip not enough, dark", showBackground = true, heightDp = 520)
@Composable
private fun TipShortDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        TipSheet(tipNormal.copy(selectedAmount = "50", balance = "3.00", enough = false), TipActions())
    }
}

@Preview(name = "Send in chat offline, dark", showBackground = true, heightDp = 560)
@Composable
private fun TipChatOfflineDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        TipSheet(
            tipNormal.copy(kind = TipKind.SEND_IN_CHAT, offline = OfflineNote.SIGNED_ONLINE),
            TipActions()
        )
    }
}
