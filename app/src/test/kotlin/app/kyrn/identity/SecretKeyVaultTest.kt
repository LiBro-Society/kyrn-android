package app.kyrn.identity

import android.content.Context
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedNetwork
import app.kyrn.kaspa.core.Schnorr
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.hexToByteArray
import app.kyrn.nostr.toHexString
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import java.io.File
import java.security.MessageDigest
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.PortableBackup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SecretKeyVaultTest {
    private lateinit var context: Context
    private lateinit var vaultDir: File
    private lateinit var kekProvider: InMemoryTestKekProvider

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        vaultDir = TinkFileSecretVault.defaultVaultDir(context)
        vaultDir.deleteRecursively()
        KeyStoreVault.clearSharedStatesForTests()
        InMemoryTestKekProvider.clearAllForTests()
        kekProvider = InMemoryTestKekProvider(vaultDir.canonicalPath, testOnly = true)
        context.getSharedPreferences("feed_account", Context.MODE_PRIVATE).edit().clear().commit()
        FeedNetwork.offlineForTests = true
        FeedAccount.accountVaultProvider = { TinkFileSecretVault.accountVault(it, kekProvider) }
        FeedAccount.walletVaultProvider = { TinkFileSecretVault.walletVault(it, kekProvider) }
        FeedAccount.resetForTests()
    }

    @After
    fun tearDown() {
        FeedAccount.resetForTests()
        FeedAccount.accountVaultProvider = null
        FeedAccount.walletVaultProvider = null
        FeedNetwork.offlineForTests = false
        vaultDir.deleteRecursively()
        KeyStoreVault.clearSharedStatesForTests()
        InMemoryTestKekProvider.clearAllForTests()
    }

    @Test
    fun `write encrypts atomically with Tink AEAD and detects 1-bit tamper without deleting file`() {
        val vault = TinkFileSecretVault.walletVault(context, kekProvider)
        val secret = ByteArray(32) { (it + 7).toByte() }

        assertEquals(VaultReadResult.Absent, vault.read { it.size == 32 })
        assertTrue(vault.write(secret))
        assertTrue(vault.vaultFile.exists())

        val rawOnDisk = vault.vaultFile.readBytes()
        assertFalse(rawOnDisk.toHexString().contains(secret.toHexString()))

        val read = vault.read { it.size == 32 } as VaultReadResult.Present
        assertArrayEquals(secret, read.bytes)
        read.bytes.fill(0)

        val tampered = rawOnDisk.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
        vault.vaultFile.writeBytes(tampered)
        assertEquals(VaultReadResult.Unreadable, vault.read { it.size == 32 })
        assertTrue(vault.vaultFile.exists())
    }

    @Test
    fun `swapping account_vault file onto wallet_vault fails AAD authentication`() {
        val acctVault = TinkFileSecretVault.accountVault(context, kekProvider)
        val walVault = TinkFileSecretVault.walletVault(context, kekProvider)
        val secret = ByteArray(32) { (0xA0 + it).toByte() }

        assertTrue(acctVault.write(secret))
        acctVault.vaultFile.copyTo(walVault.vaultFile, overwrite = true)

        assertEquals(VaultReadResult.Unreadable, walVault.read { it.size == 32 })
    }

    @Test
    fun `missing KEK alias while vault file exists fails closed as Unreadable`() {
        val vault = TinkFileSecretVault.accountVault(context, kekProvider)
        val secret = ByteArray(32) { (0x11 + it).toByte() }
        assertTrue(vault.write(secret))

        assertTrue(kekProvider.destroyKey(TinkFileSecretVault.ACCOUNT_KEK_ALIAS))
        assertEquals(VaultReadResult.Unreadable, vault.read { it.size == 32 })
    }

    @Test
    fun `delete removes vault file, aside copies, and destroys KEK alias`() {
        val vault = TinkFileSecretVault.walletVault(context, kekProvider)
        val secret = ByteArray(32) { (0x22 + it).toByte() }
        assertTrue(vault.write(secret))
        val strayTmp = File(vaultDir, "${TinkFileSecretVault.WALLET_VAULT_NAME}.tmp.deadbeef")
        val strayKeep = File(vaultDir, "${TinkFileSecretVault.WALLET_VAULT_NAME}.unreadable-123.keep")
        strayTmp.writeBytes(byteArrayOf(1, 2, 3))
        strayKeep.writeBytes(byteArrayOf(4, 5, 6))

        assertTrue(vault.delete())
        assertFalse(vault.vaultFile.exists())
        assertFalse(strayTmp.exists())
        assertFalse(strayKeep.exists())
        assertEquals(VaultReadResult.Absent, vault.read { it.size == 32 })
    }

    @Test
    fun `IdentityVault wipe does not erase isolated account_vault or wallet_vault`() {
        assertTrue(FeedAccount.createNew(context))
        val acctPub = FeedAccount.state.value.publicKeyHex
        val acctPriv = FeedAccount.privateKeyHex(context)
        val seedHex = FeedAccount.walletSeedHex(context)
        assertNotNull(acctPub)
        assertNotNull(acctPriv)
        assertNotNull(seedHex)

        val identityVault = IdentityVault(KeyStoreVault(context, IdentityVault.VAULT_NAME, kekProvider))
        assertTrue(identityVault.setAccountVerified("ab".repeat(32), true))
        assertTrue(identityVault.wipe())

        FeedAccount.resetForTests()
        FeedAccount.ensureInit(context)
        assertEquals(acctPub, FeedAccount.state.value.publicKeyHex)
        assertEquals(acctPriv, FeedAccount.privateKeyHex(context))
        assertEquals(seedHex, FeedAccount.walletSeedHex(context))
    }

    @Test
    fun `FeedAccount wipe removes both Tink vaults and useKaspaWallet zeroes caller privateKey`() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        var leakedKey: ByteArray? = null
        val addr = FeedAccount.useKaspaWallet(context) { w ->
            leakedKey = w.privateKey
            assertTrue(w.privateKey.any { it != 0.toByte() })
            w.address
        }
        assertNotNull(addr)
        assertTrue(leakedKey!!.all { it == 0.toByte() })

        assertTrue(FeedAccount.wipe(context, includeMeshAndLocalStores = false))
        assertFalse(File(vaultDir, TinkFileSecretVault.ACCOUNT_VAULT_NAME).exists())
        assertFalse(File(vaultDir, TinkFileSecretVault.WALLET_VAULT_NAME).exists())
        assertNull(FeedAccount.privateKeyHex(context))
        assertNull(FeedAccount.walletSeedHex(context))
    }

    @Test
    fun `NostrCrypto and Kaspa Schnorr cross-verify using native secp256k1-kmp`() {
        val (privHex, pubHex) = NostrKeyCrypto.generateKeyPair()
        assertTrue(NostrKeyCrypto.isValidPrivateKey(privHex))
        assertTrue(NostrKeyCrypto.isValidPublicKey(pubHex))
        assertEquals(pubHex, NostrKeyCrypto.derivePublicKey(privHex))

        val privBytes = privHex.hexToByteArray()
        val pubBytes = pubHex.hexToByteArray()
        assertArrayEquals(pubBytes, Schnorr.publicKeyXOnly(privBytes))

        val msgHash = MessageDigest.getInstance("SHA-256").digest("kyrn-v1.1-secp256k1-test".toByteArray())
        val nostrSigHex = NostrKeyCrypto.schnorrSign(msgHash, privHex)
        assertTrue(NostrKeyCrypto.schnorrVerify(msgHash, nostrSigHex, pubHex))
        assertTrue(Schnorr.verify(msgHash, nostrSigHex.hexToByteArray(), pubBytes))

        val kaspaSigBytes = Schnorr.sign(msgHash, privBytes)
        assertTrue(Schnorr.verify(msgHash, kaspaSigBytes, pubBytes))
        assertTrue(NostrKeyCrypto.schnorrVerify(msgHash, kaspaSigBytes.toHexString(), pubHex))

        assertFalse(NostrKeyCrypto.isValidPrivateKey("00".repeat(32)))
        assertFalse(NostrKeyCrypto.isValidPrivateKey("ff".repeat(32)))
        assertFalse(NostrKeyCrypto.isValidPrivateKey("-1" + "01".repeat(31)))
        assertFalse(NostrKeyCrypto.isValidPrivateKey("+a" + "01".repeat(31)))
        assertFalse(NostrKeyCrypto.isValidPublicKey("ff".repeat(32)))
        assertFalse(NostrKeyCrypto.isValidPublicKey("-1" + pubHex.substring(2)))
        val badMsg = msgHash.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        assertFalse(NostrKeyCrypto.schnorrVerify(badMsg, nostrSigHex, pubHex))
        assertFalse(Schnorr.verify(badMsg, kaspaSigBytes, pubBytes))
    }

    @Test
    fun `atomic KEK rotation preserves old KEK on transient failure and rotates cleanly on commit`() {
        var failGen1Wrap = false
        var failGen2Wrap = false
        val destroyedAliases = mutableListOf<String>()
        val trackingKek = object : VaultKekProvider {
            override fun wrapDek(alias: String, dek: ByteArray, aad: ByteArray): ByteArray {
                if (failGen1Wrap && alias == TinkFileSecretVault.ACCOUNT_KEK_ALIAS) {
                    throw java.security.GeneralSecurityException("gen1 wrap failed")
                }
                if (failGen2Wrap && alias == "${TinkFileSecretVault.ACCOUNT_KEK_ALIAS}_g2") {
                    throw java.security.GeneralSecurityException("gen2 wrap failed")
                }
                return kekProvider.wrapDek(alias, dek, aad)
            }

            override fun unwrapDek(alias: String, wrappedDek: ByteArray, aad: ByteArray): ByteArray =
                kekProvider.unwrapDek(alias, wrappedDek, aad)

            override fun destroyKey(alias: String): Boolean {
                destroyedAliases += alias
                return kekProvider.destroyKey(alias)
            }
        }

        val vault = TinkFileSecretVault.accountVault(context, trackingKek)
        val secret1 = ByteArray(32) { (0x31 + it).toByte() }
        val secret2 = ByteArray(32) { (0x51 + it).toByte() }
        assertTrue(vault.write(secret1))

        failGen1Wrap = true
        failGen2Wrap = true
        assertFalse(vault.write(secret2, overwriteUnreadable = true))
        assertFalse(TinkFileSecretVault.ACCOUNT_KEK_ALIAS in destroyedAliases)

        failGen1Wrap = false
        failGen2Wrap = false
        val stillThere = vault.read { it.size == 32 } as VaultReadResult.Present
        assertArrayEquals(secret1, stillThere.bytes)
        stillThere.bytes.fill(0)

        failGen1Wrap = true
        assertTrue(vault.write(secret2, overwriteUnreadable = true))
        assertTrue(TinkFileSecretVault.ACCOUNT_KEK_ALIAS in destroyedAliases)
        val rotated = vault.read { it.size == 32 } as VaultReadResult.Present
        assertArrayEquals(secret2, rotated.bytes)
        rotated.bytes.fill(0)
    }

    @Test
    fun `restoreBackup over unreadable account_vault rolls back raw bytes when wallet_vault write fails`() = runBlocking {
        val acctFile = File(vaultDir, TinkFileSecretVault.ACCOUNT_VAULT_NAME)
        acctFile.parentFile?.mkdirs()
        val unreadableBlob = byteArrayOf(0x4B, 0x59, 0x56, 0x31, 0x00, 0x05, 0x11, 0x22, 0x33, 0x44, 0x55)
        acctFile.writeBytes(unreadableBlob)

        val realWalletVault = TinkFileSecretVault.walletVault(context, kekProvider)
        FeedAccount.walletVaultProvider = {
            object : SecretVault by realWalletVault {
                override fun write(
                    secret: ByteArray,
                    overwriteUnreadable: Boolean,
                    destroySupersededKekOnCommit: Boolean
                ): Boolean = false
            }
        }
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.walletUnreadable)

        val (newPriv, _) = NostrKeyCrypto.generateKeyPair()
        val ok = FeedAccount.restoreBackup(
            context,
            PortableBackup.RestoreResult.Ok(
                accountPrivateKeyHex = newPriv,
                walletSeedHex = "99".repeat(32),
                createdAt = 1_700_000_000L
            ),
            confirmedOverUnreadable = true
        )
        assertFalse(ok)
        assertTrue(acctFile.exists())
        assertArrayEquals(unreadableBlob, acctFile.readBytes())
        assertNull(FeedAccount.privateKeyHex(context))
    }

    @Test
    fun `transient runtime wallet_vault read error does not permanently lock out wallet and walletAddress uses cache`() {
        var unwrapCalls = 0
        var failUnwrap = false
        val countingKek = object : VaultKekProvider {
            override fun wrapDek(alias: String, dek: ByteArray, aad: ByteArray): ByteArray =
                kekProvider.wrapDek(alias, dek, aad)
            override fun unwrapDek(alias: String, wrappedDek: ByteArray, aad: ByteArray): ByteArray {
                unwrapCalls++
                if (failUnwrap) throw java.security.GeneralSecurityException("transient StrongBox glitch")
                return kekProvider.unwrapDek(alias, wrappedDek, aad)
            }
            override fun destroyKey(alias: String): Boolean = kekProvider.destroyKey(alias)
        }
        FeedAccount.walletVaultProvider = { TinkFileSecretVault.walletVault(context, countingKek) }
        assertTrue(FeedAccount.createNew(context))

        val firstAddr = FeedAccount.walletAddress(context)
        assertNotNull(firstAddr)
        val unwrapsAfterWarm = unwrapCalls
        repeat(10) {
            assertEquals(firstAddr, FeedAccount.walletAddress(context))
        }
        assertEquals(unwrapsAfterWarm, unwrapCalls)

        var fakeNowMs = 100_000L
        FeedAccount.monotonicClockForTests = { fakeNowMs }
        failUnwrap = true
        assertNull(FeedAccount.walletSeedHex(context))
        assertTrue(FeedAccount.state.value.walletUnreadable)

        failUnwrap = false
        fakeNowMs += 35_000L
        assertEquals(firstAddr, FeedAccount.walletAddress(context))
        assertFalse(FeedAccount.state.value.walletUnreadable)
    }

    @Test
    fun `recovery succeeds over zero-byte and oversized corrupt vault files and rolls back cleanly`() = runBlocking {
        val acctFile = File(vaultDir, TinkFileSecretVault.ACCOUNT_VAULT_NAME)
        val walFile = File(vaultDir, TinkFileSecretVault.WALLET_VAULT_NAME)
        acctFile.parentFile?.mkdirs()

        acctFile.writeBytes(ByteArray(0))
        val realWalletVault = TinkFileSecretVault.walletVault(context, kekProvider)
        FeedAccount.walletVaultProvider = {
            object : SecretVault by realWalletVault {
                override fun write(
                    secret: ByteArray,
                    overwriteUnreadable: Boolean,
                    destroySupersededKekOnCommit: Boolean
                ): Boolean = false
            }
        }
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.walletUnreadable)

        val (priv1, pub1) = NostrKeyCrypto.generateKeyPair()
        assertFalse(
            FeedAccount.restoreBackup(
                context,
                PortableBackup.RestoreResult.Ok(
                    accountPrivateKeyHex = priv1,
                    walletSeedHex = "aa".repeat(32),
                    createdAt = 1_700_000_001L
                ),
                confirmedOverUnreadable = true
            )
        )
        assertTrue(acctFile.exists())
        assertEquals(0L, acctFile.length())
        assertNull(FeedAccount.privateKeyHex(context))

        FeedAccount.walletVaultProvider = { TinkFileSecretVault.walletVault(context, kekProvider) }
        assertTrue(
            FeedAccount.restoreBackup(
                context,
                PortableBackup.RestoreResult.Ok(
                    accountPrivateKeyHex = priv1,
                    walletSeedHex = "aa".repeat(32),
                    createdAt = 1_700_000_001L
                ),
                confirmedOverUnreadable = true
            )
        )
        assertEquals(pub1, FeedAccount.state.value.publicKeyHex)
        assertFalse(FeedAccount.state.value.walletUnreadable)

        FeedAccount.resetForTests()
        FeedAccount.accountVaultProvider = { TinkFileSecretVault.accountVault(context, kekProvider) }
        FeedAccount.walletVaultProvider = {
            object : SecretVault by realWalletVault {
                override fun write(
                    secret: ByteArray,
                    overwriteUnreadable: Boolean,
                    destroySupersededKekOnCommit: Boolean
                ): Boolean = false
            }
        }
        acctFile.writeBytes(ByteArray(8192) { 0x5A })
        walFile.writeBytes(ByteArray(8192) { 0x5B })
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.walletUnreadable)

        val (priv2, _) = NostrKeyCrypto.generateKeyPair()
        assertFalse(
            FeedAccount.restoreBackup(
                context,
                PortableBackup.RestoreResult.Ok(
                    accountPrivateKeyHex = priv2,
                    walletSeedHex = "bb".repeat(32),
                    createdAt = 1_700_000_002L
                ),
                confirmedOverUnreadable = true
            )
        )
        assertTrue(acctFile.exists())
        assertEquals(0L, acctFile.length())
        assertNull(FeedAccount.privateKeyHex(context))

        acctFile.writeBytes(ByteArray(8192) { 0x5A })
        walFile.writeBytes(ByteArray(8192) { 0x5B })
        FeedAccount.walletVaultProvider = { TinkFileSecretVault.walletVault(context, kekProvider) }
        assertTrue(FeedAccount.createNew(context, overwriteUnreadable = true))
        assertFalse(FeedAccount.state.value.walletUnreadable)
        assertNotNull(FeedAccount.walletAddress(context))
    }

    @Test
    fun `cross-vault rollback after KEK rotation preserves old KEK and destroys aborted rotated KEK`() = runBlocking {
        val destroyedAliases = mutableListOf<String>()
        var failGen1 = false
        val trackingKek = object : VaultKekProvider {
            override fun wrapDek(alias: String, dek: ByteArray, aad: ByteArray): ByteArray {
                if (failGen1 && alias == TinkFileSecretVault.ACCOUNT_KEK_ALIAS) {
                    throw java.security.GeneralSecurityException("gen1 wrap unavailable")
                }
                return kekProvider.wrapDek(alias, dek, aad)
            }

            override fun unwrapDek(alias: String, wrappedDek: ByteArray, aad: ByteArray): ByteArray {
                if (failGen1 && alias == TinkFileSecretVault.ACCOUNT_KEK_ALIAS) {
                    throw java.security.GeneralSecurityException("gen1 unwrap unavailable")
                }
                return kekProvider.unwrapDek(alias, wrappedDek, aad)
            }

            override fun destroyKey(alias: String): Boolean {
                destroyedAliases += alias
                return kekProvider.destroyKey(alias)
            }
        }

        val acctVault = TinkFileSecretVault.accountVault(context, trackingKek)
        val originalSecret = ByteArray(32) { (0x11 + it).toByte() }
        assertTrue(acctVault.write(originalSecret))
        val originalRaw = File(vaultDir, TinkFileSecretVault.ACCOUNT_VAULT_NAME).readBytes()

        failGen1 = true
        val realWalletVault = TinkFileSecretVault.walletVault(context, kekProvider)
        FeedAccount.accountVaultProvider = { acctVault }
        FeedAccount.walletVaultProvider = {
            object : SecretVault by realWalletVault {
                override fun write(
                    secret: ByteArray,
                    overwriteUnreadable: Boolean,
                    destroySupersededKekOnCommit: Boolean
                ): Boolean = false
            }
        }
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.walletUnreadable)

        val (newPriv, _) = NostrKeyCrypto.generateKeyPair()
        val ok = FeedAccount.restoreBackup(
            context,
            PortableBackup.RestoreResult.Ok(
                accountPrivateKeyHex = newPriv,
                walletSeedHex = "cc".repeat(32),
                createdAt = 1_700_000_003L
            ),
            confirmedOverUnreadable = true
        )
        assertFalse(ok)
        assertFalse(TinkFileSecretVault.ACCOUNT_KEK_ALIAS in destroyedAliases)
        assertTrue("${TinkFileSecretVault.ACCOUNT_KEK_ALIAS}_g2" in destroyedAliases)
        assertArrayEquals(originalRaw, File(vaultDir, TinkFileSecretVault.ACCOUNT_VAULT_NAME).readBytes())

        failGen1 = false
        val recovered = acctVault.read { it.size == 32 } as VaultReadResult.Present
        assertArrayEquals(originalSecret, recovered.bytes)
        recovered.bytes.fill(0)
    }

    @Test
    fun `storeLocked rolls back freshly written wallet_vault and in-memory prefs when prefs commit fails`() = runBlocking {
        val acctFile = File(vaultDir, TinkFileSecretVault.ACCOUNT_VAULT_NAME)
        val walFile = File(vaultDir, TinkFileSecretVault.WALLET_VAULT_NAME)
        assertFalse(acctFile.exists())
        assertFalse(walFile.exists())

        val realPrefs = context.getSharedPreferences("feed_account", Context.MODE_PRIVATE)
        realPrefs.edit().clear()
            .putBoolean("created_here", true)
            .putBoolean("backup_opened", false)
            .putBoolean("wallet_backed_up", false)
            .putString("own_profile_json", """{"name":"alice"}""")
            .commit()

        FeedAccount.accountVaultProvider = { TinkFileSecretVault.accountVault(context, kekProvider) }
        FeedAccount.walletVaultProvider = { TinkFileSecretVault.walletVault(context, kekProvider) }

        var failedCommitCalls = 0
        var vaultsExistedAtCommit = false
        val failingPrefsContext = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences {
                val delegate = super.getSharedPreferences(name, mode)
                if (name != "feed_account") return delegate
                return object : android.content.SharedPreferences by delegate {
                    override fun edit(): android.content.SharedPreferences.Editor {
                        val ed = delegate.edit()
                        return object : android.content.SharedPreferences.Editor {
                            override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor = apply { ed.putString(key, value) }
                            override fun putStringSet(key: String?, values: MutableSet<String>?): android.content.SharedPreferences.Editor = apply { ed.putStringSet(key, values) }
                            override fun putInt(key: String?, value: Int): android.content.SharedPreferences.Editor = apply { ed.putInt(key, value) }
                            override fun putLong(key: String?, value: Long): android.content.SharedPreferences.Editor = apply { ed.putLong(key, value) }
                            override fun putFloat(key: String?, value: Float): android.content.SharedPreferences.Editor = apply { ed.putFloat(key, value) }
                            override fun putBoolean(key: String?, value: Boolean): android.content.SharedPreferences.Editor = apply { ed.putBoolean(key, value) }
                            override fun remove(key: String?): android.content.SharedPreferences.Editor = apply { ed.remove(key) }
                            override fun clear(): android.content.SharedPreferences.Editor = apply { ed.clear() }
                            override fun commit(): Boolean {
                                ed.commit()
                                if (failedCommitCalls == 0) {
                                    failedCommitCalls++
                                    vaultsExistedAtCommit = acctFile.exists() && walFile.exists()
                                    return false
                                }
                                return true
                            }
                            override fun apply() = ed.apply()
                        }
                    }
                }
            }
        }

        val (importedPriv, importedPub) = NostrKeyCrypto.generateKeyPair()
        assertFalse(
            FeedAccount.importKey(
                failingPrefsContext,
                FeedKeys.ParseResult.Ok(importedPriv, importedPub)
            )
        )
        assertEquals("Failing prefs commit must have been reached", 1, failedCommitCalls)
        assertTrue("Both vault files must exist at commit time to prove rollback ran", vaultsExistedAtCommit)
        assertFalse("account_vault must be rolled back on prefs commit failure", acctFile.exists())
        assertFalse("wallet_vault must be rolled back on prefs commit failure", walFile.exists())
        assertEquals(true, realPrefs.getBoolean("created_here", false))
        assertEquals(false, realPrefs.getBoolean("backup_opened", true))
        assertEquals(false, realPrefs.getBoolean("wallet_backed_up", true))
        assertEquals("""{"name":"alice"}""", realPrefs.getString("own_profile_json", null))
    }

    @Test
    fun `storeLocked preserves existing wallet_vault when prefs commit fails`() = runBlocking {
        val walFile = File(vaultDir, TinkFileSecretVault.WALLET_VAULT_NAME)
        val acctFile = File(vaultDir, TinkFileSecretVault.ACCOUNT_VAULT_NAME)
        val existingSeedHex = "77".repeat(32)
        val walVault = TinkFileSecretVault.walletVault(context, kekProvider)
        assertTrue(walVault.write(existingSeedHex.hexToByteArray()))

        FeedAccount.accountVaultProvider = { TinkFileSecretVault.accountVault(context, kekProvider) }
        FeedAccount.walletVaultProvider = { walVault }

        var failedCommitCalls = 0
        val failingPrefsContext = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences {
                val delegate = super.getSharedPreferences(name, mode)
                if (name != "feed_account") return delegate
                return object : android.content.SharedPreferences by delegate {
                    override fun edit(): android.content.SharedPreferences.Editor {
                        val ed = delegate.edit()
                        return object : android.content.SharedPreferences.Editor {
                            override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor = apply { ed.putString(key, value) }
                            override fun putStringSet(key: String?, values: MutableSet<String>?): android.content.SharedPreferences.Editor = apply { ed.putStringSet(key, values) }
                            override fun putInt(key: String?, value: Int): android.content.SharedPreferences.Editor = apply { ed.putInt(key, value) }
                            override fun putLong(key: String?, value: Long): android.content.SharedPreferences.Editor = apply { ed.putLong(key, value) }
                            override fun putFloat(key: String?, value: Float): android.content.SharedPreferences.Editor = apply { ed.putFloat(key, value) }
                            override fun putBoolean(key: String?, value: Boolean): android.content.SharedPreferences.Editor = apply { ed.putBoolean(key, value) }
                            override fun remove(key: String?): android.content.SharedPreferences.Editor = apply { ed.remove(key) }
                            override fun clear(): android.content.SharedPreferences.Editor = apply { ed.clear() }
                            override fun commit(): Boolean {
                                ed.commit()
                                if (failedCommitCalls == 0) {
                                    failedCommitCalls++
                                    return false
                                }
                                return true
                            }
                            override fun apply() = ed.apply()
                        }
                    }
                }
            }
        }

        assertFalse(FeedAccount.createNew(failingPrefsContext))
        assertEquals(1, failedCommitCalls)
        assertFalse("account_vault must roll back", acctFile.exists())
        assertTrue("existing wallet_vault must NOT be deleted on rollback", walFile.exists())
        val kept = walVault.read { it.size == 32 } as VaultReadResult.Present
        assertArrayEquals(existingSeedHex.hexToByteArray(), kept.bytes)
        kept.bytes.fill(0)
    }

    @Test
    fun `KeyStoreVault context instances share process-wide state and TinkFileSecretVault rejects unreadable overwrite`() {
        val kv1 = KeyStoreVault(context, "ctx_shared", kekProvider)
        val kv2 = KeyStoreVault(context, "ctx_shared", kekProvider)
        assertTrue(kv1.put("k", "v1"))
        assertEquals("v1", kv2.get("k"))
        assertTrue(kv2.wipe())
        assertNull(kv1.get("k"))

        val wallet = TinkFileSecretVault.walletVault(context, kekProvider)
        val corrupt = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08)
        wallet.vaultFile.parentFile?.mkdirs()
        wallet.vaultFile.writeBytes(corrupt)
        assertFalse(wallet.write(ByteArray(32) { 0x11 }, overwriteUnreadable = false))
        assertArrayEquals(corrupt, wallet.vaultFile.readBytes())
    }
}
