package app.kyrn.shell

import app.kyrn.base.Eip55
import app.kyrn.feed.FeedFormat
import app.kyrn.feed.FeedKeys
import app.kyrn.kaspa.KaspaPaymentLifecycle
import app.kyrn.kaspa.KaspaWalletEngine
import app.kyrn.kaspa.PaymentEndReason
import app.kyrn.kaspa.PaymentHistoryItem
import app.kyrn.kaspa.PaymentRecord
import app.kyrn.kaspa.PaymentStatus
import app.kyrn.kaspa.ReceivedPaymentRecord
import app.kyrn.kaspa.WalletContact
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.ui.screens.chat.PaymentState
import app.kyrn.ui.screens.wallet.ActivityRow
import app.kyrn.ui.screens.wallet.OfflineNote
import app.kyrn.ui.screens.wallet.PaymentDetailUiState

data class ResolvedWalletRecipient(
    val address: String,
    val displayName: String?
)

sealed class ProfileWalletStatus {
    data object LoadingOrUnavailable : ProfileWalletStatus()
    data class Synced(val address: String) : ProfileWalletStatus()
    data object NotPublished : ProfileWalletStatus()
    data class DifferentWallet(val profileAddress: String) : ProfileWalletStatus()
}

object WalletHostLogic {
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

    fun receivedPaymentStateOf(record: ReceivedPaymentRecord): PaymentState =
        if (record.isAccepted) PaymentState.CONFIRMED else PaymentState.SENT

    fun formatShortTxId(txId: String): String {
        val clean = txId.trim().lowercase()
        return if (clean.length <= 10) clean else "${clean.take(4)}…${clean.takeLast(4)}"
    }

    fun formatSignedAmount(amountSompi: Long, outgoing: Boolean): String {
        val formatted = formatDisplayAmount(amountSompi)
        return if (outgoing) "−$formatted" else "+$formatted"
    }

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

    fun offlineNote(
        online: Boolean,
        nearbyGateway: Boolean,
        bluetoothOff: Boolean = false,
        nearbyOff: Boolean = false,
        radioState: NearbyRadioState? = null
    ): OfflineNote {
        if (online) return OfflineNote.NONE
        if (radioState != null) {
            return when (radioState) {
                NearbyRadioState.BLUETOOTH_OFF -> OfflineNote.BLUETOOTH_OFF
                NearbyRadioState.LOCATION_OFF -> OfflineNote.LOCATION_OFF
                NearbyRadioState.NEEDS_PERMISSION -> OfflineNote.NEEDS_PERMISSION
                NearbyRadioState.STOPPED_BY_USER -> OfflineNote.NEARBY_OFF
                NearbyRadioState.NOT_SUPPORTED -> OfflineNote.NOT_SUPPORTED
                NearbyRadioState.READY, NearbyRadioState.TURNING_ON ->
                    if (nearbyGateway) OfflineNote.HANDED_NEARBY else OfflineNote.SIGNED_ONLINE
            }
        }
        return when {
            bluetoothOff -> OfflineNote.BLUETOOTH_OFF
            nearbyOff -> OfflineNote.NEARBY_OFF
            nearbyGateway -> OfflineNote.HANDED_NEARBY
            else -> OfflineNote.SIGNED_ONLINE
        }
    }

    fun isOfflineBluetoothBlocked(note: OfflineNote): Boolean =
        note == OfflineNote.BLUETOOTH_OFF ||
            note == OfflineNote.LOCATION_OFF ||
            note == OfflineNote.NEEDS_PERMISSION ||
            note == OfflineNote.NEARBY_OFF ||
            note == OfflineNote.NOT_SUPPORTED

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

    fun formatProfileAddress(address: String): String {
        val trimmed = address.trim()
        return if (Eip55.parse(trimmed) != null) {
            BaseWalletUiLogic.shortEip55Address(trimmed)
        } else {
            KaspaAddress.shortDisplay(trimmed)
        }
    }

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

    fun profileBaseWalletStatus(
        inAppBaseAddress: String?,
        profileBaseAddress: String?,
        profileLoaded: Boolean
    ): ProfileWalletStatus {
        val ownBytes = inAppBaseAddress?.trim()?.let(Eip55::parse)
            ?.takeUnless(Eip55::isZeroAddress)
            ?: return ProfileWalletStatus.LoadingOrUnavailable
        val ownChecksummed = Eip55.checksum(ownBytes)
        val profBytes = profileBaseAddress?.trim()?.let(Eip55::parse)
            ?.takeUnless(Eip55::isZeroAddress)
        if (profBytes != null) {
            return if (profBytes.contentEquals(ownBytes)) {
                ProfileWalletStatus.Synced(ownChecksummed)
            } else {
                ProfileWalletStatus.DifferentWallet(Eip55.checksum(profBytes))
            }
        }
        return if (profileLoaded) ProfileWalletStatus.NotPublished else ProfileWalletStatus.LoadingOrUnavailable
    }

    fun profilePaymentAddressesStatus(
        inAppKaspaAddress: String?,
        profileKaspaAddress: String?,
        inAppBaseAddress: String?,
        profileBaseAddress: String?,
        profileLoaded: Boolean
    ): ProfileWalletStatus {
        val kaspaStatus = profileWalletStatus(inAppKaspaAddress, profileKaspaAddress, profileLoaded)
        val baseStatus = profileBaseWalletStatus(inAppBaseAddress, profileBaseAddress, profileLoaded)
        return when {
            kaspaStatus is ProfileWalletStatus.DifferentWallet -> kaspaStatus
            baseStatus is ProfileWalletStatus.DifferentWallet -> baseStatus
            kaspaStatus is ProfileWalletStatus.Synced && baseStatus is ProfileWalletStatus.Synced -> kaspaStatus
            kaspaStatus is ProfileWalletStatus.LoadingOrUnavailable ||
                baseStatus is ProfileWalletStatus.LoadingOrUnavailable -> ProfileWalletStatus.LoadingOrUnavailable
            else -> ProfileWalletStatus.NotPublished
        }
    }
}
