package app.kyrn.link.sync

import app.kyrn.feed.FeedKeys
import app.kyrn.feed.PostFilter
import app.kyrn.kaspa.KaspaWitnessPolicy
import app.kyrn.kaspa.KaspaWitnessReceipt
import app.kyrn.kaspa.KaspaWitnessReceiptCodec
import app.kyrn.kaspa.KaspaWitnessVerifier
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.NostrWireModel
import app.kyrn.nostr.PqPrekey
import app.kyrn.nostr.toHexString
import app.kyrn.protocol.KaspaHandoffPacket
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

enum class EnvelopePriority(val tier: Int) {
    TIER_0(0),
    TIER_1(1),
    TIER_2(2);

    companion object {
        fun fromTier(tier: Int): EnvelopePriority? = entries.firstOrNull { it.tier == tier }
    }
}

class StoredEnvelope(
    val envType: UByte,
    envId: ByteArray,
    val priority: EnvelopePriority,
    val createdAtSec: Long,
    val expiresAtSec: Long,
    body: ByteArray,
    val authorPubkeyHex: String? = null,
    val isBoardPost: Boolean = false,
    val isDeletion: Boolean = false,
    val targetPeerId: String? = null,
    val noReGossip: Boolean = false
) {
    private val _envId: ByteArray
    private val _body: ByteArray

    init {
        require(envId.size == LinkEnvelope.ENV_ID_BYTES) { "envId must be 32 bytes" }
        require(body.size in 1..LinkEnvelope.MAX_BODY_BYTES) { "envelope body size out of range" }
        require(createdAtSec >= 0L) { "createdAtSec must be >= 0" }
        _envId = envId.copyOf()
        _body = body.copyOf()
    }

    val envId: ByteArray
        get() = _envId.copyOf()

    val envIdHex: String = _envId.toHexString()

    val body: ByteArray
        get() = _body.copyOf()

    val bodySize: Int
        get() = _body.size

    fun toFrame(): LinkFrame.Envelope = LinkFrame.Envelope(
        envType = envType,
        envId = _envId,
        createdAtSec = createdAtSec,
        body = _body
    )

    fun withRouting(targetPeerId: String? = this.targetPeerId, noReGossip: Boolean = this.noReGossip): StoredEnvelope =
        StoredEnvelope(
            envType = envType,
            envId = _envId,
            priority = priority,
            createdAtSec = createdAtSec,
            expiresAtSec = expiresAtSec,
            body = _body,
            authorPubkeyHex = authorPubkeyHex,
            isBoardPost = isBoardPost,
            isDeletion = isDeletion,
            targetPeerId = targetPeerId,
            noReGossip = noReGossip
        )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StoredEnvelope) return false
        return envType == other.envType &&
            priority == other.priority &&
            createdAtSec == other.createdAtSec &&
            expiresAtSec == other.expiresAtSec &&
            authorPubkeyHex == other.authorPubkeyHex &&
            isBoardPost == other.isBoardPost &&
            isDeletion == other.isDeletion &&
            _envId.contentEquals(other._envId) &&
            _body.contentEquals(other._body)
    }

    override fun hashCode(): Int {
        var h = envType.hashCode()
        h = 31 * h + _envId.contentHashCode()
        h = 31 * h + priority.hashCode()
        h = 31 * h + createdAtSec.hashCode()
        h = 31 * h + expiresAtSec.hashCode()
        h = 31 * h + (authorPubkeyHex?.hashCode() ?: 0)
        h = 31 * h + isBoardPost.hashCode()
        h = 31 * h + isDeletion.hashCode()
        h = 31 * h + _body.contentHashCode()
        return h
    }

    override fun toString(): String =
        "StoredEnvelope(type=$envType, priority=$priority, bytes=${_body.size})"
}

sealed class EnvelopeDetail {
    data class GiftWrap(val event: NostrEvent, val recipientPubkeyHex: String) : EnvelopeDetail()

    data class PqPrekeyAccepted(
        val authorPubkeyHex: String,
        val prekey: PqPrekey.Result.Accepted
    ) : EnvelopeDetail()

