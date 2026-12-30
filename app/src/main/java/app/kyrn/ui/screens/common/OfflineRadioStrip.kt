package app.kyrn.ui.screens.common

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.NearbyRadioState

@Composable
fun OfflineRadioStrip(
    radioState: NearbyRadioState,
    onFix: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!radioState.isUnavailableForOffline) return
    val messageRes = when (radioState) {
        NearbyRadioState.BLUETOOTH_OFF -> R.string.c3_offline_bt_off_strip
        NearbyRadioState.STOPPED_BY_USER -> R.string.c3_offline_nearby_off_strip
        NearbyRadioState.LOCATION_OFF -> R.string.c3_offline_location_off_strip
        NearbyRadioState.NEEDS_PERMISSION -> R.string.c3_offline_permission_strip
        else -> return
    }
    val actionRes = when (radioState) {
        NearbyRadioState.LOCATION_OFF -> R.string.c3_offline_open_settings_action
        NearbyRadioState.NEEDS_PERMISSION -> R.string.c3_offline_allow_action
        else -> R.string.c3_offline_turn_on_action
    }
    val c = AppTheme.colors
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(c.surface, shape)
            .border(1.dp, c.line, shape)
            .clickable(role = Role.Button, onClick = onFix)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(c.warn)
        )
        Text(
            text = stringResource(messageRes),
            style = AppTheme.type.caption,
            color = c.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = stringResource(actionRes),
            style = AppTheme.type.captionSemi,
            color = c.accent,
            maxLines = 1,
            softWrap = false
        )
    }
}
