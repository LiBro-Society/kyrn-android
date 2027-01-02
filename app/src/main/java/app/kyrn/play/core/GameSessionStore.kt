package app.kyrn.play.core

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.kyrn.services.ChatStore
import app.kyrn.services.ChatStoreCipher
import app.kyrn.services.TinkKeyStoreChatCipher
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.File
import java.io.StringReader
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

class GameSessionStore internal constructor(
    context: Context,
    private val databaseName: String = DB_NAME,
    private val cipher: ChatStoreCipher = TinkKeyStoreChatCipher(context, PLAY_VAULT_NAME)
) {
    companion object {
        const val DB_NAME = "kyrn_play_sessions.db"
        const val PLAY_VAULT_NAME = "kyrn_play_dek"
        private const val DB_VERSION = 5
        const val MAX_SESSIONS_PER_OWNER = 8
        const val MAX_SECRETS_PER_KIND = 32
        const val MAX_STAT_RECORDS_PER_OWNER = 256
        const val MAX_STAT_EVENTS_PER_OWNER = 512
        const val MAX_STORED_PAYLOAD_BYTES = 32_768
        const val MAX_STATE_JSON_CHARS = 16_384
        private val HEX64 = Regex("^[0-9a-f]{64}$")
        private val SID32 = GameWireCodec.SESSION_ID_REGEX
        private val SECRET_KIND_REGEX = Regex("^[a-z0-9_]{1,24}$")
        private val ROUND_KEY_REGEX = Regex("^[0-9]{1,12}$")
        private val STAT_KEY_REGEX = Regex("^(impostor|pool8|wild8s|ludo):(bot|group|[0-9a-f]{64})$")

        const val SECRET_KIND_IMPOSTOR_ROLE = "impostor_role"
        const val SECRET_KIND_IMPOSTOR_HOST = "impostor_host"
        const val SECRET_KIND_WILD8S_HAND = "wild8s_hand"
        const val SECRET_KIND_WILD8S_HOST = "wild8s_host"
        const val SECRET_KIND_LUDO_NONCE = "ludo_nonce"

        private val wipeGenerationCounter = AtomicLong(0L)

        @Volatile
        private var instance: GameSessionStore? = null

        fun wipeGeneration(): Long = wipeGenerationCounter.get()

        fun getInstance(context: Context): GameSessionStore {
            val app = context.applicationContext
            return instance?.takeIf { it.appContext === app } ?: synchronized(this) {
                instance?.takeIf { it.appContext === app }
                    ?: GameSessionStore(app).also { instance = it }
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
                    val dekOk = runCatching {
                        TinkKeyStoreChatCipher(app, PLAY_VAULT_NAME).wipe()
                    }.getOrDefault(false)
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
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS play_sessions (
                    owner_pubkey TEXT NOT NULL,
                    session_id TEXT NOT NULL,
                    status TEXT NOT NULL,
                    is_local_host INTEGER NOT NULL DEFAULT 0,
                    updated_at_sec INTEGER NOT NULL,
                    payload_ciphertext BLOB NOT NULL,
                    PRIMARY KEY (owner_pubkey, session_id)
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_play_owner_updated ON play_sessions(owner_pubkey, updated_at_sec DESC)"
            )
            createSecretsTable(db)
            createStatsTables(db)
        }

        private fun createSecretsTable(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS play_secrets (
                    owner_pubkey TEXT NOT NULL,
                    session_id TEXT NOT NULL,
                    secret_kind TEXT NOT NULL,
                    round_key TEXT NOT NULL,
                    updated_at_sec INTEGER NOT NULL,
                    payload_ciphertext BLOB NOT NULL,
                    PRIMARY KEY (owner_pubkey, session_id, secret_kind, round_key)
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_play_secrets_owner_kind ON play_secrets(owner_pubkey, secret_kind, updated_at_sec DESC)"
            )
        }

        private fun createStatsTables(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS play_stats (
                    owner_pubkey TEXT NOT NULL,
                    stat_key_hash TEXT NOT NULL,
                    updated_at_sec INTEGER NOT NULL,
                    payload_ciphertext BLOB NOT NULL,
                    PRIMARY KEY (owner_pubkey, stat_key_hash)
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_play_stats_owner_updated ON play_stats(owner_pubkey, updated_at_sec DESC)"
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS play_stat_events (
                    owner_pubkey TEXT NOT NULL,
                    event_hash TEXT NOT NULL,
                    recorded_at_sec INTEGER NOT NULL,
                    PRIMARY KEY (owner_pubkey, event_hash)
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_play_stat_events_owner_recorded ON play_stat_events(owner_pubkey, recorded_at_sec DESC)"
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                var hasCol = false
                db.rawQuery("PRAGMA table_info(play_sessions)", null).use { c ->
                    val nameIdx = c.getColumnIndex("name")
                    while (c.moveToNext()) {
                        if (nameIdx >= 0 && c.getString(nameIdx) == "is_local_host") {
                            hasCol = true
                            break
                        }
                    }
                }
                if (!hasCol) {
                    db.execSQL("ALTER TABLE play_sessions ADD COLUMN is_local_host INTEGER NOT NULL DEFAULT 0")
                }
            }
            if (oldVersion < 3) {
                createSecretsTable(db)
            }
            if (oldVersion < 4) {
                createStatsTables(db)
            } else if (oldVersion < 5) {
                db.execSQL("DROP INDEX IF EXISTS idx_play_stats_owner_updated")
                db.execSQL("DROP TABLE IF EXISTS play_stats")
                db.execSQL("DELETE FROM play_stat_events")
                createStatsTables(db)
            }
        }
    }

    private fun dbLocked(): SQLiteDatabase =
        (helper ?: DbHelper().also { helper = it }).writableDatabase

    private fun aadFor(owner: String, sessionId: String): ByteArray =
        ChatStore.buildRowAad(owner, "play", sessionId)

    private fun secretAadFor(owner: String, secretKind: String, sessionId: String, roundKey: String): ByteArray =
        ChatStore.buildRowAad(owner, "play_secret:$secretKind", "$sessionId:$roundKey")

    private fun statAadFor(owner: String, statKeyHash: String): ByteArray =
        ChatStore.buildRowAad(owner, "play_stat_v2", statKeyHash)

    private fun hashStatKey(owner: String, statKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("kyrn-play-stat-v1|$owner|$statKey".toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(64)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }

    private fun hashStatEventKey(owner: String, eventKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$owner:$eventKey".toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(64)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }

    private fun serializeStatRecord(statKey: String, record: PlayRecord): ByteArray = JsonObject().apply {
        addProperty("k", statKey)
        addProperty("w", record.wins.coerceIn(0, PlayRecord.MAX_STAT_COUNT))
        addProperty("l", record.losses.coerceIn(0, PlayRecord.MAX_STAT_COUNT))
        addProperty("cs", record.currentStreak.coerceIn(0, PlayRecord.MAX_STAT_COUNT))
        addProperty("bs", record.bestStreak.coerceIn(0, PlayRecord.MAX_STAT_COUNT))
    }.toString().toByteArray(Charsets.UTF_8)

    private fun deserializeStatRecord(
        owner: String,
        expectedKeyHash: String,
        plain: ByteArray
    ): Pair<String, PlayRecord>? {
        if (plain.isEmpty() || plain.size > 1_024) return null
        val o = parseObjectStrict(String(plain, Charsets.UTF_8)) ?: return null
        val k = o.str("k")?.trim()?.lowercase() ?: return null
        if (!STAT_KEY_REGEX.matches(k) || hashStatKey(owner, k) != expectedKeyHash) return null
        val w = o.long("w")?.takeIf { it in 0L..PlayRecord.MAX_STAT_COUNT.toLong() }?.toInt() ?: return null
        val l = o.long("l")?.takeIf { it in 0L..PlayRecord.MAX_STAT_COUNT.toLong() }?.toInt() ?: return null
        val cs = o.long("cs")?.takeIf { it in 0L..PlayRecord.MAX_STAT_COUNT.toLong() }?.toInt() ?: return null
        val bs = o.long("bs")?.takeIf { it in 0L..PlayRecord.MAX_STAT_COUNT.toLong() }?.toInt() ?: return null
        return k to PlayRecord(wins = w, losses = l, currentStreak = cs, bestStreak = maxOf(bs, cs))
    }

    data class StoredSecretRow(
        val sessionId: String,
        val secretKind: String,
        val roundKey: String,
        val payloadJson: String
    )

    private fun serializeSession(session: GameSession): ByteArray {
        val o = JsonObject().apply {
            addProperty("game", session.game.wireId)
            addProperty("transport", session.transport.name)
            session.channelId?.let { addProperty("channelId", it) }
            addProperty("hostPubkey", session.hostPubkey)
            add("players", JsonArray().apply { session.players.forEach { add(it) } })
            addProperty("status", session.status.name)
            add("lastSeqByPlayer", JsonObject().apply {
                session.lastSeqByPlayer.forEach { (k, v) -> addProperty(k, v) }
            })
            addProperty("turnIndex", session.turnIndex)
            addProperty("createdAtSec", session.createdAtSec)
            addProperty("updatedAtSec", session.updatedAtSec)
            session.commitRound?.let { round ->
                add("commitRound", JsonObject().apply {
                    addProperty("roundSeq", round.roundSeq)
                    add("commitments", JsonObject().apply {
                        round.commitments.forEach { (k, v) -> addProperty(k, v) }
                    })
                    add("reveals", JsonObject().apply {
                        round.reveals.forEach { (k, v) -> addProperty(k, v) }
                    })
                })
            }
            session.stateJson?.let { addProperty("stateJson", it) }
        }
        return o.toString().toByteArray(Charsets.UTF_8)
    }

    private fun deserializeSession(owner: String, sessionId: String, plain: ByteArray): GameSession? {
        if (plain.isEmpty() || plain.size > MAX_STORED_PAYLOAD_BYTES) return null
        val raw = String(plain, Charsets.UTF_8)
        val o = parseObjectStrict(raw) ?: return null

        val game = GameKind.fromWireId(o.str("game")) ?: return null
        val transport = GameTransport.fromStored(o.str("transport")) ?: return null
        if (transport == GameTransport.NEARBY_BLE) return null
        val channelId = o.str("channelId")?.takeIf { HEX64.matches(it) } ?: return null
        val hostPubkey = o.str("hostPubkey")?.takeIf { HEX64.matches(it) } ?: return null
        val status = GameSessionStatus.fromStored(o.str("status")) ?: return null

        val playersEl = o.get("players") ?: return null
        if (!playersEl.isJsonArray) return null
        val playersArr = playersEl.asJsonArray
        if (playersArr.size() !in 1..game.maxPlayers) return null
        val players = ArrayList<String>(playersArr.size())
        for (item in playersArr) {
            if (!item.isJsonPrimitive || !item.asJsonPrimitive.isString) return null
            val pk = item.asString
            if (!HEX64.matches(pk) || pk in players) return null
            players.add(pk)
        }
        if (hostPubkey !in players) return null

        val lastSeqEl = o.get("lastSeqByPlayer") ?: return null
        if (!lastSeqEl.isJsonObject) return null
        val lastSeqMap = LinkedHashMap<String, Long>()
        for ((k, v) in lastSeqEl.asJsonObject.entrySet()) {
            if (!HEX64.matches(k)) return null
            if (!v.isJsonPrimitive || !v.asJsonPrimitive.isNumber) return null
            val seqVal = runCatching { v.asLong }.getOrNull()?.takeIf { it >= 0L } ?: return null
            lastSeqMap[k] = seqVal
        }

        val turnIndex = o.long("turnIndex")?.toInt()?.takeIf { it in 0 until players.size } ?: 0
        val createdAtSec = o.long("createdAtSec")?.takeIf { it >= 0L } ?: return null
        val updatedAtSec = o.long("updatedAtSec")?.takeIf { it >= 0L } ?: createdAtSec

        val commitRound = if (o.has("commitRound")) {
            val crEl = o.get("commitRound")
            if (!crEl.isJsonObject) return null
            val cr = crEl.asJsonObject
            val roundSeq = cr.long("roundSeq")?.takeIf { it >= 0L } ?: return null
            val commits = readHexMap(cr.get("commitments")) ?: return null
            val reveals = readHexMap(cr.get("reveals")) ?: return null
            CommitRevealRound(roundSeq = roundSeq, commitments = commits, reveals = reveals)
        } else {
            null
        }

        val stateJson = if (o.has("stateJson")) {
            val s = o.str("stateJson") ?: return null
            if (s.length > MAX_STATE_JSON_CHARS) return null
            s
        } else {
            null
        }

        return GameSession(
            sessionId = sessionId,
            ownerPubkey = owner,
            game = game,
            transport = transport,
            channelId = channelId,
            hostPubkey = hostPubkey,
            players = players,
            status = status,
            lastSeqByPlayer = lastSeqMap,
            turnIndex = turnIndex,
            createdAtSec = createdAtSec,
            updatedAtSec = updatedAtSec,
            commitRound = commitRound,
            stateJson = stateJson
        )
    }

    fun upsert(
        session: GameSession,
        expectedWipeGeneration: Long = wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ): Boolean = synchronized(lock) {
        if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) return@synchronized false
        if (session.transport == GameTransport.NEARBY_BLE) return@synchronized false
        val owner = session.ownerPubkey.trim().lowercase()
        val sid = session.sessionId.trim().lowercase()
        if (!HEX64.matches(owner) || !SID32.matches(sid)) return@synchronized false
        if (!HEX64.matches(session.hostPubkey)) return@synchronized false
        if (session.players.size !in 1..session.game.maxPlayers) return@synchronized false
        if (session.players.any { !HEX64.matches(it) } || session.players.toSet().size != session.players.size) {
            return@synchronized false
        }
        if (session.hostPubkey !in session.players) return@synchronized false
        val channelId = session.channelId?.trim()?.lowercase() ?: return@synchronized false
        if (!HEX64.matches(channelId)) return@synchronized false
        if (session.lastSeqByPlayer.any { (k, v) -> !HEX64.matches(k) || v < 0L }) {
            return@synchronized false
        }
        session.commitRound?.let { round ->
            if (round.roundSeq < 0L) return@synchronized false
            if (round.commitments.any { (k, v) -> !HEX64.matches(k) || !HEX64.matches(v) }) {
                return@synchronized false
            }
            if (round.reveals.any { (k, v) -> !HEX64.matches(k) || !HEX64.matches(v) }) {
                return@synchronized false
            }
        }
        if (session.stateJson != null && session.stateJson.length > MAX_STATE_JSON_CHARS) return@synchronized false
        try {
            val normalized = session.copy(
                ownerPubkey = owner,
                sessionId = sid,
                channelId = channelId
            )
            val serialized = serializeSession(normalized)
            if (serialized.size > MAX_STORED_PAYLOAD_BYTES) return@synchronized false
            val ct = cipher.encrypt(serialized, aadFor(owner, sid))
            val isLocalHost = if (normalized.hostPubkey == owner) 1 else 0
            val db = dbLocked()
            db.beginTransaction()
            try {
                if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) {
                    return@synchronized false
                }
                val exists = db.rawQuery(
                    "SELECT 1 FROM play_sessions WHERE owner_pubkey = ? AND session_id = ? LIMIT 1",
                    arrayOf(owner, sid)
                ).use { it.moveToFirst() }
                if (!exists && normalized.status == GameSessionStatus.LOBBY && isLocalHost == 0) {
                    val protectedCount = db.rawQuery(
                        """
                        SELECT COUNT(*) FROM play_sessions
                        WHERE owner_pubkey = ?
                          AND (status = 'ACTIVE' OR (status = 'LOBBY' AND is_local_host = 1))
                        """.trimIndent(),
                        arrayOf(owner)
                    ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
                    if (protectedCount >= MAX_SESSIONS_PER_OWNER) {
                        return@synchronized false
                    }
                }
                val cv = ContentValues().apply {
                    put("owner_pubkey", owner)
                    put("session_id", sid)
                    put("status", normalized.status.name)
                    put("is_local_host", isLocalHost)
                    put("updated_at_sec", normalized.updatedAtSec)
                    put("payload_ciphertext", ct)
                }
                db.insertWithOnConflict("play_sessions", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

                db.execSQL(
                    """
                    DELETE FROM play_sessions
                    WHERE owner_pubkey = ?
                      AND session_id NOT IN (
                        SELECT session_id FROM play_sessions
                        WHERE owner_pubkey = ?
                        ORDER BY
                          CASE
                            WHEN status = 'ACTIVE' THEN 0
                            WHEN status = 'LOBBY' AND is_local_host = 1 THEN 1
                            WHEN status = 'LOBBY' THEN 2
                            ELSE 3
                          END ASC,
                          updated_at_sec DESC,
                          session_id DESC
                        LIMIT $MAX_SESSIONS_PER_OWNER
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

    fun get(
        ownerPubkey: String,
        sessionId: String,
        expectedWipeGeneration: Long = wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ): GameSession? = synchronized(lock) {
        if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) {
            return@synchronized null
        }
        val owner = ownerPubkey.trim().lowercase()
        val sid = sessionId.trim().lowercase()
        if (!HEX64.matches(owner) || !SID32.matches(sid)) return@synchronized null
        if (helper == null && !appContext.getDatabasePath(databaseName).exists()) {
            return@synchronized null
        }
        try {
            dbLocked().rawQuery(
                "SELECT payload_ciphertext FROM play_sessions WHERE owner_pubkey = ? AND session_id = ? LIMIT 1",
                arrayOf(owner, sid)
            ).use { c ->
                if (!c.moveToFirst()) return@synchronized null
                val plain = runCatching { cipher.decrypt(c.getBlob(0), aadFor(owner, sid)) }.getOrNull()
                    ?: return@synchronized null
                deserializeSession(owner, sid, plain)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun listForOwner(
        ownerPubkey: String,
        expectedWipeGeneration: Long = wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ): List<GameSession> = synchronized(lock) {
        if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) {
            return@synchronized emptyList()
        }
        val owner = ownerPubkey.trim().lowercase()
        if (!HEX64.matches(owner)) return@synchronized emptyList()
        if (helper == null && !appContext.getDatabasePath(databaseName).exists()) {
            return@synchronized emptyList()
        }
        val out = ArrayList<GameSession>()
        try {
            dbLocked().rawQuery(
                """
                SELECT session_id, payload_ciphertext
                FROM play_sessions
                WHERE owner_pubkey = ?
                ORDER BY
                  CASE
                    WHEN status = 'ACTIVE' THEN 0
                    WHEN status = 'LOBBY' AND is_local_host = 1 THEN 1
                    WHEN status = 'LOBBY' THEN 2
                    ELSE 3
                  END ASC,
                  updated_at_sec DESC,
                  session_id DESC
                LIMIT $MAX_SESSIONS_PER_OWNER
                """.trimIndent(),
                arrayOf(owner)
            ).use { c ->
                while (c.moveToNext()) {
                    val sid = c.getString(0)
                    val ct = c.getBlob(1)
                    val plain = runCatching { cipher.decrypt(ct, aadFor(owner, sid)) }.getOrNull() ?: continue
                    deserializeSession(owner, sid, plain)?.let(out::add)
                }
            }
        } catch (_: Exception) {
            return@synchronized emptyList()
        }
        out
    }

    fun delete(
        ownerPubkey: String,
        sessionId: String,
        expectedWipeGeneration: Long = wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ): Boolean = synchronized(lock) {
        if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) {
            return@synchronized false
        }
        val owner = ownerPubkey.trim().lowercase()
        val sid = sessionId.trim().lowercase()
        if (!HEX64.matches(owner) || !SID32.matches(sid)) return@synchronized false
        if (helper == null && !appContext.getDatabasePath(databaseName).exists()) {
            return@synchronized true
        }
        try {
            val db = dbLocked()
            db.beginTransaction()
            try {
                val deleted = db.delete("play_sessions", "owner_pubkey = ? AND session_id = ?", arrayOf(owner, sid)) > 0
                db.delete("play_secrets", "owner_pubkey = ? AND session_id = ?", arrayOf(owner, sid))
                db.setTransactionSuccessful()
                deleted
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun upsertSecret(
        ownerPubkey: String,
        sessionId: String,
        secretKind: String,
        roundKey: String,
        payloadJson: String,
        updatedAtSec: Long = System.currentTimeMillis() / 1_000L,
        expectedWipeGeneration: Long = wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ): Boolean = synchronized(lock) {
        if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) return@synchronized false
        val owner = ownerPubkey.trim().lowercase()
        val sid = sessionId.trim().lowercase()
        if (!HEX64.matches(owner) || !SID32.matches(sid)) return@synchronized false
        if (!SECRET_KIND_REGEX.matches(secretKind) || !ROUND_KEY_REGEX.matches(roundKey)) return@synchronized false
        val plain = payloadJson.toByteArray(Charsets.UTF_8)
        if (plain.isEmpty() || plain.size > MAX_STORED_PAYLOAD_BYTES) return@synchronized false
        try {
            val ct = cipher.encrypt(plain, secretAadFor(owner, secretKind, sid, roundKey))
            val db = dbLocked()
            db.beginTransaction()
            try {
                if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) {
                    return@synchronized false
                }
                val cv = ContentValues().apply {
                    put("owner_pubkey", owner)
                    put("session_id", sid)
                    put("secret_kind", secretKind)
                    put("round_key", roundKey)
                    put("updated_at_sec", updatedAtSec)
                    put("payload_ciphertext", ct)
                }
                db.insertWithOnConflict("play_secrets", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                db.execSQL(
                    """
                    DELETE FROM play_secrets
                    WHERE owner_pubkey = ? AND secret_kind = ?
                      AND (session_id || ':' || round_key) NOT IN (
                        SELECT session_id || ':' || round_key FROM play_secrets
                        WHERE owner_pubkey = ? AND secret_kind = ?
                        ORDER BY updated_at_sec DESC, session_id DESC, round_key DESC
                        LIMIT $MAX_SECRETS_PER_KIND
                      )
                    """.trimIndent(),
                    arrayOf(owner, secretKind, owner, secretKind)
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

    fun deleteSecret(
        ownerPubkey: String,
        sessionId: String,
        secretKind: String,
        roundKey: String? = null,
        expectedWipeGeneration: Long = wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ): Boolean = synchronized(lock) {
        if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) return@synchronized false
        val owner = ownerPubkey.trim().lowercase()
        val sid = sessionId.trim().lowercase()
        if (!HEX64.matches(owner) || !SID32.matches(sid) || !SECRET_KIND_REGEX.matches(secretKind)) {
            return@synchronized false
        }
        if (roundKey != null && !ROUND_KEY_REGEX.matches(roundKey)) return@synchronized false
        if (helper == null && !appContext.getDatabasePath(databaseName).exists()) return@synchronized true
        try {
            if (roundKey == null) {
                dbLocked().delete(
                    "play_secrets",
                    "owner_pubkey = ? AND session_id = ? AND secret_kind = ?",
                    arrayOf(owner, sid, secretKind)
                )
            } else {
                dbLocked().delete(
                    "play_secrets",
                    "owner_pubkey = ? AND session_id = ? AND secret_kind = ? AND round_key = ?",
                    arrayOf(owner, sid, secretKind, roundKey)
                )
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun listSecretsForOwner(
        ownerPubkey: String,
        expectedWipeGeneration: Long = wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ): List<StoredSecretRow> = synchronized(lock) {
        if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) {
            return@synchronized emptyList()
        }
        val owner = ownerPubkey.trim().lowercase()
        if (!HEX64.matches(owner)) return@synchronized emptyList()
        if (helper == null && !appContext.getDatabasePath(databaseName).exists()) {
            return@synchronized emptyList()
        }
        val out = ArrayList<StoredSecretRow>()
        try {
            dbLocked().rawQuery(
                """
                SELECT session_id, secret_kind, round_key, payload_ciphertext
                FROM play_secrets
                WHERE owner_pubkey = ?
                ORDER BY updated_at_sec ASC, session_id ASC, round_key ASC
                """.trimIndent(),
                arrayOf(owner)
            ).use { c ->
                while (c.moveToNext()) {
                    val sid = c.getString(0)
                    val kind = c.getString(1)
                    val roundKey = c.getString(2)
                    val ct = c.getBlob(3)
                    val plain = runCatching {
                        cipher.decrypt(ct, secretAadFor(owner, kind, sid, roundKey))
                    }.getOrNull() ?: continue
                    if (plain.isEmpty() || plain.size > MAX_STORED_PAYLOAD_BYTES) continue
                    out.add(StoredSecretRow(sid, kind, roundKey, String(plain, Charsets.UTF_8)))
                }
            }
        } catch (_: Exception) {
            return@synchronized emptyList()
        }
        out
    }

    fun recordOutcome(
        ownerPubkey: String,
        statKey: String,
        eventKey: String,
        didWin: Boolean,
        nowSec: Long = System.currentTimeMillis() / 1_000L,
        expectedWipeGeneration: Long = wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ): Boolean = synchronized(lock) {
        if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) return@synchronized false
        val owner = ownerPubkey.trim().lowercase()
        val normStatKey = statKey.trim().lowercase()
        val normEventKey = eventKey.trim()
        if (!HEX64.matches(owner) || !STAT_KEY_REGEX.matches(normStatKey)) return@synchronized false
        if (normEventKey.isEmpty() || normEventKey.length > 160) return@synchronized false
        val statKeyHash = hashStatKey(owner, normStatKey)
        val eventHash = hashStatEventKey(owner, normEventKey)
        try {
            val db = dbLocked()
            db.beginTransaction()
            try {
                if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) {
                    return@synchronized false
                }
                val alreadyRecorded = db.rawQuery(
                    "SELECT 1 FROM play_stat_events WHERE owner_pubkey = ? AND event_hash = ? LIMIT 1",
                    arrayOf(owner, eventHash)
                ).use { it.moveToFirst() }
                if (alreadyRecorded) {
                    val touchCv = ContentValues().apply { put("recorded_at_sec", nowSec) }
                    db.update(
                        "play_stat_events",
                        touchCv,
                        "owner_pubkey = ? AND event_hash = ?",
                        arrayOf(owner, eventHash)
                    )
                    db.setTransactionSuccessful()
                    return@synchronized false
                }

                val existing = db.rawQuery(
                    "SELECT payload_ciphertext FROM play_stats WHERE owner_pubkey = ? AND stat_key_hash = ? LIMIT 1",
                    arrayOf(owner, statKeyHash)
                ).use { c ->
                    if (!c.moveToFirst()) null
                    else runCatching {
                        cipher.decrypt(c.getBlob(0), statAadFor(owner, statKeyHash))
                    }.getOrNull()?.let { deserializeStatRecord(owner, statKeyHash, it)?.second }
                } ?: PlayRecord()

                val next = if (didWin) {
                    val nextStreak = (existing.currentStreak + 1).coerceAtMost(PlayRecord.MAX_STAT_COUNT)
                    PlayRecord(
                        wins = (existing.wins + 1).coerceAtMost(PlayRecord.MAX_STAT_COUNT),
                        losses = existing.losses,
                        currentStreak = nextStreak,
                        bestStreak = maxOf(existing.bestStreak, nextStreak)
                    )
                } else {
                    PlayRecord(
                        wins = existing.wins,
                        losses = (existing.losses + 1).coerceAtMost(PlayRecord.MAX_STAT_COUNT),
                        currentStreak = 0,
                        bestStreak = existing.bestStreak
                    )
                }

                val ct = cipher.encrypt(
                    serializeStatRecord(normStatKey, next),
                    statAadFor(owner, statKeyHash)
                )
                val statCv = ContentValues().apply {
                    put("owner_pubkey", owner)
                    put("stat_key_hash", statKeyHash)
                    put("updated_at_sec", nowSec)
                    put("payload_ciphertext", ct)
                }
                db.insertWithOnConflict("play_stats", null, statCv, SQLiteDatabase.CONFLICT_REPLACE)
                db.execSQL(
                    """
                    DELETE FROM play_stats
                    WHERE owner_pubkey = ?
                      AND stat_key_hash NOT IN (
                        SELECT stat_key_hash FROM play_stats
                        WHERE owner_pubkey = ?
                        ORDER BY updated_at_sec DESC, stat_key_hash DESC
                        LIMIT $MAX_STAT_RECORDS_PER_OWNER
                      )
                    """.trimIndent(),
                    arrayOf(owner, owner)
                )

                val evCv = ContentValues().apply {
                    put("owner_pubkey", owner)
                    put("event_hash", eventHash)
                    put("recorded_at_sec", nowSec)
                }
                db.insertWithOnConflict("play_stat_events", null, evCv, SQLiteDatabase.CONFLICT_IGNORE)
                db.execSQL(
                    """
                    DELETE FROM play_stat_events
                    WHERE owner_pubkey = ?
                      AND event_hash NOT IN (
                        SELECT event_hash FROM play_stat_events
                        WHERE owner_pubkey = ?
                        ORDER BY recorded_at_sec DESC, event_hash DESC
                        LIMIT $MAX_STAT_EVENTS_PER_OWNER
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

    fun listStatsForOwner(
        ownerPubkey: String,
        expectedWipeGeneration: Long = wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ): PlayStatsSnapshot = synchronized(lock) {
        if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) {
            return@synchronized PlayStatsSnapshot.EMPTY
        }
        val owner = ownerPubkey.trim().lowercase()
        if (!HEX64.matches(owner)) return@synchronized PlayStatsSnapshot.EMPTY
        if (helper == null && !appContext.getDatabasePath(databaseName).exists()) {
            return@synchronized PlayStatsSnapshot.EMPTY
        }
        val out = LinkedHashMap<String, PlayRecord>()
        try {
            dbLocked().rawQuery(
                """
                SELECT stat_key_hash, payload_ciphertext
                FROM play_stats
                WHERE owner_pubkey = ?
                ORDER BY updated_at_sec DESC, stat_key_hash ASC
                LIMIT $MAX_STAT_RECORDS_PER_OWNER
                """.trimIndent(),
                arrayOf(owner)
            ).use { c ->
                while (c.moveToNext()) {
                    val keyHash = c.getString(0)
                    if (!HEX64.matches(keyHash)) continue
                    val plain = runCatching {
                        cipher.decrypt(c.getBlob(1), statAadFor(owner, keyHash))
                    }.getOrNull() ?: continue
                    deserializeStatRecord(owner, keyHash, plain)?.let { (k, rec) -> out[k] = rec }
                }
            }
        } catch (_: Exception) {
            return@synchronized PlayStatsSnapshot.EMPTY
        }
        PlayStatsSnapshot(out)
    }

    fun clearStatsForOwner(
        ownerPubkey: String,
        expectedWipeGeneration: Long = wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ): Boolean = synchronized(lock) {
        if (wipeGenerationCounter.get() != expectedWipeGeneration || !shouldContinue()) {
            return@synchronized false
        }
        val owner = ownerPubkey.trim().lowercase()
        if (!HEX64.matches(owner)) return@synchronized false
        if (helper == null && !appContext.getDatabasePath(databaseName).exists()) {
            return@synchronized true
        }
        try {
            val db = dbLocked()
            db.beginTransaction()
            try {
                db.delete("play_stats", "owner_pubkey = ?", arrayOf(owner))
                db.delete("play_stat_events", "owner_pubkey = ?", arrayOf(owner))
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun clearOtherOwners(preserveOwnerPubkey: String): Boolean = synchronized(lock) {
        wipeGenerationCounter.incrementAndGet()
        val keep = preserveOwnerPubkey.trim().lowercase()
        if (!HEX64.matches(keep)) return@synchronized wipeAll()
        if (helper == null && !appContext.getDatabasePath(databaseName).exists()) {
            return@synchronized true
        }
        try {
            val db = dbLocked()
            db.beginTransaction()
            try {
                db.delete("play_sessions", "owner_pubkey != ?", arrayOf(keep))
                db.delete("play_secrets", "owner_pubkey != ?", arrayOf(keep))
                db.delete("play_stats", "owner_pubkey != ?", arrayOf(keep))
                db.delete("play_stat_events", "owner_pubkey != ?", arrayOf(keep))
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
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

    private fun parseObjectStrict(raw: String): JsonObject? = try {
        val reader = JsonReader(StringReader(raw)).apply { strictness = Strictness.STRICT }
        val adapter = com.google.gson.Gson().getAdapter(JsonElement::class.java)
        val el = adapter.read(reader)
        if (reader.peek() != JsonToken.END_DOCUMENT) null
        else if (el != null && el.isJsonObject) el.asJsonObject else null
    } catch (_: Exception) {
        null
    }

    private fun readHexMap(el: JsonElement?): Map<String, String>? {
        if (el == null || !el.isJsonObject) return null
        val out = LinkedHashMap<String, String>()
        for ((k, v) in el.asJsonObject.entrySet()) {
            if (!HEX64.matches(k)) return null
            if (!v.isJsonPrimitive || !v.asJsonPrimitive.isString) return null
            val value = v.asString
            if (!HEX64.matches(value)) return null
            out[k] = value
        }
        return out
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
