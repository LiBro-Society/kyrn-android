package app.kyrn.shell

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.kyrn.R
import app.kyrn.base.BaseCancelFeeQuote
import app.kyrn.base.BaseFeeQuote
import app.kyrn.base.BaseHistoryClient
import app.kyrn.base.BaseHistoryDirection
import app.kyrn.base.BaseHistoryTransfer
import app.kyrn.base.BaseSendAmountInput
import app.kyrn.base.BaseSendFailureReason
import app.kyrn.base.BaseSendKind
import app.kyrn.base.BaseSendOutcome
import app.kyrn.base.BaseWalletEngine
import app.kyrn.base.BaseWalletRuntime
import app.kyrn.base.BaseWalletSnapshot
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.OwnProfile
import app.kyrn.feed.OwnProfileLoad
import app.kyrn.feed.PortableBackup
import app.kyrn.feed.ProfileMetadata
import app.kyrn.feed.ProfilePublisher
import app.kyrn.feed.ui.AccountScreens
import app.kyrn.kaspa.KaspaPaymentLifecycle
import app.kyrn.kaspa.KaspaQr
import app.kyrn.kaspa.KaspaWalletEngine
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.kaspa.KaspaWalletUiModel
import app.kyrn.kaspa.PaymentHistoryItem
import app.kyrn.kaspa.PaymentRecord
import app.kyrn.kaspa.SendOutcome
import app.kyrn.kaspa.WalletContact
import app.kyrn.kaspa.WalletSendReview
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.ui.QrScannerView
import app.kyrn.ui.kit.AppTextButton
import app.kyrn.ui.kit.IconButton48
import app.kyrn.ui.kit.SheetHost
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.backup.BackupActions
import app.kyrn.ui.screens.backup.BackupScreen
import app.kyrn.ui.screens.backup.BackupUiState
import app.kyrn.ui.screens.wallet.BaseCancelConfirmActions
import app.kyrn.ui.screens.wallet.BaseCancelConfirmSheet
import app.kyrn.ui.screens.wallet.BaseCancelConfirmUiState
import app.kyrn.ui.screens.wallet.BaseCancelQuoteState
import app.kyrn.ui.screens.wallet.BasePaymentDetailActions
import app.kyrn.ui.screens.wallet.BasePaymentDetailSheet
import app.kyrn.ui.screens.wallet.BasePaymentDetailUiState
import app.kyrn.ui.screens.wallet.BaseReviewActions
import app.kyrn.ui.screens.wallet.BaseReviewSheet
import app.kyrn.ui.screens.wallet.BaseSendUiState
import app.kyrn.ui.screens.wallet.HowToGetEthActions
import app.kyrn.ui.screens.wallet.HowToGetEthSheet
import app.kyrn.ui.screens.wallet.PaymentDetailActions
import app.kyrn.ui.screens.wallet.PaymentDetailSheet
import app.kyrn.ui.screens.wallet.PaymentDetailUiState
import app.kyrn.net.RouteController
import app.kyrn.net.RouteMode
import app.kyrn.swap.SwapAsset
import app.kyrn.swap.SwapQuote
import app.kyrn.swap.SwapResult
import app.kyrn.swap.SwapRouter
import app.kyrn.swap.SwapStatus
import app.kyrn.swap.SwapTrade
import app.kyrn.swap.SwapTradeStore
import app.kyrn.ui.screens.wallet.FundWithCoinActions
import app.kyrn.ui.screens.wallet.FundWithCoinSheet
import app.kyrn.ui.screens.wallet.FundWithCoinUiState
import app.kyrn.ui.screens.wallet.ReceiveActions
import app.kyrn.ui.screens.wallet.ReceiveNetwork
import app.kyrn.ui.screens.wallet.ReceiveSheet
import app.kyrn.ui.screens.wallet.ReceiveUiState
import app.kyrn.ui.screens.wallet.RecoveryWordsActions
import app.kyrn.ui.screens.wallet.RecoveryWordsGateActions
import app.kyrn.ui.screens.wallet.RecoveryWordsGateSheet
import app.kyrn.ui.screens.wallet.RecoveryWordsGateUiState
import app.kyrn.ui.screens.wallet.RecoveryWordsScreen
import app.kyrn.ui.screens.wallet.RecoveryWordsUiState
import app.kyrn.ui.screens.wallet.ReviewActions
import app.kyrn.ui.screens.wallet.ReviewSheet
import app.kyrn.ui.screens.wallet.ReviewUiState
import app.kyrn.ui.screens.wallet.SendActions
import app.kyrn.ui.screens.wallet.SendRecent
import app.kyrn.ui.screens.wallet.SendScreen
import app.kyrn.ui.screens.wallet.SendUiState
import app.kyrn.ui.screens.wallet.WalletActions
import app.kyrn.ui.screens.wallet.WalletProfileBanner
import app.kyrn.ui.screens.wallet.WalletScreen
import app.kyrn.ui.screens.wallet.WalletUiState
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigInteger
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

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

private object WindowHideOverlayRefCount {
    private class Entry(var count: Int)
    private val entries = java.util.WeakHashMap<android.view.Window, Entry>()

    fun acquire(window: android.view.Window) {
        val existing = entries[window]
        if (existing == null) {
            entries[window] = Entry(count = 1)
        } else {
            existing.count++
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { window.setHideOverlayWindows(true) }
        }
    }

    fun release(window: android.view.Window) {
        val existing = entries[window] ?: return
        existing.count--
        if (existing.count <= 0) {
            entries.remove(window)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { window.setHideOverlayWindows(false) }
            }
        }
    }
}

@Composable
internal fun ApplyHideOverlayWindows() {
    val context = LocalContext.current
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window
        ?: context.findActivityForSecureWindow()?.window
    DisposableEffect(window, view) {
        view.filterTouchesWhenObscured = true
        if (window != null) {
            window.decorView.filterTouchesWhenObscured = true
            WindowHideOverlayRefCount.acquire(window)
        }
        onDispose {
            if (window != null) {
                WindowHideOverlayRefCount.release(window)
            }
        }
    }
}

@Composable
internal fun ApplyFlagSecure() {
    ApplyHideOverlayWindows()
    val context = LocalContext.current
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window
        ?: context.findActivityForSecureWindow()?.window
    DisposableEffect(window) {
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

internal fun openBasescan(context: Context, txHash: String) {
    val url = BaseWalletUiLogic.basescanTxUrl(txHash) ?: return
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}

private fun openAppSettings(context: Context) {
    runCatching {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null)
        ).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}

private data class BaseQuotedFee(
    val asset: AssetId,
    val toAddress: String,
    val quote: BaseFeeQuote
)

private data class ActiveBaseReview(
    val asset: AssetId,
    val recipient: String,
    val amountInput: BaseSendAmountInput,
    val initialAmount: AssetAmount
)

internal fun formatSentTimestamp(timestampMs: Long, nowMs: Long): String {
    val sentCal = Calendar.getInstance().apply { timeInMillis = timestampMs }
    val nowCal = Calendar.getInstance().apply { timeInMillis = nowMs }
    val sameDay = sentCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR) &&
        sentCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)
    return if (sameDay) {
        "Today " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(timestampMs))
    } else {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(timestampMs))
    }
}

private sealed class CancelQuoteFetch {
    data object Loading : CancelQuoteFetch()
    data class Quoted(val quote: BaseCancelFeeQuote) : CancelQuoteFetch()
    data class Failed(val message: String) : CancelQuoteFetch()
}

@Composable
internal fun PaymentDetailSheetOverlay(
    detail: PaymentDetailUiState?,
    rawTxId: String?,
    retryPrefill: SendPrefill?,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val idCopiedMsg = stringResource(R.string.p5_wallet_tx_id_copied)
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
                        onExplorer = { rawTxId?.let { openExplorer(context, it) } },
                        onCopyTxId = {
                            rawTxId?.takeIf { it.isNotBlank() }?.let { id ->
                                copyText(context, "Payment ID", id)
                                ShellToast.show(idCopiedMsg)
                            }
                        }
                    )
                )
            }
        }
    }
}

@Composable
internal fun BasePaymentDetailSheetOverlay(
    detail: BasePaymentDetailUiState?,
    onDismiss: () -> Unit,
    onAddEth: () -> Unit
) {
    val context = LocalContext.current
    val addressCopiedMsg = stringResource(R.string.p5_wallet_address_copied)
    val txIdCopiedMsg = stringResource(R.string.p5_wallet_tx_id_copied)
    BackHandler(enabled = detail != null) { onDismiss() }
    Box(Modifier.fillMaxSize()) {
        SheetHost(
            visible = detail != null,
            onDismiss = onDismiss,
            scrimDescription = stringResource(R.string.p5_close)
        ) {
            detail?.let { d ->
                BasePaymentDetailSheet(
                    state = d.copy(canCancel = false),
                    on = BasePaymentDetailActions(
                        onAddEth = onAddEth,
                        onViewBasescan = { openBasescan(context, d.txHash) },
                        onCopyToAddress = {
                            copyText(context, "Base address", d.toFullAddress)
                            ShellToast.show(addressCopiedMsg)
                        },
                        onCopyTxHash = {
                            copyText(context, "Payment ID", d.txHash)
                            ShellToast.show(txIdCopiedMsg)
                        }
                    )
                )
            }
        }
    }
}

