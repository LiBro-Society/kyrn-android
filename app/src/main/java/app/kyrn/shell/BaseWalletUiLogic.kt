package app.kyrn.shell

import app.kyrn.base.BaseCancelFeeQuote
import app.kyrn.base.BaseCancelPolicy
import app.kyrn.base.BaseConstants
import app.kyrn.base.BaseFeeModel
import app.kyrn.base.BaseFeeQuote
import app.kyrn.base.BaseHistoryDirection
import app.kyrn.base.BaseHistoryTransfer
import app.kyrn.base.BasePaymentLabels
import app.kyrn.base.BasePaymentRecord
import app.kyrn.base.BasePaymentStatus
import app.kyrn.base.BaseRpcClient
import app.kyrn.base.BaseRpcException
import app.kyrn.base.BaseSendFailureReason
import app.kyrn.base.BaseSendKind
import app.kyrn.base.BaseSendOutcome
import app.kyrn.base.BaseWalletEngine
import app.kyrn.base.BaseWalletSnapshot
import app.kyrn.base.Eip55
import app.kyrn.base.PriceFormat
import app.kyrn.base.PriceSnapshot
import app.kyrn.feed.AlertsLogic
import app.kyrn.feed.FeedDatabase
import app.kyrn.feed.FeedFormat
import app.kyrn.kaspa.PaymentHistoryItem
import app.kyrn.nostr.NostrKind
import app.kyrn.ui.screens.chat.PaymentState
import app.kyrn.ui.screens.wallet.ActivityRow
import app.kyrn.ui.screens.wallet.ActivityStatusTone
import app.kyrn.ui.screens.wallet.BaseCancelQuoteState
import app.kyrn.ui.screens.wallet.BasePaymentDetailUiState
import app.kyrn.ui.screens.wallet.WalletAssetRow
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.util.Locale

data class TimedActivityRow(
    val row: ActivityRow,
    val timestampMs: Long,
    val baseTxHash: String? = null
)

object BaseWalletUiLogic {
    const val NEEDS_ETH_TO_FINISH_LABEL: String = "Needs ETH to finish"
    const val MINUS_SIGN: Char = '\u2212'
    const val MIDDLE_DOT_SEP: String = " \u00B7 "
    private const val ELLIPSIS: Char = '\u2026'
    private const val BASESCAN_TX_PREFIX: String = "https://basescan.org/tx/"

    fun formatUsdcPlain(units: BigInteger): String {
        require(units >= BigInteger.ZERO) { "USDC units must be non-negative" }
        return BigDecimal(units, AssetId.USDC_BASE.decimals)
            .setScale(2, RoundingMode.DOWN)
            .toPlainString()
    }

    fun formatUsdcAmount(amount: AssetAmount): String {
        require(amount.asset == AssetId.USDC_BASE) {
            "Expected USDC_BASE amount, got ${amount.asset.wireId}"
        }
        return "${formatUsdcPlain(amount.units)} USDC"
    }

    fun formatEthPlain(wei: BigInteger): String {
        require(wei >= BigInteger.ZERO) { "ETH wei must be non-negative" }
        val scaled = BigDecimal(wei, AssetId.ETH_BASE.decimals)
            .setScale(6, RoundingMode.DOWN)
        if (scaled.signum() == 0) return "0"
        return scaled.stripTrailingZeros().toPlainString()
    }

    fun formatEthAmount(amount: AssetAmount): String {
        require(amount.asset == AssetId.ETH_BASE) {
            "Expected ETH_BASE amount, got ${amount.asset.wireId}"
        }
        return "${formatEthPlain(amount.units)} ETH"
    }

    fun formatEthCeilingPlain(wei: BigInteger): String {
        require(wei >= BigInteger.ZERO) { "ETH fee wei must be non-negative" }
        if (wei.signum() == 0) return "0"
        val scaled = BigDecimal(wei, AssetId.ETH_BASE.decimals)
            .setScale(6, RoundingMode.UP)
        return scaled.stripTrailingZeros().toPlainString()
    }

