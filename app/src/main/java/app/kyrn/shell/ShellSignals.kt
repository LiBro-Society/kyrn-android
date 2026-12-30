package app.kyrn.shell

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.kyrn.gateway.GatewayService
import kotlinx.coroutines.delay
import app.kyrn.services.KyrnPrefs

enum class OfflinePill { HIDDEN, OFFLINE, NEARBY_PEERS, VIA_NEARBY, BLUETOOTH_OFF, NEARBY_OFF }

object ShellHints {
    fun pill(
        online: Boolean,
        nearbyGateway: Boolean,
        nearbyPeers: Boolean = false,
        radioState: NearbyRadioState = NearbyRadioState.READY
    ): OfflinePill = when {
        online -> OfflinePill.HIDDEN
        nearbyGateway && radioState == NearbyRadioState.READY -> OfflinePill.VIA_NEARBY
        radioState == NearbyRadioState.BLUETOOTH_OFF -> OfflinePill.BLUETOOTH_OFF
        radioState.isFixable -> OfflinePill.NEARBY_OFF
        radioState == NearbyRadioState.READY && nearbyPeers -> OfflinePill.NEARBY_PEERS
        else -> OfflinePill.OFFLINE
    }

    fun nearbyDot(online: Boolean, nearbyOn: Boolean): Boolean = !online && nearbyOn

    fun unseenAlerts(alertTimes: List<Long>, seenAt: Long): Int = alertTimes.count { it > seenAt }

    fun badgeText(count: Int): String? = when {
        count <= 0 -> null
        count > 99 -> "99+"
        else -> count.toString()
    }

    fun balanceText(sompi: Long): String {
        val whole = sompi / 100_000_000L
        val hundredths = (sompi % 100_000_000L) / 1_000_000L
        return "$whole." + hundredths.toString().padStart(2, '0')
    }
}

object AlertsSeen {
    private const val KEY = "alerts_seen_at"

    fun get(context: Context): Long =
        try {
            KyrnPrefs.shell(context).getLong(KEY, 0L)
        } catch (_: Exception) {
            0L
        }

    fun markSeenNow(context: Context): Long {
        val now = System.currentTimeMillis() / 1000
        try {
            KyrnPrefs.shell(context).edit().putLong(KEY, now).apply()
        } catch (_: Exception) {
        }
        return now
    }

    fun clear(context: Context) {
        try {
            KyrnPrefs.removeKey(context, KyrnPrefs.SHELL, KEY)
        } catch (_: Exception) {
        }
    }
}

private fun ConnectivityManager.hasValidatedInternet(network: Network?): Boolean {
    val caps = (network ?: activeNetwork)?.let { getNetworkCapabilities(it) } ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}

internal fun readCurrentOnlineState(context: Context): Boolean = try {
    val cm = (context.applicationContext ?: context)
        .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    cm?.hasValidatedInternet(null) ?: true
} catch (_: Exception) {
    true
}

@Composable
fun rememberIsOnline(): Boolean {
    val context = LocalContext.current
    var online by remember(context) { mutableStateOf(readCurrentOnlineState(context)) }
    DisposableEffect(context) {
        val cm = (context.applicationContext ?: context)
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            onDispose { }
        } else {
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    online = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                }

                override fun onLost(network: Network) {
                    online = false
                }
            }
            try {
                cm.registerDefaultNetworkCallback(cb, Handler(Looper.getMainLooper()))
            } catch (_: Exception) {
            }
            online = try { cm.hasValidatedInternet(null) } catch (_: Exception) { true }
            onDispose {
                try { cm.unregisterNetworkCallback(cb) } catch (_: Exception) { }
            }
        }
    }
    return online
}

@Composable
fun rememberNearbyGateway(active: Boolean): Boolean {
    var offered by remember { mutableStateOf(false) }
    LaunchedEffect(active) {
        if (!active) {
            offered = false
            return@LaunchedEffect
        }
        while (true) {
            offered = try { GatewayService.shared.selectGatewayPeer() != null } catch (_: Exception) { false }
            delay(3_000)
        }
    }
    return offered
}
