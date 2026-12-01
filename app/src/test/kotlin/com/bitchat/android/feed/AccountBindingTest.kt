package com.bitchat.android.feed

import com.bitchat.android.kaspa.core.LocalKaspaAddress
import com.bitchat.android.model.IdentityAnnouncement
import com.bitchat.android.model.LocalAccountBinding
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.nostr.hexToByteArray
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.services.meshgraph.GossipTLV
import com.bitchat.android.util.AppConstants
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountBindingTest {

    @Test
    fun createAndVerifyRoundTripSucceeds() {
        val (priv, pub) = NostrCrypto.generateKeyPair()
        val noisePub = ByteArray(32) { (it + 1).toByte() }
        val signingPub = ByteArray(32) { (it + 33).toByte() }
        val peerId = "0123456789abcdef"

        val bound = AccountBinding.create(peerId, noisePub, signingPub, priv)
        assertNotNull(bound)
        val verifiedPub = AccountBinding.verify(
            peerIdHex = peerId,
            noisePublicKey = noisePub,
            signingPublicKey = signingPub,
            nostrPubkeyBytes = bound!!.nostrPubkeyBytes,
            schnorrProofBytes = bound.schnorrProofBytes
        )
        assertEquals(pub, verifiedPub)
    }

    @Test
    fun bindingRejectsModifiedPeerOrKeys() {
        val (priv, _) = NostrCrypto.generateKeyPair()
        val (_, otherPub) = NostrCrypto.generateKeyPair()
        val noisePub = ByteArray(32) { 0x11 }
        val signingPub = ByteArray(32) { 0x22 }
        val peerId = "aabbccddeeff0011"

        val bound = AccountBinding.create(peerId, noisePub, signingPub, priv)!!

        // Modified peerId
        assertNull(
            AccountBinding.verify(
                "aabbccddeeff0012",
                noisePub,
                signingPub,
                bound.nostrPubkeyBytes,
                bound.schnorrProofBytes
            )
        )

        // Modified Noise key
        val badNoise = noisePub.copyOf().apply { this[0] = (this[0].toInt() xor 0x01).toByte() }
        assertNull(
            AccountBinding.verify(peerId, badNoise, signingPub, bound.nostrPubkeyBytes, bound.schnorrProofBytes)
        )

        // Modified Ed25519 signing key
        val badSigning = signingPub.copyOf().apply { this[31] = (this[31].toInt() xor 0x01).toByte() }
        assertNull(
            AccountBinding.verify(peerId, noisePub, badSigning, bound.nostrPubkeyBytes, bound.schnorrProofBytes)
        )

        // Substituted Nostr pubkey
        assertNull(
            AccountBinding.verify(peerId, noisePub, signingPub, otherPub.hexToByteArray(), bound.schnorrProofBytes)
        )

        // Flipped proof bit
        val badProof = bound.schnorrProofBytes.copyOf().apply { this[0] = (this[0].toInt() xor 0x01).toByte() }
        assertNull(
            AccountBinding.verify(peerId, noisePub, signingPub, bound.nostrPubkeyBytes, badProof)
        )
    }

    @Test
    fun identityAnnouncementRoundTripsBindingTLVsAndDropsIncompleteBinding() {
        val (priv, pub) = NostrCrypto.generateKeyPair()
        val noisePub = ByteArray(32) { 0x10 }
        val signingPub = ByteArray(32) { 0x20 }
        val peerId = "1011121314151617"
        val bound = AccountBinding.create(peerId, noisePub, signingPub, priv)!!

        val announcement = IdentityAnnouncement(
            nickname = "alice",
            noisePublicKey = noisePub,
            signingPublicKey = signingPub,
            nostrPubkey = bound.nostrPubkeyBytes,
            nostrBindingProof = bound.schnorrProofBytes
        )
        val wire = announcement.encode()!!
        assertTrue(wire.contains(0xE2.toByte()))
        assertTrue(wire.contains(0xE3.toByte()))

        val decoded = IdentityAnnouncement.decode(wire)!!
        assertArrayEquals(bound.nostrPubkeyBytes, decoded.nostrPubkey)
        assertArrayEquals(bound.schnorrProofBytes, decoded.nostrBindingProof)
        assertEquals(
            pub,
            AccountBinding.verify(peerId, noisePub, signingPub, decoded.nostrPubkey, decoded.nostrBindingProof)
        )

        // Missing 0xE3 proof drops both fields
        val onlyPub = IdentityAnnouncement("alice", noisePub, signingPub).encode()!! +
            byteArrayOf(0xE2.toByte(), 32) + bound.nostrPubkeyBytes
        val decodedPartial = IdentityAnnouncement.decode(onlyPub)!!
        assertNull(decodedPartial.nostrPubkey)
        assertNull(decodedPartial.nostrBindingProof)
    }

    @Test
    fun derivedKaspaKeyFromWalletSeedIsDeterministicBip32AndValid() {
        val seed1 = AccountBinding.generateWalletSeedHex()
        val seed2 = AccountBinding.generateWalletSeedHex()

        val kaspa1a = com.bitchat.android.kaspa.core.KaspaWalletKey.fromWalletSeedHex(seed1)?.privateKeyHex
        val kaspa1b = com.bitchat.android.kaspa.core.KaspaWalletKey.fromWalletSeedHex(seed1.uppercase())?.privateKeyHex
        val kaspa2 = com.bitchat.android.kaspa.core.KaspaWalletKey.fromWalletSeedHex(seed2)?.privateKeyHex

        assertNotNull(kaspa1a)
        assertNotNull(kaspa2)
        assertEquals(kaspa1a, kaspa1b)
        assertNotEquals(seed1, kaspa1a)
        assertNotEquals(kaspa1a, kaspa2)
        assertTrue(NostrCrypto.isValidPrivateKey(kaspa1a!!))
        assertTrue(NostrCrypto.isValidPrivateKey(kaspa2!!))
    }

    @Test
    fun worstCaseSignedAnnouncementFitsUnderFragmentationThreshold() {
        val (priv, _) = NostrCrypto.generateKeyPair()
        val noisePub = ByteArray(32) { 0x10 }
        val signingPub = ByteArray(32) { 0x20 }
        val peerId = "0123456789abcdef"
        val bound = AccountBinding.create(peerId, noisePub, signingPub, priv)!!
        val kaspa = "kaspa:qqtestaddress0000000000000000000000000000000000000000000000"
        val neighbors = (1..10).map { "%016x".format(it) }
        val gossip = GossipTLV.encodeNeighbors(neighbors)
        val longNick = "a".repeat(AppConstants.UI.MAX_NICKNAME_LENGTH)

        LocalKaspaAddress.value = kaspa
        LocalAccountBinding.value = bound
        try {
            val ann = IdentityAnnouncement.forLocalPeer(longNick, noisePub, signingPub)
            val payload = ann.encode()!! + gossip
            val pkt = BitchatPacket(
                type = MessageType.ANNOUNCE.value,
                ttl = AppConstants.MESSAGE_TTL_HOPS,
                senderID = peerId,
                payload = payload
            ).apply { signature = ByteArray(64) { 0x77 } }
            val size = pkt.toBinaryData(padding = false)!!.size
            assertTrue("Expected <= ${AppConstants.Fragmentation.FRAGMENT_SIZE_THRESHOLD}, got $size", size <= AppConstants.Fragmentation.FRAGMENT_SIZE_THRESHOLD)
        } finally {
            LocalKaspaAddress.value = null
            LocalAccountBinding.value = null
        }
    }
}
