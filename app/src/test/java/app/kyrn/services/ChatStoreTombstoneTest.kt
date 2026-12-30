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

    @Test
    fun replayAfterRestartAndReadDoesNotResurrectUnread() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertEquals(
            MessageInsertStatus.INSERTED,
            store.insertMessageIfAbsent(convId, msg("dm1", "hi"), arrivalSeq = 1L, incrementUnread = true, owner = owner)
        )
        assertEquals(1, store.loadSnapshotSync(owner = owner).unreadCounts[convId])

        assertTrue(store.setUnreadCount(convId, 0, owner = owner))
        val afterRead = store.loadSnapshotSync(owner = owner)
        assertEquals(null, afterRead.unreadCounts[convId])
        assertTrue("dm1" in afterRead.readMessageIds)

        store.closeForTest()
        val reopened = ChatStore(ctx, databaseName = dbName, cipher = cipher, ownerPubkeyProvider = { owner })
        try {
            assertEquals(
                MessageInsertStatus.ALREADY_EXISTS,
                reopened.insertMessageIfAbsent(convId, msg("dm1", "hi"), arrivalSeq = 2L, incrementUnread = true, owner = owner)
            )
            val afterReplay = reopened.loadSnapshotSync(owner = owner)
            assertEquals(null, afterReplay.unreadCounts[convId])
            assertTrue("dm1" in afterReplay.readMessageIds)

            assertEquals(
                MessageInsertStatus.INSERTED,
                reopened.insertMessageIfAbsent(convId, msg("dm2", "new"), arrivalSeq = 3L, incrementUnread = true, owner = owner)
            )
            assertEquals(1, reopened.loadSnapshotSync(owner = owner).unreadCounts[convId])
        } finally {
            reopened.closeForTest()
        }
    }

    @Test
    fun chatStateHubReplayAfterHistoryReleaseDoesNotResurrectUnread() {
        ChatStateHub.clear()
        ChatStateHub.setChatStoreForTest(store)
        try {
            assertTrue(ChatStateHub.addPrivateMessageDurably(convId, msg("m1", "first")))
            assertTrue(ChatStateHub.addPrivateMessageDurably(convId, msg("m2", "second")))
            assertEquals(2, ChatStateHub.unreadPrivateMessageCounts.value[convId])

            ChatStateHub.clearUnreadPrivateChat(convId)
            ChatStateHub.awaitConversationPersistence()
            assertEquals(null, ChatStateHub.unreadPrivateMessageCounts.value[convId])

            ChatStateHub.releasePrivateConversationHistory(convId)
            assertEquals(1, ChatStateHub.privateMessages.value[convId]?.size)

            assertFalse(ChatStateHub.addPrivateMessageDurably(convId, msg("m1", "first")))
            assertEquals(null, ChatStateHub.unreadPrivateMessageCounts.value[convId])
        } finally {
            ChatStateHub.setChatStoreForTest(null)
            ChatStateHub.clear()
        }
    }

    @Test
    fun deleteMessageAcrossAliasesAndEmptyCleanup() {
        val aliasA = "nostr_1111222233334444"
        val aliasB = "mesh_peer_11112222"
        assertTrue(store.upsertMessage(aliasA, msg("m1", "hello"), arrivalSeq = 1L, owner = owner))
        assertTrue(store.upsertMessage(aliasB, msg("m2", "world"), arrivalSeq = 2L, owner = owner))

        assertTrue(store.deleteMessageAcrossAliases(listOf(aliasA, aliasB), "m1", owner = owner))
        assertTrue(store.isMessageDeleted("m1", owner = owner))
        assertFalse(store.upsertMessage(aliasA, msg("m1", "hello"), arrivalSeq = 3L, owner = owner))

        assertTrue(store.deleteConversations(listOf(aliasA, aliasB), owner = owner))
        val snap = store.loadSnapshotSync(owner = owner)
        assertEquals(null, snap.messagesByConversation[aliasA])
        assertEquals(null, snap.messagesByConversation[aliasB])
        assertTrue(store.isMessageDeleted("m2", owner = owner))
    }

    @Test
    fun hubRemoveMessageRemovesAcrossAliasMismatch() {
        ChatStateHub.clear()
        ChatStateHub.setChatStoreForTest(store)
        try {
            val rawAlias = "peer_alias_9999"
            assertTrue(ChatStateHub.addPrivateMessageDurably(rawAlias, msg("m_only", "bye")))
            assertEquals(1, ChatStateHub.privateMessages.value[rawAlias]?.size)

            ChatStateHub.removePrivateMessage("other_canonical_key", "m_only")
            ChatStateHub.awaitConversationPersistence()
            assertEquals(null, ChatStateHub.privateMessages.value[rawAlias])
            assertTrue(store.isMessageDeleted("m_only", owner = ChatStore.currentOwnerPubkey()))
        } finally {
            ChatStateHub.setChatStoreForTest(null)
            ChatStateHub.clear()
        }
    }

    @Test
    fun paymentDeleteHandlesKasAndBaseOutgoingAndTombstones() {
        val peer = "b".repeat(64)
        val otherPeer = "c".repeat(64)
        val txIn = "1".repeat(64)
        val txOutSent = "2".repeat(64)
        val txOutPending = "3".repeat(64)

        val kasEntries = listOf(
            app.kyrn.shell.ChatPaymentEntry(txIn, peer, outgoing = false, amountSompi = 100L, address = "kaspa:qq", timestampMs = 1L, ownerPubkey = owner),
            app.kyrn.shell.ChatPaymentEntry(txOutSent, peer, outgoing = true, amountSompi = 200L, address = "kaspa:qq", timestampMs = 2L, dmSent = true, ownerPubkey = owner),
            app.kyrn.shell.ChatPaymentEntry(txOutPending, peer, outgoing = true, amountSompi = 300L, address = "kaspa:qq", timestampMs = 3L, dmSent = false, ownerPubkey = owner),
            app.kyrn.shell.ChatPaymentEntry(txIn, otherPeer, outgoing = false, amountSompi = 400L, address = "kaspa:qq", timestampMs = 4L, ownerPubkey = owner)
        )
        val kasAfter = app.kyrn.shell.ChatPaymentStore.removePeerFromChatInList(kasEntries, owner, peer)
        assertEquals(2, kasAfter.size)
        val kasPending = kasAfter.first { it.txId == txOutPending }
        assertTrue(kasPending.hiddenInChat)
        assertEquals(otherPeer, kasAfter.first { it.txId == txIn }.peerPubkey)

        val baseHashIn = "0x" + "1".repeat(64)
        val baseHashSent = "0x" + "2".repeat(64)
        val baseHashPending = "0x" + "3".repeat(64)
        val baseEntries = listOf(
            app.kyrn.shell.BaseChatPaymentEntry(baseHashIn, peer, outgoing = false, asset = "usdc_base", amountUnits = "1000000", address = "0x" + "a".repeat(40), timestampMs = 1L, ownerPubkey = owner),
            app.kyrn.shell.BaseChatPaymentEntry(baseHashSent, peer, outgoing = true, asset = "eth_base", amountUnits = "1000", address = "0x" + "a".repeat(40), timestampMs = 2L, ownerPubkey = owner, noticeSent = true),
            app.kyrn.shell.BaseChatPaymentEntry(baseHashPending, peer, outgoing = true, asset = "usdc_base", amountUnits = "500000", address = "0x" + "a".repeat(40), timestampMs = 3L, ownerPubkey = owner, noticeSent = false),
            app.kyrn.shell.BaseChatPaymentEntry(baseHashIn, otherPeer, outgoing = false, asset = "usdc_base", amountUnits = "1000000", address = "0x" + "a".repeat(40), timestampMs = 4L, ownerPubkey = owner)
        )
        val baseAfter = app.kyrn.shell.BaseChatPaymentStore.removePeerFromChatInList(baseEntries, owner, peer)
        assertEquals(2, baseAfter.size)
        assertTrue(baseAfter.first { it.txHash == baseHashPending }.hiddenInChat)
        assertEquals(otherPeer, baseAfter.first { it.txHash == baseHashIn }.peerPubkey)

        val kasTomb = app.kyrn.shell.ChatPaymentStore.incomingTombstoneId(peer, txIn)
        val baseTomb = app.kyrn.shell.BaseChatPaymentStore.incomingTombstoneId(peer, baseHashIn)
        val otherAccount = "d".repeat(64)
        assertTrue(store.recordDeletedTombstones(listOf(kasTomb, baseTomb), owner = owner))
        assertTrue(store.isMessageDeleted(kasTomb, owner = owner))
        assertTrue(store.isMessageDeleted(baseTomb, owner = owner))
        assertFalse(store.isMessageDeleted(kasTomb, owner = otherAccount))
        assertFalse(store.isMessageDeleted(baseTomb, owner = otherAccount))

        val otherTomb = app.kyrn.shell.ChatPaymentStore.incomingTombstoneId(peer, "9".repeat(64))
        assertTrue(store.recordDeletedTombstones(listOf(otherTomb), owner = otherAccount))
        assertTrue(store.clearOtherOwners(owner))
        assertTrue(store.isMessageDeleted(kasTomb, owner = owner))
        assertTrue(store.isMessageDeleted(baseTomb, owner = owner))
        assertFalse(store.isMessageDeleted(otherTomb, owner = otherAccount))
    }
}
