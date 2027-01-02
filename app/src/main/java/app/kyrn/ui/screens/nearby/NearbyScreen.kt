package app.kyrn.ui.screens.nearby

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.NearbyRadioState
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.AppTextButton
import app.kyrn.ui.kit.Avatar
import app.kyrn.ui.kit.PrimaryButton
import app.kyrn.ui.kit.SecondaryButton
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.common.RemoteImage

enum class NearbyStatus { ONLINE, ONLINE_HELPING, OFFLINE_WITH_GATEWAY, OFFLINE_PEERS_NEARBY, OFFLINE_ALONE }

data class NearbyPerson(
    val pubkey: String,
    val name: String,
    val shortName: String,
    val verified: Boolean = false,
    val avatarUrl: String? = null
)

data class NearbyUiState(
    val status: NearbyStatus = NearbyStatus.ONLINE,
    val gatewayName: String? = null,
    val helpingCount: Int = 0,
    val peopleCount: Int = 0,
    val people: List<NearbyPerson> = emptyList(),
    val helpNearby: Boolean = false,
    val radio: NearbyRadioState = NearbyRadioState.READY,
    val showBatteryHint: Boolean = false,
    val playInviteCount: Int = 0
)

data class NearbyActions(
    val onOpenPerson: (String) -> Unit = {},
    val onHelpNearbyChange: (Boolean) -> Unit = {},
    val onFixRadio: () -> Unit = {},
    val onOpenBatterySettings: () -> Unit = {},
    val onDismissBatteryHint: () -> Unit = {},
    val onOpenPlay: () -> Unit = {}
)

@Composable
fun NearbyScreen(
    state: NearbyUiState,
    on: NearbyActions,
    modifier: Modifier = Modifier,
    listState: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState(),
    headerTrailing: @Composable () -> Unit = {}
) {
    val c = AppTheme.colors
    Column(modifier = modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(54.dp)
                .padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(R.string.l2_nearby_title),
                style = AppTheme.type.title2,
                color = c.text,
                modifier = Modifier.weight(1f)
            )
            headerTrailing()
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
        LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
            if (state.radio != NearbyRadioState.READY) {
                item(key = "radio", contentType = "radio") { RadioCard(state, on) }
            } else {
                item(key = "status", contentType = "status") { StatusCard(state) }
            }
            if (state.radio == NearbyRadioState.READY || state.people.isNotEmpty()) {
                item(key = "people", contentType = "people") { PeopleNearby(state, on) }
            }
            item(key = "play", contentType = "play") { PlayCard(on, state.playInviteCount) }
            if (state.radio == NearbyRadioState.READY && state.showBatteryHint) {
                item(key = "battery_hint", contentType = "battery_hint") { BatteryHintCard(on) }
            }
            item(key = "end", contentType = "spacer") { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun StatusCard(state: NearbyUiState) {
    val c = AppTheme.colors
    val (title, text) = statusTexts(state)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp)
            .background(c.surface, RoundedCornerShape(18.dp))
            .border(1.dp, c.line, RoundedCornerShape(18.dp))
            .padding(14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            Modifier.size(40.dp).background(c.accentSoft, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            AppIcon(AppIcons.Nearby, tint = c.accent, size = 22.dp)
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = AppTheme.type.bodySemi, color = c.text)
            if (!text.isNullOrBlank()) {
                Text(text, style = AppTheme.type.caption, color = c.muted, modifier = Modifier.padding(top = 2.dp))
            }
        }
    }
}

@Composable
private fun RadioCard(state: NearbyUiState, on: NearbyActions) {
    val c = AppTheme.colors
    val title = when (state.radio) {
        NearbyRadioState.BLUETOOTH_OFF -> stringResource(R.string.c3_nearby_radio_title_off)
        NearbyRadioState.TURNING_ON -> stringResource(R.string.c3_nearby_radio_title_turning_on)
        NearbyRadioState.LOCATION_OFF -> stringResource(R.string.c3_nearby_radio_title_location)
        NearbyRadioState.STOPPED_BY_USER -> stringResource(R.string.c3_nearby_radio_title_stopped)
        NearbyRadioState.NOT_SUPPORTED -> stringResource(R.string.c3_nearby_radio_title_unsupported)
        else -> stringResource(R.string.c3_nearby_radio_title)
    }
    val body = when (state.radio) {
        NearbyRadioState.BLUETOOTH_OFF -> stringResource(R.string.c3_nearby_radio_body_off)
        NearbyRadioState.TURNING_ON -> stringResource(R.string.c3_nearby_radio_body_turning_on)
        NearbyRadioState.LOCATION_OFF -> stringResource(R.string.c3_nearby_radio_body_location)
        NearbyRadioState.STOPPED_BY_USER -> stringResource(R.string.c3_nearby_radio_body_stopped)
        NearbyRadioState.NEEDS_PERMISSION -> stringResource(R.string.c3_nearby_radio_body_permission)
        else -> stringResource(R.string.c3_nearby_radio_body_unsupported)
    }
    val fix = when (state.radio) {
        NearbyRadioState.BLUETOOTH_OFF -> stringResource(R.string.c3_nearby_radio_turn_on)
        NearbyRadioState.LOCATION_OFF -> stringResource(R.string.c3_nearby_radio_open_location)
        NearbyRadioState.STOPPED_BY_USER -> stringResource(R.string.c3_nearby_radio_resume)
        NearbyRadioState.NEEDS_PERMISSION -> stringResource(R.string.c3_nearby_radio_allow)
        else -> null
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp)
            .background(c.surface, RoundedCornerShape(18.dp))
            .border(1.dp, c.line, RoundedCornerShape(18.dp))
            .padding(14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            Modifier.size(40.dp).background(c.accentSoft, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            AppIcon(AppIcons.Nearby, tint = c.accent, size = 22.dp)
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = AppTheme.type.bodySemi, color = c.text)
            Text(body, style = AppTheme.type.caption, color = c.muted, modifier = Modifier.padding(top = 2.dp))
            if (fix != null) {
                PrimaryButton(
                    text = fix,
                    onClick = on.onFixRadio,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
                )
            }
        }
    }
}

