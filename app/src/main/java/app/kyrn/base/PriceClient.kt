package app.kyrn.base

import android.content.Context
import app.kyrn.net.HttpClientProvider
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

object PriceFormat {
    private val ONE_CENT = BigDecimal("0.01")

    fun formatUsd(usd: BigDecimal): String {
        require(usd.signum() >= 0) { "USD display amount must be non-negative" }
        if (usd.signum() == 0) return "$0.00"
        if (usd.compareTo(ONE_CENT) < 0) return "<$0.01"
        return "$" + usd.setScale(2, RoundingMode.HALF_UP).toPlainString()
    }
}

data class PriceSnapshot(
    val kasUsd: BigDecimal? = null,
    val ethUsd: BigDecimal? = null,
    val kasUpdatedAtMs: Long? = null,
    val ethUpdatedAtMs: Long? = null
) {
    constructor(
        kasUsd: BigDecimal?,
        ethUsd: BigDecimal?,
        updatedAtMs: Long
    ) : this(
        kasUsd = kasUsd,
        ethUsd = ethUsd,
        kasUpdatedAtMs = if (kasUsd != null) updatedAtMs else null,
        ethUpdatedAtMs = if (ethUsd != null) updatedAtMs else null
    )

    init {
        if (kasUsd != null) require(kasUsd.signum() > 0) { "kasUsd must be positive" }
        if (ethUsd != null) require(ethUsd.signum() > 0) { "ethUsd must be positive" }
    }

    fun usdPriceFor(asset: AssetId): BigDecimal? = when (asset) {
        AssetId.USDC_BASE -> BigDecimal.ONE
        AssetId.ETH_BASE -> ethUsd
        AssetId.KAS -> kasUsd
    }

    fun usableUsdPriceFor(asset: AssetId, nowMs: Long): BigDecimal? = when (asset) {
        AssetId.USDC_BASE -> BigDecimal.ONE
        AssetId.ETH_BASE -> ethUsd?.takeIf { isUsableAt(ethUpdatedAtMs, nowMs) }
        AssetId.KAS -> kasUsd?.takeIf { isUsableAt(kasUpdatedAtMs, nowMs) }
    }

    fun isFreshFor(asset: AssetId, nowMs: Long): Boolean = when (asset) {
        AssetId.USDC_BASE -> true
        AssetId.ETH_BASE -> ethUsd != null && isFreshAt(ethUpdatedAtMs, nowMs)
        AssetId.KAS -> kasUsd != null && isFreshAt(kasUpdatedAtMs, nowMs)
    }

    fun isFullyFresh(nowMs: Long): Boolean =
        isFreshFor(AssetId.KAS, nowMs) && isFreshFor(AssetId.ETH_BASE, nowMs)

    fun pruneExpired(nowMs: Long): PriceSnapshot {
        val validKas = usableUsdPriceFor(AssetId.KAS, nowMs)
        val validEth = usableUsdPriceFor(AssetId.ETH_BASE, nowMs)
        return PriceSnapshot(
            kasUsd = validKas,
            ethUsd = validEth,
            kasUpdatedAtMs = if (validKas != null) kasUpdatedAtMs else null,
            ethUpdatedAtMs = if (validEth != null) ethUpdatedAtMs else null
        )
    }

    fun usdValueOf(amount: AssetAmount, nowMs: Long? = null): BigDecimal? {
        val price = if (nowMs != null) {
            usableUsdPriceFor(amount.asset, nowMs)
        } else {
            usdPriceFor(amount.asset)
        } ?: return null
        return amount.toBigDecimal().multiply(price)
    }

    fun formatUsd(amount: AssetAmount, nowMs: Long? = null): String? =
        usdValueOf(amount, nowMs)?.let(PriceFormat::formatUsd)

    companion object {
        internal fun isFreshAt(updatedAtMs: Long?, nowMs: Long): Boolean {
            if (updatedAtMs == null || updatedAtMs <= 0L) return false
            val age = nowMs - updatedAtMs
            return age >= 0L && age < PriceClient.FRESH_TTL_MS
        }

        internal fun isUsableAt(updatedAtMs: Long?, nowMs: Long): Boolean {
            if (updatedAtMs == null || updatedAtMs <= 0L) return false
            val age = nowMs - updatedAtMs
            return age >= 0L && age <= PriceClient.MAX_DISPLAY_AGE_MS
        }
    }
}

