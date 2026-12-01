package com.bitchat.android.mesh

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import com.bitchat.android.model.RoutedPacket
import com.bitchat.android.protocol.BitchatPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Discovered LAN/hotspot peer advertised via NSD or test discovery adapter (contains no peer ID). */
data class DiscoveredLanEndpoint(
    val host: InetAddress,
    val port: Int,
    val serviceName: String
)

/** Discovery abstraction (Android NSD in production, pluggable in tests). */
interface LanDiscoveryAdapter {
    fun start(
        instanceName: String,
        port: Int,
        onPeerDiscovered: (DiscoveredLanEndpoint) -> Unit,
        onPeerLost: (serviceName: String) -> Unit
    )

    fun stop()
}

interface LanTransportDelegate {
    fun buildInitialAnnouncePacket(): BitchatPacket?
    fun onLanPacketReceived(
        packet: BitchatPacket,
        peerID: String,
        relayAddress: String,
        ingressLinkID: String
    )

    fun onLanPeerConnected(peerID: String, linkID: String)
    fun onLanPeerDisconnected(linkID: String, relayAddress: String, peerID: String?)
}

/** Policy gating when LAN NSD advertisement/discovery is allowed to run. */
object LanDiscoveryPolicy {
    fun shouldRunDiscovery(
        isHostingHotspot: Boolean,
        hasWifiTransport: Boolean,
        hasValidatedWifiInternet: Boolean
    ): Boolean = isHostingHotspot || (hasWifiTransport && !hasValidatedWifiInternet)

    @Suppress("DEPRECATION")
    fun evaluate(context: Context, excludedNetwork: Network? = null): Boolean {
        val hosting = isHostingHotspot(context)
        if (hosting) return true
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val networks = linkedSetOf<Network>()
        runCatching { cm.activeNetwork?.let { networks.add(it) } }
        runCatching { cm.allNetworks.forEach { networks.add(it) } }
        if (excludedNetwork != null) {
            networks.remove(excludedNetwork)
        }

        var hasWifi = false
        var hasValidatedWifi = false
        for (net in networks) {
            val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                hasWifi = true
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    hasValidatedWifi = true
                }
            }
        }
        return shouldRunDiscovery(
            isHostingHotspot = false,
            hasWifiTransport = hasWifi,
            hasValidatedWifiInternet = hasValidatedWifi
        )
    }

    fun isHostingHotspot(context: Context): Boolean {
        val apEnabled = runCatching {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifi?.javaClass?.getMethod("isWifiApEnabled")?.invoke(wifi) as? Boolean
        }.getOrNull() == true
        if (apEnabled) return true

        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return false
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name?.lowercase().orEmpty()
                if (name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") || name.startsWith("p2p-")) {
                    return@runCatching true
                }
            }
            false
        }.getOrDefault(false)
    }
}

/** Length-prefixed TCP stream codec (`[4B BE length][payload]`, `0` = keepalive, max 64 KiB). */
object LanFrameCodec {
    const val MAX_FRAME_BYTES = 64 * 1024

    fun encodeFrame(payload: ByteArray): ByteArray {
        require(payload.size <= MAX_FRAME_BYTES) {
            "Frame exceeds max $MAX_FRAME_BYTES bytes: ${payload.size}"
        }
        val frame = ByteArray(4 + payload.size)
        val len = payload.size
        frame[0] = ((len ushr 24) and 0xFF).toByte()
        frame[1] = ((len ushr 16) and 0xFF).toByte()
        frame[2] = ((len ushr 8) and 0xFF).toByte()
        frame[3] = (len and 0xFF).toByte()
        if (len > 0) {
            System.arraycopy(payload, 0, frame, 4, len)
        }
        return frame
    }

    fun writeFrame(out: DataOutputStream, payload: ByteArray) {
        require(payload.size <= MAX_FRAME_BYTES) {
            "Frame exceeds max $MAX_FRAME_BYTES bytes: ${payload.size}"
        }
        out.writeInt(payload.size)
        if (payload.isNotEmpty()) {
            out.write(payload)
        }
        out.flush()
    }