    fun formatKasAmount(balanceSompi: Long): String =
        "${ShellHints.balanceText(balanceSompi.coerceAtLeast(0L))} \$KAS"

    fun formatSignedBaseAmount(amount: AssetAmount, outgoing: Boolean = true): String {
        val formatted = when (amount.asset) {
            AssetId.USDC_BASE -> formatUsdcAmount(amount)
            AssetId.ETH_BASE -> formatEthAmount(amount)
            AssetId.KAS -> throw IllegalArgumentException("Unsupported Base asset: ${amount.asset.wireId}")
        }
        return if (outgoing) "$MINUS_SIGN$formatted" else "+$formatted"
    }

    fun formatFreshUsd(amount: AssetAmount, prices: PriceSnapshot, nowMs: Long): String? {
        if (!prices.isFreshFor(amount.asset, nowMs)) return null
        return prices.formatUsd(amount, nowMs)
    }

    fun freshUsdValue(amount: AssetAmount, prices: PriceSnapshot, nowMs: Long): BigDecimal? {
        if (!prices.isFreshFor(amount.asset, nowMs)) return null
        return prices.usdValueOf(amount, nowMs)
    }

    fun isLowEthForFees(base: BaseWalletSnapshot?, usdcReferenceFeeQuote: BaseFeeQuote?): Boolean {
        if (base == null || usdcReferenceFeeQuote == null) return false
        if (!base.availableUsdc.isPositive) return false
        return BaseFeeModel.isLowEthWarning(base.availableEth, usdcReferenceFeeQuote)
    }

    fun assetRows(
        kasBalanceSompi: Long,
        base: BaseWalletSnapshot?,
        baseAvailable: Boolean,
        prices: PriceSnapshot,
        nowMs: Long,
        usdcReferenceFeeQuote: BaseFeeQuote? = null
    ): List<WalletAssetRow> {
        val safeKasSompi = kasBalanceSompi.coerceAtLeast(0L)
        val kasAmount = AssetAmount(AssetId.KAS, BigInteger.valueOf(safeKasSompi))
        val kasRow = WalletAssetRow(
            asset = AssetId.KAS,
            amountText = formatKasAmount(safeKasSompi),
            usdText = formatFreshUsd(kasAmount, prices, nowMs),
            pendingText = null,
            unavailable = false,
            lowEthNote = false
        )

        if (base == null || !baseAvailable) {
            return listOf(
                WalletAssetRow(
                    asset = AssetId.USDC_BASE,
                    amountText = null,
                    usdText = null,
                    pendingText = null,
                    unavailable = true,
                    lowEthNote = false
                ),
                kasRow,
                WalletAssetRow(
                    asset = AssetId.ETH_BASE,
                    amountText = null,
                    usdText = null,
                    pendingText = null,
                    unavailable = true,
                    lowEthNote = false
                )
            )
        }

        val usdcPendingText = if (base.pendingUsdc.isPositive) {
            val plain = formatUsdcPlain(base.pendingUsdcUnits)
            val display = if (plain == "0.00") "<0.01" else plain
            "$display pending"
        } else {
            null
        }
        val ethPendingText = if (base.totalPendingEth.isPositive) {
            val plain = formatEthPlain(base.totalPendingEthWei)
            val display = if (plain == "0") "<0.000001" else plain
            "$display pending"
        } else {
            null
        }

        val usdcRow = WalletAssetRow(
            asset = AssetId.USDC_BASE,
            amountText = formatUsdcAmount(base.availableUsdc),
            usdText = formatFreshUsd(base.availableUsdc, prices, nowMs),
            pendingText = usdcPendingText,
            unavailable = false,
            lowEthNote = false
        )
        val ethRow = WalletAssetRow(
            asset = AssetId.ETH_BASE,
            amountText = formatEthAmount(base.availableEth),
            usdText = formatFreshUsd(base.availableEth, prices, nowMs),
            pendingText = ethPendingText,
            unavailable = false,
            lowEthNote = isLowEthForFees(base, usdcReferenceFeeQuote)
        )
        return listOf(usdcRow, kasRow, ethRow)
    }

