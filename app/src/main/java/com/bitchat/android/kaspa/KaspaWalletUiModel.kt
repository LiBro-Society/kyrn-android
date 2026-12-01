package com.bitchat.android.kaspa

import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.ProfileData
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaMass
import com.bitchat.android.kaspa.core.KaspaUnit
import com.bitchat.android.kaspa.core.KaspaUtxoSelector
import com.bitchat.android.kaspa.core.SendFeeModel
import com.bitchat.android.kaspa.core.UtxoEntry
import com.bitchat.android.kaspa.core.UtxoMath

data class WalletContact(
    val pubkeyHex: String,
    val displayName: String,
    val kaspaAddress: String
)

data class WalletSendReview(
    val toAddress: String,
    val amountSompi: Long,
    val estimatedFeeSompi: Long,
    val recipientName: String? = null,
    val foldedChangeNotice: String? = null,
    val highNetworkFee: Boolean = false
)

data class SendFeePreview(
    val estimatedFeeSompi: Long,
    val warning: String?,
    val foldedChangeSompi: Long = 0L,
    val foldedChangeNotice: String? = null
)

sealed class PaymentHistoryItem {
    abstract val timestampMs: Long
    abstract val txId: String

    data class Sent(val record: PaymentRecord) : PaymentHistoryItem() {
        override val timestampMs: Long get() = record.createdAtMs
        override val txId: String get() = record.txId
    }

    data class Received(
        val record: ReceivedPaymentRecord,
        val displayTitle: String
    ) : PaymentHistoryItem() {
        override val timestampMs: Long get() = record.blockTimeMs
        override val txId: String get() = record.txId
    }
}

/**
 * Pure UI logic for the in-app Wallet screen: backup reminder gating, profile Kaspa address
 * auto-fill (never overwriting existing custom address), Max calculation, fee preview, and contact list.
 */
object KaspaWalletUiModel {

    const val NEARBY_GATEWAY_PRIVACY_LINE =
        "When you have no internet, your phone may hand a signed payment to up to two verified nearby phones to submit for you. Nearby phones that relay it can see that you made this payment."

    fun buildSendReview(
        toAddress: String,
        amountText: String,
        estimatedFeeSompi: Long,
        recipientName: String? = null,
        foldedChangeNotice: String? = null,
        highNetworkFee: Boolean = false
    ): WalletSendReview? {
        val cleanAddr = toAddress.trim()
        if (!KaspaAddress.isValid(cleanAddr)) return null
        val amountSompi = KaspaUnit.sompiFromUserText(amountText) ?: return null
        if (amountSompi <= 0L) return null
        return WalletSendReview(
            toAddress = cleanAddr,
            amountSompi = amountSompi,
            estimatedFeeSompi = estimatedFeeSompi,
            recipientName = recipientName?.trim()?.takeIf { it.isNotEmpty() },
            foldedChangeNotice = foldedChangeNotice,
            highNetworkFee = highNetworkFee
        )
    }

    fun recipientScriptLength(recipientAddress: String?): Int {
        val clean = recipientAddress?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return SendFeeModel.STANDARD_SCRIPT_LEN
        if (!KaspaAddress.isValid(clean)) return SendFeeModel.STANDARD_SCRIPT_LEN
        return runCatching { KaspaAddress.getScriptPublicKey(clean).length / 2 }
            .getOrDefault(SendFeeModel.STANDARD_SCRIPT_LEN)
    }

    fun foldedChangeNotice(amountSompi: Long?, foldedChangeSompi: Long): String? {
        if (amountSompi == null || amountSompi <= 0L || foldedChangeSompi <= 0L) return null
        val exceedsTenPercent = try {
            Math.multiplyExact(foldedChangeSompi, 10L) > amountSompi
        } catch (_: ArithmeticException) {
            true
        }
        return if (exceedsTenPercent) {
            "${KaspaUnit.plain(foldedChangeSompi)} KAS goes to the network as fee"
        } else {
            null
        }
    }

    fun shouldShowBackupReminder(account: FeedAccount.State, wallet: WalletUiSnapshot): Boolean =
        wallet.hasReceivedFunds && !account.walletBackedUp

    fun resolveProfileAddressForInAppUse(existingProfileAddress: String?, inAppWalletAddress: String?): String? {
        val existingValid = existingProfileAddress?.trim()?.takeIf { KaspaAddress.isValid(it) }
        if (existingValid != null) return existingValid
        return inAppWalletAddress?.trim()?.takeIf { KaspaAddress.isValid(it) }
    }

    fun canUseInAppAddressForProfile(existingProfileAddress: String?, inAppWalletAddress: String?): Boolean =
        existingProfileAddress.isNullOrBlank() &&
            !inAppWalletAddress.isNullOrBlank() &&
            KaspaAddress.isValid(inAppWalletAddress)

    fun knownContactsWithKaspaAddress(profiles: Map<String, ProfileData>): List<WalletContact> =
        profiles.entries
            .mapNotNull { (pubkey, profile) ->
                val addr = profile.kaspaAddress?.trim()?.takeIf { KaspaAddress.isValid(it) } ?: return@mapNotNull null
                val name = profile.shownName?.takeIf { it.isNotBlank() } ?: FeedKeys.shortNpub(pubkey)
                WalletContact(pubkeyHex = pubkey, displayName = name, kaspaAddress = addr)
            }
            .sortedBy { it.displayName.lowercase() }

