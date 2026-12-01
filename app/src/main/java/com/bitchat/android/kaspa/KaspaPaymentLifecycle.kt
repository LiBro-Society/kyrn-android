package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.KaspaUnit
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Payment lifecycle helpers: monotonic status transitions, newest-first sorting,
 * safe explorer URL construction, and human-readable status formatting.
 */
object KaspaPaymentLifecycle {
    const val HANDED_OFF_STATUS_LABEL = "Sent offline"
    private val HEX_64 = Regex("^[0-9a-f]{64}$")

    fun explorerTransactionUrl(txId: String?): String? {
        val clean = txId?.trim()?.lowercase() ?: return null
        if (!HEX_64.matches(clean)) return null
        return "https://explorer.kaspa.org/txs/$clean"
    }

    fun sortedNewestFirst(records: List<PaymentRecord>): List<PaymentRecord> =
        records.sortedWith(
            compareByDescending<PaymentRecord> { it.createdAtMs }
                .thenByDescending { it.updatedAtMs }
                .thenBy { it.txId }
        )

    fun canTransition(from: PaymentStatus, to: PaymentStatus): Boolean {
        return canTransition(from, to, endReason = null)
    }

    fun canTransition(from: PaymentStatus, to: PaymentStatus, endReason: PaymentEndReason?): Boolean {
        if (from == to) return true
        if ((from == PaymentStatus.EXPIRED || from == PaymentStatus.FAILED) &&
            (endReason == PaymentEndReason.UNCERTAIN || endReason == PaymentEndReason.REJECTED_AFTER_LEAVING) &&
            (to == PaymentStatus.ACCEPTED || to == PaymentStatus.CONFIRMED)
        ) {
            return true
        }
        return when (from) {
            PaymentStatus.SIGNED_OFFLINE -> to in setOf(
                PaymentStatus.SENT,
                PaymentStatus.OUTCOME_UNKNOWN,
                PaymentStatus.NOT_CONFIRMED,
                PaymentStatus.ACCEPTED,
                PaymentStatus.CONFIRMED,
                PaymentStatus.EXPIRED,
                PaymentStatus.FAILED
            )
            PaymentStatus.SENT -> to in setOf(
                PaymentStatus.OUTCOME_UNKNOWN,
                PaymentStatus.NOT_CONFIRMED,
                PaymentStatus.ACCEPTED,
                PaymentStatus.CONFIRMED,
                PaymentStatus.EXPIRED,
                PaymentStatus.FAILED
            )
            PaymentStatus.OUTCOME_UNKNOWN -> to in setOf(
                PaymentStatus.SENT,
                PaymentStatus.NOT_CONFIRMED,
                PaymentStatus.ACCEPTED,
                PaymentStatus.CONFIRMED,
                PaymentStatus.EXPIRED,
                PaymentStatus.FAILED
            )
            PaymentStatus.NOT_CONFIRMED -> to in setOf(
                PaymentStatus.SENT,
                PaymentStatus.ACCEPTED,
                PaymentStatus.CONFIRMED,
                PaymentStatus.EXPIRED,
                PaymentStatus.FAILED
            )
            PaymentStatus.ACCEPTED -> to == PaymentStatus.CONFIRMED
            PaymentStatus.CONFIRMED, PaymentStatus.EXPIRED, PaymentStatus.FAILED -> false
        }
    }

    fun canMakeNewPayment(record: PaymentRecord): Boolean {
        if (record.status != PaymentStatus.FAILED && record.status != PaymentStatus.EXPIRED) return false
        return when (record.endReason) {
            PaymentEndReason.NEVER_LEFT -> record.leftPhoneAtMs == null && record.handedOffAtMs == null
            PaymentEndReason.SPENT_ELSEWHERE -> true
            PaymentEndReason.CLEAN_REJECT -> record.handedOffAtMs == null
            PaymentEndReason.DEPENDENCY -> record.leftPhoneAtMs == null && record.handedOffAtMs == null
            PaymentEndReason.UNCERTAIN,
            PaymentEndReason.REJECTED_AFTER_LEAVING,
            null -> false
        }
    }

    fun statusLabel(record: PaymentRecord): String = when {
        record.isRelayVerified -> PaymentStatus.CONFIRMED.label
        record.status == PaymentStatus.SIGNED_OFFLINE && record.handedOffAtMs != null -> HANDED_OFF_STATUS_LABEL
        else -> record.status.label
    }

    fun statusDescription(record: PaymentRecord): String {
        if (record.isRelayVerified) return PaymentStatus.CONFIRMED.label
        return when (record.status) {
            PaymentStatus.SIGNED_OFFLINE -> if (record.handedOffAtMs != null) {
                HANDED_OFF_STATUS_LABEL
            } else {
                "Signed (waiting for internet)"
            }
            PaymentStatus.SENT -> "Sent"
            PaymentStatus.OUTCOME_UNKNOWN -> "Checking network..."
            PaymentStatus.NOT_CONFIRMED -> record.statusDetail ?: SendOutcomeUnknownException.MESSAGE
            PaymentStatus.ACCEPTED -> "Accepted"
            PaymentStatus.CONFIRMED -> "Confirmed"
            PaymentStatus.EXPIRED -> if (canMakeNewPayment(record)) {
                record.statusDetail ?: KaspaWalletEngine.SPENT_ELSEWHERE_MESSAGE
            } else {
                KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE
            }
            PaymentStatus.FAILED -> if (canMakeNewPayment(record)) {
                record.statusDetail ?: "Failed"
            } else {
                KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE
            }
        }
    }

    fun formatAmountKas(sompi: Long): String = "${KaspaUnit.plain(sompi)} KAS"

    fun formatTimestamp(ms: Long): String =
        SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(ms))
}
