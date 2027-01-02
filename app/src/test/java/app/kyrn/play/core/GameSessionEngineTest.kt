package app.kyrn.play.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameSessionEngineTest {
    private var nowSec = 1_750_000_000L
    private val owner = "a".repeat(64)
    private val player2 = "b".repeat(64)
    private val player3 = "c".repeat(64)
    private val player4 = "e".repeat(64)
    private val otherOwner = "d".repeat(64)
    private val sid = "0123456789abcdef0123456789abcdef"

    private fun newEngine(validators: Map<GameKind, GameMoveValidator> = emptyMap()) =
        GameSessionEngine(store = null, clockSec = { nowSec }, initialValidators = validators).also {
            it.setActiveOwner(owner)
        }

    @Test
    fun fullLifecycleWithCommitRevealMoveAndResign() {
        val validator = object : GameMoveValidator {
            override fun validateMove(
                session: GameSession,
                senderPubkey: String,
                envelope: GameEnvelope
            ): MoveValidationResult =
                if (envelope.payload["shot"] == "ok") {
                    MoveValidationResult.Accepted(nextStateJson = """{"turn":"done"}""")
                } else {
                    MoveValidationResult.Rejected("Bad shot")
                }
        }
        val engine = newEngine(mapOf(GameKind.POOL_8 to validator))

        val (created, lobbyEnv) = engine.createLobby(
            owner, GameKind.POOL_8, GameTransport.DIRECT_MESSAGE, channelId = player2, sessionId = sid
        )
        assertTrue(created is GameSessionEngine.EngineResult.Accepted)
        assertEquals(0L, lobbyEnv!!.seq)

        assertTrue(
            engine.applyEnvelope(
                owner, owner, GameTransport.DIRECT_MESSAGE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 1L, op = GameOp.START),
                channelId = player2
            ) is GameSessionEngine.EngineResult.Rejected
        )

        val joined = engine.applyEnvelope(
            owner, player2, GameTransport.DIRECT_MESSAGE,
            GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 0L, op = GameOp.JOIN),
            channelId = player2
        )
        assertTrue(joined is GameSessionEngine.EngineResult.Accepted)

        assertTrue(
            engine.applyEnvelope(
                owner, player3, GameTransport.DIRECT_MESSAGE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 0L, op = GameOp.JOIN),
                channelId = player2
            ) is GameSessionEngine.EngineResult.Rejected
        )

        assertTrue(
            engine.applyEnvelope(
                owner, player2, GameTransport.DIRECT_MESSAGE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 1L, op = GameOp.START),
                channelId = player2
            ) is GameSessionEngine.EngineResult.Rejected
        )

        assertTrue(
            engine.applyEnvelope(
                owner, owner, GameTransport.DIRECT_MESSAGE,
                GameEnvelope(
                    game = GameKind.POOL_8, sessionId = sid, seq = 1L, op = GameOp.START,
                    payload = GameSessionEngine.buildStartPayload(listOf(owner, player2))
                ),
                channelId = player2
            ) is GameSessionEngine.EngineResult.Accepted
        )

        val n1 = "1".repeat(64)
        val n2 = "2".repeat(64)
        val c1 = CommitRevealRng.computeCommitment(n1, sid, 0L, owner)
        val c2 = CommitRevealRng.computeCommitment(n2, sid, 0L, player2)
        assertTrue(
            engine.applyEnvelope(
                owner, owner, GameTransport.DIRECT_MESSAGE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 2L, op = GameOp.COMMIT,
                    payload = mapOf("round" to "10", "hash" to c1)),
                channelId = player2
            ) is GameSessionEngine.EngineResult.Rejected
        )
        assertTrue(
            engine.applyEnvelope(
                owner, owner, GameTransport.DIRECT_MESSAGE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 2L, op = GameOp.COMMIT,
                    payload = mapOf("round" to "0", "hash" to c1)),
                channelId = player2
            ) is GameSessionEngine.EngineResult.Accepted
        )
        assertTrue(
            engine.applyEnvelope(
                owner, owner, GameTransport.DIRECT_MESSAGE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 3L, op = GameOp.REVEAL,
                    payload = mapOf("round" to "0", "nonce" to n1)),
                channelId = player2
            ) is GameSessionEngine.EngineResult.Rejected
        )
        assertTrue(
            engine.applyEnvelope(
                owner, player2, GameTransport.DIRECT_MESSAGE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 1L, op = GameOp.COMMIT,
                    payload = mapOf("round" to "0", "hash" to c2)),
                channelId = player2
            ) is GameSessionEngine.EngineResult.Accepted
        )
        assertTrue(
            engine.applyEnvelope(
                owner, owner, GameTransport.DIRECT_MESSAGE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 3L, op = GameOp.REVEAL,
                    payload = mapOf("round" to "0", "nonce" to "9".repeat(64))),
                channelId = player2
            ) is GameSessionEngine.EngineResult.Rejected
        )
        assertTrue(
            engine.applyEnvelope(
                owner, owner, GameTransport.DIRECT_MESSAGE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 3L, op = GameOp.REVEAL,
                    payload = mapOf("round" to "0", "nonce" to n1)),
                channelId = player2
            ) is GameSessionEngine.EngineResult.Accepted
        )
        val c1Next = CommitRevealRng.computeCommitment(n1, sid, 1L, owner)
        assertTrue(
            engine.applyEnvelope(
                owner, owner, GameTransport.DIRECT_MESSAGE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 4L, op = GameOp.COMMIT,
                    payload = mapOf("round" to "1", "hash" to c1Next)),
                channelId = player2
            ) is GameSessionEngine.EngineResult.Rejected
        )
        assertTrue(
            engine.applyEnvelope(
                owner, player2, GameTransport.DIRECT_MESSAGE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 2L, op = GameOp.REVEAL,
                    payload = mapOf("round" to "0", "nonce" to n2)),
                channelId = player2
            ) is GameSessionEngine.EngineResult.Accepted
        )
        val c1Jump = CommitRevealRng.computeCommitment(n1, sid, 2L, owner)
        assertTrue(
            engine.applyEnvelope(
                owner, owner, GameTransport.DIRECT_MESSAGE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 4L, op = GameOp.COMMIT,
                    payload = mapOf("round" to "2", "hash" to c1Jump)),
                channelId = player2
            ) is GameSessionEngine.EngineResult.Rejected
        )
        assertTrue(
            engine.applyEnvelope(
                owner, owner, GameTransport.DIRECT_MESSAGE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 4L, op = GameOp.COMMIT,
                    payload = mapOf("round" to "1", "hash" to c1Next)),
                channelId = player2
            ) is GameSessionEngine.EngineResult.Accepted
        )

        assertTrue(
            engine.applyEnvelope(
                owner, player2, GameTransport.DIRECT_MESSAGE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 3L, op = GameOp.MOVE,
                    payload = mapOf("shot" to "bad")),
                channelId = player2
            ) is GameSessionEngine.EngineResult.Rejected
        )
        val moved = engine.applyEnvelope(
            owner, player2, GameTransport.DIRECT_MESSAGE,
            GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 3L, op = GameOp.MOVE,
                payload = mapOf("shot" to "ok")),
            channelId = player2
        ) as GameSessionEngine.EngineResult.Accepted
        assertEquals("""{"turn":"done"}""", moved.session.stateJson)

        val resigned = engine.applyEnvelope(
            owner, owner, GameTransport.DIRECT_MESSAGE,
            GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 5L, op = GameOp.RESIGN),
            channelId = player2
        ) as GameSessionEngine.EngineResult.Accepted
        assertEquals(GameSessionStatus.COMPLETED, resigned.session.status)
        assertTrue(
            engine.applyEnvelope(
                owner, player2, GameTransport.DIRECT_MESSAGE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 4L, op = GameOp.MOVE,
                    payload = mapOf("shot" to "ok")),
                channelId = player2
            ) is GameSessionEngine.EngineResult.Rejected
        )
    }

    @Test
    fun failsClosedOnMissingValidatorOversizedStateAndInvalidChannelId() {
        val engine = newEngine()
        assertTrue(
            engine.createLobby(owner, GameKind.POOL_8, GameTransport.DIRECT_MESSAGE, channelId = null, sessionId = sid).first
                is GameSessionEngine.EngineResult.Rejected
        )
        assertTrue(
            engine.createLobby(owner, GameKind.POOL_8, GameTransport.NEARBY_BLE, channelId = player2, sessionId = sid).first
                is GameSessionEngine.EngineResult.Rejected
        )
        engine.createLobby(owner, GameKind.POOL_8, GameTransport.NEARBY_BLE, sessionId = sid)
        engine.applyEnvelope(
            owner, player2, GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 0L, op = GameOp.JOIN)
        )
        engine.applyEnvelope(
            owner, owner, GameTransport.NEARBY_BLE,
            GameEnvelope(
                game = GameKind.POOL_8, sessionId = sid, seq = 1L, op = GameOp.START,
                payload = GameSessionEngine.buildStartPayload(listOf(owner, player2))
            )
        )
        assertTrue(
            engine.applyEnvelope(
                owner, owner, GameTransport.NEARBY_BLE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 2L, op = GameOp.MOVE)
            ) is GameSessionEngine.EngineResult.Rejected
        )
        engine.registerValidator(
            GameKind.POOL_8,
            object : GameMoveValidator {
                override fun validateMove(session: GameSession, senderPubkey: String, envelope: GameEnvelope) =
                    MoveValidationResult.Accepted(nextStateJson = "x".repeat(GameSessionStore.MAX_STATE_JSON_CHARS + 1))
            }
        )
        assertTrue(
            engine.applyEnvelope(
                owner, owner, GameTransport.NEARBY_BLE,
                GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 2L, op = GameOp.MOVE)
            ) is GameSessionEngine.EngineResult.Rejected
        )
    }

    @Test
    fun rejectsRemoteLobbyEvictingActiveAndCapsPerSenderAndHandlesMultiplayerResign() {
        val engine = newEngine()
        val activeIds = (1..8).map { "%032x".format(it) }
        activeIds.forEachIndexed { idx, id ->
            nowSec = 1_750_000_000L + idx
            engine.createLobby(owner, GameKind.LUDO, GameTransport.NEARBY_BLE, sessionId = id)
            engine.applyEnvelope(
                owner, player2, GameTransport.NEARBY_BLE,
                GameEnvelope(game = GameKind.LUDO, sessionId = id, seq = 0L, op = GameOp.JOIN)
            )
            engine.applyEnvelope(
                owner, owner, GameTransport.NEARBY_BLE,
                GameEnvelope(
                    game = GameKind.LUDO, sessionId = id, seq = 1L, op = GameOp.START,
                    payload = GameSessionEngine.buildStartPayload(listOf(owner, player2))
                )
            )
        }
        val remoteSid = "%032x".format(500)
        assertTrue(
            engine.applyEnvelope(
                owner, player3, GameTransport.NEARBY_BLE,
                GameEnvelope(game = GameKind.LUDO, sessionId = remoteSid, seq = 0L, op = GameOp.LOBBY)
            ) is GameSessionEngine.EngineResult.Rejected
        )
        assertEquals(activeIds.toSet(), engine.listSessions(owner).map { it.sessionId }.toSet())

        val fresh = newEngine()
        for (i in 1..2) {
            assertTrue(
                fresh.applyEnvelope(
                    owner, player3, GameTransport.NEARBY_BLE,
                    GameEnvelope(game = GameKind.LUDO, sessionId = "%032x".format(600 + i), seq = 0L, op = GameOp.LOBBY)
                ) is GameSessionEngine.EngineResult.Accepted
            )
        }
        assertTrue(
            fresh.applyEnvelope(
                owner, player3, GameTransport.NEARBY_BLE,
                GameEnvelope(game = GameKind.LUDO, sessionId = "%032x".format(603), seq = 0L, op = GameOp.LOBBY)
            ) is GameSessionEngine.EngineResult.Rejected
        )

        val multiSid = "%032x".format(700)
        fresh.createLobby(owner, GameKind.LUDO, GameTransport.NEARBY_BLE, sessionId = multiSid)
        fresh.applyEnvelope(
            owner, player2, GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.LUDO, sessionId = multiSid, seq = 0L, op = GameOp.JOIN)
        )
        fresh.applyEnvelope(
            owner, player3, GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.LUDO, sessionId = multiSid, seq = 0L, op = GameOp.JOIN)
        )
        val afterLeave = fresh.applyEnvelope(
            owner, player3, GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.LUDO, sessionId = multiSid, seq = 1L, op = GameOp.RESIGN)
        ) as GameSessionEngine.EngineResult.Accepted
        assertEquals(GameSessionStatus.LOBBY, afterLeave.session.status)
        assertEquals(listOf(owner, player2), afterLeave.session.players)

        fresh.applyEnvelope(
            owner, player4, GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.LUDO, sessionId = multiSid, seq = 0L, op = GameOp.JOIN)
        )
        fresh.applyEnvelope(
            owner, owner, GameTransport.NEARBY_BLE,
            GameEnvelope(
                game = GameKind.LUDO, sessionId = multiSid, seq = 1L, op = GameOp.START,
                payload = GameSessionEngine.buildStartPayload(listOf(owner, player2, player4))
            )
        )
        val afterHostLeave = fresh.applyEnvelope(
            owner, owner, GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.LUDO, sessionId = multiSid, seq = 2L, op = GameOp.RESIGN)
        ) as GameSessionEngine.EngineResult.Accepted
        assertEquals(GameSessionStatus.ACTIVE, afterHostLeave.session.status)
        assertEquals(player2, afterHostLeave.session.hostPubkey)
        assertEquals(listOf(player2, player4), afterHostLeave.session.players)
        val afterFinalLeave = fresh.applyEnvelope(
            owner, player4, GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.LUDO, sessionId = multiSid, seq = 1L, op = GameOp.RESIGN)
        ) as GameSessionEngine.EngineResult.Accepted
        assertEquals(GameSessionStatus.COMPLETED, afterFinalLeave.session.status)
    }

    @Test
    fun rejectsReplaySequenceJumpAndSpoofedSender() {
        val engine = newEngine()
        engine.createLobby(owner, GameKind.LUDO, GameTransport.NEARBY_BLE, sessionId = sid)
        engine.applyEnvelope(
            owner, player2, GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 1L, op = GameOp.JOIN)
        )
        val res = engine.applyEnvelope(
            owner, player3, GameTransport.NEARBY_BLE,
            GameEnvelope(
                game = GameKind.LUDO, sessionId = sid, seq = 2L, op = GameOp.START,
                payload = mapOf("sender" to owner, "from" to owner)
            )
        )
        assertTrue(res is GameSessionEngine.EngineResult.Rejected)

        assertTrue(
            engine.applyEnvelope(
                owner, player2, GameTransport.NEARBY_BLE,
                GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 1L, op = GameOp.RESIGN)
            ) is GameSessionEngine.EngineResult.Rejected
        )
        assertTrue(
            engine.applyEnvelope(
                owner, player2, GameTransport.NEARBY_BLE,
                GameEnvelope(game = GameKind.LUDO, sessionId = sid, seq = 66L, op = GameOp.RESIGN)
            ) is GameSessionEngine.EngineResult.Rejected
        )
    }

    @Test
    fun enforcesBleTtlCapAndOwnerIsolation() {
        val engine = newEngine()
        for (i in 0 until 10) {
            val s = "%032x".format(i + 1)
            nowSec = 1_750_000_000L + i
            engine.createLobby(owner, GameKind.WILD_8S, GameTransport.NEARBY_BLE, sessionId = s)
        }
        assertEquals(GameSessionEngine.MAX_BLE_ROOMS_PER_OWNER, engine.listSessions(owner).size)

        val otherSid = "%032x".format(99)
        engine.createLobby(otherOwner, GameKind.LUDO, GameTransport.NEARBY_BLE, sessionId = otherSid)
        assertNull(engine.getSession(owner, otherSid))
        engine.clearOtherOwners(owner)
        assertNull(engine.getSession(otherOwner, otherSid))

        nowSec += GameSessionEngine.BLE_ROOM_TTL_SEC + 10L
        assertTrue(engine.listSessions(owner).isEmpty())
    }

    @Test
    fun buffersOutOfOrderDealCommitBeforeStartAndSequentialMoves() {
        val validator = object : GameMoveValidator {
            override fun validateMove(
                session: GameSession,
                senderPubkey: String,
                envelope: GameEnvelope
            ): MoveValidationResult {
                val step = envelope.payload["step"] ?: return MoveValidationResult.Rejected("Missing step")
                val prev = session.stateJson.orEmpty()
                return MoveValidationResult.Accepted(nextStateJson = if (prev.isEmpty()) step else "$prev,$step")
            }
        }
        val engine = newEngine(mapOf(GameKind.POOL_8 to validator))
        engine.createLobby(owner, GameKind.POOL_8, GameTransport.DIRECT_MESSAGE, channelId = player2, sessionId = sid)
        engine.applyEnvelope(
            owner, player2, GameTransport.DIRECT_MESSAGE,
            GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 0L, op = GameOp.JOIN),
            channelId = player2
        )

        val bufferedMove = engine.applyEnvelope(
            owner, owner, GameTransport.DIRECT_MESSAGE,
            GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 2L, op = GameOp.MOVE, payload = mapOf("step" to "deal")),
            channelId = player2
        )
        assertTrue(bufferedMove is GameSessionEngine.EngineResult.Buffered)
        assertEquals(GameSessionStatus.LOBBY, engine.getSession(owner, sid)!!.status)

        val started = engine.applyEnvelope(
            owner, owner, GameTransport.DIRECT_MESSAGE,
            GameEnvelope(
                game = GameKind.POOL_8, sessionId = sid, seq = 1L, op = GameOp.START,
                payload = GameSessionEngine.buildStartPayload(listOf(owner, player2))
            ),
            channelId = player2
        ) as GameSessionEngine.EngineResult.Accepted
        assertEquals(GameSessionStatus.ACTIVE, started.session.status)
        assertEquals("deal", started.session.stateJson)
        assertEquals(2L, started.session.lastSeqByPlayer[owner])

        val bufferedStep4 = engine.applyEnvelope(
            owner, owner, GameTransport.DIRECT_MESSAGE,
            GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 4L, op = GameOp.MOVE, payload = mapOf("step" to "m4")),
            channelId = player2
        )
        assertTrue(bufferedStep4 is GameSessionEngine.EngineResult.Buffered)
        val drained = engine.applyEnvelope(
            owner, owner, GameTransport.DIRECT_MESSAGE,
            GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 3L, op = GameOp.MOVE, payload = mapOf("step" to "m3")),
            channelId = player2
        ) as GameSessionEngine.EngineResult.Accepted
        assertEquals("deal,m3,m4", drained.session.stateJson)
        assertEquals(4L, drained.session.lastSeqByPlayer[owner])
    }
}
