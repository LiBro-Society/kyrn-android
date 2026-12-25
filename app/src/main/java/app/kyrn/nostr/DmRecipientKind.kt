package app.kyrn.nostr

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser

enum class DmRecipientKind {
    APP_PQ,

    APP_CLASSIC,

    NIP17,

    UNKNOWN;

    val getsAppPackets: Boolean get() = this == APP_PQ || this == APP_CLASSIC
}

sealed class DmInboxLookup {
    data class Found(val relays: List<String>, val eventId: String = "", val complete: Boolean = true) : DmInboxLookup()
    object None : DmInboxLookup()
    object Failed : DmInboxLookup()
}

data class DmRecipientEntry(
    val kind: DmRecipientKind,
    val inboxRelays: List<String>,
    val checkedAtMs: Long
)

object DmRecipientResolver {
    const val CACHE_TTL_MS: Long = 24L * 60 * 60 * 1000

    fun isFresh(entry: DmRecipientEntry?, nowMs: Long): Boolean {
        if (entry == null || entry.checkedAtMs <= 0L) return false
        val age = nowMs - entry.checkedAtMs
        return age in 0 until CACHE_TTL_MS
    }

    fun resolve(
        cached: DmRecipientEntry?,
        hasValidPrekey: Boolean,
        isAppContact: Boolean,
        lookup: DmInboxLookup?,
        nowMs: Long
    ): DmRecipientEntry {
        val answered = lookup is DmInboxLookup.Found || lookup is DmInboxLookup.None
        val relays = when (lookup) {
            is DmInboxLookup.Found ->
                lookup.relays.mapNotNull(Nip17InboxRelays::normalizeRelayUrl).distinct().take(Nip17InboxRelays.MAX_RELAYS)
            DmInboxLookup.None -> emptyList()
            DmInboxLookup.Failed, null -> cached?.inboxRelays.orEmpty()
        }
        val checkedAt = if (answered) nowMs else cached?.checkedAtMs ?: 0L
        val kind = when {
            cached?.kind == DmRecipientKind.APP_PQ -> DmRecipientKind.APP_PQ
            hasValidPrekey -> DmRecipientKind.APP_PQ
            isAppContact -> DmRecipientKind.APP_CLASSIC
            answered -> if (relays.isNotEmpty()) DmRecipientKind.NIP17 else DmRecipientKind.UNKNOWN
            cached == null -> DmRecipientKind.UNKNOWN
            cached.kind == DmRecipientKind.APP_CLASSIC ->
                if (relays.isNotEmpty()) DmRecipientKind.NIP17 else DmRecipientKind.UNKNOWN
            else -> cached.kind
        }
        return DmRecipientEntry(kind, relays, checkedAt)
    }
}