@Composable
private fun statusTexts(state: NearbyUiState): Pair<String, String?> {
    return when (state.status) {
        NearbyStatus.ONLINE -> stringResource(R.string.l2_hub_online_title) to
            stringResource(R.string.l2_hub_online_text)
        NearbyStatus.ONLINE_HELPING -> stringResource(R.string.l2_hub_online_title) to null
        NearbyStatus.OFFLINE_WITH_GATEWAY -> stringResource(R.string.l2_hub_offline_title) to
            stringResource(R.string.l2_hub_gateway_text)
        NearbyStatus.OFFLINE_PEERS_NEARBY -> stringResource(R.string.l2_hub_offline_title) to
            stringResource(R.string.l2_hub_peers_text)
        NearbyStatus.OFFLINE_ALONE -> stringResource(R.string.l2_hub_offline_title) to
            stringResource(R.string.l2_hub_alone_text)
    }
}

@Composable
private fun PeopleNearby(state: NearbyUiState, on: NearbyActions) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Bottom
    ) {
        Text(stringResource(R.string.l2_people_nearby), style = AppTheme.type.name, color = c.text)
        Text(
            pluralStringResource(R.plurals.l2_people_count, state.peopleCount, state.peopleCount),
            style = AppTheme.type.caption,
            color = c.muted
        )
    }
    if (state.people.isEmpty()) {
        if (state.radio == NearbyRadioState.READY) {
            Text(
                stringResource(R.string.p5_nearby_no_people),
                style = AppTheme.type.small,
                color = c.muted,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp)
            )
        }
    } else {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            state.people.forEach { p ->
                Column(
                    Modifier
                        .width(64.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(role = Role.Button) { on.onOpenPerson(p.pubkey) }
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(Modifier.size(56.dp)) {
                        Avatar(
                            pubkey = p.pubkey,
                            name = p.name,
                            size = 56.dp,
                            picture = p.avatarUrl?.let { pictureFor(it) }
                        )
                        if (p.verified) {
                            Box(
                                Modifier
                                    .align(Alignment.BottomEnd)
                                    .size(20.dp)
                                    .border(2.dp, c.bg, CircleShape)
                                    .background(c.accent, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                AppIcon(
                                    AppIcons.Check,
                                    tint = c.onAccent,
                                    size = 11.dp,
                                    contentDescription = stringResource(R.string.l2_person_verified)
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        p.shortName,
                        style = AppTheme.type.micro,
                        color = c.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

private fun pictureFor(url: String): @Composable () -> Unit = { RemoteImage(url, null, Modifier.fillMaxSize()) }

@Composable
private fun PlayCard(on: NearbyActions, playInviteCount: Int = 0) {
    val c = AppTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 6.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(if (playInviteCount > 0) c.accentSoft else c.surface)
            .border(1.dp, if (playInviteCount > 0) c.accent else c.line, RoundedCornerShape(18.dp))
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
        if (playInviteCount > 0) {
            Box(
                Modifier
                    .clip(CircleShape)
                    .background(c.accent)
                    .padding(horizontal = 7.dp, vertical = 2.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (playInviteCount > 9) "9+" else playInviteCount.toString(),
                    style = AppTheme.type.micro,
                    color = c.onAccent
                )
            }
        }
        AppIcon(AppIcons.ChevronRight, tint = c.muted, size = 18.dp)
    }
}

@Composable
private fun BatteryHintCard(on: NearbyActions) {
    val c = AppTheme.colors
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 6.dp)
            .background(c.surface, RoundedCornerShape(18.dp))
            .border(1.dp, c.line, RoundedCornerShape(18.dp))
            .padding(14.dp)
    ) {
        Text(
            stringResource(R.string.c3_nearby_battery_title),
            style = AppTheme.type.bodySemi,
            color = c.text
        )
        Text(
            stringResource(R.string.c3_nearby_battery_body),
            style = AppTheme.type.caption,
            color = c.muted,
            modifier = Modifier.padding(top = 2.dp)
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SecondaryButton(
                text = stringResource(R.string.c3_nearby_battery_open_settings),
                onClick = on.onOpenBatterySettings,
                modifier = Modifier.weight(1f)
            )
            AppTextButton(
                text = stringResource(R.string.c3_nearby_battery_dismiss),
                onClick = on.onDismissBatteryHint,
                color = c.muted
            )
        }
    }
}

private val people = listOf(
    NearbyPerson("a".repeat(64), "Ana Lee", "Ana", verified = true),
    NearbyPerson("b".repeat(64), "Ben Okoro", "Ben", verified = true),
    NearbyPerson("c".repeat(64), "Cam Diaz", "Cam"),
    NearbyPerson("d".repeat(64), "Dee Park", "Dee")
)

private fun preview(status: NearbyStatus, gateway: String? = null, helping: Boolean = false) =
    NearbyUiState(
        status = status,
        gatewayName = gateway,
        helpingCount = if (status == NearbyStatus.ONLINE_HELPING) 2 else 0,
        peopleCount = 4,
        people = people,
        helpNearby = helping
    )

@Preview(name = "Nearby online, light", showBackground = true, heightDp = 760)
@Composable
private fun NearbyOnlineLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { NearbyScreen(preview(NearbyStatus.ONLINE), NearbyActions()) }
}

@Preview(name = "Nearby online, dark", showBackground = true, heightDp = 760)
@Composable
private fun NearbyOnlineDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { NearbyScreen(preview(NearbyStatus.ONLINE), NearbyActions()) }
}

@Preview(name = "Nearby helping others, light", showBackground = true, heightDp = 760)
@Composable
private fun NearbyHelpingLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        NearbyScreen(preview(NearbyStatus.ONLINE_HELPING, helping = true), NearbyActions())
    }
}

@Preview(name = "Nearby helping others, dark", showBackground = true, heightDp = 760)
@Composable
private fun NearbyHelpingDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        NearbyScreen(preview(NearbyStatus.ONLINE_HELPING, helping = true), NearbyActions())
    }
}

