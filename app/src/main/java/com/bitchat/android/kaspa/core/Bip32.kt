package com.bitchat.android.kaspa.core

import org.bouncycastle.crypto.digests.RIPEMD160Digest
import org.bouncycastle.math.ec.ECPoint
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin BIP-32 hierarchical deterministic key derivation (Gen1 standard compressed-pubkey CKD)
 * using BouncyCastle secp256k1. Supports both Bitcoin (`xprv`/`xpub`) and Kaspa (`kprv`/`kpub`,
 * `ktrv`/`ktub`) Base58Check extended key serialization for cross-wallet verification.
 */
object Bip32 {
    const val HARDENED_BIT: Int = -0x80000000
    private val MASTER_KEY_SEED = "Bitcoin seed".toByteArray(Charsets.US_ASCII)
    private const val BASE58_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

    enum class Prefix(val hrp: String, val version: Int) {
        XPRV("xprv", 0x0488ade4),
        XPUB("xpub", 0x0488b21e),
        KPRV("kprv", 0x038f2ef4),
        KPUB("kpub", 0x038f332e),
        KTRV("ktrv", 0x03909e07),
        KTUB("ktub", 0x0390a241);

        val isPrivate: Boolean
            get() = this == XPRV || this == KPRV || this == KTRV
    }

    class ExtendedKey internal constructor(
        val privateKey: ByteArray?,
        val compressedPublicKey: ByteArray,
        val chainCode: ByteArray,
        val depth: Int,
        val parentFingerprint: Int,
        val childNumber: Int
    ) {
        init {
            require(compressedPublicKey.size == 33) { "Expected 33-byte compressed pubkey" }
            require(chainCode.size == 32) { "Expected 32-byte chain code" }
            if (privateKey != null) {
                require(privateKey.size == 32) { "Expected 32-byte private key" }
            }
        }

        val xOnlyPublicKey: ByteArray
            get() = compressedPublicKey.copyOfRange(1, 33)

        fun identifier(): ByteArray = hash160(compressedPublicKey)

        fun fingerprint(): Int {
            val id = identifier()
            return ByteBuffer.wrap(id, 0, 4).int
        }

        fun neutered(): ExtendedKey = ExtendedKey(
            privateKey = null,
            compressedPublicKey = compressedPublicKey.copyOf(),
            chainCode = chainCode.copyOf(),
            depth = depth,
            parentFingerprint = parentFingerprint,
            childNumber = childNumber
        )

        fun deriveChild(index: Int): ExtendedKey {
            val hardened = (index and HARDENED_BIT) != 0
            val data = if (hardened) {
                val priv = privateKey ?: throw IllegalStateException("Cannot derive hardened child from public key")
                ByteBuffer.allocate(37).put(0x00).put(priv).putInt(index).array()
            } else {
                ByteBuffer.allocate(37).put(compressedPublicKey).putInt(index).array()
            }

            val hmac = hmacSha512(chainCode, data)
            val il = hmac.copyOfRange(0, 32)
            val ir = hmac.copyOfRange(32, 64)
            val ilInt = BigInteger(1, il)
            if (ilInt >= Secp256k1.N) {
                throw IllegalStateException("BIP-32 derived key scalar >= N")
            }

            val fp = fingerprint()
            return if (privateKey != null) {
                val kPar = BigInteger(1, privateKey)
                val ki = ilInt.add(kPar).mod(Secp256k1.N)
                if (ki == BigInteger.ZERO) throw IllegalStateException("BIP-32 derived zero child key")
                val childPriv = ki.toFixed32Bytes()
                val childPub = compressedPubKeyFor(ki)
                ExtendedKey(childPriv, childPub, ir, depth + 1, fp, index)
            } else {
                val parentPoint = Secp256k1.CURVE.decodePoint(compressedPublicKey)
                val childPoint: ECPoint = parentPoint.add(Secp256k1.G.multiply(ilInt)).normalize()
                if (childPoint.isInfinity) throw IllegalStateException("BIP-32 derived point at infinity")
                ExtendedKey(null, childPoint.getEncoded(true), ir, depth + 1, fp, index)
            }
        }

        fun derivePath(path: String): ExtendedKey {
            val clean = path.trim().removePrefix("m").removePrefix("/")
            if (clean.isEmpty()) return this
            var current = this
            for (segment in clean.split('/')) {
                val hardened = segment.endsWith("'") || segment.endsWith("h") || segment.endsWith("H")
                val numText = if (hardened) segment.dropLast(1) else segment
                val rawIndex = numText.toInt()
                require(rawIndex >= 0) { "Negative BIP-32 path index: $segment" }
                val childIdx = if (hardened) (rawIndex or HARDENED_BIT) else rawIndex
                current = current.deriveChild(childIdx)
            }
            return current
        }

        fun serialize(prefix: Prefix): String {
            val buf = ByteBuffer.allocate(78)
            buf.putInt(prefix.version)
            buf.put(depth.toByte())
            buf.putInt(parentFingerprint)
            buf.putInt(childNumber)
            buf.put(chainCode)
            if (prefix.isPrivate) {
                val priv = privateKey ?: throw IllegalStateException("Cannot serialize public key as ${prefix.hrp}")
                buf.put(0x00)
                buf.put(priv)
            } else {
                buf.put(compressedPublicKey)
            }
            return base58CheckEncode(buf.array())
        }
    }

