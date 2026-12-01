package com.bitchat.android.onboarding

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import com.bitchat.android.R
import com.bitchat.android.shell.ShellThemeFor

/**
 * Loading screen shown while permissions are being requested or Nearby is starting.
 */
@Composable
fun InitializingScreen(modifier: Modifier = Modifier) {
    OnboardingStepLayout(
        title = stringResource(R.string.p5_onboarding_setting_up_title),
        body = stringResource(R.string.p5_onboarding_setting_up_body),
        modifier = modifier,
        isLoading = true
    )
}

/**
 * Error screen shown if setup cannot finish (for example when required permissions are denied).
 */
@Composable
fun InitializationErrorScreen(
    modifier: Modifier = Modifier,
    errorMessage: String,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit
) {
    OnboardingStepLayout(
        title = stringResource(R.string.p5_onboarding_error_title),
        body = stringResource(onboardingErrorBodyRes(errorMessage)),
        modifier = modifier,
        primaryLabel = stringResource(R.string.p5_onboarding_try_again),
        onPrimary = onRetry,
        secondaryLabel = stringResource(R.string.p5_onboarding_open_settings),
        onSecondary = onOpenSettings
    )
}

@StringRes
internal fun onboardingErrorBodyRes(errorMessage: String): Int = when {
    errorMessage.contains("doesn't support Bluetooth", ignoreCase = true) ->
        R.string.p5_onboarding_bluetooth_unsupported_body
    errorMessage.contains("Location services are not available", ignoreCase = true) ->
        R.string.p5_onboarding_location_unavailable_body
    else ->
        R.string.p5_onboarding_error_body
}

// ----- Previews -----

@Preview(name = "Setting up, light", showBackground = true, heightDp = 640)
@Composable
private fun InitializingLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        InitializingScreen()
    }
}

@Preview(name = "Setting up, dark", showBackground = true, heightDp = 640)
@Composable
private fun InitializingDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        InitializingScreen()
    }
}

@Preview(name = "Setup error, light", showBackground = true, heightDp = 640)
@Composable
private fun InitializationErrorLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        InitializationErrorScreen(errorMessage = "", onRetry = {}, onOpenSettings = {})
    }
}

@Preview(name = "Setup error, dark", showBackground = true, heightDp = 640)
@Composable
private fun InitializationErrorDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        InitializationErrorScreen(errorMessage = "", onRetry = {}, onOpenSettings = {})
    }
}
