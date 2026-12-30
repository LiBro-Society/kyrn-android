package app.kyrn.services

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import app.kyrn.feed.FeedAccount
import app.kyrn.identity.KeyStoreVault
import app.kyrn.model.ChatMessage
import app.kyrn.model.ChatMessageType
import app.kyrn.model.DeliveryStatus
import com.google.crypto.tink.subtle.XChaCha20Poly1305
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Date

enum class MessageInsertStatus {
    INSERTED,
    ALREADY_EXISTS,
    FAILED
}

sealed interface ConversationStoreState {
    data object Loading : ConversationStoreState
    data object Ready : ConversationStoreState
    data class Error(val message: String) : ConversationStoreState
}

internal data class PersistedConversationSnapshot(
    val messagesByConversation: Map<String, List<ChatMessage>> = emptyMap(),
    val unreadCounts: Map<String, Int> = emptyMap(),
    val displayNames: Map<String, String> = emptyMap(),
    val readMessageIds: Set<String> = emptySet(),
    val arrivalSequences: Map<String, Long> = emptyMap(),
    val receivedAtByMessageId: Map<String, Long> = emptyMap()
)

internal data class DeletedPrivateConversation(
    val conversationID: String,
    val messages: List<ChatMessage>,
    val unreadCount: Int,
    val displayName: String?,
    val wasPinned: Boolean = false,
    val wasMuted: Boolean = false,
    val draft: String? = null
) {
    val unreadMessageCount: Int get() = unreadCount
    val messageIDs: Set<String> get() = messages.mapTo(HashSet()) { it.id }
}

interface ChatStoreCipher {
    @Throws(GeneralSecurityException::class)
    fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray

    @Throws(GeneralSecurityException::class)
    fun decrypt(ciphertext: ByteArray, aad: ByteArray): ByteArray

    fun wipe(): Boolean
}

class TinkKeyStoreChatCipher(
    context: Context,
    private val vaultName: String = DEFAULT_VAULT_NAME
) : ChatStoreCipher {
    companion object {
        const val DEFAULT_VAULT_NAME = "kyrn_chat_dek"
        private const val KEY_DEK_HEX = "dek_v1"
        private const val DEK_BYTES = 32
        private val secureRandom = SecureRandom()
    }

    private val appContext = context.applicationContext
    private val lock = Any()
    private val vault: KeyStoreVault by lazy { KeyStoreVault(appContext, vaultName) }
    @Volatile
    private var fallbackInMemoryDek: ByteArray? = null

    private fun loadOrCreateDekLocked(): ByteArray {
        val stored = vault.get(KEY_DEK_HEX)
        if (stored != null && stored.length == DEK_BYTES * 2) {
            val decoded = hexToBytesOrNull(stored)
            if (decoded != null && decoded.size == DEK_BYTES) return decoded
        }
        val fresh = ByteArray(DEK_BYTES).also { secureRandom.nextBytes(it) }
        val hex = fresh.joinToString("") { "%02x".format(it) }
        if (vault.put(KEY_DEK_HEX, hex)) {
            return fresh
        }
        if (!hasAndroidKeyStore()) {
            val existing = fallbackInMemoryDek
            if (existing != null) return existing.copyOf()
            fallbackInMemoryDek = fresh.copyOf()
            return fresh
        }
        fresh.fill(0)
        throw GeneralSecurityException("Failed to persist chat DEK in KeyStoreVault")
    }

    override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
        val dek = synchronized(lock) { loadOrCreateDekLocked() }
        return try {
            XChaCha20Poly1305(dek).encrypt(plaintext, aad)
        } finally {
            dek.fill(0)
        }
    }

    override fun decrypt(ciphertext: ByteArray, aad: ByteArray): ByteArray {
        val dek = synchronized(lock) {
            val stored = vault.get(KEY_DEK_HEX)
            val decoded = stored?.takeIf { it.length == DEK_BYTES * 2 }?.let(::hexToBytesOrNull)
            when {
                decoded != null && decoded.size == DEK_BYTES -> decoded
                !hasAndroidKeyStore() && fallbackInMemoryDek != null -> fallbackInMemoryDek!!.copyOf()
                else -> throw GeneralSecurityException("Chat DEK unavailable")
            }
        }
        return try {
            XChaCha20Poly1305(dek).decrypt(ciphertext, aad)
        } finally {
            dek.fill(0)
        }
    }

    override fun wipe(): Boolean = synchronized(lock) {
        fallbackInMemoryDek?.fill(0)
        fallbackInMemoryDek = null
        if (vault.wipe()) return@synchronized true
        if (!hasAndroidKeyStore()) {
            val vaultFile = File(app.kyrn.identity.TinkFileSecretVault.defaultVaultDir(appContext), KeyStoreVault.backingVaultName(vaultName))
            return@synchronized !vaultFile.exists()
        }
        false
    }

    private fun hasAndroidKeyStore(): Boolean = runCatching {
        KeyStore.getInstance("AndroidKeyStore")
        true
    }.getOrDefault(false)

    private fun hexToBytesOrNull(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        return try {
            ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } catch (_: NumberFormatException) {
            null
        }
    }
}

class InMemoryChatStoreCipher(
    keyBytes: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
) : ChatStoreCipher {
    private val key = keyBytes.copyOf()
    private val aead = XChaCha20Poly1305(key)

    override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray = aead.encrypt(plaintext, aad)
    override fun decrypt(ciphertext: ByteArray, aad: ByteArray): ByteArray = aead.decrypt(ciphertext, aad)
    override fun wipe(): Boolean {
        key.fill(0)
        return true
    }
}

