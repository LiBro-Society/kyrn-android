package app.kyrn.swap

import app.kyrn.base.Eip55
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.security.MessageDigest
import java.time.Instant

object SwapValidators {
    const val MAX_RESPONSE_BYTES = 128 * 1024
    const val MAX_JSON_DEPTH = 16
    const val MAX_ADDRESS_LENGTH = 128
    const val MAX_TRADE_ID_LENGTH = 128
    const val MAX_SUPPORT_URL_LENGTH = 512

    private val DECIMAL_REGEX = Regex("""^\d+(?:\.\d{1,18})?$""")
    private val MAX_AMOUNT = BigDecimal("1000000000")
    private val TRADE_ID_REGEX = Regex("""^[A-Za-z0-9][A-Za-z0-9._:-]{3,127}$""")
    private const val BECH32_CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private const val BASE58_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val BASE58_INDEX = IntArray(128) { -1 }.apply {
        BASE58_ALPHABET.forEachIndexed { idx, ch -> this[ch.code] = idx }
    }

    fun parseJsonBounded(raw: String?): JsonElement? {
        if (raw.isNullOrBlank()) return null
        if (raw.length > MAX_RESPONSE_BYTES || raw.toByteArray(Charsets.UTF_8).size > MAX_RESPONSE_BYTES) return null
        return try {
            val el = JsonParser.parseString(raw)
            if (maxDepth(el, 0) > MAX_JSON_DEPTH) null else el
        } catch (_: Throwable) {
            null
        }
    }

    private fun maxDepth(el: JsonElement, current: Int): Int {
        if (current > MAX_JSON_DEPTH) return current
        return when {
            el.isJsonObject -> {
                var deepest = current + 1
                for ((_, child) in el.asJsonObject.entrySet()) {
                    deepest = maxOf(deepest, maxDepth(child, current + 1))
                    if (deepest > MAX_JSON_DEPTH) return deepest
                }
                deepest
            }
            el.isJsonArray -> {
                var deepest = current + 1
                for (child in el.asJsonArray) {
                    deepest = maxOf(deepest, maxDepth(child, current + 1))
                    if (deepest > MAX_JSON_DEPTH) return deepest
                }
                deepest
            }
            else -> current
        }
    }

    fun sanitizeDisplayMessage(raw: String?, maxLen: Int = 160): String? {
        if (raw == null) return null
        val cleaned = buildString(minOf(raw.length, maxLen)) {
            for (ch in raw) {
                if (length >= maxLen) break
                if (ch.isISOControl() || Character.getType(ch) == Character.FORMAT.toInt()) continue
                append(ch)
            }
        }.trim()
        return cleaned.takeIf { it.isNotEmpty() }
    }

    fun parsePositiveAmount(raw: String?): BigDecimal? {
        val clean = raw?.trim() ?: return null
        if (!DECIMAL_REGEX.matches(clean)) return null
        return try {
            val bd = BigDecimal(clean)
            if (bd <= BigDecimal.ZERO || bd > MAX_AMOUNT) null else bd
        } catch (_: NumberFormatException) {
            null
        }
    }

    fun formatPositiveAmount(amount: BigDecimal, maxDecimals: Int = 8): String? {
        if (amount <= BigDecimal.ZERO) return null
        val scaled = amount.setScale(maxDecimals.coerceIn(0, 12), RoundingMode.DOWN)
            .stripTrailingZeros()
        return if (scaled.compareTo(BigDecimal.ZERO) <= 0) null else scaled.toPlainString()
    }

    fun formatAmount(amount: BigDecimal, maxDecimals: Int = 8): String =
        formatPositiveAmount(amount, maxDecimals) ?: "0"

    fun toBaseUnits(amount: BigDecimal, decimals: Int): BigInteger? {
        if (amount <= BigDecimal.ZERO || decimals < 0 || decimals > 18) return null
        return try {
            val scaled = amount.movePointRight(decimals).setScale(0, RoundingMode.DOWN)
            val bi = scaled.toBigIntegerExact()
            if (bi <= BigInteger.ZERO) null else bi
        } catch (_: ArithmeticException) {
            null
        }
    }

