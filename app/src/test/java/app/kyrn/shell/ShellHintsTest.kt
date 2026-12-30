package app.kyrn.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellHintsTest {
    @Test
    fun pillIsHiddenOnlineAndNamesNearbyWhenAGatewayIsThere() {
        assertEquals(OfflinePill.HIDDEN, ShellHints.pill(online = true, nearbyGateway = false))
        assertEquals(OfflinePill.HIDDEN, ShellHints.pill(online = true, nearbyGateway = true))
        assertEquals(OfflinePill.VIA_NEARBY, ShellHints.pill(online = false, nearbyGateway = true))
        assertEquals(OfflinePill.OFFLINE, ShellHints.pill(online = false, nearbyGateway = false))
        assertEquals(
            OfflinePill.NEARBY_PEERS,
            ShellHints.pill(online = false, nearbyGateway = false, nearbyPeers = true, radioState = NearbyRadioState.READY)
        )
        assertEquals(
            OfflinePill.BLUETOOTH_OFF,
            ShellHints.pill(online = false, nearbyGateway = false, nearbyPeers = false, radioState = NearbyRadioState.BLUETOOTH_OFF)
        )
        assertEquals(
            OfflinePill.BLUETOOTH_OFF,
            ShellHints.pill(online = false, nearbyGateway = true, nearbyPeers = true, radioState = NearbyRadioState.BLUETOOTH_OFF)
        )
        assertEquals(
            OfflinePill.NEARBY_OFF,
            ShellHints.pill(online = false, nearbyGateway = false, nearbyPeers = false, radioState = NearbyRadioState.STOPPED_BY_USER)
        )
        assertEquals(
            OfflinePill.OFFLINE,
            ShellHints.pill(online = false, nearbyGateway = false, nearbyPeers = true, radioState = NearbyRadioState.NOT_SUPPORTED)
        )
    }

    @Test
    fun nearbyDotOnlyWhileOfflineWithNearbyOn() {
        assertTrue(ShellHints.nearbyDot(online = false, nearbyOn = true))
        assertFalse(ShellHints.nearbyDot(online = true, nearbyOn = true))
        assertFalse(ShellHints.nearbyDot(online = false, nearbyOn = false))
    }

    @Test
    fun unseenAlertsAreThoseNewerThanTheLastVisit() {
        assertEquals(2, ShellHints.unseenAlerts(listOf(100L, 200L, 300L), seenAt = 150L))
        assertEquals(0, ShellHints.unseenAlerts(listOf(100L), seenAt = 100L))
        assertEquals(3, ShellHints.unseenAlerts(listOf(1L, 2L, 3L), seenAt = 0L))
    }

    @Test
    fun badgeTextHidesZeroAndCapsAtNinetyNine() {
        assertNull(ShellHints.badgeText(0))
        assertEquals("3", ShellHints.badgeText(3))
        assertEquals("99", ShellHints.badgeText(99))
        assertEquals("99+", ShellHints.badgeText(100))
    }

    @Test
    fun balanceIsShownWithTwoDecimalsAndNotRounded() {
        assertEquals("0.00", ShellHints.balanceText(0L))
        assertEquals("42.50", ShellHints.balanceText(4_250_000_000L))
        assertEquals("1.00", ShellHints.balanceText(100_000_000L))
        assertEquals("0.99", ShellHints.balanceText(99_999_999L))
    }
}
