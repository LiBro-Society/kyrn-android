package app.kyrn.feed

import android.content.Context
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrFilter
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.RelayPool
import app.kyrn.nostr.PerRelayVerifyBudget
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.delay
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object CategoryPacks {
    data class CategoryPack(
        @SerializedName("id") val id: String,
        @SerializedName("title") val title: String,
        @SerializedName("pubkeys") val pubkeys: List<String>,
        @SerializedName("createdAt") val createdAt: Int,
        @SerializedName("eventId") val eventId: String
    )

    private const val PREFS_NAME = "category_packs"
    private const val KEY_JSON = "packs_json"
    private const val KEY_CACHED_AT_MS = "cached_at_ms"

    const val PREFIX = "cat-"
    const val MAX_CATEGORIES = 24
    const val MAX_AUTHORS_PER_CATEGORY = 20
    const val MAX_TITLE_CHARS = 48
    const val CACHE_TTL_MS = 12 * 60 * 60 * 1000L
    const val FETCH_TIMEOUT_MS = 3_000L
    const val MIN_CREATED_AT = 1_700_000_000L
    const val MAX_FUTURE_SKEW_SEC = 15L * 60
    private const val PER_RELAY_VERIFY_CAP = 48

    private val CAT_ID_REGEX = Regex("^[a-z0-9_-]{1,32}$")
    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val HEX128 = Regex("^[0-9a-f]{128}$")
    private val gson = Gson()
    private val listType = object : TypeToken<List<CategoryPack>>() {}.type

    fun parseCategoryPack(
        event: NostrEvent,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): CategoryPack? {
        if (event.kind != NostrKind.FOLLOW_PACK) return null
        if (event.tags.size > 64) return null
        val created = event.createdAt.toLong()
        if (created < MIN_CREATED_AT || created > nowSec + MAX_FUTURE_SKEW_SEC) return null
        val dTags = event.tags.filter { it.size >= 2 && it[0] == "d" && it[1].isNotBlank() }
        if (dTags.size != 1) return null
        val dTag = dTags[0][1].trim().lowercase(Locale.ROOT)
        if (!dTag.startsWith(PREFIX)) return null
        val catId = dTag.removePrefix(PREFIX)
        if (!CAT_ID_REGEX.matches(catId)) return null

        val rawTitle = event.tags
            .firstOrNull { it.size >= 2 && it[0] == "title" && it[1].isNotBlank() }
            ?.get(1)
            ?.trim()
            ?.filter { !it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt() }
            ?.take(MAX_TITLE_CHARS)
            .orEmpty()
        val title = rawTitle.ifBlank { catId.replaceFirstChar { it.uppercase(Locale.ROOT) } }

        val pubkeys = event.tags
            .asSequence()
            .filter { it.size >= 2 && it[0] == "p" }
            .map { it[1].trim().lowercase(Locale.ROOT) }
            .filter { HEX64.matches(it) }
            .distinct()
            .take(MAX_AUTHORS_PER_CATEGORY)
            .toList()
        if (pubkeys.isEmpty()) return null

        return CategoryPack(
            id = catId,
            title = title,
            pubkeys = pubkeys,
            createdAt = event.createdAt,
            eventId = event.id
        )
    }

    fun isCacheStale(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean = try {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cachedAt = prefs.getLong(KEY_CACHED_AT_MS, 0L)
        cachedAt <= 0L || nowMs < cachedAt || nowMs - cachedAt >= CACHE_TTL_MS
    } catch (_: Exception) {
        true
    }

    fun loadCached(context: Context): List<CategoryPack> = try {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_JSON, null).orEmpty()
        if (raw.isBlank() || raw.length > 64 * 1024) return emptyList()
        val parsed: List<CategoryPack>? = gson.fromJson(raw, listType)
        parsed.orEmpty()
            .filter {
                CAT_ID_REGEX.matches(it.id) &&
                    it.pubkeys.isNotEmpty() &&
                    it.createdAt.toLong() >= MIN_CREATED_AT &&
                    HEX64.matches(it.eventId)
            }
            .map { p ->
                p.copy(
                    title = p.title.filter { !it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt() }
                        .take(MAX_TITLE_CHARS),
                    pubkeys = p.pubkeys.map { it.trim().lowercase(Locale.ROOT) }
                        .filter { HEX64.matches(it) }
                        .distinct()
                        .take(MAX_AUTHORS_PER_CATEGORY)
                )
            }
            .filter { it.pubkeys.isNotEmpty() }
            .take(MAX_CATEGORIES)
    } catch (_: Exception) {
        emptyList()
    }

    fun discoveryAuthors(context: Context?): List<String> {
        if (context != null) {
            val cached = loadCached(context)
            if (cached.isNotEmpty()) {
                return cached.flatMap { it.pubkeys }.distinct()
            }
        }
        return StarterPacks.currentStarterFollows(context)
    }

    private fun saveCached(context: Context, packs: List<CategoryPack>) {
        try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(KEY_JSON, gson.toJson(packs.take(MAX_CATEGORIES)))
                .putLong(KEY_CACHED_AT_MS, System.currentTimeMillis())
                .apply()
        } catch (_: Exception) {
        }
    }

    suspend fun fetchFromRelays(
        context: Context,
        relays: List<String>,
        timeoutMs: Long = FETCH_TIMEOUT_MS
    ): List<CategoryPack>? {
        val curators = StarterPacks.CURATOR_PUBKEYS
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { HEX64.matches(it) }
            .distinct()
        if (curators.isEmpty()) return null
        val curatorSet = curators.toSet()
        val ordered = StarterPacks.packRelayOrder(relays)
        val app = context.applicationContext
        val relayManager = RelayPool.getInstance(app)

        val filter = NostrFilter.Builder()
            .authors(*curators.toTypedArray())
            .kinds(NostrKind.FOLLOW_PACK)
            .limit(40)
            .build()

        val bestById = ConcurrentHashMap<String, CategoryPack>()
        val startedAt = System.currentTimeMillis()
        val nowSec = startedAt / 1000L

        suspend fun ask(targets: List<String>, waitMs: Long, stopWhenDisconnected: Boolean) {
            if (targets.isEmpty() || waitMs <= 0L) return
            val eoseRelays = ConcurrentHashMap.newKeySet<String>()
            val budget = PerRelayVerifyBudget(
                perRelayMax = PER_RELAY_VERIFY_CAP,
                globalMax = maxOf(128, targets.size * PER_RELAY_VERIFY_CAP)
            )
            val subId = relayManager.subscribe(
                filter = filter,
                handler = { _ -> },
                targetRelayUrls = targets,
                owner = FeedNetwork.OWNER,
                observeOnly = true,
                onRelayEvent = { relayUrl, ev ->
                    val sig = ev.sig ?: return@subscribe
                    if (!HEX64.matches(ev.pubkey) || ev.pubkey !in curatorSet) return@subscribe
                    if (!HEX64.matches(ev.id) || !HEX128.matches(sig)) return@subscribe
                    val parsed = parseCategoryPack(ev, nowSec) ?: return@subscribe
                    if (!budget.tryAcquire(relayUrl, ev.id)) return@subscribe
                    if (!ev.isValidSignature()) return@subscribe
                    budget.markVerified(ev.id)
                    bestById.compute(parsed.id) { _, cur ->
                        if (cur == null ||
                            parsed.createdAt > cur.createdAt ||
                            (parsed.createdAt == cur.createdAt && parsed.eventId < cur.eventId)
                        ) parsed else cur
                    }
                },
                onEose = { r -> eoseRelays.add(r) }
            )
            try {
                var waited = 0L
                while (waited < waitMs) {
                    delay(150)
                    waited += 150
                    if (stopWhenDisconnected) {
                        if (eoseRelays.isNotEmpty()) break
                        if (waited >= 600 &&
                            relayManager.relays.value.none { it.url.trimEnd('/') in targets.map { t -> t.trimEnd('/') } && it.isConnected }
                        ) break
                    } else {
                        if (eoseRelays.size >= targets.size) break
                    }
                }
            } finally {
                try { relayManager.unsubscribe(subId) } catch (_: Exception) { }
            }
        }

        ask(ordered.take(1), minOf(StarterPacks.PACK_RELAY_FIRST_MS, timeoutMs), stopWhenDisconnected = true)
        if (bestById.isEmpty()) {
            val left = timeoutMs - (System.currentTimeMillis() - startedAt)
            ask(ordered.drop(1), left, stopWhenDisconnected = false)
        }

        if (bestById.isEmpty()) return null
        val merged = mergeWithExisting(loadCached(app), bestById.values)
        saveCached(app, merged)
        return merged
    }

    internal fun mergeWithExisting(
        existing: List<CategoryPack>,
        incoming: Collection<CategoryPack>
    ): List<CategoryPack> {
        val byId = LinkedHashMap<String, CategoryPack>()
        for (p in existing) {
            byId[p.id] = p
        }
        for (p in incoming) {
            val cur = byId[p.id]
            if (cur == null ||
                p.createdAt > cur.createdAt ||
                (p.createdAt == cur.createdAt && p.eventId < cur.eventId)
            ) {
                byId[p.id] = p
            }
        }
        return byId.values.sortedBy { it.id }.take(MAX_CATEGORIES)
    }
}
