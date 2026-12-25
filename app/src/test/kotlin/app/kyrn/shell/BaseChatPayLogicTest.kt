package app.kyrn.shell

import app.kyrn.base.BasePaymentRecord
import app.kyrn.base.BasePaymentStatus
import app.kyrn.base.BaseSendFailureReason
import app.kyrn.base.BaseSendKind
import app.kyrn.base.BaseSendOutcome
import app.kyrn.base.PriceSnapshot
import app.kyrn.ui.screens.chat.BaseChatCardStatus
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger

class BaseChatPayLogicTest {
    private companion object {
        const val ADDR_A = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val RECIPIENT = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        const val PEER_KASPA = "kaspa:qexample"
        const val NOW_MS = 2_000_000L
        const val FRESH_AT_MS = NOW_MS - 60_000L
        const val LONG_AGO_MS = NOW_MS - 3_600_000L
        const val RAW_TX = "0x02f86b"
        val GAS_LIMIT_USDC: BigInteger = BigInteger.valueOf(72_000L)
        val GAS_LIMIT_ETH: BigInteger = BigInteger.valueOf(21_000L)
        val MAX_FEE_GAS: BigInteger = BigInteger.valueOf(11_000_000L)
        val PRIORITY_GAS: BigInteger = BigInteger.valueOf(1_000_000L)
        val L1_CEILING: BigInteger = BigInteger.valueOf(1_000_000_000_000L)
    }

    private fun hash(byteHex: String): String = "0x" + byteHex.repeat(32)

