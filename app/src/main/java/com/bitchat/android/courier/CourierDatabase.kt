package com.bitchat.android.courier

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.bitchat.android.protocol.PrekeyBundle
import org.json.JSONArray
import org.json.JSONObject

/**
 * SQLite persistence for peer prekey bundles, carried courier envelopes, opened courier message
 * dedup, and bridge drop dedup. Encrypted payloads are already opaque Noise X ciphertexts or SHA-256
 * hashes; all tables use `PRAGMA secure_delete = ON` and are erased on panic wipe.
 */
class CourierDatabase(
    context: Context,
    private val databaseName: String = DEFAULT_DATABASE_NAME
) : SQLiteOpenHelper(context.applicationContext, databaseName, null, DATABASE_VERSION) {

    data class StoredPrekeyBundleRow(
        val noiseKeyHex: String,
        val prekeys: List<PrekeyBundle.Prekey>,
        val generatedAt: ULong,
        val updatedAtMs: Long,
        val assignments: MutableMap<String, UInt>
    )

    data class StoredEnvelopeRow(
        val ciphertextHash: String,
        val recipientTag: ByteArray,
        val expiryMs: Long,
        val ciphertext: ByteArray,
        val depositorNoiseKey: ByteArray,
        val storedAtMs: Long,
        val tier: CourierDepositTier,
        val copies: Int,
        val sprayedToHex: MutableSet<String>,
        val lastRemoteHandoverMs: Long?,
        val lastBridgePublishMs: Long?,
        val prekeyID: UInt?
    )

    private val lock = Any()
    private val appContext = context.applicationContext

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.rawQuery("PRAGMA secure_delete = ON", null).use { if (it.moveToFirst()) Unit }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS prekey_bundles (
                noise_key_hex TEXT PRIMARY KEY NOT NULL,
                prekeys_json TEXT NOT NULL,
                generated_at INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                assignments_json TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS carried_envelopes (
                ciphertext_hash TEXT PRIMARY KEY NOT NULL,
                recipient_tag BLOB NOT NULL,
                expiry_ms INTEGER NOT NULL,
                ciphertext BLOB NOT NULL,
                depositor_noise_key BLOB NOT NULL,
                stored_at_ms INTEGER NOT NULL,
                tier TEXT NOT NULL,
                copies INTEGER NOT NULL,
                sprayed_to_json TEXT NOT NULL,
                last_remote_handover_ms INTEGER,
                last_bridge_publish_ms INTEGER,
                prekey_id INTEGER
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS opened_courier_messages (
                message_id TEXT PRIMARY KEY NOT NULL,
                opened_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS bridge_drop_dedup (
                entry_type TEXT NOT NULL,
                entry_key TEXT NOT NULL,
                recorded_at_ms INTEGER NOT NULL,
                PRIMARY KEY (entry_type, entry_key)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    // ------------------------------------------------------------ Prekey Bundles

    fun loadAllPrekeyBundles(): List<StoredPrekeyBundleRow> = synchronized(lock) {
        val rows = ArrayList<StoredPrekeyBundleRow>()
        readableDatabase.query(
            "prekey_bundles",
            arrayOf("noise_key_hex", "prekeys_json", "generated_at", "updated_at_ms", "assignments_json"),
            null, null, null, null, null
        ).use { c ->
            while (c.moveToNext()) {
                val noiseHex = c.getString(0)
                val prekeys = decodePrekeys(c.getString(1)) ?: continue
                val generatedAt = c.getLong(2).coerceAtLeast(0L).toULong()
                val updatedAt = c.getLong(3)
                val assignments = decodeAssignments(c.getString(4))
                rows += StoredPrekeyBundleRow(noiseHex, prekeys, generatedAt, updatedAt, assignments)
            }
        }
        rows
    }

    fun upsertPrekeyBundle(row: StoredPrekeyBundleRow) = synchronized(lock) {
        val cv = ContentValues().apply {
            put("noise_key_hex", row.noiseKeyHex)
            put("prekeys_json", encodePrekeys(row.prekeys))
            put("generated_at", row.generatedAt.toLong())
            put("updated_at_ms", row.updatedAtMs)
            put("assignments_json", encodeAssignments(row.assignments))
        }
        writableDatabase.insertWithOnConflict("prekey_bundles", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deletePrekeyBundles(noiseKeysHex: Collection<String>) = synchronized(lock) {
        if (noiseKeysHex.isEmpty()) return@synchronized
        val db = writableDatabase
        db.beginTransaction()
        try {
            noiseKeysHex.forEach { keyHex ->
                db.delete("prekey_bundles", "noise_key_hex = ?", arrayOf(keyHex))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun clearPrekeyBundles() = synchronized(lock) {
        writableDatabase.delete("prekey_bundles", null, null)
    }

    // ------------------------------------------------------------ Carried Envelopes

    fun loadAllCarriedEnvelopes(): List<StoredEnvelopeRow> = synchronized(lock) {
        val rows = ArrayList<StoredEnvelopeRow>()
        readableDatabase.query(
            "carried_envelopes",
            arrayOf(
                "ciphertext_hash", "recipient_tag", "expiry_ms", "ciphertext",
                "depositor_noise_key", "stored_at_ms", "tier", "copies",
                "sprayed_to_json", "last_remote_handover_ms", "last_bridge_publish_ms", "prekey_id"
            ),
            null, null, null, null, "stored_at_ms ASC"
        ).use { c ->
            while (c.moveToNext()) {
                val tier = runCatching { CourierDepositTier.valueOf(c.getString(6)) }.getOrNull()
                    ?: CourierDepositTier.VERIFIED
                rows += StoredEnvelopeRow(
                    ciphertextHash = c.getString(0),
                    recipientTag = c.getBlob(1),
                    expiryMs = c.getLong(2),
                    ciphertext = c.getBlob(3),
                    depositorNoiseKey = c.getBlob(4),
                    storedAtMs = c.getLong(5),
                    tier = tier,
                    copies = c.getInt(7),
                    sprayedToHex = decodeStringSet(c.getString(8)),
                    lastRemoteHandoverMs = if (c.isNull(9)) null else c.getLong(9),
                    lastBridgePublishMs = if (c.isNull(10)) null else c.getLong(10),
                    prekeyID = if (c.isNull(11)) null else c.getLong(11).toUInt()
                )
            }
        }
        rows
    }

    fun upsertCarriedEnvelope(row: StoredEnvelopeRow) = synchronized(lock) {
        val cv = ContentValues().apply {
            put("ciphertext_hash", row.ciphertextHash)
            put("recipient_tag", row.recipientTag)
            put("expiry_ms", row.expiryMs)
            put("ciphertext", row.ciphertext)
            put("depositor_noise_key", row.depositorNoiseKey)
            put("stored_at_ms", row.storedAtMs)
            put("tier", row.tier.name)
            put("copies", row.copies)
            put("sprayed_to_json", encodeStringSet(row.sprayedToHex))
            if (row.lastRemoteHandoverMs == null) putNull("last_remote_handover_ms") else put("last_remote_handover_ms", row.lastRemoteHandoverMs)
            if (row.lastBridgePublishMs == null) putNull("last_bridge_publish_ms") else put("last_bridge_publish_ms", row.lastBridgePublishMs)
            if (row.prekeyID == null) putNull("prekey_id") else put("prekey_id", row.prekeyID.toLong())
        }
        writableDatabase.insertWithOnConflict("carried_envelopes", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteCarriedEnvelopes(hashes: Collection<String>) = synchronized(lock) {
        if (hashes.isEmpty()) return@synchronized
        val db = writableDatabase
        db.beginTransaction()
        try {
            hashes.forEach { hash ->
                db.delete("carried_envelopes", "ciphertext_hash = ?", arrayOf(hash))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun clearCarriedEnvelopes() = synchronized(lock) {
        writableDatabase.delete("carried_envelopes", null, null)
    }

    // ------------------------------------------------------------ Opened Courier Messages

    fun recordOpenedMessageIfNew(messageID: String, nowMs: Long, ttlMs: Long = 24L * 3600L * 1000L): Boolean =
        synchronized(lock) {
            val db = writableDatabase
            val cutoff = nowMs - ttlMs
            db.delete("opened_courier_messages", "opened_at_ms < ?", arrayOf(cutoff.toString()))
            db.rawQuery(
                "SELECT 1 FROM opened_courier_messages WHERE message_id = ?",
                arrayOf(messageID)
            ).use { if (it.moveToFirst()) return@synchronized false }
            val cv = ContentValues().apply {
                put("message_id", messageID)
                put("opened_at_ms", nowMs)
            }
            db.insertWithOnConflict("opened_courier_messages", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            true
        }

    // ------------------------------------------------------------ Bridge Drop Dedup

    fun loadBridgeDropDedup(nowMs: Long, ttlMs: Long): Map<String, MutableMap<String, Long>> =
        synchronized(lock) {
            val cutoff = nowMs - ttlMs
            val db = writableDatabase
            db.delete("bridge_drop_dedup", "recorded_at_ms < ?", arrayOf(cutoff.toString()))
            val out = LinkedHashMap<String, MutableMap<String, Long>>()
            db.query(
                "bridge_drop_dedup",
                arrayOf("entry_type", "entry_key", "recorded_at_ms"),
                null, null, null, null, null
            ).use { c ->
                while (c.moveToNext()) {
                    val map = out.getOrPut(c.getString(0)) { LinkedHashMap() }
                    map[c.getString(1)] = c.getLong(2)
                }
            }
            out
        }

    fun upsertBridgeDropDedup(entryType: String, entryKey: String, recordedAtMs: Long) =
        synchronized(lock) {
            val cv = ContentValues().apply {
                put("entry_type", entryType)
                put("entry_key", entryKey)
                put("recorded_at_ms", recordedAtMs)
            }
            writableDatabase.insertWithOnConflict("bridge_drop_dedup", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }

    fun deleteBridgeDropEntries(entryType: String, keys: Collection<String>) = synchronized(lock) {
        if (keys.isEmpty()) return@synchronized
        val db = writableDatabase
        db.beginTransaction()
        try {
            keys.forEach { key ->
                db.delete("bridge_drop_dedup", "entry_type = ? AND entry_key = ?", arrayOf(entryType, key))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun clearBridgeDropDedup() = synchronized(lock) {
        writableDatabase.delete("bridge_drop_dedup", null, null)
    }

    fun wipeAll() = synchronized(lock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("prekey_bundles", null, null)
            db.delete("carried_envelopes", null, null)
            db.delete("opened_courier_messages", null, null)
            db.delete("bridge_drop_dedup", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        runCatching { db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { } }
        runCatching { db.rawQuery("PRAGMA incremental_vacuum", null).use { } }
    }

    fun destroyStorage() = synchronized(lock) {
        runCatching { wipeAll() }
        runCatching { close() }
        appContext.deleteDatabase(databaseName)
    }

    private fun encodePrekeys(prekeys: List<PrekeyBundle.Prekey>): String {
        val arr = JSONArray()
        prekeys.forEach { pk ->
            arr.put(JSONObject().apply {
                put("id", pk.id.toLong())
                put("pub", pk.publicKey.joinToString("") { "%02x".format(it) })
            })
        }
        return arr.toString()
    }

    private fun decodePrekeys(json: String): List<PrekeyBundle.Prekey>? = runCatching {
        val arr = JSONArray(json)
        val out = ArrayList<PrekeyBundle.Prekey>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val id = obj.getLong("id").toUInt()
            val pub = hexToBytes(obj.getString("pub")) ?: return null
            if (pub.size != PrekeyBundle.KEY_LENGTH) return null
            out.add(PrekeyBundle.Prekey(id, pub))
        }
        out
    }.getOrNull()

    private fun encodeAssignments(map: Map<String, UInt>): String {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v.toLong()) }
        return obj.toString()
    }

    private fun decodeAssignments(json: String): MutableMap<String, UInt> = runCatching {
        val obj = JSONObject(json)
        val out = LinkedHashMap<String, UInt>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = obj.getLong(k).toUInt()
        }
        out
    }.getOrElse { LinkedHashMap() }

    private fun encodeStringSet(set: Set<String>): String {
        val arr = JSONArray()
        set.forEach { arr.put(it) }
        return arr.toString()
    }

    private fun decodeStringSet(json: String): MutableSet<String> = runCatching {
        val arr = JSONArray(json)
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) out.add(arr.getString(i))
        out
    }.getOrElse { LinkedHashSet() }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val b = hex.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
            out[i] = b.toByte()
        }
        return out
    }

    companion object {
        const val DEFAULT_DATABASE_NAME = "courier_store.db"
        private const val DATABASE_VERSION = 1

        @Volatile
        private var instance: CourierDatabase? = null

        fun getInstance(context: Context): CourierDatabase =
            instance ?: synchronized(this) {
                instance ?: CourierDatabase(context.applicationContext).also { instance = it }
            }

        internal fun resetForTests() {
            synchronized(this) {
                runCatching { instance?.close() }
                instance = null
            }
        }
    }
}
