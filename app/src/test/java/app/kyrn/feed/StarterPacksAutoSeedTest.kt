package app.kyrn.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StarterPacksAutoSeedTest {
    private fun hex(fill: Char): String = fill.toString().repeat(64)

    private fun key(i: Int): String = i.toString(16).padStart(64, '0')

    private val nowMs = 1_000_000_000L

    private val a = hex('a')
    private val b = hex('b')
    private val c = hex('c')
    private val d = hex('d')
    private val e = hex('e')
    private val f = hex('f')
    private val r1 = hex('1')
    private val r2 = hex('2')
    private val r3 = hex('3')
    private val x = hex('7')
    private val x1 = hex('5')
    private val x2 = hex('6')
    private val x3 = hex('8')
    private val me = hex('9')

    @Test
    fun packRotationSwapsAutoSeededAndKeepsOverlap() {
        val update = requireNotNull(
            StarterPacks.updateAutoSeeded(listOf(a, b), setOf(a, b), emptySet(), listOf(b, c), null)
        )
        assertEquals(listOf(b, c), update.follows)
        assertEquals(setOf(b, c), update.autoSeeded)
    }

    @Test
    fun realFollowOutsidePackIsNeverRemoved() {
        val update = requireNotNull(
            StarterPacks.updateAutoSeeded(listOf(r1, a), setOf(a), emptySet(), listOf(b), null)
        )
        assertEquals(listOf(r1, b), update.follows)
    }

    @Test
    fun touchedPackAccountIsNotReAdded() {
        val update = requireNotNull(
            StarterPacks.updateAutoSeeded(listOf(r1), emptySet(), setOf(x), listOf(x, b), null)
        )
        assertEquals(listOf(r1, b), update.follows)
    }

    @Test
    fun touchedAutoSeededFollowIsKeptWhenOutsidePack() {
        val update = requireNotNull(
            StarterPacks.updateAutoSeeded(listOf(a, b), setOf(a), setOf(a), listOf(b), null)
        )
        assertTrue(update.follows.contains(a))
    }

    @Test
    fun emptyOrOwnOnlyPackReturnsNull() {
        assertNull(StarterPacks.updateAutoSeeded(listOf(a), setOf(a), emptySet(), emptyList(), null))
        assertNull(StarterPacks.updateAutoSeeded(listOf(a), setOf(a), emptySet(), listOf(me), me))
    }

    @Test
    fun ownKeyInPackIsNeverAdded() {
        val update = requireNotNull(
            StarterPacks.updateAutoSeeded(listOf(r1), emptySet(), emptySet(), listOf(me, x), me)
        )
        assertEquals(listOf(r1, x), update.follows)
    }

    @Test
    fun unchangedStateReturnsNull() {
        assertNull(StarterPacks.updateAutoSeeded(listOf(a, b), setOf(a, b), emptySet(), listOf(a, b), null))
    }

    @Test
    fun unfollowedAutoSeededKeyIsAddedBackWhenNotTouched() {
        val update = requireNotNull(
            StarterPacks.updateAutoSeeded(emptyList(), setOf(a), emptySet(), listOf(a, b), null)
        )
        assertEquals(listOf(a, b), update.follows)
        assertEquals(setOf(a, b), update.autoSeeded)
    }

    @Test
    fun threeRealFollowsOnlySwapAutoSeededOneForOne() {
        val update = requireNotNull(
            StarterPacks.updateAutoSeeded(listOf(r1, r2, r3, a, b), setOf(a, b), emptySet(), listOf(c, d, e, f), null)
        )
        assertEquals(listOf(r1, r2, r3, c, d), update.follows)
        assertEquals(setOf(c, d), update.autoSeeded)
    }

    @Test
    fun fewerThanThreeRealFollowsAddsWholePack() {
        val update = requireNotNull(
            StarterPacks.updateAutoSeeded(listOf(r1, a, b), setOf(a, b), emptySet(), listOf(c, d, e, f), null)
        )
        assertEquals(listOf(r1, c, d, e, f), update.follows)
    }

    @Test
    fun inputKeysAreNormalizedToTrimmedLowercase() {
        val update = requireNotNull(
            StarterPacks.updateAutoSeeded(emptyList(), emptySet(), emptySet(), listOf("  " + hex('C').uppercase() + " "), null)
        )
        assertEquals(listOf(c), update.follows)
    }

    @Test
    fun knownStarterFollowsBecomeAutoSeeded() {
        assertEquals(setOf(a, b), StarterPacks.migrateAutoSeeded(listOf(a, b, x), listOf(a, b), null))
    }

    @Test
    fun threeOrMoreNonStarterFollowsGiveEmptySet() {
        assertEquals(emptySet<String>(), StarterPacks.migrateAutoSeeded(listOf(a, x1, x2, x3), listOf(a), null))
    }

    @Test
    fun ownKeyIsNeverMigrated() {
        assertEquals(setOf(a), StarterPacks.migrateAutoSeeded(listOf(me, a), listOf(me, a), me))
    }

    @Test
    fun seedReturnsNullWhenLocalFollowsExist() {
        assertNull(StarterPacks.seedForConfirmedEmpty(listOf(r1), listOf(a), listOf(b), null))
    }

    @Test
    fun fetchedPackIsUsedWhenNonEmpty() {
        assertEquals(listOf(a), StarterPacks.seedForConfirmedEmpty(emptyList(), listOf(a), listOf(b), null))
    }

    @Test
    fun fallbackIsUsedWhenFetchedIsNullOrEmpty() {
        assertEquals(listOf(b), StarterPacks.seedForConfirmedEmpty(emptyList(), null, listOf(b), null))
        assertEquals(listOf(b), StarterPacks.seedForConfirmedEmpty(emptyList(), emptyList(), listOf(b), null))
    }

    @Test
    fun seedDropsOwnInvalidAndDuplicateKeys() {
        val fetched = listOf(a.uppercase(), " $a ", "not-hex", me, b, b)
        assertEquals(listOf(a, b), StarterPacks.seedForConfirmedEmpty(emptyList(), fetched, emptyList(), me))
    }

    @Test
    fun seedIsCappedAtMaxPackAccounts() {
        val fetched = (0 until 35).map { key(it) }
        val result = StarterPacks.seedForConfirmedEmpty(emptyList(), fetched, emptyList(), null)
        assertEquals((0 until StarterPacks.MAX_PACK_ACCOUNTS).map { key(it) }, result)
    }

    @Test
    fun seedIsNullWhenNothingValid() {
        assertNull(StarterPacks.seedForConfirmedEmpty(emptyList(), listOf("bad", me), listOf("nope"), me))
    }

    @Test
    fun mergeKeepsGlobalFirstAndDropsDuplicatesAndMissingTags() {
        val merged = StarterPacks.mergePackLists(
            listOf("starter-global", "starter-eu", "starter-missing"),
            mapOf("starter-global" to listOf(a, b), "starter-eu" to listOf(b, c))
        )
        assertEquals(listOf(a, b, c), merged)
    }

    @Test
    fun mergeIsCappedAtMaxPackAccountsWithOfficialFirstThenLocalThenGlobal() {
        val globalKeys = (0 until 25).map { key(it) }
        val localKeys = (25 until 50).map { key(it) }
        val merged = StarterPacks.mergePackLists(
            listOf("starter-eu", "starter-global"),
            mapOf(
                "starter-global" to globalKeys,
                "starter-eu" to localKeys
            )
        )
        val expected = listOf(key(0)) + localKeys + (1..4).map { key(it) }
        assertEquals(StarterPacks.MAX_PACK_ACCOUNTS, merged.size)
        assertEquals(expected, merged)
    }

    @Test
    fun mergePrefersCountryOverMacroThenGlobalAndDeduplicates() {
        val official = key(100)
        val g1 = key(101)
        val g2 = key(102)
        val cc1 = key(201)
        val cc2 = key(202)
        val macro1 = key(301)

        val mergedWithCountry = StarterPacks.mergePackLists(
            listOf("starter-cc-ph", "starter-sea", "starter-global"),
            mapOf(
                "starter-cc-ph" to listOf(cc1, official, cc2, "bad-key"),
                "starter-sea" to listOf(macro1),
                "starter-global" to listOf(official, g1, g2)
            )
        )
        assertEquals(listOf(official, cc1, cc2, g1, g2), mergedWithCountry)

        val mergedMacroFallback = StarterPacks.mergePackLists(
            listOf("starter-cc-ph", "starter-sea", "starter-global"),
            mapOf(
                "starter-cc-ph" to emptyList(),
                "starter-sea" to listOf(macro1),
                "starter-global" to listOf(official, g1)
            )
        )
        assertEquals(listOf(official, macro1, g1), mergedMacroFallback)

        val mergedWithoutGlobal = StarterPacks.mergePackLists(
            listOf("starter-cc-ph", "starter-sea", "starter-global"),
            mapOf("starter-cc-ph" to (0 until 35).map { key(it) })
        )
        assertEquals((0 until StarterPacks.MAX_PACK_ACCOUNTS).map { key(it) }, mergedWithoutGlobal)
    }

    @Test
    fun cacheKeyInvalidatesAcrossCountriesInSameMacroRegion() {
        val sg = StarterPacks.resolveLocation("en", "SG", "Asia/Singapore")
        val ph = StarterPacks.resolveLocation("en", "PH", "Asia/Manila")
        assertEquals(StarterPacks.Region.SEA, sg.macroRegion)
        assertEquals(StarterPacks.Region.SEA, ph.macroRegion)
        assertTrue(StarterPacks.isCacheStale(sg.cacheKey, nowMs - 1_000L, ph.cacheKey, nowMs))
        assertEquals(false, StarterPacks.isCacheStale(sg.cacheKey, nowMs - 1_000L, sg.cacheKey, nowMs))
    }

    @Test
    fun packRelayIsFirstWhenAbsent() {
        val order = StarterPacks.packRelayOrder(listOf("wss://one.example.test", "wss://two.example.test"))
        assertEquals(listOf(StarterPacks.PACK_RELAY, "wss://one.example.test", "wss://two.example.test"), order)
    }

    @Test
    fun packRelayAppearsOnceAtFrontWhenPresentWithTrailingSlash() {
        val order = StarterPacks.packRelayOrder(
            listOf("wss://one.example.test", StarterPacks.PACK_RELAY + "/", "wss://two.example.test")
        )
        assertEquals(listOf(StarterPacks.PACK_RELAY, "wss://one.example.test", "wss://two.example.test"), order)
    }

    @Test
    fun packRelayDropsBlanksAndKeepsOtherRelayOrder() {
        val order = StarterPacks.packRelayOrder(
            listOf("  ", "", "wss://one.example.test", "  wss://two.example.test  ")
        )
        assertEquals(listOf(StarterPacks.PACK_RELAY, "wss://one.example.test", "wss://two.example.test"), order)
    }

    @Test
    fun freshSameRegionCacheIsNotStale() {
        assertEquals(false, StarterPacks.isCacheStale("eu", nowMs - 1_000L, "eu", nowMs))
    }

    @Test
    fun cacheFromDifferentRegionIsStale() {
        assertEquals(true, StarterPacks.isCacheStale("us", nowMs - 1_000L, "eu", nowMs))
    }

    @Test
    fun missingCachedRegionIsStale() {
        assertEquals(true, StarterPacks.isCacheStale(null, nowMs - 1_000L, "eu", nowMs))
    }

    @Test
    fun zeroCachedAtIsStale() {
        assertEquals(true, StarterPacks.isCacheStale("eu", 0L, "eu", nowMs))
    }

    @Test
    fun cacheAtExactlyTtlIsStale() {
        assertEquals(true, StarterPacks.isCacheStale("eu", nowMs - StarterPacks.CACHE_TTL_MS, "eu", nowMs))
    }

    @Test
    fun cacheJustBelowTtlIsNotStale() {
        assertEquals(false, StarterPacks.isCacheStale("eu", nowMs - StarterPacks.CACHE_TTL_MS + 1, "eu", nowMs))
    }

    @Test
    fun cacheDatedInFutureIsStale() {
        assertEquals(true, StarterPacks.isCacheStale("eu", nowMs + 1_000L, "eu", nowMs))
    }
}
