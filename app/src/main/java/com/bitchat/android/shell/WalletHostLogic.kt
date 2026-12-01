package com.bitchat.android.shell

import com.bitchat.android.feed.FeedFormat
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.kaspa.KaspaPaymentLifecycle
import com.bitchat.android.kaspa.KaspaWalletEngine
import com.bitchat.android.kaspa.PaymentEndReason
import com.bitchat.android.kaspa.PaymentHistoryItem
import com.bitchat.android.kaspa.PaymentRecord
import com.bitchat.android.kaspa.PaymentStatus
import com.bitchat.android.kaspa.ReceivedPaymentRecord
import com.bitchat.android.kaspa.WalletContact
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaUnit
import com.bitchat.android.ui.screens.chat.PaymentState
import com.bitchat.android.ui.screens.wallet.ActivityRow
import com.bitchat.android.ui.screens.wallet.OfflineNote
import com.bitchat.android.ui.screens.wallet.PaymentDetailUiState

data class ResolvedWalletRecipient(
    val address: String,
    val displayName: String?
)

/** Relationship between the account's public Nostr profile `kaspa_address` and this phone's in-app wallet. */
sealed class ProfileWalletStatus {
    data object LoadingOrUnavailable : ProfileWalletStatus()
    data class Synced(val address: String) : ProfileWalletStatus()
    data object NotPublished : ProfileWalletStatus()
    data class DifferentWallet(val profileAddress: String) : ProfileWalletStatus()
}

/**
 * Pure UI mapping logic for wallet screens.
 * Every money state comes directly from the ledger's [PaymentRecord] / [ReceivedPaymentRecord].
 */
object WalletHostLogic {

    /** Maps a local outgoing [PaymentRecord] to the UI [PaymentState]. */
    fun paymentStateOf(record: PaymentRecord): PaymentState {
        if (record.isRelayVerified) return PaymentState.CONFIRMED
        return when (record.status) {
            PaymentStatus.SIGNED_OFFLINE ->
                if (record.handedOffAtMs != null) PaymentState.HANDED_NEARBY else PaymentState.SIGNED_WAITING
            PaymentStatus.SENT,
            PaymentStatus.OUTCOME_UNKNOWN,
            PaymentStatus.NOT_CONFIRMED -> PaymentState.SENT
            PaymentStatus.ACCEPTED -> PaymentState.ACCEPTED
            PaymentStatus.CONFIRMED -> PaymentState.CONFIRMED
            PaymentStatus.FAILED,
            PaymentStatus.EXPIRED -> PaymentState.FAILED
        }
    }

    /** Maps a display-only [ReceivedPaymentRecord] to [PaymentState]. */
    fun receivedPaymentStateOf(record: ReceivedPaymentRecord): PaymentState =
        if (record.isAccepted) PaymentState.CONFIRMED else PaymentState.SENT

    /** Short transaction ID display ("4f9c…a21e"). */
    fun formatShortTxId(txId: String): String {
        val clean = txId.trim().lowercase()
        return if (clean.length <= 10) clean else "${clean.take(4)}…${clean.takeLast(4)}"
    }

    /** Signed amount for activity rows and payment detail ("−2.00" / "+44.50"). */
    fun formatSignedAmount(amountSompi: Long, outgoing: Boolean): String {
        val formatted = formatDisplayAmount(amountSompi)
        return if (outgoing) "−$formatted" else "+$formatted"
    }

    /** Two-decimal display for whole/small amounts, keeping extra precision for tiny amounts (<0.01 KAS). */
    fun formatDisplayAmount(amountSompi: Long): String {
        val abs = kotlin.math.abs(amountSompi)
        return if (abs in 1L until 1_000_000L) {
            KaspaUnit.plain(abs)
        } else {
            ShellHints.balanceText(abs)
        }
    }

    fun formatFeeLabel(feeSompi: Long): String = "~${KaspaUnit.plain(feeSompi)}"

    fun offlineMinutes(lastSyncedAtMs: Long, nowMs: Long): Int {
        if (lastSyncedAtMs <= 0L || nowMs <= lastSyncedAtMs) return 0
        return ((nowMs - lastSyncedAtMs) / 60_000L).toInt()
    }

