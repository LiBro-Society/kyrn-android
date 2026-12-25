package app.kyrn.base

import org.bouncycastle.crypto.digests.KeccakDigest

object Keccak {
    const val DIGEST_SIZE_BYTES: Int = 32

    fun keccak256(bytes: ByteArray): ByteArray = keccak256(bytes, 0, bytes.size)

    fun keccak256(bytes: ByteArray, offset: Int, length: Int): ByteArray {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length) {
            "Invalid slice offset=$offset length=$length for array size=${bytes.size}"
        }
        val digest = KeccakDigest(256)
        if (length > 0) {
            digest.update(bytes, offset, length)
        }
        return ByteArray(DIGEST_SIZE_BYTES).also { digest.doFinal(it, 0) }
    }
}
