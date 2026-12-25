package app.kyrn.nostr

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest

class Nip44V2VectorsTest {
    private val vectorFileSha256 = "32ab28a6f2d9fff5aeb314add7ad54b06dfa8e0e0ccc9de7a620dc5178e8fd18"

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    private fun loadV2(): JsonObject {
        val bytes = javaClass.classLoader!!.getResourceAsStream("nip44/nip44.vectors.json")!!.use { it.readBytes() }
        assertEquals("vector file sha256", vectorFileSha256, sha256Hex(bytes))
        val root = JsonParser.parseString(String(bytes, Charsets.UTF_8)).asJsonObject
        return root.getAsJsonObject("v2")
    }

    private fun conversationKey(secHex: String, pubHex: String): ByteArray {
        val sec = secHex.hexToByteArray()
        val sharedX = NostrKeyCrypto.nip44SharedX(sec, pubHex.hexToByteArray())
        return try {
            Nip44V2.conversationKey(sharedX)
        } finally {
            sec.fill(0)
            sharedX.fill(0)
        }
    }

    private fun expectThrows(expected: Class<*>, message: String, block: () -> Any?) {
        var thrown: Throwable? = null
        try {
            block()
        } catch (t: Throwable) {
            thrown = t
        }
        if (thrown == null) fail("$message: nothing thrown, expected ${expected.simpleName}")
        assertEquals(message, expected, thrown!!.javaClass)
    }

    @Test
    fun valid_get_conversation_key() {
        val entries = loadV2().getAsJsonObject("valid").getAsJsonArray("get_conversation_key")
        var count = 0
        for (i in 0 until entries.size()) {
            val e = entries.get(i).asJsonObject
            val ck = conversationKey(e.get("sec1").asString, e.get("pub2").asString)
            assertEquals("valid.get_conversation_key[$i]", e.get("conversation_key").asString, ck.toHexString())
            count++
        }
        assertEquals(entries.size(), count)
        assertTrue(count > 0)
    }

    @Test
    fun valid_get_message_keys() {
        val group = loadV2().getAsJsonObject("valid").getAsJsonObject("get_message_keys")
        val conversationKey = group.get("conversation_key").asString.hexToByteArray()
        val keys = group.getAsJsonArray("keys")
        var count = 0
        for (i in 0 until keys.size()) {
            val e = keys.get(i).asJsonObject
            val mk = Nip44V2.messageKeys(conversationKey, e.get("nonce").asString.hexToByteArray())
            assertEquals("valid.get_message_keys[$i] chacha_key", e.get("chacha_key").asString, mk.chachaKey.toHexString())
            assertEquals("valid.get_message_keys[$i] chacha_nonce", e.get("chacha_nonce").asString, mk.chachaNonce.toHexString())
            assertEquals("valid.get_message_keys[$i] hmac_key", e.get("hmac_key").asString, mk.hmacKey.toHexString())
            count++
        }
        assertEquals(keys.size(), count)
        assertTrue(count > 0)
    }

    @Test
    fun valid_calc_padded_len() {
        val entries = loadV2().getAsJsonObject("valid").getAsJsonArray("calc_padded_len")
        var count = 0
        for (i in 0 until entries.size()) {
            val pair = entries.get(i).asJsonArray
            val len = pair.get(0).asInt
            val padded = pair.get(1).asInt
            assertEquals("valid.calc_padded_len[$i] len=$len", padded, Nip44V2.calcPaddedLen(len))
            count++
        }
        assertEquals(entries.size(), count)
        assertTrue(count > 0)
    }

