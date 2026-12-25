package app.kyrn

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.kyrn.feed.FeedAccount
import app.kyrn.identity.IdentityVault
import app.kyrn.identity.KeyStoreVault
import app.kyrn.identity.SecretVault
import app.kyrn.identity.TinkFileSecretVault
import app.kyrn.identity.VaultKekProvider
import app.kyrn.nostr.DmRecipients
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.PqOwnPrekeys
import app.kyrn.nostr.PqPins
import app.kyrn.nostr.PqPrekey
import app.kyrn.services.ChatStateHub
import app.kyrn.services.VerifiedAccountBindings
import app.kyrn.util.KyrnConstants
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppCoordinatorPanicWipeTest {
    private lateinit var app: Application
    private lateinit var kekProvider: InMemoryKekProvider

    private class InMemoryKekProvider : VaultKekProvider {
        private val keys = HashMap<String, SecretKey>()
        override fun wrapDek(alias: String, dek: ByteArray, aad: ByteArray): ByteArray {
            val k = keys.getOrPut(alias) {
                KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, k)
            cipher.updateAAD(aad)
            val iv = cipher.iv
            val ct = cipher.doFinal(dek)
            return byteArrayOf(iv.size.toByte()) + iv + ct
        }
        override fun unwrapDek(alias: String, wrappedDek: ByteArray, aad: ByteArray): ByteArray {
            val k = keys[alias] ?: throw java.security.GeneralSecurityException("missing")
            val ivLen = wrappedDek[0].toInt() and 0xFF
            val iv = wrappedDek.copyOfRange(1, 1 + ivLen)
            val ct = wrappedDek.copyOfRange(1 + ivLen, wrappedDek.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            return cipher.doFinal(ct)
        }
        override fun destroyKey(alias: String): Boolean {
            keys.remove(alias)
            return true
        }
    }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        kekProvider = InMemoryKekProvider()
        TinkFileSecretVault.defaultVaultDir(app).deleteRecursively()
        FeedAccount.resetForTests()
        FeedAccount.accountVaultProvider = { TinkFileSecretVault.accountVault(it, kekProvider) }
        FeedAccount.walletVaultProvider = { TinkFileSecretVault.walletVault(it, kekProvider) }
        VerifiedAccountBindings.resetForTest(
            IdentityVault(KeyStoreVault(app, IdentityVault.VAULT_NAME, kekProvider))
        )
    }

    @After
    fun tearDown() {
        ChatStateHub.resumePrivateConversationsAfterPanic()
        FeedAccount.accountVaultProvider = null
        FeedAccount.walletVaultProvider = null
        FeedAccount.resetForTests()
        VerifiedAccountBindings.resetForTest(null)
        TinkFileSecretVault.defaultVaultDir(app).deleteRecursively()
    }

    @Test
    fun `performPanicWipe wipes PQ prekeys, PQ pins, bindings, DmRecipients, and ChatStateHub nickname`() = runBlocking {
        assertTrue(FeedAccount.createNew(app))
        val ownPub = FeedAccount.state.value.publicKeyHex!!
        val peerPub = NostrKeyCrypto.generateKeyPair().second
        val peerNoise = ByteArray(32) { (it + 7).toByte() }

        ChatStateHub.setNickname("alice_secret_nick")
        VerifiedAccountBindings.record(app, peerNoise, peerPub)
        PqOwnPrekeys.recordOwnKey(app, ownPub, "ab".repeat(32))
        PqPins.apply(
            context = app,
            ownPubkey = ownPub,
            contactPubkey = peerPub,
            found = PqPrekey.Result.Accepted(
                publicKey = ByteArray(1184) { 0x42 },
                createdAt = 1_700_000_000L,
                eventId = "cd".repeat(32)
            )
        )
        DmRecipients.recordAppContact(app, peerPub)

        assertEquals("alice_secret_nick", ChatStateHub.nickname.value)
        assertEquals(peerPub, VerifiedAccountBindings.accountForNoiseKey(app, peerNoise))
        assertTrue(PqPins.hasPin(app, ownPub, peerPub))
        assertTrue(PqOwnPrekeys.publishedKeys(app, ownPub).isNotEmpty())
        assertTrue(DmRecipients.isAppContact(app, peerPub))

        val coordinator = AppCoordinator(app)
        assertTrue(coordinator.performPanicWipe())

        assertFalse(FeedAccount.state.value.hasAccount)
        assertEquals("", ChatStateHub.nickname.value)
        assertNull(VerifiedAccountBindings.accountForNoiseKey(app, peerNoise))
        assertFalse(PqPins.hasPin(app, ownPub, peerPub))
        assertTrue(PqOwnPrekeys.publishedKeys(app, ownPub).isEmpty())
        assertFalse(DmRecipients.isAppContact(app, peerPub))
    }

    @Test
    fun `performPanicWipe returns false when account_vault deletion fails`() = runBlocking {
        assertTrue(FeedAccount.createNew(app))
        val realAcctVault = TinkFileSecretVault.accountVault(app, kekProvider)
        FeedAccount.accountVaultProvider = {
            object : SecretVault by realAcctVault {
                override fun delete(): Boolean = false
            }
        }

        val coordinator = AppCoordinator(app)
        assertFalse(coordinator.performPanicWipe())
        assertTrue(FeedAccount.state.value.hasAccount)
        val shadowApp = org.robolectric.Shadows.shadowOf(app)
        val forceFinishSent = shadowApp.broadcastIntents.any {
            it.action == KyrnConstants.Intents.ACTION_FORCE_FINISH
        }
        assertFalse("ACTION_FORCE_FINISH must not be broadcast on incomplete wipe", forceFinishSent)
    }
}