    fun totalUsdText(
        kasBalanceSompi: Long,
        kasPendingSompi: Long = 0L,
        kasLoaded: Boolean,
        base: BaseWalletSnapshot?,
        baseAvailable: Boolean,
        baseLoaded: Boolean,
        prices: PriceSnapshot,
        nowMs: Long
    ): String? {
        if (!kasLoaded || !baseLoaded) return null
        if (base == null || !baseAvailable) return null

        val safeKas = kasBalanceSompi.coerceAtLeast(0L)
        val safeKasPending = kasPendingSompi.coerceAtLeast(0L)
        val kasAmount = AssetAmount(AssetId.KAS, BigInteger.valueOf(safeKas))

        val kasNonZero = safeKas > 0L || safeKasPending > 0L
        val usdcNonZero = base.availableUsdc.isPositive || base.pendingUsdc.isPositive
        val ethNonZero = base.availableEth.isPositive || base.totalPendingEth.isPositive

        if (kasNonZero && !prices.isFreshFor(AssetId.KAS, nowMs)) return null
        if (usdcNonZero && !prices.isFreshFor(AssetId.USDC_BASE, nowMs)) return null
        if (ethNonZero && !prices.isFreshFor(AssetId.ETH_BASE, nowMs)) return null

        var totalUsd = BigDecimal.ZERO
        if (kasAmount.isPositive) {
            totalUsd = totalUsd.add(freshUsdValue(kasAmount, prices, nowMs) ?: return null)
        }
        if (base.availableUsdc.isPositive) {
            totalUsd = totalUsd.add(freshUsdValue(base.availableUsdc, prices, nowMs) ?: return null)
        }
        if (base.availableEth.isPositive) {
            totalUsd = totalUsd.add(freshUsdValue(base.availableEth, prices, nowMs) ?: return null)
        }
        return PriceFormat.formatUsd(totalUsd)
    }

    fun shortEip55Address(address: String): String {
        val clean = Eip55.normalize(address.trim()) ?: address.trim()
        return if (clean.length <= 11) clean else "${clean.take(6)}$ELLIPSIS${clean.takeLast(4)}"
    }

    fun shortTxHash(txHash: String): String {
        val clean = BaseRpcClient.parseStrictHash32(txHash.trim()) ?: txHash.trim().lowercase(Locale.ROOT)
        return if (clean.length <= 11) clean else "${clean.take(6)}$ELLIPSIS${clean.takeLast(4)}"
    }

    fun basescanTxUrl(txHash: String): String? {
        val clean = BaseRpcClient.parseStrictHash32(txHash) ?: return null
        return "$BASESCAN_TX_PREFIX$clean"
    }

    fun isNeedsEthToFinish(record: BasePaymentRecord): Boolean =
        record.status.isOpen && record.belowBaseFeeSinceMs != null

    fun statusLabelFor(
        record: BasePaymentRecord,
        allPayments: Collection<BasePaymentRecord>
    ): String = if (isNeedsEthToFinish(record)) {
        NEEDS_ETH_TO_FINISH_LABEL
    } else {
        BasePaymentLabels.statusLabel(record, allPayments)
    }

    fun statusToneFor(
        record: BasePaymentRecord,
        allPayments: Collection<BasePaymentRecord>
    ): ActivityStatusTone {
        if (isNeedsEthToFinish(record)) return ActivityStatusTone.WARN
        return when (record.status) {
            BasePaymentStatus.CONFIRMED -> ActivityStatusTone.ACCENT
            BasePaymentStatus.SUBMITTING,
            BasePaymentStatus.PENDING -> ActivityStatusTone.NORMAL
            BasePaymentStatus.FAILED,
            BasePaymentStatus.DROPPED -> ActivityStatusTone.DANGER
            BasePaymentStatus.REPLACED -> ActivityStatusTone.MUTED
        }
    }

