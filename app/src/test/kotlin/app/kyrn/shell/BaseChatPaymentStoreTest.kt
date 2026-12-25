package app.kyrn.shell

import app.kyrn.base.BaseChatPaymentTagPayload
import app.kyrn.base.BasePaymentRecord
import app.kyrn.base.BasePaymentStatus
import app.kyrn.base.BaseSendKind
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

class BaseChatPaymentStoreTest {
    private companion object {
        const val ADDR_A = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val RECIPIENT = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        const val RAW_TX = "0x02f86b"
        const val NOW_MS = 2_000_000L
        val OWNER: String = "cd".repeat(32)
        val OTHER_OWNER: String = "ef".repeat(32)
        val PEER: String = "ab".repeat(32)
        val GAS_LIMIT_USDC: BigInteger = BigInteger.valueOf(72_000L)
        val GAS_LIMIT_ETH: BigInteger = BigInteger.valueOf(21_000L)
        val MAX_FEE_GAS: BigInteger = BigInteger.valueOf(11_000_000L)
        val PRIORITY_GAS: BigInteger = BigInteger.valueOf(1_000_000L)
        val L1_CEILING: BigInteger = BigInteger.valueOf(1_000_000_000_000L)
    }

    private fun hashOf(n: Int): String = "0x" + n.toString(16).padStart(64, '0')

    private fun record(
        txHash: String = hashOf(170),
        asset: AssetId = AssetId.USDC_BASE,
        amountUnits: BigInteger = BigInteger.valueOf(5_000_000L),
        createdAtMs: Long = NOW_MS - 120_000L
    ): BasePaymentRecord {
        val gasLimit = if (asset == AssetId.ETH_BASE) GAS_LIMIT_ETH else GAS_LIMIT_USDC
        val maxFeeWei = gasLimit.multiply(MAX_FEE_GAS).add(L1_CEILING)
        return BasePaymentRecord(
            txHash = txHash,
            asset = asset,
            kind = BaseSendKind.CHAT_PAY,
            nonce = BigInteger.ZERO,
            rawTxHex = RAW_TX,
            fromAddr = ADDR_A,
            toAddr = RECIPIENT,
            amountUnits = amountUnits,
            gasLimit = gasLimit,
            maxFeePerGas = MAX_FEE_GAS,
            maxPriorityFeePerGas = PRIORITY_GAS,
            l1FeeCeilingWei = L1_CEILING,
            maxFeeWei = maxFeeWei,
            status = BasePaymentStatus.PENDING,
            createdAtMs = createdAtMs,
            everBroadcast = true
        )
    }

    private fun entry(
        txHash: String,
        timestampMs: Long = 1L,
        outgoing: Boolean = false,
        noticeSent: Boolean = false,
        owner: String = OWNER,
        asset: String = "usdc_base",
        amountUnits: String = "5000000"
    ): BaseChatPaymentEntry = BaseChatPaymentEntry(
        txHash = txHash,
        peerPubkey = PEER,
        outgoing = outgoing,
        asset = asset,
        amountUnits = amountUnits,
        address = RECIPIENT,
        timestampMs = timestampMs,
        ownerPubkey = owner,
        noticeSent = noticeSent,
        verified = false
    )

    @Test
    fun recordOutgoingOnEmptyListNormalizesAndCopiesFields() {
        val rec = record()
        val out = BaseChatPaymentStore.recordOutgoingInList(
            emptyList(),
            "  ${OWNER.uppercase()}  ",
            PEER.uppercase(),
            rec
        )
        assertEquals(1, out.size)
        val e = out[0]
        assertTrue(e.outgoing)
        assertEquals(rec.txHash, e.txHash)
        assertEquals(PEER, e.peerPubkey)
        assertEquals(OWNER, e.ownerPubkey)
        assertEquals("usdc_base", e.asset)
        assertEquals(rec.amountUnits.toString(), e.amountUnits)
        assertEquals(rec.toAddr, e.address)
        assertEquals(rec.createdAtMs, e.timestampMs)
        assertFalse(e.noticeSent)
        assertFalse(e.verified)
        assertTrue(e.isWellFormed())
        assertEquals(rec.amount, e.amountOrNull())
    }

