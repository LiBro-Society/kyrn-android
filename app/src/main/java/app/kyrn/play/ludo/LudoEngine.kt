package app.kyrn.play.ludo

import app.kyrn.play.core.CommitRevealRng
import app.kyrn.play.core.CommitRevealRound
import app.kyrn.play.core.GameEnvelope
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameMoveValidator
import app.kyrn.play.core.GameOp
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameSessionStore
import app.kyrn.play.core.MoveValidationResult
import app.kyrn.play.core.ResignReconciliation
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.io.StringReader
import java.io.StringWriter

data class LudoMoveOutcome(
    val nextState: LudoState,
    val bonusTurn: Boolean,
    val captured: List<Pair<Int, Int>>,
    val finishedToken: Boolean,
    val won: Boolean,
    val passed: Boolean
)

object LudoRules {
    fun isForfeitRoll(state: LudoState, dice: Int): Boolean =
        dice == LudoProtocol.ENTRY_ROLL &&
            state.consecutiveSixes >= LudoProtocol.MAX_CONSECUTIVE_SIXES - 1

    fun legalTokenMoves(state: LudoState, playerIndex: Int, dice: Int): List<Int> {
        if (dice !in 1..LudoProtocol.DICE_FACES) return emptyList()
        val row = state.tokens.getOrNull(playerIndex) ?: return emptyList()
        if (row.size != LudoProtocol.TOKENS_PER_PLAYER) return emptyList()
        if (state.winnerPubkey != null) return emptyList()
        if (isForfeitRoll(state, dice)) return emptyList()
        val out = ArrayList<Int>(LudoProtocol.TOKENS_PER_PLAYER)
        for (t in row.indices) {
            if (targetProgress(row[t], dice) != null) out.add(t)
        }
        return out
    }

    fun targetProgress(progress: Int, dice: Int): Int? {
        if (dice !in 1..LudoProtocol.DICE_FACES) return null
        return when {
            progress == LudoProtocol.PROGRESS_YARD ->
                if (dice == LudoProtocol.ENTRY_ROLL) LudoProtocol.PROGRESS_TRACK_START else null
            progress in LudoProtocol.PROGRESS_TRACK_START until LudoProtocol.PROGRESS_HOME -> {
                val next = progress + dice
                if (next <= LudoProtocol.PROGRESS_HOME) next else null
            }
            else -> null
        }
    }

    fun applyMove(state: LudoState, playerIndex: Int, dice: Int, tokenIndex: Int): LudoMoveOutcome? {
        if (!isStructurallyPlayable(state, playerIndex)) return null
        if (tokenIndex !in 0 until LudoProtocol.TOKENS_PER_PLAYER) return null
        if (tokenIndex !in legalTokenMoves(state, playerIndex, dice)) return null
        val color = state.colorOf(playerIndex) ?: return null
        val from = state.tokens[playerIndex][tokenIndex]
        val to = targetProgress(from, dice) ?: return null

        val next = state.tokens.map { it.toMutableList() }.toMutableList()
        next[playerIndex][tokenIndex] = to

        val captured = ArrayList<Pair<Int, Int>>()
        val landing = LudoProtocol.absoluteSquare(color, to)
        if (landing != null && !LudoProtocol.isSafeSquare(landing)) {
            for (seat in next.indices) {
                if (seat == playerIndex) continue
                val otherColor = state.colorOf(seat) ?: continue
                for (t in next[seat].indices) {
                    val q = next[seat][t]
                    if (LudoProtocol.absoluteSquare(otherColor, q) == landing) {
                        next[seat][t] = LudoProtocol.PROGRESS_YARD
                        captured.add(seat to t)
                    }
                }
            }
        }

        val finished = to == LudoProtocol.PROGRESS_HOME
        val won = next[playerIndex].all { it == LudoProtocol.PROGRESS_HOME }
        val rolledSix = dice == LudoProtocol.ENTRY_ROLL
        val bonus = !won && (rolledSix || captured.isNotEmpty() || finished)
        val nextSixes = if (bonus && rolledSix) state.consecutiveSixes + 1 else 0

        val nextState = state.copy(
            rollSeq = state.rollSeq + 1L,
            consecutiveSixes = nextSixes,
            tokens = next.map { it.toList() },
            lastDice = dice,
            lastMoverIndex = playerIndex,
            lastMovedToken = tokenIndex,
            lastCapturedPlayer = captured.firstOrNull()?.first,
            lastCapturedToken = captured.firstOrNull()?.second,
            winnerPubkey = if (won) state.seats[playerIndex] else null
        )
        return LudoMoveOutcome(
            nextState = nextState,
            bonusTurn = bonus,
            captured = captured,
            finishedToken = finished,
            won = won,
            passed = false
        )
    }

