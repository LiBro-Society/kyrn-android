package com.bitchat.android.kaspa

import android.content.Context
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaMass
import com.bitchat.android.kaspa.core.KaspaTransactionId
import com.bitchat.android.kaspa.core.KaspaTransactionSigner
import com.bitchat.android.kaspa.core.KaspaUtxoSelector
import com.bitchat.android.kaspa.core.KaspaWalletKey
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.RawInput
import com.bitchat.android.kaspa.core.RawOutputWithVersion
import com.bitchat.android.kaspa.core.RawTransaction
import com.bitchat.android.kaspa.core.ScriptPublicKey
import com.bitchat.android.kaspa.core.ScriptPublicKeyWithVersion
import com.bitchat.android.kaspa.core.SendFeeModel
import com.bitchat.android.kaspa.core.TransactionInput
import com.bitchat.android.kaspa.core.TransactionOutput
import com.bitchat.android.kaspa.core.TransactionResponse
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import com.bitchat.android.kaspa.core.UtxoMath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

sealed class SendOutcome {
    data class Sent(val record: PaymentRecord) : SendOutcome()
    data class QueuedOffline(val record: PaymentRecord) : SendOutcome()
    data class OutcomeUnknown(val record: PaymentRecord, val cause: Throwable) : SendOutcome()
    data class Failed(val message: String, val record: PaymentRecord? = null) : SendOutcome()
}

data class WalletUiSnapshot(
    val address: String? = null,
    val balanceSompi: Long = 0L,
    val spendableUtxos: List<UtxoEntry> = emptyList(),
    val feeRateSompiPerGram: Long = KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM,
    val highNetworkFee: Boolean = false,
    val payments: List<PaymentRecord> = emptyList(),
    val receivedPayments: List<ReceivedPaymentRecord> = emptyList(),
    val verifiedTipReceiptsByTxId: Map<String, VerifiedTipReceiptCache> = emptyMap(),
    val hasReceivedFunds: Boolean = false,
    val isRefreshing: Boolean = false,
    val lastSyncedAtMs: Long = 0L,
    val lastError: String? = null,
    val apiUnreachable: Boolean = false
) {
    val hasActiveOrQueuedPayments: Boolean
        get() = hasActiveOrQueuedPaymentsAt(System.currentTimeMillis())

    fun hasActiveOrQueuedPaymentsAt(nowMs: Long): Boolean =
        payments.any { KaspaWalletEngine.isRecordActiveForPolling(it, nowMs) }
}

/**
 * Thread-safe Kaspa wallet engine backed by `api.kaspa.org` REST, [KaspaDatabase], and
 * [KaspaPaymentLedger] single-source payment/hold persistence.
 */
