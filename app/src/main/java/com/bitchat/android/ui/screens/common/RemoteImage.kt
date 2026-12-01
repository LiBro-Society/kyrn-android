package com.bitchat.android.ui.screens.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.bitchat.android.shell.AppTheme

/**
 * Draws a remote picture (post pictures, profile pictures, banners, video thumbnails).
 *
 * Screen layouts only call [RemoteImage]. The real loader is provided through
 * [LocalRemoteImage] by [com.bitchat.android.feed.media.ProvideRemoteImages]. [userApproved] is true only when the user
 * explicitly tapped a hidden picture placeholder so "Load pictures automatically = OFF" blocks
 * all unapproved remote loads.
 */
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