    @Test
    fun sameRecordTwiceForSameOwnerStaysOneEntry() {
        val rec = record()
        val once = BaseChatPaymentStore.recordOutgoingInList(emptyList(), OWNER, PEER, rec)
        val twice = BaseChatPaymentStore.recordOutgoingInList(once, OWNER, PEER, rec)
        assertEquals(1, twice.size)
    }

    @Test
    fun sameRecordForDifferentOwnerAddsSecondEntry() {
        val rec = record()
        val first = BaseChatPaymentStore.recordOutgoingInList(emptyList(), OWNER, PEER, rec)
        val second = BaseChatPaymentStore.recordOutgoingInList(first, OTHER_OWNER, PEER, rec)
        assertEquals(2, second.size)
        assertEquals(OWNER, second[0].safeOwner())
        assertEquals(OTHER_OWNER, second[1].safeOwner())
    }

    @Test
    fun blankOwnerOrBlankPeerReturnsListUnchanged() {
        val list = listOf(entry(hashOf(1), timestampMs = 5L))
        val rec = record()
        assertSame(list, BaseChatPaymentStore.recordOutgoingInList(list, "   ", PEER, rec))
        assertSame(list, BaseChatPaymentStore.recordOutgoingInList(list, OWNER, "", rec))
        assertSame(list, BaseChatPaymentStore.recordOutgoingInList(list, OWNER, "  ", rec))
    }

    @Test
    fun ethRecordGetsEthBaseAsset() {
        val rec = record(
            asset = AssetId.ETH_BASE,
            amountUnits = BigInteger("500000000000000")
        )
        val out = BaseChatPaymentStore.recordOutgoingInList(emptyList(), OWNER, PEER, rec)
        assertEquals(1, out.size)
        assertEquals("eth_base", out[0].asset)
        assertEquals(rec.amount, out[0].amountOrNull())
    }

    @Test
    fun pruneDropsOldestWhenOverMax() {
        val list = (1..4).map { entry(hashOf(it), timestampMs = it.toLong()) }
        val pruned = BaseChatPaymentStore.pruneEntries(list, 3)
        assertEquals(3, pruned.size)
        assertFalse(pruned.any { it.txHash == hashOf(1) })
        assertEquals(listOf(hashOf(2), hashOf(3), hashOf(4)), pruned.map { it.txHash })
    }

    @Test
    fun pruneKeepsOwedOutgoingEntryAndDropsSentNoticeFirst() {
        val owed = entry(hashOf(1), timestampMs = 1L, outgoing = true, noticeSent = false)
        val sent = entry(hashOf(2), timestampMs = 2L, outgoing = true, noticeSent = true)
        val incoming3 = entry(hashOf(3), timestampMs = 3L).copy(verified = true)
        val incoming4 = entry(hashOf(4), timestampMs = 4L).copy(verified = true)
        val pruned = BaseChatPaymentStore.pruneEntries(listOf(owed, sent, incoming3, incoming4), 3)
        assertEquals(3, pruned.size)
        assertTrue(pruned.any { it.txHash == hashOf(1) })
        assertFalse(pruned.any { it.txHash == hashOf(2) })
        assertEquals(listOf(hashOf(1), hashOf(3), hashOf(4)), pruned.map { it.txHash })
    }

    @Test
    fun blankEntryOwnerNeverMatches() {
        val e = entry(hashOf(1), owner = "")
        assertFalse(e.matchesOwner(OWNER))
        assertFalse(e.matchesOwner(""))
        assertFalse(e.matchesOwner(null))
    }

    @Test
    fun nullOrBlankExpectedNeverMatches() {
        val e = entry(hashOf(1), owner = OWNER)
        assertFalse(e.matchesOwner(null))
        assertFalse(e.matchesOwner(""))
        assertFalse(e.matchesOwner("   "))
    }

    @Test
    fun ownerMatchIsCaseInsensitive() {
        val e = entry(hashOf(1), owner = OWNER.uppercase())
        assertTrue(e.matchesOwner(OWNER))
        assertTrue(e.matchesOwner(OWNER.uppercase()))
        assertFalse(e.matchesOwner(OTHER_OWNER))
    }

