package app.kyrn.kaspa.core

import com.google.gson.annotations.SerializedName

data class BalanceResponse(
    @SerializedName("address") val address: String,
    @SerializedName("balance") val balance: Long
)

data class TransactionsCountResponse(
    @SerializedName("total") val total: Int = 0
)

data class TransactionResponse(
    @SerializedName("transaction_id") val transactionId: String,
    @SerializedName("inputs") val inputsOrNull: List<TransactionInput>?,
    @SerializedName("outputs") val outputs: List<TransactionOutput>,
    @SerializedName("block_time") val blockTime: Long?,
    @SerializedName("payload") val payload: String?,
    @SerializedName("version") val version: String? = null,
    @SerializedName("subnetwork_id") val subnetworkId: String? = null,
    @SerializedName("lock_time") val lockTime: String? = null,
    @SerializedName("gas") val gas: String? = null,
    @SerializedName("accepting_block_time") val acceptingBlockTime: Long? = null,
    @SerializedName("is_accepted") val isAccepted: Boolean? = null
) {
    val isCoinbase: Boolean
        get() {
            val subnet = subnetworkId
            if (!subnet.isNullOrEmpty()) return subnet.equals(COINBASE_SUBNETWORK_ID, ignoreCase = true)
            return inputsOrNull.isNullOrEmpty()
        }

    val belongsInHistory: Boolean
        get() = !isCoinbase || isAccepted == true

    val inputs: List<TransactionInput>
        get() = inputsOrNull.orEmpty()

    @Suppress("UNCHECKED_CAST")
    val feeSompi: Long?
        get() {
            val ins = (inputsOrNull as List<TransactionInput?>?).orEmpty()
            if (ins.isEmpty()) return null
            val inputAmounts = ArrayList<Long>(ins.size)
            for (input in ins) {
                val amount = input?.previousOutpointAmount ?: return null
                inputAmounts.add(amount)
            }
            val totalIn = UtxoMath.checkedTotal(inputAmounts) ?: return null

            val outs = (outputs as List<TransactionOutput?>?) ?: return null
            val outputAmounts = ArrayList<Long>(outs.size)
            for (output in outs) {
                if (output == null) return null
                outputAmounts.add(output.amount)
            }
            val totalOut = UtxoMath.checkedTotal(outputAmounts) ?: return null

            return if (totalIn >= totalOut) totalIn - totalOut else null
        }

    companion object {
        const val NATIVE_SUBNETWORK_ID = "0000000000000000000000000000000000000000"
        const val COINBASE_SUBNETWORK_ID = "0100000000000000000000000000000000000000"
    }
}

data class TransactionInput(
    @SerializedName("previous_outpoint_hash") val previousOutpointHash: String,
    @SerializedName("previous_outpoint_index") val previousOutpointIndex: Int? = null,
    @SerializedName("previous_outpoint_address") val previousOutpointAddress: String? = null,
    @SerializedName("previous_outpoint_amount") val previousOutpointAmount: Long? = null,
    @SerializedName("signature_script") val signatureScript: String = "",
    @SerializedName("sequence") val sequence: String? = null,
    @SerializedName("sig_op_count") val sigOpCount: String? = null
)

data class TransactionOutput(
    @SerializedName("amount") val amount: Long,
    @SerializedName("script_public_key") val scriptPublicKey: String,
    @SerializedName("script_public_key_address") val scriptPublicKeyAddress: String? = null,
    @SerializedName("index") val index: Int? = null,
    @SerializedName(value = "covenant_authorizing_input", alternate = ["covenantAuthorizingInput"])
    val covenantAuthorizingInput: String? = null,
    @SerializedName(value = "covenant_id", alternate = ["covenantId"])
    val covenantId: String? = null,
    @SerializedName("script_public_key_type") val scriptPublicKeyType: String? = null,
    @SerializedName("covenant") val covenant: UtxoCovenant? = null,
    @SerializedName(value = "script_public_key_version", alternate = ["scriptPublicKeyVersion"])
    val scriptPublicKeyVersion: Int? = null
) {
    val hasCovenant: Boolean
        get() = !covenantId.isNullOrBlank() || !covenantAuthorizingInput.isNullOrBlank() || covenant != null

    @Suppress("USELESS_CAST")
    fun isPlainOutputForScript(targetScriptHex: String, expectedType: String?): Boolean {
        if (hasCovenant || targetScriptHex.isEmpty()) return false
        if (scriptPublicKeyVersion != null && scriptPublicKeyVersion != 0) return false
        val spk = scriptPublicKey as String? ?: return false
        val typeMatches = scriptPublicKeyType == null ||
            (expectedType != null && scriptPublicKeyType.equals(expectedType, ignoreCase = true))
        return typeMatches && spk.equals(targetScriptHex, ignoreCase = true)
    }

    fun isPlainPubkeyScript(targetScriptHex: String): Boolean =
        isPlainOutputForScript(targetScriptHex, expectedType = "pubkey")

    fun isPlainScriptHash(targetScriptHex: String): Boolean =
        isPlainOutputForScript(targetScriptHex, expectedType = "scripthash")
}

