package app.kyrn.ui.screens.wallet

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kyrn.R
import app.kyrn.base.BaseConstants
import app.kyrn.base.PriceSnapshot
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.shell.TipAssetLogic
import app.kyrn.shell.TipChip
import app.kyrn.ui.kit.Avatar
import app.kyrn.ui.kit.BackButton
import app.kyrn.ui.kit.IconButton48
import app.kyrn.ui.kit.KaspaInlineText
import app.kyrn.ui.kit.PrimaryButton
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.common.RemoteImage
import app.kyrn.wallet.AssetId

data class SendRecent(val pubkey: String, val name: String, val shortName: String, val avatarUrl: String? = null)

data class BaseSendUiState(
    val toText: String = "",
    val recipientError: String? = null,
    val amountText: String = "",
    val isMaxSelected: Boolean = false,
    val assetSymbol: String = "USDC",
    val amountSubline: String = "",
    val networkFeeText: String = "",
    val ethForFeesText: String = "",
    val lowEthWarning: Boolean = false,
    val lowEthBody: String? = null,
    val showHowToGetEth: Boolean = false,
    val blockText: String? = null,
    val blockIsError: Boolean = false,
    val blockIsHighFee: Boolean = false,
    val reviewEnabled: Boolean = false
)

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
    val highNetworkFee: Boolean = false,
    val selectedAsset: AssetId = AssetId.USDC_BASE,
    val kasPresetChips: List<TipChip> = TipAssetLogic.tipChips(AssetId.KAS, null, PriceSnapshot(), 0L),
    val baseEnabled: Boolean = true,
    val baseState: BaseSendUiState = BaseSendUiState()
)

data class SendActions(
    val onToChange: (String) -> Unit = {},
    val onScan: () -> Unit = {},
    val onPickRecent: (String) -> Unit = {},
    val onAmountChange: (String) -> Unit = {},
    val onPickKasPreset: (TipChip) -> Unit = {},
    val onKasMax: () -> Unit = {},
    val onReview: () -> Unit = {},
    val onBack: () -> Unit = {},
    val onSelectAsset: (AssetId) -> Unit = {},
    val onBaseToChange: (String) -> Unit = {},
    val onBaseClearTo: () -> Unit = {},
    val onBaseAmountChange: (String) -> Unit = {},
    val onBaseMax: () -> Unit = {},
    val onHowToGetEth: () -> Unit = {}
)

@Composable
fun SendScreen(state: SendUiState, on: SendActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val isKas = state.selectedAsset == AssetId.KAS
    val reviewEnabled = if (isKas) state.reviewEnabled else state.baseState.reviewEnabled

    Column(modifier = modifier.fillMaxSize().background(c.bg)) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BackButton(stringResource(R.string.l2_back), on.onBack)
            Text(stringResource(R.string.p5_send_title), style = AppTheme.type.title3, color = c.text)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            SendAssetPill(
                selectedAsset = state.selectedAsset,
                baseEnabled = state.baseEnabled,
                onSelect = on.onSelectAsset
            )
            if (isKas) {
                KasSendContent(state = state, on = on)
            } else {
                BaseSendContent(state = state.baseState, on = on)
            }
        }
        PrimaryButton(
            text = stringResource(R.string.l2_send_review),
            onClick = on.onReview,
            enabled = reviewEnabled,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 18.dp)
        )
    }
}

