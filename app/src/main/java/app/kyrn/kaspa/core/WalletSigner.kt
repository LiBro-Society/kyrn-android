package app.kyrn.kaspa.core

import app.kyrn.kaspa.SendFeeCheck

class WalletSigningInvariantException(message: String) : IllegalStateException(message)

object WalletSigner {
    data class KaspaSignRequest(
        val rawTx: RawTransaction,
        val inputUtxos: List<UtxoEntry>,
        val recipientAddress: String,
        val expectedRecipientAmountSompi: Long,
        val expectedFromAddress: String? = null,
        val expectedFeeSompi: Long? = null,
        val maxFeeRateSompiPerGram: Long = KaspaMass.MAX_NORMAL_FEE_RATE_SOMPI_PER_GRAM,
        val maxFeeMarginSompi: Long = SendFeeCheck.REVIEW_FEE_MARGIN_SOMPI,
        val allowFoldedChange: Boolean = false,
        val expectedPayloadHex: String? = null
    )

    fun deriveOwnP2pkAddress(privateKey: ByteArray, prefix: String = KaspaAddress.MAINNET_PREFIX): String {
        val pubXOnly = Schnorr.publicKeyXOnly(privateKey)
        return KaspaAddress.encode(prefix, KaspaAddress.VERSION_PUBKEY_SCHNORR, pubXOnly)
    }

    fun deriveOwnKip22P2shAddress(privateKey: ByteArray, prefix: String = KaspaAddress.MAINNET_PREFIX): String {
        val pubXOnly = Schnorr.publicKeyXOnly(privateKey)
        return KaspaScriptBuilder.kip22P2shAddress(pubXOnly, prefix)
    }

