package app.kyrn.kaspa.core

import fr.acinq.secp256k1.Secp256k1 as NativeSecp256k1
import org.bouncycastle.crypto.digests.RIPEMD160Digest
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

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
            require(depth in 0..255) { "Invalid BIP-32 depth: $depth" }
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

        fun zeroize() {
            privateKey?.fill(0)
            chainCode.fill(0)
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
            require(depth < 255) { "BIP-32 maximum depth (255) exceeded" }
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
            var childPriv: ByteArray? = null
            return try {
                val fp = fingerprint()
                if (privateKey != null) {
                    val tweaked = try {
                        NativeSecp256k1.privKeyTweakAdd(privateKey, il)
                    } catch (e: Exception) {
                        throw IllegalStateException("BIP-32 derived invalid child private key", e)
                    }
                    childPriv = tweaked
                    if (!NativeSecp256k1.secKeyVerify(tweaked)) {
                        throw IllegalStateException("BIP-32 derived out-of-range child private key")
                    }
                    val childPub = compressedPubKeyFor(tweaked)
                    ExtendedKey(tweaked, childPub, ir, depth + 1, fp, index)
                } else {
                    val childUncompressed = try {
                        NativeSecp256k1.pubKeyTweakAdd(compressedPublicKey, il)
                    } catch (e: Exception) {
                        throw IllegalStateException("BIP-32 derived invalid child public key", e)
                    }
                    var childPub: ByteArray? = null
                    try {
                        childPub = NativeSecp256k1.pubKeyCompress(childUncompressed)
                    } finally {
                        if (childPub !== childUncompressed) childUncompressed.fill(0)
                    }
                    ExtendedKey(null, childPub!!, ir, depth + 1, fp, index)
                }
            } catch (t: Throwable) {
                childPriv?.fill(0)
                ir.fill(0)
                throw t
            } finally {
                data.fill(0)
                hmac.fill(0)
                il.fill(0)
            }
        }

        fun derivePath(path: String): ExtendedKey {
            val clean = path.trim().removePrefix("m").removePrefix("/")
            if (clean.isEmpty()) return this
            var current = this
            val intermediates = ArrayList<ExtendedKey>()
            return try {
                for (segment in clean.split('/')) {
                    val hardened = segment.endsWith("'") || segment.endsWith("h") || segment.endsWith("H")
                    val numText = if (hardened) segment.dropLast(1) else segment
                    val rawIndex = numText.toInt()
                    require(rawIndex >= 0) { "Negative BIP-32 path index: $segment" }
                    val childIdx = if (hardened) (rawIndex or HARDENED_BIT) else rawIndex
                    val next = current.deriveChild(childIdx)
                    if (current !== this) {
                        intermediates.add(current)
                    }
                    current = next
                }
                current
            } catch (e: Throwable) {
                if (current !== this) current.zeroize()
                throw e
            } finally {
                for (intermediate in intermediates) {
                    intermediate.zeroize()
                }
            }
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
            val raw = buf.array()
            return try {
                base58CheckEncode(raw)
            } finally {
                raw.fill(0)
            }
        }
    }

    fun fromSeed(seed: ByteArray): ExtendedKey {
        require(seed.size in 16..64) { "BIP-32 seed length must be 16..64 bytes, got ${seed.size}" }
        val i = hmacSha512(MASTER_KEY_SEED, seed)
        val il = i.copyOfRange(0, 32)
        val ir = i.copyOfRange(32, 64)
        return try {
            if (!NativeSecp256k1.secKeyVerify(il)) {
                throw IllegalArgumentException("Invalid BIP-32 master key")
            }
            ExtendedKey(
                privateKey = il,
                compressedPublicKey = compressedPubKeyFor(il),
                chainCode = ir,
                depth = 0,
                parentFingerprint = 0,
                childNumber = 0
            )
        } catch (t: Throwable) {
            il.fill(0)
            ir.fill(0)
            throw t
        } finally {
            i.fill(0)
        }
    }

    fun fromBase58(encoded: String): Pair<Prefix, ExtendedKey> {
        val raw = base58CheckDecode(encoded)
        var chainCode: ByteArray? = null
        var keyBytes: ByteArray? = null
        var priv: ByteArray? = null
        return try {
            require(raw.size == 78) { "Extended key must be 78 bytes, got ${raw.size}" }
            val buf = ByteBuffer.wrap(raw)
            val version = buf.int
            val prefix = Prefix.entries.firstOrNull { it.version == version }
                ?: throw IllegalArgumentException("Unknown extended key version: 0x${version.toUInt().toString(16)}")
            val depth = buf.get().toInt() and 0xff
            val parentFingerprint = buf.int
            val childNumber = buf.int
            if (depth == 0) {
                require(parentFingerprint == 0 && childNumber == 0) {
                    "Invalid BIP-32 root key metadata"
                }
            }
            val parsedChainCode = ByteArray(32).also { buf.get(it) }
            chainCode = parsedChainCode
            val parsedKeyBytes = ByteArray(33).also { buf.get(it) }
            keyBytes = parsedKeyBytes
            if (prefix.isPrivate) {
                require(parsedKeyBytes[0] == 0.toByte()) { "Invalid extended private key marker" }
                val parsedPriv = parsedKeyBytes.copyOfRange(1, 33)
                priv = parsedPriv
                if (!NativeSecp256k1.secKeyVerify(parsedPriv)) {
                    throw IllegalArgumentException("Private key out of range")
                }
                prefix to ExtendedKey(
                    parsedPriv,
                    compressedPubKeyFor(parsedPriv),
                    parsedChainCode,
                    depth,
                    parentFingerprint,
                    childNumber
                )
            } else {
                require(parsedKeyBytes[0] == 0x02.toByte() || parsedKeyBytes[0] == 0x03.toByte()) {
                    "Invalid compressed public key prefix"
                }
                val parsed = try {
                    NativeSecp256k1.pubkeyParse(parsedKeyBytes)
                } catch (e: Exception) {
                    throw IllegalArgumentException("Invalid extended public key point", e)
                }
                var compressed: ByteArray? = null
                try {
                    compressed = NativeSecp256k1.pubKeyCompress(parsed)
                } finally {
                    if (compressed !== parsed) parsed.fill(0)
                }
                prefix to ExtendedKey(null, compressed!!, parsedChainCode, depth, parentFingerprint, childNumber)
            }
        } catch (t: Throwable) {
            priv?.fill(0)
            chainCode?.fill(0)
            throw t
        } finally {
            keyBytes?.fill(0)
            raw.fill(0)
        }
    }

    private fun compressedPubKeyFor(privateKey: ByteArray): ByteArray {
        val uncompressed = NativeSecp256k1.pubkeyCreate(privateKey)
        var compressed: ByteArray? = null
        return try {
            compressed = NativeSecp256k1.pubKeyCompress(uncompressed)
            compressed
        } finally {
            if (compressed !== uncompressed) uncompressed.fill(0)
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
        val copy = input.copyOf()
        val encoded = CharArray(input.size * 2)
        return try {
            var zeros = 0
            while (zeros < input.size && input[zeros] == 0.toByte()) zeros++
            var outStart = encoded.size
            var inStart = zeros
            while (inStart < copy.size) {
                val mod = divmod58(copy, inStart)
                if (copy[inStart] == 0.toByte()) inStart++
                encoded[--outStart] = BASE58_ALPHABET[mod]
            }
            while (outStart < encoded.size && encoded[outStart] == BASE58_ALPHABET[0]) outStart++
            repeat(zeros) { encoded[--outStart] = BASE58_ALPHABET[0] }
            String(encoded, outStart, encoded.size - outStart)
        } finally {
            checksum.fill(0)
            input.fill(0)
            copy.fill(0)
            encoded.fill('\u0000')
        }
    }

    internal fun base58CheckDecode(input: String): ByteArray {
        require(input.isNotEmpty()) { "Empty Base58 string" }
        val input58 = ByteArray(input.length)
        val decoded = ByteArray(input.length)
        var full: ByteArray? = null
        var data: ByteArray? = null
        var checksum: ByteArray? = null
        return try {
            for (i in input.indices) {
                val digit = BASE58_ALPHABET.indexOf(input[i])
                require(digit >= 0) { "Invalid Base58 character: ${input[i]}" }
                input58[i] = digit.toByte()
            }
            var zeros = 0
            while (zeros < input58.size && input58[zeros] == 0.toByte()) zeros++
            var outStart = decoded.size
            var inStart = zeros
            while (inStart < input58.size) {
                val mod = divmod256(input58, inStart)
                if (input58[inStart] == 0.toByte()) inStart++
                decoded[--outStart] = mod.toByte()
            }
            while (outStart < decoded.size && decoded[outStart] == 0.toByte()) outStart++
            val parsedFull = ByteArray(zeros + (decoded.size - outStart))
            full = parsedFull
            System.arraycopy(decoded, outStart, parsedFull, zeros, decoded.size - outStart)
            require(parsedFull.size >= 4) { "Base58Check payload too short" }
            val parsedData = parsedFull.copyOfRange(0, parsedFull.size - 4)
            data = parsedData
            val parsedChecksum = parsedFull.copyOfRange(parsedFull.size - 4, parsedFull.size)
            checksum = parsedChecksum
            require(parsedChecksum.contentEquals(doubleSha256(parsedData).copyOfRange(0, 4))) {
                "Invalid Base58 checksum"
            }
            parsedData
        } catch (t: Throwable) {
            data?.fill(0)
            throw t
        } finally {
            input58.fill(0)
            decoded.fill(0)
            full?.fill(0)
            checksum?.fill(0)
        }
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
