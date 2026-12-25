package app.kyrn.services

import androidx.test.core.app.ApplicationProvider
import app.kyrn.model.ChatMessage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ChatStoreTombstoneTest {
    private lateinit var cipher: InMemoryChatStoreCipher
    private lateinit var dbName: String
    private lateinit var store: ChatStore
    private val owner = "a".repeat(64)
    private val convId = "nostr_0123456789abcdef"

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        cipher = InMemoryChatStoreCipher()
        dbName = "chat-tomb-${System.nanoTime()}.db"
        store = ChatStore(ctx, databaseName = dbName, cipher = cipher, ownerPubkeyProvider = { owner })
    }

    @After
    fun tearDown() {
        store.wipe()
    }

    private fun msg(id: String, text: String = "hello") = ChatMessage(
        id = id,
        sender = "peer",
        content = text,
        timestamp = Date(1_700_000_000_000L),
        isRelay = false,
        isPrivate = true
    )

    @Test
    fun deletedConversationPreventsReplayAfterRestart() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(store.upsertMessage(convId, msg("m1", "first"), arrivalSeq = 1L, owner = owner))
        assertTrue(store.upsertMessage(convId, msg("m2", "second"), arrivalSeq = 2L, owner = owner))

        assertTrue(store.deleteConversation(convId, owner = owner))
        assertTrue(store.isMessageDeleted("m1", owner = owner))
        assertTrue(store.isMessageDeleted("m2", owner = owner))

        store.closeForTest()
        val reopened = ChatStore(ctx, databaseName = dbName, cipher = cipher, ownerPubkeyProvider = { owner })
        try {
            assertFalse(reopened.upsertMessage(convId, msg("m1", "first"), arrivalSeq = 3L, owner = owner))
            assertFalse(reopened.upsertMessage(convId, msg("m2", "second"), arrivalSeq = 4L, owner = owner))
            assertTrue(reopened.upsertMessage(convId, msg("m3", "new"), arrivalSeq = 5L, owner = owner))
            val loaded = reopened.loadSnapshotSync(owner = owner)
            assertEquals(listOf("m3"), loaded.messagesByConversation[convId]?.map { it.id })
        } finally {
            reopened.closeForTest()
        }
    }

    @Test
    fun deletedMessageTombstoneBlocksReplayAndUndoClearsIt() {
        assertTrue(store.upsertMessage(convId, msg("m1", "one"), arrivalSeq = 1L, owner = owner))
        assertTrue(store.deleteMessage(convId, "m1", owner = owner))
        assertFalse(store.upsertMessage(convId, msg("m1", "one"), arrivalSeq = 2L, owner = owner))

        assertTrue(store.clearDeletedTombstones(listOf("m1"), owner = owner))
        assertFalse(store.isMessageDeleted("m1", owner = owner))
        assertTrue(store.upsertMessage(convId, msg("m1", "one"), arrivalSeq = 3L, owner = owner))
    }

    @Test
    fun tombstoneIsOwnerScopedAndWrongConvDoesNotMutate() {
        val otherOwner = "b".repeat(64)
        assertTrue(store.upsertMessage(convId, msg("m1", "mine"), arrivalSeq = 1L, owner = owner))
        assertTrue(store.upsertMessage(convId, msg("m1", "theirs"), arrivalSeq = 1L, owner = otherOwner))

        assertFalse(store.deleteMessage("nostr_ffffffffffffffff", "m1", owner = owner))
        assertFalse(store.isMessageDeleted("m1", owner = owner))

        assertTrue(store.deleteMessage(convId, "m1", owner = otherOwner))
        assertTrue(store.isMessageDeleted("m1", owner = otherOwner))
        assertFalse(store.isMessageDeleted("m1", owner = owner))
        assertFalse(store.isMessageDeleted("", owner = owner))
    }

    @Test
    fun atomicRestoreConversationReinsertsAndClearsTombstones() {
        val m1 = msg("m1", "one")
        val m2 = msg("m2", "two")
        assertTrue(store.upsertMessage(convId, m1, arrivalSeq = 1L, owner = owner))
        assertTrue(store.upsertMessage(convId, m2, arrivalSeq = 2L, owner = owner))
        assertTrue(store.deleteConversation(convId, owner = owner))
        assertTrue(store.isMessageDeleted("m1", owner = owner))

        assertTrue(
            store.restoreConversation(
                conversationId = convId,
                messages = listOf(m1, m2),
                arrivalSeqs = mapOf("m1" to 1L, "m2" to 2L),
                displayName = "Peer",
                unreadCount = 1,
                owner = owner
            )
        )
        assertFalse(store.isMessageDeleted("m1", owner = owner))
        assertFalse(store.isMessageDeleted("m2", owner = owner))
        val snap = store.loadSnapshotSync(owner = owner)
        assertEquals(listOf("m1", "m2"), snap.messagesByConversation[convId]?.map { it.id })
        assertEquals(1, snap.unreadCounts[convId])
    }

    @Test
    fun upgradesFromV1ToV2PreservingMessagesAndEnablingTombstones() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val upgradeDb = "chat-upg-${System.nanoTime()}.db"
        val v1Helper = object : android.database.sqlite.SQLiteOpenHelper(ctx, upgradeDb, null, 1) {
            override fun onCreate(db: android.database.sqlite.SQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE chat_messages (
                        owner_pubkey TEXT NOT NULL,
                        conversation_id TEXT NOT NULL,
                        message_id TEXT NOT NULL,
                        payload_ciphertext BLOB NOT NULL,
                        arrival_seq INTEGER NOT NULL,
                        received_at_ms INTEGER NOT NULL,
                        is_read INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY (owner_pubkey, conversation_id, message_id)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE chat_conversations (
                        owner_pubkey TEXT NOT NULL,
                        conversation_id TEXT NOT NULL,
                        display_name TEXT,
                        unread_count INTEGER NOT NULL DEFAULT 0,
                        updated_at_ms INTEGER NOT NULL,
                        PRIMARY KEY (owner_pubkey, conversation_id)
                    )
                    """.trimIndent()
                )
            }
            override fun onUpgrade(db: android.database.sqlite.SQLiteDatabase, o: Int, n: Int) = Unit
        }
        try {
            val s = v1Helper.writableDatabase
            val ct = cipher.encrypt(
                ChatStore.serializeMessage(msg("legacy1", "old")),
                ChatStore.buildRowAad(owner, convId, "legacy1")
            )
            s.insertOrThrow(
                "chat_messages",
                null,
                android.content.ContentValues().apply {
                    put("owner_pubkey", owner)
                    put("conversation_id", convId)
                    put("message_id", "legacy1")
                    put("payload_ciphertext", ct)
                    put("arrival_seq", 1L)
                    put("received_at_ms", 1_700_000_000_000L)
                    put("is_read", 1)
                }
            )
            v1Helper.close()

            val upgraded = ChatStore(ctx, databaseName = upgradeDb, cipher = cipher, ownerPubkeyProvider = { owner })
            try {
                val loaded = upgraded.loadSnapshotSync(owner = owner)
                assertEquals(listOf("legacy1"), loaded.messagesByConversation[convId]?.map { it.id })
                assertTrue(upgraded.deleteConversation(convId, owner = owner))
                assertFalse(upgraded.upsertMessage(convId, msg("legacy1", "old"), arrivalSeq = 2L, owner = owner))
            } finally {
                upgraded.wipe()
            }
        } finally {
            v1Helper.close()
            ctx.deleteDatabase(upgradeDb)
        }
    }
}
