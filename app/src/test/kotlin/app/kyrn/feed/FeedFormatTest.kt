package app.kyrn.feed

import org.junit.Assert.assertEquals
import org.junit.Test

class FeedFormatTest {
    @Test fun ageLabels() {
        val now = 1_000_000L
        assertEquals("now", FeedFormat.age(now, now - 10))
        assertEquals("now", FeedFormat.age(now, now + 30))
        assertEquals("1m", FeedFormat.age(now, now - 50))
        assertEquals("5m", FeedFormat.age(now, now - 300))
        assertEquals("3h", FeedFormat.age(now, now - 3 * 3600))
        assertEquals("2d", FeedFormat.age(now, now - 2 * 86400))
        assertEquals("2w", FeedFormat.age(now, now - 15 * 86400))
    }
}
