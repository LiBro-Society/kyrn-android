package app.kyrn.net

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.kyrn.services.KyrnPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RouteControllerTest {
    private lateinit var app: Application

    private class FakeArtiEngine(
        var startReturnPort: Int = 49152,
        var ready: Boolean = true
    ) : ArtiEngine {
        var startCalls = 0
        var stopCalls = 0
        var lastDataDir: String? = null

        override fun version(): String = "Arti-Fake"
        override fun start(dataDir: String): Int {
            startCalls++
            lastDataDir = dataDir
            ready = startReturnPort in 1..65535
            return startReturnPort
        }

        override fun stop(): Int {
            stopCalls++
            ready = false
            return 0
        }

        override fun isReady(): Boolean = ready
    }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        KyrnPrefs.clearFile(app, KyrnPrefs.SHELL)
    }

    @Test
    fun `OS-assigned ephemeral port transitions to RUNNING and exposes loopback SOCKS5`() = runTest {
        val fake = FakeArtiEngine(startReturnPort = 41234)
        var routeChanges = 0
        val engine = RouteEngine(fake, UnconfinedTestDispatcher(testScheduler)) { routeChanges++ }

        assertEquals(RouteMode.DIRECT, engine.modeFlow.value)
        assertTrue(engine.isTorRouteReady())
        assertFalse(engine.isFailClosedBlocked())

        engine.setMode(app, RouteMode.TOR)
        engine.applyMode(app, RouteMode.TOR)

        assertEquals(RouteMode.TOR, engine.modeFlow.value)
        assertEquals(RouteState.RUNNING, engine.statusFlow.value.state)
        assertEquals(41234, engine.statusFlow.value.socksPort)
        assertTrue(engine.statusFlow.value.running)
        assertTrue(engine.isTorRouteReady())
        assertFalse(engine.isFailClosedBlocked())
        val socks = engine.activeSocksProxyOrNull()
        assertNotNull(socks)
        assertEquals("127.0.0.1", socks!!.hostString)
        assertEquals(41234, socks.port)
        assertTrue(routeChanges >= 2)

        engine.setMode(app, RouteMode.DIRECT)
        engine.applyMode(app, RouteMode.DIRECT)
        assertEquals(RouteMode.DIRECT, engine.modeFlow.value)
        assertEquals(RouteState.OFF, engine.statusFlow.value.state)
        assertNull(engine.activeSocksProxyOrNull())
        assertTrue(fake.stopCalls >= 1)
    }

    @Test
    fun `invalid or failed native ports fail closed in ERROR state`() = runTest {
        val badPorts = listOf(0, -1, -4, -11, 65536, Int.MAX_VALUE, Int.MIN_VALUE)
        for (port in badPorts) {
            val fake = FakeArtiEngine(startReturnPort = port)
            val engine = RouteEngine(fake, UnconfinedTestDispatcher(testScheduler))
            engine.setMode(app, RouteMode.TOR)
            engine.applyMode(app, RouteMode.TOR)

            assertEquals("Port $port must fail closed", RouteState.ERROR, engine.statusFlow.value.state)
            assertNull("Port $port must not publish SOCKS address", engine.activeSocksProxyOrNull())
            assertTrue("Port $port must keep fail-closed block active", engine.isFailClosedBlocked())
            assertFalse(engine.isTorRouteReady())
        }
    }

    @Test
    fun `wipeTorState stops engine and deletes Arti data directory`() = runTest {
        val fake = FakeArtiEngine(startReturnPort = 45678)
        val engine = RouteEngine(fake, UnconfinedTestDispatcher(testScheduler))
        engine.setMode(app, RouteMode.TOR)
        engine.applyMode(app, RouteMode.TOR)

        val dir = File(app.filesDir, RouteEngine.ARTI_DATA_DIR_NAME)
        File(dir, "state").apply { mkdirs() }
        File(dir, "state/guard.dat").writeText("test")
        assertTrue(dir.exists())

        engine.wipeTorState(app)
        assertFalse("Arti data dir must be wiped", dir.exists())
        assertEquals(RouteState.OFF, engine.statusFlow.value.state)
        assertNull(engine.activeSocksProxyOrNull())
        assertTrue(fake.stopCalls >= 1)
    }

    @Test
    fun `fixed-seed malformed persisted route modes default safely to DIRECT`() {
        val rng = Random(0x4B59524E_B201L)
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789!@#\$%^&*() \t\n\r\u0000"

        for (raw in listOf(null, "", "   ", "null", "true", "1", "SOCKS", "TOR_ON", "OFFLINE")) {
            assertEquals(RouteMode.DIRECT, RouteMode.parseOrDefault(raw))
        }
        assertEquals(RouteMode.TOR, RouteMode.parseOrDefault("TOR"))
        assertEquals(RouteMode.TOR, RouteMode.parseOrDefault(" on "))
        assertEquals(RouteMode.DIRECT, RouteMode.parseOrDefault("DIRECT"))
        assertEquals(RouteMode.DIRECT, RouteMode.parseOrDefault("off"))

        repeat(200) {
            val len = rng.nextInt(0, 64)
            val mutated = buildString(len) {
                repeat(len) { append(alphabet[rng.nextInt(alphabet.length)]) }
            }
            val parsed = RouteMode.parseOrDefault(mutated)
            val trimmed = mutated.trim().uppercase()
            if (trimmed == "TOR" || trimmed == "ON") {
                assertEquals(RouteMode.TOR, parsed)
            } else {
                assertEquals(RouteMode.DIRECT, parsed)
            }
        }
    }

    @Test
    fun `activeSocksProxyOrNull fails closed immediately when native engine reports not ready`() = runTest {
        val fake = FakeArtiEngine(startReturnPort = 42345)
        val engine = RouteEngine(fake, UnconfinedTestDispatcher(testScheduler))
        engine.setMode(app, RouteMode.TOR)
        engine.applyMode(app, RouteMode.TOR)

        assertNotNull(engine.activeSocksProxyOrNull())
        assertTrue(engine.isTorRouteReady())
        assertFalse(engine.isFailClosedBlocked())

        fake.ready = false

        assertNull(engine.activeSocksProxyOrNull())
        assertFalse(engine.isTorRouteReady())
        assertTrue(engine.isFailClosedBlocked())
    }

    @Test
    fun `out-of-order applyMode calls always reconcile to latest modeFlow target`() = runTest {
        val fake = FakeArtiEngine(startReturnPort = 43456)
        val engine = RouteEngine(fake, UnconfinedTestDispatcher(testScheduler))

        engine.setMode(app, RouteMode.TOR)
        engine.setMode(app, RouteMode.DIRECT)
        engine.setMode(app, RouteMode.TOR)
        engine.applyMode(app, RouteMode.DIRECT)

        assertEquals(RouteMode.TOR, engine.modeFlow.value)
        assertEquals(RouteState.RUNNING, engine.statusFlow.value.state)
        assertEquals(43456, engine.activeSocksProxyOrNull()?.port)

        engine.setMode(app, RouteMode.DIRECT)
        engine.applyMode(app, RouteMode.TOR)

        assertEquals(RouteMode.DIRECT, engine.modeFlow.value)
        assertEquals(RouteState.OFF, engine.statusFlow.value.state)
        assertNull(engine.activeSocksProxyOrNull())
        assertFalse(fake.isReady())
    }

    @Test
    fun `wipeTorState cancels stalled native start before acquiring mutex and deletes data dir`() = runBlocking {
        val startEntered = CountDownLatch(1)
        val stopTriggered = CountDownLatch(1)
        val routeChanges = AtomicInteger(0)

        val blockingEngine = object : ArtiEngine {
            @Volatile
            var ready = false
            val stopCalls = AtomicInteger(0)

            override fun version(): String = "Arti-Blocking"
            override fun start(dataDir: String): Int {
                startEntered.countDown()
                val cancelled = stopTriggered.await(5, TimeUnit.SECONDS)
                ready = false
                return if (cancelled) -6 else 44444
            }

            override fun stop(): Int {
                stopCalls.incrementAndGet()
                ready = false
                stopTriggered.countDown()
                return 0
            }

            override fun isReady(): Boolean = ready
        }

        val dir = File(app.filesDir, RouteEngine.ARTI_DATA_DIR_NAME)
        File(dir, "state").apply { mkdirs() }
        File(dir, "state/guards.json").writeText("sensitive")
        assertTrue(dir.exists())

        val engine = RouteEngine(blockingEngine, Dispatchers.IO) { routeChanges.incrementAndGet() }
        engine.setMode(app, RouteMode.TOR)

        assertTrue("start() should be entered", startEntered.await(5, TimeUnit.SECONDS))
        val changesBeforeWipe = routeChanges.get()

        withTimeout(3_000L) {
            engine.wipeTorState(app)
        }

        assertTrue("onRouteChanged must fire during wipe", routeChanges.get() > changesBeforeWipe)
        assertTrue("stop() must be called to unblock start()", blockingEngine.stopCalls.get() >= 1)
        assertFalse("Arti data directory must be deleted", dir.exists())
        assertEquals(RouteState.OFF, engine.statusFlow.value.state)
        assertNull(engine.activeSocksProxyOrNull())
    }

    @Test
    fun `stopTemporarily stops running Tor without altering persisted TOR mode`() = runBlocking {
        val fake = FakeArtiEngine(startReturnPort = 43210)
        val engine = RouteEngine(fake, Dispatchers.IO) {}
        engine.setMode(app, RouteMode.TOR)
        engine.applyMode(app, RouteMode.TOR)
        assertEquals(RouteState.RUNNING, engine.statusFlow.value.state)
        assertNotNull(engine.activeSocksProxyOrNull())

        engine.stopTemporarily()

        assertEquals(RouteMode.TOR, engine.modeFlow.value)
        assertEquals(RouteMode.TOR, engine.getMode(app))
        assertEquals(RouteState.OFF, engine.statusFlow.value.state)
        assertFalse(engine.statusFlow.value.running)
        assertNull(engine.activeSocksProxyOrNull())
        assertTrue(engine.isFailClosedBlocked())
        assertTrue(fake.stopCalls >= 1)
    }
}