    fun paymentStateForBase(record: BasePaymentRecord): PaymentState = when (record.status) {
        BasePaymentStatus.CONFIRMED -> PaymentState.CONFIRMED
        BasePaymentStatus.SUBMITTING,
        BasePaymentStatus.PENDING -> PaymentState.SENT
        BasePaymentStatus.FAILED,
        BasePaymentStatus.DROPPED,
        BasePaymentStatus.REPLACED -> PaymentState.FAILED
    }

    fun paymentTitle(record: BasePaymentRecord, peerName: String? = null): String {
        val target = peerName?.trim()?.takeIf { it.isNotEmpty() } ?: shortEip55Address(record.toAddr)
        return when (record.kind) {
            BaseSendKind.SEND -> "Sent to $target"
            BaseSendKind.TIP -> "Tip to $target"
            BaseSendKind.CHAT_PAY -> "Paid $target in chat"
            BaseSendKind.CANCEL -> "Cancel payment"
        }
    }

    fun collapseBasePayments(payments: List<BasePaymentRecord>): List<BasePaymentRecord> {
        val nonCancel = payments.filter { it.kind != BaseSendKind.CANCEL }
        if (nonCancel.isEmpty()) return emptyList()
        val byNonce = nonCancel.groupBy { it.fromAddr.lowercase(Locale.ROOT) to it.nonce }
        return byNonce.values
            .map { siblings -> selectRepresentative(siblings) }
            .sortedWith(
                compareByDescending<BasePaymentRecord> { it.createdAtMs }
                    .thenBy { it.txHash.lowercase(Locale.ROOT) }
            )
    }

    fun cancelRowFor(
        record: BasePaymentRecord,
        allPayments: Collection<BasePaymentRecord>
    ): BasePaymentRecord? {
        val cancels = allPayments.filter {
            it.kind == BaseSendKind.CANCEL &&
                (it.isMined || it.status.isOpen) &&
                it.fromAddr.equals(record.fromAddr, ignoreCase = true) &&
                it.nonce == record.nonce
        }
        if (cancels.isEmpty()) return null
        return selectRepresentative(cancels)
    }

    fun baseActivityRows(
        payments: List<BasePaymentRecord>,
        nowMs: Long,
        peerNameFor: (BasePaymentRecord) -> String? = { null }
    ): List<TimedActivityRow> {
        val nowSec = nowMs / 1000L
        return collapseBasePayments(payments).map { rec ->
            TimedActivityRow(
                row = ActivityRow(
                    id = "base:${rec.txHash.lowercase(Locale.ROOT)}",
                    title = paymentTitle(rec, peerNameFor(rec)),
                    time = FeedFormat.age(nowSec, rec.createdAtMs / 1000L),
                    amountLabel = formatSignedBaseAmount(rec.amount, outgoing = true),
                    outgoing = true,
                    state = paymentStateForBase(rec),
                    asset = rec.asset,
                    statusLabelOverride = statusLabelFor(rec, payments),
                    statusTone = statusToneFor(rec, payments)
                ),
                timestampMs = rec.createdAtMs,
                baseTxHash = rec.txHash
            )
        }
    }

    fun kasTimedActivityRow(item: PaymentHistoryItem, nowSec: Long): TimedActivityRow {
        val baseRow = WalletHostLogic.activityRow(item, nowSec)
        val labeled = baseRow.copy(
            amountLabel = "${baseRow.amountLabel} \$KAS",
            asset = AssetId.KAS
        )
        return TimedActivityRow(
            row = labeled,
            timestampMs = item.timestampMs,
            baseTxHash = null
        )
    }

    fun mergeHistory(
        kasRows: List<TimedActivityRow>,
        baseRows: List<TimedActivityRow>
    ): List<TimedActivityRow> = (kasRows + baseRows).sortedByDescending { it.timestampMs }

    fun baseHistoryRowId(transfer: BaseHistoryTransfer): String =
        "basehist:${transfer.asset.wireId}:${transfer.txHash.trim().lowercase(Locale.ROOT)}:${transfer.logIndex ?: -1}"

