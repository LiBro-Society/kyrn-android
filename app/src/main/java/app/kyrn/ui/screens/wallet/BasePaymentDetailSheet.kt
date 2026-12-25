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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kyrn.R
import app.kyrn.base.BaseConstants
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.AppTextButton
import app.kyrn.ui.kit.IconButton48
import app.kyrn.ui.kit.icons.AppIcons

data class BasePaymentDetailUiState(
    val txHash: String,
    val title: String,
    val amountNumber: String,
    val assetSymbol: String,
    val statusLabel: String,
    val statusTone: ActivityStatusTone,
    val needsEthToFinish: Boolean = false,
    val coinText: String,
    val feeCeilingText: String,
    val toShortAddress: String,
    val toFullAddress: String,
    val sentText: String,
    val shortTxHash: String,
    val cancelRowStatusLabel: String? = null,
    val cancelRowFeeCeilingText: String? = null,
    val canCancel: Boolean = false,
    val isIncoming: Boolean = false
)

data class BasePaymentDetailActions(
    val onAddEth: () -> Unit = {},
    val onViewBasescan: () -> Unit = {},
    val onCopyToAddress: () -> Unit = {},
    val onCopyTxHash: () -> Unit = {},
    val onRequestCancel: () -> Unit = {}
)

sealed class BaseCancelQuoteState {
    data object Loading : BaseCancelQuoteState()
    data class Ready(val feeCeilingText: String) : BaseCancelQuoteState()
    data class Error(val message: String) : BaseCancelQuoteState()
}

data class BaseCancelConfirmUiState(
    val paymentTitle: String,
    val amountText: String,
    val quote: BaseCancelQuoteState,
    val submitting: Boolean = false
) {
    val canConfirm: Boolean
        get() = quote is BaseCancelQuoteState.Ready && !submitting
}

data class BaseCancelConfirmActions(
    val onConfirm: () -> Unit = {},
    val onKeepPayment: () -> Unit = {}
)

@Composable
fun BasePaymentDetailSheet(
    state: BasePaymentDetailUiState,
    on: BasePaymentDetailActions,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    var showFullTo by remember(state.txHash) { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = state.title,
                style = AppTheme.type.caption,
                color = c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = c.text, fontSize = 34.sp, fontWeight = FontWeight.Bold)) {
                        append(state.amountNumber)
                    }
                    append(" ")
                    withStyle(SpanStyle(color = c.muted, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)) {
                        append(state.assetSymbol)
                    }
                },
                style = AppTheme.type.headline.copy(letterSpacing = (-0.68).sp),
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp)
            )
            StatusChip(
                label = state.statusLabel,
                tone = state.statusTone,
                modifier = Modifier.padding(top = 8.dp)
            )
        }

        if (state.needsEthToFinish) {
            Text(
                text = stringResource(R.string.p5_wallet_base_needs_eth_explanation),
                style = AppTheme.type.small,
                color = c.text,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(c.bg)
                .border(1.dp, c.line, RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 2.dp)
        ) {
            DetailRow(
                label = stringResource(R.string.p5_wallet_base_row_coin),
                value = state.coinText,
                showDivider = true
            )
            if (!state.isIncoming) {
                DetailRow(
                    label = stringResource(R.string.p5_wallet_base_row_fee_max),
                    value = state.feeCeilingText,
                    showDivider = true
                )
            }
            CopyableDetailRow(
                label = stringResource(
                    if (state.isIncoming) R.string.p5_wallet_base_row_from else R.string.p5_wallet_base_row_to
                ),
                value = if (showFullTo) state.toFullAddress else state.toShortAddress,
                copyDescription = stringResource(R.string.p5_wallet_base_copy_address),
                monospace = showFullTo,
                multiline = showFullTo,
                onValueClick = { showFullTo = !showFullTo },
                onCopy = on.onCopyToAddress,
                showDivider = true
            )
            DetailRow(
                label = stringResource(
                    if (state.isIncoming) R.string.p5_wallet_base_row_received else R.string.p5_wallet_base_row_sent
                ),
                value = state.sentText,
                showDivider = true
            )
            val hasCancelRow = state.cancelRowStatusLabel != null && state.cancelRowFeeCeilingText != null
            CopyableDetailRow(
                label = stringResource(R.string.p5_wallet_base_row_id),
                value = state.shortTxHash,
                copyDescription = stringResource(R.string.p5_wallet_base_copy_payment_id),
                onCopy = on.onCopyTxHash,
                showDivider = hasCancelRow
            )
            if (hasCancelRow) {
                DetailRow(
                    label = stringResource(R.string.p5_wallet_base_row_cancel),
                    value = state.cancelRowStatusLabel!!,
                    showDivider = true
                )
                DetailRow(
                    label = stringResource(R.string.p5_wallet_base_row_cancel_fee_max),
                    value = state.cancelRowFeeCeilingText!!,
                    showDivider = false
                )
            }
        }

        val pillShape = RoundedCornerShape(24.dp)
        if (state.needsEthToFinish) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(pillShape)
                        .background(c.accent, pillShape)
                        .clickable(role = Role.Button, onClick = on.onAddEth)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.p5_wallet_base_add_eth),
                        style = AppTheme.type.bodyBold,
                        color = c.onAccent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(pillShape)
                        .border(1.dp, c.line2, pillShape)
                        .clickable(role = Role.Button, onClick = on.onViewBasescan)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.p5_wallet_base_view_basescan),
                        style = AppTheme.type.bodySemi,
                        color = c.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(pillShape)
                    .border(1.dp, c.line2, pillShape)
                    .clickable(role = Role.Button, onClick = on.onViewBasescan)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.p5_wallet_base_view_basescan),
                    style = AppTheme.type.bodySemi,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (state.canCancel) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .border(1.dp, c.line2, RoundedCornerShape(16.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.p5_wallet_base_cancel_title),
                    style = AppTheme.type.bodySemi,
                    color = c.text
                )
                Text(
                    text = stringResource(R.string.p5_wallet_base_cancel_desc),
                    style = AppTheme.type.caption,
                    color = c.muted
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(pillShape)
                        .border(1.dp, c.danger, pillShape)
                        .clickable(role = Role.Button, onClick = on.onRequestCancel)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.p5_wallet_base_cancel_action),
                        style = AppTheme.type.bodySemi,
                        color = c.danger
                    )
                }
            }
        }
    }
}

