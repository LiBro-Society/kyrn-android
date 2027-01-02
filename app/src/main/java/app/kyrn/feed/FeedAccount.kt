package app.kyrn.feed

import android.content.Context
import app.kyrn.identity.IdentityVault
import app.kyrn.identity.InMemoryTestKekProvider
import app.kyrn.identity.KeyStoreVault
import app.kyrn.identity.RawVaultSnapshot
import app.kyrn.identity.SecretVault
import app.kyrn.identity.TinkFileSecretVault
import app.kyrn.identity.VaultReadResult
import app.kyrn.nostr.NostrKeyCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import app.kyrn.BuildConfig
import app.kyrn.base.BaseWalletRuntime
import app.kyrn.board.BoardService
import app.kyrn.circles.CircleService
import app.kyrn.features.media.MediaHelper
import app.kyrn.feed.media.PictureLoader
import app.kyrn.feed.media.YouTubePlayerCleanup
import app.kyrn.gateway.GatewayService
import app.kyrn.kaspa.KaspaPreferenceManager
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.kaspa.core.Bip39
import app.kyrn.kaspa.core.KaspaWalletKey
import app.kyrn.link.sync.EnvelopeQueue
import app.kyrn.nostr.AccountAliasRegistry
import app.kyrn.nostr.NostrIdentityBridge
import app.kyrn.nostr.OnlineDmService
import app.kyrn.nostr.PqAccountKey
import app.kyrn.nostr.PqOwnPrekeys
import app.kyrn.nostr.PqPins
import app.kyrn.nostr.PqPrekeyLogic
import app.kyrn.nostr.PqPrekeyRecheck
import app.kyrn.nostr.RelayPool
import app.kyrn.service.LinkServiceHolder
import app.kyrn.services.TinkKeyStoreChatCipher
import app.kyrn.services.ChatStateHub as KyrnServicesAppStateStore
import app.kyrn.services.ChatListPreferences
import app.kyrn.services.ChatStore
import app.kyrn.services.ContactStore
import app.kyrn.services.MessageOutboxDatabase
import app.kyrn.services.MessageCoordinator
import app.kyrn.services.SeenMessageLedger as KyrnServicesSeenMessageStore
import app.kyrn.services.ContactVerification
import app.kyrn.services.VerifiedAccountBindings
import app.kyrn.nostr.DmRecipients
import app.kyrn.nostr.DmSendFailures
import app.kyrn.nostr.RelayListStore
import app.kyrn.shell.AlertsSeen as KyrnShellAlertsSeen
import app.kyrn.shell.ChatPaymentStore
import app.kyrn.shell.InboxPrefs
import app.kyrn.shell.NearbyBatteryHintPrefs
import app.kyrn.play.core.PlayService
import app.kyrn.swap.SwapTradeStore
import app.kyrn.services.SimpleSpamGuard
import app.kyrn.services.BlockedPeerStore
import app.kyrn.service.KyrnNotifier

object FeedAccount {
    private const val PREFS = "feed_account"
    private const val P_CREATED_HERE = "created_here"
    private const val P_BACKUP_OPENED = "backup_opened"
    private const val P_WALLET_BACKED_UP = "wallet_backed_up"
    private const val P_KASPA_IN_PROFILE = "kaspa_in_profile"
    private const val P_PROFILE_JSON = "own_profile_json"
    private const val P_PROFILE_AT = "own_profile_created_at"
    private const val P_FOLLOWS_SYNCED = "follows_synced"
    private const val P_AUTO_SEEDED = "auto_seeded_follows"
    private const val P_TOUCHED_FOLLOWS = "touched_follows"
    private const val MAX_TOUCHED_FOLLOWS = 500
    private const val P_CONTACTS_JSON = "own_contacts_event_json"
    private const val P_CONTACTS_AT = "own_contacts_created_at"
    private const val P_RELAY_LIST_SYNCED = "relay_list_synced"
    private const val STORE_REOPEN_RETRY_MS = 30_000L
    const val WALLET_UNREADABLE_MESSAGE =
        "Wallet can't be read on this phone. Restore a backup file here, or use your 24 words in another Kaspa wallet (such as Kaspium or Kaspa NG) — this app can't import 24 words."
    const val RESTORE_OVER_UNREADABLE_WALLET_MESSAGE =
        "This phone's current wallet can't be read. Restoring replaces it; you can still use its 24 words in another Kaspa wallet."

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

    private enum class WalletSeedResult { KEPT, REPLACED, UNREADABLE }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val _walletUnreadableNotice = MutableStateFlow(false)
    val walletUnreadableNotice: StateFlow<Boolean> = _walletUnreadableNotice

    private val _kaspaInProfile = MutableStateFlow(false)
    val kaspaInProfile: StateFlow<Boolean> = _kaspaInProfile

    private val _ownProfileJson = MutableStateFlow<String?>(null)
    val ownProfileJson: StateFlow<String?> = _ownProfileJson

    private val _legacyKeyReplacedNotice = MutableStateFlow(false)
    val legacyKeyReplacedNotice: StateFlow<Boolean> = _legacyKeyReplacedNotice

    internal data class WalletKeyCacheEntry(
        val seedDigestHex: String,
        val wallet: KaspaWalletKey.DerivedWallet
    ) {
        override fun toString(): String = "WalletKeyCacheEntry(address=${wallet.address})"
    }

    private val lock = Any()
    private val wipeMutex = Mutex()
    private val secureRandom = SecureRandom()
    private var vaultEpoch = 0L
    private var wipeDepth = 0
    private var externalPanicDepth = 0
    private var cachedAccountVault: SecretVault? = null
    private var cachedWalletVault: SecretVault? = null
    @Volatile private var initialized = false
    @Volatile private var cachedBindingKey: BindingCacheKey? = null
    @Volatile private var cachedWalletKey: WalletKeyCacheEntry? = null
    @Volatile private var walletNoticeDismissed = false
    @Volatile private var lastStoreOpenFailureAtMs: Long? = null
    internal var accountVaultProvider: ((Context) -> SecretVault)? = null
        set(value) {
            synchronized(lock) {
                field = value
                cachedAccountVault = null
                lastStoreOpenFailureAtMs = null
            }
        }
    internal var walletVaultProvider: ((Context) -> SecretVault)? = null
        set(value) {
            synchronized(lock) {
                field = value
                cachedWalletVault = null
                lastStoreOpenFailureAtMs = null
            }
        }

    internal fun useInMemoryVaultsForTests(context: Context, namespace: String? = null) {
        check(BuildConfig.DEBUG) { "useInMemoryVaultsForTests is debug/test-only" }
        val dir = TinkFileSecretVault.defaultVaultDir(context.applicationContext)
        val ns = namespace ?: dir.canonicalPath
        val kek = InMemoryTestKekProvider(ns, testOnly = true)
        accountVaultProvider = { app -> TinkFileSecretVault.accountVault(app, kek) }
        walletVaultProvider = { app -> TinkFileSecretVault.walletVault(app, kek) }
    }
    internal var beforeWalletSeedWriteHookForTests: (() -> Unit)? = null
    internal var monotonicClockForTests: (() -> Long)? = null
    internal var assetWordlistOpener: ((Context) -> java.io.InputStream) = { ctx ->
        ctx.assets.open("bip39-wordlist-english.txt")
    }

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun snapshotPrefs(prefs: android.content.SharedPreferences): Map<String, Any?> {
        val copy = HashMap<String, Any?>()
        for ((k, v) in prefs.all) {
            copy[k] = if (v is Set<*>) HashSet(v) else v
        }
        return copy
    }

