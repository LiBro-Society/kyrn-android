package app.kyrn.play.impostor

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
import java.util.TreeMap

class ImpostorEngine : GameMoveValidator {
    override fun validateMove(
        session: GameSession,
        senderPubkey: String,
        envelope: GameEnvelope
    ): MoveValidationResult {
        if (session.game != GameKind.IMPOSTOR) {
            return MoveValidationResult.Rejected("Wrong game kind")
        }
        if (envelope.op != GameOp.MOVE) {
            return MoveValidationResult.Rejected("Expected MOVE op")
        }
        if (session.status != GameSessionStatus.ACTIVE) {
            return MoveValidationResult.Rejected("Session is not active")
        }
        val sender = senderPubkey.trim().lowercase()
        if (!ImpostorProtocol.HEX64.matches(sender) || sender !in session.players) {
            return MoveValidationResult.Rejected("Sender not in session")
        }

        val state = if (session.stateJson == null) {
            ImpostorState()
        } else {
            decodeState(session.stateJson)
                ?: return MoveValidationResult.Rejected("Corrupt impostor state")
        }

        val payload = envelope.payload
        return when (payload["kind"]) {
            ImpostorProtocol.KIND_ROLE ->
                MoveValidationResult.Rejected("Private role envelopes must not enter shared room state")
            ImpostorProtocol.KIND_DEAL_COMMIT ->
                applyDealCommit(session, state, sender, payload)
            ImpostorProtocol.KIND_CLUE ->
                applyClue(session, state, sender, payload)
            ImpostorProtocol.KIND_VOTE ->
                applyVote(session, state, sender, payload)
            ImpostorProtocol.KIND_REVEAL ->
                applyReveal(session, state, sender, payload)
            ImpostorProtocol.KIND_NEXT_ROUND ->
                applyNextRound(session, state, sender, payload)
            else ->
                MoveValidationResult.Rejected("Unknown impostor move kind")
        }
    }

    private fun applyDealCommit(
        session: GameSession,
        state: ImpostorState,
        sender: String,
        payload: Map<String, String>
    ): MoveValidationResult {
        if (payload.keys != DEAL_COMMIT_KEYS) {
            return MoveValidationResult.Rejected("Invalid deal_commit keys")
        }
        if (sender != session.hostPubkey) {
            return MoveValidationResult.Rejected("Only host can deal")
        }
        val round = ImpostorProtocol.parseStrictNonNegativeInt(payload["round"], ImpostorProtocol.MAX_ROUND)
            ?: return MoveValidationResult.Rejected("Invalid round")
        if (state.phase != ImpostorPhase.WAITING_DEAL) {
            return MoveValidationResult.Rejected("Round already dealt", retryable = round > state.round)
        }
        if (round != state.round) {
            return MoveValidationResult.Rejected("Round mismatch", retryable = round > state.round)
        }
        val deckId = payload["deck"] ?: return MoveValidationResult.Rejected("Missing deck")
        if (!ImpostorWordDecks.isConcreteDeckId(deckId)) {
            return MoveValidationResult.Rejected("Invalid concrete deck")
        }
        val impostorCount = ImpostorProtocol.parseStrictNonNegativeInt(payload["impostors"], 2)
            ?: return MoveValidationResult.Rejected("Invalid impostor count")
        val maxImpostors = if (session.players.size >= ImpostorProtocol.TWO_IMPOSTOR_MIN_PLAYERS) 2 else 1
        if (impostorCount !in 1..maxImpostors) {
            return MoveValidationResult.Rejected("Impostor count out of bounds for ${session.players.size} players")
        }
        val hash = payload["hash"] ?: return MoveValidationResult.Rejected("Missing deal hash")
        if (!ImpostorProtocol.HEX64.matches(hash)) {
            return MoveValidationResult.Rejected("Invalid deal hash")
        }

        val rotated = rotatePlayers(session.players, state.round - 1)
        val nextState = ImpostorState(
            round = state.round,
            phase = ImpostorPhase.CLUES,
            deckId = deckId,
            impostorCount = impostorCount,
            dealHash = hash,
            clueOrder = rotated,
            clues = emptyList(),
            votes = emptyMap(),
            reveal = null
        )
        val encoded = encodeState(nextState)
            ?: return MoveValidationResult.Rejected("State exceeds max size")
        val nextTurn = session.players.indexOf(rotated.first()).coerceAtLeast(0)
        return MoveValidationResult.Accepted(nextStateJson = encoded, nextTurnIndex = nextTurn)
    }

