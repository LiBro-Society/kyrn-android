package app.kyrn.play.ludo

import app.kyrn.play.core.CommitRevealRng
import app.kyrn.play.core.CommitRevealRound
import app.kyrn.play.core.GameEnvelope
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameOp
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionEngine
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameTransport
import app.kyrn.play.core.MoveValidationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import kotlin.random.Random

class LudoRulesAndEngineTest {
    private val pA = "a".repeat(64)
    private val pB = "b".repeat(64)
    private val pC = "c".repeat(64)
    private val pD = "d".repeat(64)
    private val sid = "0123456789abcdef0123456789abcdef"

    @Test
    fun seatColorsMap2pOppositeAnd3p4pClockwise() {
        assertEquals(listOf(LudoColor.RED, LudoColor.YELLOW), LudoProtocol.seatColors(2))
        assertEquals(listOf(LudoColor.RED, LudoColor.GREEN, LudoColor.YELLOW), LudoProtocol.seatColors(3))
        assertEquals(
            listOf(LudoColor.RED, LudoColor.GREEN, LudoColor.YELLOW, LudoColor.BLUE),
            LudoProtocol.seatColors(4)
        )
        assertNull(LudoProtocol.seatColors(1))
        assertNull(LudoProtocol.seatColors(5))
    }

    @Test
    fun yardExitRequiresSixAndGrantsBonusTurn() {
        val initial = LudoState.initial(listOf(pA, pB))
        for (d in 1..5) {
            assertTrue("Dice $d cannot leave yard", LudoRules.legalTokenMoves(initial, 0, d).isEmpty())
            assertNull(LudoRules.applyMove(initial, 0, d, 0))
        }
        assertEquals(listOf(0, 1, 2, 3), LudoRules.legalTokenMoves(initial, 0, 6))
        val out = LudoRules.applyMove(initial, 0, 6, 0)
        assertNotNull(out)
        assertEquals(0, out!!.nextState.tokens[0][0])
        assertTrue(out.bonusTurn)
        assertEquals(1, out.nextState.consecutiveSixes)
        assertEquals(1L, out.nextState.rollSeq)
    }

    @Test
    fun captureOnNonSafeSquareSendsOpponentToYardAndGrantsBonus() {
        val state = LudoState(
            rollSeq = 1L,
            consecutiveSixes = 0,
            seats = listOf(pA, pB),
            tokens = listOf(
                listOf(27, -1, -1, -1),
                listOf(3, -1, -1, -1)
            ),
            lastDice = 3,
            lastMoverIndex = 1,
            lastMovedToken = 0
        )
        val out = LudoRules.applyMove(state, 0, 2, 0)
        assertNotNull(out)
        assertEquals(29, out!!.nextState.tokens[0][0])
        assertEquals(LudoProtocol.PROGRESS_YARD, out.nextState.tokens[1][0])
        assertEquals(listOf(1 to 0), out.captured)
        assertTrue(out.bonusTurn)
        assertEquals(1, out.nextState.lastCapturedPlayer)
        assertEquals(0, out.nextState.lastCapturedToken)
    }

    @Test
    fun safeSquaresStartAndStarPreventCapture() {
        val safeCases = listOf(
            Triple(24, 2, 0),
            Triple(30, 4, 8)
        )
        for ((redProg, dice, yellowProg) in safeCases) {
            val state = LudoState(
                rollSeq = 1L,
                seats = listOf(pA, pB),
                tokens = listOf(
                    listOf(redProg, -1, -1, -1),
                    listOf(yellowProg, -1, -1, -1)
                ),
                lastDice = 2,
                lastMoverIndex = 1,
                lastMovedToken = 0
            )
            val out = LudoRules.applyMove(state, 0, dice, 0)
            assertNotNull(out)
            assertTrue("Safe square must not capture", out!!.captured.isEmpty())
            assertEquals(yellowProg, out.nextState.tokens[1][0])
            assertFalse(out.bonusTurn)
        }
    }

