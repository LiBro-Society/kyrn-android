package app.kyrn.ui.screens.common

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.icons.AppIcons

private val PreviewScrim = Color(0x99000000)

@Composable
internal fun ComposerVideoPreview(
    thumbnailUri: String?,
    duration: String?,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = 144.dp,
    height: Dp = 96.dp,
    enabled: Boolean = true
) {
    val c = AppTheme.colors
    val removeDesc = stringResource(R.string.l1_remove_video)
    val attachedBase = stringResource(R.string.l1_attached_video_desc)
    val badgeText = duration?.takeIf { it.isNotBlank() } ?: stringResource(R.string.l1_video_badge)
    val previewDesc = if (!duration.isNullOrBlank()) "$attachedBase, $duration" else attachedBase
    val shape = RoundedCornerShape(12.dp)

    Box(modifier.size(width = width, height = height)) {
        Box(
            Modifier
                .fillMaxSize()
                .clip(shape)
                .background(c.surface2)
                .border(1.dp, c.line, shape)
                .semantics { contentDescription = previewDesc }
        ) {
            if (!thumbnailUri.isNullOrBlank()) {
                RemoteImage(
                    url = thumbnailUri,
                    description = null,
                    modifier = Modifier.fillMaxSize(),
                    userApproved = true
                )
            }
            Box(
                Modifier
                    .align(Alignment.Center)
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(PreviewScrim),
                contentAlignment = Alignment.Center
            ) {
                AppIcon(AppIcons.Play, tint = Color.White, size = 16.dp)
            }
            Row(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp)
                    .height(20.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(PreviewScrim)
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(text = badgeText, style = AppTheme.type.badge, color = Color.White)
            }
        }
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .offset(x = 10.dp, y = (-10).dp)
                .size(48.dp)
                .clip(CircleShape)
                .semantics { contentDescription = removeDesc }
                .clickable(enabled = enabled, role = Role.Button, onClick = onRemove),
            contentAlignment = Alignment.Center
        ) {
            Box(
                Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(PreviewScrim),
                contentAlignment = Alignment.Center
            ) {
                AppIcon(AppIcons.Close, tint = Color.White, size = 14.dp)
            }
        }
    }
}

@Composable
internal fun MediaStatusBar(
    label: String?,
    progress: Float? = null,
    canCancel: Boolean = false,
    onCancel: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    Column(modifier.fillMaxWidth()) {
        if (!label.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(c.surface)
                    .padding(start = 14.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = label,
                    style = AppTheme.type.caption,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(vertical = 8.dp)
                )
                if (canCancel) {
                    Box(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(role = Role.Button, onClick = onCancel)
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.p5_chat_video_cancel),
                            style = AppTheme.type.captionSemi,
                            color = c.accent
                        )
                    }
                }
            }
        }
        val pct = progress?.takeIf { it > 0f }
        if (pct != null) {
            LinearProgressIndicator(
                progress = { pct.coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp),
                color = c.accent,
                trackColor = c.accent.copy(alpha = 0.2f)
            )
        } else {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp),
                color = c.accent,
                trackColor = c.accent.copy(alpha = 0.2f)
            )
        }
    }
}
