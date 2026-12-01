package com.bitchat.android.mesh

import android.bluetooth.BluetoothAdapter
import com.bitchat.android.model.RoutedPacket
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class BluetoothConnectionManagerTest {
    private lateinit var manager: BluetoothConnectionManager

    @Before
    fun setUp() {
        manager = BluetoothConnectionManager(
            RuntimeEnvironment.getApplication(),
            "0011223344556677"
        )
    }

    @After
    fun tearDown() {
        manager.stopServices()
    }

    @Test
    fun `inactive manager rejects a broadcast instead of reporting it queued`() {
        val packet = BitchatPacket(
            version = 1u,
            type = MessageType.MESSAGE.value,
            senderID = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7),
            recipientID = null,
            timestamp = 1uL,
            payload = byteArrayOf(1),
            ttl = 7u
        )

        assertFalse(manager.broadcastPacket(RoutedPacket(packet)))
    }

    @Test
    fun `bluetooth state broadcast stops transport on STATE_OFF and restarts after settle delay on STATE_ON`() = runTest {
        val app = RuntimeEnvironment.getApplication()
        var adapterEnabled = true
        var startCount = 0
        var stopCount = 0
        var lastStopPreservedWindow: Boolean? = null
        var returnedCount = 0

        val controller = BluetoothAdapterStateController(
            scope = this,
            isAdapterEnabled = { adapterEnabled },
            onStartTransport = {
                startCount++
                true
            },
            onStopTransport = { preserve ->
                stopCount++
                lastStopPreservedWindow = preserve
            },
            onBluetoothReturned = { returnedCount++ }
        )

        controller.registerOn(app)
        try {
            controller.start()
            runCurrent()
            assertEquals(1, startCount)
            assertEquals(0, stopCount)
            assertTrue(controller.isTransportRunning)
            assertFalse(controller.isWaitingForBluetooth)

            // Transitioning states alone do not stop the transport prematurely.
            controller.onAdapterStateChanged(BluetoothAdapter.STATE_TURNING_OFF)
            runCurrent()
            assertEquals(0, stopCount)
            assertTrue(controller.isTransportRunning)

            // STATE_OFF stops the transport cleanly and marks it as waiting for Bluetooth.
            adapterEnabled = false
            controller.onAdapterStateChanged(BluetoothAdapter.STATE_OFF)
            runCurrent()
            assertEquals(1, stopCount)
            assertEquals(true, lastStopPreservedWindow)
            assertFalse(controller.isTransportRunning)
            assertTrue(controller.isWaitingForBluetooth)

            // STATE_ON waits 500ms for the Bluetooth stack to settle before restarting.
            adapterEnabled = true
            controller.onAdapterStateChanged(BluetoothAdapter.STATE_ON)
            advanceTimeBy(499L)
            runCurrent()
            assertEquals(1, startCount)
            assertEquals(0, returnedCount)
            assertFalse(controller.isTransportRunning)

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(2, startCount)
            assertEquals(1, returnedCount)
            assertTrue(controller.isTransportRunning)
            assertFalse(controller.isWaitingForBluetooth)
        } finally {
            controller.unregisterFrom(app)
        }
    }

    @Test
    fun `starting while bluetooth is off waits for STATE_ON instead of giving up`() = runTest {
        val app = RuntimeEnvironment.getApplication()
        var adapterEnabled = false
        var startCount = 0
        var returnedCount = 0

        val controller = BluetoothAdapterStateController(
            scope = this,
            isAdapterEnabled = { adapterEnabled },
            onStartTransport = {
                startCount++
                true
            },
            onStopTransport = { },
            onBluetoothReturned = { returnedCount++ }
        )

        controller.registerOn(app)
        try {
            controller.start()
            runCurrent()
            assertEquals(0, startCount)
            assertFalse(controller.isTransportRunning)
            assertTrue(controller.isWaitingForBluetooth)

            adapterEnabled = true
            controller.onAdapterStateChanged(BluetoothAdapter.STATE_ON)
            advanceTimeBy(BluetoothAdapterStateController.BLUETOOTH_RESTART_DELAY_MS)
            runCurrent()

            assertEquals(1, startCount)
            assertEquals(1, returnedCount)
            assertTrue(controller.isTransportRunning)
            assertFalse(controller.isWaitingForBluetooth)
        } finally {
            controller.unregisterFrom(app)
        }
    }

    @Test
    fun `STATE_OFF before settle delay cancels pending restart and stop unregisters receiver`() = runTest {
        val app = RuntimeEnvironment.getApplication()
        var adapterEnabled = false
        var startCount = 0
        var stopCount = 0

        val controller = BluetoothAdapterStateController(
            scope = this,
            isAdapterEnabled = { adapterEnabled },
            onStartTransport = {
                startCount++
                true
            },
            onStopTransport = { stopCount++ }
        )

        controller.registerOn(app)
        controller.start()
        runCurrent()
        assertTrue(controller.isWaitingForBluetooth)

        // Rapid ON then OFF within the 500ms settle window cancels the restart.
        adapterEnabled = true
        controller.onAdapterStateChanged(BluetoothAdapter.STATE_ON)
        advanceTimeBy(250L)
        runCurrent()
        assertEquals(0, startCount)

        adapterEnabled = false
        controller.onAdapterStateChanged(BluetoothAdapter.STATE_OFF)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(0, startCount)
        assertTrue(controller.isWaitingForBluetooth)

        // Stopping and unregistering ignores subsequent STATE_ON broadcasts.
        controller.unregisterFrom(app)
        controller.stop()
        runCurrent()
        assertEquals(1, stopCount)
        assertFalse(controller.isWaitingForBluetooth)

        adapterEnabled = true
        controller.onAdapterStateChanged(BluetoothAdapter.STATE_ON)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(0, startCount)
    }

    @Test
    fun `transient start failure after STATE_ON retries while adapter stays enabled`() = runTest {
        var adapterEnabled = false
        var attempts = 0

        val controller = BluetoothAdapterStateController(
            scope = this,
            isAdapterEnabled = { adapterEnabled },
            onStartTransport = {
                attempts++
                attempts >= 2
            },
            onStopTransport = { }
        )

        controller.start()
        runCurrent()
        assertTrue(controller.isWaitingForBluetooth)

        adapterEnabled = true
        controller.onAdapterStateChanged(BluetoothAdapter.STATE_ON)
        advanceTimeBy(BluetoothAdapterStateController.BLUETOOTH_RESTART_DELAY_MS)
        runCurrent()
        assertEquals(1, attempts)
        assertFalse(controller.isTransportRunning)

        advanceTimeBy(BluetoothAdapterStateController.BLUETOOTH_RETRY_BACKOFF_MS)
        runCurrent()
        assertEquals(2, attempts)
        assertTrue(controller.isTransportRunning)
        assertFalse(controller.isWaitingForBluetooth)
    }
}
