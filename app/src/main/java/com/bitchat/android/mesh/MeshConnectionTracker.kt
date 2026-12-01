package com.bitchat.android.mesh

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Abstract base tracker for mesh connections (BLE, Wi-Fi Aware, etc.)
 * Delegates retry backoff, 15s sweep, and 90s stale-target pruning to [MeshReconnectPolicy].
 */
abstract class MeshConnectionTracker(
    private val scope: CoroutineScope,
    protected val tag: String,
    val reconnectPolicy: MeshReconnectPolicy = MeshReconnectPolicy()
) {
    companion object {
        const val CLEANUP_INTERVAL = MeshReconnectPolicy.RECONNECT_SWEEP_INTERVAL_MS
    }

    private var isActive = false
    private var maintenanceJob: Job? = null

    /**
     * Start the tracker and its single 15s maintenance sweep loop.
     */
    open fun start() {
        isActive = true
        startPeriodicCleanup()
    }

    /**
     * Stop the tracker and cancel its maintenance loop.
     */
    open fun stop() {
        isActive = false
        maintenanceJob?.cancel()
        maintenanceJob = null
        reconnectPolicy.clear()
    }

    /**
     * Pause the tracker without clearing the rolling scan-start rate-limit window, so rapid
     * Bluetooth off/on cycles still respect Android's 5-scans-per-30s cap.
     */
    open fun stopPreservingScanWindow() {
        isActive = false
        maintenanceJob?.cancel()
        maintenanceJob = null
        reconnectPolicy.clearTargets()
    }

    fun recordTargetSeen(id: String) {
        reconnectPolicy.recordSeen(id)
    }

    fun markTargetConnected(id: String) {
        reconnectPolicy.recordSuccess(id)
    }

    fun markTargetDisconnected(id: String) {
        reconnectPolicy.recordDisconnected(id)
    }

    fun recordLinkActivity(id: String) {
        reconnectPolicy.recordActivity(id)
    }

    /**
     * Check if a connection attempt is allowed for this peer/address.
     */
    fun isConnectionAttemptAllowed(id: String): Boolean {
        if (isConnected(id)) return false
        return reconnectPolicy.canAttemptConnect(id)
    }

    /**
     * Record a new connection attempt against [MeshReconnectPolicy] backoff.
     */
    fun addPendingConnection(id: String): Boolean {
        if (isConnected(id)) return false
        val allowed = reconnectPolicy.recordAttempt(id)
        if (!allowed) {
            Log.d(tag, "Connection attempt deferred by backoff for $id")
        }
        return allowed
    }

    /**
     * Clear pending retry state (e.g., when attempt aborted or superseded).
     */
    fun removePendingConnection(id: String) {
        reconnectPolicy.resetTarget(id)
    }

    protected fun pendingAttemptStates(): List<MeshReconnectPolicy.TargetState> =
        reconnectPolicy.pendingTargetStates()

    abstract fun isConnected(id: String): Boolean
    abstract fun disconnect(id: String)
    abstract fun getConnectionCount(): Int

    /**
     * Called once every [CLEANUP_INTERVAL] after stale targets have been pruned.
     */
    protected open suspend fun onMaintenanceSweep(prunedIds: List<String>) {}

    private fun startPeriodicCleanup() {
        maintenanceJob?.cancel()
        maintenanceJob = scope.launch {
            while (coroutineContext.isActive && this@MeshConnectionTracker.isActive) {
                try {
                    delay(CLEANUP_INTERVAL)
                    if (!this@MeshConnectionTracker.isActive) break

                    val pruned = reconnectPolicy.pruneStaleTargets()
                    if (pruned.isNotEmpty()) {
                        Log.d(tag, "Pruned ${pruned.size} stale targets (>90s unseen)")
                    }
                    onMaintenanceSweep(pruned)
                } catch (e: CancellationException) {
                    break
                } catch (e: Exception) {
                    Log.w(tag, "Error in periodic maintenance sweep: ${e.message}")
                }
            }
        }
    }
}
