package app.kyrn.play.wild8s

import app.kyrn.play.core.GameEnvelope
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameMoveValidator
import app.kyrn.play.core.GameOp
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameSessionStore
import app.kyrn.play.core.GameTransport
import app.kyrn.play.core.GameWireCodec
import app.kyrn.play.core.MoveValidationResult
import app.kyrn.play.core.ResignReconciliation
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.security.SecureRandom
import java.util.Base64
import java.util.TreeMap

class Wild8sEngine : GameMoveValidator {
    override fun validateMove(
        session: GameSession,
        senderPubkey: String,
        envelope: GameEnvelope
    ): MoveValidationResult {
        if (session.game != GameKind.WILD_8S) {
            return MoveValidationResult.Rejected("Wrong game kind")
        }
        if (envelope.op != GameOp.MOVE) {
            return MoveValidationResult.Rejected("Expected MOVE op")
        }
        if (session.status != GameSessionStatus.ACTIVE) {
            return MoveValidationResult.Rejected("Session is not active")
        }
        val sender = senderPubkey.trim().lowercase()
        if (!Wild8sProtocol.HEX64.matches(sender) || sender !in session.players) {
            return MoveValidationResult.Rejected("Sender not in session")
        }

        val state = if (session.stateJson == null) {
            Wild8sState()
        } else {
            decodeState(session.stateJson)
                ?: return MoveValidationResult.Rejected("Corrupt wild8s state")
        }

        val payload = envelope.payload
        return when (payload["kind"]) {
            Wild8sProtocol.KIND_HAND_DEAL,
            Wild8sProtocol.KIND_DRAW_CARDS ->
                MoveValidationResult.Rejected("Private envelopes must not enter shared room state")
            Wild8sProtocol.KIND_DEAL_COMMIT ->
                applyDealCommit(session, state, sender, payload)
            Wild8sProtocol.KIND_PLAY ->
                applyPlay(session, state, sender, payload)
            Wild8sProtocol.KIND_DRAW_REQ ->
                applyDrawReq(session, state, sender, payload)
            Wild8sProtocol.KIND_DRAW_GRANT ->
                applyDrawGrant(session, state, sender, payload)
            Wild8sProtocol.KIND_CATCH ->
                applyCatch(session, state, sender, payload)
            Wild8sProtocol.KIND_DEAL_REVEAL ->
                applyDealReveal(session, state, sender, payload)
            Wild8sProtocol.KIND_NEXT_ROUND ->
                applyNextRound(session, state, sender, payload)
            else ->
                MoveValidationResult.Rejected("Unknown wild8s move kind")
        }
    }

    override fun onPlayerResigned(
        session: GameSession,
        resignedPubkey: String,
        remainingPlayers: List<String>,
        nextHostPubkey: String
    ): ResignReconciliation? {
        val state = session.stateJson?.let(::decodeState) ?: return ResignReconciliation(nextTurnIndex = 0)
        if (state.phase != Wild8sPhase.PLAYING) {
            return ResignReconciliation(nextTurnIndex = 0)
        }
        if (resignedPubkey == session.hostPubkey) {
            if (state.round >= Wild8sProtocol.MAX_ROUND) {
                return ResignReconciliation(nextTurnIndex = 0, completed = true)
            }
            val reset = Wild8sState(
                round = state.round + 1,
                phase = Wild8sPhase.WAITING_DEAL,
                lastActionText = Wild8sProtocol.sanitizeActionText("Host left · Waiting for round ${state.round + 1} deal")
            )
            return ResignReconciliation(
                nextStateJson = encodeState(reset),
                nextTurnIndex = 0
            )
        }

        val nextCounts = TreeMap(state.handCounts).apply { remove(resignedPubkey) }
        val nextLastCalled = state.calledLastCard.filterTo(LinkedHashSet()) { it != resignedPubkey }
        val nextHandRoots = LinkedHashMap(state.handRoots).apply { remove(resignedPubkey) }
        val nextInitialUsed = LinkedHashMap(state.initialUsedMask).apply { remove(resignedPubkey) }
        val nextDrawGrants = LinkedHashMap<Int, Wild8sDrawGrantRecord>()
        for ((dseq, grant) in state.drawGrants) {
            if (grant.owner != resignedPubkey) {
                nextDrawGrants[dseq] = grant
            }
        }

        val nextTurnPlayer = if (state.turnPlayer == resignedPubkey || state.turnPlayer !in remainingPlayers) {
            val candidate = advancePlayer(session.players, resignedPubkey, state.direction, steps = 1)
            if (candidate in remainingPlayers) candidate else remainingPlayers.first()
        } else {
            state.turnPlayer!!
        }

        val clearAwait = state.awaitingDrawFor == resignedPubkey
        val nextState = state.copy(
            turnPlayer = nextTurnPlayer,
            awaitingDrawFor = if (clearAwait) null else state.awaitingDrawFor,
            awaitingDrawCount = if (clearAwait) 0 else state.awaitingDrawCount,
            awaitingDrawReason = if (clearAwait) null else state.awaitingDrawReason,
            handCounts = nextCounts,
            calledLastCard = nextLastCalled,
            handRoots = nextHandRoots,
            initialUsedMask = nextInitialUsed,
            drawGrants = nextDrawGrants,
            lastActionText = Wild8sProtocol.sanitizeActionText("A player left the table")
        )
        val nextTurnIdx = remainingPlayers.indexOf(nextTurnPlayer).coerceAtLeast(0)
        return ResignReconciliation(
            nextStateJson = encodeState(nextState),
            nextTurnIndex = nextTurnIdx
        )
    }

    private fun applyDealCommit(
        session: GameSession,
        state: Wild8sState,
        sender: String,
        payload: Map<String, String>
    ): MoveValidationResult {
        if (payload.keys != DEAL_COMMIT_KEYS) {
            return MoveValidationResult.Rejected("Invalid deal_commit keys")
        }
        if (sender != session.hostPubkey) {
            return MoveValidationResult.Rejected("Only host can deal")
        }
        if (session.players.size !in Wild8sProtocol.MIN_PLAYERS..Wild8sProtocol.MAX_PLAYERS) {
            return MoveValidationResult.Rejected("Player count out of bounds")
        }
        val round = Wild8sProtocol.parseStrictPositiveInt(payload["round"], Wild8sProtocol.MAX_ROUND)
            ?: return MoveValidationResult.Rejected("Invalid round")
        if (state.phase != Wild8sPhase.WAITING_DEAL) {
            return MoveValidationResult.Rejected("Round already dealt", retryable = round > state.round)
        }
        if (round != state.round) {
            return MoveValidationResult.Rejected("Round mismatch", retryable = round > state.round)
        }
        val commit = payload["commit"] ?: return MoveValidationResult.Rejected("Missing deal commit")
        if (!Wild8sProtocol.HEX64.matches(commit)) {
            return MoveValidationResult.Rejected("Invalid deal commit")
        }
        val topId = Wild8sProtocol.parseStrictNonNegativeInt(payload["top"], Wild8sProtocol.DECK_SIZE - 1)
            ?: return MoveValidationResult.Rejected("Invalid top card")
        val topCard = Wild8sCard.fromId(topId) ?: return MoveValidationResult.Rejected("Invalid top card")
        val color = Wild8sColor.fromWireId(payload["color"])
            ?: return MoveValidationResult.Rejected("Invalid active color")
        if (!topCard.kind.isWild && topCard.color != color) {
            return MoveValidationResult.Rejected("Opening color does not match card")
        }

        val rawRoots = payload["hroots"] ?: return MoveValidationResult.Rejected("Missing hand roots")
        val rootParts = rawRoots.split(',')
        if (rootParts.size != session.players.size || rootParts.any { !Wild8sProtocol.HEX64.matches(it) }) {
            return MoveValidationResult.Rejected("Invalid hand roots")
        }
        val handRoots = LinkedHashMap<String, String>(session.players.size)
        val initialUsed = LinkedHashMap<String, Int>(session.players.size)
        val handCounts = TreeMap<String, Int>()
        for (i in session.players.indices) {
            val p = session.players[i]
            handCounts[p] = Wild8sProtocol.INITIAL_HAND_SIZE
            handRoots[p] = rootParts[i]
            initialUsed[p] = 0
        }
        val dealtCards = session.players.size * Wild8sProtocol.INITIAL_HAND_SIZE + 1
        val drawPileCount = (Wild8sProtocol.DECK_SIZE - dealtCards).coerceAtLeast(0)
        val startIdx = (round - 1) % session.players.size
        val firstTurn = session.players[startIdx]

        val nextState = Wild8sState(
            round = round,
            phase = Wild8sPhase.PLAYING,
            dealCommit = commit,
            topCardId = topId,
            activeColor = color,
            direction = 1,
            turnPlayer = firstTurn,
            awaitingDrawFor = null,
            awaitingDrawCount = 0,
            awaitingDrawReason = null,
            drawPileCount = drawPileCount,
            discardPile = listOf(topId),
            handCounts = handCounts,
            calledLastCard = emptySet(),
            drawGrantSeq = 0,
            winnerPubkey = null,
            lastActionText = Wild8sProtocol.sanitizeActionText("Round $round dealt · ${topCard.shortLabel()}"),
            reshuffleCount = 0,
            handRoots = handRoots,
            initialUsedMask = initialUsed,
            drawGrants = emptyMap(),
            dealtRoster = session.players.toList(),
            openingTopCardId = topId,
            dealVerified = false
        )
        val encoded = encodeState(nextState)
            ?: return MoveValidationResult.Rejected("State exceeds max size")
        return MoveValidationResult.Accepted(nextStateJson = encoded, nextTurnIndex = startIdx)
    }

