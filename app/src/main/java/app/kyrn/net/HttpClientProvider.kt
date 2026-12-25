package app.kyrn.net

import app.kyrn.BuildConfig
import okhttp3.ConnectionSpec
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.TlsVersion
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory

class TorNotReadyException(message: String = "Tor enabled: SOCKS proxy not ready") : InterruptedIOException(message)

object HttpClientProvider {
    enum class Route {
        DIRECT,
        TOR
    }

    data class RoutedClient(
        val client: OkHttpClient,
        val route: Route
    )

    internal data class RouteKey(
        val torDesired: Boolean,
        val socks: InetSocketAddress?
    )

    internal val TLS_CONNECTION_SPEC: ConnectionSpec =
        ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS)
            .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
            .build()

    internal val CONNECTION_SPECS: List<ConnectionSpec> = listOf(
        TLS_CONNECTION_SPEC,
        ConnectionSpec.CLEARTEXT
    )

    internal const val MEDIA_MAX_REQUESTS_PER_HOST = 16
    internal const val MEDIA_MAX_REQUESTS = 64
    internal const val MEDIA_CALL_TIMEOUT_SECONDS = 45L
    internal const val MEDIA_READ_TIMEOUT_SECONDS = 30L

    internal fun relayUserAgent(): String = "Kyrn/${BuildConfig.VERSION_NAME}"

    private val clientLock = Any()
    private val httpClientRef = AtomicReference<Pair<RouteKey, RoutedClient>?>(null)
    private val wsClientRef = AtomicReference<Pair<RouteKey, OkHttpClient>?>(null)
    private val mediaClientRef = AtomicReference<Pair<RouteKey, OkHttpClient>?>(null)
    private val mediaStreamRef = AtomicReference<Pair<RouteKey, OkHttpClient>?>(null)

    private val systemProxies = ProxyEndpoints()
    private val recordingProxySelector = RecordingProxySelector(
        systemProxies,
        forceDirectWhen = { !allowLocalAddressesForTests && currentRouteKey().torDesired }
    )
    private val publicOnlyDns = PublicOnlyDns(Dns.SYSTEM, systemProxies, ::checkDirectRouteAllowed)
    private val publicOnlySockets = PublicOnlySocketFactory(systemProxies, ::checkDirectRouteAllowed)

    private fun checkDirectRouteAllowed() {
        if (!allowLocalAddressesForTests && currentRouteKey().torDesired) {
            throw TorNotReadyException("Direct route revoked: Tor mode active")
        }
    }

    @Volatile
    internal var allowLocalAddressesForTests: Boolean = false

    @Volatile
    internal var allowCleartextForTests: Boolean = false

    @Volatile
    internal var routeKeyProviderForTests: (() -> RouteKey)? = null

    private fun currentRouteKey(): RouteKey {
        routeKeyProviderForTests?.let { return it() }
        val torDesired = runCatching { RouteController.modeFlow.value == RouteMode.TOR }.getOrDefault(true)
        val socks = if (torDesired) runCatching { RouteController.activeSocksProxyOrNull() }.getOrNull() else null
        return RouteKey(torDesired = torDesired, socks = socks)
    }

    fun reset() {
        val oldHttp: Pair<RouteKey, RoutedClient>?
        val oldWs: Pair<RouteKey, OkHttpClient>?
        val oldMedia: Pair<RouteKey, OkHttpClient>?
        val oldMediaStream: Pair<RouteKey, OkHttpClient>?
        synchronized(clientLock) {
            oldHttp = httpClientRef.getAndSet(null)
            oldWs = wsClientRef.getAndSet(null)
            oldMedia = mediaClientRef.getAndSet(null)
            oldMediaStream = mediaStreamRef.getAndSet(null)
        }
        evictClients(
            oldHttp?.second?.client,
            oldWs?.second,
            oldMedia?.second,
            oldMediaStream?.second
        )
    }

    fun httpClient(): OkHttpClient = routedHttpClient().client

    fun currentRouteSnapshot(): Route? = httpClientRef.get()?.second?.route

    fun routedHttpClient(): RoutedClient {
        val key = currentRouteKey()
        httpClientRef.get()?.let { (cachedKey, cached) -> if (cachedKey == key) return cached }
        return synchronized(clientLock) {
            val currentKey = currentRouteKey()
            httpClientRef.get()?.let { (cachedKey, cached) -> if (cachedKey == currentKey) return@synchronized cached }
            val built = baseBuilderForRoute(currentKey)
            val (_, route) = built
            val client = applyDirectPublicOnly(built)
                .callTimeout(15, TimeUnit.SECONDS)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
            val routed = RoutedClient(client, route)
            val old = httpClientRef.getAndSet(currentKey to routed)
            evictClients(old?.second?.client)
            routed
        }
    }

    fun webSocketClient(): OkHttpClient {
        val key = currentRouteKey()
        wsClientRef.get()?.let { (cachedKey, cached) -> if (cachedKey == key) return cached }
        return synchronized(clientLock) {
            val currentKey = currentRouteKey()
            wsClientRef.get()?.let { (cachedKey, cached) -> if (cachedKey == currentKey) return@synchronized cached }
            val builder = applyDirectPublicOnly(baseBuilderForRoute(currentKey))
                .followRedirects(false)
                .addInterceptor { chain ->
                    val req = chain.request().newBuilder()
                        .removeHeader("Sec-WebSocket-Extensions")
                        .header("User-Agent", relayUserAgent())
                        .build()
                    val resp = chain.proceed(req)
                    if (resp.code == 101 && resp.header("Sec-WebSocket-Extensions") != null) {
                        resp.newBuilder().removeHeader("Sec-WebSocket-Extensions").build()
                    } else {
                        resp
                    }
                }
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .pingInterval(30, TimeUnit.SECONDS)
            if (!(currentKey.torDesired && currentKey.socks == null)) {
                val tm = WebSocketFrameLimiter.defaultTrustManager()
                builder.sslSocketFactory(WebSocketFrameLimiter.wrappingSslSocketFactory(), tm)
            }
            val client = builder.build()
            val old = wsClientRef.getAndSet(currentKey to client)
            evictClients(old?.second)
            client
        }
    }

    fun mediaClient(): OkHttpClient {
        val key = currentRouteKey()
        mediaClientRef.get()?.let { (cachedKey, cached) -> if (cachedKey == key) return cached }
        return synchronized(clientLock) {
            val currentKey = currentRouteKey()
            mediaClientRef.get()?.let { (cachedKey, cached) -> if (cachedKey == currentKey) return@synchronized cached }
            val client = buildMediaClient(applyDirectPublicOnly(baseBuilderForRoute(currentKey)))
            val old = mediaClientRef.getAndSet(currentKey to client)
            val oldStream = mediaStreamRef.getAndSet(null)
            evictClients(old?.second, oldStream?.second)
            client
        }
    }

    fun mediaStreamClient(): OkHttpClient {
        val key = currentRouteKey()
        mediaStreamRef.get()?.let { (cachedKey, cached) -> if (cachedKey == key) return cached }
        return synchronized(clientLock) {
            val currentKey = currentRouteKey()
            mediaStreamRef.get()?.let { (cachedKey, cached) -> if (cachedKey == currentKey) return@synchronized cached }
            val media = mediaClientRef.get()?.takeIf { it.first == currentKey }?.second
                ?: buildMediaClient(applyDirectPublicOnly(baseBuilderForRoute(currentKey))).also { built ->
                    val oldMedia = mediaClientRef.getAndSet(currentKey to built)
                    evictClients(oldMedia?.second)
                }
            val stream = media.newBuilder().callTimeout(0, TimeUnit.SECONDS).build()
            val oldStream = mediaStreamRef.getAndSet(currentKey to stream)
            evictClients(oldStream?.second)
            stream
        }
    }

    internal fun buildMediaClient(builder: OkHttpClient.Builder): OkHttpClient {
        val dispatcher = Dispatcher().apply {
            maxRequests = MEDIA_MAX_REQUESTS
            maxRequestsPerHost = MEDIA_MAX_REQUESTS_PER_HOST
        }
        return builder
            .dispatcher(dispatcher)
            .callTimeout(MEDIA_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(MEDIA_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    internal fun applyDirectPublicOnly(built: Pair<OkHttpClient.Builder, Route>): OkHttpClient.Builder {
        val (builder, route) = built
        if (route != Route.DIRECT || allowLocalAddressesForTests) return builder
        return builder
            .proxySelector(recordingProxySelector)
            .dns(publicOnlyDns)
            .socketFactory(publicOnlySockets)
    }

    private fun connectionSpecsForCurrentPolicy(): List<ConnectionSpec> =
        if (allowLocalAddressesForTests || allowCleartextForTests) CONNECTION_SPECS else listOf(TLS_CONNECTION_SPEC)

    private object TorNotReadyDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            throw TorNotReadyException("Tor enabled: SOCKS proxy not ready (blocked DNS)")
        }
    }

    private object TorLocalDnsBlocked : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            throw IOException("Local DNS blocked in Tor mode")
        }
    }

    private object TorNotReadyProxySelector : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            throw TorNotReadyException("Tor enabled: SOCKS proxy not ready (blocked proxy selector)")
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    }

    private object TorNotReadySocketFactory : SocketFactory() {
        private fun fail(): Nothing = throw TorNotReadyException("Tor enabled: SOCKS proxy not ready (blocked socket)")
        override fun createSocket(): Socket = fail()
        override fun createSocket(host: String?, port: Int): Socket = fail()
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = fail()
        override fun createSocket(host: InetAddress?, port: Int): Socket = fail()
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = fail()
    }

    private fun baseBuilderForRoute(routeKey: RouteKey): Pair<OkHttpClient.Builder, Route> {
        val builder = OkHttpClient.Builder()
            .connectionSpecs(connectionSpecsForCurrentPolicy())
            .followSslRedirects(false)
        val socks = routeKey.socks
        if (socks != null) {
            builder
                .proxy(Proxy(Proxy.Type.SOCKS, socks))
                .dns(TorLocalDnsBlocked)
            return builder to Route.TOR
        }
        if (routeKey.torDesired) {
            builder
                .proxy(Proxy.NO_PROXY)
                .proxySelector(TorNotReadyProxySelector)
                .dns(TorNotReadyDns)
                .socketFactory(TorNotReadySocketFactory)
            return builder to Route.TOR
        }
        return builder to Route.DIRECT
    }

    private val evictExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kyrn-http-evict").apply { isDaemon = true }
    }

    private fun evictClients(vararg clients: OkHttpClient?) {
        val toEvict = clients.filterNotNull().distinct()
        if (toEvict.isEmpty()) return
        val doEvict = {
            toEvict.forEach { client ->
                runCatching { client.dispatcher.cancelAll() }
                runCatching { client.connectionPool.evictAll() }
            }
        }
        val onMainThread = runCatching {
            android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        }.getOrDefault(false)
        if (onMainThread) {
            evictExecutor.execute(doEvict)
        } else {
            doEvict()
        }
    }
}
