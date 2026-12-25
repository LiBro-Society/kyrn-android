package app.kyrn.feed

import app.kyrn.base.Eip55
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

data class ProfileData(
    val name: String?,
    val displayName: String?,
    val about: String?,
    val picture: String?,
    val kaspaAddress: String?,
    val raw: JsonObject,
    val baseAddress: String? = null,
    val hasProxyTag: Boolean = false,
    val proxySource: ProxySource? = null,
    val nip05: String? = null
) {
    val shownName: String? get() = displayName?.takeIf { it.isNotBlank() } ?: name?.takeIf { it.isNotBlank() }

    val shownHandle: String? get() {
        val candidate = name?.takeIf { it.isNotBlank() } ?: displayName?.takeIf { it.isNotBlank() } ?: return null
        val raw = candidate.trim().removePrefix("@")
        if (raw.isEmpty() || raw.length > 32) return null
        if (raw.any { it.isWhitespace() || it.isISOControl() }) return null
        return "@$raw"
    }
}

enum class ProxySource { BLUESKY, MASTODON }

data class ProfileEdits(
    val name: String,
    val about: String,
    val picture: String,
    val nip05: String? = null
)

object ProfileMetadata {
    const val KASPA_FIELD = "kaspa_address"
    const val BASE_FIELD = "base_address"
    const val NIP05_FIELD = "nip05"
    const val MAX_CONTENT_CHARS = 32_768
    private val gson = GsonBuilder().disableHtmlEscaping().create()

    internal fun parseValidBaseAddress(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        val addr20 = Eip55.parse(trimmed) ?: return null
        if (Eip55.isZeroAddress(addr20)) return null
        return Eip55.checksum(addr20)
    }

    fun parse(event: NostrEvent): ProfileData? = parse(event.content, event.tags)

    fun parse(content: String): ProfileData? = parse(content, emptyList())

    fun parse(content: String, tags: List<List<String>>): ProfileData? {
        if (content.length > MAX_CONTENT_CHARS) return null
        val obj = try {
            val el = JsonParser.parseString(content)
            if (!el.isJsonObject) return null
            el.asJsonObject
        } catch (e: Exception) {
            return null
        }
        val kaspa = string(obj, KASPA_FIELD)?.trim()?.takeIf { KaspaAddress.isValid(it) }
        val base = parseValidBaseAddress(string(obj, BASE_FIELD))
        val nip05 = string(obj, NIP05_FIELD)?.trim()?.takeIf { it.isNotEmpty() }
        val hasProxyTag = tags.any { tag ->
            tag.isNotEmpty() && tag[0].equals("proxy", ignoreCase = true)
        }
        val proxySource = proxySourceOf(tags)
        return ProfileData(
            name = string(obj, "name"),
            displayName = string(obj, "display_name"),
            about = string(obj, "about"),
            picture = string(obj, "picture"),
            kaspaAddress = kaspa,
            raw = obj,
            baseAddress = base,
            hasProxyTag = hasProxyTag,
            proxySource = proxySource,
            nip05 = nip05
        )
    }

    fun proxySourceOf(tags: List<List<String>>): ProxySource? {
        for (tag in tags) {
            if (tag.size < 3 || !tag[0].equals("proxy", ignoreCase = true)) continue
            when (tag[2].trim().lowercase()) {
                "atproto" -> return ProxySource.BLUESKY
                "activitypub" -> return ProxySource.MASTODON
            }
        }
        return null
    }

    fun buildContent(
        base: JsonObject?,
        edits: ProfileEdits,
        kaspaAddress: String?,
        baseAddress: String? = null
    ): String {
        val out = base?.deepCopy() ?: JsonObject()
        val oldName = string(out, "name")
        val name = edits.name.trim()
        setOrRemove(out, "name", name)
        if (out.has("display_name") && string(out, "display_name") == oldName && oldName != null) {
            setOrRemove(out, "display_name", name)
        }
        setOrRemove(out, "about", edits.about.trim())
        setOrRemove(out, "picture", edits.picture.trim())
        if (edits.nip05 != null) {
            setOrRemove(out, NIP05_FIELD, edits.nip05.trim())
        }
        val validKaspa = kaspaAddress?.trim()?.takeIf { KaspaAddress.isValid(it) }
        setOrRemove(out, KASPA_FIELD, validKaspa ?: "")
        val validBase = parseValidBaseAddress(baseAddress)
        setOrRemove(out, BASE_FIELD, validBase ?: "")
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

object ProfileVerifier {
    private val HEX64_LOWER = Regex("^[0-9a-f]{64}$")
    private val HEX128_LOWER = Regex("^[0-9a-f]{128}$")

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