    private fun applyPlay(
        session: GameSession,
        state: Wild8sState,
        sender: String,
        payload: Map<String, String>
    ): MoveValidationResult {
        if (!PLAY_ALLOWED_KEYS.containsAll(payload.keys) || !PLAY_REQUIRED_KEYS.all { it in payload.keys }) {
            return MoveValidationResult.Rejected("Invalid play keys")
        }
        if (state.phase != Wild8sPhase.PLAYING) {
            return MoveValidationResult.Rejected("Not in playing phase", retryable = state.phase == Wild8sPhase.WAITING_DEAL)
        }
        if (state.awaitingDrawFor != null) {
            return MoveValidationResult.Rejected("Waiting for draw grant", retryable = true)
        }
        val round = Wild8sProtocol.parseStrictPositiveInt(payload["round"], Wild8sProtocol.MAX_ROUND)
            ?: return MoveValidationResult.Rejected("Invalid round")
        if (round != state.round) {
            return MoveValidationResult.Rejected("Round mismatch", retryable = round > state.round)
        }
        val currentCount = state.handCounts[sender]
            ?: return MoveValidationResult.Rejected("Missing hand count")
        if (currentCount <= 0) {
            return MoveValidationResult.Rejected("Player has no cards")
        }
        val cardId = Wild8sProtocol.parseStrictNonNegativeInt(payload["card"], Wild8sProtocol.DECK_SIZE - 1)
            ?: return MoveValidationResult.Rejected("Invalid card id")
        val card = Wild8sCard.fromId(cardId) ?: return MoveValidationResult.Rejected("Invalid card")
        val topId = state.topCardId ?: return MoveValidationResult.Rejected("Missing top card")
        val topCard = Wild8sCard.fromId(topId) ?: return MoveValidationResult.Rejected("Corrupt top card")
        val activeColor = state.activeColor ?: return MoveValidationResult.Rejected("Missing active color")

        val proofDseq = Wild8sProtocol.parseStrictNonNegativeInt(payload["dseq"], Wild8sProtocol.MAX_DRAW_SEQ)
            ?: return MoveValidationResult.Rejected("Invalid card proof dseq")
        val proofSlot = Wild8sProtocol.parseStrictNonNegativeInt(payload["slot"], Wild8sProtocol.INITIAL_HAND_SIZE - 1)
            ?: return MoveValidationResult.Rejected("Invalid card proof slot")
        val proofTok = payload["tok"]?.takeIf { Wild8sProtocol.HEX32.matches(it) }
            ?: return MoveValidationResult.Rejected("Invalid card proof token")
        val rawProof = payload["proof"]
        val proofHashes = if (rawProof == null) {
            emptyList()
        } else {
            if (rawProof.isEmpty()) return MoveValidationResult.Rejected("Invalid card proof")
            val parts = rawProof.split(',')
            if (parts.size > 3 || parts.any { !Wild8sProtocol.HEX64.matches(it) }) {
                return MoveValidationResult.Rejected("Invalid card proof hashes")
            }
            parts
        }
        val leaf = Wild8sProtocol.computeCardLeafBytes(
            sessionId = session.sessionId,
            round = state.round,
            drawSeq = proofDseq,
            holderPubkey = sender,
            cardId = cardId,
            slot = proofSlot,
            tokenHex = proofTok
        ) ?: return MoveValidationResult.Rejected("Invalid card proof leaf")

        val nextInitialUsed = LinkedHashMap(state.initialUsedMask)
        val nextDrawGrants = LinkedHashMap(state.drawGrants)
        var awaitingFutureDrawGrant = false
        if (proofDseq == 0) {
            val expectedRoot = state.handRoots[sender]
                ?: return MoveValidationResult.Rejected("Missing hand commitment for sender")
            if (proofSlot !in 0 until Wild8sProtocol.INITIAL_HAND_SIZE) {
                return MoveValidationResult.Rejected("Initial hand slot out of range")
            }
            val usedMask = nextInitialUsed[sender] ?: 0
            val slotBit = 1 shl proofSlot
            if ((usedMask and slotBit) != 0) {
                return MoveValidationResult.Rejected("Card slot already played")
            }
            if (!Wild8sProtocol.verifyMerkleProof(
                    leaf = leaf,
                    slot = proofSlot,
                    leafCount = Wild8sProtocol.INITIAL_HAND_SIZE,
                    proofHex = proofHashes,
                    expectedRootHex = expectedRoot
                )
            ) {
                return MoveValidationResult.Rejected("Card ownership proof invalid")
            }
            nextInitialUsed[sender] = usedMask or slotBit
        } else {
            val grant = state.drawGrants[proofDseq]
            if (grant == null) {
                if (state.turnPlayer != sender &&
                    state.turnPlayer != session.ownerPubkey &&
                    proofDseq > state.drawGrantSeq
                ) {
                    awaitingFutureDrawGrant = true
                } else {
                    return MoveValidationResult.Rejected("Unknown or spent draw grant")
                }
            } else {
                if (grant.owner != sender) {
                    return MoveValidationResult.Rejected("Draw grant belongs to another player")
                }
                if (proofSlot !in 0 until grant.count) {
                    return MoveValidationResult.Rejected("Draw slot out of range")
                }
                val slotBit = 1 shl proofSlot
                if ((grant.usedMask and slotBit) != 0) {
                    return MoveValidationResult.Rejected("Drawn card slot already played")
                }
                if (!Wild8sProtocol.verifyMerkleProof(
                        leaf = leaf,
                        slot = proofSlot,
                        leafCount = grant.count,
                        proofHex = proofHashes,
                        expectedRootHex = grant.root
                    )
                ) {
                    return MoveValidationResult.Rejected("Drawn card ownership proof invalid")
                }
                val updatedMask = grant.usedMask or slotBit
                val allSpentMask = (1 shl grant.count) - 1
                if (updatedMask == allSpentMask) {
                    nextDrawGrants.remove(proofDseq)
                } else {
                    nextDrawGrants[proofDseq] = grant.copy(usedMask = updatedMask)
                }
            }
        }
        if (state.turnPlayer != sender) {
            return MoveValidationResult.Rejected(
                "Not your turn",
                retryable = state.turnPlayer != session.ownerPubkey
            )
        }
        if (awaitingFutureDrawGrant) {
            return MoveValidationResult.Rejected("Unknown or spent draw grant")
        }
        if (cardId in state.discardPile) {
            return MoveValidationResult.Rejected("Card is already in discard pile")
        }
        if (!card.canPlayOn(topCard, activeColor)) {
            return MoveValidationResult.Rejected("Card does not match top card or active color")
        }

        val nextColor: Wild8sColor
        if (card.kind.isWild) {
            val rawColor = payload["color"] ?: return MoveValidationResult.Rejected("Wild card requires chosen color")
            nextColor = Wild8sColor.fromWireId(rawColor)
                ?: return MoveValidationResult.Rejected("Invalid chosen color")
        } else {
            if (payload.containsKey("color")) {
                return MoveValidationResult.Rejected("Non-wild card must not specify color")
            }
            nextColor = card.color!!
        }

        val lastFlag = payload["last"]
        if (lastFlag != null && lastFlag != "1") {
            return MoveValidationResult.Rejected("Invalid last-card flag")
        }

        val nextCounts = TreeMap(state.handCounts)
        val newCount = currentCount - 1
        nextCounts[sender] = newCount

        val nextDiscard = state.discardPile + cardId
        val nextLastCalled = state.calledLastCard.toMutableSet()
        if (newCount == 1 && lastFlag == "1") {
            nextLastCalled.add(sender)
        } else {
            nextLastCalled.remove(sender)
        }

        if (newCount == 0) {
            val winState = state.copy(
                phase = Wild8sPhase.ROUND_OVER,
                topCardId = cardId,
                activeColor = nextColor,
                turnPlayer = null,
                awaitingDrawFor = null,
                awaitingDrawCount = 0,
                awaitingDrawReason = null,
                discardPile = nextDiscard,
                handCounts = nextCounts,
                calledLastCard = nextLastCalled,
                winnerPubkey = sender,
                lastActionText = Wild8sProtocol.sanitizeActionText("Played ${card.shortLabel()} · Round over!"),
                initialUsedMask = nextInitialUsed,
                drawGrants = nextDrawGrants
            )
            val encoded = encodeState(winState)
                ?: return MoveValidationResult.Rejected("State exceeds max size")
            return MoveValidationResult.Accepted(nextStateJson = encoded, nextTurnIndex = session.turnIndex)
        }

        var nextDirection = state.direction
        var nextTurn: String
        var awaitingFor: String? = null
        var awaitingCount = 0
        var awaitingReason: String? = null
        var actionNote = "Played ${card.shortLabel()}"

        when (card.kind) {
            Wild8sCardKind.SKIP -> {
                nextTurn = advancePlayer(session.players, sender, nextDirection, steps = 2)
                actionNote = "Played ${card.shortLabel()} · skipped next"
            }
            Wild8sCardKind.REVERSE -> {
                nextDirection = -nextDirection
                if (session.players.size == 2) {
                    nextTurn = sender
                    actionNote = "Played ${card.shortLabel()} · plays again"
                } else {
                    nextTurn = advancePlayer(session.players, sender, nextDirection, steps = 1)
                    actionNote = "Played ${card.shortLabel()} · direction flipped"
                }
            }
            Wild8sCardKind.DRAW_TWO -> {
                val victim = advancePlayer(session.players, sender, nextDirection, steps = 1)
                awaitingFor = victim
                awaitingCount = 2
                awaitingReason = Wild8sProtocol.DRAW_REASON_DRAW_TWO
                nextTurn = victim
                actionNote = "Played ${card.shortLabel()} · +2 penalty"
            }
            Wild8sCardKind.WILD_DRAW_FOUR -> {
                val victim = advancePlayer(session.players, sender, nextDirection, steps = 1)
                awaitingFor = victim
                awaitingCount = 4
                awaitingReason = Wild8sProtocol.DRAW_REASON_WILD_FOUR
                nextTurn = victim
                actionNote = "Played Wild +4 (${nextColor.displayName}) · +4 penalty"
            }
            Wild8sCardKind.WILD -> {
                nextTurn = advancePlayer(session.players, sender, nextDirection, steps = 1)
                actionNote = "Played Wild (${nextColor.displayName})"
            }
            else -> {
                nextTurn = advancePlayer(session.players, sender, nextDirection, steps = 1)
            }
        }
        if (newCount == 1 && lastFlag == "1") {
            actionNote = "$actionNote · Last Card!"
        }

        val nextState = state.copy(
            topCardId = cardId,
            activeColor = nextColor,
            direction = nextDirection,
            turnPlayer = nextTurn,
            awaitingDrawFor = awaitingFor,
            awaitingDrawCount = awaitingCount,
            awaitingDrawReason = awaitingReason,
            discardPile = nextDiscard,
            handCounts = nextCounts,
            calledLastCard = nextLastCalled,
            lastActionText = Wild8sProtocol.sanitizeActionText(actionNote),
            initialUsedMask = nextInitialUsed,
            drawGrants = nextDrawGrants
        )
        val encoded = encodeState(nextState)
            ?: return MoveValidationResult.Rejected("State exceeds max size")
        val nextTurnIdx = session.players.indexOf(nextTurn).coerceAtLeast(0)
        return MoveValidationResult.Accepted(nextStateJson = encoded, nextTurnIndex = nextTurnIdx)
    }