    @Test
    fun amountOrNullNullForKasAsset() {
        assertNull(entry(hashOf(1), asset = "kas").amountOrNull())
    }

    @Test
    fun amountOrNullNullForZeroUnits() {
        assertNull(entry(hashOf(1), asset = "usdc_base", amountUnits = "0").amountOrNull())
    }

    @Test
    fun amountOrNullNullForUnknownAssetOrBadNumber() {
        assertNull(entry(hashOf(1), asset = "abc").amountOrNull())
        assertNull(entry(hashOf(1), asset = "usdc_base", amountUnits = "abc").amountOrNull())
    }

    @Test
    fun amountOrNullReturnsTaggedAmountWhenValid() {
        val e = entry(hashOf(1), asset = "usdc_base", amountUnits = "5000000")
        assertEquals(AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(5_000_000L)), e.amountOrNull())
    }

    @Test
    fun gsonRoundTripKeepsEntryEqual() {
        val e = entry(hashOf(7), timestampMs = 42L, outgoing = true, noticeSent = true)
        val json = Gson().toJson(e)
        assertEquals(e, Gson().fromJson(json, BaseChatPaymentEntry::class.java))
    }

    @Test
    fun oldJsonWithoutNewFieldsDefaultsToSafeValues() {
        val json = """{"txHash":"${hashOf(9)}","peerPubkey":"$PEER","outgoing":true,""" +
            """"asset":"usdc_base","amountUnits":"5000000","address":"$RECIPIENT","timestampMs":10}"""
        val e = Gson().fromJson(json, BaseChatPaymentEntry::class.java)
        assertFalse(e.noticeSent)
        assertFalse(e.verified)
        assertEquals("", e.safeOwner())
        assertFalse(e.matchesOwner(OWNER))
    }

    @Test
    fun jsonMissingTxHashIsNotWellFormed() {
        val json = """{"peerPubkey":"$PEER","outgoing":false,"asset":"usdc_base",""" +
            """"amountUnits":"5000000","address":"$RECIPIENT","timestampMs":1}"""
        val e = Gson().fromJson(json, BaseChatPaymentEntry::class.java)
        assertFalse(e.isWellFormed())
    }

    private val inSig: String = "0x" + "11".repeat(64) + "1b"

    private fun incomingPayload(
        txId: String = hashOf(1),
        asset: AssetId = AssetId.USDC_BASE,
        units: Long = 5_000_000L
    ): BaseChatPaymentTagPayload = BaseChatPaymentTagPayload(
        txId = txId,
        asset = asset,
        amountUnits = BigInteger.valueOf(units),
        baseAddress = RECIPIENT,
        evmFrom = ADDR_A,
        evmSig = inSig
    )

    private fun recordIncoming(
        list: List<BaseChatPaymentEntry>,
        payload: BaseChatPaymentTagPayload = incomingPayload(),
        owner: String = OWNER,
        messageId: String = "msg-1"
    ): List<BaseChatPaymentEntry> =
        BaseChatPaymentStore.recordIncomingInList(list, owner, PEER, payload, messageId, 10L)

    @Test
    fun recordIncomingStoresOneUncheckedEntry() {
        val out = recordIncoming(emptyList())
        assertEquals(1, out.size)
        val e = out[0]
        assertFalse(e.outgoing)
        assertFalse(e.verified)
        assertFalse(e.refuted)
        assertEquals(hashOf(1), e.txHash)
        assertEquals(OWNER, e.ownerPubkey)
        assertEquals("msg-1", e.messageId)
        assertEquals(ADDR_A, e.evmFrom)
        assertEquals(inSig, e.evmSig)
    }

    @Test
    fun strangerNoticeFirstDoesNotHideTheContactsNoticeForTheSameTx() {
        val stranger = "99".repeat(32)
        val afterStranger = BaseChatPaymentStore.recordIncomingInList(
            emptyList(), OWNER, stranger, incomingPayload(), "msg-stranger", 10L
        )
        val afterContact = BaseChatPaymentStore.recordIncomingInList(
            afterStranger, OWNER, PEER, incomingPayload(), "msg-contact", 11L
        )
        assertEquals(2, afterContact.size)
        val contactEntry = afterContact.single { it.peerPubkey == PEER }
        assertEquals("msg-contact", contactEntry.messageId)

        val checked = BaseChatPaymentStore.markIncomingCheckedInList(afterContact, OWNER, hashOf(1), PEER, verified = true)
        assertTrue(checked.single { it.peerPubkey == PEER }.verified)
        val strangerEntry = checked.single { it.peerPubkey == stranger }
        assertFalse(strangerEntry.verified)
        assertFalse(strangerEntry.refuted)

        assertSame(checked, BaseChatPaymentStore.recordIncomingInList(checked, OWNER, PEER, incomingPayload(), "msg-contact", 12L))
        assertSame(checked, BaseChatPaymentStore.recordIncomingInList(checked, OWNER, stranger, incomingPayload(), "msg-stranger", 12L))
    }

    @Test
    fun checkResultForOneSenderLeavesAnotherSendersEntryAlone() {
        val stranger = "99".repeat(32)
        val list = BaseChatPaymentStore.recordIncomingInList(
            recordIncoming(emptyList()), OWNER, stranger, incomingPayload(), "msg-stranger", 11L
        )
        val out = BaseChatPaymentStore.markIncomingCheckedInList(list, OWNER, hashOf(1), stranger, verified = false)
        assertTrue(out.single { it.peerPubkey == stranger }.refuted)
        assertSame(list.single { it.peerPubkey == PEER }, out.single { it.peerPubkey == PEER })
    }

    @Test
    fun strangersUncheckedEntriesAreDroppedBeforeAContactsUncheckedEntry() {
        val contactEntry = entry(hashOf(1), timestampMs = 1L)
        val strangers = (2..5).map { n ->
            entry(hashOf(n), timestampMs = 9_000_000L + n).copy(peerPubkey = "9$n".repeat(32), fromStranger = true)
        }
        val out = BaseChatPaymentStore.pruneEntries(listOf(contactEntry) + strangers, maxTotal = 3)
        assertEquals(3, out.size)
        assertTrue(out.contains(contactEntry))
        assertFalse(out.any { it.txHash == hashOf(2) || it.txHash == hashOf(3) })
    }

    @Test
    fun aContactsUncheckedEntryIsDroppedBeforeAVerifiedOne() {
        val unchecked = entry(hashOf(1), timestampMs = 5L)
        val verified = entry(hashOf(2), timestampMs = 1L).copy(verified = true)
        val out = BaseChatPaymentStore.pruneEntries(listOf(unchecked, verified), maxTotal = 1)
        assertEquals(listOf(verified), out)
    }

    @Test
    fun receivedTimeInTheFutureIsClampedToReceiveTime() {
        val out = BaseChatPaymentStore.recordIncomingInList(
            emptyList(), OWNER, PEER, incomingPayload(), "msg-1", timestampMs = 9_999_999L,
            fromStranger = true, receivedAtMs = 5_000L
        )
        assertEquals(5_000L, out.single().timestampMs)
        assertTrue(out.single().fromStranger)
    }

    @Test
    fun receivedTimeInThePastIsKept() {
        val out = BaseChatPaymentStore.recordIncomingInList(
            emptyList(), OWNER, PEER, incomingPayload(), "msg-1", timestampMs = 4_000L, receivedAtMs = 5_000L
        )
        assertEquals(4_000L, out.single().timestampMs)
        assertFalse(out.single().fromStranger)
    }

    @Test
    fun recordIncomingSameTxTwiceForSameOwnerReturnsSameList() {
        val once = recordIncoming(emptyList())
        val twice = recordIncoming(once, messageId = "msg-2")
        assertSame(once, twice)
    }

    @Test
    fun recordIncomingTipNoticeLeavesListUnchanged() {
        val list = listOf(entry(hashOf(5), timestampMs = 5L))
        val tip = incomingPayload(txId = hashOf(2)).copy(isTipNotice = true)
        assertSame(list, recordIncoming(list, payload = tip))
    }

    @Test
    fun recordIncomingBlankMessageIdLeavesListUnchanged() {
        val list = listOf(entry(hashOf(5), timestampMs = 5L))
        assertSame(list, recordIncoming(list, messageId = "   "))
    }

    @Test
    fun incomingPayloadRoundTripKeepsFields() {
        val original = incomingPayload(txId = hashOf(3), units = 1_234_567L)
        val e = recordIncoming(emptyList(), payload = original)[0]
        val back = e.incomingPayload() ?: error("incoming entry should give its payload")
        assertEquals(original.txId, back.txId)
        assertEquals(original.asset, back.asset)
        assertEquals(original.amountUnits, back.amountUnits)
        assertEquals(original.baseAddress, back.baseAddress)
        assertEquals(original.evmFrom, back.evmFrom)
        assertEquals(original.evmSig, back.evmSig)
    }

    @Test
    fun outgoingEntryHasNoIncomingPayload() {
        val e = entry(hashOf(1), outgoing = true).copy(evmFrom = ADDR_A, evmSig = inSig)
        assertNull(e.incomingPayload())
    }

    @Test
    fun markVerifiedSetsVerifiedAndClearsRefuted() {
        val list = recordIncoming(emptyList())
        val refuted = BaseChatPaymentStore.markIncomingCheckedInList(list, OWNER, hashOf(1), PEER, verified = false)
        val out = BaseChatPaymentStore.markIncomingCheckedInList(refuted, OWNER, hashOf(1), PEER, verified = true)
        assertTrue(out[0].verified)
        assertFalse(out[0].refuted)
    }

    @Test
    fun markNotVerifiedSetsRefuted() {
        val list = recordIncoming(emptyList())
        val out = BaseChatPaymentStore.markIncomingCheckedInList(list, OWNER, hashOf(1), PEER, verified = false)
        assertTrue(out[0].refuted)
        assertFalse(out[0].verified)
    }

    @Test
    fun verifiedEntryIsNotChangedByNotVerified() {
        val list = recordIncoming(emptyList())
        val verified = BaseChatPaymentStore.markIncomingCheckedInList(list, OWNER, hashOf(1), PEER, verified = true)
        val out = BaseChatPaymentStore.markIncomingCheckedInList(verified, OWNER, hashOf(1), PEER, verified = false)
        assertTrue(out[0].verified)
        assertFalse(out[0].refuted)
    }

    @Test
    fun markLeavesOtherOwnerUntouched() {
        val mine = recordIncoming(emptyList(), owner = OWNER)
        val both = recordIncoming(mine, owner = OTHER_OWNER)
        val out = BaseChatPaymentStore.markIncomingCheckedInList(both, OWNER, hashOf(1), PEER, verified = false)
        assertTrue(out[0].refuted)
        assertSame(both[1], out[1])
    }

    @Test
    fun perPeerCapKeepsTwentyAndDropsOldestUnchecked() {
        val list = (1..21).map { entry(hashOf(it), timestampMs = it.toLong()) }
        val pruned = BaseChatPaymentStore.pruneEntries(list)
        assertEquals(20, pruned.size)
        assertFalse(pruned.any { it.txHash == hashOf(1) })
        assertEquals(hashOf(21), pruned.last().txHash)
    }

    @Test
    fun perPeerCapKeepsVerifiedOldEntryOverNewerUnchecked() {
        val list = (1..21).map { n ->
            val e = entry(hashOf(n), timestampMs = n.toLong())
            if (n == 1) e.copy(verified = true) else e
        }
        val pruned = BaseChatPaymentStore.pruneEntries(list)
        assertEquals(20, pruned.size)
        assertTrue(pruned.any { it.txHash == hashOf(1) })
        assertFalse(pruned.any { it.txHash == hashOf(2) })
    }

    @Test
    fun totalCapDropsUncheckedIncomingBeforeSentWithNoticeSent() {
        val sentA = entry(hashOf(1), timestampMs = 1L, outgoing = true, noticeSent = true)
        val incoming2 = entry(hashOf(2), timestampMs = 2L)
        val sentB = entry(hashOf(3), timestampMs = 3L, outgoing = true, noticeSent = true)
        val incoming4 = entry(hashOf(4), timestampMs = 4L)
        val pruned = BaseChatPaymentStore.pruneEntries(listOf(sentA, incoming2, sentB, incoming4), maxTotal = 3)
        assertEquals(listOf(hashOf(1), hashOf(3), hashOf(4)), pruned.map { it.txHash })
    }

    @Test
    fun perPeerCapAdmitsTwentyFirstPaymentFromKnownContactWithTwentyVerified() {
        val verified = (1..20).map { n -> entry(hashOf(n), timestampMs = n.toLong()).copy(verified = true) }
        val payment21 = entry(hashOf(21), timestampMs = 21L)
        val pruned = BaseChatPaymentStore.pruneEntries(verified + payment21)
        assertEquals(20, pruned.size)
        assertTrue(pruned.any { it.txHash == hashOf(21) })
        assertFalse(pruned.any { it.txHash == hashOf(1) })
    }

    @Test
    fun totalCapAdmitsNewContactPaymentWhenFullOfVerifiedAndSentEntries() {
        val history = (1..200).map { n ->
            entry(hashOf(n), timestampMs = n.toLong(), outgoing = n % 2 == 0, noticeSent = true)
                .copy(verified = n % 2 != 0, peerPubkey = "%064x".format(n + 1000))
        }
        val payment201 = entry(hashOf(201), timestampMs = 201L)
        val pruned = BaseChatPaymentStore.pruneEntries(history + payment201, maxTotal = 200)
        assertEquals(200, pruned.size)
        assertTrue(pruned.any { it.txHash == hashOf(201) })
        assertFalse(pruned.any { it.txHash == hashOf(1) })
    }

    @Test
    fun totalCapStillDropsStrangerEntryWhenFullOfVerifiedEntries() {
        val history = (1..5).map { n -> entry(hashOf(n), timestampMs = n.toLong()).copy(verified = true) }
        val stranger = entry(hashOf(6), timestampMs = 6L).copy(peerPubkey = "99".repeat(32), fromStranger = true)
        val pruned = BaseChatPaymentStore.pruneEntries(history + stranger, maxTotal = 5)
        assertEquals(5, pruned.size)
        assertFalse(pruned.any { it.txHash == hashOf(6) })
    }

    @Test
    fun oldIncomingJsonWithoutNewFieldsParsesWithSafeDefaults() {
        val json = """{"txHash":"${hashOf(9)}","peerPubkey":"$PEER","outgoing":false,""" +
            """"asset":"usdc_base","amountUnits":"5000000","address":"$RECIPIENT","timestampMs":10}"""
        val e = Gson().fromJson(json, BaseChatPaymentEntry::class.java)
        assertFalse(e.refuted)
        assertNull(e.safeMessageId())
    }

    @Test
    fun baseChatPaymentInboxInputsShowsCoinPreviewsAndOnlyMarksVerifiedAsReceived() {
        val sent = entry(hashOf(10), timestampMs = 100L, outgoing = true, noticeSent = true)
        val unchecked = entry(hashOf(11), timestampMs = 200L, outgoing = false)
        val otherWallet = entry(hashOf(12), timestampMs = 250L, outgoing = false).copy(
            asset = AssetId.ETH_BASE.wireId,
            amountUnits = "1000000000000000",
            address = "0x1111111111111111111111111111111111111111"
        )
        val verified = entry(hashOf(13), timestampMs = 300L, outgoing = false).copy(verified = true)
        val inputs = baseChatPaymentInboxInputs(
            ownerPubkey = OWNER,
            entries = listOf(sent, unchecked, otherWallet, verified),
            livePaymentsByTxHash = emptyMap(),
            ownBaseAddress = RECIPIENT
        )
        val msgs = inputs.single().messages
        assertEquals(4, msgs.size)
        assertTrue(msgs[0].fromMe && msgs[0].text.startsWith("You sent") && msgs[0].text.contains("USDC"))
        assertEquals("USDC · not yet checked", msgs[1].text)
        assertFalse(msgs[1].text.contains("\$KAS"))
        assertEquals("ETH · sent to another wallet", msgs[2].text)
        assertFalse(msgs[2].text.contains("\$KAS"))
        assertTrue(!msgs[3].fromMe && msgs[3].text.startsWith("Received") && msgs[3].text.contains("USDC"))
    }
}