    private fun applyClue(
        session: GameSession,
        state: ImpostorState,
        sender: String,
        payload: Map<String, String>
    ): MoveValidationResult {
        if (payload.keys != CLUE_KEYS) {
            return MoveValidationResult.Rejected("Invalid clue keys")
        }
        if (state.phase != ImpostorPhase.CLUES) {
            val waitingForDeal = state.phase == ImpostorPhase.WAITING_DEAL || state.phase == ImpostorPhase.REVEALED
            return MoveValidationResult.Rejected("Not in clue phase", retryable = waitingForDeal)
        }
        val round = ImpostorProtocol.parseStrictNonNegativeInt(payload["round"], ImpostorProtocol.MAX_ROUND)
            ?: return MoveValidationResult.Rejected("Invalid round")
        if (round != state.round) {
            return MoveValidationResult.Rejected("Round mismatch", retryable = round > state.round)
        }
        val active = state.activeCluePlayer(session.players)
            ?: return MoveValidationResult.Rejected("All active players already submitted clues")
        if (sender != active) {
            val canBeAhead = active != session.ownerPubkey
            return MoveValidationResult.Rejected("Not your turn to give a clue", retryable = canBeAhead)
        }
        if (state.clues.any { it.playerPubkey == sender }) {
            return MoveValidationResult.Rejected("Clue already submitted")
        }
        val rawText = payload["text"] ?: return MoveValidationResult.Rejected("Missing clue text")
        val cleanText = sanitizeAndValidateClue(rawText)
            ?: return MoveValidationResult.Rejected("Invalid clue text")

        val nextClues = state.clues + ImpostorClue(playerPubkey = sender, text = cleanText)
        val intermediate = state.copy(clues = nextClues)
        val nextActive = intermediate.activeCluePlayer(session.players)
        val nextState = if (nextActive == null) {
            intermediate.copy(phase = ImpostorPhase.VOTING)
        } else {
            intermediate
        }
        val encoded = encodeState(nextState)
            ?: return MoveValidationResult.Rejected("State exceeds max size")
        val nextTurn = if (nextActive != null) {
            session.players.indexOf(nextActive).coerceAtLeast(0)
        } else {
            0
        }
        return MoveValidationResult.Accepted(nextStateJson = encoded, nextTurnIndex = nextTurn)
    }

    private fun applyVote(
        session: GameSession,
        state: ImpostorState,
        sender: String,
        payload: Map<String, String>
    ): MoveValidationResult {
        if (payload.keys != VOTE_KEYS) {
            return MoveValidationResult.Rejected("Invalid vote keys")
        }
        val inVoting = state.phase == ImpostorPhase.VOTING ||
            (state.phase == ImpostorPhase.CLUES && state.activeCluePlayer(session.players) == null)
        if (!inVoting) {
            val beforeVoting = state.phase == ImpostorPhase.WAITING_DEAL || state.phase == ImpostorPhase.CLUES
            return MoveValidationResult.Rejected("Not in voting phase", retryable = beforeVoting)
        }
        val round = ImpostorProtocol.parseStrictNonNegativeInt(payload["round"], ImpostorProtocol.MAX_ROUND)
            ?: return MoveValidationResult.Rejected("Invalid round")
        if (round != state.round) {
            return MoveValidationResult.Rejected("Round mismatch", retryable = round > state.round)
        }
        if (state.votes.containsKey(sender)) {
            return MoveValidationResult.Rejected("Vote already cast")
        }
        val target = payload["target"] ?: return MoveValidationResult.Rejected("Missing vote target")
        if (!ImpostorProtocol.HEX64.matches(target)) {
            return MoveValidationResult.Rejected("Invalid vote target")
        }
        if (target !in session.players) {
            return MoveValidationResult.Rejected("Target is not an active player")
        }
        if (target == sender) {
            return MoveValidationResult.Rejected("Cannot vote for yourself")
        }

        val nextVotes = LinkedHashMap(state.votes).apply { put(sender, target) }
        val nextState = state.copy(phase = ImpostorPhase.VOTING, votes = nextVotes)
        val encoded = encodeState(nextState)
            ?: return MoveValidationResult.Rejected("State exceeds max size")
        return MoveValidationResult.Accepted(nextStateJson = encoded, nextTurnIndex = session.turnIndex)
    }

