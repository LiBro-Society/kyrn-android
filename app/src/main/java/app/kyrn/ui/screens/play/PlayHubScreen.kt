package app.kyrn.ui.screens.play

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.circles.Circle
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameTransport
import app.kyrn.play.core.PlayRecord
import app.kyrn.play.core.PlayStatsSnapshot
import app.kyrn.shell.AppTheme
import app.kyrn.shell.NearbyRadioState
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.AppTextButton
import app.kyrn.ui.kit.BackButton
import app.kyrn.ui.kit.PrimaryButton
import app.kyrn.ui.kit.SecondaryButton
import app.kyrn.ui.kit.icons.AppIcons
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

data class PlayDmPeer(
    val pubkeyHex: String,
    val displayName: String
)

@Composable
fun PlayHubScreen(
    sessions: List<GameSession>,
    selectedGame: GameKind,
    onSelectGame: (GameKind) -> Unit,
    onStartNearbyLobby: (GameKind) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    radioState: NearbyRadioState = NearbyRadioState.READY,
    onFixRadio: () -> Unit = {},
    highlightedPeerPubkey: String? = null,
    highlightedCircleId: String? = null,
    eligibleCircles: List<Circle> = emptyList(),
    onStartCircleImpostor: (Circle) -> Unit = {},
    eligibleDmPeers: List<PlayDmPeer> = emptyList(),
    onStartPool8Bot: () -> Unit = {},
    onStartPool8Dm: (String) -> Unit = {},
    eligibleWild8sCircles: List<Circle> = emptyList(),
    onStartWild8sBot: () -> Unit = {},
    onStartWild8sCircle: (Circle) -> Unit = {},
    onStartWild8sDm: (String) -> Unit = {},
    eligibleLudoCircles: List<Circle> = emptyList(),
    onStartLudoBot: () -> Unit = {},
    onStartLudoCircle: (Circle) -> Unit = {},
    onStartLudoDm: (String) -> Unit = {},
    onOpenSession: (GameSession) -> Unit = {},
    stats: PlayStatsSnapshot = PlayStatsSnapshot.EMPTY,
    pendingInvites: List<GameSession> = emptyList(),
    onResetStats: () -> Unit = {}
) {
    val c = AppTheme.colors
    var confirmResetStats by remember(stats.hasAnyStats) { mutableStateOf(false) }
    val pendingInviteIds = remember(pendingInvites) { pendingInvites.map { it.sessionId }.toSet() }
    val nonInviteSessions = remember(sessions, pendingInviteIds) {
        if (pendingInviteIds.isEmpty()) sessions else sessions.filter { it.sessionId !in pendingInviteIds }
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
            Text(
                text = stringResource(R.string.play_title),
                style = AppTheme.type.title2,
                color = c.text,
                modifier = Modifier.weight(1f).padding(start = 4.dp)
            )
            if (stats.hasAnyStats) {
                AppTextButton(
                    text = stringResource(
                        if (confirmResetStats) R.string.play_reset_stats_confirm else R.string.play_reset_stats
                    ),
                    color = if (confirmResetStats) c.danger else c.muted,
                    onClick = {
                        if (confirmResetStats) {
                            confirmResetStats = false
                            onResetStats()
                        } else {
                            confirmResetStats = true
                        }
                    }
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (pendingInvites.isNotEmpty()) {
                item(key = "invites_label") {
                    Text(
                        text = stringResource(R.string.play_section_invites),
                        style = AppTheme.type.name,
                        color = c.accent,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp)
                    )
                }
                items(pendingInvites, key = { "invite:${it.transport.name}:${it.sessionId}" }) { invite ->
                    SessionCard(
                        session = invite,
                        isIncomingInvite = true,
                        onClick = { onOpenSession(invite) }
                    )
                }
            }
            if (radioState.isUnavailableForOffline) {
                item(key = "radio_strip") {
                    PlayRadioStrip(
                        radioState = radioState,
                        onFix = onFixRadio,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp)
                    )
                }
            }

            item(key = "header_cta") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = if (radioState.isUnavailableForOffline) 4.dp else 12.dp, bottom = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val hasBotMode = selectedGame != GameKind.IMPOSTOR
                    if (radioState.isUnavailableForOffline && hasBotMode) {
                        val botCtaText = when (selectedGame) {
                            GameKind.POOL_8 -> stringResource(R.string.pool8_play_vs_bot)
                            GameKind.WILD_8S -> stringResource(R.string.wild8s_play_vs_bot)
                            GameKind.LUDO -> stringResource(R.string.ludo_play_vs_bot)
                            GameKind.IMPOSTOR -> ""
                        }
                        val botAction = when (selectedGame) {
                            GameKind.POOL_8 -> onStartPool8Bot
                            GameKind.WILD_8S -> onStartWild8sBot
                            GameKind.LUDO -> onStartLudoBot
                            GameKind.IMPOSTOR -> ({})
                        }
                        PrimaryButton(
                            text = botCtaText,
                            onClick = botAction,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else if (radioState.isUnavailableForOffline) {
                        val fixText = when (radioState) {
                            NearbyRadioState.BLUETOOTH_OFF -> stringResource(R.string.play_cta_turn_on_bt)
                            NearbyRadioState.STOPPED_BY_USER -> stringResource(R.string.play_cta_turn_on_nearby)
                            NearbyRadioState.NEEDS_PERMISSION -> stringResource(R.string.play_cta_allow_bt)
                            NearbyRadioState.LOCATION_OFF -> stringResource(R.string.play_cta_open_settings)
                            else -> stringResource(R.string.play_start_nearby_game, selectedGame.displayName)
                        }
                        PrimaryButton(
                            text = fixText,
                            onClick = onFixRadio,
                            enabled = radioState.isFixable,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = stringResource(R.string.play_impostor_offline_hint),
                            style = AppTheme.type.caption,
                            color = c.muted
                        )
                    } else {
                        val ctaText = if (radioState == NearbyRadioState.TURNING_ON) {
                            stringResource(R.string.play_bt_starting)
                        } else {
                            stringResource(R.string.play_start_nearby_game, selectedGame.displayName)
                        }
                        val ctaEnabled = radioState != NearbyRadioState.TURNING_ON &&
                            radioState != NearbyRadioState.NOT_SUPPORTED
                        PrimaryButton(
                            text = ctaText,
                            onClick = { onStartNearbyLobby(selectedGame) },
                            enabled = ctaEnabled,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            item(key = "games_label") {
                Text(
                    text = stringResource(R.string.play_section_games),
                    style = AppTheme.type.name,
                    color = c.text,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp)
                )
            }

            items(GameKind.entries, key = { it.wireId }) { game ->
                GameCard(
                    game = game,
                    selected = game == selectedGame,
                    record = stats.overallForGame(game),
                    onClick = { onSelectGame(game) }
                )
            }

            if (selectedGame == GameKind.IMPOSTOR && eligibleCircles.isNotEmpty()) {
                item(key = "circle_impostor_label") {
                    Column(
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.play_section_circle_impostor),
                            style = AppTheme.type.name,
                            color = c.text
                        )
                        Text(
                            text = stringResource(R.string.play_circle_impostor_hint),
                            style = AppTheme.type.caption,
                            color = c.muted,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                }
                items(eligibleCircles, key = { "circle:${it.circleId}" }) { circle ->
                    CircleLobbyRow(
                        circle = circle,
                        highlighted = circle.circleId == highlightedCircleId,
                        onClick = { onStartCircleImpostor(circle) }
                    )
                }
            }

            if (selectedGame == GameKind.POOL_8) {
                if (!radioState.isUnavailableForOffline) {
                    item(key = "pool8_bot_cta") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, top = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            SecondaryButton(
                                text = stringResource(R.string.pool8_play_vs_bot),
                                onClick = onStartPool8Bot,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                text = stringResource(R.string.pool8_play_vs_bot_hint),
                                style = AppTheme.type.caption,
                                color = c.muted
                            )
                        }
                    }
                }
                if (eligibleDmPeers.isNotEmpty()) {
                    item(key = "pool8_dm_label") {
                        Column(
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.play_section_dm_pool8),
                                style = AppTheme.type.name,
                                color = c.text
                            )
                            Text(
                                text = stringResource(R.string.play_dm_pool8_hint),
                                style = AppTheme.type.caption,
                                color = c.muted,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                    }
                    items(eligibleDmPeers, key = { "dm:${it.pubkeyHex}" }) { peer ->
                        DmLobbyRow(
                            peer = peer,
                            highlighted = peer.pubkeyHex == highlightedPeerPubkey,
                            h2hRecord = stats.vsPeer(GameKind.POOL_8, peer.pubkeyHex),
                            onClick = { onStartPool8Dm(peer.pubkeyHex) }
                        )
                    }
                }
            }

            if (selectedGame == GameKind.WILD_8S) {
                if (!radioState.isUnavailableForOffline) {
                    item(key = "wild8s_bot_cta") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, top = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            SecondaryButton(
                                text = stringResource(R.string.wild8s_play_vs_bot),
                                onClick = onStartWild8sBot,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                text = stringResource(R.string.wild8s_play_vs_bot_hint),
                                style = AppTheme.type.caption,
                                color = c.muted
                            )
                        }
                    }
                }
                if (eligibleWild8sCircles.isNotEmpty()) {
                    item(key = "circle_wild8s_label") {
                        Column(
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.play_section_circle_wild8s),
                                style = AppTheme.type.name,
                                color = c.text
                            )
                            Text(
                                text = stringResource(R.string.play_circle_wild8s_hint),
                                style = AppTheme.type.caption,
                                color = c.muted,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                    }
                    items(eligibleWild8sCircles, key = { "w8circle:${it.circleId}" }) { circle ->
                        CircleLobbyRow(
                            circle = circle,
                            highlighted = circle.circleId == highlightedCircleId,
                            onClick = { onStartWild8sCircle(circle) }
                        )
                    }
                }
                if (eligibleDmPeers.isNotEmpty()) {
                    item(key = "wild8s_dm_label") {
                        Column(
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.play_section_dm_wild8s),
                                style = AppTheme.type.name,
                                color = c.text
                            )
                            Text(
                                text = stringResource(R.string.play_dm_wild8s_hint),
                                style = AppTheme.type.caption,
                                color = c.muted,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                    }
                    items(eligibleDmPeers, key = { "w8dm:${it.pubkeyHex}" }) { peer ->
                        DmLobbyRow(
                            peer = peer,
                            highlighted = peer.pubkeyHex == highlightedPeerPubkey,
                            h2hRecord = stats.vsPeer(GameKind.WILD_8S, peer.pubkeyHex),
                            onClick = { onStartWild8sDm(peer.pubkeyHex) }
                        )
                    }
                }
            }

            if (selectedGame == GameKind.LUDO) {
                if (!radioState.isUnavailableForOffline) {
                    item(key = "ludo_bot_cta") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, top = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            SecondaryButton(
                                text = stringResource(R.string.ludo_play_vs_bot),
                                onClick = onStartLudoBot,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                text = stringResource(R.string.ludo_play_vs_bot_hint),
                                style = AppTheme.type.caption,
                                color = c.muted
                            )
                        }
                    }
                }
                if (eligibleLudoCircles.isNotEmpty()) {
                    item(key = "circle_ludo_label") {
                        Column(
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.play_section_circle_ludo),
                                style = AppTheme.type.name,
                                color = c.text
                            )
                            Text(
                                text = stringResource(R.string.play_circle_ludo_hint),
                                style = AppTheme.type.caption,
                                color = c.muted,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                    }
                    items(eligibleLudoCircles, key = { "ludocircle:${it.circleId}" }) { circle ->
                        CircleLobbyRow(
                            circle = circle,
                            highlighted = circle.circleId == highlightedCircleId,
                            onClick = { onStartLudoCircle(circle) }
                        )
                    }
                }
                if (eligibleDmPeers.isNotEmpty()) {
                    item(key = "ludo_dm_label") {
                        Column(
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.play_section_dm_ludo),
                                style = AppTheme.type.name,
                                color = c.text
                            )
                            Text(
                                text = stringResource(R.string.play_dm_ludo_hint),
                                style = AppTheme.type.caption,
                                color = c.muted,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                    }
                    items(eligibleDmPeers, key = { "ludodm:${it.pubkeyHex}" }) { peer ->
                        DmLobbyRow(
                            peer = peer,
                            highlighted = peer.pubkeyHex == highlightedPeerPubkey,
                            h2hRecord = stats.vsPeer(GameKind.LUDO, peer.pubkeyHex),
                            onClick = { onStartLudoDm(peer.pubkeyHex) }
                        )
                    }
                }
            }

            item(key = "sessions_label") {
                Text(
                    text = stringResource(R.string.play_section_sessions),
                    style = AppTheme.type.name,
                    color = c.text,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp)
                )
            }

            if (nonInviteSessions.isEmpty()) {
                item(key = "sessions_empty") {
                    Text(
                        text = stringResource(R.string.play_sessions_empty),
                        style = AppTheme.type.small,
                        color = c.muted,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                    )
                }
            } else {
                items(nonInviteSessions, key = { "${it.transport.name}:${it.sessionId}" }) { session ->
                    SessionCard(session = session, onClick = { onOpenSession(session) })
                }
            }

            item(key = "bottom_spacer") {
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun GameCard(
    game: GameKind,
    selected: Boolean,
    record: PlayRecord = PlayRecord(),
    onClick: () -> Unit
) {
    val c = AppTheme.colors
    val borderColor = if (selected) c.accent else c.line
    val bgColor = if (selected) c.accentSoft else c.surface
    val descRes = when (game) {
        GameKind.IMPOSTOR -> R.string.play_game_impostor_desc
        GameKind.POOL_8 -> R.string.play_game_pool8_desc
        GameKind.WILD_8S -> R.string.play_game_wild8s_desc
        GameKind.LUDO -> R.string.play_game_ludo_desc
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(bgColor)
            .border(1.dp, borderColor, RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(40.dp).background(c.bg, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            AppIcon(AppIcons.Play, tint = c.accent, size = 18.dp)
        }
        Column(Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = game.displayName,
                    style = AppTheme.type.bodySemi,
                    color = c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (game.minPlayers == game.maxPlayers) {
                        stringResource(R.string.play_players_exact, game.minPlayers)
                    } else {
                        stringResource(R.string.play_players_range, game.minPlayers, game.maxPlayers)
                    },
                    style = AppTheme.type.micro,
                    color = c.muted
                )
            }
            Text(
                text = stringResource(descRes),
                style = AppTheme.type.caption,
                color = c.muted,
                modifier = Modifier.padding(top = 2.dp)
            )
            if (record.total > 0) {
                val statsLine = if (record.currentStreak >= 2) {
                    stringResource(R.string.play_stats_wl_streak, record.wins, record.losses, record.currentStreak)
                } else {
                    stringResource(R.string.play_stats_wl, record.wins, record.losses)
                }
                Text(
                    text = statsLine,
                    style = AppTheme.type.micro,
                    color = c.accent,
                    modifier = Modifier.padding(top = 3.dp)
                )
            }
        }
    }
}

