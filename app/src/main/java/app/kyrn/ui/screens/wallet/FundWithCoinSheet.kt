package app.kyrn.ui.screens.wallet

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.swap.SwapAsset
import app.kyrn.swap.SwapQuote
import app.kyrn.swap.SwapStatus
import app.kyrn.swap.SwapTrade
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.AppTextButton
import app.kyrn.ui.kit.icons.AppIcons

data class FundWithCoinUiState(
    val destAsset: SwapAsset,
    val destOptions: List<SwapAsset>,
    val sourceAsset: SwapAsset,
    val sourceOptions: List<SwapAsset>,
    val amountInput: String,
    val refundAddressInput: String,
    val refundRequired: Boolean,
    val loadingQuote: Boolean = false,
    val creatingTrade: Boolean = false,
    val quote: SwapQuote? = null,
    val activeTrade: SwapTrade? = null,
    val activeTradeQr: ImageBitmap? = null,
    val error: String? = null,
    val recentTrades: List<SwapTrade> = emptyList()
)

data class FundWithCoinActions(
    val onSelectDest: (SwapAsset) -> Unit = {},
    val onSelectSource: (SwapAsset) -> Unit = {},
    val onAmountChange: (String) -> Unit = {},
    val onRefundAddressChange: (String) -> Unit = {},
    val onGetQuote: () -> Unit = {},
    val onCreateTrade: () -> Unit = {},
    val onCopyDepositAddress: (String) -> Unit = {},
    val onCopyTradeId: (String) -> Unit = {},
    val onSelectRecentTrade: (SwapTrade) -> Unit = {},
    val onNewSwap: () -> Unit = {}
)

