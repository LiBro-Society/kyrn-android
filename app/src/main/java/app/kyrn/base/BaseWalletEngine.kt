package app.kyrn.base

import android.content.Context
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedNetwork
import app.kyrn.kaspa.core.Bip39
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.math.BigInteger
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

interface BaseSeedProvider {
    fun <T> useSeedBytes(block: (ByteArray) -> T): T?
}

enum class BaseSendFailureReason {
    WALLET_UNAVAILABLE,
    INVALID_RECIPIENT,
    INVALID_AMOUNT,
    INSUFFICIENT_BALANCE,
    INSUFFICIENT_ETH_FOR_FEE,
    FEES_TOO_HIGH,
    FEE_QUOTE_UNAVAILABLE,
    SIGNING_REFUSED,
    REJECTED,
    RPC_UNAVAILABLE,
    WIPED,
    PREVIOUS_PAYMENT_PENDING,
    DUPLICATE_PAYMENT,
    CANNOT_CANCEL,
    LEDGER_ERROR
}

sealed class BaseSendOutcome {
    data class Confirmed(val record: BasePaymentRecord) : BaseSendOutcome()
    data class Pending(val record: BasePaymentRecord) : BaseSendOutcome()
    data class Checking(
        val record: BasePaymentRecord,
        val message: String = BaseWalletEngine.SENDING_CHECKING_MESSAGE,
        val cause: Throwable? = null
    ) : BaseSendOutcome()

    data class Failed(
        val reason: BaseSendFailureReason,
        val message: String,
        val record: BasePaymentRecord? = null,
        val signRefusal: BaseSignRefusal? = null
    ) : BaseSendOutcome()
}

data class BaseWalletSnapshot(
    val address: String? = null,
    val confirmedEthWei: BigInteger = BigInteger.ZERO,
    val confirmedUsdcUnits: BigInteger = BigInteger.ZERO,
    val pendingEthPrincipalWei: BigInteger = BigInteger.ZERO,
    val pendingEthFeeWei: BigInteger = BigInteger.ZERO,
    val pendingUsdcUnits: BigInteger = BigInteger.ZERO,
    val payments: List<BasePaymentRecord> = emptyList(),
    val balancesUpdatedAtMs: Long = 0L,
    val isRefreshing: Boolean = false,
    val lastError: String? = null
) {
    val confirmedEth: AssetAmount
        get() = AssetAmount(AssetId.ETH_BASE, confirmedEthWei)

    val confirmedUsdc: AssetAmount
        get() = AssetAmount(AssetId.USDC_BASE, confirmedUsdcUnits)

    val pendingEthPrincipal: AssetAmount
        get() = AssetAmount(AssetId.ETH_BASE, pendingEthPrincipalWei)

    val pendingEthFee: AssetAmount
        get() = AssetAmount(AssetId.ETH_BASE, pendingEthFeeWei)

    val totalPendingEthWei: BigInteger
        get() = pendingEthPrincipalWei.add(pendingEthFeeWei)

    val totalPendingEth: AssetAmount
        get() = AssetAmount(AssetId.ETH_BASE, totalPendingEthWei)

    val pendingUsdc: AssetAmount
        get() = AssetAmount(AssetId.USDC_BASE, pendingUsdcUnits)

    val availableEthWei: BigInteger
        get() = confirmedEthWei.subtract(totalPendingEthWei).max(BigInteger.ZERO)

    val availableEth: AssetAmount
        get() = AssetAmount(AssetId.ETH_BASE, availableEthWei)

    val availableUsdcUnits: BigInteger
        get() = confirmedUsdcUnits.subtract(pendingUsdcUnits).max(BigInteger.ZERO)

    val availableUsdc: AssetAmount
        get() = AssetAmount(AssetId.USDC_BASE, availableUsdcUnits)

    val hasOpenPayments: Boolean
        get() = payments.any { it.status.isOpen }
}

