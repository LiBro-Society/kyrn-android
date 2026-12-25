package app.kyrn.shell

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.kyrn.BuildConfig
import app.kyrn.R
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.Nip05Verifier
import app.kyrn.feed.media.PictureSettings
import app.kyrn.kaspa.CheckingWalletDialog
import app.kyrn.kaspa.KaspaWalletGuard
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.net.RouteController
import app.kyrn.net.RouteMode
import app.kyrn.service.KyrnNotifier
import app.kyrn.ui.kit.SheetHost
import app.kyrn.ui.screens.settings.RemoveAccountActions
import app.kyrn.ui.screens.settings.RemoveAccountSheet
import app.kyrn.ui.screens.settings.RemoveAccountUiState
import app.kyrn.ui.screens.settings.SettingsActions
import app.kyrn.ui.screens.settings.SettingsScreen
import app.kyrn.ui.screens.settings.SettingsUiState
import app.kyrn.ui.theme.KyrnThemeStore
import app.kyrn.ui.theme.ThemePreference
import app.kyrn.update.UpdateRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object SettingsLogic {
    fun themeToIndex(pref: ThemePreference): Int = when (pref) {
        ThemePreference.System -> 0
        ThemePreference.Dark -> 1
        ThemePreference.Light -> 2
    }

    fun indexToTheme(index: Int): ThemePreference = when (index) {
        1 -> ThemePreference.Dark
        2 -> ThemePreference.Light
        else -> ThemePreference.System
    }

    fun removeAccountCopy(
        walletUnreadable: Boolean,
        balanceSompi: Long,
        hasActivePayments: Boolean,
        guardMessage: String?,
        unreadableMessage: String,
        unreadableSuffix: String,
        hasBaseFunds: Boolean = false,
        baseFundsMessage: String? = null
    ): Pair<String, String?> = when {
        walletUnreadable -> "" to "$unreadableMessage $unreadableSuffix".trim()
        !guardMessage.isNullOrBlank() && (hasActivePayments || hasBaseFunds || balanceSompi <= 0L) -> "" to guardMessage
        balanceSompi > 0L -> WalletHostLogic.formatDisplayAmount(balanceSompi) to null
        hasBaseFunds && !baseFundsMessage.isNullOrBlank() -> "" to baseFundsMessage
        else -> "" to null
    }
}

