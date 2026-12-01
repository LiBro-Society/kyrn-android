package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.Bip32
import com.bitchat.android.kaspa.core.Bip39
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaWalletKey
import com.bitchat.android.kaspa.core.Schnorr
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies pure-Kotlin BIP-39 + BIP-32 (`m/44'/111111'/0'/0/0`) wallet key derivation against:
 * 1. Official BIP-39 256-bit test vectors (`trezor/python-mnemonic/vectors.json`) + NFKD passphrase handling.
 * 2. Official BIP-32 test vectors 1, 2, and 3 (including leading-zero private keys).
 * 3. Published upstream `rusty-kaspa` Gen1 derivation vectors (`kaspanet/rusty-kaspa`,
 *    `wallet/keys/src/derivation/gen1/hd.rs` tests `hd_wallet_gen1`, `wallet_from_mnemonic`,
 *    and `address_test_by_ktrv`).
 */
class WalletKeysVectorTest {

    private fun String.hexToBytes(): ByteArray =
        ByteArray(length / 2) { i -> substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    // --- 1. Official BIP-39 256-bit (24-word) vectors + NFKD ---------------------------

    @Test
    fun bip39WordlistDigestAndOfficial24WordVectorsMatch() {
        assertEquals(2048, Bip39.words().size)

        // All 8 official 256-bit English vectors from trezor/python-mnemonic/vectors.json (passphrase "TREZOR")
        val vectors256 = listOf(
            Triple(
                "0000000000000000000000000000000000000000000000000000000000000000",
                "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon art",
                "bda85446c68413707090a52022edd26a1c9462295029f2e60cd7c4f2bbd3097170af7a4d73245cafa9c3cca8d561a7c3de6f5d4a10be8ed2a5e608d68f92fcc8"
            ),
            Triple(
                "7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f",
                "legal winner thank year wave sausage worth useful legal winner thank year wave sausage worth useful legal winner thank year wave sausage worth title",
                "bc09fca1804f7e69da93c2f2028eb238c227f2e9dda30cd63699232578480a4021b146ad717fbb7e451ce9eb835f43620bf5c514db0f8add49f5d121449d3e87"
            ),
            Triple(
                "8080808080808080808080808080808080808080808080808080808080808080",
                "letter advice cage absurd amount doctor acoustic avoid letter advice cage absurd amount doctor acoustic avoid letter advice cage absurd amount doctor acoustic bless",
                "c0c519bd0e91a2ed54357d9d1ebef6f5af218a153624cf4f2da911a0ed8f7a09e2ef61af0aca007096df430022f7a2b6fb91661a9589097069720d015e4e982f"
            ),
            Triple(
                "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
                "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo vote",
                "dd48c104698c30cfe2b6142103248622fb7bb0ff692eebb00089b32d22484e1613912f0a5b694407be899ffd31ed3992c456cdf60f5d4564b8ba3f05a69890ad"
            ),
            Triple(
                "68a79eaca2324873eacc50cb9c6eca8cc68ea5d936f98787c60c7ebc74e6ce7c",
                "hamster diagram private dutch cause delay private meat slide toddler razor book happy fancy gospel tennis maple dilemma loan word shrug inflict delay length",
                "64c87cde7e12ecf6704ab95bb1408bef047c22db4cc7491c4271d170a1b213d20b385bc1588d9c7b38f1b39d415665b8a9030c9ec653d75e65f847d8fc1fc440"
            ),
            Triple(
                "9f6a2878b2520799a44ef18bc7df394e7061a224d2c33cd015b157d746869863",
                "panda eyebrow bullet gorilla call smoke muffin taste mesh discover soft ostrich alcohol speed nation flash devote level hobby quick inner drive ghost inside",
                "72be8e052fc4919d2adf28d5306b5474b0069df35b02303de8c1729c9538dbb6fc2d731d5f832193cd9fb6aeecbc469594a70e3dd50811b5067f3b88b28c3e8d"
            ),
            Triple(
                "066dca1a2bb7e8a1db2832148ce9933eea0f3ac9548d793112d9a95c9407efad",
                "all hour make first leader extend hole alien behind guard gospel lava path output census museum junior mass reopen famous sing advance salt reform",
                "26e975ec644423f4a4c4f4215ef09b4bd7ef924e85d1d17c4cf3f136c2863cf6df0a475045652c57eb5fb41513ca2a2d67722b77e954b4b3fc11f7590449191d"
            ),
            Triple(
                "f585c11aec520db57dd353c69554b21a89b20fb0650966fa0a9d6f74fd989d8f",
                "void come effort suffer camp survey warrior heavy shoot primary clutch crush open amazing screen patrol group space point ten exist slush involve unfold",
                "01f5bced59dec48e362f2c45b5de68b9fd6c92c6634f44d6d40aab69056506f0e35524a518034ddc1192e1dacd32c1ed3eaa3c3b131c88ed8e7e54c49a5d0998"
            )
        )

        for ((entHex, expectedPhrase, expectedSeedHex) in vectors256) {
            val words = Bip39.entropyToMnemonic(entHex.hexToBytes())
            assertEquals(expectedPhrase, words.joinToString(" "))
            assertTrue(Bip39.isValidMnemonic(words))
            assertArrayEquals(entHex.hexToBytes(), Bip39.mnemonicToEntropy(words))
            assertEquals(expectedSeedHex, Bip39.mnemonicToSeed(words, "TREZOR").toHex())
        }

        // Precomposed vs decomposed UTF-8 NFKD check
        val zero12 = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        assertArrayEquals(
            Bip39.mnemonicToSeed(zero12, "caf\u00E9"),
            Bip39.mnemonicToSeed(zero12, "cafe\u0301")
        )
        assertFalse(Bip39.isValidMnemonic(zero12.replace("about", "abandon")))
    }

    // --- 2. Official BIP-32 Test Vectors 1, 2, 3 --------------------------------------

    @Test
    fun bip32OfficialVectorsMatchMasterHardenedPublicAndLeadingZeros() {
        // Test Vector 1
        val v1Master = Bip32.fromSeed("000102030405060708090a0b0c0d0e0f".hexToBytes())
        assertEquals(
            "xprv9s21ZrQH143K3QTDL4LXw2F7HEK3wJUD2nW2nRk4stbPy6cq3jPPqjiChkVvvNKmPGJxWUtg6LnF5kejMRNNU3TGtRBeJgk33yuGBxrMPHi",
            v1Master.serialize(Bip32.Prefix.XPRV)
        )
        assertEquals(
            "xpub661MyMwAqRbcFtXgS5sYJABqqG9YLmC4Q1Rdap9gSE8NqtwybGhePY2gZ29ESFjqJoCu1Rupje8YtGqsefD265TMg7usUDFdp6W1EGMcet8",
            v1Master.serialize(Bip32.Prefix.XPUB)
        )
        val v1Leaf = v1Master.derivePath("m/0'/1/2'/2/1000000000")
        assertEquals(
            "xprvA41z7zogVVwxVSgdKUHDy1SKmdb533PjDz7J6N6mV6uS3ze1ai8FHa8kmHScGpWmj4WggLyQjgPie1rFSruoUihUZREPSL39UNdE3BBDu76",
            v1Leaf.serialize(Bip32.Prefix.XPRV)
        )
        assertEquals(
            "xpub6H1LXWLaKsWFhvm6RVpEL9P4KfRZSW7abD2ttkWP3SSQvnyA8FSVqNTEcYFgJS2UaFcxupHiYkro49S8yGasTvXEYBVPamhGW6cFJodrTHy",
            v1Leaf.serialize(Bip32.Prefix.XPUB)
        )
        // Non-hardened public derivation check at m/0'/1/2'/2 -> /1000000000
        assertEquals(
            v1Leaf.serialize(Bip32.Prefix.XPUB),
            v1Master.derivePath("m/0'/1/2'/2").neutered().deriveChild(1000000000).serialize(Bip32.Prefix.XPUB)
        )

        // Test Vector 2
        val v2Master = Bip32.fromSeed(
            "fffcf9f6f3f0edeae7e4e1dedbd8d5d2cfccc9c6c3c0bdbab7b4b1aeaba8a5a29f9c999693908d8a8784817e7b7875726f6c696663605d5a5754514e4b484542".hexToBytes()
        )
        assertEquals(
            "xpub661MyMwAqRbcFW31YEwpkMuc5THy2PSt5bDMsktWQcFF8syAmRUapSCGu8ED9W6oDMSgv6Zz8idoc4a6mr8BDzTJY47LJhkJ8UB7WEGuduB",
            v2Master.serialize(Bip32.Prefix.XPUB)
        )
        assertEquals(
            "xpub6FnCn6nSzZAw5Tw7cgR9bi15UV96gLZhjDstkXXxvCLsUXBGXPdSnLFbdpq8p9HmGsApME5hQTZ3emM2rnY5agb9rXpVGyy3bdW6EEgAtqt",
            v2Master.derivePath("m/0/2147483647'/1/2147483646'/2").serialize(Bip32.Prefix.XPUB)
        )

        // Test Vector 3 (leading zero bytes preserved)
        val v3Master = Bip32.fromSeed(
            "4b381541583be4423346c643850da4b320e46a87ae3d2a4e6da11eba819cd4acba45d239319ac14f863b8d5ab5a0d0c64d2e8a1e7d1457df2e5a3c51c73235be".hexToBytes()
        )
        assertEquals(
            "xprv9s21ZrQH143K25QhxbucbDDuQ4naNntJRi4KUfWT7xo4EKsHt2QJDu7KXp1A3u7Bi1j8ph3EGsZ9Xvz9dGuVrtHHs7pXeTzjuxBrCmmhgC6",
            v3Master.serialize(Bip32.Prefix.XPRV)
        )
        assertEquals(
            "xprv9uPDJpEQgRQfDcW7BkF7eTya6RPxXeJCqCJGHuCJ4GiRVLzkTXBAJMu2qaMWPrS7AANYqdq6vcBcBUdJCVVFceUvJFjaPdGZ2y9WACViL4L",
            v3Master.derivePath("m/0'").serialize(Bip32.Prefix.XPRV)
        )
    }

    // --- 3. Published rusty-kaspa Gen1 Mnemonic -> Address Vectors --------------------

    @Test
    fun rustyKaspaGen1MnemonicXprvXpubAndAddressesMatch() {
        // Source: kaspanet/rusty-kaspa, wallet/keys/src/derivation/gen1/hd.rs :: wallet_from_mnemonic
        val mnemonic1 = "fringe ceiling crater inject pilot travel gas nurse bulb bullet horn segment snack harbor dice laugh vital cigar push couple plastic into slender worry"
        val seed1 = Bip39.mnemonicToSeed(mnemonic1, "")
        val master1 = Bip32.fromSeed(seed1)
        assertEquals(
            "kprv5y2qurMHCsXYrpeDB395BY2DPKYHUGaCMpFAYRi1cmhwin1bWRyUXVbtTyy54FCGxPnnEvbK9WaiaQgkGS9ngGxmHy1bubZYY6MTokeYP2Q",
            master1.serialize(Bip32.Prefix.KPRV)
        )
        val account0Pub1 = master1.derivePath("m/44'/111111'/0'").neutered()
        assertEquals(
            "kpub2HtoTgsG6e1c7ixJ6JY49otNSzhEKkwnH6bsPHLAXUdYnfEuYw9LnhT7uRzaS4LSeit2rzutV6z8Fs9usdEGKnNe6p1JxfP71mK8rbUfYWo",
            account0Pub1.serialize(Bip32.Prefix.KPUB)
        )

        // Source: kaspanet/rusty-kaspa, wallet/keys/src/derivation/gen1/hd.rs :: address_test_by_ktrv
        val mnemonic2 = "hunt bitter praise lift buyer topic crane leopard uniform network inquiry over grain pass match crush marine strike doll relax fortune trumpet sunny silk"
        val seed2 = Bip39.mnemonicToSeed(mnemonic2, "")
        val master2 = Bip32.fromSeed(seed2)
        assertEquals(
            "ktrv5himbbCxArFU2CHiEQyVHP1ABS1tA1SY88CwePzGeM8gHfWmkNBXehhKsESH7UwcxpjpDdMNbwtBfyPoZ7W59kYfVnUXKRgv8UguDns2FQb",
            master2.serialize(Bip32.Prefix.KTRV)
        )
        assertEquals(
            "ktub23beJLczbxoS4emYHxm5H2rPnXJPGTwjNLAc8JyjHnSFLPMJBj5h3U8oWbn1x1jayZRov6uhvGd4zUGrWH6PkYZMWsykUsQWYqjbLnHrzUE",
            master2.derivePath("m/44'/111111'/0'").neutered().serialize(Bip32.Prefix.KTUB)
        )
        val derivedIdx1 = KaspaWalletKey.fromMnemonic(
            words = mnemonic2.split(" "),
            prefix = "kaspatest",
            path = "m/44'/111111'/0'/0/1"
        )
        assertEquals(
            "kaspatest:qrc2959g0pqda53glnfd238cdnmk24zxzkj8n5x83rkktx4h73dkc4ave6wyg",
            derivedIdx1.address
        )
        // Mainnet equivalent for the exact same x-only pubkey payload at m/44'/111111'/0'/0/1
        val expectedMainnetAt1 = KaspaAddress.encode(
            "kaspa",
            0x00,
            KaspaAddress.decode("kaspatest:qrc2959g0pqda53glnfd238cdnmk24zxzkj8n5x83rkktx4h73dkc4ave6wyg").second
        )
        assertEquals(expectedMainnetAt1, KaspaWalletKey.fromMnemonic(mnemonic2.split(" "), path = "m/44'/111111'/0'/0/1").address)

        // Source: kaspanet/rusty-kaspa, wallet/keys/src/derivation/gen1/hd.rs :: hd_wallet_gen1 (receive 0..4 & change 0..1)
        val (_, gen1Master) = Bip32.fromBase58(
            "kprv5y2qurMHCsXYrNfU3GCihuwG3vMqFji7PZXajMEqyBkNh9UZUJgoHYBLTKu1eM4MvUtomcXPQ3Sw9HZ5ebbM4byoUciHo1zrPJBQfqpLorQ"
        )
        val expectedReceive = listOf(
            "kaspa:qz7ulu4c25dh7fzec9zjyrmlhnkzrg4wmf89q7gzr3gfrsj3uz6xjellj43pf",
            "kaspa:qzn3qjzf2nzyd3zj303nk4sgv0aae42v3ufutk5xsxckfels57dxjjed4qvlx",
            "kaspa:qpakxqlesqywgkq7rg4wyhjd93kmw7trkl3gpa3vd5flyt59a43yyjp28qsku",
            "kaspa:qz0skffpert8cav6h2c9nfndmhzzfhvkrjexclmwgjjwt0sutysnw6lp55ak0",
            "kaspa:qrmzemw6sm67svltul0qsk3974ema4auhrja3k68f4sfhxe4mxjwx0cj353df"
        )
        expectedReceive.forEachIndexed { idx, expectedAddr ->
            val key = gen1Master.derivePath("m/44'/111111'/0'/0/$idx")
            val addr = KaspaAddress.encode("kaspa", 0x00, Schnorr.publicKeyXOnly(key.privateKey!!))
            assertEquals("receive index $idx mismatch", expectedAddr, addr)
        }
        assertEquals(
            "kaspa:qrqrnyzdwh9ec2q05guzy3vv33f86nvdyw52qwlmk0mewzx3dgdss3pmcd692",
            KaspaAddress.encode(
                "kaspa",
                0x00,
                Schnorr.publicKeyXOnly(gen1Master.derivePath("m/44'/111111'/0'/1/0").privateKey!!)
            )
        )
    }

    @Test
    fun walletSeedHexRoundTripsThrough24RecoveryWordsAndDerivesSameAddress() {
        val seedHex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val wallet = KaspaWalletKey.fromWalletSeedHex(seedHex)!!
        assertEquals(24, wallet.recoveryWords.size)
        val fromWords = KaspaWalletKey.fromMnemonic(wallet.recoveryWords)
        assertEquals(wallet.privateKeyHex, fromWords.privateKeyHex)
        assertEquals(wallet.address, fromWords.address)
        assertTrue(KaspaAddress.isValid(wallet.address))

        val sig = Schnorr.sign("kaspa-test".toByteArray(), wallet.privateKey)
        assertTrue(Schnorr.verify("kaspa-test".toByteArray(), sig, wallet.publicKeyXOnly))

        assertNull(KaspaWalletKey.fromWalletSeedHex("short"))
        assertNull(KaspaWalletKey.fromWalletSeedHex(null))
    }

    @Test
    fun derivedWalletToStringRedactsSecretsAndMissingWordlistReturnsNull() {
        val seedHex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val wallet = KaspaWalletKey.fromWalletSeedHex(seedHex)!!
        val str = wallet.toString()
        assertTrue(str.contains(wallet.address))
        assertFalse(str.contains(wallet.privateKeyHex))
        assertFalse(str.contains(wallet.recoveryWords.first()))

        try {
            Bip39.clearCacheForTests()
            Bip39.disableFileFallbackForTests = true
            assertNull(KaspaWalletKey.fromWalletSeedHex(seedHex))
        } finally {
            Bip39.disableFileFallbackForTests = false
            Bip39.clearCacheForTests()
        }
    }
}
