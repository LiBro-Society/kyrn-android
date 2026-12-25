package app.kyrn.net

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

internal object WebSocketFrameLimiter {
    const val MAX_WS_MESSAGE_BYTES = 2L * 1024L * 1024L

    fun defaultTrustManager(): X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    fun wrappingSslSocketFactory(
        delegate: SSLSocketFactory = SSLContext.getDefault().socketFactory,
        maxMessageBytes: Long = MAX_WS_MESSAGE_BYTES
    ): SSLSocketFactory = FrameCappedSslSocketFactory(delegate, maxMessageBytes)

    internal class FrameCappedSslSocketFactory(
        private val delegate: SSLSocketFactory,
        private val maxMessageBytes: Long
    ) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            wrap(delegate.createSocket(s, host, port, autoClose))

        override fun createSocket(host: String, port: Int): Socket =
            wrap(delegate.createSocket(host, port))

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            wrap(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress, port: Int): Socket =
            wrap(delegate.createSocket(host, port))

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            wrap(delegate.createSocket(address, port, localAddress, localPort))

        override fun createSocket(): Socket = wrap(delegate.createSocket())

        private fun wrap(socket: Socket): Socket {
            return if (socket is SSLSocket) {
                FrameCappedSslSocket(socket, maxMessageBytes)
            } else {
                socket
            }
        }
    }

    private class FrameCappedSslSocket(
        private val delegate: SSLSocket,
        private val maxMessageBytes: Long
    ) : SSLSocket() {
        @Volatile
        private var wrappedInput: InputStream? = null

        override fun getInputStream(): InputStream {
            return wrappedInput ?: synchronized(this) {
                wrappedInput ?: WebSocketFrameCapInputStream(delegate.inputStream, maxMessageBytes).also {
                    wrappedInput = it
                }
            }
        }

        override fun getOutputStream() = delegate.outputStream
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun getEnabledCipherSuites(): Array<String> = delegate.enabledCipherSuites
        override fun setEnabledCipherSuites(suites: Array<String>) { delegate.enabledCipherSuites = suites }
        override fun getSupportedProtocols(): Array<String> = delegate.supportedProtocols
        override fun getEnabledProtocols(): Array<String> = delegate.enabledProtocols
        override fun setEnabledProtocols(protocols: Array<String>) { delegate.enabledProtocols = protocols }
        override fun getSession() = delegate.session
        override fun addHandshakeCompletedListener(listener: javax.net.ssl.HandshakeCompletedListener) =
            delegate.addHandshakeCompletedListener(listener)
        override fun removeHandshakeCompletedListener(listener: javax.net.ssl.HandshakeCompletedListener) =
            delegate.removeHandshakeCompletedListener(listener)
        override fun startHandshake() = delegate.startHandshake()
        override fun setUseClientMode(mode: Boolean) { delegate.useClientMode = mode }
        override fun getUseClientMode(): Boolean = delegate.useClientMode
        override fun setNeedClientAuth(need: Boolean) { delegate.needClientAuth = need }
        override fun getNeedClientAuth(): Boolean = delegate.needClientAuth
        override fun setWantClientAuth(want: Boolean) { delegate.wantClientAuth = want }
        override fun getWantClientAuth(): Boolean = delegate.wantClientAuth
        override fun setEnableSessionCreation(flag: Boolean) { delegate.enableSessionCreation = flag }
        override fun getEnableSessionCreation(): Boolean = delegate.enableSessionCreation
        override fun getSSLParameters() = delegate.sslParameters
        override fun setSSLParameters(params: javax.net.ssl.SSLParameters?) { delegate.sslParameters = params }
        override fun getApplicationProtocol(): String? = delegate.applicationProtocol
        override fun getHandshakeApplicationProtocol(): String? = delegate.handshakeApplicationProtocol
        override fun close() = delegate.close()
        override fun isClosed(): Boolean = delegate.isClosed
        override fun isConnected(): Boolean = delegate.isConnected
        override fun isBound(): Boolean = delegate.isBound
        override fun isInputShutdown(): Boolean = delegate.isInputShutdown
        override fun isOutputShutdown(): Boolean = delegate.isOutputShutdown
        override fun shutdownInput() = delegate.shutdownInput()
        override fun shutdownOutput() = delegate.shutdownOutput()
        override fun getInetAddress() = delegate.inetAddress
        override fun getLocalAddress() = delegate.localAddress
        override fun getPort() = delegate.port
        override fun getLocalPort() = delegate.localPort
        override fun getRemoteSocketAddress() = delegate.remoteSocketAddress
        override fun getLocalSocketAddress() = delegate.localSocketAddress
        override fun setSoTimeout(timeout: Int) { delegate.soTimeout = timeout }
        override fun getSoTimeout(): Int = delegate.soTimeout
        override fun setTcpNoDelay(on: Boolean) { delegate.tcpNoDelay = on }
        override fun getTcpNoDelay(): Boolean = delegate.tcpNoDelay
        override fun setKeepAlive(on: Boolean) { delegate.keepAlive = on }
        override fun getKeepAlive(): Boolean = delegate.keepAlive
        override fun connect(endpoint: java.net.SocketAddress) = delegate.connect(endpoint)
        override fun connect(endpoint: java.net.SocketAddress, timeout: Int) = delegate.connect(endpoint, timeout)
        override fun bind(bindpoint: java.net.SocketAddress?) = delegate.bind(bindpoint)
    }

    internal class WebSocketFrameCapInputStream(
        input: InputStream,
        private val maxMessageBytes: Long = MAX_WS_MESSAGE_BYTES
    ) : FilterInputStream(input) {
        private enum class Phase {
            HTTP_HEADER,
            PASSTHROUGH,
            WS_BYTE0,
            WS_BYTE1,
            WS_LEN16,
            WS_LEN64,
            WS_MASK,
            WS_PAYLOAD
        }

        private var phase = Phase.HTTP_HEADER
        private val statusLine = StringBuilder(32)
        private var statusLineDone = false
        private var crlfState = 0

        private var fin = false
        private var isControl = false
        private var masked = false
        private var extBytesRemaining = 0
        private var currentPayloadLen = 0L
        private var payloadBytesRemaining = 0L
        private var maskBytesRemaining = 0
        private var accumulatedMessageBytes = 0L

        override fun read(): Int {
            val b = super.read()
            if (b < 0) return b
            processByte(b and 0xFF)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n <= 0) return n
            for (i in off until off + n) {
                processByte(b[i].toInt() and 0xFF)
            }
            return n
        }

        private fun processByte(b: Int) {
            when (phase) {
                Phase.PASSTHROUGH -> return
                Phase.HTTP_HEADER -> {
                    if (!statusLineDone) {
                        if (b == '\n'.code) {
                            statusLineDone = true
                        } else if (statusLine.length < 32) {
                            statusLine.append(b.toChar())
                        }
                    }
                    crlfState = when {
                        crlfState == 0 && b == '\r'.code -> 1
                        crlfState == 1 && b == '\n'.code -> 2
                        crlfState == 2 && b == '\r'.code -> 3
                        crlfState == 3 && b == '\n'.code -> 4
                        b == '\r'.code -> 1
                        else -> 0
                    }
                    if (crlfState == 4) {
                        val line = statusLine.toString()
                        phase = if (line.startsWith("HTTP/1.1 101")) Phase.WS_BYTE0 else Phase.PASSTHROUGH
                    }
                }
                Phase.WS_BYTE0 -> {
                    fin = (b and 0x80) != 0
                    val opcode = b and 0x0F
                    isControl = (opcode and 0x08) != 0
                    phase = Phase.WS_BYTE1
                }
                Phase.WS_BYTE1 -> {
                    masked = (b and 0x80) != 0
                    val len7 = b and 0x7F
                    when {
                        len7 < 126 -> {
                            currentPayloadLen = len7.toLong()
                            onLengthReady()
                        }
                        len7 == 126 -> {
                            currentPayloadLen = 0L
                            extBytesRemaining = 2
                            phase = Phase.WS_LEN16
                        }
                        else -> {
                            currentPayloadLen = 0L
                            extBytesRemaining = 8
                            phase = Phase.WS_LEN64
                        }
                    }
                }
                Phase.WS_LEN16 -> {
                    currentPayloadLen = (currentPayloadLen shl 8) or b.toLong()
                    extBytesRemaining--
                    if (extBytesRemaining == 0) onLengthReady()
                }
                Phase.WS_LEN64 -> {
                    if (extBytesRemaining == 8 && (b and 0x80) != 0) {
                        throw IOException("WebSocket frame length has invalid MSB")
                    }
                    currentPayloadLen = (currentPayloadLen shl 8) or b.toLong()
                    extBytesRemaining--
                    if (extBytesRemaining == 0) onLengthReady()
                }
                Phase.WS_MASK -> {
                    maskBytesRemaining--
                    if (maskBytesRemaining == 0) {
                        phase = if (payloadBytesRemaining == 0L) Phase.WS_BYTE0 else Phase.WS_PAYLOAD
                    }
                }
                Phase.WS_PAYLOAD -> {
                    payloadBytesRemaining--
                    if (payloadBytesRemaining == 0L) {
                        phase = Phase.WS_BYTE0
                    }
                }
            }
        }

        private fun onLengthReady() {
            if (isControl && (!fin || currentPayloadLen > 125L)) {
                throw IOException("Invalid WebSocket control frame (fin=$fin, len=$currentPayloadLen)")
            }
            if (currentPayloadLen < 0L || currentPayloadLen > maxMessageBytes) {
                throw IOException("WebSocket frame exceeds limit ($currentPayloadLen > $maxMessageBytes)")
            }
            if (!isControl) {
                val nextTotal = accumulatedMessageBytes + currentPayloadLen
                if (nextTotal > maxMessageBytes) {
                    throw IOException("WebSocket fragmented message exceeds limit ($nextTotal > $maxMessageBytes)")
                }
                accumulatedMessageBytes = if (fin) 0L else nextTotal
            }
            payloadBytesRemaining = currentPayloadLen
            phase = when {
                masked -> {
                    maskBytesRemaining = 4
                    Phase.WS_MASK
                }
                payloadBytesRemaining > 0L -> Phase.WS_PAYLOAD
                else -> Phase.WS_BYTE0
            }
        }
    }
}