data class TransactionAcceptanceResponse(
    @SerializedName("is_accepted") val isAccepted: Boolean?,
    @SerializedName("transaction_id") val transactionId: String? = null
)

data class Outpoint(
    @SerializedName("transactionId") val transactionId: String,
    @SerializedName("index") val index: Int
)

data class ScriptPublicKey(
    @SerializedName("scriptPublicKey") val scriptPublicKey: String,
    @SerializedName("version") val version: Int? = null
) {
    val isPlainVersion0: Boolean
        get() = version == null || version == 0
}

data class UtxoCovenant(
    @SerializedName(value = "covenantId", alternate = ["covenant_id"]) val covenantId: String? = null,
    @SerializedName(value = "authorizingInput", alternate = ["authorizing_input"]) val authorizingInput: String? = null
)

data class UtxoEntry(
    @SerializedName("address") val address: String,
    @SerializedName("outpoint") val outpoint: Outpoint,
    @SerializedName("utxoEntry") val utxoEntry: UtxoData
)

data class UtxoData(
    @SerializedName("amount") val amount: Long,
    @SerializedName("scriptPublicKey") val scriptPublicKey: ScriptPublicKey,
    @SerializedName("blockDaaScore") val blockDaaScore: Long,
    @SerializedName("isCoinbase") val isCoinbase: Boolean,
    @SerializedName(value = "covenantId", alternate = ["covenant_id"]) val covenantId: String? = null,
    @SerializedName(value = "covenantAuthorizingInput", alternate = ["covenant_authorizing_input"]) val covenantAuthorizingInput: String? = null,
    @SerializedName("covenant") val covenant: UtxoCovenant? = null
) {
    val hasCovenant: Boolean
        get() = !covenantId.isNullOrBlank() || !covenantAuthorizingInput.isNullOrBlank() || covenant != null

    @Suppress("USELESS_CAST")
    fun isPlainOwnP2pk(ownScriptHex: String): Boolean {
        if (hasCovenant || ownScriptHex.isEmpty()) return false
        val spkObj = scriptPublicKey as ScriptPublicKey? ?: return false
        val spkHex = spkObj.scriptPublicKey as String? ?: return false
        return spkObj.isPlainVersion0 && spkHex.equals(ownScriptHex, ignoreCase = true)
    }
}

data class FeeEstimateResponse(
    @SerializedName("priorityBucket") val priorityBucket: FeeBucket,
    @SerializedName("normalBuckets") val normalBuckets: List<FeeBucket>,
    @SerializedName("lowBuckets") val lowBuckets: List<FeeBucket>
)

data class FeeBucket(
    @SerializedName("feerate") val feerate: Double,
    @SerializedName("estimatedSeconds") val estimatedSeconds: Double
)

data class PostTransactionRequest(
    @SerializedName("transaction") val transaction: RawTransaction
)

data class ScriptPublicKeyWithVersion(
    @SerializedName("scriptPublicKey") val scriptPublicKey: String,
    @SerializedName("version") val version: Int = 0
)

data class RawOutputWithVersion(
    @SerializedName("amount") val amount: Long,
    @SerializedName("scriptPublicKey") val scriptPublicKey: ScriptPublicKeyWithVersion
)

data class RawTransaction(
    @SerializedName("version") val version: Int = 0,
    @SerializedName("inputs") val inputs: List<RawInput>,
    @SerializedName("outputs") val outputs: List<RawOutputWithVersion>,
    @SerializedName("lockTime") val lockTime: Long = 0,
    @SerializedName("subnetworkId") val subnetworkId: String = TransactionResponse.NATIVE_SUBNETWORK_ID,
    @SerializedName("gas") val gas: Long = 0,
    @SerializedName("payload") val payload: String? = null
)

data class RawInput(
    @SerializedName("previousOutpoint") val previousOutpoint: Outpoint,
    @SerializedName("signatureScript") val signatureScript: String,
    @SerializedName("sequence") val sequence: Long = 0,
    @SerializedName("sigOpCount") val sigOpCount: Int = 1
)

data class PostTransactionResponse(
    @SerializedName("transactionId") val transactionId: String
)
