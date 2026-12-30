package app.kyrn.ui.screens.wallet

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.KaspaInlineText
import app.kyrn.ui.kit.icons.AppIcons

enum class ReceiveNetwork { KAS, BASE }

data class ReceiveUiState(
    val address: String,
    val qr: ImageBitmap? = null,
    val network: ReceiveNetwork = ReceiveNetwork.BASE,
    val showNetworkPicker: Boolean = false,
    val unavailable: Boolean = false,
    val showFundWithOtherCoin: Boolean = false,
    val showFiatHint: Boolean = false
)

data class ReceiveActions(
    val onCopy: () -> Unit = {},
    val onShare: () -> Unit = {},
    val onSelectNetwork: (ReceiveNetwork) -> Unit = {},
    val onFundWithOtherCoin: () -> Unit = {}
)

@Composable
fun ReceiveSheet(state: ReceiveUiState, on: ReceiveActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val isBase = state.network == ReceiveNetwork.BASE
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (state.showNetworkPicker) {
            ReceiveNetworkPills(
                selected = state.network,
                onSelect = on.onSelectNetwork,
                modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp)
            )
        }
        if (isBase) {
            Text(
                stringResource(R.string.p5_wallet_receive_base_title),
                style = AppTheme.type.title2,
                color = c.text
            )
        } else {
            KaspaInlineText(
                stringResource(R.string.l2_receive_title),
                style = AppTheme.type.title2,
                color = c.text
            )
        }
        if (state.unavailable || state.address.isBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 18.dp, bottom = 6.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(c.bg)
                    .border(1.dp, c.line, RoundedCornerShape(16.dp))
                    .padding(horizontal = 20.dp, vertical = 28.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.p5_wallet_not_available),
                    style = AppTheme.type.body,
                    color = c.muted,
                    textAlign = TextAlign.Center
                )
            }
            return
        }
        Box(
            Modifier
                .padding(top = 16.dp)
                .size(216.dp)
                .background(Color.White, RoundedCornerShape(20.dp))
                .padding(14.dp),
            contentAlignment = Alignment.Center
        ) {
            val qr = state.qr
            if (qr != null) {
                Image(
                    bitmap = qr,
                    contentDescription = stringResource(
                        if (isBase) R.string.p5_wallet_receive_base_qr else R.string.l2_receive_qr
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                QrPlaceholder()
            }
        }
        Text(
            state.address,
            style = AppTheme.type.caption.copy(fontFamily = FontFamily.Monospace),
            color = c.text,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 300.dp).padding(top = 14.dp)
        )
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            PillAction(
                label = stringResource(R.string.l2_receive_copy),
                icon = AppIcons.Copy,
                filled = true,
                onClick = on.onCopy,
                modifier = Modifier.weight(1f)
            )
            PillAction(
                label = stringResource(R.string.l2_receive_share),
                icon = AppIcons.Share,
                filled = false,
                onClick = on.onShare,
                modifier = Modifier.weight(1f)
            )
        }
        if (state.showFundWithOtherCoin) {
            PillAction(
                label = stringResource(R.string.p5_wallet_fund_other_coin),
                icon = AppIcons.Swap,
                filled = false,
                onClick = on.onFundWithOtherCoin,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
            )
        }
        if (isBase) {
            Text(
                text = stringResource(R.string.p5_wallet_receive_base_note),
                style = AppTheme.type.micro,
                color = c.muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 14.dp)
            )
        } else {
            KaspaInlineText(
                stringResource(R.string.l2_receive_note),
                style = AppTheme.type.micro,
                color = c.muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 14.dp)
            )
        }
        if (state.showFiatHint) {
            Text(
                text = stringResource(R.string.p5_wallet_receive_fiat_hint),
                style = AppTheme.type.micro,
                color = c.muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 8.dp)
            )
        }
    }
}

