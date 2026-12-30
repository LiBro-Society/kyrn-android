package app.kyrn.feed.media

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import coil.compose.AsyncImage
import coil.compose.AsyncImagePainter
import coil.request.CachePolicy
import coil.request.ImageRequest
import app.kyrn.R
import app.kyrn.features.media.LocalChatMediaPolicy
import app.kyrn.net.RouteController
import app.kyrn.shell.AppTheme
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.common.LocalRemoteImage
import app.kyrn.ui.screens.common.LocalTransparentRemoteImagePlaceholder
import app.kyrn.ui.screens.common.RemoteImageContent
import app.kyrn.ui.screens.post.LocalVideoThumbnailProvider
import app.kyrn.ui.screens.post.VideoPreview
import app.kyrn.ui.screens.post.VideoThumbnailProvider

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

@Composable
fun ProvideRemoteImages(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val loader = remember(context) { PictureLoader.get(context) }
    val autoLoad by PictureSettings.autoLoad.collectAsState()
    val torMode by RouteController.modeFlow.collectAsState()
    val torStatus by RouteController.statusFlow.collectAsState()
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
            val transparentBg = fit || LocalTransparentRemoteImagePlaceholder.current
            Box(
                modifier.background(if (transparentBg) androidx.compose.ui.graphics.Color.Transparent else c.surface2).clipToBounds(),
                contentAlignment = Alignment.Center
            ) {
                val isLocalScheme = LocalPictureUris.isLocalScheme(url)
                val isLocalUri = remember(url, context) { isLocalScheme && LocalPictureUris.isAllowed(context, url) }
                val localFile = remember(url, context) {
                    if (isLocalScheme ||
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
                    if (isLocalUri || (isRemoteHttps && torReady)) {
                        var loadState by remember(url) {
                            mutableStateOf<AsyncImagePainter.State>(AsyncImagePainter.State.Empty)
                        }
                        var retryKey by remember(url) { mutableIntStateOf(0) }
                        val model: Any = if (isRemoteHttps && retryKey > 0) {
                            remember(url, retryKey, context) {
                                ImageRequest.Builder(context)
                                    .data(url)
                                    .setParameter("retry", retryKey, memoryCacheKey = null)
                                    .build()
                            }
                        } else {
                            url
                        }
                        AsyncImage(
                            model = model,
                            imageLoader = loader,
                            contentDescription = description,
                            contentScale = if (fit) ContentScale.Fit else ContentScale.Crop,
                            onState = { loadState = it },
                            modifier = Modifier.fillMaxSize()
                        )
                        if (!transparentBg && isRemoteHttps && loadState is AsyncImagePainter.State.Error) {
                            FailedPhotoPlaceholder(
                                onRetry = {
                                    loadState = AsyncImagePainter.State.Empty
                                    retryKey++
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                        }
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
                        loadFailed = loadState is AsyncImagePainter.State.Error,
                        isAllowedLocalUri = isLocalUri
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
                            } else if (!LocalPictureUris.isLocalScheme(url.trim())) {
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
                                if (!transparentBg && canFetchNetwork && loadState is AsyncImagePainter.State.Error) {
                                    FailedPhotoPlaceholder(
                                        onRetry = {
                                            loadState = AsyncImagePainter.State.Empty
                                            retryKey++
                                        },
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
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

@Composable
private fun FailedPhotoPlaceholder(onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Box(
        modifier = modifier
            .background(c.surface2)
            .clickable(role = Role.Button, onClick = onRetry)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            AppIcon(AppIcons.Image, tint = c.muted, size = 16.dp)
            Text(
                text = stringResource(R.string.p5_photo_failed_retry),
                style = AppTheme.type.caption,
                color = c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
