package app.kyrn.shell

import app.kyrn.base.BaseConstants
import app.kyrn.base.BaseFeeModel
import app.kyrn.base.BaseFeeQuote
import app.kyrn.base.BasePaymentRecord
import app.kyrn.base.BasePaymentStatus
import app.kyrn.base.BaseSendAmountInput
import app.kyrn.base.BaseSendBlockReason
import app.kyrn.base.BaseSendEvaluation
import app.kyrn.base.BaseSendKind
import app.kyrn.base.BaseSendModel
import app.kyrn.base.Eip55
import app.kyrn.base.PriceClient
import app.kyrn.base.PriceSnapshot
import app.kyrn.feed.FeedDatabase
import app.kyrn.feed.FeedPost
import app.kyrn.feed.ProfileMetadata
import app.kyrn.feed.ui.PostMapping
import app.kyrn.kaspa.PaymentEndReason
import app.kyrn.kaspa.PaymentRecord
import app.kyrn.kaspa.PaymentStatus
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.post.TipState
import app.kyrn.ui.screens.post.isZeroTipCount
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.CompletableDeferred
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
import java.math.BigDecimal
import java.math.BigInteger

@OptIn(ExperimentalCoroutinesApi::class)
class TipOneTapBaseTest {
    private val validKaspa = "kaspa:qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqsxdsp6jf"
    private val senderBase = Eip55.normalize("0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90")!!
    private val recipientBase = Eip55.normalize("0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045")!!
    private val recipientBaseNew = Eip55.normalize("0xF278cF59F82eDcf871d630F28EcC8056f25C1cdb")!!
    private val accountA = "aa".repeat(32)
    private val accountB = "bb".repeat(32)
    private val authorPub = "cc".repeat(32)
    private val postId = "12ab".repeat(16)
    private val postIdUpper = postId.uppercase()
    private val otherPostId = "34cd".repeat(16)
    private val nowMs = 1_750_000_000_000L

    private fun freshPrices(kas: String = "0.028", eth: String = "2500"): PriceSnapshot =
        PriceSnapshot(
            kasUsd = BigDecimal(kas),
            ethUsd = BigDecimal(eth),
            updatedAtMs = nowMs - 60_000L
        )

    private fun stalePrices(): PriceSnapshot =
        PriceSnapshot(
            kasUsd = BigDecimal("0.028"),
            ethUsd = BigDecimal("2500"),
            updatedAtMs = nowMs - PriceClient.FRESH_TTL_MS - 1_000L
        )

    private fun normalFeeQuote(
        asset: AssetId = AssetId.USDC_BASE,
        gasLimit: Long = if (asset == AssetId.USDC_BASE) 65_000L else 21_000L,
        l1Wei: Long = 2_000_000_000_000L
    ): BaseFeeQuote = BaseFeeModel.quote(
        asset = asset,
        baseFeePerGas = BigInteger.valueOf(10_000_000L),
        maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
        estimatedGas = BigInteger.valueOf(gasLimit),
        l1FeeUpperBoundWei = BigInteger.valueOf(l1Wei),
        l1FeeWei = BigInteger.valueOf(l1Wei)
    )

    private fun highFeeQuote(asset: AssetId = AssetId.USDC_BASE): BaseFeeQuote = BaseFeeQuote(
        baseFeePerGas = BigInteger.valueOf(1_000_000_000L),
        maxPriorityFeePerGas = BigInteger.valueOf(100_000_000L),
        maxFeePerGas = BigInteger.valueOf(2_000_000_000L),
        gasLimit = BigInteger.valueOf(65_000L),
        l1FeeCeilingWei = BaseConstants.MAX_TOTAL_FEE_WEI.add(BigInteger.ONE),
        l1FeeEstimateWei = BaseConstants.MAX_TOTAL_FEE_WEI
    )

    private fun evalBaseTip(
        amount: AssetAmount,
        ethWei: BigInteger = BigInteger("10000000000000000"),
        usdcUnits: BigInteger = BigInteger.valueOf(10_000_000L),
        feeQuote: BaseFeeQuote? = normalFeeQuote(amount.asset),
        usdcRefQuote: BaseFeeQuote? = normalFeeQuote(AssetId.USDC_BASE)
    ): BaseSendEvaluation = BaseSendModel.evaluate(
        asset = amount.asset,
        amountInput = BaseSendAmountInput.Exact(amount),
        ethBalance = AssetAmount(AssetId.ETH_BASE, ethWei),
        usdcBalance = AssetAmount(AssetId.USDC_BASE, usdcUnits),
        feeQuote = feeQuote,
        prices = freshPrices(),
        usdcFeeQuote = usdcRefQuote,
        sendKind = BaseSendKind.TIP,
        nowMs = nowMs
    )

