package app.kyrn.kaspa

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
import app.kyrn.base.BaseWalletEngine
import app.kyrn.base.BaseWalletSnapshot
import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.shell.BaseWalletUiLogic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

object KaspaWalletGuard {
    const val REFRESH_CHECK_TIMEOUT_MS = 5_000L
    const val UNVERIFIED_BALANCE_WARNING =
        "Couldn't check this wallet's balance. Save its backup first."

    fun warningMessageOrNull(
        wallet: WalletUiSnapshot,
        walletBackedUp: Boolean = true,
        baseWallet: BaseWalletSnapshot? = null
    ): String? {
        val holdings = mutableListOf<String>()
        if (wallet.balanceSompi > 0L) {
            holdings += "${KaspaUnit.plain(wallet.balanceSompi)} KAS"
        }
        if (baseWallet != null && baseWallet.confirmedUsdc.isPositive) {
            holdings += BaseWalletUiLogic.formatUsdcAmount(baseWallet.confirmedUsdc)
        }
        if (baseWallet != null && baseWallet.confirmedEth.isPositive) {
            holdings += BaseWalletUiLogic.formatEthAmount(baseWallet.confirmedEth)
        }
        if (holdings.isNotEmpty()) {
            val formatted = when (holdings.size) {
                1 -> holdings[0]
                2 -> "${holdings[0]} and ${holdings[1]}"
                else -> "${holdings.dropLast(1).joinToString(", ")}, and ${holdings.last()}"
            }
            return "This phone's wallet holds $formatted. Save its backup first, or the money is lost."
        }
        val activePayments = wallet.payments.filter { it.status.isActive || it.status == PaymentStatus.NOT_CONFIRMED }
        val hasBaseOpen = baseWallet?.hasOpenPayments == true
        if (activePayments.isNotEmpty() || hasBaseOpen) {
            val activeSum = activePayments.sumOf { it.amountSompi }
            return if (activeSum > 0L && !hasBaseOpen) {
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
        timeoutMs: Long = REFRESH_CHECK_TIMEOUT_MS,
        baseEngine: BaseWalletEngine? = null,
        deviceOffline: Boolean = false
    ): String? = withContext(Dispatchers.IO) {
        var refreshFailedOrTimedOut = deviceOffline
        if (allowRefresh && !deviceOffline) {
            coroutineScope {
                val kasJob = async {
                    withTimeoutOrNull(timeoutMs) { engine.refresh(forceFeeFetch = false) }
                }
                val baseJob = baseEngine?.let { be ->
                    async {
                        withTimeoutOrNull(timeoutMs) { be.refresh(force = false) }
                    }
                }
                val kasResult = kasJob.await()
                val baseResult = baseJob?.await()
                val kasFailed = kasResult == null || kasResult.isFailure
                val baseFailed = baseEngine != null && (baseResult == null || baseResult.isFailure)
                refreshFailedOrTimedOut = kasFailed || baseFailed
            }
        }
        warningMessageOrNull(engine.state.value, walletBackedUp, baseEngine?.state?.value)?.let { return@withContext it }
        if (refreshFailedOrTimedOut && !walletBackedUp) {
            return@withContext UNVERIFIED_BALANCE_WARNING
        }
        null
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