class BaseWalletEngine(
    private val ledger: BasePaymentLedger,
    private val rpc: BaseRpc,
    private val seedProvider: BaseSeedProvider,
    private val addressProvider: () -> String? = {
        seedProvider.useSeedBytes { entropy -> BaseKeyDerivation.addressFromEntropy(entropy) }
    },
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val balanceCacheTtlMs: Long = DEFAULT_BALANCE_CACHE_TTL_MS,
    private val walletConfirmedAbsent: () -> Boolean = { false },
    private val onPaymentActivity: () -> Unit = {}
) {
    private val db: BaseDatabase
        get() = ledger.db

    private val sendMutex = Mutex()
    private val writeLock = Any()
    private val wipeGeneration = AtomicLong(0L)

    private var cachedBalanceAddress: String? = null
    private var cachedConfirmedEthWei: BigInteger = BigInteger.ZERO
    private var cachedConfirmedUsdcUnits: BigInteger = BigInteger.ZERO
    private var cachedBalancesUpdatedAtMs: Long = 0L

    private val _state = MutableStateFlow(BaseWalletSnapshot())
    val state: StateFlow<BaseWalletSnapshot> = _state.asStateFlow()

    private class WipedCancellationException : CancellationException("Base wallet wiped")

    private data class L1FeeQuoteResult(
        val upperBoundWei: BigInteger?,
        val estimateWei: BigInteger?
    ) {
        val ceilingWei: BigInteger
            get() = upperBoundWei ?: BaseFeeModel.l1FeeCeilingFromEstimate(estimateWei!!)
    }

    private data class ResolvePassSummary(
        val hadOpenRows: Boolean,
        val hadStateChange: Boolean,
        val lastRpcError: BaseRpcException?
    )

    private sealed class NonceTooLowRetryCheck {
        data class RetryAt(
            val nextNonce: BigInteger,
            val openRowsExcludingFailed: List<BasePaymentRecord>
        ) : NonceTooLowRetryCheck()

        data class MinedSelf(val receipt: BaseTransactionReceipt) : NonceTooLowRetryCheck()
        data object FallbackToExisting : NonceTooLowRetryCheck()
    }

    private fun currentWalletAddress(): String? = addressProvider()?.let(Eip55::normalize)

    private fun isOperationCurrent(opGen: Long, address: String): Boolean {
        if (opGen != wipeGeneration.get()) return false
        if (db.isClosedForWipe) return false
        val currentAddr = currentWalletAddress() ?: return false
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

    private suspend fun markMaybeBroadcastAfterCancel(opGen: Long, address: String, txHash: String) {
        withContext(NonCancellable) {
            runCatching {
                withWriteGuard(opGen, address) {
                    val current = ledger.getByTxHash(txHash)
                    if (current != null && current.status.isOpen && !current.everBroadcast) {
                        ledger.transition(txHash, current.status) {
                            it.copy(everBroadcast = true, updatedAtMs = nowMs())
                        }
                        refreshInMemorySnapshotLocked(address)
                    }
                }
            }
        }
    }

    suspend fun loadSnapshotFromDisk() {
        sendMutex.withLock {
            synchronized(writeLock) { loadSnapshotFromDiskLocked() }
        }
    }

    internal fun loadInitialSnapshotSynchronously() {
        synchronized(writeLock) { loadSnapshotFromDiskLocked() }
    }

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

    private fun loadSnapshotFromDiskLocked(resetBalanceCache: Boolean = false) {
        if (resetBalanceCache) {
            clearBalanceCacheLocked()
        }
        if (db.isClosedForWipe) {
            clearBalanceCacheLocked()
            _state.value = BaseWalletSnapshot()
            return
        }
        val addr = currentWalletAddress()
        if (addr == null) {
            _state.value = BaseWalletSnapshot()
            return
        }
        if (cachedBalanceAddress != null && !cachedBalanceAddress.equals(addr, ignoreCase = true)) {
            clearBalanceCacheLocked()
        }
        if (db.isClosedOrAbsent()) {
            val sameCachedAddress = cachedBalanceAddress.equals(addr, ignoreCase = true)
            _state.value = BaseWalletSnapshot(
                address = addr,
                confirmedEthWei = if (sameCachedAddress) cachedConfirmedEthWei else BigInteger.ZERO,
                confirmedUsdcUnits = if (sameCachedAddress) cachedConfirmedUsdcUnits else BigInteger.ZERO,
                balancesUpdatedAtMs = if (sameCachedAddress) cachedBalancesUpdatedAtMs else 0L
            )
            return
        }
        try {
            refreshInMemorySnapshotLocked(addr, isRefreshing = false, lastError = null)
        } catch (_: BaseDatabaseClosedException) {
            clearBalanceCacheLocked()
            _state.value = BaseWalletSnapshot()
        }
    }

    suspend fun quoteFee(
        asset: AssetId,
        toAddress: String,
        amountUnits: BigInteger
    ): Result<BaseFeeQuote> {
        require(asset == AssetId.USDC_BASE || asset == AssetId.ETH_BASE) {
            "BaseWalletEngine only supports USDC_BASE and ETH_BASE, got ${asset.wireId}"
        }
        val opGen = wipeGeneration.get()
        val dbGen = BaseDatabase.currentWipeGeneration()
        val fromAddress = currentWalletAddress()
            ?: return Result.failure(IllegalStateException("Base wallet is unavailable"))
        val cleanTo = Eip55.normalize(toAddress)
            ?: return Result.failure(IllegalArgumentException("Invalid recipient address"))
        if (Eip55.isZeroAddress(cleanTo)) {
            return Result.failure(IllegalArgumentException("Recipient cannot be the zero address"))
        }
        if (asset == AssetId.USDC_BASE && cleanTo.equals(BaseConstants.USDC_CONTRACT, ignoreCase = true)) {
            return Result.failure(IllegalArgumentException("Recipient cannot be the USDC contract"))
        }
        if (amountUnits <= BigInteger.ZERO || amountUnits > BaseConstants.MAX_UINT256) {
            return Result.failure(IllegalArgumentException("Amount must be positive and fit in uint256"))
        }
        return try {
            withWriteGuard(opGen, fromAddress) {
                if (BaseDatabase.currentWipeGeneration() != dbGen) throw WipedCancellationException()
            }
            val quote = quoteFeeForTx(
                asset = asset,
                fromAddress = fromAddress,
                toAddress = cleanTo,
                amountUnits = amountUnits,
                nonceHint = QUOTE_MAX_NONCE
            )
            withWriteGuard(opGen, fromAddress) {
                if (BaseDatabase.currentWipeGeneration() != dbGen) throw WipedCancellationException()
            }
            Result.success(quote)
        } catch (w: WipedCancellationException) {
            Result.failure(w)
        } catch (ce: CancellationException) {
            throw ce
        } catch (closed: BaseDatabaseClosedException) {
            Result.failure(closed)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun quoteUsdcReferenceFee(): Result<BaseFeeQuote> {
        val opGen = wipeGeneration.get()
        val dbGen = BaseDatabase.currentWipeGeneration()
        val fromAddress = currentWalletAddress()
            ?: return Result.failure(IllegalStateException("Base wallet is unavailable"))
        return try {
            withWriteGuard(opGen, fromAddress) {
                if (BaseDatabase.currentWipeGeneration() != dbGen) throw WipedCancellationException()
            }
            val baseFee = rpc.baseFeePerGas()
            withWriteGuard(opGen, fromAddress) {
                if (BaseDatabase.currentWipeGeneration() != dbGen) throw WipedCancellationException()
            }
            val priorityFee = rpc.maxPriorityFeePerGas()
            withWriteGuard(opGen, fromAddress) {
                if (BaseDatabase.currentWipeGeneration() != dbGen) throw WipedCancellationException()
            }
            val quote = buildUsdcReferenceQuote(
                baseFeePerGas = baseFee,
                maxPriorityFeePerGas = priorityFee,
                nonceHint = QUOTE_MAX_NONCE
            )
            withWriteGuard(opGen, fromAddress) {
                if (BaseDatabase.currentWipeGeneration() != dbGen) throw WipedCancellationException()
            }
            Result.success(quote)
        } catch (w: WipedCancellationException) {
            Result.failure(w)
        } catch (ce: CancellationException) {
            throw ce
        } catch (closed: BaseDatabaseClosedException) {
            Result.failure(closed)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun quoteCancelFee(txHash: String): Result<BaseCancelFeeQuote> {
        val (opGen, dbGen, fromAddress) = synchronized(writeLock) {
            Triple(wipeGeneration.get(), BaseDatabase.currentWipeGeneration(), currentWalletAddress())
        }
        if (fromAddress == null) {
            return Result.failure(IllegalStateException("Base wallet is unavailable"))
        }
        val cleanTargetHash = BaseRpcClient.parseStrictHash32(txHash)
            ?: return Result.failure(IllegalArgumentException(BaseCancelPolicy.PAYMENT_NOT_FOUND_MESSAGE))
        return try {
            val (target, siblingsAtNonce, localError) = withWriteGuard(opGen, fromAddress) {
                if (BaseDatabase.currentWipeGeneration() != dbGen) throw WipedCancellationException()
                if (db.isClosedOrAbsent()) {
                    return@withWriteGuard Triple(null, emptyList(), BaseCancelPolicy.PAYMENT_NOT_FOUND_MESSAGE)
                }
                val row = ledger.getByTxHash(cleanTargetHash)
                if (row == null) {
                    Triple(null, emptyList(), BaseCancelPolicy.PAYMENT_NOT_FOUND_MESSAGE)
                } else {
                    val siblings = ledger.getPaymentsForNonce(row.fromAddr, row.nonce)
                    Triple(row, siblings, evaluateLocalCancelLocked(row, fromAddress, siblings))
                }
            }
            if (localError != null || target == null) {
                return Result.failure(
                    IllegalStateException(localError ?: BaseCancelPolicy.PAYMENT_NOT_FOUND_MESSAGE)
                )
            }
            val quote = computeCancelFeeQuote(
                target = target,
                siblingsAtNonce = siblingsAtNonce,
                fromAddress = fromAddress,
                opGen = opGen,
                dbGen = dbGen
            )
            Result.success(quote)
        } catch (w: WipedCancellationException) {
            Result.failure(w)
        } catch (ce: CancellationException) {
            throw ce
        } catch (closed: BaseDatabaseClosedException) {
            Result.failure(closed)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun refresh(force: Boolean = false): Result<BaseWalletSnapshot> = sendMutex.withLock {
        val (opGen, address) = synchronized(writeLock) {
            wipeGeneration.get() to currentWalletAddress()
        }
        if (address == null) {
            synchronized(writeLock) {
                if (wipeGeneration.get() == opGen && walletConfirmedAbsent()) {
                    clearBalanceCacheLocked()
                    _state.value = BaseWalletSnapshot()
                }
            }
            return@withLock Result.failure(IllegalStateException("Base wallet is unavailable"))
        }

        try {
            withWriteGuard(opGen, address) {
                if (cachedBalanceAddress != null && !cachedBalanceAddress.equals(address, ignoreCase = true)) {
                    clearBalanceCacheLocked()
                }
                refreshInMemorySnapshotLocked(address, isRefreshing = true, lastError = null)
            }

            val resolveSummary = resolveOpenRowsLocked(
                address = address,
                opGen = opGen,
                failOnRpcError = false
            )

            val shouldFetchBalances = withWriteGuard(opGen, address) {
                val now = nowMs()
                val cacheValid = cachedBalanceAddress.equals(address, ignoreCase = true) &&
                    cachedBalancesUpdatedAtMs > 0L &&
                    now >= cachedBalancesUpdatedAtMs &&
                    (now - cachedBalancesUpdatedAtMs) < balanceCacheTtlMs
                force || resolveSummary.hadOpenRows || resolveSummary.hadStateChange || !cacheValid
            }

            if (shouldFetchBalances) {
                ensureOperationCurrent(opGen, address)
                val ethWei = rpc.ethBalance(address)
                ensureOperationCurrent(opGen, address)
                val usdcUnits = rpc.usdcBalance(address)
                val updatedAt = nowMs()
                withWriteGuard(opGen, address) {
                    updateCachedBalancesLocked(address, ethWei, usdcUnits, updatedAt)
                }
            }

            val snapshot = withWriteGuard(opGen, address) {
                refreshInMemorySnapshotLocked(
                    address = address,
                    isRefreshing = false,
                    lastError = resolveSummary.lastRpcError?.message
                )
            }
            Result.success(snapshot)
        } catch (w: WipedCancellationException) {
            Result.failure(w)
        } catch (closed: BaseDatabaseClosedException) {
            Result.failure(closed)
        } catch (ce: CancellationException) {
            synchronized(writeLock) {
                if (isOperationCurrent(opGen, address)) {
                    _state.value = _state.value.copy(isRefreshing = false)
                }
            }
            throw ce
        } catch (e: Exception) {
            synchronized(writeLock) {
                if (isOperationCurrent(opGen, address)) {
                    try {
                        refreshInMemorySnapshotLocked(
                            address = address,
                            isRefreshing = false,
                            lastError = e.message ?: "Base refresh failed"
                        )
                    } catch (_: BaseDatabaseClosedException) {
                        resetMemoryStateLocked()
                    }
                }
            }
            Result.failure(e)
        }
    }

    suspend fun sendPayment(
        toAddress: String,
        amount: AssetAmount,
        kind: BaseSendKind = BaseSendKind.SEND,
        peerPubkey: String? = null,
        postId: String? = null
    ): BaseSendOutcome {
        require(amount.asset == AssetId.USDC_BASE || amount.asset == AssetId.ETH_BASE) {
            "BaseWalletEngine only supports USDC_BASE and ETH_BASE, got ${amount.asset.wireId}"
        }
        if (kind == BaseSendKind.CANCEL) {
            return BaseSendOutcome.Failed(
                reason = BaseSendFailureReason.INVALID_AMOUNT,
                message = CANCEL_VIA_SEND_MESSAGE
            )
        }

        val outcome = sendMutex.withLock {
            val (opGen, fromAddress) = synchronized(writeLock) {
                wipeGeneration.get() to currentWalletAddress()
            }
            if (fromAddress == null) {
                return@withLock BaseSendOutcome.Failed(
                    reason = BaseSendFailureReason.WALLET_UNAVAILABLE,
                    message = "Base wallet is unavailable"
                )
            }

            val cleanTo = Eip55.normalize(toAddress)
            if (cleanTo == null || Eip55.isZeroAddress(cleanTo)) {
                return@withLock BaseSendOutcome.Failed(
                    reason = BaseSendFailureReason.INVALID_RECIPIENT,
                    message = "Invalid recipient address"
                )
            }
            if (amount.asset == AssetId.USDC_BASE &&
                cleanTo.equals(BaseConstants.USDC_CONTRACT, ignoreCase = true)
            ) {
                return@withLock BaseSendOutcome.Failed(
                    reason = BaseSendFailureReason.INVALID_RECIPIENT,
                    message = "Recipient cannot be the USDC contract"
                )
            }
            if (!amount.isPositive || amount.units > BaseConstants.MAX_UINT256) {
                return@withLock BaseSendOutcome.Failed(
                    reason = BaseSendFailureReason.INVALID_AMOUNT,
                    message = "Amount must be greater than zero"
                )
            }

            var inFlightRecord: BasePaymentRecord? = null
            var broadcastAttempted = false

            try {
                val resolveSummary = resolveOpenRowsLocked(
                    address = fromAddress,
                    opGen = opGen,
                    failOnRpcError = true
                )
                if (resolveSummary.hadStateChange) {
                    reloadBalancesAfterResolutionLocked(opGen, fromAddress)
                }

                ensureOperationCurrent(opGen, fromAddress)
                val rpcPendingNonce = rpc.nonce(fromAddress, BaseBlockTag.PENDING)
                ensureOperationCurrent(opGen, fromAddress)
                val (initialOpenRows, highestOpenOrMinedNonce) = withWriteGuard(opGen, fromAddress) {
                    ledger.getOpenPaymentsForAddress(fromAddress) to
                        ledger.getHighestOpenOrMinedNonce(fromAddress)
                }
                val submittingRows = initialOpenRows.filter { it.status == BasePaymentStatus.SUBMITTING }
                if (submittingRows.isNotEmpty()) {
                    val needsEth = submittingRows.any {
                        it.statusDetail?.startsWith(NOT_ENOUGH_ETH_TO_FINISH_DETAIL) == true
                    }
                    return@withLock BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.PREVIOUS_PAYMENT_PENDING,
                        message = if (needsEth) PREVIOUS_PAYMENT_NEEDS_ETH_MESSAGE else PREVIOUS_PAYMENT_PENDING_MESSAGE
                    )
                }
                val lowestOpenNonce = initialOpenRows.minOfOrNull { it.nonce }
                if (lowestOpenNonce != null && rpcPendingNonce < lowestOpenNonce) {
                    return@withLock BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.PREVIOUS_PAYMENT_PENDING,
                        message = PREVIOUS_PAYMENT_PENDING_MESSAGE
                    )
                }
                var chosenNonce = BasePaymentLedger.nextNonce(rpcPendingNonce, highestOpenOrMinedNonce)
                if (initialOpenRows.any { it.nonce == chosenNonce }) {
                    return@withLock BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.PREVIOUS_PAYMENT_PENDING,
                        message = PREVIOUS_PAYMENT_PENDING_MESSAGE
                    )
                }
                val droppedBelow = withWriteGuard(opGen, fromAddress) {
                    ledger.getUnresolvedDroppedPaymentsForAddress(fromAddress)
                }.filter { it.status == BasePaymentStatus.DROPPED && it.nonce < chosenNonce }
                if (droppedBelow.isNotEmpty()) {
                    ensureOperationCurrent(opGen, fromAddress)
                    val latestNonce = rpc.nonce(fromAddress, BaseBlockTag.LATEST)
                    ensureOperationCurrent(opGen, fromAddress)
                    if (droppedBelow.any { latestNonce <= it.nonce }) {
                        return@withLock BaseSendOutcome.Failed(
                            reason = BaseSendFailureReason.PREVIOUS_PAYMENT_PENDING,
                            message = PREVIOUS_PAYMENT_PENDING_MESSAGE
                        )
                    }
                }

                var openRows = initialOpenRows
                var sendOutcome: BaseSendOutcome? = null

                for (attempt in 0..1) {
                    ensureOperationCurrent(opGen, fromAddress)
                    val confirmedEthWei = rpc.ethBalance(fromAddress)
                    ensureOperationCurrent(opGen, fromAddress)
                    val confirmedUsdcUnits = rpc.usdcBalance(fromAddress)
                    val balanceTimestamp = nowMs()
                    withWriteGuard(opGen, fromAddress) {
                        updateCachedBalancesLocked(fromAddress, confirmedEthWei, confirmedUsdcUnits, balanceTimestamp)
                        refreshInMemorySnapshotLocked(fromAddress)
                    }

                    val pending = BasePaymentLedger.pendingCommitments(openRows)
                    val availableEthWei = confirmedEthWei.subtract(pending.totalPendingEthWei).max(BigInteger.ZERO)
                    val availableUsdcUnits = confirmedUsdcUnits.subtract(pending.pendingUsdcUnits).max(BigInteger.ZERO)

                    ensureOperationCurrent(opGen, fromAddress)
                    val feeQuote = try {
                        quoteFeeForTx(
                            asset = amount.asset,
                            fromAddress = fromAddress,
                            toAddress = cleanTo,
                            amountUnits = amount.units,
                            nonceHint = chosenNonce
                        )
                    } catch (e: BaseRpcJsonErrorException) {
                        ensureOperationCurrent(opGen, fromAddress)
                        val insufficientPrincipal = when (amount.asset) {
                            AssetId.USDC_BASE -> amount.units > availableUsdcUnits
                            AssetId.ETH_BASE -> amount.units > availableEthWei
                            AssetId.KAS -> false
                        }
                        return@withLock if (insufficientPrincipal) {
                            BaseSendOutcome.Failed(
                                reason = BaseSendFailureReason.INSUFFICIENT_BALANCE,
                                message = "Insufficient balance"
                            )
                        } else {
                            BaseSendOutcome.Failed(
                                reason = BaseSendFailureReason.FEE_QUOTE_UNAVAILABLE,
                                message = e.rpcMessage.ifBlank { "Unable to estimate network fee" }
                            )
                        }
                    } catch (e: IllegalArgumentException) {
                        ensureOperationCurrent(opGen, fromAddress)
                        return@withLock BaseSendOutcome.Failed(
                            reason = BaseSendFailureReason.FEE_QUOTE_UNAVAILABLE,
                            message = e.message ?: "Unable to estimate network fee"
                        )
                    }

                    val usdcReferenceFeeQuote = when (amount.asset) {
                        AssetId.USDC_BASE -> feeQuote
                        AssetId.ETH_BASE -> when (kind) {
                            BaseSendKind.TIP,
                            BaseSendKind.CHAT_PAY -> {
                                ensureOperationCurrent(opGen, fromAddress)
                                try {
                                    buildUsdcReferenceQuote(
                                        baseFeePerGas = feeQuote.baseFeePerGas,
                                        maxPriorityFeePerGas = feeQuote.maxPriorityFeePerGas,
                                        nonceHint = chosenNonce
                                    )
                                } catch (e: BaseRpcJsonErrorException) {
                                    ensureOperationCurrent(opGen, fromAddress)
                                    return@withLock BaseSendOutcome.Failed(
                                        reason = BaseSendFailureReason.FEE_QUOTE_UNAVAILABLE,
                                        message = e.rpcMessage.ifBlank { "Unable to quote USDC fee reserve" }
                                    )
                                } catch (e: IllegalArgumentException) {
                                    ensureOperationCurrent(opGen, fromAddress)
                                    return@withLock BaseSendOutcome.Failed(
                                        reason = BaseSendFailureReason.FEE_QUOTE_UNAVAILABLE,
                                        message = e.message ?: "Unable to quote USDC fee reserve"
                                    )
                                }
                            }
                            BaseSendKind.SEND -> null
                            BaseSendKind.CANCEL -> return@withLock BaseSendOutcome.Failed(
                                reason = BaseSendFailureReason.INVALID_AMOUNT,
                                message = CANCEL_VIA_SEND_MESSAGE
                            )
                        }
                        AssetId.KAS -> throw IllegalArgumentException("Unsupported asset: ${amount.asset.wireId}")
                    }

                    val evaluation = BaseSendModel.evaluate(
                        asset = amount.asset,
                        amountInput = BaseSendAmountInput.Exact(amount),
                        ethBalance = AssetAmount(AssetId.ETH_BASE, availableEthWei),
                        usdcBalance = AssetAmount(AssetId.USDC_BASE, availableUsdcUnits),
                        feeQuote = feeQuote,
                        prices = null,
                        usdcFeeQuote = usdcReferenceFeeQuote,
                        sendKind = kind
                    )
                    if (evaluation.blockReason != null) {
                        return@withLock mapBlockedEvaluation(evaluation.blockReason)
                    }

                    ensureOperationCurrent(opGen, fromAddress)
                    val signRequest = buildSignRequest(
                        asset = amount.asset,
                        recipient = cleanTo,
                        amountUnits = amount.units,
                        expectedFrom = fromAddress,
                        nonce = chosenNonce,
                        maxPriorityFeePerGas = feeQuote.maxPriorityFeePerGas,
                        maxFeePerGas = feeQuote.maxFeePerGas,
                        gasLimit = feeQuote.gasLimit,
                        l1FeeCeilingWei = feeQuote.l1FeeCeilingWei
                    )
                    val signResult = signWithScopedSeed(signRequest)
                        ?: return@withLock BaseSendOutcome.Failed(
                            reason = BaseSendFailureReason.WALLET_UNAVAILABLE,
                            message = "Base signing key is unavailable"
                        )
                    val signed = when (signResult) {
                        is BaseSignResult.Signed -> signResult
                        is BaseSignResult.Refused -> {
                            val isFeesTooHigh = signResult.reason == BaseSignRefusal.FEES_TOO_HIGH
                            return@withLock BaseSendOutcome.Failed(
                                reason = if (isFeesTooHigh) {
                                    BaseSendFailureReason.FEES_TOO_HIGH
                                } else {
                                    BaseSendFailureReason.SIGNING_REFUSED
                                },
                                message = if (isFeesTooHigh) {
                                    BaseConstants.FEES_TOO_HIGH_MESSAGE
                                } else {
                                    "Transaction signing refused: ${signResult.reason.name}"
                                },
                                signRefusal = signResult.reason
                            )
                        }
                    }

                    val createdAt = nowMs()
                    val submittingRecord = BasePaymentRecord(
                        txHash = signed.txHash,
                        chainId = BaseConstants.CHAIN_ID,
                        asset = amount.asset,
                        kind = kind,
                        nonce = signed.nonce,
                        rawTxHex = BaseRpcClient.encodeHexData(signed.rawTx),
                        fromAddr = signed.from,
                        toAddr = cleanTo,
                        amountUnits = amount.units,
                        gasLimit = feeQuote.gasLimit,
                        maxFeePerGas = feeQuote.maxFeePerGas,
                        maxPriorityFeePerGas = feeQuote.maxPriorityFeePerGas,
                        l1FeeCeilingWei = feeQuote.l1FeeCeilingWei,
                        maxFeeWei = signed.totalFeeCeilingWei,
                        status = BasePaymentStatus.SUBMITTING,
                        statusDetail = null,
                        replacedByTxHash = null,
                        peerPubkey = peerPubkey,
                        postId = postId,
                        feeSpent = false,
                        unknownSinceMs = null,
                        rebroadcastCount = 0,
                        belowBaseFeeSinceMs = null,
                        createdAtMs = createdAt,
                        updatedAtMs = createdAt
                    )
                    val persistedSubmitting = withWriteGuard(opGen, fromAddress) {
                        val created = ledger.createSubmitting(submittingRecord)
                        refreshInMemorySnapshotLocked(fromAddress)
                        created
                    }
                    inFlightRecord = persistedSubmitting

                    ensureOperationCurrent(opGen, fromAddress)
                    broadcastAttempted = true
                    val sendResult = rpc.sendRawTransaction(signed.rawTx)

                    if (attempt == 0 &&
                        sendResult is BaseSendRawTxResult.Rejected &&
                        sendResult.reason == BaseTxRejectionReason.NONCE_TOO_LOW &&
                        sendResult.nonceConsumed == true
                    ) {
                        when (val retryCheck = evaluateImmediateNonceRetryLocked(persistedSubmitting, opGen)) {
                            is NonceTooLowRetryCheck.MinedSelf -> {
                                sendOutcome = resolveMinedSendOutcomeLocked(
                                    record = persistedSubmitting,
                                    receipt = retryCheck.receipt,
                                    opGen = opGen
                                )
                                break
                            }

                            is NonceTooLowRetryCheck.RetryAt -> {
                                withWriteGuard(opGen, fromAddress) {
                                    ledger.transition(persistedSubmitting.txHash, BasePaymentStatus.FAILED) {
                                        it.copy(
                                            status = BasePaymentStatus.FAILED,
                                            statusDetail = NONCE_TOO_LOW_RETRIED_DETAIL,
                                            feeSpent = false,
                                            updatedAtMs = nowMs()
                                        )
                                    }
                                    refreshInMemorySnapshotLocked(fromAddress)
                                }
                                inFlightRecord = null
                                broadcastAttempted = false
                                chosenNonce = retryCheck.nextNonce
                                openRows = retryCheck.openRowsExcludingFailed
                                continue
                            }

                            NonceTooLowRetryCheck.FallbackToExisting -> {
                                sendOutcome = resolveNonceTooLowAfterSendLocked(
                                    record = persistedSubmitting,
                                    opGen = opGen,
                                    rpcDetail = sendResult.rpcErrorMessage
                                )
                                break
                            }
                        }
                    }

                    sendOutcome = handleBroadcastResultLocked(
                        signedTxHash = signed.txHash,
                        persistedSubmitting = persistedSubmitting,
                        sendResult = sendResult,
                        opGen = opGen
                    )
                    break
                }
                checkNotNull(sendOutcome) { "Send attempt completed without outcome" }
            } catch (w: WipedCancellationException) {
                val rec = inFlightRecord
                if (broadcastAttempted && rec != null) {
                    BaseSendOutcome.Checking(
                        record = rec.copy(statusDetail = "Wallet wiped"),
                        message = SENDING_CHECKING_MESSAGE,
                        cause = w
                    )
                } else {
                    BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.WIPED,
                        message = "Wallet wiped"
                    )
                }
            } catch (closed: BaseDatabaseClosedException) {
                val rec = inFlightRecord
                if (broadcastAttempted && rec != null) {
                    BaseSendOutcome.Checking(
                        record = rec.copy(statusDetail = "Wallet wiped"),
                        message = SENDING_CHECKING_MESSAGE,
                        cause = closed
                    )
                } else {
                    BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.WIPED,
                        message = "Wallet wiped"
                    )
                }
            } catch (ce: CancellationException) {
                val rec = inFlightRecord
                if (broadcastAttempted && rec != null && ce !is WipedCancellationException) {
                    markMaybeBroadcastAfterCancel(opGen, fromAddress, rec.txHash)
                }
                throw ce
            } catch (e: BaseLedgerDuplicateTxException) {
                val rec = inFlightRecord
                if (broadcastAttempted && rec != null) {
                    BaseSendOutcome.Checking(rec, SENDING_CHECKING_MESSAGE, e)
                } else {
                    BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.DUPLICATE_PAYMENT,
                        message = DUPLICATE_PAYMENT_MESSAGE,
                        record = e.existing
                    )
                }
            } catch (e: BaseLedgerNonceConflictException) {
                val rec = inFlightRecord
                if (broadcastAttempted && rec != null) {
                    BaseSendOutcome.Checking(rec, SENDING_CHECKING_MESSAGE, e)
                } else {
                    BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.PREVIOUS_PAYMENT_PENDING,
                        message = PREVIOUS_PAYMENT_PENDING_MESSAGE
                    )
                }
            } catch (e: BaseRpcException) {
                val rec = inFlightRecord
                if (broadcastAttempted && rec != null) {
                    val updated = runCatching {
                        withWriteGuard(opGen, fromAddress) {
                            val transitioned = ledger.transition(rec.txHash, BasePaymentStatus.SUBMITTING) {
                                it.copy(
                                    statusDetail = (e.message ?: "RPC error during broadcast").take(300),
                                    everBroadcast = true,
                                    updatedAtMs = nowMs()
                                )
                            }
                            refreshInMemorySnapshotLocked(fromAddress)
                            transitioned
                        }
                    }.getOrDefault(rec)
                    BaseSendOutcome.Checking(updated, SENDING_CHECKING_MESSAGE, e)
                } else {
                    BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.RPC_UNAVAILABLE,
                        message = e.message ?: "Base RPC unavailable"
                    )
                }
            } catch (e: Exception) {
                val rec = inFlightRecord
                if (broadcastAttempted && rec != null) {
                    BaseSendOutcome.Checking(rec, SENDING_CHECKING_MESSAGE, e)
                } else {
                    BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.LEDGER_ERROR,
                        message = e.message ?: "Unable to record payment"
                    )
                }
            }
        }

        if (outcome is BaseSendOutcome.Confirmed ||
            outcome is BaseSendOutcome.Pending ||
            (outcome is BaseSendOutcome.Checking &&
                outcome.cause !is WipedCancellationException &&
                outcome.cause !is BaseDatabaseClosedException)
        ) {
            onPaymentActivity()
        }
        return outcome
    }

    suspend fun cancelPayment(txHash: String): BaseSendOutcome {
        val outcome = sendMutex.withLock {
            val (opGen, fromAddress) = synchronized(writeLock) {
                wipeGeneration.get() to currentWalletAddress()
            }
            if (fromAddress == null) {
                return@withLock BaseSendOutcome.Failed(
                    reason = BaseSendFailureReason.WALLET_UNAVAILABLE,
                    message = "Base wallet is unavailable"
                )
            }

            val cleanTargetHash = BaseRpcClient.parseStrictHash32(txHash)
                ?: return@withLock BaseSendOutcome.Failed(
                    reason = BaseSendFailureReason.CANNOT_CANCEL,
                    message = BaseCancelPolicy.PAYMENT_NOT_FOUND_MESSAGE
                )

            var inFlightRecord: BasePaymentRecord? = null
            var broadcastAttempted = false

            try {
                val preCheckError = withWriteGuard(opGen, fromAddress) {
                    val row = ledger.getByTxHash(cleanTargetHash)
                        ?: return@withWriteGuard BaseCancelPolicy.PAYMENT_NOT_FOUND_MESSAGE
                    val siblings = ledger.getPaymentsForNonce(row.fromAddr, row.nonce)
                    evaluateLocalCancelLocked(row, fromAddress, siblings)
                }
                if (preCheckError != null) {
                    return@withLock BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.CANNOT_CANCEL,
                        message = preCheckError
                    )
                }

                val resolveSummary = resolveOpenRowsLocked(
                    address = fromAddress,
                    opGen = opGen,
                    failOnRpcError = true,
                    suppressRebroadcastAndBump = true
                )
                if (resolveSummary.hadStateChange) {
                    reloadBalancesAfterResolutionLocked(opGen, fromAddress)
                }

                val (target, siblingsAtNonce, postResolveError) = withWriteGuard(opGen, fromAddress) {
                    val row = ledger.getByTxHash(cleanTargetHash)
                    if (row == null) {
                        Triple(null, emptyList(), BaseCancelPolicy.PAYMENT_NOT_FOUND_MESSAGE)
                    } else {
                        val siblings = ledger.getPaymentsForNonce(row.fromAddr, row.nonce)
                        Triple(row, siblings, evaluateLocalCancelLocked(row, fromAddress, siblings))
                    }
                }
                if (postResolveError != null || target == null) {
                    return@withLock BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.CANNOT_CANCEL,
                        message = postResolveError ?: BaseCancelPolicy.PAYMENT_NOT_FOUND_MESSAGE
                    )
                }

                ensureOperationCurrent(opGen, fromAddress)
                val latestNonce = rpc.nonce(fromAddress, BaseBlockTag.LATEST)
                ensureOperationCurrent(opGen, fromAddress)
                if (latestNonce > target.nonce) {
                    return@withLock BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.CANNOT_CANCEL,
                        message = BaseCancelPolicy.NONCE_ALREADY_USED_MESSAGE
                    )
                }

                val cancelGasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT
                val cancelFeeQuote = try {
                    computeCancelFeeQuote(
                        target = target,
                        siblingsAtNonce = siblingsAtNonce,
                        fromAddress = fromAddress,
                        opGen = opGen
                    )
                } catch (w: WipedCancellationException) {
                    throw w
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: BaseRpcException) {
                    ensureOperationCurrent(opGen, fromAddress)
                    return@withLock BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.FEE_QUOTE_UNAVAILABLE,
                        message = e.message?.ifBlank { null } ?: "Unable to estimate network fee"
                    )
                } catch (e: IllegalArgumentException) {
                    ensureOperationCurrent(opGen, fromAddress)
                    return@withLock BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.FEE_QUOTE_UNAVAILABLE,
                        message = e.message?.ifBlank { null } ?: "Unable to estimate network fee"
                    )
                }

                val cancelPriority = cancelFeeQuote.maxPriorityFeePerGas
                val cancelMaxFee = cancelFeeQuote.maxFeePerGas
                val l1FeeCeilingWei = cancelFeeQuote.l1FeeCeilingWei
                val totalFeeCeilingWei = cancelFeeQuote.totalCeilingWei
                if (cancelFeeQuote.overLimit) {
                    return@withLock BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.FEES_TOO_HIGH,
                        message = BaseConstants.FEES_TOO_HIGH_MESSAGE
                    )
                }

                ensureOperationCurrent(opGen, fromAddress)
                val confirmedEthWei = rpc.ethBalance(fromAddress)
                ensureOperationCurrent(opGen, fromAddress)
                val confirmedUsdcUnits = try {
                    rpc.usdcBalance(fromAddress)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: BaseRpcException) {
                    null
                }
                ensureOperationCurrent(opGen, fromAddress)
                val openRows = withWriteGuard(opGen, fromAddress) {
                    if (confirmedUsdcUnits != null) {
                        updateCachedBalancesLocked(fromAddress, confirmedEthWei, confirmedUsdcUnits, nowMs())
                        refreshInMemorySnapshotLocked(fromAddress)
                    }
                    ledger.getOpenPaymentsForAddress(fromAddress)
                }
                val pending = BasePaymentLedger.pendingCommitments(openRows)
                val availableEthWei = confirmedEthWei.subtract(pending.totalPendingEthWei).max(BigInteger.ZERO)
                if (availableEthWei < totalFeeCeilingWei) {
                    return@withLock BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.INSUFFICIENT_ETH_FOR_FEE,
                        message = "Insufficient ETH for network fee"
                    )
                }

                ensureOperationCurrent(opGen, fromAddress)
                val signRequest = buildSignRequest(
                    asset = AssetId.ETH_BASE,
                    recipient = fromAddress,
                    amountUnits = BigInteger.ZERO,
                    expectedFrom = fromAddress,
                    nonce = target.nonce,
                    maxPriorityFeePerGas = cancelPriority,
                    maxFeePerGas = cancelMaxFee,
                    gasLimit = cancelGasLimit,
                    l1FeeCeilingWei = l1FeeCeilingWei,
                    isCancel = true
                )
                val signResult = signWithScopedSeed(signRequest)
                    ?: return@withLock BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.WALLET_UNAVAILABLE,
                        message = "Base signing key is unavailable"
                    )
                val signed = when (signResult) {
                    is BaseSignResult.Signed -> signResult
                    is BaseSignResult.Refused -> {
                        val isFeesTooHigh = signResult.reason == BaseSignRefusal.FEES_TOO_HIGH
                        return@withLock BaseSendOutcome.Failed(
                            reason = if (isFeesTooHigh) {
                                BaseSendFailureReason.FEES_TOO_HIGH
                            } else {
                                BaseSendFailureReason.SIGNING_REFUSED
                            },
                            message = if (isFeesTooHigh) {
                                BaseConstants.FEES_TOO_HIGH_MESSAGE
                            } else {
                                "Transaction signing refused: ${signResult.reason.name}"
                            },
                            signRefusal = signResult.reason
                        )
                    }
                }

                val createdAt = nowMs()
                val submittingCancel = BasePaymentRecord(
                    txHash = signed.txHash,
                    chainId = BaseConstants.CHAIN_ID,
                    asset = AssetId.ETH_BASE,
                    kind = BaseSendKind.CANCEL,
                    nonce = signed.nonce,
                    rawTxHex = BaseRpcClient.encodeHexData(signed.rawTx),
                    fromAddr = signed.from,
                    toAddr = signed.from,
                    amountUnits = BigInteger.ZERO,
                    gasLimit = cancelGasLimit,
                    maxFeePerGas = cancelMaxFee,
                    maxPriorityFeePerGas = cancelPriority,
                    l1FeeCeilingWei = l1FeeCeilingWei,
                    maxFeeWei = signed.totalFeeCeilingWei,
                    status = BasePaymentStatus.SUBMITTING,
                    statusDetail = null,
                    replacedByTxHash = null,
                    peerPubkey = null,
                    postId = null,
                    feeSpent = false,
                    unknownSinceMs = null,
                    rebroadcastCount = 0,
                    belowBaseFeeSinceMs = null,
                    createdAtMs = createdAt,
                    updatedAtMs = createdAt,
                    everBroadcast = false,
                    cancelOfTxHash = target.txHash
                )
                val persistedCancel = withWriteGuard(opGen, fromAddress) {
                    val created = ledger.createSubmitting(submittingCancel)
                    refreshInMemorySnapshotLocked(fromAddress)
                    created
                }
                inFlightRecord = persistedCancel

                ensureOperationCurrent(opGen, fromAddress)
                broadcastAttempted = true
                val sendResult = rpc.sendRawTransaction(signed.rawTx)
                handleBroadcastResultLocked(
                    signedTxHash = signed.txHash,
                    persistedSubmitting = persistedCancel,
                    sendResult = sendResult,
                    opGen = opGen
                )
            } catch (_: WipedCancellationException) {
                BaseSendOutcome.Failed(
                    reason = BaseSendFailureReason.WIPED,
                    message = "Wallet wiped"
                )
            } catch (_: BaseDatabaseClosedException) {
                BaseSendOutcome.Failed(
                    reason = BaseSendFailureReason.WIPED,
                    message = "Wallet wiped"
                )
            } catch (ce: CancellationException) {
                val rec = inFlightRecord
                if (broadcastAttempted && rec != null && ce !is WipedCancellationException) {
                    markMaybeBroadcastAfterCancel(opGen, fromAddress, rec.txHash)
                }
                throw ce
            } catch (e: BaseLedgerDuplicateTxException) {
                val rec = inFlightRecord
                if (broadcastAttempted && rec != null) {
                    BaseSendOutcome.Checking(rec, SENDING_CHECKING_MESSAGE, e)
                } else {
                    BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.DUPLICATE_PAYMENT,
                        message = DUPLICATE_PAYMENT_MESSAGE,
                        record = e.existing
                    )
                }
            } catch (e: BaseLedgerNonceConflictException) {
                val rec = inFlightRecord
                if (broadcastAttempted && rec != null) {
                    BaseSendOutcome.Checking(rec, SENDING_CHECKING_MESSAGE, e)
                } else {
                    BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.CANNOT_CANCEL,
                        message = BaseCancelPolicy.CANCEL_ALREADY_OPEN_MESSAGE
                    )
                }
            } catch (e: BaseRpcException) {
                val rec = inFlightRecord
                if (!synchronized(writeLock) { isOperationCurrent(opGen, fromAddress) }) {
                    BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.WIPED,
                        message = "Wallet wiped"
                    )
                } else if (broadcastAttempted && rec != null) {
                    val updated = try {
                        withWriteGuard(opGen, fromAddress) {
                            val transitioned = ledger.transition(rec.txHash, BasePaymentStatus.SUBMITTING) {
                                it.copy(
                                    statusDetail = (e.message ?: "RPC error during broadcast").take(300),
                                    everBroadcast = true,
                                    updatedAtMs = nowMs()
                                )
                            }
                            refreshInMemorySnapshotLocked(fromAddress)
                            transitioned
                        }
                    } catch (_: WipedCancellationException) {
                        return@withLock BaseSendOutcome.Failed(
                            reason = BaseSendFailureReason.WIPED,
                            message = "Wallet wiped"
                        )
                    } catch (_: BaseDatabaseClosedException) {
                        return@withLock BaseSendOutcome.Failed(
                            reason = BaseSendFailureReason.WIPED,
                            message = "Wallet wiped"
                        )
                    } catch (_: Exception) {
                        rec
                    }
                    BaseSendOutcome.Checking(updated, SENDING_CHECKING_MESSAGE, e)
                } else {
                    BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.RPC_UNAVAILABLE,
                        message = e.message ?: "Base RPC unavailable"
                    )
                }
            } catch (e: Exception) {
                val rec = inFlightRecord
                if (!synchronized(writeLock) { isOperationCurrent(opGen, fromAddress) }) {
                    BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.WIPED,
                        message = "Wallet wiped"
                    )
                } else if (broadcastAttempted && rec != null) {
                    BaseSendOutcome.Checking(rec, SENDING_CHECKING_MESSAGE, e)
                } else {
                    BaseSendOutcome.Failed(
                        reason = BaseSendFailureReason.LEDGER_ERROR,
                        message = e.message ?: "Unable to record cancel payment"
                    )
                }
            }
        }

        if (outcome is BaseSendOutcome.Confirmed ||
            outcome is BaseSendOutcome.Pending ||
            (outcome is BaseSendOutcome.Checking &&
                outcome.cause !is WipedCancellationException &&
                outcome.cause !is BaseDatabaseClosedException)
        ) {
            onPaymentActivity()
        }
        return outcome
    }

    internal suspend fun reloadFromDisk(purgeOtherAddresses: Boolean = false) {
        val dbGenAtEntry = BaseDatabase.currentWipeGeneration()
        val reloadGen = synchronized(writeLock) {
            if (db.isClosedForWipe) {
                resetMemoryStateLocked()
                null
            } else {
                wipeGeneration.incrementAndGet()
            }
        } ?: return
        sendMutex.withLock {
            synchronized(writeLock) {
                if (db.isClosedForWipe) {
                    resetMemoryStateLocked()
                    return@synchronized
                }
                if (wipeGeneration.get() != reloadGen ||
                    BaseDatabase.currentWipeGeneration() != dbGenAtEntry
                ) {
                    return@synchronized
                }
                wipeGeneration.incrementAndGet()
                clearBalanceCacheLocked()
                if (purgeOtherAddresses) {
                    val keepAddr = currentWalletAddress()
                    if (keepAddr != null) {
                        if (!db.isClosedOrAbsent()) {
                            try {
                                ledger.purgeOtherAddresses(keepAddr)
                            } catch (_: BaseDatabaseClosedException) {
                                resetMemoryStateLocked()
                                return@synchronized
                            }
                        }
                    } else if (walletConfirmedAbsent()) {
                        if (!db.isClosedOrAbsent()) {
                            try {
                                ledger.wipeAll()
                            } catch (_: BaseDatabaseClosedException) {
                                resetMemoryStateLocked()
                                return@synchronized
                            }
                        }
                    }
                }
                loadSnapshotFromDiskLocked(resetBalanceCache = true)
            }
        }
    }

    internal suspend fun wipe(
        lockTimeoutMs: Long = WIPE_LOCK_TIMEOUT_MS,
        deleteDatabase: (() -> Boolean)? = null,
        wipeDbRowsBeforeDelete: Boolean = true
    ): Boolean {
        synchronized(writeLock) {
            wipeGeneration.incrementAndGet()
        }
        val lockedResult = withTimeoutOrNull(lockTimeoutMs) {
            sendMutex.withLock {
                performWipeLocked(deleteDatabase, wipeDbRowsBeforeDelete)
            }
        }
        return lockedResult ?: performWipeLocked(deleteDatabase, wipeDbRowsBeforeDelete)
    }

    internal fun forceResetForTests() {
        synchronized(writeLock) {
            wipeGeneration.incrementAndGet()
            resetMemoryStateLocked()
        }
    }

    private fun performWipeLocked(
        deleteDatabase: (() -> Boolean)?,
        wipeDbRowsBeforeDelete: Boolean = true
    ): Boolean =
        synchronized(writeLock) {
            wipeGeneration.incrementAndGet()
            resetMemoryStateLocked()
            if (deleteDatabase != null) {
                if (wipeDbRowsBeforeDelete && !db.isClosedOrAbsent()) {
                    runCatching { db.wipeAll() }
                }
                runCatching { db.closeForWipe() }
                deleteDatabase()
            } else {
                if (!db.isClosedOrAbsent()) {
                    runCatching { db.wipeAll() }
                }
                true
            }
        }

    private fun resetMemoryStateLocked() {
        clearBalanceCacheLocked()
        _state.value = BaseWalletSnapshot()
    }

    private fun clearBalanceCacheLocked() {
        cachedBalanceAddress = null
        cachedConfirmedEthWei = BigInteger.ZERO
        cachedConfirmedUsdcUnits = BigInteger.ZERO
        cachedBalancesUpdatedAtMs = 0L
    }

    private fun updateCachedBalancesLocked(
        address: String,
        confirmedEthWei: BigInteger,
        confirmedUsdcUnits: BigInteger,
        updatedAtMs: Long
    ) {
        cachedBalanceAddress = address
        cachedConfirmedEthWei = confirmedEthWei
        cachedConfirmedUsdcUnits = confirmedUsdcUnits
        cachedBalancesUpdatedAtMs = updatedAtMs
    }

    private fun refreshInMemorySnapshotLocked(
        address: String,
        isRefreshing: Boolean = _state.value.isRefreshing,
        lastError: String? = _state.value.lastError
    ): BaseWalletSnapshot {
        val allPayments = ledger.getPaymentsForAddress(address)
        val previous = _state.value
        if (previous.address.equals(address, ignoreCase = true)) {
            val nowOpen = allPayments.filter { it.status.isOpen }.map { it.txHash }.toSet()
            if (previous.payments.any { it.status.isOpen && it.txHash !in nowOpen }) {
                clearBalanceCacheLocked()
            }
        }
        val pending = BasePaymentLedger.pendingCommitments(allPayments)
        val sameCachedAddress = cachedBalanceAddress.equals(address, ignoreCase = true)
        val snapshot = BaseWalletSnapshot(
            address = address,
            confirmedEthWei = if (sameCachedAddress) cachedConfirmedEthWei else BigInteger.ZERO,
            confirmedUsdcUnits = if (sameCachedAddress) cachedConfirmedUsdcUnits else BigInteger.ZERO,
            pendingEthPrincipalWei = pending.pendingEthPrincipalWei,
            pendingEthFeeWei = pending.pendingEthFeeWei,
            pendingUsdcUnits = pending.pendingUsdcUnits,
            payments = allPayments,
            balancesUpdatedAtMs = if (sameCachedAddress) cachedBalancesUpdatedAtMs else 0L,
            isRefreshing = isRefreshing,
            lastError = lastError
        )
        _state.value = snapshot
        return snapshot
    }

    private suspend fun reloadBalancesAfterResolutionLocked(
        opGen: Long,
        address: String
    ) {
        try {
            ensureOperationCurrent(opGen, address)
            val eth = rpc.ethBalance(address)
            ensureOperationCurrent(opGen, address)
            val usdc = rpc.usdcBalance(address)
            ensureOperationCurrent(opGen, address)
            withWriteGuard(opGen, address) {
                updateCachedBalancesLocked(address, eth, usdc, nowMs())
                refreshInMemorySnapshotLocked(address)
            }
        } catch (w: WipedCancellationException) {
            throw w
        } catch (ce: CancellationException) {
            throw ce
        } catch (closed: BaseDatabaseClosedException) {
            throw closed
        } catch (_: Exception) {
            withWriteGuard(opGen, address) {
                clearBalanceCacheLocked()
                refreshInMemorySnapshotLocked(address)
            }
        }
    }

    private suspend fun resolveOpenRowsLocked(
        address: String,
        opGen: Long,
        failOnRpcError: Boolean,
        suppressRebroadcastAndBump: Boolean = false
    ): ResolvePassSummary {
        val (initialOpen, initialDropped) = withWriteGuard(opGen, address) {
            ledger.getOpenPaymentsForAddress(address) to
                ledger.getUnresolvedDroppedPaymentsForAddress(address)
        }
        if (initialOpen.isEmpty() && initialDropped.isEmpty()) {
            return ResolvePassSummary(hadOpenRows = false, hadStateChange = false, lastRpcError = null)
        }

        val sortedNonces = initialOpen.map { it.nonce }.distinct().sorted()
        var cachedBaseFee: BigInteger? = null
        var cachedPriorityFee: BigInteger? = null
        var lastRpcError: BaseRpcException? = null
        var hadStateChange = false

        for (nonce in sortedNonces) {
            val (siblings, droppedAtNonce) = withWriteGuard(opGen, address) {
                ledger.getOpenPaymentsForAddress(address).filter { it.nonce == nonce } to
                    ledger.getUnresolvedDroppedPaymentsForAddress(address).filter { it.nonce == nonce }
            }
            if (siblings.isEmpty()) continue

            try {
                val receiptOrder = orderSiblingsTipFirst(siblings) + droppedAtNonce
                if (resolveReceiptForSiblingsLocked(address, receiptOrder, opGen)) {
                    hadStateChange = true
                    continue
                }

                var activeTip = selectActiveTip(siblings)
                ensureOperationCurrent(opGen, address)
                val knownTx = rpc.transactionByHash(activeTip.txHash)
                ensureOperationCurrent(opGen, address)

                var eligibleForFeeBump = false
                if (knownTx != null && knownTx.hash.equals(activeTip.txHash, ignoreCase = true)) {
                    activeTip = withWriteGuard(opGen, address) {
                        val now = nowMs()
                        ledger.clearNoncePassedObservation(address, nonce, updatedAtMs = now)
                        val updated = ledger.transition(activeTip.txHash, BasePaymentStatus.PENDING) {
                            it.copy(
                                statusDetail = null,
                                unknownSinceMs = null,
                                everBroadcast = true,
                                noncePassedSinceMs = null,
                                noncePassedChecks = 0,
                                updatedAtMs = now
                            )
                        }
                        refreshInMemorySnapshotLocked(address)
                        updated
                    }
                    eligibleForFeeBump = true
                } else {
                    val latestNonce = rpc.nonce(address, BaseBlockTag.LATEST)
                    ensureOperationCurrent(opGen, address)

                    if (latestNonce > nonce) {
                        if (resolveReceiptForSiblingsLocked(address, receiptOrder, opGen)) {
                            hadStateChange = true
                            continue
                        }
                        val replaced = recordNoncePassedObservationLocked(address, nonce, opGen)
                        if (replaced) {
                            hadStateChange = true
                        }
                        continue
                    }

                    if (siblings.any { it.noncePassedSinceMs != null || it.noncePassedChecks > 0 }) {
                        activeTip = withWriteGuard(opGen, address) {
                            val cleared = ledger.clearNoncePassedObservation(address, nonce, updatedAtMs = nowMs())
                            refreshInMemorySnapshotLocked(address)
                            cleared.firstOrNull { it.txHash == activeTip.txHash } ?: activeTip
                        }
                    }

                    if (suppressRebroadcastAndBump) {
                        continue
                    }

                    val checkNow = nowMs()
                    val unknownSince = activeTip.unknownSinceMs ?: checkNow
                    val rebroadcastResult = try {
                        rpc.sendRawTransaction(activeTip.rawTxBytes())
                    } catch (ce: CancellationException) {
                        if (ce !is WipedCancellationException) {
                            markMaybeBroadcastAfterCancel(opGen, address, activeTip.txHash)
                        }
                        throw ce
                    } catch (e: BaseRpcException) {
                        runCatching {
                            withWriteGuard(opGen, address) {
                                ledger.transition(activeTip.txHash, activeTip.status) {
                                    it.copy(
                                        statusDetail = (e.message ?: "RPC error during rebroadcast").take(300),
                                        everBroadcast = true,
                                        unknownSinceMs = unknownSince,
                                        rebroadcastCount = it.rebroadcastCount + 1,
                                        updatedAtMs = checkNow
                                    )
                                }
                                refreshInMemorySnapshotLocked(address)
                            }
                        }
                        throw e
                    }
                    ensureOperationCurrent(opGen, address)

                    when (rebroadcastResult) {
                        is BaseSendRawTxResult.Accepted,
                        is BaseSendRawTxResult.AlreadyKnown -> {
                            val returnedHash = requireNotNull(acceptedTxHash(rebroadcastResult))
                            if (returnedHash.equals(activeTip.txHash, ignoreCase = true)) {
                                activeTip = withWriteGuard(opGen, address) {
                                    val updated = ledger.transition(activeTip.txHash, BasePaymentStatus.PENDING) {
                                        it.copy(
                                            statusDetail = null,
                                            unknownSinceMs = null,
                                            everBroadcast = true,
                                            rebroadcastCount = it.rebroadcastCount + 1,
                                            updatedAtMs = nowMs()
                                        )
                                    }
                                    refreshInMemorySnapshotLocked(address)
                                    updated
                                }
                                eligibleForFeeBump = true
                            } else {
                                activeTip = withWriteGuard(opGen, address) {
                                    val updated = ledger.transition(activeTip.txHash, activeTip.status) {
                                        it.copy(
                                            statusDetail = "RPC returned mismatched transaction hash",
                                            everBroadcast = true,
                                            unknownSinceMs = unknownSince,
                                            rebroadcastCount = it.rebroadcastCount + 1,
                                            updatedAtMs = nowMs()
                                        )
                                    }
                                    refreshInMemorySnapshotLocked(address)
                                    updated
                                }
                            }
                        }

                        is BaseSendRawTxResult.Rejected -> {
                            when (rebroadcastResult.nonceConsumed) {
                                true -> {
                                    if (resolveReceiptForSiblingsLocked(address, receiptOrder, opGen)) {
                                        hadStateChange = true
                                        continue
                                    }
                                    val refreshedLatest = rpc.nonce(address, BaseBlockTag.LATEST)
                                    ensureOperationCurrent(opGen, address)
                                    if (refreshedLatest > nonce) {
                                        if (resolveReceiptForSiblingsLocked(address, receiptOrder, opGen)) {
                                            hadStateChange = true
                                            continue
                                        }
                                        val replaced = recordNoncePassedObservationLocked(address, nonce, opGen)
                                        if (replaced) {
                                            hadStateChange = true
                                        }
                                        continue
                                    } else {
                                        withWriteGuard(opGen, address) {
                                            ledger.transition(activeTip.txHash, activeTip.status) {
                                                it.copy(
                                                    statusDetail = rebroadcastResult.rpcErrorMessage.take(300),
                                                    unknownSinceMs = unknownSince,
                                                    rebroadcastCount = it.rebroadcastCount + 1,
                                                    updatedAtMs = nowMs()
                                                )
                                            }
                                            refreshInMemorySnapshotLocked(address)
                                        }
                                    }
                                }

                                false -> {
                                    val nextCount = activeTip.rebroadcastCount + 1
                                    val rpcDetail = rebroadcastResult.rpcErrorMessage
                                        .ifBlank { rebroadcastResult.reason.name }
                                    val detail = if (rebroadcastResult.reason == BaseTxRejectionReason.INSUFFICIENT_FUNDS) {
                                        "$NOT_ENOUGH_ETH_TO_FINISH_DETAIL: $rpcDetail"
                                    } else {
                                        rpcDetail
                                    }.take(300)
                                    val elapsedUnknown = checkNow - unknownSince
                                    val wasEverBroadcast = siblings.any {
                                        it.status == BasePaymentStatus.PENDING || it.everBroadcast
                                    } || activeTip.status == BasePaymentStatus.PENDING || activeTip.everBroadcast
                                    val canDrop = !wasEverBroadcast &&
                                        rebroadcastResult.reason != BaseTxRejectionReason.FEE_CAP_BELOW_BASE_FEE &&
                                        elapsedUnknown >= UNKNOWN_DROP_AGE_MS &&
                                        nextCount >= MIN_REBROADCASTS_BEFORE_DROP
                                    if (canDrop) {
                                        withWriteGuard(opGen, address) {
                                            ledger.markDropped(
                                                droppedTxHash = activeTip.txHash,
                                                statusDetail = detail,
                                                rebroadcastCount = nextCount,
                                                updatedAtMs = checkNow
                                            )
                                            refreshInMemorySnapshotLocked(address)
                                        }
                                        hadStateChange = true
                                        continue
                                    } else {
                                        activeTip = withWriteGuard(opGen, address) {
                                            val updated = ledger.transition(activeTip.txHash, activeTip.status) {
                                                it.copy(
                                                    statusDetail = detail,
                                                    unknownSinceMs = unknownSince,
                                                    rebroadcastCount = nextCount,
                                                    updatedAtMs = checkNow
                                                )
                                            }
                                            refreshInMemorySnapshotLocked(address)
                                            updated
                                        }
                                        if (rebroadcastResult.reason == BaseTxRejectionReason.FEE_CAP_BELOW_BASE_FEE) {
                                            eligibleForFeeBump = true
                                        }
                                    }
                                }

                                null -> {
                                    val detail = rebroadcastResult.rpcErrorMessage
                                        .ifBlank { rebroadcastResult.reason.name }
                                        .take(300)
                                    val bumpOnUnderpriced =
                                        rebroadcastResult.reason == BaseTxRejectionReason.REPLACEMENT_UNDERPRICED &&
                                            (siblings.size > 1 ||
                                                activeTip.kind == BaseSendKind.CANCEL ||
                                                activeTip.underpricedMaxFeePerGas != null)
                                    activeTip = withWriteGuard(opGen, address) {
                                        val updated = ledger.transition(activeTip.txHash, activeTip.status) {
                                            val nextUnderpricedMax = if (bumpOnUnderpriced) {
                                                (it.underpricedMaxFeePerGas ?: BigInteger.ZERO).max(it.maxFeePerGas)
                                            } else {
                                                it.underpricedMaxFeePerGas
                                            }
                                            val nextUnderpricedPriority = if (bumpOnUnderpriced) {
                                                (it.underpricedPriorityFeePerGas ?: BigInteger.ZERO).max(it.maxPriorityFeePerGas)
                                            } else {
                                                it.underpricedPriorityFeePerGas
                                            }
                                            it.copy(
                                                statusDetail = detail,
                                                unknownSinceMs = unknownSince,
                                                rebroadcastCount = it.rebroadcastCount + 1,
                                                underpricedMaxFeePerGas = nextUnderpricedMax,
                                                underpricedPriorityFeePerGas = nextUnderpricedPriority,
                                                updatedAtMs = checkNow
                                            )
                                        }
                                        refreshInMemorySnapshotLocked(address)
                                        updated
                                    }
                                    if (bumpOnUnderpriced) {
                                        eligibleForFeeBump = true
                                    }
                                }
                            }
                        }

                        is BaseSendRawTxResult.Ambiguous -> {
                            withWriteGuard(opGen, address) {
                                ledger.transition(activeTip.txHash, activeTip.status) {
                                    it.copy(
                                        statusDetail = rebroadcastResult.cause.take(300),
                                        everBroadcast = true,
                                        unknownSinceMs = unknownSince,
                                        rebroadcastCount = it.rebroadcastCount + 1,
                                        updatedAtMs = checkNow
                                    )
                                }
                                refreshInMemorySnapshotLocked(address)
                            }
                        }
                    }
                }

                if (eligibleForFeeBump && !suppressRebroadcastAndBump) {
                    val baseFee = cachedBaseFee ?: rpc.baseFeePerGas().also { cachedBaseFee = it }
                    ensureOperationCurrent(opGen, address)
                    maybeFeeBumpStuckRowLocked(
                        address = address,
                        activeTip = activeTip,
                        currentBaseFee = baseFee,
                        priorityFeeProvider = {
                            cachedPriorityFee ?: rpc.maxPriorityFeePerGas().also { cachedPriorityFee = it }
                        },
                        opGen = opGen
                    )
                }
            } catch (w: WipedCancellationException) {
                throw w
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: BaseRpcException) {
                if (failOnRpcError) throw e
                lastRpcError = e
            }
        }

        val openNonceSet = sortedNonces.toSet()
        val standaloneDroppedByNonce = initialDropped
            .filter { it.nonce !in openNonceSet }
            .groupBy { it.nonce }
            .toSortedMap()
        for ((_, droppedGroup) in standaloneDroppedByNonce) {
            try {
                if (resolveReceiptForSiblingsLocked(address, droppedGroup, opGen)) {
                    hadStateChange = true
                }
            } catch (w: WipedCancellationException) {
                throw w
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: BaseRpcException) {
                if (failOnRpcError) throw e
                lastRpcError = e
            }
        }

        return ResolvePassSummary(
            hadOpenRows = initialOpen.isNotEmpty(),
            hadStateChange = hadStateChange,
            lastRpcError = lastRpcError
        )
    }

    private fun recordNoncePassedObservationLocked(
        address: String,
        nonce: BigInteger,
        opGen: Long
    ): Boolean = withWriteGuard(opGen, address) {
        val result = ledger.recordNoncePassedOrReplaceExternally(
            fromAddress = address,
            nonce = nonce,
            observedAtMs = nowMs(),
            minChecks = MIN_NONCE_PASSED_CHECKS_BEFORE_REPLACED,
            minGraceMs = NONCE_PASSED_GRACE_MS,
            waitingStatusDetail = CHECKING_NONCE_STATUS_DETAIL,
            replacedStatusDetail = EXTERNAL_REPLACEMENT_DETAIL
        )
        refreshInMemorySnapshotLocked(address)
        result.replaced
    }

    private suspend fun resolveReceiptForSiblingsLocked(
        address: String,
        siblings: List<BasePaymentRecord>,
        opGen: Long
    ): Boolean {
        for (row in siblings) {
            ensureOperationCurrent(opGen, address)
            val receipt = rpc.transactionReceipt(row.txHash)
            ensureOperationCurrent(opGen, address)
            if (receipt == null) continue
            if (!receipt.transactionHash.equals(row.txHash, ignoreCase = true)) continue

            val winningStatus = if (receipt.isSuccess) {
                BasePaymentStatus.CONFIRMED
            } else {
                BasePaymentStatus.FAILED
            }
            val detail = if (receipt.isSuccess) null else REVERTED_ON_CHAIN_DETAIL
            withWriteGuard(opGen, address) {
                ledger.resolveNonceWinner(
                    winningTxHash = row.txHash,
                    winningStatus = winningStatus,
                    feeSpent = true,
                    statusDetail = detail,
                    updatedAtMs = nowMs()
                )
                refreshInMemorySnapshotLocked(address)
            }
            return true
        }
        return false
    }

    private suspend fun maybeFeeBumpStuckRowLocked(
        address: String,
        activeTip: BasePaymentRecord,
        currentBaseFee: BigInteger,
        priorityFeeProvider: suspend () -> BigInteger,
        opGen: Long
    ) {
        val hadUnderpricedBump = activeTip.underpricedMaxFeePerGas != null ||
            activeTip.underpricedPriorityFeePerGas != null
        if (!hadUnderpricedBump && activeTip.maxFeePerGas >= currentBaseFee) {
            if (activeTip.belowBaseFeeSinceMs != null) {
                withWriteGuard(opGen, address) {
                    ledger.transition(activeTip.txHash, activeTip.status) {
                        it.copy(belowBaseFeeSinceMs = null, updatedAtMs = nowMs())
                    }
                    refreshInMemorySnapshotLocked(address)
                }
            }
            return
        }

        val now = nowMs()
        if (!hadUnderpricedBump) {
            val belowSince = activeTip.belowBaseFeeSinceMs
            if (belowSince == null) {
                withWriteGuard(opGen, address) {
                    ledger.transition(activeTip.txHash, activeTip.status) {
                        it.copy(belowBaseFeeSinceMs = now, updatedAtMs = now)
                    }
                    refreshInMemorySnapshotLocked(address)
                }
                return
            }
            if (now - belowSince < STUCK_BELOW_BASE_FEE_MS) {
                return
            }
        }

        val rpcPriority = priorityFeeProvider()
        ensureOperationCurrent(opGen, address)
        val basePriorityForBump = activeTip.maxPriorityFeePerGas
            .max(activeTip.underpricedPriorityFeePerGas ?: BigInteger.ZERO)
        val baseMaxFeeForBump = activeTip.maxFeePerGas
            .max(activeTip.underpricedMaxFeePerGas ?: BigInteger.ZERO)
        val minPriority = BasePaymentLedger.bumpFeeAtLeast10Percent(basePriorityForBump)
        val newPriority = rpcPriority.max(minPriority)
        val minMaxFee = BasePaymentLedger.bumpFeeAtLeast10Percent(baseMaxFeeForBump)
        val targetMaxFee = currentBaseFee
            .multiply(BigInteger.valueOf(BaseFeeModel.BASE_FEE_MULTIPLIER))
            .add(newPriority)
        val desiredMaxFee = targetMaxFee.max(minMaxFee).max(newPriority)
        val gasLimit = activeTip.gasLimit

        val unsignedCandidate = encodeUnsignedForRecord(
            record = activeTip,
            maxPriorityFeePerGas = newPriority,
            maxFeePerGas = desiredMaxFee
        )
        val initialL1Quote = try {
            fetchL1Fee(unsignedCandidate)
        } catch (_: BaseRpcJsonErrorException) {
            ensureOperationCurrent(opGen, address)
            return
        }
        ensureOperationCurrent(opGen, address)

        var effectiveMaxFee = desiredMaxFee
        var effectiveL1Ceiling = initialL1Quote.ceilingWei
        var effectiveTotalFeeCeiling = gasLimit.multiply(effectiveMaxFee).add(effectiveL1Ceiling)

        if (effectiveTotalFeeCeiling > BaseConstants.MAX_TOTAL_FEE_WEI) {
            val remainingForL2 = BaseConstants.MAX_TOTAL_FEE_WEI.subtract(effectiveL1Ceiling)
            val minEffectiveMaxFee = currentBaseFee.add(newPriority).max(minMaxFee).max(newPriority)
            if (remainingForL2 <= BigInteger.ZERO) {
                recordFeeBumpCeilingBlockedLocked(address, activeTip, opGen)
                return
            }
            val maxAffordablePerGas = remainingForL2.divide(gasLimit)
            if (maxAffordablePerGas < minEffectiveMaxFee) {
                recordFeeBumpCeilingBlockedLocked(address, activeTip, opGen)
                return
            }
            effectiveMaxFee = maxAffordablePerGas
            if (initialL1Quote.upperBoundWei == null) {
                val clampedUnsigned = encodeUnsignedForRecord(
                    record = activeTip,
                    maxPriorityFeePerGas = newPriority,
                    maxFeePerGas = effectiveMaxFee
                )
                effectiveL1Ceiling = try {
                    fetchL1Fee(clampedUnsigned).ceilingWei
                } catch (_: BaseRpcJsonErrorException) {
                    ensureOperationCurrent(opGen, address)
                    return
                }
                ensureOperationCurrent(opGen, address)
            }
            effectiveTotalFeeCeiling = gasLimit.multiply(effectiveMaxFee).add(effectiveL1Ceiling)
            if (effectiveTotalFeeCeiling > BaseConstants.MAX_TOTAL_FEE_WEI) {
                recordFeeBumpCeilingBlockedLocked(address, activeTip, opGen)
                return
            }
        }

        val confirmedEthWei = rpc.ethBalance(address)
        ensureOperationCurrent(opGen, address)
        val openRows = withWriteGuard(opGen, address) {
            ledger.getOpenPaymentsForAddress(address)
        }
        if (activeTip.kind != BaseSendKind.CANCEL &&
            openRows.any { it.nonce == activeTip.nonce && it.kind == BaseSendKind.CANCEL }
        ) {
            return
        }
        val otherPending = BasePaymentLedger.pendingCommitmentsExcludingNonce(openRows, activeTip.nonce)
        val oppositeSideSameNonce = openRows.filter {
            it.nonce == activeTip.nonce &&
                ((activeTip.kind == BaseSendKind.CANCEL) != (it.kind == BaseSendKind.CANCEL))
        }
        val oppositeSidePending = BasePaymentLedger.pendingCommitments(oppositeSideSameNonce)
        val principalEthForThisNonce = if (activeTip.asset == AssetId.ETH_BASE) {
            activeTip.amountUnits
        } else {
            BigInteger.ZERO
        }
        val requiredEthWei = otherPending.totalPendingEthWei
            .add(oppositeSidePending.totalPendingEthWei)
            .add(principalEthForThisNonce)
            .add(effectiveTotalFeeCeiling)
        if (requiredEthWei > confirmedEthWei) {
            return
        }

        ensureOperationCurrent(opGen, address)
        val signRequest = buildSignRequest(
            asset = activeTip.asset,
            recipient = activeTip.toAddr,
            amountUnits = activeTip.amountUnits,
            expectedFrom = activeTip.fromAddr,
            nonce = activeTip.nonce,
            maxPriorityFeePerGas = newPriority,
            maxFeePerGas = effectiveMaxFee,
            gasLimit = gasLimit,
            l1FeeCeilingWei = effectiveL1Ceiling,
            isCancel = activeTip.kind == BaseSendKind.CANCEL
        )
        val signed = when (val signResult = signWithScopedSeed(signRequest)) {
            is BaseSignResult.Signed -> signResult
            is BaseSignResult.Refused, null -> return
        }

        val bumpNow = nowMs()
        val replacementRow = BasePaymentRecord(
            txHash = signed.txHash,
            chainId = activeTip.chainId,
            asset = activeTip.asset,
            kind = activeTip.kind,
            nonce = activeTip.nonce,
            rawTxHex = BaseRpcClient.encodeHexData(signed.rawTx),
            fromAddr = signed.from,
            toAddr = activeTip.toAddr,
            amountUnits = activeTip.amountUnits,
            gasLimit = gasLimit,
            maxFeePerGas = effectiveMaxFee,
            maxPriorityFeePerGas = newPriority,
            l1FeeCeilingWei = effectiveL1Ceiling,
            maxFeeWei = signed.totalFeeCeilingWei,
            status = BasePaymentStatus.SUBMITTING,
            statusDetail = null,
            replacedByTxHash = null,
            peerPubkey = activeTip.peerPubkey,
            postId = activeTip.postId,
            feeSpent = false,
            unknownSinceMs = null,
            rebroadcastCount = 0,
            belowBaseFeeSinceMs = null,
            createdAtMs = bumpNow,
            updatedAtMs = bumpNow,
            cancelOfTxHash = activeTip.cancelOfTxHash
        )

        val persistedReplacement = withWriteGuard(opGen, address) {
            val currentOld = ledger.getByTxHash(activeTip.txHash) ?: return@withWriteGuard null
            if (!currentOld.status.isOpen) return@withWriteGuard null
            if (currentOld.kind != BaseSendKind.CANCEL &&
                ledger.getOpenPaymentsForAddress(address).any {
                    it.nonce == currentOld.nonce && it.kind == BaseSendKind.CANCEL
                }
            ) {
                return@withWriteGuard null
            }
            val created = ledger.createReplacement(activeTip.txHash, replacementRow)
            refreshInMemorySnapshotLocked(address)
            created
        } ?: return

        ensureOperationCurrent(opGen, address)
        val sendResult = try {
            rpc.sendRawTransaction(signed.rawTx)
        } catch (ce: CancellationException) {
            if (ce !is WipedCancellationException) {
                markMaybeBroadcastAfterCancel(opGen, address, persistedReplacement.txHash)
            }
            throw ce
        } catch (e: BaseRpcException) {
            runCatching {
                withWriteGuard(opGen, address) {
                    ledger.transition(persistedReplacement.txHash, BasePaymentStatus.SUBMITTING) {
                        it.copy(
                            statusDetail = (e.message ?: "RPC error during fee bump broadcast").take(300),
                            everBroadcast = true,
                            updatedAtMs = nowMs()
                        )
                    }
                    refreshInMemorySnapshotLocked(address)
                }
            }
            throw e
        }
        when (sendResult) {
            is BaseSendRawTxResult.Accepted,
            is BaseSendRawTxResult.AlreadyKnown -> {
                val returnedHash = requireNotNull(acceptedTxHash(sendResult))
                if (returnedHash.equals(persistedReplacement.txHash, ignoreCase = true)) {
                    withWriteGuard(opGen, address) {
                        ledger.transition(persistedReplacement.txHash, BasePaymentStatus.PENDING) {
                            it.copy(
                                statusDetail = null,
                                unknownSinceMs = null,
                                everBroadcast = true,
                                updatedAtMs = nowMs()
                            )
                        }
                        refreshInMemorySnapshotLocked(address)
                    }
                } else {
                    withWriteGuard(opGen, address) {
                        ledger.transition(persistedReplacement.txHash, BasePaymentStatus.SUBMITTING) {
                            it.copy(
                                statusDetail = "RPC returned mismatched transaction hash",
                                everBroadcast = true,
                                updatedAtMs = nowMs()
                            )
                        }
                        refreshInMemorySnapshotLocked(address)
                    }
                }
            }

            is BaseSendRawTxResult.Rejected -> {
                when (sendResult.nonceConsumed) {
                    false -> {
                        val detail = sendResult.rpcErrorMessage.ifBlank { sendResult.reason.name }.take(300)
                        withWriteGuard(opGen, address) {
                            ledger.unlinkFailedReplacement(
                                oldTxHash = activeTip.txHash,
                                failedReplacementTxHash = persistedReplacement.txHash,
                                statusDetail = detail,
                                updatedAtMs = nowMs(),
                                recordUnderpricedFloor = false
                            )
                            refreshInMemorySnapshotLocked(address)
                        }
                    }

                    true -> {
                        val (openSiblings, droppedSiblings) = withWriteGuard(opGen, address) {
                            ledger.getOpenPaymentsForAddress(address).filter { it.nonce == activeTip.nonce } to
                                ledger.getUnresolvedDroppedPaymentsForAddress(address).filter { it.nonce == activeTip.nonce }
                        }
                        val ordered = orderSiblingsTipFirst(openSiblings) + droppedSiblings
                        if (!resolveReceiptForSiblingsLocked(address, ordered, opGen)) {
                            val latestNonce = rpc.nonce(address, BaseBlockTag.LATEST)
                            ensureOperationCurrent(opGen, address)
                            if (latestNonce > activeTip.nonce) {
                                if (!resolveReceiptForSiblingsLocked(address, ordered, opGen)) {
                                    recordNoncePassedObservationLocked(address, activeTip.nonce, opGen)
                                }
                            }
                        }
                    }

                    null -> {
                        val detail = sendResult.rpcErrorMessage.ifBlank { sendResult.reason.name }.take(300)
                        if (sendResult.reason == BaseTxRejectionReason.REPLACEMENT_UNDERPRICED) {
                            withWriteGuard(opGen, address) {
                                ledger.unlinkFailedReplacement(
                                    oldTxHash = activeTip.txHash,
                                    failedReplacementTxHash = persistedReplacement.txHash,
                                    statusDetail = detail,
                                    updatedAtMs = nowMs(),
                                    recordUnderpricedFloor = true
                                )
                                refreshInMemorySnapshotLocked(address)
                            }
                        } else {
                            withWriteGuard(opGen, address) {
                                ledger.transition(persistedReplacement.txHash, BasePaymentStatus.SUBMITTING) {
                                    it.copy(statusDetail = detail, updatedAtMs = nowMs())
                                }
                                refreshInMemorySnapshotLocked(address)
                            }
                        }
                    }
                }
            }

            is BaseSendRawTxResult.Ambiguous -> {
                withWriteGuard(opGen, address) {
                    ledger.transition(persistedReplacement.txHash, BasePaymentStatus.SUBMITTING) {
                        it.copy(
                            statusDetail = sendResult.cause.take(300),
                            everBroadcast = true,
                            updatedAtMs = nowMs()
                        )
                    }
                    refreshInMemorySnapshotLocked(address)
                }
            }
        }
    }

    private fun recordFeeBumpCeilingBlockedLocked(
        address: String,
        activeTip: BasePaymentRecord,
        opGen: Long
    ) {
        withWriteGuard(opGen, address) {
            ledger.transition(activeTip.txHash, activeTip.status) {
                it.copy(
                    statusDetail = BaseConstants.FEES_TOO_HIGH_MESSAGE,
                    updatedAtMs = nowMs()
                )
            }
            refreshInMemorySnapshotLocked(address)
        }
    }

    private suspend fun handleBroadcastResultLocked(
        signedTxHash: String,
        persistedSubmitting: BasePaymentRecord,
        sendResult: BaseSendRawTxResult,
        opGen: Long
    ): BaseSendOutcome {
        val fromAddress = persistedSubmitting.fromAddr
        ensureOperationCurrent(opGen, fromAddress)
        return when (sendResult) {
            is BaseSendRawTxResult.Accepted,
            is BaseSendRawTxResult.AlreadyKnown -> {
                val returnedHash = requireNotNull(acceptedTxHash(sendResult))
                if (!returnedHash.equals(signedTxHash, ignoreCase = true)) {
                    val checking = withWriteGuard(opGen, fromAddress) {
                        val rec = ledger.transition(signedTxHash, BasePaymentStatus.SUBMITTING) {
                            it.copy(
                                statusDetail = "RPC returned mismatched transaction hash",
                                everBroadcast = true,
                                updatedAtMs = nowMs()
                            )
                        }
                        refreshInMemorySnapshotLocked(fromAddress)
                        rec
                    }
                    BaseSendOutcome.Checking(checking, SENDING_CHECKING_MESSAGE)
                } else {
                    val pendingRecord = withWriteGuard(opGen, fromAddress) {
                        val rec = ledger.transition(signedTxHash, BasePaymentStatus.PENDING) {
                            it.copy(
                                statusDetail = null,
                                unknownSinceMs = null,
                                everBroadcast = true,
                                updatedAtMs = nowMs()
                            )
                        }
                        refreshInMemorySnapshotLocked(fromAddress)
                        rec
                    }
                    BaseSendOutcome.Pending(pendingRecord)
                }
            }

            is BaseSendRawTxResult.Rejected -> {
                when (sendResult.nonceConsumed) {
                    false -> {
                        val detail = sendResult.rpcErrorMessage.ifBlank { sendResult.reason.name }.take(300)
                        val failedRecord = withWriteGuard(opGen, fromAddress) {
                            val rec = ledger.transition(signedTxHash, BasePaymentStatus.FAILED) {
                                it.copy(
                                    status = BasePaymentStatus.FAILED,
                                    statusDetail = detail,
                                    feeSpent = false,
                                    updatedAtMs = nowMs()
                                )
                            }
                            refreshInMemorySnapshotLocked(fromAddress)
                            rec
                        }
                        BaseSendOutcome.Failed(
                            reason = BaseSendFailureReason.REJECTED,
                            message = detail,
                            record = failedRecord
                        )
                    }

                    true -> resolveNonceTooLowAfterSendLocked(
                        record = persistedSubmitting,
                        opGen = opGen,
                        rpcDetail = sendResult.rpcErrorMessage
                    )

                    null -> {
                        val detail = sendResult.rpcErrorMessage.ifBlank { sendResult.reason.name }.take(300)
                        val checking = withWriteGuard(opGen, fromAddress) {
                            val rec = ledger.transition(signedTxHash, BasePaymentStatus.SUBMITTING) {
                                it.copy(
                                    statusDetail = detail,
                                    updatedAtMs = nowMs()
                                )
                            }
                            refreshInMemorySnapshotLocked(fromAddress)
                            rec
                        }
                        BaseSendOutcome.Checking(checking, SENDING_CHECKING_MESSAGE)
                    }
                }
            }

            is BaseSendRawTxResult.Ambiguous -> {
                val checking = withWriteGuard(opGen, fromAddress) {
                    val rec = ledger.transition(signedTxHash, BasePaymentStatus.SUBMITTING) {
                        it.copy(
                            statusDetail = sendResult.cause.take(300),
                            everBroadcast = true,
                            updatedAtMs = nowMs()
                        )
                    }
                    refreshInMemorySnapshotLocked(fromAddress)
                    rec
                }
                BaseSendOutcome.Checking(checking, SENDING_CHECKING_MESSAGE, sendResult.throwable)
            }
        }
    }

    private suspend fun evaluateImmediateNonceRetryLocked(
        record: BasePaymentRecord,
        opGen: Long
    ): NonceTooLowRetryCheck {
        val fromAddress = record.fromAddr
        ensureOperationCurrent(opGen, fromAddress)
        val receipt = try {
            rpc.transactionReceipt(record.txHash)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: BaseRpcException) {
            return NonceTooLowRetryCheck.FallbackToExisting
        }
        ensureOperationCurrent(opGen, fromAddress)
        if (receipt != null) {
            return if (receipt.transactionHash.equals(record.txHash, ignoreCase = true)) {
                NonceTooLowRetryCheck.MinedSelf(receipt)
            } else {
                NonceTooLowRetryCheck.FallbackToExisting
            }
        }

        val hasOtherLedgerRowAtNonce = withWriteGuard(opGen, fromAddress) {
            ledger.getPaymentsForNonce(fromAddress, record.nonce).any { it.txHash != record.txHash }
        }
        if (hasOtherLedgerRowAtNonce) {
            return NonceTooLowRetryCheck.FallbackToExisting
        }

        ensureOperationCurrent(opGen, fromAddress)
        val freshRpcPendingNonce = try {
            rpc.nonce(fromAddress, BaseBlockTag.PENDING)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: BaseRpcException) {
            return NonceTooLowRetryCheck.FallbackToExisting
        }
        ensureOperationCurrent(opGen, fromAddress)

        val (otherOpenRows, highestOtherOpenOrMined, droppedRows) = withWriteGuard(opGen, fromAddress) {
            Triple(
                ledger.getOpenPaymentsForAddress(fromAddress).filter { it.txHash != record.txHash },
                ledger.getHighestOpenOrMinedNonceExcluding(fromAddress, record.txHash),
                ledger.getUnresolvedDroppedPaymentsForAddress(fromAddress)
            )
        }
        if (otherOpenRows.any { it.status == BasePaymentStatus.SUBMITTING }) {
            return NonceTooLowRetryCheck.FallbackToExisting
        }
        val lowestOtherOpenNonce = otherOpenRows.minOfOrNull { it.nonce }
        if (lowestOtherOpenNonce != null && freshRpcPendingNonce < lowestOtherOpenNonce) {
            return NonceTooLowRetryCheck.FallbackToExisting
        }
        val retryNonce = BasePaymentLedger.nextNonce(freshRpcPendingNonce, highestOtherOpenOrMined)
        if (retryNonce <= record.nonce) {
            return NonceTooLowRetryCheck.FallbackToExisting
        }
        if (otherOpenRows.any { it.nonce == retryNonce }) {
            return NonceTooLowRetryCheck.FallbackToExisting
        }
        val droppedBelow = droppedRows.filter {
            it.status == BasePaymentStatus.DROPPED && it.nonce < retryNonce
        }
        if (droppedBelow.isNotEmpty()) {
            ensureOperationCurrent(opGen, fromAddress)
            val latestNonce = try {
                rpc.nonce(fromAddress, BaseBlockTag.LATEST)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: BaseRpcException) {
                return NonceTooLowRetryCheck.FallbackToExisting
            }
            ensureOperationCurrent(opGen, fromAddress)
            if (droppedBelow.any { latestNonce <= it.nonce }) {
                return NonceTooLowRetryCheck.FallbackToExisting
            }
        }
        return NonceTooLowRetryCheck.RetryAt(
            nextNonce = retryNonce,
            openRowsExcludingFailed = otherOpenRows
        )
    }

    private suspend fun resolveMinedOtherSiblingAfterNonceTooLowLocked(
        record: BasePaymentRecord,
        opGen: Long
    ): BaseSendOutcome? {
        val fromAddress = record.fromAddr
        val otherSiblings = withWriteGuard(opGen, fromAddress) {
            val open = ledger.getOpenPaymentsForAddress(fromAddress)
                .filter { it.nonce == record.nonce && it.txHash != record.txHash }
            val dropped = ledger.getUnresolvedDroppedPaymentsForAddress(fromAddress)
                .filter { it.nonce == record.nonce && it.txHash != record.txHash }
            val orderedOpen = if (open.isEmpty()) emptyList() else orderSiblingsTipFirst(open)
            orderedOpen + dropped
        }
        for (sibling in otherSiblings) {
            ensureOperationCurrent(opGen, fromAddress)
            val siblingReceipt = try {
                rpc.transactionReceipt(sibling.txHash)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: BaseRpcException) {
                null
            }
            ensureOperationCurrent(opGen, fromAddress)
            if (siblingReceipt == null) continue
            if (!siblingReceipt.transactionHash.equals(sibling.txHash, ignoreCase = true)) continue

            val winningStatus = if (siblingReceipt.isSuccess) {
                BasePaymentStatus.CONFIRMED
            } else {
                BasePaymentStatus.FAILED
            }
            val detail = if (siblingReceipt.isSuccess) null else REVERTED_ON_CHAIN_DETAIL
            val updatedSelf = withWriteGuard(opGen, fromAddress) {
                ledger.resolveNonceWinner(
                    winningTxHash = sibling.txHash,
                    winningStatus = winningStatus,
                    feeSpent = true,
                    statusDetail = detail,
                    updatedAtMs = nowMs()
                )
                refreshInMemorySnapshotLocked(fromAddress)
                ledger.getByTxHash(record.txHash) ?: record
            }
            reloadBalancesAfterResolutionLocked(opGen, fromAddress)
            return BaseSendOutcome.Failed(
                reason = BaseSendFailureReason.REJECTED,
                message = "Replaced by ${sibling.txHash}",
                record = updatedSelf
            )
        }
        return null
    }

    private suspend fun resolveNonceTooLowAfterSendLocked(
        record: BasePaymentRecord,
        opGen: Long,
        rpcDetail: String
    ): BaseSendOutcome {
        val fromAddress = record.fromAddr
        val receipt = try {
            rpc.transactionReceipt(record.txHash)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: BaseRpcException) {
            null
        }
        ensureOperationCurrent(opGen, fromAddress)
        if (receipt != null && receipt.transactionHash.equals(record.txHash, ignoreCase = true)) {
            return resolveMinedSendOutcomeLocked(record, receipt, opGen)
        }
        resolveMinedOtherSiblingAfterNonceTooLowLocked(record, opGen)?.let { return it }

        val latestNonce = try {
            rpc.nonce(fromAddress, BaseBlockTag.LATEST)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: BaseRpcException) {
            null
        }
        ensureOperationCurrent(opGen, fromAddress)
        if (latestNonce != null && latestNonce > record.nonce) {
            val secondReceipt = try {
                rpc.transactionReceipt(record.txHash)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: BaseRpcException) {
                null
            }
            ensureOperationCurrent(opGen, fromAddress)
            if (secondReceipt != null && secondReceipt.transactionHash.equals(record.txHash, ignoreCase = true)) {
                return resolveMinedSendOutcomeLocked(record, secondReceipt, opGen)
            }
            resolveMinedOtherSiblingAfterNonceTooLowLocked(record, opGen)?.let { return it }
            val result = withWriteGuard(opGen, fromAddress) {
                val res = ledger.recordNoncePassedOrReplaceExternally(
                    fromAddress = fromAddress,
                    nonce = record.nonce,
                    observedAtMs = nowMs(),
                    minChecks = MIN_NONCE_PASSED_CHECKS_BEFORE_REPLACED,
                    minGraceMs = NONCE_PASSED_GRACE_MS,
                    waitingStatusDetail = CHECKING_NONCE_STATUS_DETAIL,
                    replacedStatusDetail = EXTERNAL_REPLACEMENT_DETAIL
                )
                refreshInMemorySnapshotLocked(fromAddress)
                res
            }
            val updatedRow = result.rows.firstOrNull { it.txHash == record.txHash }
                ?: withWriteGuard(opGen, fromAddress) { ledger.getByTxHash(record.txHash) }
                ?: record
            return if (result.replaced) {
                reloadBalancesAfterResolutionLocked(opGen, fromAddress)
                BaseSendOutcome.Failed(
                    reason = BaseSendFailureReason.REJECTED,
                    message = EXTERNAL_REPLACEMENT_DETAIL,
                    record = updatedRow
                )
            } else {
                BaseSendOutcome.Checking(updatedRow, SENDING_CHECKING_MESSAGE)
            }
        }

        val detail = rpcDetail.ifBlank { BaseTxRejectionReason.NONCE_TOO_LOW.name }.take(300)
        val checking = withWriteGuard(opGen, fromAddress) {
            val rec = ledger.transition(record.txHash, BasePaymentStatus.SUBMITTING) {
                it.copy(statusDetail = detail, updatedAtMs = nowMs())
            }
            refreshInMemorySnapshotLocked(fromAddress)
            rec
        }
        return BaseSendOutcome.Checking(checking, SENDING_CHECKING_MESSAGE)
    }

    private suspend fun resolveMinedSendOutcomeLocked(
        record: BasePaymentRecord,
        receipt: BaseTransactionReceipt,
        opGen: Long
    ): BaseSendOutcome {
        val fromAddress = record.fromAddr
        val outcome = if (receipt.isSuccess) {
            val confirmed = withWriteGuard(opGen, fromAddress) {
                val rec = ledger.resolveNonceWinner(
                    winningTxHash = record.txHash,
                    winningStatus = BasePaymentStatus.CONFIRMED,
                    feeSpent = true,
                    statusDetail = null,
                    updatedAtMs = nowMs()
                )
                refreshInMemorySnapshotLocked(fromAddress)
                rec
            }
            BaseSendOutcome.Confirmed(confirmed)
        } else {
            val reverted = withWriteGuard(opGen, fromAddress) {
                val rec = ledger.resolveNonceWinner(
                    winningTxHash = record.txHash,
                    winningStatus = BasePaymentStatus.FAILED,
                    feeSpent = true,
                    statusDetail = REVERTED_ON_CHAIN_DETAIL,
                    updatedAtMs = nowMs()
                )
                refreshInMemorySnapshotLocked(fromAddress)
                rec
            }
            BaseSendOutcome.Failed(
                reason = BaseSendFailureReason.REJECTED,
                message = REVERTED_ON_CHAIN_DETAIL,
                record = reverted
            )
        }
        reloadBalancesAfterResolutionLocked(opGen, fromAddress)
        return outcome
    }

    private suspend fun quoteFeeForTx(
        asset: AssetId,
        fromAddress: String,
        toAddress: String,
        amountUnits: BigInteger,
        nonceHint: BigInteger
    ): BaseFeeQuote {
        val to20 = requireNotNull(Eip55.parse(toAddress)) { "Invalid recipient address" }
        val txTo: String
        val txTo20: ByteArray
        val txValue: BigInteger
        val txData: ByteArray
        when (asset) {
            AssetId.USDC_BASE -> {
                txTo = BaseConstants.USDC_CONTRACT
                txTo20 = requireNotNull(Eip55.parse(BaseConstants.USDC_CONTRACT))
                txValue = BigInteger.ZERO
                txData = Erc20.transferCalldata(to20, amountUnits)
            }
            AssetId.ETH_BASE -> {
                txTo = toAddress
                txTo20 = to20
                txValue = amountUnits
                txData = ByteArray(0)
            }
            AssetId.KAS -> throw IllegalArgumentException("Unsupported asset: ${asset.wireId}")
        }

        val baseFee = rpc.baseFeePerGas()
        val priorityFee = rpc.maxPriorityFeePerGas()
        val estimatedGas = rpc.estimateGas(
            from = fromAddress,
            to = txTo,
            value = txValue,
            data = txData
        )
        val gasLimit = BaseFeeModel.computeGasLimit(asset, estimatedGas)
        val maxFeePerGas = baseFee
            .multiply(BigInteger.valueOf(BaseFeeModel.BASE_FEE_MULTIPLIER))
            .add(priorityFee)
        require(maxFeePerGas > BigInteger.ZERO) { "maxFeePerGas must be positive" }

        val unsignedTx = BaseSigner.encodeUnsignedEip1559(
            chainId = BaseConstants.CHAIN_ID_BIG,
            nonce = nonceHint,
            maxPriorityFeePerGas = priorityFee,
            maxFeePerGas = maxFeePerGas,
            gasLimit = gasLimit,
            to20 = txTo20,
            valueWei = txValue,
            data = txData
        )
        val l1Fee = fetchL1Fee(unsignedTx)
        return BaseFeeModel.quote(
            asset = asset,
            baseFeePerGas = baseFee,
            maxPriorityFeePerGas = priorityFee,
            estimatedGas = estimatedGas,
            l1FeeUpperBoundWei = l1Fee.upperBoundWei,
            l1FeeWei = l1Fee.estimateWei
        )
    }

    private suspend fun buildUsdcReferenceQuote(
        baseFeePerGas: BigInteger,
        maxPriorityFeePerGas: BigInteger,
        nonceHint: BigInteger
    ): BaseFeeQuote {
        val gasLimit = BaseFeeModel.computeGasLimit(AssetId.USDC_BASE, REFERENCE_USDC_GAS_ESTIMATE)
        val maxFeePerGas = baseFeePerGas
            .multiply(BigInteger.valueOf(BaseFeeModel.BASE_FEE_MULTIPLIER))
            .add(maxPriorityFeePerGas)
        require(maxFeePerGas > BigInteger.ZERO) { "maxFeePerGas must be positive" }

        val usdc20 = requireNotNull(Eip55.parse(BaseConstants.USDC_CONTRACT))
        val sampleCalldata = Erc20.transferCalldata(REFERENCE_RECIPIENT_20, BigInteger.ONE)
        val unsignedTx = BaseSigner.encodeUnsignedEip1559(
            chainId = BaseConstants.CHAIN_ID_BIG,
            nonce = nonceHint,
            maxPriorityFeePerGas = maxPriorityFeePerGas,
            maxFeePerGas = maxFeePerGas,
            gasLimit = gasLimit,
            to20 = usdc20,
            valueWei = BigInteger.ZERO,
            data = sampleCalldata
        )
        val l1Fee = fetchL1Fee(unsignedTx)
        return BaseFeeModel.quote(
            asset = AssetId.USDC_BASE,
            baseFeePerGas = baseFeePerGas,
            maxPriorityFeePerGas = maxPriorityFeePerGas,
            estimatedGas = REFERENCE_USDC_GAS_ESTIMATE,
            l1FeeUpperBoundWei = l1Fee.upperBoundWei,
            l1FeeWei = l1Fee.estimateWei
        )
    }

    private fun evaluateLocalCancelLocked(
        row: BasePaymentRecord,
        fromAddress: String,
        siblingsAtNonce: List<BasePaymentRecord>
    ): String? = when (val local = BaseCancelPolicy.evaluateLocal(row, fromAddress, siblingsAtNonce)) {
        is BaseCancelEligibility.Ineligible -> local.message
        BaseCancelEligibility.Eligible -> {
            if (row.status == BasePaymentStatus.DROPPED) {
                val unresolved = ledger.getUnresolvedDroppedPaymentsForAddress(fromAddress)
                if (unresolved.none {
                        it.txHash == row.txHash && it.status == BasePaymentStatus.DROPPED
                    }
                ) {
                    BaseCancelPolicy.ALREADY_CONFIRMED_OR_REPLACED_MESSAGE
                } else {
                    null
                }
            } else {
                null
            }
        }
    }

    private suspend fun computeCancelFeeQuote(
        target: BasePaymentRecord,
        siblingsAtNonce: List<BasePaymentRecord>,
        fromAddress: String,
        opGen: Long,
        dbGen: Long? = null
    ): BaseCancelFeeQuote {
        fun checkCurrent() {
            if (dbGen != null) {
                withWriteGuard(opGen, fromAddress) {
                    if (BaseDatabase.currentWipeGeneration() != dbGen) throw WipedCancellationException()
                }
            } else {
                ensureOperationCurrent(opGen, fromAddress)
            }
        }

        val stuckRows = siblingsAtNonce.filter {
            it.status.isOpen || it.status == BasePaymentStatus.DROPPED
        }
        val stuckMaxFee = stuckRows.maxOfOrNull {
            it.maxFeePerGas.max(it.underpricedMaxFeePerGas ?: BigInteger.ZERO)
        } ?: target.maxFeePerGas
        val stuckPriority = stuckRows.maxOfOrNull {
            it.maxPriorityFeePerGas.max(it.underpricedPriorityFeePerGas ?: BigInteger.ZERO)
        } ?: target.maxPriorityFeePerGas

        val cancelGasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT
        checkCurrent()
        val baseFee = rpc.baseFeePerGas()
        checkCurrent()
        val quotePriority = rpc.maxPriorityFeePerGas()
        checkCurrent()
        require(baseFee >= BigInteger.ZERO && quotePriority >= BigInteger.ZERO) {
            "RPC returned negative fee quote"
        }
        val quoteMaxFee = baseFee
            .multiply(BigInteger.valueOf(BaseFeeModel.BASE_FEE_MULTIPLIER))
            .add(quotePriority)
        require(quoteMaxFee > BigInteger.ZERO) { "maxFeePerGas must be positive" }

        val bumpedPriority = BasePaymentLedger.bumpCancelFee(stuckPriority)
        val bumpedMaxFee = BasePaymentLedger.bumpCancelFee(stuckMaxFee)
        val cancelPriority = quotePriority.max(bumpedPriority)
        val cancelMaxFee = quoteMaxFee.max(bumpedMaxFee).max(cancelPriority)

        val own20 = requireNotNull(Eip55.parse(fromAddress)) { "Invalid wallet address" }
        val unsignedCancel = BaseSigner.encodeUnsignedEip1559(
            chainId = BaseConstants.CHAIN_ID_BIG,
            nonce = target.nonce,
            maxPriorityFeePerGas = cancelPriority,
            maxFeePerGas = cancelMaxFee,
            gasLimit = cancelGasLimit,
            to20 = own20,
            valueWei = BigInteger.ZERO,
            data = ByteArray(0)
        )
        val l1FeeCeilingWei = fetchL1Fee(unsignedCancel).ceilingWei
        checkCurrent()
        val totalFeeCeilingWei = cancelGasLimit.multiply(cancelMaxFee).add(l1FeeCeilingWei)
        return BaseCancelFeeQuote(
            maxFeePerGas = cancelMaxFee,
            maxPriorityFeePerGas = cancelPriority,
            l1FeeCeilingWei = l1FeeCeilingWei,
            totalCeilingWei = totalFeeCeilingWei
        )
    }

    private suspend fun fetchL1Fee(unsignedTx: ByteArray): L1FeeQuoteResult = try {
        val upper = rpc.l1FeeUpperBound(unsignedTx.size)
        L1FeeQuoteResult(upperBoundWei = upper, estimateWei = null)
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: BaseRpcJsonErrorException) {
        val estimate = rpc.l1Fee(unsignedTx)
        L1FeeQuoteResult(upperBoundWei = null, estimateWei = estimate)
    }

    private fun encodeUnsignedForRecord(
        record: BasePaymentRecord,
        maxPriorityFeePerGas: BigInteger,
        maxFeePerGas: BigInteger
    ): ByteArray {
        val to20 = requireNotNull(Eip55.parse(record.toAddr))
        val txTo20: ByteArray
        val txValue: BigInteger
        val txData: ByteArray
        when (record.asset) {
            AssetId.USDC_BASE -> {
                txTo20 = requireNotNull(Eip55.parse(BaseConstants.USDC_CONTRACT))
                txValue = BigInteger.ZERO
                txData = Erc20.transferCalldata(to20, record.amountUnits)
            }
            AssetId.ETH_BASE -> {
                txTo20 = to20
                txValue = record.amountUnits
                txData = ByteArray(0)
            }
            AssetId.KAS -> throw IllegalArgumentException("Unsupported asset: ${record.asset.wireId}")
        }
        return BaseSigner.encodeUnsignedEip1559(
            chainId = BaseConstants.CHAIN_ID_BIG,
            nonce = record.nonce,
            maxPriorityFeePerGas = maxPriorityFeePerGas,
            maxFeePerGas = maxFeePerGas,
            gasLimit = record.gasLimit,
            to20 = txTo20,
            valueWei = txValue,
            data = txData
        )
    }

    private fun buildSignRequest(
        asset: AssetId,
        recipient: String,
        amountUnits: BigInteger,
        expectedFrom: String,
        nonce: BigInteger,
        maxPriorityFeePerGas: BigInteger,
        maxFeePerGas: BigInteger,
        gasLimit: BigInteger,
        l1FeeCeilingWei: BigInteger,
        isCancel: Boolean = false
    ): BaseSignRequest = when (asset) {
        AssetId.USDC_BASE -> {
            require(!isCancel) { "Cancel transaction must use ETH_BASE" }
            BaseSignRequest.UsdcTransfer(
                recipient = recipient,
                amountUnits = amountUnits,
                expectedFrom = expectedFrom,
                nonce = nonce,
                maxPriorityFeePerGas = maxPriorityFeePerGas,
                maxFeePerGas = maxFeePerGas,
                gasLimit = gasLimit,
                l1FeeCeilingWei = l1FeeCeilingWei
            )
        }
        AssetId.ETH_BASE -> BaseSignRequest.EthSend(
            recipient = recipient,
            valueWei = amountUnits,
            expectedFrom = expectedFrom,
            nonce = nonce,
            maxPriorityFeePerGas = maxPriorityFeePerGas,
            maxFeePerGas = maxFeePerGas,
            gasLimit = gasLimit,
            l1FeeCeilingWei = l1FeeCeilingWei,
            isCancel = isCancel
        )
        AssetId.KAS -> throw IllegalArgumentException("Unsupported asset: ${asset.wireId}")
    }

    private fun signWithScopedSeed(request: BaseSignRequest): BaseSignResult? =
        seedProvider.useSeedBytes { entropy ->
            BaseKeyDerivation.useBaseSigningKey(entropy) { privKey, _ ->
                BaseSigner.sign(request, privKey)
            }
        }

    private fun acceptedTxHash(result: BaseSendRawTxResult): String? = when (result) {
        is BaseSendRawTxResult.Accepted -> result.txHash
        is BaseSendRawTxResult.AlreadyKnown -> result.txHash
        is BaseSendRawTxResult.Rejected,
        is BaseSendRawTxResult.Ambiguous -> null
    }

    private fun mapBlockedEvaluation(reason: BaseSendBlockReason): BaseSendOutcome.Failed = when (reason) {
        BaseSendBlockReason.FEES_TOO_HIGH -> BaseSendOutcome.Failed(
            reason = BaseSendFailureReason.FEES_TOO_HIGH,
            message = BaseConstants.FEES_TOO_HIGH_MESSAGE
        )
        BaseSendBlockReason.INSUFFICIENT_ETH_FOR_FEE -> BaseSendOutcome.Failed(
            reason = BaseSendFailureReason.INSUFFICIENT_ETH_FOR_FEE,
            message = "Insufficient ETH for network fee"
        )
        BaseSendBlockReason.INSUFFICIENT_BALANCE -> BaseSendOutcome.Failed(
            reason = BaseSendFailureReason.INSUFFICIENT_BALANCE,
            message = "Insufficient balance"
        )
        BaseSendBlockReason.AMOUNT_TOO_SMALL -> BaseSendOutcome.Failed(
            reason = BaseSendFailureReason.INVALID_AMOUNT,
            message = "Amount must be greater than zero"
        )
        BaseSendBlockReason.NO_FEE_QUOTE -> BaseSendOutcome.Failed(
            reason = BaseSendFailureReason.FEE_QUOTE_UNAVAILABLE,
            message = "Unable to estimate network fee"
        )
    }

    private fun selectActiveTip(siblings: List<BasePaymentRecord>): BasePaymentRecord {
        val openHashes = siblings.map { it.txHash }.toSet()
        val unreplaced = siblings.filter { it.replacedByTxHash == null || it.replacedByTxHash !in openHashes }
        val unreplacedCancels = unreplaced.filter { it.kind == BaseSendKind.CANCEL }
        val allCancels = siblings.filter { it.kind == BaseSendKind.CANCEL }
        val pool = when {
            unreplacedCancels.isNotEmpty() -> unreplacedCancels
            allCancels.isNotEmpty() -> allCancels
            unreplaced.isNotEmpty() -> unreplaced
            else -> siblings
        }
        return pool.sortedWith(
            compareByDescending<BasePaymentRecord> { it.maxFeePerGas }
                .thenByDescending { it.createdAtMs }
                .thenBy { it.txHash }
        ).first()
    }

    private fun orderSiblingsTipFirst(siblings: List<BasePaymentRecord>): List<BasePaymentRecord> {
        val tip = selectActiveTip(siblings)
        val rest = siblings
            .filter { it.txHash != tip.txHash }
            .sortedWith(
                compareByDescending<BasePaymentRecord> { it.maxFeePerGas }
                    .thenByDescending { it.createdAtMs }
                    .thenBy { it.txHash }
            )
        return listOf(tip) + rest
    }

    companion object {
        const val SENDING_CHECKING_MESSAGE: String = "Sending, checking"
        const val PREVIOUS_PAYMENT_PENDING_MESSAGE: String =
            "A previous payment is still being sent. Try again in a moment."
        const val PREVIOUS_PAYMENT_NEEDS_ETH_MESSAGE: String =
            "Not enough ETH on Base to finish the previous payment. Add ETH to finish it, then try again."
        const val NOT_ENOUGH_ETH_TO_FINISH_DETAIL: String =
            "Not enough ETH to finish this payment"
        const val DUPLICATE_PAYMENT_MESSAGE: String =
            "This payment was already recorded."
        const val CHECKING_NONCE_STATUS_DETAIL: String =
            "Checking confirmation status"
        const val EXTERNAL_REPLACEMENT_DETAIL: String =
            "Nonce was used by another transaction (for example, the same seed in another wallet)"
        const val REVERTED_ON_CHAIN_DETAIL: String = "Transaction reverted on-chain"
        const val CANCEL_VIA_SEND_MESSAGE: String = "Use cancelPayment to cancel a payment."
        const val NONCE_TOO_LOW_RETRIED_DETAIL: String = "Nonce already used; retried at next nonce"

        const val DEFAULT_BALANCE_CACHE_TTL_MS: Long = 15_000L

        const val UNKNOWN_DROP_AGE_MS: Long = 30L * 60_000L

        const val MIN_REBROADCASTS_BEFORE_DROP: Int = 2

        const val MIN_NONCE_PASSED_CHECKS_BEFORE_REPLACED: Int = 3

        const val NONCE_PASSED_GRACE_MS: Long = 20_000L

        const val STUCK_BELOW_BASE_FEE_MS: Long = 10L * 60_000L

        const val WIPE_LOCK_TIMEOUT_MS: Long = 2_500L

        val REFERENCE_USDC_GAS_ESTIMATE: BigInteger = BigInteger.valueOf(65_000L)

        internal val QUOTE_MAX_NONCE: BigInteger =
            BigInteger.ONE.shiftLeft(64).subtract(BigInteger.valueOf(2L))

        private val REFERENCE_RECIPIENT_20: ByteArray = ByteArray(Eip55.ADDRESS_BYTES).also {
            it[Eip55.ADDRESS_BYTES - 1] = 1
        }
    }
}