    fun fromBaseUnits(rawUnits: String?, decimals: Int, displayDecimals: Int = 6): String? {
        val clean = rawUnits?.trim() ?: return null
        if (clean.isEmpty() || !clean.all { it in '0'..'9' }) return null
        if (decimals < 0 || decimals > 18) return null
        return try {
            val bi = BigInteger(clean)
            if (bi <= BigInteger.ZERO) return null
            val bd = BigDecimal(bi).movePointLeft(decimals)
            if (bd > MAX_AMOUNT) return null
            formatPositiveAmount(bd, maxDecimals = displayDecimals)
        } catch (_: Exception) {
            null
        }
    }

    fun isValidAddress(asset: SwapAsset, raw: String?): Boolean {
        if (raw.isNullOrEmpty() || raw.length > MAX_ADDRESS_LENGTH) return false
        if (raw.any { it.isWhitespace() || it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }) {
            return false
        }
        return when (asset) {
            SwapAsset.USDC_BASE, SwapAsset.ETH_BASE, SwapAsset.ETH -> {
                val parsed = Eip55.parse(raw) ?: return false
                !Eip55.isZeroAddress(parsed)
            }
            SwapAsset.BTC -> isValidSegWitBech32(raw, "bc") || isValidBase58Check(raw, setOf(0x00, 0x05))
            SwapAsset.SOL, SwapAsset.USDC_SOL -> decodeBase58(raw)?.let { it.size == 32 && it.any { b -> b.toInt() != 0 } } == true
            SwapAsset.ZEC -> isValidZecTransparent(raw)
            SwapAsset.DOGE -> isValidBase58Check(raw, setOf(0x1E, 0x16))
        }
    }

    fun addressesMatch(asset: SwapAsset, expected: String, returned: String?): Boolean {
        val cleanReturned = returned?.trim() ?: return false
        if (!isValidAddress(asset, expected) || !isValidAddress(asset, cleanReturned)) return false
        return if (asset.isEvmAddress) {
            expected.trim().equals(cleanReturned, ignoreCase = true)
        } else {
            expected.trim() == cleanReturned
        }
    }

    fun sanitizeTradeId(raw: String?): String? {
        val clean = raw?.trim() ?: return null
        if (clean.length > MAX_TRADE_ID_LENGTH || clean.contains("..")) return null
        return clean.takeIf { TRADE_ID_REGEX.matches(it) }
    }

    fun parseIsoTimestampMs(raw: String?): Long? {
        val clean = raw?.trim() ?: return null
        if (clean.isEmpty() || clean.length > 64) return null
        return try {
            val ms = Instant.parse(clean).toEpochMilli()
            if (ms > 0L) ms else null
        } catch (_: Exception) {
            null
        }
    }