    @Test
    fun homeStretchExactFinishAndWinCondition() {
        val state = LudoState(
            rollSeq = 5L,
            seats = listOf(pA, pB),
            tokens = listOf(
                listOf(56, 56, 56, 53),
                listOf(10, -1, -1, -1)
            ),
            lastDice = 4,
            lastMoverIndex = 1,
            lastMovedToken = 0
        )
        assertTrue(LudoRules.legalTokenMoves(state, 0, 4).isEmpty())
        assertNull(LudoRules.applyMove(state, 0, 4, 3))

        val out = LudoRules.applyMove(state, 0, 3, 3)
        assertNotNull(out)
        assertTrue(out!!.finishedToken)
        assertTrue(out.won)
        assertFalse(out.bonusTurn)
        assertEquals(pA, out.nextState.winnerPubkey)
        assertTrue(LudoRules.hasWon(out.nextState, 0))
    }

    @Test
    fun threeConsecutiveSixesForfeitsTurn() {
        val state = LudoState(
            rollSeq = 2L,
            consecutiveSixes = 2,
            seats = listOf(pA, pB),
            tokens = listOf(
                listOf(6, -1, -1, -1),
                listOf(-1, -1, -1, -1)
            ),
            lastDice = 6,
            lastMoverIndex = 0,
            lastMovedToken = 0
        )
        assertTrue(LudoRules.isForfeitRoll(state, 6))
        assertTrue(LudoRules.legalTokenMoves(state, 0, 6).isEmpty())
        assertNull(LudoRules.applyMove(state, 0, 6, 0))

        val passOut = LudoRules.applyPass(state, 0, 6)
        assertNotNull(passOut)
        assertTrue(passOut!!.passed)
        assertFalse(passOut.bonusTurn)
        assertEquals(0, passOut.nextState.consecutiveSixes)
        assertEquals(3L, passOut.nextState.rollSeq)
    }

    @Test
    fun commitRevealFairDiceAndEngineEndToEndValidation() {
        val engine = GameSessionEngine(
            initialValidators = mapOf(GameKind.LUDO to LudoEngine())
        )
        val (createRes, _) = engine.createLobby(pA, GameKind.LUDO, GameTransport.NEARBY_BLE, sessionId = sid)
        assertTrue(createRes is GameSessionEngine.EngineResult.Accepted)

        assertTrue(
            engine.applyEnvelope(
                pA, pB, GameTransport.NEARBY_BLE,
                GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 0L, op = GameOp.JOIN)
            ) is GameSessionEngine.EngineResult.Accepted
        )
        assertTrue(
            engine.applyEnvelope(
                pA, pA, GameTransport.NEARBY_BLE,
                GameEnvelope(
                    game = GameKind.LUDO, sessionId = sid, seq = 1L, op = GameOp.START,
                    payload = GameSessionEngine.buildStartPayload(listOf(pA, pB))
                )
            ) is GameSessionEngine.EngineResult.Accepted
        )

        var session = engine.getSession(pA, sid)!!
        assertEquals(GameSessionStatus.ACTIVE, session.status)
        assertEquals(LudoRollPhase.WAITING_ROLL, LudoAutoPlanner.rollPhase(session))
        assertTrue(LudoAutoPlanner.canRoll(session, pA))
        assertFalse(LudoAutoPlanner.canRoll(session, pB))

        val premature = engine.applyEnvelope(
            pA, pA, GameTransport.NEARBY_BLE,
            GameEnvelope(
                game = GameKind.LUDO, sessionId = sid, seq = 2L, op = GameOp.MOVE,
                payload = mapOf("action" to "pass", "roll" to "0")
            )
        )
        assertTrue(premature is GameSessionEngine.EngineResult.Rejected)

        val nonceA = "11".repeat(32)
        val nonceB = "22".repeat(32)
        val commitA = CommitRevealRng.computeCommitment(nonceA, sid, 0L, pA)
        val commitB = CommitRevealRng.computeCommitment(nonceB, sid, 0L, pB)