object BaseWalletRuntime {
    private val refreshSupervisor = SupervisorJob()
    private val refreshScope = CoroutineScope(refreshSupervisor + Dispatchers.IO)

    private val activeWipes = AtomicInteger(0)

    private val addressCacheLock = Any()
    private var addressCacheEpoch: Long = 0L
    @Volatile
    private var cachedKaspaKey: String? = null
    @Volatile
    private var cachedBaseAddr: String? = null

    @Volatile
    private var engineInstance: BaseWalletEngine? = null

    @Volatile
    private var priceClientInstance: PriceClient? = null

    @Volatile
    internal var rpcForTests: BaseRpc? = null

    @Volatile
    internal var customRpcUrlProvider: ((Context) -> String?)? = null

    @Volatile
    internal var beforeAddressCacheStoreHookForTests: (() -> Unit)? = null

    internal fun isWiping(): Boolean =
        FeedAccount.state.value.wiping || activeWipes.get() > 0

    internal fun cachedBaseAddressForTests(): String? = synchronized(addressCacheLock) {
        cachedBaseAddr
    }

    @Volatile
    internal var baseAddressOverrideForTests: ((Context) -> String?)? = null

    fun baseAddress(context: Context): String? {
        baseAddressOverrideForTests?.let { return it(context) }
        val appCtx = context.applicationContext ?: context
        val initialState = FeedAccount.state.value
        if (isWiping() || initialState.walletUnreadable) {
            clearAddressCache()
            return null
        }
        val kaspaKey = FeedAccount.walletAddress(appCtx)
        if (kaspaKey == null) {
            clearAddressCache()
            return null
        }
        val (startEpoch, startPubkey) = synchronized(addressCacheLock) {
            val stateNow = FeedAccount.state.value
            if (isWiping() || !stateNow.hasAccount || stateNow.walletUnreadable) {
                clearAddressCacheLocked()
                return null
            }
            if (cachedKaspaKey == kaspaKey && cachedBaseAddr != null) {
                return cachedBaseAddr
            }
            addressCacheEpoch to stateNow.publicKeyHex
        }
        if (!ensureBip39WordlistLoaded(appCtx)) return null
        val derived = FeedAccount.useWalletSeedBytes(appCtx) { entropy ->
            BaseKeyDerivation.addressFromEntropy(entropy)
        } ?: return null
        val latestKaspaKey = FeedAccount.walletAddress(appCtx)
        beforeAddressCacheStoreHookForTests?.invoke()
        synchronized(addressCacheLock) {
            val currentState = FeedAccount.state.value
            if (isWiping() || !currentState.hasAccount || currentState.walletUnreadable) {
                clearAddressCacheLocked()
                return null
            }
            if (addressCacheEpoch != startEpoch ||
                currentState.publicKeyHex != startPubkey ||
                latestKaspaKey != kaspaKey
            ) {
                return null
            }
            cachedKaspaKey = kaspaKey
            cachedBaseAddr = derived
        }
        return derived
    }