    fun fromSeed(seed: ByteArray): ExtendedKey {
        require(seed.size in 16..64) { "BIP-32 seed length must be 16..64 bytes, got ${seed.size}" }
        val i = hmacSha512(MASTER_KEY_SEED, seed)
        val il = i.copyOfRange(0, 32)
        val ir = i.copyOfRange(32, 64)
        val k = BigInteger(1, il)
        require(k != BigInteger.ZERO && k < Secp256k1.N) { "Invalid BIP-32 master key" }
        return ExtendedKey(
            privateKey = il,
            compressedPublicKey = compressedPubKeyFor(k),
            chainCode = ir,
            depth = 0,
            parentFingerprint = 0,
            childNumber = 0
        )
    }

    fun fromBase58(encoded: String): Pair<Prefix, ExtendedKey> {
        val raw = base58CheckDecode(encoded)
        require(raw.size == 78) { "Extended key must be 78 bytes, got ${raw.size}" }
        val buf = ByteBuffer.wrap(raw)
        val version = buf.int
        val prefix = Prefix.entries.firstOrNull { it.version == version }
            ?: throw IllegalArgumentException("Unknown extended key version: 0x${version.toUInt().toString(16)}")
        val depth = buf.get().toInt() and 0xff
        val parentFingerprint = buf.int
        val childNumber = buf.int
        val chainCode = ByteArray(32).also { buf.get(it) }
        val keyBytes = ByteArray(33).also { buf.get(it) }
        return if (prefix.isPrivate) {
            require(keyBytes[0] == 0.toByte()) { "Invalid extended private key marker" }
            val priv = keyBytes.copyOfRange(1, 33)
            val k = BigInteger(1, priv)
            require(k != BigInteger.ZERO && k < Secp256k1.N) { "Private key out of range" }
            prefix to ExtendedKey(priv, compressedPubKeyFor(k), chainCode, depth, parentFingerprint, childNumber)
        } else {
            val pt = Secp256k1.CURVE.decodePoint(keyBytes)
            require(!pt.isInfinity && pt.isValid) { "Invalid extended public key point" }
            prefix to ExtendedKey(null, pt.getEncoded(true), chainCode, depth, parentFingerprint, childNumber)
        }
    }

    private fun compressedPubKeyFor(k: BigInteger): ByteArray =
        Secp256k1.G.multiply(k).normalize().getEncoded(true)

    private fun BigInteger.toFixed32Bytes(): ByteArray {
        val raw = toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32 - raw.size) + raw
        }
    }

    private fun hmacSha512(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(key, "HmacSHA512"))
        return mac.doFinal(data)
    }

    private fun hash160(data: ByteArray): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256").digest(data)
        val ripemd = RIPEMD160Digest()
        ripemd.update(sha, 0, sha.size)
        return ByteArray(20).also { ripemd.doFinal(it, 0) }
    }

    private fun doubleSha256(data: ByteArray): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256")
        return sha.digest(sha.digest(data))
    }

    internal fun base58CheckEncode(payload: ByteArray): String {
        val checksum = doubleSha256(payload).copyOfRange(0, 4)
        val input = payload + checksum
        var zeros = 0
        while (zeros < input.size && input[zeros] == 0.toByte()) zeros++
        val encoded = CharArray(input.size * 2)
        var outStart = encoded.size
        val copy = input.copyOf()
        var inStart = zeros
        while (inStart < copy.size) {
            val mod = divmod58(copy, inStart)
            if (copy[inStart] == 0.toByte()) inStart++
            encoded[--outStart] = BASE58_ALPHABET[mod]
        }
        while (outStart < encoded.size && encoded[outStart] == BASE58_ALPHABET[0]) outStart++
        repeat(zeros) { encoded[--outStart] = BASE58_ALPHABET[0] }
        return String(encoded, outStart, encoded.size - outStart)
    }

    internal fun base58CheckDecode(input: String): ByteArray {
        require(input.isNotEmpty()) { "Empty Base58 string" }
        val input58 = ByteArray(input.length) { i ->
            val digit = BASE58_ALPHABET.indexOf(input[i])
            require(digit >= 0) { "Invalid Base58 character: ${input[i]}" }
            digit.toByte()
        }
        var zeros = 0
        while (zeros < input58.size && input58[zeros] == 0.toByte()) zeros++
        val decoded = ByteArray(input.length)
        var outStart = decoded.size
        var inStart = zeros
        while (inStart < input58.size) {
            val mod = divmod256(input58, inStart)
            if (input58[inStart] == 0.toByte()) inStart++
            decoded[--outStart] = mod.toByte()
        }
        while (outStart < decoded.size && decoded[outStart] == 0.toByte()) outStart++
        val full = ByteArray(zeros + (decoded.size - outStart))
        System.arraycopy(decoded, outStart, full, zeros, decoded.size - outStart)
        require(full.size >= 4) { "Base58Check payload too short" }
        val data = full.copyOfRange(0, full.size - 4)
        val checksum = full.copyOfRange(full.size - 4, full.size)
        require(checksum.contentEquals(doubleSha256(data).copyOfRange(0, 4))) { "Invalid Base58 checksum" }
        return data
    }

    private fun divmod58(number: ByteArray, firstDigit: Int): Int {
        var remainder = 0
        for (i in firstDigit until number.size) {
            val temp = remainder * 256 + (number[i].toInt() and 0xff)
            number[i] = (temp / 58).toByte()
            remainder = temp % 58
        }
        return remainder
    }

    private fun divmod256(number58: ByteArray, firstDigit: Int): Int {
        var remainder = 0
        for (i in firstDigit until number58.size) {
            val temp = remainder * 58 + (number58[i].toInt() and 0xff)
            number58[i] = (temp / 256).toByte()
            remainder = temp % 256
        }
        return remainder
    }
}
