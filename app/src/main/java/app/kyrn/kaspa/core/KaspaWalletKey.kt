package app.kyrn.kaspa.core

object KaspaWalletKey {
    const val DERIVATION_PATH = "m/44'/111111'/0'/0/0"

    data class DerivedWallet(
        val recoveryWords: List<String>,
        val privateKey: ByteArray,
        val publicKeyXOnly: ByteArray,
        val address: String
    ) {
        val phrase: String get() = recoveryWords.joinToString(" ")

        fun zeroize() {
            privateKey.fill(0)
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DerivedWallet) return false
            return recoveryWords == other.recoveryWords &&
                privateKey.contentEquals(other.privateKey) &&
                publicKeyXOnly.contentEquals(other.publicKeyXOnly) &&
                address == other.address
        }

        override fun hashCode(): Int {
            var result = recoveryWords.hashCode()
            result = 31 * result + privateKey.contentHashCode()
            result = 31 * result + publicKeyXOnly.contentHashCode()
            result = 31 * result + address.hashCode()
            return result
        }

        override fun toString(): String = "DerivedWallet(address=$address)"
    }

    fun fromWalletSeedBytes(
        entropy: ByteArray?,
        prefix: String = KaspaAddress.MAINNET_PREFIX,
        path: String = DERIVATION_PATH
    ): DerivedWallet? {
        if (entropy == null || entropy.size != 32) return null
        return try {
            val words = Bip39.entropyToMnemonic(entropy)
            fromMnemonic(words, prefix = prefix, path = path)
        } catch (_: Exception) {
            null
        }
    }

    fun fromWalletSeedHex(walletSeedHex: String?): DerivedWallet? {
        val clean = walletSeedHex?.trim()?.lowercase() ?: return null
        if (clean.length != 64 || !clean.all { it in '0'..'9' || it in 'a'..'f' }) return null
        val entropy = ByteArray(32) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        return try {
            fromWalletSeedBytes(entropy)
        } finally {
            entropy.fill(0)
        }
    }

    inline fun <T> useSigningKey(
        entropy: ByteArray,
        prefix: String = KaspaAddress.MAINNET_PREFIX,
        path: String = DERIVATION_PATH,
        block: (DerivedWallet) -> T
    ): T? {
        val wallet = fromWalletSeedBytes(entropy, prefix = prefix, path = path) ?: return null
        return try {
            block(wallet)
        } finally {
            wallet.zeroize()
        }
    }

    fun fromMnemonic(
        words: List<String>,
        prefix: String = KaspaAddress.MAINNET_PREFIX,
        path: String = DERIVATION_PATH
    ): DerivedWallet {
        require(Bip39.isValidMnemonic(words)) { "Invalid BIP-39 mnemonic" }
        val seed = Bip39.mnemonicToSeed(words, "")
        var master: Bip32.ExtendedKey? = null
        var child: Bip32.ExtendedKey? = null
        return try {
            master = Bip32.fromSeed(seed)
            child = master.derivePath(path)
            val priv = child.privateKey?.copyOf() ?: error("Expected private key at $path")
            val pubXOnly = Schnorr.publicKeyXOnly(priv)
            val address = KaspaAddress.encode(prefix, 0x00, pubXOnly)
            DerivedWallet(
                recoveryWords = words,
                privateKey = priv,
                publicKeyXOnly = pubXOnly,
                address = address
            )
        } finally {
            seed.fill(0)
            master?.privateKey?.fill(0)
            master?.chainCode?.fill(0)
            child?.privateKey?.fill(0)
            child?.chainCode?.fill(0)
        }
    }
}
