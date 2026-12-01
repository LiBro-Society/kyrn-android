package com.bitchat.android.feed

import com.bitchat.android.model.BoundNostrAccount
import com.bitchat.android.model.LocalAccountBinding
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.nostr.hexToByteArray
import com.bitchat.android.nostr.toHexString
import java.security.MessageDigest
import java.security.SecureRandom

typealias BoundAccount = BoundNostrAccount

/**
 * Cryptographic proof-of-possession binding between a peer's mesh Noise/Ed25519 identity
 * and its Nostr pubkey. Pure Kotlin (no Android classes) so unit tests run directly on the JVM.
 */
object AccountBinding {
    const val BIND_PREFIX = "bitchat-account-bind-v1"

    private val PEER_ID_HEX = Regex("^[0-9a-f]{16}$")
    private val WALLET_SEED_HEX = Regex("^[0-9a-f]{64}$")
    private val secureRandom = SecureRandom()

    init {
        LocalAccountBinding.verifier = ::verify
    }

    /** Ensures [LocalAccountBinding.verifier] is installed before background mesh traffic starts. */
    fun registerVerifier() {
        LocalAccountBinding.verifier = ::verify
    }

    /** Generates a fresh random 32-byte wallet seed (64 lowercase hex chars). */
    fun generateWalletSeedHex(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return bytes.toHexString()
    }

    /** Returns true if [seedHex] is a valid 32-byte hex wallet seed. */
    fun isValidWalletSeedHex(seedHex: String?): Boolean =
        seedHex != null && WALLET_SEED_HEX.matches(seedHex.trim().lowercase())

    /**
     * Computes SHA-256("bitchat-account-bind-v1" || peerId(8B) || noisePub(32B) || ed25519Pub(32B) || nostrPub(32B)).
     */
    fun signingPayloadHash(
        peerIdHex: String,
        noisePublicKey: ByteArray,
        signingPublicKey: ByteArray,
        nostrPubkeyBytes: ByteArray
    ): ByteArray? {
        val normPeer = peerIdHex.trim().lowercase()
        if (!PEER_ID_HEX.matches(normPeer)) return null
        if (noisePublicKey.size != 32 || signingPublicKey.size != 32 || nostrPubkeyBytes.size != 32) {
            return null
        }
        val peerIdBytes = normPeer.hexToByteArray()
        val prefixBytes = BIND_PREFIX.toByteArray(Charsets.US_ASCII)
        val message = ByteArray(prefixBytes.size + peerIdBytes.size + 32 + 32 + 32)
        var offset = 0
        System.arraycopy(prefixBytes, 0, message, offset, prefixBytes.size); offset += prefixBytes.size
        System.arraycopy(peerIdBytes, 0, message, offset, peerIdBytes.size); offset += peerIdBytes.size
        System.arraycopy(noisePublicKey, 0, message, offset, 32); offset += 32
        System.arraycopy(signingPublicKey, 0, message, offset, 32); offset += 32
        System.arraycopy(nostrPubkeyBytes, 0, message, offset, 32)
        return MessageDigest.getInstance("SHA-256").digest(message)
    }

    /** Signs a proof binding [peerIdHex] + mesh keys to [nostrPrivateKeyHex]. */
    fun create(
        peerIdHex: String,
        noisePublicKey: ByteArray,
        signingPublicKey: ByteArray,
        nostrPrivateKeyHex: String
    ): BoundNostrAccount? {
        val normPriv = nostrPrivateKeyHex.trim().lowercase()
        if (!NostrCrypto.isValidPrivateKey(normPriv)) return null
        val pubHex = try {
            NostrCrypto.derivePublicKey(normPriv)
        } catch (_: Exception) {
            return null
        }
        val pubBytes = pubHex.hexToByteArray()
        val hash = signingPayloadHash(peerIdHex, noisePublicKey, signingPublicKey, pubBytes) ?: return null
        val sigHex = try {
            NostrCrypto.schnorrSign(hash, normPriv)
        } catch (_: Exception) {
            return null
        }
        if (!NostrCrypto.schnorrVerify(hash, sigHex, pubHex)) return null
        return BoundNostrAccount(pubBytes, sigHex.hexToByteArray())
    }

    /** Verifies TLV 0xE2 + 0xE3 and returns the verified lowercase 64-char Nostr pubkey hex, or null. */
    fun verify(
        peerIdHex: String,
        noisePublicKey: ByteArray,
        signingPublicKey: ByteArray,
        nostrPubkeyBytes: ByteArray?,
        schnorrProofBytes: ByteArray?
    ): String? {
        if (nostrPubkeyBytes == null || schnorrProofBytes == null) return null
        if (nostrPubkeyBytes.size != 32 || schnorrProofBytes.size != 64) return null
        val pubHex = nostrPubkeyBytes.toHexString()
        if (!NostrCrypto.isValidPublicKey(pubHex)) return null
        val hash = signingPayloadHash(peerIdHex, noisePublicKey, signingPublicKey, nostrPubkeyBytes) ?: return null
        val sigHex = schnorrProofBytes.toHexString()
        return if (NostrCrypto.schnorrVerify(hash, sigHex, pubHex)) pubHex else null
    }
}
