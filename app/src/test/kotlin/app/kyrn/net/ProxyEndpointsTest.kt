package app.kyrn.net

import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

class ProxyEndpointsTest {
    private var now = 1_000L
    private val ttl = TimeUnit.MINUTES.toNanos(10)
    private val endpoints = ProxyEndpoints(ttl) { now }

    private fun ip(text: String): InetAddress = InetAddress.getByName(text)

    private fun httpProxy(host: String, port: Int) = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port))

    private fun allows(host: String, port: Int) = PublicOnlySocket.allows(InetSocketAddress(ip(host), port), endpoints)

    private class FixedSelector(private val proxies: List<Proxy>?) : ProxySelector() {
        var failed = 0
        override fun select(uri: URI?): List<Proxy>? = proxies
        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: java.io.IOException?) {
            failed++
        }
    }

    @Test
    fun loopbackProxyAllowedOnlyAtItsPort() {
        endpoints.record(listOf(httpProxy("127.0.0.1", 8080)))
        assertTrue(allows("127.0.0.1", 8080))
        assertFalse(allows("127.0.0.1", 8081))
        assertFalse(allows("127.0.0.2", 8080))
        assertFalse(allows("192.168.1.10", 8080))
    }

    @Test
    fun lanProxyAllowed() {
        endpoints.record(listOf(httpProxy("192.168.1.10", 3128)))
        assertTrue(allows("192.168.1.10", 3128))
        assertFalse(allows("192.168.1.11", 3128))
        assertFalse(allows("10.0.0.1", 3128))
    }

    @Test
    fun resolvedProxyAddressAllowed() {
        endpoints.record(listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(ip("192.168.43.1"), 8118))))
        assertTrue(allows("192.168.43.1", 8118))
    }

    @Test
    fun ipv6LoopbackProxyAllowed() {
        endpoints.record(listOf(httpProxy("::1", 8080)))
        assertTrue(allows("::1", 8080))
        assertFalse(allows("::1", 8081))
    }

    @Test
    fun noProxyKeepsLocalAddressesRefused() {
        assertFalse(allows("127.0.0.1", 8080))
        assertFalse(allows("192.168.1.10", 3128))
        assertFalse(PublicOnlySocket.allows(InetSocketAddress(ip("127.0.0.1"), 8080), null))
        assertTrue(allows("93.184.216.34", 443))
    }

    @Test
    fun directAndSocksEntriesNotRecorded() {
        endpoints.record(
            listOf(
                Proxy.NO_PROXY,
                Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("127.0.0.1", 9050)),
            )
        )
        assertFalse(allows("127.0.0.1", 9050))
    }

    @Test
    fun proxyLapsesAfterTtl() {
        endpoints.record(listOf(httpProxy("127.0.0.1", 8080)))
        now += ttl
        assertTrue(allows("127.0.0.1", 8080))
        now += 1
        assertFalse(allows("127.0.0.1", 8080))
        endpoints.record(listOf(httpProxy("127.0.0.1", 8080)))
        assertTrue(allows("127.0.0.1", 8080))
    }

    @Test
    fun namedProxyResolvesUnfilteredAndOtherNamesStayFiltered() {
        val dns = PublicOnlyDns(
            Dns { host -> if (host.lowercase() == "proxy.lan" || host == "evil.example") listOf(ip("192.168.1.20")) else emptyList() },
            endpoints,
        )
        endpoints.record(listOf(httpProxy("proxy.lan", 3128)))

        assertEquals(listOf(ip("192.168.1.20")), dns.lookup("proxy.lan"))
        assertEquals(listOf(ip("192.168.1.20")), dns.lookup("PROXY.LAN"))
        assertTrue(allows("192.168.1.20", 3128))
        assertFalse(allows("192.168.1.20", 443))
        assertThrows(UnknownHostException::class.java) { dns.lookup("evil.example") }
    }

    @Test
    fun namedProxyLapsesAfterTtl() {
        val dns = PublicOnlyDns(Dns { listOf(ip("192.168.1.20")) }, endpoints)
        endpoints.record(listOf(httpProxy("proxy.lan", 3128)))
        now += ttl + 1
        assertThrows(UnknownHostException::class.java) { dns.lookup("proxy.lan") }
    }

    @Test
    fun selectorPassesSystemChoiceThroughAndRecordsIt() {
        val chosen = listOf(httpProxy("127.0.0.1", 8080))
        val system = FixedSelector(chosen)
        val selector = RecordingProxySelector(endpoints) { system }

        assertSame(chosen, selector.select(URI("https://media.example.com/a.jpg")))
        assertTrue(allows("127.0.0.1", 8080))

        selector.connectFailed(URI("https://media.example.com/a.jpg"), null, java.io.IOException("x"))
        assertEquals(1, system.failed)
    }

    @Test
    fun selectorWithoutSystemSelectorGoesDirect() {
        assertEquals(listOf(Proxy.NO_PROXY), RecordingProxySelector(endpoints) { null }.select(URI("https://a.example")))
        assertEquals(
            listOf(Proxy.NO_PROXY),
            RecordingProxySelector(endpoints) { FixedSelector(null) }.select(URI("https://a.example")),
        )
        lateinit var self: RecordingProxySelector
        self = RecordingProxySelector(endpoints) { self }
        assertEquals(listOf(Proxy.NO_PROXY), self.select(URI("https://a.example")))
    }

    @Test
    fun unexpiredEntriesAreEvictedOldestFirstPastCap() {
        for (i in 1..100) {
            now += 10
            endpoints.record(listOf(httpProxy("127.0.0.1", 10_000 + i)))
        }
        assertTrue("entryCount=${endpoints.entryCount()}", endpoints.entryCount() <= 64)
        assertFalse("oldest entry should be evicted", allows("127.0.0.1", 10_001))
        assertTrue("newest entry should remain", allows("127.0.0.1", 10_100))
    }

    @Test
    fun fixedSeedMalformedProxyInputsDoNotCrash() {
        val rng = java.util.Random(0xB201L)
        repeat(200) { idx ->
            val len = rng.nextInt(40)
            val host = buildString(len) {
                repeat(len) { append((rng.nextInt(95) + 32).toChar()) }
            }
            val port = rng.nextInt(65536)
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(host, port))
            endpoints.record(listOf(proxy))
            endpoints.isProxyName(host)
            assertTrue("cap exceeded at $idx", endpoints.entryCount() <= 64)
        }
    }
}
