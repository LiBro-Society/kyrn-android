package com.bitchat.android.feed

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.EnumMap

/**
 * Pure-Kotlin stall & failure state machine across transport lanes.
 * Watches failure bursts (3 within 10 s) and silent waits (15 s) without triggering on
 * transient single errors. Clears automatically when a lane recovers.
 */
object ConnectionAdvisor {

    enum class Lane {
        FEED_RELAYS,
        MESSAGES,
        WALLET
    }

    data class Banner(
        val lane: Lane,
        val message: String,
        val actionLabel: String,
        val turnOffTor: Boolean,
        val turnOnTor: Boolean = false
    )

    const val FAILURE_WINDOW_MS = 10_000L
    const val FAILURE_THRESHOLD = 3
    const val SILENCE_STALL_MS = 15_000L

    private data class LaneState(
        val failures: ArrayDeque<Long> = ArrayDeque(),
        var waitingSinceMs: Long? = null,
        var stalled: Boolean = false,
        var retryAction: (() -> Unit)? = null
    )

    private val lock = Any()
    private val states: MutableMap<Lane, LaneState> = EnumMap(Lane::class.java)
    private var torTurnedOffByAdvisor = false
    private var torTurnedOnByAdvisor = false
    @Volatile var torEnabledProvider: () -> Boolean = { false }

    private val _banner = MutableStateFlow<Banner?>(null)
    val banner: StateFlow<Banner?> = _banner.asStateFlow()

    private fun stateFor(lane: Lane): LaneState =
        states.getOrPut(lane) { LaneState() }

    fun onWaitStarted(
        lane: Lane,
        nowMs: Long = System.currentTimeMillis(),
        onRetry: (() -> Unit)? = null
    ) {
        synchronized(lock) {
            val s = stateFor(lane)
            if (s.waitingSinceMs == null) s.waitingSinceMs = nowMs
            if (onRetry != null) s.retryAction = onRetry
        }
    }

    fun recordFailure(
        lane: Lane,
        nowMs: Long = System.currentTimeMillis(),
        anyRelayWorking: Boolean = false,
        onRetry: (() -> Unit)? = null
    ) {
        synchronized(lock) {
            val s = stateFor(lane)
            if (onRetry != null) s.retryAction = onRetry
            if (anyRelayWorking) {
                s.failures.clear()
                s.stalled = false
                recomputeLocked()
                return
            }
            val cutoff = nowMs - FAILURE_WINDOW_MS
            while (s.failures.isNotEmpty() && s.failures.first() < cutoff) {
                s.failures.removeFirst()
            }
            s.failures.addLast(nowMs)
            if (s.failures.size >= FAILURE_THRESHOLD) {
                s.stalled = true
            }
            recomputeLocked()
        }
    }

    fun checkStall(
        nowMs: Long = System.currentTimeMillis(),
        isLaneWorking: (Lane) -> Boolean = { false }
    ) {
        synchronized(lock) {
            var changed = false
            Lane.entries.forEach { lane ->
                val s = states[lane] ?: return@forEach
                if (isLaneWorking(lane)) {
                    if (s.stalled || s.waitingSinceMs != null) {
                        s.stalled = false
                        s.waitingSinceMs = null
                        s.failures.clear()
                        changed = true
                    }
                    return@forEach
                }
                val start = s.waitingSinceMs
                if (start != null && nowMs - start >= SILENCE_STALL_MS && !s.stalled) {
                    s.stalled = true
                    changed = true
                }
            }
            if (changed) recomputeLocked()
        }
    }

    fun onWindowEnded(lane: Lane) {
        synchronized(lock) {
            val s = states[lane] ?: return
            s.waitingSinceMs = null
        }
    }

    fun recordSuccess(lane: Lane) {
        synchronized(lock) {
            val s = stateFor(lane)
            s.failures.clear()
            s.waitingSinceMs = null
            s.stalled = false
            recomputeLocked()
        }
    }

    fun performAction(
        nowMs: Long = System.currentTimeMillis(),
        enableTor: () -> Unit = {},
        disableTor: () -> Unit = {}
    ) {
        val (activeBanner, retry) = synchronized(lock) {
            val cur = _banner.value ?: return
            val s = stateFor(cur.lane)
            s.failures.clear()
            s.stalled = false
            s.waitingSinceMs = nowMs
            if (cur.turnOffTor) {
                torTurnedOffByAdvisor = true
            }
            if (cur.turnOnTor) {
                torTurnedOnByAdvisor = true
            }
            val action = s.retryAction
            recomputeLocked()
            cur to action
        }
        if (activeBanner.turnOffTor) {
            try { disableTor() } catch (_: Exception) { }
        } else if (activeBanner.turnOnTor) {
            try { enableTor() } catch (_: Exception) { }
        }
        try { retry?.invoke() } catch (_: Exception) { }
    }

    fun reset() {
        synchronized(lock) {
            states.clear()
            torTurnedOffByAdvisor = false
            torTurnedOnByAdvisor = false
            _banner.value = null
        }
    }

    private fun recomputeLocked() {
        val stalledLane = Lane.entries.firstOrNull { states[it]?.stalled == true }
        if (stalledLane == null) {
            _banner.value = null
            return
        }
        val torCurrentlyOn = try { torEnabledProvider() } catch (_: Exception) { false }
        _banner.value = when {
            torCurrentlyOn && !torTurnedOffByAdvisor -> Banner(
                lane = stalledLane,
                message = "Servers not responding over Tor.",
                actionLabel = "Turn off Tor",
                turnOffTor = true,
                turnOnTor = false
            )
            !torCurrentlyOn && !torTurnedOnByAdvisor && !torTurnedOffByAdvisor -> Banner(
                lane = stalledLane,
                message = "Can't reach servers.",
                actionLabel = "Try Tor",
                turnOffTor = false,
                turnOnTor = true
            )
            else -> Banner(
                lane = stalledLane,
                message = "Servers not responding.",
                actionLabel = "Retry",
                turnOffTor = false,
                turnOnTor = false
            )
        }
    }
}
