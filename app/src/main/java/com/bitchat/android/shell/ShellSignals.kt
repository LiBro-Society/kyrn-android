package com.bitchat.android.shell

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
import com.bitchat.android.gateway.GatewayService
import kotlinx.coroutines.delay

/** What the Home offline pill shows. */
enum class OfflinePill { HIDDEN, OFFLINE, VIA_NEARBY }

/** Pure rules for the small status hints of the shell. No network, Bluetooth or storage here. */
object ShellHints {
    /** Online: nothing. Offline with a verified nearby gateway: "via nearby". Otherwise plain "Offline". */
    fun pill(online: Boolean, nearbyGateway: Boolean): OfflinePill = when {
        online -> OfflinePill.HIDDEN
        nearbyGateway -> OfflinePill.VIA_NEARBY
        else -> OfflinePill.OFFLINE
    }

    /** Small dot on the Nearby tab while offline with Nearby on. */
    fun nearbyDot(online: Boolean, nearbyOn: Boolean): Boolean = !online && nearbyOn

    /** Alerts newer than the moment the Alerts tab was last opened (both in epoch seconds). */
    fun unseenAlerts(alertTimes: List<Long>, seenAt: Long): Int = alertTimes.count { it > seenAt }

    /** Badge text; null for zero. Anything above 99 reads "99+". */
    fun badgeText(count: Int): String? = when {
        count <= 0 -> null
        count > 99 -> "99+"
        else -> count.toString()
    }

    /** The side menu shows the wallet balance as a plain amount with two decimals (42.50), cut not rounded. */
    fun balanceText(sompi: Long): String {
        val whole = sompi / 100_000_000L
        val hundredths = (sompi % 100_000_000L) / 1_000_000L
        return "$whole." + hundredths.toString().padStart(2, '0')
    }
}

/** Last time the Alerts tab was opened, kept in the app's own small prefs. */
object AlertsSeen {
    private const val PREFS = "shell_p5"
    private const val KEY = "alerts_seen_at"

    fun get(context: Context): Long =
        try {
            val app = context.applicationContext ?: context
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY, 0L)
        } catch (_: Exception) {
            0L
        }

    fun markSeenNow(context: Context): Long {
        val now = System.currentTimeMillis() / 1000
        try {
            val app = context.applicationContext ?: context
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(KEY, now).apply()
        } catch (_: Exception) {
        }
        return now
    }

    fun clear(context: Context) {
        try {
            val app = context.applicationContext ?: context
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).commit()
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

/** True while the phone has a working internet connection. Follows the default network. */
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
            online = try { cm.hasValidatedInternet(null) } catch (_: Exception) { true }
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
            onDispose {
                try { cm.unregisterNetworkCallback(cb) } catch (_: Exception) { }
            }
        }
    }
    return online
}

/** True while a verified nearby peer offers the gateway. Looked at every few seconds, only while [active]. */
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
