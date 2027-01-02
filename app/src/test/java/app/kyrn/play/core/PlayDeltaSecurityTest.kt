package app.kyrn.play.core

import androidx.test.core.app.ApplicationProvider
import app.kyrn.feed.FeedAccount
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.play.impostor.ImpostorEngine
import app.kyrn.play.wild8s.Wild8sColor
import app.kyrn.play.wild8s.Wild8sEngine
import app.kyrn.play.wild8s.Wild8sPhase
import app.kyrn.play.wild8s.Wild8sProtocol
import app.kyrn.play.wild8s.Wild8sState
import app.kyrn.service.LinkServiceHolder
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
import java.util.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlayDeltaSecurityTest {
    private lateinit var store: GameSessionStore
    private lateinit var dbName: String
    private val peerA = "1".repeat(64)
    private val peerB = "2".repeat(64)
    private val peerC = "3".repeat(64)
    private val peerD = "4".repeat(64)

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        FeedAccount.useInMemoryVaultsForTests(ctx)
        FeedAccount.resetForTests()
        dbName = "pd-${System.nanoTime()}.db"
        store = GameSessionStore(ctx, databaseName = dbName, cipher = InMemoryChatStoreCipher())
        PlayService.storeProviderForTests = { store }
        PlayService.wipe(ctx)
    }

    @After
    fun tearDown() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        PlayService.wipe(ctx)
        PlayService.storeProviderForTests = null
        LinkServiceHolder.wipeAndReset(ctx, resetGatewayPreferences = true)
        FeedAccount.resetForTests()
    }

    @Test
    fun c1EnqueueGiftWrapForOwnerFailsClosedOnWrongOwnerOrNoAccount() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dummyWrap = NostrEvent(
            id = "e".repeat(64),
            pubkey = peerB,
            createdAt = 1_750_000_000,
            kind = NostrKind.GIFT_WRAP,
            tags = listOf(listOf("p", peerA)),
            content = "ciphertext",
            sig = "f".repeat(128)
        )
        assertFalse(
            LinkServiceHolder.enqueueGiftWrapForOwnerLocked(
                context = ctx,
                expectedOwnerPubkey = peerA,
                peerPubkeyHex = peerB,
                wrap = dummyWrap,
                isOnline = false
            )
        )
        assertEquals(null, LinkServiceHolder.tryGetLinkController())

        assertTrue(FeedAccount.createNew(ctx))
        val activeOwner = FeedAccount.state.value.publicKeyHex!!

        assertFalse(
            LinkServiceHolder.enqueueGiftWrapForOwnerLocked(
                context = ctx,
                expectedOwnerPubkey = peerA,
                peerPubkeyHex = peerB,
                wrap = dummyWrap,
                isOnline = false
            )
        )
        assertEquals(null, LinkServiceHolder.tryGetLinkController())

        assertFalse(
            LinkServiceHolder.enqueueGiftWrapForOwnerLocked(
                context = ctx,
                expectedOwnerPubkey = activeOwner,
                peerPubkeyHex = peerB,
                wrap = dummyWrap,
                isOnline = true
            )
        )
        assertEquals(null, LinkServiceHolder.tryGetLinkController())
    }

    @Test
    fun c2RecordStepOutcomeRejectsStaleEpochAndWrongActiveAccount() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(FeedAccount.createNew(ctx))
        val ownerA = FeedAccount.state.value.publicKeyHex!!
        val oldEpoch = PlayService.currentEpoch()
        val oldGen = GameSessionStore.wipeGeneration()

        val sid = "%032x".format(77)
        val activePool = GameSession(
            sessionId = sid,
            ownerPubkey = ownerA,
            game = GameKind.POOL_8,
            transport = GameTransport.DIRECT_MESSAGE,
            channelId = peerB,
            hostPubkey = ownerA,
            players = listOf(ownerA, peerB),
            status = GameSessionStatus.ACTIVE,
            lastSeqByPlayer = mapOf(ownerA to 1L, peerB to 1L),
            turnIndex = 0,
            createdAtSec = 100L,
            updatedAtSec = 100L,
            stateJson = null
        )
        val completedPool = activePool.copy(status = GameSessionStatus.COMPLETED)
        val resignEnv = GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 2L, op = GameOp.RESIGN)

        assertTrue(FeedAccount.createNew(ctx))
        val ownerB = FeedAccount.state.value.publicKeyHex!!
        assertTrue(ownerA != ownerB)

        assertFalse(
            PlayService.recordStepOutcome(
                ctx, ownerA, activePool, completedPool, peerB, resignEnv,
                expectedEpoch = oldEpoch, expectedWipeGeneration = oldGen
            )
        )
        assertFalse(
            PlayService.recordStepOutcome(
                ctx, ownerA, activePool, completedPool, peerB, resignEnv,
                expectedEpoch = PlayService.currentEpoch(),
                expectedWipeGeneration = GameSessionStore.wipeGeneration()
            )
        )
        assertFalse(PlayService.stats.value.hasAnyStats)
        assertFalse(store.listStatsForOwner(ownerA).hasAnyStats)
    }

    @Test
    fun c3Wild8sRejectsCatchWhenNoCardsAvailable() {
        val sid = "%032x".format(88)
        val session = GameSession(
            sessionId = sid,
            ownerPubkey = peerA,
            game = GameKind.WILD_8S,
            transport = GameTransport.DIRECT_MESSAGE,
            channelId = peerB,
            hostPubkey = peerA,
            players = listOf(peerA, peerB),
            status = GameSessionStatus.ACTIVE,
            lastSeqByPlayer = mapOf(peerA to 2L, peerB to 1L),
            turnIndex = 0,
            createdAtSec = 100L,
            updatedAtSec = 100L
        )
        val emptyDeckState = Wild8sState(
            round = 1,
            phase = Wild8sPhase.PLAYING,
            dealCommit = "a".repeat(64),
            topCardId = 0,
            activeColor = Wild8sColor.RED,
            turnPlayer = peerA,
            drawPileCount = 0,
            discardPile = listOf(0),
            handCounts = mapOf(peerA to 5, peerB to 1),
            calledLastCard = emptySet(),
            dealtRoster = listOf(peerA, peerB)
        )
        val sWithState = session.copy(stateJson = Wild8sEngine.encodeState(emptyDeckState))
        val res = Wild8sEngine().validateMove(
            sWithState,
            peerA,
            GameEnvelope(
                game = GameKind.WILD_8S,
                sessionId = sid,
                seq = 3L,
                op = GameOp.MOVE,
                payload = mapOf(
                    "kind" to Wild8sProtocol.KIND_CATCH,
                    "round" to "1",
                    "target" to peerB
                )
            )
        )
        assertTrue(res is MoveValidationResult.Rejected)
    }

    @Test
    fun c5StatsEncryptOpponentKeyAndKeepBleAnd3pCircleWild8sOutOfPeerH2h() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val uniquePeer = "deadbeef".repeat(8)
        val keyPeer = PlayStatsSnapshot.statKey(GameKind.POOL_8, uniquePeer)
        assertTrue(store.recordOutcome(peerA, keyPeer, "pool8:enc1", didWin = true, nowSec = 100L))
        assertEquals(1, store.listStatsForOwner(peerA).vsPeer(GameKind.POOL_8, uniquePeer).wins)

        val dbBytes = ctx.getDatabasePath(dbName).readBytes().toString(Charsets.ISO_8859_1)
        assertFalse("Cleartext peer pubkey leaked in SQLite play_stats", dbBytes.contains(uniquePeer))

        val sid = "%032x".format(91)
        val blePool = GameSession(
            sessionId = sid,
            ownerPubkey = peerA,
            game = GameKind.POOL_8,
            transport = GameTransport.NEARBY_BLE,
            channelId = null,
            hostPubkey = peerA,
            players = listOf(peerA, uniquePeer),
            status = GameSessionStatus.ACTIVE,
            lastSeqByPlayer = mapOf(peerA to 1L, uniquePeer to 1L),
            turnIndex = 0,
            createdAtSec = 100L,
            updatedAtSec = 100L
        )
        val bleForfeit = PlayService.extractResignOutcome(
            peerA, blePool, blePool.copy(status = GameSessionStatus.COMPLETED), resignedBy = uniquePeer
        )
        assertEquals(PlayStatsSnapshot.statKey(GameKind.POOL_8, PlayStatsSnapshot.OPPONENT_GROUP), bleForfeit?.statKey)

        val wildState = Wild8sState(
            round = 1,
            phase = Wild8sPhase.ROUND_OVER,
            winnerPubkey = peerA,
            dealtRoster = listOf(peerA, peerB, peerC)
        )
        val wildCircle = GameSession(
            sessionId = sid,
            ownerPubkey = peerA,
            game = GameKind.WILD_8S,
            transport = GameTransport.CIRCLE,
            channelId = "9".repeat(64),
            hostPubkey = peerA,
            players = listOf(peerA, peerB),
            status = GameSessionStatus.ACTIVE,
            lastSeqByPlayer = mapOf(peerA to 3L, peerB to 2L),
            turnIndex = 0,
            createdAtSec = 100L,
            updatedAtSec = 100L,
            stateJson = Wild8sEngine.encodeState(wildState)
        )
        val wildOutcome = PlayService.extractFinishedOutcome(peerA, wildCircle)
        assertEquals(PlayStatsSnapshot.statKey(GameKind.WILD_8S, PlayStatsSnapshot.OPPONENT_GROUP), wildOutcome?.statKey)
    }

    @Test
    fun c6FixedSeedMalformedStartRosterDigestAndPrivateDrawFuzz() {
        val rng = Random(20270103L)
        val engine = GameSessionEngine(
            store = null,
            clockSec = { 1_750_000_000L },
            initialValidators = mapOf(
                GameKind.WILD_8S to Wild8sEngine(),
                GameKind.IMPOSTOR to ImpostorEngine()
            )
        )
        val sid = "%032x".format(202)
        engine.createLobby(peerA, GameKind.WILD_8S, GameTransport.NEARBY_BLE, sessionId = sid)
        engine.applyEnvelope(peerA, peerB, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 0L, op = GameOp.JOIN))
        val validPayload = GameSessionEngine.buildStartPayload(listOf(peerA, peerB))

        val malformedStartPayloads = listOf(
            emptyMap(),
            mapOf("pc" to "2"),
            mapOf("rh" to validPayload["rh"]!!),
            validPayload + ("extra" to "1"),
            mapOf("pc" to "2", "rh" to validPayload["rh"]!!.uppercase()),
            mapOf("pc" to "1", "rh" to validPayload["rh"]!!),
            mapOf("pc" to "7", "rh" to validPayload["rh"]!!),
            mapOf("pc" to "02", "rh" to validPayload["rh"]!!),
            mapOf("pc" to "2", "rh" to "0".repeat(16)),
            mapOf("pc" to "2", "rh" to "g".repeat(16))
        )
        for (p in malformedStartPayloads) {
            val res = engine.applyEnvelope(
                peerA, peerA, GameTransport.NEARBY_BLE,
                GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 1L, op = GameOp.START, payload = p)
            )
            assertTrue("Expected malformed START rejected for $p, got $res", res is GameSessionEngine.EngineResult.Rejected)
        }

        val started = (engine.applyEnvelope(
            peerA, peerA, GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 1L, op = GameOp.START, payload = validPayload)
        ) as GameSessionEngine.EngineResult.Accepted).session
        val deal = Wild8sEngine.prepareDeal(started, 1, 2L)!!
        val active = (engine.applyEnvelope(peerA, peerA, GameTransport.NEARBY_BLE, deal.commitEnvelope)
            as GameSessionEngine.EngineResult.Accepted).session

        val alphabet = "0123456789abcdefABCDEFxyz,-_!@#\n\r\t "
        fun randStr(maxLen: Int): String {
            val n = rng.nextInt(maxLen + 1)
            return buildString(n) { repeat(n) { append(alphabet[rng.nextInt(alphabet.length)]) } }
        }
        repeat(250) { i ->
            val fuzzSid = "%032x".format(300 + (i % 4))
            if (engine.getSession(peerA, fuzzSid) == null) {
                engine.createLobby(peerA, GameKind.WILD_8S, GameTransport.NEARBY_BLE, sessionId = fuzzSid)
                engine.applyEnvelope(peerA, peerB, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.WILD_8S, sessionId = fuzzSid, seq = 0L, op = GameOp.JOIN))
            }
            val startFuzz = mapOf("pc" to randStr(6), "rh" to randStr(20))
            val sRes = engine.applyEnvelope(
                peerA, peerA, GameTransport.NEARBY_BLE,
                GameEnvelope(game = GameKind.WILD_8S, sessionId = fuzzSid, seq = 1L, op = GameOp.START, payload = startFuzz)
            )
            assertTrue(sRes is GameSessionEngine.EngineResult.Rejected)

            val drawFuzz = GameEnvelope(
                game = GameKind.WILD_8S,
                sessionId = sid,
                seq = 0L,
                op = GameOp.MOVE,
                payload = mapOf(
                    "kind" to Wild8sProtocol.KIND_DRAW_CARDS,
                    "round" to randStr(5),
                    "dseq" to randStr(6),
                    "cards" to randStr(16),
                    "toks" to randStr(40)
                )
            )
            val (parsed, _) = Wild8sEngine.validatePrivateDraw(peerB, peerA, GameTransport.NEARBY_BLE, active, drawFuzz)
            assertEquals(null, parsed)
        }
    }

    @Test
    fun c7Wild8sRejectsForgedOutOfTurnPlayWithoutRetryableAndSameRoundDealCommit() {
        val engine = GameSessionEngine(
            store = null,
            clockSec = { 1_000L },
            initialValidators = mapOf(GameKind.WILD_8S to Wild8sEngine())
        )
        val sid = "%032x".format(404)
        engine.createLobby(peerA, GameKind.WILD_8S, GameTransport.NEARBY_BLE, sessionId = sid)
        engine.applyEnvelope(peerA, peerB, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 0L, op = GameOp.JOIN))
        val started = (engine.applyEnvelope(
            peerA, peerA, GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 1L, op = GameOp.START, payload = GameSessionEngine.buildStartPayload(listOf(peerA, peerB)))
        ) as GameSessionEngine.EngineResult.Accepted).session
        val deal = Wild8sEngine.prepareDeal(started, 1, 2L)!!
        val active = (engine.applyEnvelope(peerA, peerA, GameTransport.NEARBY_BLE, deal.commitEnvelope)
            as GameSessionEngine.EngineResult.Accepted).session

        val dupDeal = Wild8sEngine().validateMove(active, peerA, deal.commitEnvelope.copy(seq = 3L))
        assertTrue(dupDeal is MoveValidationResult.Rejected && !dupDeal.retryable)

        val forgedPlay = GameEnvelope(
            game = GameKind.WILD_8S,
            sessionId = sid,
            seq = 1L,
            op = GameOp.MOVE,
            payload = mapOf(
                "kind" to Wild8sProtocol.KIND_PLAY,
                "round" to "1",
                "card" to "0",
                "dseq" to "0",
                "slot" to "0",
                "tok" to "a".repeat(32),
                "proof" to "b".repeat(64)
            )
        )
        val playRes = Wild8sEngine().validateMove(active, peerB, forgedPlay)
        assertTrue(playRes is MoveValidationResult.Rejected && !playRes.retryable)
    }

    @Test
    fun c4PendingPrivateDoesNotStarveVerifiedHostUnderNonHostFlood() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(FeedAccount.createNew(ctx))
        val owner = FeedAccount.state.value.publicKeyHex!!
        val host = peerA
        val attacker = peerC
        val eng = PlayService.engine(ctx)
        val sid = "%032x".format(505)

        assertTrue(
            eng.applyEnvelope(owner, host, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 0L, op = GameOp.LOBBY))
                is GameSessionEngine.EngineResult.Accepted
        )
        assertTrue(
            eng.applyEnvelope(owner, owner, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 0L, op = GameOp.JOIN))
                is GameSessionEngine.EngineResult.Accepted
        )
        val players = eng.getSession(owner, sid)!!.players
        val started = (eng.applyEnvelope(
            owner, host, GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 1L, op = GameOp.START, payload = GameSessionEngine.buildStartPayload(players))
        ) as GameSessionEngine.EngineResult.Accepted).session

        val attackers = listOf(attacker, peerB, peerD, "5".repeat(64))
        for ((aIdx, att) in attackers.withIndex()) {
            for (i in 1..8) {
                val fakeRole = GameEnvelope(
                    game = GameKind.IMPOSTOR,
                    sessionId = "%032x".format(900 + aIdx * 10 + i),
                    seq = 0L,
                    op = GameOp.MOVE,
                    payload = mapOf("kind" to "role", "round" to "1", "role" to "crew", "word" to "apple", "salt" to "a".repeat(32))
                )
                PlayService.onIncomingBleEnvelope(ctx, att, fakeRole)
            }
        }
        val fakeKnown = GameEnvelope(
            game = GameKind.WILD_8S,
            sessionId = sid,
            seq = 0L,
            op = GameOp.MOVE,
            payload = mapOf("kind" to Wild8sProtocol.KIND_HAND_DEAL, "round" to "1", "cards" to "0,1,2,3,4,5,6")
        )
        val attackerKnownRes = PlayService.onIncomingBleEnvelope(ctx, attacker, fakeKnown)
        assertTrue(attackerKnownRes is GameSessionEngine.EngineResult.Rejected && !attackerKnownRes.transient)

        val deal = Wild8sEngine.prepareDeal(started, 1, 2L)!!
        val hostHandEnv = deal.peerHandEnvelopes[owner]!!
        val earlyHandRes = PlayService.onIncomingBleEnvelope(ctx, host, hostHandEnv)
        assertTrue("Expected verified host hand buffered, got $earlyHandRes", earlyHandRes is GameSessionEngine.EngineResult.Buffered)

        val dealRes = PlayService.onIncomingBleEnvelope(ctx, host, deal.commitEnvelope)
        assertTrue(dealRes is GameSessionEngine.EngineResult.Accepted)
        assertTrue(PlayService.wild8sHandStore.getHand(owner, sid, 1) != null)
    }
}
