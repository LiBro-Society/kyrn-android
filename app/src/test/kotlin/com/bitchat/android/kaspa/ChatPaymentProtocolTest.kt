package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.BalanceResponse
import com.bitchat.android.kaspa.core.FeeBucket
import com.bitchat.android.kaspa.core.FeeEstimateResponse
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaWalletKey
import com.bitchat.android.kaspa.core.PostTransactionResponse
import com.bitchat.android.kaspa.core.RawTransaction
import com.bitchat.android.kaspa.core.Schnorr
import com.bitchat.android.kaspa.core.TransactionAcceptanceResponse
import com.bitchat.android.kaspa.core.TransactionInput
import com.bitchat.android.kaspa.core.TransactionOutput
import com.bitchat.android.kaspa.core.TransactionResponse
import com.bitchat.android.kaspa.core.TransactionsCountResponse
import com.bitchat.android.kaspa.core.UtxoEntry
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.nostr.hexToByteArray
import com.bitchat.android.nostr.toHexString
import com.bitchat.android.shell.ChatPaymentController
import com.bitchat.android.shell.ChatPaymentEntry
import com.bitchat.android.shell.ChatPaymentStore
import com.bitchat.android.shell.ChatPaymentTimeline
import com.bitchat.android.shell.InboxLogic
import com.bitchat.android.shell.chatPaymentInboxInputs
import com.bitchat.android.ui.screens.chat.ChatItem
import com.bitchat.android.ui.screens.chat.PaymentState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ChatPaymentProtocolTest {

    private val receiverWallet = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!
    private val payerWallet = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!
    private val attackerWallet = KaspaWalletKey.fromWalletSeedHex("33".repeat(32))!!
    private val ownAddr = receiverWallet.address
    private val payerAddr = payerWallet.address
    private val txId = "ab".repeat(32)
    private val otherTxId = "cd".repeat(32)
    private val receiverPub = "aa".repeat(32)
    private val payerPub = "cc".repeat(32)
    private val attackerPub = "dd".repeat(32)

    private class FakeApi(private val txs: Map<String, TransactionResponse>) : KaspaApi {
        var getTransactionCalls = 0
        override suspend fun getBalance(address: String) = BalanceResponse(address, 0L)
        override suspend fun getUtxos(address: String) = emptyList<UtxoEntry>()
        override suspend fun getFeeEstimate() = FeeEstimateResponse(FeeBucket(100.0, 1.0), emptyList(), emptyList())
        override suspend fun getVirtualDaaScore(): Long? = null
        override suspend fun getTransaction(txId: String): TransactionResponse? {
            getTransactionCalls++
            return txs[txId.lowercase()]
        }
        override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
        override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
        override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(0)
        override suspend fun postTransaction(transaction: RawTransaction) = PostTransactionResponse("")
    }

    @Before
    fun resetController() {
        ChatPaymentController.resetRuntimeStateForTests()
    }

    private fun sampleAcceptedTx(txHash: String = txId, amount: Long = 500_000_000L): TransactionResponse {
        val spkOwn = KaspaAddress.getScriptPublicKey(ownAddr)
        return TransactionResponse(
            transactionId = txHash,
            inputsOrNull = listOf(
                TransactionInput(
                    previousOutpointHash = "01".repeat(32),
                    previousOutpointIndex = 0,
                    previousOutpointAddress = payerAddr,
                    previousOutpointAmount = 1_000_000_000L
                )
            ),
            outputs = listOf(TransactionOutput(amount, spkOwn, ownAddr, 0)),
            blockTime = 1_700_000_000_000L,
            payload = null,
            isAccepted = true
        )
    }

    @Test
    fun buildsAndParsesNip17PaymentTagsWithKaspaSigAndRejectsMalformedPayloads() {
        val sig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val tags = listOf(listOf("p", receiverPub)) + ChatPaymentProtocol.buildExtraTags(txId, 500_000_000L, ownAddr, sig)
        val parsed = ChatPaymentProtocol.parseRumorTags(tags)
        assertNotNull(parsed)
        assertEquals(txId, parsed!!.txId)
        assertEquals(500_000_000L, parsed.amountSompi)
        assertEquals(ownAddr, parsed.address)
        assertEquals(sig, parsed.kaspaSigHex)
        assertEquals("Sent 5 \$KAS", ChatPaymentProtocol.readableContent(500_000_000L))

        val unsigned = ChatPaymentProtocol.parseRumorTags(ChatPaymentProtocol.buildExtraTags(txId, 100L, ownAddr))
        assertNotNull(unsigned)
        assertNull(unsigned!!.kaspaSigHex)
        val badSig = ChatPaymentProtocol.parseRumorTags(ChatPaymentProtocol.buildExtraTags(txId, 100L, ownAddr, "not-hex"))
        assertNotNull(badSig)
        assertNull(badSig!!.kaspaSigHex)

        assertNull(ChatPaymentProtocol.parseRumorTags(listOf(listOf("p", receiverPub))))
        assertNull(ChatPaymentProtocol.parseRumorTags(ChatPaymentProtocol.buildExtraTags("short", 100L, ownAddr)))
        assertNull(ChatPaymentProtocol.parseRumorTags(ChatPaymentProtocol.buildExtraTags(txId, 0L, ownAddr)))
        assertNull(ChatPaymentProtocol.parseRumorTags(ChatPaymentProtocol.buildExtraTags(txId, -5L, ownAddr)))
        assertNull(ChatPaymentProtocol.parseRumorTags(ChatPaymentProtocol.buildExtraTags(txId, 100L, "not-an-addr")))
    }

    @Test
    fun eligibilityRejectsGeohashWrongKindWrongAccountAndMissingPTag() {
        val pTags = listOf(listOf("p", receiverPub))
        assertTrue(
            ChatPaymentProtocol.isEligibleAccountPaymentRumor(
                geohash = "",
                rumorKind = NostrKind.DIRECT_MESSAGE,
                rumorTags = pTags,
                identityPubkeyHex = receiverPub,
                activeAccountPubkeyHex = receiverPub
            )
        )
        // geohash DM rejected
        assertFalse(
            ChatPaymentProtocol.isEligibleAccountPaymentRumor(
                geohash = "u4pru",
                rumorKind = NostrKind.DIRECT_MESSAGE,
                rumorTags = pTags,
                identityPubkeyHex = receiverPub,
                activeAccountPubkeyHex = receiverPub
            )
        )
        // identity != active account rejected
        assertFalse(
            ChatPaymentProtocol.isEligibleAccountPaymentRumor(
                geohash = "",
                rumorKind = NostrKind.DIRECT_MESSAGE,
                rumorTags = pTags,
                identityPubkeyHex = receiverPub,
                activeAccountPubkeyHex = attackerPub
            )
        )
        // non-kind-14 rumor rejected
        assertFalse(
            ChatPaymentProtocol.isEligibleAccountPaymentRumor(
                geohash = "",
                rumorKind = NostrKind.TEXT_NOTE,
                rumorTags = pTags,
                identityPubkeyHex = receiverPub,
                activeAccountPubkeyHex = receiverPub
            )
        )
        // missing matching p tag rejected
        assertFalse(
            ChatPaymentProtocol.isEligibleAccountPaymentRumor(
                geohash = "",
                rumorKind = NostrKind.DIRECT_MESSAGE,
                rumorTags = listOf(listOf("p", attackerPub)),
                identityPubkeyHex = receiverPub,
                activeAccountPubkeyHex = receiverPub
            )
        )
    }

    @Test
    fun receiverVerificationRequiresValidKaspaSigOwnAddressMatchingTxIdAcceptedAndSufficientOutput() = runBlocking {
        val validTx = sampleAcceptedTx()
        val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val validPayload = ChatPaymentTagPayload(txId = txId, amountSompi = 500_000_000L, address = ownAddr, kaspaSigHex = validSig)

        assertEquals(
            500_000_000L,
            ChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                validPayload, payerPub, receiverPub, ownAddr, FakeApi(mapOf(txId to validTx))
            )
        )

        val unsignedApi = FakeApi(mapOf(txId to validTx))
        assertNull(
            ChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                validPayload.copy(kaspaSigHex = null), payerPub, receiverPub, ownAddr, unsignedApi
            )
        )
        assertEquals(0, unsignedApi.getTransactionCalls)

        val attackerSig = ChatPaymentProtocol.signPayerProof(attackerPub, receiverPub, txId, attackerWallet.privateKey)
        assertNull(
            ChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                validPayload.copy(kaspaSigHex = attackerSig), attackerPub, receiverPub, ownAddr, FakeApi(mapOf(txId to validTx))
            )
        )

        assertNull(
            ChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                validPayload, attackerPub, receiverPub, ownAddr, FakeApi(mapOf(txId to validTx))
            )
        )

        val wrongRecipientSig = ChatPaymentProtocol.signPayerProof(payerPub, attackerPub, txId, payerWallet.privateKey)
        assertNull(
            ChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                validPayload.copy(kaspaSigHex = wrongRecipientSig), payerPub, receiverPub, ownAddr, FakeApi(mapOf(txId to validTx))
            )
        )

        val wrongTxSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, otherTxId, payerWallet.privateKey)
        assertNull(
            ChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                validPayload.copy(kaspaSigHex = wrongTxSig), payerPub, receiverPub, ownAddr, FakeApi(mapOf(txId to validTx))
            )
        )

        val wrongAddrApi = FakeApi(mapOf(txId to validTx))
        assertNull(ChatPaymentProtocol.verifyIncomingAgainstOwnAddress(validPayload, payerPub, receiverPub, payerAddr, wrongAddrApi))
        assertNull(ChatPaymentProtocol.verifyIncomingAgainstOwnAddress(validPayload, payerPub, receiverPub, null, wrongAddrApi))
        assertEquals(0, wrongAddrApi.getTransactionCalls)

        assertNull(
            ChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                validPayload, payerPub, receiverPub, ownAddr, FakeApi(mapOf(txId to validTx.copy(isAccepted = false)))
            )
        )

        assertNull(
            ChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                validPayload, payerPub, receiverPub, ownAddr, FakeApi(mapOf(txId to validTx.copy(transactionId = "99".repeat(32))))
            )
        )

        assertNull(
            ChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                validPayload, payerPub, receiverPub, ownAddr, FakeApi(mapOf(txId to sampleAcceptedTx(amount = 499_999_999L)))
            )
        )
    }

    @Test
    fun tipReceiptAndChatPaymentPayerProofDomainsCannotBeSwapped() {
        val validTx = sampleAcceptedTx()
        // Tip receipt sig must NOT pass chat payment verification
        val tipSig = KaspaTipReceiptVerifier.signPayerProof(payerPub, txId, payerWallet.privateKey)
        assertTrue(KaspaTipReceiptVerifier.verifyPayerSignature(validTx, payerPub, txId, tipSig))
        assertFalse(ChatPaymentProtocol.verifyPayerSignature(validTx, payerPub, receiverPub, txId, tipSig))

        // Chat payment sig must NOT pass tip receipt verification
        val chatSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        assertTrue(ChatPaymentProtocol.verifyPayerSignature(validTx, payerPub, receiverPub, txId, chatSig))
        assertFalse(KaspaTipReceiptVerifier.verifyPayerSignature(validTx, payerPub, txId, chatSig))
    }

    @Test
    fun twoDmAmountSpoofingCannotStampInflatedAmountAsVerified() = runBlocking {
        // Regression: Payer sends 1-sompi tx, then sends DM #1 claiming 10,000 KAS and DM #2 claiming 1 sompi.
        val oneSompiTx = sampleAcceptedTx(amount = 1L)
        val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val inflatedDm1 = ChatPaymentTagPayload(txId, 1_000_000_000_000L, ownAddr, kaspaSigHex = validSig)
        val tinyDm2 = ChatPaymentTagPayload(txId, 1L, ownAddr, kaspaSigHex = validSig)

        var list = ChatPaymentStore.recordIncomingInList(emptyList(), receiverPub, payerPub, inflatedDm1, 1_000L)
        assertEquals(1_000_000_000_000L, list.single().amountSompi)
        assertFalse(list.single().verifiedOnNetwork)

        // DM #2 arrives and verifies for 1 sompi
        list = ChatPaymentStore.recordIncomingInList(list, receiverPub, payerPub, tinyDm2, 2_000L)
        val verifiedSompi = ChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
            tinyDm2, payerPub, receiverPub, ownAddr, FakeApi(mapOf(txId to oneSompiTx))
        )
        assertEquals(1L, verifiedSompi)

        list = ChatPaymentStore.markIncomingVerifiedInList(
            list = list,
            ownerPubkey = receiverPub,
            txId = txId,
            verifiedPeerPubkey = payerPub,
            verifiedAmountSompi = verifiedSompi!!,
            verifiedAddress = tinyDm2.address,
            verifiedKaspaSigHex = validSig
        )
        assertTrue(list.single().verifiedOnNetwork)
        assertEquals(1L, list.single().amountSompi)
    }

    @Test
    fun frontRunningClaimDoesNotBlockRealPayerAndVerifiedPayerSupersedesAttacker() {
        val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val attackerPayload = ChatPaymentTagPayload(txId, 500_000_000L, ownAddr, kaspaSigHex = null)
        val payerPayload = ChatPaymentTagPayload(txId, 500_000_000L, ownAddr, kaspaSigHex = validSig)

        var list = emptyList<ChatPaymentEntry>()
        list = ChatPaymentStore.recordIncomingInList(list, receiverPub, attackerPub, attackerPayload, 1_000L)
        list = ChatPaymentStore.recordIncomingInList(list, receiverPub, payerPub, payerPayload, 2_000L)
        assertEquals(2, list.size)

        list = ChatPaymentStore.markIncomingVerifiedInList(list, receiverPub, txId, payerPub, 500_000_000L, ownAddr, validSig)
        assertEquals(1, list.size)
        assertEquals(payerPub, list.single().peerPubkey)
        assertTrue(list.single().verifiedOnNetwork)

        val lateAttacker = ChatPaymentStore.recordIncomingInList(list, receiverPub, attackerPub, attackerPayload, 3_000L)
        assertEquals(1, lateAttacker.size)
        assertEquals(payerPub, lateAttacker.single().peerPubkey)
    }

    @Test
    fun storeEvictionNeverDropsUnsentOutgoingAndCapsIncomingPerPeer() {
        val unsentOut = PaymentRecord(
            id = "00".repeat(32),
            txId = "00".repeat(32),
            fromAddress = ownAddr,
            toAddress = payerAddr,
            amountSompi = 500_000_000L,
            feeSompi = 203_600L,
            status = PaymentStatus.SIGNED_OFFLINE,
            createdAtMs = 1L,
            updatedAtMs = 1L
        )
        var list = ChatPaymentStore.recordOutgoingInList(emptyList(), receiverPub, payerPub, unsentOut)

        for (peerIdx in 0 until 15) {
            val spamPeer = "%064x".format(peerIdx + 100)
            for (n in 0 until 25) {
                val spamTx = "%064x".format(peerIdx * 1000 + n + 1)
                list = ChatPaymentStore.recordIncomingInList(
                    list = list,
                    ownerPubkey = receiverPub,
                    senderPubkey = spamPeer,
                    payload = ChatPaymentTagPayload(spamTx, 100_000_000L, ownAddr, kaspaSigHex = null),
                    timestampMs = 10_000L + (peerIdx * 1000 + n)
                )
            }
        }

        assertTrue(list.any { it.outgoing && !it.dmSent && it.txId == unsentOut.txId })
        assertTrue(list.size <= ChatPaymentStore.MAX_ENTRIES)
        val maxPerPeer = list.filter { !it.outgoing }.groupBy { it.peerPubkey }.values.maxOfOrNull { it.size } ?: 0
        assertTrue(maxPerPeer <= ChatPaymentStore.MAX_INCOMING_PER_PEER)
    }

    @Test
    fun verifyIncomingNowEnforcesLocalValidationBeforeRateLimiterAndFailedRecheckTtl() = runBlocking {
        var clock = 100_000L
        val limiter = TipVerificationRateLimiter(maxChecksPerMinute = 2)
        val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val payload = ChatPaymentTagPayload(txId, 500_000_000L, ownAddr, kaspaSigHex = validSig)
        val api = FakeApi(emptyMap())

        // 5 mismatched-address payloads consume 0 rate-limiter tokens and make 0 REST calls
        repeat(5) {
            assertNull(
                ChatPaymentController.verifyIncomingNow(
                    receiverPub, payerPub, payerAddr, payload, api, limiter
                ) { clock }
            )
        }
        assertEquals(0, api.getTransactionCalls)

        // First real attempt hits REST and records failure timestamp
        assertNull(ChatPaymentController.verifyIncomingNow(receiverPub, payerPub, ownAddr, payload, api, limiter) { clock })
        assertEquals(1, api.getTransactionCalls)

        // Within 30s TTL -> skipped with 0 REST calls
        clock += 5_000L
        assertNull(ChatPaymentController.verifyIncomingNow(receiverPub, payerPub, ownAddr, payload, api, limiter) { clock })
        assertEquals(1, api.getTransactionCalls)

        // Past 30s TTL -> allowed (uses 2nd token of rate limiter)
        clock += KaspaTipReceiptVerifier.FAILED_RECHECK_TTL_MS
        assertNull(ChatPaymentController.verifyIncomingNow(receiverPub, payerPub, ownAddr, payload, api, limiter) { clock })
        assertEquals(2, api.getTransactionCalls)

        // Different txId at same timestamp -> blocked by rate limiter (max 2/min) with 0 REST calls
        val otherSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, otherTxId, payerWallet.privateKey)
        val otherPayload = ChatPaymentTagPayload(otherTxId, 500_000_000L, ownAddr, kaspaSigHex = otherSig)
        assertNull(ChatPaymentController.verifyIncomingNow(receiverPub, payerPub, ownAddr, otherPayload, api, limiter) { clock })
        assertEquals(2, api.getTransactionCalls)
    }

    @Test
    fun tryClaimDmSendDeduplicatesConcurrentSends() {
        assertTrue(ChatPaymentController.tryClaimDmSend(txId))
        assertFalse(ChatPaymentController.tryClaimDmSend(txId.uppercase()))
        ChatPaymentController.releaseDmSendClaim(txId)
        assertTrue(ChatPaymentController.tryClaimDmSend(txId))
        ChatPaymentController.releaseDmSendClaim(txId)
    }

    @Test
    fun matchesOwnerFailsClosedAndIncomingDetailReflectsVerificationFlag() {
        val entry = ChatPaymentEntry(
            txId = txId,
            peerPubkey = payerPub,
            outgoing = false,
            amountSompi = 100_000_000L,
            address = ownAddr,
            timestampMs = 4_000L,
            verifiedOnNetwork = false,
            ownerPubkey = receiverPub
        )
        // fail closed on null/blank owner or blank stored owner
        assertFalse(entry.matchesOwner(null))
        assertFalse(entry.matchesOwner(""))
        assertFalse(entry.copy(ownerPubkey = "").matchesOwner(receiverPub))
        assertTrue(entry.matchesOwner(receiverPub))

        // unverified incoming detail must carry verifiedOnNetwork = false
        val unverifiedDetail = ChatPaymentTimeline.incomingDetail(entry, "Jon")
        assertFalse(unverifiedDetail.verifiedOnNetwork)
        assertEquals(PaymentState.SENT, unverifiedDetail.state)
        val verifiedDetail = ChatPaymentTimeline.incomingDetail(entry.copy(verifiedOnNetwork = true), "Jon")
        assertTrue(verifiedDetail.verifiedOnNetwork)
        assertEquals(PaymentState.CONFIRMED, verifiedDetail.state)
    }

    @Test
    fun timelineMergesChronologicallyAndScopesByOwnerPubkey() {
        val outTx = "11".repeat(32)
        val inTx = "22".repeat(32)
        val otherOwnerTx = "44".repeat(32)
        val liveOut = PaymentRecord(
            id = outTx,
            txId = outTx,
            fromAddress = ownAddr,
            toAddress = payerAddr,
            amountSompi = 500_000_000L,
            feeSompi = 203_600L,
            status = PaymentStatus.SIGNED_OFFLINE,
            handedOffAtMs = 2_500L,
            createdAtMs = 2_000L,
            updatedAtMs = 2_500L
        )
        val entries = listOf(
            ChatPaymentEntry(outTx, payerPub, outgoing = true, amountSompi = 500_000_000L, address = payerAddr, timestampMs = 2_000L, ownerPubkey = receiverPub),
            ChatPaymentEntry(inTx, payerPub, outgoing = false, amountSompi = 100_000_000L, address = ownAddr, timestampMs = 4_000L, verifiedOnNetwork = true, ownerPubkey = receiverPub),
            ChatPaymentEntry(otherOwnerTx, payerPub, outgoing = false, amountSompi = 900_000_000L, address = ownAddr, timestampMs = 5_000L, verifiedOnNetwork = true, ownerPubkey = attackerPub)
        )
        val bubbles = listOf(
            ChatPaymentTimeline.TimedItem(1_000L, ChatItem.Bubble("m1", mine = true, text = "sending now")),
            ChatPaymentTimeline.TimedItem(3_000L, ChatItem.Bubble("m2", mine = false, text = "thanks!"))
        )

        // Blank owner fails closed: returns only bubbles
        assertEquals(2, ChatPaymentTimeline.merge(bubbles, entries, payerPub, mapOf(outTx to liveOut), "Jon", ownerPubkey = "").size)

        val merged = ChatPaymentTimeline.merge(
            bubbles = bubbles,
            entries = entries,
            peerPubkey = payerPub,
            livePaymentsByTxId = mapOf(outTx to liveOut),
            peerFirstName = "Jon",
            ownerPubkey = receiverPub
        )
        assertEquals(4, merged.size)
        assertEquals("m1", merged[0].id)
        val outCard = merged[1] as ChatItem.Payment
        assertTrue(outCard.mine)
        assertEquals("5", outCard.amount)
        assertEquals(PaymentState.HANDED_NEARBY, outCard.state)
        assertFalse(outCard.checkedOnNetwork)

        assertEquals("m2", merged[2].id)
        val inCard = merged[3] as ChatItem.Payment
        assertFalse(inCard.mine)
        assertEquals("1", inCard.amount)
        assertEquals(PaymentState.CONFIRMED, inCard.state)
        assertTrue(inCard.checkedOnNetwork)
    }

    @Test
    fun paymentOnlyConversationsSurfaceInInboxAndRequestsWithoutDuplicatingTextBubbles() {
        val strangerEntry = ChatPaymentEntry(
            txId = txId,
            peerPubkey = attackerPub,
            outgoing = false,
            amountSompi = 500_000_000L,
            address = ownAddr,
            timestampMs = 5_000L,
            verifiedOnNetwork = false,
            ownerPubkey = receiverPub
        )
        val outTx = "77".repeat(32)
        val outRec = PaymentRecord(
            id = outTx,
            txId = outTx,
            fromAddress = ownAddr,
            toAddress = payerAddr,
            amountSompi = 200_000_000L,
            feeSompi = 203_600L,
            status = PaymentStatus.SENT,
            createdAtMs = 6_000L,
            updatedAtMs = 6_000L
        )
        val outEntry = ChatPaymentEntry(
            txId = outTx,
            peerPubkey = payerPub,
            outgoing = true,
            amountSompi = 200_000_000L,
            address = payerAddr,
            timestampMs = 6_000L,
            ownerPubkey = receiverPub
        )

        val verifiedPeer = "44".repeat(32)
        val verifiedInTx = "88".repeat(32)
        val verifiedInEntry = ChatPaymentEntry(
            txId = verifiedInTx,
            peerPubkey = verifiedPeer,
            outgoing = false,
            amountSompi = 500_000_000L,
            address = ownAddr,
            timestampMs = 7_000L,
            verifiedOnNetwork = true,
            ownerPubkey = receiverPub
        )

        val inputs = chatPaymentInboxInputs(
            ownerPubkey = receiverPub,
            entries = listOf(strangerEntry, outEntry, verifiedInEntry),
            livePaymentsByTxId = mapOf(outTx to outRec)
        )
        val merged = InboxLogic.merge(inputs)
        val (inbox, requests) = InboxLogic.split(merged, follows = setOf(verifiedPeer), accepted = emptySet())

        // Outgoing & followed verified incoming -> inbox; unfollowed incoming -> requests
        assertEquals(2, inbox.size)
        val verifiedConv = inbox.first { it.accountPubkey == verifiedPeer }
        assertEquals("Received 5 \$KAS", verifiedConv.messages.single().text)
        val outConv = inbox.first { it.accountPubkey == payerPub }
        assertEquals("You sent 2 \$KAS", outConv.messages.single().text)
        assertTrue(outConv.messages.single().isPaymentSummary)

        assertEquals(1, requests.size)
        assertEquals(attackerPub, requests.single().accountPubkey)
        // Unverified request preview hides claimed amount and clearly states not yet checked
        assertEquals("Payment · not yet checked", requests.single().messages.single().text)
    }

    @Test
    fun removeIncomingForPeerDropsIncomingRequestsWithoutDeletingOutgoingNotices() {
        val inFromPeer = ChatPaymentEntry(
            txId = txId,
            peerPubkey = payerPub,
            outgoing = false,
            amountSompi = 100_000_000L,
            address = ownAddr,
            timestampMs = 1_000L,
            ownerPubkey = receiverPub
        )
        val unsentOutToPeer = ChatPaymentEntry(
            txId = otherTxId,
            peerPubkey = payerPub,
            outgoing = true,
            amountSompi = 200_000_000L,
            address = payerAddr,
            timestampMs = 2_000L,
            dmSent = false,
            ownerPubkey = receiverPub
        )
        val inFromOtherPeer = ChatPaymentEntry(
            txId = "99".repeat(32),
            peerPubkey = attackerPub,
            outgoing = false,
            amountSompi = 300_000_000L,
            address = ownAddr,
            timestampMs = 3_000L,
            ownerPubkey = receiverPub
        )

        val remaining = ChatPaymentStore.removeIncomingForPeerInList(
            listOf(inFromPeer, unsentOutToPeer, inFromOtherPeer),
            ownerPubkey = receiverPub,
            peerPubkey = payerPub
        )
        // Incoming from deleted request peer is removed, while unsent outgoing & other peers remain
        assertEquals(2, remaining.size)
        assertTrue(remaining.any { it.txId == otherTxId && it.outgoing && !it.dmSent })
        assertTrue(remaining.any { it.peerPubkey == attackerPub })
    }

    @Test
    fun clearOtherOwnersPreservesRestoredAccountAndPurgesOtherAccounts() {
        val ownUnsent = ChatPaymentEntry(
            txId = txId,
            peerPubkey = payerPub,
            outgoing = true,
            amountSompi = 100_000_000L,
            address = payerAddr,
            timestampMs = 1_000L,
            dmSent = false,
            ownerPubkey = receiverPub
        )
        val otherAccountEntry = ChatPaymentEntry(
            txId = otherTxId,
            peerPubkey = payerPub,
            outgoing = false,
            amountSompi = 200_000_000L,
            address = ownAddr,
            timestampMs = 2_000L,
            verifiedOnNetwork = true,
            ownerPubkey = attackerPub
        )
        val list = listOf(ownUnsent, otherAccountEntry)

        // Same-account restore keeps own pending notices and purges other accounts
        val kept = ChatPaymentStore.clearOtherOwnersInList(list, receiverPub)
        assertEquals(1, kept.size)
        assertEquals(txId, kept.single().txId)

        // Restoring a third account purges all previous accounts' entries
        assertTrue(ChatPaymentStore.clearOtherOwnersInList(list, "55".repeat(32)).isEmpty())
        // Blank owner fails closed
        assertTrue(ChatPaymentStore.clearOtherOwnersInList(list, "").isEmpty())
    }

    @Test
    fun targetsDifferentWalletDetectsAddressMismatchLocally() {
        assertFalse(ChatPaymentProtocol.targetsDifferentWallet(ownAddr, ownAddr))
        assertFalse(ChatPaymentProtocol.targetsDifferentWallet(ownAddr.uppercase(), ownAddr))
        assertTrue(ChatPaymentProtocol.targetsDifferentWallet(payerAddr, ownAddr))
        assertFalse(ChatPaymentProtocol.targetsDifferentWallet(null, ownAddr))
        assertFalse(ChatPaymentProtocol.targetsDifferentWallet(payerAddr, null))
        assertFalse(ChatPaymentProtocol.targetsDifferentWallet("not-an-addr", ownAddr))
    }

    @Test
    fun timelineDetailAndInboxFlagIncomingPaymentToDifferentWalletWithoutMarkingVerified() {
        val otherWalletAddr = attackerWallet.address
        val otherEntry = ChatPaymentEntry(
            txId = txId,
            peerPubkey = payerPub,
            outgoing = false,
            amountSompi = 100_000_000L,
            address = otherWalletAddr,
            timestampMs = 4_000L,
            verifiedOnNetwork = false,
            ownerPubkey = receiverPub
        )
        val ownUnverifiedEntry = ChatPaymentEntry(
            txId = otherTxId,
            peerPubkey = payerPub,
            outgoing = false,
            amountSompi = 200_000_000L,
            address = ownAddr,
            timestampMs = 5_000L,
            verifiedOnNetwork = false,
            ownerPubkey = receiverPub
        )

        val merged = ChatPaymentTimeline.merge(
            bubbles = emptyList(),
            entries = listOf(otherEntry, ownUnverifiedEntry),
            peerPubkey = payerPub,
            livePaymentsByTxId = emptyMap(),
            peerFirstName = "Jon",
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr
        )
        assertEquals(2, merged.size)
        val otherCard = merged[0] as ChatItem.Payment
        assertFalse(otherCard.checkedOnNetwork)
        assertTrue(otherCard.sentToOtherWallet)
        assertEquals(PaymentState.SENT, otherCard.state)

        val ownCard = merged[1] as ChatItem.Payment
        assertFalse(ownCard.checkedOnNetwork)
        assertFalse(ownCard.sentToOtherWallet)

        val otherDetail = ChatPaymentTimeline.incomingDetail(otherEntry, "Jon", ownWalletAddress = ownAddr)
        assertFalse(otherDetail.verifiedOnNetwork)
        assertEquals(PaymentState.SENT, otherDetail.state)
        assertTrue(otherDetail.statusNote!!.contains(KaspaAddress.shortDisplay(otherWalletAddr)))

        val ownDetail = ChatPaymentTimeline.incomingDetail(ownUnverifiedEntry, "Jon", ownWalletAddress = ownAddr)
        assertFalse(ownDetail.verifiedOnNetwork)
        assertNull(ownDetail.statusNote)

        val inboxInputs = chatPaymentInboxInputs(
            ownerPubkey = receiverPub,
            entries = listOf(otherEntry),
            livePaymentsByTxId = emptyMap(),
            ownWalletAddress = ownAddr
        )
        assertEquals("Payment · sent to another wallet", inboxInputs.single().messages.single().text)
    }

    @Test
    fun offlinePendingAndTipNoticeTagsRoundTripAndUpgradeCleanly() {
        val sig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val pendingTags = ChatPaymentProtocol.buildExtraTags(
            txId = txId,
            amountSompi = 250_000_000L,
            address = ownAddr,
            kaspaSigHex = sig,
            pendingOffline = true,
            isTipNotice = false
        )
        val parsedPending = ChatPaymentProtocol.parseRumorTags(pendingTags)!!
        assertTrue(parsedPending.pendingOffline)
        assertFalse(parsedPending.isTipNotice)

        val tipTags = ChatPaymentProtocol.buildExtraTags(
            txId = otherTxId,
            amountSompi = 100_000_000L,
            address = ownAddr,
            kaspaSigHex = sig,
            pendingOffline = true,
            isTipNotice = true
        )
        val parsedTip = ChatPaymentProtocol.parseRumorTags(tipTags)!!
        assertTrue(parsedTip.pendingOffline)
        assertTrue(parsedTip.isTipNotice)

        // Incoming offline-pending card renders SIGNED_WAITING and upgrades when accepted DM arrives.
        var list = ChatPaymentStore.recordIncomingInList(emptyList(), receiverPub, payerPub, parsedPending, 1_000L)
        assertEquals(1, list.size)
        assertTrue(list.single().pendingOffline)
        val mergedPending = ChatPaymentTimeline.merge(
            bubbles = emptyList(),
            entries = list,
            peerPubkey = payerPub,
            livePaymentsByTxId = emptyMap(),
            peerFirstName = "Jon",
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr
        )
        val pendingCard = mergedPending.single() as ChatItem.Payment
        assertFalse(pendingCard.checkedOnNetwork)
        assertEquals(PaymentState.SIGNED_WAITING, pendingCard.state)

        // Incoming detail sheet reflects pendingOffline state and note, while other-wallet note wins on mismatch.
        val pendingDetail = ChatPaymentTimeline.incomingDetail(
            entry = list.single(),
            senderName = "Jon",
            ownWalletAddress = ownAddr,
            offlinePendingNote = "Final once confirmed on Kaspa."
        )
        assertFalse(pendingDetail.verifiedOnNetwork)
        assertEquals(PaymentState.SIGNED_WAITING, pendingDetail.state)
        assertEquals("Final once confirmed on Kaspa.", pendingDetail.statusNote)

        val mismatchPendingDetail = ChatPaymentTimeline.incomingDetail(
            entry = list.single(),
            senderName = "Jon",
            ownWalletAddress = payerAddr,
            otherWalletNote = { "Other wallet: $it" },
            offlinePendingNote = "Final once confirmed on Kaspa."
        )
        assertFalse(mismatchPendingDetail.verifiedOnNetwork)
        assertEquals(PaymentState.SENT, mismatchPendingDetail.state)
        assertTrue(mismatchPendingDetail.statusNote!!.startsWith("Other wallet:"))

        val acceptedPayload = parsedPending.copy(pendingOffline = false)
        val (upgradedList, addedOnUpgrade) = ChatPaymentStore.recordIncomingWithResult(
            list, receiverPub, payerPub, acceptedPayload, 2_000L
        )
        assertFalse(addedOnUpgrade)
        list = upgradedList
        assertEquals(1, list.size)
        assertFalse(list.single().pendingOffline)
        assertFalse(list.single().verifiedOnNetwork)
    }

    @Test
    fun offlinePendingIncomingDetailUsesPassedOrDefaultFinalityNoteAndKeepsCardStatusResource() {
        val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val pendingEntry = ChatPaymentEntry(
            txId = txId,
            peerPubkey = payerPub,
            outgoing = false,
            amountSompi = 250_000_000L,
            address = ownAddr,
            timestampMs = 1_000L,
            verifiedOnNetwork = false,
            kaspaSigHex = validSig,
            ownerPubkey = receiverPub,
            pendingOffline = true
        )

        // Default detail note explains finality without duplicating the card status.
        val defaultDetail = ChatPaymentTimeline.incomingDetail(
            entry = pendingEntry,
            senderName = "Jon",
            ownWalletAddress = ownAddr
        )
        assertFalse(defaultDetail.verifiedOnNetwork)
        assertEquals(PaymentState.SIGNED_WAITING, defaultDetail.state)
        assertEquals("Final once confirmed on Kaspa.", defaultDetail.statusNote)

        // Explicit note passed by the host is carried verbatim on the detail state.
        val passedNote = "Final once confirmed on Kaspa. (custom)"
        val explicitDetail = ChatPaymentTimeline.incomingDetail(
            entry = pendingEntry,
            senderName = "Jon",
            ownWalletAddress = ownAddr,
            offlinePendingNote = passedNote
        )
        assertFalse(explicitDetail.verifiedOnNetwork)
        assertEquals(PaymentState.SIGNED_WAITING, explicitDetail.state)
        assertEquals(passedNote, explicitDetail.statusNote)

        // Once verified on Kaspa, status switches to CONFIRMED and the pending note clears.
        val verifiedDetail = ChatPaymentTimeline.incomingDetail(
            entry = pendingEntry.copy(verifiedOnNetwork = true, pendingOffline = false),
            senderName = "Jon",
            ownWalletAddress = ownAddr,
            offlinePendingNote = passedNote
        )
        assertTrue(verifiedDetail.verifiedOnNetwork)
        assertEquals(PaymentState.CONFIRMED, verifiedDetail.state)
        assertNull(verifiedDetail.statusNote)

        // English string resources keep card status ("Received offline") separate from detail note.
        val stringsFile = listOf(
            File("src/main/res/values/strings_p5.xml"),
            File("app/src/main/res/values/strings_p5.xml")
        ).firstOrNull { it.isFile }
        assertNotNull("Expected strings_p5.xml resource file in app module", stringsFile)
        val doc = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().parse(stringsFile!!)
        val nodes = doc.getElementsByTagName("string")
        val strings = HashMap<String, String>()
        for (i in 0 until nodes.length) {
            val elem = nodes.item(i) as? Element ?: continue
            strings[elem.getAttribute("name")] = elem.textContent
        }
        assertEquals("Received offline", strings["p5_chat_pay_offline_pending_status"])
        assertEquals("Final once confirmed on Kaspa.", strings["p5_chat_pay_offline_pending_note"])
    }

    @Test
    fun incomingCardAndDetailShowReceivedOfflineWhenReceiverIsOfflineAndNotConfirmedWhenOnline() {
        val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val onlineSenderEntry = ChatPaymentEntry(
            txId = txId,
            peerPubkey = payerPub,
            outgoing = false,
            amountSompi = 300_000_000L,
            address = ownAddr,
            timestampMs = 1_000L,
            verifiedOnNetwork = false,
            kaspaSigHex = validSig,
            ownerPubkey = receiverPub,
            pendingOffline = false
        )
        val offlineSenderEntry = onlineSenderEntry.copy(pendingOffline = true)

        // Online sender, offline receiver -> Received offline (SIGNED_WAITING) + finality note.
        val receiverOfflineCard = ChatPaymentTimeline.merge(
            bubbles = emptyList(),
            entries = listOf(onlineSenderEntry),
            peerPubkey = payerPub,
            livePaymentsByTxId = emptyMap(),
            peerFirstName = "Jon",
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr,
            online = false
        ).single() as ChatItem.Payment
        assertFalse(receiverOfflineCard.checkedOnNetwork)
        assertFalse(receiverOfflineCard.sentToOtherWallet)
        assertEquals(PaymentState.SIGNED_WAITING, receiverOfflineCard.state)

        val receiverOfflineDetail = ChatPaymentTimeline.incomingDetail(
            entry = onlineSenderEntry,
            senderName = "Jon",
            ownWalletAddress = ownAddr,
            offlinePendingNote = "Final once confirmed on Kaspa.",
            online = false
        )
        assertFalse(receiverOfflineDetail.verifiedOnNetwork)
        assertEquals(PaymentState.SIGNED_WAITING, receiverOfflineDetail.state)
        assertEquals("Final once confirmed on Kaspa.", receiverOfflineDetail.statusNote)

        // Online sender, online receiver, not yet verified -> Not confirmed (SENT) + no offline note.
        val receiverOnlineCard = ChatPaymentTimeline.merge(
            bubbles = emptyList(),
            entries = listOf(onlineSenderEntry),
            peerPubkey = payerPub,
            livePaymentsByTxId = emptyMap(),
            peerFirstName = "Jon",
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr,
            online = true
        ).single() as ChatItem.Payment
        assertFalse(receiverOnlineCard.checkedOnNetwork)
        assertEquals(PaymentState.SENT, receiverOnlineCard.state)

        val receiverOnlineDetail = ChatPaymentTimeline.incomingDetail(
            entry = onlineSenderEntry,
            senderName = "Jon",
            ownWalletAddress = ownAddr,
            offlinePendingNote = "Final once confirmed on Kaspa.",
            online = true
        )
        assertFalse(receiverOnlineDetail.verifiedOnNetwork)
        assertEquals(PaymentState.SENT, receiverOnlineDetail.state)
        assertNull(receiverOnlineDetail.statusNote)

        // Offline sender -> Received offline + finality note whether receiver is online or offline.
        for (receiverOnline in listOf(true, false)) {
            val card = ChatPaymentTimeline.merge(
                bubbles = emptyList(),
                entries = listOf(offlineSenderEntry),
                peerPubkey = payerPub,
                livePaymentsByTxId = emptyMap(),
                peerFirstName = "Jon",
                ownerPubkey = receiverPub,
                ownWalletAddress = ownAddr,
                online = receiverOnline
            ).single() as ChatItem.Payment
            assertFalse(card.checkedOnNetwork)
            assertEquals(PaymentState.SIGNED_WAITING, card.state)

            val detail = ChatPaymentTimeline.incomingDetail(
                entry = offlineSenderEntry,
                senderName = "Jon",
                ownWalletAddress = ownAddr,
                offlinePendingNote = "Final once confirmed on Kaspa.",
                online = receiverOnline
            )
            assertFalse(detail.verifiedOnNetwork)
            assertEquals(PaymentState.SIGNED_WAITING, detail.state)
            assertEquals("Final once confirmed on Kaspa.", detail.statusNote)
        }

        // Verified incoming stays Confirmed even when the receiver is offline.
        val verifiedOfflineCard = ChatPaymentTimeline.merge(
            bubbles = emptyList(),
            entries = listOf(onlineSenderEntry.copy(verifiedOnNetwork = true)),
            peerPubkey = payerPub,
            livePaymentsByTxId = emptyMap(),
            peerFirstName = "Jon",
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr,
            online = false
        ).single() as ChatItem.Payment
        assertTrue(verifiedOfflineCard.checkedOnNetwork)
        assertEquals(PaymentState.CONFIRMED, verifiedOfflineCard.state)

        val verifiedOfflineDetail = ChatPaymentTimeline.incomingDetail(
            entry = onlineSenderEntry.copy(verifiedOnNetwork = true),
            senderName = "Jon",
            ownWalletAddress = ownAddr,
            offlinePendingNote = "Final once confirmed on Kaspa.",
            online = false
        )
        assertTrue(verifiedOfflineDetail.verifiedOnNetwork)
        assertEquals(PaymentState.CONFIRMED, verifiedOfflineDetail.state)
        assertNull(verifiedOfflineDetail.statusNote)

        // Payment targeting a different wallet keeps the other-wallet warning even when offline.
        val otherWalletOfflineCard = ChatPaymentTimeline.merge(
            bubbles = emptyList(),
            entries = listOf(onlineSenderEntry),
            peerPubkey = payerPub,
            livePaymentsByTxId = emptyMap(),
            peerFirstName = "Jon",
            ownerPubkey = receiverPub,
            ownWalletAddress = payerAddr,
            online = false
        ).single() as ChatItem.Payment
        assertTrue(otherWalletOfflineCard.sentToOtherWallet)
        assertEquals(PaymentState.SENT, otherWalletOfflineCard.state)

        val otherWalletOfflineDetail = ChatPaymentTimeline.incomingDetail(
            entry = onlineSenderEntry,
            senderName = "Jon",
            ownWalletAddress = payerAddr,
            otherWalletNote = { "Other wallet: $it" },
            offlinePendingNote = "Final once confirmed on Kaspa.",
            online = false
        )
        assertEquals(PaymentState.SENT, otherWalletOfflineDetail.state)
        assertTrue(otherWalletOfflineDetail.statusNote!!.startsWith("Other wallet:"))
    }

    @Test
    fun incomingOfflinePendingRequiresSignedOwnWalletNonRequestEntry() {
        val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val signedEntry = ChatPaymentEntry(
            txId = txId,
            peerPubkey = payerPub,
            outgoing = false,
            amountSompi = 300_000_000L,
            address = ownAddr,
            timestampMs = 1_000L,
            verifiedOnNetwork = false,
            kaspaSigHex = validSig,
            ownerPubkey = receiverPub,
            pendingOffline = false
        )

        // Unsigned claims stay Not confirmed (SENT) with no offline note even when offline or pendingOffline.
        for (unsignedEntry in listOf(
            signedEntry.copy(kaspaSigHex = null, pendingOffline = false),
            signedEntry.copy(kaspaSigHex = "   ", pendingOffline = true)
        )) {
            val card = ChatPaymentTimeline.merge(
                bubbles = emptyList(),
                entries = listOf(unsignedEntry),
                peerPubkey = payerPub,
                livePaymentsByTxId = emptyMap(),
                peerFirstName = "Jon",
                ownerPubkey = receiverPub,
                ownWalletAddress = ownAddr,
                online = false
            ).single() as ChatItem.Payment
            assertFalse(card.checkedOnNetwork)
            assertFalse(card.sentToOtherWallet)
            assertEquals(PaymentState.SENT, card.state)

            val detail = ChatPaymentTimeline.incomingDetail(
                entry = unsignedEntry,
                senderName = "Jon",
                ownWalletAddress = ownAddr,
                offlinePendingNote = "Final once confirmed on Kaspa.",
                online = false
            )
            assertFalse(detail.verifiedOnNetwork)
            assertEquals(PaymentState.SENT, detail.state)
            assertNull(detail.statusNote)
        }

        // Unknown ownWalletAddress (null) fails closed to SENT with no offline note while offline.
        for (entry in listOf(signedEntry, signedEntry.copy(pendingOffline = true))) {
            val card = ChatPaymentTimeline.merge(
                bubbles = emptyList(),
                entries = listOf(entry),
                peerPubkey = payerPub,
                livePaymentsByTxId = emptyMap(),
                peerFirstName = "Jon",
                ownerPubkey = receiverPub,
                ownWalletAddress = null,
                online = false
            ).single() as ChatItem.Payment
            assertFalse(card.sentToOtherWallet)
            assertEquals(PaymentState.SENT, card.state)

            val detail = ChatPaymentTimeline.incomingDetail(
                entry = entry,
                senderName = "Jon",
                ownWalletAddress = null,
                offlinePendingNote = "Final once confirmed on Kaspa.",
                online = false
            )
            assertEquals(PaymentState.SENT, detail.state)
            assertNull(detail.statusNote)
        }

        // Unaccepted message requests stay SENT with no offline note even when signed and offline.
        for (entry in listOf(signedEntry, signedEntry.copy(pendingOffline = true))) {
            val card = ChatPaymentTimeline.merge(
                bubbles = emptyList(),
                entries = listOf(entry),
                peerPubkey = payerPub,
                livePaymentsByTxId = emptyMap(),
                peerFirstName = "Jon",
                ownerPubkey = receiverPub,
                ownWalletAddress = ownAddr,
                online = false,
                isRequest = true
            ).single() as ChatItem.Payment
            assertFalse(card.sentToOtherWallet)
            assertEquals(PaymentState.SENT, card.state)

            val detail = ChatPaymentTimeline.incomingDetail(
                entry = entry,
                senderName = "Jon",
                ownWalletAddress = ownAddr,
                offlinePendingNote = "Final once confirmed on Kaspa.",
                online = false,
                isRequest = true
            )
            assertEquals(PaymentState.SENT, detail.state)
            assertNull(detail.statusNote)
        }

        // Payment targeting another wallet with pendingOffline stays SENT with other-wallet note (card & detail).
        val otherWalletPending = signedEntry.copy(pendingOffline = true)
        for (receiverOnline in listOf(true, false)) {
            val card = ChatPaymentTimeline.merge(
                bubbles = emptyList(),
                entries = listOf(otherWalletPending),
                peerPubkey = payerPub,
                livePaymentsByTxId = emptyMap(),
                peerFirstName = "Jon",
                ownerPubkey = receiverPub,
                ownWalletAddress = payerAddr,
                online = receiverOnline
            ).single() as ChatItem.Payment
            assertTrue(card.sentToOtherWallet)
            assertEquals(PaymentState.SENT, card.state)

            val detail = ChatPaymentTimeline.incomingDetail(
                entry = otherWalletPending,
                senderName = "Jon",
                ownWalletAddress = payerAddr,
                otherWalletNote = { "Other wallet: $it" },
                offlinePendingNote = "Final once confirmed on Kaspa.",
                online = receiverOnline
            )
            assertEquals(PaymentState.SENT, detail.state)
            assertTrue(detail.statusNote!!.startsWith("Other wallet:"))
        }
    }

    @Test
    fun recordIncomingWithResultReturnsFalseWhenImmediatelyPruned() {
        var list = emptyList<ChatPaymentEntry>()
        for (i in 1..ChatPaymentStore.MAX_INCOMING_PER_PEER) {
            val id = "%064x".format(i)
            val (next, added) = ChatPaymentStore.recordIncomingWithResult(
                list = list,
                ownerPubkey = receiverPub,
                senderPubkey = payerPub,
                payload = ChatPaymentTagPayload(id, 100_000_000L, ownAddr, kaspaSigHex = null),
                timestampMs = 10_000L + i * 1_000L
            )
            assertTrue(added)
            list = next
        }
        // Duplicate replay returns false.
        val dupPayload = ChatPaymentTagPayload("%064x".format(1), 100_000_000L, ownAddr, kaspaSigHex = null)
        val (_, addedDup) = ChatPaymentStore.recordIncomingWithResult(list, receiverPub, payerPub, dupPayload, 50_000L)
        assertFalse(addedDup)

        // Backdated brand-new entry is immediately evicted by per-peer cap -> returns false.
        val backdatedTx = "%064x".format(9999)
        val (afterBackdated, addedBackdated) = ChatPaymentStore.recordIncomingWithResult(
            list = list,
            ownerPubkey = receiverPub,
            senderPubkey = payerPub,
            payload = ChatPaymentTagPayload(backdatedTx, 100_000_000L, ownAddr, kaspaSigHex = null),
            timestampMs = 1_000L
        )
        assertFalse(addedBackdated)
        assertFalse(afterBackdated.any { it.txId == backdatedTx })
    }

    @Test
    fun deliverGiftWrapToVerifiedNearbyPeerSendsDirectedAccountDownlinkDm() {
        val (ephPriv, ephPub) = com.bitchat.android.nostr.NostrCrypto.generateKeyPair()
        val wrap = com.bitchat.android.nostr.NostrEvent(
            pubkey = ephPub,
            createdAt = 1_750_000_000,
            kind = com.bitchat.android.nostr.NostrKind.GIFT_WRAP,
            tags = listOf(listOf("p", receiverPub)),
            content = "encrypted"
        ).sign(ephPriv)
        val delivered = mutableListOf<Pair<String, com.bitchat.android.protocol.NostrCarrierPacket.Direction>>()
        val ok = ChatPaymentController.deliverGiftWrapToVerifiedNearbyPeer(
            peerPubkeyHex = receiverPub,
            wrap = wrap,
            nearbyPeersProvider = {
                listOf(
                    com.bitchat.android.gateway.GatewayService.VerifiedNearbyAccountPeer("peer-recv", receiverPub),
                    com.bitchat.android.gateway.GatewayService.VerifiedNearbyAccountPeer("peer-other", payerPub)
                )
            },
            sendCarrier = { pid, payload, allowFallback ->
                assertFalse(allowFallback)
                val decoded = com.bitchat.android.protocol.NostrCarrierPacket.decode(payload)!!
                delivered += pid to decoded.direction
                true
            }
        )
        assertTrue(ok)
        assertEquals(
            listOf("peer-recv" to com.bitchat.android.protocol.NostrCarrierPacket.Direction.ACCOUNT_DOWNLINK_DM),
            delivered
        )
    }

    @Test
    fun gatewayAcceptedWakeClearsFailedTtlAndRetriesOnceWithoutBypassingRest() = runBlocking {
        var clock = 100_000L
        val limiter = TipVerificationRateLimiter(maxChecksPerMinute = 20)
        val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val pendingEntry = ChatPaymentEntry(
            txId = txId,
            peerPubkey = payerPub,
            outgoing = false,
            amountSompi = 500_000_000L,
            address = ownAddr,
            timestampMs = 99_000L,
            verifiedOnNetwork = false,
            kaspaSigHex = validSig,
            ownerPubkey = receiverPub,
            pendingOffline = true
        )
        val payload = ChatPaymentTagPayload(txId, 500_000_000L, ownAddr, kaspaSigHex = validSig, pendingOffline = true)

        // Seed a recent verification failure so normal verifyIncomingNow is suppressed by FAILED_RECHECK_TTL_MS.
        val emptyApi = FakeApi(emptyMap())
        assertNull(ChatPaymentController.verifyIncomingNow(receiverPub, payerPub, ownAddr, payload, emptyApi, limiter) { clock })
        assertEquals(1, emptyApi.getTransactionCalls)

        clock += 2_000L
        assertNull(ChatPaymentController.verifyIncomingNow(receiverPub, payerPub, ownAddr, payload, emptyApi, limiter) { clock })
        assertEquals(1, emptyApi.getTransactionCalls)

        // Case 1: REST lags / returns 404 on both immediate and 1 delayed retry -> stays unverified, never bypasses REST.
        assertEquals(5_200L, ChatPaymentController.GATEWAY_ACCEPT_RETRY_DELAY_MS)
        ChatPaymentController.recordGatewayAcceptedTx(txId, nowMs = clock)
        val delays1 = mutableListOf<Long>()
        var verifiedCount = 0
        val res1 = ChatPaymentController.verifyGatewayAcceptedEntriesNow(
            txId = txId,
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr,
            entriesProvider = { listOf(pendingEntry) },
            api = emptyApi,
            onVerified = { _, _, _ -> verifiedCount++ },
            rateLimiter = limiter,
            nowMs = { clock },
            retryDelayMs = ChatPaymentController.GATEWAY_ACCEPT_RETRY_DELAY_MS,
            delayFn = { ms -> delays1 += ms; clock += ms },
            isKnownPeer = { it == payerPub }
        )
        assertFalse(res1)
        assertEquals(0, verifiedCount)
        assertEquals(3, emptyApi.getTransactionCalls) // 1 initial + 1 immediate wake + 1 delayed retry
        assertEquals(listOf(ChatPaymentController.GATEWAY_ACCEPT_RETRY_DELAY_MS), delays1)

        // Repeated DM wake without a new gateway acceptance must NOT clear failed TTL again or refresh TTL.
        clock += 2_000L
        val replayDelays = mutableListOf<Long>()
        val resReplay = ChatPaymentController.verifyGatewayAcceptedEntriesNow(
            txId = txId,
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr,
            entriesProvider = { listOf(pendingEntry) },
            api = emptyApi,
            onVerified = { _, _, _ -> verifiedCount++ },
            rateLimiter = limiter,
            nowMs = { clock },
            retryDelayMs = ChatPaymentController.GATEWAY_ACCEPT_RETRY_DELAY_MS,
            delayFn = { ms -> replayDelays += ms; clock += ms },
            isKnownPeer = { it == payerPub }
        )
        assertFalse(resReplay)
        assertEquals(3, emptyApi.getTransactionCalls) // 0 extra REST calls within 30s TTL
        assertTrue(replayDelays.isEmpty())

        // Case 2: Fresh gateway acceptance clears TTL once; REST returns isAccepted=false then isAccepted=true on retry.
        ChatPaymentController.recordGatewayAcceptedTx(txId, nowMs = clock)
        val acceptedTx = sampleAcceptedTx()
        var seqCalls = 0
        val laggingApi = object : KaspaApi {
            override suspend fun getBalance(address: String) = BalanceResponse(address, 0L)
            override suspend fun getUtxos(address: String) = emptyList<UtxoEntry>()
            override suspend fun getFeeEstimate() = FeeEstimateResponse(FeeBucket(100.0, 1.0), emptyList(), emptyList())
            override suspend fun getVirtualDaaScore(): Long? = null
            override suspend fun getTransaction(txId: String): TransactionResponse? {
                seqCalls++
                return if (seqCalls == 1) acceptedTx.copy(isAccepted = false) else acceptedTx
            }
            override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
            override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
            override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(0)
            override suspend fun postTransaction(transaction: RawTransaction) = PostTransactionResponse("")
        }
        val delays2 = mutableListOf<Long>()
        var verifiedAmount = 0L
        var verifiedPeer = ""
        val res2 = ChatPaymentController.verifyGatewayAcceptedEntriesNow(
            txId = txId,
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr,
            entriesProvider = { listOf(pendingEntry) },
            api = laggingApi,
            onVerified = { entry, sompi, _ ->
                verifiedPeer = entry.peerPubkey
                verifiedAmount = sompi
            },
            rateLimiter = limiter,
            nowMs = { clock },
            retryDelayMs = ChatPaymentController.GATEWAY_ACCEPT_RETRY_DELAY_MS,
            delayFn = { ms -> delays2 += ms; clock += ms },
            isKnownPeer = { it == payerPub }
        )
        assertTrue(res2)
        assertEquals(2, seqCalls)
        assertEquals(listOf(ChatPaymentController.GATEWAY_ACCEPT_RETRY_DELAY_MS), delays2)
        assertEquals(payerPub, verifiedPeer)
        assertEquals(500_000_000L, verifiedAmount)

        // Case 3: Unsigned, wrong-wallet, wrong-owner, or unaccepted-request entries make 0 REST calls and never verify.
        val untouchedApi = FakeApi(mapOf(txId to acceptedTx))
        val ignoredEntries = listOf(
            pendingEntry.copy(kaspaSigHex = null),
            pendingEntry.copy(address = attackerWallet.address),
            pendingEntry.copy(ownerPubkey = attackerPub)
        )
        var badVerified = 0
        val res3 = ChatPaymentController.verifyGatewayAcceptedEntriesNow(
            txId = txId,
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr,
            entriesProvider = { ignoredEntries },
            api = untouchedApi,
            onVerified = { _, _, _ -> badVerified++ },
            rateLimiter = limiter,
            nowMs = { clock },
            retryDelayMs = ChatPaymentController.GATEWAY_ACCEPT_RETRY_DELAY_MS,
            delayFn = { _ -> },
            isKnownPeer = { true }
        )
        assertFalse(res3)
        assertEquals(0, untouchedApi.getTransactionCalls)
        assertEquals(0, badVerified)

        // Unaccepted request peer (isKnownPeer = false) must make 0 REST calls even for a valid signed entry.
        ChatPaymentController.recordGatewayAcceptedTx(txId, nowMs = clock)
        val resUnknown = ChatPaymentController.verifyGatewayAcceptedEntriesNow(
            txId = txId,
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr,
            entriesProvider = { listOf(pendingEntry) },
            api = untouchedApi,
            onVerified = { _, _, _ -> badVerified++ },
            rateLimiter = limiter,
            nowMs = { clock },
            retryDelayMs = ChatPaymentController.GATEWAY_ACCEPT_RETRY_DELAY_MS,
            delayFn = { _ -> },
            isKnownPeer = { false }
        )
        assertFalse(resUnknown)
        assertEquals(0, untouchedApi.getTransactionCalls)
        assertEquals(0, badVerified)

        // Case 4: Recently gateway-accepted tx tracking respects TTL and clears on panic/reset.
        ChatPaymentController.recordGatewayAcceptedTx(txId, nowMs = 200_000L)
        assertTrue(ChatPaymentController.wasRecentlyAcceptedByGateway(txId, nowMs = 200_500L))
        assertFalse(ChatPaymentController.wasRecentlyAcceptedByGateway(txId, nowMs = 200_000L + 6 * 60_000L))
        ChatPaymentController.recordGatewayAcceptedTx(txId, nowMs = 300_000L)
        ChatPaymentController.clearForPanic()
        assertFalse(ChatPaymentController.wasRecentlyAcceptedByGateway(txId, nowMs = 300_500L))
    }

    @Test
    fun gatewayAcceptedWakeRerunsOnConcurrentDmArrivalAndClearOtherOwnersPrunesStaleState() = runBlocking {
        var clock = 400_000L
        val limiter = TipVerificationRateLimiter(maxChecksPerMinute = 20)
        val acceptedTx = sampleAcceptedTx()
        val attackerSig = ChatPaymentProtocol.signPayerProof(attackerPub, receiverPub, txId, attackerWallet.privateKey)
        val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)

        val attackerEntry = ChatPaymentEntry(
            txId = txId,
            peerPubkey = attackerPub,
            outgoing = false,
            amountSompi = 500_000_000L,
            address = ownAddr,
            timestampMs = 399_000L,
            verifiedOnNetwork = false,
            kaspaSigHex = attackerSig,
            ownerPubkey = receiverPub,
            pendingOffline = true
        )
        val realEntry = ChatPaymentEntry(
            txId = txId,
            peerPubkey = payerPub,
            outgoing = false,
            amountSompi = 500_000_000L,
            address = ownAddr,
            timestampMs = 399_500L,
            verifiedOnNetwork = false,
            kaspaSigHex = validSig,
            ownerPubkey = receiverPub,
            pendingOffline = true
        )

        // Concurrent DM arrival while Pass 2 is in flight must trigger a rerun instead of dropping the wake.
        val liveEntries = mutableListOf(attackerEntry)
        var apiCalls = 0
        var concurrentWakeReturned: Boolean? = null
        val raceApi = object : KaspaApi {
            override suspend fun getBalance(address: String) = BalanceResponse(address, 0L)
            override suspend fun getUtxos(address: String) = emptyList<UtxoEntry>()
            override suspend fun getFeeEstimate() = FeeEstimateResponse(FeeBucket(100.0, 1.0), emptyList(), emptyList())
            override suspend fun getVirtualDaaScore(): Long? = null
            override suspend fun getTransaction(txId: String): TransactionResponse? {
                apiCalls++
                if (apiCalls == 2) {
                    // Real payer DM arrives during Pass 2 and issues a concurrent wake while Wake #1 holds in-flight lock.
                    liveEntries += realEntry
                    concurrentWakeReturned = ChatPaymentController.verifyGatewayAcceptedEntriesNow(
                        txId = txId,
                        ownerPubkey = receiverPub,
                        ownWalletAddress = ownAddr,
                        entriesProvider = { liveEntries.toList() },
                        api = this,
                        onVerified = { _, _, _ -> },
                        rateLimiter = limiter,
                        nowMs = { clock },
                        retryDelayMs = 0L,
                        isKnownPeer = { true }
                    )
                }
                return acceptedTx
            }
            override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
            override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
            override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(0)
            override suspend fun postTransaction(transaction: RawTransaction) = PostTransactionResponse("")
        }

        ChatPaymentController.recordGatewayAcceptedTx(txId, nowMs = clock)
        var verifiedPeer: String? = null
        var verifiedSompi = 0L
        val verified = ChatPaymentController.verifyGatewayAcceptedEntriesNow(
            txId = txId,
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr,
            entriesProvider = { liveEntries.toList() },
            api = raceApi,
            onVerified = { entry, sompi, _ ->
                verifiedPeer = entry.peerPubkey
                verifiedSompi = sompi
            },
            rateLimiter = limiter,
            nowMs = { clock },
            retryDelayMs = ChatPaymentController.GATEWAY_ACCEPT_RETRY_DELAY_MS,
            delayFn = { ms -> clock += ms },
            isKnownPeer = { it == attackerPub || it == payerPub }
        )
        assertEquals(false, concurrentWakeReturned)
        assertTrue("Wake #1 must rerun and verify the concurrently-arrived real payer entry", verified)
        assertEquals(payerPub, verifiedPeer)
        assertEquals(500_000_000L, verifiedSompi)

        // clearOtherOwners prunes failed-verify TTLs and recent gateway-accepted entries for other accounts.
        val emptyApi = FakeApi(emptyMap())
        val ownPayload = ChatPaymentTagPayload(txId, 500_000_000L, ownAddr, kaspaSigHex = validSig)
        val otherSig = ChatPaymentProtocol.signPayerProof(payerPub, attackerPub, otherTxId, payerWallet.privateKey)
        val otherPayload = ChatPaymentTagPayload(otherTxId, 500_000_000L, ownAddr, kaspaSigHex = otherSig)
        assertNull(ChatPaymentController.verifyIncomingNow(receiverPub, payerPub, ownAddr, ownPayload, emptyApi, limiter) { clock })
        assertNull(ChatPaymentController.verifyIncomingNow(attackerPub, payerPub, ownAddr, otherPayload, emptyApi, limiter) { clock })
        assertEquals(2, emptyApi.getTransactionCalls)

        ChatPaymentController.recordGatewayAcceptedTx(txId, nowMs = clock)
        ChatPaymentController.recordGatewayAcceptedTx(otherTxId, nowMs = clock)
        ChatPaymentController.clearOtherOwners(keepOwnerPubkey = receiverPub, keepTxIds = setOf(txId))

        assertTrue(ChatPaymentController.wasRecentlyAcceptedByGateway(txId, nowMs = clock + 1_000L))
        assertFalse(ChatPaymentController.wasRecentlyAcceptedByGateway(otherTxId, nowMs = clock + 1_000L))

        // receiverPub's failed-verify TTL is retained (0 REST calls), while attackerPub's was pruned (+1 REST call).
        clock += 2_000L
        assertNull(ChatPaymentController.verifyIncomingNow(receiverPub, payerPub, ownAddr, ownPayload, emptyApi, limiter) { clock })
        assertEquals(2, emptyApi.getTransactionCalls)
        assertNull(ChatPaymentController.verifyIncomingNow(attackerPub, payerPub, ownAddr, otherPayload, emptyApi, limiter) { clock })
        assertEquals(3, emptyApi.getTransactionCalls)
    }

    @Test
    fun verifyIncomingRejectsCovenantOnlyOutput() = runBlocking {
        val spkOwn = KaspaAddress.getScriptPublicKey(ownAddr)
        val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val payload = ChatPaymentTagPayload(txId = txId, amountSompi = 500_000_000L, address = ownAddr, kaspaSigHex = validSig)
        val covenantTx = sampleAcceptedTx().copy(
            outputs = listOf(
                TransactionOutput(500_000_000L, spkOwn, ownAddr, 0, covenantId = "ab".repeat(32), scriptPublicKeyType = "pubkey")
            )
        )
        assertNull(
            ChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload, payerPub, receiverPub, ownAddr, FakeApi(mapOf(txId to covenantTx))
            )
        )
    }

    @Test
    fun timelineMergeSetsApiUnreachableOnlyOnPendingCardsWhenOnlineAndUnreachable() {
        val pendingOutTx = "11".repeat(32)
        val confirmedOutTx = "22".repeat(32)
        val pendingInTx = "33".repeat(32)
        val verifiedInTx = "44".repeat(32)
        val otherWalletInTx = "55".repeat(32)

        val liveMap = mapOf(
            pendingOutTx to PaymentRecord(
                id = pendingOutTx, txId = pendingOutTx, fromAddress = ownAddr, toAddress = payerAddr,
                amountSompi = 100_000_000L, feeSompi = 200_000L, status = PaymentStatus.SIGNED_OFFLINE,
                createdAtMs = 1_000L, updatedAtMs = 1_000L
            ),
            confirmedOutTx to PaymentRecord(
                id = confirmedOutTx, txId = confirmedOutTx, fromAddress = ownAddr, toAddress = payerAddr,
                amountSompi = 100_000_000L, feeSompi = 200_000L, status = PaymentStatus.CONFIRMED,
                createdAtMs = 2_000L, updatedAtMs = 2_000L
            )
        )
        val entries = listOf(
            ChatPaymentEntry(pendingOutTx, payerPub, outgoing = true, amountSompi = 100_000_000L, address = payerAddr, timestampMs = 1_000L, ownerPubkey = receiverPub),
            ChatPaymentEntry(confirmedOutTx, payerPub, outgoing = true, amountSompi = 100_000_000L, address = payerAddr, timestampMs = 2_000L, ownerPubkey = receiverPub),
            ChatPaymentEntry(pendingInTx, payerPub, outgoing = false, amountSompi = 100_000_000L, address = ownAddr, timestampMs = 3_000L, verifiedOnNetwork = false, ownerPubkey = receiverPub),
            ChatPaymentEntry(verifiedInTx, payerPub, outgoing = false, amountSompi = 100_000_000L, address = ownAddr, timestampMs = 4_000L, verifiedOnNetwork = true, ownerPubkey = receiverPub),
            ChatPaymentEntry(otherWalletInTx, payerPub, outgoing = false, amountSompi = 100_000_000L, address = attackerWallet.address, timestampMs = 5_000L, verifiedOnNetwork = false, ownerPubkey = receiverPub)
        )

        val onlineOutage = ChatPaymentTimeline.merge(
            bubbles = emptyList(), entries = entries, peerPubkey = payerPub, livePaymentsByTxId = liveMap,
            peerFirstName = "Jon", ownerPubkey = receiverPub, ownWalletAddress = ownAddr,
            online = true, apiUnreachable = true
        ).map { it as ChatItem.Payment }

        assertTrue(onlineOutage[0].apiUnreachable)
        assertFalse(onlineOutage[1].apiUnreachable)
        assertTrue(onlineOutage[2].apiUnreachable)
        assertFalse(onlineOutage[3].apiUnreachable)
        assertFalse(onlineOutage[4].apiUnreachable)

        val airplaneMode = ChatPaymentTimeline.merge(
            bubbles = emptyList(), entries = entries, peerPubkey = payerPub, livePaymentsByTxId = liveMap,
            peerFirstName = "Jon", ownerPubkey = receiverPub, ownWalletAddress = ownAddr,
            online = false, apiUnreachable = true
        ).map { it as ChatItem.Payment }
        assertTrue(airplaneMode.none { it.apiUnreachable })
    }

    @Test
    fun timelineMergeSetsFailedLineOnlyOnOutgoingSpentElsewhereCards() {
        val spentElsewhereTx = "61".repeat(32)
        val legacySpentTx = "62".repeat(32)
        val uncertainExpiredTx = "63".repeat(32)
        val confirmedTx = "64".repeat(32)

        val liveMap = mapOf(
            spentElsewhereTx to PaymentRecord(
                id = spentElsewhereTx,
                txId = spentElsewhereTx,
                fromAddress = ownAddr,
                toAddress = payerAddr,
                amountSompi = 100_000_000L,
                feeSompi = 200_000L,
                status = PaymentStatus.EXPIRED,
                endReason = PaymentEndReason.SPENT_ELSEWHERE,
                statusDetail = KaspaWalletEngine.SPENT_ELSEWHERE_MESSAGE,
                createdAtMs = 1_000L,
                updatedAtMs = 1_500L
            ),
            legacySpentTx to PaymentRecord(
                id = legacySpentTx,
                txId = legacySpentTx,
                fromAddress = ownAddr,
                toAddress = payerAddr,
                amountSompi = 150_000_000L,
                feeSompi = 200_000L,
                status = PaymentStatus.EXPIRED,
                endReason = PaymentEndReason.SPENT_ELSEWHERE,
                statusDetail = KaspaWalletEngine.LEGACY_SPENT_ELSEWHERE_MESSAGE,
                createdAtMs = 2_000L,
                updatedAtMs = 2_500L
            ),
            uncertainExpiredTx to PaymentRecord(
                id = uncertainExpiredTx,
                txId = uncertainExpiredTx,
                fromAddress = ownAddr,
                toAddress = payerAddr,
                amountSompi = 200_000_000L,
                feeSompi = 200_000L,
                status = PaymentStatus.EXPIRED,
                endReason = PaymentEndReason.UNCERTAIN,
                statusDetail = KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE,
                createdAtMs = 3_000L,
                updatedAtMs = 3_500L
            ),
            confirmedTx to PaymentRecord(
                id = confirmedTx,
                txId = confirmedTx,
                fromAddress = ownAddr,
                toAddress = payerAddr,
                amountSompi = 250_000_000L,
                feeSompi = 200_000L,
                status = PaymentStatus.CONFIRMED,
                createdAtMs = 4_000L,
                updatedAtMs = 4_500L
            )
        )
        val entries = listOf(
            ChatPaymentEntry(spentElsewhereTx, payerPub, outgoing = true, amountSompi = 100_000_000L, address = payerAddr, timestampMs = 1_000L, ownerPubkey = receiverPub),
            ChatPaymentEntry(legacySpentTx, payerPub, outgoing = true, amountSompi = 150_000_000L, address = payerAddr, timestampMs = 2_000L, ownerPubkey = receiverPub),
            ChatPaymentEntry(uncertainExpiredTx, payerPub, outgoing = true, amountSompi = 200_000_000L, address = payerAddr, timestampMs = 3_000L, ownerPubkey = receiverPub),
            ChatPaymentEntry(confirmedTx, payerPub, outgoing = true, amountSompi = 250_000_000L, address = payerAddr, timestampMs = 4_000L, ownerPubkey = receiverPub)
        )

        val merged = ChatPaymentTimeline.merge(
            bubbles = emptyList(),
            entries = entries,
            peerPubkey = payerPub,
            livePaymentsByTxId = liveMap,
            peerFirstName = "Jon",
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr
        ).map { it as ChatItem.Payment }

        assertEquals(4, merged.size)
        assertEquals(PaymentState.FAILED, merged[0].state)
        assertEquals(KaspaWalletEngine.SPENT_ELSEWHERE_MESSAGE, merged[0].failedLine)

        assertEquals(PaymentState.FAILED, merged[1].state)
        assertEquals(KaspaWalletEngine.LEGACY_SPENT_ELSEWHERE_MESSAGE, merged[1].failedLine)

        assertEquals(PaymentState.FAILED, merged[2].state)
        assertNull(merged[2].failedLine)

        assertEquals(PaymentState.CONFIRMED, merged[3].state)
        assertNull(merged[3].failedLine)
    }

    @Test
    fun verifyIncomingReportsReachabilityErrorAndRejectsNonV0OwnAddress() = runBlocking {
        val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val payload = ChatPaymentTagPayload(txId = txId, amountSompi = 500_000_000L, address = ownAddr, kaspaSigHex = validSig)

        val failingApi = object : KaspaApi {
            override suspend fun getBalance(address: String) = BalanceResponse(address, 0L)
            override suspend fun getUtxos(address: String) = emptyList<UtxoEntry>()
            override suspend fun getFeeEstimate() = FeeEstimateResponse(FeeBucket(100.0, 1.0), emptyList(), emptyList())
            override suspend fun getVirtualDaaScore(): Long? = null
            override suspend fun getTransaction(txId: String): TransactionResponse? = throw java.net.SocketTimeoutException("timeout")
            override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
            override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
            override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(0)
            override suspend fun postTransaction(transaction: RawTransaction) = PostTransactionResponse("")
        }
        var reportedError: Throwable? = null
        val verified = ChatPaymentController.verifyIncomingNow(
            ownerPubkey = receiverPub,
            senderPubkey = payerPub,
            ownWalletAddress = ownAddr,
            payload = payload,
            api = failingApi,
            rateLimiter = TipVerificationRateLimiter(20),
            onReachabilityError = { reportedError = it }
        )
        assertNull(verified)
        assertTrue("Expected SocketTimeoutException callback", reportedError is java.net.SocketTimeoutException)

        // Non-v0 own wallet address is rejected strictly even if output matches
        val v1Addr = KaspaAddress.encode(KaspaAddress.MAINNET_PREFIX, 1.toByte(), ByteArray(33) { idx -> if (idx == 0) 0x02 else (idx + 1).toByte() })
        val v1Spk = KaspaAddress.getScriptPublicKey(v1Addr)
        val v1Payload = ChatPaymentTagPayload(txId = txId, amountSompi = 500_000_000L, address = v1Addr, kaspaSigHex = validSig)
        val v1Tx = sampleAcceptedTx().copy(
            outputs = listOf(TransactionOutput(500_000_000L, v1Spk, v1Addr, 0, scriptPublicKeyType = "pubkeyecdsa"))
        )
        assertNull(
            ChatPaymentProtocol.verifyIncomingAgainstOwnAddress(
                payload = v1Payload,
                senderPubkeyHex = payerPub,
                recipientPubkeyHex = receiverPub,
                ownWalletAddress = v1Addr,
                api = FakeApi(mapOf(txId to v1Tx))
            )
        )
    }

    @Test
    fun verifyIncomingNowSkipsFailureCooldownOnReachabilityError() = runBlocking {
        var clock = 100_000L
        val limiter = TipVerificationRateLimiter(maxChecksPerMinute = 10)
        val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val payload = ChatPaymentTagPayload(txId = txId, amountSompi = 500_000_000L, address = ownAddr, kaspaSigHex = validSig)
        val acceptedTx = sampleAcceptedTx()
        var failWithTimeout = true
        var calls = 0
        val flakyApi = object : KaspaApi {
            override suspend fun getBalance(address: String) = BalanceResponse(address, 0L)
            override suspend fun getUtxos(address: String) = emptyList<UtxoEntry>()
            override suspend fun getFeeEstimate() = FeeEstimateResponse(FeeBucket(100.0, 1.0), emptyList(), emptyList())
            override suspend fun getVirtualDaaScore(): Long? = null
            override suspend fun getTransaction(txId: String): TransactionResponse? {
                calls++
                if (failWithTimeout) throw java.net.SocketTimeoutException("offline")
                return acceptedTx
            }
            override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
            override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
            override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(0)
            override suspend fun postTransaction(transaction: RawTransaction) = PostTransactionResponse("")
        }

        // First attempt hits a reachability error: callback still fires and no 30s cooldown is set.
        var reportedError: Throwable? = null
        assertNull(
            ChatPaymentController.verifyIncomingNow(
                ownerPubkey = receiverPub,
                senderPubkey = payerPub,
                ownWalletAddress = ownAddr,
                payload = payload,
                api = flakyApi,
                rateLimiter = limiter,
                onReachabilityError = { reportedError = it },
                nowMs = { clock }
            )
        )
        assertEquals(1, calls)
        assertTrue(reportedError is java.net.SocketTimeoutException)

        // Immediate retry inside the 30s TTL succeeds once connectivity returns.
        clock += 1_000L
        failWithTimeout = false
        val verified = ChatPaymentController.verifyIncomingNow(
            ownerPubkey = receiverPub,
            senderPubkey = payerPub,
            ownWalletAddress = ownAddr,
            payload = payload,
            api = flakyApi,
            rateLimiter = limiter,
            nowMs = { clock }
        )
        assertEquals(500_000_000L, verified)
        assertEquals(2, calls)

        // Non-reachability HTTP 404 failure still sets the 30s cooldown.
        val otherSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, otherTxId, payerWallet.privateKey)
        val otherPayload = ChatPaymentTagPayload(txId = otherTxId, amountSompi = 500_000_000L, address = ownAddr, kaspaSigHex = otherSig)
        var notFoundCalls = 0
        val notFoundApi = object : KaspaApi {
            override suspend fun getBalance(address: String) = BalanceResponse(address, 0L)
            override suspend fun getUtxos(address: String) = emptyList<UtxoEntry>()
            override suspend fun getFeeEstimate() = FeeEstimateResponse(FeeBucket(100.0, 1.0), emptyList(), emptyList())
            override suspend fun getVirtualDaaScore(): Long? = null
            override suspend fun getTransaction(txId: String): TransactionResponse? {
                notFoundCalls++
                throw KaspaHttpException(404, "not found")
            }
            override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
            override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
            override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(0)
            override suspend fun postTransaction(transaction: RawTransaction) = PostTransactionResponse("")
        }
        assertNull(
            ChatPaymentController.verifyIncomingNow(
                ownerPubkey = receiverPub,
                senderPubkey = payerPub,
                ownWalletAddress = ownAddr,
                payload = otherPayload,
                api = notFoundApi,
                rateLimiter = limiter,
                nowMs = { clock }
            )
        )
        assertEquals(1, notFoundCalls)
        clock += 1_000L
        assertNull(
            ChatPaymentController.verifyIncomingNow(
                ownerPubkey = receiverPub,
                senderPubkey = payerPub,
                ownWalletAddress = ownAddr,
                payload = otherPayload,
                api = notFoundApi,
                rateLimiter = limiter,
                nowMs = { clock }
            )
        )
        assertEquals(1, notFoundCalls)
    }

    private fun makeSignedWitnessReceipt(
        witnessPrivHex: String = "55".repeat(32),
        txHash: String = txId,
        address: String = ownAddr,
        amountSompi: Long = 500_000_000L,
        blueScore: Long = 480_000_001L
    ): Pair<KaspaWitnessReceipt, KaspaWitnessPolicy> {
        val privBytes = witnessPrivHex.hexToByteArray()
        val pubHex = Schnorr.publicKeyXOnly(privBytes).toHexString()
        val unsigned = KaspaWitnessReceipt(
            version = 1,
            txId = txHash,
            address = address,
            amountSompi = amountSompi,
            blueScore = blueScore,
            witnessPubkey = pubHex,
            sig = "00".repeat(64)
        )
        val sigHex = Schnorr.sign(KaspaWitnessReceiptCodec.canonicalDigest(unsigned), privBytes).toHexString()
        val receipt = unsigned.copy(sig = sigHex)
        val policy = KaspaWitnessPolicy(
            requiredQuorum = 1,
            witnesses = listOf(KaspaWitnessEndpoint("test-w1", "https://witness.example.invalid", pubHex))
        )
        return receipt to policy
    }

    @Test
    fun rumorTagsRoundTripWitnessReceiptsAndIgnoreMalformedReceiptTag() {
        val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val (receipt, policy) = makeSignedWitnessReceipt()
        val tags = ChatPaymentProtocol.buildExtraTags(
            txId = txId,
            amountSompi = 500_000_000L,
            address = ownAddr,
            kaspaSigHex = validSig,
            witnessReceipts = listOf(receipt)
        )
        val parsed = ChatPaymentProtocol.parseRumorTags(tags)
        assertNotNull(parsed)
        assertEquals(listOf(receipt), parsed!!.witnessReceipts)

        // Offline verification passes with matching wallet, valid kaspa_sig format, and pinned witness.
        val quorum = ChatPaymentProtocol.verifyIncomingOfflineWithWitnesses(
            payload = parsed,
            senderPubkeyHex = payerPub,
            recipientPubkeyHex = receiverPub,
            ownWalletAddress = ownAddr,
            policy = policy
        )
        assertNotNull(quorum)
        assertEquals(500_000_000L, quorum!!.verifiedAmountSompi)

        // Missing kaspa_sig or pendingOffline=true fails closed even with a valid witness receipt.
        assertNull(
            ChatPaymentProtocol.verifyIncomingOfflineWithWitnesses(
                payload = parsed.copy(kaspaSigHex = null),
                senderPubkeyHex = payerPub,
                recipientPubkeyHex = receiverPub,
                ownWalletAddress = ownAddr,
                policy = policy
            )
        )
        assertNull(
            ChatPaymentProtocol.verifyIncomingOfflineWithWitnesses(
                payload = parsed.copy(pendingOffline = true),
                senderPubkeyHex = payerPub,
                recipientPubkeyHex = receiverPub,
                ownWalletAddress = ownAddr,
                policy = policy
            )
        )

        // Corrupt kaspa_receipts tag never breaks parsing of the payment DM itself.
        val malformedTags = ChatPaymentProtocol.buildExtraTags(
            txId = txId,
            amountSompi = 500_000_000L,
            address = ownAddr,
            kaspaSigHex = validSig
        ) + listOf(listOf(ChatPaymentProtocol.TAG_WITNESS_RECEIPTS, "{not-an-array"))
        val parsedFallback = ChatPaymentProtocol.parseRumorTags(malformedTags)
        assertNotNull(parsedFallback)
        assertTrue(parsedFallback!!.witnessReceipts.isEmpty())
    }

    @Test
    fun relayVerifiedIncomingCardShowsConfirmedAndDetailShowsVerifiedViaRelayUntilDirectUpgrade() {
        val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val relayEntry = ChatPaymentEntry(
            txId = txId,
            peerPubkey = payerPub,
            outgoing = false,
            amountSompi = 500_000_000L,
            address = ownAddr,
            timestampMs = 1_000L,
            verifiedOnNetwork = false,
            kaspaSigHex = validSig,
            ownerPubkey = receiverPub,
            pendingOffline = false,
            verifiedByRelay = true
        )

        // Offline known peer: card is Confirmed (verifiedByRelay=true, checkedOnNetwork=false), detail says via relay.
        val offlineCard = ChatPaymentTimeline.merge(
            bubbles = emptyList(),
            entries = listOf(relayEntry),
            peerPubkey = payerPub,
            livePaymentsByTxId = emptyMap(),
            peerFirstName = "Jon",
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr,
            online = false,
            apiUnreachable = true,
            isRequest = false
        ).single() as ChatItem.Payment
        assertEquals(PaymentState.CONFIRMED, offlineCard.state)
        assertFalse(offlineCard.checkedOnNetwork)
        assertTrue(offlineCard.verifiedByRelay)
        assertFalse(offlineCard.sentToOtherWallet)
        assertFalse(offlineCard.apiUnreachable)

        val offlineDetail = ChatPaymentTimeline.incomingDetail(
            entry = relayEntry,
            senderName = "Jon",
            ownWalletAddress = ownAddr,
            online = false,
            isRequest = false,
            verifiedRelayNote = "Verified on Kaspa via relay",
            verifiedDirectNote = "Verified on Kaspa"
        )
        assertEquals(PaymentState.CONFIRMED, offlineDetail.state)
        assertFalse(offlineDetail.verifiedOnNetwork)
        assertTrue(offlineDetail.verifiedByRelay)
        assertEquals("Verified on Kaspa via relay", offlineDetail.statusNote)

        // Unaccepted message request fails closed (never Confirmed while isRequest=true).
        val requestCard = ChatPaymentTimeline.merge(
            bubbles = emptyList(),
            entries = listOf(relayEntry),
            peerPubkey = payerPub,
            livePaymentsByTxId = emptyMap(),
            peerFirstName = "Jon",
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr,
            online = false,
            isRequest = true
        ).single() as ChatItem.Payment
        assertEquals(PaymentState.SENT, requestCard.state)
        assertFalse(requestCard.verifiedByRelay)

        // Different wallet address fails closed even if verifiedByRelay flag was persisted earlier.
        val otherWalletCard = ChatPaymentTimeline.merge(
            bubbles = emptyList(),
            entries = listOf(relayEntry),
            peerPubkey = payerPub,
            livePaymentsByTxId = emptyMap(),
            peerFirstName = "Jon",
            ownerPubkey = receiverPub,
            ownWalletAddress = payerAddr,
            online = false,
            isRequest = false
        ).single() as ChatItem.Payment
        assertEquals(PaymentState.SENT, otherWalletCard.state)
        assertTrue(otherWalletCard.sentToOtherWallet)
        assertFalse(otherWalletCard.verifiedByRelay)

        // Direct Kaspa upgrade promotes verifiedOnNetwork=true, clears verifiedByRelay, and updates detail note.
        val upgraded = ChatPaymentStore.markIncomingVerifiedInList(
            list = listOf(relayEntry),
            ownerPubkey = receiverPub,
            txId = txId,
            verifiedPeerPubkey = payerPub,
            verifiedAmountSompi = 500_000_000L,
            verifiedAddress = ownAddr,
            verifiedKaspaSigHex = validSig
        ).single()
        assertTrue(upgraded.verifiedOnNetwork)
        assertFalse(upgraded.verifiedByRelay)

        val directCard = ChatPaymentTimeline.merge(
            bubbles = emptyList(),
            entries = listOf(upgraded),
            peerPubkey = payerPub,
            livePaymentsByTxId = emptyMap(),
            peerFirstName = "Jon",
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr,
            online = true
        ).single() as ChatItem.Payment
        assertEquals(PaymentState.CONFIRMED, directCard.state)
        assertTrue(directCard.checkedOnNetwork)
        assertFalse(directCard.verifiedByRelay)

        val directDetail = ChatPaymentTimeline.incomingDetail(
            entry = upgraded,
            senderName = "Jon",
            ownWalletAddress = ownAddr,
            online = true,
            verifiedRelayNote = "Verified on Kaspa via relay",
            verifiedDirectNote = "Verified on Kaspa"
        )
        assertEquals(PaymentState.CONFIRMED, directDetail.state)
        assertTrue(directDetail.verifiedOnNetwork)
        assertFalse(directDetail.verifiedByRelay)
        assertEquals("Verified on Kaspa", directDetail.statusNote)

        // Inbox preview shows Received for known peers and stays unverified for strangers.
        val knownInbox = chatPaymentInboxInputs(
            ownerPubkey = receiverPub,
            entries = listOf(relayEntry),
            livePaymentsByTxId = emptyMap(),
            ownWalletAddress = ownAddr,
            isKnownPeer = { it == payerPub }
        ).single()
        assertEquals("Received 5 \$KAS", knownInbox.messages.single().text)

        val unknownInbox = chatPaymentInboxInputs(
            ownerPubkey = receiverPub,
            entries = listOf(relayEntry),
            livePaymentsByTxId = emptyMap(),
            ownWalletAddress = ownAddr,
            isKnownPeer = { false }
        ).single()
        assertEquals("Payment · not yet checked", unknownInbox.messages.single().text)
    }

    @Test
    fun storeUpgradesPendingToRelayVerifiedBlocksReplayDowngradeAndRevokesOnDirectRefutation() = runBlocking {
        val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val pendingPayload = ChatPaymentTagPayload(txId, 500_000_000L, ownAddr, validSig, pendingOffline = true)

        // Initial offline pending notice.
        var list = ChatPaymentStore.recordIncomingInList(
            list = emptyList(),
            ownerPubkey = receiverPub,
            senderPubkey = payerPub,
            payload = pendingPayload,
            timestampMs = 1_000L,
            verifiedByRelay = false
        )
        assertTrue(list.single().pendingOffline)
        assertFalse(list.single().verifiedByRelay)

        // Canonical DM with valid relay receipt upgrades the entry in place.
        val canonicalPayload = ChatPaymentTagPayload(txId, 500_000_000L, ownAddr, validSig, pendingOffline = false)
        list = ChatPaymentStore.recordIncomingInList(
            list = list,
            ownerPubkey = receiverPub,
            senderPubkey = payerPub,
            payload = canonicalPayload,
            timestampMs = 2_000L,
            verifiedByRelay = true
        )
        assertTrue(list.single().verifiedByRelay)
        assertFalse(list.single().pendingOffline)

        // Delayed or inflated unverified replay cannot downgrade or alter amountSompi.
        val inflatedReplay = ChatPaymentTagPayload(txId, 999_000_000L, ownAddr, validSig, pendingOffline = true)
        list = ChatPaymentStore.recordIncomingInList(
            list = list,
            ownerPubkey = receiverPub,
            senderPubkey = payerPub,
            payload = inflatedReplay,
            timestampMs = 3_000L,
            verifiedByRelay = false
        )
        assertTrue(list.single().verifiedByRelay)
        assertEquals(500_000_000L, list.single().amountSompi)

        // Relay-verified entry from an imposter does not block the real payer's claim for the same txId.
        val imposterSig = ChatPaymentProtocol.signPayerProof(attackerPub, receiverPub, txId, attackerWallet.privateKey)
        val withImposter = ChatPaymentStore.recordIncomingInList(
            list = emptyList(),
            ownerPubkey = receiverPub,
            senderPubkey = attackerPub,
            payload = ChatPaymentTagPayload(txId, 500_000_000L, ownAddr, imposterSig),
            timestampMs = 1_000L,
            verifiedByRelay = true
        )
        val withBoth = ChatPaymentStore.recordIncomingInList(
            list = withImposter,
            ownerPubkey = receiverPub,
            senderPubkey = payerPub,
            payload = canonicalPayload,
            timestampMs = 2_000L,
            verifiedByRelay = true
        )
        assertEquals(2, withBoth.size)

        // Direct Kaspa REST check definitively refutes the imposter's fake kaspa_sig against resolved inputs.
        val api = FakeApi(mapOf(txId to sampleAcceptedTx()))
        val imposterResult = ChatPaymentProtocol.verifyIncomingAgainstOwnAddressDetailed(
            payload = ChatPaymentTagPayload(txId, 500_000_000L, ownAddr, imposterSig),
            senderPubkeyHex = attackerPub,
            recipientPubkeyHex = receiverPub,
            ownWalletAddress = ownAddr,
            api = api
        )
        assertEquals(DirectChatPaymentCheckResult.Refuted, imposterResult)

        val revoked = ChatPaymentStore.revokeIncomingRelayVerificationInList(
            list = withImposter,
            ownerPubkey = receiverPub,
            txId = txId,
            peerPubkey = attackerPub
        )
        assertFalse(revoked.single().verifiedByRelay)
        assertFalse(revoked.single().verifiedOnNetwork)

        // Real payer still verifies directly and supersedes the imposter.
        val realResult = ChatPaymentProtocol.verifyIncomingAgainstOwnAddressDetailed(
            payload = canonicalPayload,
            senderPubkeyHex = payerPub,
            recipientPubkeyHex = receiverPub,
            ownWalletAddress = ownAddr,
            api = api
        )
        assertEquals(DirectChatPaymentCheckResult.Verified(500_000_000L), realResult)
        val afterRealWins = ChatPaymentStore.markIncomingVerifiedInList(
            list = withBoth,
            ownerPubkey = receiverPub,
            txId = txId,
            verifiedPeerPubkey = payerPub,
            verifiedAmountSompi = 500_000_000L,
            verifiedAddress = ownAddr,
            verifiedKaspaSigHex = validSig
        )
        assertEquals(1, afterRealWins.size)
        assertEquals(payerPub, afterRealWins.single().peerPubkey)
        assertTrue(afterRealWins.single().verifiedOnNetwork)
        assertFalse(afterRealWins.single().verifiedByRelay)
        assertFalse(afterRealWins.single().relayRefuted)
    }

    @Test
    fun relayRefutedLatchBlocksReplayAndOfflinePendingAndGatewayWakeRefutes() = runBlocking {
        val imposterSig = ChatPaymentProtocol.signPayerProof(attackerPub, receiverPub, txId, attackerWallet.privateKey)
        val imposterPayload = ChatPaymentTagPayload(txId, 500_000_000L, ownAddr, imposterSig)

        // Start with an unverified (verifiedByRelay=false) entry and refute it -> latches relayRefuted=true.
        val initial = ChatPaymentStore.recordIncomingInList(
            list = emptyList(),
            ownerPubkey = receiverPub,
            senderPubkey = attackerPub,
            payload = imposterPayload,
            timestampMs = 1_000L,
            verifiedByRelay = false
        )
        val refutedList = ChatPaymentStore.revokeIncomingRelayVerificationInList(
            list = initial,
            ownerPubkey = receiverPub,
            txId = txId,
            peerPubkey = attackerPub
        )
        assertFalse(refutedList.single().verifiedByRelay)
        assertTrue(refutedList.single().relayRefuted)

        // Subsequent DM replay carrying a valid witness receipt cannot re-promote verifiedByRelay.
        val afterReplay = ChatPaymentStore.recordIncomingInList(
            list = refutedList,
            ownerPubkey = receiverPub,
            senderPubkey = attackerPub,
            payload = imposterPayload,
            timestampMs = 2_000L,
            verifiedByRelay = true
        )
        assertFalse(afterReplay.single().verifiedByRelay)
        assertTrue(afterReplay.single().relayRefuted)

        // Reachability fallback helper atomically overwrites inflated earlier amount/address/sig
        // and refuses to promote a refuted entry.
        val inflatedInitial = ChatPaymentStore.recordIncomingInList(
            list = emptyList(),
            ownerPubkey = receiverPub,
            senderPubkey = payerPub,
            payload = ChatPaymentTagPayload(txId, 999_999_999_999L, ownAddr, imposterSig, pendingOffline = false),
            timestampMs = 1_000L,
            verifiedByRelay = false
        )
        val realSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val afterSafeFallback = ChatPaymentStore.markIncomingRelayVerifiedInList(
            list = inflatedInitial,
            ownerPubkey = receiverPub,
            txId = txId,
            peerPubkey = payerPub,
            verifiedAmountSompi = 500_000_000L,
            verifiedAddress = ownAddr,
            verifiedKaspaSigHex = realSig
        )
        assertTrue(afterSafeFallback.single().verifiedByRelay)
        assertEquals(500_000_000L, afterSafeFallback.single().amountSompi)
        assertEquals(realSig, afterSafeFallback.single().kaspaSigHex)

        val afterFallback = ChatPaymentStore.markIncomingRelayVerifiedInList(
            list = refutedList,
            ownerPubkey = receiverPub,
            txId = txId,
            peerPubkey = attackerPub,
            verifiedAmountSompi = 500_000_000L,
            verifiedAddress = ownAddr,
            verifiedKaspaSigHex = imposterSig
        )
        assertFalse(afterFallback.single().verifiedByRelay)
        assertTrue(afterFallback.single().relayRefuted)

        // When device goes offline, a refuted entry stays Not confirmed (SENT), never Received offline.
        val offlineCard = ChatPaymentTimeline.merge(
            bubbles = emptyList(),
            entries = refutedList,
            peerPubkey = attackerPub,
            livePaymentsByTxId = emptyMap(),
            peerFirstName = "Eve",
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr,
            online = false
        ).single() as ChatItem.Payment
        assertEquals(PaymentState.SENT, offlineCard.state)
        assertFalse(offlineCard.verifiedByRelay)

        val offlineDetail = ChatPaymentTimeline.incomingDetail(
            entry = refutedList.single(),
            senderName = "Eve",
            ownWalletAddress = ownAddr,
            offlinePendingNote = "Final once confirmed on Kaspa.",
            online = false
        )
        assertEquals(PaymentState.SENT, offlineDetail.state)
        assertNull(offlineDetail.statusNote)

        // Inbox preview stays unverified even for a known peer when relayRefuted=true.
        val inbox = chatPaymentInboxInputs(
            ownerPubkey = receiverPub,
            entries = refutedList,
            livePaymentsByTxId = emptyMap(),
            ownWalletAddress = ownAddr,
            isKnownPeer = { true }
        ).single()
        assertEquals("Payment · not yet checked", inbox.messages.single().text)

        // Gateway-accepted wake invokes onRefuted on invalid kaspa_sig instead of swallowing Refuted.
        val relayClaim = ChatPaymentEntry(
            txId = txId,
            peerPubkey = attackerPub,
            outgoing = false,
            amountSompi = 500_000_000L,
            address = ownAddr,
            timestampMs = 1_000L,
            verifiedOnNetwork = false,
            kaspaSigHex = imposterSig,
            ownerPubkey = receiverPub,
            verifiedByRelay = true
        )
        val refutedPeers = mutableListOf<String>()
        var currentEntries = listOf(relayClaim)
        ChatPaymentController.recordGatewayAcceptedTx(txId, nowMs = 100_000L)
        val api = FakeApi(mapOf(txId to sampleAcceptedTx()))
        val gatewayVerified = ChatPaymentController.verifyGatewayAcceptedEntriesNow(
            txId = txId,
            ownerPubkey = receiverPub,
            ownWalletAddress = ownAddr,
            entriesProvider = { currentEntries },
            api = api,
            onVerified = { _, _, _ -> },
            onRefuted = { entry ->
                refutedPeers += entry.peerPubkey
                currentEntries = ChatPaymentStore.revokeIncomingRelayVerificationInList(
                    currentEntries,
                    receiverPub,
                    entry.txId,
                    entry.peerPubkey
                )
            },
            nowMs = { 100_000L },
            retryDelayMs = 0L,
            isKnownPeer = { true }
        )
        assertFalse(gatewayVerified)
        assertEquals(listOf(attackerPub), refutedPeers)
        assertTrue(currentEntries.single().relayRefuted)
        assertFalse(currentEntries.single().verifiedByRelay)
    }

    @Test
    fun dedicatedChatRateLimiterPersistentNotFoundAndReconcileCandidatesWork() = runBlocking {
        var clock = 100_000L
        val validSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val payload = ChatPaymentTagPayload(txId, 500_000_000L, ownAddr, validSig)

        // Exhausting public feed tip sharedRateLimiter must NOT block chat payment verification.
        KaspaTipReceiptVerifier.sharedRateLimiter.reset()
        repeat(KaspaTipReceiptVerifier.DEFAULT_MAX_CHECKS_PER_MINUTE) {
            assertTrue(KaspaTipReceiptVerifier.sharedRateLimiter.tryAcquire(clock))
        }
        assertFalse(KaspaTipReceiptVerifier.sharedRateLimiter.tryAcquire(clock))
        val okApi = FakeApi(mapOf(txId to sampleAcceptedTx()))
        val resWithFeedExhausted = ChatPaymentController.verifyIncomingNowDetailed(
            ownerPubkey = receiverPub,
            senderPubkey = payerPub,
            ownWalletAddress = ownAddr,
            payload = payload,
            api = okApi,
            nowMs = { clock }
        )
        assertEquals(DirectChatPaymentCheckResult.Verified(500_000_000L), resWithFeedExhausted)
        KaspaTipReceiptVerifier.sharedRateLimiter.reset()

        // Persistent HTTP 404 (tx == null):
        // - For pendingOffline=true or escalatePersistentNotFound=false, stays NotFound forever (never refutes offline sender).
        val pendingSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, txId, payerWallet.privateKey)
        val pendingMissing = ChatPaymentTagPayload(txId, 500_000_000L, ownAddr, pendingSig, pendingOffline = true)
        val emptyApi = FakeApi(emptyMap())
        assertEquals(
            DirectChatPaymentCheckResult.NotFound,
            ChatPaymentController.verifyIncomingNowDetailed(
                ownerPubkey = receiverPub,
                senderPubkey = payerPub,
                ownWalletAddress = ownAddr,
                payload = pendingMissing,
                api = emptyApi,
                nowMs = { clock },
                escalatePersistentNotFound = true
            )
        )
        clock += KaspaTipReceiptVerifier.FAILED_RECHECK_TTL_MS + 5_000L
        assertEquals(
            DirectChatPaymentCheckResult.NotFound,
            ChatPaymentController.verifyIncomingNowDetailed(
                ownerPubkey = receiverPub,
                senderPubkey = payerPub,
                ownWalletAddress = ownAddr,
                payload = pendingMissing,
                api = emptyApi,
                nowMs = { clock },
                escalatePersistentNotFound = true
            )
        )

        // - For a relay-verified non-pending entry (escalatePersistentNotFound=true):
        //   1st check returns NotFound, check < 30s returns NotFound, check >= 30s escalates to Refuted.
        val missingSig = ChatPaymentProtocol.signPayerProof(payerPub, receiverPub, otherTxId, payerWallet.privateKey)
        val missingPayload = ChatPaymentTagPayload(otherTxId, 500_000_000L, ownAddr, missingSig)
        val first404 = ChatPaymentController.verifyIncomingNowDetailed(
            ownerPubkey = receiverPub,
            senderPubkey = payerPub,
            ownWalletAddress = ownAddr,
            payload = missingPayload,
            api = emptyApi,
            nowMs = { clock },
            escalatePersistentNotFound = true
        )
        assertEquals(DirectChatPaymentCheckResult.NotFound, first404)

        // Within 30s (even if cooldown cleared), still NotFound (tolerates brief indexer lag).
        clock += 5_000L
        ChatPaymentController.clearFailedVerifyCooldownForTx(otherTxId)
        val early404 = ChatPaymentController.verifyIncomingNowDetailed(
            ownerPubkey = receiverPub,
            senderPubkey = payerPub,
            ownWalletAddress = ownAddr,
            payload = missingPayload,
            api = emptyApi,
            nowMs = { clock },
            escalatePersistentNotFound = true
        )
        assertEquals(DirectChatPaymentCheckResult.NotFound, early404)

        // After >= 30s since first 404, persistent NotFound escalates to Refuted.
        clock += KaspaTipReceiptVerifier.FAILED_RECHECK_TTL_MS
        val persistent404 = ChatPaymentController.verifyIncomingNowDetailed(
            ownerPubkey = receiverPub,
            senderPubkey = payerPub,
            ownWalletAddress = ownAddr,
            payload = missingPayload,
            api = emptyApi,
            nowMs = { clock },
            escalatePersistentNotFound = true
        )
        assertEquals(DirectChatPaymentCheckResult.Refuted, persistent404)

        // pendingRelayReconcileCandidates selects only known-peer, non-refuted, relay-verified incoming entries.
        val eligible = ChatPaymentEntry(txId, payerPub, false, 500_000_000L, ownAddr, 2_000L, kaspaSigHex = validSig, ownerPubkey = receiverPub, verifiedByRelay = true)
        val refuted = eligible.copy(txId = otherTxId, relayRefuted = true)
        val stranger = eligible.copy(peerPubkey = attackerPub)
        val alreadyDirect = eligible.copy(verifiedOnNetwork = true)
        val selected = ChatPaymentController.pendingRelayReconcileCandidates(
            entries = listOf(eligible, refuted, stranger, alreadyDirect),
            ownerPubkey = receiverPub,
            isKnownPeer = { it == payerPub }
        )
        assertEquals(listOf(eligible), selected)
    }

    @Test
    fun outgoingRelayVerifiedChatCardUpgradesWithoutNetworkPillAndFiltersRecipientOnlyReceipts() {
        val witnessPriv = "71".repeat(32).hexToByteArray()
        val witnessPub = Schnorr.publicKeyXOnly(witnessPriv).toHexString()
        val unpinnedPriv = "72".repeat(32).hexToByteArray()
        val policy = KaspaWitnessPolicy(
            requiredQuorum = 1,
            witnesses = listOf(KaspaWitnessEndpoint("w1", "https://witness.example.invalid", witnessPub))
        )

        fun signReceipt(priv: ByteArray, address: String, amount: Long): KaspaWitnessReceipt {
            val unsigned = KaspaWitnessReceipt(
                version = 1,
                txId = txId,
                address = address.lowercase(),
                amountSompi = amount,
                blueScore = 600_000_000L,
                witnessPubkey = Schnorr.publicKeyXOnly(priv).toHexString(),
                sig = "00".repeat(64)
            )
            val sig = Schnorr.sign(KaspaWitnessReceiptCodec.canonicalDigest(unsigned), priv).toHexString()
            return unsigned.copy(sig = sig)
        }

        // Outgoing chat card: SIGNED_OFFLINE + relayVerifiedAtMs -> CONFIRMED, verifiedByRelay=true, checkedOnNetwork=false.
        val outgoingRec = PaymentRecord(
            id = txId,
            txId = txId,
            fromAddress = payerAddr,
            toAddress = ownAddr,
            amountSompi = 200_000_000L,
            feeSompi = 2_500L,
            status = PaymentStatus.SIGNED_OFFLINE,
            handedOffAtMs = 10_000L,
            relayVerifiedAtMs = 11_000L,
            relayRefuted = false,
            createdAtMs = 9_000L,
            updatedAtMs = 10_000L
        )
        val outgoingEntry = ChatPaymentEntry(
            txId = txId,
            peerPubkey = receiverPub,
            outgoing = true,
            amountSompi = 200_000_000L,
            address = ownAddr,
            timestampMs = 9_000L,
            ownerPubkey = payerPub
        )
        val merged = ChatPaymentTimeline.merge(
            bubbles = emptyList(),
            entries = listOf(outgoingEntry),
            peerPubkey = receiverPub,
            livePaymentsByTxId = mapOf(txId to outgoingRec),
            peerFirstName = "Ana",
            ownerPubkey = payerPub,
            ownWalletAddress = payerAddr,
            online = false,
            apiUnreachable = true
        )
        val card = merged.single() as ChatItem.Payment
        assertTrue(card.mine)
        assertEquals(PaymentState.CONFIRMED, card.state)
        assertFalse(card.checkedOnNetwork)
        assertTrue(card.verifiedByRelay)
        assertFalse(card.apiUnreachable)

        // Recipient-only witness filtering strips sender change-output receipt, forged, and unpinned receipts.
        val recipientReceipt = signReceipt(witnessPriv, ownAddr, 200_000_000L)
        val changeReceipt = signReceipt(witnessPriv, payerAddr, 799_000_000L)
        val unpinnedReceipt = signReceipt(unpinnedPriv, ownAddr, 200_000_000L)
        val forgedReceipt = recipientReceipt.copy(sig = "aa".repeat(64))

        val filtered = ChatPaymentController.filterVerifiedRecipientReceipts(
            receipts = listOf(changeReceipt, unpinnedReceipt, forgedReceipt, recipientReceipt),
            txId = txId,
            recipientAddress = ownAddr,
            amountSompi = 200_000_000L,
            policy = policy
        )
        assertEquals(listOf(recipientReceipt), filtered)

        // If only change receipt is present, fail closed with emptyList (never leak change receipt).
        assertTrue(
            ChatPaymentController.filterVerifiedRecipientReceipts(
                receipts = listOf(changeReceipt),
                txId = txId,
                recipientAddress = ownAddr,
                amountSompi = 200_000_000L,
                policy = policy
            ).isEmpty()
        )
    }

    @Test
    fun deliverOfflineNoticeWithRetryHandlesStaggerBackoffConfirmationAndEarlyStop() = runBlocking {
        // Case 1: Peer not nearby for first 2 attempts, connects on 3rd, confirms on 4th.
        val delays1 = mutableListOf<Long>()
        val outcomes1 = ArrayDeque(listOf(false, false, true, true))
        var attempts1 = 0
        val sent1 = ChatPaymentController.deliverOfflineNoticeWithRetry(
            staggerDelayMs = ChatPaymentController.OFFLINE_NOTICE_BLE_STAGGER_MS,
            retryDelaysMs = ChatPaymentController.OFFLINE_NOTICE_RETRY_DELAYS_MS,
            deliverAttempt = {
                attempts1++
                outcomes1.removeFirst()
            },
            delayFn = { delays1 += it }
        )
        assertEquals(2, sent1)
        assertEquals(4, attempts1)
        assertEquals(listOf(750L, 3_000L, 8_000L, 18_000L), delays1)

        // Case 2: Peer already nearby -> stops cleanly after MAX_BLE_SUCCESS_CONFIRMATIONS (2) spaced sends.
        val delays2 = mutableListOf<Long>()
        var attempts2 = 0
        val sent2 = ChatPaymentController.deliverOfflineNoticeWithRetry(
            staggerDelayMs = ChatPaymentController.OFFLINE_NOTICE_BLE_STAGGER_MS,
            retryDelaysMs = ChatPaymentController.OFFLINE_NOTICE_RETRY_DELAYS_MS,
            deliverAttempt = {
                attempts2++
                true
            },
            delayFn = { delays2 += it }
        )
        assertEquals(ChatPaymentController.MAX_BLE_SUCCESS_CONFIRMATIONS, sent2)
        assertEquals(2, attempts2)
        assertEquals(listOf(750L, 3_000L), delays2)

        // Case 3: Upgraded by 0xB7 (or canonical dmSent) after attempt 1 -> stops immediately without extra retry.
        val delays3 = mutableListOf<Long>()
        var upgraded = false
        var attempts3 = 0
        val sent3 = ChatPaymentController.deliverOfflineNoticeWithRetry(
            staggerDelayMs = ChatPaymentController.OFFLINE_NOTICE_BLE_STAGGER_MS,
            retryDelaysMs = ChatPaymentController.OFFLINE_NOTICE_RETRY_DELAYS_MS,
            shouldStop = { upgraded },
            deliverAttempt = {
                attempts3++
                upgraded = true
                true
            },
            delayFn = { delays3 += it }
        )
        assertEquals(1, sent3)
        assertEquals(1, attempts3)
        assertEquals(listOf(750L), delays3)
    }

    @Test
    fun offlinePendingNoticePromotesWhen0xB7CachesReceiptsEarlyAndSkipsWhenAlreadyUpgraded() {
        val witnessPriv = "73".repeat(32).hexToByteArray()
        val witnessPub = Schnorr.publicKeyXOnly(witnessPriv).toHexString()
        val unsigned = KaspaWitnessReceipt(
            version = 1,
            txId = txId,
            address = ownAddr.lowercase(),
            amountSompi = 200_000_000L,
            blueScore = 700_000_000L,
            witnessPubkey = witnessPub,
            sig = "00".repeat(64)
        )
        val sig = Schnorr.sign(KaspaWitnessReceiptCodec.canonicalDigest(unsigned), witnessPriv).toHexString()
        val verifiedReceipt = unsigned.copy(sig = sig)

        // Normal path (no cached receipts yet): returns emptyList (pendingOffline = true).
        val normal = ChatPaymentController.resolveOfflinePendingNoticeReceipts(
            txId = txId,
            recipientAddress = ownAddr,
            amountSompi = 200_000_000L
        )
        assertNotNull(normal)
        assertTrue(normal!!.isEmpty())

        // Fast 0xB7 caches verified recipient receipts BEFORE recordOutgoing / notifyVerifiedNearbyOfflinePending runs:
        // resolveOfflinePendingNoticeReceipts promotes immediately into upgraded witness notice and marks upgraded.
        ChatPaymentController.cacheVerifiedRecipientReceiptsForTx(txId, listOf(verifiedReceipt))
        val promoted = ChatPaymentController.resolveOfflinePendingNoticeReceipts(
            txId = txId,
            recipientAddress = ownAddr,
            amountSompi = 200_000_000L
        )
        assertEquals(listOf(verifiedReceipt), promoted)

        // Subsequent late pendingOffline call sees txId already upgraded -> returns null (skips without cancelling).
        assertNull(
            ChatPaymentController.resolveOfflinePendingNoticeReceipts(
                txId = txId,
                recipientAddress = ownAddr,
                amountSompi = 200_000_000L
            )
        )
    }
}