@Composable
fun FundWithCoinSheet(
    state: FundWithCoinUiState,
    on: FundWithCoinActions,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = stringResource(R.string.p5_swap_title),
            style = AppTheme.type.title2,
            color = c.text
        )

        val trade = state.activeTrade
        if (trade != null) {
            ActiveTradeCard(
                trade = trade,
                qr = state.activeTradeQr,
                onCopyDeposit = { on.onCopyDepositAddress(trade.depositAddress) },
                onCopyTradeId = { on.onCopyTradeId(trade.tradeId) },
                onNewSwap = on.onNewSwap,
                modifier = Modifier.padding(top = 14.dp)
            )
        } else {
            if (state.destOptions.size > 1) {
                Text(
                    text = stringResource(R.string.p5_swap_receive_label),
                    style = AppTheme.type.caption,
                    color = c.muted,
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp)
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    state.destOptions.forEach { asset ->
                        SwapChip(
                            label = asset.displayName,
                            selected = asset == state.destAsset,
                            onClick = { on.onSelectDest(asset) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            Text(
                text = stringResource(R.string.p5_swap_from_label),
                style = AppTheme.type.caption,
                color = c.muted,
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp)
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                state.sourceOptions.forEach { asset ->
                    SwapChip(
                        label = asset.chipLabel,
                        selected = asset == state.sourceAsset,
                        onClick = { on.onSelectSource(asset) }
                    )
                }
            }

            OutlinedTextField(
                value = state.amountInput,
                onValueChange = on.onAmountChange,
                label = { Text("${stringResource(R.string.p5_swap_amount_label)} (${state.sourceAsset.symbol})") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
            )

            if (state.quote != null) {
                QuoteCard(
                    quote = state.quote,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
                )
                OutlinedTextField(
                    value = state.refundAddressInput,
                    onValueChange = on.onRefundAddressChange,
                    label = {
                        Text(
                            if (state.refundRequired) {
                                stringResource(R.string.p5_swap_refund_label, state.sourceAsset.refundPromptName)
                            } else {
                                stringResource(R.string.p5_swap_refund_optional_label)
                            }
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
                )
            }

            state.error?.let { err ->
                Text(
                    text = err,
                    style = AppTheme.type.small,
                    color = c.danger,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
                )
            }

            val busy = state.loadingQuote || state.creatingTrade
            val primaryLabel = if (state.quote == null) {
                stringResource(R.string.p5_swap_get_quote)
            } else {
                stringResource(R.string.p5_swap_create_deposit)
            }
            val primaryAction = if (state.quote == null) on.onGetQuote else on.onCreateTrade
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 14.dp)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(if (busy) c.surface2 else c.accent)
                    .clickable(enabled = !busy, role = Role.Button, onClick = primaryAction),
                contentAlignment = Alignment.Center
            ) {
                if (busy) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = c.accent)
                } else {
                    Text(primaryLabel, style = AppTheme.type.button, color = c.onAccent)
                }
            }

            Text(
                text = stringResource(R.string.p5_swap_disclosure),
                style = AppTheme.type.micro,
                color = c.muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
            )
        }

        if (state.recentTrades.isNotEmpty()) {
            Text(
                text = stringResource(R.string.p5_swap_recent_title),
                style = AppTheme.type.smallSemi,
                color = c.text,
                modifier = Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 6.dp)
            )
            state.recentTrades.take(5).forEach { item ->
                RecentTradeRow(
                    trade = item,
                    onClick = { on.onSelectRecentTrade(item) },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                )
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun QuoteCard(quote: SwapQuote, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(c.bg)
            .border(1.dp, c.line, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = "Send ~${quote.sendAmount} ${quote.sourceAsset.symbol} → Receive ~${quote.expectedReceiveAmount} ${quote.destAsset.displayName}",
            style = AppTheme.type.smallBold,
            color = c.text
        )
        val etaText = quote.estimatedSeconds?.let { sec ->
            if (sec < 90) "~${sec}s" else "~${(sec + 30) / 60}m"
        }
        val subtitle = buildString {
            append(quote.providerLabel)
            if (etaText != null) append(" · ").append(etaText)
        }
        Text(text = subtitle, style = AppTheme.type.caption, color = c.muted)
    }
}

@Composable
private fun ActiveTradeCard(
    trade: SwapTrade,
    qr: ImageBitmap?,
    onCopyDeposit: () -> Unit,
    onCopyTradeId: () -> Unit,
    onNewSwap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    var expiredByClock by remember(trade.tradeId, trade.status, trade.expiresAtMs) {
        mutableStateOf(
            trade.status == SwapStatus.WAITING &&
                trade.expiresAtMs != null &&
                System.currentTimeMillis() >= trade.expiresAtMs
        )
    }
    LaunchedEffect(trade.tradeId, trade.status, trade.expiresAtMs) {
        val exp = trade.expiresAtMs
        if (trade.status == SwapStatus.WAITING && exp != null) {
            val remainingMs = exp - System.currentTimeMillis()
            if (remainingMs > 0L) {
                delay(remainingMs)
            }
            expiredByClock = true
        } else {
            expiredByClock = false
        }
    }
    val isExpiredWaiting = trade.status == SwapStatus.WAITING &&
        trade.expiresAtMs != null &&
        (expiredByClock || System.currentTimeMillis() >= trade.expiresAtMs)
    val effectiveStatus = if (isExpiredWaiting) SwapStatus.EXPIRED else trade.status
    val pillBg = if (effectiveStatus == SwapStatus.DONE) c.accentSoft else c.surface2
    val pillFg = statusColor(effectiveStatus)
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = statusLabel(effectiveStatus),
            style = AppTheme.type.smallBold,
            color = pillFg,
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(pillBg)
                .padding(horizontal = 12.dp, vertical = 6.dp)
        )
        Text(
            text = statusHint(effectiveStatus),
            style = AppTheme.type.caption,
            color = c.muted,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp)
        )
        Text(
            text = "Send ${trade.sendAmount} ${trade.sourceAsset.displayName} → ~${trade.expectedReceiveAmount} ${trade.destAsset.displayName}",
            style = AppTheme.type.smallSemi,
            color = c.text,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 10.dp)
        )
        Text(
            text = trade.providerLabel,
            style = AppTheme.type.caption,
            color = c.muted,
            modifier = Modifier.padding(top = 2.dp)
        )
        if (!effectiveStatus.isTerminal) {
            if (qr != null) {
                Box(
                    Modifier
                        .padding(top = 12.dp)
                        .size(196.dp)
                        .background(Color.White, RoundedCornerShape(18.dp))
                        .padding(12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Image(bitmap = qr, contentDescription = null, modifier = Modifier.fillMaxWidth())
                }
            }
            Text(
                text = trade.depositAddress,
                style = AppTheme.type.caption.copy(fontFamily = FontFamily.Monospace),
                color = c.text,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(c.accent)
                        .clickable(role = Role.Button, onClick = onCopyDeposit),
                    contentAlignment = Alignment.Center
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AppIcon(AppIcons.Copy, tint = c.onAccent, size = 16.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.l2_receive_copy), style = AppTheme.type.smallBold, color = c.onAccent)
                    }
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .border(1.dp, c.line2, RoundedCornerShape(24.dp))
                        .clickable(role = Role.Button, onClick = onCopyTradeId),
                    contentAlignment = Alignment.Center
                ) {
                    Text("Copy ID", style = AppTheme.type.smallSemi, color = c.text)
                }
            }
            AppTextButton(
                text = "Start another funding swap",
                onClick = onNewSwap,
                color = c.accent,
                modifier = Modifier.padding(top = 6.dp)
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .border(1.dp, c.line2, RoundedCornerShape(24.dp))
                        .clickable(role = Role.Button, onClick = onCopyTradeId),
                    contentAlignment = Alignment.Center
                ) {
                    Text("Copy ID", style = AppTheme.type.smallSemi, color = c.text)
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(c.accent)
                        .clickable(role = Role.Button, onClick = onNewSwap),
                    contentAlignment = Alignment.Center
                ) {
                    Text("New swap", style = AppTheme.type.smallBold, color = c.onAccent)
                }
            }
        }
    }
}

