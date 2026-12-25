package app.kyrn.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

private const val NOW = 1_700_000_000L

class Nip17InboxRelaysTest {
    private val author = NostrIdentity.generate()
    private val other = NostrIdentity.generate()

    private fun relayTags(vararg urls: String): List<List<String>> = urls.map { listOf("relay", it) }

    private fun signed(
        tags: List<List<String>>,
        kind: Int = NostrKind.DM_RELAY_LIST,
        createdAt: Int = NOW.toInt(),
        identity: NostrIdentity = author
    ): NostrEvent = NostrEvent(
        pubkey = identity.publicKeyHex,
        createdAt = createdAt,
        kind = kind,
        tags = tags,
        content = ""
    ).sign(identity.privateKeyHex)

    private fun parse(event: NostrEvent, expectedAuthor: String = author.publicKeyHex): List<String>? =
        Nip17InboxRelays.parseVerified(event, expectedAuthor, NOW)

    @Test
    fun normalize_accepts_plain_wss() {
        assertEquals("wss://relay.example.com", Nip17InboxRelays.normalizeRelayUrl("wss://relay.example.com"))
    }

    @Test
    fun normalize_trims_whitespace() {
        assertEquals("wss://relay.example.com", Nip17InboxRelays.normalizeRelayUrl("  wss://relay.example.com \t"))
    }

    @Test
    fun normalize_lowercases() {
        assertEquals("wss://relay.example.com", Nip17InboxRelays.normalizeRelayUrl("WSS://Relay.Example.COM"))
    }

    @Test
    fun normalize_strips_trailing_slashes() {
        assertEquals("wss://relay.example.com", Nip17InboxRelays.normalizeRelayUrl("wss://relay.example.com/"))
        assertEquals("wss://relay.example.com", Nip17InboxRelays.normalizeRelayUrl("wss://relay.example.com///"))
    }

    @Test
    fun normalize_keeps_path() {
        assertEquals("wss://relay.example.com/inbox", Nip17InboxRelays.normalizeRelayUrl("wss://relay.example.com/inbox"))
    }

    @Test
    fun normalize_keeps_port() {
        assertEquals("wss://relay.example.com:7777", Nip17InboxRelays.normalizeRelayUrl("wss://relay.example.com:7777"))
    }

    @Test
    fun normalize_rejects_null_and_empty() {
        assertNull(Nip17InboxRelays.normalizeRelayUrl(null))
        assertNull(Nip17InboxRelays.normalizeRelayUrl(""))
        assertNull(Nip17InboxRelays.normalizeRelayUrl("   "))
    }

    @Test
    fun normalize_rejects_non_wss_schemes() {
        assertNull(Nip17InboxRelays.normalizeRelayUrl("ws://relay.example.com"))
        assertNull(Nip17InboxRelays.normalizeRelayUrl("https://x.com"))
        assertNull(Nip17InboxRelays.normalizeRelayUrl("relay.example.com"))
        assertNull(Nip17InboxRelays.normalizeRelayUrl("wss:/relay.example.com"))
    }

    @Test
    fun normalize_rejects_empty_host() {
        assertNull(Nip17InboxRelays.normalizeRelayUrl("wss://"))
        assertNull(Nip17InboxRelays.normalizeRelayUrl("wss:///"))
    }

    @Test
    fun normalize_rejects_localhost_and_ip_literals() {
        assertNull(Nip17InboxRelays.normalizeRelayUrl("wss://localhost"))
        assertNull(Nip17InboxRelays.normalizeRelayUrl("wss://10.0.0.1"))
        assertNull(Nip17InboxRelays.normalizeRelayUrl("wss://192.168.1.1:443"))
        assertNull(Nip17InboxRelays.normalizeRelayUrl("wss://[::1]"))
    }

    @Test
    fun normalize_rejects_user_info_query_fragment_and_space() {
        assertNull(Nip17InboxRelays.normalizeRelayUrl("wss://user@relay.example.com"))
        assertNull(Nip17InboxRelays.normalizeRelayUrl("wss://relay.example.com?x=1"))
        assertNull(Nip17InboxRelays.normalizeRelayUrl("wss://relay.example.com#f"))
        assertNull(Nip17InboxRelays.normalizeRelayUrl("wss://rel ay.example.com"))
    }

    @Test
    fun normalize_rejects_bad_dots() {
        assertNull(Nip17InboxRelays.normalizeRelayUrl("wss://.example.com"))
        assertNull(Nip17InboxRelays.normalizeRelayUrl("wss://example..com"))
        assertNull(Nip17InboxRelays.normalizeRelayUrl("wss://example.com."))
    }

    @Test
    fun normalize_length_limit_is_200() {
        val atLimit = "wss://" + "a".repeat(63) + "." + "b".repeat(63) + "." + "c".repeat(62) + ".com"
        val overLimit = "wss://" + "a".repeat(63) + "." + "b".repeat(63) + "." + "c".repeat(63) + ".com"
        assertEquals(200, atLimit.length)
        assertEquals(atLimit, Nip17InboxRelays.normalizeRelayUrl(atLimit))
        assertNull(Nip17InboxRelays.normalizeRelayUrl(overLimit))
    }

