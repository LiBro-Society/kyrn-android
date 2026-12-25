package app.kyrn.shell

import app.kyrn.feed.FeedKeys
import app.kyrn.feed.ProfileData

internal data class RecipientRow(
    val pubkey: String,
    val name: String,
    val subtitle: String,
    val avatarUrl: String?,
    val isRecent: Boolean,
    val isTypedKey: Boolean
)

internal object RecipientPickerLogic {
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    fun rows(
        recentPubkeys: List<String>,
        follows: Set<String>,
        profiles: Map<String, ProfileData>,
        query: String,
        self: String?,
        maxRows: Int = 200
    ): List<RecipientRow> {
        val selfKey = normalize(self)
        val q = query.trim()

        val seen = HashSet<String>()
        val recentKeys = ArrayList<String>()
        for (raw in recentPubkeys) {
            val key = normalize(raw) ?: continue
            if (key != selfKey && !isBridged(key, profiles) && seen.add(key)) recentKeys += key
        }
        val followKeys = ArrayList<String>()
        for (raw in follows) {
            val key = normalize(raw) ?: continue
            if (key != selfKey && !isBridged(key, profiles) && seen.add(key)) followKeys += key
        }

        val typed = if (q.isEmpty()) null else typedKey(q, selfKey)?.takeUnless { isBridged(it, profiles) }
        val recentRows = recentKeys.filter { it != typed }.map { rowFor(it, isRecent = true, profiles) }
        val followRows = followKeys.filter { it != typed }.map { rowFor(it, isRecent = false, profiles) }
            .sortedBy { it.name.lowercase() }

        val lowerQ = q.lowercase()
        val out = ArrayList<RecipientRow>()
        if (typed != null) out += rowFor(typed, isRecent = false, profiles).copy(isTypedKey = true)
        (recentRows + followRows).filterTo(out) { matches(it, lowerQ) }
        return out.take(maxRows.coerceAtLeast(0))
    }

    private fun isBridged(key: String, profiles: Map<String, ProfileData>): Boolean =
        !DmGating.canMessage(profiles[key])

    private fun typedKey(query: String, selfKey: String?): String? {
        val parsed = FeedKeys.parsePublicKey(query, ownPublicKeyHex = selfKey)
        val hex = (parsed as? FeedKeys.PublicParseResult.Ok)?.publicKeyHex ?: return null
        return hex.takeIf { it != selfKey }
    }

    private fun rowFor(key: String, isRecent: Boolean, profiles: Map<String, ProfileData>): RecipientRow {
        val profile = profiles[key]
        return RecipientRow(
            pubkey = key,
            name = profile?.shownName ?: FeedKeys.shortNpub(key),
            subtitle = FeedKeys.shortNpub(key),
            avatarUrl = profile?.picture?.takeIf { it.startsWith("https://") },
            isRecent = isRecent,
            isTypedKey = false
        )
    }

    private fun matches(row: RecipientRow, lowerQuery: String): Boolean {
        if (lowerQuery.isEmpty()) return true
        return row.name.lowercase().contains(lowerQuery) ||
            row.pubkey.startsWith(lowerQuery) ||
            FeedKeys.npubOf(row.pubkey).startsWith(lowerQuery)
    }

    private fun normalize(raw: String?): String? {
        val key = raw?.trim()?.lowercase() ?: return null
        return key.takeIf { HEX64.matches(it) }
    }
}