    private fun applyDrawReq(
        session: GameSession,
        state: Wild8sState,
        sender: String,
        payload: Map<String, String>
    ): MoveValidationResult {
        if (payload.keys != DRAW_REQ_KEYS) {
            return MoveValidationResult.Rejected("Invalid draw_req keys")
        }
        if (state.phase != Wild8sPhase.PLAYING) {
            return MoveValidationResult.Rejected("Not in playing phase", retryable = state.phase == Wild8sPhase.WAITING_DEAL)
        }
        if (state.awaitingDrawFor != null) {
            return MoveValidationResult.Rejected("Already waiting for draw grant", retryable = true)
        }
        val round = Wild8sProtocol.parseStrictPositiveInt(payload["round"], Wild8sProtocol.MAX_ROUND)
            ?: return MoveValidationResult.Rejected("Invalid round")
        if (round != state.round) {
            return MoveValidationResult.Rejected("Round mismatch", retryable = round > state.round)
        }
        if (state.turnPlayer != sender) {
            return MoveValidationResult.Rejected(
                "Not your turn",
                retryable = state.turnPlayer != session.ownerPubkey
            )
        }

        val nextState = state.copy(
            awaitingDrawFor = sender,
            awaitingDrawCount = 1,
            awaitingDrawReason = Wild8sProtocol.DRAW_REASON_VOLUNTARY,
            lastActionText = Wild8sProtocol.sanitizeActionText("Requested 1 card")
        )
        val encoded = encodeState(nextState)
            ?: return MoveValidationResult.Rejected("State exceeds max size")
        return MoveValidationResult.Accepted(nextStateJson = encoded, nextTurnIndex = session.turnIndex)
    }

    private fun applyCatch(
        session: GameSession,
        state: Wild8sState,
        sender: String,
        payload: Map<String, String>
    ): MoveValidationResult {
        if (payload.keys != CATCH_KEYS) {
            return MoveValidationResult.Rejected("Invalid catch keys")
        }
        if (state.phase != Wild8sPhase.PLAYING) {
            return MoveValidationResult.Rejected("Not in playing phase")
        }
        if (state.awaitingDrawFor != null) {
            return MoveValidationResult.Rejected("Wait for pending draw first")
        }
        val round = Wild8sProtocol.parseStrictPositiveInt(payload["round"], Wild8sProtocol.MAX_ROUND)
            ?: return MoveValidationResult.Rejected("Invalid round")
        if (round != state.round) {
            return MoveValidationResult.Rejected("Round mismatch")
        }
        val target = payload["target"] ?: return MoveValidationResult.Rejected("Missing catch target")
        if (!Wild8sProtocol.HEX64.matches(target) || target !in session.players) {
            return MoveValidationResult.Rejected("Invalid catch target")
        }
        if (target == sender) {
            return MoveValidationResult.Rejected("Cannot catch yourself")
        }
        val targetCount = state.handCounts[target] ?: 0
        if (targetCount != 1) {
            return MoveValidationResult.Rejected("Target does not have 1 card")
        }
        if (target in state.calledLastCard) {
            return MoveValidationResult.Rejected("Target already called Last Card")
        }
        val availableCards = state.drawPileCount + (state.discardPile.size - 1).coerceAtLeast(0)
        if (availableCards <= 0) {
            return MoveValidationResult.Rejected("No cards left to penalize")
        }

        val nextState = state.copy(
            awaitingDrawFor = target,
            awaitingDrawCount = 2,
            awaitingDrawReason = Wild8sProtocol.DRAW_REASON_CATCH,
            lastActionText = Wild8sProtocol.sanitizeActionText("Caught! +2 penalty")
        )
        val encoded = encodeState(nextState)
            ?: return MoveValidationResult.Rejected("State exceeds max size")
        return MoveValidationResult.Accepted(nextStateJson = encoded, nextTurnIndex = session.turnIndex)
    }

    private fun applyDrawGrant(
        session: GameSession,
        state: Wild8sState,
        sender: String,
        payload: Map<String, String>
    ): MoveValidationResult {
        if (!DRAW_GRANT_ALLOWED_KEYS.containsAll(payload.keys) ||
            !DRAW_GRANT_REQUIRED_KEYS.all { it in payload.keys }
        ) {
            return MoveValidationResult.Rejected("Invalid draw_grant keys")
        }
        if (sender != session.hostPubkey) {
            return MoveValidationResult.Rejected("Only host can grant draws")
        }
        if (state.phase != Wild8sPhase.PLAYING) {
            return MoveValidationResult.Rejected("Not in playing phase", retryable = state.phase == Wild8sPhase.WAITING_DEAL)
        }
        val awaitingFor = state.awaitingDrawFor
            ?: return MoveValidationResult.Rejected("No pending draw", retryable = true)
        val reason = state.awaitingDrawReason
            ?: return MoveValidationResult.Rejected("Missing draw reason")
        val round = Wild8sProtocol.parseStrictPositiveInt(payload["round"], Wild8sProtocol.MAX_ROUND)
            ?: return MoveValidationResult.Rejected("Invalid round")
        if (round != state.round) {
            return MoveValidationResult.Rejected("Round mismatch", retryable = round > state.round)
        }
        val to = payload["to"] ?: return MoveValidationResult.Rejected("Missing recipient")
        if (to != awaitingFor) {
            return MoveValidationResult.Rejected("Draw grant recipient mismatch", retryable = true)
        }
        val dseq = Wild8sProtocol.parseStrictPositiveInt(payload["dseq"], Wild8sProtocol.MAX_DRAW_SEQ)
            ?: return MoveValidationResult.Rejected("Invalid draw seq")
        if (dseq != state.drawGrantSeq + 1) {
            return MoveValidationResult.Rejected("Draw seq mismatch", retryable = dseq > state.drawGrantSeq + 1)
        }
        val grantedCount = Wild8sProtocol.parseStrictNonNegativeInt(payload["count"], 4)
            ?: return MoveValidationResult.Rejected("Invalid draw count")

        val reshuffleAvailable = (state.discardPile.size - 1).coerceAtLeast(0)
        val totalAvailable = state.drawPileCount + reshuffleAvailable
        val expectedCount = minOf(state.awaitingDrawCount, totalAvailable)
        if (grantedCount != expectedCount) {
            return MoveValidationResult.Rejected("Draw count mismatch")
        }

        val croot = payload["croot"]
        if (grantedCount > 0) {
            if (croot == null || !Wild8sProtocol.HEX64.matches(croot)) {
                return MoveValidationResult.Rejected("Missing or invalid draw commitment root")
            }
        } else if (croot != null) {
            return MoveValidationResult.Rejected("Zero-card draw must not include commitment root")
        }

        var nextDrawPileCount = state.drawPileCount
        var nextDiscard = state.discardPile
        var nextReshuffleCount = state.reshuffleCount
        if (nextDrawPileCount < grantedCount && reshuffleAvailable > 0) {
            val topId = state.topCardId ?: return MoveValidationResult.Rejected("Missing top card")
            nextDrawPileCount += reshuffleAvailable
            nextDiscard = listOf(topId)
            nextReshuffleCount += 1
        }
        nextDrawPileCount = (nextDrawPileCount - grantedCount).coerceAtLeast(0)

        val nextCounts = TreeMap(state.handCounts)
        val updatedHandCount = (nextCounts[to] ?: 0) + grantedCount
        if (updatedHandCount > Wild8sProtocol.DECK_SIZE) {
            return MoveValidationResult.Rejected("Hand count exceeds deck size")
        }
        nextCounts[to] = updatedHandCount

        val nextLastCalled = state.calledLastCard.toMutableSet()
        if (updatedHandCount != 1) {
            nextLastCalled.remove(to)
        } else if (reason == Wild8sProtocol.DRAW_REASON_CATCH) {
            nextLastCalled.add(to)
        }

        val nextDrawGrants = LinkedHashMap(state.drawGrants)
        if (grantedCount > 0 && croot != null) {
            nextDrawGrants[dseq] = Wild8sDrawGrantRecord(
                owner = to,
                root = croot,
                count = grantedCount,
                usedMask = 0
            )
        }

        val nextTurn = when (reason) {
            Wild8sProtocol.DRAW_REASON_CATCH -> state.turnPlayer ?: to
            Wild8sProtocol.DRAW_REASON_VOLUNTARY,
            Wild8sProtocol.DRAW_REASON_DRAW_TWO,
            Wild8sProtocol.DRAW_REASON_WILD_FOUR ->
                advancePlayer(session.players, to, state.direction, steps = 1)
            else -> return MoveValidationResult.Rejected("Invalid draw reason")
        }

        val label = when (reason) {
            Wild8sProtocol.DRAW_REASON_CATCH -> "Penalty: drew $grantedCount (caught)"
            Wild8sProtocol.DRAW_REASON_DRAW_TWO -> "Drew $grantedCount & skipped"
            Wild8sProtocol.DRAW_REASON_WILD_FOUR -> "Drew $grantedCount & skipped"
            else -> "Drew $grantedCount"
        }

        val nextState = state.copy(
            turnPlayer = nextTurn,
            awaitingDrawFor = null,
            awaitingDrawCount = 0,
            awaitingDrawReason = null,
            drawPileCount = nextDrawPileCount,
            discardPile = nextDiscard,
            handCounts = nextCounts,
            calledLastCard = nextLastCalled,
            drawGrantSeq = dseq,
            lastDrawGrantTo = to,
            lastDrawGrantCount = grantedCount,
            lastActionText = Wild8sProtocol.sanitizeActionText(label),
            reshuffleCount = nextReshuffleCount,
            drawGrants = nextDrawGrants
        )
        val encoded = encodeState(nextState)
            ?: return MoveValidationResult.Rejected("State exceeds max size")
        val nextTurnIdx = session.players.indexOf(nextTurn).coerceAtLeast(0)
        return MoveValidationResult.Accepted(nextStateJson = encoded, nextTurnIndex = nextTurnIdx)
    }

