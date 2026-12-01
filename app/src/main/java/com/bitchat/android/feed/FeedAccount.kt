package com.bitchat.android.feed

import android.content.Context
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.model.LocalAccountBinding
import com.bitchat.android.nostr.NostrCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The single 32-byte master account used across the public Nostr feed, Nostr DMs,
 * and mesh identity binding (0xE2/0xE3); the built-in Kaspa wallet uses its own
 * separately stored 32-byte BIP-39/BIP-32 seed.
 *
 * The private key lives only in [SecureIdentityStateManager] (encrypted preferences). Nothing in
 * this class logs a key, puts one on the clipboard or shows one; [privateKeyHex] is for signing
 * and the backup screen only.
 */
object FeedAccount {
    private const val SECRET_KEY = "feed_account_privkey_hex"
    private const val LEGACY_NOSTR_KEY = "nostr_private_key"
    private const val WALLET_SEED_KEY = "wallet_seed_hex"
    private const val PREFS = "feed_account"
    private const val P_CREATED_HERE = "created_here"
    private const val P_BACKUP_OPENED = "backup_opened"
    private const val P_WALLET_BACKED_UP = "wallet_backed_up"
    private const val P_KASPA_IN_PROFILE = "kaspa_in_profile"
    private const val P_PROFILE_JSON = "own_profile_json"
    private const val P_PROFILE_AT = "own_profile_created_at"
    private const val P_FOLLOWS_SYNCED = "follows_synced"
    private const val P_CONTACTS_JSON = "own_contacts_event_json"
    private const val P_CONTACTS_AT = "own_contacts_created_at"
    private const val P_RELAY_LIST_SYNCED = "relay_list_synced"
    private const val P_LEGACY_KEY_REPLACED = "legacy_nostr_key_replaced_notice"
    /** Minimum gap between background retries of a secure store that failed to open. */
    private const val STORE_REOPEN_RETRY_MS = 30_000L
    const val WALLET_UNREADABLE_MESSAGE =
        "Wallet can't be read on this phone. Restore a backup file here, or use your 24 words in another Kaspa wallet (such as Kaspium or Kaspa NG) — this app can't import 24 words."
    const val RESTORE_OVER_UNREADABLE_WALLET_MESSAGE =
        "This phone's current wallet can't be read. Restoring replaces it; you can still use its 24 words in another Kaspa wallet."

    /**
     * When the wallet seed is unreadable but the account key is still readable, replacing the wallet
     * with a different key (sign-in) or a backup of another account (restore) also replaces that
     * readable account, so the confirmation must say so, and warn when it has no backup.
     */
    fun replacesReadableAccountMessage(backupOpened: Boolean, restoring: Boolean): String {
        val lead = if (restoring) {
            "This phone's account key can still be read. If this backup is for a different account, restoring also replaces that account"
        } else {
            "This phone's wallet can't be read, but its account key can. Signing in with this key also replaces the current account"
        }
        return if (backupOpened) {
            "$lead."
        } else {
            "$lead, which has no backup yet. You will lose access to it unless its key is saved somewhere else."
        }
    }

    private data class BindingCacheKey(
        val peerIdHex: String,
        val nostrPubHex: String?,
        val noiseHash: Int,
        val signingHash: Int
    )

    data class State(
        val loaded: Boolean = false,
        val publicKeyHex: String? = null,
        /** True if the key was generated on this phone (no older profile can exist elsewhere). */
        val createdHere: Boolean = false,
        val backupOpened: Boolean = false,
        val walletBackedUp: Boolean = false,
        val walletUnreadable: Boolean = false,
        val wiping: Boolean = false
    ) {
        val hasAccount: Boolean get() = publicKeyHex != null
    }

    private sealed class SecureReadResult {
        data class Present(val value: String) : SecureReadResult()
        data object Absent : SecureReadResult()
        data object Unreadable : SecureReadResult()
    }

    /** KEPT: a valid seed was already stored. REPLACED: a fresh seed was written and read back. */
    private enum class WalletSeedResult { KEPT, REPLACED, UNREADABLE }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val _walletUnreadableNotice = MutableStateFlow(false)
    val walletUnreadableNotice: StateFlow<Boolean> = _walletUnreadableNotice

    private val _kaspaInProfile = MutableStateFlow(false)
    /** User's choice to put the Kaspa address in the public profile. Default off. */
    val kaspaInProfile: StateFlow<Boolean> = _kaspaInProfile

    private val _ownProfileJson = MutableStateFlow<String?>(null)
    /** Last profile JSON we published or fetched for this account (public data). */
    val ownProfileJson: StateFlow<String?> = _ownProfileJson

    private val _legacyKeyReplacedNotice = MutableStateFlow(false)
    val legacyKeyReplacedNotice: StateFlow<Boolean> = _legacyKeyReplacedNotice

    internal data class WalletKeyCacheEntry(
        val seedHex: String,
        val wallet: com.bitchat.android.kaspa.core.KaspaWalletKey.DerivedWallet
    ) {
        override fun toString(): String = "WalletKeyCacheEntry(address=${wallet.address})"
    }

    private val lock = Any()
    private val wipeMutex = Mutex()
    private var wipeDepth = 0
    private var externalPanicDepth = 0
    private var cachedSecure: SecureIdentityStateManager? = null
    @Volatile private var initialized = false
    @Volatile private var cachedBindingKey: BindingCacheKey? = null
    @Volatile private var cachedWalletKey: WalletKeyCacheEntry? = null
    @Volatile private var walletNoticeDismissed = false
    /** Monotonic time (ms) of the last background store open that failed; null when none is pending. */
    @Volatile private var lastStoreOpenFailureAtMs: Long? = null
    internal var secureProvider: ((Context) -> SecureIdentityStateManager)? = null
        set(value) {
            synchronized(lock) {
                field = value
                cachedSecure = null
                lastStoreOpenFailureAtMs = null
            }
        }
    internal var beforeWalletSeedWriteHookForTests: (() -> Unit)? = null
    internal var assetWordlistOpener: ((Context) -> java.io.InputStream) = { ctx ->
        ctx.assets.open("bip39-wordlist-english.txt")
    }

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun isWipingLocked(): Boolean = wipeDepth > 0 || externalPanicDepth > 0

    private fun clearCachedWalletKeyLocked() {
        cachedWalletKey?.wallet?.privateKey?.fill(0)
        cachedWalletKey = null
    }

    private fun openSecureStore(app: Context): SecureIdentityStateManager =
        secureProvider?.invoke(app) ?: SecureIdentityStateManager(app)

    /**
     * Returns the cached secure store, opening it if needed. Every open runs under [lock]: an open
     * outside it could race the delete / reopen / put-back of an unreadable store and adopt a stale
     * handle.
     *
     * While a failed open is recent, background callers (privateKeyHex, polls) get the cached
     * unreadable store back instead of retrying the Keystore under [lock] on every call.
     * Explicit actions (init, create, import, restore, wipe) pass [force] to retry at once.
     */
    private fun secureLocked(app: Context, force: Boolean = false): SecureIdentityStateManager {
        val existing = cachedSecure
        if (existing != null && !existing.isUnreadableBackingStore) return existing
        if (existing != null && !force && isReopenThrottled()) return existing
        val created = openSecureStore(app)
        cachedSecure = created
        lastStoreOpenFailureAtMs = if (created.isUnreadableBackingStore) monotonicMs() else null
        return created
    }

    private fun isReopenThrottled(): Boolean {
        val last = lastStoreOpenFailureAtMs ?: return false
        return monotonicMs() - last < STORE_REOPEN_RETRY_MS
    }

    /**
     * The "wallet unavailable" notice is raised once per unreadable episode. After the user
     * dismisses it, background polls that find the same unreadable state do not raise it again;
     * a readable reload (or a store/restore/wipe) ends the episode.
     */
    private fun setWalletUnreadableNotice(unreadable: Boolean) {
        if (unreadable) {
            if (!walletNoticeDismissed) _walletUnreadableNotice.value = true
        } else {
            walletNoticeDismissed = false
            _walletUnreadableNotice.value = false
        }
    }

