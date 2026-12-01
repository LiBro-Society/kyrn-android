package com.bitchat.android.mesh

import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], manifest = Config.NONE)
class PowerManagerCooldownTest {

    @Test
    fun `peer-lost burst has 5 minute cooldown while foreground and bluetooth-on stay unthrottled`() {
        var now = 10_000L
        val pm = PowerManager(
            context = RuntimeEnvironment.getApplication(),
            nowMs = { now },
            registerSystemHooks = false
        )
        try {
            // First peer loss starts the 90s rediscovery burst.
            pm.onDirectPeerLost()
            assertTrue(pm.profile.value.isRediscoveryBurst)

            // Burst expires after 90s.
            now += PowerProfileResolver.REDISCOVERY_BURST_MS
            pm.onStateChanged(mock<LifecycleOwner>(), Lifecycle.Event.ON_STOP)
            assertFalse(pm.profile.value.isRediscoveryBurst)

            // Second peer loss inside 5m cooldown is suppressed.
            now += 60_000L
            pm.onDirectPeerLost()
            assertFalse(pm.profile.value.isRediscoveryBurst)

            // Foreground and Bluetooth-on bursts still trigger during peer-lost cooldown.
            pm.triggerRediscoveryBurst("bluetooth-on")
            assertTrue(pm.profile.value.isRediscoveryBurst)

            now += PowerProfileResolver.REDISCOVERY_BURST_MS
            pm.onStateChanged(mock<LifecycleOwner>(), Lifecycle.Event.ON_STOP)
            assertFalse(pm.profile.value.isRediscoveryBurst)

            pm.onStateChanged(mock<LifecycleOwner>(), Lifecycle.Event.ON_START)
            assertTrue(pm.profile.value.isRediscoveryBurst)

            now += PowerProfileResolver.REDISCOVERY_BURST_MS
            pm.onStateChanged(mock<LifecycleOwner>(), Lifecycle.Event.ON_STOP)
            assertFalse(pm.profile.value.isRediscoveryBurst)

            // Once 5 minutes have elapsed since the first peer-lost burst, peer loss triggers again.
            now = 10_000L + PowerProfileResolver.PEER_LOST_BURST_COOLDOWN_MS
            pm.onDirectPeerLost()
            assertTrue(pm.profile.value.isRediscoveryBurst)
        } finally {
            pm.shutdown()
        }
    }
}
