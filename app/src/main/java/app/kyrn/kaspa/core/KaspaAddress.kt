package app.kyrn.kaspa.core

object KaspaAddress {
    const val MAINNET_PREFIX = "kaspa"
    const val VERSION_PUBKEY_SCHNORR: Byte = 0x00
    const val VERSION_PUBKEY_ECDSA: Byte = 0x01
    const val VERSION_SCRIPT_HASH: Byte = 0x08

    private const val CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private const val CHECKSUM_CHAR_COUNT = 8
    private const val MAX_ADDRESS_LEN = 100

    private val GENERATOR = longArrayOf(
        0x98f2bc8e61L,
        0x79b76d99e2L,
        0xf33e5fb3c4L,
        0xae2eabe2a8L,
        0x1e4f43e470L
    )

    private val CHARSET_REV = IntArray(128) { -1 }.apply {
        for (i in CHARSET.indices) {
            this[CHARSET[i].code] = i
        }
    }

    private val NON_MAINNET_PREFIXES = listOf("kaspatest:", "kaspadev:", "kaspasim:")

    enum class Problem { EMPTY, OTHER_NETWORK, INVALID }

    fun hasValidPayload(version: Byte, payload: ByteArray): Boolean {
        val type = KaspaScriptBuilder.AddressType.fromVersionByte(version) ?: return false
        return payload.size == type.payloadLength
    }

    fun isP2shAddress(address: String): Boolean {
        if (!isValid(address)) return false
        return decode(address).first == VERSION_SCRIPT_HASH
    }

    fun addressTypeOrNull(address: String): KaspaScriptBuilder.AddressType? {
        if (!isValid(address)) return null
        val (version, payload) = decode(address)
        val type = KaspaScriptBuilder.AddressType.fromVersionByte(version) ?: return null
        return type.takeIf { payload.size == it.payloadLength }
    }

    fun encode(prefix: String = MAINNET_PREFIX, version: Byte, payload: ByteArray): String {
        require(prefix.isNotEmpty() && prefix.all { it in 'a'..'z' }) { "Invalid CashAddr prefix" }
        val raw = ByteArray(1 + payload.size)
        raw[0] = version
        payload.copyInto(raw, 1)
        val payload5 = pack8To5(raw)
        val checksum5 = computeChecksum(prefix, payload5)
        return buildString(prefix.length + 1 + payload5.size + CHECKSUM_CHAR_COUNT) {
            append(prefix)
            append(':')
            for (v in payload5) append(CHARSET[v.toInt() and 0x1f])
            for (v in checksum5) append(CHARSET[v.toInt() and 0x1f])
        }
    }

    fun decode(address: String): Pair<Byte, ByteArray> {
        require(address.length <= MAX_ADDRESS_LEN) { "Address exceeds maximum length" }
        val colon = address.indexOf(':')
        require(colon > 0 && address.indexOf(':', colon + 1) == -1) { "Invalid CashAddr separator" }
        val prefix = address.substring(0, colon)
        require(prefix.all { it in 'a'..'z' }) { "Invalid CashAddr prefix" }
        val body = address.substring(colon + 1)
        require(body.length > CHECKSUM_CHAR_COUNT) { "CashAddr payload too short" }

        val values = ByteArray(body.length) { i ->
            val ch = body[i].code
            val idx = if (ch < CHARSET_REV.size) CHARSET_REV[ch] else -1
            require(idx >= 0) { "Invalid CashAddr character" }
            idx.toByte()
        }

        val payloadLen = values.size - CHECKSUM_CHAR_COUNT
        val payload5 = values.copyOfRange(0, payloadLen)
        val expectedChecksum = computeChecksum(prefix, payload5)
        for (i in 0 until CHECKSUM_CHAR_COUNT) {
            require(values[payloadLen + i] == expectedChecksum[i]) { "CashAddr checksum mismatch" }
        }

        val decoded = unpack5To8Strict(payload5)
        require(decoded.isNotEmpty()) { "Empty CashAddr payload" }
        return decoded[0] to decoded.copyOfRange(1, decoded.size)
    }

    fun isValidOnNetwork(address: String, hrp: String = MAINNET_PREFIX): Boolean = try {
        val colon = address.indexOf(':')
        if (colon <= 0 || address.substring(0, colon) != hrp) {
            false
        } else {
            val (version, payload) = decode(address)
            hasValidPayload(version, payload)
        }
    } catch (_: IllegalArgumentException) {
        false
    }

    fun isValid(address: String): Boolean = isValidOnNetwork(address, MAINNET_PREFIX)

    fun isValidOnActiveNetwork(address: String): Boolean = isValid(address)

