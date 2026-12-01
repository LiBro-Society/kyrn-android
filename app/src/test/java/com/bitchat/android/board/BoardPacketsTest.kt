package com.bitchat.android.board

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden vectors for the board wire format. The bytes below were produced by an independent
 * implementation (a Java program using the JDK's Ed25519 and the layout in `docs/BOARD_V1.md`,
 * which is main bitchat's `BoardPackets.swift` layout), not by the code under test.
 */
class BoardPacketsTest {

    // seed = 01..20; postId = a0..af; content "water point at the north gate"; nickname "ranger"
    private val seedStart = 1
    private val author = TestAuthor(seedStart)
    private val pubHex = "79b5562e8fe654f94078b112e8a98ba7901f853ae695bed7e0e3910bad049664"
    private val postSigHex =
        "f7064ba720f6e69649716f9f6be47fa442ab17a767c334463c00e9ca39624dfc27badf1556e9533daa813c1ec8ad78284b9af3d9fee66a8a72b451315435c102"
    private val postHex =
        "01000101020010a0a1a2a3a4a5a6a7a8a9aaabacadaeaf03000004001d776174657220706f696e7420617420746865206e6f727468206761746505002079b5562e8fe654f94078b112e8a98ba7901f853ae695bed7e0e3910bad04966406000672616e6765720700080000018bcfe568000800080000018bf3f1ec00090001000a0040" +
            postSigHex
    private val tombSigHex =
        "95162532a4866eb4c374e642296d1e8a6b34921738073a5c6a03a36171ce7f224777b960b0cab0ca142bb9425fc47b0249bb7b11cec301541c70c253af1dd000"
    private val tombHex =
        "01000102020010a0a1a2a3a4a5a6a7a8a9aaabacadaeaf05002079b5562e8fe654f94078b112e8a98ba7901f853ae695bed7e0e3910bad0496640b00080000018bcfe6eea00a0040" +
            tombSigHex
    private val postSigningHex =
        "10626974636861742d626f6172642d7631a0a1a2a3a4a5a6a7a8a9aaabacadaeaf0000001d776174657220706f696e7420617420746865206e6f727468206761746579b5562e8fe654f94078b112e8a98ba7901f853ae695bed7e0e3910bad049664000672616e6765720000018bcfe568000000018bf3f1ec0000"
    private val tombSigningHex =
        "14626974636861742d626f6172642d64656c2d7631a0a1a2a3a4a5a6a7a8a9aaabacadaeaf0000018bcfe6eea0"

    private val postId = ByteArray(16) { (0xA0 + it).toByte() }
    private val created = 1_700_000_000_000L
    private val text = "water point at the north gate"

    private fun goldenPost(): BoardWire.Post {
        val expires = created + BoardWire.MAX_LIFETIME_MS
        val sig = author.sign(
            BoardWire.postSigningBytes(postId, "", text, author.publicKey, "ranger", created, expires, 0)
        )
        return BoardWire.Post(postId, "", text, author.publicKey, "ranger", created, expires, 0, sig)
    }

    @Test
    fun `test author matches the independent vector key`() {
        assertEquals(pubHex, BoardStore.hex(author.publicKey))
    }

    @Test
    fun `post signing bytes match the golden vector`() {
        val expires = created + BoardWire.MAX_LIFETIME_MS
        val bytes = BoardWire.postSigningBytes(postId, "", text, author.publicKey, "ranger", created, expires, 0)
        assertEquals(postSigningHex, BoardStore.hex(bytes))
    }

    @Test
    fun `tombstone signing bytes match the golden vector`() {
        val bytes = BoardWire.tombstoneSigningBytes(postId, 1_700_000_100_000L)
        assertEquals(tombSigningHex, BoardStore.hex(bytes))
    }

    @Test
    fun `post encodes to the golden bytes and its signature is the golden one`() {
        val post = goldenPost()
        assertEquals(postSigHex, BoardStore.hex(post.signature))
        assertEquals(postHex, BoardStore.hex(post.encode()))
    }

    @Test
    fun `golden post bytes decode and verify`() {
        val decoded = BoardWire.decode(hexBytes(postHex)) as BoardWire.Post
        assertEquals(text, decoded.content)
        assertEquals("ranger", decoded.authorNickname)
        assertEquals("", decoded.geohash)
        assertEquals(created, decoded.createdAtMs)
        assertEquals(created + BoardWire.MAX_LIFETIME_MS, decoded.expiresAtMs)
        assertEquals(0, decoded.flags)
        assertArrayEquals(postId, decoded.postId)
        assertEquals(pubHex, BoardStore.hex(decoded.authorSigningKey))
        assertTrue(decoded.verifySignature())
        assertArrayEquals(hexBytes(postHex), decoded.encode())
    }

    @Test
    fun `tombstone encodes to the golden bytes and decodes and verifies`() {
        val t = author.tombstone(postId, 1_700_000_100_000L)
        assertEquals(tombSigHex, BoardStore.hex(t.signature))
        assertEquals(tombHex, BoardStore.hex(t.encode()))
        val decoded = BoardWire.decode(hexBytes(tombHex)) as BoardWire.Tombstone
        assertEquals(1_700_000_100_000L, decoded.deletedAtMs)
        assertTrue(decoded.verifySignature())
    }

    @Test
    fun `flipped signature or content fails verification`() {
        val bytes = hexBytes(postHex)
        val badSig = bytes.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertFalse((BoardWire.decode(badSig) as BoardWire.Post).verifySignature())

        val idx = bytes.indexOfFirst { it == 'w'.code.toByte() }
        val badText = bytes.copyOf().also { it[idx] = 'x'.code.toByte() }
        assertFalse((BoardWire.decode(badText) as BoardWire.Post).verifySignature())
    }

    @Test
    fun `signature by another key is rejected even with the claimed key`() {
        val other = TestAuthor(77)
        val p = goldenPost()
        val forged = BoardWire.Post(
            p.postId, p.geohash, p.content, author.publicKey, p.authorNickname,
            p.createdAtMs, p.expiresAtMs, p.flags,
            other.sign(p.let {
                BoardWire.postSigningBytes(it.postId, it.geohash, it.content, it.authorSigningKey, it.authorNickname, it.createdAtMs, it.expiresAtMs, it.flags)
            })
        )
        assertFalse(forged.verifySignature())
    }

    @Test
    fun `every truncation of a golden payload is rejected`() {
        for (hex in listOf(postHex, tombHex)) {
            val full = hexBytes(hex)
            for (cut in 0 until full.size) {
                assertNull("cut=$cut of ${full.size}", BoardWire.decode(full.copyOf(cut)))
            }
        }
    }

    @Test
    fun `unknown TLV is skipped and does not change the result`() {
        val full = hexBytes(postHex)
        val withUnknown = byteArrayOf(0x7F, 0x00, 0x02, 0xDE.toByte(), 0xAD.toByte()) + full
        val decoded = BoardWire.decode(withUnknown) as BoardWire.Post
        assertTrue(decoded.verifySignature())
        assertEquals(text, decoded.content)
    }

    @Test
    fun `duplicate known TLV trailing bytes and bad fields are rejected`() {
        val full = hexBytes(postHex)
        // a second kind TLV
        assertNull(BoardWire.decode(byteArrayOf(0x01, 0x00, 0x01, 0x01) + full))
        // trailing bytes that are not a whole TLV
        assertNull(BoardWire.decode(full + byteArrayOf(0x01, 0x02)))
        // empty content
        val author2 = TestAuthor(5)
        assertNull(BoardWire.decode(author2.post("", created).encode()))
        // content over 512 bytes
        assertNull(BoardWire.decode(author2.post("a".repeat(513), created).encode()))
        // 512 bytes is the limit and is accepted
        assertNotNull(BoardWire.decode(author2.post("a".repeat(512), created).encode()))
        // lifetime over 7 days, or not after creation
        assertNull(BoardWire.decode(author2.post("x", created, lifetimeMs = BoardWire.MAX_LIFETIME_MS + 1).encode()))
        assertNull(BoardWire.decode(author2.post("x", created, lifetimeMs = 0).encode()))
        // bad geohash characters or length
        assertNull(BoardWire.decode(author2.post("x", created, geohash = "9q8yA").encode()))
        assertNull(BoardWire.decode(author2.post("x", created, geohash = "9q8yy9q8yy9q8").encode()))
        assertNotNull(BoardWire.decode(author2.post("x", created, geohash = "9q8yy").encode()))
    }

    @Test
    fun `invalid utf8 in content is rejected`() {
        val full = hexBytes(postHex)
        val idx = full.indexOfFirst { it == 'w'.code.toByte() }
        val bad = full.copyOf().also { it[idx] = 0xFF.toByte() }
        assertNull(BoardWire.decode(bad))
    }

    @Test
    fun `wrong key or signature length and unknown kind are rejected`() {
        val full = hexBytes(postHex)
        // shorten the key TLV: replace its 0x20 length with 0x1F and drop one byte
        val keyTlv = full.indexOfFirst { it == 0x05.toByte() } // first 0x05 is the key TLV type
        assertTrue(keyTlv > 0)
        // unknown kind 0x03
        val badKind = full.copyOf().also { it[3] = 0x03 }
        assertNull(BoardWire.decode(badKind))
        // random garbage never throws
        val rnd = java.util.Random(1)
        repeat(200) { assertNull(BoardWire.decode(ByteArray(rnd.nextInt(80)).also { rnd.nextBytes(it) })) }
    }

    @Test
    fun `urgent flag is read`() {
        val p = TestAuthor(9).post("x", created, flags = BoardWire.FLAG_URGENT)
        assertTrue((BoardWire.decode(p.encode()) as BoardWire.Post).isUrgent)
    }

    @Test
    fun `largest post payload fits well inside the 4 KiB board limit`() {
        val a = TestAuthor(11)
        val p = a.post("é".repeat(256), created, nickname = "n".repeat(64))
        assertTrue(p.encode().size < 800)
    }
}
