package app.kyrn.link.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

data class BeaconCandidate(
    val deviceKey: String,
    val beaconIdHex: String,
    val psm: Int,
    val device: BluetoothDevice? = null
)

class BleScanPolicy(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val random: SecureRandom = SecureRandom(),
    private val maxScanStartsPerWindow: Int = MAX_SCAN_STARTS_PER_WINDOW,
    private val scanRateWindowMs: Long = SCAN_RATE_WINDOW_MS,
    private val restartMinMs: Long = RESTART_MIN_MS,
    private val restartMaxMs: Long = RESTART_MAX_MS,
    private val tieBreakerFallbackMs: Long = TIE_BREAKER_FALLBACK_MS,
    private val burstCooldownMs: Long = BURST_COOLDOWN_MS,
    val maxTrackedBeacons: Int = MAX_TRACKED_BEACONS
) {
    init {
        require(maxScanStartsPerWindow >= 1)
        require(scanRateWindowMs >= 1L)
        require(restartMinMs >= 1L && restartMaxMs >= restartMinMs)
        require(tieBreakerFallbackMs >= 0L)
        require(burstCooldownMs >= 0L)
        require(maxTrackedBeacons >= 1)
    }

    private data class TrackedBeacon(
        val beaconId: ByteArray,
        val beaconIdHex: String,
        var deviceKey: String,
        var psm: Int,
        var firstSeenAtMs: Long,
        var lastSeenAtMs: Long,
        var hasZeroNewCooldown: Boolean = false,
        var zeroNewCooldownUntilMs: Long = 0L,
        var hasDialFailureBackoff: Boolean = false,
        var dialFailureUntilMs: Long = 0L
    )

    private val lock = Any()
    private val scanStartTimestamps = ArrayDeque<Long>(maxScanStartsPerWindow + 1)
    private val tracked = LinkedHashMap<String, TrackedBeacon>(32, 0.75f, true)

    fun nextRestartDelayMs(): Long {
        if (restartMinMs == restartMaxMs) return restartMinMs
        val bound = (restartMaxMs - restartMinMs) + 1L
        val limit = Long.MAX_VALUE - ((Long.MAX_VALUE % bound) + 1L) % bound
        var r: Long
        do {
            r = random.nextLong() and Long.MAX_VALUE
        } while (r > limit)
        return restartMinMs + (r % bound)
    }

    fun tryAcquireScanStart(nowMs: Long = clockMs()): Boolean = synchronized(lock) {
        pruneScanWindowLocked(nowMs)
        if (scanStartTimestamps.size >= maxScanStartsPerWindow) return false
        scanStartTimestamps.addLast(nowMs)
        true
    }

    fun msUntilNextScanStartAllowed(nowMs: Long = clockMs()): Long = synchronized(lock) {
        pruneScanWindowLocked(nowMs)
        if (scanStartTimestamps.size < maxScanStartsPerWindow) return 0L
        val oldest = scanStartTimestamps.first()
        return (oldest + scanRateWindowMs - nowMs).coerceAtLeast(0L)
    }

    fun shouldInitiate(
        payload: BeaconPayload,
        deviceKey: String,
        localBeaconId: ByteArray?,
        nowMs: Long = clockMs(),
        bypassTieBreaker: Boolean = false
    ): Boolean = synchronized(lock) {
        val hex = payload.beaconIdHex
        val existing = tracked[hex]
        val entry = if (existing != null) {
            existing.deviceKey = deviceKey
            existing.psm = payload.psm
            existing.lastSeenAtMs = nowMs
            existing
        } else {
            evictIfFullLocked()
            TrackedBeacon(
                beaconId = payload.beaconId,
                beaconIdHex = hex,
                deviceKey = deviceKey,
                psm = payload.psm,
                firstSeenAtMs = nowMs,
                lastSeenAtMs = nowMs
            ).also { tracked[hex] = it }
        }

        val inZeroNewCooldown = entry.hasZeroNewCooldown && nowMs - entry.zeroNewCooldownUntilMs < 0L
        val inDialBackoff = entry.hasDialFailureBackoff && nowMs - entry.dialFailureUntilMs < 0L
        if (inZeroNewCooldown || inDialBackoff) {
            return@synchronized false
        }
        if (localBeaconId == null || localBeaconId.size != BleBeaconCodec.BEACON_ID_BYTES) {
            return@synchronized !bypassTieBreaker
        }
        val cmp = BleBeaconCodec.compareBeaconIds(localBeaconId, entry.beaconId)
        when {
            cmp == 0 -> false
            bypassTieBreaker -> true
            cmp > 0 -> true
            else -> (nowMs - entry.firstSeenAtMs) >= tieBreakerFallbackMs
        }
    }

    fun recordZeroNewBurst(beaconIdHex: String, nowMs: Long = clockMs()) = synchronized(lock) {
        val entry = tracked[beaconIdHex] ?: return@synchronized
        entry.hasZeroNewCooldown = true
        entry.zeroNewCooldownUntilMs = nowMs + burstCooldownMs
    }

    fun recordInboundSyncFromDevice(deviceKey: String, nowMs: Long = clockMs()) = synchronized(lock) {
        val target = nowMs + burstCooldownMs
        for (entry in tracked.values) {
            if (entry.deviceKey == deviceKey) {
                if (!entry.hasZeroNewCooldown || target - entry.zeroNewCooldownUntilMs > 0L) {
                    entry.hasZeroNewCooldown = true
                    entry.zeroNewCooldownUntilMs = target
                }
                entry.firstSeenAtMs = nowMs
            }
        }
    }

    fun recordDialFailure(beaconIdHex: String, nowMs: Long = clockMs()) = synchronized(lock) {
        val entry = tracked[beaconIdHex] ?: return@synchronized
        val target = nowMs + DIAL_FAILURE_BACKOFF_MS
        if (!entry.hasDialFailureBackoff || target - entry.dialFailureUntilMs > 0L) {
            entry.hasDialFailureBackoff = true
            entry.dialFailureUntilMs = target
        }
    }

    fun isInCooldown(beaconIdHex: String, nowMs: Long = clockMs()): Boolean = synchronized(lock) {
        val entry = tracked[beaconIdHex] ?: return@synchronized false
        (entry.hasZeroNewCooldown && nowMs - entry.zeroNewCooldownUntilMs < 0L) ||
            (entry.hasDialFailureBackoff && nowMs - entry.dialFailureUntilMs < 0L)
    }

    fun clearCooldowns() = synchronized(lock) {
        for (entry in tracked.values) {
            entry.hasZeroNewCooldown = false
            entry.zeroNewCooldownUntilMs = 0L
        }
    }

    fun clearAll() = synchronized(lock) {
        tracked.clear()
    }

    fun trackedBeaconCount(): Int = synchronized(lock) { tracked.size }

    internal fun currentTimeMs(): Long = clockMs()

    private fun pruneScanWindowLocked(nowMs: Long) {
        while (scanStartTimestamps.isNotEmpty()) {
            val oldest = scanStartTimestamps.first()
            if (nowMs - oldest >= scanRateWindowMs) {
                scanStartTimestamps.removeFirst()
            } else {
                break
            }
        }
    }

    private fun evictIfFullLocked() {
        while (tracked.size >= maxTrackedBeacons) {
            val iter = tracked.entries.iterator()
            if (!iter.hasNext()) break
            iter.next()
            iter.remove()
        }
    }

    companion object {
        const val RESTART_BASE_MS = 240_000L
        const val RESTART_JITTER_MS = 15_000L
        const val RESTART_MIN_MS = RESTART_BASE_MS - RESTART_JITTER_MS
        const val RESTART_MAX_MS = RESTART_BASE_MS + RESTART_JITTER_MS
        const val MAX_SCAN_STARTS_PER_WINDOW = 4
        const val SCAN_RATE_WINDOW_MS = 30_000L
        const val TIE_BREAKER_FALLBACK_MS = 6_000L
        const val BURST_COOLDOWN_MS = 30_000L
        const val DIAL_FAILURE_BACKOFF_MS = 2_000L
        const val MAX_TRACKED_BEACONS = 128
    }
}