    fun engine(context: Context): BaseWalletEngine? {
        if (isWiping()) return null
        engineInstance?.let { return it }
        synchronized(this) {
            if (isWiping()) return null
            engineInstance?.let { return it }
            val appCtx = context.applicationContext ?: context
            val startDbGen = BaseDatabase.currentWipeGeneration()
            val database = BaseDatabase.getInstance(appCtx)
            val ledger = BasePaymentLedger(database)
            val rpc = rpcForTests ?: BaseRpcClient(customRpcUrl = customRpcUrlProvider?.invoke(appCtx))
            val engine = BaseWalletEngine(
                ledger = ledger,
                rpc = rpc,
                seedProvider = object : BaseSeedProvider {
                    override fun <T> useSeedBytes(block: (ByteArray) -> T): T? {
                        if (!ensureBip39WordlistLoaded(appCtx)) return null
                        return FeedAccount.useWalletSeedBytes(appCtx, block)
                    }
                },
                addressProvider = { baseAddress(appCtx) },
                walletConfirmedAbsent = {
                    val account = FeedAccount.state.value
                    account.loaded && !account.hasAccount && !account.walletUnreadable && !account.wiping
                }
            )
            engine.loadInitialSnapshotSynchronously()
            if (isWiping() ||
                database.isClosedForWipe ||
                BaseDatabase.currentWipeGeneration() != startDbGen
            ) {
                engine.forceResetForTests()
                return null
            }
            engineInstance = engine
            return engine
        }
    }

