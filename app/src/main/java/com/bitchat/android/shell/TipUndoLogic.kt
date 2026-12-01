package com.bitchat.android.shell

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.bitchat.android.kaspa.KaspaPaymentLifecycle
import com.bitchat.android.kaspa.KaspaWalletEngine
import com.bitchat.android.kaspa.PaymentRecord
import com.bitchat.android.kaspa.PaymentStatus
import com.bitchat.android.kaspa.TipEvaluation
import com.bitchat.android.kaspa.core.KaspaUnit
import com.bitchat.android.ui.screens.post.TipState
import com.bitchat.android.ui.screens.tip.TipKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * App-lifetime scope and in-flight state for committed wallet broadcasts.
 *
 * Guarantees:
 * - Leaving or recreating an Activity never cancels a committed send.
 * - [isSending] survives Activity recreation so Confirm/Review/Back stay guarded until the send completes.
 * - [inFlightTipPostIds] closes the post-3s gap between undo expiry and ledger insertion.
 */
object WalletSendScope {
    val scope: CoroutineScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

    private val lock = Any()
    private var activeSendCount = 0
    private val _isSending = MutableStateFlow(false)
    val isSending: StateFlow<Boolean> = _isSending.asStateFlow()

    private val activeTipPosts = LinkedHashMap<String, Int>()
    private val _inFlightTipPostIds = MutableStateFlow<Set<String>>(emptySet())
    val inFlightTipPostIds: StateFlow<Set<String>> = _inFlightTipPostIds.asStateFlow()

    fun beginSend() {
        synchronized(lock) {
            activeSendCount++
            _isSending.value = true
        }
    }

    fun endSend() {
        synchronized(lock) {
            if (activeSendCount > 0) activeSendCount--
            _isSending.value = activeSendCount > 0
        }
    }

    fun beginInFlightTip(postId: String) {
        val norm = postId.trim().lowercase()
        if (norm.isEmpty()) return
        synchronized(lock) {
            activeTipPosts[norm] = (activeTipPosts[norm] ?: 0) + 1
            _inFlightTipPostIds.value = activeTipPosts.keys.toSet()
        }
    }

    fun endInFlightTip(postId: String) {
        val norm = postId.trim().lowercase()
        if (norm.isEmpty()) return
        synchronized(lock) {
            val cur = (activeTipPosts[norm] ?: 0) - 1
            if (cur <= 0) activeTipPosts.remove(norm) else activeTipPosts[norm] = cur
            _inFlightTipPostIds.value = activeTipPosts.keys.toSet()
        }
    }

    fun isTipInFlight(postId: String): Boolean {
        val norm = postId.trim().lowercase()
        return synchronized(lock) { norm in activeTipPosts }
    }

    /**
     * Launches a committed wallet send on [launchScope], tracking [isSending] and optional [postId]
     * synchronously before launch and releasing both via `invokeOnCompletion` so even a
     * coroutine cancelled before it starts cannot leak state.
     */
    fun launchSend(
        postId: String? = null,
        alreadyMarkedInFlightTip: Boolean = false,
        launchScope: CoroutineScope = scope,
        block: suspend () -> Unit
    ): Job {
        val normPost = postId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        beginSend()
        if (normPost != null && !alreadyMarkedInFlightTip) {
            beginInFlightTip(normPost)
        }
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        val releaseOnce = {
            if (released.compareAndSet(false, true)) {
                if (normPost != null) endInFlightTip(normPost)
                endSend()
            }
        }
        return try {
            launchScope.launch { block() }.also { job ->
                job.invokeOnCompletion { releaseOnce() }
            }
        } catch (t: Throwable) {
            releaseOnce()
            throw t
        }
    }