    fun problemOf(input: String): Problem? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return Problem.EMPTY
        if (isValid(trimmed)) return null
        val lower = trimmed.lowercase()
        if (NON_MAINNET_PREFIXES.any { lower.startsWith(it) }) return Problem.OTHER_NETWORK
        return Problem.INVALID
    }

    fun otherNetworkReason(address: String): String? {
        if (problemOf(address) != Problem.OTHER_NETWORK) return null
        val hrp = address.trim().substringBefore(':').lowercase()
        return "This is a $hrp address. This app only uses Kaspa mainnet."
    }

    fun requireActiveNetwork(address: String) {
        otherNetworkReason(address)?.let { throw IllegalArgumentException(it) }
    }

    fun getScriptPublicKey(address: String): String {
        val (version, payload) = decode(address)
        val script = KaspaScriptBuilder.scriptForVersionAndPayload(version, payload)
        return KaspaScriptBuilder.encodeHex(script)
    }

    fun addressFromScriptPublicKey(
        scriptPublicKeyHex: String,
        prefix: String = MAINNET_PREFIX
    ): String? {
        val parsed = KaspaScriptBuilder.parseScriptPublicKey(scriptPublicKeyHex) ?: return null
        if (parsed.type != KaspaScriptBuilder.AddressType.P2PK_SCHNORR) return null
        return encode(prefix, VERSION_PUBKEY_SCHNORR, parsed.payload)
    }

    fun fromScanned(raw: String): String {
        var candidate = raw.trim().substringBefore('?')
        if (candidate.isNotEmpty() && candidate == candidate.uppercase()) {
            candidate = candidate.lowercase()
        }
        val scheme = "$MAINNET_PREFIX:"
        if (candidate.length > scheme.length && candidate.startsWith(scheme, ignoreCase = true)) {
            val inner = candidate.substring(scheme.length)
            val innerLower = inner.lowercase()
            if (innerLower.startsWith(scheme) || NON_MAINNET_PREFIXES.any { innerLower.startsWith(it) }) {
                candidate = if (inner.isNotEmpty() && inner == inner.uppercase()) inner.lowercase() else inner
            }
        }
        return candidate
    }

    fun normalizeOrNull(input: String): String? {
        val trimmed = input.trim()
        return trimmed.takeIf { isValid(it) }
    }

    fun shortDisplay(address: String): String {
        val body = address.substringAfter(':', address)
        return if (body.length <= 12) address else "$MAINNET_PREFIX:${body.take(6)}....${body.takeLast(6)}"
    }

    private fun computeChecksum(prefix: String, payload5: ByteArray): ByteArray {
        var acc = 1L
        for (i in prefix.indices) {
            acc = polyModStep(acc, (prefix[i].code and 0x1f).toLong())
        }
        acc = polyModStep(acc, 0L)
        for (v in payload5) {
            acc = polyModStep(acc, (v.toInt() and 0x1f).toLong())
        }
        repeat(CHECKSUM_CHAR_COUNT) {
            acc = polyModStep(acc, 0L)
        }
        val poly = acc xor 1L
        return ByteArray(CHECKSUM_CHAR_COUNT) { i ->
            ((poly ushr (5 * (CHECKSUM_CHAR_COUNT - 1 - i))) and 0x1fL).toByte()
        }
    }

    private fun polyModStep(current: Long, value5: Long): Long {
        val high = (current ushr 35).toInt()
        var next = ((current and 0x07_ffff_ffffL) shl 5) xor value5
        for (bit in GENERATOR.indices) {
            if ((high and (1 shl bit)) != 0) {
                next = next xor GENERATOR[bit]
            }
        }
        return next
    }

    private fun pack8To5(bytes: ByteArray): ByteArray {
        val out = ByteArray((bytes.size * 8 + 4) / 5)
        var outIdx = 0
        var acc = 0
        var bits = 0
        for (b in bytes) {
            acc = (acc shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out[outIdx++] = ((acc ushr bits) and 0x1f).toByte()
            }
        }
        if (bits > 0) {
            out[outIdx++] = ((acc shl (5 - bits)) and 0x1f).toByte()
        }
        return out
    }

    private fun unpack5To8Strict(values: ByteArray): ByteArray {
        val out = ByteArray((values.size * 5) / 8)
        var outIdx = 0
        var acc = 0
        var bits = 0
        for (v in values) {
            acc = (acc shl 5) or (v.toInt() and 0x1f)
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out[outIdx++] = ((acc ushr bits) and 0xff).toByte()
                acc = acc and ((1 shl bits) - 1)
            }
        }
        require(bits < 5 && acc == 0) { "Non-zero CashAddr padding bits" }
        return if (outIdx == out.size) out else out.copyOf(outIdx)
    }
}
