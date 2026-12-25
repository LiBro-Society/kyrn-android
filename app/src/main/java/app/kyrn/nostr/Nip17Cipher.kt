package app.kyrn.nostr

import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import java.util.Base64

object Nip17Cipher {
    const val PQ1_PREFIX = "pq1:"
    private const val LEGACY_V2_PREFIX = "v2:"

    private const val MIN_GROUP_OTHER_RECIPIENTS = 2
    private const val MAX_GROUP_OTHER_RECIPIENTS = 14
    private const val MAX_GROUP_CONTENT_CHARS = 2_000
    private const val MAX_GROUP_SUBJECT_CHARS = 40

    private val LOWER_HEX64 = Regex("^[0-9a-f]{64}$")
    private val CONTROL_OR_WHITESPACE = Regex("[\\p{Cc}\\p{Cf}\\s]+")

    enum class DmCipher { PQ1, NIP44_V2 }

    fun cipherOf(content: String): DmCipher =
        if (content.startsWith(PQ1_PREFIX)) DmCipher.PQ1 else DmCipher.NIP44_V2

    data class GroupPrivateMessage(
        val rumor: NostrEvent,
        val giftWraps: List<Pair<String, NostrEvent>>
    )

    fun createPrivateMessage(
        content: String,
        recipientPubkey: String,
        senderSigner: NostrEventSigner,
        wrapKeys: WrapKeySource
    ): List<NostrEvent> = createPrivateMessageWithTags(
        content = content,
        recipientPubkey = recipientPubkey,
        senderSigner = senderSigner,
        extraTags = emptyList(),
        wrapKeys = wrapKeys
    )

    fun createPrivateMessageWithTags(
        content: String,
        recipientPubkey: String,
        senderSigner: NostrEventSigner,
        extraTags: List<List<String>>,
        wrapKeys: WrapKeySource
    ): List<NostrEvent> {
        val cleanRecipient = recipientPubkey.trim().lowercase()
        require(LOWER_HEX64.matches(cleanRecipient)) { "Invalid recipient public key" }
        require(LOWER_HEX64.matches(senderSigner.pubkeyHex)) { "Invalid sender public key" }
        require(1 + extraTags.size <= NostrWireModel.DEFAULT_MAX_TAGS) { "Too many rumor tags" }
        require(extraTags.all { it.size <= NostrWireModel.MAX_TAG_ITEMS }) { "Rumor tag arity exceeded" }

        val wrapKey = wrapKeys.keyFor(cleanRecipient)

        val nowSec = (System.currentTimeMillis() / 1000L).toInt()
        val rumorTags = ArrayList<List<String>>(1 + extraTags.size)
        rumorTags.add(listOf("p", cleanRecipient))
        rumorTags.addAll(extraTags)

        val rumorBase = NostrEvent(
            pubkey = senderSigner.pubkeyHex,
            createdAt = nowSec,
            kind = NostrKind.DIRECT_MESSAGE,
            tags = rumorTags,
            content = content
        )
        val rumor = rumorBase.copy(id = rumorBase.computeEventIdHex())
        val seal = buildSeal(rumor, senderSigner, cleanRecipient)
        val wrap = buildGiftWrap(seal, cleanRecipient, wrapKey)
        return listOf(wrap)
    }

