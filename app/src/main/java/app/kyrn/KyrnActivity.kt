package app.kyrn

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import app.kyrn.feed.FeedAccount
import app.kyrn.net.RouteController
import app.kyrn.service.KyrnNotifier
import app.kyrn.service.LinkServiceHolder
import app.kyrn.service.PermissionController
import app.kyrn.service.RadioStatus
import app.kyrn.service.SyncForegroundService
import app.kyrn.shell.AppShell
import app.kyrn.shell.NearbyRadio
import app.kyrn.shell.ShellNavigator
import app.kyrn.shell.ShellTheme
import app.kyrn.util.KyrnConstants

class KyrnActivity : ComponentActivity() {
    private val coordinator: AppCoordinator by viewModels()
    private val meshReady = mutableStateOf(false)
    private var blePermissionPromptedOnce = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshNearbyStateAndStartIfReady()
    }

    private val enableBtLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshNearbyStateAndStartIfReady()
    }

    private val forceFinishReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == KyrnConstants.Intents.ACTION_FORCE_FINISH) {
                finishAffinity()
            }
        }
    }

    private var radioReceiverRegistered = false
    private val radioStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            if (action == BluetoothAdapter.ACTION_STATE_CHANGED ||
                action == LocationManager.PROVIDERS_CHANGED_ACTION
            ) {
                if (SyncForegroundService.isRunning) {
                    refreshNearbyStateOnly()
                } else {
                    refreshNearbyStateAndStartIfReady()
                }
            }
        }
    }

    private val onNearbyOpenedCallback: () -> Unit = { onNearbyRequested(promptIfMissing = true) }
    private val onNearbyFixCallback: () -> Unit = { onNearbyRequested(promptIfMissing = true) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.decorView.filterTouchesWhenObscured = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setRecentsScreenshotEnabled(false)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }

        registerForceFinishReceiver()

        ShellNavigator.onNearbyOpened = onNearbyOpenedCallback
        NearbyRadio.onFix = onNearbyFixCallback

        val navRequest = if (savedInstanceState == null) {
            parseNotificationNavigationRequest(intent)
        } else {
            null
        }
        if (navRequest != null) {
            consumeNotificationNavigationExtras(intent)
            ShellNavigator.openChat(navRequest.peerID)
        }

        refreshNearbyStateOnly()

        setContent {
            ShellTheme {
                val accountState by FeedAccount.state.collectAsState()

                LaunchedEffect(accountState.hasAccount, accountState.wiping) {
                    if (accountState.hasAccount && !accountState.wiping) {
                        refreshNearbyStateAndStartIfReady()
                    }
                }

                AppShell(chatViewModel = coordinator, meshReady = meshReady.value)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        parseNotificationNavigationRequest(intent)?.let { req ->
            consumeNotificationNavigationExtras(intent)
            ShellNavigator.openChat(req.peerID)
        }
    }

    override fun onStart() {
        super.onStart()
        LinkServiceHolder.setForegroundActive(true)
        registerRadioStateReceiver()
    }

    override fun onResume() {
        super.onResume()
        if (!FeedAccount.state.value.wiping) {
            RouteController.ensureReconciledIfIdle(application)
        }
        refreshNearbyStateAndStartIfReady()
    }

    override fun onStop() {
        unregisterRadioStateReceiver()
        if (!isChangingConfigurations) {
            LinkServiceHolder.setForegroundActive(false)
        }
        super.onStop()
    }

    override fun onDestroy() {
        unregisterRadioStateReceiver()
        runCatching { unregisterReceiver(forceFinishReceiver) }
        if (ShellNavigator.onNearbyOpened === onNearbyOpenedCallback) ShellNavigator.onNearbyOpened = null
        if (NearbyRadio.onFix === onNearbyFixCallback) NearbyRadio.onFix = null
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

    private fun registerForceFinishReceiver() {
        val filter = IntentFilter(KyrnConstants.Intents.ACTION_FORCE_FINISH)
        val perm = KyrnConstants.Intents.permissionForceFinish(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(forceFinishReceiver, filter, perm, null, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(forceFinishReceiver, filter, perm, null)
        }
    }

    private fun refreshNearbyStateOnly() {
        PermissionController.publishRadioState(this, bleRequired = true)
        val granted = PermissionController.hasRequiredBlePermissions(this) &&
            PermissionController.isLocationServiceSatisfied(this)
        val radio = PermissionController.radioStatus(this)
        meshReady.value = granted && radio == RadioStatus.ENABLED
    }

    private fun consumeNotificationNavigationExtras(target: Intent?) {
        target?.removeExtra(KyrnConstants.Intents.EXTRA_OPEN_PRIVATE_CHAT)
        target?.removeExtra(KyrnConstants.Intents.EXTRA_PEER_ID)
        target?.removeExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN)
    }

    private fun refreshNearbyStateAndStartIfReady() {
        refreshNearbyStateOnly()
        val accountState = FeedAccount.state.value
        if (meshReady.value &&
            !accountState.wiping &&
            accountState.hasAccount &&
            !SyncForegroundService.userStoppedNearby &&
            !LinkServiceHolder.isRadioRunning()
        ) {
            SyncForegroundService.startIfPermitted(this)
        }
    }

    private fun onNearbyRequested(promptIfMissing: Boolean) {
        SyncForegroundService.userStoppedNearby = false
        val status = PermissionController.radioStatus(this)
        val missing = PermissionController.permissionsToRequest(this)
        val hasBle = PermissionController.hasRequiredBlePermissions(this)
        val locationSatisfied = PermissionController.isLocationServiceSatisfied(this)
        when {
            !hasBle && promptIfMissing && missing.isNotEmpty() -> {
                val requiredMissing = PermissionController.requiredBlePermissions().filter { perm ->
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        this,
                        perm
                    ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                }
                val canAskAgain = !blePermissionPromptedOnce ||
                    requiredMissing.any { shouldShowRequestPermissionRationale(it) }
                if (canAskAgain) {
                    blePermissionPromptedOnce = true
                    permissionLauncher.launch(missing)
                } else {
                    runCatching {
                        enableBtLauncher.launch(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", packageName, null)
                            )
                        )
                    }
                }
            }
            hasBle && !locationSatisfied && promptIfMissing -> {
                runCatching {
                    enableBtLauncher.launch(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                }
            }
            hasBle && status == RadioStatus.DISABLED && promptIfMissing -> {
                runCatching {
                    enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                }
            }
            else -> refreshNearbyStateAndStartIfReady()
        }
    }

    companion object {
        internal data class NotificationNavigationRequest(val peerID: String)

        internal fun parseNotificationNavigationRequest(
            intent: Intent?,
            expectedToken: String = KyrnNotifier.INTERNAL_INTENT_TOKEN,
            expectedComponentClass: String = KyrnActivity::class.java.name
        ): NotificationNavigationRequest? {
            if (intent == null) return null
            val componentClass = runCatching { intent.component?.className }.getOrNull()
            val token = runCatching {
                intent.getStringExtra(KyrnConstants.Intents.EXTRA_INTERNAL_TOKEN)
            }.getOrNull()
            val hasValidToken = KyrnNotifier.isValidInternalToken(token, expectedToken)
            if (!hasValidToken) return null
            if (componentClass != null && componentClass != expectedComponentClass) return null

            val shouldOpenChat = runCatching {
                intent.getBooleanExtra(KyrnConstants.Intents.EXTRA_OPEN_PRIVATE_CHAT, false)
            }.getOrDefault(false)
            if (!shouldOpenChat) return null

            val peerID = KyrnNotifier.sanitizePeerId(
                runCatching {
                    intent.getStringExtra(KyrnConstants.Intents.EXTRA_PEER_ID)
                }.getOrNull()
            ) ?: return null

            return NotificationNavigationRequest(peerID = peerID)
        }
    }
}
