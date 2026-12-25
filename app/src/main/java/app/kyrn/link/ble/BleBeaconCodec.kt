package app.kyrn.link.ble

import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.ScanFilter
import android.os.ParcelUuid
import app.kyrn.nostr.toHexString
import java.util.UUID

class BeaconPayload(
    val psm: Int,
    beaconId: ByteArray,
    val adVersion: UByte = BleBeaconCodec.AD_VERSION,
    val reservedFlags: UByte = BleBeaconCodec.RESERVED_FLAGS
) {
    private val _beaconId: ByteArray

    init {
        require(adVersion == BleBeaconCodec.AD_VERSION) { "Unsupported beacon ad_ver" }
        require(reservedFlags == BleBeaconCodec.RESERVED_FLAGS) { "reserved_flags must be 0x00" }
        require(psm in BleBeaconCodec.MIN_LE_PSM..BleBeaconCodec.MAX_LE_PSM) {
            "L2CAP PSM out of valid dynamic range"
        }
        require(beaconId.size == BleBeaconCodec.BEACON_ID_BYTES) {
            "beacon_id must be ${BleBeaconCodec.BEACON_ID_BYTES} bytes"
        }
        _beaconId = beaconId.copyOf()
    }

    val beaconId: ByteArray
        get() = _beaconId.copyOf()

    val beaconIdHex: String = _beaconId.toHexString()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BeaconPayload) return false
        return psm == other.psm &&
            adVersion == other.adVersion &&
            reservedFlags == other.reservedFlags &&
            _beaconId.contentEquals(other._beaconId)
    }

    override fun hashCode(): Int {
        var h = psm
        h = 31 * h + adVersion.hashCode()
        h = 31 * h + reservedFlags.hashCode()
        h = 31 * h + _beaconId.contentHashCode()
        return h
    }

    override fun toString(): String = "BeaconPayload(adVer=$adVersion, psmValid=true)"
}

object BleBeaconCodec {
    val SERVICE_UUID: UUID = UUID.fromString("FBFBF912-1154-4E7C-A54C-FB48B893A131")
    internal val SERVICE_UUID_LE_BYTES: ByteArray = uuidToBytesLE(SERVICE_UUID)

    const val MAX_LEGACY_AD_BYTES = 31
    const val MAX_COMBINED_SCAN_RECORD_BYTES = 62
    const val PRIMARY_AD_BYTES = 21
    const val SCAN_RESPONSE_BYTES = 30

    const val AD_TYPE_FLAGS: UByte = 0x01u
    const val AD_TYPE_COMPLETE_UUID_128: UByte = 0x07u
    const val AD_TYPE_SHORT_LOCAL_NAME: UByte = 0x08u
    const val AD_TYPE_COMPLETE_LOCAL_NAME: UByte = 0x09u
    const val AD_TYPE_TX_POWER: UByte = 0x0Au
    const val AD_TYPE_SERVICE_DATA_128: UByte = 0x21u

    const val AD_FLAGS_LE_GENERAL_NO_BR_EDR: Byte = 0x06

    const val AD_VERSION: UByte = 0x01u
    const val RESERVED_FLAGS: UByte = 0x00u

    const val UUID_BYTES = 16
    const val BEACON_ID_BYTES = 8
    const val SERVICE_DATA_PAYLOAD_BYTES = 12
    const val MIN_LE_PSM = 0x0080
    const val MAX_LE_PSM = 0x00FF

    fun encodeServiceDataPayload(psm: Int, beaconId: ByteArray): ByteArray {
        require(psm in MIN_LE_PSM..MAX_LE_PSM) { "L2CAP PSM must be in 0x0080..0x00FF" }
        require(beaconId.size == BEACON_ID_BYTES) { "beacon_id must be 8 bytes" }
        val out = ByteArray(SERVICE_DATA_PAYLOAD_BYTES)
        out[0] = AD_VERSION.toByte()
        out[1] = RESERVED_FLAGS.toByte()
        out[2] = ((psm ushr 8) and 0xFF).toByte()
        out[3] = (psm and 0xFF).toByte()
        System.arraycopy(beaconId, 0, out, 4, BEACON_ID_BYTES)
        return out
    }

    fun decodeServiceDataPayload(bytes: ByteArray?): BeaconPayload? {
        if (bytes == null || bytes.size != SERVICE_DATA_PAYLOAD_BYTES) return null
        val adVer = bytes[0].toUByte()
        if (adVer != AD_VERSION) return null
        val reservedFlags = bytes[1].toUByte()
        if (reservedFlags != RESERVED_FLAGS) return null
        val psm = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
        if (psm !in MIN_LE_PSM..MAX_LE_PSM) return null
        val beaconId = bytes.copyOfRange(4, SERVICE_DATA_PAYLOAD_BYTES)
        return BeaconPayload(psm = psm, beaconId = beaconId, adVersion = adVer, reservedFlags = reservedFlags)
    }

    fun encodePrimaryAdvPacket(): ByteArray {
        val out = ByteArray(PRIMARY_AD_BYTES)
        out[0] = 0x02
        out[1] = AD_TYPE_FLAGS.toByte()
        out[2] = AD_FLAGS_LE_GENERAL_NO_BR_EDR
        out[3] = 0x11
        out[4] = AD_TYPE_COMPLETE_UUID_128.toByte()
        System.arraycopy(SERVICE_UUID_LE_BYTES, 0, out, 5, UUID_BYTES)
        return out
    }