class KaspaWalletEngine(
    private val db: KaspaDatabase,
    private val api: KaspaApi,
    private val walletProvider: () -> KaspaWalletKey.DerivedWallet?,
    private val onTipAccepted: suspend (PaymentRecord) -> Boolean = { false },
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val lookupCheckDelayMs: Long = SubmitConfirmation.LOST_ANSWER_CHECK_DELAY_MS,
    private val orphanWaitDelayMs: Long = SubmitConfirmation.PARENT_WAIT_MS,
    private val ledger: KaspaPaymentLedger = KaspaPaymentLedger(db, nowMs),
    private val onOfflinePaymentQueued: () -> Unit = {},
    private val onPaymentActivity: () -> Unit = {},
    private val isDeviceOnline: () -> Boolean = { true },
    /**
     * True only when there is confirmed to be no wallet at all (no account, not merely
     * unreadable or mid-wipe). A null [walletProvider] alone can be transient (Keystore glitch,
     * wordlist load failure), so it must never be treated as "no wallet" by itself.
     */
    private val walletConfirmedAbsent: () -> Boolean = { false },
    private val addressProvider: () -> String? = { walletProvider()?.address }
) {
    data class OfflineHandoffCandidate(
        val txId: String,
        val rawTxJson: String
    )
    private val sendMutex = Mutex()
    private val writeLock = Any()
    private val wipeGeneration = AtomicLong(0L)
    private val lastUncertainCheckAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val firstRelayNotFoundAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val _state = MutableStateFlow(WalletUiSnapshot())
    val state: StateFlow<WalletUiSnapshot> = _state.asStateFlow()

    private class WipedCancellationException : CancellationException("Wallet wiped")

    private fun isOperationCurrent(opGen: Long, address: String): Boolean {
        if (opGen != wipeGeneration.get()) return false
        val currentAddr = walletProvider()?.address ?: return false
        return currentAddr.equals(address, ignoreCase = true)
    }

    private fun ensureOperationCurrent(opGen: Long, address: String) {
        synchronized(writeLock) {
            if (!isOperationCurrent(opGen, address)) throw WipedCancellationException()
        }
    }

    private inline fun <T> withWriteGuard(opGen: Long, address: String, block: () -> T): T =
        synchronized(writeLock) {
            if (!isOperationCurrent(opGen, address)) throw WipedCancellationException()
            block()
        }

    suspend fun loadSnapshotFromDisk() {
        sendMutex.withLock {
            synchronized(writeLock) { loadSnapshotFromDiskLocked() }
        }
    }

    internal fun loadInitialSnapshotSynchronously() {
        synchronized(writeLock) { loadSnapshotFromDiskLocked() }
    }

    /**
     * Populates the initial snapshot synchronously only when the engine has not loaded an address yet
     * and [sendMutex] is free, avoiding races with in-flight refreshes or sends.
     */
    internal fun tryLoadInitialSnapshotIfUnloaded() {
        if (_state.value.address != null) return
        if (!sendMutex.tryLock()) return
        try {
            synchronized(writeLock) {
                if (_state.value.address == null) {
                    loadSnapshotFromDiskLocked()
                }
            }
        } finally {
            sendMutex.unlock()
        }
    }

    private fun loadSnapshotFromDiskLocked(resetSyncMeta: Boolean = false) {
        val wallet = walletProvider()
        val addr = wallet?.address
        val payments = addr?.let { db.getPaymentsForAddress(it) }.orEmpty()
        val (received, verifiedTips) = addr?.let { loadHistoryDisplayDataLocked(it) } ?: (emptyList<ReceivedPaymentRecord>() to emptyMap())
        val cache = addr?.let { db.getWalletState(it) }
        val cachedUtxos = if (addr != null) db.getCachedUtxos(addr) else emptyList()
        val spendable = if (addr != null) {
            spendableLocked(addr, cachedUtxos, nowMs())
        } else {
            emptyList()
        }
        val hasActivePayments = payments.any { it.status.isActive }
        val balance = if (addr != null && (spendable.isNotEmpty() || cachedUtxos.isNotEmpty() || hasActivePayments)) {
            UtxoMath.checkedTotal(spendable.map { it.utxoEntry.amount }) ?: 0L
        } else {
            cache?.cachedBalanceSompi ?: 0L
        }
        val addressChanged = _state.value.address != null && !_state.value.address.equals(addr, ignoreCase = true)
        val clearTransient = resetSyncMeta || addressChanged || addr == null
        _state.value = WalletUiSnapshot(
            address = addr,
            balanceSompi = balance,
            spendableUtxos = spendable,
            feeRateSompiPerGram = cache?.cachedFeeRate ?: KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM,
            highNetworkFee = if (clearTransient) false else _state.value.highNetworkFee,
            payments = payments,
            receivedPayments = received,
            verifiedTipReceiptsByTxId = verifiedTips,
            hasReceivedFunds = cache?.hasReceivedFunds ?: false,
            isRefreshing = if (clearTransient) false else _state.value.isRefreshing,
            lastSyncedAtMs = if (clearTransient) 0L else _state.value.lastSyncedAtMs,
            lastError = if (clearTransient) null else _state.value.lastError,
            apiUnreachable = if (clearTransient || !isDeviceOnline()) false else _state.value.apiUnreachable
        )
    }

    private fun setApiUnreachableLocked(value: Boolean) {
        val effective = value && isDeviceOnline()
        if (_state.value.apiUnreachable != effective) {
            _state.value = _state.value.copy(apiUnreachable = effective)
        }
    }

    internal fun reportReachabilityError() {
        synchronized(writeLock) {
            if (walletProvider() != null) {
                setApiUnreachableLocked(true)
            }
        }
    }

    private data class CovenantBackoffState(
        val attempts: Int,
        val nextCheckAtMs: Long
    )

    private val covenantLookupBackoffByTxId = java.util.concurrent.ConcurrentHashMap<String, CovenantBackoffState>()

    private data class PollBackoffState(
        val status: PaymentStatus,
        val attempts: Int,
        val nextPollAtMs: Long
    )

    private val pollBackoffByTxId = java.util.concurrent.ConcurrentHashMap<String, PollBackoffState>()

    fun nextBackgroundPollDelayMsOrNull(now: Long = nowMs()): Long? {
        val active = _state.value.payments.filter { isRecordActiveForPolling(it, now) }
        if (active.isEmpty()) return null
        var minDelay = MAX_POLL_BACKOFF_MS
        for (rec in active) {
            if (rec.status == PaymentStatus.SIGNED_OFFLINE) {
                minDelay = minOf(minDelay, MIN_POLL_BACKOFF_MS)
                continue
            }
            val state = pollBackoffByTxId[rec.txId.lowercase()]
            val remaining = if (state == null || state.status != rec.status) {
                MIN_POLL_BACKOFF_MS
            } else {
                (state.nextPollAtMs - now).coerceAtLeast(MIN_POLL_BACKOFF_MS)
            }
            if (remaining < minDelay) minDelay = remaining
        }
        return minDelay.coerceIn(MIN_POLL_BACKOFF_MS, MAX_POLL_BACKOFF_MS)
    }

    fun nextBackgroundPollDelayMs(now: Long = nowMs()): Long =
        nextBackgroundPollDelayMsOrNull(now) ?: MIN_POLL_BACKOFF_MS

    suspend fun refresh(
        forceFeeFetch: Boolean = true,
        syncHistory: Boolean = false,
        respectPollBackoff: Boolean = false
    ): Result<WalletUiSnapshot> {
        var shouldWakePoll = false
        val result: Result<WalletUiSnapshot> = sendMutex.withLock {
            val wallet = walletProvider() ?: return@withLock Result.failure(IllegalStateException("Wallet unavailable"))
            val addr = wallet.address
            val opGen = wipeGeneration.get()
            val hadActiveBefore = _state.value.hasActiveOrQueuedPaymentsAt(nowMs())
            var sawReachabilityError = false
            return@withLock try {
            withWriteGuard(opGen, addr) {
                val addressChanged = _state.value.address != null && !_state.value.address.equals(addr, ignoreCase = true)
                _state.value = _state.value.copy(
                    address = addr,
                    isRefreshing = true,
                    lastError = null,
                    apiUnreachable = if (addressChanged || !isDeviceOnline()) false else _state.value.apiUnreachable
                )
            }
            val recordReachabilityError = {
                if (isDeviceOnline()) {
                    sawReachabilityError = true
                    withWriteGuard(opGen, addr) { setApiUnreachableLocked(true) }
                } else {
                    withWriteGuard(opGen, addr) { setApiUnreachableLocked(false) }
                }
            }
            val fetchedRaw = api.getUtxos(addr)
            ensureOperationCurrent(opGen, addr)
            verifyUtxosCovenantStatusLocked(addr, fetchedRaw, opGen, onReachabilityError = recordReachabilityError)
            val now = nowMs()
            withWriteGuard(opGen, addr) {
                val verifiedPlain = filterVerifiedPlainUtxosLocked(addr, fetchedRaw)
                db.replaceCachedUtxos(addr, verifiedPlain, now)
            }

            var highNetworkFee = _state.value.highNetworkFee
            val feeRate = if (forceFeeFetch) {
                try {
                    val est = api.getFeeEstimate().normalBuckets.firstOrNull()?.feerate
                    highNetworkFee = isHighNetworkFeeRate(est)
                    quotedFeeRate(est, allowAboveCap = highNetworkFee)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    ensureOperationCurrent(opGen, addr)
                    if (isApiReachabilityError(e)) recordReachabilityError()
                    _state.value.feeRateSompiPerGram
                }
            } else {
                _state.value.feeRateSompiPerGram
            }
            ensureOperationCurrent(opGen, addr)

            val passHistoryCache = PassAddressHistoryCache {
                val fetched = try {
                    api.getTransactions(addr, HISTORY_FETCH_LIMIT)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    ensureOperationCurrent(opGen, addr)
                    if (isApiReachabilityError(e)) recordReachabilityError()
                    null
                }
                ensureOperationCurrent(opGen, addr)
                fetched
            }

            // Flush offline queue & check pending / unknown-outcome payments before computing spendable view
            flushOfflineQueueLocked(
                addr,
                opGen,
                onReachabilityError = recordReachabilityError,
                historyCache = passHistoryCache
            )
            pollActivePaymentsLocked(
                addr,
                fetchedRaw,
                opGen,
                respectPollBackoff = respectPollBackoff,
                onReachabilityError = recordReachabilityError,
                historyCache = passHistoryCache
            )

            val hasCoinbaseCandidates = withWriteGuard(opGen, addr) {
                spendableLocked(addr, fetchedRaw, nowMs(), includeUnverifiedCoinbase = true)
                    .any { it.utxoEntry.isCoinbase }
            }
            val daaScore = if (hasCoinbaseCandidates) {
                try {
                    api.getVirtualDaaScore()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    ensureOperationCurrent(opGen, addr)
                    if (isApiReachabilityError(e)) recordReachabilityError()
                    null
                }.also { ensureOperationCurrent(opGen, addr) }
            } else {
                null
            }
            val mature = withWriteGuard(opGen, addr) { spendableLocked(addr, fetchedRaw, nowMs(), daaScore) }
            val balance = UtxoMath.checkedTotal(mature.map { it.utxoEntry.amount }) ?: 0L

            val existingState = withWriteGuard(opGen, addr) { db.getWalletState(addr) }
            val historyFetchedBeforeCount = passHistoryCache.hasFetchedPage
            val txCount = try {
                api.getTransactionsCount(addr).total
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                ensureOperationCurrent(opGen, addr)
                if (isApiReachabilityError(e)) recordReachabilityError()
                null
            }
            ensureOperationCurrent(opGen, addr)
            val txHistorySeen = fetchedRaw.isNotEmpty() || balance > 0L || (txCount ?: 0) > 0
            var storedTxCount = existingState?.lastTransactionsCount

            if (syncHistory || (txCount != null && txCount != existingState?.lastTransactionsCount)) {
                if (!syncHistory && txCount == 0) {
                    storedTxCount = 0
                } else {
                    val fetchedHistory = passHistoryCache.getOrFetch(retryIfFailed = txCount != null)
                    ensureOperationCurrent(opGen, addr)
                    if (fetchedHistory != null) {
                        val knownSentTxIds = withWriteGuard(opGen, addr) {
                            db.getPaymentsForAddress(addr, limit = 500)
                                .map { it.txId.lowercase() }
                                .toSet()
                        }
                        val ownScriptHex = runCatching { KaspaAddress.getScriptPublicKey(addr) }.getOrNull()
                        val historyResult = filterReceivedTransactionsWithStatus(
                            address = addr,
                            txs = fetchedHistory,
                            knownSentTxIds = knownSentTxIds,
                            ownScriptHex = ownScriptHex,
                            fallbackTimeMs = now
                        )
                        withWriteGuard(opGen, addr) {
                            db.upsertReceivedPayments(addr, historyResult.records)
                        }
                        if (txCount != null && !historyResult.skippedIncomplete && !historyFetchedBeforeCount) {
                            storedTxCount = txCount
                        }
                    }
                }
            }

            withWriteGuard(opGen, addr) {
                db.updateWalletState(
                    address = addr,
                    balanceSompi = balance,
                    feeRate = minOf(feeRate, KaspaMass.MAX_NORMAL_FEE_RATE_SOMPI_PER_GRAM),
                    hasReceivedFunds = txHistorySeen,
                    nowMs = now,
                    lastTransactionsCount = storedTxCount
                )

                val updatedCache = db.getWalletState(addr)
                val (received, verifiedTips) = loadHistoryDisplayDataLocked(addr)
                val snap = WalletUiSnapshot(
                    address = addr,
                    balanceSompi = balance,
                    spendableUtxos = mature,
                    feeRateSompiPerGram = feeRate,
                    highNetworkFee = highNetworkFee,
                    payments = db.getPaymentsForAddress(addr),
                    receivedPayments = received,
                    verifiedTipReceiptsByTxId = verifiedTips,
                    hasReceivedFunds = updatedCache?.hasReceivedFunds ?: txHistorySeen,
                    isRefreshing = false,
                    lastSyncedAtMs = now,
                    lastError = null,
                    apiUnreachable = sawReachabilityError && isDeviceOnline()
                )
                _state.value = snap
                if (!hadActiveBefore && snap.hasActiveOrQueuedPaymentsAt(nowMs())) {
                    shouldWakePoll = true
                }
            }
            Result.success(_state.value)
        } catch (_: WipedCancellationException) {
            Result.success(_state.value)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            synchronized(writeLock) {
                if (isOperationCurrent(opGen, addr)) {
                    val errNow = nowMs()
                    val spendable = spendableLocked(addr, db.getCachedUtxos(addr), errNow)
                    val balance = UtxoMath.checkedTotal(spendable.map { it.utxoEntry.amount }) ?: _state.value.balanceSompi
                    val (received, verifiedTips) = loadHistoryDisplayDataLocked(addr)
                    val snap = _state.value.copy(
                        address = addr,
                        balanceSompi = balance,
                        spendableUtxos = spendable,
                        payments = db.getPaymentsForAddress(addr),
                        receivedPayments = received,
                        verifiedTipReceiptsByTxId = verifiedTips,
                        isRefreshing = false,
                        lastError = e.message ?: "Unable to reach Kaspa network",
                        apiUnreachable = (sawReachabilityError || isApiReachabilityError(e)) && isDeviceOnline()
                    )
                    _state.value = snap
                    if (!hadActiveBefore && snap.hasActiveOrQueuedPaymentsAt(errNow)) {
                        shouldWakePoll = true
                    }
                }
            }
            Result.failure(e)
        }
        }
        if (shouldWakePoll) {
            onPaymentActivity()
        }
        return result
    }

    suspend fun sendPayment(
        toAddress: String,
        amountSompi: Long,
        recipientName: String? = null,
        tipPostId: String? = null,
        tipRecipientPubkey: String? = null,
        expectedFeeSompi: Long? = null,
        feeRateOverride: Long? = null,
        allowOfflineQueue: Boolean = true,
        allowHighFeeRate: Boolean = false
    ): SendOutcome {
        val outcome = sendMutex.withLock {
        val wallet = walletProvider() ?: return@withLock SendOutcome.Failed("Wallet not initialized")
        val fromAddress = wallet.address
        val opGen = wipeGeneration.get()
        val cleanTo = toAddress.trim().lowercase()

        KaspaAddress.otherNetworkReason(cleanTo)?.let { return@withLock SendOutcome.Failed(it) }
        if (!KaspaAddress.isValid(cleanTo)) {
            return@withLock SendOutcome.Failed("Invalid Kaspa mainnet address")
        }
        if (amountSompi <= 0L) {
            return@withLock SendOutcome.Failed("Amount must be greater than zero")
        }
        val recipientScriptHex = KaspaAddress.getScriptPublicKey(cleanTo)
        val cleanFrom = fromAddress.trim().lowercase()
        val changeScriptHex = if (KaspaAddress.isValid(cleanFrom)) {
            runCatching { KaspaAddress.getScriptPublicKey(cleanFrom) }.getOrNull()
        } else null
        if (changeScriptHex == null) {
            return@withLock SendOutcome.Failed("Invalid wallet address")
        }

        var postAttempted = false
        var inFlightRecord: PaymentRecord? = null
        return@withLock try {
            // Step 1: obtain spendable UTXOs + fee rate (online first, cached fallback if offline)
            var offlineMode = false
            var skippedCovenantVerify = false
            var sendSawReachabilityError = false
            val recordSendReachabilityError = {
                if (isDeviceOnline()) {
                    sendSawReachabilityError = true
                    withWriteGuard(opGen, fromAddress) { setApiUnreachableLocked(true) }
                } else {
                    withWriteGuard(opGen, fromAddress) { setApiUnreachableLocked(false) }
                }
            }
            val fetchedRaw = try {
                val fresh = api.getUtxos(fromAddress)
                ensureOperationCurrent(opGen, fromAddress)
                val verifiedBefore = withWriteGuard(opGen, fromAddress) {
                    spendableLocked(fromAddress, fresh, nowMs())
                }
                val preFeeRate = (feeRateOverride ?: withWriteGuard(opGen, fromAddress) {
                    db.getWalletState(fromAddress)?.cachedFeeRate ?: KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM
                }).coerceAtLeast(KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM)
                if (canSelectWithVerifiedCoins(
                        verifiedUtxos = verifiedBefore,
                        amountSompi = amountSompi,
                        feeRate = preFeeRate,
                        recipientScriptLen = recipientScriptHex.length / 2,
                        changeScriptLen = changeScriptHex.length / 2
                    )
                ) {
                    skippedCovenantVerify = true
                } else {
                    verifyUtxosCovenantStatusLocked(
                        fromAddress,
                        fresh,
                        opGen,
                        onReachabilityError = recordSendReachabilityError
                    )
                }
                withWriteGuard(opGen, fromAddress) {
                    val verifiedPlain = filterVerifiedPlainUtxosLocked(fromAddress, fresh)
                    db.replaceCachedUtxos(fromAddress, verifiedPlain, nowMs())
                }
                fresh
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureOperationCurrent(opGen, fromAddress)
                if (isApiReachabilityError(e)) {
                    recordSendReachabilityError()
                }
                if (!allowOfflineQueue) {
                    return@withLock SendOutcome.Failed(e.message ?: "Network unavailable")
                }
                offlineMode = true
                withWriteGuard(opGen, fromAddress) { db.getCachedUtxos(fromAddress) }
            }

            val candidates = withWriteGuard(opGen, fromAddress) {
                spendableLocked(fromAddress, fetchedRaw, nowMs(), includeUnverifiedCoinbase = true)
            }
            val daaScore = if (!offlineMode && candidates.any { it.utxoEntry.isCoinbase }) {
                try {
                    api.getVirtualDaaScore()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    ensureOperationCurrent(opGen, fromAddress)
                    if (isApiReachabilityError(e)) recordSendReachabilityError()
                    null
                }.also { ensureOperationCurrent(opGen, fromAddress) }
            } else {
                null
            }
            var utxos = withWriteGuard(opGen, fromAddress) {
                val resolved = spendableLocked(fromAddress, fetchedRaw, nowMs(), daaScore)
                if (!offlineMode) {
                    _state.value = _state.value.copy(
                        address = fromAddress,
                        spendableUtxos = resolved,
                        balanceSompi = UtxoMath.checkedTotal(resolved.map { it.utxoEntry.amount }) ?: 0L,
                        payments = db.getPaymentsForAddress(fromAddress),
                        apiUnreachable = sendSawReachabilityError && isDeviceOnline()
                    )
                }
                resolved
            }
            if (utxos.isEmpty()) {
                val msg = if (candidates.any { it.utxoEntry.isCoinbase }) {
                    "Mining rewards are still maturing — try again in a moment."
                } else if (offlineMode) {
                    "No spendable coins cached offline"
                } else {
                    "Not enough KAS in wallet"
                }
                return@withLock SendOutcome.Failed(msg)
            }

            val feeRate = feeRateOverride?.coerceAtLeast(KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM)
                ?: if (offlineMode) {
                    withWriteGuard(opGen, fromAddress) {
                        db.getWalletState(fromAddress)?.cachedFeeRate ?: KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM
                    }
                } else {
                    val rawEst = try {
                        api.getFeeEstimate().normalBuckets.firstOrNull()?.feerate
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        ensureOperationCurrent(opGen, fromAddress)
                        if (isApiReachabilityError(e)) recordSendReachabilityError()
                        null
                    }
                    ensureOperationCurrent(opGen, fromAddress)
                    if (rawEst != null) {
                        val freshHigh = isHighNetworkFeeRate(rawEst)
                        val freshRate = quotedFeeRate(rawEst, allowAboveCap = freshHigh)
                        withWriteGuard(opGen, fromAddress) {
                            if (_state.value.feeRateSompiPerGram != freshRate || _state.value.highNetworkFee != freshHigh) {
                                _state.value = _state.value.copy(
                                    feeRateSompiPerGram = freshRate,
                                    highNetworkFee = freshHigh
                                )
                            }
                        }
                        if (freshHigh && !allowHighFeeRate) {
                            return@withLock SendOutcome.Failed(HIGH_NETWORK_FEE_MESSAGE)
                        }
                    }
                    val est = rawEst?.let { quotedFeeRate(it, allowAboveCap = allowHighFeeRate) }
                    est ?: withWriteGuard(opGen, fromAddress) {
                        db.getWalletState(fromAddress)?.cachedFeeRate ?: KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM
                    }
                }

            if (!offlineMode && skippedCovenantVerify && !canSelectWithVerifiedCoins(
                    verifiedUtxos = utxos,
                    amountSompi = amountSompi,
                    feeRate = feeRate,
                    recipientScriptLen = recipientScriptHex.length / 2,
                    changeScriptLen = changeScriptHex.length / 2
                )
            ) {
                verifyUtxosCovenantStatusLocked(
                    fromAddress,
                    fetchedRaw,
                    opGen,
                    onReachabilityError = recordSendReachabilityError
                )
                val refreshedCandidates = withWriteGuard(opGen, fromAddress) {
                    val verifiedPlain = filterVerifiedPlainUtxosLocked(fromAddress, fetchedRaw)
                    db.replaceCachedUtxos(fromAddress, verifiedPlain, nowMs())
                    spendableLocked(fromAddress, fetchedRaw, nowMs(), includeUnverifiedCoinbase = true)
                }
                val fallbackDaa = if (daaScore != null) {
                    daaScore
                } else if (refreshedCandidates.any { it.utxoEntry.isCoinbase }) {
                    try {
                        api.getVirtualDaaScore()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        ensureOperationCurrent(opGen, fromAddress)
                        if (isApiReachabilityError(e)) recordSendReachabilityError()
                        null
                    }.also { ensureOperationCurrent(opGen, fromAddress) }
                } else null
                utxos = withWriteGuard(opGen, fromAddress) {
                    val resolved = spendableLocked(fromAddress, fetchedRaw, nowMs(), fallbackDaa)
                    _state.value = _state.value.copy(
                        address = fromAddress,
                        spendableUtxos = resolved,
                        balanceSompi = UtxoMath.checkedTotal(resolved.map { it.utxoEntry.amount }) ?: 0L,
                        payments = db.getPaymentsForAddress(fromAddress),
                        apiUnreachable = sendSawReachabilityError && isDeviceOnline()
                    )
                    resolved
                }
            }

            // Step 2: select UTXOs, check KIP-9 storage mass & review fee margin
            val selection = try {
                KaspaUtxoSelector.selectUtxosAndCalculateFee(
                    utxos = utxos,
                    amountSompi = amountSompi,
                    feeRateSompiPerGram = feeRate,
                    payloadBytes = null,
                    recipientScriptLen = recipientScriptHex.length / 2,
                    changeScriptLen = changeScriptHex.length / 2
                )
            } catch (e: IllegalStateException) {
                return@withLock SendOutcome.Failed(e.message ?: "Invalid UTXO data")
            }

            if (selection.totalSelected < selection.requiredAmount ||
                selection.changeAmount < 0L ||
                selection.requiredAmount < amountSompi ||
                selection.estimatedFee > UtxoMath.MAX_SOMPI
            ) {
                return@withLock SendOutcome.Failed(KaspaUtxoSelector.NOT_ENOUGH_FOR_AMOUNT_AND_FEE_MESSAGE)
            }
            if (selection.selectedUtxos.size > KaspaUtxoSelector.MAX_INPUTS_PER_TRANSACTION) {
                return@withLock SendOutcome.Failed(
                    "This payment requires more than ${KaspaUtxoSelector.MAX_INPUTS_PER_TRANSACTION} inputs."
                )
            }

            val outputs = mutableListOf(
                RawOutputWithVersion(amountSompi, ScriptPublicKeyWithVersion(recipientScriptHex, 0))
            )
            val inputAmounts = selection.selectedUtxos.map { it.utxoEntry.amount }
            val changeAmount = selection.changeAmount
            if (selection.storageMassBlocked ||
                (changeAmount > 0L && !KaspaUtxoSelector.changeIsKeptOrFoldable(inputAmounts, listOf(amountSompi), changeAmount))
            ) {
                return@withLock SendOutcome.Failed(KaspaUtxoSelector.SMALL_SEND_MASS_MESSAGE)
            }

            var changeOutputIndex = -1
            if (changeAmount > 0L && selection.changeOutputPriced &&
                KaspaMass.fitsStorageMass(inputAmounts, listOf(amountSompi, changeAmount))
            ) {
                changeOutputIndex = outputs.size
                outputs.add(RawOutputWithVersion(changeAmount, ScriptPublicKeyWithVersion(changeScriptHex, 0)))
            }

            if (!KaspaMass.fitsStorageMass(inputAmounts, outputs.map { it.amount })) {
                return@withLock SendOutcome.Failed("Smallest tip is above the KIP-9 storage mass limit for these coins.")
            }

            try {
                SendFeeCheck.check(inputAmounts, outputs.map { it.amount }, expectedFeeSompi)
            } catch (changed: SendFeeChangedException) {
                return@withLock SendOutcome.Failed(changed.message ?: "Network fee changed")
            }

            // Step 3: construct & locally Schnorr-sign RawTransaction
            val rawTx = RawTransaction(
                inputs = selection.selectedUtxos.map { RawInput(it.outpoint, signatureScript = "") },
                outputs = outputs,
                gas = 0L,
                payload = null
            )
            // Sign with a copy the engine owns and zero it afterwards, so neither a wipe zeroing
            // the provider's key nor this cleanup can affect the other.
            val signingKey = wallet.privateKey.copyOf()
            val signedTx = try {
                KaspaTransactionSigner.signTransaction(
                    rawTx = rawTx,
                    utxos = selection.selectedUtxos,
                    privateKey = signingKey
                )
            } catch (e: IllegalStateException) {
                return@withLock SendOutcome.Failed(e.message ?: "Transaction signing failed")
            } finally {
                signingKey.fill(0)
            }
            val txId = KaspaTransactionId.compute(signedTx).lowercase()
            val actualFee = inputAmounts.sum() - outputs.sumOf { it.amount }
            val inputKeys = selection.selectedUtxos.map { outpointKey(it.outpoint) }
            val changeUtxo = if (changeOutputIndex >= 0) {
                UtxoEntry(
                    address = fromAddress,
                    outpoint = Outpoint(txId, changeOutputIndex),
                    utxoEntry = UtxoData(changeAmount, ScriptPublicKey(changeScriptHex), blockDaaScore = 0L, isCoinbase = false)
                )
            } else null

            val now = nowMs()
            val baseRecord = PaymentRecord(
                id = UUID.randomUUID().toString(),
                txId = txId,
                fromAddress = fromAddress,
                toAddress = cleanTo,
                amountSompi = amountSompi,
                feeSompi = actualFee,
                status = PaymentStatus.SIGNED_OFFLINE,
                rawTxJson = db.serializeRawTx(signedTx),
                inputOutpoints = inputKeys,
                recipientName = recipientName,
                tipPostId = tipPostId,
                tipRecipientPubkey = tipRecipientPubkey,
                changeUtxo = changeUtxo,
                createdAtMs = now,
                updatedAtMs = now
            )

            if (offlineMode) {
                return@withLock queueOfflineLocked(baseRecord, opGen)
            }

            // Step 4: persist leftPhoneAtMs & broadcastAtMs before first post attempt
            val broadcastAttemptAt = nowMs()
            val preBroadcastRecord = baseRecord.copy(
                status = PaymentStatus.SIGNED_OFFLINE,
                updatedAtMs = broadcastAttemptAt,
                broadcastAtMs = broadcastAttemptAt,
                leftPhoneAtMs = broadcastAttemptAt
            )
            var hadLeftBeforeAttempt = false
            withWriteGuard(opGen, fromAddress) {
                val prior = db.getPaymentByTxId(txId)
                hadLeftBeforeAttempt = prior != null && (prior.leftPhoneAtMs != null || prior.handedOffAtMs != null)
                inFlightRecord = ledger.create(preBroadcastRecord)
                preBroadcastRecord.changeUtxo?.let { change ->
                    db.putUtxoCovenantCheck(fromAddress, outpointKey(change.outpoint), isPlainKas = true, nowMs = broadcastAttemptAt)
                }
            }

            val submitSucceeded = try {
                SubmitConfirmation.submitOrConfirmKnown(
                    txId = txId,
                    isKnown = { id -> isKnownViaRest(id) },
                    lookup = { id -> isKnownViaRest(id) },
                    isKnownAfterRejection = { id -> isKnownViaRest(id) },
                    heldAsOrphan = { false },
                    checkDelayMs = lookupCheckDelayMs
                ) {
                    SubmitConfirmation.submitWaitingForParent(
                        allowOrphan = false,
                        delayMs = orphanWaitDelayMs,
                        escalateOrphan = false
                    ) {
                        postAttempted = true
                        api.postTransaction(signedTx).transactionId
                    }
                }
                true
            } catch (e: SendOutcomeUnknownException) {
                // Keep exact inputs reserved and never rebuild with different inputs
                val unknownRecord = withWriteGuard(opGen, fromAddress) {
                    if (isApiReachabilityError(e)) setApiUnreachableLocked(true)
                    val rec = ledger.transition(txId, PaymentStatus.OUTCOME_UNKNOWN) {
                        it.copy(
                            statusDetail = e.message,
                            updatedAtMs = nowMs(),
                            broadcastAtMs = it.broadcastAtMs ?: broadcastAttemptAt,
                            leftPhoneAtMs = it.leftPhoneAtMs ?: broadcastAttemptAt
                        )
                    }
                    refreshInMemorySnapshotLocked(fromAddress)
                    rec
                }
                return@withLock SendOutcome.OutcomeUnknown(unknownRecord, e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureOperationCurrent(opGen, fromAddress)
                val neverConnected = SubmitConfirmation.neverConnected(e) && !SubmitConfirmation.isLostAnswer(e)
                if (neverConnected) {
                    postAttempted = false
                    if (allowOfflineQueue) {
                        val queued = withWriteGuard(opGen, fromAddress) {
                            setApiUnreachableLocked(true)
                            val current = db.getPaymentByTxId(txId)
                            val rec = if (!hadLeftBeforeAttempt && current != null && current.handedOffAtMs == null) {
                                ledger.clearLeftPhoneNeverConnected(txId) {
                                    it.copy(status = PaymentStatus.SIGNED_OFFLINE, statusDetail = null, updatedAtMs = nowMs())
                                }
                            } else {
                                ledger.transition(txId, PaymentStatus.SIGNED_OFFLINE) {
                                    it.copy(statusDetail = null, updatedAtMs = nowMs())
                                }
                            }
                            refreshInMemorySnapshotLocked(fromAddress)
                            rec
                        }
                        onOfflinePaymentQueued()
                        return@withLock SendOutcome.QueuedOffline(queued)
                    }
                } else if (!isClean4xxRejection(e)) {
                    val unknownError = SendOutcomeUnknownException(txId, e)
                    val unknownRecord = withWriteGuard(opGen, fromAddress) {
                        if (isApiReachabilityError(e)) setApiUnreachableLocked(true)
                        val errNow = nowMs()
                        val rec = ledger.transition(txId, PaymentStatus.OUTCOME_UNKNOWN) {
                            it.copy(
                                statusDetail = SendOutcomeUnknownException.MESSAGE,
                                updatedAtMs = errNow,
                                broadcastAtMs = it.broadcastAtMs ?: broadcastAttemptAt,
                                leftPhoneAtMs = it.leftPhoneAtMs ?: broadcastAttemptAt
                            )
                        }
                        refreshInMemorySnapshotLocked(fromAddress)
                        rec
                    }
                    return@withLock SendOutcome.OutcomeUnknown(unknownRecord, unknownError)
                }
                if (!neverConnected && SubmitConfirmation.isOrphanRejection(e)) {
                    val liveKeys = try {
                        api.getUtxos(fromAddress).map { outpointKey(it.outpoint) }.toSet()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (ex: Exception) {
                        ensureOperationCurrent(opGen, fromAddress)
                        if (isApiReachabilityError(ex)) {
                            withWriteGuard(opGen, fromAddress) { setApiUnreachableLocked(true) }
                        }
                        null
                    }
                    ensureOperationCurrent(opGen, fromAddress)
                    if (liveKeys != null) {
                        val currentRecord = inFlightRecord ?: preBroadcastRecord
                        settleNotFoundLocked(
                            currentRecord,
                            liveKeys,
                            allowRepost = false,
                            fromFirstNonOrphanReject = false,
                            rejectionError = e,
                            opGen = opGen,
                            onReachabilityError = recordSendReachabilityError
                        )
                        val settled = withWriteGuard(opGen, fromAddress) {
                            setApiUnreachableLocked(sendSawReachabilityError)
                            db.getPaymentByTxId(txId) ?: currentRecord
                        }
                        return@withLock when (settled.status) {
                            PaymentStatus.SIGNED_OFFLINE -> {
                                val queued = withWriteGuard(opGen, fromAddress) {
                                    val rec = ledger.transition(txId, PaymentStatus.SIGNED_OFFLINE) {
                                        it.copy(
                                            statusDetail = it.statusDetail ?: "Waiting for parent transaction",
                                            updatedAtMs = nowMs()
                                        )
                                    }
                                    refreshInMemorySnapshotLocked(fromAddress)
                                    rec
                                }
                                SendOutcome.QueuedOffline(queued)
                            }
                            PaymentStatus.NOT_CONFIRMED, PaymentStatus.OUTCOME_UNKNOWN -> {
                                withWriteGuard(opGen, fromAddress) { refreshInMemorySnapshotLocked(fromAddress) }
                                SendOutcome.OutcomeUnknown(settled, e)
                            }
                            PaymentStatus.SENT, PaymentStatus.ACCEPTED, PaymentStatus.CONFIRMED -> {
                                withWriteGuard(opGen, fromAddress) { refreshInMemorySnapshotLocked(fromAddress) }
                                SendOutcome.Sent(settled)
                            }
                            PaymentStatus.FAILED, PaymentStatus.EXPIRED -> {
                                withWriteGuard(opGen, fromAddress) { refreshInMemorySnapshotLocked(fromAddress) }
                                SendOutcome.Failed(settled.statusDetail ?: e.message ?: "Transaction rejected", settled)
                            }
                        }
                    }
                    val unk = withWriteGuard(opGen, fromAddress) {
                        val errNow = nowMs()
                        val rec = ledger.transition(txId, PaymentStatus.OUTCOME_UNKNOWN) {
                            it.copy(
                                statusDetail = e.message,
                                updatedAtMs = errNow
                            )
                        }
                        refreshInMemorySnapshotLocked(fromAddress)
                        rec
                    }
                    return@withLock SendOutcome.OutcomeUnknown(unk, e)
                }
                val failedRecord = withWriteGuard(opGen, fromAddress) {
                    setApiUnreachableLocked(sendSawReachabilityError || isApiReachabilityError(e))
                    val current = db.getPaymentByTxId(txId)
                    val endReason = if (!hadLeftBeforeAttempt && current != null && current.handedOffAtMs == null) {
                        ledger.clearLeftPhoneNeverConnected(txId)
                        PaymentEndReason.CLEAN_REJECT
                    } else {
                        PaymentEndReason.REJECTED_AFTER_LEAVING
                    }
                    val rec = ledger.transition(txId, PaymentStatus.FAILED, reason = endReason) {
                        it.copy(
                            statusDetail = e.message ?: "Transaction rejected",
                            rawTxJson = null,
                            updatedAtMs = nowMs()
                        )
                    }
                    refreshInMemorySnapshotLocked(fromAddress)
                    rec
                }
                return@withLock SendOutcome.Failed(failedRecord.statusDetail ?: "Transaction rejected", failedRecord)
            }

            check(submitSucceeded)
            ensureOperationCurrent(opGen, fromAddress)
            val sentFallback = (inFlightRecord ?: preBroadcastRecord).copy(
                status = PaymentStatus.SENT,
                updatedAtMs = nowMs(),
                broadcastAtMs = broadcastAttemptAt,
                leftPhoneAtMs = broadcastAttemptAt
            )
            try {
                val persistedSent = withWriteGuard(opGen, fromAddress) {
                    setApiUnreachableLocked(false)
                    ledger.transition(txId, PaymentStatus.SENT) {
                        it.copy(
                            updatedAtMs = nowMs(),
                            broadcastAtMs = it.broadcastAtMs ?: broadcastAttemptAt,
                            leftPhoneAtMs = it.leftPhoneAtMs ?: broadcastAttemptAt
                        )
                    }
                }
                // Check immediately whether node has already accepted so tips/receipts propagate fast
                val finalRecord = checkSinglePaymentAcceptanceLocked(
                    persistedSent,
                    opGen,
                    onReachabilityError = recordSendReachabilityError
                )
                withWriteGuard(opGen, fromAddress) { refreshInMemorySnapshotLocked(fromAddress) }
                SendOutcome.Sent(finalRecord)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                withWriteGuard(opGen, fromAddress) {
                    // Submit succeeded: never downgrade to FAILED or release holds.
                    val errNow = nowMs()
                    val fallbackSent = runCatching {
                        ledger.transition(txId, PaymentStatus.SENT) {
                            it.copy(
                                updatedAtMs = errNow,
                                broadcastAtMs = it.broadcastAtMs ?: broadcastAttemptAt,
                                leftPhoneAtMs = it.leftPhoneAtMs ?: broadcastAttemptAt
                            )
                        }
                    }.getOrDefault(sentFallback.copy(updatedAtMs = errNow))
                    runCatching { refreshInMemorySnapshotLocked(fromAddress) }
                    SendOutcome.Sent(fallbackSent)
                }
            }
        } catch (w: WipedCancellationException) {
            val rec = inFlightRecord
            if (postAttempted && rec != null) {
                SendOutcome.OutcomeUnknown(
                    rec.copy(
                        status = PaymentStatus.OUTCOME_UNKNOWN,
                        statusDetail = SendOutcomeUnknownException.MESSAGE,
                        updatedAtMs = nowMs()
                    ),
                    w
                )
            } else {
                SendOutcome.Failed("Wallet wiped")
            }
        }
        }
        if (outcome !is SendOutcome.Failed) {
            onPaymentActivity()
        }
        return outcome
    }

    private fun queueOfflineLocked(
        record: PaymentRecord,
        opGen: Long
    ): SendOutcome.QueuedOffline {
        val saved = withWriteGuard(opGen, record.fromAddress) {
            val created = ledger.create(record)
            created.changeUtxo?.let { change ->
                db.putUtxoCovenantCheck(record.fromAddress, outpointKey(change.outpoint), isPlainKas = true, nowMs = created.createdAtMs)
            }
            refreshInMemorySnapshotLocked(record.fromAddress)
            created
        }
        onOfflinePaymentQueued()
        return SendOutcome.QueuedOffline(saved)
    }

    private suspend fun flushOfflineQueueLocked(
        address: String,
        opGen: Long,
        onReachabilityError: () -> Unit = {},
        historyCache: PassAddressHistoryCache? = null
    ) {
        val queued = withWriteGuard(opGen, address) {
            db.getPaymentsByStatus(PaymentStatus.SIGNED_OFFLINE)
        }
        for (queuedSnapshot in queued) {
            if (!queuedSnapshot.fromAddress.equals(address, ignoreCase = true)) continue
            val rec = withWriteGuard(opGen, address) { db.getPaymentByTxId(queuedSnapshot.txId) } ?: continue
            if (rec.status != PaymentStatus.SIGNED_OFFLINE) continue
            val dependencyFailed = withWriteGuard(opGen, address) {
                val current = db.getPaymentByTxId(rec.txId) ?: rec
                if (hasOwnParentIn(current.inputOutpoints, failedOrExpiredOwnParentTxIdsLocked(address))) {
                    markDependencyFailedLocked(address, current)
                    true
                } else false
            }
            if (dependencyFailed) continue
            val rawJson = rec.rawTxJson
            val rawTx = rawJson?.let { db.deserializeRawTx(it) }
            if (rawTx == null) {
                withWriteGuard(opGen, address) {
                    val current = db.getPaymentByTxId(rec.txId) ?: rec
                    val reason = if (current.leftPhoneAtMs == null && current.handedOffAtMs == null) {
                        PaymentEndReason.CLEAN_REJECT
                    } else {
                        PaymentEndReason.REJECTED_AFTER_LEAVING
                    }
                    ledger.transition(current.txId, PaymentStatus.FAILED, reason = reason) {
                        it.copy(statusDetail = "Missing signed transaction payload", rawTxJson = null, updatedAtMs = nowMs())
                    }
                }
                continue
            }

            val knownTxLookup = try {
                val tx = api.getTransaction(rec.txId)
                when {
                    tx == null -> 0
                    matchesExpectedTxId(tx, rec.txId) -> 1
                    else -> -1
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureOperationCurrent(opGen, address)
                if (isApiReachabilityError(e)) onReachabilityError()
                if (SubmitConfirmation.neverConnected(e) && !SubmitConfirmation.isLostAnswer(e)) break
                -1
            }
            ensureOperationCurrent(opGen, address)
            if (knownTxLookup == 1) {
                firstRelayNotFoundAtMs.remove(rec.txId.lowercase())
                handleAcceptedOrKnownLocked(
                    rec,
                    broadcastAtMs = rec.broadcastAtMs ?: nowMs(),
                    opGen = opGen,
                    onReachabilityError = onReachabilityError
                )
                continue
            }
            if (knownTxLookup == 0 && rec.isRelayVerified) {
                maybeRevokeRelayOnNotFoundLocked(rec.txId, address, opGen)
            }

            val wasPreBroadcast = rec.broadcastAtMs == null
            val hadLeftBeforeAttempt = rec.leftPhoneAtMs != null || rec.handedOffAtMs != null
            val broadcastAttemptAt = nowMs()
            val workingRec = if (rec.broadcastAtMs != null && rec.leftPhoneAtMs != null) {
                rec
            } else {
                withWriteGuard(opGen, address) {
                    ledger.markLeftPhone(rec.txId, broadcastAttemptAt)
                }
            }
            var breakLoop = false
            val submitted = try {
                SubmitConfirmation.submitOrConfirmKnown(
                    txId = workingRec.txId,
                    isKnown = { id -> isKnownViaRest(id) },
                    lookup = { id -> isKnownViaRest(id) },
                    isKnownAfterRejection = { id -> isKnownViaRest(id) },
                    heldAsOrphan = { false },
                    checkDelayMs = lookupCheckDelayMs
                ) {
                    SubmitConfirmation.submitWaitingForParent(
                        allowOrphan = false,
                        delayMs = orphanWaitDelayMs,
                        escalateOrphan = false
                    ) {
                        api.postTransaction(rawTx).transactionId
                    }
                }
                true
            } catch (e: SendOutcomeUnknownException) {
                if (isApiReachabilityError(e)) onReachabilityError()
                withWriteGuard(opGen, address) {
                    ledger.transition(workingRec.txId, PaymentStatus.OUTCOME_UNKNOWN) {
                        it.copy(
                            statusDetail = e.message,
                            updatedAtMs = nowMs()
                        )
                    }
                }
                false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureOperationCurrent(opGen, address)
                if (SubmitConfirmation.neverConnected(e) && !SubmitConfirmation.isLostAnswer(e)) {
                    onReachabilityError()
                    // Still offline before reaching any node: clear temporary marker only if tx never left before this attempt.
                    withWriteGuard(opGen, address) {
                        val current = db.getPaymentByTxId(workingRec.txId) ?: workingRec
                        if (wasPreBroadcast && !hadLeftBeforeAttempt && current.handedOffAtMs == null) {
                            ledger.clearLeftPhoneNeverConnected(current.txId) {
                                it.copy(updatedAtMs = nowMs())
                            }
                        }
                    }
                    breakLoop = true
                } else if (!isClean4xxRejection(e)) {
                    if (isApiReachabilityError(e)) onReachabilityError()
                    // Non-HTTP / non-4xx exception after sending request (e.g. broken 200 body): treat as lost answer.
                    val knownViaRest = try {
                        isKnownViaRest(workingRec.txId)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (ex: Exception) {
                        ensureOperationCurrent(opGen, address)
                        if (isApiReachabilityError(ex)) onReachabilityError()
                        false
                    }
                    ensureOperationCurrent(opGen, address)
                    if (knownViaRest) {
                        handleAcceptedOrKnownLocked(
                            workingRec,
                            broadcastAtMs = workingRec.broadcastAtMs ?: broadcastAttemptAt,
                            opGen = opGen,
                            onReachabilityError = onReachabilityError
                        )
                    } else {
                        withWriteGuard(opGen, address) {
                            ledger.transition(workingRec.txId, PaymentStatus.OUTCOME_UNKNOWN) {
                                it.copy(
                                    statusDetail = SendOutcomeUnknownException.MESSAGE,
                                    updatedAtMs = nowMs()
                                )
                            }
                        }
                    }
                } else {
                    val depFailed = withWriteGuard(opGen, address) {
                        val current = db.getPaymentByTxId(workingRec.txId) ?: workingRec
                        val failedParents = failedOrExpiredOwnParentTxIdsLocked(address)
                        if (hasOwnParentIn(current.inputOutpoints, failedParents) && wasPreBroadcast) {
                            markDependencyFailedLocked(address, current)
                            true
                        } else false
                    }
                    if (!depFailed) {
                        val liveKeys = try {
                            api.getUtxos(address).map { outpointKey(it.outpoint) }.toSet()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (ex: Exception) {
                            ensureOperationCurrent(opGen, address)
                            if (isApiReachabilityError(ex)) onReachabilityError()
                            null
                        }
                        ensureOperationCurrent(opGen, address)
                        val spendsActiveOwnParent = withWriteGuard(opGen, address) {
                            val activeParents = activeOwnParentTxIdsLocked(address, liveKeys, nowMs())
                            val spends = hasOwnParentIn(workingRec.inputOutpoints, activeParents)
                            if (SubmitConfirmation.isOrphanRejection(e) && spends) {
                                // Parent tx isn't visible/indexed on this node yet; keep child signed & queued for next flush
                                // while preserving leftPhoneAtMs and broadcastAtMs (matching online sendPayment).
                                ledger.transition(workingRec.txId, PaymentStatus.SIGNED_OFFLINE) {
                                    it.copy(
                                        statusDetail = "Waiting for parent transaction",
                                        updatedAtMs = nowMs()
                                    )
                                }
                            }
                            spends
                        }
                        if (!(SubmitConfirmation.isOrphanRejection(e) && spendsActiveOwnParent)) {
                            val knownViaRest = try {
                                isKnownViaRest(workingRec.txId)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (ex: Exception) {
                                ensureOperationCurrent(opGen, address)
                                if (isApiReachabilityError(ex)) onReachabilityError()
                                false
                            }
                            ensureOperationCurrent(opGen, address)
                            if (knownViaRest) {
                                handleAcceptedOrKnownLocked(
                                    workingRec,
                                    broadcastAtMs = workingRec.broadcastAtMs ?: broadcastAttemptAt,
                                    opGen = opGen,
                                    onReachabilityError = onReachabilityError
                                )
                            } else {
                                val mayAlreadyBeBroadcast = !wasPreBroadcast ||
                                    SubmitConfirmation.isOwnDuplicateRejection(e, workingRec.txId) ||
                                    SubmitConfirmation.isOrphanRejection(e)
                                if (mayAlreadyBeBroadcast) {
                                    if (liveKeys != null) {
                                        val addressHistory = fetchAddressHistoryIfNeededLocked(
                                            workingRec,
                                            liveKeys,
                                            opGen,
                                            historyCache
                                        )
                                        settleNotFoundLocked(
                                            workingRec,
                                            liveKeys,
                                            allowRepost = false,
                                            fromFirstNonOrphanReject = false,
                                            rejectionError = e,
                                            opGen = opGen,
                                            onReachabilityError = onReachabilityError,
                                            addressHistory = addressHistory,
                                            historyCache = historyCache
                                        )
                                    }
                                } else {
                                    val missingInput = !spendsActiveOwnParent && liveKeys != null &&
                                        workingRec.inputOutpoints.any { it.trim().lowercase() !in liveKeys }
                                    if (missingInput && liveKeys != null) {
                                        val addressHistory = fetchAddressHistoryIfNeededLocked(
                                            workingRec,
                                            liveKeys,
                                            opGen,
                                            historyCache
                                        )
                                        settleNotFoundLocked(
                                            workingRec,
                                            liveKeys,
                                            allowRepost = false,
                                            fromFirstNonOrphanReject = !hadLeftBeforeAttempt,
                                            rejectionError = e,
                                            opGen = opGen,
                                            onReachabilityError = onReachabilityError,
                                            addressHistory = addressHistory,
                                            historyCache = historyCache
                                        )
                                    } else {
                                        withWriteGuard(opGen, address) {
                                            val current = db.getPaymentByTxId(workingRec.txId) ?: workingRec
                                            val endReason = if (wasPreBroadcast && !hadLeftBeforeAttempt && current.handedOffAtMs == null) {
                                                ledger.clearLeftPhoneNeverConnected(workingRec.txId)
                                                PaymentEndReason.CLEAN_REJECT
                                            } else {
                                                PaymentEndReason.REJECTED_AFTER_LEAVING
                                            }
                                            ledger.transition(workingRec.txId, PaymentStatus.FAILED, reason = endReason) {
                                                it.copy(
                                                    statusDetail = e.message ?: "Broadcast rejected",
                                                    rawTxJson = null,
                                                    updatedAtMs = nowMs()
                                                )
                                            }
                                            failDependentOfflineChildrenLocked(address)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                false
            }
            if (breakLoop) break
            if (!submitted) continue

            ensureOperationCurrent(opGen, address)
            try {
                val sent = withWriteGuard(opGen, address) {
                    ledger.transition(workingRec.txId, PaymentStatus.SENT) {
                        it.copy(
                            broadcastAtMs = it.broadcastAtMs ?: broadcastAttemptAt,
                            leftPhoneAtMs = it.leftPhoneAtMs ?: broadcastAttemptAt,
                            updatedAtMs = nowMs()
                        )
                    }
                }
                checkSinglePaymentAcceptanceLocked(sent, opGen, onReachabilityError = onReachabilityError)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                withWriteGuard(opGen, address) {
                    val errNow = nowMs()
                    runCatching {
                        ledger.transition(workingRec.txId, PaymentStatus.SENT) {
                            it.copy(
                                broadcastAtMs = it.broadcastAtMs ?: broadcastAttemptAt,
                                leftPhoneAtMs = it.leftPhoneAtMs ?: broadcastAttemptAt,
                                updatedAtMs = errNow
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun pollActivePaymentsLocked(
        address: String,
        currentChainUtxos: List<UtxoEntry>,
        opGen: Long,
        respectPollBackoff: Boolean = false,
        onReachabilityError: () -> Unit = {},
        historyCache: PassAddressHistoryCache? = null
    ) {
        val active = withWriteGuard(opGen, address) {
            db.getPaymentsByStatus(
                PaymentStatus.OUTCOME_UNKNOWN,
                PaymentStatus.SENT,
                PaymentStatus.ACCEPTED,
                PaymentStatus.NOT_CONFIRMED
            )
        }
        val liveKeys = currentChainUtxos.map { outpointKey(it.outpoint) }.toSet()
        val checkedInPoll = mutableSetOf<String>()
        val pollNow = nowMs()
        for (rec in active) {
            if (!rec.fromAddress.equals(address, ignoreCase = true)) continue
            val key = rec.txId.lowercase()
            val expiredAccepted = !isRecordActiveForPolling(rec, pollNow)
            val prevBackoff = pollBackoffByTxId[key]
            if (expiredAccepted) {
                if (respectPollBackoff) continue
                if (prevBackoff != null && prevBackoff.status == rec.status && pollNow < prevBackoff.nextPollAtMs) {
                    continue
                }
            } else if (respectPollBackoff) {
                if (prevBackoff != null && prevBackoff.status == rec.status && pollNow < prevBackoff.nextPollAtMs) continue
            }
            val prevAttempts = if (prevBackoff != null && prevBackoff.status == rec.status) prevBackoff.attempts else 0
            val tx = try {
                api.getTransaction(rec.txId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureOperationCurrent(opGen, address)
                if (isApiReachabilityError(e)) onReachabilityError()
                // Lookup errors (timeout, 429, 5xx, Tor failure) are NOT 404: back off and leave record untouched.
                val nextAttempts = prevAttempts + 1
                val nowErr = nowMs()
                val errDelay = if (expiredAccepted) MAX_POLL_BACKOFF_MS else pollBackoffMs(nextAttempts)
                pollBackoffByTxId[key] = PollBackoffState(rec.status, nextAttempts, nowErr + errDelay)
                continue
            }
            ensureOperationCurrent(opGen, address)
            if (tx != null && !matchesExpectedTxId(tx, rec.txId)) {
                // Mismatched txId is a server/proxy fault, NOT 404 and NOT acceptance: back off and leave untouched.
                val nextAttempts = prevAttempts + 1
                val nowErr = nowMs()
                val errDelay = if (expiredAccepted) MAX_POLL_BACKOFF_MS else pollBackoffMs(nextAttempts)
                pollBackoffByTxId[key] = PollBackoffState(rec.status, nextAttempts, nowErr + errDelay)
                continue
            }
            checkedInPoll += key
            val nextAttempts = prevAttempts + 1
            val checkNow = nowMs()
            val nextDelay = if (expiredAccepted) MAX_POLL_BACKOFF_MS else pollBackoffMs(nextAttempts)
            pollBackoffByTxId[key] = PollBackoffState(rec.status, nextAttempts, checkNow + nextDelay)

            if (rec.status == PaymentStatus.ACCEPTED || rec.status == PaymentStatus.CONFIRMED) {
                if (tx != null && tx.isAccepted == true && tx.acceptingBlockTime != null && rec.status == PaymentStatus.ACCEPTED) {
                    val confirmNow = nowMs()
                    val candidate = rec.copy(
                        status = PaymentStatus.CONFIRMED,
                        statusDetail = null,
                        broadcastAtMs = rec.broadcastAtMs ?: confirmNow,
                        acceptedAtMs = rec.acceptedAtMs ?: confirmNow,
                        updatedAtMs = confirmNow
                    )
                    val updated = tryPublishTipLocked(candidate, opGen)
                    withWriteGuard(opGen, address) {
                        ledger.transition(rec.txId, PaymentStatus.CONFIRMED) {
                            it.copy(
                                statusDetail = null,
                                tipPublished = it.tipPublished || updated.tipPublished,
                                broadcastAtMs = it.broadcastAtMs ?: confirmNow,
                                acceptedAtMs = it.acceptedAtMs ?: confirmNow,
                                updatedAtMs = nowMs()
                            )
                        }
                    }
                    pollBackoffByTxId.remove(key)
                } else if (tx != null && tx.isAccepted == true && rec.status == PaymentStatus.ACCEPTED &&
                    !rec.tipPublished && rec.tipRecipientPubkey != null
                ) {
                    val updated = tryPublishTipLocked(rec, opGen)
                    if (updated.tipPublished) {
                        withWriteGuard(opGen, address) {
                            ledger.transition(rec.txId, PaymentStatus.ACCEPTED) {
                                it.copy(tipPublished = true, updatedAtMs = nowMs())
                            }
                        }
                    }
                }
                continue
            }

            if (tx != null) {
                firstRelayNotFoundAtMs.remove(key)
                if (tx.isAccepted == true) {
                    val preAccept = withWriteGuard(opGen, address) {
                        markAcceptedInWriteGuardLocked(rec, PaymentStatus.ACCEPTED, nowMs())
                    }
                    publishTipIfNeededAfterAcceptLocked(preAccept, opGen)
                } else if (rec.status == PaymentStatus.OUTCOME_UNKNOWN || rec.status == PaymentStatus.NOT_CONFIRMED) {
                    withWriteGuard(opGen, address) {
                        val now = nowMs()
                        ledger.transition(rec.txId, PaymentStatus.SENT) {
                            it.copy(
                                statusDetail = null,
                                broadcastAtMs = it.broadcastAtMs ?: now,
                                leftPhoneAtMs = it.leftPhoneAtMs ?: now,
                                updatedAtMs = now
                            )
                        }
                    }
                    pollBackoffByTxId.remove(key)
                }
                continue
            }

            // Genuine HTTP 404: if this payment was only relay-verified offline, revoke and latch
            // relayRefuted once persistent 404s span RELAY_REFUTATION_NOT_FOUND_TTL_MS.
            if (rec.isRelayVerified) {
                maybeRevokeRelayOnNotFoundLocked(rec.txId, address, opGen)
            }

            // Genuine HTTP 404: enforce grace period from latest broadcast/re-post time for
            // SENT/OUTCOME_UNKNOWN; re-check NOT_CONFIRMED on every poll.
            if (rec.status != PaymentStatus.NOT_CONFIRMED) {
                val graceAnchor = maxOf(rec.updatedAtMs, rec.broadcastAtMs ?: 0L)
                val ageMs = nowMs() - graceAnchor
                if (ageMs < UNKNOWN_GRACE_PERIOD_MS) continue
            }

            val addressHistory = fetchAddressHistoryIfNeededLocked(rec, liveKeys, opGen, historyCache)
            settleNotFoundLocked(
                rec,
                liveKeys,
                opGen = opGen,
                onReachabilityError = onReachabilityError,
                addressHistory = addressHistory,
                historyCache = historyCache
            )
        }
        pollUncertainLateLandingLocked(address, opGen, checkedInPoll, onReachabilityError = onReachabilityError)
        withWriteGuard(opGen, address) { failDependentOfflineChildrenLocked(address) }
    }

    private suspend fun pollUncertainLateLandingLocked(
        address: String,
        opGen: Long,
        alreadyCheckedTxIds: Set<String>,
        onReachabilityError: () -> Unit = {}
    ) {
        val uncertain = withWriteGuard(opGen, address) {
            db.getPaymentsByStatus(PaymentStatus.EXPIRED, PaymentStatus.FAILED)
                .filter {
                    it.fromAddress.equals(address, ignoreCase = true) &&
                        (it.endReason == PaymentEndReason.UNCERTAIN ||
                            it.endReason == PaymentEndReason.REJECTED_AFTER_LEAVING)
                }
        }
        if (uncertain.isEmpty()) return
        for (rec in uncertain) {
            val now = nowMs()
            if (now - rec.updatedAtMs > UNCERTAIN_LATE_LANDING_WINDOW_MS) continue
            val key = rec.txId.lowercase()
            if (key in alreadyCheckedTxIds) {
                lastUncertainCheckAtMs.putIfAbsent(key, now)
                continue
            }
            val lastChecked = lastUncertainCheckAtMs[key]
            if (lastChecked != null && now - lastChecked < UNCERTAIN_RECHECK_INTERVAL_MS) continue
            lastUncertainCheckAtMs[key] = now
            val tx = try {
                api.getTransaction(rec.txId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureOperationCurrent(opGen, address)
                if (isApiReachabilityError(e)) onReachabilityError()
                continue
            }
            ensureOperationCurrent(opGen, address)
            if (tx != null && !matchesExpectedTxId(tx, rec.txId)) {
                continue
            }
            if (tx != null && tx.isAccepted == true) {
                val targetStatus = if (tx.acceptingBlockTime != null) PaymentStatus.CONFIRMED else PaymentStatus.ACCEPTED
                val landNow = nowMs()
                val graceExpiredCutoff = landNow - CONFIRMED_PARENT_GRACE_MS - 1L
                val transitioned = withWriteGuard(opGen, address) {
                    val landed = ledger.transition(rec.txId, targetStatus) {
                        val priorAnchor = it.broadcastAtMs ?: it.leftPhoneAtMs ?: it.createdAtMs
                        it.copy(
                            statusDetail = null,
                            rawTxJson = null,
                            broadcastAtMs = it.broadcastAtMs ?: landNow,
                            acceptedAtMs = it.acceptedAtMs ?: minOf(priorAnchor, graceExpiredCutoff),
                            updatedAtMs = landNow
                        )
                    }
                    // Expire any conflicting active repeat payment that reused an input freed while this tx was uncertain.
                    val lateInputs = rec.inputOutpoints.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
                    if (lateInputs.isNotEmpty()) {
                        var expiredAnyConflict = false
                        for (other in db.getAllPaymentsForAddress(address)) {
                            if (other.txId.equals(rec.txId, ignoreCase = true)) continue
                            if (!other.status.isActive || other.status == PaymentStatus.ACCEPTED) continue
                            if (other.inputOutpoints.any { it.trim().lowercase() in lateInputs }) {
                                ledger.transition(other.txId, PaymentStatus.EXPIRED, reason = PaymentEndReason.SPENT_ELSEWHERE) {
                                    it.copy(
                                        statusDetail = LEGACY_SPENT_ELSEWHERE_MESSAGE,
                                        rawTxJson = null,
                                        updatedAtMs = landNow
                                    )
                                }
                                expiredAnyConflict = true
                            }
                        }
                        if (expiredAnyConflict) {
                            failDependentOfflineChildrenLocked(address)
                        }
                    }
                    landed
                }
                val published = tryPublishTipLocked(transitioned, opGen)
                if (published.tipPublished && !transitioned.tipPublished) {
                    withWriteGuard(opGen, address) {
                        ledger.transition(rec.txId, targetStatus) {
                            it.copy(tipPublished = true, updatedAtMs = nowMs())
                        }
                    }
                }
            }
        }
    }

    private class PassAddressHistoryCache(
        private val fetch: suspend () -> List<TransactionResponse>?
    ) {
        private var fetched = false
        private var retriedAfterFailure = false
        private var cached: List<TransactionResponse>? = null

        val hasFetchedPage: Boolean
            get() = cached != null

        suspend fun getOrFetch(retryIfFailed: Boolean = false): List<TransactionResponse>? {
            if (!fetched) {
                cached = fetch()
                fetched = true
            } else if (retryIfFailed && cached == null && !retriedAfterFailure) {
                retriedAfterFailure = true
                cached = fetch()
            }
            return cached
        }
    }

    private sealed class HistoryInputResolution {
        data object SelfAccepted : HistoryInputResolution()
        data class SpentByOtherAccepted(val competingTxId: String) : HistoryInputResolution()
        data object Unknown : HistoryInputResolution()
    }

    private fun isSettleableStatus(status: PaymentStatus): Boolean =
        status == PaymentStatus.SIGNED_OFFLINE ||
            status == PaymentStatus.SENT ||
            status == PaymentStatus.OUTCOME_UNKNOWN ||
            status == PaymentStatus.NOT_CONFIRMED

    private fun needsAddressHistoryProofLocked(
        rec: PaymentRecord,
        liveKeys: Set<String>,
        opGen: Long
    ): Boolean = withWriteGuard(opGen, rec.fromAddress) {
        val currentRec = db.getPaymentByTxId(rec.txId) ?: return@withWriteGuard false
        if (!isSettleableStatus(currentRec.status)) return@withWriteGuard false
        val inputs = currentRec.inputOutpoints.map { it.trim().lowercase() }
        if (inputs.isEmpty()) return@withWriteGuard false
        val liveCount = inputs.count { it in liveKeys }
        if (liveCount != 0) return@withWriteGuard false
        val now = nowMs()
        val waitAnchor = currentRec.broadcastAtMs ?: currentRec.createdAtMs
        val parentWaitExpired = now - waitAnchor >= NOT_CONFIRMED_EXPIRY_MS
        val activeParentTxIds = activeOwnParentTxIdsLocked(rec.fromAddress, liveKeys, now) - currentRec.txId.lowercase()
        val pendingNotLiveCount = inputs.count { key ->
            if (key in liveKeys) return@count false
            val parentTx = key.substringBefore(':', "")
            parentTx.isNotEmpty() && parentTx in activeParentTxIds
        }
        if (pendingNotLiveCount > 0 && !parentWaitExpired) return@withWriteGuard false
        val changeKeys = findChangeOutpointKeysLocked(currentRec)
        changeKeys.none { it in liveKeys }
    }

    private suspend fun fetchAddressHistoryIfNeededLocked(
        rec: PaymentRecord,
        liveKeys: Set<String>,
        opGen: Long,
        historyCache: PassAddressHistoryCache?
    ): List<TransactionResponse>? {
        if (historyCache == null) return null
        if (!needsAddressHistoryProofLocked(rec, liveKeys, opGen)) return null
        return historyCache.getOrFetch()
    }

    @Suppress("UNCHECKED_CAST", "USELESS_CAST")
    private fun resolveInputsInAddressHistory(
        rec: PaymentRecord,
        history: List<TransactionResponse>?
    ): HistoryInputResolution {
        val txs = (history as List<TransactionResponse?>?) ?: return HistoryInputResolution.Unknown
        if (txs.isEmpty()) return HistoryInputResolution.Unknown
        val expectedTxId = rec.txId.trim().lowercase()
        if (expectedTxId.isEmpty()) return HistoryInputResolution.Unknown

        // Scan the whole page for our own accepted txId first so list order can never
        // turn our own accepted transaction into spent elsewhere.
        for (tx in txs) {
            if (tx == null || tx.isAccepted != true) continue
            if (matchesExpectedTxId(tx, expectedTxId)) {
                return HistoryInputResolution.SelfAccepted
            }
        }

        val inputSet = rec.inputOutpoints
            .asSequence()
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        if (inputSet.isEmpty()) return HistoryInputResolution.Unknown

        for (tx in txs) {
            if (tx == null || tx.isAccepted != true) continue
            val txId = (tx.transactionId as String?)?.trim()?.lowercase() ?: continue
            if (!isValidLowerHexTxId(txId) || txId == expectedTxId) continue
            val txInputs = (tx.inputsOrNull as List<TransactionInput?>?).orEmpty()
            for (inp in txInputs) {
                if (inp == null) continue
                val prevHash = (inp.previousOutpointHash as String?)?.trim()?.lowercase() ?: continue
                val prevIndex = inp.previousOutpointIndex ?: continue
                if (!isValidLowerHexTxId(prevHash) || prevIndex < 0) continue
                if ("$prevHash:$prevIndex" in inputSet) {
                    return HistoryInputResolution.SpentByOtherAccepted(txId)
                }
            }
        }
        return HistoryInputResolution.Unknown
    }

    private fun markAcceptedInWriteGuardLocked(
        rec: PaymentRecord,
        targetStatus: PaymentStatus = PaymentStatus.ACCEPTED,
        now: Long = nowMs()
    ): PaymentRecord {
        val accepted = ledger.transition(rec.txId, targetStatus) {
            it.copy(
                statusDetail = null,
                rawTxJson = null,
                broadcastAtMs = it.broadcastAtMs ?: now,
                acceptedAtMs = it.acceptedAtMs ?: now,
                updatedAtMs = now
            )
        }
        val key = rec.txId.lowercase()
        pollBackoffByTxId.remove(key)
        firstRelayNotFoundAtMs.remove(key)
        return accepted
    }

    private fun maybeRevokeRelayOnNotFoundLocked(txId: String, address: String, opGen: Long) {
        val key = txId.trim().lowercase()
        val now = nowMs()
        val firstNotFound = firstRelayNotFoundAtMs.putIfAbsent(key, now) ?: now
        if (firstRelayNotFoundAtMs.size > MAX_RELAY_NOT_FOUND_TRACKED) {
            val oldestKey = firstRelayNotFoundAtMs.entries.minByOrNull { it.value }?.key
            if (oldestKey != null && oldestKey != key) {
                firstRelayNotFoundAtMs.remove(oldestKey)
            }
        }
        if (now - firstNotFound >= RELAY_REFUTATION_NOT_FOUND_TTL_MS) {
            withWriteGuard(opGen, address) {
                ledger.revokeRelayVerification(key)
            }
            firstRelayNotFoundAtMs.remove(key)
        }
    }

    private suspend fun publishTipIfNeededAfterAcceptLocked(
        preAccept: PaymentRecord,
        opGen: Long
    ): PaymentRecord {
        val published = tryPublishTipLocked(preAccept, opGen)
        if (published.tipPublished && !preAccept.tipPublished) {
            return withWriteGuard(opGen, preAccept.fromAddress) {
                val latest = db.getPaymentByTxId(preAccept.txId) ?: return@withWriteGuard published
                if (latest.status == PaymentStatus.ACCEPTED || latest.status == PaymentStatus.CONFIRMED) {
                    ledger.transition(preAccept.txId, latest.status) {
                        it.copy(tipPublished = true, updatedAtMs = nowMs())
                    }
                } else {
                    latest
                }
            }
        }
        return preAccept
    }

    private suspend fun settleNotFoundLocked(
        rec: PaymentRecord,
        liveKeys: Set<String>,
        allowRepost: Boolean = true,
        fromFirstNonOrphanReject: Boolean = false,
        rejectionError: Exception? = null,
        opGen: Long,
        onReachabilityError: () -> Unit = {},
        addressHistory: List<TransactionResponse>? = null,
        historyCache: PassAddressHistoryCache? = null
    ) {
        val address = rec.fromAddress
        var earlyDone = false
        var acceptedRecToPublish: PaymentRecord? = null
        withWriteGuard(opGen, address) {
            val currentRec = db.getPaymentByTxId(rec.txId)
            if (currentRec == null || !isSettleableStatus(currentRec.status)) {
                earlyDone = true
                return@withWriteGuard
            }
            val inputs = currentRec.inputOutpoints.map { it.trim().lowercase() }
            val waitAnchor = currentRec.broadcastAtMs ?: currentRec.createdAtMs
            val parentWaitExpired = nowMs() - waitAnchor >= NOT_CONFIRMED_EXPIRY_MS
            val activeParentTxIds = activeOwnParentTxIdsLocked(address, liveKeys, nowMs()) - currentRec.txId.lowercase()
            val liveCount = inputs.count { it in liveKeys }
            val pendingNotLiveCount = inputs.count { key ->
                if (key in liveKeys) return@count false
                val parentTx = key.substringBefore(':', "")
                parentTx.isNotEmpty() && parentTx in activeParentTxIds
            }

            if (pendingNotLiveCount > 0 && !parentWaitExpired) {
                // At least one input comes from our own still-pending transaction whose change is not listed yet:
                // wait without expiring or re-posting until every input is live or known gone.
                earlyDone = true
                return@withWriteGuard
            }

            val skippedActiveParentByTimeout = parentWaitExpired && pendingNotLiveCount > 0
            val hasUncertainOwnParent = if (currentRec.leftPhoneAtMs != null || currentRec.handedOffAtMs != null) {
                val uncertainParentTxIds = db.getAllPaymentsForAddress(address)
                    .asSequence()
                    .filter {
                        ((it.status == PaymentStatus.EXPIRED || it.status == PaymentStatus.FAILED) &&
                            it.endReason == PaymentEndReason.UNCERTAIN) ||
                            (it.status == PaymentStatus.FAILED && it.endReason == PaymentEndReason.REJECTED_AFTER_LEAVING)
                    }
                    .map { it.txId.lowercase() }
                    .toSet()
                uncertainParentTxIds.isNotEmpty() && inputs.any { key ->
                    key !in liveKeys && key.substringBefore(':', "") in uncertainParentTxIds
                }
            } else {
                false
            }
            val settleUncertain = skippedActiveParentByTimeout || hasUncertainOwnParent
            val missingCount = inputs.size - liveCount

            if (liveCount > 0 && missingCount > 0) {
                val endReason = if (settleUncertain) PaymentEndReason.UNCERTAIN else PaymentEndReason.SPENT_ELSEWHERE
                val detail = if (settleUncertain) UNCERTAIN_EXPIRY_MESSAGE else SPENT_ELSEWHERE_MESSAGE
                ledger.transition(currentRec.txId, PaymentStatus.EXPIRED, reason = endReason) {
                    it.copy(
                        statusDetail = detail,
                        rawTxJson = null,
                        updatedAtMs = nowMs()
                    )
                }
                failDependentOfflineChildrenLocked(address)
                earlyDone = true
                return@withWriteGuard
            }

            if (inputs.isNotEmpty() && liveCount == 0) {
                val changeKeys = findChangeOutpointKeysLocked(currentRec)
                val now = nowMs()
                if (changeKeys.any { it in liveKeys }) {
                    acceptedRecToPublish = markAcceptedInWriteGuardLocked(currentRec, PaymentStatus.ACCEPTED, now)
                    earlyDone = true
                    return@withWriteGuard
                }
                var spentByOwnPayment = false
                when (val resolution = resolveInputsInAddressHistory(currentRec, addressHistory)) {
                    HistoryInputResolution.SelfAccepted -> {
                        acceptedRecToPublish = markAcceptedInWriteGuardLocked(currentRec, PaymentStatus.ACCEPTED, now)
                        earlyDone = true
                        return@withWriteGuard
                    }
                    is HistoryInputResolution.SpentByOtherAccepted -> {
                        val competingTxId = resolution.competingTxId.lowercase()
                        if (db.getPaymentByTxId(competingTxId) != null) {
                            lastUncertainCheckAtMs.remove(competingTxId)
                            spentByOwnPayment = true
                        } else {
                            ledger.transition(currentRec.txId, PaymentStatus.EXPIRED, reason = PaymentEndReason.SPENT_ELSEWHERE) {
                                it.copy(
                                    statusDetail = SPENT_ELSEWHERE_MESSAGE,
                                    rawTxJson = null,
                                    updatedAtMs = now
                                )
                            }
                            pollBackoffByTxId.remove(currentRec.txId.lowercase())
                            failDependentOfflineChildrenLocked(address)
                            earlyDone = true
                            return@withWriteGuard
                        }
                    }
                    HistoryInputResolution.Unknown -> Unit
                }
                val ageAnchor = currentRec.broadcastAtMs ?: currentRec.createdAtMs
                val neverBroadcastOffline = !settleUncertain && (
                    (fromFirstNonOrphanReject && currentRec.handedOffAtMs == null) ||
                        (currentRec.status == PaymentStatus.SIGNED_OFFLINE &&
                            currentRec.leftPhoneAtMs == null &&
                            currentRec.handedOffAtMs == null)
                    )
                if (neverBroadcastOffline || now - ageAnchor >= NOT_CONFIRMED_EXPIRY_MS) {
                    if (neverBroadcastOffline && currentRec.handedOffAtMs == null && currentRec.leftPhoneAtMs != null) {
                        ledger.clearLeftPhoneNeverConnected(currentRec.txId)
                    }
                    val reason = if (neverBroadcastOffline) PaymentEndReason.SPENT_ELSEWHERE else PaymentEndReason.UNCERTAIN
                    val spentDetail = if (spentByOwnPayment) LEGACY_SPENT_ELSEWHERE_MESSAGE else SPENT_ELSEWHERE_MESSAGE
                    ledger.transition(currentRec.txId, PaymentStatus.EXPIRED, reason = reason) {
                        it.copy(
                            statusDetail = if (neverBroadcastOffline) spentDetail else UNCERTAIN_EXPIRY_MESSAGE,
                            rawTxJson = null,
                            updatedAtMs = now
                        )
                    }
                    failDependentOfflineChildrenLocked(address)
                } else {
                    ledger.transition(currentRec.txId, PaymentStatus.NOT_CONFIRMED) {
                        it.copy(
                            statusDetail = SendOutcomeUnknownException.MESSAGE,
                            broadcastAtMs = it.broadcastAtMs ?: now,
                            leftPhoneAtMs = it.leftPhoneAtMs ?: now,
                            updatedAtMs = now
                        )
                    }
                }
                earlyDone = true
            }
        }

        val acceptedToPublish = acceptedRecToPublish
        if (acceptedToPublish != null) {
            publishTipIfNeededAfterAcceptLocked(acceptedToPublish, opGen)
            return
        }
        if (earlyDone) return

        // All inputs remain live on-chain.
        val offlineEarlyReturn = withWriteGuard(opGen, address) {
            val currentRec = db.getPaymentByTxId(rec.txId) ?: rec
            if (currentRec.status == PaymentStatus.SIGNED_OFFLINE) {
                if (!allowRepost && rejectionError != null && currentRec.broadcastAtMs != null &&
                    !SubmitConfirmation.isOrphanRejection(rejectionError) &&
                    !SubmitConfirmation.isOwnDuplicateRejection(rejectionError, currentRec.txId) &&
                    isClean4xxRejection(rejectionError)
                ) {
                    val reason = if (currentRec.leftPhoneAtMs != null || currentRec.handedOffAtMs != null) {
                        PaymentEndReason.REJECTED_AFTER_LEAVING
                    } else {
                        PaymentEndReason.CLEAN_REJECT
                    }
                    ledger.transition(currentRec.txId, PaymentStatus.FAILED, reason = reason) {
                        it.copy(
                            statusDetail = rejectionError.message ?: "Broadcast rejected",
                            rawTxJson = null,
                            updatedAtMs = nowMs()
                        )
                    }
                    failDependentOfflineChildrenLocked(address)
                    return@withWriteGuard true
                }
                if (currentRec.broadcastAtMs == null) {
                    ledger.transition(currentRec.txId, PaymentStatus.SIGNED_OFFLINE) {
                        it.copy(
                            statusDetail = "Waiting for parent transaction",
                            updatedAtMs = nowMs()
                        )
                    }
                }
                return@withWriteGuard true
            }
            false
        }
        if (offlineEarlyReturn) return

        val rawTx = rec.rawTxJson?.let { db.deserializeRawTx(it) }
        if (rawTx == null) {
            withWriteGuard(opGen, address) {
                val currentRec = db.getPaymentByTxId(rec.txId) ?: rec
                if (currentRec.status != PaymentStatus.NOT_CONFIRMED) {
                    val reason = if (currentRec.leftPhoneAtMs != null || currentRec.handedOffAtMs != null) {
                        PaymentEndReason.REJECTED_AFTER_LEAVING
                    } else {
                        PaymentEndReason.CLEAN_REJECT
                    }
                    ledger.transition(currentRec.txId, PaymentStatus.FAILED, reason = reason) {
                        it.copy(
                            statusDetail = "Not seen by the Kaspa network",
                            rawTxJson = null,
                            updatedAtMs = nowMs()
                        )
                    }
                    failDependentOfflineChildrenLocked(address)
                } else {
                    val now = nowMs()
                    val ageAnchor = currentRec.broadcastAtMs ?: currentRec.createdAtMs
                    if (now - ageAnchor >= NOT_CONFIRMED_EXPIRY_MS) {
                        ledger.transition(currentRec.txId, PaymentStatus.EXPIRED, reason = PaymentEndReason.UNCERTAIN) {
                            it.copy(
                                statusDetail = UNCERTAIN_EXPIRY_MESSAGE,
                                rawTxJson = null,
                                updatedAtMs = now
                            )
                        }
                        failDependentOfflineChildrenLocked(address)
                    }
                }
            }
            return
        }

        if (!allowRepost) return

        try {
            api.postTransaction(rawTx)
            withWriteGuard(opGen, address) { markRepostSentLocked(rec, address) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ensureOperationCurrent(opGen, address)
            when {
                SubmitConfirmation.isOwnDuplicateRejection(e, rec.txId) -> {
                    withWriteGuard(opGen, address) { markRepostSentLocked(rec, address) }
                }
                SubmitConfirmation.isOrphanRejection(e) -> {
                    if (allowRepost) {
                        val refreshedKeys = try {
                            api.getUtxos(address).map { outpointKey(it.outpoint) }.toSet()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (ex: Exception) {
                            ensureOperationCurrent(opGen, address)
                            if (isApiReachabilityError(ex)) onReachabilityError()
                            null
                        }
                        ensureOperationCurrent(opGen, address)
                        if (refreshedKeys != null) {
                            val refreshedHistory = fetchAddressHistoryIfNeededLocked(
                                rec,
                                refreshedKeys,
                                opGen,
                                historyCache
                            )
                            settleNotFoundLocked(
                                rec,
                                refreshedKeys,
                                allowRepost = false,
                                opGen = opGen,
                                onReachabilityError = onReachabilityError,
                                addressHistory = refreshedHistory,
                                historyCache = historyCache
                            )
                        }
                    }
                }
                isClean4xxRejection(e) -> {
                    withWriteGuard(opGen, address) {
                        val currentRec = db.getPaymentByTxId(rec.txId) ?: rec
                        val reason = if (currentRec.leftPhoneAtMs != null || currentRec.handedOffAtMs != null) {
                            PaymentEndReason.REJECTED_AFTER_LEAVING
                        } else {
                            PaymentEndReason.CLEAN_REJECT
                        }
                        ledger.transition(currentRec.txId, PaymentStatus.FAILED, reason = reason) {
                            it.copy(
                                statusDetail = e.message ?: "Broadcast rejected",
                                rawTxJson = null,
                                updatedAtMs = nowMs()
                            )
                        }
                        failDependentOfflineChildrenLocked(address)
                    }
                }
                else -> {
                    if (isApiReachabilityError(e)) onReachabilityError()
                    // Network error or 5xx/408/429: leave the record and its holds untouched for next poll.
                }
            }
        }
    }

    private fun markRepostSentLocked(rec: PaymentRecord, address: String) {
        val now = nowMs()
        ledger.transition(rec.txId, PaymentStatus.SENT) {
            it.copy(
                statusDetail = null,
                broadcastAtMs = it.broadcastAtMs ?: now,
                leftPhoneAtMs = it.leftPhoneAtMs ?: now,
                updatedAtMs = now
            )
        }
    }

    private fun failDependentOfflineChildrenLocked(address: String) {
        while (true) {
            val queued = db.getPaymentsByStatus(PaymentStatus.SIGNED_OFFLINE)
            if (queued.isEmpty()) return
            val failedParents = failedOrExpiredOwnParentTxIdsLocked(address)
            if (failedParents.isEmpty()) return
            var changed = false
            for (rec in queued) {
                if (!rec.fromAddress.equals(address, ignoreCase = true)) continue
                if (hasOwnParentIn(rec.inputOutpoints, failedParents)) {
                    markDependencyFailedLocked(address, rec)
                    changed = true
                }
            }
            if (!changed) return
        }
    }

    private fun markDependencyFailedLocked(address: String, rec: PaymentRecord) {
        val current = db.getPaymentByTxId(rec.txId) ?: rec
        val mayHaveLeft = current.leftPhoneAtMs != null || current.handedOffAtMs != null
        if (mayHaveLeft) {
            ledger.transition(current.txId, PaymentStatus.EXPIRED, reason = PaymentEndReason.UNCERTAIN) {
                it.copy(
                    statusDetail = UNCERTAIN_EXPIRY_MESSAGE,
                    rawTxJson = null,
                    updatedAtMs = nowMs()
                )
            }
        } else {
            ledger.transition(current.txId, PaymentStatus.FAILED, reason = PaymentEndReason.DEPENDENCY) {
                it.copy(
                    statusDetail = DEPENDENCY_FAILED_MESSAGE,
                    rawTxJson = null,
                    broadcastAtMs = null,
                    updatedAtMs = nowMs()
                )
            }
        }
    }

    private suspend fun handleAcceptedOrKnownLocked(
        rec: PaymentRecord,
        broadcastAtMs: Long,
        opGen: Long,
        onReachabilityError: () -> Unit = {}
    ) {
        val updated = withWriteGuard(opGen, rec.fromAddress) {
            val now = nowMs()
            ledger.transition(rec.txId, PaymentStatus.SENT) {
                it.copy(
                    updatedAtMs = now,
                    broadcastAtMs = it.broadcastAtMs ?: broadcastAtMs,
                    leftPhoneAtMs = it.leftPhoneAtMs ?: broadcastAtMs
                )
            }
        }
        checkSinglePaymentAcceptanceLocked(updated, opGen, onReachabilityError = onReachabilityError)
    }

    private suspend fun tryPublishTipLocked(record: PaymentRecord, opGen: Long): PaymentRecord {
        if (record.tipPublished || record.tipRecipientPubkey == null) return record
        ensureOperationCurrent(opGen, record.fromAddress)
        val published = runCatching { onTipAccepted(record) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(false)
        ensureOperationCurrent(opGen, record.fromAddress)
        return if (published) record.copy(tipPublished = true) else record
    }

    private suspend fun checkSinglePaymentAcceptanceLocked(
        rec: PaymentRecord,
        opGen: Long,
        onReachabilityError: () -> Unit = {}
    ): PaymentRecord {
        val acc = try {
            api.getTransactionAcceptance(rec.txId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            ensureOperationCurrent(opGen, rec.fromAddress)
            if (isApiReachabilityError(e)) onReachabilityError()
            null
        }
        ensureOperationCurrent(opGen, rec.fromAddress)
        val accTxId = acc?.transactionId?.trim()
        if (accTxId.isNullOrEmpty() || !accTxId.equals(rec.txId.trim(), ignoreCase = true)) return rec
        if (acc.isAccepted != true) return rec
        val preAccept = withWriteGuard(opGen, rec.fromAddress) {
            val acceptNow = nowMs()
            ledger.transition(rec.txId, PaymentStatus.ACCEPTED) {
                it.copy(
                    statusDetail = null,
                    rawTxJson = null,
                    acceptedAtMs = it.acceptedAtMs ?: acceptNow,
                    updatedAtMs = acceptNow
                )
            }
        }
        val accepted = tryPublishTipLocked(preAccept, opGen)
        if (accepted.tipPublished && !preAccept.tipPublished) {
            withWriteGuard(opGen, rec.fromAddress) {
                ledger.transition(rec.txId, PaymentStatus.ACCEPTED) {
                    it.copy(tipPublished = true, updatedAtMs = nowMs())
                }
            }
        }
        return accepted
    }

    private fun findChangeOutpointKeysLocked(rec: PaymentRecord): Set<String> {
        val txLower = rec.txId.lowercase()
        val out = linkedSetOf<String>()
        rec.changeUtxo?.let { out += outpointKey(it.outpoint) }
        val ownScriptHex = runCatching { KaspaAddress.getScriptPublicKey(rec.fromAddress) }.getOrNull()
        val rawTx = rec.rawTxJson?.let { db.deserializeRawTx(it) }
        if (ownScriptHex != null && rawTx != null) {
            rawTx.outputs.forEachIndexed { idx, output ->
                if (output.scriptPublicKey.scriptPublicKey.equals(ownScriptHex, ignoreCase = true)) {
                    out += "$txLower:$idx"
                }
            }
        }
        return out
    }

    private fun activeOwnParentTxIdsLocked(
        address: String,
        liveKeys: Set<String>? = null,
        now: Long = nowMs()
    ): Set<String> {
        val currentKeys = liveKeys ?: db.getCachedUtxos(address).map { outpointKey(it.outpoint) }.toSet()
        return db.getAllPaymentsForAddress(address)
            .asSequence()
            .filter { rec ->
                when (rec.status) {
                    PaymentStatus.SIGNED_OFFLINE,
                    PaymentStatus.SENT,
                    PaymentStatus.OUTCOME_UNKNOWN,
                    PaymentStatus.NOT_CONFIRMED -> true
                    PaymentStatus.ACCEPTED,
                    PaymentStatus.CONFIRMED -> {
                        val acceptedAt = rec.acceptedAtMs ?: rec.updatedAtMs
                        val withinGrace = now - acceptedAt <= CONFIRMED_PARENT_GRACE_MS
                        val changeKeys = findChangeOutpointKeysLocked(rec)
                        withinGrace && changeKeys.isNotEmpty() && changeKeys.none { it in currentKeys }
                    }
                    PaymentStatus.FAILED,
                    PaymentStatus.EXPIRED -> false
                }
            }
            .map { it.txId.lowercase() }
            .toSet()
    }

    private fun failedOrExpiredOwnParentTxIdsLocked(address: String): Set<String> =
        db.getPaymentsByStatus(PaymentStatus.FAILED, PaymentStatus.EXPIRED)
            .filter { it.fromAddress.equals(address, ignoreCase = true) }
            .map { it.txId.lowercase() }
            .toSet()

    private fun hasOwnParentIn(inputKeys: List<String>, parentTxIds: Set<String>): Boolean =
        inputKeys.any { key ->
            val parentTx = key.lowercase().substringBefore(':', "")
            parentTx.isNotEmpty() && parentTx in parentTxIds
        }

    private fun isClean4xxRejection(e: Throwable): Boolean =
        e is KaspaHttpException && e.code in 400..499 && e.code != 408 && e.code != 429

    @Suppress("USELESS_CAST")
    private fun matchesExpectedTxId(tx: TransactionResponse, expectedTxId: String): Boolean {
        val returned = (tx.transactionId as String?)?.trim() ?: return false
        return returned.equals(expectedTxId.trim(), ignoreCase = true)
    }

    private suspend fun isKnownViaRest(txId: String): Boolean {
        val resp = api.getTransaction(txId) ?: return false
        return matchesExpectedTxId(resp, txId)
    }

    private fun canSelectWithVerifiedCoins(
        verifiedUtxos: List<UtxoEntry>,
        amountSompi: Long,
        feeRate: Long,
        recipientScriptLen: Int,
        changeScriptLen: Int
    ): Boolean {
        if (verifiedUtxos.isEmpty()) return false
        val sel = runCatching {
            KaspaUtxoSelector.selectUtxosAndCalculateFee(
                utxos = verifiedUtxos,
                amountSompi = amountSompi,
                feeRateSompiPerGram = feeRate,
                payloadBytes = null,
                recipientScriptLen = recipientScriptLen,
                changeScriptLen = changeScriptLen
            )
        }.getOrNull() ?: return false
        if (sel.totalSelected < sel.requiredAmount ||
            sel.changeAmount < 0L ||
            sel.requiredAmount < amountSompi ||
            sel.estimatedFee > UtxoMath.MAX_SOMPI ||
            sel.selectedUtxos.size > KaspaUtxoSelector.MAX_INPUTS_PER_TRANSACTION ||
            sel.storageMassBlocked
        ) return false
        val inputAmounts = sel.selectedUtxos.map { it.utxoEntry.amount }
        if (sel.changeAmount > 0L && !KaspaUtxoSelector.changeIsKeptOrFoldable(inputAmounts, listOf(amountSompi), sel.changeAmount)) {
            return false
        }
        val outAmounts = if (sel.changeAmount > 0L && sel.changeOutputPriced &&
            KaspaMass.fitsStorageMass(inputAmounts, listOf(amountSompi, sel.changeAmount))
        ) {
            listOf(amountSompi, sel.changeAmount)
        } else {
            listOf(amountSompi)
        }
        return KaspaMass.fitsStorageMass(inputAmounts, outAmounts)
    }

    private fun recordCovenantLookupBackoff(txId: String) {
        val now = nowMs()
        val prev = covenantLookupBackoffByTxId[txId]
        val nextAttempts = (prev?.attempts ?: 0) + 1
        covenantLookupBackoffByTxId[txId] = CovenantBackoffState(
            attempts = nextAttempts,
            nextCheckAtMs = now + pollBackoffMs(nextAttempts)
        )
    }

    /**
     * Verifies via `/transactions/{txid}` outputs that unchecked UTXOs belong to plain v0 P2PK
     * outputs with no covenant attached, persisting verdicts per-tx in `utxo_covenant_checks`.
     * Runs under [sendMutex] and never holds [writeLock] across network calls.
     */
    private suspend fun verifyUtxosCovenantStatusLocked(
        address: String,
        utxos: List<UtxoEntry>,
        opGen: Long,
        onReachabilityError: () -> Unit = {}
    ) {
        if (utxos.isEmpty()) return
        val cleanAddr = address.trim().lowercase()
        if (!KaspaAddress.isValid(cleanAddr)) return
        val ownScriptHex = runCatching { KaspaAddress.getScriptPublicKey(cleanAddr) }.getOrNull() ?: return
        val (existingChecks, ownChangeKeys) = withWriteGuard(opGen, address) {
            val keys = utxos.map { outpointKey(it.outpoint) }
            val existing = db.getUtxoCovenantChecks(cleanAddr, keys)
            val ownChanges = db.getAllPaymentsForAddress(address)
                .mapNotNull { rec ->
                    rec.changeUtxo
                        ?.takeIf { it.utxoEntry.isPlainOwnP2pk(ownScriptHex) }
                        ?.let { outpointKey(it.outpoint) }
                }
                .toSet()
            existing to ownChanges
        }

        val localVerdicts = linkedMapOf<String, Boolean>()
        val toFetch = mutableListOf<UtxoEntry>()
        val seenKeys = hashSetOf<String>()
        for (utxo in utxos) {
            val key = outpointKey(utxo.outpoint)
            if (!seenKeys.add(key)) continue
            if (!utxo.utxoEntry.isPlainOwnP2pk(ownScriptHex)) {
                // Leave uncached so transient /utxos glitches cannot permanently freeze a coin;
                // spendableLocked and filterVerifiedPlainUtxosLocked always re-check isPlainOwnP2pk.
                continue
            }
            if (existingChecks[key] != null) continue
            if (key in ownChangeKeys) {
                localVerdicts[key] = true
            } else {
                toFetch += utxo
            }
        }
        if (localVerdicts.isNotEmpty()) {
            withWriteGuard(opGen, address) {
                db.putUtxoCovenantChecks(cleanAddr, localVerdicts, nowMs())
            }
        }
        if (toFetch.isEmpty()) return

        val nowStart = nowMs()
        val prioritized = toFetch
            .groupBy { it.outpoint.transactionId.trim().lowercase() }
            .entries
            .asSequence()
            .filter { (txId, _) -> isValidLowerHexTxId(txId) }
            .filter { (txId, _) ->
                val backoff = covenantLookupBackoffByTxId["$cleanAddr:$txId"]
                backoff == null || nowStart >= backoff.nextCheckAtMs
            }
            .sortedByDescending { (_, group) ->
                group.fold(0L) { acc, u ->
                    try {
                        Math.addExact(acc, u.utxoEntry.amount)
                    } catch (_: ArithmeticException) {
                        Long.MAX_VALUE
                    }
                }
            }
            .take(MAX_COVENANT_TX_LOOKUPS_PER_PASS)
            .toList()

        for ((txId, groupUtxos) in prioritized) {
            val backoffKey = "$cleanAddr:$txId"
            val tx = try {
                api.getTransactionOutputs(txId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                ensureOperationCurrent(opGen, address)
                if (isApiReachabilityError(e)) onReachabilityError()
                recordCovenantLookupBackoff(backoffKey)
                continue
            }
            ensureOperationCurrent(opGen, address)
            if (tx == null || !matchesExpectedTxId(tx, txId)) {
                recordCovenantLookupBackoff(backoffKey)
                continue
            }
            @Suppress("UNCHECKED_CAST")
            val txOutputs = (tx.outputs as List<TransactionOutput?>?)
            if (txOutputs == null) {
                recordCovenantLookupBackoff(backoffKey)
                continue
            }
            val hasExplicitIndices = txOutputs.any { it?.index != null }
            if (hasExplicitIndices && !txOutputs.all { it != null && it.index != null }) {
                recordCovenantLookupBackoff(backoffKey)
                continue
            }

            val txVerdicts = linkedMapOf<String, Boolean>()
            var allResolved = true
            for (utxo in groupUtxos) {
                val outIdx = utxo.outpoint.index
                if (outIdx < 0) {
                    allResolved = false
                    continue
                }
                val matched = if (hasExplicitIndices) {
                    val matches = txOutputs.filter { it != null && it.index == outIdx }
                    if (matches.size == 1) matches[0] else null
                } else {
                    txOutputs.getOrNull(outIdx)
                }
                if (matched == null) {
                    allResolved = false
                    continue
                }
                @Suppress("USELESS_CAST")
                val matchedSpk = matched.scriptPublicKey as String?
                if (matched.amount != utxo.utxoEntry.amount ||
                    matchedSpk == null ||
                    !matchedSpk.equals(ownScriptHex, ignoreCase = true)
                ) {
                    allResolved = false
                    continue
                }
                val key = outpointKey(utxo.outpoint)
                when {
                    matched.isPlainPubkeyScript(ownScriptHex) -> txVerdicts[key] = true
                    matched.hasCovenant -> txVerdicts[key] = false
                    else -> allResolved = false
                }
            }
            if (txVerdicts.isNotEmpty()) {
                withWriteGuard(opGen, address) {
                    db.putUtxoCovenantChecks(cleanAddr, txVerdicts, nowMs())
                }
            }
            if (allResolved) {
                covenantLookupBackoffByTxId.remove(backoffKey)
            } else {
                recordCovenantLookupBackoff(backoffKey)
            }
        }
    }

    private fun filterVerifiedPlainUtxosLocked(address: String, utxos: List<UtxoEntry>): List<UtxoEntry> {
        val cleanAddr = address.trim().lowercase()
        if (!KaspaAddress.isValid(cleanAddr)) return emptyList()
        val ownScriptHex = runCatching { KaspaAddress.getScriptPublicKey(cleanAddr) }.getOrNull() ?: return emptyList()
        if (utxos.isEmpty()) return emptyList()
        val checks = db.getUtxoCovenantChecks(cleanAddr, utxos.map { outpointKey(it.outpoint) })
        return utxos.filter { u ->
            u.utxoEntry.isPlainOwnP2pk(ownScriptHex) && checks[outpointKey(u.outpoint)] == true
        }
    }

    /**
     * Computes spendable UTXOs strictly from persisted payment ledger rows and [freshOrCached]:
     * fail-closed own P2PK script + verified non-covenant status, live minus held inputs,
     * plus pending change, minus held inputs again, then mature coinbase filter when [virtualDaaScore] is supplied.
     */
    internal fun spendableLocked(
        address: String,
        freshOrCached: List<UtxoEntry>,
        now: Long = nowMs(),
        virtualDaaScore: Long? = null,
        includeUnverifiedCoinbase: Boolean = false
    ): List<UtxoEntry> {
        val cleanAddr = address.trim().lowercase()
        if (!KaspaAddress.isValid(cleanAddr)) return emptyList()
        val ownScriptHex = runCatching { KaspaAddress.getScriptPublicKey(cleanAddr) }.getOrNull() ?: return emptyList()
        val rows = db.getAllPaymentsForAddress(address)
        val heldKeys = KaspaPaymentLedger.heldInputKeysFromRows(rows)
        val liveWithoutHeld = freshOrCached.filter { outpointKey(it.outpoint) !in heldKeys }
        val freshOrCachedKeys = freshOrCached.map { outpointKey(it.outpoint) }.toSet()
        val pendingChange = KaspaPaymentLedger.pendingChangeFromRows(rows, freshOrCachedKeys, heldKeys, now)
        val pendingChangeKeys = pendingChange.map { outpointKey(it.outpoint) }.toSet()
        val ownChangeKeys = rows.mapNotNull { rec ->
            rec.changeUtxo
                ?.takeIf { it.utxoEntry.isPlainOwnP2pk(ownScriptHex) }
                ?.let { outpointKey(it.outpoint) }
        }.toSet()
        val combined = (liveWithoutHeld + pendingChange)
            .distinctBy { outpointKey(it.outpoint) }
            .filter { outpointKey(it.outpoint) !in heldKeys }
        val covenantChecks = if (combined.isEmpty()) {
            emptyMap()
        } else {
            db.getUtxoCovenantChecks(cleanAddr, combined.map { outpointKey(it.outpoint) })
        }
        val plainOwnOnly = combined.filter { u ->
            if (!u.utxoEntry.isPlainOwnP2pk(ownScriptHex)) return@filter false
            val key = outpointKey(u.outpoint)
            when (covenantChecks[key]) {
                true -> true
                false -> false
                null -> key in pendingChangeKeys || key in ownChangeKeys
            }
        }
        return when {
            virtualDaaScore != null -> plainOwnOnly.filter { u ->
                !u.utxoEntry.isCoinbase ||
                    UtxoMath.isMatureCoinbase(u.utxoEntry.blockDaaScore, COINBASE_MATURITY, virtualDaaScore)
            }
            includeUnverifiedCoinbase -> plainOwnOnly
            else -> plainOwnOnly.filter { !it.utxoEntry.isCoinbase }
        }
    }

    private fun refreshInMemorySnapshotLocked(address: String) {
        val spendable = spendableLocked(address, db.getCachedUtxos(address), nowMs())
        val balance = UtxoMath.checkedTotal(spendable.map { it.utxoEntry.amount }) ?: 0L
        val cache = db.getWalletState(address)
        val (received, verifiedTips) = loadHistoryDisplayDataLocked(address)
        _state.value = _state.value.copy(
            address = address,
            balanceSompi = balance,
            spendableUtxos = spendable,
            payments = db.getPaymentsForAddress(address),
            receivedPayments = received,
            verifiedTipReceiptsByTxId = verifiedTips,
            hasReceivedFunds = cache?.hasReceivedFunds ?: (balance > 0L)
        )
    }

    private fun loadHistoryDisplayDataLocked(address: String): Pair<List<ReceivedPaymentRecord>, Map<String, VerifiedTipReceiptCache>> {
        val received = db.getReceivedPaymentsForAddress(address)
        val verifiedTips = db.getVerifiedReceiptsByTxIds(received.map { it.txId })
        return received to verifiedTips
    }

    suspend fun runVisibleRefreshLoop(intervalMs: Long = WALLET_SCREEN_REFRESH_INTERVAL_MS) {
        while (true) {
            kotlinx.coroutines.delay(intervalMs)
            if (!_state.value.isRefreshing && !sendMutex.isLocked) {
                refresh(forceFeeFetch = false)
            }
        }
    }

    suspend fun resetMemoryState() {
        sendMutex.withLock {
            synchronized(writeLock) { resetMemoryStateLocked() }
        }
    }

    internal suspend fun reloadFromDisk(purgeOtherAddresses: Boolean = false) {
        synchronized(writeLock) {
            wipeGeneration.incrementAndGet()
        }
        sendMutex.withLock {
            synchronized(writeLock) {
                wipeGeneration.incrementAndGet()
                lastUncertainCheckAtMs.clear()
                firstRelayNotFoundAtMs.clear()
                pollBackoffByTxId.clear()
                covenantLookupBackoffByTxId.clear()
                if (purgeOtherAddresses) {
                    val keepAddr = walletProvider()?.address?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                    if (keepAddr != null) {
                        db.purgeOtherAddresses(keepAddr)
                    } else if (walletConfirmedAbsent()) {
                        db.wipeWalletPrivateTables()
                    }
                    // Otherwise the wallet key is only temporarily unavailable. Keep every row
                    // (signed-offline, handed-off and pending records reserve their inputs); the next
                    // reload with a readable key purges by address.
                }
                loadSnapshotFromDiskLocked(resetSyncMeta = true)
            }
        }
    }

    internal suspend fun wipe(database: KaspaDatabase = db, lockTimeoutMs: Long = WIPE_LOCK_TIMEOUT_MS) {
        synchronized(writeLock) {
            wipeGeneration.incrementAndGet()
        }
        val lockedWipe = withTimeoutOrNull(lockTimeoutMs) {
            sendMutex.withLock {
                performWipeLocked(database)
                true
            }
        }
        if (lockedWipe == null) {
            performWipeLocked(database)
        }
    }

    fun pendingOfflineHandoffs(maxJsonBytes: Int): List<OfflineHandoffCandidate> = synchronized(writeLock) {
        val addr = walletProvider()?.address ?: return emptyList()
        db.getPaymentsByStatus(PaymentStatus.SIGNED_OFFLINE)
            .asSequence()
            .filter { rec ->
                rec.fromAddress.equals(addr, ignoreCase = true) &&
                    !rec.isRelayVerified &&
                    !rec.rawTxJson.isNullOrBlank()
            }
            .sortedWith(compareBy<PaymentRecord> { it.createdAtMs }.thenBy { it.txId })
            .mapNotNull { rec ->
                val raw = rec.rawTxJson ?: return@mapNotNull null
                val size = raw.toByteArray(Charsets.UTF_8).size
                if (size in 1..maxJsonBytes) OfflineHandoffCandidate(rec.txId, raw) else null
            }
            .toList()
    }

    /** True when [txId] is a known active payment owned by the loaded wallet. */
    fun hasActivePayment(txId: String): Boolean {
        val addr = walletProvider()?.address ?: return false
        val rec = db.getPaymentByTxId(txId.trim().lowercase()) ?: return false
        return rec.fromAddress.equals(addr, ignoreCase = true) && rec.status.isActive
    }

    /**
     * Persists [KaspaPaymentLedger.markHandedOff] before sending a signed transaction to a nearby gateway.
     * Never changes payment status and never clears a prior handoff mark.
     */
    fun markPaymentHandedOff(txId: String, atMs: Long = nowMs()): PaymentRecord? = synchronized(writeLock) {
        val addr = walletProvider()?.address ?: return null
        val existing = db.getPaymentByTxId(txId) ?: return null
        if (!existing.fromAddress.equals(addr, ignoreCase = true)) return null
        if (existing.status != PaymentStatus.SIGNED_OFFLINE) return existing
        val updated = ledger.markHandedOff(existing.txId, atMs)
        refreshInMemorySnapshotLocked(addr)
        updated
    }

    private fun currentWalletAddress(): String? = addressProvider()

    /**
     * Verifies pinned M-of-N BIP-340 Schnorr witness receipts offline against the local outgoing
     * [PaymentRecord]'s `(txId, toAddress, amountSompi)` and records `relayVerifiedAtMs` only if
     * verification succeeds. Runs Schnorr verification outside [writeLock].
     *
     * Never mutates [PaymentStatus], UTXO holds, pending change, or direct confirmation state.
     * Fails closed if the record is missing, owned by another wallet, already relay-verified,
     * already refuted, or fails quorum.
     */
    fun verifyAndRecordRelayReceipts(
        txId: String,
        receipts: List<KaspaWitnessReceipt>,
        policy: KaspaWitnessPolicy = KaspaWitnessPolicy.DEFAULT
    ): Boolean {
        if (receipts.isEmpty()) return false
        val cleanTx = txId.trim().lowercase()
        if (!KaspaWitnessReceiptCodec.isLowerHex64(cleanTx)) return false
        val candidate = synchronized(writeLock) {
            val addr = currentWalletAddress() ?: return false
            val rec = db.getPaymentByTxId(cleanTx) ?: return false
            if (!rec.fromAddress.equals(addr, ignoreCase = true)) return false
            if (rec.relayRefuted || rec.isRelayVerified) return false
            if (rec.status != PaymentStatus.SIGNED_OFFLINE &&
                rec.status != PaymentStatus.SENT &&
                rec.status != PaymentStatus.OUTCOME_UNKNOWN
            ) {
                return false
            }
            rec
        }
        KaspaWitnessVerifier.verifyQuorum(
            receipts = receipts,
            expectedTxId = candidate.txId,
            expectedAddress = candidate.toAddress,
            expectedAmountSompi = candidate.amountSompi,
            policy = policy
        ) ?: return false

        return synchronized(writeLock) {
            val addr = currentWalletAddress() ?: return false
            val current = db.getPaymentByTxId(cleanTx) ?: return false
            if (!current.fromAddress.equals(addr, ignoreCase = true)) return false
            if (current.relayRefuted || current.isRelayVerified) return false
            if (current.status != PaymentStatus.SIGNED_OFFLINE &&
                current.status != PaymentStatus.SENT &&
                current.status != PaymentStatus.OUTCOME_UNKNOWN
            ) {
                return false
            }
            val updated = ledger.markRelayVerified(cleanTx, nowMs()) ?: return false
            if (updated.isRelayVerified) {
                refreshInMemorySnapshotLocked(addr)
                true
            } else {
                false
            }
        }
    }

    internal fun forceResetForTests() {
        synchronized(writeLock) {
            wipeGeneration.incrementAndGet()
            resetMemoryStateLocked()
        }
    }

    private fun performWipeLocked(database: KaspaDatabase) {
        synchronized(writeLock) {
            wipeGeneration.incrementAndGet()
            database.wipeAll()
            resetMemoryStateLocked()
        }
    }

    private fun resetMemoryStateLocked() {
        lastUncertainCheckAtMs.clear()
        firstRelayNotFoundAtMs.clear()
        pollBackoffByTxId.clear()
        covenantLookupBackoffByTxId.clear()
        _state.value = WalletUiSnapshot()
    }

    data class ReceivedHistoryFilterResult(
        val records: List<ReceivedPaymentRecord>,
        val skippedIncomplete: Boolean
    )

    companion object {
        const val COINBASE_MATURITY = 1000L
        const val MAX_COVENANT_TX_LOOKUPS_PER_PASS = 16
        const val MIN_POLL_BACKOFF_MS = 5_000L
        const val MAX_POLL_BACKOFF_MS = 5 * 60_000L
        const val ACCEPTED_ACTIVE_WINDOW_MS = 60 * 60_000L
        const val UNKNOWN_GRACE_PERIOD_MS = 5 * 60_000L
        const val RELAY_REFUTATION_NOT_FOUND_TTL_MS = 30_000L
        private const val MAX_RELAY_NOT_FOUND_TRACKED = 64

        fun pollBackoffMs(attempts: Int): Long {
            if (attempts <= 0) return MIN_POLL_BACKOFF_MS
            val shift = (attempts - 1).coerceAtMost(10)
            val delay = MIN_POLL_BACKOFF_MS * (1L shl shift)
            return delay.coerceIn(MIN_POLL_BACKOFF_MS, MAX_POLL_BACKOFF_MS)
        }

        fun isRecordActiveForPolling(rec: PaymentRecord, nowMs: Long): Boolean {
            if (!rec.status.isActive) return false
            if (rec.status == PaymentStatus.ACCEPTED) {
                val anchor = rec.acceptedAtMs ?: rec.updatedAtMs
                return nowMs - anchor < ACCEPTED_ACTIVE_WINDOW_MS
            }
            return true
        }
        const val NOT_CONFIRMED_EXPIRY_MS = 24 * 60 * 60_000L
        const val CONFIRMED_PARENT_GRACE_MS = 30 * 60_000L
        const val UNCERTAIN_RECHECK_INTERVAL_MS = 60 * 60_000L
        const val UNCERTAIN_LATE_LANDING_WINDOW_MS = 7L * 24 * 60 * 60_000L
        const val WALLET_SCREEN_REFRESH_INTERVAL_MS = 15_000L
        const val WIPE_LOCK_TIMEOUT_MS = 3_000L
        const val HISTORY_FETCH_LIMIT = 50
        const val DEPENDENCY_FAILED_MESSAGE = "The payment it depended on didn't go through"
        const val LEGACY_SPENT_ELSEWHERE_MESSAGE = "A coin it used was spent elsewhere"
        const val SPENT_ELSEWHERE_MESSAGE = "Another wallet already spent it"
        const val UNCERTAIN_EXPIRY_MESSAGE = "May have gone through. Check before sending again."

        /**
         * Display-only filter extracting received transactions from REST full-transactions output.
         * Never guesses when previous-outpoint addresses or our own input amounts are missing.
         */
        fun filterReceivedTransactions(
            address: String,
            txs: List<TransactionResponse>,
            knownSentTxIds: Set<String>,
            ownScriptHex: String? = null,
            fallbackTimeMs: Long = System.currentTimeMillis()
        ): List<ReceivedPaymentRecord> = filterReceivedTransactionsWithStatus(
            address = address,
            txs = txs,
            knownSentTxIds = knownSentTxIds,
            ownScriptHex = ownScriptHex,
            fallbackTimeMs = fallbackTimeMs
        ).records

        fun filterReceivedTransactionsWithStatus(
            address: String,
            txs: List<TransactionResponse>,
            knownSentTxIds: Set<String>,
            ownScriptHex: String? = null,
            fallbackTimeMs: Long = System.currentTimeMillis()
        ): ReceivedHistoryFilterResult {
            val cleanAddr = address.trim().lowercase()
            if (cleanAddr.isEmpty() || !KaspaAddress.isValid(cleanAddr)) {
                return ReceivedHistoryFilterResult(emptyList(), skippedIncomplete = false)
            }
            val sentIds = knownSentTxIds.map { it.trim().lowercase() }.toSet()
            val out = mutableListOf<ReceivedPaymentRecord>()
            var skippedIncomplete = false
            val resolvedOwnScript = ownScriptHex?.trim()?.takeIf { it.isNotEmpty() }
                ?: runCatching { KaspaAddress.getScriptPublicKey(cleanAddr) }.getOrNull()
                ?: return ReceivedHistoryFilterResult(emptyList(), skippedIncomplete)

            for (tx in txs) {
                if (!tx.belongsInHistory) continue
                val txId = tx.transactionId.trim().lowercase()
                if (txId.isEmpty() || txId in sentIds) continue

                if (!tx.isCoinbase) {
                    if (tx.inputs.isEmpty() ||
                        tx.inputs.any { it.previousOutpointAddress.isNullOrBlank() } ||
                        tx.inputs.any {
                            it.previousOutpointAddress?.trim().equals(cleanAddr, ignoreCase = true) &&
                                it.previousOutpointAmount == null
                        }
                    ) {
                        skippedIncomplete = true
                        continue
                    }
                }

                var outputsToUs = 0L
                var overflowed = false
                @Suppress("UNCHECKED_CAST")
                val txOutputs = (tx.outputs as List<TransactionOutput?>?).orEmpty()
                for (o in txOutputs) {
                    if (o == null || !o.isPlainPubkeyScript(resolvedOwnScript)) continue
                    if (o.amount < 0L) {
                        overflowed = true
                        break
                    }
                    outputsToUs = try {
                        Math.addExact(outputsToUs, o.amount)
                    } catch (_: ArithmeticException) {
                        overflowed = true
                        break
                    }
                }
                if (overflowed || outputsToUs <= 0L) continue

                var inputsFromUs = 0L
                for (inp in tx.inputs) {
                    if (inp.previousOutpointAddress?.trim().equals(cleanAddr, ignoreCase = true)) {
                        val amt = inp.previousOutpointAmount ?: 0L
                        if (amt < 0L) {
                            overflowed = true
                            break
                        }
                        inputsFromUs = try {
                            Math.addExact(inputsFromUs, amt)
                        } catch (_: ArithmeticException) {
                            overflowed = true
                            break
                        }
                    }
                }
                if (overflowed) continue
                val netReceived = outputsToUs - inputsFromUs
                if (netReceived <= 0L) continue

                val senderAddr = tx.inputs
                    .firstOrNull { !it.previousOutpointAddress.isNullOrBlank() }
                    ?.previousOutpointAddress
                    ?.trim()
                    ?.lowercase()

                out += ReceivedPaymentRecord(
                    txId = txId,
                    address = cleanAddr,
                    amountSompi = netReceived,
                    senderAddress = senderAddr,
                    blockTimeMs = tx.blockTime ?: tx.acceptingBlockTime ?: fallbackTimeMs,
                    isAccepted = tx.isAccepted == true
                )
            }
            return ReceivedHistoryFilterResult(out, skippedIncomplete)
        }

        const val HIGH_NETWORK_FEE_MESSAGE = "High network fee — confirm to send"

        fun isHighNetworkFeeRate(rawFeerate: Double?): Boolean =
            rawFeerate != null &&
                rawFeerate.isFinite() &&
                rawFeerate > KaspaMass.MAX_NORMAL_FEE_RATE_SOMPI_PER_GRAM.toDouble()

        fun quotedFeeRate(rawFeerate: Double?, allowAboveCap: Boolean = false): Long {
            val ceiling = if (allowAboveCap) {
                KaspaMass.MAX_ABSOLUTE_FEE_RATE_SOMPI_PER_GRAM
            } else {
                KaspaMass.MAX_NORMAL_FEE_RATE_SOMPI_PER_GRAM
            }
            val valid = rawFeerate?.takeIf { it.isFinite() && it > 0.0 }
                ?: return KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM
            val ceiled = kotlin.math.ceil(valid)
            if (ceiled >= ceiling.toDouble()) return ceiling
            return maxOf(KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM, ceiled.toLong())
        }

        fun isApiReachabilityError(e: Throwable): Boolean {
            if (e is CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) return false
            val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
            val queue = ArrayDeque<Throwable>()
            if (visited.add(e)) queue.add(e)
            var inspected = 0
            while (queue.isNotEmpty() && inspected < 16) {
                val cur = queue.removeFirst()
                inspected++
                when (cur) {
                    is KaspaHttpException -> {
                        if (cur.code !in 400..499 || cur.code == 408 || cur.code == 429) return true
                    }
                    is TxIdMismatchException -> {
                        // Mismatched or missing txId in a 200 payload is a bad response, not an outage.
                    }
                    is kotlinx.coroutines.TimeoutCancellationException -> return true
                    is java.io.IOException -> return true
                }
                cur.cause?.let { if (visited.add(it)) queue.add(it) }
                for (sup in cur.suppressed) {
                    if (visited.add(sup)) queue.add(sup)
                }
            }
            return false
        }

        private fun isValidLowerHexTxId(txId: String): Boolean =
            txId.length == 64 && txId.all { it in '0'..'9' || it in 'a'..'f' }

        fun outpointKey(outpoint: Outpoint): String =
            "${outpoint.transactionId.trim().lowercase()}:${outpoint.index}"
    }
}

/**
 * App-wide wallet singleton coordinator connecting [KaspaWalletEngine] with [FeedAccount],
 * [KaspaDatabase], and `OkHttpKaspaApiClient`.
 */
object KaspaWalletRuntime {
    private val refreshSupervisor = SupervisorJob()
    private val refreshScope = CoroutineScope(refreshSupervisor + Dispatchers.IO)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var engineInstance: KaspaWalletEngine? = null

    @Volatile
    private var lifecycleStarted = false
    private val pollWakeChannel = kotlinx.coroutines.channels.Channel<Unit>(
        kotlinx.coroutines.channels.Channel.CONFLATED
    )

    internal fun notifyPollWake() {
        pollWakeChannel.trySend(Unit)
    }

    @Volatile
    internal var apiForTests: KaspaApi? = null

    fun engine(context: Context): KaspaWalletEngine {
        engineInstance?.let { return it }
        synchronized(this) {
            engineInstance?.let { return it }
            val appCtx = context.applicationContext
            val engine = KaspaWalletEngine(
                db = KaspaDatabase.getInstance(appCtx),
                api = apiForTests ?: OkHttpKaspaApiClient(),
                walletProvider = { com.bitchat.android.feed.FeedAccount.kaspaWalletKey(appCtx) },
                onTipAccepted = { rec ->
                    val pubkey = rec.tipRecipientPubkey
                    if (pubkey != null) {
                        val myNostrPub = com.bitchat.android.feed.FeedAccount.state.value.publicKeyHex
                        val wallet = com.bitchat.android.feed.FeedAccount.kaspaWalletKey(appCtx)
                        val kaspaSig = if (myNostrPub != null && wallet != null) {
                            runCatching {
                                KaspaTipReceiptVerifier.signPayerProof(myNostrPub, rec.txId, wallet.privateKey)
                            }.getOrNull()
                        } else null
                        wallet?.privateKey?.fill(0) // zero caller-owned copy
                        val recorded = com.bitchat.android.feed.FeedNetwork.recordTipSent(
                            context = appCtx,
                            postId = rec.tipPostId,
                            recipientPubkey = pubkey,
                            address = rec.toAddress,
                            amountSompi = rec.amountSompi,
                            txId = rec.txId,
                            kaspaSigHex = kaspaSig
                        )
                        if (recorded && !myNostrPub.isNullOrBlank()) {
                            runCatching {
                                com.bitchat.android.shell.ChatPaymentController.notifyVerifiedNearbyTip(
                                    context = appCtx,
                                    recipientPubkey = pubkey,
                                    amountSompi = rec.amountSompi,
                                    txId = rec.txId,
                                    address = rec.toAddress,
                                    fromAddress = rec.fromAddress,
                                    pendingOffline = false,
                                    ownerPubkey = myNostrPub
                                )
                            }
                        }
                        recorded
                    } else false
                },
                onOfflinePaymentQueued = {
                    com.bitchat.android.gateway.GatewayService.shared.onKaspaOfflineQueueUpdated()
                },
                onPaymentActivity = {
                    notifyPollWake()
                },
                isDeviceOnline = { KaspaWalletGuard.isDeviceOnline(appCtx) },
                walletConfirmedAbsent = {
                    val account = com.bitchat.android.feed.FeedAccount.state.value
                    account.loaded && !account.hasAccount && !account.walletUnreadable && !account.wiping
                },
                addressProvider = { com.bitchat.android.feed.FeedAccount.walletAddress(appCtx) }
            )
            engine.loadInitialSnapshotSynchronously()
            engineInstance = engine
            return engine
        }
    }

    fun reportReachabilityError(context: Context) {
        val appCtx = context.applicationContext
        if (!KaspaWalletGuard.isDeviceOnline(appCtx)) return
        engineInstance?.reportReachabilityError()
    }

    private fun launchManagedRefresh(
        eng: KaspaWalletEngine,
        forceFeeFetch: Boolean = true,
        respectPollBackoff: Boolean = false
    ): Job =
        refreshScope.launch {
            eng.refresh(forceFeeFetch = forceFeeFetch, respectPollBackoff = respectPollBackoff)
        }

    /** Starts connectivity-restore flushing + active-payment acceptance polling once per app process. */
    fun attachLifecycle(context: Context) {
        val appCtx = context.applicationContext
        val eng = engine(appCtx)
        synchronized(this) {
            if (lifecycleStarted) return
            lifecycleStarted = true
        }
        runCatching {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            cm?.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    triggerBackgroundRefresh(appCtx)
                }
            })
        }
        scope.launch {
            launchManagedRefresh(eng, forceFeeFetch = true).join()
            while (true) {
                val current = engineInstance ?: eng
                val delayMs = current.nextBackgroundPollDelayMsOrNull()
                if (delayMs == null) {
                    pollWakeChannel.receive()
                    continue
                }
                val wokeEarly = kotlinx.coroutines.withTimeoutOrNull(delayMs) {
                    pollWakeChannel.receive()
                } != null
                if (wokeEarly) {
                    continue
                }
                val latest = engineInstance ?: eng
                if (latest.nextBackgroundPollDelayMsOrNull() != null) {
                    launchManagedRefresh(latest, forceFeeFetch = false, respectPollBackoff = true).join()
                }
            }
        }
    }

    fun triggerBackgroundRefresh(context: Context) {
        val eng = engine(context)
        notifyPollWake()
        launchManagedRefresh(eng, forceFeeFetch = true)
    }

    private const val EARLY_POLL_MIN_INTERVAL_MS = 5_000L
    private val lastEarlyPollAtMs = java.util.concurrent.atomic.AtomicLong(0L)
    private val trailingEarlyPollPending = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var trailingEarlyPollJob: Job? = null

    fun triggerEarlyPollIfOnline(context: Context, txId: String? = null) {
        val appCtx = context.applicationContext
        if (com.bitchat.android.feed.FeedNetwork.offlineForTests || !KaspaWalletGuard.isDeviceOnline(appCtx)) {
            return
        }
        val eng = engine(appCtx)
        if (txId != null && !eng.hasActivePayment(txId)) {
            return
        }
        val now = System.currentTimeMillis()
        val prev = lastEarlyPollAtMs.get()
        if (now - prev >= EARLY_POLL_MIN_INTERVAL_MS && lastEarlyPollAtMs.compareAndSet(prev, now)) {
            launchManagedRefresh(eng, forceFeeFetch = false)
            return
        }
        // Within the 5s window (or lost CAS race): coalesce bursts into a single trailing refresh
        // once the remaining window elapses so follow-up balance updates are not silently dropped.
        if (trailingEarlyPollPending.compareAndSet(false, true)) {
            val remainingMs = (EARLY_POLL_MIN_INTERVAL_MS - (System.currentTimeMillis() - lastEarlyPollAtMs.get()))
                .coerceIn(250L, EARLY_POLL_MIN_INTERVAL_MS)
            trailingEarlyPollJob = refreshScope.launch {
                try {
                    delay(remainingMs)
                } finally {
                    trailingEarlyPollPending.set(false)
                }
                if (com.bitchat.android.feed.FeedNetwork.offlineForTests || !KaspaWalletGuard.isDeviceOnline(appCtx)) {
                    return@launch
                }
                val latest = engineInstance ?: return@launch
                lastEarlyPollAtMs.set(System.currentTimeMillis())
                latest.refresh(forceFeeFetch = false, respectPollBackoff = false)
            }
        }
    }

    suspend fun reloadAfterRestore(context: Context) {
        val appCtx = context.applicationContext
        withContext(Dispatchers.IO) {
            refreshSupervisor.cancelChildren()
            trailingEarlyPollJob = null
            trailingEarlyPollPending.set(false)
            lastEarlyPollAtMs.set(0L)
            val eng = engine(appCtx)
            eng.reloadFromDisk(purgeOtherAddresses = true)
            notifyPollWake()
            if (apiForTests != null || !com.bitchat.android.feed.FeedNetwork.offlineForTests) {
                launchManagedRefresh(eng, forceFeeFetch = true)
            }
        }
    }

    /** Reloads the live wallet snapshot if an engine was already created before account setup/import. */
    fun reloadIfInitialized() {
        val eng = engineInstance ?: return
        eng.tryLoadInitialSnapshotIfUnloaded()
        refreshScope.launch {
            eng.reloadFromDisk(purgeOtherAddresses = true)
            notifyPollWake()
            if (apiForTests != null || !com.bitchat.android.feed.FeedNetwork.offlineForTests) {
                launchManagedRefresh(eng, forceFeeFetch = true)
            }
        }
    }

    suspend fun wipe(context: Context): Boolean {
        val appCtx = context.applicationContext
        return withContext(Dispatchers.IO) {
            // Cancel running runtime refresh jobs before taking the engine mutex with a 3s timeout.
            refreshSupervisor.cancelChildren()
            trailingEarlyPollJob = null
            trailingEarlyPollPending.set(false)
            lastEarlyPollAtMs.set(0L)
            val database = runCatching { KaspaDatabase.getInstance(appCtx) }.getOrNull()
            val eng = engineInstance
            var wiped = false
            if (eng != null && database != null) {
                try {
                    eng.wipe(database, lockTimeoutMs = KaspaWalletEngine.WIPE_LOCK_TIMEOUT_MS)
                    wiped = true
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    wiped = runCatching { database.wipeAll() }.isSuccess
                }
            } else {
                if (eng != null) {
                    try {
                        eng.wipe(lockTimeoutMs = KaspaWalletEngine.WIPE_LOCK_TIMEOUT_MS)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) { }
                }
                if (database != null) {
                    wiped = runCatching { database.wipeAll() }.isSuccess
                }
            }
            if (!wiped) {
                synchronized(this@KaspaWalletRuntime) {
                    engineInstance?.forceResetForTests()
                    engineInstance = null
                }
                wiped = KaspaDatabase.closeAndDeleteDatabase(appCtx)
            }
            wiped
        }
    }

    internal fun resetForTests() {
        synchronized(this) {
            scope.coroutineContext.cancelChildren()
            refreshSupervisor.cancelChildren()
            trailingEarlyPollJob = null
            trailingEarlyPollPending.set(false)
            lastEarlyPollAtMs.set(0L)
            engineInstance?.forceResetForTests()
            engineInstance = null
            apiForTests = null
            lifecycleStarted = false
        }
    }
}
