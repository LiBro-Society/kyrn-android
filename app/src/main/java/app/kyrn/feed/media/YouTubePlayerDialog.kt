package app.kyrn.feed.media

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.net.http.SslError
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.kyrn.R
import app.kyrn.net.RouteController
import app.kyrn.net.RouteMode
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ShellToast
import app.kyrn.ui.kit.AppTextButton
import app.kyrn.ui.kit.IconButton48
import app.kyrn.ui.kit.SecondaryButton
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.post.PostLinks
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object YouTubePlayerCleanup {
    fun wipeAll(context: Context): Boolean {
        val app = context.applicationContext
        val dataDir = runCatching { app.dataDir }.getOrNull() ?: runCatching { app.filesDir?.parentFile }.getOrNull()
        val cacheDir = runCatching { app.cacheDir }.getOrNull()
        val codeCacheDir = runCatching { app.codeCacheDir }.getOrNull()
        val dataWebViewDirs = runCatching {
            dataDir?.listFiles { f -> f.name == "app_webview" || f.name.startsWith("app_webview_") }
                ?.toList()
        }.getOrNull().orEmpty()
        val dirs = (
            listOfNotNull(
                dataDir?.let { File(it, "app_webview") },
                cacheDir?.let { File(it, "WebView") },
                cacheDir?.let { File(it, "org.chromium.android_webview") },
                codeCacheDir?.let { File(it, "WebView") },
                codeCacheDir?.let { File(it, "org.chromium.android_webview") }
            ) + dataWebViewDirs
            ).distinctBy { it.absolutePath }
        val hasWebViewState = dirs.any { it.exists() }
        if (hasWebViewState) {
            runCatching { WebStorage.getInstance().deleteAllData() }
            runCatching {
                val cm = CookieManager.getInstance()
                val latch = CountDownLatch(1)
                cm.removeAllCookies { latch.countDown() }
                latch.await(1_500L, TimeUnit.MILLISECONDS)
                cm.flush()
            }
        }
        var ok = true
        for (dir in dirs) {
            if (dir.exists()) {
                val deleted = runCatching { dir.deleteRecursively() }.getOrDefault(false)
                if (!deleted || dir.exists()) ok = false
            }
        }
        return ok
    }
}

@Composable
fun YouTubePlayerDialog(ref: YouTubeVideoRef, onClose: () -> Unit) {
    val context = LocalContext.current
    val torMode by RouteController.modeFlow.collectAsState()
    val torStatus by RouteController.statusFlow.collectAsState()
    val initialPersistedMode = remember(context) { RouteController.getMode(context) }
    val allowWebView = YouTubeEmbedPolicy.shouldAllowWebView(torMode, torStatus.mode) &&
        YouTubeEmbedPolicy.shouldAllowWebView(initialPersistedMode)

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        if (!allowWebView) {
            YouTubeTorBlockedContent(ref = ref, onClose = onClose)
        } else {
            YouTubeClearnetPlayerContent(ref = ref, onClose = onClose)
        }
    }
}

