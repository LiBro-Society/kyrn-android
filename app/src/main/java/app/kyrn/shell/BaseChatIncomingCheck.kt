package app.kyrn.shell

import android.content.Context
import app.kyrn.base.BaseChatPaymentCheckResult
import app.kyrn.base.BaseChatPaymentProtocol
import app.kyrn.base.BaseChatPaymentTagPayload
import app.kyrn.base.BaseDatabase
import app.kyrn.base.BaseRpcClient
import app.kyrn.base.BaseWalletRuntime
import app.kyrn.feed.FeedAccount
import app.kyrn.kaspa.KaspaWalletGuard
import app.kyrn.kaspa.TipVerificationRateLimiter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class BaseIncomingCheckWrite { NOTHING, VERIFIED, REFUTED }

internal class BaseIncomingCheckDeps(
    val activeAccount: () -> String?,
    val ownBaseAddress: () -> String?,
    val isWiping: () -> Boolean,
    val verify: suspend (
        payload: BaseChatPaymentTagPayload,
        senderPubkey: String,
        ownerPubkey: String,
        ownBaseAddress: String?,
        messageId: String,
        accountStillCurrent: () -> Boolean
    ) -> BaseChatPaymentCheckResult
)

object BaseChatIncomingCheck {
    internal val RETRY_DELAYS_MS = longArrayOf(15_000L, 60_000L, 5 * 60_000L)
    private const val MAX_TRACKED = 256

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val inFlight = HashSet<String>()
    private val rateLimiter = TipVerificationRateLimiter()
    private val _rpcUnreachable = MutableStateFlow(false)
    val rpcUnreachable: StateFlow<Boolean> = _rpcUnreachable.asStateFlow()

    fun clearForAccountChange() {
        _rpcUnreachable.value = false
    }

    internal fun clearUnreachableForTests() {
        _rpcUnreachable.value = false
    }

    internal fun isRpcUnreachableReason(reason: String): Boolean =
        reason.contains("RPC unreachable", ignoreCase = true) ||
            reason.contains("Network error", ignoreCase = true)

    internal suspend fun checkOnce(
        entry: BaseChatPaymentEntry,
        ownerPubkey: String,
        deps: BaseIncomingCheckDeps
    ): BaseIncomingCheckWrite = checkOnceDetailed(entry, ownerPubkey, deps).first

    private suspend fun checkOnceDetailed(
        entry: BaseChatPaymentEntry,
        ownerPubkey: String,
        deps: BaseIncomingCheckDeps
    ): Pair<BaseIncomingCheckWrite, Boolean?> {
        val owner = ownerPubkey.trim().lowercase()
        if (owner.isEmpty() || entry.outgoing || !entry.matchesOwner(owner)) return BaseIncomingCheckWrite.NOTHING to null
        if (entry.verified || entry.refuted) return BaseIncomingCheckWrite.NOTHING to null
        val payload = entry.incomingPayload() ?: return BaseIncomingCheckWrite.NOTHING to null
        val messageId = entry.safeMessageId() ?: return BaseIncomingCheckWrite.NOTHING to null
        if (deps.isWiping() || deps.activeAccount() != owner) return BaseIncomingCheckWrite.NOTHING to null
        val capturedAddress = deps.ownBaseAddress()
        val stillCurrent = { !deps.isWiping() && deps.activeAccount() == owner }
        val result = try {
            deps.verify(payload, entry.peerPubkey, owner, capturedAddress, messageId, stillCurrent)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            return BaseIncomingCheckWrite.NOTHING to true
        }
        if (!stillCurrent() || deps.ownBaseAddress() != capturedAddress) return BaseIncomingCheckWrite.NOTHING to null
        return when (result) {
            is BaseChatPaymentCheckResult.Verified ->
                (if (result.asset == payload.asset && result.verifiedAmountUnits >= payload.amountUnits) {
                    BaseIncomingCheckWrite.VERIFIED
                } else {
                    BaseIncomingCheckWrite.REFUTED
                }) to false
            is BaseChatPaymentCheckResult.Refuted -> BaseIncomingCheckWrite.REFUTED to false
            BaseChatPaymentCheckResult.NotFound -> BaseIncomingCheckWrite.NOTHING to false
            is BaseChatPaymentCheckResult.Unresolved ->
                BaseIncomingCheckWrite.NOTHING to (if (isRpcUnreachableReason(result.reason)) true else null)
        }
    }

