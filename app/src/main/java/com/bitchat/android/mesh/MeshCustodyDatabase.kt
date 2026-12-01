package com.bitchat.android.mesh

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.util.AppConstants
import com.bitchat.android.util.toHexString

data class CustodyCaps(
    val maxRelayCount: Int = 500,
    val maxRelayBytes: Long = 2L * 1024L * 1024L,
    val maxRelayPerOrigin: Int = 50,
    val relayTtlMs: Long = AppConstants.StoreForward.MESSAGE_CACHE_TIMEOUT_MS
)

data class RelayCustodyRecord(
    val packetId: String,
    val packet: BitchatPacket,
    val hopCount: Int,
    val seenBy: Set<String>,
    val originPeerId: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val byteSize: Int
)

/**
 * Persistent SQLite custody store backing [StoreForwardManager]:
 * holds relay custody packets when no forward link is available, with hop count and seenBy tracking.
 */
class MeshCustodyDatabase private constructor(
    context: Context,
    dbName: String?
) : SQLiteOpenHelper(context, dbName, null, DB_VERSION) {

    private val lock = Any()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS relay_custody_packets (
                packet_id TEXT PRIMARY KEY,
                origin_peer_id TEXT NOT NULL,
                packet_bytes BLOB NOT NULL,
                byte_size INTEGER NOT NULL,
                hop_count INTEGER NOT NULL,
                seen_by_csv TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                expires_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_relay_origin ON relay_custody_packets(origin_peer_id, created_at_ms ASC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_relay_created ON relay_custody_packets(created_at_ms ASC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("DROP TABLE IF EXISTS waiting_messages")
            db.execSQL("DROP TABLE IF EXISTS delivered_messages")
        }
    }

    fun upsertRelayPacket(
        packetId: String,
        packet: BitchatPacket,
        seenBy: Collection<String>,
        nowMs: Long,
        caps: CustodyCaps = CustodyCaps()
    ): Boolean {
        val cleanId = packetId.trim().lowercase()
        if (cleanId.isEmpty()) return false
        val encoded = packet.toBinaryData(padding = false) ?: return false
        if (encoded.size.toLong() > caps.maxRelayBytes) return false

        val origin = packet.senderID.toHexString().lowercase()
        val hopCount = packet.ttl.toInt().coerceIn(0, 255)
        val mergedInitialSeenBy = (seenBy.mapNotNull { normalizePeer(it) } + origin).toSortedSet()

        return synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                var existingSeenBy = emptySet<String>()
                var existingCreatedAt: Long? = null
                db.rawQuery(
                    "SELECT seen_by_csv, created_at_ms FROM relay_custody_packets WHERE packet_id = ? LIMIT 1",
                    arrayOf(cleanId)
                ).use { c ->
                    if (c.moveToFirst()) {
                        existingSeenBy = parseSeenBy(c.getString(0))
                        existingCreatedAt = c.getLong(1)
                    }
                }
                val combinedSeenBy = (existingSeenBy + mergedInitialSeenBy).toSortedSet()
                val createdAt = existingCreatedAt ?: nowMs
                val expiresAt = createdAt + caps.relayTtlMs
                if (expiresAt <= nowMs) {
                    db.delete("relay_custody_packets", "packet_id = ?", arrayOf(cleanId))
                    db.setTransactionSuccessful()
                    return@synchronized false
                }
                val cv = ContentValues().apply {
                    put("packet_id", cleanId)
                    put("origin_peer_id", origin)
                    put("packet_bytes", encoded)
                    put("byte_size", encoded.size)
                    put("hop_count", hopCount)
                    put("seen_by_csv", combinedSeenBy.joinToString(","))
                    put("created_at_ms", createdAt)
                    put("expires_at_ms", expiresAt)
                }
                db.insertWithOnConflict("relay_custody_packets", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                enforceCapsLocked(
                    db = db,
                    origin = origin,
                    maxCount = caps.maxRelayCount,
                    maxBytes = caps.maxRelayBytes,
                    maxPerOrigin = caps.maxRelayPerOrigin,
                    nowMs = nowMs
                )
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        }
    }

    fun getRelayPackets(nowMs: Long = System.currentTimeMillis()): List<RelayCustodyRecord> =
        synchronized(lock) {
            val db = writableDatabase
            db.delete("relay_custody_packets", "expires_at_ms <= ?", arrayOf(nowMs.toString()))
            val out = mutableListOf<RelayCustodyRecord>()
            db.rawQuery(
                """
                SELECT packet_id, origin_peer_id, packet_bytes, byte_size, hop_count, seen_by_csv, created_at_ms, expires_at_ms
                FROM relay_custody_packets
                WHERE expires_at_ms > ?
                ORDER BY created_at_ms ASC, rowid ASC
                """.trimIndent(),
                arrayOf(nowMs.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val decoded = BitchatPacket.fromBinaryData(c.getBlob(2)) ?: continue
                    val hopCount = c.getInt(4).coerceIn(0, 255)
                    out += RelayCustodyRecord(
                        packetId = c.getString(0),
                        packet = decoded.copy(ttl = hopCount.toUByte()),
                        hopCount = hopCount,
                        seenBy = parseSeenBy(c.getString(5)),
                        originPeerId = c.getString(1),
                        createdAtMs = c.getLong(6),
                        expiresAtMs = c.getLong(7),
                        byteSize = c.getInt(3)
                    )
                }
            }
            out
        }

    fun markRelaySeenBy(packetId: String, peerId: String) = synchronized(lock) {
        val cleanId = packetId.trim().lowercase()
        val cleanPeer = normalizePeer(peerId) ?: return@synchronized
        val db = writableDatabase
        db.beginTransaction()
        try {
            var currentCsv: String? = null
            db.rawQuery(
                "SELECT seen_by_csv FROM relay_custody_packets WHERE packet_id = ? LIMIT 1",
                arrayOf(cleanId)
            ).use { c ->
                if (c.moveToFirst()) currentCsv = c.getString(0)
            }
            val existing = currentCsv ?: return@synchronized
            val updated = (parseSeenBy(existing) + cleanPeer).toSortedSet().joinToString(",")
            val cv = ContentValues().apply { put("seen_by_csv", updated) }
            db.update("relay_custody_packets", cv, "packet_id = ?", arrayOf(cleanId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteRelayPacket(packetId: String) = synchronized(lock) {
        val cleanId = packetId.trim().lowercase()
        if (cleanId.isEmpty()) return@synchronized
        writableDatabase.delete("relay_custody_packets", "packet_id = ?", arrayOf(cleanId))
    }

    fun getRelayCustodyCount(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        val db = writableDatabase
        db.delete("relay_custody_packets", "expires_at_ms <= ?", arrayOf(nowMs.toString()))
        db.rawQuery("SELECT COUNT(*) FROM relay_custody_packets", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun getRelayCustodyBytes(nowMs: Long = System.currentTimeMillis()): Long = synchronized(lock) {
        val db = writableDatabase
        db.delete("relay_custody_packets", "expires_at_ms <= ?", arrayOf(nowMs.toString()))
        db.rawQuery("SELECT COALESCE(SUM(byte_size), 0) FROM relay_custody_packets", null).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    fun purgeExpired(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        writableDatabase.delete("relay_custody_packets", "expires_at_ms <= ?", arrayOf(nowMs.toString()))
    }

    fun clearAll() = synchronized(lock) {
        writableDatabase.delete("relay_custody_packets", null, null)
        Unit
    }

    private fun enforceCapsLocked(
        db: SQLiteDatabase,
        origin: String,
        maxCount: Int,
        maxBytes: Long,
        maxPerOrigin: Int,
        nowMs: Long
    ) {
        db.delete("relay_custody_packets", "expires_at_ms <= ?", arrayOf(nowMs.toString()))

        if (maxPerOrigin >= 0) {
            val originIds = mutableListOf<String>()
            db.rawQuery(
                "SELECT packet_id FROM relay_custody_packets WHERE origin_peer_id = ? ORDER BY created_at_ms ASC, rowid ASC",
                arrayOf(origin)
            ).use { c ->
                while (c.moveToNext()) originIds += c.getString(0)
            }
            val excess = originIds.size - maxPerOrigin
            if (excess > 0) {
                for (i in 0 until excess) {
                    db.delete("relay_custody_packets", "packet_id = ?", arrayOf(originIds[i]))
                }
            }
        }

        val rows = mutableListOf<Pair<String, Long>>()
        var totalBytes = 0L
        db.rawQuery(
            "SELECT packet_id, byte_size FROM relay_custody_packets ORDER BY created_at_ms ASC, rowid ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val size = c.getLong(1)
                rows += id to size
                totalBytes += size
            }
        }

        var remaining = rows.size
        var idx = 0
        while (idx < rows.size && (remaining > maxCount || totalBytes > maxBytes)) {
            val (oldestId, oldestSize) = rows[idx++]
            db.delete("relay_custody_packets", "packet_id = ?", arrayOf(oldestId))
            remaining--
            totalBytes -= oldestSize
        }
    }

    private fun parseSeenBy(csv: String): Set<String> =
        csv.split(',')
            .mapNotNull { normalizePeer(it) }
            .toSet()

    private fun normalizePeer(raw: String?): String? =
        raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    companion object {
        private const val TAG = "MeshCustodyDatabase"
        private const val DB_NAME = "mesh_custody.db"
        private const val DB_VERSION = 2

        @Volatile
        private var instance: MeshCustodyDatabase? = null

        fun getInstance(context: Context): MeshCustodyDatabase {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: MeshCustodyDatabase(context.applicationContext, DB_NAME).also {
                    instance = it
                }
            }
        }

        fun createInMemoryForTests(context: Context): MeshCustodyDatabase {
            Log.d(TAG, "Creating in-memory custody database for tests")
            return MeshCustodyDatabase(context.applicationContext, null)
        }

        fun openNamedForTests(context: Context, dbName: String): MeshCustodyDatabase {
            return MeshCustodyDatabase(context.applicationContext, dbName)
        }
    }
}
