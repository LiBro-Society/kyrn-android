package com.bitchat.android.mesh

import com.bitchat.android.model.IdentityAnnouncement
import com.bitchat.android.model.RoutedPacket
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.services.meshgraph.GossipTLV

/**
 * Describes transport reachability learned from an already-validated ANNOUNCE, and builds
 * signed announce / 1-hop keepalive packets.
 *
 * This is deliberately only a routing observation. Noise authenticates the peer independently and
 * must not be restarted merely to associate the current transport link with that peer.
 */
internal object DirectLinkAnnouncementPolicy {
    data class Observation(
        val peerID: String,
        val relayAddress: String,
        val ingressLinkID: String
    )

    fun observationFor(routed: RoutedPacket, maxTtl: UByte): Observation? {
        if (routed.packet.ttl != maxTtl) return null
        return Observation(
            peerID = routed.peerID ?: return null,
            relayAddress = routed.relayAddress ?: return null,
            ingressLinkID = routed.ingressLinkID ?: return null
        )
    }

    /**
     * Encode and sign an [MessageType.ANNOUNCE] packet with [ttl].
     * Keepalives pass `ttl = AppConstants.SYNC_TTL_HOPS` (0) so only direct neighbors process them.
     */
    fun buildSignedAnnouncePacket(
        senderPeerID: String,
        nickname: String,
        staticPublicKey: ByteArray,
        signingPublicKey: ByteArray,
        directNeighbors: List<String> = emptyList(),
        ttl: UByte,
        timestampMs: ULong = System.currentTimeMillis().toULong(),
        sign: (ByteArray) -> ByteArray?
    ): BitchatPacket? {
        val announcement = IdentityAnnouncement.forLocalPeer(nickname, staticPublicKey, signingPublicKey)
        var tlvPayload = announcement.encode() ?: return null
        if (directNeighbors.isNotEmpty()) {
            tlvPayload = tlvPayload + GossipTLV.encodeNeighbors(directNeighbors)
        }
        val announcePacket = BitchatPacket(
            type = MessageType.ANNOUNCE.value,
            ttl = ttl,
            senderID = senderPeerID,
            payload = tlvPayload
        ).copy(timestamp = timestampMs)
        return announcePacket.toBinaryDataForSigning()?.let { bytes ->
            sign(bytes)?.let { signature ->
                announcePacket.copy(signature = signature)
            }
        } ?: announcePacket
    }
}
