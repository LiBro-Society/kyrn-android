package com.bitchat.android.kaspa

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.RawTransaction
import com.bitchat.android.kaspa.core.ScriptPublicKey
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import com.bitchat.android.kaspa.core.UtxoMath
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken

enum class PaymentEndReason {
    NEVER_LEFT,
    CLEAN_REJECT,
    SPENT_ELSEWHERE,
    DEPENDENCY,
    UNCERTAIN,
    REJECTED_AFTER_LEAVING
}

enum class PaymentStatus(val label: String) {
    SIGNED_OFFLINE("Signed (waiting for internet)"),
    SENT("Sent"),
    OUTCOME_UNKNOWN("Checking..."),
    NOT_CONFIRMED("Not confirmed"),
    ACCEPTED("Accepted"),
    CONFIRMED("Confirmed"),
    EXPIRED("Expired"),
    FAILED("Failed");

    val isActive: Boolean
        get() = this == SIGNED_OFFLINE || this == SENT || this == OUTCOME_UNKNOWN || this == NOT_CONFIRMED || this == ACCEPTED
}

data class PaymentRecord(
    val id: String,
    val txId: String,
    val fromAddress: String,
    val toAddress: String,
    val amountSompi: Long,
    val feeSompi: Long,
    val status: PaymentStatus,
    val statusDetail: String? = null,
    val rawTxJson: String? = null,
    val inputOutpoints: List<String> = emptyList(),
    val recipientName: String? = null,
    val tipPostId: String? = null,
    val tipRecipientPubkey: String? = null,
    val tipPublished: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = createdAtMs,
    val broadcastAtMs: Long? = null,
    val endReason: PaymentEndReason? = null,
    val leftPhoneAtMs: Long? = null,
    val handedOffAtMs: Long? = null,
    val acceptedAtMs: Long? = null,
    val changeUtxo: UtxoEntry? = null,
    val relayVerifiedAtMs: Long? = null,
    val relayRefuted: Boolean = false
) {
    /**
     * True when pinned M-of-N witness receipt(s) verified this outgoing payment offline and
     * direct Kaspa REST has neither directly confirmed nor refuted it yet.
     */
    val isRelayVerified: Boolean
        get() = relayVerifiedAtMs != null && !relayRefuted && (
            status == PaymentStatus.SIGNED_OFFLINE ||
                status == PaymentStatus.SENT ||
                status == PaymentStatus.OUTCOME_UNKNOWN ||
                status == PaymentStatus.ACCEPTED
            )
}

data class WalletStateCache(
    val address: String,
    val cachedBalanceSompi: Long,
    val cachedFeeRate: Long,
    val hasReceivedFunds: Boolean,
    val updatedAtMs: Long,
    val lastTransactionsCount: Int? = null
)

/**
 * Display-only record of KAS received by the wallet address from chain history.
 * Must NEVER feed wallet balance, coin selection, UTXO holds, or pending change.
 */
data class ReceivedPaymentRecord(
    val txId: String,
    val address: String,
    val amountSompi: Long,
    val senderAddress: String? = null,
    val blockTimeMs: Long,
    val isAccepted: Boolean
)

data class HeldOutpointRecord(
    val outpointKey: String,
    val address: String,
    val reason: String,
    val txId: String,
    val createdAtMs: Long,
    val expiresAtMs: Long?
)

data class VerifiedTipReceiptCache(
    val eventId: String,
    val txId: String,
    val postId: String,
    val recipientPubkey: String,
    val recipientAddress: String,
    val amountSompi: Long,
    val verified: Boolean,
    val checkedAtMs: Long,
    val senderPubkey: String? = null,
    val supersededEventId: String? = null
)

/**
 * Persistent SQLite store for offline UTXO cache, reserved/held outpoints (including unknown
 * submit outcomes so they are never rebuilt with different inputs), signed-offline transactions,
 * payment lifecycle history, and verified kind-9736 tip receipts.
 */
