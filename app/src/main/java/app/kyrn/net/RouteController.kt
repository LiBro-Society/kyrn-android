package app.kyrn.net

import android.app.Application
import android.content.Context
import app.kyrn.services.KyrnPrefs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicLong

enum class RouteMode {
    DIRECT,
    TOR;

    companion object {
        fun parseOrDefault(raw: String?, default: RouteMode = DIRECT): RouteMode = when (raw?.trim()?.uppercase()) {
            "TOR", "ON" -> TOR
            "DIRECT", "OFF" -> DIRECT
            else -> default
        }
    }
}

enum class RouteState {
    OFF,
    STARTING,
    BOOTSTRAPPING,
    RUNNING,
    STOPPING,
    ERROR
}

data class RouteStatus(
    val mode: RouteMode = RouteMode.DIRECT,
    val state: RouteState = RouteState.OFF,
    val socksPort: Int? = null,
    val running: Boolean = false
)

class RouteEngine(
    private val engine: ArtiEngine = KyrnArtiBridge,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onRouteChanged: () -> Unit = {}
) {
    companion object {
        internal const val KEY_ROUTE_MODE = "route_mode"
        internal const val ARTI_DATA_DIR_NAME = "kyrn_arti"
        internal const val MIN_VALID_PORT = 1
        internal const val MAX_VALID_PORT = 65_535
    }

    private val scope = CoroutineScope(ioDispatcher + SupervisorJob())
    private val mutex = Mutex()
    private val wipeEpoch = AtomicLong(0L)
    private val activeBootstrapGen = AtomicLong(0L)
    private val bootstrapGenCounter = AtomicLong(0L)
    private val bootstrapStopLock = Any()

    @Volatile
    private var appRef: Application? = null

    private val _modeFlow = MutableStateFlow(RouteMode.DIRECT)
    val modeFlow: StateFlow<RouteMode> = _modeFlow.asStateFlow()

    private val _statusFlow = MutableStateFlow(RouteStatus())
    val statusFlow: StateFlow<RouteStatus> = _statusFlow.asStateFlow()

    fun init(application: Application) {
        appRef = application
        val saved = readPersistedMode(application)
        _modeFlow.value = saved
        if (saved == RouteMode.TOR) {
            _statusFlow.value = RouteStatus(
                mode = RouteMode.TOR,
                state = RouteState.STARTING,
                socksPort = null,
                running = false
            )
            onRouteChanged()
            scope.launch { reconcileMode(application) }
        } else {
            _statusFlow.value = RouteStatus(
                mode = RouteMode.DIRECT,
                state = RouteState.OFF,
                socksPort = null,
                running = false
            )
            onRouteChanged()
        }
    }

    fun getMode(context: Context): RouteMode = readPersistedMode(context)

    fun setMode(context: Context, mode: RouteMode) {
        persistMode(context, mode)
        val changed = _modeFlow.value != mode
        _modeFlow.value = mode
        if (mode == RouteMode.TOR && !(_statusFlow.value.state == RouteState.RUNNING && engine.isReady())) {
            _statusFlow.value = RouteStatus(
                mode = RouteMode.TOR,
                state = RouteState.STARTING,
                socksPort = null,
                running = false
            )
        } else if (mode == RouteMode.DIRECT) {
            val wasActive = _statusFlow.value.running || _statusFlow.value.socksPort != null || engine.isReady()
            _statusFlow.value = RouteStatus(
                mode = RouteMode.DIRECT,
                state = if (wasActive) RouteState.STOPPING else RouteState.OFF,
                socksPort = null,
                running = false
            )
        }
        if (changed) {
            onRouteChanged()
        }
        val app = appRef ?: (context.applicationContext as? Application)
        if (app != null) {
            appRef = app
            scope.launch { reconcileMode(app) }
        }
    }

    suspend fun applyMode(application: Application, @Suppress("UNUSED_PARAMETER") mode: RouteMode) {
        reconcileMode(application)
    }

    private suspend fun reconcileMode(application: Application) {
        appRef = application
        val epoch = wipeEpoch.get()
        val bootGen = activeBootstrapGen.get()
        if (_modeFlow.value == RouteMode.DIRECT && bootGen != 0L && mutex.isLocked) {
            withContext(ioDispatcher) {
                synchronized(bootstrapStopLock) {
                    if (_modeFlow.value == RouteMode.DIRECT && activeBootstrapGen.get() == bootGen) {
                        runCatching { engine.stop() }
                    }
                }
            }
        }
        mutex.withLock {
            while (true) {
                if (wipeEpoch.get() != epoch) return@withLock
                val target = _modeFlow.value
                if (target == RouteMode.DIRECT) {
                    val needsStop = _statusFlow.value.running ||
                        _statusFlow.value.socksPort != null ||
                        _statusFlow.value.state == RouteState.STOPPING ||
                        _statusFlow.value.state == RouteState.BOOTSTRAPPING ||
                        engine.isReady()
                    if (needsStop) {
                        _statusFlow.value = RouteStatus(
                            mode = RouteMode.DIRECT,
                            state = RouteState.STOPPING,
                            socksPort = null,
                            running = false
                        )
                        onRouteChanged()
                        withContext(ioDispatcher) { runCatching { engine.stop() } }
                    }
                    if (wipeEpoch.get() != epoch) return@withLock
                    if (_modeFlow.value != RouteMode.DIRECT) continue
                    _statusFlow.value = RouteStatus(
                        mode = RouteMode.DIRECT,
                        state = RouteState.OFF,
                        socksPort = null,
                        running = false
                    )
                    onRouteChanged()
                    if (wipeEpoch.get() != epoch) return@withLock
                    if (_modeFlow.value != RouteMode.DIRECT) continue
                    return@withLock
                }

                val current = _statusFlow.value
                if (current.mode == RouteMode.TOR &&
                    current.state == RouteState.RUNNING &&
                    current.socksPort != null &&
                    engine.isReady()
                ) {
                    return@withLock
                }

                _statusFlow.value = RouteStatus(
                    mode = RouteMode.TOR,
                    state = RouteState.BOOTSTRAPPING,
                    socksPort = null,
                    running = false
                )
                onRouteChanged()

                val dataDir = artiDataDir(application)
                val myBootGen = bootstrapGenCounter.incrementAndGet()
                activeBootstrapGen.set(myBootGen)
                val assignedPort = try {
                    withContext(ioDispatcher) {
                        runCatching {
                            dataDir.mkdirs()
                            engine.start(dataDir.absolutePath)
                        }.getOrDefault(-1)
                    }
                } finally {
                    activeBootstrapGen.compareAndSet(myBootGen, 0L)
                }

                if (wipeEpoch.get() != epoch) return@withLock

                if (_modeFlow.value != RouteMode.TOR) {
                    continue
                }

                if (assignedPort in MIN_VALID_PORT..MAX_VALID_PORT && engine.isReady()) {
                    _statusFlow.value = RouteStatus(
                        mode = RouteMode.TOR,
                        state = RouteState.RUNNING,
                        socksPort = assignedPort,
                        running = true
                    )
                } else {
                    _statusFlow.value = RouteStatus(
                        mode = RouteMode.TOR,
                        state = RouteState.ERROR,
                        socksPort = null,
                        running = false
                    )
                }
                onRouteChanged()
                if (wipeEpoch.get() != epoch) return@withLock
                if (_modeFlow.value != RouteMode.TOR) continue
                return@withLock
            }
        }
    }

    suspend fun stopTemporarily() {
        wipeEpoch.incrementAndGet()
        _statusFlow.value = RouteStatus(
            mode = _modeFlow.value,
            state = RouteState.STOPPING,
            socksPort = null,
            running = false
        )
        onRouteChanged()
        withContext(ioDispatcher) { runCatching { engine.stop() } }
        mutex.withLock {
            withContext(ioDispatcher) { runCatching { engine.stop() } }
            _statusFlow.value = RouteStatus(
                mode = _modeFlow.value,
                state = RouteState.OFF,
                socksPort = null,
                running = false
            )
            onRouteChanged()
        }
    }

    suspend fun wipeTorState(context: Context): Boolean {
        wipeEpoch.incrementAndGet()
        _statusFlow.value = RouteStatus(
            mode = _modeFlow.value,
            state = RouteState.STOPPING,
            socksPort = null,
            running = false
        )
        onRouteChanged()
        withContext(ioDispatcher) {
            synchronized(bootstrapStopLock) {
                runCatching { engine.stop() }
            }
        }
        return mutex.withLock {
            val wiped = withContext(ioDispatcher) {
                val stopOk = synchronized(bootstrapStopLock) {
                    runCatching { engine.stop() == 0 }.getOrDefault(false)
                }
                val dir = artiDataDir(context)
                val dirDeleted = runCatching {
                    !dir.exists() || dir.deleteRecursively()
                }.getOrDefault(false) && !dir.exists()
                stopOk && !engine.isReady() && dirDeleted
            }
            _statusFlow.value = RouteStatus(
                mode = _modeFlow.value,
                state = RouteState.OFF,
                socksPort = null,
                running = false
            )
            onRouteChanged()
            wiped
        }
    }

    fun ensureReconciledIfIdle(application: Application) {
        appRef = application
        val current = _statusFlow.value
        if (_modeFlow.value == RouteMode.TOR &&
            (current.state == RouteState.OFF || current.state == RouteState.ERROR) &&
            !mutex.isLocked
        ) {
            scope.launch { reconcileMode(application) }
        }
    }

    fun activeSocksProxyOrNull(): InetSocketAddress? {
        if (_modeFlow.value != RouteMode.TOR) return null
        val s = _statusFlow.value
        val port = s.socksPort ?: return null
        if (s.mode != RouteMode.TOR || s.state != RouteState.RUNNING || !s.running) return null
        if (port !in MIN_VALID_PORT..MAX_VALID_PORT) return null
        if (!engine.isReady()) return null
        return InetSocketAddress.createUnresolved("127.0.0.1", port)
    }

    fun isTorRouteReady(): Boolean =
        _modeFlow.value == RouteMode.DIRECT || activeSocksProxyOrNull() != null

    fun isFailClosedBlocked(): Boolean =
        _modeFlow.value == RouteMode.TOR && activeSocksProxyOrNull() == null

    suspend fun awaitReady(timeoutMs: Long = 30_000L): Boolean {
        if (isTorRouteReady()) return true
        val done = withTimeoutOrNull(timeoutMs) {
            merge(statusFlow, modeFlow).first { isTorRouteReady() }
            true
        }
        return done == true
    }

    internal fun resetForTests() {
        _modeFlow.value = RouteMode.DIRECT
        _statusFlow.value = RouteStatus()
        appRef = null
    }

    private fun artiDataDir(context: Context): File =
        File(context.applicationContext.filesDir, ARTI_DATA_DIR_NAME)

    private fun readPersistedMode(context: Context): RouteMode = runCatching {
        val raw = KyrnPrefs.shell(context).getString(KEY_ROUTE_MODE, null)
        RouteMode.parseOrDefault(raw, RouteMode.DIRECT)
    }.getOrDefault(RouteMode.DIRECT)

    private fun persistMode(context: Context, mode: RouteMode) {
        runCatching {
            KyrnPrefs.shell(context).edit().putString(KEY_ROUTE_MODE, mode.name).apply()
        }
    }
}