@Composable
internal fun BaseIncomingDetailSheetOverlay(
    entry: BaseChatPaymentEntry?,
    senderName: String,
    ownBaseAddress: String? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val txIdCopiedMsg = stringResource(R.string.p5_wallet_tx_id_copied)
    val c = AppTheme.colors
    val shown = entry?.takeIf { it.amountOrNull() != null }
    BackHandler(enabled = shown != null) { onDismiss() }
    Box(Modifier.fillMaxSize()) {
        SheetHost(
            visible = shown != null,
            onDismiss = onDismiss,
            scrimDescription = stringResource(R.string.p5_close)
        ) {
            shown?.let { e ->
                val amount = e.amountOrNull() ?: return@let
                val amountText = if (amount.asset == AssetId.USDC_BASE) {
                    BaseWalletUiLogic.formatUsdcAmount(amount)
                } else {
                    BaseWalletUiLogic.formatEthAmount(amount)
                }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = stringResource(R.string.p5_chat_pay_unverified_title, senderName),
                            style = AppTheme.type.caption,
                            color = c.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            text = amountText,
                            style = AppTheme.type.headline,
                            color = c.text,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    val otherWallet = !e.verified && BaseChatPayLogic.targetsDifferentWallet(e.address, ownBaseAddress)
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        when {
                            e.verified -> {
                                Text(
                                    text = stringResource(R.string.p5_chat_pay_base_confirmed),
                                    style = AppTheme.type.bodySemi,
                                    color = c.text
                                )
                                Text(
                                    text = stringResource(R.string.p5_chat_pay_base_checked),
                                    style = AppTheme.type.microMedium,
                                    color = c.accent
                                )
                            }
                            otherWallet -> {
                                Text(
                                    text = stringResource(R.string.p5_chat_pay_other_wallet_status),
                                    style = AppTheme.type.bodySemi,
                                    color = c.warn
                                )
                                Text(
                                    text = stringResource(
                                        R.string.p5_chat_pay_other_wallet_detail,
                                        BaseWalletUiLogic.shortEip55Address(e.address)
                                    ),
                                    style = AppTheme.type.small,
                                    color = c.muted,
                                    textAlign = TextAlign.Center
                                )
                            }
                            else -> {
                                Text(
                                    text = stringResource(R.string.p5_chat_pay_base_not_confirmed),
                                    style = AppTheme.type.bodySemi,
                                    color = c.muted
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.p5_wallet_base_row_id),
                            style = AppTheme.type.small,
                            color = c.muted,
                            maxLines = 1,
                            softWrap = false
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = e.txHash.take(10) + "…" + e.txHash.takeLast(4),
                                style = AppTheme.type.caption,
                                color = c.text,
                                maxLines = 1
                            )
                            IconButton48(
                                icon = AppIcons.Copy,
                                contentDescription = stringResource(R.string.p5_wallet_base_copy_payment_id),
                                onClick = {
                                    copyText(context, "Payment ID", e.txHash)
                                    ShellToast.show(txIdCopiedMsg)
                                },
                                tint = c.text,
                                iconSize = 18.dp
                            )
                        }
                    }
                    AppTextButton(
                        text = stringResource(R.string.p5_wallet_base_view_basescan),
                        onClick = { openBasescan(context, e.txHash) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

private fun swapTerminalToastMessage(context: Context, trade: SwapTrade): String? = when (trade.status) {
    SwapStatus.DONE -> context.getString(
        R.string.p5_swap_toast_done,
        trade.expectedReceiveAmount,
        trade.destAsset.symbol
    )
    SwapStatus.EXPIRED -> context.getString(R.string.p5_swap_toast_expired)
    SwapStatus.REFUNDED -> context.getString(R.string.p5_swap_toast_refunded)
    SwapStatus.FAILED -> context.getString(R.string.p5_swap_toast_failed)
    else -> null
}

@Composable
internal fun ReceiveSheetOverlay(
    visible: Boolean,
    address: String?,
    onDismiss: () -> Unit,
    baseAddress: String? = null,
    initialNetwork: ReceiveNetwork = ReceiveNetwork.BASE,
    showNetworkPicker: Boolean = false,
    showFiatHint: Boolean = false,
    onFundingSwapCompleted: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val copiedMsg = stringResource(R.string.p5_wallet_address_copied)
    val depositCopiedMsg = stringResource(R.string.p5_swap_deposit_copied)
    val tradeIdCopiedMsg = stringResource(R.string.p5_swap_trade_id_copied)
    var selectedNetwork by remember(visible, initialNetwork) { mutableStateOf(initialNetwork) }
    val activeNetwork = if (showNetworkPicker) selectedNetwork else initialNetwork
    var showFundSheet by remember(visible, activeNetwork) { mutableStateOf(false) }
    val shown = if (showNetworkPicker) visible else (visible && !address.isNullOrBlank())
    BackHandler(enabled = shown) {
        if (showFundSheet) showFundSheet = false else onDismiss()
    }
    val activeAddress = when (activeNetwork) {
        ReceiveNetwork.KAS -> address?.takeIf { it.isNotBlank() }
        ReceiveNetwork.BASE -> baseAddress?.takeIf { it.isNotBlank() }
    }
    val qr = remember(activeAddress) {
        activeAddress?.let { KaspaQr.bitmap(it, 440)?.asImageBitmap() }
    }

    val account by FeedAccount.state.collectAsState()
    val ownerPub = account.publicKeyHex.orEmpty().lowercase()
    val torMode by RouteController.modeFlow.collectAsState()
    val torEnabled = torMode == RouteMode.TOR
    val router = remember { SwapRouter() }
    val destOptions = remember { listOf(SwapAsset.USDC_BASE, SwapAsset.ETH_BASE) }
    var destAsset by remember(showFundSheet, ownerPub) { mutableStateOf(destOptions.first()) }
    val sourceOptions = remember(destAsset) { SwapRouter.sourceOptionsFor(destAsset) }
    var sourceAsset by remember(destAsset, ownerPub) { mutableStateOf(sourceOptions.firstOrNull() ?: SwapAsset.BTC) }
    var amountInput by remember(showFundSheet, ownerPub) { mutableStateOf("") }
    var refundInput by remember(showFundSheet, sourceAsset, ownerPub) {
        mutableStateOf(if (sourceAsset.isEvmAddress) baseAddress.orEmpty() else "")
    }
    var loadingQuote by remember(showFundSheet, ownerPub) { mutableStateOf(false) }
    var creatingTrade by remember(showFundSheet, ownerPub) { mutableStateOf(false) }
    var quote by remember(showFundSheet, ownerPub) { mutableStateOf<SwapQuote?>(null) }
    var activeTrade by remember(showFundSheet, ownerPub) { mutableStateOf<SwapTrade?>(null) }
    var swapError by remember(showFundSheet, ownerPub) { mutableStateOf<String?>(null) }
    var recentTrades by remember(showFundSheet, ownerPub) { mutableStateOf<List<SwapTrade>>(emptyList()) }
    var quoteSeq by remember(showFundSheet, ownerPub) { mutableIntStateOf(0) }
    var tradeSeq by remember(showFundSheet, ownerPub) { mutableIntStateOf(0) }

    LaunchedEffect(torEnabled, ownerPub, address, baseAddress) {
        quote = null
        quoteSeq++
    }

    LaunchedEffect(showFundSheet, ownerPub) {
        if (!showFundSheet || ownerPub.isEmpty()) {
            recentTrades = emptyList()
        } else {
            val capturedOwner = ownerPub
            val capturedGen = SwapTradeStore.wipeGeneration()
            val loaded = withContext(Dispatchers.IO) {
                SwapTradeStore.getInstance(context).listForOwner(
                    ownerPubkey = capturedOwner,
                    expectedWipeGeneration = capturedGen,
                    shouldContinue = {
                        !FeedAccount.state.value.wiping &&
                            FeedAccount.state.value.publicKeyHex?.lowercase() == capturedOwner
                    }
                )
            }
            if (SwapTradeStore.wipeGeneration() == capturedGen &&
                FeedAccount.state.value.publicKeyHex?.lowercase() == capturedOwner &&
                !FeedAccount.state.value.wiping
            ) {
                recentTrades = loaded
            }
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(showFundSheet, ownerPub, activeTrade?.tradeId, activeTrade?.status, lifecycleOwner) {
        val t = activeTrade ?: return@LaunchedEffect
        val capturedOwner = ownerPub
        if (!showFundSheet || capturedOwner.isEmpty() || t.status.isTerminal) return@LaunchedEffect
        val capturedGen = SwapTradeStore.wipeGeneration()
        val intervalMs = SwapRouter.STATUS_POLL_INTERVAL_MS
        val maxPolls = SwapRouter.MAX_STATUS_POLLS
        var polls = 0
        while (polls < maxPolls) {
            val nowBefore = System.currentTimeMillis()
            val pastExpiryGrace = t.expiresAtMs != null && nowBefore > t.expiresAtMs + 60_000L
            val needImmediateRefresh = polls == 0 && (pastExpiryGrace || (nowBefore - t.updatedAtMs) >= intervalMs)
            if (!needImmediateRefresh) {
                delay(intervalMs)
            }
            polls++
            if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                if (pastExpiryGrace) break
                continue
            }
            if (SwapTradeStore.wipeGeneration() != capturedGen ||
                FeedAccount.state.value.wiping ||
                FeedAccount.state.value.publicKeyHex?.lowercase() != capturedOwner
            ) break
            val res = withContext(Dispatchers.IO) { router.refreshStatus(t) }
            if (SwapTradeStore.wipeGeneration() != capturedGen ||
                FeedAccount.state.value.wiping ||
                FeedAccount.state.value.publicKeyHex?.lowercase() != capturedOwner
            ) break
            if (res is SwapResult.Ok && res.value != t.status) {
                val updated = t.copy(status = res.value, updatedAtMs = System.currentTimeMillis())
                val persistedList = withContext(Dispatchers.IO) {
                    val store = SwapTradeStore.getInstance(context)
                    val guard = {
                        !FeedAccount.state.value.wiping &&
                            FeedAccount.state.value.publicKeyHex?.lowercase() == capturedOwner
                    }
                    val ok = store.updateStatus(
                        ownerPubkey = capturedOwner,
                        tradeId = t.tradeId,
                        status = res.value,
                        updatedAtMs = updated.updatedAtMs,
                        expectedWipeGeneration = capturedGen,
                        shouldContinue = guard
                    )
                    if (ok) store.listForOwner(capturedOwner, capturedGen, guard) else null
                }
                if (persistedList != null &&
                    SwapTradeStore.wipeGeneration() == capturedGen &&
                    !FeedAccount.state.value.wiping &&
                    FeedAccount.state.value.publicKeyHex?.lowercase() == capturedOwner
                ) {
                    recentTrades = persistedList
                    activeTrade = updated
                    swapTerminalToastMessage(context, updated)?.let { ShellToast.show(it) }
                    if (res.value == SwapStatus.DONE) {
                        onFundingSwapCompleted()
                    }
                }
                if (res.value.isTerminal) break
            }
            if (t.expiresAtMs != null && System.currentTimeMillis() > t.expiresAtMs + 60_000L) break
        }
    }
    val activeTradeQr = remember(activeTrade?.depositAddress) {
        activeTrade?.depositAddress?.let { KaspaQr.bitmap(it, 400)?.asImageBitmap() }
    }

    Box(Modifier.fillMaxSize()) {
        SheetHost(
            visible = shown,
            onDismiss = {
                showFundSheet = false
                onDismiss()
            },
            scrimDescription = stringResource(R.string.p5_close)
        ) {
            val addr = activeAddress.orEmpty()
            val clipLabel = if (activeNetwork == ReceiveNetwork.BASE) "Base address" else "Kaspa address"
            if (showFundSheet && activeNetwork == ReceiveNetwork.BASE && addr.isNotEmpty()) {
                val lockedDestAddr = baseAddress.orEmpty()
                FundWithCoinSheet(
                    state = FundWithCoinUiState(
                        destAsset = destAsset,
                        destOptions = destOptions,
                        sourceAsset = sourceAsset,
                        sourceOptions = sourceOptions,
                        amountInput = amountInput,
                        refundAddressInput = refundInput,
                        refundRequired = true,
                        loadingQuote = loadingQuote,
                        creatingTrade = creatingTrade,
                        quote = quote,
                        activeTrade = activeTrade,
                        activeTradeQr = activeTradeQr,
                        error = swapError,
                        recentTrades = recentTrades
                    ),
                    on = FundWithCoinActions(
                        onSelectDest = { next ->
                            destAsset = next
                            quote = null
                            quoteSeq++
                            swapError = null
                        },
                        onSelectSource = { next ->
                            sourceAsset = next
                            quote = null
                            quoteSeq++
                            swapError = null
                            refundInput = if (next.isEvmAddress) baseAddress.orEmpty() else ""
                        },
                        onAmountChange = { next ->
                            amountInput = next
                            quote = null
                            quoteSeq++
                            swapError = null
                        },
                        onRefundAddressChange = {
                            refundInput = it
                            swapError = null
                        },
                        onGetQuote = {
                            if (!loadingQuote && lockedDestAddr.isNotEmpty() && ownerPub.isNotEmpty()) {
                                val reqSeq = ++quoteSeq
                                val capturedOwner = ownerPub
                                loadingQuote = true
                                swapError = null
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) {
                                        runCatching {
                                            router.fetchQuote(
                                                source = sourceAsset,
                                                dest = destAsset,
                                                sendAmount = amountInput,
                                                destinationAddress = lockedDestAddr,
                                                refundAddress = refundInput.ifBlank { null }
                                            )
                                        }.getOrElse { SwapResult.Err("Swap provider unavailable. Try again shortly.") }
                                    }
                                    if (quoteSeq != reqSeq) return@launch
                                    loadingQuote = false
                                    if (FeedAccount.state.value.wiping ||
                                        FeedAccount.state.value.publicKeyHex?.lowercase() != capturedOwner
                                    ) {
                                        return@launch
                                    }
                                    when (res) {
                                        is SwapResult.Ok -> quote = res.value
                                        is SwapResult.Err -> swapError = res.message
                                    }
                                }
                            }
                        },
                        onCreateTrade = {
                            val currentQuote = quote
                            if (!creatingTrade && currentQuote != null && lockedDestAddr.isNotEmpty() && ownerPub.isNotEmpty()) {
                                val reqSeq = ++tradeSeq
                                val capturedOwner = ownerPub
                                val capturedGen = SwapTradeStore.wipeGeneration()
                                creatingTrade = true
                                swapError = null
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) {
                                        runCatching {
                                            router.createTrade(
                                                ownerPubkey = capturedOwner,
                                                quote = currentQuote,
                                                destinationAddress = lockedDestAddr,
                                                refundAddress = refundInput.ifBlank { null }
                                            )
                                        }.getOrElse { SwapResult.Err("Swap provider unavailable. Try again shortly.") }
                                    }
                                    if (tradeSeq != reqSeq) return@launch
                                    creatingTrade = false
                                    val stillCurrent = SwapTradeStore.wipeGeneration() == capturedGen &&
                                        !FeedAccount.state.value.wiping &&
                                        FeedAccount.state.value.publicKeyHex?.lowercase() == capturedOwner
                                    if (!stillCurrent) return@launch
                                    when (res) {
                                        is SwapResult.Ok -> {
                                            val savedList = withContext(Dispatchers.IO) {
                                                val store = SwapTradeStore.getInstance(context)
                                                val guard = {
                                                    !FeedAccount.state.value.wiping &&
                                                        FeedAccount.state.value.publicKeyHex?.lowercase() == capturedOwner
                                                }
                                                val ok = store.upsert(
                                                    trade = res.value,
                                                    expectedWipeGeneration = capturedGen,
                                                    shouldContinue = guard
                                                )
                                                if (ok) store.listForOwner(capturedOwner, capturedGen, guard) else null
                                            }
                                            if (savedList != null &&
                                                SwapTradeStore.wipeGeneration() == capturedGen &&
                                                !FeedAccount.state.value.wiping &&
                                                FeedAccount.state.value.publicKeyHex?.lowercase() == capturedOwner
                                            ) {
                                                recentTrades = savedList
                                                activeTrade = res.value
                                                quote = null
                                            }
                                        }
                                        is SwapResult.Err -> swapError = res.message
                                    }
                                }
                            }
                        },
                        onCopyDepositAddress = { dep ->
                            copyText(context, "Deposit address", dep)
                            ShellToast.show(depositCopiedMsg)
                        },
                        onCopyTradeId = { id ->
                            copyText(context, "Swap Trade ID", id)
                            ShellToast.show(tradeIdCopiedMsg)
                        },
                        onSelectRecentTrade = { picked ->
                            activeTrade = picked
                            swapError = null
                        },
                        onNewSwap = {
                            activeTrade = null
                            quote = null
                            swapError = null
                        }
                    )
                )
            } else {
                ReceiveSheet(
                    state = ReceiveUiState(
                        address = addr,
                        qr = qr,
                        network = activeNetwork,
                        showNetworkPicker = showNetworkPicker,
                        unavailable = activeAddress == null,
                        showFundWithOtherCoin = activeNetwork == ReceiveNetwork.BASE && activeAddress != null && ownerPub.isNotEmpty(),
                        showFiatHint = showFiatHint && activeNetwork == ReceiveNetwork.BASE && activeAddress != null
                    ),
                    on = ReceiveActions(
                        onCopy = {
                            if (addr.isNotEmpty()) {
                                copyText(context, clipLabel, addr)
                                ShellToast.show(copiedMsg)
                            }
                        },
                        onShare = {
                            if (addr.isNotEmpty()) {
                                runCatching {
                                    val share = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, addr)
                                    }
                                    context.startActivity(Intent.createChooser(share, null))
                                }
                            }
                        },
                        onSelectNetwork = { selectedNetwork = it },
                        onFundWithOtherCoin = { showFundSheet = true }
                    )
                )
            }
        }
    }
}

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

