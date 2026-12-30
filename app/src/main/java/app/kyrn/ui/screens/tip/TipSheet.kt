package app.kyrn.ui.screens.tip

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.base.BaseConstants
import app.kyrn.base.PriceSnapshot
import app.kyrn.shell.AppTheme
import app.kyrn.shell.BaseSendUiLogic
import app.kyrn.shell.ShellThemeFor
import app.kyrn.shell.TipAssetLogic
import app.kyrn.shell.TipChip
import app.kyrn.ui.kit.Avatar
import app.kyrn.ui.kit.KaspaInlineText
import app.kyrn.ui.kit.PrimaryButton
import app.kyrn.ui.kit.appendKaspaInline
import app.kyrn.ui.kit.kaspaInlineContent
import app.kyrn.ui.screens.common.RemoteImage
import app.kyrn.ui.screens.wallet.OfflineNote
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import java.math.BigDecimal
import java.math.BigInteger

enum class TipKind { TIP, SEND_IN_CHAT }

data class TipUiState(
    val kind: TipKind = TipKind.TIP,
    val name: String,
    val pubkey: String,
    val avatarUrl: String? = null,
    val address: String,
    val subtitle: String? = null,
    val eligibleAssets: List<AssetId> = listOf(AssetId.KAS),
    val selectedAsset: AssetId = AssetId.KAS,
    val baseAvailable: Boolean = true,
    val baseDisabledText: String? = null,
    val chips: List<TipChip> = emptyList(),
    val selectedChipIndex: Int? = null,
    val selectedAmount: String = "1",
    val customAmountOpen: Boolean = false,
    val customAmountText: String = "",
    val customAmountError: String? = null,
    val fee: String = "",
    val balance: String = "",
    val smallestTip: String = "",
    val enough: Boolean = true,
    val showAddFunds: Boolean = false,
    val blockText: String? = null,
    val blockIsError: Boolean = false,
    val failureText: String? = null,
    val confirmLabel: String? = null,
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
        val CHIPS = listOf("10", "30", "200")
    }
}

data class TipActions(
    val onSelectAsset: (AssetId) -> Unit = {},
    val onPickAmount: (String) -> Unit = {},
    val onPickChip: (TipChip) -> Unit = {},
    val onToggleCustomAmount: () -> Unit = {},
    val onCustomAmountChange: (String) -> Unit = {},
    val onConfirm: () -> Unit = {},
    val onAddKas: () -> Unit = {},
    val onAddFunds: () -> Unit = {},
    val onUseWalletApp: () -> Unit = {},
    val onFixRadio: () -> Unit = {}
)

@Composable
fun TipSheet(state: TipUiState, on: TipActions, modifier: Modifier = Modifier) {
    MultiAssetTipSheet(state = state, on = on, modifier = modifier)
}

