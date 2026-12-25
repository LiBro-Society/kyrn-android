package app.kyrn.nostr

import app.kyrn.feed.FeedNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PerRelayVerifyBudgetTest {
    @Test
    fun hostileRelayFloodCannotStarveHonestRelays() {
        val budget = PerRelayVerifyBudget(perRelayMax = 4, globalMax = 20)
        val hostile = "wss://hostile.example"
        val honest = "wss://honest.example"

        repeat(4) { i ->
            assertTrue(budget.tryAcquire(hostile, "a".repeat(63) + i))
        }
        assertFalse(budget.isRelayCapped(hostile))
        assertFalse(budget.tryAcquire(hostile, "b".repeat(64)))
        assertTrue(budget.isRelayCapped(hostile))
        assertEquals(setOf(hostile), budget.cappedRelays())
        assertFalse(budget.wasGlobalCapHit())

        repeat(4) { i ->
            assertTrue(budget.tryAcquire(honest, "c".repeat(63) + i))
        }
        assertFalse(budget.isRelayCapped(honest))
    }

    @Test
    fun hostileRelayCannotPoisonHonestRelayWithSameEventId() {
        val budget = PerRelayVerifyBudget(perRelayMax = 4, globalMax = 20)
        val hostile = "wss://hostile.example"
        val honest = "wss://honest.example"
        val realId = "d".repeat(64)

        assertTrue(budget.tryAcquire(hostile, realId))
        assertFalse(budget.tryAcquire(hostile, realId))
        assertTrue(budget.tryAcquire(honest, realId))
        budget.markVerified(realId)
        assertFalse(budget.tryAcquire("wss://third.example", realId))
    }

    @Test
    fun globalCapHitIsRecorded() {
        val budget = PerRelayVerifyBudget(perRelayMax = 4, globalMax = 3)
        assertTrue(budget.tryAcquire("wss://r1.example", "1".repeat(64)))
        assertTrue(budget.tryAcquire("wss://r2.example", "2".repeat(64)))
        assertTrue(budget.tryAcquire("wss://r3.example", "3".repeat(64)))
        assertFalse(budget.wasGlobalCapHit())
        assertFalse(budget.tryAcquire("wss://r4.example", "4".repeat(64)))
        assertTrue(budget.wasGlobalCapHit())
    }

    @Test
    fun ownPrekeyEmptyConfirmationRequiresQuorumOfCleanPoolRelays() {
        val pool = listOf(
            "wss://relay.kyrn.app",
            "wss://relay.primal.net",
            "wss://nos.lol",
            "wss://relay.nostr.net",
            "wss://nostr.mom"
        )
        assertFalse(FeedNetwork.canConfirmEmptyOwnPrekey(pool, setOf("wss://relay.primal.net")))
        assertFalse(FeedNetwork.canConfirmEmptyOwnPrekey(pool, setOf("wss://relay.primal.net", "wss://nos.lol")))
        assertFalse(
            FeedNetwork.canConfirmEmptyOwnPrekey(
                pool,
                setOf("wss://relay.primal.net", "wss://nos.lol", "wss://evil.example")
            )
        )
        assertTrue(
            FeedNetwork.canConfirmEmptyOwnPrekey(
                pool,
                setOf("wss://relay.primal.net", "wss://nos.lol", "wss://relay.kyrn.app")
            )
        )
        val two = listOf("wss://relay.kyrn.app", "wss://nos.lol")
        assertFalse(FeedNetwork.canConfirmEmptyOwnPrekey(two, setOf("wss://relay.kyrn.app")))
        assertTrue(FeedNetwork.canConfirmEmptyOwnPrekey(two, setOf("wss://relay.kyrn.app", "wss://nos.lol")))
    }

    @Test
    fun postCapFloodAndMalformedIdsDoNotGrowSeenSet() {
        val budget = PerRelayVerifyBudget(perRelayMax = 3, globalMax = 20)
        val hostile = "wss://hostile.example"

        assertFalse(budget.tryAcquire(hostile, "x".repeat(400_000)))
        assertFalse(budget.tryAcquire(hostile, "not-hex"))
        assertEquals(0, budget.seenSizeForTests())

        assertTrue(budget.tryAcquire(hostile, "1".repeat(64)))
        assertFalse(budget.tryAcquire(hostile, "2".repeat(64)))
        assertTrue(budget.isRelayCapped(hostile))
        val sizeAtCap = budget.seenSizeForTests()
        repeat(500) { i ->
            val hex = i.toString(16).padStart(64, '0')
            assertFalse(budget.tryAcquire(hostile, hex))
        }
        assertEquals(sizeAtCap, budget.seenSizeForTests())
    }
}