    data class NearbyPost(
        val event: NostrEvent,
        val isBoard: Boolean,
        val isDeletion: Boolean
    ) : EnvelopeDetail()

    data class KaspaHandoff(val handoff: KaspaHandoffPacket.Handoff) : EnvelopeDetail()

    data class KaspaResult(
        val result: KaspaHandoffPacket.Result,
        val verifiedReceipts: List<KaspaWitnessReceipt>
    ) : EnvelopeDetail()

    data class PlayEphemeral(val envelope: app.kyrn.play.core.GameEnvelope) : EnvelopeDetail()
}

sealed class EnvelopeValidationResult {
    data class Accepted(
        val envelope: StoredEnvelope,
        val detail: EnvelopeDetail
    ) : EnvelopeValidationResult()

    data class SkipReserved(val envType: UByte) : EnvelopeValidationResult()

    data class Rejected(val reason: String) : EnvelopeValidationResult()
}

object LinkEnvelope {
    const val ENV_GIFT_WRAP_1059: UByte = 0x01u
    const val ENV_PQ_PREKEY_30078: UByte = 0x02u
    const val ENV_NEARBY_POST_KIND1: UByte = 0x03u
    const val ENV_KASPA_HANDOFF_OR_RECEIPT: UByte = 0x04u
    const val ENV_PLAY_EPHEMERAL_05: UByte = 0x05u
    const val ENV_RESERVED_MEDIA_BLOB: UByte = 0x06u

    const val KASPA_SUB_HANDOFF: UByte = 0x01u
    const val KASPA_SUB_RESULT: UByte = 0x02u

    const val ENV_ID_BYTES = 32
    const val MAX_BODY_BYTES = 32_768
    const val MAX_PLAY_EPHEMERAL_BODY_BYTES = app.kyrn.play.core.GameWireCodec.MAX_GAME_PAYLOAD_BYTES
    const val BOARD_TAG_VALUE = "kyrn-board"

    const val TTL_GIFT_WRAP_SEC = 72L * 3600L
    const val TTL_PQ_PREKEY_SEC = 7L * 24L * 3600L
    const val TTL_NEARBY_POST_SEC = 24L * 3600L
    const val TTL_BOARD_OR_DELETION_SEC = 7L * 24L * 3600L
    const val TTL_KASPA_SEC = 24L * 3600L
    const val TTL_PLAY_EPHEMERAL_SEC = 900L

    fun computeEnvelopeId(envType: UByte, body: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(envType.toByte())
        md.update(body)
        return md.digest()
    }

    fun fromGiftWrapJson(
        json: String,
        createdAtSec: Long,
        targetPeerId: String? = null,
        noReGossip: Boolean = false
    ): StoredEnvelope {
        val body = json.toByteArray(Charsets.UTF_8)
        return StoredEnvelope(
            envType = ENV_GIFT_WRAP_1059,
            envId = computeEnvelopeId(ENV_GIFT_WRAP_1059, body),
            priority = EnvelopePriority.TIER_1,
            createdAtSec = createdAtSec,
            expiresAtSec = addSaturating(createdAtSec, TTL_GIFT_WRAP_SEC),
            body = body,
            targetPeerId = targetPeerId,
            noReGossip = noReGossip
        )
    }

    fun fromPqPrekeyJson(json: String, authorPubkeyHex: String, createdAtSec: Long): StoredEnvelope {
        val body = json.toByteArray(Charsets.UTF_8)
        return StoredEnvelope(
            envType = ENV_PQ_PREKEY_30078,
            envId = computeEnvelopeId(ENV_PQ_PREKEY_30078, body),
            priority = EnvelopePriority.TIER_0,
            createdAtSec = createdAtSec,
            expiresAtSec = addSaturating(createdAtSec, TTL_PQ_PREKEY_SEC),
            body = body,
            authorPubkeyHex = authorPubkeyHex.lowercase()
        )
    }

