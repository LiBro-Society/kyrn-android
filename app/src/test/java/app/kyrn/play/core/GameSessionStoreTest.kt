package app.kyrn.play.core

import androidx.test.core.app.ApplicationProvider
import app.kyrn.services.InMemoryChatStoreCipher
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
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GameSessionStoreTest {
    private lateinit var store: GameSessionStore
    private lateinit var dbName: String
    private val ownerA = "a".repeat(64)
    private val ownerB = "b".repeat(64)

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        dbName = "play-test-${System.nanoTime()}.db"
        store = GameSessionStore(ctx, databaseName = dbName, cipher = InMemoryChatStoreCipher())
    }

    @After
    fun tearDown() {
        store.wipeAll()
    }

    private fun session(
        id: String,
        owner: String,
        status: GameSessionStatus = GameSessionStatus.ACTIVE,
        updatedAtSec: Long = 1_000L,
        transport: GameTransport = GameTransport.DIRECT_MESSAGE
    ): GameSession {
        val peer = if (owner == ownerA) ownerB else ownerA
        return GameSession(
            sessionId = id,
            ownerPubkey = owner,
            game = GameKind.POOL_8,
            transport = transport,
            channelId = peer,
            hostPubkey = owner,
            players = listOf(owner, peer),
            status = status,
            lastSeqByPlayer = mapOf(owner to 1L, peer to 0L),
            turnIndex = 0,
            createdAtSec = 900L,
            updatedAtSec = updatedAtSec,
            commitRound = null,
            stateJson = """{"step":1}"""
        )
    }

    @Test
    fun encryptedOwnerIsolationAndPostWipeResurrectionGuard() {
        val gen = GameSessionStore.wipeGeneration()
        val s1 = "%032x".format(1)
        val s2 = "%032x".format(2)
        val s3 = "%032x".format(3)

        assertFalse(store.upsert(session(s3, ownerA, transport = GameTransport.NEARBY_BLE), gen))

        assertTrue(store.upsert(session(s1, ownerA), gen))
        assertTrue(store.upsert(session(s2, ownerB), gen))
        assertNotNull(store.get(ownerA, s1, gen))
        assertNull(store.get(ownerA, s2, gen))
        assertEquals(listOf(s1), store.listForOwner(ownerA).map { it.sessionId })
        assertEquals(listOf(s2), store.listForOwner(ownerB).map { it.sessionId })

        assertTrue(store.clearOtherOwners(ownerB))
        assertTrue(store.listForOwner(ownerA).isEmpty())
        assertEquals(listOf(s2), store.listForOwner(ownerB).map { it.sessionId })

        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(store.wipeAll())
        assertFalse(store.upsert(session(s3, ownerA), expectedWipeGeneration = gen))
        assertTrue(store.listForOwner(ownerA, expectedWipeGeneration = gen).isEmpty())
        assertTrue(store.listForOwner(ownerB).isEmpty())
        assertFalse("listForOwner must not recreate DB after wipe", ctx.getDatabasePath(dbName).exists())
    }

    @Test
    fun evictsOldestTerminalBeforeOldestActiveAtCap8() {
        val activeIds = (1..7).map { "%032x".format(it) }
        val completedOld = "%032x".format(100)
        val activeNew = "%032x".format(200)

        activeIds.forEachIndexed { idx, id ->
            assertTrue(store.upsert(session(id, ownerA, GameSessionStatus.ACTIVE, updatedAtSec = 100L + idx)))
        }
        assertTrue(store.upsert(session(completedOld, ownerA, GameSessionStatus.COMPLETED, updatedAtSec = 999L)))
        assertEquals(GameSessionStore.MAX_SESSIONS_PER_OWNER, store.listForOwner(ownerA).size)

        assertTrue(store.upsert(session(activeNew, ownerA, GameSessionStatus.ACTIVE, updatedAtSec = 500L)))
        val remaining = store.listForOwner(ownerA).map { it.sessionId }.toSet()
        assertEquals(GameSessionStore.MAX_SESSIONS_PER_OWNER, remaining.size)
        assertFalse(completedOld in remaining)
        assertTrue(activeNew in remaining)
    }

    @Test
    fun refusesUnsolicitedRemoteLobbyWhenActiveFullAndValidatesPayloadBounds() {
        val activeIds = (1..8).map { "%032x".format(it) }
        activeIds.forEachIndexed { idx, id ->
            assertTrue(store.upsert(session(id, ownerA, GameSessionStatus.ACTIVE, updatedAtSec = 100L + idx)))
        }

        val remoteLobby = session("%032x".format(300), ownerA, GameSessionStatus.LOBBY, updatedAtSec = 999L).copy(
            hostPubkey = ownerB,
            players = listOf(ownerB)
        )
        assertFalse(store.upsert(remoteLobby))
        assertEquals(activeIds.toSet(), store.listForOwner(ownerA).map { it.sessionId }.toSet())

        val multiByteState = "é".repeat(16_384)
        val oversized = session("%032x".format(301), ownerA, GameSessionStatus.ACTIVE).copy(
            stateJson = multiByteState
        )
        assertFalse(store.upsert(oversized))

        assertFalse(store.upsert(session("%032x".format(302), ownerA).copy(channelId = null)))
        assertFalse(store.upsert(session("%032x".format(303), ownerA).copy(lastSeqByPlayer = mapOf("bad" to 0L))))
        assertFalse(
            store.upsert(
                session("%032x".format(304), ownerA).copy(
                    commitRound = CommitRevealRound(roundSeq = 0L, commitments = mapOf(ownerA to "bad"))
                )
            )
        )
    }

    @Test
    fun rejectsCrossOwnerAadSwapAndNonObjectCommitRound() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val s1 = "%032x".format(11)
        val s2 = "%032x".format(12)
        val sBad = "%032x".format(13)
        val cipher = InMemoryChatStoreCipher()
        val testDbName = "play-aad-${System.nanoTime()}.db"
        val customStore = GameSessionStore(ctx, databaseName = testDbName, cipher = cipher)
        try {
            assertTrue(customStore.upsert(session(s1, ownerA)))
            val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                ctx.getDatabasePath(testDbName).path,
                null,
                android.database.sqlite.SQLiteDatabase.OPEN_READWRITE
            )
            try {
                val ct = db.rawQuery(
                    "SELECT payload_ciphertext FROM play_sessions WHERE owner_pubkey = ? AND session_id = ?",
                    arrayOf(ownerA, s1)
                ).use { c ->
                    assertTrue(c.moveToFirst())
                    c.getBlob(0)
                }
                val cv = android.content.ContentValues().apply {
                    put("owner_pubkey", ownerB)
                    put("session_id", s2)
                    put("status", "ACTIVE")
                    put("is_local_host", 1)
                    put("updated_at_sec", 1_000L)
                    put("payload_ciphertext", ct)
                }
                db.insert("play_sessions", null, cv)

                val badPlain = """{"game":"pool8","transport":"DIRECT_MESSAGE","channelId":"$ownerB","hostPubkey":"$ownerA","players":["$ownerA","$ownerB"],"status":"ACTIVE","lastSeqByPlayer":{"$ownerA":0},"turnIndex":0,"createdAtSec":10,"updatedAtSec":10,"commitRound":"bad"}""".toByteArray(Charsets.UTF_8)
                val badCt = cipher.encrypt(badPlain, app.kyrn.services.ChatStore.buildRowAad(ownerA, "play", sBad))
                val badCv = android.content.ContentValues().apply {
                    put("owner_pubkey", ownerA)
                    put("session_id", sBad)
                    put("status", "ACTIVE")
                    put("is_local_host", 1)
                    put("updated_at_sec", 1_000L)
                    put("payload_ciphertext", badCt)
                }
                db.insert("play_sessions", null, badCv)
            } finally {
                db.close()
            }

            assertNull(customStore.get(ownerB, s2))
            assertNull(customStore.get(ownerA, sBad))
        } finally {
            customStore.wipeAll()
        }
    }
}
