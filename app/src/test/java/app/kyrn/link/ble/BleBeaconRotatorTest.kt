package app.kyrn.link.ble

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList

class BleBeaconRotatorTest {
    @Test
    fun samplesIntervalsAndSilentGapsWithinSpecBounds() {
        val rotator = BleBeaconRotator(random = SecureRandom())
        for (i in 0 until 200) {
            val interval = rotator.nextIntervalMs()
            assertTrue(interval in BleBeaconRotator.MIN_INTERVAL_MS..BleBeaconRotator.MAX_INTERVAL_MS)
            val gap = rotator.nextSilentGapMs()
            assertTrue(gap in BleBeaconRotator.MIN_SILENT_GAP_MS..BleBeaconRotator.MAX_SILENT_GAP_MS)
            assertEquals(8, rotator.nextBeaconId().size)
        }
    }

    @Test
    fun rotatesWithSilentGapOnVirtualClock() = runBlocking {
        var now = 0L
        val events = CopyOnWriteArrayList<String>()
        val secondStarted = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val delays = CopyOnWriteArrayList<Long>()

        var starts = 0
        val stopGate = CompletableDeferred<Unit>()
        val rotator = BleBeaconRotator(
            random = SecureRandom(),
            clockMs = { now },
            delayFn = { ms ->
                if (starts >= 2) {
                    stopGate.await()
                } else {
                    delays.add(ms)
                    now += ms
                }
            }
        )

        rotator.start(
            scope = scope,
            onStopAdvertising = { events.add("stop@$now") },
            onStartAdvertising = { id ->
                starts++
                events.add("start@$now:${id.size}")
                if (starts == 2) secondStarted.complete(Unit)
            },
            onSilentGapChanged = { gap -> events.add("gap=$gap@$now") }
        )

        secondStarted.await()
        rotator.stop()
        stopGate.complete(Unit)
        scope.cancel()

        assertTrue(delays.size >= 2)
        val activeInterval = delays[0]
        val silentGap = delays[1]
        assertTrue(activeInterval in BleBeaconRotator.MIN_INTERVAL_MS..BleBeaconRotator.MAX_INTERVAL_MS)
        assertTrue(silentGap in BleBeaconRotator.MIN_SILENT_GAP_MS..BleBeaconRotator.MAX_SILENT_GAP_MS)
        assertTrue(events.any { it.startsWith("stop@") })
        assertTrue(events.any { it.startsWith("gap=true@") })
        assertFalse(events.isEmpty())
    }
}
