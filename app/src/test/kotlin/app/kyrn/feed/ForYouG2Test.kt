package app.kyrn.feed

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ForYouG2Test {
    private val acctA = "a".repeat(64)
    private val acctB = "b".repeat(64)
    private val author1 = "1".repeat(64)
    private val author2 = "2".repeat(64)
    private val author3 = "3".repeat(64)
    private val disc1 = "d".repeat(64)
    private val disc2 = "e".repeat(64)

    private fun post(id: String, pubkey: String, text: String, createdAt: Int = 1_800_000_000): FeedPost =
        FeedPost(id = id, pubkey = pubkey, createdAt = createdAt, text = text)

    @Test
    fun dbSignalsPersistPerAccountAndWipeCompletely() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = FeedDatabase.createForTest(ctx, "fy_${UUID.randomUUID().toString().take(8)}.db")
        try {
            db.recordForYouSignal(acctA, author1, listOf("#Anime", "gaming"), LocalSignalKind.LIKE, nowMs = 1_000L)
            db.recordForYouSignal(acctA, author1, listOf("anime"), LocalSignalKind.TIP, nowMs = 2_000L)
            db.recordForYouSignal(acctA, author2, emptyList(), LocalSignalKind.SCROLL_PAST, nowMs = 3_000L)
            db.setForYouFollowedTopic(acctA, "#Art", followed = true, nowMs = 4_000L)
            db.setForYouShowLessAuthor(acctA, author3, enabled = true, nowMs = 5_000L)
            db.setForYouShowLessTopic(acctA, "crypto", enabled = true, nowMs = 6_000L)

            db.recordForYouSignal(acctB, author2, listOf("music"), LocalSignalKind.OPEN, nowMs = 7_000L)

            val sigA = db.loadPersonalSignals(acctA)
            assertEquals(1, sigA.authorSignals[author1]?.likes)
            assertEquals(1, sigA.authorSignals[author1]?.tips)
            assertEquals(1, sigA.authorSignals[author2]?.scrollPasts)
            assertEquals(1, sigA.topicSignals["anime"]?.likes)
            assertEquals(1, sigA.topicSignals["anime"]?.tips)
            assertTrue("art" in sigA.followedTopics)
            assertTrue(author3 in sigA.showLessAuthors)
            assertTrue("crypto" in sigA.showLessTopics)

            val sigB = db.loadPersonalSignals(acctB)
            assertEquals(1, sigB.authorSignals[author2]?.opens)
            assertTrue(sigB.followedTopics.isEmpty())

            db.clearForYouData(acctA)
            assertTrue(db.loadPersonalSignals(acctA).isEmpty())
            assertFalse(db.loadPersonalSignals(acctB).isEmpty())

            db.wipeAll()
            assertTrue(db.loadPersonalSignals(acctA).isEmpty())
            assertTrue(db.loadPersonalSignals(acctB).isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun topicsAndLanguageHintsStayLocalAndSafe() {
        assertEquals(listOf("anime", "pixel_art"), ForYouTopics.extractHashtags("Loving #Anime and #pixel_art today! #x"))
        assertEquals("en", ForYouTopics.detectLanguageHint("This is a nice post about the music and art for you."))
        assertEquals("ja", ForYouTopics.detectLanguageHint("今日はとてもいい天気ですね"))
        assertEquals("ko", ForYouTopics.detectLanguageHint("오늘 날씨가 정말 좋아요"))
        assertEquals("ar", ForYouTopics.detectLanguageHint("مرحبا بكم في هذا اليوم الجميل"))
        assertNull(ForYouTopics.detectLanguageHint("hi"))
    }

    @Test
    fun categoryPacksParseAndRejectMalformedFuzz() {
        val valid = NostrEvent(
            id = "0".repeat(64),
            pubkey = StarterPacks.CURATOR_PUBKEYS.first(),
            createdAt = 1_800_000_000,
            kind = NostrKind.FOLLOW_PACK,
            tags = listOf(
                listOf("d", "cat-anime"),
                listOf("title", "Anime\u0000 & Manga"),
                listOf("p", author1),
                listOf("p", author1),
                listOf("p", "not-a-pubkey"),
                listOf("p", author2)
            ),
            content = ""
        )
        val parsed = CategoryPacks.parseCategoryPack(valid, nowSec = 1_800_000_000L)
        assertNotNull(parsed)
        assertEquals("anime", parsed!!.id)
        assertEquals("Anime & Manga", parsed.title)
        assertEquals(listOf(author1, author2), parsed.pubkeys)

        val starter = valid.copy(tags = listOf(listOf("d", "starter-global"), listOf("p", author1)))
        assertNull(CategoryPacks.parseCategoryPack(starter))

        val rnd = Random(0x62CA7L)
        repeat(150) { i ->
            val badKind = if (i % 4 == 0) 1 else NostrKind.FOLLOW_PACK
            val badD = when (i % 5) {
                0 -> "cat-"
                1 -> "cat-bad/slash"
                2 -> "cat-" + "a".repeat(40)
                3 -> "starter-global"
                else -> "cat-ok"
            }
            val tags = buildList {
                add(listOf("d", badD))
                if (i % 5 == 4) {
                    if (i % 2 == 0) {
                        repeat(70) { add(listOf("p", author1)) }
                    } else {
                        add(listOf("p", "zz${rnd.nextInt()}"))
                    }
                } else {
                    add(listOf("p", author1))
                }
            }
            val ev = NostrEvent(id = "f".repeat(64), pubkey = author1, createdAt = 1_800_000_000, kind = badKind, tags = tags, content = "")
            assertNull("iter $i unexpectedly parsed", CategoryPacks.parseCategoryPack(ev))
        }
    }

    @Test
    fun rankerV2AppliesPersonalSignalsLanguageShowLessAndOneInFiveDiscovery() {
        val now = 1_800_000_000L
        val posts = listOf(
            post("p1", author1, "Hello world this is a regular post from the team", now.toInt() - 60),
            post("p2", author2, "New artwork drop #art and the colors look great for you", now.toInt() - 60),
            post("p3", author3, "Scroll past or show less post here", now.toInt() - 60),
            post("p4", author1, "Second update with the news and details for you", now.toInt() - 120),
            post("p5", author2, "Another great #art piece today with the crew", now.toInt() - 120),
            post("p6", disc1, "Fresh discovery voice from outside your circle", now.toInt() - 300),
            post("p7", disc2, "Second discovery creator from dynamic category pack", now.toInt() - 360)
        )
        val signals = PersonalSignals(
            authorSignals = mapOf(
                author2 to SignalCounts(likes = 3, tips = 1),
                author3 to SignalCounts(scrollPasts = 6)
            ),
            followedTopics = setOf("art"),
            showLessAuthors = setOf(author3),
            preferredLanguage = "en"
        )
        val ranked = ForYouRanker.rank(
            posts = posts,
            starterPack = listOf(author1, author2, author3),
            follows = setOf(author1, author2),
            followLists = mapOf(author1 to setOf(author3), author2 to setOf(author3)),
            me = acctA,
            nowSeconds = now,
            personalSignals = signals,
            discoveryAuthors = listOf(disc1, disc2),
            tuning = FeedTuning.DEFAULT
        )
        assertEquals(7, ranked.size)
        assertEquals(author2, ranked.first().pubkey)
        assertTrue(ranked.indexOfFirst { it.pubkey == author3 } > ranked.indexOfFirst { it.pubkey == author1 })
        assertTrue(ranked[4].pubkey in setOf(disc1, disc2))
    }

    @Test
    fun rankerV2ExcludesMutedAuthorsAndPreservesColdStart() {
        val now = 1_800_000_000L
        val p1 = post("p1", author1, "First starter post", now.toInt() - 10)
        val p2 = post("p2", author2, "Muted author post", now.toInt() - 5)

        val cold = ForYouRanker.rank(
            posts = listOf(p1, p2),
            starterPack = listOf(author1, author2),
            follows = emptySet(),
            followLists = emptyMap(),
            me = acctA,
            nowSeconds = now
        )
        assertEquals(listOf("p2", "p1"), cold.map { it.id })

        val muted = ForYouRanker.rank(
            posts = listOf(p1, p2),
            starterPack = listOf(author1, author2),
            follows = emptySet(),
            followLists = emptyMap(),
            me = acctA,
            nowSeconds = now,
            personalSignals = PersonalSignals(mutedAuthors = setOf(author2))
        )
        assertEquals(listOf("p1"), muted.map { it.id })
    }

    @Test
    fun categoryPacksRejectBadTimestampAndPreventRollback() {
        val now = 1_800_000_000L
        val validEv = NostrEvent(
            id = "e".repeat(64),
            pubkey = author1,
            createdAt = now.toInt(),
            kind = NostrKind.FOLLOW_PACK,
            tags = listOf(listOf("d", "cat-gaming"), listOf("title", "Gaming"), listOf("p", author2)),
            content = "",
            sig = "f".repeat(128)
        )
        assertNotNull(CategoryPacks.parseCategoryPack(validEv, nowSec = now))
        assertNull(CategoryPacks.parseCategoryPack(validEv.copy(createdAt = (now + CategoryPacks.MAX_FUTURE_SKEW_SEC + 60).toInt()), nowSec = now))
        assertNull(CategoryPacks.parseCategoryPack(validEv.copy(createdAt = 100), nowSec = now))
        assertNull(
            CategoryPacks.parseCategoryPack(
                validEv.copy(tags = validEv.tags + listOf(listOf("d", "cat-other"))),
                nowSec = now
            )
        )
        val fresh = CategoryPacks.CategoryPack("gaming", "Gaming", listOf(author2), createdAt = now.toInt(), eventId = "a".repeat(64))
        val stale = CategoryPacks.CategoryPack("gaming", "Old Gaming", listOf(author3), createdAt = now.toInt() - 3600, eventId = "b".repeat(64))
        val merged = CategoryPacks.mergeWithExisting(listOf(fresh), listOf(stale))
        assertEquals(1, merged.size)
        assertEquals("Gaming", merged[0].title)
        assertEquals(listOf(author2), merged[0].pubkeys)
    }

    @Test
    fun databaseForYouWriteRespectsIsAllowedGate() {
        val db = FeedDatabase.getInstance(ApplicationProvider.getApplicationContext())
        db.wipeAll()
        db.recordForYouSignal(acctA, author1, listOf("art"), LocalSignalKind.LIKE, isAllowed = { false })
        db.setForYouShowLessAuthor(acctA, author2, enabled = true, isAllowed = { false })
        db.setForYouFollowedTopic(acctA, "art", followed = true, isAllowed = { false })
        val sig = db.loadPersonalSignals(acctA)
        assertTrue(sig.authorSignals.isEmpty())
        assertTrue(sig.topicSignals.isEmpty())
        assertTrue(sig.showLessAuthors.isEmpty())
        assertTrue(sig.followedTopics.isEmpty())
    }
}
