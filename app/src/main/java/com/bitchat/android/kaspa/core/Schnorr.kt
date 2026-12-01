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

import java.math.BigInteger
import java.security.MessageDigest

/**
 * BIP-340 Schnorr signatures on secp256k1.
 */
object Schnorr {
    private val G = Secp256k1.G
    private val N = Secp256k1.N
    private val P = Secp256k1.P

    fun sign(message: ByteArray, privateKey: ByteArray): ByteArray {
        val d0 = BigInteger(1, privateKey)
        if (d0 == BigInteger.ZERO || d0 >= N) throw IllegalArgumentException("Invalid private key")

        val P0 = G.multiply(d0).normalize()
        val d = if (P0.affineYCoord.toBigInteger().mod(BigInteger.valueOf(2)) == BigInteger.ZERO) d0 else N.subtract(d0)

        // nonce = sha256(d | message)
        val digest = MessageDigest.getInstance("SHA-256")
        val t = d.toByteArray().padStart(32, 0).plus(message)
        val k0 = BigInteger(1, digest.digest(t)).mod(N)
        if (k0 == BigInteger.ZERO) throw IllegalStateException("k is zero")

        val R = G.multiply(k0).normalize()
        val k = if (R.affineYCoord.toBigInteger().mod(BigInteger.valueOf(2)) == BigInteger.ZERO) k0 else N.subtract(k0)

        val r = R.affineXCoord.toBigInteger().toByteArray().takeLast(32).toByteArray().padStart(32, 0)
        val p = P0.affineXCoord.toBigInteger().toByteArray().takeLast(32).toByteArray().padStart(32, 0)
        val e = calculateE(r, p, message)

        val s = k.add(e.multiply(d)).mod(N)

        return r + s.toByteArray().takeLast(32).toByteArray().padStart(32, 0)
    }

    /** Returns the 32-byte x-only public key (BIP-340 convention: even-Y point) for a private key. */
    fun publicKeyXOnly(privateKey: ByteArray): ByteArray {
        val d0 = BigInteger(1, privateKey)
        val P0 = G.multiply(d0).normalize()
        return P0.affineXCoord.toBigInteger().toByteArray().takeLast(32).toByteArray().padStart(32, 0)
    }

    /**
     * BIP-340 verification: checks pubkey < field prime and on curve, r < field prime,
     * s < curve order, R not infinity with even Y and R.x == r.
     */
    fun verify(message: ByteArray, signature: ByteArray, pubKeyXOnly: ByteArray): Boolean {
        if (signature.size != 64 || pubKeyXOnly.size != 32) return false
        return try {
            val px = BigInteger(1, pubKeyXOnly)
            if (px >= P) return false

            val r = BigInteger(1, signature.copyOfRange(0, 32))
            val s = BigInteger(1, signature.copyOfRange(32, 64))
            if (r >= P || s >= N) return false

            val point = Secp256k1.CURVE.decodePoint(byteArrayOf(0x02) + pubKeyXOnly)
            if (point.isInfinity || !point.isValid) return false
            val e = calculateE(signature.copyOfRange(0, 32), pubKeyXOnly, message)

            val R = G.multiply(s).subtract(point.multiply(e)).normalize()
            if (R.isInfinity) return false
            if (R.affineYCoord.toBigInteger().mod(BigInteger.valueOf(2)) != BigInteger.ZERO) return false
            R.affineXCoord.toBigInteger() == r
        } catch (_: Exception) {
            false
        }
    }

    private fun calculateE(r: ByteArray, p: ByteArray, m: ByteArray): BigInteger {
        val digest = MessageDigest.getInstance("SHA-256")
        val tag = "BIP0340/challenge".toByteArray(Charsets.US_ASCII)
        val tagHash = digest.digest(tag)
        digest.update(tagHash)
        digest.update(tagHash)
        digest.update(r)
        digest.update(p)
        digest.update(m)
        val hash = digest.digest()
        return BigInteger(1, hash).mod(N)
    }

    private fun ByteArray.padStart(length: Int, pad: Byte): ByteArray {
        if (this.size >= length) return this.takeLast(length).toByteArray()
        val result = ByteArray(length)
        result.fill(pad)
        System.arraycopy(this, 0, result, length - this.size, this.size)
        return result
    }
}
