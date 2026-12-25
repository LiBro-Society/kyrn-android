package app.kyrn.nostr

object Nip17InboxRelays {
    val OWN_INBOX_RELAYS: List<String> = listOf("wss://relay.primal.net", "wss://nos.lol")

    const val MAX_RELAYS = 3

    const val MAX_TAGS_SCANNED = 64

    const val MAX_URL_LENGTH = RelayUrlRule.MAX_URL_LENGTH

    const val MAX_FUTURE_SKEW_SEC = 15 * 60

    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val HEX128 = Regex("^[0-9a-f]{128}$")

    fun normalizeRelayUrl(raw: String?): String? = RelayUrlRule.normalize(raw)

    fun parseVerified(
        event: NostrEvent,
        expectedAuthor: String,
        nowSec: Long = System.currentTimeMillis() / 1000,
        verifySignature: (NostrEvent) -> Boolean = { it.isValidSignature() }
    ): List<String>? {
        return try {
            val author = expectedAuthor.trim().lowercase()
            if (!HEX64.matches(author)) return null
            if (event.kind != NostrKind.DM_RELAY_LIST) return null
            if (event.pubkey != author) return null
            if (!HEX64.matches(event.id)) return null
            val sig = event.sig ?: return null
            if (!HEX128.matches(sig)) return null
            if (event.createdAt < 0 || event.createdAt.toLong() > nowSec + MAX_FUTURE_SKEW_SEC) return null
            if (!verifySignature(event)) return null
            relaysFromTags(event.tags)
        } catch (_: Exception) {
            null
        }
    }

    fun relaysFromTags(tags: List<List<String>>?): List<String> {
        if (tags == null) return emptyList()
        val out = LinkedHashSet<String>()
        for ((index, tag) in tags.withIndex()) {
            if (index >= MAX_TAGS_SCANNED || out.size >= MAX_RELAYS) break
            @Suppress("SENSELESS_COMPARISON")
            if (tag == null || tag.size < 2) continue
            if (tag[0] != "relay") continue
            normalizeRelayUrl(tag[1])?.let(out::add)
        }
        return out.toList()
    }

    fun keepsEveryRelay(tags: List<List<String>>?): Boolean {
        if (tags == null) return true
        if (tags.size > MAX_TAGS_SCANNED) return false
        val urls = LinkedHashSet<String>()
        for (tag in tags) {
            @Suppress("SENSELESS_COMPARISON")
            if (tag == null || tag.size < 2 || tag[0] != "relay") continue
            urls.add(normalizeRelayUrl(tag[1]) ?: return false)
        }
        return urls.size <= MAX_RELAYS
    }

    fun ownListTemplate(
        publicKeyHex: String,
        createdAt: Int = (System.currentTimeMillis() / 1000).toInt(),
        relays: List<String> = OWN_INBOX_RELAYS
    ): NostrEvent =
        NostrEvent(
            pubkey = publicKeyHex.lowercase(),
            createdAt = createdAt,
            kind = NostrKind.DM_RELAY_LIST,
            tags = relays.map { listOf("relay", it) },
            content = ""
        )

    fun sendTargets(kind: DmRecipientKind, recipientInboxRelays: List<String>, pool: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        if (kind == DmRecipientKind.NIP17) {
            recipientInboxRelays.mapNotNull(::normalizeRelayUrl).distinct().take(MAX_RELAYS).forEach(out::add)
        }
        pool.mapNotNull(::normalizeRelayUrl).forEach(out::add)
        return out.toList()
    }

    fun extraSubscriptionRelays(ownListRelays: List<String>, alwaysConnected: Collection<String>): List<String> {
        val known = alwaysConnected.mapNotNull(::normalizeRelayUrl).toSet()
        return ownListRelays.mapNotNull(::normalizeRelayUrl).distinct().filter { it !in known }.take(MAX_RELAYS)
    }
}
