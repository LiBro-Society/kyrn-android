package app.kyrn.ui.screens.play

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.zIndex
import app.kyrn.R
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameTransport
import app.kyrn.play.core.PlayStatsSnapshot
import app.kyrn.play.wild8s.Wild8sBot
import app.kyrn.play.wild8s.Wild8sCard
import app.kyrn.play.wild8s.Wild8sColor
import app.kyrn.play.wild8s.Wild8sEngine
import app.kyrn.play.wild8s.Wild8sPhase
import app.kyrn.play.wild8s.Wild8sPrivateHand
import app.kyrn.play.wild8s.Wild8sProtocol
import app.kyrn.play.wild8s.Wild8sState
import app.kyrn.shell.AppTheme
import app.kyrn.ui.kit.AppTextButton
import app.kyrn.ui.kit.Avatar
import app.kyrn.ui.kit.BackButton
import app.kyrn.ui.kit.PrimaryButton
import app.kyrn.ui.kit.SecondaryButton
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val CARD_RED = Color(0xFFDC2626)
private val CARD_RED_LIGHT = Color(0xFFF87171)
private val CARD_RED_DEEP = Color(0xFF991B1B)

private val CARD_BLUE = Color(0xFF2563EB)
private val CARD_BLUE_LIGHT = Color(0xFF60A5FA)
private val CARD_BLUE_DEEP = Color(0xFF1E3A8A)

private val CARD_GREEN = Color(0xFF16A34A)
private val CARD_GREEN_LIGHT = Color(0xFF4ADE80)
private val CARD_GREEN_DEEP = Color(0xFF14532D)

private val CARD_YELLOW = Color(0xFFE5A008)
private val CARD_YELLOW_LIGHT = Color(0xFFFCD34D)
private val CARD_YELLOW_DEEP = Color(0xFFB45309)

private val CARD_WILD_DARK = Color(0xFF18181B)
private val CARD_WILD_TOP = Color(0xFF32323A)
private val CARD_WILD_DEEP = Color(0xFF09090B)

private val CARD_EDGE_CREAM = Color(0xFFE7E5E4)
private val CARD_RIM_TOP = Color(0xFFFFFFFF)
private val CARD_RIM_BOTTOM = Color(0xFFDCDCE2)

private fun colorForCard(color: Wild8sColor?): Color = when (color) {
    Wild8sColor.RED -> CARD_RED
    Wild8sColor.BLUE -> CARD_BLUE
    Wild8sColor.GREEN -> CARD_GREEN
    Wild8sColor.YELLOW -> CARD_YELLOW
    null -> CARD_WILD_DARK
}

private fun suitLight(color: Wild8sColor?): Color = when (color) {
    Wild8sColor.RED -> CARD_RED_LIGHT
    Wild8sColor.BLUE -> CARD_BLUE_LIGHT
    Wild8sColor.GREEN -> CARD_GREEN_LIGHT
    Wild8sColor.YELLOW -> CARD_YELLOW_LIGHT
    null -> CARD_WILD_TOP
}

private fun suitDeep(color: Wild8sColor?): Color = when (color) {
    Wild8sColor.RED -> CARD_RED_DEEP
    Wild8sColor.BLUE -> CARD_BLUE_DEEP
    Wild8sColor.GREEN -> CARD_GREEN_DEEP
    Wild8sColor.YELLOW -> CARD_YELLOW_DEEP
    null -> CARD_WILD_DEEP
}

private fun suitGlyphOnWhite(color: Wild8sColor?): Color = when (color) {
    Wild8sColor.RED -> Color(0xFFB91C1C)
    Wild8sColor.BLUE -> Color(0xFF1D4ED8)
    Wild8sColor.GREEN -> Color(0xFF15803D)
    Wild8sColor.YELLOW -> Color(0xFFB45309)
    null -> CARD_WILD_DARK
}

private fun performWinHaptic(view: View) {
    val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        HapticFeedbackConstants.CONFIRM
    } else {
        HapticFeedbackConstants.LONG_PRESS
    }
    view.performHapticFeedback(code)
}

@Composable
private fun localizedColorName(color: Wild8sColor): String = when (color) {
    Wild8sColor.RED -> stringResource(R.string.wild8s_color_red)
    Wild8sColor.BLUE -> stringResource(R.string.wild8s_color_blue)
    Wild8sColor.GREEN -> stringResource(R.string.wild8s_color_green)
    Wild8sColor.YELLOW -> stringResource(R.string.wild8s_color_yellow)
}

private data class Wild8sSeatUi(
    val id: String,
    val name: String,
    val cardCount: Int,
    val isTurn: Boolean,
    val calledLast: Boolean,
    val canCatch: Boolean
)

