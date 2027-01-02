package app.kyrn.play.wild8s

import java.security.SecureRandom
import kotlin.random.Random

data class Wild8sBotPlayer(
    val id: String,
    val name: String,
    val isHuman: Boolean,
    val hand: List<Int>
)

data class Wild8sBotState(
    val round: Int,
    val players: List<Wild8sBotPlayer>,
    val drawPile: List<Int>,
    val discardPile: List<Int>,
    val activeColor: Wild8sColor,
    val direction: Int,
    val turnIndex: Int,
    val calledLastCard: Set<String>,
    val winnerId: String?,
    val lastActionText: String,
    val reshuffleCount: Int
) {
    val topCardId: Int
        get() = discardPile.last()

    val topCard: Wild8sCard
        get() = Wild8sCard.fromId(topCardId)!!

    val currentPlayer: Wild8sBotPlayer
        get() = players[turnIndex]

    val isRoundOver: Boolean
        get() = winnerId != null

    val isHumanTurn: Boolean
        get() = !isRoundOver && currentPlayer.isHuman

    val humanPlayer: Wild8sBotPlayer
        get() = players.first { it.isHuman }

    fun canHumanCatch(botId: String): Boolean {
        if (isRoundOver) return false
        val target = players.firstOrNull { it.id == botId && !it.isHuman } ?: return false
        return target.hand.size == 1 && target.id !in calledLastCard
    }
}

object Wild8sBot {
    const val HUMAN_ID = "human"
    const val MIN_BOTS = 1
    const val MAX_BOTS = 3
    const val DEFAULT_BOTS = 3

    private val BOT_NAMES = listOf("Bot Aria", "Bot Kai", "Bot Nova")

