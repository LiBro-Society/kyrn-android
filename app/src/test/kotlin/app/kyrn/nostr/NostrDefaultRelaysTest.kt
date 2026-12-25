package app.kyrn.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class NostrDefaultRelaysTest {
    @Test
    fun `defaultRelays puts relay_kyrn_app first and removes old Cloud Run relay`() {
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
        assertFalse(relays.contains("wss://kyrn-relay-756959197711.us-east1.run.app"))
    }
}