@Composable
private fun SendAssetPill(
    selectedAsset: AssetId,
    baseEnabled: Boolean,
    onSelect: (AssetId) -> Unit
) {
    val c = AppTheme.colors
    val groupLabel = stringResource(R.string.p5_send_coin_group)
    val notAvailableLabel = stringResource(R.string.p5_wallet_not_available)
    val outerShape = RoundedCornerShape(28.dp)
    val itemShape = RoundedCornerShape(24.dp)
    val items = listOf(
        AssetId.USDC_BASE to stringResource(R.string.p5_wallet_asset_usdc_badge),
        AssetId.KAS to stringResource(R.string.p5_wallet_asset_kas_badge),
        AssetId.ETH_BASE to stringResource(R.string.p5_wallet_asset_eth_badge)
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(outerShape)
            .background(c.surface, outerShape)
            .border(1.dp, c.line, outerShape)
            .padding(4.dp)
            .semantics { contentDescription = groupLabel },
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        items.forEach { (asset, label) ->
            val isSelected = asset == selectedAsset
            val enabled = asset == AssetId.KAS || baseEnabled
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KasSendContent(state: SendUiState, on: SendActions) {
    val c = AppTheme.colors
    Column(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.l2_send_to), style = AppTheme.type.captionSemi, color = c.muted)
        val fieldShape = RoundedCornerShape(14.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)
                .heightIn(min = 52.dp)
                .clip(fieldShape)
                .background(c.surface, fieldShape)
                .border(1.dp, c.line2, fieldShape)
                .padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicTextField(
                value = state.toText,
                onValueChange = on.onToChange,
                singleLine = true,
                textStyle = AppTheme.type.body.copy(color = c.text),
                cursorBrush = SolidColor(c.accent),
                modifier = Modifier.weight(1f).padding(vertical = 12.dp),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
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
            if (state.toText.isNotEmpty()) {
                IconButton48(
                    icon = AppIcons.Close,
                    contentDescription = stringResource(R.string.clear),
                    onClick = { on.onToChange("") },
                    tint = c.muted,
                    iconSize = 18.dp
                )
            }
            IconButton48(
                icon = AppIcons.Scan,
                contentDescription = stringResource(R.string.l2_send_scan),
                onClick = on.onScan,
                tint = c.text,
                iconSize = 20.dp
            )
        }
        if (state.recents.isNotEmpty()) {
            FlowRow(
                Modifier.fillMaxWidth().padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                state.recents.forEach { r ->
                    val recentShape = RoundedCornerShape(24.dp)
                    Row(
                        Modifier
                            .heightIn(min = 48.dp)
                            .clip(recentShape)
                            .border(1.dp, c.line2, recentShape)
                            .clickable(role = Role.Button) { on.onPickRecent(r.pubkey) }
                            .padding(start = 8.dp, end = 14.dp, top = 6.dp, bottom = 6.dp),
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
        }
        Text(
            stringResource(R.string.l2_send_amount),
            style = AppTheme.type.captionSemi,
            color = c.muted,
            modifier = Modifier.padding(top = 24.dp)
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
            Text(
                text = AssetId.KAS.symbol,
                style = AppTheme.type.title2.copy(fontWeight = FontWeight.SemiBold),
                color = c.muted,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(bottom = 8.dp)
            )
        }
        Box(Modifier.fillMaxWidth().height(2.dp).background(c.accent))
        Row(
            Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            state.kasPresetChips.forEach { chip ->
                KasPresetChip(
                    label = chip.label,
                    subLabel = chip.subLabel,
                    onClick = { on.onPickKasPreset(chip) },
                    modifier = Modifier.weight(1f)
                )
            }
            KasPresetChip(
                label = stringResource(R.string.l2_send_chip_max),
                subLabel = null,
                onClick = on.onKasMax,
                modifier = Modifier.weight(1f)
            )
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
}

@Composable
private fun BaseSendContent(state: BaseSendUiState, on: SendActions) {
    val c = AppTheme.colors
    val fieldShape = RoundedCornerShape(14.dp)
    val fieldBorder = if (state.recipientError != null) c.danger else c.line2

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = stringResource(R.string.l2_send_to),
            style = AppTheme.type.caption,
            color = c.muted
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .clip(fieldShape)
                .background(c.surface, fieldShape)
                .border(1.dp, fieldBorder, fieldShape)
                .padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicTextField(
                value = state.toText,
                onValueChange = on.onBaseToChange,
                singleLine = true,
                textStyle = AppTheme.type.body.copy(color = c.text),
                cursorBrush = SolidColor(c.accent),
                modifier = Modifier.weight(1f).padding(vertical = 12.dp),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (state.toText.isEmpty()) {
                            Text(
                                text = stringResource(R.string.p5_send_base_to_placeholder),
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
            if (state.toText.isNotEmpty()) {
                IconButton48(
                    icon = AppIcons.Close,
                    contentDescription = stringResource(R.string.clear),
                    onClick = on.onBaseClearTo,
                    tint = c.muted,
                    iconSize = 18.dp
                )
            }
            IconButton48(
                icon = AppIcons.Scan,
                contentDescription = stringResource(R.string.l2_send_scan),
                onClick = on.onScan,
                tint = c.text,
                iconSize = 20.dp
            )
        }
        Text(
            text = stringResource(R.string.p5_send_base_to_hint),
            style = AppTheme.type.micro,
            color = c.muted
        )
        state.recipientError?.let { error ->
            Text(
                text = error,
                style = AppTheme.type.caption,
                color = c.danger
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp, bottom = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        BasicTextField(
            value = state.amountText,
            onValueChange = on.onBaseAmountChange,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            textStyle = AppTheme.type.display.copy(
                fontSize = 44.sp,
                letterSpacing = (-0.88).sp,
                color = c.text,
                textAlign = TextAlign.Center
            ),
            cursorBrush = SolidColor(c.accent),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp),
            decorationBox = { inner ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.Bottom
                ) {
                    Box(
                        modifier = Modifier.weight(1f, fill = false),
                        contentAlignment = Alignment.Center
                    ) {
                        if (state.amountText.isEmpty()) {
                            Text(
                                text = "0",
                                style = AppTheme.type.display.copy(
                                    fontSize = 44.sp,
                                    letterSpacing = (-0.88).sp
                                ),
                                color = c.muted,
                                maxLines = 1
                            )
                        }
                        inner()
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = state.assetSymbol,
                        style = AppTheme.type.title2.copy(fontWeight = FontWeight.SemiBold),
                        color = c.muted,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                }
            }
        )
        if (state.amountSubline.isNotEmpty()) {
            Text(
                text = state.amountSubline,
                style = AppTheme.type.small,
                color = c.muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        val maxShape = RoundedCornerShape(24.dp)
        val maxBg = if (state.isMaxSelected) c.accentSoft else Color.Transparent
        val maxBorder = if (state.isMaxSelected) c.accent else c.line2
        Box(
            modifier = Modifier
                .padding(top = 8.dp)
                .heightIn(min = 48.dp)
                .widthIn(min = 72.dp)
                .clip(maxShape)
                .clickable(role = Role.Button, onClick = on.onBaseMax),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .widthIn(min = 64.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(maxBg, RoundedCornerShape(18.dp))
                    .border(1.dp, maxBorder, RoundedCornerShape(18.dp))
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.l2_send_chip_max),
                    style = AppTheme.type.smallSemi,
                    color = if (state.isMaxSelected) c.accent else c.text
                )
            }
        }
    }

    val cardShape = RoundedCornerShape(18.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(c.surface, cardShape)
            .border(1.dp, c.line, cardShape)
            .padding(horizontal = 14.dp, vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 11.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.l2_send_fee),
                style = AppTheme.type.small,
                color = c.muted
            )
            Text(
                text = state.networkFeeText,
                style = AppTheme.type.small,
                color = c.text,
                textAlign = TextAlign.End,
                modifier = Modifier.padding(start = 12.dp)
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 11.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.base_send_eth_for_fees),
                style = AppTheme.type.small,
                color = c.muted
            )
            Text(
                text = state.ethForFeesText,
                style = AppTheme.type.small,
                color = c.text,
                textAlign = TextAlign.End,
                modifier = Modifier.padding(start = 12.dp)
            )
        }
    }

    state.blockText?.let { block ->
        Text(
            text = block,
            style = if (state.blockIsHighFee) AppTheme.type.captionSemi else AppTheme.type.caption,
            color = if (state.blockIsError) c.danger else c.muted,
            modifier = Modifier.fillMaxWidth()
        )
    }

    if (state.lowEthWarning) {
        val warnShape = RoundedCornerShape(14.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(warnShape)
                .background(c.warn.copy(alpha = 0.10f), warnShape)
                .border(1.dp, c.warn.copy(alpha = 0.35f), warnShape)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = stringResource(R.string.p5_send_base_low_eth_title),
                style = AppTheme.type.smallSemi,
                color = c.warn
            )
            state.lowEthBody?.let { body ->
                Text(
                    text = body,
                    style = AppTheme.type.caption,
                    color = c.text
                )
            }
            Box(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button, onClick = on.onHowToGetEth),
                contentAlignment = Alignment.CenterStart
            ) {
                Text(
                    text = stringResource(R.string.p5_send_base_how_to_get_eth),
                    style = AppTheme.type.captionSemi,
                    color = c.text,
                    textDecoration = TextDecoration.Underline
                )
            }
        }
    } else if (state.showHowToGetEth) {
        Box(
            modifier = Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button, onClick = on.onHowToGetEth),
            contentAlignment = Alignment.CenterStart
        ) {
            Text(
                text = stringResource(R.string.p5_send_base_how_to_get_eth),
                style = AppTheme.type.captionSemi,
                color = c.text,
                textDecoration = TextDecoration.Underline
            )
        }
    }
}

private fun pictureFor(url: String?): (@Composable () -> Unit)? {
    if (url == null) return null
    return { RemoteImage(url, null, Modifier.fillMaxSize()) }
}

@Composable
private fun KasPresetChip(
    label: String,
    subLabel: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier
            .height(52.dp)
            .clip(shape)
            .border(1.dp, c.line2, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = label,
                style = AppTheme.type.smallSemi,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!subLabel.isNullOrEmpty()) {
                Text(
                    text = subLabel,
                    style = AppTheme.type.micro,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private val recents = listOf(
    SendRecent("a".repeat(64), "Ana Lee", "Ana"),
    SendRecent("b".repeat(64), "Ben Okoro", "Ben"),
    SendRecent("c".repeat(64), "Cam Diaz", "Cam")
)

private const val SAMPLE_BASE_RECIPIENT = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"

private val sampleBaseEmpty = SendUiState(
    selectedAsset = AssetId.USDC_BASE,
    baseState = BaseSendUiState(
        assetSymbol = "USDC",
        amountSubline = "you have 24.00 USDC",
        networkFeeText = "about \$0.01",
        ethForFeesText = "0.0042 ETH \u00B7 \$14.70",
        reviewEnabled = false
    )
)

private val sampleUsdcFilled = SendUiState(
    selectedAsset = AssetId.USDC_BASE,
    baseState = BaseSendUiState(
        toText = SAMPLE_BASE_RECIPIENT,
        amountText = "10.00",
        assetSymbol = "USDC",
        amountSubline = "\$10.00 \u00B7 you have 24.00 USDC",
        networkFeeText = "about \$0.01",
        ethForFeesText = "0.0042 ETH \u00B7 \$14.70",
        reviewEnabled = true
    )
)

private val sampleUsdcLowEth = SendUiState(
    selectedAsset = AssetId.USDC_BASE,
    baseState = BaseSendUiState(
        toText = SAMPLE_BASE_RECIPIENT,
        amountText = "10.00",
        assetSymbol = "USDC",
        amountSubline = "\$10.00 \u00B7 you have 24.00 USDC",
        networkFeeText = "about \$0.01",
        ethForFeesText = "0.000018 ETH \u00B7 \$0.06",
        lowEthWarning = true,
        lowEthBody = "Enough for about 2 more USDC payments. Base fees are paid in ETH.",
        showHowToGetEth = true,
        reviewEnabled = true
    )
)

private val sampleFeesTooHigh = SendUiState(
    selectedAsset = AssetId.USDC_BASE,
    baseState = BaseSendUiState(
        toText = SAMPLE_BASE_RECIPIENT,
        amountText = "10.00",
        assetSymbol = "USDC",
        amountSubline = "\$10.00 \u00B7 you have 24.00 USDC",
        networkFeeText = "about \$0.45",
        ethForFeesText = "0.0042 ETH \u00B7 \$14.70",
        blockText = BaseConstants.FEES_TOO_HIGH_MESSAGE,
        blockIsError = true,
        blockIsHighFee = true,
        reviewEnabled = false
    )
)

private val sampleInvalidRecipient = SendUiState(
    selectedAsset = AssetId.USDC_BASE,
    baseState = BaseSendUiState(
        toText = BaseConstants.USDC_CONTRACT,
        recipientError = "This is the USDC contract, not a wallet address.",
        amountText = "10.00",
        assetSymbol = "USDC",
        amountSubline = "\$10.00 \u00B7 you have 24.00 USDC",
        networkFeeText = "about \$0.01",
        ethForFeesText = "0.0042 ETH \u00B7 \$14.70",
        reviewEnabled = false
    )
)

private val sampleEthMax = SendUiState(
    selectedAsset = AssetId.ETH_BASE,
    baseState = BaseSendUiState(
        toText = SAMPLE_BASE_RECIPIENT,
        amountText = "0.00417",
        isMaxSelected = true,
        assetSymbol = "ETH",
        amountSubline = "\$12.51 \u00B7 you have 0.0042 ETH",
        networkFeeText = "<\$0.01",
        ethForFeesText = "0.0042 ETH \u00B7 \$12.60",
        reviewEnabled = true
    )
)

@Preview(name = "Send KAS empty, light", showBackground = true, heightDp = 720)
@Composable
private fun SendEmptyLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        SendScreen(SendUiState(recents = recents, fee = "0.002 \$KAS", balance = "42.50"), SendActions())
    }
}

@Preview(name = "Send KAS empty, dark", showBackground = true, heightDp = 720)
@Composable
private fun SendEmptyDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        SendScreen(SendUiState(recents = recents, fee = "0.002 \$KAS", balance = "42.50"), SendActions())
    }
}

@Preview(name = "Send KAS filled, light", showBackground = true, heightDp = 720)
@Composable
private fun SendFilledLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        SendScreen(
            SendUiState(toText = "Ana Lee", recents = recents, amountText = "5", fee = "0.002 \$KAS", balance = "42.50", reviewEnabled = true),
            SendActions()
        )
    }
}

