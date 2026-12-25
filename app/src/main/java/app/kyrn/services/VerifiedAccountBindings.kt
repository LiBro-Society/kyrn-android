package app.kyrn.services

import android.content.Context
import app.kyrn.identity.IdentityVault
import app.kyrn.identity.KeyStoreVault
import app.kyrn.identity.TinkFileSecretVault
import java.io.File
import java.security.KeyStore

object VerifiedAccountBindings {
    @Volatile
    private var identityVault: IdentityVault? = null

    @Volatile
    private var injectedForTest: Boolean = false

    private fun vault(context: Context): IdentityVault =
        identityVault ?: synchronized(this) {
            identityVault ?: IdentityVault(context.applicationContext).also { identityVault = it }
        }

    internal fun resetForTest(vault: IdentityVault? = null) = synchronized(this) {
        identityVault = vault
        injectedForTest = vault != null
    }

    fun record(context: Context, noisePublicKey: ByteArray, accountPubkeyHex: String) {
        if (noisePublicKey.size != 32) return
        val account = IdentityVault.normalizeHex64(accountPubkeyHex.trim()) ?: return
        if (!app.kyrn.nostr.NostrKeyCrypto.isValidPublicKey(account)) return
        val fp = ContactStore.fingerprintHex(noisePublicKey).lowercase()
        val changed = synchronized(this) {
            val v = vault(context)
            if (v.accountForPeer(fp) == account) return@synchronized false
            v.recordVerifiedBinding(fp, account)
        }
        if (changed) {
            listeners.forEach { runCatching { it() } }
        }
    }

    fun removeForNoiseKey(context: Context, noisePublicKey: ByteArray) {
        if (noisePublicKey.size != 32) return
        val fp = ContactStore.fingerprintHex(noisePublicKey).lowercase()
        val changed = synchronized(this) {
            val v = vault(context)
            if (v.accountForPeer(fp) == null) return@synchronized false
            v.removeBinding(fp)
        }
        if (changed) {
            listeners.forEach { runCatching { it() } }
        }
    }

    private val listeners = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()

    fun addListener(listener: () -> Unit) { listeners.add(listener) }
    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }

    @Synchronized
    fun fingerprintsForAccounts(context: Context, accounts: Set<String>): Set<String> {
        if (accounts.isEmpty()) return emptySet()
        val normalized = accounts.mapNotNull { IdentityVault.normalizeHex64(it.trim()) }.toSet()
        if (normalized.isEmpty()) return emptySet()
        val bindings = vault(context).allBindings()
        val out = LinkedHashSet<String>()
        for ((peerFp, binding) in bindings) {
            if (binding.accountPubkeyHex in normalized) {
                out.add(peerFp)
            }
        }
        return out
    }

    @Synchronized
    fun hasVerifiedAccount(context: Context, accountPubkeyHex: String): Boolean {
        val account = IdentityVault.normalizeHex64(accountPubkeyHex.trim()) ?: return false
        return vault(context).peersForAccount(account).isNotEmpty()
    }

    @Synchronized
    fun accountForFingerprint(context: Context, fingerprint: String?): String? {
        val fp = fingerprint?.trim() ?: return null
        return vault(context).accountForPeer(fp)
    }

    fun accountForNoiseKey(context: Context, noisePublicKey: ByteArray?): String? =
        noisePublicKey?.takeIf { it.size == 32 }?.let { accountForFingerprint(context, ContactStore.fingerprintHex(it)) }

    fun isVerifiedBinding(context: Context, noisePublicKey: ByteArray?, nostrPubkey: String?): Boolean {
        val claimedHex = nostrPubkey?.let { ContactStore.nostrPubkeyHex(it) } ?: return false
        val verifiedHex = accountForNoiseKey(context, noisePublicKey) ?: return false
        return verifiedHex.equals(claimedHex, ignoreCase = true)
    }

    fun verifiedNpubForNoiseKey(context: Context, noisePublicKey: ByteArray?): String? =
        accountForNoiseKey(context, noisePublicKey)?.let { ContactStore.npubFromHex(it) }

    fun wipe(context: Context): Boolean {
        val cleared = synchronized(this) {
            val app = context.applicationContext
            val isInjectedTestVault = injectedForTest
            val v = vault(app)
            val wiped = try {
                v.wipe()
            } catch (_: Exception) {
                false
            }
            val ok = if (wiped) {
                true
            } else if (!isInjectedTestVault) {
                val hasKeyStore = runCatching { KeyStore.getInstance("AndroidKeyStore"); true }.getOrDefault(false)
                if (!hasKeyStore) {
                    val f = File(
                        TinkFileSecretVault.defaultVaultDir(app),
                        KeyStoreVault.backingVaultName(IdentityVault.VAULT_NAME)
                    )
                    !f.exists()
                } else {
                    false
                }
            } else {
                false
            }
            if (!isInjectedTestVault) {
                identityVault = null
            }
            ok
        }
        listeners.forEach { runCatching { it() } }
        return cleared
    }
}