interface PriceCacheStore {
    fun load(): PriceSnapshot
    fun save(snapshot: PriceSnapshot)
    fun clear()
}

class InMemoryPriceCacheStore : PriceCacheStore {
    @Volatile
    private var stored: PriceSnapshot = PriceSnapshot()

    override fun load(): PriceSnapshot = stored

    override fun save(snapshot: PriceSnapshot) {
        stored = snapshot
    }

    override fun clear() {
        stored = PriceSnapshot()
    }
}

class SharedPreferencesPriceCacheStore(
    context: Context,
    private val prefsName: String = PriceClient.PREFS_NAME
) : PriceCacheStore {
    private val appContext = context.applicationContext ?: context

    private fun prefs() = appContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    override fun load(): PriceSnapshot {
        val p = prefs()
        val kasRaw = p.getString(KEY_KAS_USD, null)
        val kasAt = p.getLong(KEY_KAS_UPDATED_AT_MS, 0L)
        val kas = kasRaw?.let { PriceClient.parsePositiveUsdDecimal(it, AssetId.KAS) }
            ?.takeIf { kasAt > 0L }

        val ethRaw = p.getString(KEY_ETH_USD, null)
        val ethAt = p.getLong(KEY_ETH_UPDATED_AT_MS, 0L)
        val eth = ethRaw?.let { PriceClient.parsePositiveUsdDecimal(it, AssetId.ETH_BASE) }
            ?.takeIf { ethAt > 0L }

        return PriceSnapshot(
            kasUsd = kas,
            ethUsd = eth,
            kasUpdatedAtMs = if (kas != null) kasAt else null,
            ethUpdatedAtMs = if (eth != null) ethAt else null
        )
    }

    override fun save(snapshot: PriceSnapshot) {
        val editor = prefs().edit()
        if (snapshot.kasUsd != null && snapshot.kasUpdatedAtMs != null && snapshot.kasUpdatedAtMs > 0L) {
            editor.putString(KEY_KAS_USD, snapshot.kasUsd.stripTrailingZeros().toPlainString())
            editor.putLong(KEY_KAS_UPDATED_AT_MS, snapshot.kasUpdatedAtMs)
        } else {
            editor.remove(KEY_KAS_USD).remove(KEY_KAS_UPDATED_AT_MS)
        }
        if (snapshot.ethUsd != null && snapshot.ethUpdatedAtMs != null && snapshot.ethUpdatedAtMs > 0L) {
            editor.putString(KEY_ETH_USD, snapshot.ethUsd.stripTrailingZeros().toPlainString())
            editor.putLong(KEY_ETH_UPDATED_AT_MS, snapshot.ethUpdatedAtMs)
        } else {
            editor.remove(KEY_ETH_USD).remove(KEY_ETH_UPDATED_AT_MS)
        }
        editor.commit()
    }

    override fun clear() {
        PriceClient.clearAndDeletePrefsFile(appContext, prefsName)
    }

    private companion object {
        const val KEY_KAS_USD = "kas_usd"
        const val KEY_KAS_UPDATED_AT_MS = "kas_updated_at_ms"
        const val KEY_ETH_USD = "eth_usd"
        const val KEY_ETH_UPDATED_AT_MS = "eth_updated_at_ms"
    }
}

