/*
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
 */
package com.bitchat.android.kaspa.core

import java.math.BigDecimal
import java.util.Locale

/**
 * Kaspa display unit and exact typed-amount parser/formatter (mainnet-only "KAS").
 */
object KaspaUnit {
    const val SOMPI_PER_KAS: Long = 100_000_000L
    const val symbol: String = "KAS"

    fun label(text: String): String = text

    /** Most sompi any typed amount can mean: above Kaspa's ~28.7B KAS supply. */
    const val MAX_TYPED_SOMPI: Long = 29_000_000_000L * SOMPI_PER_KAS

    fun sompiFromUserText(text: String): Long? {
        val t = text.trim().map(::asciiAmountChar).joinToString("")
        val dot = t.indexOf('.')
        val wholePart = if (dot >= 0) t.substring(0, dot) else t
        val fracPart = if (dot >= 0) t.substring(dot + 1) else ""
        if (wholePart.isEmpty() && fracPart.isEmpty()) return null
        if (!wholePart.all { it in '0'..'9' } || !fracPart.all { it in '0'..'9' }) return null
        if (fracPart.length > 8) return null
        val wholeDigits = wholePart.trimStart('0')
        if (wholeDigits.length > 11) return null
        val sompi = BigDecimal((wholeDigits.ifEmpty { "0" }) + "." + fracPart.ifEmpty { "0" }).movePointRight(8)
        if (sompi > BigDecimal.valueOf(MAX_TYPED_SOMPI)) return null
        return sompi.longValueExact()
    }

    fun sanitizeAmountInput(value: String): String {
        val result = StringBuilder()
        var dotSeen = false
        var decimals = 0
        for (raw in value) {
            val ch = asciiAmountChar(raw)
            if (ch == '.') {
                if (dotSeen) continue
                dotSeen = true
                result.append(ch)
            } else if (ch in '0'..'9') {
                if (dotSeen) {
                    if (decimals == 8) continue
                    decimals += 1
                }
                result.append(ch)
            }
        }
        return result.toString()
    }

    private fun asciiAmountChar(c: Char): Char = when (c) {
        ',', '\u066B' -> '.'
        in '\u0660'..'\u0669' -> '0' + (c - '\u0660')
        in '\u06F0'..'\u06F9' -> '0' + (c - '\u06F0')
        else -> c
    }

    fun plain(sompi: Long): String {
        val whole = sompi / SOMPI_PER_KAS
        val frac = sompi % SOMPI_PER_KAS
        if (frac == 0L) return "$whole"
        return "$whole." + String.format(Locale.US, "%08d", frac).trimEnd('0')
    }
}