    /**
     * Atomically checks that no send is already active before launching an exclusive UI-confirmed
     * send (`SendHost` / `ShellTipSheetOverlay`). Returns `null` without invoking [block] if any
     * send is already in flight, and releases state via `invokeOnCompletion`.
     */
    fun tryLaunchExclusiveSend(
        postId: String? = null,
        launchScope: CoroutineScope = scope,
        block: suspend () -> Unit
    ): Job? {
        val normPost = postId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        synchronized(lock) {
            if (activeSendCount > 0) return null
            activeSendCount++
            _isSending.value = true
            if (normPost != null) {
                activeTipPosts[normPost] = (activeTipPosts[normPost] ?: 0) + 1
                _inFlightTipPostIds.value = activeTipPosts.keys.toSet()
            }
        }
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        val releaseOnce = {
            if (released.compareAndSet(false, true)) {
                if (normPost != null) endInFlightTip(normPost)
                endSend()
            }
        }
        return try {
            launchScope.launch { block() }.also { job ->
                job.invokeOnCompletion { releaseOnce() }
            }
        } catch (t: Throwable) {
            releaseOnce()
            throw t
        }
    }

    internal fun resetForTests() {
        synchronized(lock) {
            activeSendCount = 0
            _isSending.value = false
            activeTipPosts.clear()
            _inFlightTipPostIds.value = emptySet()
        }
    }
}

/** Request to open the bottom tip/send-in-chat sheet. */
data class TipSheetRequest(
    val kind: TipKind,
    val recipientPubkey: String,
    val recipientName: String,
    val avatarUrl: String?,
    val kaspaAddress: String,
    val postId: String? = null,
    val initialAmountSompi: Long? = null,
    val priorPaymentWarning: String? = null,
    val onSent: ((PaymentRecord) -> Unit)? = null
)

/** Shell-level holder so TipSheet (and its "Add $KAS" Receive sheet) always renders above every screen and tab bar. */
object ShellTipSheet {
    var active by mutableStateOf<TipSheetRequest?>(null)
        private set

    fun open(request: TipSheetRequest) {
        active = request
    }

    fun close() {
        active = null
    }
}

/** A one-tap post tip waiting through the 3-second undo window before any wallet signing happens. */
data class PendingOneTapTip(
    val postId: String,
    val recipientPubkey: String,
    val recipientName: String,
    val kaspaAddress: String,
    val amountSompi: Long,
    val expectedFeeSompi: Long
)

/**
 * Three-second undo state machine for one-tap tips.
 *
 * Guarantees:
 * - Nothing is signed, reserved, or sent before [delayMs] elapses.
 * - [undo], [cancelAll] (leaving screen), and scope/process cancellation guarantee [onCommit] is never called.
 * - A second [schedule] call for a post already in the undo window is ignored and returns false.
 * - Job cleanup in `finally` checks job identity so a cancelled job can never remove a re-scheduled job.
 * - [onBeforeCommitClear] runs synchronously before removing from `pendingJobs` so in-flight tracking has zero gap.
 * - [wasCommitted] distinguishes committed tips from cancelled tips so a stale Undo tap never says "Already sent".
 */
