package com.bitchat.android.feed

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], manifest = Config.NONE)
class PostDeletionTest {

    private lateinit var context: Context
    private lateinit var db: FeedDatabase

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        FeedNetwork.offlineForTests = true
        FeedAccount.secureProvider = { ctx ->
            SecureIdentityStateManager(
                ctx.getSharedPreferences("post_deletion_test_prefs", Context.MODE_PRIVATE),
                testOnly = true
            )
        }
        context.getSharedPreferences("post_deletion_test_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.resetForTests()
        db = FeedDatabase.getInstance(context)
        db.wipeAll()
        FeedNetwork.wipe(context)
    }

    @After
    fun tearDown() = runBlocking {
        FeedNetwork.wipe(context)
        FeedAccount.wipe(context)
        FeedAccount.resetForTests()
        context.getSharedPreferences("post_deletion_test_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.secureProvider = null
        FeedNetwork.offlineForTests = false
        db.wipeAll()
        Unit
    }

    @Test
    fun deletePostIfAuthorMatchesRefusesOtherAuthorAndBlocksReinsertion() {
        val (authorPriv, authorPub) = NostrCrypto.generateKeyPair()
        val (_, otherPub) = NostrCrypto.generateKeyPair()
        val now = 1_700_000_500

        val note = NostrEvent.createTextNote("Temporary update", authorPub, authorPriv, emptyList(), now)
        val post = FeedPost(note.id, authorPub, note.createdAt, note.content)
        db.putPost(post, note)
        db.recordInteraction("1".repeat(64), note.id, otherPub, NostrKind.REACTION, "+", now + 5)

        // Different author cannot delete the stored post
        assertFalse(db.deletePostIfAuthor(note.id.uppercase(), otherPub))
        assertNotNull(db.getPost(note.id))
        assertFalse(db.isPostDeleted(note.id))
        assertEquals(1, db.getPostStats(listOf(note.id), null).getValue(note.id).likeCount)

        // Matching author (case-insensitive) deletes post, interactions, and blocks resurrection
        assertTrue(db.deletePostIfAuthor(note.id.uppercase(), authorPub.uppercase()))
        assertNull(db.getPost(note.id))
        assertTrue(db.getCachedPosts().isEmpty())
        assertTrue(db.isPostDeleted(note.id))
        assertEquals(0, db.getPostStats(listOf(note.id), null).getValue(note.id).likeCount)

        // Relay replay / re-insertion is skipped once recorded in deleted_posts
        db.putPost(post, note)
        db.putPost(post.copy(id = note.id.uppercase()), note)
        db.putNearbyPost(post, note)
        assertNull(db.getPost(note.id))
        assertTrue(db.getCachedPosts().isEmpty())
        assertTrue(db.getNearbyPosts().isEmpty())

        // wipeAll clears deleted_posts too
        db.wipeAll()
        assertFalse(db.isPostDeleted(note.id))
    }

    @Test
    fun createDeletionForTextNoteBuildsSignedKind5WithEAndKTags() {
        val (priv, pub) = NostrCrypto.generateKeyPair()
        val targetId = "ab".repeat(32)

        val del = NostrEvent.createDeletion(
            targetEventIds = listOf(targetId.uppercase()),
            targetKind = NostrKind.TEXT_NOTE,
            reason = "",
            publicKeyHex = pub,
            privateKeyHex = priv,
            createdAt = 1_700_000_600
        )

        assertEquals(NostrKind.DELETION, del.kind)
        assertEquals(pub, del.pubkey)
        assertTrue(del.isValidSignature())
        assertTrue(del.tags.contains(listOf("e", targetId.lowercase())))
        assertTrue(del.tags.contains(listOf("k", NostrKind.TEXT_NOTE.toString())))
    }

    @Test
    fun inboundKind5DeletionRemovesKind1PostForAuthorAndIgnoresForged() {
        val (alicePriv, alicePub) = NostrCrypto.generateKeyPair()
        val (bobPriv, bobPub) = NostrCrypto.generateKeyPair()
        val (malloryPriv, malloryPub) = NostrCrypto.generateKeyPair()
        val now = (System.currentTimeMillis() / 1000).toInt()

        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(alicePriv) as FeedKeys.ParseResult.Ok))
        val rootEv = FeedNetwork.publishNoteReturningEvent(context, "Alice root post")!!
        val rootPost = FeedPost(rootEv.id, alicePub, rootEv.createdAt, rootEv.content)

