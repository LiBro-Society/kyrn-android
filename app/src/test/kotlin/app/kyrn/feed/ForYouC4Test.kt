package app.kyrn.feed

import app.kyrn.nostr.NostrKind
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private fun key(i: Int): String = i.toString(16).padStart(64, '0')

private fun post(id: String, pubkey: String = key(1), createdAt: Int = 1): FeedPost =
    FeedPost(id = id, pubkey = pubkey, createdAt = createdAt, text = "t")

private fun writeRelay(url: String): Nip65RelayList.RelayEntry =
    Nip65RelayList.RelayEntry(url = url, read = false, write = true)

private fun readRelay(url: String): Nip65RelayList.RelayEntry =
    Nip65RelayList.RelayEntry(url = url, read = true, write = false)

private val POOL = listOf("wss://a.test", "wss://b.test")

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ForYouC4Test {
    @Test
    fun constants_fetchAuthors25_reservedPackSlots3() {
        assertEquals(25, ForYouFeed.FETCH_AUTHORS)
        assertEquals(3, ForYouFeed.RESERVED_PACK_SLOTS)
    }

    @Test
    fun pickFetchAuthors_defaultTotal_top22ByWeight_then3PackCreators() {
        val weights = (1..40).associate { key(it) to (100 - it) }
        val pack = (101..105).map { key(it) }
        val result = ForYouFeed.pickFetchAuthors(weights, pack, ownPubkeyHex = null)
        assertEquals(25, result.distinct().size)
        val expected = (1..22).map { key(it) } + (101..103).map { key(it) }
        assertEquals(expected, result)
    }

    @Test
    fun authorsFilter_shape_textNotesOnly_limit250_noIdsOrUntil() {
        val authors = (1..25).map { key(it) }
        val filter = FeedNetwork.forYouAuthorsFilter(authors)
        assertEquals(listOf(NostrKind.TEXT_NOTE), filter.kinds)
        assertEquals(authors, filter.authors)
        assertEquals(250, filter.limit)
        assertEquals(null, filter.since)
        assertEquals(null, filter.ids)
        assertEquals(null, filter.until)
    }

    @Test
    fun authorsFilter_threeAuthors_limit30() {
        val filter = FeedNetwork.forYouAuthorsFilter((1..3).map { key(it) })
        assertEquals(30, filter.limit)
    }

    @Test
    fun authorsFilter_oneAuthor_limit10() {
        val filter = FeedNetwork.forYouAuthorsFilter(listOf(key(1)))
        assertEquals(10, filter.limit)
    }

    @Test
    fun authorsFilter_fortyAuthors_limitCappedAt250() {
        val filter = FeedNetwork.forYouAuthorsFilter((1..40).map { key(it) })
        assertEquals(250, filter.limit)
    }

    @Test
    fun authorsFilter_emptyList_limit1_noAuthors() {
        val filter = FeedNetwork.forYouAuthorsFilter(emptyList())
        assertEquals(1, filter.limit)
        assertEquals(emptyList<String>(), filter.authors)
    }

    @Test
    fun readTargets_poolFirst_threeExtrasFromAuthor_readOnlyRelayNever() {
        val map = mapOf(
            key(1) to listOf(
                writeRelay("wss://w1.test"),
                writeRelay("wss://w2.test"),
                writeRelay("wss://w3.test"),
                writeRelay("wss://w4.test"),
                readRelay("wss://r1.test")
            )
        )
        val result = FeedNetwork.forYouReadTargets(POOL, map, listOf(key(1)))
        assertEquals(listOf("wss://a.test", "wss://b.test", "wss://w1.test", "wss://w2.test", "wss://w3.test"), result)
    }

    @Test
    fun readTargets_authorWriteRelayEqualToPool_addsNothing() {
        val map = mapOf(key(1) to listOf(writeRelay("wss://a.test"), writeRelay("wss://b.test")))
        val result = FeedNetwork.forYouReadTargets(POOL, map, listOf(key(1)))
        assertEquals(POOL, result)
    }

    @Test
    fun readTargets_sharedWriteRelayAcrossAuthors_appearsOnce() {
        val map = mapOf(
            key(1) to listOf(writeRelay("wss://shared.test")),
            key(2) to listOf(writeRelay("wss://shared.test"))
        )
        val result = FeedNetwork.forYouReadTargets(POOL, map, listOf(key(1), key(2)))
        assertEquals(listOf("wss://a.test", "wss://b.test", "wss://shared.test"), result)
    }

    @Test
    fun readTargets_totalCappedAt12_withPoolFirst() {
        val map = (1..12).associate { i -> key(i) to listOf(writeRelay("wss://h$i.test")) }
        val result = FeedNetwork.forYouReadTargets(POOL, map, (1..12).map { key(it) })
        assertEquals(12, result.size)
        assertEquals(POOL, result.take(2))
        assertEquals((1..10).map { "wss://h$it.test" }, result.drop(2))
    }

    @Test
    fun readTargets_authorMissingFromMap_addsNothing() {
        val result = FeedNetwork.forYouReadTargets(POOL, emptyMap(), listOf(key(9)))
        assertEquals(POOL, result)
    }

    @Test
    fun readTargets_authorsTakenInGivenOrder() {
        val map = mapOf(
            key(1) to listOf(writeRelay("wss://x1.test")),
            key(2) to listOf(writeRelay("wss://x2.test"))
        )
        assertEquals(
            listOf("wss://a.test", "wss://b.test", "wss://x1.test", "wss://x2.test"),
            FeedNetwork.forYouReadTargets(POOL, map, listOf(key(1), key(2)))
        )
        assertEquals(
            listOf("wss://a.test", "wss://b.test", "wss://x2.test", "wss://x1.test"),
            FeedNetwork.forYouReadTargets(POOL, map, listOf(key(2), key(1)))
        )
    }

    @Test
    fun freshnessOrder_emptySeen_returnsSameList() {
        val ranked = listOf(post("p1"), post("p2"))
        assertEquals(ranked, ForYouFreshness.order(ranked, emptySet()))
    }

    @Test
    fun freshnessOrder_seenMovesBehind_keepsRankOrderInEachGroup() {
        val ranked = (1..6).map { post("p$it") }
        val result = ForYouFreshness.order(ranked, setOf("p2", "p5"))
        assertEquals(listOf("p1", "p3", "p4", "p6", "p2", "p5"), result.map { it.id })
    }

    @Test
    fun freshnessOrder_idMatchIgnoresCaseAndSpaces() {
        val ranked = listOf(post("P1 "), post("p2"))
        val result = ForYouFreshness.order(ranked, setOf("p1"))
        assertEquals(listOf("p2", "P1 "), result.map { it.id })
    }

    @Test
    fun freshnessOrder_allSeen_sameOrder() {
        val ranked = listOf(post("p1"), post("p2"), post("p3"))
        assertEquals(ranked, ForYouFreshness.order(ranked, setOf("p1", "p2", "p3")))
    }

    @Test
    fun freshnessOrder_seenIdsNotInList_changeNothing() {
        val ranked = listOf(post("p1"), post("p2"))
        assertEquals(ranked, ForYouFreshness.order(ranked, setOf("zz", "yy")))
    }

    @Test
    fun freshnessRemember_addsTopShownLowercasedTrimmed_afterOldOnes() {
        val shown = listOf(post("A1"), post(" B2 "), post("c3"))
        val result = ForYouFreshness.remember(listOf("old1", "old2"), shown)
        assertEquals(listOf("old1", "old2", "a1", "b2", "c3"), result)
    }

    @Test
    fun freshnessRemember_seenAgainMovesToEnd() {
        val result = ForYouFreshness.remember(listOf("a", "b", "c"), listOf(post("b"), post("x")))
        assertEquals(listOf("a", "c", "b", "x"), result)
    }

    @Test
    fun freshnessRemember_maxFive_keepsNewestFive() {
        val shown = (1..8).map { post("i$it") }
        val result = ForYouFreshness.remember(emptyList(), shown, max = 5)
        assertEquals(listOf("i4", "i5", "i6", "i7", "i8"), result)
    }

    @Test
    fun freshnessRemember_topZero_addsNothing() {
        val result = ForYouFreshness.remember(listOf("a"), listOf(post("b")), top = 0)
        assertEquals(listOf("a"), result)
    }

    @Test
    fun freshnessRemember_emptyShown_returnsSeenUnchanged() {
        assertEquals(listOf("a", "b"), ForYouFreshness.remember(listOf("a", "b"), emptyList()))
    }

    @Test
    fun freshnessRemember_defaultTopIsTwelve() {
        val shown = (1..20).map { post("s$it") }
        val result = ForYouFreshness.remember(emptyList(), shown)
        assertEquals(12, result.size)
        assertEquals((1..12).map { "s$it" }, result)
    }
}