    fun fromNearbyEventJson(
        json: String,
        authorPubkeyHex: String,
        createdAtSec: Long,
        isBoardPost: Boolean = false,
        isDeletion: Boolean = false,
        ttlSec: Long? = null
    ): StoredEnvelope {
        val body = json.toByteArray(Charsets.UTF_8)
        val ttl = ttlSec?.coerceAtLeast(1L)
            ?: if (isBoardPost || isDeletion) TTL_BOARD_OR_DELETION_SEC else TTL_NEARBY_POST_SEC
        return StoredEnvelope(
            envType = ENV_NEARBY_POST_KIND1,
            envId = computeEnvelopeId(ENV_NEARBY_POST_KIND1, body),
            priority = EnvelopePriority.TIER_2,
            createdAtSec = createdAtSec,
            expiresAtSec = addSaturating(createdAtSec, ttl),
            body = body,
            authorPubkeyHex = authorPubkeyHex.lowercase(),
            isBoardPost = isBoardPost,
            isDeletion = isDeletion
        )
    }

    fun fromKaspaHandoff(
        handoff: KaspaHandoffPacket.Handoff,
        createdAtSec: Long,
        targetPeerId: String? = null,
        noReGossip: Boolean = false
    ): StoredEnvelope? {
        val encoded = handoff.encode() ?: return null
        val body = ByteArray(1 + encoded.size)
        body[0] = KASPA_SUB_HANDOFF.toByte()
        System.arraycopy(encoded, 0, body, 1, encoded.size)
        if (body.size > MAX_BODY_BYTES) return null
        return StoredEnvelope(
            envType = ENV_KASPA_HANDOFF_OR_RECEIPT,
            envId = computeEnvelopeId(ENV_KASPA_HANDOFF_OR_RECEIPT, body),
            priority = EnvelopePriority.TIER_0,
            createdAtSec = createdAtSec,
            expiresAtSec = addSaturating(createdAtSec, TTL_KASPA_SEC),
            body = body,
            targetPeerId = targetPeerId,
            noReGossip = noReGossip
        )
    }

    fun fromKaspaResult(
        result: KaspaHandoffPacket.Result,
        createdAtSec: Long,
        targetPeerId: String? = null,
        noReGossip: Boolean = false
    ): StoredEnvelope? {
        val encoded = result.encode() ?: return null
        val body = ByteArray(1 + encoded.size)
        body[0] = KASPA_SUB_RESULT.toByte()
        System.arraycopy(encoded, 0, body, 1, encoded.size)
        if (body.size > MAX_BODY_BYTES) return null
        return StoredEnvelope(
            envType = ENV_KASPA_HANDOFF_OR_RECEIPT,
            envId = computeEnvelopeId(ENV_KASPA_HANDOFF_OR_RECEIPT, body),
            priority = EnvelopePriority.TIER_0,
            createdAtSec = createdAtSec,
            expiresAtSec = addSaturating(createdAtSec, TTL_KASPA_SEC),
            body = body,
            targetPeerId = targetPeerId,
            noReGossip = noReGossip
        )
    }

    fun fromPlayEphemeral(
        envelope: app.kyrn.play.core.GameEnvelope,
        createdAtSec: Long,
        targetPeerId: String? = null
    ): StoredEnvelope? {
        val encoded = try {
            app.kyrn.play.core.GameWireCodec.encode(envelope)
        } catch (_: Exception) {
            return null
        }
        val body = encoded.toByteArray(Charsets.UTF_8)
        if (body.isEmpty() || body.size > MAX_PLAY_EPHEMERAL_BODY_BYTES) return null
        return StoredEnvelope(
            envType = ENV_PLAY_EPHEMERAL_05,
            envId = computeEnvelopeId(ENV_PLAY_EPHEMERAL_05, body),
            priority = EnvelopePriority.TIER_1,
            createdAtSec = createdAtSec,
            expiresAtSec = addSaturating(createdAtSec, TTL_PLAY_EPHEMERAL_SEC),
            body = body,
            targetPeerId = targetPeerId,
            noReGossip = true
        )
    }

    internal fun addSaturating(base: Long, delta: Long): Long =
        if (delta > 0L && base > Long.MAX_VALUE - delta) Long.MAX_VALUE else base + delta
}

