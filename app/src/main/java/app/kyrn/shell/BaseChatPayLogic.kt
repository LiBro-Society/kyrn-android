package app.kyrn.shell

import app.kyrn.base.BasePaymentRecord
import app.kyrn.base.BasePaymentStatus
import app.kyrn.base.BaseRpcClient
import app.kyrn.base.BaseSendKind
import app.kyrn.base.BaseSendOutcome
import app.kyrn.base.BaseWalletEngine
import app.kyrn.base.Eip55
import app.kyrn.base.PriceSnapshot
import app.kyrn.ui.screens.chat.BaseChatCardStatus
import app.kyrn.ui.screens.chat.ChatItem
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import java.util.Locale

data class ChatPayAssetOption(
    val asset: AssetId,
    val enabled: Boolean,
    val disabledReason: String? = null
)

data class BaseChatCardText(
    val amountLine: String,
    val detailLine: String
)

sealed class BaseChatNoticeDecision {
    data class Send(val record: BasePaymentRecord) : BaseChatNoticeDecision()

    data object Wait : BaseChatNoticeDecision()

    data object Never : BaseChatNoticeDecision()
}

object BaseChatPayLogic {
    const val NEEDS_INTERNET_MESSAGE: String = "Needs internet"
    const val ON_BASE: String = "on Base"
    const val PAYMENT_SENT_TOAST: String = "Payment sent"
    const val PAYMENT_PENDING_TOAST: String = "Payment sent. Waiting for the network."

    fun chatPayAssets(
        peerKaspaAddress: String?,
        peerBaseAddress: String?,
        hasBaseWallet: Boolean,
        online: Boolean
    ): List<ChatPayAssetOption> = buildList {
        if (!peerKaspaAddress.isNullOrBlank()) {
            add(ChatPayAssetOption(AssetId.KAS, enabled = true))
        }
        if (!peerBaseAddress.isNullOrBlank() && hasBaseWallet) {
            val reason = if (online) null else NEEDS_INTERNET_MESSAGE
            add(ChatPayAssetOption(AssetId.USDC_BASE, enabled = online, disabledReason = reason))
            add(ChatPayAssetOption(AssetId.ETH_BASE, enabled = online, disabledReason = reason))
        }
    }

    fun cardText(amount: AssetAmount, prices: PriceSnapshot, nowMs: Long): BaseChatCardText {
        val usd = BaseWalletUiLogic.formatFreshUsd(amount, prices, nowMs)
        val sep = BaseWalletUiLogic.MIDDLE_DOT_SEP
        return when (amount.asset) {
            AssetId.USDC_BASE -> BaseChatCardText(
                amountLine = BaseWalletUiLogic.formatUsdcAmount(amount),
                detailLine = if (usd != null) "$usd$sep$ON_BASE" else ON_BASE
            )
            AssetId.ETH_BASE -> {
                val eth = BaseWalletUiLogic.formatEthAmount(amount)
                if (usd != null) {
                    BaseChatCardText(amountLine = "$usd in ETH", detailLine = "$eth$sep$ON_BASE")
                } else {
                    BaseChatCardText(amountLine = eth, detailLine = ON_BASE)
                }
            }
            AssetId.KAS -> throw IllegalArgumentException("KAS chat payments use the KAS card")
        }
    }

    fun incomingStatus(verified: Boolean): BaseChatCardStatus =
        if (verified) BaseChatCardStatus.CONFIRMED else BaseChatCardStatus.NOT_CONFIRMED

    fun liveRecordFor(txHash: String, payments: Collection<BasePaymentRecord>): BasePaymentRecord? {
        val row = payments.firstOrNull { it.txHash.equals(txHash, ignoreCase = true) } ?: return null
        if (row.kind == BaseSendKind.CANCEL) return null
        val siblings = payments.filter {
            it.kind != BaseSendKind.CANCEL &&
                it.nonce == row.nonce &&
                it.fromAddr.equals(row.fromAddr, ignoreCase = true)
        }
        return BaseWalletUiLogic.collapseBasePayments(siblings).firstOrNull() ?: row
    }

