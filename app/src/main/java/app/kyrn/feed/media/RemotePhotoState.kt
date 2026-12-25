package app.kyrn.feed.media

import androidx.compose.runtime.compositionLocalOf

val LocalIsOnline = compositionLocalOf { true }

enum class RemotePhotoDisplayState {
    TAP_TO_LOAD,
    IMAGE,
    OFFLINE_PLACEHOLDER,
    EMPTY
}

fun resolveRemotePhotoState(
    url: String,
    isAllowedLocalPath: Boolean,
    autoLoad: Boolean,
    userApproved: Boolean,
    isOnline: Boolean,
    offlinePlaceholderEnabled: Boolean,
    loadFailed: Boolean,
    isRequest: Boolean = false,
    isAllowedLocalUri: Boolean = false
): RemotePhotoDisplayState {
    if (isRequest) return RemotePhotoDisplayState.EMPTY
    val trimmed = url.trim()
    if (isAllowedLocalPath) return RemotePhotoDisplayState.IMAGE
    if (LocalPictureUris.isLocalScheme(trimmed)) {
        return if (isAllowedLocalUri) RemotePhotoDisplayState.IMAGE else RemotePhotoDisplayState.EMPTY
    }
    if (!trimmed.startsWith("https://", ignoreCase = true)) {
        return RemotePhotoDisplayState.EMPTY
    }
    if (!PicturePolicy.shouldLoad(autoLoad, tappedToLoad = userApproved)) {
        return RemotePhotoDisplayState.TAP_TO_LOAD
    }
    if (offlinePlaceholderEnabled && !isOnline && loadFailed) {
        return RemotePhotoDisplayState.OFFLINE_PLACEHOLDER
    }
    return RemotePhotoDisplayState.IMAGE
}

fun nextRetryKeyOnConnectivityChange(
    currentRetryKey: Int,
    wasOnline: Boolean,
    isOnline: Boolean,
    hasFailedOrPlaceholder: Boolean
): Int = if (!wasOnline && isOnline && hasFailedOrPlaceholder) {
    currentRetryKey + 1
} else {
    currentRetryKey
}

fun shouldAllowNetworkForRemotePhoto(
    isOnline: Boolean,
    alreadyLoaded: Boolean
): Boolean = isOnline || alreadyLoaded