        val bobReplyEv = NostrEvent.createReply(
            content = "Bob reply in thread",
            rootId = rootPost.id,
            replyToId = rootPost.id,
            replyToPubkey = alicePub,
            publicKeyHex = bobPub,
            privateKeyHex = bobPriv,
            createdAt = now - 5
        )
        FeedNetwork.processInteractionOrReplyEvent(context, bobReplyEv, rootPost.id)

        assertNotNull(db.getPost(rootPost.id))
        assertNotNull(db.getPost(bobReplyEv.id))
        assertTrue(FeedNetwork.posts.value.any { it.id == rootPost.id })
        assertTrue(FeedNetwork.threadReplies.value.any { it.id == bobReplyEv.id })

        // Forged kind 5 from Mallory cannot delete either Alice's root post or Bob's reply
        val forged = NostrEvent.createDeletion(
            targetEventIds = listOf(rootPost.id, bobReplyEv.id),
            targetKind = NostrKind.TEXT_NOTE,
            reason = "",
            publicKeyHex = malloryPub,
            privateKeyHex = malloryPriv,
            createdAt = now - 3
        )
        FeedNetwork.processInteractionOrReplyEvent(context, forged, rootPost.id)

        assertNotNull(db.getPost(rootPost.id))
        assertNotNull(db.getPost(bobReplyEv.id))
        assertTrue(FeedNetwork.posts.value.any { it.id == rootPost.id })
        assertTrue(FeedNetwork.threadReplies.value.any { it.id == bobReplyEv.id })
        assertFalse(db.isPostDeleted(rootPost.id))
        assertFalse(db.isPostDeleted(bobReplyEv.id))

        // Valid kind 5 from Bob removes Bob's reply while keeping Alice's root post
        val bobDel = NostrEvent.createDeletion(
            targetEventIds = listOf(bobReplyEv.id),
            targetKind = NostrKind.TEXT_NOTE,
            reason = "",
            publicKeyHex = bobPub,
            privateKeyHex = bobPriv,
            createdAt = now - 2
        )
        FeedNetwork.processInteractionOrReplyEvent(context, bobDel, rootPost.id)

        assertNull(db.getPost(bobReplyEv.id))
        assertTrue(db.isPostDeleted(bobReplyEv.id))
        assertFalse(FeedNetwork.threadReplies.value.any { it.id == bobReplyEv.id })
        assertNotNull(db.getPost(rootPost.id))

        // Valid kind 5 from Alice removes Alice's root post
        val aliceDel = NostrEvent.createDeletion(
            targetEventIds = listOf(rootPost.id),
            targetKind = NostrKind.TEXT_NOTE,
            reason = "",
            publicKeyHex = alicePub,
            privateKeyHex = alicePriv,
            createdAt = now - 1
        )
        FeedNetwork.processInteractionOrReplyEvent(context, aliceDel, rootPost.id)