    private fun usdc(units: Long): AssetAmount = AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(units))

    private fun freshPrices(ethUsd: String = "3000"): PriceSnapshot = PriceSnapshot(
        kasUsd = BigDecimal("0.028"),
        ethUsd = BigDecimal(ethUsd),
        kasUpdatedAtMs = FRESH_AT_MS,
        ethUpdatedAtMs = FRESH_AT_MS
    )

    private fun chatRecord(
        txHash: String = hash("aa"),
        kind: BaseSendKind = BaseSendKind.CHAT_PAY,
        nonce: BigInteger = BigInteger.ZERO,
        fromAddr: String = ADDR_A,
        toAddr: String = RECIPIENT,
        amountUnits: BigInteger = BigInteger.valueOf(5_000_000L),
        status: BasePaymentStatus = BasePaymentStatus.PENDING,
        feeSpent: Boolean = false,
        replacedByTxHash: String? = null,
        createdAtMs: Long = NOW_MS - 120_000L,
        cancelOfTxHash: String? = null
    ): BasePaymentRecord {
        val isCancel = kind == BaseSendKind.CANCEL
        val asset = if (isCancel) AssetId.ETH_BASE else AssetId.USDC_BASE
        val gasLimit = if (isCancel) GAS_LIMIT_ETH else GAS_LIMIT_USDC
        val maxFeeWei = gasLimit.multiply(MAX_FEE_GAS).add(L1_CEILING)
        return BasePaymentRecord(
            txHash = txHash,
            asset = asset,
            kind = kind,
            nonce = nonce,
            rawTxHex = RAW_TX,
            fromAddr = fromAddr,
            toAddr = if (isCancel) fromAddr else toAddr,
            amountUnits = if (isCancel) BigInteger.ZERO else amountUnits,
            gasLimit = gasLimit,
            maxFeePerGas = MAX_FEE_GAS,
            maxPriorityFeePerGas = PRIORITY_GAS,
            l1FeeCeilingWei = L1_CEILING,
            maxFeeWei = maxFeeWei,
            status = status,
            replacedByTxHash = replacedByTxHash,
            feeSpent = feeSpent,
            createdAtMs = createdAtMs,
            everBroadcast = true,
            cancelOfTxHash = cancelOfTxHash
        )
    }

    @Test
    fun chatPayAssetsKasOnlyWhenPeerHasNoBaseAddress() {
        val options = BaseChatPayLogic.chatPayAssets(PEER_KASPA, null, hasBaseWallet = true, online = true)
        assertEquals(listOf(AssetId.KAS), options.map { it.asset })
        assertTrue(options[0].enabled)
        assertNull(options[0].disabledReason)
    }

    @Test
    fun chatPayAssetsBaseOnlyListsUsdcAndEthWhenOnline() {
        val options = BaseChatPayLogic.chatPayAssets(null, RECIPIENT, hasBaseWallet = true, online = true)
        assertEquals(listOf(AssetId.USDC_BASE, AssetId.ETH_BASE), options.map { it.asset })
        assertTrue(options.all { it.enabled })
        assertTrue(options.all { it.disabledReason == null })
    }

    @Test
    fun chatPayAssetsBothPeerAddressesOnlineInKasUsdcEthOrder() {
        val options = BaseChatPayLogic.chatPayAssets(PEER_KASPA, RECIPIENT, hasBaseWallet = true, online = true)
        assertEquals(
            listOf(AssetId.KAS, AssetId.USDC_BASE, AssetId.ETH_BASE),
            options.map { it.asset }
        )
        assertTrue(options.all { it.enabled })
        assertTrue(options.all { it.disabledReason == null })
    }

    @Test
    fun chatPayAssetsWithoutSenderBaseWalletOffersOnlyKas() {
        val options = BaseChatPayLogic.chatPayAssets(PEER_KASPA, RECIPIENT, hasBaseWallet = false, online = true)
        assertEquals(listOf(AssetId.KAS), options.map { it.asset })
        assertTrue(options[0].enabled)
    }

    @Test
    fun chatPayAssetsBaseOnlyOfflineListsDisabledUsdcAndEthWithReason() {
        val options = BaseChatPayLogic.chatPayAssets(null, RECIPIENT, hasBaseWallet = true, online = false)
        assertEquals(listOf(AssetId.USDC_BASE, AssetId.ETH_BASE), options.map { it.asset })
        for (option in options) {
            assertFalse(option.enabled)
            assertEquals(BaseChatPayLogic.NEEDS_INTERNET_MESSAGE, option.disabledReason)
        }
        assertEquals("Needs internet", BaseChatPayLogic.NEEDS_INTERNET_MESSAGE)
    }

    @Test
    fun chatPayAssetsBothOfflineKeepsKasEnabledAndDisablesBaseCoins() {
        val options = BaseChatPayLogic.chatPayAssets(PEER_KASPA, RECIPIENT, hasBaseWallet = true, online = false)
        assertEquals(listOf(AssetId.KAS, AssetId.USDC_BASE, AssetId.ETH_BASE), options.map { it.asset })
        assertTrue(options[0].enabled)
        assertNull(options[0].disabledReason)
        for (option in options.drop(1)) {
            assertFalse(option.enabled)
            assertEquals(BaseChatPayLogic.NEEDS_INTERNET_MESSAGE, option.disabledReason)
        }
    }

    @Test
    fun chatPayAssetsEmptyWhenNeitherAddressIsUsable() {
        assertTrue(BaseChatPayLogic.chatPayAssets(null, null, hasBaseWallet = true, online = true).isEmpty())
        assertTrue(BaseChatPayLogic.chatPayAssets("  ", "", hasBaseWallet = true, online = true).isEmpty())
    }

    @Test
    fun cardTextUsdcWithFreshPriceShowsDollarsOnBase() {
        val text = BaseChatPayLogic.cardText(usdc(5_000_000L), freshPrices(), NOW_MS)
        assertEquals("5.00 USDC", text.amountLine)
        assertEquals("\$5.00 · on Base", text.detailLine)
    }

    @Test
    fun cardTextUsdcDetailShowsDollarsBecauseUsdcIsAlwaysOneDollar() {
        val text = BaseChatPayLogic.cardText(usdc(5_000_000L), PriceSnapshot(), NOW_MS)
        assertEquals("5.00 USDC", text.amountLine)
        assertEquals("\$5.00 · on Base", text.detailLine)
    }

    @Test
    fun cardTextEthWithFreshPriceLeadsWithDollarsInEth() {
        val eth = AssetAmount(AssetId.ETH_BASE, BigInteger("500000000000000"))
        val prices = PriceSnapshot(ethUsd = BigDecimal("2000"), ethUpdatedAtMs = FRESH_AT_MS)
        val text = BaseChatPayLogic.cardText(eth, prices, NOW_MS)
        assertEquals("\$1.00 in ETH", text.amountLine)
        assertEquals("0.0005 ETH · on Base", text.detailLine)
    }

    @Test
    fun cardTextEthWithStalePriceShowsOnlyEthAmount() {
        val eth = AssetAmount(AssetId.ETH_BASE, BigInteger("500000000000000"))
        val prices = PriceSnapshot(ethUsd = BigDecimal("2000"), ethUpdatedAtMs = LONG_AGO_MS)
        val text = BaseChatPayLogic.cardText(eth, prices, NOW_MS)
        assertEquals("0.0005 ETH", text.amountLine)
        assertEquals("on Base", text.detailLine)
    }

    @Test
    fun cardTextKasAmountThrows() {
        val kas = AssetAmount(AssetId.KAS, BigInteger.valueOf(100_000_000L))
        try {
            BaseChatPayLogic.cardText(kas, freshPrices(), NOW_MS)
            fail("Expected IllegalArgumentException for KAS")
        } catch (expected: IllegalArgumentException) {
        }
    }

    @Test
    fun outgoingStatusMapsEachLedgerStatus() {
        val cases = listOf(
            BasePaymentStatus.SUBMITTING to BaseChatCardStatus.SENDING,
            BasePaymentStatus.PENDING to BaseChatCardStatus.PENDING,
            BasePaymentStatus.CONFIRMED to BaseChatCardStatus.CONFIRMED,
            BasePaymentStatus.FAILED to BaseChatCardStatus.FAILED,
            BasePaymentStatus.DROPPED to BaseChatCardStatus.FAILED
        )
        for ((status, expected) in cases) {
            val rec = chatRecord(
                txHash = hash("aa"),
                status = status,
                feeSpent = status == BasePaymentStatus.CONFIRMED
            )
            assertEquals("status $status", expected, BaseChatPayLogic.outgoingStatus(rec.txHash, listOf(rec)))
        }
    }

    @Test
    fun outgoingStatusIsPendingWhenHashNotInLedger() {
        val other = chatRecord(txHash = hash("aa"), status = BasePaymentStatus.CONFIRMED, feeSpent = true)
        assertEquals(
            BaseChatCardStatus.PENDING,
            BaseChatPayLogic.outgoingStatus(hash("bb"), listOf(other))
        )
        assertEquals(
            BaseChatCardStatus.PENDING,
            BaseChatPayLogic.outgoingStatus(hash("bb"), emptyList())
        )
    }

    @Test
    fun outgoingStatusFollowsFeeBumpReplacementToMinedSibling() {
        val original = chatRecord(
            txHash = hash("a1"),
            nonce = BigInteger.valueOf(5L),
            status = BasePaymentStatus.REPLACED,
            replacedByTxHash = hash("b2"),
            createdAtMs = NOW_MS - 200_000L
        )
        val sibling = chatRecord(
            txHash = hash("b2"),
            nonce = BigInteger.valueOf(5L),
            status = BasePaymentStatus.CONFIRMED,
            feeSpent = true,
            createdAtMs = NOW_MS - 100_000L
        )
        assertEquals(
            BaseChatCardStatus.CONFIRMED,
            BaseChatPayLogic.outgoingStatus(original.txHash, listOf(original, sibling))
        )
    }

    @Test
    fun outgoingStatusFailsWhenMinedCancelTookTheNonce() {
        val original = chatRecord(
            txHash = hash("a7"),
            nonce = BigInteger.valueOf(7L),
            status = BasePaymentStatus.PENDING
        )
        val cancel = chatRecord(
            txHash = hash("c7"),
            kind = BaseSendKind.CANCEL,
            nonce = BigInteger.valueOf(7L),
            status = BasePaymentStatus.CONFIRMED,
            feeSpent = true,
            cancelOfTxHash = original.txHash
        )
        assertEquals(
            BaseChatCardStatus.FAILED,
            BaseChatPayLogic.outgoingStatus(original.txHash, listOf(original, cancel))
        )
    }

    @Test
    fun incomingStatusReflectsVerification() {
        assertEquals(BaseChatCardStatus.NOT_CONFIRMED, BaseChatPayLogic.incomingStatus(false))
        assertEquals(BaseChatCardStatus.CONFIRMED, BaseChatPayLogic.incomingStatus(true))
    }

    @Test
    fun noticeSentForBroadcastPendingPaymentWithMatchingToAndAmount() {
        val rec = chatRecord(txHash = hash("c1"), status = BasePaymentStatus.PENDING)
        assertEquals(
            BaseChatNoticeDecision.Send(rec),
            BaseChatPayLogic.noticeDecision(rec.txHash, RECIPIENT, usdc(5_000_000L), listOf(rec))
        )
    }

    @Test
    fun noticeSentForConfirmedPayment() {
        val rec = chatRecord(txHash = hash("c2"), status = BasePaymentStatus.CONFIRMED, feeSpent = true)
        assertEquals(
            BaseChatNoticeDecision.Send(rec),
            BaseChatPayLogic.noticeDecision(rec.txHash, RECIPIENT, usdc(5_000_000L), listOf(rec))
        )
    }

    @Test
    fun noticeWaitsWhileSubmittingOrWhenHashNotInLedger() {
        val submitting = chatRecord(txHash = hash("c3"), status = BasePaymentStatus.SUBMITTING)
        assertEquals(
            BaseChatNoticeDecision.Wait,
            BaseChatPayLogic.noticeDecision(submitting.txHash, RECIPIENT, usdc(5_000_000L), listOf(submitting))
        )
        assertEquals(
            BaseChatNoticeDecision.Wait,
            BaseChatPayLogic.noticeDecision(hash("ff"), RECIPIENT, usdc(5_000_000L), listOf(submitting))
        )
    }

    @Test
    fun noticeNeverForFailedOrDroppedPayment() {
        for (status in listOf(BasePaymentStatus.FAILED, BasePaymentStatus.DROPPED)) {
            val rec = chatRecord(txHash = hash("c4"), status = status)
            assertEquals(
                "status $status",
                BaseChatNoticeDecision.Never,
                BaseChatPayLogic.noticeDecision(rec.txHash, RECIPIENT, usdc(5_000_000L), listOf(rec))
            )
        }
    }

    @Test
    fun noticeNeverForWrongAmountOrDifferentRecipient() {
        val rec = chatRecord(txHash = hash("c5"), status = BasePaymentStatus.PENDING)
        assertEquals(
            BaseChatNoticeDecision.Never,
            BaseChatPayLogic.noticeDecision(rec.txHash, RECIPIENT, usdc(5_000_001L), listOf(rec))
        )
        assertEquals(
            BaseChatNoticeDecision.Never,
            BaseChatPayLogic.noticeDecision(rec.txHash, ADDR_A, usdc(5_000_000L), listOf(rec))
        )
    }

    @Test
    fun noticeNeverForTipKindRow() {
        val tip = chatRecord(
            txHash = hash("c6"),
            kind = BaseSendKind.TIP,
            status = BasePaymentStatus.PENDING
        )
        assertEquals(
            BaseChatNoticeDecision.Never,
            BaseChatPayLogic.noticeDecision(tip.txHash, RECIPIENT, usdc(5_000_000L), listOf(tip))
        )
    }

    @Test
    fun noticeNamesFeeBumpReplacementWhenOriginalWasReplaced() {
        val original = chatRecord(
            txHash = hash("d1"),
            nonce = BigInteger.valueOf(3L),
            status = BasePaymentStatus.REPLACED,
            replacedByTxHash = hash("d2"),
            createdAtMs = NOW_MS - 200_000L
        )
        val sibling = chatRecord(
            txHash = hash("d2"),
            nonce = BigInteger.valueOf(3L),
            status = BasePaymentStatus.PENDING,
            createdAtMs = NOW_MS - 100_000L
        )
        val decision = BaseChatPayLogic.noticeDecision(
            original.txHash,
            RECIPIENT,
            usdc(5_000_000L),
            listOf(original, sibling)
        )
        assertEquals(BaseChatNoticeDecision.Send(sibling), decision)
        assertEquals(hash("d2"), (decision as BaseChatNoticeDecision.Send).record.txHash)
    }

    @Test
    fun noticeNeverWhenMinedCancelTookTheNonce() {
        val original = chatRecord(
            txHash = hash("e1"),
            nonce = BigInteger.valueOf(4L),
            status = BasePaymentStatus.PENDING
        )
        val cancel = chatRecord(
            txHash = hash("e2"),
            kind = BaseSendKind.CANCEL,
            nonce = BigInteger.valueOf(4L),
            status = BasePaymentStatus.CONFIRMED,
            feeSpent = true,
            cancelOfTxHash = original.txHash
        )
        assertEquals(
            BaseChatNoticeDecision.Never,
            BaseChatPayLogic.noticeDecision(
                original.txHash,
                RECIPIENT,
                usdc(5_000_000L),
                listOf(original, cancel)
            )
        )
    }

    @Test
    fun recordToStoreKeepsChatPayRecordForConfirmedPendingAndChecking() {
        val rec = chatRecord(txHash = hash("f1"))
        assertEquals(rec, BaseChatPayLogic.recordToStore(BaseSendOutcome.Confirmed(rec)))
        assertEquals(rec, BaseChatPayLogic.recordToStore(BaseSendOutcome.Pending(rec)))
        assertEquals(rec, BaseChatPayLogic.recordToStore(BaseSendOutcome.Checking(rec)))
    }

    @Test
    fun recordToStoreNullForFailedOutcome() {
        val rec = chatRecord(txHash = hash("f2"))
        assertNull(
            BaseChatPayLogic.recordToStore(
                BaseSendOutcome.Failed(BaseSendFailureReason.REJECTED, "Rejected", record = rec)
            )
        )
    }

    @Test
    fun recordToStoreNullForNonChatPayRecord() {
        val tip = chatRecord(txHash = hash("f3"), kind = BaseSendKind.TIP)
        assertNull(BaseChatPayLogic.recordToStore(BaseSendOutcome.Pending(tip)))
    }

    @Test
    fun decideOutcomeConfirmedClosesSheetWithSentToast() {
        val rec = chatRecord(txHash = hash("e1"), status = BasePaymentStatus.CONFIRMED, feeSpent = true)
        assertEquals(
            BaseTipOutcomeDecision(
                publishReceipt = false,
                saveRemembered = false,
                closeSheet = true,
                toastMessage = BaseChatPayLogic.PAYMENT_SENT_TOAST,
                inlineError = null
            ),
            BaseChatPayLogic.decideOutcome(BaseSendOutcome.Confirmed(rec))
        )
    }

    @Test
    fun decideOutcomePendingClosesSheetWithWaitingToast() {
        val rec = chatRecord(txHash = hash("e2"))
        assertEquals(
            BaseTipOutcomeDecision(
                publishReceipt = false,
                saveRemembered = false,
                closeSheet = true,
                toastMessage = BaseChatPayLogic.PAYMENT_PENDING_TOAST,
                inlineError = null
            ),
            BaseChatPayLogic.decideOutcome(BaseSendOutcome.Pending(rec))
        )
    }

    @Test
    fun decideOutcomeCheckingUsesItsMessageAsToast() {
        val rec = chatRecord(txHash = hash("e3"))
        val decision = BaseChatPayLogic.decideOutcome(BaseSendOutcome.Checking(rec, "x"))
        assertTrue(decision.closeSheet)
        assertEquals("x", decision.toastMessage)
        assertNull(decision.inlineError)
        assertFalse(decision.publishReceipt)
        assertFalse(decision.saveRemembered)
    }

    @Test
    fun decideOutcomeFailedKeepsSheetOpenWithInlineError() {
        val decision = BaseChatPayLogic.decideOutcome(
            BaseSendOutcome.Failed(BaseSendFailureReason.REJECTED, "Nope")
        )
        assertFalse(decision.closeSheet)
        assertNotNull(decision.inlineError)
        assertEquals("Nope", decision.inlineError)
        assertNull(decision.toastMessage)
        assertFalse(decision.publishReceipt)
        assertFalse(decision.saveRemembered)
    }

    @Test
    fun targetsDifferentWalletUses20ByteComparison() {
        assertFalse(BaseChatPayLogic.targetsDifferentWallet(ADDR_A, ADDR_A.lowercase()))
        assertTrue(BaseChatPayLogic.targetsDifferentWallet(ADDR_A, RECIPIENT))
        assertFalse(BaseChatPayLogic.targetsDifferentWallet(null, RECIPIENT))
        assertFalse(BaseChatPayLogic.targetsDifferentWallet(ADDR_A, null))
        assertFalse(BaseChatPayLogic.targetsDifferentWallet("not-an-address", RECIPIENT))
        assertFalse(BaseChatPayLogic.targetsDifferentWallet("0x" + "0".repeat(40), RECIPIENT))
    }

    @Test
    fun incomingCardMarksSentToOtherWalletAndSuppressesOutageLine() {
        val entry = BaseChatPaymentEntry(
            txHash = hash("f1"),
            peerPubkey = "aa".repeat(32),
            outgoing = false,
            asset = AssetId.USDC_BASE.wireId,
            amountUnits = "5000000",
            address = ADDR_A,
            timestampMs = NOW_MS,
            ownerPubkey = "bb".repeat(32),
            verified = false
        )
        val otherWalletCard = BaseChatPayLogic.cardItem(
            entry = entry,
            payments = emptyList(),
            prices = freshPrices(),
            nowMs = NOW_MS,
            peerFirstName = "Ana",
            ownBaseAddress = RECIPIENT,
            online = true,
            rpcUnreachable = true
        )!!
        assertTrue(otherWalletCard.sentToOtherWallet)
        assertFalse(otherWalletCard.checkedOnNetwork)
        assertFalse(otherWalletCard.apiUnreachable)
        assertEquals("5.00 USDC", otherWalletCard.amountLine)

        val ownWalletPendingCard = BaseChatPayLogic.cardItem(
            entry = entry,
            payments = emptyList(),
            prices = freshPrices(),
            nowMs = NOW_MS,
            peerFirstName = "Ana",
            ownBaseAddress = ADDR_A.lowercase(),
            online = true,
            rpcUnreachable = true
        )!!
        assertFalse(ownWalletPendingCard.sentToOtherWallet)
        assertTrue(ownWalletPendingCard.apiUnreachable)

        val offlineCard = BaseChatPayLogic.cardItem(
            entry = entry,
            payments = emptyList(),
            prices = freshPrices(),
            nowMs = NOW_MS,
            peerFirstName = "Ana",
            ownBaseAddress = ADDR_A,
            online = false,
            rpcUnreachable = true
        )!!
        assertFalse(offlineCard.apiUnreachable)
    }

    @Test
    fun shouldShowOutageLineMatchesPendingStatesOnlyWhenOnlineAndUnreachable() {
        assertTrue(
            BaseChatPayLogic.shouldShowOutageLineOnPaymentCard(
                status = BaseChatCardStatus.PENDING,
                mine = true,
                checkedOnNetwork = false,
                sentToOtherWallet = false,
                online = true,
                rpcUnreachable = true
            )
        )
        assertTrue(
            BaseChatPayLogic.shouldShowOutageLineOnPaymentCard(
                status = BaseChatCardStatus.SENDING,
                mine = true,
                checkedOnNetwork = false,
                sentToOtherWallet = false,
                online = true,
                rpcUnreachable = true
            )
        )
        assertFalse(
            BaseChatPayLogic.shouldShowOutageLineOnPaymentCard(
                status = BaseChatCardStatus.CONFIRMED,
                mine = true,
                checkedOnNetwork = false,
                sentToOtherWallet = false,
                online = true,
                rpcUnreachable = true
            )
        )
        assertFalse(
            BaseChatPayLogic.shouldShowOutageLineOnPaymentCard(
                status = BaseChatCardStatus.CONFIRMED,
                mine = false,
                checkedOnNetwork = true,
                sentToOtherWallet = false,
                online = true,
                rpcUnreachable = true
            )
        )
    }
}