    private fun applyReveal(
        session: GameSession,
        state: ImpostorState,
        sender: String,
        payload: Map<String, String>
    ): MoveValidationResult {
        if (payload.keys != REVEAL_KEYS) {
            return MoveValidationResult.Rejected("Invalid reveal keys")
        }
        if (sender != session.hostPubkey) {
            return MoveValidationResult.Rejected("Only host can reveal")
        }
        val inVoting = state.phase == ImpostorPhase.VOTING ||
            (state.phase == ImpostorPhase.CLUES && state.activeCluePlayer(session.players) == null)
        if (!inVoting) {
            val beforeReveal = state.phase == ImpostorPhase.WAITING_DEAL || state.phase == ImpostorPhase.CLUES
            return MoveValidationResult.Rejected("Not ready to reveal", retryable = beforeReveal)
        }
        if (!state.allActivePlayersVoted(session.players)) {
            return MoveValidationResult.Rejected("Waiting for all players to vote", retryable = true)
        }
        val round = ImpostorProtocol.parseStrictNonNegativeInt(payload["round"], ImpostorProtocol.MAX_ROUND)
            ?: return MoveValidationResult.Rejected("Invalid round")
        if (round != state.round) {
            return MoveValidationResult.Rejected("Round mismatch", retryable = round > state.round)
        }
        val stateDeckId = state.deckId ?: return MoveValidationResult.Rejected("Missing committed deck")
        val stateHash = state.dealHash ?: return MoveValidationResult.Rejected("Missing deal hash")
        val deckId = payload["deck"] ?: return MoveValidationResult.Rejected("Missing deck")
        if (deckId != stateDeckId) {
            return MoveValidationResult.Rejected("Deck mismatch")
        }
        val deck = ImpostorWordDecks.deckById(deckId)
            ?: return MoveValidationResult.Rejected("Invalid deck")
        val wordIdx = ImpostorProtocol.parseStrictNonNegativeInt(payload["word"], deck.words.size - 1)
            ?: return MoveValidationResult.Rejected("Invalid word index")
        val rawImpostors = payload["impostors"] ?: return MoveValidationResult.Rejected("Missing impostors")
        val dealtRoster = state.clueOrder.ifEmpty { session.players }
        val impostors = parseSortedImpostors(rawImpostors, state.impostorCount, dealtRoster)
            ?: return MoveValidationResult.Rejected("Invalid impostor list")
        val saltHex = payload["salt"] ?: return MoveValidationResult.Rejected("Missing salt")
        if (!ImpostorProtocol.HEX64.matches(saltHex)) {
            return MoveValidationResult.Rejected("Invalid salt")
        }

        val validDeal = ImpostorProtocol.verifyDealHash(
            expectedDealHashHex = stateHash,
            sessionId = session.sessionId,
            round = state.round,
            deckId = stateDeckId,
            wordIndex = wordIdx,
            impostorCount = state.impostorCount,
            sortedImpostorPubkeys = impostors,
            saltHex = saltHex
        )
        if (!validDeal) {
            return MoveValidationResult.Rejected("Reveal does not match committed deal hash")
        }

        val activeSet = session.players.toHashSet()
        val dealtRosterSet = dealtRoster.toHashSet()
        val counts = TreeMap<String, Int>()
        for ((voter, target) in state.votes) {
            if (voter in activeSet && target in dealtRosterSet) {
                counts[target] = (counts[target] ?: 0) + 1
            }
        }
        val maxVotes = counts.values.maxOrNull() ?: 0
        val leaders = if (maxVotes > 0) counts.filterValues { it == maxVotes }.keys.toList() else emptyList()
        val ejected = if (leaders.size == 1) leaders.first() else null
        val allImpostorsResigned = impostors.none { it in activeSet }
        val winner = if (allImpostorsResigned || (ejected != null && ejected in impostors)) {
            ImpostorProtocol.WINNER_CREW
        } else {
            ImpostorProtocol.WINNER_IMPOSTOR
        }

        val nextState = state.copy(
            phase = ImpostorPhase.REVEALED,
            reveal = ImpostorReveal(
                deckId = stateDeckId,
                wordIndex = wordIdx,
                impostors = impostors,
                saltHex = saltHex,
                ejectedPubkey = ejected,
                winner = winner,
                voteCounts = counts,
                verifiedDeal = true
            )
        )
        val encoded = encodeState(nextState)
            ?: return MoveValidationResult.Rejected("State exceeds max size")
        return MoveValidationResult.Accepted(nextStateJson = encoded, nextTurnIndex = 0)
    }

    private fun applyNextRound(
        session: GameSession,
        state: ImpostorState,
        sender: String,
        payload: Map<String, String>
    ): MoveValidationResult {
        if (payload.keys != NEXT_ROUND_KEYS) {
            return MoveValidationResult.Rejected("Invalid next_round keys")
        }
        if (sender != session.hostPubkey) {
            return MoveValidationResult.Rejected("Only host can advance round")
        }
        if (state.phase != ImpostorPhase.REVEALED) {
            return MoveValidationResult.Rejected("Current round is not revealed", retryable = true)
        }
        val nextRound = ImpostorProtocol.parseStrictNonNegativeInt(payload["round"], ImpostorProtocol.MAX_ROUND)
            ?: return MoveValidationResult.Rejected("Invalid round")
        if (state.round >= ImpostorProtocol.MAX_ROUND || nextRound != state.round + 1) {
            return MoveValidationResult.Rejected("Round must increment by 1")
        }
        val nextState = ImpostorState(round = nextRound, phase = ImpostorPhase.WAITING_DEAL)
        val encoded = encodeState(nextState)
            ?: return MoveValidationResult.Rejected("State exceeds max size")
        return MoveValidationResult.Accepted(nextStateJson = encoded, nextTurnIndex = 0)
    }

