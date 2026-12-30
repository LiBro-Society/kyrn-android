package app.kyrn.link.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.SystemClock
import app.kyrn.link.crypto.LinkCipherChannel
import app.kyrn.link.crypto.LinkCryptoConstants
import app.kyrn.link.crypto.LinkHandshake
import app.kyrn.link.crypto.LinkHandshakeThrottle
import app.kyrn.link.crypto.LinkHello
import app.kyrn.link.crypto.LinkHelloSigner
import app.kyrn.link.crypto.LinkPeerRegistry
import app.kyrn.link.crypto.LinkRole
import app.kyrn.link.crypto.VerifiedNearbyPeer
import app.kyrn.link.sync.EnqueueOutcome
import app.kyrn.link.sync.EnvelopeQueue
import app.kyrn.link.sync.LinkEnvelopeValidator
import app.kyrn.link.sync.SyncSessionCallbacks
import app.kyrn.link.sync.SyncSessionEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

enum class LinkRadioState {
    STOPPED,
    STARTING,
    SCANNING_ONLY,
    ADVERTISING_AND_SCANNING,
    SILENT_GAP,
    ERROR
}

class LinkController(
    context: Context,
    private val signerProvider: () -> LinkHelloSigner?,
    private val capabilitiesProvider: () -> UByte = { 0u },
    private val nicknameProvider: () -> String = { "" },
    val envelopeQueue: EnvelopeQueue = EnvelopeQueue(context.applicationContext),
    envelopeValidator: LinkEnvelopeValidator = LinkEnvelopeValidator(),
    private val syncCallbacksProvider: () -> SyncSessionCallbacks = { object : SyncSessionCallbacks {} },
    private val adapterProvider: () -> BluetoothAdapter? = {
        (context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    },
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val clockSec: () -> Long = { System.currentTimeMillis() / 1_000L }
) {
    @Volatile
    var sessionCallbacksFactory: ((VerifiedNearbyPeer) -> SyncSessionCallbacks)? = null

    @Volatile
    var pendingGraceTxIdsProvider: ((peerId: String) -> Set<String>)? = null

    @Volatile
    var onVerifiedPeerConnected: ((VerifiedNearbyPeer) -> Unit)? = null

    @Volatile
    var onVerifiedPeersChanged: ((List<VerifiedNearbyPeer>) -> Unit)? = null

    private val lock = Any()
    private val lifecycleLock = Any()
    private val silentExceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + silentExceptionHandler)
    private val linksJob = SupervisorJob()
    private val linksScope = CoroutineScope(linksJob + Dispatchers.IO + silentExceptionHandler)
    private val started = AtomicBoolean(false)

    val throttle = LinkHandshakeThrottle(clockMs = clockMs)
    val peerRegistry = LinkPeerRegistry(clockMs = clockMs)
    val beaconRotator = BleBeaconRotator(clockMs = clockMs)
    val syncEngine = SyncSessionEngine(
        queue = envelopeQueue,
        validator = envelopeValidator,
        clockMs = clockMs,
        clockSec = clockSec
    )

    private val _radioState = MutableStateFlow(LinkRadioState.STOPPED)
    val radioState: StateFlow<LinkRadioState> = _radioState.asStateFlow()

    private val _connectedPeers = MutableStateFlow<Set<String>>(emptySet())
    val connectedPeers: StateFlow<Set<String>> = _connectedPeers.asStateFlow()

    private val _verifiedPeers = MutableStateFlow<List<VerifiedNearbyPeer>>(emptyList())
    val verifiedPeers: StateFlow<List<VerifiedNearbyPeer>> = _verifiedPeers.asStateFlow()

    private val activeConnections = LinkedHashSet<String>()
    private val activeOutboundSockets = LinkedHashSet<BluetoothSocket>()
    private val scannerStarted = AtomicBoolean(false)
    private val foregroundActive = AtomicBoolean(false)
    private var foregroundDebounceJob: Job? = null
    private var acceptRecoveryJob: Job? = null
    private var acceptRecoveryAttempts = 0
    private var wipeGeneration = 0L

    val scannerController = BleScannerController(
        adapterProvider = adapterProvider,
        localBeaconIdProvider = { beaconRotator.currentBeaconId() },
        onCandidateReady = { candidate -> handleCandidate(candidate) },
        policy = BleScanPolicy(clockMs = clockMs)
    )

    val advertiserServer = BleAdvertiserServer(
        adapterProvider = adapterProvider,
        throttle = throttle,
        onAcceptedSocket = { socket, peerKey, throttleGen, cancelHandshakeTimer ->
            runResponderSession(socket, peerKey, throttleGen, cancelHandshakeTimer)
        },
        isForegroundProvider = { foregroundActive.get() },
        onAcceptLoopBroken = { scheduleAcceptLoopRecovery() },
        onAdvertisingFailed = {
            if (started.get()) {
                if (_radioState.value == LinkRadioState.ADVERTISING_AND_SCANNING) {
                    _radioState.value = LinkRadioState.SCANNING_ONLY
                }
                if (adapterProvider()?.isEnabled == true) {
                    scheduleAcceptLoopRecovery()
                }
            }
        },
        onAcceptedConnection = {
            synchronized(lock) { acceptRecoveryAttempts = 0 }
        }
    )

    init {
        envelopeQueue.onHighPriorityEnqueued = {
            scannerController.triggerImmediateSync()
        }
    }

    fun setForegroundActive(active: Boolean) {
        if (active) {
            val prevJob = synchronized(lock) {
                val p = foregroundDebounceJob
                foregroundDebounceJob = null
                p
            }
            prevJob?.cancel()
            val prev = foregroundActive.getAndSet(true)
            if (!prev) {
                scannerController.setForegroundActive(true)
                advertiserServer.updatePowerMode(true)
            }
            if (started.get() &&
                _radioState.value == LinkRadioState.SCANNING_ONLY &&
                adapterProvider()?.isEnabled == true
            ) {
                val shouldRetry = synchronized(lock) {
                    if (acceptRecoveryJob?.isActive != true) {
                        acceptRecoveryAttempts = 0
                        true
                    } else {
                        false
                    }
                }
                if (shouldRetry) {
                    scheduleAcceptLoopRecovery()
                }
            }
        } else {
            val job = scope.launch {
                delay(BACKGROUND_DOWNGRADE_DEBOUNCE_MS)
                val prev = foregroundActive.getAndSet(false)
                if (prev) {
                    scannerController.setForegroundActive(false)
                    advertiserServer.updatePowerMode(false)
                }
            }
            synchronized(lock) {
                foregroundDebounceJob?.cancel()
                foregroundDebounceJob = job
            }
        }
    }

    fun onBluetoothDisabled() {
        stop()
    }

    fun restartAfterRadioAvailable() {
        val clearedPeers = synchronized(lifecycleLock) {
            val adapter = adapterProvider()
            if (adapter == null || !adapter.isEnabled) {
                return@synchronized stopLocked()
            }
            val state = _radioState.value
            if (state == LinkRadioState.STOPPED || state == LinkRadioState.ERROR || !started.get()) {
                startLocked(startWithSilentGap = false)
            }
            false
        }
        if (clearedPeers) {
            onVerifiedPeersChanged?.invoke(emptyList())
        }
    }

    private fun scheduleAcceptLoopRecovery() {
        if (!started.get()) return
        val capturedWipeGen: Long
        val delayMs: Long
        synchronized(lock) {
            if (acceptRecoveryJob?.isActive == true) return
            if (acceptRecoveryAttempts >= ACCEPT_RECOVERY_DELAYS_MS.size) {
                if (started.get() && _radioState.value == LinkRadioState.ADVERTISING_AND_SCANNING) {
                    _radioState.value = LinkRadioState.SCANNING_ONLY
                }
                return
            }
            delayMs = ACCEPT_RECOVERY_DELAYS_MS[acceptRecoveryAttempts]
            acceptRecoveryAttempts++
            capturedWipeGen = wipeGeneration
            acceptRecoveryJob = scope.launch {
                delay(delayMs)
                var retryNext = false
                synchronized(lifecycleLock) {
                    val genMatches = synchronized(lock) { wipeGeneration == capturedWipeGen }
                    if (!started.get() || !genMatches) return@synchronized
                    val adapter = adapterProvider() ?: return@synchronized
                    if (!adapter.isEnabled) return@synchronized
                    val beaconId = beaconRotator.currentBeaconId() ?: return@synchronized
                    val ok = advertiserServer.start(scope, beaconId)
                    if (ok) {
                        synchronized(lock) { acceptRecoveryAttempts = 0 }
                        _radioState.value = LinkRadioState.ADVERTISING_AND_SCANNING
                    } else {
                        _radioState.value = LinkRadioState.SCANNING_ONLY
                        retryNext = true
                    }
                }
                if (retryNext && started.get() && adapterProvider()?.isEnabled == true) {
                    val canChain = synchronized(lock) {
                        if (wipeGeneration == capturedWipeGen) {
                            acceptRecoveryJob = null
                            true
                        } else {
                            false
                        }
                    }
                    if (canChain) scheduleAcceptLoopRecovery()
                }
            }
        }
    }

    fun start(startWithSilentGap: Boolean = false) = synchronized(lifecycleLock) {
        startLocked(startWithSilentGap)
    }

    private fun startLocked(startWithSilentGap: Boolean) {
        if (!started.compareAndSet(false, true)) return
        synchronized(lock) { acceptRecoveryAttempts = 0 }
        _radioState.value = LinkRadioState.STARTING

        val adapter = adapterProvider()
        if (adapter == null || !adapter.isEnabled) {
            _radioState.value = LinkRadioState.ERROR
            started.set(false)
            return
        }

        if (!startWithSilentGap) {
            scannerController.start(scope)
            scannerStarted.set(true)
        } else {
            scannerStarted.set(false)
        }
        beaconRotator.start(
            scope = scope,
            onStopAdvertising = {
                synchronized(lifecycleLock) {
                    if (!started.get()) return@synchronized
                    advertiserServer.stop()
                }
            },
            onStartAdvertising = { beaconId ->
                var scheduleRecovery = false
                synchronized(lifecycleLock) {
                    if (!started.get() || adapterProvider()?.isEnabled != true) return@synchronized
                    if (scannerStarted.compareAndSet(false, true)) {
                        scannerController.start(scope)
                    }
                    val ok = advertiserServer.start(scope, beaconId)
                    _radioState.value = if (ok) {
                        synchronized(lock) { acceptRecoveryAttempts = 0 }
                        LinkRadioState.ADVERTISING_AND_SCANNING
                    } else {
                        scheduleRecovery = true
                        LinkRadioState.SCANNING_ONLY
                    }
                }
                if (scheduleRecovery && started.get() && adapterProvider()?.isEnabled == true) {
                    scheduleAcceptLoopRecovery()
                }
            },
            onSilentGapChanged = { inGap ->
                synchronized(lifecycleLock) {
                    if (inGap && started.get()) {
                        _radioState.value = LinkRadioState.SILENT_GAP
                    }
                }
            },
            startWithSilentGap = startWithSilentGap
        )
    }

    fun stop() {
        val hadPeers = synchronized(lifecycleLock) {
            stopLocked()
        }
        if (hadPeers) {
            onVerifiedPeersChanged?.invoke(emptyList())
        }
    }

    private fun stopLocked(): Boolean {
        val recoveryToCancel: Job?
        synchronized(lock) {
            recoveryToCancel = acceptRecoveryJob
            acceptRecoveryJob = null
            acceptRecoveryAttempts = 0
        }
        recoveryToCancel?.cancel()
        if (!started.compareAndSet(true, false)) {
            scannerStarted.set(false)
            _radioState.value = LinkRadioState.STOPPED
            return clearVisiblePeersLocked()
        }
        val socketsToClose: List<BluetoothSocket>
        synchronized(lock) {
            socketsToClose = activeOutboundSockets.toList()
            activeOutboundSockets.clear()
            activeConnections.clear()
            _connectedPeers.value = emptySet()
        }
        beaconRotator.stopNow()
        scannerController.stop()
        scannerStarted.set(false)
        advertiserServer.stop()
        socketsToClose.forEach { closeQuietly(it) }
        linksJob.cancelChildren()
        val hadPeers = clearVisiblePeersLocked()
        _radioState.value = LinkRadioState.STOPPED
        return hadPeers
    }

    private fun clearVisiblePeersLocked(): Boolean = synchronized(lock) {
        val hadPeers = _verifiedPeers.value.isNotEmpty() || peerRegistry.activePeers().isNotEmpty()
        peerRegistry.clear()
        _verifiedPeers.value = emptyList()
        hadPeers
    }

    fun wipeAndRotate(): Boolean = synchronized(lifecycleLock) {
        val socketsToClose: List<BluetoothSocket>
        val recoveryToCancel: Job?
        synchronized(lock) {
            wipeGeneration++
            recoveryToCancel = acceptRecoveryJob
            acceptRecoveryJob = null
            acceptRecoveryAttempts = 0
            socketsToClose = activeOutboundSockets.toList()
            activeOutboundSockets.clear()
            activeConnections.clear()
            _connectedPeers.value = emptySet()
        }
        recoveryToCancel?.cancel()
        advertiserServer.stop()
        if (started.get()) {
            scannerController.stop()
            scannerStarted.set(false)
        }
        socketsToClose.forEach { closeQuietly(it) }
        linksJob.cancelChildren()
        throttle.clear()
        peerRegistry.clear()
        scannerController.clearAll()
        val queueWiped = envelopeQueue.wipe()
        _verifiedPeers.value = emptyList()
        onVerifiedPeersChanged?.invoke(emptyList())
        if (started.get()) {
            beaconRotator.rotateNow()
        }
        queueWiped
    }

    fun refreshVerifiedPeers() {
        val changed: List<VerifiedNearbyPeer>? = synchronized(lock) {
            val active = if (!started.get()) emptyList() else peerRegistry.activePeers()
            val prev = _verifiedPeers.value
            _verifiedPeers.value = active
            if (active != prev) active else null
        }
        if (changed != null) {
            onVerifiedPeersChanged?.invoke(changed)
        }
    }

    fun enqueueLocalEnvelope(envelope: app.kyrn.link.sync.StoredEnvelope): Boolean =
        envelopeQueue.enqueueLocal(envelope, clockSec())

    fun enqueueLocalEnvelopeResult(
        envelope: app.kyrn.link.sync.StoredEnvelope,
        isLocal: Boolean = true
    ): EnqueueOutcome =
        envelopeQueue.enqueueLocalResult(envelope, clockSec(), isLocal = isLocal)

    private fun handleCandidate(candidate: BeaconCandidate) {
        if (!started.get()) return
        val device = candidate.device ?: return
        val signer = signerProvider() ?: return
        if (!throttle.canAttemptHandshake(candidate.deviceKey)) {
            scannerController.recordDialFailure(candidate.beaconIdHex)
            return
        }
        val linkPermit = throttle.acquireLinkPermit(candidate.deviceKey) ?: return
        val throttleGen = throttle.currentGeneration()

        val sessionWipeGen = synchronized(lock) { wipeGeneration }
        linksScope.launch {
            var socket: BluetoothSocket? = null
            var handshakePermit: LinkHandshakeThrottle.HandshakePermit? = null
            var handshakeSucceeded = false
            var channel: LinkCipherChannel? = null
            var connectedPeerId: String? = null
            var connectTimerJob: Job? = null
            var handshakeTimerJob: Job? = null
            var burstTimerJob: Job? = null
            try {
                if (synchronized(lock) { wipeGeneration != sessionWipeGen } || !isActive) return@launch
                val s = createInsecureL2cap(device, candidate.psm) ?: return@launch
                socket = s
                val tracked = synchronized(lock) {
                    if (wipeGeneration != sessionWipeGen || !started.get()) {
                        false
                    } else {
                        activeOutboundSockets.add(s)
                        true
                    }
                }
                if (!tracked) {
                    closeQuietly(s)
                    return@launch
                }
                coroutineContext[Job]?.invokeOnCompletion { closeQuietly(s) }

                val connectDone = AtomicBoolean(false)
                connectTimerJob = launch {
                    delay(LinkCryptoConstants.OUTBOUND_CONNECT_TIMEOUT_MS)
                    if (connectDone.compareAndSet(false, true)) {
                        closeQuietly(s)
                    }
                }
                val connected = connectSocket(s)
                val wonRace = connectDone.compareAndSet(false, true)
                connectTimerJob.cancel()
                if (!connected || !wonRace) {
                    if (synchronized(lock) { wipeGeneration == sessionWipeGen }) {
                        scannerController.recordDialFailure(candidate.beaconIdHex)
                    }
                    return@launch
                }

                handshakePermit = throttle.acquireHandshakePermit(candidate.deviceKey)
                if (handshakePermit == null) {
                    if (synchronized(lock) { wipeGeneration == sessionWipeGen }) {
                        scannerController.recordDialFailure(candidate.beaconIdHex)
                    }
                    return@launch
                }
                handshakeTimerJob = launch {
                    delay(LinkCryptoConstants.HANDSHAKE_TIMEOUT_MS)
                    closeQuietly(s)
                }
                burstTimerJob = launch {
                    delay(LinkCryptoConstants.BURST_TIMEOUT_MS)
                    closeQuietly(s)
                }

                val sessionKeys = LinkHandshake.initiate(s.inputStream, s.outputStream)
                handshakeSucceeded = true
                handshakePermit.release(succeeded = true)

                val ch = try {
                    LinkCipherChannel(s.inputStream, s.outputStream, sessionKeys)
                } finally {
                    sessionKeys.destroy()
                }
                channel = ch
                val hello = LinkHello.exchangeAndVerifyHello(
                    channel = ch,
                    localRole = LinkRole.INITIATOR,
                    transcriptHash = ch.transcriptHash,
                    signer = signer,
                    capabilities = capabilitiesProvider(),
                    nickname = nicknameProvider(),
                    unixTsSec = clockSec()
                )
                handshakeTimerJob.cancel()
                if (throttle.currentGeneration() != throttleGen) return@launch
                if (!isActive) return@launch
                val registeredPeer = synchronized(lock) {
                    if (wipeGeneration != sessionWipeGen) null
                    else {
                        val p = peerRegistry.register(hello)
                        activeConnections.add(p.peerId)
                        _connectedPeers.value = activeConnections.toSet()
                        p
                    }
                } ?: return@launch

                connectedPeerId = registeredPeer.peerId
                if (synchronized(lock) { wipeGeneration != sessionWipeGen } || !isActive) return@launch
                refreshVerifiedPeers()
                onVerifiedPeerConnected?.invoke(registeredPeer)

                if (synchronized(lock) { wipeGeneration != sessionWipeGen } || !isActive) return@launch
                val callbacks = sessionCallbacksFactory?.invoke(registeredPeer) ?: syncCallbacksProvider()
                val graceTxIds = pendingGraceTxIdsProvider?.invoke(registeredPeer.peerId).orEmpty()
                val summary = syncEngine.runSession(
                    channel = ch,
                    localRole = LinkRole.INITIATOR,
                    callbacks = callbacks,
                    graceTxIdsToWait = graceTxIds,
                    remotePeerId = registeredPeer.peerId
                )
                if (summary.abortedByViolation) {
                    throttle.recordFailure(candidate.deviceKey, throttleGen)
                    if (synchronized(lock) { wipeGeneration == sessionWipeGen }) {
                        scannerController.recordZeroNewBurst(candidate.beaconIdHex)
                    }
                } else {
                    throttle.recordHelloVerified(candidate.deviceKey, throttleGen)
                    if (!summary.timedOut && summary.totalNewEnvelopes == 0 &&
                        synchronized(lock) { wipeGeneration == sessionWipeGen }
                    ) {
                        scannerController.recordZeroNewBurst(candidate.beaconIdHex)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                if (handshakeSucceeded) {
                    throttle.recordFailure(candidate.deviceKey, throttleGen)
                }
                if (synchronized(lock) { wipeGeneration == sessionWipeGen }) {
                    scannerController.recordDialFailure(candidate.beaconIdHex)
                }
            } finally {
                connectTimerJob?.cancel()
                handshakeTimerJob?.cancel()
                burstTimerJob?.cancel()
                handshakePermit?.release(succeeded = handshakeSucceeded)
                try {
                    channel?.close()
                } catch (_: Exception) {
                }
                socket?.let { s ->
                    synchronized(lock) { activeOutboundSockets.remove(s) }
                    closeQuietly(s)
                }
                connectedPeerId?.let { removeConnectedPeer(it) }
                linkPermit.close()
                refreshVerifiedPeers()
            }
        }
    }

    private suspend fun runResponderSession(
        socket: BluetoothSocket,
        peerKey: String,
        throttleGen: Long,
        cancelHandshakeTimer: () -> Unit
    ) {
        val sessionWipeGen = synchronized(lock) { wipeGeneration }
        var channel: LinkCipherChannel? = null
        var connectedPeerId: String? = null
        var handshakeCompleted = false
        try {
            if (synchronized(lock) { wipeGeneration != sessionWipeGen } || !coroutineContext.isActive) return
            val signer = signerProvider() ?: return
            val sessionKeys = LinkHandshake.respond(
                input = socket.inputStream,
                output = socket.outputStream,
                throttle = throttle,
                peerKey = peerKey
            )
            handshakeCompleted = true
            val ch = try {
                LinkCipherChannel(socket.inputStream, socket.outputStream, sessionKeys)
            } finally {
                sessionKeys.destroy()
            }
            channel = ch
            val hello = LinkHello.exchangeAndVerifyHello(
                channel = ch,
                localRole = LinkRole.RESPONDER,
                transcriptHash = ch.transcriptHash,
                signer = signer,
                capabilities = capabilitiesProvider(),
                nickname = nicknameProvider(),
                unixTsSec = clockSec()
            )
            cancelHandshakeTimer()
            if (throttle.currentGeneration() != throttleGen) return
            if (!coroutineContext.isActive) return
            val registeredPeer = synchronized(lock) {
                if (wipeGeneration != sessionWipeGen) null
                else {
                    val p = peerRegistry.register(hello)
                    activeConnections.add(p.peerId)
                    _connectedPeers.value = activeConnections.toSet()
                    p
                }
            } ?: return

            connectedPeerId = registeredPeer.peerId
            if (synchronized(lock) { wipeGeneration != sessionWipeGen } || !coroutineContext.isActive) return
            refreshVerifiedPeers()
            onVerifiedPeerConnected?.invoke(registeredPeer)

            if (synchronized(lock) { wipeGeneration != sessionWipeGen } || !coroutineContext.isActive) return
            val callbacks = sessionCallbacksFactory?.invoke(registeredPeer) ?: syncCallbacksProvider()
            val summary = syncEngine.runSession(
                channel = ch,
                localRole = LinkRole.RESPONDER,
                callbacks = callbacks,
                remotePeerId = registeredPeer.peerId
            )
            if (summary.abortedByViolation) {
                throttle.recordFailure(peerKey, throttleGen)
            } else {
                throttle.recordHelloVerified(peerKey, throttleGen)
                if (!summary.timedOut &&
                    summary.totalNewEnvelopes == 0 &&
                    synchronized(lock) { wipeGeneration == sessionWipeGen }
                ) {
                    scannerController.recordInboundZeroNewSync(peerKey)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            if (handshakeCompleted) {
                throttle.recordFailure(peerKey, throttleGen)
            }
        } finally {
            try {
                channel?.close()
            } catch (_: Exception) {
            }
            connectedPeerId?.let { removeConnectedPeer(it) }
            refreshVerifiedPeers()
        }
    }

    @SuppressLint("MissingPermission")
    private fun createInsecureL2cap(device: android.bluetooth.BluetoothDevice, psm: Int): BluetoothSocket? {
        if (psm !in BleBeaconCodec.MIN_LE_PSM..BleBeaconCodec.MAX_LE_PSM) return null
        return try {
            device.createInsecureL2capChannel(psm)
        } catch (_: SecurityException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectSocket(socket: BluetoothSocket): Boolean = try {
        socket.connect()
        true
    } catch (_: SecurityException) {
        false
    } catch (_: IOException) {
        false
    }

    private fun addConnectedPeer(peerId: String) {
        synchronized(lock) {
            activeConnections.add(peerId)
            _connectedPeers.value = activeConnections.toSet()
        }
    }

    private fun removeConnectedPeer(peerId: String) {
        synchronized(lock) {
            activeConnections.remove(peerId)
            _connectedPeers.value = activeConnections.toSet()
        }
    }

    private fun closeQuietly(socket: BluetoothSocket) {
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private val ACCEPT_RECOVERY_DELAYS_MS = longArrayOf(1_500L, 3_000L, 6_000L, 15_000L)
        private const val BACKGROUND_DOWNGRADE_DEBOUNCE_MS = 1_500L
    }
}
