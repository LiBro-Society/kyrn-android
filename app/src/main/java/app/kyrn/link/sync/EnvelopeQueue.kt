package app.kyrn.link.sync

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteOpenHelper
import app.kyrn.nostr.toHexString
import java.io.File

enum class StageOutcome {
    STAGED,
    DUPLICATE,
    EXPIRED,
    RATE_LIMITED,
    BUFFER_FULL,
    WIPE_STALE
}

enum class EnqueueOutcome {
    INSERTED,
    ALREADY_PRESENT,
    REJECTED
}

data class FlushResult(
    val flushedIds: Set<String>,
    val flushedCount: Int,
    val rejectedCount: Int,
    val stale: Boolean,
    val failed: Boolean = false
)

class BurstStagingSession internal constructor(
    internal val generation: Long,
    private val maxEnvelopes: Int,
    private val maxBytes: Int,
    private val maxGiftWrapsPerPeer: Int,
    private val maxPostsPerAuthor: Int,
    private val maxPqPrekeysPerPeer: Int,
    private val maxKaspaPerPeer: Int,
    private val knownPersistedIds: Set<String>
) {
    private val lock = Any()
    private val staged = LinkedHashMap<String, StoredEnvelope>()
    private var stagedBytes = 0
    private var giftWrapCount = 0
    private var pqPrekeyCount = 0
    private var kaspaCount = 0
    private val authorPostBuckets = HashMap<String, MutableList<String>>()

    fun stage(envelope: StoredEnvelope, nowSec: Long): StageOutcome = synchronized(lock) {
        if (envelope.expiresAtSec <= nowSec) return StageOutcome.EXPIRED
        val idHex = envelope.envIdHex
        if (idHex in staged || idHex in knownPersistedIds) return StageOutcome.DUPLICATE
        val normTarget = envelope.targetPeerId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val normAuthor = envelope.authorPubkeyHex?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        var replacedId: String? = null
        var replacedBytes = 0
        if (envelope.envType == LinkEnvelope.ENV_NEARBY_POST_KIND1 &&
            !envelope.isDeletion &&
            !envelope.noReGossip &&
            normTarget == null &&
            normAuthor != null
        ) {
            val bucketKey = "$normAuthor:${if (envelope.isBoardPost) 1 else 0}"
            val bucket = authorPostBuckets[bucketKey]
            if (bucket != null && bucket.size >= maxPostsPerAuthor) {
                val oldestId = bucket.minByOrNull { staged[it]?.createdAtSec ?: Long.MAX_VALUE }
                val oldestEnv = oldestId?.let { staged[it] }
                if (oldestEnv == null || envelope.createdAtSec <= oldestEnv.createdAtSec) {
                    return StageOutcome.RATE_LIMITED
                }
                replacedId = oldestId
                replacedBytes = oldestEnv.bodySize
            }
        }
        val effectiveCount = staged.size - (if (replacedId != null) 1 else 0)
        val effectiveBytes = stagedBytes - replacedBytes
        if (effectiveCount >= maxEnvelopes || effectiveBytes + envelope.bodySize > maxBytes) {
            return StageOutcome.BUFFER_FULL
        }
        if (envelope.envType == LinkEnvelope.ENV_GIFT_WRAP_1059) {
            if (giftWrapCount >= maxGiftWrapsPerPeer) return StageOutcome.RATE_LIMITED
        }
        if (envelope.envType == LinkEnvelope.ENV_PQ_PREKEY_30078) {
            if (pqPrekeyCount >= maxPqPrekeysPerPeer) return StageOutcome.RATE_LIMITED
        }
        if (envelope.envType == LinkEnvelope.ENV_KASPA_HANDOFF_OR_RECEIPT) {
            if (kaspaCount >= maxKaspaPerPeer) return StageOutcome.RATE_LIMITED
        }
        if (envelope.envType == LinkEnvelope.ENV_NEARBY_POST_KIND1 &&
            !envelope.isDeletion &&
            !envelope.noReGossip &&
            normTarget == null &&
            normAuthor != null
        ) {
            val bucketKey = "$normAuthor:${if (envelope.isBoardPost) 1 else 0}"
            val bucket = authorPostBuckets.getOrPut(bucketKey) { ArrayList() }
            if (replacedId != null) {
                staged.remove(replacedId)
                stagedBytes -= replacedBytes
                bucket.remove(replacedId)
            }
            bucket.add(idHex)
        }
        when (envelope.envType) {
            LinkEnvelope.ENV_GIFT_WRAP_1059 -> giftWrapCount++
            LinkEnvelope.ENV_PQ_PREKEY_30078 -> pqPrekeyCount++
            LinkEnvelope.ENV_KASPA_HANDOFF_OR_RECEIPT -> kaspaCount++
        }
        staged[idHex] = envelope
        stagedBytes += envelope.bodySize
        StageOutcome.STAGED
    }

    fun stagedCount(): Int = synchronized(lock) { staged.size }

    fun stagedBytes(): Int = synchronized(lock) { stagedBytes }

    internal fun drainForFlush(): List<StoredEnvelope> = synchronized(lock) {
        if (staged.isEmpty()) return emptyList()
        val copy = ArrayList<StoredEnvelope>(staged.values)
        staged.clear()
        stagedBytes = 0
        giftWrapCount = 0
        pqPrekeyCount = 0
        kaspaCount = 0
        authorPostBuckets.clear()
        copy
    }

    fun clear() = synchronized(lock) {
        staged.clear()
        stagedBytes = 0
        giftWrapCount = 0
        pqPrekeyCount = 0
        kaspaCount = 0
        authorPostBuckets.clear()
    }
}

