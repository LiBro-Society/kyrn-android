package app.kyrn.nostr

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

object Bech32Codec {
    const val MAX_INPUT_CHARS = 4096
    const val MIN_INPUT_CHARS = 8
    const val MIN_HRP_LEN = 1
    const val MAX_HRP_LEN = 83
    const val CHECKSUM_LEN = 6

    const val MAX_TLV_ENTRIES = 64
    const val MAX_TLV_VALUE_BYTES = 255
    const val MAX_TLV_TOTAL_BYTES = 2048

    private const val BECH32_CONST = 1
    private const val BECH32M_CONST = 0x2bc830a3
    private const val ENTITY_KEY_BYTES = 32

    private const val ALPHABET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private val GENERATORS = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)

    private val CHAR_TO_VALUE = IntArray(128) { -1 }.apply {
        for (i in ALPHABET.indices) {
            this[ALPHABET[i].code] = i
        }
    }

    data class TlvEntry(val type: Int, val value: ByteArray) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is TlvEntry) return false
            return type == other.type && value.contentEquals(other.value)
        }

        override fun hashCode(): Int = 31 * type + value.contentHashCode()
    }

    data class DecodedNevent(
        val eventId: ByteArray,
        val relays: List<String>,
        val author: ByteArray?,
        val kind: Int?
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DecodedNevent) return false
            return eventId.contentEquals(other.eventId) &&
                relays == other.relays &&
                ((author == null && other.author == null) ||
                    (author != null && other.author != null && author.contentEquals(other.author))) &&
                kind == other.kind
        }

        override fun hashCode(): Int {
            var h = eventId.contentHashCode()
            h = 31 * h + relays.hashCode()
            h = 31 * h + (author?.contentHashCode() ?: 0)
            h = 31 * h + (kind ?: 0)
            return h
        }
    }

    fun encode(hrp: String, data: ByteArray): String = encodeWithConstant(hrp, data, BECH32_CONST)

    fun decode(input: String): Pair<String, ByteArray> = decodeWithConstant(input, BECH32_CONST)

    fun encodeBech32m(hrp: String, data: ByteArray): String = encodeWithConstant(hrp, data, BECH32M_CONST)

    fun decodeBech32m(input: String): Pair<String, ByteArray> = decodeWithConstant(input, BECH32M_CONST)

    fun encodeTlv(entries: List<TlvEntry>): ByteArray {
        require(entries.size <= MAX_TLV_ENTRIES) { "Too many TLV entries: ${entries.size}" }
        var totalBytes = 0
        for (entry in entries) {
            require(entry.type in 0..255) { "Invalid TLV type: ${entry.type}" }
            require(entry.value.size in 0..MAX_TLV_VALUE_BYTES) {
                "TLV value exceeds $MAX_TLV_VALUE_BYTES bytes: ${entry.value.size}"
            }
            totalBytes += 2 + entry.value.size
            require(totalBytes <= MAX_TLV_TOTAL_BYTES) { "TLV payload exceeds $MAX_TLV_TOTAL_BYTES bytes" }
        }
        val out = ByteArrayOutputStream(totalBytes)
        for (entry in entries) {
            out.write(entry.type)
            out.write(entry.value.size)
            out.write(entry.value)
        }
        return out.toByteArray()
    }

    fun decodeTlv(bytes: ByteArray): List<TlvEntry> {
        require(bytes.size <= MAX_TLV_TOTAL_BYTES) { "TLV payload exceeds $MAX_TLV_TOTAL_BYTES bytes" }
        val entries = ArrayList<TlvEntry>()
        var offset = 0
        while (offset < bytes.size) {
            require(entries.size < MAX_TLV_ENTRIES) { "TLV entry count exceeds $MAX_TLV_ENTRIES" }
            require(offset + 2 <= bytes.size) { "Truncated TLV header at offset $offset" }
            val type = bytes[offset].toInt() and 0xFF
            val len = bytes[offset + 1].toInt() and 0xFF
            offset += 2
            require(offset + len <= bytes.size) { "Truncated TLV value at offset $offset" }
            entries.add(TlvEntry(type, bytes.copyOfRange(offset, offset + len)))
            offset += len
        }
        return entries
    }

    fun encodeNpub(pubkeyBytes: ByteArray): String {
        require(pubkeyBytes.size == ENTITY_KEY_BYTES) { "npub requires 32 bytes" }
        return encode("npub", pubkeyBytes)
    }

    fun decodeNpub(bech32: String): ByteArray = decodeFixed32(bech32, "npub")

    fun encodeNsec(privateKeyBytes: ByteArray): String {
        require(privateKeyBytes.size == ENTITY_KEY_BYTES) { "nsec requires 32 bytes" }
        return encode("nsec", privateKeyBytes)
    }

    fun decodeNsec(bech32: String): ByteArray = decodeFixed32(bech32, "nsec")

    fun encodeNote(eventIdBytes: ByteArray): String {
        require(eventIdBytes.size == ENTITY_KEY_BYTES) { "note requires 32 bytes" }
        return encode("note", eventIdBytes)
    }

    fun decodeNote(bech32: String): ByteArray = decodeFixed32(bech32, "note")

    fun encodeNprofile(pubkeyBytes: ByteArray, relays: List<String> = emptyList()): String {
        require(pubkeyBytes.size == ENTITY_KEY_BYTES) { "nprofile pubkey requires 32 bytes" }
        val entries = ArrayList<TlvEntry>(1 + relays.size)
        entries.add(TlvEntry(0, pubkeyBytes))
        for (relay in relays) {
            val encoded = relay.toByteArray(Charsets.UTF_8)
            require(encoded.isNotEmpty() && encoded.size <= MAX_TLV_VALUE_BYTES) {
                "Invalid relay URL length in nprofile"
            }
            entries.add(TlvEntry(1, encoded))
        }
        return encode("nprofile", encodeTlv(entries))
    }

    fun decodeNprofile(bech32: String): Pair<ByteArray, List<String>> {
        val (hrp, payload) = decode(bech32)
        if (hrp != "nprofile") {
            payload.fill(0)
            throw IllegalArgumentException("Expected nprofile HRP, got '$hrp'")
        }
        val entries = decodeTlv(payload)
        var pubkey: ByteArray? = null
        val relays = ArrayList<String>()
        for (entry in entries) {
            when (entry.type) {
                0 -> {
                    require(entry.value.size == ENTITY_KEY_BYTES) { "Invalid nprofile pubkey length" }
                    if (pubkey == null) pubkey = entry.value
                }
                1 -> {
                    if (entry.value.isNotEmpty()) {
                        relays.add(decodeUtf8Strict(entry.value))
                    }
                }
            }
        }
        val key = requireNotNull(pubkey) { "Missing pubkey in nprofile" }
        return key to relays
    }

    fun encodeNevent(
        eventIdBytes: ByteArray,
        relays: List<String> = emptyList(),
        authorBytes: ByteArray? = null,
        kind: Int? = null
    ): String {
        require(eventIdBytes.size == ENTITY_KEY_BYTES) { "nevent id requires 32 bytes" }
        if (authorBytes != null) {
            require(authorBytes.size == ENTITY_KEY_BYTES) { "nevent author requires 32 bytes" }
        }
        val entries = ArrayList<TlvEntry>(3 + relays.size)
        entries.add(TlvEntry(0, eventIdBytes))
        for (relay in relays) {
            val encoded = relay.toByteArray(Charsets.UTF_8)
            require(encoded.isNotEmpty() && encoded.size <= MAX_TLV_VALUE_BYTES) {
                "Invalid relay URL length in nevent"
            }
            entries.add(TlvEntry(1, encoded))
        }
        if (authorBytes != null) {
            entries.add(TlvEntry(2, authorBytes))
        }
        if (kind != null) {
            require(kind in 0..NostrWireModel.MAX_KIND) { "nevent kind out of range: $kind" }
            entries.add(
                TlvEntry(
                    3,
                    byteArrayOf(
                        ((kind ushr 24) and 0xFF).toByte(),
                        ((kind ushr 16) and 0xFF).toByte(),
                        ((kind ushr 8) and 0xFF).toByte(),
                        (kind and 0xFF).toByte()
                    )
                )
            )
        }
        return encode("nevent", encodeTlv(entries))
    }

    fun decodeNevent(bech32: String): DecodedNevent {
        val (hrp, payload) = decode(bech32)
        if (hrp != "nevent") {
            payload.fill(0)
            throw IllegalArgumentException("Expected nevent HRP, got '$hrp'")
        }
        val entries = decodeTlv(payload)
        var eventId: ByteArray? = null
        val relays = ArrayList<String>()
        var author: ByteArray? = null
        var kind: Int? = null
        for (entry in entries) {
            when (entry.type) {
                0 -> {
                    require(entry.value.size == ENTITY_KEY_BYTES) { "Invalid nevent id length" }
                    if (eventId == null) eventId = entry.value
                }
                1 -> {
                    if (entry.value.isNotEmpty()) {
                        relays.add(decodeUtf8Strict(entry.value))
                    }
                }
                2 -> {
                    require(entry.value.size == ENTITY_KEY_BYTES) { "Invalid nevent author length" }
                    if (author == null) author = entry.value
                }
                3 -> {
                    require(entry.value.size == 4) { "Invalid nevent kind length" }
                    if (kind == null) {
                        val decodedKind = ((entry.value[0].toLong() and 0xFFL) shl 24) or
                            ((entry.value[1].toLong() and 0xFFL) shl 16) or
                            ((entry.value[2].toLong() and 0xFFL) shl 8) or
                            (entry.value[3].toLong() and 0xFFL)
                        require(decodedKind in 0L..NostrWireModel.MAX_KIND.toLong()) {
                            "nevent kind out of range: $decodedKind"
                        }
                        kind = decodedKind.toInt()
                    }
                }
            }
        }
        val id = requireNotNull(eventId) { "Missing event id in nevent" }
        return DecodedNevent(eventId = id, relays = relays, author = author, kind = kind)
    }

    private fun decodeFixed32(bech32: String, expectedHrp: String): ByteArray {
        val (hrp, data) = decode(bech32)
        if (hrp != expectedHrp || data.size != ENTITY_KEY_BYTES) {
            data.fill(0)
            throw IllegalArgumentException("Expected 32-byte $expectedHrp entity")
        }
        return data
    }

    private fun encodeWithConstant(hrp: String, data: ByteArray, constant: Int): String {
        val normalizedHrp = validateAndNormalizeHrp(hrp)
        val maxDataChars = MAX_INPUT_CHARS - normalizedHrp.length - 1 - CHECKSUM_LEN
        val maxDataBytes = (maxDataChars * 5) / 8
        require(data.size <= maxDataBytes) { "Input payload too large for Bech32: ${data.size} bytes" }
        val data5 = bytesToFiveBit(data)
        var checksum: IntArray? = null
        var outChars: CharArray? = null
        try {
            val totalLen = normalizedHrp.length + 1 + data5.size + CHECKSUM_LEN
            require(totalLen in MIN_INPUT_CHARS..MAX_INPUT_CHARS) {
                "Encoded Bech32 length out of bounds: $totalLen"
            }
            checksum = computeChecksum(normalizedHrp, data5, constant)
            outChars = CharArray(totalLen)
            for (i in normalizedHrp.indices) {
                outChars[i] = normalizedHrp[i]
            }
            outChars[normalizedHrp.length] = '1'
            var pos = normalizedHrp.length + 1
            for (v in data5) {
                outChars[pos++] = ALPHABET[v]
            }
            for (v in checksum) {
                outChars[pos++] = ALPHABET[v]
            }
            return String(outChars)
        } finally {
            data5.fill(0)
            checksum?.fill(0)
            outChars?.fill('\u0000')
        }
    }

    private fun decodeWithConstant(input: String, expectedConstant: Int): Pair<String, ByteArray> {
        require(input.length in MIN_INPUT_CHARS..MAX_INPUT_CHARS) {
            "Bech32 input length out of bounds: ${input.length}"
        }
        var hasLower = false
        var hasUpper = false
        for (i in input.indices) {
            val code = input[i].code
            require(code in 33..126) { "Invalid Bech32 character at index $i" }
            if (code in 'a'.code..'z'.code) hasLower = true
            if (code in 'A'.code..'Z'.code) hasUpper = true
        }
        require(!(hasLower && hasUpper)) { "Mixed-case Bech32 input is invalid" }

        val sepIndex = input.lastIndexOf('1')
        require(sepIndex in MIN_HRP_LEN..MAX_HRP_LEN) { "Invalid HRP length" }
        val dataLen = input.length - sepIndex - 1
        require(dataLen >= CHECKSUM_LEN) { "Missing Bech32 checksum" }

        val hrpChars = CharArray(sepIndex) { i -> toLowerAscii(input[i]) }
        val hrp = String(hrpChars)
        hrpChars.fill('\u0000')

        val values = IntArray(dataLen)
        var payload5: IntArray? = null
        var resultBytes: ByteArray? = null
        var succeeded = false
        try {
            for (i in 0 until dataLen) {
                val c = toLowerAscii(input[sepIndex + 1 + i])
                val v = if (c.code < CHAR_TO_VALUE.size) CHAR_TO_VALUE[c.code] else -1
                require(v >= 0) { "Invalid Bech32 data character at offset $i" }
                values[i] = v
            }
            require(verifyChecksum(hrp, values, expectedConstant)) { "Invalid Bech32 checksum" }

            payload5 = values.copyOfRange(0, dataLen - CHECKSUM_LEN)
            resultBytes = fiveBitToBytesStrict(payload5)
            succeeded = true
            return hrp to resultBytes
        } finally {
            values.fill(0)
            payload5?.fill(0)
            if (!succeeded) {
                resultBytes?.fill(0)
            }
        }
    }

    private fun validateAndNormalizeHrp(hrp: String): String {
        require(hrp.length in MIN_HRP_LEN..MAX_HRP_LEN) {
            "HRP length must be in $MIN_HRP_LEN..$MAX_HRP_LEN"
        }
        var hasLower = false
        var hasUpper = false
        for (i in hrp.indices) {
            val code = hrp[i].code
            require(code in 33..126) { "Invalid HRP character at index $i" }
            if (code in 'a'.code..'z'.code) hasLower = true
            if (code in 'A'.code..'Z'.code) hasUpper = true
        }
        require(!(hasLower && hasUpper)) { "Mixed-case HRP is invalid" }
        return if (hasUpper) hrp.lowercase() else hrp
    }

    private fun toLowerAscii(c: Char): Char =
        if (c in 'A'..'Z') (c.code + 32).toChar() else c

    private fun bytesToFiveBit(data: ByteArray): IntArray {
        val outLen = (data.size * 8 + 4) / 5
        val out = IntArray(outLen)
        var acc = 0
        var bits = 0
        var pos = 0
        for (b in data) {
            acc = (acc shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out[pos++] = (acc ushr bits) and 0x1F
            }
        }
        if (bits > 0) {
            out[pos++] = (acc shl (5 - bits)) and 0x1F
        }
        return out
    }

    private fun fiveBitToBytesStrict(values: IntArray): ByteArray {
        val outLen = (values.size * 5) / 8
        val out = ByteArray(outLen)
        var acc = 0
        var bits = 0
        var pos = 0
        var succeeded = false
        try {
            for (v in values) {
                require(v in 0..31) { "5-bit value out of range" }
                acc = (acc shl 5) or v
                bits += 5
                while (bits >= 8) {
                    bits -= 8
                    out[pos++] = ((acc ushr bits) and 0xFF).toByte()
                }
            }
            require(bits < 5) { "Excess Bech32 padding bits" }
            require(bits == 0 || (acc and ((1 shl bits) - 1)) == 0) {
                "Non-zero Bech32 padding bits"
            }
            succeeded = true
            return out
        } finally {
            if (!succeeded) {
                out.fill(0)
            }
        }
    }

    private fun computeChecksum(hrp: String, data5: IntArray, constant: Int): IntArray {
        val input = IntArray(hrp.length * 2 + 1 + data5.size + CHECKSUM_LEN)
        try {
            writeExpandedHrp(hrp, input)
            val base = hrp.length * 2 + 1
            for (i in data5.indices) {
                input[base + i] = data5[i]
            }
            val mod = polymod(input) xor constant
            return IntArray(CHECKSUM_LEN) { i -> (mod ushr (5 * (5 - i))) and 0x1F }
        } finally {
            input.fill(0)
        }
    }

    private fun verifyChecksum(hrp: String, values: IntArray, expectedConstant: Int): Boolean {
        val input = IntArray(hrp.length * 2 + 1 + values.size)
        return try {
            writeExpandedHrp(hrp, input)
            val base = hrp.length * 2 + 1
            for (i in values.indices) {
                input[base + i] = values[i]
            }
            polymod(input) == expectedConstant
        } finally {
            input.fill(0)
        }
    }

    private fun writeExpandedHrp(hrp: String, dest: IntArray) {
        val n = hrp.length
        for (i in 0 until n) {
            val c = hrp[i].code
            dest[i] = c ushr 5
            dest[n + 1 + i] = c and 0x1F
        }
        dest[n] = 0
    }

    private fun polymod(values: IntArray): Int {
        var chk = 1
        for (v in values) {
            val top = chk ushr 25
            chk = ((chk and 0x1FFFFFF) shl 5) xor v
            for (bit in 0 until 5) {
                if (((top ushr bit) and 1) != 0) {
                    chk = chk xor GENERATORS[bit]
                }
            }
        }
        return chk
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        throw IllegalArgumentException("Invalid UTF-8 in TLV field")
    }
}