@Composable
fun BaseCancelConfirmSheet(
    state: BaseCancelConfirmUiState,
    on: BaseCancelConfirmActions,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(R.string.p5_wallet_base_cancel_confirm_title),
            style = AppTheme.type.title2,
            color = c.text
        )
        Text(
            text = "${state.paymentTitle} \u00B7 ${state.amountText}",
            style = AppTheme.type.small,
            color = c.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(c.bg)
                .border(1.dp, c.line, RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 14.dp)
        ) {
            when (val q = state.quote) {
                BaseCancelQuoteState.Loading -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(
                            color = c.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = stringResource(R.string.p5_wallet_base_cancel_checking_fee),
                            style = AppTheme.type.small,
                            color = c.muted
                        )
                    }
                }
                is BaseCancelQuoteState.Ready -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.p5_wallet_base_row_cancel_fee_max),
                            style = AppTheme.type.small,
                            color = c.muted
                        )
                        Text(
                            text = q.feeCeilingText,
                            style = AppTheme.type.smallSemi,
                            color = c.text,
                            textAlign = TextAlign.End,
                            modifier = Modifier.padding(start = 12.dp)
                        )
                    }
                }
                is BaseCancelQuoteState.Error -> {
                    Text(
                        text = q.message,
                        style = AppTheme.type.small,
                        color = c.danger
                    )
                }
            }
        }
        Text(
            text = stringResource(R.string.p5_wallet_base_cancel_race_note),
            style = AppTheme.type.caption,
            color = c.muted
        )
        val confirmShape = RoundedCornerShape(26.dp)
        val confirmBg = if (state.canConfirm) c.danger else c.surface2
        val confirmFg = if (state.canConfirm) c.bg else c.muted
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp)
                .heightIn(min = 52.dp)
                .clip(confirmShape)
                .background(confirmBg, confirmShape)
                .clickable(enabled = state.canConfirm, role = Role.Button, onClick = on.onConfirm)
                .padding(horizontal = 24.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            if (state.submitting) {
                CircularProgressIndicator(
                    color = confirmFg,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = stringResource(R.string.p5_wallet_base_cancel_submitting),
                    style = AppTheme.type.button,
                    color = confirmFg
                )
            } else {
                Text(
                    text = stringResource(R.string.p5_wallet_base_cancel_confirm_action),
                    style = AppTheme.type.button,
                    color = confirmFg
                )
            }
        }
        AppTextButton(
            text = stringResource(R.string.p5_wallet_base_cancel_keep),
            onClick = on.onKeepPayment,
            enabled = !state.submitting,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun StatusChip(label: String, tone: ActivityStatusTone, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val (bg, fg) = when (tone) {
        ActivityStatusTone.WARN -> c.warn.copy(alpha = 0.14f) to c.warn
        ActivityStatusTone.ACCENT -> c.accentSoft to c.accent
        ActivityStatusTone.DANGER -> c.danger.copy(alpha = 0.14f) to c.danger
        ActivityStatusTone.NORMAL,
        ActivityStatusTone.MUTED -> c.surface2 to c.muted
    }
    Box(
        modifier = modifier
            .heightIn(min = 24.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = AppTheme.type.microMedium.copy(fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1
        )
    }
}

@Composable
private fun DetailRow(
    label: String,
    value: String,
    showDivider: Boolean
) {
    val c = AppTheme.colors
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = AppTheme.type.small,
                color = c.muted,
                maxLines = 1,
                softWrap = false
            )
            Text(
                text = value,
                style = AppTheme.type.small,
                color = c.text,
                textAlign = TextAlign.End,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 12.dp)
            )
        }
        if (showDivider) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
        }
    }
}

