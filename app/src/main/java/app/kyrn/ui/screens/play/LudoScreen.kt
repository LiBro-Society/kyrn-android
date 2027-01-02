package app.kyrn.ui.screens.play

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas as AndroidCanvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path as AndroidPath
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameTransport
import app.kyrn.play.core.PlayStatsSnapshot
import app.kyrn.play.ludo.LudoAutoAction
import app.kyrn.play.ludo.LudoAutoPlanner
import app.kyrn.play.ludo.LudoBot
import app.kyrn.play.ludo.LudoBotMatch
import app.kyrn.play.ludo.LudoColor
import app.kyrn.play.ludo.LudoEngine
import app.kyrn.play.ludo.LudoProtocol
import app.kyrn.play.ludo.LudoRollPhase
import app.kyrn.play.ludo.LudoRules
import app.kyrn.play.ludo.LudoState
import app.kyrn.shell.AppTheme
import app.kyrn.ui.kit.BackButton
import app.kyrn.ui.kit.PrimaryButton
import app.kyrn.ui.kit.SecondaryButton
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

private val LUDO_RED = Color(0xFFD93838)
private val LUDO_RED_LIGHT = Color(0xFFF35F5F)
private val LUDO_RED_DARK = Color(0xFF8C1C1C)
private val LUDO_RED_SOFT = Color(0xFFFCE6E6)

private val LUDO_GREEN = Color(0xFF1F9D4C)
private val LUDO_GREEN_LIGHT = Color(0xFF44C771)
private val LUDO_GREEN_DARK = Color(0xFF115E2D)
private val LUDO_GREEN_SOFT = Color(0xFFE2F5E8)

private val LUDO_YELLOW = Color(0xFFE0A30A)
private val LUDO_YELLOW_LIGHT = Color(0xFFFFD24A)
private val LUDO_YELLOW_DARK = Color(0xFF8E6200)
private val LUDO_YELLOW_SOFT = Color(0xFFFFF5D4)

private val LUDO_BLUE = Color(0xFF1F6FE0)
private val LUDO_BLUE_LIGHT = Color(0xFF52A0FF)
private val LUDO_BLUE_DARK = Color(0xFF113F89)
private val LUDO_BLUE_SOFT = Color(0xFFE2EEFC)

private val LUDO_WOOD_HIGHLIGHT = Color(0xFF8A5434)
private val LUDO_WOOD_MID = Color(0xFF5A321D)
private val LUDO_WOOD_DARK = Color(0xFF331B0E)
private val LUDO_WOOD_BEVEL_LIGHT = Color(0xFFB87F53)
private val LUDO_WOOD_BEVEL_DARK = Color(0xFF1E0F07)
private val LUDO_BRASS_LIGHT = Color(0xFFF5D87A)
private val LUDO_BRASS_DARK = Color(0xFF8F6516)

private val LUDO_BOARD_IVORY = Color(0xFFFCFBF5)
private val LUDO_BOARD_PARCHMENT = Color(0xFFEAE3D1)
private val LUDO_TILE_LIGHT = Color(0xFFFFFFFF)
private val LUDO_TILE_WARM = Color(0xFFF4EFE1)
private val LUDO_SAFE_TILE_LIGHT = Color(0xFFFCF7E4)
private val LUDO_SAFE_TILE_WARM = Color(0xFFECE2C2)
private val LUDO_GRID_LINE = Color(0xFFCDC5B2)

private val LUDO_GOLD_LIGHT = Color(0xFFFCE282)
private val LUDO_GOLD_MID = Color(0xFFD6A026)
private val LUDO_GOLD_DARK = Color(0xFF8D6310)

private const val LUDO_FRAME_FRACTION = 0.048f

private const val MAX_BOARD_TEX_PX = 1024
private const val MIN_BOARD_TEX_PX = 256

private fun LudoColor.primaryColor(): Color = when (this) {
    LudoColor.RED -> LUDO_RED
    LudoColor.GREEN -> LUDO_GREEN
    LudoColor.YELLOW -> LUDO_YELLOW
    LudoColor.BLUE -> LUDO_BLUE
}

private fun LudoColor.lightColor(): Color = when (this) {
    LudoColor.RED -> LUDO_RED_LIGHT
    LudoColor.GREEN -> LUDO_GREEN_LIGHT
    LudoColor.YELLOW -> LUDO_YELLOW_LIGHT
    LudoColor.BLUE -> LUDO_BLUE_LIGHT
}

private fun LudoColor.darkColor(): Color = when (this) {
    LudoColor.RED -> LUDO_RED_DARK
    LudoColor.GREEN -> LUDO_GREEN_DARK
    LudoColor.YELLOW -> LUDO_YELLOW_DARK
    LudoColor.BLUE -> LUDO_BLUE_DARK
}

private fun LudoColor.softColor(): Color = when (this) {
    LudoColor.RED -> LUDO_RED_SOFT
    LudoColor.GREEN -> LUDO_GREEN_SOFT
    LudoColor.YELLOW -> LUDO_YELLOW_SOFT
    LudoColor.BLUE -> LUDO_BLUE_SOFT
}

private enum class LudoHaptic {
    TAP,
    HOME,
    CAPTURE,
    WIN,
    LOSS
}

private fun performLudoHaptic(view: View, kind: LudoHaptic) {
    val constant = when (kind) {
        LudoHaptic.TAP -> HapticFeedbackConstants.KEYBOARD_TAP
        LudoHaptic.HOME -> HapticFeedbackConstants.CLOCK_TICK
        LudoHaptic.CAPTURE -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        LudoHaptic.WIN -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        LudoHaptic.LOSS -> HapticFeedbackConstants.LONG_PRESS
    }
    view.performHapticFeedback(constant)
}

private val TRACK_CELLS: List<Pair<Int, Int>> = listOf(
    13 to 6, 12 to 6, 11 to 6, 10 to 6, 9 to 6,
    8 to 5, 8 to 4, 8 to 3, 8 to 2, 8 to 1, 8 to 0,
    7 to 0, 6 to 0,
    6 to 1, 6 to 2, 6 to 3, 6 to 4, 6 to 5,
    5 to 6, 4 to 6, 3 to 6, 2 to 6, 1 to 6, 0 to 6,
    0 to 7, 0 to 8,
    1 to 8, 2 to 8, 3 to 8, 4 to 8, 5 to 8,
    6 to 9, 6 to 10, 6 to 11, 6 to 12, 6 to 13, 6 to 14,
    7 to 14, 8 to 14,
    8 to 13, 8 to 12, 8 to 11, 8 to 10, 8 to 9,
    9 to 8, 10 to 8, 11 to 8, 12 to 8, 13 to 8, 14 to 8,
    14 to 7, 14 to 6
)

private fun homeStretchCell(color: LudoColor, stepIndex: Int): Pair<Int, Int> {
    val s = stepIndex.coerceIn(0, LudoProtocol.HOME_STRETCH_LENGTH - 1)
    return when (color) {
        LudoColor.RED -> (13 - s) to 7
        LudoColor.GREEN -> 7 to (1 + s)
        LudoColor.YELLOW -> (1 + s) to 7
        LudoColor.BLUE -> 7 to (13 - s)
    }
}

private fun yardCenter(color: LudoColor, tokenIndex: Int): Offset {
    val (baseRow, baseCol) = when (color) {
        LudoColor.RED -> 9f to 0f
        LudoColor.GREEN -> 0f to 0f
        LudoColor.YELLOW -> 0f to 9f
        LudoColor.BLUE -> 9f to 9f
    }
    val dx = if (tokenIndex % 2 == 0) 2.0f else 4.0f
    val dy = if (tokenIndex < 2) 2.0f else 4.0f
    return Offset(baseCol + dx, baseRow + dy)
}

private fun finishCenter(color: LudoColor, tokenIndex: Int): Offset {
    val spread = (tokenIndex - 1.5f) * 0.28f
    return when (color) {
        LudoColor.RED -> Offset(7.5f + spread, 8.45f)
        LudoColor.GREEN -> Offset(6.55f, 7.5f + spread)
        LudoColor.YELLOW -> Offset(7.5f + spread, 6.55f)
        LudoColor.BLUE -> Offset(8.45f, 7.5f + spread)
    }
}

private fun tokenCellCenter(color: LudoColor, tokenIndex: Int, progress: Int): Offset = when {
    progress <= LudoProtocol.PROGRESS_YARD -> yardCenter(color, tokenIndex)
    progress in LudoProtocol.PROGRESS_TRACK_START..LudoProtocol.PROGRESS_TRACK_END -> {
        val abs = LudoProtocol.absoluteSquare(color, progress) ?: 0
        val (r, c) = TRACK_CELLS[abs]
        Offset(c + 0.5f, r + 0.5f)
    }
    progress in (LudoProtocol.PROGRESS_TRACK_END + 1) until LudoProtocol.PROGRESS_HOME -> {
        val (r, c) = homeStretchCell(color, progress - (LudoProtocol.PROGRESS_TRACK_END + 1))
        Offset(c + 0.5f, r + 0.5f)
    }
    else -> finishCenter(color, tokenIndex)
}

private data class TokenHop(
    val seat: Int,
    val token: Int,
    val fromProgress: Int,
    val toProgress: Int
)

private data class LandingRipple(
    val cellX: Float,
    val cellY: Float,
    val color: LudoColor,
    val isCapture: Boolean
)