data class DmRecipientBook(
    val appContacts: List<String> = emptyList(),
    val entries: Map<String, DmRecipientEntry> = emptyMap(),
    val ownListDone: Boolean = false,
    val ownExtraRelays: List<String> = emptyList(),
    val ownMadeIds: List<String> = emptyList(),
    val ownMadeRelays: List<String> = emptyList()
) {
    val ownMade: OwnMadeList get() = OwnMadeList(ownMadeIds, ownMadeRelays)

    fun withOwnListMade(eventId: String, relays: List<String>): DmRecipientBook {
        val id = eventId.trim().lowercase()
        if (!HEX64.matches(id)) return this
        return copy(
            ownListDone = true,
            ownExtraRelays = emptyList(),
            ownMadeIds = (ownMadeIds - id + id).takeLast(MAX_MADE_IDS),
            ownMadeRelays = relays.mapNotNull(Nip17InboxRelays::normalizeRelayUrl).distinct().take(Nip17InboxRelays.MAX_RELAYS)
        )
    }

    fun withOwnListForeign(extraRelays: List<String>): DmRecipientBook = copy(
        ownListDone = true,
        ownExtraRelays = extraRelays.take(Nip17InboxRelays.MAX_RELAYS),
        ownMadeIds = emptyList(),
        ownMadeRelays = emptyList()
    )

    fun withAppContact(pubkey: String): DmRecipientBook {
        val key = pubkey.trim().lowercase()
        if (!HEX64.matches(key)) return this
        if (key in appContacts) return this
        return copy(appContacts = (appContacts + key).takeLast(MAX_APP_CONTACTS))
    }

    fun withEntry(pubkey: String, entry: DmRecipientEntry): DmRecipientBook {
        val key = pubkey.trim().lowercase()
        if (!HEX64.matches(key)) return this
        val next = LinkedHashMap(entries)
        next.remove(key)
        next[key] = entry
        while (next.size > MAX_ENTRIES) next.remove(next.keys.first())
        return copy(entries = next)
    }

    fun toJson(): String {
        val o = JsonObject()
        o.add("app", gson.toJsonTree(appContacts))
        val e = JsonObject()
        entries.forEach { (k, v) ->
            val item = JsonObject()
            item.addProperty("k", v.kind.name)
            item.add("r", gson.toJsonTree(v.inboxRelays))
            item.addProperty("t", v.checkedAtMs)
            e.add(k, item)
        }
        o.add("kinds", e)
        o.addProperty("own", ownListDone)
        o.add("ownExtra", gson.toJsonTree(ownExtraRelays))
        o.add("ownMade", gson.toJsonTree(ownMadeIds))
        o.add("ownMadeRelays", gson.toJsonTree(ownMadeRelays))
        return gson.toJson(o)
    }

    companion object {
        const val MAX_APP_CONTACTS = 2000
        const val MAX_ENTRIES = 500
        const val MAX_MADE_IDS = 5
        private val HEX64 = Regex("^[0-9a-f]{64}$")
        private val gson = Gson()

        fun fromJson(raw: String?): DmRecipientBook {
            if (raw.isNullOrBlank()) return DmRecipientBook()
            return try {
                val o = JsonParser.parseString(raw).asJsonObject
                val app = o.getAsJsonArray("app")?.mapNotNull { el ->
                    runCatching { el.asString.lowercase() }.getOrNull()?.takeIf { HEX64.matches(it) }
                }.orEmpty().distinct().takeLast(MAX_APP_CONTACTS)
                val entries = LinkedHashMap<String, DmRecipientEntry>()
                o.getAsJsonObject("kinds")?.entrySet()?.forEach { (k, v) ->
                    val key = k.lowercase()
                    if (!HEX64.matches(key) || entries.size >= MAX_ENTRIES) return@forEach
                    runCatching {
                        val item = v.asJsonObject
                        val kind = DmRecipientKind.valueOf(item.get("k").asString)
                        val relays = item.getAsJsonArray("r")?.mapNotNull { r ->
                            Nip17InboxRelays.normalizeRelayUrl(runCatching { r.asString }.getOrNull())
                        }.orEmpty().distinct().take(Nip17InboxRelays.MAX_RELAYS)
                        val t = item.get("t")?.asLong ?: 0L
                        entries[key] = DmRecipientEntry(kind, relays, t)
                    }
                }
                val own = runCatching { o.get("own")?.asBoolean }.getOrNull() ?: false
                val extra = o.getAsJsonArray("ownExtra")?.mapNotNull { r ->
                    Nip17InboxRelays.normalizeRelayUrl(runCatching { r.asString }.getOrNull())
                }.orEmpty().distinct().take(Nip17InboxRelays.MAX_RELAYS)
                val madeIds = runCatching {
                    o.getAsJsonArray("ownMade")?.mapNotNull { el ->
                        runCatching { el.asString.lowercase() }.getOrNull()?.takeIf { HEX64.matches(it) }
                    }
                }.getOrNull().orEmpty().distinct().takeLast(MAX_MADE_IDS)
                val madeRelays = if (madeIds.isEmpty()) emptyList() else runCatching {
                    o.getAsJsonArray("ownMadeRelays")?.mapNotNull { r ->
                        Nip17InboxRelays.normalizeRelayUrl(runCatching { r.asString }.getOrNull())
                    }
                }.getOrNull().orEmpty().distinct().take(Nip17InboxRelays.MAX_RELAYS)
                DmRecipientBook(app, entries, own, extra, madeIds, madeRelays)
            } catch (_: Exception) {
                DmRecipientBook()
            }
        }
    }
}
