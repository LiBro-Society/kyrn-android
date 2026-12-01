package com.bitchat.android.service

import android.content.Context
import com.bitchat.android.mesh.BluetoothMeshService
import com.bitchat.android.mesh.UnifiedMeshService
import com.bitchat.android.model.RoutedPacket
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.sync.GossipSyncManager

/**
 * Process-wide holder to share a single BluetoothMeshService instance
 * between the foreground service and UI (MainActivity/ViewModels).
 */
object MeshServiceHolder {
    private const val TAG = "MeshServiceHolder"
    @Volatile
    var sharedGossipSyncManager: GossipSyncManager? = null
        private set

    private val activeGossipOwners = mutableSetOf<String>()

    @Synchronized
    fun setGossipManager(
        mgr: GossipSyncManager,
        signer: (BitchatPacket) -> BitchatPacket
    ) {
        val previous = sharedGossipSyncManager
        if (previous !== mgr) {
            try { previous?.stop() } catch (_: Exception) { }
        }
        sharedGossipSyncManager = mgr
        mgr.delegate = TransportGossipDelegate(signer)
        if (activeGossipOwners.isNotEmpty()) {
            mgr.start()
        }
    }

    @Synchronized
    fun startSharedGossip(owner: String) {
        val wasIdle = activeGossipOwners.isEmpty()
        activeGossipOwners.add(owner)
        if (wasIdle) {
            sharedGossipSyncManager?.start()
        }
    }

    @Synchronized
    fun stopSharedGossip(owner: String) {
        activeGossipOwners.remove(owner)
        if (activeGossipOwners.isEmpty()) {
            sharedGossipSyncManager?.stop()
        }
    }

    private class TransportGossipDelegate(
        private val signer: (BitchatPacket) -> BitchatPacket
    ) : GossipSyncManager.Delegate {
        override fun sendPacket(packet: BitchatPacket) {
            TransportBridgeService.broadcastFromLocal(RoutedPacket(packet))
        }

        override fun sendPacketToPeer(peerID: String, packet: BitchatPacket) {
            TransportBridgeService.sendToPeerFromLocal(peerID, packet)
        }

        override fun signPacketForBroadcast(packet: BitchatPacket): BitchatPacket {
            return signer(packet)
        }
    }

    @Volatile
    var meshService: BluetoothMeshService? = null
        private set

    @Volatile
    var unifiedMeshService: UnifiedMeshService? = null
        private set

    interface RecreationListener {
        fun onMeshServiceRecreated(
            bluetoothMeshService: BluetoothMeshService,
            unifiedMeshService: UnifiedMeshService
        )
    }

