package com.bitchat.android.shell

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
import com.bitchat.android.R
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.media.PictureSettings
import com.bitchat.android.kaspa.CheckingWalletDialog
import com.bitchat.android.kaspa.KaspaWalletGuard
import com.bitchat.android.kaspa.KaspaWalletRuntime
import com.bitchat.android.net.TorMode
import com.bitchat.android.net.TorPreferenceManager
import com.bitchat.android.ui.kit.SheetHost
import com.bitchat.android.ui.screens.settings.RemoveAccountActions
import com.bitchat.android.ui.screens.settings.RemoveAccountSheet
import com.bitchat.android.ui.screens.settings.RemoveAccountUiState
import com.bitchat.android.ui.screens.settings.SettingsActions
import com.bitchat.android.ui.screens.settings.SettingsScreen
import com.bitchat.android.ui.screens.settings.SettingsUiState
import com.bitchat.android.ui.theme.ThemePreference
import com.bitchat.android.ui.theme.ThemePreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Pure mapping helpers for Settings. */
object SettingsLogic {
    /** Design segmented control order: 0 = System, 1 = Dark, 2 = Light. */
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

    /**
     * Resolves `(balanceForBoldCopy, explicitWarningMessage)` for [RemoveAccountSheet].
     * Never suppresses an unreadable-wallet warning or a zero-balance guard warning (such as
     * "received KAS and has no backup").
     */
    fun removeAccountCopy(
        walletUnreadable: Boolean,
        balanceSompi: Long,
        hasActivePayments: Boolean,
        guardMessage: String?,
        unreadableMessage: String,
        unreadableSuffix: String
    ): Pair<String, String?> = when {
        walletUnreadable -> "" to "$unreadableMessage $unreadableSuffix".trim()
        !guardMessage.isNullOrBlank() && (hasActivePayments || balanceSompi <= 0L) -> "" to guardMessage
        // Preserve precision for sub-0.01 $KAS balances so 0.005 never truncates to "0.00".
        balanceSompi > 0L -> WalletHostLogic.formatDisplayAmount(balanceSompi) to null
        else -> "" to null
    }
}

/** Live Settings screen, recovery words gate, and Remove account sheet with wallet guard. */
@Composable
fun SettingsHost() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val account by FeedAccount.state.collectAsState()
    val themePref by ThemePreferenceManager.themeFlow.collectAsState()
    val loadPictures by PictureSettings.autoLoad.collectAsState()
    val torMode by TorPreferenceManager.modeFlow.collectAsState()
    val engine = remember(context) { KaspaWalletRuntime.engine(context) }
    val wallet by engine.state.collectAsState()

    var showWordsGate by remember { mutableStateOf(false) }
    var checkingRemove by remember { mutableStateOf(false) }
    var showRemoveSheet by remember { mutableStateOf(false) }
    var removeWarningMessage by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf(false) }

    BackHandler(enabled = showRemoveSheet) {
        if (!removing) showRemoveSheet = false
    }

    Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        SettingsScreen(
            state = SettingsUiState(
                themeIndex = SettingsLogic.themeToIndex(themePref),
                loadPictures = loadPictures,
                useTor = torMode == TorMode.ON,
                helpNearby = true
            ),
            on = SettingsActions(
                onBack = { ShellNavigator.handleBack { false } },
                onThemeChange = { idx ->
                    ThemePreferenceManager.set(context, SettingsLogic.indexToTheme(idx))
                },
                onLoadPicturesChange = { PictureSettings.set(context, it) },
                onUseTorChange = { on ->
                    TorPreferenceManager.set(context, if (on) TorMode.ON else TorMode.OFF)
                },
                onEditProfile = { ShellNavigator.open(Overlay.EDIT_PROFILE) },
                onBackUp = { ShellNavigator.open(Overlay.BACKUP) },
                onRecoveryWords = { showWordsGate = true },
                onRemoveAccount = {
                    if (!removing && !checkingRemove) {
                        removeWarningMessage = null
                        checkingRemove = true
                    }
                }
            )
        )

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
            val (balanceText, explicitWarning) = SettingsLogic.removeAccountCopy(
                walletUnreadable = account.walletUnreadable,
                balanceSompi = wallet.balanceSompi,
                hasActivePayments = wallet.payments.any { it.status.isActive },
                guardMessage = removeWarningMessage,
                unreadableMessage = FeedAccount.WALLET_UNREADABLE_MESSAGE,
                unreadableSuffix = unreadableSuffix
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
            removeWarningMessage = KaspaWalletGuard.checkWarningBeforeOverwrite(
                engine = engine,
                walletBackedUp = account.walletBackedUp
            )
            checkingRemove = false
            showRemoveSheet = true
        }
    }
}
