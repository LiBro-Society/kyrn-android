package app.kyrn.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DmRecipientResolverTest {
    private val now = 1_800_000_000_000L
    private val cachedAt = 1_700_000_000_000L
    private val relayA = "wss://a.example.com"
    private val relayB = "wss://b.example.org"
    private val relayC = "wss://c.example.net"
    private val pubA = "a".repeat(64)
    private val pubB = "b".repeat(64)
    private val pinned = DmRecipientEntry(DmRecipientKind.APP_PQ, emptyList(), cachedAt)

    private fun resolve(
        cached: DmRecipientEntry? = null,
        prekey: Boolean = false,
        appContact: Boolean = false,
        lookup: DmInboxLookup?
    ): DmRecipientEntry = DmRecipientResolver.resolve(cached, prekey, appContact, lookup, now)

    @Test
    fun no_cache_found_gives_nip17() {
        val e = resolve(lookup = DmInboxLookup.Found(listOf(relayA)))
        assertEquals(DmRecipientKind.NIP17, e.kind)
        assertEquals(listOf(relayA), e.inboxRelays)
        assertEquals(now, e.checkedAtMs)
    }

    @Test
    fun no_cache_found_empty_gives_unknown() {
        val e = resolve(lookup = DmInboxLookup.Found(emptyList()))
        assertEquals(DmRecipientKind.UNKNOWN, e.kind)
        assertTrue(e.inboxRelays.isEmpty())
        assertEquals(now, e.checkedAtMs)
    }

    @Test
    fun no_cache_none_gives_unknown() {
        val e = resolve(lookup = DmInboxLookup.None)
        assertEquals(DmRecipientKind.UNKNOWN, e.kind)
        assertTrue(e.inboxRelays.isEmpty())
        assertEquals(now, e.checkedAtMs)
    }

    @Test
    fun no_cache_failed_gives_unknown_unchecked() {
        val e = resolve(lookup = DmInboxLookup.Failed)
        assertEquals(DmRecipientKind.UNKNOWN, e.kind)
        assertTrue(e.inboxRelays.isEmpty())
        assertEquals(0L, e.checkedAtMs)
    }

    @Test
    fun no_cache_null_lookup_gives_unknown_unchecked() {
        val e = resolve(lookup = null)
        assertEquals(DmRecipientKind.UNKNOWN, e.kind)
        assertTrue(e.inboxRelays.isEmpty())
        assertEquals(0L, e.checkedAtMs)
    }

    @Test
    fun app_contact_with_found_gives_app_classic_and_keeps_relays() {
        val e = resolve(appContact = true, lookup = DmInboxLookup.Found(listOf(relayA)))
        assertEquals(DmRecipientKind.APP_CLASSIC, e.kind)
        assertEquals(listOf(relayA), e.inboxRelays)
    }

    @Test
    fun app_contact_with_none_gives_app_classic() {
        assertEquals(DmRecipientKind.APP_CLASSIC, resolve(appContact = true, lookup = DmInboxLookup.None).kind)
    }

    @Test
    fun app_contact_with_failed_gives_app_classic() {
        assertEquals(DmRecipientKind.APP_CLASSIC, resolve(appContact = true, lookup = DmInboxLookup.Failed).kind)
    }

    @Test
    fun app_contact_with_null_lookup_gives_app_classic() {
        assertEquals(DmRecipientKind.APP_CLASSIC, resolve(appContact = true, lookup = null).kind)
    }

    @Test
    fun valid_prekey_gives_app_pq() {
        val e = resolve(prekey = true, lookup = DmInboxLookup.None)
        assertEquals(DmRecipientKind.APP_PQ, e.kind)
    }

    @Test
    fun pin_survives_none() {
        assertEquals(DmRecipientKind.APP_PQ, resolve(pinned, lookup = DmInboxLookup.None).kind)
    }

    @Test
    fun pin_survives_failed() {
        assertEquals(DmRecipientKind.APP_PQ, resolve(pinned, lookup = DmInboxLookup.Failed).kind)
    }

    @Test
    fun pin_survives_found() {
        val e = resolve(pinned, lookup = DmInboxLookup.Found(listOf(relayA)))
        assertEquals(DmRecipientKind.APP_PQ, e.kind)
        assertEquals(listOf(relayA), e.inboxRelays)
    }

    @Test
    fun pin_survives_null_lookup() {
        assertEquals(DmRecipientKind.APP_PQ, resolve(pinned, lookup = null).kind)
    }

    @Test
    fun pin_survives_without_app_contact_or_prekey() {
        val e = resolve(pinned, prekey = false, appContact = false, lookup = DmInboxLookup.Failed)
        assertEquals(DmRecipientKind.APP_PQ, e.kind)
    }

    @Test
    fun cached_nip17_failed_keeps_relays_and_time() {
        val cached = DmRecipientEntry(DmRecipientKind.NIP17, listOf(relayA, relayB), cachedAt)
        val e = resolve(cached, lookup = DmInboxLookup.Failed)
        assertEquals(DmRecipientKind.NIP17, e.kind)
        assertEquals(listOf(relayA, relayB), e.inboxRelays)
        assertEquals(cachedAt, e.checkedAtMs)
    }

    @Test
    fun cached_nip17_null_lookup_keeps_relays_and_time() {
        val cached = DmRecipientEntry(DmRecipientKind.NIP17, listOf(relayA, relayB), cachedAt)
        val e = resolve(cached, lookup = null)
        assertEquals(DmRecipientKind.NIP17, e.kind)
        assertEquals(listOf(relayA, relayB), e.inboxRelays)
        assertEquals(cachedAt, e.checkedAtMs)
    }

    @Test
    fun cached_nip17_none_gives_unknown_and_checks_now() {
        val cached = DmRecipientEntry(DmRecipientKind.NIP17, listOf(relayA), cachedAt)
        val e = resolve(cached, lookup = DmInboxLookup.None)
        assertEquals(DmRecipientKind.UNKNOWN, e.kind)
        assertTrue(e.inboxRelays.isEmpty())
        assertEquals(now, e.checkedAtMs)
    }

    @Test
    fun cached_nip17_found_other_replaces_relays() {
        val cached = DmRecipientEntry(DmRecipientKind.NIP17, listOf(relayA), cachedAt)
        val e = resolve(cached, lookup = DmInboxLookup.Found(listOf(relayB)))
        assertEquals(DmRecipientKind.NIP17, e.kind)
        assertEquals(listOf(relayB), e.inboxRelays)
        assertEquals(now, e.checkedAtMs)
    }

    @Test
    fun cached_unknown_found_becomes_nip17() {
        val cached = DmRecipientEntry(DmRecipientKind.UNKNOWN, emptyList(), cachedAt)
        val e = resolve(cached, lookup = DmInboxLookup.Found(listOf(relayA)))
        assertEquals(DmRecipientKind.NIP17, e.kind)
        assertEquals(listOf(relayA), e.inboxRelays)
    }

    @Test
    fun cached_app_classic_not_contact_failed_with_relays_becomes_nip17() {
        val cached = DmRecipientEntry(DmRecipientKind.APP_CLASSIC, listOf(relayA), cachedAt)
        val e = resolve(cached, appContact = false, lookup = DmInboxLookup.Failed)
        assertEquals(DmRecipientKind.NIP17, e.kind)
        assertEquals(listOf(relayA), e.inboxRelays)
        assertEquals(cachedAt, e.checkedAtMs)
    }

    @Test
    fun cached_app_classic_not_contact_failed_without_relays_becomes_unknown() {
        val cached = DmRecipientEntry(DmRecipientKind.APP_CLASSIC, emptyList(), cachedAt)
        val e = resolve(cached, appContact = false, lookup = DmInboxLookup.Failed)
        assertEquals(DmRecipientKind.UNKNOWN, e.kind)
        assertTrue(e.inboxRelays.isEmpty())
    }

    @Test
    fun found_five_relays_keeps_first_three() {
        val five = (1..5).map { "wss://r$it.example.com" }
        val e = resolve(lookup = DmInboxLookup.Found(five))
        assertEquals(DmRecipientKind.NIP17, e.kind)
        assertEquals(five.take(3), e.inboxRelays)
        assertEquals(now, e.checkedAtMs)
    }

    @Test
    fun app_pq_never_returned_without_prekey_or_pin() {
        val lookups: List<DmInboxLookup?> = listOf(
            null,
            DmInboxLookup.None,
            DmInboxLookup.Failed,
            DmInboxLookup.Found(listOf(relayA)),
            DmInboxLookup.Found(emptyList())
        )
        val cachedKinds: List<DmRecipientEntry?> = listOf(
            null,
            DmRecipientEntry(DmRecipientKind.APP_CLASSIC, listOf(relayA), cachedAt),
            DmRecipientEntry(DmRecipientKind.NIP17, listOf(relayA), cachedAt),
            DmRecipientEntry(DmRecipientKind.UNKNOWN, emptyList(), cachedAt)
        )
        for (appContact in listOf(false, true)) {
            for (lookup in lookups) {
                for (cached in cachedKinds) {
                    val e = resolve(cached, prekey = false, appContact = appContact, lookup = lookup)
                    assertFalse(
                        "APP_PQ without prekey: appContact=$appContact lookup=$lookup cached=${cached?.kind}",
                        e.kind == DmRecipientKind.APP_PQ
                    )
                }
            }
        }
    }

    @Test
    fun gets_app_packets_only_for_pq_and_classic() {
        assertTrue(DmRecipientKind.APP_PQ.getsAppPackets)
        assertTrue(DmRecipientKind.APP_CLASSIC.getsAppPackets)
        assertFalse(DmRecipientKind.NIP17.getsAppPackets)
        assertFalse(DmRecipientKind.UNKNOWN.getsAppPackets)
    }

    @Test
    fun cache_ttl_is_24_hours() {
        assertEquals(24L * 60 * 60 * 1000, DmRecipientResolver.CACHE_TTL_MS)
    }

    @Test
    fun is_fresh_null_is_false() {
        assertFalse(DmRecipientResolver.isFresh(null, now))
    }

    @Test
    fun is_fresh_checked_at_zero_is_false() {
        val e = DmRecipientEntry(DmRecipientKind.UNKNOWN, emptyList(), 0L)
        assertFalse(DmRecipientResolver.isFresh(e, 0L))
    }

    @Test
    fun is_fresh_age_zero_is_true() {
        val e = DmRecipientEntry(DmRecipientKind.NIP17, listOf(relayA), now)
        assertTrue(DmRecipientResolver.isFresh(e, now))
    }

    @Test
    fun is_fresh_one_ms_before_ttl_is_true() {
        val e = DmRecipientEntry(DmRecipientKind.NIP17, listOf(relayA), now)
        assertTrue(DmRecipientResolver.isFresh(e, now + DmRecipientResolver.CACHE_TTL_MS - 1))
    }

    @Test
    fun is_fresh_exact_ttl_is_false() {
        val e = DmRecipientEntry(DmRecipientKind.NIP17, listOf(relayA), now)
        assertFalse(DmRecipientResolver.isFresh(e, now + DmRecipientResolver.CACHE_TTL_MS))
    }

    @Test
    fun is_fresh_negative_age_is_false() {
        val e = DmRecipientEntry(DmRecipientKind.NIP17, listOf(relayA), now + 1)
        assertFalse(DmRecipientResolver.isFresh(e, now))
    }

    @Test
    fun app_contact_is_lowercased() {
        val book = DmRecipientBook().withAppContact("A".repeat(64))
        assertEquals(listOf(pubA), book.appContacts)
    }

    @Test
    fun app_contact_ignores_non_hex_keys() {
        val start = DmRecipientBook()
        val bad = listOf("xyz", "a".repeat(63), "a".repeat(65), "g".repeat(64), "")
        var book = start
        for (k in bad) book = book.withAppContact(k)
        assertEquals(start, book)
    }

    @Test
    fun app_contact_has_no_duplicates() {
        val book = DmRecipientBook()
            .withAppContact(pubA)
            .withAppContact(pubA.uppercase())
        assertEquals(listOf(pubA), book.appContacts)
    }

    @Test
    fun app_contacts_capped_keeps_newest() {
        var book = DmRecipientBook()
        for (i in 0 until 2001) book = book.withAppContact(String.format("%064x", i))
        assertEquals(DmRecipientBook.MAX_APP_CONTACTS, book.appContacts.size)
        assertEquals(String.format("%064x", 1), book.appContacts.first())
        assertEquals(String.format("%064x", 2000), book.appContacts.last())
    }

    @Test
    fun entry_ignores_bad_keys() {
        val start = DmRecipientBook()
        val entry = DmRecipientEntry(DmRecipientKind.UNKNOWN, emptyList(), 0L)
        var book = start
        for (k in listOf("", "xyz", "a".repeat(63))) book = book.withEntry(k, entry)
        assertEquals(start, book)
    }

    @Test
    fun entry_key_is_lowercased() {
        val entry = DmRecipientEntry(DmRecipientKind.UNKNOWN, emptyList(), 0L)
        val book = DmRecipientBook().withEntry(" ${pubA.uppercase()} ", entry)
        assertEquals(entry, book.entries[pubA])
    }

    @Test
    fun entry_readd_moves_key_to_end() {
        val first = DmRecipientEntry(DmRecipientKind.UNKNOWN, emptyList(), 1L)
        val second = DmRecipientEntry(DmRecipientKind.NIP17, listOf(relayA), 2L)
        val book = DmRecipientBook()
            .withEntry(pubA, first)
            .withEntry(pubB, first)
            .withEntry(pubA, second)
        assertEquals(listOf(pubB, pubA), book.entries.keys.toList())
        assertEquals(second, book.entries[pubA])
    }

    @Test
    fun entries_capped_drops_oldest() {
        var book = DmRecipientBook()
        val entry = DmRecipientEntry(DmRecipientKind.UNKNOWN, emptyList(), 0L)
        for (i in 0..500) book = book.withEntry(String.format("%064x", i), entry)
        assertEquals(DmRecipientBook.MAX_ENTRIES, book.entries.size)
        assertFalse(book.entries.containsKey(String.format("%064x", 0)))
        assertTrue(book.entries.containsKey(String.format("%064x", 1)))
        assertTrue(book.entries.containsKey(String.format("%064x", 500)))
    }

    @Test
    fun entries_readd_protects_key_from_drop() {
        val entry = DmRecipientEntry(DmRecipientKind.UNKNOWN, emptyList(), 0L)
        val key0 = String.format("%064x", 0)
        var book = DmRecipientBook()
        for (i in 0 until 500) book = book.withEntry(String.format("%064x", i), entry)
        val updated = DmRecipientEntry(DmRecipientKind.NIP17, listOf(relayA), now)
        book = book.withEntry(key0, updated)
        book = book.withEntry(String.format("%064x", 500), entry)
        assertEquals(DmRecipientBook.MAX_ENTRIES, book.entries.size)
        assertTrue(book.entries.containsKey(key0))
        assertFalse(book.entries.containsKey(String.format("%064x", 1)))
        assertEquals(updated, book.entries[key0])
    }

    @Test
    fun to_json_round_trip_equals_original() {
        val book = DmRecipientBook(
            appContacts = listOf(pubA, pubB),
            entries = mapOf(
                pubA to DmRecipientEntry(DmRecipientKind.APP_PQ, emptyList(), now),
                pubB to DmRecipientEntry(DmRecipientKind.NIP17, listOf(relayA, relayB), cachedAt)
            ),
            ownListDone = true,
            ownExtraRelays = listOf(relayC)
        )
        assertEquals(book, DmRecipientBook.fromJson(book.toJson()))
    }

    @Test
    fun from_json_null_gives_empty_book() {
        assertEquals(DmRecipientBook(), DmRecipientBook.fromJson(null))
    }

    @Test
    fun from_json_blank_gives_empty_book() {
        assertEquals(DmRecipientBook(), DmRecipientBook.fromJson(""))
    }

    @Test
    fun from_json_not_json_gives_empty_book() {
        assertEquals(DmRecipientBook(), DmRecipientBook.fromJson("not json"))
    }

    @Test
    fun from_json_array_gives_empty_book() {
        assertEquals(DmRecipientBook(), DmRecipientBook.fromJson("[]"))
    }

    @Test
    fun from_json_wrong_app_type_gives_empty_book() {
        assertEquals(DmRecipientBook(), DmRecipientBook.fromJson("{\"app\":5}"))
    }

    @Test
    fun from_json_bad_kind_key_is_skipped() {
        val json = "{\"kinds\":{\"zz\":{\"k\":\"NIP17\",\"r\":[],\"t\":1},\"$pubB\":{\"k\":\"NIP17\",\"r\":[],\"t\":1}}}"
        val book = DmRecipientBook.fromJson(json)
        assertEquals(setOf(pubB), book.entries.keys)
    }

    @Test
    fun from_json_unknown_kind_name_is_skipped_rest_kept() {
        val json = "{\"app\":[\"$pubA\"],\"kinds\":{\"$pubB\":{\"k\":\"BOGUS\",\"r\":[],\"t\":1}}}"
        val book = DmRecipientBook.fromJson(json)
        assertEquals(listOf(pubA), book.appContacts)
        assertTrue(book.entries.isEmpty())
    }

    @Test
    fun from_json_bad_relay_urls_are_dropped() {
        val json = "{\"kinds\":{\"$pubA\":{\"k\":\"NIP17\",\"r\":[\"ws://plain.example.com\",\"wss://192.168.1.1\"," +
            "\"https://x.example.com\",\"wss://good.example.com\"],\"t\":5}}," +
            "\"ownExtra\":[\"ws://plain.example.com\",\"wss://ok.example.com\"]}"
        val book = DmRecipientBook.fromJson(json)
        assertEquals(listOf("wss://good.example.com"), book.entries[pubA]?.inboxRelays)
        assertEquals(listOf("wss://ok.example.com"), book.ownExtraRelays)
    }

    @Test
    fun from_json_relays_capped_at_three() {
        val five = (1..5).map { "\"wss://r$it.example.com\"" }.joinToString(",")
        val json = "{\"kinds\":{\"$pubA\":{\"k\":\"NIP17\",\"r\":[$five],\"t\":5}}}"
        val book = DmRecipientBook.fromJson(json)
        assertEquals(
            listOf("wss://r1.example.com", "wss://r2.example.com", "wss://r3.example.com"),
            book.entries[pubA]?.inboxRelays
        )
    }
}
