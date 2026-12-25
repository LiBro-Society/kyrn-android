package app.kyrn.net

import okhttp3.Dns
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.SocketFactory

class PublicOnlyDns internal constructor(
    private val delegate: Dns,
    private val proxies: ProxyEndpoints?,
    private val beforeLookup: (() -> Unit)? = null,
) : Dns {
    constructor(delegate: Dns = Dns.SYSTEM) : this(delegate, null, null)

    override fun lookup(hostname: String): List<InetAddress> {
        beforeLookup?.invoke()
        if (proxies != null && proxies.isProxyName(hostname)) {
            return delegate.lookup(hostname).also { proxies.recordResolved(hostname, it) }
        }
        val all = delegate.lookup(hostname)
        val public = all.filter { isPublic(it) }
        if (public.isEmpty()) throw UnknownHostException("No public address for host")
        return if (public.size == all.size) all else public
    }

    companion object {
        fun isPublic(address: InetAddress): Boolean = isPublic(address.address)

        fun isPublic(raw: ByteArray): Boolean = when (raw.size) {
            4 -> isPublicV4(raw, 0, strict = true)
            16 -> isPublicV6(raw)
            else -> false
        }

        private fun u(b: Byte): Int = b.toInt() and 0xff

        private fun isPublicV4(raw: ByteArray, off: Int, strict: Boolean): Boolean {
            val a = u(raw[off])
            val b = u(raw[off + 1])
            val c = u(raw[off + 2])
            if (a == 10) return false
            if (a == 127) return false
            if (a == 169 && b == 254) return false
            if (a == 172 && b in 16..31) return false
            if (a == 192 && b == 168) return false
            if (a == 100 && b in 64..127) return false
            if (a == 192 && b == 0 && c == 0) return false
            if (a == 192 && b == 0 && c == 2) return false
            if (a == 192 && b == 88 && c == 99) return false
            if (a == 198 && (b == 18 || b == 19)) return false
            if (a == 198 && b == 51 && c == 100) return false
            if (a == 203 && b == 0 && c == 113) return false
            if (a in 224..239) return false
            if (a >= 240) return false
            if (strict) {
                if (a == 0) return false
            }
            return true
        }

        private fun isPublicV6(raw: ByteArray): Boolean {
            val first = u(raw[0])
            val second = u(raw[1])
            if ((0 until 16).all { raw[it] == 0.toByte() }) return false
            if ((0 until 15).all { raw[it] == 0.toByte() } && raw[15] == 1.toByte()) return false
            if ((first and 0xfe) == 0xfc) return false
            if (first == 0xfe && (second and 0xc0) == 0x80) return false
            if (first == 0xfe && (second and 0xc0) == 0xc0) return false
            if (first == 0xff) return false
            if (first == 0x01 && second == 0x00 && (2 until 8).all { raw[it] == 0.toByte() }) return false
            if (first == 0x20 && second == 0x01 && raw[2] == 0.toByte() && raw[3] == 0.toByte()) return false
            if (first == 0x20 && second == 0x01 && raw[2] == 0.toByte() && u(raw[3]) == 0x02 &&
                raw[4] == 0.toByte() && raw[5] == 0.toByte()
            ) return false
            if (first == 0x20 && second == 0x01 && u(raw[2]) == 0x0d && u(raw[3]) == 0xb8) return false
            if (first == 0x20 && second == 0x02) return false
            if ((0 until 8).all { raw[it] == 0.toByte() } &&
                u(raw[8]) == 0xff && u(raw[9]) == 0xff &&
                raw[10] == 0.toByte() && raw[11] == 0.toByte()
            ) return false
            if ((0 until 10).all { raw[it] == 0.toByte() }) {
                val mapped = u(raw[10]) == 0xff && u(raw[11]) == 0xff
                val compatible = raw[10] == 0.toByte() && raw[11] == 0.toByte()
                if (mapped || compatible) return isPublicV4(raw, 12, strict = true)
            }
            if (first == 0x00 && second == 0x64 && u(raw[2]) == 0xff && u(raw[3]) == 0x9b) {
                val wellKnown = (4 until 12).all { raw[it] == 0.toByte() }
                val localUsePrefix = raw[4] == 0.toByte() && raw[5] == 1.toByte()
                val localUse96 = localUsePrefix && (6 until 12).all { raw[it] == 0.toByte() }
                if (wellKnown || localUse96) return isPublicV4(raw, 12, strict = true)
                if (localUsePrefix) return false
            }
            return true
        }
    }
}

class PublicOnlySocketFactory internal constructor(
    private val proxies: ProxyEndpoints?,
    private val beforeConnect: (() -> Unit)? = null,
) : SocketFactory() {
    constructor() : this(null, null)

    override fun createSocket(): Socket {
        beforeConnect?.invoke()
        return PublicOnlySocket(proxies, beforeConnect)
    }

    override fun createSocket(host: String, port: Int): Socket {
        beforeConnect?.invoke()
        return PublicOnlySocket(proxies, beforeConnect).apply { connect(InetSocketAddress(host, port)) }
    }

    override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket {
        beforeConnect?.invoke()
        return PublicOnlySocket(proxies, beforeConnect).apply {
            bind(InetSocketAddress(localHost, localPort))
            connect(InetSocketAddress(host, port))
        }
    }

    override fun createSocket(host: InetAddress, port: Int): Socket {
        beforeConnect?.invoke()
        return PublicOnlySocket(proxies, beforeConnect).apply { connect(InetSocketAddress(host, port)) }
    }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress?, localPort: Int): Socket {
        beforeConnect?.invoke()
        return PublicOnlySocket(proxies, beforeConnect).apply {
            bind(InetSocketAddress(localAddress, localPort))
            connect(InetSocketAddress(address, port))
        }
    }
}

internal class PublicOnlySocket(
    private val proxies: ProxyEndpoints? = null,
    private val beforeConnect: (() -> Unit)? = null,
) : Socket() {
    override fun connect(endpoint: SocketAddress?, timeout: Int) {
        if (beforeConnect != null) {
            try {
                beforeConnect.invoke()
            } catch (t: Throwable) {
                runCatching { close() }
                throw t
            }
        }
        if (endpoint is InetSocketAddress && !allows(endpoint, proxies)) {
            runCatching { close() }
            throw SocketException("Local address refused")
        }
        super.connect(endpoint, timeout)
    }

    internal companion object {
        fun allows(endpoint: InetSocketAddress, proxies: ProxyEndpoints?): Boolean {
            val address = endpoint.address ?: return false
            return PublicOnlyDns.isPublic(address) || proxies?.isProxyEndpoint(address, endpoint.port) == true
        }
    }
}