    @Test
    fun parse_returns_relays_in_tag_order() {
        val ev = signed(relayTags("wss://c.example.com", "wss://a.example.com", "wss://b.example.com"))
        assertEquals(listOf("wss://c.example.com", "wss://a.example.com", "wss://b.example.com"), parse(ev))
    }

    @Test
    fun parse_dedupes_repeated_relays() {
        val ev = signed(relayTags("wss://a.example.com", "WSS://A.example.com/", "wss://b.example.com"))
        assertEquals(listOf("wss://a.example.com", "wss://b.example.com"), parse(ev))
    }

    @Test
    fun parse_caps_at_three_relays() {
        val ev = signed(
            relayTags("wss://a.example.com", "wss://b.example.com", "wss://c.example.com", "wss://d.example.com")
        )
        assertEquals(listOf("wss://a.example.com", "wss://b.example.com", "wss://c.example.com"), parse(ev))
    }

    @Test
    fun parse_skips_non_relay_tags() {
        val ev = signed(
            listOf(
                listOf("r", "wss://r.example.com"),
                listOf("relay"),
                listOf("relay", "wss://good.example.com"),
                listOf("p", "abc"),
                listOf("relay", "wss://good2.example.com")
            )
        )
        assertEquals(listOf("wss://good.example.com", "wss://good2.example.com"), parse(ev))
    }

    @Test
    fun parse_skips_bad_urls_and_keeps_good_ones() {
        val ev = signed(
            relayTags("ws://plain.example.com", "wss://good.example.com", "wss://localhost", "wss://good.example.com/x")
        )
        assertEquals(listOf("wss://good.example.com", "wss://good.example.com/x"), parse(ev))
    }

    @Test
    fun parse_valid_list_without_usable_relay_is_empty_not_null() {
        val ev = signed(relayTags("http://x.example.com", "wss://127.0.0.1"))
        assertEquals(emptyList<String>(), parse(ev))
    }

    @Test
    fun parse_rejects_wrong_kind() {
        val ev = signed(relayTags("wss://a.example.com"), kind = 10002)
        assertNull(parse(ev))
    }

    @Test
    fun parse_rejects_author_mismatch() {
        val ev = signed(relayTags("wss://a.example.com"))
        assertNull(parse(ev, other.publicKeyHex))
    }

    @Test
    fun parse_rejects_non_hex_expected_author() {
        val ev = signed(relayTags("wss://a.example.com"))
        listOf("", "xyz", author.publicKeyHex.substring(0, 63), "g".repeat(64)).forEach { bad ->
            assertNull("expected author '$bad'", parse(ev, bad))
        }
    }

    @Test
    fun parse_rejects_tampered_content() {
        val ev = signed(relayTags("wss://a.example.com"))
        assertNull(parse(ev.copy(content = "tampered")))
    }

    @Test
    fun parse_rejects_tampered_tags() {
        val ev = signed(relayTags("wss://a.example.com"))
        assertNull(parse(ev.copy(tags = relayTags("wss://evil.example.com"))))
    }

    @Test
    fun parse_rejects_missing_sig() {
        val ev = signed(relayTags("wss://a.example.com"))
        assertNull(parse(ev.copy(sig = null)))
    }

    @Test
    fun parse_rejects_malformed_sig_shape() {
        val sig = signed(relayTags("wss://a.example.com")).sig!!
        listOf(sig.substring(0, 127), sig + "0", sig.uppercase(), "z".repeat(128)).forEach { bad ->
            assertNull("sig '$bad'", parse(signed(relayTags("wss://a.example.com")).copy(sig = bad)))
        }
    }

    @Test
    fun parse_rejects_wrong_signature_value() {
        val ev = signed(relayTags("wss://a.example.com"))
        val sig = ev.sig!!
        val flipped = (if (sig[0] == '0') '1' else '0') + sig.substring(1)
        assertNull(parse(ev.copy(sig = flipped)))
    }

    @Test
    fun parse_rejects_changed_id() {
        val ev = signed(relayTags("wss://a.example.com"))
        assertNull(parse(ev.copy(id = "0".repeat(64))))
        assertNull(parse(ev.copy(id = ev.id.substring(0, 63))))
        assertNull(parse(ev.copy(id = ev.id.uppercase())))
    }

    @Test
    fun parse_rejects_negative_created_at() {
        val ev = signed(relayTags("wss://a.example.com"), createdAt = -1)
        assertNull(parse(ev))
    }

    @Test
    fun parse_future_skew_edge_is_accepted_at_900_and_rejected_past_it() {
        val atEdge = signed(relayTags("wss://a.example.com"), createdAt = (NOW + 900).toInt())
        assertNotNull(parse(atEdge))
        val beyond = signed(relayTags("wss://a.example.com"), createdAt = (NOW + 901).toInt())
        assertNull(parse(beyond))
    }

    @Test
    fun parse_rejects_when_signature_verifier_says_no() {
        val ev = signed(relayTags("wss://a.example.com"))
        assertNull(Nip17InboxRelays.parseVerified(ev, author.publicKeyHex, NOW) { false })
    }