    private fun applyDealReveal(
        session: GameSession,
        state: Wild8sState,
        sender: String,
        payload: Map<String, String>
    ): MoveValidationResult {
        if (payload.keys != DEAL_REVEAL_KEYS) {
            return MoveValidationResult.Rejected("Invalid deal_reveal keys")
        }
        if (sender != session.hostPubkey) {
            return MoveValidationResult.Rejected("Only host can reveal deal")
        }
        if (state.phase != Wild8sPhase.ROUND_OVER) {
            return MoveValidationResult.Rejected("Deal reveal only allowed after round over")
        }
        if (state.dealVerified) {
            return MoveValidationResult.Rejected("Deal already verified")
        }
        val round = Wild8sProtocol.parseStrictPositiveInt(payload["round"], Wild8sProtocol.MAX_ROUND)
            ?: return MoveValidationResult.Rejected("Invalid round")
        if (round != state.round) {
            return MoveValidationResult.Rejected("Round mismatch")
        }
        val commit = state.dealCommit ?: return MoveValidationResult.Rejected("Missing deal commit")
        val salt = payload["salt"]?.takeIf { Wild8sProtocol.HEX64.matches(it) }
            ?: return MoveValidationResult.Rejected("Invalid salt")
        val deck = parseCardIdList(payload["deck"], minCount = Wild8sProtocol.DECK_SIZE, maxCount = Wild8sProtocol.DECK_SIZE)
            ?: return MoveValidationResult.Rejected("Invalid revealed deck")
        if (!Wild8sProtocol.verifyDealCommit(commit, session.sessionId, state.round, deck, salt)) {
            return MoveValidationResult.Rejected("Revealed deck does not match deal commit")
        }
        val roster = state.dealtRoster
        val expectedOpening = state.openingTopCardId
        if (roster.size !in Wild8sProtocol.MIN_PLAYERS..Wild8sProtocol.MAX_PLAYERS || expectedOpening == null) {
            return MoveValidationResult.Rejected("Missing dealt roster or opening card metadata")
        }
        val openingSlot = roster.size * Wild8sProtocol.INITIAL_HAND_SIZE
        if (deck[openingSlot] != expectedOpening) {
            return MoveValidationResult.Rejected("Revealed deck opening card mismatch")
        }
        val saltBytes = Wild8sProtocol.hexToBytes(salt)
            ?: return MoveValidationResult.Rejected("Invalid salt")
        for (i in roster.indices) {
            val player = roster[i]
            val committedRoot = state.handRoots[player] ?: continue
            val dealtCards = deck.subList(
                i * Wild8sProtocol.INITIAL_HAND_SIZE,
                (i + 1) * Wild8sProtocol.INITIAL_HAND_SIZE
            )
            val derivedTokens = dealtCards.mapIndexed { slot, cardId ->
                Wild8sProtocol.deriveCardTokenHex(
                    sessionId = session.sessionId,
                    round = state.round,
                    drawSeq = 0,
                    holderPubkey = player,
                    cardId = cardId,
                    slot = slot,
                    saltBytes = saltBytes
                )
            }
            val recomputedRoot = Wild8sProtocol.computeBatchRootHex(
                sessionId = session.sessionId,
                round = state.round,
                drawSeq = 0,
                holderPubkey = player,
                cards = dealtCards,
                tokens = derivedTokens
            )
            if (recomputedRoot == null || recomputedRoot != committedRoot) {
                return MoveValidationResult.Rejected("Revealed deck does not match committed hand roots")
            }
        }
        val nextState = state.copy(dealVerified = true)
        val encoded = encodeState(nextState)
            ?: return MoveValidationResult.Rejected("State exceeds max size")
        return MoveValidationResult.Accepted(nextStateJson = encoded, nextTurnIndex = session.turnIndex)
    }

    private fun applyNextRound(
        session: GameSession,
        state: Wild8sState,
        sender: String,
        payload: Map<String, String>
    ): MoveValidationResult {
        if (payload.keys != NEXT_ROUND_KEYS) {
            return MoveValidationResult.Rejected("Invalid next_round keys")
        }
        if (sender != session.hostPubkey) {
            return MoveValidationResult.Rejected("Only host can start next round")
        }
        if (state.phase != Wild8sPhase.ROUND_OVER) {
            return MoveValidationResult.Rejected("Current round is not over")
        }
        val nextRound = Wild8sProtocol.parseStrictPositiveInt(payload["round"], Wild8sProtocol.MAX_ROUND)
            ?: return MoveValidationResult.Rejected("Invalid round")
        if (state.round >= Wild8sProtocol.MAX_ROUND || nextRound != state.round + 1) {
            return MoveValidationResult.Rejected("Round must increment by 1")
        }
        val nextState = Wild8sState(
            round = nextRound,
            phase = Wild8sPhase.WAITING_DEAL,
            lastActionText = Wild8sProtocol.sanitizeActionText("Waiting for round $nextRound deal")
        )
        val encoded = encodeState(nextState)
            ?: return MoveValidationResult.Rejected("State exceeds max size")
        return MoveValidationResult.Accepted(nextStateJson = encoded, nextTurnIndex = 0)
    }

    companion object {
        private val DEAL_COMMIT_KEYS = setOf("kind", "round", "commit", "top", "color", "hroots")
        private val PLAY_REQUIRED_KEYS = setOf("kind", "round", "card", "dseq", "slot", "tok")
        private val PLAY_ALLOWED_KEYS = setOf("kind", "round", "card", "dseq", "slot", "tok", "proof", "color", "last")
        private val DRAW_REQ_KEYS = setOf("kind", "round")
        private val DRAW_GRANT_REQUIRED_KEYS = setOf("kind", "round", "to", "count", "dseq")
        private val DRAW_GRANT_ALLOWED_KEYS = setOf("kind", "round", "to", "count", "dseq", "croot")
        private val CATCH_KEYS = setOf("kind", "round", "target")
        private val DEAL_REVEAL_KEYS = setOf("kind", "round", "deck", "salt")
        private val NEXT_ROUND_KEYS = setOf("kind", "round")

        private val HAND_DEAL_KEYS = setOf("kind", "round", "to", "commit", "cards", "toks")
        private val DRAW_CARDS_REQUIRED_KEYS = setOf("kind", "round", "to", "dseq", "cards")
        private val DRAW_CARDS_ALLOWED_KEYS = setOf("kind", "round", "to", "dseq", "cards", "toks")

        private val STATE_TOP_KEYS = setOf(
            "round", "phase", "dealCommit", "topCardId", "activeColor", "direction",
            "turnPlayer", "awaitingDrawFor", "awaitingDrawCount", "awaitingDrawReason",
            "drawPileCount", "discardPile", "handCounts", "calledLastCard",
            "drawGrantSeq", "lastDrawGrantTo", "lastDrawGrantCount",
            "winnerPubkey", "lastActionText", "reshuffleCount",
            "handRoots", "initialUsedMask", "drawGrants",
            "dealtRoster", "openingTopCardId", "dealVerified"
        )
        internal const val ERR_WAITING_DEAL_COMMIT = "Waiting for committed deal"
        internal const val ERR_WAITING_DRAW_GRANT = "Waiting for draw grant"

        data class ValidatedWild8sDraw(
            val drawSeq: Int,
            val cards: List<Int>,
            val tokens: List<String>
        )

        fun buildPlayPayload(
            round: Int,
            cardId: Int,
            proof: Wild8sCardProof,
            chosenColor: Wild8sColor? = null,
            callLastCard: Boolean = false
        ): Map<String, String> {
            val payload = LinkedHashMap<String, String>()
            payload["kind"] = Wild8sProtocol.KIND_PLAY
            payload["round"] = round.toString()
            payload["card"] = cardId.toString()
            payload["dseq"] = proof.drawSeq.toString()
            payload["slot"] = proof.slot.toString()
            payload["tok"] = proof.tokenHex
            if (proof.proofHex.isNotEmpty()) {
                payload["proof"] = proof.proofHex.joinToString(",")
            }
            if (chosenColor != null) {
                payload["color"] = chosenColor.wireId
            }
            if (callLastCard) {
                payload["last"] = "1"
            }
            return payload
        }

        fun buildDealRevealEnvelope(
            session: GameSession,
            hostDeck: Wild8sHostDeck,
            seq: Long
        ): GameEnvelope = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.WILD_8S,
            sessionId = session.sessionId,
            seq = seq,
            op = GameOp.MOVE,
            payload = mapOf(
                "kind" to Wild8sProtocol.KIND_DEAL_REVEAL,
                "round" to hostDeck.round.toString(),
                "deck" to hostDeck.initialDeckOrder.joinToString(","),
                "salt" to hostDeck.saltHex
            )
        )

