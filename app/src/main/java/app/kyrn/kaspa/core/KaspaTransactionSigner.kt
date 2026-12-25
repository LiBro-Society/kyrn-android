package app.kyrn.kaspa.core

import java.io.ByteArrayOutputStream

object KaspaTransactionSigner {
    private val KEY_SIGNING_HASH = "TransactionSigningHash".toByteArray(Charsets.US_ASCII)
    private const val SIGHASH_ALL: Byte = 0x01
    private const val OP_PUSH_65: Byte = 0x41

    @Volatile
    internal var signDigestForTests: ((ByteArray, ByteArray) -> ByteArray)? = null

    class OutputCovenant(val authorizingInput: Int, val covenantId: ByteArray) {
        init {
            require(authorizingInput in 0..0xffff) { "Invalid covenant authorizingInput: $authorizingInput" }
            require(covenantId.size == 32) { "Covenant ID must be 32 bytes" }
        }
    }

    private class ReusedSighashComponents(
        val previousOutputsHash: ByteArray,
        val sequencesHash: ByteArray,
        val sigOpCountsHash: ByteArray?,
        val outputsHash: ByteArray,
        val subnetworkBytes: ByteArray,
        val payloadHash: ByteArray
    )

    fun signTransaction(
        rawTx: RawTransaction,
        utxos: List<UtxoEntry>,
        privateKey: ByteArray,
        covenants: List<OutputCovenant?> = emptyList()
    ): RawTransaction {
        require(rawTx.inputs.isNotEmpty()) { "Transaction must have at least one input" }
        require(utxos.size == rawTx.inputs.size) { "Input/UTXO count mismatch" }
        require(rawTx.version in 0..0xffff) { "Invalid transaction version: ${rawTx.version}" }

        val pubKeyXOnly = Schnorr.publicKeyXOnly(privateKey)
        val reused = precomputeReused(rawTx, covenants)

        val signedInputs = rawTx.inputs.mapIndexed { index, input ->
            val utxo = utxos[index]
            require(
                utxo.outpoint.transactionId.equals(input.previousOutpoint.transactionId, ignoreCase = true) &&
                    utxo.outpoint.index == input.previousOutpoint.index
            ) { "UTXO outpoint mismatch at input $index" }
            val spk = utxo.utxoEntry.scriptPublicKey
            val sighash = calculateSighashWithReused(
                tx = rawTx,
                inputIndex = index,
                amount = utxo.utxoEntry.amount,
                scriptPublicKey = spk.scriptPublicKey,
                scriptPublicKeyVersion = spk.version ?: 0,
                reused = reused
            )
            val signature = signDigestForTests?.invoke(sighash, privateKey)
                ?: Schnorr.sign(sighash, privateKey)
            check(signature.size == 64 && Schnorr.verify(sighash, signature, pubKeyXOnly)) {
                "Signed signature failed verification for input $index"
            }

            val sigScript = ByteArray(KaspaMass.SCHNORR_SIGNATURE_SCRIPT_LEN)
            sigScript[0] = OP_PUSH_65
            signature.copyInto(sigScript, 1)
            sigScript[65] = SIGHASH_ALL
            input.copy(signatureScript = KaspaScriptBuilder.encodeHex(sigScript))
        }
        return rawTx.copy(inputs = signedInputs)
    }

    internal fun calculateSighash(
        tx: RawTransaction,
        inputIndex: Int,
        amount: Long,
        scriptPublicKey: String,
        covenants: List<OutputCovenant?> = emptyList(),
        scriptPublicKeyVersion: Int = 0
    ): ByteArray {
        require(inputIndex in tx.inputs.indices) { "Input index out of bounds: $inputIndex" }
        val reused = precomputeReused(tx, covenants)
        return calculateSighashWithReused(
            tx = tx,
            inputIndex = inputIndex,
            amount = amount,
            scriptPublicKey = scriptPublicKey,
            scriptPublicKeyVersion = scriptPublicKeyVersion,
            reused = reused
        )
    }

