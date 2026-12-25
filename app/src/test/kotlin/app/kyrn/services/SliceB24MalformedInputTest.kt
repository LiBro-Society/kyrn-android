package app.kyrn.services

import app.kyrn.model.ChatMessage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException
import java.util.Date
import java.util.Random

class SliceB24MalformedInputTest {
    companion object {
        private const val FUZZ_SEED = 0x4B59524E_B204L
    }

    @Test
    fun buildRowAad_lengthPrefixed_neverCollidesAcrossFieldBoundaries() {
        val aad1 = ChatStore.buildRowAad("a\u0000b", "c", "d")
        val aad2 = ChatStore.buildRowAad("a", "b\u0000c", "d")
        assertFalse("Length-prefixed AAD must not collide on NUL bytes", aad1.contentEquals(aad2))

        val aad3 = ChatStore.buildRowAad("owner", "conv|1", "msg")
        val aad4 = ChatStore.buildRowAad("owner", "conv", "1|msg")
        assertFalse("Length-prefixed AAD must not collide on pipe delimiters", aad3.contentEquals(aad4))

        val rng = Random(FUZZ_SEED)
        repeat(200) {
            val s = buildString(12) { repeat(12) { append(rng.nextInt(128).toChar()) } }
            val i = 1 + rng.nextInt(5)
            val j = i + 1 + rng.nextInt(5)
            val a = ChatStore.buildRowAad(s.substring(0, i), s.substring(i, j), s.substring(j))
            val b = ChatStore.buildRowAad(s.substring(0, i + 1), s.substring(i + 1, j), s.substring(j))
            if (i + 1 < j) {
                assertFalse("Distinct field splits must produce distinct AAD bytes", a.contentEquals(b))
            }
        }
    }

    @Test
    fun tinkChatCipher_fixedSeedCiphertextAndAadTamper_alwaysRejects() {
        val rng = Random(FUZZ_SEED)
        val cipher = InMemoryChatStoreCipher()
        val aad = ChatStore.buildRowAad("ownerA", "conv1", "msg1")
        val plaintext = "sensitive private message".toByteArray(Charsets.UTF_8)
        val ct = cipher.encrypt(plaintext, aad)
        assertArrayEquals(plaintext, cipher.decrypt(ct, aad))

        repeat(100) { idx ->
            val badCt = if (idx % 3 == 0) {
                ct.copyOf(rng.nextInt(ct.size))
            } else {
                ct.copyOf().also { copy ->
                    val pos = rng.nextInt(copy.size)
                    copy[pos] = (copy[pos].toInt() xor (1 shl rng.nextInt(8))).toByte()
                }
            }
            var rejected = false
            try {
                cipher.decrypt(badCt, aad)
            } catch (_: GeneralSecurityException) {
                rejected = true
            }
            assertTrue("Tampered/truncated ciphertext ($idx) must fail AEAD verification", rejected)
        }

        val wrongAads = listOf(
            ChatStore.buildRowAad("ownerB", "conv1", "msg1"),
            ChatStore.buildRowAad("ownerA", "conv2", "msg1"),
            ChatStore.buildRowAad("ownerA", "conv1", "msg2")
        )
        wrongAads.forEach { badAad ->
            var rejected = false
            try {
                cipher.decrypt(ct, badAad)
            } catch (_: GeneralSecurityException) {
                rejected = true
            }
            assertTrue("Mismatched AAD must fail AEAD verification", rejected)
        }
    }

    @Test
    fun chatStoreDeserializeMessage_fixedSeedMalformedJson_returnsNullCleanly() {
        val rng = Random(FUZZ_SEED)
        val valid = ChatMessage(
            id = "m-1",
            sender = "alice",
            content = "hello",
            timestamp = Date(1_750_000_000_000L),
            isPrivate = true
        )
        val validBytes = ChatStore.serializeMessage(valid)
        val roundTripped = ChatStore.deserializeMessage(validBytes)
        assertNotNull(roundTripped)
        assertEquals(valid.id, roundTripped?.id)
        assertEquals(valid.content, roundTripped?.content)

        for (cut in 0 until validBytes.size) {
            assertNull("Truncated message JSON ($cut) must return null", ChatStore.deserializeMessage(validBytes.copyOf(cut)))
        }

        repeat(250) {
            val bytes = ByteArray(rng.nextInt(256)).also { rng.nextBytes(it) }
            assertNull(ChatStore.deserializeMessage(bytes))
        }
    }

    @Test
    fun contactVerificationTlvAndIdentityParsers_fixedSeedMalformedInput_failClosed() {
        val rng = Random(FUZZ_SEED)
        val validNoiseHex = "ab".repeat(32)
        val validNonce = ByteArray(16) { it.toByte() }
        val validChallenge = ContactVerification.buildVerifyChallenge(validNoiseHex, validNonce)
        val parsed = ContactVerification.parseVerifyChallenge(validChallenge)
        assertNotNull(parsed)
        assertEquals(validNoiseHex, parsed?.first)
        assertArrayEquals(validNonce, parsed?.second)

        for (cut in 0 until validChallenge.size) {
            assertNull(ContactVerification.parseVerifyChallenge(validChallenge.copyOf(cut)))
        }

        assertNull(ContactVerification.parseVerifyChallenge(validChallenge + byteArrayOf(0x00)))

        repeat(300) {
            val data = ByteArray(rng.nextInt(256)).also { rng.nextBytes(it) }
            ContactVerification.parseVerifyChallenge(data)
            ContactVerification.parseVerifyResponse(data)
        }

        repeat(200) {
            val s = buildString(rng.nextInt(96)) {
                repeat(capacity()) { append((rng.nextInt(95) + 32).toChar()) }
            }
            ContactStore.nostrPubkeyHex(s)
            ContactStore.bytesFromHex(s)
            ContactStore.fingerprintFromContactConversationId(s)
        }
    }
}
