package app.kyrn.shell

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
import app.kyrn.kaspa.core.KaspaWalletKey
import app.kyrn.ui.screens.chat.PaymentState
import app.kyrn.ui.screens.wallet.OfflineNote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletHostLogicTest {
    private val addrA = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
    private val addrB = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
    private val txId = "ab".repeat(32)

    private fun baseRecord(
        status: PaymentStatus,
        endReason: PaymentEndReason? = null,
        leftPhoneAtMs: Long? = null,
        handedOffAtMs: Long? = null,
        statusDetail: String? = null,
        tipPostId: String? = null
    ) = PaymentRecord(
        id = txId,
        txId = txId,
        fromAddress = addrA,
        toAddress = addrB,
        amountSompi = 150_000_000L,
        feeSompi = 203_600L,
        status = status,
        statusDetail = statusDetail,
        recipientName = "Jon Reyes",
        tipPostId = tipPostId,
        createdAtMs = 1_000_000L,
        updatedAtMs = 1_000_000L,
        endReason = endReason,
        leftPhoneAtMs = leftPhoneAtMs,
        handedOffAtMs = handedOffAtMs
    )

    @Test
    fun payerCardSaysAnotherWalletSpentItOnlyForSpentElsewhere() {
        assertEquals(
            "Another wallet already spent it",
            WalletHostLogic.outgoingCardFailedLine(
                baseRecord(PaymentStatus.EXPIRED, endReason = PaymentEndReason.SPENT_ELSEWHERE, handedOffAtMs = 1_000_500L)
            )
        )
        assertEquals(
            "Another wallet already spent it",
            WalletHostLogic.outgoingCardFailedLine(
                baseRecord(
                    PaymentStatus.EXPIRED,
                    endReason = PaymentEndReason.SPENT_ELSEWHERE,
                    statusDetail = "   "
                )
            )
        )
        assertEquals(
            KaspaWalletEngine.LEGACY_SPENT_ELSEWHERE_MESSAGE,
            WalletHostLogic.outgoingCardFailedLine(
                baseRecord(
                    PaymentStatus.EXPIRED,
                    endReason = PaymentEndReason.SPENT_ELSEWHERE,
                    statusDetail = KaspaWalletEngine.LEGACY_SPENT_ELSEWHERE_MESSAGE
                )
            )
        )
        assertNull(WalletHostLogic.outgoingCardFailedLine(baseRecord(PaymentStatus.EXPIRED, endReason = PaymentEndReason.UNCERTAIN)))
        assertNull(WalletHostLogic.outgoingCardFailedLine(baseRecord(PaymentStatus.FAILED, endReason = PaymentEndReason.CLEAN_REJECT)))
        assertNull(WalletHostLogic.outgoingCardFailedLine(baseRecord(PaymentStatus.SIGNED_OFFLINE)))
        assertNull(WalletHostLogic.outgoingCardFailedLine(baseRecord(PaymentStatus.CONFIRMED)))
    }

    @Test
    fun paymentStateMapsEveryLedgerStatusAndHandoffFlag() {
        assertEquals(PaymentState.SIGNED_WAITING, WalletHostLogic.paymentStateOf(baseRecord(PaymentStatus.SIGNED_OFFLINE)))
        assertEquals(PaymentState.HANDED_NEARBY, WalletHostLogic.paymentStateOf(baseRecord(PaymentStatus.SIGNED_OFFLINE, handedOffAtMs = 1_001_000L)))
        assertEquals(PaymentState.SENT, WalletHostLogic.paymentStateOf(baseRecord(PaymentStatus.SENT)))
        assertEquals(PaymentState.SENT, WalletHostLogic.paymentStateOf(baseRecord(PaymentStatus.OUTCOME_UNKNOWN)))
        assertEquals(PaymentState.SENT, WalletHostLogic.paymentStateOf(baseRecord(PaymentStatus.NOT_CONFIRMED)))
        assertEquals(PaymentState.ACCEPTED, WalletHostLogic.paymentStateOf(baseRecord(PaymentStatus.ACCEPTED)))
        assertEquals(PaymentState.CONFIRMED, WalletHostLogic.paymentStateOf(baseRecord(PaymentStatus.CONFIRMED)))
        assertEquals(PaymentState.FAILED, WalletHostLogic.paymentStateOf(baseRecord(PaymentStatus.FAILED, PaymentEndReason.CLEAN_REJECT)))
        assertEquals(PaymentState.FAILED, WalletHostLogic.paymentStateOf(baseRecord(PaymentStatus.EXPIRED, PaymentEndReason.SPENT_ELSEWHERE)))
    }

    @Test
    fun paymentDetailNeverOffersPayAgainAfterUncertainOrRejected() {
        val uncertain = WalletHostLogic.paymentDetailOfSent(
            baseRecord(PaymentStatus.EXPIRED, endReason = PaymentEndReason.UNCERTAIN, leftPhoneAtMs = 1_000_000L)
        )
        assertEquals(PaymentState.FAILED, uncertain.state)
        assertFalse(uncertain.canMakeNewPayment)
        assertEquals(KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE, uncertain.failureDetail)

        val rejectedAfter = WalletHostLogic.paymentDetailOfSent(
            baseRecord(PaymentStatus.FAILED, endReason = PaymentEndReason.REJECTED_AFTER_LEAVING, leftPhoneAtMs = 1_000_000L)
        )
        assertFalse(rejectedAfter.canMakeNewPayment)
        assertEquals(KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE, rejectedAfter.failureDetail)

        val handedDep = WalletHostLogic.paymentDetailOfSent(
            baseRecord(PaymentStatus.FAILED, endReason = PaymentEndReason.DEPENDENCY, handedOffAtMs = 1_000_500L)
        )
        assertFalse(handedDep.canMakeNewPayment)

        val spentElsewhere = WalletHostLogic.paymentDetailOfSent(
            baseRecord(PaymentStatus.EXPIRED, endReason = PaymentEndReason.SPENT_ELSEWHERE, statusDetail = "Another wallet already spent it")
        )
        assertTrue(spentElsewhere.canMakeNewPayment)
        assertEquals("Another wallet already spent it", spentElsewhere.failureDetail)

        val spentElsewhereFallback = WalletHostLogic.paymentDetailOfSent(
            baseRecord(PaymentStatus.EXPIRED, endReason = PaymentEndReason.SPENT_ELSEWHERE, statusDetail = null)
        )
        assertTrue(spentElsewhereFallback.canMakeNewPayment)
        assertEquals("Another wallet already spent it", spentElsewhereFallback.failureDetail)

        val cleanReject = WalletHostLogic.paymentDetailOfSent(
            baseRecord(PaymentStatus.FAILED, endReason = PaymentEndReason.CLEAN_REJECT)
        )
        assertTrue(cleanReject.canMakeNewPayment)
    }

    @Test
    fun paymentDetailSurfacesCheckingAndNotConfirmedStatusNotes() {
        val checking = WalletHostLogic.paymentDetailOfSent(baseRecord(PaymentStatus.OUTCOME_UNKNOWN))
        assertEquals(PaymentState.SENT, checking.state)
        assertEquals("Checking network...", checking.statusNote)

        val notConfirmedRec = baseRecord(PaymentStatus.NOT_CONFIRMED, statusDetail = "Sent; waiting for network confirmation")
        val notConfirmed = WalletHostLogic.paymentDetailOfSent(notConfirmedRec)
        assertEquals(PaymentState.SENT, notConfirmed.state)
        assertEquals(KaspaPaymentLifecycle.statusDescription(notConfirmedRec), notConfirmed.statusNote)

        val plainSent = WalletHostLogic.paymentDetailOfSent(baseRecord(PaymentStatus.SENT))
        assertEquals(PaymentState.SENT, plainSent.state)
        assertNull(plainSent.statusNote)
    }

    @Test
    fun receivedPaymentDetailNeverOffersRetryAndUsesConfirmedWhenAccepted() {
        val accepted = PaymentHistoryItem.Received(
            record = ReceivedPaymentRecord(txId, addrA, 200_000_000L, addrB, 1_000_000L, isAccepted = true),
            displayTitle = "Tip from Ana"
        )
        val detail = WalletHostLogic.paymentDetailOf(accepted)
        assertFalse(detail.outgoing)
        assertFalse(detail.canMakeNewPayment)
        assertEquals(PaymentState.CONFIRMED, detail.state)
        assertEquals("+2.00", detail.amountLabel)
        assertEquals("abab…abab", detail.txId)
    }

    @Test
    fun resolveRecipientHandlesDirectAddressUriAndContacts() {
        val pub = "33".repeat(32)
        val contacts = listOf(WalletContact(pub, "Ana Lee", addrB))

        val direct = WalletHostLogic.resolveRecipient(addrB, contacts)
        assertEquals(addrB, direct?.address)
        assertEquals("Ana Lee", direct?.displayName)

        val uri = WalletHostLogic.resolveRecipient("$addrB?amount=5", contacts)
        assertEquals(addrB, uri?.address)

        val byName = WalletHostLogic.resolveRecipient("@Ana Lee", contacts)
        assertEquals(addrB, byName?.address)
        assertEquals("Ana Lee", byName?.displayName)

        val byNpub = WalletHostLogic.resolveRecipient(FeedKeys.npubOf(pub), contacts)
        assertEquals(addrB, byNpub?.address)

        assertNull(WalletHostLogic.resolveRecipient("not-an-address", contacts))
        assertNull(WalletHostLogic.resolveRecipient("kaspatest:qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqkx9awp4e", contacts))
    }

    @Test
    fun offlineHelpersAndBackupWordGuard() {
        assertEquals(OfflineNote.NONE, WalletHostLogic.offlineNote(online = true, nearbyGateway = true))
        assertEquals(OfflineNote.NONE, WalletHostLogic.offlineNote(online = true, nearbyGateway = false, bluetoothOff = true))
        assertEquals(OfflineNote.HANDED_NEARBY, WalletHostLogic.offlineNote(online = false, nearbyGateway = true))
        assertEquals(OfflineNote.BLUETOOTH_OFF, WalletHostLogic.offlineNote(online = false, nearbyGateway = true, bluetoothOff = true))
        assertEquals(OfflineNote.BLUETOOTH_OFF, WalletHostLogic.offlineNote(online = false, nearbyGateway = false, bluetoothOff = true))
        assertEquals(OfflineNote.NEARBY_OFF, WalletHostLogic.offlineNote(online = false, nearbyGateway = false, nearbyOff = true))
        assertEquals(OfflineNote.LOCATION_OFF, WalletHostLogic.offlineNote(online = false, nearbyGateway = false, radioState = NearbyRadioState.LOCATION_OFF))
        assertEquals(OfflineNote.NEEDS_PERMISSION, WalletHostLogic.offlineNote(online = false, nearbyGateway = false, radioState = NearbyRadioState.NEEDS_PERMISSION))
        assertEquals(OfflineNote.NOT_SUPPORTED, WalletHostLogic.offlineNote(online = false, nearbyGateway = true, radioState = NearbyRadioState.NOT_SUPPORTED))
        assertEquals(OfflineNote.SIGNED_ONLINE, WalletHostLogic.offlineNote(online = false, nearbyGateway = false))
        assertEquals(OfflineNote.SIGNED_ONLINE, WalletHostLogic.offlineNote(online = false, nearbyGateway = false, bluetoothOff = false))

        assertTrue(WalletHostLogic.isOfflineBluetoothBlocked(OfflineNote.BLUETOOTH_OFF))
        assertTrue(WalletHostLogic.isOfflineBluetoothBlocked(OfflineNote.LOCATION_OFF))
        assertTrue(WalletHostLogic.isOfflineBluetoothBlocked(OfflineNote.NEEDS_PERMISSION))
        assertTrue(WalletHostLogic.isOfflineBluetoothBlocked(OfflineNote.NEARBY_OFF))
        assertTrue(WalletHostLogic.isOfflineBluetoothBlocked(OfflineNote.NOT_SUPPORTED))
        assertFalse(WalletHostLogic.isOfflineBluetoothBlocked(OfflineNote.NONE))
        assertFalse(WalletHostLogic.isOfflineBluetoothBlocked(OfflineNote.HANDED_NEARBY))
        assertFalse(WalletHostLogic.isOfflineBluetoothBlocked(OfflineNote.SIGNED_ONLINE))

        assertEquals(0, WalletHostLogic.offlineMinutes(0L, 1_000_000L))
        assertEquals(5, WalletHostLogic.offlineMinutes(1_000_000L, 1_300_000L))

        assertFalse(WalletHostLogic.shouldMarkWalletBackedUpOnDone(emptyList()))
        assertFalse(WalletHostLogic.shouldMarkWalletBackedUpOnDone(List(23) { "orbit" }))
        assertTrue(WalletHostLogic.shouldMarkWalletBackedUpOnDone(List(24) { "orbit" }))
    }

    @Test
    fun profileWalletStatusClassifiesLoadingSyncedNotPublishedAndDifferentWallet() {
        assertEquals(
            ProfileWalletStatus.LoadingOrUnavailable,
            WalletHostLogic.profileWalletStatus(inAppAddress = null, profileKaspaAddress = addrA, profileLoaded = true)
        )
        assertEquals(
            ProfileWalletStatus.LoadingOrUnavailable,
            WalletHostLogic.profileWalletStatus(inAppAddress = addrA, profileKaspaAddress = null, profileLoaded = false)
        )
        assertEquals(
            ProfileWalletStatus.NotPublished,
            WalletHostLogic.profileWalletStatus(inAppAddress = addrA, profileKaspaAddress = null, profileLoaded = true)
        )
        assertEquals(
            ProfileWalletStatus.Synced(addrA),
            WalletHostLogic.profileWalletStatus(inAppAddress = addrA, profileKaspaAddress = addrA.uppercase(), profileLoaded = false)
        )
        assertEquals(
            ProfileWalletStatus.DifferentWallet(addrB),
            WalletHostLogic.profileWalletStatus(inAppAddress = addrA, profileKaspaAddress = addrB, profileLoaded = false)
        )
    }

    @Test
    fun formatProfileAddressShortensKaspaAndBaseCleanly() {
        assertEquals(KaspaAddress.shortDisplay(addrA), WalletHostLogic.formatProfileAddress(addrA))
        val baseLower = "0xd8da6bf26964af9d7eed9e03e53415d37aa96045"
        assertEquals("0xd8dA…6045", WalletHostLogic.formatProfileAddress(baseLower))
        assertEquals("0xd8dA…6045", WalletHostLogic.formatProfileAddress("  0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045  "))
    }

    @Test
    fun outageLineOnPaymentCardOnlyShowsWhenOnlineApiUnreachableAndCardPending() {
        assertFalse(WalletHostLogic.shouldShowOutageLineOnPaymentCard(PaymentState.SIGNED_WAITING, mine = true, checkedOnNetwork = false, sentToOtherWallet = false, online = false, apiUnreachable = true))
        assertFalse(WalletHostLogic.shouldShowOutageLineOnPaymentCard(PaymentState.SIGNED_WAITING, mine = true, checkedOnNetwork = false, sentToOtherWallet = false, online = true, apiUnreachable = false))
        assertFalse(WalletHostLogic.shouldShowOutageLineOnPaymentCard(PaymentState.SENT, mine = false, checkedOnNetwork = false, sentToOtherWallet = false, online = false, apiUnreachable = true))

        assertTrue(WalletHostLogic.shouldShowOutageLineOnPaymentCard(PaymentState.SIGNED_WAITING, mine = true, checkedOnNetwork = false, sentToOtherWallet = false, online = true, apiUnreachable = true))
        assertTrue(WalletHostLogic.shouldShowOutageLineOnPaymentCard(PaymentState.HANDED_NEARBY, mine = true, checkedOnNetwork = false, sentToOtherWallet = false, online = true, apiUnreachable = true))
        assertTrue(WalletHostLogic.shouldShowOutageLineOnPaymentCard(PaymentState.SENT, mine = true, checkedOnNetwork = false, sentToOtherWallet = false, online = true, apiUnreachable = true))
        assertFalse(WalletHostLogic.shouldShowOutageLineOnPaymentCard(PaymentState.ACCEPTED, mine = true, checkedOnNetwork = false, sentToOtherWallet = false, online = true, apiUnreachable = true))
        assertFalse(WalletHostLogic.shouldShowOutageLineOnPaymentCard(PaymentState.CONFIRMED, mine = true, checkedOnNetwork = false, sentToOtherWallet = false, online = true, apiUnreachable = true))
        assertFalse(WalletHostLogic.shouldShowOutageLineOnPaymentCard(PaymentState.FAILED, mine = true, checkedOnNetwork = false, sentToOtherWallet = false, online = true, apiUnreachable = true))

        assertTrue(WalletHostLogic.shouldShowOutageLineOnPaymentCard(PaymentState.SENT, mine = false, checkedOnNetwork = false, sentToOtherWallet = false, online = true, apiUnreachable = true))
        assertTrue(WalletHostLogic.shouldShowOutageLineOnPaymentCard(PaymentState.SIGNED_WAITING, mine = false, checkedOnNetwork = false, sentToOtherWallet = false, online = true, apiUnreachable = true))
        assertFalse(WalletHostLogic.shouldShowOutageLineOnPaymentCard(PaymentState.CONFIRMED, mine = false, checkedOnNetwork = true, sentToOtherWallet = false, online = true, apiUnreachable = true))
        assertFalse(WalletHostLogic.shouldShowOutageLineOnPaymentCard(PaymentState.SENT, mine = false, checkedOnNetwork = false, sentToOtherWallet = true, online = true, apiUnreachable = true))
    }

    @Test
    fun outgoingRelayVerifiedPaymentUpgradesToConfirmedWithRelayProvenanceUntilDirectOrRefuted() {
        val handed = baseRecord(PaymentStatus.SIGNED_OFFLINE, handedOffAtMs = 1_001_000L)
        assertEquals(PaymentState.HANDED_NEARBY, WalletHostLogic.paymentStateOf(handed))
        assertEquals("Sent offline", KaspaPaymentLifecycle.statusLabel(handed))
        val handedDetail = WalletHostLogic.paymentDetailOfSent(
            record = handed,
            verifiedRelayNote = "Verified on Kaspa via relay",
            verifiedDirectNote = "Verified on Kaspa"
        )
        assertEquals(PaymentState.HANDED_NEARBY, handedDetail.state)
        assertFalse(handedDetail.verifiedByRelay)
        assertFalse(handedDetail.verifiedOnNetwork)
        assertNull(handedDetail.statusNote)

        val relayVerified = handed.copy(relayVerifiedAtMs = 1_002_000L, relayRefuted = false)
        assertTrue(relayVerified.isRelayVerified)
        assertEquals(PaymentState.CONFIRMED, WalletHostLogic.paymentStateOf(relayVerified))
        assertEquals("Confirmed", KaspaPaymentLifecycle.statusLabel(relayVerified))
        assertEquals("Confirmed", KaspaPaymentLifecycle.statusDescription(relayVerified))
        val relayActivity = WalletHostLogic.activityRow(PaymentHistoryItem.Sent(relayVerified), nowSec = 1_100L)
        assertEquals(PaymentState.CONFIRMED, relayActivity.state)
        val relayDetail = WalletHostLogic.paymentDetailOf(
            item = PaymentHistoryItem.Sent(relayVerified),
            verifiedRelayNote = "Verified on Kaspa via relay",
            verifiedDirectNote = "Verified on Kaspa"
        )
        assertEquals(PaymentState.CONFIRMED, relayDetail.state)
        assertTrue(relayDetail.verifiedByRelay)
        assertFalse(relayDetail.verifiedOnNetwork)
        assertEquals("Verified on Kaspa via relay", relayDetail.statusNote)

        val relayAccepted = relayVerified.copy(status = PaymentStatus.ACCEPTED)
        assertTrue(relayAccepted.isRelayVerified)
        assertEquals(PaymentState.CONFIRMED, WalletHostLogic.paymentStateOf(relayAccepted))
        val relayAcceptedDetail = WalletHostLogic.paymentDetailOfSent(
            record = relayAccepted,
            verifiedRelayNote = "Verified on Kaspa via relay",
            verifiedDirectNote = "Verified on Kaspa"
        )
        assertEquals(PaymentState.CONFIRMED, relayAcceptedDetail.state)
        assertTrue(relayAcceptedDetail.verifiedByRelay)
        assertFalse(relayAcceptedDetail.verifiedOnNetwork)
        assertEquals("Verified on Kaspa via relay", relayAcceptedDetail.statusNote)

        val directConfirmed = baseRecord(PaymentStatus.CONFIRMED)
        assertFalse(directConfirmed.isRelayVerified)
        val directDetail = WalletHostLogic.paymentDetailOfSent(
            record = directConfirmed,
            verifiedRelayNote = "Verified on Kaspa via relay",
            verifiedDirectNote = "Verified on Kaspa"
        )
        assertEquals(PaymentState.CONFIRMED, directDetail.state)
        assertFalse(directDetail.verifiedByRelay)
        assertTrue(directDetail.verifiedOnNetwork)
        assertEquals("Verified on Kaspa", directDetail.statusNote)

        val refuted = relayVerified.copy(relayVerifiedAtMs = null, relayRefuted = true)
        assertFalse(refuted.isRelayVerified)
        assertEquals(PaymentState.HANDED_NEARBY, WalletHostLogic.paymentStateOf(refuted))
        assertEquals("Sent offline", KaspaPaymentLifecycle.statusLabel(refuted))
    }
}
