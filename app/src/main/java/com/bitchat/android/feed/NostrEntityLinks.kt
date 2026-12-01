package com.bitchat.android.feed

import com.bitchat.android.nostr.Bech32
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.nostr.toHexString
import java.util.concurrent.ConcurrentHashMap

/** Decoded NIP-19 entity referenced via a `nostr:` URI. */
sealed class NostrEntity {
    data class Note(val eventIdHex: String) : NostrEntity()
    data class Event(
        val eventIdHex: String,
        val relays: List<String> = emptyList(),
        val authorHex: String? = null,
        val kind: Int? = null
    ) : NostrEntity()
    data class Pubkey(val pubkeyHex: String) : NostrEntity()
    data class Profile(
        val pubkeyHex: String,
        val relays: List<String> = emptyList()
    ) : NostrEntity()
}

/**
 * Decodes NIP-19 / NIP-21 `nostr:` entities (`nevent1…`, `note1…`, `npub1…`, `nprofile1…`) using
 * [Bech32], extracts depth-1 quoted event IDs (from inline URIs and `q` tags), and formats inline
 * mentions and stripped quote URIs for display. Pure Kotlin except for the optional [FeedDatabase]
 * lookup in [quotedEventId].
 */
object NostrEntityLinks {
    private const val MAX_BECH32_CHARS = 2048
    private const val MAX_RELAYS = 8
    private const val MAX_Q_TAG_CACHE = 600

    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")
    private val NOSTR_URI_REGEX = Regex(
        """nostr:(nevent1|note1|npub1|nprofile1)[0-9a-zA-Z]+""",
        RegexOption.IGNORE_CASE
    )

    private val qTagCache = ConcurrentHashMap<String, String>()

    /**
     * Decodes a `nostr:` URI or bare NIP-19 bech32 string (`note1`, `nevent1`, `npub1`, `nprofile1`).
     * Returns `null` on malformed input, mixed case, bad checksum, or truncated TLV data.
     */
    fun decode(raw: String): NostrEntity? {
        val trimmed = raw.trim()
        val bech32 = if (trimmed.startsWith("nostr:", ignoreCase = true)) {
            trimmed.substring(6).trim()
        } else {
            trimmed
        }
        if (bech32.isEmpty() || bech32.length > MAX_BECH32_CHARS) return null
        if (bech32 != bech32.lowercase() && bech32 != bech32.uppercase()) return null

        val (hrp, bytes) = try {
            Bech32.decode(bech32.lowercase())
        } catch (_: Exception) {
            return null
        }

        return when (hrp) {
            "note" -> if (bytes.size == 32) NostrEntity.Note(bytes.toHexString()) else null
            "npub" -> if (bytes.size == 32) NostrEntity.Pubkey(bytes.toHexString()) else null
            "nevent" -> parseNeventTlv(bytes)
            "nprofile" -> parseNprofileTlv(bytes)
            else -> null
        }
    }

    /**
     * Returns the first valid 64-hex quoted event ID for a note: checks inline `nostr:nevent1…`
     * and `nostr:note1…` references in [text] first, then falls back to NIP-10/NIP-18 `"q"` tags.
     * Depth-1 only; ignores `nevent` entities that explicitly specify a non-text-note kind.
     */
    fun extractQuotedEventId(text: String, tags: List<List<String>> = emptyList()): String? {
        for (match in NOSTR_URI_REGEX.findAll(text)) {
            when (val entity = decode(match.value)) {
                is NostrEntity.Note -> return entity.eventIdHex
                is NostrEntity.Event -> {
                    if (entity.kind == null || entity.kind == NostrKind.TEXT_NOTE) {
                        return entity.eventIdHex
                    }
                }
                else -> Unit
            }
        }
        return extractQTagEventId(tags)
    }

    /** Extracts the first valid 64-hex event ID from `"q"` tags. */
    fun extractQTagEventId(tags: List<List<String>>): String? {
        for (tag in tags) {
            if (tag.size >= 2 && tag[0] == "q") {
                val candidate = tag[1].trim()
                if (HEX64.matches(candidate)) return candidate.lowercase()
            }
        }
        return null
    }

    /** Caches the `"q"` tag quoted event ID (if any) of a verified [NostrEvent] in memory. */
    fun rememberTags(event: NostrEvent) {
        val normId = event.id.trim().lowercase()
        if (!HEX64.matches(normId)) return
        if (qTagCache.size >= MAX_Q_TAG_CACHE) qTagCache.clear()
        qTagCache[normId] = extractQTagEventId(event.tags).orEmpty()
    }

    /**
     * Resolves the first quoted event ID for [post], checking [post.text] first and falling back
     * to cached or stored `"q"` tags from [db]. Never returns [post.id] itself.
     */
    fun quotedEventId(post: FeedPost, db: FeedDatabase? = null): String? {
        val fromText = extractQuotedEventId(post.text)
        if (fromText != null) {
            return fromText.takeIf { !it.equals(post.id, ignoreCase = true) }
        }
        val normPostId = post.id.trim().lowercase()
        val cached = qTagCache[normPostId]
        val fromTag = if (cached != null) {
            cached.ifEmpty { null }
        } else if (db == null) {
            null
        } else {
            val loaded = try {
                db.getPostEvent(post.id)?.tags?.let { extractQTagEventId(it) }
            } catch (_: Exception) {
                null
            }
            if (qTagCache.size >= MAX_Q_TAG_CACHE) qTagCache.clear()
            qTagCache[normPostId] = loaded.orEmpty()
            loaded
        }
        return fromTag?.takeIf { !it.equals(post.id, ignoreCase = true) }
    }