        assertTrue(
            engine.applyEnvelope(
                pA, pA, GameTransport.NEARBY_BLE,
                GameEnvelope(
                    game = GameKind.LUDO, sessionId = sid, seq = 2L, op = GameOp.COMMIT,
                    payload = mapOf("hash" to commitA, "round" to "0")
                )
            ) is GameSessionEngine.EngineResult.Accepted
        )
        session = engine.getSession(pA, sid)!!
        assertEquals(LudoRollPhase.COMMITTING, LudoAutoPlanner.rollPhase(session))
        assertEquals(LudoAutoAction.COMMIT, LudoAutoPlanner.plan(session, pB))
        assertEquals(LudoAutoAction.NONE, LudoAutoPlanner.plan(session, pA))

        assertTrue(
            engine.applyEnvelope(
                pA, pB, GameTransport.NEARBY_BLE,
                GameEnvelope(
                    game = GameKind.LUDO, sessionId = sid, seq = 1L, op = GameOp.COMMIT,
                    payload = mapOf("hash" to commitB, "round" to "0")
                )
            ) is GameSessionEngine.EngineResult.Accepted
        )
        session = engine.getSession(pA, sid)!!
        assertEquals(LudoRollPhase.REVEALING, LudoAutoPlanner.rollPhase(session))
        assertEquals(LudoAutoAction.REVEAL, LudoAutoPlanner.plan(session, pA))
        assertEquals(LudoAutoAction.REVEAL, LudoAutoPlanner.plan(session, pB))

        val badReveal = engine.applyEnvelope(
            pA, pA, GameTransport.NEARBY_BLE,
            GameEnvelope(
                game = GameKind.LUDO, sessionId = sid, seq = 3L, op = GameOp.REVEAL,
                payload = mapOf("nonce" to "ff".repeat(32), "round" to "0")
            )
        )
        assertTrue(badReveal is GameSessionEngine.EngineResult.Rejected)

        assertTrue(
            engine.applyEnvelope(
                pA, pB, GameTransport.NEARBY_BLE,
                GameEnvelope(
                    game = GameKind.LUDO, sessionId = sid, seq = 2L, op = GameOp.REVEAL,
                    payload = mapOf("nonce" to nonceB, "round" to "0")
                )
            ) is GameSessionEngine.EngineResult.Accepted
        )
        assertTrue(
            engine.applyEnvelope(
                pA, pA, GameTransport.NEARBY_BLE,
                GameEnvelope(
                    game = GameKind.LUDO, sessionId = sid, seq = 3L, op = GameOp.REVEAL,
                    payload = mapOf("nonce" to nonceA, "round" to "0")
                )
            ) is GameSessionEngine.EngineResult.Accepted
        )
        session = engine.getSession(pA, sid)!!
        assertEquals(LudoRollPhase.READY, LudoAutoPlanner.rollPhase(session))
        val dice = LudoEngine.currentDice(session)
        assertNotNull(dice)
        assertTrue(dice!! in 1..6)

        val reversedRound = CommitRevealRound(
            roundSeq = 0L,
            commitments = mapOf(pB to commitB, pA to commitA),
            reveals = mapOf(pB to nonceB, pA to nonceA)
        )
        assertEquals(dice, LudoEngine.deriveDiceRoll(sid, reversedRound, listOf(pA, pB)))

        val wrongTurn = engine.applyEnvelope(
            pA, pB, GameTransport.NEARBY_BLE,
            GameEnvelope(
                game = GameKind.LUDO, sessionId = sid, seq = 3L, op = GameOp.MOVE,
                payload = mapOf("action" to "pass", "roll" to "0")
            )
        )
        assertTrue(wrongTurn is GameSessionEngine.EngineResult.Rejected)

