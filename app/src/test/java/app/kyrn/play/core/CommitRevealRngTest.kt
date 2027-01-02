package app.kyrn.play.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CommitRevealRngTest {
    private val sidA = "11111111111111111111111111111111"
    private val sidB = "22222222222222222222222222222222"
    private val p1 = "a".repeat(64)
    private val p2 = "b".repeat(64)
    private val p3 = "c".repeat(64)
    private val nonce1 = "1a".repeat(32)
    private val nonce2 = "2b".repeat(32)
    private val nonce3 = "3c".repeat(32)

    @Test
    fun commitsAndVerifiesWithDomainSeparation() {
        val commit = CommitRevealRng.computeCommitment(nonce1, sidA, seq = 5L, playerPubkeyHex = p1)
        assertEquals(64, commit.length)
        assertTrue(CommitRevealRng.verifyReveal(commit, nonce1, sidA, seq = 5L, playerPubkeyHex = p1))

        assertFalse(CommitRevealRng.verifyReveal(commit, nonce1, sidA, seq = 5L, playerPubkeyHex = p2))

        assertFalse(CommitRevealRng.verifyReveal(commit, nonce2, sidA, seq = 5L, playerPubkeyHex = p1))
        assertFalse(CommitRevealRng.verifyReveal(commit, nonce1, sidB, seq = 5L, playerPubkeyHex = p1))
        assertFalse(CommitRevealRng.verifyReveal(commit, nonce1, sidA, seq = 6L, playerPubkeyHex = p1))
        assertFalse(CommitRevealRng.verifyReveal("0".repeat(64), nonce1, sidA, seq = 5L, playerPubkeyHex = p1))
        assertFalse(CommitRevealRng.verifyReveal("not-hex", nonce1, sidA, seq = 5L, playerPubkeyHex = p1))
        assertFalse(CommitRevealRng.verifyReveal(commit, nonce1.uppercase(), sidA, seq = 5L, playerPubkeyHex = p1))
        assertFalse(CommitRevealRng.verifyReveal(commit, nonce1, sidA, seq = 5L, playerPubkeyHex = p1.uppercase()))
        assertFalse(CommitRevealRng.verifyReveal(commit, nonce1, sidA, seq = 5L, playerPubkeyHex = "bad"))
        assertFalse(CommitRevealRng.verifyReveal(commit, nonce1, "bad", seq = 5L, playerPubkeyHex = p1))
        assertFalse(CommitRevealRng.verifyReveal(commit, nonce1, sidA, seq = -1L, playerPubkeyHex = p1))
    }

    @Test
    fun seedDerivationIsIndependentOfArrivalOrder() {
        val order1 = linkedMapOf(p1 to nonce1, p2 to nonce2, p3 to nonce3)
        val order2 = linkedMapOf(p3 to nonce3, p1 to nonce1, p2 to nonce2)
        val seed1 = CommitRevealRng.deriveSeed(sidA, seq = 1L, order1)
        val seed2 = CommitRevealRng.deriveSeed(sidA, seq = 1L, order2)
        assertEquals(32, seed1.size)
        assertArrayEquals(seed1, seed2)

        val seedDiffSeq = CommitRevealRng.deriveSeed(sidA, seq = 2L, order1)
        val seedDiffSid = CommitRevealRng.deriveSeed(sidB, seq = 1L, order1)
        assertFalse(seed1.contentEquals(seedDiffSeq))
        assertFalse(seed1.contentEquals(seedDiffSid))
    }

    @Test
    fun deriveUniformIntIsDeterministicAndInRange() {
        val seed = CommitRevealRng.deriveSeed(sidA, seq = 1L, mapOf(p1 to nonce1, p2 to nonce2))
        assertEquals(0, CommitRevealRng.deriveUniformInt(seed, step = 0, bound = 1))
        val counts = IntArray(6)
        for (step in 0 until 600) {
            val v1 = CommitRevealRng.deriveUniformInt(seed, step = step, bound = 6)
            val v2 = CommitRevealRng.deriveUniformInt(seed, step = step, bound = 6)
            assertEquals(v1, v2)
            assertTrue(v1 in 0 until 6)
            counts[v1]++
        }
        for (count in counts) {
            assertTrue("Bucket under-represented: $count", count > 50)
        }
        assertNotEquals(
            CommitRevealRng.deriveUniformInt(seed, step = 0, bound = 1_000_000),
            CommitRevealRng.deriveUniformInt(seed, step = 1, bound = 1_000_000)
        )
    }
}