    /** Clears the in-memory `"q"` tag cache (called on panic wipe). */
    fun clearCache() {
        qTagCache.clear()
    }

    /** Returns distinct lowercase 64-hex pubkeys mentioned via `nostr:npub1…` or `nostr:nprofile1…`. */
    fun extractMentionedPubkeys(text: String): List<String> {
        val out = LinkedHashSet<String>()
        for (match in NOSTR_URI_REGEX.findAll(text)) {
            when (val entity = decode(match.value)) {
                is NostrEntity.Pubkey -> out.add(entity.pubkeyHex)
                is NostrEntity.Profile -> out.add(entity.pubkeyHex)
                else -> Unit
            }
        }
        return out.toList()
    }

    /**
     * Formats [text] for display:
     * - Replaces `nostr:npub1…` and `nostr:nprofile1…` with `@handle` / `@name` from [profiles],
     *   falling back to [FeedKeys.shortNpub].
     * - When [stripQuotedEventId] is non-null, removes embedded `nostr:nevent1…` / `nostr:note1…`
     *   URIs matching that event ID (because the quoted card is rendered below the text).
     */
    fun formatText(
        text: String,
        profiles: Map<String, ProfileData>,
        stripQuotedEventId: String? = null
    ): String {
        if (!text.contains("nostr:", ignoreCase = true)) return text
        val targetQuoteId = stripQuotedEventId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        var strippedAny = false
        val replaced = NOSTR_URI_REGEX.replace(text) { match ->
            when (val entity = decode(match.value)) {
                is NostrEntity.Pubkey -> mentionLabel(entity.pubkeyHex, profiles)
                is NostrEntity.Profile -> mentionLabel(entity.pubkeyHex, profiles)
                is NostrEntity.Note -> {
                    if (targetQuoteId != null && entity.eventIdHex == targetQuoteId) {
                        strippedAny = true
                        ""
                    } else {
                        match.value
                    }
                }
                is NostrEntity.Event -> {
                    if (targetQuoteId != null && entity.eventIdHex == targetQuoteId) {
                        strippedAny = true
                        ""
                    } else {
                        match.value
                    }
                }
                null -> match.value
            }
        }
        return if (strippedAny) tidy(replaced) else replaced
    }

    private fun mentionLabel(pubkeyHex: String, profiles: Map<String, ProfileData>): String {
        val profile = profiles[pubkeyHex]
            ?: profiles.entries.firstOrNull { it.key.equals(pubkeyHex, ignoreCase = true) }?.value
        profile?.shownHandle?.let { return it }
        profile?.shownName?.let { return "@$it" }
        return FeedKeys.shortNpub(pubkeyHex)
    }

    private fun parseNeventTlv(bytes: ByteArray): NostrEntity.Event? {
        var eventIdHex: String? = null
        val relays = ArrayList<String>()
        var authorHex: String? = null
        var kind: Int? = null
        var offset = 0
        while (offset < bytes.size) {
            if (offset + 2 > bytes.size) return null
            val type = bytes[offset].toInt() and 0xFF
            val len = bytes[offset + 1].toInt() and 0xFF
            offset += 2
            if (offset + len > bytes.size) return null
            val value = bytes.copyOfRange(offset, offset + len)
            offset += len
            when (type) {
                0 -> {
                    if (len != 32) return null
                    if (eventIdHex == null) eventIdHex = value.toHexString()
                }
                1 -> {
                    if (len > 0 && relays.size < MAX_RELAYS) {
                        val relay = String(value, Charsets.UTF_8).trim()
                        if (relay.isNotEmpty()) relays.add(relay)
                    }
                }
                2 -> {
                    if (len != 32) return null
                    if (authorHex == null) authorHex = value.toHexString()
                }
                3 -> {
                    if (len != 4) return null
                    if (kind == null) {
                        kind = ((value[0].toInt() and 0xFF) shl 24) or
                            ((value[1].toInt() and 0xFF) shl 16) or
                            ((value[2].toInt() and 0xFF) shl 8) or
                            (value[3].toInt() and 0xFF)
                    }
                }
            }
        }
        val id = eventIdHex ?: return null
        return NostrEntity.Event(eventIdHex = id, relays = relays, authorHex = authorHex, kind = kind)
    }

    private fun parseNprofileTlv(bytes: ByteArray): NostrEntity.Profile? {
        var pubkeyHex: String? = null
        val relays = ArrayList<String>()
        var offset = 0
        while (offset < bytes.size) {
            if (offset + 2 > bytes.size) return null
            val type = bytes[offset].toInt() and 0xFF
            val len = bytes[offset + 1].toInt() and 0xFF
            offset += 2
            if (offset + len > bytes.size) return null
            val value = bytes.copyOfRange(offset, offset + len)
            offset += len
            when (type) {
                0 -> {
                    if (len != 32) return null
                    if (pubkeyHex == null) pubkeyHex = value.toHexString()
                }
                1 -> {
                    if (len > 0 && relays.size < MAX_RELAYS) {
                        val relay = String(value, Charsets.UTF_8).trim()
                        if (relay.isNotEmpty()) relays.add(relay)
                    }
                }
            }
        }
        val pk = pubkeyHex ?: return null
        return NostrEntity.Profile(pubkeyHex = pk, relays = relays)
    }

    private fun tidy(text: String): String =
        text.lines().joinToString("\n") { it.replace(Regex("[ \t]{2,}"), " ").trim() }
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
}