@Composable
private fun CopyableDetailRow(
    label: String,
    value: String,
    copyDescription: String,
    onCopy: () -> Unit,
    showDivider: Boolean,
    monospace: Boolean = false,
    multiline: Boolean = false,
    onValueClick: (() -> Unit)? = null
) {
    val c = AppTheme.colors
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = AppTheme.type.small,
                color = c.muted,
                maxLines = 1,
                softWrap = false
            )
            Row(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End
            ) {
                val valueModifier = if (onValueClick != null) {
                    Modifier
                        .weight(1f, fill = false)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button, onClick = onValueClick)
                        .padding(horizontal = 4.dp, vertical = 6.dp)
                } else {
                    Modifier.weight(1f, fill = false)
                }
                Text(
                    text = value,
                    style = if (monospace) AppTheme.type.caption.copy(fontFamily = FontFamily.Monospace) else AppTheme.type.small,
                    color = c.text,
                    textAlign = TextAlign.End,
                    maxLines = if (multiline) 3 else 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = valueModifier
                )
                IconButton48(
                    icon = AppIcons.Copy,
                    contentDescription = copyDescription,
                    onClick = onCopy,
                    tint = c.text,
                    iconSize = 18.dp
                )
            }
        }
        if (showDivider) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
        }
    }
}

private const val SAMPLE_BASE_HASH = "0x4be100000000000000000000000000000000000000000000000000000000a07f"
private const val SAMPLE_BASE_TO = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"

private val samplePendingDetail = BasePaymentDetailUiState(
    txHash = SAMPLE_BASE_HASH,
    title = "Tip to Maya Okafor",
    amountNumber = "1.00",
    assetSymbol = "USDC",
    statusLabel = "Pending",
    statusTone = ActivityStatusTone.NORMAL,
    needsEthToFinish = false,
    coinText = "USDC on Base",
    feeCeilingText = "0.000004 ETH \u00B7 \$0.01",
    toShortAddress = "0x1dD9\u20262e90",
    toFullAddress = SAMPLE_BASE_TO,
    sentText = "Today 14:15",
    shortTxHash = "0x4be1\u2026a07f",
    canCancel = true
)

private val sampleNeedsEthDetail = BasePaymentDetailUiState(
    txHash = SAMPLE_BASE_HASH,
    title = "Sent to 0x1dD9\u20262e90",
    amountNumber = "5.00",
    assetSymbol = "USDC",
    statusLabel = "Needs ETH to finish",
    statusTone = ActivityStatusTone.WARN,
    needsEthToFinish = true,
    coinText = "USDC on Base",
    feeCeilingText = "0.000004 ETH \u00B7 \$0.01",
    toShortAddress = "0x1dD9\u20262e90",
    toFullAddress = SAMPLE_BASE_TO,
    sentText = "Today 14:02",
    shortTxHash = "0x4be1\u2026a07f",
    canCancel = true
)