    private fun secure(c: Context): SecureIdentityStateManager = synchronized(lock) {
        secureLocked(c.applicationContext)
    }

    private class ReopenedSecureStore(
        val sec: SecureIdentityStateManager,
        /** Copy of the unreadable store file, put back unless new keys are committed. Null if none. */
        val aside: java.io.File?
    )

    private fun secureStoreFile(app: Context): java.io.File? =
        app.applicationInfo?.dataDir?.let {
            java.io.File(it, "shared_prefs/${SecureIdentityStateManager.PREFS_NAME}.xml")
        }

    private fun asideCopies(app: Context): List<java.io.File> =
        app.noBackupFilesDir?.listFiles { f ->
            f.name.startsWith("${SecureIdentityStateManager.PREFS_NAME}.unreadable-") && f.name.endsWith(".keep")
        }?.toList().orEmpty()

    /**
     * Replaces an unreadable secure store with an empty one without losing the old file.
     * Retries the open once first (the failure may have been transient). Otherwise copies the
     * unreadable file aside, deletes and reopens the store, and returns the copy so the caller can
     * put it back via [finishAsideLocked] if no new keys get committed. Returns null (store left
     * as it was) if the copy or the reopen fails.
     */
    private fun reopenUnreadableSecureStoreLocked(app: Context): ReopenedSecureStore? {
        cachedSecure = null
        val retried = try { openSecureStore(app) } catch (_: Exception) { null }
        if (retried != null && !retried.isUnreadableBackingStore) {
            cachedSecure = retried
            return ReopenedSecureStore(retried, null)
        }
        cachedSecure = null
        var aside: java.io.File? = null
        // If the file location is unknown, it can't be kept aside, so don't delete anything.
        val file = secureStoreFile(app) ?: return null
        if (file.exists()) {
            val copy = java.io.File(
                app.noBackupFilesDir,
                "${SecureIdentityStateManager.PREFS_NAME}.unreadable-${System.currentTimeMillis()}.keep"
            )
            try {
                file.copyTo(copy, overwrite = true)
                if (copy.length() != file.length()) {
                    copy.delete()
                    return null
                }
            } catch (_: Exception) {
                try { copy.delete() } catch (_: Exception) { }
                return null
            }
            aside = copy
        }
        try {
            app.deleteSharedPreferences(SecureIdentityStateManager.PREFS_NAME)
        } catch (_: Exception) { }
        val reopened = try {
            secureLocked(app)
        } catch (_: Exception) {
            null
        }
        if (reopened == null || reopened.isUnreadableBackingStore) {
            putAsideBackLocked(app, aside)
            return null
        }
        return ReopenedSecureStore(reopened, aside)
    }

    /** Puts an aside copy back as the secure store file (dropping any empty store opened meanwhile). */
    private fun putAsideBackLocked(app: Context, aside: java.io.File?) {
        cachedSecure = null
        if (aside == null) return
        val file = secureStoreFile(app) ?: return
        try {
            // Clears the in-memory SharedPreferences cache entry as well as any new file.
            app.deleteSharedPreferences(SecureIdentityStateManager.PREFS_NAME)
        } catch (_: Exception) { }
        try {
            file.parentFile?.mkdirs()
            aside.copyTo(file, overwrite = true)
            if (file.length() == aside.length()) aside.delete()
        } catch (_: Exception) { }
    }

    /** Deletes the aside copy once new keys are committed and read back; otherwise puts it back. */
    private fun finishAsideLocked(app: Context, aside: java.io.File?, committed: Boolean) {
        if (aside == null) return
        if (committed) {
            try { aside.delete() } catch (_: Exception) { }
        } else {
            putAsideBackLocked(app, aside)
        }
    }

    private fun readSecureKey(
        sec: SecureIdentityStateManager,
        key: String,
        validator: (String) -> Boolean
    ): SecureReadResult {
        if (sec.isUnreadableBackingStore) return SecureReadResult.Unreadable
        val exists = try {
            sec.hasSecureValue(key)
        } catch (_: Exception) {
            return SecureReadResult.Unreadable
        }
        if (!exists) return SecureReadResult.Absent
        val raw = try {
            sec.getSecureValue(key)
        } catch (_: Exception) {
            return SecureReadResult.Unreadable
        }?.trim()?.lowercase()
        return if (raw != null && validator(raw)) {
            SecureReadResult.Present(raw)
        } else {
            SecureReadResult.Unreadable
        }
    }

    private fun readKeyAndRollback(
        sec: SecureIdentityStateManager,
        key: String,
        validator: (String) -> Boolean
    ): Pair<SecureReadResult, RollbackSlot> {
        if (sec.isUnreadableBackingStore) {
            return SecureReadResult.Unreadable to RollbackSlot.Unreadable
        }
        val exists = try {
            sec.hasSecureValue(key)
        } catch (_: Exception) {
            return SecureReadResult.Unreadable to RollbackSlot.Unreadable
        }
        if (!exists) return SecureReadResult.Absent to RollbackSlot.Known(null)
        val raw = try {
            sec.getSecureValue(key)
        } catch (_: Exception) {
            return SecureReadResult.Unreadable to RollbackSlot.Unreadable
        }
        val norm = raw?.trim()?.lowercase()
        val read = if (norm != null && validator(norm)) {
            SecureReadResult.Present(norm)
        } else {
            SecureReadResult.Unreadable
        }
        return read to RollbackSlot.Known(raw)
    }

    private fun reloadStateFromDiskLocked(app: Context, sec: SecureIdentityStateManager?) {
        val p = prefs(app)
        var hex: String? = null
        var walletUnreadable = false
        var createdHere = p.getBoolean(P_CREATED_HERE, false)
        var backupOpened = p.getBoolean(P_BACKUP_OPENED, false)
        var walletBackedUp = p.getBoolean(P_WALLET_BACKED_UP, false)

        if (sec == null || sec.isUnreadableBackingStore) {
            walletUnreadable = true
        } else {
            when (val secretRead = readSecureKey(sec, SECRET_KEY) { NostrCrypto.isValidPrivateKey(it) }) {
                is SecureReadResult.Present -> {
                    hex = secretRead.value
                    try {
                        val legacyRead = readSecureKey(sec, LEGACY_NOSTR_KEY) { NostrCrypto.isValidPrivateKey(it) }
                        if (legacyRead is SecureReadResult.Present &&
                            !legacyRead.value.equals(hex, ignoreCase = true)
                        ) {
                            p.edit().putBoolean(P_LEGACY_KEY_REPLACED, true).apply()
                        }
                        if (legacyRead is SecureReadResult.Absent ||
                            (legacyRead is SecureReadResult.Present && !legacyRead.value.equals(hex, ignoreCase = true))
                        ) {
                            sec.storeSecureValue(LEGACY_NOSTR_KEY, hex)
                        }
                    } catch (_: Exception) { }
                }
                is SecureReadResult.Unreadable -> {
                    // Stored entry cannot be read or validated: leave it untouched and keep account unavailable.
                    walletUnreadable = true
                }
                is SecureReadResult.Absent -> {
                    when (val legacyRead = readSecureKey(sec, LEGACY_NOSTR_KEY) { NostrCrypto.isValidPrivateKey(it) }) {
                        is SecureReadResult.Present -> {
                            hex = legacyRead.value
                            createdHere = p.getBoolean(P_CREATED_HERE, true)
                            backupOpened = p.getBoolean(P_BACKUP_OPENED, false)
                            try {
                                sec.storeSecureValue(SECRET_KEY, hex)
                                p.edit().putBoolean(P_CREATED_HERE, createdHere)
                                    .putBoolean(P_BACKUP_OPENED, backupOpened)
                                    .apply()
                            } catch (_: Exception) { }
                        }
                        is SecureReadResult.Unreadable -> {
                            walletUnreadable = true
                        }
                        is SecureReadResult.Absent -> {
                            // Leave pub == null on a fresh install so WelcomeSheet lets the user
                            // choose a name or import/restore an existing account before generating keys.
                        }
                    }
                }
            }
            if (hex != null && ensureWalletSeedLocked(sec, overwriteUnreadable = false) == WalletSeedResult.UNREADABLE) {
                walletUnreadable = true
            }
        }

        val pub = hex?.takeIf { NostrCrypto.isValidPrivateKey(it) }?.let {
            try { NostrCrypto.derivePublicKey(it) } catch (_: Exception) { null }
        }
        _kaspaInProfile.value = p.getBoolean(P_KASPA_IN_PROFILE, false)
        _ownProfileJson.value = p.getString(P_PROFILE_JSON, null)
        _legacyKeyReplacedNotice.value = p.getBoolean(P_LEGACY_KEY_REPLACED, false)
        setWalletUnreadableNotice(walletUnreadable)
        _state.value = State(
            loaded = true,
            publicKeyHex = pub,
            createdHere = pub != null && createdHere,
            backupOpened = pub != null && backupOpened,
            walletBackedUp = pub != null && walletBackedUp,
            walletUnreadable = walletUnreadable,
            wiping = isWipingLocked()
        )
        if (sec != null && !sec.isUnreadableBackingStore) {
            initialized = true
            lastStoreOpenFailureAtMs = null
        }
    }

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    /** Loads the stored account (migrating a legacy key if present). Safe off main thread. */
    fun ensureInit(context: Context) {
        LocalAccountBinding.verifier = AccountBinding::verify
        if (initialized) return
        // While the store can't be opened, background callers (wallet/Nostr polls) retry at most
        // once per STORE_REOPEN_RETRY_MS instead of re-running a failing Keystore open on every call.
        // Explicit actions (create/import/restore/wipe) still open the store themselves (force = true).
        if (_state.value.loaded && isReopenThrottled()) return
        val app = context.applicationContext
        synchronized(lock) {
            if (initialized) return
            if (_state.value.loaded && isReopenThrottled()) return
            val sec = try { secureLocked(app, force = true) } catch (_: Exception) { null }
            reloadStateFromDiskLocked(app, sec)
            if (!initialized) lastStoreOpenFailureAtMs = monotonicMs()
        }
    }

