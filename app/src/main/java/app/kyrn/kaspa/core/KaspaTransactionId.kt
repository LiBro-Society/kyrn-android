package app.kyrn.kaspa.core

import org.bouncycastle.crypto.digests.Blake2bDigest
import org.bouncycastle.crypto.digests.Blake3Digest
import org.bouncycastle.crypto.params.Blake3Parameters
import java.io.ByteArrayOutputStream

object KaspaTransactionId {
    private val KEY_TRANSACTION_ID_V0 = "TransactionID".toByteArray(Charsets.US_ASCII)
    private val KEY_PAYLOAD_DIGEST_V1 = blake3Key32("PayloadDigest")
    private val KEY_TRANSACTION_REST_V1 = blake3Key32("TransactionRest")
    private val KEY_TRANSACTION_V1_ID = blake3Key32("TransactionV1Id")

    fun compute(
        tx: RawTransaction,
        outputCovenants: List<KaspaTransactionSigner.OutputCovenant?> = emptyList()
    ): String {
        require(tx.version in 0..0xffff) { "Invalid transaction version: ${tx.version}" }
        if (tx.version == 0) {
            require(outputCovenants.all { it == null }) { "Version 0 transactions cannot carry output covenants" }
        }
        if (outputCovenants.isNotEmpty()) {
            require(outputCovenants.size == tx.outputs.size) {
                "Covenant list size (${outputCovenants.size}) must match output count (${tx.outputs.size})"
            }
        }
        val idBytes = if (tx.version == 0) {
            computeV0(tx)
        } else {
            computeV1(tx, outputCovenants)
        }
        return KaspaScriptBuilder.encodeHex(idBytes)
    }

    private fun computeV0(tx: RawTransaction): ByteArray {
        val preimage = encodeTransactionForId(
            tx = tx,
            includePayload = true,
            includeOutputCovenants = false,
            outputCovenants = emptyList()
        )
        return keyedBlake2b256(KEY_TRANSACTION_ID_V0, preimage)
    }

    private fun computeV1(
        tx: RawTransaction,
        outputCovenants: List<KaspaTransactionSigner.OutputCovenant?>
    ): ByteArray {
        val payloadBytes = tx.payload?.let { KaspaScriptBuilder.decodeStrictHex(it, "payload") } ?: ByteArray(0)
        val payloadDigest = keyedBlake3(KEY_PAYLOAD_DIGEST_V1, payloadBytes)
        val restPreimage = encodeTransactionForId(
            tx = tx,
            includePayload = false,
            includeOutputCovenants = true,
            outputCovenants = outputCovenants
        )
        val restDigest = keyedBlake3(KEY_TRANSACTION_REST_V1, restPreimage)
        val combined = ByteArray(64)
        payloadDigest.copyInto(combined, 0)
        restDigest.copyInto(combined, 32)
        return keyedBlake3(KEY_TRANSACTION_V1_ID, combined)
    }

    private fun encodeTransactionForId(
        tx: RawTransaction,
        includePayload: Boolean,
        includeOutputCovenants: Boolean,
        outputCovenants: List<KaspaTransactionSigner.OutputCovenant?>
    ): ByteArray {
        val out = ByteArrayOutputStream(256)
        writeU16Le(out, tx.version)
        writeU64Le(out, tx.inputs.size.toLong())
        for (input in tx.inputs) {
            val prevTxId = KaspaScriptBuilder.decodeStrictHex(input.previousOutpoint.transactionId, "outpoint txid")
            require(prevTxId.size == 32) { "Outpoint transactionId must be 32 bytes" }
            require(input.previousOutpoint.index >= 0) { "Outpoint index must be non-negative" }
            out.write(prevTxId)
            writeU32Le(out, input.previousOutpoint.index)
            writeVarBytes(out, ByteArray(0))
            writeU64Le(out, input.sequence)
        }

        writeU64Le(out, tx.outputs.size.toLong())
        tx.outputs.forEachIndexed { outputIndex, output ->
            require(output.amount >= 0L) { "Output amount must be non-negative" }
            require(output.scriptPublicKey.version in 0..0xffff) { "Invalid scriptPublicKey version" }
            val scriptBytes = KaspaScriptBuilder.decodeStrictHex(output.scriptPublicKey.scriptPublicKey, "scriptPublicKey")
            writeU64Le(out, output.amount)
            writeU16Le(out, output.scriptPublicKey.version)
            writeVarBytes(out, scriptBytes)
            if (includeOutputCovenants) {
                val covenant = outputCovenants.getOrNull(outputIndex)
                if (covenant != null) {
                    require(covenant.authorizingInput in 0..0xffff) { "Invalid covenant authorizingInput" }
                    require(covenant.covenantId.size == 32) { "Covenant ID must be 32 bytes" }
                    out.write(1)
                    writeU16Le(out, covenant.authorizingInput)
                    out.write(covenant.covenantId)
                } else {
                    out.write(0)
                }
            }
        }

        writeU64Le(out, tx.lockTime)
        val subnetwork = KaspaScriptBuilder.decodeStrictHex(tx.subnetworkId, "subnetworkId")
        require(subnetwork.size == 20) { "subnetworkId must be 20 bytes" }
        out.write(subnetwork)
        writeU64Le(out, tx.gas)

        val payloadBytes = if (includePayload) {
            tx.payload?.let { KaspaScriptBuilder.decodeStrictHex(it, "payload") } ?: ByteArray(0)
        } else {
            ByteArray(0)
        }
        writeVarBytes(out, payloadBytes)
        return out.toByteArray()
    }

    internal fun keyedBlake2b256(key: ByteArray, data: ByteArray): ByteArray {
        val digest = Blake2bDigest(key, 32, null, null)
        digest.update(data, 0, data.size)
        val out = ByteArray(32)
        digest.doFinal(out, 0)
        return out
    }

    internal fun keyedBlake3(key32: ByteArray, data: ByteArray): ByteArray {
        require(key32.size == 32) { "BLAKE3 key must be 32 bytes" }
        val digest = Blake3Digest()
        digest.init(Blake3Parameters.key(key32))
        digest.update(data, 0, data.size)
        val out = ByteArray(32)
        digest.doFinal(out, 0)
        return out
    }

    private fun blake3Key32(domainAscii: String): ByteArray {
        val bytes = domainAscii.toByteArray(Charsets.US_ASCII)
        require(bytes.size <= 32) { "BLAKE3 domain key exceeds 32 bytes" }
        return ByteArray(32).also { bytes.copyInto(it, 0) }
    }

    internal fun writeU16Le(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xff)
        out.write((value ushr 8) and 0xff)
    }

    internal fun writeU32Le(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xff)
        out.write((value ushr 8) and 0xff)
        out.write((value ushr 16) and 0xff)
        out.write((value ushr 24) and 0xff)
    }

    internal fun writeU64Le(out: ByteArrayOutputStream, value: Long) {
        out.write((value and 0xffL).toInt())
        out.write(((value ushr 8) and 0xffL).toInt())
        out.write(((value ushr 16) and 0xffL).toInt())
        out.write(((value ushr 24) and 0xffL).toInt())
        out.write(((value ushr 32) and 0xffL).toInt())
        out.write(((value ushr 40) and 0xffL).toInt())
        out.write(((value ushr 48) and 0xffL).toInt())
        out.write(((value ushr 56) and 0xffL).toInt())
    }

    internal fun writeVarBytes(out: ByteArrayOutputStream, bytes: ByteArray) {
        writeU64Le(out, bytes.size.toLong())
        out.write(bytes)
    }
}