private val sampleCancelledDetail = BasePaymentDetailUiState(
    txHash = SAMPLE_BASE_HASH,
    title = "Sent to 0x1dD9\u20262e90",
    amountNumber = "5.00",
    assetSymbol = "USDC",
    statusLabel = "Cancelled",
    statusTone = ActivityStatusTone.MUTED,
    needsEthToFinish = false,
    coinText = "USDC on Base",
    feeCeilingText = "0.000004 ETH \u00B7 \$0.01",
    toShortAddress = "0x1dD9\u20262e90",
    toFullAddress = SAMPLE_BASE_TO,
    sentText = "Today 14:02",
    shortTxHash = "0x4be1\u2026a07f",
    cancelRowStatusLabel = "Confirmed",
    cancelRowFeeCeilingText = "0.000002 ETH \u00B7 <\$0.01",
    canCancel = false
)

private val sampleConfirmQuoted = BaseCancelConfirmUiState(
    paymentTitle = "Sent to 0x1dD9\u20262e90",
    amountText = "5.00 USDC",
    quote = BaseCancelQuoteState.Ready("0.000002 ETH \u00B7 <\$0.01")
)

private val sampleConfirmFailed = BaseCancelConfirmUiState(
    paymentTitle = "Sent to 0x1dD9\u20262e90",
    amountText = "5.00 USDC",
    quote = BaseCancelQuoteState.Error(BaseConstants.FEES_TOO_HIGH_MESSAGE)
)

@Preview(name = "Base detail pending, light", showBackground = true, heightDp = 640)
@Composable
private fun BasePaymentPendingLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BasePaymentDetailSheet(samplePendingDetail, BasePaymentDetailActions())
        }
    }
}

@Preview(name = "Base detail pending, dark", showBackground = true, heightDp = 640)
@Composable
private fun BasePaymentPendingDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BasePaymentDetailSheet(samplePendingDetail, BasePaymentDetailActions())
        }
    }
}

@Preview(name = "Base detail needs ETH + Cancel, light", showBackground = true, heightDp = 760)
@Composable
private fun BasePaymentNeedsEthCancelLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BasePaymentDetailSheet(sampleNeedsEthDetail, BasePaymentDetailActions())
        }
    }
}

@Preview(name = "Base detail needs ETH + Cancel, dark", showBackground = true, heightDp = 760)
@Composable
private fun BasePaymentNeedsEthCancelDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BasePaymentDetailSheet(sampleNeedsEthDetail, BasePaymentDetailActions())
        }
    }
}

@Preview(name = "Base detail cancelled, light", showBackground = true, heightDp = 640)
@Composable
private fun BasePaymentCancelledLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BasePaymentDetailSheet(sampleCancelledDetail, BasePaymentDetailActions())
        }
    }
}

@Preview(name = "Base detail cancelled, dark", showBackground = true, heightDp = 640)
@Composable
private fun BasePaymentCancelledDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BasePaymentDetailSheet(sampleCancelledDetail, BasePaymentDetailActions())
        }
    }
}

@Preview(name = "Base cancel confirm quoted, light", showBackground = true, heightDp = 420)
@Composable
private fun BaseCancelConfirmQuotedLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BaseCancelConfirmSheet(sampleConfirmQuoted, BaseCancelConfirmActions())
        }
    }
}

@Preview(name = "Base cancel confirm quoted, dark", showBackground = true, heightDp = 420)
@Composable
private fun BaseCancelConfirmQuotedDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BaseCancelConfirmSheet(sampleConfirmQuoted, BaseCancelConfirmActions())
        }
    }
}

@Preview(name = "Base cancel confirm failed, light", showBackground = true, heightDp = 420)
@Composable
private fun BaseCancelConfirmFailedLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BaseCancelConfirmSheet(sampleConfirmFailed, BaseCancelConfirmActions())
        }
    }
}

@Preview(name = "Base cancel confirm failed, dark", showBackground = true, heightDp = 420)
@Composable
private fun BaseCancelConfirmFailedDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BaseCancelConfirmSheet(sampleConfirmFailed, BaseCancelConfirmActions())
        }
    }
}
