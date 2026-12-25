package app.kyrn.nostr

import android.content.Context
import app.kyrn.feed.FeedAccount
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Base64

object PqOwnPrekeys {
    private const val PREFS = "pq_own_prekeys"
    private const val KEYS_PREFIX = "keys_"
    private const val ELSEWHERE_PREFIX = "elsewhere_"
    private const val RELAY_HELD_PREFIX = "relay_held_"
    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val lock = Any()

    private val _changes = MutableStateFlow(0L)

    val changes: StateFlow<Long> = _changes.asStateFlow()

    enum class Outcome {
        KEPT,

        OWNED_ELSEWHERE,

        RETRY,

        PUBLISHED,

        NOT_PUBLISHED
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile
    internal var accountSource: () -> String? = { FeedAccount.state.value.publicKeyHex }

    private fun currentAccount(): String? =
        accountSource()?.trim()?.lowercase()?.takeIf { HEX64.matches(it) }

    private fun norm(own: String): String? = own.trim().lowercase().takeIf { HEX64.matches(it) }

    @Volatile
    private var relayHeld: Pair<String, ByteArray>? = null

    fun relayHeldKey(own: String): ByteArray? {
        val account = norm(own) ?: return null
        return relayHeld?.takeIf { it.first == account }?.second?.copyOf()
    }

    sealed class RelayHeldLookup {
        class Found(val key: ByteArray) : RelayHeldLookup()
        object Absent : RelayHeldLookup()
        object Error : RelayHeldLookup()
    }

    fun lookupRelayHeld(context: Context, own: String): RelayHeldLookup = synchronized(lock) {
        val account = norm(own) ?: return RelayHeldLookup.Error
        relayHeld?.takeIf { it.first == account }?.let { return RelayHeldLookup.Found(it.second.copyOf()) }
        val encoded = try {
            prefs(context).getString(RELAY_HELD_PREFIX + account, null)
        } catch (_: Exception) {
            return RelayHeldLookup.Error
        } ?: return RelayHeldLookup.Absent
        val bytes = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: Exception) {
            return RelayHeldLookup.Error
        }
        if (bytes.size != PqKeys.PUBLIC_KEY_BYTES) return RelayHeldLookup.Error
        relayHeld = account to bytes.copyOf()
        RelayHeldLookup.Found(bytes)
    }

    fun ownRequiresPqOrError(context: Context, own: String): Boolean? = synchronized(lock) {
        val account = norm(own) ?: return null
        try {
            val sp = prefs(context)
            if (sp.getBoolean(ELSEWHERE_PREFIX + account, false)) return true
            val raw = sp.getString(KEYS_PREFIX + account, null) ?: return false
            raw.split(',').any { HEX64.matches(it) }
        } catch (_: Exception) {
            null
        }
    }

    fun relayHeldKey(context: Context, own: String): ByteArray? =
        (lookupRelayHeld(context, own) as? RelayHeldLookup.Found)?.key

    internal fun setRelayHeldForTests(own: String, key: ByteArray?) {
        synchronized(lock) {
            relayHeld = key?.let { k -> norm(own)?.let { it to k.copyOf() } }
        }
    }

    internal fun clearMemoryForTests() {
        synchronized(lock) {
            relayHeld = null
        }
    }

    private fun saveRelayHeldLocked(context: Context, account: String, key: ByteArray) {
        if (account != currentAccount()) return
        if (key.size != PqKeys.PUBLIC_KEY_BYTES) return
        relayHeld = account to key.copyOf()
        try {
            prefs(context).edit()
                .putString(RELAY_HELD_PREFIX + account, Base64.getEncoder().encodeToString(key))
                .commit()
        } catch (_: Exception) {
        }
    }

    fun publishedKeys(context: Context, own: String): Set<String> = synchronized(lock) {
        val account = norm(own) ?: return emptySet()
        readKeys(context, account).toSet()
    }

    fun recordOwnKey(context: Context, own: String, keyHash: String): Unit = synchronized(lock) {
        val account = norm(own) ?: return
        if (account != currentAccount()) return
        val keys = PqPrekeyLogic.remember(readKeys(context, account), keyHash)
        try {
            prefs(context).edit()
                .putString(KEYS_PREFIX + account, keys.joinToString(","))
                .putBoolean(ELSEWHERE_PREFIX + account, false)
                .commit()
        } catch (_: Exception) {
        }
        _changes.value = _changes.value + 1
    }

