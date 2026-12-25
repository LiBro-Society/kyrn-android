package app.kyrn.update

import android.content.Context
import android.content.SharedPreferences
import app.kyrn.BuildConfig
import app.kyrn.net.HttpClientProvider
import app.kyrn.services.KyrnPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream

interface UpdateStore {
    fun isEnabled(): Boolean
    fun setEnabled(enabled: Boolean)
    fun lastCheckedAtMs(): Long
    fun setLastCheckedAtMs(timeMs: Long)
    fun dismissedVersion(): String?
    fun setDismissedVersion(versionTag: String?)
    fun cachedRelease(): LatestRelease?
    fun setCachedRelease(release: LatestRelease?)
}

class InMemoryUpdateStore(
    enabled: Boolean = true,
    lastCheckedAtMs: Long = 0L,
    dismissedVersion: String? = null,
    cachedRelease: LatestRelease? = null
) : UpdateStore {
    private val lock = Any()
    private var enabledValue: Boolean = enabled
    private var lastCheckedValue: Long = lastCheckedAtMs
    private var dismissedValue: String? = dismissedVersion
    private var cachedReleaseValue: LatestRelease? = cachedRelease

    override fun isEnabled(): Boolean = synchronized(lock) { enabledValue }

    override fun setEnabled(enabled: Boolean) {
        synchronized(lock) { enabledValue = enabled }
    }

    override fun lastCheckedAtMs(): Long = synchronized(lock) { lastCheckedValue }

    override fun setLastCheckedAtMs(timeMs: Long) {
        synchronized(lock) { lastCheckedValue = timeMs }
    }

    override fun dismissedVersion(): String? = synchronized(lock) { dismissedValue }

    override fun setDismissedVersion(versionTag: String?) {
        synchronized(lock) { dismissedValue = versionTag }
    }

    override fun cachedRelease(): LatestRelease? = synchronized(lock) { cachedReleaseValue }

    override fun setCachedRelease(release: LatestRelease?) {
        synchronized(lock) { cachedReleaseValue = release }
    }
}

