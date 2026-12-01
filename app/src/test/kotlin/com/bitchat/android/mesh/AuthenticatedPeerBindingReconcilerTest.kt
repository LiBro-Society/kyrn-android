package com.bitchat.android.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthenticatedPeerBindingReconcilerTest {

    private val peerID = "0102030405060708"
    private val noiseKey = ByteArray(32) { 1 }
    private val attackerEd = ByteArray(32) { 2 }
    private val victimEd = ByteArray(32) { 3 }
    private val attackerNpub = "a".repeat(64)
    private val attackerKaspa = "kaspa:attacker"

    private class RecordingSink : AuthenticatedPeerBindingReconciler.Sink {
        val events = mutableListOf<String>()
        override fun recordKaspaAddress(peerID: String, address: String?) { events += "kaspa:$address" }
        override fun recordAccountBinding(peerID: String, noisePublicKey: ByteArray, nostrPubkeyHex: String) {
            events += "bind:$nostrPubkeyHex"
        }
        override fun clearAccountBinding(peerID: String, noisePublicKey: ByteArray) { events += "clear" }
    }

    /** PeerInfo as a copied-static preannouncement leaves it: victim's Noise key, attacker's Ed key. */
    private fun preannouncedInfo(signingKey: ByteArray) = PeerInfo(
        id = peerID,
        nickname = "victim",
        isConnected = true,
        isDirectConnection = true,
        noisePublicKey = noiseKey,
        signingPublicKey = signingKey,
        isVerifiedNickname = true,
        lastSeen = 0L,
        hasVerifiedAnnouncement = true,
        verifiedAnnouncementNoisePublicKey = noiseKey,
        boundNostrPubkeyHex = attackerNpub
    )

    private fun reconciler(
        info: PeerInfo?,
        persisted: ByteArray?,
        pending: MutableMap<String, PeerManager.PendingKaspaUpdate>,
        mismatch: MutableSet<String> = mutableSetOf(),
        sink: RecordingSink
    ) = AuthenticatedPeerBindingReconciler(
        peerInfo = { info },
        persistedSigningKeyFor = { persisted },
        consumePendingKaspa = { pending.remove(it) },
        consumeAnnouncementMismatch = { mismatch.remove(it) },
        sink = sink
    )

    @Test
    fun `timed-out 0x21 with no persisted proof persists nothing and keeps the pending entry`() {
        val sink = RecordingSink()
        val pending = mutableMapOf(peerID to PeerManager.PendingKaspaUpdate(attackerKaspa, attackerEd))
        reconciler(preannouncedInfo(attackerEd), persisted = null, pending = pending, sink = sink)
            .reconcile(peerID)
        assertTrue(sink.events.isEmpty())
        assertEquals(attackerKaspa, pending[peerID]?.address)
    }

    @Test
    fun `persisted 0x21 key that differs from the announce key persists nothing`() {
        val sink = RecordingSink()
        val pending = mutableMapOf(peerID to PeerManager.PendingKaspaUpdate(attackerKaspa, attackerEd))
        reconciler(preannouncedInfo(attackerEd), persisted = victimEd, pending = pending, sink = sink)
            .reconcile(peerID)
        assertTrue(sink.events.isEmpty())
    }

    @Test
    fun `proven 0x21 matching the announce key records the Kaspa address and binding`() {
        val sink = RecordingSink()
        val pending = mutableMapOf(peerID to PeerManager.PendingKaspaUpdate(attackerKaspa, victimEd))
        reconciler(preannouncedInfo(victimEd), persisted = victimEd, pending = pending, sink = sink)
            .reconcile(peerID)
        assertEquals(listOf("kaspa:$attackerKaspa", "bind:$attackerNpub"), sink.events)
        assertTrue(pending.isEmpty())
    }

    @Test
    fun `stale pending address from a forged announce is dropped on a later proven 0x21`() {
        // the forged preannouncement (attacker's Ed key) buffered an address; the real peer
        // later proves its own key and announces. The stale entry must not be applied.
        val sink = RecordingSink()
        val pending = mutableMapOf(peerID to PeerManager.PendingKaspaUpdate(attackerKaspa, attackerEd))
        val info = preannouncedInfo(victimEd).copy(boundNostrPubkeyHex = null)
        reconciler(info, persisted = victimEd, pending = pending, sink = sink).reconcile(peerID)
        assertEquals(listOf("clear"), sink.events)
        assertTrue(pending.isEmpty())
    }

    @Test
    fun `proven 0x21 with no bound npub clears the stored binding`() {
        val sink = RecordingSink()
        val info = preannouncedInfo(victimEd).copy(boundNostrPubkeyHex = null)
        reconciler(info, persisted = victimEd, pending = mutableMapOf(), sink = sink).reconcile(peerID)
        assertEquals(listOf("clear"), sink.events)
    }

    @Test
    fun `mismatch evicts persisted Kaspa address and binding`() {
        val sink = RecordingSink()
        val info = preannouncedInfo(victimEd).copy(hasVerifiedAnnouncement = false)
        reconciler(
            info,
            persisted = victimEd,
            pending = mutableMapOf(),
            mismatch = mutableSetOf(peerID),
            sink = sink
        ).reconcile(peerID)
        assertEquals(listOf("kaspa:null", "clear"), sink.events)
    }
}
