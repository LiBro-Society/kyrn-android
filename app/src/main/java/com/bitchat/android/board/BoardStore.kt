package com.bitchat.android.board

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest

enum class BoardSource { BOARD, PUBLIC_MESH }

/** One row of the "Around you" list. Never contains keys other than the optional bound account. */
data class BoardItem(
    val id: String,
    val source: BoardSource,
    val senderPeer: String?,
    val accountKey: String?,
    val nickname: String,
    val text: String,
    val timeMs: Long,
    val isOwn: Boolean,
    val urgent: Boolean = false
)

enum class IngestResult {
    ACCEPTED,
    DUPLICATE,

    /** Valid and worth relaying, but not kept here (a post for another geohash board). */
    NOT_STORED_VALID,
    REJECTED
}

object BoardLimits {
    const val MAX_POSTS = 200
    const val MAX_POSTS_PER_AUTHOR = 5
    const val MAX_PUBLIC = 300
    const val MAX_PUBLIC_PER_PEER = 20
    const val MAX_ORPHAN_TOMBSTONES = 100
    const val MAX_ORPHAN_TOMBSTONES_PER_AUTHOR = 5
    const val MAX_PUBLIC_TEXT_BYTES = 2048
    const val CLOCK_SKEW_MS = 60L * 60L * 1000L
    const val LIFETIME_MS = BoardWire.MAX_LIFETIME_MS
    const val CROSS_DEDUP_WINDOW_MS = 2L * 60L * 1000L
    const val MAX_LIST = 500
}

/**
 * Persistent SQLite store for the "Around you" board (`board.db`): board posts, stock public mesh
 * messages heard nearby and tombstones. Every write goes through the checks and caps in
 * `docs/BOARD_V1.md`; every method takes `nowMs` so tests control the clock. Text and keys are
 * never logged.
 */
