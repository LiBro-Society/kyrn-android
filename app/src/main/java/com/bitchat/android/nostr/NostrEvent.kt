package com.bitchat.android.nostr

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.annotations.SerializedName
import java.security.MessageDigest

/**
 * Nostr Event structure following NIP-01
 * Compatible with iOS implementation
 */
data class NostrEvent(
    @SerializedName("id") var id: String = "",
    @SerializedName("pubkey") val pubkey: String,
    @SerializedName("created_at") val createdAt: Int,
    @SerializedName("kind") val kind: Int,
    @SerializedName("tags") val tags: List<List<String>>,
    @SerializedName("content") val content: String,
    @SerializedName("sig") var sig: String? = null
) {
    
    companion object {
        /**
         * Create from JSON dictionary
         */
        fun fromJson(json: Map<String, Any>): NostrEvent? {
            return try {
                NostrEvent(
                    id = json["id"] as? String ?: "",
                    pubkey = json["pubkey"] as? String ?: return null,
                    createdAt = (json["created_at"] as? Number)?.toInt() ?: return null,
                    kind = (json["kind"] as? Number)?.toInt() ?: return null,
                    tags = (json["tags"] as? List<List<String>>) ?: return null,
                    content = json["content"] as? String ?: return null,
                    sig = json["sig"] as? String?
                )
            } catch (e: Exception) {
                null
            }
        }
        
        /**
         * Create from JSON string
         */
        fun fromJsonString(jsonString: String): NostrEvent? {
            return try {
                val gson = Gson()
                gson.fromJson(jsonString, NostrEvent::class.java)
            } catch (e: Exception) {
                null
            }
        }
        
        /**
         * Create a new text note event
         */
        fun createTextNote(
            content: String,
            publicKeyHex: String,
            privateKeyHex: String,
            tags: List<List<String>> = emptyList(),
            createdAt: Int = (System.currentTimeMillis() / 1000).toInt()
        ): NostrEvent {
            val event = NostrEvent(
                pubkey = publicKeyHex,
                createdAt = createdAt,
                kind = NostrKind.TEXT_NOTE,
                tags = tags,
                content = content
            )
            return event.sign(privateKeyHex)
        }
        
        /**
         * Create a new metadata event (kind 0)
         */
        fun createMetadata(
            metadata: String,
            publicKeyHex: String,
            privateKeyHex: String,
            createdAt: Int = (System.currentTimeMillis() / 1000).toInt()
        ): NostrEvent {
            val event = NostrEvent(
                pubkey = publicKeyHex,
                createdAt = createdAt,
                kind = NostrKind.METADATA,
                tags = emptyList(),
                content = metadata
            )
            return event.sign(privateKeyHex)
        }

        /** Create a NIP-10 reply note (kind 1) referencing [rootId] and [replyToId]. */
        fun createReply(
            content: String,
            rootId: String,
            replyToId: String,
            replyToPubkey: String,
            publicKeyHex: String,
            privateKeyHex: String,
            createdAt: Int = (System.currentTimeMillis() / 1000).toInt(),
            extraTags: List<List<String>> = emptyList()
        ): NostrEvent {
            val threadTags = if (replyToId == rootId) {
                listOf(listOf("e", rootId, "", "root"), listOf("p", replyToPubkey))
            } else {
                listOf(
                    listOf("e", rootId, "", "root"),
                    listOf("e", replyToId, "", "reply"),
                    listOf("p", replyToPubkey)
                )
            }
            val tags = threadTags + extraTags
            return NostrEvent(
                pubkey = publicKeyHex,
                createdAt = createdAt,
                kind = NostrKind.TEXT_NOTE,
                tags = tags,
                content = content
            ).sign(privateKeyHex)
        }

        /** Create a NIP-25 reaction event (kind 7). */
        fun createReaction(
            targetEventId: String,
            targetPubkey: String,
            emoji: String = "+",
            publicKeyHex: String,
            privateKeyHex: String,
            createdAt: Int = (System.currentTimeMillis() / 1000).toInt()
        ): NostrEvent = NostrEvent(
            pubkey = publicKeyHex,
            createdAt = createdAt,
            kind = NostrKind.REACTION,
            tags = listOf(listOf("e", targetEventId), listOf("p", targetPubkey)),
            content = emoji
        ).sign(privateKeyHex)

        /** Create a NIP-18 repost event (kind 6). */
        fun createRepost(
            targetId: String,
            targetPubkey: String,
            rawEventJson: String = "",
            publicKeyHex: String,
            privateKeyHex: String,
            createdAt: Int = (System.currentTimeMillis() / 1000).toInt()
        ): NostrEvent = NostrEvent(
            pubkey = publicKeyHex,
            createdAt = createdAt,
            kind = NostrKind.REPOST,
            tags = listOf(listOf("e", targetId, ""), listOf("p", targetPubkey)),
            content = rawEventJson
        ).sign(privateKeyHex)

        /**
         * Create a NIP-02 contact/follow list event (kind 3).
         * When [baseEvent] is supplied, preserves non-"p" tags, relay/petname metadata on retained
         * "p" tags, [baseEvent.content], and bumps [createdAt] strictly past [baseEvent.createdAt].
         */
        fun createContactList(
            followedPubkeys: Collection<String>,
            publicKeyHex: String,
            privateKeyHex: String,
            createdAt: Int = (System.currentTimeMillis() / 1000).toInt(),
            baseEvent: NostrEvent? = null
        ): NostrEvent {
            val normalized = followedPubkeys
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .distinct()
            val nonPTags = baseEvent?.tags?.filter { it.firstOrNull() != "p" }.orEmpty()
            val existingPTags = LinkedHashMap<String, List<String>>()
            baseEvent?.tags?.forEach { tag ->
                if (tag.size >= 2 && tag[0] == "p") {
                    val key = tag[1].trim().lowercase()
                    if (key.isNotEmpty()) existingPTags.putIfAbsent(key, tag)
                }
            }
            val pTags = normalized.map { pk ->
                val existing = existingPTags[pk]
                if (existing != null && existing.size > 2) listOf("p", pk) + existing.drop(2)
                else listOf("p", pk)
            }
            val effectiveCreatedAt = if (baseEvent != null) maxOf(createdAt, baseEvent.createdAt + 1) else createdAt
            return NostrEvent(
                pubkey = publicKeyHex,
                createdAt = effectiveCreatedAt,
                kind = NostrKind.CONTACTS,
                tags = nonPTags + pTags,
                content = baseEvent?.content ?: ""
            ).sign(privateKeyHex)
        }

        /** Create a NIP-09 deletion request event (kind 5). */
        fun createDeletion(
            targetEventIds: Collection<String>,
            targetKind: Int? = null,
            reason: String = "",
            publicKeyHex: String,
            privateKeyHex: String,
            createdAt: Int = (System.currentTimeMillis() / 1000).toInt()
        ): NostrEvent {
            val tags = buildList {
                targetEventIds
                    .map { it.trim().lowercase() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .forEach { add(listOf("e", it)) }
                if (targetKind != null) add(listOf("k", targetKind.toString()))
            }
            return NostrEvent(
                pubkey = publicKeyHex,
                createdAt = createdAt,
                kind = NostrKind.DELETION,
                tags = tags,
                content = reason
            ).sign(privateKeyHex)
        }

        /** Create a NIP-65 relay list metadata event (kind 10002). */
        fun createRelayList(
            entries: List<Pair<String, String?>>,
            publicKeyHex: String,
            privateKeyHex: String,
            createdAt: Int = (System.currentTimeMillis() / 1000).toInt()
        ): NostrEvent {
            val tags = buildList {
                entries.forEach { (rawUrl, marker) ->
                    val url = rawUrl.trim().trimEnd('/')
                    if (url.isNotEmpty()) {
                        when (marker?.trim()?.lowercase()) {
                            "read", "write" -> add(listOf("r", url, marker.trim().lowercase()))
                            else -> add(listOf("r", url))
                        }
                    }
                }
            }
            return NostrEvent(
                pubkey = publicKeyHex,
                createdAt = createdAt,
                kind = NostrKind.RELAY_LIST,
                tags = tags,
                content = ""
            ).sign(privateKeyHex)
        }

        /** Create a signed Kaspa tip receipt event (kind 9736). */
        fun createKaspaTipReceipt(
            targetEventId: String?,
            recipientPubkey: String,
            address: String,
            amountSompi: Long?,
            txId: String? = null,
            note: String = "",
            publicKeyHex: String,
            privateKeyHex: String,
            createdAt: Int = (System.currentTimeMillis() / 1000).toInt(),
            kaspaSigHex: String? = null
        ): NostrEvent {
            val tags = buildList {
                if (!targetEventId.isNullOrBlank()) add(listOf("e", targetEventId))
                add(listOf("p", recipientPubkey))
                add(listOf("kaspa_addr", address))
                if (amountSompi != null && amountSompi > 0) add(listOf("amount_sompi", amountSompi.toString()))
                if (!txId.isNullOrBlank()) add(listOf("txid", txId))
                if (!kaspaSigHex.isNullOrBlank()) add(listOf("kaspa_sig", kaspaSigHex.trim().lowercase()))
            }
            return NostrEvent(
                pubkey = publicKeyHex,
                createdAt = createdAt,
                kind = NostrKind.KASPA_TIP_RECEIPT,
                tags = tags,
                content = note
            ).sign(privateKeyHex)
        }
    }
    
    /**
     * Sign event with secp256k1 private key
     * Returns signed event with id and signature set
     */
    fun sign(privateKeyHex: String): NostrEvent {
        val (eventId, eventIdHash) = calculateEventId()
        
        // Create signature using secp256k1
        val signature = signHash(eventIdHash, privateKeyHex)
        
        return this.copy(
            id = eventId,
            sig = signature
        )
    }
    
    /**
     * Compute event ID (NIP-01) without signing
     */
    fun computeEventIdHex(): String {
        val (eventId, _) = calculateEventId()
        return eventId
    }
    
    /**
     * Calculate event ID according to NIP-01
     * Returns (hex_id, hash_bytes)
     */
    private fun calculateEventId(): Pair<String, ByteArray> {
        // Create serialized array for hashing according to NIP-01
        val serialized = listOf(
            0,
            pubkey,
            createdAt,
            kind,
            tags,
            content
        )
        
        // Convert to JSON without escaping slashes (compact format)
        val gson = GsonBuilder().disableHtmlEscaping().create()
        val jsonString = gson.toJson(serialized)
        
        // SHA256 hash of the JSON string
        val digest = MessageDigest.getInstance("SHA-256")
        val jsonBytes = jsonString.toByteArray(Charsets.UTF_8)
        val hash = digest.digest(jsonBytes)
        
        // Convert to hex
        val hexId = hash.joinToString("") { "%02x".format(it) }
        
        return Pair(hexId, hash)
    }
    
    /**
     * Sign hash using BIP-340 Schnorr signatures
     */
    private fun signHash(hash: ByteArray, privateKeyHex: String): String {
        return try {
            // Use the real BIP-340 Schnorr signature from NostrCrypto
            NostrCrypto.schnorrSign(hash, privateKeyHex)
        } catch (e: Exception) {
            throw RuntimeException("Failed to sign event: ${e.message}", e)
        }
    }
    
    /**
     * Convert to JSON string
     */
    fun toJsonString(): String {
        val gson = Gson()
        return gson.toJson(this)
    }
    
    /**
     * Validate event signature using BIP-340 Schnorr verification
     */
    fun isValidSignature(): Boolean {
        return try {
            val signatureHex = sig ?: return false
            if (id.isEmpty() || pubkey.isEmpty()) return false
            
            // Recalculate the event ID hash for verification
            val (calculatedId, messageHash) = calculateEventId()
            
            // Check if the calculated ID matches the stored ID
            if (calculatedId != id) return false
            
            // Verify the Schnorr signature
            NostrCrypto.schnorrVerify(messageHash, signatureHex, pubkey)
        } catch (e: Exception) {
            false
        }
    }
    
    /**
     * Validate event structure and signature
     */
    fun isValid(): Boolean {
        return try {
            // Basic field validation
            if (pubkey.isEmpty() || content.isEmpty()) return false
            if (createdAt <= 0 || kind < 0) return false
            if (!NostrCrypto.isValidPublicKey(pubkey)) return false
            
            // Signature validation
            isValidSignature()
        } catch (e: Exception) {
            false
        }
    }
}

/**
 * Nostr event kinds
 */
object NostrKind {
    const val METADATA = 0
    const val TEXT_NOTE = 1
    const val CONTACTS = 3            // NIP-02 contact/follow list
    const val DELETION = 5            // NIP-09 deletion request
    const val REPOST = 6              // NIP-18 repost
    const val REACTION = 7            // NIP-25 reaction/like
    const val DIRECT_MESSAGE = 14     // NIP-17 direct message (unsigned)
    const val FILE_MESSAGE = 15       // NIP-17 file message (unsigned)
    const val GENERIC_REPOST = 16     // NIP-18 generic repost
    const val SEAL = 13               // NIP-17 sealed event
    const val COURIER_DROP = 1401     // Relay-parked sealed courier envelope (#x recipient tag)
    const val GIFT_WRAP = 1059        // NIP-17 gift wrap
    const val KASPA_TIP_RECEIPT = 9736 // Signed Kaspa tip receipt event
    const val RELAY_LIST = 10002       // NIP-65 relay list metadata
    const val EPHEMERAL_EVENT = 20000 // For geohash channels
    const val GEOHASH_PRESENCE = 20001 // For geohash presence heartbeat
    const val FOLLOW_PACK = 39089     // NIP-51 starter / follow pack
}

/**
 * Extension functions for hex encoding/decoding
 */
fun String.hexToByteArray(): ByteArray {
    check(length % 2 == 0) { "Must have an even length" }
    return chunked(2)
        .map { it.toInt(16).toByte() }
        .toByteArray()
}

fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it) }
