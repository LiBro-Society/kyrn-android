package com.bitchat.android.mesh

import java.util.ArrayDeque

/**
 * Coordinates BLE / mesh connection backoff, 15s reconnect sweeps, 30s scan restarts capped to
 * Android's 5-scans-per-30s limit, 30s link keepalives, and 90s stale target pruning.
 */
class MeshReconnectPolicy(
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    data class TargetState(
        val id: String,
        val lastSeenMs: Long,
        val lastAttemptMs: Long = 0L,
        val consecutiveFailures: Int = 0,
        val isConnected: Boolean = false,
        val lastActivityMs: Long = lastSeenMs
    )

    private val lock = Any()
    private val targets = LinkedHashMap<String, TargetState>()
    private val scanStarts = ArrayDeque<Long>()
    private var lastScanStartMs = 0L

    fun recordSeen(id: String, now: Long = nowMs()) = synchronized(lock) {
        val current = targets[id]
        if (current == null) {
            targets[id] = TargetState(id = id, lastSeenMs = now, lastActivityMs = now)
        } else {
            targets[id] = current.copy(lastSeenMs = maxOf(current.lastSeenMs, now))
        }
    }

    fun canAttemptConnect(id: String, now: Long = nowMs()): Boolean = synchronized(lock) {
        val state = targets[id] ?: return@synchronized true
        if (state.isConnected) return@synchronized false
        canAttemptLocked(state, now)
    }

    fun recordAttempt(id: String, now: Long = nowMs()): Boolean = synchronized(lock) {
        val existing = targets[id]
        if (existing != null) {
            if (existing.isConnected || !canAttemptLocked(existing, now)) {
                return@synchronized false
            }
            targets[id] = existing.copy(
                lastAttemptMs = now,
                consecutiveFailures = existing.consecutiveFailures + 1
            )
            true
        } else {
            targets[id] = TargetState(
                id = id,
                lastSeenMs = now,
                lastAttemptMs = now,
                consecutiveFailures = 1,
                isConnected = false,
                lastActivityMs = now
            )
            true
        }
    }

    fun recordSuccess(id: String, now: Long = nowMs()) = synchronized(lock) {
        val existing = targets[id]
        val seenAt = maxOf(existing?.lastSeenMs ?: 0L, now)
        targets[id] = TargetState(
            id = id,
            lastSeenMs = seenAt,
            lastAttemptMs = 0L,
            consecutiveFailures = 0,
            isConnected = true,
            lastActivityMs = now
        )
    }

    fun recordDisconnected(id: String, now: Long = nowMs()) = synchronized(lock) {
        val existing = targets[id] ?: return@synchronized
        targets[id] = existing.copy(
            isConnected = false,
            lastSeenMs = now,
            lastAttemptMs = 0L,
            consecutiveFailures = 0
        )
    }

    fun resetTarget(id: String) = synchronized(lock) {
        targets.remove(id)
        Unit
    }

    fun recordActivity(id: String, now: Long = nowMs()) = synchronized(lock) {
        val existing = targets[id] ?: return@synchronized
        if (existing.isConnected) {
            targets[id] = existing.copy(lastActivityMs = maxOf(existing.lastActivityMs, now))
        }
    }

    fun pruneStaleTargets(now: Long = nowMs()): List<String> = synchronized(lock) {
        val pruned = mutableListOf<String>()
        val it = targets.entries.iterator()
        while (it.hasNext()) {
            val (id, state) = it.next()
            if (!state.isConnected && (now - state.lastSeenMs) >= PRUNE_TIMEOUT_MS) {
                pruned += id
                it.remove()
            }
        }
        pruned
    }

    fun nextReconnectCandidates(now: Long = nowMs()): List<String> = synchronized(lock) {
        val it = targets.entries.iterator()
        while (it.hasNext()) {
            val state = it.next().value
            if (!state.isConnected && (now - state.lastSeenMs) >= PRUNE_TIMEOUT_MS) {
                it.remove()
            }
        }
        targets.values
            .filter { !it.isConnected && canAttemptLocked(it, now) }
            .sortedBy { it.lastAttemptMs }
            .map { it.id }
    }

    fun dueKeepaliveTargets(now: Long = nowMs()): List<String> = synchronized(lock) {
        targets.values
            .filter { it.isConnected && (now - it.lastActivityMs) >= KEEPALIVE_INTERVAL_MS }
            .map { it.id }
    }

    fun consumeDueKeepalives(now: Long = nowMs()): List<String> = synchronized(lock) {
        val due = mutableListOf<String>()
        targets.forEach { (id, state) ->
            if (state.isConnected && (now - state.lastActivityMs) >= KEEPALIVE_INTERVAL_MS) {
                due += id
                targets[id] = state.copy(lastActivityMs = now)
            }
        }
        due
    }

    fun tryStartScan(now: Long = nowMs()): Boolean = synchronized(lock) {
        pruneScanWindowLocked(now)
        if (scanStarts.size >= MAX_SCAN_STARTS_PER_WINDOW) {
            return@synchronized false
        }
        scanStarts.addLast(now)
        lastScanStartMs = now
        true
    }

    fun shouldRestartScan(now: Long = nowMs()): Boolean = synchronized(lock) {
        pruneScanWindowLocked(now)
        if (scanStarts.size >= MAX_SCAN_STARTS_PER_WINDOW) return@synchronized false
        lastScanStartMs == 0L || (now - lastScanStartMs) >= SCAN_RESTART_INTERVAL_MS
    }

    fun msUntilNextScanSlot(now: Long = nowMs()): Long = synchronized(lock) {
        pruneScanWindowLocked(now)
        if (scanStarts.size < MAX_SCAN_STARTS_PER_WINDOW) return@synchronized 0L
        val oldest = scanStarts.first()
        (oldest + SCAN_RATE_WINDOW_MS - now).coerceAtLeast(0L)
    }

    fun scanStartsInWindow(now: Long = nowMs()): Int = synchronized(lock) {
        pruneScanWindowLocked(now)
        scanStarts.size
    }

    fun getTargetState(id: String): TargetState? = synchronized(lock) { targets[id] }

    fun pendingTargetStates(): List<TargetState> = synchronized(lock) {
        targets.values.filter { !it.isConnected && it.consecutiveFailures > 0 }
    }

    fun clearTargets() = synchronized(lock) {
        targets.clear()
    }

    fun clear() = synchronized(lock) {
        targets.clear()
        scanStarts.clear()
        lastScanStartMs = 0L
    }

    private fun canAttemptLocked(state: TargetState, now: Long): Boolean {
        if (state.consecutiveFailures == 0 && state.lastAttemptMs == 0L) return true
        val requiredDelay = backoffDelayMs(state.consecutiveFailures)
        return (now - state.lastAttemptMs) >= requiredDelay
    }

    private fun pruneScanWindowLocked(now: Long) {
        while (scanStarts.isNotEmpty() && (now - scanStarts.first()) >= SCAN_RATE_WINDOW_MS) {
            scanStarts.removeFirst()
        }
    }

    companion object {
        const val RECONNECT_SWEEP_INTERVAL_MS = 15_000L
        const val SCAN_RESTART_INTERVAL_MS = 30_000L
        const val KEEPALIVE_INTERVAL_MS = 30_000L
        const val PRUNE_TIMEOUT_MS = 90_000L
        const val SCAN_RATE_WINDOW_MS = 30_000L
        const val MAX_SCAN_STARTS_PER_WINDOW = 5
        val BACKOFF_SCHEDULE_MS = longArrayOf(0L, 3_000L, 10_000L, 30_000L, 60_000L, 120_000L)

        fun backoffDelayMs(consecutiveFailures: Int): Long {
            if (consecutiveFailures <= 0) return BACKOFF_SCHEDULE_MS[0]
            val idx = consecutiveFailures.coerceAtMost(BACKOFF_SCHEDULE_MS.lastIndex)
            return BACKOFF_SCHEDULE_MS[idx]
        }
    }
}