    override fun onPlayerResigned(
        session: GameSession,
        resignedPubkey: String,
        remainingPlayers: List<String>,
        nextHostPubkey: String
    ): ResignReconciliation? {
        val state = session.stateJson?.let(::decodeState) ?: return ResignReconciliation(nextTurnIndex = 0)
        if (state.phase == ImpostorPhase.WAITING_DEAL || state.phase == ImpostorPhase.REVEALED) {
            return ResignReconciliation(nextTurnIndex = 0)
        }
        if (resignedPubkey == session.hostPubkey) {
            if (state.round >= ImpostorProtocol.MAX_ROUND) {
                return ResignReconciliation(nextTurnIndex = 0, completed = true)
            }
            val reset = ImpostorState(
                round = state.round + 1,
                phase = ImpostorPhase.WAITING_DEAL
            )
            return ResignReconciliation(
                nextStateJson = encodeState(reset),
                nextTurnIndex = 0
            )
        }
        if (state.phase == ImpostorPhase.CLUES && state.activeCluePlayer(remainingPlayers) == null) {
            val voting = state.copy(phase = ImpostorPhase.VOTING)
            return ResignReconciliation(
                nextStateJson = encodeState(voting),
                nextTurnIndex = 0
            )
        }
        return ResignReconciliation(nextTurnIndex = 0)
    }

