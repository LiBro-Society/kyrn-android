package com.bitchat.android.kaspa

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.bitchat.android.kaspa.core.KaspaUnit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Money-safety guard: warns before replacing or wiping the phone's wallet
 * (Restore backup, Remove account, Panic wipe — never on nsec import) after refreshing live balance
 * up to 5 s (or using cached state when offline), and warns on unbacked-up wallets that received funds.
 */
object KaspaWalletGuard {
    const val REFRESH_CHECK_TIMEOUT_MS = 5_000L
    const val UNVERIFIED_BALANCE_WARNING =
        "Couldn't check this wallet's balance. Save its backup first."

    fun warningMessageOrNull(wallet: WalletUiSnapshot, walletBackedUp: Boolean = true): String? {
        if (wallet.balanceSompi > 0L) {
            return "This phone's wallet holds ${KaspaUnit.plain(wallet.balanceSompi)} KAS. Save its backup first, or the money is lost."
        }
        val activePayments = wallet.payments.filter { it.status.isActive || it.status == PaymentStatus.NOT_CONFIRMED }
        if (activePayments.isNotEmpty()) {
            val activeSum = activePayments.sumOf { it.amountSompi }
            return if (activeSum > 0L) {
                "This phone's wallet has ${KaspaUnit.plain(activeSum)} KAS in queued or unconfirmed payments. Save its backup first, or the money is lost."
            } else {
                "This phone's wallet has queued or unconfirmed payments. Save its backup first, or the money is lost."
            }
        }
        if (wallet.hasReceivedFunds && !walletBackedUp) {
            return "This phone's wallet has received KAS and has no backup. Save its backup first, or any money in it is lost."
        }
        return null
    }

    suspend fun checkWarningBeforeOverwrite(
        engine: KaspaWalletEngine,
        walletBackedUp: Boolean,
        allowRefresh: Boolean = true,
        timeoutMs: Long = REFRESH_CHECK_TIMEOUT_MS
    ): String? {
        var refreshFailedOrTimedOut = false
        if (allowRefresh) {
            val refreshResult = withTimeoutOrNull(timeoutMs) {
                engine.refresh(forceFeeFetch = false)
            }
            refreshFailedOrTimedOut = refreshResult == null || refreshResult.isFailure
        }
        warningMessageOrNull(engine.state.value, walletBackedUp)?.let { return it }
        if (refreshFailedOrTimedOut && !walletBackedUp) {
            return UNVERIFIED_BALANCE_WARNING
        }
        return null
    }

    @Suppress("DEPRECATION")
    fun isDeviceOnline(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                val net = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(net) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } else {
                cm.activeNetworkInfo?.isConnected == true
            }
        } catch (_: Throwable) {
            false
        }
    }
}

@Composable
fun CheckingWalletDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Checking wallet…") },
        text = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Text("Checking balance and pending payments before continuing.")
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
fun WalletBalanceWarningDialog(
    message: String,
    extraDetail: String? = null,
    onSaveBackup: () -> Unit,
    onContinueAnyway: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save wallet backup first?") },
        text = {
            val body = if (extraDetail.isNullOrBlank()) message else "$message\n\n$extraDetail"
            Text(body)
        },
        confirmButton = {
            Button(onClick = onSaveBackup) { Text("Save backup") }
        },
        dismissButton = {
            TextButton(onClick = onContinueAnyway) {
                Text("Continue anyway", color = MaterialTheme.colorScheme.error)
            }
        }
    )
}
