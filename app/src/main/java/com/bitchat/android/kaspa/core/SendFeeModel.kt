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
 * Send fee model: base fee at the quoted rate on the actual inputs plus optional flat extra.
 */
object SendFeeModel {
    const val STANDARD_SCRIPT_LEN = 34
    const val P2SH_SCRIPT_LEN = 35
    private const val MAX_PREVIEW_PASSES = 16

    fun extraFee(baseFeeSompi: Long, feeMultiplier: Long, customExtraFeeSompi: Long?): Long =
        customExtraFeeSompi?.coerceAtLeast(0L) ?: (baseFeeSompi * (feeMultiplier - 1)).coerceAtLeast(0L)

    fun largestSpendable(
        utxos: List<UtxoEntry>,
        maxInputs: Int = KaspaUtxoSelector.MAX_INPUTS_PER_TRANSACTION
    ): List<UtxoEntry> =
        if (utxos.size > maxInputs) utxos.sortedByDescending { it.utxoEntry.amount }.take(maxInputs) else utxos

    fun baseFee(
        inputCount: Int,
        feeRateSompiPerGram: Long,
        payloadSize: Int = 0,
        recipientScriptLen: Int = STANDARD_SCRIPT_LEN,
        changeScriptLen: Int = STANDARD_SCRIPT_LEN,
        signatureScriptSize: Int = KaspaMass.SCHNORR_SIGNATURE_SCRIPT_LEN
    ): Long =
        KaspaMass.calculateFee(
            KaspaMass.calculateMass(
                numInputs = inputCount.coerceAtLeast(1),
                outputScriptLens = listOf(recipientScriptLen, changeScriptLen),
                payloadSize = payloadSize,
                sigScriptLens = KaspaMass.sigScriptLensFor(inputCount.coerceAtLeast(1), signatureScriptSize)
            ),
            feeRateSompiPerGram
        )

    fun maxAfterFees(
        totalSompi: Long,
        inputCount: Int,
        feeRateSompiPerGram: Long,
        feeMultiplier: Long = 1L,
        customExtraFeeSompi: Long? = null,
        payloadSize: Int = 0,
        signatureScriptSize: Int = KaspaMass.SCHNORR_SIGNATURE_SCRIPT_LEN
    ): Long {
        val base = baseFee(inputCount, feeRateSompiPerGram, payloadSize, signatureScriptSize = signatureScriptSize)
        val extra = extraFee(base, feeMultiplier, customExtraFeeSompi)
        return (totalSompi - base - extra).coerceAtLeast(0L)
    }

    data class Preview(
        val utxos: List<UtxoEntry>,
        val baseFeeSompi: Long,
        val extraFeeSompi: Long,
        val foldedChangeSompi: Long = 0L,
        val storageMassBlocked: Boolean = false
    ) {
        val totalFeeSompi: Long get() = baseFeeSompi + extraFeeSompi
    }

    fun manualFoldedChange(
        utxos: List<UtxoEntry>,
        amountSompi: Long,
        feeRateSompiPerGram: Long,
        extraFeeSompi: Long,
        recipientScriptLen: Int = STANDARD_SCRIPT_LEN,
        changeScriptLen: Int = STANDARD_SCRIPT_LEN,
        signatureScriptSize: Int = KaspaMass.SCHNORR_SIGNATURE_SCRIPT_LEN
    ): Long = try {
        KaspaUtxoSelector.selectManualUtxosAndCalculateFee(
            utxos = utxos,
            amountSompi = amountSompi,
            feeRateSompiPerGram = feeRateSompiPerGram,
            recipientScriptLen = recipientScriptLen,
            changeScriptLen = changeScriptLen,
            extraFeeSompi = extraFeeSompi,
            signatureScriptSize = signatureScriptSize
        ).foldedChangeSompi
    } catch (_: IllegalStateException) {
        0L
    }

    fun previewAutomaticSelection(
        utxos: List<UtxoEntry>,
        amountSompi: Long,
        feeRateSompiPerGram: Long,
        feeMultiplier: Long = 1L,
        customExtraFeeSompi: Long? = null,
        recipientScriptLen: Int = STANDARD_SCRIPT_LEN,
        changeScriptLen: Int = STANDARD_SCRIPT_LEN,
        signatureScriptSize: Int = KaspaMass.SCHNORR_SIGNATURE_SCRIPT_LEN
    ): Preview? {
        if (amountSompi <= 0 || utxos.isEmpty()) return null
        var extra = customExtraFeeSompi?.coerceAtLeast(0L) ?: 0L
        var preview: Preview? = null
        repeat(MAX_PREVIEW_PASSES) {
            val selection = try {
                KaspaUtxoSelector.selectUtxosAndCalculateFee(
                    utxos = utxos,
                    amountSompi = amountSompi,
                    feeRateSompiPerGram = feeRateSompiPerGram,
                    payloadBytes = null,
                    recipientScriptLen = recipientScriptLen,
                    changeScriptLen = changeScriptLen,
                    extraFeeSompi = extra,
                    signatureScriptSize = signatureScriptSize
                )
            } catch (_: IllegalStateException) {
                return null
            }
            if (selection.totalSelected < selection.requiredAmount) return null
            val base = selection.estimatedFee - extra
            val settled = Preview(selection.selectedUtxos, base, extra, selection.foldedChangeSompi, selection.storageMassBlocked)
            preview = settled
            val next = extraFee(base, feeMultiplier, customExtraFeeSompi)
            if (next == extra) return settled
            extra = next
        }
        return preview
    }
}