@Preview(name = "Nearby offline via gateway, light", showBackground = true, heightDp = 760)
@Composable
private fun NearbyGatewayLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        NearbyScreen(preview(NearbyStatus.OFFLINE_WITH_GATEWAY, gateway = "Ana Lee"), NearbyActions())
    }
}

@Preview(name = "Nearby offline via gateway, dark", showBackground = true, heightDp = 760)
@Composable
private fun NearbyGatewayDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        NearbyScreen(preview(NearbyStatus.OFFLINE_WITH_GATEWAY, gateway = "Ana Lee"), NearbyActions())
    }
}

@Preview(name = "Nearby offline alone, light", showBackground = true, heightDp = 760)
@Composable
private fun NearbyAloneLight() {
    ShellThemeFor(dark = false, applyToWindow = false) { NearbyScreen(preview(NearbyStatus.OFFLINE_ALONE), NearbyActions()) }
}

@Preview(name = "Nearby offline alone, dark", showBackground = true, heightDp = 760)
@Composable
private fun NearbyAloneDark() {
    ShellThemeFor(dark = true, applyToWindow = false) { NearbyScreen(preview(NearbyStatus.OFFLINE_ALONE), NearbyActions()) }
}

private fun radioPreview(radio: NearbyRadioState) = NearbyUiState(radio = radio, peopleCount = 0)

@Preview(name = "Nearby Bluetooth off, light", showBackground = true, heightDp = 760)
@Composable
private fun NearbyBluetoothOffLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        NearbyScreen(radioPreview(NearbyRadioState.BLUETOOTH_OFF), NearbyActions())
    }
}

@Preview(name = "Nearby Bluetooth off, dark", showBackground = true, heightDp = 760)
@Composable
private fun NearbyBluetoothOffDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        NearbyScreen(radioPreview(NearbyRadioState.BLUETOOTH_OFF), NearbyActions())
    }
}

@Preview(name = "Nearby Bluetooth permission, light", showBackground = true, heightDp = 760)
@Composable
private fun NearbyPermissionLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        NearbyScreen(radioPreview(NearbyRadioState.NEEDS_PERMISSION), NearbyActions())
    }
}

@Preview(name = "Nearby Bluetooth permission, dark", showBackground = true, heightDp = 760)
@Composable
private fun NearbyPermissionDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        NearbyScreen(radioPreview(NearbyRadioState.NEEDS_PERMISSION), NearbyActions())
    }
}

@Preview(name = "Nearby no Bluetooth, light", showBackground = true, heightDp = 760)
@Composable
private fun NearbyNotSupportedLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        NearbyScreen(radioPreview(NearbyRadioState.NOT_SUPPORTED), NearbyActions())
    }
}

@Preview(name = "Nearby no Bluetooth, dark", showBackground = true, heightDp = 760)
@Composable
private fun NearbyNotSupportedDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        NearbyScreen(radioPreview(NearbyRadioState.NOT_SUPPORTED), NearbyActions())
    }
}