    fun markOwnedElsewhere(context: Context, own: String): Unit = synchronized(lock) {
        val account = norm(own) ?: return
        if (account != currentAccount()) return
        try {
            prefs(context).edit().putBoolean(ELSEWHERE_PREFIX + account, true).commit()
        } catch (_: Exception) {
        }
        _changes.value = _changes.value + 1
    }

    fun isOwnedElsewhere(context: Context): Boolean = synchronized(lock) {
        val account = currentAccount() ?: return false
        isOwnedElsewhereLocked(context, account)
    }

    fun isOwnedElsewhere(context: Context, own: String): Boolean = synchronized(lock) {
        val account = norm(own) ?: return false
        isOwnedElsewhereLocked(context, account)
    }

    private fun isOwnedElsewhereLocked(context: Context, account: String): Boolean = try {
        prefs(context).getBoolean(ELSEWHERE_PREFIX + account, false)
    } catch (_: Exception) {
        false
    }

    fun clearOtherOwners(context: Context, keepAccountPubkey: String): Unit = synchronized(lock) {
        val keep = norm(keepAccountPubkey) ?: run {
            wipe(context)
            return
        }
        relayHeld = null
        try {
            val sp = prefs(context)
            val keepKeys = KEYS_PREFIX + keep
            val ed = sp.edit()
            for (k in sp.all.keys) {
                if (k != keepKeys) ed.remove(k)
            }
            ed.commit()
        } catch (_: Exception) {
        }
        _changes.value = _changes.value + 1
    }

    fun wipe(context: Context): Boolean = synchronized(lock) {
        relayHeld = null
        val cleared = try {
            prefs(context).edit().clear().commit()
        } catch (_: Exception) {
            false
        }
        _changes.value = _changes.value + 1
        cleared
    }

    suspend fun <E : Any> syncOwn(
        context: Context,
        own: String,
        ownKey: ByteArray,
        lookup: PqPrekeyLookup,
        nowSec: Long,
        takeOver: Boolean,
        sign: suspend (createdAt: Int) -> E?,
        send: (E) -> Unit
    ): Outcome {
        val account = norm(own) ?: return Outcome.NOT_PUBLISHED
        val ownHash = PqPrekeyLogic.keySha256(ownKey)
        return when (val action = PqPrekeyLogic.decide(ownKey, lookup, nowSec, publishedKeys(context, account), takeOver)) {
            PqPrekeyLogic.Action.Keep -> {
                val committed = synchronized(lock) {
                    if (account != currentAccount()) {
                        false
                    } else {
                        recordOwnKey(context, account, ownHash)
                        saveRelayHeldLocked(context, account, ownKey)
                        true
                    }
                }
                if (committed) Outcome.KEPT else Outcome.NOT_PUBLISHED
            }
            PqPrekeyLogic.Action.OwnedElsewhere -> {
                val committed = synchronized(lock) {
                    if (account != currentAccount()) {
                        false
                    } else {
                        markOwnedElsewhere(context, account)
                        (lookup as? PqPrekeyLookup.Found)?.let {
                            saveRelayHeldLocked(context, account, it.prekey.publicKey)
                        }
                        true
                    }
                }
                if (committed) Outcome.OWNED_ELSEWHERE else Outcome.NOT_PUBLISHED
            }
            PqPrekeyLogic.Action.Retry -> Outcome.RETRY
            is PqPrekeyLogic.Action.Publish -> {
                val signed = sign(action.createdAt)
                if (signed == null) {
                    Outcome.NOT_PUBLISHED
                } else {
                    val committed = synchronized(lock) {
                        if (account != currentAccount()) {
                            false
                        } else {
                            recordOwnKey(context, account, ownHash)
                            saveRelayHeldLocked(context, account, ownKey)
                            true
                        }
                    }
                    if (!committed) {
                        Outcome.NOT_PUBLISHED
                    } else {
                        send(signed)
                        Outcome.PUBLISHED
                    }
                }
            }
        }
    }

    private fun readKeys(context: Context, account: String): List<String> {
        val raw = try {
            prefs(context).getString(KEYS_PREFIX + account, null)
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        return raw.split(',').filter { HEX64.matches(it) }.takeLast(PqPrekeyLogic.MAX_REMEMBERED_KEYS)
    }
}