@Composable
fun SettingsHost() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val account by FeedAccount.state.collectAsState()
    val themePref by KyrnThemeStore.themeFlow.collectAsState()
    val loadPictures by PictureSettings.autoLoad.collectAsState()
    val torMode by RouteController.modeFlow.collectAsState()
    val checkForUpdates by UpdateRuntime.enabled.collectAsState()
    val engine = remember(context) { KaspaWalletRuntime.engine(context) }
    val wallet by engine.state.collectAsState()

    var showWordsGate by remember { mutableStateOf(false) }
    var checkingRemove by remember { mutableStateOf(false) }
    var showRemoveSheet by remember { mutableStateOf(false) }
    var removeWarningMessage by remember { mutableStateOf<String?>(null) }
    var removeHasBaseFunds by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }

    BackHandler(enabled = showRemoveSheet) {
        if (!removing) showRemoveSheet = false
    }

    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            SettingsScreen(
                state = SettingsUiState(
                    themeIndex = SettingsLogic.themeToIndex(themePref),
                    loadPictures = loadPictures,
                    useTor = torMode == RouteMode.TOR,
                    helpNearby = true,
                    checkForUpdates = checkForUpdates,
                    versionLabel = stringResource(R.string.p5_settings_version, BuildConfig.VERSION_NAME)
                ),
                on = SettingsActions(
                    onBack = { ShellNavigator.handleBack { false } },
                    onThemeChange = { idx ->
                        KyrnThemeStore.set(context, SettingsLogic.indexToTheme(idx))
                    },
                    onLoadPicturesChange = { PictureSettings.set(context, it) },
                    onUseTorChange = { on ->
                        RouteController.setMode(context, if (on) RouteMode.TOR else RouteMode.DIRECT)
                    },
                    onEditProfile = { ShellNavigator.open(Overlay.EDIT_PROFILE) },
                    onBackUp = { ShellNavigator.open(Overlay.BACKUP) },
                    onRecoveryWords = { showWordsGate = true },
                    onRemoveAccount = {
                        if (!removing && !checkingRemove) {
                            removeWarningMessage = null
                            checkingRemove = true
                        }
                    },
                    onCheckForUpdatesChange = { UpdateRuntime.setEnabled(context, it) },
                    onNotifications = {
                        runCatching { KyrnNotifier.ensureChannels(context.applicationContext) }
                        val appNotifIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        val detailsFallback = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.fromParts("package", context.packageName, null)
                        ).apply {
                            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        if (runCatching { context.startActivity(appNotifIntent) }.isFailure) {
                            runCatching { context.startActivity(detailsFallback) }
                        }
                    }
                )
            )
        }

        RecoveryWordsGateOverlay(
            visible = showWordsGate,
            onDismiss = { showWordsGate = false }
        )

        SheetHost(
            visible = showRemoveSheet,
            onDismiss = { if (!removing) showRemoveSheet = false },
            scrimDescription = stringResource(R.string.p5_close),
            dismissible = !removing
        ) {
            val unreadableSuffix = stringResource(R.string.p5_remove_unreadable_suffix)
            val baseFundsMessage = stringResource(R.string.p5_remove_base_balance_text)
            val (balanceText, explicitWarning) = SettingsLogic.removeAccountCopy(
                walletUnreadable = account.walletUnreadable,
                balanceSompi = wallet.balanceSompi,
                hasActivePayments = wallet.payments.any { it.status.isActive },
                guardMessage = removeWarningMessage,
                unreadableMessage = FeedAccount.WALLET_UNREADABLE_MESSAGE,
                unreadableSuffix = unreadableSuffix,
                hasBaseFunds = removeHasBaseFunds,
                baseFundsMessage = baseFundsMessage
            )
            RemoveAccountSheet(
                state = RemoveAccountUiState(
                    balance = balanceText,
                    warningMessage = explicitWarning,
                    removing = removing
                ),
                on = RemoveAccountActions(
                    onSaveBackup = {
                        if (!removing) {
                            showRemoveSheet = false
                            ShellNavigator.open(Overlay.BACKUP)
                        }
                    },
                    onRemoveAnyway = {
                        if (!removing) {
                            removing = true
                            val appContext = context.applicationContext
                            scope.launch {
                                val removed = withContext(Dispatchers.IO + NonCancellable) {
                                    ChatPaymentStore.clear(appContext)
                                    Nip05Verifier.clearCache()
                                    FeedAccount.remove(appContext)
                                }
                                removing = false
                                if (removed) {
                                    showRemoveSheet = false
                                    ShellNavigator.reset()
                                } else {
                                    ShellToast.show("Could not remove account completely. Please try again.")
                                }
                            }
                        }
                    }
                )
            )
        }
    }

    if (checkingRemove) {
        CheckingWalletDialog(onDismiss = { checkingRemove = false })
        LaunchedEffect(checkingRemove) {
            val appCtx = context.applicationContext
            val baseEng = if (account.hasAccount && !account.walletUnreadable) {
                withContext(Dispatchers.IO) {
                    runCatching { app.kyrn.base.BaseWalletRuntime.engine(appCtx) }.getOrNull()
                }
            } else {
                null
            }
            val online = KaspaWalletGuard.isDeviceOnline(appCtx)
            removeWarningMessage = KaspaWalletGuard.checkWarningBeforeOverwrite(
                engine = engine,
                walletBackedUp = account.walletBackedUp,
                allowRefresh = online,
                baseEngine = baseEng,
                deviceOffline = !online
            )
            val baseSnap = baseEng?.state?.value
            removeHasBaseFunds = baseSnap != null && (
                baseSnap.confirmedUsdc.isPositive || baseSnap.confirmedEth.isPositive || baseSnap.hasOpenPayments
            )
            checkingRemove = false
            showRemoveSheet = true
        }
    }
}
