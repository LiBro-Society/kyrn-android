package com.bitchat.android.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import com.bitchat.android.R
import com.bitchat.android.shell.ShellThemeFor

/**
 * Screen shown when checking Bluetooth status or asking to turn on Bluetooth.
 */
@Composable
fun BluetoothCheckScreen(
    modifier: Modifier = Modifier,
    status: BluetoothStatus,
    onEnableBluetooth: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onRetry: () -> Unit,
    onSkip: () -> Unit,
    isLoading: Boolean = false
) {
    when (status) {
        BluetoothStatus.DISABLED -> {
            OnboardingStepLayout(
                title = stringResource(R.string.p5_onboarding_bluetooth_title),
                body = stringResource(R.string.p5_onboarding_bluetooth_body),
                modifier = modifier,
                primaryLabel = stringResource(R.string.p5_onboarding_bluetooth_cta),
                onPrimary = onEnableBluetooth,
                secondaryLabel = stringResource(R.string.p5_onboarding_not_now),
                onSecondary = onSkip,
                isLoading = isLoading
            )
        }
        BluetoothStatus.NOT_SUPPORTED -> {
            OnboardingStepLayout(
                title = stringResource(R.string.p5_onboarding_bluetooth_unsupported_title),
                body = stringResource(R.string.p5_onboarding_bluetooth_unsupported_body),
                modifier = modifier,
                primaryLabel = stringResource(R.string.p5_onboarding_continue),
                onPrimary = onSkip
            )
        }
        BluetoothStatus.ENABLED -> {
            OnboardingStepLayout(
                title = stringResource(R.string.p5_onboarding_bluetooth_checking),
                modifier = modifier,
                isLoading = true
            )
        }
    }
}

// ----- Previews -----

@Preview(name = "Bluetooth off, light", showBackground = true, heightDp = 640)
@Composable
private fun BluetoothCheckLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        BluetoothCheckScreen(
            status = BluetoothStatus.DISABLED,
            onEnableBluetooth = {},
            onRetry = {},
            onSkip = {}
        )
    }
}

@Preview(name = "Bluetooth off, dark", showBackground = true, heightDp = 640)
@Composable
private fun BluetoothCheckDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        BluetoothCheckScreen(
            status = BluetoothStatus.DISABLED,
            onEnableBluetooth = {},
            onRetry = {},
            onSkip = {}
        )
    }
}
