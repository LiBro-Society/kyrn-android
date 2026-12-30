package app.kyrn.shell

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.kyrn.R
import app.kyrn.base.BaseSendAmountInput
import app.kyrn.base.BaseSendKind
import app.kyrn.base.BaseSendModel
import app.kyrn.base.BaseWalletRuntime
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedActions
import app.kyrn.feed.FeedDatabase
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.FeedPost
import app.kyrn.feed.ForYouFeed
import app.kyrn.feed.ForYouTopics
import app.kyrn.feed.LocalSignalKind
import app.kyrn.feed.ProfileData
import app.kyrn.feed.media.FullScreenVideo
import app.kyrn.feed.media.NoteMediaExtractor
import app.kyrn.feed.media.PostMediaCache
import app.kyrn.kaspa.KaspaPreferenceManager
import app.kyrn.kaspa.KaspaTipSheetModel
import app.kyrn.kaspa.KaspaWalletEngine
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.kaspa.SendOutcome
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.ui.screens.post.PostAction
import app.kyrn.ui.screens.tip.TipKind
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.math.BigInteger

private const val BASE_ONE_TAP_QUOTE_TIMEOUT_MS = 4_000L

data class PostActionsHandle(
    val dispatch: (String, PostAction) -> Unit,
    val pendingTipPostIds: Set<String>
)

