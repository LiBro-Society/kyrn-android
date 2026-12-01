package com.bitchat.android.services

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import org.json.JSONObject

internal data class PersistedOutboxEntry(
    val conversationId: String,
    val messageId: String,
    val content: String,
    val nickname: String,
    val enqueuedAtMs: Long
)

internal data class OutboxLoadResult(
    val entriesByConversation: Map<String, MutableList<PersistedOutboxEntry>>,
    val expiredOrCorruptMessageIds: List<String>
)

/**
 * Encrypted-at-rest SQLite persistence for [MessageRouter]'s offline private-message outbox.
 *
 * Uses [ConversationStorageCipher] (AES-GCM in Android Keystore, bound per-row via AAD) so
 * message text and recipient nicknames are never stored in plaintext on disk and panic clears both
 * rows and key material.
 */
internal class MessageOutboxDatabase(
    context: Context,
    private val databaseName: String = DEFAULT_DATABASE_NAME,
    private val storageCipher: ConversationStorageCipher = AndroidConversationStorageCipher(OUTBOX_KEY_ALIAS)
) : SQLiteOpenHelper(context.applicationContext, databaseName, null, DATABASE_VERSION) {

    private val lock = Any()
    private val applicationContext = context.applicationContext

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.rawQuery("PRAGMA secure_delete = ON", null).use { cursor ->
            if (cursor.moveToFirst()) Unit
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS queued_outbox_messages (
                message_id TEXT PRIMARY KEY NOT NULL,
                conversation_id TEXT NOT NULL,
                payload_ciphertext BLOB NOT NULL,
                enqueued_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_outbox_conv_time ON queued_outbox_messages(conversation_id, enqueued_at_ms ASC)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun enqueue(
        entry: PersistedOutboxEntry,
        maxPerPeer: Int
    ): List<String> = synchronized(lock) {
        val json = JSONObject().apply {
            put("content", entry.content)
            put("nickname", entry.nickname)
        }
        val ciphertext = storageCipher.encrypt(
            json.toString().toByteArray(Charsets.UTF_8),
            outboxAad(entry.conversationId, entry.messageId)
        )
        val evicted = mutableListOf<String>()
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("message_id", entry.messageId)
                put("conversation_id", entry.conversationId)
                put("payload_ciphertext", ciphertext)
                put("enqueued_at_ms", entry.enqueuedAtMs)
            }
            db.insertWithOnConflict("queued_outbox_messages", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

            val ids = mutableListOf<String>()
            db.rawQuery(
                "SELECT message_id FROM queued_outbox_messages WHERE conversation_id = ? ORDER BY enqueued_at_ms ASC, rowid ASC",
                arrayOf(entry.conversationId)
            ).use { c ->
                while (c.moveToNext()) ids += c.getString(0)
            }
            val excess = ids.size - maxPerPeer
            if (excess > 0) {
                for (i in 0 until excess) {
                    val dropId = ids[i]
                    db.delete("queued_outbox_messages", "message_id = ?", arrayOf(dropId))
                    evicted += dropId
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        evicted
    }

    fun loadAll(nowMs: Long, ttlMs: Long): OutboxLoadResult = synchronized(lock) {
        val byConv = LinkedHashMap<String, MutableList<PersistedOutboxEntry>>()
        val toDelete = mutableListOf<String>()
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.rawQuery(
                "SELECT message_id, conversation_id, payload_ciphertext, enqueued_at_ms FROM queued_outbox_messages ORDER BY enqueued_at_ms ASC, rowid ASC",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val messageId = c.getString(0)
                    val convId = c.getString(1)
                    val envelope = c.getBlob(2)
                    val enqueuedAt = c.getLong(3)
                    if (nowMs - enqueuedAt > ttlMs) {
                        toDelete += messageId
                        continue
                    }
                    val decrypted = runCatching {
                        val plain = storageCipher.decrypt(envelope, outboxAad(convId, messageId))
                        JSONObject(plain.toString(Charsets.UTF_8))
                    }.getOrNull()
                    if (decrypted == null) {
                        toDelete += messageId
                        continue
                    }
                    val list = byConv.getOrPut(convId) { mutableListOf() }
                    list += PersistedOutboxEntry(
                        conversationId = convId,
                        messageId = messageId,
                        content = decrypted.getString("content"),
                        nickname = decrypted.optString("nickname", convId),
                        enqueuedAtMs = enqueuedAt
                    )
                }
            }
            for (dropId in toDelete) {
                db.delete("queued_outbox_messages", "message_id = ?", arrayOf(dropId))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        OutboxLoadResult(byConv, toDelete)
    }

    fun deleteMessages(messageIds: Collection<String>) = synchronized(lock) {
        if (messageIds.isEmpty()) return@synchronized
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (id in messageIds) {
                db.delete("queued_outbox_messages", "message_id = ?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun clearAll() = synchronized(lock) {
        storageCipher.destroyKey()
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("queued_outbox_messages", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        runCatching { db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { } }
        runCatching { db.rawQuery("PRAGMA incremental_vacuum", null).use { } }
    }

    fun destroyStorage() = synchronized(lock) {
        try {
            clearAll()
        } catch (e: Exception) {
            Log.e(TAG, "clearAll failed during destroyStorage; deleting database files", e)
        }
        try {
            close()
        } catch (_: Exception) { }
        applicationContext.deleteDatabase(databaseName)
    }

    private fun outboxAad(conversationId: String, messageId: String): ByteArray =
        "outbox:$conversationId:$messageId".toByteArray(Charsets.UTF_8)

    companion object {
        private const val TAG = "MessageOutboxDatabase"
        internal const val DEFAULT_DATABASE_NAME = "message_outbox.db"
        internal const val OUTBOX_KEY_ALIAS = "bitchat_outbox_storage_v1"
        private const val DATABASE_VERSION = 1

        fun clearStoredOutbox(
            context: Context,
            databaseName: String = DEFAULT_DATABASE_NAME,
            storageCipher: ConversationStorageCipher = AndroidConversationStorageCipher(OUTBOX_KEY_ALIAS)
        ) {
            val db = MessageOutboxDatabase(context, databaseName, storageCipher)
            try {
                db.clearAll()
            } catch (e: Exception) {
                Log.e(TAG, "clearStoredOutbox clearAll failed; destroying DB files", e)
                db.destroyStorage()
            } finally {
                runCatching { db.close() }
            }
        }
    }
}