    companion object {
        private val DEAL_COMMIT_KEYS = setOf("kind", "round", "deck", "impostors", "hash")
        private val CLUE_KEYS = setOf("kind", "round", "text")
        private val VOTE_KEYS = setOf("kind", "round", "target")
        private val REVEAL_KEYS = setOf("kind", "round", "deck", "word", "impostors", "salt")
        private val NEXT_ROUND_KEYS = setOf("kind", "round")
        private val IMPOSTOR_ROLE_ALLOWED_KEYS = setOf("kind", "round", "deck", "role", "to")
        private val CREW_ROLE_ALLOWED_KEYS = setOf("kind", "round", "deck", "role", "word", "to")

        private val STATE_TOP_KEYS = setOf(
            "round", "phase", "deckId", "impostorCount", "dealHash",
            "clueOrder", "clues", "votes", "reveal"
        )
        private val CLUE_OBJ_KEYS = setOf("p", "t")
        private val REVEAL_OBJ_KEYS = setOf(
            "deckId", "wordIndex", "impostors", "saltHex",
            "ejectedPubkey", "winner", "voteCounts", "verifiedDeal"
        )

        fun prepareDeal(
            session: GameSession,
            round: Int,
            commitSeq: Long,
            requestedDeckId: String? = ImpostorWordDecks.RANDOM_DECK_ID,
            requestedImpostorCount: Int = 1,
            random: SecureRandom = SecureRandom()
        ): PreparedImpostorDeal? {
            if (session.game != GameKind.IMPOSTOR) return null
            if (session.players.size !in ImpostorProtocol.MIN_PLAYERS..ImpostorProtocol.MAX_PLAYERS) return null
            if (round !in 1..ImpostorProtocol.MAX_ROUND || commitSeq < 0L) return null

            val deckId = ImpostorWordDecks.resolveDeckId(requestedDeckId, random)
            val deck = ImpostorWordDecks.deckById(deckId) ?: return null
            val wordIndex = random.nextInt(deck.words.size)
            val maxImpostors = if (session.players.size >= ImpostorProtocol.TWO_IMPOSTOR_MIN_PLAYERS) 2 else 1
            val impostorCount = requestedImpostorCount.coerceIn(1, maxImpostors)

            val pool = session.players.toMutableList()
            for (i in pool.lastIndex downTo 1) {
                val j = random.nextInt(i + 1)
                val tmp = pool[i]
                pool[i] = pool[j]
                pool[j] = tmp
            }
            val impostorPubkeys = pool.take(impostorCount).sorted()
            val impostorSet = impostorPubkeys.toHashSet()

            val saltBytes = ByteArray(32)
            random.nextBytes(saltBytes)
            val saltHex = ImpostorProtocol.bytesToHex(saltBytes)
            val dealHash = ImpostorProtocol.computeDealHashHex(
                sessionId = session.sessionId,
                round = round,
                deckId = deckId,
                wordIndex = wordIndex,
                impostorCount = impostorCount,
                sortedImpostorPubkeys = impostorPubkeys,
                saltBytes = saltBytes
            )

            val commitEnvelope = GameEnvelope(
                version = GameWireCodec.WIRE_VERSION,
                game = GameKind.IMPOSTOR,
                sessionId = session.sessionId,
                seq = commitSeq,
                op = GameOp.MOVE,
                payload = mapOf(
                    "kind" to ImpostorProtocol.KIND_DEAL_COMMIT,
                    "round" to round.toString(),
                    "deck" to deckId,
                    "impostors" to impostorCount.toString(),
                    "hash" to dealHash
                )
            )

            val hostSecret = HostDealSecret(
                sessionId = session.sessionId,
                round = round,
                deckId = deckId,
                wordIndex = wordIndex,
                impostorPubkeys = impostorPubkeys,
                saltHex = saltHex
            )

            val hostIsImpostor = session.hostPubkey in impostorSet
            val hostRole = ImpostorPrivateRole(
                sessionId = session.sessionId,
                round = round,
                role = if (hostIsImpostor) ImpostorRole.IMPOSTOR else ImpostorRole.CREW,
                deckId = deckId,
                wordIndex = if (hostIsImpostor) null else wordIndex
            )

            val peerRoles = LinkedHashMap<String, GameEnvelope>()
            for (player in session.players) {
                if (player == session.hostPubkey) continue
                val isImpostor = player in impostorSet
                val payload = if (isImpostor) {
                    mapOf(
                        "kind" to ImpostorProtocol.KIND_ROLE,
                        "round" to round.toString(),
                        "deck" to deckId,
                        "role" to ImpostorRole.IMPOSTOR.wireId,
                        "to" to player
                    )
                } else {
                    mapOf(
                        "kind" to ImpostorProtocol.KIND_ROLE,
                        "round" to round.toString(),
                        "deck" to deckId,
                        "role" to ImpostorRole.CREW.wireId,
                        "word" to wordIndex.toString(),
                        "to" to player
                    )
                }
                peerRoles[player] = GameEnvelope(
                    version = GameWireCodec.WIRE_VERSION,
                    game = GameKind.IMPOSTOR,
                    sessionId = session.sessionId,
                    seq = round.toLong(),
                    op = GameOp.MOVE,
                    payload = payload
                )
            }

            return PreparedImpostorDeal(
                commitEnvelope = commitEnvelope,
                hostSecret = hostSecret,
                hostRole = hostRole,
                peerRoleEnvelopes = peerRoles
            )
        }

        fun buildRevealEnvelope(session: GameSession, secret: HostDealSecret, seq: Long): GameEnvelope =
            GameEnvelope(
                version = GameWireCodec.WIRE_VERSION,
                game = GameKind.IMPOSTOR,
                sessionId = session.sessionId,
                seq = seq,
                op = GameOp.MOVE,
                payload = mapOf(
                    "kind" to ImpostorProtocol.KIND_REVEAL,
                    "round" to secret.round.toString(),
                    "deck" to secret.deckId,
                    "word" to secret.wordIndex.toString(),
                    "impostors" to secret.impostorPubkeys.joinToString(","),
                    "salt" to secret.saltHex
                )
            )

        fun validatePrivateRole(
            ownerPubkey: String,
            senderPubkey: String,
            incomingTransport: GameTransport,
            session: GameSession,
            envelope: GameEnvelope
        ): Pair<ImpostorPrivateRole?, String?> {
            if (envelope.game != GameKind.IMPOSTOR || envelope.op != GameOp.MOVE) {
                return null to "Not an impostor MOVE envelope"
            }
            if (envelope.payload["kind"] != ImpostorProtocol.KIND_ROLE) {
                return null to "Not a role envelope"
            }
            if (session.game != GameKind.IMPOSTOR ||
                (session.status != GameSessionStatus.ACTIVE && session.status != GameSessionStatus.LOBBY)
            ) {
                return null to "Session is not an active or lobby impostor game"
            }
            val transportOk = when (session.transport) {
                GameTransport.NEARBY_BLE -> incomingTransport == GameTransport.NEARBY_BLE
                GameTransport.CIRCLE -> incomingTransport == GameTransport.DIRECT_MESSAGE
                GameTransport.DIRECT_MESSAGE -> false
            }
            if (!transportOk) {
                return null to "Role transport mismatch"
            }
            val normOwner = ownerPubkey.trim().lowercase()
            val normSender = senderPubkey.trim().lowercase()
            if (!ImpostorProtocol.HEX64.matches(normOwner) || !ImpostorProtocol.HEX64.matches(normSender)) {
                return null to "Invalid pubkey"
            }
            if (normSender != session.hostPubkey) {
                return null to "Only host can send roles"
            }
            if (normOwner !in session.players) {
                return null to "Owner is not a player in this session"
            }
            val payload = envelope.payload
            val to = payload["to"]
            if (to == null || to != normOwner) {
                return null to "Role packet addressed to a different player"
            }
            val round = ImpostorProtocol.parseStrictNonNegativeInt(payload["round"], ImpostorProtocol.MAX_ROUND)
                ?: return null to "Invalid role round"
            if (round < 1) {
                return null to "Invalid role round"
            }
            val deckId = payload["deck"] ?: return null to "Missing role deck"
            val deck = ImpostorWordDecks.deckById(deckId)
                ?: return null to "Invalid role deck"

            if (session.status == GameSessionStatus.LOBBY) {
                if (round != 1) {
                    return null to "Role round mismatch for lobby"
                }
            } else {
                val state = if (session.stateJson == null) {
                    ImpostorState()
                } else {
                    decodeState(session.stateJson) ?: return null to "Corrupt impostor state"
                }
                if (round != state.round) {
                    return null to "Role round mismatch"
                }
                if (state.phase != ImpostorPhase.WAITING_DEAL && state.deckId != null && deckId != state.deckId) {
                    return null to "Role deck mismatch"
                }
            }
            val role = ImpostorRole.fromWireId(payload["role"])
                ?: return null to "Invalid role value"

            return when (role) {
                ImpostorRole.IMPOSTOR -> {
                    if (payload.containsKey("word")) {
                        return null to "Impostor role must not contain word"
                    }
                    if (!IMPOSTOR_ROLE_ALLOWED_KEYS.containsAll(payload.keys)) {
                        return null to "Unexpected keys in impostor role"
                    }
                    ImpostorPrivateRole(
                        sessionId = session.sessionId,
                        round = round,
                        role = ImpostorRole.IMPOSTOR,
                        deckId = deckId,
                        wordIndex = null
                    ) to null
                }
                ImpostorRole.CREW -> {
                    if (!CREW_ROLE_ALLOWED_KEYS.containsAll(payload.keys)) {
                        return null to "Unexpected keys in crew role"
                    }
                    val wordIdx = ImpostorProtocol.parseStrictNonNegativeInt(payload["word"], deck.words.size - 1)
                        ?: return null to "Invalid or missing crew word index"
                    ImpostorPrivateRole(
                        sessionId = session.sessionId,
                        round = round,
                        role = ImpostorRole.CREW,
                        deckId = deckId,
                        wordIndex = wordIdx
                    ) to null
                }
            }
        }

        fun sanitizeAndValidateClue(raw: String): String? {
            if (raw.length > ImpostorProtocol.MAX_CLUE_CHARS * 2) return null
            if (ImpostorProtocol.CONTROL_OR_FORMAT.containsMatchIn(raw)) return null
            if (ImpostorProtocol.hasUnpairedSurrogate(raw)) return null
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > ImpostorProtocol.MAX_CLUE_CHARS) return null
            if (ImpostorProtocol.CONTROL_OR_FORMAT.containsMatchIn(trimmed)) return null
            return trimmed
        }

