package app.kyrn.ui.screens.nearby

import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.PrimaryButton
import app.kyrn.ui.kit.icons.AppIcons

class NearbySetupUiState

data class NearbySetupActions(
    val onTurnOn: () -> Unit = {},
    val onOpenPlay: () -> Unit = {}
)

@Composable
fun NearbySetupScreen(state: NearbySetupUiState, on: NearbySetupActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 32.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        RadarGraphic()
        Spacer(Modifier.height(24.dp))
        Text(
            stringResource(R.string.l2_nearby_setup_title),
            style = AppTheme.type.title1.copy(fontSize = 22.sp),
            color = c.text,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.l2_nearby_setup_text),
            style = AppTheme.type.body,
            color = c.muted,
            textAlign = TextAlign.Center
        )
        PrimaryButton(
            text = stringResource(R.string.l2_nearby_turn_on),
            onClick = on.onTurnOn,
            modifier = Modifier.fillMaxWidth().padding(top = 24.dp)
        )
        Text(
            stringResource(R.string.l2_nearby_setup_note),
            style = AppTheme.type.micro,
            color = c.muted,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 12.dp)
        )
        Spacer(Modifier.height(24.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(c.surface)
                .border(1.dp, c.line, RoundedCornerShape(18.dp))
                .clickable(role = Role.Button, onClick = on.onOpenPlay)
                .padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(40.dp).background(c.accentSoft, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                AppIcon(AppIcons.Play, tint = c.accent, size = 18.dp)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.play_nearby_card_title),
                    style = AppTheme.type.bodySemi,
                    color = c.text
                )
                Text(
                    stringResource(R.string.play_nearby_card_body),
                    style = AppTheme.type.caption,
                    color = c.muted,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            AppIcon(AppIcons.ChevronRight, tint = c.muted, size = 18.dp)
        }
    }
}

@Composable
private fun RadarGraphic() {
    val c = AppTheme.colors
    Canvas(Modifier.size(132.dp)) {
        val s = size.width / 132f
        val center = Offset(66f * s, 66f * s)
        val line = 1.5.dp.toPx()
        drawCircle(color = c.line2, radius = 62f * s, center = center, style = Stroke(width = line))
        drawCircle(color = c.line2, radius = 42f * s, center = center, style = Stroke(width = line))
        drawCircle(color = c.accentSoft, radius = 22f * s, center = center)
        drawCircle(color = c.accent, radius = 8f * s, center = center)
        listOf(Offset(24f, 44f), Offset(108f, 52f), Offset(92f, 110f)).forEach { p ->
            drawCircle(color = c.surface2, radius = 7f * s, center = Offset(p.x * s, p.y * s))
            drawCircle(color = c.line2, radius = 7f * s, center = Offset(p.x * s, p.y * s), style = Stroke(width = line))
        }
    }
}

@Preview(name = "Nearby setup, light", showBackground = true, heightDp = 640)
@Composable
private fun NearbySetupLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { NearbySetupScreen(NearbySetupUiState(), NearbySetupActions()) }
}

@Preview(name = "Nearby setup, dark", showBackground = true, heightDp = 640)
@Composable
private fun NearbySetupDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { NearbySetupScreen(NearbySetupUiState(), NearbySetupActions()) }
}
