package com.bitchat.android.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import com.bitchat.android.R
import com.bitchat.android.shell.ShellThemeFor

/**
 * Permission explanation screen shown before requesting permissions.
 */
@Composable
fun PermissionExplanationScreen(
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") permissionCategories: List<PermissionCategory>,
    onContinue: () -> Unit
) {
    OnboardingStepLayout(
        title = stringResource(R.string.p5_onboarding_permissions_title),
        body = stringResource(R.string.p5_onboarding_permissions_body),
        modifier = modifier,
        primaryLabel = stringResource(R.string.p5_onboarding_continue),
        onPrimary = onContinue,
        note = stringResource(R.string.p5_onboarding_permissions_note)
    )
}

// ----- Previews -----

@Preview(name = "Permissions, light", showBackground = true, heightDp = 640)
@Composable
private fun PermissionExplanationLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        PermissionExplanationScreen(permissionCategories = emptyList(), onContinue = {})
    }
}

@Preview(name = "Permissions, dark", showBackground = true, heightDp = 640)
@Composable
private fun PermissionExplanationDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        PermissionExplanationScreen(permissionCategories = emptyList(), onContinue = {})
    }
}
