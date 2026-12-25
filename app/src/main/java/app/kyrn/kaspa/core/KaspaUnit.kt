package app.kyrn.kaspa.core

import java.util.Locale

object KaspaUnit {
    const val SOMPI_PER_KAS: Long = 100_000_000L
    const val DECIMALS: Int = 8
    const val symbol: String = "KAS"

    const val MAX_TYPED_SOMPI: Long = 29_000_000_000L * SOMPI_PER_KAS
    private const val MAX_WHOLE_KAS: Long = 29_000_000_000L

    fun label(text: String): String = text

    fun sompiFromUserText(text: String): Long? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null

        var seenDot = false
        var digitCount = 0
        var whole = 0L
        var frac = 0L
        var fracDigits = 0

        for (raw in trimmed) {
            val ch = normalizeDigitOrSeparator(raw)
            when {
                ch == '.' -> {
                    if (seenDot) return null
                    seenDot = true
                }
                ch in '0'..'9' -> {
                    digitCount++
                    val digit = (ch - '0').toLong()
                    if (!seenDot) {
                        if (whole > MAX_WHOLE_KAS) return null
                        whole = whole * 10L + digit
                        if (whole > MAX_WHOLE_KAS) return null
                    } else {
                        if (fracDigits >= DECIMALS) return null
                        frac = frac * 10L + digit
                        fracDigits++
                    }
                }
                else -> return null
            }
        }

        if (digitCount == 0) return null
        repeat(DECIMALS - fracDigits) { frac *= 10L }
        val sompi = whole * SOMPI_PER_KAS + frac
        return sompi.takeIf { it in 0L..MAX_TYPED_SOMPI }
    }

    fun sanitizeAmountInput(value: String): String {
        val out = StringBuilder(value.length)
        var seenDot = false
        var fracDigits = 0
        for (raw in value) {
            val ch = normalizeDigitOrSeparator(raw)
            if (ch == '.') {
                if (!seenDot) {
                    seenDot = true
                    out.append('.')
                }
            } else if (ch in '0'..'9') {
                if (seenDot) {
                    if (fracDigits >= DECIMALS) continue
                    fracDigits++
                }
                out.append(ch)
            }
        }
        return out.toString()
    }

    fun plain(sompi: Long): String {
        if (sompi == Long.MIN_VALUE) return "-92233720368.54775808"
        val sign = if (sompi < 0L) "-" else ""
        val abs = if (sompi < 0L) -sompi else sompi
        val whole = abs / SOMPI_PER_KAS
        val frac = abs % SOMPI_PER_KAS
        if (frac == 0L) return "$sign$whole"
        val fracText = String.format(Locale.US, "%08d", frac).trimEnd('0')
        return "$sign$whole.$fracText"
    }

    private fun normalizeDigitOrSeparator(c: Char): Char = when (c) {
        ',', '\u066B' -> '.'
        in '\u0660'..'\u0669' -> ('0'.code + (c.code - 0x0660)).toChar()
        in '\u06F0'..'\u06F9' -> ('0'.code + (c.code - 0x06F0)).toChar()
        else -> c
    }
}
