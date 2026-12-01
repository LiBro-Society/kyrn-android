package com.bitchat.android.kaspa.core

/**
 * Standard Kaspa HD wallet key derivation (BIP-39 24-word mnemonic -> BIP-32 Gen1 `m/44'/111111'/0'/0/0`).
 *
 * The 32-byte `wallet_seed_hex` entropy stored in [FeedAccount] maps bijectively to the 24-word
 * BIP-39 phrase shown on the Recovery Words screen so typing those 24 words into Kaspium or
 * Kaspa NG derives the exact same mainnet address and spendable keys.
 */
object KaspaWalletKey {
    const val DERIVATION_PATH = "m/44'/111111'/0'/0/0"

    data class DerivedWallet(
        val recoveryWords: List<String>,
        val privateKey: ByteArray,
        val privateKeyHex: String,
        val publicKeyXOnly: ByteArray,
        val address: String
    ) {
        val phrase: String get() = recoveryWords.joinToString(" ")

        override fun toString(): String = "DerivedWallet(address=$address)"
    }

    fun fromWalletSeedHex(walletSeedHex: String?): DerivedWallet? {
        val clean = walletSeedHex?.trim()?.lowercase() ?: return null
        if (clean.length != 64 || !clean.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return try {
            val entropy = ByteArray(32) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            val words = Bip39.entropyToMnemonic(entropy)
            fromMnemonic(words)
        } catch (_: Exception) {
            null
        }
    }

    fun fromMnemonic(
        words: List<String>,
        prefix: String = KaspaAddress.MAINNET_PREFIX,
        path: String = DERIVATION_PATH
    ): DerivedWallet {
        require(Bip39.isValidMnemonic(words)) { "Invalid BIP-39 mnemonic" }
        val seed = Bip39.mnemonicToSeed(words, "")
        val master = Bip32.fromSeed(seed)
        val child = master.derivePath(path)
        val priv = child.privateKey ?: error("Expected private key at $path")
        val pubXOnly = Schnorr.publicKeyXOnly(priv)
        val address = KaspaAddress.encode(prefix, 0x00, pubXOnly)
        return DerivedWallet(
            recoveryWords = words,
            privateKey = priv,
            privateKeyHex = priv.joinToString("") { "%02x".format(it) },
            publicKeyXOnly = pubXOnly,
            address = address
        )
    }
}
