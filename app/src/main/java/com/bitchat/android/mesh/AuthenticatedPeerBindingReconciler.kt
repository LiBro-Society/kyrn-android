package com.bitchat.android.mesh

/**
 * Persists a peer's announce-derived identity (Kaspa tip address, bound Nostr account) once its
 * Noise 0x21 authenticated peer state has resolved.
 *
 * The 0x21 coordinator resolves both when a proof arrives and when the proof times out.
 * A timed-out peer only has its unauthenticated announce, which a copied-static preannouncement
 * can forge (victim's Noise key, attacker's Ed key, Kaspa address and npub binding). So nothing is
 * persisted unless the stored 0x21 signing key for this Noise key is the one the verified announce
 * used. Without that proof the pending Kaspa entry is left in place (a later proof for the same
 * announce can still apply it, and a mismatching proof drops it) and no store is touched.
 */
internal class AuthenticatedPeerBindingReconciler(
    private val peerInfo: (String) -> PeerInfo?,
    private val persistedSigningKeyFor: (ByteArray) -> ByteArray?,
    private val consumePendingKaspa: (String) -> PeerManager.PendingKaspaUpdate?,
    private val consumeAnnouncementMismatch: (String) -> Boolean,
    private val sink: Sink
) {
    interface Sink {
        fun recordKaspaAddress(peerID: String, address: String?)
        fun recordAccountBinding(peerID: String, noisePublicKey: ByteArray, nostrPubkeyHex: String)
        fun clearAccountBinding(peerID: String, noisePublicKey: ByteArray)
    }

    fun reconcile(peerID: String) {
        val info = peerInfo(peerID)
        val noiseKey = info?.noisePublicKey
        val mismatched = consumeAnnouncementMismatch(peerID)
        val provenSigningKey = if (info != null && noiseKey != null) provenSigningKeyFor(info, noiseKey) else null
        if (info != null && noiseKey != null && provenSigningKey != null) {
            // Apply a buffered address only if the proven Ed key signed that announce.
            consumePendingKaspa(peerID)
                ?.takeIf { it.announcedSigningKey.contentEquals(provenSigningKey) }
                ?.let { sink.recordKaspaAddress(peerID, it.address) }
            val boundHex = info.boundNostrPubkeyHex
            if (boundHex != null) {
                sink.recordAccountBinding(peerID, noiseKey, boundHex)
            } else {
                sink.clearAccountBinding(peerID, noiseKey)
            }
        } else if (mismatched) {
            // A proven 0x21 contradicted the announce: drop anything persisted from earlier announces.
            consumePendingKaspa(peerID)
            sink.recordKaspaAddress(peerID, null)
            if (noiseKey != null) sink.clearAccountBinding(peerID, noiseKey)
        }
    }

    /** The 0x21-proven Ed key, if it is also the key of the verified announce in [info]; else null. */
    private fun provenSigningKeyFor(info: PeerInfo, noiseKey: ByteArray): ByteArray? {
        if (!info.hasVerifiedAnnouncement) return null
        val announcedSigningKey = info.signingPublicKey ?: return null
        val provenSigningKey = persistedSigningKeyFor(noiseKey) ?: return null
        return provenSigningKey.takeIf { it.contentEquals(announcedSigningKey) }
    }
}

/** Writes reconciled bindings to the on-disk stores (Kaspa pin store, account bindings, favorites). */
internal class PersistentPeerBindingSink(
    private val appContext: android.content.Context
) : AuthenticatedPeerBindingReconciler.Sink {
    override fun recordKaspaAddress(peerID: String, address: String?) {
        com.bitchat.android.kaspa.core.KaspaPeerDirectory.record(peerID, address)
    }

    override fun recordAccountBinding(peerID: String, noisePublicKey: ByteArray, nostrPubkeyHex: String) {
        com.bitchat.android.services.VerifiedAccountBindings.record(appContext, noisePublicKey, nostrPubkeyHex)
        try {
            com.bitchat.android.favorites.FavoritesPersistenceService.initialize(appContext)
            com.bitchat.android.favorites.FavoritesPersistenceService.shared
                .updateNostrPublicKey(noisePublicKey, nostrPubkeyHex)
            com.bitchat.android.favorites.FavoritesPersistenceService.shared
                .updateNostrPublicKeyForPeerID(peerID, nostrPubkeyHex)
        } catch (_: Exception) { }
    }

    override fun clearAccountBinding(peerID: String, noisePublicKey: ByteArray) {
        com.bitchat.android.services.VerifiedAccountBindings.removeForNoiseKey(appContext, noisePublicKey)
        try {
            com.bitchat.android.favorites.FavoritesPersistenceService.initialize(appContext)
            com.bitchat.android.favorites.FavoritesPersistenceService.shared
                .clearNostrPublicKey(noisePublicKey, peerID)
        } catch (_: Exception) { }
    }
}