class OneTapTipUndoController(
    private val scope: CoroutineScope,
    private val delayMs: Long = UNDO_DELAY_MS,
    private val onBeforeCommitClear: ((PendingOneTapTip) -> Unit)? = null,
    private val onCommit: suspend (PendingOneTapTip) -> Unit
) {
    private val lock = Any()
    private val pendingJobs = LinkedHashMap<String, Job>()
    private val committedPostIds = HashSet<String>()
    private val _pendingPostIds = MutableStateFlow<Set<String>>(emptySet())
    val pendingPostIds: StateFlow<Set<String>> = _pendingPostIds.asStateFlow()

    fun isPending(postId: String): Boolean = synchronized(lock) { postId in pendingJobs }

    fun hasAnyPending(): Boolean = synchronized(lock) { pendingJobs.isNotEmpty() }

    fun wasCommitted(postId: String): Boolean = synchronized(lock) { postId in committedPostIds }

    /** Clears committed status when [onCommit] diverts or aborts instead of broadcasting. */
    fun clearCommitted(postId: String) {
        synchronized(lock) { committedPostIds.remove(postId) }
    }

    /**
     * Starts the undo countdown for [tip]. Returns false if [tip.postId] is already pending.
     */
    fun schedule(tip: PendingOneTapTip): Boolean {
        val job = synchronized(lock) {
            if (tip.postId in pendingJobs) return false
            committedPostIds.remove(tip.postId)
            val launched = scope.launch {
                val self = coroutineContext[Job]
                var committed = false
                try {
                    delay(delayMs)
                    committed = true
                    onBeforeCommitClear?.invoke(tip)
                } finally {
                    synchronized(lock) {
                        if (pendingJobs[tip.postId] === self) {
                            pendingJobs.remove(tip.postId)
                            _pendingPostIds.value = pendingJobs.keys.toSet()
                        }
                        if (committed) {
                            committedPostIds.add(tip.postId)
                        }
                    }
                }
                onCommit(tip)
            }
            pendingJobs[tip.postId] = launched
            _pendingPostIds.value = pendingJobs.keys.toSet()
            launched
        }
        return job.isActive || job.isCompleted
    }

    /** Cancels a pending tip before it commits. Returns true if an active countdown was cancelled. */
    fun undo(postId: String): Boolean {
        val job = synchronized(lock) {
            val removed = pendingJobs.remove(postId)
            _pendingPostIds.value = pendingJobs.keys.toSet()
            removed
        } ?: return false
        job.cancel()
        return true
    }

    /** Cancels all pending tips (for example when leaving the screen). Returns true if any tip was cancelled. */
    fun cancelAll(): Boolean {
        val jobs = synchronized(lock) {
            val copy = pendingJobs.values.toList()
            pendingJobs.clear()
            _pendingPostIds.value = emptySet()
            copy
        }
        jobs.forEach { it.cancel() }
        return jobs.isNotEmpty()
    }

    companion object {
        const val UNDO_DELAY_MS = 3_000L
    }
}

/** Pure UI mapping rules for one-tap tips and post [TipState] values. */
object TipHostLogic {

    /**
     * Returns true when a prior payment for the same post must block one-tap auto-send:
     * - any active/in-progress tip (`SIGNED_OFFLINE`, `SENT`, `OUTCOME_UNKNOWN`, `NOT_CONFIRMED`, `ACCEPTED`), or
     * - any `FAILED`/`EXPIRED` tip whose outcome is uncertain (`!KaspaPaymentLifecycle.canMakeNewPayment`).
     */
    fun priorPaymentBlocksAutoSend(record: PaymentRecord?): Boolean {
        if (record == null) return false
        if (record.status.isActive) return true
        if ((record.status == PaymentStatus.FAILED || record.status == PaymentStatus.EXPIRED) &&
            !KaspaPaymentLifecycle.canMakeNewPayment(record)
        ) {
            return true
        }
        return false
    }

    /**
     * Returns true if ANY ledger record for [postId] blocks auto-send or a tip for [postId] is currently
     * in flight on [WalletSendScope].
     */
    fun postHasBlockingPayment(
        postId: String,
        payments: List<PaymentRecord>,
        inFlightTipPostIds: Set<String> = emptySet()
    ): Boolean {
        val norm = postId.trim().lowercase()
        if (inFlightTipPostIds.any { it.equals(norm, ignoreCase = true) }) return true
        return paymentsForPost(postId, payments).any { priorPaymentBlocksAutoSend(it) }
    }

    /** Warning message to display in `TipSheet` when a single prior tip record blocks auto-send. */
    fun priorPaymentWarningForSheet(latest: PaymentRecord?, inProgressMessage: String): String? {
        if (latest == null) return null
        if ((latest.status == PaymentStatus.FAILED || latest.status == PaymentStatus.EXPIRED) &&
            !KaspaPaymentLifecycle.canMakeNewPayment(latest)
        ) {
            return KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE
        }
        if (latest.status.isActive) {
            return inProgressMessage
        }
        return null
    }

