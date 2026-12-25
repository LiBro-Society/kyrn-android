package app.kyrn.base

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.net.HttpClientProvider
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.math.BigDecimal
import java.math.BigInteger
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PriceClientTest {
    private val trackedClients = mutableListOf<OkHttpClient>()

    @After
    fun tearDown() {
        trackedClients.forEach { client ->
            runCatching { client.dispatcher.cancelAll() }
            runCatching { client.dispatcher.executorService.shutdown() }
            runCatching { client.connectionPool.evictAll() }
        }
        trackedClients.clear()
        runCatching { PriceClient.wipePrefs(ApplicationProvider.getApplicationContext()) }
        runCatching { HttpClientProvider.reset() }
    }

    private fun newClient(): OkHttpClient = OkHttpClient().also { trackedClients += it }

    private fun recordingClient(urls: MutableList<String>): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                urls += chain.request().url.toString()
                chain.proceed(chain.request())
            }
            .build()
            .also { trackedClients += it }

    private fun jsonResponse(code: Int, body: String): MockResponse =
        MockResponse.Builder()
            .code(code)
            .addHeader("Connection", "close")
            .body(body)
            .build()

    @Test
    fun parseRejectsJunkZeroNegativeNaNInfinityBooleansAndOutOfBounds() {
        val badDecimals = listOf(
            "",
            "   ",
            "abc",
            "0",
            "0.0",
            "0.000000",
            "-1",
            "-0.03",
            "+1",
            "+2500",
            "NaN",
            "Infinity",
            "-Infinity",
            "1e3",
            "1E-2",
            "1e309",
            "1,000.00",
            " 2500 ",
            ".5",
            "2500.",
            "0x10",
            "1".repeat(33)
        )
        for (raw in badDecimals) {
            assertNull("Expected KAS reject for '$raw'", PriceClient.parsePositiveUsdDecimal(raw, AssetId.KAS))
            assertNull("Expected ETH reject for '$raw'", PriceClient.parsePositiveUsdDecimal(raw, AssetId.ETH_BASE))
        }

        assertNull(PriceClient.parsePositiveUsdDecimal("0.0000009", AssetId.KAS))
        assertNull(PriceClient.parsePositiveUsdDecimal("10000.01", AssetId.KAS))
        assertEquals(BigDecimal("0.000001"), PriceClient.parsePositiveUsdDecimal("0.000001", AssetId.KAS))
        assertEquals(BigDecimal("10000"), PriceClient.parsePositiveUsdDecimal("10000", AssetId.KAS))

        assertNull(PriceClient.parsePositiveUsdDecimal("0.99", AssetId.ETH_BASE))
        assertNull(PriceClient.parsePositiveUsdDecimal("10000001", AssetId.ETH_BASE))
        assertEquals(BigDecimal("1"), PriceClient.parsePositiveUsdDecimal("1", AssetId.ETH_BASE))
        assertEquals(BigDecimal("10000000"), PriceClient.parsePositiveUsdDecimal("10000000", AssetId.ETH_BASE))

        val badCoinGecko = listOf(
            "",
            "<html>502</html>",
            "[]",
            "null",
            """{"kaspa":{"usd":0},"ethereum":{"usd":0}}""",
            """{"kaspa":{"usd":-0.05},"ethereum":{"usd":-2000}}""",
            """{"kaspa":{"usd":NaN},"ethereum":{"usd":Infinity}}""",
            """{"kaspa":{"usd":"NaN"},"ethereum":{"usd":"Infinity"}}""",
            """{"kaspa":{"usd":true},"ethereum":{"usd":false}}""",
            """{"kaspa":{"usd":null},"ethereum":{"usd":{}}}"""
        )
        for (body in badCoinGecko) {
            assertEquals("Expected (null, null) for $body", null to null, PriceClient.parseCoinGecko(body))
        }

        for (body in listOf("", "junk", "{}", """{"price":0}""", """{"price":-1}""", """{"price":"NaN"}""", """{"price":true}""")) {
            assertNull("Expected Kaspa null for $body", PriceClient.parseKaspaFallback(body))
        }

        val badCoinbase = listOf(
            "",
            "junk",
            "{}",
            """{"data":{}}""",
            """{"data":{"amount":"0","base":"ETH","currency":"USD"}}""",
            """{"data":{"amount":"-2500","base":"ETH","currency":"USD"}}""",
            """{"data":{"amount":"NaN","base":"ETH","currency":"USD"}}""",
            """{"data":{"amount":"2500","base":"BTC","currency":"USD"}}""",
            """{"data":{"amount":"2500","base":"ETH","currency":"EUR"}}""",
            """{"data":{"amount":"0.50","base":"ETH","currency":"USD"}}"""
        )
        for (body in badCoinbase) {
            assertNull("Expected Coinbase null for $body", PriceClient.parseCoinbaseEthFallback(body))
        }
    }

    @Test
    fun coinGeckoPrimarySucceedsWithoutCallingFallbacks() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val urls = CopyOnWriteArrayList<String>()
            val client = recordingClient(urls)
            val now = 1_000_000L

            server.enqueue(jsonResponse(200, """{"kaspa":{"usd":0.0285},"ethereum":{"usd":2450.12}}"""))

            val priceClient = PriceClient(
                cacheStore = InMemoryPriceCacheStore(),
                clientProvider = { client },
                clock = { now },
                ioDispatcher = Dispatchers.IO,
                coingeckoUrl = server.url("/coingecko").toString(),
                kaspaFallbackUrl = server.url("/kaspa").toString(),
                coinbaseEthFallbackUrl = server.url("/coinbase").toString()
            )

            val snap = priceClient.refresh()
            assertEquals(1, urls.size)
            assertTrue(urls[0].endsWith("/coingecko"))
            assertEquals(BigDecimal("0.0285"), snap.kasUsd)
            assertEquals(BigDecimal("2450.12"), snap.ethUsd)
            assertEquals(BigDecimal.ONE, snap.usdPriceFor(AssetId.USDC_BASE))
            assertEquals(now, snap.kasUpdatedAtMs)
            assertEquals(now, snap.ethUpdatedAtMs)
            assertEquals(snap, priceClient.prices.value)

            assertEquals("$0.00", PriceFormat.formatUsd(BigDecimal.ZERO))
            assertEquals("<$0.01", PriceFormat.formatUsd(BigDecimal("0.0049")))
            assertEquals("$0.01", PriceFormat.formatUsd(BigDecimal("0.01")))
            assertEquals("$1.24", PriceFormat.formatUsd(BigDecimal("1.235")))
            assertEquals(
                "$2.45",
                snap.formatUsd(AssetAmount(AssetId.ETH_BASE, BigInteger.valueOf(1_000_000_000_000_000L)), now)
            )
            assertEquals(
                "$1.50",
                snap.formatUsd(AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_500_000L)), now)
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun partialCoinGeckoFetchesOnlyMissingFallback() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val urls = CopyOnWriteArrayList<String>()
            val client = recordingClient(urls)
            val now = 2_000_000L

            server.enqueue(jsonResponse(200, """{"kaspa":{"usd":0},"ethereum":{"usd":2600.5}}"""))
            server.enqueue(jsonResponse(200, """{"price":0.031}"""))

            val priceClient = PriceClient(
                cacheStore = InMemoryPriceCacheStore(),
                clientProvider = { client },
                clock = { now },
                ioDispatcher = Dispatchers.IO,
                coingeckoUrl = server.url("/coingecko").toString(),
                kaspaFallbackUrl = server.url("/kaspa").toString(),
                coinbaseEthFallbackUrl = server.url("/coinbase").toString()
            )

            val snap = priceClient.refresh()
            assertEquals(2, urls.size)
            assertTrue(urls[0].endsWith("/coingecko"))
            assertTrue(urls[1].endsWith("/kaspa"))
            assertEquals(BigDecimal("0.031"), snap.kasUsd)
            assertEquals(BigDecimal("2600.5"), snap.ethUsd)
        } finally {
            server.close()
        }
    }

    @Test
    fun coinGeckoFailureFallsBackToKaspaAndCoinbase() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val urls = CopyOnWriteArrayList<String>()
            val client = recordingClient(urls)
            val now = 3_000_000L

            server.enqueue(jsonResponse(429, """{"error":"rate limited"}"""))
            server.enqueue(jsonResponse(200, """{"price":0.029}"""))
            server.enqueue(jsonResponse(200, """{"data":{"amount":"2710.25","base":"ETH","currency":"USD"}}"""))

            val priceClient = PriceClient(
                cacheStore = InMemoryPriceCacheStore(),
                clientProvider = { client },
                clock = { now },
                ioDispatcher = Dispatchers.IO,
                coingeckoUrl = server.url("/coingecko").toString(),
                kaspaFallbackUrl = server.url("/kaspa").toString(),
                coinbaseEthFallbackUrl = server.url("/coinbase").toString()
            )

            val snap = priceClient.refresh()
            assertEquals(3, urls.size)
            assertTrue(urls[0].endsWith("/coingecko"))
            assertTrue(urls[1].endsWith("/kaspa"))
            assertTrue(urls[2].endsWith("/coinbase"))
            assertEquals(BigDecimal("0.029"), snap.kasUsd)
            assertEquals(BigDecimal("2710.25"), snap.ethUsd)
        } finally {
            server.close()
        }
    }

    @Test
    fun cacheFreshnessTenMinutesFreshUsableUpTo24HoursThenUnknown() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val urls = CopyOnWriteArrayList<String>()
            val client = recordingClient(urls)
            var now = 10_000_000L

            server.enqueue(jsonResponse(200, """{"kaspa":{"usd":0.03},"ethereum":{"usd":2500}}"""))
            server.enqueue(jsonResponse(200, """{"kaspa":{"usd":0.04},"ethereum":{"usd":2600}}"""))
            server.enqueue(jsonResponse(500, "err"))
            server.enqueue(jsonResponse(500, "err"))
            server.enqueue(jsonResponse(500, "err"))
            server.enqueue(jsonResponse(500, "err"))
            server.enqueue(jsonResponse(500, "err"))
            server.enqueue(jsonResponse(500, "err"))

            val priceClient = PriceClient(
                cacheStore = InMemoryPriceCacheStore(),
                clientProvider = { client },
                clock = { now },
                ioDispatcher = Dispatchers.IO,
                coingeckoUrl = server.url("/coingecko").toString(),
                kaspaFallbackUrl = server.url("/kaspa").toString(),
                coinbaseEthFallbackUrl = server.url("/coinbase").toString()
            )

            val first = priceClient.refresh()
            assertEquals(1, urls.size)
            assertEquals(BigDecimal("2500"), first.ethUsd)
            assertTrue(first.isFullyFresh(now))

            now += PriceClient.FRESH_TTL_MS - 1L
            val stillFresh = priceClient.refresh()
            assertEquals(1, urls.size)
            assertEquals(BigDecimal("2500"), stillFresh.ethUsd)
            assertTrue(stillFresh.isFullyFresh(now))

            now += 1L
            assertFalse(stillFresh.isFullyFresh(now))
            val second = priceClient.refresh()
            assertEquals(2, urls.size)
            assertEquals(BigDecimal("0.04"), second.kasUsd)
            assertEquals(BigDecimal("2600"), second.ethUsd)
            val secondFetchedAt = now

            now = secondFetchedAt + 12L * 60L * 60_000L
            val staleButUsable = priceClient.refresh()
            assertEquals(5, urls.size)
            assertEquals(BigDecimal("0.04"), staleButUsable.kasUsd)
            assertEquals(BigDecimal("2600"), staleButUsable.ethUsd)

            now = secondFetchedAt + PriceClient.MAX_DISPLAY_AGE_MS
            val at24h = priceClient.currentSnapshot(now)
            assertEquals(BigDecimal("0.04"), at24h.kasUsd)
            assertEquals(BigDecimal("2600"), at24h.ethUsd)

            now = secondFetchedAt + PriceClient.MAX_DISPLAY_AGE_MS + 1L
            val expiredSnap = priceClient.currentSnapshot(now)
            assertNull(expiredSnap.kasUsd)
            assertNull(expiredSnap.ethUsd)
            assertEquals(BigDecimal.ONE, expiredSnap.usableUsdPriceFor(AssetId.USDC_BASE, now))

            val afterExpiredRefresh = priceClient.refresh()
            assertEquals(8, urls.size)
            assertNull(afterExpiredRefresh.kasUsd)
            assertNull(afterExpiredRefresh.ethUsd)
            assertNull(priceClient.prices.value.kasUsd)
            assertNull(priceClient.prices.value.ethUsd)
        } finally {
            server.close()
        }
    }

    @Test
    fun throttlingPreventsBackToBackNetworkCallsEvenAfterFailure() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val urls = CopyOnWriteArrayList<String>()
            val client = recordingClient(urls)
            var now = 20_000_000L

            server.enqueue(jsonResponse(503, "down"))
            server.enqueue(jsonResponse(503, "down"))
            server.enqueue(jsonResponse(503, "down"))
            server.enqueue(jsonResponse(200, """{"kaspa":{"usd":0.032},"ethereum":{"usd":2800}}"""))

            val priceClient = PriceClient(
                cacheStore = InMemoryPriceCacheStore(),
                clientProvider = { client },
                clock = { now },
                ioDispatcher = Dispatchers.IO,
                coingeckoUrl = server.url("/coingecko").toString(),
                kaspaFallbackUrl = server.url("/kaspa").toString(),
                coinbaseEthFallbackUrl = server.url("/coinbase").toString()
            )

            val first = priceClient.refresh()
            assertEquals(3, urls.size)
            assertNull(first.ethUsd)

            now += 30_000L
            val throttled = priceClient.refresh(force = true)
            assertEquals(3, urls.size)
            assertNull(throttled.ethUsd)

            now += 30_000L
            val recovered = priceClient.refresh()
            assertEquals(4, urls.size)
            assertEquals(BigDecimal("0.032"), recovered.kasUsd)
            assertEquals(BigDecimal("2800"), recovered.ethUsd)
        } finally {
            server.close()
        }
    }

    @Test
    fun failingFetchNeverThrowsToCallerOnHttpErrorsOversizedBodyUnreachableHostOrBrokenClient() = runTest {
        val server = MockWebServer()
        server.start()
        val unreachableUrl = server.url("/unreachable").toString()
        try {
            val now = 30_000_000L
            val oversized = "a".repeat(PriceClient.MAX_RESPONSE_BYTES + 128)
            server.enqueue(jsonResponse(200, oversized))
            server.enqueue(jsonResponse(200, "not-json"))
            server.enqueue(jsonResponse(500, "server error"))

            val sharedClient = newClient()
            val priceClient = PriceClient(
                cacheStore = InMemoryPriceCacheStore(),
                clientProvider = { sharedClient },
                clock = { now },
                ioDispatcher = Dispatchers.IO,
                coingeckoUrl = server.url("/cg").toString(),
                kaspaFallbackUrl = server.url("/kas").toString(),
                coinbaseEthFallbackUrl = server.url("/cb").toString(),
                requestTimeoutMs = 1_500L,
                minFetchIntervalMs = 0L
            )

            val snap1 = priceClient.refresh()
            assertNull(snap1.kasUsd)
            assertNull(snap1.ethUsd)
        } finally {
            server.close()
        }

        val unreachableHttpClient = newClient()
        val unreachableClient = PriceClient(
            cacheStore = InMemoryPriceCacheStore(),
            clientProvider = { unreachableHttpClient },
            clock = { 31_000_000L },
            ioDispatcher = Dispatchers.IO,
            coingeckoUrl = unreachableUrl,
            kaspaFallbackUrl = unreachableUrl,
            coinbaseEthFallbackUrl = unreachableUrl,
            requestTimeoutMs = 500L
        )
        val snap2 = unreachableClient.refresh()
        assertNull(snap2.kasUsd)
        assertNull(snap2.ethUsd)

        val brokenStore = object : PriceCacheStore {
            override fun load(): PriceSnapshot = throw IllegalStateException("corrupt disk")
            override fun save(snapshot: PriceSnapshot) = throw IllegalStateException("read-only disk")
            override fun clear() = throw IllegalStateException("clear failed")
        }
        val brokenClient = PriceClient(
            cacheStore = brokenStore,
            clientProvider = { throw IllegalStateException("proxy not ready") },
            clock = { 32_000_000L },
            ioDispatcher = Dispatchers.IO
        )
        val snap3 = brokenClient.refresh()
        assertNull(snap3.kasUsd)
        assertNull(snap3.ethUsd)
    }

    @Test
    fun refreshRacingWipeBeforeCommitLeavesNoCacheFileAndEmptyPrices() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PriceClient.wipePrefs(context)
        val prefsFile = context.applicationInfo?.dataDir?.let {
            File(it, "shared_prefs/${PriceClient.PREFS_NAME}.xml")
        }
        val backupFile = prefsFile?.let { File("${it.path}.bak") }
        assertFalse(prefsFile?.exists() == true)

        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(jsonResponse(200, """{"kaspa":{"usd":0.035},"ethereum":{"usd":2750.5}}"""))
            val client = newClient()
            val store = SharedPreferencesPriceCacheStore(context)
            val priceClient = PriceClient(
                cacheStore = store,
                clientProvider = { client },
                clock = { 50_000_000L },
                ioDispatcher = Dispatchers.IO,
                coingeckoUrl = server.url("/coingecko").toString(),
                kaspaFallbackUrl = server.url("/kaspa").toString(),
                coinbaseEthFallbackUrl = server.url("/coinbase").toString(),
                minFetchIntervalMs = 0L
            )

            val readyToCommit = CompletableDeferred<Unit>()
            val wipeDone = CountDownLatch(1)
            val hookArmed = AtomicBoolean(true)
            priceClient.beforeRefreshCommitHookForTests = {
                if (hookArmed.compareAndSet(true, false)) {
                    readyToCommit.complete(Unit)
                    wipeDone.await(15, TimeUnit.SECONDS)
                }
            }

            val refreshJob = async(Dispatchers.IO) { priceClient.refresh(force = true) }
            readyToCommit.await()

            try {
                priceClient.wipe(context)
            } finally {
                priceClient.beforeRefreshCommitHookForTests = null
                wipeDone.countDown()
            }
            val result = refreshJob.await()

            assertEquals(PriceSnapshot(), result)
            assertEquals(PriceSnapshot(), priceClient.prices.value)
            assertFalse("base_price_cache.xml must not exist after refresh racing wipe", prefsFile?.exists() == true)
            assertFalse(backupFile?.exists() == true)
            assertTrue(context.getSharedPreferences(PriceClient.PREFS_NAME, Context.MODE_PRIVATE).all.isEmpty())
            assertEquals(PriceSnapshot(), store.load())
        } finally {
            server.close()
        }
    }

    @Test
    fun wipeSerializesWithInFlightCommitAndLeavesNoCacheFileAndEmptyPrices() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PriceClient.wipePrefs(context)
        val prefsFile = context.applicationInfo?.dataDir?.let {
            File(it, "shared_prefs/${PriceClient.PREFS_NAME}.xml")
        }
        val backupFile = prefsFile?.let { File("${it.path}.bak") }

        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(jsonResponse(200, """{"kaspa":{"usd":0.041},"ethereum":{"usd":2890.25}}"""))
            val client = newClient()
            val backingStore = SharedPreferencesPriceCacheStore(context)
            val saveEntered = CompletableDeferred<Unit>()
            val releaseSave = CountDownLatch(1)
            val pausingStore = object : PriceCacheStore {
                override fun load(): PriceSnapshot = backingStore.load()
                override fun save(snapshot: PriceSnapshot) {
                    saveEntered.complete(Unit)
                    releaseSave.await(15, TimeUnit.SECONDS)
                    backingStore.save(snapshot)
                }
                override fun clear() = backingStore.clear()
            }
            val priceClient = PriceClient(
                cacheStore = pausingStore,
                clientProvider = { client },
                clock = { 60_000_000L },
                ioDispatcher = Dispatchers.IO,
                coingeckoUrl = server.url("/coingecko").toString(),
                kaspaFallbackUrl = server.url("/kaspa").toString(),
                coinbaseEthFallbackUrl = server.url("/coinbase").toString(),
                minFetchIntervalMs = 0L
            )

            val refreshJob = async(Dispatchers.IO) { priceClient.refresh(force = true) }
            saveEntered.await()

            val wipeStarted = CompletableDeferred<Unit>()
            val wipeJob = async(Dispatchers.IO) {
                wipeStarted.complete(Unit)
                priceClient.wipe(context)
            }
            try {
                wipeStarted.await()
                assertFalse("wipe() must serialize behind in-flight save() under writeLock", wipeJob.isCompleted)
            } finally {
                releaseSave.countDown()
            }
            refreshJob.await()
            wipeJob.await()

            assertEquals(PriceSnapshot(), priceClient.prices.value)
            assertFalse("base_price_cache.xml must not exist after wipe", prefsFile?.exists() == true)
            assertFalse(backupFile?.exists() == true)
            assertTrue(context.getSharedPreferences(PriceClient.PREFS_NAME, Context.MODE_PRIVATE).all.isEmpty())
            assertEquals(PriceSnapshot(), backingStore.load())

            assertEquals(PriceSnapshot(), priceClient.loadCached())
            priceClient.clearCache()
            assertEquals(PriceSnapshot(), priceClient.prices.value)
            assertFalse(prefsFile?.exists() == true)
        } finally {
            server.close()
        }
    }
}
