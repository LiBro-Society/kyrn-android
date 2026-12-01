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
 * Pure UTXO selection + mass-based fee estimation.
 */
object KaspaUtxoSelector {
    const val MAX_INPUTS_PER_TRANSACTION = 80
    const val MAX_FOLDED_CHANGE_SOMPI = 10_000_000L // 0.1 KAS

    const val NOT_ENOUGH_FOR_AMOUNT_AND_FEE_MESSAGE =
        "Not enough here to send this amount and pay the network fee. Lower the amount, or use Max."

    const val SMALL_SEND_MASS_MESSAGE =
        "This amount can't be sent from these coins without giving most of the change away as a network fee. Try a slightly larger amount."

    fun changeIsKeptOrFoldable(inputAmounts: List<Long>, recipientAmounts: List<Long>, changeAmount: Long): Boolean {
        if (changeAmount < 0L) return false
        return KaspaMass.fitsStorageMass(inputAmounts, recipientAmounts + changeAmount) ||
            (changeAmount <= MAX_FOLDED_CHANGE_SOMPI &&
                (recipientAmounts.isEmpty() || KaspaMass.fitsStorageMass(inputAmounts, recipientAmounts)))
    }

    private fun checkedAddClamped(a: Long, b: Long): Long =
        try {
            Math.addExact(a, b)
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE
        }

    private fun safeRequired(amountSompi: Long, feeSompi: Long): Long {
        if (amountSompi < 0L || feeSompi < 0L || feeSompi > UtxoMath.MAX_SOMPI) return Long.MAX_VALUE
        val sum = checkedAddClamped(amountSompi, feeSompi)
        return if (sum > UtxoMath.MAX_SOMPI) Long.MAX_VALUE else sum
    }

    private data class HeldFold(val inputCount: Int, val total: Long, val fee: Long)

    data class SelectionResult(
        val selectedUtxos: List<UtxoEntry>,
        val totalSelected: Long,
        val estimatedFee: Long,
        val finalAmount: Long,
        val changeAmount: Long,
        val requiredAmount: Long,
        val storageMassBlocked: Boolean = false,
        val changeOutputPriced: Boolean = true
    ) {
        val foldedChangeSompi: Long
            get() {
                if (changeAmount <= 0 || changeAmount > MAX_FOLDED_CHANGE_SOMPI) return 0L
                if (!changeOutputPriced) return changeAmount
                val recipient = if (finalAmount > 0) listOf(finalAmount) else emptyList()
                val kept = KaspaMass.fitsStorageMass(selectedUtxos.map { it.utxoEntry.amount }, recipient + changeAmount)
                return if (kept) 0L else changeAmount
            }
    }

    fun selectUtxosAndCalculateFee(
        utxos: List<UtxoEntry>,
        amountSompi: Long,
        feeRateSompiPerGram: Long,
        payloadBytes: ByteArray?,
        recipientScriptLen: Int,
        changeScriptLen: Int,
        extraFeeSompi: Long = 0L,
        signatureScriptSize: Int = KaspaMass.SCHNORR_SIGNATURE_SCRIPT_LEN
    ): SelectionResult {
        var totalSelected = 0L
        val selectedUtxos = mutableListOf<UtxoEntry>()
        var estimatedFee = 0L

        val payloadSize = payloadBytes?.size ?: 0
        val outputScriptLens = if (amountSompi > 0) listOf(recipientScriptLen, changeScriptLen) else listOf(changeScriptLen)

        var storageMassBlocked = false
        var changeOutputPriced = true
        var foldIfNothingBetter: HeldFold? = null

        fun feeWithoutChange(): Long = checkedAddClamped(
            KaspaMass.calculateFee(
                KaspaMass.calculateMass(
                    numInputs = selectedUtxos.size,
                    outputScriptLens = listOf(recipientScriptLen),
                    payloadSize = payloadSize,
                    sigScriptLens = KaspaMass.sigScriptLensFor(selectedUtxos.size, signatureScriptSize)
                ),
                feeRateSompiPerGram
            ),
            extraFeeSompi
        )

        for (utxo in utxos.sortedByDescending { it.utxoEntry.amount }) {
            if (foldIfNothingBetter != null && selectedUtxos.size >= MAX_INPUTS_PER_TRANSACTION) break
            selectedUtxos.add(utxo)
            totalSelected = UtxoMath.add(totalSelected, utxo.utxoEntry.amount)

            val mass = KaspaMass.calculateMass(
                numInputs = selectedUtxos.size,
                outputScriptLens = outputScriptLens,
                payloadSize = payloadSize,
                sigScriptLens = KaspaMass.sigScriptLensFor(selectedUtxos.size, signatureScriptSize)
            )
            estimatedFee = checkedAddClamped(KaspaMass.calculateFee(mass, feeRateSompiPerGram), extraFeeSompi)
            val requiredWithChange = safeRequired(amountSompi, estimatedFee)

            if (requiredWithChange <= UtxoMath.MAX_SOMPI && totalSelected >= requiredWithChange) {
                val change = totalSelected - requiredWithChange
                val inputAmounts = selectedUtxos.map { it.utxoEntry.amount }
                if (amountSompi <= 0 || KaspaMass.fitsStorageMass(inputAmounts, listOf(amountSompi, change))) {
                    foldIfNothingBetter = null
                    storageMassBlocked = false
                    break
                }
                if (changeIsKeptOrFoldable(inputAmounts, listOf(amountSompi), change)) {
                    val feeNoChg = feeWithoutChange()
                    val reqNoChg = safeRequired(amountSompi, feeNoChg)
                    if (reqNoChg <= UtxoMath.MAX_SOMPI && totalSelected >= reqNoChg && (totalSelected - reqNoChg) <= estimatedFee) {
                        foldIfNothingBetter = null
                        storageMassBlocked = false
                        break
                    }
                    if (foldIfNothingBetter == null) foldIfNothingBetter = HeldFold(selectedUtxos.size, totalSelected, estimatedFee)
                    continue
                }
                storageMassBlocked = true
            } else if (amountSompi > 0) {
                val feeNoChange = feeWithoutChange()
                val requiredNoChange = safeRequired(amountSompi, feeNoChange)
                if (requiredNoChange <= UtxoMath.MAX_SOMPI && totalSelected >= requiredNoChange) {
                    val leftover = totalSelected - requiredNoChange
                    if (leftover <= MAX_FOLDED_CHANGE_SOMPI &&
                        KaspaMass.fitsStorageMass(selectedUtxos.map { it.utxoEntry.amount }, listOf(amountSompi))
                    ) {
                        estimatedFee = feeNoChange
                        changeOutputPriced = false
                        foldIfNothingBetter = null
                        storageMassBlocked = false
                        break
                    }
                    storageMassBlocked = true
                }
            }
        }

        foldIfNothingBetter?.let { fold ->
            selectedUtxos.subList(fold.inputCount, selectedUtxos.size).clear()
            totalSelected = fold.total
            estimatedFee = fold.fee
            changeOutputPriced = true
            storageMassBlocked = false
        }

        val finalAmount = amountSompi
        val requiredAmount = safeRequired(finalAmount, estimatedFee)
        val changeAmount = if (requiredAmount <= UtxoMath.MAX_SOMPI && totalSelected >= requiredAmount) {
            totalSelected - requiredAmount
        } else {
            -1L
        }

        return SelectionResult(
            selectedUtxos = selectedUtxos,
            totalSelected = totalSelected,
            estimatedFee = estimatedFee,
            finalAmount = finalAmount,
            changeAmount = changeAmount,
            requiredAmount = requiredAmount,
            storageMassBlocked = storageMassBlocked,
            changeOutputPriced = changeOutputPriced
        )
    }

