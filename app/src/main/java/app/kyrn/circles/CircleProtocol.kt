package app.kyrn.circles

import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import java.security.MessageDigest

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

    fun normalizePubkeys(pubkeys: Collection<String>): List<String> =
        pubkeys.asSequence()
            .map { it.trim().lowercase() }
            .filter { HEX64.matches(it) }
            .distinct()
            .sorted()
            .toList()

    fun computeCircleId(participants: Collection<String>): String? {
        val normalized = normalizePubkeys(participants)
        if (normalized.size !in MIN_PARTICIPANTS..MAX_PARTICIPANTS) return null
        val canonical = normalized.joinToString(",")
        val hash = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return hash.joinToString("") { "%02x".format(it) }
    }

    fun normalizeSubject(raw: String?): String? {
        if (raw == null) return null
        val cleaned = raw.replace(CONTROL_OR_WHITESPACE, " ").trim()
        if (cleaned.isEmpty()) return null
        return cleaned.take(MAX_SUBJECT_CHARS).trim().takeIf { it.isNotEmpty() }
    }

    fun validateRequiredCircleName(raw: String): String? = normalizeSubject(raw)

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

    fun isEligibleCircleRumor(
        geohash: String,
        rumor: NostrEvent,
        identityPubkeyHex: String?,
        activeAccountPubkeyHex: String?
    ): Boolean = parseIncomingRumor(geohash, rumor, identityPubkeyHex, activeAccountPubkeyHex) != null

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

        if (rumor.tags.any {
                it.isNotEmpty() && (
                    it[0].equals("kaspa_txid", ignoreCase = true) ||
                        it[0].equals("kyrn_game", ignoreCase = true)
                    )
            }
        ) {
            return null
        }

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