class BoardStore internal constructor(
    context: Context,
    dbName: String?
) : SQLiteOpenHelper(context, dbName, null, DB_VERSION) {

    private val lock = Any()
    private val _items = MutableStateFlow<List<BoardItem>>(emptyList())

    /** Live items, newest first. Updated after every change; call [refresh] once at start-up. */
    val items: StateFlow<List<BoardItem>> = _items.asStateFlow()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS items (
                id TEXT PRIMARY KEY,
                source INTEGER NOT NULL,
                sender_peer TEXT,
                signing_key TEXT,
                account_key TEXT,
                nickname TEXT NOT NULL,
                text TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                heard_at_ms INTEGER NOT NULL,
                expires_at_ms INTEGER NOT NULL,
                content_hash TEXT NOT NULL,
                post_id TEXT,
                flags INTEGER NOT NULL DEFAULT 0,
                packet_bytes BLOB,
                is_own INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_items_created ON items(created_at_ms DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_items_expiry ON items(expires_at_ms)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_items_dedup ON items(sender_peer, content_hash)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS tombstones (
                key TEXT PRIMARY KEY,
                post_id TEXT NOT NULL,
                author_key TEXT NOT NULL,
                deleted_at_ms INTEGER NOT NULL,
                retain_until_ms INTEGER NOT NULL,
                orphan INTEGER NOT NULL,
                packet_bytes BLOB NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_tomb_expiry ON tombstones(retain_until_ms)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    // ---------------------------------------------------------------------------------- ingest

    fun ingestPost(
        post: BoardWire.Post,
        packetBytes: ByteArray,
        senderPeer: String?,
        accountKey: String?,
        isOwn: Boolean,
        nowMs: Long
    ): IngestResult = guarded {
        if (post.expiresAtMs <= nowMs) return@guarded IngestResult.REJECTED
        if (post.createdAtMs > nowMs + BoardLimits.CLOCK_SKEW_MS ||
            post.expiresAtMs > nowMs + BoardLimits.LIFETIME_MS + BoardLimits.CLOCK_SKEW_MS
        ) return@guarded IngestResult.REJECTED

        val db = writableDatabase
        sweepLocked(db, nowMs)
        val postHex = hex(post.postId)
        val authorHex = hex(post.authorSigningKey)
        if (tombstoneExists(db, postHex, authorHex)) return@guarded IngestResult.REJECTED
        if (rowExists(db, boardRowId(postHex))) return@guarded IngestResult.DUPLICATE
        if (post.geohash.isNotEmpty()) return@guarded IngestResult.NOT_STORED_VALID

        val text = post.content.trim()
        if (text.isEmpty()) return@guarded IngestResult.REJECTED
        val hash = contentHash(text)
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("id", boardRowId(postHex))
                put("source", SOURCE_BOARD)
                put("sender_peer", senderPeer)
                put("signing_key", authorHex)
                put("account_key", accountKey)
                put("nickname", post.authorNickname)
                put("text", text)
                put("created_at_ms", post.createdAtMs)
                put("heard_at_ms", nowMs)
                put("expires_at_ms", minOf(post.expiresAtMs, post.createdAtMs + BoardLimits.LIFETIME_MS))
                put("content_hash", hash)
                put("post_id", postHex)
                put("flags", post.flags)
                put("packet_bytes", packetBytes)
                put("is_own", if (isOwn) 1 else 0)
            }
            db.insertOrThrow("items", null, values)
            if (senderPeer != null) {
                // The same text from the same peer within 2 minutes is one item; the board post wins.
                db.delete(
                    "items",
                    "source = ? AND sender_peer = ? AND content_hash = ? AND created_at_ms BETWEEN ? AND ?",
                    arrayOf(
                        SOURCE_PUBLIC.toString(), senderPeer, hash,
                        (post.createdAtMs - BoardLimits.CROSS_DEDUP_WINDOW_MS).toString(),
                        (post.createdAtMs + BoardLimits.CROSS_DEDUP_WINDOW_MS).toString()
                    )
                )
            }
            evictOldest(db, "source = $SOURCE_BOARD AND signing_key = ?", arrayOf(authorHex), BoardLimits.MAX_POSTS_PER_AUTHOR)
            evictOldest(db, "source = $SOURCE_BOARD", emptyArray(), BoardLimits.MAX_POSTS)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        publishLocked(db, nowMs)
        // Even when the new post itself was the eviction victim it is valid and still relayed.
        IngestResult.ACCEPTED
    }

    fun ingestTombstone(
        tombstone: BoardWire.Tombstone,
        packetBytes: ByteArray,
        nowMs: Long
    ): IngestResult = guarded {
        if (tombstone.deletedAtMs > nowMs + BoardLimits.CLOCK_SKEW_MS) return@guarded IngestResult.REJECTED
        val db = writableDatabase
        sweepLocked(db, nowMs)
        val postHex = hex(tombstone.postId)
        val authorHex = hex(tombstone.authorSigningKey)
        if (tombstoneExists(db, postHex, authorHex)) return@guarded IngestResult.DUPLICATE

        var existingExpires: Long? = null
        var existingAuthor: String? = null
        db.rawQuery(
            "SELECT signing_key, expires_at_ms FROM items WHERE id = ?",
            arrayOf(boardRowId(postHex))
        ).use { c ->
            if (c.moveToFirst()) {
                existingAuthor = c.getString(0)
                existingExpires = c.getLong(1)
            }
        }
        // Only the author's key may delete; a tombstone from anyone else changes nothing.
        if (existingAuthor != null && existingAuthor != authorHex) return@guarded IngestResult.REJECTED

        val maxRetain = minOf(
            tombstone.deletedAtMs + BoardLimits.LIFETIME_MS,
            nowMs + BoardLimits.LIFETIME_MS + BoardLimits.CLOCK_SKEW_MS
        )
        val orphan = existingExpires == null
        val retainUntil = if (existingExpires != null) minOf(existingExpires!!, maxRetain) else maxRetain
        if (retainUntil <= nowMs) return@guarded IngestResult.REJECTED

        db.beginTransaction()
        try {
            if (!orphan) db.delete("items", "id = ?", arrayOf(boardRowId(postHex)))
            val values = ContentValues().apply {
                put("key", tombstoneKey(postHex, authorHex))
                put("post_id", postHex)
                put("author_key", authorHex)
                put("deleted_at_ms", tombstone.deletedAtMs)
                put("retain_until_ms", retainUntil)
                put("orphan", if (orphan) 1 else 0)
                put("packet_bytes", packetBytes)
            }
            db.insertOrThrow("tombstones", null, values)
            if (orphan) {
                evictOldestTombstones(db, "orphan = 1 AND author_key = ?", arrayOf(authorHex), BoardLimits.MAX_ORPHAN_TOMBSTONES_PER_AUTHOR)
                evictOldestTombstones(db, "orphan = 1", emptyArray(), BoardLimits.MAX_ORPHAN_TOMBSTONES)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        publishLocked(db, nowMs)
        IngestResult.ACCEPTED
    }

    /** Records a public mesh message heard nearby (already authenticated by the mesh). */
    fun ingestPublic(
        packetIdHex: String,
        senderPeer: String,
        nickname: String,
        accountKey: String?,
        text: String,
        createdAtMs: Long,
        nowMs: Long
    ): IngestResult = guarded {
        val clean = text.trim()
        if (clean.isEmpty() || clean.toByteArray(Charsets.UTF_8).size > BoardLimits.MAX_PUBLIC_TEXT_BYTES) {
            return@guarded IngestResult.REJECTED
        }
        val db = writableDatabase
        sweepLocked(db, nowMs)
        val rowId = publicRowId(packetIdHex)
        if (rowExists(db, rowId)) return@guarded IngestResult.DUPLICATE

        val created = createdAtMs.coerceIn(0L, nowMs)
        val hash = contentHash(clean)
        var boardTwin = false
        db.rawQuery(
            "SELECT 1 FROM items WHERE source = ? AND sender_peer = ? AND content_hash = ? " +
                "AND created_at_ms BETWEEN ? AND ? LIMIT 1",
            arrayOf(
                SOURCE_BOARD.toString(), senderPeer, hash,
                (created - BoardLimits.CROSS_DEDUP_WINDOW_MS).toString(),
                (created + BoardLimits.CROSS_DEDUP_WINDOW_MS).toString()
            )
        ).use { boardTwin = it.moveToFirst() }
        if (boardTwin) return@guarded IngestResult.DUPLICATE

        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("id", rowId)
                put("source", SOURCE_PUBLIC)
                put("sender_peer", senderPeer)
                put("account_key", accountKey)
                put("nickname", nickname)
                put("text", clean)
                put("created_at_ms", created)
                put("heard_at_ms", nowMs)
                put("expires_at_ms", nowMs + BoardLimits.LIFETIME_MS)
                put("content_hash", hash)
                put("is_own", 0)
            }
            db.insertOrThrow("items", null, values)
            evictOldest(db, "source = $SOURCE_PUBLIC AND sender_peer = ?", arrayOf(senderPeer), BoardLimits.MAX_PUBLIC_PER_PEER)
            evictOldest(db, "source = $SOURCE_PUBLIC", emptyArray(), BoardLimits.MAX_PUBLIC)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        publishLocked(db, nowMs)
        IngestResult.ACCEPTED
    }

    // ------------------------------------------------------------------------------------ read

    /** Removes everything expired. Safe to call any time. */
    fun sweep(nowMs: Long) {
        guarded {
            val db = writableDatabase
            sweepLocked(db, nowMs)
            publishLocked(db, nowMs)
            IngestResult.ACCEPTED
        }
    }

    /** Reloads [items] from disk (call after opening the store). */
    fun refresh(nowMs: Long) {
        guarded {
            publishLocked(writableDatabase, nowMs)
            IngestResult.ACCEPTED
        }
    }

    fun currentItems(nowMs: Long): List<BoardItem> = synchronized(lock) {
        try { queryItemsLocked(readableDatabase, nowMs) } catch (e: Exception) { storeError(e); emptyList() }
    }

    /** Encoded `0x23` packets (posts and tombstones) to offer to a syncing neighbour, newest first. */
    fun syncPackets(nowMs: Long): List<ByteArray> = synchronized(lock) {
        try {
            val db = readableDatabase
            val rows = ArrayList<Pair<Long, ByteArray>>()
            db.rawQuery(
                "SELECT created_at_ms, packet_bytes FROM items WHERE source = ? AND expires_at_ms > ? " +
                    "AND packet_bytes IS NOT NULL",
                arrayOf(SOURCE_BOARD.toString(), nowMs.toString())
            ).use { c -> while (c.moveToNext()) rows += c.getLong(0) to c.getBlob(1) }
            db.rawQuery(
                "SELECT deleted_at_ms, packet_bytes FROM tombstones WHERE retain_until_ms > ? AND length(packet_bytes) > 0",
                arrayOf(nowMs.toString())
            ).use { c -> while (c.moveToNext()) rows += c.getLong(0) to c.getBlob(1) }
            rows.sortedByDescending { it.first }.map { it.second }
        } catch (e: Exception) {
            storeError(e)
            emptyList()
        }
    }

    /** Post id and author key hex of one of our own live posts, or null. */
    fun ownPost(rowId: String): Pair<ByteArray, ByteArray>? = synchronized(lock) {
        try {
            readableDatabase.rawQuery(
                "SELECT post_id, signing_key FROM items WHERE id = ? AND source = ? AND is_own = 1",
                arrayOf(rowId, SOURCE_BOARD.toString())
            ).use { c ->
                if (!c.moveToFirst()) return@use null
                val p = unhex(c.getString(0)) ?: return@use null
                val k = unhex(c.getString(1)) ?: return@use null
                p to k
            }
        } catch (e: Exception) {
            storeError(e)
            null
        }
    }

    /**
     * Deletes one of our own board posts locally when the mesh host is unavailable to sign and
     * broadcast a wire tombstone, and records a local-only tombstone (empty packet_bytes) so
     * peers cannot re-sync the deleted post back.
     */
    fun deleteOwnPostLocally(rowId: String, nowMs: Long): Boolean = synchronized(lock) {
        try {
            val db = writableDatabase
            sweepLocked(db, nowMs)
            var postHex: String? = null
            var authorHex: String? = null
            var expiresAtMs = nowMs + BoardLimits.LIFETIME_MS
            db.rawQuery(
                "SELECT post_id, signing_key, expires_at_ms FROM items WHERE id = ? AND source = ? AND is_own = 1",
                arrayOf(rowId, SOURCE_BOARD.toString())
            ).use { c ->
                if (!c.moveToFirst()) return@synchronized false
                postHex = c.getString(0)
                authorHex = c.getString(1)
                expiresAtMs = c.getLong(2)
            }
            val pHex = postHex ?: return@synchronized false
            val aHex = authorHex ?: return@synchronized false
            db.beginTransaction()
            try {
                val deleted = db.delete(
                    "items",
                    "id = ? AND source = ? AND is_own = 1",
                    arrayOf(rowId, SOURCE_BOARD.toString())
                )
                if (deleted > 0) {
                    val values = ContentValues().apply {
                        put("key", tombstoneKey(pHex, aHex))
                        put("post_id", pHex)
                        put("author_key", aHex)
                        put("deleted_at_ms", nowMs)
                        put("retain_until_ms", maxOf(expiresAtMs, nowMs + 1L))
                        put("orphan", 0)
                        put("packet_bytes", ByteArray(0))
                    }
                    db.insertWithOnConflict("tombstones", null, values, SQLiteDatabase.CONFLICT_IGNORE)
                }
                db.setTransactionSuccessful()
                if (deleted <= 0) return@synchronized false
            } finally {
                db.endTransaction()
            }
            publishLocked(db, nowMs)
            true
        } catch (e: Exception) {
            storeError(e)
            false
        }
    }

    fun tombstoneCount(): Int = synchronized(lock) {
        try {
            readableDatabase.rawQuery("SELECT COUNT(*) FROM tombstones", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        } catch (e: Exception) { storeError(e); 0 }
    }

    // --------------------------------------------------------------------------------- helpers

    private inline fun guarded(block: () -> IngestResult): IngestResult = synchronized(lock) {
        try {
            block()
        } catch (e: Exception) {
            storeError(e)
            IngestResult.REJECTED
        }
    }

    // Never include text or keys in the log line.
    private fun storeError(e: Exception) {
        Log.w(TAG, "board store error: ${e.javaClass.simpleName}")
    }

    private fun sweepLocked(db: SQLiteDatabase, nowMs: Long) {
        db.delete("items", "expires_at_ms <= ?", arrayOf(nowMs.toString()))
        db.delete("tombstones", "retain_until_ms <= ?", arrayOf(nowMs.toString()))
    }

    private fun publishLocked(db: SQLiteDatabase, nowMs: Long) {
        _items.value = queryItemsLocked(db, nowMs)
    }

    private fun queryItemsLocked(db: SQLiteDatabase, nowMs: Long): List<BoardItem> {
        val out = ArrayList<BoardItem>()
        db.rawQuery(
            "SELECT id, source, sender_peer, account_key, nickname, text, created_at_ms, is_own, flags " +
                "FROM items WHERE expires_at_ms > ? ORDER BY created_at_ms DESC, id ASC LIMIT ${BoardLimits.MAX_LIST}",
            arrayOf(nowMs.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out += BoardItem(
                    id = c.getString(0),
                    source = if (c.getInt(1) == SOURCE_BOARD) BoardSource.BOARD else BoardSource.PUBLIC_MESH,
                    senderPeer = if (c.isNull(2)) null else c.getString(2),
                    accountKey = if (c.isNull(3)) null else c.getString(3),
                    nickname = c.getString(4),
                    text = c.getString(5),
                    timeMs = c.getLong(6),
                    isOwn = c.getInt(7) == 1,
                    urgent = (c.getInt(8) and BoardWire.FLAG_URGENT) != 0
                )
            }
        }
        return out
    }

    private fun rowExists(db: SQLiteDatabase, id: String): Boolean =
        db.rawQuery("SELECT 1 FROM items WHERE id = ? LIMIT 1", arrayOf(id)).use { it.moveToFirst() }

    private fun tombstoneExists(db: SQLiteDatabase, postHex: String, authorHex: String): Boolean =
        db.rawQuery(
            "SELECT 1 FROM tombstones WHERE key = ? LIMIT 1",
            arrayOf(tombstoneKey(postHex, authorHex))
        ).use { it.moveToFirst() }

    private fun evictOldest(db: SQLiteDatabase, where: String, args: Array<String>, keep: Int) {
        val ids = ArrayList<String>()
        db.rawQuery("SELECT id FROM items WHERE $where ORDER BY created_at_ms ASC, id ASC", args)
            .use { c -> while (c.moveToNext()) ids += c.getString(0) }
        for (i in 0 until (ids.size - keep).coerceAtLeast(0)) {
            db.delete("items", "id = ?", arrayOf(ids[i]))
        }
    }

    private fun evictOldestTombstones(db: SQLiteDatabase, where: String, args: Array<String>, keep: Int) {
        val keys = ArrayList<String>()
        db.rawQuery("SELECT key FROM tombstones WHERE $where ORDER BY deleted_at_ms ASC, key ASC", args)
            .use { c -> while (c.moveToNext()) keys += c.getString(0) }
        for (i in 0 until (keys.size - keep).coerceAtLeast(0)) {
            db.delete("tombstones", "key = ?", arrayOf(keys[i]))
        }
    }

    /** Clears all board items and tombstones (Panic wipe / Remove account). */
    fun wipeAll() = synchronized(lock) {
        try {
            val db = writableDatabase
            db.delete("items", null, null)
            db.delete("tombstones", null, null)
        } catch (e: Exception) {
            Log.w(TAG, "wipeAll failed: ${e.javaClass.simpleName}")
        }
        _items.value = emptyList()
    }

    companion object {
        private const val TAG = "BoardStore"
        private const val DB_VERSION = 1
        private const val DB_NAME = "board.db"
        private const val SOURCE_BOARD = 0
        private const val SOURCE_PUBLIC = 1

        fun open(context: Context): BoardStore = BoardStore(context.applicationContext, DB_NAME)

        /** In-memory when [dbName] is null; a named file survives re-opening (restart tests). */
        fun openNamedForTests(context: Context, dbName: String?): BoardStore = BoardStore(context, dbName)

        fun boardRowId(postHex: String): String = "b:$postHex"
        fun publicRowId(packetIdHex: String): String = "p:${packetIdHex.lowercase()}"
        private fun tombstoneKey(postHex: String, authorHex: String) = "$postHex:$authorHex"

        fun contentHash(text: String): String =
            hex(MessageDigest.getInstance("SHA-256").digest(text.trim().toByteArray(Charsets.UTF_8)))

        fun hex(bytes: ByteArray): String {
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) sb.append("%02x".format(b.toInt() and 0xFF))
            return sb.toString()
        }

        fun unhex(s: String): ByteArray? {
            if (s.length % 2 != 0) return null
            return try {
                ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            } catch (_: NumberFormatException) {
                null
            }
        }
    }
}
