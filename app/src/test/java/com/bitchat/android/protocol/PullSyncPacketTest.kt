package com.bitchat.android.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PullSyncPacketTest {

    @Test
    fun `golden vectors for 0xB0 inventory 0xB1 want 0xB2 envelope and 0xB3 ack match wire bytes`() {
        val idA = ByteArray(32) { 0x11 }
        val idB = ByteArray(32) { 0x22 }
        val inv = PullSyncPacket.IdList(listOf(idA, idB))

        // TLV 0x01, len 0x0040 (64 bytes), 32x 0x11, 32x 0x22
        val expectedInv = byteArrayOf(0x01, 0x00, 0x40) + idA + idB
        val encodedInv = inv.encode(allowEmpty = true)!!
        assertArrayEquals(expectedInv, encodedInv)
        assertEquals(inv, PullSyncPacket.decodeIdList(encodedInv + byteArrayOf(0x7F, 0x00, 0x01, 0x99.toByte()), allowEmpty = true))

        // Empty inventory allowed; empty want/ack rejected.
        val empty = PullSyncPacket.IdList(emptyList())
        assertNotNull(empty.encode(allowEmpty = true))
        assertEquals(empty, PullSyncPacket.decodeIdList(empty.encode(allowEmpty = true)!!, allowEmpty = true))
        assertNull(empty.encode(allowEmpty = false))
        assertNull(PullSyncPacket.decodeIdList(empty.encode(allowEmpty = true)!!, allowEmpty = false))

        // 0xB2 envelope transfer
        val envBytes = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte())
        val transfer = PullSyncPacket.EnvelopeTransfer(idA, envBytes)
        val expectedTransfer = byteArrayOf(0x01, 0x00, 0x20) + idA + byteArrayOf(0x02, 0x00, 0x03) + envBytes
        val encodedTransfer = transfer.encode()!!
        assertArrayEquals(expectedTransfer, encodedTransfer)
        assertEquals(transfer, PullSyncPacket.decodeEnvelopeTransfer(encodedTransfer))

        // Reject bad digest lengths and oversized ID counts.
        assertNull(PullSyncPacket.IdList(listOf(ByteArray(31))).encode())
        val tooMany = PullSyncPacket.IdList((0..PullSyncPacket.MAX_IDS).map { ByteArray(32) { it.toByte() } })
        assertNull(tooMany.encode())

        // Packet payload limits align for 0xB0..0xB3.
        assertEquals(8 * 1024, PacketPayloadLimits.maxPayloadBytes(MessageType.PULL_INVENTORY.value))
        assertEquals(8 * 1024, PacketPayloadLimits.maxPayloadBytes(MessageType.PULL_WANT.value))
        assertEquals(64 * 1024, PacketPayloadLimits.maxPayloadBytes(MessageType.PULL_ENVELOPE.value))
        assertEquals(8 * 1024, PacketPayloadLimits.maxPayloadBytes(MessageType.PULL_ACK.value))
    }
}
