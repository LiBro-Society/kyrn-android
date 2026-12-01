package com.bitchat.android.shell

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
import com.bitchat.android.R
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.feed.FeedPost
import com.bitchat.android.feed.ProfileData
import com.bitchat.android.feed.media.FullScreenVideo
import com.bitchat.android.feed.media.NoteMediaExtractor
import com.bitchat.android.feed.media.PostMediaCache
import com.bitchat.android.kaspa.KaspaPreferenceManager
import com.bitchat.android.kaspa.KaspaTipSheetModel
import com.bitchat.android.kaspa.KaspaWalletEngine
import com.bitchat.android.kaspa.KaspaWalletRuntime
import com.bitchat.android.kaspa.SendOutcome
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaUnit
import com.bitchat.android.ui.screens.post.PostAction
import com.bitchat.android.ui.screens.tip.TipKind
import kotlinx.coroutines.launch

/** Dispatch callback plus live set of post IDs currently inside their 3-second undo window or in-flight send. */
data class PostActionsHandle(
    val dispatch: (String, PostAction) -> Unit,
    val pendingTipPostIds: Set<String>
)

/**
 * One handler for everything a post card can do, shared by Home, threads, and profiles.
 * Implements one-tap tipping with a 3-second undo window (nothing is signed, reserved, or
 * sent before 3 seconds elapse), hold-to-pick via [ShellTipSheet], and full-screen video.
 */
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
    val defaultTipSompi by KaspaPreferenceManager.defaultAmountFlow.collectAsState()
    val inFlightTipPostIds by WalletSendScope.inFlightTipPostIds.collectAsState()
    var video by remember { mutableStateOf<String?>(null) }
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

    val undoController = remember(engine) {
        lateinit var controller: OneTapTipUndoController
        controller = OneTapTipUndoController(
            scope = scope,
            delayMs = OneTapTipUndoController.UNDO_DELAY_MS,
            // Register postId in WalletSendScope synchronously BEFORE pendingJobs clears so
            // there is zero gap between the 3s countdown ending and ledger insertion.
            onBeforeCommitClear = { tip -> WalletSendScope.beginInFlightTip(tip.postId) },
            onCommit = { tip ->
                // Check if a fresh kind-0 profile fetch during the 3-second undo window revealed
                // a removed or newer verified Kaspa address (for example, recipient switched wallets).
                // Never broadcast to a removed/revoked address or silently redirect without confirmation.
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
                                postId = tip.postId,
                                initialAmountSompi = tip.amountSompi
                            )
                        )
                    } else {
                        ShellToast.show(addressUpdatedMsg)
                    }
                } else {
                    val appCtx = context.applicationContext
                    val senderOwner = com.bitchat.android.feed.FeedAccount.state.value.publicKeyHex.orEmpty()
                    // Run committed broadcast on app-lifetime scope with guaranteed cleanup.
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
    // Leaving the screen cancels any pending 3-second tip before signing or sending, and dismisses
    // the active Undo toast so a stale tap can never report "Already sent".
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
    val pendingTipPostIds = remember(pendingUndoIds, inFlightTipPostIds) { pendingUndoIds + inFlightTipPostIds }

    video?.let { FullScreenVideo(url = it, onClose = { video = null }) }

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
                                // Deleting an open thread's root removes this host from
                                // composition, so the toast must survive scope cancellation.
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
        if (action is PostAction.OpenQuoted) {
            ShellNavigator.openThread(action.postId)
        } else {
            val post = lookup(id)
            if (post != null) {
                when (action) {
                    PostAction.Open -> onOpen(id)
                    PostAction.OpenAuthor -> openAuthor(post.pubkey, me)
                    PostAction.Reply -> onReply(id)
                    PostAction.Repost -> FeedNetwork.repost(context, post)
                    PostAction.Quote -> {
                        val link = runCatching { postLink(id) }.getOrNull()
                        ShellNavigator.openCompose(initialText = link?.let { "\n\n$it" })
                    }
                    PostAction.Like -> FeedNetwork.toggleLike(context, post)
                    PostAction.Tip -> {
                    val alreadyPendingOrInFlight = undoController.isPending(post.id) ||
                        WalletSendScope.isTipInFlight(post.id)
                    if (!post.pubkey.equals(me, ignoreCase = true) && !alreadyPendingOrInFlight) {
                        val p = profiles[post.pubkey.lowercase()] ?: profiles[post.pubkey]
                        val addr = p?.kaspaAddress?.takeIf { KaspaAddress.isValid(it) }
                        if (addr != null) {
                            val name = p.shownName ?: FeedKeys.shortNpub(post.pubkey)
                            val avatar = p.picture?.takeIf { it.startsWith("https://") }
                            val hasBlocking = TipHostLogic.postHasBlockingPayment(post.id, wallet.payments, inFlightTipPostIds)
                            val priorWarning = TipHostLogic.priorPaymentWarningForPost(
                                post.id, wallet.payments, inProgressMsg, inFlightTipPostIds
                            )
                            val eval = KaspaTipSheetModel.evaluate(
                                spendableUtxos = wallet.spendableUtxos,
                                amountSompi = if (defaultTipSompi > 0L) defaultTipSompi else 100_000_000L,
                                feeRateSompiPerGram = wallet.feeRateSompiPerGram,
                                recipientAddress = addr
                            )
                            // Don't clobber another post's active Undo toast; open sheet if one is already pending.
                            val allowAutoSend = !undoController.hasAnyPending() &&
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
                                    // Refresh recipient kind-0 profile in parallel during the 3-second
                                    // undo window so a recently switched wallet address is caught before broadcast.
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
                                ShellTipSheet.open(
                                    TipSheetRequest(
                                        kind = TipKind.TIP,
                                        recipientPubkey = post.pubkey,
                                        recipientName = name,
                                        avatarUrl = avatar,
                                        kaspaAddress = addr,
                                        postId = post.id,
                                        initialAmountSompi = defaultTipSompi.takeIf { it > 0L },
                                        priorPaymentWarning = priorWarning
                                    )
                                )
                            }
                        }
                    }
                }
                PostAction.TipLongPress -> {
                    val alreadyPendingOrInFlight = undoController.isPending(post.id) ||
                        WalletSendScope.isTipInFlight(post.id)
                    if (!post.pubkey.equals(me, ignoreCase = true) && !alreadyPendingOrInFlight) {
                        val p = profiles[post.pubkey.lowercase()] ?: profiles[post.pubkey]
                        val addr = p?.kaspaAddress?.takeIf { KaspaAddress.isValid(it) }
                        if (addr != null) {
                            val name = p.shownName ?: FeedKeys.shortNpub(post.pubkey)
                            val avatar = p.picture?.takeIf { it.startsWith("https://") }
                            val priorWarning = TipHostLogic.priorPaymentWarningForPost(
                                post.id, wallet.payments, inProgressMsg, inFlightTipPostIds
                            )
                            ShellTipSheet.open(
                                TipSheetRequest(
                                    kind = TipKind.TIP,
                                    recipientPubkey = post.pubkey,
                                    recipientName = name,
                                    avatarUrl = avatar,
                                    kaspaAddress = addr,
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
                PostAction.PlayVideo ->
                    video = NoteMediaExtractor.extract(post.text, PostMediaCache.imeta(db, id)).video?.url
                PostAction.LoadPicture -> onLoadPicture(id)
                PostAction.Delete -> {
                    if (me != null && post.pubkey.equals(me, ignoreCase = true) && !deletingPost) {
                        confirmDeletePost = post
                    }
                }
                is PostAction.OpenQuoted -> ShellNavigator.openThread(action.postId)
            }
            }
        }
    }

    return PostActionsHandle(dispatch = dispatch, pendingTipPostIds = pendingTipPostIds)
}
