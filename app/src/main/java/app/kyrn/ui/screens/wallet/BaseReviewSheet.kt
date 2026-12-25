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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.base.BaseConstants
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.AppTextButton
import app.kyrn.ui.kit.PrimaryButton
import app.kyrn.ui.kit.SecondaryButton

data class BaseReviewUiState(
    val assetLabel: String,
    val amountText: String,
    val amountUsdText: String? = null,
    val recipientAddress: String,
    val feeCeilingText: String? = null,
    val totalText: String? = null,
    val quoting: Boolean = false,
    val sending: Boolean = false,
    val blockText: String? = null,
    val failureText: String? = null,
    val terminalFailure: Boolean = false,
    val canRetryQuote: Boolean = false,
    val confirmEnabled: Boolean = false
)

data class BaseReviewActions(
    val onConfirm: () -> Unit = {},
    val onRetryQuote: () -> Unit = {},
    val onClose: () -> Unit = {}
)

@Composable
fun BaseReviewSheet(
    state: BaseReviewUiState,
    on: BaseReviewActions,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.l2_review_sending),
            style = AppTheme.type.caption,
            color = c.muted,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            text = state.amountText,
            style = AppTheme.type.headline,
            color = c.text,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp)
        )
        state.amountUsdText?.let { usd ->
            Text(
                text = usd,
                style = AppTheme.type.small,
                color = c.muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp)
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 16.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(c.bg, RoundedCornerShape(14.dp))
                .border(1.dp, c.line, RoundedCornerShape(14.dp))
        ) {
            BaseReviewRow(
                label = stringResource(R.string.p5_wallet_base_row_coin),
                value = state.assetLabel,
                bold = true,
                divider = true
            )
            BaseReviewRow(
                label = stringResource(R.string.l2_review_to),
                value = state.recipientAddress,
                bold = false,
                divider = true,
                monospace = true,
                wrapValue = true
            )
            val feeLabel = stringResource(R.string.p5_send_base_review_fee_max)
            val hasTotal = state.totalText != null
            if (state.quoting) {
                BaseReviewRow(
                    label = feeLabel,
                    value = stringResource(R.string.p5_send_base_review_checking_fee),
                    bold = false,
                    mutedValue = true,
                    divider = hasTotal
                )
            } else {
                BaseReviewRow(
                    label = feeLabel,
                    value = state.feeCeilingText ?: stringResource(R.string.p5_wallet_not_available),
                    bold = false,
                    mutedValue = state.feeCeilingText == null,
                    divider = hasTotal
                )
            }
            state.totalText?.let { total ->
                BaseReviewRow(
                    label = stringResource(R.string.p5_send_base_review_total_max),
                    value = total,
                    bold = true,
                    divider = false
                )
            }
        }

        state.failureText?.let { failure ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(c.bg, RoundedCornerShape(14.dp))
                    .border(1.dp, c.danger, RoundedCornerShape(14.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            ) {
                Text(
                    text = failure,
                    style = AppTheme.type.small,
                    color = c.danger
                )
            }
        }

        val block = state.blockText
        if (block != null && block != state.failureText) {
            Text(
                text = block,
                style = AppTheme.type.captionSemi,
                color = c.danger,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
            )
        }

        if (state.terminalFailure) {
            SecondaryButton(
                text = stringResource(R.string.l2_close),
                onClick = on.onClose,
                enabled = !state.sending,
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp)
            )
        } else {
            val confirmShape = RoundedCornerShape(26.dp)
            val confirmBg = if (state.confirmEnabled) c.accent else c.surface2
            val confirmFg = if (state.confirmEnabled) c.onAccent else c.muted
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp)
                    .heightIn(min = 52.dp)
                    .clip(confirmShape)
                    .background(confirmBg, confirmShape)
                    .clickable(enabled = state.confirmEnabled, role = Role.Button, onClick = on.onConfirm)
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                when {
                    state.sending -> {
                        CircularProgressIndicator(
                            color = c.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = stringResource(R.string.p5_tip_sending),
                            style = AppTheme.type.button,
                            color = confirmFg
                        )
                    }
                    state.quoting -> {
                        CircularProgressIndicator(
                            color = c.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = stringResource(R.string.p5_send_base_review_checking_fee),
                            style = AppTheme.type.button,
                            color = confirmFg
                        )
                    }
                    else -> {
                        Text(
                            text = stringResource(R.string.p5_send_base_review_confirm),
                            style = AppTheme.type.button,
                            color = confirmFg
                        )
                    }
                }
            }

            if (state.canRetryQuote) {
                AppTextButton(
                    text = stringResource(R.string.p5_send_base_review_retry_fee),
                    onClick = on.onRetryQuote,
                    enabled = !state.quoting && !state.sending,
                    color = c.accent,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                )
            }

            AppTextButton(
                text = stringResource(R.string.l2_close),
                onClick = on.onClose,
                enabled = !state.sending,
                color = c.muted,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
            )
        }
    }
}

@Composable
private fun BaseReviewRow(
    label: String,
    value: String,
    bold: Boolean,
    divider: Boolean,
    monospace: Boolean = false,
    wrapValue: Boolean = false,
    mutedValue: Boolean = false
) {
    val c = AppTheme.colors
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = if (wrapValue) Alignment.Top else Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = AppTheme.type.small,
                color = c.muted,
                maxLines = 1,
                softWrap = false
            )
            val baseStyle = when {
                monospace -> AppTheme.type.caption.copy(fontFamily = FontFamily.Monospace)
                bold -> AppTheme.type.smallSemi
                else -> AppTheme.type.small
            }
            Text(
                text = value,
                style = baseStyle,
                color = if (mutedValue) c.muted else c.text,
                textAlign = TextAlign.End,
                maxLines = if (wrapValue) 4 else 2,
                modifier = Modifier.weight(1f).padding(start = 12.dp)
            )
        }
        if (divider) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
        }
    }
}