        fun prepareDeal(
            session: GameSession,
            round: Int,
            commitSeq: Long,
            random: SecureRandom = SecureRandom()
        ): PreparedWild8sDeal? {
            if (session.game != GameKind.WILD_8S) return null
            if (session.players.size !in Wild8sProtocol.MIN_PLAYERS..Wild8sProtocol.MAX_PLAYERS) return null
            if (round !in 1..Wild8sProtocol.MAX_ROUND || commitSeq < 0L) return null

            val deck = MutableList(Wild8sProtocol.DECK_SIZE) { it }
            shuffleInPlace(deck, random)

            var cursor = 0
            val hands = LinkedHashMap<String, List<Int>>()
            for (player in session.players) {
                val dealt = deck.subList(cursor, cursor + Wild8sProtocol.INITIAL_HAND_SIZE).toList()
                hands[player] = dealt
                cursor += Wild8sProtocol.INITIAL_HAND_SIZE
            }

            if (Wild8sCard.fromId(deck[cursor])?.kind == Wild8sCardKind.WILD_DRAW_FOUR) {
                val swapIdx = (cursor + 1 until deck.size).firstOrNull {
                    Wild8sCard.fromId(deck[it])?.kind != Wild8sCardKind.WILD_DRAW_FOUR
                }
                if (swapIdx != null) {
                    val tmp = deck[cursor]
                    deck[cursor] = deck[swapIdx]
                    deck[swapIdx] = tmp
                }
            }
            val topCardId = deck[cursor]
            cursor++
            val topCard = Wild8sCard.fromId(topCardId) ?: return null
            val openingColor = topCard.color ?: Wild8sColor.entries[random.nextInt(Wild8sColor.entries.size)]

            val saltBytes = ByteArray(32)
            random.nextBytes(saltBytes)
            val saltHex = Wild8sProtocol.bytesToHex(saltBytes)
            val commitHex = Wild8sProtocol.computeDealCommitHex(
                sessionId = session.sessionId,
                round = round,
                deckOrder = deck,
                saltBytes = saltBytes
            )

            val tokensByPlayer = LinkedHashMap<String, List<String>>(session.players.size)
            val handRoots = ArrayList<String>(session.players.size)
            for (player in session.players) {
                val cards = hands[player] ?: return null
                val toks = cards.mapIndexed { slot, cardId ->
                    Wild8sProtocol.deriveCardTokenHex(
                        sessionId = session.sessionId,
                        round = round,
                        drawSeq = 0,
                        holderPubkey = player,
                        cardId = cardId,
                        slot = slot,
                        saltBytes = saltBytes
                    )
                }
                val root = Wild8sProtocol.computeBatchRootHex(
                    sessionId = session.sessionId,
                    round = round,
                    drawSeq = 0,
                    holderPubkey = player,
                    cards = cards,
                    tokens = toks
                ) ?: return null
                tokensByPlayer[player] = toks
                handRoots.add(root)
            }

            val commitEnvelope = GameEnvelope(
                version = GameWireCodec.WIRE_VERSION,
                game = GameKind.WILD_8S,
                sessionId = session.sessionId,
                seq = commitSeq,
                op = GameOp.MOVE,
                payload = mapOf(
                    "kind" to Wild8sProtocol.KIND_DEAL_COMMIT,
                    "round" to round.toString(),
                    "commit" to commitHex,
                    "top" to topCardId.toString(),
                    "color" to openingColor.wireId,
                    "hroots" to handRoots.joinToString(",")
                )
            )

            val hostDeck = Wild8sHostDeck(
                sessionId = session.sessionId,
                round = round,
                deckOrder = deck.toList(),
                nextDrawIndex = cursor,
                saltHex = saltHex,
                nextDrawSeq = 1,
                initialDeckOrder = deck.toList()
            )

            val hostCards = hands[session.hostPubkey] ?: return null
            val hostTokens = tokensByPlayer[session.hostPubkey] ?: return null
            val hostHand = Wild8sPrivateHand(
                sessionId = session.sessionId,
                round = round,
                dealCommit = commitHex,
                cards = hostCards,
                initialCards = hostCards,
                initialTokens = hostTokens
            )

            val peerEnvelopes = LinkedHashMap<String, GameEnvelope>()
            for (player in session.players) {
                if (player == session.hostPubkey) continue
                val cards = hands[player] ?: continue
                val toks = tokensByPlayer[player] ?: continue
                peerEnvelopes[player] = GameEnvelope(
                    version = GameWireCodec.WIRE_VERSION,
                    game = GameKind.WILD_8S,
                    sessionId = session.sessionId,
                    seq = round.toLong(),
                    op = GameOp.MOVE,
                    payload = mapOf(
                        "kind" to Wild8sProtocol.KIND_HAND_DEAL,
                        "round" to round.toString(),
                        "to" to player,
                        "commit" to commitHex,
                        "cards" to cards.joinToString(","),
                        "toks" to toks.joinToString(",")
                    )
                )
            }

            return PreparedWild8sDeal(
                commitEnvelope = commitEnvelope,
                hostDeck = hostDeck,
                hostHand = hostHand,
                peerHandEnvelopes = peerEnvelopes
            )
        }

        fun prepareDrawGrant(
            session: GameSession,
            state: Wild8sState,
            hostDeck: Wild8sHostDeck,
            grantSeq: Long,
            random: SecureRandom = SecureRandom()
        ): PreparedWild8sDrawGrant? {
            if (session.game != GameKind.WILD_8S) return null
            val target = state.awaitingDrawFor ?: return null
            val requested = state.awaitingDrawCount
            if (requested !in 1..4) return null

            var workingOrder = hostDeck.deckOrder.toMutableList()
            var nextIdx = hostDeck.nextDrawIndex
            var remaining = (Wild8sProtocol.DECK_SIZE - nextIdx).coerceAtLeast(0)

            var didReshuffle = false
            val reshuffleAvailable = (state.discardPile.size - 1).coerceAtLeast(0)
            if (remaining < requested && reshuffleAvailable > 0) {
                didReshuffle = true
                val topId = state.topCardId ?: return null
                val recyclable = state.discardPile.filter { it != topId }.toMutableList()
                shuffleInPlace(recyclable, random)
                val remainingDrawCards = workingOrder.subList(nextIdx, workingOrder.size).toList()
                val usedCards = workingOrder.subList(0, nextIdx)
                    .filter { it !in recyclable }
                val newPrefixSize = (Wild8sProtocol.DECK_SIZE - remainingDrawCards.size - recyclable.size)
                    .coerceAtLeast(0)
                val rebuilt = ArrayList<Int>(Wild8sProtocol.DECK_SIZE)
                val recycledSet = recyclable.toHashSet()
                val remainingSet = remainingDrawCards.toHashSet()
                val prefixSet = HashSet<Int>(Wild8sProtocol.DECK_SIZE)
                for (id in usedCards) {
                    if (id !in recycledSet && id !in remainingSet && prefixSet.add(id)) {
                        rebuilt.add(id)
                    }
                }
                for (id in 0 until Wild8sProtocol.DECK_SIZE) {
                    if (id !in recycledSet && id !in remainingSet && prefixSet.add(id)) {
                        rebuilt.add(id)
                    }
                }
                check(rebuilt.size == newPrefixSize) { "Unexpected prefix size during reshuffle" }
                nextIdx = rebuilt.size
                rebuilt.addAll(remainingDrawCards)
                rebuilt.addAll(recyclable)
                workingOrder = rebuilt
                remaining = (Wild8sProtocol.DECK_SIZE - nextIdx).coerceAtLeast(0)
            }

            val discardSet = if (didReshuffle) {
                setOfNotNull(state.topCardId)
            } else {
                state.discardPile.toHashSet()
            }
            if (nextIdx < Wild8sProtocol.DECK_SIZE && workingOrder.subList(nextIdx, Wild8sProtocol.DECK_SIZE).any { it in discardSet }) {
                val tailClean = workingOrder.subList(nextIdx, Wild8sProtocol.DECK_SIZE).filter { it !in discardSet }
                val tailConflicts = workingOrder.subList(nextIdx, Wild8sProtocol.DECK_SIZE).filter { it in discardSet }
                val prefix = workingOrder.subList(0, nextIdx)
                val rebuilt = ArrayList<Int>(Wild8sProtocol.DECK_SIZE)
                rebuilt.addAll(prefix)
                rebuilt.addAll(tailConflicts)
                nextIdx = rebuilt.size
                rebuilt.addAll(tailClean)
                workingOrder = rebuilt
                remaining = (Wild8sProtocol.DECK_SIZE - nextIdx).coerceAtLeast(0)
            }

            val actualCount = minOf(requested, remaining)
            val drawn = if (actualCount > 0) {
                workingOrder.subList(nextIdx, nextIdx + actualCount).toList()
            } else {
                emptyList()
            }
            nextIdx += actualCount
            val dseq = state.drawGrantSeq + 1
            val saltBytes = Wild8sProtocol.hexToBytes(hostDeck.saltHex) ?: return null
            val drawnTokens = drawn.mapIndexed { slot, cardId ->
                Wild8sProtocol.deriveCardTokenHex(
                    sessionId = session.sessionId,
                    round = state.round,
                    drawSeq = dseq,
                    holderPubkey = target,
                    cardId = cardId,
                    slot = slot,
                    saltBytes = saltBytes
                )
            }
            val croot = if (drawn.isNotEmpty()) {
                Wild8sProtocol.computeBatchRootHex(
                    sessionId = session.sessionId,
                    round = state.round,
                    drawSeq = dseq,
                    holderPubkey = target,
                    cards = drawn,
                    tokens = drawnTokens
                ) ?: return null
            } else {
                null
            }

            val grantPayload = LinkedHashMap<String, String>().apply {
                put("kind", Wild8sProtocol.KIND_DRAW_GRANT)
                put("round", state.round.toString())
                put("to", target)
                put("count", actualCount.toString())
                put("dseq", dseq.toString())
                if (croot != null) put("croot", croot)
            }
            val grantEnv = GameEnvelope(
                version = GameWireCodec.WIRE_VERSION,
                game = GameKind.WILD_8S,
                sessionId = session.sessionId,
                seq = grantSeq,
                op = GameOp.MOVE,
                payload = grantPayload
            )

            val privateEnv = if (target == session.hostPubkey) {
                null
            } else {
                val privPayload = LinkedHashMap<String, String>().apply {
                    put("kind", Wild8sProtocol.KIND_DRAW_CARDS)
                    put("round", state.round.toString())
                    put("to", target)
                    put("dseq", dseq.toString())
                    put("cards", drawn.joinToString(","))
                    if (drawnTokens.isNotEmpty()) put("toks", drawnTokens.joinToString(","))
                }
                GameEnvelope(
                    version = GameWireCodec.WIRE_VERSION,
                    game = GameKind.WILD_8S,
                    sessionId = session.sessionId,
                    seq = dseq.toLong(),
                    op = GameOp.MOVE,
                    payload = privPayload
                )
            }

            val nextDeck = hostDeck.copy(
                deckOrder = workingOrder.toList(),
                nextDrawIndex = nextIdx,
                nextDrawSeq = (dseq + 1).coerceAtMost(Wild8sProtocol.MAX_DRAW_SEQ),
                initialDeckOrder = hostDeck.initialDeckOrder
            )
            return PreparedWild8sDrawGrant(
                grantEnvelope = grantEnv,
                privateDrawEnvelope = privateEnv,
                drawnCards = drawn,
                drawnTokens = drawnTokens,
                nextHostDeck = nextDeck
            )
        }

