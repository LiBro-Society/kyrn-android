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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.KaspaInlineText
import app.kyrn.ui.kit.PrimaryButton
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.chat.PaymentState

data class PaymentDetailUiState(
    val title: String,
    val amountLabel: String,
    val outgoing: Boolean,
    val state: PaymentState,
    val txId: String,
    val canMakeNewPayment: Boolean = false,
    val failureDetail: String? = null,
    val statusNote: String? = null,
    val verifiedOnNetwork: Boolean = true,
    val verifiedByRelay: Boolean = false
)

data class PaymentDetailActions(
    val onRetry: () -> Unit = {},
    val onExplorer: () -> Unit = {},
    val onCopyTxId: () -> Unit = {}
)

@Composable
fun PaymentDetailSheet(state: PaymentDetailUiState, on: PaymentDetailActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val amountColor = if (state.outgoing) c.text else c.accent
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            state.title,
            style = AppTheme.type.caption,
            color = c.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        KaspaInlineText(
            stringResource(R.string.l2_amount_kas, state.amountLabel),
            style = AppTheme.type.headline.copy(fontSize = 34.sp),
            color = amountColor,
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp)
        )
        if (state.state == PaymentState.FAILED) {
            FailedBlock(state, on)
        } else {
            StepList(state)
        }
        Column(
            Modifier.fillMaxWidth().padding(top = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                stringResource(R.string.l2_pay_tx, state.txId),
                style = AppTheme.type.caption,
                color = c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val pillShape = RoundedCornerShape(24.dp)
                Row(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(pillShape)
                        .border(1.dp, c.line2, pillShape)
                        .clickable(role = Role.Button, onClick = on.onCopyTxId)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    AppIcon(AppIcons.Copy, tint = c.text, size = 16.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        stringResource(R.string.p5_wallet_copy_id),
                        style = AppTheme.type.captionSemi,
                        color = c.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(pillShape)
                        .border(1.dp, c.line2, pillShape)
                        .clickable(role = Role.Button, onClick = on.onExplorer)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        stringResource(R.string.l2_pay_explorer),
                        style = AppTheme.type.captionSemi,
                        color = c.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun FailedBlock(state: PaymentDetailUiState, on: PaymentDetailActions) {
    val c = AppTheme.colors
    val detail = state.failureDetail?.takeIf { it.isNotBlank() }
        ?: if (state.canMakeNewPayment) stringResource(R.string.l2_pay_failed_text)
        else stringResource(R.string.p5_pay_uncertain_note)
    Column(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        Box(
            Modifier
                .fillMaxWidth()
                .background(c.bg, RoundedCornerShape(14.dp))
                .border(1.dp, c.line2, RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = c.danger, fontWeight = FontWeight.Bold)) {
                        append(stringResource(R.string.l2_pay_failed_title))
                    }
                    append(" ")
                    append(detail)
                },
                style = AppTheme.type.small,
                color = c.text
            )
        }
        if (state.canMakeNewPayment) {
            PrimaryButton(
                text = stringResource(R.string.l2_pay_retry),
                onClick = on.onRetry,
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp)
            )
        }
    }
}

@Composable
private fun StepList(state: PaymentDetailUiState) {
    val c = AppTheme.colors
    val done = doneSteps(state)
    val labels = if (state.outgoing) {
        listOf(
            R.string.l2_pay_step_out_signed,
            R.string.l2_pay_step_out_sent,
            R.string.l2_pay_step_accepted,
            R.string.l2_pay_step_confirmed
        )
    } else {
        listOf(
            R.string.l2_pay_step_in_sent,
            R.string.l2_pay_step_in_seen,
            R.string.l2_pay_step_accepted,
            R.string.l2_pay_step_confirmed
        )
    }
    Column(Modifier.fillMaxWidth().padding(top = 18.dp)) {
        labels.forEachIndexed { index, labelRes ->
            val isDone = index < done
            Row(
                Modifier.fillMaxWidth().padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    Modifier
                        .size(22.dp)
                        .border(2.dp, if (isDone) c.accent else c.line2, CircleShape)
                        .background(if (isDone) c.accent else Color.Transparent, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    if (isDone) AppIcon(AppIcons.Check, tint = c.onAccent, size = 12.dp)
                }
                Column {
                    Text(
                        stringResource(labelRes),
                        style = AppTheme.type.bodySemi,
                        color = if (isDone) c.text else c.muted
                    )
                    val note = stepNote(state, index)
                    if (note != null) {
                        Text(note, style = AppTheme.type.caption, color = c.muted)
                    }
                }
            }
        }
    }
}