    fun encodeScanResponsePacket(psm: Int, beaconId: ByteArray): ByteArray {
        val payload = encodeServiceDataPayload(psm, beaconId)
        val out = ByteArray(SCAN_RESPONSE_BYTES)
        out[0] = 0x1D
        out[1] = AD_TYPE_SERVICE_DATA_128.toByte()
        System.arraycopy(SERVICE_UUID_LE_BYTES, 0, out, 2, UUID_BYTES)
        System.arraycopy(payload, 0, out, 18, SERVICE_DATA_PAYLOAD_BYTES)
        return out
    }

    fun validatePrimaryAdvPacket(raw: ByteArray?): Boolean {
        if (raw == null || raw.isEmpty() || raw.size > MAX_LEGACY_AD_BYTES) return false
        var pos = 0
        var sawServiceUuid = false
        var sawZeroPadding = false
        while (pos < raw.size) {
            val len = raw[pos].toInt() and 0xFF
            if (len == 0) {
                sawZeroPadding = true
                pos++
                continue
            }
            if (sawZeroPadding) return false
            if (pos + 1 + len > raw.size) return false
            val adType = raw[pos + 1].toUByte()
            if (adType == AD_TYPE_SHORT_LOCAL_NAME ||
                adType == AD_TYPE_COMPLETE_LOCAL_NAME ||
                adType == AD_TYPE_TX_POWER
            ) {
                return false
            }
            if (adType == AD_TYPE_COMPLETE_UUID_128) {
                val dataLen = len - 1
                if (dataLen == 0 || dataLen % UUID_BYTES != 0) return false
                var off = pos + 2
                while (off < pos + 1 + len) {
                    if (matchesServiceUuidLE(raw, off)) {
                        sawServiceUuid = true
                    }
                    off += UUID_BYTES
                }
            }
            pos += 1 + len
        }
        return sawServiceUuid
    }

    fun parseScanResponseStrict(raw: ByteArray?): BeaconPayload? {
        if (raw == null || raw.isEmpty() || raw.size > MAX_LEGACY_AD_BYTES) return null
        return parseTlvRecord(raw, maxLen = MAX_LEGACY_AD_BYTES, forbidNameAndTx = true)
    }

    fun parseScanRecord(raw: ByteArray?): BeaconPayload? {
        if (raw == null || raw.isEmpty() || raw.size > MAX_COMBINED_SCAN_RECORD_BYTES) return null
        return parseTlvRecord(raw, maxLen = MAX_COMBINED_SCAN_RECORD_BYTES, forbidNameAndTx = false)
    }

    private fun parseTlvRecord(raw: ByteArray, maxLen: Int, forbidNameAndTx: Boolean): BeaconPayload? {
        if (raw.size > maxLen) return null
        var pos = 0
        var sawZeroPadding = false
        var found: BeaconPayload? = null
        while (pos < raw.size) {
            val len = raw[pos].toInt() and 0xFF
            if (len == 0) {
                sawZeroPadding = true
                pos++
                continue
            }
            if (sawZeroPadding) return null
            if (pos + 1 + len > raw.size) return null
            val adType = raw[pos + 1].toUByte()
            if (forbidNameAndTx && (
                    adType == AD_TYPE_SHORT_LOCAL_NAME ||
                        adType == AD_TYPE_COMPLETE_LOCAL_NAME ||
                        adType == AD_TYPE_TX_POWER
                    )
            ) {
                return null
            }
            if (adType == AD_TYPE_SERVICE_DATA_128) {
                val dataLen = len - 1
                if (dataLen < UUID_BYTES) return null
                if (matchesServiceUuidLE(raw, pos + 2)) {
                    if (found != null) return null
                    val payloadLen = dataLen - UUID_BYTES
                    if (payloadLen != SERVICE_DATA_PAYLOAD_BYTES) return null
                    val payloadBytes = raw.copyOfRange(pos + 2 + UUID_BYTES, pos + 2 + UUID_BYTES + payloadLen)
                    found = decodeServiceDataPayload(payloadBytes) ?: return null
                }
            }
            pos += 1 + len
        }
        return found
    }

    fun compareBeaconIds(a: ByteArray, b: ByteArray): Int {
        require(a.size == BEACON_ID_BYTES && b.size == BEACON_ID_BYTES) {
            "beacon_id must be $BEACON_ID_BYTES bytes"
        }
        for (i in 0 until BEACON_ID_BYTES) {
            val av = a[i].toInt() and 0xFF
            val bv = b[i].toInt() and 0xFF
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }

    fun buildPrimaryAdvertiseData(): AdvertiseData = AdvertiseData.Builder()
        .setIncludeDeviceName(false)
        .setIncludeTxPowerLevel(false)
        .addServiceUuid(ParcelUuid(SERVICE_UUID))
        .build()

    fun buildScanResponseAdvertiseData(psm: Int, beaconId: ByteArray): AdvertiseData =
        AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceData(ParcelUuid(SERVICE_UUID), encodeServiceDataPayload(psm, beaconId))
            .build()

    fun buildScanFilter(): ScanFilter = ScanFilter.Builder()
        .setServiceUuid(ParcelUuid(SERVICE_UUID))
        .build()

    internal fun uuidToBytesLE(uuid: UUID): ByteArray {
        val out = ByteArray(UUID_BYTES)
        val msb = uuid.mostSignificantBits
        val lsb = uuid.leastSignificantBits
        for (i in 0 until 8) {
            out[i] = ((lsb ushr (i * 8)) and 0xFFL).toByte()
        }
        for (i in 0 until 8) {
            out[8 + i] = ((msb ushr (i * 8)) and 0xFFL).toByte()
        }
        return out
    }

    private fun matchesServiceUuidLE(buf: ByteArray, offset: Int): Boolean {
        for (i in 0 until UUID_BYTES) {
            if (buf[offset + i] != SERVICE_UUID_LE_BYTES[i]) return false
        }
        return true
    }
}
