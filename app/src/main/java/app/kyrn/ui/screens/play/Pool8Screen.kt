package app.kyrn.ui.screens.play

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas as AndroidCanvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path as AndroidPath
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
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
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameTransport
import app.kyrn.play.core.PlayStatsSnapshot
import app.kyrn.play.pool.BallGroup
import app.kyrn.play.pool.Pool8Bot
import app.kyrn.play.pool.Pool8Constants
import app.kyrn.play.pool.Pool8Controller
import app.kyrn.play.pool.Pool8Engine
import app.kyrn.play.pool.Pool8Physics
import app.kyrn.play.pool.Pool8Rules
import app.kyrn.play.pool.PoolBall
import app.kyrn.play.pool.PoolFoulReason
import app.kyrn.play.pool.PoolPhase
import app.kyrn.play.pool.PoolShotVector
import app.kyrn.play.pool.PoolTableState
import app.kyrn.play.pool.PoolWinReason
import app.kyrn.shell.AppTheme
import app.kyrn.ui.kit.AppTextButton
import app.kyrn.ui.kit.BackButton
import app.kyrn.ui.kit.PrimaryButton
import app.kyrn.ui.kit.SecondaryButton
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

private const val FRAME_DURATION_NS = 16_666_667L
private const val STRIKE_ANIM_DURATION_NS = 180_000_000L
private const val POCKET_DROP_DURATION_NS = 280_000_000L
private const val POST_FRAME_TAIL_CAP_NS = 420_000_000L
private const val SPIN_STEP_FP = 2_500L
private const val RAIL_PAD_FRACTION = 0.088f
private const val TABLE_OUTER_ASPECT = 2f - 2f * RAIL_PAD_FRACTION
private const val CUSHION_WIDTH_FRACTION = 0.24f

private const val MAX_TABLE_TEX_W = 1024
private const val MAX_PARTICLES = 64
private const val PARTICLE_CHALK = 0
private const val PARTICLE_IMPACT_SPARK = 1
private const val PARTICLE_IMPACT_RING = 2
private const val PARTICLE_RAIL_DUST = 3

private const val STRIPE_CAP_H = 0.55f
private val STRIPE_CAP_RC = sqrt(1f - STRIPE_CAP_H * STRIPE_CAP_H)
private const val CAP_ARC_STEPS = 18

private val BALL_LABELS: Array<String> = Array(Pool8Constants.BALL_COUNT) { it.toString() }
private val BALL_SOLID_COLORS_ARGB: IntArray = intArrayOf(
    0xFFF7F2E6.toInt(),
    0xFFF4C419.toInt(),
    0xFF1A5EC9.toInt(),
    0xFFD62828.toInt(),
    0xFF5C31A8.toInt(),
    0xFFEB6E1A.toInt(),
    0xFF1B7D44.toInt(),
    0xFF7E1F1B.toInt(),
    0xFF15161A.toInt()
)

private enum class PoolHaptic {
    STRIKE,
    POCKET,
    FOUL,
    WIN
}

private fun performPoolHaptic(view: View, kind: PoolHaptic) {
    val constant = when (kind) {
        PoolHaptic.STRIKE -> HapticFeedbackConstants.KEYBOARD_TAP
        PoolHaptic.POCKET -> HapticFeedbackConstants.CLOCK_TICK
        PoolHaptic.FOUL -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        PoolHaptic.WIN -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
    }
    view.performHapticFeedback(constant)
}

