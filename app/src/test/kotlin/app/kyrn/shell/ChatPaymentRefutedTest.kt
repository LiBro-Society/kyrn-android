package app.kyrn.shell

import app.kyrn.kaspa.ChatPaymentProtocol
import app.kyrn.kaspa.ChatPaymentTagPayload
import app.kyrn.kaspa.core.KaspaWalletKey
import app.kyrn.ui.screens.chat.ChatItem
import app.kyrn.ui.screens.chat.PaymentState
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPaymentRefutedTest {
    private val receiverWallet = requireNotNull(KaspaWalletKey.fromWalletSeedHex("11".repeat(32))) { "fixture seed" }
    private val payerWallet = requireNotNull(KaspaWalletKey.fromWalletSeedHex("22".repeat(32))) { "fixture seed" }
    private val ownAddr = receiverWallet.address
    private val payerAddr = payerWallet.address
    private val txId = "ab".repeat(32)
    private val receiverPub = "aa".repeat(32)
    private val payerPub = "cc".repeat(32)
    private val attackerPub = "dd".repeat(32)
    private val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)

    private fun incoming(
        ownerPubkey: String = receiverPub,
        verifiedOnNetwork: Boolean = false,
        pendingOffline: Boolean = false,
        verifiedByRelay: Boolean = false,
        refuted: Boolean = false
    ): ChatPaymentEntry = ChatPaymentEntry(
        txId = txId,
        peerPubkey = payerPub,
        outgoing = false,
        amountSompi = 500_000_000L,
        address = ownAddr,
        timestampMs = 1_000L,
        verifiedOnNetwork = verifiedOnNetwork,
        kaspaSigHex = validSig,
        ownerPubkey = ownerPubkey,
        pendingOffline = pendingOffline,
        verifiedByRelay = verifiedByRelay,
        refuted = refuted
    )

    private fun mergeIncoming(entry: ChatPaymentEntry, online: Boolean): ChatItem.Payment =
        ChatPaymentTimeline.merge(
            bubbles = emptyList(),
            entries = listOf(entry),
            peerPubkey = payerPub,
            livePaymentsByTxId = emptyMap(),
            peerFirstName = "Peer",
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr,
            online = online
        ).single() as ChatItem.Payment

    @Test
    fun markIncomingRefutedSetsFlagOnMatchingIncomingEntryOnly() {
        val result = ChatPaymentStore.markIncomingRefutedInList(
            listOf(incoming()), receiverPub, txId, payerPub
        )
        assertTrue(result.single().refuted)
        assertFalse(result.single().relayRefuted)
    }

    @Test
    fun markIncomingRefutedLeavesVerifiedOutgoingAndOtherOwnerEntriesAlone() {
        val verified = incoming(verifiedOnNetwork = true)
        val outgoing = ChatPaymentEntry(
            txId = txId,
            peerPubkey = payerPub,
            outgoing = true,
            amountSompi = 500_000_000L,
            address = payerAddr,
            timestampMs = 2_000L,
            ownerPubkey = receiverPub
        )
        val otherOwner = incoming(ownerPubkey = attackerPub)
        val result = ChatPaymentStore.markIncomingRefutedInList(
            listOf(verified, outgoing, otherOwner), receiverPub, txId, payerPub
        )
        assertEquals(3, result.size)
        assertFalse(result[0].refuted)
        assertFalse(result[1].refuted)
        assertFalse(result[2].refuted)
    }

    @Test
    fun revokeIncomingRelayVerificationSetsRefutedAndRelayRefuted() {
        val relayClaim = incoming(verifiedByRelay = true)
        val result = ChatPaymentStore.revokeIncomingRelayVerificationInList(
            listOf(relayClaim), receiverPub, txId, payerPub
        ).single()
        assertTrue(result.refuted)
        assertTrue(result.relayRefuted)
        assertFalse(result.verifiedByRelay)
    }

    @Test
    fun markIncomingVerifiedClearsRefuted() {
        val refutedEntry = incoming(refuted = true)
        val result = ChatPaymentStore.markIncomingVerifiedInList(
            listOf(refutedEntry), receiverPub, txId, payerPub, 500_000_000L, ownAddr, validSig
        ).single()
        assertTrue(result.verifiedOnNetwork)
        assertFalse(result.refuted)
    }

    @Test
    fun unrefutedSignedIncomingShowsOfflinePendingWhenOffline() {
        val card = mergeIncoming(incoming(refuted = false), online = false)
        assertEquals(PaymentState.SIGNED_WAITING, card.state)
    }

    @Test
    fun refutedSignedIncomingIsNotConfirmedOfflineOrOnline() {
        val refutedEntry = incoming(refuted = true)
        val offline = mergeIncoming(refutedEntry, online = false)
        val online = mergeIncoming(refutedEntry, online = true)
        assertEquals(PaymentState.SENT, offline.state)
        assertEquals(PaymentState.SENT, online.state)
    }

    @Test
    fun relayVerifiedEntryThatIsRefutedIsNotShownAsConfirmed() {
        val card = mergeIncoming(incoming(verifiedByRelay = true, refuted = true), online = true)
        assertEquals(PaymentState.SENT, card.state)
        assertFalse(card.verifiedByRelay)
    }

    @Test
    fun refutedFlagSurvivesGsonRoundTrip() {
        val gson = Gson()
        val json = gson.toJson(incoming(refuted = true))
        val parsed = gson.fromJson(json, ChatPaymentEntry::class.java)
        assertTrue(parsed.refuted)
    }

    @Test
    fun entryJsonWithoutRefutedKeyParsesAsNotRefuted() {
        val json = """{"txId":"$txId","peerPubkey":"$payerPub","outgoing":false,"amountSompi":500000000,"address":"$ownAddr","timestampMs":1000,"verifiedOnNetwork":false,"kaspaSigHex":"$validSig","ownerPubkey":"$receiverPub","pendingOffline":false,"verifiedByRelay":false,"relayRefuted":false}"""
        val parsed = Gson().fromJson(json, ChatPaymentEntry::class.java)
        assertFalse(parsed.refuted)
    }
    private fun inboxText(list: List<ChatPaymentEntry>): String =
        chatPaymentInboxInputs(
            ownerPubkey = receiverPub,
            entries = list,
            livePaymentsByTxId = emptyMap(),
            ownWalletAddress = ownAddr,
            isKnownPeer = { true }
        ).single().messages.single().text

    @Test
    fun refutedClaimIsNotPromotedByRelayReplayOrRelayFallback() {
        val refutedList = ChatPaymentStore.markIncomingRefutedInList(listOf(incoming()), receiverPub, txId, payerPub)
        val payload = ChatPaymentTagPayload(txId = txId, amountSompi = 500_000_000L, address = ownAddr, kaspaSigHex = validSig)

        val replayed = ChatPaymentStore.recordIncomingInList(
            refutedList, receiverPub, payerPub, payload, 2_000L, verifiedByRelay = true
        )
        assertFalse(replayed.single().verifiedByRelay)
        assertTrue(replayed.single().refuted)
        assertFalse(inboxText(replayed).startsWith("Received"))

        val fallback = ChatPaymentStore.markIncomingRelayVerifiedInList(
            refutedList, receiverPub, txId, payerPub, 500_000_000L, ownAddr, validSig
        )
        assertFalse(fallback.single().verifiedByRelay)
        assertFalse(inboxText(fallback).startsWith("Received"))
    }

    @Test
    fun relayVerifiedClaimRefutedLaterNeverReadsReceivedInInbox() {
        val list = ChatPaymentStore.markIncomingRefutedInList(
            listOf(incoming(verifiedByRelay = true)), receiverPub, txId, payerPub
        )
        assertTrue(list.single().refuted)
        assertTrue(list.single().verifiedByRelay)
        assertFalse(inboxText(list).startsWith("Received"))
    }

    @Test
    fun relayVerifiedClaimNotRefutedStillReadsReceivedInInbox() {
        assertTrue(inboxText(listOf(incoming(verifiedByRelay = true))).startsWith("Received"))
    }

    @Test
    fun directVerificationStillClearsARefutedClaim() {
        val refutedList = ChatPaymentStore.markIncomingRefutedInList(listOf(incoming()), receiverPub, txId, payerPub)
        val verified = refutedList.map { it.copy(verifiedOnNetwork = true, refuted = false) }
        assertTrue(inboxText(verified).startsWith("Received"))
    }

    @Test
    fun kasIncomingFutureTimestampClampedAndStrangersEvictedFirst() {
        val payload = ChatPaymentTagPayload(txId = txId, amountSompi = 500_000_000L, address = ownAddr, kaspaSigHex = validSig)
        val out = ChatPaymentStore.recordIncomingInList(
            emptyList(), receiverPub, payerPub, payload, timestampMs = 9_999_999L,
            fromStranger = true, receivedAtMs = 5_000L
        )
        assertEquals(5_000L, out.single().timestampMs)
        assertTrue(out.single().fromStranger)

        val contact = incoming().copy(txId = "1".repeat(64), timestampMs = 1L, fromStranger = false)
        val stranger = incoming().copy(txId = "2".repeat(64), peerPubkey = "9".repeat(64), timestampMs = 5_000L, fromStranger = true)
        val pruned = ChatPaymentStore.pruneEntries(listOf(contact, stranger), maxTotal = 1)
        assertEquals(listOf(contact.txId), pruned.map { it.txId })
    }

    @Test
    fun kasContactPayment21AdmittedWhenPeerHas20VerifiedPayments() {
        val verified = (1..20).map { n ->
            incoming().copy(txId = "%064x".format(n), timestampMs = n.toLong(), verifiedOnNetwork = true)
        }
        val payment21 = incoming().copy(txId = "%064x".format(21), timestampMs = 21L, verifiedOnNetwork = false)
        val pruned = ChatPaymentStore.pruneEntries(verified + payment21)
        assertEquals(20, pruned.size)
        assertTrue(pruned.any { it.txId == payment21.txId })
        assertFalse(pruned.any { it.txId == "%064x".format(1) })
    }

    @Test
    fun kasWitnessAttestedContactPayment21And201Admitted() {
        val verified20 = (1..20).map { n ->
            incoming().copy(txId = "%064x".format(n), timestampMs = n.toLong(), verifiedOnNetwork = true)
        }
        val attested21 = incoming(verifiedByRelay = true).copy(txId = "%064x".format(21), timestampMs = 21L)
        val prunedPeer = ChatPaymentStore.pruneEntries(verified20 + attested21)
        assertEquals(20, prunedPeer.size)
        assertTrue(prunedPeer.any { it.txId == attested21.txId })
        assertFalse(prunedPeer.any { it.txId == "%064x".format(1) })

        val history200 = (1..200).map { n ->
            incoming().copy(
                txId = "%064x".format(n),
                peerPubkey = "%064x".format(n + 1000),
                timestampMs = n.toLong(),
                verifiedOnNetwork = true
            )
        }
        val attested201 = incoming(verifiedByRelay = true).copy(txId = "%064x".format(201), timestampMs = 201L)
        val prunedTotal = ChatPaymentStore.pruneEntries(history200 + attested201, maxTotal = 200)
        assertEquals(200, prunedTotal.size)
        assertTrue(prunedTotal.any { it.txId == attested201.txId })
        assertFalse(prunedTotal.any { it.txId == "%064x".format(1) })
    }
}