@Composable
fun Wild8sScreen(
    isBotMode: Boolean,
    session: GameSession?,
    ownerPubkey: String,
    privateHand: Wild8sPrivateHand?,
    playerName: (String) -> String,
    busy: Boolean,
    onJoin: () -> Unit,
    onStartAndDeal: () -> Unit,
    onPlayCard: (cardId: Int, chosenColor: Wild8sColor?, callLastCard: Boolean) -> Unit,
    onDraw: () -> Unit,
    onCatch: (targetPubkey: String) -> Unit,
    onNextRound: () -> Unit,
    onLeave: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    stats: PlayStatsSnapshot = PlayStatsSnapshot.EMPTY,
    onBotRoundFinished: (matchKey: String, didWin: Boolean) -> Unit = { _, _ -> }
) {
    val c = AppTheme.colors
    if (isBotMode) {
        Wild8sBotTable(
            stats = stats,
            onBotRoundFinished = onBotRoundFinished,
            onBack = onBack,
            modifier = modifier
        )
        return
    }
    if (session == null) {
        Box(
            modifier = modifier.fillMaxSize().background(c.bg).statusBarsPadding(),
            contentAlignment = Alignment.Center
        ) {
            AppTextButton(text = stringResource(R.string.wild8s_back_to_play), onClick = onBack)
        }
        return
    }

    val normOwner = ownerPubkey.trim().lowercase()
    val isHost = session.hostPubkey == normOwner
    val isJoined = normOwner in session.players
    val state = remember(session.stateJson) {
        session.stateJson?.let(Wild8sEngine::decodeState) ?: Wild8sState()
    }
    var pendingWildCardId by remember(session.sessionId, state.round) { mutableStateOf<Int?>(null) }
    var lastCardArmed by remember(session.sessionId, state.round, privateHand?.cards?.size) {
        mutableStateOf(false)
    }
    var confirmLeave by remember(session.sessionId) { mutableStateOf(false) }

    val transportLabel = when (session.transport) {
        GameTransport.NEARBY_BLE -> stringResource(R.string.play_transport_nearby)
        GameTransport.CIRCLE -> stringResource(R.string.play_transport_circle)
        GameTransport.DIRECT_MESSAGE -> stringResource(R.string.play_transport_dm)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(c.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(54.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BackButton(
                contentDescription = stringResource(R.string.play_back_cd),
                onClick = onBack
            )
            Column(Modifier.weight(1f).padding(start = 4.dp, end = 4.dp)) {
                Text(
                    text = stringResource(R.string.wild8s_title),
                    style = AppTheme.type.title3,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "$transportLabel · ${stringResource(R.string.wild8s_round_label, state.round)}",
                    style = AppTheme.type.micro,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            PlayLiveH2HPill(
                game = GameKind.WILD_8S,
                isBotMode = false,
                session = session,
                ownerPubkey = normOwner,
                stats = stats,
                modifier = Modifier.padding(end = if (!session.status.isTerminal && isJoined) 2.dp else 8.dp)
            )
            if (!session.status.isTerminal && isJoined) {
                AppTextButton(
                    text = stringResource(
                        if (confirmLeave) R.string.wild8s_leave_confirm else R.string.wild8s_leave_button
                    ),
                    onClick = {
                        if (confirmLeave) {
                            confirmLeave = false
                            onLeave()
                        } else {
                            confirmLeave = true
                        }
                    },
                    enabled = !busy
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))

        when {
            session.status.isTerminal -> {
                val others = session.players.filter { it != normOwner }
                val terminalRecordLine = if (session.status == GameSessionStatus.COMPLETED) {
                    if (others.size == 1) {
                        val opp = others[0]
                        val r = stats.vsPeer(GameKind.WILD_8S, opp)
                        if (r.total > 0) stringResource(R.string.play_h2h_banner, playerName(opp), r.wins, r.losses) else null
                    } else {
                        val r = stats.vsGroup(GameKind.WILD_8S)
                        if (r.total > 0) stringResource(R.string.play_group_record_banner, r.wins, r.losses) else null
                    }
                } else {
                    null
                }
                TerminalSummary(
                    title = stringResource(
                        if (session.status == GameSessionStatus.COMPLETED) R.string.wild8s_game_finished
                        else R.string.wild8s_game_closed
                    ),
                    recordLine = terminalRecordLine,
                    onBack = onBack
                )
            }
            session.status == GameSessionStatus.LOBBY || state.phase == Wild8sPhase.WAITING_DEAL -> {
                LobbyPanel(
                    transport = session.transport,
                    players = session.players,
                    hostPubkey = session.hostPubkey,
                    ownerPubkey = normOwner,
                    isHost = isHost,
                    isJoined = isJoined,
                    canDeal = session.players.size >= Wild8sProtocol.MIN_PLAYERS,
                    busy = busy,
                    playerName = playerName,
                    onJoin = onJoin,
                    onDeal = onStartAndDeal
                )
            }
            else -> {
                val topCard = state.topCardId?.let(Wild8sCard::fromId)
                val activeColor = state.activeColor ?: Wild8sColor.RED
                val myHandCards = privateHand?.cards.orEmpty()
                val isMyTurn = state.phase == Wild8sPhase.PLAYING &&
                    state.turnPlayer == normOwner &&
                    state.awaitingDrawFor == null
                val seats = session.players
                    .filter { it != normOwner }
                    .map { pk ->
                        val count = state.handCounts[pk] ?: 0
                        val called = pk in state.calledLastCard
                        Wild8sSeatUi(
                            id = pk,
                            name = playerName(pk),
                            cardCount = count,
                            isTurn = state.turnPlayer == pk && state.phase == Wild8sPhase.PLAYING,
                            calledLast = called,
                            canCatch = state.phase == Wild8sPhase.PLAYING &&
                                state.awaitingDrawFor == null &&
                                count == 1 && !called
                        )
                    }
                val didLocalWin = state.phase == Wild8sPhase.ROUND_OVER && state.winnerPubkey == normOwner
                val winnerText = state.winnerPubkey?.let { w ->
                    val base = if (w == normOwner) stringResource(R.string.wild8s_you_win)
                    else stringResource(R.string.wild8s_player_wins, playerName(w))
                    val others = session.players.filter { it != normOwner }
                    val recordSuffix = if (others.size == 1) {
                        val opp = others[0]
                        val r = stats.vsPeer(GameKind.WILD_8S, opp)
                        if (r.total > 0) " · " + stringResource(R.string.play_h2h_banner, playerName(opp), r.wins, r.losses) else ""
                    } else {
                        val r = stats.vsGroup(GameKind.WILD_8S)
                        if (r.total > 0) " · " + stringResource(R.string.play_group_record_banner, r.wins, r.losses) else ""
                    }
                    base + recordSuffix
                }
                val statusText = when {
                    state.phase == Wild8sPhase.ROUND_OVER -> stringResource(R.string.wild8s_round_over)
                    state.awaitingDrawFor != null -> stringResource(R.string.wild8s_waiting_draw)
                    isMyTurn -> stringResource(R.string.wild8s_your_turn)
                    state.turnPlayer != null -> stringResource(R.string.wild8s_turn_other, playerName(state.turnPlayer))
                    else -> ""
                }

                ActiveTableView(
                    seats = seats,
                    topCard = topCard,
                    activeColor = activeColor,
                    direction = state.direction,
                    drawPileCount = state.drawPileCount,
                    lastActionText = state.lastActionText,
                    statusText = statusText,
                    myHandCards = myHandCards,
                    handReady = privateHand != null,
                    isMyTurn = isMyTurn && !busy,
                    lastCardArmed = lastCardArmed,
                    onToggleLastCard = { lastCardArmed = !lastCardArmed },
                    onDraw = onDraw,
                    onCatch = onCatch,
                    onTapCard = { card ->
                        if (card.kind.isWild) {
                            pendingWildCardId = card.id
                        } else {
                            val arm = lastCardArmed && myHandCards.size == 2
                            lastCardArmed = false
                            onPlayCard(card.id, null, arm)
                        }
                    },
                    roundOverBanner = if (state.phase == Wild8sPhase.ROUND_OVER && winnerText != null) {
                        winnerText
                    } else null,
                    didLocalWin = didLocalWin,
                    roundOverCtaLabel = if (isHost) stringResource(R.string.wild8s_next_round) else null,
                    onRoundOverCta = onNextRound,
                    busy = busy,
                    modifier = Modifier.weight(1f)
                )

                val wildCardId = pendingWildCardId
                if (wildCardId != null) {
                    WildColorPickerDialog(
                        onPickColor = { picked ->
                            pendingWildCardId = null
                            val arm = lastCardArmed && myHandCards.size == 2
                            lastCardArmed = false
                            onPlayCard(wildCardId, picked, arm)
                        },
                        onDismiss = { pendingWildCardId = null }
                    )
                }
            }
        }
    }
}

@Composable
private fun Wild8sBotTable(
    stats: PlayStatsSnapshot = PlayStatsSnapshot.EMPTY,
    onBotRoundFinished: (matchKey: String, didWin: Boolean) -> Unit = { _, _ -> },
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    val botSessionToken = remember { System.currentTimeMillis() }
    var botMatchSeq by remember { mutableIntStateOf(0) }
    var botCount by remember { mutableIntStateOf(Wild8sBot.DEFAULT_BOTS) }
    var botState by remember { mutableStateOf(Wild8sBot.newGame(botCount = botCount, round = 1)) }
    var pendingWildCardId by remember(botState.round) { mutableStateOf<Int?>(null) }
    var lastCardArmed by remember(botState.round, botState.humanPlayer.hand.size) { mutableStateOf(false) }

    LaunchedEffect(botMatchSeq, botState.round, botState.isRoundOver, botState.winnerId) {
        if (botState.isRoundOver && botState.winnerId != null) {
            onBotRoundFinished("${botSessionToken}_${botMatchSeq}_${botState.round}", botState.winnerId == Wild8sBot.HUMAN_ID)
        }
    }

    LaunchedEffect(botState) {
        if (!botState.isRoundOver && !botState.isHumanTurn) {
            delay(750L)
            botState = Wild8sBot.stepBotTurn(botState)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(c.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(54.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BackButton(
                contentDescription = stringResource(R.string.play_back_cd),
                onClick = onBack
            )
            Column(Modifier.weight(1f).padding(start = 4.dp, end = 4.dp)) {
                Text(
                    text = stringResource(R.string.wild8s_title),
                    style = AppTheme.type.title3,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${stringResource(R.string.wild8s_mode_bot)} · ${stringResource(R.string.wild8s_round_label, botState.round)}",
                    style = AppTheme.type.micro,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            PlayLiveH2HPill(
                game = GameKind.WILD_8S,
                isBotMode = true,
                session = null,
                ownerPubkey = "",
                stats = stats,
                modifier = Modifier.padding(end = 4.dp)
            )
            var pendingBotCount by remember { mutableStateOf<Int?>(null) }
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.padding(end = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (n in Wild8sBot.MIN_BOTS..Wild8sBot.MAX_BOTS) {
                    val selected = n == botCount
                    val confirming = pendingBotCount == n
                    val midRound = !botState.isRoundOver && botState.lastActionText.isNotBlank()
                    Box(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .widthIn(min = 36.dp)
                            .clickable(role = Role.Button) {
                                if (n == botCount && !confirming) return@clickable
                                if (midRound && !confirming) {
                                    pendingBotCount = n
                                } else {
                                    pendingBotCount = null
                                    botCount = n
                                    botMatchSeq++
                                    lastCardArmed = false
                                    pendingWildCardId = null
                                    botState = Wild8sBot.newGame(botCount = n, round = 1)
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    when {
                                        confirming -> c.danger
                                        selected -> c.accent
                                        else -> c.surface
                                    }
                                )
                                .border(
                                    1.dp,
                                    when {
                                        confirming -> c.danger
                                        selected -> c.accent
                                        else -> c.line
                                    },
                                    RoundedCornerShape(10.dp)
                                )
                                .padding(horizontal = 6.dp, vertical = 5.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (confirming) "${n + 1}P?" else stringResource(R.string.ludo_players_chip, n + 1),
                                style = AppTheme.type.micro,
                                color = if (selected || confirming) c.bg else c.text
                            )
                        }
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))

        val seats = botState.players
            .filter { !it.isHuman }
            .map { bot ->
                Wild8sSeatUi(
                    id = bot.id,
                    name = bot.name,
                    cardCount = bot.hand.size,
                    isTurn = !botState.isRoundOver && botState.currentPlayer.id == bot.id,
                    calledLast = bot.id in botState.calledLastCard,
                    canCatch = botState.canHumanCatch(bot.id)
                )
            }
        val didLocalWin = botState.isRoundOver && botState.winnerId == Wild8sBot.HUMAN_ID
        val winnerText = botState.winnerId?.let { wid ->
            val base = if (wid == Wild8sBot.HUMAN_ID) stringResource(R.string.wild8s_you_win)
            else stringResource(
                R.string.wild8s_player_wins,
                botState.players.firstOrNull { it.id == wid }?.name ?: wid
            )
            val r = stats.vsBot(GameKind.WILD_8S)
            if (r.total > 0) base + " · " + stringResource(R.string.play_bot_record_banner, r.wins, r.losses) else base
        }
        val statusText = when {
            botState.isRoundOver -> stringResource(R.string.wild8s_round_over)
            botState.isHumanTurn -> stringResource(R.string.wild8s_your_turn)
            else -> stringResource(R.string.wild8s_turn_other, botState.currentPlayer.name)
        }

        ActiveTableView(
            seats = seats,
            topCard = botState.topCard,
            activeColor = botState.activeColor,
            direction = botState.direction,
            drawPileCount = botState.drawPile.size,
            lastActionText = botState.lastActionText,
            statusText = statusText,
            myHandCards = botState.humanPlayer.hand,
            handReady = true,
            isMyTurn = botState.isHumanTurn,
            lastCardArmed = lastCardArmed,
            onToggleLastCard = { lastCardArmed = !lastCardArmed },
            onDraw = {
                lastCardArmed = false
                botState = Wild8sBot.humanDraw(botState)
            },
            onCatch = { botId ->
                botState = Wild8sBot.humanCatch(botState, botId)
            },
            onTapCard = { card ->
                if (card.kind.isWild) {
                    pendingWildCardId = card.id
                } else {
                    val arm = lastCardArmed && botState.humanPlayer.hand.size == 2
                    lastCardArmed = false
                    botState = Wild8sBot.humanPlayCard(botState, card.id, null, arm)
                }
            },
            roundOverBanner = winnerText,
            didLocalWin = didLocalWin,
            roundOverCtaLabel = stringResource(R.string.wild8s_play_again),
            onRoundOverCta = {
                lastCardArmed = false
                pendingWildCardId = null
                botState = Wild8sBot.newGame(botCount = botCount, round = botState.round + 1)
            },
            busy = false,
            modifier = Modifier.weight(1f)
        )

        val wildCardId = pendingWildCardId
        if (wildCardId != null) {
            WildColorPickerDialog(
                onPickColor = { picked ->
                    pendingWildCardId = null
                    val arm = lastCardArmed && botState.humanPlayer.hand.size == 2
                    lastCardArmed = false
                    botState = Wild8sBot.humanPlayCard(botState, wildCardId, picked, arm)
                },
                onDismiss = { pendingWildCardId = null }
            )
        }
    }
}

@Composable
private fun ActiveTableView(
    seats: List<Wild8sSeatUi>,
    topCard: Wild8sCard?,
    activeColor: Wild8sColor,
    direction: Int,
    drawPileCount: Int,
    lastActionText: String,
    statusText: String,
    myHandCards: List<Int>,
    handReady: Boolean,
    isMyTurn: Boolean,
    lastCardArmed: Boolean,
    onToggleLastCard: () -> Unit,
    onDraw: () -> Unit,
    onCatch: (String) -> Unit,
    onTapCard: (Wild8sCard) -> Unit,
    roundOverBanner: String?,
    roundOverCtaLabel: String?,
    onRoundOverCta: () -> Unit,
    busy: Boolean,
    modifier: Modifier = Modifier,
    didLocalWin: Boolean = false
) {
    val c = AppTheme.colors
    val view = LocalView.current

    var prevRoundOver by remember { mutableStateOf(roundOverBanner != null) }
    LaunchedEffect(roundOverBanner, didLocalWin) {
        val isNowOver = roundOverBanner != null
        if (isNowOver && !prevRoundOver && didLocalWin) {
            performWinHaptic(view)
        }
        prevRoundOver = isNowOver
    }

    val animatedActiveColor by animateColorAsState(
        targetValue = colorForCard(activeColor),
        animationSpec = tween(durationMillis = 420, easing = FastOutSlowInEasing),
        label = "wild8sActiveColor"
    )

    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            contentPadding = PaddingValues(horizontal = 2.dp)
        ) {
            items(seats, key = { it.id }) { seat ->
                OpponentSeatCard(
                    seat = seat,
                    onCatch = {
                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        onCatch(seat.id)
                    },
                    enabled = !busy
                )
            }
        }

        TableFeltArena(
            topCard = topCard,
            activeColor = activeColor,
            animatedActiveColor = animatedActiveColor,
            direction = direction,
            drawPileCount = drawPileCount,
            lastActionText = lastActionText,
            statusText = statusText,
            isMyTurn = isMyTurn && roundOverBanner == null,
            roundOverBanner = roundOverBanner,
            roundOverCtaLabel = roundOverCtaLabel,
            onRoundOverCta = onRoundOverCta,
            onDraw = {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onDraw()
            },
            busy = busy,
            modifier = Modifier.fillMaxWidth()
        )

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${stringResource(R.string.wild8s_you_tag)} (${myHandCards.size})",
                    style = AppTheme.type.smallBold,
                    color = c.text
                )
                if (myHandCards.size == 2 && roundOverBanner == null) {
                    val lastBg by animateColorAsState(
                        targetValue = if (lastCardArmed) c.accent else c.surface,
                        animationSpec = tween(220),
                        label = "lastCardBg"
                    )
                    Box(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clickable(role = Role.Button) {
                                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                onToggleLastCard()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(lastBg)
                                .border(
                                    width = if (lastCardArmed) 1.5.dp else 1.dp,
                                    color = if (lastCardArmed) c.accent else c.line,
                                    shape = RoundedCornerShape(999.dp)
                                )
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = stringResource(
                                    if (lastCardArmed) R.string.wild8s_last_card_armed else R.string.wild8s_last_card_button
                                ),
                                style = AppTheme.type.smallBold,
                                color = if (lastCardArmed) c.onAccent else c.accent
                            )
                        }
                    }
                }
            }

            if (!handReady) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(136.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(c.surface)
                        .border(1.dp, c.line, RoundedCornerShape(16.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.wild8s_waiting_hand),
                        style = AppTheme.type.small,
                        color = c.muted
                    )
                }
            } else {
                val sortedCards = remember(myHandCards) {
                    myHandCards.mapNotNull(Wild8sCard::fromId)
                        .sortedWith(compareBy({ it.color?.ordinal ?: 9 }, { it.kind.ordinal }, { it.id }))
                }
                val scroll = rememberScrollState()
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val cardWidth = 78.dp
                    val n = sortedCards.size
                    val availableWidth = (maxWidth - 16.dp).coerceAtLeast(cardWidth)
                    val dynamicOverlap = if (n > 1) {
                        ((availableWidth - cardWidth * n) / (n - 1)).coerceIn((-38).dp, (-8).dp)
                    } else {
                        0.dp
                    }
                    val totalWidth = if (n > 0) cardWidth * n + dynamicOverlap * (n - 1) else 0.dp
                    val needsScroll = totalWidth > availableWidth
                    val rowMod = Modifier
                        .fillMaxWidth()
                        .height(166.dp)
                        .let { if (needsScroll) it.horizontalScroll(scroll) else it }
                        .padding(start = 8.dp, end = 8.dp, top = 22.dp, bottom = 10.dp)
                    Row(
                        modifier = rowMod,
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = if (needsScroll) {
                            Arrangement.spacedBy(dynamicOverlap)
                        } else {
                            Arrangement.spacedBy(dynamicOverlap, Alignment.CenterHorizontally)
                        }
                    ) {
                        val mid = (sortedCards.size - 1) / 2f
                        sortedCards.forEachIndexed { idx, card ->
                            val playable = isMyTurn &&
                                roundOverBanner == null &&
                                topCard != null &&
                                card.canPlayOn(topCard, activeColor)
                            val dimCard = isMyTurn && roundOverBanner == null && !playable
                            val fanTilt = ((idx - mid) * 2.1f).coerceIn(-10f, 10f)
                            val liftY by animateDpAsState(
                                targetValue = when {
                                    playable -> (-16).dp
                                    dimCard -> 4.dp
                                    else -> 0.dp
                                },
                                animationSpec = spring(dampingRatio = 0.72f, stiffness = 420f),
                                label = "handCardLift"
                            )
                            val cardScale by animateFloatAsState(
                                targetValue = if (playable) 1.05f else 1f,
                                animationSpec = spring(dampingRatio = 0.72f, stiffness = 420f),
                                label = "handCardScale"
                            )
                            val cardAlpha by animateFloatAsState(
                                targetValue = if (dimCard) 0.48f else 1f,
                                animationSpec = tween(durationMillis = 200),
                                label = "handCardAlpha"
                            )
                            Box(
                                modifier = Modifier
                                    .offset(y = liftY)
                                    .zIndex(if (playable) 2f + idx * 0.01f else idx * 0.01f)
                                    .graphicsLayer {
                                        rotationZ = fanTilt
                                        scaleX = cardScale
                                        scaleY = cardScale
                                    }
                                    .alpha(cardAlpha)
                                    .clickable(
                                        enabled = playable,
                                        role = Role.Button,
                                        onClick = {
                                            val haptic = if (card.kind.isAction) {
                                                HapticFeedbackConstants.VIRTUAL_KEY
                                            } else {
                                                HapticFeedbackConstants.KEYBOARD_TAP
                                            }
                                            view.performHapticFeedback(haptic)
                                            onTapCard(card)
                                        }
                                    )
                            ) {
                                Wild8sCardFace(
                                    card = card,
                                    width = cardWidth,
                                    height = 116.dp,
                                    highlightPlayable = playable,
                                    glowColor = animatedActiveColor
                                )
                            }
                        }
                        if (needsScroll) {
                            Spacer(Modifier.width(16.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TableFeltArena(
    topCard: Wild8sCard?,
    activeColor: Wild8sColor,
    animatedActiveColor: Color,
    direction: Int,
    drawPileCount: Int,
    lastActionText: String,
    statusText: String,
    isMyTurn: Boolean,
    roundOverBanner: String?,
    roundOverCtaLabel: String?,
    onRoundOverCta: () -> Unit,
    onDraw: () -> Unit,
    busy: Boolean,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    val infinite = rememberInfiniteTransition(label = "wild8sTableAnim")
    val orbitPhase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 12000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "orbitPhase"
    )
    val breathe by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "turnBreathe"
    )

    val outerShape = RoundedCornerShape(26.dp)
    val isDark = c.isDark
    val railTop = if (isDark) Color(0xFF2C313C) else Color(0xFF47372B)
    val railBottom = if (isDark) Color(0xFF13171F) else Color(0xFF251B14)
    val feltCenter = if (isDark) Color(0xFF145946) else Color(0xFF1E755C)
    val feltMid = if (isDark) Color(0xFF0C3C2F) else Color(0xFF135542)
    val feltEdge = if (isDark) Color(0xFF061E18) else Color(0xFF0A3227)

    Box(
        modifier = modifier
            .shadow(
                elevation = if (isDark) 10.dp else 8.dp,
                shape = outerShape,
                ambientColor = Color.Black.copy(alpha = 0.55f),
                spotColor = Color.Black.copy(alpha = 0.55f)
            )
            .clip(outerShape)
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            val outerCorner = 26.dp.toPx()
            val railInset = 5.dp.toPx()
            val innerCorner = (outerCorner - railInset).coerceAtLeast(10f)

            drawRoundRect(
                brush = Brush.verticalGradient(listOf(railTop, railBottom)),
                topLeft = Offset.Zero,
                size = size,
                cornerRadius = CornerRadius(outerCorner, outerCorner)
            )
            drawRoundRect(
                color = Color.White.copy(alpha = 0.14f),
                topLeft = Offset(1f, 1f),
                size = Size(w - 2f, h - 2f),
                cornerRadius = CornerRadius(outerCorner - 1f, outerCorner - 1f),
                style = Stroke(width = 1.dp.toPx())
            )

            val feltSize = Size(w - railInset * 2f, h - railInset * 2f)
            val feltOffset = Offset(railInset, railInset)
            drawRoundRect(
                brush = Brush.radialGradient(
                    colors = listOf(feltCenter, feltMid, feltEdge),
                    center = Offset(w * 0.5f, h * 0.44f),
                    radius = maxOf(w, h) * 0.72f
                ),
                topLeft = feltOffset,
                size = feltSize,
                cornerRadius = CornerRadius(innerCorner, innerCorner)
            )

            drawRoundRect(
                color = Color.Black.copy(alpha = 0.45f),
                topLeft = feltOffset,
                size = feltSize,
                cornerRadius = CornerRadius(innerCorner, innerCorner),
                style = Stroke(width = 3.dp.toPx())
            )

            val stitchInset1 = railInset + 6.dp.toPx()
            drawRoundRect(
                color = Color(0xFFE7D9B4).copy(alpha = 0.16f),
                topLeft = Offset(stitchInset1, stitchInset1),
                size = Size(w - stitchInset1 * 2f, h - stitchInset1 * 2f),
                cornerRadius = CornerRadius((innerCorner - 5.dp.toPx()).coerceAtLeast(8f)),
                style = Stroke(width = 1.dp.toPx())
            )
            val stitchInset2 = railInset + 10.dp.toPx()
            drawRoundRect(
                color = Color(0xFFE7D9B4).copy(alpha = 0.24f),
                topLeft = Offset(stitchInset2, stitchInset2),
                size = Size(w - stitchInset2 * 2f, h - stitchInset2 * 2f),
                cornerRadius = CornerRadius((innerCorner - 9.dp.toPx()).coerceAtLeast(6f)),
                style = Stroke(
                    width = 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
                )
            )

            val pileCenter = Offset(w * 0.5f, h * 0.49f)
            val haloAlpha = if (isMyTurn) 0.22f + breathe * 0.10f else 0.18f
            val haloRadius = minOf(w, h) * 0.62f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        animatedActiveColor.copy(alpha = haloAlpha),
                        animatedActiveColor.copy(alpha = haloAlpha * 0.35f),
                        Color.Transparent
                    ),
                    center = pileCenter,
                    radius = haloRadius
                ),
                radius = haloRadius,
                center = pileCenter
            )

            drawDirectionOrbitArcs(
                center = pileCenter,
                rx = (w * 0.39f).coerceAtLeast(112.dp.toPx()),
                ry = (h * 0.34f).coerceAtLeast(68.dp.toPx()),
                orbitPhaseDeg = orbitPhase,
                clockwise = direction >= 0,
                color = animatedActiveColor,
                pulse = if (isMyTurn) breathe else 0.2f
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.Black.copy(alpha = 0.32f))
                        .border(1.dp, animatedActiveColor.copy(alpha = 0.85f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(animatedActiveColor)
                            .border(1.dp, Color.White.copy(alpha = 0.8f), CircleShape)
                    )
                    Text(
                        text = stringResource(R.string.wild8s_active_color, localizedColorName(activeColor)),
                        style = AppTheme.type.micro,
                        color = Color.White,
                        maxLines = 1
                    )
                }

                Text(
                    text = statusText,
                    style = AppTheme.type.smallBold.copy(
                        shadow = Shadow(
                            color = Color.Black.copy(alpha = 0.65f),
                            offset = Offset(0f, 1f),
                            blurRadius = 3f
                        )
                    ),
                    color = if (isMyTurn) Color(0xFFFDE68A) else Color.White.copy(alpha = 0.94f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f).padding(horizontal = 6.dp)
                )

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.Black.copy(alpha = 0.28f))
                        .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = stringResource(
                            if (direction >= 0) R.string.wild8s_direction_cw else R.string.wild8s_direction_ccw
                        ),
                        style = AppTheme.type.micro,
                        color = Color.White.copy(alpha = 0.9f),
                        maxLines = 1
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(30.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(vertical = 8.dp)
            ) {
                DrawPileStack(
                    count = drawPileCount,
                    isMyTurn = isMyTurn,
                    breathe = breathe,
                    onClick = onDraw
                )

                DiscardPileStack(
                    topCard = topCard,
                    activeColor = animatedActiveColor
                )
            }

            if (lastActionText.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.Black.copy(alpha = 0.28f))
                        .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 12.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = lastActionText,
                        style = AppTheme.type.caption,
                        color = Color.White.copy(alpha = 0.88f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            }

            if (roundOverBanner != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(c.surface.copy(alpha = 0.94f))
                        .border(1.5.dp, c.accent, RoundedCornerShape(16.dp))
                        .padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = roundOverBanner,
                        style = AppTheme.type.bodySemi,
                        color = c.text,
                        textAlign = TextAlign.Center
                    )
                    if (roundOverCtaLabel != null) {
                        PrimaryButton(
                            text = roundOverCtaLabel,
                            onClick = onRoundOverCta,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
}

private fun DrawScope.drawDirectionOrbitArcs(
    center: Offset,
    rx: Float,
    ry: Float,
    orbitPhaseDeg: Float,
    clockwise: Boolean,
    color: Color,
    pulse: Float
) {
    val dirSign = if (clockwise) 1f else -1f
    val baseAngle = orbitPhaseDeg * dirSign
    val sweepDeg = 104f
    val strokeW = 2.dp.toPx()
    val alpha = 0.24f + pulse * 0.10f
    val arcColor = color.copy(alpha = alpha)
    val tipColor = Color.White.copy(alpha = 0.36f + pulse * 0.14f)

    for (i in 0..1) {
        val startDeg = baseAngle + i * 180f
        val endDeg = startDeg + sweepDeg * dirSign
        val steps = 20
        val path = Path()
        for (s in 0..steps) {
            val t = s.toFloat() / steps
            val rad = ((startDeg + (endDeg - startDeg) * t) * PI / 180.0)
            val px = center.x + (cos(rad) * rx).toFloat()
            val py = center.y + (sin(rad) * ry).toFloat()
            if (s == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        drawPath(
            path = path,
            color = arcColor,
            style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )

        val tipRad = endDeg * PI / 180.0
        val tipX = center.x + (cos(tipRad) * rx).toFloat()
        val tipY = center.y + (sin(tipRad) * ry).toFloat()
        val tx = (-rx * sin(tipRad) * dirSign).toFloat()
        val ty = (ry * cos(tipRad) * dirSign).toFloat()
        val tLen = kotlin.math.hypot(tx, ty).coerceAtLeast(1f)
        val ux = tx / tLen
        val uy = ty / tLen
        val nx = -uy
        val ny = ux
        val headLen = 7.dp.toPx()
        val headHalf = 4.5.dp.toPx()
        val arrowPath = Path().apply {
            moveTo(tipX + ux * 1.5f, tipY + uy * 1.5f)
            lineTo(tipX - ux * headLen + nx * headHalf, tipY - uy * headLen + ny * headHalf)
            moveTo(tipX + ux * 1.5f, tipY + uy * 1.5f)
            lineTo(tipX - ux * headLen - nx * headHalf, tipY - uy * headLen - ny * headHalf)
        }
        drawPath(
            path = arrowPath,
            color = tipColor,
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

@Composable
private fun DrawPileStack(
    count: Int,
    isMyTurn: Boolean,
    breathe: Float,
    onClick: () -> Unit
) {
    val c = AppTheme.colors
    val cardW = 86.dp
    val cardH = 126.dp
    val layers = when {
        count >= 24 -> 4
        count >= 12 -> 3
        count >= 2 -> 2
        else -> 1
    }
    val liftPx = if (isMyTurn) -breathe * 5f else 0f
    val scale = if (isMyTurn) 1f + breathe * 0.025f else 1f
    val edgeStep = 2.8.dp
    val glowColor = c.accent

    Box(
        modifier = Modifier
            .width(cardW + edgeStep * 4)
            .height(cardH + edgeStep * 4)
            .graphicsLayer {
                translationY = liftPx
                scaleX = scale
                scaleY = scale
            }
            .clickable(
                enabled = isMyTurn,
                role = Role.Button,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        if (isMyTurn) {
            Canvas(modifier = Modifier.matchParentSize()) {
                val glowAlpha = 0.24f + breathe * 0.20f
                drawRoundRect(
                    color = glowColor.copy(alpha = glowAlpha),
                    topLeft = Offset(-3.dp.toPx(), -3.dp.toPx()),
                    size = Size(size.width + 6.dp.toPx(), size.height + 6.dp.toPx()),
                    cornerRadius = CornerRadius(17.dp.toPx())
                )
            }
        }

        Canvas(modifier = Modifier.size(cardW, cardH).align(Alignment.TopStart)) {
            val w = size.width
            val h = size.height
            val corner = 12.dp.toPx()
            val step = edgeStep.toPx()

            drawRoundRect(
                color = Color.Black.copy(alpha = 0.42f),
                topLeft = Offset((layers + 1.2f) * step, (layers + 2.2f) * step),
                size = Size(w, h),
                cornerRadius = CornerRadius(corner)
            )

            for (i in layers - 1 downTo 1) {
                val dx = i * step
                val dy = i * step
                drawRoundRect(
                    color = if (i % 2 == 0) Color(0xFFD6D3D1) else Color(0xFFF5F5F4),
                    topLeft = Offset(dx, dy),
                    size = Size(w, h),
                    cornerRadius = CornerRadius(corner)
                )
                drawRoundRect(
                    color = Color(0xFF78716C).copy(alpha = 0.45f),
                    topLeft = Offset(dx, dy),
                    size = Size(w, h),
                    cornerRadius = CornerRadius(corner),
                    style = Stroke(width = 0.8.dp.toPx())
                )
            }

            drawRoundRect(
                brush = Brush.verticalGradient(listOf(CARD_RIM_TOP, CARD_RIM_BOTTOM)),
                topLeft = Offset.Zero,
                size = Size(w, h),
                cornerRadius = CornerRadius(corner)
            )
            val rim = 3.dp.toPx()
            val innerCorner = 9.dp.toPx()
            drawRoundRect(
                brush = Brush.linearGradient(
                    colors = listOf(Color(0xFF1F2937), Color(0xFF111827), Color(0xFF090D14)),
                    start = Offset.Zero,
                    end = Offset(w, h)
                ),
                topLeft = Offset(rim, rim),
                size = Size(w - rim * 2f, h - rim * 2f),
                cornerRadius = CornerRadius(innerCorner)
            )

            val inset = rim + 4.dp.toPx()
            drawRoundRect(
                color = if (isMyTurn) glowColor.copy(alpha = 0.72f) else Color(0xFF94A3B8).copy(alpha = 0.35f),
                topLeft = Offset(inset, inset),
                size = Size(w - inset * 2f, h - inset * 2f),
                cornerRadius = CornerRadius(6.dp.toPx()),
                style = Stroke(width = 1.dp.toPx())
            )

            val cx = w / 2f
            val cy = h / 2f
            val d1 = Path().apply {
                moveTo(cx, inset + 10.dp.toPx())
                lineTo(w - inset - 6.dp.toPx(), cy)
                lineTo(cx, h - inset - 10.dp.toPx())
                lineTo(inset + 6.dp.toPx(), cy)
                close()
            }
            drawPath(
                path = d1,
                color = (if (isMyTurn) glowColor else Color(0xFF60A5FA)).copy(alpha = 0.22f),
                style = Stroke(width = 1.2.dp.toPx())
            )

            rotate(degrees = -22f, pivot = Offset(cx, cy)) {
                drawOval(
                    brush = Brush.linearGradient(
                        listOf(Color(0xFF1E293B), Color(0xFF0F172A))
                    ),
                    topLeft = Offset(cx - w * 0.31f, cy - h * 0.23f),
                    size = Size(w * 0.62f, h * 0.46f)
                )
                drawOval(
                    color = if (isMyTurn) glowColor.copy(alpha = 0.9f) else Color(0xFFE2E8F0).copy(alpha = 0.48f),
                    topLeft = Offset(cx - w * 0.31f, cy - h * 0.23f),
                    size = Size(w * 0.62f, h * 0.46f),
                    style = Stroke(width = 1.5.dp.toPx())
                )
            }

            val sheen = Path().apply {
                moveTo(rim, rim)
                lineTo(w * 0.72f, rim)
                lineTo(rim, h * 0.56f)
                close()
            }
            drawPath(
                path = sheen,
                brush = Brush.linearGradient(
                    listOf(Color.White.copy(alpha = 0.16f), Color.Transparent),
                    start = Offset.Zero,
                    end = Offset(w * 0.6f, h * 0.5f)
                )
            )
        }

        Box(
            modifier = Modifier
                .size(cardW, cardH)
                .align(Alignment.TopStart),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = stringResource(R.string.wild8s_draw_pile).uppercase(),
                    style = AppTheme.type.micro.copy(
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.1.sp
                    ),
                    color = if (isMyTurn) glowColor else Color.White.copy(alpha = 0.9f)
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.wild8s_cards_count, count),
                    style = AppTheme.type.title2.copy(
                        fontWeight = FontWeight.ExtraBold,
                        shadow = Shadow(
                            color = Color.Black.copy(alpha = 0.75f),
                            offset = Offset(0f, 1.5f),
                            blurRadius = 3f
                        )
                    ),
                    color = Color.White
                )
            }
        }
    }
}

@Composable
private fun DiscardPileStack(
    topCard: Wild8sCard?,
    activeColor: Color
) {
    val cardW = 86.dp
    val cardH = 126.dp

    val targetTilt = remember(topCard?.id) {
        if (topCard == null) 0f else ((abs(topCard.id * 37) % 13) - 6).toFloat()
    }

    val snapScale = remember { Animatable(1f) }
    val snapRotation = remember { Animatable(targetTilt) }
    val snapOffsetY = remember { Animatable(0f) }
    var seenCardId by remember { mutableStateOf<Int?>(topCard?.id) }

    LaunchedEffect(topCard?.id) {
        val nextId = topCard?.id
        if (nextId != null && nextId != seenCardId) {
            val fromTilt = targetTilt + if (nextId % 2 == 0) -16f else 16f
            snapScale.snapTo(1.30f)
            snapRotation.snapTo(fromTilt)
            snapOffsetY.snapTo(-28f)
            launch {
                snapScale.animateTo(1f, spring(dampingRatio = 0.58f, stiffness = 420f))
            }
            launch {
                snapRotation.animateTo(targetTilt, spring(dampingRatio = 0.62f, stiffness = 360f))
            }
            launch {
                snapOffsetY.animateTo(0f, spring(dampingRatio = 0.66f, stiffness = 380f))
            }
        } else if (nextId != null) {
            snapRotation.snapTo(targetTilt)
        }
        seenCardId = nextId
    }

    Box(
        modifier = Modifier
            .width(cardW + 20.dp)
            .height(cardH + 18.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val cw = cardW.toPx()
            val ch = cardH.toPx()
            val corner = 12.dp.toPx()

            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(activeColor.copy(alpha = 0.36f), Color.Transparent),
                    center = Offset(cx, cy),
                    radius = maxOf(cw, ch) * 0.66f
                ),
                radius = maxOf(cw, ch) * 0.66f,
                center = Offset(cx, cy)
            )

            val ghosts = listOf(
                Triple(-11f, -5.dp.toPx(), 4.dp.toPx()),
                Triple(8f, 4.dp.toPx(), 3.dp.toPx()),
                Triple(-4f, -1.dp.toPx(), 2.dp.toPx())
            )
            ghosts.forEachIndexed { idx, (deg, dx, dy) ->
                rotate(degrees = deg, pivot = Offset(cx + dx, cy + dy)) {
                    drawRoundRect(
                        color = Color.Black.copy(alpha = 0.25f),
                        topLeft = Offset(cx - cw / 2f + dx + 2f, cy - ch / 2f + dy + 5f),
                        size = Size(cw, ch),
                        cornerRadius = CornerRadius(corner)
                    )
                    drawRoundRect(
                        color = if (idx == 2) CARD_RIM_BOTTOM else Color(0xFFD1D5DB).copy(alpha = 0.85f),
                        topLeft = Offset(cx - cw / 2f + dx, cy - ch / 2f + dy),
                        size = Size(cw, ch),
                        cornerRadius = CornerRadius(corner)
                    )
                    drawRoundRect(
                        color = Color(0xFF4B5563).copy(alpha = 0.32f),
                        topLeft = Offset(cx - cw / 2f + dx + 3.dp.toPx(), cy - ch / 2f + dy + 3.dp.toPx()),
                        size = Size(cw - 6.dp.toPx(), ch - 6.dp.toPx()),
                        cornerRadius = CornerRadius(9.dp.toPx())
                    )
                }
            }
        }

        if (topCard != null) {
            Box(
                modifier = Modifier.graphicsLayer {
                    scaleX = snapScale.value
                    scaleY = snapScale.value
                    rotationZ = snapRotation.value
                    translationY = snapOffsetY.value
                }
            ) {
                Wild8sCardFace(
                    card = topCard,
                    width = cardW,
                    height = cardH,
                    highlightPlayable = false,
                    glowColor = activeColor,
                    accentRingColor = activeColor
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .width(cardW)
                    .height(cardH)
                    .clip(RoundedCornerShape(12.dp))
                    .border(
                        width = 1.5.dp,
                        color = Color.White.copy(alpha = 0.25f),
                        shape = RoundedCornerShape(12.dp)
                    )
            )
        }
    }
}

@Composable
private fun OpponentSeatCard(
    seat: Wild8sSeatUi,
    onCatch: () -> Unit,
    enabled: Boolean
) {
    val c = AppTheme.colors
    val infinite = rememberInfiniteTransition(label = "seatPulse")
    val pulse by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "seatGlow"
    )
    val animatedBorder by animateColorAsState(
        targetValue = when {
            seat.canCatch -> CARD_RED
            seat.isTurn -> c.accent
            else -> c.line
        },
        animationSpec = tween(260),
        label = "seatBorder"
    )
    val shape = RoundedCornerShape(16.dp)
    val bg = when {
        seat.canCatch -> CARD_RED.copy(alpha = if (c.isDark) 0.14f else 0.08f)
        seat.isTurn -> c.accentSoft
        else -> c.surface
    }

    Column(
        modifier = Modifier
            .widthIn(min = 96.dp, max = 132.dp)
            .then(
                if (seat.isTurn || seat.canCatch) {
                    Modifier.shadow(
                        elevation = (2 + pulse * 4).dp,
                        shape = shape,
                        ambientColor = animatedBorder.copy(alpha = 0.55f),
                        spotColor = animatedBorder.copy(alpha = 0.55f)
                    )
                } else {
                    Modifier
                }
            )
            .clip(shape)
            .background(bg)
            .border(
                width = if (seat.isTurn || seat.canCatch) 1.8.dp else 1.dp,
                color = if (seat.isTurn || seat.canCatch) {
                    animatedBorder.copy(alpha = 0.72f + pulse * 0.28f)
                } else {
                    animatedBorder
                },
                shape = shape
            )
            .padding(horizontal = 10.dp, vertical = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (seat.isTurn) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(c.accent.copy(alpha = 0.65f + pulse * 0.35f))
                )
            }
            Text(
                text = seat.name,
                style = AppTheme.type.micro.copy(fontWeight = if (seat.isTurn) FontWeight.Bold else FontWeight.Medium),
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MiniCardBackFan(count = seat.cardCount, isTurn = seat.isTurn)
            Column(
                horizontalAlignment = Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = stringResource(R.string.wild8s_cards_count, seat.cardCount),
                    style = AppTheme.type.smallBold,
                    color = if (seat.cardCount == 1) CARD_RED else c.text
                )
                if (seat.calledLast && seat.cardCount == 1) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(c.accent.copy(alpha = 0.18f))
                            .border(0.8.dp, c.accent, RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.wild8s_last_card_tag),
                            style = AppTheme.type.micro.copy(
                                fontSize = 9.sp,
                                fontWeight = FontWeight.ExtraBold
                            ),
                            color = c.accent
                        )
                    }
                }
            }
        }

        if (seat.canCatch) {
            Box(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clickable(enabled = enabled, role = Role.Button, onClick = onCatch),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(
                            Brush.horizontalGradient(listOf(CARD_RED, Color(0xFFB91C1C)))
                        )
                        .border(1.dp, Color.White.copy(alpha = 0.55f + pulse * 0.35f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = stringResource(R.string.wild8s_catch_button),
                        style = AppTheme.type.micro.copy(fontWeight = FontWeight.ExtraBold),
                        color = Color.White
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniCardBackFan(
    count: Int,
    isTurn: Boolean
) {
    val visible = count.coerceIn(0, 5)
    val accent = AppTheme.colors.accent
    Canvas(modifier = Modifier.width(34.dp).height(24.dp)) {
        if (visible == 0) return@Canvas
        val cw = 13.dp.toPx()
        val ch = 19.dp.toPx()
        val corner = 2.5.dp.toPx()
        val cx = size.width / 2f
        val cy = size.height / 2f + 1.dp.toPx()
        val mid = (visible - 1) / 2f
        for (i in 0 until visible) {
            val offset = i - mid
            val angle = offset * 10f
            val dx = offset * 4.dp.toPx()
            val dy = abs(offset) * 1.2.dp.toPx()
            rotate(degrees = angle, pivot = Offset(cx + dx, cy + dy + ch * 0.35f)) {
                drawRoundRect(
                    color = Color.Black.copy(alpha = 0.25f),
                    topLeft = Offset(cx + dx - cw / 2f + 0.8f, cy + dy - ch / 2f + 1.2f),
                    size = Size(cw, ch),
                    cornerRadius = CornerRadius(corner)
                )
                drawRoundRect(
                    color = CARD_EDGE_CREAM,
                    topLeft = Offset(cx + dx - cw / 2f, cy + dy - ch / 2f),
                    size = Size(cw, ch),
                    cornerRadius = CornerRadius(corner)
                )
                drawRoundRect(
                    color = if (isTurn && i == visible - 1) accent else Color(0xFF1E293B),
                    topLeft = Offset(cx + dx - cw / 2f + 1.2.dp.toPx(), cy + dy - ch / 2f + 1.2.dp.toPx()),
                    size = Size(cw - 2.4.dp.toPx(), ch - 2.4.dp.toPx()),
                    cornerRadius = CornerRadius(1.5.dp.toPx())
                )
            }
        }
    }
}

@Composable
private fun Wild8sCardFace(
    card: Wild8sCard,
    width: Dp,
    height: Dp,
    highlightPlayable: Boolean,
    glowColor: Color = Color.White,
    accentRingColor: Color? = null
) {
    val shape = RoundedCornerShape(12.dp)
    val shadowElev = if (highlightPlayable) 10.dp else 4.dp
    val shadowTint = if (highlightPlayable) glowColor else Color.Black

    val cornerTextStyle = TextStyle(
        color = Color.White,
        fontSize = (width.value * 0.165f).sp,
        fontWeight = FontWeight.ExtraBold,
        shadow = Shadow(
            color = Color.Black.copy(alpha = 0.55f),
            offset = Offset(0f, 1f),
            blurRadius = 2.5f
        )
    )
    val centerFontSize = when {
        card.kind.label.length >= 2 -> (width.value * 0.25f).sp
        else -> (width.value * 0.34f).sp
    }

    Box(
        modifier = Modifier
            .width(width)
            .height(height)
            .shadow(
                elevation = shadowElev,
                shape = shape,
                ambientColor = shadowTint.copy(alpha = if (highlightPlayable) 0.55f else 0.45f),
                spotColor = shadowTint.copy(alpha = if (highlightPlayable) 0.65f else 0.45f)
            )
            .clip(shape)
            .then(
                when {
                    highlightPlayable -> Modifier.border(2.2.dp, Color.White, shape)
                    accentRingColor != null -> Modifier.border(2.2.dp, accentRingColor, shape)
                    else -> Modifier.border(0.8.dp, Color.Black.copy(alpha = 0.18f), shape)
                }
            )
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            val outerCorner = 12.dp.toPx()
            val rim = 3.2.dp.toPx()
            val innerCorner = (outerCorner - rim).coerceAtLeast(4f)

            drawRoundRect(
                brush = Brush.verticalGradient(listOf(CARD_RIM_TOP, Color(0xFFF3F4F6), CARD_RIM_BOTTOM)),
                topLeft = Offset.Zero,
                size = size,
                cornerRadius = CornerRadius(outerCorner)
            )

            val bodyBrush = Brush.linearGradient(
                colors = listOf(suitLight(card.color), colorForCard(card.color), suitDeep(card.color)),
                start = Offset(0f, 0f),
                end = Offset(w, h)
            )
            drawRoundRect(
                brush = bodyBrush,
                topLeft = Offset(rim, rim),
                size = Size(w - rim * 2f, h - rim * 2f),
                cornerRadius = CornerRadius(innerCorner)
            )

            drawRoundRect(
                color = Color.White.copy(alpha = 0.24f),
                topLeft = Offset(rim + 1.5.dp.toPx(), rim + 1.5.dp.toPx()),
                size = Size(w - (rim + 1.5.dp.toPx()) * 2f, h - (rim + 1.5.dp.toPx()) * 2f),
                cornerRadius = CornerRadius((innerCorner - 1.dp.toPx()).coerceAtLeast(3f)),
                style = Stroke(width = 0.8.dp.toPx())
            )

            val cx = w / 2f
            val cy = h / 2f
            val ovalW = w * 0.72f
            val ovalH = h * 0.62f
            val ovalTL = Offset(cx - ovalW / 2f, cy - ovalH / 2f)
            val ovalSize = Size(ovalW, ovalH)

            rotate(degrees = -24f, pivot = Offset(cx, cy)) {
                if (card.kind.isWild) {
                    drawOval(
                        color = Color.White,
                        topLeft = Offset(ovalTL.x - 2.dp.toPx(), ovalTL.y - 2.dp.toPx()),
                        size = Size(ovalW + 4.dp.toPx(), ovalH + 4.dp.toPx())
                    )
                    val quadColors = listOf(CARD_RED, CARD_BLUE, CARD_YELLOW, CARD_GREEN)
                    for (q in 0..3) {
                        drawArc(
                            color = quadColors[q],
                            startAngle = q * 90f,
                            sweepAngle = 90f,
                            useCenter = true,
                            topLeft = ovalTL,
                            size = ovalSize
                        )
                    }
                    val discR = minOf(ovalW, ovalH) * 0.34f
                    drawCircle(
                        color = Color.White.copy(alpha = 0.96f),
                        radius = discR,
                        center = Offset(cx, cy)
                    )
                    drawCircle(
                        color = Color.Black.copy(alpha = 0.14f),
                        radius = discR,
                        center = Offset(cx, cy),
                        style = Stroke(width = 1.dp.toPx())
                    )
                } else {
                    drawOval(
                        color = Color.Black.copy(alpha = 0.16f),
                        topLeft = Offset(ovalTL.x + 1.dp.toPx(), ovalTL.y + 1.5.dp.toPx()),
                        size = ovalSize
                    )
                    drawOval(
                        brush = Brush.verticalGradient(
                            colors = listOf(Color.White, Color(0xFFF5F5F7)),
                            startY = ovalTL.y,
                            endY = ovalTL.y + ovalH
                        ),
                        topLeft = ovalTL,
                        size = ovalSize
                    )
                    drawOval(
                        color = colorForCard(card.color).copy(alpha = 0.18f),
                        topLeft = ovalTL,
                        size = ovalSize,
                        style = Stroke(width = 1.dp.toPx())
                    )
                }
            }

            val sheen = Path().apply {
                moveTo(rim, rim)
                lineTo(w * 0.78f, rim)
                lineTo(rim, h * 0.58f)
                close()
            }
            drawPath(
                path = sheen,
                brush = Brush.linearGradient(
                    colors = listOf(Color.White.copy(alpha = 0.28f), Color.White.copy(alpha = 0.04f)),
                    start = Offset(0f, 0f),
                    end = Offset(w * 0.5f, h * 0.45f)
                )
            )
        }

        Text(
            text = card.kind.label,
            style = cornerTextStyle,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = 7.dp, top = 5.dp)
        )

        Text(
            text = card.kind.label,
            color = suitGlyphOnWhite(card.color),
            fontSize = centerFontSize,
            fontWeight = FontWeight.Black,
            style = TextStyle(
                shadow = Shadow(
                    color = Color.Black.copy(alpha = 0.14f),
                    offset = Offset(0f, 1.5f),
                    blurRadius = 2f
                )
            ),
            modifier = Modifier.align(Alignment.Center)
        )

        Text(
            text = card.kind.label,
            style = cornerTextStyle,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 7.dp, bottom = 5.dp)
                .graphicsLayer { rotationZ = 180f }
        )
    }
}

@Composable
private fun WildColorPickerDialog(
    onPickColor: (Wild8sColor) -> Unit,
    onDismiss: () -> Unit
) {
    val c = AppTheme.colors
    val view = LocalView.current
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(c.surface)
                .border(1.dp, c.line, RoundedCornerShape(22.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = stringResource(R.string.wild8s_pick_color_title),
                style = AppTheme.type.title3,
                color = c.text
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ColorChoiceButton(
                    color = Wild8sColor.RED,
                    onPick = {
                        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onPickColor(it)
                    },
                    modifier = Modifier.weight(1f)
                )
                ColorChoiceButton(
                    color = Wild8sColor.BLUE,
                    onPick = {
                        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onPickColor(it)
                    },
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ColorChoiceButton(
                    color = Wild8sColor.GREEN,
                    onPick = {
                        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onPickColor(it)
                    },
                    modifier = Modifier.weight(1f)
                )
                ColorChoiceButton(
                    color = Wild8sColor.YELLOW,
                    onPick = {
                        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        onPickColor(it)
                    },
                    modifier = Modifier.weight(1f)
                )
            }
            AppTextButton(
                text = stringResource(R.string.wild8s_cancel),
                onClick = onDismiss
            )
        }
    }
}

@Composable
private fun ColorChoiceButton(
    color: Wild8sColor,
    onPick: (Wild8sColor) -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier = modifier
            .height(54.dp)
            .shadow(4.dp, shape)
            .clip(shape)
            .background(
                Brush.verticalGradient(listOf(suitLight(color), colorForCard(color), suitDeep(color)))
            )
            .border(1.5.dp, Color.White.copy(alpha = 0.65f), shape)
            .clickable(role = Role.Button, onClick = { onPick(color) }),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = localizedColorName(color),
            style = AppTheme.type.bodySemi.copy(
                shadow = Shadow(
                    color = Color.Black.copy(alpha = if (color == Wild8sColor.YELLOW) 0.18f else 0.4f),
                    offset = Offset(0f, 1f),
                    blurRadius = 2f
                )
            ),
            color = if (color == Wild8sColor.YELLOW) Color(0xFF18181B) else Color.White
        )
    }
}

@Composable
private fun LobbyPanel(
    transport: GameTransport,
    players: List<String>,
    hostPubkey: String,
    ownerPubkey: String,
    isHost: Boolean,
    isJoined: Boolean,
    canDeal: Boolean,
    busy: Boolean,
    playerName: (String) -> String,
    onJoin: () -> Unit,
    onDeal: () -> Unit
) {
    val c = AppTheme.colors
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "lobby_card") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(c.surface)
                    .border(1.dp, c.line, RoundedCornerShape(20.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = stringResource(R.string.wild8s_lobby_title),
                    style = AppTheme.type.title3,
                    color = c.text
                )
                players.forEach { pk ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Avatar(pubkey = pk, name = playerName(pk), size = 34.dp)
                            Text(
                                text = playerName(pk),
                                style = AppTheme.type.bodySemi,
                                color = c.text
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (pk == ownerPubkey) {
                                Text(
                                    text = stringResource(R.string.wild8s_you_tag),
                                    style = AppTheme.type.micro,
                                    color = c.accent
                                )
                            }
                            if (pk == hostPubkey) {
                                Text(
                                    text = stringResource(R.string.wild8s_host_tag),
                                    style = AppTheme.type.micro,
                                    color = c.muted
                                )
                            }
                        }
                    }
                }
                if (!canDeal) {
                    Text(
                        text = stringResource(R.string.wild8s_lobby_need_more, Wild8sProtocol.MIN_PLAYERS),
                        style = AppTheme.type.caption,
                        color = c.muted
                    )
                    if (isHost) {
                        val hintRes = when (transport) {
                            GameTransport.DIRECT_MESSAGE -> R.string.play_waiting_dm_hint
                            GameTransport.NEARBY_BLE -> R.string.play_waiting_ble_hint
                            GameTransport.CIRCLE -> R.string.play_waiting_circle_hint
                        }
                        Text(
                            text = stringResource(hintRes),
                            style = AppTheme.type.caption,
                            color = c.muted
                        )
                    }
                }
            }
        }
        item(key = "lobby_cta") {
            when {
                !isJoined -> PrimaryButton(
                    text = stringResource(R.string.wild8s_join_button),
                    onClick = onJoin,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                )
                isHost -> PrimaryButton(
                    text = stringResource(R.string.wild8s_deal_button),
                    onClick = onDeal,
                    enabled = canDeal && !busy,
                    modifier = Modifier.fillMaxWidth()
                )
                else -> SecondaryButton(
                    text = stringResource(R.string.wild8s_waiting_host_deal),
                    onClick = {},
                    enabled = false,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun TerminalSummary(
    title: String,
    onBack: () -> Unit,
    recordLine: String? = null
) {
    val c = AppTheme.colors
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = title, style = AppTheme.type.title2, color = c.text)
        if (!recordLine.isNullOrBlank()) {
            Spacer(Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(c.surface)
                    .border(1.dp, c.line, RoundedCornerShape(999.dp))
                    .padding(horizontal = 14.dp, vertical = 7.dp)
            ) {
                Text(
                    text = recordLine,
                    style = AppTheme.type.smallBold,
                    color = c.accent,
                    textAlign = TextAlign.Center
                )
            }
        }
        Spacer(Modifier.height(18.dp))
        PrimaryButton(
            text = stringResource(R.string.wild8s_back_to_play),
            onClick = onBack,
            modifier = Modifier.fillMaxWidth()
        )
    }
}
