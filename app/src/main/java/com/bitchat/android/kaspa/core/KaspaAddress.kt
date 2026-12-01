package com.bitchat.android.kaspa.core

/*
 * Address checksum logic adapted from KaspaSilver/KaPay-Android (KaspaAddress.kt),
 * which is distributed under the MIT License:
 *
 * MIT License
 *
 * Copyright (c) 2026 KaspaSilver
 * Modifications Copyright (c) 2026 KryptoⒶnarch
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 *
 * Changes: mainnet ("kaspa:") encoding, script derivation, and strict validation of
 * case, padding bits and whitespace. Pure Kotlin (no Android) so it can also be
 * compiled into the wear module.
 */

/**
 * Encoding, script derivation, and strict validation of Kaspa mainnet addresses
 * (CashAddr-style Bech32 with a 40-bit checksum). Rejects anything that is not a
 * well-formed mainnet address.
 */
object KaspaAddress {
    const val MAINNET_PREFIX = "kaspa"
    private const val ALPHABET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private const val CHECKSUM_LEN = 8

    /**
     * Payload lengths defined for Kaspa address versions:
     * 0 (P2PK Schnorr) = 32 bytes, 1 (P2PK ECDSA) = 33 bytes, 8 (P2SH) = 32 bytes.
     */
    fun hasValidPayload(version: Byte, payload: ByteArray): Boolean = hasValidPayloadLen(version.toInt() and 0xff, payload.size)

    private fun hasValidPayloadLen(version: Int, payloadLen: Int): Boolean = when (version) {
        0, 8 -> payloadLen == 32
        1 -> payloadLen == 33
        else -> false
    }

    /** Encodes a Kaspa address (MIT License, Copyright (c) 2026 KaspaSilver). */
    fun encode(prefix: String = MAINNET_PREFIX, version: Byte, payload: ByteArray): String {
        val versionAndPayload = byteArrayOf(version) + payload
        val data5Bit = convertBits8to5(versionAndPayload)
        val checksum = checksumFor(prefix, data5Bit)
        val combined = data5Bit + checksum
        val encodedData = buildString(combined.size) {
            for (b in combined) append(ALPHABET[b.toInt() and 0x1f])
        }
        return "$prefix:$encodedData"
    }

    /** Strictly decodes a Kaspa CashAddr address into `(version, payload)`. */
    fun decode(address: String): Pair<Byte, ByteArray> {
        require(address.length <= 100) { "too long" }
        val parts = address.split(":")
        require(parts.size == 2) { "format" }
        val prefix = parts[0]
        require(prefix.isNotEmpty() && prefix == prefix.lowercase()) { "prefix" }
        val body = parts[1]
        val data5 = ByteArray(body.length) { i ->
            val idx = ALPHABET.indexOf(body[i])
            require(idx >= 0) { "character" }
            idx.toByte()
        }
        require(data5.size > CHECKSUM_LEN) { "short" }
        val payload5 = data5.copyOfRange(0, data5.size - CHECKSUM_LEN)
        val checksum = data5.copyOfRange(data5.size - CHECKSUM_LEN, data5.size)
        require(checksum.contentEquals(checksumFor(prefix, payload5))) { "checksum" }

        val bytes = convertBits5to8Strict(payload5)
        require(bytes.isNotEmpty()) { "empty" }
        return bytes[0] to bytes.copyOfRange(1, bytes.size)
    }

    /** Valid address for a specific network HRP (e.g., "kaspa" or "kaspatest"). */
    fun isValidOnNetwork(address: String, hrp: String = MAINNET_PREFIX): Boolean = try {
        val prefix = address.substringBefore(':', "")
        if (prefix != hrp) false
        else {
            val (version, payload) = decode(address)
            hasValidPayload(version, payload)
        }
    } catch (_: Exception) {
        false
    }

    fun isValidOnActiveNetwork(address: String): Boolean = isValid(address)

    fun otherNetworkReason(address: String): String? =
        if (problemOf(address) == Problem.OTHER_NETWORK) {
            "This is a ${address.substringBefore(':')} address. This app only uses Kaspa mainnet."
        } else null

    fun requireActiveNetwork(address: String) {
        otherNetworkReason(address)?.let { throw IllegalArgumentException(it) }
    }

    /** Returns the scriptPublicKey hex for a given address (mainnet or decoded prefix). */
    fun getScriptPublicKey(address: String): String {
        val (version, payload) = decode(address)
        require(hasValidPayload(version, payload)) { "Invalid address payload for version $version" }
        val payloadHex = payload.joinToString("") { "%02x".format(it) }
        return when (version.toInt()) {
            0 -> "20${payloadHex}ac"
            1 -> "21${payloadHex}ab"
            8 -> "aa%02x${payloadHex}87".format(payload.size)
            else -> throw IllegalArgumentException("Unsupported address version: $version")
        }
    }