    @Test
    fun valid_encrypt_decrypt() {
        val entries = loadV2().getAsJsonObject("valid").getAsJsonArray("encrypt_decrypt")
        var count = 0
        for (i in 0 until entries.size()) {
            val e = entries.get(i).asJsonObject
            val sec1 = e.get("sec1").asString.hexToByteArray()
            val sec2 = e.get("sec2").asString.hexToByteArray()
            val pub1 = NostrKeyCrypto.derivePublicKeyBytes(sec1).toHexString()
            val pub2 = NostrKeyCrypto.derivePublicKeyBytes(sec2).toHexString()
            val expectedCk = e.get("conversation_key").asString

            val ck12 = conversationKey(e.get("sec1").asString, pub2)
            val ck21 = conversationKey(e.get("sec2").asString, pub1)
            assertEquals("valid.encrypt_decrypt[$i] conversation key sec1->pub2", expectedCk, ck12.toHexString())
            assertEquals("valid.encrypt_decrypt[$i] conversation key sec2->pub1", expectedCk, ck21.toHexString())

            val plaintext = e.get("plaintext").asString
            val nonce = e.get("nonce").asString.hexToByteArray()
            val payload = e.get("payload").asString
            assertEquals("valid.encrypt_decrypt[$i] payload", payload, Nip44V2.encrypt(plaintext, ck12, nonce))
            assertEquals("valid.encrypt_decrypt[$i] decrypt", plaintext, Nip44V2.decrypt(payload, ck12))
            count++
        }
        assertEquals(entries.size(), count)
        assertTrue(count > 0)
    }

    @Test
    fun valid_encrypt_decrypt_long_msg() {
        val entries = loadV2().getAsJsonObject("valid").getAsJsonArray("encrypt_decrypt_long_msg")
        var count = 0
        for (i in 0 until entries.size()) {
            val e = entries.get(i).asJsonObject
            val conversationKey = e.get("conversation_key").asString.hexToByteArray()
            val nonce = e.get("nonce").asString.hexToByteArray()
            val plaintext = e.get("pattern").asString.repeat(e.get("repeat").asInt)
            assertEquals(
                "valid.encrypt_decrypt_long_msg[$i] plaintext sha256",
                e.get("plaintext_sha256").asString,
                sha256Hex(plaintext.toByteArray(Charsets.UTF_8))
            )
            val payload = Nip44V2.encrypt(plaintext, conversationKey, nonce)
            assertEquals(
                "valid.encrypt_decrypt_long_msg[$i] payload sha256",
                e.get("payload_sha256").asString,
                sha256Hex(payload.toByteArray(Charsets.UTF_8))
            )
            assertEquals("valid.encrypt_decrypt_long_msg[$i] decrypt", plaintext, Nip44V2.decrypt(payload, conversationKey))
            count++
        }
        assertEquals(entries.size(), count)
        assertTrue(count > 0)
    }

    @Test
    fun invalid_encrypt_msg_lengths() {
        val lengths = loadV2().getAsJsonObject("invalid").getAsJsonArray("encrypt_msg_lengths")
        val key = ByteArray(32) { 1.toByte() }
        val nonce = ByteArray(32) { 2.toByte() }
        var count = 0
        for (i in 0 until lengths.size()) {
            val n = lengths.get(i).asInt
            val plaintext = "a".repeat(n)
            expectThrows(Nip44V2.Nip44Exception::class.java, "invalid.encrypt_msg_lengths[$i] n=$n") {
                Nip44V2.encrypt(plaintext, key, nonce)
            }
            count++
        }
        assertEquals(lengths.size(), count)
        assertTrue(count > 0)
    }

    @Test
    fun invalid_get_conversation_key() {
        val entries = loadV2().getAsJsonObject("invalid").getAsJsonArray("get_conversation_key")
        var count = 0
        for (i in 0 until entries.size()) {
            val e = entries.get(i).asJsonObject
            val note = e.get("note")?.asString ?: "no note"
            expectThrows(IllegalArgumentException::class.java, "invalid.get_conversation_key[$i] ($note)") {
                conversationKey(e.get("sec1").asString, e.get("pub2").asString)
            }
            count++
        }
        assertEquals(entries.size(), count)
        assertTrue(count > 0)
    }

    @Test
    fun invalid_decrypt() {
        val entries = loadV2().getAsJsonObject("invalid").getAsJsonArray("decrypt")
        var count = 0
        for (i in 0 until entries.size()) {
            val e = entries.get(i).asJsonObject
            val conversationKey = e.get("conversation_key").asString.hexToByteArray()
            val payload = e.get("payload").asString
            val note = e.get("note")?.asString ?: "no note"
            expectThrows(Nip44V2.Nip44Exception::class.java, "invalid.decrypt[$i] ($note)") {
                Nip44V2.decrypt(payload, conversationKey)
            }
            count++
        }
        assertEquals(entries.size(), count)
        assertTrue(count > 0)
    }
}
