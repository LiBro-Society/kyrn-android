package app.kyrn.play.core

import androidx.test.core.app.ApplicationProvider
import app.kyrn.services.InMemoryChatStoreCipher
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
class PlayStatsAndInvitesTest {
    private lateinit var store: GameSessionStore
    private lateinit var dbName: String
    private val ownerA = "a".repeat(64)
    private val ownerB = "b".repeat(64)
    private val peerC = "c".repeat(64)

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        dbName = "play-stats-${System.nanoTime()}.db"
        store = GameSessionStore(ctx, databaseName = dbName, cipher = InMemoryChatStoreCipher())
    }

    @After
    fun tearDown() {
        store.wipeAll()
    }

    @Test
    fun statsRecordIdempotencyAndStreak() {
        val keyPeer = PlayStatsSnapshot.statKey(GameKind.POOL_8, peerC)
        val keyBot = PlayStatsSnapshot.statKey(GameKind.POOL_8, PlayStatsSnapshot.OPPONENT_BOT)

        assertFalse(store.recordOutcome("bad", keyPeer, "ev1", true))
        assertFalse(store.recordOutcome(ownerA, "invalid:key", "ev1", true))
        assertFalse(store.recordOutcome(ownerA, keyPeer, "", true))
        assertFalse(store.recordOutcome(ownerA, keyPeer, "x".repeat(161), true))

        assertTrue(store.recordOutcome(ownerA, keyPeer, "pool8:m1", didWin = true, nowSec = 100L))
        assertFalse(store.recordOutcome(ownerA, keyPeer, "pool8:m1", didWin = true, nowSec = 101L))
        assertTrue(store.recordOutcome(ownerA, keyPeer, "pool8:m2", didWin = true, nowSec = 102L))
        assertTrue(store.recordOutcome(ownerA, keyPeer, "pool8:m3", didWin = false, nowSec = 103L))
        assertTrue(store.recordOutcome(ownerA, keyPeer, "pool8:m4", didWin = true, nowSec = 104L))
        assertTrue(store.recordOutcome(ownerA, keyBot, "bot:pool8:1", didWin = true, nowSec = 105L))

        val snap = store.listStatsForOwner(ownerA)
        assertTrue(snap.hasAnyStats)
        val h2h = snap.vsPeer(GameKind.POOL_8, peerC)
        assertEquals(3, h2h.wins)
        assertEquals(1, h2h.losses)
        assertEquals(1, h2h.currentStreak)
        assertEquals(2, h2h.bestStreak)

        val bot = snap.vsBot(GameKind.POOL_8)
        assertEquals(1, bot.wins)
        assertEquals(0, bot.losses)

        val overall = snap.overallForGame(GameKind.POOL_8)
        assertEquals(4, overall.wins)
        assertEquals(1, overall.losses)
    }

    @Test
    fun statsOwnerIsolationResetAndWipe() {
        val gen = GameSessionStore.wipeGeneration()
        val keyPeer = PlayStatsSnapshot.statKey(GameKind.LUDO, peerC)

        assertTrue(store.recordOutcome(ownerA, keyPeer, "ludo:1", didWin = true, expectedWipeGeneration = gen))
        assertTrue(store.recordOutcome(ownerB, keyPeer, "ludo:1", didWin = false, expectedWipeGeneration = gen))

        assertEquals(1, store.listStatsForOwner(ownerA).vsPeer(GameKind.LUDO, peerC).wins)
        assertEquals(1, store.listStatsForOwner(ownerB).vsPeer(GameKind.LUDO, peerC).losses)

        assertTrue(store.clearOtherOwners(ownerB))
        assertFalse(store.listStatsForOwner(ownerA).hasAnyStats)
        assertEquals(1, store.listStatsForOwner(ownerB).vsPeer(GameKind.LUDO, peerC).losses)

        assertTrue(store.clearStatsForOwner(ownerB))
        assertFalse(store.listStatsForOwner(ownerB).hasAnyStats)
        assertTrue(store.recordOutcome(ownerB, keyPeer, "ludo:1", didWin = true))
        assertEquals(1, store.listStatsForOwner(ownerB).vsPeer(GameKind.LUDO, peerC).wins)

        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(store.wipeAll())
        assertFalse(store.recordOutcome(ownerA, keyPeer, "ludo:2", didWin = true, expectedWipeGeneration = gen))
        assertFalse(store.listStatsForOwner(ownerB).hasAnyStats)
        assertFalse("listStatsForOwner must not recreate DB after wipe", ctx.getDatabasePath(dbName).exists())
    }

    @Test
    fun pendingIncomingInvitesFiltering() {
        val incoming = GameSession(
            sessionId = "%032x".format(1),
            ownerPubkey = ownerA,
            game = GameKind.POOL_8,
            transport = GameTransport.DIRECT_MESSAGE,
            channelId = ownerB,
            hostPubkey = ownerB,
            players = listOf(ownerB),
            status = GameSessionStatus.LOBBY,
            lastSeqByPlayer = mapOf(ownerB to 1L),
            turnIndex = 0,
            createdAtSec = 100L,
            updatedAtSec = 100L
        )
        val ownLobby = incoming.copy(
            sessionId = "%032x".format(2),
            hostPubkey = ownerA,
            players = listOf(ownerA)
        )
        val alreadyJoined = incoming.copy(
            sessionId = "%032x".format(3),
            players = listOf(ownerB, ownerA)
        )
        val activeMatch = incoming.copy(
            sessionId = "%032x".format(4),
            status = GameSessionStatus.ACTIVE,
            players = listOf(ownerB, ownerA)
        )

        val result = PlayService.pendingIncomingInvites(
            listOf(incoming, ownLobby, alreadyJoined, activeMatch),
            ownerA
        )
        assertEquals(listOf(incoming.sessionId), result.map { it.sessionId })
        assertTrue(PlayService.pendingIncomingInvites(listOf(incoming), "bad").isEmpty())
    }

    @Test
    fun extractResignOutcomeRecordsHeadToHeadWinAndLossIdempotently() {
        val sid = "%032x".format(99)
        val activePool = GameSession(
            sessionId = sid,
            ownerPubkey = ownerA,
            game = GameKind.POOL_8,
            transport = GameTransport.DIRECT_MESSAGE,
            channelId = ownerB,
            hostPubkey = ownerA,
            players = listOf(ownerA, ownerB),
            status = GameSessionStatus.ACTIVE,
            lastSeqByPlayer = mapOf(ownerA to 1L, ownerB to 1L),
            turnIndex = 0,
            createdAtSec = 100L,
            updatedAtSec = 100L,
            stateJson = null
        )
        val completedPool = activePool.copy(status = GameSessionStatus.COMPLETED)

        val outcomeForA = PlayService.extractResignOutcome(ownerA, activePool, completedPool, resignedBy = ownerB)
        val outcomeForB = PlayService.extractResignOutcome(ownerB, activePool, completedPool, resignedBy = ownerB)
        assertEquals(PlayStatsSnapshot.statKey(GameKind.POOL_8, ownerB), outcomeForA?.statKey)
        assertEquals("pool8:$sid:match", outcomeForA?.eventKey)
        assertEquals(true, outcomeForA?.didWin)
        assertEquals(PlayStatsSnapshot.statKey(GameKind.POOL_8, ownerA), outcomeForB?.statKey)
        assertEquals("pool8:$sid:match", outcomeForB?.eventKey)
        assertEquals(false, outcomeForB?.didWin)

        val lobbyPool = activePool.copy(status = GameSessionStatus.LOBBY)
        val abandonedPool = lobbyPool.copy(status = GameSessionStatus.ABANDONED)
        assertEquals(null, PlayService.extractResignOutcome(ownerA, lobbyPool, abandonedPool, resignedBy = ownerB))

        val wildOverState = app.kyrn.play.wild8s.Wild8sEngine.encodeState(
            app.kyrn.play.wild8s.Wild8sState(
                round = 1,
                phase = app.kyrn.play.wild8s.Wild8sPhase.ROUND_OVER,
                winnerPubkey = ownerA
            )
        )
        val wildOverSession = activePool.copy(game = GameKind.WILD_8S, stateJson = wildOverState)
        assertEquals(
            null,
            PlayService.extractResignOutcome(ownerA, wildOverSession, wildOverSession.copy(status = GameSessionStatus.COMPLETED), ownerB)
        )

        val wildPlayingState = app.kyrn.play.wild8s.Wild8sEngine.encodeState(
            app.kyrn.play.wild8s.Wild8sState(
                round = 2,
                phase = app.kyrn.play.wild8s.Wild8sPhase.PLAYING,
                dealCommit = "d".repeat(64),
                turnPlayer = ownerA,
                topCardId = 0,
                activeColor = app.kyrn.play.wild8s.Wild8sColor.RED,
                discardPile = listOf(0),
                handCounts = mapOf(ownerA to 5, ownerB to 4),
                drawPileCount = 40
            )
        )
        val wildPlayingSession = activePool.copy(game = GameKind.WILD_8S, stateJson = wildPlayingState)
        val wildForfeit = PlayService.extractResignOutcome(
            ownerA,
            wildPlayingSession,
            wildPlayingSession.copy(status = GameSessionStatus.COMPLETED),
            resignedBy = ownerB
        )
        assertEquals("wild8s:$sid:r2", wildForfeit?.eventKey)
        assertEquals(true, wildForfeit?.didWin)
    }

    @Test
    fun ludoThreePlayerFinishAfterResignStaysGroupStat() {
        val sid = "%032x".format(105)
        val baseThreeSeat = app.kyrn.play.ludo.LudoState.initial(listOf(ownerA, ownerB, peerC))
        val wonTokens = listOf(
            List(app.kyrn.play.ludo.LudoProtocol.TOKENS_PER_PLAYER) { app.kyrn.play.ludo.LudoProtocol.PROGRESS_HOME },
            baseThreeSeat.tokens[1],
            baseThreeSeat.tokens[2]
        )
        val threeSeatLudo = app.kyrn.play.ludo.LudoEngine.encodeState(
            baseThreeSeat.copy(tokens = wonTokens, winnerPubkey = ownerA)
        )
        val finishedAfterThirdLeft = GameSession(
            sessionId = sid,
            ownerPubkey = ownerA,
            game = GameKind.LUDO,
            transport = GameTransport.CIRCLE,
            channelId = "1".repeat(64),
            hostPubkey = ownerA,
            players = listOf(ownerA, ownerB),
            status = GameSessionStatus.COMPLETED,
            lastSeqByPlayer = mapOf(ownerA to 5L, ownerB to 4L),
            turnIndex = 0,
            createdAtSec = 100L,
            updatedAtSec = 120L,
            stateJson = threeSeatLudo
        )
        val outcome = PlayService.extractFinishedOutcome(ownerA, finishedAfterThirdLeft)
        assertEquals(PlayStatsSnapshot.statKey(GameKind.LUDO, PlayStatsSnapshot.OPPONENT_GROUP), outcome?.statKey)
        assertEquals(true, outcome?.didWin)
    }
}