@Composable
private fun RecentTradeRow(trade: SwapTrade, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(c.bg)
            .border(1.dp, c.line, RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "${trade.sendAmount} ${trade.sourceAsset.symbol} → ${trade.destAsset.displayName}",
                style = AppTheme.type.smallSemi,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = trade.providerLabel,
                style = AppTheme.type.micro,
                color = c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            text = statusLabel(trade.status),
            style = AppTheme.type.caption,
            color = statusColor(trade.status),
            modifier = Modifier.padding(start = 8.dp)
        )
    }
}

@Composable
private fun SwapChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(20.dp)
    Box(
        modifier = modifier
            .heightIn(min = 44.dp)
            .clip(shape)
            .background(if (selected) c.accent else Color.Transparent, shape)
            .then(if (selected) Modifier else Modifier.border(1.dp, c.line2, shape))
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = if (selected) AppTheme.type.smallBold else AppTheme.type.small,
            color = if (selected) c.onAccent else c.text,
            maxLines = 1
        )
    }
}

@Composable
private fun statusLabel(status: SwapStatus): String = when (status) {
    SwapStatus.WAITING -> stringResource(R.string.p5_swap_status_waiting)
    SwapStatus.SWAPPING -> stringResource(R.string.p5_swap_status_swapping)
    SwapStatus.DONE -> stringResource(R.string.p5_swap_status_done)
    SwapStatus.EXPIRED -> stringResource(R.string.p5_swap_status_expired)
    SwapStatus.REFUNDED -> stringResource(R.string.p5_swap_status_refunded)
    SwapStatus.FAILED -> stringResource(R.string.p5_swap_status_failed)
}

@Composable
private fun statusHint(status: SwapStatus): String = when (status) {
    SwapStatus.WAITING -> stringResource(R.string.p5_swap_hint_waiting)
    SwapStatus.SWAPPING -> stringResource(R.string.p5_swap_hint_swapping)
    SwapStatus.DONE -> stringResource(R.string.p5_swap_hint_done)
    SwapStatus.EXPIRED -> stringResource(R.string.p5_swap_hint_expired)
    SwapStatus.REFUNDED -> stringResource(R.string.p5_swap_hint_refunded)
    SwapStatus.FAILED -> stringResource(R.string.p5_swap_hint_failed)
}

@Composable
private fun statusColor(status: SwapStatus): Color {
    val c = AppTheme.colors
    return when (status) {
        SwapStatus.DONE, SwapStatus.SWAPPING -> c.accent
        SwapStatus.EXPIRED, SwapStatus.REFUNDED -> c.warn
        SwapStatus.FAILED -> c.danger
        SwapStatus.WAITING -> c.muted
    }
}
