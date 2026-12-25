package app.kyrn.kaspa

import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.kaspa.core.UtxoMath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class KaspaHttpException(
    val code: Int,
    override val message: String,
    val rawBody: String = ""
) : IOException("HTTP $code: $message")

class SendOutcomeUnknownException(
    val txId: String,
    cause: Exception
) : IllegalStateException(MESSAGE, cause) {
    companion object {
        const val MESSAGE =
            "This may have gone through, but the network didn't confirm it. Check your balance before sending again."
    }
}

class NodeRejectedTransactionException(message: String) : IllegalStateException(message)

class SendFeeChangedException(val feeSompi: Long) : IllegalStateException(
    "The network fee is now ${KaspaUnit.plain(feeSompi)} KAS, more than shown. Nothing was sent."
)

object SendFeeCheck {
    const val REVIEW_FEE_MARGIN_SOMPI = 1_000L

    fun check(inputAmounts: List<Long>, outputAmounts: List<Long>, expectedFeeSompi: Long?) {
        if (expectedFeeSompi == null) return
        val inTotal = UtxoMath.checkedTotal(inputAmounts) ?: return
        val outTotal = UtxoMath.checkedTotal(outputAmounts) ?: return
        if (inTotal < outTotal) return
        val actualFee = inTotal - outTotal
        if (expectedFeeSompi < 0L || actualFee - REVIEW_FEE_MARGIN_SOMPI > expectedFeeSompi) {
            throw SendFeeChangedException(actualFee)
        }
    }
}

object SubmitConfirmation {
    const val RECHECK_DELAY_MS = 1_500L
    const val LOST_ANSWER_CHECKS = 6
    const val LOST_ANSWER_CHECK_DELAY_MS = 3_000L
    const val PARENT_WAIT_MS = 1_500L

    fun isOrphanRejection(error: Throwable): Boolean =
        (error.message ?: error.toString()).lowercase().contains("orphan")

    fun neverConnected(error: Throwable): Boolean {
        var current: Throwable? = error
        repeat(8) {
            val err = current ?: return false
            if (isConnectPhaseFailure(err)) return true
            current = err.cause
        }
        return false
    }

    suspend fun submitWaitingForParent(
        allowOrphan: Boolean,
        delayMs: Long = PARENT_WAIT_MS,
        escalateOrphan: Boolean = true,
        onHeldAsOrphan: (String) -> Unit = {},
        submit: suspend (allowOrphan: Boolean) -> String
    ): String {
        val firstFailure = try {
            return submit(allowOrphan)
        } catch (e: Exception) {
            if (isRealCancellation(e)) throw e
            if (allowOrphan || !isOrphanRejection(e)) throw e
            e
        }

        delay(delayMs)
        runRetry(firstFailure) { submit(false) }?.let { return it }
        if (escalateOrphan) {
            runRetry(firstFailure) { submit(true) }?.let { orphanId ->
                onHeldAsOrphan(orphanId)
                return orphanId
            }
        }
        throw firstFailure
    }

    suspend fun submitOrConfirmKnown(
        txId: String,
        isKnown: suspend (String) -> Boolean,
        onRecovered: (Exception) -> Unit = {},
        onForeignAnswer: (String) -> Unit = {},
        onAnswered: () -> Unit = {},
        lookup: suspend (String) -> Boolean = isKnown,
        checkDelayMs: Long = LOST_ANSWER_CHECK_DELAY_MS,
        heldAsOrphan: suspend (String) -> Boolean = { false },
        isKnownAfterRejection: suspend (String) -> Boolean = isKnown,
        submit: suspend () -> String
    ): String {
        val serverTxId = try {
            submit()
        } catch (e: Exception) {
            if (isRealCancellation(e)) throw e
            currentCoroutineContext().ensureActive()

            if (isOwnDuplicateRejection(e, txId)) {
                onRecovered(e)
                return txId
            }
            val lostAnswer = isLostAnswer(e)
            val probe = if (lostAnswer) isKnown else isKnownAfterRejection
            if (txId.isNotEmpty() && safeProbe(probe, txId)) {
                onRecovered(e)
                return txId
            }
            if (txId.isEmpty()) throw e
            if (lostAnswer) {
                return pollUntilKnownOrUnknown(txId, e, lookup, checkDelayMs)
            }
            if (isOwnOrphanDuplicate(e, txId) || safeProbe(heldAsOrphan, txId)) {
                throw SendOutcomeUnknownException(txId, e)
            }
            throw e
        }

        if (txId.isEmpty()) return serverTxId
        if (!serverTxId.equals(txId, ignoreCase = true)) {
            onForeignAnswer(serverTxId)
            if (safeProbe(isKnown, txId)) return txId
            return pollUntilKnownOrUnknown(
                txId = txId,
                cause = IOException("REST server returned a different transaction id"),
                lookup = lookup,
                checkDelayMs = checkDelayMs
            )
        }
        onAnswered()
        return serverTxId
    }