    fun verifiedIncomingBaseChatTransfers(
        entries: List<BaseChatPaymentEntry>,
        ownerPubkey: String?,
        ownBaseAddress: String?
    ): List<BaseHistoryTransfer> {
        val ownBytes = ownBaseAddress?.trim()?.let(Eip55::parse)
            ?.takeUnless(Eip55::isZeroAddress)
            ?: return emptyList()
        if (ownerPubkey.isNullOrBlank() || entries.isEmpty()) return emptyList()
        val ownChecksum = Eip55.checksum(ownBytes)
        val out = ArrayList<BaseHistoryTransfer>()
        for (entry in entries) {
            if (entry.outgoing || !entry.isWellFormed() || !entry.verified || entry.refuted) continue
            if (!entry.matchesOwner(ownerPubkey)) continue
            val toBytes = Eip55.parse(entry.address)?.takeUnless(Eip55::isZeroAddress) ?: continue
            if (!toBytes.contentEquals(ownBytes)) continue
            val amount = entry.amountOrNull() ?: continue
            val fromAddr = entry.evmFrom?.trim()?.let(Eip55::normalize) ?: ""
            out += BaseHistoryTransfer(
                txHash = entry.txHash,
                asset = amount.asset,
                amount = amount,
                from = fromAddr,
                to = ownChecksum,
                direction = BaseHistoryDirection.INCOMING,
                blockNumber = null,
                timestampMs = entry.timestampMs.takeIf { it > 0L }
            )
        }
        return out
    }

    fun verifiedIncomingBaseTipRows(
        alerts: List<FeedDatabase.FeedAlert>,
        nowMs: Long,
        peerNameForPubkey: (String) -> String? = { null }
    ): List<TimedActivityRow> {
        if (alerts.isEmpty()) return emptyList()
        val nowSec = nowMs / 1000L
        val out = ArrayList<TimedActivityRow>()
        for (alert in alerts) {
            if (alert.kind != NostrKind.BASE_TIP_RECEIPT) continue
            val amtText = AlertsLogic.baseTipAmount(alert.text) ?: continue
            val asset = when {
                amtText.endsWith(" USDC") -> AssetId.USDC_BASE
                amtText.endsWith(" ETH") -> AssetId.ETH_BASE
                else -> continue
            }
            val senderName = peerNameForPubkey(alert.actorPubkey)?.trim()?.takeIf { it.isNotEmpty() }
            val title = if (senderName != null) "Tip from $senderName" else "Tip received"
            val tsSec = alert.createdAt.toLong()
            val time = if (tsSec > 0L) FeedFormat.age(nowSec, tsSec) else ""
            out += TimedActivityRow(
                row = ActivityRow(
                    id = "basetip:${alert.id}",
                    title = title,
                    time = time,
                    amountLabel = "+$amtText",
                    outgoing = false,
                    state = PaymentState.CONFIRMED,
                    asset = asset,
                    statusLabelOverride = BasePaymentStatus.CONFIRMED.label,
                    statusTone = ActivityStatusTone.ACCENT
                ),
                timestampMs = tsSec * 1000L,
                baseTxHash = null
            )
        }
        return out
    }

