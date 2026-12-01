package com.bitchat.android.feed.media

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * "Load pictures automatically" setting (on by default). When off, pictures show a
 * "Tap to load picture" placeholder and load one at a time on tap.
 */
object PictureSettings {
    private const val PREFS = "shell_p5"
    private const val KEY_AUTO_LOAD = "load_pictures_automatically"

    private val _autoLoad = MutableStateFlow(true)
    val autoLoad: StateFlow<Boolean> = _autoLoad

    fun init(context: Context) {
        _autoLoad.value = parse(
            try {
                val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                if (p.contains(KEY_AUTO_LOAD)) p.getBoolean(KEY_AUTO_LOAD, true) else null
            } catch (_: Exception) {
                null
            }
        )
    }

    fun set(context: Context, value: Boolean) {
        _autoLoad.value = value
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_AUTO_LOAD, value).apply()
        } catch (_: Exception) {
        }
    }

    /** A missing stored value means the default: on. */
    fun parse(stored: Boolean?): Boolean = stored ?: true
}

/** The rule the picture host applies for one picture. Pure so it can be tested. */
object PicturePolicy {
    /** Largest picture we download, in bytes (10 MB). */
    const val MAX_BYTES: Long = 10L * 1024 * 1024

    /** Largest video we download for playback, in bytes (50 MB). */
    const val MAX_VIDEO_BYTES: Long = 50L * 1024 * 1024

    /** Maximum prefix bytes fetched from a video to extract a thumbnail (1.5 MiB: bytes=0-1572863). */
    const val MAX_VIDEO_THUMBNAIL_BYTES: Long = 1_572_864L

    /** Target maximum width in pixels for extracted video JPEG thumbnails. */
    const val MAX_VIDEO_THUMBNAIL_WIDTH: Int = 640

    /** Maximum number of video thumbnail extraction jobs running at once. */
    const val MAX_CONCURRENT_THUMBNAIL_JOBS: Int = 2

    /** Should the picture be fetched now? Yes with the setting on, or after the user tapped this one. */
    fun shouldLoad(autoLoad: Boolean, tappedToLoad: Boolean): Boolean = autoLoad || tappedToLoad

    /** A declared length over the cap is refused before any body is read; unknown length is checked while reading. */
    fun declaredLengthAllowed(contentLength: Long, cap: Long = MAX_BYTES): Boolean =
        contentLength < 0 || contentLength <= cap
}