    private fun cancelledByMinedCancel(record: BasePaymentRecord, payments: Collection<BasePaymentRecord>): Boolean =
        !record.isMined && BaseWalletUiLogic.cancelRowFor(record, payments)?.isMined == true

    fun outgoingStatus(txHash: String, payments: Collection<BasePaymentRecord>): BaseChatCardStatus {
        val live = liveRecordFor(txHash, payments) ?: return BaseChatCardStatus.PENDING
        if (cancelledByMinedCancel(live, payments)) return BaseChatCardStatus.FAILED
        return when (live.status) {
            BasePaymentStatus.SUBMITTING -> BaseChatCardStatus.SENDING
            BasePaymentStatus.PENDING -> BaseChatCardStatus.PENDING
            BasePaymentStatus.CONFIRMED -> BaseChatCardStatus.CONFIRMED
            BasePaymentStatus.FAILED,
            BasePaymentStatus.DROPPED,
            BasePaymentStatus.REPLACED -> BaseChatCardStatus.FAILED
        }
    }

    fun noticeDecision(
        txHash: String,
        expectedToAddress: String,
        expectedAmount: AssetAmount,
        payments: Collection<BasePaymentRecord>
    ): BaseChatNoticeDecision {
        val live = liveRecordFor(txHash, payments) ?: return BaseChatNoticeDecision.Wait
        if (live.kind != BaseSendKind.CHAT_PAY) return BaseChatNoticeDecision.Never
        if (!live.toAddr.equals(expectedToAddress, ignoreCase = true)) return BaseChatNoticeDecision.Never
        if (live.asset != expectedAmount.asset || live.amountUnits != expectedAmount.units) {
            return BaseChatNoticeDecision.Never
        }
        if (cancelledByMinedCancel(live, payments)) return BaseChatNoticeDecision.Never
        return when (live.status) {
            BasePaymentStatus.PENDING,
            BasePaymentStatus.CONFIRMED -> BaseChatNoticeDecision.Send(live)
            BasePaymentStatus.SUBMITTING -> BaseChatNoticeDecision.Wait
            BasePaymentStatus.FAILED,
            BasePaymentStatus.DROPPED,
            BasePaymentStatus.REPLACED -> BaseChatNoticeDecision.Never
        }
    }

    fun recordToStore(outcome: BaseSendOutcome): BasePaymentRecord? = when (outcome) {
        is BaseSendOutcome.Confirmed -> outcome.record
        is BaseSendOutcome.Pending -> outcome.record
        is BaseSendOutcome.Checking -> outcome.record
        is BaseSendOutcome.Failed -> null
    }?.takeIf { it.kind == BaseSendKind.CHAT_PAY && BaseRpcClient.parseStrictHash32(it.txHash) != null }

    fun decideOutcome(outcome: BaseSendOutcome): BaseTipOutcomeDecision = when (outcome) {
        is BaseSendOutcome.Confirmed -> BaseTipOutcomeDecision(
            publishReceipt = false,
            saveRemembered = false,
            closeSheet = true,
            toastMessage = PAYMENT_SENT_TOAST,
            inlineError = null
        )
        is BaseSendOutcome.Pending -> BaseTipOutcomeDecision(
            publishReceipt = false,
            saveRemembered = false,
            closeSheet = true,
            toastMessage = PAYMENT_PENDING_TOAST,
            inlineError = null
        )
        is BaseSendOutcome.Checking -> BaseTipOutcomeDecision(
            publishReceipt = false,
            saveRemembered = false,
            closeSheet = true,
            toastMessage = outcome.message.trim().ifEmpty { BaseWalletEngine.SENDING_CHECKING_MESSAGE },
            inlineError = null
        )
        is BaseSendOutcome.Failed -> BaseTipOutcomeDecision(
            publishReceipt = false,
            saveRemembered = false,
            closeSheet = false,
            toastMessage = null,
            inlineError = BaseWalletUiLogic.failureText(outcome)
        )
    }

    fun sendButtonLabel(amount: AssetAmount, prices: PriceSnapshot, nowMs: Long): String =
        "Send ${TipAssetLogic.tipAmountLabel(amount, prices, nowMs)}"

