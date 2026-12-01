package com.bitchat.android.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerProfileResolverTest {

    @Test
    fun `background normal without peers scans one second per minute`() {
        val profile = resolve(battery = 80, background = true, peers = false)

        assertEquals(PowerManager.BatteryBand.NORMAL, profile.batteryBand)
        assertEquals(1_000L, profile.ble.scanOnMs)
        assertEquals(59_000L, profile.ble.scanOffMs)
        assertFalse(profile.ble.continuousScan)
        assertEquals(8, profile.ble.maxConnections)
        assertEquals(60_000L, profile.meshAnnouncementIntervalMs)
    }

    @Test
    fun `any direct transport peer accelerates background BLE discovery to thirty seconds`() {
        val profile = resolve(battery = 80, background = true, peers = true)

        assertEquals(1_000L, profile.ble.scanOnMs)
        assertEquals(29_000L, profile.ble.scanOffMs)
    }

    @Test
    fun `background low profile uses selected wifi and nostr cadence`() {
        val profile = resolve(battery = 20, background = true)

        assertEquals(PowerManager.BatteryBand.LOW, profile.batteryBand)
        assertEquals(20_000L, profile.wifiAware.tcpKeepAliveMs)
        assertEquals(120_000L, profile.wifiAware.discoveryKeepAliveMs)
        assertEquals(120_000L, profile.wifiAware.connectionMaintenanceMs)
        assertEquals(600_000L, profile.wifiAware.discoveryIdleRefreshMs)
        assertEquals(900_000L, profile.wifiAware.discoveryStaleMs)
        assertEquals(600_000L, profile.nostr.presenceHeartbeatMinMs)
        assertEquals(600_000L, profile.nostr.subscriptionValidationMs)
        assertEquals(120_000L, profile.meshAnnouncementIntervalMs)
    }

    @Test
    fun `background critical profile uses slowest wifi and nostr cadence without reducing connections`() {
        val profile = resolve(battery = 10, background = true, peers = true)

        assertEquals(PowerManager.BatteryBand.CRITICAL, profile.batteryBand)
        assertEquals(30_000L, profile.wifiAware.tcpKeepAliveMs)
        assertEquals(180_000L, profile.wifiAware.discoveryKeepAliveMs)
        assertEquals(180_000L, profile.wifiAware.connectionMaintenanceMs)
        assertEquals(900_000L, profile.wifiAware.discoveryIdleRefreshMs)
        assertEquals(1_200_000L, profile.wifiAware.discoveryStaleMs)
        assertEquals(900_000L, profile.nostr.presenceHeartbeatMinMs)
        assertEquals(900_000L, profile.nostr.subscriptionValidationMs)
        assertEquals(300_000L, profile.meshAnnouncementIntervalMs)
        assertEquals(8, profile.ble.maxConnections)
    }

    @Test
    fun `foreground normal preserves balanced BLE cadence`() {
        val profile = resolve(battery = 80, background = false)

        assertEquals(PowerManager.PowerMode.BALANCED, profile.mode)
        assertEquals(8_000L, profile.ble.scanOnMs)
        assertEquals(2_000L, profile.ble.scanOffMs)
        assertEquals(5_000L, profile.wifiAware.tcpKeepAliveMs)
        assertEquals(30_000L, profile.meshAnnouncementIntervalMs)
    }

    @Test
    fun `foreground charging is performance but background charging stays power limited`() {
        val foreground = PowerProfileResolver.resolve(80, true, false, false)
        val background = PowerProfileResolver.resolve(80, true, true, false)

        assertEquals(PowerManager.PowerMode.PERFORMANCE, foreground.mode)
        assertTrue(foreground.ble.continuousScan)
        assertEquals(PowerManager.PowerMode.POWER_SAVER, background.mode)
        assertFalse(background.ble.continuousScan)
        assertEquals(59_000L, background.ble.scanOffMs)
    }

    @Test
    fun `battery thresholds are inclusive`() {
        assertEquals(PowerManager.BatteryBand.NORMAL, resolve(21, true).batteryBand)
        assertEquals(PowerManager.BatteryBand.LOW, resolve(20, true).batteryBand)
        assertEquals(PowerManager.BatteryBand.LOW, resolve(11, true).batteryBand)
        assertEquals(PowerManager.BatteryBand.CRITICAL, resolve(10, true).batteryBand)
    }

    @Test
    fun `rediscovery burst runs continuous scan and balanced mode in background for 90 seconds`() {
        val triggeredAt = 10_000L
        val burstUntil = triggeredAt + PowerProfileResolver.REDISCOVERY_BURST_MS

        val duringStart = PowerProfileResolver.resolveAt(
            nowMs = triggeredAt,
            batteryLevel = 80,
            isCharging = false,
            isBackground = true,
            hasDirectPeers = false,
            burstUntilMs = burstUntil
        )
        assertEquals(PowerManager.PowerMode.BALANCED, duringStart.mode)
        assertTrue(duringStart.ble.continuousScan)
        assertEquals(Long.MAX_VALUE, duringStart.ble.scanOnMs)
        assertEquals(0L, duringStart.ble.scanOffMs)
        assertTrue(duringStart.isRediscoveryBurst)
        // Background Wi-Fi Aware and Nostr cadences remain background-paced.
        assertEquals(60_000L, duringStart.meshAnnouncementIntervalMs)
        assertEquals(300_000L, duringStart.nostr.presenceHeartbeatMinMs)

        val lastBurstMs = PowerProfileResolver.resolveAt(
            nowMs = triggeredAt + 89_999L,
            batteryLevel = 10,
            isCharging = false,
            isBackground = true,
            hasDirectPeers = false,
            burstUntilMs = burstUntil
        )
        assertEquals(PowerManager.PowerMode.BALANCED, lastBurstMs.mode)
        assertTrue(lastBurstMs.ble.continuousScan)
        assertTrue(lastBurstMs.isRediscoveryBurst)

        val afterBurst = PowerProfileResolver.resolveAt(
            nowMs = triggeredAt + 90_000L,
            batteryLevel = 80,
            isCharging = false,
            isBackground = true,
            hasDirectPeers = false,
            burstUntilMs = burstUntil
        )
        assertEquals(PowerManager.PowerMode.POWER_SAVER, afterBurst.mode)
        assertFalse(afterBurst.ble.continuousScan)
        assertEquals(1_000L, afterBurst.ble.scanOnMs)
        assertEquals(59_000L, afterBurst.ble.scanOffMs)
        assertFalse(afterBurst.isRediscoveryBurst)
    }

    @Test
    fun `rediscovery burst preserves performance mode while foreground charging`() {
        val profile = PowerProfileResolver.resolve(
            batteryLevel = 80,
            isCharging = true,
            isBackground = false,
            hasDirectPeers = false,
            rediscoveryBurstActive = true
        )

        assertEquals(PowerManager.PowerMode.PERFORMANCE, profile.mode)
        assertTrue(profile.ble.continuousScan)
        assertTrue(profile.isRediscoveryBurst)
    }

    @Test
    fun `background without peers scans 2s on 18s off for 10 minutes after a direct peer was seen`() {
        val peerLostAt = 100_000L
        val burstUntil = peerLostAt + PowerProfileResolver.REDISCOVERY_BURST_MS

        // During the 90s rediscovery burst: continuous scan + BALANCED mode.
        val duringBurst = PowerProfileResolver.resolveAt(
            nowMs = peerLostAt + 30_000L,
            batteryLevel = 80,
            isCharging = false,
            isBackground = true,
            hasDirectPeers = false,
            burstUntilMs = burstUntil,
            lastDirectPeerSeenMs = peerLostAt
        )
        assertEquals(PowerManager.PowerMode.BALANCED, duringBurst.mode)
        assertTrue(duringBurst.ble.continuousScan)
        assertTrue(duringBurst.isRediscoveryBurst)

        // Immediately after the 90s burst (still within 10 minutes): 2s on / 18s off.
        val afterBurstRecent = PowerProfileResolver.resolveAt(
            nowMs = peerLostAt + 90_000L,
            batteryLevel = 80,
            isCharging = false,
            isBackground = true,
            hasDirectPeers = false,
            burstUntilMs = burstUntil,
            lastDirectPeerSeenMs = peerLostAt
        )
        assertEquals(PowerManager.PowerMode.POWER_SAVER, afterBurstRecent.mode)
        assertFalse(afterBurstRecent.ble.continuousScan)
        assertEquals(2_000L, afterBurstRecent.ble.scanOnMs)
        assertEquals(18_000L, afterBurstRecent.ble.scanOffMs)
        assertFalse(afterBurstRecent.isRediscoveryBurst)

        // Last millisecond of the 10-minute window still uses 2s / 18s.
        val endOfTenMinutes = PowerProfileResolver.resolveAt(
            nowMs = peerLostAt + PowerProfileResolver.RECENT_PEER_WINDOW_MS - 1L,
            batteryLevel = 80,
            isCharging = false,
            isBackground = true,
            hasDirectPeers = false,
            burstUntilMs = burstUntil,
            lastDirectPeerSeenMs = peerLostAt
        )
        assertEquals(2_000L, endOfTenMinutes.ble.scanOnMs)
        assertEquals(18_000L, endOfTenMinutes.ble.scanOffMs)

        // At 10 minutes and beyond: returns to 1s on / 59s off to save battery.
        val expiredTenMinutes = PowerProfileResolver.resolveAt(
            nowMs = peerLostAt + PowerProfileResolver.RECENT_PEER_WINDOW_MS,
            batteryLevel = 80,
            isCharging = false,
            isBackground = true,
            hasDirectPeers = false,
            burstUntilMs = burstUntil,
            lastDirectPeerSeenMs = peerLostAt
        )
        assertEquals(PowerManager.PowerMode.POWER_SAVER, expiredTenMinutes.mode)
        assertFalse(expiredTenMinutes.ble.continuousScan)
        assertEquals(1_000L, expiredTenMinutes.ble.scanOnMs)
        assertEquals(59_000L, expiredTenMinutes.ble.scanOffMs)
    }

    @Test
    fun `background with active direct peers keeps 1s on 29s off even when peer was seen recently`() {
        val profile = PowerProfileResolver.resolve(
            batteryLevel = 80,
            isCharging = false,
            isBackground = true,
            hasDirectPeers = true,
            rediscoveryBurstActive = false,
            directPeerSeenRecently = true
        )

        assertEquals(PowerManager.PowerMode.POWER_SAVER, profile.mode)
        assertFalse(profile.ble.continuousScan)
        assertEquals(1_000L, profile.ble.scanOnMs)
        assertEquals(29_000L, profile.ble.scanOffMs)
    }

    @Test
    fun `peer-lost rediscovery burst cooldown allows first burst and enforces 5 minute gap`() {
        val t0 = 1_000_000L
        assertTrue(PowerProfileResolver.canTriggerPeerLostBurst(t0, null))
        assertFalse(PowerProfileResolver.canTriggerPeerLostBurst(t0 + 1_000L, t0))
        assertFalse(
            PowerProfileResolver.canTriggerPeerLostBurst(
                t0 + PowerProfileResolver.PEER_LOST_BURST_COOLDOWN_MS - 1L,
                t0
            )
        )
        assertTrue(
            PowerProfileResolver.canTriggerPeerLostBurst(
                t0 + PowerProfileResolver.PEER_LOST_BURST_COOLDOWN_MS,
                t0
            )
        )
    }

    private fun resolve(
        battery: Int,
        background: Boolean,
        peers: Boolean = false
    ) = PowerProfileResolver.resolve(
        batteryLevel = battery,
        isCharging = false,
        isBackground = background,
        hasDirectPeers = peers
    )
}