    fun offlineNote(online: Boolean, nearbyGateway: Boolean): OfflineNote = when {
        online -> OfflineNote.NONE
        nearbyGateway -> OfflineNote.HANDED_NEARBY
        else -> OfflineNote.SIGNED_ONLINE
    }

    /**
     * Display-only guard for the calm Kaspa network unreachable line on chat payment cards:
     * shown ONLY when the device is online, `api.kaspa.org` is unreachable, and the card is still pending.
     */
    fun shouldShowOutageLineOnPaymentCard(
        state: PaymentState,
        mine: Boolean,
        checkedOnNetwork: Boolean,
        sentToOtherWallet: Boolean,
        online: Boolean,
        apiUnreachable: Boolean,
        verifiedByRelay: Boolean = false
    ): Boolean {
        if (!online || !apiUnreachable) return false
        return if (mine) {
            state == PaymentState.SIGNED_WAITING ||
                state == PaymentState.HANDED_NEARBY ||
                state == PaymentState.SENT
        } else {
            !checkedOnNetwork && !verifiedByRelay && !sentToOtherWallet
        }
    }

    /** Mark wallet backed up only when all 24 recovery words were actually shown. */
    fun shouldMarkWalletBackedUpOnDone(words: List<String>): Boolean = words.size == 24

    fun sentTitle(record: PaymentRecord): String {
        val target = record.recipientName?.trim()?.takeIf { it.isNotEmpty() }
            ?: KaspaAddress.shortDisplay(record.toAddress)
        return if (!record.tipPostId.isNullOrBlank()) "Tip to $target" else "Sent to $target"
    }

    fun activityRow(item: PaymentHistoryItem, nowSec: Long): ActivityRow = when (item) {
        is PaymentHistoryItem.Sent -> ActivityRow(
            id = "sent:${item.record.txId.lowercase()}",
            title = sentTitle(item.record),
            time = FeedFormat.age(nowSec, item.record.createdAtMs / 1000L),
            amountLabel = formatSignedAmount(item.record.amountSompi, outgoing = true),
            outgoing = true,
            state = paymentStateOf(item.record)
        )
        is PaymentHistoryItem.Received -> ActivityRow(
            id = "recv:${item.record.txId.lowercase()}",
            title = item.displayTitle,
            time = FeedFormat.age(nowSec, item.record.blockTimeMs / 1000L),
            amountLabel = formatSignedAmount(item.record.amountSompi, outgoing = false),
            outgoing = false,
            state = receivedPaymentStateOf(item.record)
        )
    }

    fun paymentDetailOf(
        item: PaymentHistoryItem,
        verifiedRelayNote: String? = null,
        verifiedDirectNote: String? = null
    ): PaymentDetailUiState = when (item) {
        is PaymentHistoryItem.Sent -> paymentDetailOfSent(
            record = item.record,
            verifiedRelayNote = verifiedRelayNote,
            verifiedDirectNote = verifiedDirectNote
        )
        is PaymentHistoryItem.Received -> PaymentDetailUiState(
            title = item.displayTitle,
            amountLabel = formatSignedAmount(item.record.amountSompi, outgoing = false),
            outgoing = false,
            state = receivedPaymentStateOf(item.record),
            txId = formatShortTxId(item.record.txId),
            canMakeNewPayment = false,
            failureDetail = null
        )
    }

    /**
     * Line the payer's chat card shows instead of the plain failed label, or null for the plain label.
     * Only for a payment whose coin was spent elsewhere, matching the detail sheet text.
     */
    fun outgoingCardFailedLine(record: PaymentRecord): String? =
        if (paymentStateOf(record) == PaymentState.FAILED && record.endReason == PaymentEndReason.SPENT_ELSEWHERE) {
            record.statusDetail?.takeIf { it.isNotBlank() } ?: KaspaWalletEngine.SPENT_ELSEWHERE_MESSAGE
        } else {
            null
        }