open class KaspaDatabase protected constructor(
    context: Context,
    inMemory: Boolean,
    dbName: String? = if (inMemory) null else DB_NAME
) : SQLiteOpenHelper(
    context,
    dbName,
    null,
    DB_VERSION
) {
    internal val lock = Any()
    private val gson: Gson = GsonBuilder()
        .registerTypeAdapterFactory(UtxoMath.RestUtxoGuard)
        .create()
    private val stringListType = object : TypeToken<List<String>>() {}.type

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE cached_utxos (
                outpoint_key TEXT PRIMARY KEY,
                address TEXT NOT NULL,
                json TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_cached_utxos_addr ON cached_utxos(address)")

        db.execSQL(
            """
            CREATE TABLE payment_records (
                id TEXT PRIMARY KEY,
                tx_id TEXT UNIQUE NOT NULL,
                from_address TEXT NOT NULL,
                to_address TEXT NOT NULL,
                amount_sompi INTEGER NOT NULL,
                fee_sompi INTEGER NOT NULL,
                status TEXT NOT NULL,
                status_detail TEXT,
                raw_tx_json TEXT,
                input_outpoints_json TEXT NOT NULL,
                recipient_name TEXT,
                tip_post_id TEXT,
                tip_recipient_pubkey TEXT,
                tip_published INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                broadcast_at_ms INTEGER,
                end_reason TEXT,
                left_phone_at_ms INTEGER,
                handed_off_at_ms INTEGER,
                accepted_at_ms INTEGER,
                change_json TEXT,
                relay_verified_at_ms INTEGER,
                relay_refuted INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_payment_records_created ON payment_records(created_at_ms DESC)")

        db.execSQL(
            """
            CREATE TABLE wallet_state_cache (
                address TEXT PRIMARY KEY,
                cached_balance_sompi INTEGER NOT NULL,
                cached_fee_rate INTEGER NOT NULL,
                has_received_funds INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                last_tx_count INTEGER
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE verified_tip_receipts (
                event_id TEXT PRIMARY KEY,
                tx_id TEXT NOT NULL,
                post_id TEXT NOT NULL,
                recipient_pubkey TEXT NOT NULL,
                recipient_address TEXT NOT NULL,
                amount_sompi INTEGER NOT NULL,
                verified INTEGER NOT NULL,
                checked_at_ms INTEGER NOT NULL,
                sender_pubkey TEXT,
                superseded_event_id TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE UNIQUE INDEX idx_verified_tip_txid ON verified_tip_receipts(tx_id) WHERE verified = 1")

        // DISPLAY ONLY: never feed this table into balance, coin selection, UTXO holds, or pending change.
        db.execSQL(
            """
            CREATE TABLE received_payments (
                tx_id TEXT NOT NULL,
                address TEXT NOT NULL,
                amount_sompi INTEGER NOT NULL,
                sender_address TEXT,
                block_time_ms INTEGER NOT NULL,
                is_accepted INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (address, tx_id)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_received_payments_addr_time ON received_payments(address, block_time_ms DESC)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS utxo_covenant_checks (
                address TEXT NOT NULL,
                outpoint_key TEXT NOT NULL,
                is_plain_kas INTEGER NOT NULL,
                checked_at_ms INTEGER NOT NULL,
                PRIMARY KEY (address, outpoint_key)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE payment_records ADD COLUMN broadcast_at_ms INTEGER")
            db.execSQL(
                """
                UPDATE payment_records
                SET broadcast_at_ms = updated_at_ms
                WHERE status IN ('SENT', 'OUTCOME_UNKNOWN', 'ACCEPTED', 'CONFIRMED', 'NOT_CONFIRMED')
                """.trimIndent()
            )
        }
        if (oldVersion < 3) {
            db.execSQL(
                """
                DELETE FROM verified_tip_receipts
                WHERE verified = 1 AND rowid NOT IN (
                    SELECT MIN(rowid) FROM verified_tip_receipts WHERE verified = 1 GROUP BY tx_id
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_verified_tip_txid ON verified_tip_receipts(tx_id) WHERE verified = 1")
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE wallet_state_cache ADD COLUMN last_tx_count INTEGER")
            db.execSQL("ALTER TABLE verified_tip_receipts ADD COLUMN sender_pubkey TEXT")
            // DISPLAY ONLY: never feed this table into balance, coin selection, UTXO holds, or pending change.
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS received_payments (
                    tx_id TEXT NOT NULL,
                    address TEXT NOT NULL,
                    amount_sompi INTEGER NOT NULL,
                    sender_address TEXT,
                    block_time_ms INTEGER NOT NULL,
                    is_accepted INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (address, tx_id)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_received_payments_addr_time ON received_payments(address, block_time_ms DESC)")
        }
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE pending_change_utxos ADD COLUMN spent_by_tx_id TEXT")
        }
        if (oldVersion < 6) {
            db.execSQL("ALTER TABLE payment_records ADD COLUMN end_reason TEXT")
            db.execSQL("ALTER TABLE payment_records ADD COLUMN left_phone_at_ms INTEGER")
            db.execSQL("ALTER TABLE payment_records ADD COLUMN handed_off_at_ms INTEGER")
            db.execSQL("ALTER TABLE payment_records ADD COLUMN accepted_at_ms INTEGER")
            db.execSQL("ALTER TABLE payment_records ADD COLUMN change_json TEXT")
            migrateV5ToV6(db)
        }
        if (oldVersion < 7) {
            db.execSQL("DROP TABLE IF EXISTS held_outpoints")
            db.execSQL("DROP TABLE IF EXISTS pending_change_utxos")
        }
        if (oldVersion < 8) {
            db.execSQL("ALTER TABLE verified_tip_receipts ADD COLUMN superseded_event_id TEXT")
        }
        if (oldVersion < 9) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS utxo_covenant_checks (
                    address TEXT NOT NULL,
                    outpoint_key TEXT NOT NULL,
                    is_plain_kas INTEGER NOT NULL,
                    checked_at_ms INTEGER NOT NULL,
                    PRIMARY KEY (address, outpoint_key)
                )
                """.trimIndent()
            )
        }
        if (oldVersion < 10) {
            db.execSQL("ALTER TABLE payment_records ADD COLUMN relay_verified_at_ms INTEGER")
            db.execSQL("ALTER TABLE payment_records ADD COLUMN relay_refuted INTEGER NOT NULL DEFAULT 0")
        }
    }

    private fun migrateV5ToV6(db: SQLiteDatabase) {
        data class LegacyRow(
            val txId: String,
            val fromAddress: String,
            val status: PaymentStatus,
            val statusDetail: String?,
            val rawTxJson: String?,
            val updatedAtMs: Long,
            val broadcastAtMs: Long?
        )

        val rows = mutableListOf<LegacyRow>()
        db.rawQuery(
            "SELECT tx_id, from_address, status, status_detail, raw_tx_json, updated_at_ms, broadcast_at_ms FROM payment_records",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val broadcastAtMs = if (!c.isNull(6)) c.getLong(6) else null
                rows += LegacyRow(
                    txId = c.getString(0),
                    fromAddress = c.getString(1),
                    status = runCatching { PaymentStatus.valueOf(c.getString(2)) }.getOrDefault(PaymentStatus.FAILED),
                    statusDetail = if (!c.isNull(3)) c.getString(3) else null,
                    rawTxJson = if (!c.isNull(4)) c.getString(4) else null,
                    updatedAtMs = c.getLong(5),
                    broadcastAtMs = broadcastAtMs
                )
            }
        }

        val pendingChangeByTx = mutableMapOf<String, String>()
        val hasPendingTable = db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type='table' AND name='pending_change_utxos'",
            null
        ).use { it.moveToFirst() }
        if (hasPendingTable) {
            db.rawQuery("SELECT outpoint_key, json FROM pending_change_utxos", null).use { c ->
                while (c.moveToNext()) {
                    val key = c.getString(0).trim().lowercase()
                    val json = c.getString(1)
                    val txPrefix = key.substringBefore(':', "")
                    if (txPrefix.isNotEmpty() && txPrefix !in pendingChangeByTx) {
                        val valid = runCatching { gson.fromJson(json, UtxoEntry::class.java) }.getOrNull()
                        if (valid != null) {
                            pendingChangeByTx[txPrefix] = gson.toJson(valid)
                        }
                    }
                }
            }
        }

        for (row in rows) {
            val txLower = row.txId.trim().lowercase()
            val normAddr = row.fromAddress.trim().lowercase()
            val endReason = when (row.status) {
                PaymentStatus.EXPIRED -> when {
                    row.statusDetail == KaspaWalletEngine.SPENT_ELSEWHERE_MESSAGE ||
                        row.statusDetail == KaspaWalletEngine.LEGACY_SPENT_ELSEWHERE_MESSAGE -> PaymentEndReason.SPENT_ELSEWHERE
                    row.statusDetail == KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE ||
                        row.statusDetail == "May have gone through. Check before paying again." -> PaymentEndReason.UNCERTAIN
                    row.broadcastAtMs == null -> PaymentEndReason.NEVER_LEFT
                    else -> PaymentEndReason.UNCERTAIN
                }
                PaymentStatus.FAILED -> when {
                    row.statusDetail == KaspaWalletEngine.DEPENDENCY_FAILED_MESSAGE -> PaymentEndReason.DEPENDENCY
                    row.broadcastAtMs == null -> PaymentEndReason.CLEAN_REJECT
                    else -> PaymentEndReason.REJECTED_AFTER_LEAVING
                }
                else -> null
            }
            val acceptedAtMs = if (row.status == PaymentStatus.ACCEPTED || row.status == PaymentStatus.CONFIRMED) {
                row.updatedAtMs
            } else {
                null
            }
            var changeJson = pendingChangeByTx[txLower]
            if (changeJson == null && row.rawTxJson != null) {
                val rawTx = deserializeRawTx(row.rawTxJson)
                val ownScriptHex = runCatching { KaspaAddress.getScriptPublicKey(normAddr) }.getOrNull()
                if (rawTx != null && ownScriptHex != null) {
                    val idx = rawTx.outputs.indexOfFirst {
                        it.scriptPublicKey.scriptPublicKey.equals(ownScriptHex, ignoreCase = true)
                    }
                    if (idx >= 0) {
                        val out = rawTx.outputs[idx]
                        val entry = UtxoEntry(
                            address = normAddr,
                            outpoint = Outpoint(txLower, idx),
                            utxoEntry = UtxoData(
                                amount = out.amount,
                                scriptPublicKey = ScriptPublicKey(out.scriptPublicKey.scriptPublicKey),
                                blockDaaScore = 0L,
                                isCoinbase = false
                            )
                        )
                        changeJson = gson.toJson(entry)
                    }
                }
            }

            val cv = ContentValues().apply {
                if (endReason != null) put("end_reason", endReason.name) else putNull("end_reason")
                if (row.broadcastAtMs != null) put("left_phone_at_ms", row.broadcastAtMs) else putNull("left_phone_at_ms")
                putNull("handed_off_at_ms")
                if (acceptedAtMs != null) put("accepted_at_ms", acceptedAtMs) else putNull("accepted_at_ms")
                if (changeJson != null) put("change_json", changeJson) else putNull("change_json")
            }
            db.update("payment_records", cv, "tx_id = ?", arrayOf(row.txId))
        }
    }

    // --- Cached UTXOs ---------------------------------------------------------------

    fun replaceCachedUtxos(address: String, utxos: List<UtxoEntry>, nowMs: Long = System.currentTimeMillis()) =
        synchronized(lock) {
            val norm = address.trim().lowercase()
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.delete("cached_utxos", "address = ?", arrayOf(norm))
                for (utxo in utxos) {
                    val cv = ContentValues().apply {
                        put("outpoint_key", PendingSpentOutpoints.outpointKey(utxo.outpoint))
                        put("address", norm)
                        put("json", gson.toJson(utxo))
                        put("updated_at_ms", nowMs)
                    }
                    db.insertWithOnConflict("cached_utxos", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

    fun getCachedUtxos(address: String): List<UtxoEntry> = synchronized(lock) {
        val norm = address.trim().lowercase()
        val out = mutableListOf<UtxoEntry>()
        readableDatabase.rawQuery(
            "SELECT json FROM cached_utxos WHERE address = ?",
            arrayOf(norm)
        ).use { c ->
            while (c.moveToNext()) {
                runCatching { gson.fromJson(c.getString(0), UtxoEntry::class.java) }.getOrNull()?.let { out += it }
            }
        }
        out
    }

    // --- UTXO Covenant Checks -------------------------------------------------------

    fun getUtxoCovenantCheck(address: String, outpointKey: String): Boolean? = synchronized(lock) {
        val normAddr = address.trim().lowercase()
        val normKey = outpointKey.trim().lowercase()
        if (normAddr.isEmpty() || normKey.isEmpty()) return@synchronized null
        readableDatabase.rawQuery(
            "SELECT is_plain_kas FROM utxo_covenant_checks WHERE address = ? AND outpoint_key = ? LIMIT 1",
            arrayOf(normAddr, normKey)
        ).use { c ->
            if (c.moveToFirst()) c.getInt(0) == 1 else null
        }
    }

    fun getUtxoCovenantChecks(address: String, outpointKeys: Collection<String>): Map<String, Boolean> = synchronized(lock) {
        val normAddr = address.trim().lowercase()
        if (normAddr.isEmpty()) return@synchronized emptyMap()
        val clean = outpointKeys.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return@synchronized emptyMap()
        val out = linkedMapOf<String, Boolean>()
        for (chunk in clean.chunked(500)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = Array(chunk.size + 1) { idx -> if (idx == 0) normAddr else chunk[idx - 1] }
            readableDatabase.rawQuery(
                "SELECT outpoint_key, is_plain_kas FROM utxo_covenant_checks WHERE address = ? AND outpoint_key IN ($placeholders)",
                args
            ).use { c ->
                while (c.moveToNext()) {
                    out[c.getString(0).lowercase()] = c.getInt(1) == 1
                }
            }
        }
        out
    }

    fun putUtxoCovenantCheck(
        address: String,
        outpointKey: String,
        isPlainKas: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) = synchronized(lock) {
        val normAddr = address.trim().lowercase()
        val normKey = outpointKey.trim().lowercase()
        if (normAddr.isEmpty() || normKey.isEmpty()) return@synchronized
        val cv = ContentValues().apply {
            put("address", normAddr)
            put("outpoint_key", normKey)
            put("is_plain_kas", if (isPlainKas) 1 else 0)
            put("checked_at_ms", nowMs)
        }
        writableDatabase.insertWithOnConflict("utxo_covenant_checks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun putUtxoCovenantChecks(
        address: String,
        verdicts: Map<String, Boolean>,
        nowMs: Long = System.currentTimeMillis()
    ) = synchronized(lock) {
        val normAddr = address.trim().lowercase()
        if (normAddr.isEmpty() || verdicts.isEmpty()) return@synchronized
        val db = writableDatabase
        db.beginTransaction()
        try {
            for ((rawKey, isPlainKas) in verdicts) {
                val normKey = rawKey.trim().lowercase()
                if (normKey.isEmpty()) continue
                val cv = ContentValues().apply {
                    put("address", normAddr)
                    put("outpoint_key", normKey)
                    put("is_plain_kas", if (isPlainKas) 1 else 0)
                    put("checked_at_ms", nowMs)
                }
                db.insertWithOnConflict("utxo_covenant_checks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // --- Held Outpoints (read-only over payment_records) --------------------------

    fun getActiveHeldKeys(nowMs: Long = System.currentTimeMillis()): Set<String> = synchronized(lock) {
        val out = mutableListOf<PaymentRecord>()
        readableDatabase.rawQuery(
            "SELECT * FROM payment_records WHERE status NOT IN ('FAILED', 'EXPIRED')",
            null
        ).use { c ->
            while (c.moveToNext()) out += readPayment(c)
        }
        KaspaPaymentLedger.heldInputKeysFromRows(out)
    }

    // --- Pending change UTXOs (read-only over payment_records) ----------------------

    fun getPendingChangeKeysForTx(txId: String): Set<String> = synchronized(lock) {
        val clean = txId.trim().lowercase()
        if (clean.isEmpty()) return@synchronized emptySet()
        val rec = getPaymentByTxIdInTransaction(clean) ?: return@synchronized emptySet()
        if (rec.status != PaymentStatus.SIGNED_OFFLINE &&
            rec.status != PaymentStatus.SENT &&
            rec.status != PaymentStatus.OUTCOME_UNKNOWN &&
            rec.status != PaymentStatus.ACCEPTED &&
            rec.status != PaymentStatus.CONFIRMED
        ) {
            return@synchronized emptySet()
        }
        val change = rec.changeUtxo ?: return@synchronized emptySet()
        setOf("${change.outpoint.transactionId.lowercase()}:${change.outpoint.index}")
    }

    fun getPendingChange(address: String, nowMs: Long = System.currentTimeMillis()): List<UtxoEntry> = synchronized(lock) {
        val rows = getAllPaymentsForAddress(address)
        val heldKeys = KaspaPaymentLedger.heldInputKeysFromRows(rows)
        val cachedKeys = getCachedUtxos(address).map { "${it.outpoint.transactionId.lowercase()}:${it.outpoint.index}" }.toSet()
        KaspaPaymentLedger.pendingChangeFromRows(rows, cachedKeys, heldKeys, nowMs)
    }

    // --- Payment Records ------------------------------------------------------------

    private fun paymentContentValues(record: PaymentRecord): ContentValues = ContentValues().apply {
        put("id", record.id)
        put("tx_id", record.txId.trim().lowercase())
        put("from_address", record.fromAddress.trim().lowercase())
        put("to_address", record.toAddress.trim().lowercase())
        put("amount_sompi", record.amountSompi)
        put("fee_sompi", record.feeSompi)
        put("status", record.status.name)
        put("status_detail", record.statusDetail)
        put("raw_tx_json", record.rawTxJson)
        put("input_outpoints_json", gson.toJson(record.inputOutpoints))
        put("recipient_name", record.recipientName)
        put("tip_post_id", record.tipPostId)
        put("tip_recipient_pubkey", record.tipRecipientPubkey)
        put("tip_published", if (record.tipPublished) 1 else 0)
        put("created_at_ms", record.createdAtMs)
        put("updated_at_ms", record.updatedAtMs)
        if (record.broadcastAtMs != null) put("broadcast_at_ms", record.broadcastAtMs) else putNull("broadcast_at_ms")
        if (record.endReason != null) put("end_reason", record.endReason.name) else putNull("end_reason")
        if (record.leftPhoneAtMs != null) put("left_phone_at_ms", record.leftPhoneAtMs) else putNull("left_phone_at_ms")
        if (record.handedOffAtMs != null) put("handed_off_at_ms", record.handedOffAtMs) else putNull("handed_off_at_ms")
        val resolvedAcceptedAt = record.acceptedAtMs
            ?: if (record.status == PaymentStatus.ACCEPTED || record.status == PaymentStatus.CONFIRMED) record.updatedAtMs else null
        if (resolvedAcceptedAt != null) put("accepted_at_ms", resolvedAcceptedAt) else putNull("accepted_at_ms")
        if (record.changeUtxo != null) put("change_json", gson.toJson(record.changeUtxo)) else putNull("change_json")
        if (record.relayVerifiedAtMs != null) put("relay_verified_at_ms", record.relayVerifiedAtMs) else putNull("relay_verified_at_ms")
        put("relay_refuted", if (record.relayRefuted) 1 else 0)
    }

    internal fun <T> runInLedgerTransaction(block: () -> T): T = synchronized(lock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = block()
            db.setTransactionSuccessful()
            result
        } finally {
            db.endTransaction()
        }
    }

    internal fun insertPaymentInTransaction(record: PaymentRecord): Long =
        writableDatabase.insertOrThrow("payment_records", null, paymentContentValues(record))

    internal fun replacePaymentInTransaction(record: PaymentRecord): Long =
        writableDatabase.insertWithOnConflict("payment_records", null, paymentContentValues(record), SQLiteDatabase.CONFLICT_REPLACE)

    internal fun getPaymentByTxIdInTransaction(txId: String): PaymentRecord? =
        readableDatabase.rawQuery(
            "SELECT * FROM payment_records WHERE tx_id = ? LIMIT 1",
            arrayOf(txId.trim().lowercase())
        ).use { c -> if (c.moveToFirst()) readPayment(c) else null }

    fun getPayments(limit: Int = 100): List<PaymentRecord> = synchronized(lock) {
        val out = mutableListOf<PaymentRecord>()
        readableDatabase.rawQuery(
            "SELECT * FROM payment_records ORDER BY created_at_ms DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) out += readPayment(c)
        }
        out
    }

    fun getPaymentsForAddress(address: String, limit: Int = 100): List<PaymentRecord> = synchronized(lock) {
        val clean = address.trim().lowercase()
        if (clean.isEmpty()) return@synchronized emptyList()
        val out = mutableListOf<PaymentRecord>()
        readableDatabase.rawQuery(
            "SELECT * FROM payment_records WHERE LOWER(from_address) = ? ORDER BY created_at_ms DESC LIMIT ?",
            arrayOf(clean, limit.toString())
        ).use { c ->
            while (c.moveToNext()) out += readPayment(c)
        }
        out
    }

    internal fun getAllPaymentsForAddress(address: String): List<PaymentRecord> = synchronized(lock) {
        val clean = address.trim().lowercase()
        if (clean.isEmpty()) return@synchronized emptyList()
        val out = mutableListOf<PaymentRecord>()
        readableDatabase.rawQuery(
            "SELECT * FROM payment_records WHERE LOWER(from_address) = ? ORDER BY created_at_ms ASC",
            arrayOf(clean)
        ).use { c ->
            while (c.moveToNext()) out += readPayment(c)
        }
        out
    }

    fun getPaymentByTxId(txId: String): PaymentRecord? = synchronized(lock) {
        readableDatabase.rawQuery(
            "SELECT * FROM payment_records WHERE tx_id = ? LIMIT 1",
            arrayOf(txId.trim().lowercase())
        ).use { c -> if (c.moveToFirst()) readPayment(c) else null }
    }

    fun getPaymentsByStatus(vararg statuses: PaymentStatus): List<PaymentRecord> = synchronized(lock) {
        if (statuses.isEmpty()) return@synchronized emptyList()
        val placeholders = statuses.joinToString(",") { "?" }
        val args = statuses.map { it.name }.toTypedArray()
        val out = mutableListOf<PaymentRecord>()
        readableDatabase.rawQuery(
            "SELECT * FROM payment_records WHERE status IN ($placeholders) ORDER BY created_at_ms ASC",
            args
        ).use { c ->
            while (c.moveToNext()) out += readPayment(c)
        }
        out
    }

    fun serializeRawTx(tx: RawTransaction): String = gson.toJson(tx)
    fun deserializeRawTx(json: String): RawTransaction? =
        runCatching { gson.fromJson(json, RawTransaction::class.java) }.getOrNull()

    private fun readPayment(c: android.database.Cursor): PaymentRecord {
        val inputs: List<String> = runCatching {
            gson.fromJson<List<String>>(c.getString(c.getColumnIndexOrThrow("input_outpoints_json")), stringListType)
        }.getOrNull().orEmpty()
        val broadcastCol = c.getColumnIndex("broadcast_at_ms")
        val broadcastAtMs = if (broadcastCol >= 0 && !c.isNull(broadcastCol)) c.getLong(broadcastCol) else null
        val endReasonCol = c.getColumnIndex("end_reason")
        val endReason = if (endReasonCol >= 0 && !c.isNull(endReasonCol)) {
            runCatching { PaymentEndReason.valueOf(c.getString(endReasonCol)) }.getOrNull()
        } else null
        val leftCol = c.getColumnIndex("left_phone_at_ms")
        val leftPhoneAtMs = if (leftCol >= 0 && !c.isNull(leftCol)) c.getLong(leftCol) else null
        val handedCol = c.getColumnIndex("handed_off_at_ms")
        val handedOffAtMs = if (handedCol >= 0 && !c.isNull(handedCol)) c.getLong(handedCol) else null
        val acceptedCol = c.getColumnIndex("accepted_at_ms")
        val acceptedAtMs = if (acceptedCol >= 0 && !c.isNull(acceptedCol)) c.getLong(acceptedCol) else null
        val changeCol = c.getColumnIndex("change_json")
        val changeUtxo = if (changeCol >= 0 && !c.isNull(changeCol)) {
            runCatching { gson.fromJson(c.getString(changeCol), UtxoEntry::class.java) }.getOrNull()
        } else null
        val relayVerifiedCol = c.getColumnIndex("relay_verified_at_ms")
        val relayVerifiedAtMs = if (relayVerifiedCol >= 0 && !c.isNull(relayVerifiedCol)) c.getLong(relayVerifiedCol) else null
        val relayRefutedCol = c.getColumnIndex("relay_refuted")
        val relayRefuted = relayRefutedCol >= 0 && !c.isNull(relayRefutedCol) && c.getInt(relayRefutedCol) == 1
        return PaymentRecord(
            id = c.getString(c.getColumnIndexOrThrow("id")),
            txId = c.getString(c.getColumnIndexOrThrow("tx_id")),
            fromAddress = c.getString(c.getColumnIndexOrThrow("from_address")),
            toAddress = c.getString(c.getColumnIndexOrThrow("to_address")),
            amountSompi = c.getLong(c.getColumnIndexOrThrow("amount_sompi")),
            feeSompi = c.getLong(c.getColumnIndexOrThrow("fee_sompi")),
            status = runCatching {
                PaymentStatus.valueOf(c.getString(c.getColumnIndexOrThrow("status")))
            }.getOrDefault(PaymentStatus.FAILED),
            statusDetail = c.getString(c.getColumnIndexOrThrow("status_detail")),
            rawTxJson = c.getString(c.getColumnIndexOrThrow("raw_tx_json")),
            inputOutpoints = inputs,
            recipientName = c.getString(c.getColumnIndexOrThrow("recipient_name")),
            tipPostId = c.getString(c.getColumnIndexOrThrow("tip_post_id")),
            tipRecipientPubkey = c.getString(c.getColumnIndexOrThrow("tip_recipient_pubkey")),
            tipPublished = c.getInt(c.getColumnIndexOrThrow("tip_published")) == 1,
            createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
            updatedAtMs = c.getLong(c.getColumnIndexOrThrow("updated_at_ms")),
            broadcastAtMs = broadcastAtMs,
            endReason = endReason,
            leftPhoneAtMs = leftPhoneAtMs,
            handedOffAtMs = handedOffAtMs,
            acceptedAtMs = acceptedAtMs,
            changeUtxo = changeUtxo,
            relayVerifiedAtMs = relayVerifiedAtMs,
            relayRefuted = relayRefuted
        )
    }

    // --- Wallet State Cache ---------------------------------------------------------

    fun updateWalletState(
        address: String,
        balanceSompi: Long? = null,
        feeRate: Long? = null,
        hasReceivedFunds: Boolean? = null,
        nowMs: Long = System.currentTimeMillis(),
        lastTransactionsCount: Int? = null
    ) = synchronized(lock) {
        val norm = address.trim().lowercase()
        val existing = getWalletState(norm)
        val cv = ContentValues().apply {
            put("address", norm)
            put("cached_balance_sompi", balanceSompi ?: existing?.cachedBalanceSompi ?: 0L)
            put("cached_fee_rate", feeRate ?: existing?.cachedFeeRate ?: 100L)
            val received = (hasReceivedFunds == true) || (existing?.hasReceivedFunds == true)
            put("has_received_funds", if (received) 1 else 0)
            put("updated_at_ms", nowMs)
            val count = lastTransactionsCount ?: existing?.lastTransactionsCount
            if (count != null) put("last_tx_count", count) else putNull("last_tx_count")
        }
        writableDatabase.insertWithOnConflict("wallet_state_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getWalletState(address: String): WalletStateCache? = synchronized(lock) {
        val norm = address.trim().lowercase()
        readableDatabase.rawQuery(
            "SELECT * FROM wallet_state_cache WHERE address = ?",
            arrayOf(norm)
        ).use { c ->
            if (!c.moveToFirst()) return@use null
            val countCol = c.getColumnIndex("last_tx_count")
            val lastCount = if (countCol >= 0 && !c.isNull(countCol)) c.getInt(countCol) else null
            WalletStateCache(
                address = c.getString(c.getColumnIndexOrThrow("address")),
                cachedBalanceSompi = c.getLong(c.getColumnIndexOrThrow("cached_balance_sompi")),
                cachedFeeRate = c.getLong(c.getColumnIndexOrThrow("cached_fee_rate")),
                hasReceivedFunds = c.getInt(c.getColumnIndexOrThrow("has_received_funds")) == 1,
                updatedAtMs = c.getLong(c.getColumnIndexOrThrow("updated_at_ms")),
                lastTransactionsCount = lastCount
            )
        }
    }

    // --- Received Payments (Display only) ------------------------------------

    fun upsertReceivedPayments(address: String, records: List<ReceivedPaymentRecord>) = synchronized(lock) {
        if (records.isEmpty()) return@synchronized
        val normAddr = address.trim().lowercase()
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (rec in records) {
                val cv = ContentValues().apply {
                    put("tx_id", rec.txId.trim().lowercase())
                    put("address", normAddr)
                    put("amount_sompi", rec.amountSompi)
                    if (rec.senderAddress != null) put("sender_address", rec.senderAddress.trim().lowercase()) else putNull("sender_address")
                    put("block_time_ms", rec.blockTimeMs)
                    put("is_accepted", if (rec.isAccepted) 1 else 0)
                }
                db.insertWithOnConflict("received_payments", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getReceivedPaymentsForAddress(address: String, limit: Int = 100): List<ReceivedPaymentRecord> = synchronized(lock) {
        val clean = address.trim().lowercase()
        if (clean.isEmpty()) return@synchronized emptyList()
        val out = mutableListOf<ReceivedPaymentRecord>()
        readableDatabase.rawQuery(
            "SELECT * FROM received_payments WHERE LOWER(address) = ? ORDER BY block_time_ms DESC LIMIT ?",
            arrayOf(clean, limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val senderCol = c.getColumnIndex("sender_address")
                val sender = if (senderCol >= 0 && !c.isNull(senderCol)) c.getString(senderCol) else null
                out += ReceivedPaymentRecord(
                    txId = c.getString(c.getColumnIndexOrThrow("tx_id")),
                    address = c.getString(c.getColumnIndexOrThrow("address")),
                    amountSompi = c.getLong(c.getColumnIndexOrThrow("amount_sompi")),
                    senderAddress = sender,
                    blockTimeMs = c.getLong(c.getColumnIndexOrThrow("block_time_ms")),
                    isAccepted = c.getInt(c.getColumnIndexOrThrow("is_accepted")) == 1
                )
            }
        }
        out
    }

    // --- Verified Tip Receipts -----------------------------------------------

    fun putVerifiedReceipt(entry: VerifiedTipReceiptCache) = synchronized(lock) {
        val cv = receiptContentValues(entry)
        writableDatabase.insertWithOnConflict("verified_tip_receipts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    data class TipClaimOutcome(
        val won: Boolean,
        val supersededEventId: String? = null
    )

    fun tryClaimVerifiedReceiptWithSupersede(entry: VerifiedTipReceiptCache): TipClaimOutcome = synchronized(lock) {
        if (!entry.verified) {
            putVerifiedReceipt(entry)
            return@synchronized TipClaimOutcome(won = true)
        }
        val cleanEventId = entry.eventId.trim().lowercase()
        val existingWinner = getVerifiedReceiptByTxId(entry.txId)
        var supersededEventId: String? = entry.supersededEventId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        var deleteEventId: String? = null
        if (existingWinner != null) {
            if (existingWinner.eventId != cleanEventId) {
                val canSupersede = !entry.senderPubkey.isNullOrBlank() && existingWinner.senderPubkey.isNullOrBlank()
                if (!canSupersede) {
                    return@synchronized TipClaimOutcome(won = false)
                }
                supersededEventId = existingWinner.eventId
                deleteEventId = existingWinner.eventId
            } else {
                supersededEventId = existingWinner.supersededEventId ?: supersededEventId
            }
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (deleteEventId != null) {
                db.delete("verified_tip_receipts", "event_id = ?", arrayOf(deleteEventId))
            }
            val cv = receiptContentValues(entry.copy(supersededEventId = supersededEventId))
            db.insertWithOnConflict("verified_tip_receipts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        TipClaimOutcome(won = true, supersededEventId = supersededEventId)
    }

    fun tryClaimVerifiedReceipt(entry: VerifiedTipReceiptCache): Boolean =
        tryClaimVerifiedReceiptWithSupersede(entry).won

    private fun receiptContentValues(entry: VerifiedTipReceiptCache) = ContentValues().apply {
        put("event_id", entry.eventId.lowercase())
        put("tx_id", entry.txId.lowercase())
        put("post_id", entry.postId.lowercase())
        put("recipient_pubkey", entry.recipientPubkey.lowercase())
        put("recipient_address", entry.recipientAddress.trim().lowercase())
        put("amount_sompi", entry.amountSompi)
        put("verified", if (entry.verified) 1 else 0)
        put("checked_at_ms", entry.checkedAtMs)
        if (entry.senderPubkey != null) put("sender_pubkey", entry.senderPubkey.trim().lowercase()) else putNull("sender_pubkey")
        val superseded = entry.supersededEventId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (superseded != null) put("superseded_event_id", superseded) else putNull("superseded_event_id")
    }

    fun getVerifiedReceiptsByTxIds(txIds: Collection<String>): Map<String, VerifiedTipReceiptCache> = synchronized(lock) {
        val clean = txIds.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return@synchronized emptyMap()
        val placeholders = clean.joinToString(",") { "?" }
        val out = linkedMapOf<String, VerifiedTipReceiptCache>()
        readableDatabase.rawQuery(
            "SELECT * FROM verified_tip_receipts WHERE verified = 1 AND tx_id IN ($placeholders)",
            clean.toTypedArray()
        ).use { c ->
            while (c.moveToNext()) {
                val item = readVerifiedReceipt(c)
                out[item.txId.lowercase()] = item
            }
        }
        out
    }

    fun getVerifiedReceipt(eventId: String): VerifiedTipReceiptCache? = synchronized(lock) {
        readableDatabase.rawQuery(
            "SELECT * FROM verified_tip_receipts WHERE event_id = ?",
            arrayOf(eventId.trim().lowercase())
        ).use { c -> if (c.moveToFirst()) readVerifiedReceipt(c) else null }
    }

    fun getVerifiedReceiptByTxId(txId: String): VerifiedTipReceiptCache? = synchronized(lock) {
        readableDatabase.rawQuery(
            "SELECT * FROM verified_tip_receipts WHERE tx_id = ? AND verified = 1 LIMIT 1",
            arrayOf(txId.trim().lowercase())
        ).use { c -> if (c.moveToFirst()) readVerifiedReceipt(c) else null }
    }

    private fun readVerifiedReceipt(c: android.database.Cursor): VerifiedTipReceiptCache {
        val senderCol = c.getColumnIndex("sender_pubkey")
        val senderPubkey = if (senderCol >= 0 && !c.isNull(senderCol)) c.getString(senderCol) else null
        val supersededCol = c.getColumnIndex("superseded_event_id")
        val supersededEventId = if (supersededCol >= 0 && !c.isNull(supersededCol)) c.getString(supersededCol) else null
        return VerifiedTipReceiptCache(
            eventId = c.getString(c.getColumnIndexOrThrow("event_id")),
            txId = c.getString(c.getColumnIndexOrThrow("tx_id")),
            postId = c.getString(c.getColumnIndexOrThrow("post_id")),
            recipientPubkey = c.getString(c.getColumnIndexOrThrow("recipient_pubkey")),
            recipientAddress = c.getString(c.getColumnIndexOrThrow("recipient_address")),
            amountSompi = c.getLong(c.getColumnIndexOrThrow("amount_sompi")),
            verified = c.getInt(c.getColumnIndexOrThrow("verified")) == 1,
            checkedAtMs = c.getLong(c.getColumnIndexOrThrow("checked_at_ms")),
            senderPubkey = senderPubkey,
            supersededEventId = supersededEventId
        )
    }

    /**
     * Deletes wallet-owned rows in `cached_utxos`, `payment_records` (by `from_address`),
     * `wallet_state_cache`, `received_payments`, and `utxo_covenant_checks` that do not belong to
     * [keepAddress]. Leaves `verified_tip_receipts` untouched because it caches public Nostr feed
     * tip receipts rather than wallet-private state. Refuses to run on a blank address.
     */
    fun purgeOtherAddresses(keepAddress: String) = synchronized(lock) {
        val clean = keepAddress.trim().lowercase()
        if (clean.isEmpty()) return@synchronized
        val arg = arrayOf(clean)
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("cached_utxos", "address IS NULL OR LOWER(address) != ?", arg)
            db.delete("payment_records", "from_address IS NULL OR LOWER(from_address) != ?", arg)
            db.delete("wallet_state_cache", "address IS NULL OR LOWER(address) != ?", arg)
            db.delete("received_payments", "address IS NULL OR LOWER(address) != ?", arg)
            db.delete("utxo_covenant_checks", "address IS NULL OR LOWER(address) != ?", arg)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Deletes all rows from wallet-private tables while preserving public `verified_tip_receipts`.
     * Used when reloading with `purgeOtherAddresses = true` and no active wallet address is loaded.
     */
    fun wipeWalletPrivateTables() = synchronized(lock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("cached_utxos", null, null)
            db.delete("payment_records", null, null)
            db.delete("wallet_state_cache", null, null)
            db.delete("received_payments", null, null)
            db.delete("utxo_covenant_checks", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun wipeAll() = synchronized(lock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("cached_utxos", null, null)
            db.delete("payment_records", null, null)
            db.delete("wallet_state_cache", null, null)
            db.delete("verified_tip_receipts", null, null)
            db.delete("received_payments", null, null)
            db.delete("utxo_covenant_checks", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        runCatching {
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        }
    }

    companion object {
        private const val DB_NAME = "kaspa_wallet.db"
        private const val DB_VERSION = 10

        @Volatile
        private var instance: KaspaDatabase? = null

        fun getInstance(context: Context): KaspaDatabase =
            instance ?: synchronized(this) {
                instance ?: KaspaDatabase(context.applicationContext, inMemory = false).also { instance = it }
            }

        internal fun closeAndDeleteDatabase(context: Context): Boolean = synchronized(this) {
            val existing = instance
            instance = null
            if (existing != null) {
                runCatching {
                    synchronized(existing.lock) {
                        existing.close()
                    }
                }
            }
            val appCtx = context.applicationContext
            val deleted = runCatching { appCtx.deleteDatabase(DB_NAME) }.getOrDefault(false)
            val dbFile = appCtx.getDatabasePath(DB_NAME)
            deleted || !dbFile.exists()
        }

        fun createInMemoryForTests(context: Context): KaspaDatabase =
            KaspaDatabase(context.applicationContext, inMemory = true)

        internal fun openAtPathForTests(context: Context, path: String): KaspaDatabase =
            KaspaDatabase(context.applicationContext, inMemory = false, dbName = path)
    }
}