        fun validatePrivateHand(
            ownerPubkey: String,
            senderPubkey: String,
            incomingTransport: GameTransport,
            session: GameSession,
            envelope: GameEnvelope
        ): Pair<Wild8sPrivateHand?, String?> {
            if (envelope.game != GameKind.WILD_8S || envelope.op != GameOp.MOVE) {
                return null to "Not a wild8s MOVE envelope"
            }
            val payload = envelope.payload
            if (payload["kind"] != Wild8sProtocol.KIND_HAND_DEAL) {
                return null to "Not a hand_deal envelope"
            }
            if (payload.keys != HAND_DEAL_KEYS) {
                return null to "Invalid hand_deal keys"
            }
            if (session.game != GameKind.WILD_8S ||
                (session.status != GameSessionStatus.ACTIVE && session.status != GameSessionStatus.LOBBY)
            ) {
                return null to "Session is not an active or lobby wild8s game"
            }
            if (!isAllowedPrivateTransport(session.transport, incomingTransport)) {
                return null to "Private hand transport mismatch"
            }
            val normOwner = ownerPubkey.trim().lowercase()
            val normSender = senderPubkey.trim().lowercase()
            if (!Wild8sProtocol.HEX64.matches(normOwner) || !Wild8sProtocol.HEX64.matches(normSender)) {
                return null to "Invalid pubkey"
            }
            if (normSender != session.hostPubkey) {
                return null to "Only host can deal hands"
            }
            if (normOwner !in session.players) {
                return null to "Owner is not a player in this session"
            }
            val to = payload["to"]
            if (to != normOwner) {
                return null to "Hand deal addressed to a different player"
            }
            val round = Wild8sProtocol.parseStrictPositiveInt(payload["round"], Wild8sProtocol.MAX_ROUND)
                ?: return null to "Invalid hand_deal round"
            val commit = payload["commit"] ?: return null to "Missing deal commit"
            if (!Wild8sProtocol.HEX64.matches(commit)) {
                return null to "Invalid deal commit"
            }

            if (session.status == GameSessionStatus.LOBBY) {
                if (round != 1) return null to "Hand deal round mismatch for lobby"
                return null to ERR_WAITING_DEAL_COMMIT
            }
            val state = if (session.stateJson == null) {
                Wild8sState()
            } else {
                decodeState(session.stateJson) ?: return null to "Corrupt wild8s state"
            }
            if (round != state.round) {
                return null to "Hand deal round mismatch"
            }
            if (state.dealCommit == null) {
                return null to ERR_WAITING_DEAL_COMMIT
            }
            if (commit != state.dealCommit) {
                return null to "Hand deal commit mismatch"
            }
            val expectedHandRoot = state.handRoots[normOwner]
                ?: return null to "Missing hand commitment for player"

            val cards = parseCardIdList(payload["cards"], minCount = Wild8sProtocol.INITIAL_HAND_SIZE, maxCount = Wild8sProtocol.INITIAL_HAND_SIZE)
                ?: return null to "Invalid initial hand cards"
            val tokens = parseTokenList(payload["toks"], expectedCount = Wild8sProtocol.INITIAL_HAND_SIZE)
                ?: return null to "Invalid initial hand tokens"
            val computedRoot = Wild8sProtocol.computeBatchRootHex(
                sessionId = session.sessionId,
                round = round,
                drawSeq = 0,
                holderPubkey = normOwner,
                cards = cards,
                tokens = tokens
            ) ?: return null to "Could not verify hand root"
            if (computedRoot != expectedHandRoot) {
                return null to "Hand deal does not match committed root"
            }
            return Wild8sPrivateHand(
                sessionId = session.sessionId,
                round = round,
                dealCommit = commit,
                cards = cards,
                initialCards = cards,
                initialTokens = tokens
            ) to null
        }

        fun validatePrivateDraw(
            ownerPubkey: String,
            senderPubkey: String,
            incomingTransport: GameTransport,
            session: GameSession,
            envelope: GameEnvelope
        ): Pair<ValidatedWild8sDraw?, String?> {
            if (envelope.game != GameKind.WILD_8S || envelope.op != GameOp.MOVE) {
                return null to "Not a wild8s MOVE envelope"
            }
            val payload = envelope.payload
            if (payload["kind"] != Wild8sProtocol.KIND_DRAW_CARDS) {
                return null to "Not a draw_cards envelope"
            }
            if (!DRAW_CARDS_ALLOWED_KEYS.containsAll(payload.keys) ||
                !DRAW_CARDS_REQUIRED_KEYS.all { it in payload.keys }
            ) {
                return null to "Invalid draw_cards keys"
            }
            if (session.game != GameKind.WILD_8S || session.status != GameSessionStatus.ACTIVE) {
                return null to "Session is not an active wild8s game"
            }
            if (!isAllowedPrivateTransport(session.transport, incomingTransport)) {
                return null to "Private draw transport mismatch"
            }
            val normOwner = ownerPubkey.trim().lowercase()
            val normSender = senderPubkey.trim().lowercase()
            if (!Wild8sProtocol.HEX64.matches(normOwner) || !Wild8sProtocol.HEX64.matches(normSender)) {
                return null to "Invalid pubkey"
            }
            if (normSender != session.hostPubkey) {
                return null to "Only host can send drawn cards"
            }
            if (normOwner !in session.players) {
                return null to "Owner is not a player in this session"
            }
            if (payload["to"] != normOwner) {
                return null to "Draw cards addressed to a different player"
            }
            val state = session.stateJson?.let(::decodeState)
                ?: return null to "Missing wild8s state"
            if (state.phase != Wild8sPhase.PLAYING) {
                return null to "Round is not in playing phase"
            }
            val round = Wild8sProtocol.parseStrictPositiveInt(payload["round"], Wild8sProtocol.MAX_ROUND)
                ?: return null to "Invalid draw_cards round"
            if (round != state.round) {
                return null to "Draw cards round mismatch"
            }
            val dseq = Wild8sProtocol.parseStrictPositiveInt(payload["dseq"], Wild8sProtocol.MAX_DRAW_SEQ)
                ?: return null to "Invalid draw seq"
            if (dseq > state.drawGrantSeq) {
                return null to ERR_WAITING_DRAW_GRANT
            }
            val cards = parseCardIdList(payload["cards"], minCount = 0, maxCount = 4)
                ?: return null to "Invalid drawn card list"
            val matchedGrant = state.drawGrants[dseq]
            val isLatestEmptyGrant = cards.isEmpty() &&
                dseq == state.drawGrantSeq &&
                state.lastDrawGrantTo == normOwner &&
                state.lastDrawGrantCount == 0
            if (matchedGrant != null) {
                if (matchedGrant.owner != normOwner) {
                    return null to "Draw grant belongs to a different player"
                }
                if (cards.size != matchedGrant.count) {
                    return null to "Drawn card count does not match draw grant"
                }
            } else if (!isLatestEmptyGrant) {
                return null to "Unexpected draw seq for player"
            }
            if (state.topCardId != null && state.topCardId in cards) {
                return null to "Drawn card duplicates top card"
            }
            val tokens = if (cards.isEmpty()) {
                if (payload.containsKey("toks")) return null to "Empty draw must not contain tokens"
                emptyList()
            } else {
                parseTokenList(payload["toks"], expectedCount = cards.size)
                    ?: return null to "Invalid drawn card tokens"
            }
            if (cards.isNotEmpty()) {
                val expectedGrant = matchedGrant
                    ?: return null to "Missing committed draw grant"
                val computedRoot = Wild8sProtocol.computeBatchRootHex(
                    sessionId = session.sessionId,
                    round = round,
                    drawSeq = dseq,
                    holderPubkey = normOwner,
                    cards = cards,
                    tokens = tokens
                ) ?: return null to "Could not verify drawn card root"
                if (computedRoot != expectedGrant.root) {
                    return null to "Drawn cards do not match committed grant root"
                }
            }
            return ValidatedWild8sDraw(dseq, cards, tokens) to null
        }

