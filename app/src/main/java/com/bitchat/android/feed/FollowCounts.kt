package com.bitchat.android.feed

import android.content.Context
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrFilter
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.nostr.NostrRelayManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** A follower count. [capped] means the real number is at least [count] (the query hit its limit). */
data class FollowerCount(val count: Int, val capped: Boolean)

/**
 * Follow counts the way other Nostr apps show them.
 *
 * - **Following** = the number of distinct people in the newest kind 3 (contact list) of the account.
 * - **Followers** = the number of distinct authors whose newest kind 3 on the queried relays lists the
 *   account, from a capped `#p` query ([QUERY_LIMIT] events). NIP-45 `COUNT` would be exact on relays that
 *   support it, but the relay layer has no COUNT path yet; see the handover for the cost.
 */
object FollowCounts {
    /** Most kind 3 events one followers query asks for. Reaching it shows as "500+". */
    const val QUERY_LIMIT = 500

    private const val OWNER = "follow-counts"
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    /** Distinct valid pubkeys in a contact list's `p` tags, lower case. */
    fun followedBy(event: NostrEvent): Set<String> =
        event.tags.asSequence()
            .filter { it.size >= 2 && it[0] == "p" }
            .map { it[1].trim().lowercase() }
            .filter { HEX64.matches(it) }
            .toSet()

    /** Following count from the newest of the given kind 3 events of one author. */
    fun followingCount(contactLists: List<NostrEvent>, author: String): Int? {
        val newest = contactLists
            .filter { it.kind == NostrKind.CONTACTS && it.pubkey.equals(author, ignoreCase = true) }
            .maxWithOrNull(compareBy<NostrEvent> { it.createdAt }.thenByDescending { it.id })
            ?: return null
        return followedBy(newest).filter { !it.equals(author, ignoreCase = true) }.size
    }

    /**
     * Followers of [target] from kind 3 events that name them. Only each author's newest list counts, and a
     * newer list that dropped [target] removes that author. [limit] is the cap the query used.
     */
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

    /** "1,204" style text; a capped count reads "500+". */
    fun format(count: Int, capped: Boolean = false): String {
        val digits = count.toString()
        val grouped = digits.reversed().chunked(3).joinToString(",").reversed()
        return if (capped) "$grouped+" else grouped
    }

    /** The newest kind 3 of each author that lists [target], with its time: who followed you and when. Never yourself. */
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

    /** Fetches and counts followers from the feed relays. Returns null when no relay answered at all. */
    suspend fun fetchFollowers(context: Context, target: String, timeoutMs: Long = 6_000): FollowerCount? =
        fetchFollowerEvents(context, target, timeoutMs)?.let { (verified, hitCap) ->
            followerCount(verified, target.lowercase()).copy(capped = hitCap)
        }

    /** The signed kind 3 events that list [target] (capped at [QUERY_LIMIT]), and whether the query hit its cap. Null when no relay answered. */
    suspend fun fetchFollowerEvents(context: Context, target: String, timeoutMs: Long = 6_000): Pair<List<NostrEvent>, Boolean>? =
        withContext(Dispatchers.IO) {
            val t = target.lowercase()
            if (!HEX64.matches(t)) return@withContext null
            val m = NostrRelayManager.getInstance(context)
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
            // Only events whose signature checks out.
            found.values.filter { it.sig != null && it.isValidSignature() } to (found.size >= QUERY_LIMIT)
        }
}
