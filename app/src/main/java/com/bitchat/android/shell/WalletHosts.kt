package com.bitchat.android.shell

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.bitchat.android.R
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.feed.OwnProfile
import com.bitchat.android.feed.OwnProfileLoad
import com.bitchat.android.feed.PortableBackup
import com.bitchat.android.feed.ProfileMetadata
import com.bitchat.android.feed.ProfilePublisher
import com.bitchat.android.feed.ui.AccountScreens
import com.bitchat.android.kaspa.KaspaPaymentLifecycle
import com.bitchat.android.kaspa.KaspaQr
import com.bitchat.android.kaspa.KaspaWalletEngine
import com.bitchat.android.kaspa.KaspaWalletRuntime
import com.bitchat.android.kaspa.KaspaWalletUiModel
import com.bitchat.android.kaspa.PaymentHistoryItem
import com.bitchat.android.kaspa.PaymentRecord
import com.bitchat.android.kaspa.SendOutcome
import com.bitchat.android.kaspa.WalletContact
import com.bitchat.android.kaspa.WalletSendReview
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaUnit
import com.bitchat.android.ui.ScannerView
import com.bitchat.android.ui.kit.SheetHost
import com.bitchat.android.ui.screens.backup.BackupActions
import com.bitchat.android.ui.screens.backup.BackupScreen
import com.bitchat.android.ui.screens.backup.BackupUiState
import com.bitchat.android.ui.screens.wallet.AmountPreset
import com.bitchat.android.ui.screens.wallet.PaymentDetailActions
import com.bitchat.android.ui.screens.wallet.PaymentDetailSheet
import com.bitchat.android.ui.screens.wallet.PaymentDetailUiState
import com.bitchat.android.ui.screens.wallet.ReceiveActions
import com.bitchat.android.ui.screens.wallet.ReceiveSheet
import com.bitchat.android.ui.screens.wallet.ReceiveUiState
import com.bitchat.android.ui.screens.wallet.RecoveryWordsActions
import com.bitchat.android.ui.screens.wallet.RecoveryWordsGateActions
import com.bitchat.android.ui.screens.wallet.RecoveryWordsGateSheet
import com.bitchat.android.ui.screens.wallet.RecoveryWordsGateUiState
import com.bitchat.android.ui.screens.wallet.RecoveryWordsScreen
import com.bitchat.android.ui.screens.wallet.RecoveryWordsUiState
import com.bitchat.android.ui.screens.wallet.ReviewActions
import com.bitchat.android.ui.screens.wallet.ReviewSheet
import com.bitchat.android.ui.screens.wallet.ReviewUiState
import com.bitchat.android.ui.screens.wallet.SendActions
import com.bitchat.android.ui.screens.wallet.SendRecent
import com.bitchat.android.ui.screens.wallet.SendScreen
import com.bitchat.android.ui.screens.wallet.SendUiState
import com.bitchat.android.ui.screens.wallet.WalletActions
import com.bitchat.android.ui.screens.wallet.WalletProfileBanner
import com.bitchat.android.ui.screens.wallet.WalletScreen
import com.bitchat.android.ui.screens.wallet.WalletUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun Context.findActivityForSecureWindow(): Activity? {
    var c: Context = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

private object WindowFlagSecureRefCount {
    private class Entry(var count: Int, val originallySecure: Boolean)
    private val entries = java.util.WeakHashMap<android.view.Window, Entry>()

    fun acquire(window: android.view.Window) {
        val existing = entries[window]
        if (existing == null) {
            val hadSecure = (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
            entries[window] = Entry(count = 1, originallySecure = hadSecure)
        } else {
            existing.count++
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun release(window: android.view.Window) {
        val existing = entries[window] ?: return
        existing.count--
        if (existing.count <= 0) {
            entries.remove(window)
            if (!existing.originallySecure) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }
}

@Composable
internal fun ApplyFlagSecure() {
    val context = LocalContext.current
    DisposableEffect(context) {
        val window = context.findActivityForSecureWindow()?.window
        if (window != null) {
            WindowFlagSecureRefCount.acquire(window)
        }
        onDispose {
            if (window != null) {
                WindowFlagSecureRefCount.release(window)
            }
        }
    }
}

private fun openExplorer(context: Context, txId: String) {
    val url = KaspaPaymentLifecycle.explorerTransactionUrl(txId) ?: return
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }
}

/**
 * Reusable bottom sheet for payment details (used by Wallet and by chat payment cards ).
 */
@Composable
internal fun PaymentDetailSheetOverlay(
    detail: PaymentDetailUiState?,
    rawTxId: String?,
    retryPrefill: SendPrefill?,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    BackHandler(enabled = detail != null) { onDismiss() }
    Box(Modifier.fillMaxSize()) {
        SheetHost(
            visible = detail != null,
            onDismiss = onDismiss,
            scrimDescription = stringResource(R.string.p5_close)
        ) {
            detail?.let { d ->
                PaymentDetailSheet(
                    state = d,
                    on = PaymentDetailActions(
                        onRetry = {
                            if (d.canMakeNewPayment && retryPrefill != null) {
                                onDismiss()
                                ShellNavigator.openSend(retryPrefill)
                            }
                        },
                        onExplorer = { rawTxId?.let { openExplorer(context, it) } }
                    )
                )
            }
        }
    }
}

/**
 * Reusable Receive bottom sheet (used by Wallet and by the Tip sheet's "Add $KAS" action).
 */
@Composable
internal fun ReceiveSheetOverlay(
    visible: Boolean,
    address: String?,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val copiedMsg = stringResource(R.string.p5_wallet_address_copied)
    // Match BackHandler enabled state strictly to SheetHost visibility.
    val shown = visible && !address.isNullOrBlank()
    BackHandler(enabled = shown) { onDismiss() }
    val qr = remember(address) {
        address?.takeIf { it.isNotBlank() }?.let { KaspaQr.bitmap(it, 440)?.asImageBitmap() }
    }
    Box(Modifier.fillMaxSize()) {
        SheetHost(
            visible = shown,
            onDismiss = onDismiss,
            scrimDescription = stringResource(R.string.p5_close)
        ) {
            val addr = address.orEmpty()
            ReceiveSheet(
                state = ReceiveUiState(address = addr, qr = qr),
                on = ReceiveActions(
                    onCopy = {
                        copyText(context, "Kaspa address", addr)
                        ShellToast.show(copiedMsg)
                    },
                    onShare = {
                        runCatching {
                            val share = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, addr)
                            }
                            context.startActivity(Intent.createChooser(share, null))
                        }
                    }
                )
            )
        }
    }
}

/**
 * Reusable Recovery words warning gate bottom sheet (used by Wallet and Settings).
 */
@Composable
internal fun RecoveryWordsGateOverlay(
    visible: Boolean,
    onDismiss: () -> Unit
) {
    BackHandler(enabled = visible) { onDismiss() }
    Box(Modifier.fillMaxSize()) {
        SheetHost(
            visible = visible,
            onDismiss = onDismiss,
            scrimDescription = stringResource(R.string.p5_close)
        ) {
            RecoveryWordsGateSheet(
                state = RecoveryWordsGateUiState(),
                on = RecoveryWordsGateActions(
                    onShowWords = {
                        onDismiss()
                        ShellNavigator.open(Overlay.RECOVERY_WORDS)
                    },
                    onNotNow = onDismiss
                )
            )
        }
    }
}

/** Live Wallet screen. UI only; reads state directly from [KaspaWalletEngine]. */
@Composable
fun WalletHost() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val account by FeedAccount.state.collectAsState()
    val ownProfileJson by FeedAccount.ownProfileJson.collectAsState()
    val engine = remember(context) { KaspaWalletRuntime.engine(context) }
    val wallet by engine.state.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val alerts by FeedNetwork.alerts.collectAsState()
    val online = rememberIsOnline()
    val me = account.publicKeyHex?.lowercase()

    var fallbackAddr by remember(account.publicKeyHex) { mutableStateOf<String?>(null) }
    LaunchedEffect(account.publicKeyHex, wallet.address) {
        if (wallet.address == null && account.hasAccount) {
            fallbackAddr = withContext(Dispatchers.IO) { FeedAccount.walletAddress(context) }
        } else {
            fallbackAddr = null
        }
    }
    val inAppAddress = wallet.address ?: fallbackAddr

    var ownLoad by remember(me) { mutableStateOf<OwnProfileLoad?>(null) }
    var profileReloadAttempt by remember(me) { mutableStateOf(0) }
    var updatingProfileWallet by remember(me) { mutableStateOf(false) }

    LaunchedEffect(me, profileReloadAttempt) {
        if (me != null) {
            ownLoad = OwnProfile.load(context, me, account.createdHere)
        } else {
            ownLoad = null
        }
    }

    LaunchedEffect(Unit) {
        engine.refresh(forceFeeFetch = true, syncHistory = true)
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, engine) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            engine.runVisibleRefreshLoop(KaspaWalletEngine.WALLET_SCREEN_REFRESH_INTERVAL_MS)
        }
    }

    val ownAt = remember(ownProfileJson) { FeedAccount.ownProfileCreatedAt(context) }
    val effectiveProfile = remember(ownLoad, ownProfileJson, ownAt, profiles, me) {
        val fromOwnJson = ownProfileJson?.let { ProfileMetadata.parse(it) }
        val fromLoad = ownLoad?.profile
        when {
            fromOwnJson != null && (fromLoad == null || ownAt >= (ownLoad?.createdAt ?: 0)) -> fromOwnJson
            fromLoad != null -> fromLoad
            else -> me?.let { profiles[it] }
        }
    }
    val profileWalletBanner = remember(inAppAddress, effectiveProfile, ownLoad, account.walletUnreadable) {
        if (account.walletUnreadable) {
            null
        } else {
            when (
                val status = WalletHostLogic.profileWalletStatus(
                    inAppAddress = inAppAddress,
                    profileKaspaAddress = effectiveProfile?.kaspaAddress,
                    profileLoaded = ownLoad?.status == OwnProfileLoad.Status.READY
                )
            ) {
                is ProfileWalletStatus.DifferentWallet ->
                    WalletProfileBanner.DifferentWallet(KaspaAddress.shortDisplay(status.profileAddress))
                ProfileWalletStatus.NotPublished ->
                    WalletProfileBanner.NotPublished
                else -> null
            }
        }
    }

    val restoredToast = stringResource(R.string.p5_toast_restored)
    val profileUpdatedToast = stringResource(R.string.p5_wallet_profile_updated)
    val profilePendingToast = stringResource(R.string.p5_wallet_profile_saved_pending)
    val startRestore = AccountScreens.rememberRestoreFlow(
        onSaveBackup = { ShellNavigator.open(Overlay.BACKUP) },
        onRestored = {
            profileReloadAttempt++
            ShellToast.show(restoredToast)
        },
        onError = { ShellToast.show(it) }
    )

    val historyItems = remember(wallet.payments, wallet.receivedPayments, wallet.verifiedTipReceiptsByTxId, profiles, alerts) {
        KaspaWalletUiModel.buildMixedHistory(
            payments = wallet.payments,
            receivedPayments = wallet.receivedPayments,
            verifiedTipReceiptsByTxId = wallet.verifiedTipReceiptsByTxId,
            profiles = profiles,
            alerts = alerts
        )
    }
    val nowMs = System.currentTimeMillis()
    val nowSec = nowMs / 1000L
    val activityRows = remember(historyItems, nowSec) {
        historyItems.map { WalletHostLogic.activityRow(it, nowSec) }
    }
    val itemById = remember(historyItems, activityRows) {
        activityRows.zip(historyItems).associate { (row, item) -> row.id to item }
    }

    var showReceive by remember { mutableStateOf(false) }
    var showWordsGate by remember { mutableStateOf(false) }
    var selectedItemId by remember { mutableStateOf<String?>(null) }
    val addressUnavailableMsg = stringResource(R.string.p5_wallet_address_unavailable)
    val verifiedRelayNote = stringResource(R.string.p5_chat_pay_verified_relay_note)
    val verifiedDirectNote = stringResource(R.string.p5_chat_pay_verified_direct_note)

    val selectedItem = selectedItemId?.let { itemById[it] }
    val selectedDetail = selectedItem?.let {
        WalletHostLogic.paymentDetailOf(
            item = it,
            verifiedRelayNote = verifiedRelayNote,
            verifiedDirectNote = verifiedDirectNote
        )
    }
    val selectedRetryPrefill = (selectedItem as? PaymentHistoryItem.Sent)?.record?.let { rec ->
        SendPrefill(
            toAddress = rec.toAddress,
            amountText = KaspaUnit.plain(rec.amountSompi),
            recipientName = rec.recipientName
        )
    }

    Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        WalletScreen(
            state = WalletUiState(
                balance = ShellHints.balanceText(wallet.balanceSompi),
                offline = !online,
                offlineMinutes = WalletHostLogic.offlineMinutes(wallet.lastSyncedAtMs, nowMs),
                showBackupBanner = KaspaWalletUiModel.shouldShowBackupReminder(account, wallet),
                activity = activityRows,
                unreadableMessage = if (account.walletUnreadable) FeedAccount.WALLET_UNREADABLE_MESSAGE else null,
                profileBanner = profileWalletBanner,
                updatingProfileWallet = updatingProfileWallet,
                apiUnreachable = online && wallet.apiUnreachable
            ),
            on = WalletActions(
                onBack = { ShellNavigator.handleBack { false } },
                onSend = { ShellNavigator.openSend(null) },
                onReceive = {
                    if (inAppAddress.isNullOrBlank()) {
                        ShellToast.show(addressUnavailableMsg)
                    } else {
                        showReceive = true
                    }
                },
                onBackUpNow = { showWordsGate = true },
                onOpenActivity = { id -> selectedItemId = id },
                onRecoveryWords = { showWordsGate = true },
                onBackupFile = { ShellNavigator.open(Overlay.BACKUP) },
                onRestoreUnreadable = { ShellNavigator.openWelcome(WelcomeStep.IMPORT) },
                onUseThisWallet = {
                    val addr = inAppAddress
                    if (addr.isNullOrBlank()) {
                        ShellToast.show(addressUnavailableMsg)
                    } else if (!updatingProfileWallet) {
                        updatingProfileWallet = true
                        scope.launch {
                            try {
                                when (val r = ProfilePublisher.publishKaspaAddress(context, addr)) {
                                    is ProfilePublisher.KaspaPublishResult.Added -> {
                                        profileReloadAttempt++
                                        ShellToast.show(if (r.confirmed) profileUpdatedToast else profilePendingToast)
                                    }
                                    is ProfilePublisher.KaspaPublishResult.LoadFailed -> {
                                        profileReloadAttempt++
                                        ShellToast.show(r.message)
                                    }
                                    is ProfilePublisher.KaspaPublishResult.Failed -> ShellToast.show(r.message)
                                    else -> {}
                                }
                            } finally {
                                updatingProfileWallet = false
                            }
                        }
                    }
                },
                onRestoreBackup = { startRestore() }
            )
        )

        ReceiveSheetOverlay(
            visible = showReceive,
            address = inAppAddress,
            onDismiss = { showReceive = false }
        )

        RecoveryWordsGateOverlay(
            visible = showWordsGate,
            onDismiss = { showWordsGate = false }
        )

        PaymentDetailSheetOverlay(
            detail = selectedDetail,
            rawTxId = selectedItem?.txId,
            retryPrefill = selectedRetryPrefill,
            onDismiss = { selectedItemId = null }
        )
    }
}