    private fun restorePrefsBestEffort(
        prefs: android.content.SharedPreferences,
        prior: Map<String, Any?>
    ) {
        try {
            val ed = prefs.edit().clear()
            for ((k, v) in prior) {
                when (v) {
                    is Boolean -> ed.putBoolean(k, v)
                    is String -> ed.putString(k, v)
                    is Int -> ed.putInt(k, v)
                    is Long -> ed.putLong(k, v)
                    is Float -> ed.putFloat(k, v)
                    is Set<*> -> {
                        val strings = HashSet<String>(v.size)
                        for (elem in v) {
                            if (elem is String) strings.add(elem)
                        }
                        ed.putStringSet(k, strings)
                    }
                }
            }
            ed.commit()
        } catch (_: Exception) { }
    }

    private fun isWipingLocked(): Boolean = wipeDepth > 0 || externalPanicDepth > 0

    private fun clearCachedWalletKeyLocked() {
        cachedWalletKey?.wallet?.zeroize()
        cachedWalletKey = null
    }

    private fun accountVaultLocked(app: Context): SecretVault {
        cachedAccountVault?.let { return it }
        val created = accountVaultProvider?.invoke(app) ?: TinkFileSecretVault.accountVault(app)
        cachedAccountVault = created
        return created
    }

    private fun walletVaultLocked(app: Context): SecretVault {
        cachedWalletVault?.let { return it }
        val created = walletVaultProvider?.invoke(app) ?: TinkFileSecretVault.walletVault(app)
        cachedWalletVault = created
        return created
    }

    private fun hexToBytes32(hex: String?): ByteArray? {
        val clean = hex?.trim()?.lowercase() ?: return null
        if (clean.length != 64) return null
        val out = ByteArray(32)
        for (i in 0 until 32) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) {
                out.fill(0)
                return null
            }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun isValidAccountKeyBytes(bytes: ByteArray): Boolean =
        bytes.size == 32 && NostrKeyCrypto.isValidPrivateKeyBytes(bytes)

    private fun isValidWalletSeedBytes(bytes: ByteArray): Boolean =
        bytes.size == 32

    private fun isReopenThrottled(): Boolean {
        val last = lastStoreOpenFailureAtMs ?: return false
        return monotonicMs() - last < STORE_REOPEN_RETRY_MS
    }

    private fun setWalletUnreadableNotice(unreadable: Boolean) {
        if (unreadable) {
            if (!walletNoticeDismissed) _walletUnreadableNotice.value = true
        } else {
            walletNoticeDismissed = false
            _walletUnreadableNotice.value = false
        }
    }

    private fun readAccountKeyLocked(app: Context): SecureReadResult {
        val acctVault = accountVaultLocked(app)
        val vaultRead = try {
            acctVault.read(::isValidAccountKeyBytes)
        } catch (_: Exception) {
            VaultReadResult.Unreadable
        }
        return when (vaultRead) {
            is VaultReadResult.Present -> {
                val hex = try {
                    bytesToHex(vaultRead.bytes)
                } finally {
                    vaultRead.bytes.fill(0)
                }
                SecureReadResult.Present(hex)
            }
            VaultReadResult.Unreadable -> SecureReadResult.Unreadable
            VaultReadResult.Absent -> SecureReadResult.Absent
        }
    }

    private fun readWalletSeedBytesLocked(app: Context): VaultReadResult {
        val walVault = walletVaultLocked(app)
        return try {
            walVault.read(::isValidWalletSeedBytes)
        } catch (_: Exception) {
            VaultReadResult.Unreadable
        }
    }

    private fun reloadStateFromDiskLocked(app: Context) {
        val p = prefs(app)
        var pub: String? = null
        var walletUnreadable = false
        var createdHere = p.getBoolean(P_CREATED_HERE, false)
        var backupOpened = p.getBoolean(P_BACKUP_OPENED, false)
        var walletBackedUp = p.getBoolean(P_WALLET_BACKED_UP, false)

        val acctVaultRead = try {
            accountVaultLocked(app).read(::isValidAccountKeyBytes)
        } catch (_: Exception) {
            VaultReadResult.Unreadable
        }
        when (acctVaultRead) {
            is VaultReadResult.Present -> {
                pub = try {
                    val pubBytes = NostrKeyCrypto.derivePublicKeyBytes(acctVaultRead.bytes)
                    try {
                        bytesToHex(pubBytes)
                    } finally {
                        pubBytes.fill(0)
                    }
                } catch (_: Exception) {
                    null
                } finally {
                    acctVaultRead.bytes.fill(0)
                }
                if (!p.contains(P_CREATED_HERE)) {
                    createdHere = p.getBoolean(P_CREATED_HERE, true)
                    backupOpened = p.getBoolean(P_BACKUP_OPENED, false)
                    p.edit().putBoolean(P_CREATED_HERE, createdHere)
                        .putBoolean(P_BACKUP_OPENED, backupOpened)
                        .apply()
                }
            }
            VaultReadResult.Unreadable -> {
                walletUnreadable = true
            }
            VaultReadResult.Absent -> {
                when (val seedCheck = readWalletSeedBytesLocked(app)) {
                    is VaultReadResult.Present -> seedCheck.bytes.fill(0)
                    is VaultReadResult.Unreadable -> walletUnreadable = true
                    is VaultReadResult.Absent -> Unit
                }
            }
        }

        if (pub != null) {
            when (val existingSeed = readWalletSeedBytesLocked(app)) {
                is VaultReadResult.Present -> existingSeed.bytes.fill(0)
                is VaultReadResult.Unreadable -> {
                    walletUnreadable = true
                }
                is VaultReadResult.Absent -> {
                    if (ensureWalletSeedLocked(app, overwriteUnreadable = false) == WalletSeedResult.UNREADABLE) {
                        walletUnreadable = true
                    }
                }
            }
        }
        _kaspaInProfile.value = p.getBoolean(P_KASPA_IN_PROFILE, false)
        _ownProfileJson.value = p.getString(P_PROFILE_JSON, null)
        _legacyKeyReplacedNotice.value = false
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
        if (!walletUnreadable) {
            initialized = true
            lastStoreOpenFailureAtMs = null
        } else {
            initialized = false
            lastStoreOpenFailureAtMs = monotonicMs()
        }
        vaultEpoch++
    }

    private fun monotonicMs(): Long = monotonicClockForTests?.invoke() ?: (System.nanoTime() / 1_000_000L)

