package com.bitchat.android.shell

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.bitchat.android.R
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.kaspa.CurrentKaspaTipSender
import com.bitchat.android.kaspa.KaspaPreferenceManager
import com.bitchat.android.kaspa.KaspaTipRequest
import com.bitchat.android.kaspa.KaspaTipSheetModel
import com.bitchat.android.kaspa.KaspaWalletEngine
import com.bitchat.android.kaspa.KaspaWalletRuntime
import com.bitchat.android.kaspa.KaspaWalletUiModel
import com.bitchat.android.kaspa.SendOutcome
import com.bitchat.android.kaspa.TipIssue
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaUnit
import com.bitchat.android.ui.kit.SheetHost
import com.bitchat.android.ui.screens.tip.TipActions
import com.bitchat.android.ui.screens.tip.TipKind
import com.bitchat.android.ui.screens.tip.TipSheet
import com.bitchat.android.ui.screens.tip.TipUiState
import kotlinx.coroutines.launch

/**
 * Shell-hosted bottom sheet for [TipSheet] plus its "Add $KAS" [ReceiveSheetOverlay].
 * Placed once near the top of [AppShell]'s root Box so it always renders above the tab bar and screens.
 */
@Composable
fun ShellTipSheetOverlay() {
    val context = LocalContext.current
    val request = ShellTipSheet.active
    val engine = remember(context) { KaspaWalletRuntime.engine(context) }
    val wallet by engine.state.collectAsState()
    val account by FeedAccount.state.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val rememberedDefault by KaspaPreferenceManager.defaultAmountFlow.collectAsState()
    val globalSending by WalletSendScope.isSending.collectAsState()
    val inFlightTipPostIds by WalletSendScope.inFlightTipPostIds.collectAsState()
    val online = rememberIsOnline()
    val nearbyGateway = rememberNearbyGateway(active = !online)

    var showReceive by remember { mutableStateOf(false) }
    var selectedAmount by remember(request) {
        val initSompi = request?.initialAmountSompi
            ?: KaspaTipSheetModel.initialSelectedAmount(rememberedDefault)
        mutableStateOf(KaspaUnit.plain(initSompi))
    }
    var localSending by remember(request) { mutableStateOf(false) }
    val sending = localSending || globalSending
    // Live check for click/back callbacks so same-frame taps before recomposition cannot bypass the guard.
    fun isCurrentlySending(): Boolean = localSending || WalletSendScope.isSending.value

    LaunchedEffect(request) {
        if (request != null) {
            launch {
                if (request.recipientPubkey.isNotBlank()) {
                    runCatching {
                        FeedNetwork.fetchLatestProfile(context, request.recipientPubkey, timeoutMs = 2_500L)
                    }
                }
            }
            engine.refresh(forceFeeFetch = true)
        }
    }

    // Live-bind recipient Kaspa address from verified kind-0 profiles so a newly published
    // in-app wallet address supersedes any older cached external address, and a newer verified
    // profile that removed kaspa_address never falls back to a stale/revoked address.
    val liveProfile = remember(request, profiles) {
        val req = request ?: return@remember null
        val normPub = req.recipientPubkey.trim().lowercase()
        if (normPub.isEmpty()) null else profiles[normPub]
    }
    val liveRecipientAddress = remember(request, liveProfile) {
        val req = request ?: return@remember null
        if (liveProfile != null) {
            liveProfile.kaspaAddress?.takeIf { KaspaAddress.isValid(it) }
        } else {
            req.kaspaAddress
        }
    }
    val addressRemoved = request != null && liveProfile != null && liveRecipientAddress == null
    val addressChanged = request != null && liveRecipientAddress != null &&
        !liveRecipientAddress.equals(request.kaspaAddress, ignoreCase = true)

    val parsedAmount = remember(selectedAmount) { KaspaUnit.sompiFromUserText(selectedAmount) }
    val evaluation = remember(wallet.spendableUtxos, parsedAmount, wallet.feeRateSompiPerGram, liveRecipientAddress) {
        KaspaTipSheetModel.evaluate(
            spendableUtxos = wallet.spendableUtxos,
            amountSompi = parsedAmount,
            feeRateSompiPerGram = wallet.feeRateSompiPerGram,
            recipientAddress = liveRecipientAddress
        )
    }
    var highFeeConfirmed by remember(request, selectedAmount, wallet.feeRateSompiPerGram, evaluation.estimatedFeeSompi, liveRecipientAddress) {
        mutableStateOf(false)
    }
    var addressChangeConfirmed by remember(request, liveRecipientAddress) {
        mutableStateOf(false)
    }
    var feeUpdatedNotice by remember(request, selectedAmount) { mutableStateOf<String?>(null) }

    val smallestSompi = remember(wallet.spendableUtxos, wallet.feeRateSompiPerGram, liveRecipientAddress) {
        val scriptLen = KaspaWalletUiModel.recipientScriptLength(liveRecipientAddress)
        KaspaTipSheetModel.smallestValidTipSompi(wallet.spendableUtxos, wallet.feeRateSompiPerGram, scriptLen)
    }
    val inAppAddress = remember(account.publicKeyHex, wallet.address) {
        wallet.address ?: FeedAccount.walletAddress(context)
    }

    val queuedMsg = stringResource(R.string.p5_wallet_queued_offline)
    val checkingMsg = stringResource(R.string.p5_wallet_checking_network)
    val feeUpdatedMsg = stringResource(R.string.p5_wallet_fee_updated)
    val inProgressMsg = stringResource(R.string.p5_tip_in_progress_note)
    val addressUnavailableMsg = stringResource(R.string.p5_wallet_address_unavailable)
    val addressUpdatedReconfirmMsg = stringResource(R.string.p5_tip_address_updated_reconfirm)
    val addressRemovedMsg = stringResource(R.string.p5_tip_address_removed)

    BackHandler(enabled = request != null) {
        if (!isCurrentlySending()) ShellTipSheet.close()
    }

    Box(Modifier.fillMaxSize()) {
        SheetHost(
            visible = request != null,
            onDismiss = { if (!isCurrentlySending()) ShellTipSheet.close() },
            scrimDescription = stringResource(R.string.p5_close),
            dismissible = !sending && !isCurrentlySending()
        ) {
            request?.let { req ->
                val destAddress = liveRecipientAddress
                val canSendNow = evaluation.canSend && !addressRemoved && destAddress != null
                val enough = evaluation.issue !is TipIssue.NotEnoughKas
                val issueWarning = when {
                    addressRemoved -> addressRemovedMsg
                    addressChanged && !addressChangeConfirmed -> addressUpdatedReconfirmMsg
                    else -> when (val issue = evaluation.issue) {
                        is TipIssue.StorageMassTooSmall ->
                            stringResource(R.string.l2_tip_smallest, KaspaUnit.plain(issue.minimumTipSompi))
                        TipIssue.InvalidAmount ->
                            stringResource(R.string.p5_tip_invalid_amount)
                        else -> feeUpdatedNotice
                    }
                }
                // Recompute prior-tip warning from live wallet state when postId != null.
                val livePriorWarning = req.postId?.let { pid ->
                    TipHostLogic.priorPaymentWarningForPost(pid, wallet.payments, inProgressMsg, inFlightTipPostIds)
                } ?: req.priorPaymentWarning
                TipSheet(
                    state = TipUiState(
                        kind = req.kind,
                        name = req.recipientName,
                        pubkey = req.recipientPubkey,
                        avatarUrl = req.avatarUrl,
                        address = destAddress?.let { KaspaAddress.shortDisplay(it) } ?: "",
                        selectedAmount = selectedAmount,
                        fee = WalletHostLogic.formatFeeLabel(evaluation.estimatedFeeSompi),
                        balance = ShellHints.balanceText(evaluation.availableBalanceSompi),
                        smallestTip = KaspaUnit.plain(smallestSompi),
                        enough = enough,
                        // First-tip one-tap explanation applies to post tips only.
                        firstTipNote = req.kind == TipKind.TIP && req.postId != null && rememberedDefault == 0L,
                        offline = WalletHostLogic.offlineNote(online, nearbyGateway),
                        highNetworkFee = wallet.highNetworkFee,
                        highFeeConfirmed = highFeeConfirmed,
                        priorPaymentWarning = livePriorWarning,
                        foldedChangeNotice = evaluation.foldedChangeNotice,
                        warningText = issueWarning,
                        sending = sending,
                        canConfirm = canSendNow
                    ),
                    on = TipActions(
                        onPickAmount = { chip ->
                            if (!isCurrentlySending()) {
                                selectedAmount = chip
                                feeUpdatedNotice = null
                            }
                        },
                        onConfirm = {
                            if (ShellTipSheet.active !== req || isCurrentlySending() || !canSendNow || destAddress == null) return@TipActions
                            // Re-check latest verified profile synchronously in case it updated on the same frame.
                            val normPub = req.recipientPubkey.trim().lowercase()
                            val currentProfile = if (normPub.isNotEmpty()) FeedNetwork.profiles.value[normPub] else null
                            if (currentProfile != null) {
                                val currentAddr = currentProfile.kaspaAddress?.takeIf { KaspaAddress.isValid(it) }
                                if (currentAddr == null) {
                                    ShellToast.show(addressRemovedMsg)
                                    return@TipActions
                                }
                                if (!currentAddr.equals(destAddress, ignoreCase = true)) {
                                    addressChangeConfirmed = false
                                    return@TipActions
                                }
                            }
                            if (addressChanged && !addressChangeConfirmed) {
                                addressChangeConfirmed = true
                                return@TipActions
                            }
                            if (wallet.highNetworkFee && !highFeeConfirmed) {
                                highFeeConfirmed = true
                                return@TipActions
                            }
                            val amt = parsedAmount ?: return@TipActions
                            val appCtx = context.applicationContext
                            // Capture sender owner pubkey before launching on app-lifetime scope.
                            val senderOwner = account.publicKeyHex.orEmpty()
                            feeUpdatedNotice = null
                            localSending = true
                            val tipPostId = if (req.kind == TipKind.TIP) req.postId else null
                            // Atomically prevent duplicate sends across same-frame taps
                            // and Activity recreation, with guaranteed finally cleanup.
                            val launched = WalletSendScope.tryLaunchExclusiveSend(postId = tipPostId) {
                                try {
                                    val outcome = engine.sendPayment(
                                        toAddress = destAddress,
                                        amountSompi = amt,
                                        recipientName = req.recipientName,
                                        tipPostId = tipPostId,
                                        tipRecipientPubkey = if (req.kind == TipKind.TIP) req.recipientPubkey else null,
                                        expectedFeeSompi = evaluation.estimatedFeeSompi,
                                        allowHighFeeRate = highFeeConfirmed
                                    )
                                    val needsReconfirm = outcome is SendOutcome.Failed && (
                                        outcome.message == KaspaWalletEngine.HIGH_NETWORK_FEE_MESSAGE ||
                                            outcome.message.contains("more than shown", ignoreCase = true)
                                        )
                                    if (needsReconfirm) {
                                        highFeeConfirmed = false
                                        feeUpdatedNotice = feeUpdatedMsg
                                    } else {
                                        when (outcome) {
                                            is SendOutcome.Sent -> {
                                                // Persist default one-tap amount only after non-failed post tip.
                                                if (req.kind == TipKind.TIP && req.postId != null) {
                                                    KaspaPreferenceManager.setDefaultAmount(appCtx, amt)
                                                }
                                                if (req.kind == TipKind.SEND_IN_CHAT) {
                                                    ChatPaymentStore.recordOutgoing(appCtx, req.recipientPubkey, outcome.record, senderOwner)
                                                    ChatPaymentController.syncAcceptedOutgoing(appCtx, engine.state.value.payments, senderOwner)
                                                }
                                                req.onSent?.invoke(outcome.record)
                                                if (ShellTipSheet.active === req) ShellTipSheet.close()
                                                ShellToast.show(appCtx.getString(R.string.p5_wallet_sent, KaspaUnit.plain(amt)))
                                            }
                                            is SendOutcome.QueuedOffline -> {
                                                if (req.kind == TipKind.TIP && req.postId != null) {
                                                    KaspaPreferenceManager.setDefaultAmount(appCtx, amt)
                                                }
                                                if (req.kind == TipKind.SEND_IN_CHAT) {
                                                    ChatPaymentStore.recordOutgoing(appCtx, req.recipientPubkey, outcome.record, senderOwner)
                                                    ChatPaymentController.notifyVerifiedNearbyOfflinePending(
                                                        appCtx,
                                                        req.recipientPubkey,
                                                        outcome.record,
                                                        senderOwner
                                                    )
                                                } else if (req.kind == TipKind.TIP && req.recipientPubkey.isNotBlank()) {
                                                    ChatPaymentController.notifyVerifiedNearbyTip(
                                                        context = appCtx,
                                                        recipientPubkey = req.recipientPubkey,
                                                        amountSompi = outcome.record.amountSompi,
                                                        txId = outcome.record.txId,
                                                        address = outcome.record.toAddress,
                                                        fromAddress = outcome.record.fromAddress,
                                                        pendingOffline = true,
                                                        ownerPubkey = senderOwner
                                                    )
                                                }
                                                req.onSent?.invoke(outcome.record)
                                                if (ShellTipSheet.active === req) ShellTipSheet.close()
                                                ShellToast.show(queuedMsg)
                                            }
                                            is SendOutcome.OutcomeUnknown -> {
                                                if (req.kind == TipKind.TIP && req.postId != null) {
                                                    KaspaPreferenceManager.setDefaultAmount(appCtx, amt)
                                                }
                                                if (req.kind == TipKind.SEND_IN_CHAT) {
                                                    ChatPaymentStore.recordOutgoing(appCtx, req.recipientPubkey, outcome.record, senderOwner)
                                                }
                                                req.onSent?.invoke(outcome.record)
                                                if (ShellTipSheet.active === req) ShellTipSheet.close()
                                                ShellToast.show(checkingMsg)
                                            }
                                            is SendOutcome.Failed -> {
                                                ShellToast.show(outcome.message)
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
                        onAddKas = {
                            ShellTipSheet.close()
                            if (inAppAddress.isNullOrBlank()) {
                                ShellToast.show(addressUnavailableMsg)
                            } else {
                                showReceive = true
                            }
                        },
                        onUseWalletApp = {
                            if (addressRemoved || destAddress == null) {
                                ShellToast.show(addressRemovedMsg)
                                return@TipActions
                            }
                            val normPub = req.recipientPubkey.trim().lowercase()
                            val currentProfile = if (normPub.isNotEmpty()) FeedNetwork.profiles.value[normPub] else null
                            if (currentProfile != null) {
                                val currentAddr = currentProfile.kaspaAddress?.takeIf { KaspaAddress.isValid(it) }
                                if (currentAddr == null) {
                                    ShellToast.show(addressRemovedMsg)
                                    return@TipActions
                                }
                                if (!currentAddr.equals(destAddress, ignoreCase = true)) {
                                    addressChangeConfirmed = false
                                    return@TipActions
                                }
                            }
                            if (addressChanged && !addressChangeConfirmed) {
                                addressChangeConfirmed = true
                                return@TipActions
                            }
                            val amt = parsedAmount ?: 100_000_000L
                            CurrentKaspaTipSender.send(context, KaspaTipRequest(destAddress, amt))
                            ShellTipSheet.close()
                        }
                    )
                )
            }
        }

        ReceiveSheetOverlay(
            visible = showReceive,
            address = inAppAddress,
            onDismiss = { showReceive = false }
        )
    }
}
