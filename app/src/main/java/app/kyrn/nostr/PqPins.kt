package app.kyrn.nostr

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteOpenHelper
import app.kyrn.feed.FeedAccount
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object PqPins {
    const val DB_NAME = "pq_pins.db"
    internal const val DB_VERSION = 1

    const val MAX_NOTICES_PER_CONTACT = 50

    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val lock = Any()

    @Volatile
    private var helper: Helper? = null

    @Volatile
    private var corrupt: Boolean = false

    @Volatile
    private var pinned: Pair<String, Set<String>>? = null

    private val _changes = MutableStateFlow(0L)

    val changes: StateFlow<Long> = _changes.asStateFlow()

    @Volatile
    internal var accountSource: () -> String? = { FeedAccount.state.value.publicKeyHex }

    private class Helper(context: Context) :
        SQLiteOpenHelper(
            context.applicationContext,
            DB_NAME,
            null,
            DB_VERSION,
            DatabaseErrorHandler { corrupt = true }
        ) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE pq_pins (" +
                    "account_pubkey TEXT NOT NULL, " +
                    "contact_pubkey TEXT NOT NULL, " +
                    "mlkem_pk_sha256 TEXT NOT NULL, " +
                    "mlkem_pk BLOB NOT NULL, " +
                    "key_created_at INTEGER NOT NULL, " +
                    "key_event_id TEXT NOT NULL, " +
                    "first_seen INTEGER NOT NULL, " +
                    "last_changed INTEGER NOT NULL, " +
                    "PRIMARY KEY (account_pubkey, contact_pubkey))"
            )
            db.execSQL(
                "CREATE TABLE pq_key_notices (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "account_pubkey TEXT NOT NULL, " +
                    "contact_pubkey TEXT NOT NULL, " +
                    "changed_at INTEGER NOT NULL)"
            )
            db.execSQL("CREATE INDEX idx_pq_key_notices_contact ON pq_key_notices(account_pubkey, contact_pubkey)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    private fun norm(pubkey: String): String? = pubkey.trim().lowercase().takeIf { HEX64.matches(it) }

    private fun db(context: Context): SQLiteDatabase = synchronized(lock) {
        if (corrupt) throw SQLiteDatabaseCorruptException("pq_pins database is marked corrupt")
        val d = try {
            (helper ?: Helper(context).also { helper = it }).writableDatabase
        } catch (e: SQLiteDatabaseCorruptException) {
            corrupt = true
            throw e
        }
        if (corrupt) throw SQLiteDatabaseCorruptException("pq_pins database is marked corrupt")
        d
    }

    fun apply(
        context: Context,
        ownPubkey: String,
        contactPubkey: String,
        found: PqPrekey.Result.Accepted,
        nowMs: Long = System.currentTimeMillis()
    ): PqPinLogic.Decision = synchronized(lock) {
        val own = norm(ownPubkey) ?: return PqPinLogic.Decision.Ignore
        val contact = norm(contactPubkey) ?: return PqPinLogic.Decision.Ignore
        if (own == contact) return PqPinLogic.Decision.Ignore
        if (accountSource()?.let(::norm) != own) return PqPinLogic.Decision.Ignore
        val decision = try {
            val db = db(context)
            db.beginTransaction()
            try {
                val decision = PqPinLogic.decide(readPin(db, own, contact), contact, found, nowMs)
                val pin = when (decision) {
                    is PqPinLogic.Decision.First -> decision.pin
                    is PqPinLogic.Decision.Refresh -> decision.pin
                    is PqPinLogic.Decision.Change -> decision.pin
                    PqPinLogic.Decision.Ignore -> null
                }
                if (pin != null) writePin(db, own, pin)
                if (decision is PqPinLogic.Decision.Change) writeNotice(db, own, contact, nowMs)
                db.setTransactionSuccessful()
                decision
            } finally {
                db.endTransaction()
            }
        } catch (e: SQLiteDatabaseCorruptException) {
            corrupt = true
            PqPinLogic.Decision.Ignore
        } catch (_: Exception) {
            PqPinLogic.Decision.Ignore
        }
        if (decision is PqPinLogic.Decision.First) {
            pinned?.takeIf { it.first == own }?.let { pinned = own to (it.second + contact) }
        }
        if (decision !== PqPinLogic.Decision.Ignore) _changes.value = _changes.value + 1
        decision
    }

    fun hasPinInMemory(ownPubkey: String, contactPubkey: String): Boolean? {
        if (corrupt) return false
        val own = norm(ownPubkey) ?: return false
        val contact = norm(contactPubkey) ?: return false
        return pinned?.takeIf { it.first == own }?.let { contact in it.second }
    }

    fun hasPin(context: Context, ownPubkey: String, contactPubkey: String): Boolean {
        if (corrupt) return false
        val own = norm(ownPubkey) ?: return false
        val contact = norm(contactPubkey) ?: return false
        pinned?.let { if (it.first == own) return contact in it.second }
        return synchronized(lock) {
            if (corrupt) return false
            val set = pinned?.takeIf { it.first == own }?.second
                ?: loadPinned(context, own)?.also { pinned = own to it }
                ?: return false
            contact in set
        }
    }

    sealed class PinLookup {
        class Pinned(val pin: PqPin) : PinLookup()
        object NotPinned : PinLookup()
        object Error : PinLookup()
    }

    fun lookup(context: Context, ownPubkey: String, contactPubkey: String): PinLookup = synchronized(lock) {
        if (corrupt) return PinLookup.Error
        val own = norm(ownPubkey) ?: return PinLookup.Error
        val contact = norm(contactPubkey) ?: return PinLookup.Error
        try {
            readPin(db(context), own, contact)?.let { PinLookup.Pinned(it) } ?: PinLookup.NotPinned
        } catch (e: SQLiteDatabaseCorruptException) {
            corrupt = true
            PinLookup.Error
        } catch (_: Exception) {
            PinLookup.Error
        }
    }

    fun pin(context: Context, ownPubkey: String, contactPubkey: String): PqPin? = synchronized(lock) {
        if (corrupt) return null
        val own = norm(ownPubkey) ?: return null
        val contact = norm(contactPubkey) ?: return null
        try {
            readPin(db(context), own, contact)
        } catch (_: SQLiteDatabaseCorruptException) {
            corrupt = true
            null
        } catch (_: Exception) {
            null
        }
    }

    fun pinnedKey(context: Context, contactPubkey: String): ByteArray? {
        val own = accountSource()?.let(::norm) ?: return null
        return pin(context, own, contactPubkey)?.publicKey
    }

    fun keyChanges(context: Context, ownPubkey: String, contactPubkey: String): List<Long> = synchronized(lock) {
        if (corrupt) return emptyList()
        val own = norm(ownPubkey) ?: return emptyList()
        val contact = norm(contactPubkey) ?: return emptyList()
        try {
            db(context).rawQuery(
                "SELECT changed_at FROM pq_key_notices WHERE account_pubkey = ? AND contact_pubkey = ? ORDER BY id",
                arrayOf(own, contact)
            ).use { c ->
                val out = ArrayList<Long>(c.count)
                while (c.moveToNext()) out.add(c.getLong(0))
                out
            }
        } catch (_: SQLiteDatabaseCorruptException) {
            corrupt = true
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun clearOtherOwners(context: Context, keepAccountPubkey: String): Unit = synchronized(lock) {
        val keep = norm(keepAccountPubkey) ?: run {
            wipe(context)
            return
        }
        if (corrupt) return
        if (pinned?.first != keep) pinned = null
        try {
            val d = db(context)
            d.beginTransaction()
            try {
                d.execSQL("DELETE FROM pq_pins WHERE account_pubkey != ?", arrayOf(keep))
                d.execSQL("DELETE FROM pq_key_notices WHERE account_pubkey != ?", arrayOf(keep))
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        } catch (e: SQLiteDatabaseCorruptException) {
            corrupt = true
        } catch (_: Exception) {
        }
        _changes.value = _changes.value + 1
    }

    fun wipe(context: Context): Boolean = synchronized(lock) {
        try { helper?.close() } catch (_: Exception) { }
        helper = null
        pinned = null
        corrupt = false
        val app = context.applicationContext
        try { app.deleteDatabase(DB_NAME) } catch (_: Exception) { }
        val dbFile = app.getDatabasePath(DB_NAME)
        var allGone = true
        for (suffix in arrayOf("", "-wal", "-shm", "-journal")) {
            val f = java.io.File("${dbFile.path}$suffix")
            if (f.exists() && !f.delete() && f.exists()) {
                allGone = false
            }
        }
        _changes.value = _changes.value + 1
        allGone
    }

    internal fun closeForTests(): Unit = synchronized(lock) {
        try { helper?.close() } catch (_: Exception) { }
        helper = null
        pinned = null
        corrupt = false
    }

    private fun loadPinned(context: Context, own: String): Set<String>? = try {
        db(context).rawQuery("SELECT contact_pubkey FROM pq_pins WHERE account_pubkey = ?", arrayOf(own)).use { c ->
            val out = HashSet<String>(c.count)
            while (c.moveToNext()) out.add(c.getString(0))
            out
        }
    } catch (_: SQLiteDatabaseCorruptException) {
        corrupt = true
        null
    } catch (_: Exception) {
        null
    }

    private fun readPin(db: SQLiteDatabase, own: String, contact: String): PqPin? =
        db.rawQuery(
            "SELECT mlkem_pk_sha256, mlkem_pk, key_created_at, key_event_id, first_seen, last_changed " +
                "FROM pq_pins WHERE account_pubkey = ? AND contact_pubkey = ?",
            arrayOf(own, contact)
        ).use { c ->
            if (!c.moveToFirst()) return null
            PqPin(contact, c.getString(0), c.getBlob(1), c.getLong(2), c.getString(3), c.getLong(4), c.getLong(5))
        }

    private fun writePin(db: SQLiteDatabase, own: String, pin: PqPin) {
        val values = ContentValues().apply {
            put("account_pubkey", own)
            put("contact_pubkey", pin.contactPubkey)
            put("mlkem_pk_sha256", pin.keySha256)
            put("mlkem_pk", pin.publicKey)
            put("key_created_at", pin.keyCreatedAt)
            put("key_event_id", pin.keyEventId)
            put("first_seen", pin.firstSeenMs)
            put("last_changed", pin.lastChangedMs)
        }
        if (db.insertWithOnConflict("pq_pins", null, values, SQLiteDatabase.CONFLICT_REPLACE) == -1L) {
            error("pin not stored")
        }
    }

    private fun writeNotice(db: SQLiteDatabase, own: String, contact: String, nowMs: Long) {
        val values = ContentValues().apply {
            put("account_pubkey", own)
            put("contact_pubkey", contact)
            put("changed_at", nowMs)
        }
        if (db.insert("pq_key_notices", null, values) == -1L) error("notice not stored")
        db.execSQL(
            "DELETE FROM pq_key_notices WHERE account_pubkey = ? AND contact_pubkey = ? AND id NOT IN " +
                "(SELECT id FROM pq_key_notices WHERE account_pubkey = ? AND contact_pubkey = ? " +
                "ORDER BY id DESC LIMIT $MAX_NOTICES_PER_CONTACT)",
            arrayOf(own, contact, own, contact)
        )
    }
}
