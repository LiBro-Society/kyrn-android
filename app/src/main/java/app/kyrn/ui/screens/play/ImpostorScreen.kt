package app.kyrn.ui.screens.play

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kyrn.R
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameTransport
import app.kyrn.play.core.PlayStatsSnapshot
import app.kyrn.play.impostor.ImpostorEngine
import app.kyrn.play.impostor.ImpostorPhase
import app.kyrn.play.impostor.ImpostorPrivateRole
import app.kyrn.play.impostor.ImpostorProtocol
import app.kyrn.play.impostor.ImpostorReveal
import app.kyrn.play.impostor.ImpostorRole
import app.kyrn.play.impostor.ImpostorState
import app.kyrn.play.impostor.ImpostorWordDecks
import app.kyrn.shell.AppTheme
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.AppTextButton
import app.kyrn.ui.kit.Avatar
import app.kyrn.ui.kit.BackButton
import app.kyrn.ui.kit.PrimaryButton
import app.kyrn.ui.kit.SecondaryButton
import app.kyrn.ui.kit.icons.AppIcons
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private val CrewEmeraldBright = Color(0xFF2DD4BF)
private val CrewEmeraldCore = Color(0xFF10B981)
private val CrewEmeraldDeep = Color(0xFF062321)
private val CrewEmeraldMid = Color(0xFF0B3432)
private val CrewEmeraldEdge = Color(0xFF04171A)
private val CrewTextTint = Color(0xFFECFEFF)

private val ImpostorCrimsonBright = Color(0xFFFB7185)
private val ImpostorCrimsonCore = Color(0xFFEF4444)
private val ImpostorCrimsonDeep = Color(0xFF2B0810)
private val ImpostorCrimsonMid = Color(0xFF42101B)
private val ImpostorCrimsonEdge = Color(0xFF1A050A)
private val ImpostorTextTint = Color(0xFFFFF1F2)

private val VaultObsidianTop = Color(0xFF1A2230)
private val VaultObsidianMid = Color(0xFF101620)
private val VaultObsidianBot = Color(0xFF090D14)
private val VaultRimSilver = Color(0xFF94A3B8)
private val VaultGlowCyan = Color(0xFF60A5FA)

private fun performConfirmHaptic(view: View) {
    val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        HapticFeedbackConstants.CONFIRM
    } else {
        HapticFeedbackConstants.LONG_PRESS
    }
    view.performHapticFeedback(constant)
}

private fun performRejectHaptic(view: View) {
    val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        HapticFeedbackConstants.REJECT
    } else {
        HapticFeedbackConstants.LONG_PRESS
    }
    view.performHapticFeedback(constant)
}