    fun applyPass(state: LudoState, playerIndex: Int, dice: Int): LudoMoveOutcome? {
        if (!isStructurallyPlayable(state, playerIndex)) return null
        if (dice !in 1..LudoProtocol.DICE_FACES) return null
        if (legalTokenMoves(state, playerIndex, dice).isNotEmpty()) return null
        val nextState = state.copy(
            rollSeq = state.rollSeq + 1L,
            consecutiveSixes = 0,
            lastDice = dice,
            lastMoverIndex = playerIndex,
            lastMovedToken = null,
            lastCapturedPlayer = null,
            lastCapturedToken = null
        )
        return LudoMoveOutcome(
            nextState = nextState,
            bonusTurn = false,
            captured = emptyList(),
            finishedToken = false,
            won = false,
            passed = true
        )
    }

    fun hasWon(state: LudoState, playerIndex: Int): Boolean =
        state.tokens.getOrNull(playerIndex)?.let { row ->
            row.size == LudoProtocol.TOKENS_PER_PLAYER && row.all { it == LudoProtocol.PROGRESS_HOME }
        } ?: false

    fun withInertSeats(state: LudoState, activeSeats: Set<Int>): LudoState {
        if (state.tokens.indices.all { it in activeSeats }) return state
        return state.copy(
            tokens = state.tokens.mapIndexed { i, row ->
                if (i in activeSeats) row else List(row.size) { LudoProtocol.PROGRESS_YARD }
            }
        )
    }

    private fun isStructurallyPlayable(state: LudoState, playerIndex: Int): Boolean {
        if (state.winnerPubkey != null) return false
        if (state.seats.size !in LudoProtocol.MIN_PLAYERS..LudoProtocol.MAX_PLAYERS) return false
        if (state.tokens.size != state.seats.size) return false
        if (playerIndex !in state.seats.indices) return false
        if (state.rollSeq !in 0L until LudoProtocol.MAX_ROLL_SEQ) return false
        return state.tokens.all { row ->
            row.size == LudoProtocol.TOKENS_PER_PLAYER && row.all(LudoProtocol::isValidProgress)
        }
    }
}

class LudoEngine : GameMoveValidator {
    override fun validateMove(
        session: GameSession,
        senderPubkey: String,
        envelope: GameEnvelope
    ): MoveValidationResult = try {
        validateMoveInternal(session, senderPubkey, envelope)
    } catch (_: Exception) {
        MoveValidationResult.Rejected("Invalid ludo move")
    }

    override fun onPlayerResigned(
        session: GameSession,
        resignedPubkey: String,
        remainingPlayers: List<String>,
        nextHostPubkey: String
    ): ResignReconciliation? {
        val rawState = stateForSession(session) ?: return null
        val activeSeats = remainingPlayers.mapNotNull { pk ->
            rawState.seats.indexOf(pk).takeIf { it >= 0 }
        }.toSet()
        val inert = LudoRules.withInertSeats(rawState, activeSeats)

        val oldActive = session.players.getOrNull(session.turnIndex)
        val turnPlayerResigned = oldActive == resignedPubkey
        val nextTurnIndex = if (!turnPlayerResigned && oldActive != null) {
            remainingPlayers.indexOf(oldActive).coerceAtLeast(0)
        } else {
            session.turnIndex % remainingPlayers.size
        }
        val nextConsecutiveSixes = if (turnPlayerResigned) 0 else inert.consecutiveSixes

        val currentRound = session.commitRound
        val nextCommitRound: CommitRevealRound? = null
        var overrideCommitRound = false
        var nextRollSeq = inert.rollSeq

        if (currentRound != null) {
            overrideCommitRound = true
            if (nextRollSeq < LudoProtocol.MAX_ROLL_SEQ) {
                nextRollSeq += 1L
            }
        }

        val nextState = inert.copy(
            rollSeq = nextRollSeq,
            consecutiveSixes = nextConsecutiveSixes
        )
        return ResignReconciliation(
            nextStateJson = encodeState(nextState),
            nextTurnIndex = nextTurnIndex,
            nextCommitRound = nextCommitRound,
            overrideCommitRound = overrideCommitRound,
            completed = false
        )
    }

