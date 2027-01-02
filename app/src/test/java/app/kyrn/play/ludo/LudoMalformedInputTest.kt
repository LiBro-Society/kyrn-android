package app.kyrn.play.ludo

import app.kyrn.play.core.CommitRevealRng
import app.kyrn.play.core.CommitRevealRound
import app.kyrn.play.core.GameEnvelope
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameOp
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameTransport
import app.kyrn.play.core.GameWireCodec
import app.kyrn.play.core.MoveValidationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class LudoMalformedInputTest {
    private val pA = "a".repeat(64)
    private val pB = "b".repeat(64)
    private val sid = "0123456789abcdef0123456789abcdef"

    @Test
    fun fixedSeedFuzzDecodeStateAndValidateMoveNeverCrash() {
        val rng = Random(0x4C55444FL)
        val engine = LudoEngine()
        val nonceA = "11".repeat(32)
        val nonceB = "22".repeat(32)
        val round0 = CommitRevealRound(
            roundSeq = 0L,
            commitments = mapOf(
                pA to CommitRevealRng.computeCommitment(nonceA, sid, 0L, pA),
                pB to CommitRevealRng.computeCommitment(nonceB, sid, 0L, pB)
            ),
            reveals = mapOf(pA to nonceA, pB to nonceB)
        )
        val baseSession = GameSession(
            sessionId = sid,
            ownerPubkey = pA,
            game = GameKind.LUDO,
            transport = GameTransport.NEARBY_BLE,
            hostPubkey = pA,
            players = listOf(pA, pB),
            status = GameSessionStatus.ACTIVE,
            lastSeqByPlayer = mapOf(pA to 3L, pB to 2L),
            turnIndex = 0,
            createdAtSec = 100L,
            updatedAtSec = 100L,
            commitRound = round0,
            stateJson = null
        )

        val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789{}[]\":,-_\n\r\t\\/\u0000"
        for (i in 0 until 350) {
            val len = rng.nextInt(0, 260)
            val garbage = buildString(len) {
                repeat(len) { append(alphabet[rng.nextInt(alphabet.length)]) }
            }
            assertNull("Garbage state #$i must decode to null", LudoEngine.decodeState(garbage))
            assertNull("Garbage wire frame #$i must decode to null", GameWireCodec.decodeStrict(garbage))

            val fuzzedPayload = buildMap {
                val keys = listOf("action", "roll", "token", "extra", "hash", "nonce", "")
                val count = rng.nextInt(0, 5)
                repeat(count) {
                    val k = keys[rng.nextInt(keys.size)]
                    val v = when (rng.nextInt(7)) {
                        0 -> "move"
                        1 -> "pass"
                        2 -> "-1"
                        3 -> "00"
                        4 -> "999999999999999999999"
                        5 -> garbage.take(32)
                        else -> rng.nextInt(-5, 10).toString()
                    }
                    put(k, v)
                }
            }
            val env = GameEnvelope(
                game = GameKind.LUDO,
                sessionId = sid,
                seq = 4L,
                op = GameOp.MOVE,
                payload = fuzzedPayload
            )
            val res = engine.validateMove(baseSession, if (i % 2 == 0) pA else pB, env)
            if (res is MoveValidationResult.Accepted) {
                assertNotNullOrValid(res.nextStateJson)
            }
        }
    }

    @Test
    fun malformedStateEdgeCasesRejected() {
        val cases = listOf(
            "",
            "{}",
            """{"rollSeq":0,"consecutiveSixes":0,"seats":["$pA"],"tokens":[[-1,-1,-1,-1]]}""",
            """{"rollSeq":0,"consecutiveSixes":0,"seats":["$pA","$pA"],"tokens":[[-1,-1,-1,-1],[-1,-1,-1,-1]]}""",
            """{"rollSeq":0,"consecutiveSixes":3,"seats":["$pA","$pB"],"tokens":[[-1,-1,-1,-1],[-1,-1,-1,-1]]}""",
            """{"rollSeq":0,"consecutiveSixes":0,"seats":["$pA","$pB"],"tokens":[[-2,-1,-1,-1],[-1,-1,-1,-1]]}""",
            """{"rollSeq":0,"consecutiveSixes":0,"seats":["$pA","$pB"],"tokens":[[57,-1,-1,-1],[-1,-1,-1,-1]]}""",
            """{"rollSeq":0,"consecutiveSixes":0,"seats":["$pA","$pB"],"tokens":[[56,56,56,56],[-1,-1,-1,-1]]}""",
            """{"rollSeq":0,"consecutiveSixes":0,"seats":["$pA","$pB"],"tokens":[[-1,-1,-1,-1],[-1,-1,-1,-1]],"lastDice":3,"lastMoverIndex":0}""",
            """{"rollSeq":1,"consecutiveSixes":0,"seats":["$pA","$pB"],"tokens":[[-1,-1,-1,-1],[-1,-1,-1,-1]],"lastMoverIndex":0}""",
            """{"rollSeq":0,"consecutiveSixes":0,"seats":["$pA","$pB"],"tokens":[[-1,-1,-1,-1],[-1,-1,-1,-1]],"unknown":1}"""
        )
        for (raw in cases) {
            assertNull("Expected null for malformed state: $raw", LudoEngine.decodeState(raw))
        }
    }

    @Test
    fun deriveDiceRollRejectsIncompleteOrTamperedRounds() {
        val nonceA = "11".repeat(32)
        val nonceB = "22".repeat(32)
        val commitA = CommitRevealRng.computeCommitment(nonceA, sid, 0L, pA)
        val commitB = CommitRevealRng.computeCommitment(nonceB, sid, 0L, pB)

        assertNull(
            LudoEngine.deriveDiceRoll(
                sid,
                CommitRevealRound(0L, mapOf(pA to commitA, pB to commitB), mapOf(pA to nonceA)),
                listOf(pA, pB)
            )
        )
        assertNull(
            LudoEngine.deriveDiceRoll(
                sid,
                CommitRevealRound(0L, mapOf(pA to commitA, pB to commitB), mapOf(pA to nonceA, pB to "33".repeat(32))),
                listOf(pA, pB)
            )
        )
        val pC = "c".repeat(64)
        assertNull(
            LudoEngine.deriveDiceRoll(
                sid,
                CommitRevealRound(
                    0L,
                    mapOf(pA to commitA, pB to commitB, pC to commitA),
                    mapOf(pA to nonceA, pB to nonceB)
                ),
                listOf(pA, pB)
            )
        )
    }

    @Test
    fun nonceStoreEnforcesOwnerIsolationImmutabilityCapAndWipe() {
        val store = LudoNonceStore()
        val n1 = "11".repeat(32)
        val n2 = "22".repeat(32)
        val sid2 = "fedcba9876543210fedcba9876543210"

        assertFalse(store.put("bad", sid, 0L, n1))
        assertFalse(store.put(pA, "short", 0L, n1))
        assertFalse(store.put(pA, sid, -1L, n1))
        assertFalse(store.put(pA, sid, 0L, "not-hex"))

        assertTrue(store.put(pA, sid, 0L, n1))
        assertFalse("Duplicate key must not overwrite", store.put(pA, sid, 0L, n2))
        assertEquals(n1, store.get(pA, sid, 0L))
        assertNull("Other owner cannot read pA's nonce", store.get(pB, sid, 0L))

        for (r in 1L..40L) {
            assertTrue(store.put(pA, sid, r, n1))
        }
        assertEquals(LudoNonceStore.MAX_ENTRIES_PER_OWNER, store.size())

        assertTrue(store.put(pB, sid2, 0L, n2))
        store.clearOtherOwners(pB)
        assertNull(store.get(pA, sid, 40L))
        assertEquals(n2, store.get(pB, sid2, 0L))

        store.clearBleRooms(setOf(sid2))
        assertEquals(0, store.size())

        assertTrue(store.put(pA, sid, 0L, n1))
        assertTrue(store.put(pB, sid2, 0L, n2))
        store.clearAll()
        assertEquals(0, store.size())
    }

    private fun assertNotNullOrValid(stateJson: String?) {
        if (stateJson != null) {
            assertTrue("Accepted stateJson must decode cleanly", LudoEngine.decodeState(stateJson) != null)
        }
    }
}
