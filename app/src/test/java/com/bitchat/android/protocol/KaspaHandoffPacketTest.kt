package com.bitchat.android.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure Kotlin wire-format and golden-vector tests for [KaspaHandoffPacket] (`0xB6` / `0xB7`).
 * Compiled by both `:app` and `:wear`.
 */
class KaspaHandoffPacketTest {

    private val txIdHex = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"

    private fun hex(s: String): ByteArray =
        s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun `golden vector for 0xB6 handoff matches wire bytes`() {
        val rawJson = """{"version":0}""".toByteArray(Charsets.UTF_8)
        val expectedHex =
            "01" +
                txIdHex +
                "000d" +
                "7b2276657273696f6e223a307d"

        val packet = KaspaHandoffPacket.Handoff(txId = txIdHex.uppercase(), rawTxJson = rawJson)
        val encoded = packet.encode()
        assertNotNull(encoded)
        assertArrayEquals(hex(expectedHex), encoded)

        val decoded = KaspaHandoffPacket.decodeHandoff(encoded!!)
        assertNotNull(decoded)
        assertEquals(txIdHex, decoded!!.txId)
        assertArrayEquals(rawJson, decoded.rawTxJson)
        assertEquals(KaspaHandoffPacket.VERSION, decoded.version)
    }

    @Test
    fun `golden vectors for 0xB7 accepted and rejected results match wire bytes`() {
        val acceptedHex = "01${txIdHex}0100026f6b"
        val rejectedHex = "01${txIdHex}000000"

        val acceptedPkt = KaspaHandoffPacket.Result(txId = txIdHex, accepted = true, detail = "ok")
        val acceptedEncoded = acceptedPkt.encode()
        assertArrayEquals(hex(acceptedHex), acceptedEncoded)

        val decodedAccepted = KaspaHandoffPacket.decodeResult(acceptedEncoded!!)!!
        assertEquals(txIdHex, decodedAccepted.txId)
        assertTrue(decodedAccepted.accepted)
        assertEquals("ok", decodedAccepted.detail)

        val rejectedPkt = KaspaHandoffPacket.Result(txId = txIdHex, accepted = false, detail = null)
        val rejectedEncoded = rejectedPkt.encode()
        assertArrayEquals(hex(rejectedHex), rejectedEncoded)

        val decodedRejected = KaspaHandoffPacket.decodeResult(rejectedEncoded!!)!!
        assertEquals(txIdHex, decodedRejected.txId)
        assertFalse(decodedRejected.accepted)
        assertNull(decodedRejected.detail)
    }

    @Test
    fun `handoff decode fails closed on bad version, trailing byte, empty or oversize json, and bad utf8`() {
        val valid = KaspaHandoffPacket.Handoff(txIdHex, """{"a":1}""".toByteArray()).encode()!!

        // Wrong version
        val badVer = valid.copyOf().apply { this[0] = 0x02 }
        assertNull(KaspaHandoffPacket.decodeHandoff(badVer))

        // Trailing garbage byte
        assertNull(KaspaHandoffPacket.decodeHandoff(valid + byteArrayOf(0x00)))

        // Truncated
        assertNull(KaspaHandoffPacket.decodeHandoff(valid.copyOf(valid.size - 1)))

        // Zero-length rawTxJson header
        val emptyLen = hex("01${txIdHex}0000")
        assertNull(KaspaHandoffPacket.decodeHandoff(emptyLen))
        assertNull(KaspaHandoffPacket.Handoff(txIdHex, ByteArray(0)).encode())

        // Oversized (> 32 KiB) rawTxJson
        val oversizedBytes = ByteArray(KaspaHandoffPacket.MAX_RAW_TX_BYTES + 1) { 'a'.code.toByte() }
        assertNull(KaspaHandoffPacket.Handoff(txIdHex, oversizedBytes).encode())
        val oversizedWire = ByteArray(35 + oversizedBytes.size).also { out ->
            out[0] = 1
            hex(txIdHex).copyInto(out, 1)
            out[33] = ((oversizedBytes.size ushr 8) and 0xFF).toByte()
            out[34] = (oversizedBytes.size and 0xFF).toByte()
            oversizedBytes.copyInto(out, 35)
        }
        assertNull(KaspaHandoffPacket.decodeHandoff(oversizedWire))

        // At exact 32 KiB boundary succeeds
        val atCap = ByteArray(KaspaHandoffPacket.MAX_RAW_TX_BYTES) { 'a'.code.toByte() }
        val atCapEncoded = KaspaHandoffPacket.Handoff(txIdHex, atCap).encode()!!
        assertEquals(atCap.size, KaspaHandoffPacket.decodeHandoff(atCapEncoded)!!.rawTxJson.size)

        // Malformed UTF-8 bytes fail closed
        val badUtf8 = byteArrayOf(0xC3.toByte(), 0x28, 0x7D)
        val badUtf8Wire = ByteArray(35 + badUtf8.size).also { out ->
            out[0] = 1
            hex(txIdHex).copyInto(out, 1)
            out[33] = 0
            out[34] = badUtf8.size.toByte()
            badUtf8.copyInto(out, 35)
        }
        assertNull(KaspaHandoffPacket.decodeHandoff(badUtf8Wire))
    }