        fun encodeState(state: ImpostorState): String? {
            val obj = JsonObject().apply {
                addProperty("round", state.round)
                addProperty("phase", state.phase.name)
                state.deckId?.let { addProperty("deckId", it) }
                addProperty("impostorCount", state.impostorCount)
                state.dealHash?.let { addProperty("dealHash", it) }
                add("clueOrder", JsonArray().apply { state.clueOrder.forEach { add(it) } })
                add("clues", JsonArray().apply {
                    state.clues.forEach { c ->
                        add(JsonObject().apply {
                            addProperty("p", c.playerPubkey)
                            addProperty("t", c.text)
                        })
                    }
                })
                add("votes", JsonObject().apply {
                    state.votes.forEach { (k, v) -> addProperty(k, v) }
                })
                state.reveal?.let { r ->
                    add("reveal", JsonObject().apply {
                        addProperty("deckId", r.deckId)
                        addProperty("wordIndex", r.wordIndex)
                        add("impostors", JsonArray().apply { r.impostors.forEach { add(it) } })
                        addProperty("saltHex", r.saltHex)
                        r.ejectedPubkey?.let { addProperty("ejectedPubkey", it) }
                        addProperty("winner", r.winner)
                        add("voteCounts", JsonObject().apply {
                            r.voteCounts.forEach { (k, v) -> addProperty(k, v) }
                        })
                        addProperty("verifiedDeal", r.verifiedDeal)
                    })
                }
            }
            val json = obj.toString()
            return if (json.length <= GameSessionStore.MAX_STATE_JSON_CHARS) json else null
        }

