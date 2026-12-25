package app.kyrn.kaspa.core

object KaspaMass {
    private const val MASS_PER_TX_BYTE = 1L
    private const val MASS_PER_SCRIPT_PUB_KEY_BYTE = 10L
    private const val MASS_PER_SIG_OP = 1_000L

    const val MINIMUM_FEE_RATE_SOMPI_PER_GRAM = 100L
    const val MAX_NORMAL_FEE_RATE_SOMPI_PER_GRAM = MINIMUM_FEE_RATE_SOMPI_PER_GRAM * 10L
    const val MAX_ABSOLUTE_FEE_RATE_SOMPI_PER_GRAM = MINIMUM_FEE_RATE_SOMPI_PER_GRAM * 1_000L

    const val SCHNORR_SIGNATURE_SCRIPT_LEN = 66
    const val MAX_STANDARD_MASS = 100_000L

    private const val STORAGE_MASS_PARAMETER = 100_000_000L * 10_000L

    private const val HEADER_AND_TRAILER_BYTES =
        2L +
        8L +
        8L +
        8L +
        20L +
        8L +
        32L +
        8L

    private const val INPUT_FIXED_BYTES =
        32L +
        4L +
        8L +
        8L

    private const val OUTPUT_FIXED_BYTES =
        8L +
        2L +
        8L

    fun sigScriptLensFor(numInputs: Int, signatureScriptSize: Int): List<Long>? {
        if (signatureScriptSize == SCHNORR_SIGNATURE_SCRIPT_LEN) return null
        return List(numInputs.coerceAtLeast(0)) { signatureScriptSize.coerceAtLeast(0).toLong() }
    }

    fun calculateMass(
        numInputs: Int,
        outputScriptLens: List<Int>,
        payloadSize: Int,
        sigOpCountPerInput: Int = 1,
        sigScriptLens: List<Long>? = null,
        txVersion: Int = 0,
        covenantOutputCount: Int = 0
    ): Long {
        require(txVersion == 0) {
            "Toccata v1 compute-budget script mass is not yet modeled (got txVersion=$txVersion)"
        }
        require(numInputs >= 0) { "Negative input count" }
        require(payloadSize >= 0) { "Negative payload size" }
        require(sigOpCountPerInput >= 0) { "Negative sigOpCount" }
        require(covenantOutputCount == 0) {
            "Version 0 transactions cannot carry covenanted outputs"
        }
        if (sigScriptLens != null) {
            require(sigScriptLens.size == numInputs) { "sigScriptLens size must match numInputs" }
        }

        val totalSigScriptBytes = if (sigScriptLens != null) {
            var acc = 0L
            for (len in sigScriptLens) {
                require(len >= 0L) { "Negative signature script length" }
                acc = saturatingAdd(acc, len)
            }
            acc
        } else {
            saturatingMultiply(numInputs.toLong(), SCHNORR_SIGNATURE_SCRIPT_LEN.toLong())
        }

        var serializedBytes = HEADER_AND_TRAILER_BYTES
        serializedBytes = saturatingAdd(serializedBytes, saturatingMultiply(numInputs.toLong(), INPUT_FIXED_BYTES))
        serializedBytes = saturatingAdd(serializedBytes, totalSigScriptBytes)
        serializedBytes = saturatingAdd(serializedBytes, payloadSize.toLong())

        var scriptPubKeyMass = 0L
        for (scriptLen in outputScriptLens) {
            require(scriptLen >= 0) { "Negative output script length" }
            val outBytes = OUTPUT_FIXED_BYTES + scriptLen.toLong()
            serializedBytes = saturatingAdd(serializedBytes, outBytes)
            val spkMass = saturatingMultiply(2L + scriptLen.toLong(), MASS_PER_SCRIPT_PUB_KEY_BYTE)
            scriptPubKeyMass = saturatingAdd(scriptPubKeyMass, spkMass)
        }

        val sigOpMass = saturatingMultiply(
            saturatingMultiply(numInputs.toLong(), sigOpCountPerInput.toLong()),
            MASS_PER_SIG_OP
        )
        val byteMass = saturatingMultiply(serializedBytes, MASS_PER_TX_BYTE)
        val computeMass = saturatingAdd(saturatingAdd(byteMass, scriptPubKeyMass), sigOpMass)
        val toccataByteFloor = saturatingMultiply(serializedBytes, 2L)
        return maxOf(computeMass, toccataByteFloor)
    }

    fun calculateFee(mass: Long, quotedFeeRateSompiPerGram: Long?): Long {
        if (mass <= 0L) return 0L
        val effectiveRate = maxOf(
            MINIMUM_FEE_RATE_SOMPI_PER_GRAM,
            quotedFeeRateSompiPerGram ?: MINIMUM_FEE_RATE_SOMPI_PER_GRAM
        )
        return saturatingMultiply(mass, effectiveRate)
    }

    fun storageMass(inputAmounts: List<Long>, outputAmounts: List<Long>): Long {
        if (outputAmounts.isEmpty()) return 0L
        val harmonicOuts = harmonicSum(outputAmounts)
        if (inputAmounts.isEmpty()) return harmonicOuts

        val useHarmonicInputs = outputAmounts.size == 1 ||
            inputAmounts.size == 1 ||
            (inputAmounts.size == 2 && outputAmounts.size == 2)

        val inputTerm = if (useHarmonicInputs) {
            harmonicSum(inputAmounts)
        } else {
            var sumIns = 0L
            for (amt in inputAmounts) {
                sumIns = saturatingAdd(sumIns, amt.coerceAtLeast(0L))
            }
            val meanIn = (sumIns / inputAmounts.size.toLong()).coerceAtLeast(1L)
            saturatingMultiply(inputAmounts.size.toLong(), STORAGE_MASS_PARAMETER / meanIn)
        }

        return if (harmonicOuts > inputTerm) harmonicOuts - inputTerm else 0L
    }

    fun fitsStorageMass(inputAmounts: List<Long>, outputAmounts: List<Long>): Boolean {
        if (inputAmounts.isEmpty() || outputAmounts.isEmpty()) return false
        if (inputAmounts.any { it <= 0L } || outputAmounts.any { it <= 0L }) return false
        return storageMass(inputAmounts, outputAmounts) <= MAX_STANDARD_MASS
    }

    private fun harmonicSum(amounts: List<Long>): Long {
        var acc = 0L
        for (amount in amounts) {
            val denom = amount.coerceAtLeast(1L)
            acc = saturatingAdd(acc, STORAGE_MASS_PARAMETER / denom)
        }
        return acc
    }

    internal fun saturatingAdd(a: Long, b: Long): Long = try {
        Math.addExact(a, b)
    } catch (_: ArithmeticException) {
        if (b >= 0L) Long.MAX_VALUE else Long.MIN_VALUE
    }

    internal fun saturatingMultiply(a: Long, b: Long): Long {
        if (a == 0L || b == 0L) return 0L
        return try {
            Math.multiplyExact(a, b)
        } catch (_: ArithmeticException) {
            if ((a > 0L) == (b > 0L)) Long.MAX_VALUE else Long.MIN_VALUE
        }
    }
}