@Composable
fun ImpostorScreen(
    session: GameSession,
    ownerPubkey: String,
    privateRole: ImpostorPrivateRole?,
    hasHostSecretForRound: Boolean,
    playerName: (String) -> String,
    busy: Boolean,
    onJoin: () -> Unit,
    onStartAndDeal: (deckId: String, impostorCount: Int) -> Unit,
    onSubmitClue: (String) -> Unit,
    onVote: (String) -> Unit,
    onReveal: () -> Unit,
    onNextRound: () -> Unit,
    onLeave: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    stats: PlayStatsSnapshot = PlayStatsSnapshot.EMPTY
) {
    val c = AppTheme.colors
    val view = LocalView.current
    val normOwner = ownerPubkey.trim().lowercase()
    val isHost = session.hostPubkey == normOwner
    val isJoined = normOwner in session.players
    val state = remember(session.stateJson) {
        session.stateJson?.let(ImpostorEngine::decodeState) ?: ImpostorState()
    }

    var selectedDeckId by remember(session.sessionId) { mutableStateOf(ImpostorWordDecks.RANDOM_DECK_ID) }
    var selectedImpostors by remember(session.sessionId) { mutableIntStateOf(1) }
    var peekRole by remember(session.sessionId, state.round, state.phase) { mutableStateOf(false) }
    var clueDraft by remember(session.sessionId, state.round) { mutableStateOf("") }
    var confirmLeave by remember(session.sessionId) { mutableStateOf(false) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                peekRole = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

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
            .imePadding()
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(54.dp)
                .padding(start = 4.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BackButton(
                contentDescription = stringResource(R.string.play_back_cd),
                onClick = onBack
            )
            Column(Modifier.weight(1f).padding(start = 4.dp, end = 8.dp)) {
                Text(
                    text = session.game.displayName,
                    style = AppTheme.type.title3,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "$transportLabel · ${stringResource(R.string.impostor_round_label, state.round)}",
                    style = AppTheme.type.micro,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            PlayLiveH2HPill(
                game = GameKind.IMPOSTOR,
                isBotMode = false,
                session = session,
                ownerPubkey = ownerPubkey,
                stats = stats,
                forceGroup = true
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            when {
                session.status.isTerminal -> {
                    item(key = "terminal") {
                        TerminalCard(
                            status = session.status,
                            stats = stats,
                            onBack = onBack
                        )
                    }
                }
                session.status == GameSessionStatus.ACTIVE && !isJoined -> {
                    item(key = "not_in_round") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(c.surface)
                                .border(1.dp, c.line, RoundedCornerShape(16.dp))
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.impostor_not_in_round_title),
                                style = AppTheme.type.title3,
                                color = c.text
                            )
                            Text(
                                text = stringResource(R.string.impostor_not_in_round_body),
                                style = AppTheme.type.small,
                                color = c.muted
                            )
                            PrimaryButton(
                                text = stringResource(R.string.impostor_back_to_play),
                                onClick = onBack,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
                session.status == GameSessionStatus.LOBBY -> {
                    item(key = "lobby_players") {
                        PlayersListCard(
                            title = stringResource(R.string.impostor_lobby_title),
                            players = session.players,
                            hostPubkey = session.hostPubkey,
                            ownerPubkey = normOwner,
                            playerName = playerName
                        )
                    }
                    if (isHost) {
                        item(key = "deal_options") {
                            DealOptionsCard(
                                selectedDeckId = selectedDeckId,
                                onSelectDeck = { selectedDeckId = it },
                                allowTwoImpostors = session.players.size >= ImpostorProtocol.TWO_IMPOSTOR_MIN_PLAYERS,
                                selectedImpostors = selectedImpostors.coerceAtMost(
                                    if (session.players.size >= ImpostorProtocol.TWO_IMPOSTOR_MIN_PLAYERS) 2 else 1
                                ),
                                onSelectImpostors = { selectedImpostors = it }
                            )
                        }
                    }
                    item(key = "lobby_actions") {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (!isJoined) {
                                PrimaryButton(
                                    text = stringResource(R.string.impostor_join_button),
                                    onClick = onJoin,
                                    enabled = !busy,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else if (isHost) {
                                val canStart = session.players.size >= ImpostorProtocol.MIN_PLAYERS
                                if (!canStart) {
                                    Text(
                                        text = stringResource(R.string.impostor_lobby_need_more, ImpostorProtocol.MIN_PLAYERS),
                                        style = AppTheme.type.caption,
                                        color = c.muted
                                    )
                                    val hintRes = when (session.transport) {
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
                                PrimaryButton(
                                    text = stringResource(R.string.impostor_start_deal_button),
                                    onClick = {
                                        val count = if (session.players.size >= ImpostorProtocol.TWO_IMPOSTOR_MIN_PLAYERS) {
                                            selectedImpostors
                                        } else 1
                                        performConfirmHaptic(view)
                                        onStartAndDeal(selectedDeckId, count)
                                    },
                                    enabled = canStart && !busy,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                Text(
                                    text = stringResource(R.string.impostor_waiting_host_start),
                                    style = AppTheme.type.caption,
                                    color = c.muted
                                )
                            }
                            LeaveButton(
                                confirmLeave = confirmLeave,
                                enabled = !busy,
                                onClick = {
                                    if (confirmLeave) {
                                        onLeave()
                                    } else {
                                        confirmLeave = true
                                    }
                                }
                            )
                        }
                    }
                }
                state.phase == ImpostorPhase.WAITING_DEAL -> {
                    item(key = "waiting_players") {
                        PlayersListCard(
                            title = stringResource(R.string.impostor_round_label, state.round),
                            players = session.players,
                            hostPubkey = session.hostPubkey,
                            ownerPubkey = normOwner,
                            playerName = playerName
                        )
                    }
                    if (isHost) {
                        item(key = "round_deal_options") {
                            DealOptionsCard(
                                selectedDeckId = selectedDeckId,
                                onSelectDeck = { selectedDeckId = it },
                                allowTwoImpostors = session.players.size >= ImpostorProtocol.TWO_IMPOSTOR_MIN_PLAYERS,
                                selectedImpostors = selectedImpostors.coerceAtMost(
                                    if (session.players.size >= ImpostorProtocol.TWO_IMPOSTOR_MIN_PLAYERS) 2 else 1
                                ),
                                onSelectImpostors = { selectedImpostors = it }
                            )
                        }
                        item(key = "deal_round_cta") {
                            PrimaryButton(
                                text = stringResource(R.string.impostor_deal_round_button, state.round),
                                onClick = {
                                    val count = if (session.players.size >= ImpostorProtocol.TWO_IMPOSTOR_MIN_PLAYERS) {
                                        selectedImpostors
                                    } else 1
                                    performConfirmHaptic(view)
                                    onStartAndDeal(selectedDeckId, count)
                                },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    } else {
                        item(key = "waiting_host_deal") {
                            Text(
                                text = stringResource(R.string.impostor_waiting_host_deal),
                                style = AppTheme.type.small,
                                color = c.muted,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
                            )
                        }
                    }
                    item(key = "waiting_leave") {
                        LeaveButton(
                            confirmLeave = confirmLeave,
                            enabled = !busy,
                            onClick = {
                                if (confirmLeave) onLeave() else confirmLeave = true
                            }
                        )
                    }
                }
                state.phase == ImpostorPhase.CLUES && state.activeCluePlayer(session.players) != null -> {
                    val activePlayer = state.activeCluePlayer(session.players)
                    val isMyTurn = activePlayer == normOwner
                    val roleForRound = privateRole?.takeIf { it.round == state.round }
                    item(key = "secret_role_card") {
                        SecretRoleCard(
                            role = roleForRound,
                            peeked = peekRole,
                            onTogglePeek = {
                                val nextPeek = !peekRole
                                when {
                                    !nextPeek -> view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    roleForRound?.role == ImpostorRole.IMPOSTOR -> performRejectHaptic(view)
                                    else -> performConfirmHaptic(view)
                                }
                                peekRole = nextPeek
                            }
                        )
                    }
                    item(key = "clues_list") {
                        CluesCard(
                            state = state,
                            activePlayers = session.players,
                            ownerPubkey = normOwner,
                            activeCluePlayer = activePlayer,
                            votes = emptyMap(),
                            myVote = null,
                            isVotingPhase = false,
                            playerName = playerName
                        )
                    }
                    if (isMyTurn) {
                        item(key = "clue_input") {
                            ClueInputCard(
                                draft = clueDraft,
                                onDraftChange = {
                                    if (it.length <= ImpostorProtocol.MAX_CLUE_CHARS) clueDraft = it
                                },
                                busy = busy,
                                onSubmit = {
                                    if (!busy) {
                                        val clean = ImpostorEngine.sanitizeAndValidateClue(clueDraft)
                                        if (clean != null) {
                                            performConfirmHaptic(view)
                                            onSubmitClue(clean)
                                            clueDraft = ""
                                        }
                                    }
                                }
                            )
                        }
                    }
                    item(key = "clue_leave") {
                        LeaveButton(
                            confirmLeave = confirmLeave,
                            enabled = !busy,
                            onClick = {
                                if (confirmLeave) onLeave() else confirmLeave = true
                            }
                        )
                    }
                }
                state.phase == ImpostorPhase.VOTING ||
                    (state.phase == ImpostorPhase.CLUES && state.activeCluePlayer(session.players) == null) -> {
                    val myVote = state.votes[normOwner]
                    val allVoted = state.allActivePlayersVoted(session.players)
                    val roleForRound = privateRole?.takeIf { it.round == state.round }
                    item(key = "vote_secret_card") {
                        SecretRoleCard(
                            role = roleForRound,
                            peeked = peekRole,
                            onTogglePeek = {
                                val nextPeek = !peekRole
                                when {
                                    !nextPeek -> view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    roleForRound?.role == ImpostorRole.IMPOSTOR -> performRejectHaptic(view)
                                    else -> performConfirmHaptic(view)
                                }
                                peekRole = nextPeek
                            }
                        )
                    }
                    item(key = "vote_clues_recap") {
                        CluesCard(
                            state = state,
                            activePlayers = session.players,
                            ownerPubkey = normOwner,
                            activeCluePlayer = null,
                            votes = state.votes,
                            myVote = myVote,
                            isVotingPhase = true,
                            playerName = playerName
                        )
                    }
                    item(key = "voting_card") {
                        VotingCard(
                            players = session.players,
                            ownerPubkey = normOwner,
                            votes = state.votes,
                            myVote = myVote,
                            busy = busy,
                            playerName = playerName,
                            onVote = { target ->
                                performConfirmHaptic(view)
                                onVote(target)
                            }
                        )
                    }
                    if (isHost && allVoted) {
                        item(key = "reveal_action") {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (!hasHostSecretForRound) {
                                    Text(
                                        text = stringResource(R.string.impostor_reveal_unavailable),
                                        style = AppTheme.type.caption,
                                        color = c.warn
                                    )
                                }
                                PrimaryButton(
                                    text = stringResource(R.string.impostor_reveal_button),
                                    onClick = {
                                        performConfirmHaptic(view)
                                        onReveal()
                                    },
                                    enabled = !busy && hasHostSecretForRound,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    } else if (!isHost && allVoted) {
                        item(key = "waiting_host_reveal") {
                            Text(
                                text = stringResource(R.string.impostor_waiting_host_reveal),
                                style = AppTheme.type.caption,
                                color = c.muted,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                            )
                        }
                    }
                    item(key = "vote_leave") {
                        LeaveButton(
                            confirmLeave = confirmLeave,
                            enabled = !busy,
                            onClick = {
                                if (confirmLeave) onLeave() else confirmLeave = true
                            }
                        )
                    }
                }
                state.phase == ImpostorPhase.REVEALED && state.reveal != null -> {
                    item(key = "reveal_summary") {
                        val reveal = state.reveal
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            RevealSummaryCard(
                                reveal = reveal,
                                revealKey = "${session.sessionId}:${state.round}:${reveal.winner}",
                                ownerPubkey = normOwner,
                                privateRole = privateRole?.takeIf { it.round == state.round },
                                playerName = playerName
                            )
                            val r = stats.vsGroup(GameKind.IMPOSTOR)
                            if (r.total > 0) {
                                Text(
                                    text = stringResource(R.string.play_group_record_banner, r.wins, r.losses),
                                    style = AppTheme.type.captionSemi,
                                    color = c.accent,
                                    modifier = Modifier.padding(horizontal = 4.dp)
                                )
                            }
                        }
                    }
                    item(key = "reveal_actions") {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (isHost) {
                                PrimaryButton(
                                    text = stringResource(R.string.impostor_next_round_button),
                                    onClick = onNextRound,
                                    enabled = !busy,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                Text(
                                    text = stringResource(R.string.impostor_waiting_host_next_round),
                                    style = AppTheme.type.caption,
                                    color = c.muted
                                )
                            }
                            LeaveButton(
                                confirmLeave = confirmLeave,
                                enabled = !busy,
                                onClick = {
                                    if (confirmLeave) onLeave() else confirmLeave = true
                                }
                            )
                        }
                    }
                }
            }

            item(key = "bottom_space") { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun PlayersListCard(
    title: String,
    players: List<String>,
    hostPubkey: String,
    ownerPubkey: String,
    playerName: (String) -> String
) {
    val c = AppTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.surface, RoundedCornerShape(18.dp))
            .border(1.dp, c.line, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(title, style = AppTheme.type.name, color = c.text)
        players.forEach { pk ->
            val label = playerName(pk)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Avatar(pubkey = pk, name = label, size = 34.dp)
                Text(
                    text = label,
                    style = AppTheme.type.bodyMedium,
                    color = c.text,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (pk == hostPubkey) {
                    BadgePill(stringResource(R.string.impostor_host_tag), accent = true)
                }
                if (pk == ownerPubkey) {
                    BadgePill(stringResource(R.string.impostor_you_tag), accent = false)
                }
            }
        }
    }
}

@Composable
private fun DealOptionsCard(
    selectedDeckId: String,
    onSelectDeck: (String) -> Unit,
    allowTwoImpostors: Boolean,
    selectedImpostors: Int,
    onSelectImpostors: (Int) -> Unit
) {
    val c = AppTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.surface, RoundedCornerShape(18.dp))
            .border(1.dp, c.line, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(stringResource(R.string.impostor_category_label), style = AppTheme.type.bodySemi, color = c.text)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item(key = ImpostorWordDecks.RANDOM_DECK_ID) {
                ChipPill(
                    label = stringResource(R.string.impostor_category_random),
                    selected = selectedDeckId == ImpostorWordDecks.RANDOM_DECK_ID,
                    onClick = { onSelectDeck(ImpostorWordDecks.RANDOM_DECK_ID) }
                )
            }
            items(ImpostorWordDecks.allDecks(), key = { it.id }) { deck ->
                ChipPill(
                    label = deck.label,
                    selected = selectedDeckId == deck.id,
                    onClick = { onSelectDeck(deck.id) }
                )
            }
        }

        if (allowTwoImpostors) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    stringResource(R.string.impostor_impostor_count_label),
                    style = AppTheme.type.bodySemi,
                    color = c.text
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChipPill(
                        label = stringResource(R.string.impostor_impostor_count_one),
                        selected = selectedImpostors == 1,
                        onClick = { onSelectImpostors(1) }
                    )
                    ChipPill(
                        label = stringResource(R.string.impostor_impostor_count_two),
                        selected = selectedImpostors == 2,
                        onClick = { onSelectImpostors(2) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SecretRoleCard(
    role: ImpostorPrivateRole?,
    peeked: Boolean,
    onTogglePeek: () -> Unit
) {
    val c = AppTheme.colors
    val density = LocalDensity.current.density
    val cardShape = remember { RoundedCornerShape(22.dp) }
    val roleStateDesc = stringResource(
        if (peeked) R.string.impostor_role_state_revealed else R.string.impostor_role_state_hidden
    )

    val flipAngle by animateFloatAsState(
        targetValue = if (peeked) 180f else 0f,
        animationSpec = spring(
            dampingRatio = 0.78f,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "impostor_role_flip"
    )
    val showBack = flipAngle > 90f
    val midFlipScale = 1f - 0.04f * kotlin.math.abs(sin(Math.toRadians(flipAngle.toDouble()))).toFloat()
    val elevationPx = with(LocalDensity.current) { (if (c.isDark) 14.dp else 10.dp).toPx() }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { stateDescription = roleStateDesc }
            .clickable(role = Role.Button, onClick = onTogglePeek)
            .graphicsLayer {
                rotationY = if (showBack) flipAngle - 180f else flipAngle
                cameraDistance = 14f * density
                scaleX = midFlipScale
                scaleY = midFlipScale
                shape = cardShape
                clip = true
                shadowElevation = elevationPx
            }
            .heightIn(min = 212.dp)
    ) {
        if (!showBack) {
            SecretRoleFrontFace()
        } else {
            SecretRoleBackFace(role = role)
        }
    }
}

@Composable
private fun SecretRoleFrontFace(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 212.dp)
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            val cx = w / 2f
            val cy = h / 2f
            val corner = 22.dp.toPx()

            drawRect(
                brush = Brush.linearGradient(
                    colors = listOf(VaultObsidianTop, VaultObsidianMid, VaultObsidianBot),
                    start = Offset(0f, 0f),
                    end = Offset(w, h)
                )
            )

            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(
                        VaultGlowCyan.copy(alpha = 0.20f),
                        VaultGlowCyan.copy(alpha = 0.05f),
                        Color.Transparent
                    ),
                    center = Offset(cx, h * 0.42f),
                    radius = w * 0.62f
                )
            )

            val step = 18.dp.toPx()
            val weaveColor = Color.White.copy(alpha = 0.032f)
            var x = -h
            while (x < w + h) {
                drawLine(weaveColor, Offset(x, 0f), Offset(x + h, h), strokeWidth = 1f)
                drawLine(weaveColor, Offset(x + h, 0f), Offset(x, h), strokeWidth = 1f)
                x += step
            }

            val sealCenter = Offset(cx, h * 0.41f)
            drawCircle(
                color = VaultRimSilver.copy(alpha = 0.14f),
                radius = 58.dp.toPx(),
                center = sealCenter,
                style = Stroke(width = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f)))
            )
            drawCircle(
                color = VaultGlowCyan.copy(alpha = 0.18f),
                radius = 42.dp.toPx(),
                center = sealCenter,
                style = Stroke(width = 1.dp.toPx())
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(VaultGlowCyan.copy(alpha = 0.28f), Color.Transparent),
                    center = sealCenter,
                    radius = 36.dp.toPx()
                ),
                radius = 36.dp.toPx(),
                center = sealCenter
            )

            drawCornerBrackets(
                inset = 12.dp.toPx(),
                arm = 11.dp.toPx(),
                color = VaultRimSilver.copy(alpha = 0.36f),
                strokeWidth = 1.5.dp.toPx()
            )

            drawRoundRect(
                brush = Brush.linearGradient(
                    colors = listOf(
                        VaultRimSilver.copy(alpha = 0.58f),
                        VaultRimSilver.copy(alpha = 0.18f),
                        VaultGlowCyan.copy(alpha = 0.38f)
                    ),
                    start = Offset(0f, 0f),
                    end = Offset(w, h)
                ),
                topLeft = Offset(1.dp.toPx(), 1.dp.toPx()),
                size = Size(w - 2.dp.toPx(), h - 2.dp.toPx()),
                cornerRadius = CornerRadius(corner, corner),
                style = Stroke(width = 1.4.dp.toPx())
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 212.dp)
                .padding(horizontal = 20.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = stringResource(R.string.impostor_role_card_title).uppercase(),
                style = AppTheme.type.badge.copy(letterSpacing = 1.4.sp),
                color = VaultRimSilver.copy(alpha = 0.92f)
            )
            Spacer(Modifier.height(14.dp))
            Canvas(modifier = Modifier.size(46.dp)) {
                val cx = size.width / 2f
                val cy = size.height / 2f
                val rx = size.width * 0.44f
                val ry = size.height * 0.28f
                val eyePath = Path().apply {
                    moveTo(cx - rx, cy)
                    quadraticTo(cx, cy - ry * 1.55f, cx + rx, cy)
                    quadraticTo(cx, cy + ry * 1.55f, cx - rx, cy)
                    close()
                }
                drawPath(eyePath, color = VaultObsidianBot.copy(alpha = 0.72f))
                drawPath(
                    eyePath,
                    brush = Brush.linearGradient(listOf(Color(0xFF93C5FD), VaultRimSilver)),
                    style = Stroke(width = 2.dp.toPx(), join = StrokeJoin.Round)
                )
                drawCircle(
                    color = VaultGlowCyan,
                    radius = size.minDimension * 0.16f,
                    center = Offset(cx, cy),
                    style = Stroke(width = 1.8.dp.toPx())
                )
                drawCircle(
                    color = Color(0xFFBFDBFE),
                    radius = size.minDimension * 0.068f,
                    center = Offset(cx, cy)
                )
                drawLine(
                    color = Color(0xFF93C5FD).copy(alpha = 0.85f),
                    start = Offset(cx, cy + 4.dp.toPx()),
                    end = Offset(cx, cy + 9.dp.toPx()),
                    strokeWidth = 1.8.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
            Spacer(Modifier.height(14.dp))
            Text(
                text = stringResource(R.string.impostor_role_hidden_prompt),
                style = AppTheme.type.bodySemi,
                color = Color(0xFFF1F5F9),
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun SecretRoleBackFace(
    role: ImpostorPrivateRole?,
    modifier: Modifier = Modifier
) {
    val isImpostor = role?.role == ImpostorRole.IMPOSTOR
    val isCrew = role?.role == ImpostorRole.CREW
    val infinite = rememberInfiniteTransition(label = "role_back_fx")
    val pulse by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "role_pulse"
    )
    val sheen by infinite.animateFloat(
        initialValue = -0.35f,
        targetValue = 1.35f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "role_sheen"
    )

    val topCol = when {
        isImpostor -> ImpostorCrimsonMid
        isCrew -> CrewEmeraldMid
        else -> VaultObsidianTop
    }
    val midCol = when {
        isImpostor -> ImpostorCrimsonDeep
        isCrew -> CrewEmeraldDeep
        else -> VaultObsidianMid
    }
    val botCol = when {
        isImpostor -> ImpostorCrimsonEdge
        isCrew -> CrewEmeraldEdge
        else -> VaultObsidianBot
    }
    val rimCol = when {
        isImpostor -> ImpostorCrimsonBright
        isCrew -> CrewEmeraldBright
        else -> VaultRimSilver
    }
    val glowCol = when {
        isImpostor -> ImpostorCrimsonCore
        isCrew -> CrewEmeraldCore
        else -> VaultGlowCyan
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 212.dp)
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            val cx = w / 2f
            val corner = 22.dp.toPx()

            drawRect(
                brush = Brush.linearGradient(
                    colors = listOf(topCol, midCol, botCol),
                    start = Offset(0f, 0f),
                    end = Offset(w, h)
                )
            )

            val glowAlpha = if (isImpostor) 0.22f + 0.16f * pulse else 0.18f + 0.10f * pulse
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(glowCol.copy(alpha = glowAlpha), Color.Transparent),
                    center = Offset(cx, h * 0.45f),
                    radius = w * 0.65f
                )
            )

            val stripeStep = 22.dp.toPx()
            val patternAlpha = if (isImpostor) 0.05f else 0.036f
            var x = -h
            while (x < w + h) {
                drawLine(
                    color = rimCol.copy(alpha = patternAlpha),
                    start = Offset(x, 0f),
                    end = Offset(x + h * 0.8f, h),
                    strokeWidth = if (isImpostor) 2.dp.toPx() else 1.dp.toPx()
                )
                if (!isImpostor) {
                    drawLine(
                        color = rimCol.copy(alpha = patternAlpha),
                        start = Offset(x + h * 0.8f, 0f),
                        end = Offset(x, h),
                        strokeWidth = 1.dp.toPx()
                    )
                }
                x += stripeStep
            }

            val sheenX = sheen * w
            val sheenWidth = w * 0.28f
            clipRect {
                drawRect(
                    brush = Brush.linearGradient(
                        colors = listOf(
                            Color.Transparent,
                            Color.White.copy(alpha = 0.09f),
                            Color.White.copy(alpha = 0.02f),
                            Color.Transparent
                        ),
                        start = Offset(sheenX - sheenWidth, 0f),
                        end = Offset(sheenX + sheenWidth, h)
                    )
                )
            }

            drawCornerBrackets(
                inset = 12.dp.toPx(),
                arm = 11.dp.toPx(),
                color = rimCol.copy(alpha = if (isImpostor) 0.55f + 0.2f * pulse else 0.45f),
                strokeWidth = 1.6.dp.toPx()
            )

            drawRoundRect(
                brush = Brush.linearGradient(
                    colors = listOf(
                        rimCol.copy(alpha = 0.90f),
                        glowCol.copy(alpha = 0.40f),
                        rimCol.copy(alpha = 0.78f)
                    ),
                    start = Offset(0f, 0f),
                    end = Offset(w, h)
                ),
                topLeft = Offset(1.dp.toPx(), 1.dp.toPx()),
                size = Size(w - 2.dp.toPx(), h - 2.dp.toPx()),
                cornerRadius = CornerRadius(corner, corner),
                style = Stroke(width = 1.8.dp.toPx())
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 212.dp)
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = stringResource(R.string.impostor_role_card_title).uppercase(),
                style = AppTheme.type.badge.copy(letterSpacing = 1.2.sp),
                color = rimCol.copy(alpha = 0.85f)
            )
            Spacer(Modifier.height(8.dp))

            when {
                role == null -> {
                    Text(
                        text = stringResource(R.string.impostor_role_waiting),
                        style = AppTheme.type.small,
                        color = Color(0xFFE2E8F0),
                        textAlign = TextAlign.Center
                    )
                }
                role.role == ImpostorRole.IMPOSTOR -> {
                    val deckLabel = ImpostorWordDecks.deckById(role.deckId)?.label ?: role.deckId
                    Canvas(modifier = Modifier.size(34.dp)) {
                        val cx = size.width / 2f
                        val cy = size.height / 2f
                        val r = size.minDimension * 0.44f
                        val diamond = Path().apply {
                            moveTo(cx, cy - r)
                            lineTo(cx + r, cy)
                            lineTo(cx, cy + r)
                            lineTo(cx - r, cy)
                            close()
                        }
                        drawPath(diamond, color = ImpostorCrimsonCore.copy(alpha = 0.24f))
                        drawPath(
                            diamond,
                            color = ImpostorCrimsonBright,
                            style = Stroke(width = 1.8.dp.toPx(), join = StrokeJoin.Round)
                        )
                        drawLine(
                            color = ImpostorTextTint,
                            start = Offset(cx, cy - r * 0.40f),
                            end = Offset(cx, cy + r * 0.14f),
                            strokeWidth = 2.2.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                        drawCircle(
                            color = ImpostorTextTint,
                            radius = 1.8.dp.toPx(),
                            center = Offset(cx, cy + r * 0.42f)
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.impostor_role_impostor).uppercase(),
                        style = AppTheme.type.title1.copy(letterSpacing = 1.5.sp),
                        color = ImpostorCrimsonBright
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "${stringResource(R.string.impostor_category_label)}: $deckLabel",
                        style = AppTheme.type.smallSemi,
                        color = ImpostorTextTint
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.impostor_role_impostor_hint),
                        style = AppTheme.type.caption,
                        color = Color(0xFFFECDD3),
                        textAlign = TextAlign.Center
                    )
                }
                else -> {
                    val deckLabel = ImpostorWordDecks.deckById(role.deckId)?.label ?: role.deckId
                    val word = role.wordIndex?.let { ImpostorWordDecks.wordAt(role.deckId, it) } ?: "—"
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AppIcon(AppIcons.ShieldCheck, tint = CrewEmeraldBright, size = 16.dp)
                        Text(
                            text = stringResource(R.string.impostor_role_crew).uppercase(),
                            style = AppTheme.type.smallBold.copy(letterSpacing = 1.2.sp),
                            color = CrewEmeraldBright
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "${stringResource(R.string.impostor_category_label)}: $deckLabel",
                        style = AppTheme.type.caption,
                        color = Color(0xFFA7F3D0)
                    )
                    Spacer(Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xFF031413).copy(alpha = 0.68f))
                            .border(
                                width = 1.2.dp,
                                brush = Brush.verticalGradient(
                                    listOf(
                                        CrewEmeraldBright.copy(alpha = 0.62f),
                                        CrewEmeraldCore.copy(alpha = 0.22f)
                                    )
                                ),
                                shape = RoundedCornerShape(14.dp)
                            )
                            .padding(horizontal = 24.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = word,
                            style = AppTheme.type.title1.copy(letterSpacing = 0.5.sp),
                            color = CrewTextTint,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.impostor_role_tap_hide),
                style = AppTheme.type.micro,
                color = Color.White.copy(alpha = 0.62f)
            )
        }
    }
}

private fun DrawScope.drawCornerBrackets(
    inset: Float,
    arm: Float,
    color: Color,
    strokeWidth: Float
) {
    val w = size.width
    val h = size.height
    drawLine(color, Offset(inset, inset), Offset(inset + arm, inset), strokeWidth, StrokeCap.Round)
    drawLine(color, Offset(inset, inset), Offset(inset, inset + arm), strokeWidth, StrokeCap.Round)
    drawLine(color, Offset(w - inset - arm, inset), Offset(w - inset, inset), strokeWidth, StrokeCap.Round)
    drawLine(color, Offset(w - inset, inset), Offset(w - inset, inset + arm), strokeWidth, StrokeCap.Round)
    drawLine(color, Offset(inset, h - inset - arm), Offset(inset, h - inset), strokeWidth, StrokeCap.Round)
    drawLine(color, Offset(inset, h - inset), Offset(inset + arm, h - inset), strokeWidth, StrokeCap.Round)
    drawLine(color, Offset(w - inset - arm, h - inset), Offset(w - inset, h - inset), strokeWidth, StrokeCap.Round)
    drawLine(color, Offset(w - inset, h - inset - arm), Offset(w - inset, h - inset), strokeWidth, StrokeCap.Round)
}

@Composable
private fun SuspectTableRingHeader(
    orderedPlayers: List<String>,
    ownerPubkey: String,
    activeCluePlayer: String?,
    submittedCluePlayers: Set<String>,
    votes: Map<String, String>,
    myVote: String?,
    isVotingPhase: Boolean,
    playerName: (String) -> String
) {
    if (orderedPlayers.isEmpty()) return
    val c = AppTheme.colors
    val infinite = rememberInfiniteTransition(label = "table_ring_pulse")
    val pulse by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "ring_pulse"
    )

    val completedCount = if (isVotingPhase) {
        orderedPlayers.count { votes.containsKey(it) }
    } else {
        orderedPlayers.count { it in submittedCluePlayers }
    }
    val hubTitle = stringResource(
        if (isVotingPhase) R.string.impostor_voted_tag else R.string.impostor_clues_title
    )

    val density = LocalDensity.current
    val avatarSizeDp = if (orderedPlayers.size >= 8) 24.dp else 28.dp
    val avatarHalfPx = with(density) { (avatarSizeDp / 2).toPx() }
    val nameHalfWidthPx = with(density) { 29.dp.toPx() }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(210.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(
                Brush.verticalGradient(
                    colors = if (c.isDark) {
                        listOf(Color(0xFF0E1520), Color(0xFF080D15))
                    } else {
                        listOf(Color(0xFF172334), Color(0xFF0F1826))
                    }
                )
            )
            .border(
                width = 1.dp,
                color = if (c.isDark) c.line2 else Color(0xFF2B3B52),
                shape = RoundedCornerShape(16.dp)
            )
    ) {
        val widthPx = constraints.maxWidth.toFloat()
        val heightPx = constraints.maxHeight.toFloat()
        val cx = widthPx / 2f
        val cy = heightPx * 0.455f
        val tableRx = widthPx * 0.39f
        val tableRy = heightPx * 0.35f
        val seatRx = widthPx * 0.365f
        val seatRy = heightPx * 0.315f

        val seatPoints = remember(orderedPlayers, widthPx, heightPx) {
            orderedPlayers.mapIndexed { idx, pk ->
                val angle = -PI / 2.0 + (2.0 * PI * idx) / orderedPlayers.size.coerceAtLeast(1)
                pk to Offset(
                    x = cx + (cos(angle) * seatRx).toFloat(),
                    y = cy + (sin(angle) * seatRy).toFloat()
                )
            }
        }

        Canvas(modifier = Modifier.fillMaxSize()) {
            drawOval(
                color = Color.Black.copy(alpha = 0.46f),
                topLeft = Offset(cx - tableRx - 2.dp.toPx(), cy - tableRy + 8.dp.toPx()),
                size = Size((tableRx + 2.dp.toPx()) * 2f, tableRy * 2f)
            )

            drawOval(
                brush = Brush.verticalGradient(
                    colors = listOf(Color(0xFF2B3A4E), Color(0xFF141C29)),
                    startY = cy - tableRy,
                    endY = cy + tableRy
                ),
                topLeft = Offset(cx - tableRx, cy - tableRy),
                size = Size(tableRx * 2f, tableRy * 2f)
            )

            val inset = 6.dp.toPx()
            val innerRx = tableRx - inset
            val innerRy = tableRy - inset
            drawOval(
                brush = Brush.radialGradient(
                    colors = if (isVotingPhase) {
                        listOf(Color(0xFF28192A), Color(0xFF131A26), Color(0xFF0A1019))
                    } else {
                        listOf(Color(0xFF103033), Color(0xFF0D2028), Color(0xFF09121B))
                    },
                    center = Offset(cx, cy - innerRy * 0.12f),
                    radius = innerRx * 1.15f
                ),
                topLeft = Offset(cx - innerRx, cy - innerRy),
                size = Size(innerRx * 2f, innerRy * 2f)
            )

            val trackRx = innerRx * 0.68f
            val trackRy = innerRy * 0.68f
            drawOval(
                color = Color.White.copy(alpha = 0.08f),
                topLeft = Offset(cx - trackRx, cy - trackRy),
                size = Size(trackRx * 2f, trackRy * 2f),
                style = Stroke(
                    width = 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 8f))
                )
            )

            drawOval(
                color = (if (isVotingPhase) ImpostorCrimsonBright else CrewEmeraldBright).copy(alpha = 0.24f),
                topLeft = Offset(cx - tableRx, cy - tableRy),
                size = Size(tableRx * 2f, tableRy * 2f),
                style = Stroke(width = 1.2.dp.toPx())
            )

            seatPoints.forEach { (pk, pos) ->
                val isTurn = !isVotingPhase && pk == activeCluePlayer
                val isTarget = isVotingPhase && pk == myVote
                val lineColor = when {
                    isTurn -> CrewEmeraldBright.copy(alpha = 0.42f + 0.30f * pulse)
                    isTarget -> ImpostorCrimsonBright.copy(alpha = 0.55f + 0.25f * pulse)
                    else -> Color.White.copy(alpha = 0.06f)
                }
                drawLine(
                    color = lineColor,
                    start = Offset(cx, cy),
                    end = pos,
                    strokeWidth = if (isTurn || isTarget) 2.2.dp.toPx() else 1.dp.toPx()
                )
            }

            seatPoints.forEach { (pk, pos) ->
                val isTurn = !isVotingPhase && pk == activeCluePlayer
                val isTarget = isVotingPhase && pk == myVote
                val isDone = if (isVotingPhase) votes.containsKey(pk) else pk in submittedCluePlayers
                when {
                    isTurn -> {
                        drawCircle(
                            color = CrewEmeraldBright.copy(alpha = 0.22f + 0.24f * pulse),
                            radius = avatarHalfPx + (5f + 4f * pulse).dp.toPx(),
                            center = pos
                        )
                        drawCircle(
                            color = CrewEmeraldBright,
                            radius = avatarHalfPx + 2.5.dp.toPx(),
                            center = pos,
                            style = Stroke(width = 2.dp.toPx())
                        )
                    }
                    isTarget -> {
                        drawCircle(
                            color = ImpostorCrimsonCore.copy(alpha = 0.28f + 0.22f * pulse),
                            radius = avatarHalfPx + (5f + 3f * pulse).dp.toPx(),
                            center = pos
                        )
                        drawCircle(
                            color = ImpostorCrimsonBright,
                            radius = avatarHalfPx + 3.dp.toPx(),
                            center = pos,
                            style = Stroke(
                                width = 2.dp.toPx(),
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 5f))
                            )
                        )
                    }
                    isDone -> {
                        drawCircle(
                            color = CrewEmeraldCore.copy(alpha = 0.85f),
                            radius = avatarHalfPx + 2.dp.toPx(),
                            center = pos,
                            style = Stroke(width = 1.6.dp.toPx())
                        )
                    }
                    else -> {
                        drawCircle(
                            color = Color.White.copy(alpha = 0.22f),
                            radius = avatarHalfPx + 1.5.dp.toPx(),
                            center = pos,
                            style = Stroke(width = 1.dp.toPx())
                        )
                    }
                }
            }

            val hubRadius = 28.dp.toPx()
            drawCircle(
                color = (if (isVotingPhase) ImpostorCrimsonCore else CrewEmeraldCore).copy(alpha = 0.16f + 0.08f * pulse),
                radius = hubRadius + 5.dp.toPx(),
                center = Offset(cx, cy)
            )
            drawCircle(
                color = Color(0xFF0A121C).copy(alpha = 0.90f),
                radius = hubRadius,
                center = Offset(cx, cy)
            )
            drawCircle(
                color = (if (isVotingPhase) ImpostorCrimsonBright else CrewEmeraldBright).copy(alpha = 0.45f),
                radius = hubRadius,
                center = Offset(cx, cy),
                style = Stroke(width = 1.2.dp.toPx())
            )
        }

        val hubHalfW = with(density) { 27.dp.toPx() }
        val hubHalfH = with(density) { 15.dp.toPx() }
        Column(
            modifier = Modifier
                .offset {
                    IntOffset(
                        (cx - hubHalfW).roundToInt(),
                        (cy - hubHalfH).roundToInt()
                    )
                }
                .widthIn(min = 54.dp, max = 54.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "$completedCount/${orderedPlayers.size}",
                style = AppTheme.type.smallBold,
                color = Color.White,
                maxLines = 1
            )
            Text(
                text = hubTitle.uppercase(),
                style = AppTheme.type.badge.copy(fontSize = 9.sp, letterSpacing = 0.4.sp),
                color = (if (isVotingPhase) ImpostorCrimsonBright else CrewEmeraldBright).copy(alpha = 0.92f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        seatPoints.forEach { (pk, pos) ->
            val rawName = playerName(pk)
            val shortLabel = if (pk == ownerPubkey) stringResource(R.string.impostor_you_tag) else rawName
            val isDone = if (isVotingPhase) votes.containsKey(pk) else pk in submittedCluePlayers
            val isTarget = isVotingPhase && pk == myVote

            Box(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            (pos.x - avatarHalfPx).roundToInt(),
                            (pos.y - avatarHalfPx).roundToInt()
                        )
                    }
                    .size(avatarSizeDp)
            ) {
                Avatar(
                    pubkey = pk,
                    name = rawName,
                    size = avatarSizeDp,
                    modifier = Modifier.clip(CircleShape)
                )
                if (isDone || isTarget) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset(x = 2.dp, y = (-2).dp)
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(if (isTarget) ImpostorCrimsonBright else CrewEmeraldCore)
                            .border(1.dp, Color(0xFF0A1019), CircleShape)
                    )
                }
            }

            Box(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            (pos.x - nameHalfWidthPx).roundToInt(),
                            (pos.y + avatarHalfPx + with(density) { 2.dp.toPx() }).roundToInt()
                        )
                    }
                    .widthIn(min = 58.dp, max = 58.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = shortLabel,
                    style = AppTheme.type.badge.copy(
                        fontSize = 9.sp,
                        fontWeight = if (pk == activeCluePlayer || isTarget) FontWeight.Bold else FontWeight.Medium
                    ),
                    color = when {
                        isTarget -> ImpostorCrimsonBright
                        !isVotingPhase && pk == activeCluePlayer -> CrewEmeraldBright
                        else -> Color(0xFFE2E8F0)
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xFF060B12).copy(alpha = 0.78f))
                        .padding(horizontal = 4.dp, vertical = 1.dp)
                )
            }
        }
    }
}