class LinkEnvelopeValidator(
    private val ownPubkeyHex: String? = null,
    private val witnessPolicy: KaspaWitnessPolicy = KaspaWitnessPolicy.DEFAULT,
    private val handoffTxValidator: (KaspaHandoffPacket.Handoff) -> Boolean = { it.isValid() },
    private val allowUnsignedKaspaResult: (txIdHex: String) -> Boolean = { false },
    private val ownPubkeyHexProvider: () -> String? = { ownPubkeyHex }
) {
    fun validate(frame: LinkFrame.Envelope, nowSec: Long): EnvelopeValidationResult =
        validate(frame.envType, frame.envId, frame.createdAtSec, frame.body, nowSec)

    fun validate(
        envType: UByte,
        envId: ByteArray,
        createdAtSec: Long,
        body: ByteArray,
        nowSec: Long
    ): EnvelopeValidationResult {
        if (envType == 0x00u.toUByte()) {
            return EnvelopeValidationResult.Rejected("Invalid envelope type 0x00")
        }
        if (body.size !in 1..LinkEnvelope.MAX_BODY_BYTES) {
            return EnvelopeValidationResult.Rejected("Envelope body size out of range")
        }
        if (envId.size != LinkEnvelope.ENV_ID_BYTES) {
            return EnvelopeValidationResult.Rejected("Envelope ID must be 32 bytes")
        }
        val expectedId = LinkEnvelope.computeEnvelopeId(envType, body)
        if (!MessageDigest.isEqual(envId, expectedId)) {
            return EnvelopeValidationResult.Rejected("Envelope ID mismatch")
        }
        if (createdAtSec < 0L) {
            return EnvelopeValidationResult.Rejected("Negative envelope timestamp")
        }

        if (envType >= LinkEnvelope.ENV_RESERVED_MEDIA_BLOB) {
            return EnvelopeValidationResult.SkipReserved(envType)
        }

        return when (envType) {
            LinkEnvelope.ENV_GIFT_WRAP_1059 -> validateGiftWrap(envId, body, nowSec)
            LinkEnvelope.ENV_PQ_PREKEY_30078 -> validatePqPrekey(envId, body, nowSec)
            LinkEnvelope.ENV_NEARBY_POST_KIND1 -> validateNearbyPost(envId, body, nowSec)
            LinkEnvelope.ENV_KASPA_HANDOFF_OR_RECEIPT -> validateKaspa(envId, createdAtSec, body, nowSec)
            LinkEnvelope.ENV_PLAY_EPHEMERAL_05 -> validatePlayEphemeral(envId, createdAtSec, body, nowSec)
            else -> EnvelopeValidationResult.SkipReserved(envType)
        }
    }

    private fun validateGiftWrap(
        envId: ByteArray,
        body: ByteArray,
        nowSec: Long
    ): EnvelopeValidationResult {
        val json = decodeStrictUtf8(body)
            ?: return EnvelopeValidationResult.Rejected("Invalid UTF-8 in gift wrap")
        val event = NostrWireModel.parseEventStrict(json, requireSignature = true)
            ?: return EnvelopeValidationResult.Rejected("Invalid gift wrap event")
        if (event.kind != NostrKind.GIFT_WRAP) {
            return EnvelopeValidationResult.Rejected("Expected kind 1059 gift wrap")
        }
        val pTags = event.tags.filter { it.isNotEmpty() && it[0] == "p" }
        if (pTags.size != 1 || pTags[0].size < 2 || !LOWER_HEX64.matches(pTags[0][1])) {
            return EnvelopeValidationResult.Rejected("Gift wrap must have exactly one valid p tag")
        }
        val recipient = pTags[0][1]
        val eventTs = minOf(event.createdAt.toLong().coerceAtLeast(0L), nowSec.coerceAtLeast(0L))
        val envelope = StoredEnvelope(
            envType = LinkEnvelope.ENV_GIFT_WRAP_1059,
            envId = envId,
            priority = EnvelopePriority.TIER_1,
            createdAtSec = eventTs,
            expiresAtSec = LinkEnvelope.addSaturating(eventTs, LinkEnvelope.TTL_GIFT_WRAP_SEC),
            body = body,
            authorPubkeyHex = event.pubkey
        )
        return EnvelopeValidationResult.Accepted(envelope, EnvelopeDetail.GiftWrap(event, recipient))
    }

    private fun validatePqPrekey(
        envId: ByteArray,
        body: ByteArray,
        nowSec: Long
    ): EnvelopeValidationResult {
        val json = decodeStrictUtf8(body)
            ?: return EnvelopeValidationResult.Rejected("Invalid UTF-8 in PQ prekey")
        val header = NostrWireModel.parseEventStrict(json, requireSignature = false)
            ?: return EnvelopeValidationResult.Rejected("Malformed PQ prekey event JSON")
        val author = header.pubkey
        val verified = PqPrekey.verify(json, author, nowSec)
        if (verified !is PqPrekey.Result.Accepted) {
            val reason = (verified as? PqPrekey.Result.Rejected)?.reason?.name ?: "UNKNOWN"
            return EnvelopeValidationResult.Rejected("PQ prekey rejected: $reason")
        }
        val eventTs = minOf(verified.createdAt.coerceAtLeast(0L), nowSec.coerceAtLeast(0L))
        val envelope = StoredEnvelope(
            envType = LinkEnvelope.ENV_PQ_PREKEY_30078,
            envId = envId,
            priority = EnvelopePriority.TIER_0,
            createdAtSec = eventTs,
            expiresAtSec = LinkEnvelope.addSaturating(eventTs, LinkEnvelope.TTL_PQ_PREKEY_SEC),
            body = body,
            authorPubkeyHex = author
        )
        return EnvelopeValidationResult.Accepted(
            envelope,
            EnvelopeDetail.PqPrekeyAccepted(authorPubkeyHex = author, prekey = verified)
        )
    }

    private fun validateNearbyPost(
        envId: ByteArray,
        body: ByteArray,
        nowSec: Long
    ): EnvelopeValidationResult {
        val json = decodeStrictUtf8(body)
            ?: return EnvelopeValidationResult.Rejected("Invalid UTF-8 in nearby post")
        val event = NostrWireModel.parseEventStrict(json, requireSignature = true)
            ?: return EnvelopeValidationResult.Rejected("Invalid nearby post event")
        val activeOwnPubkey = ownPubkeyHexProvider()
        if (FeedKeys.isSecretKeyInput(event.content, event.pubkey) ||
            (activeOwnPubkey != null && FeedKeys.isSecretKeyInput(event.content, activeOwnPubkey))
        ) {
            return EnvelopeValidationResult.Rejected("Rejected event containing secret key material")
        }
        val isBoard: Boolean
        val isDeletion: Boolean
        when (event.kind) {
            NostrKind.TEXT_NOTE -> {
                if (!PostFilter.isReadable(event.content)) {
                    return EnvelopeValidationResult.Rejected("Nearby post content failed readability check")
                }
                isBoard = event.tags.any {
                    it.size >= 2 && it[0] == "t" && it[1] == LinkEnvelope.BOARD_TAG_VALUE
                }
                isDeletion = false
            }
            NostrKind.DELETION -> {
                val hasValidETag = event.tags.any {
                    it.size >= 2 && it[0] == "e" && LOWER_HEX64.matches(it[1])
                }
                if (!hasValidETag) {
                    return EnvelopeValidationResult.Rejected("Kind 5 deletion missing valid e tag")
                }
                isBoard = false
                isDeletion = true
            }
            else -> return EnvelopeValidationResult.Rejected("Unsupported kind in 0x03 envelope")
        }

        val ttlSec = if (isBoard || isDeletion) {
            LinkEnvelope.TTL_BOARD_OR_DELETION_SEC
        } else {
            LinkEnvelope.TTL_NEARBY_POST_SEC
        }
        val eventTs = minOf(event.createdAt.toLong().coerceAtLeast(0L), nowSec.coerceAtLeast(0L))
        val envelope = StoredEnvelope(
            envType = LinkEnvelope.ENV_NEARBY_POST_KIND1,
            envId = envId,
            priority = EnvelopePriority.TIER_2,
            createdAtSec = eventTs,
            expiresAtSec = LinkEnvelope.addSaturating(eventTs, ttlSec),
            body = body,
            authorPubkeyHex = event.pubkey,
            isBoardPost = isBoard,
            isDeletion = isDeletion
        )
        return EnvelopeValidationResult.Accepted(
            envelope,
            EnvelopeDetail.NearbyPost(event = event, isBoard = isBoard, isDeletion = isDeletion)
        )
    }

    private fun validateKaspa(
        envId: ByteArray,
        createdAtSec: Long,
        body: ByteArray,
        nowSec: Long
    ): EnvelopeValidationResult {
        if (body.size < 2) {
            return EnvelopeValidationResult.Rejected("Truncated Kaspa envelope body")
        }
        val subByte = body[0].toUByte()
        val inner = body.copyOfRange(1, body.size)
        val clampedTs = minOf(createdAtSec.coerceAtLeast(0L), nowSec.coerceAtLeast(0L))
        val expiresAt = LinkEnvelope.addSaturating(clampedTs, LinkEnvelope.TTL_KASPA_SEC)

        return when (subByte) {
            LinkEnvelope.KASPA_SUB_HANDOFF -> {
                val handoff = KaspaHandoffPacket.decodeHandoff(inner)
                    ?: return EnvelopeValidationResult.Rejected("Malformed Kaspa handoff packet")
                if (!handoff.isValid()) {
                    return EnvelopeValidationResult.Rejected("Invalid Kaspa handoff packet")
                }
                val validTx = try {
                    handoffTxValidator(handoff)
                } catch (_: Exception) {
                    false
                }
                if (!validTx) {
                    return EnvelopeValidationResult.Rejected("Kaspa handoff rejected by tx validator")
                }
                val envelope = StoredEnvelope(
                    envType = LinkEnvelope.ENV_KASPA_HANDOFF_OR_RECEIPT,
                    envId = envId,
                    priority = EnvelopePriority.TIER_0,
                    createdAtSec = clampedTs,
                    expiresAtSec = expiresAt,
                    body = body
                )
                EnvelopeValidationResult.Accepted(envelope, EnvelopeDetail.KaspaHandoff(handoff))
            }
            LinkEnvelope.KASPA_SUB_RESULT -> {
                val result = KaspaHandoffPacket.decodeResult(inner)
                    ?: return EnvelopeValidationResult.Rejected("Malformed Kaspa result packet")
                if (!result.isValid()) {
                    return EnvelopeValidationResult.Rejected("Invalid Kaspa result packet")
                }
                val verifiedReceipts = ArrayList<KaspaWitnessReceipt>()
                val receiptsJson = result.witnessReceiptsJson
                if (receiptsJson != null) {
                    val parsed = parseAllReceiptsStrict(receiptsJson)
                        ?: return EnvelopeValidationResult.Rejected("Malformed witness receipts JSON")
                    val verifiedWitnessPubkeys = LinkedHashSet<String>()
                    for (receipt in parsed) {
                        if (receipt.txId != result.normTxId) {
                            return EnvelopeValidationResult.Rejected("Witness receipt txId mismatch")
                        }
                        if (receipt.witnessPubkey !in witnessPolicy.pinnedPubkeys) {
                            return EnvelopeValidationResult.Rejected("Witness receipt from unpinned key")
                        }
                        val sigOk = KaspaWitnessVerifier.verifySingleReceipt(
                            receipt = receipt,
                            expectedTxId = result.normTxId,
                            expectedAddress = receipt.address,
                            expectedAmountSompi = receipt.amountSompi,
                            expectedWitnessPubkey = receipt.witnessPubkey
                        )
                        if (!sigOk) {
                            return EnvelopeValidationResult.Rejected("Invalid witness receipt BIP-340 signature")
                        }
                        verifiedWitnessPubkeys.add(receipt.witnessPubkey)
                        verifiedReceipts.add(receipt)
                    }
                    if (verifiedWitnessPubkeys.size < witnessPolicy.requiredQuorum) {
                        return EnvelopeValidationResult.Rejected("Insufficient pinned witness quorum")
                    }
                } else {
                    val allowed = try {
                        allowUnsignedKaspaResult(result.normTxId)
                    } catch (_: Exception) {
                        false
                    }
                    if (!allowed) {
                        return EnvelopeValidationResult.Rejected("Unsigned Kaspa result rejected for unknown txId")
                    }
                }
                val resultPriority = if (receiptsJson != null) {
                    EnvelopePriority.TIER_0
                } else {
                    EnvelopePriority.TIER_1
                }
                val envelope = StoredEnvelope(
                    envType = LinkEnvelope.ENV_KASPA_HANDOFF_OR_RECEIPT,
                    envId = envId,
                    priority = resultPriority,
                    createdAtSec = clampedTs,
                    expiresAtSec = expiresAt,
                    body = body
                )
                EnvelopeValidationResult.Accepted(
                    envelope,
                    EnvelopeDetail.KaspaResult(result = result, verifiedReceipts = verifiedReceipts)
                )
            }
            else -> EnvelopeValidationResult.Rejected("Unknown Kaspa envelope sub-byte")
        }
    }

    private fun parseAllReceiptsStrict(rawJson: String): List<KaspaWitnessReceipt>? {
        if (rawJson.isBlank()) return null
        if (rawJson.length > KaspaWitnessReceiptCodec.MAX_RECEIPTS_TAG_BYTES ||
            rawJson.toByteArray(Charsets.UTF_8).size > KaspaWitnessReceiptCodec.MAX_RECEIPTS_TAG_BYTES
        ) {
            return null
        }
        val element = try {
            val reader = JsonReader(StringReader(rawJson)).apply { strictness = Strictness.STRICT }
            val parsedEl = STRICT_ELEMENT_ADAPTER.read(reader)
            if (reader.peek() != JsonToken.END_DOCUMENT) return null
            parsedEl
        } catch (_: Exception) {
            return null
        }
        if (element == null || !element.isJsonArray) return null
        val arr = element.asJsonArray
        if (arr.size() !in 1..KaspaWitnessReceiptCodec.MAX_RECEIPTS_PER_PAYMENT) return null
        val parsed = KaspaWitnessReceiptCodec.parseReceiptsTagJson(rawJson)
        if (parsed.size != arr.size()) return null
        return parsed
    }

    private fun validatePlayEphemeral(
        envId: ByteArray,
        createdAtSec: Long,
        body: ByteArray,
        nowSec: Long
    ): EnvelopeValidationResult {
        if (body.size !in 1..LinkEnvelope.MAX_PLAY_EPHEMERAL_BODY_BYTES) {
            return EnvelopeValidationResult.Rejected("Play envelope body size out of range")
        }
        val decoded = app.kyrn.play.core.GameWireCodec.decodeStrict(body)
            ?: return EnvelopeValidationResult.Rejected("Malformed Play envelope payload")
        val clampedTs = minOf(createdAtSec.coerceAtLeast(0L), nowSec.coerceAtLeast(0L))
        val envelope = StoredEnvelope(
            envType = LinkEnvelope.ENV_PLAY_EPHEMERAL_05,
            envId = envId,
            priority = EnvelopePriority.TIER_1,
            createdAtSec = clampedTs,
            expiresAtSec = LinkEnvelope.addSaturating(clampedTs, LinkEnvelope.TTL_PLAY_EPHEMERAL_SEC),
            body = body,
            noReGossip = true
        )
        return EnvelopeValidationResult.Accepted(envelope, EnvelopeDetail.PlayEphemeral(decoded))
    }

    private fun decodeStrictUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }

    companion object {
        private val LOWER_HEX64 = Regex("^[0-9a-f]{64}$")
        private val STRICT_ELEMENT_ADAPTER = Gson().getAdapter(JsonElement::class.java)
    }
}
