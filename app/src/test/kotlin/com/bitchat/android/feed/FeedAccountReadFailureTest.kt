package com.bitchat.android.feed

import android.content.Context
import android.content.SharedPreferences
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.nostr.NostrCrypto
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FeedAccountReadFailureTest {

    private class ThrowingReadSharedPreferences : SharedPreferences {
        private val raw = linkedMapOf<String, String?>()
        val throwingReadKeys = mutableSetOf<String>()
        val writeCounts = linkedMapOf<String, Int>()

        fun seedRaw(key: String, value: String) {
            raw[key] = value
        }

        fun storedRaw(key: String): String? = raw[key]

        override fun getAll(): MutableMap<String, *> = raw.toMutableMap()

        override fun getString(key: String?, defValue: String?): String? {
            if (key != null && key in throwingReadKeys) {
                throw RuntimeException("simulated keystore decrypt failure for $key")
            }
            return raw[key] ?: defValue
        }

        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = defValue
        override fun getLong(key: String?, defValue: Long): Long = defValue
        override fun getFloat(key: String?, defValue: Float): Float = defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
        override fun contains(key: String?): Boolean = key != null && raw.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, String?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = this
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = this
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = this
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = this
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = this
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = null
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                commitCount++
                if (failCommits) return false
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) raw.clear()
                for ((k, v) in pending) {
                    writeCounts[k] = (writeCounts[k] ?: 0) + 1
                    if (v == null) raw.remove(k) else raw[k] = v
                }
            }
        }

        var failCommits = false
        var commitCount = 0

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private lateinit var context: Context
    private lateinit var prefs: ThrowingReadSharedPreferences

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("feed_account", Context.MODE_PRIVATE).edit().clear().commit()
        FeedNetwork.offlineForTests = true
        prefs = ThrowingReadSharedPreferences()
        FeedAccount.secureProvider = { SecureIdentityStateManager(prefs, testOnly = true) }
        FeedAccount.resetForTests()
    }

    @After
    fun tearDown() {
        FeedAccount.resetForTests()
        context.getSharedPreferences("feed_account", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.secureProvider = null
        FeedNetwork.offlineForTests = false
    }

    @Test
    fun `wallet seed throwing on read leaves stored seed bytes untouched and marks wallet unreadable`() {
        val (acctPriv, acctPub) = NostrCrypto.generateKeyPair()
        val storedSeed = "deadbeef".repeat(8)
        prefs.seedRaw("feed_account_privkey_hex", acctPriv)
        prefs.seedRaw("nostr_private_key", acctPriv)
        prefs.seedRaw("wallet_seed_hex", storedSeed)
        prefs.throwingReadKeys += "wallet_seed_hex"

        FeedAccount.ensureInit(context)

        assertEquals(storedSeed, prefs.storedRaw("wallet_seed_hex"))
        assertEquals(0, prefs.writeCounts["wallet_seed_hex"] ?: 0)
        assertNull(FeedAccount.walletSeedHex(context))
        assertNull(FeedAccount.kaspaWalletKey(context))
        assertEquals(acctPub, FeedAccount.state.value.publicKeyHex)
        assertTrue(FeedAccount.state.value.walletUnreadable)
        assertTrue(FeedAccount.walletUnreadableNotice.value)
        assertTrue(FeedAccount.WALLET_UNREADABLE_MESSAGE.contains("backup file", ignoreCase = true))
        assertTrue(FeedAccount.WALLET_UNREADABLE_MESSAGE.contains("Kaspium", ignoreCase = true))
        assertTrue(FeedAccount.WALLET_UNREADABLE_MESSAGE.contains("Kaspa NG", ignoreCase = true))
        assertEquals(
            "This phone's current wallet can't be read. Restoring replaces it; you can still use its 24 words in another Kaspa wallet.",
            FeedAccount.RESTORE_OVER_UNREADABLE_WALLET_MESSAGE
        )
    }

    @Test
    fun `account key throwing on read leaves stored account key and seed untouched`() {
        val (acctPriv, _) = NostrCrypto.generateKeyPair()
        val storedSeed = "cafebabe".repeat(8)
        prefs.seedRaw("feed_account_privkey_hex", acctPriv)
        prefs.seedRaw("wallet_seed_hex", storedSeed)
        prefs.throwingReadKeys += "feed_account_privkey_hex"

        FeedAccount.ensureInit(context)

        assertEquals(acctPriv, prefs.storedRaw("feed_account_privkey_hex"))
        assertEquals(storedSeed, prefs.storedRaw("wallet_seed_hex"))
        assertEquals(0, prefs.writeCounts["feed_account_privkey_hex"] ?: 0)
        assertEquals(0, prefs.writeCounts["nostr_private_key"] ?: 0)
        assertEquals(0, prefs.writeCounts["wallet_seed_hex"] ?: 0)
        assertFalse(FeedAccount.state.value.hasAccount)
        assertNull(FeedAccount.state.value.publicKeyHex)
        assertNull(FeedAccount.walletSeedHex(context))
        assertTrue(FeedAccount.state.value.walletUnreadable)
        assertTrue(FeedAccount.walletUnreadableNotice.value)
    }

    @Test
    fun `absent entries leave fresh install unsigned until createNew generates account and wallet seed`() {
        FeedAccount.ensureInit(context)

        assertTrue(FeedAccount.state.value.loaded)
        assertFalse(FeedAccount.state.value.hasAccount)
        assertFalse(FeedAccount.state.value.walletUnreadable)
        assertFalse(FeedAccount.walletUnreadableNotice.value)
        assertNull(prefs.storedRaw("feed_account_privkey_hex"))
        assertNull(prefs.storedRaw("wallet_seed_hex"))

        assertTrue(FeedAccount.createNew(context))
        assertTrue(FeedAccount.state.value.hasAccount)
        assertFalse(FeedAccount.state.value.walletUnreadable)
        assertNotNull(prefs.storedRaw("feed_account_privkey_hex"))
        assertNotNull(prefs.storedRaw("wallet_seed_hex"))
    }

    @Test
    fun `restoreBackup succeeds when stored seed throws on read and ends with restored key and seed`() = runBlocking {
        val (oldPriv, _) = NostrCrypto.generateKeyPair()
        val oldSeed = "deadbeef".repeat(8)
        prefs.seedRaw("feed_account_privkey_hex", oldPriv)
        prefs.seedRaw("nostr_private_key", oldPriv)
        prefs.seedRaw("wallet_seed_hex", oldSeed)
        prefs.throwingReadKeys += "wallet_seed_hex"

        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.walletUnreadable)

        val (newPriv, newPub) = NostrCrypto.generateKeyPair()
        val newSeed = "01234567".repeat(8)
        // Once new values are written cleanly, reading back succeeds on those entries.
        prefs.throwingReadKeys.remove("wallet_seed_hex")
        // Verify restore still succeeds even while reading the OLD seed throws on rollback capture:
        var seedReads = 0
        val throwingBeforeWritePrefs = object : SharedPreferences by prefs {
            override fun getString(key: String?, defValue: String?): String? {
                if (key == "wallet_seed_hex" && seedReads++ == 0) {
                    throw RuntimeException("old seed unreadable before write")
                }
                return prefs.getString(key, defValue)
            }
        }
        FeedAccount.secureProvider = { SecureIdentityStateManager(throwingBeforeWritePrefs, testOnly = true) }

        val ok = FeedAccount.restoreBackup(
            context,
            PortableBackup.RestoreResult.Ok(
                accountPrivateKeyHex = newPriv,
                walletSeedHex = newSeed,
                createdAt = 1_700_000_000L
            )
        )

        assertTrue(ok)
        assertEquals(newPriv, prefs.storedRaw("feed_account_privkey_hex"))
        assertEquals(newSeed, prefs.storedRaw("wallet_seed_hex"))
        assertEquals(newPub, FeedAccount.state.value.publicKeyHex)
        assertEquals(newSeed, FeedAccount.walletSeedHex(context))
        assertFalse(FeedAccount.state.value.walletUnreadable)
        assertFalse(FeedAccount.walletUnreadableNotice.value)
    }

    @Test
    fun `createNew refuses to overwrite unreadable account key unless confirmed and aborts if key transiently recovers`() {
        val (acctPriv, acctPub) = NostrCrypto.generateKeyPair()
        val storedSeed = "deadbeef".repeat(8)
        prefs.seedRaw("feed_account_privkey_hex", acctPriv)
        prefs.seedRaw("wallet_seed_hex", storedSeed)
        prefs.throwingReadKeys += "feed_account_privkey_hex"
        prefs.throwingReadKeys += "wallet_seed_hex"

        FeedAccount.ensureInit(context)
        assertFalse(FeedAccount.state.value.hasAccount)
        assertTrue(FeedAccount.state.value.walletUnreadable)

        assertFalse(FeedAccount.createNew(context))
        assertEquals(acctPriv, prefs.storedRaw("feed_account_privkey_hex"))
        assertEquals(0, prefs.writeCounts["feed_account_privkey_hex"] ?: 0)

        // If the previously unreadable keys transiently become readable before overwrite,
        // createNew(overwriteUnreadable = true) must abort, reload state, and leave keys untouched.
        prefs.throwingReadKeys.clear()
        assertFalse(FeedAccount.createNew(context, overwriteUnreadable = true))
        assertEquals(acctPriv, prefs.storedRaw("feed_account_privkey_hex"))
        assertEquals(storedSeed, prefs.storedRaw("wallet_seed_hex"))
        assertEquals(acctPub, FeedAccount.state.value.publicKeyHex)
        assertFalse(FeedAccount.state.value.walletUnreadable)

        // When keys remain genuinely unreadable until written, confirmed overwrite replaces both
        // the account key and the unreadable wallet seed cleanly.
        FeedAccount.resetForTests()
        prefs.throwingReadKeys += "feed_account_privkey_hex"
        prefs.throwingReadKeys += "wallet_seed_hex"
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.walletUnreadable)
        prefs.throwingReadKeys.clear()
        val unreadableUntilWritten = object : SharedPreferences by prefs {
            override fun getString(key: String?, defValue: String?): String? {
                if (key != null && key in setOf("feed_account_privkey_hex", "wallet_seed_hex") &&
                    (prefs.writeCounts[key] ?: 0) == 0
                ) {
                    throw RuntimeException("old $key still unreadable")
                }
                return prefs.getString(key, defValue)
            }
        }
        FeedAccount.secureProvider = { SecureIdentityStateManager(unreadableUntilWritten, testOnly = true) }

        assertTrue(FeedAccount.createNew(context, overwriteUnreadable = true))
        assertTrue(FeedAccount.state.value.hasAccount)
        assertFalse(FeedAccount.state.value.walletUnreadable)
        assertNotNull(FeedAccount.walletSeedHex(context))
        assertFalse(FeedAccount.walletSeedHex(context).equals(storedSeed, ignoreCase = true))
        assertFalse(FeedAccount.state.value.walletBackedUp)
    }

    @Test
    fun `confirmed createNew keeps a wallet seed that becomes readable after the pre-read`() {
        val (acctPriv, _) = NostrCrypto.generateKeyPair()
        val storedSeed = "deadbeef".repeat(8)
        prefs.seedRaw("feed_account_privkey_hex", acctPriv)
        prefs.seedRaw("wallet_seed_hex", storedSeed)
        prefs.throwingReadKeys += "feed_account_privkey_hex"
        prefs.throwingReadKeys += "wallet_seed_hex"
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.walletUnreadable)
        prefs.throwingReadKeys.clear()

        // Only the first read of each key fails (the pre-read); the seed is readable again by the time
        // ensureWalletSeedLocked checks it, so it must be kept rather than replaced.
        var secretReads = 0
        var seedReads = 0
        val recoversAfterPreRead = object : SharedPreferences by prefs {
            override fun getString(key: String?, defValue: String?): String? {
                if (key == "feed_account_privkey_hex" && secretReads++ == 0) {
                    throw RuntimeException("old account key unreadable on pre-read")
                }
                if (key == "wallet_seed_hex" && seedReads++ == 0) {
                    throw RuntimeException("old wallet seed unreadable on pre-read")
                }
                return prefs.getString(key, defValue)
            }
        }
        FeedAccount.secureProvider = { SecureIdentityStateManager(recoversAfterPreRead, testOnly = true) }

        assertTrue(FeedAccount.createNew(context, overwriteUnreadable = true))
        assertTrue(FeedAccount.state.value.hasAccount)
        assertFalse(FeedAccount.state.value.walletUnreadable)
        assertEquals(storedSeed, prefs.storedRaw("wallet_seed_hex"))
        assertEquals(0, prefs.writeCounts["wallet_seed_hex"] ?: 0)
        assertEquals(storedSeed, FeedAccount.walletSeedHex(context))
    }

    private fun identityFile() =
        java.io.File(context.applicationInfo.dataDir, "shared_prefs/bitchat_identity.xml")

    private fun keepCopies() =
        context.noBackupFilesDir.listFiles { f -> f.name.endsWith(".keep") }?.toList().orEmpty()

    private fun restoreResult(priv: String) = PortableBackup.RestoreResult.Ok(
        accountPrivateKeyHex = priv,
        walletSeedHex = "01234567".repeat(8),
        createdAt = 1_700_000_000L
    )

    @Test
    fun `confirmed restore puts the unreadable store file back when the reopen fails`() = runBlocking {
        val file = identityFile()
        file.parentFile?.mkdirs()
        val oldContent = "<map><string name=\"k\">old-encrypted-entries</string></map>"
        file.writeText(oldContent)
        try {
            FeedAccount.secureProvider = {
                SecureIdentityStateManager(prefs, testOnly = true, unreadableBackingStore = true)
            }
            FeedAccount.ensureInit(context)
            assertTrue(FeedAccount.state.value.walletUnreadable)

            val (newPriv, _) = NostrCrypto.generateKeyPair()
            assertFalse(FeedAccount.restoreBackup(context, restoreResult(newPriv)))

            assertTrue(file.exists())
            assertEquals(oldContent, file.readText())
            assertTrue(keepCopies().isEmpty())
        } finally {
            file.delete()
        }
    }

    @Test
    fun `confirmed restore drops the aside copy only after new keys are committed`() = runBlocking {
        val file = identityFile()
        file.parentFile?.mkdirs()
        file.writeText("<map><string name=\"k\">old-encrypted-entries</string></map>")
        try {
            var opens = 0
            // ensureInit, restore's first open and the reopen retry all fail; the open after the
            // file is replaced succeeds.
            FeedAccount.secureProvider = {
                SecureIdentityStateManager(prefs, testOnly = true, unreadableBackingStore = opens++ < 3)
            }
            FeedAccount.ensureInit(context)
            val (newPriv, newPub) = NostrCrypto.generateKeyPair()
            assertTrue(FeedAccount.restoreBackup(context, restoreResult(newPriv)))
            assertEquals(newPub, FeedAccount.state.value.publicKeyHex)
            assertFalse(file.exists())
            assertTrue(keepCopies().isEmpty())
        } finally {
            file.delete()
        }
    }

    @Test
    fun `confirmed restore does not delete the store when a retried open succeeds`() = runBlocking {
        val file = identityFile()
        file.parentFile?.mkdirs()
        file.writeText("<map><string name=\"k\">entries</string></map>")
        try {
            var opens = 0
            FeedAccount.secureProvider = {
                SecureIdentityStateManager(prefs, testOnly = true, unreadableBackingStore = opens++ < 2)
            }
            FeedAccount.ensureInit(context)
            val (newPriv, _) = NostrCrypto.generateKeyPair()
            assertTrue(FeedAccount.restoreBackup(context, restoreResult(newPriv)))
            // ensureInit, restore's first open and the successful retry: three opens. The delete path
            // always reopens the store (a fourth open), so this shows the store was not deleted.
            // (The file itself can't be checked here: post-restore cache cleanup also touches the
            // test's data folder under Robolectric.)
            assertEquals(3, opens)
            assertTrue(keepCopies().isEmpty())
        } finally {
            file.delete()
        }
    }

    @Test
    fun `dismissed wallet notice stays dismissed and background polls do not reopen a failing store`() {
        var opens = 0
        FeedAccount.secureProvider = {
            opens++
            SecureIdentityStateManager(prefs, testOnly = true, unreadableBackingStore = true)
        }
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.walletUnreadableNotice.value)
        val opensAfterFirstInit = opens

        FeedAccount.dismissWalletUnreadableNotice()
        assertFalse(FeedAccount.walletUnreadableNotice.value)

        // Wallet/Nostr polls call ensureInit, walletSeedHex and privateKeyHex repeatedly.
        repeat(5) {
            FeedAccount.ensureInit(context)
            assertNull(FeedAccount.walletSeedHex(context))
            assertNull(FeedAccount.privateKeyHex(context))
        }
        assertFalse(FeedAccount.walletUnreadableNotice.value)
        assertEquals(opensAfterFirstInit, opens)
        assertTrue(FeedAccount.state.value.walletUnreadable)
    }

    @Test
    fun `replace warning names the readable account and its missing backup`() {
        val signIn = FeedAccount.replacesReadableAccountMessage(backupOpened = false, restoring = false)
        assertTrue(signIn.contains("replaces the current account"))
        assertTrue(signIn.contains("no backup yet"))
        val restore = FeedAccount.replacesReadableAccountMessage(backupOpened = false, restoring = true)
        assertTrue(restore.contains("different account"))
        assertTrue(restore.contains("no backup yet"))
        assertFalse(FeedAccount.replacesReadableAccountMessage(backupOpened = true, restoring = false).contains("no backup"))
    }

    @Test
    fun `confirmed unreadable overwrite aborts when the keys were already reloaded as readable`() = runBlocking {
        // a background ensureInit reloaded the recovered keys (state no longer unreadable)
        // just before the user confirmed the replace dialog. The readable account must be kept.
        val (acctPriv, acctPub) = NostrCrypto.generateKeyPair()
        val storedSeed = "deadbeef".repeat(8)
        prefs.seedRaw("feed_account_privkey_hex", acctPriv)
        prefs.seedRaw("nostr_private_key", acctPriv)
        prefs.seedRaw("wallet_seed_hex", storedSeed)
        FeedAccount.ensureInit(context)
        assertEquals(acctPub, FeedAccount.state.value.publicKeyHex)
        assertFalse(FeedAccount.state.value.walletUnreadable)

        assertFalse(FeedAccount.createNew(context, overwriteUnreadable = true))
        val (otherPriv, _) = NostrCrypto.generateKeyPair()
        assertFalse(
            FeedAccount.restoreBackup(context, restoreResult(otherPriv), confirmedOverUnreadable = true)
        )

        assertEquals(acctPriv, prefs.storedRaw("feed_account_privkey_hex"))
        assertEquals(storedSeed, prefs.storedRaw("wallet_seed_hex"))
        assertEquals(acctPub, FeedAccount.state.value.publicKeyHex)
    }

    @Test
    fun `createNew without confirmation blocks when only wallet seed is unreadable`() {
        val storedSeed = "deadbeef".repeat(8)
        prefs.seedRaw("wallet_seed_hex", storedSeed)
        prefs.throwingReadKeys += "wallet_seed_hex"

        FeedAccount.ensureInit(context)
        assertFalse(FeedAccount.createNew(context, overwriteUnreadable = false))
        assertEquals(storedSeed, prefs.storedRaw("wallet_seed_hex"))
    }

    @Test
    fun `unreadable backing store does not latch initialized and NostrIdentityBridge fails closed`() = runBlocking {
        FeedAccount.secureProvider = {
            SecureIdentityStateManager(prefs, testOnly = true, unreadableBackingStore = true)
        }
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.loaded)
        assertTrue(FeedAccount.state.value.walletUnreadable)
        assertFalse(FeedAccount.state.value.hasAccount)
        assertNull(com.bitchat.android.nostr.NostrIdentityBridge.getCurrentNostrIdentity(context))

        // Once the backing store opens again, ensureInit retries instead of staying stuck on initialized=true.
        val (acctPriv, acctPub) = NostrCrypto.generateKeyPair()
        val storedSeed = "abcd1234".repeat(8)
        prefs.seedRaw("feed_account_privkey_hex", acctPriv)
        prefs.seedRaw("nostr_private_key", acctPriv)
        prefs.seedRaw("wallet_seed_hex", storedSeed)
        FeedAccount.secureProvider = { SecureIdentityStateManager(prefs, testOnly = true, unreadableBackingStore = false) }
        FeedAccount.ensureInit(context)
        assertEquals(acctPub, FeedAccount.state.value.publicKeyHex)
        assertFalse(FeedAccount.state.value.walletUnreadable)

        // If reading SECRET_KEY later fails transiently while hasAccount == true, NostrIdentityBridge must return null.
        prefs.throwingReadKeys += "feed_account_privkey_hex"
        assertNull(com.bitchat.android.nostr.NostrIdentityBridge.getCurrentNostrIdentity(context))
        assertEquals(acctPriv, prefs.storedRaw("nostr_private_key"))
    }

    @Test
    fun `external panic wipe holds wiping flag until endExternalPanicWipe and blocks concurrent createNew`() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        FeedAccount.beginExternalPanicWipe()
        try {
            assertTrue(FeedAccount.state.value.wiping)
            assertTrue(FeedAccount.wipe(context, includeMeshAndLocalStores = false))
            assertTrue(FeedAccount.state.value.wiping)
            assertFalse(FeedAccount.createNew(context))
            assertFalse(
                FeedAccount.restoreBackup(
                    context,
                    PortableBackup.RestoreResult.Ok(
                        NostrCrypto.generateKeyPair().first,
                        "12345678".repeat(8),
                        1_700_000_000L
                    )
                )
            )
        } finally {
            FeedAccount.endExternalPanicWipe()
        }
        assertFalse(FeedAccount.state.value.wiping)
        assertTrue(FeedAccount.state.value.loaded)
        assertFalse(FeedAccount.state.value.hasAccount)
    }

    @Test
    fun `storeSecureValuesSynchronously failure aborts restoreBackup with rollback and marks missing seed unreadable`() = runBlocking {
        val sec = SecureIdentityStateManager(prefs, testOnly = true)
        prefs.failCommits = true
        assertFalse(sec.storeSecureValuesSynchronously("k1" to "v1"))
        assertEquals(1, prefs.commitCount)
        assertNull(prefs.storedRaw("k1"))

        prefs.failCommits = false
        assertTrue(sec.storeSecureValuesSynchronously("k1" to "v1", "k2" to "v2"))
        assertEquals("v1", prefs.storedRaw("k1"))
        assertEquals("v2", prefs.storedRaw("k2"))

        // Initial account restored cleanly
        val (priv1, pub1) = NostrCrypto.generateKeyPair()
        val seed1 = "11".repeat(32)
        assertTrue(
            FeedAccount.restoreBackup(
                context,
                PortableBackup.RestoreResult.Ok(priv1, seed1, 1_700_000_000L)
            )
        )

        // Fail only the WALLET_SEED_KEY commit in restoreBackup; rollback commit afterwards succeeds.
        val (priv2, _) = NostrCrypto.generateKeyPair()
        val seed2 = "22".repeat(32)
        val countingRollbackPrefs = object : SharedPreferences by prefs {
            private var failedOnce = false
            override fun edit(): SharedPreferences.Editor {
                val base = prefs.edit()
                var writingSeed = false
                return object : SharedPreferences.Editor by base {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        if (key == "wallet_seed_hex") writingSeed = true
                        return base.putString(key, value)
                    }
                    override fun commit(): Boolean {
                        if (writingSeed && !failedOnce) {
                            failedOnce = true
                            return false
                        }
                        return base.commit()
                    }
                }
            }
        }
        FeedAccount.secureProvider = { SecureIdentityStateManager(countingRollbackPrefs, testOnly = true) }
        val rolledBackOk = FeedAccount.restoreBackup(
            context,
            PortableBackup.RestoreResult.Ok(priv2, seed2, 1_700_000_200L)
        )
        assertFalse(rolledBackOk)
        assertEquals(priv1, FeedAccount.privateKeyHex(context))
        assertEquals(pub1, FeedAccount.state.value.publicKeyHex)
        assertEquals(seed1, FeedAccount.walletSeedHex(context))

        // ensureWalletSeedLocked returns UNREADABLE if synchronous commit fails for absent wallet_seed_hex
        FeedAccount.resetForTests()
        val seedCommitFailPrefs = ThrowingReadSharedPreferences().apply {
            val (p, _) = NostrCrypto.generateKeyPair()
            seedRaw("feed_account_privkey_hex", p)
            seedRaw("nostr_private_key", p)
            failCommits = true
        }
        FeedAccount.secureProvider = { SecureIdentityStateManager(seedCommitFailPrefs, testOnly = true) }
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.walletUnreadable)
        assertNull(seedCommitFailPrefs.storedRaw("wallet_seed_hex"))
    }
}