    private val recreationListeners: MutableSet<RecreationListener> =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<RecreationListener, Boolean>())

    fun addRecreationListener(listener: RecreationListener) {
        synchronized(recreationListeners) { recreationListeners.add(listener) }
    }

    fun removeRecreationListener(listener: RecreationListener) {
        synchronized(recreationListeners) { recreationListeners.remove(listener) }
    }

    /**
     * Tells registered listeners (e.g. MainActivity) about a mesh instance created outside
     * [wipeAndRecreateIfRunning], so none keeps a reference to the stopped pre-wipe instance.
     * [except] is skipped (the caller that already re-pointed itself).
     */
    fun notifyRecreated(
        bluetoothMeshService: BluetoothMeshService,
        unifiedMeshService: UnifiedMeshService,
        except: RecreationListener? = null
    ) {
        val listeners = synchronized(recreationListeners) { recreationListeners.toList() }
        listeners.forEach { listener ->
            if (listener === except) return@forEach
            try {
                listener.onMeshServiceRecreated(bluetoothMeshService, unifiedMeshService)
            } catch (_: Exception) { }
        }
    }

    /** Returns the active unified mesh service without creating one. */
    fun tryGetMeshService(): com.bitchat.android.mesh.MeshService? = unifiedMeshService

    private val wipeLock = Any()

    /**
     * Wipes active mesh service caches and persistent identity if running, clears the holder,
     * and recreates a fresh mesh service with rotated keys when a service was active.
     * Safe to invoke off the main thread; serialized via [wipeLock].
     */
    /**
     * [wasRunning]: a mesh instance existed and was recreated. [encryptionCleared]: the running
     * instance confirmed its Noise/Ed25519 identity wipe (true when nothing was running).
     */
    data class WipeRecreateResult(val wasRunning: Boolean, val encryptionCleared: Boolean)

    /**
     * @param preserveAccountKeys true on account switch / restore. The running instance's own
     *   identity wipe (`clearAllEncryptionData` -> Noise `clearIdentityData`) empties the whole
     *   `bitchat_identity` file, which also holds the NEW account key and wallet seed that were just
     *   stored. So it is skipped, and [clearPersistentIdentity] must remove the mesh keys itself while
     *   keeping the account keys. The old instance and its in-memory keys are discarded either way.
     */
    fun wipeAndRecreateIfRunning(
        context: Context,
        preserveAccountKeys: Boolean,
        clearPersistentIdentity: () -> Unit
    ): WipeRecreateResult {
        val app = context.applicationContext
        val previousDelegate: com.bitchat.android.mesh.MeshDelegate?
        val recreated: Pair<BluetoothMeshService, UnifiedMeshService>?
        var encryptionCleared = true
        synchronized(wipeLock) {
            val existingUnified: UnifiedMeshService?
            val existingBle: BluetoothMeshService?
            synchronized(this) {
                existingUnified = unifiedMeshService
                existingBle = meshService
                previousDelegate = existingUnified?.delegate
            }
            val wasRunning = existingUnified != null || existingBle != null
            if (existingUnified != null) {
                try { existingUnified.stopImmediatelyForWipe() } catch (_: Exception) { }
                try { existingUnified.clearAllInternalData() } catch (_: Exception) { }
                if (!preserveAccountKeys) {
                    encryptionCleared = try { existingUnified.clearAllEncryptionData() } catch (_: Exception) { false }
                }
                // The old instance is discarded; drop its live Noise sessions and sweeper too.
                try { existingUnified.shutdownEncryptionForWipe() } catch (_: Exception) { }
            } else if (existingBle != null) {
                try { existingBle.stopImmediatelyForWipe() } catch (_: Exception) { }
                try { existingBle.clearAllInternalData() } catch (_: Exception) { }
                if (!preserveAccountKeys) {
                    encryptionCleared = try { existingBle.clearAllEncryptionData() } catch (_: Exception) { false }
                }
                try { existingBle.shutdownEncryptionForWipe() } catch (_: Exception) { }
            }
            try { com.bitchat.android.mesh.MeshCustodyDatabase.getInstance(app).clearAll() } catch (_: Exception) { }
            clearPersistentIdentity()
            if (!wasRunning) return WipeRecreateResult(wasRunning = false, encryptionCleared = encryptionCleared)

            clear()
            val freshBle = getOrCreate(app)
            val freshUnified = getUnifiedOrCreate(app)
            recreated = freshBle to freshUnified
        }
        val (freshBle, freshUnified) = checkNotNull(recreated)
        val listeners = synchronized(recreationListeners) { recreationListeners.toList() }
        if (listeners.isNotEmpty()) {
            listeners.forEach { listener ->
                try {
                    listener.onMeshServiceRecreated(freshBle, freshUnified)
                } catch (_: Exception) { }
            }
        } else if (previousDelegate != null) {
            try { freshUnified.delegate = previousDelegate } catch (_: Exception) { }
        }
        try { freshUnified.startServices() } catch (_: Exception) { }
        try { freshUnified.sendBroadcastAnnounce() } catch (_: Exception) { }
        return WipeRecreateResult(wasRunning = true, encryptionCleared = encryptionCleared)
    }

    @Synchronized
    fun getOrCreate(context: Context): BluetoothMeshService {
        val existing = meshService
        if (existing != null) {
            // If the existing instance is healthy, reuse it; otherwise, replace it.
            return try {
                if (existing.isReusable()) {
                    android.util.Log.d(TAG, "Reusing existing BluetoothMeshService instance")
                    existing
                } else {
                    android.util.Log.w(TAG, "Existing BluetoothMeshService not reusable; replacing with a fresh instance")
                    // Best-effort stop before replacing
                    try { existing.stopServices() } catch (e: Exception) {
                        android.util.Log.w(TAG, "Error while stopping non-reusable instance: ${e.message}")
                    }
                    val created = BluetoothMeshService(context.applicationContext)
                    android.util.Log.i(TAG, "Created new BluetoothMeshService (replacement)")
                    meshService = created
                    unifiedMeshService = null
                    created
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Error checking service reusability; creating new instance: ${e.message}")
                val created = BluetoothMeshService(context.applicationContext)
                meshService = created
                unifiedMeshService = null
                created
            }
        }
        val created = BluetoothMeshService(context.applicationContext)
        android.util.Log.i(TAG, "Created new BluetoothMeshService (no existing instance)")
        meshService = created
        unifiedMeshService = null
        return created
    }

    @Synchronized
    fun getUnifiedOrCreate(context: Context): UnifiedMeshService {
        val bluetooth = getOrCreate(context)
        val existing = unifiedMeshService
        if (existing != null) {
            existing.refreshDelegates()
            return existing
        }
        val created = UnifiedMeshService(context.applicationContext, bluetooth)
        unifiedMeshService = created
        android.util.Log.i(TAG, "Created new UnifiedMeshService")
        return created
    }

    @Synchronized
    fun attach(service: BluetoothMeshService) {
        android.util.Log.d(TAG, "Attaching BluetoothMeshService to holder")
        meshService = service
        unifiedMeshService = null
    }

    @Synchronized
    fun clear() {
        android.util.Log.d(TAG, "Clearing BluetoothMeshService from holder")
        try { sharedGossipSyncManager?.clear() } catch (_: Exception) { }
        try { sharedGossipSyncManager?.stop() } catch (_: Exception) { }
        sharedGossipSyncManager = null
        activeGossipOwners.clear()
        meshService = null
        unifiedMeshService = null
    }
}
