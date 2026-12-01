package com.bitchat.android.circles

import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import java.security.MessageDigest

/**
 * Pure protocol rules, deterministic ID derivation, and fail-closed rumor validation
 * for NIP-17 Private E2E Circles (3..15 participants).
 */
object CircleProtocol {
    const val MIN_PARTICIPANTS = 3
    const val MAX_PARTICIPANTS = 15
    const val MIN_OTHER_MEMBERS = 2
    const val MAX_OTHER_MEMBERS = 14
    const val MAX_SUBJECT_CHARS = 40
    const val MAX_CONTENT_CHARS = 2000
    const val MAX_PHOTOS_PER_MESSAGE = 4
    const val PHOTO_URL_BUDGET_CHARS = 160
    const val MAX_CIRCLES_PER_OWNER = 50
    const val MAX_MESSAGES_PER_CIRCLE = 200
    const val MAX_FUTURE_SKEW_SECONDS = 900

    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val CONTROL_OR_WHITESPACE = Regex("[\\p{Cc}\\p{Cf}\\s]+")

    /** Maximum allowed caption length given [photoCount] attached photos, reserving URL space before upload. */
    fun maxCaptionChars(photoCount: Int): Int {
        val clamped = photoCount.coerceIn(0, MAX_PHOTOS_PER_MESSAGE)
        return (MAX_CONTENT_CHARS - clamped * PHOTO_URL_BUDGET_CHARS).coerceAtLeast(0)
    }

    internal fun extractReplyToId(tags: List<List<String>>, selfEventId: String): String? {
        val normSelf = selfEventId.trim().lowercase()
        return tags.asSequence()
            .filter { it.size >= 2 && it[0] == "e" }
            .map { it[1].trim().lowercase() }
            .firstOrNull { HEX64.matches(it) && it != normSelf }
    }

    fun isValidHex64(value: String?): Boolean {
        val norm = value?.trim()?.lowercase() ?: return false
        return HEX64.matches(norm)
    }

    /**
     * Normalizes pubkeys to sorted distinct lowercase 64-hex strings, dropping invalid entries.
     */
    fun normalizePubkeys(pubkeys: Collection<String>): List<String> =
        pubkeys.asSequence()
            .map { it.trim().lowercase() }
            .filter { HEX64.matches(it) }
            .distinct()
            .sorted()
            .toList()

    /**
     * Deterministic Circle ID: SHA-256 of sorted distinct lowercase 64-hex participant pubkeys
     * joined by ",". Returns null when participant count is outside [MIN_PARTICIPANTS]..[MAX_PARTICIPANTS].
     */
    fun computeCircleId(participants: Collection<String>): String? {
        val normalized = normalizePubkeys(participants)
        if (normalized.size !in MIN_PARTICIPANTS..MAX_PARTICIPANTS) return null
        val canonical = normalized.joinToString(",")
        val hash = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return hash.joinToString("") { "%02x".format(it) }
    }

    /**
     * Normalizes a Circle subject/name (collapses control chars/newlines, trims, caps to [MAX_SUBJECT_CHARS]).
     * Returns null when empty/blank.
     */
    fun normalizeSubject(raw: String?): String? {
        if (raw == null) return null
        val cleaned = raw.replace(CONTROL_OR_WHITESPACE, " ").trim()
        if (cleaned.isEmpty()) return null
        return cleaned.take(MAX_SUBJECT_CHARS).trim().takeIf { it.isNotEmpty() }
    }

    /** Normalizes and validates a non-blank Circle name on creation. */
    fun validateRequiredCircleName(raw: String): String? = normalizeSubject(raw)

