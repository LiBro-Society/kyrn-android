package com.bitchat.android.mesh

import android.bluetooth.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import com.bitchat.android.model.RoutedPacket
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.util.toHexString
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Power-optimized Bluetooth connection manager with comprehensive memory management
 * Integrates with PowerManager for adaptive power consumption
 * Coordinates smaller, focused components for better maintainability
 */
class BluetoothConnectionManager(
    private val context: Context, 
    private val myPeerID: String,
    private val fragmentManager: FragmentManager? = null
) {
    
    companion object {
        private const val TAG = "BluetoothConnectionManager"
    }
    
    // Core Bluetooth components
    private val appContext: Context = context.applicationContext
    private val bluetoothManager: BluetoothManager = 
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter
    
    // Power management
    private val powerManager = PowerManager.getInstance(context.applicationContext)
    
    // Coroutines
    private val connectionScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    
    // Component managers
    private val permissionManager = BluetoothPermissionManager(context)
    private val connectionTracker = BluetoothConnectionTracker(connectionScope, powerManager)
    private val packetBroadcaster = BluetoothPacketBroadcaster(connectionScope, connectionTracker, fragmentManager, myPeerID)
    
    // Delegate for component managers to call back to main manager
    private val componentDelegate = object : BluetoothConnectionManagerDelegate {
        override fun onPacketReceived(
            packet: BitchatPacket,
            peerID: String,
            device: BluetoothDevice?,
            ingressLinkID: String
        ) {
            device?.let { bluetoothDevice ->
                connectionTracker.recordLinkActivity(bluetoothDevice.address)
                // Get current RSSI for this device and update if available
                val currentRSSI = connectionTracker.getBestRSSI(bluetoothDevice.address)
                if (currentRSSI != null) {
                    delegate?.onRSSIUpdated(bluetoothDevice.address, currentRSSI)
                }
            }

            if (peerID == myPeerID) return // Ignore messages from self

            delegate?.onPacketReceived(packet, peerID, device, ingressLinkID)
        }
        
        override fun onDeviceConnected(device: BluetoothDevice) {
            // Trigger limit enforcement immediately upon any new connection
            enforceStrictLimits()
            delegate?.onDeviceConnected(device)
        }

        override fun onDeviceDisconnected(device: BluetoothDevice, linkID: String?, peerID: String?) {
            packetBroadcaster.onLinkDisconnected(device.address, linkID)
            if (isActive && peerID != null) {
                powerManager.onDirectPeerLost()
            }
            delegate?.onDeviceDisconnected(device, linkID, peerID)
        }

        override fun onGattClientWriteComplete(deviceAddress: String, linkID: String, status: Int) {
            connectionTracker.recordLinkActivity(deviceAddress)
            packetBroadcaster.onGattClientWriteComplete(deviceAddress, linkID, status)
        }

        override fun onGattServerNotificationComplete(deviceAddress: String, linkID: String?, status: Int) {
            connectionTracker.recordLinkActivity(deviceAddress)
            packetBroadcaster.onGattServerNotificationComplete(deviceAddress, linkID, status)
        }
        
        override fun onRSSIUpdated(deviceAddress: String, rssi: Int) {
            delegate?.onRSSIUpdated(deviceAddress, rssi)
        }
    }
    
    private val serverManager = BluetoothGattServerManager(
        context, connectionScope, connectionTracker, permissionManager, powerManager, componentDelegate, myPeerID
    )
    private val clientManager = BluetoothGattClientManager(
        context, connectionScope, connectionTracker, permissionManager, powerManager, componentDelegate
    )
    
    // Service state
    @Volatile private var isActive = false
    @Volatile private var lastAppliedProfile: PowerManager.RuntimePerformanceProfile? = null
    private val bluetoothStateController = BluetoothAdapterStateController(
        scope = connectionScope,
        isAdapterEnabled = ::isBluetoothAdapterEnabled,
        onStartTransport = { startTransportInternal() },
        onStopTransport = { preserveScanWindow -> stopTransportInternal(preserveScanWindow) },
        onBluetoothReturned = { powerManager.triggerRediscoveryBurst("bluetooth-on") }
    )
    
    // Delegate for callbacks
    var delegate: BluetoothConnectionManagerDelegate? = null
    
    // Public property for address-peer mapping
    val addressPeerMap get() = connectionTracker.addressPeerMap

    fun observePeerIfCurrent(deviceAddress: String, linkID: String, peerID: String): Boolean =
        connectionTracker.observePeerIfCurrent(deviceAddress, linkID, peerID)

    fun getCurrentLinkID(deviceAddress: String): String? =
        connectionTracker.getCurrentLinkID(deviceAddress)

    private fun isBleTransportEnabled(): Boolean {
        return try {
            com.bitchat.android.ui.debug.DebugSettingsManager.getInstance().bleEnabled.value
        } catch (_: Exception) {
            try { com.bitchat.android.ui.debug.DebugPreferenceManager.getBleEnabled(true) } catch (_: Exception) { true }
        }
    }

    private fun isGattServerEnabled(): Boolean {
        return isBleTransportEnabled() &&
            (try { com.bitchat.android.ui.debug.DebugSettingsManager.getInstance().gattServerEnabled.value } catch (_: Exception) { true })
    }

    private fun isGattClientEnabled(): Boolean {
        return isBleTransportEnabled() &&
            (try { com.bitchat.android.ui.debug.DebugSettingsManager.getInstance().gattClientEnabled.value } catch (_: Exception) { true })
    }

    init {
        connectionTracker.onMaintenanceSweepCallback = { prunedIds ->
            onMaintenanceSweep(prunedIds)
        }
        connectionScope.launch {
            powerManager.profile.collect { profile ->
                if (!isActive || !isBleTransportEnabled()) return@collect
                val previous = lastAppliedProfile
                val modeChanged = previous != null && previous.mode != profile.mode
                val bleChanged = previous == null ||
                    previous.ble != profile.ble ||
                    previous.mode != profile.mode
                if (!modeChanged && !bleChanged) return@collect
                lastAppliedProfile = profile

                if (modeChanged && isGattServerEnabled()) {
                    serverManager.restartAdvertising()
                }
                if (bleChanged) {
                    clientManager.applyPowerProfile(profile)
                }
            }
        }
        // Observe debug settings to enforce role state while active
        try {
            val dbg = com.bitchat.android.ui.debug.DebugSettingsManager.getInstance()
            // Master transport enable/disable
            connectionScope.launch {
                dbg.bleEnabled.collect { enabled ->
                    if (enabled) return@collect
                    if (isActive) {
                        disableTransport()
                    }
                }
            }
            // Role enable/disable
            connectionScope.launch {
                dbg.gattServerEnabled.collect { enabled ->
                    if (!isActive) return@collect
                    if (enabled && isBleTransportEnabled()) startServer() else stopServer()
                }
            }
            connectionScope.launch {
                dbg.gattClientEnabled.collect { enabled ->
                    if (!isActive) return@collect
                    if (enabled && isBleTransportEnabled()) startClient() else stopClient()
                }
            }
            
            // Centralized limit enforcement on any setting change
            connectionScope.launch {
                combine(
                    dbg.maxConnectionsOverall,
                    dbg.maxServerConnections,
                    dbg.maxClientConnections
                ) { _, _, _ -> 
                    // We don't need the values here, we just need to trigger enforcement
                    Unit 
                }.collect {
                    if (isActive) {
                        enforceStrictLimits()
                    }
                }
            }
        } catch (_: Exception) { }
    }
    
    private fun onMaintenanceSweep(prunedIds: List<String>) {
        if (!isActive || !isBleTransportEnabled()) return
        clientManager.onReconnectSweep(prunedIds)
        val dueKeepalives = connectionTracker.reconnectPolicy.consumeDueKeepalives()
        if (dueKeepalives.isNotEmpty()) {
            delegate?.onKeepalivesDue(dueKeepalives)
        }
    }

    /**
     * Centralized connection limit enforcement
     */
    private fun enforceStrictLimits() {
        if (!isActive) return
        
        try {
            val dbg = com.bitchat.android.ui.debug.DebugSettingsManager.getInstance()
            val maxOverall = dbg.maxConnectionsOverall.value
            val maxServer = dbg.maxServerConnections.value
            val maxClient = dbg.maxClientConnections.value
            
            // Get list of connections to evict to satisfy all constraints
            val toEvict = connectionTracker.getConnectionsToEvict(maxOverall, maxServer, maxClient)
            
            if (toEvict.isNotEmpty()) {
                Log.i(TAG, "Enforcing limits (max: $maxOverall, s: $maxServer, c: $maxClient) - evicting ${toEvict.size} connections")
                
                toEvict.forEach { conn ->
                    if (conn.isClient) {
                        try { conn.gatt?.disconnect() } catch (_: Exception) { }
                    } else {
                        serverManager.disconnectDevice(conn.device)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error enforcing limits: ${e.message}")
        }
    }
    
    private fun isBluetoothAdapterEnabled(): Boolean = try {
        bluetoothAdapter?.isEnabled == true
    } catch (_: SecurityException) {
        false
    } catch (_: Exception) {
        false
    }

    /**
     * Whether the BLE transport is armed and waiting for Bluetooth to turn back on.
     */
    fun isWaitingForBluetooth(): Boolean = bluetoothStateController.isWaitingForBluetooth

    /**
     * Start all Bluetooth services with power optimization.
     * Registers a mesh-owned Bluetooth state listener so BLE recovers cleanly across
     * STATE_OFF / STATE_ON even when no Activity is alive, and waits for STATE_ON if
     * started while Bluetooth is off.
     */
    fun startServices(): Boolean {
        if (!isBleTransportEnabled()) {
            Log.i(TAG, "BLE transport disabled by debug settings; not starting Bluetooth services")
            disableTransport()
            return false
        }
        
        if (!permissionManager.hasBluetoothPermissions()) {
            Log.e(TAG, "Missing Bluetooth permissions")
            return false
        }
        
        if (bluetoothAdapter == null) {
            Log.e(TAG, "Bluetooth adapter not available")
            return false
        }

        if (!connectionScope.isActive) {
            Log.e(TAG, "BluetoothConnectionManager scope is cancelled; cannot start")
            return false
        }
        
        return try {
            bluetoothStateController.registerOn(appContext)
            bluetoothStateController.start()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Bluetooth services: ${e.message}")
            isActive = false
            false
        }
    }

    private fun startTransportInternal(): Boolean {
        if (!isBleTransportEnabled() ||
            !permissionManager.hasBluetoothPermissions() ||
            !isBluetoothAdapterEnabled()
        ) {
            return false
        }

        lastAppliedProfile = powerManager.profile.value
        isActive = true

        // Start connection tracker first
        connectionTracker.start()

        // Start power manager
        powerManager.start()

        // Start server/client based on debug settings
        val wantServer = isGattServerEnabled()
        val wantClient = isGattClientEnabled()
        var serverStarted = false
        var clientStarted = false

        if (wantServer) {
            serverStarted = serverManager.start()
            if (!serverStarted) {
                Log.w(TAG, "Failed to start server manager")
            }
        } else {
            Log.i(TAG, "GATT Server disabled by debug settings; not starting")
        }

        if (wantClient) {
            clientStarted = clientManager.start()
            if (!clientStarted) {
                Log.w(TAG, "Failed to start client manager")
            }
        } else {
            Log.i(TAG, "GATT Client disabled by debug settings; not starting")
        }

        val anyRequested = wantServer || wantClient
        val started = !anyRequested || clientStarted || serverStarted
        if (!started) {
            isActive = false
            clientManager.stopNow()
            serverManager.stopNow()
            connectionTracker.stopPreservingScanWindow()
            return false
        }

        // Right after STATE_ON the BLE advertiser can lag behind the scanner briefly; retry server once.
        if (wantServer && !serverStarted && isBluetoothAdapterEnabled()) {
            connectionScope.launch {
                delay(1_000L)
                if (isActive && isGattServerEnabled() && isBluetoothAdapterEnabled()) {
                    serverManager.start()
                }
            }
        }

        Log.i(TAG, "Bluetooth services started successfully (server=$serverStarted, client=$clientStarted)")
        return true
    }

    private fun stopTransportInternal(preserveScanWindow: Boolean) {
        val wasActive = isActive
        isActive = false
        lastAppliedProfile = null
        val disconnectedLinks = if (wasActive) {
            connectionTracker.getConnectedDevices().values.map { dc ->
                Triple(dc.device, dc.linkID, connectionTracker.addressPeerMap[dc.device.address])
            }
        } else {
            emptyList()
        }

        clientManager.stopNow()
        serverManager.stopNow()
        if (preserveScanWindow) {
            connectionTracker.stopPreservingScanWindow()
        } else {
            connectionTracker.stop()
        }

        disconnectedLinks.forEach { (device, linkID, peerID) ->
            try {
                componentDelegate.onDeviceDisconnected(device, linkID, peerID)
            } catch (_: Exception) { }
        }
    }

    /**
     * Disable BLE without cancelling this manager's coroutine scope, so it can be re-enabled.
     */
    fun disableTransport() {
        Log.i(TAG, "Disabling BLE transport")
        bluetoothStateController.unregisterFrom(appContext)
        bluetoothStateController.stop(preserveScanWindow = true)
    }
    
    /**
     * Stop all Bluetooth services with proper cleanup
     */
    fun stopServices() {
        bluetoothStateController.unregisterFrom(appContext)
        bluetoothStateController.stop(preserveScanWindow = false) {
            connectionScope.cancel()
            Log.i(TAG, "All Bluetooth services stopped")
        }
    }

    /**
     * Indicates whether this instance can be safely reused for a future start.
     * Returns false if its coroutine scope has been cancelled.
     */
    fun isReusable(): Boolean {
        return connectionScope.isActive
    }
    
    /**
     * Broadcast packet to connected devices with connection limit enforcement
     * Automatically fragments large packets to fit within BLE MTU limits
     */
    fun broadcastPacket(routed: RoutedPacket): Boolean {
        if (!isActive || !isBleTransportEnabled()) return false

        return packetBroadcaster.broadcastPacket(
            routed,
            serverManager.getGattServer(),
            serverManager.getCharacteristic()
        )
    }

    fun hasForwardLink(routed: RoutedPacket): Boolean {
        if (!isActive || !isBleTransportEnabled()) return false
        val incomingAddr = routed.relayAddress
        val senderID = routed.packet.senderID.toHexString()
        val incomingPeer = routed.peerID
        val hasServer = connectionTracker.getSubscribedDevices().any { device ->
            val mappedPeer = connectionTracker.addressPeerMap[device.address]
            device.address != incomingAddr &&
                mappedPeer != senderID &&
                (incomingPeer == null || mappedPeer != incomingPeer)
        }
        if (hasServer) return true
        return connectionTracker.getConnectedDevices().values.any { dc ->
            val addr = dc.device.address
            val mappedPeer = connectionTracker.addressPeerMap[addr]
            dc.isClient &&
                dc.gatt != null &&
                dc.characteristic != null &&
                addr != incomingAddr &&
                mappedPeer != senderID &&
                (incomingPeer == null || mappedPeer != incomingPeer)
        }
    }

    suspend fun broadcastControlPacketAndAwaitAcceptance(routed: RoutedPacket): Boolean {
        if (!isActive || !isBleTransportEnabled()) return false

        return packetBroadcaster.broadcastControlPacketAndAwaitAcceptance(
            routed,
            serverManager.getGattServer(),
            serverManager.getCharacteristic()
        )
    }

    fun sendToPeer(peerID: String, routed: RoutedPacket): Boolean {
        if (!isActive || !isBleTransportEnabled()) return false
        return packetBroadcaster.sendToPeer(
            peerID,
            routed,
            serverManager.getGattServer(),
            serverManager.getCharacteristic()
        )
    }

    fun cancelTransfer(transferId: String): Boolean {
        return packetBroadcaster.cancelTransfer(transferId)
    }

    /**
     * Send a packet directly to a specific peer, without broadcasting to others.
     */
    fun sendPacketToPeer(peerID: String, packet: BitchatPacket): Boolean {
        if (!isActive || !isBleTransportEnabled()) return false
        return packetBroadcaster.sendPacketToPeer(
            RoutedPacket(packet),
            peerID,
            serverManager.getGattServer(),
            serverManager.getCharacteristic()
        )
    }

    fun sendPacketToLink(deviceAddress: String, linkID: String, packet: BitchatPacket): Boolean {
        if (!isActive || !isBleTransportEnabled()) return false
        return packetBroadcaster.sendPacketToLink(
            RoutedPacket(packet),
            deviceAddress,
            linkID,
            serverManager.getGattServer(),
            serverManager.getCharacteristic()
        )
    }
    

    // Expose role controls for debug UI
    fun startServer() {
        if (!isActive || !isBleTransportEnabled()) return
        connectionScope.launch { if (isGattServerEnabled()) serverManager.start() }
    }
    fun stopServer() { connectionScope.launch { serverManager.stop() } }
    fun startClient() {
        if (!isActive || !isBleTransportEnabled()) return
        connectionScope.launch { if (isGattClientEnabled()) clientManager.start() }
    }
    fun stopClient() { connectionScope.launch { clientManager.stop() } }

    // Inject nickname resolver for broadcaster logs
    fun setNicknameResolver(resolver: (String) -> String?) { packetBroadcaster.setNicknameResolver(resolver) }

    // Debug snapshots for connected devices
    fun getConnectedDeviceEntries(): List<Triple<String, Boolean, Int?>> {
        return try {
            connectionTracker.getConnectedDevices().values.map { dc ->
                val rssi = if (dc.rssi != Int.MIN_VALUE) dc.rssi else null
                Triple(dc.device.address, dc.isClient, rssi)
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    // Expose local adapter address for debug UI
    fun getLocalAdapterAddress(): String? = try { bluetoothAdapter?.address } catch (e: Exception) { null }

    fun isClientConnection(address: String): Boolean? {
        return try { connectionTracker.getConnectedDevices()[address]?.isClient } catch (e: Exception) { null }
    }

    /**
     * Public: connect/disconnect helpers for debug UI
     */
    fun connectToAddress(address: String): Boolean {
        if (!isActive || !isBleTransportEnabled()) return false
        return clientManager.connectToAddress(address)
    }
    fun disconnectAddress(address: String) { connectionTracker.disconnectDevice(address) }


    // Optionally disconnect all connections (server and client)
    fun disconnectAll() {
        connectionScope.launch {
            // Stop and restart to force disconnects
            clientManager.stop()
            serverManager.stop()
            delay(200)
            if (isActive && isBleTransportEnabled()) {
                // Restart managers if service is active
                if (isGattServerEnabled()) serverManager.start()
                if (isGattClientEnabled()) clientManager.start()
            }
        }
    }


    /**
     * Get connected device count
     */
    fun getConnectedDeviceCount(): Int = connectionTracker.getConnectedDeviceCount()
    
    /**
     * Get debug information including power management
     */
    fun getDebugInfo(): String {
        return buildString {
            appendLine("=== Bluetooth Connection Manager ===")
            appendLine("Bluetooth MAC Address: ${bluetoothAdapter?.address}")
            appendLine("Active: $isActive")
            appendLine("Waiting For Bluetooth: ${isWaitingForBluetooth()}")
            appendLine("Bluetooth Enabled: ${isBluetoothAdapterEnabled()}")
            appendLine("Has Permissions: ${permissionManager.hasBluetoothPermissions()}")
            appendLine("GATT Server Active: ${serverManager.getGattServer() != null}")
            appendLine()
            appendLine(powerManager.getPowerInfo())
            appendLine()
            appendLine(connectionTracker.getDebugInfo())
        }
    }
    
}

/**
 * Delegate interface for Bluetooth connection manager callbacks
 */
interface BluetoothConnectionManagerDelegate {
    fun onPacketReceived(
        packet: BitchatPacket,
        peerID: String,
        device: BluetoothDevice?,
        ingressLinkID: String
    )
    fun onDeviceConnected(device: BluetoothDevice)
    fun onDeviceDisconnected(device: BluetoothDevice, linkID: String?, peerID: String?)
    fun onRSSIUpdated(deviceAddress: String, rssi: Int)
    fun onGattClientWriteComplete(deviceAddress: String, linkID: String, status: Int) = Unit
    fun onGattServerNotificationComplete(deviceAddress: String, linkID: String?, status: Int) = Unit
    fun onKeepalivesDue(deviceAddresses: List<String>) = Unit
}

/**
 * Owns the mesh layer's Bluetooth adapter state listener and serialized start/stop state machine.
 *
 * Lives as long as the mesh transport runs (with or without any Activity):
 * - If started while Bluetooth is off, waits for [BluetoothAdapter.STATE_ON] instead of giving up.
 * - On [BluetoothAdapter.STATE_OFF], stops scanning, advertising, and the GATT server cleanly and
 *   marks the transport as waiting for Bluetooth.
 * - On [BluetoothAdapter.STATE_ON], waits [restartDelayMs] for the Bluetooth stack to settle, then
 *   restarts the transport.
 */
internal class BluetoothAdapterStateController(
    private val scope: CoroutineScope,
    private val isAdapterEnabled: () -> Boolean,
    private val onStartTransport: suspend () -> Boolean,
    private val onStopTransport: suspend (preserveScanWindow: Boolean) -> Unit,
    private val onBluetoothReturned: () -> Unit = {},
    private val restartDelayMs: Long = BLUETOOTH_RESTART_DELAY_MS,
    private val retryBackoffMs: Long = BLUETOOTH_RETRY_BACKOFF_MS,
    private val maxStartRetries: Int = MAX_START_RETRIES
) {
    companion object {
        private const val TAG = "BluetoothAdapterState"
        const val BLUETOOTH_RESTART_DELAY_MS = 500L
        const val BLUETOOTH_RETRY_BACKOFF_MS = 1_000L
        const val MAX_START_RETRIES = 3
    }

    private val stateLock = Any()
    private val receiverLock = Any()
    private val transitionMutex = Mutex()

    @Volatile private var desiredRunning = false
    @Volatile var isWaitingForBluetooth: Boolean = false
        private set
    @Volatile var isTransportRunning: Boolean = false
        private set

    private var pendingRestartJob: Job? = null
    private var receiver: BroadcastReceiver? = null

    fun isDesiredRunning(): Boolean = desiredRunning

    fun registerOn(context: Context) {
        val appContext = context.applicationContext
        synchronized(receiverLock) {
            if (receiver != null) return
            val stateReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    onAdapterStateChanged(state)
                }
            }
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            try {
                ContextCompat.registerReceiver(
                    appContext,
                    stateReceiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                receiver = stateReceiver
            } catch (e: Exception) {
                Log.w(TAG, "Failed to register Bluetooth state receiver: ${e.message}")
            }
        }
    }

    fun unregisterFrom(context: Context) {
        val appContext = context.applicationContext
        val existing = synchronized(receiverLock) {
            receiver.also { receiver = null }
        } ?: return
        try {
            appContext.unregisterReceiver(existing)
        } catch (_: Exception) { }
    }

    fun start() {
        synchronized(stateLock) {
            desiredRunning = true
            if (!isAdapterEnabled()) {
                isWaitingForBluetooth = true
                pendingRestartJob?.cancel()
                pendingRestartJob = null
                Log.i(TAG, "Bluetooth is off; waiting for STATE_ON to start BLE transport")
                return
            }
            if (isTransportRunning && !isWaitingForBluetooth) return
            isWaitingForBluetooth = false
            pendingRestartJob?.cancel()
            pendingRestartJob = scope.launch {
                startWithRetries(fromBluetoothOn = false)
            }
        }
    }

    fun onAdapterStateChanged(state: Int) {
        when (state) {
            BluetoothAdapter.STATE_OFF -> {
                val shouldStop = synchronized(stateLock) {
                    if (!desiredRunning) return
                    isWaitingForBluetooth = true
                    pendingRestartJob?.cancel()
                    pendingRestartJob = null
                    true
                }
                if (shouldStop) {
                    Log.i(TAG, "Bluetooth turned OFF; pausing BLE transport and waiting for STATE_ON")
                    scope.launch {
                        transitionMutex.withLock {
                            if (isTransportRunning) {
                                onStopTransport(true)
                                isTransportRunning = false
                            }
                            if (desiredRunning && !isAdapterEnabled()) {
                                isWaitingForBluetooth = true
                            }
                        }
                    }
                }
            }
            BluetoothAdapter.STATE_ON -> {
                synchronized(stateLock) {
                    if (!desiredRunning) return
                    pendingRestartJob?.cancel()
                    pendingRestartJob = scope.launch {
                        delay(restartDelayMs)
                        startWithRetries(fromBluetoothOn = true)
                    }
                }
                Log.i(TAG, "Bluetooth turned ON; scheduling BLE transport restart in ${restartDelayMs}ms")
            }
            BluetoothAdapter.STATE_TURNING_OFF -> {
                Log.d(TAG, "Bluetooth turning OFF")
            }
            BluetoothAdapter.STATE_TURNING_ON -> {
                Log.d(TAG, "Bluetooth turning ON")
            }
        }
    }

    fun stop(preserveScanWindow: Boolean = false, onAfterStop: (() -> Unit)? = null) {
        synchronized(stateLock) {
            desiredRunning = false
            isWaitingForBluetooth = false
            pendingRestartJob?.cancel()
            pendingRestartJob = null
        }
        scope.launch {
            transitionMutex.withLock {
                onStopTransport(preserveScanWindow)
                isTransportRunning = false
            }
            onAfterStop?.invoke()
        }
    }

    private suspend fun startWithRetries(fromBluetoothOn: Boolean) {
        var attempt = 0
        while (true) {
            val outcome = transitionMutex.withLock {
                if (!desiredRunning) return
                if (!isAdapterEnabled()) {
                    isWaitingForBluetooth = true
                    return
                }
                if (isTransportRunning) {
                    isWaitingForBluetooth = false
                    return
                }
                if (fromBluetoothOn && attempt == 0) {
                    onBluetoothReturned()
                }
                val started = onStartTransport()
                if (started) {
                    isTransportRunning = true
                    isWaitingForBluetooth = false
                    true
                } else if (!isAdapterEnabled()) {
                    isWaitingForBluetooth = true
                    return
                } else {
                    false
                }
            }
            if (outcome) return
            attempt++
            if (attempt > maxStartRetries) {
                Log.e(TAG, "Failed to start BLE transport after $attempt attempts")
                return
            }
            delay(retryBackoffMs * attempt)
        }
    }
}