        assertNull(db.getPost(rootPost.id))
        assertTrue(db.isPostDeleted(rootPost.id))
        assertFalse(FeedNetwork.posts.value.any { it.id == rootPost.id })
    }

    @Test
    fun deletePostRemovesOwnPostAndQueuesKind5WhileRefusingOthersPosts() = runBlocking {
        val (alicePriv, alicePub) = NostrCrypto.generateKeyPair()
        val (bobPriv, bobPub) = NostrCrypto.generateKeyPair()
        val now = (System.currentTimeMillis() / 1000).toInt()

        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(alicePriv) as FeedKeys.ParseResult.Ok))
        val ownEv = FeedNetwork.publishNoteReturningEvent(context, "Own post to delete")!!
        val bobEv = NostrEvent.createTextNote("Bob post", bobPub, bobPriv, emptyList(), now - 10)
        db.putPost(FeedPost(bobEv.id, bobPub, bobEv.createdAt, bobEv.content), bobEv)

        // Cannot delete another user's post
        assertFalse(FeedNetwork.deletePost(context, bobEv.id))
        assertNotNull(db.getPost(bobEv.id))
        assertTrue(db.getPendingPublishes(alicePub).none { it.event.kind == NostrKind.DELETION })

        // Deleting own post removes it from DB & memory, retires pending publish, and queues kind 5
        assertTrue(FeedNetwork.deletePost(context, ownEv.id))
        assertNull(db.getPost(ownEv.id))
        assertTrue(db.isPostDeleted(ownEv.id))
        assertFalse(FeedNetwork.posts.value.any { it.id == ownEv.id })
        assertTrue(ownEv.id.lowercase() in FeedNetwork.deletedPostIds.value)
        assertTrue(db.getPendingPublishes(alicePub).none { it.event.id == ownEv.id })

        val queuedDeletion = db.getPendingPublishes(alicePub).single { it.event.kind == NostrKind.DELETION }.event
        assertTrue(queuedDeletion.isValidSignature())
        assertTrue(queuedDeletion.tags.contains(listOf("e", ownEv.id.lowercase())))
        assertTrue(queuedDeletion.tags.contains(listOf("k", NostrKind.TEXT_NOTE.toString())))
    }

    @Test
    fun kind5ArrivingBeforePostDropsMatchingAuthorPostAndIgnoresStranger() {
        val (alicePriv, alicePub) = NostrCrypto.generateKeyPair()
        val (bobPriv, bobPub) = NostrCrypto.generateKeyPair()
        val (malloryPriv, malloryPub) = NostrCrypto.generateKeyPair()
        val now = (System.currentTimeMillis() / 1000).toInt()

        val aliceNote = NostrEvent.createTextNote("Alice deleted before arrival", alicePub, alicePriv, emptyList(), now - 10)
        val bobNote = NostrEvent.createTextNote("Bob post targeted by stranger", bobPub, bobPriv, emptyList(), now - 9)

        // Alice sends kind 5 before aliceNote is cached or in memory.
        val aliceEarlyDel = NostrEvent.createDeletion(
            targetEventIds = listOf(aliceNote.id),
            targetKind = NostrKind.TEXT_NOTE,
            reason = "",
            publicKeyHex = alicePub,
            privateKeyHex = alicePriv,
            createdAt = now - 5
        )
        // Mallory tries to pre-tombstone Bob's unseen post ID.
        val malloryEarlyDel = NostrEvent.createDeletion(
            targetEventIds = listOf(bobNote.id),
            targetKind = NostrKind.TEXT_NOTE,
            reason = "",
            publicKeyHex = malloryPub,
            privateKeyHex = malloryPriv,
            createdAt = now - 4
        )
        FeedNetwork.processInteractionOrReplyEvent(context, aliceEarlyDel, null)
        FeedNetwork.processInteractionOrReplyEvent(context, malloryEarlyDel, null)

        // Neither post is permanently tombstoned yet because neither post has been seen.
        assertFalse(db.isPostDeleted(aliceNote.id))
        assertFalse(db.isPostDeleted(bobNote.id))

        // When Alice's post arrives later, it matches (id, alicePub) -> dropped and promoted to tombstone.
        assertFalse(FeedNetwork.ingestNearbyPost(context, aliceNote, now * 1000L))
        assertNull(db.getPost(aliceNote.id))
        assertTrue(db.isPostDeleted(aliceNote.id))

        // When Bob's post arrives later, Mallory's pre-tombstone does not match bobPub -> admitted.
        assertTrue(FeedNetwork.ingestNearbyPost(context, bobNote, now * 1000L))
        assertNotNull(db.getPost(bobNote.id))
        assertFalse(db.isPostDeleted(bobNote.id))
    }

    @Test
    fun inboundKind5OnRepostStripsRepostBannerFromHomeFeed() {
        val (alicePriv, alicePub) = NostrCrypto.generateKeyPair()
        val (bobPriv, bobPub) = NostrCrypto.generateKeyPair()
        val (malloryPriv, malloryPub) = NostrCrypto.generateKeyPair()
        val now = (System.currentTimeMillis() / 1000).toInt()

        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(alicePriv) as FeedKeys.ParseResult.Ok))
        val bobEv = NostrEvent.createTextNote("Bob original post", bobPub, bobPriv, emptyList(), now - 30)
        val bobPost = FeedPost(bobEv.id, bobPub, bobEv.createdAt, bobEv.content)
        db.putPost(bobPost, bobEv)

        assertTrue(FeedNetwork.repost(context, bobPost))
        val repostEv = db.getPendingPublishes(alicePub).single { it.event.kind == NostrKind.REPOST }.event
        assertEquals(alicePub, FeedNetwork.posts.value.single { it.id == bobPost.id }.repostedByPubkey)

        // Forged kind 5 from Mallory leaves the repost banner intact.
        val forgedDel = NostrEvent.createDeletion(
            targetEventIds = listOf(repostEv.id),
            targetKind = NostrKind.REPOST,
            reason = "",
            publicKeyHex = malloryPub,
            privateKeyHex = malloryPriv,
            createdAt = now - 10
        )
        FeedNetwork.processInteractionOrReplyEvent(context, forgedDel, null)
        assertEquals(alicePub, FeedNetwork.posts.value.single { it.id == bobPost.id }.repostedByPubkey)

        // Deleting a reaction by Alice on the same post does not strip Alice's repost banner.
        val reactEvId = "99".repeat(32)
        db.recordInteraction(reactEvId, bobPost.id, alicePub, NostrKind.REACTION, "+", now - 8)
        val delReaction = NostrEvent.createDeletion(
            targetEventIds = listOf(reactEvId),
            targetKind = NostrKind.REACTION,
            reason = "",
            publicKeyHex = alicePub,
            privateKeyHex = alicePriv,
            createdAt = now - 6
        )
        FeedNetwork.processInteractionOrReplyEvent(context, delReaction, null)
        assertEquals(alicePub, FeedNetwork.posts.value.single { it.id == bobPost.id }.repostedByPubkey)

        // Valid kind 5 from Alice targeting her kind 6 repost clears the banner and count.
        val validDel = NostrEvent.createDeletion(
            targetEventIds = listOf(repostEv.id),
            targetKind = NostrKind.REPOST,
            reason = "",
            publicKeyHex = alicePub,
            privateKeyHex = alicePriv,
            createdAt = now - 2
        )
        FeedNetwork.processInteractionOrReplyEvent(context, validDel, null)

        val updated = FeedNetwork.posts.value.single { it.id == bobPost.id }
        assertNull(updated.repostedByPubkey)
        assertNull(updated.repostedAt)
        assertEquals(0, db.getPostStats(listOf(bobPost.id), alicePub).getValue(bobPost.id).repostCount)
    }

    @Test
    fun feedDatabaseMigratesFromV7ToV8PreservingPostsAndAddingTombstones() {
        val (authorPriv, authorPub) = NostrCrypto.generateKeyPair()
        val now = 1_700_000_700
        val note = NostrEvent.createTextNote("Pre-upgrade cached note", authorPub, authorPriv, emptyList(), now)
        val post = FeedPost(note.id, authorPub, note.createdAt, note.content)
        val dbName = "feed-migrate-v7-v8-${System.nanoTime()}.db"

        val v7Helper = object : SQLiteOpenHelper(context, dbName, null, 7) {
            override fun onCreate(s: SQLiteDatabase) {
                s.execSQL(
                    """
                    CREATE TABLE cached_profiles (
                        pubkey TEXT PRIMARY KEY,
                        event_json TEXT NOT NULL,
                        created_at INTEGER NOT NULL,
                        updated_at_ms INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                s.execSQL(
                    """
                    CREATE TABLE cached_posts (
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
                s.execSQL(
                    """
                    CREATE TABLE pending_publishes (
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
                s.execSQL("CREATE TABLE follows (pubkey TEXT PRIMARY KEY, added_at_ms INTEGER NOT NULL)")
                s.execSQL(
                    """
                    CREATE TABLE post_interactions (
                        event_id TEXT PRIMARY KEY,
                        target_post_id TEXT NOT NULL,
                        actor_pubkey TEXT NOT NULL,
                        kind INTEGER NOT NULL,
                        content TEXT NOT NULL,
                        created_at INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                s.execSQL(
                    """
                    CREATE TABLE user_alerts (
                        event_id TEXT PRIMARY KEY,
                        actor_pubkey TEXT NOT NULL,
                        kind INTEGER NOT NULL,
                        target_post_id TEXT,
                        text TEXT NOT NULL,
                        created_at INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                s.execSQL("CREATE TABLE cached_relay_lists (pubkey TEXT PRIMARY KEY, event_json TEXT NOT NULL, created_at INTEGER NOT NULL)")
                s.execSQL("CREATE TABLE followers (pubkey TEXT PRIMARY KEY, observed_at_ms INTEGER NOT NULL)")
                s.execSQL("CREATE TABLE nearby_posts (event_id TEXT PRIMARY KEY, heard_at_ms INTEGER NOT NULL)")
            }

            override fun onUpgrade(s: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        try {
            v7Helper.writableDatabase.insertOrThrow(
                "cached_posts",
                null,
                ContentValues().apply {
                    put("id", note.id)
                    put("pubkey", authorPub)
                    put("created_at", note.createdAt)
                    put("text", note.content)
                    put("event_json", note.toJsonString())
                }
            )
            v7Helper.close()

            val migrated = FeedDatabase.createForTest(context, dbName)
            try {
                val existing = migrated.getPost(note.id)
                assertNotNull(existing)
                assertEquals(note.content, existing!!.text)
                assertFalse(migrated.isPostDeleted(note.id))

                assertTrue(migrated.deletePostIfAuthor(note.id, authorPub))
                assertNull(migrated.getPost(note.id))
                assertTrue(migrated.isPostDeleted(note.id))

                migrated.putPost(post, note)
                assertNull(migrated.getPost(note.id))
            } finally {
                migrated.close()
            }
        } finally {
            v7Helper.close()
            context.deleteDatabase(dbName)
        }
    }
}