    fun maxSendSompi(
        spendableUtxos: List<UtxoEntry>,
        feeRateSompiPerGram: Long,
        recipientAddress: String? = null
    ): Long {
        if (spendableUtxos.isEmpty()) return 0L
        val capped = SendFeeModel.largestSpendable(spendableUtxos)
        val total = UtxoMath.checkedTotal(capped.map { it.utxoEntry.amount }) ?: return 0L
        val rate = maxOf(KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM, feeRateSompiPerGram)
        val recipientScriptLen = recipientScriptLength(recipientAddress)
        // For Max, there is no change output; price single recipient output.
        val mass = KaspaMass.calculateMass(
            numInputs = capped.size,
            outputScriptLens = listOf(recipientScriptLen),
            payloadSize = 0
        )
        val fee = KaspaMass.calculateFee(mass, rate)
        return (total - fee).coerceAtLeast(0L)
    }

    fun previewSendFee(
        spendableUtxos: List<UtxoEntry>,
        amountText: String,
        feeRateSompiPerGram: Long,
        recipientAddress: String? = null
    ): Pair<Long, String?> {
        val details = previewSendFeeDetails(spendableUtxos, amountText, feeRateSompiPerGram, recipientAddress)
        return details.estimatedFeeSompi to details.warning
    }

    fun previewSendFeeDetails(
        spendableUtxos: List<UtxoEntry>,
        amountText: String,
        feeRateSompiPerGram: Long,
        recipientAddress: String? = null
    ): SendFeePreview {
        val amountSompi = KaspaUnit.sompiFromUserText(amountText)
        val rate = maxOf(KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM, feeRateSompiPerGram)
        val recipientScriptLen = recipientScriptLength(recipientAddress)
        if (amountSompi == null || amountSompi <= 0L) {
            return SendFeePreview(
                estimatedFeeSompi = SendFeeModel.baseFee(1, rate, recipientScriptLen = recipientScriptLen),
                warning = null
            )
        }
        val preview = SendFeeModel.previewAutomaticSelection(
            utxos = spendableUtxos,
            amountSompi = amountSompi,
            feeRateSompiPerGram = rate,
            recipientScriptLen = recipientScriptLen
        )
        if (preview == null) {
            val allInputsFee = SendFeeModel.baseFee(
                inputCount = spendableUtxos.size.coerceAtLeast(1),
                feeRateSompiPerGram = rate,
                recipientScriptLen = recipientScriptLen
            )
            val total = UtxoMath.checkedTotal(spendableUtxos.map { it.utxoEntry.amount }) ?: 0L
            val required = try {
                Math.addExact(amountSompi, allInputsFee)
            } catch (_: ArithmeticException) {
                Long.MAX_VALUE
            }
            return if (total < required) {
                SendFeePreview(allInputsFee, "Not enough KAS")
            } else {
                SendFeePreview(allInputsFee, null)
            }
        }
        val totalFee = try {
            Math.addExact(preview.totalFeeSompi, preview.foldedChangeSompi)
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE
        }
        val notice = foldedChangeNotice(amountSompi, preview.foldedChangeSompi)
        if (preview.storageMassBlocked) {
            return SendFeePreview(
                estimatedFeeSompi = totalFee,
                warning = KaspaUtxoSelector.SMALL_SEND_MASS_MESSAGE,
                foldedChangeSompi = preview.foldedChangeSompi,
                foldedChangeNotice = notice
            )
        }
        return SendFeePreview(
            estimatedFeeSompi = totalFee,
            warning = null,
            foldedChangeSompi = preview.foldedChangeSompi,
            foldedChangeNotice = notice
        )
    }

    fun buildMixedHistory(
        payments: List<PaymentRecord>,
        receivedPayments: List<ReceivedPaymentRecord>,
        verifiedTipReceiptsByTxId: Map<String, VerifiedTipReceiptCache>,
        profiles: Map<String, ProfileData>,
        alerts: List<FeedDatabase.FeedAlert> = emptyList()
    ): List<PaymentHistoryItem> {
        val alertsByEventId = alerts.associateBy { it.id.trim().lowercase() }
        val sentItems = payments.map { PaymentHistoryItem.Sent(it) }
        val receivedItems = receivedPayments.map { rec ->
            val tipReceipt = verifiedTipReceiptsByTxId[rec.txId.trim().lowercase()]
            val verifiedTipperPubkey = tipReceipt?.senderPubkey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            val nameByPubkey = verifiedTipperPubkey?.let { pk ->
                profiles[pk]?.shownName?.takeIf { it.isNotBlank() } ?: FeedKeys.shortNpub(pk)
            }
            val nameByAddress = rec.senderAddress?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { sender ->
                profiles.entries.firstOrNull {
                    it.value.kaspaAddress?.trim().equals(sender, ignoreCase = true)
                }?.let { (pk, profile) ->
                    profile.shownName?.takeIf { it.isNotBlank() } ?: FeedKeys.shortNpub(pk)
                }
            }
            val shortSender = rec.senderAddress?.trim()?.takeIf { it.isNotEmpty() }?.let { addr ->
                if (KaspaAddress.isValid(addr)) KaspaAddress.shortDisplay(addr) else addr
            }
            val title = if (tipReceipt != null) {
                if (nameByPubkey != null) "Tip from $nameByPubkey" else "Tip"
            } else {
                nameByAddress ?: shortSender ?: "Received"
            }
            PaymentHistoryItem.Received(record = rec, displayTitle = title)
        }
        return (sentItems + receivedItems).sortedWith(
            compareByDescending<PaymentHistoryItem> { it.timestampMs }.thenBy { it.txId.lowercase() }
        )
    }
}