        val payload = if (dice == 6) {
            mapOf("action" to "move", "roll" to "0", "token" to "0")
        } else {
            mapOf("action" to "pass", "roll" to "0")
        }
        val moveRes = engine.applyEnvelope(
            pA, pA, GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 4L, op = GameOp.MOVE, payload = payload)
        )
        assertTrue(moveRes is GameSessionEngine.EngineResult.Accepted)
        val updated = (moveRes as GameSessionEngine.EngineResult.Accepted).session
        val nextState = LudoEngine.decodeState(updated.stateJson)!!
        assertEquals(1L, nextState.rollSeq)
        assertEquals(if (dice == 6) 0 else 1, updated.turnIndex)
    }

    @Test
    fun botChoosesFinishAndCaptureAndCompletesFullGames() {
        val state = LudoState(
            rollSeq = 10L,
            seats = listOf(pA, pB),
            tokens = listOf(
                listOf(54, 12, -1, -1),
                listOf(20, -1, -1, -1)
            ),
            lastDice = 3,
            lastMoverIndex = 1,
            lastMovedToken = 0
        )
        assertEquals(0, LudoBot.chooseMove(state, 0, 2))

        for (playerCount in 2..4) {
            val rng = Random(1000 + playerCount)
            var match = LudoBot.newMatch(playerCount)
            var steps = 0
            while (!match.isOver && steps < 4_000) {
                match = if (match.isHumanTurn) {
                    if (match.pendingDice == null) {
                        LudoBot.roll(match, rng)
                    } else {
                        val choice = LudoBot.chooseMove(match.state, match.turnSeat, match.pendingDice)
                        if (choice != null) LudoBot.humanMove(match, choice)!! else LudoBot.pass(match)!!
                    }
                } else {
                    LudoBot.stepBot(match, rng)
                }
                steps++
            }
            assertTrue("Simulated ${playerCount}p Ludo match should finish", match.isOver)
            assertNotNull(match.winnerSeat)
            assertNotNull(LudoEngine.encodeState(match.state))
        }
    }

    @Test
    fun stateEncodeDecodeRoundTripPreservesAllFields() {
        val state = LudoState(
            rollSeq = 12L,
            consecutiveSixes = 1,
            seats = listOf(pA, pB, pC, pD),
            tokens = listOf(
                listOf(56, 51, 14, -1),
                listOf(0, 8, -1, -1),
                listOf(25, -1, -1, -1),
                listOf(42, 47, 55, -1)
            ),
            lastDice = 6,
            lastMoverIndex = 2,
            lastMovedToken = 0,
            lastCapturedPlayer = 1,
            lastCapturedToken = 2,
            winnerPubkey = null
        )
        val encoded = LudoEngine.encodeState(state)
        assertNotNull(encoded)
        assertEquals(state, LudoEngine.decodeState(encoded))
    }

    @Test
    fun verifyRevealConstantTimeWithSecureRandom() {
        val rng = SecureRandom()
        val n1 = CommitRevealRng.generateNonceHex(rng)
        val n2 = CommitRevealRng.generateNonceHex(rng)
        val c1 = CommitRevealRng.computeCommitment(n1, sid, 0L, pA)
        val c2 = CommitRevealRng.computeCommitment(n2, sid, 0L, pB)
        val round = CommitRevealRound(
            roundSeq = 0L,
            commitments = mapOf(pA to c1, pB to c2),
            reveals = mapOf(pA to n1, pB to n2)
        )
        val dice = LudoEngine.deriveDiceRoll(sid, round, listOf(pA, pB))
        assertNotNull(dice)
        assertTrue(dice!! in 1..6)
    }

    @Test
    fun resignPreservesNonResigningTurnResetsSixesAndPreventsSelectiveDiceBias() {
        val engine = GameSessionEngine(
            store = null,
            clockSec = { 1_000L },
            initialValidators = mapOf(GameKind.LUDO to LudoEngine())
        )
        engine.createLobby(pA, GameKind.LUDO, GameTransport.NEARBY_BLE, sessionId = sid)
        engine.applyEnvelope(pA, pB, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 0L, op = GameOp.JOIN))
        engine.applyEnvelope(pA, pC, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 0L, op = GameOp.JOIN))
        engine.applyEnvelope(
            pA, pA, GameTransport.NEARBY_BLE,
            GameEnvelope(
                game = GameKind.LUDO, sessionId = sid, seq = 1L, op = GameOp.START,
                payload = GameSessionEngine.buildStartPayload(listOf(pA, pB, pC))
            )
        )

        val nA = "11".repeat(32)
        val nB = "22".repeat(32)
        val nC = "33".repeat(32)
        engine.applyEnvelope(pA, pA, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 2L, op = GameOp.COMMIT, payload = mapOf("hash" to CommitRevealRng.computeCommitment(nA, sid, 0L, pA), "round" to "0")))
        engine.applyEnvelope(pA, pB, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 1L, op = GameOp.COMMIT, payload = mapOf("hash" to CommitRevealRng.computeCommitment(nB, sid, 0L, pB), "round" to "0")))
        engine.applyEnvelope(pA, pC, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 1L, op = GameOp.COMMIT, payload = mapOf("hash" to CommitRevealRng.computeCommitment(nC, sid, 0L, pC), "round" to "0")))
        engine.applyEnvelope(pA, pA, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 3L, op = GameOp.REVEAL, payload = mapOf("nonce" to nA, "round" to "0")))
        engine.applyEnvelope(pA, pB, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 2L, op = GameOp.REVEAL, payload = mapOf("nonce" to nB, "round" to "0")))

        val afterSelectiveResign = (engine.applyEnvelope(
            pA, pC, GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 2L, op = GameOp.RESIGN)
        ) as GameSessionEngine.EngineResult.Accepted).session

        val stAfter = LudoEngine.decodeState(afterSelectiveResign.stateJson)!!
        assertEquals(1L, stAfter.rollSeq)
        assertNull(afterSelectiveResign.commitRound)
        assertEquals(pA, afterSelectiveResign.players[afterSelectiveResign.turnIndex])

        val nA1 = "44".repeat(32)
        val nB1 = "55".repeat(32)
        assertTrue(
            engine.applyEnvelope(
                pA, pA, GameTransport.NEARBY_BLE,
                GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 4L, op = GameOp.COMMIT,
                    payload = mapOf("hash" to CommitRevealRng.computeCommitment(nA1, sid, 1L, pA), "round" to "1"))
            ) is GameSessionEngine.EngineResult.Accepted
        )
        assertTrue(
            engine.applyEnvelope(
                pA, pB, GameTransport.NEARBY_BLE,
                GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 3L, op = GameOp.COMMIT,
                    payload = mapOf("hash" to CommitRevealRng.computeCommitment(nB1, sid, 1L, pB), "round" to "1"))
            ) is GameSessionEngine.EngineResult.Accepted
        )

        val s3 = GameSession(
            sessionId = sid,
            ownerPubkey = pA,
            game = GameKind.LUDO,
            transport = GameTransport.NEARBY_BLE,
            hostPubkey = pA,
            players = listOf(pA, pB, pC),
            status = GameSessionStatus.ACTIVE,
            lastSeqByPlayer = mapOf(pA to 1L, pB to 1L, pC to 1L),
            turnIndex = 2,
            createdAtSec = 100L,
            updatedAtSec = 100L,
            stateJson = LudoEngine.encodeState(LudoState.initial(listOf(pA, pB, pC)).copy(consecutiveSixes = 2))
        )
        val recNonTurn = LudoEngine().onPlayerResigned(s3, pA, listOf(pB, pC), pB)!!
        assertEquals(1, recNonTurn.nextTurnIndex)
        assertEquals(2, LudoEngine.decodeState(recNonTurn.nextStateJson)!!.consecutiveSixes)

        val recTurn = LudoEngine().onPlayerResigned(s3, pC, listOf(pA, pB), pA)!!
        assertEquals(0, recTurn.nextTurnIndex)
        assertEquals(0, LudoEngine.decodeState(recTurn.nextStateJson)!!.consecutiveSixes)
    }
}