    override fun canStartCommitRound(session: GameSession, roundSeq: Long): Boolean {
        val state = stateForSession(session) ?: return false
        return state.winnerPubkey == null && state.rollSeq == roundSeq
    }

    private fun validateMoveInternal(
        session: GameSession,
        senderPubkey: String,
        envelope: GameEnvelope
    ): MoveValidationResult {
        if (session.game != GameKind.LUDO || envelope.game != GameKind.LUDO) {
            return MoveValidationResult.Rejected("Wrong game kind")
        }
        if (envelope.op != GameOp.MOVE) {
            return MoveValidationResult.Rejected("Expected MOVE op")
        }
        if (session.status != GameSessionStatus.ACTIVE) {
            return MoveValidationResult.Rejected("Session is not active")
        }
        if (session.players.size !in LudoProtocol.MIN_PLAYERS..LudoProtocol.MAX_PLAYERS) {
            return MoveValidationResult.Rejected("Player count out of bounds")
        }
        val sender = senderPubkey.trim().lowercase()
        if (!LudoProtocol.HEX64.matches(sender) || sender !in session.players) {
            return MoveValidationResult.Rejected("Sender not in session")
        }

        val rawState = stateForSession(session)
            ?: return MoveValidationResult.Rejected("Corrupt ludo state")
        if (session.players.any { it !in rawState.seats }) {
            return MoveValidationResult.Rejected("Player roster mismatch")
        }
        if (rawState.winnerPubkey != null) {
            return MoveValidationResult.Rejected("Match already won")
        }
        val activeSeats = session.players.map { rawState.seats.indexOf(it) }.toSet()
        val state = LudoRules.withInertSeats(rawState, activeSeats)

        val activePlayer = session.players.getOrNull(session.turnIndex)
            ?: return MoveValidationResult.Rejected("Invalid turn index")
        val seatIndex = state.seats.indexOf(sender)

        val payload = envelope.payload
        val action = payload["action"]
        when (action) {
            LudoProtocol.ACTION_MOVE -> if (payload.keys != MOVE_KEYS) {
                return MoveValidationResult.Rejected("Invalid move keys")
            }
            LudoProtocol.ACTION_PASS -> if (payload.keys != PASS_KEYS) {
                return MoveValidationResult.Rejected("Invalid pass keys")
            }
            else -> return MoveValidationResult.Rejected("Unknown ludo action")
        }
        val roll = LudoProtocol.parseStrictNonNegativeLong(payload["roll"], LudoProtocol.MAX_ROLL_SEQ)
            ?: return MoveValidationResult.Rejected("Invalid roll sequence")
        if (roll != state.rollSeq) {
            return MoveValidationResult.Rejected("Wrong roll sequence", retryable = roll > state.rollSeq)
        }
        if (sender != activePlayer) {
            return MoveValidationResult.Rejected("Not your turn")
        }
        if (state.rollSeq >= LudoProtocol.MAX_ROLL_SEQ) {
            return MoveValidationResult.Rejected("Roll limit reached")
        }
        val round = session.commitRound
            ?: return MoveValidationResult.Rejected("Dice not rolled yet", retryable = true)
        if (round.roundSeq != state.rollSeq) {
            return MoveValidationResult.Rejected("Dice round mismatch", retryable = round.roundSeq < state.rollSeq)
        }
        val dice = deriveDiceRoll(session.sessionId, round, session.players)
            ?: return MoveValidationResult.Rejected("Dice roll not fully committed and revealed", retryable = true)

        val outcome = if (action == LudoProtocol.ACTION_MOVE) {
            val token = LudoProtocol.parseStrictNonNegativeInt(
                payload["token"],
                LudoProtocol.TOKENS_PER_PLAYER - 1
            ) ?: return MoveValidationResult.Rejected("Invalid token index")
            LudoRules.applyMove(state, seatIndex, dice, token)
                ?: return MoveValidationResult.Rejected("Illegal token move")
        } else {
            LudoRules.applyPass(state, seatIndex, dice)
                ?: return MoveValidationResult.Rejected("Pass not allowed while a move is legal")
        }

        val encoded = encodeState(outcome.nextState)
            ?: return MoveValidationResult.Rejected("State exceeds max size")
        val nextTurn = if (outcome.won || outcome.bonusTurn) {
            session.turnIndex
        } else {
            (session.turnIndex + 1) % session.players.size
        }
        return MoveValidationResult.Accepted(
            nextStateJson = encoded,
            nextTurnIndex = nextTurn,
            completed = outcome.won
        )
    }