@Composable
fun LudoScreen(
    isBotMode: Boolean,
    session: GameSession?,
    ownerPubkey: String,
    playerName: (String) -> String,
    busy: Boolean,
    onJoin: () -> Unit,
    onStartMatch: () -> Unit,
    onCommitDice: () -> Unit,
    onRevealDice: () -> Unit,
    onMoveToken: (Int) -> Unit,
    onPass: () -> Unit,
    onLeave: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    stats: PlayStatsSnapshot = PlayStatsSnapshot.EMPTY,
    onBotMatchFinished: (matchKey: String, didWin: Boolean) -> Unit = { _, _ -> },
    onRematch: (() -> Unit)? = null
) {
    val c = AppTheme.colors
    val view = LocalView.current
    val normOwner = remember(ownerPubkey) { ownerPubkey.trim().lowercase() }

    val botSessionToken = remember { System.currentTimeMillis() }
    var botGameId by remember { mutableIntStateOf(0) }
    var botPlayerCount by remember { mutableIntStateOf(LudoBot.DEFAULT_PLAYERS) }
    var botMatch by remember(isBotMode) { mutableStateOf(LudoBot.newMatch(botPlayerCount)) }
    var confirmLeave by remember(session?.sessionId) { mutableStateOf(false) }

    LaunchedEffect(isBotMode, botGameId, botMatch.isOver, botMatch.winnerSeat) {
        if (isBotMode && botMatch.isOver && botMatch.winnerSeat != null) {
            onBotMatchFinished("${botSessionToken}_$botGameId", botMatch.winnerSeat == LudoBot.HUMAN_SEAT)
        }
    }

    LaunchedEffect(isBotMode, botMatch) {
        if (!isBotMode || botMatch.isOver) return@LaunchedEffect
        if (botMatch.isHumanTurn) {
            if (botMatch.pendingDice != null && botMatch.legalMoves.isEmpty()) {
                delay(750L)
                LudoBot.pass(botMatch)?.let { botMatch = it }
            }
        } else {
            delay(if (botMatch.pendingDice == null) 480L else 560L)
            botMatch = LudoBot.stepBot(botMatch)
        }
    }

    val mpAutoAction = remember(isBotMode, session, normOwner) {
        if (isBotMode || session == null) LudoAutoAction.NONE
        else LudoAutoPlanner.plan(session, normOwner)
    }
    var lastAutoAttemptKey by remember(session?.sessionId) { mutableStateOf<String?>(null) }
    val autoAttemptKey = remember(
        session?.sessionId,
        session?.status,
        session?.stateJson,
        session?.commitRound,
        mpAutoAction
    ) {
        if (isBotMode || session == null || mpAutoAction == LudoAutoAction.NONE) {
            null
        } else {
            val cr = session.commitRound
            "${session.sessionId}:${cr?.roundSeq}:${cr?.commitments?.size}:${cr?.reveals?.size}:${session.stateJson?.hashCode()}:$mpAutoAction"
        }
    }
    LaunchedEffect(autoAttemptKey, busy) {
        val key = autoAttemptKey ?: return@LaunchedEffect
        if (busy || lastAutoAttemptKey == key) return@LaunchedEffect
        lastAutoAttemptKey = key
        when (mpAutoAction) {
            LudoAutoAction.COMMIT -> onCommitDice()
            LudoAutoAction.REVEAL -> onRevealDice()
            LudoAutoAction.PASS -> {
                delay(700L)
                onPass()
            }
            LudoAutoAction.NONE -> Unit
        }
    }

    val mpState = remember(session?.stateJson, session?.players) {
        if (session != null && session.status != GameSessionStatus.LOBBY) {
            LudoEngine.stateForSession(session)
        } else {
            null
        }
    }

    val tableSeatCount = if (isBotMode) {
        botPlayerCount
    } else {
        mpState?.seats?.size ?: session?.players?.size ?: 0
    }

    val headerSubtitle = when {
        isBotMode -> stringResource(R.string.ludo_mode_bot)
        session == null -> ""
        session.transport == GameTransport.NEARBY_BLE -> stringResource(R.string.play_transport_nearby)
        session.transport == GameTransport.DIRECT_MESSAGE -> stringResource(R.string.play_transport_dm)
        else -> stringResource(R.string.play_transport_circle)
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
            Column(Modifier.weight(1f).padding(start = 4.dp, end = 6.dp)) {
                Text(
                    text = stringResource(R.string.ludo_title),
                    style = AppTheme.type.title2,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (headerSubtitle.isNotEmpty()) {
                    Text(
                        text = headerSubtitle,
                        style = AppTheme.type.micro,
                        color = c.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (isBotMode || session != null) {
                PlayLiveH2HPill(
                    game = GameKind.LUDO,
                    isBotMode = isBotMode,
                    session = session,
                    ownerPubkey = normOwner,
                    stats = stats,
                    forceGroup = !isBotMode && tableSeatCount > 2,
                    modifier = Modifier.padding(end = if (isBotMode) 6.dp else 8.dp)
                )
            }
            if (isBotMode) {
                var pendingPlayerCount by remember { mutableStateOf<Int?>(null) }
                val midGame = botMatch.state.winnerPubkey == null &&
                    botMatch.state.tokens.any { row -> row.any { it >= LudoProtocol.PROGRESS_TRACK_START } }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.padding(end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    for (count in LudoBot.MIN_PLAYERS..LudoBot.MAX_PLAYERS) {
                        val selected = botPlayerCount == count
                        val confirming = pendingPlayerCount == count
                        Box(
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .widthIn(min = 34.dp)
                                .clickable(role = Role.Button) {
                                    if (count == botPlayerCount && !confirming) return@clickable
                                    if (midGame && !confirming) {
                                        pendingPlayerCount = count
                                    } else {
                                        pendingPlayerCount = null
                                        botPlayerCount = count
                                        botGameId++
                                        botMatch = LudoBot.newMatch(count)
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
                                    .padding(horizontal = 7.dp, vertical = 5.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = if (confirming) "${count}P?" else stringResource(R.string.ludo_players_chip, count),
                                    style = AppTheme.type.micro,
                                    color = if (selected || confirming) c.bg else c.text
                                )
                            }
                        }
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))

        if (!isBotMode && session == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                PrimaryButton(
                    text = stringResource(R.string.ludo_back_to_play),
                    onClick = onBack
                )
            }
            return@Column
        }

        if (!isBotMode && session != null && session.status == GameSessionStatus.LOBBY) {
            LudoLobbyView(
                session = session,
                ownerPubkey = normOwner,
                playerName = playerName,
                busy = busy,
                confirmLeave = confirmLeave,
                onJoin = onJoin,
                onStartMatch = onStartMatch,
                onLeave = {
                    if (confirmLeave) {
                        confirmLeave = false
                        onLeave()
                    } else {
                        confirmLeave = true
                    }
                }
            )
            return@Column
        }

        if (!isBotMode && session != null && session.status == GameSessionStatus.ABANDONED) {
            Column(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = stringResource(R.string.ludo_game_closed),
                    style = AppTheme.type.title2,
                    color = c.text
                )
                Spacer(Modifier.height(16.dp))
                PrimaryButton(
                    text = stringResource(R.string.ludo_back_to_play),
                    onClick = onBack
                )
            }
            return@Column
        }

        val boardState: LudoState = if (isBotMode) {
            botMatch.state
        } else {
            val s = session!!
            val raw = mpState ?: LudoState.initial(s.players)
            val activeSeats = s.players.map { raw.seats.indexOf(it) }.filter { it >= 0 }.toSet()
            LudoRules.withInertSeats(raw, activeSeats)
        }

        val activeSeat: Int = if (isBotMode) {
            botMatch.turnSeat
        } else {
            val s = session!!
            val activePk = s.players.getOrNull(s.turnIndex)
            boardState.seats.indexOf(activePk).coerceAtLeast(0)
        }

        val localSeat: Int = if (isBotMode) {
            LudoBot.HUMAN_SEAT
        } else {
            boardState.seats.indexOf(normOwner)
        }

        val isOver = boardState.winnerPubkey != null ||
            (!isBotMode && session?.status?.isTerminal == true)

        val mpRollPhase = if (!isBotMode && session != null) LudoAutoPlanner.rollPhase(session) else LudoRollPhase.READY
        val mpDice = if (!isBotMode && session != null) LudoEngine.currentDice(session) else null

        val displayedDice: Int? = if (isBotMode) {
            botMatch.pendingDice ?: boardState.lastDice
        } else {
            mpDice ?: boardState.lastDice
        }

        val isRolling: Boolean = if (isBotMode) {
            false
        } else {
            mpRollPhase == LudoRollPhase.COMMITTING || mpRollPhase == LudoRollPhase.REVEALING
        }

        val canTapRoll: Boolean = if (isBotMode) {
            botMatch.isHumanTurn && botMatch.pendingDice == null
        } else {
            session != null && !busy && LudoAutoPlanner.canRoll(session, normOwner)
        }

        val legalMovesForLocal: List<Int> = when {
            isOver -> emptyList()
            isBotMode -> if (botMatch.isHumanTurn) botMatch.legalMoves else emptyList()
            else -> {
                if (localSeat >= 0 && localSeat == activeSeat && mpDice != null && !busy) {
                    LudoRules.legalTokenMoves(boardState, localSeat, mpDice)
                } else {
                    emptyList()
                }
            }
        }

        val isForfeit = if (isBotMode) {
            botMatch.lastForfeit || (botMatch.pendingDice != null && LudoRules.isForfeitRoll(boardState, botMatch.pendingDice!!))
        } else {
            mpDice != null && LudoRules.isForfeitRoll(boardState, mpDice)
        }

        val noMovesNow = if (isBotMode) {
            botMatch.pendingDice != null && botMatch.legalMoves.isEmpty()
        } else {
            mpDice != null && localSeat == activeSeat && legalMovesForLocal.isEmpty()
        }

        val seatLabel: (Int) -> String = { seat ->
            if (isBotMode) {
                if (seat == LudoBot.HUMAN_SEAT) {
                    view.context.getString(R.string.ludo_you_tag)
                } else {
                    view.context.getString(R.string.ludo_bot_name, seat)
                }
            } else {
                val pk = boardState.seats.getOrNull(seat).orEmpty()
                if (pk == normOwner) view.context.getString(R.string.ludo_you_tag) else playerName(pk)
            }
        }

        var previousTokens by remember(isBotMode, session?.sessionId, botPlayerCount, botGameId) {
            mutableStateOf(boardState.tokens)
        }
        var activeHops by remember(isBotMode, session?.sessionId, botPlayerCount, botGameId) {
            mutableStateOf<List<TokenHop>>(emptyList())
        }
        var landingRipples by remember(isBotMode, session?.sessionId, botPlayerCount, botGameId) {
            mutableStateOf<List<LandingRipple>>(emptyList())
        }
        val hopAnim = remember { Animatable(1f) }
        val rippleAnim = remember { Animatable(1f) }
        var wasOver by remember(isBotMode, session?.sessionId, botPlayerCount, botGameId) {
            mutableStateOf(isOver)
        }

        LaunchedEffect(isOver, boardState.winnerPubkey) {
            if (isOver && !wasOver) {
                val winnerIdx = boardState.winnerPubkey?.let { boardState.seats.indexOf(it) } ?: -1
                if (winnerIdx >= 0) {
                    performLudoHaptic(
                        view,
                        if (winnerIdx == localSeat) LudoHaptic.WIN else LudoHaptic.LOSS
                    )
                }
            }
            wasOver = isOver
        }

        LaunchedEffect(boardState.tokens) {
            val prev = previousTokens
            val next = boardState.tokens
            previousTokens = next
            if (prev.size == next.size && prev != next) {
                val hops = ArrayList<TokenHop>()
                var hadCapture = false
                var hadHome = false
                for (s in next.indices) {
                    val pRow = prev.getOrNull(s) ?: continue
                    val nRow = next[s]
                    if (pRow.size != nRow.size) continue
                    for (t in nRow.indices) {
                        val from = pRow[t]
                        val to = nRow[t]
                        if (from != to) {
                            hops.add(TokenHop(s, t, from, to))
                            if (to == LudoProtocol.PROGRESS_YARD && from >= LudoProtocol.PROGRESS_TRACK_START) {
                                hadCapture = true
                            }
                            if (to == LudoProtocol.PROGRESS_HOME && from < LudoProtocol.PROGRESS_HOME) {
                                hadHome = true
                            }
                        }
                    }
                }
                if (hops.isNotEmpty()) {
                    try {
                        if (hadCapture) {
                            performLudoHaptic(view, LudoHaptic.CAPTURE)
                        } else if (hadHome) {
                            performLudoHaptic(view, LudoHaptic.HOME)
                        }
                        landingRipples = emptyList()
                        activeHops = hops
                        hopAnim.snapTo(0f)
                        val maxSteps = hops.maxOf { h ->
                            if (h.toProgress > h.fromProgress && h.fromProgress >= 0) {
                                (h.toProgress - h.fromProgress).coerceAtMost(6)
                            } else {
                                2
                            }
                        }
                        val durationMs = if (hadCapture) {
                            (340 + maxSteps * 45).coerceIn(380, 560)
                        } else {
                            (180 + maxSteps * 55).coerceIn(220, 480)
                        }
                        hopAnim.animateTo(
                            targetValue = 1f,
                            animationSpec = tween(
                                durationMillis = durationMs,
                                easing = FastOutSlowInEasing
                            )
                        )
                        activeHops = emptyList()

                        val ripples = ArrayList<LandingRipple>(hops.size)
                        for (h in hops) {
                            val hColor = boardState.colorOf(h.seat) ?: continue
                            val dst = tokenCellCenter(hColor, h.token, h.toProgress)
                            val isCap = h.toProgress == LudoProtocol.PROGRESS_YARD &&
                                h.fromProgress >= LudoProtocol.PROGRESS_TRACK_START
                            ripples.add(LandingRipple(dst.x, dst.y, hColor, isCap))
                        }
                        if (ripples.isNotEmpty()) {
                            landingRipples = ripples
                            rippleAnim.snapTo(0f)
                            rippleAnim.animateTo(
                                targetValue = 1f,
                                animationSpec = tween(
                                    durationMillis = if (hadCapture) 420 else 360,
                                    easing = FastOutSlowInEasing
                                )
                            )
                        }
                    } finally {
                        activeHops = emptyList()
                        landingRipples = emptyList()
                    }
                }
            }
        }

        val statusText: String = when {
            isOver -> {
                val winnerIdx = boardState.winnerPubkey?.let { boardState.seats.indexOf(it) } ?: -1
                val wonByOpponentResign = winnerIdx < 0 &&
                    !isBotMode &&
                    session?.status == GameSessionStatus.COMPLETED &&
                    normOwner in session.players
                when {
                    wonByOpponentResign -> stringResource(R.string.ludo_you_win)
                    winnerIdx < 0 -> stringResource(R.string.ludo_game_finished)
                    winnerIdx == localSeat -> stringResource(R.string.ludo_you_win)
                    else -> stringResource(R.string.ludo_player_wins, seatLabel(winnerIdx))
                }
            }
            isRolling -> stringResource(R.string.ludo_rolling)
            isForfeit -> stringResource(R.string.ludo_triple_six)
            noMovesNow -> stringResource(R.string.ludo_no_moves)
            canTapRoll -> stringResource(R.string.ludo_your_turn_roll)
            legalMovesForLocal.isNotEmpty() -> stringResource(R.string.ludo_your_turn_move)
            isBotMode -> stringResource(R.string.ludo_thinking, seatLabel(activeSeat))
            else -> stringResource(R.string.ludo_turn_other, seatLabel(activeSeat))
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LudoScoreStrip(
                state = boardState,
                activeSeat = activeSeat,
                isOver = isOver,
                seatLabel = seatLabel
            )

            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = true),
                contentAlignment = Alignment.Center
            ) {
                val boardSide = minOf(maxWidth, maxHeight)
                LudoBoardCanvas(
                    state = boardState,
                    localSeat = localSeat,
                    legalTokens = legalMovesForLocal,
                    activeHops = activeHops,
                    hopFraction = hopAnim.value,
                    landingRipples = landingRipples,
                    rippleFraction = rippleAnim.value,
                    onTapToken = { tokenIdx ->
                        performLudoHaptic(view, LudoHaptic.TAP)
                        if (isBotMode) {
                            LudoBot.humanMove(botMatch, tokenIdx)?.let { botMatch = it }
                        } else {
                            onMoveToken(tokenIdx)
                        }
                    },
                    modifier = Modifier
                        .size(boardSide)
                        .clip(RoundedCornerShape(18.dp))
                        .border(1.dp, LUDO_WOOD_BEVEL_DARK.copy(alpha = 0.65f), RoundedCornerShape(18.dp))
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(c.surface)
                    .border(1.dp, c.line, RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val dieRollTrigger: Long = if (isBotMode) {
                    botMatch.rollNonce
                } else if (mpDice != null) {
                    (boardState.rollSeq + 1L) * 10L + mpDice
                } else {
                    0L
                }
                LudoDieView(
                    value = displayedDice,
                    rollTrigger = dieRollTrigger,
                    rolling = isRolling,
                    accentColor = boardState.colorOf(activeSeat)?.primaryColor() ?: c.accent,
                    enabled = canTapRoll,
                    onClick = {
                        if (canTapRoll) {
                            performLudoHaptic(view, LudoHaptic.TAP)
                            if (isBotMode) {
                                botMatch = LudoBot.roll(botMatch)
                            } else {
                                onCommitDice()
                            }
                        }
                    }
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        text = statusText,
                        style = AppTheme.type.bodySemi,
                        color = c.text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!isBotMode && !isOver) {
                        Text(
                            text = stringResource(R.string.ludo_fair_dice_hint),
                            style = AppTheme.type.micro,
                            color = c.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    } else if (isOver) {
                        val otherPlayers = session?.players?.filter { it != normOwner }.orEmpty()
                        val isHeadToHeadTable = !isBotMode && boardState.seats.size <= 2 && otherPlayers.size == 1
                        val recordLine = when {
                            isBotMode -> {
                                val r = stats.vsBot(GameKind.LUDO)
                                if (r.total > 0) stringResource(R.string.play_bot_record_banner, r.wins, r.losses) else null
                            }
                            isHeadToHeadTable -> {
                                val opp = otherPlayers[0]
                                val r = stats.vsPeer(GameKind.LUDO, opp)
                                if (r.total > 0) stringResource(R.string.play_h2h_banner, playerName(opp), r.wins, r.losses) else null
                            }
                            else -> {
                                val r = stats.vsGroup(GameKind.LUDO)
                                if (r.total > 0) stringResource(R.string.play_group_record_banner, r.wins, r.losses) else null
                            }
                        }
                        if (!recordLine.isNullOrBlank()) {
                            Text(
                                text = recordLine,
                                style = AppTheme.type.micro,
                                color = c.accent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                    }
                }
                if (isOver) {
                    if (isBotMode) {
                        PrimaryButton(
                            text = stringResource(R.string.ludo_play_again),
                            onClick = {
                                botGameId++
                                botMatch = LudoBot.newMatch(botPlayerCount)
                            }
                        )
                    } else if (onRematch != null) {
                        PrimaryButton(
                            text = stringResource(R.string.play_rematch),
                            onClick = onRematch
                        )
                    } else {
                        PrimaryButton(
                            text = stringResource(R.string.ludo_back_to_play),
                            onClick = onBack
                        )
                    }
                } else if (canTapRoll) {
                    PrimaryButton(
                        text = stringResource(R.string.ludo_roll_button),
                        onClick = {
                            performLudoHaptic(view, LudoHaptic.TAP)
                            if (isBotMode) {
                                botMatch = LudoBot.roll(botMatch)
                            } else {
                                onCommitDice()
                            }
                        }
                    )
                }
            }

            if (!isBotMode && isOver && onRematch != null) {
                SecondaryButton(
                    text = stringResource(R.string.ludo_back_to_play),
                    onClick = onBack,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (!isBotMode && !isOver) {
                SecondaryButton(
                    text = stringResource(
                        if (confirmLeave) R.string.ludo_leave_confirm else R.string.ludo_leave_button
                    ),
                    onClick = {
                        if (confirmLeave) {
                            confirmLeave = false
                            onLeave()
                        } else {
                            confirmLeave = true
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun LudoScoreStrip(
    state: LudoState,
    activeSeat: Int,
    isOver: Boolean,
    seatLabel: (Int) -> String
) {
    val c = AppTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        for (seat in state.seats.indices) {
            val color = state.colorOf(seat) ?: continue
            val homeCount = state.tokens.getOrNull(seat)?.count { it == LudoProtocol.PROGRESS_HOME } ?: 0
            val isTurn = !isOver && seat == activeSeat
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isTurn) color.primaryColor().copy(alpha = 0.18f) else c.surface)
                    .border(
                        width = if (isTurn) 1.5.dp else 1.dp,
                        color = if (isTurn) color.primaryColor() else c.line,
                        shape = RoundedCornerShape(12.dp)
                    )
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(color.primaryColor())
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        text = seatLabel(seat),
                        style = AppTheme.type.micro,
                        color = c.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = stringResource(R.string.ludo_home_count, homeCount),
                        style = AppTheme.type.micro,
                        color = c.muted,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

private fun argbWithAlpha(argb: Int, alpha: Int): Int =
    ((alpha.coerceIn(0, 255)) shl 24) or (argb and 0x00FFFFFF)

private fun argbLerp(a: Int, b: Int, t: Float): Int {
    val f = t.coerceIn(0f, 1f)
    val aA = (a ushr 24) and 0xFF
    val aR = (a ushr 16) and 0xFF
    val aG = (a ushr 8) and 0xFF
    val aB = a and 0xFF
    val bA = (b ushr 24) and 0xFF
    val bR = (b ushr 16) and 0xFF
    val bG = (b ushr 8) and 0xFF
    val bB = b and 0xFF
    val rA = (aA + (bA - aA) * f).toInt().coerceIn(0, 255)
    val rR = (aR + (bR - aR) * f).toInt().coerceIn(0, 255)
    val rG = (aG + (bG - aG) * f).toInt().coerceIn(0, 255)
    val rB = (aB + (bB - aB) * f).toInt().coerceIn(0, 255)
    return (rA shl 24) or (rR shl 16) or (rG shl 8) or rB
}

@Composable
private fun LudoBoardCanvas(
    state: LudoState,
    localSeat: Int,
    legalTokens: List<Int>,
    activeHops: List<TokenHop>,
    hopFraction: Float,
    landingRipples: List<LandingRipple>,
    rippleFraction: Float,
    onTapToken: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val boardCd = stringResource(R.string.ludo_board_cd)
    val pulse: Float = if (legalTokens.isNotEmpty()) {
        val pulseTransition = rememberInfiniteTransition(label = "ludo_pulse")
        pulseTransition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(800, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "ludo_pulse_val"
        ).value
    } else {
        0f
    }

    val drawCache = remember { LudoBoardDrawCache() }

    BoxWithConstraints(
        modifier = modifier
            .semantics { contentDescription = boardCd }
            .pointerInput(state, localSeat, legalTokens) {
                detectTapGestures { tapOffset ->
                    if (localSeat < 0 || legalTokens.isEmpty()) return@detectTapGestures
                    val framePad = size.width * LUDO_FRAME_FRACTION
                    val cell = (size.width - framePad * 2f) / 15f
                    if (cell <= 0f) return@detectTapGestures
                    val color = state.colorOf(localSeat) ?: return@detectTapGestures
                    val row = state.tokens.getOrNull(localSeat) ?: return@detectTapGestures
                    val cellKeys = IntArray(16) { -1 }
                    val seatCount = min(state.tokens.size, 4)
                    for (s in 0 until seatCount) {
                        val sColor = state.colorOf(s) ?: continue
                        val sRow = state.tokens[s]
                        for (tIdx in 0 until min(sRow.size, 4)) {
                            val p = sRow[tIdx]
                            if (p != LudoProtocol.PROGRESS_YARD && p != LudoProtocol.PROGRESS_HOME) {
                                val cPos = tokenCellCenter(sColor, tIdx, p)
                                cellKeys[s * 4 + tIdx] = (cPos.x.toInt() shl 5) or cPos.y.toInt()
                            }
                        }
                    }
                    var bestToken: Int? = null
                    var bestDist = cell * 1.15f
                    for (t in legalTokens) {
                        val prog = row.getOrNull(t) ?: continue
                        val centerCell = tokenCellCenter(color, t, prog)
                        var cx = centerCell.x
                        var cy = centerCell.y
                        val packed = localSeat * 4 + t
                        val key = cellKeys.getOrNull(packed) ?: -1
                        if (key >= 0) {
                            var groupCnt = 0
                            var groupIdx = 0
                            for (j in 0 until 16) {
                                if (cellKeys[j] == key) {
                                    if (j < packed) groupIdx++
                                    groupCnt++
                                }
                            }
                            if (groupCnt > 1) {
                                val angle = 2.0 * PI * groupIdx / groupCnt
                                cx += (cos(angle) * 0.22).toFloat()
                                cy += (sin(angle) * 0.22).toFloat()
                            }
                        }
                        val px = Offset(framePad + cx * cell, framePad + (cy - 0.30f) * cell)
                        val d = hypot(tapOffset.x - px.x, tapOffset.y - px.y)
                        if (d < bestDist) {
                            bestDist = d
                            bestToken = t
                        }
                    }
                    if (bestToken != null) onTapToken(bestToken)
                }
            }
    ) {
        val rawSide = when {
            constraints.hasBoundedWidth && constraints.hasBoundedHeight ->
                min(constraints.maxWidth, constraints.maxHeight)
            constraints.hasBoundedWidth -> constraints.maxWidth
            constraints.hasBoundedHeight -> constraints.maxHeight
            else -> 720
        }
        val boardTexPx = rawSide.coerceIn(MIN_BOARD_TEX_PX, MAX_BOARD_TEX_PX)
        val boardImage: ImageBitmap = remember(boardTexPx) {
            renderProceduralLudoBoardBitmap(boardTexPx).asImageBitmap()
        }

        Canvas(modifier = Modifier.fillMaxSize()) {
            val wInt = size.width.toInt().coerceAtLeast(1)
            val hInt = size.height.toInt().coerceAtLeast(1)
            drawImage(
                image = boardImage,
                dstOffset = IntOffset.Zero,
                dstSize = IntSize(wInt, hInt),
                filterQuality = FilterQuality.Medium
            )

            val framePad = size.width * LUDO_FRAME_FRACTION
            val cell = (size.width - framePad * 2f) / 15f
            if (cell <= 0f) return@Canvas

            drawIntoCanvas { composeCanvas ->
                drawCache.drawDynamicLayer(
                    canvas = composeCanvas.nativeCanvas,
                    framePad = framePad,
                    cell = cell,
                    state = state,
                    localSeat = localSeat,
                    legalTokens = legalTokens,
                    activeHops = activeHops,
                    hopFraction = hopFraction,
                    landingRipples = landingRipples,
                    rippleFraction = rippleFraction,
                    pulse = pulse
                )
            }
        }
    }
}

private class PawnColorPalette(color: LudoColor) {
    val primaryArgb = color.primaryColor().toArgb()
    val lightArgb = color.lightColor().toArgb()
    val darkArgb = color.darkColor().toArgb()
    val highlightArgb = argbLerp(lightArgb, 0xFFFFFFFF.toInt(), 0.56f)
    val rimBounceArgb = argbLerp(primaryArgb, lightArgb, 0.42f)
    val deepShadowArgb = argbLerp(darkArgb, 0xFF0A0806.toInt(), 0.32f)

    val pedestalSkirtGrad = LinearGradient(
        -100f, 0f, 100f, 0f,
        intArrayOf(primaryArgb, lightArgb, primaryArgb, deepShadowArgb, rimBounceArgb),
        floatArrayOf(0f, 0.22f, 0.50f, 0.84f, 1f),
        Shader.TileMode.CLAMP
    )
    val pedestalTopGrad = RadialGradient(
        -30f, -26f, 130f,
        intArrayOf(highlightArgb, lightArgb, primaryArgb, darkArgb),
        floatArrayOf(0f, 0.30f, 0.70f, 1f),
        Shader.TileMode.CLAMP
    )
    val bodyLatheGrad = LinearGradient(
        -100f, 0f, 100f, 0f,
        intArrayOf(lightArgb, highlightArgb, primaryArgb, deepShadowArgb, rimBounceArgb),
        floatArrayOf(0f, 0.22f, 0.48f, 0.82f, 1f),
        Shader.TileMode.CLAMP
    )
    val collarGrad = LinearGradient(
        -100f, 0f, 100f, 0f,
        intArrayOf(highlightArgb, primaryArgb, deepShadowArgb, lightArgb),
        floatArrayOf(0f, 0.35f, 0.78f, 1f),
        Shader.TileMode.CLAMP
    )
    val headSphereGrad = RadialGradient(
        -34f, -36f, 140f,
        intArrayOf(0xFFFDFDFD.toInt(), highlightArgb, lightArgb, primaryArgb, darkArgb, rimBounceArgb),
        floatArrayOf(0f, 0.14f, 0.34f, 0.64f, 0.90f, 1f),
        Shader.TileMode.CLAMP
    )
    val haloGrad = RadialGradient(
        0f, 0f, 100f,
        intArrayOf(
            argbWithAlpha(lightArgb, 165),
            argbWithAlpha(primaryArgb, 75),
            argbWithAlpha(primaryArgb, 0)
        ),
        floatArrayOf(0f, 0.58f, 1f),
        Shader.TileMode.CLAMP
    )
}

private class LudoBoardDrawCache {
    private val hopIndexByPacked = IntArray(16)
    private val cellKey = IntArray(16)
    private val groupCount = IntArray(16)
    private val groupIndex = IntArray(16)
    private val tokenX = FloatArray(16)
    private val tokenY = FloatArray(16)
    private val tokenLift = FloatArray(16)
    private val tokenCapture = BooleanArray(16)
    private val tokenLegal = BooleanArray(16)
    private val tokenHome = BooleanArray(16)
    private val tokenColorOrd = IntArray(16)
    private val tokenLayer = IntArray(16)
    private val sortOrder = IntArray(16)

    private val stepRippleX = FloatArray(16)
    private val stepRippleY = FloatArray(16)
    private val stepRippleT = FloatArray(16)
    private val stepRippleColor = IntArray(16)
    private var stepRippleCount = 0

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val specPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bodyPath = AndroidPath()
    private val ribbonPath = AndroidPath()
    private val shaderMatrix = Matrix()
    private val tmpRect = RectF()

    private val palettes = Array(LudoColor.entries.size) { PawnColorPalette(LudoColor.entries[it]) }

    private val groundShadowGrad = RadialGradient(
        0f, 0f, 100f,
        intArrayOf(0xFF000000.toInt(), 0xAA000000.toInt(), 0x00000000),
        floatArrayOf(0f, 0.52f, 1f),
        Shader.TileMode.CLAMP
    )
    private val specRibbonGrad = LinearGradient(
        0f, -100f, 0f, 100f,
        intArrayOf(0x00FFFFFF, 0xD8FFFFFF.toInt(), 0x8CFFFFFF.toInt(), 0x00FFFFFF),
        floatArrayOf(0f, 0.20f, 0.72f, 1f),
        Shader.TileMode.CLAMP
    )
    private val specDotGrad = RadialGradient(
        0f, 0f, 100f,
        intArrayOf(0xF5FFFFFF.toInt(), 0x99FFFFFF.toInt(), 0x00FFFFFF),
        floatArrayOf(0f, 0.44f, 1f),
        Shader.TileMode.CLAMP
    )

    init {
        shadowPaint.shader = groundShadowGrad
    }

    fun drawDynamicLayer(
        canvas: AndroidCanvas,
        framePad: Float,
        cell: Float,
        state: LudoState,
        localSeat: Int,
        legalTokens: List<Int>,
        activeHops: List<TokenHop>,
        hopFraction: Float,
        landingRipples: List<LandingRipple>,
        rippleFraction: Float,
        pulse: Float
    ) {
        var legalMask = 0
        for (i in legalTokens.indices) {
            val t = legalTokens[i]
            if (t in 0..3) legalMask = legalMask or (1 shl t)
        }
        for (i in 0 until 16) {
            hopIndexByPacked[i] = -1
            cellKey[i] = -1
            groupCount[i] = 1
            groupIndex[i] = 0
        }
        for (i in activeHops.indices) {
            val h = activeHops[i]
            val p = h.seat * 4 + h.token
            if (p in 0 until 16) hopIndexByPacked[p] = i
        }

        val seatCount = min(state.tokens.size, 4)
        for (s in 0 until seatCount) {
            val color = state.colorOf(s) ?: continue
            val row = state.tokens[s]
            val tokCount = min(row.size, 4)
            for (t in 0 until tokCount) {
                val packed = s * 4 + t
                val prog = row[t]
                if (prog in LudoProtocol.PROGRESS_TRACK_START until LudoProtocol.PROGRESS_HOME &&
                    hopIndexByPacked[packed] < 0
                ) {
                    val pos = tokenCellCenter(color, t, prog)
                    cellKey[packed] = pos.x.toInt() * 16 + pos.y.toInt()
                }
            }
        }
        for (i in 0 until 16) {
            val k = cellKey[i]
            if (k < 0) continue
            var count = 0
            var idxBefore = 0
            for (j in 0 until 16) {
                if (cellKey[j] == k) {
                    if (j < i) idxBefore++
                    count++
                }
            }
            groupCount[i] = count
            groupIndex[i] = idxBefore
        }

        var activeCount = 0
        stepRippleCount = 0
        val hopFracClamped = hopFraction.coerceIn(0f, 1f)

        for (s in 0 until seatCount) {
            val color = state.colorOf(s) ?: continue
            val row = state.tokens[s]
            val tokCount = min(row.size, 4)
            for (t in 0 until tokCount) {
                val packed = s * 4 + t
                val prog = row[t]
                val hopIdx = hopIndexByPacked[packed]
                val isLegal = s == localSeat && ((legalMask and (1 shl t)) != 0)
                val isHop = hopIdx >= 0 && hopFracClamped < 1f
                tokenColorOrd[packed] = color.ordinal
                tokenLegal[packed] = isLegal
                tokenHome[packed] = prog == LudoProtocol.PROGRESS_HOME

                if (isHop) {
                    val hop = activeHops[hopIdx]
                    val isCap = hop.toProgress == LudoProtocol.PROGRESS_YARD &&
                        hop.fromProgress >= LudoProtocol.PROGRESS_TRACK_START
                    tokenCapture[packed] = isCap
                    computeHopInto(color, t, hop, hopFracClamped, packed)
                    tokenLayer[packed] = 2
                } else {
                    tokenCapture[packed] = false
                    tokenLift[packed] = 0f
                    val base = tokenCellCenter(color, t, prog)
                    var cx = base.x
                    var cy = base.y
                    if (cellKey[packed] >= 0 && groupCount[packed] > 1) {
                        val angle = (2.0 * PI * groupIndex[packed] / groupCount[packed])
                        cx += (cos(angle) * 0.22).toFloat()
                        cy += (sin(angle) * 0.22).toFloat()
                    }
                    tokenX[packed] = cx
                    tokenY[packed] = cy
                    tokenLayer[packed] = if (isLegal) 1 else 0
                }
                sortOrder[activeCount++] = packed
            }
        }

        for (i in 1 until activeCount) {
            val key = sortOrder[i]
            val keyLayer = tokenLayer[key]
            val keyY = tokenY[key]
            var j = i - 1
            while (j >= 0) {
                val prev = sortOrder[j]
                val prevLayer = tokenLayer[prev]
                if (prevLayer > keyLayer || (prevLayer == keyLayer && tokenY[prev] > keyY)) {
                    sortOrder[j + 1] = prev
                    j--
                } else {
                    break
                }
            }
            sortOrder[j + 1] = key
        }

        canvas.save()
        canvas.translate(framePad, framePad)

        for (i in 0 until stepRippleCount) {
            val t = stepRippleT[i]
            if (t in 0.01f..0.98f) {
                val rx = stepRippleX[i] * cell
                val ry = stepRippleY[i] * cell
                val inv = 1f - t
                val pal = palettes[stepRippleColor[i]]
                val rad = cell * (0.20f + t * 0.36f)
                strokePaint.color = argbWithAlpha(pal.primaryArgb, (inv * inv * 135f).toInt())
                strokePaint.strokeWidth = max(1.2f, cell * 0.048f * inv)
                canvas.drawCircle(rx, ry, rad, strokePaint)
            }
        }

        if (landingRipples.isNotEmpty() && rippleFraction < 1f) {
            val rt = rippleFraction.coerceIn(0f, 1f)
            for (i in landingRipples.indices) {
                val rip = landingRipples[i]
                val cx = rip.cellX * cell
                val cy = rip.cellY * cell
                val pal = palettes[rip.color.ordinal]
                val boost = if (rip.isCapture) 1.45f else 1.0f

                val inv1 = 1f - rt
                val rad1 = cell * (0.24f + rt * 0.62f * boost)
                strokePaint.color = argbWithAlpha(pal.primaryArgb, (inv1 * inv1 * 210f).toInt())
                strokePaint.strokeWidth = max(1.4f, cell * 0.070f * inv1)
                canvas.drawCircle(cx, cy, rad1, strokePaint)

                strokePaint.color = argbWithAlpha(0xFFFFFFFF.toInt(), (inv1 * inv1 * 150f).toInt())
                strokePaint.strokeWidth = max(0.8f, cell * 0.028f * inv1)
                canvas.drawCircle(cx, cy, rad1 * 0.96f, strokePaint)

                if (rt > 0.16f) {
                    val t2 = ((rt - 0.16f) / 0.84f).coerceIn(0f, 1f)
                    val inv2 = 1f - t2
                    val rad2 = cell * (0.18f + t2 * 0.50f * boost)
                    strokePaint.color = argbWithAlpha(pal.lightArgb, (inv2 * inv2 * 165f).toInt())
                    strokePaint.strokeWidth = max(1.1f, cell * 0.050f * inv2)
                    canvas.drawCircle(cx, cy, rad2, strokePaint)
                }
            }
        }

        for (idx in 0 until activeCount) {
            val packed = sortOrder[idx]
            val pal = palettes[tokenColorOrd[packed]]
            val isLegal = tokenLegal[packed]
            val isCap = tokenCapture[packed]
            val isHome = tokenHome[packed]
            val lift01 = tokenLift[packed]
            val isHopping = tokenLayer[packed] == 2

            val hopLiftPx = if (isCap) lift01 * cell * 0.96f else lift01 * cell * 0.44f
            val bobPx = if (isLegal && !isHopping) pulse * cell * 0.095f else 0f
            val effectiveLift01 = (lift01 + if (isLegal && !isHopping) pulse * 0.20f else 0f).coerceIn(0f, 1.25f)
            val baseRadius = if (isHome) cell * 0.24f else cell * 0.35f
            val scaleBoost = 1f + if (isCap) lift01 * 0.24f else lift01 * 0.14f

            drawSculpted3DPawn(
                canvas = canvas,
                pal = pal,
                groundX = tokenX[packed] * cell,
                groundY = tokenY[packed] * cell,
                liftPx = hopLiftPx + bobPx,
                lift01 = effectiveLift01,
                r = baseRadius * scaleBoost,
                cell = cell,
                isLegal = isLegal,
                pulse = pulse
            )
        }

        canvas.restore()
    }

    private fun computeHopInto(
        color: LudoColor,
        tokenIndex: Int,
        hop: TokenHop,
        f: Float,
        packed: Int
    ) {
        if (hop.fromProgress >= LudoProtocol.PROGRESS_TRACK_START &&
            hop.toProgress > hop.fromProgress &&
            hop.toProgress <= LudoProtocol.PROGRESS_HOME
        ) {
            val totalSteps = (hop.toProgress - hop.fromProgress).coerceAtLeast(1)
            val scaled = f * totalSteps
            val stepIdx = scaled.toInt().coerceIn(0, totalSteps - 1)
            val localT = (scaled - stepIdx).coerceIn(0f, 1f)
            val a = tokenCellCenter(color, tokenIndex, hop.fromProgress + stepIdx)
            val b = tokenCellCenter(color, tokenIndex, hop.fromProgress + stepIdx + 1)
            tokenX[packed] = a.x + (b.x - a.x) * localT
            tokenY[packed] = a.y + (b.y - a.y) * localT
            tokenLift[packed] = 4f * localT * (1f - localT)
            if (stepIdx > 0 && stepRippleCount < 16) {
                stepRippleX[stepRippleCount] = a.x
                stepRippleY[stepRippleCount] = a.y
                stepRippleT[stepRippleCount] = localT
                stepRippleColor[stepRippleCount] = color.ordinal
                stepRippleCount++
            }
        } else {
            val a = tokenCellCenter(color, tokenIndex, hop.fromProgress)
            val b = tokenCellCenter(color, tokenIndex, hop.toProgress)
            tokenX[packed] = a.x + (b.x - a.x) * f
            tokenY[packed] = a.y + (b.y - a.y) * f
            tokenLift[packed] = 4f * f * (1f - f)
        }
    }

    private fun drawSculpted3DPawn(
        canvas: AndroidCanvas,
        pal: PawnColorPalette,
        groundX: Float,
        groundY: Float,
        liftPx: Float,
        lift01: Float,
        r: Float,
        cell: Float,
        isLegal: Boolean,
        pulse: Float
    ) {
        if (isLegal) {
            val haloR = r * (1.46f + 0.30f * pulse)
            shaderMatrix.reset()
            shaderMatrix.setScale(haloR / 100f, haloR / 100f)
            shaderMatrix.postTranslate(groundX, groundY)
            pal.haloGrad.setLocalMatrix(shaderMatrix)
            haloPaint.shader = pal.haloGrad
            haloPaint.alpha = (180 + (70 * pulse).toInt()).coerceIn(0, 255)
            canvas.drawCircle(groundX, groundY, haloR, haloPaint)

            val outerR = r * (1.20f + 0.14f * pulse)
            strokePaint.color = argbWithAlpha(0xFFFFFFFF.toInt(), (185 + (68 * pulse).toInt()).coerceIn(0, 255))
            strokePaint.strokeWidth = max(2.0f, cell * 0.062f)
            canvas.drawCircle(groundX, groundY, outerR, strokePaint)

            val innerR = r * (1.06f + 0.05f * pulse)
            strokePaint.color = argbWithAlpha(pal.lightArgb, (165 + (75 * pulse).toInt()).coerceIn(0, 255))
            strokePaint.strokeWidth = max(1.2f, cell * 0.036f)
            canvas.drawCircle(groundX, groundY, innerR, strokePaint)
        }

        val shX = groundX + cell * (0.045f + lift01 * 0.14f)
        val shY = groundY + r * 0.16f + cell * (0.05f + lift01 * 0.20f)
        val shRx = r * (1.14f + lift01 * 0.34f)
        val shRy = r * (0.64f + lift01 * 0.24f)
        val shAlpha = ((0.44f - lift01 * 0.25f).coerceIn(0.11f, 0.44f) * 255f).toInt()
        shaderMatrix.reset()
        shaderMatrix.setScale(shRx / 100f, shRy / 100f)
        shaderMatrix.postTranslate(shX, shY)
        groundShadowGrad.setLocalMatrix(shaderMatrix)
        shadowPaint.alpha = shAlpha
        tmpRect.set(shX - shRx, shY - shRy, shX + shRx, shY + shRy)
        canvas.drawOval(tmpRect, shadowPaint)

        if (lift01 < 0.35f) {
            val aoFactor = 1f - lift01 / 0.35f
            val aoRx = r * 1.00f
            val aoRy = r * 0.54f
            val aoY = groundY + r * 0.12f
            shaderMatrix.reset()
            shaderMatrix.setScale(aoRx / 100f, aoRy / 100f)
            shaderMatrix.postTranslate(groundX, aoY)
            groundShadowGrad.setLocalMatrix(shaderMatrix)
            shadowPaint.alpha = (aoFactor * 110f).toInt()
            tmpRect.set(groundX - aoRx, aoY - aoRy, groundX + aoRx, aoY + aoRy)
            canvas.drawOval(tmpRect, shadowPaint)
        }

        val bx = groundX
        val by = groundY - liftPx
        val pedY = by + r * 0.04f
        val pedRx = r * 0.98f
        val pedRy = r * 0.50f
        val skirtH = r * 0.22f

        bodyPath.reset()
        tmpRect.set(bx - pedRx, pedY + skirtH - pedRy, bx + pedRx, pedY + skirtH + pedRy)
        bodyPath.addArc(tmpRect, 0f, 180f)
        bodyPath.lineTo(bx - pedRx, pedY)
        tmpRect.set(bx - pedRx, pedY - pedRy, bx + pedRx, pedY + pedRy)
        bodyPath.arcTo(tmpRect, 180f, -180f, false)
        bodyPath.close()

        shaderMatrix.reset()
        shaderMatrix.setScale(pedRx / 100f, 1f)
        shaderMatrix.postTranslate(bx, pedY)
        pal.pedestalSkirtGrad.setLocalMatrix(shaderMatrix)
        fillPaint.shader = pal.pedestalSkirtGrad
        fillPaint.alpha = 255
        canvas.drawPath(bodyPath, fillPaint)

        fillPaint.shader = null
        strokePaint.color = argbWithAlpha(pal.deepShadowArgb, 165)
        strokePaint.strokeWidth = max(0.95f, r * 0.065f)
        canvas.drawPath(bodyPath, strokePaint)

        shaderMatrix.reset()
        shaderMatrix.setScale(pedRx / 100f, pedRy / 100f)
        shaderMatrix.postTranslate(bx, pedY)
        pal.pedestalTopGrad.setLocalMatrix(shaderMatrix)
        fillPaint.shader = pal.pedestalTopGrad
        tmpRect.set(bx - pedRx, pedY - pedRy, bx + pedRx, pedY + pedRy)
        canvas.drawOval(tmpRect, fillPaint)

        fillPaint.shader = null
        strokePaint.color = argbWithAlpha(0xFFFFFFFF.toInt(), 180)
        strokePaint.strokeWidth = max(1.0f, r * 0.085f)
        tmpRect.set(
            bx - pedRx * 0.92f,
            pedY - pedRy * 0.90f,
            bx + pedRx * 0.92f,
            pedY + pedRy * 0.90f
        )
        canvas.drawOval(tmpRect, strokePaint)

        fillPaint.color = argbWithAlpha(pal.deepShadowArgb, 105)
        tmpRect.set(bx - r * 0.66f, pedY - r * 0.28f, bx + r * 0.66f, pedY + r * 0.28f)
        canvas.drawOval(tmpRect, fillPaint)

        val stemBotY = pedY - r * 0.02f
        val stemTopY = by - r * 0.94f
        val botHalfW = r * 0.66f
        val topHalfW = r * 0.37f

        bodyPath.reset()
        bodyPath.moveTo(bx - botHalfW, stemBotY)
        bodyPath.cubicTo(
            bx - r * 0.42f, by - r * 0.26f,
            bx - r * 0.27f, by - r * 0.66f,
            bx - topHalfW, stemTopY
        )
        bodyPath.lineTo(bx + topHalfW, stemTopY)
        bodyPath.cubicTo(
            bx + r * 0.27f, by - r * 0.66f,
            bx + r * 0.42f, by - r * 0.26f,
            bx + botHalfW, stemBotY
        )
        bodyPath.quadTo(bx, stemBotY + r * 0.24f, bx - botHalfW, stemBotY)
        bodyPath.close()

        shaderMatrix.reset()
        shaderMatrix.setScale(botHalfW / 100f, 1f)
        shaderMatrix.postTranslate(bx, by)
        pal.bodyLatheGrad.setLocalMatrix(shaderMatrix)
        fillPaint.shader = pal.bodyLatheGrad
        fillPaint.alpha = 255
        canvas.drawPath(bodyPath, fillPaint)

        ribbonPath.reset()
        ribbonPath.moveTo(bx - r * 0.26f, stemTopY + r * 0.06f)
        ribbonPath.cubicTo(
            bx - r * 0.19f, by - r * 0.64f,
            bx - r * 0.30f, by - r * 0.28f,
            bx - r * 0.46f, stemBotY - r * 0.02f
        )
        ribbonPath.lineTo(bx - r * 0.30f, stemBotY + r * 0.04f)
        ribbonPath.cubicTo(
            bx - r * 0.17f, by - r * 0.26f,
            bx - r * 0.10f, by - r * 0.64f,
            bx - r * 0.15f, stemTopY + r * 0.08f
        )
        ribbonPath.close()

        val ribMidY = (stemTopY + stemBotY) * 0.5f
        val ribHalfH = max(2f, (stemBotY - stemTopY) * 0.5f)
        shaderMatrix.reset()
        shaderMatrix.setScale(1f, ribHalfH / 100f)
        shaderMatrix.postTranslate(bx, ribMidY)
        specRibbonGrad.setLocalMatrix(shaderMatrix)
        specPaint.shader = specRibbonGrad
        specPaint.alpha = 215
        canvas.drawPath(ribbonPath, specPaint)

        fillPaint.shader = null
        strokePaint.color = argbWithAlpha(pal.deepShadowArgb, 130)
        strokePaint.strokeWidth = max(0.85f, r * 0.055f)
        canvas.drawPath(bodyPath, strokePaint)

        val colRx = r * 0.45f
        val colRy = r * 0.16f
        shaderMatrix.reset()
        shaderMatrix.setScale(colRx / 100f, 1f)
        shaderMatrix.postTranslate(bx, stemTopY)
        pal.collarGrad.setLocalMatrix(shaderMatrix)
        fillPaint.shader = pal.collarGrad
        tmpRect.set(bx - colRx, stemTopY - colRy, bx + colRx, stemTopY + colRy)
        canvas.drawOval(tmpRect, fillPaint)

        fillPaint.shader = null
        strokePaint.color = argbWithAlpha(0xFFFFFFFF.toInt(), 135)
        strokePaint.strokeWidth = max(0.8f, r * 0.05f)
        canvas.drawArc(tmpRect, 195f, 145f, false, strokePaint)

        val headY = by - r * 1.24f
        val headR = r * 0.56f

        fillPaint.color = argbWithAlpha(pal.deepShadowArgb, 115)
        tmpRect.set(bx - headR * 0.66f, stemTopY - r * 0.09f, bx + headR * 0.66f, stemTopY + r * 0.12f)
        canvas.drawOval(tmpRect, fillPaint)

        shaderMatrix.reset()
        shaderMatrix.setScale(headR / 100f, headR / 100f)
        shaderMatrix.postTranslate(bx, headY)
        pal.headSphereGrad.setLocalMatrix(shaderMatrix)
        fillPaint.shader = pal.headSphereGrad
        fillPaint.alpha = 255
        canvas.drawCircle(bx, headY, headR, fillPaint)

        fillPaint.shader = null
        fillPaint.color = argbWithAlpha(pal.lightArgb, 68)
        canvas.drawCircle(bx + headR * 0.18f, headY + headR * 0.22f, headR * 0.48f, fillPaint)

        val dotX = bx - headR * 0.28f
        val dotY = headY - headR * 0.30f
        val dotRx = headR * 0.27f
        val dotRy = headR * 0.16f
        canvas.save()
        canvas.rotate(-34f, dotX, dotY)
        shaderMatrix.reset()
        shaderMatrix.setScale(dotRx / 100f, dotRy / 100f)
        shaderMatrix.postTranslate(dotX, dotY)
        specDotGrad.setLocalMatrix(shaderMatrix)
        specPaint.shader = specDotGrad
        specPaint.alpha = 245
        tmpRect.set(dotX - dotRx, dotY - dotRy, dotX + dotRx, dotY + dotRy)
        canvas.drawOval(tmpRect, specPaint)
        canvas.restore()

        strokePaint.color = argbWithAlpha(0xFFFFFFFF.toInt(), 150)
        strokePaint.strokeWidth = max(0.9f, headR * 0.095f)
        tmpRect.set(
            bx - headR * 0.88f,
            headY - headR * 0.88f,
            bx + headR * 0.88f,
            headY + headR * 0.88f
        )
        canvas.drawArc(tmpRect, 195f, 75f, false, strokePaint)

        strokePaint.color = argbWithAlpha(pal.deepShadowArgb, 145)
        strokePaint.strokeWidth = max(0.85f, r * 0.055f)
        canvas.drawCircle(bx, headY, headR, strokePaint)
    }
}

private fun tileHash01(ix: Int, iy: Int, period: Int, seed: Int): Float {
    val wx = ((ix % period) + period) % period
    val wy = ((iy % period) + period) % period
    var h = (wx * 374761393) xor (wy * 668265263) xor (seed * 1442695041)
    h = (h xor (h ushr 13)) * 1274126177
    h = h xor (h ushr 16)
    return (h and 0x7FFF) / 32767f
}

private fun tileableValueNoise(x: Float, y: Float, period: Int, seed: Int): Float {
    val x0 = kotlin.math.floor(x.toDouble()).toInt()
    val y0 = kotlin.math.floor(y.toDouble()).toInt()
    val fx = x - x0
    val fy = y - y0
    val u = fx * fx * (3f - 2f * fx)
    val v = fy * fy * (3f - 2f * fy)
    val n00 = tileHash01(x0, y0, period, seed)
    val n10 = tileHash01(x0 + 1, y0, period, seed)
    val n01 = tileHash01(x0, y0 + 1, period, seed)
    val n11 = tileHash01(x0 + 1, y0 + 1, period, seed)
    val nx0 = n00 + (n10 - n00) * u
    val nx1 = n01 + (n11 - n01) * u
    return nx0 + (nx1 - nx0) * v
}

private fun createWoodGrainTile(tileSize: Int = 192): Bitmap {
    val pixels = IntArray(tileSize * tileSize)
    val darkWood = LUDO_WOOD_DARK.toArgb()
    val midWood = LUDO_WOOD_MID.toArgb()
    val hiWood = LUDO_WOOD_HIGHLIGHT.toArgb()
    val inv = 1f / tileSize

    for (y in 0 until tileSize) {
        val ny = y * inv
        for (x in 0 until tileSize) {
            val nx = x * inv
            val warp = tileableValueNoise(nx * 4f, ny * 8f, 8, 11) * 1.9f +
                tileableValueNoise(nx * 8f, ny * 16f, 16, 23) * 0.65f
            val ringPhase = (ny * 14f + warp + sin((nx * 2.0 * PI)).toFloat() * 0.45f) * PI.toFloat()
            val ring = 0.5f + 0.5f * sin(ringPhase.toDouble()).toFloat()
            val pores = tileableValueNoise(nx * 16f, ny * 48f, 48, 37)
            val grainT = (ring * 0.72f + abs(ring - 0.5f) * 0.14f + pores * 0.22f).coerceIn(0f, 1f)
            val base = if (grainT < 0.52f) {
                argbLerp(darkWood, midWood, grainT / 0.52f)
            } else {
                argbLerp(midWood, hiWood, (grainT - 0.52f) / 0.48f)
            }
            val poreDark = if (pores < 0.16f) 0.14f else 0f
            pixels[y * tileSize + x] = argbLerp(base, 0xFF1A0D06.toInt(), poreDark)
        }
    }
    val bmp = Bitmap.createBitmap(tileSize, tileSize, Bitmap.Config.ARGB_8888)
    bmp.setPixels(pixels, 0, tileSize, 0, 0, tileSize, tileSize)
    return bmp
}

private fun createLinenWeaveTile(tileSize: Int = 128): Bitmap {
    val pixels = IntArray(tileSize * tileSize)
    val ivory = LUDO_BOARD_IVORY.toArgb()
    val parchment = LUDO_BOARD_PARCHMENT.toArgb()
    val inv = 1f / tileSize

    for (y in 0 until tileSize) {
        val ny = y * inv
        val weftThread = 0.5f + 0.5f * sin(y * PI * 0.5).toFloat()
        val yBand = (y / 2) and 1
        for (x in 0 until tileSize) {
            val nx = x * inv
            val warpThread = 0.5f + 0.5f * sin(x * PI * 0.5).toFloat()
            val xBand = (x / 2) and 1
            val over = if ((xBand xor yBand) == 0) warpThread else weftThread
            val slubH = tileableValueNoise(nx * 8f, ny * 32f, 32, 53)
            val slubV = tileableValueNoise(nx * 32f, ny * 8f, 32, 71)
            val macro = tileableValueNoise(nx * 6f, ny * 6f, 6, 89)
            val weave = (over * 0.34f + slubH * 0.22f + slubV * 0.22f + macro * 0.22f).coerceIn(0f, 1f)
            pixels[y * tileSize + x] = argbLerp(parchment, ivory, 0.36f + weave * 0.62f)
        }
    }
    val bmp = Bitmap.createBitmap(tileSize, tileSize, Bitmap.Config.ARGB_8888)
    bmp.setPixels(pixels, 0, tileSize, 0, 0, tileSize, tileSize)
    return bmp
}

private fun renderProceduralLudoBoardBitmap(px: Int): Bitmap {
    val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
    val canvas = AndroidCanvas(bmp)
    val w = px.toFloat()
    val framePad = w * LUDO_FRAME_FRACTION
    val boardSide = w - framePad * 2f
    val cell = boardSide / 15f
    val outerCorner = w * 0.048f
    val innerCorner = cell * 0.22f

    val woodTile = createWoodGrainTile(192)
    val linenTile = createLinenWeaveTile(128)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val path = AndroidPath()
    val rect = RectF()
    val shaderMatrix = Matrix()

    drawProceduralWoodFrame(
        canvas = canvas,
        w = w,
        framePad = framePad,
        boardSide = boardSide,
        outerCorner = outerCorner,
        innerCorner = innerCorner,
        woodTile = woodTile,
        paint = paint,
        path = path,
        rect = rect,
        matrix = shaderMatrix
    )

    val boardPath = AndroidPath().apply {
        rect.set(framePad, framePad, framePad + boardSide, framePad + boardSide)
        addRoundRect(rect, innerCorner, innerCorner, AndroidPath.Direction.CW)
    }
    canvas.save()
    canvas.clipPath(boardPath)
    canvas.translate(framePad, framePad)

    val linenShader = BitmapShader(linenTile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    paint.style = Paint.Style.FILL
    paint.shader = linenShader
    paint.alpha = 255
    canvas.drawRect(0f, 0f, boardSide, boardSide, paint)

    paint.shader = RadialGradient(
        boardSide * 0.44f, boardSide * 0.36f, boardSide * 0.88f,
        intArrayOf(
            argbWithAlpha(LUDO_BOARD_IVORY.toArgb(), 105),
            argbWithAlpha(LUDO_BOARD_PARCHMENT.toArgb(), 78)
        ),
        null,
        Shader.TileMode.CLAMP
    )
    canvas.drawRect(0f, 0f, boardSide, boardSide, paint)

    drawProceduralYard(canvas, LudoColor.GREEN, 0f, 0f, cell, linenShader, paint, rect)
    drawProceduralYard(canvas, LudoColor.YELLOW, 9f, 0f, cell, linenShader, paint, rect)
    drawProceduralYard(canvas, LudoColor.RED, 0f, 9f, cell, linenShader, paint, rect)
    drawProceduralYard(canvas, LudoColor.BLUE, 9f, 9f, cell, linenShader, paint, rect)

    val tileLightArgb = argbWithAlpha(LUDO_TILE_LIGHT.toArgb(), 175)
    val tileWarmArgb = argbWithAlpha(LUDO_TILE_WARM.toArgb(), 155)
    val safeLightArgb = argbWithAlpha(LUDO_SAFE_TILE_LIGHT.toArgb(), 210)
    val safeWarmArgb = argbWithAlpha(LUDO_SAFE_TILE_WARM.toArgb(), 195)

    for (idx in TRACK_CELLS.indices) {
        val (r, c) = TRACK_CELLS[idx]
        val x = c * cell
        val y = r * cell
        val startColor = when (idx) {
            LudoColor.RED.startOffset -> LudoColor.RED
            LudoColor.GREEN.startOffset -> LudoColor.GREEN
            LudoColor.YELLOW.startOffset -> LudoColor.YELLOW
            LudoColor.BLUE.startOffset -> LudoColor.BLUE
            else -> null
        }
        val isMidStar = startColor == null && LudoProtocol.isSafeSquare(idx)

        when {
            startColor != null -> {
                paint.style = Paint.Style.FILL
                paint.shader = LinearGradient(
                    x, y, x + cell, y + cell,
                    intArrayOf(
                        startColor.lightColor().toArgb(),
                        startColor.primaryColor().toArgb(),
                        startColor.darkColor().toArgb()
                    ),
                    floatArrayOf(0f, 0.52f, 1f),
                    Shader.TileMode.CLAMP
                )
                paint.alpha = 255
                canvas.drawRect(x, y, x + cell, y + cell, paint)

                paint.shader = linenShader
                paint.alpha = 26
                canvas.drawRect(x, y, x + cell, y + cell, paint)
                paint.alpha = 255

                drawProceduralTileBevel(canvas, x, y, cell, isColored = true, paint = paint)

                val chevronAngle = when (startColor) {
                    LudoColor.RED -> -90f
                    LudoColor.GREEN -> 0f
                    LudoColor.YELLOW -> 90f
                    LudoColor.BLUE -> 180f
                }
                drawProceduralChevron(
                    canvas = canvas,
                    path = path,
                    paint = paint,
                    cx = x + cell * 0.5f,
                    cy = y + cell * 0.5f,
                    radius = cell * 0.27f,
                    angleDeg = chevronAngle,
                    colorArgb = 0xFFFFFFFF.toInt(),
                    shadow = true
                )
                paint.shader = null
                paint.style = Paint.Style.FILL
                paint.color = 0x45000000
                canvas.drawCircle(x + cell * 0.82f, y + cell * 0.21f, cell * 0.088f, paint)
                paint.color = LUDO_GOLD_LIGHT.toArgb()
                canvas.drawCircle(x + cell * 0.81f, y + cell * 0.19f, cell * 0.068f, paint)
            }
            isMidStar -> {
                paint.style = Paint.Style.FILL
                paint.shader = LinearGradient(
                    x, y, x + cell, y + cell,
                    safeLightArgb, safeWarmArgb,
                    Shader.TileMode.CLAMP
                )
                paint.alpha = 255
                canvas.drawRect(x, y, x + cell, y + cell, paint)
                drawProceduralTileBevel(canvas, x, y, cell, isColored = false, paint = paint)
                drawGildedSafeStarMedallion(
                    canvas = canvas,
                    path = path,
                    paint = paint,
                    cx = x + cell * 0.5f,
                    cy = y + cell * 0.5f,
                    cell = cell
                )
            }
            else -> {
                paint.style = Paint.Style.FILL
                paint.shader = LinearGradient(
                    x, y, x + cell, y + cell,
                    tileLightArgb, tileWarmArgb,
                    Shader.TileMode.CLAMP
                )
                paint.alpha = 255
                canvas.drawRect(x, y, x + cell, y + cell, paint)
                drawProceduralTileBevel(canvas, x, y, cell, isColored = false, paint = paint)

                val entryTurn: Pair<LudoColor, Float>? = when (idx) {
                    50 -> LudoColor.RED to -90f
                    11 -> LudoColor.GREEN to 0f
                    24 -> LudoColor.YELLOW to 90f
                    37 -> LudoColor.BLUE to 180f
                    else -> null
                }
                if (entryTurn != null) {
                    drawProceduralChevron(
                        canvas = canvas,
                        path = path,
                        paint = paint,
                        cx = x + cell * 0.5f,
                        cy = y + cell * 0.5f,
                        radius = cell * 0.23f,
                        angleDeg = entryTurn.second,
                        colorArgb = argbWithAlpha(entryTurn.first.primaryColor().toArgb(), 218),
                        shadow = false
                    )
                }
            }
        }
    }

    for (color in LudoColor.entries) {
        val lightA = color.lightColor().toArgb()
        val primA = color.primaryColor().toArgb()
        val darkA = color.darkColor().toArgb()
        for (s in 0 until LudoProtocol.HOME_STRETCH_LENGTH) {
            val (r, c) = homeStretchCell(color, s)
            val x = c * cell
            val y = r * cell
            val stepT = s / (LudoProtocol.HOME_STRETCH_LENGTH - 1f)
            val startTone = argbLerp(lightA, primA, stepT * 0.52f)
            val endTone = argbLerp(primA, darkA, 0.22f + stepT * 0.36f)
            paint.style = Paint.Style.FILL
            paint.shader = LinearGradient(x, y, x + cell, y + cell, startTone, endTone, Shader.TileMode.CLAMP)
            paint.alpha = 255
            canvas.drawRect(x, y, x + cell, y + cell, paint)

            paint.shader = linenShader
            paint.alpha = 24
            canvas.drawRect(x, y, x + cell, y + cell, paint)
            paint.alpha = 255

            drawProceduralTileBevel(canvas, x, y, cell, isColored = true, paint = paint)

            val cx = x + cell * 0.5f
            val cy = y + cell * 0.5f
            val dotR = cell * (0.088f + stepT * 0.025f)
            paint.shader = null
            paint.style = Paint.Style.FILL
            paint.color = 0x33000000
            canvas.drawCircle(cx + cell * 0.015f, cy + cell * 0.02f, dotR * 1.15f, paint)
            paint.color = argbLerp(0xCCFFFFFF.toInt(), LUDO_GOLD_LIGHT.toArgb(), stepT * 0.65f)
            canvas.drawCircle(cx, cy, dotR, paint)
        }
    }

    drawProceduralCenterHome(canvas, path, paint, cell, linenShader)

    paint.style = Paint.Style.FILL
    paint.alpha = 255
    paint.shader = LinearGradient(0f, 0f, 0f, cell * 0.62f, 0x52000000, 0x00000000, Shader.TileMode.CLAMP)
    canvas.drawRect(0f, 0f, boardSide, cell * 0.62f, paint)
    paint.shader = LinearGradient(0f, 0f, cell * 0.56f, 0f, 0x45000000, 0x00000000, Shader.TileMode.CLAMP)
    canvas.drawRect(0f, 0f, cell * 0.56f, boardSide, paint)
    paint.shader = LinearGradient(0f, boardSide - cell * 0.42f, 0f, boardSide, 0x00000000, 0x26000000, Shader.TileMode.CLAMP)
    canvas.drawRect(0f, boardSide - cell * 0.42f, boardSide, boardSide, paint)
    paint.shader = LinearGradient(boardSide - cell * 0.42f, 0f, boardSide, 0f, 0x00000000, 0x26000000, Shader.TileMode.CLAMP)
    canvas.drawRect(boardSide - cell * 0.42f, 0f, boardSide, boardSide, paint)

    canvas.restore()

    paint.shader = null
    woodTile.recycle()
    linenTile.recycle()
    return bmp
}

private fun drawProceduralWoodFrame(
    canvas: AndroidCanvas,
    w: Float,
    framePad: Float,
    boardSide: Float,
    outerCorner: Float,
    innerCorner: Float,
    woodTile: Bitmap,
    paint: Paint,
    path: AndroidPath,
    rect: RectF,
    matrix: Matrix
) {
    val frameClip = AndroidPath().apply {
        rect.set(0f, 0f, w, w)
        addRoundRect(rect, outerCorner, outerCorner, AndroidPath.Direction.CW)
    }
    canvas.save()
    canvas.clipPath(frameClip)

    val horizWood = BitmapShader(woodTile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    val vertWood = BitmapShader(woodTile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    matrix.reset()
    matrix.setRotate(90f)
    vertWood.setLocalMatrix(matrix)

    val p1 = framePad
    val p2 = framePad + boardSide

    paint.style = Paint.Style.FILL
    paint.alpha = 255

    path.reset()
    path.moveTo(0f, 0f); path.lineTo(w, 0f); path.lineTo(p2, p1); path.lineTo(p1, p1); path.close()
    paint.shader = horizWood
    canvas.drawPath(path, paint)
    paint.shader = LinearGradient(0f, 0f, 0f, p1, 0x38FFD9B0, 0x22100602, Shader.TileMode.CLAMP)
    canvas.drawPath(path, paint)

    path.reset()
    path.moveTo(p1, p2); path.lineTo(p2, p2); path.lineTo(w, w); path.lineTo(0f, w); path.close()
    paint.shader = horizWood
    canvas.drawPath(path, paint)
    paint.shader = LinearGradient(0f, p2, 0f, w, 0x18FFFFFF, 0x620A0401, Shader.TileMode.CLAMP)
    canvas.drawPath(path, paint)

    path.reset()
    path.moveTo(0f, 0f); path.lineTo(p1, p1); path.lineTo(p1, p2); path.lineTo(0f, w); path.close()
    paint.shader = vertWood
    canvas.drawPath(path, paint)
    paint.shader = LinearGradient(0f, 0f, p1, 0f, 0x2EFFD6A8, 0x24100602, Shader.TileMode.CLAMP)
    canvas.drawPath(path, paint)

    path.reset()
    path.moveTo(p2, p1); path.lineTo(w, 0f); path.lineTo(w, w); path.lineTo(p2, p2); path.close()
    paint.shader = vertWood
    canvas.drawPath(path, paint)
    paint.shader = LinearGradient(p2, 0f, w, 0f, 0x14FFFFFF, 0x580A0401, Shader.TileMode.CLAMP)
    canvas.drawPath(path, paint)

    paint.shader = LinearGradient(
        0f, 0f, w, w,
        intArrayOf(0x36FFF0D8, 0x14FFFFFF, 0x00FFFFFF, 0x2E000000),
        floatArrayOf(0f, 0.24f, 0.56f, 1f),
        Shader.TileMode.CLAMP
    )
    canvas.drawRect(0f, 0f, w, w, paint)

    paint.shader = null
    paint.style = Paint.Style.STROKE
    paint.strokeCap = Paint.Cap.ROUND
    val miterDark = argbWithAlpha(LUDO_WOOD_BEVEL_DARK.toArgb(), 155)
    val miterLight = argbWithAlpha(LUDO_WOOD_BEVEL_LIGHT.toArgb(), 95)
    val strokeBase = max(1.2f, w * 0.0024f)

    paint.color = miterDark; paint.strokeWidth = strokeBase * 1.4f
    canvas.drawLine(0f, 0f, p1, p1, paint)
    canvas.drawLine(w, 0f, p2, p1, paint)
    canvas.drawLine(0f, w, p1, p2, paint)
    canvas.drawLine(w, w, p2, p2, paint)

    paint.color = miterLight; paint.strokeWidth = strokeBase * 0.75f
    canvas.drawLine(1.5f, 0f, p1 + 1.2f, p1, paint)
    canvas.drawLine(w, 1.5f, p2, p1 + 1.2f, paint)
    canvas.drawLine(0f, w - 1.5f, p1, p2 - 1.2f, paint)
    canvas.drawLine(w - 1.5f, w, p2 - 1.2f, p2, paint)

    val bevW = max(2.2f, w * 0.0048f)
    paint.strokeWidth = bevW
    paint.color = argbWithAlpha(LUDO_WOOD_BEVEL_LIGHT.toArgb(), 135)
    canvas.drawLine(outerCorner * 0.4f, bevW * 0.5f, w - outerCorner * 0.4f, bevW * 0.5f, paint)
    canvas.drawLine(bevW * 0.5f, outerCorner * 0.4f, bevW * 0.5f, w - outerCorner * 0.4f, paint)
    paint.color = argbWithAlpha(LUDO_WOOD_BEVEL_DARK.toArgb(), 185)
    canvas.drawLine(outerCorner * 0.4f, w - bevW * 0.5f, w - outerCorner * 0.4f, w - bevW * 0.5f, paint)
    canvas.drawLine(w - bevW * 0.5f, outerCorner * 0.4f, w - bevW * 0.5f, w - outerCorner * 0.4f, paint)

    val inlayPad = framePad * 0.72f
    val inlayR = innerCorner + framePad * 0.28f
    paint.color = argbWithAlpha(LUDO_BRASS_LIGHT.toArgb(), 155)
    paint.strokeWidth = max(1.0f, w * 0.0018f)
    rect.set(inlayPad, inlayPad, w - inlayPad, w - inlayPad)
    canvas.drawRoundRect(rect, inlayR, inlayR, paint)

    val lipInset = framePad - max(1.8f, w * 0.003f)
    paint.color = argbWithAlpha(LUDO_WOOD_BEVEL_DARK.toArgb(), 210)
    paint.strokeWidth = max(3.2f, w * 0.0055f)
    rect.set(lipInset, lipInset, w - lipInset, w - lipInset)
    canvas.drawRoundRect(rect, innerCorner + 2.5f, innerCorner + 2.5f, paint)

    val rivetOff = framePad * 0.46f
    val rivetR = max(2.4f, framePad * 0.145f)
    val rivetCoords = floatArrayOf(
        rivetOff, rivetOff,
        w - rivetOff, rivetOff,
        rivetOff, w - rivetOff,
        w - rivetOff, w - rivetOff
    )
    val brassLightA = LUDO_BRASS_LIGHT.toArgb()
    val brassDarkA = LUDO_BRASS_DARK.toArgb()
    for (i in 0 until 8 step 2) {
        val rx = rivetCoords[i]; val ry = rivetCoords[i + 1]
        paint.style = Paint.Style.FILL
        paint.shader = null
        paint.color = 0x66000000
        canvas.drawCircle(rx + rivetR * 0.18f, ry + rivetR * 0.22f, rivetR * 1.15f, paint)
        paint.shader = RadialGradient(
            rx - rivetR * 0.30f, ry - rivetR * 0.32f, rivetR * 1.55f,
            intArrayOf(0xFFFFF3BE.toInt(), brassLightA, brassDarkA),
            floatArrayOf(0f, 0.42f, 1f),
            Shader.TileMode.CLAMP
        )
        paint.alpha = 255
        canvas.drawCircle(rx, ry, rivetR, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = max(0.75f, rivetR * 0.16f)
        paint.color = argbWithAlpha(brassDarkA, 190)
        canvas.drawCircle(rx, ry, rivetR, paint)
    }

    canvas.restore()
}

private fun drawProceduralTileBevel(
    canvas: AndroidCanvas,
    x: Float,
    y: Float,
    cell: Float,
    isColored: Boolean,
    paint: Paint
) {
    val lineW = max(1.0f, cell * 0.024f)
    paint.shader = null
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = lineW
    paint.color = if (isColored) 0x48FFFFFF else LUDO_GRID_LINE.toArgb()
    canvas.drawRect(x, y, x + cell, y + cell, paint)

    val inset = lineW * 0.95f
    val hiAlpha = if (isColored) 82 else 205
    val loAlpha = if (isColored) 64 else 40
    paint.color = (hiAlpha shl 24) or 0x00FFFFFF
    canvas.drawLine(x + inset, y + inset, x + cell - inset, y + inset, paint)
    canvas.drawLine(x + inset, y + inset, x + inset, y + cell - inset, paint)
    paint.color = loAlpha shl 24
    canvas.drawLine(x + inset, y + cell - inset, x + cell - inset, y + cell - inset, paint)
    canvas.drawLine(x + cell - inset, y + inset, x + cell - inset, y + cell - inset, paint)
}

private fun drawProceduralChevron(
    canvas: AndroidCanvas,
    path: AndroidPath,
    paint: Paint,
    cx: Float,
    cy: Float,
    radius: Float,
    angleDeg: Float,
    colorArgb: Int,
    shadow: Boolean
) {
    canvas.save()
    canvas.rotate(angleDeg, cx, cy)
    paint.shader = null
    paint.style = Paint.Style.STROKE
    paint.strokeCap = Paint.Cap.ROUND
    paint.strokeJoin = Paint.Join.ROUND

    if (shadow) {
        path.reset()
        val sx = cx + radius * 0.07f
        val sy = cy + radius * 0.11f
        path.moveTo(sx - radius * 0.42f, sy - radius * 0.72f)
        path.lineTo(sx + radius * 0.56f, sy)
        path.lineTo(sx - radius * 0.42f, sy + radius * 0.72f)
        paint.color = 0x4A000000
        paint.strokeWidth = radius * 0.42f
        canvas.drawPath(path, paint)
    }

    path.reset()
    path.moveTo(cx - radius * 0.42f, cy - radius * 0.72f)
    path.lineTo(cx + radius * 0.56f, cy)
    path.lineTo(cx - radius * 0.42f, cy + radius * 0.72f)
    paint.color = colorArgb
    paint.strokeWidth = radius * 0.35f
    canvas.drawPath(path, paint)
    canvas.restore()
}

private fun drawGildedSafeStarMedallion(
    canvas: AndroidCanvas,
    path: AndroidPath,
    paint: Paint,
    cx: Float,
    cy: Float,
    cell: Float
) {
    val medR = cell * 0.39f
    val goldLight = LUDO_GOLD_LIGHT.toArgb()
    val goldMid = LUDO_GOLD_MID.toArgb()
    val goldDark = LUDO_GOLD_DARK.toArgb()

    paint.style = Paint.Style.FILL
    paint.shader = RadialGradient(
        cx + medR * 0.18f, cy + medR * 0.18f, medR * 1.2f,
        intArrayOf(0xFFF9F1D8.toInt(), 0xFFE5D5A8.toInt(), 0xFFCDB476.toInt()),
        floatArrayOf(0f, 0.72f, 1f),
        Shader.TileMode.CLAMP
    )
    paint.alpha = 255
    canvas.drawCircle(cx, cy, medR, paint)

    paint.shader = null
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = max(1.0f, cell * 0.032f)
    paint.color = argbWithAlpha(goldDark, 165)
    canvas.drawCircle(cx, cy, medR, paint)
    paint.color = argbWithAlpha(goldLight, 180)
    paint.strokeWidth = max(0.8f, cell * 0.022f)
    canvas.drawCircle(cx, cy, medR * 0.89f, paint)

    val outerR = cell * 0.31f
    val innerR = outerR * 0.44f
    canvas.save()
    canvas.translate(cx, cy)

    path.reset()
    for (i in 0 until 10) {
        val r = if (i % 2 == 0) outerR else innerR
        val angle = -PI / 2.0 + i * PI / 5.0
        val x = (cos(angle) * r).toFloat() + outerR * 0.07f
        val y = (sin(angle) * r).toFloat() + outerR * 0.11f
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    path.close()
    paint.style = Paint.Style.FILL
    paint.color = 0x3D000000
    canvas.drawPath(path, paint)

    path.reset()
    for (i in 0 until 10) {
        val r = if (i % 2 == 0) outerR else innerR
        val angle = -PI / 2.0 + i * PI / 5.0
        val x = (cos(angle) * r).toFloat()
        val y = (sin(angle) * r).toFloat()
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    path.close()
    paint.shader = LinearGradient(
        -outerR, -outerR, outerR, outerR,
        intArrayOf(0xFFFFF2B2.toInt(), goldLight, goldMid, goldDark),
        floatArrayOf(0f, 0.28f, 0.65f, 1f),
        Shader.TileMode.CLAMP
    )
    paint.alpha = 255
    canvas.drawPath(path, paint)
    paint.shader = null
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = max(0.95f, cell * 0.028f)
    paint.strokeJoin = Paint.Join.ROUND
    paint.color = argbWithAlpha(goldDark, 210)
    canvas.drawPath(path, paint)

    path.reset()
    for (i in 0 until 10) {
        val r = (if (i % 2 == 0) outerR else innerR) * 0.50f
        val angle = -PI / 2.0 + i * PI / 5.0
        val x = (cos(angle) * r).toFloat() - outerR * 0.04f
        val y = (sin(angle) * r).toFloat() - outerR * 0.05f
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    path.close()
    paint.style = Paint.Style.FILL
    paint.color = 0x78FFFFFF
    canvas.drawPath(path, paint)
    canvas.restore()
}

private fun drawProceduralYard(
    canvas: AndroidCanvas,
    color: LudoColor,
    startCol: Float,
    startRow: Float,
    cell: Float,
    linenShader: BitmapShader,
    paint: Paint,
    rect: RectF
) {
    val left = startCol * cell
    val top = startRow * cell
    val side = 6f * cell
    val lightA = color.lightColor().toArgb()
    val primA = color.primaryColor().toArgb()
    val darkA = color.darkColor().toArgb()
    val softA = color.softColor().toArgb()

    paint.style = Paint.Style.FILL
    paint.alpha = 255
    paint.shader = LinearGradient(
        left, top, left + side, top + side,
        intArrayOf(lightA, primA, darkA),
        floatArrayOf(0f, 0.50f, 1f),
        Shader.TileMode.CLAMP
    )
    canvas.drawRect(left, top, left + side, top + side, paint)

    paint.shader = linenShader
    paint.alpha = 26
    canvas.drawRect(left, top, left + side, top + side, paint)
    paint.alpha = 255

    val trimPad = cell * 0.24f
    paint.shader = null
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = max(1.1f, cell * 0.032f)
    paint.color = argbWithAlpha(LUDO_GOLD_LIGHT.toArgb(), 135)
    rect.set(left + trimPad, top + trimPad, left + side - trimPad, top + side - trimPad)
    canvas.drawRoundRect(rect, cell * 0.26f, cell * 0.26f, paint)

    paint.strokeWidth = max(1.2f, cell * 0.034f)
    paint.color = 0x42FFFFFF
    canvas.drawRect(left, top, left + side, top + side, paint)

    val pad = cell * 0.80f
    val tLeft = left + pad
    val tTop = top + pad
    val tSide = side - pad * 2f
    val tCorner = cell * 0.48f

    paint.style = Paint.Style.FILL
    paint.color = argbWithAlpha(darkA, 155)
    rect.set(tLeft - cell * 0.045f, tTop - cell * 0.045f, tLeft + tSide + cell * 0.045f, tTop + tSide + cell * 0.045f)
    canvas.drawRoundRect(rect, tCorner + cell * 0.03f, tCorner + cell * 0.03f, paint)

    paint.shader = linenShader
    paint.alpha = 255
    rect.set(tLeft, tTop, tLeft + tSide, tTop + tSide)
    canvas.drawRoundRect(rect, tCorner, tCorner, paint)

    paint.shader = LinearGradient(
        tLeft, tTop, tLeft + tSide, tTop + tSide,
        0xB8FFFFFF.toInt(), 0x50EDE5D2,
        Shader.TileMode.CLAMP
    )
    canvas.drawRoundRect(rect, tCorner, tCorner, paint)

    paint.shader = null
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = max(2.2f, cell * 0.062f)
    paint.color = 0x22000000
    rect.set(tLeft + cell * 0.04f, tTop + cell * 0.04f, tLeft + tSide - cell * 0.04f, tTop + tSide - cell * 0.04f)
    canvas.drawRoundRect(rect, tCorner * 0.92f, tCorner * 0.92f, paint)

    paint.strokeWidth = max(1.2f, cell * 0.035f)
    paint.color = argbWithAlpha(primA, 110)
    rect.set(tLeft, tTop, tLeft + tSide, tTop + tSide)
    canvas.drawRoundRect(rect, tCorner, tCorner, paint)

    val sockR = cell * 0.58f
    for (t in 0 until LudoProtocol.TOKENS_PER_PLAYER) {
        val center = yardCenter(color, t)
        val cx = center.x * cell
        val cy = center.y * cell

        paint.style = Paint.Style.FILL
        paint.shader = null
        paint.color = argbWithAlpha(primA, 58)
        canvas.drawCircle(cx, cy, sockR + cell * 0.065f, paint)

        paint.shader = RadialGradient(
            cx + sockR * 0.24f, cy + sockR * 0.24f, sockR * 1.18f,
            intArrayOf(softA, argbLerp(softA, primA, 0.14f), argbWithAlpha(primA, 92)),
            floatArrayOf(0f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )
        paint.alpha = 255
        canvas.drawCircle(cx, cy, sockR, paint)

        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = max(1.4f, cell * 0.044f)
        paint.color = argbWithAlpha(primA, 175)
        canvas.drawCircle(cx, cy, sockR, paint)

        paint.strokeWidth = max(0.85f, cell * 0.022f)
        paint.color = argbWithAlpha(LUDO_GOLD_MID.toArgb(), 120)
        canvas.drawCircle(cx, cy, sockR * 0.88f, paint)

        paint.strokeWidth = max(1.6f, cell * 0.052f)
        paint.color = argbWithAlpha(darkA, 56)
        rect.set(cx - sockR * 0.86f, cy - sockR * 0.86f, cx + sockR * 0.86f, cy + sockR * 0.86f)
        canvas.drawArc(rect, 185f, 120f, false, paint)
    }
}

private fun drawProceduralCenterHome(
    canvas: AndroidCanvas,
    path: AndroidPath,
    paint: Paint,
    cell: Float,
    linenShader: BitmapShader
) {
    val left = 6f * cell
    val top = 6f * cell
    val right = 9f * cell
    val bottom = 9f * cell
    val cx = 7.5f * cell
    val cy = 7.5f * cell

    fun drawTriangle(x1: Float, y1: Float, x2: Float, y2: Float, color: LudoColor) {
        path.reset()
        path.moveTo(cx, cy)
        path.lineTo(x1, y1)
        path.lineTo(x2, y2)
        path.close()
        val midX = (x1 + x2) * 0.5f
        val midY = (y1 + y2) * 0.5f
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        paint.shader = LinearGradient(
            cx, cy, midX, midY,
            intArrayOf(
                color.lightColor().toArgb(),
                color.primaryColor().toArgb(),
                color.darkColor().toArgb()
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(path, paint)

        paint.shader = linenShader
        paint.alpha = 24
        canvas.drawPath(path, paint)
        paint.alpha = 255

        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeWidth = max(1.6f, cell * 0.048f)
        paint.color = argbWithAlpha(LUDO_GOLD_LIGHT.toArgb(), 220)
        canvas.drawPath(path, paint)
    }

    drawTriangle(left, bottom, right, bottom, LudoColor.RED)
    drawTriangle(left, top, left, bottom, LudoColor.GREEN)
    drawTriangle(left, top, right, top, LudoColor.YELLOW)
    drawTriangle(right, top, right, bottom, LudoColor.BLUE)

    paint.style = Paint.Style.FILL
    paint.shader = RadialGradient(
        cx, cy, cell * 1.48f,
        intArrayOf(0x42FFFFFF, 0x00FFFFFF),
        null,
        Shader.TileMode.CLAMP
    )
    paint.alpha = 255
    canvas.drawRect(left, top, right, bottom, paint)

    paint.shader = null
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = max(1.6f, cell * 0.045f)
    paint.color = argbWithAlpha(LUDO_GOLD_DARK.toArgb(), 190)
    canvas.drawRect(left, top, right, bottom, paint)

    val medR = cell * 0.43f
    val goldLight = LUDO_GOLD_LIGHT.toArgb()
    val goldMid = LUDO_GOLD_MID.toArgb()
    val goldDark = LUDO_GOLD_DARK.toArgb()

    paint.style = Paint.Style.FILL
    paint.color = 0x52000000
    canvas.drawCircle(cx + cell * 0.02f, cy + cell * 0.055f, medR * 1.10f, paint)

    paint.shader = RadialGradient(
        cx - medR * 0.30f, cy - medR * 0.32f, medR * 1.48f,
        intArrayOf(0xFFFFF5C8.toInt(), goldLight, goldMid, goldDark),
        floatArrayOf(0f, 0.28f, 0.68f, 1f),
        Shader.TileMode.CLAMP
    )
    paint.alpha = 255
    canvas.drawCircle(cx, cy, medR, paint)

    paint.shader = null
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = max(1.2f, medR * 0.11f)
    paint.color = argbWithAlpha(goldDark, 210)
    canvas.drawCircle(cx, cy, medR * 0.94f, paint)
    paint.strokeWidth = max(1.0f, medR * 0.08f)
    paint.color = 0xDDFFFFFF.toInt()
    canvas.drawCircle(cx, cy, medR * 0.82f, paint)

    val cw = medR * 0.94f
    val ch = medR * 0.60f
    paint.style = Paint.Style.FILL
    path.reset()
    path.moveTo(cx - cw * 0.52f, cy + ch * 0.48f + cell * 0.02f)
    path.lineTo(cx - cw * 0.58f, cy - ch * 0.24f + cell * 0.02f)
    path.lineTo(cx - cw * 0.24f, cy + ch * 0.04f + cell * 0.02f)
    path.lineTo(cx, cy - ch * 0.52f + cell * 0.02f)
    path.lineTo(cx + cw * 0.24f, cy + ch * 0.04f + cell * 0.02f)
    path.lineTo(cx + cw * 0.58f, cy - ch * 0.24f + cell * 0.02f)
    path.lineTo(cx + cw * 0.52f, cy + ch * 0.48f + cell * 0.02f)
    path.close()
    paint.color = 0x5A5C3C04
    canvas.drawPath(path, paint)

    path.reset()
    path.moveTo(cx - cw * 0.52f, cy + ch * 0.48f)
    path.lineTo(cx - cw * 0.58f, cy - ch * 0.24f)
    path.lineTo(cx - cw * 0.24f, cy + ch * 0.04f)
    path.lineTo(cx, cy - ch * 0.52f)
    path.lineTo(cx + cw * 0.24f, cy + ch * 0.04f)
    path.lineTo(cx + cw * 0.58f, cy - ch * 0.24f)
    path.lineTo(cx + cw * 0.52f, cy + ch * 0.48f)
    path.close()
    paint.color = 0xF7FFFFFF.toInt()
    canvas.drawPath(path, paint)
}

private const val DIE_PIP_REF_R = 100f
private const val DIE_CAM_DIST = 5.8f
private const val DIE_SQRT_HALF = 0.70710678f

private val DIE_VERTS_X = floatArrayOf(-1f, 1f, 1f, -1f, -1f, 1f, 1f, -1f)
private val DIE_VERTS_Y = floatArrayOf(-1f, -1f, 1f, 1f, -1f, -1f, 1f, 1f)
private val DIE_VERTS_Z = floatArrayOf(1f, 1f, 1f, 1f, -1f, -1f, -1f, -1f)

private val DIE_FACE_VALUE = intArrayOf(1, 6, 2, 5, 3, 4)
private val DIE_FACE_VERTS = arrayOf(
    intArrayOf(0, 1, 2, 3),
    intArrayOf(5, 4, 7, 6),
    intArrayOf(3, 2, 6, 7),
    intArrayOf(4, 5, 1, 0),
    intArrayOf(1, 5, 6, 2),
    intArrayOf(4, 0, 3, 7)
)
private val DIE_FACE_NX = floatArrayOf(0f, 0f, 0f, 0f, 1f, -1f)
private val DIE_FACE_NY = floatArrayOf(0f, 0f, 1f, -1f, 0f, 0f)
private val DIE_FACE_NZ = floatArrayOf(1f, -1f, 0f, 0f, 0f, 0f)

private val DIE_FACE_UX = floatArrayOf(1f, -1f, 1f, 1f, 0f, 0f)
private val DIE_FACE_UY = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f)
private val DIE_FACE_UZ = floatArrayOf(0f, 0f, 0f, 0f, -1f, 1f)

private val DIE_FACE_VX = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f)
private val DIE_FACE_VY = floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f)
private val DIE_FACE_VZ = floatArrayOf(0f, 0f, -1f, 1f, 0f, 0f)

private const val DIE_PIP_D = 0.48f
private val DIE_PIP_U = arrayOf(
    FloatArray(0),
    floatArrayOf(0f),
    floatArrayOf(-DIE_PIP_D, DIE_PIP_D),
    floatArrayOf(-DIE_PIP_D, 0f, DIE_PIP_D),
    floatArrayOf(-DIE_PIP_D, DIE_PIP_D, -DIE_PIP_D, DIE_PIP_D),
    floatArrayOf(-DIE_PIP_D, DIE_PIP_D, 0f, -DIE_PIP_D, DIE_PIP_D),
    floatArrayOf(-DIE_PIP_D, DIE_PIP_D, -DIE_PIP_D, DIE_PIP_D, -DIE_PIP_D, DIE_PIP_D)
)
private val DIE_PIP_V = arrayOf(
    FloatArray(0),
    floatArrayOf(0f),
    floatArrayOf(DIE_PIP_D, -DIE_PIP_D),
    floatArrayOf(DIE_PIP_D, 0f, -DIE_PIP_D),
    floatArrayOf(-DIE_PIP_D, -DIE_PIP_D, DIE_PIP_D, DIE_PIP_D),
    floatArrayOf(-DIE_PIP_D, -DIE_PIP_D, 0f, DIE_PIP_D, DIE_PIP_D),
    floatArrayOf(-DIE_PIP_D, -DIE_PIP_D, 0f, 0f, DIE_PIP_D, DIE_PIP_D)
)

private const val DIE_KEY_LX = -0.418f
private const val DIE_KEY_LY = -0.578f
private const val DIE_KEY_LZ = 0.701f
private const val DIE_HALF_X = -0.227f
private const val DIE_HALF_Y = -0.313f
private const val DIE_HALF_Z = 0.922f

private const val DIE_FILL_LX = 0.480f
private const val DIE_FILL_LY = 0.400f
private const val DIE_FILL_LZ = 0.781f

private fun writeFaceRestQuat(face: Int, out: FloatArray) {
    when (face.coerceIn(1, 6)) {
        1 -> { out[0] = 0f; out[1] = 0f; out[2] = 0f; out[3] = 1f }
        2 -> { out[0] = DIE_SQRT_HALF; out[1] = 0f; out[2] = 0f; out[3] = DIE_SQRT_HALF }
        3 -> { out[0] = 0f; out[1] = -DIE_SQRT_HALF; out[2] = 0f; out[3] = DIE_SQRT_HALF }
        4 -> { out[0] = 0f; out[1] = DIE_SQRT_HALF; out[2] = 0f; out[3] = DIE_SQRT_HALF }
        5 -> { out[0] = -DIE_SQRT_HALF; out[1] = 0f; out[2] = 0f; out[3] = DIE_SQRT_HALF }
        else -> { out[0] = 0f; out[1] = 1f; out[2] = 0f; out[3] = 0f }
    }
}

private fun writeAxisAngleQuat(ax: Float, ay: Float, az: Float, angleRad: Float, out: FloatArray) {
    val half = angleRad * 0.5f
    val s = sin(half.toDouble()).toFloat()
    val c = cos(half.toDouble()).toFloat()
    out[0] = ax * s
    out[1] = ay * s
    out[2] = az * s
    out[3] = c
}

private fun quatMulInto(a: FloatArray, b: FloatArray, out: FloatArray) {
    val ax = a[0]; val ay = a[1]; val az = a[2]; val aw = a[3]
    val bx = b[0]; val by = b[1]; val bz = b[2]; val bw = b[3]
    out[0] = aw * bx + ax * bw + ay * bz - az * by
    out[1] = aw * by - ax * bz + ay * bw + az * bx
    out[2] = aw * bz + ax * by - ay * bx + az * bw
    out[3] = aw * bw - ax * bx - ay * by - az * bz
}

private fun quatNormalize(q: FloatArray) {
    val len = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
    if (len > 1e-6f) {
        val inv = 1f / len
        q[0] *= inv; q[1] *= inv; q[2] *= inv; q[3] *= inv
    } else {
        q[0] = 0f; q[1] = 0f; q[2] = 0f; q[3] = 1f
    }
}

private fun quatSlerpInto(a: FloatArray, b: FloatArray, t: Float, out: FloatArray) {
    val f = t.coerceIn(0f, 1f)
    var bx = b[0]; var by = b[1]; var bz = b[2]; var bw = b[3]
    var dot = a[0] * bx + a[1] * by + a[2] * bz + a[3] * bw
    if (dot < 0f) {
        dot = -dot
        bx = -bx; by = -by; bz = -bz; bw = -bw
    }
    if (dot > 0.9995f) {
        out[0] = a[0] + (bx - a[0]) * f
        out[1] = a[1] + (by - a[1]) * f
        out[2] = a[2] + (bz - a[2]) * f
        out[3] = a[3] + (bw - a[3]) * f
        quatNormalize(out)
    } else {
        val theta = acos(dot.coerceIn(-1f, 1f).toDouble()).toFloat()
        val sinTheta = sin(theta.toDouble()).toFloat()
        val w0 = sin(((1f - f) * theta).toDouble()).toFloat() / sinTheta
        val w1 = sin((f * theta).toDouble()).toFloat() / sinTheta
        out[0] = a[0] * w0 + bx * w1
        out[1] = a[1] * w0 + by * w1
        out[2] = a[2] * w0 + bz * w1
        out[3] = a[3] * w0 + bw * w1
        quatNormalize(out)
    }
}

private fun quatToMatrix3(q: FloatArray, m: FloatArray) {
    val x = q[0]; val y = q[1]; val z = q[2]; val w = q[3]
    val xx = x * x; val yy = y * y; val zz = z * z
    val xy = x * y; val xz = x * z; val yz = y * z
    val xw = x * w; val yw = y * w; val zw = z * w
    m[0] = 1f - 2f * (yy + zz); m[1] = 2f * (xy - zw);      m[2] = 2f * (xz + yw)
    m[3] = 2f * (xy + zw);      m[4] = 1f - 2f * (xx + zz); m[5] = 2f * (yz - xw)
    m[6] = 2f * (xz - yw);      m[7] = 2f * (yz + xw);      m[8] = 1f - 2f * (xx + yy)
}

private class LudoDie3DCache(isDarkTheme: Boolean) {
    val vertsX = FloatArray(8)
    val vertsY = FloatArray(8)
    val vertsZ = FloatArray(8)
    val projX = FloatArray(8)
    val projY = FloatArray(8)

    val faceOrder = IntArray(6)
    val faceAvgZ = FloatArray(6)
    val faceLight = FloatArray(6)
    val faceSpec = FloatArray(6)
    val faceNx = FloatArray(6)
    val faceNy = FloatArray(6)
    val faceNz = FloatArray(6)

    val cornerX = FloatArray(4)
    val cornerY = FloatArray(4)
    val insetX = FloatArray(4)
    val insetY = FloatArray(4)

    val rotMat = FloatArray(9)
    val matVals = FloatArray(9)

    val qStart = FloatArray(4)
    val qTarget = FloatArray(4)
    val qCur = FloatArray(4)
    val qTmp1 = FloatArray(4)
    val qTmp2 = FloatArray(4)
    val qExtra = FloatArray(4)
    val qWobble = FloatArray(4)
    val qCam = FloatArray(4)
    val qFinal = FloatArray(4)

    val bevelPath = AndroidPath()
    val facePath = AndroidPath()
    val shaderMatrix = Matrix()
    val pipMatrix = Matrix()
    val tmpRect = RectF()

    val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    val bevelRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    val pipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    val pipCatchlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    val pipCavityRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    val baseIvoryR = if (isDarkTheme) 247f else 253f
    val baseIvoryG = if (isDarkTheme) 242f else 248f
    val baseIvoryB = if (isDarkTheme) 230f else 237f
    val shadowBaseAlpha = if (isDarkTheme) 0.62f else 0.34f
    val catchlightAlpha = if (isDarkTheme) 0.72f else 0.85f

    val shadowGrad = RadialGradient(
        0f, 0f, 100f,
        intArrayOf(0xFF000000.toInt(), 0x99000000.toInt(), 0x00000000),
        floatArrayOf(0f, 0.56f, 1f),
        Shader.TileMode.CLAMP
    )
    val sheenGrad = LinearGradient(
        -100f, -100f, 100f, 100f,
        intArrayOf(0xCCFFFFFF.toInt(), 0x33FFFFFF, 0x00FFFFFF, 0x1A543E24),
        floatArrayOf(0f, 0.34f, 0.68f, 1f),
        Shader.TileMode.CLAMP
    )
    val redPipGrad = RadialGradient(
        26f, 28f, 142f,
        intArrayOf(0xFFEB4A4A.toInt(), 0xFFC71F1F.toInt(), 0xFF6B0909.toInt()),
        floatArrayOf(0f, 0.45f, 1f),
        Shader.TileMode.CLAMP
    )
    val stdPipGrad = RadialGradient(
        26f, 28f, 142f,
        intArrayOf(0xFF424854.toInt(), 0xFF21252D.toInt(), 0xFF090B0E.toInt()),
        floatArrayOf(0f, 0.48f, 1f),
        Shader.TileMode.CLAMP
    )

    init {
        shadowPaint.shader = shadowGrad
        sheenPaint.shader = sheenGrad
        writeAxisAngleQuat(1f, 0f, 0f, 0.22f, qTmp1)
        writeAxisAngleQuat(0f, 1f, 0f, -0.15f, qTmp2)
        quatMulInto(qTmp1, qTmp2, qCam)
        quatNormalize(qCam)
    }

    fun buildRoundedQuad(path: AndroidPath, xs: FloatArray, ys: FloatArray, cornerFrac: Float) {
        path.reset()
        for (i in 0 until 4) {
            val prev = (i + 3) and 3
            val next = (i + 1) and 3
            val px = xs[i]; val py = ys[i]
            val ax = px + (xs[prev] - px) * cornerFrac
            val ay = py + (ys[prev] - py) * cornerFrac
            val bx = px + (xs[next] - px) * cornerFrac
            val by = py + (ys[next] - py) * cornerFrac
            if (i == 0) path.moveTo(ax, ay) else path.lineTo(ax, ay)
            path.quadTo(px, py, bx, by)
        }
        path.close()
    }

    fun litIvoryArgb(shade: Float, spec: Float, darken: Float): Int {
        val k = shade * darken
        val sLift = spec * 46f
        val r = (baseIvoryR * k + sLift).toInt().coerceIn(0, 255)
        val g = (baseIvoryG * k + sLift).toInt().coerceIn(0, 255)
        val b = (baseIvoryB * k + sLift).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    fun draw3DDie(
        canvas: AndroidCanvas,
        w: Float,
        h: Float,
        startFace: Int,
        settledFace: Int,
        tumbleT: Float,
        rolling: Boolean,
        spinPhase: Float,
        spinSeed: Int,
        enabled: Boolean,
        readyPulse: Float,
        accentArgb: Int
    ) {
        val minDim = min(w, h)
        if (minDim <= 1f) return
        val cx = w * 0.5f
        val cy = h * 0.50f

        val bounceH: Float
        val tumbleFactor: Float
        if (rolling) {
            val a1 = spinPhase * (2f * PI.toFloat())
            val a2 = spinPhase * (4f * PI.toFloat())
            val a3 = spinPhase * (2f * PI.toFloat())
            writeAxisAngleQuat(0.84f, 0.36f, 0.40f, a1, qTmp1)
            writeAxisAngleQuat(-0.26f, 0.89f, 0.37f, a2, qTmp2)
            quatMulInto(qTmp1, qTmp2, qExtra)
            writeAxisAngleQuat(0.20f, -0.35f, 0.915f, a3, qTmp1)
            quatMulInto(qExtra, qTmp1, qCur)
            quatNormalize(qCur)
            bounceH = 0.36f + 0.22f * sin((spinPhase * 2.0 * PI)).toFloat()
            tumbleFactor = 1f
        } else if (tumbleT < 1f) {
            val t = tumbleT.coerceIn(0f, 1f)
            val inv = 1f - t
            val angEase = 1f - inv * inv * inv
            writeFaceRestQuat(startFace, qStart)
            writeFaceRestQuat(settledFace, qTarget)
            quatSlerpInto(qStart, qTarget, angEase, qCur)

            val dir1 = if ((spinSeed and 1) == 0) 1f else -1f
            val dir2 = if ((spinSeed and 2) == 0) 1f else -1f
            val rem = 1f - angEase
            val theta1 = dir1 * (4f * PI.toFloat()) * rem
            val theta2 = dir2 * (2f * PI.toFloat()) * rem
            writeAxisAngleQuat(0.841f, 0.362f, 0.402f, theta1, qTmp1)
            writeAxisAngleQuat(-0.262f, 0.890f, 0.373f, theta2, qTmp2)
            quatMulInto(qTmp1, qTmp2, qExtra)
            quatMulInto(qExtra, qCur, qTmp1)

            if (t > 0.72f) {
                val u = (t - 0.72f) / 0.28f
                val rock = sin((u * 2.0 * PI)).toFloat() * (1f - u) * 0.14f
                writeAxisAngleQuat(0.707f, -0.707f, 0f, rock, qWobble)
                quatMulInto(qWobble, qTmp1, qCur)
            } else {
                qCur[0] = qTmp1[0]; qCur[1] = qTmp1[1]; qCur[2] = qTmp1[2]; qCur[3] = qTmp1[3]
            }
            quatNormalize(qCur)

            bounceH = when {
                t < 0.72f -> {
                    val u = t / 0.72f
                    4f * u * (1f - u)
                }
                t < 0.94f -> {
                    val u = (t - 0.72f) / 0.22f
                    0.22f * 4f * u * (1f - u)
                }
                else -> 0f
            }
            tumbleFactor = (1f - t).coerceIn(0f, 1f)
        } else {
            writeFaceRestQuat(settledFace, qCur)
            bounceH = 0f
            tumbleFactor = 0f
        }

        quatMulInto(qCam, qCur, qFinal)
        quatNormalize(qFinal)
        quatToMatrix3(qFinal, rotMat)

        val readyScale = if (enabled && !rolling && tumbleT >= 1f) 1f + readyPulse * 0.032f else 1f
        val airborneScale = 1f - tumbleFactor * 0.05f
        val cubeScale = minDim * 0.278f * readyScale * airborneScale
        val liftPx = bounceH * minDim * 0.115f
        val dieCenterY = cy - liftPx * 0.65f
        val zApproach = bounceH * 0.34f

        if (enabled) {
            val glowAlpha = ((0.30f + 0.32f * readyPulse) * 255f).toInt().coerceIn(0, 255)
            glowPaint.color = argbWithAlpha(accentArgb, glowAlpha)
            glowPaint.strokeWidth = max(2.2f, minDim * 0.052f)
            val pad = minDim * 0.075f
            tmpRect.set(pad, pad, w - pad, h - pad)
            val r = minDim * 0.24f
            canvas.drawRoundRect(tmpRect, r, r, glowPaint)
        }

        val shCx = cx + minDim * (0.025f + bounceH * 0.055f)
        val shCy = cy + minDim * (0.31f + bounceH * 0.055f)
        val shRx = minDim * (0.36f + bounceH * 0.10f)
        val shRy = minDim * (0.125f + bounceH * 0.045f)
        val shAlpha = ((shadowBaseAlpha * (1f - bounceH * 0.52f)).coerceIn(0.10f, 0.72f) * 255f).toInt()
        shaderMatrix.reset()
        shaderMatrix.setScale(shRx / 100f, shRy / 100f)
        shaderMatrix.postTranslate(shCx, shCy)
        shadowGrad.setLocalMatrix(shaderMatrix)
        shadowPaint.alpha = shAlpha
        tmpRect.set(shCx - shRx, shCy - shRy, shCx + shRx, shCy + shRy)
        canvas.drawOval(tmpRect, shadowPaint)

        val m0 = rotMat[0]; val m1 = rotMat[1]; val m2 = rotMat[2]
        val m3 = rotMat[3]; val m4 = rotMat[4]; val m5 = rotMat[5]
        val m6 = rotMat[6]; val m7 = rotMat[7]; val m8 = rotMat[8]
        for (i in 0 until 8) {
            val lx = DIE_VERTS_X[i]; val ly = DIE_VERTS_Y[i]; val lz = DIE_VERTS_Z[i]
            val rx = m0 * lx + m1 * ly + m2 * lz
            val ry = m3 * lx + m4 * ly + m5 * lz
            val rz = m6 * lx + m7 * ly + m8 * lz + zApproach
            vertsX[i] = rx; vertsY[i] = ry; vertsZ[i] = rz
            val persp = DIE_CAM_DIST / (DIE_CAM_DIST - rz)
            projX[i] = cx + rx * cubeScale * persp
            projY[i] = dieCenterY + ry * cubeScale * persp
        }

        var visCount = 0
        for (f in 0 until 6) {
            val fv = DIE_FACE_VERTS[f]
            val i0 = fv[0]; val i1 = fv[1]; val i2 = fv[2]; val i3 = fv[3]
            val cross2d = (projX[i1] - projX[i0]) * (projY[i2] - projY[i0]) -
                (projY[i1] - projY[i0]) * (projX[i2] - projX[i0])
            if (cross2d <= 0.5f) continue

            val lnx = DIE_FACE_NX[f]; val lny = DIE_FACE_NY[f]; val lnz = DIE_FACE_NZ[f]
            val nx = m0 * lnx + m1 * lny + m2 * lnz
            val ny = m3 * lnx + m4 * lny + m5 * lnz
            val nz = m6 * lnx + m7 * lny + m8 * lnz
            faceNx[f] = nx; faceNy[f] = ny; faceNz[f] = nz

            val keyDot = (nx * DIE_KEY_LX + ny * DIE_KEY_LY + nz * DIE_KEY_LZ).coerceAtLeast(0f)
            val fillDot = (nx * DIE_FILL_LX + ny * DIE_FILL_LY + nz * DIE_FILL_LZ).coerceAtLeast(0f)
            val halfDot = (nx * DIE_HALF_X + ny * DIE_HALF_Y + nz * DIE_HALF_Z).coerceAtLeast(0f)
            faceLight[f] = (0.56f + 0.36f * keyDot + 0.14f * fillDot).coerceIn(0.46f, 1.04f)
            faceSpec[f] = halfDot.toDouble().pow(16.0).toFloat()
            faceAvgZ[f] = (vertsZ[i0] + vertsZ[i1] + vertsZ[i2] + vertsZ[i3]) * 0.25f
            faceOrder[visCount++] = f
        }

        for (i in 1 until visCount) {
            val keyFace = faceOrder[i]
            val keyZ = faceAvgZ[keyFace]
            var j = i - 1
            while (j >= 0 && faceAvgZ[faceOrder[j]] > keyZ) {
                faceOrder[j + 1] = faceOrder[j]
                j--
            }
            faceOrder[j + 1] = keyFace
        }

        edgePaint.strokeWidth = max(2.0f, minDim * 0.056f)
        bevelRimPaint.strokeWidth = max(0.85f, minDim * 0.018f)

        for (k in 0 until visCount) {
            val f = faceOrder[k]
            val fv = DIE_FACE_VERTS[f]
            var fcx = 0f; var fcy = 0f
            var minX = Float.POSITIVE_INFINITY; var maxX = Float.NEGATIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
            for (c in 0 until 4) {
                val vx = projX[fv[c]]; val vy = projY[fv[c]]
                cornerX[c] = vx; cornerY[c] = vy
                fcx += vx; fcy += vy
                if (vx < minX) minX = vx
                if (vx > maxX) maxX = vx
                if (vy < minY) minY = vy
                if (vy > maxY) maxY = vy
            }
            fcx *= 0.25f; fcy *= 0.25f

            val shade = faceLight[f]
            val spec = faceSpec[f]

            buildRoundedQuad(bevelPath, cornerX, cornerY, 0.17f)
            val bevelArgb = litIvoryArgb(shade, spec * 0.35f, 0.87f)
            fillPaint.color = bevelArgb
            canvas.drawPath(bevelPath, fillPaint)
            edgePaint.color = bevelArgb
            canvas.drawPath(bevelPath, edgePaint)

            for (c in 0 until 4) {
                insetX[c] = cornerX[c] + (fcx - cornerX[c]) * 0.075f
                insetY[c] = cornerY[c] + (fcy - cornerY[c]) * 0.075f
            }
            buildRoundedQuad(facePath, insetX, insetY, 0.19f)
            fillPaint.color = litIvoryArgb(shade, spec, 1.0f)
            canvas.drawPath(facePath, fillPaint)

            val spanX = max(4f, (maxX - minX) * 0.5f)
            val spanY = max(4f, (maxY - minY) * 0.5f)
            shaderMatrix.reset()
            shaderMatrix.setScale(spanX / 100f, spanY / 100f)
            shaderMatrix.postTranslate(fcx, fcy)
            sheenGrad.setLocalMatrix(shaderMatrix)
            sheenPaint.alpha = ((0.14f + 0.34f * spec + 0.14f * (shade - 0.5f).coerceAtLeast(0f))
                .coerceIn(0.08f, 0.62f) * 255f).toInt()
            canvas.drawPath(facePath, sheenPaint)

            val rimAlpha = ((0.22f + 0.48f * shade.coerceIn(0f, 1f)) * 255f).toInt().coerceIn(28, 195)
            bevelRimPaint.color = (rimAlpha shl 24) or 0x00FFFFFF
            canvas.drawPath(facePath, bevelRimPaint)

            val fNz = faceNz[f]
            if (fNz > 0.05f) {
                val faceVal = DIE_FACE_VALUE[f]
                val pipUs = DIE_PIP_U[faceVal]
                val pipVs = DIE_PIP_V[faceVal]
                val isRuby = faceVal == 1
                val pipR3d = if (isRuby) 0.215f else 0.160f

                val lux = DIE_FACE_UX[f]; val luy = DIE_FACE_UY[f]; val luz = DIE_FACE_UZ[f]
                val lvx = DIE_FACE_VX[f]; val lvy = DIE_FACE_VY[f]; val lvz = DIE_FACE_VZ[f]
                val ux = m0 * lux + m1 * luy + m2 * luz
                val uy = m3 * lux + m4 * luy + m5 * luz
                val uz = m6 * lux + m7 * luy + m8 * luz
                val vx = m0 * lvx + m1 * lvy + m2 * lvz
                val vy = m3 * lvx + m4 * lvy + m5 * lvz
                val vz = m6 * lvx + m7 * lvy + m8 * lvz
                val nx = faceNx[f]; val ny = faceNy[f]; val nz = fNz

                pipPaint.shader = if (isRuby) redPipGrad else stdPipGrad
                pipPaint.alpha = (255f * (0.72f + 0.28f * shade.coerceIn(0f, 1f))).toInt().coerceIn(170, 255)
                val catchAlpha = (catchlightAlpha * fNz.coerceIn(0.2f, 1f) * 255f).toInt().coerceIn(30, 225)
                pipCatchlightPaint.color = (catchAlpha shl 24) or 0x00FFFDF7
                pipCavityRimPaint.color = ((0.34f * fNz.coerceIn(0.2f, 1f) * 255f).toInt() shl 24)
                pipCavityRimPaint.strokeWidth = 14f

                for (p in pipUs.indices) {
                    val pu = pipUs[p]; val pv = pipVs[p]
                    val p3x = nx + pu * ux + pv * vx
                    val p3y = ny + pu * uy + pv * vy
                    val p3z = nz + pu * uz + pv * vz + zApproach
                    val perspC = DIE_CAM_DIST / (DIE_CAM_DIST - p3z)
                    val pcx = cx + p3x * cubeScale * perspC
                    val pcy = dieCenterY + p3y * cubeScale * perspC

                    val u3x = p3x + pipR3d * ux
                    val u3y = p3y + pipR3d * uy
                    val u3z = p3z + pipR3d * uz
                    val perspU = DIE_CAM_DIST / (DIE_CAM_DIST - u3z)
                    val e1x = (cx + u3x * cubeScale * perspU - pcx) / DIE_PIP_REF_R
                    val e1y = (dieCenterY + u3y * cubeScale * perspU - pcy) / DIE_PIP_REF_R

                    val v3x = p3x + pipR3d * vx
                    val v3y = p3y + pipR3d * vy
                    val v3z = p3z + pipR3d * vz
                    val perspV = DIE_CAM_DIST / (DIE_CAM_DIST - v3z)
                    val e2x = (cx + v3x * cubeScale * perspV - pcx) / DIE_PIP_REF_R
                    val e2y = (dieCenterY + v3y * cubeScale * perspV - pcy) / DIE_PIP_REF_R

                    matVals[0] = e1x; matVals[1] = e2x; matVals[2] = pcx
                    matVals[3] = e1y; matVals[4] = e2y; matVals[5] = pcy
                    matVals[6] = 0f;  matVals[7] = 0f;  matVals[8] = 1f
                    pipMatrix.setValues(matVals)

                    canvas.save()
                    canvas.concat(pipMatrix)
                    canvas.drawCircle(11f, 13f, DIE_PIP_REF_R * 1.04f, pipCatchlightPaint)
                    canvas.drawCircle(0f, 0f, DIE_PIP_REF_R, pipPaint)
                    tmpRect.set(-DIE_PIP_REF_R * 0.88f, -DIE_PIP_REF_R * 0.88f, DIE_PIP_REF_R * 0.88f, DIE_PIP_REF_R * 0.88f)
                    canvas.drawArc(tmpRect, 195f, 105f, false, pipCavityRimPaint)
                    canvas.restore()
                }
            }
        }
    }
}

@Composable
private fun LudoDieView(
    value: Int?,
    rollTrigger: Long,
    rolling: Boolean,
    accentColor: Color,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val isDarkTheme = AppTheme.colors.bg.luminance() < 0.4f
    val cache = remember(isDarkTheme) { LudoDie3DCache(isDarkTheme) }
    val tumbleAnim = remember { Animatable(1f) }
    var startFace by remember { mutableIntStateOf((value ?: 6).coerceIn(1, 6)) }
    var settledFace by remember { mutableIntStateOf((value ?: 6).coerceIn(1, 6)) }
    var spinSeed by remember { mutableIntStateOf(0) }
    var lastTrigger by remember { mutableLongStateOf(rollTrigger) }

    LaunchedEffect(rollTrigger, rolling, value) {
        if (!rolling && value != null) {
            val clamped = value.coerceIn(1, 6)
            if (rollTrigger > 0L && rollTrigger != lastTrigger) {
                startFace = settledFace
                settledFace = clamped
                lastTrigger = rollTrigger
                spinSeed = (rollTrigger and 0x7FFFFFFFL).toInt()
                tumbleAnim.snapTo(0f)
                tumbleAnim.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = 540, easing = LinearEasing)
                )
            } else {
                lastTrigger = rollTrigger
                settledFace = clamped
                if (tumbleAnim.value >= 1f) {
                    startFace = clamped
                }
            }
        } else if (!rolling) {
            lastTrigger = rollTrigger
        }
    }

    val spinPhase: Float = if (rolling) {
        val t = rememberInfiniteTransition(label = "ludo_die_spin")
        t.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 680, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "ludo_die_spin_val"
        ).value
    } else {
        0f
    }

    val readyPulse: Float = if (enabled && !rolling) {
        val t = rememberInfiniteTransition(label = "ludo_die_ready")
        t.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "ludo_die_ready_val"
        ).value
    } else {
        0f
    }

    val cd = if (rolling) {
        stringResource(R.string.ludo_die_rolling_cd)
    } else {
        stringResource(R.string.ludo_die_cd, settledFace)
    }
    val accentArgb = accentColor.toArgb()
    val tumbleT = tumbleAnim.value

    Box(
        modifier = Modifier
            .size(60.dp)
            .semantics { contentDescription = cd }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.fillMaxSize()) {
            drawIntoCanvas { composeCanvas ->
                cache.draw3DDie(
                    canvas = composeCanvas.nativeCanvas,
                    w = size.width,
                    h = size.height,
                    startFace = startFace,
                    settledFace = settledFace,
                    tumbleT = tumbleT,
                    rolling = rolling,
                    spinPhase = spinPhase,
                    spinSeed = spinSeed,
                    enabled = enabled,
                    readyPulse = readyPulse,
                    accentArgb = accentArgb
                )
            }
        }
    }
}

@Composable
private fun LudoLobbyView(
    session: GameSession,
    ownerPubkey: String,
    playerName: (String) -> String,
    busy: Boolean,
    confirmLeave: Boolean,
    onJoin: () -> Unit,
    onStartMatch: () -> Unit,
    onLeave: () -> Unit
) {
    val c = AppTheme.colors
    val isHost = session.hostPubkey == ownerPubkey
    val isJoined = ownerPubkey in session.players
    val colors = LudoProtocol.seatColors(session.players.size.coerceIn(LudoProtocol.MIN_PLAYERS, LudoProtocol.MAX_PLAYERS))
        ?: LudoColor.entries

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(R.string.ludo_lobby_title),
            style = AppTheme.type.title2,
            color = c.text
        )
        Text(
            text = stringResource(R.string.ludo_fair_dice_hint),
            style = AppTheme.type.caption,
            color = c.muted
        )
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            itemsIndexed(session.players, key = { _, pk -> pk }) { idx, pk ->
                val seatColor = colors.getOrNull(idx) ?: LudoColor.RED
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(c.surface)
                        .border(1.dp, c.line, RoundedCornerShape(14.dp))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        Modifier
                            .size(14.dp)
                            .clip(CircleShape)
                            .background(seatColor.primaryColor())
                    )
                    Text(
                        text = playerName(pk),
                        style = AppTheme.type.bodySemi,
                        color = c.text,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (pk == ownerPubkey) {
                        Text(
                            text = stringResource(R.string.ludo_you_tag),
                            style = AppTheme.type.micro,
                            color = c.accent
                        )
                    }
                    if (pk == session.hostPubkey) {
                        Text(
                            text = stringResource(R.string.ludo_host_tag),
                            style = AppTheme.type.micro,
                            color = c.muted
                        )
                    }
                }
            }
        }

        if (!isJoined) {
            PrimaryButton(
                text = stringResource(R.string.ludo_join_button),
                onClick = onJoin,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            )
        } else if (isHost) {
            if (session.players.size < LudoProtocol.MIN_PLAYERS) {
                Text(
                    text = stringResource(R.string.ludo_lobby_need_more, LudoProtocol.MIN_PLAYERS),
                    style = AppTheme.type.caption,
                    color = c.muted,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                val hintRes = when (session.transport) {
                    GameTransport.DIRECT_MESSAGE -> R.string.play_waiting_dm_hint
                    GameTransport.NEARBY_BLE -> R.string.play_waiting_ble_hint
                    GameTransport.CIRCLE -> R.string.play_waiting_circle_hint
                }
                Text(
                    text = stringResource(hintRes),
                    style = AppTheme.type.caption,
                    color = c.muted,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            PrimaryButton(
                text = stringResource(R.string.ludo_start_button),
                onClick = onStartMatch,
                enabled = !busy && session.players.size >= LudoProtocol.MIN_PLAYERS,
                modifier = Modifier.fillMaxWidth()
            )
        } else {
            Text(
                text = stringResource(R.string.ludo_waiting_host),
                style = AppTheme.type.small,
                color = c.muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }

        SecondaryButton(
            text = stringResource(
                if (confirmLeave) R.string.ludo_leave_confirm else R.string.ludo_leave_button
            ),
            onClick = onLeave,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        )
    }
}
