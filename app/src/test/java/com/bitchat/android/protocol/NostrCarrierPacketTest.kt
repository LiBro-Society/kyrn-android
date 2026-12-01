package com.bitchat.android.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NostrCarrierPacketTest {

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    @Test
    fun `legacy bitchat 0x01 golden vector matches iOS wire layout byte for byte`() {
        val geohash = "u4pruydqqvj"
        val eventJson = """{"id":"aa"}""".toByteArray(Charsets.UTF_8)
        val packet = NostrCarrierPacket.forLegacyChannel(
            direction = NostrCarrierPacket.Direction.TO_GATEWAY,
            geohash = geohash,
            eventJson = eventJson
        )
        assertNotNull(packet)

        val expectedBytes = hexToBytes(
            "01000101" + // TLV 0x01 len 1 val 0x01 (TO_GATEWAY)
                "02000B753470727579647171766a" + // TLV 0x02 len 11 val "u4pruydqqvj"
                "03000B7b226964223a226161227d" // TLV 0x03 len 11 val {"id":"aa"}
        )

        assertArrayEquals(expectedBytes, packet!!.encode())
        val decoded = NostrCarrierPacket.decode(expectedBytes)
        assertEquals(packet, decoded)
    }

    @Test
    fun `all legacy directions 0x01 through 0x04 roundtrip cleanly`() {
        val directions = listOf(
            NostrCarrierPacket.Direction.TO_GATEWAY,
            NostrCarrierPacket.Direction.FROM_GATEWAY,
            NostrCarrierPacket.Direction.TO_BRIDGE,
            NostrCarrierPacket.Direction.FROM_BRIDGE
        )
        for (dir in directions) {
            val pkt = NostrCarrierPacket.forLegacyChannel(dir, "9q8yy", """{"kind":20000}""".toByteArray())!!
            val encoded = pkt.encode()!!
            assertEquals(pkt, NostrCarrierPacket.decode(encoded))
        }
    }

    @Test
    fun `account uplink golden vector uses direction 0x10 and optional geohash`() {
        val json = """{"id":"bb","kind":1}""".toByteArray(Charsets.UTF_8)
        val pkt = NostrCarrierPacket.forEvent(
            direction = NostrCarrierPacket.Direction.ACCOUNT_UPLINK,
            eventJson = json
        )!!
        val expected = hexToBytes(
            "01000110" + // TLV 0x01 len 1 val 0x10 (ACCOUNT_UPLINK)
                "0300147b226964223a226262222c226b696e64223a317d" // TLV 0x03 len 20
        )
        assertArrayEquals(expected, pkt.encode())
        assertEquals(pkt, NostrCarrierPacket.decode(expected))
    }

    @Test
    fun `uplink ack and feed pull request roundtrip cleanly`() {
        val idHex = "0123456789abcdef".repeat(4)
        val ack = NostrCarrierPacket.forUplinkAck(idHex, accepted = true, detail = "ok")!!
        val ackBytes = ack.encode()!!
        assertEquals(ack, NostrCarrierPacket.decode(ackBytes))

        val authors = listOf("a".repeat(64), "b".repeat(64))
        val pull = NostrCarrierPacket.forFeedPullRequest(authors, sinceSeconds = 1_700_000_000L, limit = 50)!!
        val pullBytes = pull.encode()!!
        assertEquals(pull, NostrCarrierPacket.decode(pullBytes))

        val dm = NostrCarrierPacket.forEvent(
            direction = NostrCarrierPacket.Direction.ACCOUNT_DOWNLINK_DM,
            eventJson = """{"kind":1059}""".toByteArray()
        )!!
        assertEquals(dm, NostrCarrierPacket.decode(dm.encode()!!))

        val feedResp = NostrCarrierPacket.forEvent(
            direction = NostrCarrierPacket.Direction.FEED_PULL_RESPONSE,
            eventJson = """{"kind":1}""".toByteArray()
        )!!
        assertEquals(feedResp, NostrCarrierPacket.decode(feedResp.encode()!!))

        val dmReq = NostrCarrierPacket.forDmDownlinkRequest()
        val dmReqBytes = dmReq.encode()!!
        assertArrayEquals(hexToBytes("01000115"), dmReqBytes)
        assertEquals(dmReq, NostrCarrierPacket.decode(dmReqBytes))
    }

    @Test
    fun `unknown TLV types are skipped for forward compatibility`() {
        val base = NostrCarrierPacket.forLegacyChannel(
            direction = NostrCarrierPacket.Direction.FROM_GATEWAY,
            geohash = "dr5reg",
            eventJson = """{"id":"cc"}""".toByteArray()
        )!!
        val raw = base.encode()!!
        // Append unknown TLV type 0x7F of length 3: [0x7F, 0x00, 0x03, 0xDE, 0xAD, 0xBE]
        val withUnknown = raw + byteArrayOf(0x7F, 0x00, 0x03, 0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte())
        assertEquals(base, NostrCarrierPacket.decode(withUnknown))
    }

    @Test
    fun `16 KiB event JSON cap and malformed payloads fail closed`() {
        val atCap = ByteArray(NostrCarrierPacket.MAX_EVENT_JSON_BYTES) { 'a'.code.toByte() }
        assertNotNull(NostrCarrierPacket.forEvent(NostrCarrierPacket.Direction.ACCOUNT_UPLINK, atCap)?.encode())

        val overCap = ByteArray(NostrCarrierPacket.MAX_EVENT_JSON_BYTES + 1) { 'a'.code.toByte() }
        assertNull(NostrCarrierPacket.forEvent(NostrCarrierPacket.Direction.ACCOUNT_UPLINK, overCap))

        // Over-cap on wire also rejected on decode
        val overCapWire = byteArrayOf(0x01, 0x00, 0x01, 0x10, 0x03, 0x40, 0x01) + overCap
        assertNull(NostrCarrierPacket.decode(overCapWire))

        // Unknown direction 0x05 rejected
        val badDir = hexToBytes("01000105" + "02000461626364" + "0300027b7d")
        assertNull(NostrCarrierPacket.decode(badDir))

        // Truncated TLV rejected
        assertNull(NostrCarrierPacket.decode(byteArrayOf(0x01, 0x00, 0x01, 0x10, 0x03, 0x00, 0x05, 0x7B)))

        // Invalid UTF-8 in event_json rejected
        val invalidUtf8 = byteArrayOf(0x01, 0x00, 0x01, 0x10, 0x03, 0x00, 0x02, 0xFF.toByte(), 0xFE.toByte())
        assertNull(NostrCarrierPacket.decode(invalidUtf8))

        // Legacy direction without geohash rejected
        val legacyMissingGh = byteArrayOf(0x01, 0x00, 0x01, 0x01, 0x03, 0x00, 0x02, 0x7B, 0x7D)
        assertNull(NostrCarrierPacket.decode(legacyMissingGh))

        // Over 50 feed authors rejected
        val fiftyOne = (1..51).map { "%064x".format(it) }
        assertNull(NostrCarrierPacket.forFeedPullRequest(fiftyOne, 0L, 50))
    }

    @Test
    fun `packet wraps in BitchatPacket type 0x28 cleanly`() {
        val carrier = NostrCarrierPacket.forEvent(
            direction = NostrCarrierPacket.Direction.ACCOUNT_UPLINK,
            eventJson = """{"id":"dd","kind":1}""".toByteArray()
        )!!
        val payload = carrier.encode()!!
        val pkt = BitchatPacket(
            version = 1u,
            type = MessageType.NOSTR_CARRIER.value,
            senderID = ByteArray(8) { 0x11 },
            recipientID = ByteArray(8) { 0x22 },
            timestamp = 1_700_000_000_000UL,
            payload = payload,
            ttl = 7u
        )
        val wire = pkt.toBinaryData(padding = false)!!
        val decodedPkt = BitchatPacket.fromBinaryData(wire)!!
        assertEquals(0x28u.toUByte(), decodedPkt.type)
        assertEquals(carrier, NostrCarrierPacket.decode(decodedPkt.payload))
    }
}
