package app.kyrn.nostr

import android.content.Context
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedNetwork
import app.kyrn.identity.InMemoryTestKekProvider
import app.kyrn.identity.TinkFileSecretVault
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AccountEventSignerTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("feed_account", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        TinkFileSecretVault.defaultVaultDir(context).deleteRecursively()
        InMemoryTestKekProvider.clearAllForTests()
        FeedNetwork.offlineForTests = true
        FeedAccount.useInMemoryVaultsForTests(context)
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

    private fun sampleEvent(pubkey: String) = NostrEvent(
        pubkey = pubkey,
        createdAt = 1_700_000_000,
        kind = 1,
        tags = emptyList(),
        content = "a"
    )

    @Test
    fun createNullNoAccount() {
        assertNull(AccountEventSigner.create(context))
    }

    @Test
    fun pubkeyMatchesAccount() {
        assertTrue(FeedAccount.createNew(context))
        val signer = AccountEventSigner.create(context)
        assertNotNull(signer)
        val expected = FeedAccount.useAccountPrivateKeyBytes(context) {
            NostrKeyCrypto.derivePublicKeyBytes(it).toHexString()
        }
        assertEquals(expected, signer!!.pubkeyHex)
    }

    @Test
    fun signsValidEvent() {
        assertTrue(FeedAccount.createNew(context))
        val signer = AccountEventSigner.create(context)!!
        val signed = signer.sign(sampleEvent(signer.pubkeyHex))
        assertTrue(signed.isValidSignature())
    }

    @Test
    fun conversationKeyMatches() {
        assertTrue(FeedAccount.createNew(context))
        val signer = AccountEventSigner.create(context)!!
        EphemeralEventSigner.generate().use { peer ->
            assertTrue(
                signer.nip44ConversationKey(peer.pubkeyHex)
                    .contentEquals(peer.nip44ConversationKey(signer.pubkeyHex))
            )
        }
    }

    @Test
    fun failsAfterKeyChange() {
        assertTrue(FeedAccount.createNew(context))
        val signer = AccountEventSigner.create(context)!!
        val pubkey = signer.pubkeyHex
        assertTrue(runBlocking { FeedAccount.wipe(context, includeMeshAndLocalStores = false) })
        try {
            signer.sign(sampleEvent(pubkey))
            fail("expected IllegalStateException after the account key was removed")
        } catch (expected: IllegalStateException) {
        }
    }

    @Test
    fun closeIsNoOp() {
        assertTrue(FeedAccount.createNew(context))
        val signer = AccountEventSigner.create(context)!!
        signer.close()
        val signed = signer.sign(sampleEvent(signer.pubkeyHex))
        assertTrue(signed.isValidSignature())
    }
}
