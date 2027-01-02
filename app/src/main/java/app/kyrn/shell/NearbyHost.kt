package app.kyrn.shell

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.kyrn.AppCoordinator
import app.kyrn.R
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.ProfileData
import app.kyrn.gateway.GatewayService
import app.kyrn.ui.screens.nearby.NearbyActions
import app.kyrn.ui.screens.nearby.NearbyPerson
import app.kyrn.ui.screens.nearby.NearbyScreen
import app.kyrn.ui.screens.nearby.NearbySetupActions
import app.kyrn.ui.screens.nearby.NearbySetupScreen
import app.kyrn.ui.screens.nearby.NearbySetupUiState
import app.kyrn.ui.screens.nearby.NearbyStatus
import app.kyrn.ui.screens.nearby.NearbyUiState
import kotlinx.coroutines.delay

object NearbyLogic {
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    fun status(online: Boolean, helpEnabled: Boolean, nearbyPhones: Int, nearbyGateway: Boolean): NearbyStatus = when {
        online && helpEnabled && nearbyPhones > 0 -> NearbyStatus.ONLINE_HELPING
        online -> NearbyStatus.ONLINE
        nearbyGateway -> NearbyStatus.OFFLINE_WITH_GATEWAY
        nearbyPhones > 0 -> NearbyStatus.OFFLINE_PEERS_NEARBY
        else -> NearbyStatus.OFFLINE_ALONE
    }

    fun opensProfile(key: String): Boolean = HEX64.matches(key.lowercase())

    fun orderPeople(people: List<NearbyPerson>): List<NearbyPerson> =
        people.sortedWith(compareByDescending<NearbyPerson> { it.verified }.thenBy { it.name.lowercase() })
}

internal fun triggerHubPanic() {
    ShellNavigator.requestPanic()
}

private fun pictureOf(p: ProfileData?): String? = p?.picture?.takeIf { it.startsWith("https://") }

@Composable
fun NearbyHost(
    vm: AppCoordinator,
    meshReady: Boolean,
    listState: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState()
) {
    val radio by NearbyRadio.state.collectAsState()
    val batteryUnrestricted by NearbyRadio.batteryUnrestricted.collectAsState()
    LaunchedEffect(Unit) { NearbyRadio.onRefresh?.invoke() }

    if (radio == NearbyRadioState.NEEDS_PERMISSION) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            NearbySetupScreen(
                state = NearbySetupUiState(),
                on = NearbySetupActions(
                    onTurnOn = { ShellNavigator.onNearbyOpened?.invoke() },
                    onOpenPlay = { ShellNavigator.openPlay() }
                )
            )
        }
        return
    }

    val context = LocalContext.current
    var batteryHintDismissed by remember(context) {
        mutableStateOf(NearbyBatteryHintPrefs.isDismissed(context))
    }
    val online = rememberIsOnline()
    val connected by vm.connectedPeers.collectAsState()
    val nicknames by vm.peerNicknames.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val account by FeedAccount.state.collectAsState()
    val me = account.publicKeyHex?.lowercase()

    var boundByPeer by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var nearbyGatewayPeer by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(connected, radio) {
        if (!radio.isReady) {
            boundByPeer = emptyMap()
            nearbyGatewayPeer = null
            return@LaunchedEffect
        }
        while (true) {
            boundByPeer = try {
                GatewayService.shared.verifiedNearbyAccountPeers()
                    .associate { it.peerId to it.nostrPubkeyHex.lowercase() }
            } catch (_: Exception) {
                emptyMap()
            }
            nearbyGatewayPeer = try {
                GatewayService.shared.selectGatewayPeer()
            } catch (_: Exception) {
                null
            }
            delay(3_000L)
        }
    }
    val people = remember(connected, boundByPeer, profiles, nicknames) {
        NearbyLogic.orderPeople(
            connected.distinct().map { peerId ->
                val acct = boundByPeer[peerId]
                if (acct != null) {
                    val name = profiles[acct]?.shownName ?: nicknames[peerId] ?: FeedKeys.shortNpub(acct)
                    NearbyPerson(acct, name, name.substringBefore(' '), verified = true, avatarUrl = pictureOf(profiles[acct]))
                } else {
                    val name = nicknames[peerId]?.takeIf { it.isNotBlank() } ?: peerId.take(8)
                    NearbyPerson(peerId, name, name.substringBefore(' '), verified = false)
                }
            }
        )
    }
    val accountKeys = remember(people) {
        people.filter { NearbyLogic.opensProfile(it.pubkey) }.map { it.pubkey }.distinct()
    }
    LaunchedEffect(accountKeys) { FeedNetwork.queueProfiles(accountKeys) }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        NearbyScreen(
            state = NearbyUiState(
                status = NearbyLogic.status(online, helpEnabled = true, connected.size, nearbyGatewayPeer != null),
                gatewayName = null,
                helpingCount = connected.size,
                peopleCount = people.size,
                people = people,
                helpNearby = true,
                radio = radio,
                showBatteryHint = radio.isReady && !batteryUnrestricted && !batteryHintDismissed,
                playInviteCount = app.kyrn.play.core.PlayService.pendingIncomingInvites(
                    app.kyrn.play.core.PlayService.sessions.collectAsState().value,
                    me
                ).count { it.transport == app.kyrn.play.core.GameTransport.NEARBY_BLE }
            ),
            on = NearbyActions(
                onOpenPerson = { key ->
                    if (NearbyLogic.opensProfile(key)) openAuthor(key, me) else ShellNavigator.openChat(key)
                },
                onFixRadio = { NearbyRadio.onFix?.invoke() },
                onOpenBatterySettings = { NearbyRadio.onOpenBatterySettings?.invoke() },
                onDismissBatteryHint = {
                    batteryHintDismissed = true
                    NearbyBatteryHintPrefs.dismiss(context)
                },
                onOpenPlay = { ShellNavigator.openPlay() }
            ),
            listState = listState,
            headerTrailing = {
                val panicCd = stringResource(R.string.p5_panic_mark)
                var tapCount by remember { mutableStateOf(0) }
                var lastTapMs by remember { mutableStateOf(0L) }
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(48.dp)
                        .semantics { contentDescription = panicCd }
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = {
                                    val now = android.os.SystemClock.elapsedRealtime()
                                    if (now - lastTapMs <= 300L) {
                                        tapCount += 1
                                    } else {
                                        tapCount = 1
                                    }
                                    lastTapMs = now
                                    if (tapCount >= 3) {
                                        tapCount = 0
                                        lastTapMs = 0L
                                        triggerHubPanic()
                                    }
                                }
                            )
                        }
                ) {
                    AppMark(size = 26.dp)
                }
            }
        )
    }
}
