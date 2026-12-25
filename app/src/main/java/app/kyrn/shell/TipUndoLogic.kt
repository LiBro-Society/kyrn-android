package app.kyrn.shell

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.kyrn.base.BaseConstants
import app.kyrn.base.BasePaymentLabels
import app.kyrn.base.BasePaymentRecord
import app.kyrn.base.BasePaymentStatus
import app.kyrn.base.BaseSendEvaluation
import app.kyrn.base.BaseSendKind
import app.kyrn.feed.ProfileData
import app.kyrn.kaspa.KaspaPaymentLifecycle
import app.kyrn.kaspa.KaspaWalletEngine
import app.kyrn.kaspa.PaymentRecord
import app.kyrn.kaspa.PaymentStatus
import app.kyrn.kaspa.TipEvaluation
import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.ui.screens.post.TipState
import app.kyrn.ui.screens.tip.TipKind
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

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

    fun tryLaunchExclusiveSend(
        postId: String? = null,
        alreadyMarkedInFlightTip: Boolean = false,
        launchScope: CoroutineScope = scope,
        block: suspend () -> Unit
    ): Job? {
        val normPost = postId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        synchronized(lock) {
            if (activeSendCount > 0) return null
            activeSendCount++
            _isSending.value = true
            if (normPost != null && !alreadyMarkedInFlightTip) {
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

data class TipSheetRequest(
    val kind: TipKind,
    val recipientPubkey: String,
    val recipientName: String,
    val avatarUrl: String?,
    val kaspaAddress: String? = null,
    val baseAddress: String? = null,
    val eligibleAssets: Set<AssetId> = buildSet {
        if (!kaspaAddress.isNullOrBlank()) add(AssetId.KAS)
        if (!baseAddress.isNullOrBlank()) {
            add(AssetId.USDC_BASE)
            add(AssetId.ETH_BASE)
        }
    },
    val postId: String? = null,
    val initialAmountSompi: Long? = null,
    val priorPaymentWarning: String? = null,
    val onSent: ((PaymentRecord) -> Unit)? = null
)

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

data class PendingOneTapTip(
    val postId: String,
    val recipientPubkey: String,
    val recipientName: String,
    val kaspaAddress: String = "",
    val amountSompi: Long = 0L,
    val expectedFeeSompi: Long = 0L,
    val asset: AssetId = AssetId.KAS,
    val baseAddress: String? = null,
    val baseAmount: AssetAmount? = null,
    val accountPubkey: String? = null
)

enum class BaseOneTapDivertReason {
    RECIPIENT_BRIDGED,
    ADDRESS_REMOVED,
    ADDRESS_CHANGED,
    EVALUATION_BLOCKED
}

sealed class BaseOneTapCommitDecision {
    data object Proceed : BaseOneTapCommitDecision()

    data object AbortUnavailable : BaseOneTapCommitDecision()

    data class DivertToSheet(val reason: BaseOneTapDivertReason) : BaseOneTapCommitDecision()
}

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

    fun clearCommitted(postId: String) {
        synchronized(lock) { committedPostIds.remove(postId) }
    }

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

    fun undo(postId: String): Boolean {
        val job = synchronized(lock) {
            val removed = pendingJobs.remove(postId)
            _pendingPostIds.value = pendingJobs.keys.toSet()
            removed
        } ?: return false
        job.cancel()
        return true
    }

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

object TipHostLogic {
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

    fun basePaymentBlocksAutoSend(record: BasePaymentRecord?): Boolean {
        if (record == null) return false
        return record.kind == BaseSendKind.TIP && record.status.isOpen
    }

    fun postHasBlockingPayment(
        postId: String,
        payments: List<PaymentRecord>,
        inFlightTipPostIds: Set<String> = emptySet(),
        basePayments: List<BasePaymentRecord> = emptyList()
    ): Boolean {
        val norm = postId.trim().lowercase()
        if (inFlightTipPostIds.any { it.equals(norm, ignoreCase = true) }) return true
        if (paymentsForPost(postId, payments).any { priorPaymentBlocksAutoSend(it) }) return true
        return baseTipPaymentsForPost(postId, basePayments).any { basePaymentBlocksAutoSend(it) }
    }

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

    fun priorPaymentWarningForPost(
        postId: String,
        payments: List<PaymentRecord>,
        inProgressMessage: String,
        inFlightTipPostIds: Set<String> = emptySet(),
        basePayments: List<BasePaymentRecord> = emptyList()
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
            postPayments.any { it.status.isActive } ||
            baseTipPaymentsForPost(postId, basePayments).any { it.status.isOpen }
        ) {
            return inProgressMessage
        }
        return null
    }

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

    fun canAutoSendBaseOneTap(
        rememberedAsset: AssetId?,
        rememberedAmount: AssetAmount?,
        recipientAssets: Set<AssetId>,
        hasBaseEngine: Boolean,
        evaluation: BaseSendEvaluation?,
        hasBlockingPostPayment: Boolean,
        anyUndoPending: Boolean,
        isSelfBaseAddress: Boolean = false
    ): Boolean {
        if (rememberedAsset != AssetId.USDC_BASE && rememberedAsset != AssetId.ETH_BASE) return false
        if (rememberedAmount == null || rememberedAmount.asset != rememberedAsset || !rememberedAmount.isPositive) {
            return false
        }
        if (!BaseConstants.meetsTipFloor(rememberedAmount.asset, rememberedAmount.units)) return false
        if (rememberedAsset !in recipientAssets) return false
        if (!hasBaseEngine) return false
        if (isSelfBaseAddress) return false
        if (evaluation == null || !evaluation.canSend) return false
        if (hasBlockingPostPayment) return false
        if (anyUndoPending) return false
        return true
    }

    fun evaluateBaseOneTapCommit(
        scheduledAccountPubkey: String?,
        currentAccountPubkey: String?,
        isWiping: Boolean,
        hasBaseEngine: Boolean,
        scheduledBaseAddress: String?,
        latestProfile: ProfileData?,
        freshEvaluation: BaseSendEvaluation?,
        isSelfBaseAddress: Boolean = false,
        requireEvaluation: Boolean = true
    ): BaseOneTapCommitDecision {
        val expectedPub = scheduledAccountPubkey?.trim()?.lowercase().orEmpty()
        val currentPub = currentAccountPubkey?.trim()?.lowercase().orEmpty()
        if (expectedPub.isEmpty() || currentPub != expectedPub || isWiping || !hasBaseEngine) {
            return BaseOneTapCommitDecision.AbortUnavailable
        }
        val scheduledAddr = TipAssetLogic.normalizeEligibleBaseAddress(scheduledBaseAddress)
            ?: return BaseOneTapCommitDecision.AbortUnavailable
        if (latestProfile != null) {
            if (TipAssetLogic.isBridged(latestProfile)) {
                return BaseOneTapCommitDecision.DivertToSheet(BaseOneTapDivertReason.RECIPIENT_BRIDGED)
            }
            val latestBase = TipAssetLogic.eligibleBaseAddress(latestProfile)
            if (latestBase == null) {
                return BaseOneTapCommitDecision.DivertToSheet(BaseOneTapDivertReason.ADDRESS_REMOVED)
            }
            if (!latestBase.equals(scheduledAddr, ignoreCase = true)) {
                return BaseOneTapCommitDecision.DivertToSheet(BaseOneTapDivertReason.ADDRESS_CHANGED)
            }
        }
        if (isSelfBaseAddress) {
            return BaseOneTapCommitDecision.DivertToSheet(BaseOneTapDivertReason.EVALUATION_BLOCKED)
        }
        if (requireEvaluation && (freshEvaluation == null || !freshEvaluation.canSend)) {
            return BaseOneTapCommitDecision.DivertToSheet(BaseOneTapDivertReason.EVALUATION_BLOCKED)
        }
        return BaseOneTapCommitDecision.Proceed
    }

    fun isTippedMark(state: TipState): Boolean =
        state == TipState.Pending || state == TipState.Sent ||
            state == TipState.Handed || state == TipState.Queued

    private enum class ResolvedBaseTipState { PENDING, SENT, CANCELLED, NOT_TIPPED }

    private fun resolveBaseTipRow(
        record: BasePaymentRecord,
        allBasePayments: List<BasePaymentRecord>
    ): ResolvedBaseTipState {
        var current = record
        val visited = HashSet<String>()
        while (true) {
            val key = current.txHash.lowercase()
            if (!visited.add(key)) return ResolvedBaseTipState.NOT_TIPPED
            when (current.status) {
                BasePaymentStatus.SUBMITTING -> return ResolvedBaseTipState.PENDING
                BasePaymentStatus.PENDING,
                BasePaymentStatus.CONFIRMED -> return ResolvedBaseTipState.SENT
                BasePaymentStatus.DROPPED,
                BasePaymentStatus.FAILED -> return ResolvedBaseTipState.NOT_TIPPED
                BasePaymentStatus.REPLACED -> {
                    if (BasePaymentLabels.statusLabel(current, allBasePayments) == BasePaymentLabels.CANCELLED_LABEL) {
                        return ResolvedBaseTipState.CANCELLED
                    }
                    val replHash = current.replacedByTxHash ?: return ResolvedBaseTipState.NOT_TIPPED
                    val replacement = allBasePayments.firstOrNull { row ->
                        row.txHash.equals(replHash, ignoreCase = true) &&
                            row.fromAddr.equals(current.fromAddr, ignoreCase = true) &&
                            row.nonce == current.nonce
                    } ?: return ResolvedBaseTipState.NOT_TIPPED
                    if (replacement.kind == BaseSendKind.CANCEL) {
                        return ResolvedBaseTipState.CANCELLED
                    }
                    current = replacement
                }
            }
        }
    }

    fun tipStateForPost(
        isOwn: Boolean,
        postId: String,
        pendingUndoPostIds: Set<String>,
        payments: List<PaymentRecord>,
        inFlightTipPostIds: Set<String> = emptySet(),
        basePayments: List<BasePaymentRecord> = emptyList(),
        tippedByMe: Boolean = false
    ): TipState {
        if (isOwn) return TipState.Own
        val norm = postId.trim().lowercase()
        if (pendingUndoPostIds.any { it.equals(norm, ignoreCase = true) } ||
            inFlightTipPostIds.any { it.equals(norm, ignoreCase = true) }
        ) {
            return TipState.Pending
        }
        val postPayments = paymentsForPost(postId, payments)
        val basePostPayments = baseTipPaymentsForPost(postId, basePayments)
        if (postPayments.isEmpty() && basePostPayments.isEmpty()) {
            return if (tippedByMe) TipState.Sent else TipState.Ready
        }

        val offline = postPayments.filter { it.status == PaymentStatus.SIGNED_OFFLINE }.maxByOrNull { it.createdAtMs }
        if (offline != null) {
            return if (offline.handedOffAtMs != null) TipState.Handed else TipState.Queued
        }
        val hasKasSentOrUncertain = postPayments.any { rec ->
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
        val resolvedBaseStates = basePostPayments.map { resolveBaseTipRow(it, basePayments) }
        if (hasKasSentOrUncertain || resolvedBaseStates.any { it == ResolvedBaseTipState.SENT }) {
            return TipState.Sent
        }
        if (resolvedBaseStates.any { it == ResolvedBaseTipState.PENDING }) {
            return TipState.Pending
        }
        if (tippedByMe) {
            return TipState.Sent
        }
        if (postPayments.isEmpty() && resolvedBaseStates.all { it == ResolvedBaseTipState.CANCELLED }) {
            return TipState.Ready
        }
        return TipState.Failed
    }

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

    internal fun baseTipPaymentsForPost(
        postId: String,
        basePayments: List<BasePaymentRecord>
    ): List<BasePaymentRecord> {
        val norm = postId.trim()
        if (norm.isEmpty()) return emptyList()
        return basePayments.filter { rec ->
            rec.kind == BaseSendKind.TIP &&
                !rec.postId.isNullOrBlank() &&
                rec.postId.trim().equals(norm, ignoreCase = true)
        }
    }

    internal fun latestPaymentForPost(postId: String, payments: List<PaymentRecord>): PaymentRecord? =
        paymentsForPost(postId, payments).maxByOrNull { it.createdAtMs }
}