class PriceClient(
    private val cacheStore: PriceCacheStore = InMemoryPriceCacheStore(),
    private val clientProvider: () -> OkHttpClient = { HttpClientProvider.httpClient() },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val coingeckoUrl: String = COINGECKO_URL,
    private val kaspaFallbackUrl: String = KASPA_PRICE_URL,
    private val coinbaseEthFallbackUrl: String = COINBASE_ETH_URL,
    private val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    private val minFetchIntervalMs: Long = DEFAULT_MIN_FETCH_INTERVAL_MS
) {
    constructor(context: Context) : this(
        cacheStore = SharedPreferencesPriceCacheStore(context.applicationContext)
    )

    private val mutex = Mutex()
    private val writeLock = Any()
    private val wipeGeneration = AtomicLong(0L)
    private val clientLock = Any()
    @Volatile
    private var lastBaseClient: OkHttpClient? = null
    @Volatile
    private var derivedClient: OkHttpClient? = null

    @Volatile
    private var hydrated: Boolean = false
    @Volatile
    private var lastAttemptAtMs: Long? = null

    @Volatile
    internal var beforeRefreshCommitHookForTests: (() -> Unit)? = null

    private val _prices = MutableStateFlow(PriceSnapshot())

    val prices: StateFlow<PriceSnapshot> = _prices.asStateFlow()

    private sealed class PreFetchDecision {
        data class ReturnCached(val snapshot: PriceSnapshot) : PreFetchDecision()
        data class Fetch(val existing: PriceSnapshot) : PreFetchDecision()
    }

    fun currentSnapshot(nowMs: Long = clock()): PriceSnapshot = _prices.value.pruneExpired(nowMs)

    suspend fun loadCached(): PriceSnapshot = mutex.withLock {
        val gen = wipeGeneration.get()
        val now = clock()
        withContext(ioDispatcher) {
            synchronized(writeLock) {
                if (wipeGeneration.get() != gen) {
                    return@synchronized PriceSnapshot()
                }
                hydrateUnderWriteLockLocked()
                if (wipeGeneration.get() != gen) {
                    return@synchronized PriceSnapshot()
                }
                val pruned = _prices.value.pruneExpired(now)
                _prices.value = pruned
                pruned
            }
        }
    }

    suspend fun refresh(force: Boolean = false): PriceSnapshot = mutex.withLock {
        val gen = wipeGeneration.get()
        val now = clock()
        val decision = withContext(ioDispatcher) {
            synchronized(writeLock) {
                if (wipeGeneration.get() != gen) {
                    return@synchronized null
                }
                hydrateUnderWriteLockLocked()
                if (wipeGeneration.get() != gen) {
                    return@synchronized null
                }
                val existing = _prices.value.pruneExpired(now)
                _prices.value = existing

                if (!force && existing.isFullyFresh(now)) {
                    return@synchronized PreFetchDecision.ReturnCached(existing)
                }

                val previousAttempt = lastAttemptAtMs
                if (previousAttempt != null && now >= previousAttempt && (now - previousAttempt) < minFetchIntervalMs) {
                    return@synchronized PreFetchDecision.ReturnCached(existing)
                }
                lastAttemptAtMs = now
                PreFetchDecision.Fetch(existing)
            }
        } ?: return@withLock PriceSnapshot()

        val existing = when (decision) {
            is PreFetchDecision.ReturnCached -> return@withLock decision.snapshot
            is PreFetchDecision.Fetch -> decision.existing
        }

        val primary = fetchUrl(coingeckoUrl)?.let(::parseCoinGecko)
        var fetchedKas = primary?.first
        var fetchedEth = primary?.second

        if (fetchedKas == null && (force || !existing.isFreshFor(AssetId.KAS, now))) {
            if (wipeGeneration.get() != gen) return@withLock PriceSnapshot()
            fetchedKas = fetchUrl(kaspaFallbackUrl)?.let(::parseKaspaFallback)
        }
        if (fetchedEth == null && (force || !existing.isFreshFor(AssetId.ETH_BASE, now))) {
            if (wipeGeneration.get() != gen) return@withLock PriceSnapshot()
            fetchedEth = fetchUrl(coinbaseEthFallbackUrl)?.let(::parseCoinbaseEthFallback)
        }

        val updated = PriceSnapshot(
            kasUsd = fetchedKas ?: existing.kasUsd,
            ethUsd = fetchedEth ?: existing.ethUsd,
            kasUpdatedAtMs = if (fetchedKas != null) now else existing.kasUpdatedAtMs,
            ethUpdatedAtMs = if (fetchedEth != null) now else existing.ethUpdatedAtMs
        ).pruneExpired(now)

        beforeRefreshCommitHookForTests?.invoke()

        withContext(ioDispatcher) {
            synchronized(writeLock) {
                if (wipeGeneration.get() != gen) {
                    return@synchronized PriceSnapshot()
                }
                _prices.value = updated
                if (fetchedKas != null || fetchedEth != null) {
                    try {
                        cacheStore.save(updated)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }
                updated
            }
        }
    }

    suspend fun clearCache() {
        mutex.withLock {
            withContext(ioDispatcher) {
                synchronized(writeLock) {
                    wipeGeneration.incrementAndGet()
                    _prices.value = PriceSnapshot()
                    lastAttemptAtMs = null
                    hydrated = false
                    try {
                        cacheStore.clear()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    fun wipe(context: Context? = null) {
        synchronized(writeLock) {
            wipeGeneration.incrementAndGet()
            _prices.value = PriceSnapshot()
            lastAttemptAtMs = null
            hydrated = false
            runCatching { cacheStore.clear() }
            if (context != null) {
                wipePrefs(context)
            }
        }
    }

    private fun hydrateUnderWriteLockLocked() {
        if (hydrated) return
        val loaded = try {
            cacheStore.load()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            PriceSnapshot()
        }
        hydrated = true
        _prices.value = loaded
    }

    private suspend fun fetchUrl(url: String): String? = withContext(ioDispatcher) {
        try {
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
                .build()
            httpClient().newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                readBoundedUtf8(response, MAX_RESPONSE_BYTES)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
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
                    .callTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
                    .connectTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
                    .readTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
                    .build()
                    .also {
                        lastBaseClient = b
                        derivedClient = it
                    }
            }
        }
    }

    companion object {
        const val PREFS_NAME: String = "base_price_cache"

        const val COINGECKO_URL: String =
            "https://api.coingecko.com/api/v3/simple/price?ids=kaspa,ethereum&vs_currencies=usd"
        const val KASPA_PRICE_URL: String =
            "https://api.kaspa.org/info/price"
        const val COINBASE_ETH_URL: String =
            "https://api.coinbase.com/v2/prices/ETH-USD/spot"

        const val FRESH_TTL_MS: Long = 10L * 60_000L

        const val MAX_DISPLAY_AGE_MS: Long = 24L * 60L * 60_000L

        const val DEFAULT_MIN_FETCH_INTERVAL_MS: Long = 60_000L

        const val DEFAULT_REQUEST_TIMEOUT_MS: Long = 5_000L

        const val MAX_RESPONSE_BYTES: Int = 64 * 1024

        private const val MAX_DECIMAL_TEXT_LENGTH: Int = 32
        private val STRICT_DECIMAL_REGEX = Regex("^[0-9]+(\\.[0-9]+)?$")

        val KAS_MIN_USD: BigDecimal = BigDecimal("0.000001")
        val KAS_MAX_USD: BigDecimal = BigDecimal("10000")
        val ETH_MIN_USD: BigDecimal = BigDecimal("1")
        val ETH_MAX_USD: BigDecimal = BigDecimal("10000000")

        fun wipePrefs(context: Context) {
            runCatching {
                clearAndDeletePrefsFile(context, PREFS_NAME)
            }
        }

        internal fun clearAndDeletePrefsFile(context: Context, prefsName: String) {
            val appCtx = context.applicationContext ?: context
            val prefsFile = appCtx.applicationInfo?.dataDir?.let {
                File(it, "shared_prefs/$prefsName.xml")
            }
            val backupFile = prefsFile?.let { File("${it.path}.bak") }
            val prefs = appCtx.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            val hadEntries = prefs.all.isNotEmpty()
            if (hadEntries) {
                runCatching { prefs.edit().clear().commit() }
            }
            val fileExisted = (prefsFile?.exists() == true) || (backupFile?.exists() == true)
            if (hadEntries || fileExisted || prefsFile == null) {
                runCatching { appCtx.deleteSharedPreferences(prefsName) }
            }
            if (prefsFile != null && prefsFile.exists()) {
                runCatching { prefsFile.delete() }
            }
            if (backupFile != null && backupFile.exists()) {
                runCatching { backupFile.delete() }
            }
        }

        fun parsePositiveUsdDecimal(raw: String, asset: AssetId): BigDecimal? {
            if (raw.isEmpty() || raw.length > MAX_DECIMAL_TEXT_LENGTH) return null
            if (!STRICT_DECIMAL_REGEX.matches(raw)) return null
            val parsed = try {
                BigDecimal(raw)
            } catch (_: NumberFormatException) {
                return null
            }
            if (parsed.signum() <= 0) return null
            val (minBound, maxBound) = boundsFor(asset)
            if (parsed.compareTo(minBound) < 0 || parsed.compareTo(maxBound) > 0) return null
            return parsed
        }

        fun parseCoinGecko(body: String): Pair<BigDecimal?, BigDecimal?> {
            val root = parseJsonObject(body) ?: return null to null
            val kas = root.get("kaspa")
                ?.takeIf { it.isJsonObject }
                ?.asJsonObject
                ?.get("usd")
                ?.let { parseJsonPriceElement(it, AssetId.KAS) }
            val eth = root.get("ethereum")
                ?.takeIf { it.isJsonObject }
                ?.asJsonObject
                ?.get("usd")
                ?.let { parseJsonPriceElement(it, AssetId.ETH_BASE) }
            return kas to eth
        }

        fun parseKaspaFallback(body: String): BigDecimal? {
            val root = parseJsonObject(body) ?: return null
            val priceEl = root.get("price") ?: return null
            return parseJsonPriceElement(priceEl, AssetId.KAS)
        }

        fun parseCoinbaseEthFallback(body: String): BigDecimal? {
            val root = parseJsonObject(body) ?: return null
            val data = root.get("data")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val baseEl = data.get("base")
            if (baseEl != null && !baseEl.isJsonNull) {
                if (!baseEl.isJsonPrimitive || !baseEl.asJsonPrimitive.isString || baseEl.asString != "ETH") {
                    return null
                }
            }
            val currencyEl = data.get("currency")
            if (currencyEl != null && !currencyEl.isJsonNull) {
                if (!currencyEl.isJsonPrimitive || !currencyEl.asJsonPrimitive.isString || currencyEl.asString != "USD") {
                    return null
                }
            }
            val amountEl = data.get("amount") ?: return null
            return parseJsonPriceElement(amountEl, AssetId.ETH_BASE)
        }

        private fun parseJsonObject(body: String): JsonObject? {
            if (body.isBlank()) return null
            return try {
                val parsed = JsonParser.parseString(body)
                if (parsed.isJsonObject) parsed.asJsonObject else null
            } catch (_: Exception) {
                null
            }
        }

        private fun parseJsonPriceElement(element: JsonElement, asset: AssetId): BigDecimal? {
            if (!element.isJsonPrimitive) return null
            val primitive = element.asJsonPrimitive
            if (primitive.isBoolean) return null
            if (!primitive.isNumber && !primitive.isString) return null
            return parsePositiveUsdDecimal(primitive.asString, asset)
        }

        private fun boundsFor(asset: AssetId): Pair<BigDecimal, BigDecimal> = when (asset) {
            AssetId.KAS -> KAS_MIN_USD to KAS_MAX_USD
            AssetId.ETH_BASE -> ETH_MIN_USD to ETH_MAX_USD
            AssetId.USDC_BASE -> BigDecimal.ONE to BigDecimal.ONE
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
}
