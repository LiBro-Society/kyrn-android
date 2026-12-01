package com.bitchat.android.ui.screens.wallet

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.KaspaInlineText
import com.bitchat.android.ui.kit.PrimaryButton

/** The offline line under the review, as in the design. NONE when online. */
enum class OfflineNote { NONE, SIGNED_ONLINE, HANDED_NEARBY }

/** Display values for the review sheet. [amount] and [total] are formatted with two decimals or fewer. */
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

data class ReviewActions(val onConfirm: () -> Unit = {})

/** Content of the review sheet. Put it inside [com.bitchat.android.ui.kit.AppBottomSheet]. */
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
        PrimaryButton(
            text = stringResource(R.string.l2_review_send, state.amount),
            onClick = on.onConfirm,
            enabled = !state.sending,
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp)
        )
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

// ----- Previews -----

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
