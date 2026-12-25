package app.kyrn.net

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal class ProxyEndpoints(
    private val ttlNanos: Long = TimeUnit.MINUTES.toNanos(10),
    private val clock: () -> Long = System::nanoTime,
) {
    private val names = ConcurrentHashMap<String, Long>()
    private val endpoints = ConcurrentHashMap<String, Long>()

    fun record(proxies: List<Proxy>) {
        val now = clock()
        for (proxy in proxies) {
            if (proxy.type() != Proxy.Type.HTTP) continue
            val socketAddress = proxy.address() as? InetSocketAddress ?: continue
            val port = socketAddress.port
            val resolved = socketAddress.address ?: literalAsOkHttpParsesIt(socketAddress.hostString)
            if (resolved != null) {
                endpoints[endpointKey(resolved, port)] = now
            } else {
                names[nameKey(socketAddress.hostString, port)] = now
            }
        }
        if (names.size + endpoints.size > MAX_ENTRIES) evictOverCap(now)
    }

    fun isProxyName(hostname: String): Boolean {
        val prefix = hostname.lowercase() + SEP
        val now = clock()
        return names.any { (key, seen) -> key.startsWith(prefix) && fresh(seen, now) }
    }

    fun recordResolved(hostname: String, addresses: List<InetAddress>) {
        val prefix = hostname.lowercase() + SEP
        val now = clock()
        for ((key, seen) in names) {
            if (!key.startsWith(prefix) || !fresh(seen, now)) continue
            val port = key.substring(prefix.length).toIntOrNull() ?: continue
            for (address in addresses) endpoints[endpointKey(address, port)] = now
        }
        if (names.size + endpoints.size > MAX_ENTRIES) evictOverCap(now)
    }

    fun isProxyEndpoint(address: InetAddress, port: Int): Boolean {
        val seen = endpoints[endpointKey(address, port)] ?: return false
        return fresh(seen, clock())
    }

    private fun fresh(seen: Long, now: Long): Boolean = now - seen in 0..ttlNanos

    private fun dropLapsed(now: Long) {
        names.entries.removeIf { !fresh(it.value, now) }
        endpoints.entries.removeIf { !fresh(it.value, now) }
    }

    private fun evictOverCap(now: Long) {
        dropLapsed(now)
        var excess = (names.size + endpoints.size) - MAX_ENTRIES
        if (excess <= 0) return
        val combined = ArrayList<Triple<Boolean, String, Long>>(names.size + endpoints.size)
        for ((k, v) in names) combined.add(Triple(true, k, v))
        for ((k, v) in endpoints) combined.add(Triple(false, k, v))
        combined.sortBy { it.third }
        for ((isName, k, _) in combined) {
            if (excess <= 0) break
            val removed = if (isName) names.remove(k) != null else endpoints.remove(k) != null
            if (removed) excess--
        }
    }

    internal fun entryCount(): Int = names.size + endpoints.size

    private fun nameKey(host: String, port: Int) = host.lowercase() + SEP + port

    private fun endpointKey(address: InetAddress, port: Int): String =
        address.address.joinToString(".") { (it.toInt() and 0xff).toString() } + SEP + port

    private companion object {
        const val SEP = "\u0000"
        const val MAX_ENTRIES = 64

        val IP_ADDRESS = Regex("([0-9a-fA-F]*:[0-9a-fA-F:.]*)|([\\d.]+)")

        fun literalAsOkHttpParsesIt(host: String): InetAddress? =
            if (IP_ADDRESS.matches(host)) runCatching { InetAddress.getByName(host) }.getOrNull() else null
    }
}

internal class RecordingProxySelector(
    private val endpoints: ProxyEndpoints,
    private val forceDirectWhen: () -> Boolean = { false },
    private val delegate: () -> ProxySelector? = { ProxySelector.getDefault() },
) : ProxySelector() {
    constructor(
        endpoints: ProxyEndpoints,
        delegate: () -> ProxySelector?,
    ) : this(endpoints, { false }, delegate)

    override fun select(uri: URI?): List<Proxy> {
        if (forceDirectWhen()) return listOf(Proxy.NO_PROXY)
        val system = delegate()?.takeIf { it !== this } ?: return listOf(Proxy.NO_PROXY)
        val proxies: List<Proxy> = system.select(uri) ?: return listOf(Proxy.NO_PROXY)
        endpoints.record(proxies)
        return proxies
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
        delegate()?.takeIf { it !== this }?.connectFailed(uri, sa, ioe)
    }
}
