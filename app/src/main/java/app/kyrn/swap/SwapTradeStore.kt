package app.kyrn.swap

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.kyrn.services.ChatStore
import app.kyrn.services.ChatStoreCipher
import app.kyrn.services.TinkKeyStoreChatCipher
import com.google.gson.JsonObject
import java.io.File
import java.util.concurrent.atomic.AtomicLong

class SwapTradeStore internal constructor(
    context: Context,
    private val databaseName: String = DB_NAME,
    private val cipher: ChatStoreCipher = TinkKeyStoreChatCipher(context, SWAP_VAULT_NAME)
) {
    companion object {
        const val DB_NAME = "kyrn_swap_trades.db"
        const val SWAP_VAULT_NAME = "kyrn_swap_dek"
        private const val DB_VERSION = 2
        const val MAX_TRADES_PER_ACCOUNT = 100
        private val HEX64 = Regex("^[0-9a-f]{64}$")

        private val wipeGenerationCounter = AtomicLong(0L)

        @Volatile
        private var instance: SwapTradeStore? = null

        fun wipeGeneration(): Long = wipeGenerationCounter.get()

        fun getInstance(context: Context): SwapTradeStore {
            val app = context.applicationContext
            return instance?.takeIf { it.appContext === app } ?: synchronized(this) {
                instance?.takeIf { it.appContext === app }
                    ?: SwapTradeStore(app).also { instance = it }
            }
        }

        fun wipe(context: Context): Boolean {
            val app = context.applicationContext
            return synchronized(this) {
                wipeGenerationCounter.incrementAndGet()
                val existing = instance
                if (existing != null && existing.appContext === app) {
                    existing.wipeAll()
                } else {
                    val filesOk = deleteDatabaseFiles(app, DB_NAME)
                    val dekOk = runCatching { TinkKeyStoreChatCipher(app, SWAP_VAULT_NAME).wipe() }.getOrDefault(false)
                    filesOk && dekOk
                }
            }
        }

        private fun deleteDatabaseFiles(app: Context, dbName: String): Boolean {
            val dbFile = app.getDatabasePath(dbName)
            var ok = true
            listOf(
                dbFile,
                File("${dbFile.path}-wal"),
                File("${dbFile.path}-shm"),
                File("${dbFile.path}-journal")
            ).forEach { f ->
                if (f.exists() && !f.delete()) ok = false
            }
            return ok
        }
    }

    private val appContext = context.applicationContext
    private val lock = Any()

    @Volatile
    private var helper: DbHelper? = null

    private inner class DbHelper : SQLiteOpenHelper(appContext, databaseName, null, DB_VERSION) {
        init {
            setWriteAheadLoggingEnabled(true)
        }

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            runCatching { db.rawQuery("PRAGMA secure_delete = ON", null).use { it.moveToFirst() } }
        }

        override fun onCreate(db: SQLiteDatabase) {
            createV2Tables(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                db.execSQL("DROP TABLE IF EXISTS swap_trades")
                createV2Tables(db)
            }
        }

        private fun createV2Tables(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS swap_trades (
                    owner_pubkey TEXT NOT NULL,
                    trade_id TEXT NOT NULL,
                    payload_ciphertext BLOB NOT NULL,
                    created_at_ms INTEGER NOT NULL,
                    PRIMARY KEY (owner_pubkey, trade_id)
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_swap_owner_created ON swap_trades(owner_pubkey, created_at_ms DESC)"
            )
        }
    }

    private fun dbLocked(): SQLiteDatabase =
        (helper ?: DbHelper().also { helper = it }).writableDatabase

    private fun aadFor(owner: String, tradeId: String): ByteArray =
        ChatStore.buildRowAad(owner, "swap", tradeId)

    private fun serializeTrade(trade: SwapTrade): ByteArray {
        val o = JsonObject().apply {
            addProperty("provider", trade.provider.name)
            addProperty("providerLabel", trade.providerLabel)
            addProperty("sourceAsset", trade.sourceAsset.name)
            addProperty("destAsset", trade.destAsset.name)
            addProperty("sendAmount", trade.sendAmount)
            addProperty("expectedReceive", trade.expectedReceiveAmount)
            addProperty("depositAddress", trade.depositAddress)
            addProperty("destinationAddress", trade.destinationAddress)
            trade.refundAddress?.let { addProperty("refundAddress", it) }
            addProperty("status", trade.status.name)
            addProperty("createdAtMs", trade.createdAtMs)
            trade.expiresAtMs?.let { addProperty("expiresAtMs", it) }
            trade.supportUrl?.let { addProperty("supportUrl", it) }
            addProperty("updatedAtMs", trade.updatedAtMs)
        }
        return o.toString().toByteArray(Charsets.UTF_8)
    }

    private fun deserializeTrade(owner: String, tradeId: String, plain: ByteArray): SwapTrade? {
        val el = SwapValidators.parseJsonBounded(String(plain, Charsets.UTF_8)) ?: return null
        if (!el.isJsonObject) return null
        val o = el.asJsonObject
        val provider = SwapProvider.fromStored(o.str("provider")) ?: return null
        val src = SwapAsset.fromStored(o.str("sourceAsset")) ?: return null
        val dst = SwapAsset.fromStored(o.str("destAsset")) ?: return null
        val depositAddr = o.str("depositAddress") ?: return null
        val destAddr = o.str("destinationAddress") ?: return null
        if (!SwapValidators.isValidAddress(src, depositAddr) || !SwapValidators.isValidAddress(dst, destAddr)) {
            return null
        }
        val refundAddr = o.str("refundAddress")?.takeIf { SwapValidators.isValidAddress(src, it) }
        val supportUrl = o.str("supportUrl")?.takeIf { SwapValidators.isSafeSupportUrl(it, allowOnion = true) }
        val sendAmt = o.str("sendAmount")?.takeIf { SwapValidators.parsePositiveAmount(it) != null } ?: return null
        val recvAmt = o.str("expectedReceive")?.takeIf { SwapValidators.parsePositiveAmount(it) != null } ?: return null
        val createdAtMs = o.long("createdAtMs") ?: return null
        val updatedAtMs = o.long("updatedAtMs") ?: createdAtMs
        return SwapTrade(
            tradeId = tradeId,
            ownerPubkey = owner,
            provider = provider,
            providerLabel = o.str("providerLabel") ?: provider.displayName,
            sourceAsset = src,
            destAsset = dst,
            sendAmount = sendAmt,
            expectedReceiveAmount = recvAmt,
            depositAddress = depositAddr,
            destinationAddress = destAddr,
            refundAddress = refundAddr,
            status = SwapStatus.fromStored(o.str("status")),
            createdAtMs = createdAtMs,
            expiresAtMs = o.long("expiresAtMs"),
            supportUrl = supportUrl,
            updatedAtMs = updatedAtMs
        )
    }

    fun upsert(
        trade: SwapTrade,
        expectedWipeGeneration: Long = wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ): Boolean = synchronized(lock) {
        if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) return@synchronized false
        val owner = trade.ownerPubkey.trim().lowercase()
        val tradeId = SwapValidators.sanitizeTradeId(trade.tradeId) ?: return@synchronized false
        if (!HEX64.matches(owner)) return@synchronized false
        if (!SwapValidators.isValidAddress(trade.sourceAsset, trade.depositAddress) ||
            !SwapValidators.isValidAddress(trade.destAsset, trade.destinationAddress)
        ) return@synchronized false
        try {
            val ct = cipher.encrypt(serializeTrade(trade.copy(ownerPubkey = owner, tradeId = tradeId)), aadFor(owner, tradeId))
            val db = dbLocked()
            db.beginTransaction()
            try {
                if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) return@synchronized false
                val cv = ContentValues().apply {
                    put("owner_pubkey", owner)
                    put("trade_id", tradeId)
                    put("payload_ciphertext", ct)
                    put("created_at_ms", trade.createdAtMs)
                }
                db.insertWithOnConflict("swap_trades", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

                db.execSQL(
                    """
                    DELETE FROM swap_trades
                    WHERE owner_pubkey = ?
                      AND trade_id NOT IN (
                        SELECT trade_id FROM swap_trades
                        WHERE owner_pubkey = ?
                        ORDER BY created_at_ms DESC, trade_id DESC
                        LIMIT $MAX_TRADES_PER_ACCOUNT
                      )
                    """.trimIndent(),
                    arrayOf(owner, owner)
                )
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun updateStatus(
        ownerPubkey: String,
        tradeId: String,
        status: SwapStatus,
        updatedAtMs: Long = System.currentTimeMillis(),
        expectedWipeGeneration: Long = wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ): Boolean = synchronized(lock) {
        if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) return@synchronized false
        val owner = ownerPubkey.trim().lowercase()
        val cleanId = SwapValidators.sanitizeTradeId(tradeId) ?: return@synchronized false
        if (!HEX64.matches(owner)) return@synchronized false
        try {
            val db = dbLocked()
            val aad = aadFor(owner, cleanId)
            val existingCt = db.rawQuery(
                "SELECT payload_ciphertext FROM swap_trades WHERE owner_pubkey = ? AND trade_id = ? LIMIT 1",
                arrayOf(owner, cleanId)
            ).use { c -> if (c.moveToFirst()) c.getBlob(0) else null } ?: return@synchronized false
            val existing = deserializeTrade(owner, cleanId, cipher.decrypt(existingCt, aad)) ?: return@synchronized false
            if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) return@synchronized false
            val newCt = cipher.encrypt(serializeTrade(existing.copy(status = status, updatedAtMs = updatedAtMs)), aad)
            val cv = ContentValues().apply { put("payload_ciphertext", newCt) }
            db.update("swap_trades", cv, "owner_pubkey = ? AND trade_id = ?", arrayOf(owner, cleanId)) > 0
        } catch (_: Exception) {
            false
        }
    }

    fun listForOwner(
        ownerPubkey: String,
        expectedWipeGeneration: Long = wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ): List<SwapTrade> = synchronized(lock) {
        if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) {
            return@synchronized emptyList()
        }
        val owner = ownerPubkey.trim().lowercase()
        if (!HEX64.matches(owner)) return@synchronized emptyList()
        if (helper == null && !appContext.getDatabasePath(databaseName).exists()) {
            return@synchronized emptyList()
        }
        val out = ArrayList<SwapTrade>()
        try {
            dbLocked().rawQuery(
                """
                SELECT trade_id, payload_ciphertext
                FROM swap_trades
                WHERE owner_pubkey = ?
                ORDER BY created_at_ms DESC, trade_id DESC
                LIMIT $MAX_TRADES_PER_ACCOUNT
                """.trimIndent(),
                arrayOf(owner)
            ).use { c ->
                while (c.moveToNext()) {
                    val tradeId = c.getString(0)
                    val ct = c.getBlob(1)
                    val plain = runCatching { cipher.decrypt(ct, aadFor(owner, tradeId)) }.getOrNull() ?: continue
                    deserializeTrade(owner, tradeId, plain)?.let(out::add)
                }
            }
        } catch (_: Exception) {
            return@synchronized emptyList()
        }
        out
    }

    fun clearOtherOwners(preserveOwnerPubkey: String): Boolean = synchronized(lock) {
        wipeGenerationCounter.incrementAndGet()
        val keep = preserveOwnerPubkey.trim().lowercase()
        if (!HEX64.matches(keep)) return@synchronized wipeAll()
        try {
            dbLocked().delete("swap_trades", "owner_pubkey != ?", arrayOf(keep))
            true
        } catch (_: Exception) {
            false
        }
    }

    fun wipeAll(): Boolean = synchronized(lock) {
        wipeGenerationCounter.incrementAndGet()
        runCatching { helper?.close() }
        helper = null
        val filesDeleted = deleteDatabaseFiles(appContext, databaseName)
        val dekWiped = runCatching { cipher.wipe() }.getOrDefault(false)
        filesDeleted && dekWiped
    }

    private fun JsonObject.str(key: String): String? {
        val el = get(key) ?: return null
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isString) el.asString else null
    }

    private fun JsonObject.long(key: String): Long? {
        val el = get(key) ?: return null
        if (!el.isJsonPrimitive || !el.asJsonPrimitive.isNumber) return null
        return runCatching { el.asLong }.getOrNull()
    }
}