/** Live Send screen + Review bottom sheet. */
@Composable
fun SendHost() {
    val context = LocalContext.current
    val engine = remember(context) { KaspaWalletRuntime.engine(context) }
    val wallet by engine.state.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val online = rememberIsOnline()
    val nearbyGateway = rememberNearbyGateway(active = !online)
    val prefill = ShellNavigator.sendPrefill

    LaunchedEffect(Unit) {
        engine.refresh(forceFeeFetch = true)
    }

    val contacts = remember(profiles) { KaspaWalletUiModel.knownContactsWithKaspaAddress(profiles) }
    val recents = remember(contacts, profiles) {
        contacts.take(6).map { c ->
            SendRecent(
                pubkey = c.pubkeyHex,
                name = c.displayName,
                shortName = WalletHostLogic.shortFirstName(c.displayName),
                avatarUrl = profiles[c.pubkeyHex]?.picture?.takeIf { it.startsWith("https://") }
            )
        }
    }

    var toText by remember(prefill) { mutableStateOf(prefill?.toAddress.orEmpty()) }
    var pickedContact by remember(prefill) {
        mutableStateOf<WalletContact?>(
            prefill?.let { p ->
                contacts.firstOrNull { it.kaspaAddress.equals(p.toAddress, ignoreCase = true) }
                    ?: p.recipientName?.let { WalletContact("", it, p.toAddress) }
            }
        )
    }
    var amountText by remember(prefill) { mutableStateOf(prefill?.amountText.orEmpty()) }
    var showScanner by remember { mutableStateOf(false) }
    var pendingReview by remember { mutableStateOf<WalletSendReview?>(null) }
    var localSending by remember { mutableStateOf(false) }
    val globalSending by WalletSendScope.isSending.collectAsState()
    val sending = localSending || globalSending
    // Live check for click/back callbacks so same-frame taps before recomposition cannot bypass the guard.
    fun isCurrentlySending(): Boolean = localSending || WalletSendScope.isSending.value

    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) showScanner = true }

    val resolved = remember(toText, contacts, pickedContact) {
        WalletHostLogic.resolveRecipient(toText, contacts, pickedContact)
    }
    val resolvedAddress = resolved?.address
    val feePreview = remember(wallet.spendableUtxos, amountText, wallet.feeRateSompiPerGram, resolvedAddress) {
        KaspaWalletUiModel.previewSendFeeDetails(
            spendableUtxos = wallet.spendableUtxos,
            amountText = amountText,
            feeRateSompiPerGram = wallet.feeRateSompiPerGram,
            recipientAddress = resolvedAddress
        )
    }
    val amountSompi = remember(amountText) { KaspaUnit.sompiFromUserText(amountText) }
    val insufficient = feePreview.warning == "Not enough KAS"
    val addressWarning = remember(toText, resolvedAddress) {
        if (toText.isBlank() || resolvedAddress != null) null
        else if (KaspaAddress.problemOf(toText) == KaspaAddress.Problem.OTHER_NETWORK) {
            // Use neutral string resource.
            val prefix = toText.trim().substringBefore(':', "other-network")
            context.getString(R.string.p5_wallet_other_network, prefix)
        } else {
            context.getString(R.string.p5_wallet_invalid_address)
        }
    }
    val otherWarning = when {
        addressWarning != null -> addressWarning
        feePreview.warning != null && !insufficient -> feePreview.warning
        else -> null
    }
    val reviewEnabled = !sending &&
        pendingReview == null &&
        resolvedAddress != null &&
        amountSompi != null &&
        amountSompi > 0L &&
        feePreview.warning == null

    val queuedMsg = stringResource(R.string.p5_wallet_queued_offline)
    val checkingMsg = stringResource(R.string.p5_wallet_checking_network)
    val feeUpdatedMsg = stringResource(R.string.p5_wallet_fee_updated)

    BackHandler(enabled = pendingReview != null || sending) {
        if (!isCurrentlySending()) pendingReview = null
    }

    Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        SendScreen(
            state = SendUiState(
                toText = toText,
                recents = recents,
                amountText = amountText,
                fee = WalletHostLogic.formatFeeLabel(feePreview.estimatedFeeSompi),
                balance = ShellHints.balanceText(wallet.balanceSompi),
                insufficient = insufficient,
                reviewEnabled = reviewEnabled,
                warningText = otherWarning,
                foldedChangeNotice = feePreview.foldedChangeNotice,
                highNetworkFee = wallet.highNetworkFee
            ),
            on = SendActions(
                onToChange = { raw ->
                    toText = raw
                    pickedContact = null
                },
                onScan = {
                    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                    if (granted) showScanner = true else cameraPermission.launch(Manifest.permission.CAMERA)
                },
                onPickRecent = { pub ->
                    val c = contacts.firstOrNull { it.pubkeyHex == pub } ?: return@SendActions
                    pickedContact = c
                    toText = c.displayName
                },
                onAmountChange = { raw -> amountText = KaspaUnit.sanitizeAmountInput(raw) },
                onPreset = { preset ->
                    amountText = when (preset) {
                        AmountPreset.ONE -> "1"
                        AmountPreset.FIVE -> "5"
                        AmountPreset.TEN -> "10"
                        AmountPreset.MAX -> {
                            val maxSompi = KaspaWalletUiModel.maxSendSompi(
                                wallet.spendableUtxos,
                                wallet.feeRateSompiPerGram,
                                resolvedAddress
                            )
                            KaspaUnit.plain(maxSompi)
                        }
                    }
                },
                onReview = {
                    if (isCurrentlySending()) return@SendActions
                    val dest = resolved ?: return@SendActions
                    pendingReview = KaspaWalletUiModel.buildSendReview(
                        toAddress = dest.address,
                        amountText = amountText,
                        estimatedFeeSompi = feePreview.estimatedFeeSompi,
                        recipientName = dest.displayName,
                        foldedChangeNotice = feePreview.foldedChangeNotice,
                        highNetworkFee = wallet.highNetworkFee
                    )
                },
                onBack = { if (!isCurrentlySending()) ShellNavigator.handleBack { false } }
            )
        )

        SheetHost(
            visible = pendingReview != null,
            onDismiss = { if (!isCurrentlySending()) pendingReview = null },
            scrimDescription = stringResource(R.string.p5_close),
            dismissible = !sending && !isCurrentlySending()
        ) {
            pendingReview?.let { review ->
                val totalSompi = try {
                    Math.addExact(review.amountSompi, review.estimatedFeeSompi)
                } catch (_: ArithmeticException) {
                    review.amountSompi
                }
                ReviewSheet(
                    state = ReviewUiState(
                        amount = KaspaUnit.plain(review.amountSompi),
                        toName = review.recipientName ?: KaspaAddress.shortDisplay(review.toAddress),
                        address = review.toAddress,
                        fee = WalletHostLogic.formatFeeLabel(review.estimatedFeeSompi),
                        total = KaspaUnit.plain(totalSompi),
                        offline = WalletHostLogic.offlineNote(online, nearbyGateway),
                        foldedChangeNotice = review.foldedChangeNotice,
                        highNetworkFee = review.highNetworkFee,
                        sending = sending
                    ),
                    on = ReviewActions(
                        onConfirm = {
                            if (pendingReview !== review || isCurrentlySending()) return@ReviewActions
                            val appCtx = context.applicationContext
                            localSending = true
                            // Atomically prevent duplicate sends across same-frame taps
                            // and Activity recreation, with guaranteed finally cleanup and SEND-only close guard.
                            val launched = WalletSendScope.tryLaunchExclusiveSend {
                                try {
                                    val res = engine.sendPayment(
                                        toAddress = review.toAddress,
                                        amountSompi = review.amountSompi,
                                        recipientName = review.recipientName,
                                        expectedFeeSompi = review.estimatedFeeSompi,
                                        allowHighFeeRate = review.highNetworkFee
                                    )
                                    when (res) {
                                        is SendOutcome.Sent -> {
                                            pendingReview = null
                                            ShellToast.show(appCtx.getString(R.string.p5_wallet_sent, KaspaUnit.plain(review.amountSompi)))
                                            if (ShellNavigator.overlay == Overlay.SEND) ShellNavigator.closeOverlay()
                                        }
                                        is SendOutcome.QueuedOffline -> {
                                            pendingReview = null
                                            ShellToast.show(queuedMsg)
                                            if (ShellNavigator.overlay == Overlay.SEND) ShellNavigator.closeOverlay()
                                        }
                                        is SendOutcome.OutcomeUnknown -> {
                                            pendingReview = null
                                            ShellToast.show(checkingMsg)
                                            if (ShellNavigator.overlay == Overlay.SEND) ShellNavigator.closeOverlay()
                                        }
                                        is SendOutcome.Failed -> {
                                            pendingReview = null
                                            val isFeeUpdate = res.message == KaspaWalletEngine.HIGH_NETWORK_FEE_MESSAGE ||
                                                res.message.contains("more than shown", ignoreCase = true)
                                            ShellToast.show(if (isFeeUpdate) feeUpdatedMsg else res.message)
                                        }
                                    }
                                } finally {
                                    localSending = false
                                }
                            }
                            if (launched == null) {
                                localSending = false
                            }
                        }
                    )
                )
            }
        }
    }

    if (showScanner) {
        AlertDialog(
            onDismissRequest = { showScanner = false },
            title = { Text(stringResource(R.string.p5_wallet_scan_title)) },
            text = {
                Box(Modifier.fillMaxWidth().size(280.dp)) {
                    ScannerView(onScan = { code ->
                        toText = KaspaAddress.fromScanned(code)
                        pickedContact = null
                        showScanner = false
                    })
                }
            },
            confirmButton = {
                TextButton(onClick = { showScanner = false }) { Text(stringResource(R.string.p5_cancel)) }
            }
        )
    }
}

