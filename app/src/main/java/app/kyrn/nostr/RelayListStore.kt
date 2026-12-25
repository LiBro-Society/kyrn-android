package app.kyrn.nostr

import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class EffectiveRelays(
    val pool: List<String>,
    val inbox: List<String>,
    val fromList: Boolean,
    val fallback: Boolean
)

class RelayListState(
    private val storage: Storage,
    private val pinnedKeys: () -> Collection<String> = { RelayListConfig.SIGNER_PUBKEYS },
    private val nowSec: () -> Long = { System.currentTimeMillis() / 1000 },
    private val minCreatedAt: Long = RelayListConfig.MIN_CREATED_AT,
    private val builtInPool: List<String> = BUILT_IN_POOL,
    private val builtInInbox: List<String> = Nip17InboxRelays.OWN_INBOX_RELAYS,
    private val floor: String = RelayListConfig.FLOOR_RELAY
) {
    interface Storage {
        fun read(): String?
        fun write(json: String?)

        fun readInboxHistory(): String? = null
        fun writeInboxHistory(json: String?) {}
    }

    private val lock = Any()
    private var accepted: RemoteRelayList.Result.Accepted? = null
    private var fallback = false

    private var fallbackSinceMs = 0L

    private var inboxHistory: List<List<String>>? = null

    private val _effective = MutableStateFlow(compute(null, false))
    val effective: StateFlow<EffectiveRelays> = _effective.asStateFlow()

    fun load() = synchronized(lock) {
        val json = try { storage.read() } catch (_: Exception) { null }
        val result = if (json == null) null else RemoteRelayList.parse(json, pinnedKeys(), nowSec(), minCreatedAt)
        accepted = result as? RemoteRelayList.Result.Accepted
        fallback = false
        inboxHistory = null
        accepted?.let { rememberInbox(it.inbox) }
        publish()
    }

    fun offer(eventJson: String): Boolean = synchronized(lock) {
        val result = RemoteRelayList.parse(eventJson, pinnedKeys(), nowSec(), minCreatedAt)
        val incoming = result as? RemoteRelayList.Result.Accepted ?: return false
        if (!RemoteRelayList.shouldReplace(accepted, incoming)) return false
        try { storage.write(eventJson) } catch (_: Exception) { }
        accepted = incoming
        fallback = false
        rememberInbox(incoming.inbox)
        publish()
        true
    }

    fun onHealthUpdated(droppedOutSince: (url: String, sinceMs: Long) -> Boolean): Unit = synchronized(lock) {
        val list = accepted ?: return
        if (fallback) return
        val others = list.pool.filter { it != floor }
        if (others.isNotEmpty() && others.all { droppedOutSince(it, fallbackSinceMs) }) {
            fallback = true
            publish()
        }
    }

    fun recheck(nowMs: Long) = synchronized(lock) {
        fallbackSinceMs = nowMs
        if (fallback) {
            fallback = false
            publish()
        }
    }

    fun current(): RemoteRelayList.Result.Accepted? = synchronized(lock) { accepted }

    fun knownInboxSets(): List<List<String>> = synchronized(lock) {
        (listOf(builtInInbox, _effective.value.inbox) + history()).distinctBy { it.toSet() }
    }

    private fun history(): List<List<String>> = inboxHistory ?: InboxSetHistory.decode(
        try { storage.readInboxHistory() } catch (_: Exception) { null }
    ).also { inboxHistory = it }

    private fun rememberInbox(inbox: List<String>) {
        val before = history()
        val after = InboxSetHistory.add(before, inbox)
        if (after == before) return
        inboxHistory = after
        try { storage.writeInboxHistory(InboxSetHistory.encode(after)) } catch (_: Exception) { }
    }

    fun wipe() = synchronized(lock) {
        try { storage.write(null) } catch (_: Exception) { }
        try { storage.writeInboxHistory(null) } catch (_: Exception) { }
        inboxHistory = emptyList()
        accepted = null
        fallback = false
        fallbackSinceMs = 0L
        publish()
    }

    private fun publish() {
        _effective.value = compute(accepted, fallback)
    }

    private fun compute(list: RemoteRelayList.Result.Accepted?, useBuiltInPool: Boolean): EffectiveRelays {
        if (list == null) return EffectiveRelays(builtInPool, builtInInbox, fromList = false, fallback = false)
        val pool = if (useBuiltInPool) builtInPool else (listOf(floor) + list.pool).distinct()
        return EffectiveRelays(pool, list.inbox, fromList = true, fallback = useBuiltInPool)
    }

    companion object {
        val BUILT_IN_POOL: List<String> = listOf(
            RelayListConfig.FLOOR_RELAY,
            "wss://relay.primal.net",
            "wss://relay.nostr.net",
            "wss://nos.lol",
            "wss://nostr.mom",
            "wss://relay.snort.social"
        )
    }
}

