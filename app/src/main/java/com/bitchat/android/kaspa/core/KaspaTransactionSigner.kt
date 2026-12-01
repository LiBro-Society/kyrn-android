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

import org.bouncycastle.crypto.digests.Blake2bDigest
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Handles Kaspa P2PK transaction signing (Sighash calculation + Schnorr).
 * Layout and keyed-Blake2b construction match rusty-kaspa `sighash.rs`.
 */
object KaspaTransactionSigner {

    private val SIGNING_KEY = "TransactionSigningHash".toByteArray(Charsets.US_ASCII)

    internal var signDigestForTests: ((ByteArray, ByteArray) -> ByteArray)? = null

    fun signTransaction(
        rawTx: RawTransaction,
        utxos: List<UtxoEntry>,
        privateKey: ByteArray
    ): RawTransaction {
        require(utxos.size == rawTx.inputs.size) { "Input/UTXO count mismatch" }
        val pubKeyXOnly = Schnorr.publicKeyXOnly(privateKey)
        val signedInputs = rawTx.inputs.mapIndexed { index, input ->
            val utxo = utxos[index]
            val hash = calculateSighash(
                tx = rawTx,
                inputIndex = index,
                amount = utxo.utxoEntry.amount,
                scriptPublicKey = utxo.utxoEntry.scriptPublicKey.scriptPublicKey
            )
            val signature = signDigestForTests?.invoke(hash, privateKey)
                ?: Schnorr.sign(hash, privateKey) // 64 bytes
            check(Schnorr.verify(hash, signature, pubKeyXOnly)) {
                "Signed signature failed verification for input $index"
            }

            // signatureScript = push-65-bytes opcode (0x41) || 64-byte signature || SIGHASH_ALL (0x01)
            val sigScript = ByteArray(66)
            sigScript[0] = 0x41
            signature.copyInto(sigScript, 1)
            sigScript[65] = 0x01
            input.copy(signatureScript = sigScript.toHexString())
        }
        return rawTx.copy(inputs = signedInputs)
    }

    private fun keyedBlake2b(data: ByteArray): ByteArray {
        val digest = Blake2bDigest(SIGNING_KEY, 32, null, null)
        digest.update(data, 0, data.size)
        val out = ByteArray(32)
        digest.doFinal(out, 0)
        return out
    }

    class OutputCovenant(val authorizingInput: Int, val covenantId: ByteArray)

    internal fun calculateSighash(
        tx: RawTransaction,
        inputIndex: Int,
        amount: Long,
        scriptPublicKey: String,
        covenants: List<OutputCovenant?> = emptyList()
    ): ByteArray {
        val isV1 = tx.version >= 1
        val buffer = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)

        buffer.putShort(tx.version.toShort())

        val prevOutputsData = ByteArrayOutputStream()
        tx.inputs.forEach { input ->
            prevOutputsData.write(input.previousOutpoint.transactionId.hexToBytes())
            prevOutputsData.write(intToLeBytes(input.previousOutpoint.index))
        }
        buffer.put(keyedBlake2b(prevOutputsData.toByteArray()))

        val sequencesData = ByteArrayOutputStream()
        tx.inputs.forEach { input -> sequencesData.write(longToLeBytes(input.sequence)) }
        buffer.put(keyedBlake2b(sequencesData.toByteArray()))

        if (!isV1) {
            val sigOpCountsData = ByteArrayOutputStream()
            tx.inputs.forEach { input -> sigOpCountsData.write(byteArrayOf(input.sigOpCount.toByte())) }
            buffer.put(keyedBlake2b(sigOpCountsData.toByteArray()))
        }

        val currentInput = tx.inputs[inputIndex]
        buffer.put(currentInput.previousOutpoint.transactionId.hexToBytes())
        buffer.put(intToLeBytes(currentInput.previousOutpoint.index))

        buffer.putShort(0)
        val scriptBytes = scriptPublicKey.hexToBytes()
        buffer.putLong(scriptBytes.size.toLong())
        buffer.put(scriptBytes)

        buffer.putLong(amount)
        buffer.putLong(currentInput.sequence)
        if (!isV1) buffer.put(currentInput.sigOpCount.toByte())

        val outputsData = ByteArrayOutputStream()
        tx.outputs.forEachIndexed { outputIndex, output ->
            outputsData.write(longToLeBytes(output.amount))
            outputsData.write(shortToLeBytes(output.scriptPublicKey.version.toShort()))
            val outScriptBytes = output.scriptPublicKey.scriptPublicKey.hexToBytes()
            outputsData.write(longToLeBytes(outScriptBytes.size.toLong()))
            outputsData.write(outScriptBytes)
            if (isV1) {
                val covenant = covenants.getOrNull(outputIndex)
                if (covenant != null) {
                    outputsData.write(1)
                    outputsData.write(shortToLeBytes(covenant.authorizingInput.toShort()))
                    outputsData.write(covenant.covenantId)
                } else {
                    outputsData.write(0)
                }
            }
        }
        buffer.put(keyedBlake2b(outputsData.toByteArray()))

        buffer.putLong(tx.lockTime)
        val subnetworkBytes = tx.subnetworkId.hexToBytes()
        buffer.put(subnetworkBytes)
        buffer.putLong(tx.gas)

        val payloadBytes = tx.payload?.hexToBytes() ?: ByteArray(0)
        val isNativeSubnetwork = subnetworkBytes.all { it == 0.toByte() }
        val payloadHash = if (isNativeSubnetwork && payloadBytes.isEmpty()) {
            ByteArray(32)
        } else {
            val toHash = ByteArrayOutputStream()
            toHash.write(longToLeBytes(payloadBytes.size.toLong()))
            toHash.write(payloadBytes)
            keyedBlake2b(toHash.toByteArray())
        }
        buffer.put(payloadHash)

        buffer.put(0x01.toByte()) // SIGHASH_ALL

        return keyedBlake2b(buffer.array().copyOf(buffer.position()))
    }

    private fun String.hexToBytes(): ByteArray {
        if (isEmpty()) return ByteArray(0)
        return chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    private fun ByteArray.toHexString(): String =
        joinToString("") { "%02x".format(it) }

    private fun intToLeBytes(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()

    private fun longToLeBytes(value: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()

    private fun shortToLeBytes(value: Short): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(value).array()
}