    fun baseHistoryActivityRows(
        transfers: List<BaseHistoryTransfer>,
        ledgerPayments: List<BasePaymentRecord>,
        nowMs: Long,
        peerNameForAddress: (String) -> String? = { null },
        peerNameForTransfer: (BaseHistoryTransfer) -> String? = { null }
    ): List<TimedActivityRow> {
        if (transfers.isEmpty()) return emptyList()
        val ledgerHashes = ledgerPayments.mapTo(HashSet(ledgerPayments.size)) {
            it.txHash.trim().lowercase(Locale.ROOT)
        }
        val seen = HashSet<Triple<String, String, Int>>(transfers.size)
        val seenByAssetTxNoLog = HashSet<Pair<String, String>>(transfers.size)
        val nowSec = nowMs / 1000L
        val out = ArrayList<TimedActivityRow>(transfers.size)
        for (t in transfers) {
            val txHashLower = t.txHash.trim().lowercase(Locale.ROOT)
            if (txHashLower in ledgerHashes) continue
            val assetTx = t.asset.wireId to txHashLower
            if (assetTx in seenByAssetTxNoLog) continue
            if (!seen.add(Triple(t.asset.wireId, txHashLower, t.logIndex ?: -1))) continue
            if (t.logIndex == null) seenByAssetTxNoLog.add(assetTx)
            val outgoing = (t.direction == BaseHistoryDirection.OUTGOING)
            val time = if (t.timestampMs != null) {
                FeedFormat.age(nowSec, t.timestampMs / 1000L)
            } else {
                ""
            }
            out += TimedActivityRow(
                row = ActivityRow(
                    id = baseHistoryRowId(t),
                    title = baseHistoryTitle(t) { addr ->
                        peerNameForTransfer(t)?.trim()?.takeIf { it.isNotEmpty() }
                            ?: peerNameForAddress(addr)
                    },
                    time = time,
                    amountLabel = formatSignedBaseAmount(t.amount, outgoing = outgoing),
                    outgoing = outgoing,
                    state = PaymentState.CONFIRMED,
                    asset = t.asset,
                    statusLabelOverride = BasePaymentStatus.CONFIRMED.label,
                    statusTone = ActivityStatusTone.ACCENT
                ),
                timestampMs = t.timestampMs ?: 0L,
                baseTxHash = t.txHash
            )
        }
        return out
    }

    fun baseHistoryDetailOf(
        transfer: BaseHistoryTransfer,
        peerName: String? = null,
        prices: PriceSnapshot,
        nowMs: Long,
        sentTimeText: String? = null
    ): BasePaymentDetailUiState {
        val counterparty = if (transfer.direction == BaseHistoryDirection.INCOMING) transfer.from else transfer.to
        val resolvedPeerName = peerName?.trim()?.takeIf { it.isNotEmpty() }
        val title = baseHistoryTitle(transfer) { resolvedPeerName }
        val usdText = formatFreshUsd(transfer.amount, prices, nowMs)
        val coinText = if (usdText != null) {
            "${coinLabel(transfer.asset)}$MIDDLE_DOT_SEP$usdText"
        } else {
            coinLabel(transfer.asset)
        }
        val sentText = sentTimeText
            ?: transfer.timestampMs?.let { FeedFormat.age(nowMs / 1000L, it / 1000L) }
            ?: "\u2014"
        return BasePaymentDetailUiState(
            txHash = transfer.txHash,
            title = title,
            amountNumber = formatPlainBaseAmount(transfer.amount),
            assetSymbol = transfer.asset.symbol,
            statusLabel = BasePaymentStatus.CONFIRMED.label,
            statusTone = ActivityStatusTone.ACCENT,
            needsEthToFinish = false,
            coinText = coinText,
            feeCeilingText = transfer.feeWei?.let { formatFeeCeiling(it, prices, nowMs) } ?: "\u2014",
            toShortAddress = shortEip55Address(counterparty),
            toFullAddress = Eip55.normalize(counterparty) ?: counterparty,
            sentText = sentText,
            shortTxHash = shortTxHash(transfer.txHash),
            cancelRowStatusLabel = null,
            cancelRowFeeCeilingText = null,
            canCancel = false,
            isIncoming = transfer.direction == BaseHistoryDirection.INCOMING
        )
    }

    private fun baseHistoryTitle(
        transfer: BaseHistoryTransfer,
        peerNameForAddress: (String) -> String?
    ): String = when (transfer.direction) {
        BaseHistoryDirection.INCOMING -> {
            val target = peerNameForAddress(transfer.from)?.trim()?.takeIf { it.isNotEmpty() }
                ?: transfer.from.trim().takeIf { it.isNotEmpty() }?.let(::shortEip55Address)
            if (target != null) "Received from $target" else "Received"
        }
        BaseHistoryDirection.OUTGOING -> {
            val target = peerNameForAddress(transfer.to)?.trim()?.takeIf { it.isNotEmpty() }
                ?: shortEip55Address(transfer.to)
            "Sent to $target"
        }
        BaseHistoryDirection.SELF -> "Sent to self"
    }

