package app.kyrn.services

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import app.kyrn.model.ChatMessage
import app.kyrn.model.DeliveryStatus
import app.kyrn.nostr.AccountAliasRegistry
import app.kyrn.nostr.OnlineDmService
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.Date
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class SliceB24SecurityTest {
    private lateinit var context: Context
    private lateinit var dbName: String
    private lateinit var store: ChatStore
    private lateinit var cipher: InMemoryChatStoreCipher
    private var currentOwner = "aa".repeat(32)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        dbName = "b24-${UUID.randomUUID().toString().take(10)}.db"
        cipher = InMemoryChatStoreCipher()
        store = ChatStore(
            context = context,
            dispatcher = Dispatchers.Unconfined,
            databaseName = dbName,
            cipher = cipher,
            ownerPubkeyProvider = { currentOwner }
        )
        ChatStateHub.clear()
        ChatStateHub.setChatStoreForTest(store)
        AccountAliasRegistry.clear(context)
        ContactStore.clearAll(context)
        ContactStore.initialize(context) { null }
        MessageCoordinator.resetForTests()
    }

    @After
    fun tearDown() {
        ChatStateHub.clear()
        ChatStateHub.setChatStoreForTest(null)
        store.wipe()
        AccountAliasRegistry.clear(context)
        ContactStore.clearAll(context)
        ContactStore.initialize(context) { null }
        MessageCoordinator.resetForTests()
    }

    private fun msg(id: String, content: String, status: DeliveryStatus = DeliveryStatus.Sent) = ChatMessage(
        id = id,
        sender = "me",
        content = content,
        timestamp = Date(1_750_000_000_000L),
        isPrivate = true,
        deliveryStatus = status
    )

    @Test
    fun ownerScopedRows_isolateAccountsAndBlockCrossConversationReceiptSpoofing() {
        val ownerA = "aa".repeat(32)
        val ownerB = "bb".repeat(32)
        val conv1 = "nostr_1111111111111111"
        val conv2 = "nostr_2222222222222222"

        assertTrue(store.upsertMessage(conv1, msg("m1", "secret A"), arrivalSeq = 1L, owner = ownerA))
        assertTrue(store.upsertMessage(conv1, msg("m1", "secret B"), arrivalSeq = 1L, owner = ownerB))

        val snapA = store.loadSnapshotSync(ownerA)
        val snapB = store.loadSnapshotSync(ownerB)
        assertEquals("secret A", snapA.messagesByConversation[conv1]?.single()?.content)
        assertEquals("secret B", snapB.messagesByConversation[conv1]?.single()?.content)

        val delivered = DeliveryStatus.Delivered(to = conv2, at = Date(1_750_000_001_000L))
        assertFalse(store.updateDeliveryStatus(conv2, "m1", delivered, owner = ownerA))
        assertEquals(
            DeliveryStatus.Sent,
            store.loadSnapshotSync(ownerA).messagesByConversation[conv1]?.single()?.deliveryStatus
        )

        assertTrue(store.updateDeliveryStatus(conv1, "m1", delivered, owner = ownerB))
        assertEquals(
            DeliveryStatus.Sent,
            store.loadSnapshotSync(ownerA).messagesByConversation[conv1]?.single()?.deliveryStatus
        )
        assertTrue(
            store.loadSnapshotSync(ownerB).messagesByConversation[conv1]?.single()?.deliveryStatus is DeliveryStatus.Delivered
        )
    }

    @Test
    fun tamperedCiphertextOrSwappedRowAad_failsClosedOnLoad() {
        val owner = "cc".repeat(32)
        val conv1 = "nostr_3333333333333333"
        val conv2 = "nostr_4444444444444444"
        assertTrue(store.upsertMessage(conv1, msg("m1", "authentic"), arrivalSeq = 1L, owner = owner))
        assertTrue(store.upsertMessage(conv2, msg("m2", "victim"), arrivalSeq = 2L, owner = owner))

        store.closeForTest()
        val dbFile = context.getDatabasePath(dbName)
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            val ct1 = db.rawQuery(
                "SELECT payload_ciphertext FROM chat_messages WHERE message_id = ?",
                arrayOf("m1")
            ).use { c ->
                assertTrue(c.moveToFirst())
                c.getBlob(0)
            }
            db.execSQL(
                "UPDATE chat_messages SET payload_ciphertext = ? WHERE conversation_id = ? AND message_id = ?",
                arrayOf(ct1, conv2, "m2")
            )
        }

        val snap = store.loadSnapshotSync(owner)
        assertEquals("authentic", snap.messagesByConversation[conv1]?.single()?.content)
        assertTrue(snap.messagesByConversation[conv2].isNullOrEmpty())
    }

    @Test
    fun corruptDatabaseFile_failsClosedUntilExplicitWipe() {
        val owner = "dd".repeat(32)
        assertTrue(store.upsertMessage("conv-x", msg("m1", "before"), arrivalSeq = 1L, owner = owner))
        store.closeForTest()

        val dbFile: File = context.getDatabasePath(dbName)
        assertTrue(dbFile.exists())
        dbFile.writeBytes("NOT_A_VALID_SQLITE_DATABASE_HEADER_00000000".toByteArray())

        var threw = false
        try {
            store.loadSnapshotSync(owner)
        } catch (_: Exception) {
            threw = true
        }
        assertTrue("Corrupt chat DB must fail closed", threw)
        assertTrue("DB file must NOT be silently deleted on corruption", dbFile.exists())

        assertTrue(store.wipe())
        assertFalse(dbFile.exists())
        assertFalse(store.isCorrupt())
    }

    @Test
    fun messageCoordinator_routesOnlineMeshAndQueuedCleanly() {
        val onlineDm = mock<OnlineDmService>()
        val bridge = mock<OfflineTransportBridge>()
        whenever(bridge.myPeerID).thenReturn("0102030405060708")
        whenever(bridge.hasEstablishedSession("fedcba9876543210")).thenReturn(true)
        whenever(bridge.hasEstablishedSession("1111222233334444")).thenReturn(false)
        whenever(bridge.isPeerDirectlyReachable("1111222233334444")).thenReturn(true)
        whenever(bridge.sendPrivateMessage(any(), any(), any(), any())).thenReturn(true)

        val coordinator = MessageCoordinator(
            context = context,
            offlineBridge = bridge,
            onlineDm = onlineDm,
            outboxDbProvider = { null }
        )

        assertEquals(MessageCoordinator.RouteResult.FAILED, coordinator.sendPrivate("", "peer", "bob", "m0"))

        val pubHex = "1234567890abcdef" + "aa".repeat(24)
        val alias = "nostr_1234567890abcdef"
        AccountAliasRegistry.put(alias, pubHex)
        assertEquals(
            MessageCoordinator.RouteResult.NOSTR,
            coordinator.sendPrivate("hi online", alias, "bob", "m1")
        )
        verify(onlineDm).sendAccountPrivateMessage("hi online", pubHex, "m1")

        assertEquals(
            MessageCoordinator.RouteResult.MESH,
            coordinator.sendPrivate("hi mesh", "fedcba9876543210", "carol", "m2")
        )
        verify(bridge).sendPrivateMessage("hi mesh", "fedcba9876543210", "carol", "m2")

        assertEquals(
            MessageCoordinator.RouteResult.QUEUED,
            coordinator.sendPrivate("wait for handshake", "1111222233334444", "dave", "m3")
        )
        verify(bridge).initiateSession("1111222233334444")
        verify(bridge, never()).sendPrivateMessage(any(), eq("1111222233334444"), any(), any())
        whenever(bridge.hasEstablishedSession("1111222233334444")).thenReturn(true)
        coordinator.onSessionEstablished("1111222233334444")
        verify(bridge).sendPrivateMessage("wait for handshake", "1111222233334444", "dave", "m3")
    }

    @Test
    fun panicClearWithoutContextOrStoreFailsClosedAndTotalDekLossReturnsError() {
        ChatStateHub.setChatStoreForTest(null)
        assertFalse(ChatStateHub.panicClearPrivateConversations(context = null))
        ChatStateHub.resumePrivateConversationsAfterPanic()

        val dbName = "dek-loss-${UUID.randomUUID().toString().take(8)}.db"
        val store1 = ChatStore(
            context = context,
            dispatcher = Dispatchers.Unconfined,
            databaseName = dbName,
            cipher = InMemoryChatStoreCipher(),
            ownerPubkeyProvider = { "owner-dek-test" }
        )
        assertTrue(
            store1.upsertMessage(
                conversationId = "conv-1",
                message = ChatMessage(id = "m-dek", sender = "alice", content = "secret", timestamp = Date(1000L), isPrivate = true),
                arrivalSeq = 1L
            )
        )
        store1.closeForTest()

        val wrongKeyStore = ChatStore(
            context = context,
            dispatcher = Dispatchers.Unconfined,
            databaseName = dbName,
            cipher = InMemoryChatStoreCipher(),
            ownerPubkeyProvider = { "owner-dek-test" }
        )
        var threw = false
        try {
            wrongKeyStore.loadSnapshotSync()
        } catch (_: java.security.GeneralSecurityException) {
            threw = true
        }
        assertTrue("Total DEK loss must throw GeneralSecurityException", threw)
        assertTrue(wrongKeyStore.storeState.value is ConversationStoreState.Error)
        assertFalse(
            wrongKeyStore.upsertMessage(
                conversationId = "conv-1",
                message = ChatMessage(id = "m-after-loss", sender = "alice", content = "overwrite", timestamp = Date(2000L), isPrivate = true),
                arrivalSeq = 2L
            )
        )
        assertTrue(wrongKeyStore.storeState.value is ConversationStoreState.Error)
        assertFalse(wrongKeyStore.setUnreadCount("conv-1", 3) { false })
        wrongKeyStore.closeForTest()
        context.deleteDatabase(dbName)
    }

    @Test
    fun verifyScannedQr_enforcesStrictFromUrlStringChecks() {
        val fakeHex64 = "aa".repeat(32)
        val fakeSig128 = "bb".repeat(64)
        val now = System.currentTimeMillis() / 1000L
        val badUris = listOf(
            "kyrn://verify/evil?v=1&noise=$fakeHex64&sign=$fakeHex64&nick=alice&ts=$now&nonce=abc&sig=$fakeSig128",
            "kyrn://user@verify?v=1&noise=$fakeHex64&sign=$fakeHex64&nick=alice&ts=$now&nonce=abc&sig=$fakeSig128",
            "kyrn://verify:8443?v=1&noise=$fakeHex64&sign=$fakeHex64&nick=alice&ts=$now&nonce=abc&sig=$fakeSig128",
            "kyrn://verify?v=1&noise=$fakeHex64&sign=$fakeHex64&nick=alice&ts=$now&nonce=abc&sig=$fakeSig128#frag",
            "kyrn://verify?v=1&noise=$fakeHex64&sign=$fakeHex64&nick=alice&nick=mallory&ts=$now&nonce=abc&sig=$fakeSig128"
        )
        badUris.forEach { uri ->
            assertEquals("verifyScannedQR must reject $uri", null, ContactVerification.verifyScannedQR(uri, nowSeconds = now))
        }
    }

    @Test
    fun kyrnPrefs_readsWritesAndClearsCleanlyWithoutLegacyMigration() {
        val prefs = KyrnPrefs.shell(context)
        assertNotNull(prefs)
        assertTrue(prefs.edit().putString("k", "v").commit())
        assertEquals("v", KyrnPrefs.shell(context).getString("k", null))
        assertTrue(KyrnPrefs.removeKey(context, KyrnPrefs.SHELL, "k"))
        assertEquals(null, KyrnPrefs.shell(context).getString("k", null))
        assertTrue(KyrnPrefs.clearFile(context, KyrnPrefs.SHELL))
    }
}
