package app.kyrn.link.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleBeaconCodecTest {
    @Test
    fun enforcesLegacyByteBudgetsAndZeroMetadata() {
        val beaconId = byteArrayOf(0x01, 0x23, 0x45, 0x67, 0x89.toByte(), 0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte())
        val primary = BleBeaconCodec.encodePrimaryAdvPacket()
        val scanResp = BleBeaconCodec.encodeScanResponsePacket(0x00C2, beaconId)

        assertEquals(21, primary.size)
        assertTrue(primary.size <= BleBeaconCodec.MAX_LEGACY_AD_BYTES)
        assertEquals(30, scanResp.size)
        assertTrue(scanResp.size <= BleBeaconCodec.MAX_LEGACY_AD_BYTES)

        assertTrue(BleBeaconCodec.validatePrimaryAdvPacket(primary))
        val parsed = BleBeaconCodec.parseScanResponseStrict(scanResp)
        assertNotNull(parsed)
        assertEquals(0x00C2, parsed!!.psm)
        assertArrayEquals(beaconId, parsed.beaconId)
        assertEquals(BleBeaconCodec.AD_VERSION, parsed.adVersion)
        assertEquals(0x00u.toUByte(), parsed.reservedFlags)

        val combined = primary + scanResp
        val parsedCombined = BleBeaconCodec.parseScanRecord(combined)
        assertEquals(parsed, parsedCombined)
    }

    @Test
    fun rejectsMalformedAdVersionFlagsPsmAndNameOrTx() {
        val beaconId = ByteArray(8) { it.toByte() }
        val goodPayload = BleBeaconCodec.encodeServiceDataPayload(0x0080, beaconId)
        assertNotNull(BleBeaconCodec.decodeServiceDataPayload(goodPayload))

        assertNull(BleBeaconCodec.decodeServiceDataPayload(goodPayload.copyOf().apply { this[0] = 0x02 }))
        assertNull(BleBeaconCodec.decodeServiceDataPayload(goodPayload.copyOf().apply { this[1] = 0x01 }))
        assertNull(BleBeaconCodec.decodeServiceDataPayload(goodPayload.copyOf().apply { this[2] = 0x00; this[3] = 0x7F }))
        assertNull(BleBeaconCodec.decodeServiceDataPayload(goodPayload.copyOf().apply { this[2] = 0x01; this[3] = 0x00 }))

        val nameAd = byteArrayOf(0x05, 0x09, 'K'.code.toByte(), 'Y'.code.toByte(), 'R'.code.toByte(), 'N'.code.toByte())
        assertFalse(BleBeaconCodec.validatePrimaryAdvPacket(BleBeaconCodec.encodePrimaryAdvPacket() + nameAd))

        val txAd = byteArrayOf(0x02, 0x0A, 0x00)
        assertFalse(BleBeaconCodec.validatePrimaryAdvPacket(BleBeaconCodec.encodePrimaryAdvPacket() + txAd))

        assertNull(BleBeaconCodec.parseScanResponseStrict(ByteArray(32)))

        assertNull(BleBeaconCodec.parseScanRecord(byteArrayOf(0x1D, 0x21, 0x01, 0x02)))

        val sr = BleBeaconCodec.encodeScanResponsePacket(0x0090, beaconId)
        assertNull(BleBeaconCodec.parseScanRecord(sr + sr))
    }

    @Test
    fun comparesBeaconIdsUnsignedLexicographically() {
        val low = byteArrayOf(0x01, 0, 0, 0, 0, 0, 0, 0)
        val high = byteArrayOf(0xFF.toByte(), 0, 0, 0, 0, 0, 0, 0)
        assertTrue(BleBeaconCodec.compareBeaconIds(high, low) > 0)
        assertTrue(BleBeaconCodec.compareBeaconIds(low, high) < 0)
        assertEquals(0, BleBeaconCodec.compareBeaconIds(high, high.copyOf()))
    }
}
