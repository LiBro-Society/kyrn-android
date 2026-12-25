package app.kyrn.circles

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CircleMessageDeletionTest {
    private lateinit var db: CircleDatabase

    private val ownerA = "1".repeat(64)
    private val ownerB = "2".repeat(64)
    private val memberC = "3".repeat(64)
    private val circleId = "a".repeat(64)
    private val postId = "b".repeat(64)
    private val replyId = "c".repeat(64)
    private val otherPostId = "d".repeat(64)

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = CircleDatabase.createForTest(ctx, "circles-delete-test-${System.nanoTime()}.db")
        val circle = Circle(
            circleId = circleId,
            ownerPubkey = ownerA,
            name = "Trail Crew",
            members = listOf(ownerA, ownerB, memberC),
            creatorPubkey = ownerA,
            accepted = true,
            createdAt = 1000,
            lastActivityAt = 1000
        )
        assertTrue(db.upsertCircle(circle))
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun deleteMessageRemovesReplyAndPreventsResurrection() {
        val post = CircleMessage(postId, circleId, ownerA, ownerA, "Hello Circle", 1010)
        val reply = CircleMessage(replyId, circleId, ownerA, ownerB, "On my way", 1020, replyToId = postId)
        assertTrue(db.insertMessageIfAbsent(ownerA, post, incrementUnread = false))
        assertTrue(db.insertMessageIfAbsent(ownerA, reply, incrementUnread = false))

        assertTrue(db.deleteMessage(ownerA, circleId, replyId))
        val remaining = db.getMessages(ownerA, circleId)
        assertEquals(listOf(postId), remaining.map { it.id })
        assertEquals("Hello Circle", db.getCircle(ownerA, circleId)?.lastMessagePreview)

        assertFalse(db.insertMessageIfAbsent(ownerA, reply, incrementUnread = false))
        assertEquals(listOf(postId), db.getMessages(ownerA, circleId).map { it.id })
    }

    @Test
    fun deleteParentPostAlsoRemovesRepliesAndTombstonesThem() {
        val older = CircleMessage(otherPostId, circleId, ownerA, memberC, "Earlier note", 1005)
        val post = CircleMessage(postId, circleId, ownerA, ownerA, "Parent post", 1010)
        val reply = CircleMessage(replyId, circleId, ownerA, ownerB, "Reply to parent", 1020, replyToId = postId)
        assertTrue(db.insertMessageIfAbsent(ownerA, older, incrementUnread = false))
        assertTrue(db.insertMessageIfAbsent(ownerA, post, incrementUnread = false))
        assertTrue(db.insertMessageIfAbsent(ownerA, reply, incrementUnread = false))

        assertTrue(db.deleteMessage(ownerA, circleId, postId))
        assertEquals(listOf(otherPostId), db.getMessages(ownerA, circleId).map { it.id })
        assertEquals("Earlier note", db.getCircle(ownerA, circleId)?.lastMessagePreview)

        assertFalse(db.insertMessageIfAbsent(ownerA, post, incrementUnread = false))
        assertFalse(db.insertMessageIfAbsent(ownerA, reply, incrementUnread = false))
        val lateReply = CircleMessage("e".repeat(64), circleId, ownerA, memberC, "Late reply", 1030, replyToId = postId)
        assertFalse(db.insertMessageIfAbsent(ownerA, lateReply, incrementUnread = true))
        assertEquals(0, db.getCircle(ownerA, circleId)?.unreadCount)
    }

    @Test
    fun deleteMessageIsScopedToOwnerAndClearedOnWipe() {
        val post = CircleMessage(postId, circleId, ownerA, ownerA, "Scoped", 1010)
        assertTrue(db.insertMessageIfAbsent(ownerA, post, incrementUnread = false))

        assertFalse(db.deleteMessage(ownerB, circleId, postId))
        assertEquals(1, db.getMessages(ownerA, circleId).size)

        assertTrue(db.deleteMessage(ownerA, circleId, postId))
        assertFalse(db.insertMessageIfAbsent(ownerA, post, incrementUnread = false))

        db.wipeAll()
        val recreated = Circle(
            circleId = circleId,
            ownerPubkey = ownerA,
            name = "Trail Crew",
            members = listOf(ownerA, ownerB, memberC),
            creatorPubkey = ownerA,
            accepted = true,
            createdAt = 2000,
            lastActivityAt = 2000
        )
        assertTrue(db.upsertCircle(recreated))
        assertTrue(db.insertMessageIfAbsent(ownerA, post, incrementUnread = false))
    }

    @Test
    fun clearOtherOwnersDropsOtherOwnersTombstonesAndKeepsCurrentOwner() {
        val circleB = Circle(
            circleId = circleId,
            ownerPubkey = ownerB,
            name = "Other Crew",
            members = listOf(ownerA, ownerB, memberC),
            creatorPubkey = ownerB,
            accepted = true,
            createdAt = 1000,
            lastActivityAt = 1000
        )
        assertTrue(db.upsertCircle(circleB))

        val postA = CircleMessage(postId, circleId, ownerA, ownerA, "A note", 1010)
        val postB = CircleMessage(postId, circleId, ownerB, ownerB, "B note", 1010)
        assertTrue(db.insertMessageIfAbsent(ownerA, postA, incrementUnread = false))
        assertTrue(db.insertMessageIfAbsent(ownerB, postB, incrementUnread = false))

        assertTrue(db.deleteMessage(ownerA, circleId, postId))
        assertTrue(db.deleteMessage(ownerB, circleId, postId))

        db.clearOtherOwners(ownerA)

        assertFalse(db.insertMessageIfAbsent(ownerA, postA, incrementUnread = false))

        assertTrue(db.upsertCircle(circleB))
        assertTrue(db.insertMessageIfAbsent(ownerB, postB, incrementUnread = false))
    }

    @Test
    fun circleDatabaseMigratesFromV1ToV2PreservingDataAndEnablingTombstones() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dbName = "circles-migrate-v1-v2-${System.nanoTime()}.db"
        val v1Helper = object : SQLiteOpenHelper(ctx, dbName, null, 1) {
            override fun onCreate(s: SQLiteDatabase) {
                s.execSQL(
                    """
                    CREATE TABLE circles (
                        owner_pubkey TEXT NOT NULL,
                        circle_id TEXT NOT NULL,
                        name TEXT NOT NULL,
                        members_json TEXT NOT NULL,
                        creator_pubkey TEXT NOT NULL,
                        accepted INTEGER NOT NULL DEFAULT 1,
                        muted INTEGER NOT NULL DEFAULT 0,
                        unread_count INTEGER NOT NULL DEFAULT 0,
                        created_at INTEGER NOT NULL,
                        last_activity_at INTEGER NOT NULL,
                        last_preview TEXT,
                        left_circle INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY (owner_pubkey, circle_id)
                    )
                    """.trimIndent()
                )
                s.execSQL(
                    "CREATE INDEX idx_circles_owner_activity ON circles (owner_pubkey, left_circle, accepted, last_activity_at DESC)"
                )
                s.execSQL(
                    """
                    CREATE TABLE circle_messages (
                        owner_pubkey TEXT NOT NULL,
                        id TEXT NOT NULL,
                        circle_id TEXT NOT NULL,
                        sender_pubkey TEXT NOT NULL,
                        content TEXT NOT NULL,
                        created_at INTEGER NOT NULL,
                        reply_to_id TEXT,
                        pending_delivery INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY (owner_pubkey, id)
                    )
                    """.trimIndent()
                )
                s.execSQL(
                    "CREATE INDEX idx_circle_messages_owner_circle ON circle_messages (owner_pubkey, circle_id, created_at DESC)"
                )
            }

            override fun onUpgrade(s: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        try {
            val s = v1Helper.writableDatabase
            s.insertOrThrow(
                "circles",
                null,
                ContentValues().apply {
                    put("owner_pubkey", ownerA)
                    put("circle_id", circleId)
                    put("name", "Legacy Crew")
                    put("members_json", "[\"$ownerA\",\"$ownerB\",\"$memberC\"]")
                    put("creator_pubkey", ownerA)
                    put("accepted", 1)
                    put("muted", 0)
                    put("unread_count", 0)
                    put("created_at", 1000)
                    put("last_activity_at", 1010)
                    put("last_preview", "Legacy message")
                    put("left_circle", 0)
                }
            )
            s.insertOrThrow(
                "circle_messages",
                null,
                ContentValues().apply {
                    put("owner_pubkey", ownerA)
                    put("id", postId)
                    put("circle_id", circleId)
                    put("sender_pubkey", ownerA)
                    put("content", "Legacy message")
                    put("created_at", 1010)
                    put("pending_delivery", 0)
                }
            )
            v1Helper.close()

            val migrated = CircleDatabase.createForTest(ctx, dbName)
            try {
                val circles = migrated.getCircles(ownerA)
                assertEquals(1, circles.size)
                assertEquals("Legacy Crew", circles.single().name)
                val msgs = migrated.getMessages(ownerA, circleId)
                assertEquals(listOf(postId), msgs.map { it.id })

                assertTrue(migrated.deleteMessage(ownerA, circleId, postId))
                assertTrue(migrated.getMessages(ownerA, circleId).isEmpty())

                val replay = CircleMessage(postId, circleId, ownerA, ownerA, "Legacy message", 1010)
                assertFalse(migrated.insertMessageIfAbsent(ownerA, replay, incrementUnread = false))
            } finally {
                migrated.close()
            }
        } finally {
            v1Helper.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test
    fun leftCircleIsNotResurrectedByReplayedOwnSelfCopyRumor() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val realCircleId = CircleProtocol.computeCircleId(listOf(ownerA, ownerB, memberC))!!
        val circle = Circle(
            circleId = realCircleId,
            ownerPubkey = ownerA,
            name = "Quiet Crew",
            members = listOf(ownerA, ownerB, memberC),
            creatorPubkey = ownerA,
            accepted = true,
            createdAt = 1_700_000_000,
            lastActivityAt = 1_700_000_100
        )
        assertTrue(db.upsertCircle(circle))
        assertTrue(db.leaveCircle(ownerA, realCircleId))
        val leftAt = db.getLeftAtSec(ownerA, realCircleId)!!
        assertTrue(leftAt >= 1_700_000_100L)

        CircleService.databaseProviderForTests = { db }
        try {
            val replayedOwnRumor = app.kyrn.nostr.NostrEvent(
                id = "e".repeat(64),
                pubkey = ownerA,
                createdAt = leftAt.toInt(),
                kind = app.kyrn.nostr.NostrKind.DIRECT_MESSAGE,
                tags = listOf(
                    listOf("p", ownerB),
                    listOf("p", memberC),
                    listOf("subject", "Quiet Crew")
                ),
                content = "My old self-copy from before leaving"
            )
            assertTrue(
                CircleService.onIncomingRumor(
                    context = ctx,
                    geohash = "",
                    rumor = replayedOwnRumor,
                    identityPubkeyHex = ownerA,
                    activeAccountPubkeyHex = ownerA
                )
            )
            assertTrue(db.isLeftCircle(ownerA, realCircleId))
            assertTrue(db.getCircles(ownerA).none { it.circleId == realCircleId })

            val newerOwnRumor = replayedOwnRumor.copy(
                id = "f".repeat(64),
                createdAt = (leftAt + 10L).toInt(),
                content = "Back again"
            )
            assertTrue(
                CircleService.onIncomingRumor(
                    context = ctx,
                    geohash = "",
                    rumor = newerOwnRumor,
                    identityPubkeyHex = ownerA,
                    activeAccountPubkeyHex = ownerA
                )
            )
            assertFalse(db.isLeftCircle(ownerA, realCircleId))
            assertTrue(db.getCircles(ownerA).any { it.circleId == realCircleId })
        } finally {
            CircleService.databaseProviderForTests = null
        }
    }

    @Test
    fun circleDatabaseMigratesFromV2ToV3BackfillingLeftAtSec() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dbName = "circles-v2-v3-${System.nanoTime()}.db"
        val v2Helper = object : SQLiteOpenHelper(ctx, dbName, null, 2) {
            override fun onCreate(s: SQLiteDatabase) {
                s.execSQL(
                    """
                    CREATE TABLE circles (
                        owner_pubkey TEXT NOT NULL,
                        circle_id TEXT NOT NULL,
                        name TEXT NOT NULL,
                        members_json TEXT NOT NULL,
                        creator_pubkey TEXT NOT NULL,
                        accepted INTEGER NOT NULL DEFAULT 1,
                        muted INTEGER NOT NULL DEFAULT 0,
                        unread_count INTEGER NOT NULL DEFAULT 0,
                        created_at INTEGER NOT NULL,
                        last_activity_at INTEGER NOT NULL,
                        last_preview TEXT,
                        left_circle INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY (owner_pubkey, circle_id)
                    )
                    """.trimIndent()
                )
                s.execSQL(
                    "CREATE TABLE circle_messages (owner_pubkey TEXT NOT NULL, id TEXT NOT NULL, circle_id TEXT NOT NULL, sender_pubkey TEXT NOT NULL, content TEXT NOT NULL, created_at INTEGER NOT NULL, reply_to_id TEXT, pending_delivery INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (owner_pubkey, id))"
                )
                s.execSQL(
                    "CREATE TABLE circle_deleted_messages (owner_pubkey TEXT NOT NULL, message_id TEXT NOT NULL, deleted_at INTEGER NOT NULL, PRIMARY KEY (owner_pubkey, message_id))"
                )
            }
            override fun onUpgrade(s: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        try {
            v2Helper.writableDatabase.insertOrThrow(
                "circles",
                null,
                ContentValues().apply {
                    put("owner_pubkey", ownerA)
                    put("circle_id", circleId)
                    put("name", "Left Crew")
                    put("members_json", "[\"$ownerA\",\"$ownerB\",\"$memberC\"]")
                    put("creator_pubkey", ownerA)
                    put("accepted", 1)
                    put("muted", 0)
                    put("unread_count", 0)
                    put("created_at", 1000)
                    put("last_activity_at", 1010)
                    put("left_circle", 1)
                }
            )
            v2Helper.close()

            val migrated = CircleDatabase.createForTest(ctx, dbName)
            try {
                assertTrue(migrated.isLeftCircle(ownerA, circleId))
                val leftAt = migrated.getLeftAtSec(ownerA, circleId)
                assertTrue(leftAt != null && leftAt >= 1010L)
            } finally {
                migrated.close()
            }
        } finally {
            v2Helper.close()
            ctx.deleteDatabase(dbName)
        }
    }
}
