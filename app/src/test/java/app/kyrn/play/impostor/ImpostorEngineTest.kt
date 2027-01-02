package app.kyrn.play.impostor

import app.kyrn.play.core.GameEnvelope
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameOp
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionEngine
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameTransport
import app.kyrn.play.core.GameWireCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class ImpostorEngineTest {
    private fun pk(idx: Int): String = "%064x".format(idx + 1)

    private fun createEngine(players: List<String>, transport: GameTransport = GameTransport.NEARBY_BLE): Pair<GameSessionEngine, GameSession> {
        val engine = GameSessionEngine(
            store = null,
            clockSec = { 1_000L },
            initialValidators = mapOf(GameKind.IMPOSTOR to ImpostorEngine())
        )
        val channelId = if (transport == GameTransport.CIRCLE) "f".repeat(64) else null
        val host = players.first()
        val (lobbyRes, lobbyEnv) = engine.createLobby(
            ownerPubkeyHex = host,
            game = GameKind.IMPOSTOR,
            transport = transport,
            channelId = channelId
        )
        assertTrue(lobbyRes is GameSessionEngine.EngineResult.Accepted)
        assertNotNull(lobbyEnv)
        var session = (lobbyRes as GameSessionEngine.EngineResult.Accepted).session
        for (i in 1 until players.size) {
            val joinRes = engine.applyEnvelope(
                ownerPubkeyHex = host,
                senderPubkeyHex = players[i],
                transport = transport,
                channelId = channelId,
                envelope = GameEnvelope(
                    game = GameKind.IMPOSTOR,
                    sessionId = session.sessionId,
                    seq = 0L,
                    op = GameOp.JOIN
                )
            )
            assertTrue("Join failed for $i: $joinRes", joinRes is GameSessionEngine.EngineResult.Accepted)
            session = (joinRes as GameSessionEngine.EngineResult.Accepted).session
        }
        val startRes = engine.applyEnvelope(
            ownerPubkeyHex = host,
            senderPubkeyHex = host,
            transport = transport,
            channelId = channelId,
            envelope = GameEnvelope(
                game = GameKind.IMPOSTOR,
                sessionId = session.sessionId,
                seq = 1L,
                op = GameOp.START,
                payload = GameSessionEngine.buildStartPayload(session.players)
            )
        )
        assertTrue(startRes is GameSessionEngine.EngineResult.Accepted)
        return engine to (startRes as GameSessionEngine.EngineResult.Accepted).session
    }

    private fun sendMove(
        engine: GameSessionEngine,
        session: GameSession,
        sender: String,
        payload: Map<String, String>
    ): GameSessionEngine.EngineResult {
        val nextSeq = (session.lastSeqByPlayer[sender] ?: -1L) + 1L
        return engine.applyEnvelope(
            ownerPubkeyHex = session.ownerPubkey,
            senderPubkeyHex = sender,
            transport = session.transport,
            channelId = session.channelId,
            envelope = GameEnvelope(
                game = GameKind.IMPOSTOR,
                sessionId = session.sessionId,
                seq = nextSeq,
                op = GameOp.MOVE,
                payload = payload
            )
        )
    }

    @Test
    fun full4PlayerFlowCrewWinsAndNextRoundResets() {
        val players = (0 until 4).map(::pk)
        val host = players.first()
        val (engine, started) = createEngine(players)
        val deal = ImpostorEngine.prepareDeal(
            session = started,
            round = 1,
            commitSeq = (started.lastSeqByPlayer[host] ?: -1L) + 1L,
            requestedDeckId = "food",
            requestedImpostorCount = 2,
            random = SecureRandom.getInstance("SHA1PRNG").apply { setSeed(42L) }
        )!!
        assertEquals(1, deal.hostSecret.impostorPubkeys.size)
        val impostor = deal.hostSecret.impostorPubkeys.single()

        val spoofDeal = sendMove(engine, started, players[1], deal.commitEnvelope.payload)
        assertTrue(spoofDeal is GameSessionEngine.EngineResult.Rejected)

        val dealRes = engine.applyEnvelope(host, host, started.transport, deal.commitEnvelope)
        assertTrue(dealRes is GameSessionEngine.EngineResult.Accepted)
        var session = (dealRes as GameSessionEngine.EngineResult.Accepted).session
        var state = ImpostorEngine.decodeState(session.stateJson)!!
        assertEquals(ImpostorPhase.CLUES, state.phase)
        assertEquals("food", state.deckId)

        val wrongTurn = sendMove(engine, session, state.clueOrder[1], mapOf("kind" to "clue", "round" to "1", "text" to "warm"))
        assertTrue(wrongTurn is GameSessionEngine.EngineResult.Rejected)

        for ((idx, player) in state.clueOrder.withIndex()) {
            val res = sendMove(engine, session, player, mapOf("kind" to "clue", "round" to "1", "text" to "clue $idx"))
            assertTrue("Clue failed for $idx: $res", res is GameSessionEngine.EngineResult.Accepted)
            session = (res as GameSessionEngine.EngineResult.Accepted).session
        }
        state = ImpostorEngine.decodeState(session.stateJson)!!
        assertEquals(ImpostorPhase.VOTING, state.phase)

        val selfVote = sendMove(engine, session, host, mapOf("kind" to "vote", "round" to "1", "target" to host))
        assertTrue(selfVote is GameSessionEngine.EngineResult.Rejected)

        for (player in players) {
            val target = if (player == impostor) players.first { it != impostor } else impostor
            val res = sendMove(engine, session, player, mapOf("kind" to "vote", "round" to "1", "target" to target))
            assertTrue("Vote failed: $res", res is GameSessionEngine.EngineResult.Accepted)
            session = (res as GameSessionEngine.EngineResult.Accepted).session
        }

        val tamperedReveal = ImpostorEngine.buildRevealEnvelope(
            session,
            deal.hostSecret.copy(wordIndex = (deal.hostSecret.wordIndex + 1) % 26),
            (session.lastSeqByPlayer[host] ?: -1L) + 1L
        )
        val tamperRes = engine.applyEnvelope(host, host, session.transport, tamperedReveal)
        assertTrue(tamperRes is GameSessionEngine.EngineResult.Rejected)

        val revealEnv = ImpostorEngine.buildRevealEnvelope(
            session,
            deal.hostSecret,
            (session.lastSeqByPlayer[host] ?: -1L) + 1L
        )
        val revealRes = engine.applyEnvelope(host, host, session.transport, revealEnv)
        assertTrue(revealRes is GameSessionEngine.EngineResult.Accepted)
        session = (revealRes as GameSessionEngine.EngineResult.Accepted).session
        state = ImpostorEngine.decodeState(session.stateJson)!!
        assertEquals(ImpostorPhase.REVEALED, state.phase)
        val rev = state.reveal!!
        assertEquals(ImpostorProtocol.WINNER_CREW, rev.winner)
        assertEquals(impostor, rev.ejectedPubkey)
        assertTrue(rev.verifiedDeal)

        val nextRes = sendMove(engine, session, host, mapOf("kind" to "next_round", "round" to "2"))
        assertTrue(nextRes is GameSessionEngine.EngineResult.Accepted)
        val round2 = ImpostorEngine.decodeState((nextRes as GameSessionEngine.EngineResult.Accepted).session.stateJson)!!
        assertEquals(2, round2.round)
        assertEquals(ImpostorPhase.WAITING_DEAL, round2.phase)
        assertNull(round2.dealHash)
        assertNull(round2.reveal)
    }

    @Test
    fun sevenPlayerTwoImpostorsAndTieWinsForImpostor() {
        val players = (0 until 7).map(::pk)
        val host = players.first()
        val (engine, started) = createEngine(players, GameTransport.CIRCLE)
        val deal = ImpostorEngine.prepareDeal(
            session = started,
            round = 1,
            commitSeq = (started.lastSeqByPlayer[host] ?: -1L) + 1L,
            requestedDeckId = "tech",
            requestedImpostorCount = 2
        )!!
        assertEquals(2, deal.hostSecret.impostorPubkeys.size)
        assertTrue(GameWireCodec.encode(deal.commitEnvelope).toByteArray().size <= GameWireCodec.MAX_GAME_PAYLOAD_BYTES)
        assertTrue(
            GameWireCodec.encode(ImpostorEngine.buildRevealEnvelope(started, deal.hostSecret, 99L))
                .toByteArray().size <= GameWireCodec.MAX_GAME_PAYLOAD_BYTES
        )

        var session = (engine.applyEnvelope(host, host, started.transport, deal.commitEnvelope, started.channelId)
            as GameSessionEngine.EngineResult.Accepted).session
        val clueOrder = ImpostorEngine.decodeState(session.stateJson)!!.clueOrder
        for (p in clueOrder) {
            session = (sendMove(engine, session, p, mapOf("kind" to "clue", "round" to "1", "text" to "signal"))
                as GameSessionEngine.EngineResult.Accepted).session
        }

        val votes = mapOf(
            players[0] to players[1],
            players[1] to players[0],
            players[2] to players[1],
            players[3] to players[0],
            players[4] to players[1],
            players[5] to players[0],
            players[6] to players[2]
        )
        for ((voter, target) in votes) {
            session = (sendMove(engine, session, voter, mapOf("kind" to "vote", "round" to "1", "target" to target))
                as GameSessionEngine.EngineResult.Accepted).session
        }
        val revealEnv = ImpostorEngine.buildRevealEnvelope(session, deal.hostSecret, (session.lastSeqByPlayer[host] ?: -1L) + 1L)
        session = (engine.applyEnvelope(host, host, session.transport, revealEnv, session.channelId)
            as GameSessionEngine.EngineResult.Accepted).session
        val reveal = ImpostorEngine.decodeState(session.stateJson)!!.reveal!!
        assertNull(reveal.ejectedPubkey)
        assertEquals(ImpostorProtocol.WINNER_IMPOSTOR, reveal.winner)
        assertEquals(3, reveal.voteCounts[players[0]])
        assertEquals(3, reveal.voteCounts[players[1]])
    }

    @Test
    fun resignMidRoundNeverDeadlocksClueTurn() {
        val players = (0 until 5).map(::pk)
        val host = players.first()
        val (engine, started) = createEngine(players)
        val deal = ImpostorEngine.prepareDeal(started, 1, (started.lastSeqByPlayer[host] ?: -1L) + 1L, "animals", 1)!!
        var session = (engine.applyEnvelope(host, host, started.transport, deal.commitEnvelope)
            as GameSessionEngine.EngineResult.Accepted).session

        val resigning = ImpostorEngine.decodeState(session.stateJson)!!.clueOrder.first { it != host }
        val resignRes = engine.applyEnvelope(
            ownerPubkeyHex = host,
            senderPubkeyHex = resigning,
            transport = session.transport,
            envelope = GameEnvelope(
                game = GameKind.IMPOSTOR,
                sessionId = session.sessionId,
                seq = (session.lastSeqByPlayer[resigning] ?: -1L) + 1L,
                op = GameOp.RESIGN
            )
        )
        assertTrue(resignRes is GameSessionEngine.EngineResult.Accepted)
        session = (resignRes as GameSessionEngine.EngineResult.Accepted).session
        assertEquals(4, session.players.size)

        val nextActive = ImpostorEngine.decodeState(session.stateJson)!!.activeCluePlayer(session.players)!!
        val remainingOrder = ImpostorEngine.decodeState(session.stateJson)!!.clueOrder.filter { it in session.players }
        assertEquals(remainingOrder.first(), nextActive)
        for (p in remainingOrder) {
            session = (sendMove(engine, session, p, mapOf("kind" to "clue", "round" to "1", "text" to "furry"))
                as GameSessionEngine.EngineResult.Accepted).session
        }
        assertEquals(ImpostorPhase.VOTING, ImpostorEngine.decodeState(session.stateJson)!!.phase)
    }

    @Test
    fun impostorResignMidRoundStillAllowsVerifiedReveal() {
        val players = (0 until 5).map(::pk)
        val host = players.first()
        val (engine, started) = createEngine(players)
        val rng = SecureRandom.getInstance("SHA1PRNG").apply { setSeed(7L) }
        var deal = ImpostorEngine.prepareDeal(
            session = started,
            round = 1,
            commitSeq = (started.lastSeqByPlayer[host] ?: -1L) + 1L,
            requestedDeckId = "animals",
            requestedImpostorCount = 1,
            random = rng
        )!!
        while (host in deal.hostSecret.impostorPubkeys) {
            deal = ImpostorEngine.prepareDeal(
                session = started,
                round = 1,
                commitSeq = (started.lastSeqByPlayer[host] ?: -1L) + 1L,
                requestedDeckId = "animals",
                requestedImpostorCount = 1,
                random = rng
            )!!
        }
        val impostor = deal.hostSecret.impostorPubkeys.single()
        var session = (engine.applyEnvelope(host, host, started.transport, deal.commitEnvelope)
            as GameSessionEngine.EngineResult.Accepted).session

        val resignRes = engine.applyEnvelope(
            ownerPubkeyHex = session.ownerPubkey,
            senderPubkeyHex = impostor,
            transport = session.transport,
            envelope = GameEnvelope(
                game = GameKind.IMPOSTOR,
                sessionId = session.sessionId,
                seq = (session.lastSeqByPlayer[impostor] ?: -1L) + 1L,
                op = GameOp.RESIGN
            )
        )
        assertTrue(resignRes is GameSessionEngine.EngineResult.Accepted)
        session = (resignRes as GameSessionEngine.EngineResult.Accepted).session
        assertEquals(4, session.players.size)

        val remainingOrder = ImpostorEngine.decodeState(session.stateJson)!!.clueOrder.filter { it in session.players }
        for (p in remainingOrder) {
            session = (sendMove(engine, session, p, mapOf("kind" to "clue", "round" to "1", "text" to "wild"))
                as GameSessionEngine.EngineResult.Accepted).session
        }
        for (p in session.players) {
            val target = session.players.first { it != p }
            session = (sendMove(engine, session, p, mapOf("kind" to "vote", "round" to "1", "target" to target))
                as GameSessionEngine.EngineResult.Accepted).session
        }

        val activeHost = session.hostPubkey
        val revealEnv = ImpostorEngine.buildRevealEnvelope(
            session,
            deal.hostSecret,
            (session.lastSeqByPlayer[activeHost] ?: -1L) + 1L
        )
        val revealRes = engine.applyEnvelope(session.ownerPubkey, activeHost, session.transport, revealEnv)
        assertTrue("Reveal must succeed even after impostor resigned: $revealRes", revealRes is GameSessionEngine.EngineResult.Accepted)
        val revealed = ImpostorEngine.decodeState((revealRes as GameSessionEngine.EngineResult.Accepted).session.stateJson)!!
        assertEquals(ImpostorPhase.REVEALED, revealed.phase)
        assertTrue(revealed.reveal!!.verifiedDeal)
        assertEquals(listOf(impostor), revealed.reveal!!.impostors)
    }

    @Test
    fun rejectsRolePacketInsideSharedRoomStateAndNonHostNextRound() {
        val players = (0 until 4).map(::pk)
        val host = players.first()
        val (engine, started) = createEngine(players)
        val roleInRoom = sendMove(
            engine,
            started,
            host,
            mapOf("kind" to "role", "round" to "1", "deck" to "food", "role" to "impostor")
        )
        assertTrue(roleInRoom is GameSessionEngine.EngineResult.Rejected)

        val nonHostNext = sendMove(
            engine,
            started,
            players[1],
            mapOf("kind" to "next_round", "round" to "2")
        )
        assertTrue(nonHostNext is GameSessionEngine.EngineResult.Rejected)
    }

    @Test
    fun wrongEjectionAwardsWinToImpostor() {
        val players = (0 until 4).map(::pk)
        val host = players.first()
        val (engine, started) = createEngine(players)
        val deal = ImpostorEngine.prepareDeal(started, 1, (started.lastSeqByPlayer[host] ?: -1L) + 1L, "places", 1)!!
        val impostor = deal.hostSecret.impostorPubkeys.single()
        val innocent = players.first { it != impostor }
        var session = (engine.applyEnvelope(host, host, started.transport, deal.commitEnvelope)
            as GameSessionEngine.EngineResult.Accepted).session
        for (p in ImpostorEngine.decodeState(session.stateJson)!!.clueOrder) {
            session = (sendMove(engine, session, p, mapOf("kind" to "clue", "round" to "1", "text" to "busy"))
                as GameSessionEngine.EngineResult.Accepted).session
        }
        for (p in players) {
            val target = if (p == innocent) impostor else innocent
            session = (sendMove(engine, session, p, mapOf("kind" to "vote", "round" to "1", "target" to target))
                as GameSessionEngine.EngineResult.Accepted).session
        }
        val revealEnv = ImpostorEngine.buildRevealEnvelope(session, deal.hostSecret, (session.lastSeqByPlayer[host] ?: -1L) + 1L)
        session = (engine.applyEnvelope(host, host, session.transport, revealEnv)
            as GameSessionEngine.EngineResult.Accepted).session
        val reveal = ImpostorEngine.decodeState(session.stateJson)!!.reveal!!
        assertEquals(innocent, reveal.ejectedPubkey)
        assertEquals(ImpostorProtocol.WINNER_IMPOSTOR, reveal.winner)
        assertEquals(GameSessionStatus.ACTIVE, session.status)
    }
}