    fun createGroupPrivateMessage(
        content: String,
        recipientPubkeys: Collection<String>,
        senderSigner: NostrEventSigner,
        wrapKeys: WrapKeySource,
        subject: String? = null,
        replyToId: String? = null,
        createdAtSec: Int = (System.currentTimeMillis() / 1000L).toInt()
    ): GroupPrivateMessage {
        val senderPub = senderSigner.pubkeyHex.trim().lowercase()
        require(LOWER_HEX64.matches(senderPub)) { "Invalid sender public key" }

        val cleanContent = content.trim()
        require(cleanContent.isNotEmpty() && cleanContent.length <= MAX_GROUP_CONTENT_CHARS) {
            "Group message content must be 1..$MAX_GROUP_CONTENT_CHARS chars"
        }

        val otherRecipients = recipientPubkeys
            .asSequence()
            .map { it.trim().lowercase() }
            .filter { LOWER_HEX64.matches(it) && it != senderPub }
            .distinct()
            .sorted()
            .toList()
        require(otherRecipients.size in MIN_GROUP_OTHER_RECIPIENTS..MAX_GROUP_OTHER_RECIPIENTS) {
            "Group message requires $MIN_GROUP_OTHER_RECIPIENTS..$MAX_GROUP_OTHER_RECIPIENTS other recipients"
        }

        val normalizedSubject = subject
            ?.replace(CONTROL_OR_WHITESPACE, " ")
            ?.trim()
            ?.take(MAX_GROUP_SUBJECT_CHARS)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val normalizedReplyId = replyToId
            ?.trim()
            ?.lowercase()
            ?.takeIf { LOWER_HEX64.matches(it) }

        val rumorTags = buildList {
            otherRecipients.forEach { add(listOf("p", it)) }
            normalizedSubject?.let { add(listOf("subject", it)) }
            normalizedReplyId?.let { add(listOf("e", it)) }
        }

        val rumorBase = NostrEvent(
            pubkey = senderPub,
            createdAt = createdAtSec,
            kind = NostrKind.DIRECT_MESSAGE,
            tags = rumorTags,
            content = cleanContent
        )
        val rumor = rumorBase.copy(id = rumorBase.computeEventIdHex())

        val deliveryTargets = otherRecipients + senderPub
        val resolvedKeys = deliveryTargets.map { target -> target to wrapKeys.keyFor(target) }
        val giftWraps = resolvedKeys.map { (targetPub, wrapKey) ->
            val seal = buildSeal(rumor, senderSigner, targetPub)
            targetPub to buildGiftWrap(seal, targetPub, wrapKey)
        }
        return GroupPrivateMessage(rumor = rumor, giftWraps = giftWraps)
    }

    fun decryptPrivateMessageRumor(
        giftWrap: NostrEvent,
        recipientSigner: NostrEventSigner,
        pqKey: MLKEMPrivateKeyParameters? = null
    ): NostrEvent? = try {
        val seal = unwrapGiftWrap(giftWrap, recipientSigner, pqKey) ?: return null
        val rumor = openSeal(seal, recipientSigner) ?: return null
        if (rumor.pubkey != seal.pubkey) return null
        if (rumor.kind != NostrKind.DIRECT_MESSAGE && rumor.kind != NostrKind.FILE_MESSAGE) return null
        if (rumor.sig != null) return null
        val canonicalId = rumor.computeEventIdHex()
        if (rumor.id.isNotEmpty() && rumor.id != canonicalId) return null
        val normalizedRumor = if (rumor.id.isEmpty()) rumor.copy(id = canonicalId) else rumor
        val recipientPubkey = recipientSigner.pubkeyHex
        val isParticipant = normalizedRumor.pubkey == recipientPubkey ||
            normalizedRumor.tags.any { it.size >= 2 && it[0] == "p" && it[1] == recipientPubkey }
        if (!isParticipant) return null
        normalizedRumor
    } catch (_: Exception) {
        null
    }

    fun decryptPrivateMessage(
        giftWrap: NostrEvent,
        recipientSigner: NostrEventSigner,
        pqKey: MLKEMPrivateKeyParameters? = null
    ): Triple<String, String, Int>? {
        val rumor = decryptPrivateMessageRumor(giftWrap, recipientSigner, pqKey) ?: return null
        return Triple(rumor.content, rumor.pubkey, rumor.createdAt)
    }

    fun createCourierDropEvent(
        envelopeBytes: ByteArray,
        recipientTagHex: String,
        expiresAtSeconds: Long,
        createdAtSeconds: Long = System.currentTimeMillis() / 1000L
    ): NostrEvent {
        require(createdAtSeconds in 0L..Int.MAX_VALUE.toLong()) { "createdAtSeconds out of range" }
        val tags = listOf(
            listOf("x", recipientTagHex),
            listOf("expiration", expiresAtSeconds.coerceAtLeast(0L).toString())
        )
        val encodedContent = Base64.getEncoder().encodeToString(envelopeBytes)
        return EphemeralEventSigner.generate().use { signer ->
            signer.sign(
                NostrEvent(
                    pubkey = signer.pubkeyHex,
                    createdAt = createdAtSeconds.toInt(),
                    kind = NostrKind.COURIER_DROP,
                    tags = tags,
                    content = encodedContent
                )
            )
        }
    }

