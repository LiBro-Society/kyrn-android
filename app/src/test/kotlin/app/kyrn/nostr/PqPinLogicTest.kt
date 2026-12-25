package app.kyrn.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PqPinLogicTest {
    private val contact = "c".repeat(64)
    private val keyA = ByteArray(PqKeys.PUBLIC_KEY_BYTES) { 1 }
    private val keyB = ByteArray(PqKeys.PUBLIC_KEY_BYTES) { 2 }
    private val idLow = "1".repeat(64)
    private val idHigh = "9".repeat(64)

    private fun found(key: ByteArray, createdAt: Long, id: String = idHigh) =
        PqPrekey.Result.Accepted(key.copyOf(), createdAt, id)

    private fun pinOf(key: ByteArray, createdAt: Long, id: String = idHigh) =
        PqPin(contact, PqPrekeyLogic.keySha256(key), key.copyOf(), createdAt, id, 1_000L, 1_000L)

    @Test
    fun firstValidPrekeyIsPinned() {
        val d = PqPinLogic.decide(null, contact, found(keyA, 100), 5_000L)
        assertTrue(d is PqPinLogic.Decision.First)
        val pin = (d as PqPinLogic.Decision.First).pin
        assertEquals(PqPrekeyLogic.keySha256(keyA), pin.keySha256)
        assertTrue(pin.publicKey.contentEquals(keyA))
        assertEquals(100L, pin.keyCreatedAt)
        assertEquals(5_000L, pin.firstSeenMs)
        assertEquals(5_000L, pin.lastChangedMs)
    }

    @Test
    fun sameKeyInSameEventIsIgnored() {
        assertSame(PqPinLogic.Decision.Ignore, PqPinLogic.decide(pinOf(keyA, 100), contact, found(keyA, 100), 5_000L))
    }

    @Test
    fun sameKeyInNewerEventOnlyRefreshes() {
        val d = PqPinLogic.decide(pinOf(keyA, 100), contact, found(keyA, 200), 5_000L)
        assertTrue(d is PqPinLogic.Decision.Refresh)
        val pin = (d as PqPinLogic.Decision.Refresh).pin
        assertEquals(200L, pin.keyCreatedAt)
        assertEquals(1_000L, pin.firstSeenMs)
        assertEquals(1_000L, pin.lastChangedMs)
        assertTrue(pin.publicKey.contentEquals(keyA))
    }

    @Test
    fun newerDifferentKeyIsAChange() {
        val d = PqPinLogic.decide(pinOf(keyA, 100), contact, found(keyB, 101), 5_000L)
        assertTrue(d is PqPinLogic.Decision.Change)
        val pin = (d as PqPinLogic.Decision.Change).pin
        assertTrue(pin.publicKey.contentEquals(keyB))
        assertEquals(PqPrekeyLogic.keySha256(keyB), pin.keySha256)
        assertEquals(101L, pin.keyCreatedAt)
        assertEquals(1_000L, pin.firstSeenMs)
        assertEquals(5_000L, pin.lastChangedMs)
    }

    @Test
    fun olderPrekeyNeverReplacesAPin() {
        assertSame(PqPinLogic.Decision.Ignore, PqPinLogic.decide(pinOf(keyA, 100), contact, found(keyB, 99), 5_000L))
        assertSame(PqPinLogic.Decision.Ignore, PqPinLogic.decide(pinOf(keyA, 100), contact, found(keyA, 1), 5_000L))
    }

    @Test
    fun replayedOldKeyCannotFlipBackAfterAChange() {
        val afterChange = (PqPinLogic.decide(pinOf(keyA, 100), contact, found(keyB, 200), 5_000L)
            as PqPinLogic.Decision.Change).pin
        assertSame(PqPinLogic.Decision.Ignore, PqPinLogic.decide(afterChange, contact, found(keyA, 100), 6_000L))
    }

    @Test
    fun tieOnCreatedAtFollowsLowerId() {
        val pinnedHigh = pinOf(keyA, 100, idHigh)
        assertTrue(PqPinLogic.decide(pinnedHigh, contact, found(keyB, 100, idLow), 5_000L) is PqPinLogic.Decision.Change)
        val pinnedLow = pinOf(keyA, 100, idLow)
        assertSame(PqPinLogic.Decision.Ignore, PqPinLogic.decide(pinnedLow, contact, found(keyB, 100, idHigh), 5_000L))
    }

    @Test
    fun wrongKeySizeIsIgnored() {
        for (size in listOf(0, 1, PqKeys.PUBLIC_KEY_BYTES - 1, PqKeys.PUBLIC_KEY_BYTES + 1)) {
            val bad = PqPrekey.Result.Accepted(ByteArray(size), 500, idLow)
            assertSame(PqPinLogic.Decision.Ignore, PqPinLogic.decide(null, contact, bad, 5_000L))
            assertSame(PqPinLogic.Decision.Ignore, PqPinLogic.decide(pinOf(keyA, 100), contact, bad, 5_000L))
        }
    }

    @Test
    fun pinOwnsItsKeyBytes() {
        val input = found(keyA, 100)
        val pin = (PqPinLogic.decide(null, contact, input, 5_000L) as PqPinLogic.Decision.First).pin
        input.publicKey.fill(0)
        assertTrue(pin.publicKey.contentEquals(keyA))
    }
}
