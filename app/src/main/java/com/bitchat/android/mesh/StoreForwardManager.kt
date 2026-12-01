package com.bitchat.android.mesh

import android.content.Context
import android.util.Log
import com.bitchat.android.model.RoutedPacket
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.SpecialRecipients
import com.bitchat.android.service.TransportBridgeService
import com.bitchat.android.sync.PacketIdUtil
import com.bitchat.android.util.AppConstants
import com.bitchat.android.util.toHexString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Manages SQLite-backed relay custody packets for mesh hops that cannot be forwarded immediately.
 * Waiting offline private DMs live in `MessageRouter` (encrypted at rest).
 */
class StoreForwardManager(
    context: Context? = null,
    custodyDb: MeshCustodyDatabase? = null,
    private val caps: CustodyCaps = CustodyCaps(),
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {

    companion object {
        private const val TAG = "StoreForwardManager"
        private const val CLEANUP_INTERVAL = AppConstants.StoreForward.CLEANUP_INTERVAL_MS
    }

    private val db: MeshCustodyDatabase? =
        custodyDb ?: context?.applicationContext?.let { MeshCustodyDatabase.getInstance(it) }

    var delegate: StoreForwardManagerDelegate? = null

    private val managerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    init {
        startPeriodicCleanup()
    }

    /**
     * Hold a relayed packet on disk until a forward link opens or the custody entry expires.
     */
    fun holdRelayPacket(packet: BitchatPacket, seenBy: Collection<String> = emptyList()): Boolean {
        val store = db ?: run {
            Log.w(TAG, "Cannot persist relay packet without custody database")
            return false
        }
        if (packet.ttl == 0u.toUByte()) return false
        if (PacketRelayManager.isSingleHopKaspaPacket(packet)) return false
        val mt = MessageType.fromValue(packet.type)
        if (mt == MessageType.ANNOUNCE ||
            mt == MessageType.LEAVE ||
            mt == MessageType.VOICE_FRAME ||
            mt == MessageType.REQUEST_SYNC
        ) {
            return false
        }
        val packetId = PacketIdUtil.computeIdHex(packet)
        return store.upsertRelayPacket(
            packetId = packetId,
            packet = packet,
            seenBy = seenBy,
            nowMs = nowMs(),
            caps = caps
        )
    }

    /**
     * Flush eligible custody packets over a newly opened link to [peerID], preserving hop count
     * and recording [peerID] in the seenBy list so loops are skipped on later reconnects.
     */
    fun flushRelayCustodyForPeer(peerID: String): Int {
        val store = db ?: return 0
        val cleanPeer = peerID.trim().lowercase()
        if (cleanPeer.isEmpty()) return 0
        val targetDelegate = delegate ?: return 0
        val now = nowMs()
        val pending = store.getRelayPackets(now)
        if (pending.isEmpty()) return 0

        var forwarded = 0
        for (entry in pending) {
            if (entry.originPeerId == cleanPeer || cleanPeer in entry.seenBy) continue
            val sent = targetDelegate.sendRelayPacketToPeer(cleanPeer, entry.packet)
            if (!sent) continue
            forwarded++
            val recipientHex = entry.packet.recipientID
                ?.takeUnless { it.contentEquals(SpecialRecipients.BROADCAST) }
                ?.toHexString()
                ?.lowercase()
            if (recipientHex == cleanPeer) {
                store.deleteRelayPacket(entry.packetId)
            } else {
                store.markRelaySeenBy(entry.packetId, cleanPeer)
            }
        }
        if (forwarded > 0) {
            Log.d(TAG, "Flushed $forwarded relay custody packets to ${cleanPeer.take(8)}")
        }
        return forwarded
    }

    fun getRelayCustodyCount(): Int {
        return db?.getRelayCustodyCount(nowMs()) ?: 0
    }

    fun getRelayCustodyBytes(): Long {
        return db?.getRelayCustodyBytes(nowMs()) ?: 0L
    }

    fun getRelayCustodyPackets(): List<RelayCustodyRecord> {
        return db?.getRelayPackets(nowMs()) ?: emptyList()
    }

    fun getDebugInfo(): String {
        val now = nowMs()
        val relayCount = db?.getRelayCustodyCount(now) ?: 0
        val relayBytes = db?.getRelayCustodyBytes(now) ?: 0L
        return buildString {
            appendLine("=== Store-Forward Manager Debug Info ===")
            appendLine("Relay Custody Packets: $relayCount (${relayBytes} bytes)")
        }
    }

    private fun startPeriodicCleanup() {
        managerScope.launch {
            while (isActive) {
                delay(CLEANUP_INTERVAL)
                forceCleanup()
            }
        }
    }

    /**
     * Explicit panic-mode wipe. Not called on normal service shutdown so custody survives restarts.
     */
    fun clearAllCache() {
        db?.clearAll()
        Log.d(TAG, "Cleared all custody message data")
    }

    fun forceCleanup() {
        val purged = db?.purgeExpired(nowMs()) ?: 0
        if (purged > 0) {
            Log.d(TAG, "Purged $purged expired custody entries")
        }
    }

    fun shutdown() {
        managerScope.cancel()
    }
}

/**
 * Delegate interface for store-forward relay custody callbacks.
 */
interface StoreForwardManagerDelegate {
    fun sendRelayPacketToPeer(peerID: String, packet: BitchatPacket): Boolean
}

/**
 * Offloads relay forwarding, bridged-transport probing, and custody fallback onto [this] scope so
 * slow bridged transports never block the [PacketProcessor] receive worker.
 */
internal fun CoroutineScope.launchRelayOrHold(
    transportId: String,
    routed: RoutedPacket,
    storeForwardManager: StoreForwardManager,
    hasLocalForwardLink: () -> Boolean,
    sendLocalAndBridge: () -> Boolean
): Job = launch {
    val sentLocal = if (hasLocalForwardLink()) sendLocalAndBridge() else false
    if (!sentLocal) {
        val sentBridge = TransportBridgeService.broadcastAndReport(transportId, routed)
        if (!sentBridge) {
            storeForwardManager.holdRelayPacket(
                routed.packet,
                seenBy = listOfNotNull(routed.peerID)
            )
        }
    }
}
