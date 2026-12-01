package com.bitchat.android.feed

import com.bitchat.android.net.TorMode
import com.bitchat.android.net.TorPreferenceManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ConnectionAdvisorTest {

    @Before
    fun setUp() {
        ConnectionAdvisor.reset()
        ConnectionAdvisor.torEnabledProvider = { false }
    }

    @After
    fun tearDown() {
        ConnectionAdvisor.reset()
        ConnectionAdvisor.torEnabledProvider = { false }
    }

    @Test
    fun torDefaultModeIsOff() {
        assertEquals(TorMode.OFF, TorPreferenceManager.DEFAULT_MODE)
    }

    @Test
    fun directStallOffersTryTorOnceThenTurnOffTorThenRetry() {
        var torOn = false
        ConnectionAdvisor.torEnabledProvider = { torOn }
        var retries = 0

        // 1. Direct connection stalls (Tor OFF) -> offers "Try Tor"
        ConnectionAdvisor.onWaitStarted(ConnectionAdvisor.Lane.FEED_RELAYS, nowMs = 1_000L) { retries++ }
        ConnectionAdvisor.checkStall(nowMs = 1_000L + ConnectionAdvisor.SILENCE_STALL_MS)

        val firstBanner = ConnectionAdvisor.banner.value
        assertNotNull(firstBanner)
        assertEquals("Try Tor", firstBanner?.actionLabel)
        assertTrue(firstBanner?.turnOnTor == true)
        assertFalse(firstBanner?.turnOffTor == true)

        var enabledCalled = 0
        var disabledCalled = 0
        ConnectionAdvisor.performAction(
            nowMs = 20_000L,
            disableTor = { disabledCalled++; torOn = false },
            enableTor = { enabledCalled++; torOn = true }
        )
        assertEquals(1, enabledCalled)
        assertEquals(0, disabledCalled)
        assertEquals(1, retries)
        assertTrue(torOn)
        assertNull(ConnectionAdvisor.banner.value)

        // 2. Tor also stalls -> offers "Turn off Tor"
        ConnectionAdvisor.checkStall(nowMs = 20_000L + ConnectionAdvisor.SILENCE_STALL_MS)
        val secondBanner = ConnectionAdvisor.banner.value
        assertNotNull(secondBanner)
        assertEquals("Turn off Tor", secondBanner?.actionLabel)
        assertTrue(secondBanner?.turnOffTor == true)
        assertFalse(secondBanner?.turnOnTor == true)

        ConnectionAdvisor.performAction(
            nowMs = 40_000L,
            disableTor = { disabledCalled++; torOn = false },
            enableTor = { enabledCalled++; torOn = true }
        )
        assertEquals(1, enabledCalled)
        assertEquals(1, disabledCalled)
        assertEquals(2, retries)
        assertFalse(torOn)

        // 3. Direct stalls again -> offers plain "Retry" without looping Tor toggles
        ConnectionAdvisor.checkStall(nowMs = 40_000L + ConnectionAdvisor.SILENCE_STALL_MS)
        val thirdBanner = ConnectionAdvisor.banner.value
        assertNotNull(thirdBanner)
        assertEquals("Retry", thirdBanner?.actionLabel)
        assertFalse(thirdBanner?.turnOnTor == true)
        assertFalse(thirdBanner?.turnOffTor == true)
    }

    @Test
    fun torOnStallOffersTurnOffTorDirectly() {
        var torOn = true
        ConnectionAdvisor.torEnabledProvider = { torOn }

        repeat(ConnectionAdvisor.FAILURE_THRESHOLD) { i ->
            ConnectionAdvisor.recordFailure(
                lane = ConnectionAdvisor.Lane.FEED_RELAYS,
                nowMs = 1_000L + i * 100L,
                anyRelayWorking = false
            )
        }

        val banner = ConnectionAdvisor.banner.value
        assertNotNull(banner)
        assertEquals("Turn off Tor", banner?.actionLabel)
        assertTrue(banner?.turnOffTor == true)
        assertFalse(banner?.turnOnTor == true)

        ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.FEED_RELAYS)
        assertNull(ConnectionAdvisor.banner.value)
    }

    @Test
    fun workingRelayClearsStallAndSuppressesBanner() {
        ConnectionAdvisor.recordFailure(
            lane = ConnectionAdvisor.Lane.FEED_RELAYS,
            nowMs = 1_000L,
            anyRelayWorking = true
        )
        assertNull(ConnectionAdvisor.banner.value)
    }
}
