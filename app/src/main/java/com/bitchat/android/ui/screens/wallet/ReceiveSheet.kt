package com.bitchat.android.ui.screens.wallet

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
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.AppIcon
import com.bitchat.android.ui.kit.KaspaInlineText
import com.bitchat.android.ui.kit.icons.AppIcons

/** Display values for the receive sheet. [qr] is null until the code is drawn; a placeholder shows then. */
data class ReceiveUiState(
    val address: String,
    val qr: ImageBitmap? = null
)

data class ReceiveActions(
    val onCopy: () -> Unit = {},
    val onShare: () -> Unit = {}
)

/** Content of the receive sheet. Put it inside [com.bitchat.android.ui.kit.AppBottomSheet]. */
@Composable
fun ReceiveSheet(state: ReceiveUiState, on: ReceiveActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        KaspaInlineText(stringResource(R.string.l2_receive_title), style = AppTheme.type.title2, color = c.text)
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
                    contentDescription = stringResource(R.string.l2_receive_qr),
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
        KaspaInlineText(
            stringResource(R.string.l2_receive_note),
            style = AppTheme.type.micro,
            color = c.muted,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 14.dp)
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
            .height(48.dp)
            .clip(shape)
            .background(if (filled) c.accent else Color.Transparent, shape)
            .then(if (filled) Modifier else Modifier.border(1.dp, c.line2, shape))
            .clickable(role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        AppIcon(icon, tint = if (filled) c.onAccent else c.text, size = 18.dp)
        Spacer(Modifier.width(8.dp))
        Text(label, style = AppTheme.type.button, color = if (filled) c.onAccent else c.text)
    }
}

/** Three finder squares, drawn while there is no QR bitmap yet. Dark modules on white, like a real code. */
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

// ----- Previews -----

private const val SAMPLE_ADDRESS = "kaspa:qrx7w3n0ze5k8h2v6l4c9tq3pd0mxa7y2cg9fd2m4"

@Preview(name = "Receive placeholder, light", showBackground = true, heightDp = 620)
@Composable
private fun ReceiveLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { ReceiveSheet(ReceiveUiState(SAMPLE_ADDRESS), ReceiveActions()) }
}

@Preview(name = "Receive placeholder, dark", showBackground = true, heightDp = 620)
@Composable
private fun ReceiveDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { ReceiveSheet(ReceiveUiState(SAMPLE_ADDRESS), ReceiveActions()) }
}
