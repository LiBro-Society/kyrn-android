package app.kyrn.nostr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DmWrapKeysTest {
    private val own = "a".repeat(64)
    private val contact = "c".repeat(64)
    private val key = PqKeys.privateKeyFromSeed64(ByteArray(64) { it.toByte() }).publicKey
    private val badKey = ByteArray(PqKeys.PUBLIC_KEY_BYTES).also { it[0] = 0xFF.toByte(); it[1] = 0xFF.toByte() }

    private fun pin(bytes: ByteArray, hash: String = PqPrekeyLogic.keySha256(bytes)) =
        PqPin(contact, hash, bytes, 100L, "1".repeat(64), 1L, 1L)

    private var lookups = 0

    private fun keyFor(
        recipient: String,
        found: PqPins.PinLookup,
        relayHeld: ByteArray? = null,
        ownKey: String? = own
    ): WrapKey = DmWrapKeys.keyFor(ownKey, recipient, { _, _ -> lookups++; found }, { relayHeld })

    private fun assertUnusable(block: () -> Unit) {
        assertThrows(PqKeyUnusableException::class.java) { block() }
    }

    @Test
    fun notPinnedIsClassic() {
        assertSame(WrapKey.Classic, keyFor(contact, PqPins.PinLookup.NotPinned))
    }

    @Test
    fun usablePinIsPq() {
        val k = keyFor(contact.uppercase(), PqPins.PinLookup.Pinned(pin(key)))
        assertTrue(k is WrapKey.Pq)
        assertArrayEquals(key, (k as WrapKey.Pq).ek.encoded)
    }

    @Test
    fun pinReadErrorFailsClosed() {
        assertUnusable { keyFor(contact, PqPins.PinLookup.Error) }
    }

    @Test
    fun pinWithWrongHashFailsClosed() {
        assertUnusable { keyFor(contact, PqPins.PinLookup.Pinned(pin(key, hash = "0".repeat(64)))) }
    }

    @Test
    fun pinWithBadKeyBytesFailsClosed() {
        assertUnusable { keyFor(contact, PqPins.PinLookup.Pinned(pin(badKey))) }
        assertUnusable { keyFor(contact, PqPins.PinLookup.Pinned(pin(key.copyOf(key.size - 1)))) }
        assertUnusable { keyFor(contact, PqPins.PinLookup.Pinned(pin(ByteArray(0)))) }
    }

    @Test
    fun invalidKeysFailClosedWithoutLookup() {
        assertUnusable { keyFor("not hex", PqPins.PinLookup.NotPinned) }
        assertUnusable { keyFor("c".repeat(63), PqPins.PinLookup.NotPinned) }
        assertUnusable { keyFor(contact, PqPins.PinLookup.NotPinned, ownKey = null) }
        assertEquals(0, lookups)
    }

    @Test
    fun selfCopyUsesRelayHeldKeyNeverPins() {
        val pq = keyFor(own, PqPins.PinLookup.Error, relayHeld = key)
        assertArrayEquals(key, (pq as WrapKey.Pq).ek.encoded)
        assertSame(WrapKey.Classic, keyFor(own.uppercase(), PqPins.PinLookup.Error, relayHeld = null))
        assertUnusable { keyFor(own, PqPins.PinLookup.Error, relayHeld = badKey) }
        assertEquals(0, lookups)
    }
}