    @Test
    fun own_list_template_has_expected_shape() {
        val template = Nip17InboxRelays.ownListTemplate(author.publicKeyHex.uppercase(), NOW.toInt())
        assertEquals(NostrKind.DM_RELAY_LIST, template.kind)
        assertEquals("", template.content)
        assertEquals(relayTags("wss://relay.primal.net", "wss://nos.lol"), template.tags)
        assertEquals(author.publicKeyHex, template.pubkey)
        assertNull(template.sig)
    }

    @Test
    fun own_list_template_round_trips_through_parse() {
        val signedOwn = Nip17InboxRelays.ownListTemplate(author.publicKeyHex, NOW.toInt()).sign(author.privateKeyHex)
        assertEquals(Nip17InboxRelays.OWN_INBOX_RELAYS, parse(signedOwn))
    }

    @Test
    fun send_nip17_uses_recipient_relays_first_capped_then_pool() {
        val recipient = listOf(
            "wss://r1.example.com", "wss://r2.example.com", "wss://r3.example.com", "wss://r4.example.com"
        )
        val pool = listOf("wss://pool.example.com")
        assertEquals(
            listOf("wss://r1.example.com", "wss://r2.example.com", "wss://r3.example.com", "wss://pool.example.com"),
            Nip17InboxRelays.sendTargets(DmRecipientKind.NIP17, recipient, pool)
        )
    }

    @Test
    fun send_nip17_has_no_duplicates() {
        val recipient = listOf("WSS://R1.example.com/", "wss://pool.example.com")
        val pool = listOf("wss://pool.example.com", "wss://p2.example.com")
        assertEquals(
            listOf("wss://r1.example.com", "wss://pool.example.com", "wss://p2.example.com"),
            Nip17InboxRelays.sendTargets(DmRecipientKind.NIP17, recipient, pool)
        )
    }

    @Test
    fun send_nip17_drops_bad_recipient_urls() {
        val recipient = listOf("ws://bad.example.com", "wss://localhost", "wss://good.example.com")
        val pool = listOf("wss://pool.example.com")
        assertEquals(
            listOf("wss://good.example.com", "wss://pool.example.com"),
            Nip17InboxRelays.sendTargets(DmRecipientKind.NIP17, recipient, pool)
        )
    }

    @Test
    fun send_other_kinds_use_pool_only() {
        val recipient = listOf("wss://r1.example.com")
        val pool = listOf("wss://pool.example.com", "wss://p2.example.com")
        listOf(DmRecipientKind.UNKNOWN, DmRecipientKind.APP_CLASSIC, DmRecipientKind.APP_PQ).forEach { kind ->
            assertEquals("kind $kind", pool, Nip17InboxRelays.sendTargets(kind, recipient, pool))
        }
    }

    @Test
    fun send_pool_drops_blank_entries() {
        val pool = listOf("", "   ", "wss://p.example.com")
        assertEquals(
            listOf("wss://p.example.com"),
            Nip17InboxRelays.sendTargets(DmRecipientKind.UNKNOWN, emptyList(), pool)
        )
    }

    @Test
    fun extra_subscription_drops_relays_already_connected_after_normalization() {
        val own = listOf("wss://a.example.com", "wss://b.example.com")
        val always = listOf("WSS://A.example.com/", "wss://c.example.com")
        assertEquals(listOf("wss://b.example.com"), Nip17InboxRelays.extraSubscriptionRelays(own, always))
    }

    @Test
    fun extra_subscription_caps_at_three() {
        val own = listOf("wss://a.example.com", "wss://b.example.com", "wss://c.example.com", "wss://d.example.com")
        assertEquals(
            listOf("wss://a.example.com", "wss://b.example.com", "wss://c.example.com"),
            Nip17InboxRelays.extraSubscriptionRelays(own, emptyList())
        )
    }

    @Test
    fun extra_subscription_drops_bad_urls() {
        val own = listOf("ws://x.example.com", "wss://localhost", "wss://good.example.com")
        assertEquals(listOf("wss://good.example.com"), Nip17InboxRelays.extraSubscriptionRelays(own, emptyList()))
    }

    @Test
    fun relays_from_tags_null_is_empty() {
        assertEquals(emptyList<String>(), Nip17InboxRelays.relaysFromTags(null))
    }

    @Test
    fun relays_from_tags_scans_only_first_64_tags() {
        val junk = List(64) { listOf("x", "wss://junk$it.example.com") }
        val late = listOf(listOf("relay", "wss://late.example.com"))
        assertEquals(emptyList<String>(), Nip17InboxRelays.relaysFromTags(junk + late))
    }

    @Test
    fun relays_from_tags_finds_relay_at_index_63() {
        val junk = List(63) { listOf("x", "wss://junk$it.example.com") }
        val edge = listOf(listOf("relay", "wss://edge.example.com"))
        assertEquals(listOf("wss://edge.example.com"), Nip17InboxRelays.relaysFromTags(junk + edge))
    }
}
