package app.kyrn.play.core

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom

object CommitRevealRng {
    const val NONCE_BYTES = 32
    const val NONCE_HEX_LENGTH = 64
    const val SEED_BYTES = 32

    private val DOMAIN_COMMIT = "kyrn-play-commit-v1\u0000".toByteArray(Charsets.UTF_8)
    private val DOMAIN_SEED = "kyrn-play-seed-v1\u0000".toByteArray(Charsets.UTF_8)
    private val DOMAIN_RNG = "kyrn-play-rng-v1\u0000".toByteArray(Charsets.UTF_8)

    private val HEX64_LOWER = Regex("^[0-9a-f]{64}$")
    private val SESSION_ID_REGEX = GameWireCodec.SESSION_ID_REGEX
    private const val UINT32_SPACE = 0x1_0000_0000L

    fun generateNonceHex(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(NONCE_BYTES)
        random.nextBytes(bytes)
        return bytes.toLowerHex()
    }

    fun computeCommitment(
        nonceHex: String,
        sessionId: String,
        seq: Long,
        playerPubkeyHex: String
    ): String = computeCommitmentBytes(nonceHex, sessionId, seq, playerPubkeyHex).toLowerHex()

    fun verifyReveal(
        commitmentHex: String,
        nonceHex: String,
        sessionId: String,
        seq: Long,
        playerPubkeyHex: String
    ): Boolean {
        if (!HEX64_LOWER.matches(commitmentHex)) return false
        if (!HEX64_LOWER.matches(nonceHex)) return false
        if (!HEX64_LOWER.matches(playerPubkeyHex)) return false
        if (!SESSION_ID_REGEX.matches(sessionId)) return false
        if (seq < 0L) return false
        val expected = hexToBytes(commitmentHex) ?: return false
        val actual = computeCommitmentBytes(nonceHex, sessionId, seq, playerPubkeyHex)
        return MessageDigest.isEqual(expected, actual)
    }

    fun deriveSeed(
        sessionId: String,
        seq: Long,
        revealedNoncesByPlayer: Map<String, String>
    ): ByteArray {
        require(SESSION_ID_REGEX.matches(sessionId)) { "Invalid session id" }
        require(seq >= 0L) { "seq must be >= 0" }
        require(revealedNoncesByPlayer.isNotEmpty()) { "At least one revealed nonce is required" }

        val sorted = revealedNoncesByPlayer.entries.sortedBy { it.key }
        val sidBytes = hexToBytes(sessionId) ?: throw IllegalArgumentException("Invalid session id")
        val md = MessageDigest.getInstance("SHA-256")
        md.update(DOMAIN_SEED)
        md.update(sidBytes)
        md.update(longToBeBytes(seq))
        md.update(intToBeBytes(sorted.size))
        for ((pubkeyHex, nonceHex) in sorted) {
            require(HEX64_LOWER.matches(pubkeyHex)) { "Invalid player pubkey hex" }
            require(HEX64_LOWER.matches(nonceHex)) { "Invalid nonce hex" }
            val pkBytes = hexToBytes(pubkeyHex) ?: throw IllegalArgumentException("Invalid pubkey hex")
            val nonceBytes = hexToBytes(nonceHex) ?: throw IllegalArgumentException("Invalid nonce hex")
            md.update(pkBytes)
            md.update(nonceBytes)
        }
        return md.digest()
    }

    fun deriveUniformInt(seed: ByteArray, step: Int, bound: Int): Int {
        require(seed.size == SEED_BYTES) { "seed must be $SEED_BYTES bytes" }
        require(step >= 0) { "step must be >= 0" }
        require(bound >= 1) { "bound must be >= 1" }
        if (bound == 1) return 0

        val b = bound.toLong()
        val limit = (UINT32_SPACE / b) * b
        var counter = 0
        while (true) {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(DOMAIN_RNG)
            md.update(seed)
            md.update(intToBeBytes(step))
            md.update(intToBeBytes(counter))
            val digest = md.digest()
            val buf = ByteBuffer.wrap(digest)
            for (i in 0 until 8) {
                val sample = buf.int.toLong() and 0xFFFF_FFFFL
                if (sample < limit) {
                    return (sample % b).toInt()
                }
            }
            counter++
        }
    }

    private fun computeCommitmentBytes(
        nonceHex: String,
        sessionId: String,
        seq: Long,
        playerPubkeyHex: String
    ): ByteArray {
        require(HEX64_LOWER.matches(nonceHex)) { "nonceHex must be 64 lowercase hex characters" }
        require(HEX64_LOWER.matches(playerPubkeyHex)) { "playerPubkeyHex must be 64 lowercase hex characters" }
        require(SESSION_ID_REGEX.matches(sessionId)) { "Invalid session id" }
        require(seq >= 0L) { "seq must be >= 0" }
        val sidBytes = hexToBytes(sessionId) ?: throw IllegalArgumentException("Invalid session id")
        val pkBytes = hexToBytes(playerPubkeyHex) ?: throw IllegalArgumentException("Invalid player pubkey hex")
        val nonceBytes = hexToBytes(nonceHex) ?: throw IllegalArgumentException("Invalid nonce hex")
        val md = MessageDigest.getInstance("SHA-256")
        md.update(DOMAIN_COMMIT)
        md.update(sidBytes)
        md.update(longToBeBytes(seq))
        md.update(pkBytes)
        md.update(nonceBytes)
        return md.digest()
    }

    private fun longToBeBytes(value: Long): ByteArray =
        ByteBuffer.allocate(8).putLong(value).array()

    private fun intToBeBytes(value: Int): ByteArray =
        ByteBuffer.allocate(4).putInt(value).array()

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun ByteArray.toLowerHex(): String {
        val hexChars = "0123456789abcdef"
        val out = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }
}
