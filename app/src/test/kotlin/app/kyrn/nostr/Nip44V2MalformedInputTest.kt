package app.kyrn.nostr

import org.junit.Test
import org.junit.Assert.*
import java.util.Base64
import kotlin.random.Random

private const val B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
private const val MUTATION_CHARS = B64_ALPHABET + "=-_#!. \n"
private const val SEED = 0x5EED44

class Nip44V2MalformedInputTest {
    private val key = ByteArray(32) { (it * 7 + 3).toByte() }
    private val texts = listOf("a", "hello nip44", "0123456789".repeat(30), "abcdefghij".repeat(500))
    private val payloads: List<String> = texts.mapIndexed { i, text ->
        Nip44V2.encrypt(text, key, ByteArray(32) { ((it + 1) * (i + 3)).toByte() })
    }

    private fun randomChars(rnd: Random, n: Int): String =
        String(CharArray(n) { B64_ALPHABET[rnd.nextInt(B64_ALPHABET.length)] })

    private fun assertRejected(payload: String, conversationKey: ByteArray, label: String) {
        val failure: Throwable? = try {
            Nip44V2.decrypt(payload, conversationKey)
            null
        } catch (e: Throwable) {
            e
        }
        val thrown = failure
            ?: throw AssertionError("[$label] accepted a payload of length ${payload.length}")
        assertEquals(
            "[$label] payload length ${payload.length} threw ${thrown.javaClass.name}: ${thrown.message}",
            Nip44V2.Nip44Exception::class.java,
            thrown.javaClass
        )
    }

    @Test
    fun t0_valid_payloads_round_trip() {
        payloads.forEachIndexed { i, p ->
            assertEquals(texts[i], Nip44V2.decrypt(p, key))
        }
    }

    @Test
    fun t1_character_mutations() {
        val rnd = Random(SEED)
        var done = 0
        while (done < 1500) {
            val base = payloads[done % payloads.size]
            val chars = base.toCharArray()
            repeat(rnd.nextInt(1, 4)) {
                chars[rnd.nextInt(chars.size)] = MUTATION_CHARS[rnd.nextInt(MUTATION_CHARS.length)]
            }
            val mutated = String(chars)
            if (mutated == base) continue
            assertRejected(mutated, key, "char-mutation $done")
            done++
        }
    }

    @Test
    fun t2_truncations() {
        val rnd = Random(SEED)
        payloads.forEachIndexed { i, p ->
            val lengths: List<Int> = if (p.length <= 400) {
                (0 until p.length).toList()
            } else {
                List(400) { rnd.nextInt(p.length) }
            }
            for (len in lengths) {
                assertRejected(p.substring(0, len), key, "prefix $i/$len")
            }
            repeat(50) {
                val from = rnd.nextInt(1, p.length - 1)
                val to = rnd.nextInt(from + 1, p.length)
                assertRejected(p.substring(0, from) + p.substring(to), key, "slice $i $from..$to")
            }
        }
    }

    @Test
    fun t3_extensions() {
        val rnd = Random(SEED)
        payloads.forEachIndexed { i, p ->
            repeat(20) {
                assertRejected(p + randomChars(rnd, rnd.nextInt(1, 9)), key, "append-chars $i")
            }
            repeat(5) {
                assertRejected(p + "=".repeat(rnd.nextInt(1, 4)), key, "append-equals $i")
            }
            repeat(5) {
                assertRejected(p + "AAAA".repeat(rnd.nextInt(1, 4)), key, "append-blocks $i")
            }
            repeat(10) {
                assertRejected(randomChars(rnd, rnd.nextInt(1, 9)) + p, key, "prepend-chars $i")
            }
            repeat(5) {
                assertRejected("AAAA".repeat(rnd.nextInt(1, 4)) + p, key, "prepend-blocks $i")
            }
        }
    }

    @Test
    fun t4_byte_level_bit_flips() {
        val rnd = Random(SEED)
        val decoded = payloads.map { Base64.getDecoder().decode(it) }
        var done = 0
        while (done < 1500) {
            val original = decoded[done % decoded.size]
            val bytes = original.copyOf()
            repeat(rnd.nextInt(1, 5)) {
                val pos = rnd.nextInt(bytes.size)
                bytes[pos] = (bytes[pos].toInt() xor (1 shl rnd.nextInt(8))).toByte()
            }
            if (bytes.contentEquals(original)) continue
            assertRejected(Base64.getEncoder().encodeToString(bytes), key, "bit-flip $done")
            done++
        }
    }

    @Test
    fun t5_wrong_version_byte() {
        val versions = intArrayOf(0, 1, 3, 4, 127, 128, 255)
        payloads.forEachIndexed { i, p ->
            val bytes = Base64.getDecoder().decode(p)
            for (v in versions) {
                val copy = bytes.copyOf()
                copy[0] = v.toByte()
                assertRejected(Base64.getEncoder().encodeToString(copy), key, "version $v payload $i")
            }
            assertRejected("#" + p, key, "hash prefix $i")
        }
    }

    @Test
    fun t6_empty_and_size_bounds() {
        val rnd = Random(SEED)
        val fixed = listOf(
            "" to "empty",
            " " to "single space",
            "#" to "hash only",
            "A".repeat(131) to "131 chars",
            "A".repeat(132) to "132 chars",
            Base64.getEncoder().encodeToString(rnd.nextBytes(98)) to "98 decoded bytes",
            Base64.getEncoder().encodeToString(rnd.nextBytes(65604)) to "65604 decoded bytes",
            "A".repeat(Nip44V2.MAX_PAYLOAD_CHARS + 4) to "max payload chars plus four",
            "A".repeat(1_000_000) to "one million chars"
        )
        for ((s, label) in fixed) {
            assertRejected(s, key, label)
        }
        repeat(500) {
            val len = rnd.nextInt(0, 601)
            assertRejected(randomChars(rnd, len), key, "random length $len")
        }
        repeat(300) {
            val bytes = rnd.nextBytes(rnd.nextInt(99, 2001))
            bytes[0] = 2
            assertRejected(Base64.getEncoder().encodeToString(bytes), key, "valid version, random body")
        }
    }

    @Test
    fun t7_wrong_keys() {
        val rnd = Random(SEED)
        payloads.forEachIndexed { i, p ->
            repeat(200) {
                assertRejected(p, rnd.nextBytes(32), "random key payload $i")
            }
        }
        for (size in intArrayOf(0, 31, 33)) {
            assertRejected(payloads[1], ByteArray(size), "key size $size")
        }
    }

    @Test
    fun t8_lone_surrogate_text() {
        val nonce = ByteArray(32) { 9 }
        for (text in listOf("\uD800", "a\uDC00b")) {
            val payload: String? = try {
                Nip44V2.encrypt(text, key, nonce)
            } catch (e: Nip44V2.Nip44Exception) {
                null
            }
            if (payload != null) {
                assertNotEquals(text, Nip44V2.decrypt(payload, key))
            }
        }
    }
}