@Composable
private fun CluesCard(
    state: ImpostorState,
    activePlayers: List<String>,
    ownerPubkey: String,
    activeCluePlayer: String?,
    votes: Map<String, String>,
    myVote: String?,
    isVotingPhase: Boolean,
    playerName: (String) -> String
) {
    val c = AppTheme.colors
    val activeSet = activePlayers.toHashSet()
    val clueMap = state.clues.associateBy { it.playerPubkey }
    val ordered = state.clueOrder.filter { it in activeSet }
    val submittedClueSet = remember(clueMap) { clueMap.keys }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.surface, RoundedCornerShape(18.dp))
            .border(1.dp, c.line, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(stringResource(R.string.impostor_clues_title), style = AppTheme.type.name, color = c.text)

        if (ordered.isNotEmpty()) {
            SuspectTableRingHeader(
                orderedPlayers = ordered,
                ownerPubkey = ownerPubkey,
                activeCluePlayer = activeCluePlayer,
                submittedCluePlayers = submittedClueSet,
                votes = votes,
                myVote = myVote,
                isVotingPhase = isVotingPhase,
                playerName = playerName
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ordered.forEach { pk ->
                val clue = clueMap[pk]?.text
                val isTurn = pk == activeCluePlayer
                val name = playerName(pk)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (isTurn) c.accentSoft else c.bg, RoundedCornerShape(12.dp))
                        .border(
                            width = 1.dp,
                            color = if (isTurn) c.accent.copy(alpha = 0.55f) else Color.Transparent,
                            shape = RoundedCornerShape(12.dp)
                        )
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Avatar(pubkey = pk, name = name, size = 30.dp)
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = if (pk == ownerPubkey) "$name (${stringResource(R.string.impostor_you_tag)})" else name,
                            style = AppTheme.type.smallSemi,
                            color = c.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = clue ?: if (isTurn && pk == ownerPubkey) {
                                stringResource(R.string.impostor_your_turn)
                            } else if (isTurn) {
                                stringResource(R.string.impostor_thinking)
                            } else {
                                "—"
                            },
                            style = AppTheme.type.small,
                            color = if (clue != null) c.text else if (isTurn) c.accent else c.muted
                        )
                    }
                    if (clue != null) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(CrewEmeraldCore)
                        )
                    } else if (isTurn) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(c.accent)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ClueInputCard(
    draft: String,
    onDraftChange: (String) -> Unit,
    busy: Boolean,
    onSubmit: () -> Unit
) {
    val c = AppTheme.colors
    val valid = remember(draft) { ImpostorEngine.sanitizeAndValidateClue(draft) != null }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.surface, RoundedCornerShape(18.dp))
            .border(1.dp, c.accent, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.impostor_your_turn), style = AppTheme.type.bodySemi, color = c.accent)
            Text(
                stringResource(R.string.impostor_clue_counter, draft.length, ImpostorProtocol.MAX_CLUE_CHARS),
                style = AppTheme.type.micro,
                color = c.muted
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(c.bg, RoundedCornerShape(12.dp))
                .border(1.dp, c.line2, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 12.dp)
        ) {
            if (draft.isEmpty()) {
                Text(
                    text = stringResource(R.string.impostor_clue_placeholder),
                    style = AppTheme.type.body,
                    color = c.muted
                )
            }
            BasicTextField(
                value = draft,
                onValueChange = onDraftChange,
                singleLine = true,
                textStyle = AppTheme.type.body.copy(color = c.text),
                cursorBrush = SolidColor(c.accent),
                modifier = Modifier.fillMaxWidth()
            )
        }
        PrimaryButton(
            text = stringResource(R.string.impostor_clue_send),
            onClick = onSubmit,
            enabled = valid && !busy,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun VotingCard(
    players: List<String>,
    ownerPubkey: String,
    votes: Map<String, String>,
    myVote: String?,
    busy: Boolean,
    playerName: (String) -> String,
    onVote: (String) -> Unit
) {
    val c = AppTheme.colors
    val activeVotes = players.count { votes.containsKey(it) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.surface, RoundedCornerShape(18.dp))
            .border(1.dp, c.line, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.impostor_voting_title), style = AppTheme.type.name, color = c.text)
            Text(
                stringResource(R.string.impostor_voting_progress, activeVotes, players.size),
                style = AppTheme.type.micro,
                color = c.muted
            )
        }
        if (myVote != null) {
            Text(
                text = stringResource(R.string.impostor_vote_cast_done),
                style = AppTheme.type.caption,
                color = c.accent
            )
        }
        players.forEach { pk ->
            val canVoteThis = myVote == null && pk != ownerPubkey && !busy
            val isMyChoice = myVote == pk
            val name = playerName(pk)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (isMyChoice) c.danger.copy(alpha = 0.12f) else c.bg)
                    .border(
                        width = if (isMyChoice) 1.5.dp else 1.dp,
                        color = if (isMyChoice) c.danger else c.line,
                        shape = RoundedCornerShape(14.dp)
                    )
                    .clickable(enabled = canVoteThis, role = Role.Button) { onVote(pk) }
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Avatar(pubkey = pk, name = name, size = 32.dp)
                Text(
                    text = if (pk == ownerPubkey) "$name (${stringResource(R.string.impostor_you_tag)})" else name,
                    style = AppTheme.type.bodyMedium,
                    color = if (pk == ownerPubkey) c.muted else c.text,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (votes.containsKey(pk)) {
                    BadgePill(stringResource(R.string.impostor_voted_tag), accent = false)
                }
                if (isMyChoice) {
                    AppIcon(AppIcons.Check, tint = c.danger, size = 18.dp)
                }
            }
        }
    }
}