    fun checkDue(context: Context, ownerPubkey: String, peerPubkey: String? = null) {
        val appCtx = context.applicationContext ?: context
        val owner = ownerPubkey.trim().lowercase()
        if (owner.isEmpty()) return
        val peer = peerPubkey?.trim()?.lowercase()
        scope.launch {
            BaseChatPaymentStore.load(appCtx)
            val due = BaseChatPaymentStore.entries.value.filter {
                !it.outgoing && !it.verified && !it.refuted && it.matchesOwner(owner) &&
                    (peer != null && it.peerPubkey == peer || peer == null && !it.fromStranger)
            }
            if (due.isEmpty()) return@launch
            val deps = liveDeps(appCtx)
            for (entry in due) {
                launch { runWithRetries(appCtx, owner, entry, deps) }
            }
        }
    }

    internal suspend fun runWithRetries(
        context: Context,
        owner: String,
        entry: BaseChatPaymentEntry,
        deps: BaseIncomingCheckDeps,
        isOnline: () -> Boolean = { runCatching { KaspaWalletGuard.isDeviceOnline(context) }.getOrDefault(false) },
        retryDelaysMs: LongArray = RETRY_DELAYS_MS
    ) {
        val key = "$owner:${entry.peerPubkey}:${entry.txHash}"
        val claimed = synchronized(lock) { inFlight.size < MAX_TRACKED && inFlight.add(key) }
        if (!claimed) return
        try {
            var attempt = 0
            while (true) {
                if (!isOnline()) {
                    _rpcUnreachable.value = false
                    return
                }
                val current = BaseChatPaymentStore.entries.value.firstOrNull {
                    !it.outgoing && it.txHash == entry.txHash && it.peerPubkey == entry.peerPubkey &&
                        it.matchesOwner(owner)
                } ?: return
                if (current.verified || current.refuted) return
                if (current.incomingPayload() == null || current.safeMessageId() == null) return
                val expectedGeneration = BaseChatPaymentStore.writeGeneration()
                val (write, unreachableUpdate) = checkOnceDetailed(current, owner, deps)
                if (unreachableUpdate != null && !deps.isWiping() && deps.activeAccount() == owner) {
                    _rpcUnreachable.value = unreachableUpdate && isOnline()
                }
                if (write != BaseIncomingCheckWrite.NOTHING && (deps.isWiping() || deps.activeAccount() != owner)) return
                when (write) {
                    BaseIncomingCheckWrite.VERIFIED -> {
                        BaseChatPaymentStore.markIncomingChecked(
                            context, owner, entry.txHash, entry.peerPubkey,
                            verified = true, expectedGeneration = expectedGeneration
                        )
                        return
                    }
                    BaseIncomingCheckWrite.REFUTED -> {
                        BaseChatPaymentStore.markIncomingChecked(
                            context, owner, entry.txHash, entry.peerPubkey,
                            verified = false, expectedGeneration = expectedGeneration
                        )
                        return
                    }
                    BaseIncomingCheckWrite.NOTHING -> {
                        if (deps.isWiping() || deps.activeAccount() != owner) return
                        if (attempt >= retryDelaysMs.size) return
                        delay(retryDelaysMs[attempt])
                        attempt++
                    }
                }
            }
        } finally {
            synchronized(lock) { inFlight.remove(key) }
        }
    }

    private fun liveDeps(appCtx: Context): BaseIncomingCheckDeps = BaseIncomingCheckDeps(
        activeAccount = { FeedAccount.state.value.publicKeyHex?.trim()?.lowercase() },
        ownBaseAddress = { BaseWalletRuntime.baseAddress(appCtx) },
        isWiping = { BaseWalletRuntime.isWiping() || FeedAccount.state.value.wiping },
        verify = { payload, sender, owner, ownAddress, messageId, stillCurrent ->
            val rpc = BaseWalletRuntime.rpcForTests
                ?: BaseRpcClient(customRpcUrl = BaseWalletRuntime.customRpcUrlProvider?.invoke(appCtx))
            BaseChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = payload,
                senderNostrPubkey = sender,
                recipientPubkey = owner,
                ownBaseAddress = ownAddress,
                messageId = messageId,
                db = BaseDatabase.getInstance(appCtx),
                rpc = rpc,
                rateLimiter = rateLimiter,
                accountStillCurrent = stillCurrent
            )
        }
    )
}
