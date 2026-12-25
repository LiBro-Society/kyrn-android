package app.kyrn.feed

import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.RelayUrlRule

object Nip65RelayList {
    const val MAX_EXTRA_RELAYS_PER_AUTHOR = 3
    const val MAX_TOTAL_FEED_RELAYS = 12
    const val MAX_TAGS = 256

    data class RelayEntry(
        val url: String,
        val read: Boolean,
        val write: Boolean
    )

    fun normalizeRelayUrl(raw: String?): String? = RelayUrlRule.normalize(raw)

    fun parse(event: NostrEvent): List<RelayEntry> {
        if (event.kind != NostrKind.RELAY_LIST) return emptyList()
        val byUrl = LinkedHashMap<String, RelayEntry>()
        event.tags.take(MAX_TAGS).forEach { tag ->
            if (tag.size < 2 || tag[0] != "r") return@forEach
            val url = normalizeRelayUrl(tag[1]) ?: return@forEach
            val marker = tag.getOrNull(2)?.trim()?.lowercase().orEmpty()
            val (read, write) = when (marker) {
                "" -> true to true
                "read" -> true to false
                "write" -> false to true
                else -> return@forEach
            }
            val prev = byUrl[url]
            byUrl[url] = if (prev == null) {
                RelayEntry(url, read, write)
            } else {
                RelayEntry(url, prev.read || read, prev.write || write)
            }
        }
        return byUrl.values.toList()
    }

    fun ownWriteRelays(entries: List<RelayEntry>): List<String> =
        entries.filter { it.write }.map { it.url }.distinct()

    fun capAuthorWriteRelays(
        entries: List<RelayEntry>,
        defaultRelays: Collection<String>,
        maxExtraPerAuthor: Int = MAX_EXTRA_RELAYS_PER_AUTHOR
    ): List<String> {
        val defaults = defaultRelays.mapNotNull { normalizeRelayUrl(it) }.toSet()
        return entries
            .filter { it.write && it.url !in defaults }
            .map { it.url }
            .distinct()
            .take(maxExtraPerAuthor)
    }

    fun targetRelaysForOwnPublish(
        kind: Int,
        defaultRelays: List<String>,
        directoryRelays: List<String>,
        entries: List<RelayEntry>
    ): List<String> {
        val base = buildList {
            defaultRelays.mapNotNull(::normalizeRelayUrl).forEach(::add)
            ownWriteRelays(entries).forEach(::add)
            if (kind == NostrKind.METADATA || kind == NostrKind.CONTACTS || kind == NostrKind.RELAY_LIST ||
                kind == NostrKind.DM_RELAY_LIST
            ) {
                directoryRelays.mapNotNull(::normalizeRelayUrl).forEach(::add)
            }
        }
        return base.distinct()
    }

    fun targetRelaysForFeedRead(
        defaultRelays: List<String>,
        followedRelayLists: Map<String, List<RelayEntry>>,
        followedPubkeys: Collection<String>,
        maxExtraPerAuthor: Int = MAX_EXTRA_RELAYS_PER_AUTHOR,
        maxTotalRelays: Int = MAX_TOTAL_FEED_RELAYS
    ): List<String> {
        val out = LinkedHashSet<String>()
        val normalizedDefaults = defaultRelays.mapNotNull(::normalizeRelayUrl)
        out.addAll(normalizedDefaults)
        for (pk in followedPubkeys) {
            if (out.size >= maxTotalRelays) break
            val authorEntries = followedRelayLists[pk.trim().lowercase()] ?: continue
            val extra = capAuthorWriteRelays(authorEntries, normalizedDefaults, maxExtraPerAuthor)
            for (url in extra) {
                if (out.size >= maxTotalRelays) break
                out.add(url)
            }
        }
        return out.toList()
    }
}
