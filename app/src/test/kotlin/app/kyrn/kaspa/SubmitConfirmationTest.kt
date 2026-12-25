package app.kyrn.kaspa

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class SubmitConfirmationTest {
    private val txId = "ab".repeat(32)

    @Test
    fun `a successful submit carrying the local id returns it without any lookup`() = runBlocking {
        var lookups = 0
        var answered = 0
        val id = SubmitConfirmation.submitOrConfirmKnown(txId, isKnown = { lookups++; true }, onAnswered = { answered++ }) { txId.uppercase() }
        assertEquals(txId.uppercase(), id)
        assertEquals(0, lookups)
        assertEquals(1, answered)
    }

    @Test
    fun `an answer with another id only counts if the network has the local one`() = runBlocking {
        var foreign: String? = null
        var answered = 0
        val id = SubmitConfirmation.submitOrConfirmKnown(
            txId,
            isKnown = { it == txId },
            onForeignAnswer = { foreign = it },
            onAnswered = { answered++ }
        ) { "cd".repeat(32) }
        assertEquals(txId, id)
        assertEquals("cd".repeat(32), foreign)
        assertEquals(0, answered)
    }

    @Test
    fun `an answer with another id the network never sees has an unknown outcome`() = runBlocking {
        try {
            SubmitConfirmation.submitOrConfirmKnown(txId, isKnown = { false }, checkDelayMs = 0) { "cd".repeat(32) }
            fail("expected an unknown outcome")
        } catch (e: SendOutcomeUnknownException) {
            assertEquals(txId, e.txId)
        }
    }

    @Test
    fun `a lost answer keeps asking and finds the transaction`() = runBlocking {
        var lookups = 0
        val id = SubmitConfirmation.submitOrConfirmKnown(
            txId,
            isKnown = { false },
            lookup = { ++lookups == 3 },
            checkDelayMs = 0
        ) { throw IOException("connection reset") }
        assertEquals(txId, id)
        assertEquals(3, lookups)
    }

    @Test
    fun `a lost answer the network never confirms has an unknown outcome, not a failure`() = runBlocking {
        var lookups = 0
        try {
            SubmitConfirmation.submitOrConfirmKnown(
                txId,
                isKnown = { false },
                lookup = { lookups++; false },
                checkDelayMs = 0
            ) { throw IOException("connection reset") }
            fail("expected an unknown outcome")
        } catch (e: SendOutcomeUnknownException) {
            assertEquals(txId, e.txId)
        }
        assertEquals(SubmitConfirmation.LOST_ANSWER_CHECKS, lookups)
    }

    @Test
    fun `a node that could not be connected to never saw the transaction`() {
        assertTrue(!SubmitConfirmation.isLostAnswer(ConnectException("refused")))
        assertTrue(!SubmitConfirmation.isLostAnswer(UnknownHostException("no host")))
        assertTrue(!SubmitConfirmation.isLostAnswer(IllegalStateException("fee too low")))
    }

    @Test
    fun isLostAnswerPreservesNeverConnectedFalseAboveIoExceptionTrueAndChecksHttp5xx() {
        assertFalse(SubmitConfirmation.isLostAnswer(UnknownHostException("offline")))
        assertFalse(SubmitConfirmation.isLostAnswer(ConnectException("refused")))
        assertFalse(SubmitConfirmation.isLostAnswer(NoRouteToHostException("no route")))
        assertFalse(SubmitConfirmation.isLostAnswer(SSLHandshakeException("tls aborted")))

        assertTrue(SubmitConfirmation.isLostAnswer(SocketTimeoutException("read timed out")))
        assertTrue(SubmitConfirmation.isLostAnswer(IOException("broken pipe")))
        assertTrue(SubmitConfirmation.isLostAnswer(KaspaHttpException(500, "internal")))
        assertTrue(SubmitConfirmation.isLostAnswer(KaspaHttpException(503, "unavailable")))
        assertFalse(SubmitConfirmation.isLostAnswer(KaspaHttpException(400, "bad tx")))
        assertFalse(SubmitConfirmation.isLostAnswer(KaspaHttpException(429, "rate limited")))
        assertFalse(SubmitConfirmation.isLostAnswer(IllegalStateException("fee too low")))

        val wrappedRejection = IllegalStateException("transaction is an orphan")
        wrappedRejection.addSuppressed(IOException("connection reset"))
        assertTrue(SubmitConfirmation.isLostAnswer(wrappedRejection))
    }

    @Test
    fun `an earlier try's lost answer still counts behind a later rejection`() {
        val rejection = IllegalStateException("transaction is an orphan")
        rejection.addSuppressed(IOException("connection reset"))
        assertTrue(SubmitConfirmation.isLostAnswer(rejection))
    }

    @Test
    fun `an already-in-mempool rejection of a transaction the network has is a sent transaction`() = runBlocking {
        var recovered: Exception? = null
        val id = SubmitConfirmation.submitOrConfirmKnown(
            txId,
            isKnown = { it == txId },
            onRecovered = { recovered = it }
        ) { throw IllegalStateException("transaction $txId is already in the mempool") }
        assertEquals(txId, id)
        assertTrue(recovered is IllegalStateException)
    }

    @Test
    fun `a timeout followed by a successful re-check is a sent transaction`() = runBlocking {
        val id = SubmitConfirmation.submitOrConfirmKnown(txId, isKnown = { true }) {
            withTimeout(1) { kotlinx.coroutines.delay(1_000); "never" }
        }
        assertEquals(txId, id)
    }

    @Test
    fun `a rejection of a transaction the network does not have is still a failure`() = runBlocking {
        val error = IllegalStateException("fee too low")
        try {
            SubmitConfirmation.submitOrConfirmKnown(txId, isKnown = { false }) { throw error }
            fail("expected the submit's own error")
        } catch (e: IllegalStateException) {
            assertSame(error, e)
        }
    }

    @Test
    fun `without a local id there is no lookup and the error stands`() = runBlocking {
        var lookups = 0
        try {
            SubmitConfirmation.submitOrConfirmKnown("", isKnown = { lookups++; true }) { throw IllegalStateException("x") }
            fail("expected the error")
        } catch (e: IllegalStateException) {
            assertEquals(0, lookups)
        }
    }

    @Test
    fun `a cancelled send stays cancelled`() = runBlocking {
        var lookups = 0
        try {
            SubmitConfirmation.submitOrConfirmKnown(txId, isKnown = { lookups++; true }) { throw CancellationException("gone") }
            fail("expected cancellation")
        } catch (e: CancellationException) {
            assertEquals(0, lookups)
        }
    }

    private fun retryRejection(message: String) = NodeRejectedTransactionException(message).apply {
        addSuppressed(IOException("deadline exceeded"))
    }

    @Test
    fun `after a lost answer, the retry hearing already-in-the-mempool for our own id is sent without a lookup`() = runBlocking {
        var lookups = 0
        var recovered: Exception? = null
        val id = SubmitConfirmation.submitOrConfirmKnown(
            txId,
            isKnown = { lookups++; false },
            onRecovered = { recovered = it },
            lookup = { lookups++; false },
            checkDelayMs = 0
        ) { throw retryRejection("Rejected transaction $txId: transaction $txId is already in the mempool") }
        assertEquals(txId, id)
        assertEquals(0, lookups)
        assertTrue(recovered is NodeRejectedTransactionException)
    }

    @Test
    fun `already accepted, or an input already spent by our own transaction, is sent`() {
        assertTrue(SubmitConfirmation.isOwnDuplicateRejection(
            IllegalStateException("Rejected transaction $txId: transaction $txId was already accepted by the consensus"), txId))
        assertTrue(SubmitConfirmation.isOwnDuplicateRejection(
            IllegalStateException("output (${"cd".repeat(32)}: 0) already spent by transaction ${txId.uppercase()} in the memory pool"), txId))
        val later = IllegalStateException("timeout")
        later.addSuppressed(IllegalStateException("transaction $txId is already in the mempool"))
        assertTrue(SubmitConfirmation.isOwnDuplicateRejection(later, txId))
    }

    @Test
    fun `a double spend by another transaction is not sent, whatever prefix names ours`() {
        val other = "ef".repeat(32)
        val e = IllegalStateException("Rejected transaction $txId: output (${"cd".repeat(32)}: 0) already spent by transaction $other in the memory pool")
        assertFalse(SubmitConfirmation.isOwnDuplicateRejection(e, txId))
        assertFalse(SubmitConfirmation.isOwnDuplicateRejection(IllegalStateException("transaction $other is already in the mempool"), txId))
        assertFalse(SubmitConfirmation.isOwnDuplicateRejection(IllegalStateException("transaction $txId is already in the mempool"), ""))
    }

    @Test
    fun `an orphan-pool hold is neither sent nor a failure`() = runBlocking {
        val held = IllegalStateException("Rejected transaction $txId: orphan transaction $txId is already in the orphan pool")
        assertFalse(SubmitConfirmation.isOwnDuplicateRejection(held, txId))
        assertTrue(SubmitConfirmation.isOwnOrphanDuplicate(held, txId))
        try {
            SubmitConfirmation.submitOrConfirmKnown(txId, isKnown = { false }) { throw held }
            fail("expected an unknown outcome")
        } catch (e: SendOutcomeUnknownException) {
            assertEquals(txId, e.txId)
        }
    }

    @Test
    fun `after a lost answer, any other rejection ends Not confirmed, not a failure`() = runBlocking {
        var lookups = 0
        try {
            SubmitConfirmation.submitOrConfirmKnown(
                txId,
                isKnown = { false },
                lookup = { lookups++; false },
                checkDelayMs = 0
            ) { throw retryRejection("Rejected transaction $txId: fee too low") }
            fail("expected an unknown outcome")
        } catch (e: SendOutcomeUnknownException) {
            assertEquals(txId, e.txId)
        }
        assertEquals(SubmitConfirmation.LOST_ANSWER_CHECKS, lookups)
    }

    @Test
    fun `a clean rejection a node holds only as an orphan is an unknown outcome`() = runBlocking {
        try {
            SubmitConfirmation.submitOrConfirmKnown(txId, isKnown = { false }, heldAsOrphan = { it == txId }) {
                throw NodeRejectedTransactionException("Rejected transaction $txId: fee too low")
            }
            fail("expected an unknown outcome")
        } catch (e: SendOutcomeUnknownException) {
            assertEquals(txId, e.txId)
        }
    }

    @Test
    fun `a clean rejection nobody holds is still a plain failure`() = runBlocking {
        val error = NodeRejectedTransactionException("Rejected transaction $txId: fee too low")
        try {
            SubmitConfirmation.submitOrConfirmKnown(txId, isKnown = { false }, heldAsOrphan = { false }) { throw error }
            fail("expected the submit's own error")
        } catch (e: NodeRejectedTransactionException) {
            assertSame(error, e)
        }
    }

    @Test
    fun `a rebuilt send within the margin of the Review's fee goes out`() {
        SendFeeCheck.check(listOf(100_000_000L), listOf(99_990_000L), expectedFeeSompi = 10_000L)
        SendFeeCheck.check(listOf(100_000_000L), listOf(99_989_000L), expectedFeeSompi = 10_000L)
        SendFeeCheck.check(listOf(100_000_000L), listOf(1L), expectedFeeSompi = null)
    }

    @Test
    fun `a rebuilt send paying more than the Review showed sends nothing`() {
        try {
            SendFeeCheck.check(listOf(50_000_000L, 50_000_000L), listOf(99_981_000L), expectedFeeSompi = 10_000L)
            fail("expected the fee change to stop the send")
        } catch (e: SendFeeChangedException) {
            assertEquals(19_000L, e.feeSompi)
            assertTrue(e.message!!.contains("0.00019"))
        }
    }

    @Test
    fun `pins the four REST node rejection strings with extra surrounding text`() = runBlocking {
        val spentInput = "${"cd".repeat(32)}:0"
        val inMempool = KaspaHttpException(
            400,
            """{"error":"Rejecting submission: transaction $txId is already in the mempool (relay)"}"""
        )
        val alreadyAccepted = KaspaHttpException(
            400,
            """{"error":"Consensus error: transaction $txId was already accepted by the consensus (block 123)"}"""
        )
        val spentInMempool = KaspaHttpException(
            400,
            """{"error":"Double spend: output $spentInput already spent by transaction $txId in the mempool (utxo busy)"}"""
        )
        val orphan = KaspaHttpException(
            400,
            """{"error":"Validation failure: transaction $txId is an orphan where orphan is disallowed (missing parent)"}"""
        )

        assertTrue(SubmitConfirmation.isOwnDuplicateRejection(inMempool, txId))
        assertTrue(SubmitConfirmation.isOwnDuplicateRejection(alreadyAccepted, txId))
        assertTrue(SubmitConfirmation.isOwnDuplicateRejection(spentInMempool, txId))
        assertFalse(SubmitConfirmation.isOwnDuplicateRejection(orphan, txId))
        assertTrue(SubmitConfirmation.isOrphanRejection(orphan))

        assertEquals(txId, SubmitConfirmation.submitOrConfirmKnown(txId, isKnown = { false }) { throw inMempool })
        assertEquals(txId, SubmitConfirmation.submitOrConfirmKnown(txId, isKnown = { false }) { throw alreadyAccepted })
        assertEquals(txId, SubmitConfirmation.submitOrConfirmKnown(txId, isKnown = { false }) { throw spentInMempool })
    }

    @Test
    fun `wrapped connect-phase IOException is not a lost answer unless a suppressed lost answer exists`() {
        val wrappedConnect = IOException("SOCKS5 proxy failed", ConnectException("connection refused"))
        assertTrue(SubmitConfirmation.neverConnected(wrappedConnect))
        assertFalse(SubmitConfirmation.isLostAnswer(wrappedConnect))

        val deeplyWrappedDns = IOException("outer", IOException("inner", UnknownHostException("no dns")))
        assertTrue(SubmitConfirmation.neverConnected(deeplyWrappedDns))
        assertFalse(SubmitConfirmation.isLostAnswer(deeplyWrappedDns))

        val wrappedWithSuppressedLost = IOException("SOCKS5 retry failed", ConnectException("connection refused")).apply {
            addSuppressed(IOException("earlier broken pipe"))
        }
        assertTrue(SubmitConfirmation.isLostAnswer(wrappedWithSuppressedLost))

        val causeWithSuppressedLost = IOException(
            "SOCKS5 retry failed",
            ConnectException("connection refused").apply {
                addSuppressed(SocketTimeoutException("prior read timed out"))
            }
        )
        assertTrue(SubmitConfirmation.isLostAnswer(causeWithSuppressedLost))
    }
}
