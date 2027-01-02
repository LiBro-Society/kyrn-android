package app.kyrn.play.ludo

import kotlin.random.Random

data class LudoBotMatch(
    val state: LudoState,
    val turnSeat: Int,
    val pendingDice: Int? = null,
    val rollNonce: Long = 0L,
    val lastCaptureCount: Int = 0,
    val lastPassed: Boolean = false,
    val lastForfeit: Boolean = false
) {
    val playerCount: Int get() = state.seats.size
    val isOver: Boolean get() = state.winnerPubkey != null
    val winnerSeat: Int? get() = state.winnerPubkey?.let { state.seats.indexOf(it) }?.takeIf { it >= 0 }
    val isHumanTurn: Boolean get() = !isOver && turnSeat == LudoBot.HUMAN_SEAT
    val legalMoves: List<Int>
        get() = pendingDice?.let { LudoRules.legalTokenMoves(state, turnSeat, it) }.orEmpty()
}

object LudoBot {
    const val HUMAN_SEAT = 0
    const val MIN_PLAYERS = LudoProtocol.MIN_PLAYERS
    const val MAX_PLAYERS = LudoProtocol.MAX_PLAYERS
    const val DEFAULT_PLAYERS = 2

    fun seatId(seat: Int): String = "%064x".format(seat + 1)

    fun newMatch(playerCount: Int = DEFAULT_PLAYERS): LudoBotMatch {
        val n = playerCount.coerceIn(MIN_PLAYERS, MAX_PLAYERS)
        return LudoBotMatch(
            state = LudoState.initial(List(n) { seatId(it) }),
            turnSeat = HUMAN_SEAT
        )
    }

    fun roll(match: LudoBotMatch, random: Random = Random.Default): LudoBotMatch {
        if (match.isOver || match.pendingDice != null) return match
        val dice = random.nextInt(1, LudoProtocol.DICE_FACES + 1)
        return match.copy(
            pendingDice = dice,
            rollNonce = match.rollNonce + 1L,
            lastCaptureCount = 0,
            lastPassed = false,
            lastForfeit = false
        )
    }

    fun humanMove(match: LudoBotMatch, tokenIndex: Int): LudoBotMatch? {
        if (!match.isHumanTurn) return null
        return applyTokenMove(match, tokenIndex)
    }

    fun pass(match: LudoBotMatch): LudoBotMatch? {
        if (match.isOver) return null
        val dice = match.pendingDice ?: return null
        val outcome = LudoRules.applyPass(match.state, match.turnSeat, dice) ?: return null
        return match.copy(
            state = outcome.nextState,
            turnSeat = (match.turnSeat + 1) % match.playerCount,
            pendingDice = null,
            lastCaptureCount = 0,
            lastPassed = true,
            lastForfeit = LudoRules.isForfeitRoll(match.state, dice)
        )
    }

    fun stepBot(match: LudoBotMatch, random: Random = Random.Default): LudoBotMatch {
        if (match.isOver || match.isHumanTurn) return match
        val dice = match.pendingDice ?: return roll(match, random)
        val choice = chooseMove(match.state, match.turnSeat, dice)
        return if (choice == null) {
            pass(match) ?: match
        } else {
            applyTokenMove(match, choice) ?: (pass(match) ?: match)
        }
    }

    fun chooseMove(state: LudoState, seat: Int, dice: Int): Int? {
        val legal = LudoRules.legalTokenMoves(state, seat, dice)
        if (legal.isEmpty()) return null
        return legal.maxWithOrNull(compareBy<Int>({ scoreMove(state, seat, dice, it) }, { -it }))
    }

    fun scoreMove(state: LudoState, seat: Int, dice: Int, token: Int): Int {
        val outcome = LudoRules.applyMove(state, seat, dice, token) ?: return Int.MIN_VALUE
        val color = state.colorOf(seat) ?: return Int.MIN_VALUE
        val from = state.tokens[seat][token]
        val to = outcome.nextState.tokens[seat][token]
        var score = 0

        if (to == LudoProtocol.PROGRESS_HOME) score += 1_000
        if (outcome.captured.isNotEmpty()) {
            score += 800 * outcome.captured.size
            score += outcome.captured.sumOf { (s, t) -> state.tokens[s][t].coerceAtLeast(0) } * 4
        }
        if (from == LudoProtocol.PROGRESS_YARD) score += 600

        val fromAbs = LudoProtocol.absoluteSquare(color, from)
        val toAbs = LudoProtocol.absoluteSquare(color, to)
        val entersStretch = from in LudoProtocol.PROGRESS_TRACK_START..LudoProtocol.PROGRESS_TRACK_END &&
            to > LudoProtocol.PROGRESS_TRACK_END && to < LudoProtocol.PROGRESS_HOME
        if (entersStretch) {
            score += 350
        } else if (toAbs != null && LudoProtocol.isSafeSquare(toAbs)) {
            score += 300
        }

        val threatenedNow = fromAbs != null && !LudoProtocol.isSafeSquare(fromAbs) &&
            isThreatened(state, seat, fromAbs)
        val threatenedAfter = toAbs != null && !LudoProtocol.isSafeSquare(toAbs) &&
            isThreatened(outcome.nextState, seat, toAbs)
        if (threatenedNow && !threatenedAfter) score += 250
        if (threatenedAfter) score -= 400
        if (fromAbs != null && LudoProtocol.isSafeSquare(fromAbs) &&
            toAbs != null && !LudoProtocol.isSafeSquare(toAbs)
        ) {
            score -= 50
        }
        score += from.coerceAtLeast(0) * 2 + dice
        return score
    }

    fun isThreatened(state: LudoState, seat: Int, absSquare: Int): Boolean {
        for (other in state.tokens.indices) {
            if (other == seat) continue
            val otherColor = state.colorOf(other) ?: continue
            for (q in state.tokens[other]) {
                val oAbs = LudoProtocol.absoluteSquare(otherColor, q) ?: continue
                val d = (absSquare - oAbs + LudoProtocol.TRACK_LENGTH) % LudoProtocol.TRACK_LENGTH
                if (d in 1..LudoProtocol.DICE_FACES && q + d <= LudoProtocol.PROGRESS_TRACK_END) return true
            }
        }
        return false
    }

    private fun applyTokenMove(match: LudoBotMatch, tokenIndex: Int): LudoBotMatch? {
        if (match.isOver) return null
        val dice = match.pendingDice ?: return null
        val outcome = LudoRules.applyMove(match.state, match.turnSeat, dice, tokenIndex) ?: return null
        val nextSeat = if (outcome.won || outcome.bonusTurn) {
            match.turnSeat
        } else {
            (match.turnSeat + 1) % match.playerCount
        }
        return match.copy(
            state = outcome.nextState,
            turnSeat = nextSeat,
            pendingDice = null,
            lastCaptureCount = outcome.captured.size,
            lastPassed = false,
            lastForfeit = false
        )
    }
}
