package com.bitchat.android.board

import com.bitchat.android.model.RequestSyncPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.PacketPayloadLimits
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Optional REQUEST_SYNC `types` TLV (0x04) and the "existing bytes unchanged" guarantees. */
class RequestSyncTypesTest {

    private val data = byteArrayOf(0xAB.toByte(), 0xCD.toByte())

    @Test
    fun `request without types encodes exactly as before`() {
        // Hand-written pre-change encoding: P=4, M=1, data=ab cd
        val before = hexBytes("01000104" + "02000400000001" + "030002abcd")
        assertArrayEquals(before, RequestSyncPacket(p = 4, m = 1, data = data).encode())
        assertArrayEquals(before, RequestSyncPacket(p = 4, m = 1, data = data, types = null).encode())
    }

    @Test
    fun `board request appends types TLV 00 01 after the three old TLVs`() {
        val bytes = RequestSyncPacket(p = 4, m = 1, data = data, types = RequestSyncPacket.TYPE_BOARD).encode()
        assertEquals("01000104" + "02000400000001" + "030002abcd" + "040002" + "0001", BoardStore.hex(bytes))
    }

    @Test
    fun `types round trip and single-byte flags are trimmed`() {
        val one = RequestSyncPacket(4, 1, data, types = 0x03L).encode()
        assertEquals("040001" + "03", BoardStore.hex(one).takeLast(8))
        val decoded = RequestSyncPacket.decode(one)!!
        assertEquals(0x03L, decoded.types)
        assertFalse(decoded.wantsBoard)
        assertTrue(decoded.wantsNormalSet)

        val board = RequestSyncPacket.decode(
            RequestSyncPacket(4, 1, data, types = RequestSyncPacket.TYPE_BOARD).encode()
        )!!
        assertTrue(board.wantsBoard)
        assertTrue(board.isBoardOnly)
        assertFalse(board.wantsNormalSet)

        val mixed = RequestSyncPacket.decode(
            RequestSyncPacket(4, 1, data, types = RequestSyncPacket.TYPE_BOARD or 0x02L).encode()
        )!!
        assertTrue(mixed.wantsBoard)
        assertFalse(mixed.isBoardOnly)
        assertTrue(mixed.wantsNormalSet)
    }

    @Test
    fun `request without types never asks for board and keeps the normal reply`() {
        val plain = RequestSyncPacket.decode(RequestSyncPacket(4, 1, data).encode())!!
        assertNull(plain.types)
        assertFalse(plain.wantsBoard)
        assertTrue(plain.wantsNormalSet)
    }

    @Test
    fun `types TLV with the GCS fields missing or odd is handled without crashing`() {
        val types = hexBytes("040002" + "0001")
        // GCS fields missing: rejected as before (nothing to answer), never an exception
        assertNull(RequestSyncPacket.decode(types))
        assertNull(RequestSyncPacket.decode(hexBytes("01000104") + types))
        // M = 0 is odd: rejected
        assertNull(RequestSyncPacket.decode(hexBytes("01000104" + "02000400000000" + "030000") + types))
        // oversized filter data is rejected
        val big = hexBytes("01000104" + "02000400000001" + "030401") + ByteArray(1025) + types
        assertNull(RequestSyncPacket.decode(big))
        // empty filter data with types is accepted (this is what a board request with no known posts looks like)
        val empty = RequestSyncPacket.decode(hexBytes("01000104" + "02000400000001" + "030000") + types)
        assertNotNull(empty)
        assertTrue(empty!!.wantsBoard)
        // truncated types TLV at the end: decoder returns null, no exception
        assertNull(RequestSyncPacket.decode(hexBytes("01000104" + "02000400000001" + "030000" + "040002" + "00")))
    }

    @Test
    fun `malformed types length is ignored and the request is answered as before`() {
        // 0 bytes and 9 bytes are not a valid bitfield: treated as absent, so the normal reply stays
        for (bad in listOf("040000", "040009" + "000100000000000000")) {
            val req = RequestSyncPacket.decode(hexBytes("01000104" + "02000400000001" + "030000" + bad))!!
            assertNull(req.types)
            assertFalse(req.wantsBoard)
            assertTrue(req.wantsNormalSet)
        }
    }

    @Test
    fun `types with other bits only or unknown high bits never ask for board`() {
        val high = RequestSyncPacket.decode(hexBytes("01000104" + "02000400000001" + "030000" + "040002" + "00f8"))!!
        assertFalse(high.wantsBoard)
        assertTrue(high.wantsNormalSet)
    }

    @Test
    fun `existing message type values are unchanged and board is 0x23`() {
        val expected = mapOf(
            MessageType.ANNOUNCE to 0x01, MessageType.MESSAGE to 0x02, MessageType.LEAVE to 0x03,
            MessageType.COURIER_ENVELOPE to 0x04, MessageType.NOISE_HANDSHAKE to 0x10,
            MessageType.NOISE_ENCRYPTED to 0x11, MessageType.FRAGMENT to 0x20,
            MessageType.REQUEST_SYNC to 0x21, MessageType.FILE_TRANSFER to 0x22,
            MessageType.PREKEY_BUNDLE to 0x24, MessageType.NOSTR_CARRIER to 0x28,
            MessageType.VOICE_FRAME to 0x29, MessageType.PULL_INVENTORY to 0xB0,
            MessageType.PULL_WANT to 0xB1, MessageType.PULL_ENVELOPE to 0xB2,
            MessageType.PULL_ACK to 0xB3, MessageType.KASPA_PAYMENT_HANDOFF to 0xB6,
            MessageType.KASPA_PAYMENT_RESULT to 0xB7, MessageType.NEARBY_FEED_EVENT to 0xB8,
            MessageType.BOARD_POST to 0x23
        )
        for ((type, value) in expected) assertEquals(type.name, value, type.value.toInt())
        assertEquals(expected.size, MessageType.values().size)
        assertEquals(MessageType.BOARD_POST, MessageType.fromValue(0x23u))
    }

    @Test
    fun `board packets keep the 4 KiB payload cap they had as an unknown type`() {
        assertEquals(4 * 1024, PacketPayloadLimits.maxPayloadBytes(0x23u))
    }
}
