package app.kyrn.nostr

import android.content.Context
import android.util.Log
import app.kyrn.feed.FeedAccount
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters

object PqAccountKey {
    private const val TAG = "PqAccountKey"
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    private fun ownPubkey(): String? =
        FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()?.takeIf { HEX64.matches(it) }

    fun ownPublicKey(context: Context, expectedPubkeyHex: String? = null): ByteArray? =
        withOwnSeed(context, expectedPubkeyHex) { seed, own -> PqKeys.publicKeyFor(seed, own) }

    fun <T : Any> useOwnPrivateKey(context: Context, block: (MLKEMPrivateKeyParameters) -> T): T? =
        withOwnSeed(context, null) { seed, own -> PqKeys.withPrivateKey(seed, own, block) }

    private fun <T : Any> withOwnSeed(
        context: Context,
        expectedPubkeyHex: String?,
        block: (ByteArray, ByteArray) -> T
    ): T? {
        val before = ownPubkey() ?: return null
        if (expectedPubkeyHex != null && before != expectedPubkeyHex.trim().lowercase()) return null
        val own = before.hexToByteArray()
        val result = try {
            FeedAccount.useWalletSeedBytes(context.applicationContext) { seed -> block(seed, own) }
        } catch (_: Exception) {
            null
        }
        if (result == null) {
            Log.i(TAG, "No PQ key")
            return null
        }
        if (ownPubkey() != before) return null
        return result
    }
}
