package com.bitchat.android.onboarding

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.ui.kit.AppTextButton
import com.bitchat.android.ui.kit.PrimaryButton

/**
 * Shared layout for first-run setup screens, matching NearbySetupScreen:
 * radar mark, centered title and body, optional primary rounded button,
 * optional secondary text button, and optional small note line.
 */
@Composable
internal fun OnboardingStepLayout(
    title: String,
    body: String? = null,
    modifier: Modifier = Modifier,
    primaryLabel: String? = null,
    onPrimary: (() -> Unit)? = null,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
    note: String? = null,
    isLoading: Boolean = false
) {
    val c = AppTheme.colors
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(c.bg)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 32.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        OnboardingRadarMark()
        Spacer(Modifier.height(24.dp))
        Text(
            text = title,
            style = AppTheme.type.title1.copy(fontSize = 22.sp),
            color = c.text,
            textAlign = TextAlign.Center
        )
        if (!body.isNullOrBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = body,
                style = AppTheme.type.body,
                color = c.muted,
                textAlign = TextAlign.Center
            )
        }
        if (isLoading) {
            Box(
                modifier = Modifier
                    .padding(top = 24.dp)
                    .height(52.dp),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(28.dp),
                    color = c.accent,
                    strokeWidth = 2.5.dp
                )
            }
        } else {
            if (primaryLabel != null && onPrimary != null) {
                PrimaryButton(
                    text = primaryLabel,
                    onClick = onPrimary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 24.dp)
                )
            }
            if (secondaryLabel != null && onSecondary != null) {
                AppTextButton(
                    text = secondaryLabel,
                    onClick = onSecondary,
                    color = c.muted,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                )
            }
        }
        if (!note.isNullOrBlank()) {
            Text(
                text = note,
                style = AppTheme.type.micro,
                color = c.muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 12.dp)
            )
        }
    }
}

/** The 132 dp radar mark matching NearbySetupScreen, scaled from its 132-unit grid. */
@Composable
internal fun OnboardingRadarMark(modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Canvas(modifier.size(132.dp)) {
        val s = size.width / 132f
        val center = Offset(66f * s, 66f * s)
        val line = 1.5.dp.toPx()
        drawCircle(color = c.line2, radius = 62f * s, center = center, style = Stroke(width = line))
        drawCircle(color = c.line2, radius = 42f * s, center = center, style = Stroke(width = line))
        drawCircle(color = c.accentSoft, radius = 22f * s, center = center)
        drawCircle(color = c.accent, radius = 8f * s, center = center)
        listOf(Offset(24f, 44f), Offset(108f, 52f), Offset(92f, 110f)).forEach { p ->
            drawCircle(color = c.surface2, radius = 7f * s, center = Offset(p.x * s, p.y * s))
            drawCircle(color = c.line2, radius = 7f * s, center = Offset(p.x * s, p.y * s), style = Stroke(width = line))
        }
    }
}
