package com.bitchat.android.kaspa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KaspaPaymentLifecycleTest {

    private fun record(
        txId: String,
        status: PaymentStatus,
        createdAtMs: Long,
        updatedAtMs: Long = createdAtMs
    ) = PaymentRecord(
        id = txId,
        txId = txId,
        fromAddress = "kaspa:qz7ulu4c25dh7fzec9zjyrmlhnkzrg4wmf89q7gzr3gfrsj3uz6xjellj43pf",
        toAddress = "kaspa:qzn3qjzf2nzyd3zj303nk4sgv0aae42v3ufutk5xsxckfels57dxjjed4qvlx",
        amountSompi = 100_000_000L,
        feeSompi = 203_600L,
        status = status,
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs
    )

    @Test
    fun sortsPaymentsNewestFirstEvenWithTies() {
        val oldest = record("00".repeat(32), PaymentStatus.CONFIRMED, createdAtMs = 1_000L)
        val middle = record("11".repeat(32), PaymentStatus.ACCEPTED, createdAtMs = 2_000L)
        val newest = record("22".repeat(32), PaymentStatus.SIGNED_OFFLINE, createdAtMs = 3_000L)
        val sameTimeLaterUpdate = record("33".repeat(32), PaymentStatus.SENT, createdAtMs = 2_000L, updatedAtMs = 2_500L)

        val sorted = KaspaPaymentLifecycle.sortedNewestFirst(listOf(oldest, middle, newest, sameTimeLaterUpdate))
        assertEquals(
            listOf(newest.txId, sameTimeLaterUpdate.txId, middle.txId, oldest.txId),
            sorted.map { it.txId }
        )
    }

    @Test
    fun monotonicStateTransitionsAllowValidProgressionAndRejectRegressions() {
        assertTrue(KaspaPaymentLifecycle.canTransition(PaymentStatus.SIGNED_OFFLINE, PaymentStatus.SENT))
        assertTrue(KaspaPaymentLifecycle.canTransition(PaymentStatus.SIGNED_OFFLINE, PaymentStatus.EXPIRED))
        assertTrue(KaspaPaymentLifecycle.canTransition(PaymentStatus.SENT, PaymentStatus.ACCEPTED))
        assertTrue(KaspaPaymentLifecycle.canTransition(PaymentStatus.SENT, PaymentStatus.NOT_CONFIRMED))
        assertTrue(KaspaPaymentLifecycle.canTransition(PaymentStatus.NOT_CONFIRMED, PaymentStatus.ACCEPTED))
        assertTrue(KaspaPaymentLifecycle.canTransition(PaymentStatus.ACCEPTED, PaymentStatus.CONFIRMED))
        assertTrue(KaspaPaymentLifecycle.canTransition(PaymentStatus.OUTCOME_UNKNOWN, PaymentStatus.ACCEPTED))
        assertTrue(
            KaspaPaymentLifecycle.canTransition(
                PaymentStatus.FAILED,
                PaymentStatus.ACCEPTED,
                PaymentEndReason.REJECTED_AFTER_LEAVING
            )
        )

        assertFalse(KaspaPaymentLifecycle.canTransition(PaymentStatus.CONFIRMED, PaymentStatus.SENT))
        assertFalse(KaspaPaymentLifecycle.canTransition(PaymentStatus.EXPIRED, PaymentStatus.ACCEPTED))
        assertFalse(KaspaPaymentLifecycle.canTransition(PaymentStatus.ACCEPTED, PaymentStatus.SIGNED_OFFLINE))
        assertFalse(KaspaPaymentLifecycle.canTransition(PaymentStatus.ACCEPTED, PaymentStatus.FAILED))
        assertFalse(KaspaPaymentLifecycle.canTransition(PaymentStatus.ACCEPTED, PaymentStatus.EXPIRED))
        assertFalse(KaspaPaymentLifecycle.canTransition(PaymentStatus.ACCEPTED, PaymentStatus.NOT_CONFIRMED))
    }

    @Test
    fun makeNewPaymentAllowedOnlyByEndReasonAndDeliveryHistory() {
        val expiredPreBroadcast = record("10".repeat(32), PaymentStatus.EXPIRED, 1_000L).copy(
            endReason = PaymentEndReason.NEVER_LEFT
        )
        val expiredSpentElsewhere = record("11".repeat(32), PaymentStatus.EXPIRED, 1_000L).copy(
            broadcastAtMs = 2_000L,
            leftPhoneAtMs = 2_000L,
            statusDetail = KaspaWalletEngine.SPENT_ELSEWHERE_MESSAGE,
            endReason = PaymentEndReason.SPENT_ELSEWHERE
        )
        val expiredAfter24hTimeout = record("12".repeat(32), PaymentStatus.EXPIRED, 1_000L).copy(
            broadcastAtMs = 2_000L,
            leftPhoneAtMs = 2_000L,
            statusDetail = KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE,
            endReason = PaymentEndReason.UNCERTAIN
        )
        val cleanRejection = record("20".repeat(32), PaymentStatus.FAILED, 1_000L).copy(
            broadcastAtMs = null,
            endReason = PaymentEndReason.CLEAN_REJECT
        )
        val cleanRejectAfterHandoff = cleanRejection.copy(
            txId = "21".repeat(32),
            handedOffAtMs = 1_500L
        )
        val depNeverLeft = record("22".repeat(32), PaymentStatus.FAILED, 1_000L).copy(
            endReason = PaymentEndReason.DEPENDENCY
        )
        val depLeftPhone = depNeverLeft.copy(txId = "23".repeat(32), leftPhoneAtMs = 1_200L)
        val depHandedOff = depNeverLeft.copy(txId = "24".repeat(32), handedOffAtMs = 1_200L)
        val broadcastFailed = record("30".repeat(32), PaymentStatus.FAILED, 1_000L).copy(
            broadcastAtMs = 2_000L,
            leftPhoneAtMs = 2_000L,
            endReason = PaymentEndReason.REJECTED_AFTER_LEAVING
        )
        val terminalMissingReason = record("31".repeat(32), PaymentStatus.FAILED, 1_000L)
        val notConfirmed = record("40".repeat(32), PaymentStatus.NOT_CONFIRMED, 1_000L).copy(broadcastAtMs = 2_000L)
        val accepted = record("50".repeat(32), PaymentStatus.ACCEPTED, 1_000L).copy(broadcastAtMs = 2_000L)

        assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(expiredPreBroadcast))
        assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(expiredSpentElsewhere))
        assertEquals(
            "Another wallet already spent it",
            KaspaPaymentLifecycle.statusDescription(expiredSpentElsewhere)
        )
        assertEquals(
            "Another wallet already spent it",
            KaspaPaymentLifecycle.statusDescription(expiredSpentElsewhere.copy(statusDetail = null))
        )
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(expiredAfter24hTimeout))
        assertEquals(
            KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE,
            KaspaPaymentLifecycle.statusDescription(expiredAfter24hTimeout)
        )
        assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(cleanRejection))
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(cleanRejectAfterHandoff))
        assertEquals(
            KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE,
            KaspaPaymentLifecycle.statusDescription(cleanRejectAfterHandoff)
        )
        assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(depNeverLeft))
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(depLeftPhone))
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(depHandedOff))
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(broadcastFailed))
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(terminalMissingReason))
        assertEquals(
            KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE,
            KaspaPaymentLifecycle.statusDescription(broadcastFailed)
        )
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(notConfirmed))
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(accepted))
    }

    @Test
    fun handedOffOfflinePaymentShowsHandedLabelAndDescriptionUntilChainSettles() {
        val queued = record("60".repeat(32), PaymentStatus.SIGNED_OFFLINE, 1_000L)
        assertEquals("Signed (waiting for internet)", KaspaPaymentLifecycle.statusLabel(queued))
        assertEquals("Signed (waiting for internet)", KaspaPaymentLifecycle.statusDescription(queued))

        val handed = queued.copy(handedOffAtMs = 2_000L)
        assertEquals("Sent offline", KaspaPaymentLifecycle.statusLabel(handed))
        assertEquals("Sent offline", KaspaPaymentLifecycle.statusDescription(handed))
        assertEquals("Sent offline", KaspaPaymentLifecycle.HANDED_OFF_STATUS_LABEL)

        val sentAfterOnline = handed.copy(status = PaymentStatus.SENT, broadcastAtMs = 3_000L, leftPhoneAtMs = 3_000L)
        assertEquals("Sent", KaspaPaymentLifecycle.statusLabel(sentAfterOnline))

        val spentElsewhereAfterHandoff = handed.copy(
            status = PaymentStatus.EXPIRED,
            endReason = PaymentEndReason.SPENT_ELSEWHERE,
            statusDetail = KaspaWalletEngine.SPENT_ELSEWHERE_MESSAGE
        )
        assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(spentElsewhereAfterHandoff))
        assertEquals(
            "Another wallet already spent it",
            KaspaPaymentLifecycle.statusDescription(spentElsewhereAfterHandoff)
        )
    }

    @Test
    fun explorerUrlValidatesExact64HexTxId() {
        val txId = "1feb8b58162de1cac138a2061ce43c11f4d63d7b4195d4362016f3025d13e410"
        assertEquals(
            "https://explorer.kaspa.org/txs/$txId",
            KaspaPaymentLifecycle.explorerTransactionUrl("  ${txId.uppercase()} ")
        )
        assertNull(KaspaPaymentLifecycle.explorerTransactionUrl(""))
        assertNull(KaspaPaymentLifecycle.explorerTransactionUrl("1234"))
        assertNull(KaspaPaymentLifecycle.explorerTransactionUrl("1feb8b58?evil=1"))
    }
}