    private fun formatPlainBaseAmount(amount: AssetAmount): String = when (amount.asset) {
        AssetId.USDC_BASE -> formatUsdcPlain(amount.units)
        AssetId.ETH_BASE -> formatEthPlain(amount.units)
        AssetId.KAS -> throw IllegalArgumentException("Unsupported Base asset: ${amount.asset.wireId}")
    }

    fun cancelVisible(
        record: BasePaymentRecord,
        currentBaseAddress: String?,
        payments: Collection<BasePaymentRecord>
    ): Boolean = BaseCancelPolicy.canOfferCancel(record, currentBaseAddress, payments)

    fun formatFeeCeiling(feeWei: BigInteger, prices: PriceSnapshot, nowMs: Long): String {
        val feeAmount = AssetAmount(AssetId.ETH_BASE, feeWei)
        val ethText = "${formatEthCeilingPlain(feeWei)} ETH"
        val usdText = formatFreshUsd(feeAmount, prices, nowMs)
        return if (usdText != null) "$ethText$MIDDLE_DOT_SEP$usdText" else ethText
    }

    fun coinLabel(asset: AssetId): String = when (asset) {
        AssetId.USDC_BASE -> "USDC on Base"
        AssetId.ETH_BASE -> "ETH on Base"
        AssetId.KAS -> "Kaspa"
    }

    fun basePaymentDetailOf(
        record: BasePaymentRecord,
        allPayments: Collection<BasePaymentRecord>,
        currentBaseAddress: String?,
        prices: PriceSnapshot,
        nowMs: Long,
        sentTimeText: String,
        peerName: String? = null
    ): BasePaymentDetailUiState {
        val cancelRow = cancelRowFor(record, allPayments)
        val amountNumber = formatPlainBaseAmount(record.amount)
        return BasePaymentDetailUiState(
            txHash = record.txHash,
            title = paymentTitle(record, peerName),
            amountNumber = amountNumber,
            assetSymbol = record.asset.symbol,
            statusLabel = statusLabelFor(record, allPayments),
            statusTone = statusToneFor(record, allPayments),
            needsEthToFinish = isNeedsEthToFinish(record),
            coinText = coinLabel(record.asset),
            feeCeilingText = formatFeeCeiling(record.maxFeeWei, prices, nowMs),
            toShortAddress = shortEip55Address(record.toAddr),
            toFullAddress = Eip55.normalize(record.toAddr) ?: record.toAddr,
            sentText = sentTimeText,
            shortTxHash = shortTxHash(record.txHash),
            cancelRowStatusLabel = cancelRow?.status?.label,
            cancelRowFeeCeilingText = cancelRow?.let { formatFeeCeiling(it.maxFeeWei, prices, nowMs) },
            canCancel = cancelVisible(record, currentBaseAddress, allPayments)
        )
    }

    fun cancelQuoteUiState(
        quote: BaseCancelFeeQuote?,
        errorMessage: String?,
        prices: PriceSnapshot,
        nowMs: Long
    ): BaseCancelQuoteState = when {
        errorMessage != null -> BaseCancelQuoteState.Error(errorMessage)
        quote == null -> BaseCancelQuoteState.Loading
        quote.overLimit -> BaseCancelQuoteState.Error(BaseConstants.FEES_TOO_HIGH_MESSAGE)
        else -> BaseCancelQuoteState.Ready(formatFeeCeiling(quote.totalCeilingWei, prices, nowMs))
    }

    fun cancelQuoteErrorText(error: Throwable): String {
        if (error is BaseRpcException) {
            return "Couldn\u2019t check network fees right now. Try again."
        }
        val msg = error.message?.trim()
        return if (!msg.isNullOrEmpty()) {
            msg
        } else {
            "Couldn\u2019t check cancel fee right now. Try again."
        }
    }

