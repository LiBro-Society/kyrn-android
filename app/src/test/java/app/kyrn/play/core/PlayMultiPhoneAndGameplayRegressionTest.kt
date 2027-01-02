package app.kyrn.play.core

import app.kyrn.play.impostor.ImpostorEngine
import app.kyrn.play.impostor.ImpostorPhase
import app.kyrn.play.impostor.ImpostorProtocol
import app.kyrn.play.ludo.LudoEngine
import app.kyrn.play.ludo.LudoProtocol
import app.kyrn.play.pool.Pool8Constants
import app.kyrn.play.pool.Pool8Engine
import app.kyrn.play.pool.Pool8Physics
import app.kyrn.play.pool.PoolBall
import app.kyrn.play.pool.PoolShotVector
import app.kyrn.play.wild8s.Wild8sBot
import app.kyrn.play.wild8s.Wild8sCard
import app.kyrn.play.wild8s.Wild8sColor
import app.kyrn.play.wild8s.Wild8sEngine
import app.kyrn.play.wild8s.Wild8sPhase
import app.kyrn.play.wild8s.Wild8sProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayMultiPhoneAndGameplayRegressionTest {
    private val host = "1".repeat(64)
    private val pB = "2".repeat(64)
    private val pC = "3".repeat(64)
    private val pD = "4".repeat(64)
    private val circleId = "a".repeat(64)

    private fun newEngine(): GameSessionEngine = GameSessionEngine(
        store = null,
        initialValidators = mapOf(
            GameKind.IMPOSTOR to ImpostorEngine(),
            GameKind.POOL_8 to Pool8Engine(),
            GameKind.WILD_8S to Wild8sEngine(),
            GameKind.LUDO to LudoEngine()
        )
    )

    @Test
    fun unsupportedGameTransportsAreRejected() {
        val eng = newEngine()
        val (impDm, _) = eng.createLobby(host, GameKind.IMPOSTOR, GameTransport.DIRECT_MESSAGE, channelId = pB)
        assertTrue(impDm is GameSessionEngine.EngineResult.Rejected)

        val (poolCircle, _) = eng.createLobby(host, GameKind.POOL_8, GameTransport.CIRCLE, channelId = circleId)
        assertTrue(poolCircle is GameSessionEngine.EngineResult.Rejected)
    }

    @Test
    fun fourPhoneImpostorConvergesAcrossJoinOrderAndEarlyStartAndCrossSenderRaces() {
        val engHost = newEngine()
        val engB = newEngine()
        val engC = newEngine()
        val engD = newEngine()

        val (lobbyRes, lobbyEnv) = engHost.createLobby(host, GameKind.IMPOSTOR, GameTransport.NEARBY_BLE)
        assertTrue(lobbyRes is GameSessionEngine.EngineResult.Accepted)
        val sid = lobbyEnv!!.sessionId

        for ((eng, owner) in listOf(engB to pB, engC to pC, engD to pD)) {
            assertTrue(eng.applyEnvelope(owner, host, GameTransport.NEARBY_BLE, lobbyEnv) is GameSessionEngine.EngineResult.Accepted)
        }

        val joinB = GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid, seq = 0L, op = GameOp.JOIN)
        val joinC = GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid, seq = 0L, op = GameOp.JOIN)
        val joinD = GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid, seq = 0L, op = GameOp.JOIN)

        assertTrue(engHost.applyEnvelope(host, pD, GameTransport.NEARBY_BLE, joinD) is GameSessionEngine.EngineResult.Accepted)
        assertTrue(engHost.applyEnvelope(host, pC, GameTransport.NEARBY_BLE, joinC) is GameSessionEngine.EngineResult.Accepted)
        val hostLobby = (engHost.applyEnvelope(host, pB, GameTransport.NEARBY_BLE, joinB) as GameSessionEngine.EngineResult.Accepted).session
        assertEquals(listOf(host, pB, pC, pD), hostLobby.players)

        val startEnv = GameEnvelope(
            game = GameKind.IMPOSTOR,
            sessionId = sid,
            seq = 1L,
            op = GameOp.START,
            payload = GameSessionEngine.buildStartPayload(hostLobby.players)
        )
        val hostStarted = (engHost.applyEnvelope(host, host, GameTransport.NEARBY_BLE, startEnv) as GameSessionEngine.EngineResult.Accepted).session
        val deal = ImpostorEngine.prepareDeal(hostStarted, round = 1, commitSeq = 2L, requestedDeckId = "places", requestedImpostorCount = 1)!!
        assertTrue(engHost.applyEnvelope(host, host, GameTransport.NEARBY_BLE, deal.commitEnvelope) is GameSessionEngine.EngineResult.Accepted)

        assertTrue(engD.applyEnvelope(pD, pD, GameTransport.NEARBY_BLE, joinD) is GameSessionEngine.EngineResult.Accepted)
        assertTrue(engD.applyEnvelope(pD, host, GameTransport.NEARBY_BLE, deal.commitEnvelope) is GameSessionEngine.EngineResult.Buffered)
        assertTrue(engD.applyEnvelope(pD, host, GameTransport.NEARBY_BLE, startEnv) is GameSessionEngine.EngineResult.Buffered)
        assertTrue(engD.applyEnvelope(pD, pC, GameTransport.NEARBY_BLE, joinC) is GameSessionEngine.EngineResult.Accepted)
        val dDrained = (engD.applyEnvelope(pD, pB, GameTransport.NEARBY_BLE, joinB) as GameSessionEngine.EngineResult.Accepted).session

        assertEquals(GameSessionStatus.ACTIVE, dDrained.status)
        assertEquals(listOf(host, pB, pC, pD), dDrained.players)
        val dState = ImpostorEngine.decodeState(dDrained.stateJson)!!
        assertEquals(ImpostorPhase.CLUES, dState.phase)
        assertEquals(listOf(host, pB, pC, pD), dState.clueOrder)

        val clueHost = GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid, seq = 3L, op = GameOp.MOVE, payload = mapOf("kind" to ImpostorProtocol.KIND_CLUE, "round" to "1", "text" to "sandy"))
        val clueB = GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid, seq = 1L, op = GameOp.MOVE, payload = mapOf("kind" to ImpostorProtocol.KIND_CLUE, "round" to "1", "text" to "warm"))
        val clueC = GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid, seq = 1L, op = GameOp.MOVE, payload = mapOf("kind" to ImpostorProtocol.KIND_CLUE, "round" to "1", "text" to "sunny"))
        val clueD = GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid, seq = 1L, op = GameOp.MOVE, payload = mapOf("kind" to ImpostorProtocol.KIND_CLUE, "round" to "1", "text" to "waves"))
        val voteC = GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid, seq = 2L, op = GameOp.MOVE, payload = mapOf("kind" to ImpostorProtocol.KIND_VOTE, "round" to "1", "target" to host))
        val voteHost = GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid, seq = 4L, op = GameOp.MOVE, payload = mapOf("kind" to ImpostorProtocol.KIND_VOTE, "round" to "1", "target" to pB))
        val voteB = GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid, seq = 2L, op = GameOp.MOVE, payload = mapOf("kind" to ImpostorProtocol.KIND_VOTE, "round" to "1", "target" to host))
        val voteD = GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid, seq = 2L, op = GameOp.MOVE, payload = mapOf("kind" to ImpostorProtocol.KIND_VOTE, "round" to "1", "target" to host))
        val revealEnv = ImpostorEngine.buildRevealEnvelope(hostStarted, deal.hostSecret, seq = 5L)

        assertTrue(engD.applyEnvelope(pD, pC, GameTransport.NEARBY_BLE, clueC) is GameSessionEngine.EngineResult.Buffered)
        assertTrue(engD.applyEnvelope(pD, pC, GameTransport.NEARBY_BLE, voteC) is GameSessionEngine.EngineResult.Buffered)
        assertTrue(engD.applyEnvelope(pD, host, GameTransport.NEARBY_BLE, clueHost) is GameSessionEngine.EngineResult.Accepted)
        assertTrue(engD.applyEnvelope(pD, pB, GameTransport.NEARBY_BLE, clueB) is GameSessionEngine.EngineResult.Accepted)
        assertTrue(engD.applyEnvelope(pD, host, GameTransport.NEARBY_BLE, voteHost) is GameSessionEngine.EngineResult.Buffered)
        assertTrue(engD.applyEnvelope(pD, host, GameTransport.NEARBY_BLE, revealEnv) is GameSessionEngine.EngineResult.Buffered)
        assertTrue(engD.applyEnvelope(pD, pD, GameTransport.NEARBY_BLE, clueD) is GameSessionEngine.EngineResult.Accepted)
        assertTrue(engD.applyEnvelope(pD, pD, GameTransport.NEARBY_BLE, voteD) is GameSessionEngine.EngineResult.Accepted)
        val dRevealed = (engD.applyEnvelope(pD, pB, GameTransport.NEARBY_BLE, voteB) as GameSessionEngine.EngineResult.Accepted).session

        val finalState = ImpostorEngine.decodeState(dRevealed.stateJson)!!
        assertEquals(ImpostorPhase.REVEALED, finalState.phase)
        assertTrue(finalState.reveal?.verifiedDeal == true)
    }

    @Test
    fun threePhoneLudoBuffersCrossSenderRevealAndNextCommitAndResignAdvancesEpoch() {
        val engA = newEngine()
        val (lobbyRes, lobbyEnv) = engA.createLobby(host, GameKind.LUDO, GameTransport.CIRCLE, channelId = circleId)
        assertTrue(lobbyRes is GameSessionEngine.EngineResult.Accepted)
        val sid = lobbyEnv!!.sessionId

        val joinC = GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 0L, op = GameOp.JOIN)
        val joinB = GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 0L, op = GameOp.JOIN)
        assertTrue(engA.applyEnvelope(host, pC, GameTransport.CIRCLE, joinC, circleId) is GameSessionEngine.EngineResult.Accepted)
        val lobby = (engA.applyEnvelope(host, pB, GameTransport.CIRCLE, joinB, circleId) as GameSessionEngine.EngineResult.Accepted).session
        assertEquals(listOf(host, pB, pC), lobby.players)

        val startEnv = GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 1L, op = GameOp.START, payload = GameSessionEngine.buildStartPayload(lobby.players))
        assertTrue(engA.applyEnvelope(host, host, GameTransport.CIRCLE, startEnv, circleId) is GameSessionEngine.EngineResult.Accepted)

        val nH = "a".repeat(64)
        val nB = "b".repeat(64)
        val nC = "c".repeat(64)
        val cH = GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 2L, op = GameOp.COMMIT, payload = mapOf("hash" to CommitRevealRng.computeCommitment(nH, sid, 0L, host), "round" to "0"))
        val cB = GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 1L, op = GameOp.COMMIT, payload = mapOf("hash" to CommitRevealRng.computeCommitment(nB, sid, 0L, pB), "round" to "0"))
        val cC = GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 1L, op = GameOp.COMMIT, payload = mapOf("hash" to CommitRevealRng.computeCommitment(nC, sid, 0L, pC), "round" to "0"))
        val rB = GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 2L, op = GameOp.REVEAL, payload = mapOf("nonce" to nB, "round" to "0"))
        val rH = GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 3L, op = GameOp.REVEAL, payload = mapOf("nonce" to nH, "round" to "0"))
        val rC = GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 2L, op = GameOp.REVEAL, payload = mapOf("nonce" to nC, "round" to "0"))

        assertTrue(engA.applyEnvelope(host, host, GameTransport.CIRCLE, cH, circleId) is GameSessionEngine.EngineResult.Accepted)
        assertTrue(engA.applyEnvelope(host, pB, GameTransport.CIRCLE, cB, circleId) is GameSessionEngine.EngineResult.Accepted)
        assertTrue(engA.applyEnvelope(host, pB, GameTransport.CIRCLE, rB, circleId) is GameSessionEngine.EngineResult.Buffered)
        val afterCC = (engA.applyEnvelope(host, pC, GameTransport.CIRCLE, cC, circleId) as GameSessionEngine.EngineResult.Accepted).session
        assertEquals(setOf(pB), afterCC.commitRound?.reveals?.keys)
        assertTrue(engA.applyEnvelope(host, host, GameTransport.CIRCLE, rH, circleId) is GameSessionEngine.EngineResult.Accepted)
        val ready = (engA.applyEnvelope(host, pC, GameTransport.CIRCLE, rC, circleId) as GameSessionEngine.EngineResult.Accepted).session
        assertNotNull(LudoEngine.currentDice(ready))

        val nB1 = "d".repeat(64)
        val cB1 = GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 3L, op = GameOp.COMMIT, payload = mapOf("hash" to CommitRevealRng.computeCommitment(nB1, sid, 1L, pB), "round" to "1"))
        assertTrue(engA.applyEnvelope(host, pB, GameTransport.CIRCLE, cB1, circleId) is GameSessionEngine.EngineResult.Buffered)
        assertEquals(0L, engA.getSession(host, sid)?.commitRound?.roundSeq)

        val resignC = GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 3L, op = GameOp.RESIGN)
        val afterResign = (engA.applyEnvelope(host, pC, GameTransport.CIRCLE, resignC, circleId) as GameSessionEngine.EngineResult.Accepted).session
        val resignState = LudoEngine.stateForSession(afterResign)!!
        assertEquals(1L, resignState.rollSeq)
        assertEquals(1L, afterResign.commitRound?.roundSeq)
        assertTrue(pB in afterResign.commitRound!!.commitments)
    }

    @Test
    fun wild8sValidatesDelayedDrawCardsAfterSubsequentDrawGrant() {
        val eng = newEngine()
        val (lobbyRes, lobbyEnv) = eng.createLobby(host, GameKind.WILD_8S, GameTransport.CIRCLE, channelId = circleId)
        assertTrue(lobbyRes is GameSessionEngine.EngineResult.Accepted)
        val sid = lobbyEnv!!.sessionId

        assertTrue(eng.applyEnvelope(host, pC, GameTransport.CIRCLE, GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 0L, op = GameOp.JOIN), circleId) is GameSessionEngine.EngineResult.Accepted)
        val lobby = (eng.applyEnvelope(host, pB, GameTransport.CIRCLE, GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 0L, op = GameOp.JOIN), circleId) as GameSessionEngine.EngineResult.Accepted).session
        assertEquals(listOf(host, pB, pC), lobby.players)

        val started = (eng.applyEnvelope(host, host, GameTransport.CIRCLE, GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 1L, op = GameOp.START, payload = GameSessionEngine.buildStartPayload(lobby.players)), circleId) as GameSessionEngine.EngineResult.Accepted).session
        val deal = Wild8sEngine.prepareDeal(started, round = 1, commitSeq = 2L)!!
        var session = (eng.applyEnvelope(host, host, GameTransport.CIRCLE, deal.commitEnvelope, circleId) as GameSessionEngine.EngineResult.Accepted).session
        var hostDeck = deal.hostDeck

        session = (eng.applyEnvelope(host, host, GameTransport.CIRCLE, GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 3L, op = GameOp.MOVE, payload = mapOf("kind" to Wild8sProtocol.KIND_DRAW_REQ, "round" to "1")), circleId) as GameSessionEngine.EngineResult.Accepted).session
        val grant1 = Wild8sEngine.prepareDrawGrant(session, Wild8sEngine.decodeState(session.stateJson)!!, hostDeck, grantSeq = 4L)!!
        session = (eng.applyEnvelope(host, host, GameTransport.CIRCLE, grant1.grantEnvelope, circleId) as GameSessionEngine.EngineResult.Accepted).session
        hostDeck = grant1.nextHostDeck

        session = (eng.applyEnvelope(host, pB, GameTransport.CIRCLE, GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 1L, op = GameOp.MOVE, payload = mapOf("kind" to Wild8sProtocol.KIND_DRAW_REQ, "round" to "1")), circleId) as GameSessionEngine.EngineResult.Accepted).session
        val grant2 = Wild8sEngine.prepareDrawGrant(session, Wild8sEngine.decodeState(session.stateJson)!!, hostDeck, grantSeq = 5L)!!
        session = (eng.applyEnvelope(host, host, GameTransport.CIRCLE, grant2.grantEnvelope, circleId) as GameSessionEngine.EngineResult.Accepted).session
        hostDeck = grant2.nextHostDeck

        session = (eng.applyEnvelope(host, pC, GameTransport.CIRCLE, GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 1L, op = GameOp.MOVE, payload = mapOf("kind" to Wild8sProtocol.KIND_DRAW_REQ, "round" to "1")), circleId) as GameSessionEngine.EngineResult.Accepted).session
        val grant3 = Wild8sEngine.prepareDrawGrant(session, Wild8sEngine.decodeState(session.stateJson)!!, hostDeck, grantSeq = 6L)!!
        session = (eng.applyEnvelope(host, host, GameTransport.CIRCLE, grant3.grantEnvelope, circleId) as GameSessionEngine.EngineResult.Accepted).session

        val (parsed, err) = Wild8sEngine.validatePrivateDraw(
            ownerPubkey = pB,
            senderPubkey = host,
            incomingTransport = GameTransport.DIRECT_MESSAGE,
            session = session,
            envelope = grant2.privateDrawEnvelope!!
        )
        assertNull("Expected delayed draw_cards to validate, got: $err", err)
        assertNotNull(parsed)
        assertEquals(2, parsed!!.drawSeq)
    }

    @Test
    fun wild8sTwoPlayerBotMutatesStateOnConsecutiveActionTurns() {
        var state = Wild8sBot.newGame(botCount = 1, round = 1, random = kotlin.random.Random(42L))
        var botTurnsSeen = 0
        var guard = 0
        while (!state.isRoundOver && guard++ < 60) {
            if (state.isHumanTurn) {
                val top = Wild8sCard.fromId(state.topCardId)!!
                val playable = state.humanPlayer.hand.firstOrNull { id ->
                    Wild8sCard.fromId(id)?.canPlayOn(top, state.activeColor) == true
                }
                state = if (playable != null) {
                    val card = Wild8sCard.fromId(playable)!!
                    Wild8sBot.humanPlayCard(state, playable, if (card.kind.isWild) Wild8sColor.RED else null, false, random = kotlin.random.Random(42L))
                } else {
                    Wild8sBot.humanDraw(state)
                }
            } else {
                val before = state
                state = Wild8sBot.stepBotTurn(before)
                assertNotEquals("Bot step must produce a new state so LaunchedEffect(botState) re-triggers", before, state)
                botTurnsSeen++
            }
        }
        assertTrue(botTurnsSeen > 0)
    }

    @Test
    fun pool8FollowUsesImpactHeadingNotPreBounceLaunchDirection() {
        val balls = MutableList(Pool8Constants.BALL_COUNT) { id ->
            when (id) {
                0 -> PoolBall(id = 0, xFp = 400_000L, yFp = 120_000L, pocketed = false)
                1 -> PoolBall(id = 1, xFp = 724_000L, yFp = 260_000L, pocketed = false)
                else -> PoolBall(id = id, xFp = 1_500_000L, yFp = 500_000L, pocketed = true)
            }
        }
        val followShot = PoolShotVector(
            angleFp = 3_150_000L,
            powerFp = 8_000L,
            spinXFp = 0L,
            spinYFp = Pool8Constants.MAX_SPIN_FP
        )
        val noSpinShot = followShot.copy(spinYFp = 0L)

        val resFollow = Pool8Physics.simulateShot(balls, followShot)
        val resNeutral = Pool8Physics.simulateShot(balls, noSpinShot)
        assertEquals(1, resFollow.firstHitBallId)
        assertEquals(1, resNeutral.firstHitBallId)

        val cueFollowY = resFollow.finalBalls[0].yFp
        val cueNeutralY = resNeutral.finalBalls[0].yFp
        assertTrue(
            "Expected post-bounce follow to carry cue further downward (followY=$cueFollowY > neutralY=$cueNeutralY)",
            cueFollowY > cueNeutralY
        )
    }
}
