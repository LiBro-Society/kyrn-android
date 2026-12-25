package app.kyrn.ui

import app.kyrn.model.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date
import kotlin.random.Random

class QrScannerAndMessageTest {
    @Test
    fun `sanitizeQrPayload enforces length ceiling and rejects control characters`() {
        assertNull(sanitizeQrPayload(null))
        assertNull(sanitizeQrPayload(""))
        assertNull(sanitizeQrPayload("   \t\n "))
        assertNull(sanitizeQrPayload("kaspa:qr" + "\u0000" + "payload"))
        assertNull(sanitizeQrPayload("line1\nline2"))
        assertNull(sanitizeQrPayload("a".repeat(2049)))

        val maxValid = "a".repeat(2048)
        assertEquals(maxValid, sanitizeQrPayload("  $maxValid  "))
        assertEquals("kaspa:qptest123", sanitizeQrPayload("kaspa:qptest123"))

        val rng = Random(0xB443_0001L)
        repeat(300) {
            val len = rng.nextInt(0, 2600)
            val candidate = buildString(len) {
                repeat(len) {
                    val code = when (rng.nextInt(5)) {
                        0 -> rng.nextInt(0, 32)
                        1 -> 0x7F
                        else -> rng.nextInt(32, 127)
                    }
                    append(code.toChar())
                }
            }
            val cleaned = sanitizeQrPayload(candidate)
            if (cleaned != null) {
                assertTrue(cleaned.isNotEmpty())
                assertTrue(cleaned.length <= 2048)
                assertFalse(cleaned.any { it.isISOControl() })
            }
        }
    }

    @Test
    fun `isFromSelf rejects nickname spoofing when senderPeerID or senderNostrPubkey differs`() {
        val myPeerId = "1111222233334444"
        val spoofedByPeer = ChatMessage(
            sender = "Alice",
            content = "hello",
            timestamp = Date(1000L),
            senderPeerID = "deadbeefcafebabe"
        )
        assertFalse(spoofedByPeer.isFromSelf("Alice", myPeerId))

        val spoofedWithHash = spoofedByPeer.copy(sender = "Alice#9999")
        assertFalse(spoofedWithHash.isFromSelf("Alice", myPeerId))

        val spoofedByPubkey = ChatMessage(
            sender = "Alice",
            content = "hello",
            timestamp = Date(1000L),
            senderPeerID = null,
            senderNostrPubkey = "deadbeefcafebabe" + "0".repeat(48)
        )
        assertFalse(spoofedByPubkey.isFromSelf("Alice", myPeerId))

        val genuineOwn = ChatMessage(
            sender = "DifferentNick",
            content = "hi",
            timestamp = Date(1000L),
            senderPeerID = "1111222233334444"
        )
        assertTrue(genuineOwn.isFromSelf("Alice", myPeerId))

        val genuineCaseInsensitive = genuineOwn.copy(senderPeerID = "1111222233334444".uppercase())
        assertTrue(genuineCaseInsensitive.isFromSelf("Alice", myPeerId))

        val legacyOwn = ChatMessage(
            sender = "Alice",
            content = "hi",
            timestamp = Date(1000L),
            senderPeerID = null,
            senderNostrPubkey = null
        )
        assertTrue(legacyOwn.isFromSelf("Alice", myPeerId))
    }
}
