/*
 * MIT License
 *
 * Copyright (c) 2026 KaspaSilver
 * Modifications Copyright (c) 2026 KryptoⒶnarch
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.UtxoMath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.util.Locale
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
    "The network fee is now ${String.format(Locale.US, "%.8f", feeSompi / 100_000_000.0).trimEnd('0').trimEnd('.')} KAS, " +
        "more than shown. Nothing was sent."
)

object SendFeeCheck {
    const val REVIEW_FEE_MARGIN_SOMPI = 1_000L

    fun check(inputAmounts: List<Long>, outputAmounts: List<Long>, expectedFeeSompi: Long?) {
        if (expectedFeeSompi == null) return
        val inTotal = UtxoMath.checkedTotal(inputAmounts) ?: return
        val outTotal = UtxoMath.checkedTotal(outputAmounts) ?: return
        if (inTotal < outTotal) return
        val fee = inTotal - outTotal
        if (expectedFeeSompi < 0L || fee - REVIEW_FEE_MARGIN_SOMPI > expectedFeeSompi) {
            throw SendFeeChangedException(fee)
        }
    }
}

object SubmitConfirmation {

    const val RECHECK_DELAY_MS = 1_500L
    const val LOST_ANSWER_CHECKS = 6
    const val LOST_ANSWER_CHECK_DELAY_MS = 3_000L
    const val PARENT_WAIT_MS = 1_500L

    fun isOrphanRejection(e: Throwable): Boolean =
        (e.message ?: e.toString()).lowercase().contains("orphan")

    fun neverConnected(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.take(8).any {
            it is UnknownHostException ||
                it is ConnectException ||
                it is NoRouteToHostException ||
                it is SSLHandshakeException
        }

    suspend fun submitWaitingForParent(
        allowOrphan: Boolean,
        delayMs: Long = PARENT_WAIT_MS,
        escalateOrphan: Boolean = true,
        onHeldAsOrphan: (String) -> Unit = {},
        submit: suspend (allowOrphan: Boolean) -> String
    ): String {
        try {
            return submit(allowOrphan)
        } catch (e: Exception) {
            if (e is CancellationException && e !is TimeoutCancellationException) throw e
            if (allowOrphan || !isOrphanRejection(e)) throw e
            delay(delayMs)
            attempt(e) { submit(false) }?.let { return it }
            if (escalateOrphan) attempt(e) { submit(true) }?.let { id ->
                onHeldAsOrphan(id)
                return id
            }
            throw e
        }
    }

    private suspend fun attempt(first: Exception, block: suspend () -> String): String? = try {
        block()
    } catch (e: Exception) {
        if (e is CancellationException && e !is TimeoutCancellationException) throw e
        currentCoroutineContext().ensureActive()
        first.addSuppressed(e)
        null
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
        val answer = try {
            submit()
        } catch (e: Exception) {
            if (e is CancellationException && e !is TimeoutCancellationException) throw e
            currentCoroutineContext().ensureActive()
            if (isOwnDuplicateRejection(e, txId)) {
                onRecovered(e)
                return txId
            }
            val knownCheck = if (isLostAnswer(e)) isKnown else isKnownAfterRejection
            if (txId.isNotEmpty() && asked(knownCheck, txId)) {
                onRecovered(e)
                return txId
            }
            if (txId.isEmpty()) throw e
            if (isLostAnswer(e)) return confirmAfterLostAnswer(txId, e, lookup, checkDelayMs)
            if (isOwnOrphanDuplicate(e, txId) || asked(heldAsOrphan, txId)) throw SendOutcomeUnknownException(txId, e)
            throw e
        }
        if (txId.isEmpty()) return answer
        if (!answer.equals(txId, ignoreCase = true)) {
            onForeignAnswer(answer)
            if (asked(isKnown, txId)) return txId
            return confirmAfterLostAnswer(
                txId,
                IOException("REST gateway answered a submit with a different transaction id"),
                lookup,
                checkDelayMs
            )
        }
        onAnswered()
        return answer
    }

    private suspend fun confirmAfterLostAnswer(
        txId: String,
        cause: Exception,
        lookup: suspend (String) -> Boolean,
        checkDelayMs: Long
    ): String {
        repeat(LOST_ANSWER_CHECKS) {
            delay(checkDelayMs)
            if (asked(lookup, txId)) return txId
        }
        throw SendOutcomeUnknownException(txId, cause)
    }

    private suspend fun asked(lookup: suspend (String) -> Boolean, txId: String): Boolean = try {
        lookup(txId)
    } catch (e: Exception) {
        if (e is CancellationException && e !is TimeoutCancellationException) throw e
        currentCoroutineContext().ensureActive()
        false
    }

    /**
     * Ported directly from KaPay-Android (MIT) with gRPC/Retrofit branches replaced for OkHttp REST:
     * `UnknownHostException` / `ConnectException` / `NoRouteToHostException` / `SSLHandshakeException` -> `false`
     * MUST remain above `TimeoutCancellationException` / `IOException` -> `true` so offline connect failures
     * are not treated as in-flight ambiguous submits, while `KaspaHttpException(code)` returns `code >= 500`.
     */
    fun isLostAnswer(e: Throwable): Boolean {
        if (e.suppressedExceptions.any { isLostAnswer(it) }) return true
        return when (e) {
            is UnknownHostException,
            is ConnectException,
            is NoRouteToHostException,
            is SSLHandshakeException -> false
            is KaspaHttpException -> e.code >= 500
            is TimeoutCancellationException, is IOException -> true
            else -> e.cause?.let { isLostAnswer(it) } == true
        }
    }

    fun isOwnDuplicateRejection(e: Throwable, txId: String): Boolean {
        if (txId.isEmpty()) return false
        val id = txId.lowercase()
        return errorChain(e).any { t ->
            val m = t.message?.lowercase() ?: return@any false
            !m.contains("orphan") && (
                m.contains("transaction $id is already in the mempool") ||
                    m.contains("transaction $id was already accepted") ||
                    m.contains("already spent by transaction $id") ||
                    m.contains("already have transaction $id")
                )
        }
    }

    fun isOwnOrphanDuplicate(e: Throwable, txId: String): Boolean {
        if (txId.isEmpty()) return false
        val id = txId.lowercase()
        return errorChain(e).any { t ->
            val m = t.message?.lowercase() ?: return@any false
            m.contains("transaction $id is already in the orphan pool")
        }
    }

    private fun errorChain(e: Throwable): List<Throwable> {
        val out = mutableListOf<Throwable>()
        val queue = ArrayDeque<Throwable>().apply { add(e) }
        while (queue.isNotEmpty() && out.size < 32) {
            val next = queue.removeFirst()
            if (out.any { it === next }) continue
            out += next
            next.cause?.let { queue.addLast(it) }
            next.suppressedExceptions.forEach { queue.addLast(it) }
        }
        return out
    }

    fun isSameRestServer(a: String, b: String): Boolean {
        fun norm(url: String) = url.trim().removeSuffix("/").lowercase()
        return norm(a).isNotEmpty() && norm(a) == norm(b)
    }

    suspend fun isKnown(
        txId: String,
        inMempool: suspend (String) -> Boolean,
        acceptedViaRest: suspend (String) -> Boolean,
        delayMs: Long = RECHECK_DELAY_MS
    ): Boolean {
        for (attempt in 0 until 2) {
            if (attempt > 0) delay(delayMs)
            if (inMempool(txId)) return true
            if (acceptedViaRest(txId)) return true
        }
        return false
    }
}
