package app.kyrn.feed

import app.kyrn.nostr.toHexString
import java.security.SecureRandom

object AccountBinding {
    private val WALLET_SEED_HEX = Regex("^[0-9a-f]{64}$")
    private val secureRandom = SecureRandom()

    fun generateWalletSeedHex(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return bytes.toHexString()
    }

    fun isValidWalletSeedHex(seedHex: String?): Boolean =
        seedHex != null && WALLET_SEED_HEX.matches(seedHex.trim().lowercase())
}
