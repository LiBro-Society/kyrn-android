package app.kyrn.play.pool

import app.kyrn.play.core.GameEnvelope
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameOp
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameTransport
import app.kyrn.play.core.GameWireCodec
import app.kyrn.play.core.MoveValidationResult
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class Pool8MalformedInputTest {
    private val p0 = "a".repeat(64)
    private val p1 = "b".repeat(64)
    private val sid = "1".repeat(32)
    private val validator = Pool8Engine()

    @Test
    fun fuzzRejectsMalformedMovesStatesAndWireEnvelopesWithoutCrashing() {
        val rng = Random(0x8BA11_2027L)
        val initial = Pool8Rules.initialState()
        val initialJson = Pool8Engine.encodeState(initial)!!
        val session = GameSession(
            sessionId = sid,
            ownerPubkey = p0,
            game = GameKind.POOL_8,
            transport = GameTransport.NEARBY_BLE,
            channelId = null,
            hostPubkey = p0,
            players = listOf(p0, p1),
            status = GameSessionStatus.ACTIVE,
            lastSeqByPlayer = mapOf(p0 to 1L, p1 to 0L),
            turnIndex = 0,
            createdAtSec = 100L,
            updatedAtSec = 100L,
            commitRound = null,
            stateJson = initialJson
        )

        val evilStrings = listOf(
            "",
            "null",
            "00",
            "-0",
            "+10",
            "1.5",
            "1e5",
            "99999999999999999999999999",
            "-99999999999999999999999999",
            Long.MAX_VALUE.toString(),
            Long.MIN_VALUE.toString(),
            "0\ninjected",
            "shot\r\nfake",
            "\u202Eabc",
            "\u0000",
            "{\"a\":".repeat(64),
            "a".repeat(4_096),
            "ZZZZZZZZZZZZZZZZ"
        )

        repeat(300) { i ->
            val payload = LinkedHashMap<String, String>()
            payload["kind"] = if (i % 5 == 0) evilStrings[rng.nextInt(evilStrings.size)] else Pool8Engine.KIND_SHOT
            payload["a"] = if (i % 3 == 0) evilStrings[rng.nextInt(evilStrings.size)] else rng.nextLong(-5_000_000L, 10_000_000L).toString()
            payload["p"] = if (i % 4 == 0) evilStrings[rng.nextInt(evilStrings.size)] else rng.nextLong(-5_000L, 50_000L).toString()
            payload["sx"] = rng.nextLong(-50_000L, 50_000L).toString()
            payload["sy"] = rng.nextLong(-50_000L, 50_000L).toString()
            if (i % 2 == 0) payload["cx"] = rng.nextLong(-100_000L, 5_000_000L).toString()
            if (i % 3 == 0) payload["cy"] = rng.nextLong(-100_000L, 5_000_000L).toString()
            if (i % 4 == 0) payload["cp"] = rng.nextInt(-3, 12).toString()
            if (i % 7 == 0) payload["extra"] = "bad"
            payload["h"] = if (i % 2 == 0) "0".repeat(16) else evilStrings[rng.nextInt(evilStrings.size)]

            val env = GameEnvelope(
                version = GameWireCodec.WIRE_VERSION,
                game = GameKind.POOL_8,
                sessionId = sid,
                seq = 2L,
                op = GameOp.MOVE,
                payload = payload
            )
            val res = validator.validateMove(session, p0, env)
            assertTrue("Expected rejection on iteration $i for $payload", res is MoveValidationResult.Rejected)

            val badState = when (i % 6) {
                0 -> evilStrings[rng.nextInt(evilStrings.size)]
                1 -> initialJson.take(rng.nextInt(0, initialJson.length))
                2 -> initialJson.replace("pocketed_8ball", "evil").replace("\"sn\":0", "\"sn\":-1")
                3 -> initialJson.replace("\"h\":\"${initial.stateHash}\"", "\"h\":\"${"f".repeat(16)}\"")
                4 -> initialJson.replace("}", ",\"extra\":1}")
                else -> initialJson.replace("\"ap\":0", "\"ap\":9")
            }
            assertNull("Expected null decodeState on iteration $i", Pool8Engine.decodeState(badState))

            val rawWire = when (i % 4) {
                0 -> "{\"v\":1,\"game\":\"pool8\",\"sid\":\"$sid\",\"seq\":${rng.nextLong(-10L, 5L)},\"op\":\"move\",\"p\":{\"a\":\"${evilStrings[rng.nextInt(evilStrings.size)]}\"}}"
                1 -> "{\"v\":1,\"game\":\"pool8\",\"sid\":\"$sid\",\"seq\":1,\"op\":\"move\",\"p\":{\"nested\":{}}}"
                2 -> "{\"v\":1,\"game\":\"pool8\",\"sid\":\"$sid\",\"seq\":1,\"op\":\"move\",\"p\":{\"k\":\"v\",\"k\":\"dup\"}}"
                else -> "{\"v\":1,\"game\":\"pool8\",\"sid\":\"$sid\",\"seq\":1,\"op\":\"move\"}" + " ".repeat(2100)
            }
            val decoded = GameWireCodec.decodeStrict(rawWire)
            if (i % 4 != 0 || rawWire.contains('\n') || rawWire.contains('\r') || rawWire.contains('\u202E') || rawWire.contains('\u0000')) {
                if (i % 4 == 1 || i % 4 == 2 || i % 4 == 3) {
                    assertNull("Expected null wire decode on iteration $i", decoded)
                }
            }
        }
    }

    @Test
    fun rejectsUnknownWinAndFoulReasonsAndExtraBallOrDuplicateKeys() {
        val valid = Pool8Engine.encodeState(Pool8Rules.initialState())!!
        assertNull(Pool8Engine.decodeState(valid.replace("}", ",\"lf\":\"cwe117\\nfake\"}")))
        assertNull(Pool8Engine.decodeState(valid.replace("\"sn\":0", "\"sn\":0,\"sn\":0")))
        assertNull(Pool8Engine.decodeState("$valid trailing"))
        assertNull(Pool8Engine.decodeState(valid.replace("}", ",\"g0\":\"solids\"}")))
        assertNull(Pool8Engine.decodeState(valid.replace("}", ",\"wi\":0}")))
        assertNull(Pool8Engine.decodeShotPayload(mapOf("kind" to "shot", "a" to "0", "p" to "5000", "sx" to "0", "sy" to "0", "cx" to "500000", "h" to "0".repeat(16))))
    }
}
