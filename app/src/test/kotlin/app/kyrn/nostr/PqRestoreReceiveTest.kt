package app.kyrn.nostr

import android.content.Context
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.PortableBackup
import app.kyrn.identity.InMemoryTestKekProvider
import app.kyrn.identity.TinkFileSecretVault
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
class PqRestoreReceiveTest {
    private lateinit var context: Context
    private val gson = Gson()
    private fun clearVaults() {
        TinkFileSecretVault.defaultVaultDir(context).deleteRecursively()
        InMemoryTestKekProvider.clearAllForTests()
        FeedAccount.resetForTests()
    }

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        FeedNetwork.offlineForTests = true
        clearVaults()
        FeedAccount.useInMemoryVaultsForTests(context)
    }

    @After
    fun tearDown() = runBlocking {
        FeedAccount.wipe(context)
        clearVaults()
        FeedAccount.accountVaultProvider = null
        FeedAccount.walletVaultProvider = null
        FeedNetwork.offlineForTests = false
    }

    private suspend fun openWithAccountKey(wrap: NostrEvent, priv: String): NostrEvent? =
        PqUnwrapBatcher({ block -> PqAccountKey.useOwnPrivateKey(context) { sk -> block(sk) } != null })
            .withKey { sk ->
                NostrIdentity.fromPrivateKey(priv).eventSigner().use {
                    Nip17Cipher.decryptPrivateMessageRumor(wrap, it, sk)
                }
            }

    @Test
    fun restoredVaultsOpenOldPq1Wrap() = runBlocking {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(priv) as FeedKeys.ParseResult.Ok))
        val seed = requireNotNull(FeedAccount.walletSeedHex(context))
        val ek = requireNotNull(PqKeys.parsePublicKey(PqAccountKey.ownPublicKey(context)))

        val sender = NostrIdentity.generate()
        val rumor = Nip17TestWraps.rumor(sender.publicKeyHex, pub, "sent before restore")
        val sealContent = Nip17TestWraps.nip44Encrypt(gson.toJson(rumor), pub, sender.privateKeyHex.hexToByteArray())
        val sealJson = gson.toJson(Nip17TestWraps.sealWithContent(sender, sealContent))
        val (wrapPriv, _) = NostrKeyCrypto.generateKeyPair()
        val content = EphemeralEventSigner.fromKeyBytes(wrapPriv.hexToByteArray()).use { PqWrap.encrypt(sealJson, it, pub, ek) }
        val wrap = Nip17TestWraps.wrapWithContent(pub, wrapPriv, content)
        assertEquals("sent before restore", openWithAccountKey(wrap, priv)?.content)

        val backup = PortableBackup.encrypt(priv, seed, "correct-horse-battery", memoryPowOfTwo = 10, iterations = 1, parallelism = 1)
        assertTrue(FeedAccount.wipe(context))
        clearVaults()
        assertNull(PqAccountKey.ownPublicKey(context))
        assertNull(openWithAccountKey(wrap, priv))

        val restored = PortableBackup.decrypt(backup, "correct-horse-battery") as PortableBackup.RestoreResult.Ok
        assertTrue(FeedAccount.restoreBackup(context, restored))
        val opened = openWithAccountKey(wrap, priv)
        assertNotNull(opened)
        assertEquals("sent before restore", opened!!.content)
        assertEquals(sender.publicKeyHex, opened.pubkey)
    }
}
