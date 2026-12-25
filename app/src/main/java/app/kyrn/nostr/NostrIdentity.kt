package app.kyrn.nostr

import android.content.Context
import android.util.Log
import app.kyrn.BuildConfig
import app.kyrn.feed.FeedAccount
import app.kyrn.identity.KeyStoreVault
import app.kyrn.identity.TinkFileSecretVault
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest

data class NostrIdentity(
    val privateKeyHex: String,
    val publicKeyHex: String,
    val npub: String,
    val createdAt: Long
) {
    companion object {
        private const val TAG = "NostrIdentity"

        fun generate(): NostrIdentity {
            val (privHex, pubHex) = NostrKeyCrypto.generateKeyPair()
            val npub = Bech32Codec.encode("npub", pubHex.hexToByteArray())
            return NostrIdentity(
                privateKeyHex = privHex,
                publicKeyHex = pubHex,
                npub = npub,
                createdAt = System.currentTimeMillis()
            )
        }

        fun fromPrivateKey(privateKeyHex: String): NostrIdentity {
            val normalized = privateKeyHex.trim().lowercase()
            require(NostrKeyCrypto.isValidPrivateKey(normalized)) { "Invalid private key" }
            val pubHex = NostrKeyCrypto.derivePublicKey(normalized)
            val npub = Bech32Codec.encode("npub", pubHex.hexToByteArray())
            return NostrIdentity(
                privateKeyHex = normalized,
                publicKeyHex = pubHex,
                npub = npub,
                createdAt = System.currentTimeMillis()
            )
        }

        internal fun fromSeed(seed: String): NostrIdentity {
            check(BuildConfig.DEBUG) { "NostrIdentity.fromSeed is restricted to debug/test builds" }
            val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
            val privHex = digest.joinToString("") { "%02x".format(it) }
            digest.fill(0)
            return fromPrivateKey(privHex)
        }
    }

    fun signEvent(event: NostrEvent): NostrEvent = event.sign(privateKeyHex)

    fun getShortNpub(): String =
        if (npub.length > 16) "${npub.take(8)}...${npub.takeLast(8)}" else npub

    override fun toString(): String =
        "NostrIdentity(publicKeyHex=$publicKeyHex, npub=$npub, createdAt=$createdAt)"
}

object NostrIdentityBridge {
    private const val TAG = "NostrIdentityBridge"
    private const val VAULT_NAME = "kyrn_nostr_identity"

    fun currentEventSigner(context: Context): NostrEventSigner? {
        runCatching { FeedAccount.ensureInit(context) }
        return runCatching { AccountEventSigner.create(context) }.getOrNull()
    }

    fun getCurrentNostrIdentity(context: Context): NostrIdentity? {
        runCatching { FeedAccount.ensureInit(context) }
        val feedKey = runCatching { FeedAccount.privateKeyHex(context) }.getOrNull() ?: return null
        return runCatching { NostrIdentity.fromPrivateKey(feedKey) }
            .onFailure { Log.e(TAG, "Failed to derive identity from account key: ${it.javaClass.simpleName}") }
            .getOrNull()
    }

    fun clearAllAssociations(context: Context): Boolean {
        val app = context.applicationContext
        val wiped = runCatching { KeyStoreVault(app, VAULT_NAME).wipe() }.getOrDefault(false)
        if (wiped) return true
        val hasKeyStore = runCatching { KeyStore.getInstance("AndroidKeyStore"); true }.getOrDefault(false)
        if (!hasKeyStore) {
            val f = File(
                TinkFileSecretVault.defaultVaultDir(app),
                KeyStoreVault.backingVaultName(VAULT_NAME)
            )
            return !f.exists()
        }
        return false
    }
}