    fun isLostAnswer(error: Throwable): Boolean =
        isLostAnswerInternal(
            error,
            visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
        )

    private fun isLostAnswerInternal(error: Throwable, visited: MutableSet<Throwable>): Boolean {
        if (!visited.add(error)) return false
        for (suppressed in error.suppressedExceptions) {
            if (isLostAnswerInternal(suppressed, visited)) return true
        }
        return when {
            isConnectPhaseFailure(error) -> hasLostAnswerInCauseSuppressed(error, visited)
            error is KaspaHttpException -> error.code >= 500
            error is TimeoutCancellationException -> true
            error is IOException -> {
                val cause = error.cause
                if (cause != null && neverConnected(cause)) {
                    isLostAnswerInternal(cause, visited)
                } else {
                    true
                }
            }
            else -> error.cause?.let { isLostAnswerInternal(it, visited) } == true
        }
    }

    private fun hasLostAnswerInCauseSuppressed(error: Throwable, visited: MutableSet<Throwable>): Boolean {
        var cur = error.cause
        var depth = 0
        while (cur != null && depth < 8) {
            for (sup in cur.suppressedExceptions) {
                if (isLostAnswerInternal(sup, visited)) return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    fun isOwnDuplicateRejection(error: Throwable, txId: String): Boolean {
        if (txId.isEmpty()) return false
        val id = txId.lowercase()
        val knownPhrases = arrayOf(
            "transaction $id is already in the mempool",
            "transaction $id was already accepted",
            "already spent by transaction $id",
            "already have transaction $id"
        )
        return flattenErrorGraph(error).any { node ->
            val msg = node.message?.lowercase() ?: return@any false
            !msg.contains("orphan") && knownPhrases.any { phrase -> msg.contains(phrase) }
        }
    }

    fun isOwnOrphanDuplicate(error: Throwable, txId: String): Boolean {
        if (txId.isEmpty()) return false
        val id = txId.lowercase()
        val phrase = "transaction $id is already in the orphan pool"
        return flattenErrorGraph(error).any { node ->
            node.message?.lowercase()?.contains(phrase) == true
        }
    }

    fun isSameRestServer(a: String, b: String): Boolean {
        val normA = a.trim().removeSuffix("/").lowercase()
        val normB = b.trim().removeSuffix("/").lowercase()
        return normA.isNotEmpty() && normA == normB
    }

    suspend fun isKnown(
        txId: String,
        inMempool: suspend (String) -> Boolean,
        acceptedViaRest: suspend (String) -> Boolean,
        delayMs: Long = RECHECK_DELAY_MS
    ): Boolean {
        repeat(2) { attempt ->
            if (attempt > 0) delay(delayMs)
            if (inMempool(txId) || acceptedViaRest(txId)) return true
        }
        return false
    }

    private suspend fun pollUntilKnownOrUnknown(
        txId: String,
        cause: Exception,
        lookup: suspend (String) -> Boolean,
        checkDelayMs: Long
    ): String {
        repeat(LOST_ANSWER_CHECKS) {
            delay(checkDelayMs)
            if (safeProbe(lookup, txId)) return txId
        }
        throw SendOutcomeUnknownException(txId, cause)
    }

    private suspend fun runRetry(primaryFailure: Exception, action: suspend () -> String): String? = try {
        action()
    } catch (e: Exception) {
        if (isRealCancellation(e)) throw e
        currentCoroutineContext().ensureActive()
        primaryFailure.addSuppressed(e)
        null
    }

    private suspend fun safeProbe(lookup: suspend (String) -> Boolean, txId: String): Boolean = try {
        lookup(txId)
    } catch (e: Exception) {
        if (isRealCancellation(e)) throw e
        currentCoroutineContext().ensureActive()
        false
    }

    private fun isRealCancellation(e: Throwable): Boolean =
        e is CancellationException && e !is TimeoutCancellationException

    private fun isConnectPhaseFailure(e: Throwable): Boolean =
        e is UnknownHostException ||
            e is ConnectException ||
            e is NoRouteToHostException ||
            e is SSLHandshakeException

    private fun flattenErrorGraph(root: Throwable): List<Throwable> {
        val collected = ArrayList<Throwable>(8)
        val queue = ArrayDeque<Throwable>()
        queue.addLast(root)
        while (queue.isNotEmpty() && collected.size < 32) {
            val next = queue.removeFirst()
            if (collected.any { it === next }) continue
            collected.add(next)
            next.cause?.let { queue.addLast(it) }
            for (suppressed in next.suppressedExceptions) {
                queue.addLast(suppressed)
            }
        }
        return collected
    }
}
