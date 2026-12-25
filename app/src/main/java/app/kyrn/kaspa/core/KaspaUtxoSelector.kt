package app.kyrn.kaspa.core

object KaspaUtxoSelector {
    const val MAX_INPUTS_PER_TRANSACTION = 80
    const val MAX_FOLDED_CHANGE_SOMPI = 10_000_000L

    const val NOT_ENOUGH_FOR_AMOUNT_AND_FEE_MESSAGE =
        "Not enough here to send this amount and pay the network fee. Lower the amount, or use Max."

    const val SMALL_SEND_MASS_MESSAGE =
        "This amount can't be sent from these coins without giving most of the change away as a network fee. Try a slightly larger amount."

    fun changeIsKeptOrFoldable(
        inputAmounts: List<Long>,
        recipientAmounts: List<Long>,
        changeAmount: Long
    ): Boolean {
        if (changeAmount < 0L) return false
        if (KaspaMass.fitsStorageMass(inputAmounts, recipientAmounts + changeAmount)) return true
        if (changeAmount > MAX_FOLDED_CHANGE_SOMPI) return false
        return recipientAmounts.isEmpty() || KaspaMass.fitsStorageMass(inputAmounts, recipientAmounts)
    }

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
                if (changeAmount <= 0L || changeAmount > MAX_FOLDED_CHANGE_SOMPI) return 0L
                if (!changeOutputPriced) return changeAmount
                val recipients = if (finalAmount > 0L) listOf(finalAmount) else emptyList()
                val inputAmounts = selectedUtxos.map { it.utxoEntry.amount }
                val keepsChange = KaspaMass.fitsStorageMass(inputAmounts, recipients + changeAmount)
                return if (keepsChange) 0L else changeAmount
            }
    }

    private data class FoldFallback(
        val inputCount: Int,
        val totalSelected: Long,
        val estimatedFee: Long
    )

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
        val cleanExtraFee = extraFeeSompi.coerceAtLeast(0L)
        val payloadLen = payloadBytes?.size ?: 0
        val twoOutputLens = if (amountSompi > 0L) {
            listOf(recipientScriptLen, changeScriptLen)
        } else {
            listOf(changeScriptLen)
        }
        val singleOutputLens = listOf(recipientScriptLen)

        val sorted = utxos.sortedByDescending { it.utxoEntry.amount }
        val picked = ArrayList<UtxoEntry>(minOf(sorted.size, MAX_INPUTS_PER_TRANSACTION))
        var runningTotal = 0L
        var currentFee = 0L
        var massBlocked = false
        var pricedWithChange = true
        var fallback: FoldFallback? = null

        fun computeFee(inputCount: Int, scriptLens: List<Int>): Long {
            val mass = KaspaMass.calculateMass(
                numInputs = inputCount,
                outputScriptLens = scriptLens,
                payloadSize = payloadLen,
                sigScriptLens = KaspaMass.sigScriptLensFor(inputCount, signatureScriptSize)
            )
            return KaspaMass.saturatingAdd(KaspaMass.calculateFee(mass, feeRateSompiPerGram), cleanExtraFee)
        }

        for (coin in sorted) {
            if (fallback != null && picked.size >= MAX_INPUTS_PER_TRANSACTION) break
            picked.add(coin)
            runningTotal = UtxoMath.add(runningTotal, coin.utxoEntry.amount)
            currentFee = computeFee(picked.size, twoOutputLens)

            val requiredTwoOut = checkedRequired(amountSompi, currentFee)
            if (requiredTwoOut <= UtxoMath.MAX_SOMPI && runningTotal >= requiredTwoOut) {
                val change = runningTotal - requiredTwoOut
                val inAmounts = picked.map { it.utxoEntry.amount }
                if (amountSompi <= 0L || KaspaMass.fitsStorageMass(inAmounts, listOf(amountSompi, change))) {
                    fallback = null
                    massBlocked = false
                    break
                }
                if (changeIsKeptOrFoldable(inAmounts, listOf(amountSompi), change)) {
                    val feeSingleOut = computeFee(picked.size, singleOutputLens)
                    val reqSingleOut = checkedRequired(amountSompi, feeSingleOut)
                    if (reqSingleOut <= UtxoMath.MAX_SOMPI &&
                        runningTotal >= reqSingleOut &&
                        (runningTotal - reqSingleOut) <= currentFee
                    ) {
                        fallback = null
                        massBlocked = false
                        break
                    }
                    if (fallback == null) {
                        fallback = FoldFallback(picked.size, runningTotal, currentFee)
                    }
                    continue
                }
                massBlocked = true
            } else if (amountSompi > 0L) {
                val feeSingleOut = computeFee(picked.size, singleOutputLens)
                val reqSingleOut = checkedRequired(amountSompi, feeSingleOut)
                if (reqSingleOut <= UtxoMath.MAX_SOMPI && runningTotal >= reqSingleOut) {
                    val leftover = runningTotal - reqSingleOut
                    val inAmounts = picked.map { it.utxoEntry.amount }
                    if (leftover <= MAX_FOLDED_CHANGE_SOMPI &&
                        KaspaMass.fitsStorageMass(inAmounts, listOf(amountSompi))
                    ) {
                        currentFee = feeSingleOut
                        pricedWithChange = false
                        fallback = null
                        massBlocked = false
                        break
                    }
                    massBlocked = true
                }
            }
        }

        if (fallback != null) {
            picked.subList(fallback.inputCount, picked.size).clear()
            runningTotal = fallback.totalSelected
            currentFee = fallback.estimatedFee
            pricedWithChange = true
            massBlocked = false
        }

        val required = checkedRequired(amountSompi, currentFee)
        val change = if (required <= UtxoMath.MAX_SOMPI && runningTotal >= required) {
            runningTotal - required
        } else {
            -1L
        }

        return SelectionResult(
            selectedUtxos = picked,
            totalSelected = runningTotal,
            estimatedFee = currentFee,
            finalAmount = amountSompi,
            changeAmount = change,
            requiredAmount = required,
            storageMassBlocked = massBlocked,
            changeOutputPriced = pricedWithChange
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
        val cleanExtraFee = extraFeeSompi.coerceAtLeast(0L)
        val payloadLen = payloadBytes?.size ?: 0
        val total = UtxoMath.total(utxos.map { it.utxoEntry.amount })
        val twoOutputLens = if (amountSompi > 0L) {
            listOf(recipientScriptLen, changeScriptLen)
        } else {
            listOf(changeScriptLen)
        }

        val sigLens = KaspaMass.sigScriptLensFor(utxos.size, signatureScriptSize)
        val twoOutMass = KaspaMass.calculateMass(
            numInputs = utxos.size,
            outputScriptLens = twoOutputLens,
            payloadSize = payloadLen,
            sigScriptLens = sigLens
        )
        var fee = KaspaMass.saturatingAdd(KaspaMass.calculateFee(twoOutMass, feeRateSompiPerGram), cleanExtraFee)
        var pricedWithChange = true

        val requiredTwoOut = checkedRequired(amountSompi, fee)
        if (amountSompi > 0L && (requiredTwoOut > UtxoMath.MAX_SOMPI || total < requiredTwoOut)) {
            val singleOutMass = KaspaMass.calculateMass(
                numInputs = utxos.size,
                outputScriptLens = listOf(recipientScriptLen),
                payloadSize = payloadLen,
                sigScriptLens = sigLens
            )
            val feeSingleOut = KaspaMass.saturatingAdd(
                KaspaMass.calculateFee(singleOutMass, feeRateSompiPerGram),
                cleanExtraFee
            )
            val reqSingleOut = checkedRequired(amountSompi, feeSingleOut)
            if (reqSingleOut <= UtxoMath.MAX_SOMPI && total >= reqSingleOut) {
                fee = feeSingleOut
                pricedWithChange = false
            }
        }

        val required = checkedRequired(amountSompi, fee)
        val change = if (required <= UtxoMath.MAX_SOMPI && total >= required) {
            total - required
        } else {
            -1L
        }
        val massBlocked = amountSompi > 0L &&
            total >= required &&
            change >= 0L &&
            !changeIsKeptOrFoldable(utxos.map { it.utxoEntry.amount }, listOf(amountSompi), change)

        return SelectionResult(
            selectedUtxos = utxos,
            totalSelected = total,
            estimatedFee = fee,
            finalAmount = amountSompi,
            changeAmount = change,
            requiredAmount = required,
            storageMassBlocked = massBlocked,
            changeOutputPriced = pricedWithChange
        )
    }

    private fun checkedRequired(amountSompi: Long, feeSompi: Long): Long {
        if (amountSompi < 0L || feeSompi < 0L || feeSompi > UtxoMath.MAX_SOMPI) return Long.MAX_VALUE
        val total = KaspaMass.saturatingAdd(amountSompi, feeSompi)
        return if (total > UtxoMath.MAX_SOMPI) Long.MAX_VALUE else total
    }
}
