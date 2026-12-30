package app.kyrn.link.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class BleScannerControllerTest {
    @Test
    fun restartDelayAndScanRateGuardWorkOnVirtualClock() {
        var now = 0L
        val policy = BleScanPolicy(clockMs = { now }, random = SecureRandom())

        for (i in 0 until 100) {
            val d = policy.nextRestartDelayMs()
            assertTrue(d in BleScanPolicy.RESTART_MIN_MS..BleScanPolicy.RESTART_MAX_MS)
        }

        assertTrue(policy.tryAcquireScanStart(now))
        now += 1_000L
        assertTrue(policy.tryAcquireScanStart(now))
        now += 1_000L
        assertTrue(policy.tryAcquireScanStart(now))
        now += 1_000L
        assertTrue(policy.tryAcquireScanStart(now))
        now += 1_000L
        assertFalse(policy.tryAcquireScanStart(now))
        assertTrue(policy.msUntilNextScanStartAllowed(now) > 0L)

        now = 30_000L
        assertEquals(0L, policy.msUntilNextScanStartAllowed(now))
        assertTrue(policy.tryAcquireScanStart(now))
    }

    @Test
    fun tieBreakerCooldownAndClearCooldowns() {
        var now = 1_000L
        val policy = BleScanPolicy(clockMs = { now })

        val lowId = byteArrayOf(0x10, 0, 0, 0, 0, 0, 0, 0)
        val highId = byteArrayOf(0xF0.toByte(), 0, 0, 0, 0, 0, 0, 0)
        val remoteHigh = BeaconPayload(0x00A1, highId)
        val remoteLow = BeaconPayload(0x00A2, lowId)

        assertTrue(policy.shouldInitiate(remoteLow, "dev-low", localBeaconId = highId, nowMs = now))

        assertFalse(policy.shouldInitiate(remoteHigh, "dev-high", localBeaconId = lowId, nowMs = now))
        now += BleScanPolicy.TIE_BREAKER_FALLBACK_MS - 1L
        assertFalse(policy.shouldInitiate(remoteHigh, "dev-high", localBeaconId = lowId, nowMs = now))
        now += 1L
        assertTrue(policy.shouldInitiate(remoteHigh, "dev-high", localBeaconId = lowId, nowMs = now))

        policy.recordZeroNewBurst(remoteLow.beaconIdHex, nowMs = now)
        assertTrue(policy.isInCooldown(remoteLow.beaconIdHex, nowMs = now))
        assertFalse(policy.shouldInitiate(remoteLow, "dev-low", localBeaconId = highId, nowMs = now))

        policy.clearCooldowns()
        assertFalse(policy.isInCooldown(remoteLow.beaconIdHex, nowMs = now))
        assertTrue(policy.shouldInitiate(remoteLow, "dev-low", localBeaconId = highId, nowMs = now))

        policy.recordDialFailure(remoteLow.beaconIdHex, nowMs = now)
        assertTrue(policy.isInCooldown(remoteLow.beaconIdHex, nowMs = now))
        now += BleScanPolicy.DIAL_FAILURE_BACKOFF_MS - 1L
        assertFalse(policy.shouldInitiate(remoteLow, "dev-low", localBeaconId = highId, nowMs = now))
        now += 1L
        assertTrue(policy.shouldInitiate(remoteLow, "dev-low", localBeaconId = highId, nowMs = now))

        assertFalse(policy.shouldInitiate(remoteLow, "dev-self", localBeaconId = lowId, nowMs = now))
    }

    @Test
    fun inboundZeroNewSyncCoolsDownDeviceAndResetsTieBreaker() {
        var now = 1_000L
        val lowId = byteArrayOf(0x10, 0, 0, 0, 0, 0, 0, 0)
        val highId = byteArrayOf(0xF0.toByte(), 0, 0, 0, 0, 0, 0, 0)
        val remoteHigh = BeaconPayload(0x00A1, highId)
        val policy = BleScanPolicy(clockMs = { now })

        assertFalse(policy.shouldInitiate(remoteHigh, "peer-high", localBeaconId = lowId, nowMs = now))
        now += BleScanPolicy.TIE_BREAKER_FALLBACK_MS
        assertTrue(policy.shouldInitiate(remoteHigh, "peer-high", localBeaconId = lowId, nowMs = now))

        policy.recordInboundSyncFromDevice("peer-high", nowMs = now)
        assertTrue(policy.isInCooldown(remoteHigh.beaconIdHex, nowMs = now))
        assertFalse(policy.shouldInitiate(remoteHigh, "peer-high", localBeaconId = lowId, nowMs = now))

        now += BleScanPolicy.BURST_COOLDOWN_MS - 1L
        assertFalse(policy.shouldInitiate(remoteHigh, "peer-high", localBeaconId = lowId, nowMs = now))

        policy.clearCooldowns()
        assertTrue(
            policy.shouldInitiate(
                remoteHigh,
                "peer-high",
                localBeaconId = lowId,
                nowMs = now,
                bypassTieBreaker = true
            )
        )
    }

    @Test
    fun triggerImmediateSyncDialsRecentBeaconsAndPrunesExpired() {
        var now = 1_000L
        val lowId = byteArrayOf(0x10, 0, 0, 0, 0, 0, 0, 0)
        val highId = byteArrayOf(0xF0.toByte(), 0, 0, 0, 0, 0, 0, 0)
        val dialed = ArrayList<BeaconCandidate>()
        val controller = BleScannerController(
            adapterProvider = { null },
            localBeaconIdProvider = { lowId },
            onCandidateReady = { dialed.add(it) },
            policy = BleScanPolicy(clockMs = { now })
        )

        val remoteRecord = BleBeaconCodec.encodeScanResponsePacket(0x00A1, highId)
        val selfRecord = BleBeaconCodec.encodeScanResponsePacket(0x00A2, lowId)
        assertFalse(controller.processRawScanRecord(remoteRecord, "dev-high"))
        assertFalse(controller.processRawScanRecord(selfRecord, "dev-self"))
        assertTrue(dialed.isEmpty())

        val count = controller.triggerImmediateSync()
        assertEquals(1, count)
        assertEquals(1, dialed.size)
        assertEquals("dev-high", dialed[0].deviceKey)

        now += BleScannerController.RECENT_BEACON_TTL_MS + 1L
        dialed.clear()
        assertEquals(0, controller.triggerImmediateSync())
        assertTrue(dialed.isEmpty())

        controller.processRawScanRecord(remoteRecord, "dev-high")
        controller.clearAll()
        assertEquals(0, controller.triggerImmediateSync())
    }

    @Test
    fun immediateSyncHonorsSilentGapNewestFirstCapAndPerDeviceCap() {
        var now = 1_000L
        var localBeacon: ByteArray? = byteArrayOf(0x01, 0, 0, 0, 0, 0, 0, 0)
        val dialed = ArrayList<BeaconCandidate>()
        val controller = BleScannerController(
            adapterProvider = { null },
            localBeaconIdProvider = { localBeacon },
            onCandidateReady = { dialed.add(it) },
            policy = BleScanPolicy(clockMs = { now })
        )

        for (i in 1..6) {
            now += 100L
            val id = byteArrayOf(0x20, 0, 0, 0, 0, 0, 0, i.toByte())
            controller.processRawScanRecord(BleBeaconCodec.encodeScanResponsePacket(0x0080 + i, id), "spoof-mac")
        }
        for (i in 1..5) {
            now += 100L
            val id = byteArrayOf(0x50, 0, 0, 0, 0, 0, 0, i.toByte())
            controller.processRawScanRecord(BleBeaconCodec.encodeScanResponsePacket(0x0090 + i, id), "peer-$i")
        }

        localBeacon = null
        assertEquals(0, controller.triggerImmediateSync())
        assertTrue(dialed.isEmpty())

        localBeacon = byteArrayOf(0x01, 0, 0, 0, 0, 0, 0, 0)
        val count = controller.triggerImmediateSync()
        assertEquals(BleScannerController.MAX_IMMEDIATE_SYNC_PEERS, count)
        assertEquals(listOf("peer-5", "peer-4", "peer-3", "peer-2"), dialed.map { it.deviceKey })

        val peer5Hex = byteArrayOf(0x50, 0, 0, 0, 0, 0, 0, 5).joinToString("") { "%02x".format(it) }
        controller.recordDialFailure(peer5Hex)
        dialed.clear()
        controller.triggerImmediateSync()
        assertFalse(dialed.any { it.deviceKey == "peer-5" })
    }

    @Test
    fun capsTrackedBeaconsAt128() {
        val policy = BleScanPolicy(clockMs = { 0L })
        for (i in 0 until 200) {
            val id = ByteArray(8).apply {
                this[6] = ((i ushr 8) and 0xFF).toByte()
                this[7] = (i and 0xFF).toByte()
            }
            policy.shouldInitiate(BeaconPayload(0x0080, id), "dev-$i", null, 0L)
        }
        assertEquals(128, policy.trackedBeaconCount())
    }
}
