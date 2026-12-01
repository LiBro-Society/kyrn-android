package com.bitchat.android.mesh

import com.bitchat.android.model.AuthenticatedPeerState
import com.bitchat.android.model.PeerCapabilities
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AnnounceBindingRaceTest {

    private val peerID = "0102030405060708"
    private val noise = ByteArray(32) { 0x11 }
    private val attackerEd = ByteArray(32) { 0x22 }
    private val victimEd = ByteArray(32) { 0x33 }

    private fun preannounce(pm: PeerManager) {
        pm.updatePeerInfoFromVerifiedAnnouncement(
            peerID = peerID,
            nickname = "victim",
            noisePublicKey = noise,
            signingPublicKey = attackerEd,
            isVerified = true,
            capabilities = PeerCapabilities.LOCAL_SUPPORTED
        )
    }

    @Test
    fun `forged announce npub is not stamped onto an entry a 0x21 proof replaced mid-announce`() {
        // the forged announce is being handled while the real peer's 0x21 replaces the entry.
        val pm = PeerManager()
        preannounce(pm)
        pm.applyAuthenticatedPeerState(peerID, noise, AuthenticatedPeerState(PeerCapabilities.LOCAL_SUPPORTED, victimEd))

        assertFalse(pm.setPeerBoundNostrPubkey(peerID, "a".repeat(64), attackerEd))
        assertNull(pm.getPeerInfo(peerID)?.boundNostrPubkeyHex)

        assertTrue(pm.setPeerBoundNostrPubkey(peerID, "b".repeat(64), victimEd))
        assertNotNull(pm.getPeerInfo(peerID)?.boundNostrPubkeyHex)
    }

    @Test
    fun `buffered Kaspa address does not outlive its peer entry or a mismatching proof`() {
        //
        val pm = PeerManager()
        preannounce(pm)
        pm.setPendingKaspaAddress(peerID, null, attackerEd)
        pm.removePeer(peerID)
        assertNull(pm.consumePendingKaspaUpdate(peerID))

        // Evicted peer: a proof for a different Ed key with no entry left drops the buffer too.
        pm.setPendingKaspaAddress(peerID, null, attackerEd)
        pm.applyAuthenticatedPeerState(peerID, noise, AuthenticatedPeerState(PeerCapabilities.LOCAL_SUPPORTED, victimEd))
        assertNull(pm.consumePendingKaspaUpdate(peerID))
    }
}
