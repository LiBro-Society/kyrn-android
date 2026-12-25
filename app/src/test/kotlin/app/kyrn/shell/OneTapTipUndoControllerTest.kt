package app.kyrn.shell

import app.kyrn.feed.AlertGroup
import app.kyrn.feed.AlertGroupKind
import app.kyrn.feed.AlertTemplates
import app.kyrn.feed.AlertsLogic
import app.kyrn.kaspa.KaspaWalletEngine
import app.kyrn.kaspa.PaymentEndReason
import app.kyrn.kaspa.PaymentRecord
import app.kyrn.kaspa.PaymentStatus
import app.kyrn.kaspa.TipEvaluation
import app.kyrn.kaspa.TipIssue
import app.kyrn.kaspa.core.KaspaWalletKey
import app.kyrn.ui.kit.ToastController
import app.kyrn.ui.screens.post.TipState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OneTapTipUndoControllerTest {
    private val addrA = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
    private val addrB = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address

    private fun sampleTip(postId: String = "post-1") = PendingOneTapTip(
        postId = postId,
        recipientPubkey = "aa".repeat(32),
        recipientName = "Jon Reyes",
        kaspaAddress = addrB,
        amountSompi = 100_000_000L,
        expectedFeeSompi = 203_600L
    )

    @Test
    fun tapDoesNotCallEngineBeforeTimeoutAndSendsOnceAt3Seconds() = runTest {
        val commits = mutableListOf<PendingOneTapTip>()
        val controller = OneTapTipUndoController(
            scope = this,
            delayMs = OneTapTipUndoController.UNDO_DELAY_MS,
            onCommit = { commits += it }
        )

        assertTrue(controller.schedule(sampleTip("p1")))
        assertTrue(controller.isPending("p1"))
        assertEquals(setOf("p1"), controller.pendingPostIds.value)

        advanceTimeBy(2_999L)
        runCurrent()
        assertEquals(0, commits.size)
        assertTrue(controller.isPending("p1"))

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, commits.size)
        assertEquals("p1", commits.single().postId)
        assertFalse(controller.isPending("p1"))
        assertTrue(controller.pendingPostIds.value.isEmpty())
    }

    @Test
    fun undoWithin3SecondsCancelsAndNeverCallsEngine() = runTest {
        val commits = mutableListOf<PendingOneTapTip>()
        val controller = OneTapTipUndoController(
            scope = this,
            delayMs = OneTapTipUndoController.UNDO_DELAY_MS,
            onCommit = { commits += it }
        )

        assertTrue(controller.schedule(sampleTip("p2")))
        advanceTimeBy(1_500L)
        runCurrent()
        assertEquals(0, commits.size)

        assertTrue(controller.undo("p2"))
        assertFalse(controller.isPending("p2"))
        assertTrue(controller.pendingPostIds.value.isEmpty())

        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(0, commits.size)
    }

    @Test
    fun secondTapDuring3SecondWindowIsIgnored() = runTest {
        val commits = mutableListOf<PendingOneTapTip>()
        val controller = OneTapTipUndoController(
            scope = this,
            delayMs = OneTapTipUndoController.UNDO_DELAY_MS,
            onCommit = { commits += it }
        )

        assertTrue(controller.schedule(sampleTip("p3")))
        advanceTimeBy(500L)
        runCurrent()
        assertFalse(controller.schedule(sampleTip("p3")))

        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(1, commits.size)
    }

    @Test
    fun leavingScreenOrProcessDeathBeforeTimeoutPreventsSend() = runTest {
        val commits = mutableListOf<PendingOneTapTip>()
        val controller = OneTapTipUndoController(
            scope = this,
            delayMs = OneTapTipUndoController.UNDO_DELAY_MS,
            onCommit = { commits += it }
        )
        assertTrue(controller.schedule(sampleTip("p4")))
        advanceTimeBy(1_000L)
        runCurrent()
        controller.cancelAll()
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(0, commits.size)

        val dispatcher = StandardTestDispatcher(testScheduler)
        val ephemeralScope = CoroutineScope(SupervisorJob() + dispatcher)
        val ephemeralController = OneTapTipUndoController(
            scope = ephemeralScope,
            delayMs = OneTapTipUndoController.UNDO_DELAY_MS,
            onCommit = { commits += it }
        )
        assertTrue(ephemeralController.schedule(sampleTip("p5")))
        advanceTimeBy(2_000L)
        runCurrent()
        ephemeralScope.cancel()
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(0, commits.size)
    }

    @Test
    fun undoFollowedByImmediateRescheduleKeepsNewJobTrackedAndCancellable() = runTest {
        val commits = mutableListOf<PendingOneTapTip>()
        val controller = OneTapTipUndoController(
            scope = this,
            delayMs = OneTapTipUndoController.UNDO_DELAY_MS,
            onCommit = { commits += it }
        )
        assertTrue(controller.schedule(sampleTip("p-re")))
        assertTrue(controller.undo("p-re"))
        assertTrue(controller.schedule(sampleTip("p-re")))
        runCurrent()
        assertTrue(controller.isPending("p-re"))
        assertEquals(setOf("p-re"), controller.pendingPostIds.value)

        assertTrue(controller.undo("p-re"))
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(0, commits.size)
    }

    @Test
    fun canAutoSendOneTapBlocksActiveOrUncertainPriorTipOnSamePost() {
        val okEval = TipEvaluation(
            availableBalanceSompi = 500_000_000L,
            amountSompi = 100_000_000L,
            estimatedFeeSompi = 203_600L,
            issue = null
        )
        fun rec(status: PaymentStatus, reason: PaymentEndReason? = null, leftAt: Long? = null) = PaymentRecord(
            id = "tx-$status",
            txId = "ab".repeat(32),
            fromAddress = addrA,
            toAddress = addrB,
            amountSompi = 100_000_000L,
            feeSompi = 203_600L,
            status = status,
            endReason = reason,
            leftPhoneAtMs = leftAt,
            tipPostId = "post-prior"
        )

        for (activeStatus in listOf(
            PaymentStatus.SIGNED_OFFLINE,
            PaymentStatus.SENT,
            PaymentStatus.OUTCOME_UNKNOWN,
            PaymentStatus.NOT_CONFIRMED,
            PaymentStatus.ACCEPTED
        )) {
            val r = rec(activeStatus)
            assertFalse("Expected $activeStatus to block auto-send", TipHostLogic.canAutoSendOneTap(100_000_000L, okEval, false, r))
            assertEquals("in-progress", TipHostLogic.priorPaymentWarningForSheet(r, "in-progress"))
        }

        val uncertainExpired = rec(PaymentStatus.EXPIRED, PaymentEndReason.UNCERTAIN, leftAt = 1_000L)
        val rejectedAfter = rec(PaymentStatus.FAILED, PaymentEndReason.REJECTED_AFTER_LEAVING, leftAt = 1_000L)
        assertFalse(TipHostLogic.canAutoSendOneTap(100_000_000L, okEval, false, uncertainExpired))
        assertFalse(TipHostLogic.canAutoSendOneTap(100_000_000L, okEval, false, rejectedAfter))
        assertEquals(KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE, TipHostLogic.priorPaymentWarningForSheet(uncertainExpired, "in-progress"))
        assertEquals(KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE, TipHostLogic.priorPaymentWarningForSheet(rejectedAfter, "in-progress"))

        assertTrue(TipHostLogic.canAutoSendOneTap(100_000_000L, okEval, false, rec(PaymentStatus.EXPIRED, PaymentEndReason.SPENT_ELSEWHERE)))
        assertTrue(TipHostLogic.canAutoSendOneTap(100_000_000L, okEval, false, rec(PaymentStatus.FAILED, PaymentEndReason.CLEAN_REJECT)))
        assertTrue(TipHostLogic.canAutoSendOneTap(100_000_000L, okEval, false, rec(PaymentStatus.CONFIRMED)))
    }

    @Test
    fun canAutoSendOneTapFallsBackToSheetOnFirstTipHighFeeFoldedChangeOrInsufficient() {
        val okEval = TipEvaluation(
            availableBalanceSompi = 500_000_000L,
            amountSompi = 100_000_000L,
            estimatedFeeSompi = 203_600L,
            issue = null
        )
        assertTrue(TipHostLogic.canAutoSendOneTap(100_000_000L, okEval, highNetworkFee = false))
        assertFalse(TipHostLogic.canAutoSendOneTap(0L, okEval, highNetworkFee = false))
        assertFalse(TipHostLogic.canAutoSendOneTap(100_000_000L, okEval, highNetworkFee = true))
        assertFalse(
            TipHostLogic.canAutoSendOneTap(
                100_000_000L,
                okEval.copy(foldedChangeNotice = "0.2 KAS goes to the network as fee"),
                highNetworkFee = false
            )
        )
        assertFalse(
            TipHostLogic.canAutoSendOneTap(
                100_000_000L,
                okEval.copy(issue = TipIssue.NotEnoughKas(10_000_000L, 100_203_600L)),
                highNetworkFee = false
            )
        )
    }

    @Test
    fun tipStateForPostMapsAllPostAndPaymentStates() {
        fun rec(
            status: PaymentStatus,
            handedOffAtMs: Long? = null,
            createdAtMs: Long = 1_000L,
            reason: PaymentEndReason? = null,
            leftPhoneAtMs: Long? = null
        ) = PaymentRecord(
            id = "tx-$status",
            txId = "aa".repeat(32),
            fromAddress = addrA,
            toAddress = addrB,
            amountSompi = 500_000_000L,
            feeSompi = 203_600L,
            status = status,
            endReason = reason,
            tipPostId = "post-x",
            createdAtMs = createdAtMs,
            updatedAtMs = createdAtMs,
            leftPhoneAtMs = leftPhoneAtMs,
            handedOffAtMs = handedOffAtMs
        )

        assertEquals(TipState.Own, TipHostLogic.tipStateForPost(true, "post-x", setOf("post-x"), emptyList()))
        assertEquals(TipState.Ready, TipHostLogic.tipStateForPost(false, "post-x", emptySet(), emptyList()))
        assertEquals(TipState.Pending, TipHostLogic.tipStateForPost(false, "post-x", setOf("post-x"), emptyList()))
        assertEquals(TipState.Queued, TipHostLogic.tipStateForPost(false, "post-x", emptySet(), listOf(rec(PaymentStatus.SIGNED_OFFLINE))))
        assertEquals(TipState.Handed, TipHostLogic.tipStateForPost(false, "post-x", emptySet(), listOf(rec(PaymentStatus.SIGNED_OFFLINE, handedOffAtMs = 1_500L))))
        assertEquals(TipState.Sent, TipHostLogic.tipStateForPost(false, "post-x", emptySet(), listOf(rec(PaymentStatus.SENT))))
        assertEquals(TipState.Sent, TipHostLogic.tipStateForPost(false, "post-x", emptySet(), listOf(rec(PaymentStatus.ACCEPTED))))
        assertEquals(TipState.Sent, TipHostLogic.tipStateForPost(false, "post-x", emptySet(), listOf(rec(PaymentStatus.CONFIRMED))))
        assertEquals(TipState.Failed, TipHostLogic.tipStateForPost(false, "post-x", emptySet(), listOf(rec(PaymentStatus.FAILED, reason = PaymentEndReason.CLEAN_REJECT))))
        assertEquals(TipState.Failed, TipHostLogic.tipStateForPost(false, "post-x", emptySet(), listOf(rec(PaymentStatus.EXPIRED, reason = PaymentEndReason.SPENT_ELSEWHERE))))
        assertEquals(TipState.Sent, TipHostLogic.tipStateForPost(false, "post-x", emptySet(), listOf(rec(PaymentStatus.EXPIRED, reason = PaymentEndReason.UNCERTAIN, leftPhoneAtMs = 1_000L))))
        assertEquals(TipState.Sent, TipHostLogic.tipStateForPost(false, "post-x", emptySet(), listOf(rec(PaymentStatus.FAILED, reason = PaymentEndReason.REJECTED_AFTER_LEAVING, leftPhoneAtMs = 1_000L))))
        assertEquals("5", TipHostLogic.tipAmountLabelForPost("post-x", listOf(rec(PaymentStatus.SIGNED_OFFLINE)), 100_000_000L))
    }

    @Test
    fun unsignedTipAlertUsesNeutralTemplateWithoutSenderName() {
        val templates = AlertTemplates(
            liked = "%1\$s liked",
            likedOthers = "%1\$s and %2\$d",
            reposted = "%1\$s reposted",
            repostedOthers = "%1\$s and %2\$d",
            replied = "%1\$s replied",
            mentioned = "%1\$s mentioned",
            tipped = "%1\$s tipped you %2\$s \$KAS",
            tippedUnsigned = "Tip · %1\$s \$KAS"
        )
        val unsignedGroup = AlertGroup(
            id = "e1",
            kind = AlertGroupKind.TIP,
            actors = listOf(""),
            targetPostId = "post-1",
            amountText = "5",
            snippet = null,
            createdAt = 1_000,
            unread = true
        )
        assertEquals("Tip · 5 \$KAS", AlertsLogic.sentence(unsignedGroup, "", templates))

        val signedGroup = unsignedGroup.copy(actors = listOf("bb".repeat(32)))
        assertEquals("Jon tipped you 5 \$KAS", AlertsLogic.sentence(signedGroup, "Jon", templates))
    }

    @Test
    fun inFlightTipRegistrationHasZeroGapBetweenUndoExpiryAndLedgerWrite() = runTest {
        WalletSendScope.resetForTests()
        var sawPendingOrInFlightAtClear = false
        val controller = OneTapTipUndoController(
            scope = this,
            delayMs = OneTapTipUndoController.UNDO_DELAY_MS,
            onBeforeCommitClear = { tip ->
                WalletSendScope.beginInFlightTip(tip.postId)
                sawPendingOrInFlightAtClear = WalletSendScope.isTipInFlight(tip.postId)
            },
            onCommit = { tip ->
                assertTrue(WalletSendScope.isTipInFlight(tip.postId))
                assertTrue(TipHostLogic.postHasBlockingPayment(tip.postId, emptyList(), WalletSendScope.inFlightTipPostIds.value))
                assertEquals(
                    TipState.Pending,
                    TipHostLogic.tipStateForPost(false, tip.postId, emptySet(), emptyList(), WalletSendScope.inFlightTipPostIds.value)
                )
                WalletSendScope.endInFlightTip(tip.postId)
            }
        )
        assertTrue(controller.schedule(sampleTip("p-gap")))
        advanceTimeBy(OneTapTipUndoController.UNDO_DELAY_MS)
        runCurrent()
        assertTrue(sawPendingOrInFlightAtClear)
        assertTrue(controller.wasCommitted("p-gap"))
        assertFalse(WalletSendScope.isTipInFlight("p-gap"))
        WalletSendScope.resetForTests()
    }

    @Test
    fun cancelAllDoesNotMarkCommittedAndDismissIfSerialOnlyClearsMatchingToast() = runTest {
        val controller = OneTapTipUndoController(
            scope = this,
            delayMs = OneTapTipUndoController.UNDO_DELAY_MS,
            onCommit = {}
        )
        assertTrue(controller.schedule(sampleTip("p-leave")))
        assertTrue(controller.cancelAll())
        assertFalse(controller.wasCommitted("p-leave"))
        assertFalse(controller.cancelAll())

        val toasts = ToastController()
        val s1 = toasts.show("Tipping Jon 1 \$KAS", "Undo", 3000L) {}
        val s2 = toasts.show("Link copied")
        toasts.dismissIfSerial(s1)
        assertEquals("Link copied", toasts.current?.message)
        toasts.dismissIfSerial(s2)
        assertEquals(null, toasts.current)
    }

    @Test
    fun olderUncertainTipIsNotMaskedByNewerSafeFailedAttempt() {
        val uncertainOlder = PaymentRecord(
            id = "tx-1",
            txId = "11".repeat(32),
            fromAddress = addrA,
            toAddress = addrB,
            amountSompi = 100_000_000L,
            feeSompi = 203_600L,
            status = PaymentStatus.EXPIRED,
            endReason = PaymentEndReason.UNCERTAIN,
            leftPhoneAtMs = 1_000L,
            tipPostId = "post-uncertain",
            createdAtMs = 1_000L,
            updatedAtMs = 1_000L
        )
        val cleanRejectNewer = PaymentRecord(
            id = "tx-2",
            txId = "22".repeat(32),
            fromAddress = addrA,
            toAddress = addrB,
            amountSompi = 100_000_000L,
            feeSompi = 203_600L,
            status = PaymentStatus.FAILED,
            endReason = PaymentEndReason.CLEAN_REJECT,
            tipPostId = "post-uncertain",
            createdAtMs = 2_000L,
            updatedAtMs = 2_000L
        )
        val payments = listOf(uncertainOlder, cleanRejectNewer)
        assertTrue(TipHostLogic.postHasBlockingPayment("post-uncertain", payments))
        assertEquals(
            KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE,
            TipHostLogic.priorPaymentWarningForPost("post-uncertain", payments, "in-progress")
        )
        assertEquals(TipState.Sent, TipHostLogic.tipStateForPost(false, "post-uncertain", emptySet(), payments))
    }

    @Test
    fun tryLaunchExclusiveSendRejectsConcurrentSendAndReleasesStateOnCompletionAndError() = runTest {
        WalletSendScope.resetForTests()
        val gate = CompletableDeferred<Unit>()
        var firstRuns = 0
        var secondRuns = 0
        var thirdRuns = 0
        var caughtError: Throwable? = null
        val launchScope = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, err ->
                caughtError = err
            }
        )

        try {
            val first = WalletSendScope.tryLaunchExclusiveSend(postId = "post-excl", launchScope = launchScope) {
                firstRuns++
                gate.await()
            }
            assertNotNull(first)
            assertTrue(WalletSendScope.isSending.value)
            assertTrue(WalletSendScope.isTipInFlight("post-excl"))

            val second = WalletSendScope.tryLaunchExclusiveSend(postId = "post-excl", launchScope = launchScope) {
                secondRuns++
            }
            assertNull(second)
            runCurrent()
            assertEquals(1, firstRuns)
            assertEquals(0, secondRuns)

            gate.complete(Unit)
            runCurrent()
            assertFalse(WalletSendScope.isSending.value)
            assertFalse(WalletSendScope.isTipInFlight("post-excl"))

            val third = WalletSendScope.tryLaunchExclusiveSend(postId = "post-excl-err", launchScope = launchScope) {
                thirdRuns++
                throw IllegalStateException("simulated send failure")
            }
            assertNotNull(third)
            runCurrent()
            assertEquals(1, thirdRuns)
            assertNotNull(caughtError)
            assertFalse(WalletSendScope.isSending.value)
            assertFalse(WalletSendScope.isTipInFlight("post-excl-err"))
        } finally {
            launchScope.cancel()
            WalletSendScope.resetForTests()
        }
    }

    @Test
    fun oneTapCommitThroughLaunchSendWithAlreadyMarkedInFlightTipReleasesOnThrow() = runTest {
        WalletSendScope.resetForTests()
        var caughtError: Throwable? = null
        var sawActiveInsideBlock = false
        val launchScope = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, err ->
                caughtError = err
            }
        )
        try {
            val controller = OneTapTipUndoController(
                scope = this,
                delayMs = OneTapTipUndoController.UNDO_DELAY_MS,
                onBeforeCommitClear = { tip -> WalletSendScope.beginInFlightTip(tip.postId) },
                onCommit = { tip ->
                    WalletSendScope.launchSend(
                        postId = tip.postId,
                        alreadyMarkedInFlightTip = true,
                        launchScope = launchScope
                    ) {
                        sawActiveInsideBlock = WalletSendScope.isTipInFlight(tip.postId) &&
                            WalletSendScope.isSending.value
                        throw IllegalStateException("simulated broadcast failure")
                    }
                }
            )
            assertTrue(controller.schedule(sampleTip("p-throw")))
            advanceTimeBy(OneTapTipUndoController.UNDO_DELAY_MS)
            runCurrent()

            assertTrue(sawActiveInsideBlock)
            assertNotNull(caughtError)
            assertTrue(controller.wasCommitted("p-throw"))
            assertFalse(WalletSendScope.isTipInFlight("p-throw"))
            assertFalse(WalletSendScope.isSending.value)
        } finally {
            launchScope.cancel()
            WalletSendScope.resetForTests()
        }
    }

    @Test
    fun cancelledLaunchScopeReleasesSendCountAndInFlightTipImmediately() = runTest {
        WalletSendScope.resetForTests()
        val cancelledScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        cancelledScope.cancel()
        try {
            var blockRan = false
            val exclusiveJob = WalletSendScope.tryLaunchExclusiveSend(postId = "p-cancel-a", launchScope = cancelledScope) {
                blockRan = true
            }
            assertNotNull(exclusiveJob)
            runCurrent()
            assertFalse(blockRan)
            assertFalse(WalletSendScope.isSending.value)
            assertFalse(WalletSendScope.isTipInFlight("p-cancel-a"))

            val regularJob = WalletSendScope.launchSend(postId = "p-cancel-b", launchScope = cancelledScope) {
                blockRan = true
            }
            assertNotNull(regularJob)
            runCurrent()
            assertFalse(blockRan)
            assertFalse(WalletSendScope.isSending.value)
            assertFalse(WalletSendScope.isTipInFlight("p-cancel-b"))
        } finally {
            WalletSendScope.resetForTests()
        }
    }
}
