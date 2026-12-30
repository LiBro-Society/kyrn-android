package app.kyrn.ui.screens.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import app.kyrn.shell.AppTheme

typealias RemoteImageContent = @Composable (
    url: String,
    description: String?,
    modifier: Modifier,
    userApproved: Boolean,
    fit: Boolean,
    offlinePlaceholder: Boolean,
    onLoadedChange: ((Boolean) -> Unit)?
) -> Unit

private val PlaceholderImage: RemoteImageContent = { _, description, modifier, _, _, _, _ ->
    Box(
        modifier
            .background(AppTheme.colors.surface2)
            .semantics { if (description != null) contentDescription = description }
    )
}

val LocalRemoteImage = staticCompositionLocalOf { PlaceholderImage }

val LocalTransparentRemoteImagePlaceholder = staticCompositionLocalOf { false }

@Composable
fun RemoteImage(
    url: String,
    description: String?,
    modifier: Modifier = Modifier,
    userApproved: Boolean = false,
    fit: Boolean = false,
    offlinePlaceholder: Boolean = false,
    onLoadedChange: ((Boolean) -> Unit)? = null
) {
    LocalRemoteImage.current(
        url,
        description,
        modifier,
        userApproved,
        fit,
        offlinePlaceholder,
        onLoadedChange
    )
}