    /**
     * Display fallback for incoming Circles created by external NIP-17 clients that omitted `subject`.
     */
    fun fallbackDisplayName(
        members: List<String>,
        ownerPubkey: String,
        nameLookup: (String) -> String
    ): String {
        val normOwner = ownerPubkey.trim().lowercase()
        val others = members
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it != normOwner }
            .distinct()
        if (others.isEmpty()) return "Private Circle"
        val names = others.map { pk ->
            nameLookup(pk).replace(CONTROL_OR_WHITESPACE, " ").trim().ifEmpty { pk.take(8) }
        }
        val shown = names.take(3).joinToString(", ")
        val combined = if (names.size > 3) "$shown +${names.size - 3}" else shown
        return combined.take(MAX_SUBJECT_CHARS).trim().ifEmpty { "Private Circle" }
    }

    /** True when [parseIncomingRumor] accepts the decrypted NIP-17 rumor as a Circle message. */
    fun isEligibleCircleRumor(
        geohash: String,
        rumor: NostrEvent,
        identityPubkeyHex: String?,
        activeAccountPubkeyHex: String?
    ): Boolean = parseIncomingRumor(geohash, rumor, identityPubkeyHex, activeAccountPubkeyHex) != null

    /**
     * Parses and validates an incoming NIP-17 kind-14 group rumor. Returns null if ineligible or malformed.
     */
    fun parseIncomingRumor(
        geohash: String,
        rumor: NostrEvent,
        identityPubkeyHex: String?,
        activeAccountPubkeyHex: String?,
        fallbackNowSec: Int = (System.currentTimeMillis() / 1000L).toInt()
    ): ParsedCircleRumor? {
        if (geohash.isNotEmpty()) return null
        if (rumor.kind != NostrKind.DIRECT_MESSAGE) return null

        val normIdentity = identityPubkeyHex?.trim()?.lowercase() ?: return null
        val normActive = activeAccountPubkeyHex?.trim()?.lowercase() ?: return null
        if (!HEX64.matches(normIdentity) || !HEX64.matches(normActive)) return null
        if (normIdentity != normActive) return null

        val senderPubkey = rumor.pubkey.trim().lowercase()
        if (!HEX64.matches(senderPubkey)) return null

        // Never route Kaspa payment DMs into Circles.
        if (rumor.tags.any { it.isNotEmpty() && it[0].equals("kaspa_txid", ignoreCase = true) }) {
            return null
        }

        // Never route legacy 1-on-1 bitchat transport packets into Circles.
        if (rumor.content.startsWith("bitchat1:")) return null

        val trimmedContent = rumor.content.trim()
        if (trimmedContent.isEmpty() || trimmedContent.length > MAX_CONTENT_CHARS) return null

        val pTagPubkeys = rumor.tags.asSequence()
            .filter { it.size >= 2 && it[0] == "p" }
            .map { it[1].trim().lowercase() }
            .filter { HEX64.matches(it) }
            .toList()

        val members = normalizePubkeys(pTagPubkeys + senderPubkey)
        if (members.size !in MIN_PARTICIPANTS..MAX_PARTICIPANTS) return null
        if (normActive !in members) return null

        val circleId = computeCircleId(members) ?: return null

        // Always compute canonical NIP-01 rumor ID so missing or forged IDs cannot collide.
        val canonicalRumorId = rumor.computeEventIdHex()
        if (!HEX64.matches(canonicalRumorId)) return null

        val subject = rumor.tags.firstOrNull { it.size >= 2 && it[0] == "subject" }
            ?.get(1)
            ?.let(::normalizeSubject)

        val replyToId = extractReplyToId(rumor.tags, canonicalRumorId)

        val maxAllowedCreatedAt = (fallbackNowSec.toLong() + MAX_FUTURE_SKEW_SECONDS)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        val createdAt = if (rumor.createdAt > 0) minOf(rumor.createdAt, maxAllowedCreatedAt) else fallbackNowSec

        return ParsedCircleRumor(
            rumorId = canonicalRumorId,
            circleId = circleId,
            senderPubkey = senderPubkey,
            members = members,
            subject = subject,
            content = trimmedContent,
            replyToId = replyToId,
            createdAt = createdAt
        )
    }
}