    fun selectManualUtxosAndCalculateFee(
        utxos: List<UtxoEntry>,
        amountSompi: Long,
        feeRateSompiPerGram: Long,
        recipientScriptLen: Int,
        changeScriptLen: Int,
        payloadBytes: ByteArray? = null,
        extraFeeSompi: Long = 0L,
        signatureScriptSize: Int = KaspaMass.SCHNORR_SIGNATURE_SCRIPT_LEN
    ): SelectionResult {
        val totalSelected = UtxoMath.total(utxos.map { it.utxoEntry.amount })
        val outputScriptLens = if (amountSompi > 0) listOf(recipientScriptLen, changeScriptLen) else listOf(changeScriptLen)
        val mass = KaspaMass.calculateMass(
            numInputs = utxos.size,
            outputScriptLens = outputScriptLens,
            payloadSize = payloadBytes?.size ?: 0,
            sigScriptLens = KaspaMass.sigScriptLensFor(utxos.size, signatureScriptSize)
        )
        var estimatedFee = checkedAddClamped(KaspaMass.calculateFee(mass, feeRateSompiPerGram), extraFeeSompi)
        var changeOutputPriced = true
        val requiredWithChange = safeRequired(amountSompi, estimatedFee)
        if (amountSompi > 0 && (requiredWithChange > UtxoMath.MAX_SOMPI || totalSelected < requiredWithChange)) {
            val feeNoChange = checkedAddClamped(
                KaspaMass.calculateFee(
                    KaspaMass.calculateMass(
                        numInputs = utxos.size,
                        outputScriptLens = listOf(recipientScriptLen),
                        payloadSize = payloadBytes?.size ?: 0,
                        sigScriptLens = KaspaMass.sigScriptLensFor(utxos.size, signatureScriptSize)
                    ),
                    feeRateSompiPerGram
                ),
                extraFeeSompi
            )
            val reqNoChange = safeRequired(amountSompi, feeNoChange)
            if (reqNoChange <= UtxoMath.MAX_SOMPI && totalSelected >= reqNoChange) {
                estimatedFee = feeNoChange
                changeOutputPriced = false
            }
        }

        val finalAmount = amountSompi
        val requiredAmount = safeRequired(finalAmount, estimatedFee)
        val changeAmount = if (requiredAmount <= UtxoMath.MAX_SOMPI && totalSelected >= requiredAmount) {
            totalSelected - requiredAmount
        } else {
            -1L
        }
        val storageMassBlocked = finalAmount > 0 && totalSelected >= requiredAmount && changeAmount >= 0 &&
            !changeIsKeptOrFoldable(utxos.map { it.utxoEntry.amount }, listOf(finalAmount), changeAmount)

        return SelectionResult(
            selectedUtxos = utxos,
            totalSelected = totalSelected,
            estimatedFee = estimatedFee,
            finalAmount = finalAmount,
            changeAmount = changeAmount,
            requiredAmount = requiredAmount,
            storageMassBlocked = storageMassBlocked,
            changeOutputPriced = changeOutputPriced
        )
    }
}
