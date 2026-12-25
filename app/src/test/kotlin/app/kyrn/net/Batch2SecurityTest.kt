package app.kyrn.net

import app.kyrn.feed.media.BlossomServers
import app.kyrn.nostr.AccountAliasRegistry
import app.kyrn.nostr.NostrIdentity
import app.kyrn.nostr.OnlineDmService
import app.kyrn.nostr.RelayHealth
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Batch2SecurityTest {
    @After
    fun tearDown() {
        val ctx = RuntimeEnvironment.getApplication()
        RouteController.setMode(ctx, RouteMode.DIRECT)
        HttpClientProvider.allowLocalAddressesForTests = false
        HttpClientProvider.allowCleartextForTests = false
        HttpClientProvider.reset()
    }

    @Test
    fun okHttpResetClearsMediaStreamClient() {
        HttpClientProvider.allowLocalAddressesForTests = false
        HttpClientProvider.reset()
        val first = HttpClientProvider.mediaStreamClient()
        HttpClientProvider.reset()
        val second = HttpClientProvider.mediaStreamClient()
        assertNotSame(first, second)
    }

    @Test
    fun okHttpProductionSpecsOmitCleartext() {
        HttpClientProvider.allowLocalAddressesForTests = false
        HttpClientProvider.allowCleartextForTests = false
        HttpClientProvider.reset()
        assertEquals(listOf(HttpClientProvider.TLS_CONNECTION_SPEC), HttpClientProvider.httpClient().connectionSpecs)
        assertEquals(listOf(HttpClientProvider.TLS_CONNECTION_SPEC), HttpClientProvider.webSocketClient().connectionSpecs)
        assertEquals(listOf(HttpClientProvider.TLS_CONNECTION_SPEC), HttpClientProvider.mediaClient().connectionSpecs)
    }

    @Test
    fun torEnabledWithoutSocksAddressFailsClosed() {
        val ctx = RuntimeEnvironment.getApplication()
        RouteController.setMode(ctx, RouteMode.TOR)
        HttpClientProvider.allowLocalAddressesForTests = false
        HttpClientProvider.reset()

        val routed = HttpClientProvider.routedHttpClient()
        assertEquals(HttpClientProvider.Route.TOR, routed.route)
        val err = runCatching {
            routed.client.newCall(Request.Builder().url("https://example.com/").build()).execute()
        }.exceptionOrNull()
        assertTrue("Expected IOException when Tor is ON without SOCKS, got $err", err is IOException)
    }

    @Test
    fun cachedDirectClientIsInvalidatedImmediatelyWhenTorIsEnabled() {
        val ctx = RuntimeEnvironment.getApplication()
        RouteController.setMode(ctx, RouteMode.DIRECT)
        HttpClientProvider.allowLocalAddressesForTests = false
        HttpClientProvider.reset()

        val direct = HttpClientProvider.routedHttpClient()
        assertEquals(HttpClientProvider.Route.DIRECT, direct.route)

        RouteController.setMode(ctx, RouteMode.TOR)
        val afterToggle = HttpClientProvider.routedHttpClient()
        assertEquals(HttpClientProvider.Route.TOR, afterToggle.route)
        assertNotSame(direct.client, afterToggle.client)
        val err = runCatching {
            afterToggle.client.newCall(Request.Builder().url("https://example.com/").build()).execute()
        }.exceptionOrNull()
        assertTrue("Expected fail-closed IOException after Tor toggle, got $err", err is IOException)
    }

    @Test
    fun blossomServersNormalizeRejectsLocalPrivateAndUserinfoHosts() {
        assertNull(BlossomServers.normalize("https://127.0.0.1"))
        assertNull(BlossomServers.normalize("https://192.168.1.1:8443"))
        assertNull(BlossomServers.normalize("https://[::1]"))
        assertNull(BlossomServers.normalize("https://localhost"))
        assertNull(BlossomServers.normalize("https://nas.local"))
        assertNull(BlossomServers.normalize("https://user:pass@blossom.primal.net"))
        assertNull(BlossomServers.normalize("http://blossom.primal.net"))
        assertEquals("https://blossom.primal.net", BlossomServers.normalize("https://Blossom.Primal.Net/"))
    }

    @Test
    fun relayHealthRejectsCleartextWsAndMalformedProbeFrames() {
        assertNull(RelayHealth.normalizeUrl("ws://relay.damus.io"))
        assertNull(RelayHealth.normalizeUrl("wss://127.0.0.1:8080"))
        assertNull(RelayHealth.normalizeUrl("wss://localhost"))
        assertEquals("wss://relay.damus.io", RelayHealth.normalizeUrl("WSS://Relay.Damus.io/"))

        val huge = "[\"" + "A".repeat(70_000) + "\"]"
        assertEquals(RelayHealth.ProbeMessage.OTHER, RelayHealth.parseProbeMessage(huge))

        val rng = Random(0xB202L)
        repeat(250) {
            val len = rng.nextInt(128)
            val s = buildString(len) {
                repeat(len) { append((rng.nextInt(128)).toChar()) }
            }
            val parsed = RelayHealth.parseProbeMessage(s)
            assertTrue(parsed in RelayHealth.ProbeMessage.entries)
        }
    }

    @Test
    fun nostrIdentityTrimsPrivateKeyAndGeohashRegistryClearsSynchronously() {
        val ctx = RuntimeEnvironment.getApplication()
        AccountAliasRegistry.initialize(ctx)
        AccountAliasRegistry.put("nostr_0123456789abcdef", "a".repeat(64))
        assertTrue(AccountAliasRegistry.clear())
        assertNull(AccountAliasRegistry.get("nostr_0123456789abcdef"))

        val gen = NostrIdentity.generate()
        val padded = NostrIdentity.fromPrivateKey("  ${gen.privateKeyHex.uppercase()} \n")
        assertEquals(gen.privateKeyHex.lowercase(), padded.privateKeyHex)

        OnlineDmService.clearPendingAccept()
    }
}