    fun failureText(outcome: BaseSendOutcome.Failed): String {
        if (outcome.reason == BaseSendFailureReason.FEES_TOO_HIGH) {
            return BaseConstants.FEES_TOO_HIGH_MESSAGE
        }
        val engineMessage = outcome.message.trim()
        if (engineMessage.isNotEmpty()) return engineMessage
        return defaultFailureText(outcome.reason)
    }

    fun defaultFailureText(reason: BaseSendFailureReason): String = when (reason) {
        BaseSendFailureReason.WALLET_UNAVAILABLE -> "Base wallet is not available right now."
        BaseSendFailureReason.INVALID_RECIPIENT -> "Enter a valid Base address."
        BaseSendFailureReason.INVALID_AMOUNT -> "Enter a valid amount."
        BaseSendFailureReason.INSUFFICIENT_BALANCE -> "Not enough balance for this payment."
        BaseSendFailureReason.INSUFFICIENT_ETH_FOR_FEE -> "Not enough ETH on Base to pay the network fee."
        BaseSendFailureReason.FEES_TOO_HIGH -> BaseConstants.FEES_TOO_HIGH_MESSAGE
        BaseSendFailureReason.FEE_QUOTE_UNAVAILABLE -> "Couldn\u2019t check network fees right now. Try again."
        BaseSendFailureReason.SIGNING_REFUSED -> "Could not sign this payment."
        BaseSendFailureReason.REJECTED -> "The Base network rejected this payment."
        BaseSendFailureReason.RPC_UNAVAILABLE -> "Couldn\u2019t reach the Base network right now. Try again."
        BaseSendFailureReason.WIPED -> "Wallet was cleared."
        BaseSendFailureReason.PREVIOUS_PAYMENT_PENDING -> BaseWalletEngine.PREVIOUS_PAYMENT_PENDING_MESSAGE
        BaseSendFailureReason.DUPLICATE_PAYMENT -> BaseWalletEngine.DUPLICATE_PAYMENT_MESSAGE
        BaseSendFailureReason.CANNOT_CANCEL -> "This payment can\u2019t be cancelled."
        BaseSendFailureReason.LEDGER_ERROR -> "Couldn\u2019t save this payment on this phone."
    }

    fun sendOutcomeText(outcome: BaseSendOutcome): String = when (outcome) {
        is BaseSendOutcome.Confirmed -> "Sent"
        is BaseSendOutcome.Pending -> "Sent. Waiting for the network."
        is BaseSendOutcome.Checking -> outcome.message.trim().ifEmpty { BaseWalletEngine.SENDING_CHECKING_MESSAGE }
        is BaseSendOutcome.Failed -> failureText(outcome)
    }

    fun cancelOutcomeText(outcome: BaseSendOutcome): String = when (outcome) {
        is BaseSendOutcome.Confirmed -> BasePaymentLabels.CANCELLED_LABEL
        is BaseSendOutcome.Pending -> "Cancel sent. Waiting for the network."
        is BaseSendOutcome.Checking -> outcome.message.trim().ifEmpty { BaseWalletEngine.SENDING_CHECKING_MESSAGE }
        is BaseSendOutcome.Failed -> failureText(outcome)
    }

    private fun selectRepresentative(siblings: List<BasePaymentRecord>): BasePaymentRecord {
        val mined = siblings.filter { it.isMined }
        if (mined.isNotEmpty()) return newestOf(mined)
        val open = siblings.filter { it.status.isOpen }
        if (open.isNotEmpty()) return newestOf(open)
        return newestOf(siblings)
    }

    private fun newestOf(rows: List<BasePaymentRecord>): BasePaymentRecord =
        rows.sortedWith(
            compareByDescending<BasePaymentRecord> { it.createdAtMs }
                .thenByDescending { it.updatedAtMs }
                .thenBy { it.txHash.lowercase(Locale.ROOT) }
        ).first()
}