data class HowToGetEthActions(
    val onShowBaseAddress: () -> Unit = {},
    val onClose: () -> Unit = {}
)

@Composable
fun HowToGetEthSheet(
    on: HowToGetEthActions,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(R.string.p5_send_base_how_to_get_eth),
            style = AppTheme.type.title2,
            color = c.text
        )
        Text(
            text = stringResource(R.string.p5_send_base_how_to_get_eth_body),
            style = AppTheme.type.body,
            color = c.muted
        )
        PrimaryButton(
            text = stringResource(R.string.p5_send_base_show_address),
            onClick = on.onShowBaseAddress,
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
        )
        AppTextButton(
            text = stringResource(R.string.l2_close),
            onClick = on.onClose,
            color = c.muted,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

private const val PREVIEW_RECIPIENT = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"

private val sampleReviewRequoting = BaseReviewUiState(
    assetLabel = "USDC on Base",
    amountText = "10.00 USDC",
    amountUsdText = "\$10.00",
    recipientAddress = PREVIEW_RECIPIENT,
    quoting = true,
    confirmEnabled = false
)

private val sampleReviewUsdcReady = BaseReviewUiState(
    assetLabel = "USDC on Base",
    amountText = "10.00 USDC",
    amountUsdText = "\$10.00",
    recipientAddress = PREVIEW_RECIPIENT,
    feeCeilingText = "0.000004 ETH \u00B7 \$0.01",
    totalText = null,
    confirmEnabled = true
)

private val sampleReviewEthReady = BaseReviewUiState(
    assetLabel = "ETH on Base",
    amountText = "0.00417 ETH",
    amountUsdText = "\$12.51",
    recipientAddress = PREVIEW_RECIPIENT,
    feeCeilingText = "0.000004 ETH \u00B7 \$0.01",
    totalText = "0.004174 ETH \u00B7 \$12.52",
    confirmEnabled = true
)

private val sampleReviewSending = sampleReviewUsdcReady.copy(
    sending = true,
    confirmEnabled = false
)

private val sampleReviewFailed = sampleReviewUsdcReady.copy(
    failureText = BaseConstants.FEES_TOO_HIGH_MESSAGE,
    blockText = BaseConstants.FEES_TOO_HIGH_MESSAGE,
    canRetryQuote = true,
    confirmEnabled = false
)

private val sampleReviewTerminalFailed = sampleReviewUsdcReady.copy(
    failureText = "A previous payment is still being sent. Try again in a moment.",
    terminalFailure = true,
    confirmEnabled = false
)

@Preview(name = "Base review re-quoting, light", showBackground = true, heightDp = 500)
@Composable
private fun BaseReviewRequotingLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BaseReviewSheet(sampleReviewRequoting, BaseReviewActions())
        }
    }
}

@Preview(name = "Base review re-quoting, dark", showBackground = true, heightDp = 500)
@Composable
private fun BaseReviewRequotingDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BaseReviewSheet(sampleReviewRequoting, BaseReviewActions())
        }
    }
}

@Preview(name = "Base review USDC ready, light", showBackground = true, heightDp = 500)
@Composable
private fun BaseReviewUsdcReadyLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BaseReviewSheet(sampleReviewUsdcReady, BaseReviewActions())
        }
    }
}

@Preview(name = "Base review USDC ready, dark", showBackground = true, heightDp = 500)
@Composable
private fun BaseReviewUsdcReadyDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BaseReviewSheet(sampleReviewUsdcReady, BaseReviewActions())
        }
    }
}

@Preview(name = "Base review ETH with total, light", showBackground = true, heightDp = 540)
@Composable
private fun BaseReviewEthReadyLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BaseReviewSheet(sampleReviewEthReady, BaseReviewActions())
        }
    }
}

@Preview(name = "Base review ETH with total, dark", showBackground = true, heightDp = 540)
@Composable
private fun BaseReviewEthReadyDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BaseReviewSheet(sampleReviewEthReady, BaseReviewActions())
        }
    }
}

@Preview(name = "Base review sending, light", showBackground = true, heightDp = 500)
@Composable
private fun BaseReviewSendingLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BaseReviewSheet(sampleReviewSending, BaseReviewActions())
        }
    }
}

@Preview(name = "Base review sending, dark", showBackground = true, heightDp = 500)
@Composable
private fun BaseReviewSendingDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BaseReviewSheet(sampleReviewSending, BaseReviewActions())
        }
    }
}

@Preview(name = "Base review failed, light", showBackground = true, heightDp = 580)
@Composable
private fun BaseReviewFailedLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BaseReviewSheet(sampleReviewFailed, BaseReviewActions())
        }
    }
}

@Preview(name = "Base review failed, dark", showBackground = true, heightDp = 580)
@Composable
private fun BaseReviewFailedDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BaseReviewSheet(sampleReviewFailed, BaseReviewActions())
        }
    }
}

@Preview(name = "Base review terminal failed, dark", showBackground = true, heightDp = 540)
@Composable
private fun BaseReviewTerminalFailedDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            BaseReviewSheet(sampleReviewTerminalFailed, BaseReviewActions())
        }
    }
}

@Preview(name = "How to get ETH sheet, light", showBackground = true, heightDp = 340)
@Composable
private fun HowToGetEthLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            HowToGetEthSheet(HowToGetEthActions())
        }
    }
}

@Preview(name = "How to get ETH sheet, dark", showBackground = true, heightDp = 340)
@Composable
private fun HowToGetEthDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            HowToGetEthSheet(HowToGetEthActions())
        }
    }
}
