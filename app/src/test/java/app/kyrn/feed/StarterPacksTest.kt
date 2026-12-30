package app.kyrn.feed

import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StarterPacksTest {
    private fun hex(fill: Char): String = fill.toString().repeat(64)

    @Test
    fun explicitLanguageTakesPriorityOverTimezone() {
        assertEquals(StarterPacks.Region.JA, StarterPacks.resolveRegion("ja", "US", "America/New_York"))
        assertEquals(StarterPacks.Region.ZH, StarterPacks.resolveRegion("zh", "SG", "Asia/Singapore"))
        assertEquals(StarterPacks.Region.ES, StarterPacks.resolveRegion("es", "US", "America/Los_Angeles"))
        assertEquals(StarterPacks.Region.SEA, StarterPacks.resolveRegion("ms", "GB", "Europe/London"))
        assertEquals(StarterPacks.Region.SEA, StarterPacks.resolveRegion("id", "US", "UTC"))
        assertEquals(StarterPacks.Region.DE, StarterPacks.resolveRegion("de", "US", "UTC"))
        assertEquals(StarterPacks.Region.AR, StarterPacks.resolveRegion("ar", "GB", "Europe/London"))
        assertEquals(StarterPacks.Region.SOUTH_ASIA, StarterPacks.resolveRegion("hi", "US", "UTC"))
    }

    @Test
    fun englishUiUsesTimezoneToPickRegionalPack() {
        assertEquals(StarterPacks.Region.SEA, StarterPacks.resolveRegion("en", "US", "Asia/Kuala_Lumpur"))
        assertEquals(StarterPacks.Region.SEA, StarterPacks.resolveRegion("en", "US", "Asia/Singapore"))
        assertEquals(StarterPacks.Region.JA, StarterPacks.resolveRegion("en", "US", "Asia/Tokyo"))
        assertEquals(StarterPacks.Region.PT, StarterPacks.resolveRegion("en", "US", "America/Sao_Paulo"))
        assertEquals(StarterPacks.Region.DE, StarterPacks.resolveRegion("en", "US", "Europe/Berlin"))
        assertEquals(StarterPacks.Region.SOUTH_ASIA, StarterPacks.resolveRegion("en", "US", "Asia/Kolkata"))
        assertEquals(StarterPacks.Region.EN_GLOBAL, StarterPacks.resolveRegion("en", "US", "America/New_York"))
    }

    @Test
    fun dTagsAlwaysIncludeGlobalAndRegional() {
        assertEquals(
            listOf("starter-global", "starter-sea"),
            StarterPacks.dTagsFor(StarterPacks.Region.SEA)
        )
        assertEquals(
            listOf("starter-global"),
            StarterPacks.dTagsFor(StarterPacks.Region.GLOBAL)
        )
    }

    @Test
    fun parseFollowPackExtractsValidDeduplicatedPubkeys() {
        val k1 = hex('a')
        val k2 = hex('b')
        val event = NostrEvent(
            id = hex('1'),
            pubkey = hex('2'),
            createdAt = 1_700_000_000,
            kind = NostrKind.FOLLOW_PACK,
            tags = listOf(
                listOf("d", "starter-sea"),
                listOf("title", "Southeast Asia"),
                listOf("p", k1.uppercase()),
                listOf("p", "not-a-pubkey"),
                listOf("p", k2),
                listOf("p", k1)
            ),
            content = "",
            sig = hex('3') + hex('4')
        )

        val parsed = StarterPacks.parseFollowPack(event)
        assertNotNull(parsed)
        assertEquals("starter-sea", parsed?.dTag)
        assertEquals(listOf(k1, k2), parsed?.pubkeys)
    }

    @Test
    fun parseFollowPackRejectsWrongKindOrMissingDTag() {
        val wrongKind = NostrEvent(
            id = hex('1'),
            pubkey = hex('2'),
            createdAt = 1_700_000_000,
            kind = NostrKind.CONTACTS,
            tags = listOf(listOf("d", "starter-en"), listOf("p", hex('a'))),
            content = "",
            sig = hex('3') + hex('4')
        )
        assertNull(StarterPacks.parseFollowPack(wrongKind))

        val missingD = NostrEvent(
            id = hex('1'),
            pubkey = hex('2'),
            createdAt = 1_700_000_000,
            kind = NostrKind.FOLLOW_PACK,
            tags = listOf(listOf("p", hex('a'))),
            content = "",
            sig = hex('3') + hex('4')
        )
        assertNull(StarterPacks.parseFollowPack(missingD))
    }

    @Test
    fun builtInFallbackAccountsAreValidDistinctHexPubkeys() {
        val hex64 = Regex("^[0-9a-f]{64}$")
        val fallback = StarterPacks.fallbackFor(StarterPacks.Region.EN_GLOBAL)
        assertEquals(StarterPacks.FALLBACK_GLOBAL.size, fallback.size)
        assertTrue(fallback.size >= 6)
        assertTrue(fallback.all { hex64.matches(it) })
        assertEquals(fallback.distinct().size, fallback.size)
    }

    @Test
    fun fallbackGlobalAndRegionalListsAreValidAndDistinctWithinEachList() {
        val hex64 = Regex("^[0-9a-f]{64}$")
        assertTrue(StarterPacks.FALLBACK_GLOBAL.isNotEmpty())
        assertTrue(StarterPacks.FALLBACK_GLOBAL.all { hex64.matches(it) })
        assertEquals(StarterPacks.FALLBACK_GLOBAL.distinct().size, StarterPacks.FALLBACK_GLOBAL.size)

        assertTrue(StarterPacks.FALLBACK_BY_REGION.isNotEmpty())
        StarterPacks.FALLBACK_BY_REGION.forEach { (region, keys) ->
            assertTrue("Region $region has empty fallback list", keys.isNotEmpty())
            assertTrue("Region $region has invalid hex key", keys.all { hex64.matches(it) })
            assertEquals("Region $region has duplicate keys", keys.distinct().size, keys.size)
        }
    }

    @Test
    fun fallbackForJaIsGlobalFollowedByJa() {
        val ja = StarterPacks.FALLBACK_BY_REGION[StarterPacks.Region.JA]
        assertNotNull(ja)
        assertTrue(ja!!.isNotEmpty())
        assertEquals(
            StarterPacks.FALLBACK_GLOBAL + ja,
            StarterPacks.fallbackFor(StarterPacks.Region.JA)
        )
    }

    @Test
    fun fallbackForKoEqualsGlobal() {
        assertEquals(
            StarterPacks.FALLBACK_GLOBAL,
            StarterPacks.fallbackFor(StarterPacks.Region.KO)
        )
    }

    @Test
    fun resolveLocationCoversAllContinentsWithEnUsUi() {
        val cases = listOf(
            Triple("en", "US", "Asia/Manila") to ("PH" to StarterPacks.Region.SEA),
            Triple("en", "US", "Asia/Jakarta") to ("ID" to StarterPacks.Region.SEA),
            Triple("en", "US", "Asia/Kuala_Lumpur") to ("MY" to StarterPacks.Region.SEA),
            Triple("en", "US", "Asia/Singapore") to ("SG" to StarterPacks.Region.SEA),
            Triple("en", "US", "Asia/Tokyo") to ("JP" to StarterPacks.Region.JA),
            Triple("en", "US", "Asia/Seoul") to ("KR" to StarterPacks.Region.KO),
            Triple("en", "US", "Asia/Taipei") to ("TW" to StarterPacks.Region.ZH),
            Triple("en", "US", "Asia/Kolkata") to ("IN" to StarterPacks.Region.SOUTH_ASIA),
            Triple("en", "US", "Australia/Sydney") to ("AU" to StarterPacks.Region.OC),
            Triple("en", "US", "Pacific/Auckland") to ("NZ" to StarterPacks.Region.OC),
            Triple("en", "US", "America/New_York") to ("US" to StarterPacks.Region.EN_GLOBAL),
            Triple("en", "US", "Europe/London") to ("GB" to StarterPacks.Region.EN_GLOBAL),
            Triple("en", "US", "America/Toronto") to ("CA" to StarterPacks.Region.EN_GLOBAL),
            Triple("en", "US", "America/Sao_Paulo") to ("BR" to StarterPacks.Region.PT),
            Triple("en", "US", "America/Mexico_City") to ("MX" to StarterPacks.Region.ES),
            Triple("en", "US", "America/Argentina/Buenos_Aires") to ("AR" to StarterPacks.Region.ES),
            Triple("en", "US", "America/Jamaica") to ("JM" to StarterPacks.Region.LATAM),
            Triple("en", "US", "Europe/Berlin") to ("DE" to StarterPacks.Region.DE),
            Triple("en", "US", "Europe/Paris") to ("FR" to StarterPacks.Region.FR),
            Triple("en", "US", "Europe/Rome") to ("IT" to StarterPacks.Region.EU),
            Triple("en", "US", "Europe/Amsterdam") to ("NL" to StarterPacks.Region.EU),
            Triple("en", "US", "Europe/Warsaw") to ("PL" to StarterPacks.Region.EU),
            Triple("en", "US", "Europe/Istanbul") to ("TR" to StarterPacks.Region.EU),
            Triple("en", "US", "Africa/Lagos") to ("NG" to StarterPacks.Region.AF),
            Triple("en", "US", "Africa/Johannesburg") to ("ZA" to StarterPacks.Region.AF),
            Triple("en", "US", "Africa/Nairobi") to ("KE" to StarterPacks.Region.AF),
            Triple("en", "US", "Africa/Cairo") to ("EG" to StarterPacks.Region.AR),
            Triple("en", "US", "Asia/Riyadh") to ("SA" to StarterPacks.Region.AR),
            Triple("en", "US", "Asia/Dubai") to ("AE" to StarterPacks.Region.AR)
        )
        for ((input, expected) in cases) {
            val (lang, ctry, tz) = input
            val (expCountry, expRegion) = expected
            val loc = StarterPacks.resolveLocation(lang, ctry, tz)
            assertEquals("country for $input", expCountry, loc.countryCode)
            assertEquals("region for $input", expRegion, loc.macroRegion)
        }
    }

    @Test
    fun resolveLocationFallsBackCleanlyOnUnknownOrInvalidCountry() {
        val unknown = StarterPacks.resolveLocation("en", "", "UTC")
        assertNull(unknown.countryCode)
        assertNull(unknown.countryDTag)
        assertEquals(StarterPacks.Region.EN_GLOBAL, unknown.macroRegion)
        assertEquals("none|starter-en", unknown.cacheKey)
        assertEquals(listOf("en", "global"), unknown.regionLabels)

        val invalid = StarterPacks.resolveLocation("en", "1A!", "UTC")
        assertNull(invalid.countryCode)
        assertNull(invalid.countryDTag)

        val localeFallback = StarterPacks.resolveLocation("en", "it", "UTC")
        assertEquals("IT", localeFallback.countryCode)
        assertEquals("starter-cc-it", localeFallback.countryDTag)
        assertEquals(StarterPacks.Region.EU, localeFallback.macroRegion)
    }

    @Test
    fun threeTierDTagsAndRegionLabelsFollowPriorityOrder() {
        val ph = StarterPacks.resolveLocation("en", "US", "Asia/Manila")
        assertEquals(listOf("starter-cc-ph", "starter-sea", "starter-global"), StarterPacks.dTagsFor(ph))
        assertEquals(listOf("cc-ph", "sea", "global"), StarterPacks.regionLabelsFor(ph))
        assertEquals("starter-cc-ph|starter-sea", ph.cacheKey)

        val ng = StarterPacks.resolveLocation("en", "US", "Africa/Lagos")
        assertEquals(listOf("starter-cc-ng", "starter-af", "starter-global"), StarterPacks.dTagsFor(ng))
        assertEquals(listOf("cc-ng", "af", "global"), StarterPacks.regionLabelsFor(ng))
        assertEquals("starter-cc-ng|starter-af", ng.cacheKey)
    }

    @Test
    fun globalMacroProducesDeduplicatedLabels() {
        val loc = StarterPacks.ResolvedLocation(countryCode = null, macroRegion = StarterPacks.Region.GLOBAL)
        assertEquals(listOf("starter-global"), StarterPacks.dTagsFor(loc))
        assertEquals(listOf("global"), loc.regionLabels)
    }

    @Test
    fun torModeOmitsCountryTagsAndPublicFallbackNeverSendsRegionTags() {
        val ph = StarterPacks.resolveLocation("en", "US", "Asia/Manila")
        assertEquals(listOf("starter-sea", "starter-global"), StarterPacks.dTagsFor(ph, includeCountry = false))
        assertEquals(listOf("sea", "global"), StarterPacks.regionLabelsFor(ph, includeCountry = false))
        assertEquals("starter-cc-ph|starter-sea", ph.cacheKey(includeCountry = true))
        assertEquals("tor|starter-sea", ph.cacheKey(includeCountry = false))

        assertEquals(emptyList<String>(), StarterPacks.fallbackDTagsForPublicRelays(setOf("starter-global")))
        assertEquals(emptyList<String>(), StarterPacks.fallbackDTagsForPublicRelays(setOf("starter-global", "starter-sea")))
        assertEquals(listOf("starter-global"), StarterPacks.fallbackDTagsForPublicRelays(emptySet()))
        assertEquals(listOf("starter-global"), StarterPacks.fallbackDTagsForPublicRelays(setOf("starter-sea")))
    }
}
