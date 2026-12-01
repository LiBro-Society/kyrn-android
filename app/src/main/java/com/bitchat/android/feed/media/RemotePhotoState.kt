package com.bitchat.android.feed.media

import androidx.compose.runtime.compositionLocalOf

/**
 * Live validated-internet state provided by the shell so opted-in chat and post photos
 * can show a calm offline placeholder and retry automatically when connectivity returns.
 */
val LocalIsOnline = compositionLocalOf { true }

/** Display state resolved for a single photo slot. */
enum class RemotePhotoDisplayState {
    /** Blocked by PicturePolicy.shouldLoad; never loads or shows offline copy. */
    TAP_TO_LOAD,
    /** Attempt or display the image (from memory/disk cache, local file, or network). */
    IMAGE,
    /** Allowed remote https:// photo that failed while offline (opted-in callers only). */
    OFFLINE_PLACEHOLDER,
    /** Request chat or unsupported/disallowed URL/path; renders nothing and makes no request. */
    EMPTY
}

/**
 * Pure decision for what state a photo slot should show.
 */
fun resolveRemotePhotoState(
    url: String,
    isAllowedLocalPath: Boolean,
    autoLoad: Boolean,
    userApproved: Boolean,
    isOnline: Boolean,
    offlinePlaceholderEnabled: Boolean,
    loadFailed: Boolean,
    isRequest: Boolean = false
): RemotePhotoDisplayState {
    if (isRequest) return RemotePhotoDisplayState.EMPTY
    val trimmed = url.trim()
    val isLocalUri = trimmed.startsWith("content://", ignoreCase = true) ||
        trimmed.startsWith("file://", ignoreCase = true)
    if (isLocalUri || isAllowedLocalPath) {
        return RemotePhotoDisplayState.IMAGE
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

/**
 * Advances the retry key only on an offline -> online transition for an uncached/failed photo.
 * Staying offline or already loaded never increments the retry key.
 */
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

/**
 * Allows Coil network reads when online, or keeps the request unchanged once already loaded
 * so going offline does not reload or flicker an already-visible cached photo.
 */
fun shouldAllowNetworkForRemotePhoto(
    isOnline: Boolean,
    alreadyLoaded: Boolean
): Boolean = isOnline || alreadyLoaded
