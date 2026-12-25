package app.kyrn.ui.screens.common

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.kyrn.R
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellThemeFor
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.IconButton48
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.update.AppVersion
import app.kyrn.update.UpdateBannerModel
import app.kyrn.update.UpdateCheck

@Composable
fun UpdateBanner(
    banner: UpdateBannerModel,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(14.dp)
    val borderColor = if (banner.isSecurityImportant) c.danger else c.line2
    val icon = if (banner.isSecurityImportant) AppIcons.Shield else AppIcons.ArrowDown
    val iconTint = if (banner.isSecurityImportant) c.danger else c.accent
    val titleColor = if (banner.isSecurityImportant) c.danger else c.text
    val dismissLabel = stringResource(R.string.dismiss)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .clip(shape)
            .background(c.surface, shape)
            .border(1.dp, borderColor, shape)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClick = onOpen)
                .padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            AppIcon(icon = icon, tint = iconTint, size = 18.dp)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = banner.title,
                    style = AppTheme.type.smallSemi,
                    color = titleColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (banner.subtitle != null) {
                    Text(
                        text = banner.subtitle,
                        style = AppTheme.type.caption,
                        color = c.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 1.dp)
                    )
                }
            }
        }
        IconButton48(
            icon = AppIcons.Close,
            contentDescription = dismissLabel,
            onClick = onDismiss,
            tint = c.muted,
            iconSize = 18.dp
        )
    }
}

private val previewNormalBanner = UpdateBannerModel(
    version = AppVersion(1, 1, 0),
    htmlUrl = "https://github.com/LiBro-Society/kyrn-android/releases/tag/v1.1.0",
    isSecurityImportant = false,
    title = UpdateCheck.updateAvailableText(AppVersion(1, 1, 0)),
    subtitle = null
)

private val previewSecurityBanner = UpdateBannerModel(
    version = AppVersion(1, 1, 1),
    htmlUrl = "https://github.com/LiBro-Society/kyrn-android/releases/tag/v1.1.1",
    isSecurityImportant = true,
    title = UpdateCheck.SECURITY_UPDATE_TITLE,
    subtitle = UpdateCheck.updateAvailableText(AppVersion(1, 1, 1))
)

@Preview(name = "Update banner, light", showBackground = true, widthDp = 390)
@Composable
private fun UpdateBannerLightPreview() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.bg)) {
            UpdateBanner(banner = previewNormalBanner, onOpen = {}, onDismiss = {})
        }
    }
}

@Preview(name = "Update banner, dark", showBackground = true, widthDp = 390)
@Composable
private fun UpdateBannerDarkPreview() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.bg)) {
            UpdateBanner(banner = previewNormalBanner, onOpen = {}, onDismiss = {})
        }
    }
}

@Preview(name = "Security update banner, light", showBackground = true, widthDp = 390)
@Composable
private fun UpdateBannerSecurityLightPreview() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.bg)) {
            UpdateBanner(banner = previewSecurityBanner, onOpen = {}, onDismiss = {})
        }
    }
}

@Preview(name = "Security update banner, dark", showBackground = true, widthDp = 390)
@Composable
private fun UpdateBannerSecurityDarkPreview() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        Box(Modifier.background(AppTheme.colors.bg)) {
            UpdateBanner(banner = previewSecurityBanner, onOpen = {}, onDismiss = {})
        }
    }
}
