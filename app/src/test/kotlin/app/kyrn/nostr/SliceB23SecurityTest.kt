package app.kyrn.nostr

import android.os.Looper
import app.kyrn.services.ChatStateHub
import app.kyrn.services.ChatStore
import app.kyrn.services.InMemoryChatStoreCipher
import app.kyrn.services.SeenMessageLedger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@OptIn(ExperimentalCoroutinesApi::class)
class SliceB23SecurityTest {
    private lateinit var scope: CoroutineScope
    private lateinit var repo: ChatStore
    private lateinit var dbName: String

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        ChatStateHub.clear()
        val app = RuntimeEnvironment.getApplication()
        dbName = "b23-${UUID.randomUUID().toString().take(12)}.db"
        repo = ChatStore(
            context = app,
            dispatcher = Dispatchers.Unconfined,
            databaseName = dbName,
            cipher = InMemoryChatStoreCipher()
        )
        ChatStateHub.setChatStoreForTest(repo)
        AccountAliasRegistry.clear(app)
        PqPins.wipe(app)
    }

    @After
    fun tearDown() {
        val app = RuntimeEnvironment.getApplication()
        PqPins.wipe(app)
        AccountAliasRegistry.clear(app)
        ChatStateHub.clear()
        ChatStateHub.setChatStoreForTest(null)
        repo.closeForTest()
        app.deleteDatabase(dbName)
        scope.cancel()
        Dispatchers.resetMain()
    }

    private fun buildHandler(nowSec: () -> Long = { System.currentTimeMillis() / 1000L }): OnlineDmHandler {
        val app = RuntimeEnvironment.getApplication()
        ChatStateHub.setNickname("alice")
        val seenStore = mock<SeenMessageLedger>()
        whenever(seenStore.hasBeenReadLocally(any())).thenReturn(false)
        whenever(seenStore.hasDelivered(any())).thenReturn(true)
        return OnlineDmHandler(
            application = app,
            scope = scope,
            seenStoreProvider = { seenStore },
            nowSecProvider = nowSec
        )
    }

    private fun drainMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun onlineDmHandler_rejectsSenderSpoofingAndFutureSkew() {
        val now = System.currentTimeMillis() / 1000L
        val handler = buildHandler { now }
        val alice = NostrIdentity.generate()
        val bob = NostrIdentity.generate()
        val mallory = NostrIdentity.generate()

        val spoofedRumor = Nip17TestWraps.rumor(
            senderPublicKeyHex = bob.publicKeyHex,
            recipientPublicKeyHex = alice.publicKeyHex,
            content = "spoofed message",
            createdAt = (now - 10).toInt()
        )
        val spoofedWrap = Nip17TestWraps.wrapRumor(
            rumor = spoofedRumor,
            sealSigner = mallory,
            recipientPublicKeyHex = alice.publicKeyHex
        )
        handler.onGiftWrap(spoofedWrap, alice)
        drainMain()
        assertTrue("Spoofed sender rumor must be rejected", ChatStateHub.privateMessages.value.isEmpty())

        val futureRumor = Nip17TestWraps.rumor(
            senderPublicKeyHex = bob.publicKeyHex,
            recipientPublicKeyHex = alice.publicKeyHex,
            content = "from the future",
            createdAt = (now + 3_600).toInt()
        )
        val futureWrap = Nip17TestWraps.wrapRumor(
            rumor = futureRumor,
            sealSigner = bob,
            recipientPublicKeyHex = alice.publicKeyHex
        )
        handler.onGiftWrap(futureWrap, alice)
        drainMain()
        assertTrue("Future-dated rumor must be rejected", ChatStateHub.privateMessages.value.isEmpty())

        val genuineRumor = Nip17TestWraps.rumor(
            senderPublicKeyHex = bob.publicKeyHex,
            recipientPublicKeyHex = alice.publicKeyHex,
            content = "authentic hello",
            createdAt = (now - 30).toInt()
        )
        val genuineWrap = Nip17TestWraps.wrapRumor(
            rumor = genuineRumor,
            sealSigner = bob,
            recipientPublicKeyHex = alice.publicKeyHex
        )
        val forgedOuter = genuineWrap.copy(sig = "00".repeat(64))
        handler.onGiftWrap(forgedOuter, alice)
        drainMain()
        assertTrue("Forged outer signature must be rejected", ChatStateHub.privateMessages.value.isEmpty())

        handler.onGiftWrap(genuineWrap, alice)
        drainMain()
        val msgs = ChatStateHub.privateMessages.value.values.flatten()
        assertEquals(1, msgs.size)
        assertEquals("authentic hello", msgs.single().content)
        assertEquals((now - 30) * 1000L, msgs.single().timestamp.time)

        val rewrapped = Nip17TestWraps.wrapRumor(
            rumor = genuineRumor,
            sealSigner = bob,
            recipientPublicKeyHex = alice.publicKeyHex
        )
        handler.onGiftWrap(rewrapped, alice)
        drainMain()
        assertEquals(1, ChatStateHub.privateMessages.value.values.flatten().size)
    }

    @Test
    fun pqPinsDb_corruption_failsClosedWithZeroClassicalDowngrade() {
        val app = RuntimeEnvironment.getApplication()
        val own = NostrIdentity.generate()
        val contact = NostrIdentity.generate()
        val prevAccountSource = PqPins.accountSource
        PqPins.accountSource = { own.publicKeyHex }
        try {
            val contactSk = PqKeys.privateKeyFromSeed64(ByteArray(64) { (it * 3 + 5).toByte() })
            val signedPrekey = contact.eventSigner().use { signer ->
                PqPrekey.build(signer, contactSk.publicKey, createdAt = 1_750_000_000)
            }
            val parsed = PqPrekey.verify(signedPrekey, contact.publicKeyHex, nowSec = 1_750_000_010L)
            assertTrue(parsed is PqPrekey.Result.Accepted)

            val decision = PqPins.apply(app, own.publicKeyHex, contact.publicKeyHex, parsed as PqPrekey.Result.Accepted)
            assertTrue(decision is PqPinLogic.Decision.First)
            assertTrue(PqPins.lookup(app, own.publicKeyHex, contact.publicKeyHex) is PqPins.PinLookup.Pinned)

            PqPins.closeForTests()
            val dbFile: File = app.getDatabasePath(PqPins.DB_NAME)
            assertTrue("pq_pins.db must exist", dbFile.exists())
            dbFile.writeBytes("CORRUPT_SQLITE_HEADER_00000000000000000000".toByteArray())

            assertEquals(PqPins.PinLookup.Error, PqPins.lookup(app, own.publicKeyHex, contact.publicKeyHex))
            var refused = false
            try {
                DmWrapKeys.forSender(app, own.publicKeyHex).keyFor(contact.publicKeyHex)
            } catch (_: PqKeyUnusableException) {
                refused = true
            }
            assertTrue("Corrupt pq_pins.db must throw PqKeyUnusableException (never downgrade to classical)", refused)
        } finally {
            PqPins.accountSource = prevAccountSource
        }
    }

    @Test
    fun accountAliasRegistry_rejectsCollisionsAndWipesCleanly() {
        val app = RuntimeEnvironment.getApplication()
        AccountAliasRegistry.initialize(app)
        val pubA = "0123456789abcdef" + "11".repeat(24)
        val pubB = "0123456789abcdef" + "22".repeat(24)
        val alias = "nostr_0123456789abcdef"

        AccountAliasRegistry.put("nostr_ffffffffffffffff", pubA)
        assertNull(AccountAliasRegistry.get("nostr_ffffffffffffffff"))

        AccountAliasRegistry.put(alias, pubA)
        assertEquals(pubA, AccountAliasRegistry.get(alias))
        AccountAliasRegistry.put(alias, pubB)
        assertEquals(pubA, AccountAliasRegistry.get(alias))

        assertTrue(AccountAliasRegistry.clear(app))
        assertFalse(AccountAliasRegistry.contains(alias))
    }
}