@Composable
private fun YouTubeTorBlockedContent(ref: YouTubeVideoRef, onClose: () -> Unit) {
    val context = LocalContext.current
    val c = AppTheme.colors
    val copiedMessage = stringResource(R.string.youtube_link_copied)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xE6000000))
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(c.surface)
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(
                    if (ref.isShort) R.string.youtube_badge_shorts else R.string.youtube_badge
                ),
                style = AppTheme.type.title3,
                color = c.text
            )
            Text(
                text = stringResource(R.string.youtube_tor_disabled),
                style = AppTheme.type.body,
                color = c.muted,
                textAlign = TextAlign.Center
            )
            SecondaryButton(
                text = stringResource(R.string.youtube_copy_link),
                onClick = {
                    runCatching {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("YouTube link", ref.canonicalWatchUrl))
                        ShellToast.show(copiedMessage)
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )
            SecondaryButton(
                text = stringResource(R.string.youtube_open_externally),
                onClick = {
                    runCatching {
                        PostLinks.browserIntent(ref.canonicalWatchUrl)?.let(context::startActivity)
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )
            AppTextButton(
                text = stringResource(R.string.youtube_player_close),
                onClick = onClose,
                color = c.muted,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun YouTubeClearnetPlayerContent(ref: YouTubeVideoRef, onClose: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnClose by rememberUpdatedState(onClose)
    val torMode by RouteController.modeFlow.collectAsState()
    val torStatus by RouteController.statusFlow.collectAsState()
    val cleanedUp = remember(ref.videoId) { AtomicBoolean(false) }
    val webViewHolder = remember(ref.videoId) { arrayOfNulls<WebView>(1) }
    var isLoading by remember(ref.videoId) { mutableStateOf(true) }
    var loadError by remember(ref.videoId) { mutableStateOf(false) }
    var loadErrorDetail by remember(ref.videoId) { mutableStateOf<String?>(null) }

    LaunchedEffect(torMode, torStatus.mode) {
        if (!YouTubeEmbedPolicy.shouldAllowWebView(torMode, torStatus.mode)) {
            webViewHolder[0]?.let { wv -> destroyEphemeralWebView(wv, cleanedUp) }
            webViewHolder[0] = null
        }
    }

    DisposableEffect(lifecycleOwner, ref.videoId) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    webViewHolder[0]?.let { wv ->
                        wv.keepScreenOn = false
                        runCatching { wv.onPause() }
                        runCatching { wv.pauseTimers() }
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    webViewHolder[0]?.let { wv ->
                        wv.keepScreenOn = true
                        runCatching { wv.onResume() }
                        runCatching { wv.resumeTimers() }
                    }
                }
                Lifecycle.Event.ON_STOP -> {
                    webViewHolder[0]?.let { wv -> destroyEphemeralWebView(wv, cleanedUp) }
                    webViewHolder[0] = null
                    currentOnClose()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            webViewHolder[0]?.let { wv -> destroyEphemeralWebView(wv, cleanedUp) }
            webViewHolder[0] = null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(
                    if (ref.isShort) R.string.youtube_badge_shorts else R.string.youtube_badge
                ),
                style = AppTheme.type.bodySemi,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Box(
                modifier = Modifier
                    .heightIn(min = 44.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(Color.White.copy(alpha = 0.14f))
                    .border(BorderStroke(1.dp, Color.White.copy(alpha = 0.35f)), RoundedCornerShape(22.dp))
                    .clickable(role = Role.Button) {
                        runCatching {
                            PostLinks.browserIntent(ref.canonicalWatchUrl)?.let(context::startActivity)
                        }
                    }
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.youtube_open_in_youtube),
                    style = AppTheme.type.smallSemi,
                    color = Color.White,
                    maxLines = 1,
                    softWrap = false
                )
            }
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(Color(0x99000000)),
                contentAlignment = Alignment.Center
            ) {
                IconButton48(
                    icon = AppIcons.Close,
                    contentDescription = stringResource(R.string.youtube_player_close),
                    onClick = onClose,
                    tint = Color.White
                )
            }
        }

        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            val targetRatio = if (ref.isShort) 9f / 16f else 16f / 9f
            val playerModifier = if (maxHeight > 0.dp && maxWidth / maxHeight > targetRatio) {
                Modifier
                    .height(maxHeight)
                    .aspectRatio(targetRatio)
            } else {
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(targetRatio)
            }
            key(ref.videoId) {
                Box(modifier = playerModifier, contentAlignment = Alignment.Center) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            wipeWebStorageAndCookies()
                            WebView(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                webViewHolder[0] = this
                                keepScreenOn = true
                                setBackgroundColor(android.graphics.Color.BLACK)
                                configureLockedDownSettings(this)
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?
                                    ): Boolean {
                                        val req = request ?: return true
                                        if (!YouTubeEmbedPolicy.shouldAllowWebView(
                                                RouteController.modeFlow.value,
                                                RouteController.statusFlow.value.mode
                                            )
                                        ) {
                                            return true
                                        }
                                        val urlStr = req.url?.toString().orEmpty()
                                        return !YouTubeEmbedPolicy.isAllowedEmbedUrl(
                                            urlStr,
                                            expectedVideoId = ref.videoId
                                        )
                                    }

                                    override fun shouldInterceptRequest(
                                        view: WebView?,
                                        request: WebResourceRequest?
                                    ): WebResourceResponse? {
                                        val req = request ?: return blockedResponse()
                                        if (!YouTubeEmbedPolicy.shouldAllowWebView(
                                                RouteController.modeFlow.value,
                                                RouteController.statusFlow.value.mode
                                            )
                                        ) {
                                            return blockedResponse()
                                        }
                                        val method = req.method?.uppercase(Locale.ROOT)
                                        if (!YouTubeEmbedPolicy.isAllowedHttpMethod(method)) {
                                            return blockedResponse()
                                        }
                                        val urlStr = req.url?.toString().orEmpty()
                                        return if (YouTubeEmbedPolicy.isAllowedResourceUrl(
                                                urlStr,
                                                req.isForMainFrame,
                                                expectedVideoId = ref.videoId
                                            )
                                        ) {
                                            null
                                        } else {
                                            blockedResponse()
                                        }
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        isLoading = false
                                    }

                                    override fun onReceivedError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        error: WebResourceError?
                                    ) {
                                        val urlStr = request?.url?.toString().orEmpty()
                                        if (request?.isForMainFrame == true ||
                                            YouTubeEmbedPolicy.isAllowedEmbedUrl(urlStr)
                                        ) {
                                            isLoading = false
                                            loadError = true
                                            val desc = error?.description?.toString()
                                                ?.filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
                                                ?.trim()
                                                ?.take(80)
                                            loadErrorDetail = desc?.takeIf { it.isNotBlank() }
                                                ?: error?.errorCode?.let { "Error $it" }
                                        }
                                    }

                                    override fun onReceivedHttpError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        errorResponse: WebResourceResponse?
                                    ) {
                                        val urlStr = request?.url?.toString().orEmpty()
                                        if (request?.isForMainFrame == true ||
                                            YouTubeEmbedPolicy.isAllowedEmbedUrl(urlStr)
                                        ) {
                                            isLoading = false
                                            loadError = true
                                            loadErrorDetail = errorResponse?.statusCode?.let { "HTTP $it" }
                                        }
                                    }

                                    override fun onReceivedSslError(
                                        view: WebView?,
                                        handler: SslErrorHandler?,
                                        error: SslError?
                                    ) {
                                        handler?.cancel()
                                        isLoading = false
                                        loadError = true
                                        loadErrorDetail = "TLS error"
                                    }

                                    override fun onRenderProcessGone(
                                        view: WebView?,
                                        detail: RenderProcessGoneDetail?
                                    ): Boolean {
                                        view?.let { destroyEphemeralWebView(it, cleanedUp) }
                                        webViewHolder[0] = null
                                        currentOnClose()
                                        return true
                                    }
                                }
                                webChromeClient = object : WebChromeClient() {
                                    override fun getDefaultVideoPoster(): Bitmap =
                                        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply {
                                            eraseColor(android.graphics.Color.BLACK)
                                        }

                                    override fun onGeolocationPermissionsShowPrompt(
                                        origin: String?,
                                        callback: GeolocationPermissions.Callback?
                                    ) {
                                        callback?.invoke(origin, false, false)
                                    }

                                    override fun onCreateWindow(
                                        view: WebView?,
                                        isDialog: Boolean,
                                        isUserGesture: Boolean,
                                        resultMsg: android.os.Message?
                                    ): Boolean = false

                                    override fun onJsAlert(
                                        view: WebView?,
                                        url: String?,
                                        message: String?,
                                        result: JsResult?
                                    ): Boolean {
                                        result?.cancel()
                                        return true
                                    }

                                    override fun onJsConfirm(
                                        view: WebView?,
                                        url: String?,
                                        message: String?,
                                        result: JsResult?
                                    ): Boolean {
                                        result?.cancel()
                                        return true
                                    }

                                    override fun onJsPrompt(
                                        view: WebView?,
                                        url: String?,
                                        message: String?,
                                        defaultValue: String?,
                                        result: JsPromptResult?
                                    ): Boolean {
                                        result?.cancel()
                                        return true
                                    }

                                    override fun onPermissionRequest(request: PermissionRequest?) {
                                        request?.deny()
                                    }
                                }
                                loadUrl(
                                    ref.embedUrl,
                                    mapOf("Referer" to YouTubeEmbedPolicy.BASE_URL)
                                )
                            }
                        },
                        onRelease = { wv ->
                            destroyEphemeralWebView(wv, cleanedUp)
                            if (webViewHolder[0] === wv) webViewHolder[0] = null
                        }
                    )
                    if (isLoading && !loadError) {
                        CircularProgressIndicator(
                            color = Color.White,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(32.dp)
                        )
                    }
                    if (loadError) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black)
                                .padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)
                        ) {
                            Text(
                                text = stringResource(R.string.youtube_player_load_error),
                                style = AppTheme.type.body,
                                color = Color.White,
                                textAlign = TextAlign.Center
                            )
                            loadErrorDetail?.let { detail ->
                                Text(
                                    text = detail,
                                    style = AppTheme.type.caption,
                                    color = Color.White.copy(alpha = 0.6f),
                                    textAlign = TextAlign.Center
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .heightIn(min = 44.dp)
                                    .clip(RoundedCornerShape(22.dp))
                                    .background(Color.White.copy(alpha = 0.16f))
                                    .border(
                                        BorderStroke(1.dp, Color.White.copy(alpha = 0.35f)),
                                        RoundedCornerShape(22.dp)
                                    )
                                    .clickable(role = Role.Button) {
                                        runCatching {
                                            PostLinks.browserIntent(ref.canonicalWatchUrl)
                                                ?.let(context::startActivity)
                                        }
                                    }
                                    .padding(horizontal = 18.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = stringResource(R.string.youtube_open_in_youtube),
                                    style = AppTheme.type.smallSemi,
                                    color = Color.White
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun configureLockedDownSettings(webView: WebView) {
    webView.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        @Suppress("DEPRECATION")
        allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        allowUniversalAccessFromFileURLs = false
        setGeolocationEnabled(false)
        @Suppress("DEPRECATION")
        databaseEnabled = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        setSupportMultipleWindows(false)
        mediaPlaybackRequiresUserGesture = false
        cacheMode = WebSettings.LOAD_NO_CACHE
    }
    runCatching {
        CookieManager.getInstance().apply {
            setAcceptCookie(false)
            setAcceptThirdPartyCookies(webView, false)
        }
    }
}

private fun wipeWebStorageAndCookies() {
    runCatching { WebStorage.getInstance().deleteAllData() }
    runCatching {
        CookieManager.getInstance().apply {
            removeAllCookies(null)
            flush()
        }
    }
}

private fun destroyEphemeralWebView(webView: WebView, cleanedUp: AtomicBoolean) {
    if (!cleanedUp.compareAndSet(false, true)) return
    webView.keepScreenOn = false
    runCatching { webView.stopLoading() }
    runCatching { webView.loadUrl("about:blank") }
    runCatching { webView.clearHistory() }
    runCatching { webView.clearCache(true) }
    runCatching { webView.clearFormData() }
    runCatching { webView.removeAllViews() }
    runCatching { webView.destroy() }
    wipeWebStorageAndCookies()
}

private fun blockedResponse(): WebResourceResponse = WebResourceResponse(
    "text/plain",
    "utf-8",
    403,
    "Blocked",
    emptyMap(),
    ByteArrayInputStream(ByteArray(0))
)