    private fun precomputeReused(
        tx: RawTransaction,
        covenants: List<OutputCovenant?>
    ): ReusedSighashComponents {
        if (tx.version == 0) {
            require(covenants.all { it == null }) { "Version 0 transactions cannot carry output covenants" }
        }
        if (covenants.isNotEmpty()) {
            require(covenants.size == tx.outputs.size) {
                "Covenant list size (${covenants.size}) must match output count (${tx.outputs.size})"
            }
        }
        val isV1 = tx.version >= 1

        val prevOutsBuf = ByteArrayOutputStream(tx.inputs.size * 36)
        val sequencesBuf = ByteArrayOutputStream(tx.inputs.size * 8)
        val sigOpsBuf = if (!isV1) ByteArrayOutputStream(tx.inputs.size) else null

        for (input in tx.inputs) {
            val prevTxId = KaspaScriptBuilder.decodeStrictHex(input.previousOutpoint.transactionId, "outpoint txid")
            require(prevTxId.size == 32) { "Outpoint transactionId must be 32 bytes" }
            require(input.previousOutpoint.index >= 0) { "Outpoint index must be non-negative" }
            prevOutsBuf.write(prevTxId)
            KaspaTransactionId.writeU32Le(prevOutsBuf, input.previousOutpoint.index)
            KaspaTransactionId.writeU64Le(sequencesBuf, input.sequence)
            if (sigOpsBuf != null) {
                require(input.sigOpCount in 0..0xff) { "Invalid sigOpCount: ${input.sigOpCount}" }
                sigOpsBuf.write(input.sigOpCount and 0xff)
            }
        }

        val outputsBuf = ByteArrayOutputStream(tx.outputs.size * 64)
        tx.outputs.forEachIndexed { outputIndex, output ->
            require(output.amount >= 0L) { "Output amount must be non-negative" }
            require(output.scriptPublicKey.version in 0..0xffff) { "Invalid output scriptPublicKey version" }
            val outScript = KaspaScriptBuilder.decodeStrictHex(output.scriptPublicKey.scriptPublicKey, "output scriptPublicKey")
            KaspaTransactionId.writeU64Le(outputsBuf, output.amount)
            KaspaTransactionId.writeU16Le(outputsBuf, output.scriptPublicKey.version)
            KaspaTransactionId.writeVarBytes(outputsBuf, outScript)
            if (isV1) {
                val covenant = covenants.getOrNull(outputIndex)
                if (covenant != null) {
                    outputsBuf.write(1)
                    KaspaTransactionId.writeU16Le(outputsBuf, covenant.authorizingInput)
                    outputsBuf.write(covenant.covenantId)
                } else {
                    outputsBuf.write(0)
                }
            }
        }

        val subnetworkBytes = KaspaScriptBuilder.decodeStrictHex(tx.subnetworkId, "subnetworkId")
        require(subnetworkBytes.size == 20) { "subnetworkId must be 20 bytes" }
        val payloadBytes = tx.payload?.let { KaspaScriptBuilder.decodeStrictHex(it, "payload") } ?: ByteArray(0)
        val isNative = subnetworkBytes.all { it == 0.toByte() }
        val payloadHash = if (isNative && payloadBytes.isEmpty()) {
            ByteArray(32)
        } else {
            val payloadBuf = ByteArrayOutputStream(8 + payloadBytes.size)
            KaspaTransactionId.writeVarBytes(payloadBuf, payloadBytes)
            signingBlake2b(payloadBuf.toByteArray())
        }

        return ReusedSighashComponents(
            previousOutputsHash = signingBlake2b(prevOutsBuf.toByteArray()),
            sequencesHash = signingBlake2b(sequencesBuf.toByteArray()),
            sigOpCountsHash = sigOpsBuf?.let { signingBlake2b(it.toByteArray()) },
            outputsHash = signingBlake2b(outputsBuf.toByteArray()),
            subnetworkBytes = subnetworkBytes,
            payloadHash = payloadHash
        )
    }

    private fun calculateSighashWithReused(
        tx: RawTransaction,
        inputIndex: Int,
        amount: Long,
        scriptPublicKey: String,
        scriptPublicKeyVersion: Int,
        reused: ReusedSighashComponents
    ): ByteArray {
        require(amount >= 0L) { "Input amount must be non-negative" }
        require(scriptPublicKeyVersion in 0..0xffff) { "Invalid input scriptPublicKey version" }

        val isV1 = tx.version >= 1
        val input = tx.inputs[inputIndex]
        val prevTxId = KaspaScriptBuilder.decodeStrictHex(input.previousOutpoint.transactionId, "outpoint txid")
        require(prevTxId.size == 32) { "Outpoint transactionId must be 32 bytes" }
        val spkBytes = KaspaScriptBuilder.decodeStrictHex(scriptPublicKey, "input scriptPublicKey")

        val preimage = ByteArrayOutputStream(320 + spkBytes.size)
        KaspaTransactionId.writeU16Le(preimage, tx.version)
        preimage.write(reused.previousOutputsHash)
        preimage.write(reused.sequencesHash)
        if (!isV1) {
            preimage.write(reused.sigOpCountsHash!!)
        }

        preimage.write(prevTxId)
        KaspaTransactionId.writeU32Le(preimage, input.previousOutpoint.index)
        KaspaTransactionId.writeU16Le(preimage, scriptPublicKeyVersion)
        KaspaTransactionId.writeVarBytes(preimage, spkBytes)
        KaspaTransactionId.writeU64Le(preimage, amount)
        KaspaTransactionId.writeU64Le(preimage, input.sequence)
        if (!isV1) {
            require(input.sigOpCount in 0..0xff) { "Invalid sigOpCount: ${input.sigOpCount}" }
            preimage.write(input.sigOpCount and 0xff)
        }

        preimage.write(reused.outputsHash)
        KaspaTransactionId.writeU64Le(preimage, tx.lockTime)
        preimage.write(reused.subnetworkBytes)
        KaspaTransactionId.writeU64Le(preimage, tx.gas)
        preimage.write(reused.payloadHash)
        preimage.write(SIGHASH_ALL.toInt() and 0xff)

        return signingBlake2b(preimage.toByteArray())
    }

    private fun signingBlake2b(data: ByteArray): ByteArray =
        KaspaTransactionId.keyedBlake2b256(KEY_SIGNING_HASH, data)
}
