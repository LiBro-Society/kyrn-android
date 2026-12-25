package app.kyrn.kaspa.core

import org.bouncycastle.crypto.digests.Blake2bDigest

object KaspaScriptBuilder {
    const val OP_DATA_32: Byte = 0x20
    const val OP_DATA_33: Byte = 0x21
    const val OP_EQUAL: Byte = 0x87.toByte()
    const val OP_BLAKE2B: Byte = 0xaa.toByte()
    const val OP_CHECKSIGECDSA: Byte = 0xab.toByte()
    const val OP_CHECKSIG: Byte = 0xac.toByte()

    const val P2PK_SCHNORR_SCRIPT_LEN = 34
    const val P2PK_ECDSA_SCRIPT_LEN = 35
    const val P2SH_SCRIPT_LEN = 35

    enum class AddressType(
        val versionByte: Byte,
        val payloadLength: Int,
        val scriptLength: Int
    ) {
        P2PK_SCHNORR(KaspaAddress.VERSION_PUBKEY_SCHNORR, 32, P2PK_SCHNORR_SCRIPT_LEN),
        P2PK_ECDSA(KaspaAddress.VERSION_PUBKEY_ECDSA, 33, P2PK_ECDSA_SCRIPT_LEN),
        P2SH(KaspaAddress.VERSION_SCRIPT_HASH, 32, P2SH_SCRIPT_LEN);

        companion object {
            fun fromVersionByte(version: Byte): AddressType? = when (version.toInt() and 0xff) {
                0 -> P2PK_SCHNORR
                1 -> P2PK_ECDSA
                8 -> P2SH
                else -> null
            }
        }
    }

    data class ParsedScript(
        val type: AddressType,
        val payload: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ParsedScript) return false
            return type == other.type && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int = 31 * type.hashCode() + payload.contentHashCode()
    }

    fun p2pkSchnorrScript(xOnlyPubKey: ByteArray): ByteArray {
        require(xOnlyPubKey.size == 32) { "Schnorr x-only public key must be 32 bytes" }
        val script = ByteArray(P2PK_SCHNORR_SCRIPT_LEN)
        script[0] = OP_DATA_32
        xOnlyPubKey.copyInto(script, 1)
        script[33] = OP_CHECKSIG
        return script
    }

    fun p2pkSchnorrScriptHex(xOnlyPubKey: ByteArray): String =
        encodeHex(p2pkSchnorrScript(xOnlyPubKey))

    fun p2pkEcdsaScript(compressedPubKey: ByteArray): ByteArray {
        require(compressedPubKey.size == 33) { "ECDSA compressed public key must be 33 bytes" }
        val script = ByteArray(P2PK_ECDSA_SCRIPT_LEN)
        script[0] = OP_DATA_33
        compressedPubKey.copyInto(script, 1)
        script[34] = OP_CHECKSIGECDSA
        return script
    }

    fun p2shScriptFromHash(scriptHash32: ByteArray): ByteArray {
        require(scriptHash32.size == 32) { "P2SH script hash must be 32 bytes" }
        val script = ByteArray(P2SH_SCRIPT_LEN)
        script[0] = OP_BLAKE2B
        script[1] = OP_DATA_32
        scriptHash32.copyInto(script, 2)
        script[34] = OP_EQUAL
        return script
    }

    fun blake2b256(data: ByteArray): ByteArray {
        val digest = Blake2bDigest(256)
        digest.update(data, 0, data.size)
        val out = ByteArray(32)
        digest.doFinal(out, 0)
        return out
    }

    fun p2shHashForRedeemScript(redeemScript: ByteArray): ByteArray {
        require(redeemScript.isNotEmpty()) { "Redeem script must not be empty" }
        return blake2b256(redeemScript)
    }

    fun kip22P2shRedeemScript(xOnlyPubKey: ByteArray): ByteArray = p2pkSchnorrScript(xOnlyPubKey)

    fun kip22P2shAddress(
        xOnlyPubKey: ByteArray,
        prefix: String = KaspaAddress.MAINNET_PREFIX
    ): String {
        val redeemScript = kip22P2shRedeemScript(xOnlyPubKey)
        val hash = p2shHashForRedeemScript(redeemScript)
        return KaspaAddress.encode(prefix, KaspaAddress.VERSION_SCRIPT_HASH, hash)
    }

    fun scriptForVersionAndPayload(version: Byte, payload: ByteArray): ByteArray {
        val type = AddressType.fromVersionByte(version)
            ?: throw IllegalArgumentException("Unsupported address version: ${version.toInt() and 0xff}")
        require(payload.size == type.payloadLength) {
            "Invalid address payload length ${payload.size} for $type"
        }
        return when (type) {
            AddressType.P2PK_SCHNORR -> p2pkSchnorrScript(payload)
            AddressType.P2PK_ECDSA -> p2pkEcdsaScript(payload)
            AddressType.P2SH -> p2shScriptFromHash(payload)
        }
    }

    fun parseScriptPublicKey(scriptHex: String): ParsedScript? {
        val raw = decodeStrictHexOrNull(scriptHex) ?: return null
        return when {
            raw.size == P2PK_SCHNORR_SCRIPT_LEN &&
                raw[0] == OP_DATA_32 &&
                raw[33] == OP_CHECKSIG ->
                ParsedScript(AddressType.P2PK_SCHNORR, raw.copyOfRange(1, 33))

            raw.size == P2PK_ECDSA_SCRIPT_LEN &&
                raw[0] == OP_DATA_33 &&
                raw[34] == OP_CHECKSIGECDSA ->
                ParsedScript(AddressType.P2PK_ECDSA, raw.copyOfRange(1, 34))

            raw.size == P2SH_SCRIPT_LEN &&
                raw[0] == OP_BLAKE2B &&
                raw[1] == OP_DATA_32 &&
                raw[34] == OP_EQUAL ->
                ParsedScript(AddressType.P2SH, raw.copyOfRange(2, 34))

            else -> null
        }
    }

    fun addressFromStandardScript(
        scriptHex: String,
        prefix: String = KaspaAddress.MAINNET_PREFIX
    ): String? {
        val parsed = parseScriptPublicKey(scriptHex) ?: return null
        return KaspaAddress.encode(prefix, parsed.type.versionByte, parsed.payload)
    }

    internal fun encodeHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0f]
        }
        return String(chars)
    }

    internal fun decodeStrictHexOrNull(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = hexNibble(hex[i * 2])
            val lo = hexNibble(hex[i * 2 + 1])
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    internal fun decodeStrictHex(hex: String, fieldName: String = "hex"): ByteArray =
        decodeStrictHexOrNull(hex) ?: throw IllegalArgumentException("Invalid $fieldName encoding")

    private fun hexNibble(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private const val HEX_CHARS = "0123456789abcdef"
}