@Composable
fun Pool8Screen(
    isBotMode: Boolean,
    session: GameSession?,
    ownerPubkey: String,
    playerName: (String) -> String,
    busy: Boolean,
    onJoin: () -> Unit,
    onStartMatch: () -> Unit,
    onSubmitShot: (PoolShotVector) -> Unit,
    onLeave: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    stats: PlayStatsSnapshot = PlayStatsSnapshot.EMPTY,
    onBotMatchFinished: (matchKey: String, didWin: Boolean) -> Unit = { _, _ -> },
    onRematch: (() -> Unit)? = null
) {
    val c = AppTheme.colors
    val view = LocalView.current
    val normOwner = ownerPubkey.trim().lowercase()

    val botSessionToken = remember { System.currentTimeMillis() }
    var botState by remember { mutableStateOf(Pool8Rules.initialState()) }
    var botGameId by remember { mutableIntStateOf(0) }

    LaunchedEffect(isBotMode, botGameId, botState.phase, botState.winnerIndex) {
        if (isBotMode && botState.phase == PoolPhase.FINISHED && botState.winnerIndex != null) {
            onBotMatchFinished("${botSessionToken}_$botGameId", botState.winnerIndex == Pool8Constants.PLAYER_0)
        }
    }

    val mpState = remember(session?.stateJson) {
        if (session == null) {
            Pool8Rules.initialState()
        } else {
            session.stateJson?.let(Pool8Engine::decodeState) ?: Pool8Rules.initialState()
        }
    }
    val authoritativeState = if (isBotMode) botState else mpState

    var activeFrames by remember(botGameId, session?.sessionId) { mutableStateOf<List<LongArray>?>(null) }
    var frameIndex by remember(botGameId, session?.sessionId) { mutableIntStateOf(0) }
    var lastPlayedHash by remember(botGameId, session?.sessionId) { mutableStateOf<String?>(null) }
    var displayState by remember(botGameId, session?.sessionId) { mutableStateOf(authoritativeState) }

    LaunchedEffect(authoritativeState, activeFrames) {
        if (activeFrames == null) {
            displayState = authoritativeState
        }
    }

    val visualState = remember(botGameId, session?.sessionId) { Pool3dVisualState() }
    var visualTick by remember(botGameId, session?.sessionId) { mutableIntStateOf(0) }

    var strikeAnimToken by remember(botGameId, session?.sessionId) { mutableIntStateOf(0) }
    var strikeProgress by remember(botGameId, session?.sessionId) { mutableFloatStateOf(-1f) }
    var strikeOriginXFp by remember(botGameId, session?.sessionId) { mutableLongStateOf(Pool8Constants.HEAD_STRING_X) }
    var strikeOriginYFp by remember(botGameId, session?.sessionId) { mutableLongStateOf(Pool8Constants.TABLE_CENTER_Y) }
    var strikeAngleFp by remember(botGameId, session?.sessionId) { mutableLongStateOf(0L) }
    var strikePowerFp by remember(botGameId, session?.sessionId) { mutableLongStateOf(6_500L) }

    var lastHapticShot by remember(botGameId, session?.sessionId) { mutableIntStateOf(authoritativeState.shotNumber) }
    var lastHapticPhase by remember(botGameId, session?.sessionId) { mutableStateOf(authoritativeState.phase) }

    var aimAngleFp by remember(authoritativeState.shotNumber, botGameId, session?.sessionId) { mutableLongStateOf(0L) }
    var powerFp by remember(botGameId, session?.sessionId) { mutableLongStateOf(6_500L) }
    var spinXFp by remember(authoritativeState.shotNumber, botGameId, session?.sessionId) { mutableLongStateOf(0L) }
    var spinYFp by remember(authoritativeState.shotNumber, botGameId, session?.sessionId) { mutableLongStateOf(0L) }
    var calledPocket by remember(authoritativeState.shotNumber, botGameId, session?.sessionId) { mutableStateOf<Int?>(null) }
    var placeCueMode by remember(authoritativeState.shotNumber, botGameId, session?.sessionId) { mutableStateOf(false) }
    var pendingCueX by remember(authoritativeState.shotNumber, botGameId, session?.sessionId) { mutableStateOf<Long?>(null) }
    var pendingCueY by remember(authoritativeState.shotNumber, botGameId, session?.sessionId) { mutableStateOf<Long?>(null) }
    var confirmLeave by remember(session?.sessionId) { mutableStateOf(false) }

    val framesBySession by Pool8Controller.framesBySession.collectAsState()
    LaunchedEffect(framesBySession, normOwner, session?.sessionId, mpState.stateHash, isBotMode) {
        if (isBotMode || session == null) return@LaunchedEffect
        val rf = framesBySession[Pool8Controller.flowKey(normOwner, session.sessionId)] ?: return@LaunchedEffect
        if (rf.stateHash == mpState.stateHash &&
            rf.stateHash != lastPlayedHash &&
            rf.frames.isNotEmpty()
        ) {
            lastPlayedHash = rf.stateHash
            frameIndex = 0
            activeFrames = rf.frames
        }
    }

    LaunchedEffect(activeFrames) {
        val frames = activeFrames ?: return@LaunchedEffect
        if (frames.isEmpty()) {
            activeFrames = null
            return@LaunchedEffect
        }
        try {
            visualState.beginPlayback(frames[0], frames.getOrNull(1))
            val startNanos = withFrameNanos { it }
            var lastFrameNanos = startNanos
            var prevIdx = 0
            var idx = 0
            var framesEndNanos = -1L
            while (true) {
                val nowNanos = withFrameNanos { it }
                val dtSec = ((nowNanos - lastFrameNanos).toFloat() / 1_000_000_000f).coerceIn(0f, 0.05f)
                lastFrameNanos = nowNanos

                idx = (((nowNanos - startNanos) / FRAME_DURATION_NS).toInt()).coerceIn(0, frames.lastIndex)
                frameIndex = idx
                if (idx > prevIdx) {
                    var dropped = false
                    for (step in (prevIdx + 1)..idx) {
                        if (visualState.advanceFrameStep(frames[step], nowNanos)) {
                            dropped = true
                        }
                    }
                    if (dropped) {
                        performPoolHaptic(view, PoolHaptic.POCKET)
                    }
                    prevIdx = idx
                }

                visualState.updateTransientFx(nowNanos, dtSec)
                visualTick++

                if (idx >= frames.lastIndex) {
                    if (framesEndNanos < 0L) {
                        framesEndNanos = nowNanos
                    }
                    val tailElapsed = nowNanos - framesEndNanos
                    if ((!visualState.hasActiveDrops() && !visualState.hasActiveParticles()) ||
                        tailElapsed >= POST_FRAME_TAIL_CAP_NS
                    ) {
                        break
                    }
                }
            }
            frameIndex = frames.lastIndex
        } finally {
            visualState.clearTransientFx()
            if (activeFrames === frames) {
                activeFrames = null
            }
        }
    }

    LaunchedEffect(strikeAnimToken) {
        if (strikeAnimToken == 0) return@LaunchedEffect
        val startNanos = withFrameNanos { it }
        var p = 0f
        while (p < 1f) {
            val nowNanos = withFrameNanos { it }
            p = ((nowNanos - startNanos).toFloat() / STRIKE_ANIM_DURATION_NS.toFloat()).coerceIn(0f, 1f)
            strikeProgress = p
        }
        strikeProgress = -1f
    }

    LaunchedEffect(authoritativeState.shotNumber, authoritativeState.activePlayerIndex, botGameId, session?.sessionId) {
        if (authoritativeState.phase != PoolPhase.PLAYING) return@LaunchedEffect
        val cue = authoritativeState.cueBall()
        val myGroup = authoritativeState.groupFor(authoritativeState.activePlayerIndex)
        val targets = when {
            authoritativeState.isBreakShot -> authoritativeState.balls.filter { it.id == 1 && !it.pocketed }
            myGroup == null -> authoritativeState.balls.filter { !it.pocketed && it.id in 1..15 && it.id != 8 }
            authoritativeState.remainingForGroup(myGroup) > 0 -> authoritativeState.balls.filter { !it.pocketed && myGroup.containsBall(it.id) }
            else -> authoritativeState.balls.filter { !it.pocketed && it.id == 8 }
        }
        val nearest = targets.minByOrNull { Pool8Physics.distSqSafe(cue.xFp, cue.yFp, it.xFp, it.yFp) }
        if (nearest != null) {
            aimAngleFp = Pool8Physics.atan2Fp(nearest.yFp - cue.yFp, nearest.xFp - cue.xFp)
        }
        if (authoritativeState.isOnEightBall(authoritativeState.activePlayerIndex) && calledPocket == null) {
            calledPocket = 0
        }
    }

    LaunchedEffect(isBotMode, botState.shotNumber, botState.activePlayerIndex, botState.phase, activeFrames, botGameId) {
        if (!isBotMode) return@LaunchedEffect
        if (activeFrames != null) return@LaunchedEffect
        if (botState.phase != PoolPhase.PLAYING) return@LaunchedEffect
        if (botState.activePlayerIndex != Pool8Constants.PLAYER_1) return@LaunchedEffect
        delay(450L)
        val shot = Pool8Bot.chooseShot(botState, seed = botState.shotNumber.toLong() * 37L + botGameId * 997L + 0x8BA11L)
        val outcome = Pool8Rules.applyShot(botState, shot, recordFrames = true)
        if (outcome.rejectedReason == null) {
            botState = outcome.nextState
            lastPlayedHash = outcome.nextState.stateHash
            if (outcome.simulation.frames.isNotEmpty()) {
                frameIndex = 0
                activeFrames = outcome.simulation.frames
            }
        }
    }

    val isAnimating = activeFrames != null
    val isHost = session?.hostPubkey == normOwner
    val isJoined = session != null && normOwner in session.players
    val mySeatIndex = when {
        isBotMode -> Pool8Constants.PLAYER_0
        session == null -> -1
        else -> session.players.indexOf(normOwner)
    }
    val isActiveMatch = if (isBotMode) true else session?.status == GameSessionStatus.ACTIVE
    val isMyTurn = isActiveMatch &&
        authoritativeState.phase == PoolPhase.PLAYING &&
        mySeatIndex == authoritativeState.activePlayerIndex &&
        !isAnimating &&
        !busy

    LaunchedEffect(authoritativeState.shotNumber, authoritativeState.lastFoul, authoritativeState.phase, authoritativeState.winnerIndex, activeFrames, mySeatIndex) {
        if (activeFrames != null) return@LaunchedEffect
        val shotChanged = authoritativeState.shotNumber != lastHapticShot
        if (shotChanged) {
            lastHapticShot = authoritativeState.shotNumber
        }
        if (authoritativeState.phase == PoolPhase.FINISHED && lastHapticPhase != PoolPhase.FINISHED) {
            lastHapticPhase = PoolPhase.FINISHED
            if (authoritativeState.winnerIndex != null && authoritativeState.winnerIndex == mySeatIndex) {
                performPoolHaptic(view, PoolHaptic.WIN)
            }
        } else if (authoritativeState.phase == PoolPhase.PLAYING) {
            lastHapticPhase = PoolPhase.PLAYING
            if (shotChanged && authoritativeState.lastFoul != null) {
                performPoolHaptic(view, PoolHaptic.FOUL)
            }
        }
    }

    val subtitleText = if (isBotMode) {
        stringResource(R.string.pool8_mode_bot)
    } else {
        when (session?.transport) {
            GameTransport.NEARBY_BLE -> stringResource(R.string.play_transport_nearby)
            GameTransport.DIRECT_MESSAGE -> stringResource(R.string.play_transport_dm)
            else -> stringResource(R.string.play_title)
        }
    }

    val settledBalls = remember(authoritativeState, pendingCueX, pendingCueY) {
        if (pendingCueX != null && pendingCueY != null) {
            authoritativeState.balls.map { b ->
                if (b.id == Pool8Constants.CUE_BALL_ID) {
                    b.copy(xFp = pendingCueX!!, yFp = pendingCueY!!, pocketed = false)
                } else {
                    b
                }
            }
        } else {
            authoritativeState.balls
        }
    }

    val p0Label = if (isBotMode) {
        stringResource(R.string.pool8_you_label)
    } else {
        session?.players?.getOrNull(0)?.let { pk ->
            if (pk == normOwner) stringResource(R.string.pool8_you_label) else playerName(pk)
        } ?: stringResource(R.string.pool8_player_waiting)
    }
    val p1Label = if (isBotMode) {
        stringResource(R.string.pool8_bot_label)
    } else {
        session?.players?.getOrNull(1)?.let { pk ->
            if (pk == normOwner) stringResource(R.string.pool8_you_label) else playerName(pk)
        } ?: stringResource(R.string.pool8_player_waiting)
    }

    val needPocketCall = isMyTurn && authoritativeState.isOnEightBall(authoritativeState.activePlayerIndex)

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
                    text = stringResource(R.string.pool8_title),
                    style = AppTheme.type.title3,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitleText,
                    style = AppTheme.type.micro,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            PlayLiveH2HPill(
                game = GameKind.POOL_8,
                isBotMode = isBotMode,
                session = session,
                ownerPubkey = ownerPubkey,
                stats = stats,
                modifier = Modifier.padding(end = if (isBotMode) 4.dp else 10.dp)
            )
            if (isBotMode) {
                var confirmNewGame by remember(botGameId) { mutableStateOf(false) }
                val inProgress = authoritativeState.phase == PoolPhase.PLAYING &&
                    authoritativeState != Pool8Rules.initialState()
                AppTextButton(
                    text = stringResource(
                        if (confirmNewGame) R.string.pool8_new_game_confirm else R.string.pool8_new_game
                    ),
                    color = if (confirmNewGame) c.danger else c.accent,
                    onClick = {
                        if (inProgress && !confirmNewGame) {
                            confirmNewGame = true
                        } else {
                            confirmNewGame = false
                            activeFrames = null
                            botState = Pool8Rules.initialState()
                            botGameId++
                        }
                    }
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (!isBotMode && session != null && session.status == GameSessionStatus.LOBBY) {
                item(key = "lobby") {
                    Pool8LobbyCard(
                        session = session,
                        p0Label = p0Label,
                        p1Label = p1Label,
                        isHost = isHost,
                        isJoined = isJoined,
                        busy = busy,
                        onJoin = onJoin,
                        onStartMatch = onStartMatch
                    )
                }
            } else if (!isBotMode && session != null && session.status == GameSessionStatus.ABANDONED) {
                item(key = "abandoned") {
                    Pool8BannerCard(
                        title = stringResource(R.string.pool8_match_closed),
                        body = stringResource(R.string.pool8_match_closed_body),
                        actionLabel = stringResource(R.string.impostor_back_to_play),
                        onAction = onBack
                    )
                }
            } else {
                item(key = "hud") {
                    Pool8HudBar(
                        state = if (isAnimating) displayState else authoritativeState,
                        p0Label = p0Label,
                        p1Label = p1Label,
                        isMyTurn = isMyTurn,
                        isAnimating = isAnimating,
                        isBotMode = isBotMode
                    )
                }

                if (!isAnimating && authoritativeState.phase == PoolPhase.FINISHED) {
                    item(key = "finished") {
                        val didIWin = authoritativeState.winnerIndex == mySeatIndex
                        val winnerLabel = when (authoritativeState.winnerIndex) {
                            Pool8Constants.PLAYER_0 -> p0Label
                            Pool8Constants.PLAYER_1 -> p1Label
                            else -> ""
                        }
                        val title = if (didIWin) {
                            stringResource(R.string.pool8_you_win)
                        } else {
                            stringResource(R.string.pool8_player_wins, winnerLabel)
                        }
                        val reason = poolWinReasonLabel(authoritativeState.winReason)
                        val opponentPubkey = session?.players?.firstOrNull { it != normOwner }
                        val recordLine = if (isBotMode) {
                            val r = stats.vsBot(GameKind.POOL_8)
                            if (r.total > 0) stringResource(R.string.play_bot_record_banner, r.wins, r.losses) else null
                        } else if (opponentPubkey != null) {
                            val r = stats.vsPeer(GameKind.POOL_8, opponentPubkey)
                            if (r.total > 0) stringResource(R.string.play_h2h_banner, playerName(opponentPubkey), r.wins, r.losses) else null
                        } else {
                            null
                        }
                        Pool8BannerCard(
                            title = title,
                            body = reason,
                            recordLine = recordLine,
                            actionLabel = when {
                                isBotMode -> stringResource(R.string.pool8_play_again)
                                onRematch != null -> stringResource(R.string.play_rematch)
                                else -> stringResource(R.string.impostor_back_to_play)
                            },
                            onAction = {
                                when {
                                    isBotMode -> {
                                        activeFrames = null
                                        botState = Pool8Rules.initialState()
                                        botGameId++
                                    }
                                    onRematch != null -> onRematch()
                                    else -> onBack()
                                }
                            },
                            secondaryActionLabel = if (!isBotMode && onRematch != null) {
                                stringResource(R.string.impostor_back_to_play)
                            } else {
                                null
                            },
                            onSecondaryAction = if (!isBotMode && onRematch != null) onBack else null
                        )
                    }
                } else if (!isAnimating && !isBotMode && session?.status == GameSessionStatus.COMPLETED) {
                    item(key = "resigned") {
                        val opponentPubkey = session.players.firstOrNull { it != normOwner }
                        val recordLine = if (opponentPubkey != null) {
                            val r = stats.vsPeer(GameKind.POOL_8, opponentPubkey)
                            if (r.total > 0) stringResource(R.string.play_h2h_banner, playerName(opponentPubkey), r.wins, r.losses) else null
                        } else {
                            null
                        }
                        Pool8BannerCard(
                            title = stringResource(R.string.pool8_match_finished),
                            body = stringResource(R.string.pool8_opponent_left),
                            recordLine = recordLine,
                            actionLabel = if (onRematch != null) {
                                stringResource(R.string.play_rematch)
                            } else {
                                stringResource(R.string.impostor_back_to_play)
                            },
                            onAction = { if (onRematch != null) onRematch() else onBack() },
                            secondaryActionLabel = if (onRematch != null) {
                                stringResource(R.string.impostor_back_to_play)
                            } else {
                                null
                            },
                            onSecondaryAction = if (onRematch != null) onBack else null
                        )
                    }
                }

                item(key = "table") {
                    Pool8TableCanvas(
                        balls = settledBalls,
                        activeFrames = activeFrames,
                        frameIndexProvider = { frameIndex },
                        visualState = visualState,
                        visualTickProvider = { visualTick },
                        showAim = isMyTurn && !placeCueMode,
                        showHeadStringZone = isMyTurn && authoritativeState.ballInHand && authoritativeState.ballInHandBehindHeadString,
                        aimAngleFp = aimAngleFp,
                        powerFp = powerFp,
                        spinXFp = spinXFp,
                        spinYFp = spinYFp,
                        strikeProgressProvider = { strikeProgress },
                        strikeOriginXFp = strikeOriginXFp,
                        strikeOriginYFp = strikeOriginYFp,
                        strikeAngleFp = strikeAngleFp,
                        strikePowerFp = strikePowerFp,
                        calledPocket = if (needPocketCall) calledPocket else null,
                        placeCueMode = isMyTurn && authoritativeState.ballInHand && placeCueMode,
                        ballInHandBehindHeadString = authoritativeState.ballInHandBehindHeadString,
                        canInteract = isMyTurn,
                        onAimChange = { newAngle -> aimAngleFp = newAngle },
                        onCuePlace = { rawXFp, rawYFp ->
                            val maxCueX = if (authoritativeState.ballInHandBehindHeadString) {
                                Pool8Constants.HEAD_STRING_X
                            } else {
                                Pool8Constants.TABLE_WIDTH - Pool8Constants.BALL_RADIUS
                            }
                            val clampedX = rawXFp.coerceIn(Pool8Constants.BALL_RADIUS, maxCueX)
                            val clampedY = rawYFp.coerceIn(
                                Pool8Constants.BALL_RADIUS,
                                Pool8Constants.TABLE_HEIGHT - Pool8Constants.BALL_RADIUS
                            )
                            if (Pool8Physics.isValidCuePlacement(
                                    authoritativeState.balls,
                                    clampedX,
                                    clampedY,
                                    authoritativeState.ballInHandBehindHeadString
                                )
                            ) {
                                pendingCueX = clampedX
                                pendingCueY = clampedY
                            }
                        }
                    )
                }

                if (!isAnimating && authoritativeState.lastFoul != null && authoritativeState.phase == PoolPhase.PLAYING) {
                    item(key = "foul_chip") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(c.accentSoft)
                                .border(1.dp, c.accent, RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = poolFoulLabel(authoritativeState.lastFoul),
                                style = AppTheme.type.smallBold,
                                color = c.accent
                            )
                            if (authoritativeState.ballInHand) {
                                Text(
                                    text = stringResource(
                                        if (authoritativeState.ballInHandBehindHeadString) {
                                            R.string.pool8_bih_behind_line
                                        } else {
                                            R.string.pool8_bih_anywhere
                                        }
                                    ),
                                    style = AppTheme.type.caption,
                                    color = c.text
                                )
                            }
                        }
                    }
                }

                if (isMyTurn) {
                    item(key = "controls") {
                        Pool8ControlsCard(
                            ballInHand = authoritativeState.ballInHand,
                            placeCueMode = placeCueMode,
                            onTogglePlaceCue = { placeCueMode = it },
                            needPocketCall = needPocketCall,
                            calledPocket = calledPocket,
                            onCallPocket = { calledPocket = it },
                            powerFp = powerFp,
                            onPowerChange = { powerFp = it },
                            spinXFp = spinXFp,
                            spinYFp = spinYFp,
                            onSpinXChange = { spinXFp = it },
                            onSpinYChange = { spinYFp = it },
                            onResetSpin = {
                                spinXFp = 0L
                                spinYFp = 0L
                            },
                            onShoot = {
                                performPoolHaptic(view, PoolHaptic.STRIKE)
                                val normAngle = Pool8Physics.normalizeAngleFp(aimAngleFp)
                                val clampedPower = powerFp.coerceIn(
                                    Pool8Constants.MIN_POWER_FP,
                                    Pool8Constants.MAX_POWER_FP
                                )
                                val cue = settledBalls.firstOrNull { it.id == Pool8Constants.CUE_BALL_ID }
                                if (cue != null && !cue.pocketed) {
                                    strikeOriginXFp = cue.xFp
                                    strikeOriginYFp = cue.yFp
                                    strikeAngleFp = normAngle
                                    strikePowerFp = clampedPower
                                    strikeAnimToken++
                                }
                                val shot = PoolShotVector(
                                    angleFp = normAngle,
                                    powerFp = clampedPower,
                                    spinXFp = spinXFp,
                                    spinYFp = spinYFp,
                                    cueXFp = if (authoritativeState.ballInHand) pendingCueX else null,
                                    cueYFp = if (authoritativeState.ballInHand) pendingCueY else null,
                                    calledPocket = if (needPocketCall) calledPocket else null
                                )
                                placeCueMode = false
                                if (isBotMode) {
                                    val outcome = Pool8Rules.applyShot(botState, shot, recordFrames = true)
                                    if (outcome.rejectedReason == null) {
                                        botState = outcome.nextState
                                        pendingCueX = null
                                        pendingCueY = null
                                        lastPlayedHash = outcome.nextState.stateHash
                                        if (outcome.simulation.frames.isNotEmpty()) {
                                            frameIndex = 0
                                            activeFrames = outcome.simulation.frames
                                        }
                                    }
                                } else {
                                    onSubmitShot(shot)
                                }
                            }
                        )
                    }
                }
            }

            if (!isBotMode && session != null && !session.status.isTerminal) {
                item(key = "leave") {
                    SecondaryButton(
                        text = stringResource(
                            if (confirmLeave) R.string.impostor_leave_confirm else R.string.pool8_leave_match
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

            item(key = "bottom_spacer") {
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun Pool8LobbyCard(
    session: GameSession,
    p0Label: String,
    p1Label: String,
    isHost: Boolean,
    isJoined: Boolean,
    busy: Boolean,
    onJoin: () -> Unit,
    onStartMatch: () -> Unit
) {
    val c = AppTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(c.surface)
            .border(1.dp, c.line, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = stringResource(R.string.pool8_lobby_title),
            style = AppTheme.type.title3,
            color = c.text
        )
        Text(
            text = "1. $p0Label",
            style = AppTheme.type.bodySemi,
            color = c.text
        )
        Text(
            text = "2. $p1Label",
            style = AppTheme.type.bodySemi,
            color = if (session.players.size >= 2) c.text else c.muted
        )
        when {
            !isJoined -> {
                PrimaryButton(
                    text = stringResource(R.string.pool8_join_match),
                    onClick = onJoin,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            isHost && session.players.size == 2 -> {
                PrimaryButton(
                    text = stringResource(R.string.pool8_start_match),
                    onClick = onStartMatch,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            isHost -> {
                Text(
                    text = stringResource(R.string.pool8_waiting_opponent),
                    style = AppTheme.type.small,
                    color = c.muted
                )
                val transportHint = when (session.transport) {
                    GameTransport.DIRECT_MESSAGE -> R.string.play_waiting_dm_hint
                    GameTransport.NEARBY_BLE -> R.string.play_waiting_ble_hint
                    GameTransport.CIRCLE -> R.string.play_waiting_circle_hint
                }
                Text(
                    text = stringResource(transportHint),
                    style = AppTheme.type.caption,
                    color = c.muted
                )
            }
            else -> {
                Text(
                    text = stringResource(R.string.pool8_waiting_host),
                    style = AppTheme.type.small,
                    color = c.muted
                )
            }
        }
    }
}

@Composable
private fun Pool8HudBar(
    state: PoolTableState,
    p0Label: String,
    p1Label: String,
    isMyTurn: Boolean,
    isAnimating: Boolean,
    isBotMode: Boolean
) {
    val c = AppTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        PlayerBadge(
            name = p0Label,
            group = state.player0Group,
            remaining = state.player0Group?.let { state.remainingForGroup(it) },
            active = state.phase == PoolPhase.PLAYING && state.activePlayerIndex == Pool8Constants.PLAYER_0,
            modifier = Modifier.weight(1f)
        )
        PlayerBadge(
            name = p1Label,
            group = state.player1Group,
            remaining = state.player1Group?.let { state.remainingForGroup(it) },
            active = state.phase == PoolPhase.PLAYING && state.activePlayerIndex == Pool8Constants.PLAYER_1,
            modifier = Modifier.weight(1f)
        )
    }
    val statusText = when {
        state.phase == PoolPhase.FINISHED -> stringResource(R.string.pool8_game_over)
        isAnimating -> stringResource(R.string.pool8_rolling)
        state.isBreakShot && isMyTurn -> stringResource(R.string.pool8_your_break)
        isMyTurn -> stringResource(R.string.pool8_your_turn)
        isBotMode -> stringResource(R.string.pool8_bot_thinking)
        else -> stringResource(R.string.pool8_opponent_turn)
    }
    Text(
        text = statusText,
        style = AppTheme.type.smallBold,
        color = if (isMyTurn) c.accent else c.muted,
        modifier = Modifier.padding(top = 6.dp)
    )
}

@Composable
private fun PlayerBadge(
    name: String,
    group: BallGroup?,
    remaining: Int?,
    active: Boolean,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    val groupText = when (group) {
        null -> stringResource(R.string.pool8_group_open)
        BallGroup.SOLIDS -> stringResource(R.string.pool8_group_solids, remaining ?: 0)
        BallGroup.STRIPES -> stringResource(R.string.pool8_group_stripes, remaining ?: 0)
    }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (active) c.accentSoft else c.surface)
            .border(1.dp, if (active) c.accent else c.line, RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(
            text = name,
            style = AppTheme.type.bodySemi,
            color = c.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = groupText,
            style = AppTheme.type.micro,
            color = if (active) c.accent else c.muted
        )
    }
}

@Composable
private fun Pool8BannerCard(
    title: String,
    body: String,
    actionLabel: String,
    onAction: () -> Unit,
    recordLine: String? = null,
    secondaryActionLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null
) {
    val c = AppTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(c.accentSoft)
            .border(1.dp, c.accent, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(text = title, style = AppTheme.type.title3, color = c.text)
        Text(text = body, style = AppTheme.type.small, color = c.muted)
        if (!recordLine.isNullOrBlank()) {
            Text(text = recordLine, style = AppTheme.type.captionSemi, color = c.accent)
        }
        PrimaryButton(text = actionLabel, onClick = onAction, modifier = Modifier.fillMaxWidth())
        if (secondaryActionLabel != null && onSecondaryAction != null) {
            SecondaryButton(text = secondaryActionLabel, onClick = onSecondaryAction, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun Pool8ControlsCard(
    ballInHand: Boolean,
    placeCueMode: Boolean,
    onTogglePlaceCue: (Boolean) -> Unit,
    needPocketCall: Boolean,
    calledPocket: Int?,
    onCallPocket: (Int) -> Unit,
    powerFp: Long,
    onPowerChange: (Long) -> Unit,
    spinXFp: Long,
    spinYFp: Long,
    onSpinXChange: (Long) -> Unit,
    onSpinYChange: (Long) -> Unit,
    onResetSpin: () -> Unit,
    onShoot: () -> Unit
) {
    val c = AppTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(c.surface)
            .border(1.dp, c.line, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (ballInHand) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CompactChip(
                    label = stringResource(R.string.pool8_mode_aim),
                    selected = !placeCueMode,
                    onClick = { onTogglePlaceCue(false) },
                    modifier = Modifier.weight(1f)
                )
                CompactChip(
                    label = stringResource(R.string.pool8_mode_move_cue),
                    selected = placeCueMode,
                    onClick = { onTogglePlaceCue(true) },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        if (needPocketCall) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.pool8_call_pocket_label),
                    style = AppTheme.type.caption,
                    color = c.muted
                )
                val labels = listOf(
                    stringResource(R.string.pool8_pocket_tl),
                    stringResource(R.string.pool8_pocket_tm),
                    stringResource(R.string.pool8_pocket_tr),
                    stringResource(R.string.pool8_pocket_bl),
                    stringResource(R.string.pool8_pocket_bm),
                    stringResource(R.string.pool8_pocket_br)
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    for (i in 0..5) {
                        CompactChip(
                            label = labels[i],
                            selected = calledPocket == i,
                            onClick = { onCallPocket(i) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.pool8_power_label),
                    style = AppTheme.type.caption,
                    color = c.muted
                )
                Text(
                    text = "${(powerFp / 100L).toInt()}%",
                    style = AppTheme.type.smallBold,
                    color = c.text
                )
            }
            Slider(
                value = powerFp.toFloat(),
                onValueChange = { onPowerChange(it.roundToLong().coerceIn(Pool8Constants.MIN_POWER_FP, Pool8Constants.MAX_POWER_FP)) },
                valueRange = Pool8Constants.MIN_POWER_FP.toFloat()..Pool8Constants.MAX_POWER_FP.toFloat(),
                colors = SliderDefaults.colors(
                    thumbColor = c.accent,
                    activeTrackColor = c.accent,
                    inactiveTrackColor = c.line
                )
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.pool8_spin_label),
                style = AppTheme.type.caption,
                color = c.muted
            )
            CompactChip(
                label = stringResource(R.string.pool8_spin_left),
                selected = spinXFp < 0L,
                onClick = { onSpinXChange((spinXFp - SPIN_STEP_FP).coerceAtLeast(-Pool8Constants.MAX_SPIN_FP)) }
            )
            CompactChip(
                label = stringResource(R.string.pool8_spin_right),
                selected = spinXFp > 0L,
                onClick = { onSpinXChange((spinXFp + SPIN_STEP_FP).coerceAtMost(Pool8Constants.MAX_SPIN_FP)) }
            )
            CompactChip(
                label = stringResource(R.string.pool8_spin_follow),
                selected = spinYFp > 0L,
                onClick = { onSpinYChange((spinYFp + SPIN_STEP_FP).coerceAtMost(Pool8Constants.MAX_SPIN_FP)) }
            )
            CompactChip(
                label = stringResource(R.string.pool8_spin_draw),
                selected = spinYFp < 0L,
                onClick = { onSpinYChange((spinYFp - SPIN_STEP_FP).coerceAtLeast(-Pool8Constants.MAX_SPIN_FP)) }
            )
            Spacer(Modifier.weight(1f))
            if (spinXFp != 0L || spinYFp != 0L) {
                Box(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clickable(role = Role.Button, onClick = onResetSpin)
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.pool8_spin_reset),
                        style = AppTheme.type.micro,
                        color = c.accent
                    )
                }
            }
        }

        PrimaryButton(
            text = stringResource(R.string.pool8_shoot_button),
            onClick = onShoot,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun CompactChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .widthIn(min = 38.dp)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(if (selected) c.accentSoft else c.bg)
                .border(1.dp, if (selected) c.accent else c.line, RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 7.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = AppTheme.type.micro,
                color = if (selected) c.accent else c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private class Pool3dVisualState {
    val qw = FloatArray(Pool8Constants.BALL_COUNT)
    val qx = FloatArray(Pool8Constants.BALL_COUNT)
    val qy = FloatArray(Pool8Constants.BALL_COUNT)
    val qz = FloatArray(Pool8Constants.BALL_COUNT)

    private val lastXFp = LongArray(Pool8Constants.BALL_COUNT)
    private val lastYFp = LongArray(Pool8Constants.BALL_COUNT)
    private val lastVxFp = LongArray(Pool8Constants.BALL_COUNT)
    private val lastVyFp = LongArray(Pool8Constants.BALL_COUNT)
    private val lastActive = BooleanArray(Pool8Constants.BALL_COUNT)
    private val curXFp = LongArray(Pool8Constants.BALL_COUNT)
    private val curYFp = LongArray(Pool8Constants.BALL_COUNT)
    private val curActive = BooleanArray(Pool8Constants.BALL_COUNT)
    private val impactCooldown = IntArray(Pool8Constants.BALL_COUNT)

    val dropActive = BooleanArray(Pool8Constants.BALL_COUNT)
    val dropProgress = FloatArray(Pool8Constants.BALL_COUNT)
    val dropStartXFp = LongArray(Pool8Constants.BALL_COUNT)
    val dropStartYFp = LongArray(Pool8Constants.BALL_COUNT)
    val dropPocketXFp = LongArray(Pool8Constants.BALL_COUNT)
    val dropPocketYFp = LongArray(Pool8Constants.BALL_COUNT)
    val dropSpiralSign = FloatArray(Pool8Constants.BALL_COUNT)
    private val dropStartNanos = LongArray(Pool8Constants.BALL_COUNT)
    private val dropSpeedFp = FloatArray(Pool8Constants.BALL_COUNT)

    val pActive = BooleanArray(MAX_PARTICLES)
    val pKind = IntArray(MAX_PARTICLES)
    val pXFp = FloatArray(MAX_PARTICLES)
    val pYFp = FloatArray(MAX_PARTICLES)
    val pVxFp = FloatArray(MAX_PARTICLES)
    val pVyFp = FloatArray(MAX_PARTICLES)
    val pAge = FloatArray(MAX_PARTICLES)
    val pLife = FloatArray(MAX_PARTICLES)
    val pSize = FloatArray(MAX_PARTICLES)
    val pRingMaxR = FloatArray(MAX_PARTICLES)
    private var pCursor = 0
    private var rngState = 0x5EED_8BA1_1234_5679L

    init {
        resetOrientations()
    }

    fun resetOrientations() {
        for (id in 0 until Pool8Constants.BALL_COUNT) {
            val base = id * 3
            setEuler(
                id = id,
                yawDeg = INITIAL_BALL_EULERS[base],
                pitchDeg = INITIAL_BALL_EULERS[base + 1],
                rollDeg = INITIAL_BALL_EULERS[base + 2]
            )
        }
        clearTransientFx()
    }

    fun clearTransientFx() {
        for (i in 0 until Pool8Constants.BALL_COUNT) {
            dropActive[i] = false
            dropProgress[i] = 0f
            impactCooldown[i] = 0
        }
        for (i in 0 until MAX_PARTICLES) {
            pActive[i] = false
        }
    }

    fun hasActiveDrops(): Boolean {
        for (i in 0 until Pool8Constants.BALL_COUNT) {
            if (dropActive[i]) return true
        }
        return false
    }

    fun hasActiveParticles(): Boolean {
        for (i in 0 until MAX_PARTICLES) {
            if (pActive[i]) return true
        }
        return false
    }

    fun beginPlayback(f0: LongArray, f1: LongArray?) {
        clearTransientFx()
        val count = minOf(Pool8Constants.BALL_COUNT, f0.size / 2)
        for (i in 0 until count) {
            val x = f0[i * 2]
            val y = f0[i * 2 + 1]
            val active = x >= 0L && y >= 0L
            lastActive[i] = active
            lastXFp[i] = if (active) x else 0L
            lastYFp[i] = if (active) y else 0L
            lastVxFp[i] = 0L
            lastVyFp[i] = 0L
        }
        if (f1 != null && f1.size >= 2 && lastActive[Pool8Constants.CUE_BALL_ID]) {
            val cueId = Pool8Constants.CUE_BALL_ID
            val nx = f1[cueId * 2]
            val ny = f1[cueId * 2 + 1]
            if (nx >= 0L && ny >= 0L) {
                val dx = nx - lastXFp[cueId]
                val dy = ny - lastYFp[cueId]
                lastVxFp[cueId] = dx
                lastVyFp[cueId] = dy
                val spd = hypot(dx.toFloat(), dy.toFloat())
                if (spd > 1_000f) {
                    val dirX = dx.toFloat() / spd
                    val dirY = dy.toFloat() / spd
                    val powerFrac = ((spd - 6_000f) / 48_000f).coerceIn(0.15f, 1f)
                    emitChalkPuff(
                        cueXFp = lastXFp[cueId].toFloat(),
                        cueYFp = lastYFp[cueId].toFloat(),
                        dirX = dirX,
                        dirY = dirY,
                        powerFrac = powerFrac
                    )
                }
            }
        }
    }

    fun advanceFrameStep(fr: LongArray, nowNanos: Long): Boolean {
        val count = minOf(Pool8Constants.BALL_COUNT, fr.size / 2)
        for (i in 0 until count) {
            if (impactCooldown[i] > 0) impactCooldown[i]--
            val nx = fr[i * 2]
            val ny = fr[i * 2 + 1]
            curXFp[i] = nx
            curYFp[i] = ny
            curActive[i] = nx >= 0L && ny >= 0L
        }

        var droppedAny = false
        val minRailX = Pool8Constants.BALL_RADIUS + 8_000L
        val maxRailX = Pool8Constants.TABLE_WIDTH - Pool8Constants.BALL_RADIUS - 8_000L
        val minRailY = Pool8Constants.BALL_RADIUS + 8_000L
        val maxRailY = Pool8Constants.TABLE_HEIGHT - Pool8Constants.BALL_RADIUS - 8_000L
        val pairMaxDist = Pool8Constants.BALL_DIAMETER.toFloat() * 1.55f

        for (i in 0 until count) {
            if (lastActive[i] && !curActive[i]) {
                val sx = lastXFp[i]
                val sy = lastYFp[i]
                var bestPocketIdx = 0
                var bestDistSq = Float.MAX_VALUE
                val pockets = Pool8Constants.POCKETS
                for (pi in 0 until pockets.size) {
                    val p = pockets[pi]
                    val pdx = (sx - p.xFp).toFloat()
                    val pdy = (sy - p.yFp).toFloat()
                    val dSq = pdx * pdx + pdy * pdy
                    if (dSq < bestDistSq) {
                        bestDistSq = dSq
                        bestPocketIdx = pi
                    }
                }
                val pocket = pockets[bestPocketIdx]
                val rx = (sx - pocket.xFp).toFloat()
                val ry = (sy - pocket.yFp).toFloat()
                val vx = lastVxFp[i].toFloat()
                val vy = lastVyFp[i].toFloat()
                val cross = rx * vy - ry * vx
                dropActive[i] = true
                dropProgress[i] = 0f
                dropStartNanos[i] = nowNanos
                dropStartXFp[i] = sx
                dropStartYFp[i] = sy
                dropPocketXFp[i] = pocket.xFp
                dropPocketYFp[i] = pocket.yFp
                dropSpiralSign[i] = if (cross >= 0f) 1f else -1f
                dropSpeedFp[i] = hypot(vx, vy).coerceIn(6_000f, 38_000f)

                lastActive[i] = false
                lastVxFp[i] = 0L
                lastVyFp[i] = 0L
                droppedAny = true
            } else if (lastActive[i] && curActive[i]) {
                val nx = curXFp[i]
                val ny = curYFp[i]
                val dx = nx - lastXFp[i]
                val dy = ny - lastYFp[i]
                rollBall(i, dx, dy)

                val dvx = (dx - lastVxFp[i]).toFloat()
                val dvy = (dy - lastVyFp[i]).toFloat()
                val dvMag = hypot(dvx, dvy)
                if (dvMag > 3_200f && impactCooldown[i] == 0) {
                    val intensity = ((dvMag - 2_500f) / 36_000f).coerceIn(0.25f, 1f)
                    val hitLeft = nx <= minRailX && lastVxFp[i] < -1_200L && dx >= 0L
                    val hitRight = nx >= maxRailX && lastVxFp[i] > 1_200L && dx <= 0L
                    val hitTop = ny <= minRailY && lastVyFp[i] < -1_200L && dy >= 0L
                    val hitBot = ny >= maxRailY && lastVyFp[i] > 1_200L && dy <= 0L
                    if (hitLeft || hitRight || hitTop || hitBot) {
                        val cxFp = when {
                            hitLeft -> 0f
                            hitRight -> Pool8Constants.TABLE_WIDTH.toFloat()
                            else -> nx.toFloat()
                        }
                        val cyFp = when {
                            hitTop -> 0f
                            hitBot -> Pool8Constants.TABLE_HEIGHT.toFloat()
                            else -> ny.toFloat()
                        }
                        val inX = if (hitLeft) 1f else if (hitRight) -1f else 0f
                        val inY = if (hitTop) 1f else if (hitBot) -1f else 0f
                        emitRailDust(cxFp, cyFp, inX, inY, intensity)
                        impactCooldown[i] = 4
                    } else {
                        var nearestJ = -1
                        var nearestDist = pairMaxDist
                        for (j in 0 until count) {
                            if (j == i || !curActive[j]) continue
                            val d = hypot((curXFp[j] - nx).toFloat(), (curYFp[j] - ny).toFloat())
                            if (d < nearestDist) {
                                nearestDist = d
                                nearestJ = j
                            }
                        }
                        if (nearestJ >= 0) {
                            val midX = (nx + curXFp[nearestJ]) * 0.5f
                            val midY = (ny + curYFp[nearestJ]) * 0.5f
                            emitBallImpact(midX, midY, intensity)
                            impactCooldown[i] = 3
                            impactCooldown[nearestJ] = 3
                        }
                    }
                }

                lastVxFp[i] = dx
                lastVyFp[i] = dy
                lastXFp[i] = nx
                lastYFp[i] = ny
            } else if (!lastActive[i] && curActive[i]) {
                lastXFp[i] = curXFp[i]
                lastYFp[i] = curYFp[i]
                lastVxFp[i] = 0L
                lastVyFp[i] = 0L
                lastActive[i] = true
            }
        }
        return droppedAny
    }

    fun updateTransientFx(nowNanos: Long, dtSec: Float) {
        for (i in 0 until Pool8Constants.BALL_COUNT) {
            if (!dropActive[i]) continue
            val p = ((nowNanos - dropStartNanos[i]).toFloat() / POCKET_DROP_DURATION_NS.toFloat())
                .coerceIn(0f, 1f)
            dropProgress[i] = p
            if (p >= 1f) {
                dropActive[i] = false
            } else if (dtSec > 0f) {
                val tx = (dropPocketXFp[i] - dropStartXFp[i]).toFloat()
                val ty = (dropPocketYFp[i] - dropStartYFp[i]).toFloat()
                val tLen = hypot(tx, ty).coerceAtLeast(1f)
                val stepMag = dropSpeedFp[i] * dtSec * 30f * (1f - 0.35f * p)
                val sx = (tx / tLen - (ty / tLen) * 0.45f * dropSpiralSign[i]) * stepMag
                val sy = (ty / tLen + (tx / tLen) * 0.45f * dropSpiralSign[i]) * stepMag
                rollBall(i, sx.toLong(), sy.toLong())
            }
        }

        if (dtSec <= 0f) return
        val chalkDamp = (1f - 5.2f * dtSec).coerceIn(0.25f, 1f)
        val sparkDamp = (1f - 6.8f * dtSec).coerceIn(0.20f, 1f)
        for (i in 0 until MAX_PARTICLES) {
            if (!pActive[i]) continue
            val age = pAge[i] + dtSec
            if (age >= pLife[i]) {
                pActive[i] = false
                continue
            }
            pAge[i] = age
            if (pKind[i] != PARTICLE_IMPACT_RING) {
                pXFp[i] += pVxFp[i] * dtSec
                pYFp[i] += pVyFp[i] * dtSec
                val damp = if (pKind[i] == PARTICLE_IMPACT_SPARK) sparkDamp else chalkDamp
                pVxFp[i] *= damp
                pVyFp[i] *= damp
            }
        }
    }

    private fun rollBall(id: Int, dxFp: Long, dyFp: Long) {
        if (dxFp == 0L && dyFp == 0L) return
        val dx = dxFp.toFloat()
        val dy = dyFp.toFloat()
        val dist = hypot(dx, dy)
        if (dist < 1f) return
        val angle = dist / Pool8Constants.BALL_RADIUS.toFloat()
        val invDist = 1f / dist
        val ux = dy * invDist
        val uy = dx * invDist
        val half = angle * 0.5f
        val s = sin(half)
        val c = cos(half)
        val dqx = ux * s
        val dqy = uy * s
        val ow = qw[id]
        val ox = qx[id]
        val oy = qy[id]
        val oz = qz[id]

        val nw = c * ow - dqx * ox - dqy * oy
        val nx = c * ox + dqx * ow + dqy * oz
        val ny = c * oy - dqx * oz + dqy * ow
        val nz = c * oz + dqx * oy - dqy * ox
        val invLen = 1f / sqrt(nw * nw + nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-6f)
        qw[id] = nw * invLen
        qx[id] = nx * invLen
        qy[id] = ny * invLen
        qz[id] = nz * invLen
    }

    private fun setEuler(id: Int, yawDeg: Float, pitchDeg: Float, rollDeg: Float) {
        val degToHalfRad = (PI / 360.0).toFloat()
        val hy = yawDeg * degToHalfRad
        val hp = pitchDeg * degToHalfRad
        val hr = rollDeg * degToHalfRad
        val cy = cos(hy)
        val sy = sin(hy)
        val cp = cos(hp)
        val sp = sin(hp)
        val cr = cos(hr)
        val sr = sin(hr)

        val pw = cp * cy
        val px = sp * cy
        val py = cp * sy
        val pz = sp * sy

        val nw = cr * pw - sr * pz
        val nx = cr * px - sr * py
        val ny = cr * py + sr * px
        val nz = cr * pz + sr * pw
        val invLen = 1f / sqrt(nw * nw + nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-6f)
        qw[id] = nw * invLen
        qx[id] = nx * invLen
        qy[id] = ny * invLen
        qz[id] = nz * invLen
    }

    private fun nextRand01(): Float {
        var x = rngState
        x = x xor (x shl 13)
        x = x xor (x ushr 7)
        x = x xor (x shl 17)
        rngState = x
        return ((x ushr 40).toInt() and 0xFFFFFF).toFloat() / 16777216f
    }

    private fun allocParticleSlot(): Int {
        val idx = pCursor
        pCursor = (pCursor + 1) % MAX_PARTICLES
        return idx
    }

    private fun emitChalkPuff(
        cueXFp: Float,
        cueYFp: Float,
        dirX: Float,
        dirY: Float,
        powerFrac: Float
    ) {
        val rFp = Pool8Constants.BALL_RADIUS.toFloat()
        val originX = cueXFp - dirX * rFp * 0.88f
        val originY = cueYFp - dirY * rFp * 0.88f
        val baseAngle = atan2(dirY.toDouble(), dirX.toDouble()).toFloat()
        val count = 9 + (powerFrac * 4f).toInt()
        for (k in 0 until count) {
            val slot = allocParticleSlot()
            val spread = (nextRand01() - 0.5f) * 2.15f
            val angle = baseAngle + PI.toFloat() + spread
            val speed = (65_000f + nextRand01() * 145_000f) * (0.55f + 0.65f * powerFrac)
            pActive[slot] = true
            pKind[slot] = PARTICLE_CHALK
            pXFp[slot] = originX + (nextRand01() - 0.5f) * rFp * 0.45f
            pYFp[slot] = originY + (nextRand01() - 0.5f) * rFp * 0.45f
            pVxFp[slot] = cos(angle) * speed
            pVyFp[slot] = sin(angle) * speed
            pAge[slot] = 0f
            pLife[slot] = 0.28f + nextRand01() * 0.22f
            pSize[slot] = 0.16f + nextRand01() * 0.22f
            pRingMaxR[slot] = 0f
        }
    }

    private fun emitBallImpact(midXFp: Float, midYFp: Float, intensity: Float) {
        val ringSlot = allocParticleSlot()
        pActive[ringSlot] = true
        pKind[ringSlot] = PARTICLE_IMPACT_RING
        pXFp[ringSlot] = midXFp
        pYFp[ringSlot] = midYFp
        pVxFp[ringSlot] = 0f
        pVyFp[ringSlot] = 0f
        pAge[ringSlot] = 0f
        pLife[ringSlot] = 0.14f + 0.05f * intensity
        pSize[ringSlot] = 0.12f
        pRingMaxR[ringSlot] = 0.48f + 0.28f * intensity

        val sparkCount = 3 + (intensity * 3f).toInt()
        for (k in 0 until sparkCount) {
            val slot = allocParticleSlot()
            val angle = nextRand01() * (2.0 * PI).toFloat()
            val speed = (120_000f + nextRand01() * 180_000f) * (0.45f + 0.65f * intensity)
            pActive[slot] = true
            pKind[slot] = PARTICLE_IMPACT_SPARK
            pXFp[slot] = midXFp
            pYFp[slot] = midYFp
            pVxFp[slot] = cos(angle) * speed
            pVyFp[slot] = sin(angle) * speed
            pAge[slot] = 0f
            pLife[slot] = 0.13f + nextRand01() * 0.11f
            pSize[slot] = 0.08f + nextRand01() * 0.08f
            pRingMaxR[slot] = 0f
        }
    }

    private fun emitRailDust(
        contactXFp: Float,
        contactYFp: Float,
        inwardX: Float,
        inwardY: Float,
        intensity: Float
    ) {
        val baseAngle = atan2(inwardY.toDouble(), inwardX.toDouble()).toFloat()
        val count = 3 + (intensity * 2f).toInt()
        for (k in 0 until count) {
            val slot = allocParticleSlot()
            val angle = baseAngle + (nextRand01() - 0.5f) * 1.4f
            val speed = (55_000f + nextRand01() * 95_000f) * (0.45f + 0.65f * intensity)
            pActive[slot] = true
            pKind[slot] = PARTICLE_RAIL_DUST
            pXFp[slot] = contactXFp + inwardX * Pool8Constants.BALL_RADIUS.toFloat() * 0.18f
            pYFp[slot] = contactYFp + inwardY * Pool8Constants.BALL_RADIUS.toFloat() * 0.18f
            pVxFp[slot] = cos(angle) * speed
            pVyFp[slot] = sin(angle) * speed
            pAge[slot] = 0f
            pLife[slot] = 0.22f + nextRand01() * 0.14f
            pSize[slot] = 0.13f + nextRand01() * 0.13f
            pRingMaxR[slot] = 0f
        }
    }

    companion object {
        private val INITIAL_BALL_EULERS = floatArrayOf(
            22f, -18f, 15f,
            14f, -12f, 16f,
            -20f, 14f, -24f,
            18f, 18f, 28f,
            -16f, -22f, -18f,
            22f, -14f, 34f,
            -24f, 12f, -32f,
            16f, 20f, -15f,
            -12f, 10f, -14f,
            22f, -20f, -44f,
            -18f, 24f, 36f,
            24f, 16f, -26f,
            -22f, -18f, 54f,
            16f, -24f, -62f,
            -20f, 20f, 24f,
            24f, -16f, -38f
        )
    }
}

private class PoolTableRenderCache {
    var width: Float = -1f
    var height: Float = -1f
    var pad: Float = -1f
    var cushionW: Float = -1f
    var ballR: Float = -1f
    var pocketR: Float = -1f
    var density: Float = -1f

    private var woodTileBmp: Bitmap? = null
    private var feltTileBmp: Bitmap? = null
    private var brassTileBmp: Bitmap? = null
    private var leatherTileBmp: Bitmap? = null

    var tableStaticBitmap: Bitmap? = null
    var ballLightBitmap: Bitmap? = null
    var ballShadowBitmap: Bitmap? = null

    var cueShaftBrush: Brush? = null
    var cueWrapBrush: Brush? = null
    var aimDash: PathEffect? = null
    var cuePlaceDash: PathEffect? = null
    var targetPathDash: PathEffect? = null

    var ghostStroke: Stroke = Stroke(width = 1.5f)
    var railGhostStroke: Stroke = Stroke(width = 1.2f)
    var cuePlaceStroke: Stroke = Stroke(width = 1.8f)
    val cueJointStroke: Stroke = Stroke(width = 1.0f, join = StrokeJoin.Round)
    val calledPulseStroke: Stroke = Stroke(width = 3.2f)
    val calledStaticStroke: Stroke = Stroke(width = 2.4f)

    val cueFerrulePath = Path()
    val cueShaftPath = Path()
    val cueJointPath = Path()
    val cueWrapPath = Path()
    val cueCapPath = Path()
    val cueShadowPath = Path()

    val nativeBallClipPath = AndroidPath()
    val nativeCapPath = AndroidPath()
    val nativeSeamPath = AndroidPath()
    val medallionMatrix = Matrix()
    val medallionMatrixValues = FloatArray(9)
    val tmpRectF = RectF()
    val tableDstRect = RectF()

    val bitmapFilterPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        isDither = true
    }
    val solidFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    val ivoryCapFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFF7F2E6.toInt()
    }
    val stripeSeamPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x24000000
        strokeWidth = 0.85f
    }
    val medallionFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFBF7EF.toInt()
    }
    val medallionRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x29000000
        strokeWidth = 0.65f
    }
    val medallionTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF141518.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    val medallionUnderlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF141518.toInt()
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 0.85f
    }
    val cueDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFD62828.toInt()
    }
    val cueSpinRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x42D32F2F
        strokeWidth = 0.9f
    }
    val dropDarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF030404.toInt()
    }
    val ballOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x3A000000
        strokeWidth = 0.8f
    }
    val particleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    val particleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    var cueTipLen: Float = 0f
    var cueTipR: Float = 0f
    var cueButtR: Float = 0f
    var cueLen: Float = 0f

    fun ensurePrepared(
        w: Float,
        h: Float,
        p: Float,
        cw: Float,
        br: Float,
        pr: Float,
        dens: Float
    ) {
        if (w < 4f || h < 4f || br < 1f || pr < 1f) return
        if (w == width && h == height && p == pad && cw == cushionW &&
            br == ballR && pr == pocketR && dens == density && tableStaticBitmap != null
        ) {
            return
        }
        val ballRChanged = br != ballR || ballLightBitmap == null || ballShadowBitmap == null
        width = w
        height = h
        pad = p
        cushionW = cw
        ballR = br
        pocketR = pr
        density = dens

        ensureProceduralTiles()

        tableStaticBitmap = bakeStaticTable(w, h, p, cw, br, pr, dens)

        if (ballRChanged) {
            val lightSize = ceil(br * 4f).toInt().coerceIn(40, 96)
            ballLightBitmap = generateBallLightBitmap(lightSize)
            val shadowSize = ceil(br * 6f).toInt().coerceIn(56, 128)
            ballShadowBitmap = generateBallShadowBitmap(shadowSize)
        }

        nativeBallClipPath.reset()
        nativeBallClipPath.addCircle(0f, 0f, br, AndroidPath.Direction.CW)

        stripeSeamPaint.strokeWidth = (br * 0.06f).coerceIn(0.6f, 1.3f)
        medallionRingPaint.strokeWidth = (br * 0.055f).coerceIn(0.55f, 1.1f)
        medallionUnderlinePaint.strokeWidth = (br * 0.075f).coerceIn(0.7f, 1.4f)
        ballOutlinePaint.strokeWidth = (br * 0.065f).coerceIn(0.65f, 1.25f)
        cueSpinRingPaint.strokeWidth = (br * 0.085f).coerceIn(0.8f, 1.4f)

        aimDash = PathEffect.dashPathEffect(floatArrayOf(br * 0.08f, br * 0.58f))
        cuePlaceDash = PathEffect.dashPathEffect(floatArrayOf(br * 0.42f, br * 0.40f))
        targetPathDash = PathEffect.dashPathEffect(floatArrayOf(br * 0.46f, br * 0.38f))

        ghostStroke = Stroke(width = (br * 0.13f).coerceAtLeast(1.4f))
        railGhostStroke = Stroke(width = (br * 0.11f).coerceAtLeast(1.2f))
        cuePlaceStroke = Stroke(width = (br * 0.16f).coerceAtLeast(1.8f), pathEffect = cuePlaceDash)

        val tipLen = br * 0.32f
        val ferruleLen = br * 0.48f
        val shaftLen = br * 5.6f
        val jointLen = br * 0.55f
        val wrapLen = br * 4.2f
        val capLen = br * 0.45f

        val tipR = br * 0.18f
        val ferruleEndR = br * 0.20f
        val jointR = br * 0.31f
        val buttR = br * 0.39f
        val capEndR = br * 0.37f

        val xFerruleStart = -tipLen
        val xShaftStart = xFerruleStart - ferruleLen
        val xJointStart = xShaftStart - shaftLen
        val xWrapStart = xJointStart - jointLen
        val xCapStart = xWrapStart - wrapLen
        val xButtEnd = xCapStart - capLen

        cueTipLen = tipLen
        cueTipR = tipR
        cueButtR = buttR
        cueLen = -xButtEnd

        cueFerrulePath.reset()
        cueFerrulePath.moveTo(xFerruleStart, -tipR)
        cueFerrulePath.lineTo(xShaftStart, -ferruleEndR)
        cueFerrulePath.lineTo(xShaftStart, ferruleEndR)
        cueFerrulePath.lineTo(xFerruleStart, tipR)
        cueFerrulePath.close()

        cueShaftPath.reset()
        cueShaftPath.moveTo(xShaftStart, -ferruleEndR)
        cueShaftPath.lineTo(xJointStart, -jointR)
        cueShaftPath.lineTo(xJointStart, jointR)
        cueShaftPath.lineTo(xShaftStart, ferruleEndR)
        cueShaftPath.close()

        cueJointPath.reset()
        cueJointPath.moveTo(xJointStart, -jointR)
        cueJointPath.lineTo(xWrapStart, -jointR * 1.03f)
        cueJointPath.lineTo(xWrapStart, jointR * 1.03f)
        cueJointPath.lineTo(xJointStart, jointR)
        cueJointPath.close()

        cueWrapPath.reset()
        cueWrapPath.moveTo(xWrapStart, -jointR * 1.03f)
        cueWrapPath.lineTo(xCapStart, -buttR)
        cueWrapPath.lineTo(xCapStart, buttR)
        cueWrapPath.lineTo(xWrapStart, jointR * 1.03f)
        cueWrapPath.close()

        cueCapPath.reset()
        cueCapPath.moveTo(xCapStart, -buttR)
        cueCapPath.lineTo(xButtEnd, -capEndR)
        cueCapPath.lineTo(xButtEnd, capEndR)
        cueCapPath.lineTo(xCapStart, buttR)
        cueCapPath.close()

        cueShadowPath.reset()
        cueShadowPath.moveTo(0f, -tipR * 1.05f)
        cueShadowPath.lineTo(xButtEnd, -buttR * 1.08f)
        cueShadowPath.lineTo(xButtEnd, buttR * 1.08f)
        cueShadowPath.lineTo(0f, tipR * 1.05f)
        cueShadowPath.close()

        cueShaftBrush = Brush.verticalGradient(
            colors = listOf(
                Color(0xFFB58852),
                Color(0xFFF3DEC0),
                Color(0xFFD7AE79),
                Color(0xFF9C703E)
            ),
            startY = -jointR,
            endY = jointR
        )
        cueWrapBrush = Brush.verticalGradient(
            colors = listOf(
                Color(0xFF1A1412),
                Color(0xFF4A3123),
                Color(0xFF281A14),
                Color(0xFF0E0B0A)
            ),
            startY = -buttR,
            endY = buttR
        )
    }

    private fun ensureProceduralTiles() {
        if (woodTileBmp == null) woodTileBmp = generateMahoganyWoodTile(256, 128)
        if (feltTileBmp == null) feltTileBmp = generateWovenBaizeTile(192, 192)
        if (brassTileBmp == null) brassTileBmp = generateBrushedBrassTile(128, 128)
        if (leatherTileBmp == null) leatherTileBmp = generatePebbledLeatherTile(96, 96)
    }

    private fun bakeStaticTable(
        w: Float,
        h: Float,
        p: Float,
        cw: Float,
        br: Float,
        pr: Float,
        dens: Float
    ): Bitmap {
        val texScale = minOf(1f, MAX_TABLE_TEX_W.toFloat() / w.coerceAtLeast(1f))
        val texW = (w * texScale).toInt().coerceAtLeast(16)
        val texH = (h * texScale).toInt().coerceAtLeast(16)
        val bmp = Bitmap.createBitmap(texW, texH, Bitmap.Config.ARGB_8888)
        val c = AndroidCanvas(bmp)
        c.scale(texScale, texScale)

        val outerCorner = 16f * dens
        val rimInset = 2f * dens
        val feltCorner = 4f * dens
        val feltLeft = p
        val feltTop = p
        val feltW = (w - p * 2f).coerceAtLeast(1f)
        val feltH = (h - p * 2f).coerceAtLeast(1f)
        val scaleX = feltW / Pool8Constants.TABLE_WIDTH.toFloat()
        val scaleY = feltH / Pool8Constants.TABLE_HEIGHT.toFloat()

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            isDither = true
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        val rect = RectF()
        val path = AndroidPath()

        val outerClip = AndroidPath().apply {
            addRoundRect(RectF(0f, 0f, w, h), outerCorner, outerCorner, AndroidPath.Direction.CW)
        }
        c.save()
        c.clipPath(outerClip)

        paint.shader = null
        paint.color = 0xFF211008.toInt()
        c.drawRect(0f, 0f, w, h, paint)

        val woodBmp = woodTileBmp!!
        val woodShaderH = BitmapShader(woodBmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        val woodShaderV = BitmapShader(woodBmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        val woodMatH = Matrix().apply {
            setScale((w / 2.2f) / woodBmp.width.toFloat(), (p * 1.45f) / woodBmp.height.toFloat())
        }
        woodShaderH.setLocalMatrix(woodMatH)
        val woodMatV = Matrix().apply {
            setScale((h / 1.35f) / woodBmp.width.toFloat(), (p * 1.45f) / woodBmp.height.toFloat())
            postRotate(90f)
        }
        woodShaderV.setLocalMatrix(woodMatV)

        paint.shader = woodShaderH
        path.reset()
        path.moveTo(rimInset, rimInset)
        path.lineTo(w - rimInset, rimInset)
        path.lineTo(feltLeft + feltW, feltTop)
        path.lineTo(feltLeft, feltTop)
        path.close()
        c.drawPath(path, paint)

        path.reset()
        path.moveTo(feltLeft, feltTop + feltH)
        path.lineTo(feltLeft + feltW, feltTop + feltH)
        path.lineTo(w - rimInset, h - rimInset)
        path.lineTo(rimInset, h - rimInset)
        path.close()
        c.drawPath(path, paint)

        paint.shader = woodShaderV
        path.reset()
        path.moveTo(rimInset, rimInset)
        path.lineTo(feltLeft, feltTop)
        path.lineTo(feltLeft, feltTop + feltH)
        path.lineTo(rimInset, h - rimInset)
        path.close()
        c.drawPath(path, paint)

        path.reset()
        path.moveTo(w - rimInset, rimInset)
        path.lineTo(w - rimInset, h - rimInset)
        path.lineTo(feltLeft + feltW, feltTop + feltH)
        path.lineTo(feltLeft + feltW, feltTop)
        path.close()
        c.drawPath(path, paint)

        paint.shader = LinearGradient(
            0f, 0f, w * 0.28f, h,
            intArrayOf(0x36FFD4A6, 0x10FFFFFF, 0x26000000, 0x3D0A0300),
            floatArrayOf(0f, 0.25f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        rect.set(rimInset, rimInset, w - rimInset, h - rimInset)
        c.drawRoundRect(rect, (outerCorner - rimInset).coerceAtLeast(4f), (outerCorner - rimInset).coerceAtLeast(4f), paint)

        val railWoodW = (p - cw).coerceAtLeast(2f)
        val bevelInset = railWoodW * 0.74f
        val railCorner = (outerCorner - p * 0.28f).coerceAtLeast(4f)
        strokePaint.shader = null
        strokePaint.color = 0x48D9A26B
        strokePaint.strokeWidth = 1.4f * dens
        rect.set(rimInset + 0.8f, rimInset + 0.8f, w - rimInset - 0.8f, h - rimInset - 0.8f)
        c.drawRoundRect(rect, (outerCorner - rimInset).coerceAtLeast(4f), (outerCorner - rimInset).coerceAtLeast(4f), strokePaint)

        val crownOffset = railWoodW * 0.30f
        strokePaint.color = 0x24FFE6C4
        strokePaint.strokeWidth = (railWoodW * 0.16f).coerceAtLeast(1.2f)
        c.drawLine(p, crownOffset, w - p, crownOffset, strokePaint)
        c.drawLine(crownOffset, p, crownOffset, h - p, strokePaint)
        strokePaint.color = 0x2E000000
        strokePaint.strokeWidth = (railWoodW * 0.14f).coerceAtLeast(1.2f)
        c.drawLine(p, h - crownOffset * 0.7f, w - p, h - crownOffset * 0.7f, strokePaint)
        c.drawLine(w - crownOffset * 0.7f, p, w - crownOffset * 0.7f, h - p, strokePaint)

        strokePaint.color = 0x5A1C0B04
        strokePaint.strokeWidth = 1.6f * dens
        rect.set(bevelInset, bevelInset, w - bevelInset, h - bevelInset)
        c.drawRoundRect(rect, railCorner, railCorner, strokePaint)

        strokePaint.color = 0x441B0A04
        strokePaint.strokeWidth = 1.0f
        c.drawLine(rimInset, rimInset, feltLeft, feltTop, strokePaint)
        c.drawLine(w - rimInset, rimInset, feltLeft + feltW, feltTop, strokePaint)
        c.drawLine(rimInset, h - rimInset, feltLeft, feltTop + feltH, strokePaint)
        c.drawLine(w - rimInset, h - rimInset, feltLeft + feltW, feltTop + feltH, strokePaint)

        val feltBmp = feltTileBmp!!
        val feltShader = BitmapShader(feltBmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        val feltMat = Matrix().apply {
            val s = (br * 11.5f) / feltBmp.width.toFloat()
            setScale(s, s)
        }
        feltShader.setLocalMatrix(feltMat)

        paint.shader = feltShader
        rect.set(feltLeft - cw, feltTop - cw, feltLeft + feltW + cw, feltTop + feltH + cw)
        c.drawRoundRect(rect, cw * 0.85f, cw * 0.85f, paint)
        paint.shader = null
        paint.color = 0x76052113
        c.drawRoundRect(rect, cw * 0.85f, cw * 0.85f, paint)

        val cTop = feltTop - cw * 0.42f
        val cBot = feltTop + feltH + cw * 0.42f
        val cLeft = feltLeft - cw * 0.42f
        val cRight = feltLeft + feltW + cw * 0.42f
        strokePaint.strokeCap = Paint.Cap.BUTT
        strokePaint.strokeWidth = cw * 0.62f
        strokePaint.color = 0x8A339C62.toInt()
        c.drawLine(feltLeft, cTop, feltLeft + feltW, cTop, strokePaint)
        strokePaint.color = 0x722A8855
        c.drawLine(cLeft, feltTop, cLeft, feltTop + feltH, strokePaint)
        strokePaint.color = 0xA80C3D24.toInt()
        c.drawLine(feltLeft, cBot, feltLeft + feltW, cBot, strokePaint)
        strokePaint.color = 0xA80A361F.toInt()
        c.drawLine(cRight, feltTop, cRight, feltTop + feltH, strokePaint)

        c.save()
        val feltClip = AndroidPath().apply {
            addRoundRect(
                RectF(feltLeft, feltTop, feltLeft + feltW, feltTop + feltH),
                feltCorner, feltCorner, AndroidPath.Direction.CW
            )
        }
        c.clipPath(feltClip)

        paint.shader = feltShader
        c.drawRect(feltLeft, feltTop, feltLeft + feltW, feltTop + feltH, paint)

        val lampR = (feltW * 0.42f).coerceAtLeast(16f)
        paint.shader = RadialGradient(
            feltLeft + feltW * 0.34f, feltTop + feltH * 0.46f, lampR,
            intArrayOf(0x368CF6B8, 0x1644C47E, 0x00000000),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRect(feltLeft, feltTop, feltLeft + feltW, feltTop + feltH, paint)

        paint.shader = RadialGradient(
            feltLeft + feltW * 0.66f, feltTop + feltH * 0.46f, lampR,
            intArrayOf(0x348CF6B8, 0x1444C47E, 0x00000000),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRect(feltLeft, feltTop, feltLeft + feltW, feltTop + feltH, paint)

        val vigR = (feltW * 0.66f).coerceAtLeast(16f)
        paint.shader = RadialGradient(
            feltLeft + feltW * 0.5f, feltTop + feltH * 0.47f, vigR,
            intArrayOf(0x00000000, 0x14041A0E, 0x5E04180D, 0x8F020F08.toInt()),
            floatArrayOf(0f, 0.48f, 0.82f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRect(feltLeft, feltTop, feltLeft + feltW, feltTop + feltH, paint)

        val topShadowDepth = br * 1.65f
        val sideShadowDepth = br * 1.35f
        paint.shader = LinearGradient(
            0f, feltTop, 0f, feltTop + topShadowDepth,
            0x78000000, 0x00000000, Shader.TileMode.CLAMP
        )
        c.drawRect(feltLeft, feltTop, feltLeft + feltW, feltTop + topShadowDepth, paint)

        paint.shader = LinearGradient(
            0f, feltTop + feltH - sideShadowDepth, 0f, feltTop + feltH,
            0x00000000, 0x4E000000, Shader.TileMode.CLAMP
        )
        c.drawRect(feltLeft, feltTop + feltH - sideShadowDepth, feltLeft + feltW, feltTop + feltH, paint)

        paint.shader = LinearGradient(
            feltLeft, 0f, feltLeft + sideShadowDepth, 0f,
            0x66000000, 0x00000000, Shader.TileMode.CLAMP
        )
        c.drawRect(feltLeft, feltTop, feltLeft + sideShadowDepth, feltTop + feltH, paint)

        paint.shader = LinearGradient(
            feltLeft + feltW - sideShadowDepth, 0f, feltLeft + feltW, 0f,
            0x00000000, 0x4A000000, Shader.TileMode.CLAMP
        )
        c.drawRect(feltLeft + feltW - sideShadowDepth, feltTop, feltLeft + feltW, feltTop + feltH, paint)

        val headX = feltLeft + Pool8Constants.HEAD_STRING_X.toFloat() * scaleX
        strokePaint.color = 0x54FFFFFF
        strokePaint.strokeWidth = (br * 0.11f).coerceAtLeast(1.1f)
        strokePaint.pathEffect = DashPathEffect(floatArrayOf(br * 0.50f, br * 0.50f), 0f)
        c.drawLine(headX, feltTop + 2f, headX, feltTop + feltH - 2f, strokePaint)
        strokePaint.pathEffect = null

        val centerY = feltTop + Pool8Constants.TABLE_CENTER_Y.toFloat() * scaleY
        strokePaint.color = 0x48FFFFFF
        strokePaint.strokeWidth = 1.1f
        c.drawCircle(headX, centerY, br * 0.30f, strokePaint)
        paint.shader = null
        paint.color = 0x5CFFFFFF
        c.drawCircle(headX, centerY, br * 0.13f, paint)

        val footX = feltLeft + Pool8Constants.FOOT_SPOT_X.toFloat() * scaleX
        paint.color = 0xA8FFFFFF.toInt()
        c.drawCircle(footX, centerY, br * 0.31f, paint)
        paint.color = 0xBA141816.toInt()
        c.drawCircle(footX, centerY, br * 0.17f, paint)

        strokePaint.color = 0x54000000
        strokePaint.strokeWidth = 1.5f
        rect.set(feltLeft, feltTop, feltLeft + feltW, feltTop + feltH)
        c.drawRoundRect(rect, feltCorner, feltCorner, strokePaint)
        c.restore()

        val dhx = railWoodW * 0.15f
        val dhy = railWoodW * 0.25f
        val topDiamondY = railWoodW * 0.46f
        val botDiamondY = h - topDiamondY
        for (i in 1..7) {
            if (i == 4) continue
            val dx = feltLeft + (feltW * i) / 8f
            drawInlaidDiamond(c, dx, topDiamondY, dhx, dhy, paint, strokePaint, path)
            drawInlaidDiamond(c, dx, botDiamondY, dhx, dhy, paint, strokePaint, path)
        }
        val dvx = railWoodW * 0.25f
        val dvy = railWoodW * 0.15f
        val leftDiamondX = railWoodW * 0.46f
        val rightDiamondX = w - leftDiamondX
        for (j in 1..3) {
            val dy = feltTop + (feltH * j) / 4f
            drawInlaidDiamond(c, leftDiamondX, dy, dvx, dvy, paint, strokePaint, path)
            drawInlaidDiamond(c, rightDiamondX, dy, dvx, dvy, paint, strokePaint, path)
        }

        val brassBmp = brassTileBmp!!
        val brassShader = BitmapShader(brassBmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        val brassMat = Matrix().apply {
            val s = (p * 1.9f) / brassBmp.width.toFloat()
            setScale(s, s)
        }
        brassShader.setLocalMatrix(brassMat)

        val armLen = p * 1.72f
        val armThick = p * 0.36f
        val cornerPath = AndroidPath().apply {
            moveTo(0f, 0f)
            lineTo(armLen, 0f)
            lineTo(armLen, armThick)
            lineTo(armThick, armThick)
            lineTo(armThick, armLen)
            lineTo(0f, armLen)
            close()
        }
        val rivetR = (p * 0.088f).coerceAtLeast(1.4f)
        val cornerAngles = floatArrayOf(0f, 90f, 180f, 270f)
        val cornerXs = floatArrayOf(0f, w, w, 0f)
        val cornerYs = floatArrayOf(0f, 0f, h, h)
        for (ci in 0 until 4) {
            c.save()
            c.translate(cornerXs[ci], cornerYs[ci])
            c.rotate(cornerAngles[ci])

            paint.shader = null
            paint.color = 0x5A000000
            c.save()
            c.translate(1.2f, 1.5f)
            c.drawPath(cornerPath, paint)
            c.restore()

            paint.shader = brassShader
            c.drawPath(cornerPath, paint)
            paint.shader = LinearGradient(
                0f, 0f, armLen * 0.85f, armLen * 0.85f,
                intArrayOf(0x66FFF4CC, 0x08FFFFFF, 0x4A4A2E07),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
            c.drawPath(cornerPath, paint)

            strokePaint.color = 0x8C3E2808.toInt()
            strokePaint.strokeWidth = 1.1f
            c.drawPath(cornerPath, strokePaint)

            drawBrassRivet(c, p * 1.38f, armThick * 0.50f, rivetR, paint)
            drawBrassRivet(c, armThick * 0.50f, p * 1.38f, rivetR, paint)
            c.restore()
        }

        val capW = p * 1.48f
        val capH = p * 0.36f
        val midLeft = w * 0.5f - capW * 0.5f
        for (side in 0..1) {
            val topY = if (side == 0) 0f else h - capH
            rect.set(midLeft, topY, midLeft + capW, topY + capH)
            paint.shader = brassShader
            c.drawRoundRect(rect, 3f * dens, 3f * dens, paint)
            paint.shader = LinearGradient(
                midLeft, topY, midLeft + capW, topY + capH,
                intArrayOf(0x55FFF4CC, 0x08FFFFFF, 0x48442906),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            c.drawRoundRect(rect, 3f * dens, 3f * dens, paint)
            strokePaint.color = 0x883D2708.toInt()
            strokePaint.strokeWidth = 1.0f
            c.drawRoundRect(rect, 3f * dens, 3f * dens, strokePaint)
            drawBrassRivet(c, midLeft + capW * 0.17f, topY + capH * 0.5f, rivetR * 0.85f, paint)
            drawBrassRivet(c, midLeft + capW * 0.83f, topY + capH * 0.5f, rivetR * 0.85f, paint)
        }

        val leatherBmp = leatherTileBmp!!
        val leatherShader = BitmapShader(leatherBmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        val leatherMat = Matrix().apply {
            val s = (pr * 2.2f) / leatherBmp.width.toFloat()
            setScale(s, s)
        }
        leatherShader.setLocalMatrix(leatherMat)
        val stitchEffect = DashPathEffect(floatArrayOf(2.2f * dens, 2.0f * dens), 0f)

        val pockets = Pool8Constants.POCKETS
        for (pi in 0 until pockets.size) {
            val pk = pockets[pi]
            val cx = feltLeft + pk.xFp.toFloat() * scaleX
            val cy = feltTop + pk.yFp.toFloat() * scaleY
            val isTop = pk.yFp == 0L
            val isLeft = pk.xFp == 0L
            val isMid = pk.xFp == Pool8Constants.TABLE_CENTER_X
            val collarOx = if (isMid) 0f else if (isLeft) -pr * 0.20f else pr * 0.20f
            val collarOy = if (isTop) -pr * 0.22f else pr * 0.22f

            c.save()
            c.translate(cx, cy)

            paint.shader = RadialGradient(
                collarOx * 0.45f, collarOy * 0.45f, (pr * 1.32f).coerceAtLeast(2f),
                intArrayOf(0x9A000000.toInt(), 0x42000000, 0x00000000),
                floatArrayOf(0.55f, 0.82f, 1f),
                Shader.TileMode.CLAMP
            )
            c.drawCircle(collarOx * 0.45f, collarOy * 0.45f, pr * 1.32f, paint)

            paint.shader = brassShader
            c.drawCircle(collarOx * 0.72f, collarOy * 0.72f, pr * 1.18f, paint)
            strokePaint.color = 0x7A2F1C06
            strokePaint.strokeWidth = 1.0f
            c.drawCircle(collarOx * 0.72f, collarOy * 0.72f, pr * 1.18f, strokePaint)

            val lcx = collarOx * 0.52f
            val lcy = collarOy * 0.52f
            val leatherR = pr * 1.11f
            paint.shader = leatherShader
            c.drawCircle(lcx, lcy, leatherR, paint)
            paint.shader = LinearGradient(
                lcx - leatherR, lcy - leatherR, lcx + leatherR, lcy + leatherR,
                intArrayOf(0x36A86E48, 0x00000000, 0x6E0A0402),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
            c.drawCircle(lcx, lcy, leatherR, paint)

            strokePaint.color = 0xB8A67B51.toInt()
            strokePaint.strokeWidth = (pr * 0.055f).coerceIn(0.8f, 1.5f)
            strokePaint.pathEffect = stitchEffect
            val stitchR = pr * 1.02f
            rect.set(lcx - stitchR, lcy - stitchR, lcx + stitchR, lcy + stitchR)
            val stitchStart = when {
                isMid && isTop -> 190f
                isMid && !isTop -> 10f
                isLeft && isTop -> 130f
                !isLeft && isTop -> 220f
                isLeft && !isTop -> 40f
                else -> 310f
            }
            c.drawArc(rect, stitchStart, if (isMid) 160f else 190f, false, strokePaint)
            strokePaint.pathEffect = null

            val pitR = pr * 0.93f
            paint.shader = RadialGradient(
                0f, pr * 0.07f, pitR.coerceAtLeast(2f),
                intArrayOf(0xFF020303.toInt(), 0xFF060807.toInt(), 0xFF17110C.toInt(), 0xFF2B190E.toInt()),
                floatArrayOf(0f, 0.56f, 0.84f, 1f),
                Shader.TileMode.CLAMP
            )
            c.drawCircle(0f, 0f, pitR, paint)

            c.save()
            path.reset()
            path.addCircle(0f, 0f, pitR * 0.92f, AndroidPath.Direction.CW)
            c.clipPath(path)
            strokePaint.color = 0x424B392B
            strokePaint.strokeWidth = (pr * 0.042f).coerceIn(0.65f, 1.25f)
            val netStep = (pr * 0.34f).coerceAtLeast(4f)
            var d = -pitR * 1.6f
            while (d <= pitR * 1.6f) {
                c.drawLine(d, -pitR, d + pitR * 1.15f, pitR, strokePaint)
                c.drawLine(d, -pitR, d - pitR * 1.15f, pitR, strokePaint)
                d += netStep
            }
            paint.shader = RadialGradient(
                0f, pr * 0.08f, (pitR * 0.84f).coerceAtLeast(2f),
                intArrayOf(0xF5020303.toInt(), 0xC8030404.toInt(), 0x00030404),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
            c.drawCircle(0f, 0f, pitR, paint)
            c.restore()

            strokePaint.color = 0xA85F4021.toInt()
            strokePaint.strokeWidth = (pr * 0.085f).coerceIn(1.2f, 2.2f)
            c.drawCircle(0f, 0f, pr * 0.95f, strokePaint)

            strokePaint.color = 0x5CECC978
            strokePaint.strokeWidth = (pr * 0.065f).coerceIn(1.0f, 1.8f)
            strokePaint.strokeCap = Paint.Cap.ROUND
            rect.set(-pr * 0.97f, -pr * 0.97f, pr * 0.97f, pr * 0.97f)
            c.drawArc(rect, if (isTop) 195f else 15f, 150f, false, strokePaint)
            strokePaint.strokeCap = Paint.Cap.BUTT

            c.restore()
        }

        c.restore()
        return bmp
    }

    private fun drawInlaidDiamond(
        c: AndroidCanvas,
        cx: Float,
        cy: Float,
        rx: Float,
        ry: Float,
        fillPaint: Paint,
        strokePaint: Paint,
        path: AndroidPath
    ) {
        fillPaint.shader = null
        fillPaint.color = 0x6A160903
        path.reset()
        path.moveTo(cx + 0.5f, cy - ry + 0.7f)
        path.lineTo(cx + rx + 0.7f, cy + 0.5f)
        path.lineTo(cx + 0.5f, cy + ry + 0.9f)
        path.lineTo(cx - rx + 0.5f, cy + 0.5f)
        path.close()
        c.drawPath(path, fillPaint)

        fillPaint.color = 0xFFFFF8E8.toInt()
        path.reset()
        path.moveTo(cx, cy - ry)
        path.lineTo(cx + rx, cy)
        path.lineTo(cx, cy)
        path.lineTo(cx - rx, cy)
        path.close()
        c.drawPath(path, fillPaint)

        fillPaint.color = 0xFFD9C08A.toInt()
        path.reset()
        path.moveTo(cx - rx, cy)
        path.lineTo(cx + rx, cy)
        path.lineTo(cx, cy + ry)
        path.close()
        c.drawPath(path, fillPaint)

        path.reset()
        path.moveTo(cx, cy - ry)
        path.lineTo(cx + rx, cy)
        path.lineTo(cx, cy + ry)
        path.lineTo(cx - rx, cy)
        path.close()
        strokePaint.color = 0xCC5C3D12.toInt()
        strokePaint.strokeWidth = 0.95f
        c.drawPath(path, strokePaint)
    }

    private fun drawBrassRivet(
        c: AndroidCanvas,
        cx: Float,
        cy: Float,
        r: Float,
        paint: Paint
    ) {
        paint.shader = null
        paint.color = 0xFF3E2909.toInt()
        c.drawCircle(cx, cy, r, paint)
        paint.color = 0xFF9C7228.toInt()
        c.drawCircle(cx - r * 0.14f, cy - r * 0.14f, r * 0.72f, paint)
        paint.color = 0xCCFFF2C2.toInt()
        c.drawCircle(cx - r * 0.28f, cy - r * 0.28f, r * 0.28f, paint)
    }
}

private fun argb(a: Int, r: Int, g: Int, b: Int): Int {
    val ca = a.coerceIn(0, 255)
    val cr = r.coerceIn(0, 255)
    val cg = g.coerceIn(0, 255)
    val cb = b.coerceIn(0, 255)
    return (ca shl 24) or (cr shl 16) or (cg shl 8) or cb
}

private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

private fun hash2d(x: Int, y: Int, seed: Int): Float {
    var h = x * 374761393 + y * 668265263 + seed * 1442695041
    h = (h xor (h ushr 13)) * 1274126177
    h = h xor (h ushr 16)
    return (h and 0x7FFFFFFF).toFloat() / 2147483647f
}

private fun tileableValueNoise(
    u: Float,
    v: Float,
    periodX: Int,
    periodY: Int,
    seed: Int
): Float {
    val fx = u * periodX
    val fy = v * periodY
    val x0 = floor(fx).toInt()
    val y0 = floor(fy).toInt()
    val tx = fx - x0
    val ty = fy - y0
    val sx = tx * tx * (3f - 2f * tx)
    val sy = ty * ty * (3f - 2f * ty)
    val ix0 = ((x0 % periodX) + periodX) % periodX
    val iy0 = ((y0 % periodY) + periodY) % periodY
    val ix1 = (ix0 + 1) % periodX
    val iy1 = (iy0 + 1) % periodY
    val n00 = hash2d(ix0, iy0, seed)
    val n10 = hash2d(ix1, iy0, seed)
    val n01 = hash2d(ix0, iy1, seed)
    val n11 = hash2d(ix1, iy1, seed)
    val nx0 = n00 + (n10 - n00) * sx
    val nx1 = n01 + (n11 - n01) * sx
    return nx0 + (nx1 - nx0) * sy
}

private fun generateMahoganyWoodTile(w: Int, h: Int): Bitmap {
    val pixels = IntArray(w * h)
    val twoPi = (2.0 * PI).toFloat()
    val invW = 1f / w.toFloat()
    val invH = 1f / h.toFloat()
    for (y in 0 until h) {
        val v = y * invH
        val row = y * w
        for (x in 0 until w) {
            val u = x * invW
            val warp = tileableValueNoise(u, v, 4, 6, 101) * 0.65f +
                tileableValueNoise(u, v, 8, 12, 102) * 0.35f
            val ringArg = (v * 9.5f + warp * 1.85f + sin(u * twoPi) * 0.22f) * twoPi
            val ring = 0.5f + 0.5f * sin(ringArg)
            val ringSharp = ring * ring * (3f - 2f * ring)
            val fiber = tileableValueNoise(u, v, 10, 48, 103)
            val poreNoise = tileableValueNoise(u, v, 24, 64, 104)
            val pore = if (poreNoise > 0.80f) (poreNoise - 0.80f) * 3.2f else 0f
            val t = (ringSharp * 0.56f + fiber * 0.34f + 0.10f - pore * 0.26f).coerceIn(0f, 1f)
            val r: Float
            val g: Float
            val b: Float
            if (t < 0.55f) {
                val k = t / 0.55f
                r = 52f + (120f - 52f) * k
                g = 22f + (58f - 22f) * k
                b = 11f + (27f - 11f) * k
            } else {
                val k = (t - 0.55f) / 0.45f
                r = 120f + (158f - 120f) * k
                g = 58f + (86f - 58f) * k
                b = 27f + (43f - 27f) * k
            }
            pixels[row + x] = argb(255, r.toInt(), g.toInt(), b.toInt())
        }
    }
    return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
        setPixels(pixels, 0, w, 0, 0, w, h)
    }
}

private fun generateWovenBaizeTile(w: Int, h: Int): Bitmap {
    val pixels = IntArray(w * h)
    val twoPi = (2.0 * PI).toFloat()
    val invW = 1f / w.toFloat()
    val invH = 1f / h.toFloat()
    for (y in 0 until h) {
        val v = y * invH
        val row = y * w
        val wy = sin(y * (twoPi / 3f))
        for (x in 0 until w) {
            val u = x * invW
            val nap = tileableValueNoise(u, v, 6, 6, 201) * 0.65f +
                tileableValueNoise(u, v, 14, 14, 202) * 0.35f
            val grain = hash2d(x, y, 203)
            val wx = sin(x * (twoPi / 3f))
            val twill = sin((x + y) * (twoPi / 3f))
            val weave = (wx * 0.30f + wy * 0.30f + twill * 0.40f) * 0.048f
            val mod = 0.89f + nap * 0.16f + (grain - 0.5f) * 0.08f + weave
            val r = (27f * mod + (grain - 0.5f) * 5f).toInt()
            val g = (128f * mod + (nap - 0.5f) * 8f).toInt()
            val b = (75f * mod - (grain - 0.5f) * 4f).toInt()
            pixels[row + x] = argb(255, r, g, b)
        }
    }
    return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
        setPixels(pixels, 0, w, 0, 0, w, h)
    }
}

private fun generateBrushedBrassTile(w: Int, h: Int): Bitmap {
    val pixels = IntArray(w * h)
    val invW = 1f / w.toFloat()
    val invH = 1f / h.toFloat()
    for (y in 0 until h) {
        val v = y * invH
        val row = y * w
        for (x in 0 until w) {
            val u = x * invW
            val brush = tileableValueNoise(u, v, 4, 48, 301) * 0.65f +
                tileableValueNoise(u, v, 8, 96, 302) * 0.35f
            val sheen = tileableValueNoise(u, v, 4, 4, 303)
            val micro = (hash2d(x, y, 304) - 0.5f) * 0.07f
            val t = (brush * 0.42f + sheen * 0.48f + 0.10f + micro).coerceIn(0f, 1f)
            val r: Float
            val g: Float
            val b: Float
            if (t < 0.55f) {
                val k = t / 0.55f
                r = 114f + (206f - 114f) * k
                g = 80f + (160f - 80f) * k
                b = 27f + (73f - 27f) * k
            } else {
                val k = (t - 0.55f) / 0.45f
                r = 206f + (248f - 206f) * k
                g = 160f + (226f - 160f) * k
                b = 73f + (154f - 73f) * k
            }
            pixels[row + x] = argb(255, r.toInt(), g.toInt(), b.toInt())
        }
    }
    return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
        setPixels(pixels, 0, w, 0, 0, w, h)
    }
}

private fun generatePebbledLeatherTile(w: Int, h: Int): Bitmap {
    val pixels = IntArray(w * h)
    val invW = 1f / w.toFloat()
    val invH = 1f / h.toFloat()
    for (y in 0 until h) {
        val v = y * invH
        val row = y * w
        for (x in 0 until w) {
            val u = x * invW
            val pebble = tileableValueNoise(u, v, 18, 18, 401) * 0.60f +
                tileableValueNoise(u, v, 32, 32, 402) * 0.40f
            val crease = tileableValueNoise(u, v, 6, 6, 403)
            val grain = (hash2d(x, y, 404) - 0.5f) * 0.06f
            val t = (pebble * 0.65f + crease * 0.35f + grain).coerceIn(0f, 1f)
            val r = (22f + (74f - 22f) * t).toInt()
            val g = (11f + (41f - 11f) * t).toInt()
            val b = (7f + (24f - 7f) * t).toInt()
            pixels[row + x] = argb(255, r, g, b)
        }
    }
    return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
        setPixels(pixels, 0, w, 0, 0, w, h)
    }
}

private fun generateBallLightBitmap(size: Int): Bitmap {
    val pixels = IntArray(size * size)
    val half = size * 0.5f
    val invR = 1f / (half * 0.99f)

    val keyLen = sqrt(0.34f * 0.34f + 0.38f * 0.38f + 0.86f * 0.86f)
    val lx = -0.34f / keyLen
    val ly = 0.38f / keyLen
    val lz = 0.86f / keyLen

    val h1x = -0.31f
    val h1y = 0.34f
    val cos1 = cos(-28f * (PI / 180.0)).toFloat()
    val sin1 = sin(-28f * (PI / 180.0)).toFloat()

    val h2x = 0.29f
    val h2y = 0.35f
    val cos2 = cos(24f * (PI / 180.0)).toFloat()
    val sin2 = sin(24f * (PI / 180.0)).toFloat()

    for (y in 0 until size) {
        val ny = -((y + 0.5f - half) * invR)
        val row = y * size
        for (x in 0 until size) {
            val nx = (x + 0.5f - half) * invR
            val r2 = nx * nx + ny * ny
            if (r2 >= 1.04f) {
                pixels[row + x] = 0
                continue
            }
            val nz = sqrt((1f - r2).coerceAtLeast(0f))
            val ndotl = (nx * lx + ny * ly + nz * lz).coerceIn(0f, 1f)
            val k = (0.35f + 0.65f * ndotl.pow(0.76f)) * (0.74f + 0.26f * sqrt(nz))

            val dx1 = nx - h1x
            val dy1 = ny - h1y
            val u1 = (dx1 * cos1 + dy1 * sin1) / 0.175f
            val v1 = (-dx1 * sin1 + dy1 * cos1) / 0.105f
            val u1Sq = u1 * u1
            val v1Sq = v1 * v1
            val d1 = sqrt(sqrt(u1Sq * u1Sq + v1Sq * v1Sq))
            val sb1 = smoothstep(1.16f, 0.58f, d1) * 0.86f
            val bloom1 = exp(-(u1Sq * 0.34f + v1Sq * 0.52f)) * 0.15f

            val dx2 = nx - h2x
            val dy2 = ny - h2y
            val u2 = (dx2 * cos2 + dy2 * sin2) / 0.130f
            val v2 = (-dx2 * sin2 + dy2 * cos2) / 0.075f
            val u2Sq = u2 * u2
            val v2Sq = v2 * v2
            val d2 = sqrt(sqrt(u2Sq * u2Sq + v2Sq * v2Sq))
            val sb2 = smoothstep(1.14f, 0.56f, d2) * 0.44f
            val bloom2 = exp(-(u2Sq * 0.42f + v2Sq * 0.62f)) * 0.08f

            val fresnel = (1f - nz) * (1f - nz)
            val bounceMask = (-ny * 0.78f + nx * 0.52f + 0.35f).coerceIn(0f, 1f)
            val bounce = fresnel * bounceMask * 0.34f
            val rimTop = fresnel * (ny * 0.68f - nx * 0.32f + 0.18f).coerceIn(0f, 1f) * 0.15f

            val warmSpec = (sb1 + bloom1).coerceIn(0f, 0.92f)
            val coolSpec = (sb2 + bloom2 + rimTop).coerceIn(0f, 0.65f)
            val addR = (warmSpec * 1.00f + coolSpec * 0.94f + bounce * 0.28f).coerceIn(0f, 0.96f)
            val addG = (warmSpec * 0.985f + coolSpec * 0.98f + bounce * 0.92f).coerceIn(0f, 0.96f)
            val addB = (warmSpec * 0.955f + coolSpec * 1.00f + bounce * 0.55f).coerceIn(0f, 0.96f)

            val maxAdd = maxOf(addR, maxOf(addG, addB))
            val alpha = maxOf(1f - k, maxAdd).coerceIn(0f, 1f)
            if (alpha <= 0.002f) {
                pixels[row + x] = 0
            } else {
                val invA = 1f / alpha
                val sr = (addR * invA * 255f).toInt()
                val sg = (addG * invA * 255f).toInt()
                val sb = (addB * invA * 255f).toInt()
                pixels[row + x] = argb((alpha * 255f).toInt(), sr, sg, sb)
            }
        }
    }
    return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
        setPixels(pixels, 0, size, 0, 0, size, size)
    }
}

private fun generateBallShadowBitmap(size: Int): Bitmap {
    val pixels = IntArray(size * size)
    val half = size * 0.5f
    val spanR = 1.55f
    for (y in 0 until size) {
        val py = ((y + 0.5f - half) / half) * spanR
        val row = y * size
        for (x in 0 until size) {
            val px = ((x + 0.5f - half) / half) * spanR
            val aoDx = px - 0.05f
            val aoDy = py - 0.08f
            val aoR = hypot(aoDx, aoDy)
            val ao = smoothstep(0.96f, 0.18f, aoR) * 0.54f

            val c1Dx = px - 0.22f
            val c1Dy = py - 0.28f
            val c1R = hypot(c1Dx, c1Dy)
            val cast1 = smoothstep(1.24f, 0.24f, c1R) * 0.36f

            val c2Dx = px + 0.12f
            val c2Dy = py - 0.22f
            val c2R = hypot(c2Dx, c2Dy)
            val cast2 = smoothstep(1.16f, 0.35f, c2R) * 0.12f

            val a = (1f - (1f - ao) * (1f - cast1) * (1f - cast2)).coerceIn(0f, 0.72f)
            pixels[row + x] = if (a <= 0.004f) 0 else argb((a * 255f).toInt(), 3, 10, 6)
        }
    }
    return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
        setPixels(pixels, 0, size, 0, 0, size, size)
    }
}

@Composable
private fun Pool8TableCanvas(
    balls: List<PoolBall>,
    activeFrames: List<LongArray>?,
    frameIndexProvider: () -> Int,
    visualState: Pool3dVisualState,
    visualTickProvider: () -> Int,
    showAim: Boolean,
    showHeadStringZone: Boolean,
    aimAngleFp: Long,
    powerFp: Long,
    spinXFp: Long,
    spinYFp: Long,
    strikeProgressProvider: () -> Float,
    strikeOriginXFp: Long,
    strikeOriginYFp: Long,
    strikeAngleFp: Long,
    strikePowerFp: Long,
    calledPocket: Int?,
    placeCueMode: Boolean,
    ballInHandBehindHeadString: Boolean,
    canInteract: Boolean,
    onAimChange: (Long) -> Unit,
    onCuePlace: (Long, Long) -> Unit
) {
    val cabinetEdge = Color(0xFF211008)
    val cueBall = balls.firstOrNull { it.id == Pool8Constants.CUE_BALL_ID }
    val renderCache = remember { PoolTableRenderCache() }

    val pocketPulseState = if (calledPocket != null) {
        val transition = rememberInfiniteTransition(label = "calledPocketPulse")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1050, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "pulse"
        )
    } else {
        null
    }

    fun handleTablePoint(offset: Offset, canvasW: Float, canvasH: Float) {
        val pad = canvasH * RAIL_PAD_FRACTION
        val feltW = (canvasW - pad * 2f).coerceAtLeast(1f)
        val feltH = (canvasH - pad * 2f).coerceAtLeast(1f)
        val fx = (((offset.x - pad) / feltW) * Pool8Constants.TABLE_WIDTH.toFloat())
            .roundToLong()
            .coerceIn(0L, Pool8Constants.TABLE_WIDTH)
        val fy = (((offset.y - pad) / feltH) * Pool8Constants.TABLE_HEIGHT.toFloat())
            .roundToLong()
            .coerceIn(0L, Pool8Constants.TABLE_HEIGHT)
        if (placeCueMode) {
            onCuePlace(fx, fy)
        } else if (cueBall != null && !cueBall.pocketed) {
            val dx = fx - cueBall.xFp
            val dy = fy - cueBall.yFp
            if (dx != 0L || dy != 0L) {
                onAimChange(Pool8Physics.atan2Fp(dy, dx))
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(TABLE_OUTER_ASPECT)
            .clip(RoundedCornerShape(16.dp))
            .background(cabinetEdge)
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(canInteract, placeCueMode, cueBall?.xFp, cueBall?.yFp, ballInHandBehindHeadString) {
                    if (!canInteract) return@pointerInput
                    detectTapGestures { handleTablePoint(it, size.width.toFloat(), size.height.toFloat()) }
                }
                .pointerInput(canInteract, placeCueMode, cueBall?.xFp, cueBall?.yFp, ballInHandBehindHeadString) {
                    if (!canInteract) return@pointerInput
                    detectDragGestures { change, _ ->
                        change.consume()
                        handleTablePoint(change.position, size.width.toFloat(), size.height.toFloat())
                    }
                }
        ) {
            if (size.width < 4f || size.height < 4f) return@Canvas
            visualTickProvider()

            val pad = size.height * RAIL_PAD_FRACTION
            val cushionW = pad * CUSHION_WIDTH_FRACTION
            val feltLeft = pad
            val feltTop = pad
            val feltW = size.width - pad * 2f
            val feltH = size.height - pad * 2f
            val scaleX = feltW / Pool8Constants.TABLE_WIDTH.toFloat()
            val scaleY = feltH / Pool8Constants.TABLE_HEIGHT.toFloat()
            val ballR = Pool8Constants.BALL_RADIUS.toFloat() * scaleX
            val pocketR = Pool8Constants.POCKET_RADIUS.toFloat() * scaleX

            renderCache.ensurePrepared(size.width, size.height, pad, cushionW, ballR, pocketR, density)

            val nc = drawContext.canvas.nativeCanvas

            renderCache.tableStaticBitmap?.let { tableBmp ->
                renderCache.tableDstRect.set(0f, 0f, size.width, size.height)
                renderCache.bitmapFilterPaint.alpha = 255
                nc.drawBitmap(tableBmp, null, renderCache.tableDstRect, renderCache.bitmapFilterPaint)
            }

            if (showHeadStringZone) {
                val headX = feltLeft + Pool8Constants.HEAD_STRING_X.toFloat() * scaleX
                drawRect(
                    color = Color(0xFFFFF8E1).copy(alpha = 0.09f),
                    topLeft = Offset(feltLeft, feltTop),
                    size = Size(headX - feltLeft, feltH)
                )
            }

            if (calledPocket != null) {
                drawCalledPocketRing(
                    cache = renderCache,
                    feltLeft = feltLeft,
                    feltTop = feltTop,
                    scaleX = scaleX,
                    scaleY = scaleY,
                    pocketR = pocketR,
                    calledPocket = calledPocket,
                    pulse = pocketPulseState?.value ?: 0f
                )
            }

            if (showAim && cueBall != null && !cueBall.pocketed) {
                drawAimGuideline(
                    cache = renderCache,
                    cueBall = cueBall,
                    balls = balls,
                    aimAngleFp = aimAngleFp,
                    ballR = ballR,
                    feltLeft = feltLeft,
                    feltTop = feltTop,
                    feltW = feltW,
                    feltH = feltH,
                    scaleX = scaleX,
                    scaleY = scaleY
                )
            }

            val piF = PI.toFloat()
            for (i in 0 until Pool8Constants.BALL_COUNT) {
                if (!visualState.dropActive[i]) continue
                val p = visualState.dropProgress[i]
                val pull = 1f - (1f - p) * (1f - p)
                val sx = feltLeft + visualState.dropStartXFp[i].toFloat() * scaleX
                val sy = feltTop + visualState.dropStartYFp[i].toFloat() * scaleY
                val px = feltLeft + visualState.dropPocketXFp[i].toFloat() * scaleX
                val py = feltTop + visualState.dropPocketYFp[i].toFloat() * scaleY
                val vx = sx - px
                val vy = sy - py
                val swirl = sin(p * piF) * (1f - p) * 0.34f * visualState.dropSpiralSign[i]
                val curX = sx + (px - sx) * pull - vy * swirl
                val curY = sy + (py - sy) * pull + vx * swirl
                val scale = (1f - 0.56f * (p * p)).coerceAtLeast(0.42f)
                val darkAlpha = (p * p * 1.15f).coerceIn(0f, 0.98f)
                if (p < 0.45f) {
                    drawPoolBallShadow(
                        nc = nc,
                        cache = renderCache,
                        cx = curX,
                        cy = curY,
                        radius = ballR,
                        scale = scale,
                        alpha = (1f - p / 0.45f).coerceIn(0f, 1f)
                    )
                }
                drawPoolBall3d(
                    nc = nc,
                    cache = renderCache,
                    ballId = i,
                    cx = curX,
                    cy = curY,
                    radius = ballR,
                    scale = scale,
                    dropDarkAlpha = darkAlpha,
                    qw = visualState.qw[i],
                    qx = visualState.qx[i],
                    qy = visualState.qy[i],
                    qz = visualState.qz[i],
                    showSpinIndicator = false,
                    spinXFp = 0L,
                    spinYFp = 0L
                )
            }

            val animFrames = activeFrames
            val frameArr = if (animFrames != null) {
                val fi = frameIndexProvider()
                if (fi in animFrames.indices) animFrames[fi] else null
            } else {
                null
            }
            if (frameArr != null) {
                val count = minOf(Pool8Constants.BALL_COUNT, frameArr.size / 2)
                for (i in 0 until count) {
                    val fx = frameArr[i * 2]
                    val fy = frameArr[i * 2 + 1]
                    if (fx < 0L || fy < 0L) continue
                    drawPoolBallShadow(
                        nc = nc,
                        cache = renderCache,
                        cx = feltLeft + fx.toFloat() * scaleX,
                        cy = feltTop + fy.toFloat() * scaleY,
                        radius = ballR,
                        scale = 1f,
                        alpha = 1f
                    )
                }
                for (i in 0 until count) {
                    val fx = frameArr[i * 2]
                    val fy = frameArr[i * 2 + 1]
                    if (fx < 0L || fy < 0L) continue
                    drawPoolBall3d(
                        nc = nc,
                        cache = renderCache,
                        ballId = i,
                        cx = feltLeft + fx.toFloat() * scaleX,
                        cy = feltTop + fy.toFloat() * scaleY,
                        radius = ballR,
                        scale = 1f,
                        dropDarkAlpha = 0f,
                        qw = visualState.qw[i],
                        qx = visualState.qx[i],
                        qy = visualState.qy[i],
                        qz = visualState.qz[i],
                        showSpinIndicator = false,
                        spinXFp = 0L,
                        spinYFp = 0L
                    )
                }
            } else {
                for (i in 0 until balls.size) {
                    val b = balls[i]
                    if (b.pocketed) continue
                    drawPoolBallShadow(
                        nc = nc,
                        cache = renderCache,
                        cx = feltLeft + b.xFp.toFloat() * scaleX,
                        cy = feltTop + b.yFp.toFloat() * scaleY,
                        radius = ballR,
                        scale = 1f,
                        alpha = 1f
                    )
                }
                for (i in 0 until balls.size) {
                    val b = balls[i]
                    if (b.pocketed) continue
                    val id = b.id
                    drawPoolBall3d(
                        nc = nc,
                        cache = renderCache,
                        ballId = id,
                        cx = feltLeft + b.xFp.toFloat() * scaleX,
                        cy = feltTop + b.yFp.toFloat() * scaleY,
                        radius = ballR,
                        scale = 1f,
                        dropDarkAlpha = 0f,
                        qw = visualState.qw[id],
                        qx = visualState.qx[id],
                        qy = visualState.qy[id],
                        qz = visualState.qz[id],
                        showSpinIndicator = showAim && id == Pool8Constants.CUE_BALL_ID,
                        spinXFp = if (id == Pool8Constants.CUE_BALL_ID) spinXFp else 0L,
                        spinYFp = if (id == Pool8Constants.CUE_BALL_ID) spinYFp else 0L
                    )
                }
            }

            drawParticles(
                nc = nc,
                cache = renderCache,
                visualState = visualState,
                feltLeft = feltLeft,
                feltTop = feltTop,
                scaleX = scaleX,
                scaleY = scaleY,
                ballR = ballR
            )

            if (placeCueMode && cueBall != null && !cueBall.pocketed) {
                drawCircle(
                    color = Color(0xFFFFE082).copy(alpha = 0.85f),
                    radius = ballR * 1.48f,
                    center = Offset(
                        feltLeft + cueBall.xFp.toFloat() * scaleX,
                        feltTop + cueBall.yFp.toFloat() * scaleY
                    ),
                    style = renderCache.cuePlaceStroke
                )
            }

            val sp = strikeProgressProvider()
            if (sp in 0f..1f) {
                val powerFrac = ((strikePowerFp - Pool8Constants.MIN_POWER_FP).toFloat() /
                    (Pool8Constants.MAX_POWER_FP - Pool8Constants.MIN_POWER_FP).toFloat()).coerceIn(0f, 1f)
                val pullback = ballR * (1.35f + powerFrac * 2.25f)
                val tipGap: Float
                val alpha: Float
                if (sp < 0.36f) {
                    val t = sp / 0.36f
                    val ease = t * t * t
                    tipGap = pullback + (ballR * 0.42f - pullback) * ease
                    alpha = 1f
                } else {
                    val t = (sp - 0.36f) / 0.64f
                    tipGap = ballR * (0.42f + 0.16f * (1f - (1f - t) * (1f - t)))
                    alpha = (1f - t).coerceIn(0f, 1f)
                }
                drawCueStick(
                    cache = renderCache,
                    cueCx = feltLeft + strikeOriginXFp.toFloat() * scaleX,
                    cueCy = feltTop + strikeOriginYFp.toFloat() * scaleY,
                    angleFp = strikeAngleFp,
                    tipGap = tipGap,
                    alpha = alpha
                )
            } else if (showAim && cueBall != null && !cueBall.pocketed) {
                val powerFrac = ((powerFp - Pool8Constants.MIN_POWER_FP).toFloat() /
                    (Pool8Constants.MAX_POWER_FP - Pool8Constants.MIN_POWER_FP).toFloat()).coerceIn(0f, 1f)
                val tipGap = ballR * (1.35f + powerFrac * 2.25f)
                drawCueStick(
                    cache = renderCache,
                    cueCx = feltLeft + cueBall.xFp.toFloat() * scaleX,
                    cueCy = feltTop + cueBall.yFp.toFloat() * scaleY,
                    angleFp = aimAngleFp,
                    tipGap = tipGap,
                    alpha = 1f
                )
            }
        }
    }
}

private fun DrawScope.drawCalledPocketRing(
    cache: PoolTableRenderCache,
    feltLeft: Float,
    feltTop: Float,
    scaleX: Float,
    scaleY: Float,
    pocketR: Float,
    calledPocket: Int,
    pulse: Float
) {
    val pockets = Pool8Constants.POCKETS
    if (calledPocket !in 0 until pockets.size) return
    val p = pockets[calledPocket]
    val cx = feltLeft + p.xFp.toFloat() * scaleX
    val cy = feltTop + p.yFp.toFloat() * scaleY
    val expand = 1.02f + pulse * 0.50f
    val fadeAlpha = (1f - pulse).coerceIn(0f, 1f) * 0.78f
    val center = Offset(cx, cy)
    drawCircle(
        color = Color(0xFFFFD54F).copy(alpha = fadeAlpha),
        radius = pocketR * expand,
        center = center,
        style = cache.calledPulseStroke
    )
    drawCircle(
        color = Color(0xFFFFE082).copy(alpha = 0.85f),
        radius = pocketR * 1.04f,
        center = center,
        style = cache.calledStaticStroke
    )
}

private fun DrawScope.drawAimGuideline(
    cache: PoolTableRenderCache,
    cueBall: PoolBall,
    balls: List<PoolBall>,
    aimAngleFp: Long,
    ballR: Float,
    feltLeft: Float,
    feltTop: Float,
    feltW: Float,
    feltH: Float,
    scaleX: Float,
    scaleY: Float
) {
    val dirX = Pool8Physics.cosFp(aimAngleFp).toFloat() / Pool8Constants.FP.toFloat()
    val dirY = Pool8Physics.sinFp(aimAngleFp).toFloat() / Pool8Constants.FP.toFloat()
    val cx = feltLeft + cueBall.xFp.toFloat() * scaleX
    val cy = feltTop + cueBall.yFp.toFloat() * scaleY
    val d = ballR * 2f

    var bestT = feltW * 1.5f
    var hitBall: PoolBall? = null
    for (i in 0 until balls.size) {
        val b = balls[i]
        if (b.pocketed || b.id == Pool8Constants.CUE_BALL_ID) continue
        val bx = feltLeft + b.xFp.toFloat() * scaleX
        val by = feltTop + b.yFp.toFloat() * scaleY
        val ocx = bx - cx
        val ocy = by - cy
        val proj = ocx * dirX + ocy * dirY
        if (proj <= 0f) continue
        val perpSq = (ocx * ocx + ocy * ocy) - proj * proj
        val rSumSq = d * d
        if (perpSq <= rSumSq) {
            val thc = sqrt((rSumSq - perpSq).coerceAtLeast(0f))
            val t = proj - thc
            if (t > 0f && t < bestT) {
                bestT = t
                hitBall = b
            }
        }
    }

    val minX = feltLeft + ballR
    val maxX = feltLeft + feltW - ballR
    val minY = feltTop + ballR
    val maxY = feltTop + feltH - ballR
    val tRailX = when {
        dirX > 0.0001f -> (maxX - cx) / dirX
        dirX < -0.0001f -> (minX - cx) / dirX
        else -> Float.MAX_VALUE
    }
    val tRailY = when {
        dirY > 0.0001f -> (maxY - cy) / dirY
        dirY < -0.0001f -> (minY - cy) / dirY
        else -> Float.MAX_VALUE
    }
    val tRail = minOf(tRailX, tRailY).coerceAtLeast(0f)
    val hitGhost = hitBall != null && bestT <= tRail
    val endT = if (hitGhost) bestT else tRail
    val gx = cx + dirX * endT
    val gy = cy + dirY * endT
    val lineStart = Offset(cx + dirX * (ballR * 1.15f), cy + dirY * (ballR * 1.15f))
    val lineEnd = Offset(gx, gy)

    if (endT > ballR * 1.15f) {
        val aimStroke = (ballR * 0.16f).coerceAtLeast(1.8f)
        drawLine(
            color = Color.Black.copy(alpha = 0.25f),
            start = lineStart,
            end = lineEnd,
            strokeWidth = aimStroke * 1.75f,
            cap = StrokeCap.Round,
            pathEffect = cache.aimDash
        )
        drawLine(
            color = Color.White.copy(alpha = 0.90f),
            start = lineStart,
            end = lineEnd,
            strokeWidth = aimStroke,
            cap = StrokeCap.Round,
            pathEffect = cache.aimDash
        )
    }

    if (hitGhost) {
        val targetBall = hitBall
        val bx = feltLeft + targetBall.xFp.toFloat() * scaleX
        val by = feltTop + targetBall.yFp.toFloat() * scaleY
        val nx = bx - gx
        val ny = by - gy
        val nLen = hypot(nx, ny).coerceAtLeast(1f)
        val unx = nx / nLen
        val uny = ny / nLen

        drawCircle(
            color = Color.White.copy(alpha = 0.14f),
            radius = ballR,
            center = Offset(gx, gy)
        )
        drawCircle(
            color = Color.White.copy(alpha = 0.80f),
            radius = ballR,
            center = Offset(gx, gy),
            style = cache.ghostStroke
        )

        drawCircle(
            color = Color(0xFFFFE082),
            radius = (ballR * 0.18f).coerceAtLeast(1.8f),
            center = Offset(gx + unx * ballR, gy + uny * ballR)
        )

        val objLen = ballR * 5.2f
        val objStart = Offset(bx + unx * ballR * 0.95f, by + uny * ballR * 0.95f)
        val objEnd = Offset(bx + unx * objLen, by + uny * objLen)
        drawLine(
            color = Color(0xFFFFE082).copy(alpha = 0.90f),
            start = objStart,
            end = objEnd,
            strokeWidth = (ballR * 0.16f).coerceAtLeast(1.8f),
            cap = StrokeCap.Round,
            pathEffect = cache.targetPathDash
        )

        val dot = dirX * unx + dirY * uny
        val tx = dirX - unx * dot
        val ty = dirY - uny * dot
        val tLen = hypot(tx, ty)
        if (tLen > 0.15f) {
            val utx = tx / tLen
            val uty = ty / tLen
            drawLine(
                color = Color.White.copy(alpha = 0.42f),
                start = Offset(gx, gy),
                end = Offset(gx + utx * ballR * 2.8f, gy + uty * ballR * 2.8f),
                strokeWidth = (ballR * 0.12f).coerceAtLeast(1.3f),
                cap = StrokeCap.Round
            )
        }
    } else {
        drawCircle(
            color = Color.White.copy(alpha = 0.10f),
            radius = ballR,
            center = Offset(gx, gy)
        )
        drawCircle(
            color = Color.White.copy(alpha = 0.55f),
            radius = ballR,
            center = Offset(gx, gy),
            style = cache.railGhostStroke
        )
    }
}

private fun DrawScope.drawCueStick(
    cache: PoolTableRenderCache,
    cueCx: Float,
    cueCy: Float,
    angleFp: Long,
    tipGap: Float,
    alpha: Float
) {
    val shaftBrush = cache.cueShaftBrush ?: return
    val wrapBrush = cache.cueWrapBrush ?: return
    val angleDeg = Math.toDegrees(
        atan2(
            Pool8Physics.sinFp(angleFp).toDouble(),
            Pool8Physics.cosFp(angleFp).toDouble()
        )
    ).toFloat()

    withTransform({
        translate(cueCx + 2.5f, cueCy + 4.0f)
        rotate(angleDeg, pivot = Offset.Zero)
        translate(-tipGap, 0f)
    }) {
        drawPath(path = cache.cueShadowPath, color = Color.Black.copy(alpha = 0.28f * alpha))
    }

    withTransform({
        translate(cueCx, cueCy)
        rotate(angleDeg, pivot = Offset.Zero)
        translate(-tipGap, 0f)
    }) {
        drawRoundRect(
            color = Color(0xFF2B8AD8),
            topLeft = Offset(-cache.cueTipLen * 1.15f, -cache.cueTipR),
            size = Size(cache.cueTipLen * 1.25f, cache.cueTipR * 2f),
            cornerRadius = CornerRadius(cache.cueTipR * 0.7f, cache.cueTipR * 0.7f),
            alpha = alpha
        )
        drawCircle(
            color = Color(0xFF81C7F5).copy(alpha = 0.65f * alpha),
            radius = cache.cueTipR * 0.42f,
            center = Offset(-cache.cueTipLen * 0.35f, -cache.cueTipR * 0.28f)
        )
        drawPath(path = cache.cueFerrulePath, color = Color(0xFFF3ECE0), alpha = alpha)
        drawPath(path = cache.cueShaftPath, brush = shaftBrush, alpha = alpha)
        drawPath(path = cache.cueJointPath, color = Color(0xFF1F1C1A), alpha = alpha)
        drawPath(
            path = cache.cueJointPath,
            color = Color(0xFFD9B25A).copy(alpha = 0.85f * alpha),
            style = cache.cueJointStroke
        )
        drawPath(path = cache.cueWrapPath, brush = wrapBrush, alpha = alpha)
        drawPath(path = cache.cueCapPath, color = Color(0xFFEDE6D6), alpha = alpha)
        drawLine(
            color = Color.White.copy(alpha = 0.22f * alpha),
            start = Offset(-cache.cueTipLen, -cache.cueTipR * 0.35f),
            end = Offset(-cache.cueLen * 0.94f, -cache.cueButtR * 0.32f),
            strokeWidth = 1.0f,
            cap = StrokeCap.Round
        )
    }
}

private fun drawPoolBallShadow(
    nc: AndroidCanvas,
    cache: PoolTableRenderCache,
    cx: Float,
    cy: Float,
    radius: Float,
    scale: Float,
    alpha: Float
) {
    val shadowBmp = cache.ballShadowBitmap ?: return
    val halfExtent = radius * 1.55f * scale
    cache.tmpRectF.set(cx - halfExtent, cy - halfExtent, cx + halfExtent, cy + halfExtent)
    cache.bitmapFilterPaint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
    nc.drawBitmap(shadowBmp, null, cache.tmpRectF, cache.bitmapFilterPaint)
    cache.bitmapFilterPaint.alpha = 255
}

private fun drawPoolBall3d(
    nc: AndroidCanvas,
    cache: PoolTableRenderCache,
    ballId: Int,
    cx: Float,
    cy: Float,
    radius: Float,
    scale: Float,
    dropDarkAlpha: Float,
    qw: Float,
    qx: Float,
    qy: Float,
    qz: Float,
    showSpinIndicator: Boolean,
    spinXFp: Long,
    spinYFp: Long
) {
    val xx = qx * qx
    val yy = qy * qy
    val zz = qz * qz
    val xy = qx * qy
    val xz = qx * qz
    val yz = qy * qz
    val wx = qw * qx
    val wy = qw * qy
    val wz = qw * qz

    val m00 = 1f - 2f * (yy + zz)
    val m10 = 2f * (xy + wz)
    val m20 = 2f * (xz - wy)

    val m01 = 2f * (xy - wz)
    val m11 = 1f - 2f * (xx + zz)
    val m21 = 2f * (yz + wx)

    val m02 = 2f * (xz + wy)
    val m12 = 2f * (yz - wx)
    val m22 = 1f - 2f * (xx + yy)

    val outerSave = nc.save()
    nc.translate(cx, cy)
    if (scale != 1f) {
        nc.scale(scale, scale)
    }
    nc.clipPath(cache.nativeBallClipPath)

    when {
        ballId == Pool8Constants.CUE_BALL_ID -> {
            cache.solidFillPaint.color = BALL_SOLID_COLORS_ARGB[0]
            nc.drawCircle(0f, 0f, radius, cache.solidFillPaint)

            val hasSpin = showSpinIndicator && (spinXFp != 0L || spinYFp != 0L)
            val proCupAlpha = if (hasSpin) 0.34f else 0.72f
            drawCueProCupDot(nc, cache, m00, m10, m20, radius, proCupAlpha)
            drawCueProCupDot(nc, cache, -m00, -m10, -m20, radius, proCupAlpha)
            drawCueProCupDot(nc, cache, m01, m11, m21, radius, proCupAlpha)
            drawCueProCupDot(nc, cache, -m01, -m11, -m21, radius, proCupAlpha)
            drawCueProCupDot(nc, cache, m02, m12, m22, radius, proCupAlpha)
            drawCueProCupDot(nc, cache, -m02, -m12, -m22, radius, proCupAlpha)

            if (hasSpin) {
                val sx = (spinXFp.toFloat() / Pool8Constants.MAX_SPIN_FP.toFloat()) * radius * 0.50f
                val sy = -(spinYFp.toFloat() / Pool8Constants.MAX_SPIN_FP.toFloat()) * radius * 0.50f
                nc.drawCircle(0f, 0f, radius * 0.52f, cache.cueSpinRingPaint)
                cache.cueDotPaint.alpha = 245
                nc.drawCircle(sx, sy, radius * 0.17f, cache.cueDotPaint)
            }
        }
        ballId == Pool8Constants.EIGHT_BALL_ID -> {
            cache.solidFillPaint.color = BALL_SOLID_COLORS_ARGB[8]
            nc.drawCircle(0f, 0f, radius, cache.solidFillPaint)
        }
        ballId in 1..7 -> {
            cache.solidFillPaint.color = BALL_SOLID_COLORS_ARGB[ballId]
            nc.drawCircle(0f, 0f, radius, cache.solidFillPaint)
        }
        else -> {
            val colorIdx = (ballId - 8).coerceIn(1, 7)
            cache.solidFillPaint.color = BALL_SOLID_COLORS_ARGB[colorIdx]
            nc.drawCircle(0f, 0f, radius, cache.solidFillPaint)
            drawSphericalCap(nc, cache, m01, m11, m21, radius)
            drawSphericalCap(nc, cache, -m01, -m11, -m21, radius)
        }
    }

    if (ballId in 1..15 && m22 > 0.04f) {
        val medAlpha = ((m22 - 0.04f) / 0.14f).coerceIn(0f, 1f)
        val medAlphaInt = (medAlpha * 255f).toInt().coerceIn(0, 255)
        val surfOffset = radius * 0.90f
        val mv = cache.medallionMatrixValues
        mv[0] = m00
        mv[1] = -m01
        mv[2] = surfOffset * m02
        mv[3] = -m10
        mv[4] = m11
        mv[5] = -surfOffset * m12
        mv[6] = 0f
        mv[7] = 0f
        mv[8] = 1f
        cache.medallionMatrix.setValues(mv)

        val medSave = nc.save()
        nc.concat(cache.medallionMatrix)
        val badgeR = radius * 0.46f
        cache.medallionFillPaint.alpha = medAlphaInt
        nc.drawCircle(0f, 0f, badgeR, cache.medallionFillPaint)
        cache.medallionRingPaint.alpha = (medAlphaInt * 0.18f).toInt()
        nc.drawCircle(0f, 0f, badgeR, cache.medallionRingPaint)

        val textPaint = cache.medallionTextPaint
        textPaint.alpha = medAlphaInt
        textPaint.textSize = if (ballId >= 10) radius * 0.50f else radius * 0.60f
        val textY = -(textPaint.descent() + textPaint.ascent()) * 0.5f
        nc.drawText(BALL_LABELS[ballId], 0f, textY, textPaint)

        if (ballId == 6 || ballId == 9) {
            val ulY = textY + radius * 0.11f
            val ulHalfW = radius * 0.14f
            cache.medallionUnderlinePaint.alpha = medAlphaInt
            nc.drawLine(-ulHalfW, ulY, ulHalfW, ulY, cache.medallionUnderlinePaint)
        }
        nc.restoreToCount(medSave)
    }

    cache.ballLightBitmap?.let { lightBmp ->
        cache.tmpRectF.set(-radius, -radius, radius, radius)
        cache.bitmapFilterPaint.alpha = 255
        nc.drawBitmap(lightBmp, null, cache.tmpRectF, cache.bitmapFilterPaint)
    }

    if (dropDarkAlpha > 0.005f) {
        cache.dropDarkPaint.alpha = (dropDarkAlpha * 255f).toInt().coerceIn(0, 255)
        nc.drawCircle(0f, 0f, radius * 1.02f, cache.dropDarkPaint)
    }

    nc.restoreToCount(outerSave)

    if (dropDarkAlpha < 0.85f) {
        cache.ballOutlinePaint.alpha = ((1f - dropDarkAlpha) * 56f).toInt().coerceIn(0, 255)
        nc.drawCircle(cx, cy, radius * scale, cache.ballOutlinePaint)
    }
}

private fun drawSphericalCap(
    nc: AndroidCanvas,
    cache: PoolTableRenderCache,
    nx: Float,
    ny: Float,
    nz: Float,
    radius: Float
) {
    val h = STRIPE_CAP_H
    val rc = STRIPE_CAP_RC
    if (nz <= -rc + 1e-4f) return

    val pXY = hypot(nx, ny)
    if (nz >= rc - 1e-4f || pXY < 1e-4f) {
        if (nz <= 0f) return
        val capSave = nc.save()
        if (pXY >= 1e-4f) {
            nc.rotate(Math.toDegrees(atan2(-ny.toDouble(), nx.toDouble())).toFloat())
        }
        val uc = h * pXY * radius
        val semiU = rc * nz * radius
        val semiV = rc * radius
        cache.tmpRectF.set(uc - semiU, -semiV, uc + semiU, semiV)
        nc.drawOval(cache.tmpRectF, cache.ivoryCapFillPaint)
        nc.drawOval(cache.tmpRectF, cache.stripeSeamPaint)
        nc.restoreToCount(capSave)
        return
    }

    val capSave = nc.save()
    nc.rotate(Math.toDegrees(atan2(-ny.toDouble(), nx.toDouble())).toFloat())
    val k = ((h * nz) / (rc * pXY)).coerceIn(-1f, 1f)
    val t0 = acos(k)
    val tEnd = (2.0 * PI).toFloat() - t0
    val uHit = (h / pXY).coerceIn(-1f, 1f) * radius
    val capPath = cache.nativeCapPath
    val seamPath = cache.nativeSeamPath
    capPath.reset()
    seamPath.reset()

    val dt = (tEnd - t0) / CAP_ARC_STEPS.toFloat()
    for (i in 0..CAP_ARC_STEPS) {
        val t = t0 + dt * i
        val u = (h * pXY + rc * nz * cos(t)) * radius
        val v = (rc * sin(t)) * radius
        if (i == 0) {
            capPath.moveTo(u, v)
            seamPath.moveTo(u, v)
        } else {
            capPath.lineTo(u, v)
            seamPath.lineTo(u, v)
        }
    }
    val padR = radius * 1.35f
    capPath.lineTo(uHit, -padR)
    capPath.lineTo(padR, -padR)
    capPath.lineTo(padR, padR)
    capPath.lineTo(uHit, padR)
    capPath.close()

    nc.drawPath(capPath, cache.ivoryCapFillPaint)
    nc.drawPath(seamPath, cache.stripeSeamPaint)
    nc.restoreToCount(capSave)
}

private fun drawCueProCupDot(
    nc: AndroidCanvas,
    cache: PoolTableRenderCache,
    dx: Float,
    dy: Float,
    dz: Float,
    radius: Float,
    baseAlpha: Float
) {
    if (dz <= 0.08f) return
    val edgeFade = ((dz - 0.08f) / 0.18f).coerceIn(0f, 1f)
    val alphaInt = (baseAlpha * edgeFade * 255f).toInt().coerceIn(0, 255)
    if (alphaInt <= 2) return
    val dotR = radius * 0.125f
    val cx = dx * radius * 0.93f
    val cy = -dy * radius * 0.93f
    val pXY = hypot(dx, dy)
    val s = nc.save()
    nc.translate(cx, cy)
    if (pXY > 1e-4f) {
        nc.rotate(Math.toDegrees(atan2(-dy.toDouble(), dx.toDouble())).toFloat())
    }
    cache.tmpRectF.set(-dotR * dz, -dotR, dotR * dz, dotR)
    cache.cueDotPaint.alpha = alphaInt
    nc.drawOval(cache.tmpRectF, cache.cueDotPaint)
    nc.restoreToCount(s)
}

private fun drawParticles(
    nc: AndroidCanvas,
    cache: PoolTableRenderCache,
    visualState: Pool3dVisualState,
    feltLeft: Float,
    feltTop: Float,
    scaleX: Float,
    scaleY: Float,
    ballR: Float
) {
    val fillPaint = cache.particleFillPaint
    val ringPaint = cache.particleRingPaint
    for (i in 0 until MAX_PARTICLES) {
        if (!visualState.pActive[i]) continue
        val life = visualState.pLife[i]
        if (life <= 0f) continue
        val t = (visualState.pAge[i] / life).coerceIn(0f, 1f)
        val invT = 1f - t
        val sx = feltLeft + visualState.pXFp[i] * scaleX
        val sy = feltTop + visualState.pYFp[i] * scaleY
        val baseSize = visualState.pSize[i] * ballR
        when (visualState.pKind[i]) {
            PARTICLE_CHALK -> {
                val r = baseSize * (0.75f + 1.15f * t)
                val a = (invT * invT * 112f).toInt().coerceIn(0, 255)
                fillPaint.color = argb(a, 118, 190, 242)
                nc.drawCircle(sx, sy, r, fillPaint)
            }
            PARTICLE_IMPACT_SPARK -> {
                val r = baseSize * (1f - 0.55f * t)
                val a = (invT * 212f).toInt().coerceIn(0, 255)
                fillPaint.color = argb(a, 255, 248, 224)
                nc.drawCircle(sx, sy, r, fillPaint)
            }
            PARTICLE_IMPACT_RING -> {
                val ease = 1f - invT * invT
                val r = baseSize + (visualState.pRingMaxR[i] * ballR - baseSize) * ease
                val a = (invT * invT * 148f).toInt().coerceIn(0, 255)
                ringPaint.color = argb(a, 255, 244, 212)
                ringPaint.strokeWidth = (ballR * 0.11f * (1f - 0.6f * t)).coerceAtLeast(0.75f)
                nc.drawCircle(sx, sy, r, ringPaint)
            }
            else -> {
                val r = baseSize * (0.70f + 0.90f * t)
                val a = (invT * invT * 92f).toInt().coerceIn(0, 255)
                fillPaint.color = argb(a, 166, 232, 194)
                nc.drawCircle(sx, sy, r, fillPaint)
            }
        }
    }
}

@Composable
private fun poolFoulLabel(foul: String?): String = when (foul) {
    PoolFoulReason.SCRATCH -> stringResource(R.string.pool8_foul_scratch)
    PoolFoulReason.NO_BALL_HIT -> stringResource(R.string.pool8_foul_no_hit)
    PoolFoulReason.WRONG_BALL_FIRST -> stringResource(R.string.pool8_foul_wrong_ball)
    PoolFoulReason.NO_RAIL -> stringResource(R.string.pool8_foul_no_rail)
    else -> stringResource(R.string.pool8_foul_generic)
}

@Composable
private fun poolWinReasonLabel(reason: String?): String = when (reason) {
    PoolWinReason.POCKETED_8BALL -> stringResource(R.string.pool8_win_pocketed)
    PoolWinReason.EARLY_8BALL -> stringResource(R.string.pool8_win_early_8)
    PoolWinReason.SCRATCH_ON_8BALL -> stringResource(R.string.pool8_win_scratch_8)
    PoolWinReason.FOUL_ON_8BALL -> stringResource(R.string.pool8_win_foul_8)
    PoolWinReason.WRONG_POCKET_8BALL -> stringResource(R.string.pool8_win_wrong_pocket)
    PoolWinReason.SCRATCH_ON_BREAK_8BALL -> stringResource(R.string.pool8_win_break_scratch_8)
    else -> stringResource(R.string.pool8_match_finished)
}