@Composable
private fun MultiAssetTipSheet(state: TipUiState, on: TipActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val subtitle = state.subtitle
        ?: TipAssetLogic.recipientGetsLine(state.eligibleAssets.toSet()).ifEmpty { state.address }
    val hasBaseEligible = state.eligibleAssets.any { it != AssetId.KAS }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(
                pubkey = state.pubkey,
                name = state.name,
                size = 36.dp,
                picture = pictureFor(state.avatarUrl)
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = if (state.kind == TipKind.SEND_IN_CHAT) {
                        stringResource(R.string.l2_tip_send_to_title, state.name)
                    } else {
                        stringResource(R.string.l2_tip_title, state.name)
                    },
                    style = AppTheme.type.name,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = AppTheme.type.caption,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        val resolvedBaseDisabledText = if (!state.baseAvailable && hasBaseEligible) {
            when (val raw = state.baseDisabledText) {
                null -> stringResource(R.string.p5_wallet_not_available)
                app.kyrn.shell.BaseChatPayLogic.NEEDS_INTERNET_MESSAGE -> {
                    val hasUsdc = AssetId.USDC_BASE in state.eligibleAssets
                    val hasEth = AssetId.ETH_BASE in state.eligibleAssets
                    when {
                        hasUsdc && hasEth -> stringResource(R.string.l2_base_needs_internet)
                        hasUsdc -> stringResource(R.string.l2_usdc_needs_internet)
                        else -> stringResource(R.string.l2_eth_needs_internet)
                    }
                }
                else -> raw
            }
        } else {
            state.baseDisabledText
        }

        if (state.eligibleAssets.size > 1) {
            Spacer(Modifier.height(14.dp))
            TipAssetPill(
                eligibleAssets = state.eligibleAssets,
                selectedAsset = state.selectedAsset,
                baseAvailable = state.baseAvailable,
                disabledLabel = resolvedBaseDisabledText,
                onSelect = on.onSelectAsset
            )
        }

        if (!state.baseAvailable && hasBaseEligible && !resolvedBaseDisabledText.isNullOrBlank()) {
            Text(
                text = resolvedBaseDisabledText,
                style = AppTheme.type.caption,
                color = c.muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            )
        }

        Spacer(Modifier.height(14.dp))
        if (state.chips.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                state.chips.forEachIndexed { index, chip ->
                    TipAmountChip(
                        chip = chip,
                        selected = !state.customAmountOpen && state.selectedChipIndex == index,
                        onClick = { on.onPickChip(chip) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TipUiState.CHIPS.forEach { amount ->
                    AmountChip(
                        amount = amount,
                        selected = !state.customAmountOpen && amount == state.selectedAmount,
                        on = on,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .padding(top = 6.dp)
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable(role = Role.Button, onClick = on.onToggleCustomAmount)
                .padding(horizontal = 16.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = stringResource(R.string.p5_tip_other_amount),
                style = AppTheme.type.smallSemi,
                color = c.accent
            )
        }

        if (state.customAmountOpen) {
            CustomAmountField(
                value = state.customAmountText,
                assetSymbol = state.selectedAsset.symbol,
                errorText = state.customAmountError,
                onValueChange = on.onCustomAmountChange
            )
        }

        Box(
            Modifier
                .fillMaxWidth()
                .padding(top = 8.dp)
                .height(1.dp)
                .background(c.line)
        )
        Spacer(Modifier.height(4.dp))
        TipInfoRow(stringResource(R.string.l2_tip_fee), state.fee)
        val balanceValue = if (state.selectedAsset == AssetId.KAS && !state.balance.contains("\$KAS")) {
            stringResource(R.string.l2_amount_kas, state.balance)
        } else {
            state.balance
        }
        TipInfoRow(stringResource(R.string.p5_tip_you_have), balanceValue)

        if (state.selectedAsset == AssetId.KAS) {
            KasTipFooter(state = state, on = on)
        } else {
            BaseTipFooter(state = state, on = on)
        }
    }
}

@Composable
private fun KasTipFooter(state: TipUiState, on: TipActions) {
    val c = AppTheme.colors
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
            !state.confirmLabel.isNullOrBlank() -> state.confirmLabel
            state.kind == TipKind.SEND_IN_CHAT ->
                if (state.selectedAmount.isNotBlank()) stringResource(R.string.l2_tip_send_cta, state.selectedAmount)
                else "Send ${state.selectedAsset.symbol}"
            else -> stringResource(R.string.l2_tip_cta, state.selectedAmount)
        }
        if (state.sending) {
            SendingButtonRow(Modifier.padding(top = 14.dp))
        } else {
            PrimaryButton(
                text = ctaText,
                onClick = on.onConfirm,
                enabled = state.canConfirm,
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp)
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
    } else {
        NotEnoughBlock(state.selectedAmount, on)
    }
    if (state.smallestTip.isNotBlank()) {
        KaspaInlineText(
            stringResource(R.string.l2_tip_smallest, state.smallestTip),
            style = AppTheme.type.micro,
            color = c.muted,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
        )
    }
}

@Composable
private fun BaseTipFooter(state: TipUiState, on: TipActions) {
    val c = AppTheme.colors
    state.priorPaymentWarning?.let { prior ->
        Text(
            prior,
            style = AppTheme.type.captionSemi,
            color = c.warn,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
        )
    }
    val showFooterWarning = !state.warningText.isNullOrBlank() &&
        !(!state.baseAvailable && !state.baseDisabledText.isNullOrBlank() && state.warningText == state.baseDisabledText)
    if (showFooterWarning) {
        Text(
            state.warningText!!,
            style = AppTheme.type.caption,
            color = c.danger,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
        )
    }
    state.failureText?.let { err ->
        Text(
            err,
            style = AppTheme.type.caption,
            color = c.danger,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
        )
    }
    if (state.failureText == null && !state.blockText.isNullOrBlank()) {
        Text(
            text = state.blockText,
            style = AppTheme.type.caption,
            color = if (state.blockIsError) c.danger else c.muted,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
        )
    }
    if (state.showAddFunds) {
        FilledPill(
            label = stringResource(R.string.p5_tip_add_funds),
            onClick = on.onAddFunds,
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
        )
    }
    val isChat = state.kind == TipKind.SEND_IN_CHAT
    val ctaText = state.confirmLabel?.takeIf { it.isNotBlank() }
        ?: if (isChat) "Send ${state.selectedAsset.symbol}" else "Tip in ${state.selectedAsset.symbol}"
    if (state.sending) {
        SendingButtonRow(Modifier.padding(top = if (state.showAddFunds) 10.dp else 14.dp))
    } else {
        PrimaryButton(
            text = ctaText,
            onClick = on.onConfirm,
            enabled = state.canConfirm,
            modifier = Modifier.fillMaxWidth().padding(top = if (state.showAddFunds) 10.dp else 14.dp)
        )
    }
    if (!isChat) {
        Text(
            text = stringResource(R.string.p5_tip_base_receipt_note),
            style = AppTheme.type.micro,
            color = c.muted,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
        )
    }
}

@Composable
private fun TipAssetPill(
    eligibleAssets: List<AssetId>,
    selectedAsset: AssetId,
    baseAvailable: Boolean,
    disabledLabel: String? = null,
    onSelect: (AssetId) -> Unit
) {
    val c = AppTheme.colors
    val groupLabel = stringResource(R.string.p5_send_coin_group)
    val notAvailableLabel = disabledLabel ?: stringResource(R.string.p5_wallet_not_available)
    val outerShape = RoundedCornerShape(26.dp)
    val itemShape = RoundedCornerShape(22.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(outerShape)
            .background(c.bg, outerShape)
            .border(1.dp, c.line, outerShape)
            .padding(4.dp)
            .semantics { contentDescription = groupLabel },
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        eligibleAssets.forEach { asset ->
            val label = when (asset) {
                AssetId.KAS -> stringResource(R.string.p5_wallet_asset_kas_badge)
                AssetId.USDC_BASE -> stringResource(R.string.p5_wallet_asset_usdc_badge)
                AssetId.ETH_BASE -> stringResource(R.string.p5_wallet_asset_eth_badge)
            }
            val enabled = asset == AssetId.KAS || baseAvailable
            val isSelected = asset == selectedAsset && enabled
            val bgColor = if (isSelected) c.accent else Color.Transparent
            val textColor = when {
                isSelected -> c.onAccent
                enabled -> c.muted
                else -> c.muted.copy(alpha = 0.45f)
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(itemShape)
                    .background(bgColor, itemShape)
                    .semantics {
                        selected = isSelected
                        if (!enabled) {
                            stateDescription = notAvailableLabel
                        }
                    }
                    .clickable(role = Role.Tab) { onSelect(asset) },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    style = if (isSelected) AppTheme.type.bodyBold else AppTheme.type.bodySemi,
                    color = textColor,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun TipAmountChip(
    chip: TipChip,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(14.dp)
    val subText = if (chip.isRemembered) stringResource(R.string.p5_tip_last_time) else chip.subLabel
    Box(
        modifier
            .height(56.dp)
            .clip(shape)
            .background(if (selected) c.accentSoft else Color.Transparent, shape)
            .border(2.dp, if (selected) c.accent else c.line2, shape)
            .semantics { this.selected = selected }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = chip.label,
                style = AppTheme.type.name,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!subText.isNullOrEmpty()) {
                Text(
                    text = subText,
                    style = AppTheme.type.micro,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun CustomAmountField(
    value: String,
    assetSymbol: String,
    errorText: String?,
    onValueChange: (String) -> Unit
) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(14.dp)
    val borderColor = if (errorText != null) c.danger else c.accent
    val fieldLabel = stringResource(R.string.p5_tip_custom_amount_label, assetSymbol)
    Column(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(shape)
                .background(c.bg, shape)
                .border(1.dp, borderColor, shape)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    Text(
                        text = stringResource(R.string.p5_tip_custom_amount_placeholder),
                        style = AppTheme.type.body,
                        color = c.muted
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = AppTheme.type.body.copy(color = c.text),
                    cursorBrush = SolidColor(c.accent),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = fieldLabel }
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = assetSymbol,
                style = AppTheme.type.smallSemi,
                color = c.muted
            )
        }
        if (!errorText.isNullOrBlank()) {
            Text(
                text = errorText,
                style = AppTheme.type.caption,
                color = c.danger,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
            )
        }
    }
}

@Composable
private fun TipInfoRow(label: String, value: String) {
    val c = AppTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        KaspaInlineText(label, style = AppTheme.type.small, color = c.muted)
        KaspaInlineText(value, style = AppTheme.type.small, color = c.text)
    }
}

@Composable
private fun SendingButtonRow(modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Row(
        modifier
            .fillMaxWidth()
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
}

private fun pictureFor(url: String?): (@Composable () -> Unit)? {
    if (url == null) return null
    return { RemoteImage(url, null, Modifier.fillMaxSize()) }
}

@Composable
private fun firstTipText(amount: String): AnnotatedString {
    val c = AppTheme.colors
    val before = stringResource(R.string.l2_tip_first_before).trimEnd()
    val word = stringResource(R.string.l2_tip_word).trim()
    val after = stringResource(R.string.l2_tip_first_after, amount).trimStart()
    return buildAnnotatedString {
        append(before)
        append(' ')
        withStyle(SpanStyle(color = c.text, fontWeight = FontWeight.Bold)) {
            append(word)
        }
        append(' ')
        appendKaspaInline(after)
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

private const val PREVIEW_NOW_MS = 1_750_000_000_000L

private val previewFreshPrices = PriceSnapshot(
    kasUsd = BigDecimal("0.028"),
    ethUsd = BigDecimal("3000"),
    updatedAtMs = PREVIEW_NOW_MS - 10_000L
)

private val previewUsdcAllThree = TipUiState(
    kind = TipKind.TIP,
    name = "Maya Okafor",
    pubkey = "a".repeat(64),
    address = "",
    subtitle = "Gets KAS, USDC and ETH",
    eligibleAssets = listOf(AssetId.KAS, AssetId.USDC_BASE, AssetId.ETH_BASE),
    selectedAsset = AssetId.USDC_BASE,
    chips = TipAssetLogic.tipChips(
        asset = AssetId.USDC_BASE,
        remembered = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(2_000_000L)),
        prices = previewFreshPrices,
        nowMs = PREVIEW_NOW_MS
    ),
    selectedChipIndex = 0,
    fee = "about $0.01 in ETH",
    balance = "24.00 USDC",
    confirmLabel = "Tip $2 in USDC",
    canConfirm = true
)

private val previewEthFresh = TipUiState(
    kind = TipKind.TIP,
    name = "Maya Okafor",
    pubkey = "a".repeat(64),
    address = "",
    subtitle = "Gets KAS, USDC and ETH",
    eligibleAssets = listOf(AssetId.KAS, AssetId.USDC_BASE, AssetId.ETH_BASE),
    selectedAsset = AssetId.ETH_BASE,
    chips = TipAssetLogic.tipChips(
        asset = AssetId.ETH_BASE,
        remembered = null,
        prices = previewFreshPrices,
        nowMs = PREVIEW_NOW_MS
    ),
    selectedChipIndex = 1,
    fee = "about $0.01 in ETH",
    balance = "0.015 ETH",
    confirmLabel = "Tip $1 in ETH",
    canConfirm = true
)

private val previewBaseOnly = TipUiState(
    kind = TipKind.TIP,
    name = "Lina Park",
    pubkey = "b".repeat(64),
    address = "",
    subtitle = "Gets USDC and ETH",
    eligibleAssets = listOf(AssetId.USDC_BASE, AssetId.ETH_BASE),
    selectedAsset = AssetId.USDC_BASE,
    chips = TipAssetLogic.tipChips(
        asset = AssetId.USDC_BASE,
        remembered = null,
        prices = previewFreshPrices,
        nowMs = PREVIEW_NOW_MS
    ),
    selectedChipIndex = 1,
    fee = "about $0.01 in ETH",
    balance = "12.50 USDC",
    confirmLabel = "Tip $1 in USDC",
    canConfirm = true
)

private val previewCustomOpen = previewUsdcAllThree.copy(
    customAmountOpen = true,
    customAmountText = "30.00",
    customAmountError = TipAssetLogic.MORE_THAN_YOU_HAVE_MESSAGE,
    confirmLabel = "Tip $30 in USDC",
    canConfirm = false
)

private val previewStalePrice = TipUiState(
    kind = TipKind.TIP,
    name = "Maya Okafor",
    pubkey = "a".repeat(64),
    address = "",
    subtitle = "Gets KAS, USDC and ETH",
    eligibleAssets = listOf(AssetId.KAS, AssetId.USDC_BASE, AssetId.ETH_BASE),
    selectedAsset = AssetId.ETH_BASE,
    chips = TipAssetLogic.tipChips(
        asset = AssetId.ETH_BASE,
        remembered = null,
        prices = PriceSnapshot(),
        nowMs = PREVIEW_NOW_MS
    ),
    selectedChipIndex = 1,
    fee = "about 0.000004 ETH",
    balance = "0.015 ETH",
    confirmLabel = "Tip 0.0004 ETH",
    canConfirm = true
)

private val previewBaseInsufficient = previewUsdcAllThree.copy(
    balance = "0.50 USDC",
    blockText = BaseSendUiLogic.BLOCK_INSUFFICIENT_BALANCE,
    blockIsError = true,
    showAddFunds = true,
    canConfirm = false
)

private val previewFeesTooHigh = previewUsdcAllThree.copy(
    blockText = BaseConstants.FEES_TOO_HIGH_MESSAGE,
    blockIsError = true,
    canConfirm = false
)

private val previewBaseUnavailable = TipUiState(
    kind = TipKind.TIP,
    name = "Maya Okafor",
    pubkey = "a".repeat(64),
    address = "",
    subtitle = "Gets KAS, USDC and ETH",
    eligibleAssets = listOf(AssetId.KAS, AssetId.USDC_BASE, AssetId.ETH_BASE),
    selectedAsset = AssetId.KAS,
    baseAvailable = false,
    chips = TipAssetLogic.tipChips(
        asset = AssetId.KAS,
        remembered = null,
        prices = previewFreshPrices,
        nowMs = PREVIEW_NOW_MS
    ),
    selectedChipIndex = 1,
    selectedAmount = "30",
    fee = "0.002 \$KAS",
    balance = "42.50 \$KAS",
    smallestTip = "0.2",
    confirmLabel = "Tip $0.84 in KAS",
    canConfirm = true
)

private val previewSending = previewUsdcAllThree.copy(
    sending = true,
    canConfirm = false
)

private val tipKasNormal = TipUiState(
    kind = TipKind.TIP,
    name = "Ana Lee",
    pubkey = "c".repeat(64),
    address = "kaspa:qrx7w3n0ze5k8h2v6l4c9tq3pd0mxa7y2cg9fd2m4",
    subtitle = "Gets KAS",
    eligibleAssets = listOf(AssetId.KAS),
    selectedAsset = AssetId.KAS,
    chips = TipAssetLogic.tipChips(
        asset = AssetId.KAS,
        remembered = null,
        prices = previewFreshPrices,
        nowMs = PREVIEW_NOW_MS
    ),
    selectedChipIndex = 1,
    selectedAmount = "30",
    fee = "0.002 \$KAS",
    balance = "42.50 \$KAS",
    smallestTip = "0.2",
    confirmLabel = "Tip $0.84 in KAS"
)

@Preview(name = "1. USDC all 3 coins · light", showBackground = true, heightDp = 560)
@Composable
private fun TipUsdcAllLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { TipSheet(previewUsdcAllThree, TipActions()) }
}

@Preview(name = "1. USDC all 3 coins · dark", showBackground = true, heightDp = 560)
@Composable
private fun TipUsdcAllDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { TipSheet(previewUsdcAllThree, TipActions()) }
}

@Preview(name = "2. ETH fresh price · light", showBackground = true, heightDp = 560)
@Composable
private fun TipEthFreshLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { TipSheet(previewEthFresh, TipActions()) }
}

@Preview(name = "2. ETH fresh price · dark", showBackground = true, heightDp = 560)
@Composable
private fun TipEthFreshDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { TipSheet(previewEthFresh, TipActions()) }
}

@Preview(name = "3. Base-only recipient · light", showBackground = true, heightDp = 560)
@Composable
private fun TipBaseOnlyLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { TipSheet(previewBaseOnly, TipActions()) }
}

@Preview(name = "3. Base-only recipient · dark", showBackground = true, heightDp = 560)
@Composable
private fun TipBaseOnlyDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { TipSheet(previewBaseOnly, TipActions()) }
}

@Preview(name = "4. Custom amount open · light", showBackground = true, heightDp = 640)
@Composable
private fun TipCustomLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { TipSheet(previewCustomOpen, TipActions()) }
}

@Preview(name = "4. Custom amount open · dark", showBackground = true, heightDp = 640)
@Composable
private fun TipCustomDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { TipSheet(previewCustomOpen, TipActions()) }
}

@Preview(name = "5. Stale price ETH · light", showBackground = true, heightDp = 560)
@Composable
private fun TipStaleLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { TipSheet(previewStalePrice, TipActions()) }
}