@Composable
private fun CircleLobbyRow(
    circle: Circle,
    highlighted: Boolean = false,
    onClick: () -> Unit
) {
    val c = AppTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (highlighted) c.accentSoft else c.surface)
            .border(1.dp, if (highlighted) c.accent else c.line, RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = circle.name,
                style = AppTheme.type.bodySemi,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = stringResource(R.string.play_circle_members_count, circle.members.size),
                style = AppTheme.type.caption,
                color = c.muted,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        Text(
            text = stringResource(R.string.play_circle_start_action),
            style = AppTheme.type.smallBold,
            color = c.accent
        )
    }
}

@Composable
private fun DmLobbyRow(
    peer: PlayDmPeer,
    highlighted: Boolean = false,
    h2hRecord: PlayRecord = PlayRecord(),
    onClick: () -> Unit
) {
    val c = AppTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (highlighted) c.accentSoft else c.surface)
            .border(1.dp, if (highlighted) c.accent else c.line, RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = peer.displayName,
                style = AppTheme.type.bodySemi,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (h2hRecord.total > 0) {
                val h2hText = if (h2hRecord.wins == h2hRecord.losses) {
                    stringResource(R.string.play_h2h_tied, h2hRecord.wins, h2hRecord.losses)
                } else {
                    stringResource(R.string.play_h2h_short, h2hRecord.wins, h2hRecord.losses)
                }
                Text(
                    text = h2hText,
                    style = AppTheme.type.micro,
                    color = c.accent,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
        Text(
            text = stringResource(R.string.play_dm_challenge_action),
            style = AppTheme.type.smallBold,
            color = c.accent
        )
    }
}

@Composable
private fun SessionCard(
    session: GameSession,
    isIncomingInvite: Boolean = false,
    onClick: () -> Unit
) {
    val c = AppTheme.colors
    val transportLabel = when (session.transport) {
        GameTransport.NEARBY_BLE -> stringResource(R.string.play_transport_nearby)
        GameTransport.DIRECT_MESSAGE -> stringResource(R.string.play_transport_dm)
        GameTransport.CIRCLE -> stringResource(R.string.play_transport_circle)
    }
    val statusLabel = when {
        isIncomingInvite -> stringResource(R.string.play_status_invite_join)
        session.status == GameSessionStatus.LOBBY -> stringResource(R.string.play_status_lobby)
        session.status == GameSessionStatus.ACTIVE -> stringResource(R.string.play_status_active)
        session.status == GameSessionStatus.COMPLETED -> stringResource(R.string.play_status_completed)
        else -> stringResource(R.string.play_status_abandoned)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (isIncomingInvite) c.accentSoft else c.surface)
            .border(1.dp, if (isIncomingInvite) c.accent else c.line, RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = session.game.displayName,
                style = AppTheme.type.bodySemi,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "$transportLabel · ${stringResource(R.string.play_session_players_count, session.players.size)}",
                style = AppTheme.type.caption,
                color = c.muted,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        Text(
            text = statusLabel,
            style = if (isIncomingInvite) AppTheme.type.smallBold else AppTheme.type.micro,
            color = if (session.status.isTerminal && !isIncomingInvite) c.muted else c.accent
        )
    }
}

@Composable
private fun PlayRadioStrip(
    radioState: NearbyRadioState,
    onFix: () -> Unit,
    modifier: Modifier = Modifier
) {
    val messageRes = when (radioState) {
        NearbyRadioState.BLUETOOTH_OFF -> R.string.play_bt_off_strip
        NearbyRadioState.STOPPED_BY_USER -> R.string.play_nearby_off_strip
        NearbyRadioState.LOCATION_OFF -> R.string.play_location_off_strip
        NearbyRadioState.NEEDS_PERMISSION -> R.string.play_permission_strip
        else -> return
    }
    val actionRes = when (radioState) {
        NearbyRadioState.LOCATION_OFF -> R.string.play_action_settings
        NearbyRadioState.NEEDS_PERMISSION -> R.string.play_action_allow
        else -> R.string.play_action_turn_on
    }
    val c = AppTheme.colors
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(c.surface, shape)
            .border(1.dp, c.line, shape)
            .clickable(role = Role.Button, onClick = onFix)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(c.warn)
        )
        Text(
            text = stringResource(messageRes),
            style = AppTheme.type.caption,
            color = c.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = stringResource(actionRes),
            style = AppTheme.type.captionSemi,
            color = c.accent,
            maxLines = 1,
            softWrap = false
        )
    }
}
