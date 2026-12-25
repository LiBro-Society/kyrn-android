package app.kyrn.nostr

import android.content.Context
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedNetwork
import app.kyrn.services.VerifiedAccountBindings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object DmRecipients {
    private const val PREFS = "dm_recipients"
    private const val KEY_PREFIX = "book_"
    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val lock = Any()

    @Volatile
    private var cache: Pair<String, DmRecipientBook>? = null

    private val _changes = MutableStateFlow(0L)

    val changes: StateFlow<Long> = _changes.asStateFlow()

    @Volatile
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    @Volatile
    internal var accountSource: () -> String? = { FeedAccount.state.value.publicKeyHex }

    @Volatile
    internal var inboxFetcher: suspend (Context, String) -> DmInboxLookup =
        { context, key -> FeedNetwork.fetchDmInboxRelays(context, key) }

    @Volatile
    internal var prekeyFetcher: suspend (Context, String) -> PqPrekeyLookup =
        { context, key -> FeedNetwork.fetchPqPrekey(context, key) }

    private fun ownPubkey(): String? =
        accountSource()?.trim()?.lowercase()?.takeIf { HEX64.matches(it) }

    private fun load(context: Context, own: String): DmRecipientBook = synchronized(lock) {
        cache?.takeIf { it.first == own }?.let { return it.second }
        val raw = try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PREFIX + own, null)
        } catch (_: Exception) {
            null
        }
        val book = DmRecipientBook.fromJson(raw)
        cache = own to book
        book
    }

    private fun update(context: Context, own: String, change: (DmRecipientBook) -> DmRecipientBook) = synchronized(lock) {
        val before = load(context, own)
        val after = change(before)
        if (after == before) return
        cache = own to after
        _changes.value = _changes.value + 1
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_PREFIX + own, after.toJson()).apply()
        } catch (_: Exception) {
        }
    }

    fun recordAppContact(context: Context, senderPubkey: String) {
        val own = ownPubkey() ?: return
        val key = senderPubkey.trim().lowercase()
        if (!HEX64.matches(key) || key == own) return
        update(context, own) { it.withAppContact(key) }
    }

    fun isAppContact(context: Context, pubkey: String): Boolean {
        val key = pubkey.trim().lowercase()
        if (!HEX64.matches(key)) return false
        val own = ownPubkey() ?: return false
        if (key in load(context, own).appContacts) return true
        return try { VerifiedAccountBindings.hasVerifiedAccount(context, key) } catch (_: Exception) { false }
    }

    fun cachedKindInMemory(pubkey: String): DmRecipientKind? {
        val key = pubkey.trim().lowercase()
        val own = ownPubkey() ?: return DmRecipientKind.UNKNOWN
        val book = cache?.takeIf { it.first == own }?.second ?: return null
        val pinned = PqPins.hasPinInMemory(own, key) ?: return null
        val cached = book.entries[key]
        val isApp = key in book.appContacts
        return DmRecipientResolver.resolve(cached, pinned, isApp, null, nowMs()).kind
    }

    fun cachedKind(context: Context, pubkey: String): DmRecipientKind {
        val key = pubkey.trim().lowercase()
        val own = ownPubkey() ?: return DmRecipientKind.UNKNOWN
        val cached = load(context, own).entries[key]
        val pinned = PqPins.hasPin(context, own, key)
        return DmRecipientResolver.resolve(cached, pinned, isAppContact(context, key), null, nowMs()).kind
    }

    suspend fun entryForSend(context: Context, pubkey: String, allowFetch: Boolean): DmRecipientEntry {
        val key = pubkey.trim().lowercase()
        val own = ownPubkey() ?: return DmRecipientEntry(DmRecipientKind.UNKNOWN, emptyList(), 0L)
        val cached = load(context, own).entries[key]
        val app = isAppContact(context, key)
        val now = nowMs()
        val lookup = if (allowFetch && HEX64.matches(key) && !DmRecipientResolver.isFresh(cached, now)) {
            coroutineScope {
                val prekey = async { fetchPrekey(context, key) }
                val inbox = try { inboxFetcher(context, key) } catch (_: Exception) { DmInboxLookup.Failed }
                val found = prekey.await()
                if (found is PqPrekeyLookup.Found) PqPins.apply(context, own, key, found.prekey)
                if (found !is PqPrekeyLookup.Failed) PqPrekeyRecheck.noteChecked(own, key)
                inbox
            }
        } else {
            null
        }
        val resolved = DmRecipientResolver.resolve(cached, PqPins.hasPin(context, own, key), app, lookup, now)
        if (HEX64.matches(key) && resolved != cached && ownPubkey() == own) {
            update(context, own) { it.withEntry(key, resolved) }
        }
        return resolved
    }

    private suspend fun fetchPrekey(context: Context, key: String): PqPrekeyLookup = try {
        prekeyFetcher(context, key)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        PqPrekeyLookup.Failed
    }

    suspend fun refreshOnChatOpen(context: Context, pubkey: String) {
        entryForSend(context, pubkey, allowFetch = true)
    }

    fun isOwnListDone(context: Context): Boolean {
        val own = ownPubkey() ?: return false
        return load(context, own).ownListDone
    }

    fun ownExtraRelays(context: Context): List<String> {
        val own = ownPubkey() ?: return emptyList()
        return load(context, own).ownExtraRelays
    }

    fun ownMadeList(context: Context): OwnMadeList {
        val own = ownPubkey() ?: return OwnMadeList()
        return load(context, own).ownMade
    }

    fun ownListNeedsUpdate(context: Context, inbox: Collection<String>): Boolean =
        OwnInboxListLogic.needsUpdate(ownMadeList(context), inbox)

    fun markOwnListForeign(context: Context, ownPubkeyHex: String, extraRelays: List<String>) {
        val own = ownPubkeyHex.trim().lowercase()
        if (!HEX64.matches(own) || own != ownPubkey()) return
        update(context, own) { it.withOwnListForeign(extraRelays) }
    }

    fun markOwnListMade(context: Context, ownPubkeyHex: String, eventId: String, relays: List<String>) {
        val own = ownPubkeyHex.trim().lowercase()
        if (!HEX64.matches(own) || own != ownPubkey()) return
        update(context, own) { it.withOwnListMade(eventId, relays) }
    }

    fun clearOtherOwners(context: Context, keepAccountPubkey: String): Unit = synchronized(lock) {
        val keep = keepAccountPubkey.trim().lowercase().takeIf { HEX64.matches(it) } ?: run {
            wipe(context)
            return
        }
        if (cache?.first != keep) cache = null
        _changes.value = _changes.value + 1
        try {
            val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val keepKey = KEY_PREFIX + keep
            val ed = sp.edit()
            for (k in sp.all.keys) {
                if (k != keepKey) ed.remove(k)
            }
            ed.commit()
        } catch (_: Exception) {
        }
    }

    fun wipe(context: Context): Boolean = synchronized(lock) {
        cache = null
        _changes.value = _changes.value + 1
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        } catch (_: Exception) {
            false
        }
    }
}
