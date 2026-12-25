package app.kyrn.feed.media

import android.content.Context
import app.kyrn.services.KyrnPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

object PictureSettings {
    private const val KEY_AUTO_LOAD = "load_pictures_automatically"

    private val _autoLoad = MutableStateFlow(true)
    val autoLoad: StateFlow<Boolean> = _autoLoad

    fun init(context: Context) {
        _autoLoad.value = parse(
            try {
                val p = KyrnPrefs.shell(context)
                if (p.contains(KEY_AUTO_LOAD)) p.getBoolean(KEY_AUTO_LOAD, true) else null
            } catch (_: Exception) {
                null
            }
        )
    }

    fun set(context: Context, value: Boolean) {
        _autoLoad.value = value
        try {
            KyrnPrefs.shell(context).edit().putBoolean(KEY_AUTO_LOAD, value).apply()
        } catch (_: Exception) {
        }
    }

    fun parse(stored: Boolean?): Boolean = stored ?: true
}

object PicturePolicy {
    const val MAX_BYTES: Long = 10L * 1024 * 1024

    const val MAX_VIDEO_THUMBNAIL_BYTES: Long = 1_572_864L

    const val MAX_VIDEO_THUMBNAIL_TAIL_BYTES: Long = 2L * 1024 * 1024

    const val MAX_VIDEO_THUMBNAIL_WIDTH: Int = 640

    const val MAX_CONCURRENT_THUMBNAIL_JOBS: Int = 2

    fun shouldLoad(autoLoad: Boolean, tappedToLoad: Boolean): Boolean = autoLoad || tappedToLoad

    fun declaredLengthAllowed(contentLength: Long, cap: Long = MAX_BYTES): Boolean =
        contentLength < 0 || contentLength <= cap
}
