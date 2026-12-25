package app.kyrn.feed

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.nostr.NostrKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FeedBaseTipCountingTest {
    private val openDbs = mutableListOf<FeedDatabase>()

    private fun openTestDb(): FeedDatabase {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        return FeedDatabase.createForTest(ctx, "feed_base_tip_test_${UUID.randomUUID()}.db")
            .also { openDbs += it }
    }

    @After
    fun tearDown() {
        openDbs.forEach { db -> runCatching { db.close() } }
        openDbs.clear()
    }

    @Test
    fun kasAndBaseReceiptsForSamePostBothCount() {
        val db = openTestDb()
        val postId = "22".repeat(32)

        db.recordInteraction(
            eventId = "e1".repeat(32),
            targetPostId = postId,
            actorPubkey = "cc".repeat(32),
            kind = NostrKind.KASPA_TIP_RECEIPT,
            content = "250000000",
            createdAt = 1_750_000_000
        )
        db.recordInteraction(
            eventId = "e2".repeat(32),
            targetPostId = postId,
            actorPubkey = "dd".repeat(32),
            kind = NostrKind.BASE_TIP_RECEIPT,
            content = "5000000",
            createdAt = 1_750_000_001
        )

        val stats = db.getPostStats(listOf(postId), null)[postId]!!
        assertEquals(2, stats.tipCount)
        assertEquals(1, stats.baseTipCount)
        assertEquals(250_000_000L, stats.tipTotalSompi)
    }

    @Test
    fun sameBaseEventIdCountsOnce() {
        val db = openTestDb()
        val postId = "22".repeat(32)

        repeat(2) {
            db.recordInteraction(
                eventId = "e1".repeat(32),
                targetPostId = postId,
                actorPubkey = "cc".repeat(32),
                kind = NostrKind.BASE_TIP_RECEIPT,
                content = "5000000",
                createdAt = 1_750_000_000
            )
        }

        val stats = db.getPostStats(listOf(postId), null)[postId]!!
        assertEquals(1, stats.tipCount)
        assertEquals(1, stats.baseTipCount)
    }

    @Test
    fun baseOnlyPostHasZeroKasTotal() {
        val db = openTestDb()
        val postId = "22".repeat(32)

        db.recordInteraction(
            eventId = "e1".repeat(32),
            targetPostId = postId,
            actorPubkey = "cc".repeat(32),
            kind = NostrKind.BASE_TIP_RECEIPT,
            content = "5000000",
            createdAt = 1_750_000_000
        )
        db.recordInteraction(
            eventId = "e2".repeat(32),
            targetPostId = postId,
            actorPubkey = "dd".repeat(32),
            kind = NostrKind.BASE_TIP_RECEIPT,
            content = "400000000000000",
            createdAt = 1_750_000_001
        )

        val stats = db.getPostStats(listOf(postId), null)[postId]!!
        assertEquals(2, stats.tipCount)
        assertEquals(2, stats.baseTipCount)
        assertEquals(0L, stats.tipTotalSompi)
    }

    @Test
    fun kasOnlyPostHasNoBaseCount() {
        val db = openTestDb()
        val postId = "22".repeat(32)

        db.recordInteraction(
            eventId = "e1".repeat(32),
            targetPostId = postId,
            actorPubkey = "cc".repeat(32),
            kind = NostrKind.KASPA_TIP_RECEIPT,
            content = "250000000",
            createdAt = 1_750_000_000
        )

        val stats = db.getPostStats(listOf(postId), null)[postId]!!
        assertEquals(1, stats.tipCount)
        assertEquals(0, stats.baseTipCount)
        assertEquals(250_000_000L, stats.tipTotalSompi)
    }

    @Test
    fun baseReceiptIsTipEngagement() {
        val db = openTestDb()
        val postId = "22".repeat(32)
        val actor = "cc".repeat(32)

        db.recordInteraction(
            eventId = "e1".repeat(32),
            targetPostId = postId,
            actorPubkey = actor.uppercase(),
            kind = NostrKind.BASE_TIP_RECEIPT,
            content = "5000000",
            createdAt = 1_750_000_000
        )

        val baseEngagement = db.getEngagement(listOf(postId))[postId]!!
        assertEquals(true, baseEngagement.contains(Engagement(actor.lowercase(), EngagementKind.TIP)))

        val kasPostId = "33".repeat(32)
        db.recordInteraction(
            eventId = "e2".repeat(32),
            targetPostId = kasPostId,
            actorPubkey = actor,
            kind = NostrKind.KASPA_TIP_RECEIPT,
            content = "250000000",
            createdAt = 1_750_000_001
        )

        val kasEngagement = db.getEngagement(listOf(kasPostId))[kasPostId]!!
        assertEquals(true, kasEngagement.contains(Engagement(actor.lowercase(), EngagementKind.TIP)))
    }

    @Test
    fun showsCountOnlyWithBaseTips() {
        assertEquals(false, TipTotals.showsCount(0))
        assertEquals(true, TipTotals.showsCount(1))
        assertEquals(true, TipTotals.showsCount(3))
    }

    @Test
    fun countsStaySeparatePerPost() {
        val db = openTestDb()
        val postA = "22".repeat(32)
        val postB = "33".repeat(32)

        db.recordInteraction(
            eventId = "e1".repeat(32),
            targetPostId = postA,
            actorPubkey = "cc".repeat(32),
            kind = NostrKind.BASE_TIP_RECEIPT,
            content = "5000000",
            createdAt = 1_750_000_000
        )
        db.recordInteraction(
            eventId = "e2".repeat(32),
            targetPostId = postB,
            actorPubkey = "dd".repeat(32),
            kind = NostrKind.KASPA_TIP_RECEIPT,
            content = "250000000",
            createdAt = 1_750_000_001
        )

        val stats = db.getPostStats(listOf(postA, postB), null)
        val a = stats[postA]!!
        assertEquals(1, a.baseTipCount)
        assertEquals(0L, a.tipTotalSompi)

        val b = stats[postB]!!
        assertEquals(0, b.baseTipCount)
        assertEquals(1, b.tipCount)
    }
}
