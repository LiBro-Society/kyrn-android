package com.bitchat.android.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import com.bitchat.android.R
import com.bitchat.android.shell.ShellThemeFor

/**
 * Explanation screen shown before requesting background location permission on older Android versions.
 */
@Composable
fun BackgroundLocationPermissionScreen(
    modifier: Modifier = Modifier,
    onContinue: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onRetry: () -> Unit,
    onSkip: () -> Unit
) {
    OnboardingStepLayout(
        title = stringResource(R.string.p5_onboarding_bg_location_title),
        body = stringResource(R.string.p5_onboarding_bg_location_body),
        modifier = modifier,
        primaryLabel = stringResource(R.string.p5_onboarding_continue),
        onPrimary = onContinue,
        secondaryLabel = stringResource(R.string.p5_onboarding_not_now),
        onSecondary = onSkip,
        note = stringResource(R.string.p5_onboarding_bg_location_note)
    )
}

// ----- Previews -----

@Preview(name = "Background location, light", showBackground = true, heightDp = 640)
@Composable
private fun BackgroundLocationLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        BackgroundLocationPermissionScreen(onContinue = {}, onRetry = {}, onSkip = {})
    }
}

@Preview(name = "Background location, dark", showBackground = true, heightDp = 640)
@Composable
private fun BackgroundLocationDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        BackgroundLocationPermissionScreen(onContinue = {}, onRetry = {}, onSkip = {})
    }
}