class ChatStore internal constructor(
    context: Context,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val databaseName: String = DB_NAME,
    private val cipher: ChatStoreCipher = TinkKeyStoreChatCipher(context),
    private val ownerPubkeyProvider: () -> String = { currentOwnerPubkey() }
) {
    companion object {
        private const val TAG = "ChatStore"
        const val DB_NAME = "kyrn_chat_v2.db"
        internal const val DB_VERSION = 2
        const val MAX_MESSAGES_PER_CONVERSATION = 1_000
        const val MAX_TOTAL_MESSAGES = 20_000
        internal const val MAX_DELETED_TOMBSTONES = 10_000
        private const val DEFAULT_OWNER = "_local_"
        private val gson = Gson()

        @Volatile
        private var instance: ChatStore? = null

        fun getInstance(context: Context): ChatStore {
            val app = context.applicationContext
            return instance?.takeIf { it.appContext === app } ?: synchronized(this) {
                instance?.takeIf { it.appContext === app }
                    ?: ChatStore(app).also { instance = it }
            }
        }

        fun tryGetInstance(): ChatStore? = instance

        internal fun currentOwnerPubkey(): String =
            FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?: DEFAULT_OWNER

        fun buildRowAad(ownerPubkey: String, conversationId: String, messageId: String): ByteArray {
            val out = ByteArrayOutputStream()
            writeLengthPrefixed(out, ownerPubkey.toByteArray(Charsets.UTF_8))
            writeLengthPrefixed(out, conversationId.toByteArray(Charsets.UTF_8))
            writeLengthPrefixed(out, messageId.toByteArray(Charsets.UTF_8))
            return out.toByteArray()
        }

        private fun writeLengthPrefixed(out: ByteArrayOutputStream, bytes: ByteArray) {
            val len = bytes.size
            out.write((len ushr 24) and 0xFF)
            out.write((len ushr 16) and 0xFF)
            out.write((len ushr 8) and 0xFF)
            out.write(len and 0xFF)
            out.write(bytes)
        }

        internal fun serializeMessage(msg: ChatMessage): ByteArray {
            val o = JsonObject()
            o.addProperty("id", msg.id)
            o.addProperty("sender", msg.sender)
            o.addProperty("content", msg.content)
            o.addProperty("ts", msg.timestamp.time)
            o.addProperty("isRelay", msg.isRelay)
            o.addProperty("isPrivate", msg.isPrivate)
            msg.recipientNickname?.let { o.addProperty("recipNick", it) }
            msg.senderPeerID?.let { o.addProperty("senderPeer", it) }
            msg.senderNostrPubkey?.let { o.addProperty("senderNostr", it) }
            o.addProperty("type", msg.type.name)
            msg.channel?.let { o.addProperty("channel", it) }
            o.addProperty("fs", msg.isForwardSecret)
            msg.mentions?.let { list ->
                val arr = JsonArray()
                list.forEach { arr.add(it) }
                o.add("mentions", arr)
            }
            msg.deliveryStatus?.let { status ->
                o.add("status", serializeStatus(status))
            }
            return gson.toJson(o).toByteArray(Charsets.UTF_8)
        }

        internal fun deserializeMessage(bytes: ByteArray): ChatMessage? {
            return try {
                val o = JsonParser.parseString(String(bytes, Charsets.UTF_8)).asJsonObject
                val id = o.get("id")?.asString?.takeIf { it.isNotBlank() } ?: return null
                val sender = o.get("sender")?.asString ?: return null
                val content = o.get("content")?.asString ?: return null
                val ts = o.get("ts")?.asLong ?: return null
                val type = ChatMessageType.fromStored(o.get("type")?.asString)
                val mentions = o.getAsJsonArray("mentions")?.mapNotNull {
                    runCatching { it.asString }.getOrNull()
                }
                val status = o.getAsJsonObject("status")?.let(::deserializeStatus)
                ChatMessage(
                    id = id,
                    sender = sender,
                    content = content,
                    type = type,
                    timestamp = Date(ts),
                    isRelay = o.get("isRelay")?.asBoolean ?: false,
                    isPrivate = o.get("isPrivate")?.asBoolean ?: true,
                    recipientNickname = o.get("recipNick")?.asString,
                    senderPeerID = o.get("senderPeer")?.asString,
                    senderNostrPubkey = o.get("senderNostr")?.asString,
                    mentions = mentions,
                    channel = o.get("channel")?.asString,
                    deliveryStatus = status,
                    isForwardSecret = o.get("fs")?.asBoolean ?: false
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun serializeStatus(status: DeliveryStatus): JsonObject {
            val o = JsonObject()
            when (status) {
                is DeliveryStatus.Sending -> o.addProperty("k", "SENDING")
                is DeliveryStatus.Sent -> o.addProperty("k", "SENT")
                is DeliveryStatus.Delivered -> {
                    o.addProperty("k", "DELIVERED")
                    o.addProperty("to", status.to)
                    o.addProperty("at", status.at.time)
                }
                is DeliveryStatus.Read -> {
                    o.addProperty("k", "READ")
                    o.addProperty("by", status.by)
                    o.addProperty("at", status.at.time)
                }
                is DeliveryStatus.Failed -> {
                    o.addProperty("k", "FAILED")
                    o.addProperty("reason", status.reason)
                }
                is DeliveryStatus.PartiallyDelivered -> {
                    o.addProperty("k", "PARTIAL")
                    o.addProperty("reached", status.reached)
                    o.addProperty("total", status.total)
                }
            }
            return o
        }

        private fun deserializeStatus(o: JsonObject): DeliveryStatus? = when (o.get("k")?.asString) {
            "SENDING" -> DeliveryStatus.Sending
            "SENT" -> DeliveryStatus.Sent
            "DELIVERED" -> DeliveryStatus.Delivered(
                to = o.get("to")?.asString.orEmpty(),
                at = Date(o.get("at")?.asLong ?: 0L)
            )
            "READ" -> DeliveryStatus.Read(
                by = o.get("by")?.asString.orEmpty(),
                at = Date(o.get("at")?.asLong ?: 0L)
            )
            "FAILED" -> DeliveryStatus.Failed(reason = o.get("reason")?.asString.orEmpty())
            "PARTIAL" -> DeliveryStatus.PartiallyDelivered(
                reached = o.get("reached")?.asInt ?: 0,
                total = o.get("total")?.asInt ?: 0
            )
            else -> null
        }
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()

    @Volatile
    private var helper: DbHelper? = null

    @Volatile
    private var corrupt: Boolean = false

    @Volatile
    private var dekUnavailable: Boolean = false

    private val _storeState = MutableStateFlow<ConversationStoreState>(ConversationStoreState.Loading)
    val storeState: StateFlow<ConversationStoreState> = _storeState.asStateFlow()

    private inner class DbHelper : SQLiteOpenHelper(
        appContext,
        databaseName,
        null,
        DB_VERSION,
        DatabaseErrorHandler {
            corrupt = true
            _storeState.value = ConversationStoreState.Error("Chat database corrupted")
        }
    ) {
        init {
            setWriteAheadLoggingEnabled(true)
        }

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            runCatching { db.rawQuery("PRAGMA secure_delete = ON", null).use { it.moveToFirst() } }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS chat_messages (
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
                "CREATE INDEX IF NOT EXISTS idx_chat_msg_owner_conv ON chat_messages(owner_pubkey, conversation_id, arrival_seq ASC)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_chat_msg_owner_seq ON chat_messages(owner_pubkey, arrival_seq ASC)"
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS chat_conversations (
                    owner_pubkey TEXT NOT NULL,
                    conversation_id TEXT NOT NULL,
                    display_name TEXT,
                    unread_count INTEGER NOT NULL DEFAULT 0,
                    updated_at_ms INTEGER NOT NULL,
                    PRIMARY KEY (owner_pubkey, conversation_id)
                )
                """.trimIndent()
            )
            createDeletedMessagesTable(db)
        }

        private fun createDeletedMessagesTable(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS chat_deleted_messages (
                    owner_pubkey TEXT NOT NULL,
                    message_id TEXT NOT NULL,
                    deleted_at_ms INTEGER NOT NULL,
                    PRIMARY KEY (owner_pubkey, message_id)
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_chat_del_owner_time ON chat_deleted_messages(owner_pubkey, deleted_at_ms ASC)"
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                createDeletedMessagesTable(db)
            }
        }
    }

    private fun requireDbLocked(): SQLiteDatabase {
        if (corrupt) throw SQLiteDatabaseCorruptException("ChatStore is marked corrupt")
        if (dekUnavailable) throw GeneralSecurityException("Chat encryption key unavailable")
        val db = try {
            (helper ?: DbHelper().also { helper = it }).writableDatabase
        } catch (e: SQLiteDatabaseCorruptException) {
            corrupt = true
            _storeState.value = ConversationStoreState.Error("Chat database corrupted")
            throw e
        }
        if (corrupt) throw SQLiteDatabaseCorruptException("ChatStore is marked corrupt")
        return db
    }

    private fun ownerKey(): String = ownerPubkeyProvider().trim().lowercase().ifEmpty { DEFAULT_OWNER }

    internal fun initialize(onLoaded: (PersistedConversationSnapshot) -> Unit) {
        scope.launch {
            try {
                val snapshot = loadSnapshotSync()
                _storeState.value = ConversationStoreState.Ready
                onLoaded(snapshot)
            } catch (e: Exception) {
                _storeState.value = ConversationStoreState.Error(e.message ?: "Chat load failed")
            }
        }
    }

    internal fun reload(onLoaded: (PersistedConversationSnapshot) -> Unit) = initialize(onLoaded)

    internal fun loadSnapshotSync(owner: String = ownerKey()): PersistedConversationSnapshot = synchronized(lock) {
        val db = requireDbLocked()
        val messagesByConv = LinkedHashMap<String, MutableList<ChatMessage>>()
        val readIds = HashSet<String>()
        val seqById = HashMap<String, Long>()
        val receivedById = HashMap<String, Long>()
        val unreadCounts = HashMap<String, Int>()
        val displayNames = HashMap<String, String>()

        db.rawQuery(
            "SELECT conversation_id, display_name, unread_count FROM chat_conversations WHERE owner_pubkey = ?",
            arrayOf(owner)
        ).use { c ->
            while (c.moveToNext()) {
                val convId = c.getString(0)
                val name = c.getString(1)
                val unread = c.getInt(2)
                if (!name.isNullOrBlank()) displayNames[convId] = name
                if (unread > 0) unreadCounts[convId] = unread
            }
        }

        var rowCount = 0
        var decryptFailures = 0
        db.rawQuery(
            "SELECT conversation_id, message_id, payload_ciphertext, arrival_seq, received_at_ms, is_read " +
                "FROM chat_messages WHERE owner_pubkey = ? ORDER BY arrival_seq ASC, received_at_ms ASC",
            arrayOf(owner)
        ).use { c ->
            while (c.moveToNext()) {
                rowCount++
                val convId = c.getString(0)
                val msgId = c.getString(1)
                val ct = c.getBlob(2)
                val seq = c.getLong(3)
                val recvAt = c.getLong(4)
                val isRead = c.getInt(5) != 0

                val aad = buildRowAad(owner, convId, msgId)
                val plain = try {
                    cipher.decrypt(ct, aad)
                } catch (_: Exception) {
                    decryptFailures++
                    continue
                }
                val msg = deserializeMessage(plain) ?: continue
                if (msg.id != msgId) continue
                messagesByConv.getOrPut(convId) { ArrayList() }.add(msg)
                seqById[msgId] = seq
                receivedById[msgId] = recvAt
                if (isRead) readIds.add(msgId)
            }
        }

        if (rowCount > 0 && decryptFailures == rowCount) {
            dekUnavailable = true
            _storeState.value = ConversationStoreState.Error("Chat encryption key unavailable")
            throw GeneralSecurityException("Chat encryption key unavailable ($decryptFailures/$rowCount rows failed)")
        }

        _storeState.value = ConversationStoreState.Ready
        PersistedConversationSnapshot(
            messagesByConversation = messagesByConv,
            unreadCounts = unreadCounts,
            displayNames = displayNames,
            readMessageIds = readIds,
            arrivalSequences = seqById,
            receivedAtByMessageId = receivedById
        )
    }

    internal suspend fun loadConversationAndWait(
        conversationId: String,
        owner: String = ownerKey()
    ): PersistedConversationSnapshot? = withContext(dispatcher) {
        try {
            synchronized(lock) {
                val db = requireDbLocked()
                val list = ArrayList<ChatMessage>()
                val readIds = HashSet<String>()
                val seqById = HashMap<String, Long>()
                val recvById = HashMap<String, Long>()
                db.rawQuery(
                    "SELECT message_id, payload_ciphertext, arrival_seq, received_at_ms, is_read " +
                        "FROM chat_messages WHERE owner_pubkey = ? AND conversation_id = ? ORDER BY arrival_seq ASC, received_at_ms ASC",
                    arrayOf(owner, conversationId)
                ).use { c ->
                    while (c.moveToNext()) {
                        val msgId = c.getString(0)
                        val ct = c.getBlob(1)
                        val seq = c.getLong(2)
                        val recvAt = c.getLong(3)
                        val isRead = c.getInt(4) != 0
                        val plain = try {
                            cipher.decrypt(ct, buildRowAad(owner, conversationId, msgId))
                        } catch (_: Exception) {
                            continue
                        }
                        val msg = deserializeMessage(plain) ?: continue
                        if (msg.id != msgId) continue
                        list.add(msg)
                        seqById[msgId] = seq
                        recvById[msgId] = recvAt
                        if (isRead) readIds.add(msgId)
                    }
                }
                PersistedConversationSnapshot(
                    messagesByConversation = if (list.isEmpty()) emptyMap() else mapOf(conversationId to list),
                    readMessageIds = readIds,
                    arrivalSequences = seqById,
                    receivedAtByMessageId = recvById
                )
            }
        } catch (e: Exception) {
            _storeState.value = ConversationStoreState.Error(e.message ?: "Conversation load failed")
            null
        }
    }

    fun insertMessageIfAbsent(
        conversationId: String,
        message: ChatMessage,
        arrivalSeq: Long,
        receivedAtMs: Long = System.currentTimeMillis(),
        isRead: Boolean = false,
        displayName: String? = null,
        incrementUnread: Boolean = false,
        owner: String = ownerKey(),
        onInserted: () -> Unit = {}
    ): MessageInsertStatus = synchronized(lock) {
        if (conversationId.isBlank() || message.id.isBlank()) return@synchronized MessageInsertStatus.FAILED
        try {
            val db = requireDbLocked()
            val plaintext = serializeMessage(message)
            val ct = cipher.encrypt(plaintext, buildRowAad(owner, conversationId, message.id))
            db.beginTransaction()
            try {
                if (isMessageDeletedLocked(db, owner, message.id)) {
                    return@synchronized MessageInsertStatus.ALREADY_EXISTS
                }
                val cv = ContentValues().apply {
                    put("owner_pubkey", owner)
                    put("conversation_id", conversationId)
                    put("message_id", message.id)
                    put("payload_ciphertext", ct)
                    put("arrival_seq", arrivalSeq)
                    put("received_at_ms", receivedAtMs)
                    put("is_read", if (isRead) 1 else 0)
                }
                val rowId = db.insertWithOnConflict("chat_messages", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                if (rowId == -1L) {
                    return@synchronized MessageInsertStatus.ALREADY_EXISTS
                }

                val existingUnread = db.rawQuery(
                    "SELECT unread_count FROM chat_conversations WHERE owner_pubkey = ? AND conversation_id = ? LIMIT 1",
                    arrayOf(owner, conversationId)
                ).use { c -> if (c.moveToFirst()) c.getInt(0).coerceAtLeast(0) else null }

                val nextUnread = when {
                    incrementUnread -> (existingUnread ?: 0) + 1
                    existingUnread != null -> existingUnread
                    else -> 0
                }
                val meta = ContentValues().apply {
                    put("owner_pubkey", owner)
                    put("conversation_id", conversationId)
                    if (!displayName.isNullOrBlank()) put("display_name", displayName)
                    put("unread_count", nextUnread)
                    put("updated_at_ms", receivedAtMs)
                }
                if (existingUnread != null) {
                    db.update(
                        "chat_conversations",
                        meta,
                        "owner_pubkey = ? AND conversation_id = ?",
                        arrayOf(owner, conversationId)
                    )
                } else {
                    db.insertWithOnConflict("chat_conversations", null, meta, SQLiteDatabase.CONFLICT_REPLACE)
                }

                evictOverflowLocked(db, owner, conversationId)
                db.setTransactionSuccessful()
                onInserted()
                _storeState.value = ConversationStoreState.Ready
                MessageInsertStatus.INSERTED
            } finally {
                db.endTransaction()
            }
        } catch (e: SQLiteDatabaseCorruptException) {
            corrupt = true
            _storeState.value = ConversationStoreState.Error("Chat database corrupted")
            MessageInsertStatus.FAILED
        } catch (e: Exception) {
            Log.e(TAG, "insertMessageIfAbsent failed: ${e.javaClass.simpleName}")
            MessageInsertStatus.FAILED
        }
    }

    private fun evictOverflowLocked(db: SQLiteDatabase, owner: String, conversationId: String) {
        db.execSQL(
            """
            DELETE FROM chat_messages
            WHERE owner_pubkey = ? AND conversation_id = ?
              AND message_id NOT IN (
                SELECT message_id FROM chat_messages
                WHERE owner_pubkey = ? AND conversation_id = ?
                ORDER BY arrival_seq DESC, received_at_ms DESC
                LIMIT $MAX_MESSAGES_PER_CONVERSATION
              )
            """.trimIndent(),
            arrayOf(owner, conversationId, owner, conversationId)
        )

        db.execSQL(
            """
            DELETE FROM chat_messages
            WHERE owner_pubkey = ?
              AND rowid NOT IN (
                SELECT rowid FROM chat_messages
                WHERE owner_pubkey = ?
                ORDER BY arrival_seq DESC, received_at_ms DESC
                LIMIT $MAX_TOTAL_MESSAGES
              )
            """.trimIndent(),
            arrayOf(owner, owner)
        )
    }

    fun upsertMessage(
        conversationId: String,
        message: ChatMessage,
        arrivalSeq: Long,
        receivedAtMs: Long = System.currentTimeMillis(),
        isRead: Boolean = false,
        displayName: String? = null,
        unreadCount: Int? = null,
        owner: String = ownerKey()
    ): Boolean = synchronized(lock) {
        if (conversationId.isBlank() || message.id.isBlank()) return@synchronized false
        try {
            val db = requireDbLocked()
            if (isMessageDeletedLocked(db, owner, message.id)) {
                return@synchronized false
            }
            val plaintext = serializeMessage(message)
            val ct = cipher.encrypt(plaintext, buildRowAad(owner, conversationId, message.id))
            db.beginTransaction()
            try {
                val cv = ContentValues().apply {
                    put("owner_pubkey", owner)
                    put("conversation_id", conversationId)
                    put("message_id", message.id)
                    put("payload_ciphertext", ct)
                    put("arrival_seq", arrivalSeq)
                    put("received_at_ms", receivedAtMs)
                    put("is_read", if (isRead) 1 else 0)
                }
                db.insertWithOnConflict("chat_messages", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

                val meta = ContentValues().apply {
                    put("owner_pubkey", owner)
                    put("conversation_id", conversationId)
                    if (!displayName.isNullOrBlank()) put("display_name", displayName)
                    if (unreadCount != null) put("unread_count", unreadCount.coerceAtLeast(0))
                    put("updated_at_ms", receivedAtMs)
                }
                val updated = db.update(
                    "chat_conversations",
                    meta,
                    "owner_pubkey = ? AND conversation_id = ?",
                    arrayOf(owner, conversationId)
                )
                if (updated == 0) {
                    if (unreadCount == null) meta.put("unread_count", 0)
                    db.insertWithOnConflict("chat_conversations", null, meta, SQLiteDatabase.CONFLICT_REPLACE)
                }

                db.execSQL(
                    """
                    DELETE FROM chat_messages
                    WHERE owner_pubkey = ? AND conversation_id = ?
                      AND message_id NOT IN (
                        SELECT message_id FROM chat_messages
                        WHERE owner_pubkey = ? AND conversation_id = ?
                        ORDER BY arrival_seq DESC, received_at_ms DESC
                        LIMIT $MAX_MESSAGES_PER_CONVERSATION
                      )
                    """.trimIndent(),
                    arrayOf(owner, conversationId, owner, conversationId)
                )

                db.execSQL(
                    """
                    DELETE FROM chat_messages
                    WHERE owner_pubkey = ?
                      AND rowid NOT IN (
                        SELECT rowid FROM chat_messages
                        WHERE owner_pubkey = ?
                        ORDER BY arrival_seq DESC, received_at_ms DESC
                        LIMIT $MAX_TOTAL_MESSAGES
                      )
                    """.trimIndent(),
                    arrayOf(owner, owner)
                )

                db.setTransactionSuccessful()
                _storeState.value = ConversationStoreState.Ready
                true
            } finally {
                db.endTransaction()
            }
        } catch (e: SQLiteDatabaseCorruptException) {
            corrupt = true
            _storeState.value = ConversationStoreState.Error("Chat database corrupted")
            false
        } catch (e: Exception) {
            Log.e(TAG, "upsertMessage failed: ${e.javaClass.simpleName}")
            false
        }
    }

    fun updateDeliveryStatus(
        conversationId: String,
        messageId: String,
        status: DeliveryStatus,
        owner: String = ownerKey(),
        shouldContinue: () -> Boolean = { true }
    ): Boolean = synchronized(lock) {
        if (!shouldContinue()) return@synchronized false
        if (conversationId.isBlank() || messageId.isBlank()) return@synchronized false
        try {
            val db = requireDbLocked()
            val aad = buildRowAad(owner, conversationId, messageId)
            var currentMsg: ChatMessage? = null
            var arrivalSeq = 0L
            var receivedAt = 0L
            var isRead = 0
            db.rawQuery(
                "SELECT payload_ciphertext, arrival_seq, received_at_ms, is_read FROM chat_messages " +
                    "WHERE owner_pubkey = ? AND conversation_id = ? AND message_id = ?",
                arrayOf(owner, conversationId, messageId)
            ).use { c ->
                if (!c.moveToFirst()) return@synchronized false
                val ct = c.getBlob(0)
                arrivalSeq = c.getLong(1)
                receivedAt = c.getLong(2)
                isRead = c.getInt(3)
                val plain = cipher.decrypt(ct, aad)
                currentMsg = deserializeMessage(plain)
            }
            val msg = currentMsg ?: return@synchronized false
            if (msg.id != messageId) return@synchronized false
            val updatedMsg = msg.copy(deliveryStatus = status)
            val newCt = cipher.encrypt(serializeMessage(updatedMsg), aad)
            val cv = ContentValues().apply {
                put("payload_ciphertext", newCt)
                if (status is DeliveryStatus.Read) put("is_read", 1)
                put("arrival_seq", arrivalSeq)
                put("received_at_ms", receivedAt)
                if (status !is DeliveryStatus.Read) put("is_read", isRead)
            }
            db.update(
                "chat_messages",
                cv,
                "owner_pubkey = ? AND conversation_id = ? AND message_id = ?",
                arrayOf(owner, conversationId, messageId)
            ) > 0
        } catch (e: SQLiteDatabaseCorruptException) {
            corrupt = true
            _storeState.value = ConversationStoreState.Error("Chat database corrupted")
            false
        } catch (_: Exception) {
            false
        }
    }

    fun markMessageRead(
        conversationId: String,
        messageId: String,
        owner: String = ownerKey(),
        shouldContinue: () -> Boolean = { true }
    ): Boolean = synchronized(lock) {
        if (!shouldContinue()) return@synchronized false
        try {
            val db = requireDbLocked()
            val cv = ContentValues().apply { put("is_read", 1) }
            db.update(
                "chat_messages",
                cv,
                "owner_pubkey = ? AND conversation_id = ? AND message_id = ?",
                arrayOf(owner, conversationId, messageId)
            ) > 0
        } catch (e: SQLiteDatabaseCorruptException) {
            corrupt = true
            _storeState.value = ConversationStoreState.Error("Chat database corrupted")
            false
        } catch (_: Exception) {
            false
        }
    }

    fun setUnreadCount(
        conversationId: String,
        count: Int,
        owner: String = ownerKey(),
        shouldContinue: () -> Boolean = { true }
    ): Boolean = synchronized(lock) {
        if (!shouldContinue() || conversationId.isBlank()) return@synchronized false
        try {
            val db = requireDbLocked()
            val clamped = count.coerceAtLeast(0)
            db.beginTransaction()
            try {
                val cv = ContentValues().apply {
                    put("owner_pubkey", owner)
                    put("conversation_id", conversationId)
                    put("unread_count", clamped)
                    put("updated_at_ms", System.currentTimeMillis())
                }
                val updated = db.update(
                    "chat_conversations",
                    cv,
                    "owner_pubkey = ? AND conversation_id = ?",
                    arrayOf(owner, conversationId)
                )
                if (updated == 0) {
                    db.insertWithOnConflict("chat_conversations", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
                if (clamped == 0) {
                    val readCv = ContentValues().apply { put("is_read", 1) }
                    db.update(
                        "chat_messages",
                        readCv,
                        "owner_pubkey = ? AND conversation_id = ? AND is_read = 0",
                        arrayOf(owner, conversationId)
                    )
                }
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun deleteConversations(
        conversationIds: Collection<String>,
        owner: String = ownerKey(),
        shouldContinue: () -> Boolean = { true }
    ): Boolean = synchronized(lock) {
        if (!shouldContinue()) return@synchronized false
        val ids = conversationIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (ids.isEmpty()) return@synchronized true
        try {
            val db = requireDbLocked()
            val nowMs = System.currentTimeMillis()
            val placeholders = ids.joinToString(",") { "?" }
            db.beginTransaction()
            try {
                val tombstoneArgs = Array<Any>(ids.size + 2) { idx ->
                    when (idx) {
                        0 -> nowMs
                        1 -> owner
                        else -> ids[idx - 2]
                    }
                }
                db.execSQL(
                    """
                    INSERT OR REPLACE INTO chat_deleted_messages (owner_pubkey, message_id, deleted_at_ms)
                    SELECT owner_pubkey, message_id, ? FROM chat_messages
                    WHERE owner_pubkey = ? AND conversation_id IN ($placeholders)
                    """.trimIndent(),
                    tombstoneArgs
                )
                pruneDeletedTombstonesLocked(db, owner)
                val delArgs = (listOf(owner) + ids).toTypedArray()
                db.delete("chat_messages", "owner_pubkey = ? AND conversation_id IN ($placeholders)", delArgs)
                db.delete("chat_conversations", "owner_pubkey = ? AND conversation_id IN ($placeholders)", delArgs)
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun deleteConversation(
        conversationId: String,
        owner: String = ownerKey(),
        shouldContinue: () -> Boolean = { true }
    ): Boolean = deleteConversations(listOf(conversationId), owner = owner, shouldContinue = shouldContinue)

    fun deleteMessageAcrossAliases(
        conversationIds: Collection<String>,
        messageId: String,
        owner: String = ownerKey(),
        shouldContinue: () -> Boolean = { true }
    ): Boolean = synchronized(lock) {
        if (!shouldContinue() || messageId.isBlank()) return@synchronized false
        val ids = conversationIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        try {
            val db = requireDbLocked()
            val nowMs = System.currentTimeMillis()
            db.beginTransaction()
            try {
                val deleted = if (ids.isNotEmpty()) {
                    val placeholders = ids.joinToString(",") { "?" }
                    val args = (listOf(owner, messageId) + ids).toTypedArray()
                    db.delete(
                        "chat_messages",
                        "owner_pubkey = ? AND message_id = ? AND conversation_id IN ($placeholders)",
                        args
                    ) > 0
                } else {
                    db.delete(
                        "chat_messages",
                        "owner_pubkey = ? AND message_id = ?",
                        arrayOf(owner, messageId)
                    ) > 0
                }
                val tombstone = ContentValues().apply {
                    put("owner_pubkey", owner)
                    put("message_id", messageId)
                    put("deleted_at_ms", nowMs)
                }
                db.insertWithOnConflict("chat_deleted_messages", null, tombstone, SQLiteDatabase.CONFLICT_REPLACE)
                pruneDeletedTombstonesLocked(db, owner)
                db.setTransactionSuccessful()
                deleted
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun deleteMessage(
        conversationId: String,
        messageId: String,
        owner: String = ownerKey(),
        shouldContinue: () -> Boolean = { true }
    ): Boolean = synchronized(lock) {
        if (!shouldContinue()) return@synchronized false
        try {
            val db = requireDbLocked()
            val nowMs = System.currentTimeMillis()
            db.beginTransaction()
            try {
                val deleted = db.delete(
                    "chat_messages",
                    "owner_pubkey = ? AND conversation_id = ? AND message_id = ?",
                    arrayOf(owner, conversationId, messageId)
                ) > 0
                if (deleted) {
                    val tombstone = ContentValues().apply {
                        put("owner_pubkey", owner)
                        put("message_id", messageId)
                        put("deleted_at_ms", nowMs)
                    }
                    db.insertWithOnConflict("chat_deleted_messages", null, tombstone, SQLiteDatabase.CONFLICT_REPLACE)
                    pruneDeletedTombstonesLocked(db, owner)
                }
                db.setTransactionSuccessful()
                deleted
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun restoreConversation(
        conversationId: String,
        messages: List<ChatMessage>,
        arrivalSeqs: Map<String, Long>,
        displayName: String? = null,
        unreadCount: Int = 0,
        owner: String = ownerKey(),
        shouldContinue: () -> Boolean = { true }
    ): Boolean = synchronized(lock) {
        if (!shouldContinue() || conversationId.isBlank()) return@synchronized false
        try {
            val db = requireDbLocked()
            val nowMs = System.currentTimeMillis()
            val encryptedRows = messages.map { msg ->
                val ct = cipher.encrypt(serializeMessage(msg), buildRowAad(owner, conversationId, msg.id))
                msg to ct
            }
            db.beginTransaction()
            try {
                if (!shouldContinue()) return@synchronized false
                for ((msg, ct) in encryptedRows) {
                    db.delete(
                        "chat_deleted_messages",
                        "owner_pubkey = ? AND message_id = ?",
                        arrayOf(owner, msg.id)
                    )
                    val cv = ContentValues().apply {
                        put("owner_pubkey", owner)
                        put("conversation_id", conversationId)
                        put("message_id", msg.id)
                        put("payload_ciphertext", ct)
                        put("arrival_seq", arrivalSeqs[msg.id] ?: 0L)
                        put("received_at_ms", nowMs)
                        put("is_read", if (unreadCount == 0) 1 else 0)
                    }
                    db.insertWithOnConflict("chat_messages", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
                val meta = ContentValues().apply {
                    put("owner_pubkey", owner)
                    put("conversation_id", conversationId)
                    if (!displayName.isNullOrBlank()) put("display_name", displayName)
                    put("unread_count", unreadCount.coerceAtLeast(0))
                    put("updated_at_ms", nowMs)
                }
                val updated = db.update(
                    "chat_conversations",
                    meta,
                    "owner_pubkey = ? AND conversation_id = ?",
                    arrayOf(owner, conversationId)
                )
                if (updated == 0) {
                    db.insertWithOnConflict("chat_conversations", null, meta, SQLiteDatabase.CONFLICT_REPLACE)
                }
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun recordDeletedTombstones(
        messageIds: Collection<String>,
        owner: String = ownerKey()
    ): Boolean = synchronized(lock) {
        val ids = messageIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (ids.isEmpty() || owner.isBlank()) return@synchronized true
        try {
            val db = requireDbLocked()
            val nowMs = System.currentTimeMillis()
            db.beginTransaction()
            try {
                for (id in ids) {
                    val cv = ContentValues().apply {
                        put("owner_pubkey", owner)
                        put("message_id", id)
                        put("deleted_at_ms", nowMs)
                    }
                    db.insertWithOnConflict("chat_deleted_messages", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
                pruneDeletedTombstonesLocked(db, owner)
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun clearDeletedTombstones(
        messageIds: Collection<String>,
        owner: String = ownerKey()
    ): Boolean = synchronized(lock) {
        if (messageIds.isEmpty()) return@synchronized true
        try {
            val db = requireDbLocked()
            db.beginTransaction()
            try {
                for (id in messageIds) {
                    if (id.isNotBlank()) {
                        db.delete(
                            "chat_deleted_messages",
                            "owner_pubkey = ? AND message_id = ?",
                            arrayOf(owner, id)
                        )
                    }
                }
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun isMessageDeleted(messageId: String, owner: String = ownerKey()): Boolean = synchronized(lock) {
        if (messageId.isBlank()) return@synchronized false
        try {
            isMessageDeletedLocked(requireDbLocked(), owner, messageId)
        } catch (_: Exception) {
            false
        }
    }

    private fun isMessageDeletedLocked(db: SQLiteDatabase, owner: String, messageId: String): Boolean {
        db.rawQuery(
            "SELECT 1 FROM chat_deleted_messages WHERE owner_pubkey = ? AND message_id = ? LIMIT 1",
            arrayOf(owner, messageId)
        ).use { c ->
            return c.moveToFirst()
        }
    }

    private fun pruneDeletedTombstonesLocked(db: SQLiteDatabase, owner: String) {
        val count = db.rawQuery(
            "SELECT COUNT(*) FROM chat_deleted_messages WHERE owner_pubkey = ?",
            arrayOf(owner)
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        val excess = count - MAX_DELETED_TOMBSTONES
        if (excess > 0) {
            db.execSQL(
                """
                DELETE FROM chat_deleted_messages
                WHERE rowid IN (
                    SELECT rowid FROM chat_deleted_messages
                    WHERE owner_pubkey = ?
                    ORDER BY deleted_at_ms ASC, rowid ASC
                    LIMIT ?
                )
                """.trimIndent(),
                arrayOf<Any>(owner, excess)
            )
        }
    }

    fun clearOtherOwners(preserveOwnerPubkey: String): Boolean = synchronized(lock) {
        val normPreserve = preserveOwnerPubkey.trim().lowercase()
        if (normPreserve.isEmpty()) return@synchronized wipe()
        val dbFile = appContext.getDatabasePath(databaseName)
        if (!dbFile.exists()) return@synchronized wipe()
        val remainingRows = try {
            val db = requireDbLocked()
            db.beginTransaction()
            try {
                db.delete("chat_messages", "owner_pubkey != ?", arrayOf(normPreserve))
                db.delete("chat_conversations", "owner_pubkey != ?", arrayOf(normPreserve))
                db.delete("chat_deleted_messages", "owner_pubkey != ?", arrayOf(normPreserve))
                val msgCount = db.rawQuery(
                    "SELECT COUNT(*) FROM chat_messages WHERE owner_pubkey = ?",
                    arrayOf(normPreserve)
                ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
                val convCount = db.rawQuery(
                    "SELECT COUNT(*) FROM chat_conversations WHERE owner_pubkey = ?",
                    arrayOf(normPreserve)
                ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
                val tombCount = db.rawQuery(
                    "SELECT COUNT(*) FROM chat_deleted_messages WHERE owner_pubkey = ?",
                    arrayOf(normPreserve)
                ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
                db.setTransactionSuccessful()
                msgCount + convCount + tombCount
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {
            return@synchronized wipe()
        }
        if (remainingRows <= 0) {
            wipe()
        } else {
            runCatching {
                requireDbLocked().rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            }
            true
        }
    }

    fun wipe(): Boolean = synchronized(lock) {
        runCatching { helper?.close() }
        helper = null
        val dbFile = appContext.getDatabasePath(databaseName)
        var filesDeleted = true
        listOf(
            dbFile,
            File("${dbFile.path}-wal"),
            File("${dbFile.path}-shm"),
            File("${dbFile.path}-journal")
        ).forEach { f ->
            if (f.exists() && !f.delete() && f.exists()) {
                filesDeleted = false
            }
        }
        runCatching { appContext.deleteDatabase(databaseName) }
        val dekWiped = cipher.wipe()
        corrupt = false
        dekUnavailable = false
        _storeState.value = ConversationStoreState.Ready
        filesDeleted && dekWiped
    }

    fun clearAllAndWait(): Boolean = wipe()

    internal fun isCorrupt(): Boolean = corrupt

    internal fun closeForTest() = synchronized(lock) {
        runCatching { helper?.close() }
        helper = null
        corrupt = false
    }
}

class ChatListPreferences private constructor(context: Context) {
    companion object {
        private const val VAULT_NAME = "kyrn_chat_list_prefs"
        private const val KEY_PINNED = "pinned"
        private const val KEY_MUTED = "muted"
        private const val KEY_DRAFTS = "drafts"
        const val MAX_DRAFT_CHARS = 2_000
        const val MAX_DRAFTS = 40
        const val MAX_PINNED_OR_MUTED = 500
        private const val MAX_SERIALIZED_PREF_CHARS = 140_000

        @Volatile
        private var instance: ChatListPreferences? = null

        fun getInstance(context: Context): ChatListPreferences =
            instance ?: synchronized(this) {
                instance ?: ChatListPreferences(context.applicationContext).also { instance = it }
            }
    }

    private val appContext = context.applicationContext
    private val vault = KeyStoreVault(appContext, VAULT_NAME)
    private val lock = Any()

    private val _pinned = MutableStateFlow(loadSet(KEY_PINNED))
    val pinned: StateFlow<Set<String>> = _pinned.asStateFlow()

    private val _muted = MutableStateFlow(loadSet(KEY_MUTED))
    val muted: StateFlow<Set<String>> = _muted.asStateFlow()

    private val _drafts = MutableStateFlow(loadDrafts())
    val drafts: StateFlow<Map<String, String>> = _drafts.asStateFlow()

    private fun normalize(id: String): String = ContactStore.canonicalConversationId(id)

    fun togglePinned(conversationID: String) = synchronized(lock) {
        val key = normalize(conversationID)
        val next = LinkedHashSet(_pinned.value)
        if (!next.add(key)) {
            next.remove(key)
        } else {
            while (next.size > MAX_PINNED_OR_MUTED) {
                val it = next.iterator()
                if (it.hasNext()) { it.next(); it.remove() } else break
            }
        }
        _pinned.value = next
        saveSet(KEY_PINNED, next)
    }

    fun toggleMuted(conversationID: String) = synchronized(lock) {
        val key = normalize(conversationID)
        val next = LinkedHashSet(_muted.value)
        if (!next.add(key)) {
            next.remove(key)
        } else {
            while (next.size > MAX_PINNED_OR_MUTED) {
                val it = next.iterator()
                if (it.hasNext()) { it.next(); it.remove() } else break
            }
        }
        _muted.value = next
        saveSet(KEY_MUTED, next)
    }

    fun isMuted(conversationID: String): Boolean = normalize(conversationID) in _muted.value
    fun isPinned(conversationID: String): Boolean = normalize(conversationID) in _pinned.value
    fun draftFor(conversationID: String): String? = _drafts.value[normalize(conversationID)]

    fun setDraft(conversationID: String, text: String) = synchronized(lock) {
        val key = normalize(conversationID)
        val next = LinkedHashMap(_drafts.value)
        if (text.isBlank()) {
            next.remove(key)
        } else {
            next.remove(key)
            next[key] = text.take(MAX_DRAFT_CHARS)
            while (next.size > MAX_DRAFTS) {
                val eldest = next.keys.firstOrNull() ?: break
                next.remove(eldest)
            }
        }
        _drafts.value = next
        saveDrafts(next)
    }

    fun removeConversation(conversationID: String) = synchronized(lock) {
        val key = normalize(conversationID)
        if (key in _pinned.value) {
            val next = _pinned.value - key
            _pinned.value = next
            saveSet(KEY_PINNED, next)
        }
        if (key in _muted.value) {
            val next = _muted.value - key
            _muted.value = next
            saveSet(KEY_MUTED, next)
        }
        if (key in _drafts.value) {
            val next = _drafts.value - key
            _drafts.value = next
            saveDrafts(next)
        }
    }

    fun canonicalizeAliases() = synchronized(lock) {
        val p = _pinned.value.mapTo(LinkedHashSet(), ::normalize)
        val m = _muted.value.mapTo(LinkedHashSet(), ::normalize)
        val d = LinkedHashMap<String, String>()
        _drafts.value.forEach { (k, v) -> d[normalize(k)] = v }
        _pinned.value = p
        _muted.value = m
        _drafts.value = d
        saveSet(KEY_PINNED, p)
        saveSet(KEY_MUTED, m)
        saveDrafts(d)
    }

    fun clearInMemory() = synchronized(lock) {
        _pinned.value = emptySet()
        _muted.value = emptySet()
        _drafts.value = emptyMap()
    }

    fun clearAll(): Boolean = synchronized(lock) {
        clearInMemory()
        if (vault.wipe()) return@synchronized true
        val hasKeyStore = runCatching { KeyStore.getInstance("AndroidKeyStore"); true }.getOrDefault(false)
        if (!hasKeyStore) {
            val f = File(app.kyrn.identity.TinkFileSecretVault.defaultVaultDir(appContext), KeyStoreVault.backingVaultName(VAULT_NAME))
            return@synchronized !f.exists()
        }
        false
    }

    private fun loadSet(key: String): Set<String> = try {
        val raw = vault.get(key) ?: return emptySet()
        val arr = JsonParser.parseString(raw).asJsonArray
        arr.mapNotNull { runCatching { it.asString }.getOrNull()?.takeIf(String::isNotBlank) }.toSet()
    } catch (_: Exception) {
        emptySet()
    }

    private fun saveSet(key: String, values: Set<String>) {
        val arr = JsonArray()
        values.forEach { arr.add(it) }
        runCatching { vault.put(key, arr.toString()) }
    }

    private fun loadDrafts(): Map<String, String> = try {
        val raw = vault.get(KEY_DRAFTS) ?: return emptyMap()
        val obj = JsonParser.parseString(raw).asJsonObject
        val out = LinkedHashMap<String, String>()
        obj.entrySet().forEach { (k, v) ->
            if (out.size < MAX_DRAFTS) {
                runCatching { v.asString }.getOrNull()?.takeIf { it.isNotBlank() }?.let {
                    out[k] = it.take(MAX_DRAFT_CHARS)
                }
            }
        }
        out
    } catch (_: Exception) {
        emptyMap()
    }

    private fun saveDrafts(values: Map<String, String>) {
        val trimmed = LinkedHashMap(values)
        while (true) {
            val obj = JsonObject()
            trimmed.forEach { (k, v) -> obj.addProperty(k, v) }
            val json = obj.toString()
            if (json.length <= MAX_SERIALIZED_PREF_CHARS || trimmed.isEmpty()) {
                runCatching { vault.put(KEY_DRAFTS, json) }
                return
            }
            val eldest = trimmed.keys.firstOrNull() ?: return
            trimmed.remove(eldest)
        }
    }
}

class SeenMessageLedger private constructor(context: Context) {
    companion object {
        private const val VAULT_NAME = "kyrn_seen_messages"
        private const val KEY_PAYLOAD = "seen_v1"
        private const val MAX_IDS = 500

        @Volatile
        private var instance: SeenMessageLedger? = null

        fun getInstance(appContext: Context): SeenMessageLedger =
            instance ?: synchronized(this) {
                instance ?: SeenMessageLedger(appContext.applicationContext).also { instance = it }
            }
    }

    private val appContext = context.applicationContext
    private val vault = KeyStoreVault(appContext, VAULT_NAME)
    private val lock = Any()
    private val delivered = LinkedHashSet<String>()
    private val locallyRead = LinkedHashSet<String>()
    private val readReceiptsSent = LinkedHashSet<String>()

    init {
        load()
    }

    fun hasDelivered(id: String): Boolean = synchronized(lock) { id in delivered }
    fun hasBeenReadLocally(id: String): Boolean = synchronized(lock) { id in locallyRead }
    fun hasRead(id: String): Boolean = synchronized(lock) { id in readReceiptsSent }
    fun hasReadReceiptBeenSent(id: String): Boolean = hasRead(id)

    fun markDelivered(id: String) {
        if (id.isBlank()) return
        synchronized(lock) {
            if (addBounded(delivered, id)) persistLocked()
        }
    }

    fun markReadLocally(id: String) {
        if (id.isBlank()) return
        synchronized(lock) {
            if (addBounded(locallyRead, id)) persistLocked()
        }
    }

    fun markRead(id: String) {
        if (id.isBlank()) return
        synchronized(lock) {
            val a = addBounded(locallyRead, id)
            val b = addBounded(readReceiptsSent, id)
            if (a || b) persistLocked()
        }
    }

    fun markReadReceiptSent(id: String) {
        if (id.isBlank()) return
        synchronized(lock) {
            if (addBounded(readReceiptsSent, id)) persistLocked()
        }
    }

    fun remove(ids: Collection<String>) {
        if (ids.isEmpty()) return
        synchronized(lock) {
            var changed = false
            ids.forEach { id ->
                if (delivered.remove(id)) changed = true
                if (locallyRead.remove(id)) changed = true
                if (readReceiptsSent.remove(id)) changed = true
            }
            if (changed) persistLocked()
        }
    }

    fun clear(): Boolean = clearAll()

    fun clearAll(): Boolean = synchronized(lock) {
        delivered.clear()
        locallyRead.clear()
        readReceiptsSent.clear()
        if (vault.wipe()) return@synchronized true
        val hasKeyStore = runCatching { KeyStore.getInstance("AndroidKeyStore"); true }.getOrDefault(false)
        if (!hasKeyStore) {
            val f = File(app.kyrn.identity.TinkFileSecretVault.defaultVaultDir(appContext), KeyStoreVault.backingVaultName(VAULT_NAME))
            return@synchronized !f.exists()
        }
        false
    }

    private fun addBounded(set: LinkedHashSet<String>, id: String): Boolean {
        if (id in set) return false
        set.add(id)
        while (set.size > MAX_IDS) {
            val it = set.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            } else {
                break
            }
        }
        return true
    }

    private fun load() {
        synchronized(lock) {
            try {
                val raw = vault.get(KEY_PAYLOAD) ?: return
                val o = JsonParser.parseString(raw).asJsonObject
                o.getAsJsonArray("d")?.forEach { el ->
                    runCatching { el.asString }.getOrNull()?.takeIf(String::isNotBlank)?.let { addBounded(delivered, it) }
                }
                o.getAsJsonArray("r")?.forEach { el ->
                    runCatching { el.asString }.getOrNull()?.takeIf(String::isNotBlank)?.let { addBounded(locallyRead, it) }
                }
                o.getAsJsonArray("s")?.forEach { el ->
                    runCatching { el.asString }.getOrNull()?.takeIf(String::isNotBlank)?.let { addBounded(readReceiptsSent, it) }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun persistLocked() {
        val o = JsonObject()
        fun arr(set: Set<String>) = JsonArray().apply { set.forEach { add(it) } }
        o.add("d", arr(delivered))
        o.add("r", arr(locallyRead))
        o.add("s", arr(readReceiptsSent))
        runCatching { vault.put(KEY_PAYLOAD, o.toString()) }
    }
}

object MessageArrivalOrder {
    private val lock = Any()
    private var nextSeq = 1L
    private val seqById = LinkedHashMap<String, Long>()
    private val recvAtById = LinkedHashMap<String, Long>()

    private fun trimLocked() {
        while (seqById.size > ChatStore.MAX_TOTAL_MESSAGES) {
            val eldest = seqById.keys.firstOrNull() ?: break
            seqById.remove(eldest)
            recvAtById.remove(eldest)
        }
    }

    fun record(messageID: String, receivedAt: Long = System.currentTimeMillis()): Long = synchronized(lock) {
        seqById[messageID]?.let { return it }
        val seq = nextSeq++
        seqById[messageID] = seq
        recvAtById[messageID] = receivedAt
        trimLocked()
        seq
    }

    fun restore(persistedSequences: Map<String, Long>, persistedReceivedAt: Map<String, Long>) = synchronized(lock) {
        persistedSequences.forEach { (id, seq) ->
            val current = seqById[id]
            if (current == null || seq < current) seqById[id] = seq
            if (seq >= nextSeq) nextSeq = seq + 1L
        }
        persistedReceivedAt.forEach { (id, ts) ->
            recvAtById.putIfAbsent(id, ts)
        }
        trimLocked()
    }

    fun sequenceOf(messageID: String): Long? = synchronized(lock) { seqById[messageID] }
    fun receivedAtOf(messageID: String): Long? = synchronized(lock) { recvAtById[messageID] }

    fun order(messages: List<ChatMessage>): List<ChatMessage> = synchronized(lock) {
        messages.sortedWith(
            compareBy<ChatMessage>(
                { it.timestamp.time },
                { seqById[it.id] ?: Long.MAX_VALUE },
                { it.id }
            )
        )
    }

    fun clear() = synchronized(lock) {
        nextSeq = 1L
        seqById.clear()
        recvAtById.clear()
    }
}

object ConversationAliasUnifier {
    fun resolveCanonicalPeerID(
        selectedPeerID: String,
        connectedPeers: List<String>,
        meshNoiseKeyForPeer: (String) -> ByteArray? = { null },
        nostrPubHexForAlias: (String) -> String?,
        findNoiseKeyForNostr: (String) -> ByteArray?
    ): String {
        val peer = selectedPeerID.trim()
        if (peer.startsWith("nostr_")) {
            val pubHex = nostrPubHexForAlias(peer)
            if (pubHex != null) {
                val noiseKey = findNoiseKeyForNostr(pubHex)
                if (noiseKey != null) {
                    val noiseHex = ContactStore.noiseKeyHex(noiseKey)
                    val meshPeer = connectedPeers.firstOrNull { pid ->
                        pid.equals(ContactStore.peerIdForNoiseKey(noiseKey), ignoreCase = true) ||
                            pid.equals(noiseHex, ignoreCase = true) ||
                            meshNoiseKeyForPeer(pid)?.contentEquals(noiseKey) == true
                    }
                    if (meshPeer != null) return meshPeer
                }
            }
        } else if (ContactStore.isNoiseKeyHex(peer)) {
            val noiseKey = ContactStore.bytesFromHex(peer) ?: return peer
            val meshPeer = connectedPeers.firstOrNull { pid ->
                pid.equals(ContactStore.peerIdForNoiseKey(noiseKey), ignoreCase = true) ||
                    meshNoiseKeyForPeer(pid)?.contentEquals(noiseKey) == true
            }
            if (meshPeer != null) return meshPeer
        }
        return peer
    }

    fun unifyChatsIntoPeer(
        targetPeerID: String,
        keysToMerge: Collection<String>
    ) {
        val targetConversationID = ContactStore.canonicalConversationId(targetPeerID)
        val mergeKeys = (keysToMerge + targetPeerID)
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != targetConversationID }
            .distinct()
        if (mergeKeys.isEmpty()) return

        val currentChats = ChatStateHub.privateMessages.value.toMutableMap()
        val targetList = currentChats[targetConversationID]?.toMutableList() ?: mutableListOf()
        val existingIds = targetList.mapTo(HashSet()) { it.id }
        var didMerge = false

        mergeKeys.forEach { key ->
            val list = currentChats.remove(key) ?: return@forEach
            list.forEach { msg ->
                if (existingIds.add(msg.id)) targetList.add(msg)
            }
            didMerge = true
        }
        if (!didMerge) return

        currentChats[targetConversationID] = MessageArrivalOrder.order(targetList)
        ChatStateHub.replacePrivateChats(currentChats)
        if (ChatStateHub.selectedPrivateChatPeer.value in mergeKeys) {
            ChatStateHub.setSelectedPrivateChatPeer(targetConversationID)
        }
    }
}

class PeerConversationReconciler(
    private val onReconcile: (PeerAliases) -> Unit
) {
    data class PeerAliases(
        val peerID: String,
        val canonicalConversationID: String = ContactStore.canonicalConversationId(peerID),
        val aliases: Set<String> = emptySet()
    )

    private val previous = HashMap<String, PeerAliases>()

    fun reconcile(peers: List<PeerAliases>) {
        val current = peers.associateBy { it.peerID }
        val changed = current.values.filter { previous[it.peerID] != it }
        previous.clear()
        previous.putAll(current)
        changed.forEach(onReconcile)
    }

    fun clear() = previous.clear()
}

object MessageAdmission {
    fun admitToAppState(message: ChatMessage): Boolean = try {
        val ch = message.channel
        when {
            message.isPrivate -> {
                val peerID = message.senderPeerID?.takeIf(String::isNotBlank)
                if (peerID != null) ChatStateHub.addPrivateMessageDurably(peerID, message) else false
            }
            !ch.isNullOrBlank() -> {
                ChatStateHub.addChannelMessage(ch, message)
                true
            }
            else -> {
                ChatStateHub.addPublicMessage(message)
                true
            }
        }
    } catch (_: Exception) {
        false
    }
}