class EnvelopeQueue(
    context: Context,
    private val dbName: String = DB_NAME,
    private val clockSec: () -> Long = { System.currentTimeMillis() / 1_000L },
    private val maxStoredEnvelopes: Int = MAX_STORED_ENVELOPES,
    private val maxStoredBytes: Long = MAX_STORED_BYTES,
    private val maxStagedEnvelopes: Int = MAX_STAGED_ENVELOPES,
    private val maxStagedBytes: Int = MAX_STAGED_BYTES,
    private val maxGiftWrapsPerPeer: Int = MAX_GIFT_WRAPS_PER_PEER,
    private val maxPostsPerAuthor: Int = MAX_POSTS_PER_AUTHOR,
    private val maxPqPrekeysPerPeer: Int = MAX_PQ_PREKEYS_PER_PEER,
    private val maxKaspaPerPeer: Int = MAX_KASPA_PER_PEER,
    @Volatile var onHighPriorityEnqueued: (() -> Unit)? = null
) {
    init {
        require(maxStoredEnvelopes >= 1) { "maxStoredEnvelopes must be >= 1" }
        require(maxStoredBytes >= 1L) { "maxStoredBytes must be >= 1" }
        require(maxStagedEnvelopes >= 1) { "maxStagedEnvelopes must be >= 1" }
        require(maxStagedBytes >= 1) { "maxStagedBytes must be >= 1" }
        require(maxGiftWrapsPerPeer >= 1) { "maxGiftWrapsPerPeer must be >= 1" }
        require(maxPostsPerAuthor >= 1) { "maxPostsPerAuthor must be >= 1" }
        require(maxPqPrekeysPerPeer >= 1) { "maxPqPrekeysPerPeer must be >= 1" }
        require(maxKaspaPerPeer >= 1) { "maxKaspaPerPeer must be >= 1" }
    }

    private val appContext = context.applicationContext
    private val lock = Any()
    private var helper: QueueDbHelper? = null
    private var generation = 0L

    private val playRamBuffer = LinkedHashMap<String, StoredEnvelope>()
    private val playLocalOriginIds = HashSet<String>()
    private val receivedPlayDedup = LinkedHashMap<String, Long>()
    private val playTransientMisses = LinkedHashMap<String, Pair<Int, Long>>()

    @Volatile
    private var corrupt = false

    private inner class QueueDbHelper(ctx: Context) : SQLiteOpenHelper(
        ctx,
        dbName,
        null,
        DB_VERSION,
        DatabaseErrorHandler {
            corrupt = true
            throw SQLiteDatabaseCorruptException("kyrn_envelope_queue database is corrupt")
        }
    ) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE $TABLE_NAME (" +
                    "env_id TEXT PRIMARY KEY NOT NULL, " +
                    "env_type INTEGER NOT NULL, " +
                    "priority INTEGER NOT NULL, " +
                    "created_at_sec INTEGER NOT NULL, " +
                    "expires_at_sec INTEGER NOT NULL, " +
                    "author_pubkey TEXT, " +
                    "is_board INTEGER NOT NULL DEFAULT 0, " +
                    "is_deletion INTEGER NOT NULL DEFAULT 0, " +
                    "is_local INTEGER NOT NULL DEFAULT 0, " +
                    "target_peer_id TEXT, " +
                    "no_regossip INTEGER NOT NULL DEFAULT 0, " +
                    "body BLOB NOT NULL, " +
                    "body_size INTEGER NOT NULL, " +
                    "received_seq INTEGER NOT NULL)"
            )
            db.execSQL("CREATE INDEX idx_env_evict ON $TABLE_NAME(priority DESC, received_seq ASC)")
            db.execSQL("CREATE INDEX idx_env_expiry ON $TABLE_NAME(expires_at_sec ASC)")
            db.execSQL("CREATE INDEX idx_env_author ON $TABLE_NAME(env_type, is_deletion, author_pubkey)")
            db.execSQL("CREATE INDEX idx_env_prekey_author ON $TABLE_NAME(env_type, author_pubkey)")
            db.execSQL(
                "CREATE TABLE $META_TABLE (" +
                    "key TEXT PRIMARY KEY NOT NULL, " +
                    "value INTEGER NOT NULL)"
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                var hasIsLocal = false
                db.rawQuery("PRAGMA table_info($TABLE_NAME)", null).use { c ->
                    val nameIdx = c.getColumnIndex("name")
                    while (c.moveToNext()) {
                        if (nameIdx >= 0 && c.getString(nameIdx) == "is_local") {
                            hasIsLocal = true
                            break
                        }
                    }
                }
                if (!hasIsLocal) {
                    db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN is_local INTEGER NOT NULL DEFAULT 0")
                }
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_env_prekey_author ON $TABLE_NAME(env_type, author_pubkey)")
            }
            if (oldVersion < 3) {
                var hasTargetPeer = false
                var hasNoReGossip = false
                db.rawQuery("PRAGMA table_info($TABLE_NAME)", null).use { c ->
                    val nameIdx = c.getColumnIndex("name")
                    while (c.moveToNext()) {
                        val name = if (nameIdx >= 0) c.getString(nameIdx) else null
                        if (name == "target_peer_id") hasTargetPeer = true
                        if (name == "no_regossip") hasNoReGossip = true
                    }
                }
                if (!hasTargetPeer) {
                    db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN target_peer_id TEXT")
                }
                if (!hasNoReGossip) {
                    db.execSQL("ALTER TABLE $TABLE_NAME ADD COLUMN no_regossip INTEGER NOT NULL DEFAULT 0")
                }
            }
        }
    }

    fun isCorrupt(): Boolean = corrupt

    fun currentGeneration(): Long = synchronized(lock) { generation }

    fun openStagingSession(nowSec: Long = clockSec()): BurstStagingSession = synchronized(lock) {
        val knownIds = HashSet<String>()
        if (!corrupt && hasExistingDbLocked()) {
            try {
                val db = openDbLocked()
                db.rawQuery(
                    "SELECT env_id FROM $TABLE_NAME WHERE expires_at_sec > ?",
                    arrayOf(nowSec.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        knownIds.add(c.getString(0))
                    }
                }
            } catch (e: SQLiteDatabaseCorruptException) {
                corrupt = true
            } catch (_: Exception) {
            }
        }
        BurstStagingSession(
            generation = generation,
            maxEnvelopes = maxStagedEnvelopes,
            maxBytes = maxStagedBytes,
            maxGiftWrapsPerPeer = maxGiftWrapsPerPeer,
            maxPostsPerAuthor = maxPostsPerAuthor,
            maxPqPrekeysPerPeer = maxPqPrekeysPerPeer,
            maxKaspaPerPeer = maxKaspaPerPeer,
            knownPersistedIds = knownIds
        )
    }

    fun flushSession(session: BurstStagingSession, nowSec: Long = clockSec()): FlushResult {
        return synchronized(lock) {
            val items = session.drainForFlush()
            if (session.generation != generation) {
                return@synchronized FlushResult(
                    flushedIds = emptySet(),
                    flushedCount = 0,
                    rejectedCount = items.size,
                    stale = true
                )
            }
            if (items.isEmpty()) {
                return@synchronized FlushResult(
                    flushedIds = emptySet(),
                    flushedCount = 0,
                    rejectedCount = 0,
                    stale = false
                )
            }
            if (corrupt) {
                return@synchronized FlushResult(
                    flushedIds = emptySet(),
                    flushedCount = 0,
                    rejectedCount = items.size,
                    stale = false,
                    failed = true
                )
            }

            val flushedIds = LinkedHashSet<String>()
            var rejected = 0
            try {
                val db = openDbLocked()
                db.beginTransaction()
                try {
                    pruneExpiredLocked(db, nowSec)
                    for (env in items) {
                        if (insertWithPolicyLocked(db, env, nowSec, isLocal = false) == EnqueueOutcome.INSERTED) {
                            flushedIds.add(env.envIdHex)
                        } else {
                            rejected++
                        }
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                FlushResult(
                    flushedIds = flushedIds,
                    flushedCount = flushedIds.size,
                    rejectedCount = rejected,
                    stale = false
                )
            } catch (e: SQLiteDatabaseCorruptException) {
                corrupt = true
                FlushResult(
                    flushedIds = emptySet(),
                    flushedCount = 0,
                    rejectedCount = items.size,
                    stale = false,
                    failed = true
                )
            } catch (_: Exception) {
                FlushResult(
                    flushedIds = emptySet(),
                    flushedCount = 0,
                    rejectedCount = items.size,
                    stale = false,
                    failed = true
                )
            }
        }
    }

    fun enqueueLocalResult(
        envelope: StoredEnvelope,
        nowSec: Long = clockSec(),
        isLocal: Boolean = true
    ): EnqueueOutcome {
        if (envelope.envType == LinkEnvelope.ENV_PLAY_EPHEMERAL_05) {
            val playOutcome = synchronized(lock) {
                prunePlayRamLocked(nowSec)
                if (envelope.expiresAtSec <= nowSec ||
                    envelope.bodySize !in 1..LinkEnvelope.MAX_PLAY_EPHEMERAL_BODY_BYTES
                ) {
                    return@synchronized EnqueueOutcome.REJECTED
                }
                val idHex = envelope.envIdHex
                if (playRamBuffer.containsKey(idHex)) {
                    if (isLocal) playLocalOriginIds.add(idHex)
                    return@synchronized EnqueueOutcome.ALREADY_PRESENT
                }
                while (playRamBuffer.size >= MAX_PLAY_RAM_ENVELOPES) {
                    val oldestKey = playRamBuffer.keys.firstOrNull() ?: break
                    playRamBuffer.remove(oldestKey)
                    playLocalOriginIds.remove(oldestKey)
                }
                playRamBuffer[idHex] = envelope.withRouting(noReGossip = true)
                if (isLocal) {
                    playLocalOriginIds.add(idHex)
                }
                EnqueueOutcome.INSERTED
            }
            if (isLocal && playOutcome == EnqueueOutcome.INSERTED) {
                onHighPriorityEnqueued?.invoke()
            }
            return playOutcome
        }
        val outcome = synchronized(lock) {
            if (corrupt || envelope.expiresAtSec <= nowSec) return@synchronized EnqueueOutcome.REJECTED
            try {
                val db = openDbLocked()
                db.beginTransaction()
                val res = try {
                    pruneExpiredLocked(db, nowSec)
                    val insertOutcome = insertWithPolicyLocked(db, envelope, nowSec, isLocal = isLocal)
                    db.setTransactionSuccessful()
                    insertOutcome
                } finally {
                    db.endTransaction()
                }
                res
            } catch (e: SQLiteDatabaseCorruptException) {
                corrupt = true
                EnqueueOutcome.REJECTED
            } catch (_: Exception) {
                EnqueueOutcome.REJECTED
            }
        }
        if (isLocal && (
                outcome == EnqueueOutcome.INSERTED ||
                    (outcome == EnqueueOutcome.ALREADY_PRESENT && envelope.priority != EnvelopePriority.TIER_2)
                )
        ) {
            onHighPriorityEnqueued?.invoke()
        }
        return outcome
    }

    fun enqueueLocal(envelope: StoredEnvelope, nowSec: Long = clockSec()): Boolean =
        enqueueLocalResult(envelope, nowSec) == EnqueueOutcome.INSERTED

    fun listOfferedIds(
        limit: Int = LinkFrameCodec.MAX_ID_COUNT,
        nowSec: Long = clockSec(),
        remotePeerId: String? = null
    ): List<ByteArray> = synchronized(lock) {
        if (limit <= 0) return emptyList()
        val capped = minOf(limit, LinkFrameCodec.MAX_ID_COUNT)
        val normPeer = remotePeerId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val out = ArrayList<ByteArray>(capped)
        val seenHex = HashSet<String>(capped * 2)

        prunePlayRamLocked(nowSec)
        val playCap = minOf(HAVE_MAX_PLAY, capped)
        val playOffers = ArrayList<StoredEnvelope>(playCap)
        if (playLocalOriginIds.isNotEmpty() && playCap > 0) {
            val entries = playRamBuffer.entries.toList()
            for (i in entries.lastIndex downTo 0) {
                if (playOffers.size >= playCap) break
                val (hex, env) = entries[i]
                if (hex !in playLocalOriginIds) continue
                val target = env.targetPeerId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                if (target != null && target != normPeer) continue
                playOffers.add(env)
            }
            playOffers.reverse()
        }

        val dbBudget = (capped - playOffers.size).coerceAtLeast(0)
        if (!corrupt && hasExistingDbLocked() && dbBudget > 0) {
            val targetClause = if (normPeer != null) {
                "(target_peer_id IS NULL OR target_peer_id = ?)"
            } else {
                "target_peer_id IS NULL"
            }
            try {
                val db = openDbLocked()

                fun appendFromCursor(query: String, args: Array<String>, maxSize: Int) {
                    if (out.size >= maxSize) return
                    db.rawQuery(query, args).use { c ->
                        while (c.moveToNext() && out.size < maxSize) {
                            val hex = c.getString(0)
                            if (!seenHex.add(hex)) continue
                            val bytes = hexToBytes32(hex) ?: continue
                            out.add(bytes)
                        }
                    }
                }

                if (dbBudget >= 3) {
                    val tier0Quota = minOf(HAVE_MIN_TIER0, dbBudget / 4).coerceAtLeast(1)
                    val tier1Quota = minOf(HAVE_MIN_TIER1, (dbBudget * 3) / 8).coerceAtLeast(1)
                    val tier2Quota = (dbBudget - tier0Quota - tier1Quota).coerceAtLeast(1)
                    val tierQuotas = arrayOf(
                        EnvelopePriority.TIER_0.tier to tier0Quota,
                        EnvelopePriority.TIER_1.tier to tier1Quota,
                        EnvelopePriority.TIER_2.tier to tier2Quota
                    )
                    val tierQuery =
                        "SELECT env_id FROM $TABLE_NAME WHERE expires_at_sec > ? AND no_regossip = 0 " +
                            "AND priority = ? AND $targetClause " +
                            "ORDER BY received_seq DESC LIMIT ?"
                    for ((tier, quota) in tierQuotas) {
                        val args = if (normPeer != null) {
                            arrayOf(nowSec.toString(), tier.toString(), normPeer, quota.toString())
                        } else {
                            arrayOf(nowSec.toString(), tier.toString(), quota.toString())
                        }
                        appendFromCursor(tierQuery, args, dbBudget)
                    }
                }

                if (out.size < dbBudget) {
                    val backfillQuery =
                        "SELECT env_id FROM $TABLE_NAME WHERE expires_at_sec > ? AND no_regossip = 0 " +
                            "AND $targetClause " +
                            "ORDER BY priority ASC, received_seq DESC LIMIT ?"
                    val backfillArgs = if (normPeer != null) {
                        arrayOf(nowSec.toString(), normPeer, dbBudget.toString())
                    } else {
                        arrayOf(nowSec.toString(), dbBudget.toString())
                    }
                    appendFromCursor(backfillQuery, backfillArgs, dbBudget)
                }
            } catch (e: SQLiteDatabaseCorruptException) {
                corrupt = true
                return emptyList()
            } catch (_: Exception) {
                return emptyList()
            }
        }

        for (env in playOffers) {
            if (out.size >= capped) break
            if (seenHex.add(env.envIdHex)) {
                out.add(env.envId)
            }
        }

        if (out.size < capped && !corrupt && hasExistingDbLocked()) {
            val targetClause = if (normPeer != null) {
                "(target_peer_id IS NULL OR target_peer_id = ?)"
            } else {
                "target_peer_id IS NULL"
            }
            try {
                val db = openDbLocked()
                val backfillQuery =
                    "SELECT env_id FROM $TABLE_NAME WHERE expires_at_sec > ? AND no_regossip = 0 " +
                        "AND $targetClause " +
                        "ORDER BY priority ASC, received_seq DESC LIMIT ?"
                val backfillArgs = if (normPeer != null) {
                    arrayOf(nowSec.toString(), normPeer, capped.toString())
                } else {
                    arrayOf(nowSec.toString(), capped.toString())
                }
                db.rawQuery(backfillQuery, backfillArgs).use { c ->
                    while (c.moveToNext() && out.size < capped) {
                        val hex = c.getString(0)
                        if (!seenHex.add(hex)) continue
                        val bytes = hexToBytes32(hex) ?: continue
                        out.add(bytes)
                    }
                }
            } catch (e: SQLiteDatabaseCorruptException) {
                corrupt = true
            } catch (_: Exception) {
            }
        }

        out
    }

    fun getEnvelopeById(envId: ByteArray, nowSec: Long = clockSec()): StoredEnvelope? {
        if (envId.size != LinkEnvelope.ENV_ID_BYTES) return null
        return getEnvelopeByIdHex(envId.toHexString(), nowSec)
    }

    fun getEnvelopeByIdHex(envIdHex: String, nowSec: Long = clockSec()): StoredEnvelope? = synchronized(lock) {
        if (envIdHex.length != LinkEnvelope.ENV_ID_BYTES * 2) return null
        val normHex = envIdHex.lowercase()
        prunePlayRamLocked(nowSec)
        playRamBuffer[normHex]?.let { return it }
        if (corrupt || !hasExistingDbLocked()) return null
        try {
            val db = openDbLocked()
            db.rawQuery(
                "SELECT env_id, env_type, priority, created_at_sec, expires_at_sec, " +
                    "author_pubkey, is_board, is_deletion, body, target_peer_id, no_regossip " +
                    "FROM $TABLE_NAME WHERE env_id = ? AND expires_at_sec > ?",
                arrayOf(envIdHex, nowSec.toString())
            ).use { c ->
                if (!c.moveToFirst()) return null
                val idBytes = hexToBytes32(c.getString(0)) ?: return null
                val envType = c.getInt(1).toUByte()
                val priority = EnvelopePriority.fromTier(c.getInt(2)) ?: return null
                StoredEnvelope(
                    envType = envType,
                    envId = idBytes,
                    priority = priority,
                    createdAtSec = c.getLong(3),
                    expiresAtSec = c.getLong(4),
                    body = c.getBlob(8),
                    authorPubkeyHex = if (c.isNull(5)) null else c.getString(5),
                    isBoardPost = c.getInt(6) != 0,
                    isDeletion = c.getInt(7) != 0,
                    targetPeerId = if (c.isNull(9)) null else c.getString(9),
                    noReGossip = c.getInt(10) != 0
                )
            }
        } catch (e: SQLiteDatabaseCorruptException) {
            corrupt = true
            null
        } catch (_: Exception) {
            null
        }
    }

    fun getPrekeyEnvelopeForAuthor(authorPubkeyHex: String, nowSec: Long = clockSec()): StoredEnvelope? =
        synchronized(lock) {
            val normAuthor = authorPubkeyHex.trim().lowercase()
            if (corrupt || normAuthor.length != 64 || !hasExistingDbLocked()) return null
            try {
                val db = openDbLocked()
                db.rawQuery(
                    "SELECT env_id, env_type, priority, created_at_sec, expires_at_sec, " +
                        "author_pubkey, is_board, is_deletion, body, target_peer_id, no_regossip " +
                        "FROM $TABLE_NAME WHERE env_type = ? AND author_pubkey = ? AND expires_at_sec > ? " +
                        "ORDER BY created_at_sec DESC LIMIT 1",
                    arrayOf(
                        LinkEnvelope.ENV_PQ_PREKEY_30078.toInt().toString(),
                        normAuthor,
                        nowSec.toString()
                    )
                ).use { c ->
                    if (!c.moveToFirst()) return null
                    val idBytes = hexToBytes32(c.getString(0)) ?: return null
                    val envType = c.getInt(1).toUByte()
                    val priority = EnvelopePriority.fromTier(c.getInt(2)) ?: return null
                    StoredEnvelope(
                        envType = envType,
                        envId = idBytes,
                        priority = priority,
                        createdAtSec = c.getLong(3),
                        expiresAtSec = c.getLong(4),
                        body = c.getBlob(8),
                        authorPubkeyHex = if (c.isNull(5)) null else c.getString(5),
                        isBoardPost = c.getInt(6) != 0,
                        isDeletion = c.getInt(7) != 0,
                        targetPeerId = if (c.isNull(9)) null else c.getString(9),
                        noReGossip = c.getInt(10) != 0
                    )
                }
            } catch (e: SQLiteDatabaseCorruptException) {
                corrupt = true
                null
            } catch (_: Exception) {
                null
            }
        }

    fun deleteByIdHex(envIdHex: String): Boolean = synchronized(lock) {
        if (envIdHex.length != LinkEnvelope.ENV_ID_BYTES * 2) return false
        val normHex = envIdHex.lowercase()
        val removedRam = playRamBuffer.remove(normHex) != null
        playLocalOriginIds.remove(normHex)
        if (removedRam) return true
        if (corrupt || !hasExistingDbLocked()) return false
        try {
            openDbLocked().delete(TABLE_NAME, "env_id = ?", arrayOf(normHex)) > 0
        } catch (e: SQLiteDatabaseCorruptException) {
            corrupt = true
            false
        } catch (_: Exception) {
            false
        }
    }

    fun isLocalPlayEnvelope(envIdHex: String, nowSec: Long = clockSec()): Boolean = synchronized(lock) {
        prunePlayRamLocked(nowSec)
        val normHex = envIdHex.lowercase()
        normHex in playLocalOriginIds && playRamBuffer.containsKey(normHex)
    }

    fun playRamCount(nowSec: Long = clockSec()): Int = synchronized(lock) {
        prunePlayRamLocked(nowSec)
        playRamBuffer.size
    }

    fun markNoReGossip(envIdHex: String): Boolean = synchronized(lock) {
        if (corrupt || envIdHex.length != LinkEnvelope.ENV_ID_BYTES * 2 || !hasExistingDbLocked()) return false
        try {
            val cv = ContentValues(1).apply { put("no_regossip", 1) }
            openDbLocked().update(TABLE_NAME, cv, "env_id = ?", arrayOf(envIdHex.lowercase())) > 0
        } catch (e: SQLiteDatabaseCorruptException) {
            corrupt = true
            false
        } catch (_: Exception) {
            false
        }
    }

    fun recordReceivedPlayIds(entries: Map<String, Long>, nowSec: Long = clockSec()) = synchronized(lock) {
        prunePlayDedupLocked(nowSec)
        for ((rawId, expiresAtSec) in entries) {
            if (rawId.length != LinkEnvelope.ENV_ID_BYTES * 2 || expiresAtSec <= nowSec) continue
            val normId = rawId.lowercase()
            playTransientMisses.remove(normId)
            receivedPlayDedup.remove(normId)
            receivedPlayDedup[normId] = expiresAtSec
        }
        while (receivedPlayDedup.size > MAX_PLAY_DEDUP_IDS) {
            val oldest = receivedPlayDedup.keys.firstOrNull() ?: break
            receivedPlayDedup.remove(oldest)
        }
    }

    fun recordTransientPlayMiss(
        envIdHex: String,
        expiresAtSec: Long,
        nowSec: Long = clockSec()
    ) = synchronized(lock) {
        if (envIdHex.length != LinkEnvelope.ENV_ID_BYTES * 2 || expiresAtSec <= nowSec) return@synchronized
        prunePlayDedupLocked(nowSec)
        val normId = envIdHex.lowercase()
        val prev = playTransientMisses[normId]?.first ?: 0
        val next = prev + 1
        if (next >= MAX_PLAY_TRANSIENT_RETRIES) {
            playTransientMisses.remove(normId)
            receivedPlayDedup.remove(normId)
            receivedPlayDedup[normId] = expiresAtSec
            while (receivedPlayDedup.size > MAX_PLAY_DEDUP_IDS) {
                val oldest = receivedPlayDedup.keys.firstOrNull() ?: break
                receivedPlayDedup.remove(oldest)
            }
        } else {
            playTransientMisses.remove(normId)
            playTransientMisses[normId] = next to expiresAtSec
            while (playTransientMisses.size > MAX_PLAY_DEDUP_IDS) {
                val oldest = playTransientMisses.keys.firstOrNull() ?: break
                playTransientMisses.remove(oldest)
            }
        }
    }

    fun containsId(envId: ByteArray, nowSec: Long = clockSec()): Boolean {
        if (envId.size != LinkEnvelope.ENV_ID_BYTES) return false
        return synchronized(lock) {
            val idHex = envId.toHexString()
            prunePlayRamLocked(nowSec)
            prunePlayDedupLocked(nowSec)
            if (playRamBuffer.containsKey(idHex) || receivedPlayDedup.containsKey(idHex)) {
                return@synchronized true
            }
            if (corrupt || !hasExistingDbLocked()) return@synchronized false
            try {
                openDbLocked().rawQuery(
                    "SELECT 1 FROM $TABLE_NAME WHERE env_id = ? AND expires_at_sec > ? LIMIT 1",
                    arrayOf(idHex, nowSec.toString())
                ).use { it.moveToFirst() }
            } catch (e: SQLiteDatabaseCorruptException) {
                corrupt = true
                false
            } catch (_: Exception) {
                false
            }
        }
    }

    fun count(nowSec: Long = clockSec()): Int = synchronized(lock) {
        if (corrupt || !hasExistingDbLocked()) return 0
        try {
            openDbLocked().rawQuery(
                "SELECT COUNT(*) FROM $TABLE_NAME WHERE expires_at_sec > ?",
                arrayOf(nowSec.toString())
            ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        } catch (e: SQLiteDatabaseCorruptException) {
            corrupt = true
            0
        } catch (_: Exception) {
            0
        }
    }

    fun totalBytes(nowSec: Long = clockSec()): Long = synchronized(lock) {
        if (corrupt || !hasExistingDbLocked()) return 0L
        try {
            openDbLocked().rawQuery(
                "SELECT COALESCE(SUM(body_size), 0) FROM $TABLE_NAME WHERE expires_at_sec > ?",
                arrayOf(nowSec.toString())
            ).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        } catch (e: SQLiteDatabaseCorruptException) {
            corrupt = true
            0L
        } catch (_: Exception) {
            0L
        }
    }

    fun wipe(): Boolean = synchronized(lock) {
        generation++
        playRamBuffer.clear()
        playLocalOriginIds.clear()
        receivedPlayDedup.clear()
        playTransientMisses.clear()
        val dbPath = try {
            appContext.getDatabasePath(dbName)
        } catch (_: Exception) {
            null
        }
        try {
            helper?.close()
        } catch (_: Exception) {
        }
        helper = null
        corrupt = false
        try {
            appContext.deleteDatabase(dbName)
        } catch (_: Exception) {
        }
        if (dbPath == null) return@synchronized true
        val files = arrayOf(
            dbPath,
            File(dbPath.path + "-wal"),
            File(dbPath.path + "-shm"),
            File(dbPath.path + "-journal")
        )
        var allGone = true
        for (f in files) {
            deleteQuietly(f)
            if (f.exists()) allGone = false
        }
        allGone
    }

    internal fun closeForTests(): Unit = synchronized(lock) {
        try {
            helper?.close()
        } catch (_: Exception) {
        }
        helper = null
        corrupt = false
    }

    internal fun touchForTests(): Unit = synchronized(lock) {
        openDbLocked()
    }

    private fun hasExistingDbLocked(): Boolean {
        if (helper != null) return true
        return try {
            appContext.getDatabasePath(dbName).exists()
        } catch (_: Exception) {
            false
        }
    }

    private fun openDbLocked(): SQLiteDatabase {
        if (corrupt) {
            throw SQLiteDatabaseCorruptException("kyrn_envelope_queue database is marked corrupt")
        }
        val db = try {
            (helper ?: QueueDbHelper(appContext).also { helper = it }).writableDatabase
        } catch (e: SQLiteDatabaseCorruptException) {
            corrupt = true
            throw e
        }
        if (corrupt) {
            throw SQLiteDatabaseCorruptException("kyrn_envelope_queue database is marked corrupt")
        }
        return db
    }

    private fun prunePlayRamLocked(nowSec: Long) {
        if (playRamBuffer.isEmpty()) return
        val iter = playRamBuffer.entries.iterator()
        while (iter.hasNext()) {
            val (key, env) = iter.next()
            if (env.expiresAtSec <= nowSec) {
                iter.remove()
                playLocalOriginIds.remove(key)
            }
        }
    }

    private fun prunePlayDedupLocked(nowSec: Long) {
        if (receivedPlayDedup.isEmpty()) return
        val iter = receivedPlayDedup.entries.iterator()
        while (iter.hasNext()) {
            val (_, expiresAt) = iter.next()
            if (expiresAt <= nowSec) {
                iter.remove()
            }
        }
    }

    private fun pruneExpiredLocked(db: SQLiteDatabase, nowSec: Long) {
        db.delete(TABLE_NAME, "expires_at_sec <= ?", arrayOf(nowSec.toString()))
    }

    private fun insertWithPolicyLocked(
        db: SQLiteDatabase,
        env: StoredEnvelope,
        nowSec: Long,
        isLocal: Boolean
    ): EnqueueOutcome {
        if (env.expiresAtSec <= nowSec) return EnqueueOutcome.REJECTED
        val idHex = env.envIdHex
        val exists = db.rawQuery(
            "SELECT 1 FROM $TABLE_NAME WHERE env_id = ? LIMIT 1",
            arrayOf(idHex)
        ).use { it.moveToFirst() }
        if (exists) {
            if (isLocal && env.targetPeerId != null) {
                val normTarget = env.targetPeerId.trim().lowercase().takeIf { it.isNotEmpty() }
                val update = ContentValues().apply {
                    if (normTarget != null) put("target_peer_id", normTarget) else putNull("target_peer_id")
                }
                db.update(TABLE_NAME, update, "env_id = ? AND is_local = 1", arrayOf(idHex))
            }
            return EnqueueOutcome.ALREADY_PRESENT
        }

        val normTarget = env.targetPeerId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val normAuthor = env.authorPubkeyHex?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

        var replacePrekeyAuthor: String? = null
        if (env.envType == LinkEnvelope.ENV_PQ_PREKEY_30078 && normAuthor != null) {
            val latestExistingCreatedAt = db.rawQuery(
                "SELECT MAX(created_at_sec) FROM $TABLE_NAME WHERE env_type = ? AND author_pubkey = ?",
                arrayOf(LinkEnvelope.ENV_PQ_PREKEY_30078.toInt().toString(), normAuthor)
            ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
            if (latestExistingCreatedAt != null) {
                if (latestExistingCreatedAt >= env.createdAtSec) {
                    return EnqueueOutcome.REJECTED
                }
                replacePrekeyAuthor = normAuthor
            }
        }

        val prePlannedEvictions = ArrayList<Pair<String, Long>>()
        if (env.envType == LinkEnvelope.ENV_NEARBY_POST_KIND1 && !env.isDeletion) {
            if (!env.noReGossip && normTarget == null && normAuthor != null) {
                data class AuthorPostRow(val id: String, val createdAtSec: Long, val bodySize: Long)
                val existingRows = ArrayList<AuthorPostRow>()
                db.rawQuery(
                    "SELECT env_id, created_at_sec, body_size FROM $TABLE_NAME " +
                        "WHERE env_type = ? AND is_deletion = 0 AND is_board = ? " +
                        "AND no_regossip = 0 AND target_peer_id IS NULL AND author_pubkey = ? " +
                        "ORDER BY created_at_sec ASC, received_seq ASC",
                    arrayOf(
                        LinkEnvelope.ENV_NEARBY_POST_KIND1.toInt().toString(),
                        if (env.isBoardPost) "1" else "0",
                        normAuthor
                    )
                ).use { c ->
                    while (c.moveToNext()) {
                        existingRows.add(AuthorPostRow(c.getString(0), c.getLong(1), c.getLong(2)))
                    }
                }
                if (existingRows.size >= maxPostsPerAuthor) {
                    val evictCount = existingRows.size - maxPostsPerAuthor + 1
                    val thresholdTs = existingRows[evictCount - 1].createdAtSec
                    val newerEnough = env.createdAtSec > thresholdTs ||
                        (isLocal && env.createdAtSec >= thresholdTs)
                    if (!newerEnough) return EnqueueOutcome.REJECTED
                    for (i in 0 until evictCount) {
                        prePlannedEvictions.add(existingRows[i].id to existingRows[i].bodySize)
                    }
                }
            } else if (normTarget != null) {
                val existingRows = ArrayList<Pair<String, Long>>()
                val localFilter = if (!isLocal) "AND is_local = 0 " else ""
                db.rawQuery(
                    "SELECT env_id, body_size FROM $TABLE_NAME " +
                        "WHERE env_type = ? AND is_deletion = 0 AND target_peer_id = ? $localFilter" +
                        "ORDER BY received_seq ASC",
                    arrayOf(LinkEnvelope.ENV_NEARBY_POST_KIND1.toInt().toString(), normTarget)
                ).use { c ->
                    while (c.moveToNext()) {
                        existingRows.add(c.getString(0) to c.getLong(1))
                    }
                }
                if (existingRows.size >= MAX_DIRECTED_FEED_PER_PEER) {
                    val evictCount = existingRows.size - MAX_DIRECTED_FEED_PER_PEER + 1
                    for (i in 0 until evictCount) {
                        prePlannedEvictions.add(existingRows[i])
                    }
                }
            } else if (env.noReGossip) {
                val existingRows = ArrayList<Pair<String, Long>>()
                val localFilter = if (!isLocal) "AND is_local = 0 " else ""
                db.rawQuery(
                    "SELECT env_id, body_size FROM $TABLE_NAME " +
                        "WHERE env_type = ? AND is_deletion = 0 AND no_regossip = 1 " +
                        "AND target_peer_id IS NULL $localFilter" +
                        "ORDER BY received_seq ASC",
                    arrayOf(LinkEnvelope.ENV_NEARBY_POST_KIND1.toInt().toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        existingRows.add(c.getString(0) to c.getLong(1))
                    }
                }
                if (existingRows.size >= MAX_NOREGOSSIP_POSTS) {
                    val evictCount = existingRows.size - MAX_NOREGOSSIP_POSTS + 1
                    for (i in 0 until evictCount) {
                        prePlannedEvictions.add(existingRows[i])
                    }
                }
            }
        }

        if (!ensureCapacityLocked(db, env.priority, env.bodySize.toLong(), isLocal, prePlannedEvictions)) {
            return EnqueueOutcome.REJECTED
        }

        if (replacePrekeyAuthor != null) {
            db.delete(
                TABLE_NAME,
                "env_type = ? AND author_pubkey = ?",
                arrayOf(LinkEnvelope.ENV_PQ_PREKEY_30078.toInt().toString(), replacePrekeyAuthor)
            )
        }

        val seq = nextReceivedSeqLocked(db)
        val values = ContentValues().apply {
            put("env_id", idHex)
            put("env_type", env.envType.toInt())
            put("priority", env.priority.tier)
            put("created_at_sec", env.createdAtSec)
            put("expires_at_sec", env.expiresAtSec)
            if (normAuthor != null) put("author_pubkey", normAuthor) else putNull("author_pubkey")
            put("is_board", if (env.isBoardPost) 1 else 0)
            put("is_deletion", if (env.isDeletion) 1 else 0)
            put("is_local", if (isLocal) 1 else 0)
            if (normTarget != null) put("target_peer_id", normTarget) else putNull("target_peer_id")
            put("no_regossip", if (env.noReGossip) 1 else 0)
            put("body", env.body)
            put("body_size", env.bodySize)
            put("received_seq", seq)
        }
        return if (db.insertWithOnConflict(TABLE_NAME, null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L) {
            EnqueueOutcome.INSERTED
        } else {
            EnqueueOutcome.ALREADY_PRESENT
        }
    }

    private fun ensureCapacityLocked(
        db: SQLiteDatabase,
        incomingPriority: EnvelopePriority,
        incomingBytes: Long,
        isLocal: Boolean,
        prePlannedEvictions: List<Pair<String, Long>> = emptyList()
    ): Boolean {
        if (incomingBytes > maxStoredBytes) return false
        val currentCount = db.rawQuery("SELECT COUNT(*) FROM $TABLE_NAME", null)
            .use { if (it.moveToFirst()) it.getInt(0) else 0 }
        val currentBytes = db.rawQuery("SELECT COALESCE(SUM(body_size), 0) FROM $TABLE_NAME", null)
            .use { if (it.moveToFirst()) it.getLong(0) else 0L }

        val toEvict = ArrayList<String>(prePlannedEvictions.size)
        val prePlannedSet = HashSet<String>(prePlannedEvictions.size)
        var simulatedCount = currentCount
        var simulatedBytes = currentBytes
        for ((evictId, evictBytes) in prePlannedEvictions) {
            if (prePlannedSet.add(evictId)) {
                toEvict.add(evictId)
                simulatedCount--
                simulatedBytes -= evictBytes
            }
        }

        if (simulatedCount + 1 <= maxStoredEnvelopes && simulatedBytes + incomingBytes <= maxStoredBytes) {
            for (candidateId in toEvict) {
                db.delete(TABLE_NAME, "env_id = ?", arrayOf(candidateId))
            }
            return true
        }

        val whereClause = if (!isLocal) {
            "priority >= ? AND NOT (priority = ? AND is_local = 1)"
        } else {
            "priority >= ?"
        }
        val whereArgs = if (!isLocal) {
            arrayOf(incomingPriority.tier.toString(), incomingPriority.tier.toString())
        } else {
            arrayOf(incomingPriority.tier.toString())
        }
        db.rawQuery(
            "SELECT env_id, body_size FROM $TABLE_NAME WHERE $whereClause " +
                "ORDER BY priority DESC, no_regossip DESC, is_local ASC, received_seq ASC",
            whereArgs
        ).use { c ->
            while (c.moveToNext() &&
                (simulatedCount + 1 > maxStoredEnvelopes || simulatedBytes + incomingBytes > maxStoredBytes)
            ) {
                val candidateId = c.getString(0)
                if (candidateId in prePlannedSet) continue
                toEvict.add(candidateId)
                simulatedCount--
                simulatedBytes -= c.getLong(1)
            }
        }

        if (simulatedCount + 1 > maxStoredEnvelopes || simulatedBytes + incomingBytes > maxStoredBytes) {
            return false
        }

        for (candidateId in toEvict) {
            db.delete(TABLE_NAME, "env_id = ?", arrayOf(candidateId))
        }
        return true
    }

    private fun nextReceivedSeqLocked(db: SQLiteDatabase): Long {
        val current = db.rawQuery(
            "SELECT value FROM $META_TABLE WHERE key = ?",
            arrayOf(SEQ_META_KEY)
        ).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        val next = current + 1L
        val cv = ContentValues().apply {
            put("key", SEQ_META_KEY)
            put("value", next)
        }
        db.insertWithOnConflict(META_TABLE, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        return next
    }

    private fun deleteQuietly(file: File) {
        try {
            if (file.exists()) file.delete()
        } catch (_: Exception) {
        }
    }

    private fun hexToBytes32(hex: String): ByteArray? {
        if (hex.length != LinkEnvelope.ENV_ID_BYTES * 2) return null
        val out = ByteArray(LinkEnvelope.ENV_ID_BYTES)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    companion object {
        const val DB_NAME = "kyrn_envelope_queue.db"
        const val DB_VERSION = 3

        const val MAX_STORED_ENVELOPES = 512
        const val MAX_STORED_BYTES = 4L * 1024L * 1024L
        const val MAX_STAGED_ENVELOPES = 64
        const val MAX_STAGED_BYTES = 1024 * 1024
        const val MAX_GIFT_WRAPS_PER_PEER = 16
        const val MAX_POSTS_PER_AUTHOR = 5
        const val MAX_DIRECTED_FEED_PER_PEER = 50
        const val MAX_NOREGOSSIP_POSTS = 64
        const val HAVE_MIN_TIER0 = 16
        const val HAVE_MIN_TIER1 = 24
        const val HAVE_MAX_PLAY = 8
        const val MAX_PLAY_DEDUP_IDS = 256
        const val MAX_PLAY_TRANSIENT_RETRIES = 3
        const val MAX_PQ_PREKEYS_PER_PEER = 8
        const val MAX_KASPA_PER_PEER = 4
        const val MAX_PLAY_RAM_ENVELOPES = 64

        private const val TABLE_NAME = "envelopes"
        private const val META_TABLE = "queue_meta"
        private const val SEQ_META_KEY = "received_seq"

        fun deleteDatabaseFiles(context: Context, dbName: String = DB_NAME): Boolean {
            val app = context.applicationContext
            val dbPath = try {
                app.getDatabasePath(dbName)
            } catch (_: Exception) {
                null
            }
            try {
                app.deleteDatabase(dbName)
            } catch (_: Exception) {
            }
            if (dbPath == null) return true
            val files = arrayOf(
                dbPath,
                File(dbPath.path + "-wal"),
                File(dbPath.path + "-shm"),
                File(dbPath.path + "-journal")
            )
            var allGone = true
            for (f in files) {
                try { if (f.exists()) f.delete() } catch (_: Exception) { }
                if (f.exists()) allGone = false
            }
            return allGone
        }
    }
}
