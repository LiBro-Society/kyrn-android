package app.kyrn.nostr

import app.kyrn.feed.Nip65RelayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RelayUrlRuleTest {
    private val ownPool = listOf(
        "wss://relay.kyrn.app",
        "wss://relay.primal.net",
        "wss://relay.nostr.net",
        "wss://nos.lol",
        "wss://nostr.mom",
        "wss://relay.snort.social"
    )

    private val exactly200 = "wss://" + "a".repeat(63) + "." + "b".repeat(63) + "." + "c".repeat(62) + ".com"
    private val over200 = "wss://" + "a".repeat(63) + "." + "b".repeat(63) + "." + "c".repeat(63) + ".com"
    private val label64 = "wss://" + "a".repeat(64) + ".com"

    private val accepted = listOf(
        "wss://relay.example.com",
        "wss://relay.example.com:7777",
        "wss://relay.example.com/inbox",
        "wss://xn--bcher-kva.example",
        exactly200
    ) + ownPool

    private val rejected = listOf(
        "ws://relay.example.com",
        "https://relay.example.com",
        "wss://localhost",
        "wss://localhost:4869",
        "wss://127.0.0.1",
        "wss://10.0.0.5",
        "wss://192.168.1.1:8443",
        "wss://172.16.0.1",
        "wss://169.254.1.1",
        "wss://100.64.0.1",
        "wss://0.0.0.0",
        "wss://127.1",
        "wss://0x7f.0.0.1",
        "wss://2130706433",
        "wss://[::1]",
        "wss://[fe80::1]",
        "wss://[::ffff:127.0.0.1]",
        "wss://printer.local",
        "wss://foo.localhost",
        "wss://abc.onion",
        "wss://db.internal",
        "wss://nas.lan",
        "wss://router.home.arpa",
        "wss://box.localdomain",
        "wss://user@relay.example.com",
        "wss://user:pw@relay.example.com",
        "wss://relay.example.com?x=1",
        "wss://relay.example.com#f",
        "wss://relay.example.com:0",
        "wss://relay.example.com:65536",
        "wss://relay.example.com/../x",
        "wss://relay.example.com//x",
        "wss://-a.example.com",
        "wss://a-.example.com",
        "wss://example..com",
        "wss://example.com.",
        "wss://nodot",
        "wss://a.123",
        label64,
        over200
    )

    private fun assertAllRejected(urls: List<String>) {
        urls.forEach { url -> assertNull(url, RelayUrlRule.normalize(url)) }
    }

    @Test
    fun accepts_plain_wss() {
        assertEquals("wss://relay.example.com", RelayUrlRule.normalize("wss://relay.example.com"))
    }

    @Test
    fun trims_lowercases_and_drops_slash() {
        assertEquals("wss://relay.example.com", RelayUrlRule.normalize("  WSS://Relay.Example.COM/ "))
    }

    @Test
    fun keeps_port() {
        assertEquals("wss://relay.example.com:7777", RelayUrlRule.normalize("wss://relay.example.com:7777"))
    }

    @Test
    fun keeps_path() {
        assertEquals("wss://relay.example.com/inbox", RelayUrlRule.normalize("wss://relay.example.com/inbox"))
    }

    @Test
    fun accepts_punycode_host() {
        assertEquals("wss://xn--bcher-kva.example", RelayUrlRule.normalize("wss://xn--bcher-kva.example"))
    }

    @Test
    fun own_pool_passes_unchanged() {
        ownPool.forEach { url -> assertEquals(url, RelayUrlRule.normalize(url)) }
    }

    @Test
    fun accepts_exactly_200_chars() {
        assertEquals(200, exactly200.length)
        assertEquals(exactly200, RelayUrlRule.normalize(exactly200))
    }

    @Test
    fun rejects_null_empty_and_blank() {
        assertNull(RelayUrlRule.normalize(null))
        assertNull(RelayUrlRule.normalize(""))
        assertNull(RelayUrlRule.normalize("   "))
    }

    @Test
    fun rejects_other_schemes() {
        assertAllRejected(listOf("ws://relay.example.com", "https://relay.example.com"))
    }

    @Test
    fun rejects_localhost_names() {
        assertAllRejected(listOf("wss://localhost", "wss://localhost:4869"))
    }

    @Test
    fun rejects_ip_literals_in_any_spelling() {
        assertAllRejected(
            listOf(
                "wss://127.0.0.1", "wss://10.0.0.5", "wss://192.168.1.1:8443", "wss://172.16.0.1",
                "wss://169.254.1.1", "wss://100.64.0.1", "wss://0.0.0.0", "wss://127.1",
                "wss://0x7f.0.0.1", "wss://2130706433"
            )
        )
    }

    @Test
    fun rejects_ipv6_literals() {
        assertAllRejected(listOf("wss://[::1]", "wss://[fe80::1]", "wss://[::ffff:127.0.0.1]"))
    }

    @Test
    fun rejects_local_only_names() {
        assertAllRejected(
            listOf(
                "wss://printer.local", "wss://foo.localhost", "wss://abc.onion", "wss://db.internal",
                "wss://nas.lan", "wss://router.home.arpa", "wss://box.localdomain"
            )
        )
    }

    @Test
    fun rejects_user_info_query_and_fragment() {
        assertAllRejected(
            listOf(
                "wss://user@relay.example.com", "wss://user:pw@relay.example.com",
                "wss://relay.example.com?x=1", "wss://relay.example.com#f"
            )
        )
    }

    @Test
    fun rejects_bad_ports() {
        assertAllRejected(listOf("wss://relay.example.com:0", "wss://relay.example.com:65536"))
    }

    @Test
    fun rejects_dot_and_slash_tricks_in_path() {
        assertAllRejected(listOf("wss://relay.example.com/../x", "wss://relay.example.com//x"))
    }

    @Test
    fun rejects_bad_host_labels() {
        assertAllRejected(
            listOf(
                "wss://-a.example.com", "wss://a-.example.com", "wss://example..com",
                "wss://example.com.", "wss://nodot", "wss://a.123"
            )
        )
    }

    @Test
    fun rejects_label_over_63_chars() {
        assertAllRejected(listOf(label64))
    }

    @Test
    fun rejects_over_200_chars() {
        assertEquals(201, over200.length)
        assertAllRejected(listOf(over200))
    }

    @Test
    fun all_listed_inputs_are_handled_the_same_by_both_wrappers() {
        val inputs: List<String?> = listOf<String?>(null) + accepted + rejected
        inputs.forEach { input ->
            val expected = RelayUrlRule.normalize(input)
            assertEquals("nip65 $input", expected, Nip65RelayList.normalizeRelayUrl(input))
            assertEquals("nip17 $input", expected, Nip17InboxRelays.normalizeRelayUrl(input))
        }
    }

    @Test
    fun accepted_inputs_normalize_as_expected() {
        accepted.forEach { url -> assertEquals(url, RelayUrlRule.normalize(url)) }
    }

    @Test
    fun nip65_parse_keeps_only_public_write_relay() {
        val event = NostrEvent(
            pubkey = "a".repeat(64),
            createdAt = 1_700_000_000,
            kind = NostrKind.RELAY_LIST,
            tags = listOf(
                listOf("r", "wss://192.168.1.1:8443"),
                listOf("r", "wss://localhost:4869"),
                listOf("r", "ws://10.0.0.5"),
                listOf("r", "wss://nas.local"),
                listOf("r", "wss://relay.example.com", "write")
            ),
            content = ""
        )
        val entries = Nip65RelayList.parse(event)
        assertEquals(1, entries.size)
        assertEquals(
            Nip65RelayList.RelayEntry("wss://relay.example.com", read = false, write = true),
            entries[0]
        )
    }
}
