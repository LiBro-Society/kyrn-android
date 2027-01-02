package app.kyrn.play.pool

import app.kyrn.play.core.GameEnvelope
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameOp
import app.kyrn.play.core.GameSessionEngine
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameTransport
import app.kyrn.play.core.GameWireCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Pool8RulesAndEngineTest {
    private val p0 = "a".repeat(64)
    private val p1 = "b".repeat(64)
    private val stranger = "c".repeat(64)

    @Test
    fun scratchOnBreakGivesOpponentBallInHandBehindHeadString() {
        val state = Pool8Rules.initialState()
        val angle = Pool8Physics.atan2Fp(0L - 500_000L, 0L - 500_000L)
        val outcome = Pool8Rules.applyShot(state, PoolShotVector(angleFp = angle, powerFp = 9_000L))
        assertNull(outcome.rejectedReason)
        assertEquals(PoolFoulReason.SCRATCH, outcome.foul)
        assertFalse(outcome.nextState.isBreakShot)
        assertTrue(outcome.nextState.ballInHand)
        assertTrue(outcome.nextState.ballInHandBehindHeadString)
        assertEquals(1, outcome.nextState.activePlayerIndex)
        assertFalse(outcome.nextState.cueBall().pocketed)
    }

    @Test
    fun openTableAssignsGroupOnFirstLegalPocketAndKeepsTurn() {
        val balls = clearTableWith(
            PoolBall(0, 1_500_000L, 500_000L),
            PoolBall(2, 1_750_000L, 250_000L),
            PoolBall(8, 500_000L, 500_000L),
            PoolBall(10, 500_000L, 200_000L)
        )
        val state = makeState(balls = balls, isBreak = false, p0Group = null, p1Group = null, active = 0)
        val angle = Pool8Physics.atan2Fp(250_000L - 500_000L, 1_750_000L - 1_500_000L)
        val out = Pool8Rules.applyShot(state, PoolShotVector(angleFp = angle, powerFp = 7_500L))
        assertNull(out.foul)
        assertEquals(BallGroup.SOLIDS, out.nextState.player0Group)
        assertEquals(BallGroup.STRIPES, out.nextState.player1Group)
        assertEquals(0, out.nextState.activePlayerIndex)
    }

    @Test
    fun wrongFirstHitAndNoRailAreFouls() {
        val balls = clearTableWith(
            PoolBall(0, 600_000L, 500_000L),
            PoolBall(1, 300_000L, 500_000L),
            PoolBall(9, 900_000L, 500_000L),
            PoolBall(8, 1_400_000L, 500_000L)
        )
        val state = makeState(balls = balls, isBreak = false, p0Group = BallGroup.SOLIDS, p1Group = BallGroup.STRIPES, active = 0)

        val wrongHit = Pool8Rules.applyShot(state, PoolShotVector(angleFp = 0L, powerFp = 4_000L))
        assertEquals(PoolFoulReason.WRONG_BALL_FIRST, wrongHit.foul)
        assertTrue(wrongHit.nextState.ballInHand)
        assertEquals(1, wrongHit.nextState.activePlayerIndex)

        val noRail = Pool8Rules.applyShot(state, PoolShotVector(angleFp = 1_800_000L, powerFp = 2_200L))
        assertEquals(PoolFoulReason.NO_RAIL, noRail.foul)
        assertTrue(noRail.nextState.ballInHand)
        assertEquals(1, noRail.nextState.activePlayerIndex)
    }

    @Test
    fun earlyEightBallIsLoss() {
        val balls = clearTableWith(
            PoolBall(0, 1_500_000L, 500_000L),
            PoolBall(8, 1_750_000L, 250_000L),
            PoolBall(1, 300_000L, 300_000L),
            PoolBall(9, 300_000L, 700_000L)
        )
        val state = makeState(balls = balls, isBreak = false, p0Group = BallGroup.SOLIDS, p1Group = BallGroup.STRIPES, active = 0)
        val angle = Pool8Physics.atan2Fp(250_000L - 500_000L, 1_750_000L - 1_500_000L)
        val out = Pool8Rules.applyShot(state, PoolShotVector(angleFp = angle, powerFp = 7_500L))
        assertEquals(PoolPhase.FINISHED, out.nextState.phase)
        assertEquals(1, out.nextState.winnerIndex)
        assertEquals(PoolWinReason.EARLY_8BALL, out.nextState.winReason)
    }

    @Test
    fun legalEightBallRespectsCalledPocket() {
        val balls = clearTableWith(
            PoolBall(0, 1_500_000L, 500_000L),
            PoolBall(8, 1_750_000L, 250_000L),
            PoolBall(9, 300_000L, 700_000L)
        )
        val state = makeState(balls = balls, isBreak = false, p0Group = BallGroup.SOLIDS, p1Group = BallGroup.STRIPES, active = 0)
        val angle = Pool8Physics.atan2Fp(250_000L - 500_000L, 1_750_000L - 1_500_000L)

        val win = Pool8Rules.applyShot(state, PoolShotVector(angleFp = angle, powerFp = 8_000L, calledPocket = 2))
        assertEquals(PoolPhase.FINISHED, win.nextState.phase)
        assertEquals(0, win.nextState.winnerIndex)
        assertEquals(PoolWinReason.POCKETED_8BALL, win.nextState.winReason)

        val wrongPocket = Pool8Rules.applyShot(state, PoolShotVector(angleFp = angle, powerFp = 8_000L, calledPocket = 0))
        assertEquals(PoolPhase.FINISHED, wrongPocket.nextState.phase)
        assertEquals(1, wrongPocket.nextState.winnerIndex)
        assertEquals(PoolWinReason.WRONG_POCKET_8BALL, wrongPocket.nextState.winReason)

        val missingPocket = Pool8Rules.applyShot(state, PoolShotVector(angleFp = angle, powerFp = 8_000L, calledPocket = null))
        assertNotNull(missingPocket.rejectedReason)
        assertEquals(PoolPhase.PLAYING, missingPocket.nextState.phase)
    }

    @Test
    fun engineValidatesTurnReplayAndStateHashInsideGameSessionEngine() {
        val engine = GameSessionEngine(
            store = null,
            clockSec = { 1_000L },
            initialValidators = mapOf(GameKind.POOL_8 to Pool8Engine())
        )
        val (lobbyRes, _) = engine.createLobby(
            ownerPubkeyHex = p0,
            game = GameKind.POOL_8,
            transport = GameTransport.NEARBY_BLE
        )
        val sid = (lobbyRes as GameSessionEngine.EngineResult.Accepted).session.sessionId
        assertTrue(engine.applyEnvelope(p0, p1, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 0L, op = GameOp.JOIN)) is GameSessionEngine.EngineResult.Accepted)
        assertTrue(
            engine.applyEnvelope(
                p0, p0, GameTransport.NEARBY_BLE,
                GameEnvelope(
                    game = GameKind.POOL_8, sessionId = sid, seq = 1L, op = GameOp.START,
                    payload = GameSessionEngine.buildStartPayload(listOf(p0, p1))
                )
            ) is GameSessionEngine.EngineResult.Accepted
        )

        val shot = PoolShotVector(angleFp = 0L, powerFp = Pool8Constants.MAX_POWER_FP)
        val breakOut = Pool8Rules.applyShot(Pool8Rules.initialState(), shot)
        val payload = Pool8Engine.encodeShotPayload(shot, breakOut.nextState.stateHash)

        assertTrue(
            engine.applyEnvelope(p0, stranger, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 0L, op = GameOp.MOVE, payload = payload))
                is GameSessionEngine.EngineResult.Rejected
        )

        assertTrue(
            engine.applyEnvelope(p0, p1, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 1L, op = GameOp.MOVE, payload = payload))
                is GameSessionEngine.EngineResult.Rejected
        )

        val badPayload = payload + ("h" to "0".repeat(16))
        assertTrue(
            engine.applyEnvelope(p0, p0, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 2L, op = GameOp.MOVE, payload = badPayload))
                is GameSessionEngine.EngineResult.Rejected
        )

        val validEnv = GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 2L, op = GameOp.MOVE, payload = payload)
        val wire = GameWireCodec.encode(validEnv)
        val decodedEnv = GameWireCodec.decodeStrict(wire)
        assertNotNull(decodedEnv)
        val accepted = engine.applyEnvelope(p0, p0, GameTransport.NEARBY_BLE, decodedEnv!!)
        assertTrue(accepted is GameSessionEngine.EngineResult.Accepted)

        assertTrue(
            engine.applyEnvelope(p0, p0, GameTransport.NEARBY_BLE, decodedEnv)
                is GameSessionEngine.EngineResult.Rejected
        )

        val storedState = Pool8Engine.decodeState((accepted as GameSessionEngine.EngineResult.Accepted).session.stateJson)
        assertNotNull(storedState)
        assertEquals(breakOut.nextState.stateHash, storedState!!.stateHash)
    }

    @Test
    fun botProducesValidInBoundsShotsAcrossAllPhases() {
        var state = Pool8Rules.initialState()
        val breakShot = Pool8Bot.chooseShot(state, seed = 42L)
        assertTrue(breakShot.isWithinBounds())
        val afterBreak = Pool8Rules.applyShot(state, breakShot)
        assertNull(afterBreak.rejectedReason)
        state = afterBreak.nextState

        repeat(6) { idx ->
            if (state.phase != PoolPhase.PLAYING) return@repeat
            val botShot = Pool8Bot.chooseShot(state, seed = 100L + idx)
            assertTrue(botShot.isWithinBounds())
            val out = Pool8Rules.applyShot(state, botShot)
            assertNull("Rejected on turn $idx: ${out.rejectedReason}", out.rejectedReason)
            state = out.nextState
        }

        val eightOnly = makeState(
            balls = clearTableWith(
                PoolBall(0, 1_500_000L, 500_000L),
                PoolBall(8, 1_750_000L, 250_000L),
                PoolBall(9, 300_000L, 700_000L)
            ),
            isBreak = false,
            p0Group = BallGroup.SOLIDS,
            p1Group = BallGroup.STRIPES,
            active = 0
        )
        val eightShot = Pool8Bot.chooseShot(eightOnly, seed = 7L)
        assertTrue(eightShot.isWithinBounds())
        assertNotNull(eightShot.calledPocket)
        assertTrue(eightShot.calledPocket!! in 0..5)
    }

    @Test
    fun frameCacheEnforcesTwoAccountIsolationBleClearAndWipe() {
        Pool8Controller.clearFrames()
        val sidBle = "%032x".format(11)
        val sidDm = "%032x".format(12)
        val frames = listOf(LongArray(32))

        Pool8Controller.publishFrames(p0, sidBle, "1111111111111111", frames)
        Pool8Controller.publishFrames(p0, sidDm, "2222222222222222", frames)
        Pool8Controller.publishFrames(p1, sidDm, "3333333333333333", frames)

        val keyA0 = Pool8Controller.flowKey(p0, sidBle)
        val keyA1 = Pool8Controller.flowKey(p0, sidDm)
        val keyB1 = Pool8Controller.flowKey(p1, sidDm)
        assertNotNull(Pool8Controller.framesBySession.value[keyA0])
        assertNotNull(Pool8Controller.framesBySession.value[keyA1])
        assertNotNull(Pool8Controller.framesBySession.value[keyB1])

        Pool8Controller.clearBleRooms(setOf(sidBle))
        assertNull(Pool8Controller.framesBySession.value[keyA0])
        assertNotNull(Pool8Controller.framesBySession.value[keyA1])
        assertNotNull(Pool8Controller.framesBySession.value[keyB1])

        Pool8Controller.clearOtherOwners(p1)
        assertNull(Pool8Controller.framesBySession.value[keyA1])
        assertNotNull(Pool8Controller.framesBySession.value[keyB1])

        Pool8Controller.clearFrames()
        assertTrue(Pool8Controller.framesBySession.value.isEmpty())
    }

    private fun clearTableWith(vararg active: PoolBall): List<PoolBall> {
        val map = active.associateBy { it.id }
        return (0 until Pool8Constants.BALL_COUNT).map { id ->
            map[id] ?: PoolBall(id = id, xFp = 0L, yFp = 0L, pocketed = true)
        }
    }

    private fun makeState(
        balls: List<PoolBall>,
        isBreak: Boolean,
        p0Group: BallGroup?,
        p1Group: BallGroup?,
        active: Int,
        ballInHand: Boolean = false,
        behindHeadString: Boolean = false
    ): PoolTableState {
        val base = PoolTableState(
            balls = balls,
            shotNumber = if (isBreak) 0 else 1,
            isBreakShot = isBreak,
            ballInHand = ballInHand,
            ballInHandBehindHeadString = behindHeadString,
            player0Group = p0Group,
            player1Group = p1Group,
            activePlayerIndex = active,
            winnerIndex = null,
            winReason = null,
            lastFoul = null,
            stateHash = ""
        )
        return base.copy(stateHash = Pool8Physics.computeStateHash(base))
    }
}