    /** Inverse of [getScriptPublicKey] for standard v0 Schnorr P2PK scripts. */
    fun addressFromScriptPublicKey(scriptPublicKeyHex: String, prefix: String = MAINNET_PREFIX): String? {
        if (scriptPublicKeyHex.length != 68) return null
        if (!scriptPublicKeyHex.startsWith("20") || !scriptPublicKeyHex.endsWith("ac")) return null
        val pubKeyHex = scriptPublicKeyHex.substring(2, 66)
        val pubKeyBytes = try {
            ByteArray(32) { i -> pubKeyHex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } catch (_: Exception) {
            return null
        }
        return encode(prefix, 0x00, pubKeyBytes)
    }

    private fun convertBits8to5(data: ByteArray): ByteArray {
        var acc = 0
        var bits = 0
        val out = ArrayList<Byte>((data.size * 8 + 4) / 5)
        for (b in data) {
            acc = (acc shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.add(((acc shr bits) and 0x1f).toByte())
            }
        }
        if (bits > 0) {
            out.add(((acc shl (5 - bits)) and 0x1f).toByte())
        }
        return out.toByteArray()
    }

    /** True only for a mainnet address with a correct checksum and a payload that fits its version. */
    fun isValid(address: String): Boolean = try {
        validOrThrow(address)
        true
    } catch (e: IllegalArgumentException) {
        false
    }

    /** Why an input was rejected; null from [problemOf] means it is a valid mainnet address. */
    enum class Problem { EMPTY, OTHER_NETWORK, INVALID }

    /** Prefixes of Kaspa's other networks. They are valid-looking but must never be used here. */
    private val OTHER_NETWORK_PREFIXES = listOf("kaspatest:", "kaspadev:", "kaspasim:")

    fun problemOf(input: String): Problem? {
        val t = input.trim()
        if (t.isEmpty()) return Problem.EMPTY
        if (isValid(t)) return null
        if (OTHER_NETWORK_PREFIXES.any { t.lowercase().startsWith(it) }) return Problem.OTHER_NETWORK
        return Problem.INVALID
    }

    /**
     * Turns scanned or pasted text into a candidate address: trims, drops a `?query` from a
     * payment link, lowercases text that is entirely upper case (QR alphanumeric mode), and
     * strips an outer `kaspa:` URI scheme when it wraps another Kaspa address prefix.
     * The result still has to pass [isValid].
     */
    fun fromScanned(raw: String): String {
        var t = raw.trim().substringBefore('?')
        if (t.isNotEmpty() && t == t.uppercase()) t = t.lowercase()
        if (t.length > 6 && t.substring(0, 6).equals("kaspa:", ignoreCase = true)) {
            val rest = t.substring(6)
            val restLower = rest.lowercase()
            if (restLower.startsWith("kaspa:") || OTHER_NETWORK_PREFIXES.any { restLower.startsWith(it) }) {
                t = if (rest.isNotEmpty() && rest == rest.uppercase()) rest.lowercase() else rest
            }
        }
        return t
    }

    /** Trims surrounding whitespace only; returns null if the result is not a valid address. */
    fun normalizeOrNull(input: String): String? {
        val trimmed = input.trim()
        return trimmed.takeIf { isValid(it) }
    }

    /** "kaspa:qypxab....a83f2c" for display. Expects an already validated address. */
    fun shortDisplay(address: String): String {
        val body = address.substringAfter(':', address)
        return if (body.length <= 12) address else "$MAINNET_PREFIX:${body.take(6)}....${body.takeLast(6)}"
    }

    private fun validOrThrow(address: String) {
        require(address.substringBefore(':') == MAINNET_PREFIX) { "prefix" }
        val (version, payload) = decode(address)
        require(hasValidPayload(version, payload)) { "version/length" }
    }

    private fun checksumFor(prefix: String, data5: ByteArray): ByteArray {
        val expanded = ByteArray(prefix.length) { (prefix[it].code and 0x1F).toByte() }
        val input = expanded + byteArrayOf(0) + data5 + ByteArray(CHECKSUM_LEN)
        val poly = polyMod(input)
        return ByteArray(CHECKSUM_LEN) { i -> ((poly shr (5 * (7 - i))) and 0x1F).toByte() }
    }

    private fun polyMod(data: ByteArray): Long {
        var c = 1L
        for (v in data) {
            val c0 = (c shr 35).toInt()
            c = ((c and 0x07FFFFFFFFL) shl 5) xor v.toLong()
            if (c0 and 0x01 != 0) c = c xor 0x98f2bc8e61L
            if (c0 and 0x02 != 0) c = c xor 0x79b76d99e2L
            if (c0 and 0x04 != 0) c = c xor 0xf33e5fb3c4L
            if (c0 and 0x08 != 0) c = c xor 0xae2eabe2a8L
            if (c0 and 0x10 != 0) c = c xor 0x1e4f43e470L
        }
        return c xor 1L
    }

    /** 5-bit to 8-bit regrouping; leftover padding must be fewer than 5 bits and all zero. */
    private fun convertBits5to8Strict(data: ByteArray): ByteArray {
        var acc = 0
        var bits = 0
        val out = ArrayList<Byte>()
        for (v in data) {
            acc = (acc shl 5) or (v.toInt() and 0x1f)
            bits += 5
            while (bits >= 8) {
                bits -= 8
                out.add(((acc shr bits) and 0xff).toByte())
            }
            acc = acc and ((1 shl bits) - 1)
        }
        require(bits < 5 && acc == 0) { "padding" }
        return out.toByteArray()
    }
}