@Preview(name = "Send KAS not enough, dark", showBackground = true, heightDp = 720)
@Composable
private fun SendShortDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        SendScreen(
            SendUiState(toText = "Ana Lee", recents = recents, amountText = "50", fee = "0.002 \$KAS", balance = "42.50", insufficient = true),
            SendActions()
        )
    }
}

@Preview(name = "Base send empty, light", showBackground = true, heightDp = 760)
@Composable
private fun BaseSendEmptyLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { SendScreen(sampleBaseEmpty, SendActions()) }
}

@Preview(name = "Base send empty, dark", showBackground = true, heightDp = 760)
@Composable
private fun BaseSendEmptyDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { SendScreen(sampleBaseEmpty, SendActions()) }
}

@Preview(name = "USDC filled with fee, light", showBackground = true, heightDp = 760)
@Composable
private fun BaseSendUsdcFilledLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { SendScreen(sampleUsdcFilled, SendActions()) }
}

@Preview(name = "USDC filled with fee, dark", showBackground = true, heightDp = 760)
@Composable
private fun BaseSendUsdcFilledDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { SendScreen(sampleUsdcFilled, SendActions()) }
}

@Preview(name = "Base send low ETH, light", showBackground = true, heightDp = 820)
@Composable
private fun BaseSendLowEthLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { SendScreen(sampleUsdcLowEth, SendActions()) }
}

