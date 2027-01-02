package app.kyrn.play.wild8s

import app.kyrn.play.core.GameEnvelope
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameOp
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameTransport
import app.kyrn.play.core.GameWireCodec
import app.kyrn.play.core.MoveValidationResult
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class Wild8sMalformedInputTest {
    private val p0 = "a".repeat(64)
    private val p1 = "b".repeat(64)
    private val p2 = "c".repeat(64)
    private val sid = "2".repeat(32)
    private val engine = Wild8sEngine()

    @Test
    fun fuzzRejectsMalformedMovesPrivateEnvelopesStatesAndWireJson() {
        val rng = Random(20270101L)
        val initial = Wild8sState(
            round = 1,
            phase = Wild8sPhase.PLAYING,
            dealCommit = "d".repeat(64),
            topCardId = 5,
            activeColor = Wild8sColor.RED,
            direction = 1,
            turnPlayer = p0,
            awaitingDrawFor = null,
            awaitingDrawCount = 0,
            awaitingDrawReason = null,
            drawPileCount = 80,
            discardPile = listOf(5),
            handCounts = mapOf(p0 to 7, p1 to 7, p2 to 7),
            calledLastCard = emptySet(),
            drawGrantSeq = 0,
            winnerPubkey = null,
            lastActionText = "Round 1 dealt",
            reshuffleCount = 0
        )
        val initialJson = Wild8sEngine.encodeState(initial)!!
        val session = GameSession(
            sessionId = sid,
            ownerPubkey = p0,
            game = GameKind.WILD_8S,
            transport = GameTransport.NEARBY_BLE,
            channelId = null,
            hostPubkey = p0,
            players = listOf(p0, p1, p2),
            status = GameSessionStatus.ACTIVE,
            lastSeqByPlayer = mapOf(p0 to 1L),
            turnIndex = 0,
            createdAtSec = 100L,
            updatedAtSec = 100L,
            stateJson = initialJson
        )

        val evilStrings = listOf(
            "",
            "null",
            "00",
            "-1",
            "+1",
            "108",
            "9999999999",
            "1.5",
            "0\ninjected",
            "card\r\nfake",
            "\u202Eabc",
            "\u0000",
            "\uD800",
            "{\"x\":".repeat(48),
            "z".repeat(2_200),
            "1,1,1,1,1,1,1",
            "0,1,2,3,4,5,108"
        )

        val kinds = listOf(
            "deal_commit", "hand_deal", "play", "draw_req",
            "draw_grant", "draw_cards", "catch", "next_round", "evil"
        )

        repeat(300) { i ->
            val payload = LinkedHashMap<String, String>()
            payload["kind"] = if (i % 4 == 0) evilStrings[rng.nextInt(evilStrings.size)] else kinds[rng.nextInt(kinds.size)]
            payload["round"] = evilStrings[rng.nextInt(evilStrings.size)]
            if (i % 2 == 0) payload["card"] = evilStrings[rng.nextInt(evilStrings.size)]
            if (i % 3 == 0) payload["color"] = evilStrings[rng.nextInt(evilStrings.size)]
            if (i % 3 == 1) payload["cards"] = evilStrings[rng.nextInt(evilStrings.size)]
            if (i % 5 == 0) payload["to"] = evilStrings[rng.nextInt(evilStrings.size)]
            if (i % 5 == 1) payload["dseq"] = evilStrings[rng.nextInt(evilStrings.size)]
            if (i % 7 == 0) payload["extra"] = "bad"

            val env = GameEnvelope(
                version = GameWireCodec.WIRE_VERSION,
                game = GameKind.WILD_8S,
                sessionId = sid,
                seq = 2L,
                op = GameOp.MOVE,
                payload = payload
            )
            val res = engine.validateMove(session, p0, env)
            assertTrue("Expected rejection on iter $i for $payload", res is MoveValidationResult.Rejected)

            assertNull(Wild8sEngine.validatePrivateHand(p1, p0, GameTransport.NEARBY_BLE, session, env).first)
            assertNull(Wild8sEngine.validatePrivateDraw(p1, p0, GameTransport.NEARBY_BLE, session, env).first)

            val badState = when (i % 6) {
                0 -> evilStrings[rng.nextInt(evilStrings.size)]
                1 -> initialJson.take(rng.nextInt(0, initialJson.length))
                2 -> initialJson.replace("Round 1 dealt", "cwe117\\nfake")
                3 -> initialJson.replace("\"direction\":1", "\"direction\":2")
                4 -> initialJson.replace("}", ",\"extra\":true}")
                else -> initialJson.replace("\"discardPile\":[5]", "\"discardPile\":[5,5]")
            }
            assertNull("Expected null decodeState on iter $i", Wild8sEngine.decodeState(badState))

            val rawWire = when (i % 4) {
                0 -> "{\"v\":1,\"game\":\"wild8s\",\"sid\":\"$sid\",\"seq\":${rng.nextLong(-5L, 5L)},\"op\":\"move\",\"p\":{\"card\":\"${evilStrings[rng.nextInt(evilStrings.size)]}\"}}"
                1 -> "{\"v\":1,\"game\":\"wild8s\",\"sid\":\"$sid\",\"seq\":1,\"op\":\"move\",\"p\":{\"a\":{}}}"
                2 -> "{\"v\":1,\"game\":\"wild8s\",\"sid\":\"$sid\",\"seq\":1,\"op\":\"move\",\"p\":{\"k\":\"1\",\"k\":\"2\"}}"
                else -> "{\"v\":1,\"game\":\"wild8s\",\"sid\":\"$sid\",\"seq\":1,\"op\":\"move\"}" + " ".repeat(2100)
            }
            val decoded = GameWireCodec.decodeStrict(rawWire)
            if (i % 4 != 0) {
                assertNull("Expected null wire decode on iter $i", decoded)
            }
        }
    }

    @Test
    fun sanitizeActionTextStripsControlAndBidiChars() {
        val dirty = "Played\nRed\r\n5\u202E\u0000\uD800!"
        val clean = Wild8sProtocol.sanitizeActionText(dirty)
        assertFalse(clean.contains('\n'))
        assertFalse(clean.contains('\r'))
        assertFalse(clean.contains('\u202E'))
        assertFalse(clean.contains('\u0000'))
        assertFalse(clean.contains('\uD800'))
        assertTrue(Wild8sProtocol.isCleanActionText(clean))
    }
}