    /**
     * Marks an external panic wipe (e.g. `ChatViewModel.performPanicClearAllData()`) in progress
     * so `WelcomeSheet` stays hidden and concurrent account creation/import/restore are serialized
     * or blocked until [endExternalPanicWipe] runs after cryptographic teardown completes.
     */
    suspend fun beginExternalPanicWipe() {
        wipeMutex.withLock {
            synchronized(lock) {
                externalPanicDepth++
                _state.value = _state.value.copy(wiping = true)
            }
        }
    }

    /** Releases the external panic wipe guard set by [beginExternalPanicWipe]. */
    fun endExternalPanicWipe() {
        synchronized(lock) {
            if (externalPanicDepth > 0) externalPanicDepth--
            if (!isWipingLocked()) {
                val cur = _state.value
                _state.value = if (cur.hasAccount) {
                    cur.copy(wiping = false)
                } else {
                    State(loaded = true, wiping = false)
                }
            }
        }
    }

    private sealed class RollbackSlot {
        data class Known(val value: String?) : RollbackSlot() {
            override fun toString(): String = "Known(present=${value != null})"
        }
        data object Unreadable : RollbackSlot()
    }

    private data class StoreCommitOutcome(
        val stored: Boolean,
        val switchingAccount: Boolean
    )

    private fun isCreateBlockedLocked(app: Context): Boolean {
        if (isWipingLocked()) return true
        val sec = try { secureLocked(app, force = true) } catch (_: Exception) { null }
        val unreadableInState = _state.value.walletUnreadable
        val secretUnreadable = sec == null || sec.isUnreadableBackingStore ||
            readSecureKey(sec, SECRET_KEY) { NostrCrypto.isValidPrivateKey(it) } is SecureReadResult.Unreadable ||
            readSecureKey(sec, LEGACY_NOSTR_KEY) { NostrCrypto.isValidPrivateKey(it) } is SecureReadResult.Unreadable ||
            readSecureKey(sec, WALLET_SEED_KEY) { AccountBinding.isValidWalletSeedHex(it) } is SecureReadResult.Unreadable
        return unreadableInState || secretUnreadable
    }

    /** Generates a brand-new key. Returns false if storing it failed or an unreadable key awaits confirmation. */
    fun createNew(context: Context, overwriteUnreadable: Boolean = false): Boolean {
        val app = context.applicationContext
        if (!overwriteUnreadable && synchronized(lock) { isCreateBlockedLocked(app) }) {
            return false
        }
        val (priv, pub) = NostrCrypto.generateKeyPair()
        // The generator's public key must match what the key really derives to, or we refuse to use it.
        if (!NostrCrypto.isValidPrivateKey(priv) || NostrCrypto.derivePublicKey(priv) != pub) return false
        return store(app, priv, pub, createdHere = true, overwriteUnreadable = overwriteUnreadable)
    }

    /** Suspend variant of [createNew] serialized with [wipeMutex] and [NonCancellable] cleanup. */
    suspend fun createNewAsync(context: Context, overwriteUnreadable: Boolean = false): Boolean {
        val app = context.applicationContext
        return withContext(Dispatchers.IO + NonCancellable) {
            wipeMutex.withLock {
                if (!overwriteUnreadable && synchronized(lock) { isCreateBlockedLocked(app) }) {
                    return@withLock false
                }
                val (priv, pub) = NostrCrypto.generateKeyPair()
                if (!NostrCrypto.isValidPrivateKey(priv) || NostrCrypto.derivePublicKey(priv) != pub) {
                    return@withLock false
                }
                storeSuspend(app, priv, pub, createdHere = true, overwriteUnreadable = overwriteUnreadable)
            }
        }
    }

    /** Stores an imported key (already validated by [FeedKeys.parsePrivateKey]). */
    fun importKey(
        context: Context,
        parsed: FeedKeys.ParseResult.Ok,
        overwriteUnreadable: Boolean = false
    ): Boolean = store(
        context = context,
        priv = parsed.privateKeyHex,
        pub = parsed.publicKeyHex,
        createdHere = false,
        overwriteUnreadable = overwriteUnreadable
    )