@Composable
private fun ReceiveNetworkPills(
    selected: ReceiveNetwork,
    onSelect: (ReceiveNetwork) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        NetworkPill(
            label = stringResource(R.string.p5_wallet_receive_network_base),
            isSelected = selected == ReceiveNetwork.BASE,
            onClick = { onSelect(ReceiveNetwork.BASE) },
            modifier = Modifier.weight(1f)
        )
        NetworkPill(
            label = stringResource(R.string.p5_wallet_receive_network_kas),
            isSelected = selected == ReceiveNetwork.KAS,
            onClick = { onSelect(ReceiveNetwork.KAS) },
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun NetworkPill(
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(24.dp)
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(if (isSelected) c.accent else Color.Transparent, shape)
            .then(if (isSelected) Modifier else Modifier.border(1.dp, c.line2, shape))
            .semantics { this.selected = isSelected }
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = if (isSelected) AppTheme.type.smallBold else AppTheme.type.smallSemi,
            color = if (isSelected) c.onAccent else c.text
        )
    }
}

@Composable
private fun PillAction(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    filled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(24.dp)
    Row(
        modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(if (filled) c.accent else Color.Transparent, shape)
            .then(if (filled) Modifier else Modifier.border(1.dp, c.line2, shape))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        AppIcon(icon, tint = if (filled) c.onAccent else c.text, size = 18.dp)
        Spacer(Modifier.width(8.dp))
        Text(label, style = AppTheme.type.button, color = if (filled) c.onAccent else c.text)
    }
}

@Composable
private fun QrPlaceholder() {
    Canvas(Modifier.size(188.dp)) {
        val unit = size.width / 25f
        val ink = Color(0xFF0A0E0F)
        drawFinder(0f, 0f, unit, ink)
        drawFinder(18f, 0f, unit, ink)
        drawFinder(0f, 18f, unit, ink)
    }
}

private fun DrawScope.drawFinder(x: Float, y: Float, unit: Float, ink: Color) {
    drawRect(color = ink, topLeft = Offset(x * unit, y * unit), size = androidx.compose.ui.geometry.Size(7f * unit, 7f * unit))
    drawRect(color = Color.White, topLeft = Offset((x + 1f) * unit, (y + 1f) * unit), size = androidx.compose.ui.geometry.Size(5f * unit, 5f * unit))
    drawRect(color = ink, topLeft = Offset((x + 2f) * unit, (y + 2f) * unit), size = androidx.compose.ui.geometry.Size(3f * unit, 3f * unit))
}

private const val SAMPLE_KAS_ADDRESS = "kaspa:qrx7w3n0ze5k8h2v6l4c9tq3pd0mxa7y2cg9fd2m4"
private const val SAMPLE_BASE_ADDRESS = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"

@Preview(name = "Receive KAS, light", showBackground = true, heightDp = 640)
@Composable
private fun ReceiveKasLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            ReceiveSheet(
                ReceiveUiState(
                    address = SAMPLE_KAS_ADDRESS,
                    network = ReceiveNetwork.KAS,
                    showNetworkPicker = true
                ),
                ReceiveActions()
            )
        }
    }
}

@Preview(name = "Receive KAS, dark", showBackground = true, heightDp = 640)
@Composable
private fun ReceiveKasDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            ReceiveSheet(
                ReceiveUiState(
                    address = SAMPLE_KAS_ADDRESS,
                    network = ReceiveNetwork.KAS,
                    showNetworkPicker = true
                ),
                ReceiveActions()
            )
        }
    }
}

@Preview(name = "Receive Base, light", showBackground = true, heightDp = 640)
@Composable
private fun ReceiveBaseLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            ReceiveSheet(
                ReceiveUiState(
                    address = SAMPLE_BASE_ADDRESS,
                    network = ReceiveNetwork.BASE,
                    showNetworkPicker = true
                ),
                ReceiveActions()
            )
        }
    }
}

@Preview(name = "Receive Base, dark", showBackground = true, heightDp = 640)
@Composable
private fun ReceiveBaseDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.surface).padding(20.dp)) {
            ReceiveSheet(
                ReceiveUiState(
                    address = SAMPLE_BASE_ADDRESS,
                    network = ReceiveNetwork.BASE,
                    showNetworkPicker = true
                ),
                ReceiveActions()
            )
        }
    }
}