        fun advancePlayer(players: List<String>, fromPlayer: String, direction: Int, steps: Int): String {
            if (players.isEmpty()) return fromPlayer
            val idx = players.indexOf(fromPlayer).let { if (it < 0) 0 else it }
            val step = if (direction >= 0) 1 else -1
            val n = players.size
            val nextIdx = ((idx + step * steps) % n + n) % n
            return players[nextIdx]
        }

        fun encodeState(state: Wild8sState): String? {
            val obj = JsonObject().apply {
                addProperty("round", state.round)
                addProperty("phase", state.phase.name)
                state.dealCommit?.let { addProperty("dealCommit", it) }
                state.topCardId?.let { addProperty("topCardId", it) }
                state.activeColor?.let { addProperty("activeColor", it.wireId) }
                addProperty("direction", state.direction)
                state.turnPlayer?.let { addProperty("turnPlayer", it) }
                state.awaitingDrawFor?.let { addProperty("awaitingDrawFor", it) }
                addProperty("awaitingDrawCount", state.awaitingDrawCount)
                state.awaitingDrawReason?.let { addProperty("awaitingDrawReason", it) }
                addProperty("drawPileCount", state.drawPileCount)
                add("discardPile", JsonArray().apply { state.discardPile.forEach { add(it) } })
                add("handCounts", JsonObject().apply {
                    state.handCounts.forEach { (k, v) -> addProperty(k, v) }
                })
                add("calledLastCard", JsonArray().apply { state.calledLastCard.sorted().forEach { add(it) } })
                addProperty("drawGrantSeq", state.drawGrantSeq)
                state.lastDrawGrantTo?.let { addProperty("lastDrawGrantTo", it) }
                addProperty("lastDrawGrantCount", state.lastDrawGrantCount)
                state.winnerPubkey?.let { addProperty("winnerPubkey", it) }
                addProperty("lastActionText", Wild8sProtocol.sanitizeActionText(state.lastActionText))
                addProperty("reshuffleCount", state.reshuffleCount)
                if (state.dealtRoster.isNotEmpty()) {
                    add("dealtRoster", JsonArray().apply { state.dealtRoster.forEach { add(it) } })
                }
                state.openingTopCardId?.let { addProperty("openingTopCardId", it) }
                if (state.handRoots.isNotEmpty()) {
                    add("handRoots", JsonObject().apply {
                        state.handRoots.forEach { (k, v) -> addProperty(k, v) }
                    })
                }
                if (state.initialUsedMask.isNotEmpty()) {
                    add("initialUsedMask", JsonObject().apply {
                        state.initialUsedMask.forEach { (k, v) -> addProperty(k, v) }
                    })
                }
                if (state.drawGrants.isNotEmpty()) {
                    val ownerTable = state.dealtRoster.ifEmpty { state.handCounts.keys.sorted() }
                    val b64 = Base64.getUrlEncoder().withoutPadding()
                    add("drawGrants", JsonObject().apply {
                        state.drawGrants.forEach { (dseq, rec) ->
                            val ownerIdx = ownerTable.indexOf(rec.owner)
                            if (ownerIdx >= 0) {
                                val rootBytes = Wild8sProtocol.hexToBytes(rec.root)
                                if (rootBytes != null && rootBytes.size == 32) {
                                    val encodedRoot = b64.encodeToString(rootBytes)
                                    addProperty(dseq.toString(), "$ownerIdx:${rec.count}:${rec.usedMask}:$encodedRoot")
                                }
                            }
                        }
                    })
                }
                if (state.dealVerified) {
                    addProperty("dealVerified", true)
                }
            }
            val json = obj.toString()
            return if (json.length <= GameSessionStore.MAX_STATE_JSON_CHARS) json else null
        }

