package app.kyrn.feed

import android.content.Context
import app.kyrn.identity.InMemoryTestKekProvider
import app.kyrn.identity.SecretVault
import app.kyrn.identity.TinkFileSecretVault
import app.kyrn.identity.VaultKekProvider
import app.kyrn.identity.VaultReadResult
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.hexToByteArray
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
import app.kyrn.nostr.NostrIdentityBridge as KyrnNostrNostrIdentityBridge

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FeedAccountReadFailureTest {
    private lateinit var context: Context
    private lateinit var kekProvider: InMemoryTestKekProvider

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("feed_account", Context.MODE_PRIVATE).edit().clear().commit()
        val vaultDir = TinkFileSecretVault.defaultVaultDir(context)
        vaultDir.deleteRecursively()
        InMemoryTestKekProvider.clearAllForTests()
        kekProvider = InMemoryTestKekProvider(vaultDir.canonicalPath, testOnly = true)
        FeedNetwork.offlineForTests = true
        FeedAccount.accountVaultProvider = { TinkFileSecretVault.accountVault(it, kekProvider) }
        FeedAccount.walletVaultProvider = { TinkFileSecretVault.walletVault(it, kekProvider) }
        FeedAccount.resetForTests()
    }

    @After
    fun tearDown() {
        FeedAccount.resetForTests()
        context.getSharedPreferences("feed_account", Context.MODE_PRIVATE).edit().clear().commit()
        TinkFileSecretVault.defaultVaultDir(context).deleteRecursively()
        InMemoryTestKekProvider.clearAllForTests()
        FeedAccount.accountVaultProvider = null
        FeedAccount.walletVaultProvider = null
        FeedNetwork.offlineForTests = false
    }

    private fun vaultFile(name: String) =
        java.io.File(TinkFileSecretVault.defaultVaultDir(context), name)

    private fun vaultKeepCopies() =
        TinkFileSecretVault.defaultVaultDir(context).listFiles { f -> f.name.endsWith(".keep") }?.toList().orEmpty()

    private fun restoreResult(priv: String, seed: String = "01234567".repeat(8)) = PortableBackup.RestoreResult.Ok(
        accountPrivateKeyHex = priv,
        walletSeedHex = seed,
        createdAt = 1_700_000_000L
    )

    @Test
    fun `wallet vault unreadable leaves stored vault bytes untouched and marks wallet unreadable`() {
        val (acctPriv, acctPub) = NostrKeyCrypto.generateKeyPair()
        val storedSeed = "deadbeef".repeat(8)
        val acctVault = TinkFileSecretVault.accountVault(context, kekProvider)
        val walVault = TinkFileSecretVault.walletVault(context, kekProvider)
        assertTrue(acctVault.write(acctPriv.hexToByteArray()))
        assertTrue(walVault.write(storedSeed.hexToByteArray()))
        val rawBefore = walVault.vaultFile.readBytes()

        var walletWrites = 0
        FeedAccount.walletVaultProvider = {
            object : SecretVault by walVault {
                override fun read(validator: (ByteArray) -> Boolean): VaultReadResult = VaultReadResult.Unreadable
                override fun write(
                    secret: ByteArray,
                    overwriteUnreadable: Boolean,
                    destroySupersededKekOnCommit: Boolean
                ): Boolean {
                    walletWrites++
                    return walVault.write(secret, overwriteUnreadable, destroySupersededKekOnCommit)
                }
            }
        }

        FeedAccount.ensureInit(context)

        assertArrayEquals(rawBefore, walVault.vaultFile.readBytes())
        assertEquals(0, walletWrites)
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
    fun `account vault unreadable leaves stored account vault and wallet vault untouched`() {
        val (acctPriv, _) = NostrKeyCrypto.generateKeyPair()
        val storedSeed = "cafebabe".repeat(8)
        val acctVault = TinkFileSecretVault.accountVault(context, kekProvider)
        val walVault = TinkFileSecretVault.walletVault(context, kekProvider)
        assertTrue(acctVault.write(acctPriv.hexToByteArray()))
        assertTrue(walVault.write(storedSeed.hexToByteArray()))
        val rawAcctBefore = acctVault.vaultFile.readBytes()
        val rawWalBefore = walVault.vaultFile.readBytes()

        var acctWrites = 0
        var walWrites = 0
        FeedAccount.accountVaultProvider = {
            object : SecretVault by acctVault {
                override fun read(validator: (ByteArray) -> Boolean): VaultReadResult = VaultReadResult.Unreadable
                override fun write(
                    secret: ByteArray,
                    overwriteUnreadable: Boolean,
                    destroySupersededKekOnCommit: Boolean
                ): Boolean {
                    acctWrites++
                    return acctVault.write(secret, overwriteUnreadable, destroySupersededKekOnCommit)
                }
            }
        }
        FeedAccount.walletVaultProvider = {
            object : SecretVault by walVault {
                override fun write(
                    secret: ByteArray,
                    overwriteUnreadable: Boolean,
                    destroySupersededKekOnCommit: Boolean
                ): Boolean {
                    walWrites++
                    return walVault.write(secret, overwriteUnreadable, destroySupersededKekOnCommit)
                }
            }
        }

        FeedAccount.ensureInit(context)

        assertArrayEquals(rawAcctBefore, acctVault.vaultFile.readBytes())
        assertArrayEquals(rawWalBefore, walVault.vaultFile.readBytes())
        assertEquals(0, acctWrites)
        assertEquals(0, walWrites)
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
        assertFalse(vaultFile(TinkFileSecretVault.ACCOUNT_VAULT_NAME).exists())
        assertFalse(vaultFile(TinkFileSecretVault.WALLET_VAULT_NAME).exists())

        assertTrue(FeedAccount.createNew(context))
        assertTrue(FeedAccount.state.value.hasAccount)
        assertFalse(FeedAccount.state.value.walletUnreadable)
        assertNotNull(FeedAccount.privateKeyHex(context))
        assertNotNull(FeedAccount.walletSeedHex(context))
        assertTrue(vaultFile(TinkFileSecretVault.ACCOUNT_VAULT_NAME).exists())
        assertTrue(vaultFile(TinkFileSecretVault.WALLET_VAULT_NAME).exists())
    }

    @Test
    fun `restoreBackup succeeds when stored wallet vault is unreadable and ends with restored key and seed`() = runBlocking {
        val (oldPriv, _) = NostrKeyCrypto.generateKeyPair()
        val acctVault = TinkFileSecretVault.accountVault(context, kekProvider)
        assertTrue(acctVault.write(oldPriv.hexToByteArray()))
        val walFile = vaultFile(TinkFileSecretVault.WALLET_VAULT_NAME)
        walFile.parentFile?.mkdirs()
        walFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08))

        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.walletUnreadable)

        val (newPriv, newPub) = NostrKeyCrypto.generateKeyPair()
        val newSeed = "01234567".repeat(8)

        val ok = FeedAccount.restoreBackup(
            context,
            restoreResult(newPriv, newSeed),
            confirmedOverUnreadable = true
        )

        assertTrue(ok)
        assertEquals(newPriv, FeedAccount.privateKeyHex(context))
        assertEquals(newPub, FeedAccount.state.value.publicKeyHex)
        assertEquals(newSeed, FeedAccount.walletSeedHex(context))
        assertFalse(FeedAccount.state.value.walletUnreadable)
        assertFalse(FeedAccount.walletUnreadableNotice.value)
    }

    @Test
    fun `createNew refuses to overwrite unreadable account vault unless confirmed and aborts if vault transiently recovers`() {
        val (acctPriv, acctPub) = NostrKeyCrypto.generateKeyPair()
        val storedSeed = "deadbeef".repeat(8)
        val acctVault = TinkFileSecretVault.accountVault(context, kekProvider)
        val walVault = TinkFileSecretVault.walletVault(context, kekProvider)
        assertTrue(acctVault.write(acctPriv.hexToByteArray()))
        assertTrue(walVault.write(storedSeed.hexToByteArray()))

        var failReads = true
        FeedAccount.accountVaultProvider = {
            object : SecretVault by acctVault {
                override fun read(validator: (ByteArray) -> Boolean): VaultReadResult =
                    if (failReads) VaultReadResult.Unreadable else acctVault.read(validator)
            }
        }
        FeedAccount.walletVaultProvider = {
            object : SecretVault by walVault {
                override fun read(validator: (ByteArray) -> Boolean): VaultReadResult =
                    if (failReads) VaultReadResult.Unreadable else walVault.read(validator)
            }
        }

        FeedAccount.ensureInit(context)
        assertFalse(FeedAccount.state.value.hasAccount)
        assertTrue(FeedAccount.state.value.walletUnreadable)

        assertFalse(FeedAccount.createNew(context))

        failReads = false
        assertFalse(FeedAccount.createNew(context, overwriteUnreadable = true))
        assertEquals(acctPriv, FeedAccount.privateKeyHex(context))
        assertEquals(storedSeed, FeedAccount.walletSeedHex(context))
        assertEquals(acctPub, FeedAccount.state.value.publicKeyHex)
        assertFalse(FeedAccount.state.value.walletUnreadable)

        FeedAccount.accountVaultProvider = { TinkFileSecretVault.accountVault(it, kekProvider) }
        FeedAccount.walletVaultProvider = { TinkFileSecretVault.walletVault(it, kekProvider) }
        vaultFile(TinkFileSecretVault.ACCOUNT_VAULT_NAME).writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        vaultFile(TinkFileSecretVault.WALLET_VAULT_NAME).writeBytes(byteArrayOf(9, 8, 7, 6, 5, 4, 3, 2))
        FeedAccount.resetForTests()
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.walletUnreadable)

        assertTrue(FeedAccount.createNew(context, overwriteUnreadable = true))
        assertTrue(FeedAccount.state.value.hasAccount)
        assertFalse(FeedAccount.state.value.walletUnreadable)
        assertNotNull(FeedAccount.walletSeedHex(context))
        assertFalse(FeedAccount.walletSeedHex(context).equals(storedSeed, ignoreCase = true))
        assertFalse(FeedAccount.state.value.walletBackedUp)
    }

    @Test
    fun `confirmed createNew keeps a wallet vault that becomes readable after the pre-read`() {
        val storedSeed = "deadbeef".repeat(8)
        val walVault = TinkFileSecretVault.walletVault(context, kekProvider)
        assertTrue(walVault.write(storedSeed.hexToByteArray()))
        val acctFile = vaultFile(TinkFileSecretVault.ACCOUNT_VAULT_NAME)
        acctFile.parentFile?.mkdirs()
        acctFile.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))

        var failWalReads = true
        FeedAccount.walletVaultProvider = {
            object : SecretVault by walVault {
                override fun read(validator: (ByteArray) -> Boolean): VaultReadResult =
                    if (failWalReads) VaultReadResult.Unreadable else walVault.read(validator)
            }
        }
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.walletUnreadable)

        var walReadAttempts = 0
        failWalReads = false
        FeedAccount.walletVaultProvider = {
            object : SecretVault by walVault {
                override fun read(validator: (ByteArray) -> Boolean): VaultReadResult {
                    walReadAttempts++
                    return if (walReadAttempts <= 2) VaultReadResult.Unreadable else walVault.read(validator)
                }
            }
        }

        assertTrue(FeedAccount.createNew(context, overwriteUnreadable = true))
        assertTrue(FeedAccount.state.value.hasAccount)
        assertFalse(FeedAccount.state.value.walletUnreadable)
        assertEquals(storedSeed, FeedAccount.walletSeedHex(context))
    }

    @Test
    fun `confirmed restore puts the unreadable vault file back when the vault write fails`() = runBlocking {
        val file = vaultFile(TinkFileSecretVault.ACCOUNT_VAULT_NAME)
        file.parentFile?.mkdirs()
        val oldContent = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08)
        file.writeBytes(oldContent)

        val failingKek = object : VaultKekProvider {
            override fun wrapDek(alias: String, dek: ByteArray, aad: ByteArray): ByteArray =
                throw java.security.GeneralSecurityException("simulated keystore offline")
            override fun unwrapDek(alias: String, wrappedDek: ByteArray, aad: ByteArray): ByteArray =
                throw java.security.GeneralSecurityException("simulated keystore offline")
            override fun destroyKey(alias: String): Boolean = true
        }
        FeedAccount.accountVaultProvider = { TinkFileSecretVault.accountVault(it, failingKek) }
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.walletUnreadable)

        val (newPriv, _) = NostrKeyCrypto.generateKeyPair()
        assertFalse(FeedAccount.restoreBackup(context, restoreResult(newPriv), confirmedOverUnreadable = true))

        assertTrue(file.exists())
        assertTrue(oldContent.contentEquals(file.readBytes()))
        assertTrue(vaultKeepCopies().isEmpty())
    }

    @Test
    fun `confirmed restore drops the aside copy only after new vault keys are committed`() = runBlocking {
        val file = vaultFile(TinkFileSecretVault.ACCOUNT_VAULT_NAME)
        file.parentFile?.mkdirs()
        file.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08))

        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.walletUnreadable)
        val (newPriv, newPub) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.restoreBackup(context, restoreResult(newPriv), confirmedOverUnreadable = true))
        assertEquals(newPub, FeedAccount.state.value.publicKeyHex)
        assertEquals(newPriv, FeedAccount.privateKeyHex(context))
        assertTrue(file.exists())
        assertTrue(vaultKeepCopies().isEmpty())
    }

    @Test
    fun `confirmed restore aborts and reloads when an unreadable vault transiently recovers`() = runBlocking {
        val (origPriv, origPub) = NostrKeyCrypto.generateKeyPair()
        val origSeed = "abcdef01".repeat(8)
        assertTrue(
            FeedAccount.restoreBackup(
                context,
                PortableBackup.RestoreResult.Ok(origPriv, origSeed, 1_700_000_000L)
            )
        )

        var failReads = true
        val realVault = TinkFileSecretVault.accountVault(context, kekProvider)
        val flakyVault = object : SecretVault by realVault {
            override fun read(validator: (ByteArray) -> Boolean): VaultReadResult =
                if (failReads) VaultReadResult.Unreadable else realVault.read(validator)
        }
        FeedAccount.resetForTests()
        FeedAccount.accountVaultProvider = { flakyVault }
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.walletUnreadable)

        failReads = false
        val (otherPriv, _) = NostrKeyCrypto.generateKeyPair()
        assertFalse(FeedAccount.restoreBackup(context, restoreResult(otherPriv), confirmedOverUnreadable = true))
        assertEquals(origPub, FeedAccount.state.value.publicKeyHex)
        assertEquals(origPriv, FeedAccount.privateKeyHex(context))
        assertEquals(origSeed, FeedAccount.walletSeedHex(context))
        assertFalse(FeedAccount.state.value.walletUnreadable)
    }

    @Test
    fun `dismissed wallet notice stays dismissed and background polls respect reopen throttle`() {
        var fakeNowMs = 50_000L
        FeedAccount.monotonicClockForTests = { fakeNowMs }
        var readCalls = 0
        val realAcctVault = TinkFileSecretVault.accountVault(context, kekProvider)
        FeedAccount.accountVaultProvider = {
            object : SecretVault by realAcctVault {
                override fun read(validator: (ByteArray) -> Boolean): VaultReadResult {
                    readCalls++
                    return VaultReadResult.Unreadable
                }
            }
        }
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.walletUnreadableNotice.value)
        val readsAfterFirstInit = readCalls

        FeedAccount.dismissWalletUnreadableNotice()
        assertFalse(FeedAccount.walletUnreadableNotice.value)

        repeat(5) {
            FeedAccount.ensureInit(context)
            assertNull(FeedAccount.walletSeedHex(context))
        }
        assertFalse(FeedAccount.walletUnreadableNotice.value)
        assertEquals(readsAfterFirstInit, readCalls)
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
        val (acctPriv, acctPub) = NostrKeyCrypto.generateKeyPair()
        val storedSeed = "deadbeef".repeat(8)
        assertTrue(TinkFileSecretVault.accountVault(context, kekProvider).write(acctPriv.hexToByteArray()))
        assertTrue(TinkFileSecretVault.walletVault(context, kekProvider).write(storedSeed.hexToByteArray()))
        FeedAccount.ensureInit(context)
        assertEquals(acctPub, FeedAccount.state.value.publicKeyHex)
        assertFalse(FeedAccount.state.value.walletUnreadable)

        assertFalse(FeedAccount.createNew(context, overwriteUnreadable = true))
        val (otherPriv, _) = NostrKeyCrypto.generateKeyPair()
        assertFalse(
            FeedAccount.restoreBackup(context, restoreResult(otherPriv), confirmedOverUnreadable = true)
        )

        assertEquals(acctPriv, FeedAccount.privateKeyHex(context))
        assertEquals(storedSeed, FeedAccount.walletSeedHex(context))
        assertEquals(acctPub, FeedAccount.state.value.publicKeyHex)
    }

    @Test
    fun `createNew without confirmation blocks when only wallet vault is unreadable`() {
        val walFile = vaultFile(TinkFileSecretVault.WALLET_VAULT_NAME)
        walFile.parentFile?.mkdirs()
        val rawWal = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08)
        walFile.writeBytes(rawWal)

        FeedAccount.ensureInit(context)
        assertFalse(FeedAccount.createNew(context, overwriteUnreadable = false))
        assertArrayEquals(rawWal, walFile.readBytes())
    }

    @Test
    fun `unreadable vault does not latch initialized and NostrIdentityBridge fails closed`() = runBlocking {
        val (acctPriv, acctPub) = NostrKeyCrypto.generateKeyPair()
        val storedSeed = "abcd1234".repeat(8)
        val realAcctVault = TinkFileSecretVault.accountVault(context, kekProvider)
        val realWalVault = TinkFileSecretVault.walletVault(context, kekProvider)
        assertTrue(realAcctVault.write(acctPriv.hexToByteArray()))
        assertTrue(realWalVault.write(storedSeed.hexToByteArray()))

        var failReads = true
        FeedAccount.accountVaultProvider = {
            object : SecretVault by realAcctVault {
                override fun read(validator: (ByteArray) -> Boolean): VaultReadResult =
                    if (failReads) VaultReadResult.Unreadable else realAcctVault.read(validator)
            }
        }
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.loaded)
        assertTrue(FeedAccount.state.value.walletUnreadable)
        assertFalse(FeedAccount.state.value.hasAccount)
        assertNull(KyrnNostrNostrIdentityBridge.getCurrentNostrIdentity(context))

        failReads = false
        FeedAccount.accountVaultProvider = { realAcctVault }
        FeedAccount.ensureInit(context)
        assertEquals(acctPub, FeedAccount.state.value.publicKeyHex)
        assertFalse(FeedAccount.state.value.walletUnreadable)

        FeedAccount.accountVaultProvider = {
            object : SecretVault by realAcctVault {
                override fun read(validator: (ByteArray) -> Boolean): VaultReadResult = VaultReadResult.Unreadable
            }
        }
        assertNull(KyrnNostrNostrIdentityBridge.getCurrentNostrIdentity(context))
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
                        NostrKeyCrypto.generateKeyPair().first,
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
    fun `vault write failure aborts restoreBackup with cross-vault rollback and marks missing seed unreadable`() = runBlocking {
        val (priv1, pub1) = NostrKeyCrypto.generateKeyPair()
        val seed1 = "11".repeat(32)
        assertTrue(
            FeedAccount.restoreBackup(
                context,
                PortableBackup.RestoreResult.Ok(priv1, seed1, 1_700_000_000L)
            )
        )

        val (priv2, _) = NostrKeyCrypto.generateKeyPair()
        val seed2 = "22".repeat(32)
        val realWalletVault = TinkFileSecretVault.walletVault(context, kekProvider)
        var failWalletWriteOnce = true
        FeedAccount.walletVaultProvider = {
            object : SecretVault by realWalletVault {
                override fun write(
                    secret: ByteArray,
                    overwriteUnreadable: Boolean,
                    destroySupersededKekOnCommit: Boolean
                ): Boolean {
                    if (failWalletWriteOnce) {
                        failWalletWriteOnce = false
                        return false
                    }
                    return realWalletVault.write(
                        secret,
                        overwriteUnreadable,
                        destroySupersededKekOnCommit
                    )
                }
            }
        }
        val rolledBackOk = FeedAccount.restoreBackup(
            context,
            PortableBackup.RestoreResult.Ok(priv2, seed2, 1_700_000_200L)
        )
        assertFalse(rolledBackOk)
        assertEquals(priv1, FeedAccount.privateKeyHex(context))
        assertEquals(pub1, FeedAccount.state.value.publicKeyHex)
        assertEquals(seed1, FeedAccount.walletSeedHex(context))

        FeedAccount.walletVaultProvider = null
        TinkFileSecretVault.defaultVaultDir(context).deleteRecursively()
        FeedAccount.resetForTests()
        val (p, _) = NostrKeyCrypto.generateKeyPair()
        assertTrue(TinkFileSecretVault.accountVault(context, kekProvider).write(p.hexToByteArray()))
        val alwaysFailWalletVault = TinkFileSecretVault.walletVault(
            context,
            object : VaultKekProvider {
                override fun wrapDek(alias: String, dek: ByteArray, aad: ByteArray): ByteArray =
                    throw java.security.GeneralSecurityException("simulated wallet KEK failure")
                override fun unwrapDek(alias: String, wrappedDek: ByteArray, aad: ByteArray): ByteArray =
                    throw java.security.GeneralSecurityException("simulated wallet KEK failure")
                override fun destroyKey(alias: String): Boolean = true
            }
        )
        FeedAccount.walletVaultProvider = { alwaysFailWalletVault }
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.walletUnreadable)
        assertNull(FeedAccount.walletSeedHex(context))
    }

    @Test
    fun `restoreBackup without confirmation refuses to overwrite unreadable wallet_vault`() = runBlocking {
        val walFile = vaultFile(TinkFileSecretVault.WALLET_VAULT_NAME)
        walFile.parentFile?.mkdirs()
        val rawWal = byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x80.toByte())
        walFile.writeBytes(rawWal)

        val (otherPriv, _) = NostrKeyCrypto.generateKeyPair()
        assertFalse(
            FeedAccount.restoreBackup(
                context,
                restoreResult(otherPriv),
                confirmedOverUnreadable = false
            )
        )
        assertArrayEquals(rawWal, walFile.readBytes())
        assertTrue(FeedAccount.state.value.walletUnreadable)
    }

    @Test
    fun `useAccountPrivateKeyBytes blocks during external panic wipe and latches runtime unreadable`() = runBlocking {
        val (acctPriv, _) = NostrKeyCrypto.generateKeyPair()
        val realAcctVault = TinkFileSecretVault.accountVault(context, kekProvider)
        val realWalVault = TinkFileSecretVault.walletVault(context, kekProvider)
        assertTrue(realAcctVault.write(acctPriv.hexToByteArray()))
        assertTrue(realWalVault.write("aa".repeat(32).hexToByteArray()))

        var failReads = false
        FeedAccount.accountVaultProvider = {
            object : SecretVault by realAcctVault {
                override fun read(validator: (ByteArray) -> Boolean): VaultReadResult =
                    if (failReads) VaultReadResult.Unreadable else realAcctVault.read(validator)
            }
        }
        FeedAccount.ensureInit(context)
        assertTrue(FeedAccount.state.value.hasAccount)
        assertEquals(acctPriv, FeedAccount.privateKeyHex(context))

        FeedAccount.beginExternalPanicWipe()
        try {
            assertNull(FeedAccount.useAccountPrivateKeyBytes(context) { it.size })
        } finally {
            FeedAccount.endExternalPanicWipe()
        }
        assertEquals(acctPriv, FeedAccount.privateKeyHex(context))

        failReads = true
        assertNull(FeedAccount.useAccountPrivateKeyBytes(context) { it.size })
        assertTrue(FeedAccount.state.value.walletUnreadable)
        assertFalse(FeedAccount.state.value.hasAccount)
        assertTrue(FeedAccount.walletUnreadableNotice.value)
    }

    @Test
    fun `failed vault deletion in wipe reloads disk state instead of latching false-clean state`() = runBlocking {
        val (acctPriv, acctPub) = NostrKeyCrypto.generateKeyPair()
        val realAcctVault = TinkFileSecretVault.accountVault(context, kekProvider)
        val realWalVault = TinkFileSecretVault.walletVault(context, kekProvider)
        assertTrue(realAcctVault.write(acctPriv.hexToByteArray()))
        assertTrue(realWalVault.write("bb".repeat(32).hexToByteArray()))

        FeedAccount.accountVaultProvider = {
            object : SecretVault by realAcctVault {
                override fun delete(): Boolean = false
            }
        }
        FeedAccount.ensureInit(context)
        assertEquals(acctPub, FeedAccount.state.value.publicKeyHex)

        assertFalse(FeedAccount.wipe(context, includeMeshAndLocalStores = false))
        assertEquals(acctPub, FeedAccount.state.value.publicKeyHex)
        assertTrue(FeedAccount.state.value.hasAccount)
    }
}
