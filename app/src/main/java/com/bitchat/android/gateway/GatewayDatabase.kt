package com.bitchat.android.gateway

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.bitchat.android.nostr.NostrEvent
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

interface GatewayUplinkStorage {
    data class StoredUplink(
        val depositorPeerId: String,
        val event: NostrEvent,
        val queuedAtMs: Long,
        val acceptedRelays: Set<String> = emptySet(),
        val rejectedRelays: Set<String> = emptySet()
    )

    fun contains(eventId: String): Boolean
    fun countTotal(): Int
    fun countForDepositor(depositorPeerId: String): Int
    fun enqueue(
        depositorPeerId: String,
        event: NostrEvent,
        queuedAtMs: Long,
        maxTotal: Int,
        maxPerDepositor: Int
    ): Boolean
    fun listUplinks(): List<StoredUplink>
    fun recordRelayOk(eventId: String, relayUrl: String, accepted: Boolean, minAcceptedRelays: Int): StoredUplink?
    fun remove(eventId: String)
    fun pruneExpired(nowMs: Long, maxAgeMs: Long): Int
    fun clearAll()

    fun getKaspaHandoffGateways(txId: String): Set<String> = emptySet()
    fun addKaspaHandoffGateway(txId: String, peerId: String) = Unit
    fun removeKaspaHandoffGateway(txId: String, peerId: String) = Unit
    fun clearKaspaHandoffGateways() = Unit
}

internal class InMemoryGatewayUplinkStorage : GatewayUplinkStorage {
    private val lock = Any()
    private val entries = ArrayList<GatewayUplinkStorage.StoredUplink>()
    private val kaspaGatewaysByTx = HashMap<String, MutableSet<String>>()

    override fun contains(eventId: String): Boolean = synchronized(lock) {
        entries.any { it.event.id == eventId }
    }

    override fun countTotal(): Int = synchronized(lock) { entries.size }

    override fun countForDepositor(depositorPeerId: String): Int = synchronized(lock) {
        entries.count { it.depositorPeerId == depositorPeerId }
    }

    override fun enqueue(
        depositorPeerId: String,
        event: NostrEvent,
        queuedAtMs: Long,
        maxTotal: Int,
        maxPerDepositor: Int
    ): Boolean = synchronized(lock) {
        if (entries.any { it.event.id == event.id }) return false
        if (entries.count { it.depositorPeerId == depositorPeerId } >= maxPerDepositor) return false
        while (entries.size >= maxTotal && entries.isNotEmpty()) {
            entries.removeAt(0)
        }
        entries.add(GatewayUplinkStorage.StoredUplink(depositorPeerId, event, queuedAtMs))
        true
    }

    override fun listUplinks(): List<GatewayUplinkStorage.StoredUplink> = synchronized(lock) {
        entries.toList()
    }

    override fun recordRelayOk(
        eventId: String,
        relayUrl: String,
        accepted: Boolean,
        minAcceptedRelays: Int
    ): GatewayUplinkStorage.StoredUplink? = synchronized(lock) {
        val idx = entries.indexOfFirst { it.event.id == eventId }
        if (idx < 0) return null
        val cur = entries[idx]
        val nextAccepted = cur.acceptedRelays.toMutableSet()
        val nextRejected = cur.rejectedRelays.toMutableSet()
        if (accepted) {
            nextAccepted += relayUrl
            nextRejected -= relayUrl
            if (nextAccepted.size >= minAcceptedRelays) {
                entries.removeAt(idx)
                return cur.copy(acceptedRelays = nextAccepted, rejectedRelays = nextRejected)
            }
        } else {
            nextRejected += relayUrl
        }
        val updated = cur.copy(acceptedRelays = nextAccepted, rejectedRelays = nextRejected)
        entries[idx] = updated
        updated
    }

    override fun remove(eventId: String) {
        synchronized(lock) {
            entries.removeAll { it.event.id == eventId }
        }
    }

    override fun pruneExpired(nowMs: Long, maxAgeMs: Long): Int = synchronized(lock) {
        val cutoff = nowMs - maxAgeMs
        val before = entries.size
        entries.removeAll { it.queuedAtMs < cutoff }
        before - entries.size
    }

    override fun clearAll() {
        synchronized(lock) {
            entries.clear()
        }
    }

    override fun getKaspaHandoffGateways(txId: String): Set<String> = synchronized(lock) {
        kaspaGatewaysByTx[txId.trim().lowercase()]?.toSet().orEmpty()
    }

    override fun addKaspaHandoffGateway(txId: String, peerId: String) {
        synchronized(lock) {
            kaspaGatewaysByTx.getOrPut(txId.trim().lowercase()) { HashSet() }.add(peerId)
        }
    }

    override fun removeKaspaHandoffGateway(txId: String, peerId: String) {
        synchronized(lock) {
            val key = txId.trim().lowercase()
            kaspaGatewaysByTx[key]?.let { set ->
                set.remove(peerId)
                if (set.isEmpty()) kaspaGatewaysByTx.remove(key)
            }
        }
    }

