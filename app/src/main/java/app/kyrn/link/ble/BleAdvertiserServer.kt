package app.kyrn.link.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import app.kyrn.link.crypto.LinkCryptoConstants
import app.kyrn.link.crypto.LinkHandshakeThrottle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException

class BleAdvertiserServer(
    private val adapterProvider: () -> BluetoothAdapter?,
    private val throttle: LinkHandshakeThrottle,
    private val onAcceptedSocket: suspend (
        socket: BluetoothSocket,
        peerKey: String,
        throttleGeneration: Long,
        cancelHandshakeTimer: () -> Unit
    ) -> Unit,
    private val handshakeTimeoutMs: Long = LinkCryptoConstants.HANDSHAKE_TIMEOUT_MS,
    private val burstTimeoutMs: Long = LinkCryptoConstants.BURST_TIMEOUT_MS,
    private val isForegroundProvider: () -> Boolean = { false },
    private val onAcceptLoopBroken: (() -> Unit)? = null,
    private val onAdvertisingFailed: (() -> Unit)? = null,
    private val onAcceptedConnection: (() -> Unit)? = null
) {
    private val lock = Any()
    private var serverSocket: BluetoothServerSocket? = null
    private var acceptJob: Job? = null
    private var retryJob: Job? = null
    private var powerModeJob: Job? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var activeAdvertiser: BluetoothLeAdvertiser? = null
    private var activeScope: CoroutineScope? = null
    private var activeBeaconId: ByteArray? = null
    private var activeForegroundMode: Boolean = false
    private var desiredForegroundMode: Boolean = false
    private var activeGeneration: Long = 0L
    private val activeClientSockets = LinkedHashSet<BluetoothSocket>()

    @Volatile
    var currentPsm: Int? = null
        private set

    private val _isAdvertising = MutableStateFlow(false)
    val isAdvertising: StateFlow<Boolean> = _isAdvertising.asStateFlow()

    @SuppressLint("MissingPermission")
    fun start(scope: CoroutineScope, beaconId: ByteArray): Boolean {
        stop()
        val adapter = adapterProvider() ?: return false
        if (!adapter.isEnabled) return false
        val advertiser = try {
            adapter.bluetoothLeAdvertiser
        } catch (_: SecurityException) {
            return false
        } catch (_: IllegalStateException) {
            return false
        } ?: return false

        val server = try {
            adapter.listenUsingInsecureL2capChannel()
        } catch (_: SecurityException) {
            return false
        } catch (_: IllegalStateException) {
            return false
        } catch (_: IOException) {
            return false
        }

        val psm = server.psm
        if (psm !in BleBeaconCodec.MIN_LE_PSM..BleBeaconCodec.MAX_LE_PSM) {
            closeQuietly(server)
            return false
        }

        val foreground = isForegroundProvider()
        val beaconCopy = beaconId.copyOf()
        val gen: Long
        synchronized(lock) {
            gen = ++activeGeneration
            serverSocket = server
            currentPsm = psm
            activeAdvertiser = advertiser
            activeScope = scope
            activeBeaconId = beaconCopy
            activeForegroundMode = foreground
            desiredForegroundMode = foreground
        }

        val advStarted = startPlatformAdvertising(
            scope = scope,
            advertiser = advertiser,
            psm = psm,
            beaconId = beaconCopy,
            foreground = foreground,
            gen = gen,
            attempt = 0
        )

        if (!advStarted) {
            stop()
            return false
        }

        val job = scope.launch(Dispatchers.IO) {
            acceptLoop(this, server, gen)
        }
        synchronized(lock) {
            acceptJob = job
        }
        return true
    }

    @SuppressLint("MissingPermission")
    fun updatePowerMode(foreground: Boolean) {
        val scope: CoroutineScope
        val psm: Int
        val beaconId: ByteArray
        val gen: Long
        val oldAdvertiser: BluetoothLeAdvertiser?
        val oldCallback: AdvertiseCallback?
        val oldRetry: Job?
        val oldPowerJob: Job?

        synchronized(lock) {
            if (serverSocket == null || desiredForegroundMode == foreground) return
            desiredForegroundMode = foreground
            scope = activeScope ?: return
            psm = currentPsm ?: return
            beaconId = activeBeaconId?.copyOf() ?: return
            gen = ++activeGeneration
            oldAdvertiser = activeAdvertiser
            oldCallback = advertiseCallback
            advertiseCallback = null
            oldRetry = retryJob
            retryJob = null
            oldPowerJob = powerModeJob
            powerModeJob = null
        }

        oldRetry?.cancel()
        oldPowerJob?.cancel()
        val job = scope.launch(Dispatchers.IO) {
            if (oldAdvertiser != null && oldCallback != null) {
                try {
                    oldAdvertiser.stopAdvertising(oldCallback)
                } catch (_: SecurityException) {
                } catch (_: Exception) {
                }
            }
            delay(POWER_MODE_SETTLE_DELAY_MS)
            val adapter = adapterProvider() ?: return@launch
            if (!adapter.isEnabled) return@launch
            val advertiser = try {
                adapter.bluetoothLeAdvertiser
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalStateException) {
                null
            } ?: return@launch

            val stillCurrent = synchronized(lock) {
                if (activeGeneration != gen || serverSocket == null) {
                    false
                } else {
                    activeAdvertiser = advertiser
                    activeForegroundMode = foreground
                    true
                }
            }
            if (!stillCurrent) return@launch
            val started = startPlatformAdvertising(
                scope = scope,
                advertiser = advertiser,
                psm = psm,
                beaconId = beaconId,
                foreground = foreground,
                gen = gen,
                attempt = 0
            )
            if (!started) {
                onAdvertisingFailed?.invoke()
            }
        }
        synchronized(lock) {
            if (activeGeneration == gen) {
                powerModeJob = job
            } else {
                job.cancel()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startPlatformAdvertising(
        scope: CoroutineScope,
        advertiser: BluetoothLeAdvertiser,
        psm: Int,
        beaconId: ByteArray,
        foreground: Boolean,
        gen: Long,
        attempt: Int
    ): Boolean {
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(
                if (foreground) {
                    AdvertiseSettings.ADVERTISE_MODE_BALANCED
                } else {
                    AdvertiseSettings.ADVERTISE_MODE_LOW_POWER
                }
            )
            .setTxPowerLevel(
                if (foreground) {
                    AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM
                } else {
                    AdvertiseSettings.ADVERTISE_TX_POWER_LOW
                }
            )
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val primaryData = BleBeaconCodec.buildPrimaryAdvertiseData()
        val scanResponse = BleBeaconCodec.buildScanResponseAdvertiseData(psm, beaconId)

        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                val stillCurrent = synchronized(lock) { activeGeneration == gen && serverSocket != null }
                if (stillCurrent) {
                    _isAdvertising.value = true
                }
            }

            override fun onStartFailure(errorCode: Int) {
                val retryable = errorCode != ADVERTISE_FAILED_FEATURE_UNSUPPORTED &&
                    errorCode != ADVERTISE_FAILED_DATA_TOO_LARGE
                val shouldRetry = synchronized(lock) {
                    if (activeGeneration != gen || serverSocket == null) {
                        false
                    } else {
                        _isAdvertising.value = false
                        retryable && attempt < ADV_RETRY_DELAYS_MS.size
                    }
                }
                if (shouldRetry) {
                    val delayMs = ADV_RETRY_DELAYS_MS[attempt]
                    val nextJob = scope.launch(Dispatchers.IO) {
                        delay(delayMs)
                        val adapter = adapterProvider() ?: return@launch
                        if (!adapter.isEnabled) return@launch
                        val nextAdv = try {
                            adapter.bluetoothLeAdvertiser
                        } catch (_: SecurityException) {
                            null
                        } catch (_: IllegalStateException) {
                            null
                        } ?: return@launch
                        val stillValid = synchronized(lock) {
                            if (activeGeneration != gen || serverSocket == null) {
                                false
                            } else {
                                activeAdvertiser = nextAdv
                                true
                            }
                        }
                        if (!stillValid) return@launch
                        val ok = startPlatformAdvertising(
                            scope = scope,
                            advertiser = nextAdv,
                            psm = psm,
                            beaconId = beaconId,
                            foreground = isForegroundProvider(),
                            gen = gen,
                            attempt = attempt + 1
                        )
                        if (!ok) {
                            onAdvertisingFailed?.invoke()
                        }
                    }
                    synchronized(lock) {
                        if (activeGeneration == gen) {
                            retryJob?.cancel()
                            retryJob = nextJob
                        } else {
                            nextJob.cancel()
                        }
                    }
                } else {
                    val stillActive = synchronized(lock) { activeGeneration == gen && serverSocket != null }
                    if (stillActive) {
                        onAdvertisingFailed?.invoke()
                    }
                }
            }
        }

        synchronized(lock) {
            if (activeGeneration != gen || serverSocket == null) return false
            advertiseCallback = callback
        }

        return try {
            advertiser.startAdvertising(settings, primaryData, scanResponse, callback)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        val jobToCancel: Job?
        val retryToCancel: Job?
        val powerJobToCancel: Job?
        val serverToClose: BluetoothServerSocket?
        val advertiser: BluetoothLeAdvertiser?
        val callback: AdvertiseCallback?
        val socketsToClose: List<BluetoothSocket>

        synchronized(lock) {
            activeGeneration++
            jobToCancel = acceptJob
            acceptJob = null
            retryToCancel = retryJob
            retryJob = null
            powerJobToCancel = powerModeJob
            powerModeJob = null
            serverToClose = serverSocket
            serverSocket = null
            currentPsm = null
            activeScope = null
            activeBeaconId = null
            advertiser = activeAdvertiser
            activeAdvertiser = null
            callback = advertiseCallback
            advertiseCallback = null
            socketsToClose = ArrayList(activeClientSockets)
            activeClientSockets.clear()
        }

        _isAdvertising.value = false
        powerJobToCancel?.cancel()
        retryToCancel?.cancel()
        jobToCancel?.cancel()
        if (advertiser != null && callback != null) {
            try {
                advertiser.stopAdvertising(callback)
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }
        if (serverToClose != null) {
            closeQuietly(serverToClose)
        }
        for (s in socketsToClose) {
            closeQuietly(s)
        }
    }

    private suspend fun acceptLoop(scope: CoroutineScope, server: BluetoothServerSocket, gen: Long) {
        var exitedUnexpectedly = false
        while (scope.isActive) {
            val socket = try {
                server.accept()
            } catch (_: IOException) {
                exitedUnexpectedly = synchronized(lock) { serverSocket === server && scope.isActive }
                break
            } catch (_: SecurityException) {
                break
            } ?: break

            val stillActiveBeforePermit = synchronized(lock) { serverSocket === server && scope.isActive }
            if (!stillActiveBeforePermit) {
                closeQuietly(socket)
                break
            }
            onAcceptedConnection?.invoke()

            val peerKey = extractPeerKey(socket)
            val linkPermit = throttle.acquireLinkPermit(peerKey)
            if (linkPermit == null) {
                closeQuietly(socket)
                continue
            }
            val throttleGen = throttle.currentGeneration()
            val registered = synchronized(lock) {
                if (serverSocket !== server || !scope.isActive) {
                    false
                } else {
                    activeClientSockets.add(socket)
                    true
                }
            }
            if (!registered) {
                linkPermit.close()
                closeQuietly(socket)
                break
            }

            scope.launch(Dispatchers.IO) {
                val handshakeTimer = launch {
                    delay(handshakeTimeoutMs)
                    closeQuietly(socket)
                }
                val burstTimer = launch {
                    delay(burstTimeoutMs)
                    closeQuietly(socket)
                }
                try {
                    onAcceptedSocket(socket, peerKey, throttleGen) {
                        handshakeTimer.cancel()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    throttle.recordFailure(peerKey, throttleGen)
                } finally {
                    handshakeTimer.cancel()
                    burstTimer.cancel()
                    closeQuietly(socket)
                    synchronized(lock) {
                        activeClientSockets.remove(socket)
                    }
                    linkPermit.close()
                }
            }
        }
        if (exitedUnexpectedly && synchronized(lock) { serverSocket === server && activeGeneration >= gen }) {
            val adapter = adapterProvider()
            if (adapter != null && adapter.isEnabled) {
                onAcceptLoopBroken?.invoke()
            }
        }
    }

    companion object {
        private val ADV_RETRY_DELAYS_MS = longArrayOf(1_500L, 3_000L, 6_000L)
        private const val POWER_MODE_SETTLE_DELAY_MS = 150L
    }

    @SuppressLint("MissingPermission")
    private fun extractPeerKey(socket: BluetoothSocket): String {
        val raw = try {
            socket.remoteDevice?.address
        } catch (_: SecurityException) {
            null
        }
        return raw?.takeIf { it.isNotBlank() } ?: "unknown-l2cap"
    }

    private fun closeQuietly(socket: BluetoothSocket) {
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    private fun closeQuietly(server: BluetoothServerSocket) {
        try {
            server.close()
        } catch (_: Exception) {
        }
    }
}
