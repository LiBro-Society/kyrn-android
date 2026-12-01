package com.bitchat.android.feed.media

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import coil.compose.AsyncImage
import coil.compose.AsyncImagePainter
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.bitchat.android.R
import com.bitchat.android.features.media.LocalChatMediaPolicy
import com.bitchat.android.net.ArtiTorManager
import com.bitchat.android.net.OkHttpProvider
import com.bitchat.android.net.TorPreferenceManager
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.ui.kit.AppIcon
import com.bitchat.android.ui.kit.IconButton48
import com.bitchat.android.ui.kit.icons.AppIcons
import com.bitchat.android.ui.screens.common.LocalRemoteImage
import com.bitchat.android.ui.screens.common.RemoteImageContent
import com.bitchat.android.ui.screens.post.LocalVideoThumbnailProvider
import com.bitchat.android.ui.screens.post.VideoPreview
import com.bitchat.android.ui.screens.post.VideoThumbnailProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

/** True when Android Data Saver is actively restricting background/auto media on a metered network. */
internal fun isDataSaverBlocking(context: Context): Boolean = try {
    val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    cm != null &&
        cm.isActiveNetworkMetered &&
        cm.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
} catch (_: Exception) {
    false
}

@Composable
private fun rememberDataSaverBlocking(): Boolean {
    val context = LocalContext.current
    var blocking by remember(context) { mutableStateOf(isDataSaverBlocking(context)) }
    DisposableEffect(context) {
        val app = context.applicationContext
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val refresh = { blocking = isDataSaverBlocking(app) }
        refresh()

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                refresh()
            }
        }
        val filter = IntentFilter(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED)
        try {
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (_: Exception) {
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refresh()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
            override fun onLost(network: Network) = refresh()
        }
        if (cm != null) {
            try {
                cm.registerDefaultNetworkCallback(callback)
            } catch (_: Exception) {
            }
        }

        onDispose {
            try { app.unregisterReceiver(receiver) } catch (_: Exception) { }
            if (cm != null) {
                try { cm.unregisterNetworkCallback(callback) } catch (_: Exception) { }
            }
        }
    }
    return blocking
}

/**
 * Provides the Coil-backed picture loader to every `RemoteImage` below it.
 * Local `content://` and `file://` URIs always display (e.g. compose previews and queued photo posts).
 * Remote URLs load only when `autoLoad` is on OR `userApproved` is true (explicit tap on placeholder).
 */