    override fun clearKaspaHandoffGateways() {
        synchronized(lock) {
            kaspaGatewaysByTx.clear()
        }
    }
}

/**
 * Persistent SQLite store for third-party events waiting for relay delivery on a gateway phone.
 * Completely separate from `feed_cache.db` so carried traffic is never mixed into the user's own
 * account outbox, feed cache, or stats, and disabling gateway mode wipes only this store.
 */
class GatewayDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION),
    GatewayUplinkStorage {

    companion object {
        private const val DATABASE_NAME = "gateway_cache.db"
        private const val DATABASE_VERSION = 2
        private const val TABLE_UPLINKS = "gateway_uplinks"
        private const val TABLE_KASPA_HANDOFF_GATEWAYS = "kaspa_handoff_gateways"

        @Volatile
        private var instance: GatewayDatabase? = null

        fun getInstance(context: Context): GatewayDatabase =
            instance ?: synchronized(this) {
                instance ?: GatewayDatabase(context.applicationContext).also { instance = it }
            }
    }

    private val lock = Any()
    private val gson = Gson()
    private val stringListType = object : TypeToken<List<String>>() {}.type

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_UPLINKS (
                event_id TEXT PRIMARY KEY,
                depositor_peer_id TEXT NOT NULL,
                pubkey TEXT NOT NULL,
                kind INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                event_json TEXT NOT NULL,
                queued_at_ms INTEGER NOT NULL,
                accepted_relays TEXT NOT NULL DEFAULT '[]',
                rejected_relays TEXT NOT NULL DEFAULT '[]'
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_gateway_uplinks_depositor ON $TABLE_UPLINKS (depositor_peer_id, queued_at_ms ASC)")
        createKaspaHandoffGatewaysTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createKaspaHandoffGatewaysTable(db)
        }
    }

    private fun createKaspaHandoffGatewaysTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_KASPA_HANDOFF_GATEWAYS (
                tx_id TEXT NOT NULL,
                peer_id TEXT NOT NULL,
                PRIMARY KEY (tx_id, peer_id)
            )
            """.trimIndent()
        )
    }

    override fun contains(eventId: String): Boolean = synchronized(lock) {
        readableDatabase.query(
            TABLE_UPLINKS,
            arrayOf("1"),
            "event_id = ?",
            arrayOf(eventId),
            null,
            null,
            null,
            "1"
        ).use { it.moveToFirst() }
    }

    override fun countTotal(): Int = synchronized(lock) {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE_UPLINKS", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    override fun countForDepositor(depositorPeerId: String): Int = synchronized(lock) {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM $TABLE_UPLINKS WHERE depositor_peer_id = ?",
            arrayOf(depositorPeerId)
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    override fun enqueue(
        depositorPeerId: String,
        event: NostrEvent,
        queuedAtMs: Long,
        maxTotal: Int,
        maxPerDepositor: Int
    ): Boolean = synchronized(lock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val alreadyExists = db.query(
                TABLE_UPLINKS,
                arrayOf("1"),
                "event_id = ?",
                arrayOf(event.id),
                null,
                null,
                null,
                "1"
            ).use { it.moveToFirst() }
            if (alreadyExists) return false

            val fromDepositor = db.rawQuery(
                "SELECT COUNT(*) FROM $TABLE_UPLINKS WHERE depositor_peer_id = ?",
                arrayOf(depositorPeerId)
            ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
            if (fromDepositor >= maxPerDepositor) return false

            val total = db.rawQuery("SELECT COUNT(*) FROM $TABLE_UPLINKS", null)
                .use { if (it.moveToFirst()) it.getInt(0) else 0 }
            val overflow = total - maxTotal + 1
            if (overflow > 0) {
                db.execSQL(
                    """
                    DELETE FROM $TABLE_UPLINKS
                    WHERE event_id IN (
                        SELECT event_id FROM $TABLE_UPLINKS
                        ORDER BY queued_at_ms ASC, rowid ASC
                        LIMIT ?
                    )
                    """.trimIndent(),
                    arrayOf(overflow.toString())
                )
            }

            val values = ContentValues().apply {
                put("event_id", event.id)
                put("depositor_peer_id", depositorPeerId)
                put("pubkey", event.pubkey.lowercase())
                put("kind", event.kind)
                put("created_at", event.createdAt)
                put("event_json", event.toJsonString())
                put("queued_at_ms", queuedAtMs)
                put("accepted_relays", "[]")
                put("rejected_relays", "[]")
            }
            val inserted = db.insertWithOnConflict(
                TABLE_UPLINKS,
                null,
                values,
                SQLiteDatabase.CONFLICT_IGNORE
            )
            if (inserted == -1L) return false
            db.setTransactionSuccessful()
            true
        } finally {
            db.endTransaction()
        }
    }

    override fun listUplinks(): List<GatewayUplinkStorage.StoredUplink> = synchronized(lock) {
        val out = ArrayList<GatewayUplinkStorage.StoredUplink>()
        readableDatabase.query(
            TABLE_UPLINKS,
            arrayOf("depositor_peer_id", "event_json", "queued_at_ms", "accepted_relays", "rejected_relays"),
            null,
            null,
            null,
            null,
            "queued_at_ms ASC, rowid ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val ev = NostrEvent.fromJsonString(cursor.getString(1)) ?: continue
                out += GatewayUplinkStorage.StoredUplink(
                    depositorPeerId = cursor.getString(0),
                    event = ev,
                    queuedAtMs = cursor.getLong(2),
                    acceptedRelays = decodeRelaySet(cursor.getString(3)),
                    rejectedRelays = decodeRelaySet(cursor.getString(4))
                )
            }
        }
        out
    }

    override fun recordRelayOk(
        eventId: String,
        relayUrl: String,
        accepted: Boolean,
        minAcceptedRelays: Int
    ): GatewayUplinkStorage.StoredUplink? = synchronized(lock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            var row: GatewayUplinkStorage.StoredUplink? = null
            db.query(
                TABLE_UPLINKS,
                arrayOf("depositor_peer_id", "event_json", "queued_at_ms", "accepted_relays", "rejected_relays"),
                "event_id = ?",
                arrayOf(eventId),
                null,
                null,
                null
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    val ev = NostrEvent.fromJsonString(cursor.getString(1))
                    if (ev != null) {
                        row = GatewayUplinkStorage.StoredUplink(
                            depositorPeerId = cursor.getString(0),
                            event = ev,
                            queuedAtMs = cursor.getLong(2),
                            acceptedRelays = decodeRelaySet(cursor.getString(3)),
                            rejectedRelays = decodeRelaySet(cursor.getString(4))
                        )
                    }
                }
            }
            val cur = row ?: return null
            val nextAccepted = cur.acceptedRelays.toMutableSet()
            val nextRejected = cur.rejectedRelays.toMutableSet()
            if (accepted) {
                nextAccepted += relayUrl
                nextRejected -= relayUrl
                if (nextAccepted.size >= minAcceptedRelays) {
                    db.delete(TABLE_UPLINKS, "event_id = ?", arrayOf(eventId))
                    db.setTransactionSuccessful()
                    return cur.copy(acceptedRelays = nextAccepted, rejectedRelays = nextRejected)
                }
            } else {
                nextRejected += relayUrl
            }
            val values = ContentValues().apply {
                put("accepted_relays", gson.toJson(nextAccepted.toList()))
                put("rejected_relays", gson.toJson(nextRejected.toList()))
            }
            db.update(TABLE_UPLINKS, values, "event_id = ?", arrayOf(eventId))
            db.setTransactionSuccessful()
            cur.copy(acceptedRelays = nextAccepted, rejectedRelays = nextRejected)
        } finally {
            db.endTransaction()
        }
    }

    override fun remove(eventId: String) {
        synchronized(lock) {
            writableDatabase.delete(TABLE_UPLINKS, "event_id = ?", arrayOf(eventId))
        }
    }

    override fun pruneExpired(nowMs: Long, maxAgeMs: Long): Int = synchronized(lock) {
        val cutoff = nowMs - maxAgeMs
        writableDatabase.delete(TABLE_UPLINKS, "queued_at_ms < ?", arrayOf(cutoff.toString()))
    }

    override fun clearAll() {
        synchronized(lock) {
            writableDatabase.delete(TABLE_UPLINKS, null, null)
        }
    }

    override fun getKaspaHandoffGateways(txId: String): Set<String> = synchronized(lock) {
        val out = HashSet<String>()
        readableDatabase.query(
            TABLE_KASPA_HANDOFF_GATEWAYS,
            arrayOf("peer_id"),
            "tx_id = ?",
            arrayOf(txId.trim().lowercase()),
            null,
            null,
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(c.getString(0))
            }
        }
        out
    }

    override fun addKaspaHandoffGateway(txId: String, peerId: String) {
        synchronized(lock) {
            val cv = ContentValues().apply {
                put("tx_id", txId.trim().lowercase())
                put("peer_id", peerId)
            }
            writableDatabase.insertWithOnConflict(
                TABLE_KASPA_HANDOFF_GATEWAYS,
                null,
                cv,
                SQLiteDatabase.CONFLICT_IGNORE
            )
        }
    }

    override fun removeKaspaHandoffGateway(txId: String, peerId: String) {
        synchronized(lock) {
            writableDatabase.delete(
                TABLE_KASPA_HANDOFF_GATEWAYS,
                "tx_id = ? AND peer_id = ?",
                arrayOf(txId.trim().lowercase(), peerId)
            )
        }
    }

    override fun clearKaspaHandoffGateways() {
        synchronized(lock) {
            writableDatabase.delete(TABLE_KASPA_HANDOFF_GATEWAYS, null, null)
        }
    }

    private fun decodeRelaySet(json: String?): Set<String> {
        if (json.isNullOrBlank()) return emptySet()
        return try {
            val list: List<String> = gson.fromJson(json, stringListType) ?: emptyList()
            list.toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }
}
