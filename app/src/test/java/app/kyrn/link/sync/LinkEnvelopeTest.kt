package app.kyrn.link.sync

import app.kyrn.feed.FeedKeys
import app.kyrn.kaspa.KaspaWitnessEndpoint
import app.kyrn.kaspa.KaspaWitnessPolicy
import app.kyrn.kaspa.KaspaWitnessReceipt
import app.kyrn.kaspa.KaspaWitnessReceiptCodec
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.Schnorr
import app.kyrn.nostr.EphemeralEventSigner
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.PqKeys
import app.kyrn.nostr.PqPrekey
import app.kyrn.nostr.toHexString
import app.kyrn.protocol.KaspaHandoffPacket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkEnvelopeTest {
    private val nowSec = 1_750_000_000L

    private fun witnessKeyAndPolicy(): Pair<ByteArray, KaspaWitnessPolicy> {
        val priv = NostrKeyCrypto.generatePrivateKeyBytes()
        val pubHex = NostrKeyCrypto.derivePublicKeyBytes(priv).toHexString()
        val policy = KaspaWitnessPolicy(
            requiredQuorum = 1,
            witnesses = listOf(KaspaWitnessEndpoint("test-w", "https://witness.example", pubHex))
        )
        return priv to policy
    }

    private fun signWitnessReceipt(
        txId: String,
        priv: ByteArray,
        pubHex: String,
        amountSompi: Long = 100_000_000L
    ): KaspaWitnessReceipt {
        val addr = KaspaAddress.encode("kaspa", 0.toByte(), ByteArray(32) { 0x11 })
        val unsigned = KaspaWitnessReceipt(
            version = 1,
            txId = txId,
            address = addr,
            amountSompi = amountSompi,
            blueScore = 123_456L,
            witnessPubkey = pubHex,
            sig = "0".repeat(128)
        )
        val digest = KaspaWitnessReceiptCodec.canonicalDigest(unsigned)
        val sigHex = Schnorr.sign(digest, priv).toHexString()
        return unsigned.copy(sig = sigHex)
    }

    @Test
    fun acceptsValidGiftWrapAndRejectsBadP() {
        val sender = EphemeralEventSigner.generate()
        val recipient = EphemeralEventSigner.generate()
        try {
            val valid = sender.sign(
                NostrEvent(
                    pubkey = sender.pubkeyHex,
                    createdAt = nowSec.toInt(),
                    kind = NostrKind.GIFT_WRAP,
                    tags = listOf(listOf("p", recipient.pubkeyHex)),
                    content = "ciphertext-payload"
                )
            )
            val env = LinkEnvelope.fromGiftWrapJson(valid.toJsonString(), nowSec)
            val validator = LinkEnvelopeValidator()
            val res = validator.validate(env.toFrame(), nowSec)
            assertTrue(res is EnvelopeValidationResult.Accepted)
            val acc = res as EnvelopeValidationResult.Accepted
            assertEquals(EnvelopePriority.TIER_1, acc.envelope.priority)
            assertEquals(nowSec + LinkEnvelope.TTL_GIFT_WRAP_SEC, acc.envelope.expiresAtSec)

            val twoP = sender.sign(
                NostrEvent(
                    pubkey = sender.pubkeyHex,
                    createdAt = nowSec.toInt(),
                    kind = NostrKind.GIFT_WRAP,
                    tags = listOf(listOf("p", recipient.pubkeyHex), listOf("p", sender.pubkeyHex)),
                    content = "bad"
                )
            )
            val badEnv = LinkEnvelope.fromGiftWrapJson(twoP.toJsonString(), nowSec)
            assertTrue(validator.validate(badEnv.toFrame(), nowSec) is EnvelopeValidationResult.Rejected)
        } finally {
            sender.close()
            recipient.close()
        }
    }

    @Test
    fun acceptsValidPqPrekeyAndExposesAuthor() {
        val signer = EphemeralEventSigner.generate()
        try {
            val pk = PqKeys.publicKeyFor(ByteArray(32) { 0x42 }, NostrKeyCrypto.derivePublicKeyBytes(NostrKeyCrypto.generatePrivateKeyBytes()))
            val event = PqPrekey.build(signer, pk, nowSec.toInt())
            val env = LinkEnvelope.fromPqPrekeyJson(PqPrekey.toJson(event), signer.pubkeyHex, nowSec)
            val res = LinkEnvelopeValidator().validate(env.toFrame(), nowSec)
            assertTrue(res is EnvelopeValidationResult.Accepted)
            val acc = res as EnvelopeValidationResult.Accepted
            assertEquals(EnvelopePriority.TIER_0, acc.envelope.priority)
            val detail = acc.detail as EnvelopeDetail.PqPrekeyAccepted
            assertEquals(signer.pubkeyHex, detail.authorPubkeyHex)
            assertTrue(detail.prekey.publicKey.contentEquals(pk))
        } finally {
            signer.close()
        }
    }

    @Test
    fun acceptsNearbyBoardDeletionAndRejectsSecretKey() {
        val author = EphemeralEventSigner.generate()
        try {
            val validator = LinkEnvelopeValidator(ownPubkeyHex = author.pubkeyHex)
            val normal = author.sign(
                NostrEvent(
                    pubkey = author.pubkeyHex,
                    createdAt = nowSec.toInt(),
                    kind = NostrKind.TEXT_NOTE,
                    tags = emptyList(),
                    content = "hello nearby mesh"
                )
            )
            val nEnv = LinkEnvelope.fromNearbyEventJson(normal.toJsonString(), author.pubkeyHex, nowSec)
            val nRes = validator.validate(nEnv.toFrame(), nowSec) as EnvelopeValidationResult.Accepted
            assertEquals(EnvelopePriority.TIER_2, nRes.envelope.priority)
            assertEquals(nowSec + LinkEnvelope.TTL_NEARBY_POST_SEC, nRes.envelope.expiresAtSec)

            val board = author.sign(
                NostrEvent(
                    pubkey = author.pubkeyHex,
                    createdAt = nowSec.toInt(),
                    kind = NostrKind.TEXT_NOTE,
                    tags = listOf(listOf("t", "kyrn-board")),
                    content = "community notice"
                )
            )
            val bEnv = LinkEnvelope.fromNearbyEventJson(board.toJsonString(), author.pubkeyHex, nowSec, true)
            val bRes = validator.validate(bEnv.toFrame(), nowSec) as EnvelopeValidationResult.Accepted
            assertEquals(nowSec + LinkEnvelope.TTL_BOARD_OR_DELETION_SEC, bRes.envelope.expiresAtSec)
            assertTrue(bRes.envelope.isBoardPost)

            val del = author.sign(
                NostrEvent(
                    pubkey = author.pubkeyHex,
                    createdAt = nowSec.toInt(),
                    kind = NostrKind.DELETION,
                    tags = listOf(listOf("e", board.id)),
                    content = "removed"
                )
            )
            val dEnv = LinkEnvelope.fromNearbyEventJson(del.toJsonString(), author.pubkeyHex, nowSec, false, true)
            val dRes = validator.validate(dEnv.toFrame(), nowSec) as EnvelopeValidationResult.Accepted
            assertEquals(nowSec + LinkEnvelope.TTL_BOARD_OR_DELETION_SEC, dRes.envelope.expiresAtSec)
            assertTrue(dRes.envelope.isDeletion)

            val leaked = author.sign(
                NostrEvent(
                    pubkey = author.pubkeyHex,
                    createdAt = nowSec.toInt(),
                    kind = NostrKind.TEXT_NOTE,
                    tags = emptyList(),
                    content = "my key is ${FeedKeys.nsecOf("11".repeat(32))}"
                )
            )
            val lEnv = LinkEnvelope.fromNearbyEventJson(leaked.toJsonString(), author.pubkeyHex, nowSec)
            assertTrue(validator.validate(lEnv.toFrame(), nowSec) is EnvelopeValidationResult.Rejected)
        } finally {
            author.close()
        }
    }

    @Test
    fun validatesKaspaHandoffAndWitnessReceipt() {
        val (wPriv, policy) = witnessKeyAndPolicy()
        val wPubHex = policy.witnesses.first().pubkeyHex
        val txId = "ab".repeat(32)
        val handoff = KaspaHandoffPacket.Handoff(txId, """{"version":0}""".toByteArray(Charsets.UTF_8))
        val hEnv = LinkEnvelope.fromKaspaHandoff(handoff, nowSec)!!
        val validator = LinkEnvelopeValidator(witnessPolicy = policy)
        val hRes = validator.validate(hEnv.toFrame(), nowSec) as EnvelopeValidationResult.Accepted
        assertEquals(EnvelopePriority.TIER_0, hRes.envelope.priority)

        val receipt = signWitnessReceipt(txId, wPriv, wPubHex)
        val receiptsJson = KaspaWitnessReceiptCodec.encodeReceiptsTagJson(listOf(receipt))!!
        val resultPkt = KaspaHandoffPacket.Result(txId, true, "accepted", receiptsJson)
        val rEnv = LinkEnvelope.fromKaspaResult(resultPkt, nowSec)!!
        val rRes = validator.validate(rEnv.toFrame(), nowSec) as EnvelopeValidationResult.Accepted
        assertEquals(1, (rRes.detail as EnvelopeDetail.KaspaResult).verifiedReceipts.size)

        val (otherPriv, otherPolicy) = witnessKeyAndPolicy()
        val badReceipt = signWitnessReceipt(txId, otherPriv, otherPolicy.witnesses.first().pubkeyHex)
        val badJson = KaspaWitnessReceiptCodec.encodeReceiptsTagJson(listOf(badReceipt))!!
        val badResult = KaspaHandoffPacket.Result(txId, true, "bad", badJson)
        val badEnv = LinkEnvelope.fromKaspaResult(badResult, nowSec)!!
        assertTrue(validator.validate(badEnv.toFrame(), nowSec) is EnvelopeValidationResult.Rejected)

        val mixedJson = receiptsJson.dropLast(1) + ",{\"bad\":1}]"
        val mixedResult = KaspaHandoffPacket.Result(txId, true, "mixed", mixedJson)
        val mixedEnv = LinkEnvelope.fromKaspaResult(mixedResult, nowSec)!!
        assertTrue(validator.validate(mixedEnv.toFrame(), nowSec) is EnvelopeValidationResult.Rejected)

        val unknownSub = byteArrayOf(0x09, 0x01, 0x02)
        val unknownId = LinkEnvelope.computeEnvelopeId(LinkEnvelope.ENV_KASPA_HANDOFF_OR_RECEIPT, unknownSub)
        val unknownFrame = LinkFrame.Envelope(LinkEnvelope.ENV_KASPA_HANDOFF_OR_RECEIPT, unknownId, nowSec, unknownSub)
        assertTrue(validator.validate(unknownFrame, nowSec) is EnvelopeValidationResult.Rejected)
    }

    @Test
    fun skipsReservedAndRejectsTamperedId() {
        val validator = LinkEnvelopeValidator()
        for (type in listOf(0x05u, 0x06u, 0x07u, 0x99u)) {
            val t = type.toUByte()
            val body = byteArrayOf(1, 2, 3)
            val id = LinkEnvelope.computeEnvelopeId(t, body)
            val frame = LinkFrame.Envelope(t, id, nowSec, body)
            val res = validator.validate(frame, nowSec)
            assertEquals(EnvelopeValidationResult.SkipReserved(t), res)
        }

        val body = byteArrayOf(1, 2, 3)
        val badId = ByteArray(32) { 0xEE.toByte() }
        val badFrame = LinkFrame.Envelope(LinkEnvelope.ENV_RESERVED_EVM_HANDOFF, badId, nowSec, body)
        assertTrue(validator.validate(badFrame, nowSec) is EnvelopeValidationResult.Rejected)

        val zId = LinkEnvelope.computeEnvelopeId(0x00u, body)
        assertTrue(validator.validate(0x00u, zId, nowSec, body, nowSec) is EnvelopeValidationResult.Rejected)
    }
}
