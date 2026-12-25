package app.kyrn.base

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.math.BigDecimal

@RunWith(RobolectricTestRunner::class)
class PriceClientRobolectricTest {
    @Test
    fun persistsPricesInSharedPreferencesAcrossInstancesAndWipesCleanly() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        PriceClient.wipePrefs(ctx)

        val server = MockWebServer()
        server.start()
        try {
            var now = 50_000_000L
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Connection", "close")
                    .body("""{"kaspa":{"usd":0.035},"ethereum":{"usd":2900.75}}""")
                    .build()
            )

            val first = PriceClient(
                cacheStore = SharedPreferencesPriceCacheStore(ctx),
                clientProvider = { OkHttpClient() },
                clock = { now },
                ioDispatcher = Dispatchers.IO,
                coingeckoUrl = server.url("/cg").toString(),
                kaspaFallbackUrl = server.url("/kas").toString(),
                coinbaseEthFallbackUrl = server.url("/cb").toString()
            )
            val fetched = first.refresh()
            assertEquals(BigDecimal("0.035"), fetched.kasUsd)
            assertEquals(BigDecimal("2900.75"), fetched.ethUsd)

            now += 60_000L
            val restored = PriceClient(
                cacheStore = SharedPreferencesPriceCacheStore(ctx),
                clientProvider = { throw AssertionError("Should not hit network while fresh") },
                clock = { now },
                ioDispatcher = Dispatchers.IO
            )
            val loaded = restored.loadCached()
            assertEquals(BigDecimal("0.035"), loaded.kasUsd)
            assertEquals(BigDecimal("2900.75"), loaded.ethUsd)
            assertEquals(50_000_000L, loaded.kasUpdatedAtMs)
            assertEquals(50_000_000L, loaded.ethUpdatedAtMs)

            val refreshed = restored.refresh()
            assertEquals(BigDecimal("0.035"), refreshed.kasUsd)
            assertEquals(BigDecimal("2900.75"), refreshed.ethUsd)

            ctx.getSharedPreferences(PriceClient.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("kas_usd", "NaN")
                .putString("eth_usd", "-50")
                .commit()
            val corruptRead = SharedPreferencesPriceCacheStore(ctx).load()
            assertNull(corruptRead.kasUsd)
            assertNull(corruptRead.ethUsd)

            restored.wipe(ctx)
            assertNull(restored.currentSnapshot(now).kasUsd)
            assertNull(restored.currentSnapshot(now).ethUsd)
            val prefs = ctx.getSharedPreferences(PriceClient.PREFS_NAME, Context.MODE_PRIVATE)
            assertEquals(0, prefs.all.size)
        } finally {
            PriceClient.wipePrefs(ctx)
            server.close()
        }
    }
}