private fun doneSteps(state: PaymentDetailUiState): Int = when (state.state) {
    PaymentState.SIGNED_WAITING, PaymentState.HANDED_NEARBY -> 1
    PaymentState.SENT -> if (!state.outgoing && !state.verifiedOnNetwork) 1 else 2
    PaymentState.ACCEPTED -> 3
    PaymentState.CONFIRMED -> 4
    PaymentState.FAILED -> 0
}

@Composable
private fun stepNote(state: PaymentDetailUiState, index: Int): String? {
    if (!state.outgoing) {
        if (index == 1) {
            return if (!state.verifiedOnNetwork && !state.verifiedByRelay) {
                state.statusNote?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.p5_chat_pay_unverified_status)
            } else null
        }
        if (index == 3 && state.state == PaymentState.CONFIRMED) {
            return when {
                state.verifiedOnNetwork ->
                    state.statusNote?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.p5_chat_pay_verified_direct_note)
                state.verifiedByRelay ->
                    state.statusNote?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.p5_chat_pay_verified_relay_note)
                else -> null
            }
        }
        return null
    }
    if (index == 3 && state.state == PaymentState.CONFIRMED) {
        return when {
            state.verifiedOnNetwork ->
                state.statusNote?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.p5_chat_pay_verified_direct_note)
            state.verifiedByRelay ->
                state.statusNote?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.p5_chat_pay_verified_relay_note)
            else -> null
        }
    }
    if (index != 1) return null
    return when (state.state) {
        PaymentState.SIGNED_WAITING -> stringResource(R.string.l2_pay_note_queued)
        PaymentState.HANDED_NEARBY -> stringResource(R.string.l2_pay_note_handed)
        PaymentState.SENT -> state.statusNote?.takeIf { it.isNotBlank() }
        else -> null
    }
}

private fun sample(state: PaymentState, outgoing: Boolean = true) = PaymentDetailUiState(
    title = if (outgoing) "Tip to Jon Reyes" else "Received",
    amountLabel = if (outgoing) "−1.00" else "+2.00",
    outgoing = outgoing,
    state = state,
    txId = "4f9c…a21e",
    canMakeNewPayment = state == PaymentState.FAILED
)

@Preview(name = "Payment confirmed, light", showBackground = true, heightDp = 520)
@Composable
private fun PaymentConfirmedLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        PaymentDetailSheet(sample(PaymentState.CONFIRMED), PaymentDetailActions())
    }
}

@Preview(name = "Payment confirmed, dark", showBackground = true, heightDp = 520)
@Composable
private fun PaymentConfirmedDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        PaymentDetailSheet(sample(PaymentState.CONFIRMED), PaymentDetailActions())
    }
}

@Preview(name = "Payment waiting for internet, light", showBackground = true, heightDp = 520)
@Composable
private fun PaymentWaitingLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        PaymentDetailSheet(sample(PaymentState.SIGNED_WAITING), PaymentDetailActions())
    }
}

@Preview(name = "Payment waiting for internet, dark", showBackground = true, heightDp = 520)
@Composable
private fun PaymentWaitingDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        PaymentDetailSheet(sample(PaymentState.SIGNED_WAITING), PaymentDetailActions())
    }
}

@Preview(name = "Payment failed, light", showBackground = true, heightDp = 520)
@Composable
private fun PaymentFailedLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        PaymentDetailSheet(sample(PaymentState.FAILED), PaymentDetailActions())
    }
}

@Preview(name = "Payment failed, dark", showBackground = true, heightDp = 520)
@Composable
private fun PaymentFailedDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        PaymentDetailSheet(sample(PaymentState.FAILED), PaymentDetailActions())
    }
}

@Preview(name = "Payment received, dark", showBackground = true, heightDp = 520)
@Composable
private fun PaymentReceivedDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        PaymentDetailSheet(sample(PaymentState.CONFIRMED, outgoing = false), PaymentDetailActions())
    }
}
