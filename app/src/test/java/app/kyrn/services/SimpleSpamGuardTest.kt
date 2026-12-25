package app.kyrn.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SimpleSpamGuardTest {
    @Test
    fun rejectsEmptyAndOversizedPayloadsAndBlankPeers() {
        var now = 1_000L
        val guard = SimpleSpamGuard(clockMs = { now })

        assertFalse(guard.allow("", "hello"))
        assertFalse(guard.allow("   ", "hello"))
        assertFalse(guard.allow("peer1", ""))
        assertFalse(guard.allow("peer1", "a".repeat(SimpleSpamGuard.DEFAULT_MAX_PAYLOAD_BYTES_FOR_HASH + 1)))
        assertEquals(0, guard.trackedPeerCount())
        assertEquals(0, guard.trackedHashCount())
    }

    @Test
    fun enforcesTokenBucketAndDuplicateWindow() {
        var now = 10_000L
        val guard = SimpleSpamGuard(
            maxTokens = 3.0,
            refillPerSecond = 1.0,
            duplicateWindowMs = 5_000L,
            clockMs = { now }
        )

        assertTrue(guard.allow("peerA", "msg-1"))
        assertFalse(guard.allow("peerA", "msg-1"))
        assertTrue(guard.allow("peerA", "msg-2"))
        assertTrue(guard.allow("peerA", "msg-3"))
        assertFalse(guard.allow("peerA", "msg-4"))

        now += 1_000L
        assertTrue(guard.allow("peerA", "msg-4"))
        now += 1_000L
        assertFalse(guard.allow("peerA", "msg-1"))
        now += 5_000L
        assertTrue(guard.allow("peerA", "msg-1"))
    }

    @Test
    fun boundsMemoryUnderSybilPeerFlood() {
        val now = 50_000L
        val maxPeers = 64
        val maxHashes = 128
        val guard = SimpleSpamGuard(
            maxPeers = maxPeers,
            maxRecentHashes = maxHashes,
            clockMs = { now }
        )
        val rng = Random(20261221L)
        repeat(2_000) { idx ->
            val peer = "sybil_${rng.nextInt(1_000_000)}_$idx"
            guard.allow(peer, "payload_$idx")
        }
        assertTrue(guard.trackedPeerCount() <= maxPeers)
        assertTrue(guard.trackedHashCount() <= maxHashes)
    }

    @Test
    fun fixedSeedMalformedFuzzNeverThrowsAndStaysBounded() {
        var now = 1_000L
        val guard = SimpleSpamGuard(maxPeers = 32, maxRecentHashes = 64, clockMs = { now })
        val rng = Random(424242L)
        repeat(1_500) {
            now += rng.nextLong(0L, 2_000L)
            val peerLen = rng.nextInt(0, 300)
            val peer = buildString(peerLen) {
                repeat(peerLen) { append(rng.nextInt(0, 128).toChar()) }
            }
            val msgLen = rng.nextInt(0, 20_000)
            val msg = buildString(msgLen) {
                repeat(msgLen) { append(rng.nextInt(0, 256).toChar()) }
            }
            guard.allow(peer, msg)
            assertTrue(guard.trackedPeerCount() <= 32)
            assertTrue(guard.trackedHashCount() <= 64)
        }
    }

    @Test
    fun resetClearsBucketsAndDuplicateHistory() {
        val now = 1_000L
        val guard = SimpleSpamGuard(maxTokens = 1.0, refillPerSecond = 0.0, clockMs = { now })

        assertTrue(guard.allow("peer1", "once"))
        assertFalse(guard.allow("peer1", "once"))
        assertFalse(guard.allow("peer1", "twice"))
        assertEquals(1, guard.trackedPeerCount())
        assertEquals(1, guard.trackedHashCount())

        guard.reset()
        assertEquals(0, guard.trackedPeerCount())
        assertEquals(0, guard.trackedHashCount())
        assertTrue(guard.allow("peer1", "once"))
    }

    @Test
    fun normalizesPeerIdCaseToPreventBucketBypass() {
        val now = 5_000L
        val guard = SimpleSpamGuard(maxTokens = 2.0, refillPerSecond = 0.0, clockMs = { now })

        assertTrue(guard.allow("AbCdEf01", "msg-1"))
        assertFalse(guard.allow("abcdef01", "msg-1"))
        assertTrue(guard.allow("ABCDEF01", "msg-2"))
        assertFalse(guard.allow("aBcDeF01", "msg-3"))
        assertEquals(1, guard.trackedPeerCount())
    }
}
