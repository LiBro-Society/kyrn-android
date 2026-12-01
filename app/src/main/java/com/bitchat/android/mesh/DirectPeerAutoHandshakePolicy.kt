package com.bitchat.android.mesh

/**
 * Pure policy deciding whether to auto-initiate a direct-link Noise handshake so verified-nearby
 * features (offline Circles, gateway feed pull, DM downlink, Kaspa handoff) work without waiting
 * for a manual 1-on-1 DM first.
 */
internal object DirectPeerAutoHandshakePolicy {
    const val COOLDOWN_MS = 15_000L
    const val FALLBACK_DELAY_MS = 2_500L
    const val MAX_TRACKED_PEERS = 256

    enum class Action {
        SKIP,
        INITIATE_NOW,
        INITIATE_AFTER_FALLBACK_DELAY
    }

    fun decide(
        myPeerID: String,
        peerID: String,
        isActive: Boolean,
        hasDirectLink: Boolean,
        isVerifiedNearby: Boolean,
        isHandshaking: Boolean,
        lastAttemptAtMs: Long?,
        nowMs: Long
    ): Action {
        if (!isActive || !hasDirectLink || isVerifiedNearby || isHandshaking) return Action.SKIP
        val normMe = myPeerID.trim().lowercase()
        val normPeer = peerID.trim().lowercase()
        if (normMe.isEmpty() || normPeer.isEmpty() || normPeer == "unknown" || normPeer == normMe) return Action.SKIP
        if (lastAttemptAtMs != null && nowMs - lastAttemptAtMs < COOLDOWN_MS) return Action.SKIP
        return if (normMe < normPeer) Action.INITIATE_NOW else Action.INITIATE_AFTER_FALLBACK_DELAY
    }
}
