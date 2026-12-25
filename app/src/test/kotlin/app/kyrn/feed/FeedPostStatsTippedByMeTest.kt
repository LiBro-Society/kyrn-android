package app.kyrn.feed

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.nostr.NostrKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FeedPostStatsTippedByMeTest {
    private val openDbs = mutableListOf<FeedDatabase>()

    private fun openTestDb(): FeedDatabase {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        return FeedDatabase.createForTest(ctx, "feed_tipped_test_${UUID.randomUUID()}.db")
            .also { openDbs += it }
    }

    @After
    fun tearDown() {
        openDbs.forEach { db -> runCatching { db.close() } }
        openDbs.clear()
    }

    @Test
    fun tippedByMeIsTrueForViewerKaspaTipReceiptAndFalseForOtherViewers() {
        val db = openTestDb()
        val postId = "11".repeat(32)
        val viewer = "aa".repeat(32)
        val other = "bb".repeat(32)

        db.recordInteraction(
            eventId = "e1".repeat(32),
            targetPostId = postId,
            actorPubkey = viewer,
            kind = NostrKind.KASPA_TIP_RECEIPT,
            content = "100000000",
            createdAt = 1_750_000_000
        )

        val viewerStats = db.getPostStats(listOf(postId), viewer)[postId]!!
        assertTrue(viewerStats.tippedByMe)
        assertEquals(1, viewerStats.tipCount)
        assertEquals(100_000_000L, viewerStats.tipTotalSompi)

        val otherStats = db.getPostStats(listOf(postId), other)[postId]!!
        assertFalse(otherStats.tippedByMe)
        assertEquals(1, otherStats.tipCount)
        assertEquals(100_000_000L, otherStats.tipTotalSompi)

        val anonStats = db.getPostStats(listOf(postId), null)[postId]!!
        assertFalse(anonStats.tippedByMe)
    }

    @Test
    fun tippedByMeIsTrueForViewerBaseTipReceiptWithoutChangingKasTotal() {
        val db = openTestDb()
        val postId = "22".repeat(32)
        val viewer = "cc".repeat(32)
        val other = "dd".repeat(32)

        db.recordInteraction(
            eventId = "e2".repeat(32),
            targetPostId = postId,
            actorPubkey = viewer.uppercase(),
            kind = NostrKind.BASE_TIP_RECEIPT,
            content = "1000000",
            createdAt = 1_750_000_010
        )

        val viewerStats = db.getPostStats(listOf(postId), viewer)[postId]!!
        assertTrue(viewerStats.tippedByMe)
        assertEquals(1, viewerStats.tipCount)
        assertEquals(1, viewerStats.baseTipCount)
        assertEquals(0L, viewerStats.tipTotalSompi)

        val viewerUpperStats = db.getPostStats(listOf(postId), viewer.uppercase())[postId]!!
        assertTrue(viewerUpperStats.tippedByMe)

        val otherStats = db.getPostStats(listOf(postId), other)[postId]!!
        assertFalse(otherStats.tippedByMe)
    }
}
