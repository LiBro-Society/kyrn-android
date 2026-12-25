package app.kyrn.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64
import java.util.Random

private const val SEED = 0x7A3B1DL
private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
private const val PLAIN = "{\"kind\":13}"

private object PqWrapMalformedFixture {
    val recipient = EphemeralEventSigner.fromKeyBytes(ByteArray(32) { (it + 1).toByte() })
    val wrapper = EphemeralEventSigner.fromKeyBytes(ByteArray(32) { (it + 33).toByte() })
    val otherSigner = EphemeralEventSigner.fromKeyBytes(ByteArray(32) { (it + 65).toByte() })
    val sk = PqKeys.privateKeyFromSeed64(ByteArray(PqKeys.SEED_BYTES) { (it * 5 + 1).toByte() })
    val otherSk = PqKeys.privateKeyFromSeed64(ByteArray(PqKeys.SEED_BYTES) { (it * 11 + 7).toByte() })
    val ek = PqKeys.parsePublicKey(sk.publicKey)!!
    val good: String = PqWrap.encrypt(PLAIN, wrapper, recipient.pubkeyHex, ek)
}

private fun between(rnd: Random, lo: Int, hi: Int): Int = lo + rnd.nextInt(hi - lo)

private fun randomChars(rnd: Random, alphabet: String, n: Int): String =
    String(CharArray(n) { alphabet[rnd.nextInt(alphabet.length)] })

private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

private fun wrapBytes(data: ByteArray): String = PqWrap.PREFIX + b64(data)

private fun validBytes(size: Int, seed: Int): ByteArray {
    val d = ByteArray(size) { (it * 13 + seed).toByte() }
    if (size > PqWrap.KEM_CT_BYTES) d[PqWrap.KEM_CT_BYTES] = 2
    return d
}

private fun tryOpen(content: String?): String? =
    PqWrap.decrypt(content, PqWrapMalformedFixture.wrapper.pubkeyHex, PqWrapMalformedFixture.recipient, PqWrapMalformedFixture.sk)

private fun mutateOnce(rnd: Random, s: String): String =
    when (rnd.nextInt(5)) {
        0 -> {
            val chars = s.toCharArray()
            repeat(between(rnd, 1, 4)) { chars[rnd.nextInt(chars.size)] = B64[rnd.nextInt(B64.length)] }
            String(chars)
        }
        1 -> s.substring(0, rnd.nextInt(s.length))
        2 -> s + randomChars(rnd, B64, between(rnd, 1, 9))
        3 -> {
            val i = rnd.nextInt(s.length)
            s.substring(0, i) + s.substring(i + 1)
        }
        else -> {
            val i = rnd.nextInt(s.length + 1)
            s.substring(0, i) + randomChars(rnd, B64, 1) + s.substring(i)
        }
    }

private fun dirtyPadding(body: String): String {
    val pads = body.length - body.trimEnd('=').length
    val pos = body.length - pads - 1
    val mask = if (pads == 1) 0x03 else 0x0F
    val idx = B64.indexOf(body[pos])
    val low = if ((idx and mask) == 1) 2 else 1
    val changed = (idx and mask.inv()) or low
    return body.substring(0, pos) + B64[changed] + body.substring(pos + 1)
}

class PqWrapMalformedInputTest {
    @Test
    fun roundTrip() {
        assertEquals(PLAIN, tryOpen(PqWrapMalformedFixture.good))
    }

    @Test
    fun mutated() {
        val rnd = Random(SEED)
        val good = PqWrapMalformedFixture.good
        repeat(1500) {
            val m = mutateOnce(rnd, good)
            if (m != good) assertNull(tryOpen(m))
        }
    }

    @Test
    fun byteFlips() {
        val rnd = Random(SEED + 1)
        val raw = Base64.getDecoder().decode(PqWrapMalformedFixture.good.substring(PqWrap.PREFIX.length))
        repeat(800) {
            val copy = raw.copyOf()
            repeat(between(rnd, 1, 4)) {
                val i = rnd.nextInt(copy.size)
                copy[i] = (copy[i].toInt() xor (1 shl rnd.nextInt(8))).toByte()
            }
            if (!copy.contentEquals(raw)) assertNull(tryOpen(wrapBytes(copy)))
        }
    }

