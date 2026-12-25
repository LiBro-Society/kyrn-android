package app.kyrn.link.ble

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

class BleBeaconRotator(
    private val random: SecureRandom = SecureRandom(),
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val minIntervalMs: Long = MIN_INTERVAL_MS,
    private val maxIntervalMs: Long = MAX_INTERVAL_MS,
    private val minSilentGapMs: Long = MIN_SILENT_GAP_MS,
    private val maxSilentGapMs: Long = MAX_SILENT_GAP_MS
) {
    init {
        require(minIntervalMs >= 1L && maxIntervalMs >= minIntervalMs) { "Invalid rotation interval bounds" }
        require(minSilentGapMs >= 0L && maxSilentGapMs >= minSilentGapMs) { "Invalid silent gap bounds" }
    }

    private val lock = Any()
    private val running = AtomicBoolean(false)
    private var loopJob: Job? = null
    private var savedScope: CoroutineScope? = null
    private var savedOnStop: (suspend () -> Unit)? = null
    private var savedOnStart: (suspend (ByteArray) -> Unit)? = null
    private var savedOnSilentGapChanged: ((Boolean) -> Unit)? = null
    private var activeBeacon: ByteArray? = null

    private val _activeBeaconId = MutableStateFlow<ByteArray?>(null)

    val activeBeaconId: StateFlow<ByteArray?> = _activeBeaconId.asStateFlow()

    fun currentBeaconId(): ByteArray? = synchronized(lock) { activeBeacon?.copyOf() }

    fun nextIntervalMs(): Long = uniformInclusive(minIntervalMs, maxIntervalMs)

    fun nextSilentGapMs(): Long = uniformInclusive(minSilentGapMs, maxSilentGapMs)

    fun nextBeaconId(): ByteArray = ByteArray(BleBeaconCodec.BEACON_ID_BYTES).also { random.nextBytes(it) }

    fun nowMs(): Long = clockMs()

    fun start(
        scope: CoroutineScope,
        onStopAdvertising: suspend () -> Unit,
        onStartAdvertising: suspend (beaconId: ByteArray) -> Unit,
        onSilentGapChanged: (inSilentGap: Boolean) -> Unit = {},
        startWithSilentGap: Boolean = false
    ) {
        synchronized(lock) {
            savedScope = scope
            savedOnStop = onStopAdvertising
            savedOnStart = onStartAdvertising
            savedOnSilentGapChanged = onSilentGapChanged
            running.set(true)
            launchLoopLocked(startWithSilentGap = startWithSilentGap)
        }
    }

    fun rotateNow() {
        synchronized(lock) {
            if (!running.get()) return
            launchLoopLocked(startWithSilentGap = true)
        }
    }

    fun stopNow() {
        val jobToCancel: Job?
        synchronized(lock) {
            running.set(false)
            jobToCancel = loopJob
            loopJob = null
            activeBeacon = null
            _activeBeaconId.value = null
            savedOnSilentGapChanged?.invoke(false)
        }
        jobToCancel?.cancel()
    }

    suspend fun stop() {
        val onStop: (suspend () -> Unit)?
        synchronized(lock) {
            onStop = savedOnStop
        }
        stopNow()
        try {
            onStop?.invoke()
        } catch (_: Exception) {
        }
    }

    private fun launchLoopLocked(startWithSilentGap: Boolean) {
        loopJob?.cancel()
        val scope = savedScope ?: return
        val onStop = savedOnStop ?: return
        val onStart = savedOnStart ?: return
        val onSilent = savedOnSilentGapChanged ?: {}

        loopJob = scope.launch {
            try {
                if (startWithSilentGap) {
                    setActiveBeacon(null)
                    onSilent(true)
                    onStop()
                    delayFn(nextSilentGapMs())
                    onSilent(false)
                }
                while (isActive && running.get()) {
                    val freshId = nextBeaconId()
                    setActiveBeacon(freshId)
                    onSilent(false)
                    onStart(freshId.copyOf())
                    val interval = nextIntervalMs()
                    delayFn(interval)
                    if (!isActive || !running.get()) break
                    setActiveBeacon(null)
                    onSilent(true)
                    onStop()
                    val gap = nextSilentGapMs()
                    delayFn(gap)
                    onSilent(false)
                }
            } catch (ce: CancellationException) {
                throw ce
            }
        }
    }

    private fun setActiveBeacon(id: ByteArray?) {
        synchronized(lock) {
            activeBeacon = id?.copyOf()
            _activeBeaconId.value = id?.copyOf()
        }
    }

    private fun uniformInclusive(min: Long, max: Long): Long {
        if (min == max) return min
        val bound = (max - min) + 1L
        require(bound > 0L) { "Range overflow" }
        val limit = Long.MAX_VALUE - ((Long.MAX_VALUE % bound) + 1L) % bound
        var r: Long
        do {
            r = random.nextLong() and Long.MAX_VALUE
        } while (r > limit)
        return min + (r % bound)
    }

    companion object {
        const val MIN_INTERVAL_MS = 12L * 60_000L
        const val MAX_INTERVAL_MS = 28L * 60_000L
        const val MIN_SILENT_GAP_MS = 15_000L
        const val MAX_SILENT_GAP_MS = 30_000L
    }
}
