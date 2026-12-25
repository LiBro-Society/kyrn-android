package app.kyrn.feed

import app.kyrn.base.BaseConstants
import app.kyrn.base.BaseTipReceipt
import app.kyrn.base.BaseTipReceiptPayload
import app.kyrn.base.BaseTipReceiptVerifier
import app.kyrn.base.BaseTipVerificationResult
import app.kyrn.base.Eip55
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

internal class BaseTipIntakeDeps(
    val activeAccount: () -> String?,
    val verify: suspend (
        ev: NostrEvent,
        onClaimed: (BaseTipVerificationResult.Verified) -> Unit
    ) -> BaseTipVerificationResult,
    val record: (
        ev: NostrEvent,
        verified: BaseTipVerificationResult.Verified,
        recordAsAlert: Boolean,
        account: String
    ) -> Unit,
    val onPendingTip: ((ev: NostrEvent, payload: BaseTipReceiptPayload, account: String) -> Unit)? = null,
    val isWiping: () -> Boolean = { false },
    val ownBaseAddress: () -> String? = { null },
    val nowSec: () -> Long = { System.currentTimeMillis() / 1000L }
)

internal class BaseTipIntake(
    private val scope: CoroutineScope,
    private val deps: BaseTipIntakeDeps,
    private val launchContext: CoroutineContext = EmptyCoroutineContext,
    private val retryDelaysMs: List<Long> = DEFAULT_RETRY_DELAYS_MS,
    private val maxPending: Int = MAX_PENDING
) {
    private class Pending(val account: String, var recordAsAlert: Boolean) {
        var recordedAsAlert: Boolean? = null
    }

    private val lock = Any()
    private val pending = HashMap<String, Pending>()
    private val notifiedPending = ArrayDeque<String>()
    private val notifiedPendingSet = HashSet<String>()

    fun submit(ev: NostrEvent, recordAsAlert: Boolean): Boolean {
        if (deps.isWiping()) return false
        if (ev.kind != NostrKind.BASE_TIP_RECEIPT) return false
        val id = ev.id.trim().lowercase()
        if (!HEX64.matches(id)) return false
        val account = deps.activeAccount()?.trim()?.lowercase() ?: return false
        val entry = synchronized(lock) {
            val existing = pending[id]
            if (existing != null && existing.account == account) {
                if (recordAsAlert) existing.recordAsAlert = true
                return true
            }
            if (existing == null && pending.size >= maxPending) return false
            Pending(account, recordAsAlert).also { pending[id] = it }
        }
        val pendingCallback = deps.onPendingTip
        if (recordAsAlert && pendingCallback != null && !deps.isWiping()) {
            val sender = ev.pubkey.trim().lowercase()
            val payload = BaseTipReceipt.parse(ev)
            val ownAddrBytes = deps.ownBaseAddress()?.let { Eip55.parse(it) }?.takeUnless { Eip55.isZeroAddress(it) }
            val payloadAddrBytes = payload?.let { Eip55.parse(it.baseAddress) }?.takeUnless { Eip55.isZeroAddress(it) }
            val now = deps.nowSec()
            val isRecent = ev.createdAt > 0L &&
                ev.createdAt >= now - PENDING_NOTICE_MAX_AGE_SEC &&
                ev.createdAt <= now + PENDING_NOTICE_MAX_FUTURE_SEC
            val validPending = payload != null &&
                ownAddrBytes != null &&
                payloadAddrBytes != null &&
                ownAddrBytes.contentEquals(payloadAddrBytes) &&
                isRecent &&
                HEX64.matches(sender) &&
                sender != account &&
                payload.recipientPubkey.equals(account, ignoreCase = true) &&
                BaseConstants.meetsTipFloor(payload.asset, payload.amountUnits) &&
                ev.isValidSignature() &&
                BaseTipReceipt.verifyPayerProof(
                    asset = payload.asset,
                    txId = payload.txId,
                    senderNostrPubkey = sender,
                    recipientPubkey = payload.recipientPubkey,
                    amountUnits = payload.amountUnits,
                    evmFrom = payload.evmFrom,
                    evmSig = payload.evmSig
                )
            if (validPending && !deps.isWiping() &&
                deps.activeAccount()?.trim()?.lowercase() == account &&
                markPendingNotified(account, id)
            ) {
                pendingCallback(ev, payload, account)
            }
        }
        scope.launch(launchContext) { run(ev, id, entry) }
        return true
    }

    private fun markPendingNotified(account: String, id: String): Boolean {
        val key = "$account:$id"
        synchronized(lock) {
            if (key in notifiedPendingSet) return false
            val cap = maxPending.coerceAtLeast(1)
            while (notifiedPendingSet.size >= cap && notifiedPending.isNotEmpty()) {
                val evicted = notifiedPending.removeFirst()
                notifiedPendingSet.remove(evicted)
            }
            notifiedPending.addLast(key)
            notifiedPendingSet.add(key)
            return true
        }
    }

    fun clear() {
        synchronized(lock) {
            pending.clear()
            notifiedPending.clear()
            notifiedPendingSet.clear()
        }
    }

    internal fun pendingCountForTests(): Int = synchronized(lock) { pending.size }

    private fun isCurrent(id: String, entry: Pending): Boolean =
        synchronized(lock) { pending[id] === entry } &&
            deps.activeAccount()?.trim()?.lowercase() == entry.account

    private fun finish(id: String, entry: Pending) {
        synchronized(lock) { if (pending[id] === entry) pending.remove(id) }
    }

    private suspend fun run(ev: NostrEvent, id: String, entry: Pending) {
        var retries = 0
        var alertRerunDone = false
        try {
            while (true) {
                if (!isCurrent(id, entry)) return
                val result = try {
                    deps.verify(ev) { verified ->
                        if (isCurrent(id, entry)) {
                            val alert = synchronized(lock) { entry.recordAsAlert }
                            deps.record(ev, verified, alert, entry.account)
                            synchronized(lock) { entry.recordedAsAlert = alert }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    BaseTipVerificationResult.Deferred("Check failed")
                }
                when (result) {
                    is BaseTipVerificationResult.Verified -> {
                        val needsAlert = synchronized(lock) {
                            entry.recordAsAlert && entry.recordedAsAlert == false
                        }
                        if (!needsAlert || alertRerunDone) return
                        alertRerunDone = true
                    }
                    is BaseTipVerificationResult.Rejected -> return
                    is BaseTipVerificationResult.Deferred -> {
                        if (result.reason == BaseTipReceiptVerifier.WALLET_WIPED_REASON) return
                        if (retries >= retryDelaysMs.size) return
                        delay(retryDelaysMs[retries])
                        retries++
                    }
                }
            }
        } finally {
            finish(id, entry)
        }
    }

    companion object {
        val DEFAULT_RETRY_DELAYS_MS: List<Long> = listOf(30_000L, 120_000L, 600_000L)
        const val MAX_PENDING: Int = 256
        const val PENDING_NOTICE_MAX_AGE_SEC: Long = 10L * 60L
        const val PENDING_NOTICE_MAX_FUTURE_SEC: Long = 15L * 60L
        private val HEX64 = Regex("^[0-9a-f]{64}$")
    }
}
