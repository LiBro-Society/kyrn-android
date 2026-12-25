package app.kyrn.link.ble

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class BleBeaconFuzzTest {
    @Test
    fun fuzzBleScanRecordAndPrimaryParsers() {
        val rng = Random(0x4B59524E_B303L)
        for (i in 0 until 3_000) {
            val len = when {
                i % 25 == 0 -> 0
                i % 15 == 0 -> rng.nextInt(32, 96)
                else -> rng.nextInt(1, 63)
            }
            val raw = ByteArray(len)
            rng.nextBytes(raw)

            if (i % 4 == 0 && len >= 30) {
                val base = BleBeaconCodec.encodeScanResponsePacket(
                    psm = 0x0080 + rng.nextInt(0, 128),
                    beaconId = ByteArray(8).also { rng.nextBytes(it) }
                )
                val pos = rng.nextInt(base.size)
                base[pos] = (base[pos].toInt() xor rng.nextInt(1, 256)).toByte()
                BleBeaconCodec.parseScanResponseStrict(base)
                BleBeaconCodec.parseScanRecord(base)
            }

            val parsed = BleBeaconCodec.parseScanRecord(raw)
            if (parsed != null) {
                assertTrue(parsed.psm in BleBeaconCodec.MIN_LE_PSM..BleBeaconCodec.MAX_LE_PSM)
                assertTrue(parsed.adVersion == BleBeaconCodec.AD_VERSION)
                assertTrue(parsed.reservedFlags == BleBeaconCodec.RESERVED_FLAGS)
            }
            BleBeaconCodec.parseScanResponseStrict(raw)
            BleBeaconCodec.validatePrimaryAdvPacket(raw)
        }
    }
}