    fun priceClient(context: Context): PriceClient {
        priceClientInstance?.let { return it }
        synchronized(this) {
            priceClientInstance?.let { return it }
            return PriceClient(context.applicationContext ?: context).also { priceClientInstance = it }
        }
    }

    fun triggerBackgroundRefresh(context: Context, force: Boolean = true): Job {
        val eng = engine(context.applicationContext ?: context)
            ?: return Job().apply { complete() }
        return refreshScope.launch {
            eng.refresh(force = force)
        }
    }

    suspend fun reloadAfterRestore(context: Context) {
        reloadAfterIdentityChange(context)
    }

    suspend fun reloadAfterAccountSwitch(context: Context) {
        reloadAfterIdentityChange(context)
    }

    private suspend fun reloadAfterIdentityChange(context: Context) {
        val appCtx = context.applicationContext ?: context
        withContext(Dispatchers.IO) {
            refreshSupervisor.cancelChildren()
            clearAddressCache()
            val existingPriceClient = synchronized(this@BaseWalletRuntime) {
                priceClientInstance.also { priceClientInstance = null }
            }
            wipePriceCache(appCtx, existingPriceClient)

            if (isWiping()) return@withContext
            val dbGen = BaseDatabase.currentWipeGeneration()
            val dbExists = appCtx.getDatabasePath(BaseDatabase.DB_NAME).exists()
            if (engineInstance != null || dbExists) {
                val eng = engine(appCtx) ?: return@withContext
                eng.reloadFromDisk(purgeOtherAddresses = true)
                if (!isWiping() &&
                    engineInstance === eng &&
                    BaseDatabase.currentWipeGeneration() == dbGen &&
                    (rpcForTests != null || !FeedNetwork.offlineForTests)
                ) {
                    refreshScope.launch { eng.refresh(force = true) }
                }
            }
        }
    }

