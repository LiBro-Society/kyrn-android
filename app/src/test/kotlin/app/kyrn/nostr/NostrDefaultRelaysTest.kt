package app.kyrn.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NostrDefaultRelaysTest {
    @Test
    fun `defaultRelays puts relay_kyrn_app first and uses canonical wss relays`() {
        val relays = RelayPool.defaultRelays()
        assertEquals(
            listOf(
                "wss://relay.kyrn.app",
                "wss://relay.primal.net",
                "wss://relay.nostr.net",
                "wss://nos.lol",
                "wss://nostr.mom",
                "wss://relay.snort.social"
            ),
            relays
        )
        assertTrue(relays.all { it.startsWith("wss://") })
    }
}