object RouteController {
    private val delegate = RouteEngine(
        engine = KyrnArtiBridge,
        onRouteChanged = { runCatching { HttpClientProvider.reset() } }
    )

    val modeFlow: StateFlow<RouteMode> get() = delegate.modeFlow
    val statusFlow: StateFlow<RouteStatus> get() = delegate.statusFlow

    fun init(application: Application) = delegate.init(application)
    fun getMode(context: Context): RouteMode = delegate.getMode(context)
    fun setMode(context: Context, mode: RouteMode) = delegate.setMode(context, mode)
    suspend fun applyMode(application: Application, mode: RouteMode) = delegate.applyMode(application, mode)
    suspend fun stopTemporarily() = delegate.stopTemporarily()
    suspend fun wipeTorState(context: Context): Boolean = delegate.wipeTorState(context)
    fun ensureReconciledIfIdle(application: Application) = delegate.ensureReconciledIfIdle(application)
    fun activeSocksProxyOrNull(): InetSocketAddress? = delegate.activeSocksProxyOrNull()
    fun isTorRouteReady(): Boolean = delegate.isTorRouteReady()
    fun isFailClosedBlocked(): Boolean = delegate.isFailClosedBlocked()
    suspend fun awaitReady(timeoutMs: Long = 30_000L): Boolean = delegate.awaitReady(timeoutMs)

    internal fun resetForTests() {
        delegate.resetForTests()
        HttpClientProvider.reset()
    }
}