@Composable
fun WalletHost() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val account by FeedAccount.state.collectAsState()
    val ownProfileJson by FeedAccount.ownProfileJson.collectAsState()
    val engine = remember(context) { KaspaWalletRuntime.engine(context) }
    val wallet by engine.state.collectAsState()
    var baseEngine by remember(account.publicKeyHex, account.hasAccount, account.walletUnreadable) {
        mutableStateOf<BaseWalletEngine?>(null)
    }
    var baseEngineLoaded by remember(account.publicKeyHex, account.hasAccount, account.walletUnreadable) {
        mutableStateOf(false)
    }
    LaunchedEffect(account.publicKeyHex, account.hasAccount, account.walletUnreadable) {
        val appCtx = context.applicationContext
        baseEngine = withContext(Dispatchers.IO) { BaseWalletRuntime.engine(appCtx) }
        baseEngineLoaded = true
    }
    val baseStateFlow: StateFlow<BaseWalletSnapshot?> = remember(baseEngine) {
        baseEngine?.state ?: MutableStateFlow(null)
    }
    val baseSnapshot by baseStateFlow.collectAsState()
    val priceClient = remember(context, account.publicKeyHex) { BaseWalletRuntime.priceClient(context) }
    val prices by priceClient.prices.collectAsState()
    val baseHistoryClient = remember { BaseHistoryClient() }
    val profiles by FeedNetwork.profiles.collectAsState()
    val follows by FeedNetwork.follows.collectAsState()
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

    var baseAddress by remember(account.publicKeyHex, account.walletUnreadable) { mutableStateOf<String?>(null) }
    var baseAddressLoaded by remember(account.publicKeyHex, account.walletUnreadable) { mutableStateOf(false) }
    var usdcHistoryTransfers by remember(account.publicKeyHex, baseAddress, account.walletUnreadable) {
        mutableStateOf<List<BaseHistoryTransfer>>(emptyList())
    }
    var ethHistoryTransfers by remember(account.publicKeyHex, baseAddress, account.walletUnreadable) {
        mutableStateOf<List<BaseHistoryTransfer>>(emptyList())
    }
    val baseHistoryTransfers = remember(usdcHistoryTransfers, ethHistoryTransfers) {
        BaseHistoryClient.mergeHistory(
            usdcHistoryTransfers,
            ethHistoryTransfers,
            BaseHistoryClient.DEFAULT_MAX_ITEMS
        )
    }
    var baseHistoryJob by remember(account.publicKeyHex, baseAddress, account.walletUnreadable) {
        mutableStateOf<Job?>(null)
    }
    var baseHistorySeq by remember(account.publicKeyHex, baseAddress, account.walletUnreadable) {
        mutableLongStateOf(0L)
    }
    var lastBaseHistoryFetchMs by remember(account.publicKeyHex, baseAddress, account.walletUnreadable) {
        mutableLongStateOf(-1L)
    }
    DisposableEffect(account.publicKeyHex, baseAddress, account.walletUnreadable) {
        onDispose {
            baseHistoryJob?.cancel()
            baseHistoryJob = null
        }
    }
    val currentAccountKey by rememberUpdatedState(account.publicKeyHex)
    val currentHasAccount by rememberUpdatedState(account.hasAccount)
    val currentWiping by rememberUpdatedState(account.wiping)
    val currentBaseAddress by rememberUpdatedState(baseAddress)
    val currentWalletUnreadable by rememberUpdatedState(account.walletUnreadable)
    val currentOnline by rememberUpdatedState(online)

    fun launchBaseHistoryRefresh(addr: String, force: Boolean): Job? {
        val expectedKey = currentAccountKey
        if (!currentOnline || !currentHasAccount || currentWiping || currentWalletUnreadable || addr.isBlank()) {
            return null
        }
        val nowMs = SystemClock.elapsedRealtime()
        if (!force && lastBaseHistoryFetchMs >= 0L && nowMs >= lastBaseHistoryFetchMs && nowMs - lastBaseHistoryFetchMs < 60_000L) {
            return null
        }
        if (!force && baseHistoryJob?.isActive == true) {
            return baseHistoryJob
        }
        baseHistoryJob?.cancel()
        val seq = ++baseHistorySeq
        val job = scope.launch {
            val (usdcRes, ethRes) = coroutineScope {
                val usdcDeferred = async(Dispatchers.IO) { baseHistoryClient.fetchUsdcTransfers(addr) }
                val ethDeferred = async(Dispatchers.IO) { baseHistoryClient.fetchEthTransfers(addr) }
                usdcDeferred.await() to ethDeferred.await()
            }
            if (seq != baseHistorySeq ||
                !currentHasAccount ||
                currentWiping ||
                currentAccountKey != expectedKey ||
                !currentBaseAddress.equals(addr, ignoreCase = true) ||
                currentWalletUnreadable
            ) {
                return@launch
            }
            if (!usdcRes.hadError && !ethRes.hadError) {
                lastBaseHistoryFetchMs = SystemClock.elapsedRealtime()
            }
            if (!usdcRes.hadError || usdcRes.items.isNotEmpty()) {
                usdcHistoryTransfers = usdcRes.items
            }
            if (!ethRes.hadError || ethRes.items.isNotEmpty()) {
                ethHistoryTransfers = ethRes.items
            }
        }
        baseHistoryJob = job
        return job
    }
    LaunchedEffect(account.publicKeyHex, account.walletUnreadable, profileReloadAttempt, baseSnapshot?.address) {
        if (!account.hasAccount || account.walletUnreadable) {
            baseAddress = null
            baseAddressLoaded = true
        } else {
            val snapAddr = baseSnapshot?.address?.takeIf { it.isNotBlank() }
            if (snapAddr != null) {
                baseAddress = snapAddr
                baseAddressLoaded = true
            } else {
                val appCtx = context.applicationContext
                baseAddress = withContext(Dispatchers.IO) { BaseWalletRuntime.baseAddress(appCtx) }
                baseAddressLoaded = true
            }
        }
    }

    LaunchedEffect(me, profileReloadAttempt) {
        if (me != null) {
            ownLoad = OwnProfile.load(context, me, account.createdHere)
        } else {
            ownLoad = null
        }
    }

    var kasInitialRefreshDone by remember(account.publicKeyHex) { mutableStateOf(false) }
    var baseInitialRefreshDone by remember(account.publicKeyHex, baseEngine) { mutableStateOf(false) }
    LaunchedEffect(account.publicKeyHex) {
        try {
            withContext(Dispatchers.IO) {
                engine.refresh(forceFeeFetch = true, syncHistory = true)
            }
        } finally {
            kasInitialRefreshDone = true
        }
    }
    LaunchedEffect(account.publicKeyHex, baseEngine, baseEngineLoaded, account.walletUnreadable) {
        if (!baseEngineLoaded) return@LaunchedEffect
        try {
            val eng = baseEngine
            if (eng != null && account.hasAccount && !account.walletUnreadable) {
                withContext(Dispatchers.IO) {
                    if (eng.state.value.address == null) {
                        eng.loadSnapshotFromDisk()
                    }
                    eng.refresh(force = false)
                }
            }
        } finally {
            baseInitialRefreshDone = true
        }
    }
    LaunchedEffect(account.publicKeyHex, priceClient) {
        withContext(Dispatchers.IO) {
            priceClient.loadCached()
            priceClient.refresh(force = false)
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, engine) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            engine.runVisibleRefreshLoop(KaspaWalletEngine.WALLET_SCREEN_REFRESH_INTERVAL_MS)
        }
    }
    LaunchedEffect(lifecycleOwner, account.publicKeyHex, baseAddress, account.walletUnreadable) {
        val addr = baseAddress
        if (!account.hasAccount || account.walletUnreadable || addr.isNullOrBlank()) {
            return@LaunchedEffect
        }
        val appCtx = context.applicationContext
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                if (currentOnline && currentHasAccount && !currentWiping && !currentWalletUnreadable) {
                    launch(Dispatchers.IO) {
                        runCatching { BaseWalletRuntime.triggerBackgroundRefresh(appCtx, force = false) }
                    }
                    launch(Dispatchers.IO) { runCatching { priceClient.refresh(force = false) } }
                    launchBaseHistoryRefresh(addr, force = false)
                }
                delay(KaspaWalletEngine.WALLET_SCREEN_REFRESH_INTERVAL_MS)
            }
        }
    }

    val kasLoaded = wallet.lastSyncedAtMs > 0L ||
        kasInitialRefreshDone ||
        (!online && wallet.address != null) ||
        !account.hasAccount ||
        account.walletUnreadable
    val baseLoaded = baseEngineLoaded && baseAddressLoaded && (
        baseEngine == null ||
            !account.hasAccount ||
            account.walletUnreadable ||
            baseAddress == null ||
            (baseSnapshot?.balancesUpdatedAtMs ?: 0L) > 0L ||
            baseInitialRefreshDone ||
            (!online && baseSnapshot?.address != null)
        )
    val initialLoading = !kasLoaded || !baseLoaded
    val baseAvailable = baseEngine != null &&
        !account.walletUnreadable &&
        !baseAddress.isNullOrBlank() &&
        !baseSnapshot?.address.isNullOrBlank() &&
        (baseSnapshot?.balancesUpdatedAtMs ?: 0L) > 0L

    var usdcRefFeeQuote by remember(account.publicKeyHex, baseEngine) { mutableStateOf<BaseFeeQuote?>(null) }
    var usdcRefQuoteAttempted by remember(account.publicKeyHex, baseEngine) { mutableStateOf(false) }
    val hasAvailableUsdc = baseAvailable && (baseSnapshot?.availableUsdc?.isPositive == true)
    LaunchedEffect(hasAvailableUsdc, baseEngine, usdcRefQuoteAttempted) {
        val eng = baseEngine
        if (hasAvailableUsdc && eng != null && !usdcRefQuoteAttempted) {
            usdcRefQuoteAttempted = true
            usdcRefFeeQuote = withContext(Dispatchers.IO) {
                eng.quoteUsdcReferenceFee().getOrNull()
            }
        } else if (!hasAvailableUsdc) {
            usdcRefFeeQuote = null
        }
    }

    var manualRefreshing by remember(account.publicKeyHex) { mutableStateOf(false) }
    fun triggerWalletRefresh() {
        if (manualRefreshing) return
        manualRefreshing = true
        scope.launch {
            try {
                val appCtx = context.applicationContext
                val kasJob = launch(Dispatchers.IO) {
                    runCatching { engine.refresh(forceFeeFetch = true, syncHistory = true) }
                }
                val baseJob = withContext(Dispatchers.IO) {
                    BaseWalletRuntime.triggerBackgroundRefresh(appCtx, force = true)
                }
                val priceJob = launch(Dispatchers.IO) {
                    runCatching { priceClient.refresh(force = true) }
                }
                val historyJob = baseAddress?.takeIf {
                    online && account.hasAccount && !account.wiping && !account.walletUnreadable && it.isNotBlank()
                }?.let { addr ->
                    launchBaseHistoryRefresh(addr, force = true)
                }
                kasJob.join()
                baseJob.join()
                priceJob.join()
                historyJob?.join()
                val eng = baseEngine ?: withContext(Dispatchers.IO) { BaseWalletRuntime.engine(appCtx) }
                if (eng != null && baseEngine == null) {
                    baseEngine = eng
                }
                if (eng != null && eng.state.value.availableUsdc.isPositive) {
                    usdcRefFeeQuote = withContext(Dispatchers.IO) {
                        eng.quoteUsdcReferenceFee().getOrNull()
                    }
                } else {
                    usdcRefFeeQuote = null
                }
            } finally {
                manualRefreshing = false
            }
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
    val profileWalletBanner = remember(inAppAddress, baseAddress, effectiveProfile, ownLoad, account.walletUnreadable) {
        if (account.walletUnreadable) {
            null
        } else {
            when (
                val status = WalletHostLogic.profilePaymentAddressesStatus(
                    inAppKaspaAddress = inAppAddress,
                    profileKaspaAddress = effectiveProfile?.kaspaAddress,
                    inAppBaseAddress = baseAddress,
                    profileBaseAddress = effectiveProfile?.baseAddress,
                    profileLoaded = ownLoad?.status == OwnProfileLoad.Status.READY
                )
            ) {
                is ProfileWalletStatus.DifferentWallet ->
                    WalletProfileBanner.DifferentWallet(WalletHostLogic.formatProfileAddress(status.profileAddress))
                ProfileWalletStatus.NotPublished ->
                    WalletProfileBanner.NotPublished
                else -> null
            }
        }
    }

    val restoredToast = stringResource(R.string.p5_toast_restored)
    val profileUpdatedToast = stringResource(R.string.p5_wallet_profile_updated)
    val profilePendingToast = stringResource(R.string.p5_wallet_profile_saved_pending)
    val addressCopiedMsg = stringResource(R.string.p5_wallet_address_copied)
    val txIdCopiedMsg = stringResource(R.string.p5_wallet_tx_id_copied)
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
    val kasPresetChips = remember(prices) {
        TipAssetLogic.tipChips(
            asset = AssetId.KAS,
            remembered = null,
            prices = prices,
            nowMs = System.currentTimeMillis()
        )
    }
    val nowSec = nowMs / 1000L
    val kasTimedRows = remember(historyItems, nowSec) {
        historyItems.map { BaseWalletUiLogic.kasTimedActivityRow(it, nowSec) }
    }
    val itemById = remember(historyItems, kasTimedRows) {
        kasTimedRows.zip(historyItems).associate { (timed, item) -> timed.row.id to item }
    }
    val basePayments = if (!account.walletUnreadable && baseAddress != null) {
        baseSnapshot?.payments.orEmpty()
    } else {
        emptyList()
    }
    val baseTimedRows = remember(basePayments, nowMs, profiles) {
        BaseWalletUiLogic.baseActivityRows(
            payments = basePayments,
            nowMs = nowMs,
            peerNameFor = { rec ->
                rec.peerPubkey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { pk ->
                    profiles[pk]?.shownName?.trim()?.takeIf { it.isNotEmpty() }
                }
            }
        )
    }
    val baseTxHashById = remember(baseTimedRows) {
        baseTimedRows.mapNotNull { t -> t.baseTxHash?.let { t.row.id to it } }.toMap()
    }
    val peerNameByBaseAddress = remember(profiles, follows) {
        val followedLower = follows.mapTo(HashSet(follows.size)) { it.trim().lowercase(Locale.ROOT) }
        val resolved = HashMap<String, String>()
        val ambiguous = HashSet<String>()
        profiles.forEach { (pk, profile) ->
            if (pk.trim().lowercase(Locale.ROOT) !in followedLower) return@forEach
            val addr = profile.baseAddress?.trim()?.lowercase(Locale.ROOT)
            val name = profile.shownName?.trim()?.takeIf { it.isNotEmpty() }
            if (!addr.isNullOrEmpty() && name != null) {
                val existing = resolved[addr]
                if (existing == null) {
                    resolved[addr] = name
                } else if (existing != name) {
                    ambiguous.add(addr)
                }
            }
        }
        ambiguous.forEach { resolved.remove(it) }
        resolved
    }
    val baseChatEntries by BaseChatPaymentStore.entries.collectAsState()
    val verifiedIncomingChatTransfers = remember(baseChatEntries, account.publicKeyHex, baseAddress, account.walletUnreadable) {
        if (account.walletUnreadable || baseAddress == null) {
            emptyList()
        } else {
            BaseWalletUiLogic.verifiedIncomingBaseChatTransfers(
                entries = baseChatEntries,
                ownerPubkey = account.publicKeyHex,
                ownBaseAddress = baseAddress
            )
        }
    }
    val incomingChatPeerNameByTxHash = remember(baseChatEntries, account.publicKeyHex, baseAddress, account.walletUnreadable, profiles) {
        if (account.walletUnreadable || baseAddress == null || account.publicKeyHex.isNullOrBlank()) {
            emptyMap()
        } else {
            buildMap {
                for (entry in baseChatEntries) {
                    if (entry.outgoing || !entry.verified || entry.refuted || !entry.matchesOwner(account.publicKeyHex)) continue
                    val name = profiles[entry.peerPubkey.trim().lowercase(Locale.ROOT)]?.shownName?.trim()?.takeIf { it.isNotEmpty() }
                    if (name != null) put(entry.txHash.trim().lowercase(Locale.ROOT), name)
                }
            }
        }
    }
    val effectiveBaseHistory = remember(verifiedIncomingChatTransfers, baseHistoryTransfers, account.walletUnreadable, baseAddress) {
        if (!account.walletUnreadable && baseAddress != null) {
            verifiedIncomingChatTransfers + baseHistoryTransfers
        } else {
            emptyList()
        }
    }
    val baseHistoryTimedRows = remember(effectiveBaseHistory, basePayments, nowMs, peerNameByBaseAddress, incomingChatPeerNameByTxHash) {
        BaseWalletUiLogic.baseHistoryActivityRows(
            transfers = effectiveBaseHistory,
            ledgerPayments = basePayments,
            nowMs = nowMs,
            peerNameForAddress = { addr -> peerNameByBaseAddress[addr.trim().lowercase(Locale.ROOT)] },
            peerNameForTransfer = { t -> incomingChatPeerNameByTxHash[t.txHash.trim().lowercase(Locale.ROOT)] }
        )
    }
    val baseTipAlertTimedRows = remember(alerts, nowMs, profiles, account.walletUnreadable, baseAddress) {
        if (!account.walletUnreadable && baseAddress != null) {
            BaseWalletUiLogic.verifiedIncomingBaseTipRows(
                alerts = alerts,
                nowMs = nowMs,
                peerNameForPubkey = { pk ->
                    profiles[pk.trim().lowercase(Locale.ROOT)]?.shownName?.trim()?.takeIf { it.isNotEmpty() }
                }
            )
        } else {
            emptyList()
        }
    }
    val baseHistoryById = remember(effectiveBaseHistory) {
        effectiveBaseHistory.associateBy { BaseWalletUiLogic.baseHistoryRowId(it) }
    }
    val activityRows = remember(kasTimedRows, baseTimedRows, baseHistoryTimedRows, baseTipAlertTimedRows) {
        BaseWalletUiLogic.mergeHistory(kasTimedRows, baseTimedRows + baseHistoryTimedRows + baseTipAlertTimedRows).map { it.row }
    }

    val kasPendingSompi = remember(wallet.payments) {
        wallet.payments
            .filter { it.status.isActive }
            .fold(0L) { acc, r ->
                val add = r.amountSompi.coerceAtLeast(0L)
                if (Long.MAX_VALUE - acc < add) Long.MAX_VALUE else acc + add
            }
    }
    val assetRows = remember(wallet.balanceSompi, baseSnapshot, baseAvailable, prices, nowMs, usdcRefFeeQuote) {
        BaseWalletUiLogic.assetRows(
            kasBalanceSompi = wallet.balanceSompi,
            base = baseSnapshot,
            baseAvailable = baseAvailable,
            prices = prices,
            nowMs = nowMs,
            usdcReferenceFeeQuote = usdcRefFeeQuote
        )
    }
    val totalUsdText = remember(
        wallet.balanceSompi,
        kasPendingSompi,
        kasLoaded,
        baseSnapshot,
        baseAvailable,
        baseLoaded,
        prices,
        nowMs
    ) {
        BaseWalletUiLogic.totalUsdText(
            kasBalanceSompi = wallet.balanceSompi,
            kasPendingSompi = kasPendingSompi,
            kasLoaded = kasLoaded,
            base = baseSnapshot,
            baseAvailable = baseAvailable,
            baseLoaded = baseLoaded,
            prices = prices,
            nowMs = nowMs
        )
    }

    var showReceive by remember { mutableStateOf(false) }
    var receiveInitialNetwork by remember { mutableStateOf(ReceiveNetwork.BASE) }
    var showWordsGate by remember { mutableStateOf(false) }
    var selectedItemId by remember { mutableStateOf<String?>(null) }
    var selectedBaseTxHash by remember(account.publicKeyHex) { mutableStateOf<String?>(null) }
    var selectedBaseHistoryId by remember(account.publicKeyHex) { mutableStateOf<String?>(null) }
    var confirmCancelTxHash by remember(account.publicKeyHex) { mutableStateOf<String?>(null) }
    var cancelQuoteFetch by remember(confirmCancelTxHash) { mutableStateOf<CancelQuoteFetch>(CancelQuoteFetch.Loading) }
    var localCancelling by remember { mutableStateOf(false) }
    val globalSending by WalletSendScope.isSending.collectAsState()
    val cancelling = localCancelling || globalSending
    fun isCurrentlyCancelling(): Boolean = localCancelling || WalletSendScope.isSending.value

    LaunchedEffect(confirmCancelTxHash, baseEngine) {
        val hash = confirmCancelTxHash ?: return@LaunchedEffect
        val eng = baseEngine
        if (eng == null) {
            cancelQuoteFetch = CancelQuoteFetch.Failed(
                BaseWalletUiLogic.defaultFailureText(BaseSendFailureReason.WALLET_UNAVAILABLE)
            )
            return@LaunchedEffect
        }
        cancelQuoteFetch = CancelQuoteFetch.Loading
        val res = withContext(Dispatchers.IO) { eng.quoteCancelFee(hash) }
        cancelQuoteFetch = res.fold(
            onSuccess = { CancelQuoteFetch.Quoted(it) },
            onFailure = { CancelQuoteFetch.Failed(BaseWalletUiLogic.cancelQuoteErrorText(it)) }
        )
    }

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

    val selectedBaseRecord = remember(selectedBaseTxHash, basePayments) {
        val hash = selectedBaseTxHash ?: return@remember null
        basePayments.firstOrNull { it.txHash.equals(hash, ignoreCase = true) }
    }
    val selectedBaseHistoryTransfer = remember(selectedBaseHistoryId, baseHistoryById) {
        selectedBaseHistoryId?.let { baseHistoryById[it] }
    }
    val selectedBaseDetail: BasePaymentDetailUiState? = selectedBaseRecord?.let { rec ->
        val peerName = rec.peerPubkey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { pk ->
            profiles[pk]?.shownName?.trim()?.takeIf { it.isNotEmpty() }
        }
        BaseWalletUiLogic.basePaymentDetailOf(
            record = rec,
            allPayments = basePayments,
            currentBaseAddress = baseAddress,
            prices = prices,
            nowMs = nowMs,
            sentTimeText = formatSentTimestamp(rec.createdAtMs, nowMs),
            peerName = peerName
        )
    } ?: selectedBaseHistoryTransfer?.let { transfer ->
        val counterparty = if (transfer.direction == BaseHistoryDirection.INCOMING) transfer.from else transfer.to
        val peerName = incomingChatPeerNameByTxHash[transfer.txHash.trim().lowercase(Locale.ROOT)]
            ?: peerNameByBaseAddress[counterparty.trim().lowercase(Locale.ROOT)]
        BaseWalletUiLogic.baseHistoryDetailOf(
            transfer = transfer,
            peerName = peerName,
            prices = prices,
            nowMs = nowMs,
            sentTimeText = transfer.timestampMs?.let { formatSentTimestamp(it, nowMs) }
        )
    }
    val cancelQuoteUiState = when (val fetched = cancelQuoteFetch) {
        CancelQuoteFetch.Loading -> BaseCancelQuoteState.Loading
        is CancelQuoteFetch.Quoted -> BaseWalletUiLogic.cancelQuoteUiState(
            quote = fetched.quote,
            errorMessage = null,
            prices = prices,
            nowMs = nowMs
        )
        is CancelQuoteFetch.Failed -> BaseWalletUiLogic.cancelQuoteUiState(
            quote = null,
            errorMessage = fetched.message,
            prices = prices,
            nowMs = nowMs
        )
    }
    val cancelConfirmState = confirmCancelTxHash?.let { hash ->
        selectedBaseDetail?.takeIf { it.txHash.equals(hash, ignoreCase = true) }?.let { detail ->
            BaseCancelConfirmUiState(
                paymentTitle = detail.title,
                amountText = "${detail.amountNumber} ${detail.assetSymbol}",
                quote = cancelQuoteUiState,
                submitting = cancelling
            )
        }
    }

    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            WalletScreen(
                state = WalletUiState(
                    balance = ShellHints.balanceText(wallet.balanceSompi),
                    totalUsdText = totalUsdText,
                    assets = assetRows,
                    loading = initialLoading,
                    refreshing = manualRefreshing,
                    offline = !online,
                    offlineMinutes = WalletHostLogic.offlineMinutes(wallet.lastSyncedAtMs, nowMs),
                    showBackupBanner = KaspaWalletUiModel.shouldShowBackupReminder(account, wallet),
                    activity = activityRows,
                    unreadableMessage = if (account.walletUnreadable) FeedAccount.WALLET_UNREADABLE_MESSAGE else null,
                    profileBanner = profileWalletBanner,
                    updatingProfileWallet = updatingProfileWallet,
                    apiUnreachable = online && wallet.apiUnreachable,
                    baseUnreachable = online && baseEngine != null && !account.walletUnreadable &&
                        !baseAddress.isNullOrBlank() && !baseSnapshot?.lastError.isNullOrBlank()
                ),
                on = WalletActions(
                    onBack = { ShellNavigator.handleBack { false } },
                    onSend = { ShellNavigator.openSend(null) },
                    onReceive = {
                        if (inAppAddress.isNullOrBlank() && baseAddress.isNullOrBlank()) {
                            ShellToast.show(addressUnavailableMsg)
                        } else {
                            receiveInitialNetwork = if (!baseAddress.isNullOrBlank()) ReceiveNetwork.BASE else ReceiveNetwork.KAS
                            showReceive = true
                        }
                    },
                    onRefresh = { triggerWalletRefresh() },
                    onBackUpNow = { showWordsGate = true },
                    onOpenActivity = { id ->
                        val baseHash = baseTxHashById[id]
                        val historyTransfer = baseHistoryById[id]
                        when {
                            baseHash != null -> {
                                selectedItemId = null
                                selectedBaseHistoryId = null
                                selectedBaseTxHash = baseHash
                                confirmCancelTxHash = null
                            }
                            historyTransfer != null -> {
                                selectedItemId = null
                                selectedBaseTxHash = null
                                confirmCancelTxHash = null
                                selectedBaseHistoryId = id
                            }
                            else -> {
                                selectedBaseTxHash = null
                                selectedBaseHistoryId = null
                                confirmCancelTxHash = null
                                selectedItemId = id
                            }
                        }
                    },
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
                                        is ProfilePublisher.KaspaPublishResult.InvalidAddress -> ShellToast.show(addressUnavailableMsg)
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
        }

        PaymentDetailSheetOverlay(
            detail = selectedDetail,
            rawTxId = selectedItem?.txId,
            retryPrefill = selectedRetryPrefill,
            onDismiss = { selectedItemId = null }
        )

        BackHandler(enabled = selectedBaseDetail != null && cancelConfirmState == null) {
            selectedBaseTxHash = null
            selectedBaseHistoryId = null
            confirmCancelTxHash = null
        }
        Box(Modifier.fillMaxSize()) {
            SheetHost(
                visible = selectedBaseDetail != null,
                onDismiss = {
                    if (!isCurrentlyCancelling()) {
                        selectedBaseTxHash = null
                        selectedBaseHistoryId = null
                        confirmCancelTxHash = null
                    }
                },
                scrimDescription = stringResource(R.string.p5_close),
                dismissible = !cancelling && !isCurrentlyCancelling()
            ) {
                selectedBaseDetail?.let { detail ->
                    BasePaymentDetailSheet(
                        state = detail,
                        on = BasePaymentDetailActions(
                            onAddEth = {
                                selectedBaseTxHash = null
                                selectedBaseHistoryId = null
                                confirmCancelTxHash = null
                                receiveInitialNetwork = ReceiveNetwork.BASE
                                showReceive = true
                            },
                            onViewBasescan = { openBasescan(context, detail.txHash) },
                            onCopyToAddress = {
                                copyText(context, "Base address", detail.toFullAddress)
                                ShellToast.show(addressCopiedMsg)
                            },
                            onCopyTxHash = {
                                copyText(context, "Payment ID", detail.txHash)
                                ShellToast.show(txIdCopiedMsg)
                            },
                            onRequestCancel = {
                                if (detail.canCancel && !isCurrentlyCancelling()) {
                                    confirmCancelTxHash = detail.txHash
                                }
                            }
                        )
                    )
                }
            }
        }

        BackHandler(enabled = cancelConfirmState != null) {
            if (!isCurrentlyCancelling()) confirmCancelTxHash = null
        }
        Box(Modifier.fillMaxSize()) {
            SheetHost(
                visible = cancelConfirmState != null,
                onDismiss = { if (!isCurrentlyCancelling()) confirmCancelTxHash = null },
                scrimDescription = stringResource(R.string.p5_close),
                dismissible = !cancelling && !isCurrentlyCancelling()
            ) {
                cancelConfirmState?.let { confirmState ->
                    BaseCancelConfirmSheet(
                        state = confirmState,
                        on = BaseCancelConfirmActions(
                            onConfirm = {
                                val hash = confirmCancelTxHash ?: return@BaseCancelConfirmActions
                                val eng = baseEngine ?: return@BaseCancelConfirmActions
                                if (isCurrentlyCancelling() || cancelQuoteUiState !is BaseCancelQuoteState.Ready) {
                                    return@BaseCancelConfirmActions
                                }
                                localCancelling = true
                                val launched = WalletSendScope.tryLaunchExclusiveSend {
                                    try {
                                        val outcome = withContext(Dispatchers.IO) {
                                            eng.cancelPayment(hash)
                                        }
                                        ShellToast.show(BaseWalletUiLogic.cancelOutcomeText(outcome))
                                        if (confirmCancelTxHash == hash) {
                                            confirmCancelTxHash = null
                                        }
                                    } finally {
                                        localCancelling = false
                                    }
                                }
                                if (launched == null) {
                                    localCancelling = false
                                }
                            },
                            onKeepPayment = {
                                if (!isCurrentlyCancelling()) confirmCancelTxHash = null
                            }
                        )
                    )
                }
            }
        }

    val walletSwapRouter = remember { SwapRouter() }
    LaunchedEffect(lifecycleOwner, account.publicKeyHex, showReceive, account.wiping, account.walletUnreadable) {
        val capturedOwner = account.publicKeyHex?.lowercase().orEmpty()
        if (showReceive || capturedOwner.isEmpty() || account.wiping || account.walletUnreadable) {
            return@LaunchedEffect
        }
        val appCtx = context.applicationContext
        val capturedGen = SwapTradeStore.wipeGeneration()
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val lastPollByTrade = HashMap<String, Long>()
            var polls = 0
            while (polls < 60) {
                if (SwapTradeStore.wipeGeneration() != capturedGen ||
                    FeedAccount.state.value.wiping ||
                    FeedAccount.state.value.publicKeyHex?.lowercase() != capturedOwner
                ) break
                val guard = {
                    !FeedAccount.state.value.wiping &&
                        FeedAccount.state.value.publicKeyHex?.lowercase() == capturedOwner
                }
                val nowMs = System.currentTimeMillis()
                val inFlight = withContext(Dispatchers.IO) {
                    SwapTradeStore.getInstance(appCtx)
                        .listForOwner(capturedOwner, capturedGen, guard)
                        .filter { !it.status.isTerminal && (nowMs - it.createdAtMs) <= 2L * 3_600_000L }
                        .take(3)
                }
                if (inFlight.isEmpty()) break
                val pollIntervalMs = SwapRouter.STATUS_POLL_INTERVAL_MS
                delay(pollIntervalMs)
                polls++
                val checkNowMs = System.currentTimeMillis()
                for (trade in inFlight) {
                    if (SwapTradeStore.wipeGeneration() != capturedGen || !guard()) break
                    val lastChecked = lastPollByTrade[trade.tradeId] ?: trade.updatedAtMs
                    if (checkNowMs - lastChecked < pollIntervalMs - 1_000L) continue
                    lastPollByTrade[trade.tradeId] = checkNowMs
                    val res = withContext(Dispatchers.IO) {
                        runCatching { walletSwapRouter.refreshStatus(trade) }.getOrNull()
                    }
                    if (res is SwapResult.Ok && res.value != trade.status) {
                        val updated = trade.copy(status = res.value, updatedAtMs = System.currentTimeMillis())
                        val ok = withContext(Dispatchers.IO) {
                            SwapTradeStore.getInstance(appCtx).updateStatus(
                                ownerPubkey = capturedOwner,
                                tradeId = trade.tradeId,
                                status = res.value,
                                updatedAtMs = updated.updatedAtMs,
                                expectedWipeGeneration = capturedGen,
                                shouldContinue = guard
                            )
                        }
                        if (ok && SwapTradeStore.wipeGeneration() == capturedGen && guard()) {
                            swapTerminalToastMessage(context, updated)?.let { ShellToast.show(it) }
                            if (res.value == SwapStatus.DONE) {
                                triggerWalletRefresh()
                            }
                        }
                    }
                }
            }
        }
    }

        ReceiveSheetOverlay(
            visible = showReceive,
            address = inAppAddress,
            onDismiss = {
                showReceive = false
                triggerWalletRefresh()
            },
            baseAddress = baseAddress,
            initialNetwork = receiveInitialNetwork,
            showNetworkPicker = true,
            showFiatHint = wallet.balanceSompi == 0L &&
                baseSnapshot?.availableUsdc?.isPositive != true &&
                baseSnapshot?.availableEth?.isPositive != true,
            onFundingSwapCompleted = { triggerWalletRefresh() }
        )

        RecoveryWordsGateOverlay(
            visible = showWordsGate,
            onDismiss = { showWordsGate = false }
        )
    }
}