    fun readFrame(input: DataInputStream): ByteArray? {
        val length = try {
            input.readInt()
        } catch (_: EOFException) {
            return null
        }
        if (length < 0) throw IOException("Negative LAN frame length: $length")
        if (length > MAX_FRAME_BYTES) throw IOException("LAN frame exceeds limit: $length")
        if (length == 0) return ByteArray(0)
        val buf = ByteArray(length)
        input.readFully(buf)
        return buf
    }
}

/**
 * Production discovery adapter using Android `NsdManager` + `WifiManager.MulticastLock` with a
 * neutral service type and random per-session instance name (no app name or peer ID in NSD/TXT).
 */
class NsdLanDiscoveryAdapter(
    private val context: Context,
    private val nsdManagerProvider: () -> NsdManager? = {
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }
) : LanDiscoveryAdapter {
    private val appContext = context.applicationContext
    private val lock = Any()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var stopped = false

    private var nsdManager: NsdManager? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registeredServiceName: String? = null
    private var localSessionInstanceName: String = ""
    private var onFoundCallback: ((DiscoveredLanEndpoint) -> Unit)? = null
    private var onLostCallback: ((String) -> Unit)? = null

    override fun start(
        instanceName: String,
        port: Int,
        onPeerDiscovered: (DiscoveredLanEndpoint) -> Unit,
        onPeerLost: (serviceName: String) -> Unit
    ) {
        synchronized(lock) {
            stopped = false
            localSessionInstanceName = instanceName
            onFoundCallback = onPeerDiscovered
            onLostCallback = onPeerLost
            val mgr = nsdManagerProvider() ?: return
            nsdManager = mgr

            runCatching {
                val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wifi?.createMulticastLock("p2pmesh-nsd")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }

            // Neutral service type + random session name; zero TXT attributes (no peer ID or app name).
            val serviceInfo = NsdServiceInfo().apply {
                serviceName = instanceName
                serviceType = LanMeshTransport.SERVICE_TYPE
                setPort(port)
            }

            val regListener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {
                    synchronized(lock) { registeredServiceName = info.serviceName }
                }

                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "NSD registration failed: $errorCode")
                }

                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            }
            registrationListener = regListener
            runCatching {
                mgr.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, regListener)
            }.onFailure { e ->
                Log.w(TAG, "registerService failed: ${e.message}")
            }

            val discListener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) = Unit
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Log.w(TAG, "NSD startDiscovery failed: $errorCode")
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onDiscoveryStopped(serviceType: String) = Unit

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    val ownNames = synchronized(lock) {
                        setOfNotNull(registeredServiceName, localSessionInstanceName)
                    }
                    if (serviceInfo.serviceName in ownNames) return
                    enqueueResolve(serviceInfo)
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                    onLostCallback?.invoke(serviceInfo.serviceName)
                }
            }
            discoveryListener = discListener
            runCatching {
                mgr.discoverServices(LanMeshTransport.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discListener)
            }.onFailure { e ->
                Log.w(TAG, "discoverServices failed: ${e.message}")
            }
        }
    }

    private fun enqueueResolve(info: NsdServiceInfo) {
        val next = synchronized(lock) {
            if (stopped) return
            resolveQueue.addLast(info)
            if (resolving) null else {
                resolving = true
                resolveQueue.removeFirstOrNull()
            }
        }
        if (next != null) resolveOne(next)
    }

    @Suppress("DEPRECATION")
    private fun resolveOne(info: NsdServiceInfo) {
        val mgr = synchronized(lock) { if (stopped) null else nsdManager } ?: return
        runCatching {
            mgr.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.d(TAG, "NSD resolve failed (${serviceInfo.serviceName}): $errorCode")
                    drainNextResolve()
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    val host = resolved.host
                    val port = resolved.port
                    val ownNames = synchronized(lock) {
                        setOfNotNull(registeredServiceName, localSessionInstanceName)
                    }
                    if (host != null && port > 0 && resolved.serviceName !in ownNames) {
                        onFoundCallback?.invoke(
                            DiscoveredLanEndpoint(
                                host = host,
                                port = port,
                                serviceName = resolved.serviceName
                            )
                        )
                    }
                    drainNextResolve()
                }
            })
        }.onFailure {
            drainNextResolve()
        }
    }

    private fun drainNextResolve() {
        val next = synchronized(lock) {
            if (stopped) {
                resolveQueue.clear()
                resolving = false
                null
            } else {
                val polled = resolveQueue.removeFirstOrNull()
                if (polled == null) resolving = false
                polled
            }
        }
        if (next != null) resolveOne(next)
    }

    override fun stop() {
        val (mgr, reg, disc, mLock) = synchronized(lock) {
            stopped = true
            resolveQueue.clear()
            resolving = false
            val snapshot = Quad(nsdManager, registrationListener, discoveryListener, multicastLock)
            registrationListener = null
            discoveryListener = null
            multicastLock = null
            registeredServiceName = null
            snapshot
        }
        if (mgr != null && disc != null) {
            runCatching { mgr.stopServiceDiscovery(disc) }
        }
        if (mgr != null && reg != null) {
            runCatching { mgr.unregisterService(reg) }
        }
        if (mLock != null) {
            runCatching { if (mLock.isHeld) mLock.release() }
        }
    }

    private data class Quad(
        val mgr: NsdManager?,
        val reg: NsdManager.RegistrationListener?,
        val disc: NsdManager.DiscoveryListener?,
        val mLock: WifiManager.MulticastLock?
    )

    companion object {
        private const val TAG = "NsdLanDiscovery"
    }
}

