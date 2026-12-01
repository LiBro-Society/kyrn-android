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
 * Computes a Kaspa transaction's id identically to `rusty-kaspa` (`consensus/core/src/hashing/tx.rs`)
 * before submission anywhere.
 */
object KaspaTransactionId {

    private val TRANSACTION_ID_KEY = "TransactionID".toByteArray(Charsets.US_ASCII)

    fun compute(tx: RawTransaction): String {
        val out = ByteArrayOutputStream()
        out.write(le(tx.version.toShort()))
        out.write(le(tx.inputs.size.toLong()))
        for (input in tx.inputs) {
            out.write(outpointTxIdBytes(input.previousOutpoint.transactionId))
            out.write(le(input.previousOutpoint.index))
            out.write(varBytes(ByteArray(0)))
            out.write(le(input.sequence))
        }
        out.write(le(tx.outputs.size.toLong()))
        for (output in tx.outputs) {
            out.write(le(output.amount))
            out.write(le(output.scriptPublicKey.version.toShort()))
            out.write(varBytes(output.scriptPublicKey.scriptPublicKey.hexToBytes()))
            if (tx.version >= 1) out.write(0)
        }
        out.write(le(tx.lockTime))
        out.write(subnetworkBytes(tx.subnetworkId))
        out.write(le(tx.gas))
        out.write(varBytes(tx.payload?.hexToBytes() ?: ByteArray(0)))

        val digest = Blake2bDigest(TRANSACTION_ID_KEY, 32, null, null)
        val bytes = out.toByteArray()
        digest.update(bytes, 0, bytes.size)
        val id = ByteArray(32)
        digest.doFinal(id, 0)
        return id.joinToString("") { "%02x".format(it) }
    }

    private fun le(value: Short): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(value).array()

    private fun le(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()

    private fun le(value: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()

    private fun varBytes(bytes: ByteArray): ByteArray = le(bytes.size.toLong()) + bytes

    private fun outpointTxIdBytes(hex: String): ByteArray {
        val raw = hex.hexToBytes()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(0, 32)
            else -> ByteArray(32 - raw.size) + raw
        }
    }

    private fun subnetworkBytes(hex: String): ByteArray {
        val raw = hex.hexToBytes()
        return when {
            raw.size == 20 -> raw
            raw.size > 20 -> raw.copyOfRange(0, 20)
            else -> raw + ByteArray(20 - raw.size)
        }
    }

    private fun String.hexToBytes(): ByteArray {
        if (isEmpty()) return ByteArray(0)
        val clean = if (length % 2 == 0) this else "0$this"
        return ByteArray(clean.length / 2) { i ->
            ((Character.digit(clean[i * 2], 16) shl 4) + Character.digit(clean[i * 2 + 1], 16)).toByte()
        }
    }
}