    @Test
    fun `result decode fails closed on invalid boolean, version, trailing byte, bad utf8, or oversize detail`() {
        val valid = KaspaHandoffPacket.Result(txIdHex, accepted = true, detail = "sent").encode()!!

        // Invalid boolean flag byte (0x02)
        val badBool = valid.copyOf().apply { this[33] = 0x02 }
        assertNull(KaspaHandoffPacket.decodeResult(badBool))

        // Wrong version
        val badVer = valid.copyOf().apply { this[0] = 0x09 }
        assertNull(KaspaHandoffPacket.decodeResult(badVer))

        // Trailing byte
        assertNull(KaspaHandoffPacket.decodeResult(valid + byteArrayOf(0x01)))

        // Oversized detail (> 256 B)
        val tooLongDetail = "x".repeat(KaspaHandoffPacket.MAX_DETAIL_BYTES + 1)
        assertNull(KaspaHandoffPacket.Result(txIdHex, accepted = false, detail = tooLongDetail).encode())

        // Invalid UTF-8 in detail
        val badUtf8Wire = hex("01${txIdHex}000002fffe")
        assertNull(KaspaHandoffPacket.decodeResult(badUtf8Wire))

        // Invalid txId rejected on encode
        assertNull(KaspaHandoffPacket.Handoff("not-hex", "{}".toByteArray()).encode())
        assertNull(KaspaHandoffPacket.Result("1234", accepted = true).encode())
    }

    @Test
    fun `golden vector and round-trip for 0xB7 v2 result with witness receipts`() {
        val receiptsJson = """[{"version":1}]"""
        val receiptsHex = receiptsJson.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
        val expectedHex = "02${txIdHex}0100026f6b000f$receiptsHex"

        val pkt = KaspaHandoffPacket.Result(
            txId = txIdHex.uppercase(),
            accepted = true,
            detail = "ok",
            witnessReceiptsJson = receiptsJson
        )
        assertEquals(KaspaHandoffPacket.VERSION_V2, pkt.version)
        val encoded = pkt.encode()
        assertNotNull(encoded)
        assertArrayEquals(hex(expectedHex), encoded)

        val decoded = KaspaHandoffPacket.decodeResult(encoded!!)
        assertNotNull(decoded)
        assertEquals(KaspaHandoffPacket.VERSION_V2, decoded!!.version)
        assertEquals(txIdHex, decoded.txId)
        assertTrue(decoded.accepted)
        assertEquals("ok", decoded.detail)
        assertEquals(receiptsJson, decoded.witnessReceiptsJson)

        // Explicit v2 with empty receipts (len 0) decodes with witnessReceiptsJson = null.
        val v2NoReceiptsWire = hex("02${txIdHex}0100000000")
        val decodedEmpty = KaspaHandoffPacket.decodeResult(v2NoReceiptsWire)!!
        assertEquals(KaspaHandoffPacket.VERSION_V2, decodedEmpty.version)
        assertTrue(decodedEmpty.accepted)
        assertNull(decodedEmpty.detail)
        assertNull(decodedEmpty.witnessReceiptsJson)

        // Exact 4096-byte witnessReceiptsJson boundary round-trips cleanly.
        val atCapReceipts = "[" + "a".repeat(KaspaHandoffPacket.MAX_WITNESS_RECEIPTS_BYTES - 2) + "]"
        val atCapEncoded = KaspaHandoffPacket.Result(
            txId = txIdHex,
            accepted = true,
            detail = null,
            witnessReceiptsJson = atCapReceipts
        ).encode()
        assertNotNull(atCapEncoded)
        assertEquals(atCapReceipts, KaspaHandoffPacket.decodeResult(atCapEncoded!!)!!.witnessReceiptsJson)
    }

