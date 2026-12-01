package com.bitchat.android.shell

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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.core.ui.component.button.BitChatBrandButton
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.feed.ProfileData
import com.bitchat.android.gateway.GatewayService
import com.bitchat.android.ui.ChatViewModel
import com.bitchat.android.ui.screens.nearby.NearbyActions
import com.bitchat.android.ui.screens.nearby.NearbyPerson
import com.bitchat.android.ui.screens.nearby.NearbyScreen
import com.bitchat.android.ui.screens.nearby.NearbySetupActions
import com.bitchat.android.ui.screens.nearby.NearbySetupScreen
import com.bitchat.android.ui.screens.nearby.NearbySetupUiState
import com.bitchat.android.ui.screens.nearby.NearbyStatus
import com.bitchat.android.ui.screens.nearby.NearbyUiState
import kotlinx.coroutines.delay

/** Pure rules of the Nearby hub. */
object NearbyLogic {
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    /**
     * The status card: online (with or without the gateway helping nearby phones), offline with a nearby phone
     * that has the internet, or offline with nobody online.
     */
    fun status(online: Boolean, helpEnabled: Boolean, nearbyPhones: Int, nearbyGateway: Boolean): NearbyStatus = when {
        online && helpEnabled && nearbyPhones > 0 -> NearbyStatus.ONLINE_HELPING
        online -> NearbyStatus.ONLINE
        nearbyGateway -> NearbyStatus.OFFLINE_WITH_GATEWAY
        else -> NearbyStatus.OFFLINE_ALONE
    }

    /** Peer keys that are account keys (64 hex) open a profile; anything else is a mesh peer and opens the chat. */
    fun opensProfile(key: String): Boolean = HEX64.matches(key.lowercase())

    /** Verified people first, then the others, each group by name. */
    fun orderPeople(people: List<NearbyPerson>): List<NearbyPerson> =
        people.sortedWith(compareByDescending<NearbyPerson> { it.verified }.thenBy { it.name.lowercase() })
}

/** The panic wipe on the hub header: the same triple tap on the app mark and the same guarded request as before. */
internal fun triggerHubPanic() {
    ShellNavigator.requestPanic()
}

private fun pictureOf(p: ProfileData?): String? = p?.picture?.takeIf { it.startsWith("https://") }

/**
 * The Nearby tab. Before Bluetooth is available it shows the explainer whose **Turn on Nearby** button is the
 * only place the app starts the permission flow. After that: status card, people nearby, and the switch that
 * lets this phone help phones without internet.
 */
@Composable
fun NearbyHost(vm: ChatViewModel, meshReady: Boolean) {
    if (!meshReady) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            NearbySetupScreen(
                state = NearbySetupUiState(),
                on = NearbySetupActions(onTurnOn = { ShellNavigator.onNearbyOpened?.invoke() })
            )
        }
        return
    }
    // Opening the hub re-checks the radios.
    LaunchedEffect(Unit) { ShellNavigator.onNearbyOpened?.invoke() }

    val context = LocalContext.current
    val online = rememberIsOnline()
    val connected by vm.connectedPeers.collectAsState()
    val nicknames by vm.peerNicknames.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val account by FeedAccount.state.collectAsState()
    val me = account.publicKeyHex?.lowercase()

    // Reactively poll verified nearby peers and selected gateway peer while Nearby is visible.
    var boundByPeer by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var nearbyGatewayPeer by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(connected) {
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
    val people = NearbyLogic.orderPeople(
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
                helpNearby = true
            ),
            on = NearbyActions(
                onOpenPerson = { key ->
                    if (NearbyLogic.opensProfile(key)) openAuthor(key, me) else ShellNavigator.openChat(key)
                }
            ),
            headerTrailing = {
                // Bitchat's triple-tap rule (300 ms, three taps) drawn with our app mark. A single tap does nothing.
                BitChatBrandButton(
                    onClick = {},
                    onTripleClick = { triggerHubPanic() },
                    contentDescription = stringResource(R.string.p5_panic_mark),
                    modifier = Modifier.size(48.dp),
                    markContent = { AppMark(size = 26.dp) }
                )
            }
        )
    }
}
