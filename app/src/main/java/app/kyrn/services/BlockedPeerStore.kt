package app.kyrn.services

import android.content.Context
import android.content.SharedPreferences
import kotlin.random.Random

object BlockedPeerStore {
    private const val PREFS_NAME = "kyrn_chat_prefs"
    private const val KEY_NICKNAME = "nickname"
    private const val KEY_BLOCKED_PEERS = "blocked_peers"
    private const val KEY_BLOCKED_ACCOUNTS = "blocked_accounts"
    private const val MAX_BLOCKED_ENTRIES = 1_000

    private val lock = Any()
    private val blockedPeers = LinkedHashSet<String>()
    private val blockedAccounts = LinkedHashSet<String>()
    @Volatile
    private var loaded = false

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(context: Context) = synchronized(lock) {
        val p = prefs(context)
        blockedPeers.clear()
        p.getStringSet(KEY_BLOCKED_PEERS, emptySet())
            ?.mapNotNullTo(blockedPeers) { it.trim().lowercase().takeIf(String::isNotEmpty) }
        blockedAccounts.clear()
        p.getStringSet(KEY_BLOCKED_ACCOUNTS, emptySet())
            ?.mapNotNullTo(blockedAccounts) { it.trim().lowercase().takeIf(String::isNotEmpty) }
        loaded = true
    }

    fun loadNickname(context: Context): String {
        val p = prefs(context)
        val saved = p.getString(KEY_NICKNAME, null)?.trim()?.takeIf(String::isNotEmpty)
        if (saved != null) return saved
        val generated = "anon${Random.nextInt(1000, 9999)}"
        p.edit().putString(KEY_NICKNAME, generated).apply()
        return generated
    }

    fun saveNickname(context: Context, nickname: String) {
        prefs(context).edit().putString(KEY_NICKNAME, nickname.trim()).apply()
    }

    fun isPeerBlocked(context: Context, id: String): Boolean {
        if (!loaded) load(context)
        val norm = id.trim().lowercase()
        if (norm.isEmpty()) return false
        return synchronized(lock) { norm in blockedPeers }
    }

    fun isAccountBlocked(context: Context, pubkeyHex: String): Boolean {
        if (!loaded) load(context)
        val norm = pubkeyHex.trim().lowercase()
        if (norm.isEmpty()) return false
        return synchronized(lock) { norm in blockedAccounts }
    }

    fun blockPeer(context: Context, id: String) {
        val norm = id.trim().lowercase()
        if (norm.isEmpty()) return
        synchronized(lock) {
            if (!loaded) load(context)
            blockedPeers.add(norm)
            while (blockedPeers.size > MAX_BLOCKED_ENTRIES) {
                blockedPeers.iterator().let { it.next(); it.remove() }
            }
            prefs(context).edit().putStringSet(KEY_BLOCKED_PEERS, HashSet(blockedPeers)).apply()
        }
    }

    fun blockAccount(context: Context, pubkeyHex: String) {
        val norm = pubkeyHex.trim().lowercase()
        if (norm.isEmpty()) return
        synchronized(lock) {
            if (!loaded) load(context)
            blockedAccounts.add(norm)
            while (blockedAccounts.size > MAX_BLOCKED_ENTRIES) {
                blockedAccounts.iterator().let { it.next(); it.remove() }
            }
            prefs(context).edit().putStringSet(KEY_BLOCKED_ACCOUNTS, HashSet(blockedAccounts)).apply()
        }
    }

    fun unblockAccount(context: Context, pubkeyHex: String) {
        val norm = pubkeyHex.trim().lowercase()
        if (norm.isEmpty()) return
        synchronized(lock) {
            if (!loaded) load(context)
            if (blockedAccounts.remove(norm)) {
                prefs(context).edit().putStringSet(KEY_BLOCKED_ACCOUNTS, HashSet(blockedAccounts)).apply()
            }
        }
    }

    fun clearAll(context: Context): Boolean {
        val app = context.applicationContext
        synchronized(lock) {
            blockedPeers.clear()
            blockedAccounts.clear()
            loaded = false
        }
        return runCatching {
            app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        }.getOrDefault(false)
    }
}