@Composable
fun SendHost() {
    ApplyHideOverlayWindows()
    val context = LocalContext.current
    val account by FeedAccount.state.collectAsState()
    val engine = remember(context) { KaspaWalletRuntime.engine(context) }
    val wallet by engine.state.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val online = rememberIsOnline()
    val nearbyRadioState by NearbyRadio.state.collectAsState()
    val nearbyGateway = rememberNearbyGateway(active = !online && nearbyRadioState.isReady)
    val prefill = ShellNavigator.sendPrefill

    LaunchedEffect(Unit) {
        engine.refresh(forceFeeFetch = true)
    }

    var baseEngine by remember(account.publicKeyHex, account.hasAccount, account.walletUnreadable) {
        mutableStateOf<BaseWalletEngine?>(null)
    }
    var baseEngineLoaded by remember(account.publicKeyHex, account.hasAccount, account.walletUnreadable) {
        mutableStateOf(false)
    }
    var baseAddress by remember(account.publicKeyHex, account.hasAccount, account.walletUnreadable) {
        mutableStateOf<String?>(null)
    }
    LaunchedEffect(account.publicKeyHex, account.hasAccount, account.walletUnreadable) {
        val appCtx = context.applicationContext
        val (eng, addr) = withContext(Dispatchers.IO) {
            if (!account.hasAccount || account.walletUnreadable) {
                null to null
            } else {
                val e = BaseWalletRuntime.engine(appCtx)
                val a = BaseWalletRuntime.baseAddress(appCtx)
                if (e != null && a != null && e.state.value.address == null) {
                    e.loadSnapshotFromDisk()
                }
                e to a
            }
        }
        baseEngine = eng
        baseAddress = addr
        baseEngineLoaded = true
        if (eng != null && addr != null) {
            withContext(Dispatchers.IO) {
                eng.refresh(force = false)
            }
        }
    }
    val baseStateFlow: StateFlow<BaseWalletSnapshot?> = remember(baseEngine) {
        baseEngine?.state ?: MutableStateFlow(null)
    }
    val baseSnapshotState by baseStateFlow.collectAsState()
    val baseSnapshot = baseSnapshotState ?: BaseWalletSnapshot()
    val priceClient = remember(context, account.publicKeyHex) { BaseWalletRuntime.priceClient(context) }
    val prices by priceClient.prices.collectAsState()
    LaunchedEffect(account.publicKeyHex, priceClient) {
        withContext(Dispatchers.IO) {
            priceClient.loadCached()
            priceClient.refresh(force = false)
        }
    }
    val baseEnabled = baseEngine != null &&
        !baseAddress.isNullOrBlank() &&
        account.hasAccount &&
        !account.walletUnreadable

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

    var selectedAsset by remember(prefill) {
        mutableStateOf(if (prefill != null) AssetId.KAS else AssetId.USDC_BASE)
    }
    var userPickedAsset by remember(prefill) { mutableStateOf(prefill != null) }
    var assetSwitchNonce by remember { mutableIntStateOf(0) }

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

    var baseToText by remember { mutableStateOf("") }
    var baseAmountInput by remember { mutableStateOf<BaseSendAmountInput>(BaseSendAmountInput.Typed("")) }
    var baseQuotedFee by remember(account.publicKeyHex, baseEngine) { mutableStateOf<BaseQuotedFee?>(null) }
    var baseFeeQuoteFailed by remember(account.publicKeyHex, baseEngine) { mutableStateOf(false) }
    var baseFeeQuoteSeq by remember { mutableLongStateOf(0L) }
    var usdcRefFeeQuote by remember(account.publicKeyHex, baseEngine) { mutableStateOf<BaseFeeQuote?>(null) }
    var usdcRefQuoteSeq by remember { mutableLongStateOf(0L) }

    var activeBaseReview by remember { mutableStateOf<ActiveBaseReview?>(null) }
    var baseReviewQuote by remember { mutableStateOf<BaseFeeQuote?>(null) }
    var baseReviewQuoting by remember { mutableStateOf(false) }
    var baseReviewQuoteError by remember { mutableStateOf<String?>(null) }
    var baseReviewFailureText by remember { mutableStateOf<String?>(null) }
    var baseReviewTerminalFailure by remember { mutableStateOf(false) }
    var baseReviewQuoteNonce by remember { mutableIntStateOf(0) }
    var baseReviewQuoteSeq by remember { mutableLongStateOf(0L) }

    var showHowToGetEth by remember { mutableStateOf(false) }
    var showBaseReceive by remember { mutableStateOf(false) }

    var localSending by remember { mutableStateOf(false) }
    val globalSending by WalletSendScope.isSending.collectAsState()
    val sending = localSending || globalSending
    fun isCurrentlySending(): Boolean = localSending || WalletSendScope.isSending.value

    val cameraDeniedMsg = stringResource(R.string.p5_send_camera_denied)
    val settingsLabel = stringResource(R.string.p5_send_camera_settings)
    val invalidBaseQrMsg = stringResource(R.string.p5_send_base_scan_invalid)
    val notAvailableMsg = stringResource(R.string.p5_wallet_not_available)

    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showScanner = true
        } else {
            ShellToast.show(
                message = cameraDeniedMsg,
                actionLabel = settingsLabel,
                onAction = { openAppSettings(context) }
            )
        }
    }

    LaunchedEffect(baseEngineLoaded, baseEnabled, wallet.balanceSompi, baseSnapshotState, usdcRefFeeQuote, userPickedAsset) {
        if (!userPickedAsset) {
            val smart = TipAssetLogic.defaultSendAsset(
                baseEnabled = baseEnabled,
                kasSpendableSompi = wallet.balanceSompi,
                baseSnapshot = if (baseEnabled) baseSnapshotState else null,
                usdcReferenceQuote = usdcRefFeeQuote
            )
            if (smart != selectedAsset) {
                selectedAsset = smart
                assetSwitchNonce++
            }
        } else if (baseEngineLoaded && !baseEnabled && selectedAsset != AssetId.KAS) {
            activeBaseReview = null
            baseQuotedFee = null
            baseFeeQuoteFailed = false
            baseAmountInput = BaseSendAmountInput.Typed("")
            selectedAsset = AssetId.KAS
        }
    }

    LaunchedEffect(baseEngine, baseAddress, assetSwitchNonce) {
        val eng = baseEngine
        if (eng == null || baseAddress.isNullOrBlank()) {
            usdcRefFeeQuote = null
            return@LaunchedEffect
        }
        val reqId = ++usdcRefQuoteSeq
        val res = withContext(Dispatchers.IO) { eng.quoteUsdcReferenceFee() }
        if (reqId == usdcRefQuoteSeq) {
            res.getOrNull()?.let { usdcRefFeeQuote = it }
        }
    }

    val baseQuoteRequest = remember(
        selectedAsset,
        baseToText,
        baseAddress,
        baseAmountInput,
        baseSnapshot.availableUsdcUnits,
        baseSnapshot.availableEthWei
    ) {
        if (selectedAsset == AssetId.KAS) {
            null
        } else {
            BaseSendUiLogic.quoteRequestForSend(
                asset = selectedAsset,
                toText = baseToText,
                ownBaseAddress = baseAddress,
                amountInput = baseAmountInput,
                snapshot = baseSnapshot
            )
        }
    }

    LaunchedEffect(baseEngine, baseQuoteRequest) {
        val eng = baseEngine
        val req = baseQuoteRequest
        if (eng == null || req == null || selectedAsset == AssetId.KAS) return@LaunchedEffect
        val reqId = ++baseFeeQuoteSeq
        baseFeeQuoteFailed = false
        delay(BaseSendUiLogic.FEE_QUOTE_DEBOUNCE_MS)
        if (reqId != baseFeeQuoteSeq) return@LaunchedEffect
        val cachedRef = usdcRefFeeQuote
        val (quoteRes, fallbackRef) = withContext(Dispatchers.IO) {
            val primary = eng.quoteFee(req.asset, req.toAddress, req.amountUnits)
            val resolved = if (primary.isSuccess || !req.exceedsAvailable) {
                primary
            } else if (req.amountUnits != BigInteger.ONE) {
                eng.quoteFee(req.asset, req.toAddress, BigInteger.ONE)
            } else {
                primary
            }
            val ref = if (resolved.isFailure && req.exceedsAvailable && req.asset == AssetId.USDC_BASE) {
                cachedRef ?: eng.quoteUsdcReferenceFee().getOrNull()
            } else {
                null
            }
            resolved to ref
        }
        if (reqId == baseFeeQuoteSeq && selectedAsset == req.asset) {
            val quote = quoteRes.getOrNull()
            if (quote != null) {
                baseQuotedFee = BaseQuotedFee(req.asset, req.toAddress, quote)
                baseFeeQuoteFailed = false
            } else if (fallbackRef != null) {
                usdcRefFeeQuote = fallbackRef
                baseQuotedFee = BaseQuotedFee(req.asset, req.toAddress, fallbackRef)
                baseFeeQuoteFailed = false
            } else {
                baseQuotedFee = null
                baseFeeQuoteFailed = true
            }
        }
    }

    LaunchedEffect(activeBaseReview, baseReviewQuoteNonce, baseEngine) {
        val review = activeBaseReview ?: return@LaunchedEffect
        val eng = baseEngine
        if (eng == null) {
            baseReviewQuoting = false
            baseReviewQuote = null
            baseReviewQuoteError = BaseWalletUiLogic.defaultFailureText(BaseSendFailureReason.WALLET_UNAVAILABLE)
            return@LaunchedEffect
        }
        val reqId = ++baseReviewQuoteSeq
        baseReviewQuoting = true
        baseReviewQuoteError = null
        val quoteUnits = when (review.amountInput) {
            is BaseSendAmountInput.Max -> when (review.asset) {
                AssetId.USDC_BASE -> baseSnapshot.availableUsdcUnits.takeIf { it > BigInteger.ZERO }
                    ?: review.initialAmount.units
                AssetId.ETH_BASE -> review.initialAmount.units
                    .min(baseSnapshot.availableEthWei)
                    .takeIf { it > BigInteger.ZERO }
                    ?: BigInteger.ONE
                AssetId.KAS -> review.initialAmount.units
            }
            is BaseSendAmountInput.Typed,
            is BaseSendAmountInput.Exact -> review.initialAmount.units
        }
        val (quoteRes, refreshedRef) = withContext(Dispatchers.IO) {
            val q = eng.quoteFee(review.asset, review.recipient, quoteUnits)
            val r = if (review.asset == AssetId.ETH_BASE) {
                eng.quoteUsdcReferenceFee().getOrNull()
            } else {
                null
            }
            q to r
        }
        if (reqId == baseReviewQuoteSeq && activeBaseReview === review) {
            if (refreshedRef != null) {
                usdcRefFeeQuote = refreshedRef
            }
            quoteRes.fold(
                onSuccess = { q ->
                    baseReviewQuote = q
                    baseReviewQuoteError = null
                },
                onFailure = {
                    baseReviewQuote = null
                    baseReviewQuoteError = BaseSendUiLogic.QUOTE_ERROR_MESSAGE
                }
            )
            baseReviewQuoting = false
        }
    }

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

    val nowMs = System.currentTimeMillis()
    val kasPresetChips = remember(prices) {
        TipAssetLogic.tipChips(
            asset = AssetId.KAS,
            remembered = null,
            prices = prices,
            nowMs = System.currentTimeMillis()
        )
    }
    val matchingSendFeeQuote = baseQuotedFee
        ?.takeIf { it.asset == selectedAsset && it.toAddress.equals(baseQuoteRequest?.toAddress, ignoreCase = true) }
        ?.quote
    val baseScreenEval = if (selectedAsset == AssetId.KAS) {
        null
    } else {
        BaseSendUiLogic.evaluateScreenState(
            asset = selectedAsset,
            toText = baseToText,
            ownAddress = baseAddress,
            amountInput = baseAmountInput,
            snapshot = baseSnapshot,
            feeQuote = matchingSendFeeQuote,
            prices = prices,
            usdcReferenceQuote = usdcRefFeeQuote,
            nowMs = nowMs,
            feeQuoteFailed = baseFeeQuoteFailed && matchingSendFeeQuote == null,
            sending = sending,
            reviewOpen = activeBaseReview != null
        )
    }
    val baseReviewEval = activeBaseReview?.let { review ->
        BaseSendUiLogic.buildReviewState(
            asset = review.asset,
            recipientAddress = review.recipient,
            amountInput = review.amountInput,
            fallbackAmount = review.initialAmount,
            snapshot = baseSnapshot,
            feeQuote = baseReviewQuote,
            prices = prices,
            usdcReferenceQuote = usdcRefFeeQuote,
            nowMs = nowMs,
            quoting = baseReviewQuoting,
            sending = sending,
            quoteErrorText = baseReviewQuoteError,
            failureText = baseReviewFailureText,
            terminalFailure = baseReviewTerminalFailure
        )
    }

    val queuedMsg = stringResource(R.string.p5_wallet_queued_offline)
    val checkingMsg = stringResource(R.string.p5_wallet_checking_network)
    val feeUpdatedMsg = stringResource(R.string.p5_wallet_fee_updated)

    BackHandler(enabled = pendingReview != null || activeBaseReview != null || showHowToGetEth || sending) {
        if (isCurrentlySending()) return@BackHandler
        when {
            showHowToGetEth -> showHowToGetEth = false
            activeBaseReview != null -> activeBaseReview = null
            pendingReview != null -> pendingReview = null
        }
    }

    Box(Modifier.fillMaxSize()) {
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
                    highNetworkFee = wallet.highNetworkFee,
                    selectedAsset = selectedAsset,
                    kasPresetChips = kasPresetChips,
                    baseEnabled = baseEnabled,
                    baseState = baseScreenEval?.uiState ?: BaseSendUiState()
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
                    onPickKasPreset = { chip -> amountText = chip.amount.toPlainDecimal() },
                    onKasMax = {
                        val maxSompi = KaspaWalletUiModel.maxSendSompi(
                            wallet.spendableUtxos,
                            wallet.feeRateSompiPerGram,
                            resolvedAddress
                        )
                        amountText = KaspaUnit.plain(maxSompi)
                    },
                    onReview = {
                        if (isCurrentlySending()) return@SendActions
                        if (selectedAsset == AssetId.KAS) {
                            val dest = resolved ?: return@SendActions
                            pendingReview = KaspaWalletUiModel.buildSendReview(
                                toAddress = dest.address,
                                amountText = amountText,
                                estimatedFeeSompi = feePreview.estimatedFeeSompi,
                                recipientName = dest.displayName,
                                foldedChangeNotice = feePreview.foldedChangeNotice,
                                highNetworkFee = wallet.highNetworkFee
                            )
                        } else {
                            val screenEval = baseScreenEval ?: return@SendActions
                            val recipient = BaseSendUiLogic.validateBaseRecipient(baseToText, baseAddress).validAddress
                                ?: return@SendActions
                            val amount = screenEval.evaluation.amountToSend?.takeIf { screenEval.evaluation.canSend }
                                ?: return@SendActions
                            baseReviewQuote = null
                            baseReviewQuoteError = null
                            baseReviewFailureText = null
                            baseReviewTerminalFailure = false
                            baseReviewQuoting = true
                            activeBaseReview = ActiveBaseReview(
                                asset = selectedAsset,
                                recipient = recipient,
                                amountInput = baseAmountInput,
                                initialAmount = amount
                            )
                        }
                    },
                    onBack = { if (!isCurrentlySending()) ShellNavigator.handleBack { false } },
                    onSelectAsset = { target ->
                        if (isCurrentlySending() || target == selectedAsset) return@SendActions
                        if (target != AssetId.KAS && !baseEnabled) {
                            ShellToast.show(notAvailableMsg)
                            return@SendActions
                        }
                        val currentTo = if (selectedAsset == AssetId.KAS) toText else baseToText
                        val keptTo = BaseSendUiLogic.toTextAfterAssetSwitch(
                            currentToText = currentTo,
                            targetAsset = target,
                            ownBaseAddress = baseAddress,
                            kasContacts = contacts,
                            pickedKasContact = pickedContact
                        )
                        pendingReview = null
                        activeBaseReview = null
                        baseReviewQuote = null
                        baseReviewQuoteError = null
                        baseReviewFailureText = null
                        baseReviewTerminalFailure = false
                        baseReviewQuoting = false
                        baseQuotedFee = null
                        baseFeeQuoteFailed = false
                        baseFeeQuoteSeq++
                        pickedContact = null
                        amountText = ""
                        baseAmountInput = BaseSendAmountInput.Typed("")
                        if (target == AssetId.KAS) {
                            toText = keptTo
                            baseToText = ""
                        } else {
                            baseToText = keptTo
                            toText = ""
                        }
                        userPickedAsset = true
                        selectedAsset = target
                        assetSwitchNonce++
                    },
                    onBaseToChange = { raw -> baseToText = raw },
                    onBaseClearTo = { baseToText = "" },
                    onBaseAmountChange = { raw ->
                        val sanitized = BaseSendUiLogic.sanitizeAmountInput(raw, selectedAsset)
                        baseAmountInput = BaseSendAmountInput.Typed(sanitized)
                    },
                    onBaseMax = { baseAmountInput = BaseSendAmountInput.Max },
                    onHowToGetEth = { showHowToGetEth = true }
                )
            )
        }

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
                val reviewOffline = WalletHostLogic.offlineNote(
                    online = online,
                    nearbyGateway = nearbyGateway,
                    radioState = nearbyRadioState
                )
                ReviewSheet(
                    state = ReviewUiState(
                        amount = KaspaUnit.plain(review.amountSompi),
                        toName = review.recipientName ?: KaspaAddress.shortDisplay(review.toAddress),
                        address = review.toAddress,
                        fee = WalletHostLogic.formatFeeLabel(review.estimatedFeeSompi),
                        total = KaspaUnit.plain(totalSompi),
                        offline = reviewOffline,
                        foldedChangeNotice = review.foldedChangeNotice,
                        highNetworkFee = review.highNetworkFee,
                        sending = sending
                    ),
                    on = ReviewActions(
                        onConfirm = {
                            if (pendingReview !== review ||
                                isCurrentlySending() ||
                                WalletHostLogic.isOfflineBluetoothBlocked(reviewOffline)
                            ) return@ReviewActions
                            val appCtx = context.applicationContext
                            localSending = true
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
                        },
                        onFixRadio = { NearbyRadio.onFix?.invoke() }
                    )
                )
            }
        }

        SheetHost(
            visible = activeBaseReview != null,
            onDismiss = { if (!isCurrentlySending()) activeBaseReview = null },
            scrimDescription = stringResource(R.string.p5_close),
            dismissible = !sending && !isCurrentlySending()
        ) {
            val review = activeBaseReview
            val reviewEval = baseReviewEval
            if (review != null && reviewEval != null) {
                BaseReviewSheet(
                    state = reviewEval.uiState,
                    on = BaseReviewActions(
                        onConfirm = {
                            if (activeBaseReview !== review || isCurrentlySending()) return@BaseReviewActions
                            if (baseReviewQuoting || baseReviewTerminalFailure) return@BaseReviewActions
                            val eng = baseEngine ?: return@BaseReviewActions
                            val latestEval = reviewEval.evaluation
                            if (!latestEval.canSend) return@BaseReviewActions
                            val amountToSend = latestEval.amountToSend ?: return@BaseReviewActions
                            val targetRecipient = review.recipient
                            localSending = true
                            baseReviewFailureText = null
                            val launched = WalletSendScope.tryLaunchExclusiveSend {
                                try {
                                    val outcome = withContext(Dispatchers.IO) {
                                        eng.sendPayment(
                                            toAddress = targetRecipient,
                                            amount = amountToSend,
                                            kind = BaseSendKind.SEND
                                        )
                                    }
                                    val text = BaseSendUiLogic.outcomeText(outcome)
                                    when (outcome) {
                                        is BaseSendOutcome.Confirmed,
                                        is BaseSendOutcome.Pending,
                                        is BaseSendOutcome.Checking -> {
                                            activeBaseReview = null
                                            ShellToast.show(text)
                                            if (ShellNavigator.overlay == Overlay.SEND) {
                                                ShellNavigator.closeOverlay()
                                            }
                                        }
                                        is BaseSendOutcome.Failed -> {
                                            if (activeBaseReview === review) {
                                                baseReviewFailureText = text
                                                if (BaseSendUiLogic.canRetryAfterFailure(outcome.reason)) {
                                                    baseReviewTerminalFailure = false
                                                    baseReviewQuote = null
                                                    baseReviewQuoteError = null
                                                    baseReviewQuoting = true
                                                    baseReviewQuoteNonce++
                                                } else {
                                                    baseReviewTerminalFailure = true
                                                }
                                            } else {
                                                ShellToast.show(text)
                                            }
                                        }
                                    }
                                } finally {
                                    localSending = false
                                }
                            }
                            if (launched == null) {
                                localSending = false
                            }
                        },
                        onRetryQuote = {
                            if (!isCurrentlySending() && !baseReviewQuoting && !baseReviewTerminalFailure) {
                                baseReviewFailureText = null
                                baseReviewQuote = null
                                baseReviewQuoteError = null
                                baseReviewQuoting = true
                                baseReviewQuoteNonce++
                            }
                        },
                        onClose = {
                            if (!isCurrentlySending()) activeBaseReview = null
                        }
                    )
                )
            }
        }

        SheetHost(
            visible = showHowToGetEth,
            onDismiss = { showHowToGetEth = false },
            scrimDescription = stringResource(R.string.p5_close)
        ) {
            HowToGetEthSheet(
                on = HowToGetEthActions(
                    onShowBaseAddress = {
                        showHowToGetEth = false
                        showBaseReceive = true
                    },
                    onClose = { showHowToGetEth = false }
                )
            )
        }

        ReceiveSheetOverlay(
            visible = showBaseReceive,
            address = wallet.address,
            onDismiss = {
                showBaseReceive = false
                if (baseEnabled) {
                    BaseWalletRuntime.triggerBackgroundRefresh(context.applicationContext, force = true)
                }
            },
            baseAddress = baseAddress,
            initialNetwork = ReceiveNetwork.BASE,
            showNetworkPicker = true
        )
    }

    if (showScanner) {
        AlertDialog(
            onDismissRequest = { showScanner = false },
            title = {
                Text(
                    stringResource(
                        if (selectedAsset == AssetId.KAS) R.string.p5_wallet_scan_title
                        else R.string.p5_wallet_scan_base_title
                    )
                )
            },
            text = {
                ApplyHideOverlayWindows()
                Box(Modifier.fillMaxWidth().size(280.dp)) {
                    QrScannerView(onScan = { code ->
                        if (!showScanner) return@QrScannerView
                        if (selectedAsset == AssetId.KAS) {
                            toText = KaspaAddress.fromScanned(code)
                            pickedContact = null
                        } else {
                            val parsed = BaseSendUiLogic.parseScannedBase(code)
                            if (parsed != null) {
                                baseToText = parsed
                            } else {
                                ShellToast.show(invalidBaseQrMsg)
                            }
                        }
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

@Composable
fun RecoveryWordsHost() {
    val context = LocalContext.current
    ApplyFlagSecure()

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

@Composable
fun BackupHost() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    ApplyFlagSecure()
    ApplyHideOverlayWindows()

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
                    runCatching { android.provider.DocumentsContract.deleteDocument(appCtx.contentResolver, uri) }
                }
                result
            }
            saving = false
            if (okMsg.first) {
                password = ""
                repeatPassword = ""
            }
            ShellToast.show(okMsg.second)
            if (okMsg.first && ShellNavigator.overlay == Overlay.BACKUP) {
                ShellNavigator.closeOverlay()
            }
        }
    }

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
                        saveLauncher.launch("account-backup.json")
                    }
                }
            )
        )
    }
}