@Preview(name = "Base send low ETH, dark", showBackground = true, heightDp = 820)
@Composable
private fun BaseSendLowEthDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { SendScreen(sampleUsdcLowEth, SendActions()) }
}

@Preview(name = "Base send fees too high, light", showBackground = true, heightDp = 760)
@Composable
private fun BaseSendFeesTooHighLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { SendScreen(sampleFeesTooHigh, SendActions()) }
}

@Preview(name = "Base send fees too high, dark", showBackground = true, heightDp = 760)
@Composable
private fun BaseSendFeesTooHighDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { SendScreen(sampleFeesTooHigh, SendActions()) }
}

@Preview(name = "Base send invalid recipient, light", showBackground = true, heightDp = 760)
@Composable
private fun BaseSendInvalidRecipientLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { SendScreen(sampleInvalidRecipient, SendActions()) }
}

@Preview(name = "Base send invalid recipient, dark", showBackground = true, heightDp = 760)
@Composable
private fun BaseSendInvalidRecipientDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { SendScreen(sampleInvalidRecipient, SendActions()) }
}

@Preview(name = "ETH send with Max, light", showBackground = true, heightDp = 760)
@Composable
private fun BaseSendEthMaxLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { SendScreen(sampleEthMax, SendActions()) }
}

@Preview(name = "ETH send with Max, dark", showBackground = true, heightDp = 760)
@Composable
private fun BaseSendEthMaxDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { SendScreen(sampleEthMax, SendActions()) }
}
