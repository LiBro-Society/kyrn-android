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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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
            val snap = PermissionController.snapshotAndPublish(this@SyncForegroundService, bleRequired = true)
            if (snap.userStopped || !isRunning) return

            radioTransitionJob?.cancel()
            val gen = startGeneration.incrementAndGet()

            if (snap.status == RadioStatus.TURNING_ON && snap.locationSatisfied && snap.hasBlePermissions) {
                if (canContinueStartup(gen)) {
                    KyrnNotifier.updateOngoingSyncNotification(
                        this@SyncForegroundService,
                        pausedReason = "Starting Bluetooth…"
                    )
                }
                radioTransitionJob = serviceScope.launch {
                    runCatching {
                        delay(TURNING_ON_FALLBACK_MS)
                        if (!canContinueStartup(gen)) return@launch
                        reconcileRadioForGeneration(gen)
                    }
                }
                return
            }

            val pausedReason = pausedReasonFor(snap)
            if (pausedReason != null) {
                if (canContinueStartup(gen)) {
                    KyrnNotifier.updateOngoingSyncNotification(this@SyncForegroundService, pausedReason)
                }
            } else if (!LinkServiceHolder.isRadioRunning() && canContinueStartup(gen)) {
                KyrnNotifier.updateOngoingSyncNotification(
                    this@SyncForegroundService,
                    pausedReason = "Starting Nearby…"
                )
            }

            radioTransitionJob = serviceScope.launch {
                runCatching {
                    if (pausedReason != null) {
                        LinkServiceHolder.tryGetLinkController()?.onBluetoothDisabled()
                        return@launch
                    }
                    delay(RADIO_RESTORE_DEBOUNCE_MS)
                    if (!canContinueStartup(gen) || !FeedAccount.state.value.hasAccount) return@launch
                    reconcileRadioForGeneration(gen)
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
        if (userStoppedNearby ||
            FeedAccount.state.value.wiping ||
            !PermissionController.hasRequiredBlePermissions(this)
        ) {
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
                reconcileRadioForGeneration(gen, isInitialStart = true)
            }
        }
        return START_NOT_STICKY
    }

    private fun pausedReasonFor(snap: PermissionController.RadioSnapshot): String? = when {
        !snap.hasBlePermissions -> "Bluetooth permission required"
        snap.status == RadioStatus.NOT_SUPPORTED -> "Bluetooth isn't available"
        snap.status == RadioStatus.DISABLED -> "Bluetooth is off — resumes when turned on"
        !snap.locationSatisfied -> "Location is off — turn on to scan nearby"
        snap.status == RadioStatus.TURNING_ON -> "Starting Bluetooth…"
        else -> null
    }

    private fun isRadioActivelyRunning(state: LinkRadioState): Boolean =
        state == LinkRadioState.SCANNING_ONLY ||
            state == LinkRadioState.ADVERTISING_AND_SCANNING ||
            state == LinkRadioState.SILENT_GAP

    private suspend fun reconcileRadioForGeneration(gen: Long, isInitialStart: Boolean = false) {
        if (!canContinueStartup(gen)) return
        val snap = PermissionController.snapshotAndPublish(this, bleRequired = true)
        if (!canContinueStartup(gen)) return
        val paused = pausedReasonFor(snap)
        if (paused != null) {
            if (canContinueStartup(gen)) {
                KyrnNotifier.updateOngoingSyncNotification(this, paused)
            }
            if (snap.status != RadioStatus.TURNING_ON) {
                LinkServiceHolder.tryGetLinkController()?.onBluetoothDisabled()
            } else if (isInitialStart) {
                delay(TURNING_ON_FALLBACK_MS)
                if (canContinueStartup(gen)) reconcileRadioForGeneration(gen, isInitialStart = false)
            }
            return
        }
        if (!FeedAccount.state.value.hasAccount) return
        val controller = LinkServiceHolder.getOrCreate(applicationContext)
        if (!isServiceAllowed()) {
            runCatching { controller.stop() }
            return
        }
        if (!canContinueStartup(gen)) return
        val wasStopped = controller.radioState.value == LinkRadioState.STOPPED ||
            controller.radioState.value == LinkRadioState.ERROR
        if (wasStopped) {
            if (canContinueStartup(gen)) {
                KyrnNotifier.updateOngoingSyncNotification(this, pausedReason = "Starting Nearby…")
            }
            if (isInitialStart) {
                controller.start()
            } else {
                controller.restartAfterRadioAvailable()
            }
            if (!isServiceAllowed()) {
                runCatching { controller.stop() }
                return
            }
            if (!canContinueStartup(gen)) return
            if (controller.radioState.value == LinkRadioState.STARTING) {
                withTimeoutOrNull(RADIO_START_SETTLE_TIMEOUT_MS) {
                    controller.radioState.first { it != LinkRadioState.STARTING }
                }
                if (!canContinueStartup(gen)) return
            }
            if (isRadioActivelyRunning(controller.radioState.value)) {
                FeedNetwork.enqueueOwnPqPrekeyToQueue(applicationContext, controller.envelopeQueue)
            }
        }
        if (!canContinueStartup(gen)) return
        val current = controller.radioState.value
        val notifReason = when {
            isRadioActivelyRunning(current) -> null
            current == LinkRadioState.STARTING -> "Starting Nearby…"
            else -> pausedReasonFor(PermissionController.snapshotAndPublish(this, bleRequired = true))
                ?: "Nearby paused"
        }
        if (canContinueStartup(gen)) {
            KyrnNotifier.updateOngoingSyncNotification(this, pausedReason = notifReason)
        }
    }

    override fun onDestroy() {
        unregisterRadioStateReceiver()
        startGeneration.incrementAndGet()
        isRunning = false
        serviceScope.cancel()
        runCatching { LinkServiceHolder.tryGetLinkController()?.stop() }
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
            nm?.cancel(KyrnNotifier.SYNC_NOTIFICATION_ID)
        }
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
        private const val TURNING_ON_FALLBACK_MS = 2_500L
        private const val RADIO_START_SETTLE_TIMEOUT_MS = 5_000L
        private val startGeneration = AtomicLong(0L)
        private val desiredStateEpoch = AtomicLong(0L)
        private val stateLock = Any()

        @Volatile
        internal var userStoppedNearby: Boolean = false

        @Volatile
        internal var isRunning: Boolean = false
            private set

        internal fun markUserStoppedAndCaptureEpoch(): Long = synchronized(stateLock) {
            userStoppedNearby = true
            startGeneration.incrementAndGet()
            desiredStateEpoch.incrementAndGet()
        }

        internal fun markUserResumed(): Long = synchronized(stateLock) {
            userStoppedNearby = false
            desiredStateEpoch.incrementAndGet()
        }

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

        internal fun stopIfEpochMatches(context: Context, expectedEpoch: Long, byUser: Boolean = true): Boolean {
            synchronized(stateLock) {
                if (desiredStateEpoch.get() != expectedEpoch) return false
                if (byUser) userStoppedNearby = true
                startGeneration.incrementAndGet()
                isRunning = false
            }
            val app = context.applicationContext ?: context
            if (desiredStateEpoch.get() != expectedEpoch) return false
            runCatching { PermissionController.publishRadioState(app, bleRequired = true) }
            if (desiredStateEpoch.get() != expectedEpoch) return false
            runCatching { LinkServiceHolder.tryGetLinkController()?.stop() }
            if (desiredStateEpoch.get() != expectedEpoch) return false
            runCatching { app.stopService(Intent(app, SyncForegroundService::class.java)) }
            if (desiredStateEpoch.get() != expectedEpoch) return false
            runCatching {
                val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                nm?.cancel(KyrnNotifier.SYNC_NOTIFICATION_ID)
            }
            return true
        }

        fun stop(context: Context, byUser: Boolean = false) {
            synchronized(stateLock) {
                if (byUser) {
                    userStoppedNearby = true
                }
                desiredStateEpoch.incrementAndGet()
                startGeneration.incrementAndGet()
                isRunning = false
            }
            val app = context.applicationContext ?: context
            runCatching { PermissionController.publishRadioState(app, bleRequired = true) }
            runCatching { LinkServiceHolder.tryGetLinkController()?.stop() }
            runCatching { app.stopService(Intent(app, SyncForegroundService::class.java)) }
            runCatching {
                val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                nm?.cancel(KyrnNotifier.SYNC_NOTIFICATION_ID)
            }
        }
    }
}
