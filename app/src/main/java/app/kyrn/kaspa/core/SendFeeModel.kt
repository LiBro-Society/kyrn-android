package app.kyrn.kaspa.core

object SendFeeModel {
    const val STANDARD_SCRIPT_LEN = KaspaScriptBuilder.P2PK_SCHNORR_SCRIPT_LEN
    const val P2SH_SCRIPT_LEN = KaspaScriptBuilder.P2SH_SCRIPT_LEN
    private const val MAX_SETTLE_ITERATIONS = 16

    fun extraFee(baseFeeSompi: Long, feeMultiplier: Long, customExtraFeeSompi: Long?): Long {
        if (customExtraFeeSompi != null) return customExtraFeeSompi.coerceAtLeast(0L)
        if (baseFeeSompi <= 0L || feeMultiplier <= 1L) return 0L
        return KaspaMass.saturatingMultiply(baseFeeSompi, feeMultiplier - 1L)
    }

    fun largestSpendable(
        utxos: List<UtxoEntry>,
        maxInputs: Int = KaspaUtxoSelector.MAX_INPUTS_PER_TRANSACTION
    ): List<UtxoEntry> {
        if (utxos.size <= maxInputs) return utxos
        return utxos.sortedByDescending { it.utxoEntry.amount }.take(maxInputs.coerceAtLeast(0))
    }

    fun baseFee(
        inputCount: Int,
        feeRateSompiPerGram: Long,
        payloadSize: Int = 0,
        recipientScriptLen: Int = STANDARD_SCRIPT_LEN,
        changeScriptLen: Int = STANDARD_SCRIPT_LEN,
        signatureScriptSize: Int = KaspaMass.SCHNORR_SIGNATURE_SCRIPT_LEN
    ): Long {
        val inputs = inputCount.coerceAtLeast(1)
        val mass = KaspaMass.calculateMass(
            numInputs = inputs,
            outputScriptLens = listOf(recipientScriptLen, changeScriptLen),
            payloadSize = payloadSize,
            sigScriptLens = KaspaMass.sigScriptLensFor(inputs, signatureScriptSize)
        )
        return KaspaMass.calculateFee(mass, feeRateSompiPerGram)
    }

    fun maxAfterFees(
        totalSompi: Long,
        inputCount: Int,
        feeRateSompiPerGram: Long,
        feeMultiplier: Long = 1L,
        customExtraFeeSompi: Long? = null,
        payloadSize: Int = 0,
        signatureScriptSize: Int = KaspaMass.SCHNORR_SIGNATURE_SCRIPT_LEN
    ): Long {
        if (totalSompi <= 0L) return 0L
        val base = baseFee(inputCount, feeRateSompiPerGram, payloadSize, signatureScriptSize = signatureScriptSize)
        val extra = extraFee(base, feeMultiplier, customExtraFeeSompi)
        val totalFee = KaspaMass.saturatingAdd(base, extra)
        return if (totalSompi > totalFee) totalSompi - totalFee else 0L
    }

    data class Preview(
        val utxos: List<UtxoEntry>,
        val baseFeeSompi: Long,
        val extraFeeSompi: Long,
        val foldedChangeSompi: Long = 0L,
        val storageMassBlocked: Boolean = false
    ) {
        val totalFeeSompi: Long
            get() = KaspaMass.saturatingAdd(baseFeeSompi, extraFeeSompi)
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
        if (amountSompi <= 0L || utxos.isEmpty()) return null
        var currentExtra = customExtraFeeSompi?.coerceAtLeast(0L) ?: 0L
        var settled: Preview? = null

        repeat(MAX_SETTLE_ITERATIONS) {
            val selection = try {
                KaspaUtxoSelector.selectUtxosAndCalculateFee(
                    utxos = utxos,
                    amountSompi = amountSompi,
                    feeRateSompiPerGram = feeRateSompiPerGram,
                    payloadBytes = null,
                    recipientScriptLen = recipientScriptLen,
                    changeScriptLen = changeScriptLen,
                    extraFeeSompi = currentExtra,
                    signatureScriptSize = signatureScriptSize
                )
            } catch (_: IllegalStateException) {
                return null
            }

            if (selection.totalSelected < selection.requiredAmount || selection.estimatedFee < currentExtra) {
                return null
            }
            val base = selection.estimatedFee - currentExtra
            val candidate = Preview(
                utxos = selection.selectedUtxos,
                baseFeeSompi = base,
                extraFeeSompi = currentExtra,
                foldedChangeSompi = selection.foldedChangeSompi,
                storageMassBlocked = selection.storageMassBlocked
            )
            settled = candidate
            val nextExtra = extraFee(base, feeMultiplier, customExtraFeeSompi)
            if (nextExtra == currentExtra) return candidate
            currentExtra = nextExtra
        }
        return settled
    }
}