    @Test
    fun `0xB7 v2 result fails closed on oversize, malformed utf8, blank, trailing, truncated, or rejected with receipts`() {
        val validV2 = KaspaHandoffPacket.Result(
            txId = txIdHex,
            accepted = true,
            detail = "ok",
            witnessReceiptsJson = "[{}]"
        ).encode()!!

        // Trailing byte rejected.
        assertNull(KaspaHandoffPacket.decodeResult(validV2 + byteArrayOf(0x00)))

        // Truncated receipts payload rejected.
        assertNull(KaspaHandoffPacket.decodeResult(validV2.copyOf(validV2.size - 1)))

        // Truncated before 2-byte receiptsLen header rejected.
        assertNull(KaspaHandoffPacket.decodeResult(hex("02${txIdHex}010000")))
        assertNull(KaspaHandoffPacket.decodeResult(hex("02${txIdHex}01000000")))

        // Oversized (> 4096 bytes) rejected on encode and decode.
        val tooBig = "[" + "a".repeat(KaspaHandoffPacket.MAX_WITNESS_RECEIPTS_BYTES) + "]"
        assertNull(
            KaspaHandoffPacket.Result(txIdHex, accepted = true, witnessReceiptsJson = tooBig).encode()
        )
        val tooBigBytes = tooBig.toByteArray(Charsets.UTF_8)
        val tooBigWire = ByteArray(38 + tooBigBytes.size).also { out ->
            out[0] = KaspaHandoffPacket.VERSION_V2.toByte()
            hex(txIdHex).copyInto(out, 1)
            out[33] = 1
            out[34] = 0
            out[35] = 0
            out[36] = ((tooBigBytes.size ushr 8) and 0xFF).toByte()
            out[37] = (tooBigBytes.size and 0xFF).toByte()
            tooBigBytes.copyInto(out, 38)
        }
        assertNull(KaspaHandoffPacket.decodeResult(tooBigWire))

        // Invalid UTF-8 inside receipts rejected.
        val badUtf8ReceiptsWire = hex("02${txIdHex}0100000002fffe")
        assertNull(KaspaHandoffPacket.decodeResult(badUtf8ReceiptsWire))

        // Blank-only non-empty receipts rejected on encode and decode.
        assertNull(KaspaHandoffPacket.Result(txIdHex, accepted = true, witnessReceiptsJson = "   ").encode())
        val blankReceiptsWire = hex("02${txIdHex}01000000022020")
        assertNull(KaspaHandoffPacket.decodeResult(blankReceiptsWire))

        // accepted = false with receipts rejected on encode and decode.
        assertNull(KaspaHandoffPacket.Result(txIdHex, accepted = false, detail = "err", witnessReceiptsJson = "[{}]").encode())
        val rejectedWithReceiptsWire = validV2.copyOf().apply { this[33] = 0x00 }
        assertNull(KaspaHandoffPacket.decodeResult(rejectedWithReceiptsWire))

        // Explicit v1 with receipts rejected on encode.
        assertNull(
            KaspaHandoffPacket.Result(
                txId = txIdHex,
                accepted = true,
                detail = null,
                witnessReceiptsJson = "[{}]",
                version = KaspaHandoffPacket.VERSION
            ).encode()
        )
    }
}