    @Test
    fun truncated() {
        val good = PqWrapMalformedFixture.good
        val lengths = (0 until good.length step 37).toMutableList()
        lengths += good.length - 1
        lengths += good.length - 4
        for (n in lengths) {
            val s = good.substring(0, n)
            assertNull(PqWrap.parse(s))
            assertNull(tryOpen(s))
        }
        assertNull(PqWrap.parse(PqWrap.PREFIX + "A".repeat(PqWrap.MAX_CONTENT_CHARS)))
        val tooBig = ByteArray(PqWrap.MAX_DECODED_BYTES + 3) { (it * 7).toByte() }
        assertNull(PqWrap.parse(wrapBytes(tooBig)))
        assertNull(PqWrap.parse(PqWrap.PREFIX + "A".repeat(2_000_000)))
    }

    @Test
    fun emptyPrefix() {
        val body = PqWrapMalformedFixture.good.substring(PqWrap.PREFIX.length)
        val cases = listOf<String?>(
            null, "", "pq1:", "PQ1:" + body, "pq2:" + body, " pq1:" + body,
            "pq1: " + body, body, "v2:" + body
        )
        for (c in cases) {
            assertNull(PqWrap.parse(c))
            assertNull(tryOpen(c))
        }
    }

    @Test
    fun badBase64() {
        val rnd = Random(SEED + 2)
        val body = PqWrapMalformedFixture.good.substring(PqWrap.PREFIX.length)
        val junk = "-_ =\n\t*."
        repeat(300) {
            val i = rnd.nextInt(body.length + 1)
            val c = junk[rnd.nextInt(junk.length)]
            assertNull(PqWrap.parse(PqWrap.PREFIX + body.substring(0, i) + c + body.substring(i)))
        }
        assertNull(PqWrap.parse(PqWrap.PREFIX + body.substring(0, body.length - 1)))
        assertNull(PqWrap.parse(PqWrap.PREFIX + body + "A"))
        if (body.endsWith("=")) assertNull(PqWrap.parse(PqWrap.PREFIX + dirtyPadding(body)))
        val n = PqWrap.MIN_DECODED_BYTES + ((1 - PqWrap.MIN_DECODED_BYTES % 3) + 3) % 3
        val canon = wrapBytes(validBytes(n, 5))
        assertNotNull(PqWrap.parse(canon))
        assertNull(PqWrap.parse(PqWrap.PREFIX + dirtyPadding(canon.substring(PqWrap.PREFIX.length))))
    }

    @Test
    fun wrongLength() {
        val sizes = listOf(
            PqWrap.KEM_CT_BYTES - 1,
            PqWrap.KEM_CT_BYTES,
            PqWrap.KEM_CT_BYTES + 98,
            PqWrap.MIN_DECODED_BYTES - 1
        )
        for (size in sizes) {
            assertNull(PqWrap.parse(wrapBytes(validBytes(size, 3))))
        }
        val base = validBytes(PqWrap.MIN_DECODED_BYTES, 3)
        base[PqWrap.KEM_CT_BYTES] = 2
        assertNotNull(PqWrap.parse(wrapBytes(base)))
        assertNull(tryOpen(wrapBytes(base)))
        for (v in listOf(1, 3)) {
            base[PqWrap.KEM_CT_BYTES] = v.toByte()
            assertNull(PqWrap.parse(wrapBytes(base)))
        }
    }

    @Test
    fun garbage() {
        val rnd = Random(SEED + 3)
        repeat(500) {
            val data = ByteArray(rnd.nextInt(4001)).also { rnd.nextBytes(it) }
            if (data.size > PqWrap.KEM_CT_BYTES && rnd.nextBoolean()) data[PqWrap.KEM_CT_BYTES] = 2
            assertNull(tryOpen(wrapBytes(data)))
        }
    }

    @Test
    fun wrongKeys() {
        val good = PqWrapMalformedFixture.good
        val w = PqWrapMalformedFixture.wrapper.pubkeyHex
        val r = PqWrapMalformedFixture.recipient
        val sk = PqWrapMalformedFixture.sk
        assertNull(PqWrap.decrypt(good, PqWrapMalformedFixture.otherSigner.pubkeyHex, r, sk))
        assertNull(PqWrap.decrypt(good, w, PqWrapMalformedFixture.otherSigner, sk))
        assertNull(PqWrap.decrypt(good, w, r, PqWrapMalformedFixture.otherSk))
        assertNull(PqWrap.decrypt(good, "zz", r, sk))
        assertNull(PqWrap.decrypt(good, null, r, sk))
        assertNull(PqWrap.decrypt(good, w.uppercase(), r, sk))
    }
}
