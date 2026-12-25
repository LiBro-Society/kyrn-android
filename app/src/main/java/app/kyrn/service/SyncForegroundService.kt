package app.kyrn.service

import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedNetwork
import app.kyrn.link.ble.LinkRadioState
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Clean-room `connectedDevice` foreground service for Layer B nearby BLE sync (pure MPL-2.0).
 *
 * Lifecycle rules:
 * - Started ONLY when the app is in foreground / user-initiated AND BLE permissions are granted.
 * - Calls [startForegroundCompat] BEFORE starting [LinkController] so API 29+ never raises
 *   `ForegroundServiceDidNotStartInTimeException`.
 * - Runs vault/prekey/controller startup on [Dispatchers.IO] (never blocks the main thread).
 * - Watches system Bluetooth (and API 29–30 Location) state transitions so Airplane mode or
 *   Quick Settings toggles cleanly stop and restart BLE radio without requiring an app restart.
 * - Respects explicit user "Stop Nearby" opt-out until the user explicitly re-enables Nearby.
 * - Never auto-started from `Application.onCreate()` or `BOOT_COMPLETED`.
 */
class SyncForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var radioReceiverRegistered = false
    private var radioTransitionJob: Job? = null

    private val radioStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            if (action != BluetoothAdapter.ACTION_STATE_CHANGED &&
                action != LocationManager.PROVIDERS_CHANGED_ACTION
            ) {
                return
            }
            PermissionController.publishRadioState(this@SyncForegroundService, bleRequired = true)
            val btEnabled = PermissionController.radioStatus(this@SyncForegroundService) == RadioStatus.ENABLED
            val locOk = PermissionController.isLocationServiceSatisfied(this@SyncForegroundService)
            val permsOk = PermissionController.hasRequiredBlePermissions(this@SyncForegroundService)
            val pausedReason = when {
                !btEnabled -> "Bluetooth is off"
                !locOk -> "Turn on Location to scan nearby"
                !permsOk -> "Bluetooth permission required"
                else -> null
            }
            KyrnNotifier.updateOngoingSyncNotification(this@SyncForegroundService, pausedReason)

            radioTransitionJob?.cancel()
            val gen = startGeneration.incrementAndGet()
            radioTransitionJob = serviceScope.launch {
                runCatching {
                    if (!btEnabled || !locOk || !permsOk) {
                        LinkServiceHolder.tryGetLinkController()?.onBluetoothDisabled()
                        return@launch
                    }
                    delay(RADIO_RESTORE_DEBOUNCE_MS)
                    if (!canContinueStartup(gen) || !FeedAccount.state.value.hasAccount) return@launch
                    if (PermissionController.radioStatus(this@SyncForegroundService) != RadioStatus.ENABLED ||
                        !PermissionController.isLocationServiceSatisfied(this@SyncForegroundService)
                    ) {
                        return@launch
                    }
                    val controller = LinkServiceHolder.getOrCreate(applicationContext)
                    if (!isServiceAllowed()) {
                        runCatching { controller.stop() }
                        return@launch
                    }
                    if (!canContinueStartup(gen)) return@launch
                    controller.restartAfterRadioAvailable()
                    if (!isServiceAllowed()) {
                        runCatching { controller.stop() }
                        return@launch
                    }
                    if (!canContinueStartup(gen)) return@launch
                    FeedNetwork.enqueueOwnPqPrekeyToQueue(applicationContext, controller.envelopeQueue)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerRadioStateReceiver()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!PermissionController.hasRequiredBlePermissions(this)) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                runCatching { startForegroundCompat() }
            }
            stopSelf()
            return START_NOT_STICKY
        }
        if (!startForegroundCompat()) {
            stopSelf()
            return START_NOT_STICKY
        }
        val gen = startGeneration.incrementAndGet()
        isRunning = true
        serviceScope.launch {
            runCatching {
                if (!canContinueStartup(gen)) return@launch
                val btEnabled = PermissionController.radioStatus(this@SyncForegroundService) == RadioStatus.ENABLED
                val locOk = PermissionController.isLocationServiceSatisfied(this@SyncForegroundService)
                if (!btEnabled || !locOk) {
                    val reason = if (!btEnabled) "Bluetooth is off" else "Turn on Location to scan nearby"
                    KyrnNotifier.updateOngoingSyncNotification(this@SyncForegroundService, reason)
                    LinkServiceHolder.tryGetLinkController()?.onBluetoothDisabled()
                    return@launch
                }
                KyrnNotifier.updateOngoingSyncNotification(this@SyncForegroundService, pausedReason = null)
                val controller = LinkServiceHolder.getOrCreate(applicationContext)
                if (!isServiceAllowed()) {
                    runCatching { controller.stop() }
                    return@launch
                }
                if (!canContinueStartup(gen)) return@launch
                val wasStopped = controller.radioState.value == LinkRadioState.STOPPED ||
                    controller.radioState.value == LinkRadioState.ERROR
                if (wasStopped) {
                    controller.start()
                    if (!isServiceAllowed()) {
                        runCatching { controller.stop() }
                        return@launch
                    }
                    if (!canContinueStartup(gen)) return@launch
                    FeedNetwork.enqueueOwnPqPrekeyToQueue(applicationContext, controller.envelopeQueue)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        unregisterRadioStateReceiver()
        startGeneration.incrementAndGet()
        isRunning = false
        serviceScope.cancel()
        runCatching { LinkServiceHolder.tryGetLinkController()?.stop() }
        super.onDestroy()
    }

    private fun registerRadioStateReceiver() {
        if (radioReceiverRegistered) return
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                this,
                radioStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            radioReceiverRegistered = true
        }
    }

    private fun unregisterRadioStateReceiver() {
        if (!radioReceiverRegistered) return
        radioReceiverRegistered = false
        runCatching { unregisterReceiver(radioStateReceiver) }
    }

    private fun isServiceAllowed(): Boolean =
        isRunning &&
            !userStoppedNearby &&
            !FeedAccount.state.value.wiping

    private fun canContinueStartup(expectedGen: Long): Boolean =
        startGeneration.get() == expectedGen && isServiceAllowed()

    private fun startForegroundCompat(): Boolean = try {
        val notification = KyrnNotifier.buildOngoingSyncNotification(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                KyrnNotifier.SYNC_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(KyrnNotifier.SYNC_NOTIFICATION_ID, notification)
        }
        true
    } catch (_: Exception) {
        false
    }

    companion object {
        private const val RADIO_RESTORE_DEBOUNCE_MS = 350L
        private val startGeneration = AtomicLong(0L)

        @Volatile
        internal var userStoppedNearby: Boolean = false

        @Volatile
        internal var isRunning: Boolean = false
            private set

        fun startIfPermitted(context: Context): Boolean {
            if (userStoppedNearby) return false
            val app = context.applicationContext ?: context
            if (!PermissionController.hasRequiredBlePermissions(app)) return false
            if (isRunning && LinkServiceHolder.isRadioRunning()) return true
            return runCatching {
                val intent = Intent(app, SyncForegroundService::class.java)
                ContextCompat.startForegroundService(app, intent)
                true
            }.getOrDefault(false)
        }

        fun stop(context: Context, byUser: Boolean = false) {
            if (byUser) {
                userStoppedNearby = true
            }
            startGeneration.incrementAndGet()
            isRunning = false
            val app = context.applicationContext ?: context
            runCatching { LinkServiceHolder.tryGetLinkController()?.stop() }
            runCatching { app.stopService(Intent(app, SyncForegroundService::class.java)) }
        }
    }
}