    /** Suspend variant of [importKey] serialized with [wipeMutex] and [NonCancellable] cleanup. */
    suspend fun importKeyAsync(
        context: Context,
        parsed: FeedKeys.ParseResult.Ok,
        overwriteUnreadable: Boolean = false
    ): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        wipeMutex.withLock {
            storeSuspend(
                context = context.applicationContext,
                priv = parsed.privateKeyHex,
                pub = parsed.publicKeyHex,
                createdHere = false,
                overwriteUnreadable = overwriteUnreadable
            )
        }
    }

    /**
     * Restores both the Nostr account key and the wallet seed from a verified portable backup.
     * Existing secrets are read first when readable so rollback can restore them on failure; an
     * unreadable entry has nothing to roll back to and is left untouched if restore fails.
     */
    /**
     * @param confirmedOverUnreadable true when the user confirmed restoring over an unreadable
     *   wallet. If the old keys turn out to be readable by now, the restore aborts and reloads them
     *   even if a background reload already cleared the unreadable state.
     */
    suspend fun restoreBackup(
        context: Context,
        restored: PortableBackup.RestoreResult.Ok,
        confirmedOverUnreadable: Boolean = false
    ): Boolean {
        val priv = restored.accountPrivateKeyHex.trim().lowercase()
        val seed = restored.walletSeedHex.trim().lowercase()
        if (!NostrCrypto.isValidPrivateKey(priv) || !AccountBinding.isValidWalletSeedHex(seed)) return false
        val pub = try {
            NostrCrypto.derivePublicKey(priv)
        } catch (_: Exception) {
            return false
        }
        val app = context.applicationContext
        return withContext(Dispatchers.IO + NonCancellable) {
            wipeMutex.withLock {
                var priorVerifiedRestoredProfile: ProfileData? = null
                val ok = synchronized(lock) {
                    var aside: java.io.File? = null
                    var committed = false
                    try {
                        if (isWipingLocked()) return@synchronized false
                        var sec = try { secureLocked(app, force = true) } catch (_: Exception) { null }
                        if (sec == null || sec.isUnreadableBackingStore) {
                            val reopened = reopenUnreadableSecureStoreLocked(app) ?: return@synchronized false
                            sec = reopened.sec
                            aside = reopened.aside
                        }
                        val (secretRead, oldSecret) = readKeyAndRollback(sec, SECRET_KEY) { NostrCrypto.isValidPrivateKey(it) }
                        val (legacyRead, oldLegacy) = readKeyAndRollback(sec, LEGACY_NOSTR_KEY) { NostrCrypto.isValidPrivateKey(it) }
                        val (seedRead, oldSeed) = readKeyAndRollback(sec, WALLET_SEED_KEY) { AccountBinding.isValidWalletSeedHex(it) }

                        // If state marked wallet unreadable due to a transient Keystore glitch,
                        // re-check under lock and abort + reload if valid keys are now readable.
                        if (_state.value.walletUnreadable || confirmedOverUnreadable) {
                            val stillUnreadable = secretRead is SecureReadResult.Unreadable ||
                                (secretRead is SecureReadResult.Absent && legacyRead is SecureReadResult.Unreadable) ||
                                seedRead is SecureReadResult.Unreadable
                            val hasValidKey = secretRead is SecureReadResult.Present ||
                                legacyRead is SecureReadResult.Present ||
                                seedRead is SecureReadResult.Present
                            if (!stillUnreadable && hasValidKey) {
                                reloadStateFromDiskLocked(app, sec)
                                return@synchronized false
                            }
                        }

                        fun rollback() {
                            val entries = buildList<Pair<String, String?>> {
                                if (oldSecret is RollbackSlot.Known) add(SECRET_KEY to oldSecret.value)
                                if (oldLegacy is RollbackSlot.Known) add(LEGACY_NOSTR_KEY to oldLegacy.value)
                                if (oldSeed is RollbackSlot.Known) add(WALLET_SEED_KEY to oldSeed.value)
                            }
                            if (entries.isEmpty()) return
                            try {
                                if (!sec.storeSecureValuesSynchronously(*entries.toTypedArray())) {
                                    entries.forEach { (key, value) ->
                                        try { sec.storeSecureValuesSynchronously(key to value) } catch (_: Exception) { }
                                    }
                                }
                            } catch (_: Exception) { }
                        }

                        try {
                            if (!sec.storeSecureValuesSynchronously(
                                    SECRET_KEY to priv,
                                    LEGACY_NOSTR_KEY to priv,
                                    WALLET_SEED_KEY to seed
                                )
                            ) {
                                rollback()
                                return@synchronized false
                            }
                            beforeWalletSeedWriteHookForTests?.invoke()
                            if (
                                sec.getSecureValue(SECRET_KEY) != priv ||
                                sec.getSecureValue(LEGACY_NOSTR_KEY) != priv ||
                                sec.getSecureValue(WALLET_SEED_KEY) != seed
                            ) {
                                rollback()
                                return@synchronized false
                            }
                            // Snapshot any cryptographically verified kind-0 profile already cached for the
                            // restored pubkey before wiping feed_cache.db so kaspaInProfile can reflect it.
                            priorVerifiedRestoredProfile = (try {
                                FeedDatabase.getInstance(app).getProfileEvent(pub)
                                    ?.takeIf { ProfileVerifier.isAcceptable(it, pub) }
                                    ?.let { ProfileMetadata.parse(it.content) }
                            } catch (_: Exception) {
                                null
                            }) ?: FeedNetwork.profiles.value[pub]
                            prefs(app).edit().clear()
                                .putBoolean(P_CREATED_HERE, false)
                                .putBoolean(P_BACKUP_OPENED, true)
                                .putBoolean(P_WALLET_BACKED_UP, true)
                                .putBoolean(P_FOLLOWS_SYNCED, false)
                                .putBoolean(P_RELAY_LIST_SYNCED, false)
                                .commit()
                            _kaspaInProfile.value = false
                            _ownProfileJson.value = null
                            cachedBindingKey = null
                            clearCachedWalletKeyLocked()
                            LocalAccountBinding.value = null
                            // Wipe all tables before setFollows so Account A's pending_publishes outbox can never flush as Account B.
                            try { FeedDatabase.getInstance(app).wipeAll() } catch (_: Exception) { }
                            try { FeedDatabase.getInstance(app).setFollows(emptyList()) } catch (_: Exception) { }
                            _state.value = State(
                                loaded = true,
                                publicKeyHex = pub,
                                createdHere = false,
                                backupOpened = true,
                                walletBackedUp = true,
                                walletUnreadable = false,
                                wiping = false
                            )
                            setWalletUnreadableNotice(false)
                            initialized = true
                            committed = true
                            true
                        } catch (_: Exception) {
                            rollback()
                            false
                        }
                    } finally {
                        finishAsideLocked(app, aside, committed)
                    }
                }
                if (ok) {
                    clearAccountSessionAndCarryStores(app, includeMeshIdentityReset = false)
                    try { com.bitchat.android.feed.media.PictureLoader.clear(app) } catch (_: Exception) { }
                    try { com.bitchat.android.features.file.FileUtils.clearAllMedia(app) } catch (_: Exception) { }
                    try {
                        com.bitchat.android.kaspa.KaspaPreferenceManager.wipe(app)
                        com.bitchat.android.shell.ChatPaymentStore.clearOtherOwners(app, pub)
                        com.bitchat.android.circles.CircleService.clearOtherOwners(app, pub)
                        val restoredWalletAddr = walletAddress(app)
                        if (restoredWalletAddr != null &&
                            priorVerifiedRestoredProfile?.kaspaAddress?.equals(restoredWalletAddr, ignoreCase = true) == true
                        ) {
                            com.bitchat.android.kaspa.KaspaPreferenceManager.saveAddress(app, restoredWalletAddr)
                            setKaspaInProfile(app, true)
                        }
                    } catch (_: Exception) { }
                    try { com.bitchat.android.nostr.NostrBackgroundRuntime.resetSubscriptions() } catch (_: Exception) { }
                    try { FeedNetwork.onAccountChanged(app) } catch (_: Exception) { }
                    try { com.bitchat.android.kaspa.KaspaWalletRuntime.reloadAfterRestore(app) } catch (_: Exception) { }
                }
                ok
            }
        }
    }

    private fun storeLocked(
        app: Context,
        priv: String,
        pub: String,
        createdHere: Boolean,
        overwriteUnreadable: Boolean
    ): StoreCommitOutcome = synchronized(lock) {
        var aside: java.io.File? = null
        var committed = false
        try {
            if (isWipingLocked()) return@synchronized StoreCommitOutcome(false, false)
            val previousPub = _state.value.publicKeyHex
            val hadUnreadable = _state.value.walletUnreadable
            val switchingAccount = hadUnreadable || (previousPub != null && !previousPub.equals(pub, ignoreCase = true))

            var sec = try { secureLocked(app, force = true) } catch (_: Exception) { null }
            if (sec == null || sec.isUnreadableBackingStore) {
                if (!overwriteUnreadable) return@synchronized StoreCommitOutcome(false, false)
                val reopened = reopenUnreadableSecureStoreLocked(app)
                    ?: return@synchronized StoreCommitOutcome(false, false)
                sec = reopened.sec
                aside = reopened.aside
            }

            val (secretRead, oldSecret) = readKeyAndRollback(sec, SECRET_KEY) { NostrCrypto.isValidPrivateKey(it) }
            val (legacyRead, oldLegacy) = readKeyAndRollback(sec, LEGACY_NOSTR_KEY) { NostrCrypto.isValidPrivateKey(it) }
            val (seedRead, oldSeed) = readKeyAndRollback(sec, WALLET_SEED_KEY) { AccountBinding.isValidWalletSeedHex(it) }

            if (!overwriteUnreadable) {
                val anyUnreadable = hadUnreadable ||
                    secretRead is SecureReadResult.Unreadable ||
                    legacyRead is SecureReadResult.Unreadable ||
                    seedRead is SecureReadResult.Unreadable
                if (anyUnreadable) return@synchronized StoreCommitOutcome(false, false)
            }

            // If state marked wallet unreadable due to a transient Keystore glitch,
            // re-check under lock and abort + reload if valid keys are now readable.
            // Also when the caller confirmed an unreadable overwrite. ensureInit (from store())
            // or a background poll may have reloaded the now-readable keys and cleared the
            // unreadable state just before this, and the readable account must not be replaced.
            if (hadUnreadable || overwriteUnreadable) {
                val stillUnreadable = secretRead is SecureReadResult.Unreadable ||
                    (secretRead is SecureReadResult.Absent && legacyRead is SecureReadResult.Unreadable) ||
                    seedRead is SecureReadResult.Unreadable
                val hasValidKey = secretRead is SecureReadResult.Present ||
                    legacyRead is SecureReadResult.Present ||
                    seedRead is SecureReadResult.Present
                if (!stillUnreadable && hasValidKey) {
                    reloadStateFromDiskLocked(app, sec)
                    return@synchronized StoreCommitOutcome(false, false)
                }
            }

            fun rollback() {
                val entries = buildList<Pair<String, String?>> {
                    if (oldSecret is RollbackSlot.Known) add(SECRET_KEY to oldSecret.value)
                    if (oldLegacy is RollbackSlot.Known) add(LEGACY_NOSTR_KEY to oldLegacy.value)
                    if (oldSeed is RollbackSlot.Known) add(WALLET_SEED_KEY to oldSeed.value)
                }
                if (entries.isEmpty()) return
                try {
                    if (!sec.storeSecureValuesSynchronously(*entries.toTypedArray())) {
                        entries.forEach { (key, value) ->
                            try { sec.storeSecureValuesSynchronously(key to value) } catch (_: Exception) { }
                        }
                    }
                } catch (_: Exception) { }
            }

            try {
                if (!sec.storeSecureValuesSynchronously(SECRET_KEY to priv, LEGACY_NOSTR_KEY to priv)) {
                    rollback()
                    return@synchronized StoreCommitOutcome(false, false)
                }
                // Read back: only proceed if the key really is stored.
                if (sec.getSecureValue(SECRET_KEY) != priv || sec.getSecureValue(LEGACY_NOSTR_KEY) != priv) {
                    rollback()
                    return@synchronized StoreCommitOutcome(false, false)
                }
                val walletSeedRes = ensureWalletSeedLocked(sec, overwriteUnreadable = overwriteUnreadable)
                val seedReplacementExpected = seedRead is SecureReadResult.Absent ||
                    (seedRead is SecureReadResult.Unreadable && overwriteUnreadable)
                if (seedReplacementExpected && walletSeedRes == WalletSeedResult.UNREADABLE) {
                    rollback()
                    return@synchronized StoreCommitOutcome(false, false)
                }
                // Judge "seed replaced" by what ensureWalletSeedLocked actually did, not the pre-read.
                // A seed that was unreadable on the pre-read but readable now is kept, not replaced.
                val seedReplaced = walletSeedRes == WalletSeedResult.REPLACED
                val walletUnreadable = walletSeedRes == WalletSeedResult.UNREADABLE
                val p = prefs(app)
                val keepWalletBackedUp = !createdHere && !seedReplaced && p.getBoolean(P_WALLET_BACKED_UP, false)
                p.edit().clear()
                    .putBoolean(P_CREATED_HERE, createdHere)
                    // An imported key is already backed up wherever it came from.
                    .putBoolean(P_BACKUP_OPENED, !createdHere)
                    .putBoolean(P_WALLET_BACKED_UP, keepWalletBackedUp)
                    .putBoolean(P_FOLLOWS_SYNCED, createdHere)
                    .putBoolean(P_RELAY_LIST_SYNCED, createdHere)
                    .commit()
                _kaspaInProfile.value = false
                _ownProfileJson.value = null
                cachedBindingKey = null
                clearCachedWalletKeyLocked()
                LocalAccountBinding.value = null
                if (switchingAccount) {
                    // Wipe all tables before setFollows so the prior account's outbox/cache can never leak.
                    try { FeedDatabase.getInstance(app).wipeAll() } catch (_: Exception) { }
                }
                try {
                    FeedDatabase.getInstance(app).setFollows(
                        if (createdHere) StarterPacks.currentStarterFollows(app) else emptyList()
                    )
                } catch (_: Exception) { }
                // A committed account starts a new notice episode; an earlier dismissal must not hide it.
                walletNoticeDismissed = false
                setWalletUnreadableNotice(walletUnreadable)
                _state.value = State(
                    loaded = true,
                    publicKeyHex = pub,
                    createdHere = createdHere,
                    backupOpened = !createdHere,
                    walletBackedUp = keepWalletBackedUp,
                    walletUnreadable = walletUnreadable,
                    wiping = false
                )
                initialized = true
                committed = true
                StoreCommitOutcome(true, switchingAccount)
            } catch (_: Exception) {
                rollback()
                StoreCommitOutcome(false, false)
            }
        } finally {
            finishAsideLocked(app, aside, committed)
        }
    }

    private suspend fun postStoreCleanup(app: Context, pub: String, switchingAccount: Boolean) {
        if (switchingAccount) {
            try {
                clearAccountSessionAndCarryStores(app, includeMeshIdentityReset = false)
            } catch (_: Exception) { }
            try { com.bitchat.android.feed.media.PictureLoader.clear(app) } catch (_: Exception) { }
            try { com.bitchat.android.features.file.FileUtils.clearAllMedia(app) } catch (_: Exception) { }
        }
        try { com.bitchat.android.kaspa.KaspaPreferenceManager.wipe(app) } catch (_: Exception) { }
        try { com.bitchat.android.shell.ChatPaymentStore.clearOtherOwners(app, pub) } catch (_: Exception) { }
        try { com.bitchat.android.circles.CircleService.clearOtherOwners(app, pub) } catch (_: Exception) { }
        try { com.bitchat.android.nostr.NostrBackgroundRuntime.resetSubscriptions() } catch (_: Exception) { }
        try { FeedNetwork.onAccountChanged(app) } catch (_: Exception) { }
        try { com.bitchat.android.kaspa.KaspaWalletRuntime.reloadIfInitialized() } catch (_: Exception) { }
    }

    private suspend fun storeSuspend(
        context: Context,
        priv: String,
        pub: String,
        createdHere: Boolean,
        overwriteUnreadable: Boolean = false
    ): Boolean {
        val app = context.applicationContext
        ensureInit(app)
        val outcome = storeLocked(app, priv, pub, createdHere, overwriteUnreadable)
        if (outcome.stored) {
            postStoreCleanup(app, pub, outcome.switchingAccount)
        }
        return outcome.stored
    }

    private fun store(
        context: Context,
        priv: String,
        pub: String,
        createdHere: Boolean,
        overwriteUnreadable: Boolean = false
    ): Boolean {
        val app = context.applicationContext
        ensureInit(app)
        val outcome = storeLocked(app, priv, pub, createdHere, overwriteUnreadable)
        if (outcome.stored) {
            try {
                kotlinx.coroutines.runBlocking(Dispatchers.IO + NonCancellable) {
                    postStoreCleanup(app, pub, outcome.switchingAccount)
                }
            } catch (_: Exception) { }
        }
        return outcome.stored
    }

    private fun writeFreshWalletSeedLocked(sec: SecureIdentityStateManager): WalletSeedResult {
        val generated = AccountBinding.generateWalletSeedHex()
        return try {
            if (!sec.storeSecureValuesSynchronously(WALLET_SEED_KEY to generated)) {
                return WalletSeedResult.UNREADABLE
            }
            if (sec.getSecureValue(WALLET_SEED_KEY)?.let { AccountBinding.isValidWalletSeedHex(it) } == true) {
                WalletSeedResult.REPLACED
            } else {
                WalletSeedResult.UNREADABLE
            }
        } catch (_: Exception) {
            WalletSeedResult.UNREADABLE
        }
    }

    private fun ensureWalletSeedLocked(
        sec: SecureIdentityStateManager,
        overwriteUnreadable: Boolean = false
    ): WalletSeedResult {
        return when (readSecureKey(sec, WALLET_SEED_KEY) { AccountBinding.isValidWalletSeedHex(it) }) {
            is SecureReadResult.Present -> WalletSeedResult.KEPT
            is SecureReadResult.Unreadable -> {
                if (overwriteUnreadable) writeFreshWalletSeedLocked(sec) else WalletSeedResult.UNREADABLE
            }
            is SecureReadResult.Absent -> writeFreshWalletSeedLocked(sec)
        }
    }

    /** The random 32-byte wallet seed stored separately from the Nostr key (for backup/derivation). */
    fun walletSeedHex(context: Context): String? {
        ensureInit(context)
        if (_state.value.walletUnreadable || !_state.value.hasAccount) return null
        return try {
            when (val res = readSecureKey(secure(context), WALLET_SEED_KEY) { AccountBinding.isValidWalletSeedHex(it) }) {
                is SecureReadResult.Present -> res.value
                SecureReadResult.Absent -> null
                SecureReadResult.Unreadable -> {
                    _state.value = _state.value.copy(walletUnreadable = true)
                    setWalletUnreadableNotice(true)
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Deterministic Kaspa wallet derived from the dedicated wallet seed via BIP39 + BIP32 m/44'/111111'/0'/0/0, cached in memory.
     *
     * Every call returns its own copy of the private key bytes. The cached copy is zeroed on
     * wipe/switch/restore; handing out the cached array would let that zero a key mid-send. Callers
     * that sign should zero their copy (`privateKey.fill(0)`) when done.
     */
    fun kaspaWalletKey(context: Context): com.bitchat.android.kaspa.core.KaspaWalletKey.DerivedWallet? {
        val seed = walletSeedHex(context) ?: run {
            synchronized(lock) { clearCachedWalletKeyLocked() }
            return null
        }
        synchronized(lock) {
            cachedWalletKey?.takeIf { it.seedHex == seed }?.let { return it.wallet.callerCopy() }
        }
        if (!ensureWordlistLoaded(context)) return null
        val derived = com.bitchat.android.kaspa.core.KaspaWalletKey.fromWalletSeedHex(seed) ?: return null
        synchronized(lock) {
            if (walletSeedHex(context) != seed) {
                // The seed changed while deriving: don't cache or return a key for the old seed.
                derived.privateKey.fill(0)
                return null
            }
            val existing = cachedWalletKey
            if (existing != null && existing.seedHex == seed) {
                // Another caller cached the same seed meanwhile: keep that entry, drop ours.
                derived.privateKey.fill(0)
                return existing.wallet.callerCopy()
            }
            clearCachedWalletKeyLocked()
            cachedWalletKey = WalletKeyCacheEntry(seed, derived)
            return derived.callerCopy()
        }
    }

    private fun com.bitchat.android.kaspa.core.KaspaWalletKey.DerivedWallet.callerCopy() =
        copy(privateKey = privateKey.copyOf())

    // These read one field and zero the private key copy kaspaWalletKey handed out.
    fun derivedKaspaPrivateKeyHex(context: Context): String? =
        kaspaWalletKey(context)?.let { w -> w.privateKey.fill(0); w.privateKeyHex }

    fun walletAddress(context: Context): String? =
        kaspaWalletKey(context)?.let { w -> w.privateKey.fill(0); w.address }

    fun walletRecoveryWords(context: Context): List<String>? =
        kaspaWalletKey(context)?.let { w -> w.privateKey.fill(0); w.recoveryWords }

    private fun ensureWordlistLoaded(context: Context): Boolean {
        return try {
            com.bitchat.android.kaspa.core.Bip39.words()
            true
        } catch (_: Exception) {
            try {
                assetWordlistOpener(context).use {
                    com.bitchat.android.kaspa.core.Bip39.loadWordList(it)
                }
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    /** Refreshes the cached TLV 0xE2/0xE3 account-binding proof used by outgoing mesh announcements. */
    fun refreshMeshBinding(
        context: Context,
        peerIdHex: String,
        noisePublicKey: ByteArray,
        signingPublicKey: ByteArray
    ) {
        ensureInit(context)
        val priv = privateKeyHex(context) ?: run {
            cachedBindingKey = null
            LocalAccountBinding.value = null
            return
        }
        val key = BindingCacheKey(
            peerIdHex = peerIdHex,
            nostrPubHex = _state.value.publicKeyHex,
            noiseHash = noisePublicKey.contentHashCode(),
            signingHash = signingPublicKey.contentHashCode()
        )
        if (cachedBindingKey == key && LocalAccountBinding.value != null) return
        val binding = AccountBinding.create(peerIdHex, noisePublicKey, signingPublicKey, priv)
        if (binding != null) {
            cachedBindingKey = key
            LocalAccountBinding.value = binding
        }
    }

    /** The secret key, for signing and for the backup screen only. Never log or copy it automatically. */
    fun privateKeyHex(context: Context): String? = try {
        val sec = secure(context)
        if (sec.isUnreadableBackingStore) null
        else sec.getSecureValue(SECRET_KEY)?.takeIf { NostrCrypto.isValidPrivateKey(it) }
    } catch (e: Exception) {
        null
    }

    fun markBackupOpened(context: Context) {
        prefs(context).edit().putBoolean(P_BACKUP_OPENED, true).apply()
        _state.value = _state.value.copy(backupOpened = true)
    }

    fun markWalletBackedUp(context: Context) {
        prefs(context).edit().putBoolean(P_WALLET_BACKED_UP, true).apply()
        _state.value = _state.value.copy(walletBackedUp = true)
    }

    fun setKaspaInProfile(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(P_KASPA_IN_PROFILE, on).apply()
        _kaspaInProfile.value = on
    }

    /** Called when the Kaspa address is removed: the switch must not carry over to a later address. */
    fun clearKaspaInProfile(context: Context) = setKaspaInProfile(context, false)

    fun saveOwnProfile(context: Context, json: String, createdAt: Int) {
        prefs(context).edit().putString(P_PROFILE_JSON, json).putInt(P_PROFILE_AT, createdAt).apply()
        _ownProfileJson.value = json
    }

    fun ownProfileCreatedAt(context: Context): Int = prefs(context).getInt(P_PROFILE_AT, 0)

    fun isFollowsSynced(context: Context): Boolean =
        state.value.createdHere || prefs(context).getBoolean(P_FOLLOWS_SYNCED, false)

    fun markFollowsSynced(context: Context, synced: Boolean = true) {
        prefs(context).edit().putBoolean(P_FOLLOWS_SYNCED, synced).apply()
    }

    fun isRelayListSynced(context: Context): Boolean =
        state.value.createdHere || prefs(context).getBoolean(P_RELAY_LIST_SYNCED, false)

    fun markRelayListSynced(context: Context, synced: Boolean = true) {
        prefs(context).edit().putBoolean(P_RELAY_LIST_SYNCED, synced).apply()
    }

    fun saveOwnContactsEvent(context: Context, eventJson: String, createdAt: Int) {
        prefs(context).edit()
            .putString(P_CONTACTS_JSON, eventJson)
            .putInt(P_CONTACTS_AT, createdAt)
            .apply()
    }

    fun ownContactsEventJson(context: Context): String? =
        prefs(context).getString(P_CONTACTS_JSON, null)

    fun ownContactsCreatedAt(context: Context): Int =
        prefs(context).getInt(P_CONTACTS_AT, 0)

    fun dismissLegacyKeyReplacedNotice(context: Context) {
        prefs(context).edit().putBoolean(P_LEGACY_KEY_REPLACED, false).apply()
        _legacyKeyReplacedNotice.value = false
    }

    fun dismissWalletUnreadableNotice() {
        walletNoticeDismissed = true
        _walletUnreadableNotice.value = false
    }

    /** Removes the account from this phone (explicit user action, after the backup warning). */
    suspend fun remove(context: Context): Boolean = wipe(context, includeMeshAndLocalStores = true)

    /**
     * Panic and "remove account": deletes the key, the feed preferences, cached profiles and posts,
     * and closes every feed subscription. When [includeMeshAndLocalStores] is true (default, used by
     * Remove account), also wipes private conversations, outbox, gateway/courier/mesh carry stores,
     * favorites, bindings, local prefs, notifications, alerts-seen, crash report, and persistent mesh
     * identity. Panic wipe passes `includeMeshAndLocalStores = false` so [ChatViewModel] handles its
     * own fail-closed conversation/mesh teardown once without double-wiping or recursion.
     * Returns true if the key is confirmed gone.
     */
    suspend fun wipe(context: Context, includeMeshAndLocalStores: Boolean = true): Boolean {
        val app = context.applicationContext
        return withContext(Dispatchers.IO + NonCancellable) {
            wipeMutex.withLock {
                synchronized(lock) {
                    wipeDepth++
                    _state.value = _state.value.copy(wiping = true)
                }
                try {
                    var ok = true
                    synchronized(lock) {
                        val sec = try { secureLocked(app, force = true) } catch (_: Exception) { null }
                        if (sec == null || sec.isUnreadableBackingStore) {
                            cachedSecure = null
                            val deleted = try {
                                app.deleteSharedPreferences(SecureIdentityStateManager.PREFS_NAME)
                            } catch (_: Exception) {
                                false
                            }
                            val prefsFileExists = app.applicationInfo?.dataDir?.let {
                                java.io.File(it, "shared_prefs/${SecureIdentityStateManager.PREFS_NAME}.xml").exists()
                            } ?: true // unknown location counts as "still there"
                            if (!deleted && prefsFileExists) ok = false
                        } else {
                            try {
                                if (!sec.clearSecureValuesSynchronously(SECRET_KEY, LEGACY_NOSTR_KEY, WALLET_SEED_KEY)) ok = false
                            } catch (_: Exception) {
                                ok = false
                            }
                        }
                        // Drop any leftover copy of an unreadable store kept aside during an overwrite.
                        asideCopies(app).forEach { copy ->
                            val gone = try { copy.delete() || !copy.exists() } catch (_: Exception) { false }
                            if (!gone) ok = false
                        }
                        try {
                            if (!prefs(app).edit().clear().commit()) ok = false
                        } catch (_: Exception) {
                            ok = false
                        }
                        _kaspaInProfile.value = false
                        _ownProfileJson.value = null
                        _legacyKeyReplacedNotice.value = false
                        setWalletUnreadableNotice(false)
                        cachedBindingKey = null
                        clearCachedWalletKeyLocked()
                        LocalAccountBinding.value = null
                        _state.value = State(loaded = true, wiping = true)
                        initialized = true
                    }
                    try { FeedNetwork.wipe(app) } catch (_: Exception) { ok = false }
                    try { com.bitchat.android.feed.media.PictureLoader.clear(app) } catch (_: Exception) { ok = false }
                    try {
                        if (!com.bitchat.android.features.file.FileUtils.clearAllMedia(app)) ok = false
                    } catch (_: Exception) {
                        ok = false
                    }
                    try { com.bitchat.android.kaspa.KaspaPreferenceManager.wipe(app) } catch (_: Exception) { ok = false }
                    try { com.bitchat.android.shell.ChatPaymentStore.clear(app) } catch (_: Exception) { ok = false }
                    try { com.bitchat.android.circles.CircleService.wipe(app) } catch (_: Exception) { ok = false }
                    try {
                        if (!com.bitchat.android.kaspa.KaspaWalletRuntime.wipe(app)) ok = false
                    } catch (_: Exception) {
                        ok = false
                    }
                    try { FeedDatabase.getInstance(app).wipeAll() } catch (_: Exception) { ok = false }
                    try { com.bitchat.android.shell.AlertsSeen.clear(app) } catch (_: Exception) { }
                    try { CrashReporter.dismiss(app) } catch (_: Exception) { }
                    try {
                        app.getSharedPreferences("peer_availability_notifications", Context.MODE_PRIVATE)
                            .edit().clear().commit()
                    } catch (_: Exception) { }
                    if (includeMeshAndLocalStores) {
                        if (!clearAccountSessionAndCarryStores(app, includeMeshIdentityReset = true)) {
                            ok = false
                        }
                        try { com.bitchat.android.nostr.NostrBackgroundRuntime.resetSubscriptions() } catch (_: Exception) { }
                    }
                    ok
                } finally {
                    synchronized(lock) {
                        if (wipeDepth > 0) wipeDepth--
                        if (!isWipingLocked()) {
                            _state.value = State(loaded = true, wiping = false)
                        }
                    }
                }
            }
        }
    }

    /**
     * Centralized off-main-thread cleanup of all account/session/mesh-carry stores used by both
     * Remove account ([wipe]) and Account switch ([restoreBackup] / [store]). Preserves all
     * device/app settings (theme, Tor, pictures, gateway prefs, relay health, starter packs,
     * mesh service prefs, spam filter prefs, debug prefs, permissions, location/battery prefs).
     */
    private suspend fun clearAccountSessionAndCarryStores(
        app: Context,
        includeMeshIdentityReset: Boolean
    ): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        var allCleared = true
        val hadPersistence = com.bitchat.android.services.AppStateStore.hasConversationPersistence()
        try {
            // 0. Tear down Nostr runtime subscriptions/queues, QR cache, and active geohash channel first
            try { com.bitchat.android.nostr.NostrBackgroundRuntime.clearState() } catch (_: Exception) { }
            try { com.bitchat.android.nostr.NostrRelayManager.getInstance(app).clearAllOnPanic() } catch (_: Exception) { }
            try { com.bitchat.android.services.VerificationService.clearCache() } catch (_: Exception) { }
            try { com.bitchat.android.geohash.LocationChannelManager.getInstance(app).clearPersistedChannel() } catch (_: Exception) { }

            // 1. Private conversations DB + AppStateStore (hold panic admission gate until step 9 commits)
            try {
                if (!com.bitchat.android.services.AppStateStore.panicClearPrivateConversations()) {
                    allCleared = false
                }
                if (!hadPersistence) {
                    val repo = com.bitchat.android.services.ConversationRepository.tryGetInstance()
                    if (repo != null) {
                        repo.clearAllAndWait()
                    } else {
                        try { com.bitchat.android.services.AndroidConversationStorageCipher().destroyKey() } catch (_: Exception) { }
                        try {
                            app.deleteDatabase(com.bitchat.android.services.ConversationDatabase.DEFAULT_DATABASE_NAME)
                        } catch (_: Exception) { }
                    }
                }
                com.bitchat.android.services.AppStateStore.clear()
            } catch (_: Exception) {
                allCleared = false
                try { com.bitchat.android.services.AppStateStore.clear() } catch (_: Exception) { }
                try {
                    app.deleteDatabase(com.bitchat.android.services.ConversationDatabase.DEFAULT_DATABASE_NAME)
                } catch (_: Exception) { }
            }

            // 2. Message outbox DB
            try {
                val router = com.bitchat.android.services.MessageRouter.tryGetInstance()
                if (router != null) {
                    router.clearAll()
                } else {
                    com.bitchat.android.services.MessageOutboxDatabase.clearStoredOutbox(app)
                }
            } catch (_: Exception) {
                try {
                    app.deleteDatabase(com.bitchat.android.services.MessageOutboxDatabase.DEFAULT_DATABASE_NAME)
                } catch (_: Exception) {
                    allCleared = false
                }
            }

            // 3. Gateway cache DB (preserve GatewayPreferences user setting)
            try {
                com.bitchat.android.gateway.GatewayService.shared.wipeForPanic(app, resetPreferences = false)
            } catch (_: Exception) { }

            // 4. Courier store DB + BridgeCourierService + PullSyncManager
            try {
                val courier = com.bitchat.android.courier.CourierService.tryGetShared()
                    ?: com.bitchat.android.courier.CourierService.getOrCreate(app)
                courier.wipeForPanic(app)
            } catch (_: Exception) {
                try { com.bitchat.android.courier.CourierDatabase.getInstance(app).wipeAll() } catch (_: Exception) { }
                try { secure(app).saveLocalPrekeysJson(null) } catch (_: Exception) { }
            }
            try { com.bitchat.android.courier.BridgeCourierService.getOrCreate(app).wipe() } catch (_: Exception) { }
            try { com.bitchat.android.courier.PullSyncManager.tryGetShared()?.wipe() } catch (_: Exception) { }

            // 5. SeenMessageStore + SpamFilter
            try {
                com.bitchat.android.services.SeenMessageStore.getInstance(app).clear()
            } catch (_: Exception) {
                try { secure(app).clearSecureValuesSynchronously("seen_message_store_v1") } catch (_: Exception) { }
            }
            try { com.bitchat.android.spam.SpamFilter.shared.reset() } catch (_: Exception) { }

            // 6. Favorites, verified bindings, board, nearby feed
            val favCleared = try {
                com.bitchat.android.favorites.FavoritesPersistenceService.wipe(app)
            } catch (_: Exception) {
                false
            }
            if (!favCleared) {
                try {
                    secure(app).clearSecureValuesSynchronously("favorite_relationships", "favorite_peerid_index")
                } catch (_: Exception) { }
            }
            try { com.bitchat.android.services.VerifiedAccountBindings.wipe(app) } catch (_: Exception) { }
            try { com.bitchat.android.board.BoardService.wipeForPanic(app) } catch (_: Exception) { }
            try { NearbyFeedService.tryGetShared()?.wipe() } catch (_: Exception) { }

            // 7. bitchat_prefs, conversation list prefs, geohash registries & bookmarks
            try { com.bitchat.android.ui.DataManager(app).clearAllData() } catch (_: Exception) { }
            try {
                com.bitchat.android.services.ConversationListPreferences.getInstance(app).clearAll()
            } catch (_: Exception) {
                try {
                    secure(app).clearSecureValuesSynchronously(
                        "conversation_pinned_v1",
                        "conversation_muted_v1",
                        "conversation_drafts_v1"
                    )
                } catch (_: Exception) { }
            }
            try {
                com.bitchat.android.nostr.GeohashAliasRegistry.initialize(app)
                com.bitchat.android.nostr.GeohashAliasRegistry.clear()
            } catch (_: Exception) { }
            try {
                com.bitchat.android.nostr.GeohashConversationRegistry.initialize(app)
                com.bitchat.android.nostr.GeohashConversationRegistry.clear()
            } catch (_: Exception) { }
            try { com.bitchat.android.geohash.GeohashBookmarksStore.getInstance(app).clearAll() } catch (_: Exception) { }

            // 8. Notifications, AlertsSeen, CrashReporter, peer availability notifications
            try { com.bitchat.android.ui.NotificationManager.clearAllForAccountReset(app) } catch (_: Exception) { }
            try { com.bitchat.android.shell.AlertsSeen.clear(app) } catch (_: Exception) { }
            try { CrashReporter.dismiss(app) } catch (_: Exception) { }
            try {
                app.getSharedPreferences("peer_availability_notifications", Context.MODE_PRIVATE)
                    .edit().clear().commit()
            } catch (_: Exception) { }

            // 9. Mesh custody DB + (on Remove account) full identity clear, or (on switch) mesh/peer clear preserving account keys
            if (includeMeshIdentityReset) {
                // Every identity store's result counts toward the "removed" answer.
                val clearFullIdentity = {
                    val edCleared = try {
                        com.bitchat.android.crypto.EncryptionService.clearStoredEd25519Identity(app)
                    } catch (_: Exception) {
                        false
                    }
                    if (!edCleared) allCleared = false
                    val sec = try { secure(app) } catch (_: Exception) { null }
                    if (sec != null && !sec.isUnreadableBackingStore) {
                        if (!sec.clearIdentityData()) allCleared = false
                    } else {
                        synchronized(lock) { cachedSecure = null }
                        val deleted = try {
                            app.deleteSharedPreferences(SecureIdentityStateManager.PREFS_NAME)
                        } catch (_: Exception) {
                            false
                        }
                        if (!deleted && secureStoreFile(app)?.exists() != false) allCleared = false
                    }
                    try { com.bitchat.android.nostr.NostrIdentityBridge.clearAllGeohashIdentityCache() } catch (_: Exception) { }
                }
                try {
                    val result = com.bitchat.android.service.MeshServiceHolder.wipeAndRecreateIfRunning(
                        app,
                        preserveAccountKeys = false
                    ) {
                        clearFullIdentity()
                    }
                    if (!result.encryptionCleared) allCleared = false
                } catch (_: Exception) {
                    // The running mesh's identity wipe result is unknown here, so don't report success.
                    allCleared = false
                    try { com.bitchat.android.mesh.MeshCustodyDatabase.getInstance(app).clearAll() } catch (_: Exception) { }
                    clearFullIdentity()
                }
            } else {
                val clearSwitchIdentity = {
                    val edCleared = try {
                        com.bitchat.android.crypto.EncryptionService.clearStoredEd25519Identity(app)
                    } catch (_: Exception) {
                        false
                    }
                    if (!edCleared) allCleared = false
                    val meshCleared = try {
                        secure(app).clearMeshAndPeerIdentityPreservingAccountKeys()
                    } catch (_: Exception) {
                        false
                    }
                    if (!meshCleared) allCleared = false
                    try { com.bitchat.android.nostr.NostrIdentityBridge.clearAllGeohashIdentityCache() } catch (_: Exception) { }
                }
                try {
                    // switch/restore keeps the account key and wallet seed that were just stored.
                    val result = com.bitchat.android.service.MeshServiceHolder.wipeAndRecreateIfRunning(
                        app,
                        preserveAccountKeys = true
                    ) {
                        clearSwitchIdentity()
                    }
                    if (!result.encryptionCleared) allCleared = false
                } catch (_: Exception) {
                    // The running mesh's identity wipe result is unknown here, so don't report success.
                    allCleared = false
                    try { com.bitchat.android.mesh.MeshCustodyDatabase.getInstance(app).clearAll() } catch (_: Exception) { }
                    clearSwitchIdentity()
                }
            }
            allCleared
        } finally {
            try { com.bitchat.android.services.AppStateStore.resumePrivateConversationsAfterPanic() } catch (_: Exception) { }
        }
    }

    internal fun resetForTests() {
        synchronized(lock) {
            initialized = false
            cachedSecure = null
            wipeDepth = 0
            externalPanicDepth = 0
            cachedBindingKey = null
            clearCachedWalletKeyLocked()
            _state.value = State()
            _kaspaInProfile.value = false
            _ownProfileJson.value = null
            _legacyKeyReplacedNotice.value = false
            _walletUnreadableNotice.value = false
            walletNoticeDismissed = false
            lastStoreOpenFailureAtMs = null
            assetWordlistOpener = { ctx -> ctx.assets.open("bip39-wordlist-english.txt") }
        }
    }
}