object InboxSetHistory {
    const val MAX = 8

    fun add(history: List<List<String>>, inbox: List<String>): List<List<String>> {
        val set = clean(inbox) ?: return history
        return (history.filter { it.toSet() != set.toSet() } + listOf(set)).takeLast(MAX)
    }

    fun encode(history: List<List<String>>): String {
        val outer = JsonArray()
        history.forEach { set -> outer.add(JsonArray().also { a -> set.forEach { url -> a.add(url) } }) }
        return outer.toString()
    }

    fun decode(json: String?): List<List<String>> {
        if (json.isNullOrBlank()) return emptyList()
        val outer = try { JsonParser.parseString(json).asJsonArray } catch (_: Exception) { return emptyList() }
        var out = emptyList<List<String>>()
        outer.forEach { el ->
            val urls = try { el.asJsonArray.map { u -> u.asString } } catch (_: Exception) { return@forEach }
            out = add(out, urls)
        }
        return out
    }

    private fun clean(inbox: List<String>): List<String>? = inbox
        .map { Nip17InboxRelays.normalizeRelayUrl(it) ?: return null }
        .distinct()
        .takeIf { it.size in 1..RemoteRelayList.MAX_INBOX }
}

object RelayListStore {
    private const val PREFS = "relay_list"
    private const val KEY_EVENT = "event_json"
    private const val KEY_INBOX_HISTORY = "inbox_history"

    @Volatile private var appContext: Context? = null
    @Volatile private var loaded = false

    private val state = RelayListState(object : RelayListState.Storage {
        override fun read(): String? = appContext
            ?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.getString(KEY_EVENT, null)

        override fun write(json: String?) {
            val prefs = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return
            if (json == null) prefs.edit().remove(KEY_EVENT).commit() else prefs.edit().putString(KEY_EVENT, json).apply()
        }

        override fun readInboxHistory(): String? = appContext
            ?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.getString(KEY_INBOX_HISTORY, null)

        override fun writeInboxHistory(json: String?) {
            val prefs = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return
            if (json == null) {
                prefs.edit().remove(KEY_INBOX_HISTORY).commit()
            } else {
                prefs.edit().putString(KEY_INBOX_HISTORY, json).apply()
            }
        }
    })

    val effective: StateFlow<EffectiveRelays> get() = state.effective

    fun pool(): List<String> = state.effective.value.pool
    fun inbox(): List<String> = state.effective.value.inbox

    fun knownInboxSets(context: Context): List<List<String>> {
        ensureLoaded(context)
        return state.knownInboxSets()
    }

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            appContext = context.applicationContext
            state.load()
            loaded = true
        }
    }

    fun offer(event: NostrEvent): Boolean =
        try { state.offer(RemoteRelayList.toJson(event)) } catch (_: Exception) { false }

    fun onHealthUpdated(droppedOutSince: (String, Long) -> Boolean) = state.onHealthUpdated(droppedOutSince)

    fun recheck(nowMs: Long = System.currentTimeMillis()) = state.recheck(nowMs)

    fun wipe(context: Context) {
        if (appContext == null) appContext = context.applicationContext
        state.wipe()
    }
}

object RelayListLogic {
    fun removedRelays(before: Set<String>, now: Set<String>): Set<String> =
        before - now - RelayListConfig.FLOOR_RELAY

    fun relaysOf(lists: EffectiveRelays): Set<String> = (lists.pool + lists.inbox).toSet()

    data class Change(val added: Set<String>, val removed: Set<String>)

    fun change(before: Set<String>, now: Set<String>): Change? =
        if (before == now) null else Change(now - before, removedRelays(before, now))

    fun fetchQuorum(poolSize: Int): Int = minOf(RelayListConfig.FETCH_MIN_RELAYS, poolSize).coerceAtLeast(1)

    fun connectedPoolCount(connected: Collection<String>, pool: Collection<String>): Int {
        val poolSet = pool.toSet()
        return connected.toSet().count { it in poolSet }
    }
}