@Composable
fun ProvideRemoteImages(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val loader = remember(context) { PictureLoader.get(context) }
    val autoLoad by PictureSettings.autoLoad.collectAsState()
    val torMode by TorPreferenceManager.modeFlow.collectAsState()
    val torStatus by remember { ArtiTorManager.getInstance() }.statusFlow.collectAsState()
    val dataSaverBlocking = rememberDataSaverBlocking()
    val torReady = remember(torMode, torStatus) { VideoThumbnails.isTorRouteReady() }
    val canExtractVideoThumb = VideoThumbnailPolicy.canExtract(
        autoLoadPictures = autoLoad,
        dataSaverActive = dataSaverBlocking,
        torReady = torReady
    )

    val host: RemoteImageContent = remember(loader, autoLoad, torReady, context) {
        { url, description, modifier, userApproved, fit, offlinePlaceholder, onLoadedChange ->
            val c = AppTheme.colors
            Box(
                modifier.background(if (fit) androidx.compose.ui.graphics.Color.Transparent else c.surface2).clipToBounds(),
                contentAlignment = Alignment.Center
            ) {
                val isLocalUri = url.startsWith("content://", ignoreCase = true) ||
                    url.startsWith("file://", ignoreCase = true)
                val localFile = remember(url, context) {
                    if (isLocalUri ||
                        url.startsWith("https://", ignoreCase = true) ||
                        url.startsWith("http://", ignoreCase = true)
                    ) {
                        null
                    } else {
                        LocalChatMediaPolicy.resolveAllowedLocalImageFile(context, url)
                    }
                }
                val isRemoteHttps = url.startsWith("https://", ignoreCase = true) &&
                    PicturePolicy.shouldLoad(autoLoad, tappedToLoad = userApproved)

                if (!offlinePlaceholder && onLoadedChange == null) {
                    if (isLocalUri || isRemoteHttps) {
                        AsyncImage(
                            model = url,
                            imageLoader = loader,
                            contentDescription = description,
                            contentScale = if (fit) ContentScale.Fit else ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else if (localFile != null) {
                        AsyncImage(
                            model = ImageRequest.Builder(context)
                                .data(localFile)
                                .build(),
                            imageLoader = loader,
                            contentDescription = description,
                            contentScale = if (fit) ContentScale.Fit else ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                } else {
                    val canFetchNetwork = (if (offlinePlaceholder) LocalIsOnline.current else true) && torReady
                    var loadState by remember(url) {
                        mutableStateOf<AsyncImagePainter.State>(AsyncImagePainter.State.Empty)
                    }
                    var retryKey by remember(url) { mutableIntStateOf(0) }
                    var wasReady by remember(url) { mutableStateOf(canFetchNetwork) }

                    if (offlinePlaceholder) {
                        LaunchedEffect(canFetchNetwork, url) {
                            val nextKey = nextRetryKeyOnConnectivityChange(
                                currentRetryKey = retryKey,
                                wasOnline = wasReady,
                                isOnline = canFetchNetwork,
                                hasFailedOrPlaceholder = loadState is AsyncImagePainter.State.Error
                            )
                            wasReady = canFetchNetwork
                            if (nextKey != retryKey) {
                                loadState = AsyncImagePainter.State.Empty
                                retryKey = nextKey
                            }
                        }
                    }

                    val displayState = resolveRemotePhotoState(
                        url = url,
                        isAllowedLocalPath = localFile != null,
                        autoLoad = autoLoad,
                        userApproved = userApproved,
                        isOnline = canFetchNetwork,
                        offlinePlaceholderEnabled = offlinePlaceholder,
                        loadFailed = loadState is AsyncImagePainter.State.Error
                    )
                    val isLoaded = displayState == RemotePhotoDisplayState.IMAGE &&
                        loadState is AsyncImagePainter.State.Success
                    if (onLoadedChange != null) {
                        val currentOnLoadedChange by rememberUpdatedState(onLoadedChange)
                        LaunchedEffect(url, isLoaded) {
                            currentOnLoadedChange(isLoaded)
                        }
                    }

                    when (displayState) {
                        RemotePhotoDisplayState.OFFLINE_PLACEHOLDER -> {
                            OfflinePhotoPlaceholder(Modifier.fillMaxSize())
                        }
                        RemotePhotoDisplayState.IMAGE -> {
                            val contentScale = if (fit) ContentScale.Fit else ContentScale.Crop
                            if (localFile != null) {
                                val request = remember(localFile, context) {
                                    ImageRequest.Builder(context)
                                        .data(localFile)
                                        .build()
                                }
                                AsyncImage(
                                    model = request,
                                    imageLoader = loader,
                                    contentDescription = description,
                                    contentScale = contentScale,
                                    onState = { loadState = it },
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else if (isLocalUri) {
                                AsyncImage(
                                    model = url,
                                    imageLoader = loader,
                                    contentDescription = description,
                                    contentScale = contentScale,
                                    onState = { loadState = it },
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else {
                                val allowNetwork = !offlinePlaceholder || shouldAllowNetworkForRemotePhoto(
                                    isOnline = canFetchNetwork,
                                    alreadyLoaded = loadState is AsyncImagePainter.State.Success
                                )
                                val request = remember(url, retryKey, allowNetwork, context) {
                                    ImageRequest.Builder(context)
                                        .data(url)
                                        .networkCachePolicy(if (allowNetwork) CachePolicy.ENABLED else CachePolicy.DISABLED)
                                        .setParameter("retry", retryKey, memoryCacheKey = null)
                                        .build()
                                }
                                AsyncImage(
                                    model = request,
                                    imageLoader = loader,
                                    contentDescription = description,
                                    contentScale = contentScale,
                                    onState = { loadState = it },
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }
                        RemotePhotoDisplayState.TAP_TO_LOAD,
                        RemotePhotoDisplayState.EMPTY -> Unit
                    }
                }
            }
        }
    }
    val videoThumbProvider = remember(context, canExtractVideoThumb) {
        object : VideoThumbnailProvider {
            override val canExtract: Boolean = canExtractVideoThumb

            override fun peek(videoUrl: String): VideoPreview? {
                if (!canExtract) return null
                return VideoThumbnails.peek(videoUrl)?.let { VideoPreview(it.uri, it.formattedDuration) }
            }

            override suspend fun load(videoUrl: String): VideoPreview? {
                if (!canExtract) return null
                return VideoThumbnails.load(
                    context = context,
                    videoUrl = videoUrl,
                    autoLoadPictures = { PictureSettings.autoLoad.value },
                    dataSaverActive = { isDataSaverBlocking(context) },
                    torReady = { VideoThumbnails.isTorRouteReady() }
                )?.let { VideoPreview(it.uri, it.formattedDuration) }
            }
        }
    }
    CompositionLocalProvider(
        LocalRemoteImage provides host,
        LocalVideoThumbnailProvider provides videoThumbProvider,
        content = content
    )
}

@Composable
private fun OfflinePhotoPlaceholder(modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Box(
        modifier = modifier
            .background(c.surface2)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            AppIcon(AppIcons.Image, tint = c.muted, size = 16.dp)
            Text(
                text = stringResource(R.string.p5_photo_loads_when_online),
                style = AppTheme.type.caption,
                color = c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** Result of making a video ready to play. */
internal sealed class VideoFile {
    class Ready(val file: File) : VideoFile()
    object Failed : VideoFile()
}

/** Downloads [url] through the app's OkHttp client (so Tor applies) into the cache, capped at [PicturePolicy.MAX_VIDEO_BYTES]. */
internal suspend fun fetchVideo(cacheDir: File, url: String): VideoFile = withContext(Dispatchers.IO) {
    if (!url.startsWith("https://", ignoreCase = true) || !VideoThumbnails.isTorRouteReady()) {
        return@withContext VideoFile.Failed
    }
    var tmp: File? = null
    var renamed = false
    try {
        val dir = File(cacheDir, "videos").apply { mkdirs() }
        val name = MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
        val file = File(dir, "$name.mp4")
        if (file.exists() && file.length() > 0) return@withContext VideoFile.Ready(file)
        tmp = File(dir, "$name.${java.util.UUID.randomUUID()}.part")
        OkHttpProvider.httpClient().newBuilder()
            .callTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .build()
            .newCall(Request.Builder().url(url).build()).execute().use { resp ->
            val body = resp.body
            if (!resp.isSuccessful || !PicturePolicy.declaredLengthAllowed(body.contentLength(), PicturePolicy.MAX_VIDEO_BYTES)) {
                return@withContext VideoFile.Failed
            }
            var total = 0L
            body.byteStream().use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > PicturePolicy.MAX_VIDEO_BYTES) {
                            return@withContext VideoFile.Failed
                        }
                        out.write(buf, 0, n)
                    }
                }
            }
        }
        renamed = tmp.renameTo(file)
        if (!renamed) return@withContext VideoFile.Failed
        VideoFile.Ready(file)
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        VideoFile.Failed
    } finally {
        // Clean up partial .part files on error, size cap, or cancellation.
        if (!renamed) {
            runCatching { tmp?.delete() }
        }
    }
}

/**
 * Full-screen video, started by a tap and never by itself. The file is fetched through the app's own
 * network client first, so Tor settings apply, then played in a plain [VideoView] (no player library).
 */
@Composable
fun FullScreenVideo(url: String, onClose: () -> Unit) {
    val context = LocalContext.current
    var state by remember(url) { mutableStateOf<VideoFile?>(null) }
    LaunchedEffect(url) { state = fetchVideo(context.cacheDir, url) }
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
            when (val s = state) {
                null -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = AppTheme.colors.accent)
                is VideoFile.Failed -> Text(
                    stringResource(R.string.p5_video_failed),
                    color = androidx.compose.ui.graphics.Color.White,
                    modifier = Modifier.align(Alignment.Center)
                )
                is VideoFile.Ready -> AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            val controller = MediaController(ctx)
                            controller.setAnchorView(this)
                            setMediaController(controller)
                            setVideoURI(Uri.fromFile(s.file))
                            setOnPreparedListener { start() }
                        }
                    },
                    onRelease = { it.stopPlayback() }
                )
            }
            IconButton48(
                icon = AppIcons.Close,
                contentDescription = stringResource(R.string.p5_close),
                onClick = onClose,
                tint = androidx.compose.ui.graphics.Color.White,
                modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding()
            )
        }
    }
}