    private fun txHash(seedHex2: String): String = "0x" + seedHex2.repeat(32)

    private fun baseRecord(
        txHash: String = txHash("11"),
        asset: AssetId = AssetId.USDC_BASE,
        kind: BaseSendKind = BaseSendKind.TIP,
        nonce: Long = 0L,
        status: BasePaymentStatus = BasePaymentStatus.CONFIRMED,
        postId: String? = this.postId,
        replacedByTxHash: String? = null,
        cancelOfTxHash: String? = null,
        amountUnits: BigInteger = if (kind == BaseSendKind.CANCEL) BigInteger.ZERO else BigInteger.valueOf(1_000_000L),
        toAddr: String = if (kind == BaseSendKind.CANCEL) senderBase else recipientBase
    ): BasePaymentRecord {
        val gasLimit = BigInteger.valueOf(if (kind == BaseSendKind.CANCEL) 21_000L else 65_000L)
        val maxFeePerGas = BigInteger.valueOf(21_000_000L)
        val maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L)
        val l1FeeCeiling = BigInteger.valueOf(2_000_000_000_000L)
        val maxFeeWei = gasLimit.multiply(maxFeePerGas).add(l1FeeCeiling)
        return BasePaymentRecord(
            txHash = txHash,
            asset = if (kind == BaseSendKind.CANCEL) AssetId.ETH_BASE else asset,
            kind = kind,
            nonce = BigInteger.valueOf(nonce),
            rawTxHex = "0x02f800",
            fromAddr = senderBase,
            toAddr = toAddr,
            amountUnits = amountUnits,
            gasLimit = gasLimit,
            maxFeePerGas = maxFeePerGas,
            maxPriorityFeePerGas = maxPriorityFeePerGas,
            l1FeeCeilingWei = l1FeeCeiling,
            maxFeeWei = maxFeeWei,
            status = status,
            replacedByTxHash = replacedByTxHash,
            peerPubkey = authorPub,
            postId = postId,
            feeSpent = status == BasePaymentStatus.CONFIRMED,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
            cancelOfTxHash = cancelOfTxHash
        )
    }

    private fun kasRecord(
        status: PaymentStatus,
        postId: String? = this.postId,
        endReason: PaymentEndReason? = if (status == PaymentStatus.FAILED) PaymentEndReason.CLEAN_REJECT else null
    ): PaymentRecord = PaymentRecord(
        id = "kas-$status",
        txId = "99".repeat(32),
        fromAddress = validKaspa,
        toAddress = validKaspa,
        amountSompi = 100_000_000L,
        feeSompi = 200_000L,
        status = status,
        tipPostId = postId,
        endReason = endReason,
        createdAtMs = nowMs,
        updatedAtMs = nowMs
    )

    @Test
    fun canAutoSendBaseOneTapAllowedForUsdcAndEthWhenAllConditionsHold() {
        val oneUsdc = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))
        val usdcEval = evalBaseTip(oneUsdc)
        assertTrue(usdcEval.canSend)
        assertTrue(
            TipHostLogic.canAutoSendBaseOneTap(
                rememberedAsset = AssetId.USDC_BASE,
                rememberedAmount = oneUsdc,
                recipientAssets = setOf(AssetId.USDC_BASE, AssetId.ETH_BASE),
                hasBaseEngine = true,
                evaluation = usdcEval,
                hasBlockingPostPayment = false,
                anyUndoPending = false
            )
        )

        val smallEth = AssetAmount(AssetId.ETH_BASE, BigInteger("400000000000000"))
        val ethEval = evalBaseTip(smallEth)
        assertTrue(ethEval.canSend)
        assertTrue(
            TipHostLogic.canAutoSendBaseOneTap(
                rememberedAsset = AssetId.ETH_BASE,
                rememberedAmount = smallEth,
                recipientAssets = setOf(AssetId.KAS, AssetId.USDC_BASE, AssetId.ETH_BASE),
                hasBaseEngine = true,
                evaluation = ethEval,
                hasBlockingPostPayment = false,
                anyUndoPending = false
            )
        )
    }

    @Test
    fun canAutoSendBaseOneTapRefusedForMissingOrMismatchedRememberedAssetOrAmount() {
        val oneUsdc = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))
        val zeroUsdc = AssetAmount(AssetId.USDC_BASE, BigInteger.ZERO)
        val someEth = AssetAmount(AssetId.ETH_BASE, BigInteger("400000000000000"))
        val usdcEval = evalBaseTip(oneUsdc)
        val recipientAll = setOf(AssetId.KAS, AssetId.USDC_BASE, AssetId.ETH_BASE)

        assertFalse(
            TipHostLogic.canAutoSendBaseOneTap(null, oneUsdc, recipientAll, true, usdcEval, false, false)
        )
        assertFalse(
            TipHostLogic.canAutoSendBaseOneTap(AssetId.KAS, oneUsdc, recipientAll, true, usdcEval, false, false)
        )
        assertFalse(
            TipHostLogic.canAutoSendBaseOneTap(AssetId.USDC_BASE, null, recipientAll, true, usdcEval, false, false)
        )
        assertFalse(
            TipHostLogic.canAutoSendBaseOneTap(AssetId.USDC_BASE, zeroUsdc, recipientAll, true, usdcEval, false, false)
        )
        assertFalse(
            TipHostLogic.canAutoSendBaseOneTap(AssetId.USDC_BASE, someEth, recipientAll, true, usdcEval, false, false)
        )
    }

    @Test
    fun canAutoSendBaseOneTapRefusedForUnsupportedRecipientNoEngineSelfOrPendingUndo() {
        val oneUsdc = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))
        val usdcEval = evalBaseTip(oneUsdc)
        val baseOnly = setOf(AssetId.USDC_BASE, AssetId.ETH_BASE)

        assertFalse(
            TipHostLogic.canAutoSendBaseOneTap(AssetId.USDC_BASE, oneUsdc, setOf(AssetId.KAS), true, usdcEval, false, false)
        )
        assertFalse(
            TipHostLogic.canAutoSendBaseOneTap(AssetId.USDC_BASE, oneUsdc, emptySet(), true, usdcEval, false, false)
        )
        assertFalse(
            TipHostLogic.canAutoSendBaseOneTap(AssetId.USDC_BASE, oneUsdc, baseOnly, false, usdcEval, false, false)
        )
        assertFalse(
            TipHostLogic.canAutoSendBaseOneTap(
                AssetId.USDC_BASE, oneUsdc, baseOnly, true, usdcEval, false, false, isSelfBaseAddress = true
            )
        )
        assertFalse(
            TipHostLogic.canAutoSendBaseOneTap(AssetId.USDC_BASE, oneUsdc, baseOnly, true, usdcEval, false, anyUndoPending = true)
        )
    }

    @Test
    fun canAutoSendBaseOneTapRefusedForEveryEvaluationBlockReason() {
        val oneUsdc = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))
        val smallEth = AssetAmount(AssetId.ETH_BASE, BigInteger("400000000000000"))
        val baseOnly = setOf(AssetId.USDC_BASE, AssetId.ETH_BASE)

        assertFalse(
            TipHostLogic.canAutoSendBaseOneTap(AssetId.USDC_BASE, oneUsdc, baseOnly, true, null, false, false)
        )

        val lowUsdcEval = evalBaseTip(oneUsdc, usdcUnits = BigInteger.valueOf(500_000L))
        assertEquals(BaseSendBlockReason.INSUFFICIENT_BALANCE, lowUsdcEval.blockReason)
        assertFalse(lowUsdcEval.canSend)
        assertFalse(
            TipHostLogic.canAutoSendBaseOneTap(AssetId.USDC_BASE, oneUsdc, baseOnly, true, lowUsdcEval, false, false)
        )

        val noEthForFeeEval = evalBaseTip(oneUsdc, ethWei = BigInteger.valueOf(1_000L))
        assertEquals(BaseSendBlockReason.INSUFFICIENT_ETH_FOR_FEE, noEthForFeeEval.blockReason)
        assertFalse(noEthForFeeEval.canSend)
        assertFalse(
            TipHostLogic.canAutoSendBaseOneTap(AssetId.USDC_BASE, oneUsdc, baseOnly, true, noEthForFeeEval, false, false)
        )

        val ethFeeQuote = normalFeeQuote(AssetId.ETH_BASE)
        val usdcRefQuote = normalFeeQuote(AssetId.USDC_BASE)
        val reserve = BaseFeeModel.ethFeeReserveWei(usdcRefQuote.feeCeilingWei)
        val justShortOfReserveEth = smallEth.units.add(ethFeeQuote.feeCeilingWei).add(reserve).subtract(BigInteger.ONE)
        val ethUnderReserveEval = evalBaseTip(
            amount = smallEth,
            ethWei = justShortOfReserveEth,
            feeQuote = ethFeeQuote,
            usdcRefQuote = usdcRefQuote
        )
        assertEquals(BaseSendBlockReason.INSUFFICIENT_BALANCE, ethUnderReserveEval.blockReason)
        assertFalse(ethUnderReserveEval.canSend)
        assertFalse(
            TipHostLogic.canAutoSendBaseOneTap(AssetId.ETH_BASE, smallEth, baseOnly, true, ethUnderReserveEval, false, false)
        )

        val feesTooHighEval = evalBaseTip(oneUsdc, feeQuote = highFeeQuote(AssetId.USDC_BASE))
        assertEquals(BaseSendBlockReason.FEES_TOO_HIGH, feesTooHighEval.blockReason)
        assertFalse(feesTooHighEval.canSend)
        assertFalse(
            TipHostLogic.canAutoSendBaseOneTap(AssetId.USDC_BASE, oneUsdc, baseOnly, true, feesTooHighEval, false, false)
        )
    }

    @Test
    fun baseBlockingRowRuleBlocksOpenTipsAndMirrorsKasForConfirmedRows() {
        val oneUsdc = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))
        val usdcEval = evalBaseTip(oneUsdc)
        val baseOnly = setOf(AssetId.USDC_BASE, AssetId.ETH_BASE)

        val submitting = listOf(baseRecord(status = BasePaymentStatus.SUBMITTING, postId = postIdUpper))
        assertTrue(TipHostLogic.postHasBlockingPayment(postId, emptyList(), basePayments = submitting))
        assertFalse(
            TipHostLogic.canAutoSendBaseOneTap(
                AssetId.USDC_BASE, oneUsdc, baseOnly, true, usdcEval,
                hasBlockingPostPayment = TipHostLogic.postHasBlockingPayment(postId, emptyList(), basePayments = submitting),
                anyUndoPending = false
            )
        )
        assertEquals(
            "in-progress",
            TipHostLogic.priorPaymentWarningForPost(postId, emptyList(), "in-progress", basePayments = submitting)
        )

        val pending = listOf(baseRecord(status = BasePaymentStatus.PENDING, postId = postId))
        assertTrue(TipHostLogic.postHasBlockingPayment(postId, emptyList(), basePayments = pending))
        assertEquals(
            "in-progress",
            TipHostLogic.priorPaymentWarningForPost(postId, emptyList(), "in-progress", basePayments = pending)
        )

        val confirmed = listOf(baseRecord(status = BasePaymentStatus.CONFIRMED, postId = postId))
        assertFalse(TipHostLogic.postHasBlockingPayment(postId, emptyList(), basePayments = confirmed))
        assertNull(TipHostLogic.priorPaymentWarningForPost(postId, emptyList(), "in-progress", basePayments = confirmed))
        assertTrue(
            TipHostLogic.canAutoSendBaseOneTap(
                AssetId.USDC_BASE, oneUsdc, baseOnly, true, usdcEval,
                hasBlockingPostPayment = TipHostLogic.postHasBlockingPayment(postId, emptyList(), basePayments = confirmed),
                anyUndoPending = false
            )
        )

        for (nonBlockingStatus in listOf(BasePaymentStatus.FAILED, BasePaymentStatus.DROPPED, BasePaymentStatus.REPLACED)) {
            val rows = listOf(baseRecord(status = nonBlockingStatus, postId = postId))
            assertFalse(
                "Status $nonBlockingStatus should not block",
                TipHostLogic.postHasBlockingPayment(postId, emptyList(), basePayments = rows)
            )
        }

        val nonMatching = listOf(
            baseRecord(txHash = txHash("21"), status = BasePaymentStatus.PENDING, postId = otherPostId),
            baseRecord(txHash = txHash("22"), status = BasePaymentStatus.PENDING, kind = BaseSendKind.SEND, postId = postId),
            baseRecord(txHash = txHash("23"), status = BasePaymentStatus.PENDING, kind = BaseSendKind.CHAT_PAY, postId = postId),
            baseRecord(txHash = txHash("24"), status = BasePaymentStatus.PENDING, postId = null)
        )
        assertFalse(TipHostLogic.postHasBlockingPayment(postId, emptyList(), basePayments = nonMatching))
    }

    @Test
    fun baseOneTapUndoBeforeDelayNeverCommitsAfterDelayCommitsOnceAndBlocksDuplicateSchedule() = runTest {
        val committed = mutableListOf<PendingOneTapTip>()
        val controller = OneTapTipUndoController(
            scope = this,
            delayMs = OneTapTipUndoController.UNDO_DELAY_MS,
            onCommit = { tip -> committed += tip }
        )
        val baseTip = PendingOneTapTip(
            postId = postId,
            recipientPubkey = authorPub,
            recipientName = "Maya Okafor",
            asset = AssetId.USDC_BASE,
            baseAddress = recipientBase,
            baseAmount = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L)),
            accountPubkey = accountA
        )

        assertTrue(controller.schedule(baseTip))
        assertFalse(controller.schedule(baseTip))
        advanceTimeBy(OneTapTipUndoController.UNDO_DELAY_MS - 1L)
        runCurrent()
        assertEquals(0, committed.size)
        assertTrue(controller.undo(postId))
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(0, committed.size)
        assertFalse(controller.wasCommitted(postId))

        assertTrue(controller.schedule(baseTip))
        advanceTimeBy(OneTapTipUndoController.UNDO_DELAY_MS - 1L)
        runCurrent()
        assertEquals(0, committed.size)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, committed.size)
        assertEquals(AssetId.USDC_BASE, committed.single().asset)
        assertEquals(recipientBase, committed.single().baseAddress)
        assertEquals(BigInteger.valueOf(1_000_000L), committed.single().baseAmount?.units)
        assertEquals(accountA, committed.single().accountPubkey)
        assertTrue(controller.wasCommitted(postId))
    }

    @Test
    fun tryLaunchExclusiveSendWithAlreadyMarkedInFlightTipDoesNotLeakCount() = runTest {
        WalletSendScope.resetForTests()
        val gate = CompletableDeferred<Unit>()
        val launchScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            WalletSendScope.beginInFlightTip(postId)
            assertTrue(WalletSendScope.isTipInFlight(postId))

            val job = WalletSendScope.tryLaunchExclusiveSend(
                postId = postId,
                alreadyMarkedInFlightTip = true,
                launchScope = launchScope
            ) {
                gate.await()
            }
            assertNotNull(job)
            assertTrue(WalletSendScope.isSending.value)
            assertTrue(WalletSendScope.isTipInFlight(postId))

            gate.complete(Unit)
            runCurrent()
            assertFalse(WalletSendScope.isSending.value)
            assertFalse(WalletSendScope.isTipInFlight(postId))
        } finally {
            launchScope.cancel()
            WalletSendScope.resetForTests()
        }
    }

    @Test
    fun evaluateBaseOneTapCommitChecksAccountWipeEngineProfileAndFreshEvaluation() {
        val oneUsdc = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))
        val goodEval = evalBaseTip(oneUsdc)
        val blockedEval = evalBaseTip(oneUsdc, usdcUnits = BigInteger.ZERO)
        val unchangedProfile = ProfileMetadata.parse("""{"name":"Maya","base_address":"$recipientBase"}""")!!
        val changedProfile = ProfileMetadata.parse("""{"name":"Maya","base_address":"$recipientBaseNew"}""")!!
        val removedBaseProfile = ProfileMetadata.parse("""{"name":"Maya","kaspa_address":"$validKaspa"}""")!!
        val bridgedByTagProfile = ProfileMetadata.parse(
            NostrEvent(
                pubkey = authorPub,
                createdAt = 1_750_000_000,
                kind = NostrKind.METADATA,
                tags = listOf(listOf("proxy", "at://did:plc:example/app.bsky.actor.profile/self", "atproto")),
                content = """{"name":"Maya","base_address":"$recipientBase"}"""
            )
        )!!
        val bridgedByAboutProfile = ProfileMetadata.parse(
            """{"name":"Maya","about":"Bridged from Mastodon","base_address":"$recipientBase"}"""
        )!!

        assertEquals(
            BaseOneTapCommitDecision.AbortUnavailable,
            TipHostLogic.evaluateBaseOneTapCommit(
                scheduledAccountPubkey = accountA,
                currentAccountPubkey = accountB,
                isWiping = false,
                hasBaseEngine = true,
                scheduledBaseAddress = recipientBase,
                latestProfile = unchangedProfile,
                freshEvaluation = goodEval
            )
        )

        assertEquals(
            BaseOneTapCommitDecision.AbortUnavailable,
            TipHostLogic.evaluateBaseOneTapCommit(
                scheduledAccountPubkey = accountA,
                currentAccountPubkey = accountA,
                isWiping = true,
                hasBaseEngine = true,
                scheduledBaseAddress = recipientBase,
                latestProfile = unchangedProfile,
                freshEvaluation = goodEval
            )
        )

        assertEquals(
            BaseOneTapCommitDecision.AbortUnavailable,
            TipHostLogic.evaluateBaseOneTapCommit(
                scheduledAccountPubkey = accountA,
                currentAccountPubkey = accountA,
                isWiping = false,
                hasBaseEngine = false,
                scheduledBaseAddress = recipientBase,
                latestProfile = unchangedProfile,
                freshEvaluation = goodEval
            )
        )

        assertEquals(
            BaseOneTapCommitDecision.DivertToSheet(BaseOneTapDivertReason.RECIPIENT_BRIDGED),
            TipHostLogic.evaluateBaseOneTapCommit(
                scheduledAccountPubkey = accountA,
                currentAccountPubkey = accountA,
                isWiping = false,
                hasBaseEngine = true,
                scheduledBaseAddress = recipientBase,
                latestProfile = bridgedByTagProfile,
                freshEvaluation = goodEval
            )
        )
        assertEquals(
            BaseOneTapCommitDecision.DivertToSheet(BaseOneTapDivertReason.RECIPIENT_BRIDGED),
            TipHostLogic.evaluateBaseOneTapCommit(
                scheduledAccountPubkey = accountA,
                currentAccountPubkey = accountA,
                isWiping = false,
                hasBaseEngine = true,
                scheduledBaseAddress = recipientBase,
                latestProfile = bridgedByAboutProfile,
                freshEvaluation = goodEval
            )
        )

        assertEquals(
            BaseOneTapCommitDecision.DivertToSheet(BaseOneTapDivertReason.ADDRESS_REMOVED),
            TipHostLogic.evaluateBaseOneTapCommit(
                scheduledAccountPubkey = accountA,
                currentAccountPubkey = accountA,
                isWiping = false,
                hasBaseEngine = true,
                scheduledBaseAddress = recipientBase,
                latestProfile = removedBaseProfile,
                freshEvaluation = goodEval
            )
        )

        assertEquals(
            BaseOneTapCommitDecision.DivertToSheet(BaseOneTapDivertReason.ADDRESS_CHANGED),
            TipHostLogic.evaluateBaseOneTapCommit(
                scheduledAccountPubkey = accountA,
                currentAccountPubkey = accountA,
                isWiping = false,
                hasBaseEngine = true,
                scheduledBaseAddress = recipientBase,
                latestProfile = changedProfile,
                freshEvaluation = goodEval
            )
        )

        assertEquals(
            BaseOneTapCommitDecision.DivertToSheet(BaseOneTapDivertReason.EVALUATION_BLOCKED),
            TipHostLogic.evaluateBaseOneTapCommit(
                scheduledAccountPubkey = accountA,
                currentAccountPubkey = accountA,
                isWiping = false,
                hasBaseEngine = true,
                scheduledBaseAddress = recipientBase,
                latestProfile = unchangedProfile,
                freshEvaluation = blockedEval
            )
        )
        assertEquals(
            BaseOneTapCommitDecision.DivertToSheet(BaseOneTapDivertReason.EVALUATION_BLOCKED),
            TipHostLogic.evaluateBaseOneTapCommit(
                scheduledAccountPubkey = accountA,
                currentAccountPubkey = accountA,
                isWiping = false,
                hasBaseEngine = true,
                scheduledBaseAddress = recipientBase,
                latestProfile = unchangedProfile,
                freshEvaluation = null
            )
        )

        assertEquals(
            BaseOneTapCommitDecision.Proceed,
            TipHostLogic.evaluateBaseOneTapCommit(
                scheduledAccountPubkey = accountA,
                currentAccountPubkey = accountA.uppercase(),
                isWiping = false,
                hasBaseEngine = true,
                scheduledBaseAddress = recipientBase.lowercase(),
                latestProfile = unchangedProfile,
                freshEvaluation = goodEval
            )
        )
    }

    @Test
    fun tipStateForPostMapsBaseStatusesReplacementsPrecedenceAndTippedByMe() {
        assertEquals(
            TipState.Pending,
            TipHostLogic.tipStateForPost(
                isOwn = false, postId = postId, pendingUndoPostIds = emptySet(), payments = emptyList(),
                basePayments = listOf(baseRecord(status = BasePaymentStatus.SUBMITTING))
            )
        )
        assertEquals(
            TipState.Sent,
            TipHostLogic.tipStateForPost(
                isOwn = false, postId = postId, pendingUndoPostIds = emptySet(), payments = emptyList(),
                basePayments = listOf(baseRecord(status = BasePaymentStatus.PENDING))
            )
        )
        assertEquals(
            TipState.Sent,
            TipHostLogic.tipStateForPost(
                isOwn = false, postId = postId, pendingUndoPostIds = emptySet(), payments = emptyList(),
                basePayments = listOf(baseRecord(status = BasePaymentStatus.CONFIRMED))
            )
        )

        val failedState = TipHostLogic.tipStateForPost(
            isOwn = false, postId = postId, pendingUndoPostIds = emptySet(), payments = emptyList(),
            basePayments = listOf(baseRecord(status = BasePaymentStatus.FAILED))
        )
        assertEquals(TipState.Failed, failedState)
        assertFalse(TipHostLogic.isTippedMark(failedState))

        val droppedState = TipHostLogic.tipStateForPost(
            isOwn = false, postId = postId, pendingUndoPostIds = emptySet(), payments = emptyList(),
            basePayments = listOf(baseRecord(status = BasePaymentStatus.DROPPED))
        )
        assertEquals(TipState.Failed, droppedState)
        assertFalse(TipHostLogic.isTippedMark(droppedState))

        val origHash = txHash("31")
        val bumpHash = txHash("32")
        val replacedByBump = listOf(
            baseRecord(txHash = origHash, nonce = 5L, status = BasePaymentStatus.REPLACED, postId = postId, replacedByTxHash = bumpHash),
            baseRecord(txHash = bumpHash, nonce = 5L, status = BasePaymentStatus.CONFIRMED, postId = null)
        )
        assertEquals(
            TipState.Sent,
            TipHostLogic.tipStateForPost(
                isOwn = false, postId = postId, pendingUndoPostIds = emptySet(), payments = emptyList(),
                basePayments = replacedByBump
            )
        )

        val cancelOrigHash = txHash("41")
        val cancelHash = txHash("42")
        val replacedByCancel = listOf(
            baseRecord(txHash = cancelOrigHash, nonce = 6L, status = BasePaymentStatus.REPLACED, postId = postId, replacedByTxHash = cancelHash),
            baseRecord(
                txHash = cancelHash,
                kind = BaseSendKind.CANCEL,
                nonce = 6L,
                status = BasePaymentStatus.CONFIRMED,
                postId = null,
                cancelOfTxHash = cancelOrigHash
            )
        )
        val cancelledState = TipHostLogic.tipStateForPost(
            isOwn = false, postId = postId, pendingUndoPostIds = emptySet(), payments = emptyList(),
            basePayments = replacedByCancel
        )
        assertEquals(TipState.Ready, cancelledState)
        assertFalse(TipHostLogic.isTippedMark(cancelledState))

        val failedWithVerifiedReceipt = TipHostLogic.tipStateForPost(
            isOwn = false, postId = postId, pendingUndoPostIds = emptySet(), payments = emptyList(),
            basePayments = listOf(baseRecord(status = BasePaymentStatus.FAILED)),
            tippedByMe = true
        )
        assertEquals(TipState.Sent, failedWithVerifiedReceipt)

        assertEquals(
            TipState.Sent,
            TipHostLogic.tipStateForPost(
                isOwn = false, postId = postId, pendingUndoPostIds = emptySet(),
                payments = listOf(kasRecord(PaymentStatus.CONFIRMED)),
                basePayments = listOf(baseRecord(status = BasePaymentStatus.FAILED))
            )
        )
        assertEquals(
            TipState.Sent,
            TipHostLogic.tipStateForPost(
                isOwn = false, postId = postId, pendingUndoPostIds = emptySet(),
                payments = listOf(kasRecord(PaymentStatus.FAILED)),
                basePayments = listOf(baseRecord(status = BasePaymentStatus.CONFIRMED))
            )
        )

        assertEquals(
            TipState.Sent,
            TipHostLogic.tipStateForPost(
                isOwn = false, postId = postId, pendingUndoPostIds = emptySet(), payments = emptyList(),
                basePayments = emptyList(), tippedByMe = true
            )
        )
        assertEquals(
            TipState.Ready,
            TipHostLogic.tipStateForPost(
                isOwn = false, postId = postId, pendingUndoPostIds = emptySet(), payments = emptyList(),
                basePayments = emptyList(), tippedByMe = false
            )
        )

        val ignoredRows = listOf(
            baseRecord(txHash = txHash("51"), status = BasePaymentStatus.CONFIRMED, postId = otherPostId),
            baseRecord(txHash = txHash("52"), kind = BaseSendKind.CHAT_PAY, status = BasePaymentStatus.CONFIRMED, postId = postId),
            baseRecord(txHash = txHash("53"), kind = BaseSendKind.SEND, status = BasePaymentStatus.CONFIRMED, postId = postId),
            baseRecord(txHash = txHash("54"), kind = BaseSendKind.TIP, status = BasePaymentStatus.CONFIRMED, postId = null)
        )
        assertEquals(
            TipState.Ready,
            TipHostLogic.tipStateForPost(
                isOwn = false, postId = postId, pendingUndoPostIds = emptySet(), payments = emptyList(),
                basePayments = ignoredRows, tippedByMe = false
            )
        )

        assertEquals(
            TipState.Sent,
            TipHostLogic.tipStateForPost(
                isOwn = false, postId = postIdUpper, pendingUndoPostIds = emptySet(), payments = emptyList(),
                basePayments = listOf(baseRecord(status = BasePaymentStatus.CONFIRMED, postId = postId.lowercase()))
            )
        )

        assertTrue(TipHostLogic.isTippedMark(TipState.Pending))
        assertTrue(TipHostLogic.isTippedMark(TipState.Sent))
        assertTrue(TipHostLogic.isTippedMark(TipState.Handed))
        assertTrue(TipHostLogic.isTippedMark(TipState.Queued))
        assertFalse(TipHostLogic.isTippedMark(TipState.Ready))
        assertFalse(TipHostLogic.isTippedMark(TipState.Failed))
        assertFalse(TipHostLogic.isTippedMark(TipState.Own))
    }

    @Test
    fun postMappingCanTipHidesForIneligibleProfilesAndShowsForEligibleOrOwn() {
        val post = FeedPost(
            id = postId,
            pubkey = authorPub,
            createdAt = 1_750_000_000,
            text = "Hello mesh"
        )
        val emptyStats = FeedDatabase.PostStats()

        fun mapWith(profile: app.kyrn.feed.ProfileData?, me: String? = accountA) = PostMapping.toUi(
            post = post,
            profile = profile,
            stats = emptyStats,
            me = me,
            nowSeconds = 1_750_000_060L,
            imeta = emptyList(),
            picturesHiddenByUser = false,
            pending = null
        )

        assertFalse(mapWith(null).canTip)

        val noAddr = ProfileMetadata.parse("""{"name":"NoAddr"}""")!!
        assertFalse(mapWith(noAddr).canTip)

        val bridgedTag = ProfileMetadata.parse(
            NostrEvent(
                pubkey = authorPub,
                createdAt = 1_750_000_000,
                kind = NostrKind.METADATA,
                tags = listOf(listOf("proxy", "at://did:plc:example/app.bsky.actor.profile/self", "atproto")),
                content = """{"name":"Bridged","kaspa_address":"$validKaspa","base_address":"$recipientBase"}"""
            )
        )!!
        assertFalse(mapWith(bridgedTag).canTip)

        val bridgedAbout = ProfileMetadata.parse(
            """{"name":"Bridged","about":"Bridged from Bluesky","kaspa_address":"$validKaspa"}"""
        )!!
        assertFalse(mapWith(bridgedAbout).canTip)

        val kasOnly = ProfileMetadata.parse("""{"name":"Kas","kaspa_address":"$validKaspa"}""")!!
        assertTrue(mapWith(kasOnly).canTip)

        val baseOnly = ProfileMetadata.parse("""{"name":"Base","base_address":"$recipientBase"}""")!!
        assertTrue(mapWith(baseOnly).canTip)

        val both = ProfileMetadata.parse(
            """{"name":"Both","kaspa_address":"$validKaspa","base_address":"$recipientBase"}"""
        )!!
        assertTrue(mapWith(both).canTip)

        val ownUi = mapWith(null, me = authorPub)
        assertEquals(TipState.Own, ownUi.tipState)
        assertTrue(ownUi.canTip)
    }

    @Test
    fun tipAmountLabelAndZeroTipCountHelperMatchExpectedFormats() {
        val oneUsdc = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_000_000L))
        val ethAmt = AssetAmount(AssetId.ETH_BASE, BigInteger("400000000000000"))

        assertEquals("$1 in USDC", TipAssetLogic.tipAmountLabel(oneUsdc, freshPrices(), nowMs))
        assertEquals("Tip $1 in USDC", TipAssetLogic.tipButtonLabel(oneUsdc, freshPrices(), nowMs))
        assertEquals("$1 in ETH", TipAssetLogic.tipAmountLabel(ethAmt, freshPrices(), nowMs))
        assertEquals("0.0004 ETH", TipAssetLogic.tipAmountLabel(ethAmt, stalePrices(), nowMs))

        assertTrue(isZeroTipCount("0"))
        assertTrue(isZeroTipCount(" 0 "))
        assertTrue(isZeroTipCount(""))
        assertFalse(isZeroTipCount("1"))
        assertFalse(isZeroTipCount("0.5"))
        assertFalse(isZeroTipCount("14"))
    }

    @Test
    fun dollarCoinIconsBuildCleanlyAndAreRegisteredInAppIcons() {
        val resting = AppIcons.DollarCoin
        val active = AppIcons.DollarCoinActive
        assertEquals("DollarCoin", resting.name)
        assertEquals("DollarCoinActive", active.name)
        assertEquals(24f, resting.viewportWidth, 0.001f)
        assertEquals(24f, resting.viewportHeight, 0.001f)
        assertEquals(24f, active.viewportWidth, 0.001f)
        assertEquals(24f, active.viewportHeight, 0.001f)
        assertTrue(AppIcons.all.any { it.first == "DollarCoin" })
        assertTrue(AppIcons.all.any { it.first == "DollarCoinActive" })
    }
}