    fun reloadIfInitialized() {
        clearAddressCache()
        if (isWiping()) return
        val eng = engineInstance ?: return
        eng.tryLoadInitialSnapshotIfUnloaded()
        refreshScope.launch {
            if (isWiping() || engineInstance !== eng) return@launch
            eng.reloadFromDisk(purgeOtherAddresses = true)
            if (!isWiping() && engineInstance === eng && (rpcForTests != null || !FeedNetwork.offlineForTests)) {
                eng.refresh(force = true)
            }
        }
    }

    suspend fun wipe(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        return withContext(Dispatchers.IO + NonCancellable) {
            activeWipes.incrementAndGet()
            try {
                val runningRefreshJobs = refreshSupervisor.children.toList()
                refreshSupervisor.cancelChildren()
                clearAddressCache()

                val existingEngine: BaseWalletEngine?
                val existingPriceClient: PriceClient?
                synchronized(this@BaseWalletRuntime) {
                    existingEngine = engineInstance
                    engineInstance = null
                    existingPriceClient = priceClientInstance
                    priceClientInstance = null
                }
                existingPriceClient?.wipe(context = null)

                var dbDeleted = false
                if (existingEngine != null) {
                    try {
                        dbDeleted = existingEngine.wipe(
                            lockTimeoutMs = BaseWalletEngine.WIPE_LOCK_TIMEOUT_MS,
                            deleteDatabase = { BaseDatabase.closeAndDeleteDatabase(appCtx) },
                            wipeDbRowsBeforeDelete = true
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        existingEngine.forceResetForTests()
                        dbDeleted = BaseDatabase.closeAndDeleteDatabase(appCtx)
                    }
                } else {
                    dbDeleted = BaseDatabase.closeAndDeleteDatabase(appCtx)
                }

                if (runningRefreshJobs.isNotEmpty()) {
                    withTimeoutOrNull(250L) {
                        runningRefreshJobs.forEach { it.join() }
                    }
                }

                if (!dbDeleted) {
                    dbDeleted = BaseDatabase.closeAndDeleteDatabase(appCtx)
                }

                val latePriceClient = synchronized(this@BaseWalletRuntime) {
                    priceClientInstance.also { priceClientInstance = null }
                }
                val pricesWiped = wipePriceCache(appCtx, latePriceClient ?: existingPriceClient)
                dbDeleted && pricesWiped
            } finally {
                activeWipes.decrementAndGet()
            }
        }
    }

    internal fun resetForTests() {
        synchronized(this) {
            refreshSupervisor.cancelChildren()
            clearAddressCache()
            engineInstance?.forceResetForTests()
            engineInstance = null
            priceClientInstance?.wipe()
            priceClientInstance = null
            rpcForTests = null
            customRpcUrlProvider = null
            beforeAddressCacheStoreHookForTests = null
            baseAddressOverrideForTests = null
        }
    }

    internal suspend fun resetAndJoinForTests() {
        val runningRefreshJobs = synchronized(this) {
            val children = refreshSupervisor.children.toList()
            refreshSupervisor.cancelChildren()
            clearAddressCache()
            engineInstance?.forceResetForTests()
            engineInstance = null
            priceClientInstance?.wipe()
            priceClientInstance = null
            rpcForTests = null
            customRpcUrlProvider = null
            beforeAddressCacheStoreHookForTests = null
            children
        }
        if (runningRefreshJobs.isNotEmpty()) {
            withTimeoutOrNull(2_000L) {
                runningRefreshJobs.forEach { it.join() }
            }
        }
    }

    private fun clearAddressCache() {
        synchronized(addressCacheLock) {
            clearAddressCacheLocked()
        }
    }

    private fun clearAddressCacheLocked() {
        addressCacheEpoch++
        cachedKaspaKey = null
        cachedBaseAddr = null
    }

    private fun pricePrefsFile(appCtx: Context): java.io.File? =
        appCtx.applicationInfo?.dataDir?.let {
            java.io.File(it, "shared_prefs/${PriceClient.PREFS_NAME}.xml")
        }

    private fun wipePriceCache(appCtx: Context, existingPriceClient: PriceClient?): Boolean {
        return try {
            existingPriceClient?.wipe(context = null)
            val prefsFile = pricePrefsFile(appCtx)
            val backupFile = prefsFile?.let { java.io.File("${it.path}.bak") }
            val prefs = appCtx.getSharedPreferences(PriceClient.PREFS_NAME, Context.MODE_PRIVATE)
            val hadEntries = prefs.all.isNotEmpty()
            val cleared = if (hadEntries) {
                runCatching { prefs.edit().clear().commit() }.getOrDefault(false)
            } else {
                true
            }
            val fileExisted = (prefsFile?.exists() == true) || (backupFile?.exists() == true)
            val shouldDeleteFile = hadEntries || fileExisted || existingPriceClient != null || prefsFile == null
            val deleted = if (shouldDeleteFile) {
                runCatching { appCtx.deleteSharedPreferences(PriceClient.PREFS_NAME) }.getOrDefault(false)
            } else {
                true
            }
            if (prefsFile != null && prefsFile.exists()) {
                runCatching { prefsFile.delete() }
            }
            if (backupFile != null && backupFile.exists()) {
                runCatching { backupFile.delete() }
            }
            val filesGone = (prefsFile == null || !prefsFile.exists()) &&
                (backupFile == null || !backupFile.exists())
            if (filesGone) {
                cleared || deleted
            } else {
                cleared && prefs.all.isEmpty()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun ensureBip39WordlistLoaded(context: Context): Boolean = try {
        Bip39.words()
        true
    } catch (_: Exception) {
        try {
            (context.applicationContext ?: context).assets.open("bip39-wordlist-english.txt").use { stream ->
                Bip39.loadWordList(stream)
            }
            true
        } catch (_: Exception) {
            false
        }
    }
}