    /**
     * Checks ALL payments for [postId] plus [inFlightTipPostIds] so a newer retryable failure can never
     * hide an older active or uncertain tip warning.
     */
    fun priorPaymentWarningForPost(
        postId: String,
        payments: List<PaymentRecord>,
        inProgressMessage: String,
        inFlightTipPostIds: Set<String> = emptySet()
    ): String? {
        val postPayments = paymentsForPost(postId, payments)
        if (postPayments.any {
                (it.status == PaymentStatus.FAILED || it.status == PaymentStatus.EXPIRED) &&
                    !KaspaPaymentLifecycle.canMakeNewPayment(it)
            }
        ) {
            return KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE
        }
        val norm = postId.trim().lowercase()
        if (inFlightTipPostIds.any { it.equals(norm, ignoreCase = true) } ||
            postPayments.any { it.status.isActive }
        ) {
            return inProgressMessage
        }
        return null
    }

    /**
     * Returns true when a single tap on a post's tip button can start the 3-second one-tap undo
     * countdown directly. Falls back to opening the sheet on first tip ever, high network fee,
     * insufficient balance, storage-mass minimum issue, >10% folded change, or an active/uncertain prior tip.
     */
    fun canAutoSendOneTap(
        defaultAmountSompi: Long,
        evaluation: TipEvaluation,
        highNetworkFee: Boolean,
        latestPostPayment: PaymentRecord? = null,
        hasAnyBlockingPostPayment: Boolean = priorPaymentBlocksAutoSend(latestPostPayment)
    ): Boolean = defaultAmountSompi > 0L &&
        !highNetworkFee &&
        evaluation.canSend &&
        evaluation.foldedChangeNotice == null &&
        !hasAnyBlockingPostPayment

    /**
     * Derives a post's [TipState] strictly from own-post check, active undo/in-flight sets, and ALL
     * local ledger records for [postId] so an older active/uncertain tip is never masked by a newer
     * retryable failure.
     */
    fun tipStateForPost(
        isOwn: Boolean,
        postId: String,
        pendingUndoPostIds: Set<String>,
        payments: List<PaymentRecord>,
        inFlightTipPostIds: Set<String> = emptySet()
    ): TipState {
        if (isOwn) return TipState.Own
        val norm = postId.trim().lowercase()
        if (pendingUndoPostIds.any { it.equals(norm, ignoreCase = true) } ||
            inFlightTipPostIds.any { it.equals(norm, ignoreCase = true) }
        ) {
            return TipState.Pending
        }
        val postPayments = paymentsForPost(postId, payments)
        if (postPayments.isEmpty()) return TipState.Ready

        // Any active, confirmed, or uncertain record takes precedence over a newer retryable Failed/Expired.
        val offline = postPayments.filter { it.status == PaymentStatus.SIGNED_OFFLINE }.maxByOrNull { it.createdAtMs }
        if (offline != null) {
            return if (offline.handedOffAtMs != null) TipState.Handed else TipState.Queued
        }
        val hasSentOrUncertain = postPayments.any { rec ->
            when (rec.status) {
                PaymentStatus.SENT,
                PaymentStatus.OUTCOME_UNKNOWN,
                PaymentStatus.NOT_CONFIRMED,
                PaymentStatus.ACCEPTED,
                PaymentStatus.CONFIRMED -> true
                PaymentStatus.FAILED,
                PaymentStatus.EXPIRED -> !KaspaPaymentLifecycle.canMakeNewPayment(rec)
                PaymentStatus.SIGNED_OFFLINE -> false
            }
        }
        if (hasSentOrUncertain) return TipState.Sent
        return TipState.Failed
    }

    /** Amount text for the post's tip note ("1", "5", etc.). */
    fun tipAmountLabelForPost(
        postId: String,
        payments: List<PaymentRecord>,
        defaultAmountSompi: Long
    ): String {
        val latest = latestPaymentForPost(postId, payments)
        val sompi = latest?.amountSompi ?: if (defaultAmountSompi > 0L) defaultAmountSompi else 100_000_000L
        return KaspaUnit.plain(sompi)
    }

    internal fun paymentsForPost(postId: String, payments: List<PaymentRecord>): List<PaymentRecord> =
        payments.filter { it.tipPostId.equals(postId, ignoreCase = true) }

    internal fun latestPaymentForPost(postId: String, payments: List<PaymentRecord>): PaymentRecord? =
        paymentsForPost(postId, payments).maxByOrNull { it.createdAtMs }
}