class SharedPreferencesUpdateStore internal constructor(
    private val prefsProvider: () -> SharedPreferences
) : UpdateStore {
    constructor(context: Context) : this(
        { KyrnPrefs.shell(context.applicationContext ?: context) }
    )

    override fun isEnabled(): Boolean = try {
        prefsProvider().getBoolean(KEY_ENABLED, true)
    } catch (_: Exception) {
        true
    }

    override fun setEnabled(enabled: Boolean) {
        try {
            prefsProvider().edit().putBoolean(KEY_ENABLED, enabled).apply()
        } catch (_: Exception) {
        }
    }

    override fun lastCheckedAtMs(): Long = try {
        prefsProvider().getLong(KEY_LAST_CHECKED_AT_MS, 0L)
    } catch (_: Exception) {
        0L
    }

    override fun setLastCheckedAtMs(timeMs: Long) {
        try {
            prefsProvider().edit().putLong(KEY_LAST_CHECKED_AT_MS, timeMs).apply()
        } catch (_: Exception) {
        }
    }

    override fun dismissedVersion(): String? = try {
        prefsProvider().getString(KEY_DISMISSED_VERSION, null)
    } catch (_: Exception) {
        null
    }

    override fun setDismissedVersion(versionTag: String?) {
        try {
            val editor = prefsProvider().edit()
            if (versionTag != null) editor.putString(KEY_DISMISSED_VERSION, versionTag)
            else editor.remove(KEY_DISMISSED_VERSION)
            editor.apply()
        } catch (_: Exception) {
        }
    }

    override fun cachedRelease(): LatestRelease? = try {
        val p = prefsProvider()
        val version = UpdateCheck.parseVersion(p.getString(KEY_CACHED_TAG, null))
        val url = p.getString(KEY_CACHED_URL, null)?.trim()
        val isSecurity = p.getBoolean(KEY_CACHED_SECURITY, false)
        if (version != null && url != null && UpdateCheck.isAllowedReleaseUrl(url)) {
            LatestRelease(version = version, htmlUrl = url, isSecurityImportant = isSecurity)
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    override fun setCachedRelease(release: LatestRelease?) {
        try {
            val editor = prefsProvider().edit()
            if (release != null) {
                editor.putString(KEY_CACHED_TAG, release.version.displayTag)
                editor.putString(KEY_CACHED_URL, release.htmlUrl)
                editor.putBoolean(KEY_CACHED_SECURITY, release.isSecurityImportant)
            } else {
                editor.remove(KEY_CACHED_TAG)
                editor.remove(KEY_CACHED_URL)
                editor.remove(KEY_CACHED_SECURITY)
            }
            editor.apply()
        } catch (_: Exception) {
        }
    }

    companion object {
        const val KEY_ENABLED: String = "update_check_enabled"
        const val KEY_LAST_CHECKED_AT_MS: String = "update_last_checked_at_ms"
        const val KEY_DISMISSED_VERSION: String = "update_dismissed_version"
        const val KEY_CACHED_TAG: String = "update_cached_tag"
        const val KEY_CACHED_URL: String = "update_cached_url"
        const val KEY_CACHED_SECURITY: String = "update_cached_security"
    }
}

class UpdateChecker(
    private val store: UpdateStore,
    private val currentVersionName: String = BuildConfig.VERSION_NAME,
    private val clientProvider: () -> OkHttpClient = { HttpClientProvider.httpClient() },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val releaseUrl: String = UpdateCheck.LATEST_RELEASE_URL,
    private val checkIntervalMs: Long = UpdateCheck.CHECK_INTERVAL_MS
) {
    private val mutex = Mutex()
    private val stateLock = Any()
    private val clientLock = Any()

    @Volatile
    private var lastBaseClient: OkHttpClient? = null
    @Volatile
    private var derivedClient: OkHttpClient? = null

    private var hydrated: Boolean = false
    private var enabledState: Boolean = true
    private var enabledOverride: Boolean? = null
    private var lastCheckedAtMsState: Long = 0L
    private var dismissedVersionState: String? = null
    private var dismissedOverride: String? = null
    private var cachedReleaseState: LatestRelease? = null

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _banner = MutableStateFlow<UpdateBannerModel?>(null)
    val banner: StateFlow<UpdateBannerModel?> = _banner.asStateFlow()

    private sealed class FetchResult {
        data class Valid(val release: LatestRelease) : FetchResult()
        data object Ignored : FetchResult()
        data object Failed : FetchResult()
    }

    suspend fun load(): UpdateBannerModel? = withContext(ioDispatcher) {
        synchronized(stateLock) {
            hydrateLocked()
            recomputeBannerLocked()
        }
    }

    suspend fun checkIfDue(): UpdateBannerModel? = mutex.withLock {
        val now = clock()
        val shouldFetch = withContext(ioDispatcher) {
            synchronized(stateLock) {
                hydrateLocked()
                if (!enabledState) {
                    _banner.value = null
                    return@synchronized false
                }
                if (!UpdateCheck.shouldCheck(
                        enabled = enabledState,
                        lastCheckedAtMs = lastCheckedAtMsState,
                        nowMs = now,
                        intervalMs = checkIntervalMs
                    )
                ) {
                    recomputeBannerLocked()
                    return@synchronized false
                }
                lastCheckedAtMsState = now
                try {
                    store.setLastCheckedAtMs(now)
                } catch (_: Exception) {
                }
                true
            }
        }
        if (!shouldFetch) return@withLock _banner.value

        val outcome = fetchLatestRelease()

        withContext(ioDispatcher) {
            synchronized(stateLock) {
                when (outcome) {
                    is FetchResult.Valid -> {
                        cachedReleaseState = outcome.release
                        try {
                            store.setCachedRelease(outcome.release)
                        } catch (_: Exception) {
                        }
                    }

                    FetchResult.Ignored -> {
                        cachedReleaseState = null
                        try {
                            store.setCachedRelease(null)
                        } catch (_: Exception) {
                        }
                    }

                    FetchResult.Failed -> Unit
                }
                recomputeBannerLocked()
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        setEnabledInMemory(enabled)
        persistEnabled()
    }

    fun dismiss(version: AppVersion) {
        dismissInMemory(version)
        persistDismissed()
    }

    internal fun setEnabledInMemory(enabled: Boolean) {
        synchronized(stateLock) {
            enabledOverride = enabled
            enabledState = enabled
            _enabled.value = enabled
            recomputeBannerLocked()
        }
    }

    internal fun persistEnabled() {
        val valueToWrite = synchronized(stateLock) {
            enabledOverride ?: enabledState
        }
        try {
            store.setEnabled(valueToWrite)
        } catch (_: Exception) {
        }
    }

    internal fun dismissInMemory(version: AppVersion) {
        synchronized(stateLock) {
            val tag = version.displayTag
            dismissedOverride = tag
            dismissedVersionState = tag
            recomputeBannerLocked()
        }
    }

    internal fun persistDismissed() {
        val tagToWrite = synchronized(stateLock) {
            dismissedOverride ?: dismissedVersionState
        }
        try {
            store.setDismissedVersion(tagToWrite)
        } catch (_: Exception) {
        }
    }

    private fun hydrateLocked() {
        if (hydrated) return
        val storedEnabled = try { store.isEnabled() } catch (_: Exception) { true }
        val storedLastChecked = try { store.lastCheckedAtMs() } catch (_: Exception) { 0L }
        val storedDismissed = try { store.dismissedVersion() } catch (_: Exception) { null }
        val storedRelease = try { store.cachedRelease() } catch (_: Exception) { null }

        enabledState = enabledOverride ?: storedEnabled
        lastCheckedAtMsState = storedLastChecked
        dismissedVersionState = dismissedOverride ?: storedDismissed
        cachedReleaseState = storedRelease
        _enabled.value = enabledState
        hydrated = true
    }

    private fun recomputeBannerLocked(): UpdateBannerModel? {
        val next = if (!enabledState) {
            null
        } else {
            UpdateCheck.bannerFor(
                release = cachedReleaseState,
                currentVersionName = currentVersionName,
                dismissedVersion = dismissedVersionState
            )
        }
        _banner.value = next
        return next
    }

    private suspend fun fetchLatestRelease(): FetchResult = withContext(ioDispatcher) {
        try {
            val request = Request.Builder()
                .url(releaseUrl)
                .get()
                .build()
            httpClient().newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext FetchResult.Failed
                val body = readBoundedUtf8(response, UpdateCheck.MAX_RESPONSE_BYTES)
                    ?: return@withContext FetchResult.Failed
                val parsed = UpdateCheck.parseReleaseJson(body)
                if (parsed != null) FetchResult.Valid(parsed) else FetchResult.Ignored
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            FetchResult.Failed
        }
    }

    private fun httpClient(): OkHttpClient {
        val base = clientProvider()
        val cachedBase = lastBaseClient
        val cachedDerived = derivedClient
        if (cachedBase === base && cachedDerived != null) return cachedDerived
        return synchronized(clientLock) {
            val b = clientProvider()
            val d = derivedClient
            if (lastBaseClient === b && d != null) {
                d
            } else {
                b.newBuilder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
                    .also {
                        lastBaseClient = b
                        derivedClient = it
                    }
            }
        }
    }

    private fun readBoundedUtf8(response: Response, maxBytes: Int): String? {
        val contentLength = response.body.contentLength()
        if (contentLength > maxBytes.toLong()) return null
        val input = response.body.byteStream()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }
}

object UpdateRuntime {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> }
    )
    private val lock = Any()
    @Volatile
    private var checker: UpdateChecker? = null

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _banner = MutableStateFlow<UpdateBannerModel?>(null)
    val banner: StateFlow<UpdateBannerModel?> = _banner.asStateFlow()

    private fun getOrCreate(context: Context): UpdateChecker {
        checker?.let { return it }
        return synchronized(lock) {
            checker ?: UpdateChecker(
                store = SharedPreferencesUpdateStore(context.applicationContext)
            ).also { created ->
                checker = created
                scope.launch {
                    created.enabled.collect { _enabled.value = it }
                }
                scope.launch {
                    created.banner.collect { _banner.value = it }
                }
            }
        }
    }

    fun load(context: Context) {
        val instance = getOrCreate(context)
        scope.launch { instance.load() }
    }

    fun onAppResume(context: Context) {
        val instance = getOrCreate(context)
        scope.launch { instance.checkIfDue() }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val instance = getOrCreate(context)
        instance.setEnabledInMemory(enabled)
        _enabled.value = instance.enabled.value
        _banner.value = instance.banner.value
        scope.launch { instance.persistEnabled() }
    }

    fun dismiss(context: Context, version: AppVersion) {
        val instance = getOrCreate(context)
        _banner.value = null
        instance.dismissInMemory(version)
        scope.launch { instance.persistDismissed() }
    }
}
