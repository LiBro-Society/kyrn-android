package com.bitchat.android.feed

import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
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
    fun mergePreservesOfflineMeshFriendsAndSkipsCustomizedUsers() {
        val fallback = listOf(hex('a'), hex('b'))
        val meshFriend = hex('c')
        val dynamic1 = hex('d')
        val dynamic2 = hex('e')
        val me = hex('f')

        // User has fallback + 1 offline mesh friend -> merges dynamic pack and keeps mesh friend
        val merged = StarterPacks.mergeWithExistingFollows(
            existingFollows = setOf(hex('a'), hex('b'), meshFriend),
            previousFallback = fallback,
            fetchedPack = listOf(dynamic1, dynamic2, me),
            ownPubkeyHex = me
        )
        assertNotNull(merged)
        assertTrue(merged!!.contains(meshFriend))
        assertTrue(merged.contains(dynamic1))
        assertTrue(merged.contains(dynamic2))
        assertTrue(!merged.contains(me))

        // User already followed 3+ non-starter accounts -> do not auto-seed
        val customized = StarterPacks.mergeWithExistingFollows(
            existingFollows = setOf(hex('1'), hex('2'), hex('3')),
            previousFallback = fallback,
            fetchedPack = listOf(dynamic1),
            ownPubkeyHex = me
        )
        assertNull(customized)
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
}