/**
 * Direct TCP transport over shared offline Wi-Fi or local hotspot, discovered via Android NSD.
 * Feeds decoded `BitchatPacket` frames directly into `BluetoothMeshService`'s existing
 * `PacketProcessor`, Noise sessions, and `PacketRelayManager` dedup/relay pipeline.
 */
class LanMeshTransport(
    private val context: Context?,
    myPeerID: String,
    private val discoveryAdapterFactory: (() -> LanDiscoveryAdapter)? = null,
    private val discoveryEligibilityProvider: (() -> Boolean)? = null,
    private val serverBindPort: Int = 0,
    private val reverseDialDelayMs: Long = REVERSE_DIAL_FALLBACK_MS,
    private val keepAliveIntervalMs: Long = KEEP_ALIVE_INTERVAL_MS,
    private val unverifiedAnnounceTimeoutMs: Long = UNVERIFIED_ANNOUNCE_TIMEOUT_MS,
    private val remoteIpProvider: (Socket) -> String = { it.inetAddress?.hostAddress ?: "unknown" }
) {
    private class LanPeerLink(
        val linkID: String,
        val relayAddress: String,
        val remoteIp: String,
        val endpointKey: String?,
        val isInbound: Boolean,
        val socket: Socket
    ) {
        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        val writeLock = Any()
        val closed = AtomicBoolean(false)
        val promotedOnce = AtomicBoolean(false)

        @Volatile
        var verifiedPeerID: String? = null

        @Volatile
        var unverifiedTimeoutJob: Job? = null

        fun writeBytes(payload: ByteArray): Boolean {
            if (closed.get()) return false
            if (payload.size > LanFrameCodec.MAX_FRAME_BYTES) return false
            return try {
                synchronized(writeLock) {
                    if (closed.get()) return false
                    LanFrameCodec.writeFrame(output, payload)
                }
                true
            } catch (_: IOException) {
                false
            } catch (_: IllegalArgumentException) {
                false
            }
        }

        fun close() {
            unverifiedTimeoutJob?.cancel()
            unverifiedTimeoutJob = null
            if (closed.compareAndSet(false, true)) {
                runCatching { socket.close() }
            }
        }
    }

    private val ownPeerIdLower = myPeerID.lowercase()
    private val running = AtomicBoolean(false)
    private val linkSeq = AtomicLong(0L)
    private val peerBindLock = Any()
    private val admissionLock = Any()
    private val discoveryLock = Any()

    private var scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var acceptJob: Job? = null
    private var keepAliveJob: Job? = null
    private var serverSocket: ServerSocket? = null
    private var discoveryAdapter: LanDiscoveryAdapter? = null
    private var discoveryActive = false
    private var activeWifiNetwork: Network? = null
    private var wifiLostWhileActive = false
    private var sessionInstanceName: String = randomInstanceName()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var apStateReceiver: BroadcastReceiver? = null

    private val activeLinks = ConcurrentHashMap<String, LanPeerLink>()
    private val peerToLink = ConcurrentHashMap<String, String>()
    private val knownEndpoints = ConcurrentHashMap<String, DiscoveredLanEndpoint>()
    private val serviceNameToKey = ConcurrentHashMap<String, String>()
    private val connectingEndpoints = ConcurrentHashMap.newKeySet<String>()

    var delegate: LanTransportDelegate? = null

    val localPort: Int
        get() = serverSocket?.localPort ?: -1

    fun isDiscoveryActive(): Boolean = synchronized(discoveryLock) { discoveryActive }

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        if (!scope.isActive) {
            scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        }
        sessionInstanceName = randomInstanceName()
        keepAliveJob = scope.launch { keepAliveLoop() }

        registerNetworkCallbackIfNeeded()
        registerApStateReceiverIfNeeded()
        refreshDiscoveryState()
        Log.i(TAG, "Started LAN TCP transport (discoveryActive=${isDiscoveryActive()}, port=$localPort)")
        return true
    }

    /**
     * Re-evaluates whether NSD discovery and the listening ServerSocket should run
     * (only when hosting a hotspot or on non-validated Wi-Fi). When stopping discovery, closes
     * the listening socket and drops unverified links while keeping verified links open.
     */
    fun refreshDiscoveryState(excludedNetwork: Network? = null) {
        val allowDiscovery = running.get() && shouldRunDiscovery(excludedNetwork)
        synchronized(discoveryLock) {
            if (allowDiscovery && !discoveryActive) {
                startDiscoveryLocked()
            } else if (!allowDiscovery && discoveryActive) {
                stopDiscoveryLocked(keepVerifiedLinks = true)
            }
        }
    }

    internal fun onWifiNetworkAvailable(network: Network) {
        if (!running.get()) return
        val allowDiscovery = shouldRunDiscovery()
        synchronized(discoveryLock) {
            if (!running.get()) return
            if (!allowDiscovery) {
                activeWifiNetwork = null
                wifiLostWhileActive = false
                if (discoveryActive) {
                    stopDiscoveryLocked(keepVerifiedLinks = true)
                }
                return
            }
            val networkChanged = activeWifiNetwork != null && activeWifiNetwork != network
            if (discoveryActive && (networkChanged || wifiLostWhileActive)) {
                stopDiscoveryLocked(keepVerifiedLinks = true)
            }
            if (!discoveryActive) {
                startDiscoveryLocked()
            }
            if (discoveryActive) {
                activeWifiNetwork = network
                wifiLostWhileActive = false
            }
        }
    }

    internal fun onWifiNetworkLost(network: Network) {
        refreshDiscoveryState(excludedNetwork = network)
        synchronized(discoveryLock) {
            if (activeWifiNetwork == network) {
                activeWifiNetwork = null
            }
            if (discoveryActive) {
                wifiLostWhileActive = true
            }
        }
    }

    private fun startDiscoveryLocked() {
        val srv = try {
            ServerSocket(serverBindPort)
        } catch (e: IOException) {
            Log.w(TAG, "Failed to bind LAN TCP server socket: ${e.message}")
            return
        }
        serverSocket = srv
        acceptJob = scope.launch { acceptLoop(srv) }
        discoveryActive = true
        wifiLostWhileActive = false
        sessionInstanceName = randomInstanceName()

        val adapter = discoveryAdapterFactory?.invoke()
            ?: context?.let { NsdLanDiscoveryAdapter(it) }
        if (adapter != null) {
            discoveryAdapter = adapter
            adapter.start(
                instanceName = sessionInstanceName,
                port = srv.localPort,
                onPeerDiscovered = ::onPeerDiscovered,
                onPeerLost = ::onPeerLost
            )
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        unregisterNetworkCallback()
        unregisterApStateReceiver()
        synchronized(discoveryLock) { stopDiscoveryLocked(keepVerifiedLinks = false) }

        keepAliveJob?.cancel()
        keepAliveJob = null

        val links = activeLinks.keys.toList()
        links.forEach { closeLink(it, notifyDelegate = true) }
        activeLinks.clear()
        peerToLink.clear()
        knownEndpoints.clear()
        serviceNameToKey.clear()
        connectingEndpoints.clear()

        scope.cancel()
        Log.i(TAG, "Stopped LAN TCP transport")
    }

    private fun stopDiscoveryLocked(keepVerifiedLinks: Boolean) {
        runCatching { discoveryAdapter?.stop() }
        discoveryAdapter = null
        discoveryActive = false
        activeWifiNetwork = null
        wifiLostWhileActive = false
        val srv = serverSocket
        serverSocket = null
        runCatching { srv?.close() }
        acceptJob?.cancel()
        acceptJob = null
        knownEndpoints.clear()
        serviceNameToKey.clear()
        if (keepVerifiedLinks) {
            val unverifiedIds = activeLinks.values
                .filter { it.verifiedPeerID == null }
                .map { it.linkID }
            unverifiedIds.forEach { closeLink(it, notifyDelegate = true) }
        }
    }

    private fun shouldRunDiscovery(excludedNetwork: Network? = null): Boolean =
        discoveryEligibilityProvider?.invoke()
            ?: context?.let { LanDiscoveryPolicy.evaluate(it, excludedNetwork) }
            ?: true

    private fun registerNetworkCallbackIfNeeded() {
        val ctx = context ?: return
        val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (running.get()) {
                    scope.launch { runCatching { onWifiNetworkAvailable(network) } }
                }
            }

            override fun onLost(network: Network) {
                if (running.get()) {
                    scope.launch { runCatching { onWifiNetworkLost(network) } }
                }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (running.get()) {
                    scope.launch { runCatching { refreshDiscoveryState() } }
                }
            }
        }
        networkCallback = cb
        runCatching {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(req, cb)
        }.onFailure {
            networkCallback = null
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = context?.applicationContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun registerApStateReceiverIfNeeded() {
        val ctx = context?.applicationContext ?: return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == ACTION_WIFI_AP_STATE_CHANGED && running.get()) {
                    scope.launch { runCatching { refreshDiscoveryState() } }
                }
            }
        }
        apStateReceiver = receiver
        runCatching {
            val filter = IntentFilter(ACTION_WIFI_AP_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                ctx.registerReceiver(receiver, filter)
            }
        }.onFailure {
            apStateReceiver = null
        }
    }

    private fun unregisterApStateReceiver() {
        val receiver = apStateReceiver ?: return
        apStateReceiver = null
        val ctx = context?.applicationContext ?: return
        runCatching { ctx.unregisterReceiver(receiver) }
    }

    fun isRunning(): Boolean = running.get()

    fun isPeerConnected(peerID: String): Boolean {
        val normalized = peerID.lowercase()
        val linkID = peerToLink[normalized] ?: return false
        val link = activeLinks[linkID] ?: return false
        return !link.closed.get() && !link.socket.isClosed
    }

    fun connectedPeerIds(): Set<String> =
        peerToLink.keys.filter(::isPeerConnected).toSet()

    fun activeLinkCount(): Int = activeLinks.size

    fun sendToPeer(peerID: String, packet: BitchatPacket): Boolean {
        if (!running.get()) return false
        val normalized = peerID.lowercase()
        val linkID = peerToLink[normalized] ?: return false
        val link = activeLinks[linkID] ?: return false
        val encoded = packet.toBinaryData(padding = true) ?: return false
        if (encoded.size > LanFrameCodec.MAX_FRAME_BYTES) return false
        val ok = link.writeBytes(encoded)
        if (!ok) {
            closeLink(linkID, notifyDelegate = true)
        }
        return ok
    }

    fun broadcastPacket(routed: RoutedPacket): Boolean {
        if (!running.get()) return false
        val encoded = routed.packet.toBinaryData(padding = true) ?: return false
        val payloads = if (encoded.size <= LanFrameCodec.MAX_FRAME_BYTES) {
            listOf(encoded)
        } else {
            val prepared = routed.preparedPackets
            if (prepared.isNullOrEmpty()) return false
            val encodedFragments = ArrayList<ByteArray>(prepared.size)
            for (fragment in prepared) {
                val bytes = fragment.toBinaryData(padding = true) ?: return false
                if (bytes.size > LanFrameCodec.MAX_FRAME_BYTES) return false
                encodedFragments.add(bytes)
            }
            encodedFragments
        }
        val senderHex = routed.packet.senderID.hexLower()
        var sentAny = false
        for (link in activeLinks.values) {
            if (shouldSkipForForward(link, routed, senderHex)) continue
            var linkOk = true
            for (payload in payloads) {
                if (!link.writeBytes(payload)) {
                    linkOk = false
                    break
                }
            }
            if (linkOk) {
                sentAny = true
            } else {
                closeLink(link.linkID, notifyDelegate = true)
            }
        }
        return sentAny
    }

    fun hasForwardLink(routed: RoutedPacket): Boolean {
        if (!running.get()) return false
        val senderHex = routed.packet.senderID.hexLower()
        return activeLinks.values.any { link -> !shouldSkipForForward(link, routed, senderHex) }
    }

    fun promotePeerLink(linkID: String, peerID: String): Boolean {
        val normalized = peerID.lowercase()
        if (normalized == ownPeerIdLower) {
            closeLink(linkID, notifyDelegate = false)
            return false
        }
        val link = activeLinks[linkID] ?: return false
        if (link.closed.get()) return false

        var toCloseLinkID: String? = null
        var rejectedNewLink = false
        synchronized(peerBindLock) {
            val currentId = peerToLink[normalized]
            if (currentId == linkID) {
                return true
            }
            val currentLink = currentId?.let { activeLinks[it] }
            val hasLiveExisting = currentLink != null && !currentLink.closed.get()
            if (hasLiveExisting) {
                // Deterministic tie-breaker when simultaneous dials happen before peer ID is known:
                // smaller peerID keeps its outbound link; larger peerID keeps its inbound link.
                val preferOutbound = ownPeerIdLower < normalized
                val existingMatchesPreferred = currentLink!!.isInbound != preferOutbound
                val newMatchesPreferred = link.isInbound != preferOutbound
                if (existingMatchesPreferred && !newMatchesPreferred) {
                    rejectedNewLink = true
                }
            }
            if (!rejectedNewLink) {
                val verifiedFromSameIp = activeLinks.values.count {
                    !it.closed.get() &&
                        it.verifiedPeerID != null &&
                        it.linkID != currentId &&
                        it.remoteIp == link.remoteIp
                }
                if (verifiedFromSameIp >= MAX_VERIFIED_LINKS_PER_IP) {
                    Log.w(TAG, "Closing LAN link $linkID from ${link.remoteIp}: per-IP verified limit ($MAX_VERIFIED_LINKS_PER_IP) reached")
                    rejectedNewLink = true
                } else {
                    toCloseLinkID = currentId
                    link.verifiedPeerID = normalized
                    peerToLink[normalized] = linkID
                }
            }
        }

        if (rejectedNewLink) {
            closeLink(linkID, notifyDelegate = false)
            return false
        }
        link.unverifiedTimeoutJob?.cancel()
        link.unverifiedTimeoutJob = null
        val firstBind = link.promotedOnce.compareAndSet(false, true)
        if (toCloseLinkID != null && toCloseLinkID != linkID) {
            closeLink(toCloseLinkID!!, notifyDelegate = false)
        }
        if (firstBind) {
            if (link.isInbound) {
                scope.launch {
                    val replyAnnounce = runCatching { delegate?.buildInitialAnnouncePacket() }.getOrNull()
                    val encoded = replyAnnounce?.toBinaryData(padding = true)
                    if (encoded != null && !link.writeBytes(encoded)) {
                        closeLink(linkID, notifyDelegate = true)
                    }
                }
            }
            runCatching { delegate?.onLanPeerConnected(normalized, linkID) }
        }
        return true
    }

    fun getDebugInfo(): String = buildString {
        appendLine("LAN TCP Transport: running=${running.get()}, discoveryActive=${isDiscoveryActive()}, port=$localPort, activeLinks=${activeLinks.size}, verifiedPeers=${connectedPeerIds().size}")
        connectedPeerIds().sorted().forEach { pid ->
            val link = peerToLink[pid]?.let { activeLinks[it] }
            appendLine("  peer=$pid link=${link?.linkID} addr=${link?.relayAddress}")
        }
    }

    private fun shouldSkipForForward(
        link: LanPeerLink,
        routed: RoutedPacket,
        senderHex: String
    ): Boolean {
        if (link.closed.get()) return true
        if (routed.ingressLinkID != null && link.linkID == routed.ingressLinkID) return true
        if (routed.relayAddress != null && link.relayAddress == routed.relayAddress) return true
        val peer = link.verifiedPeerID ?: return true
        if (peer == senderHex) return true
        if (routed.peerID != null && peer == routed.peerID.lowercase()) return true
        return false
    }

    private fun hasActiveEndpoint(endpointKey: String): Boolean =
        activeLinks.values.any { !it.closed.get() && it.endpointKey == endpointKey }

    private fun onPeerDiscovered(endpoint: DiscoveredLanEndpoint) {
        if (!running.get() || !isDiscoveryActive()) return
        if (endpoint.serviceName == sessionInstanceName) return
        val endpointKey = "${endpoint.host.hostAddress}:${endpoint.port}"
        knownEndpoints[endpointKey] = endpoint
        serviceNameToKey[endpoint.serviceName] = endpointKey
        if (hasActiveEndpoint(endpointKey)) return

        if (sessionInstanceName < endpoint.serviceName) {
            scope.launch { connectToEndpoint(endpoint, endpointKey) }
        } else {
            scope.launch {
                delay(reverseDialDelayMs)
                if (running.get() && !hasActiveEndpoint(endpointKey)) {
                    knownEndpoints[endpointKey]?.let { connectToEndpoint(it, endpointKey) }
                }
            }
        }
    }

    private fun onPeerLost(serviceName: String) {
        val key = serviceNameToKey.remove(serviceName) ?: return
        knownEndpoints.computeIfPresent(key) { _, existing ->
            if (existing.serviceName == serviceName) null else existing
        }
    }

    private suspend fun acceptLoop(srv: ServerSocket) {
        while (running.get() && !srv.isClosed) {
            val client = try {
                srv.accept()
            } catch (_: IOException) {
                break
            }
            if (!running.get() || srv != serverSocket || !isDiscoveryActive()) {
                runCatching { client.close() }
                break
            }
            attachSocket(client, isInbound = true, endpointKey = null)
        }
    }

    private fun connectToEndpoint(endpoint: DiscoveredLanEndpoint, endpointKey: String) {
        if (!running.get() || hasActiveEndpoint(endpointKey)) return
        if (!connectingEndpoints.add(endpointKey)) return
        try {
            if (activeLinks.size >= MAX_ACTIVE_LINKS) return
            val socket = Socket()
            socket.soTimeout = READ_TIMEOUT_MS
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(endpoint.host, endpoint.port), CONNECT_TIMEOUT_MS)
            if (!running.get()) {
                runCatching { socket.close() }
                return
            }
            attachSocket(socket, isInbound = false, endpointKey = endpointKey)
        } catch (e: IOException) {
            Log.d(TAG, "LAN connect to $endpointKey failed: ${e.message}")
        } finally {
            connectingEndpoints.remove(endpointKey)
        }
    }

    private fun attachSocket(socket: Socket, isInbound: Boolean, endpointKey: String?) {
        val remoteIp = remoteIpProvider(socket)
        val linkID = "$LINK_ID_PREFIX${linkSeq.incrementAndGet()}"
        val relayAddress = "$LINK_ID_PREFIX$remoteIp:${socket.port}"
        val link: LanPeerLink
        synchronized(admissionLock) {
            val liveLinks = activeLinks.values.filter { !it.closed.get() }
            if (liveLinks.size >= MAX_ACTIVE_LINKS) {
                runCatching { socket.close() }
                return
            }
            val unverifiedLinks = liveLinks.filter { it.verifiedPeerID == null }
            if (unverifiedLinks.size >= MAX_UNVERIFIED_LINKS) {
                Log.w(TAG, "Rejecting LAN connection from $remoteIp: unverified limit ($MAX_UNVERIFIED_LINKS) reached")
                runCatching { socket.close() }
                return
            }
            if (unverifiedLinks.count { it.remoteIp == remoteIp } >= MAX_UNVERIFIED_LINKS_PER_IP) {
                Log.w(TAG, "Rejecting LAN connection from $remoteIp: per-IP unverified limit ($MAX_UNVERIFIED_LINKS_PER_IP) reached")
                runCatching { socket.close() }
                return
            }
            runCatching {
                socket.soTimeout = READ_TIMEOUT_MS
                socket.tcpNoDelay = true
            }
            link = try {
                LanPeerLink(linkID, relayAddress, remoteIp, endpointKey, isInbound, socket)
            } catch (_: IOException) {
                runCatching { socket.close() }
                return
            }
            activeLinks[linkID] = link
        }

        link.unverifiedTimeoutJob = scope.launch {
            delay(unverifiedAnnounceTimeoutMs)
            val stillUnverified = synchronized(peerBindLock) {
                !link.closed.get() && link.verifiedPeerID == null
            }
            if (stillUnverified) {
                Log.w(TAG, "Closing unverified LAN link $linkID ($remoteIp) after ${unverifiedAnnounceTimeoutMs}ms")
                closeLink(linkID, notifyDelegate = true)
            }
        }

        scope.launch {
            if (!link.isInbound) {
                // Only the dialer sends its ANNOUNCE immediately; inbound links wait until
                // the remote peer's ANNOUNCE has been verified before sending anything back.
                val initialAnnounce = runCatching { delegate?.buildInitialAnnouncePacket() }.getOrNull()
                val encoded = initialAnnounce?.toBinaryData(padding = true)
                if (encoded != null && !link.writeBytes(encoded)) {
                    closeLink(linkID, notifyDelegate = true)
                    return@launch
                }
            }
            readLoop(link)
        }
    }

    private fun readLoop(link: LanPeerLink) {
        try {
            while (running.get() && !link.closed.get()) {
                val frame = LanFrameCodec.readFrame(link.input) ?: break
                if (frame.isEmpty()) continue
                val packet = BitchatPacket.fromBinaryData(frame) ?: continue
                val senderHex = packet.senderID.hexLower()
                if (senderHex == ownPeerIdLower) continue
                val peerID = link.verifiedPeerID ?: senderHex
                runCatching {
                    delegate?.onLanPacketReceived(packet, peerID, link.relayAddress, link.linkID)
                }
            }
        } catch (e: IOException) {
            if (running.get() && !link.closed.get()) {
                Log.d(TAG, "LAN link ${link.linkID} read ended: ${e.message}")
            }
        } finally {
            closeLink(link.linkID, notifyDelegate = true)
        }
    }

    private suspend fun keepAliveLoop() {
        while (running.get() && scope.isActive) {
            delay(keepAliveIntervalMs)
            if (!running.get()) break
            runCatching { refreshDiscoveryState() }
            for (link in activeLinks.values) {
                if (link.verifiedPeerID == null) continue
                if (!link.writeBytes(ByteArray(0))) {
                    closeLink(link.linkID, notifyDelegate = true)
                }
            }
        }
    }

    private fun closeLink(linkID: String, notifyDelegate: Boolean) {
        val link = activeLinks.remove(linkID) ?: return
        val verifiedPeer = link.verifiedPeerID
        val removedVerified = if (verifiedPeer != null) {
            synchronized(peerBindLock) {
                peerToLink.remove(verifiedPeer, linkID)
            }
        } else {
            false
        }
        link.close()
        if (notifyDelegate && removedVerified && verifiedPeer != null) {
            runCatching {
                delegate?.onLanPeerDisconnected(linkID, link.relayAddress, verifiedPeer)
            }
        }
    }

    companion object {
        const val TAG = "LanMeshTransport"
        const val ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        const val SERVICE_TYPE = "_p2pmesh._tcp."
        const val INSTANCE_PREFIX = "m-"
        const val LINK_ID_PREFIX = "lan-"
        const val READ_TIMEOUT_MS = 90_000
        const val KEEP_ALIVE_INTERVAL_MS = 30_000L
        const val CONNECT_TIMEOUT_MS = 5_000
        const val REVERSE_DIAL_FALLBACK_MS = 5_000L
        const val UNVERIFIED_ANNOUNCE_TIMEOUT_MS = 10_000L
        const val MAX_UNVERIFIED_LINKS = 4
        const val MAX_UNVERIFIED_LINKS_PER_IP = 2
        const val MAX_VERIFIED_LINKS_PER_IP = 2
        const val MAX_ACTIVE_LINKS = 32

        private val sessionRandom = SecureRandom()

        fun randomInstanceName(random: SecureRandom = sessionRandom): String {
            val bytes = ByteArray(4)
            random.nextBytes(bytes)
            return INSTANCE_PREFIX + bytes.hexLower()
        }

        fun parseValidPeerId(candidate: String?): String? {
            val trimmed = candidate?.trim()?.lowercase() ?: return null
            if (trimmed.length != 16) return null
            if (!trimmed.all { it in '0'..'9' || it in 'a'..'f' }) return null
            return trimmed
        }

        private fun ByteArray.hexLower(): String = joinToString("") { "%02x".format(it) }
    }
}
