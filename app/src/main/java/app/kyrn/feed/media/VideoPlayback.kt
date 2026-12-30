package app.kyrn.feed.media

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import app.kyrn.net.HttpClientProvider
import okhttp3.Call
import java.io.File

@OptIn(markerClass = [UnstableApi::class])
object VideoPlayback {
    internal const val CACHE_DIR_NAME = "media3"
    internal const val CACHE_MAX_BYTES: Long = 64L * 1024 * 1024
    internal const val MIN_BUFFER_MS = 15_000
    internal const val MAX_BUFFER_MS = 30_000
    internal const val BUFFER_FOR_PLAYBACK_MS = 750
    internal const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 1_500

    private val lock = Any()
    @Volatile
    private var cache: SimpleCache? = null
    @Volatile
    private var databaseProvider: StandaloneDatabaseProvider? = null

    internal val mediaCallFactory: Call.Factory = Call.Factory { request ->
        val url = request.url
        val isLoopback = app.kyrn.BuildConfig.DEBUG &&
            (url.host == "127.0.0.1" || url.host.equals("localhost", ignoreCase = true) || url.host == "::1")
        if (!url.isHttps && !isLoopback) {
            throw java.io.IOException("Refused non-HTTPS video media URL")
        }
        HttpClientProvider.mediaStreamClient().newCall(request)
    }

    internal fun networkDataSourceFactory(callFactory: Call.Factory = mediaCallFactory): OkHttpDataSource.Factory =
        OkHttpDataSource.Factory(callFactory)

    internal fun dataSourceFactory(context: Context, callFactory: Call.Factory = mediaCallFactory): DataSource.Factory =
        CacheDataSource.Factory()
            .setCache(cache(context))
            .setUpstreamDataSourceFactory(networkDataSourceFactory(callFactory))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    internal fun fastStartLoadControl(): DefaultLoadControl =
        DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                MIN_BUFFER_MS,
                MAX_BUFFER_MS,
                BUFFER_FOR_PLAYBACK_MS,
                BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
            )
            .build()

    fun newPlayer(context: Context): ExoPlayer {
        val app = context.applicationContext
        return ExoPlayer.Builder(app)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory(app)))
            .setLoadControl(fastStartLoadControl())
            .build()
    }

    fun mediaItem(url: String): MediaItem {
        val builder = MediaItem.Builder().setUri(url)
        if (VideoThumbnailPolicy.isHlsPlaylist(url)) builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        return builder.build()
    }

    private fun cache(context: Context): SimpleCache {
        cache?.let { return it }
        return synchronized(lock) {
            cache ?: run {
                val app = context.applicationContext
                SimpleCache(
                    File(app.cacheDir, CACHE_DIR_NAME),
                    LeastRecentlyUsedCacheEvictor(CACHE_MAX_BYTES),
                    database(app)
                ).also { cache = it }
            }
        }
    }

    private fun database(app: Context): StandaloneDatabaseProvider =
        databaseProvider ?: StandaloneDatabaseProvider(app).also { databaseProvider = it }

    fun clear(context: Context) {
        synchronized(lock) {
            val app = context.applicationContext
            runCatching { cache?.release() }
            cache = null
            runCatching { SimpleCache.delete(File(app.cacheDir, CACHE_DIR_NAME), database(app)) }
            runCatching { File(app.cacheDir, CACHE_DIR_NAME).deleteRecursively() }
        }
    }
}

internal data class VideoSessionState(
    val positionMs: Long = 0L,
    val playWhenReady: Boolean = true,
    val muted: Boolean = false
)

internal object VideoPlayerRules {
    fun shouldHoldPlayer(onScreen: Boolean, appInForeground: Boolean, networkReady: Boolean): Boolean =
        onScreen && appInForeground && networkReady

    fun afterRelease(
        state: VideoSessionState,
        positionMs: Long,
        wasPlaying: Boolean,
        appInForeground: Boolean,
        networkReady: Boolean
    ): VideoSessionState = state.copy(
        positionMs = positionMs.coerceAtLeast(0L),
        playWhenReady = wasPlaying && appInForeground && networkReady
    )

    fun shouldKeepScreenOn(playWhenReady: Boolean, playbackState: Int, failed: Boolean): Boolean =
        !failed && playWhenReady && (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING)

    fun isPlayingUi(playWhenReady: Boolean, playbackState: Int): Boolean =
        playWhenReady && playbackState != Player.STATE_ENDED

    fun volume(state: VideoSessionState): Float = if (state.muted) 0f else 1f

    fun progress(positionMs: Long, durationMs: Long): Float =
        if (durationMs <= 0L) 0f else (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)

    fun seekTarget(fraction: Float, durationMs: Long): Long =
        if (durationMs <= 0L) 0L else (fraction.coerceIn(0f, 1f) * durationMs).toLong()

    fun formatTime(ms: Long): String {
        val total = (ms.coerceAtLeast(0L) / 1000L)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }
}