    companion object {
        private val MOVE_KEYS = setOf("action", "roll", "token")
        private val PASS_KEYS = setOf("action", "roll")

        private val STATE_KEYS = setOf(
            "rollSeq", "consecutiveSixes", "seats", "tokens", "lastDice", "lastMoverIndex",
            "lastMovedToken", "lastCapturedPlayer", "lastCapturedToken", "winnerPubkey"
        )

        fun stateForSession(session: GameSession): LudoState? {
            val raw = session.stateJson
            if (raw == null) {
                if (session.players.size !in LudoProtocol.MIN_PLAYERS..LudoProtocol.MAX_PLAYERS) return null
                return LudoState.initial(session.players)
            }
            return decodeState(raw)
        }

        fun deriveDiceRoll(
            sessionId: String,
            commitRound: CommitRevealRound?,
            players: List<String>
        ): Int? {
            val round = commitRound ?: return null
            return try {
                if (!LudoProtocol.SID32.matches(sessionId)) return null
                if (round.roundSeq !in 0L..LudoProtocol.MAX_ROLL_SEQ) return null
                if (players.isEmpty() || players.size > LudoProtocol.MAX_PLAYERS) return null
                val set = players.toSet()
                if (set.size != players.size || set.any { !LudoProtocol.HEX64.matches(it) }) return null
                if (round.commitments.keys != set || round.reveals.keys != set) return null
                for (p in players) {
                    val commitment = round.commitments[p] ?: return null
                    val nonce = round.reveals[p] ?: return null
                    if (!CommitRevealRng.verifyReveal(commitment, nonce, sessionId, round.roundSeq, p)) {
                        return null
                    }
                }
                val seed = CommitRevealRng.deriveSeed(sessionId, round.roundSeq, round.reveals)
                CommitRevealRng.deriveUniformInt(seed, 0, LudoProtocol.DICE_FACES) + 1
            } catch (_: Exception) {
                null
            }
        }

        fun currentDice(session: GameSession): Int? {
            val state = stateForSession(session) ?: return null
            val round = session.commitRound ?: return null
            if (round.roundSeq != state.rollSeq) return null
            return deriveDiceRoll(session.sessionId, round, session.players)
        }

        fun encodeState(state: LudoState): String? {
            if (!isStructurallyValid(state)) return null
            return try {
                val sw = StringWriter()
                JsonWriter(sw).use { w ->
                    w.strictness = Strictness.STRICT
                    w.beginObject()
                    w.name("rollSeq").value(state.rollSeq)
                    w.name("consecutiveSixes").value(state.consecutiveSixes.toLong())
                    w.name("seats").beginArray()
                    state.seats.forEach { w.value(it) }
                    w.endArray()
                    w.name("tokens").beginArray()
                    state.tokens.forEach { row ->
                        w.beginArray()
                        row.forEach { w.value(it.toLong()) }
                        w.endArray()
                    }
                    w.endArray()
                    state.lastDice?.let { w.name("lastDice").value(it.toLong()) }
                    state.lastMoverIndex?.let { w.name("lastMoverIndex").value(it.toLong()) }
                    state.lastMovedToken?.let { w.name("lastMovedToken").value(it.toLong()) }
                    state.lastCapturedPlayer?.let { w.name("lastCapturedPlayer").value(it.toLong()) }
                    state.lastCapturedToken?.let { w.name("lastCapturedToken").value(it.toLong()) }
                    state.winnerPubkey?.let { w.name("winnerPubkey").value(it) }
                    w.endObject()
                }
                val json = sw.toString()
                if (json.length <= GameSessionStore.MAX_STATE_JSON_CHARS) json else null
            } catch (_: Exception) {
                null
            }
        }

        fun decodeState(raw: String?): LudoState? {
            if (raw.isNullOrEmpty() || raw.length > MAX_STATE_CHARS) return null
            return try {
                val reader = JsonReader(StringReader(raw)).apply { strictness = Strictness.STRICT }
                if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
                reader.beginObject()
                val seen = HashSet<String>()
                var rollSeq: Long? = null
                var sixes: Int? = null
                var seats: List<String>? = null
                var tokens: List<List<Int>>? = null
                var lastDice: Int? = null
                var lastMover: Int? = null
                var lastToken: Int? = null
                var capPlayer: Int? = null
                var capToken: Int? = null
                var winner: String? = null

                while (reader.hasNext()) {
                    val key = reader.nextName()
                    if (key !in STATE_KEYS || !seen.add(key)) return null
                    when (key) {
                        "rollSeq" -> rollSeq = readLong(reader, LudoProtocol.MAX_ROLL_SEQ) ?: return null
                        "consecutiveSixes" -> sixes = readInt(reader, LudoProtocol.MAX_CONSECUTIVE_SIXES - 1) ?: return null
                        "seats" -> {
                            if (reader.peek() != JsonToken.BEGIN_ARRAY) return null
                            reader.beginArray()
                            val out = ArrayList<String>(LudoProtocol.MAX_PLAYERS)
                            while (reader.hasNext()) {
                                if (out.size >= LudoProtocol.MAX_PLAYERS) return null
                                if (reader.peek() != JsonToken.STRING) return null
                                val pk = reader.nextString()
                                if (!LudoProtocol.HEX64.matches(pk) || pk in out) return null
                                out.add(pk)
                            }
                            reader.endArray()
                            seats = out
                        }
                        "tokens" -> {
                            if (reader.peek() != JsonToken.BEGIN_ARRAY) return null
                            reader.beginArray()
                            val rows = ArrayList<List<Int>>(LudoProtocol.MAX_PLAYERS)
                            while (reader.hasNext()) {
                                if (rows.size >= LudoProtocol.MAX_PLAYERS) return null
                                if (reader.peek() != JsonToken.BEGIN_ARRAY) return null
                                reader.beginArray()
                                val row = ArrayList<Int>(LudoProtocol.TOKENS_PER_PLAYER)
                                while (reader.hasNext()) {
                                    if (row.size >= LudoProtocol.TOKENS_PER_PLAYER) return null
                                    row.add(readProgress(reader) ?: return null)
                                }
                                reader.endArray()
                                if (row.size != LudoProtocol.TOKENS_PER_PLAYER) return null
                                rows.add(row)
                            }
                            reader.endArray()
                            tokens = rows
                        }
                        "lastDice" -> {
                            lastDice = readInt(reader, LudoProtocol.DICE_FACES) ?: return null
                            if (lastDice < 1) return null
                        }
                        "lastMoverIndex" -> lastMover = readInt(reader, LudoProtocol.MAX_PLAYERS - 1) ?: return null
                        "lastMovedToken" -> lastToken = readInt(reader, LudoProtocol.TOKENS_PER_PLAYER - 1) ?: return null
                        "lastCapturedPlayer" -> capPlayer = readInt(reader, LudoProtocol.MAX_PLAYERS - 1) ?: return null
                        "lastCapturedToken" -> capToken = readInt(reader, LudoProtocol.TOKENS_PER_PLAYER - 1) ?: return null
                        "winnerPubkey" -> {
                            if (reader.peek() != JsonToken.STRING) return null
                            val pk = reader.nextString()
                            if (!LudoProtocol.HEX64.matches(pk)) return null
                            winner = pk
                        }
                    }
                }
                reader.endObject()
                if (reader.peek() != JsonToken.END_DOCUMENT) return null

                val state = LudoState(
                    rollSeq = rollSeq ?: return null,
                    consecutiveSixes = sixes ?: return null,
                    seats = seats ?: return null,
                    tokens = tokens ?: return null,
                    lastDice = lastDice,
                    lastMoverIndex = lastMover,
                    lastMovedToken = lastToken,
                    lastCapturedPlayer = capPlayer,
                    lastCapturedToken = capToken,
                    winnerPubkey = winner
                )
                if (isStructurallyValid(state)) state else null
            } catch (_: Exception) {
                null
            }
        }

        private const val MAX_STATE_CHARS = 4_096

        private fun isStructurallyValid(state: LudoState): Boolean {
            val n = state.seats.size
            if (n !in LudoProtocol.MIN_PLAYERS..LudoProtocol.MAX_PLAYERS) return false
            if (state.seats.toSet().size != n || state.seats.any { !LudoProtocol.HEX64.matches(it) }) return false
            if (state.tokens.size != n) return false
            if (state.tokens.any { row ->
                    row.size != LudoProtocol.TOKENS_PER_PLAYER || !row.all(LudoProtocol::isValidProgress)
                }
            ) return false
            if (state.rollSeq !in 0L..LudoProtocol.MAX_ROLL_SEQ) return false
            if (state.consecutiveSixes !in 0 until LudoProtocol.MAX_CONSECUTIVE_SIXES) return false
            state.lastDice?.let { if (it !in 1..LudoProtocol.DICE_FACES) return false }
            state.lastMoverIndex?.let { if (it !in 0 until n) return false }
            state.lastMovedToken?.let { if (it !in 0 until LudoProtocol.TOKENS_PER_PLAYER) return false }
            if ((state.lastMoverIndex == null) != (state.lastDice == null)) return false
            if (state.lastMovedToken != null && state.lastMoverIndex == null) return false
            if ((state.lastCapturedPlayer == null) != (state.lastCapturedToken == null)) return false
            state.lastCapturedPlayer?.let { cap ->
                if (cap !in 0 until n || cap == state.lastMoverIndex || state.lastMovedToken == null) return false
            }
            state.lastCapturedToken?.let { if (it !in 0 until LudoProtocol.TOKENS_PER_PLAYER) return false }
            if (state.rollSeq == 0L && state.lastDice != null) return false
            state.winnerPubkey?.let { w ->
                val idx = state.seats.indexOf(w)
                if (idx < 0) return false
                if (state.tokens[idx].any { it != LudoProtocol.PROGRESS_HOME }) return false
            }
            if (state.winnerPubkey == null &&
                state.tokens.any { row -> row.all { it == LudoProtocol.PROGRESS_HOME } }
            ) return false
            return true
        }

        private fun readLong(reader: JsonReader, max: Long): Long? {
            if (reader.peek() != JsonToken.NUMBER) return null
            return LudoProtocol.parseStrictNonNegativeLong(reader.nextString(), max)
        }

        private fun readInt(reader: JsonReader, max: Int): Int? {
            if (reader.peek() != JsonToken.NUMBER) return null
            return LudoProtocol.parseStrictNonNegativeInt(reader.nextString(), max)
        }

        private fun readProgress(reader: JsonReader): Int? {
            if (reader.peek() != JsonToken.NUMBER) return null
            val raw = reader.nextString()
            if (raw == "-1") return LudoProtocol.PROGRESS_YARD
            return LudoProtocol.parseStrictNonNegativeInt(raw, LudoProtocol.PROGRESS_HOME)
        }
    }
}
