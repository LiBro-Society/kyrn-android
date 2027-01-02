package app.kyrn.ui.screens.play

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.PlayRecord
import app.kyrn.play.core.PlayStatsSnapshot
import app.kyrn.shell.AppTheme

@Composable
fun PlayLiveH2HPill(
    game: GameKind,
    isBotMode: Boolean,
    session: GameSession?,
    ownerPubkey: String,
    stats: PlayStatsSnapshot,
    modifier: Modifier = Modifier,
    forceGroup: Boolean = false
) {
    val c = AppTheme.colors
    val normOwner = ownerPubkey.trim().lowercase()
    val others = session?.players?.filter { it != normOwner }.orEmpty()
    val isHeadToHead = !isBotMode && !forceGroup && game != GameKind.IMPOSTOR && others.size == 1

    val record: PlayRecord = when {
        isBotMode -> stats.vsBot(game)
        isHeadToHead -> stats.vsPeer(game, others[0])
        else -> stats.vsGroup(game)
    }

    val label: String = when {
        isBotMode -> stringResource(R.string.play_bot_live_pill, record.wins, record.losses)
        isHeadToHead -> when {
            record.total == 0 -> stringResource(R.string.play_h2h_live_zero)
            record.wins == record.losses -> stringResource(R.string.play_h2h_tied, record.wins, record.losses)
            else -> stringResource(R.string.play_h2h_short, record.wins, record.losses)
        }
        else -> stringResource(R.string.play_group_live_pill, record.wins, record.losses)
    }

    val onStreak = record.currentStreak >= 2
    val leading = record.wins > record.losses
    val shape = RoundedCornerShape(999.dp)
    val bg = when {
        onStreak -> c.accent.copy(alpha = 0.16f)
        leading -> c.accent.copy(alpha = 0.10f)
        else -> c.surface
    }
    val borderColor = when {
        onStreak -> c.accent.copy(alpha = 0.65f)
        leading -> c.accent.copy(alpha = 0.35f)
        else -> c.line
    }
    val textColor = when {
        onStreak || leading -> c.accent
        else -> c.muted
    }

    Row(
        modifier = modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, borderColor, shape)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        if (onStreak) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(c.accent)
            )
        }
        Text(
            text = label,
            style = AppTheme.type.micro,
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
