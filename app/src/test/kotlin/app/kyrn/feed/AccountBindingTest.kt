package app.kyrn.feed

import app.kyrn.kaspa.core.KaspaWalletKey
import app.kyrn.nostr.NostrKeyCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountBindingTest {
    @Test
    fun walletSeedValidationAcceptsOnly64HexChars() {
        val seed = AccountBinding.generateWalletSeedHex()
        assertTrue(AccountBinding.isValidWalletSeedHex(seed))
        assertTrue(AccountBinding.isValidWalletSeedHex(seed.uppercase()))
        assertFalse(AccountBinding.isValidWalletSeedHex(null))
        assertFalse(AccountBinding.isValidWalletSeedHex(""))
        assertFalse(AccountBinding.isValidWalletSeedHex("zz".repeat(32)))
        assertFalse(AccountBinding.isValidWalletSeedHex("aa".repeat(31)))
    }

    @Test
    fun derivedKaspaKeyFromWalletSeedIsDeterministicBip32AndValid() {
        val seed1 = AccountBinding.generateWalletSeedHex()
        val seed2 = AccountBinding.generateWalletSeedHex()

        val kaspa1a = KaspaWalletKey.fromWalletSeedHex(seed1)
            ?.privateKey?.joinToString("") { "%02x".format(it) }
        val kaspa1b = KaspaWalletKey.fromWalletSeedHex(seed1.uppercase())
            ?.privateKey?.joinToString("") { "%02x".format(it) }
        val kaspa2 = KaspaWalletKey.fromWalletSeedHex(seed2)
            ?.privateKey?.joinToString("") { "%02x".format(it) }

        assertNotNull(kaspa1a)
        assertNotNull(kaspa2)
        assertEquals(kaspa1a, kaspa1b)
        assertNotEquals(seed1, kaspa1a)
        assertNotEquals(kaspa1a, kaspa2)
        assertTrue(NostrKeyCrypto.isValidPrivateKey(kaspa1a!!))
        assertTrue(NostrKeyCrypto.isValidPrivateKey(kaspa2!!))
    }
}
