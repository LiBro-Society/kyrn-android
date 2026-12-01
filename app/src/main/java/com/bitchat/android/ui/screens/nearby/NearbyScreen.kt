package com.bitchat.android.ui.screens.nearby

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
import com.bitchat.android.R
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.AppIcon
import com.bitchat.android.ui.kit.Avatar
import com.bitchat.android.ui.kit.icons.AppIcons
import com.bitchat.android.ui.screens.common.RemoteImage

/** The three texts of the status card, plus the one that is online but helping no one. */
enum class NearbyStatus { ONLINE, ONLINE_HELPING, OFFLINE_WITH_GATEWAY, OFFLINE_ALONE }

/** A person in the "People nearby" row. [verified] adds the check badge. */
data class NearbyPerson(
    val pubkey: String,
    val name: String,
    val shortName: String,
    val verified: Boolean = false,
    val avatarUrl: String? = null
)

/**
 * Display state for the Nearby hub.
 * [gatewayName] names the person whose phone is online when [status] is OFFLINE_WITH_GATEWAY;
 * null shows "a nearby phone". [helpingCount] is how many phones this one is helping in ONLINE_HELPING.
 */
data class NearbyUiState(
    val status: NearbyStatus = NearbyStatus.ONLINE,
    val gatewayName: String? = null,
    val helpingCount: Int = 0,
    val peopleCount: Int = 0,
    val people: List<NearbyPerson> = emptyList(),
    val helpNearby: Boolean = false
)

data class NearbyActions(
    val onOpenPerson: (String) -> Unit = {},
    val onHelpNearbyChange: (Boolean) -> Unit = {}
)

@Composable
fun NearbyScreen(
    state: NearbyUiState,
    on: NearbyActions,
    modifier: Modifier = Modifier,
    /** Right end of the header (the app mark, whose triple tap is the panic wipe). */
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
        LazyColumn(Modifier.weight(1f)) {
            item(key = "status") { StatusCard(state) }
            item(key = "people") { PeopleNearby(state, on) }
            item(key = "end") { Spacer(Modifier.height(24.dp)) }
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

/** Title and text for the status card. Online states use the accent; the offline states show connection state. */
@Composable
private fun statusTexts(state: NearbyUiState): Pair<String, String?> {
    return when (state.status) {
        NearbyStatus.ONLINE -> stringResource(R.string.l2_hub_online_title) to
            stringResource(R.string.l2_hub_online_text)
        NearbyStatus.ONLINE_HELPING -> stringResource(R.string.l2_hub_online_title) to null
        NearbyStatus.OFFLINE_WITH_GATEWAY -> stringResource(R.string.l2_hub_offline_title) to
            stringResource(R.string.l2_hub_gateway_text)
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
        Text(
            stringResource(R.string.p5_nearby_no_people),
            style = AppTheme.type.small,
            color = c.muted,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp)
        )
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

/** Picture slot for an avatar: the remote image for a URL. */
private fun pictureFor(url: String): @Composable () -> Unit = { RemoteImage(url, null, Modifier.fillMaxSize()) }

// ----- Previews -----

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
