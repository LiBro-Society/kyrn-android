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

/**
 * Kaspa transaction compute mass, KIP-9 storage mass, and fee calculation.
 */
object KaspaMass {
    private const val MASS_PER_TX_BYTE = 1L
    private const val MASS_PER_SCRIPT_PUB_KEY_BYTE = 10L
    private const val MASS_PER_SIG_OP = 1000L

    /** Network-enforced minimum relay fee: 100 sompi per mass-gram. */
    const val MINIMUM_FEE_RATE_SOMPI_PER_GRAM = 100L

    private const val SCHNORR_SIG_SCRIPT_LEN = 66L
    const val SCHNORR_SIGNATURE_SCRIPT_LEN = 66

    fun sigScriptLensFor(numInputs: Int, signatureScriptSize: Int): List<Long>? =
        if (signatureScriptSize == SCHNORR_SIGNATURE_SCRIPT_LEN) null else List(numInputs) { signatureScriptSize.toLong() }

    fun calculateMass(
        numInputs: Int,
        outputScriptLens: List<Int>,
        payloadSize: Int,
        sigOpCountPerInput: Int = 1,
        sigScriptLens: List<Long>? = null
    ): Long {
        val totalSigScriptBytes = sigScriptLens?.sum() ?: (numInputs * SCHNORR_SIG_SCRIPT_LEN)

        var byteSize = 2L // version (u16)
        byteSize += 8L // input count
        byteSize += numInputs * (36L + 8L + 8L) + totalSigScriptBytes
        byteSize += 8L // output count

        var scriptPubKeyMass = 0L
        for (scriptLen in outputScriptLens) {
            byteSize += 8L + 2L + 8L + scriptLen
            scriptPubKeyMass += (2L + scriptLen) * MASS_PER_SCRIPT_PUB_KEY_BYTE
        }

        byteSize += 8L  // lockTime
        byteSize += 20L // subnetworkId
        byteSize += 8L  // gas
        byteSize += 32L // payload hash
        byteSize += 8L  // payload length
        byteSize += payloadSize

        val sigOpMass = numInputs.toLong() * sigOpCountPerInput * MASS_PER_SIG_OP
        val computeMass = byteSize * MASS_PER_TX_BYTE + scriptPubKeyMass + sigOpMass
        return maxOf(computeMass, byteSize * 2L)
    }

    const val MAX_NORMAL_FEE_RATE_SOMPI_PER_GRAM = MINIMUM_FEE_RATE_SOMPI_PER_GRAM * 10L
    const val MAX_ABSOLUTE_FEE_RATE_SOMPI_PER_GRAM = MINIMUM_FEE_RATE_SOMPI_PER_GRAM * 1_000L

    fun calculateFee(mass: Long, quotedFeeRateSompiPerGram: Long?): Long {
        val effectiveRate = maxOf(MINIMUM_FEE_RATE_SOMPI_PER_GRAM, quotedFeeRateSompiPerGram ?: MINIMUM_FEE_RATE_SOMPI_PER_GRAM)
        if (mass <= 0L) return 0L
        return try {
            Math.multiplyExact(mass, effectiveRate)
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE
        }
    }

    private const val STORAGE_MASS_PARAMETER = 100_000_000L * 10_000L
    const val MAX_STANDARD_MASS = 100_000L

    fun storageMass(inputAmounts: List<Long>, outputAmounts: List<Long>): Long {
        val c = STORAGE_MASS_PARAMETER
        fun harmonic(amounts: List<Long>): Long = amounts.fold(0L) { acc, amount -> acc + c / maxOf(amount, 1L) }
        val harmonicOuts = harmonic(outputAmounts)
        val relaxed = outputAmounts.size == 1 || inputAmounts.size == 1 ||
            (outputAmounts.size == 2 && inputAmounts.size == 2)
        if (relaxed) {
            val harmonicIns = harmonic(inputAmounts)
            return (harmonicOuts - harmonicIns).coerceAtLeast(0L)
        }
        val sumIns = inputAmounts.fold(0L) { acc, amount -> acc + amount }
        val meanIns = maxOf(sumIns / maxOf(inputAmounts.size, 1), 1L)
        val arithmeticIns = inputAmounts.size.toLong() * (c / meanIns)
        return (harmonicOuts - arithmeticIns).coerceAtLeast(0L)
    }

    fun fitsStorageMass(inputAmounts: List<Long>, outputAmounts: List<Long>): Boolean {
        if (outputAmounts.any { it <= 0L }) return false
        return storageMass(inputAmounts, outputAmounts) <= MAX_STANDARD_MASS
    }
}