@Preview(name = "5. Stale price ETH · dark", showBackground = true, heightDp = 560)
@Composable
private fun TipStaleDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { TipSheet(previewStalePrice, TipActions()) }
}

@Preview(name = "6. Insufficient balance Add funds · light", showBackground = true, heightDp = 640)
@Composable
private fun TipShortBaseLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { TipSheet(previewBaseInsufficient, TipActions()) }
}

@Preview(name = "6. Insufficient balance Add funds · dark", showBackground = true, heightDp = 640)
@Composable
private fun TipShortBaseDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { TipSheet(previewBaseInsufficient, TipActions()) }
}

@Preview(name = "7. Fees too high · light", showBackground = true, heightDp = 580)
@Composable
private fun TipFeesHighLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { TipSheet(previewFeesTooHigh, TipActions()) }
}

@Preview(name = "7. Fees too high · dark", showBackground = true, heightDp = 580)
@Composable
private fun TipFeesHighDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { TipSheet(previewFeesTooHigh, TipActions()) }
}

@Preview(name = "8. Base unavailable · light", showBackground = true, heightDp = 600)
@Composable
private fun TipBaseUnavailableLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { TipSheet(previewBaseUnavailable, TipActions()) }
}

@Preview(name = "8. Base unavailable · dark", showBackground = true, heightDp = 600)
@Composable
private fun TipBaseUnavailableDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { TipSheet(previewBaseUnavailable, TipActions()) }
}