@Composable
fun rememberPostActions(
    lookup: (postId: String) -> FeedPost?,
    profiles: Map<String, ProfileData>,
    me: String?,
    onLoadPicture: (postId: String) -> Unit = {},
    onReply: (postId: String) -> Unit = { ShellNavigator.openCompose(it) },
    onOpen: (postId: String) -> Unit = { ShellNavigator.openThread(it) },
    onPostDeleted: (postId: String) -> Unit = {}
): PostActionsHandle {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val engine = remember(context) { KaspaWalletRuntime.engine(context) }
    val wallet by engine.state.collectAsState()
    val account by FeedAccount.state.collectAsState()
    val baseWallet = rememberBaseWalletHandle()
    val basePayments = baseWallet.payments
    val priceClient = remember(context, account.publicKeyHex) { BaseWalletRuntime.priceClient(context) }
    val defaultTipSompi by KaspaPreferenceManager.defaultAmountFlow.collectAsState()
    val rememberedLastAsset by KaspaPreferenceManager.lastTipAssetFlow.collectAsState()
    val rememberedUsdcUnits by KaspaPreferenceManager.defaultUsdcAmountFlow.collectAsState()
    val rememberedEthWei by KaspaPreferenceManager.defaultEthAmountFlow.collectAsState()
    val inFlightTipPostIds by WalletSendScope.inFlightTipPostIds.collectAsState()
    val quotingLock = remember { Any() }
    val activeQuotingPosts = remember { HashSet<String>() }
    var quotingTipPostIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    fun tryMarkQuoting(postId: String): Boolean {
        val norm = postId.trim().lowercase()
        val added = synchronized(quotingLock) { activeQuotingPosts.add(norm) }
        if (added) quotingTipPostIds = synchronized(quotingLock) { activeQuotingPosts.toSet() }
        return added
    }
    fun unmarkQuoting(postId: String) {
        val norm = postId.trim().lowercase()
        val removed = synchronized(quotingLock) { activeQuotingPosts.remove(norm) }
        if (removed) quotingTipPostIds = synchronized(quotingLock) { activeQuotingPosts.toSet() }
    }
    fun isQuoting(postId: String): Boolean {
        val norm = postId.trim().lowercase()
        return synchronized(quotingLock) { norm in activeQuotingPosts }
    }
    var video by remember { mutableStateOf<String?>(null) }
    var videoPoster by remember { mutableStateOf<String?>(null) }
    var confirmDeletePost by remember { mutableStateOf<FeedPost?>(null) }
    var deletingPost by remember { mutableStateOf(false) }
    var activeUndoToastSerial by remember { mutableStateOf<Int?>(null) }
    val db = remember(context) { FeedDatabase.getInstance(context) }
    val linkCopied = context.getString(R.string.p5_toast_link_copied)
    val postDeletedMsg = context.getString(R.string.p5_toast_post_deleted)
    val postDeleteFailedMsg = context.getString(R.string.p5_toast_post_delete_failed)
    val undoLabel = context.getString(R.string.p5_tip_undo)
    val undoneMsg = context.getString(R.string.p5_tip_undone)
    val alreadySentMsg = context.getString(R.string.p5_tip_already_sent)
    val inProgressMsg = context.getString(R.string.p5_tip_in_progress_note)
    val queuedMsg = context.getString(R.string.p5_wallet_queued_offline)
    val checkingMsg = context.getString(R.string.p5_wallet_checking_network)
    val feeUpdatedMsg = context.getString(R.string.p5_wallet_fee_updated)
    val addressRemovedMsg = context.getString(R.string.p5_tip_address_removed)
    val addressUpdatedMsg = context.getString(R.string.p5_tip_address_updated_reconfirm)
    val baseAddressRemovedMsg = context.getString(R.string.p5_tip_base_address_removed)
    val baseAddressUpdatedMsg = context.getString(R.string.p5_tip_base_address_updated_reconfirm)
    val walletUnavailableMsg = context.getString(R.string.p5_tip_unavailable_cancelled)

    val undoController = remember(engine) {
        lateinit var controller: OneTapTipUndoController
        controller = OneTapTipUndoController(
            scope = scope,
            delayMs = OneTapTipUndoController.UNDO_DELAY_MS,
            onBeforeCommitClear = { tip -> WalletSendScope.beginInFlightTip(tip.postId) },
            onCommit = { tip ->
                if (tip.asset != AssetId.KAS) {
                    val appCtx = context.applicationContext
                    val normPub = tip.recipientPubkey.trim().lowercase()
                    val normPostId = tip.postId.trim().lowercase()

                    fun dismissActiveUndoToast() {
                        activeUndoToastSerial?.let { serial ->
                            ShellToast.dismissIfSerial(serial)
                            activeUndoToastSerial = null
                        }
                    }

                    fun openFreshBaseSheetOrToast(
                        freshProfile: ProfileData?,
                        basePaymentsSnapshot: List<app.kyrn.base.BasePaymentRecord>,
                        fallbackToast: String
                    ) {
                        val freshKaspa = TipAssetLogic.eligibleKaspaAddress(freshProfile)
                        val freshBase = TipAssetLogic.eligibleBaseAddress(freshProfile)
                        val freshEligible = if (freshProfile != null) {
                            TipAssetLogic.tipEligibility(freshProfile)
                        } else {
                            setOfNotNull(
                                tip.kaspaAddress.takeIf { it.isNotBlank() }?.let { AssetId.KAS },
                                tip.baseAddress?.let { AssetId.USDC_BASE },
                                tip.baseAddress?.let { AssetId.ETH_BASE }
                            )
                        }
                        val otherInFlight = WalletSendScope.inFlightTipPostIds.value - normPostId
                        val freshWarning = TipHostLogic.priorPaymentWarningForPost(
                            postId = tip.postId,
                            payments = engine.state.value.payments,
                            inProgressMessage = inProgressMsg,
                            inFlightTipPostIds = otherInFlight,
                            basePayments = basePaymentsSnapshot
                        )
                        if (ShellTipSheet.active == null) {
                            ShellTipSheet.open(
                                TipSheetRequest(
                                    kind = TipKind.TIP,
                                    recipientPubkey = tip.recipientPubkey,
                                    recipientName = freshProfile?.shownName ?: tip.recipientName,
                                    avatarUrl = freshProfile?.picture?.takeIf { it.startsWith("https://") },
                                    kaspaAddress = freshKaspa,
                                    baseAddress = freshBase,
                                    eligibleAssets = freshEligible,
                                    postId = tip.postId,
                                    initialAmountSompi = KaspaPreferenceManager.defaultAmountFlow.value.takeIf { it > 0L },
                                    priorPaymentWarning = freshWarning
                                )
                            )
                        } else {
                            ShellToast.show(fallbackToast)
                        }
                    }

                    val launched = WalletSendScope.tryLaunchExclusiveSend(
                        postId = tip.postId,
                        alreadyMarkedInFlightTip = true
                    ) {
                        val activeAccount = FeedAccount.state.value
                        val currentAccountPub = activeAccount.publicKeyHex?.trim()?.lowercase()
                        val isWipingNow = BaseWalletRuntime.isWiping()
                        val (baseEng, ownBaseAddrNow) = if (!isWipingNow && activeAccount.hasAccount && !activeAccount.walletUnreadable) {
                            withContext(Dispatchers.IO) {
                                BaseWalletRuntime.engine(appCtx) to BaseWalletRuntime.baseAddress(appCtx)
                            }
                        } else {
                            null to null
                        }
                        val latestProfile = FeedNetwork.profiles.value[normPub]
                        val scheduledAddr = tip.baseAddress
                        val baseAmount = tip.baseAmount
                        val isSelfNow = scheduledAddr != null && ownBaseAddrNow != null &&
                            scheduledAddr.equals(ownBaseAddrNow, ignoreCase = true)

                        val preCheck = TipHostLogic.evaluateBaseOneTapCommit(
                            scheduledAccountPubkey = tip.accountPubkey,
                            currentAccountPubkey = currentAccountPub,
                            isWiping = isWipingNow,
                            hasBaseEngine = baseEng != null && baseAmount != null && baseAmount.isPositive,
                            scheduledBaseAddress = scheduledAddr,
                            latestProfile = latestProfile,
                            freshEvaluation = null,
                            isSelfBaseAddress = isSelfNow,
                            requireEvaluation = false
                        )
                        when (preCheck) {
                            is BaseOneTapCommitDecision.AbortUnavailable -> {
                                controller.clearCommitted(tip.postId)
                                dismissActiveUndoToast()
                                ShellToast.show(walletUnavailableMsg)
                                return@tryLaunchExclusiveSend
                            }
                            is BaseOneTapCommitDecision.DivertToSheet -> {
                                val fallbackToast = when (preCheck.reason) {
                                    BaseOneTapDivertReason.RECIPIENT_BRIDGED,
                                    BaseOneTapDivertReason.ADDRESS_REMOVED -> baseAddressRemovedMsg
                                    BaseOneTapDivertReason.ADDRESS_CHANGED -> baseAddressUpdatedMsg
                                    BaseOneTapDivertReason.EVALUATION_BLOCKED -> BaseSendUiLogic.QUOTE_ERROR_MESSAGE
                                }
                                controller.clearCommitted(tip.postId)
                                dismissActiveUndoToast()
                                openFreshBaseSheetOrToast(
                                    freshProfile = latestProfile,
                                    basePaymentsSnapshot = baseEng?.state?.value?.payments.orEmpty(),
                                    fallbackToast = fallbackToast
                                )
                                return@tryLaunchExclusiveSend
                            }
                            is BaseOneTapCommitDecision.Proceed -> Unit
                        }

                        val sendEngine = baseEng
                        val sendAddr = TipAssetLogic.normalizeEligibleBaseAddress(scheduledAddr)
                        val sendAmount = baseAmount
                        val expectedAccountPub = tip.accountPubkey?.trim()?.lowercase().orEmpty()
                        if (sendEngine == null || sendAddr == null || sendAmount == null || expectedAccountPub.isEmpty()) {
                            controller.clearCommitted(tip.postId)
                            dismissActiveUndoToast()
                            ShellToast.show(walletUnavailableMsg)
                            return@tryLaunchExclusiveSend
                        }
                        val sendPriceClient = BaseWalletRuntime.priceClient(appCtx)

                        executeBaseTipSend(
                            appContext = appCtx,
                            engine = sendEngine,
                            priceClient = sendPriceClient,
                            toAddress = sendAddr,
                            amount = sendAmount,
                            recipientPubkey = tip.recipientPubkey,
                            postId = tip.postId,
                            expectedAccountPubkey = expectedAccountPub,
                            requireUsdcReferenceForEth = true,
                            verifyRecipientBeforeSend = {
                                val refreshedProfile = FeedNetwork.profiles.value[normPub]
                                val recheck = TipHostLogic.evaluateBaseOneTapCommit(
                                    scheduledAccountPubkey = expectedAccountPub,
                                    currentAccountPubkey = FeedAccount.state.value.publicKeyHex,
                                    isWiping = BaseWalletRuntime.isWiping(),
                                    hasBaseEngine = true,
                                    scheduledBaseAddress = sendAddr,
                                    latestProfile = refreshedProfile,
                                    freshEvaluation = null,
                                    isSelfBaseAddress = isSelfNow,
                                    requireEvaluation = false
                                )
                                when (recheck) {
                                    is BaseOneTapCommitDecision.Proceed -> true
                                    is BaseOneTapCommitDecision.AbortUnavailable -> {
                                        controller.clearCommitted(tip.postId)
                                        dismissActiveUndoToast()
                                        ShellToast.show(walletUnavailableMsg)
                                        false
                                    }
                                    is BaseOneTapCommitDecision.DivertToSheet -> {
                                        val fallbackToast = when (recheck.reason) {
                                            BaseOneTapDivertReason.RECIPIENT_BRIDGED,
                                            BaseOneTapDivertReason.ADDRESS_REMOVED -> baseAddressRemovedMsg
                                            BaseOneTapDivertReason.ADDRESS_CHANGED -> baseAddressUpdatedMsg
                                            BaseOneTapDivertReason.EVALUATION_BLOCKED -> BaseSendUiLogic.QUOTE_ERROR_MESSAGE
                                        }
                                        controller.clearCommitted(tip.postId)
                                        dismissActiveUndoToast()
                                        openFreshBaseSheetOrToast(
                                            freshProfile = refreshedProfile,
                                            basePaymentsSnapshot = sendEngine.state.value.payments,
                                            fallbackToast = fallbackToast
                                        )
                                        false
                                    }
                                }
                            },
                            onQuoteFailed = { errMsg ->
                                controller.clearCommitted(tip.postId)
                                dismissActiveUndoToast()
                                openFreshBaseSheetOrToast(
                                    freshProfile = FeedNetwork.profiles.value[normPub] ?: latestProfile,
                                    basePaymentsSnapshot = sendEngine.state.value.payments,
                                    fallbackToast = errMsg
                                )
                            },
                            onBlocked = { blockMsg, _ ->
                                controller.clearCommitted(tip.postId)
                                dismissActiveUndoToast()
                                openFreshBaseSheetOrToast(
                                    freshProfile = FeedNetwork.profiles.value[normPub] ?: latestProfile,
                                    basePaymentsSnapshot = sendEngine.state.value.payments,
                                    fallbackToast = blockMsg
                                )
                            },
                            onUnavailable = { wipedMsg ->
                                controller.clearCommitted(tip.postId)
                                dismissActiveUndoToast()
                                ShellToast.show(wipedMsg)
                            },
                            onOutcome = { decision ->
                                decision.toastMessage?.let(ShellToast::show)
                                    ?: decision.inlineError?.let(ShellToast::show)
                            }
                        )
                    }
                    if (launched == null) {
                        WalletSendScope.endInFlightTip(tip.postId)
                        controller.clearCommitted(tip.postId)
                        dismissActiveUndoToast()
                        ShellToast.show(inProgressMsg)
                    }
                    return@OneTapTipUndoController
                }

                val normPub = tip.recipientPubkey.trim().lowercase()
                val latestProfile = FeedNetwork.profiles.value[normPub]
                val latestAddr = latestProfile?.kaspaAddress?.takeIf { KaspaAddress.isValid(it) }
                if (latestProfile != null && latestAddr == null) {
                    WalletSendScope.endInFlightTip(tip.postId)
                    controller.clearCommitted(tip.postId)
                    activeUndoToastSerial?.let { serial ->
                        ShellToast.dismissIfSerial(serial)
                        activeUndoToastSerial = null
                    }
                    ShellToast.show(addressRemovedMsg)
                } else if (latestAddr != null && !latestAddr.equals(tip.kaspaAddress, ignoreCase = true)) {
                    WalletSendScope.endInFlightTip(tip.postId)
                    controller.clearCommitted(tip.postId)
                    activeUndoToastSerial?.let { serial ->
                        ShellToast.dismissIfSerial(serial)
                        activeUndoToastSerial = null
                    }
                    if (ShellTipSheet.active == null && !WalletSendScope.isSending.value) {
                        ShellTipSheet.open(
                            TipSheetRequest(
                                kind = TipKind.TIP,
                                recipientPubkey = tip.recipientPubkey,
                                recipientName = latestProfile.shownName ?: tip.recipientName,
                                avatarUrl = latestProfile.picture?.takeIf { it.startsWith("https://") },
                                kaspaAddress = latestAddr,
                                baseAddress = TipAssetLogic.eligibleBaseAddress(latestProfile),
                                eligibleAssets = TipAssetLogic.tipEligibility(latestProfile),
                                postId = tip.postId,
                                initialAmountSompi = tip.amountSompi
                            )
                        )
                    } else {
                        ShellToast.show(addressUpdatedMsg)
                    }
                } else {
                    val appCtx = context.applicationContext
                    val senderOwner = FeedAccount.state.value.publicKeyHex.orEmpty()
                    WalletSendScope.launchSend(postId = tip.postId, alreadyMarkedInFlightTip = true) {
                        val outcome = engine.sendPayment(
                            toAddress = tip.kaspaAddress,
                            amountSompi = tip.amountSompi,
                            recipientName = tip.recipientName,
                            tipPostId = tip.postId,
                            tipRecipientPubkey = tip.recipientPubkey,
                            expectedFeeSompi = tip.expectedFeeSompi,
                            allowHighFeeRate = false
                        )
                        when (outcome) {
                            is SendOutcome.Sent -> Unit
                            is SendOutcome.QueuedOffline -> {
                                ChatPaymentController.notifyVerifiedNearbyTip(
                                    context = appCtx,
                                    recipientPubkey = tip.recipientPubkey,
                                    amountSompi = outcome.record.amountSompi,
                                    txId = outcome.record.txId,
                                    address = outcome.record.toAddress,
                                    fromAddress = outcome.record.fromAddress,
                                    pendingOffline = true,
                                    ownerPubkey = senderOwner
                                )
                                ShellToast.show(queuedMsg)
                            }
                            is SendOutcome.OutcomeUnknown -> ShellToast.show(checkingMsg)
                            is SendOutcome.Failed -> {
                                val isFeeUpdate = outcome.message == KaspaWalletEngine.HIGH_NETWORK_FEE_MESSAGE ||
                                    outcome.message.contains("more than shown", ignoreCase = true)
                                ShellToast.show(if (isFeeUpdate) feeUpdatedMsg else outcome.message)
                            }
                        }
                    }
                }
            }
        )
        controller
    }
    DisposableEffect(undoController) {
        onDispose {
            val cancelled = undoController.cancelAll()
            val serial = activeUndoToastSerial
            if (cancelled && serial != null) {
                ShellToast.dismissIfSerial(serial)
                activeUndoToastSerial = null
            }
        }
    }
    val pendingUndoIds by undoController.pendingPostIds.collectAsState()
    val pendingTipPostIds = remember(pendingUndoIds, inFlightTipPostIds, quotingTipPostIds) {
        pendingUndoIds + inFlightTipPostIds + quotingTipPostIds
    }

    video?.let {
        FullScreenVideo(
            url = it,
            onClose = {
                video = null
                videoPoster = null
            },
            posterUrl = videoPoster
        )
    }

    confirmDeletePost?.let { target ->
        val c = AppTheme.colors
        AlertDialog(
            onDismissRequest = { confirmDeletePost = null },
            containerColor = c.surface,
            title = {
                Text(
                    text = stringResource(R.string.p5_post_delete_title),
                    style = AppTheme.type.title3,
                    color = c.text
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.p5_post_delete_body),
                    style = AppTheme.type.small,
                    color = c.muted
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (deletingPost) return@TextButton
                        confirmDeletePost = null
                        deletingPost = true
                        scope.launch {
                            try {
                                val deleted = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                                    FeedNetwork.deletePost(context, target.id).also { ok ->
                                        ShellToast.show(if (ok) postDeletedMsg else postDeleteFailedMsg)
                                    }
                                }
                                if (deleted) {
                                    onPostDeleted(target.id)
                                }
                            } finally {
                                deletingPost = false
                            }
                        }
                    }
                ) {
                    Text(
                        text = stringResource(R.string.l2_requests_delete),
                        style = AppTheme.type.smallBold,
                        color = c.danger
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeletePost = null }) {
                    Text(
                        text = stringResource(R.string.p5_cancel),
                        style = AppTheme.type.smallSemi,
                        color = c.muted
                    )
                }
            }
        )
    }

    val dispatch: (String, PostAction) -> Unit = { id, action ->
        fun recordLocal(post: FeedPost, kind: LocalSignalKind) {
            val acct = me ?: return
            val topics = ForYouTopics.extractHashtags(post.text)
            val gen = FeedActions.currentGeneration()
            FeedActions.background {
                runCatching {
                    db.recordForYouSignal(
                        accountPubkey = acct,
                        authorPubkey = post.pubkey,
                        topics = topics,
                        kind = kind,
                        isAllowed = { FeedActions.isStillCurrent(gen, acct) }
                    )
                }
            }
        }
        if (action is PostAction.OpenQuoted) {
            ShellNavigator.openThread(action.postId)
        } else {
            val post = lookup(id)
            if (post != null) {
                when (action) {
                    PostAction.Open -> {
                        recordLocal(post, LocalSignalKind.OPEN)
                        onOpen(id)
                    }
                    PostAction.OpenAuthor -> openAuthor(post.pubkey, me)
                    PostAction.Reply -> {
                        recordLocal(post, LocalSignalKind.REPLY)
                        onReply(id)
                    }
                    PostAction.Repost -> {
                        recordLocal(post, LocalSignalKind.REPOST)
                        FeedNetwork.repostInBackground(context, post)
                    }
                    PostAction.Quote -> {
                        recordLocal(post, LocalSignalKind.REPOST)
                        val link = runCatching { postLink(id) }.getOrNull()
                        ShellNavigator.openCompose(initialText = link?.let { "\n\n$it" })
                    }
                    PostAction.Like -> {
                        recordLocal(post, LocalSignalKind.LIKE)
                        FeedNetwork.toggleLikeInBackground(context, post)
                    }
                    PostAction.Tip -> {
                    recordLocal(post, LocalSignalKind.TIP)
                    val alreadyPendingOrInFlight = undoController.isPending(post.id) ||
                        WalletSendScope.isTipInFlight(post.id) ||
                        isQuoting(post.id)
                    if (!post.pubkey.equals(me, ignoreCase = true) && !alreadyPendingOrInFlight) {
                        val p = profiles[post.pubkey.lowercase()] ?: profiles[post.pubkey]
                        val eligibleAssets = TipAssetLogic.tipEligibility(p)
                        val addr = TipAssetLogic.eligibleKaspaAddress(p)
                        val baseAddr = TipAssetLogic.eligibleBaseAddress(p)
                        if (eligibleAssets.isNotEmpty() && p != null) {
                            val name = p.shownName ?: FeedKeys.shortNpub(post.pubkey)
                            val avatar = p.picture?.takeIf { it.startsWith("https://") }
                            val hasBlocking = TipHostLogic.postHasBlockingPayment(
                                postId = post.id,
                                payments = wallet.payments,
                                inFlightTipPostIds = inFlightTipPostIds,
                                basePayments = basePayments
                            )
                            val priorWarning = TipHostLogic.priorPaymentWarningForPost(
                                postId = post.id,
                                payments = wallet.payments,
                                inProgressMessage = inProgressMsg,
                                inFlightTipPostIds = inFlightTipPostIds,
                                basePayments = basePayments
                            )

                            fun openTipSheet(
                                warning: String? = priorWarning,
                                freshKaspa: String? = addr,
                                freshBase: String? = baseAddr,
                                freshEligible: Set<AssetId> = eligibleAssets
                            ) {
                                ShellTipSheet.open(
                                    TipSheetRequest(
                                        kind = TipKind.TIP,
                                        recipientPubkey = post.pubkey,
                                        recipientName = name,
                                        avatarUrl = avatar,
                                        kaspaAddress = freshKaspa,
                                        baseAddress = freshBase,
                                        eligibleAssets = freshEligible,
                                        postId = post.id,
                                        initialAmountSompi = defaultTipSompi.takeIf { it > 0L },
                                        priorPaymentWarning = warning
                                    )
                                )
                            }

                            val lastAsset = rememberedLastAsset
                            if (lastAsset == AssetId.USDC_BASE || lastAsset == AssetId.ETH_BASE) {
                                val targetAsset = lastAsset
                                val rememberedAmount = when (targetAsset) {
                                    AssetId.USDC_BASE -> rememberedUsdcUnits?.takeIf { it > BigInteger.ZERO }?.let {
                                        AssetAmount(AssetId.USDC_BASE, it)
                                    }
                                    AssetId.ETH_BASE -> rememberedEthWei?.takeIf { it > BigInteger.ZERO }?.let {
                                        AssetAmount(AssetId.ETH_BASE, it)
                                    }
                                    AssetId.KAS -> null
                                }
                                val capturedAccountPub = account.publicKeyHex?.trim()?.lowercase().orEmpty()
                                val baseEng = baseWallet.engine
                                val ownBaseAddr = baseWallet.ownBaseAddress
                                val isSelfBase = baseAddr != null && ownBaseAddr != null &&
                                    baseAddr.equals(ownBaseAddr, ignoreCase = true)
                                val canAttemptQuote = baseAddr != null &&
                                    rememberedAmount != null &&
                                    targetAsset in eligibleAssets &&
                                    baseWallet.available &&
                                    baseEng != null &&
                                    capturedAccountPub.isNotEmpty() &&
                                    !isSelfBase &&
                                    !hasBlocking &&
                                    !undoController.hasAnyPending()
                                if (!canAttemptQuote) {
                                    openTipSheet()
                                } else if (tryMarkQuoting(post.id)) {
                                    scope.launch {
                                        try {
                                            val quoteResult = withTimeoutOrNull(BASE_ONE_TAP_QUOTE_TIMEOUT_MS) {
                                                withContext(Dispatchers.IO) {
                                                    val fee = baseEng.quoteFee(
                                                        asset = targetAsset,
                                                        toAddress = baseAddr,
                                                        amountUnits = rememberedAmount.units
                                                    ).getOrNull() ?: return@withContext null
                                                    val refFee = if (targetAsset == AssetId.ETH_BASE) {
                                                        baseEng.quoteUsdcReferenceFee().getOrNull()
                                                            ?: return@withContext null
                                                    } else {
                                                        fee
                                                    }
                                                    fee to refFee
                                                }
                                            }
                                            val liveAccountPub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase().orEmpty()
                                            if (liveAccountPub != capturedAccountPub || BaseWalletRuntime.isWiping()) {
                                                return@launch
                                            }
                                            val (feeQuote, usdcRefQuote) = quoteResult ?: run {
                                                openTipSheet()
                                                return@launch
                                            }
                                            val latestSnap = baseEng.state.value
                                            val latestPrices = priceClient.prices.value
                                            val nowMs = System.currentTimeMillis()
                                            val baseEval = BaseSendModel.evaluate(
                                                asset = targetAsset,
                                                amountInput = BaseSendAmountInput.Exact(rememberedAmount),
                                                ethBalance = latestSnap.availableEth,
                                                usdcBalance = latestSnap.availableUsdc,
                                                feeQuote = feeQuote,
                                                prices = latestPrices,
                                                usdcFeeQuote = usdcRefQuote,
                                                sendKind = BaseSendKind.TIP,
                                                nowMs = nowMs
                                            )
                                            val freshProfile = FeedNetwork.profiles.value[post.pubkey.lowercase()] ?: p
                                            val freshEligible = TipAssetLogic.tipEligibility(freshProfile)
                                            val freshBaseAddr = TipAssetLogic.eligibleBaseAddress(freshProfile)
                                            val freshKaspaAddr = TipAssetLogic.eligibleKaspaAddress(freshProfile)
                                            val liveHasBlocking = TipHostLogic.postHasBlockingPayment(
                                                postId = post.id,
                                                payments = engine.state.value.payments,
                                                inFlightTipPostIds = WalletSendScope.inFlightTipPostIds.value,
                                                basePayments = baseEng.state.value.payments
                                            )
                                            val addressStillMatches = freshBaseAddr != null &&
                                                freshBaseAddr.equals(baseAddr, ignoreCase = true)
                                            val allowBaseAutoSend = addressStillMatches &&
                                                TipHostLogic.canAutoSendBaseOneTap(
                                                    rememberedAsset = targetAsset,
                                                    rememberedAmount = rememberedAmount,
                                                    recipientAssets = freshEligible,
                                                    hasBaseEngine = true,
                                                    evaluation = baseEval,
                                                    hasBlockingPostPayment = liveHasBlocking,
                                                    anyUndoPending = undoController.hasAnyPending(),
                                                    isSelfBaseAddress = isSelfBase
                                                )
                                            if (allowBaseAutoSend) {
                                                val scheduled = undoController.schedule(
                                                    PendingOneTapTip(
                                                        postId = post.id,
                                                        recipientPubkey = post.pubkey,
                                                        recipientName = name,
                                                        asset = targetAsset,
                                                        baseAddress = baseAddr,
                                                        baseAmount = rememberedAmount,
                                                        accountPubkey = capturedAccountPub
                                                    )
                                                )
                                                if (scheduled) {
                                                    scope.launch {
                                                        runCatching {
                                                            FeedNetwork.fetchLatestProfile(context, post.pubkey, timeoutMs = 2_200L)
                                                        }
                                                    }
                                                    val first = WalletHostLogic.shortFirstName(name)
                                                    val amtLabel = TipAssetLogic.tipAmountLabel(rememberedAmount, latestPrices, nowMs)
                                                    activeUndoToastSerial = ShellToast.show(
                                                        message = context.getString(R.string.p5_tip_tipping_base_toast, first, amtLabel),
                                                        actionLabel = undoLabel,
                                                        durationMs = OneTapTipUndoController.UNDO_DELAY_MS,
                                                        onAction = {
                                                            if (undoController.undo(post.id)) {
                                                                activeUndoToastSerial = null
                                                                ShellToast.show(undoneMsg)
                                                            } else if (undoController.wasCommitted(post.id)) {
                                                                ShellToast.show(alreadySentMsg)
                                                            }
                                                        }
                                                    )
                                                }
                                            } else if (freshEligible.isNotEmpty()) {
                                                val freshWarning = TipHostLogic.priorPaymentWarningForPost(
                                                    postId = post.id,
                                                    payments = engine.state.value.payments,
                                                    inProgressMessage = inProgressMsg,
                                                    inFlightTipPostIds = WalletSendScope.inFlightTipPostIds.value,
                                                    basePayments = baseEng.state.value.payments
                                                )
                                                openTipSheet(
                                                    warning = freshWarning,
                                                    freshKaspa = freshKaspaAddr,
                                                    freshBase = freshBaseAddr,
                                                    freshEligible = freshEligible
                                                )
                                            }
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (_: Throwable) {
                                            openTipSheet()
                                        } finally {
                                            unmarkQuoting(post.id)
                                        }
                                    }
                                }
                            } else {
                                val eval = if (addr != null) {
                                    KaspaTipSheetModel.evaluate(
                                        spendableUtxos = wallet.spendableUtxos,
                                        amountSompi = if (defaultTipSompi > 0L) defaultTipSompi else 100_000_000L,
                                        feeRateSompiPerGram = wallet.feeRateSompiPerGram,
                                        recipientAddress = addr
                                    )
                                } else {
                                    null
                                }
                                val allowAutoSend = addr != null &&
                                    eval != null &&
                                    !undoController.hasAnyPending() &&
                                    TipHostLogic.canAutoSendOneTap(
                                        defaultAmountSompi = defaultTipSompi,
                                        evaluation = eval,
                                        highNetworkFee = wallet.highNetworkFee,
                                        hasAnyBlockingPostPayment = hasBlocking
                                    )
                                if (allowAutoSend) {
                                    val scheduled = undoController.schedule(
                                        PendingOneTapTip(
                                            postId = post.id,
                                            recipientPubkey = post.pubkey,
                                            recipientName = name,
                                            kaspaAddress = addr,
                                            amountSompi = defaultTipSompi,
                                            expectedFeeSompi = eval.estimatedFeeSompi
                                        )
                                    )
                                    if (scheduled) {
                                        scope.launch {
                                            runCatching {
                                                FeedNetwork.fetchLatestProfile(context, post.pubkey, timeoutMs = 2_200L)
                                            }
                                        }
                                        val first = WalletHostLogic.shortFirstName(name)
                                        val amtLabel = KaspaUnit.plain(defaultTipSompi)
                                        activeUndoToastSerial = ShellToast.show(
                                            message = context.getString(R.string.p5_tip_tipping_toast, first, amtLabel),
                                            actionLabel = undoLabel,
                                            durationMs = OneTapTipUndoController.UNDO_DELAY_MS,
                                            onAction = {
                                                if (undoController.undo(post.id)) {
                                                    activeUndoToastSerial = null
                                                    ShellToast.show(undoneMsg)
                                                } else if (undoController.wasCommitted(post.id)) {
                                                    ShellToast.show(alreadySentMsg)
                                                }
                                            }
                                        )
                                    }
                                } else {
                                    openTipSheet()
                                }
                            }
                        }
                    }
                }
                PostAction.TipLongPress -> {
                    val alreadyPendingOrInFlight = undoController.isPending(post.id) ||
                        WalletSendScope.isTipInFlight(post.id) ||
                        isQuoting(post.id)
                    if (!post.pubkey.equals(me, ignoreCase = true) && !alreadyPendingOrInFlight) {
                        val p = profiles[post.pubkey.lowercase()] ?: profiles[post.pubkey]
                        val eligibleAssets = TipAssetLogic.tipEligibility(p)
                        val addr = TipAssetLogic.eligibleKaspaAddress(p)
                        val baseAddr = TipAssetLogic.eligibleBaseAddress(p)
                        if (eligibleAssets.isNotEmpty() && p != null) {
                            val name = p.shownName ?: FeedKeys.shortNpub(post.pubkey)
                            val avatar = p.picture?.takeIf { it.startsWith("https://") }
                            val priorWarning = TipHostLogic.priorPaymentWarningForPost(
                                postId = post.id,
                                payments = wallet.payments,
                                inProgressMessage = inProgressMsg,
                                inFlightTipPostIds = inFlightTipPostIds,
                                basePayments = basePayments
                            )
                            ShellTipSheet.open(
                                TipSheetRequest(
                                    kind = TipKind.TIP,
                                    recipientPubkey = post.pubkey,
                                    recipientName = name,
                                    avatarUrl = avatar,
                                    kaspaAddress = addr,
                                    baseAddress = baseAddr,
                                    eligibleAssets = eligibleAssets,
                                    postId = post.id,
                                    initialAmountSompi = defaultTipSompi.takeIf { it > 0L },
                                    priorPaymentWarning = priorWarning
                                )
                            )
                        }
                    }
                }
                PostAction.Share -> {
                    val link = runCatching { postLink(id) }.getOrNull() ?: post.text
                    val shareText = if (post.text.isNotBlank()) "${post.text.take(180)}\n\n$link" else link
                    val launched = try {
                        val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(android.content.Intent.EXTRA_TEXT, shareText)
                        }
                        val chooser = android.content.Intent.createChooser(send, null)
                        if (context !is android.app.Activity) {
                            chooser.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(chooser)
                        true
                    } catch (_: Exception) {
                        false
                    }
                    if (!launched) {
                        copyText(context, "post", link)
                        ShellToast.show(linkCopied)
                    }
                }
                PostAction.PlayVideo -> {
                    val v = NoteMediaExtractor.extract(post.text, PostMediaCache.imeta(db, id)).video
                    video = v?.url
                    videoPoster = v?.posterUrl
                }
                PostAction.LoadPicture -> onLoadPicture(id)
                PostAction.Delete -> {
                    if (me != null && post.pubkey.equals(me, ignoreCase = true) && !deletingPost) {
                        confirmDeletePost = post
                    }
                }
                is PostAction.OpenQuoted -> ShellNavigator.openThread(action.postId)
                PostAction.ShowLessAuthor -> {
                    val acct = me
                    if (acct != null && !post.pubkey.equals(acct, ignoreCase = true)) {
                        val gen = FeedActions.currentGeneration()
                        FeedActions.background {
                            runCatching {
                                db.setForYouShowLessAuthor(
                                    accountPubkey = acct,
                                    authorPubkey = post.pubkey,
                                    enabled = true,
                                    isAllowed = { FeedActions.isStillCurrent(gen, acct) }
                                )
                            }
                        }
                        ForYouFeed.removePostsByAuthor(post.pubkey)
                        ShellToast.show(context.getString(R.string.l1_toast_show_less))
                    }
                }
                is PostAction.ShowLessTopic -> {
                    val acct = me
                    val clean = ForYouTopics.normalizeTopic(action.topic)
                    if (acct != null && clean != null) {
                        val gen = FeedActions.currentGeneration()
                        FeedActions.background {
                            runCatching {
                                db.setForYouShowLessTopic(
                                    accountPubkey = acct,
                                    topic = clean,
                                    enabled = true,
                                    isAllowed = { FeedActions.isStillCurrent(gen, acct) }
                                )
                            }
                        }
                        ForYouFeed.removePostsByTopic(clean)
                        ShellToast.show(context.getString(R.string.l1_toast_show_less))
                    }
                }
                is PostAction.ToggleFollowTopic -> {
                    val acct = me
                    val clean = ForYouTopics.normalizeTopic(action.topic)
                    if (acct != null && clean != null) {
                        val gen = FeedActions.currentGeneration()
                        FeedActions.background {
                            if (!FeedActions.isStillCurrent(gen, acct)) return@background
                            val currentlyFollowed = runCatching {
                                clean in db.loadPersonalSignals(acct).followedTopics
                            }.getOrDefault(false)
                            val next = !currentlyFollowed
                            runCatching {
                                db.setForYouFollowedTopic(
                                    accountPubkey = acct,
                                    topic = clean,
                                    followed = next,
                                    isAllowed = { FeedActions.isStillCurrent(gen, acct) }
                                )
                            }
                            if (!FeedActions.isStillCurrent(gen, acct)) return@background
                            val msg = if (next) {
                                context.getString(R.string.l1_toast_topic_followed, clean)
                            } else {
                                context.getString(R.string.l1_toast_topic_unfollowed, clean)
                            }
                            ShellToast.show(msg)
                        }
                    }
                }
            }
            }
        }
    }

    return PostActionsHandle(dispatch = dispatch, pendingTipPostIds = pendingTipPostIds)
}
