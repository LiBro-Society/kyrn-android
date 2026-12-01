package com.bitchat.android.mesh

import android.bluetooth.BluetoothDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class MeshReconnectPolicyTest {

    @Test
    fun `backoff schedule follows 0 3s 10s 30s 60s 120s and resets on connect`() {
        var clock = 1_000L
        val policy = MeshReconnectPolicy(nowMs = { clock })
        val target = "AA:BB:CC:DD:EE:01"

        policy.recordSeen(target, clock)
        // First attempt is immediate (0ms)
        assertTrue(policy.canAttemptConnect(target, clock))
        assertTrue(policy.recordAttempt(target, clock))

        val expectedWaits = listOf(3_000L, 10_000L, 30_000L, 60_000L, 120_000L, 120_000L)
        for (waitMs in expectedWaits) {
            // Keep target seen recently so 90s prune doesn't drop it during long backoff steps
            policy.recordSeen(target, clock + waitMs - 1L)
            assertFalse("Should defer before ${waitMs}ms", policy.canAttemptConnect(target, clock + waitMs - 1L))
            assertFalse(policy.recordAttempt(target, clock + waitMs - 1L))

            clock += waitMs
            policy.recordSeen(target, clock)
            assertTrue("Should allow after ${waitMs}ms", policy.canAttemptConnect(target, clock))
            assertTrue(policy.recordAttempt(target, clock))
        }

        // Successful connection clears failures, so a subsequent disconnect starts back at 0ms
        policy.recordSuccess(target, clock)
        assertFalse(policy.canAttemptConnect(target, clock))
        clock += 5_000L
        policy.recordDisconnected(target, clock)
        assertTrue(policy.canAttemptConnect(target, clock))
        assertTrue(policy.recordAttempt(target, clock))
    }

    @Test
    fun `unseen targets prune at 90s while connected targets are retained`() {
        var clock = 10_000L
        val policy = MeshReconnectPolicy(nowMs = { clock })
        val unseen = "AA:BB:CC:DD:EE:02"
        val connected = "AA:BB:CC:DD:EE:03"

        policy.recordSeen(unseen, clock)
        policy.recordAttempt(unseen, clock)
        policy.recordSuccess(connected, clock)

        // Before 90s: unseen target not pruned yet (after 3s backoff, appears as candidate)
        clock += 89_999L
        assertTrue(policy.pruneStaleTargets(clock).isEmpty())
        assertEquals(listOf(unseen), policy.nextReconnectCandidates(clock))

        // At 90s unseen: evicted cleanly; connected target stays tracked
        clock += 1L
        val pruned = policy.pruneStaleTargets(clock)
        assertEquals(listOf(unseen), pruned)
        assertEquals(null, policy.getTargetState(unseen))
        assertTrue(policy.nextReconnectCandidates(clock).isEmpty())
        assertTrue(policy.getTargetState(connected)?.isConnected == true)
    }

    @Test
    fun `scan starts are capped at 5 per 30s preventing scan-start storms`() {
        var clock = 100_000L
        val policy = MeshReconnectPolicy(nowMs = { clock })

        // Burst of attempts within 1s: at most 5 starts allowed
        var granted = 0
        repeat(10) {
            if (policy.tryStartScan(clock)) granted++
            clock += 100L
        }
        assertEquals(5, granted)
        assertEquals(5, policy.scanStartsInWindow(clock))
        assertFalse(policy.shouldRestartScan(clock))
        assertTrue(policy.msUntilNextScanSlot(clock) > 0L)

        // After oldest timestamp exits the 30s rolling window, next scan slot opens
        clock = 100_000L + MeshReconnectPolicy.SCAN_RATE_WINDOW_MS
        assertEquals(0L, policy.msUntilNextScanSlot(clock))
        assertTrue(policy.tryStartScan(clock))
    }

    @Test
    fun `30s scan restart and keepalive cadence fire only after interval and reset on activity`() {
        var clock = 50_000L
        val policy = MeshReconnectPolicy(nowMs = { clock })
        val peerAddr = "AA:BB:CC:DD:EE:04"

        assertTrue(policy.shouldRestartScan(clock))
        assertTrue(policy.tryStartScan(clock))
        policy.recordSuccess(peerAddr, clock)

        // Activity at +10s shifts the 30s keepalive deadline to +40s
        clock += 10_000L
        policy.recordActivity(peerAddr, clock)
        assertTrue(policy.dueKeepaliveTargets(clock).isEmpty())

        // At +30s from scan start (+20s from activity): scan restart fires, keepalive still deferred
        clock = 80_000L
        assertTrue(policy.shouldRestartScan(clock))
        assertTrue(policy.dueKeepaliveTargets(clock).isEmpty())

        // At +30s from last activity (90_000ms): keepalive fires once
        clock = 90_000L
        val keepalives = policy.consumeDueKeepalives(clock)
        assertEquals(listOf(peerAddr), keepalives)

        // Consumed keepalive won't immediately re-fire
        assertTrue(policy.dueKeepaliveTargets(clock).isEmpty())
        clock += 29_999L
        assertTrue(policy.dueKeepaliveTargets(clock).isEmpty())
        clock += 1L
        assertEquals(listOf(peerAddr), policy.dueKeepaliveTargets(clock))
    }

    @Test
    fun `bluetooth connection tracker enforces policy and ignores stale link cleanup`() {
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        var clock = 10_000L
        val policy = MeshReconnectPolicy(nowMs = { clock })
        val tracker = BluetoothConnectionTracker(scope, mock(), reconnectPolicy = policy)
        try {
            val addr = "AA:BB:CC:DD:EE:05"
            val device = mock<BluetoothDevice>()
            whenever(device.address).thenReturn(addr)

            // Failed attempt 1 enforces 3s backoff
            assertTrue(tracker.addPendingConnection(addr))
            assertFalse(tracker.isConnectionAttemptAllowed(addr))

            // Connecting marks target active and clears backoff
            tracker.addDeviceConnection(
                addr,
                BluetoothConnectionTracker.DeviceConnection(device = device, linkID = "link-1")
            )
            assertFalse(tracker.cleanupDeviceConnectionIfCurrent(addr, "stale-link"))
            assertTrue(tracker.isDeviceConnected(addr))
            assertTrue(policy.getTargetState(addr)?.isConnected == true)

            // Valid disconnect frees immediate reconnect attempt
            assertTrue(tracker.cleanupDeviceConnectionIfCurrent(addr, "link-1"))
            assertFalse(tracker.isDeviceConnected(addr))
            assertTrue(tracker.isConnectionAttemptAllowed(addr))
        } finally {
            scope.cancel()
        }
    }
}