@Preview(name = "9. Sending · light", showBackground = true, heightDp = 560)
@Composable
private fun TipSendingLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { TipSheet(previewSending, TipActions()) }
}

@Preview(name = "9. Sending · dark", showBackground = true, heightDp = 560)
@Composable
private fun TipSendingDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { TipSheet(previewSending, TipActions()) }
}

@Preview(name = "KAS only normal · light", showBackground = true, heightDp = 560)
@Composable
private fun TipKasNormalLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { TipSheet(tipKasNormal, TipActions()) }
}

@Preview(name = "KAS only normal · dark", showBackground = true, heightDp = 560)
@Composable
private fun TipKasNormalDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { TipSheet(tipKasNormal, TipActions()) }
}

@Preview(name = "KAS not enough · dark", showBackground = true, heightDp = 560)
@Composable
private fun TipKasShortDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        TipSheet(tipKasNormal.copy(selectedAmount = "200", balance = "3.00 \$KAS", enough = false), TipActions())
    }
}

private val previewChatUsdc = previewUsdcAllThree.copy(
    kind = TipKind.SEND_IN_CHAT,
    name = "Ana Lee",
    subtitle = null,
    confirmLabel = "Send \$2 in USDC"
)

private val previewChatKasWithBase = TipUiState(
    kind = TipKind.SEND_IN_CHAT,
    name = "Ana Lee",
    pubkey = "c".repeat(64),
    address = "kaspa:qrx7…d2m4",
    eligibleAssets = listOf(AssetId.KAS, AssetId.USDC_BASE, AssetId.ETH_BASE),
    selectedAsset = AssetId.KAS,
    chips = TipAssetLogic.tipChips(
        asset = AssetId.KAS,
        remembered = null,
        prices = previewFreshPrices,
        nowMs = PREVIEW_NOW_MS
    ),
    selectedChipIndex = 1,
    selectedAmount = "30",
    fee = "0.002 \$KAS",
    balance = "42.50 \$KAS",
    smallestTip = "0.2",
    confirmLabel = "Send \$0.84 in KAS"
)