        fun decodeState(raw: String?): ImpostorState? {
            if (raw.isNullOrEmpty() || raw.length > GameSessionStore.MAX_STATE_JSON_CHARS) return null
            return try {
                val reader = JsonReader(StringReader(raw)).apply {
                    strictness = Strictness.STRICT
                }
                if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
                reader.beginObject()

                val seen = HashSet<String>()
                var round: Int? = null
                var phase: ImpostorPhase? = null
                var deckId: String? = null
                var impostorCount: Int? = null
                var dealHash: String? = null
                val clueOrder = ArrayList<String>()
                val clues = ArrayList<ImpostorClue>()
                val votes = LinkedHashMap<String, String>()
                var reveal: ImpostorReveal? = null

                while (reader.hasNext()) {
                    val key = reader.nextName()
                    if (key !in STATE_TOP_KEYS || !seen.add(key)) return null
                    when (key) {
                        "round" -> {
                            round = readStrictInt(reader, ImpostorProtocol.MAX_ROUND) ?: return null
                            if (round < 1) return null
                        }
                        "phase" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            phase = ImpostorPhase.fromStored(reader.nextString()) ?: return null
                        }
                        "deckId" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            val d = reader.nextString()
                            if (!ImpostorWordDecks.isConcreteDeckId(d)) return null
                            deckId = d
                        }
                        "impostorCount" -> {
                            val c = readStrictInt(reader, 2) ?: return null
                            if (c !in 1..2) return null
                            impostorCount = c
                        }
                        "dealHash" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            val h = reader.nextString()
                            if (!ImpostorProtocol.HEX64.matches(h)) return null
                            dealHash = h
                        }
                        "clueOrder" -> {
                            if (reader.peek() != JsonToken.BEGIN_ARRAY) return null
                            reader.beginArray()
                            while (reader.hasNext()) {
                                if (clueOrder.size >= ImpostorProtocol.MAX_PLAYERS) return null
                                if (reader.peek() != JsonToken.STRING) return null
                                val pk = reader.nextString()
                                if (!ImpostorProtocol.HEX64.matches(pk) || pk in clueOrder) return null
                                clueOrder.add(pk)
                            }
                            reader.endArray()
                        }
                        "clues" -> {
                            if (reader.peek() != JsonToken.BEGIN_ARRAY) return null
                            reader.beginArray()
                            while (reader.hasNext()) {
                                if (clues.size >= ImpostorProtocol.MAX_PLAYERS) return null
                                if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
                                reader.beginObject()
                                val cSeen = HashSet<String>()
                                var cp: String? = null
                                var ct: String? = null
                                while (reader.hasNext()) {
                                    val ck = reader.nextName()
                                    if (ck !in CLUE_OBJ_KEYS || !cSeen.add(ck)) return null
                                    if (reader.peek() != JsonToken.STRING) return null
                                    if (ck == "p") cp = reader.nextString() else ct = reader.nextString()
                                }
                                reader.endObject()
                                if (cp == null || !ImpostorProtocol.HEX64.matches(cp)) return null
                                if (clues.any { it.playerPubkey == cp }) return null
                                val clean = ct?.let(::sanitizeAndValidateClue) ?: return null
                                clues.add(ImpostorClue(playerPubkey = cp, text = clean))
                            }
                            reader.endArray()
                        }
                        "votes" -> {
                            if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
                            reader.beginObject()
                            while (reader.hasNext()) {
                                if (votes.size >= ImpostorProtocol.MAX_PLAYERS) return null
                                val voter = reader.nextName()
                                if (!ImpostorProtocol.HEX64.matches(voter) || votes.containsKey(voter)) return null
                                if (reader.peek() != JsonToken.STRING) return null
                                val target = reader.nextString()
                                if (!ImpostorProtocol.HEX64.matches(target) || target == voter) return null
                                votes[voter] = target
                            }
                            reader.endObject()
                        }
                        "reveal" -> {
                            reveal = readRevealObject(reader) ?: return null
                        }
                    }
                }
                reader.endObject()
                if (reader.peek() != JsonToken.END_DOCUMENT) return null

                val finalRound = round ?: return null
                val finalPhase = phase ?: return null
                val finalCount = impostorCount ?: return null

                ImpostorState(
                    round = finalRound,
                    phase = finalPhase,
                    deckId = deckId,
                    impostorCount = finalCount,
                    dealHash = dealHash,
                    clueOrder = clueOrder,
                    clues = clues,
                    votes = votes,
                    reveal = reveal
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun readRevealObject(reader: JsonReader): ImpostorReveal? {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
            reader.beginObject()
            val seen = HashSet<String>()
            var deckId: String? = null
            var wordIndex: Int? = null
            val impostors = ArrayList<String>()
            var saltHex: String? = null
            var ejected: String? = null
            var winner: String? = null
            val voteCounts = LinkedHashMap<String, Int>()
            var verifiedDeal: Boolean? = null

            while (reader.hasNext()) {
                val key = reader.nextName()
                if (key !in REVEAL_OBJ_KEYS || !seen.add(key)) return null
                when (key) {
                    "deckId" -> {
                        if (reader.peek() != JsonToken.STRING) return null
                        val d = reader.nextString()
                        if (!ImpostorWordDecks.isConcreteDeckId(d)) return null
                        deckId = d
                    }
                    "wordIndex" -> {
                        wordIndex = readStrictInt(reader, 1000) ?: return null
                    }
                    "impostors" -> {
                        if (reader.peek() != JsonToken.BEGIN_ARRAY) return null
                        reader.beginArray()
                        while (reader.hasNext()) {
                            if (impostors.size >= 2) return null
                            if (reader.peek() != JsonToken.STRING) return null
                            val pk = reader.nextString()
                            if (!ImpostorProtocol.HEX64.matches(pk) || pk in impostors) return null
                            impostors.add(pk)
                        }
                        reader.endArray()
                    }
                    "saltHex" -> {
                        if (reader.peek() != JsonToken.STRING) return null
                        val s = reader.nextString()
                        if (!ImpostorProtocol.HEX64.matches(s)) return null
                        saltHex = s
                    }
                    "ejectedPubkey" -> {
                        if (reader.peek() != JsonToken.STRING) return null
                        val ep = reader.nextString()
                        if (!ImpostorProtocol.HEX64.matches(ep)) return null
                        ejected = ep
                    }
                    "winner" -> {
                        if (reader.peek() != JsonToken.STRING) return null
                        val w = reader.nextString()
                        if (w != ImpostorProtocol.WINNER_CREW && w != ImpostorProtocol.WINNER_IMPOSTOR) {
                            return null
                        }
                        winner = w
                    }
                    "voteCounts" -> {
                        if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
                        reader.beginObject()
                        while (reader.hasNext()) {
                            if (voteCounts.size >= ImpostorProtocol.MAX_PLAYERS) return null
                            val pk = reader.nextName()
                            if (!ImpostorProtocol.HEX64.matches(pk) || voteCounts.containsKey(pk)) return null
                            val count = readStrictInt(reader, ImpostorProtocol.MAX_PLAYERS) ?: return null
                            voteCounts[pk] = count
                        }
                        reader.endObject()
                    }
                    "verifiedDeal" -> {
                        if (reader.peek() != JsonToken.BOOLEAN) return null
                        verifiedDeal = reader.nextBoolean()
                    }
                }
            }
            reader.endObject()

            val fDeck = deckId ?: return null
            val fWord = wordIndex ?: return null
            if (ImpostorWordDecks.wordAt(fDeck, fWord) == null) return null
            val fSalt = saltHex ?: return null
            val fWinner = winner ?: return null
            val fVerified = verifiedDeal ?: return null
            if (impostors.isEmpty() || impostors.distinct().sorted() != impostors) return null

            return ImpostorReveal(
                deckId = fDeck,
                wordIndex = fWord,
                impostors = impostors,
                saltHex = fSalt,
                ejectedPubkey = ejected,
                winner = fWinner,
                voteCounts = voteCounts,
                verifiedDeal = fVerified
            )
        }

        private fun readStrictInt(reader: JsonReader, max: Int): Int? {
            if (reader.peek() != JsonToken.NUMBER) return null
            val raw = reader.nextString()
            return ImpostorProtocol.parseStrictNonNegativeInt(raw, max)
        }

        private fun parseSortedImpostors(
            raw: String,
            expectedCount: Int,
            activePlayers: List<String>
        ): List<String>? {
            if (raw.isEmpty()) return null
            val parts = raw.split(',')
            if (parts.size != expectedCount) return null
            val activeSet = activePlayers.toHashSet()
            for (pk in parts) {
                if (!ImpostorProtocol.HEX64.matches(pk) || pk !in activeSet) return null
            }
            if (parts.distinct().sorted() != parts) return null
            return parts
        }

        private fun rotatePlayers(players: List<String>, offset: Int): List<String> {
            if (players.isEmpty()) return emptyList()
            val shift = ((offset % players.size) + players.size) % players.size
            if (shift == 0) return players.toList()
            return players.subList(shift, players.size) + players.subList(0, shift)
        }
    }
}
