package app.kyrn.feed

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import app.kyrn.board.BoardLimits
import app.kyrn.feed.media.PostMediaCache

class FeedDatabase private constructor(
    context: Context,
    databaseName: String = DATABASE_NAME
) : SQLiteOpenHelper(context.applicationContext, databaseName, null, DATABASE_VERSION) {
    companion object {
        private const val DATABASE_NAME = "feed_cache.db"
        private const val DATABASE_VERSION = 9

        private const val TABLE_PROFILES = "cached_profiles"
        private const val TABLE_POSTS = "cached_posts"
        private const val TABLE_PENDING = "pending_publishes"
        private const val TABLE_FOLLOWS = "follows"
        private const val TABLE_FOLLOWERS = "followers"
        private const val TABLE_INTERACTIONS = "post_interactions"
        private const val REPOST_ACTOR_CHUNK = 400
        private const val TABLE_ALERTS = "user_alerts"
        private const val TABLE_RELAY_LISTS = "cached_relay_lists"
        private const val TABLE_NEARBY_POSTS = "nearby_posts"
        private const val TABLE_DELETED_POSTS = "deleted_posts"
        private const val TABLE_FY_SIGNALS = "fy_signals"
        private const val TABLE_FY_PREFS = "fy_preferences"

        private const val MAX_FY_SIGNALS_PER_ACCOUNT = 500
        private const val MAX_FY_PREFS_PER_ACCOUNT = 256
        private const val FY_TARGET_AUTHOR = "author"
        private const val FY_TARGET_TOPIC = "topic"
        private const val FY_PREF_FOLLOW_TOPIC = "follow_topic"
        private const val FY_PREF_SHOW_LESS_AUTHOR = "show_less_author"
        private const val FY_PREF_SHOW_LESS_TOPIC = "show_less_topic"

        private const val MAX_CACHED_POSTS = 400
        private const val MAX_OWN_CACHED_POSTS = 100
        private const val MAX_NEARBY_POSTS = 100
        private const val MAX_NEARBY_PER_AUTHOR = 5
        private const val MAX_NEARBY_REPLIES = 200
        private const val MAX_NEARBY_REPLIES_PER_AUTHOR = 15
        private const val MAX_ALERTS = 100
        private const val MIN_ACCEPTED_RELAYS = 2
        const val OUTBOX_MAX_AGE_MS = 7L * 24L * 3600L * 1000L

        fun isPermanentRelayRejection(message: String?): Boolean {
            val norm = message?.trim()?.lowercase().orEmpty()
            return !norm.startsWith("rate-limited:") && !norm.startsWith("auth-required:")
        }

        @Volatile
        private var instance: FeedDatabase? = null

        fun getInstance(context: Context): FeedDatabase =
            instance ?: synchronized(this) {
                instance ?: FeedDatabase(context.applicationContext).also { instance = it }
            }

        internal fun createForTest(context: Context, databaseName: String): FeedDatabase =
            FeedDatabase(context.applicationContext, databaseName)
    }

    data class PendingPublish(
        val event: NostrEvent,
        val acceptedRelays: Set<String>,
        val lastError: String?,
        val queuedAtMs: Long,
        val baseCreatedAt: Int = 0,
        val heldConflict: Boolean = false,
        val serverEvent: NostrEvent? = null,
        val rejectedRelays: Set<String> = emptySet(),
        val viaGatewayPeerId: String? = null
    ) {
        val sentViaGateway: Boolean get() = viaGatewayPeerId != null
    }

    data class PostStats(
        val replyCount: Int = 0,
        val repostCount: Int = 0,
        val likeCount: Int = 0,
        val tipCount: Int = 0,
        val tipTotalSompi: Long = 0L,
        val baseTipCount: Int = 0,
        val likedByMe: Boolean = false,
        val repostedByMe: Boolean = false,
        val tippedByMe: Boolean = false
    )

    data class FeedAlert(
        val id: String,
        val actorPubkey: String,
        val kind: Int,
        val targetPostId: String?,
        val text: String,
        val createdAt: Int
    )

    private val lock = Any()
    private val gson = Gson()
    private val stringSetType = object : TypeToken<List<String>>() {}.type

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_PROFILES (
                pubkey TEXT PRIMARY KEY,
                event_json TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE $TABLE_POSTS (
                id TEXT PRIMARY KEY,
                pubkey TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                text TEXT NOT NULL,
                event_json TEXT NOT NULL,
                reply_to_id TEXT,
                root_id TEXT,
                reply_to_pubkey TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_cached_posts_created ON $TABLE_POSTS (created_at DESC)")
        db.execSQL("CREATE INDEX idx_cached_posts_root ON $TABLE_POSTS (root_id, reply_to_id)")
        db.execSQL(
            """
            CREATE TABLE $TABLE_PENDING (
                event_id TEXT PRIMARY KEY,
                pubkey TEXT NOT NULL,
                kind INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                event_json TEXT NOT NULL,
                accepted_relays TEXT NOT NULL,
                last_error TEXT,
                queued_at_ms INTEGER NOT NULL,
                base_created_at INTEGER NOT NULL DEFAULT 0,
                held_conflict INTEGER NOT NULL DEFAULT 0,
                server_event_json TEXT,
                rejected_relays TEXT NOT NULL DEFAULT '[]',
                via_gateway TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_pending_pubkey ON $TABLE_PENDING (pubkey, created_at ASC)")
        createSocialTables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE $TABLE_POSTS ADD COLUMN reply_to_id TEXT")
            db.execSQL("ALTER TABLE $TABLE_POSTS ADD COLUMN root_id TEXT")
            db.execSQL("ALTER TABLE $TABLE_POSTS ADD COLUMN reply_to_pubkey TEXT")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_cached_posts_root ON $TABLE_POSTS (root_id, reply_to_id)")
            createSocialTables(db)
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE $TABLE_PENDING ADD COLUMN base_created_at INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE $TABLE_PENDING ADD COLUMN held_conflict INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE $TABLE_PENDING ADD COLUMN server_event_json TEXT")
            db.execSQL("ALTER TABLE $TABLE_PENDING ADD COLUMN rejected_relays TEXT NOT NULL DEFAULT '[]'")
        }
        if (oldVersion < 4) {
            createRelayListTable(db)
        }
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE $TABLE_PENDING ADD COLUMN via_gateway TEXT")
        }
        if (oldVersion < 6) {
            createFollowersTable(db)
        }
        if (oldVersion < 7) {
            createNearbyPostsTable(db)
        }
        if (oldVersion < 8) {
            createDeletedPostsTable(db)
        }
        if (oldVersion < 9) {
            createForYouTables(db)
        }
    }

    private fun createForYouTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_FY_SIGNALS (
                account_pubkey TEXT NOT NULL,
                target_type TEXT NOT NULL,
                target_key TEXT NOT NULL,
                likes INTEGER NOT NULL DEFAULT 0,
                replies INTEGER NOT NULL DEFAULT 0,
                reposts INTEGER NOT NULL DEFAULT 0,
                tips INTEGER NOT NULL DEFAULT 0,
                opens INTEGER NOT NULL DEFAULT 0,
                scroll_pasts INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL,
                PRIMARY KEY (account_pubkey, target_type, target_key)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_fy_signals_lru ON $TABLE_FY_SIGNALS (account_pubkey, updated_at_ms ASC)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_FY_PREFS (
                account_pubkey TEXT NOT NULL,
                pref_type TEXT NOT NULL,
                pref_key TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                PRIMARY KEY (account_pubkey, pref_type, pref_key)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_fy_prefs_lru ON $TABLE_FY_PREFS (account_pubkey, updated_at_ms ASC)")
    }

    private fun createDeletedPostsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_DELETED_POSTS (
                post_id TEXT PRIMARY KEY,
                deleted_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun createNearbyPostsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_NEARBY_POSTS (
                event_id TEXT PRIMARY KEY,
                heard_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_nearby_posts_heard ON $TABLE_NEARBY_POSTS (heard_at_ms DESC)")
    }

    private fun createFollowersTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_FOLLOWERS (
                pubkey TEXT PRIMARY KEY,
                observed_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun createRelayListTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_RELAY_LISTS (
                pubkey TEXT PRIMARY KEY,
                event_json TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun createSocialTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_FOLLOWS (
                pubkey TEXT PRIMARY KEY,
                added_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_INTERACTIONS (
                event_id TEXT PRIMARY KEY,
                target_post_id TEXT NOT NULL,
                actor_pubkey TEXT NOT NULL,
                kind INTEGER NOT NULL,
                content TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_interactions_target ON $TABLE_INTERACTIONS (target_post_id)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_ALERTS (
                event_id TEXT PRIMARY KEY,
                actor_pubkey TEXT NOT NULL,
                kind INTEGER NOT NULL,
                target_post_id TEXT,
                text TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_alerts_created ON $TABLE_ALERTS (created_at DESC)")
        createRelayListTable(db)
        createFollowersTable(db)
        createNearbyPostsTable(db)
        createDeletedPostsTable(db)
        createForYouTables(db)
    }

    fun putRelayListIfNewer(event: NostrEvent): NostrEvent {
        synchronized(lock) {
            val db = writableDatabase
            val existing = getRelayListEventLocked(db, event.pubkey.lowercase())
            val winner = ProfileVerifier.newer(existing, event)
            if (existing == null || winner.id != existing.id) {
                val values = ContentValues().apply {
                    put("pubkey", winner.pubkey.lowercase())
                    put("event_json", winner.toJsonString())
                    put("created_at", winner.createdAt)
                }
                db.insertWithOnConflict(TABLE_RELAY_LISTS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
            return winner
        }
    }

    fun getRelayListEvent(pubkey: String): NostrEvent? = synchronized(lock) {
        getRelayListEventLocked(readableDatabase, pubkey.trim().lowercase())
    }

    private fun getRelayListEventLocked(db: SQLiteDatabase, pubkey: String): NostrEvent? {
        db.query(
            TABLE_RELAY_LISTS,
            arrayOf("event_json"),
            "pubkey = ?",
            arrayOf(pubkey),
            null,
            null,
            null
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return NostrEvent.fromJsonString(cursor.getString(0))
        }
    }

    fun getAllRelayLists(): Map<String, NostrEvent> {
        synchronized(lock) {
            val result = HashMap<String, NostrEvent>()
            readableDatabase.query(
                TABLE_RELAY_LISTS,
                arrayOf("pubkey", "event_json"),
                null,
                null,
                null,
                null,
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val ev = NostrEvent.fromJsonString(cursor.getString(1))
                    if (ev != null) result[cursor.getString(0).lowercase()] = ev
                }
            }
            return result
        }
    }

    fun putProfileIfNewer(event: NostrEvent): NostrEvent {
        synchronized(lock) {
            val db = writableDatabase
            val existing = getProfileEventLocked(db, event.pubkey)
            val winner = ProfileVerifier.newer(existing, event)
            if (existing == null || winner.id != existing.id) {
                val values = ContentValues().apply {
                    put("pubkey", winner.pubkey)
                    put("event_json", winner.toJsonString())
                    put("created_at", winner.createdAt)
                    put("updated_at_ms", System.currentTimeMillis())
                }
                db.insertWithOnConflict(TABLE_PROFILES, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
            return winner
        }
    }

    fun getProfileEvent(pubkey: String): NostrEvent? {
        synchronized(lock) {
            return getProfileEventLocked(readableDatabase, pubkey)
        }
    }

    private fun getProfileEventLocked(db: SQLiteDatabase, pubkey: String): NostrEvent? {
        db.query(
            TABLE_PROFILES,
            arrayOf("event_json"),
            "pubkey = ?",
            arrayOf(pubkey),
            null,
            null,
            null
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val json = cursor.getString(0)
            return NostrEvent.fromJsonString(json)
        }
    }

    fun getAllProfiles(): Map<String, NostrEvent> {
        synchronized(lock) {
            val db = readableDatabase
            val result = HashMap<String, NostrEvent>()
            db.query(
                TABLE_PROFILES,
                arrayOf("pubkey", "event_json"),
                null,
                null,
                null,
                null,
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val pubkey = cursor.getString(0)
                    val ev = NostrEvent.fromJsonString(cursor.getString(1))
                    if (ev != null) result[pubkey] = ev
                }
            }
            return result
        }
    }

    fun putPost(post: FeedPost, event: NostrEvent) {
        val normId = post.id.trim().lowercase()
        if (normId.isEmpty()) return
        synchronized(lock) {
            val db = writableDatabase
            if (isPostDeletedLocked(db, normId)) return
            upsertPostRowLocked(db, post, event)
            pruneNonNearbyPostsLocked(db)
        }
    }

    fun putNearbyPost(
        post: FeedPost,
        event: NostrEvent,
        heardAtMs: Long = System.currentTimeMillis(),
        isOwnOrFollowed: Boolean = false
    ) {
        val normId = post.id.trim().lowercase()
        if (normId.isEmpty()) return
        synchronized(lock) {
            val db = writableDatabase
            if (isPostDeletedLocked(db, normId)) return
            upsertPostRowLocked(db, post, event)
            val values = ContentValues().apply {
                put("event_id", normId)
                put("heard_at_ms", heardAtMs)
            }
            db.insertWithOnConflict(TABLE_NEARBY_POSTS, null, values, SQLiteDatabase.CONFLICT_IGNORE)
            val evicted = pruneNearbyPostsLocked(db, nowMs = heardAtMs)
            if (!isOwnOrFollowed && evicted.isNotEmpty()) {
                for (id in evicted) {
                    db.delete(TABLE_POSTS, "id = ?", arrayOf(id))
                }
            }
            pruneNonNearbyPostsLocked(db)
        }
    }

    private fun upsertPostRowLocked(db: SQLiteDatabase, post: FeedPost, event: NostrEvent) {
        val eventJson = if (event.sig.isNullOrBlank()) {
            val existingJson = getPostEventJsonLocked(post.id)
            val existingSigned = existingJson != null && !NostrEvent.fromJsonString(existingJson)?.sig.isNullOrBlank()
            if (existingSigned) existingJson!! else event.toJsonString()
        } else {
            event.toJsonString()
        }
        val values = ContentValues().apply {
            put("id", post.id)
            put("pubkey", post.pubkey)
            put("created_at", post.createdAt)
            put("text", post.text)
            put("event_json", eventJson)
            if (post.replyToId != null) put("reply_to_id", post.replyToId) else putNull("reply_to_id")
            if (post.rootId != null) put("root_id", post.rootId) else putNull("root_id")
            if (post.replyToPubkey != null) put("reply_to_pubkey", post.replyToPubkey) else putNull("reply_to_pubkey")
        }
        db.insertWithOnConflict(TABLE_POSTS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        PostMediaCache.remember(event)
        NostrEntityLinks.rememberTags(event)
    }

    private fun pruneNonNearbyPostsLocked(db: SQLiteDatabase) {
        val ownPub = FeedAccount.state.value.publicKeyHex
            ?.trim()
            ?.lowercase()
            ?.takeIf { it.isNotEmpty() }
        if (ownPub != null) {
            db.execSQL(
                """
                DELETE FROM $TABLE_POSTS
                WHERE id NOT IN (
                    SELECT id FROM $TABLE_POSTS
                    WHERE id NOT IN (SELECT event_id FROM $TABLE_NEARBY_POSTS)
                    ORDER BY created_at DESC
                    LIMIT ?
                )
                AND id NOT IN (
                    SELECT id FROM $TABLE_POSTS
                    WHERE LOWER(pubkey) = ?
                    ORDER BY created_at DESC
                    LIMIT ?
                )
                AND id NOT IN (
                    SELECT event_id FROM $TABLE_NEARBY_POSTS
                )
                """.trimIndent(),
                arrayOf(
                    MAX_CACHED_POSTS.toString(),
                    ownPub,
                    MAX_OWN_CACHED_POSTS.toString()
                )
            )
            return
        }
        db.execSQL(
            """
            DELETE FROM $TABLE_POSTS
            WHERE id NOT IN (
                SELECT id FROM $TABLE_POSTS
                WHERE id NOT IN (SELECT event_id FROM $TABLE_NEARBY_POSTS)
                ORDER BY created_at DESC
                LIMIT ?
            )
            AND id NOT IN (
                SELECT event_id FROM $TABLE_NEARBY_POSTS
            )
            """.trimIndent(),
            arrayOf(MAX_CACHED_POSTS.toString())
        )
    }

    private fun pruneNearbyPostsLocked(
        db: SQLiteDatabase,
        nowMs: Long,
        maxAgeMs: Long = BoardLimits.MAX_LIFETIME_MS
    ): List<String> {
        val cutoffMs = nowMs - maxAgeMs
        val cutoffSec = cutoffMs / 1000L
        db.delete(
            TABLE_NEARBY_POSTS,
            "heard_at_ms < ? OR event_id NOT IN (SELECT id FROM $TABLE_POSTS WHERE created_at >= ?)",
            arrayOf(cutoffMs.toString(), cutoffSec.toString())
        )
        val evicted = ArrayList<String>()

        val perAuthor = HashMap<String, Int>()
        var kept = 0
        db.rawQuery(
            """
            SELECT n.event_id, p.pubkey
            FROM $TABLE_NEARBY_POSTS n
            INNER JOIN $TABLE_POSTS p ON p.id = n.event_id
            WHERE p.reply_to_id IS NULL AND p.created_at >= ?
            ORDER BY p.created_at DESC, n.event_id ASC
            """.trimIndent(),
            arrayOf(cutoffSec.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                val author = cursor.getString(1).trim().lowercase()
                val authorCount = perAuthor[author] ?: 0
                if (kept < MAX_NEARBY_POSTS && authorCount < MAX_NEARBY_PER_AUTHOR) {
                    perAuthor[author] = authorCount + 1
                    kept += 1
                } else {
                    evicted.add(id)
                }
            }
        }

        val replyPerAuthor = HashMap<String, Int>()
        var keptReplies = 0
        db.rawQuery(
            """
            SELECT n.event_id, p.pubkey
            FROM $TABLE_NEARBY_POSTS n
            INNER JOIN $TABLE_POSTS p ON p.id = n.event_id
            WHERE p.reply_to_id IS NOT NULL AND p.created_at >= ?
            ORDER BY p.created_at DESC, n.event_id ASC
            """.trimIndent(),
            arrayOf(cutoffSec.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                val author = cursor.getString(1).trim().lowercase()
                val authorCount = replyPerAuthor[author] ?: 0
                if (keptReplies < MAX_NEARBY_REPLIES && authorCount < MAX_NEARBY_REPLIES_PER_AUTHOR) {
                    replyPerAuthor[author] = authorCount + 1
                    keptReplies += 1
                } else {
                    evicted.add(id)
                }
            }
        }

        for (id in evicted) {
            db.delete(TABLE_NEARBY_POSTS, "event_id = ?", arrayOf(id))
        }
        return evicted
    }

    fun getPostEventJson(id: String): String? = synchronized(lock) { getPostEventJsonLocked(id) }

    fun getPostEvent(id: String): NostrEvent? = getPostEventJson(id)?.let(NostrEvent::fromJsonString)

    private fun getPostEventJsonLocked(id: String): String? {
        readableDatabase.query(
            TABLE_POSTS,
            arrayOf("event_json"),
            "id = ?",
            arrayOf(id),
            null,
            null,
            null
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    fun getCachedPosts(limit: Int = 100): List<FeedPost> {
        synchronized(lock) {
            val db = readableDatabase
            val posts = ArrayList<FeedPost>()
            db.query(
                TABLE_POSTS,
                POST_COLUMNS,
                "reply_to_id IS NULL",
                null,
                null,
                null,
                "created_at DESC",
                limit.toString()
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    posts.add(readPost(cursor))
                }
            }
            return posts
        }
    }

    fun getCachedPostsForAuthors(authors: Collection<String>, limit: Int = 100): List<FeedPost> {
        val keys = authors.map { it.trim().lowercase() }.filter { it.length == 64 }.distinct()
        if (keys.isEmpty() || limit <= 0) return emptyList()
        synchronized(lock) {
            val db = readableDatabase
            val out = ArrayList<FeedPost>()
            val cols = POST_COLUMNS.joinToString(", ")
            for (chunk in keys.chunked(REPOST_ACTOR_CHUNK)) {
                val marks = chunk.joinToString(",") { "?" }
                db.rawQuery(
                    """
                    SELECT $cols
                    FROM $TABLE_POSTS
                    WHERE reply_to_id IS NULL AND LOWER(pubkey) IN ($marks)
                    ORDER BY created_at DESC, id ASC
                    LIMIT ?
                    """.trimIndent(),
                    chunk.toTypedArray() + arrayOf(limit.toString())
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        out.add(readPost(cursor))
                    }
                }
            }
            return out
                .sortedWith(compareByDescending<FeedPost> { it.createdAt }.thenBy { it.id })
                .distinctBy { it.id }
                .take(limit)
        }
    }

    fun getPost(id: String): FeedPost? {
        synchronized(lock) {
            val db = readableDatabase
            db.query(
                TABLE_POSTS,
                POST_COLUMNS,
                "id = ?",
                arrayOf(id),
                null,
                null,
                null
            ).use { cursor ->
                return if (cursor.moveToFirst()) readPost(cursor) else null
            }
        }
    }

    fun markPostHeardNearby(eventId: String, heardAtMs: Long = System.currentTimeMillis()) {
        val normId = eventId.trim().lowercase()
        if (normId.isEmpty()) return
        synchronized(lock) {
            val db = writableDatabase
            if (isPostDeletedLocked(db, normId)) return
            val values = ContentValues().apply {
                put("event_id", normId)
                put("heard_at_ms", heardAtMs)
            }
            db.insertWithOnConflict(TABLE_NEARBY_POSTS, null, values, SQLiteDatabase.CONFLICT_IGNORE)
            pruneNearbyPostsLocked(db, nowMs = heardAtMs)
        }
    }

    fun getNearbyPosts(
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = BoardLimits.MAX_LIFETIME_MS,
        limit: Int = MAX_NEARBY_POSTS
    ): List<FeedPost> {
        val cutoffSec = (nowMs - maxAgeMs) / 1000L
        synchronized(lock) {
            val db = writableDatabase
            pruneNearbyPostsLocked(db, nowMs = nowMs, maxAgeMs = maxAgeMs)
            val posts = ArrayList<FeedPost>()
            db.rawQuery(
                """
                SELECT p.id, p.pubkey, p.created_at, p.text, p.reply_to_id, p.root_id, p.reply_to_pubkey
                FROM $TABLE_POSTS p
                INNER JOIN $TABLE_NEARBY_POSTS n ON p.id = n.event_id
                WHERE p.reply_to_id IS NULL AND p.created_at >= ?
                ORDER BY p.created_at DESC, p.id ASC
                LIMIT ?
                """.trimIndent(),
                arrayOf(cutoffSec.toString(), limit.coerceAtLeast(1).toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    posts.add(readPost(cursor))
                }
            }
            return posts
        }
    }

    fun getNearbyReplies(
        parentId: String,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = BoardLimits.MAX_LIFETIME_MS,
        limit: Int = MAX_NEARBY_REPLIES
    ): List<FeedPost> {
        val normParent = parentId.trim().lowercase()
        if (normParent.isEmpty()) return emptyList()
        val cutoffSec = (nowMs - maxAgeMs) / 1000L
        synchronized(lock) {
            val db = writableDatabase
            pruneNearbyPostsLocked(db, nowMs = nowMs, maxAgeMs = maxAgeMs)
            val replies = ArrayList<FeedPost>()
            db.rawQuery(
                """
                SELECT p.id, p.pubkey, p.created_at, p.text, p.reply_to_id, p.root_id, p.reply_to_pubkey
                FROM $TABLE_POSTS p
                INNER JOIN $TABLE_NEARBY_POSTS n ON p.id = n.event_id
                WHERE p.reply_to_id IS NOT NULL
                  AND (p.root_id = ? OR p.reply_to_id = ?)
                  AND p.created_at >= ?
                ORDER BY p.created_at ASC, p.id ASC
                LIMIT ?
                """.trimIndent(),
                arrayOf(normParent, normParent, cutoffSec.toString(), limit.coerceAtLeast(1).toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    replies.add(readPost(cursor))
                }
            }
            return replies
        }
    }

    fun getAllNearbyReplies(
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = BoardLimits.MAX_LIFETIME_MS,
        limit: Int = MAX_NEARBY_REPLIES
    ): List<FeedPost> {
        val cutoffSec = (nowMs - maxAgeMs) / 1000L
        synchronized(lock) {
            val db = writableDatabase
            pruneNearbyPostsLocked(db, nowMs = nowMs, maxAgeMs = maxAgeMs)
            val replies = ArrayList<FeedPost>()
            db.rawQuery(
                """
                SELECT p.id, p.pubkey, p.created_at, p.text, p.reply_to_id, p.root_id, p.reply_to_pubkey
                FROM $TABLE_POSTS p
                INNER JOIN $TABLE_NEARBY_POSTS n ON p.id = n.event_id
                WHERE p.reply_to_id IS NOT NULL AND p.created_at >= ?
                ORDER BY p.created_at ASC, p.id ASC
                LIMIT ?
                """.trimIndent(),
                arrayOf(cutoffSec.toString(), limit.coerceAtLeast(1).toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    replies.add(readPost(cursor))
                }
            }
            return replies
        }
    }

    fun getRepliesForThread(rootPostId: String): List<FeedPost> {
        synchronized(lock) {
            val db = readableDatabase
            val posts = ArrayList<FeedPost>()
            db.query(
                TABLE_POSTS,
                POST_COLUMNS,
                "root_id = ? OR reply_to_id = ?",
                arrayOf(rootPostId, rootPostId),
                null,
                null,
                "created_at ASC, id ASC"
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    posts.add(readPost(cursor))
                }
            }
            return posts
        }
    }

    fun getPostsByAuthor(pubkey: String, limit: Int = 30): List<FeedPost> {
        synchronized(lock) {
            val db = readableDatabase
            val posts = ArrayList<FeedPost>()
            db.query(
                TABLE_POSTS,
                POST_COLUMNS,
                "pubkey = ?",
                arrayOf(pubkey),
                null,
                null,
                "created_at DESC",
                limit.toString()
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    posts.add(readPost(cursor))
                }
            }
            return posts
        }
    }

    fun getRepostsBy(actors: Collection<String>, limit: Int = 30): List<FeedPost> {
        val keys = actors.map { it.trim().lowercase() }.filter { it.length == 64 }.distinct()
        if (keys.isEmpty() || limit <= 0) return emptyList()
        synchronized(lock) {
            val db = readableDatabase
            val out = ArrayList<FeedPost>()
            val cols = POST_COLUMNS.joinToString(", ") { "p.$it" }
            for (chunk in keys.chunked(REPOST_ACTOR_CHUNK)) {
                val marks = chunk.joinToString(",") { "?" }
                db.rawQuery(
                    """
                    SELECT $cols, i.actor_pubkey, i.created_at
                    FROM $TABLE_INTERACTIONS i JOIN $TABLE_POSTS p ON p.id = i.target_post_id
                    WHERE i.kind = ? AND p.reply_to_id IS NULL AND LOWER(i.actor_pubkey) IN ($marks)
                    ORDER BY i.created_at DESC
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(NostrKind.REPOST.toString()) + chunk.toTypedArray() + arrayOf(limit.toString())
                ).use { cursor ->
                    val n = POST_COLUMNS.size
                    while (cursor.moveToNext()) {
                        out.add(
                            readPost(cursor).copy(
                                repostedByPubkey = cursor.getString(n).lowercase(),
                                repostedAt = cursor.getInt(n + 1)
                            )
                        )
                    }
                }
            }
            return out.sortedByDescending { it.repostedAt ?: 0 }
                .distinctBy { it.id to it.repostedByPubkey }
                .take(limit)
        }
    }

    fun searchPosts(query: String, limit: Int = 30): List<FeedPost> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val escaped = trimmed
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
        synchronized(lock) {
            val db = readableDatabase
            val posts = ArrayList<FeedPost>()
            db.query(
                TABLE_POSTS,
                POST_COLUMNS,
                "LOWER(text) LIKE ? ESCAPE '\\'",
                arrayOf("%${escaped.lowercase()}%"),
                null,
                null,
                "created_at DESC",
                limit.toString()
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    posts.add(readPost(cursor))
                }
            }
            return posts
        }
    }

    private fun readPost(cursor: Cursor): FeedPost = FeedPost(
        id = cursor.getString(0),
        pubkey = cursor.getString(1),
        createdAt = cursor.getInt(2),
        text = cursor.getString(3),
        replyToId = if (cursor.isNull(4)) null else cursor.getString(4),
        rootId = if (cursor.isNull(5)) null else cursor.getString(5),
        replyToPubkey = if (cursor.isNull(6)) null else cursor.getString(6)
    )

    private fun isPostDeletedLocked(db: SQLiteDatabase, normId: String): Boolean {
        db.query(
            TABLE_DELETED_POSTS,
            arrayOf("post_id"),
            "post_id = ?",
            arrayOf(normId),
            null,
            null,
            null
        ).use { return it.moveToFirst() }
    }

    fun isPostDeleted(postId: String): Boolean {
        val normId = postId.trim().lowercase()
        if (normId.isEmpty()) return false
        synchronized(lock) {
            return isPostDeletedLocked(readableDatabase, normId)
        }
    }

    fun getDeletedPostIds(): Set<String> {
        synchronized(lock) {
            val ids = HashSet<String>()
            readableDatabase.query(
                TABLE_DELETED_POSTS,
                arrayOf("post_id"),
                null,
                null,
                null,
                null,
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    ids.add(cursor.getString(0).lowercase())
                }
            }
            return ids
        }
    }

    fun recordDeletedPost(postId: String, deletedAtMs: Long = System.currentTimeMillis()) {
        val normId = postId.trim().lowercase()
        if (normId.isEmpty()) return
        synchronized(lock) {
            val values = ContentValues().apply {
                put("post_id", normId)
                put("deleted_at", deletedAtMs)
            }
            writableDatabase.insertWithOnConflict(TABLE_DELETED_POSTS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun deletePostIfAuthor(postId: String, authorPubkey: String): Boolean {
        val normId = postId.trim().lowercase()
        val normAuthor = authorPubkey.trim().lowercase()
        if (normId.isEmpty() || normAuthor.isEmpty()) return false
        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                val storedPubkey = db.query(
                    TABLE_POSTS,
                    arrayOf("pubkey"),
                    "LOWER(id) = ?",
                    arrayOf(normId),
                    null,
                    null,
                    null
                ).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.lowercase() else null
                }
                if (storedPubkey == null || storedPubkey != normAuthor) {
                    return false
                }
                db.delete(TABLE_POSTS, "LOWER(id) = ?", arrayOf(normId))
                db.delete(TABLE_INTERACTIONS, "LOWER(target_post_id) = ?", arrayOf(normId))
                db.delete(TABLE_NEARBY_POSTS, "LOWER(event_id) = ?", arrayOf(normId))
                db.delete(TABLE_PENDING, "LOWER(event_id) = ? AND LOWER(pubkey) = ?", arrayOf(normId, normAuthor))
                val values = ContentValues().apply {
                    put("post_id", normId)
                    put("deleted_at", System.currentTimeMillis())
                }
                db.insertWithOnConflict(TABLE_DELETED_POSTS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                db.setTransactionSuccessful()
                return true
            } finally {
                db.endTransaction()
            }
        }
    }

    fun getFollows(): Set<String> {
        synchronized(lock) {
            val db = readableDatabase
            val set = LinkedHashSet<String>()
            db.query(
                TABLE_FOLLOWS,
                arrayOf("pubkey"),
                null,
                null,
                null,
                null,
                "added_at_ms ASC"
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    set.add(cursor.getString(0))
                }
            }
            return set
        }
    }

    fun isFollowing(pubkey: String): Boolean {
        val norm = pubkey.trim().lowercase()
        synchronized(lock) {
            readableDatabase.query(
                TABLE_FOLLOWS,
                arrayOf("pubkey"),
                "pubkey = ?",
                arrayOf(norm),
                null,
                null,
                null
            ).use { return it.moveToFirst() }
        }
    }

    fun recordContactListFollowCheck(
        authorPubkeyHex: String,
        followedPubkeys: Collection<String>,
        ownPubkeyHex: String,
        observedAtMs: Long = System.currentTimeMillis()
    ) {
        val author = authorPubkeyHex.trim().lowercase()
        val own = ownPubkeyHex.trim().lowercase()
        if (author.isEmpty() || own.isEmpty() || author == own) return
        val followsUs = followedPubkeys.any { it.trim().equals(own, ignoreCase = true) }
        synchronized(lock) {
            if (followsUs) {
                val cv = ContentValues().apply {
                    put("pubkey", author)
                    put("observed_at_ms", observedAtMs)
                }
                writableDatabase.insertWithOnConflict(TABLE_FOLLOWERS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            } else {
                writableDatabase.delete(TABLE_FOLLOWERS, "pubkey = ?", arrayOf(author))
            }
        }
    }

    fun isFollower(pubkey: String): Boolean {
        val norm = pubkey.trim().lowercase()
        if (norm.isEmpty()) return false
        synchronized(lock) {
            readableDatabase.query(
                TABLE_FOLLOWERS,
                arrayOf("pubkey"),
                "pubkey = ?",
                arrayOf(norm),
                null,
                null,
                null
            ).use { return it.moveToFirst() }
        }
    }

    fun isMutualFollow(pubkey: String): Boolean = isFollowing(pubkey) && isFollower(pubkey)

    fun addFollow(pubkey: String) {
        val norm = pubkey.trim().lowercase()
        if (norm.isEmpty()) return
        synchronized(lock) {
            val values = ContentValues().apply {
                put("pubkey", norm)
                put("added_at_ms", System.currentTimeMillis())
            }
            writableDatabase.insertWithOnConflict(TABLE_FOLLOWS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun removeFollow(pubkey: String) {
        val norm = pubkey.trim().lowercase()
        synchronized(lock) {
            writableDatabase.delete(TABLE_FOLLOWS, "pubkey = ?", arrayOf(norm))
        }
    }

    fun setFollows(pubkeys: Collection<String>) {
        val clean = pubkeys.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.delete(TABLE_FOLLOWS, null, null)
                val now = System.currentTimeMillis()
                clean.forEachIndexed { idx, pk ->
                    val values = ContentValues().apply {
                        put("pubkey", pk)
                        put("added_at_ms", now + idx)
                    }
                    db.insert(TABLE_FOLLOWS, null, values)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun recordInteraction(
        eventId: String,
        targetPostId: String,
        actorPubkey: String,
        kind: Int,
        content: String,
        createdAt: Int
    ) {
        synchronized(lock) {
            val values = ContentValues().apply {
                put("event_id", eventId)
                put("target_post_id", targetPostId)
                put("actor_pubkey", actorPubkey.lowercase())
                put("kind", kind)
                put("content", content)
                put("created_at", createdAt)
            }
            writableDatabase.insertWithOnConflict(TABLE_INTERACTIONS, null, values, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    fun removeInteraction(targetPostId: String, actorPubkey: String, kind: Int): List<String> {
        val normActor = actorPubkey.trim().lowercase()
        synchronized(lock) {
            val removed = ArrayList<String>()
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.query(
                    TABLE_INTERACTIONS,
                    arrayOf("event_id"),
                    "target_post_id = ? AND actor_pubkey = ? AND kind = ?",
                    arrayOf(targetPostId, normActor, kind.toString()),
                    null,
                    null,
                    null
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        removed.add(cursor.getString(0))
                    }
                }
                if (removed.isNotEmpty()) {
                    db.delete(
                        TABLE_INTERACTIONS,
                        "target_post_id = ? AND actor_pubkey = ? AND kind = ?",
                        arrayOf(targetPostId, normActor, kind.toString())
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            return removed
        }
    }

    fun getInteractionEventIds(targetPostIds: Collection<String>): List<String> {
        val unique = targetPostIds.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        if (unique.isEmpty()) return emptyList()
        val ids = ArrayList<String>()
        synchronized(lock) {
            val db = readableDatabase
            unique.chunked(200).forEach { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                val args = chunk.toTypedArray() + arrayOf(
                    NostrKind.REACTION.toString(),
                    NostrKind.REPOST.toString()
                )
                db.query(
                    TABLE_INTERACTIONS,
                    arrayOf("event_id"),
                    "target_post_id IN ($placeholders) AND kind IN (?, ?)",
                    args,
                    null,
                    null,
                    null
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        ids.add(cursor.getString(0))
                    }
                }
            }
        }
        return ids.distinct()
    }

    data class RemovedInteraction(val targetPostId: String, val kind: Int)

    fun removeInteractionByEventIdIfAuthor(interactionEventId: String, deleterPubkey: String): String? =
        removeInteractionByEventIdIfAuthorDetailed(interactionEventId, deleterPubkey)?.targetPostId

    fun removeInteractionByEventIdIfAuthorDetailed(
        interactionEventId: String,
        deleterPubkey: String
    ): RemovedInteraction? {
        val normEventId = interactionEventId.trim().lowercase()
        val normDeleter = deleterPubkey.trim().lowercase()
        if (normEventId.isEmpty() || normDeleter.isEmpty()) return null
        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                val removed = db.query(
                    TABLE_INTERACTIONS,
                    arrayOf("target_post_id", "kind"),
                    "event_id = ? AND actor_pubkey = ? AND kind IN (?, ?)",
                    arrayOf(normEventId, normDeleter, NostrKind.REACTION.toString(), NostrKind.REPOST.toString()),
                    null,
                    null,
                    null
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        RemovedInteraction(cursor.getString(0), cursor.getInt(1))
                    } else null
                }
                if (removed != null) {
                    db.delete(
                        TABLE_INTERACTIONS,
                        "event_id = ? AND actor_pubkey = ? AND kind IN (?, ?)",
                        arrayOf(normEventId, normDeleter, NostrKind.REACTION.toString(), NostrKind.REPOST.toString())
                    )
                }
                db.setTransactionSuccessful()
                return removed
            } finally {
                db.endTransaction()
            }
        }
    }

    fun removeTipInteractionByEventId(eventId: String): String? {
        val normEventId = eventId.trim().lowercase()
        if (normEventId.isEmpty()) return null
        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                val targetPostId = db.query(
                    TABLE_INTERACTIONS,
                    arrayOf("target_post_id"),
                    "event_id = ? AND kind = ?",
                    arrayOf(normEventId, NostrKind.KASPA_TIP_RECEIPT.toString()),
                    null,
                    null,
                    null
                ).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
                if (targetPostId != null) {
                    db.delete(
                        TABLE_INTERACTIONS,
                        "event_id = ? AND kind = ?",
                        arrayOf(normEventId, NostrKind.KASPA_TIP_RECEIPT.toString())
                    )
                }
                db.setTransactionSuccessful()
                return targetPostId
            } finally {
                db.endTransaction()
            }
        }
    }

    fun getPostStats(postIds: Collection<String>, viewerPubkey: String?): Map<String, PostStats> {
        val uniqueIds = postIds.distinct()
        if (uniqueIds.isEmpty()) return emptyMap()
        val viewer = viewerPubkey?.trim()?.lowercase()

        val likersByPost = HashMap<String, MutableSet<String>>()
        val repostersByPost = HashMap<String, MutableSet<String>>()
        val tipsByPost = HashMap<String, MutableSet<String>>()
        val tippersByPost = HashMap<String, MutableSet<String>>()
        val tipTotals = HashMap<String, Long>()
        val baseTipsByPost = HashMap<String, MutableSet<String>>()
        val repliesByPost = HashMap<String, MutableSet<String>>()
        val targetSet = uniqueIds.toSet()

        synchronized(lock) {
            val db = readableDatabase
            uniqueIds.chunked(200).forEach { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                val args = chunk.toTypedArray()

                db.query(
                    TABLE_INTERACTIONS,
                    arrayOf("event_id", "target_post_id", "actor_pubkey", "kind", "content"),
                    "target_post_id IN ($placeholders)",
                    args,
                    null,
                    null,
                    null
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val eventId = cursor.getString(0)
                        val targetId = cursor.getString(1)
                        val actor = cursor.getString(2).lowercase()
                        when (cursor.getInt(3)) {
                            NostrKind.REACTION -> likersByPost.getOrPut(targetId) { HashSet() }.add(actor)
                            NostrKind.REPOST -> repostersByPost.getOrPut(targetId) { HashSet() }.add(actor)
                            NostrKind.KASPA_TIP_RECEIPT -> {
                                tippersByPost.getOrPut(targetId) { HashSet() }.add(actor)
                                if (tipsByPost.getOrPut(targetId) { HashSet() }.add(eventId)) {
                                    val sompi = cursor.getString(4).toLongOrNull() ?: 0L
                                    if (sompi > 0) {
                                        val prev = tipTotals[targetId] ?: 0L
                                        tipTotals[targetId] = if (prev > Long.MAX_VALUE - sompi) Long.MAX_VALUE else prev + sompi
                                    }
                                }
                            }
                            NostrKind.BASE_TIP_RECEIPT -> {
                                tippersByPost.getOrPut(targetId) { HashSet() }.add(actor)
                                tipsByPost.getOrPut(targetId) { HashSet() }.add(eventId)
                                baseTipsByPost.getOrPut(targetId) { HashSet() }.add(eventId)
                            }
                        }
                    }
                }

                db.query(
                    TABLE_POSTS,
                    arrayOf("id", "root_id", "reply_to_id"),
                    "root_id IN ($placeholders) OR reply_to_id IN ($placeholders)",
                    args + args,
                    null,
                    null,
                    null
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getString(0)
                        val rootId = if (cursor.isNull(1)) null else cursor.getString(1)
                        val replyToId = if (cursor.isNull(2)) null else cursor.getString(2)
                        if (replyToId != null && replyToId in targetSet) {
                            repliesByPost.getOrPut(replyToId) { HashSet() }.add(id)
                        }
                        if (rootId != null && rootId in targetSet) {
                            repliesByPost.getOrPut(rootId) { HashSet() }.add(id)
                        }
                    }
                }
            }
        }

        return uniqueIds.associateWith { id ->
            val likers = likersByPost[id].orEmpty()
            val reposters = repostersByPost[id].orEmpty()
            val tips = tipsByPost[id].orEmpty()
            val tippers = tippersByPost[id].orEmpty()
            val replies = repliesByPost[id].orEmpty()
            PostStats(
                replyCount = replies.size,
                repostCount = reposters.size,
                likeCount = likers.size,
                tipCount = tips.size,
                tipTotalSompi = tipTotals[id] ?: 0L,
                baseTipCount = baseTipsByPost[id].orEmpty().size,
                likedByMe = viewer != null && viewer in likers,
                repostedByMe = viewer != null && viewer in reposters,
                tippedByMe = viewer != null && viewer in tippers
            )
        }
    }

    fun getEngagement(postIds: Collection<String>): Map<String, List<Engagement>> {
        val ids = postIds.distinct()
        if (ids.isEmpty()) return emptyMap()
        val out = HashMap<String, MutableList<Engagement>>()
        synchronized(lock) {
            val db = readableDatabase
            ids.chunked(200).forEach { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                db.query(
                    TABLE_INTERACTIONS,
                    arrayOf("target_post_id", "actor_pubkey", "kind", "content"),
                    "target_post_id IN ($placeholders)",
                    chunk.toTypedArray(),
                    null, null, null
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val kind = when (cursor.getInt(2)) {
                            NostrKind.REACTION -> if (cursor.getString(3) == "-") null else EngagementKind.LIKE
                            NostrKind.REPOST -> EngagementKind.REPOST
                            NostrKind.KASPA_TIP_RECEIPT -> EngagementKind.TIP
                            NostrKind.BASE_TIP_RECEIPT -> EngagementKind.TIP
                            else -> null
                        } ?: continue
                        out.getOrPut(cursor.getString(0)) { ArrayList() }
                            .add(Engagement(cursor.getString(1).lowercase(), kind))
                    }
                }
            }
        }
        return out
    }

    fun putAlert(alert: FeedAlert) {
        synchronized(lock) {
            val db = writableDatabase
            val values = ContentValues().apply {
                put("event_id", alert.id)
                put("actor_pubkey", alert.actorPubkey.lowercase())
                put("kind", alert.kind)
                if (alert.targetPostId != null) put("target_post_id", alert.targetPostId) else putNull("target_post_id")
                put("text", alert.text)
                put("created_at", alert.createdAt)
            }
            db.insertWithOnConflict(TABLE_ALERTS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.execSQL(
                """
                DELETE FROM $TABLE_ALERTS
                WHERE event_id NOT IN (
                    SELECT event_id FROM $TABLE_ALERTS ORDER BY created_at DESC LIMIT ?
                )
                """.trimIndent(),
                arrayOf(MAX_ALERTS.toString())
            )
        }
    }

    fun removeAlertByEventId(eventId: String): Boolean {
        val norm = eventId.trim().lowercase()
        if (norm.isEmpty()) return false
        synchronized(lock) {
            return writableDatabase.delete(TABLE_ALERTS, "LOWER(event_id) = ?", arrayOf(norm)) > 0
        }
    }

    fun hasAlert(eventId: String): Boolean {
        val norm = eventId.trim().lowercase()
        if (norm.isEmpty()) return false
        synchronized(lock) {
            readableDatabase.query(
                TABLE_ALERTS,
                arrayOf("1"),
                "LOWER(event_id) = ?",
                arrayOf(norm),
                null,
                null,
                null,
                "1"
            ).use { cursor ->
                return cursor.moveToFirst()
            }
        }
    }

    fun getAlerts(limit: Int = 50): List<FeedAlert> {
        synchronized(lock) {
            val out = ArrayList<FeedAlert>()
            readableDatabase.query(
                TABLE_ALERTS,
                arrayOf("event_id", "actor_pubkey", "kind", "target_post_id", "text", "created_at"),
                null,
                null,
                null,
                null,
                "created_at DESC",
                limit.toString()
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    out.add(
                        FeedAlert(
                            id = cursor.getString(0),
                            actorPubkey = cursor.getString(1),
                            kind = cursor.getInt(2),
                            targetPostId = if (cursor.isNull(3)) null else cursor.getString(3),
                            text = cursor.getString(4),
                            createdAt = cursor.getInt(5)
                        )
                    )
                }
            }
            return out
        }
    }

    fun enqueuePublish(event: NostrEvent, baseCreatedAt: Int = 0, queuedAtMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                enqueuePublishLocked(db, event, baseCreatedAt, queuedAtMs)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun enqueuePublishBatch(events: List<NostrEvent>, queuedAtMs: Long = System.currentTimeMillis()) {
        if (events.isEmpty()) return
        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                for (event in events) {
                    enqueuePublishLocked(db, event, baseCreatedAt = 0, queuedAtMs = queuedAtMs)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun enqueuePublishLocked(
        db: SQLiteDatabase,
        event: NostrEvent,
        baseCreatedAt: Int,
        queuedAtMs: Long
    ) {
        if (event.kind == NostrKind.METADATA ||
            event.kind == NostrKind.CONTACTS ||
            event.kind == NostrKind.RELAY_LIST ||
            event.kind == NostrKind.DM_RELAY_LIST
        ) {
            db.delete(
                TABLE_PENDING,
                "pubkey = ? AND kind = ? AND (created_at < ? OR (created_at = ? AND event_id != ?))",
                arrayOf(
                    event.pubkey,
                    event.kind.toString(),
                    event.createdAt.toString(),
                    event.createdAt.toString(),
                    event.id
                )
            )
        }
        val values = ContentValues().apply {
            put("event_id", event.id)
            put("pubkey", event.pubkey)
            put("kind", event.kind)
            put("created_at", event.createdAt)
            put("event_json", event.toJsonString())
            put("accepted_relays", "[]")
            putNull("last_error")
            put("queued_at_ms", queuedAtMs)
            put("base_created_at", baseCreatedAt)
            put("held_conflict", 0)
            putNull("server_event_json")
            put("rejected_relays", "[]")
            putNull("via_gateway")
        }
        db.insertWithOnConflict(TABLE_PENDING, null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun markSentViaGateway(eventId: String, gatewayPeerId: String): Boolean {
        synchronized(lock) {
            val values = ContentValues().apply {
                put("via_gateway", gatewayPeerId)
            }
            return writableDatabase.update(TABLE_PENDING, values, "event_id = ?", arrayOf(eventId)) > 0
        }
    }

    fun markProfileConflict(eventId: String, serverEvent: NostrEvent) {
        synchronized(lock) {
            val values = ContentValues().apply {
                put("held_conflict", 1)
                put("server_event_json", serverEvent.toJsonString())
            }
            writableDatabase.update(TABLE_PENDING, values, "event_id = ?", arrayOf(eventId))
        }
    }

    fun clearPendingPublish(eventId: String) {
        synchronized(lock) {
            writableDatabase.delete(TABLE_PENDING, "event_id = ?", arrayOf(eventId))
        }
    }

    fun recordRelayOk(eventId: String, relayUrl: String, accepted: Boolean, message: String?): Int {
        synchronized(lock) {
            val db = writableDatabase
            var existingAcceptedRaw: String? = null
            var existingRejectedRaw: String? = null
            var eventKind: Int = -1
            db.query(
                TABLE_PENDING,
                arrayOf("accepted_relays", "rejected_relays", "kind"),
                "event_id = ?",
                arrayOf(eventId),
                null,
                null,
                null
            ).use { cursor ->
                if (!cursor.moveToFirst()) return 0
                existingAcceptedRaw = cursor.getString(0)
                existingRejectedRaw = cursor.getString(1)
                eventKind = cursor.getInt(2)
            }

            val relays = decodeRelaySet(existingAcceptedRaw).toMutableSet()
            val rejected = decodeRelaySet(existingRejectedRaw).toMutableSet()
            val normalizedUrl = Nip65RelayList.normalizeRelayUrl(relayUrl) ?: relayUrl.trim().lowercase().trimEnd('/')
            val normalizedFloor = Nip65RelayList.normalizeRelayUrl(app.kyrn.nostr.RelayListConfig.FLOOR_RELAY)
                ?: app.kyrn.nostr.RelayListConfig.FLOOR_RELAY.lowercase().trimEnd('/')
            if (accepted) {
                relays.add(normalizedUrl)
                rejected.remove(normalizedUrl)
                val quorumCount = if (eventKind == NostrKind.RELAY_LIST || eventKind == NostrKind.DM_RELAY_LIST) {
                    relays.map { Nip65RelayList.normalizeRelayUrl(it) ?: it.trim().lowercase().trimEnd('/') }
                        .distinct()
                        .count { !it.equals(normalizedFloor, ignoreCase = true) }
                } else {
                    relays.size
                }
                if (quorumCount >= MIN_ACCEPTED_RELAYS) {
                    db.delete(TABLE_PENDING, "event_id = ?", arrayOf(eventId))
                } else {
                    val values = ContentValues().apply {
                        put("accepted_relays", gson.toJson(relays.toList()))
                        put("rejected_relays", gson.toJson(rejected.toList()))
                        putNull("last_error")
                    }
                    db.update(TABLE_PENDING, values, "event_id = ?", arrayOf(eventId))
                }
            } else {
                if (isPermanentRelayRejection(message)) {
                    rejected.add(normalizedUrl)
                }
                val values = ContentValues().apply {
                    put("rejected_relays", gson.toJson(rejected.toList()))
                    put("last_error", "$relayUrl: ${message ?: "rejected"}")
                }
                db.update(TABLE_PENDING, values, "event_id = ?", arrayOf(eventId))
            }
            return relays.size
        }
    }

    fun pruneExpiredOutbox(
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = OUTBOX_MAX_AGE_MS
    ): Int {
        val cutoffMs = nowMs - maxAgeMs
        synchronized(lock) {
            val db = writableDatabase
            data class Row(val eventId: String, val pubkey: String, val kind: Int, val createdAt: Int, val queuedAtMs: Long)
            val rows = ArrayList<Row>()
            db.query(
                TABLE_PENDING,
                arrayOf("event_id", "pubkey", "kind", "created_at", "queued_at_ms"),
                null,
                null,
                null,
                null,
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    rows.add(
                        Row(
                            eventId = cursor.getString(0),
                            pubkey = cursor.getString(1),
                            kind = cursor.getInt(2),
                            createdAt = cursor.getInt(3),
                            queuedAtMs = cursor.getLong(4)
                        )
                    )
                }
            }
            if (rows.isEmpty()) return 0

            val protected = HashSet<String>()
            for (kind in listOf(NostrKind.METADATA, NostrKind.CONTACTS)) {
                rows.filter { it.kind == kind }
                    .groupBy { it.pubkey.lowercase() }
                    .values
                    .forEach { group ->
                        val newest = group.maxWithOrNull(compareBy<Row> { it.createdAt }.thenBy { it.queuedAtMs })
                        if (newest != null) protected.add(newest.eventId)
                    }
            }

            val toDelete = rows.filter { it.queuedAtMs < cutoffMs && it.eventId !in protected }
            if (toDelete.isEmpty()) return 0
            db.beginTransaction()
            try {
                toDelete.forEach { row ->
                    db.delete(TABLE_PENDING, "event_id = ?", arrayOf(row.eventId))
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            return toDelete.size
        }
    }

    fun getPendingPublishes(pubkey: String? = null): List<PendingPublish> {
        synchronized(lock) {
            val db = readableDatabase
            val selection = if (pubkey != null) "pubkey = ?" else null
            val args = if (pubkey != null) arrayOf(pubkey) else null
            val out = ArrayList<PendingPublish>()
            db.query(
                TABLE_PENDING,
                arrayOf(
                    "event_json",
                    "accepted_relays",
                    "last_error",
                    "queued_at_ms",
                    "base_created_at",
                    "held_conflict",
                    "server_event_json",
                    "rejected_relays",
                    "via_gateway"
                ),
                selection,
                args,
                null,
                null,
                "queued_at_ms ASC"
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val ev = NostrEvent.fromJsonString(cursor.getString(0)) ?: continue
                    val relays = decodeRelaySet(cursor.getString(1))
                    val err = if (cursor.isNull(2)) null else cursor.getString(2)
                    val queuedAt = cursor.getLong(3)
                    val baseAt = cursor.getInt(4)
                    val conflict = cursor.getInt(5) != 0
                    val serverEv = if (cursor.isNull(6)) null else NostrEvent.fromJsonString(cursor.getString(6))
                    val rejected = decodeRelaySet(cursor.getString(7))
                    val viaGateway = if (cursor.isNull(8)) null else cursor.getString(8)
                    out.add(PendingPublish(ev, relays, err, queuedAt, baseAt, conflict, serverEv, rejected, viaGateway))
                }
            }
            return out
        }
    }

    fun wipeAll() {
        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.delete(TABLE_PROFILES, null, null)
                db.delete(TABLE_POSTS, null, null)
                db.delete(TABLE_PENDING, null, null)
                db.delete(TABLE_FOLLOWS, null, null)
                db.delete(TABLE_FOLLOWERS, null, null)
                db.delete(TABLE_INTERACTIONS, null, null)
                db.delete(TABLE_ALERTS, null, null)
                db.delete(TABLE_RELAY_LISTS, null, null)
                db.delete(TABLE_NEARBY_POSTS, null, null)
                db.delete(TABLE_DELETED_POSTS, null, null)
                db.delete(TABLE_FY_SIGNALS, null, null)
                db.delete(TABLE_FY_PREFS, null, null)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private val FY_HEX64 = Regex("^[0-9a-f]{64}$")

    fun recordForYouSignal(
        accountPubkey: String,
        authorPubkey: String?,
        topics: Collection<String>,
        kind: LocalSignalKind,
        nowMs: Long = System.currentTimeMillis(),
        isAllowed: () -> Boolean = { true }
    ) {
        val acct = accountPubkey.trim().lowercase()
        if (!FY_HEX64.matches(acct)) return
        val author = authorPubkey?.trim()?.lowercase()?.takeIf { FY_HEX64.matches(it) && it != acct }
        val cleanTopics = topics.mapNotNull { ForYouTopics.normalizeTopic(it) }
            .distinct()
            .take(ForYouTopics.MAX_TOPICS_PER_POST)
        if (author == null && cleanTopics.isEmpty()) return

        synchronized(lock) {
            if (!isAllowed()) return
            val db = writableDatabase
            db.beginTransaction()
            try {
                if (author != null) {
                    incrementSignalLocked(db, acct, FY_TARGET_AUTHOR, author, kind, nowMs)
                }
                for (topic in cleanTopics) {
                    incrementSignalLocked(db, acct, FY_TARGET_TOPIC, topic, kind, nowMs)
                }
                trimForYouSignalsLocked(db, acct)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun recordForYouSignalsBatch(
        accountPubkey: String,
        entries: List<Pair<String?, Collection<String>>>,
        kind: LocalSignalKind,
        nowMs: Long = System.currentTimeMillis(),
        isAllowed: () -> Boolean = { true }
    ) {
        val acct = accountPubkey.trim().lowercase()
        if (!FY_HEX64.matches(acct) || entries.isEmpty()) return
        val prepared = entries.take(64).mapNotNull { (rawAuthor, rawTopics) ->
            val author = rawAuthor?.trim()?.lowercase()?.takeIf { FY_HEX64.matches(it) && it != acct }
            val cleanTopics = rawTopics.mapNotNull { ForYouTopics.normalizeTopic(it) }
                .distinct()
                .take(ForYouTopics.MAX_TOPICS_PER_POST)
            if (author == null && cleanTopics.isEmpty()) null else (author to cleanTopics)
        }
        if (prepared.isEmpty()) return

        synchronized(lock) {
            if (!isAllowed()) return
            val db = writableDatabase
            db.beginTransaction()
            try {
                for ((author, cleanTopics) in prepared) {
                    if (author != null) {
                        incrementSignalLocked(db, acct, FY_TARGET_AUTHOR, author, kind, nowMs)
                    }
                    for (topic in cleanTopics) {
                        incrementSignalLocked(db, acct, FY_TARGET_TOPIC, topic, kind, nowMs)
                    }
                }
                trimForYouSignalsLocked(db, acct)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun incrementSignalLocked(
        db: SQLiteDatabase,
        acct: String,
        targetType: String,
        targetKey: String,
        kind: LocalSignalKind,
        nowMs: Long
    ) {
        val col = when (kind) {
            LocalSignalKind.LIKE -> "likes"
            LocalSignalKind.REPLY -> "replies"
            LocalSignalKind.REPOST -> "reposts"
            LocalSignalKind.TIP -> "tips"
            LocalSignalKind.OPEN -> "opens"
            LocalSignalKind.SCROLL_PAST -> "scroll_pasts"
        }
        db.execSQL(
            """
            INSERT INTO $TABLE_FY_SIGNALS (account_pubkey, target_type, target_key, $col, updated_at_ms)
            VALUES (?, ?, ?, 1, ?)
            ON CONFLICT(account_pubkey, target_type, target_key) DO UPDATE SET
                $col = MIN($col + 1, 10000),
                updated_at_ms = excluded.updated_at_ms
            """.trimIndent(),
            arrayOf<Any>(acct, targetType, targetKey, nowMs)
        )
    }

    private fun trimForYouSignalsLocked(db: SQLiteDatabase, acct: String) {
        db.execSQL(
            """
            DELETE FROM $TABLE_FY_SIGNALS
            WHERE account_pubkey = ? AND rowid IN (
                SELECT rowid FROM $TABLE_FY_SIGNALS
                WHERE account_pubkey = ?
                ORDER BY updated_at_ms DESC
                LIMIT -1 OFFSET $MAX_FY_SIGNALS_PER_ACCOUNT
            )
            """.trimIndent(),
            arrayOf(acct, acct)
        )
    }

    fun setForYouShowLessAuthor(
        accountPubkey: String,
        authorPubkey: String,
        enabled: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
        isAllowed: () -> Boolean = { true }
    ) {
        val author = authorPubkey.trim().lowercase()
        if (!FY_HEX64.matches(author)) return
        setForYouPref(accountPubkey, FY_PREF_SHOW_LESS_AUTHOR, author, enabled, nowMs, isAllowed)
    }

    fun setForYouShowLessTopic(
        accountPubkey: String,
        topic: String,
        enabled: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
        isAllowed: () -> Boolean = { true }
    ) {
        val clean = ForYouTopics.normalizeTopic(topic) ?: return
        setForYouPref(accountPubkey, FY_PREF_SHOW_LESS_TOPIC, clean, enabled, nowMs, isAllowed)
    }

    fun setForYouFollowedTopic(
        accountPubkey: String,
        topic: String,
        followed: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        isAllowed: () -> Boolean = { true }
    ) {
        val clean = ForYouTopics.normalizeTopic(topic) ?: return
        setForYouPref(accountPubkey, FY_PREF_FOLLOW_TOPIC, clean, followed, nowMs, isAllowed)
    }

    private fun setForYouPref(
        accountPubkey: String,
        prefType: String,
        prefKey: String,
        enabled: Boolean,
        nowMs: Long,
        isAllowed: () -> Boolean = { true }
    ) {
        val acct = accountPubkey.trim().lowercase()
        if (!FY_HEX64.matches(acct)) return
        synchronized(lock) {
            if (!isAllowed()) return
            val db = writableDatabase
            if (enabled) {
                val values = ContentValues().apply {
                    put("account_pubkey", acct)
                    put("pref_type", prefType)
                    put("pref_key", prefKey)
                    put("updated_at_ms", nowMs)
                }
                db.insertWithOnConflict(TABLE_FY_PREFS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                db.execSQL(
                    """
                    DELETE FROM $TABLE_FY_PREFS
                    WHERE account_pubkey = ? AND rowid IN (
                        SELECT rowid FROM $TABLE_FY_PREFS
                        WHERE account_pubkey = ?
                        ORDER BY updated_at_ms DESC
                        LIMIT -1 OFFSET $MAX_FY_PREFS_PER_ACCOUNT
                    )
                    """.trimIndent(),
                    arrayOf(acct, acct)
                )
            } else {
                db.delete(
                    TABLE_FY_PREFS,
                    "account_pubkey = ? AND pref_type = ? AND pref_key = ?",
                    arrayOf(acct, prefType, prefKey)
                )
            }
        }
    }

    fun loadPersonalSignals(
        accountPubkey: String?,
        mutedAuthors: Set<String> = emptySet(),
        preferredLanguage: String? = null
    ): PersonalSignals {
        val acct = accountPubkey?.trim()?.lowercase() ?: return PersonalSignals.EMPTY
        if (!FY_HEX64.matches(acct)) return PersonalSignals.EMPTY
        synchronized(lock) {
            val db = readableDatabase
            val authorSignals = HashMap<String, SignalCounts>()
            val topicSignals = HashMap<String, SignalCounts>()
            db.query(
                TABLE_FY_SIGNALS,
                arrayOf("target_type", "target_key", "likes", "replies", "reposts", "tips", "opens", "scroll_pasts"),
                "account_pubkey = ?",
                arrayOf(acct),
                null,
                null,
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val counts = SignalCounts(
                        likes = c.getInt(2),
                        replies = c.getInt(3),
                        reposts = c.getInt(4),
                        tips = c.getInt(5),
                        opens = c.getInt(6),
                        scrollPasts = c.getInt(7)
                    )
                    when (c.getString(0)) {
                        FY_TARGET_AUTHOR -> authorSignals[c.getString(1)] = counts
                        FY_TARGET_TOPIC -> topicSignals[c.getString(1)] = counts
                    }
                }
            }
            val followedTopics = HashSet<String>()
            val showLessAuthors = HashSet<String>()
            val showLessTopics = HashSet<String>()
            db.query(
                TABLE_FY_PREFS,
                arrayOf("pref_type", "pref_key"),
                "account_pubkey = ?",
                arrayOf(acct),
                null,
                null,
                null
            ).use { c ->
                while (c.moveToNext()) {
                    when (c.getString(0)) {
                        FY_PREF_FOLLOW_TOPIC -> followedTopics.add(c.getString(1))
                        FY_PREF_SHOW_LESS_AUTHOR -> showLessAuthors.add(c.getString(1))
                        FY_PREF_SHOW_LESS_TOPIC -> showLessTopics.add(c.getString(1))
                    }
                }
            }
            return PersonalSignals(
                authorSignals = authorSignals,
                topicSignals = topicSignals,
                followedTopics = followedTopics,
                showLessAuthors = showLessAuthors,
                showLessTopics = showLessTopics,
                mutedAuthors = mutedAuthors.mapTo(HashSet()) { it.trim().lowercase() },
                preferredLanguage = preferredLanguage?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            )
        }
    }

    fun clearForYouData(accountPubkey: String? = null) {
        synchronized(lock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                if (accountPubkey == null) {
                    db.delete(TABLE_FY_SIGNALS, null, null)
                    db.delete(TABLE_FY_PREFS, null, null)
                } else {
                    val acct = accountPubkey.trim().lowercase()
                    db.delete(TABLE_FY_SIGNALS, "account_pubkey = ?", arrayOf(acct))
                    db.delete(TABLE_FY_PREFS, "account_pubkey = ?", arrayOf(acct))
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun decodeRelaySet(json: String?): Set<String> {
        if (json.isNullOrBlank()) return emptySet()
        return try {
            val list: List<String> = gson.fromJson(json, stringSetType) ?: emptyList()
            list.toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }
}

private val POST_COLUMNS = arrayOf("id", "pubkey", "created_at", "text", "reply_to_id", "root_id", "reply_to_pubkey")
