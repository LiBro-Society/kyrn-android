package app.kyrn.ui.screens.wallet

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.KaspaInlineText
import app.kyrn.ui.kit.PrimaryButton

enum class OfflineNote {
    NONE,
    SIGNED_ONLINE,
    HANDED_NEARBY,
    BLUETOOTH_OFF,
    LOCATION_OFF,
    NEEDS_PERMISSION,
    NEARBY_OFF,
    NOT_SUPPORTED
}

data class ReviewUiState(
    val amount: String,
    val toName: String,
    val address: String,
    val fee: String,
    val total: String,
    val offline: OfflineNote = OfflineNote.NONE,
    val foldedChangeNotice: String? = null,
    val highNetworkFee: Boolean = false,
    val sending: Boolean = false
)

data class ReviewActions(
    val onConfirm: () -> Unit = {},
    val onFixRadio: () -> Unit = {}
)

@Composable
fun ReviewSheet(state: ReviewUiState, on: ReviewActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            stringResource(R.string.l2_review_sending),
            style = AppTheme.type.caption,
            color = c.muted,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
        KaspaInlineText(
            stringResource(R.string.l2_amount_kas, state.amount),
            style = AppTheme.type.headline,
            color = c.text,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp)
        )
        Column(
            Modifier
                .fillMaxWidth()
                .padding(top = 16.dp)
                .border(1.dp, c.line, RoundedCornerShape(14.dp))
        ) {
            ReviewRow(stringResource(R.string.l2_review_to), state.toName, bold = true, divider = true)
            ReviewRow(stringResource(R.string.l2_review_address), state.address, bold = false, divider = true, singleLine = false)
            ReviewRow(stringResource(R.string.l2_send_fee), state.fee, bold = false, divider = true)
            ReviewRow(stringResource(R.string.l2_review_total), stringResource(R.string.l2_amount_kas, state.total), bold = true, divider = false)
        }
        val offlineText = when (state.offline) {
            OfflineNote.BLUETOOTH_OFF -> stringResource(R.string.l2_offline_bluetooth_off)
            OfflineNote.LOCATION_OFF -> stringResource(R.string.l2_offline_location_off)
            OfflineNote.NEEDS_PERMISSION -> stringResource(R.string.l2_offline_needs_permission)
            OfflineNote.NEARBY_OFF -> stringResource(R.string.l2_offline_nearby_off)
            OfflineNote.NOT_SUPPORTED -> stringResource(R.string.l2_offline_not_supported)
            else -> null
        }
        val offlineActionRes = when (state.offline) {
            OfflineNote.BLUETOOTH_OFF, OfflineNote.NEARBY_OFF -> R.string.c3_offline_turn_on_action
            OfflineNote.LOCATION_OFF -> R.string.c3_offline_open_settings_action
            OfflineNote.NEEDS_PERMISSION -> R.string.c3_offline_allow_action
            else -> null
        }
        if (offlineText != null) {
            val shape = RoundedCornerShape(12.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
                    .heightIn(min = if (offlineActionRes != null) 48.dp else 0.dp)
                    .clip(shape)
                    .background(c.surface, shape)
                    .border(1.dp, c.line, shape)
                    .then(
                        if (offlineActionRes != null) {
                            Modifier.clickable(role = Role.Button, onClick = on.onFixRadio)
                        } else {
                            Modifier
                        }
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                KaspaInlineText(
                    offlineText,
                    style = AppTheme.type.caption,
                    color = c.warn,
                    modifier = Modifier.weight(1f)
                )
                if (offlineActionRes != null) {
                    Text(
                        stringResource(offlineActionRes),
                        style = AppTheme.type.captionSemi,
                        color = c.accent,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
        state.foldedChangeNotice?.let { notice ->
            Text(
                notice,
                style = AppTheme.type.caption,
                color = c.warn,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
            )
        }
        if (state.highNetworkFee) {
            Text(
                stringResource(R.string.p5_wallet_high_fee_confirm),
                style = AppTheme.type.captionSemi,
                color = c.danger,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
            )
        }
        if (state.sending) {
            val sendingShape = RoundedCornerShape(26.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp)
                    .heightIn(min = 52.dp)
                    .clip(sendingShape)
                    .background(c.surface2, sendingShape)
                    .padding(horizontal = 24.dp, vertical = 12.dp),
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
                    text = stringResource(R.string.p5_tip_sending),
                    style = AppTheme.type.button,
                    color = c.muted
                )
            }
        } else {
            val sendBlocked = state.offline == OfflineNote.BLUETOOTH_OFF ||
                state.offline == OfflineNote.LOCATION_OFF ||
                state.offline == OfflineNote.NEEDS_PERMISSION ||
                state.offline == OfflineNote.NEARBY_OFF ||
                state.offline == OfflineNote.NOT_SUPPORTED
            PrimaryButton(
                text = stringResource(R.string.l2_review_send, state.amount),
                onClick = on.onConfirm,
                enabled = !sendBlocked,
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp)
            )
        }
    }
}

@Composable
private fun ReviewRow(
    label: String,
    value: String,
    bold: Boolean,
    divider: Boolean,
    singleLine: Boolean = true
) {
    val c = AppTheme.colors
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                label,
                style = AppTheme.type.small,
                color = c.muted,
                maxLines = 1,
                softWrap = false
            )
            KaspaInlineText(
                value,
                style = if (bold) AppTheme.type.smallSemi else AppTheme.type.small,
                color = c.text,
                textAlign = TextAlign.End,
                maxLines = if (singleLine) 1 else 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 12.dp)
            )
        }
        if (divider) Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
    }
}

private val sendReview = ReviewUiState(
    amount = "5",
    toName = "Ana Lee",
    address = "kaspa:qrx7w3n0ze5k8h2v6l4c9tq3pd0mxa7y2cg9fd2m4",
    fee = "0.002 \$KAS",
    total = "5.00"
)

@Preview(name = "Review online, light", showBackground = true, heightDp = 520)
@Composable
private fun ReviewOnlineLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { ReviewSheet(sendReview, ReviewActions()) }
}

@Preview(name = "Review online, dark", showBackground = true, heightDp = 520)
@Composable
private fun ReviewOnlineDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { ReviewSheet(sendReview, ReviewActions()) }
}

@Preview(name = "Review offline, light", showBackground = true, heightDp = 540)
@Composable
private fun ReviewOfflineLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        ReviewSheet(sendReview.copy(offline = OfflineNote.HANDED_NEARBY), ReviewActions())
    }
}

@Preview(name = "Review offline, dark", showBackground = true, heightDp = 540)
@Composable
private fun ReviewOfflineDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        ReviewSheet(sendReview.copy(offline = OfflineNote.SIGNED_ONLINE), ReviewActions())
    }
}

@Preview(name = "Review sending, light", showBackground = true, heightDp = 520)
@Composable
private fun ReviewSendingLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        ReviewSheet(sendReview.copy(sending = true), ReviewActions())
    }
}

@Preview(name = "Review sending, dark", showBackground = true, heightDp = 520)
@Composable
private fun ReviewSendingDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        ReviewSheet(sendReview.copy(sending = true), ReviewActions())
    }
}