@Preview(name = "Send in chat, coins offered · light", showBackground = true, heightDp = 640)
@Composable
private fun TipChatCoinsLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        TipSheet(previewChatKasWithBase, TipActions())
    }
}

@Preview(name = "Send in chat, coins offered · dark", showBackground = true, heightDp = 640)
@Composable
private fun TipChatCoinsDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        TipSheet(previewChatKasWithBase, TipActions())
    }
}

@Preview(name = "Send in chat, Base offline · light", showBackground = true, heightDp = 640)
@Composable
private fun TipChatBaseOfflineLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        TipSheet(previewChatKasWithBase.copy(baseAvailable = false, baseDisabledText = "Needs internet"), TipActions())
    }
}

@Preview(name = "Send in chat, Base offline · dark", showBackground = true, heightDp = 640)
@Composable
private fun TipChatBaseOfflineDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        TipSheet(previewChatKasWithBase.copy(baseAvailable = false, baseDisabledText = "Needs internet"), TipActions())
    }
}

@Preview(name = "Send in chat with USDC · light", showBackground = true, heightDp = 640)
@Composable
private fun TipChatUsdcLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        TipSheet(previewChatUsdc, TipActions())
    }
}

@Preview(name = "Send in chat with USDC · dark", showBackground = true, heightDp = 640)
@Composable
private fun TipChatUsdcDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        TipSheet(previewChatUsdc, TipActions())
    }
}

@Preview(name = "Send in chat offline · dark", showBackground = true, heightDp = 560)
@Composable
private fun TipChatOfflineDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        TipSheet(
            TipUiState(
                kind = TipKind.SEND_IN_CHAT,
                name = "Ana Lee",
                pubkey = "c".repeat(64),
                address = "kaspa:qrx7…d2m4",
                chips = TipAssetLogic.tipChips(
                    asset = AssetId.KAS,
                    remembered = null,
                    prices = PriceSnapshot(),
                    nowMs = PREVIEW_NOW_MS
                ),
                selectedChipIndex = 1,
                selectedAmount = "30",
                fee = "0.002 \$KAS",
                balance = "42.50 \$KAS",
                smallestTip = "0.2",
                confirmLabel = "Send 30 \$KAS",
                offline = OfflineNote.BLUETOOTH_OFF
            ),
            TipActions()
        )
    }
}