@Composable
private fun RevealSummaryCard(
    reveal: ImpostorReveal,
    revealKey: String,
    ownerPubkey: String,
    privateRole: ImpostorPrivateRole?,
    playerName: (String) -> String
) {
    val c = AppTheme.colors
    val view = LocalView.current
    val crewWon = reveal.winner == ImpostorProtocol.WINNER_CREW
    val deckLabel = ImpostorWordDecks.deckById(reveal.deckId)?.label ?: reveal.deckId
    val word = ImpostorWordDecks.wordAt(reveal.deckId, reveal.wordIndex) ?: "—"
    val roleMatchesReveal = if (privateRole == null) {
        true
    } else if (ownerPubkey in reveal.impostors) {
        privateRole.role == ImpostorRole.IMPOSTOR &&
            privateRole.wordIndex == null &&
            privateRole.deckId == reveal.deckId
    } else {
        privateRole.role == ImpostorRole.CREW &&
            privateRole.wordIndex == reveal.wordIndex &&
            privateRole.deckId == reveal.deckId
    }

    val entrance = remember(revealKey) { Animatable(0f) }
    LaunchedEffect(revealKey) {
        if (crewWon) {
            performConfirmHaptic(view)
        } else {
            performRejectHaptic(view)
        }
        entrance.animateTo(
            targetValue = 1f,
            animationSpec = spring(
                dampingRatio = 0.72f,
                stiffness = Spring.StiffnessMediumLow
            )
        )
    }

    val borderAccent = if (crewWon) CrewEmeraldCore else ImpostorCrimsonCore
    val cardShape = RoundedCornerShape(20.dp)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                val p = entrance.value
                alpha = p.coerceIn(0f, 1f)
                val s = 0.93f + 0.07f * p
                scaleX = s
                scaleY = s
            }
            .clip(cardShape)
            .background(c.surface)
            .border(1.5.dp, borderAccent.copy(alpha = 0.80f), cardShape)
    ) {
        RevealSpotlightBanner(crewWon = crewWon)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (reveal.verifiedDeal && roleMatchesReveal) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(CrewEmeraldCore.copy(alpha = if (c.isDark) 0.16f else 0.12f))
                        .border(1.dp, CrewEmeraldCore.copy(alpha = 0.50f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AppIcon(
                        AppIcons.ShieldCheck,
                        tint = if (c.isDark) CrewEmeraldBright else Color(0xFF047857),
                        size = 16.dp
                    )
                    Text(
                        text = stringResource(R.string.impostor_verified_deal),
                        style = AppTheme.type.microMedium,
                        color = if (c.isDark) CrewEmeraldBright else Color(0xFF047857)
                    )
                }
            } else if (reveal.verifiedDeal && !roleMatchesReveal) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(c.danger.copy(alpha = 0.14f))
                        .border(1.dp, c.danger.copy(alpha = 0.55f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = stringResource(R.string.impostor_deal_mismatch),
                        style = AppTheme.type.microMedium,
                        color = c.danger
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .background(c.bg, RoundedCornerShape(14.dp))
                        .border(1.dp, c.line, RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = "${stringResource(R.string.impostor_role_word_label)} · $deckLabel",
                        style = AppTheme.type.micro,
                        color = c.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = word,
                        style = AppTheme.type.title2,
                        color = c.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .background(c.danger.copy(alpha = 0.08f), RoundedCornerShape(14.dp))
                        .border(1.dp, c.danger.copy(alpha = 0.30f), RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = stringResource(R.string.impostor_revealed_impostors),
                        style = AppTheme.type.micro,
                        color = c.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = reveal.impostors.joinToString(", ") { playerName(it) },
                        style = AppTheme.type.bodySemi,
                        color = c.danger,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Text(
                text = if (reveal.ejectedPubkey != null) {
                    stringResource(R.string.impostor_revealed_ejected, playerName(reveal.ejectedPubkey))
                } else {
                    stringResource(R.string.impostor_revealed_no_ejection)
                },
                style = AppTheme.type.smallMedium,
                color = c.text
            )

            if (reveal.voteCounts.isNotEmpty()) {
                val sortedVotes = remember(reveal.voteCounts) {
                    reveal.voteCounts.entries.sortedByDescending { it.value }
                }
                val maxCount = sortedVotes.maxOfOrNull { it.value }?.coerceAtLeast(1) ?: 1
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.impostor_vote_tally_title),
                        style = AppTheme.type.smallSemi,
                        color = c.text
                    )
                    sortedVotes.forEachIndexed { idx, (pk, count) ->
                        val isImp = pk in reveal.impostors
                        val isEjected = pk == reveal.ejectedPubkey
                        val targetFraction = (count.toFloat() / maxCount.toFloat()).coerceIn(0f, 1f)
                        val animatedFraction by animateFloatAsState(
                            targetValue = targetFraction * entrance.value.coerceIn(0f, 1f),
                            animationSpec = tween(
                                durationMillis = 520 + idx * 80,
                                easing = FastOutSlowInEasing
                            ),
                            label = "vote_bar_$idx"
                        )
                        val barColor = when {
                            isImp -> c.danger
                            isEjected -> c.warn
                            else -> c.accent
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = playerName(pk),
                                    style = AppTheme.type.small,
                                    color = c.text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = stringResource(R.string.impostor_vote_count, count),
                                    style = AppTheme.type.smallBold,
                                    color = barColor
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(8.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(c.surface2)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(fraction = animatedFraction)
                                        .height(8.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(
                                            Brush.horizontalGradient(
                                                listOf(barColor.copy(alpha = 0.72f), barColor)
                                            )
                                        )
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RevealSpotlightBanner(crewWon: Boolean) {
    val infinite = rememberInfiniteTransition(label = "reveal_spotlight_fx")
    val shimmer by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "banner_pulse"
    )
    val mainGlow = if (crewWon) CrewEmeraldBright else ImpostorCrimsonBright
    val coreGlow = if (crewWon) CrewEmeraldCore else ImpostorCrimsonCore
    val topBg = if (crewWon) CrewEmeraldMid else ImpostorCrimsonMid
    val botBg = if (crewWon) CrewEmeraldEdge else ImpostorCrimsonEdge

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(126.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            val cx = w / 2f

            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(topBg, botBg)
                )
            )

            if (crewWon) {
                val rayCount = 7
                for (i in 0 until rayCount) {
                    val spread = (i - rayCount / 2) * (w * 0.14f)
                    val rayPath = Path().apply {
                        moveTo(cx, -h * 0.25f)
                        lineTo(cx + spread - w * 0.045f, h * 1.15f)
                        lineTo(cx + spread + w * 0.045f, h * 1.15f)
                        close()
                    }
                    drawPath(
                        rayPath,
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                mainGlow.copy(alpha = 0.16f + 0.08f * shimmer),
                                Color.Transparent
                            )
                        )
                    )
                }
            } else {
                val cone = Path().apply {
                    moveTo(cx - w * 0.12f, -10f)
                    lineTo(cx + w * 0.12f, -10f)
                    lineTo(cx + w * 0.44f, h * 1.1f)
                    lineTo(cx - w * 0.44f, h * 1.1f)
                    close()
                }
                drawPath(
                    cone,
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            mainGlow.copy(alpha = 0.26f + 0.12f * shimmer),
                            coreGlow.copy(alpha = 0.08f),
                            Color.Transparent
                        )
                    )
                )
                val step = 18.dp.toPx()
                var x = -h
                while (x < w + h) {
                    drawLine(
                        color = mainGlow.copy(alpha = 0.055f),
                        start = Offset(x, 0f),
                        end = Offset(x + h * 0.7f, h),
                        strokeWidth = 2.dp.toPx()
                    )
                    x += step
                }
            }

            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(
                        mainGlow.copy(alpha = 0.26f + 0.10f * shimmer),
                        Color.Transparent
                    ),
                    center = Offset(cx, h * 0.48f),
                    radius = w * 0.48f
                )
            )

            drawLine(
                brush = Brush.horizontalGradient(
                    listOf(Color.Transparent, mainGlow.copy(alpha = 0.75f), Color.Transparent)
                ),
                start = Offset(0f, h - 1.dp.toPx()),
                end = Offset(w, h - 1.dp.toPx()),
                strokeWidth = 1.6.dp.toPx()
            )
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.34f))
                    .border(1.4.dp, mainGlow.copy(alpha = 0.85f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                if (crewWon) {
                    AppIcon(AppIcons.ShieldCheck, tint = mainGlow, size = 26.dp)
                } else {
                    Canvas(modifier = Modifier.size(24.dp)) {
                        val cx = size.width / 2f
                        val cy = size.height / 2f
                        val r = size.minDimension * 0.42f
                        val diamond = Path().apply {
                            moveTo(cx, cy - r)
                            lineTo(cx + r, cy)
                            lineTo(cx, cy + r)
                            lineTo(cx - r, cy)
                            close()
                        }
                        drawPath(
                            diamond,
                            color = mainGlow,
                            style = Stroke(width = 2.dp.toPx(), join = StrokeJoin.Round)
                        )
                        drawLine(
                            color = ImpostorTextTint,
                            start = Offset(cx, cy - r * 0.42f),
                            end = Offset(cx, cy + r * 0.14f),
                            strokeWidth = 2.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                        drawCircle(
                            color = ImpostorTextTint,
                            radius = 1.6.dp.toPx(),
                            center = Offset(cx, cy + r * 0.42f)
                        )
                    }
                }
            }
            Text(
                text = stringResource(
                    if (crewWon) R.string.impostor_winner_crew else R.string.impostor_winner_impostor
                ),
                style = AppTheme.type.title1.copy(letterSpacing = 0.4.sp),
                color = if (crewWon) CrewTextTint else ImpostorTextTint
            )
        }
    }
}

