package app.kyrn.base

import app.kyrn.kaspa.core.Bip39
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class BaseKeyDerivationVectorTest {
    private data class DerivationVector(
        val entropyHex: String,
        val phrase: String,
        val path: String,
        val privateKeyHex: String,
        val compressedPublicKeyHex: String,
        val uncompressedPublicKeyHex: String,
        val address: String
    )

    private fun String.hexToBytes(): ByteArray {
        val clean = removePrefix("0x")
        if (clean.isEmpty()) return ByteArray(0)
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun ByteArray.toHex0x(): String =
        "0x" + joinToString("") { "%02x".format(Locale.ROOT, it) }

    @Test
    fun derivation24WordEntropyVectorsMatchEthers() {
        val vectors = listOf(
            DerivationVector(
                entropyHex = "0x0000000000000000000000000000000000000000000000000000000000000000",
                phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon art",
                path = "m/44'/60'/0'/0/0",
                privateKeyHex = "0x1053fae1b3ac64f178bcc21026fd06a3f4544ec2f35338b001f02d1d8efa3d5f",
                compressedPublicKeyHex = "0x02dc286c821c7490afbe20a79d13123b9f41f3d7ef21e4a9caacd22f5983b28eca",
                uncompressedPublicKeyHex = "0x04dc286c821c7490afbe20a79d13123b9f41f3d7ef21e4a9caacd22f5983b28eca0e4dbd5624505a2c968fec15f25990c7324736890f6d0f74241f98e4259c1d42",
                address = "0xF278cF59F82eDcf871d630F28EcC8056f25C1cdb"
            ),
            DerivationVector(
                entropyHex = "0x7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f",
                phrase = "legal winner thank year wave sausage worth useful legal winner thank year wave sausage worth useful legal winner thank year wave sausage worth title",
                path = "m/44'/60'/0'/0/0",
                privateKeyHex = "0xff25e57518abf6647749e5ebffbd8ab4382519f5f7a7d82db5365b18e464f4df",
                compressedPublicKeyHex = "0x0358a885518736065b391e67ec3b4e38c3b3c6518b7f84d34a62e781494bd0af85",
                uncompressedPublicKeyHex = "0x0458a885518736065b391e67ec3b4e38c3b3c6518b7f84d34a62e781494bd0af856b073daac94ba8f879576fb0fac31a01992ac2b69db8027263741b8238b514b5",
                address = "0x2f826cb22E80a2c40f149Ecb92b2Fa5ecBf67170"
            ),
            DerivationVector(
                entropyHex = "0x8080808080808080808080808080808080808080808080808080808080808080",
                phrase = "letter advice cage absurd amount doctor acoustic avoid letter advice cage absurd amount doctor acoustic avoid letter advice cage absurd amount doctor acoustic bless",
                path = "m/44'/60'/0'/0/0",
                privateKeyHex = "0x30534b1bded1d468262758af1c0c0868747d2db4341d2856da2aef4ca8efbcd9",
                compressedPublicKeyHex = "0x03810fa672349dc6e615b4a7b5835cbc5d20717c3d3f43259aaa6332150b67c6b4",
                uncompressedPublicKeyHex = "0x04810fa672349dc6e615b4a7b5835cbc5d20717c3d3f43259aaa6332150b67c6b41ed78841037885744a0b73cae5fd2d37bdae9bb3cf446233b1fab0ca29ebb965",
                address = "0xc6e4A4f5A9743fAB9bC8D648499e63E083d2519A"
            ),
            DerivationVector(
                entropyHex = "0xffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
                phrase = "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo vote",
                path = "m/44'/60'/0'/0/0",
                privateKeyHex = "0x105434ca932be16664cb5e44e5b006728577dd757440d068e6d15ef52c15a82f",
                compressedPublicKeyHex = "0x02bd51e5b1a6e8271e1f87d2464b856790800c6c5fd38acdf1cee73857735fc8a4",
                uncompressedPublicKeyHex = "0x04bd51e5b1a6e8271e1f87d2464b856790800c6c5fd38acdf1cee73857735fc8a408496399dbebc93f857a954afba35bf0176ce5c836ce6653b3a6993e35de9050",
                address = "0x1959f5f4979c5Cd87D5CB75c678c770515cb5E0E"
            ),
            DerivationVector(
                entropyHex = "0x68a79eaca2324873eacc50cb9c6eca8cc68ea5d936f98787c60c7ebc74e6ce7c",
                phrase = "hamster diagram private dutch cause delay private meat slide toddler razor book happy fancy gospel tennis maple dilemma loan word shrug inflict delay length",
                path = "m/44'/60'/0'/0/0",
                privateKeyHex = "0xd224f35c694af7f12be4ba18ac5a9e1ac774633200ab2302d23839cef0a12f03",
                compressedPublicKeyHex = "0x03dc967646bef5e7c5152bbe678c1eb681f764fcc9c2bef4ac00671c83282b2c83",
                uncompressedPublicKeyHex = "0x04dc967646bef5e7c5152bbe678c1eb681f764fcc9c2bef4ac00671c83282b2c83368d03a154f2f6dd8a2cbc7fca8fa9cab21b7396b6590d8000b3c5c65d3199d5",
                address = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
            )
        )

        for (v in vectors) {
            val entropy = v.entropyHex.hexToBytes()
            val words = Bip39.entropyToMnemonic(entropy)
            assertEquals(v.phrase, words.joinToString(" "))
            assertEquals(v.address, BaseKeyDerivation.addressFromEntropy(entropy, path = v.path))
            assertEquals(v.address, BaseKeyDerivation.addressFromMnemonic(words, path = v.path))

            val matchedAddress = BaseKeyDerivation.useBaseSigningKey(entropy, path = v.path) { priv, addr ->
                assertEquals(v.privateKeyHex, priv.toHex0x())
                assertEquals(v.address, addr)
                assertEquals(v.compressedPublicKeyHex, BaseKeyDerivation.compressedPublicKey(priv).toHex0x())
                assertEquals(v.uncompressedPublicKeyHex, BaseKeyDerivation.uncompressedPublicKey(priv).toHex0x())
                addr
            }
            assertEquals(v.address, matchedAddress)
        }
    }

    @Test
    fun derivation12WordPhraseMatchesEthers() {
        val phrase12 =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        val expectedPriv = "0x1ab42cc412b618bdea3a599e3c9bae199ebf030895b039e9db1e30dafb12b727"
        val expectedAddr = "0x9858EfFD232B4033E47d90003D41EC34EcaEda94"

        val words = phrase12.split(" ")
        assertEquals(expectedAddr, BaseKeyDerivation.addressFromMnemonic(words))

        val derivedAddr = BaseKeyDerivation.useBaseSigningKeyFromMnemonic(words) { priv, addr ->
            assertEquals(expectedPriv, priv.toHex0x())
            assertEquals(expectedAddr, addr)
            addr
        }
        assertEquals(expectedAddr, derivedAddr)

        val noisyWords = words.mapIndexed { idx, w ->
            if (idx % 2 == 0) " ${w.uppercase(Locale.ROOT)} " else w
        }
        assertEquals(expectedAddr, BaseKeyDerivation.addressFromMnemonic(noisyWords))
    }

    @Test
    fun useBaseSigningKeyZeroesKeyBufferOnSuccessAndException() {
        val entropy = "0x68a79eaca2324873eacc50cb9c6eca8cc68ea5d936f98787c60c7ebc74e6ce7c".hexToBytes()
        val expectedAddr = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        val expectedPriv = "0xd224f35c694af7f12be4ba18ac5a9e1ac774633200ab2302d23839cef0a12f03"

        var leakedRef: ByteArray? = null
        val addr = BaseKeyDerivation.useBaseSigningKey(entropy) { priv, derivedAddr ->
            leakedRef = priv
            assertEquals(32, priv.size)
            assertTrue(priv.any { it != 0.toByte() })
            derivedAddr
        }
        assertEquals(expectedAddr, addr)
        assertTrue("Private key buffer must be zeroed after useBaseSigningKey", leakedRef!!.all { it == 0.toByte() })

        var leakedOnThrow: ByteArray? = null
        var threw = false
        try {
            BaseKeyDerivation.useBaseSigningKey(entropy) { priv, _ ->
                leakedOnThrow = priv
                assertTrue(priv.any { it != 0.toByte() })
                throw IllegalStateException("simulated failure")
            }
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertTrue("Private key buffer must be zeroed on exception", leakedOnThrow!!.all { it == 0.toByte() })

        val words12 =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
                .split(" ")
        var leakedMnemonicRef: ByteArray? = null
        BaseKeyDerivation.useBaseSigningKeyFromMnemonic(words12) { priv, _ ->
            leakedMnemonicRef = priv
            assertTrue(priv.any { it != 0.toByte() })
        }
        assertTrue(leakedMnemonicRef!!.all { it == 0.toByte() })

        val derived = BaseKeyDerivation.deriveFromEntropyInternal(entropy)!!
        try {
            val summary = derived.toString()
            assertTrue(summary.contains(expectedAddr))
            assertFalse(summary.contains(expectedPriv.removePrefix("0x")))
        } finally {
            derived.zeroize()
        }
    }

    @Test
    fun invalidEntropyAndMnemonicFailClosed() {
        assertNull(BaseKeyDerivation.addressFromEntropy(null))
        assertNull(BaseKeyDerivation.addressFromEntropy(ByteArray(0)))
        assertNull(BaseKeyDerivation.addressFromEntropy(ByteArray(16)))
        assertNull(BaseKeyDerivation.addressFromEntropy(ByteArray(31)))
        assertNull(BaseKeyDerivation.addressFromEntropy(ByteArray(33)))

        var invoked = false
        assertNull(BaseKeyDerivation.useBaseSigningKey(null) { _, _ -> invoked = true })
        assertNull(BaseKeyDerivation.useBaseSigningKey(ByteArray(16)) { _, _ -> invoked = true })
        assertFalse(invoked)

        val badChecksum =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon"
                .split(" ")
        var threw = false
        try {
            BaseKeyDerivation.addressFromMnemonic(badChecksum)
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Invalid BIP-39 mnemonic must throw", threw)
    }
}