    internal fun parseInnerEvent(json: String): NostrEvent? =
        NostrWireModel.parseEventStrict(json, requireSignature = false)

    private fun buildSeal(
        rumor: NostrEvent,
        senderSigner: NostrEventSigner,
        recipientPubkey: String
    ): NostrEvent {
        val rumorJson = rumor.toJsonString()
        val encrypted = nip44Encrypt(senderSigner, rumorJson, recipientPubkey)
        return senderSigner.sign(
            NostrEvent(
                pubkey = senderSigner.pubkeyHex,
                createdAt = NostrKeyCrypto.randomizeTimestampUpToPast(),
                kind = NostrKind.SEAL,
                tags = emptyList(),
                content = encrypted
            )
        )
    }

    private fun buildGiftWrap(
        seal: NostrEvent,
        recipientPubkey: String,
        wrapKey: WrapKey
    ): NostrEvent {
        val sealJson = seal.toJsonString()
        return EphemeralEventSigner.generate().use { wrapSigner ->
            val encrypted = when (wrapKey) {
                WrapKey.Classic -> nip44Encrypt(wrapSigner, sealJson, recipientPubkey)
                is WrapKey.Pq -> PqWrap.encrypt(sealJson, wrapSigner, recipientPubkey, wrapKey.ek)
            }
            wrapSigner.sign(
                NostrEvent(
                    pubkey = wrapSigner.pubkeyHex,
                    createdAt = NostrKeyCrypto.randomizeTimestampUpToPast(),
                    kind = NostrKind.GIFT_WRAP,
                    tags = listOf(listOf("p", recipientPubkey)),
                    content = encrypted
                )
            )
        }
    }

    private fun unwrapGiftWrap(
        giftWrap: NostrEvent,
        recipientSigner: NostrEventSigner,
        pqKey: MLKEMPrivateKeyParameters?
    ): NostrEvent? {
        if (giftWrap.kind != NostrKind.GIFT_WRAP) return null
        val content: String? = giftWrap.content
        val wrapPubkey: String? = giftWrap.pubkey
        if (content.isNullOrEmpty() || wrapPubkey.isNullOrEmpty()) return null
        if (content.startsWith(LEGACY_V2_PREFIX)) return null
        if (!giftWrap.isValidSignature()) return null

        val sealJson = if (content.startsWith(PQ1_PREFIX)) {
            val sk = pqKey ?: return null
            PqWrap.decrypt(content, wrapPubkey, recipientSigner, sk) ?: return null
        } else {
            nip44Decrypt(recipientSigner, content, wrapPubkey) ?: return null
        }

        val seal = NostrWireModel.parseEventStrict(sealJson, requireSignature = true) ?: return null
        if (seal.kind != NostrKind.SEAL) return null
        if (seal.tags.isNotEmpty()) return null
        return seal
    }

    private fun openSeal(seal: NostrEvent, recipientSigner: NostrEventSigner): NostrEvent? {
        val content: String? = seal.content
        if (content.isNullOrEmpty()) return null
        if (content.startsWith(PQ1_PREFIX) || content.startsWith(LEGACY_V2_PREFIX)) return null

        val rumorJson = nip44Decrypt(recipientSigner, content, seal.pubkey) ?: return null
        return NostrWireModel.parseEventStrict(rumorJson, requireSignature = false)
    }

    private fun nip44Encrypt(signer: NostrEventSigner, plaintext: String, peerPubkeyHex: String): String {
        val conversationKey = signer.nip44ConversationKey(peerPubkeyHex)
        return try {
            Nip44V2.encrypt(plaintext, conversationKey)
        } finally {
            conversationKey.fill(0)
        }
    }

    private fun nip44Decrypt(
        recipientSigner: NostrEventSigner,
        ciphertext: String,
        senderPubkeyHex: String
    ): String? {
        var conversationKey: ByteArray? = null
        return try {
            conversationKey = recipientSigner.nip44ConversationKey(senderPubkeyHex)
            Nip44V2.decrypt(ciphertext, conversationKey)
        } catch (_: Exception) {
            null
        } finally {
            conversationKey?.fill(0)
        }
    }
}
