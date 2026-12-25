package app.kyrn.net

import app.kyrn.BuildConfig
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.TlsVersion
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HttpClientProviderTest {
    @Before
    fun setUp() {
        RouteController.resetForTests()
        HttpClientProvider.routeKeyProviderForTests = null
        HttpClientProvider.allowLocalAddressesForTests = true
        HttpClientProvider.allowCleartextForTests = false
        HttpClientProvider.reset()
    }

    @After
    fun tearDown() {
        HttpClientProvider.routeKeyProviderForTests = null
        HttpClientProvider.allowLocalAddressesForTests = false
        HttpClientProvider.allowCleartextForTests = false
        runCatching { HttpClientProvider.reset() }
    }

    @Test
    fun `reset atomically clears all 4 cached clients including Media3 video stream client`() {
        val http1 = HttpClientProvider.routedHttpClient()
        val ws1 = HttpClientProvider.webSocketClient()
        val media1 = HttpClientProvider.mediaClient()
        val stream1 = HttpClientProvider.mediaStreamClient()

        assertSame(http1.client, HttpClientProvider.httpClient())
        assertSame(ws1, HttpClientProvider.webSocketClient())
        assertSame(media1, HttpClientProvider.mediaClient())
        assertSame(stream1, HttpClientProvider.mediaStreamClient())

        HttpClientProvider.reset()

        val http2 = HttpClientProvider.routedHttpClient()
        val ws2 = HttpClientProvider.webSocketClient()
        val media2 = HttpClientProvider.mediaClient()
        val stream2 = HttpClientProvider.mediaStreamClient()

        assertEquals(http1.route, http2.route)
        assertNotSame(http1.client, http2.client)
        assertNotSame(ws1, ws2)
        assertNotSame(media1, media2)
        assertNotSame(stream1, stream2)
    }

    @Test
    fun `route change atomically rebuilds Media3 streaming video client without manual reset`() {
        HttpClientProvider.routeKeyProviderForTests = {
            HttpClientProvider.RouteKey(torDesired = false, socks = null)
        }
        val directStream = HttpClientProvider.mediaStreamClient()
        assertEquals(null, directStream.proxy)

        val torSocks = InetSocketAddress.createUnresolved("127.0.0.1", 43210)
        HttpClientProvider.routeKeyProviderForTests = {
            HttpClientProvider.RouteKey(torDesired = true, socks = torSocks)
        }
        val torStream = HttpClientProvider.mediaStreamClient()
        assertNotSame(directStream, torStream)
        assertEquals(Proxy(Proxy.Type.SOCKS, torSocks), torStream.proxy)
        assertEquals(0, torStream.callTimeoutMillis)
    }

    @Test
    fun `production policy enforces TLS 1_3 and TLS 1_2 RESTRICTED_TLS only`() {
        HttpClientProvider.allowLocalAddressesForTests = false
        HttpClientProvider.allowCleartextForTests = false
        HttpClientProvider.reset()

        val spec = HttpClientProvider.TLS_CONNECTION_SPEC
        assertTrue(spec.isTls)
        assertEquals(listOf(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2), spec.tlsVersions)
        assertEquals(ConnectionSpec.RESTRICTED_TLS.cipherSuites, spec.cipherSuites)

        val expected = listOf(spec)
        assertEquals(expected, HttpClientProvider.httpClient().connectionSpecs)
        assertEquals(expected, HttpClientProvider.webSocketClient().connectionSpecs)
        assertEquals(expected, HttpClientProvider.mediaClient().connectionSpecs)
        assertEquals(expected, HttpClientProvider.mediaStreamClient().connectionSpecs)
    }

    @Test
    fun `fail-closed Tor throws TorNotReadyException on all 4 clients when SOCKS is unavailable`() {
        HttpClientProvider.allowLocalAddressesForTests = false
        HttpClientProvider.routeKeyProviderForTests = {
            HttpClientProvider.RouteKey(torDesired = true, socks = null)
        }
        HttpClientProvider.reset()

        val clients = listOf(
            HttpClientProvider.httpClient(),
            HttpClientProvider.webSocketClient(),
            HttpClientProvider.mediaClient(),
            HttpClientProvider.mediaStreamClient()
        )
        for (client in clients) {
            try {
                client.dns.lookup("relay.kyrn.app")
                fail("Expected TorNotReadyException from DNS lookup")
            } catch (e: TorNotReadyException) {
                assertTrue(e.message!!.contains("Tor enabled"))
            }
            try {
                client.socketFactory.createSocket()
                fail("Expected TorNotReadyException from SocketFactory")
            } catch (e: TorNotReadyException) {
                assertTrue(e.message!!.contains("Tor enabled"))
            }
        }
    }

    @Test
    fun `relay WebSocket sends Kyrn User-Agent and strips Sec-WebSocket-Extensions while HTTP does not`() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Connection", "close")
                    .body("ok")
                    .build()
            )
            HttpClientProvider.httpClient().newCall(
                Request.Builder().url(server.url("/api")).get().build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            val recordedHttp = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull(recordedHttp)
            val httpUa = recordedHttp!!.headers["User-Agent"].orEmpty()
            assertFalse("HTTP client must not send Kyrn UA: $httpUa", httpUa.contains("kyrn", ignoreCase = true))
            assertFalse("HTTP client must not send bitchat UA: $httpUa", httpUa.contains("bitchat", ignoreCase = true))

            server.enqueue(
                MockResponse.Builder()
                    .code(400)
                    .addHeader("Connection", "close")
                    .body("upgrade rejected")
                    .build()
            )
            val done = CountDownLatch(1)
            val ws = HttpClientProvider.webSocketClient().newWebSocket(
                Request.Builder()
                    .url(server.url("/relay"))
                    .build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.close(1000, "done")
                        done.countDown()
                    }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        done.countDown()
                    }
                }
            )
            assertTrue("WebSocket handshake should finish", done.await(5, TimeUnit.SECONDS))
            ws.cancel()

            val recordedWs = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull(recordedWs)
            assertEquals("Kyrn/${BuildConfig.VERSION_NAME}", recordedWs!!.headers["User-Agent"])
            assertEquals(null, recordedWs.headers["Sec-WebSocket-Extensions"])
            assertEquals("websocket", recordedWs.headers["Upgrade"])
        } finally {
            server.close()
        }
    }

    @Test
    fun `Tor route keeps remote DNS and assigned ephemeral SOCKS5 port without PublicOnlyDns`() {
        HttpClientProvider.allowLocalAddressesForTests = false
        val torProxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("127.0.0.1", 51234))
        val builder = OkHttpClient.Builder().proxy(torProxy)

        val returned = HttpClientProvider.applyDirectPublicOnly(builder to HttpClientProvider.Route.TOR)
        val client = returned.build()

        assertSame(builder, returned)
        assertSame(Dns.SYSTEM, client.dns)
        assertSame(SocketFactory.getDefault(), client.socketFactory)
        assertFalse(client.proxySelector is RecordingProxySelector)
        assertEquals(torProxy, client.proxy)
    }

    @Test
    fun `DIRECT route applies PublicOnlyDns, PublicOnlySocketFactory, and RecordingProxySelector`() {
        HttpClientProvider.allowLocalAddressesForTests = false
        val client = HttpClientProvider.applyDirectPublicOnly(
            OkHttpClient.Builder() to HttpClientProvider.Route.DIRECT
        ).build()

        assertTrue(client.dns is PublicOnlyDns)
        assertTrue(client.socketFactory is PublicOnlySocketFactory)
        assertTrue(client.proxySelector is RecordingProxySelector)
    }

    @Test
    fun `fail-closed Tor blocks global SOCKS ProxySelector on execution across all 4 clients`() {
        HttpClientProvider.allowLocalAddressesForTests = false
        HttpClientProvider.allowCleartextForTests = true
        HttpClientProvider.routeKeyProviderForTests = {
            HttpClientProvider.RouteKey(torDesired = true, socks = null)
        }
        HttpClientProvider.reset()

        val acceptedCount = AtomicInteger(0)
        val decoySocks = ServerSocket(0)
        val acceptThread = Thread {
            while (!decoySocks.isClosed) {
                try {
                    decoySocks.accept().use { acceptedCount.incrementAndGet() }
                } catch (_: IOException) {
                    break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        val previousSelector = ProxySelector.getDefault()
        val socksProxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", decoySocks.localPort))
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = listOf(socksProxy)
            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
        })

        try {
            val clients = listOf(
                HttpClientProvider.httpClient(),
                HttpClientProvider.webSocketClient(),
                HttpClientProvider.mediaClient(),
                HttpClientProvider.mediaStreamClient()
            )
            for (client in clients) {
                assertEquals(Proxy.NO_PROXY, client.proxy)
                assertNotSame(ProxySelector.getDefault(), client.proxySelector)

                val execErr = runCatching {
                    client.newCall(Request.Builder().url("http://relay.kyrn.app/").build()).execute()
                }.exceptionOrNull()
                assertTrue("Expected TorNotReadyException on execution, got $execErr", execErr is TorNotReadyException)

                val ipExecErr = runCatching {
                    client.newCall(Request.Builder().url("http://127.0.0.1:${decoySocks.localPort}/").build()).execute()
                }.exceptionOrNull()
                assertTrue("Expected TorNotReadyException on literal IP execution, got $ipExecErr", ipExecErr is TorNotReadyException)
            }
            assertEquals("Decoy SOCKS proxy must never receive a connection", 0, acceptedCount.get())
        } finally {
            ProxySelector.setDefault(previousSelector)
            runCatching { decoySocks.close() }
            acceptThread.join(1_000)
        }
    }

    @Test
    fun `pre-fetched DIRECT client is revoked immediately when route flips to TOR`() {
        var torActive = false
        HttpClientProvider.allowLocalAddressesForTests = false
        HttpClientProvider.routeKeyProviderForTests = {
            HttpClientProvider.RouteKey(torDesired = torActive, socks = null)
        }
        HttpClientProvider.reset()

        val directClient = HttpClientProvider.mediaClient()
        assertTrue(directClient.dns is PublicOnlyDns)
        assertTrue(directClient.socketFactory is PublicOnlySocketFactory)
        assertTrue(directClient.interceptors.isEmpty())

        val preCreatedSocket = directClient.socketFactory.createSocket()

        torActive = true

        val dnsErr = runCatching { directClient.dns.lookup("relay.kyrn.app") }.exceptionOrNull()
        assertTrue("Expected TorNotReadyException from pre-fetched DNS, got $dnsErr", dnsErr is TorNotReadyException)
        assertTrue(dnsErr!!.message!!.contains("Direct route revoked"))

        val factoryErr = runCatching { directClient.socketFactory.createSocket() }.exceptionOrNull()
        assertTrue("Expected TorNotReadyException from pre-fetched SocketFactory, got $factoryErr", factoryErr is TorNotReadyException)

        val connectErr = runCatching {
            preCreatedSocket.connect(InetSocketAddress("1.1.1.1", 443), 200)
        }.exceptionOrNull()
        assertTrue("Expected TorNotReadyException from pre-created Socket.connect, got $connectErr", connectErr is TorNotReadyException)
        assertTrue(preCreatedSocket.isClosed)

        val callErr = runCatching {
            directClient.newCall(Request.Builder().url("https://relay.kyrn.app/").build()).execute()
        }.exceptionOrNull()
        assertTrue("Expected TorNotReadyException from pre-fetched OkHttpClient call, got $callErr", callErr is TorNotReadyException)
    }

    @Test
    fun `webSocketClient disables HTTP redirects and Tor SOCKS route blocks local DNS`() {
        HttpClientProvider.allowLocalAddressesForTests = false
        HttpClientProvider.routeKeyProviderForTests = {
            HttpClientProvider.RouteKey(torDesired = false, socks = null)
        }
        HttpClientProvider.reset()
        assertFalse("webSocketClient must not follow redirects on DIRECT", HttpClientProvider.webSocketClient().followRedirects)

        val torSocks = InetSocketAddress.createUnresolved("127.0.0.1", 54321)
        HttpClientProvider.routeKeyProviderForTests = {
            HttpClientProvider.RouteKey(torDesired = true, socks = torSocks)
        }
        HttpClientProvider.reset()

        val wsTor = HttpClientProvider.webSocketClient()
        assertFalse("webSocketClient must not follow redirects on TOR", wsTor.followRedirects)

        val torClients = listOf(
            HttpClientProvider.httpClient(),
            wsTor,
            HttpClientProvider.mediaClient(),
            HttpClientProvider.mediaStreamClient()
        )
        for (client in torClients) {
            assertEquals(Proxy(Proxy.Type.SOCKS, torSocks), client.proxy)
            val err = runCatching { client.dns.lookup("relay.kyrn.app") }.exceptionOrNull()
            assertTrue("Expected IOException blocking local DNS in Tor mode, got $err", err is IOException)
            assertTrue(err!!.message!!.contains("Local DNS blocked in Tor mode"))
        }
    }
}