class BleScannerController(
    private val adapterProvider: () -> BluetoothAdapter?,
    private val localBeaconIdProvider: () -> ByteArray?,
    private val onCandidateReady: (BeaconCandidate) -> Unit,
    val policy: BleScanPolicy = BleScanPolicy(),
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val recentBeaconTtlMs: Long = RECENT_BEACON_TTL_MS
) {
    private data class RecentBeaconDevice(
        val payload: BeaconPayload,
        val deviceKey: String,
        val device: BluetoothDevice?,
        val seenAtMs: Long
    )

    private val lock = Any()
    private val running = AtomicBoolean(false)
    private val foregroundActive = AtomicBoolean(false)
    private var scanSessionGen = 0L
    private var scanScope: CoroutineScope? = null
    private var scanJob: Job? = null
    private var modeSwitchJob: Job? = null
    private var retryScanJob: Job? = null
    private var activeScanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private val recentDevices = LinkedHashMap<String, RecentBeaconDevice>(32, 0.75f, true)

    fun start(scope: CoroutineScope) {
        synchronized(lock) {
            if (!running.compareAndSet(false, true)) return
            val gen = ++scanSessionGen
            scanScope = scope
            scanJob = scope.launch {
                try {
                    while (isActive && isSessionCurrent(gen)) {
                        val waitMs = policy.msUntilNextScanStartAllowed()
                        if (waitMs > 0L) {
                            delayFn(waitMs)
                            continue
                        }
                        if (!policy.tryAcquireScanStart()) {
                            delayFn(1_000L)
                            continue
                        }
                        synchronized(lock) {
                            retryScanJob?.cancel()
                            retryScanJob = null
                        }
                        startPlatformScan(gen)
                        delayFn(policy.nextRestartDelayMs())
                        if (isSessionCurrent(gen)) {
                            stopPlatformScan()
                            delayFn(SCAN_RESTART_SETTLE_DELAY_MS)
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } finally {
                    if (isSessionCurrent(gen)) {
                        stopPlatformScan()
                    }
                }
            }
        }
    }

    fun stop() {
        val jobToCancel: Job?
        val modeJobToCancel: Job?
        val retryJobToCancel: Job?
        synchronized(lock) {
            running.set(false)
            scanSessionGen++
            jobToCancel = scanJob
            scanJob = null
            modeJobToCancel = modeSwitchJob
            modeSwitchJob = null
            retryJobToCancel = retryScanJob
            retryScanJob = null
            scanScope = null
            recentDevices.clear()
        }
        modeJobToCancel?.cancel()
        retryJobToCancel?.cancel()
        jobToCancel?.cancel()
        stopPlatformScan()
    }

    fun setForegroundActive(active: Boolean) {
        val prev = foregroundActive.getAndSet(active)
        if (prev == active) return
        val scope: CoroutineScope
        val gen: Long
        synchronized(lock) {
            if (!running.get()) return
            scope = scanScope ?: return
            gen = scanSessionGen
        }
        val pendingSwitch = scope.launch {
            while (isActive && isSessionCurrent(gen)) {
                val waitMs = policy.msUntilNextScanStartAllowed()
                if (waitMs > 0L) {
                    delayFn(waitMs)
                    continue
                }
                if (!policy.tryAcquireScanStart()) {
                    delayFn(1_000L)
                    continue
                }
                if (!isSessionCurrent(gen)) break
                stopPlatformScan()
                delayFn(SCAN_RESTART_SETTLE_DELAY_MS)
                if (!isSessionCurrent(gen)) break
                startPlatformScan(gen)
                break
            }
        }
        synchronized(lock) {
            if (scanSessionGen == gen && running.get()) {
                modeSwitchJob?.cancel()
                modeSwitchJob = pendingSwitch
                retryScanJob?.cancel()
                retryScanJob = null
            } else {
                pendingSwitch.cancel()
            }
        }
    }

    fun processRawScanRecord(
        rawBytes: ByteArray?,
        deviceKey: String,
        device: BluetoothDevice? = null
    ): Boolean {
        val payload = BleBeaconCodec.parseScanRecord(rawBytes) ?: return false
        val nowMs = policy.currentTimeMs()
        synchronized(lock) {
            if (!recentDevices.containsKey(payload.beaconIdHex)) {
                var countForDevice = 0
                var oldestKeyForDevice: String? = null
                for ((k, v) in recentDevices) {
                    if (v.deviceKey == deviceKey) {
                        if (oldestKeyForDevice == null) oldestKeyForDevice = k
                        countForDevice++
                    }
                }
                if (countForDevice >= MAX_RECENT_BEACONS_PER_DEVICE && oldestKeyForDevice != null) {
                    recentDevices.remove(oldestKeyForDevice)
                }
            }
            recentDevices[payload.beaconIdHex] = RecentBeaconDevice(
                payload = payload,
                deviceKey = deviceKey,
                device = device,
                seenAtMs = nowMs
            )
            while (recentDevices.size > policy.maxTrackedBeacons) {
                val iter = recentDevices.entries.iterator()
                if (!iter.hasNext()) break
                iter.next()
                iter.remove()
            }
        }
        val initiate = policy.shouldInitiate(
            payload = payload,
            deviceKey = deviceKey,
            localBeaconId = localBeaconIdProvider(),
            nowMs = nowMs
        )
        if (initiate) {
            onCandidateReady(
                BeaconCandidate(
                    deviceKey = deviceKey,
                    beaconIdHex = payload.beaconIdHex,
                    psm = payload.psm,
                    device = device
                )
            )
        }
        return initiate
    }

    fun recordZeroNewBurst(beaconIdHex: String) {
        policy.recordZeroNewBurst(beaconIdHex)
    }

    fun recordInboundZeroNewSync(deviceKey: String) {
        policy.recordInboundSyncFromDevice(deviceKey)
    }

    fun recordDialFailure(beaconIdHex: String) {
        policy.recordDialFailure(beaconIdHex)
    }

    fun clearCooldowns() {
        policy.clearCooldowns()
    }

    fun triggerImmediateSync(): Int {
        val localId = localBeaconIdProvider() ?: return 0
        policy.clearCooldowns()
        val nowMs = policy.currentTimeMs()
        val snapshot = synchronized(lock) {
            val iter = recentDevices.entries.iterator()
            val live = ArrayList<RecentBeaconDevice>()
            while (iter.hasNext()) {
                val entry = iter.next().value
                if (nowMs - entry.seenAtMs > recentBeaconTtlMs) {
                    iter.remove()
                } else {
                    live.add(entry)
                }
            }
            live.asReversed()
        }
        var dialed = 0
        for (entry in snapshot) {
            if (dialed >= MAX_IMMEDIATE_SYNC_PEERS) break
            val shouldDial = policy.shouldInitiate(
                payload = entry.payload,
                deviceKey = entry.deviceKey,
                localBeaconId = localId,
                nowMs = nowMs,
                bypassTieBreaker = true
            )
            if (shouldDial) {
                dialed++
                onCandidateReady(
                    BeaconCandidate(
                        deviceKey = entry.deviceKey,
                        beaconIdHex = entry.payload.beaconIdHex,
                        psm = entry.payload.psm,
                        device = entry.device
                    )
                )
            }
        }
        return dialed
    }

    fun clearAll() {
        synchronized(lock) {
            recentDevices.clear()
        }
        policy.clearAll()
    }

    private fun isSessionCurrent(expectedGen: Long): Boolean = synchronized(lock) {
        running.get() && scanSessionGen == expectedGen
    }

    private fun scheduleScanFailureRetry(gen: Long, attempt: Int) {
        if (attempt >= SCAN_RETRY_DELAYS_MS.size) return
        val scope = synchronized(lock) {
            if (!running.get() || scanSessionGen != gen) return
            scanScope
        } ?: return
        val delayMs = SCAN_RETRY_DELAYS_MS[attempt]
        val job = scope.launch {
            delayFn(delayMs)
            while (isActive && isSessionCurrent(gen)) {
                val waitMs = policy.msUntilNextScanStartAllowed()
                if (waitMs > 0L) {
                    delayFn(waitMs)
                    continue
                }
                if (!policy.tryAcquireScanStart()) {
                    delayFn(1_000L)
                    continue
                }
                startPlatformScan(gen, retryAttempt = attempt + 1)
                break
            }
        }
        synchronized(lock) {
            if (running.get() && scanSessionGen == gen) {
                retryScanJob?.cancel()
                retryScanJob = job
            } else {
                job.cancel()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startPlatformScan(gen: Long, retryAttempt: Int = 0) {
        if (!isSessionCurrent(gen)) return
        val adapter = adapterProvider() ?: return
        if (!adapter.isEnabled) return
        val scanner = try {
            adapter.bluetoothLeScanner
        } catch (_: SecurityException) {
            return
        } catch (_: IllegalStateException) {
            if (adapterProvider()?.isEnabled == true) {
                scheduleScanFailureRetry(gen, retryAttempt)
            }
            return
        } ?: run {
            if (adapterProvider()?.isEnabled == true) {
                scheduleScanFailureRetry(gen, retryAttempt)
            }
            return
        }

        val filter = BleBeaconCodec.buildScanFilter()
        val scanMode = if (foregroundActive.get()) {
            ScanSettings.SCAN_MODE_BALANCED
        } else {
            ScanSettings.SCAN_MODE_LOW_POWER
        }
        val settings = ScanSettings.Builder()
            .setScanMode(scanMode)
            .setReportDelay(0L)
            .build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                if (!isSessionCurrent(gen)) return
                val r = result ?: return
                val raw = r.scanRecord?.bytes ?: return
                val key = try {
                    r.device?.address
                } catch (_: SecurityException) {
                    null
                } ?: return
                processRawScanRecord(rawBytes = raw, deviceKey = key, device = r.device)
            }

            override fun onScanFailed(errorCode: Int) {
                if (!isSessionCurrent(gen)) return
                val isCurrentCallback = synchronized(lock) { scanCallback === this }
                if (!isCurrentCallback) return
                stopPlatformScan()
                if (errorCode != SCAN_FAILED_FEATURE_UNSUPPORTED) {
                    scheduleScanFailureRetry(gen, retryAttempt)
                }
            }
        }

        val prevScanner: BluetoothLeScanner?
        val prevCallback: ScanCallback?
        val installed = synchronized(lock) {
            if (!running.get() || scanSessionGen != gen) {
                prevScanner = null
                prevCallback = null
                false
            } else {
                prevScanner = activeScanner
                prevCallback = scanCallback
                activeScanner = scanner
                scanCallback = callback
                true
            }
        }
        if (!installed) return
        if (prevScanner != null && prevCallback != null) {
            try {
                prevScanner.stopScan(prevCallback)
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }
        try {
            scanner.startScan(listOf(filter), settings, callback)
            val stillCurrent = synchronized(lock) {
                running.get() && scanSessionGen == gen && scanCallback === callback
            }
            if (!stillCurrent) {
                try {
                    scanner.stopScan(callback)
                } catch (_: SecurityException) {
                } catch (_: Exception) {
                }
            }
        } catch (_: SecurityException) {
            stopPlatformScan()
        } catch (_: IllegalArgumentException) {
            stopPlatformScan()
        } catch (_: IllegalStateException) {
            stopPlatformScan()
            if (adapterProvider()?.isEnabled == true) {
                scheduleScanFailureRetry(gen, retryAttempt)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopPlatformScan() {
        val scanner: BluetoothLeScanner?
        val callback: ScanCallback?
        synchronized(lock) {
            scanner = activeScanner
            activeScanner = null
            callback = scanCallback
            scanCallback = null
        }
        if (scanner != null && callback != null) {
            try {
                scanner.stopScan(callback)
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        const val RECENT_BEACON_TTL_MS = 60_000L
        const val MAX_IMMEDIATE_SYNC_PEERS = 4
        const val MAX_RECENT_BEACONS_PER_DEVICE = 2
        const val SCAN_RESTART_SETTLE_DELAY_MS = 150L
        private val SCAN_RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L)
    }
}