    fun newGame(
        botCount: Int = DEFAULT_BOTS,
        round: Int = 1,
        random: Random = Random(SecureRandom().nextLong())
    ): Wild8sBotState {
        val count = botCount.coerceIn(MIN_BOTS, MAX_BOTS)
        val deck = MutableList(Wild8sProtocol.DECK_SIZE) { it }
        for (i in deck.lastIndex downTo 1) {
            val j = random.nextInt(i + 1)
            val tmp = deck[i]
            deck[i] = deck[j]
            deck[j] = tmp
        }

        var cursor = 0
        val players = ArrayList<Wild8sBotPlayer>(count + 1)
        val humanHand = deck.subList(cursor, cursor + Wild8sProtocol.INITIAL_HAND_SIZE).toList()
        cursor += Wild8sProtocol.INITIAL_HAND_SIZE
        players.add(Wild8sBotPlayer(id = HUMAN_ID, name = "You", isHuman = true, hand = humanHand))
        for (i in 0 until count) {
            val botHand = deck.subList(cursor, cursor + Wild8sProtocol.INITIAL_HAND_SIZE).toList()
            cursor += Wild8sProtocol.INITIAL_HAND_SIZE
            players.add(
                Wild8sBotPlayer(
                    id = "bot_${i + 1}",
                    name = BOT_NAMES[i],
                    isHuman = false,
                    hand = botHand
                )
            )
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
        val topId = deck[cursor++]
        val topCard = Wild8sCard.fromId(topId)!!
        val openingColor = topCard.color ?: Wild8sColor.entries[random.nextInt(Wild8sColor.entries.size)]
        val drawPile = deck.subList(cursor, deck.size).toList()

        return Wild8sBotState(
            round = round,
            players = players,
            drawPile = drawPile,
            discardPile = listOf(topId),
            activeColor = openingColor,
            direction = 1,
            turnIndex = 0,
            calledLastCard = emptySet(),
            winnerId = null,
            lastActionText = "Round $round · ${topCard.shortLabel()}",
            reshuffleCount = 0
        )
    }

    fun playableCards(state: Wild8sBotState, player: Wild8sBotPlayer): List<Int> {
        val top = state.topCard
        return player.hand.filter { id ->
            Wild8sCard.fromId(id)?.canPlayOn(top, state.activeColor) == true
        }
    }

    fun humanPlayCard(
        state: Wild8sBotState,
        cardId: Int,
        chosenColor: Wild8sColor? = null,
        callLastCard: Boolean = false,
        random: Random = Random.Default
    ): Wild8sBotState {
        if (!state.isHumanTurn) return state
        return applyPlay(state, HUMAN_ID, cardId, chosenColor, callLastCard, random) ?: state
    }

    fun humanDraw(state: Wild8sBotState, random: Random = Random.Default): Wild8sBotState {
        if (!state.isHumanTurn) return state
        val (drawn, drawPile, discardPile, reshuffles) = drawCards(state, 1, random)
        val players = state.players.map { p ->
            if (p.id == HUMAN_ID) p.copy(hand = p.hand + drawn) else p
        }
        val nextLast = state.calledLastCard - HUMAN_ID
        val nextIdx = nextIndex(state.players.size, state.turnIndex, state.direction, 1)
        return state.copy(
            players = players,
            drawPile = drawPile,
            discardPile = discardPile,
            turnIndex = nextIdx,
            calledLastCard = nextLast,
            lastActionText = if (drawn.isNotEmpty()) "You drew 1 card" else "Deck empty — passed",
            reshuffleCount = reshuffles
        )
    }

    fun humanCatch(
        state: Wild8sBotState,
        botId: String,
        random: Random = Random.Default
    ): Wild8sBotState {
        if (!state.canHumanCatch(botId)) return state
        val target = state.players.first { it.id == botId }
        val (drawn, drawPile, discardPile, reshuffles) = drawCards(state, 2, random)
        val players = state.players.map { p ->
            if (p.id == botId) p.copy(hand = p.hand + drawn) else p
        }
        return state.copy(
            players = players,
            drawPile = drawPile,
            discardPile = discardPile,
            calledLastCard = state.calledLastCard - botId,
            lastActionText = "Caught ${target.name}! +${drawn.size} penalty",
            reshuffleCount = reshuffles
        )
    }

    fun stepBotTurn(
        state: Wild8sBotState,
        random: Random = Random(SecureRandom().nextLong())
    ): Wild8sBotState {
        if (state.isRoundOver || state.isHumanTurn) return state
        val bot = state.currentPlayer
        val legal = playableCards(state, bot)
        if (legal.isEmpty()) {
            val (drawn, drawPile, discardPile, reshuffles) = drawCards(state, 1, random)
            val players = state.players.map { p ->
                if (p.id == bot.id) p.copy(hand = p.hand + drawn) else p
            }
            val nextIdx = nextIndex(state.players.size, state.turnIndex, state.direction, 1)
            return state.copy(
                players = players,
                drawPile = drawPile,
                discardPile = discardPile,
                turnIndex = nextIdx,
                calledLastCard = state.calledLastCard - bot.id,
                lastActionText = if (drawn.isNotEmpty()) "${bot.name} drew 1 card" else "${bot.name} passed",
                reshuffleCount = reshuffles
            )
        }

        val nextSeat = nextIndex(state.players.size, state.turnIndex, state.direction, 1)
        val nextDanger = state.players[nextSeat].hand.size <= 2
        val chosenId = chooseBestCard(bot, legal, state.activeColor, nextDanger)
        val card = Wild8sCard.fromId(chosenId)!!
        val chosenColor = if (card.kind.isWild) pickBestColor(bot.hand, chosenId, random) else null
        val callLast = bot.hand.size == 2 && random.nextInt(100) >= 15

        return applyPlay(state, bot.id, chosenId, chosenColor, callLast, random) ?: state
    }

    private fun chooseBestCard(
        bot: Wild8sBotPlayer,
        legalIds: List<Int>,
        activeColor: Wild8sColor,
        nextPlayerClose: Boolean
    ): Int {
        val colorCounts = IntArray(Wild8sColor.entries.size)
        for (id in bot.hand) {
            Wild8sCard.fromId(id)?.color?.let { colorCounts[it.ordinal]++ }
        }
        return legalIds.maxBy { id ->
            val card = Wild8sCard.fromId(id)!!
            var score = 0
            if (!card.kind.isWild) {
                score += 40
                score += (colorCounts[card.color!!.ordinal] * 5)
                if (card.color == activeColor) score += 8
            } else if (card.kind == Wild8sCardKind.WILD) {
                score += 10
            } else {
                score += 5
            }
            if (nextPlayerClose) {
                score += when (card.kind) {
                    Wild8sCardKind.WILD_DRAW_FOUR -> 60
                    Wild8sCardKind.DRAW_TWO -> 55
                    Wild8sCardKind.SKIP -> 45
                    Wild8sCardKind.REVERSE -> 35
                    else -> 0
                }
            } else {
                score += when (card.kind) {
                    Wild8sCardKind.DRAW_TWO -> 14
                    Wild8sCardKind.SKIP -> 12
                    Wild8sCardKind.REVERSE -> 10
                    else -> card.kind.ordinal
                }
            }
            score
        }
    }

    private fun pickBestColor(hand: List<Int>, excludingCardId: Int, random: Random): Wild8sColor {
        val counts = IntArray(Wild8sColor.entries.size)
        for (id in hand) {
            if (id == excludingCardId) continue
            Wild8sCard.fromId(id)?.color?.let { counts[it.ordinal]++ }
        }
        val best = counts.maxOrNull() ?: 0
        val tied = Wild8sColor.entries.filter { counts[it.ordinal] == best }
        return tied[random.nextInt(tied.size)]
    }

    private fun applyPlay(
        state: Wild8sBotState,
        playerId: String,
        cardId: Int,
        chosenColor: Wild8sColor?,
        callLastCard: Boolean,
        random: Random
    ): Wild8sBotState? {
        val player = state.players.firstOrNull { it.id == playerId } ?: return null
        if (cardId !in player.hand) return null
        val card = Wild8sCard.fromId(cardId) ?: return null
        if (!card.canPlayOn(state.topCard, state.activeColor)) return null
        val nextColor = if (card.kind.isWild) {
            chosenColor ?: return null
        } else {
            card.color!!
        }

        val remainingHand = player.hand.filter { it != cardId }
        val nextLast = state.calledLastCard.toMutableSet()
        if (remainingHand.size == 1 && callLastCard) {
            nextLast.add(playerId)
        } else {
            nextLast.remove(playerId)
        }

        var workingPlayers = state.players.map { p ->
            if (p.id == playerId) p.copy(hand = remainingHand) else p
        }
        val workingDiscard = state.discardPile + cardId
        if (remainingHand.isEmpty()) {
            return state.copy(
                players = workingPlayers,
                discardPile = workingDiscard,
                activeColor = nextColor,
                calledLastCard = nextLast,
                winnerId = playerId,
                lastActionText = "${player.name} played ${card.shortLabel()} and won!"
            )
        }

        var workingDraw = state.drawPile
        var workingDiscardFinal = workingDiscard
        var workingReshuffles = state.reshuffleCount
        var nextDir = state.direction
        val nextTurn: Int
        var msg = "${player.name} played ${card.shortLabel()}"

        val baseStateForDraw = state.copy(
            players = workingPlayers,
            discardPile = workingDiscard
        )

        when (card.kind) {
            Wild8sCardKind.SKIP -> {
                nextTurn = nextIndex(workingPlayers.size, state.turnIndex, nextDir, 2)
                msg = "$msg · skipped next"
            }
            Wild8sCardKind.REVERSE -> {
                nextDir = -nextDir
                nextTurn = if (workingPlayers.size == 2) {
                    state.turnIndex
                } else {
                    nextIndex(workingPlayers.size, state.turnIndex, nextDir, 1)
                }
                msg = if (workingPlayers.size == 2) "$msg · plays again" else "$msg · reversed"
            }
            Wild8sCardKind.DRAW_TWO -> {
                val victimIdx = nextIndex(workingPlayers.size, state.turnIndex, nextDir, 1)
                val victim = workingPlayers[victimIdx]
                val (drawn, dp, disp, rs) = drawCards(baseStateForDraw, 2, random)
                workingDraw = dp
                workingDiscardFinal = disp
                workingReshuffles = rs
                workingPlayers = workingPlayers.map { p ->
                    if (p.id == victim.id) p.copy(hand = p.hand + drawn) else p
                }
                nextLast.remove(victim.id)
                nextTurn = nextIndex(workingPlayers.size, state.turnIndex, nextDir, 2)
                msg = "$msg · ${victim.name} drew ${drawn.size}"
            }
            Wild8sCardKind.WILD_DRAW_FOUR -> {
                val victimIdx = nextIndex(workingPlayers.size, state.turnIndex, nextDir, 1)
                val victim = workingPlayers[victimIdx]
                val (drawn, dp, disp, rs) = drawCards(baseStateForDraw, 4, random)
                workingDraw = dp
                workingDiscardFinal = disp
                workingReshuffles = rs
                workingPlayers = workingPlayers.map { p ->
                    if (p.id == victim.id) p.copy(hand = p.hand + drawn) else p
                }
                nextLast.remove(victim.id)
                nextTurn = nextIndex(workingPlayers.size, state.turnIndex, nextDir, 2)
                msg = "${player.name} played Wild +4 (${nextColor.displayName}) · ${victim.name} drew ${drawn.size}"
            }
            Wild8sCardKind.WILD -> {
                nextTurn = nextIndex(workingPlayers.size, state.turnIndex, nextDir, 1)
                msg = "${player.name} played Wild (${nextColor.displayName})"
            }
            else -> {
                nextTurn = nextIndex(workingPlayers.size, state.turnIndex, nextDir, 1)
            }
        }
        if (remainingHand.size == 1 && callLastCard) {
            msg = "$msg · Last Card!"
        }

        return state.copy(
            players = workingPlayers,
            drawPile = workingDraw,
            discardPile = workingDiscardFinal,
            activeColor = nextColor,
            direction = nextDir,
            turnIndex = nextTurn,
            calledLastCard = nextLast,
            lastActionText = msg,
            reshuffleCount = workingReshuffles
        )
    }

    private data class DrawResult(
        val drawn: List<Int>,
        val drawPile: List<Int>,
        val discardPile: List<Int>,
        val reshuffles: Int
    )

    private fun drawCards(state: Wild8sBotState, count: Int, random: Random): DrawResult {
        var draw = state.drawPile.toMutableList()
        var discard = state.discardPile
        var reshuffles = state.reshuffleCount
        if (draw.size < count && discard.size > 1) {
            val top = discard.last()
            val recycled = discard.dropLast(1).toMutableList()
            for (i in recycled.lastIndex downTo 1) {
                val j = random.nextInt(i + 1)
                val tmp = recycled[i]
                recycled[i] = recycled[j]
                recycled[j] = tmp
            }
            draw.addAll(recycled)
            discard = listOf(top)
            reshuffles += 1
        }
        val take = minOf(count, draw.size)
        val drawn = draw.take(take)
        draw = draw.drop(take).toMutableList()
        return DrawResult(drawn, draw, discard, reshuffles)
    }

    private fun nextIndex(size: Int, current: Int, direction: Int, steps: Int): Int {
        val delta = (if (direction >= 0) 1 else -1) * steps
        return ((current + delta) % size + size) % size
    }
}