/** Live 24-word recovery words screen, with FLAG_SECURE and 24-word backup flag guard. */
@Composable
fun RecoveryWordsHost() {
    val context = LocalContext.current
    ApplyFlagSecure()

    // Read off the main thread into local non-saved state; never logged.
    var words by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) {
        val appCtx = context.applicationContext
        words = withContext(Dispatchers.IO) { FeedAccount.walletRecoveryWords(appCtx).orEmpty() }
    }
    val savedMsg = stringResource(R.string.p5_wallet_words_saved)
    val unavailableMsg = stringResource(R.string.p5_wallet_words_unavailable)

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        RecoveryWordsScreen(
            state = RecoveryWordsUiState(words = words),
            on = RecoveryWordsActions(
                onBack = { ShellNavigator.handleBack { false } },
                onDone = {
                    if (WalletHostLogic.shouldMarkWalletBackedUpOnDone(words)) {
                        FeedAccount.markWalletBackedUp(context)
                        ShellToast.show(savedMsg)
                    } else {
                        ShellToast.show(unavailableMsg)
                    }
                    ShellNavigator.closeOverlay()
                }
            )
        )
    }
}

/** Live encrypted Back up account screen, with FLAG_SECURE and PortableBackup. */
@Composable
fun BackupHost() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    ApplyFlagSecure()

    var password by remember { mutableStateOf("") }
    var repeatPassword by remember { mutableStateOf("") }
    var pendingPassword by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    val savedMsg = stringResource(R.string.p5_backup_saved)
    val failedKeysMsg = stringResource(R.string.p5_backup_failed_keys)
    val failedWriteMsg = stringResource(R.string.p5_backup_failed_write)
    val backupRetryMsg = stringResource(R.string.p5_backup_retry)

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val pw = pendingPassword
        pendingPassword = null
        if (uri == null) return@rememberLauncherForActivityResult
        val appCtx = context.applicationContext
        if (pw.isNullOrEmpty()) {
            // Activity recreation while the document picker was open cleared the in-memory password;
            // remove the empty stub file and tell the user to try again.
            scope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                runCatching { android.provider.DocumentsContract.deleteDocument(appCtx.contentResolver, uri) }
            }
            ShellToast.show(backupRetryMsg)
            return@rememberLauncherForActivityResult
        }
        saving = true
        scope.launch {
            val okMsg: Pair<Boolean, String> = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                val priv = FeedAccount.privateKeyHex(appCtx)
                val seed = FeedAccount.walletSeedHex(appCtx)
                val result = if (priv == null || seed == null) {
                    false to failedKeysMsg
                } else {
                    try {
                        val encodedBytes = PortableBackup.encrypt(priv, seed, pw).toByteArray(Charsets.UTF_8)
                        val stream = appCtx.contentResolver.openOutputStream(uri)
                        if (stream == null) {
                            false to failedWriteMsg
                        } else {
                            stream.use {
                                it.write(encodedBytes)
                                it.flush()
                            }
                            val readBack = appCtx.contentResolver.openInputStream(uri)?.use { input ->
                                val maxRead = encodedBytes.size + 1
                                val buf = ByteArray(4096)
                                val out = java.io.ByteArrayOutputStream(encodedBytes.size)
                                var total = 0
                                while (true) {
                                    val n = input.read(buf)
                                    if (n <= 0) break
                                    total += n
                                    if (total > maxRead) return@use null
                                    out.write(buf, 0, n)
                                }
                                out.toByteArray()
                            }
                            if (readBack != null && readBack.contentEquals(encodedBytes)) {
                                FeedAccount.markWalletBackedUp(appCtx)
                                FeedAccount.markBackupOpened(appCtx)
                                true to savedMsg
                            } else {
                                false to failedWriteMsg
                            }
                        }
                    } catch (_: Exception) {
                        false to failedWriteMsg
                    }
                }
                if (!result.first) {
                    // Remove the empty or truncated document on any key/encrypt/write/verify failure.
                    runCatching { android.provider.DocumentsContract.deleteDocument(appCtx.contentResolver, uri) }
                }
                result
            }
            saving = false
            ShellToast.show(okMsg.second)
            if (okMsg.first && ShellNavigator.overlay == Overlay.BACKUP) {
                ShellNavigator.closeOverlay()
            }
        }
    }

    // Consume Back while Argon2 encryption and file write are running.
    BackHandler(enabled = saving) {}

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        BackupScreen(
            state = BackupUiState(
                password = password,
                repeatPassword = repeatPassword,
                saving = saving
            ),
            on = BackupActions(
                onBack = { if (!saving) ShellNavigator.handleBack { false } },
                onPasswordChange = { password = it },
                onRepeatChange = { repeatPassword = it },
                onSave = {
                    if (!saving && PortableBackup.isPasswordStrongEnough(password) && password == repeatPassword) {
                        pendingPassword = password
                        password = ""
                        repeatPassword = ""
                        saveLauncher.launch("account-backup.json")
                    }
                }
            )
        )
    }
}
