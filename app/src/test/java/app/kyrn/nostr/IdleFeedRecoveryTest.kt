package app.kyrn.nostr

import app.kyrn.net.HttpClientProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IdleFeedRecoveryTest {
    @Before
    fun setUp() {
        HttpClientProvider.routeKeyProviderForTests = {
            HttpClientProvider.RouteKey(torDesired = false, socks = null)
        }
        HttpClientProvider.reset()
    }

    @After
    fun tearDown() {
        HttpClientProvider.routeKeyProviderForTests = null
        HttpClientProvider.reset()
    }

    @Test
    fun webSocketClientHasKeepAlivePingInterval() {
        val wsClient = HttpClientProvider.webSocketClient()
        assertEquals(30_000, wsClient.pingIntervalMillis)
    }

    @Test
    fun relayHealthReportsBackgroundDurationOnForeground() {
        val clock = AtomicLong(1_000_000L)
        val health = RelayHealth(
            nowMs = { clock.get() },
            routeProvider = { RelayHealth.Route.DIRECT }
        )
        var reportedBgMs = -1L
        val listener: (Long) -> Unit = { reportedBgMs = it }
        health.addForegroundListener(listener)
        try {
            health.onBackground()
            clock.addAndGet(4L * 60L * 60L * 1000L)
            health.onForeground()
            assertEquals(4L * 60L * 60L * 1000L, reportedBgMs)

            health.onForeground()
            assertEquals(0L, reportedBgMs)
        } finally {
            health.removeForegroundListener(listener)
        }
        assertTrue(reportedBgMs == 0L)
    }
}
