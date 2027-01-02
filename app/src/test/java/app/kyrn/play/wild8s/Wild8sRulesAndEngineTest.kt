package app.kyrn.play.wild8s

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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import kotlin.random.Random

class Wild8sRulesAndEngineTest {
    private val engine = Wild8sEngine()
    private val sid = "%032x".format(88)
    private fun pk(idx: Int): String = "%064x".format(idx + 1)

    private fun activeSession(players: List<String>, stateJson: String? = null): GameSession =
        GameSession(
            sessionId = sid,
            ownerPubkey = players.first(),
            game = GameKind.WILD_8S,
            transport = GameTransport.NEARBY_BLE,
            channelId = null,
            hostPubkey = players.first(),
            players = players,
            status = GameSessionStatus.ACTIVE,
            lastSeqByPlayer = mapOf(players.first() to 1L),
            turnIndex = 0,
            createdAtSec = 100L,
            updatedAtSec = 100L,
            stateJson = stateJson
        )

    private fun moveEnv(seq: Long, payload: Map<String, String>): GameEnvelope =
        GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.WILD_8S,
            sessionId = sid,
            seq = seq,
            op = GameOp.MOVE,
            payload = payload
        )

    private fun cardOf(color: Wild8sColor?, kind: Wild8sCardKind, occurrence: Int = 0): Wild8sCard {
        val matches = Wild8sCard.allCards().filter { it.color == color && it.kind == kind }
        return matches[occurrence]
    }

    private fun buildTestHand(
        players: List<String>,
        holder: String,
        cards: List<Int>
    ): Pair<Wild8sPrivateHand, String> {
        val salt = ByteArray(32) { 0x42 }
        val padded = ArrayList<Int>(Wild8sProtocol.INITIAL_HAND_SIZE).apply {
            addAll(cards)
            var candidate = 0
            while (size < Wild8sProtocol.INITIAL_HAND_SIZE) {
                if (candidate !in this) add(candidate)
                candidate++
            }
        }
        val toks = padded.mapIndexed { slot, cardId ->
            Wild8sProtocol.deriveCardTokenHex(sid, 1, 0, holder, cardId, slot, salt)
        }
        val root = Wild8sProtocol.computeBatchRootHex(sid, 1, 0, holder, padded, toks)!!
        val hand = Wild8sPrivateHand(
            sessionId = sid,
            round = 1,
            dealCommit = "a".repeat(64),
            cards = padded,
            initialCards = padded,
            initialTokens = toks
        )
        return hand to root
    }

    private fun playingStateWithHands(
        players: List<String>,
        topCard: Wild8sCard,
        cardsByPlayer: Map<String, List<Int>> = emptyMap(),
        activeColor: Wild8sColor = topCard.color ?: Wild8sColor.RED,
        turnPlayer: String = players.first(),
        counts: Map<String, Int> = players.associateWith { 5 },
        drawPileCount: Int = 40,
        discardPile: List<Int> = listOf(topCard.id),
        direction: Int = 1,
        calledLast: Set<String> = emptySet(),
        drawGrantSeq: Int = 0
    ): Pair<Wild8sState, Map<String, Wild8sPrivateHand>> {
        val hands = LinkedHashMap<String, Wild8sPrivateHand>()
        val roots = LinkedHashMap<String, String>()
        val masks = LinkedHashMap<String, Int>()
        for (p in players) {
            val (h, r) = buildTestHand(players, p, cardsByPlayer[p].orEmpty())
            hands[p] = h
            roots[p] = r
            masks[p] = 0
        }
        val state = Wild8sState(
            round = 1,
            phase = Wild8sPhase.PLAYING,
            dealCommit = "a".repeat(64),
            topCardId = topCard.id,
            activeColor = activeColor,
            direction = direction,
            turnPlayer = turnPlayer,
            awaitingDrawFor = null,
            awaitingDrawCount = 0,
            awaitingDrawReason = null,
            drawPileCount = drawPileCount,
            discardPile = discardPile,
            handCounts = counts,
            calledLastCard = calledLast,
            drawGrantSeq = drawGrantSeq,
            winnerPubkey = null,
            lastActionText = "Test",
            reshuffleCount = 0,
            handRoots = roots,
            initialUsedMask = masks
        )
        return state to hands
    }

    private fun playEnv(
        seq: Long,
        holder: String,
        hand: Wild8sPrivateHand,
        cardId: Int,
        chosenColor: Wild8sColor? = null,
        callLastCard: Boolean = false
    ): GameEnvelope {
        val proof = hand.proofForCard(holder, cardId)!!
        return moveEnv(
            seq,
            Wild8sEngine.buildPlayPayload(
                round = hand.round,
                cardId = cardId,
                proof = proof,
                chosenColor = chosenColor,
                callLastCard = callLastCard
            )
        )
    }

    @Test
    fun deckBijectionCovers108UniqueStandardCards() {
        val all = Wild8sCard.allCards()
        assertEquals(108, all.size)
        assertEquals((0..107).toList(), all.map { it.id })
        assertNull(Wild8sCard.fromId(-1))
        assertNull(Wild8sCard.fromId(108))

        for (color in Wild8sColor.entries) {
            val colored = all.filter { it.color == color }
            assertEquals(25, colored.size)
            assertEquals(1, colored.count { it.kind == Wild8sCardKind.ZERO })
            for (kind in listOf(
                Wild8sCardKind.ONE, Wild8sCardKind.TWO, Wild8sCardKind.THREE,
                Wild8sCardKind.FOUR, Wild8sCardKind.FIVE, Wild8sCardKind.SIX,
                Wild8sCardKind.SEVEN, Wild8sCardKind.EIGHT, Wild8sCardKind.NINE,
                Wild8sCardKind.SKIP, Wild8sCardKind.REVERSE, Wild8sCardKind.DRAW_TWO
            )) {
                assertEquals(2, colored.count { it.kind == kind })
            }
        }
        assertEquals(4, all.count { it.kind == Wild8sCardKind.WILD && it.color == null })
        assertEquals(4, all.count { it.kind == Wild8sCardKind.WILD_DRAW_FOUR && it.color == null })
    }

    @Test
    fun dealCommitInitializesHandsAndNeverOpensWithWildDrawFour() {
        val players = (0 until 4).map(::pk)
        val base = activeSession(players)
        val deal = Wild8sEngine.prepareDeal(base, 1, 2L, SecureRandom.getInstance("SHA1PRNG").apply {
            setSeed(byteArrayOf(1, 2, 3, 4))
        })!!

        val topCard = Wild8sCard.fromId(deal.commitEnvelope.payload["top"]!!.toInt())!!
        assertTrue(topCard.kind != Wild8sCardKind.WILD_DRAW_FOUR)
        assertTrue(
            Wild8sProtocol.verifyDealCommit(
                expectedCommitHex = deal.commitEnvelope.payload["commit"]!!,
                sessionId = sid,
                round = 1,
                deckOrder = deal.hostDeck.deckOrder,
                saltHex = deal.hostDeck.saltHex
            )
        )

        val res = engine.validateMove(base, players.first(), deal.commitEnvelope)
        assertTrue(res is MoveValidationResult.Accepted)
        val decoded = Wild8sEngine.decodeState((res as MoveValidationResult.Accepted).nextStateJson)!!
        assertEquals(Wild8sPhase.PLAYING, decoded.phase)
        assertEquals(108 - 4 * 7 - 1, decoded.drawPileCount)
        assertEquals(players.associateWith { 7 }, decoded.handCounts)
        assertEquals(7, deal.hostHand.cards.size)
        assertEquals(3, deal.peerHandEnvelopes.size)
        val allDealt = deal.hostHand.cards.toMutableList()
        deal.peerHandEnvelopes.values.forEach { env ->
            allDealt.addAll(env.payload["cards"]!!.split(',').map { it.toInt() })
        }
        allDealt.add(topCard.id)
        assertEquals(allDealt.size, allDealt.distinct().size)
    }

    @Test
    fun legalAndIllegalPlaysAndOutOfTurnRejection() {
        val players = (0 until 3).map(::pk)
        val top = cardOf(Wild8sColor.RED, Wild8sCardKind.FIVE)
        val redTwo = cardOf(Wild8sColor.RED, Wild8sCardKind.TWO)
        val blueFive = cardOf(Wild8sColor.BLUE, Wild8sCardKind.FIVE)
        val greenSeven = cardOf(Wild8sColor.GREEN, Wild8sCardKind.SEVEN)
        val (state, hands) = playingStateWithHands(
            players,
            top,
            cardsByPlayer = mapOf(
                players[0] to listOf(redTwo.id, blueFive.id, greenSeven.id, top.id),
                players[1] to listOf(redTwo.id)
            )
        )
        val session = activeSession(players, Wild8sEngine.encodeState(state))
        val h0 = hands[players[0]]!!
        val h1 = hands[players[1]]!!

        val okColor = engine.validateMove(session, players[0], playEnv(2L, players[0], h0, redTwo.id))
        assertTrue(okColor is MoveValidationResult.Accepted)

        val okRank = engine.validateMove(session, players[0], playEnv(2L, players[0], h0, blueFive.id))
        assertTrue(okRank is MoveValidationResult.Accepted)

        val badMismatch = engine.validateMove(session, players[0], playEnv(2L, players[0], h0, greenSeven.id))
        assertTrue(badMismatch is MoveValidationResult.Rejected)

        val outOfTurn = engine.validateMove(session, players[1], playEnv(2L, players[1], h1, redTwo.id))
        assertTrue(outOfTurn is MoveValidationResult.Rejected)

        val replay = engine.validateMove(session, players[0], playEnv(2L, players[0], h0, top.id))
        assertTrue(replay is MoveValidationResult.Rejected)

        val badColorFlag = engine.validateMove(session, players[0], playEnv(2L, players[0], h0, redTwo.id, chosenColor = Wild8sColor.BLUE))
        assertTrue(badColorFlag is MoveValidationResult.Rejected)
    }

    @Test
    fun skipAndReverseBehaviorsInTwoAndMultiPlayer() {
        val top = cardOf(Wild8sColor.RED, Wild8sCardKind.ONE)
        val redSkip = cardOf(Wild8sColor.RED, Wild8sCardKind.SKIP)
        val redRev = cardOf(Wild8sColor.RED, Wild8sCardKind.REVERSE)

        val p3 = (0 until 3).map(::pk)
        val (st3, h3) = playingStateWithHands(p3, top, cardsByPlayer = mapOf(p3[0] to listOf(redSkip.id, redRev.id)))
        val s3 = activeSession(p3, Wild8sEngine.encodeState(st3))
        val skipRes = engine.validateMove(s3, p3[0], playEnv(2L, p3[0], h3[p3[0]]!!, redSkip.id)) as MoveValidationResult.Accepted
        assertEquals(p3[2], Wild8sEngine.decodeState(skipRes.nextStateJson)!!.turnPlayer)

        val rev3Res = engine.validateMove(s3, p3[0], playEnv(2L, p3[0], h3[p3[0]]!!, redRev.id)) as MoveValidationResult.Accepted
        val rev3State = Wild8sEngine.decodeState(rev3Res.nextStateJson)!!
        assertEquals(-1, rev3State.direction)
        assertEquals(p3[2], rev3State.turnPlayer)

        val p2 = (0 until 2).map(::pk)
        val (st2, h2) = playingStateWithHands(p2, top, cardsByPlayer = mapOf(p2[0] to listOf(redRev.id)))
        val s2 = activeSession(p2, Wild8sEngine.encodeState(st2))
        val rev2Res = engine.validateMove(s2, p2[0], playEnv(2L, p2[0], h2[p2[0]]!!, redRev.id)) as MoveValidationResult.Accepted
        val rev2State = Wild8sEngine.decodeState(rev2Res.nextStateJson)!!
        assertEquals(-1, rev2State.direction)
        assertEquals(p2[0], rev2State.turnPlayer)
    }

    @Test
    fun drawTwoWildDrawFourAndReshuffleGrantFlow() {
        val p3 = (0 until 3).map(::pk)
        val top = cardOf(Wild8sColor.YELLOW, Wild8sCardKind.THREE)
        val yDraw2 = cardOf(Wild8sColor.YELLOW, Wild8sCardKind.DRAW_TWO)
        val wd4 = cardOf(null, Wild8sCardKind.WILD_DRAW_FOUR)

        val (st0, h0) = playingStateWithHands(p3, top, cardsByPlayer = mapOf(p3[0] to listOf(yDraw2.id, wd4.id)))
        val s0 = activeSession(p3, Wild8sEngine.encodeState(st0))
        val noColor = engine.validateMove(s0, p3[0], playEnv(2L, p3[0], h0[p3[0]]!!, wd4.id))
        assertTrue(noColor is MoveValidationResult.Rejected)

        val d2Res = engine.validateMove(s0, p3[0], playEnv(2L, p3[0], h0[p3[0]]!!, yDraw2.id)) as MoveValidationResult.Accepted
        val d2State = Wild8sEngine.decodeState(d2Res.nextStateJson)!!
        assertEquals(p3[1], d2State.awaitingDrawFor)
        assertEquals(2, d2State.awaitingDrawCount)

        val s1 = s0.copy(stateJson = d2Res.nextStateJson)
        val dummyRoot = "f".repeat(64)
        val nonHostGrant = engine.validateMove(
            s1, p3[1],
            moveEnv(3L, mapOf("kind" to "draw_grant", "round" to "1", "to" to p3[1], "count" to "2", "dseq" to "1", "croot" to dummyRoot))
        )
        assertTrue(nonHostGrant is MoveValidationResult.Rejected)

        val grantRes = engine.validateMove(
            s1, p3[0],
            moveEnv(3L, mapOf("kind" to "draw_grant", "round" to "1", "to" to p3[1], "count" to "2", "dseq" to "1", "croot" to dummyRoot))
        ) as MoveValidationResult.Accepted
        val afterGrant = Wild8sEngine.decodeState(grantRes.nextStateJson)!!
        assertNull(afterGrant.awaitingDrawFor)
        assertEquals(7, afterGrant.handCounts[p3[1]])
        assertEquals(p3[2], afterGrant.turnPlayer)
        assertEquals(1, afterGrant.drawGrantSeq)

        val discard = (0..10).map { it }
        val (lowDeckState, hLow) = playingStateWithHands(
            players = p3,
            topCard = Wild8sCard.fromId(10)!!,
            cardsByPlayer = mapOf(p3[0] to listOf(wd4.id)),
            turnPlayer = p3[0],
            drawPileCount = 1,
            discardPile = discard
        )
        val lowSession = activeSession(p3, Wild8sEngine.encodeState(lowDeckState))
        val wd4Play = engine.validateMove(
            lowSession, p3[0],
            playEnv(4L, p3[0], hLow[p3[0]]!!, wd4.id, chosenColor = Wild8sColor.GREEN)
        ) as MoveValidationResult.Accepted
        val wd4State = Wild8sEngine.decodeState(wd4Play.nextStateJson)!!
        assertEquals(Wild8sColor.GREEN, wd4State.activeColor)
        assertEquals(4, wd4State.awaitingDrawCount)

        val deckOrder = (0 until 108).toMutableList()
        val hostDeck = Wild8sHostDeck(sid, 1, deckOrder, nextDrawIndex = 107, saltHex = "b".repeat(64))
        val prepared = Wild8sEngine.prepareDrawGrant(
            lowSession.copy(stateJson = wd4Play.nextStateJson),
            wd4State,
            hostDeck,
            grantSeq = 5L
        )!!
        assertEquals(4, prepared.drawnCards.size)
        assertEquals(4, prepared.drawnTokens.size)
        assertNotNull(prepared.privateDrawEnvelope)
        assertTrue(Wild8sProtocol.isValidFullDeck(prepared.nextHostDeck.deckOrder))

        val reshuffleGrant = engine.validateMove(
            lowSession.copy(stateJson = wd4Play.nextStateJson),
            p3[0],
            prepared.grantEnvelope
        ) as MoveValidationResult.Accepted
        val afterReshuffle = Wild8sEngine.decodeState(reshuffleGrant.nextStateJson)!!
        assertEquals(1, afterReshuffle.reshuffleCount)
        assertEquals(1, afterReshuffle.discardPile.size)
        assertEquals(wd4.id, afterReshuffle.topCardId)
        assertEquals(p3[2], afterReshuffle.turnPlayer)
    }

    @Test
    fun lastCardCatchWinAndNextRoundFlow() {
        val p3 = (0 until 3).map(::pk)
        val top = cardOf(Wild8sColor.BLUE, Wild8sCardKind.FOUR)
        val blueSix = cardOf(Wild8sColor.BLUE, Wild8sCardKind.SIX)
        val blueSeven = cardOf(Wild8sColor.BLUE, Wild8sCardKind.SEVEN)

        val (st0, h0) = playingStateWithHands(p3, top, cardsByPlayer = mapOf(p3[0] to listOf(blueSix.id, blueSeven.id)), counts = p3.associateWith { 2 })
        val s0 = activeSession(p3, Wild8sEngine.encodeState(st0))
        val forgotRes = engine.validateMove(s0, p3[0], playEnv(2L, p3[0], h0[p3[0]]!!, blueSix.id)) as MoveValidationResult.Accepted
        val forgotState = Wild8sEngine.decodeState(forgotRes.nextStateJson)!!
        assertEquals(1, forgotState.handCounts[p3[0]])
        assertFalse(p3[0] in forgotState.calledLastCard)

        val s1 = s0.copy(stateJson = forgotRes.nextStateJson)
        val catchRes = engine.validateMove(s1, p3[2], moveEnv(3L, mapOf("kind" to "catch", "round" to "1", "target" to p3[0]))) as MoveValidationResult.Accepted
        val catchState = Wild8sEngine.decodeState(catchRes.nextStateJson)!!
        assertEquals(p3[0], catchState.awaitingDrawFor)
        assertEquals(2, catchState.awaitingDrawCount)
        assertEquals(p3[1], catchState.turnPlayer)

        val catchGrant = engine.validateMove(
            s1.copy(stateJson = catchRes.nextStateJson), p3[0],
            moveEnv(4L, mapOf("kind" to "draw_grant", "round" to "1", "to" to p3[0], "count" to "2", "dseq" to "1", "croot" to "d".repeat(64)))
        ) as MoveValidationResult.Accepted
        val afterCatch = Wild8sEngine.decodeState(catchGrant.nextStateJson)!!
        assertEquals(3, afterCatch.handCounts[p3[0]])
        assertEquals(p3[1], afterCatch.turnPlayer)

        val safeRes = engine.validateMove(s0, p3[0], playEnv(2L, p3[0], h0[p3[0]]!!, blueSix.id, callLastCard = true)) as MoveValidationResult.Accepted
        val safeSession = s0.copy(stateJson = safeRes.nextStateJson)
        val badCatch = engine.validateMove(safeSession, p3[2], moveEnv(3L, mapOf("kind" to "catch", "round" to "1", "target" to p3[0])))
        assertTrue(badCatch is MoveValidationResult.Rejected)

        val (winState, hWin) = playingStateWithHands(p3, top, cardsByPlayer = mapOf(p3[0] to listOf(blueSeven.id)), turnPlayer = p3[0], counts = mapOf(p3[0] to 1, p3[1] to 3, p3[2] to 3))
        val winSession = activeSession(p3, Wild8sEngine.encodeState(winState))
        val winRes = engine.validateMove(winSession, p3[0], playEnv(5L, p3[0], hWin[p3[0]]!!, blueSeven.id)) as MoveValidationResult.Accepted
        val over = Wild8sEngine.decodeState(winRes.nextStateJson)!!
        assertEquals(Wild8sPhase.ROUND_OVER, over.phase)
        assertEquals(p3[0], over.winnerPubkey)

        val nonHostNext = engine.validateMove(winSession.copy(stateJson = winRes.nextStateJson), p3[1], moveEnv(6L, mapOf("kind" to "next_round", "round" to "2")))
        assertTrue(nonHostNext is MoveValidationResult.Rejected)

        val hostNext = engine.validateMove(winSession.copy(stateJson = winRes.nextStateJson), p3[0], moveEnv(6L, mapOf("kind" to "next_round", "round" to "2"))) as MoveValidationResult.Accepted
        val r2 = Wild8sEngine.decodeState(hostNext.nextStateJson)!!
        assertEquals(2, r2.round)
        assertEquals(Wild8sPhase.WAITING_DEAL, r2.phase)
    }

    @Test
    fun rejectsForgedCardsOpponentProofsAndSlotReplayAndVerifiesDealReveal() {
        val players = (0 until 3).map(::pk)
        val base = activeSession(players)
        val deal = Wild8sEngine.prepareDeal(base, 1, 2L, SecureRandom.getInstance("SHA1PRNG").apply {
            setSeed(byteArrayOf(7, 8, 9, 10))
        })!!
        val dealt = engine.validateMove(base, players[0], deal.commitEnvelope) as MoveValidationResult.Accepted
        val s1 = base.copy(stateJson = dealt.nextStateJson)
        val st1 = Wild8sEngine.decodeState(s1.stateJson)!!

        val forgedNoProof = engine.validateMove(
            s1, players[0],
            moveEnv(3L, mapOf("kind" to "play", "round" to "1", "card" to "104", "color" to "r"))
        )
        assertTrue(forgedNoProof is MoveValidationResult.Rejected)

        val forgedBadProof = engine.validateMove(
            s1, players[0],
            moveEnv(
                3L,
                mapOf(
                    "kind" to "play", "round" to "1", "card" to "104", "color" to "r",
                    "dseq" to "0", "slot" to "0", "tok" to "1".repeat(32),
                    "proof" to listOf("2".repeat(64), "3".repeat(64), "4".repeat(64)).joinToString(",")
                )
            )
        )
        assertTrue(forgedBadProof is MoveValidationResult.Rejected)

        val p1Hand = Wild8sEngine.validatePrivateHand(
            players[1], players[0], GameTransport.NEARBY_BLE, s1, deal.peerHandEnvelopes[players[1]]!!
        ).first!!
        val p1Card = p1Hand.cards.first()
        val p1Proof = p1Hand.proofForCard(players[1], p1Card)!!
        val stolenProof = engine.validateMove(
            s1, players[0],
            moveEnv(
                3L,
                Wild8sEngine.buildPlayPayload(
                    1, p1Card, p1Proof,
                    chosenColor = if (Wild8sCard.fromId(p1Card)!!.kind.isWild) Wild8sColor.RED else null
                )
            )
        )
        assertTrue(stolenProof is MoveValidationResult.Rejected)

        val topCard = Wild8sCard.fromId(st1.topCardId!!)!!
        val playableFromHost = deal.hostHand.cards.firstOrNull {
            Wild8sCard.fromId(it)!!.canPlayOn(topCard, st1.activeColor!!)
        }
        if (playableFromHost != null) {
            val proof = deal.hostHand.proofForCard(players[0], playableFromHost)!!
            val chosen = if (Wild8sCard.fromId(playableFromHost)!!.kind.isWild) Wild8sColor.RED else null
            val ok = engine.validateMove(
                s1, players[0],
                moveEnv(3L, Wild8sEngine.buildPlayPayload(1, playableFromHost, proof, chosenColor = chosen))
            ) as MoveValidationResult.Accepted
            val afterState = Wild8sEngine.decodeState(ok.nextStateJson)!!
            val fakeReshuffled = afterState.copy(
                turnPlayer = players[0],
                topCardId = st1.topCardId,
                activeColor = st1.activeColor,
                discardPile = listOf(st1.topCardId!!)
            )
            val replaySlot = engine.validateMove(
                s1.copy(stateJson = Wild8sEngine.encodeState(fakeReshuffled)),
                players[0],
                moveEnv(4L, Wild8sEngine.buildPlayPayload(1, playableFromHost, proof, chosenColor = chosen))
            )
            assertTrue(replaySlot is MoveValidationResult.Rejected)
        }

        val roundOverState = st1.copy(phase = Wild8sPhase.ROUND_OVER, winnerPubkey = players[0], turnPlayer = null)
        val roundOverSession = s1.copy(stateJson = Wild8sEngine.encodeState(roundOverState))
        val revealEnv = Wild8sEngine.buildDealRevealEnvelope(roundOverSession, deal.hostDeck, 9L)
        val tamperedReveal = revealEnv.copy(payload = revealEnv.payload + ("salt" to "0".repeat(64)))
        assertTrue(engine.validateMove(roundOverSession, players[0], tamperedReveal) is MoveValidationResult.Rejected)

        val decoyDeck = (0 until 108).toList()
        val decoySaltBytes = ByteArray(32) { 0x55 }
        val decoySaltHex = Wild8sProtocol.bytesToHex(decoySaltBytes)
        val decoyCommit = Wild8sProtocol.computeDealCommitHex(sid, 1, decoyDeck, decoySaltBytes)
        val decoySession = s1.copy(stateJson = Wild8sEngine.encodeState(roundOverState.copy(dealCommit = decoyCommit)))
        val decoyReveal = moveEnv(9L, mapOf("kind" to "deal_reveal", "round" to "1", "deck" to decoyDeck.joinToString(","), "salt" to decoySaltHex))
        assertTrue(engine.validateMove(decoySession, players[0], decoyReveal) is MoveValidationResult.Rejected)

        val verified = engine.validateMove(roundOverSession, players[0], revealEnv) as MoveValidationResult.Accepted
        assertTrue(Wild8sEngine.decodeState(verified.nextStateJson)!!.dealVerified)

        val maxGrants = (1..108).associateWith { idx ->
            Wild8sDrawGrantRecord(
                owner = players[idx % players.size],
                root = "%064x".format(idx),
                count = 1,
                usedMask = 0
            )
        }
        val heavyState = st1.copy(drawGrants = maxGrants)
        val heavyJson = Wild8sEngine.encodeState(heavyState)
        assertNotNull("108 single-card grants must fit inside MAX_STATE_JSON_CHARS", heavyJson)
        assertTrue(heavyJson!!.length < app.kyrn.play.core.GameSessionStore.MAX_STATE_JSON_CHARS)
        val decodedHeavy = Wild8sEngine.decodeState(heavyJson)
        assertNotNull(decodedHeavy)
        assertEquals(108, decodedHeavy!!.drawGrants.size)
        assertEquals(maxGrants[108], decodedHeavy.drawGrants[108])
    }

    @Test
    fun resignReconcilesWild8sTurnDrawAndHostResetWithoutDeadlock() {
        val p3 = (0 until 3).map(::pk)
        val coreEngine = app.kyrn.play.core.GameSessionEngine(
            store = null,
            clockSec = { 1_000L },
            initialValidators = mapOf(GameKind.WILD_8S to Wild8sEngine())
        )
        coreEngine.createLobby(p3[0], GameKind.WILD_8S, GameTransport.NEARBY_BLE, sessionId = sid)
        coreEngine.applyEnvelope(p3[0], p3[1], GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 0L, op = GameOp.JOIN))
        coreEngine.applyEnvelope(p3[0], p3[2], GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 0L, op = GameOp.JOIN))
        val started = (coreEngine.applyEnvelope(
            p3[0], p3[0], GameTransport.NEARBY_BLE,
            GameEnvelope(
                game = GameKind.WILD_8S, sessionId = sid, seq = 1L, op = GameOp.START,
                payload = app.kyrn.play.core.GameSessionEngine.buildStartPayload(p3)
            )
        ) as app.kyrn.play.core.GameSessionEngine.EngineResult.Accepted).session
        val deal = Wild8sEngine.prepareDeal(started, 1, 2L)!!
        coreEngine.applyEnvelope(p3[0], p3[0], GameTransport.NEARBY_BLE, deal.commitEnvelope)

        val afterHostResign = (coreEngine.applyEnvelope(
            p3[0], p3[0], GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.WILD_8S, sessionId = sid, seq = 3L, op = GameOp.RESIGN)
        ) as app.kyrn.play.core.GameSessionEngine.EngineResult.Accepted).session
        assertEquals(p3[1], afterHostResign.hostPubkey)
        val resetState = Wild8sEngine.decodeState(afterHostResign.stateJson)!!
        assertEquals(Wild8sPhase.WAITING_DEAL, resetState.phase)
        assertEquals(2, resetState.round)

        val deal2 = Wild8sEngine.prepareDeal(afterHostResign, 2, 1L)!!
        val dealt2 = coreEngine.applyEnvelope(p3[0], p3[1], GameTransport.NEARBY_BLE, deal2.commitEnvelope)
        assertTrue(dealt2 is app.kyrn.play.core.GameSessionEngine.EngineResult.Accepted)

        val sid2 = "%032x".format(89)
        coreEngine.createLobby(p3[0], GameKind.WILD_8S, GameTransport.NEARBY_BLE, sessionId = sid2)
        coreEngine.applyEnvelope(p3[0], p3[1], GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.WILD_8S, sessionId = sid2, seq = 0L, op = GameOp.JOIN))
        coreEngine.applyEnvelope(p3[0], p3[2], GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.WILD_8S, sessionId = sid2, seq = 0L, op = GameOp.JOIN))
        val stB = (coreEngine.applyEnvelope(
            p3[0], p3[0], GameTransport.NEARBY_BLE,
            GameEnvelope(
                game = GameKind.WILD_8S, sessionId = sid2, seq = 1L, op = GameOp.START,
                payload = app.kyrn.play.core.GameSessionEngine.buildStartPayload(p3)
            )
        ) as app.kyrn.play.core.GameSessionEngine.EngineResult.Accepted).session
        val dealB = Wild8sEngine.prepareDeal(stB, 1, 2L)!!
        coreEngine.applyEnvelope(p3[0], p3[0], GameTransport.NEARBY_BLE, dealB.commitEnvelope)
        val afterNonHostResign = (coreEngine.applyEnvelope(
            p3[0], p3[1], GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.WILD_8S, sessionId = sid2, seq = 1L, op = GameOp.RESIGN)
        ) as app.kyrn.play.core.GameSessionEngine.EngineResult.Accepted).session
        val stAfterB = Wild8sEngine.decodeState(afterNonHostResign.stateJson)!!
        assertFalse(stAfterB.handCounts.containsKey(p3[1]))
        assertEquals(p3[0], stAfterB.turnPlayer)
    }

    @Test
    fun offlineBotGameSimulatesCleanlyToCompletion() {
        val rng = Random(20270101L)
        var state = Wild8sBot.newGame(botCount = 3, round = 1, random = rng)
        var steps = 0
        while (!state.isRoundOver && steps < 400) {
            for (bot in state.players.filter { !it.isHuman }) {
                if (state.canHumanCatch(bot.id)) {
                    state = Wild8sBot.humanCatch(state, bot.id, rng)
                }
            }
            state = if (state.isHumanTurn) {
                val legal = Wild8sBot.playableCards(state, state.humanPlayer)
                if (legal.isEmpty()) {
                    Wild8sBot.humanDraw(state, rng)
                } else {
                    val card = Wild8sCard.fromId(legal.first())!!
                    Wild8sBot.humanPlayCard(
                        state = state,
                        cardId = card.id,
                        chosenColor = if (card.kind.isWild) Wild8sColor.RED else null,
                        callLastCard = state.humanPlayer.hand.size == 2,
                        random = rng
                    )
                }
            } else {
                Wild8sBot.stepBotTurn(state, rng)
            }
            steps++
        }
        assertTrue("Expected bot game to finish within 400 steps (got $steps)", state.isRoundOver)
        assertNotNull(state.winnerId)
    }
}