    fun cardId(txHash: String, outgoing: Boolean): String =
        if (outgoing) "base_out:${txHash.lowercase(Locale.ROOT)}" else "base_in:${txHash.lowercase(Locale.ROOT)}"

    fun targetsDifferentWallet(entryAddress: String?, ownBaseAddress: String?): Boolean {
        val target = entryAddress?.trim()?.let(Eip55::parse)?.takeUnless(Eip55::isZeroAddress) ?: return false
        val own = ownBaseAddress?.trim()?.let(Eip55::parse)?.takeUnless(Eip55::isZeroAddress) ?: return false
        return !target.contentEquals(own)
    }

    fun shouldShowOutageLineOnPaymentCard(
        status: BaseChatCardStatus,
        mine: Boolean,
        checkedOnNetwork: Boolean,
        sentToOtherWallet: Boolean,
        online: Boolean,
        rpcUnreachable: Boolean
    ): Boolean {
        if (!online || !rpcUnreachable) return false
        return if (mine) {
            status == BaseChatCardStatus.SENDING || status == BaseChatCardStatus.PENDING
        } else {
            !checkedOnNetwork && !sentToOtherWallet
        }
    }

    fun cardItem(
        entry: BaseChatPaymentEntry,
        payments: Collection<BasePaymentRecord>,
        prices: PriceSnapshot,
        nowMs: Long,
        peerFirstName: String,
        ownBaseAddress: String? = null,
        online: Boolean = true,
        rpcUnreachable: Boolean = false
    ): ChatItem.BasePayment? {
        if (!entry.isWellFormed()) return null
        val amount = entry.amountOrNull() ?: return null
        val text = cardText(amount, prices, nowMs)
        val status = if (entry.outgoing) outgoingStatus(entry.txHash, payments) else incomingStatus(entry.verified)
        val otherWallet = !entry.outgoing && !entry.verified && targetsDifferentWallet(entry.address, ownBaseAddress)
        val checked = !entry.outgoing && entry.verified && !otherWallet
        return ChatItem.BasePayment(
            id = cardId(entry.txHash, entry.outgoing),
            mine = entry.outgoing,
            counterpartFirstName = peerFirstName,
            amountLine = text.amountLine,
            detailLine = text.detailLine,
            status = status,
            checkedOnNetwork = checked,
            sentToOtherWallet = otherWallet,
            asset = amount.asset,
            apiUnreachable = shouldShowOutageLineOnPaymentCard(
                status = status,
                mine = entry.outgoing,
                checkedOnNetwork = checked,
                sentToOtherWallet = otherWallet,
                online = online,
                rpcUnreachable = rpcUnreachable
            )
        )
    }

    fun timelineItems(
        entries: List<BaseChatPaymentEntry>,
        peerPubkey: String?,
        ownerPubkey: String?,
        payments: Collection<BasePaymentRecord>,
        prices: PriceSnapshot,
        nowMs: Long,
        peerFirstName: String,
        ownBaseAddress: String? = null,
        online: Boolean = true,
        rpcUnreachable: Boolean = false
    ): List<ChatPaymentTimeline.TimedItem> {
        val normPeer = peerPubkey?.trim()?.lowercase(Locale.ROOT)
        if (normPeer.isNullOrEmpty() || ownerPubkey.isNullOrBlank()) return emptyList()
        return entries
            .filter { !it.hiddenInChat && it.matchesOwner(ownerPubkey) && it.peerPubkey == normPeer }
            .mapNotNull { entry ->
                cardItem(
                    entry = entry,
                    payments = payments,
                    prices = prices,
                    nowMs = nowMs,
                    peerFirstName = peerFirstName,
                    ownBaseAddress = ownBaseAddress,
                    online = online,
                    rpcUnreachable = rpcUnreachable
                )?.let {
                    ChatPaymentTimeline.TimedItem(timeMs = entry.timestampMs, item = it)
                }
            }
    }

    fun normTxHash(txHash: String?): String? =
        txHash?.trim()?.lowercase(Locale.ROOT)?.let { BaseRpcClient.parseStrictHash32(it) }
}