        fun decodeState(raw: String?): Wild8sState? {
            if (raw.isNullOrEmpty() || raw.length > GameSessionStore.MAX_STATE_JSON_CHARS) return null
            return try {
                val reader = JsonReader(StringReader(raw)).apply {
                    strictness = Strictness.STRICT
                }
                if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
                reader.beginObject()

                val seen = HashSet<String>()
                var round: Int? = null
                var phase: Wild8sPhase? = null
                var dealCommit: String? = null
                var topCardId: Int? = null
                var activeColor: Wild8sColor? = null
                var direction: Int? = null
                var turnPlayer: String? = null
                var awaitingDrawFor: String? = null
                var awaitingDrawCount: Int? = null
                var awaitingDrawReason: String? = null
                var drawPileCount: Int? = null
                val discardPile = ArrayList<Int>()
                val handCounts = LinkedHashMap<String, Int>()
                val calledLastCard = LinkedHashSet<String>()
                var drawGrantSeq: Int? = null
                var lastDrawGrantTo: String? = null
                var lastDrawGrantCount: Int? = null
                var winnerPubkey: String? = null
                var lastActionText = ""
                var reshuffleCount: Int? = null
                val handRoots = LinkedHashMap<String, String>()
                val initialUsedMask = LinkedHashMap<String, Int>()
                val rawDrawGrants = LinkedHashMap<Int, String>()
                val dealtRoster = ArrayList<String>()
                var openingTopCardId: Int? = null
                var dealVerified = false

                while (reader.hasNext()) {
                    val key = reader.nextName()
                    if (key !in STATE_TOP_KEYS || !seen.add(key)) return null
                    when (key) {
                        "round" -> {
                            round = readStrictInt(reader, Wild8sProtocol.MAX_ROUND) ?: return null
                            if (round < 1) return null
                        }
                        "phase" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            phase = Wild8sPhase.fromStored(reader.nextString()) ?: return null
                        }
                        "dealCommit" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            val c = reader.nextString()
                            if (!Wild8sProtocol.HEX64.matches(c)) return null
                            dealCommit = c
                        }
                        "topCardId" -> {
                            topCardId = readStrictInt(reader, Wild8sProtocol.DECK_SIZE - 1) ?: return null
                        }
                        "activeColor" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            activeColor = Wild8sColor.fromWireId(reader.nextString()) ?: return null
                        }
                        "direction" -> {
                            if (reader.peek() != JsonToken.NUMBER) return null
                            val s = reader.nextString()
                            direction = when (s) {
                                "1" -> 1
                                "-1" -> -1
                                else -> return null
                            }
                        }
                        "turnPlayer" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            val pk = reader.nextString()
                            if (!Wild8sProtocol.HEX64.matches(pk)) return null
                            turnPlayer = pk
                        }
                        "awaitingDrawFor" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            val pk = reader.nextString()
                            if (!Wild8sProtocol.HEX64.matches(pk)) return null
                            awaitingDrawFor = pk
                        }
                        "awaitingDrawCount" -> {
                            awaitingDrawCount = readStrictInt(reader, 4) ?: return null
                        }
                        "awaitingDrawReason" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            val r = reader.nextString()
                            if (r !in Wild8sProtocol.VALID_DRAW_REASONS) return null
                            awaitingDrawReason = r
                        }
                        "drawPileCount" -> {
                            drawPileCount = readStrictInt(reader, Wild8sProtocol.DECK_SIZE) ?: return null
                        }
                        "discardPile" -> {
                            if (reader.peek() != JsonToken.BEGIN_ARRAY) return null
                            reader.beginArray()
                            val seenCard = BooleanArray(Wild8sProtocol.DECK_SIZE)
                            while (reader.hasNext()) {
                                if (discardPile.size >= Wild8sProtocol.DECK_SIZE) return null
                                val id = readStrictInt(reader, Wild8sProtocol.DECK_SIZE - 1) ?: return null
                                if (seenCard[id]) return null
                                seenCard[id] = true
                                discardPile.add(id)
                            }
                            reader.endArray()
                        }
                        "handCounts" -> {
                            if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
                            reader.beginObject()
                            while (reader.hasNext()) {
                                if (handCounts.size >= Wild8sProtocol.MAX_PLAYERS) return null
                                val pk = reader.nextName()
                                if (!Wild8sProtocol.HEX64.matches(pk) || handCounts.containsKey(pk)) return null
                                val cnt = readStrictInt(reader, Wild8sProtocol.DECK_SIZE) ?: return null
                                handCounts[pk] = cnt
                            }
                            reader.endObject()
                        }
                        "calledLastCard" -> {
                            if (reader.peek() != JsonToken.BEGIN_ARRAY) return null
                            reader.beginArray()
                            while (reader.hasNext()) {
                                if (calledLastCard.size >= Wild8sProtocol.MAX_PLAYERS) return null
                                if (reader.peek() != JsonToken.STRING) return null
                                val pk = reader.nextString()
                                if (!Wild8sProtocol.HEX64.matches(pk) || !calledLastCard.add(pk)) return null
                            }
                            reader.endArray()
                        }
                        "drawGrantSeq" -> {
                            drawGrantSeq = readStrictInt(reader, Wild8sProtocol.MAX_DRAW_SEQ) ?: return null
                        }
                        "lastDrawGrantTo" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            val pk = reader.nextString()
                            if (!Wild8sProtocol.HEX64.matches(pk)) return null
                            lastDrawGrantTo = pk
                        }
                        "lastDrawGrantCount" -> {
                            lastDrawGrantCount = readStrictInt(reader, 4) ?: return null
                        }
                        "winnerPubkey" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            val pk = reader.nextString()
                            if (!Wild8sProtocol.HEX64.matches(pk)) return null
                            winnerPubkey = pk
                        }
                        "lastActionText" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            val rawText = reader.nextString()
                            if (!Wild8sProtocol.isCleanActionText(rawText)) return null
                            lastActionText = rawText
                        }
                        "reshuffleCount" -> {
                            reshuffleCount = readStrictInt(reader, 1_000) ?: return null
                        }
                        "handRoots" -> {
                            if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
                            reader.beginObject()
                            while (reader.hasNext()) {
                                if (handRoots.size >= Wild8sProtocol.MAX_PLAYERS) return null
                                val pk = reader.nextName()
                                if (!Wild8sProtocol.HEX64.matches(pk) || handRoots.containsKey(pk)) return null
                                if (reader.peek() != JsonToken.STRING) return null
                                val root = reader.nextString()
                                if (!Wild8sProtocol.HEX64.matches(root)) return null
                                handRoots[pk] = root
                            }
                            reader.endObject()
                        }
                        "initialUsedMask" -> {
                            if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
                            reader.beginObject()
                            while (reader.hasNext()) {
                                if (initialUsedMask.size >= Wild8sProtocol.MAX_PLAYERS) return null
                                val pk = reader.nextName()
                                if (!Wild8sProtocol.HEX64.matches(pk) || initialUsedMask.containsKey(pk)) return null
                                val mask = readStrictInt(reader, (1 shl Wild8sProtocol.INITIAL_HAND_SIZE) - 1) ?: return null
                                initialUsedMask[pk] = mask
                            }
                            reader.endObject()
                        }
                        "dealtRoster" -> {
                            if (reader.peek() != JsonToken.BEGIN_ARRAY) return null
                            reader.beginArray()
                            while (reader.hasNext()) {
                                if (dealtRoster.size >= Wild8sProtocol.MAX_PLAYERS) return null
                                if (reader.peek() != JsonToken.STRING) return null
                                val pk = reader.nextString()
                                if (!Wild8sProtocol.HEX64.matches(pk) || pk in dealtRoster) return null
                                dealtRoster.add(pk)
                            }
                            reader.endArray()
                        }
                        "openingTopCardId" -> {
                            openingTopCardId = readStrictInt(reader, Wild8sProtocol.DECK_SIZE - 1) ?: return null
                        }
                        "drawGrants" -> {
                            if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
                            reader.beginObject()
                            while (reader.hasNext()) {
                                if (rawDrawGrants.size >= Wild8sProtocol.DECK_SIZE) return null
                                val dseq = Wild8sProtocol.parseStrictPositiveInt(reader.nextName(), Wild8sProtocol.MAX_DRAW_SEQ)
                                    ?: return null
                                if (rawDrawGrants.containsKey(dseq)) return null
                                if (reader.peek() != JsonToken.STRING) return null
                                val packed = reader.nextString()
                                if (packed.length !in 48..64) return null
                                rawDrawGrants[dseq] = packed
                            }
                            reader.endObject()
                        }
                        "dealVerified" -> {
                            if (reader.peek() != JsonToken.BOOLEAN) return null
                            dealVerified = reader.nextBoolean()
                        }
                    }
                }
                reader.endObject()
                if (reader.peek() != JsonToken.END_DOCUMENT) return null

                val fRound = round ?: return null
                val fPhase = phase ?: return null
                val fDir = direction ?: return null
                val fAwaitCount = awaitingDrawCount ?: return null
                val fDrawPile = drawPileCount ?: return null
                val fDrawSeq = drawGrantSeq ?: return null
                val fLastGrantCount = lastDrawGrantCount ?: 0
                val fReshuffle = reshuffleCount ?: return null

                if (awaitingDrawFor == null && (fAwaitCount != 0 || awaitingDrawReason != null)) return null
                if (awaitingDrawFor != null && (fAwaitCount !in 1..4 || awaitingDrawReason == null)) return null
                if (lastDrawGrantTo == null && fLastGrantCount != 0) return null
                if (lastDrawGrantTo != null && fDrawSeq < 1) return null
                if (fPhase == Wild8sPhase.PLAYING && (topCardId == null || activeColor == null || turnPlayer == null || dealCommit == null)) {
                    return null
                }
                if (fPhase == Wild8sPhase.ROUND_OVER && winnerPubkey == null) return null

                val drawGrants = LinkedHashMap<Int, Wild8sDrawGrantRecord>(rawDrawGrants.size)
                if (rawDrawGrants.isNotEmpty()) {
                    val ownerTable = dealtRoster.ifEmpty { handCounts.keys.sorted() }
                    val b64Dec = Base64.getUrlDecoder()
                    for ((dseq, packed) in rawDrawGrants) {
                        val parts = packed.split(':')
                        if (parts.size != 4) return null
                        val ownerIdx = Wild8sProtocol.parseStrictNonNegativeInt(parts[0], Wild8sProtocol.MAX_PLAYERS - 1)
                            ?: return null
                        val gOwner = ownerTable.getOrNull(ownerIdx) ?: return null
                        val gCount = Wild8sProtocol.parseStrictPositiveInt(parts[1], 4) ?: return null
                        val gMask = Wild8sProtocol.parseStrictNonNegativeInt(parts[2], (1 shl gCount) - 1) ?: return null
                        val rootBytes = try {
                            b64Dec.decode(parts[3])
                        } catch (_: IllegalArgumentException) {
                            return null
                        }
                        if (rootBytes.size != 32) return null
                        drawGrants[dseq] = Wild8sDrawGrantRecord(
                            owner = gOwner,
                            root = Wild8sProtocol.bytesToHex(rootBytes),
                            count = gCount,
                            usedMask = gMask
                        )
                    }
                }

                Wild8sState(
                    round = fRound,
                    phase = fPhase,
                    dealCommit = dealCommit,
                    topCardId = topCardId,
                    activeColor = activeColor,
                    direction = fDir,
                    turnPlayer = turnPlayer,
                    awaitingDrawFor = awaitingDrawFor,
                    awaitingDrawCount = fAwaitCount,
                    awaitingDrawReason = awaitingDrawReason,
                    drawPileCount = fDrawPile,
                    discardPile = discardPile,
                    handCounts = handCounts,
                    calledLastCard = calledLastCard,
                    drawGrantSeq = fDrawSeq,
                    lastDrawGrantTo = lastDrawGrantTo,
                    lastDrawGrantCount = fLastGrantCount,
                    winnerPubkey = winnerPubkey,
                    lastActionText = lastActionText,
                    reshuffleCount = fReshuffle,
                    handRoots = handRoots,
                    initialUsedMask = initialUsedMask,
                    drawGrants = drawGrants,
                    dealtRoster = dealtRoster,
                    openingTopCardId = openingTopCardId,
                    dealVerified = dealVerified
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun isAllowedPrivateTransport(
            sessionTransport: GameTransport,
            incomingTransport: GameTransport
        ): Boolean = when (sessionTransport) {
            GameTransport.NEARBY_BLE -> incomingTransport == GameTransport.NEARBY_BLE
            GameTransport.CIRCLE -> incomingTransport == GameTransport.DIRECT_MESSAGE
            GameTransport.DIRECT_MESSAGE -> incomingTransport == GameTransport.DIRECT_MESSAGE
        }

        private fun parseTokenList(raw: String?, expectedCount: Int): List<String>? {
            if (raw.isNullOrEmpty()) return null
            val parts = raw.split(',')
            if (parts.size != expectedCount) return null
            if (parts.any { !Wild8sProtocol.HEX32.matches(it) }) return null
            return parts
        }

        private fun parseCardIdList(raw: String?, minCount: Int, maxCount: Int): List<Int>? {
            if (raw == null) return null
            if (raw.isEmpty()) {
                return if (minCount == 0) emptyList() else null
            }
            val parts = raw.split(',')
            if (parts.size !in minCount..maxCount) return null
            val seen = BooleanArray(Wild8sProtocol.DECK_SIZE)
            val out = ArrayList<Int>(parts.size)
            for (part in parts) {
                val id = Wild8sProtocol.parseStrictNonNegativeInt(part, Wild8sProtocol.DECK_SIZE - 1)
                    ?: return null
                if (seen[id]) return null
                seen[id] = true
                out.add(id)
            }
            return out
        }

        private fun readStrictInt(reader: JsonReader, max: Int): Int? {
            if (reader.peek() != JsonToken.NUMBER) return null
            return Wild8sProtocol.parseStrictNonNegativeInt(reader.nextString(), max)
        }

        private fun shuffleInPlace(list: MutableList<Int>, random: SecureRandom) {
            for (i in list.lastIndex downTo 1) {
                val j = random.nextInt(i + 1)
                val tmp = list[i]
                list[i] = list[j]
                list[j] = tmp
            }
        }
    }
}
