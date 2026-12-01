package com.bitchat.android.circles

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/**
 * Dedicated SQLite persistence for Private E2E Circles (`circles.db`).
 * Strictly scoped by lowercase 64-hex `owner_pubkey` (fail-closed on blank/invalid owner).
 * Enforces hard DoS bounds: max 50 active Circles per owner and max 200 messages per Circle.
 */
class CircleDatabase private constructor(
    context: Context,
    databaseName: String = DATABASE_NAME
) : SQLiteOpenHelper(context.applicationContext, databaseName, null, DATABASE_VERSION) {

    companion object {
        const val DATABASE_NAME = "circles.db"
        private const val DATABASE_VERSION = 2

        private const val TABLE_CIRCLES = "circles"
        private const val TABLE_MESSAGES = "circle_messages"
        private const val TABLE_DELETED_MESSAGES = "circle_deleted_messages"

        @Volatile
        private var instance: CircleDatabase? = null

        fun getInstance(context: Context): CircleDatabase =
            instance ?: synchronized(this) {
                instance ?: CircleDatabase(context.applicationContext).also { instance = it }
            }

        internal fun createForTest(context: Context, databaseName: String): CircleDatabase =
            CircleDatabase(context.applicationContext, databaseName)

        internal fun resetInstanceForTests() {
            synchronized(this) {
                runCatching { instance?.close() }
                instance = null
            }
        }
    }

    private val lock = Any()
    private val gson = Gson()
    private val stringListType = object : TypeToken<List<String>>() {}.type

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_CIRCLES (
                owner_pubkey TEXT NOT NULL,
                circle_id TEXT NOT NULL,
                name TEXT NOT NULL,
                members_json TEXT NOT NULL,
                creator_pubkey TEXT NOT NULL,
                accepted INTEGER NOT NULL DEFAULT 1,
                muted INTEGER NOT NULL DEFAULT 0,
                unread_count INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                last_activity_at INTEGER NOT NULL,
                last_preview TEXT,
                left_circle INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (owner_pubkey, circle_id)
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX idx_circles_owner_activity ON $TABLE_CIRCLES (owner_pubkey, left_circle, accepted, last_activity_at DESC)"
        )
        db.execSQL(
            """
            CREATE TABLE $TABLE_MESSAGES (
                owner_pubkey TEXT NOT NULL,
                id TEXT NOT NULL,
                circle_id TEXT NOT NULL,
                sender_pubkey TEXT NOT NULL,
                content TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                reply_to_id TEXT,
                pending_delivery INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (owner_pubkey, id)
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX idx_circle_messages_owner_circle ON $TABLE_MESSAGES (owner_pubkey, circle_id, created_at DESC)"
        )
        createDeletedMessagesTable(db)
    }

    private fun createDeletedMessagesTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_DELETED_MESSAGES (
                owner_pubkey TEXT NOT NULL,
                message_id TEXT NOT NULL,
                deleted_at INTEGER NOT NULL,
                PRIMARY KEY (owner_pubkey, message_id)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createDeletedMessagesTable(db)
        }
    }

    private fun validOwner(ownerPubkey: String?): String? {
        val norm = ownerPubkey?.trim()?.lowercase() ?: return null
        return norm.takeIf { CircleProtocol.isValidHex64(it) }
    }

    /** Returns all active (not-left) Circles and invites for [ownerPubkey], newest activity first. */
    fun getCircles(ownerPubkey: String?): List<Circle> {
        val owner = validOwner(ownerPubkey) ?: return emptyList()
        synchronized(lock) {
            val result = mutableListOf<Circle>()
            readableDatabase.query(
                TABLE_CIRCLES,
                null,
                "owner_pubkey = ? AND left_circle = 0",
                arrayOf(owner),
                null,
                null,
                "last_activity_at DESC, created_at DESC"
            ).use { c ->
                while (c.moveToNext()) {
                    parseCircleRow(c)?.let(result::add)
                }
            }
            return result
        }
    }

    /** Returns one active (not-left) Circle for [ownerPubkey], or null. */
    fun getCircle(ownerPubkey: String?, circleId: String): Circle? {
        val owner = validOwner(ownerPubkey) ?: return null
        val normId = circleId.trim().lowercase()
        if (!CircleProtocol.isValidHex64(normId)) return null
        synchronized(lock) {
            readableDatabase.query(
                TABLE_CIRCLES,
                null,
                "owner_pubkey = ? AND circle_id = ? AND left_circle = 0",
                arrayOf(owner, normId),
                null,
                null,
                null
            ).use { c ->
                return if (c.moveToFirst()) parseCircleRow(c) else null
            }
        }
    }

    /** True when the owner previously left this Circle quietly. */
    fun isLeftCircle(ownerPubkey: String?, circleId: String): Boolean {
        val owner = validOwner(ownerPubkey) ?: return false
        val normId = circleId.trim().lowercase()
        if (!CircleProtocol.isValidHex64(normId)) return false
        synchronized(lock) {
            readableDatabase.query(
                TABLE_CIRCLES,
                arrayOf("left_circle"),
                "owner_pubkey = ? AND circle_id = ?",
                arrayOf(owner, normId),
                null,
                null,
                null
            ).use { c ->
                return c.moveToFirst() && c.getInt(0) != 0
            }
        }
    }

    /**
     * Inserts or updates a Circle for [circle.ownerPubkey], enforcing the per-owner cap of
     * [CircleProtocol.MAX_CIRCLES_PER_OWNER] active Circles.
     * Unaccepted stranger invites can never evict accepted Circles.
     */
    fun upsertCircle(circle: Circle, clearLeftFlag: Boolean = false): Boolean {
        val owner = validOwner(circle.ownerPubkey) ?: return false
        val normId = circle.circleId.trim().lowercase()
        if (!CircleProtocol.isValidHex64(normId)) return false
        val members = CircleProtocol.normalizePubkeys(circle.members)
        if (members.size !in CircleProtocol.MIN_PARTICIPANTS..CircleProtocol.MAX_PARTICIPANTS) return false
        if (owner !in members) return false
        val creator = circle.creatorPubkey.trim().lowercase()
        if (!CircleProtocol.isValidHex64(creator)) return false

        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                val existingActive = countActiveCircleById(db, owner, normId) > 0
                if (!existingActive) {
                    val activeCount = countActiveCircles(db, owner)
                    if (activeCount >= CircleProtocol.MAX_CIRCLES_PER_OWNER) {
                        val evictedId = findEvictionCandidate(db, owner, allowEvictAccepted = circle.accepted)
                            ?: return false
                        deleteCircleLocked(db, owner, evictedId)
                    }
                }

                val existingRow = hasAnyCircleRow(db, owner, normId)
                val safeName = CircleProtocol.normalizeSubject(circle.name).orEmpty()
                val cv = ContentValues().apply {
                    put("owner_pubkey", owner)
                    put("circle_id", normId)
                    put("name", safeName)
                    put("members_json", gson.toJson(members))
                    put("creator_pubkey", creator)
                    put("accepted", if (circle.accepted) 1 else 0)
                    put("muted", if (circle.muted) 1 else 0)
                    put("unread_count", circle.unreadCount.coerceAtLeast(0))
                    put("created_at", circle.createdAt)
                    put("last_activity_at", circle.lastActivityAt)
                    put("last_preview", circle.lastMessagePreview?.take(140))
                    if (clearLeftFlag || !existingRow) {
                        put("left_circle", 0)
                    }
                }
                if (existingRow) {
                    db.update(
                        TABLE_CIRCLES,
                        cv,
                        "owner_pubkey = ? AND circle_id = ?",
                        arrayOf(owner, normId)
                    )
                } else {
                    db.insertOrThrow(TABLE_CIRCLES, null, cv)
                }
                db.setTransactionSuccessful()
                return true
            } finally {
                db.endTransaction()
            }
        }
    }

    /**
     * Inserts a message idempotently (by `(owner_pubkey, id)`), updates Circle activity & unread count,
     * and prunes oldest messages beyond [CircleProtocol.MAX_MESSAGES_PER_CIRCLE].
     * Returns true if newly inserted, false if duplicate or rejected.
     */
    fun insertMessageIfAbsent(
        ownerPubkey: String?,
        message: CircleMessage,
        incrementUnread: Boolean
    ): Boolean {
        val owner = validOwner(ownerPubkey) ?: return false
        if (!owner.equals(message.ownerPubkey.trim(), ignoreCase = true)) return false
        val msgId = message.id.trim().lowercase()
        val circleId = message.circleId.trim().lowercase()
        val sender = message.senderPubkey.trim().lowercase()
        if (!CircleProtocol.isValidHex64(msgId) ||
            !CircleProtocol.isValidHex64(circleId) ||
            !CircleProtocol.isValidHex64(sender)
        ) {
            return false
        }
        val replyTo = message.replyToId?.trim()?.lowercase()?.takeIf { CircleProtocol.isValidHex64(it) && it != msgId }
        val cleanContent = message.content.trim()
        if (cleanContent.isEmpty() || cleanContent.length > CircleProtocol.MAX_CONTENT_CHARS) return false

        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                if (countActiveCircleById(db, owner, circleId) == 0) return false
                if (isMessageDeletedLocked(db, owner, msgId) ||
                    (replyTo != null && isMessageDeletedLocked(db, owner, replyTo))
                ) {
                    db.setTransactionSuccessful()
                    return false
                }

                val cv = ContentValues().apply {
                    put("owner_pubkey", owner)
                    put("id", msgId)
                    put("circle_id", circleId)
                    put("sender_pubkey", sender)
                    put("content", cleanContent)
                    put("created_at", message.createdAt)
                    put("reply_to_id", replyTo)
                    put("pending_delivery", if (message.pendingDelivery) 1 else 0)
                }
                val rowId = db.insertWithOnConflict(TABLE_MESSAGES, null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                if (rowId == -1L) {
                    db.setTransactionSuccessful()
                    return false
                }

                // Update Circle's activity metadata and unread count.
                var curLastActivity = 0
                var curUnread = 0
                var curPreview: String? = null
                db.query(
                    TABLE_CIRCLES,
                    arrayOf("last_activity_at", "unread_count", "last_preview"),
                    "owner_pubkey = ? AND circle_id = ?",
                    arrayOf(owner, circleId),
                    null,
                    null,
                    null
                ).use { c ->
                    if (c.moveToFirst()) {
                        curLastActivity = c.getInt(0)
                        curUnread = c.getInt(1)
                        curPreview = if (c.isNull(2)) null else c.getString(2)
                    }
                }

                val nextLastActivity = maxOf(curLastActivity, message.createdAt)
                val nextPreview = if (message.createdAt >= curLastActivity || curPreview == null) {
                    cleanContent.replace('\n', ' ').take(140)
                } else {
                    curPreview
                }
                val nextUnread = if (incrementUnread) curUnread + 1 else curUnread
                val updateCv = ContentValues().apply {
                    put("last_activity_at", nextLastActivity)
                    put("last_preview", nextPreview)
                    put("unread_count", nextUnread)
                }
                db.update(
                    TABLE_CIRCLES,
                    updateCv,
                    "owner_pubkey = ? AND circle_id = ?",
                    arrayOf(owner, circleId)
                )

                pruneMessagesLocked(db, owner, circleId)
                db.setTransactionSuccessful()
                return true
            } finally {
                db.endTransaction()
            }
        }
    }

    /** Returns all stored messages for `(ownerPubkey, circleId)`, newest first. */
    fun getMessages(ownerPubkey: String?, circleId: String): List<CircleMessage> {
        val owner = validOwner(ownerPubkey) ?: return emptyList()
        val normId = circleId.trim().lowercase()
        if (!CircleProtocol.isValidHex64(normId)) return emptyList()
        synchronized(lock) {
            val result = mutableListOf<CircleMessage>()
            readableDatabase.query(
                TABLE_MESSAGES,
                null,
                "owner_pubkey = ? AND circle_id = ?",
                arrayOf(owner, normId),
                null,
                null,
                "created_at DESC, id DESC"
            ).use { c ->
                while (c.moveToNext()) {
                    parseMessageRow(c)?.let(result::add)
                }
            }
            return result
        }
    }

    /** Returns all messages grouped by `circleId` for [ownerPubkey] (active Circles only). */
    fun getAllMessagesByCircle(ownerPubkey: String?): Map<String, List<CircleMessage>> {
        val owner = validOwner(ownerPubkey) ?: return emptyMap()
        synchronized(lock) {
            val activeIds = mutableSetOf<String>()
            readableDatabase.query(
                TABLE_CIRCLES,
                arrayOf("circle_id"),
                "owner_pubkey = ? AND left_circle = 0",
                arrayOf(owner),
                null,
                null,
                null
            ).use { c ->
                while (c.moveToNext()) activeIds.add(c.getString(0))
            }
            if (activeIds.isEmpty()) return emptyMap()

            val grouped = LinkedHashMap<String, MutableList<CircleMessage>>()
            readableDatabase.query(
                TABLE_MESSAGES,
                null,
                "owner_pubkey = ?",
                arrayOf(owner),
                null,
                null,
                "created_at DESC, id DESC"
            ).use { c ->
                while (c.moveToNext()) {
                    val msg = parseMessageRow(c) ?: continue
                    if (msg.circleId in activeIds) {
                        grouped.getOrPut(msg.circleId) { mutableListOf() }.add(msg)
                    }
                }
            }
            return grouped
        }
    }

    fun acceptInvite(ownerPubkey: String?, circleId: String): Boolean {
        val owner = validOwner(ownerPubkey) ?: return false
        val normId = circleId.trim().lowercase()
        if (!CircleProtocol.isValidHex64(normId)) return false
        synchronized(lock) {
            val cv = ContentValues().apply {
                put("accepted", 1)
                put("unread_count", 0)
            }
            return writableDatabase.update(
                TABLE_CIRCLES,
                cv,
                "owner_pubkey = ? AND circle_id = ? AND left_circle = 0",
                arrayOf(owner, normId)
            ) > 0
        }
    }

    fun deleteInvite(ownerPubkey: String?, circleId: String): Boolean {
        val owner = validOwner(ownerPubkey) ?: return false
        val normId = circleId.trim().lowercase()
        if (!CircleProtocol.isValidHex64(normId)) return false
        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                // Tombstone declined invites identically to leaveCircle so replayed Nostr events
                // cannot resurrect them later.
                val updated = markCircleLeftLocked(db, owner, normId)
                db.setTransactionSuccessful()
                return updated
            } finally {
                db.endTransaction()
            }
        }
    }

    fun markRead(ownerPubkey: String?, circleId: String): Boolean {
        val owner = validOwner(ownerPubkey) ?: return false
        val normId = circleId.trim().lowercase()
        if (!CircleProtocol.isValidHex64(normId)) return false
        synchronized(lock) {
            val cv = ContentValues().apply { put("unread_count", 0) }
            return writableDatabase.update(
                TABLE_CIRCLES,
                cv,
                "owner_pubkey = ? AND circle_id = ? AND left_circle = 0",
                arrayOf(owner, normId)
            ) > 0
        }
    }

    fun renameCircle(ownerPubkey: String?, circleId: String, newName: String): Boolean {
        val owner = validOwner(ownerPubkey) ?: return false
        val normId = circleId.trim().lowercase()
        if (!CircleProtocol.isValidHex64(normId)) return false
        val cleanName = CircleProtocol.validateRequiredCircleName(newName) ?: return false
        synchronized(lock) {
            val cv = ContentValues().apply { put("name", cleanName) }
            return writableDatabase.update(
                TABLE_CIRCLES,
                cv,
                "owner_pubkey = ? AND circle_id = ? AND left_circle = 0",
                arrayOf(owner, normId)
            ) > 0
        }
    }

    fun setMuted(ownerPubkey: String?, circleId: String, muted: Boolean): Boolean {
        val owner = validOwner(ownerPubkey) ?: return false
        val normId = circleId.trim().lowercase()
        if (!CircleProtocol.isValidHex64(normId)) return false
        synchronized(lock) {
            val cv = ContentValues().apply { put("muted", if (muted) 1 else 0) }
            return writableDatabase.update(
                TABLE_CIRCLES,
                cv,
                "owner_pubkey = ? AND circle_id = ? AND left_circle = 0",
                arrayOf(owner, normId)
            ) > 0
        }
    }

    /**
     * Marks a Circle as quietly left, clears its local messages and unread count, and remembers
     * the tombstone so future remote posts in that Circle are silently ignored unless recreated.
     */
    fun leaveCircle(ownerPubkey: String?, circleId: String): Boolean {
        val owner = validOwner(ownerPubkey) ?: return false
        val normId = circleId.trim().lowercase()
        if (!CircleProtocol.isValidHex64(normId)) return false
        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                val updated = markCircleLeftLocked(db, owner, normId)
                db.setTransactionSuccessful()
                return updated
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun markCircleLeftLocked(db: SQLiteDatabase, owner: String, normId: String): Boolean {
        db.delete(
            TABLE_MESSAGES,
            "owner_pubkey = ? AND circle_id = ?",
            arrayOf(owner, normId)
        )
        val cv = ContentValues().apply {
            put("left_circle", 1)
            put("unread_count", 0)
            putNull("last_preview")
        }
        return db.update(
            TABLE_CIRCLES,
            cv,
            "owner_pubkey = ? AND circle_id = ?",
            arrayOf(owner, normId)
        ) > 0
    }

    /**
     * Locally deletes one Circle post or reply (plus any direct replies to a deleted post) for
     * [ownerPubkey] and records tombstones so re-delivered gift wraps do not resurrect them.
     */
    fun deleteMessage(ownerPubkey: String?, circleId: String, messageId: String): Boolean {
        val owner = validOwner(ownerPubkey) ?: return false
        val normCircleId = circleId.trim().lowercase()
        val normMsgId = messageId.trim().lowercase()
        if (!CircleProtocol.isValidHex64(normCircleId) || !CircleProtocol.isValidHex64(normMsgId)) return false
        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                val idsToTombstone = linkedSetOf(normMsgId)
                db.query(
                    TABLE_MESSAGES,
                    arrayOf("id"),
                    "owner_pubkey = ? AND circle_id = ? AND reply_to_id = ?",
                    arrayOf(owner, normCircleId, normMsgId),
                    null,
                    null,
                    null
                ).use { c ->
                    while (c.moveToNext()) {
                        idsToTombstone.add(c.getString(0))
                    }
                }
                val deleted = db.delete(
                    TABLE_MESSAGES,
                    "owner_pubkey = ? AND circle_id = ? AND (id = ? OR reply_to_id = ?)",
                    arrayOf(owner, normCircleId, normMsgId, normMsgId)
                )
                if (deleted <= 0) {
                    db.setTransactionSuccessful()
                    return false
                }
                val nowMs = System.currentTimeMillis()
                idsToTombstone.forEach { id ->
                    val tombstone = ContentValues().apply {
                        put("owner_pubkey", owner)
                        put("message_id", id)
                        put("deleted_at", nowMs)
                    }
                    db.insertWithOnConflict(
                        TABLE_DELETED_MESSAGES,
                        null,
                        tombstone,
                        SQLiteDatabase.CONFLICT_REPLACE
                    )
                }
                var latestPreview: String? = null
                db.query(
                    TABLE_MESSAGES,
                    arrayOf("content"),
                    "owner_pubkey = ? AND circle_id = ?",
                    arrayOf(owner, normCircleId),
                    null,
                    null,
                    "created_at DESC, id DESC",
                    "1"
                ).use { c ->
                    if (c.moveToFirst()) {
                        latestPreview = c.getString(0).replace('\n', ' ').take(140)
                    }
                }
                val updateCv = ContentValues().apply {
                    if (latestPreview != null) put("last_preview", latestPreview) else putNull("last_preview")
                }
                db.update(
                    TABLE_CIRCLES,
                    updateCv,
                    "owner_pubkey = ? AND circle_id = ?",
                    arrayOf(owner, normCircleId)
                )
                db.setTransactionSuccessful()
                return true
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun isMessageDeletedLocked(db: SQLiteDatabase, owner: String, messageId: String): Boolean {
        db.rawQuery(
            "SELECT 1 FROM $TABLE_DELETED_MESSAGES WHERE owner_pubkey = ? AND message_id = ? LIMIT 1",
            arrayOf(owner, messageId)
        ).use { c ->
            return c.moveToFirst()
        }
    }

    /** Panic wipe / account removal: deletes every Circle and Circle message from disk. */
    fun wipeAll() {
        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.delete(TABLE_MESSAGES, null, null)
                db.delete(TABLE_DELETED_MESSAGES, null, null)
                db.delete(TABLE_CIRCLES, null, null)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    /**
     * Account switch / restore hygiene: deletes every row not owned by [keepOwnerPubkey].
     * Fails closed by wiping everything if [keepOwnerPubkey] is blank or invalid.
     */
    fun clearOtherOwners(keepOwnerPubkey: String?) {
        val keep = validOwner(keepOwnerPubkey)
        if (keep == null) {
            wipeAll()
            return
        }
        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.delete(TABLE_MESSAGES, "owner_pubkey != ?", arrayOf(keep))
                db.delete(TABLE_DELETED_MESSAGES, "owner_pubkey != ?", arrayOf(keep))
                db.delete(TABLE_CIRCLES, "owner_pubkey != ?", arrayOf(keep))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    // ---- Internal SQLite helpers ----

    private fun countActiveCircles(db: SQLiteDatabase, owner: String): Int {
        db.rawQuery(
            "SELECT COUNT(*) FROM $TABLE_CIRCLES WHERE owner_pubkey = ? AND left_circle = 0",
            arrayOf(owner)
        ).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    private fun countActiveCircleById(db: SQLiteDatabase, owner: String, circleId: String): Int {
        db.rawQuery(
            "SELECT COUNT(*) FROM $TABLE_CIRCLES WHERE owner_pubkey = ? AND circle_id = ? AND left_circle = 0",
            arrayOf(owner, circleId)
        ).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    private fun hasAnyCircleRow(db: SQLiteDatabase, owner: String, circleId: String): Boolean {
        db.rawQuery(
            "SELECT COUNT(*) FROM $TABLE_CIRCLES WHERE owner_pubkey = ? AND circle_id = ?",
            arrayOf(owner, circleId)
        ).use { c ->
            return c.moveToFirst() && c.getInt(0) > 0
        }
    }

    private fun findEvictionCandidate(
        db: SQLiteDatabase,
        owner: String,
        allowEvictAccepted: Boolean
    ): String? {
        // Always prefer evicting the oldest unaccepted stranger invite first.
        db.query(
            TABLE_CIRCLES,
            arrayOf("circle_id"),
            "owner_pubkey = ? AND left_circle = 0 AND accepted = 0",
            arrayOf(owner),
            null,
            null,
            "last_activity_at ASC, created_at ASC",
            "1"
        ).use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        if (!allowEvictAccepted) return null
        db.query(
            TABLE_CIRCLES,
            arrayOf("circle_id"),
            "owner_pubkey = ? AND left_circle = 0",
            arrayOf(owner),
            null,
            null,
            "last_activity_at ASC, created_at ASC",
            "1"
        ).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    private fun deleteCircleLocked(db: SQLiteDatabase, owner: String, circleId: String): Boolean {
        db.delete(TABLE_MESSAGES, "owner_pubkey = ? AND circle_id = ?", arrayOf(owner, circleId))
        return db.delete(TABLE_CIRCLES, "owner_pubkey = ? AND circle_id = ?", arrayOf(owner, circleId)) > 0
    }

    private fun pruneMessagesLocked(db: SQLiteDatabase, owner: String, circleId: String) {
        db.execSQL(
            """
            DELETE FROM $TABLE_MESSAGES
            WHERE owner_pubkey = ? AND circle_id = ? AND id NOT IN (
                SELECT id FROM $TABLE_MESSAGES
                WHERE owner_pubkey = ? AND circle_id = ?
                ORDER BY created_at DESC, id DESC
                LIMIT ${CircleProtocol.MAX_MESSAGES_PER_CIRCLE}
            )
            """.trimIndent(),
            arrayOf(owner, circleId, owner, circleId)
        )
    }

    private fun parseCircleRow(c: Cursor): Circle? {
        return try {
            val owner = c.getString(c.getColumnIndexOrThrow("owner_pubkey"))
            val circleId = c.getString(c.getColumnIndexOrThrow("circle_id"))
            val name = c.getString(c.getColumnIndexOrThrow("name"))
            val membersJson = c.getString(c.getColumnIndexOrThrow("members_json"))
            val creator = c.getString(c.getColumnIndexOrThrow("creator_pubkey"))
            val accepted = c.getInt(c.getColumnIndexOrThrow("accepted")) != 0
            val muted = c.getInt(c.getColumnIndexOrThrow("muted")) != 0
            val unreadCount = c.getInt(c.getColumnIndexOrThrow("unread_count"))
            val createdAt = c.getInt(c.getColumnIndexOrThrow("created_at"))
            val lastActivityAt = c.getInt(c.getColumnIndexOrThrow("last_activity_at"))
            val previewIdx = c.getColumnIndexOrThrow("last_preview")
            val lastPreview = if (c.isNull(previewIdx)) null else c.getString(previewIdx)
            val members: List<String> = runCatching {
                gson.fromJson<List<String>>(membersJson, stringListType)
            }.getOrNull().orEmpty()
            val normalizedMembers = CircleProtocol.normalizePubkeys(members)
            if (normalizedMembers.size !in CircleProtocol.MIN_PARTICIPANTS..CircleProtocol.MAX_PARTICIPANTS) {
                return null
            }
            Circle(
                circleId = circleId,
                ownerPubkey = owner,
                name = name,
                members = normalizedMembers,
                creatorPubkey = creator,
                accepted = accepted,
                muted = muted,
                unreadCount = unreadCount,
                createdAt = createdAt,
                lastActivityAt = lastActivityAt,
                lastMessagePreview = lastPreview
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun parseMessageRow(c: Cursor): CircleMessage? {
        return try {
            val owner = c.getString(c.getColumnIndexOrThrow("owner_pubkey"))
            val id = c.getString(c.getColumnIndexOrThrow("id"))
            val circleId = c.getString(c.getColumnIndexOrThrow("circle_id"))
            val sender = c.getString(c.getColumnIndexOrThrow("sender_pubkey"))
            val content = c.getString(c.getColumnIndexOrThrow("content"))
            val createdAt = c.getInt(c.getColumnIndexOrThrow("created_at"))
            val replyIdx = c.getColumnIndexOrThrow("reply_to_id")
            val replyToId = if (c.isNull(replyIdx)) null else c.getString(replyIdx)
            val pending = c.getInt(c.getColumnIndexOrThrow("pending_delivery")) != 0
            CircleMessage(
                id = id,
                circleId = circleId,
                ownerPubkey = owner,
                senderPubkey = sender,
                content = content,
                createdAt = createdAt,
                replyToId = replyToId,
                pendingDelivery = pending
            )
        } catch (_: Exception) {
            null
        }
    }
}
