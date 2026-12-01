package com.bitchat.android.mesh

import org.junit.Assert.assertEquals
import org.junit.Test

class DirectPeerAutoHandshakePolicyTest {

    @Test
    fun `lexicographically smaller peer initiates immediately while larger peer uses fallback delay`() {
        val now = 1_000_000L
        assertEquals(
            DirectPeerAutoHandshakePolicy.Action.INITIATE_NOW,
            DirectPeerAutoHandshakePolicy.decide(
                myPeerID = "0011223344556677",
                peerID = "aabbccddeeff0011",
                isActive = true,
                hasDirectLink = true,
                isVerifiedNearby = false,
                isHandshaking = false,
                lastAttemptAtMs = null,
                nowMs = now
            )
        )
        assertEquals(
            DirectPeerAutoHandshakePolicy.Action.INITIATE_AFTER_FALLBACK_DELAY,
            DirectPeerAutoHandshakePolicy.decide(
                myPeerID = "aabbccddeeff0011",
                peerID = "0011223344556677",
                isActive = true,
                hasDirectLink = true,
                isVerifiedNearby = false,
                isHandshaking = false,
                lastAttemptAtMs = null,
                nowMs = now
            )
        )
    }

    @Test
    fun `skips non-direct, already verified-nearby, handshaking, inactive, self, and cooled-down peers`() {
        val now = 1_000_000L
        // Relayed / non-direct peer never triggers auto-handshake
        assertEquals(
            DirectPeerAutoHandshakePolicy.Action.SKIP,
            DirectPeerAutoHandshakePolicy.decide(
                myPeerID = "0011223344556677",
                peerID = "aabbccddeeff0011",
                isActive = true,
                hasDirectLink = false,
                isVerifiedNearby = false,
                isHandshaking = false,
                lastAttemptAtMs = null,
                nowMs = now
            )
        )
        // Already verified nearby -> skip
        assertEquals(
            DirectPeerAutoHandshakePolicy.Action.SKIP,
            DirectPeerAutoHandshakePolicy.decide(
                myPeerID = "0011223344556677",
                peerID = "aabbccddeeff0011",
                isActive = true,
                hasDirectLink = true,
                isVerifiedNearby = true,
                isHandshaking = false,
                lastAttemptAtMs = null,
                nowMs = now
            )
        )
        // Handshake already in flight -> skip
        assertEquals(
            DirectPeerAutoHandshakePolicy.Action.SKIP,
            DirectPeerAutoHandshakePolicy.decide(
                myPeerID = "0011223344556677",
                peerID = "aabbccddeeff0011",
                isActive = true,
                hasDirectLink = true,
                isVerifiedNearby = false,
                isHandshaking = true,
                lastAttemptAtMs = null,
                nowMs = now
            )
        )
        // Within cooldown -> skip; once cooldown expires -> initiate again
        assertEquals(
            DirectPeerAutoHandshakePolicy.Action.SKIP,
            DirectPeerAutoHandshakePolicy.decide(
                myPeerID = "0011223344556677",
                peerID = "aabbccddeeff0011",
                isActive = true,
                hasDirectLink = true,
                isVerifiedNearby = false,
                isHandshaking = false,
                lastAttemptAtMs = now - DirectPeerAutoHandshakePolicy.COOLDOWN_MS + 1L,
                nowMs = now
            )
        )
        assertEquals(
            DirectPeerAutoHandshakePolicy.Action.INITIATE_NOW,
            DirectPeerAutoHandshakePolicy.decide(
                myPeerID = "0011223344556677",
                peerID = "aabbccddeeff0011",
                isActive = true,
                hasDirectLink = true,
                isVerifiedNearby = false,
                isHandshaking = false,
                lastAttemptAtMs = now - DirectPeerAutoHandshakePolicy.COOLDOWN_MS,
                nowMs = now
            )
        )
        // Self or unknown or inactive -> skip
        assertEquals(
            DirectPeerAutoHandshakePolicy.Action.SKIP,
            DirectPeerAutoHandshakePolicy.decide(
                myPeerID = "0011223344556677",
                peerID = "0011223344556677",
                isActive = true,
                hasDirectLink = true,
                isVerifiedNearby = false,
                isHandshaking = false,
                lastAttemptAtMs = null,
                nowMs = now
            )
        )
        assertEquals(
            DirectPeerAutoHandshakePolicy.Action.SKIP,
            DirectPeerAutoHandshakePolicy.decide(
                myPeerID = "0011223344556677",
                peerID = "unknown",
                isActive = true,
                hasDirectLink = true,
                isVerifiedNearby = false,
                isHandshaking = false,
                lastAttemptAtMs = null,
                nowMs = now
            )
        )
        assertEquals(
            DirectPeerAutoHandshakePolicy.Action.SKIP,
            DirectPeerAutoHandshakePolicy.decide(
                myPeerID = "0011223344556677",
                peerID = "aabbccddeeff0011",
                isActive = false,
                hasDirectLink = true,
                isVerifiedNearby = false,
                isHandshaking = false,
                lastAttemptAtMs = null,
                nowMs = now
            )
        )
    }

    @Test
    fun `tie-breaking normalizes hex case consistently`() {
        val now = 1_000_000L
        assertEquals(
            DirectPeerAutoHandshakePolicy.Action.INITIATE_NOW,
            DirectPeerAutoHandshakePolicy.decide(
                myPeerID = "AA11223344556677",
                peerID = "bb11223344556677",
                isActive = true,
                hasDirectLink = true,
                isVerifiedNearby = false,
                isHandshaking = false,
                lastAttemptAtMs = null,
                nowMs = now
            )
        )
        assertEquals(
            DirectPeerAutoHandshakePolicy.Action.INITIATE_AFTER_FALLBACK_DELAY,
            DirectPeerAutoHandshakePolicy.decide(
                myPeerID = "bb11223344556677",
                peerID = "AA11223344556677",
                isActive = true,
                hasDirectLink = true,
                isVerifiedNearby = false,
                isHandshaking = false,
                lastAttemptAtMs = null,
                nowMs = now
            )
        )
    }
}