    fun isSafeSupportUrl(raw: String?, allowOnion: Boolean = false): Boolean {
        val clean = raw?.trim() ?: return false
        if (clean.isEmpty() || clean.length > MAX_SUPPORT_URL_LENGTH) return false
        if (clean.any { it.isWhitespace() || it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }) {
            return false
        }
        if (clean.contains('@')) return false
        return when {
            clean.startsWith("https://", ignoreCase = true) -> {
                val host = clean.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':').lowercase()
                host.isNotEmpty() && '.' in host && !host.startsWith('.') && !host.endsWith('.')
            }
            allowOnion && clean.startsWith("http://", ignoreCase = true) -> {
                val host = clean.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':').lowercase()
                host.endsWith(".onion") && host.length > 16
            }
            else -> false
        }
    }

    private fun isValidSegWitBech32(addr: String, expectedHrp: String): Boolean {
        if (addr.length < 14 || addr.length > 74) return false
        val hasLower = addr.any { it in 'a'..'z' }
        val hasUpper = addr.any { it in 'A'..'Z' }
        if (hasLower && hasUpper) return false
        val lower = addr.lowercase()
        val sep = lower.lastIndexOf('1')
        if (sep < 1 || sep + 7 > lower.length) return false
        val hrp = lower.substring(0, sep)
        if (hrp != expectedHrp) return false
        val dataPart = lower.substring(sep + 1)
        val data = IntArray(dataPart.length)
        for (i in dataPart.indices) {
            val v = BECH32_CHARSET.indexOf(dataPart[i])
            if (v < 0) return false
            data[i] = v
        }
        val polymod = bech32Polymod(hrpExpand(hrp) + data)
        val version = data[0]
        if (version > 16) return false
        val validChecksum = when (version) {
            0 -> polymod == 1
            else -> polymod == 0x2bc830a3
        }
        if (!validChecksum) return false
        val prog = convert5To8(data, 1, data.size - 6) ?: return false
        if (prog.size < 2 || prog.size > 40) return false
        if (version == 0 && prog.size != 20 && prog.size != 32) return false
        if (version == 1 && prog.size != 32) return false
        return true
    }

    private fun hrpExpand(hrp: String): IntArray {
        val out = IntArray(hrp.length * 2 + 1)
        for (i in hrp.indices) {
            val c = hrp[i].code
            out[i] = c ushr 5
            out[i + hrp.length + 1] = c and 31
        }
        return out
    }

    private fun bech32Polymod(values: IntArray): Int {
        val gen = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)
        var chk = 1
        for (v in values) {
            val top = chk ushr 25
            chk = ((chk and 0x1ffffff) shl 5) xor v
            for (i in 0..4) {
                if (((top ushr i) and 1) != 0) chk = chk xor gen[i]
            }
        }
        return chk
    }

    private fun convert5To8(data: IntArray, start: Int, end: Int): ByteArray? {
        var acc = 0
        var bits = 0
        val out = ArrayList<Byte>()
        for (i in start until end) {
            val v = data[i]
            if (v < 0 || v > 31) return null
            acc = (acc shl 5) or v
            bits += 5
            while (bits >= 8) {
                bits -= 8
                out.add(((acc ushr bits) and 0xff).toByte())
            }
        }
        if (bits >= 5 || ((acc shl (8 - bits)) and 0xff) != 0) return null
        return out.toByteArray()
    }

    private fun isValidBase58Check(addr: String, allowedVersions: Set<Int>): Boolean {
        val decoded = decodeBase58(addr) ?: return false
        if (decoded.size != 25) return false
        val version = decoded[0].toInt() and 0xff
        if (version !in allowedVersions) return false
        val bodyAllZero = (1 until 21).all { decoded[it].toInt() == 0 }
        if (bodyAllZero) return false
        val payload = decoded.copyOfRange(0, 21)
        val checksum = decoded.copyOfRange(21, 25)
        val sha = MessageDigest.getInstance("SHA-256")
        val h1 = sha.digest(payload)
        val h2 = sha.digest(h1)
        return h2[0] == checksum[0] && h2[1] == checksum[1] && h2[2] == checksum[2] && h2[3] == checksum[3]
    }

    private fun decodeBase58(input: String): ByteArray? {
        if (input.isEmpty()) return null
        var zeros = 0
        while (zeros < input.length && input[zeros] == '1') zeros++
        val b256 = ByteArray(input.length)
        var length = 0
        for (i in zeros until input.length) {
            val ch = input[i].code
            if (ch >= 128) return null
            var carry = BASE58_INDEX[ch]
            if (carry < 0) return null
            var j = 0
            var k = b256.size - 1
            while ((carry != 0 || j < length) && k >= 0) {
                carry += 58 * (b256[k].toInt() and 0xff)
                b256[k] = (carry % 256).toByte()
                carry /= 256
                j++
                k--
            }
            if (carry != 0) return null
            length = j
        }
        val start = b256.size - length
        val out = ByteArray(zeros + length)
        System.arraycopy(b256, start, out, zeros, length)
        return out
    }

    private fun isValidZecTransparent(addr: String): Boolean {
        val decoded = decodeBase58(addr) ?: return false
        if (decoded.size != 26) return false
        val b0 = decoded[0].toInt() and 0xff
        val b1 = decoded[1].toInt() and 0xff
        if (b0 != 0x1C || (b1 != 0xB8 && b1 != 0xBD)) return false
        val bodyAllZero = (2 until 22).all { decoded[it].toInt() == 0 }
        if (bodyAllZero) return false
        val payload = decoded.copyOfRange(0, 22)
        val checksum = decoded.copyOfRange(22, 26)
        val sha = MessageDigest.getInstance("SHA-256")
        val h2 = sha.digest(sha.digest(payload))
        return h2[0] == checksum[0] && h2[1] == checksum[1] && h2[2] == checksum[2] && h2[3] == checksum[3]
    }
}