    fun paymentDetailOfSent(
        record: PaymentRecord,
        verifiedRelayNote: String? = null,
        verifiedDirectNote: String? = null
    ): PaymentDetailUiState {
        val state = paymentStateOf(record)
        val allowRetry = KaspaPaymentLifecycle.canMakeNewPayment(record)
        val failureDetail = if (state == PaymentState.FAILED) {
            if (allowRetry) {
                record.statusDetail?.takeIf { it.isNotBlank() }
                    ?: if (record.endReason == PaymentEndReason.SPENT_ELSEWHERE) {
                        KaspaWalletEngine.SPENT_ELSEWHERE_MESSAGE
                    } else {
                        null
                    }
            } else {
                KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE
            }
        } else {
            null
        }
        val relayVerified = record.isRelayVerified
        val directConfirmed = record.status == PaymentStatus.CONFIRMED
        val statusNote = when {
            relayVerified -> verifiedRelayNote ?: ChatPaymentTimeline.DEFAULT_VERIFIED_RELAY_NOTE
            directConfirmed -> verifiedDirectNote
            record.status == PaymentStatus.OUTCOME_UNKNOWN ||
                record.status == PaymentStatus.NOT_CONFIRMED -> KaspaPaymentLifecycle.statusDescription(record)
            else -> null
        }
        return PaymentDetailUiState(
            title = sentTitle(record),
            amountLabel = formatSignedAmount(record.amountSompi, outgoing = true),
            outgoing = true,
            state = state,
            txId = formatShortTxId(record.txId),
            canMakeNewPayment = allowRetry,
            failureDetail = failureDetail,
            statusNote = statusNote,
            verifiedOnNetwork = directConfirmed,
            verifiedByRelay = relayVerified
        )
    }

    /**
     * Resolves what the user typed in Send's To field: either a mainnet `kaspa:` address (or
     * scanned `kaspa:` URI) or a known contact matched by display name, `@handle`, npub, or pubkey.
     */
    fun resolveRecipient(
        rawInput: String,
        contacts: List<WalletContact>,
        pickedContact: WalletContact? = null
    ): ResolvedWalletRecipient? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null

        val direct = KaspaAddress.fromScanned(trimmed)
        if (KaspaAddress.isValid(direct)) {
            val matchedName = pickedContact?.takeIf { it.kaspaAddress.equals(direct, ignoreCase = true) }?.displayName
                ?: contacts.firstOrNull { it.kaspaAddress.equals(direct, ignoreCase = true) }?.displayName
            return ResolvedWalletRecipient(address = direct, displayName = matchedName)
        }

        if (pickedContact != null &&
            (pickedContact.displayName.equals(trimmed, ignoreCase = true) ||
                pickedContact.kaspaAddress.equals(trimmed, ignoreCase = true))
        ) {
            return ResolvedWalletRecipient(address = pickedContact.kaspaAddress, displayName = pickedContact.displayName)
        }

        val needle = trimmed.removePrefix("@").lowercase()
        val exact = contacts.firstOrNull { c ->
            c.displayName.equals(needle, ignoreCase = true) ||
                c.pubkeyHex.equals(needle, ignoreCase = true) ||
                FeedKeys.npubOf(c.pubkeyHex).equals(needle, ignoreCase = true) ||
                FeedKeys.shortNpub(c.pubkeyHex).equals(trimmed, ignoreCase = true)
        }
        if (exact != null) {
            return ResolvedWalletRecipient(address = exact.kaspaAddress, displayName = exact.displayName)
        }
        return null
    }

    fun shortFirstName(name: String): String =
        name.trim().substringBefore(' ').ifBlank { name.trim() }.take(14)

    /**
     * Classifies whether the user's public Nostr profile points to this phone's in-app wallet,
     * has no `kaspa_address` yet, or points to a different wallet address.
     */
    fun profileWalletStatus(
        inAppAddress: String?,
        profileKaspaAddress: String?,
        profileLoaded: Boolean
    ): ProfileWalletStatus {
        val own = inAppAddress?.trim()?.lowercase()?.takeIf { KaspaAddress.isValid(it) }
            ?: return ProfileWalletStatus.LoadingOrUnavailable
        val prof = profileKaspaAddress?.trim()?.lowercase()?.takeIf { KaspaAddress.isValid(it) }
        if (prof != null) {
            return if (prof.equals(own, ignoreCase = true)) {
                ProfileWalletStatus.Synced(own)
            } else {
                ProfileWalletStatus.DifferentWallet(prof)
            }
        }
        return if (profileLoaded) ProfileWalletStatus.NotPublished else ProfileWalletStatus.LoadingOrUnavailable
    }
}
