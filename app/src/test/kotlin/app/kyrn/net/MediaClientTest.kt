package app.kyrn.net

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MediaClientTest {
    private var server: MockWebServer? = null

    @Before
    fun allowLocalMockServer() {
        HttpClientProvider.allowLocalAddressesForTests = true
        HttpClientProvider.reset()
    }

    @After
    fun tearDown() {
        runCatching { server?.close() }
        runCatching { HttpClientProvider.reset() }
        HttpClientProvider.allowLocalAddressesForTests = false
    }

    @Test
    fun `mediaClient uses the shared TLS specs, media limits and timeouts with no interceptors`() {
        HttpClientProvider.reset()
        val client = HttpClientProvider.mediaClient()

        assertEquals(HttpClientProvider.CONNECTION_SPECS, client.connectionSpecs)
        assertEquals(16, client.dispatcher.maxRequestsPerHost)
        assertEquals(64, client.dispatcher.maxRequests)
        assertEquals(45_000, client.callTimeoutMillis)
        assertEquals(30_000, client.readTimeoutMillis)
        assertEquals(15_000, client.connectTimeoutMillis)
        assertTrue(client.interceptors.isEmpty())
        assertTrue(client.networkInterceptors.isEmpty())
    }

    @Test
    fun `mediaClient has its own dispatcher, separate from httpClient`() {
        HttpClientProvider.reset()
        assertNotSame(HttpClientProvider.httpClient().dispatcher, HttpClientProvider.mediaClient().dispatcher)
    }

    @Test
    fun `mediaClient returns the same instance until reset, then a new one`() {
        HttpClientProvider.reset()
        val first = HttpClientProvider.mediaClient()
        assertSame(first, HttpClientProvider.mediaClient())

        HttpClientProvider.reset()
        assertNotSame(first, HttpClientProvider.mediaClient())
    }

    @Test
    fun `mediaStreamClient has no call timeout and shares the media dispatcher and pool`() {
        HttpClientProvider.reset()
        val media = HttpClientProvider.mediaClient()
        val stream = HttpClientProvider.mediaStreamClient()

        assertEquals(0, stream.callTimeoutMillis)
        assertEquals(30_000, stream.readTimeoutMillis)
        assertSame(media.dispatcher, stream.dispatcher)
        assertSame(media.connectionPool, stream.connectionPool)
        assertSame(stream, HttpClientProvider.mediaStreamClient())
    }

    @Test
    fun `mediaStreamClient follows a reset to the new media dispatcher`() {
        HttpClientProvider.reset()
        val oldStreamDispatcher = HttpClientProvider.mediaStreamClient().dispatcher

        HttpClientProvider.reset()
        val newMedia = HttpClientProvider.mediaClient()
        val newStream = HttpClientProvider.mediaStreamClient()

        assertNotSame(oldStreamDispatcher, newStream.dispatcher)
        assertSame(newMedia.dispatcher, newStream.dispatcher)
    }

    @Test
    fun `mediaClient request does not send the relay User-Agent`() {
        HttpClientProvider.reset()
        val mockServer = startServer()
        mockServer.enqueue(MockResponse.Builder().code(200).body("ok").build())

        HttpClientProvider.mediaClient().newCall(Request.Builder().url(mockServer.url("/media")).build())
            .execute().use { response -> assertEquals(200, response.code) }

        assertNotRelayUserAgent(mockServer.takeRequest().headers["User-Agent"])
    }

    @Test
    fun `mediaStreamClient request does not send the relay User-Agent`() {
        HttpClientProvider.reset()
        val mockServer = startServer()
        mockServer.enqueue(MockResponse.Builder().code(200).body("ok").build())

        HttpClientProvider.mediaStreamClient().newCall(Request.Builder().url(mockServer.url("/stream")).build())
            .execute().use { response -> assertEquals(200, response.code) }

        assertNotRelayUserAgent(mockServer.takeRequest().headers["User-Agent"])
    }

    @Test
    fun `relay and media clients filter local addresses`() {
        HttpClientProvider.allowLocalAddressesForTests = false
        HttpClientProvider.reset()

        assertTrue(HttpClientProvider.mediaClient().dns is PublicOnlyDns)
        assertTrue(HttpClientProvider.webSocketClient().dns is PublicOnlyDns)
        assertSame(HttpClientProvider.mediaClient().dns, HttpClientProvider.mediaStreamClient().dns)
        assertSame(HttpClientProvider.mediaClient().dns, HttpClientProvider.webSocketClient().dns)
        assertTrue(HttpClientProvider.mediaClient().socketFactory is PublicOnlySocketFactory)
        assertTrue(HttpClientProvider.webSocketClient().socketFactory is PublicOnlySocketFactory)
        assertTrue(HttpClientProvider.mediaStreamClient().socketFactory is PublicOnlySocketFactory)
        assertTrue(HttpClientProvider.httpClient().dns is PublicOnlyDns)
        assertTrue(HttpClientProvider.httpClient().socketFactory is PublicOnlySocketFactory)
    }

    @Test
    fun `a media request to a local IP address fails at once`() {
        HttpClientProvider.allowLocalAddressesForTests = false
        HttpClientProvider.reset()
        val mockServer = startServer()
        val url = mockServer.url("/media").newBuilder().host("127.0.0.1").build()

        val started = System.nanoTime()
        val failure = runCatching {
            HttpClientProvider.mediaClient().newCall(Request.Builder().url(url).build()).execute()
        }.exceptionOrNull()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertTrue("got $failure", failure is java.io.IOException)
        assertEquals(0, mockServer.requestCount)
        assertTrue("took $elapsedMs ms", elapsedMs < 2_000)
    }

    @Test
    fun `a media request to a local address fails at once`() {
        HttpClientProvider.allowLocalAddressesForTests = false
        HttpClientProvider.reset()
        val mockServer = startServer()

        val started = System.nanoTime()
        val failure = runCatching {
            HttpClientProvider.mediaClient().newCall(Request.Builder().url(mockServer.url("/media")).build()).execute()
        }.exceptionOrNull()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertTrue(failure is java.net.UnknownHostException)
        assertEquals(0, mockServer.requestCount)
        assertTrue("took $elapsedMs ms", elapsedMs < 2_000)
    }

    @Test
    fun `media still loads through a system proxy at 127_0_0_1`() {
        HttpClientProvider.allowLocalAddressesForTests = false
        HttpClientProvider.allowCleartextForTests = true
        HttpClientProvider.reset()
        val proxyServer = startServer()
        proxyServer.enqueue(MockResponse.Builder().code(200).body("ok").build())
        val previous = java.net.ProxySelector.getDefault()
        java.net.ProxySelector.setDefault(fixedSelector(java.net.Proxy(java.net.Proxy.Type.HTTP,
            java.net.InetSocketAddress.createUnresolved("127.0.0.1", proxyServer.port))))
        try {
            val response = HttpClientProvider.mediaClient()
                .newCall(Request.Builder().url("http://media.example.invalid/pic.jpg").build()).execute()
            response.use {
                assertEquals(200, it.code)
                assertEquals("ok", it.body.string())
            }
            assertEquals(1, proxyServer.requestCount)
            assertTrue(proxyServer.takeRequest().url.toString().startsWith("http://media.example.invalid/pic.jpg"))
        } finally {
            HttpClientProvider.allowCleartextForTests = false
            java.net.ProxySelector.setDefault(previous)
        }
    }

    @Test
    fun `with no proxy a local address is still refused`() {
        HttpClientProvider.allowLocalAddressesForTests = false
        HttpClientProvider.reset()
        val mockServer = startServer()
        val previous = java.net.ProxySelector.getDefault()
        java.net.ProxySelector.setDefault(fixedSelector(java.net.Proxy.NO_PROXY))
        try {
            val url = mockServer.url("/media").newBuilder().host("127.0.0.1").build()
            val failure = runCatching {
                HttpClientProvider.mediaClient().newCall(Request.Builder().url(url).build()).execute()
            }.exceptionOrNull()
            assertTrue("got $failure", failure is java.io.IOException)
            assertEquals(0, mockServer.requestCount)
        } finally {
            java.net.ProxySelector.setDefault(previous)
        }
    }

    private fun fixedSelector(proxy: java.net.Proxy) = object : java.net.ProxySelector() {
        override fun select(uri: java.net.URI?): List<java.net.Proxy> = listOf(proxy)
        override fun connectFailed(uri: java.net.URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) = Unit
    }

    @Test
    fun `buildMediaClient applies the media dispatcher limits and timeouts`() {
        val client = HttpClientProvider.buildMediaClient(OkHttpClient.Builder())

        assertEquals(16, client.dispatcher.maxRequestsPerHost)
        assertEquals(64, client.dispatcher.maxRequests)
        assertEquals(45_000, client.callTimeoutMillis)
        assertEquals(30_000, client.readTimeoutMillis)
        assertEquals(15_000, client.connectTimeoutMillis)
    }

    private fun startServer(): MockWebServer {
        val created = MockWebServer()
        created.start()
        server = created
        return created
    }

    private fun assertNotRelayUserAgent(userAgent: String?) {
        assertNotNull(userAgent)
        assertFalse("Media client must not send Kyrn User-Agent", userAgent!!.contains("kyrn", ignoreCase = true))
        assertFalse("Media client must not send bitchat User-Agent", userAgent.contains("bitchat", ignoreCase = true))
    }
}
