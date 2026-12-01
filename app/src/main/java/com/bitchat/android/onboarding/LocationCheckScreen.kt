package com.bitchat.android.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import com.bitchat.android.R
import com.bitchat.android.shell.ShellThemeFor

/**
 * Screen shown on older Android versions when system location services are needed for Bluetooth scanning.
 */
@Composable
fun LocationCheckScreen(
    modifier: Modifier = Modifier,
    status: LocationStatus,
    onEnableLocation: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onRetry: () -> Unit,
    onSkip: () -> Unit = {},
    isLoading: Boolean = false
) {
    when (status) {
        LocationStatus.DISABLED -> {
            OnboardingStepLayout(
                title = stringResource(R.string.p5_onboarding_location_title),
                body = stringResource(R.string.p5_onboarding_location_body),
                modifier = modifier,
                primaryLabel = stringResource(R.string.p5_onboarding_continue),
                onPrimary = onEnableLocation,
                isLoading = isLoading
            )
        }
        LocationStatus.NOT_AVAILABLE -> {
            OnboardingStepLayout(
                title = stringResource(R.string.p5_onboarding_location_unavailable_title),
                body = stringResource(R.string.p5_onboarding_location_unavailable_body),
                modifier = modifier,
                primaryLabel = stringResource(R.string.p5_onboarding_continue),
                onPrimary = onSkip
            )
        }
        LocationStatus.ENABLED -> {
            OnboardingStepLayout(
                title = stringResource(R.string.p5_onboarding_location_checking),
                modifier = modifier,
                isLoading = true
            )
        }
    }
}

// ----- Previews -----

@Preview(name = "Location, light", showBackground = true, heightDp = 640)
@Composable
private fun LocationCheckLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        LocationCheckScreen(
            status = LocationStatus.DISABLED,
            onEnableLocation = {},
            onRetry = {}
        )
    }
}

@Preview(name = "Location, dark", showBackground = true, heightDp = 640)
@Composable
private fun LocationCheckDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        LocationCheckScreen(
            status = LocationStatus.DISABLED,
            onEnableLocation = {},
            onRetry = {}
        )
    }
}