    fun ensureInit(context: Context) {
        if (initialized) return
        if (_state.value.loaded && isReopenThrottled()) return
        val app = context.applicationContext
        synchronized(lock) {
            if (initialized) return
            if (_state.value.loaded && isReopenThrottled()) return
            reloadStateFromDiskLocked(app)
            if (!initialized) lastStoreOpenFailureAtMs = monotonicMs()
        }
    }

    suspend fun beginExternalPanicWipe() {
        wipeMutex.withLock {
            synchronized(lock) {
                externalPanicDepth++
                _state.value = _state.value.copy(wiping = true)
            }
        }
    }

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

    private data class StoreCommitOutcome(
        val stored: Boolean,
        val switchingAccount: Boolean
    )

    private fun isCreateBlockedLocked(app: Context, overwriteUnreadable: Boolean): Boolean {
        if (isWipingLocked()) return true
        if (overwriteUnreadable) return false
        if (_state.value.walletUnreadable) return true
        if (readAccountKeyLocked(app) is SecureReadResult.Unreadable) return true
        return when (val seedRead = readWalletSeedBytesLocked(app)) {
            is VaultReadResult.Present -> {
                seedRead.bytes.fill(0)
                false
            }
            is VaultReadResult.Unreadable -> true
            is VaultReadResult.Absent -> false
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun createNew(context: Context, overwriteUnreadable: Boolean = false): Boolean =
        kotlinx.coroutines.runBlocking {
            createNewAsync(context, overwriteUnreadable)
        }

    suspend fun createNewAsync(context: Context, overwriteUnreadable: Boolean = false): Boolean {
        val app = context.applicationContext
        ensureInit(app)
        return withContext(Dispatchers.IO + NonCancellable) {
            wipeMutex.withLock {
                if (synchronized(lock) { isCreateBlockedLocked(app, overwriteUnreadable) }) {
                    return@withLock false
                }
                val (priv, pub) = NostrKeyCrypto.generateKeyPair()
                if (!NostrKeyCrypto.isValidPrivateKey(priv) || NostrKeyCrypto.derivePublicKey(priv) != pub) {
                    return@withLock false
                }
                storeSuspend(app, priv, pub, createdHere = true, overwriteUnreadable = overwriteUnreadable)
            }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun importKey(
        context: Context,
        parsed: FeedKeys.ParseResult.Ok,
        overwriteUnreadable: Boolean = false
    ): Boolean = kotlinx.coroutines.runBlocking {
        importKeyAsync(context, parsed, overwriteUnreadable)
    }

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

    suspend fun restoreBackup(
        context: Context,
        restored: PortableBackup.RestoreResult.Ok,
        confirmedOverUnreadable: Boolean = false
    ): Boolean {
        val priv = restored.accountPrivateKeyHex.trim().lowercase()
        val seed = restored.walletSeedHex.trim().lowercase()
        if (!NostrKeyCrypto.isValidPrivateKey(priv) || !AccountBinding.isValidWalletSeedHex(seed)) return false
        val pub = try {
            NostrKeyCrypto.derivePublicKey(priv)
        } catch (_: Exception) {
            return false
        }
        val app = context.applicationContext
        ensureInit(app)
        return withContext(Dispatchers.IO + NonCancellable) {
            wipeMutex.withLock {
                var priorVerifiedRestoredProfile: ProfileData? = null
                val ok = synchronized(lock) {
                    val newPrivBytes = hexToBytes32(priv) ?: return@synchronized false
                    val newSeedBytes = hexToBytes32(seed) ?: run {
                        newPrivBytes.fill(0)
                        return@synchronized false
                    }
                    var oldAcctBytes: ByteArray? = null
                    var oldWalBytes: ByteArray? = null
                    var oldAcctRaw: RawVaultSnapshot? = null
                    var oldWalRaw: RawVaultSnapshot? = null
                    var acctWritten = false
                    var walWritten = false
                    try {
                        if (isWipingLocked()) return@synchronized false
                        val acctVault = accountVaultLocked(app)
                        val walVault = walletVaultLocked(app)
                        val acctExistedBefore = acctVault.existsOnDisk()
                        val walExistedBefore = walVault.existsOnDisk()

                        val acctVaultRead = acctVault.read(::isValidAccountKeyBytes)
                        if (acctVaultRead is VaultReadResult.Present) {
                            oldAcctBytes = acctVaultRead.bytes
                        } else if (acctExistedBefore) {
                            oldAcctRaw = acctVault.snapshotRaw() ?: return@synchronized false
                        }
                        val walVaultRead = walVault.read(::isValidWalletSeedBytes)
                        if (walVaultRead is VaultReadResult.Present) {
                            oldWalBytes = walVaultRead.bytes
                        } else if (walExistedBefore) {
                            oldWalRaw = walVault.snapshotRaw() ?: return@synchronized false
                        }

                        val acctUnreadable = acctVaultRead is VaultReadResult.Unreadable
                        val walUnreadable = walVaultRead is VaultReadResult.Unreadable
                        if (!confirmedOverUnreadable &&
                            (_state.value.walletUnreadable || acctUnreadable || walUnreadable)
                        ) {
                            reloadStateFromDiskLocked(app)
                            return@synchronized false
                        }

                        if (_state.value.walletUnreadable || confirmedOverUnreadable) {
                            val acctCheck = readAccountKeyLocked(app)
                            val seedCheck = readWalletSeedBytesLocked(app)
                            val seedPresent = seedCheck is VaultReadResult.Present
                            if (seedCheck is VaultReadResult.Present) seedCheck.bytes.fill(0)
                            val stillUnreadable = acctCheck is SecureReadResult.Unreadable ||
                                seedCheck is VaultReadResult.Unreadable
                            val hasValidKey = acctCheck is SecureReadResult.Present || seedPresent
                            if (!stillUnreadable && hasValidKey) {
                                reloadStateFromDiskLocked(app)
                                return@synchronized false
                            }
                        }

                        fun rollbackVaults() {
                            var rollbackOk = true
                            if (acctWritten) {
                                val prevAcct = oldAcctBytes
                                val prevAcctRaw = oldAcctRaw
                                val restoredAcct = try {
                                    when {
                                        prevAcct != null -> acctVault.write(prevAcct, overwriteUnreadable = false)
                                        prevAcctRaw != null -> acctVault.restoreRaw(prevAcctRaw)
                                        !acctExistedBefore -> acctVault.delete()
                                        else -> false
                                    }
                                } catch (_: Exception) {
                                    false
                                }
                                if (!restoredAcct) rollbackOk = false
                            }
                            if (walWritten) {
                                val prevWal = oldWalBytes
                                val prevWalRaw = oldWalRaw
                                val restoredWal = try {
                                    when {
                                        prevWal != null -> walVault.write(prevWal, overwriteUnreadable = false)
                                        prevWalRaw != null -> walVault.restoreRaw(prevWalRaw)
                                        !walExistedBefore -> walVault.delete()
                                        else -> false
                                    }
                                } catch (_: Exception) {
                                    false
                                }
                                if (!restoredWal) rollbackOk = false
                            }
                            if (!rollbackOk) {
                                clearCachedWalletKeyLocked()
                                initialized = false
                                reloadStateFromDiskLocked(app)
                            }
                        }

                        var committed = false
                        var prefsAttempted = false
                        var priorPrefs: Map<String, Any?>? = null
                        try {
                            runCatching { LinkServiceHolder.tryGetLinkController()?.stop() }
                            runCatching { OnlineDmService.clearState() }
                            val acctNeedsOverwrite = confirmedOverUnreadable && acctExistedBefore && oldAcctBytes == null
                            val walNeedsOverwrite = confirmedOverUnreadable && walExistedBefore && oldWalBytes == null
                            if (!acctVault.write(
                                    newPrivBytes,
                                    overwriteUnreadable = acctNeedsOverwrite,
                                    destroySupersededKekOnCommit = false
                                )
                            ) {
                                rollbackVaults()
                                return@synchronized false
                            }
                            acctWritten = true
                            beforeWalletSeedWriteHookForTests?.invoke()
                            if (!walVault.write(
                                    newSeedBytes,
                                    overwriteUnreadable = walNeedsOverwrite,
                                    destroySupersededKekOnCommit = false
                                )
                            ) {
                                rollbackVaults()
                                return@synchronized false
                            }
                            walWritten = true
                            priorVerifiedRestoredProfile = (try {
                                FeedDatabase.getInstance(app).getProfileEvent(pub)
                                    ?.takeIf { ProfileVerifier.isAcceptable(it, pub) }
                                    ?.let { ProfileMetadata.parse(it.content) }
                            } catch (_: Exception) {
                                null
                            }) ?: FeedNetwork.profiles.value[pub]
                            val p = prefs(app)
                            val snap = snapshotPrefs(p)
                            priorPrefs = snap
                            prefsAttempted = true
                            val prefsCommitted = p.edit().clear()
                                .putBoolean(P_CREATED_HERE, false)
                                .putBoolean(P_BACKUP_OPENED, true)
                                .putBoolean(P_WALLET_BACKED_UP, true)
                                .putBoolean(P_FOLLOWS_SYNCED, false)
                                .putBoolean(P_RELAY_LIST_SYNCED, false)
                                .putString(P_AUTO_SEEDED, "")
                                .commit()
                            if (!prefsCommitted) {
                                restorePrefsBestEffort(p, snap)
                                rollbackVaults()
                                return@synchronized false
                            }
                            committed = true
                            _kaspaInProfile.value = false
                            _ownProfileJson.value = null
                            cachedBindingKey = null
                            clearCachedWalletKeyLocked()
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
                            lastStoreOpenFailureAtMs = null
                            vaultEpoch++
                            acctVault.commitDeferredCleanup()
                            walVault.commitDeferredCleanup()
                            true
                        } catch (_: Exception) {
                            if (!committed) {
                                if (prefsAttempted) priorPrefs?.let { restorePrefsBestEffort(prefs(app), it) }
                                rollbackVaults()
                            }
                            committed
                        }
                    } finally {
                        newPrivBytes.fill(0)
                        newSeedBytes.fill(0)
                        oldAcctBytes?.fill(0)
                        oldWalBytes?.fill(0)
                    }
                }
                if (ok) {
                    clearAccountSessionAndCarryStores(
                        app = app,
                        includeMeshIdentityReset = false,
                        preserveAccountPubkey = pub
                    )
                    try {
                        PqAccountKey.ownPublicKey(app, expectedPubkeyHex = pub)?.let { ek ->
                            PqOwnPrekeys.recordOwnKey(app, pub, PqPrekeyLogic.keySha256(ek))
                        }
                    } catch (_: Exception) { }
                    try { PictureLoader.clear(app) } catch (_: Exception) { }
                    try { MediaHelper.clearAllMedia(app) } catch (_: Exception) { }
                    try {
                        KaspaPreferenceManager.wipe(app)
                        ChatPaymentStore.clearOtherOwners(app, pub)
                        CircleService.clearOtherOwners(app, pub)
                        SwapTradeStore.getInstance(app).clearOtherOwners(pub)
                        val restoredWalletAddr = walletAddress(app)
                        val restoredBaseAddr = ProfileMetadata.parseValidBaseAddress(BaseWalletRuntime.baseAddress(app))
                        val priorBaseAddr = ProfileMetadata.parseValidBaseAddress(priorVerifiedRestoredProfile?.baseAddress)
                        if (restoredWalletAddr != null &&
                            priorVerifiedRestoredProfile?.kaspaAddress?.equals(restoredWalletAddr, ignoreCase = true) == true &&
                            restoredBaseAddr != null &&
                            restoredBaseAddr == priorBaseAddr
                        ) {
                            KaspaPreferenceManager.saveAddress(app, restoredWalletAddr)
                            setKaspaInProfile(app, true)
                        }
                    } catch (_: Exception) { }
                    try { PlayService.clearOtherOwners(app, pub) } catch (_: Exception) { }
                    try { FeedNetwork.onAccountChanged(app) } catch (_: Exception) { }
                    try { KyrnServicesAppStateStore.reloadConversationPersistence(app) } catch (_: Exception) { }
                    try { OnlineDmService.resetSubscriptions() } catch (_: Exception) { }
                    try { KaspaWalletRuntime.reloadAfterRestore(app) } catch (_: Exception) { }
                    try { BaseWalletRuntime.reloadAfterRestore(app) } catch (_: Exception) { }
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
        val newPrivBytes = hexToBytes32(priv) ?: return@synchronized StoreCommitOutcome(false, false)
        var oldAcctBytes: ByteArray? = null
        var oldAcctRaw: RawVaultSnapshot? = null
        var oldWalBytes: ByteArray? = null
        var oldWalRaw: RawVaultSnapshot? = null
        var acctWritten = false
        var walWritten = false
        try {
            if (isWipingLocked()) return@synchronized StoreCommitOutcome(false, false)
            val previousPub = _state.value.publicKeyHex
            val hadUnreadable = _state.value.walletUnreadable
            val switchingAccount = hadUnreadable ||
                (previousPub != null && !previousPub.equals(pub, ignoreCase = true))

            val acctVault = accountVaultLocked(app)
            val acctExistedBefore = acctVault.existsOnDisk()
            val acctVaultRead = acctVault.read(::isValidAccountKeyBytes)
            if (acctVaultRead is VaultReadResult.Present) {
                oldAcctBytes = acctVaultRead.bytes
            } else if (acctExistedBefore) {
                oldAcctRaw = acctVault.snapshotRaw()
                    ?: return@synchronized StoreCommitOutcome(false, false)
            }

            val walVault = walletVaultLocked(app)
            val walExistedBefore = walVault.existsOnDisk()
            val walVaultRead = walVault.read(::isValidWalletSeedBytes)
            if (walVaultRead is VaultReadResult.Present) {
                oldWalBytes = walVaultRead.bytes
            } else if (walExistedBefore) {
                oldWalRaw = walVault.snapshotRaw()
                    ?: return@synchronized StoreCommitOutcome(false, false)
            }

            val acctCheck = readAccountKeyLocked(app)
            val seedCheck = readWalletSeedBytesLocked(app)
            val seedCheckPresent = seedCheck is VaultReadResult.Present
            if (seedCheck is VaultReadResult.Present) seedCheck.bytes.fill(0)

            if (!overwriteUnreadable) {
                val anyUnreadable = hadUnreadable ||
                    acctCheck is SecureReadResult.Unreadable ||
                    seedCheck is VaultReadResult.Unreadable
                if (anyUnreadable) return@synchronized StoreCommitOutcome(false, false)
            }

            if (hadUnreadable || overwriteUnreadable) {
                val stillUnreadable = acctCheck is SecureReadResult.Unreadable ||
                    seedCheck is VaultReadResult.Unreadable
                val hasValidKey = acctCheck is SecureReadResult.Present || seedCheckPresent
                if (!stillUnreadable && hasValidKey) {
                    reloadStateFromDiskLocked(app)
                    return@synchronized StoreCommitOutcome(false, false)
                }
            }

            fun rollbackVaults() {
                var rollbackOk = true
                if (acctWritten) {
                    val prevAcct = oldAcctBytes
                    val prevAcctRaw = oldAcctRaw
                    val restoredAcct = try {
                        when {
                            prevAcct != null -> acctVault.write(prevAcct, overwriteUnreadable = false)
                            prevAcctRaw != null -> acctVault.restoreRaw(prevAcctRaw)
                            !acctExistedBefore -> acctVault.delete()
                            else -> false
                        }
                    } catch (_: Exception) {
                        false
                    }
                    if (!restoredAcct) rollbackOk = false
                }
                if (walWritten) {
                    val prevWal = oldWalBytes
                    val prevWalRaw = oldWalRaw
                    val restoredWal = try {
                        when {
                            prevWal != null -> walVault.write(prevWal, overwriteUnreadable = false)
                            prevWalRaw != null -> walVault.restoreRaw(prevWalRaw)
                            !walExistedBefore -> walVault.delete()
                            else -> false
                        }
                    } catch (_: Exception) {
                        false
                    }
                    if (!restoredWal) rollbackOk = false
                }
                if (!rollbackOk) {
                    clearCachedWalletKeyLocked()
                    initialized = false
                    reloadStateFromDiskLocked(app)
                }
            }

            var committed = false
            var prefsAttempted = false
            var priorPrefs: Map<String, Any?>? = null
            try {
                if (switchingAccount) {
                    runCatching { LinkServiceHolder.tryGetLinkController()?.stop() }
                    runCatching { OnlineDmService.clearState() }
                }
                val acctNeedsOverwrite = overwriteUnreadable && acctExistedBefore && oldAcctBytes == null
                if (!acctVault.write(
                        newPrivBytes,
                        overwriteUnreadable = acctNeedsOverwrite,
                        destroySupersededKekOnCommit = false
                    )
                ) {
                    return@synchronized StoreCommitOutcome(false, false)
                }
                acctWritten = true
                val walletSeedRes = ensureWalletSeedLocked(
                    app = app,
                    overwriteUnreadable = overwriteUnreadable,
                    destroySupersededKekOnCommit = false
                )
                if (walletSeedRes == WalletSeedResult.REPLACED) {
                    walWritten = true
                }
                val seedReplacementExpected = seedCheck is VaultReadResult.Absent ||
                    (seedCheck is VaultReadResult.Unreadable && overwriteUnreadable)
                if (seedReplacementExpected && walletSeedRes == WalletSeedResult.UNREADABLE) {
                    rollbackVaults()
                    return@synchronized StoreCommitOutcome(false, false)
                }
                val seedReplaced = walletSeedRes == WalletSeedResult.REPLACED
                val walletUnreadable = walletSeedRes == WalletSeedResult.UNREADABLE
                val p = prefs(app)
                val keepWalletBackedUp = !createdHere && !seedReplaced && p.getBoolean(P_WALLET_BACKED_UP, false)
                val snap = snapshotPrefs(p)
                priorPrefs = snap
                prefsAttempted = true
                val seededFollows = if (createdHere) StarterPacks.currentStarterFollows(app) else emptyList()
                val prefsCommitted = p.edit().clear()
                    .putString(P_AUTO_SEEDED, seededFollows.joinToString(","))
                    .putBoolean(P_CREATED_HERE, createdHere)
                    .putBoolean(P_BACKUP_OPENED, !createdHere)
                    .putBoolean(P_WALLET_BACKED_UP, keepWalletBackedUp)
                    .putBoolean(P_FOLLOWS_SYNCED, createdHere)
                    .putBoolean(P_RELAY_LIST_SYNCED, createdHere)
                    .commit()
                if (!prefsCommitted) {
                    restorePrefsBestEffort(p, snap)
                    rollbackVaults()
                    return@synchronized StoreCommitOutcome(false, false)
                }
                committed = true
                _kaspaInProfile.value = false
                _ownProfileJson.value = null
                cachedBindingKey = null
                clearCachedWalletKeyLocked()
                if (switchingAccount) {
                    try { FeedDatabase.getInstance(app).wipeAll() } catch (_: Exception) { }
                }
                try {
                    FeedDatabase.getInstance(app).setFollows(seededFollows)
                } catch (_: Exception) { }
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
                if (!walletUnreadable) {
                    initialized = true
                    lastStoreOpenFailureAtMs = null
                } else {
                    initialized = false
                    lastStoreOpenFailureAtMs = monotonicMs()
                }
                vaultEpoch++
                acctVault.commitDeferredCleanup()
                walVault.commitDeferredCleanup()
                StoreCommitOutcome(true, switchingAccount)
            } catch (_: Exception) {
                if (!committed) {
                    if (prefsAttempted) priorPrefs?.let { restorePrefsBestEffort(prefs(app), it) }
                    rollbackVaults()
                }
                StoreCommitOutcome(committed, committed && switchingAccount)
            }
        } finally {
            newPrivBytes.fill(0)
            oldAcctBytes?.fill(0)
            oldWalBytes?.fill(0)
        }
    }

    private suspend fun postStoreCleanup(
        app: Context,
        pub: String,
        switchingAccount: Boolean
    ) {
        if (switchingAccount) {
            try { OnlineDmService.getInstance(app).clearAll() } catch (_: Exception) { }
            try {
                clearAccountSessionAndCarryStores(
                    app,
                    includeMeshIdentityReset = false,
                    preserveAccountPubkey = pub
                )
            } catch (_: Exception) { }
            try { PictureLoader.clear(app) } catch (_: Exception) { }
            try { MediaHelper.clearAllMedia(app) } catch (_: Exception) { }
        }
        try { KaspaPreferenceManager.wipe(app) } catch (_: Exception) { }
        try { ChatPaymentStore.clearOtherOwners(app, pub) } catch (_: Exception) { }
        try { CircleService.clearOtherOwners(app, pub) } catch (_: Exception) { }
        try { SwapTradeStore.getInstance(app).clearOtherOwners(pub) } catch (_: Exception) { }
        try { PlayService.clearOtherOwners(app, pub) } catch (_: Exception) { }
        try { FeedNetwork.onAccountChanged(app) } catch (_: Exception) { }
        try { KyrnServicesAppStateStore.reloadConversationPersistence(app) } catch (_: Exception) { }
        try { OnlineDmService.resetSubscriptions() } catch (_: Exception) { }
        try { KaspaWalletRuntime.reloadIfInitialized() } catch (_: Exception) { }
        try {
            if (switchingAccount) {
                BaseWalletRuntime.reloadAfterAccountSwitch(app)
            } else {
                BaseWalletRuntime.reloadIfInitialized()
            }
        } catch (_: Exception) { }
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
            if (createdHere) {
                try {
                    PqAccountKey.ownPublicKey(app, expectedPubkeyHex = pub)?.let { ek ->
                        PqOwnPrekeys.recordOwnKey(app, pub, PqPrekeyLogic.keySha256(ek))
                    }
                } catch (_: Exception) { }
            }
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
            if (createdHere) {
                try {
                    PqAccountKey.ownPublicKey(app, expectedPubkeyHex = pub)?.let { ek ->
                        PqOwnPrekeys.recordOwnKey(app, pub, PqPrekeyLogic.keySha256(ek))
                    }
                } catch (_: Exception) { }
            }
        }
        return outcome.stored
    }

    private fun writeFreshWalletSeedLocked(
        app: Context,
        overwriteUnreadable: Boolean,
        destroySupersededKekOnCommit: Boolean = true
    ): WalletSeedResult {
        val walVault = walletVaultLocked(app)
        val generated = ByteArray(32)
        return try {
            secureRandom.nextBytes(generated)
            if (walVault.write(
                    generated,
                    overwriteUnreadable = overwriteUnreadable,
                    destroySupersededKekOnCommit = destroySupersededKekOnCommit
                )
            ) {
                WalletSeedResult.REPLACED
            } else {
                WalletSeedResult.UNREADABLE
            }
        } catch (_: Exception) {
            WalletSeedResult.UNREADABLE
        } finally {
            generated.fill(0)
        }
    }

    private fun ensureWalletSeedLocked(
        app: Context,
        overwriteUnreadable: Boolean = false,
        destroySupersededKekOnCommit: Boolean = true
    ): WalletSeedResult {
        return when (val res = readWalletSeedBytesLocked(app)) {
            is VaultReadResult.Present -> {
                res.bytes.fill(0)
                WalletSeedResult.KEPT
            }
            is VaultReadResult.Unreadable -> {
                if (overwriteUnreadable) {
                    writeFreshWalletSeedLocked(
                        app = app,
                        overwriteUnreadable = true,
                        destroySupersededKekOnCommit = destroySupersededKekOnCommit
                    )
                } else {
                    WalletSeedResult.UNREADABLE
                }
            }
            is VaultReadResult.Absent -> writeFreshWalletSeedLocked(
                app = app,
                overwriteUnreadable = false,
                destroySupersededKekOnCommit = destroySupersededKekOnCommit
            )
        }
    }

    fun <T> useWalletSeedBytes(context: Context, block: (ByteArray) -> T): T? {
        ensureInit(context)
        val app = context.applicationContext
        val res = synchronized(lock) {
            if (isWipingLocked() || _state.value.walletUnreadable || !_state.value.hasAccount) {
                return@synchronized VaultReadResult.Absent
            }
            val read = try {
                walletVaultLocked(app).read(::isValidWalletSeedBytes)
            } catch (_: Exception) {
                VaultReadResult.Unreadable
            }
            if (read is VaultReadResult.Unreadable && !isWipingLocked() && _state.value.hasAccount) {
                clearCachedWalletKeyLocked()
                _state.value = _state.value.copy(walletUnreadable = true)
                setWalletUnreadableNotice(true)
                initialized = false
                lastStoreOpenFailureAtMs = monotonicMs()
                vaultEpoch++
            }
            read
        }
        return when (res) {
            is VaultReadResult.Present -> {
                try {
                    block(res.bytes)
                } finally {
                    res.bytes.fill(0)
                }
            }
            else -> null
        }
    }

    fun walletSeedHex(context: Context): String? =
        useWalletSeedBytes(context) { bytesToHex(it) }

    fun kaspaWalletKey(context: Context): KaspaWalletKey.DerivedWallet? {
        ensureInit(context)
        val app = context.applicationContext
        var genAtStart = -1L
        val seedRead: VaultReadResult = synchronized(lock) {
            if (isWipingLocked() || _state.value.walletUnreadable || !_state.value.hasAccount) {
                clearCachedWalletKeyLocked()
                return@synchronized VaultReadResult.Absent
            }
            genAtStart = vaultEpoch
            val read = try {
                walletVaultLocked(app).read(::isValidWalletSeedBytes)
            } catch (_: Exception) {
                VaultReadResult.Unreadable
            }
            if (read is VaultReadResult.Unreadable && !isWipingLocked() && _state.value.hasAccount) {
                clearCachedWalletKeyLocked()
                _state.value = _state.value.copy(walletUnreadable = true)
                setWalletUnreadableNotice(true)
                initialized = false
                lastStoreOpenFailureAtMs = monotonicMs()
                vaultEpoch++
            }
            read
        }
        if (seedRead !is VaultReadResult.Present) return null

        val digest: String
        val fresh: KaspaWalletKey.DerivedWallet?
        try {
            digest = sha256Hex(seedRead.bytes)
            synchronized(lock) {
                if (vaultEpoch == genAtStart && !isWipingLocked() && !_state.value.walletUnreadable && _state.value.hasAccount) {
                    cachedWalletKey?.takeIf { it.seedDigestHex == digest }?.let { return it.wallet.callerCopy() }
                }
            }
            if (!ensureWordlistLoaded(context)) return null
            fresh = KaspaWalletKey.fromWalletSeedBytes(seedRead.bytes)
        } finally {
            seedRead.bytes.fill(0)
        }
        if (fresh == null) return null

        synchronized(lock) {
            if (vaultEpoch != genAtStart || isWipingLocked() || !_state.value.hasAccount || _state.value.walletUnreadable) {
                fresh.zeroize()
                return null
            }
            val existing = cachedWalletKey
            if (existing != null && existing.seedDigestHex == digest) {
                fresh.zeroize()
                return existing.wallet.callerCopy()
            }
            clearCachedWalletKeyLocked()
            cachedWalletKey = WalletKeyCacheEntry(digest, fresh)
            return fresh.callerCopy()
        }
    }

    inline fun <T> useKaspaWallet(
        context: Context,
        block: (KaspaWalletKey.DerivedWallet) -> T
    ): T? {
        val wallet = kaspaWalletKey(context) ?: return null
        return try {
            block(wallet)
        } finally {
            wallet.zeroize()
        }
    }

    private fun KaspaWalletKey.DerivedWallet.callerCopy() =
        copy(privateKey = privateKey.copyOf())

    fun walletAddress(context: Context): String? {
        ensureInit(context)
        synchronized(lock) {
            if (initialized && !isWipingLocked() && !_state.value.walletUnreadable && _state.value.hasAccount) {
                cachedWalletKey?.wallet?.address?.let { return it }
            }
        }
        return useKaspaWallet(context) { it.address }
    }

    fun walletRecoveryWords(context: Context): List<String>? =
        useKaspaWallet(context) { it.recoveryWords }

    private fun ensureWordlistLoaded(context: Context): Boolean {
        return try {
            Bip39.words()
            true
        } catch (_: Exception) {
            try {
                assetWordlistOpener(context).use {
                    Bip39.loadWordList(it)
                }
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    fun refreshMeshBinding(
        context: Context,
        peerIdHex: String,
        noisePublicKey: ByteArray,
        signingPublicKey: ByteArray
    ) {
        ensureInit(context)
        cachedBindingKey = null
    }

    fun <T> useAccountPrivateKeyBytes(context: Context, block: (ByteArray) -> T): T? {
        ensureInit(context)
        val app = context.applicationContext
        val res = synchronized(lock) {
            if (isWipingLocked() || !_state.value.hasAccount) {
                return@synchronized VaultReadResult.Absent
            }
            val read = try {
                accountVaultLocked(app).read(::isValidAccountKeyBytes)
            } catch (_: Exception) {
                VaultReadResult.Unreadable
            }
            if (read is VaultReadResult.Unreadable && !isWipingLocked() && _state.value.hasAccount) {
                clearCachedWalletKeyLocked()
                _state.value = _state.value.copy(publicKeyHex = null, walletUnreadable = true)
                setWalletUnreadableNotice(true)
                initialized = false
                lastStoreOpenFailureAtMs = monotonicMs()
                vaultEpoch++
            }
            read
        }
        return when (res) {
            is VaultReadResult.Present -> {
                try {
                    block(res.bytes)
                } finally {
                    res.bytes.fill(0)
                }
            }
            else -> null
        }
    }

    fun privateKeyHex(context: Context): String? =
        useAccountPrivateKeyBytes(context) { bytesToHex(it) }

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

    private val followMarksLock = Any()

    fun autoSeededFollows(context: Context): Set<String>? = synchronized(followMarksLock) {
        val raw = prefs(context).getString(P_AUTO_SEEDED, null) ?: return@synchronized null
        splitKeys(raw).toSet()
    }

    fun setAutoSeededFollows(context: Context, pubkeys: Collection<String>) = synchronized(followMarksLock) {
        prefs(context).edit().putString(P_AUTO_SEEDED, pubkeys.joinToString(",") { it.trim().lowercase() }).apply()
    }

    fun touchedFollows(context: Context): Set<String> = synchronized(followMarksLock) {
        splitKeys(prefs(context).getString(P_TOUCHED_FOLLOWS, null).orEmpty()).toSet()
    }

    fun markFollowTouched(context: Context, pubkey: String) = synchronized(followMarksLock) {
        val key = pubkey.trim().lowercase()
        val p = prefs(context)
        val touched = (splitKeys(p.getString(P_TOUCHED_FOLLOWS, null).orEmpty()).filter { it != key } + key)
            .takeLast(MAX_TOUCHED_FOLLOWS)
        val ed = p.edit().putString(P_TOUCHED_FOLLOWS, touched.joinToString(","))
        p.getString(P_AUTO_SEEDED, null)?.let { raw ->
            ed.putString(P_AUTO_SEEDED, splitKeys(raw).filter { it != key }.joinToString(","))
        }
        ed.apply()
    }

    private fun splitKeys(raw: String): List<String> =
        raw.split(',').map { it.trim().lowercase() }.filter { it.length == 64 }.distinct()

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
        _legacyKeyReplacedNotice.value = false
    }

    fun dismissWalletUnreadableNotice() {
        walletNoticeDismissed = true
        _walletUnreadableNotice.value = false
    }

    suspend fun remove(context: Context): Boolean = wipe(context, includeMeshAndLocalStores = true)

    suspend fun wipe(context: Context, includeMeshAndLocalStores: Boolean = true): Boolean {
        val app = context.applicationContext
        ensureInit(app)
        return withContext(Dispatchers.IO + NonCancellable) {
            wipeMutex.withLock {
                synchronized(lock) {
                    wipeDepth++
                    _state.value = _state.value.copy(wiping = true)
                }
                var vaultsDeleted = true
                try {
                    var ok = true
                    if (includeMeshAndLocalStores) {
                        runCatching { LinkServiceHolder.tryGetLinkController()?.stop() }
                        runCatching { OnlineDmService.clearState() }
                        runCatching { OnlineDmService.getInstance(app).clearAll() }
                        runCatching { RelayPool.getInstance(app).clearAllOnPanic() }
                    }
                    synchronized(lock) {
                        vaultEpoch++
                        val acctVault = try { accountVaultLocked(app) } catch (_: Exception) { null }
                        val walVault = try { walletVaultLocked(app) } catch (_: Exception) { null }
                        if (acctVault == null || !acctVault.delete()) {
                            ok = false
                            vaultsDeleted = false
                        }
                        if (walVault == null || !walVault.delete()) {
                            ok = false
                            vaultsDeleted = false
                        }
                        cachedAccountVault = null
                        cachedWalletVault = null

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
                        _state.value = State(loaded = true, wiping = true)
                        initialized = vaultsDeleted
                    }
                    try { FeedNetwork.wipe(app) } catch (_: Exception) { ok = false }
                    try { RelayListStore.wipe(app) } catch (_: Exception) { ok = false }
                    try { PictureLoader.clear(app) } catch (_: Exception) { ok = false }
                    try {
                        if (!MediaHelper.clearAllMedia(app)) ok = false
                    } catch (_: Exception) {
                        ok = false
                    }
                    try { KaspaPreferenceManager.wipe(app) } catch (_: Exception) { ok = false }
                    try {
                        if (!ChatPaymentStore.clear(app)) ok = false
                    } catch (_: Exception) {
                        ok = false
                    }
                    try { CircleService.wipe(app) } catch (_: Exception) { ok = false }
                    try {
                        if (!SwapTradeStore.wipe(app)) ok = false
                    } catch (_: Exception) {
                        ok = false
                    }
                    try {
                        if (!PlayService.wipe(app)) ok = false
                    } catch (_: Exception) {
                        ok = false
                    }
                    try {
                        if (!KaspaWalletRuntime.wipe(app)) ok = false
                    } catch (_: Exception) {
                        ok = false
                    }
                    try {
                        if (!BaseWalletRuntime.wipe(app)) ok = false
                    } catch (_: Exception) {
                        ok = false
                    }
                    try { FeedDatabase.getInstance(app).wipeAll() } catch (_: Exception) { ok = false }
                    try { KyrnShellAlertsSeen.clear(app) } catch (_: Exception) { }
                    try { NearbyBatteryHintPrefs.clear(app) } catch (_: Exception) { }
                    try { CrashReporter.dismiss(app) } catch (_: Exception) { }
                    try {
                        app.getSharedPreferences("peer_availability_notifications", Context.MODE_PRIVATE)
                            .edit().clear().commit()
                    } catch (_: Exception) { }
                    if (includeMeshAndLocalStores) {
                        if (!clearAccountSessionAndCarryStores(app, includeMeshIdentityReset = true)) {
                            ok = false
                        }
                        try { OnlineDmService.resetSubscriptions() } catch (_: Exception) { }
                    }
                    ok
                } finally {
                    synchronized(lock) {
                        if (wipeDepth > 0) wipeDepth--
                        if (!vaultsDeleted) {
                            initialized = false
                            reloadStateFromDiskLocked(app)
                        } else if (!isWipingLocked()) {
                            _state.value = State(loaded = true, wiping = false)
                        }
                    }
                }
            }
        }
    }

    private suspend fun clearAccountSessionAndCarryStores(
        app: Context,
        includeMeshIdentityReset: Boolean,
        preserveAccountPubkey: String? = null
    ): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        var allCleared = true
        val hadPersistence = KyrnServicesAppStateStore.hasConversationPersistence()
        try {
            try { OnlineDmService.clearState() } catch (_: Exception) { }
            try { OnlineDmService.getInstance(app).clearAll() } catch (_: Exception) { }
            try { RelayPool.getInstance(app).clearAllOnPanic() } catch (_: Exception) { }
            try { ContactVerification.clearCache() } catch (_: Exception) { }

            try {
                val clearedConversations = if (preserveAccountPubkey != null) {
                    KyrnServicesAppStateStore.clearPrivateConversationsForOtherOwners(app, preserveAccountPubkey)
                } else {
                    KyrnServicesAppStateStore.panicClearPrivateConversations(app)
                }
                if (!clearedConversations) {
                    allCleared = false
                }
                KyrnServicesAppStateStore.clear()
                KyrnServicesAppStateStore.setNickname("")
            } catch (_: Exception) {
                allCleared = false
                try { KyrnServicesAppStateStore.clear() } catch (_: Exception) { }
                try {
                    app.deleteDatabase(ChatStore.DB_NAME)
                } catch (_: Exception) { }
            }

            try {
                val router = MessageCoordinator.tryGetInstance()
                val outboxCleared = if (router != null) {
                    router.clearAll()
                } else {
                    MessageOutboxDatabase.clearStoredOutbox(app)
                }
                if (!outboxCleared) allCleared = false
            } catch (_: Exception) {
                allCleared = false
                try {
                    app.deleteDatabase(MessageOutboxDatabase.DEFAULT_DATABASE_NAME)
                } catch (_: Exception) {
                }
            }

            try {
                GatewayService.shared.wipeForPanic(app, resetPreferences = false)
            } catch (_: Exception) { }
            try {
                val controller = LinkServiceHolder.tryGetLinkController()
                if (controller != null) {
                    controller.wipeAndRotate()
                } else {
                    EnvelopeQueue.deleteDatabaseFiles(app)
                }
            } catch (_: Exception) { }

            try {
                if (!KyrnServicesSeenMessageStore.getInstance(app).clear()) {
                    allCleared = false
                }
            } catch (_: Exception) {
                allCleared = false
            }
            try { SimpleSpamGuard.shared.reset() } catch (_: Exception) { }

            try {
                if (!VerifiedAccountBindings.wipe(app)) allCleared = false
            } catch (_: Exception) {
                allCleared = false
            }
            if (preserveAccountPubkey != null) {
                try { DmRecipients.clearOtherOwners(app, preserveAccountPubkey) } catch (_: Exception) { }
                try { PqOwnPrekeys.clearOtherOwners(app, preserveAccountPubkey) } catch (_: Exception) { }
                try { PqPins.clearOtherOwners(app, preserveAccountPubkey) } catch (_: Exception) { }
            } else {
                try { DmRecipients.wipe(app) } catch (_: Exception) { }
                try { PqOwnPrekeys.wipe(app) } catch (_: Exception) { }
                try { PqPins.wipe(app) } catch (_: Exception) { }
            }
            DmSendFailures.clearAll()
            PqPrekeyRecheck.clear()
            try { BoardService.wipeForPanic(app) } catch (_: Exception) { }
            try { NearbyFeedService.tryGetShared()?.wipe() } catch (_: Exception) { }

            try { BlockedPeerStore.clearAll(app) } catch (_: Exception) { }
            try {
                if (!ChatListPreferences.getInstance(app).clearAll()) {
                    allCleared = false
                }
            } catch (_: Exception) {
                allCleared = false
            }
            try {
                AccountAliasRegistry.initialize(app)
                if (!AccountAliasRegistry.clear(app)) allCleared = false
            } catch (_: Exception) {
                allCleared = false
            }
            try {
                if (!ContactStore.clearAll(app)) allCleared = false
            } catch (_: Exception) {
                allCleared = false
            }

            try { KyrnNotifier.clearAllForAccountReset(app) } catch (_: Exception) { }
            try { NostrIdentityBridge.clearAllAssociations(app) } catch (_: Exception) { }
            try { KyrnShellAlertsSeen.clear(app) } catch (_: Exception) { }
            try { NearbyBatteryHintPrefs.clear(app) } catch (_: Exception) { }
            try { StarterPacks.clearCache(app) } catch (_: Exception) { }
            try { YouTubePlayerCleanup.wipeAll(app) } catch (_: Exception) { }
            try { InboxPrefs.wipe(app) } catch (_: Exception) { }
            try { CrashReporter.dismiss(app) } catch (_: Exception) { }
            try {
                app.getSharedPreferences("peer_availability_notifications", Context.MODE_PRIVATE)
                    .edit().clear().commit()
            } catch (_: Exception) { }

            val clearIdentityVault = {
                if (!wipeIdentityVault(app)) allCleared = false
            }
            try {
                val result = LinkServiceHolder.wipeAndRecreateIfRunning(
                    app,
                    preserveAccountKeys = !includeMeshIdentityReset,
                    resetGatewayPreferences = false
                ) {
                    clearIdentityVault()
                }
                if (!result.encryptionCleared) allCleared = false
            } catch (_: Exception) {
                allCleared = false
                clearIdentityVault()
            }
            allCleared
        } finally {
            try { KyrnServicesAppStateStore.resumePrivateConversationsAfterPanic() } catch (_: Exception) { }
        }
    }

    internal fun wipeIdentityVault(app: Context): Boolean {
        val wiped = try {
            IdentityVault(app).wipe()
        } catch (_: Exception) {
            false
        }
        if (wiped) return true
        val hasKeyStore = runCatching { KeyStore.getInstance("AndroidKeyStore"); true }.getOrDefault(false)
        if (!hasKeyStore) {
            val f = File(
                TinkFileSecretVault.defaultVaultDir(app),
                KeyStoreVault.backingVaultName(IdentityVault.VAULT_NAME)
            )
            return !f.exists()
        }
        return false
    }

    internal fun resetForTests() {
        synchronized(lock) {
            vaultEpoch++
            initialized = false
            cachedAccountVault = null
            cachedWalletVault = null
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
            monotonicClockForTests = null
            assetWordlistOpener = { ctx -> ctx.assets.open("bip39-wordlist-english.txt") }
        }
    }
}