    fun signKaspaPayment(request: KaspaSignRequest, privateKey: ByteArray): RawTransaction {
        val pubXOnly = try {
            Schnorr.publicKeyXOnly(privateKey)
        } catch (e: IllegalArgumentException) {
            throw WalletSigningInvariantException("Invalid signing key: ${e.message}")
        }
        val ownAddress = KaspaAddress.encode(
            KaspaAddress.MAINNET_PREFIX,
            KaspaAddress.VERSION_PUBKEY_SCHNORR,
            pubXOnly
        )
        val ownP2pkScriptHex = KaspaScriptBuilder.p2pkSchnorrScriptHex(pubXOnly)

        request.expectedFromAddress?.let { expected ->
            if (!ownAddress.equals(expected.trim(), ignoreCase = true)) {
                throw WalletSigningInvariantException("Signing key does not match expected wallet address")
            }
        }

        val tx = request.rawTx
        val utxos = request.inputUtxos
        if (tx.version != 0) {
            throw WalletSigningInvariantException("Unsupported Kaspa transaction version: ${tx.version}")
        }
        if (tx.gas != 0L) {
            throw WalletSigningInvariantException("Plain Kaspa payment must have zero gas")
        }
        if (tx.lockTime != 0L) {
            throw WalletSigningInvariantException("Plain Kaspa payment must have zero lockTime")
        }
        if (!tx.subnetworkId.equals(TransactionResponse.NATIVE_SUBNETWORK_ID, ignoreCase = true)) {
            throw WalletSigningInvariantException("Plain Kaspa payment must use native subnetwork")
        }
        if (tx.inputs.isEmpty() || tx.inputs.size > KaspaUtxoSelector.MAX_INPUTS_PER_TRANSACTION) {
            throw WalletSigningInvariantException("Invalid input count: ${tx.inputs.size}")
        }
        if (utxos.size != tx.inputs.size) {
            throw WalletSigningInvariantException("Input and UTXO counts do not match")
        }
        if (tx.outputs.size !in 1..2) {
            throw WalletSigningInvariantException("Plain Kaspa payment must have 1 or 2 outputs, got ${tx.outputs.size}")
        }

        val cleanRecipient = request.recipientAddress.trim().lowercase()
        if (!KaspaAddress.isValid(cleanRecipient)) {
            throw WalletSigningInvariantException("Invalid Kaspa mainnet recipient address")
        }
        if (request.expectedRecipientAmountSompi <= 0L ||
            request.expectedRecipientAmountSompi > UtxoMath.MAX_SOMPI
        ) {
            throw WalletSigningInvariantException("Invalid recipient amount")
        }
        val expectedRecipientScriptHex = KaspaAddress.getScriptPublicKey(cleanRecipient)

        val seenOutpoints = HashSet<String>(tx.inputs.size * 2)
        val inputAmounts = ArrayList<Long>(tx.inputs.size)
        for (i in tx.inputs.indices) {
            val input = tx.inputs[i]
            val utxo = utxos[i]
            val rawTxId = input.previousOutpoint.transactionId
            val txIdBytes = KaspaScriptBuilder.decodeStrictHexOrNull(rawTxId)
            if (txIdBytes == null || txIdBytes.size != 32 || input.previousOutpoint.index < 0) {
                throw WalletSigningInvariantException("Malformed outpoint at input $i")
            }
            val txIdHex = rawTxId.lowercase()
            if (!utxo.outpoint.transactionId.equals(rawTxId, ignoreCase = true) ||
                utxo.outpoint.index != input.previousOutpoint.index
            ) {
                throw WalletSigningInvariantException("UTXO outpoint mismatch at input $i")
            }
            val outpointKey = "$txIdHex:${input.previousOutpoint.index}"
            if (!seenOutpoints.add(outpointKey)) {
                throw WalletSigningInvariantException("Duplicate input outpoint: $outpointKey")
            }
            if (input.sequence != 0L) {
                throw WalletSigningInvariantException("Plain Kaspa payment input $i must have zero sequence")
            }
            if (input.sigOpCount != 1) {
                throw WalletSigningInvariantException("Plain P2PK v0 input $i must declare sigOpCount == 1")
            }
            if (utxo.utxoEntry.hasCovenant) {
                throw WalletSigningInvariantException("Refusing to sign covenant UTXO at input $i")
            }
            if (!utxo.utxoEntry.isPlainOwnP2pk(ownP2pkScriptHex)) {
                throw WalletSigningInvariantException("Input $i is not a plain v0 P2PK coin owned by this key")
            }
            val amt = utxo.utxoEntry.amount
            if (amt <= 0L || amt > UtxoMath.MAX_SOMPI) {
                throw WalletSigningInvariantException("Invalid input UTXO amount at input $i")
            }
            inputAmounts.add(amt)
        }

        val recipientOutput = tx.outputs[0]
        if (recipientOutput.amount != request.expectedRecipientAmountSompi) {
            throw WalletSigningInvariantException("Recipient output amount does not match requested amount")
        }
        if (recipientOutput.scriptPublicKey.version != 0 ||
            !recipientOutput.scriptPublicKey.scriptPublicKey.equals(expectedRecipientScriptHex, ignoreCase = true)
        ) {
            throw WalletSigningInvariantException("Recipient output script does not match recipient address")
        }

        val outputAmounts = ArrayList<Long>(tx.outputs.size)
        val outputScriptLens = ArrayList<Int>(tx.outputs.size)
        outputAmounts.add(recipientOutput.amount)
        outputScriptLens.add(expectedRecipientScriptHex.length / 2)

        if (tx.outputs.size == 2) {
            val changeOutput = tx.outputs[1]
            if (changeOutput.amount <= 0L || changeOutput.amount > UtxoMath.MAX_SOMPI) {
                throw WalletSigningInvariantException("Invalid change output amount")
            }
            if (changeOutput.scriptPublicKey.version != 0 ||
                !changeOutput.scriptPublicKey.scriptPublicKey.equals(ownP2pkScriptHex, ignoreCase = true)
            ) {
                throw WalletSigningInvariantException("Change output does not pay back to signer's own P2PK script")
            }
            outputAmounts.add(changeOutput.amount)
            outputScriptLens.add(ownP2pkScriptHex.length / 2)
        }

        val totalIn = UtxoMath.checkedTotal(inputAmounts)
            ?: throw WalletSigningInvariantException("Input total exceeds Kaspa supply")
        val totalOut = UtxoMath.checkedTotal(outputAmounts)
            ?: throw WalletSigningInvariantException("Output total exceeds Kaspa supply")
        if (totalIn <= totalOut) {
            throw WalletSigningInvariantException("Transaction fee must be strictly positive")
        }
        val actualFee = totalIn - totalOut

        val payloadBytes = if (request.expectedPayloadHex == null) {
            if (!tx.payload.isNullOrEmpty()) {
                throw WalletSigningInvariantException("Plain Kaspa payment must not carry a payload")
            }
            ByteArray(0)
        } else {
            val expectedBytes = KaspaScriptBuilder.decodeStrictHexOrNull(request.expectedPayloadHex)
                ?: throw WalletSigningInvariantException("Malformed expectedPayloadHex")
            val actualBytes = tx.payload?.let { KaspaScriptBuilder.decodeStrictHexOrNull(it) }
                ?: throw WalletSigningInvariantException("Missing or malformed transaction payload hex")
            if (!actualBytes.contentEquals(expectedBytes)) {
                throw WalletSigningInvariantException("Transaction payload does not match expected payload")
            }
            actualBytes
        }

        val txMass = KaspaMass.calculateMass(
            numInputs = tx.inputs.size,
            outputScriptLens = outputScriptLens,
            payloadSize = payloadBytes.size,
            sigOpCountPerInput = 1,
            txVersion = tx.version
        )
        if (txMass > KaspaMass.MAX_STANDARD_MASS) {
            throw WalletSigningInvariantException(
                "Transaction compute mass $txMass exceeds standard limit ${KaspaMass.MAX_STANDARD_MASS}"
            )
        }
        val minRelayFee = KaspaMass.calculateFee(txMass, KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM)
        if (actualFee < minRelayFee) {
            throw WalletSigningInvariantException("Transaction fee $actualFee is below relay minimum $minRelayFee")
        }

        if (request.maxFeeRateSompiPerGram < KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM) {
            throw WalletSigningInvariantException(
                "Invalid maxFeeRateSompiPerGram: ${request.maxFeeRateSompiPerGram}"
            )
        }
        val clampedMaxRate = request.maxFeeRateSompiPerGram.coerceAtMost(
            KaspaMass.MAX_ABSOLUTE_FEE_RATE_SOMPI_PER_GRAM
        )
        val maxAllowedFee = if (tx.outputs.size == 1 && request.allowFoldedChange) {
            val twoOutMass = KaspaMass.calculateMass(
                numInputs = tx.inputs.size,
                outputScriptLens = listOf(outputScriptLens[0], KaspaScriptBuilder.P2PK_SCHNORR_SCRIPT_LEN),
                payloadSize = payloadBytes.size,
                sigOpCountPerInput = 1,
                txVersion = tx.version
            )
            KaspaMass.saturatingAdd(
                KaspaMass.calculateFee(twoOutMass, clampedMaxRate),
                KaspaUtxoSelector.MAX_FOLDED_CHANGE_SOMPI
            )
        } else {
            KaspaMass.calculateFee(txMass, clampedMaxRate)
        }
        if (actualFee > maxAllowedFee) {
            throw WalletSigningInvariantException(
                "Transaction fee $actualFee exceeds pre-sign safety ceiling $maxAllowedFee"
            )
        }

        request.expectedFeeSompi?.let { reviewedFee ->
            val margin = request.maxFeeMarginSompi.coerceAtLeast(0L)
            if (reviewedFee < 0L || actualFee - margin > reviewedFee) {
                throw WalletSigningInvariantException(
                    "Transaction fee $actualFee exceeds reviewed fee $reviewedFee"
                )
            }
        }

        if (!KaspaMass.fitsStorageMass(inputAmounts, outputAmounts)) {
            throw WalletSigningInvariantException("Transaction violates KIP-9 storage mass limit")
        }

        return try {
            KaspaTransactionSigner.signTransaction(
                rawTx = tx,
                utxos = utxos,
                privateKey = privateKey
            )
        } catch (e: IllegalArgumentException) {
            throw WalletSigningInvariantException(e.message ?: "Invalid transaction encoding")
        }
    }
}
