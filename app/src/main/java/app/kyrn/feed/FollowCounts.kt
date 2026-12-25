package app.kyrn.feed

import android.content.Context
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrFilter
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.RelayPool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

data class FollowerCount(val count: Int, val capped: Boolean)

object FollowCounts {
    const val QUERY_LIMIT = 500

    private const val OWNER = "follow-counts"
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    fun followedBy(event: NostrEvent): Set<String> =
        event.tags.asSequence()
            .filter { it.size >= 2 && it[0] == "p" }
            .map { it[1].trim().lowercase() }
            .filter { HEX64.matches(it) }
            .toSet()

    fun followingCount(contactLists: List<NostrEvent>, author: String): Int? {
        val newest = contactLists
            .filter { it.kind == NostrKind.CONTACTS && it.pubkey.equals(author, ignoreCase = true) }
            .maxWithOrNull(compareBy<NostrEvent> { it.createdAt }.thenByDescending { it.id })
            ?: return null
        return followedBy(newest).filter { !it.equals(author, ignoreCase = true) }.size
    }

    fun followerCount(contactLists: List<NostrEvent>, target: String, limit: Int = QUERY_LIMIT): FollowerCount {
        val t = target.lowercase()
        val newestPerAuthor = HashMap<String, NostrEvent>()
        for (ev in contactLists) {
            if (ev.kind != NostrKind.CONTACTS) continue
            val author = ev.pubkey.lowercase()
            if (author == t) continue
            val cur = newestPerAuthor[author]
            if (cur == null || ev.createdAt > cur.createdAt || (ev.createdAt == cur.createdAt && ev.id < cur.id)) {
                newestPerAuthor[author] = ev
            }
        }
        val count = newestPerAuthor.values.count { t in followedBy(it) }
        return FollowerCount(count, capped = contactLists.size >= limit)
    }

    fun format(count: Int, capped: Boolean = false): String {
        val digits = count.toString()
        val grouped = digits.reversed().chunked(3).joinToString(",").reversed()
        return if (capped) "$grouped+" else grouped
    }

    fun newFollowers(contactLists: List<NostrEvent>, target: String): List<Pair<String, Int>> {
        val t = target.lowercase()
        val newest = HashMap<String, NostrEvent>()
        for (ev in contactLists) {
            if (ev.kind != NostrKind.CONTACTS) continue
            val author = ev.pubkey.lowercase()
            if (author == t) continue
            val cur = newest[author]
            if (cur == null || ev.createdAt > cur.createdAt || (ev.createdAt == cur.createdAt && ev.id < cur.id)) newest[author] = ev
        }
        return newest.values.filter { t in followedBy(it) }.map { it.pubkey.lowercase() to it.createdAt }
            .sortedByDescending { it.second }
    }

    suspend fun fetchFollowers(context: Context, target: String, timeoutMs: Long = 6_000): FollowerCount? =
        fetchFollowerEvents(context, target, timeoutMs)?.let { (verified, hitCap) ->
            followerCount(verified, target.lowercase()).copy(capped = hitCap)
        }

    suspend fun fetchFollowerEvents(context: Context, target: String, timeoutMs: Long = 6_000): Pair<List<NostrEvent>, Boolean>? =
        withContext(Dispatchers.IO) {
            val t = target.lowercase()
            if (!HEX64.matches(t)) return@withContext null
            val m = RelayPool.getInstance(context)
            val relays = FeedNetwork.feedReadRelays(context)
            val found = ConcurrentHashMap<String, NostrEvent>()
            val eose = ConcurrentHashMap.newKeySet<String>()
            val subId = m.subscribe(
                filter = NostrFilter.Builder().kinds(NostrKind.CONTACTS).tagP(t).limit(QUERY_LIMIT).build(),
                handler = { ev -> if (ev.kind == NostrKind.CONTACTS) found[ev.id] = ev },
                targetRelayUrls = relays,
                owner = OWNER,
                observeOnly = true,
                onEose = { r -> eose.add(r) }
            )
            try {
                var waited = 0L
                while (waited < timeoutMs) {
                    delay(250)
                    waited += 250
                    val connected = m.relays.value.count { it.url in relays && it.isConnected }
                    if (waited >= 1_250 && connected > 0 && eose.size >= connected) break
                }
            } finally {
                try { m.unsubscribe(subId) } catch (_: Exception) { }
            }
            if (eose.isEmpty() && found.isEmpty()) return@withContext null
            found.values.filter { it.sig != null && it.isValidSignature() } to (found.size >= QUERY_LIMIT)
        }
}
