package com.bitchat.android.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import com.bitchat.android.R
import com.bitchat.android.shell.ShellThemeFor

/**
 * Screen shown when checking battery optimization status or asking to allow background running.
 */
@Composable
fun BatteryOptimizationScreen(
    modifier: Modifier = Modifier,
    status: BatteryOptimizationStatus,
    onDisableBatteryOptimization: () -> Unit,
    onRetry: () -> Unit,
    onSkip: () -> Unit,
    isLoading: Boolean = false
) {
    val context = LocalContext.current

    LaunchedEffect(Unit) {
        BatteryOptimizationPreferenceManager.init(context)
    }

    when (status) {
        BatteryOptimizationStatus.ENABLED -> {
            OnboardingStepLayout(
                title = stringResource(R.string.p5_onboarding_battery_title),
                body = stringResource(R.string.p5_onboarding_battery_body),
                modifier = modifier,
                primaryLabel = stringResource(R.string.p5_onboarding_battery_cta),
                onPrimary = onDisableBatteryOptimization,
                secondaryLabel = stringResource(R.string.p5_onboarding_not_now),
                onSecondary = {
                    BatteryOptimizationPreferenceManager.setSkipped(context, true)
                    onSkip()
                },
                isLoading = isLoading
            )
        }
        BatteryOptimizationStatus.DISABLED -> {
            OnboardingStepLayout(
                title = stringResource(R.string.p5_onboarding_battery_title),
                body = stringResource(R.string.p5_onboarding_battery_ready),
                modifier = modifier,
                isLoading = true
            )
        }
        BatteryOptimizationStatus.NOT_SUPPORTED -> {
            OnboardingStepLayout(
                title = stringResource(R.string.p5_onboarding_battery_not_needed_title),
                body = stringResource(R.string.p5_onboarding_battery_not_needed_body),
                modifier = modifier,
                primaryLabel = stringResource(R.string.p5_onboarding_continue),
                onPrimary = onRetry
            )
        }
    }
}

// ----- Previews -----

@Preview(name = "Battery, light", showBackground = true, heightDp = 640)
@Composable
private fun BatteryOptimizationLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        BatteryOptimizationScreen(
            status = BatteryOptimizationStatus.ENABLED,
            onDisableBatteryOptimization = {},
            onRetry = {},
            onSkip = {}
        )
    }
}

@Preview(name = "Battery, dark", showBackground = true, heightDp = 640)
@Composable
private fun BatteryOptimizationDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        BatteryOptimizationScreen(
            status = BatteryOptimizationStatus.ENABLED,
            onDisableBatteryOptimization = {},
            onRetry = {},
            onSkip = {}
        )
    }
}