@Composable
private fun TerminalCard(
    status: GameSessionStatus,
    stats: PlayStatsSnapshot,
    onBack: () -> Unit
) {
    val c = AppTheme.colors
    val record = stats.vsGroup(GameKind.IMPOSTOR)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.surface, RoundedCornerShape(18.dp))
            .border(1.dp, c.line, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(
                if (status == GameSessionStatus.COMPLETED) R.string.impostor_game_finished else R.string.impostor_game_closed
            ),
            style = AppTheme.type.title2,
            color = c.text
        )
        if (status == GameSessionStatus.COMPLETED && record.total > 0) {
            Text(
                text = stringResource(R.string.play_group_record_banner, record.wins, record.losses),
                style = AppTheme.type.captionSemi,
                color = c.accent
            )
        }
        SecondaryButton(
            text = stringResource(R.string.impostor_back_to_play),
            onClick = onBack,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun LeaveButton(
    confirmLeave: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val c = AppTheme.colors
    AppTextButton(
        text = stringResource(if (confirmLeave) R.string.impostor_leave_confirm else R.string.impostor_leave_button),
        onClick = onClick,
        color = if (confirmLeave) c.danger else c.muted,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun ChipPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val c = AppTheme.colors
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(if (selected) c.accent else c.bg)
                .border(1.dp, if (selected) c.accent else c.line2, RoundedCornerShape(16.dp))
                .padding(horizontal = 12.dp, vertical = 7.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = AppTheme.type.microMedium,
                color = if (selected) c.onAccent else c.text
            )
        }
    }
}

@Composable
private fun BadgePill(label: String, accent: Boolean) {
    val c = AppTheme.colors
    Box(
        modifier = Modifier
            .background(if (accent) c.accentSoft else c.surface2, RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(
            text = label,
            style = AppTheme.type.micro,
            color = if (accent) c.accent else c.muted
        )
    }
}
