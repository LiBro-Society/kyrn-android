package com.bitchat.android.feed

import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/** What we show of someone's kind 0 profile. [raw] keeps every field, including ones we never touch. */
data class ProfileData(
    val name: String?,
    val displayName: String?,
    val about: String?,
    val picture: String?,
    /** Already checked with [KaspaAddress.isValid]; null if absent or not a valid mainnet address. */
    val kaspaAddress: String?,
    val raw: JsonObject
) {
    /** Name to show: display_name, then name. */
    val shownName: String? get() = displayName?.takeIf { it.isNotBlank() } ?: name?.takeIf { it.isNotBlank() }

    /** Readable @handle from kind 0 `name` (or single-token `display_name` when `name` is absent). */
    val shownHandle: String? get() {
        val candidate = name?.takeIf { it.isNotBlank() } ?: displayName?.takeIf { it.isNotBlank() } ?: return null
        val raw = candidate.trim().removePrefix("@")
        if (raw.isEmpty() || raw.length > 32) return null
        if (raw.any { it.isWhitespace() || it.isISOControl() }) return null
        return "@$raw"
    }
}

/** The fields the user edits in the profile screen. Blank means "remove this field". */
data class ProfileEdits(
    val name: String,
    val about: String,
    val picture: String
)

object ProfileMetadata {
    const val KASPA_FIELD = "kaspa_address"
    const val MAX_CONTENT_CHARS = 32_768
    private val gson = GsonBuilder().disableHtmlEscaping().create()

    /** Parses kind 0 content. Returns null if it is not a JSON object. Unknown field types are kept in [ProfileData.raw]. */
    fun parse(content: String): ProfileData? {
        if (content.length > MAX_CONTENT_CHARS) return null
        val obj = try {
            val el = JsonParser.parseString(content)
            if (!el.isJsonObject) return null
            el.asJsonObject
        } catch (e: Exception) {
            return null
        }
        val kaspa = string(obj, KASPA_FIELD)?.trim()?.takeIf { KaspaAddress.isValid(it) }
        return ProfileData(
            name = string(obj, "name"),
            displayName = string(obj, "display_name"),
            about = string(obj, "about"),
            picture = string(obj, "picture"),
            kaspaAddress = kaspa,
            raw = obj
        )
    }

    /**
     * Builds new kind 0 content from the existing profile [base] (null for a brand-new key).
     * Every field we do not edit is copied unchanged, including unknown ones and their order.
     * `kaspa_address` is written only if [kaspaAddress] is a valid address; otherwise it is removed.
     */
    fun buildContent(base: JsonObject?, edits: ProfileEdits, kaspaAddress: String?): String {
        val out = base?.deepCopy() ?: JsonObject()
        val oldName = string(out, "name")
        val name = edits.name.trim()
        setOrRemove(out, "name", name)
        // display_name is only touched if the profile already had one, and then it follows the name
        // when it was the same as the old name; otherwise the other app's choice is respected.
        if (out.has("display_name") && string(out, "display_name") == oldName && oldName != null) {
            setOrRemove(out, "display_name", name)
        }
        setOrRemove(out, "about", edits.about.trim())
        setOrRemove(out, "picture", edits.picture.trim())
        val validKaspa = kaspaAddress?.trim()?.takeIf { KaspaAddress.isValid(it) }
        setOrRemove(out, KASPA_FIELD, validKaspa ?: "")
        return gson.toJson(out)
    }

    private fun string(obj: JsonObject, key: String): String? {
        val el = obj.get(key) ?: return null
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isString) el.asString else null
    }

    private fun setOrRemove(obj: JsonObject, key: String, value: String) {
        if (value.isEmpty()) obj.remove(key) else obj.add(key, JsonPrimitive(value))
    }
}

/** Decides which received kind 0 events to believe. */
object ProfileVerifier {
    private val HEX64_LOWER = Regex("^[0-9a-f]{64}$")
    private val HEX128_LOWER = Regex("^[0-9a-f]{128}$")

    /**
     * True only if the event is a well-formed kind 0, signed (BIP-340, id recomputed) by exactly
     * [expectedPubkeyHex], with sane size.
     */
    fun isAcceptable(event: NostrEvent, expectedPubkeyHex: String): Boolean {
        if (event.kind != NostrKind.METADATA) return false
        if (!HEX64_LOWER.matches(expectedPubkeyHex)) return false
        if (event.pubkey != expectedPubkeyHex) return false
        if (!HEX64_LOWER.matches(event.id)) return false
        val sig = event.sig ?: return false
        if (!HEX128_LOWER.matches(sig)) return false
        if (event.content.length > ProfileMetadata.MAX_CONTENT_CHARS) return false
        if (event.createdAt <= 0) return false
        return event.isValidSignature()
    }

    /** The newer event wins; on equal time the lower id wins (NIP-01). */
    fun newer(current: NostrEvent?, candidate: NostrEvent): NostrEvent {
        if (current == null) return candidate
        return when {
            candidate.createdAt > current.createdAt -> candidate
            candidate.createdAt < current.createdAt -> current
            candidate.id < current.id -> candidate
            else -> current
        }
    }
}
