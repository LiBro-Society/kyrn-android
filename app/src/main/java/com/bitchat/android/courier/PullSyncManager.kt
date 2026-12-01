package com.bitchat.android.courier

import android.util.Log
import com.bitchat.android.mesh.PeerInfo
import com.bitchat.android.model.PeerCapabilities
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.CourierEnvelope
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.PullSyncPacket
import com.bitchat.android.util.AppConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Direct peer-to-peer pull synchronization (`0xB0`–`0xB3`) every 15 seconds for connected,
 * verified-nearby peers that advertise [PeerCapabilities.PULL_SYNC]. Peers without that capability
 * (including stock bitchat nodes) are never sent `0xB0`–`0xBF` packets.
 */
class PullSyncManager(
    private val courierService: CourierService,
    private val hostProvider: () -> CourierMeshHost?,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val onOutboundAcked: ((messageID: String) -> Unit)? = null
) {
    private data class OutboundPullItem(
        val idBytes: ByteArray,
        val idHex: String,
        val messageID: String,
        val envelope: CourierEnvelope,
        val createdAtMs: Long
    )

    private val lock = Any()
    private val outboundRetries = LinkedHashMap<String, OutboundPullItem>()
    private val seenReceivedEnvelopeIds = LinkedHashSet<String>()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var periodicJob: Job? = null

    fun recordOutboundEnvelope(messageID: String, envelope: CourierEnvelope, nowMs: Long = clock()) {
        val hashHex = CourierStore.sha256Hex(envelope.ciphertext)
        val idBytes = hexToBytes32(hashHex) ?: return
        synchronized(lock) {
            pruneOutboundLocked(nowMs)
            outboundRetries[hashHex] = OutboundPullItem(
                idBytes = idBytes,
                idHex = hashHex,
                messageID = messageID,
                envelope = envelope.withCopies(1),
                createdAtMs = nowMs
            )
            while (outboundRetries.size > MAX_OUTBOUND_ITEMS) {
                val oldest = outboundRetries.keys.firstOrNull() ?: break
                outboundRetries.remove(oldest)
            }
        }
    }

    fun removeOutboundByMessageId(messageID: String) {
        synchronized(lock) {
            val iter = outboundRetries.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().value.messageID == messageID) {
                    iter.remove()
                }
            }
        }
    }

    fun outboundCount(nowMs: Long = clock()): Int = synchronized(lock) {
        pruneOutboundLocked(nowMs)
        outboundRetries.size
    }

    fun hasOutboundMessage(messageID: String, nowMs: Long = clock()): Boolean = synchronized(lock) {
        pruneOutboundLocked(nowMs)
        outboundRetries.values.any { it.messageID == messageID }
    }

    fun startPeriodicSync() {
        synchronized(lock) {
            if (periodicJob?.isActive == true) return
            periodicJob = scope.launch {
                while (isActive) {
                    delay(SYNC_INTERVAL_MS)
                    runCatching { syncConnectedPeers() }
                }
            }
        }
    }

    fun stopPeriodicSync() {
        synchronized(lock) {
            periodicJob?.cancel()
            periodicJob = null
        }
    }

    /** Sends `PULL_INVENTORY` (`0xB0`) to every verified nearby peer advertising [PeerCapabilities.PULL_SYNC]. */
    fun syncConnectedPeers(nowMs: Long = clock()): Int {
        val h = hostProvider() ?: return 0
        val inventory = collectInventoryBytes(nowMs)
        if (inventory.isEmpty()) return 0

        var syncedPeers = 0
        for (peer in h.getConnectedPeers()) {
            if (sendInventoryToPeer(h, peer, inventory, nowMs)) {
                syncedPeers++
            }
        }
        return syncedPeers
    }

    fun syncWithPeer(peerID: String, nowMs: Long = clock()): Boolean {
        val h = hostProvider() ?: return false
        val peer = h.getPeerInfo(peerID) ?: return false
        val inventory = collectInventoryBytes(nowMs)
        if (inventory.isEmpty()) return false
        return sendInventoryToPeer(h, peer, inventory, nowMs)
    }

    private fun sendInventoryToPeer(
        h: CourierMeshHost,
        peer: PeerInfo,
        inventory: List<ByteArray>,
        nowMs: Long
    ): Boolean {
        if (!peer.isConnected || !peer.isVerifiedNearby) return false
        if (peer.capabilities?.contains(PeerCapabilities.PULL_SYNC) != true) return false
        val payload = PullSyncPacket.IdList(inventory).encode(allowEmpty = true) ?: return false
        val pkt = makeSignedDirectedPacket(h, MessageType.PULL_INVENTORY, payload, peer.id, nowMs)
            ?: return false
        return h.sendPacketDirected(pkt, peer.id)
    }

    fun handlePacket(packet: BitchatPacket, fromPeerID: String): Boolean {
        val h = hostProvider() ?: return false
        val peer = h.getPeerInfo(fromPeerID) ?: return false
        if (peer.capabilities?.contains(PeerCapabilities.PULL_SYNC) != true) {
            return false
        }
        if (!h.verifyPacketSignatureStrict(packet, fromPeerID)) {
            return false
        }
        val nowMs = clock()
        return when (MessageType.fromValue(packet.type)) {
            MessageType.PULL_INVENTORY -> handleInventory(h, packet.payload, fromPeerID, nowMs)
            MessageType.PULL_WANT -> handleWant(h, packet.payload, fromPeerID, nowMs)
            MessageType.PULL_ENVELOPE -> handleEnvelope(h, packet.payload, peer, fromPeerID, nowMs)
            MessageType.PULL_ACK -> handleAck(packet.payload, nowMs)
            else -> false
        }
    }

    private fun handleInventory(
        h: CourierMeshHost,
        payload: ByteArray,
        fromPeerID: String,
        nowMs: Long
    ): Boolean {
        val list = PullSyncPacket.decodeIdList(payload, allowEmpty = true) ?: return false
        val missing = ArrayList<ByteArray>()
        for (idBytes in list.ids) {
            if (missing.size >= MAX_WANT_BATCH) break
            val hex = bytesToHex(idBytes)
            val alreadySeen = synchronized(lock) { hex in seenReceivedEnvelopeIds }
            if (alreadySeen) continue
            if (courierService.courierStore.containsInventoryId(hex, nowMs)) continue
            missing.add(idBytes)
        }
        if (missing.isEmpty()) return true
        val wantPayload = PullSyncPacket.IdList(missing).encode(allowEmpty = false) ?: return true
        val pkt = makeSignedDirectedPacket(h, MessageType.PULL_WANT, wantPayload, fromPeerID, nowMs)
            ?: return false
        h.sendPacketDirected(pkt, fromPeerID)
        return true
    }

    private fun handleWant(
        h: CourierMeshHost,
        payload: ByteArray,
        fromPeerID: String,
        nowMs: Long
    ): Boolean {
        val list = PullSyncPacket.decodeIdList(payload, allowEmpty = false) ?: return false
        for (idBytes in list.ids) {
            val hex = bytesToHex(idBytes)
            val envelope = synchronized(lock) {
                pruneOutboundLocked(nowMs)
                outboundRetries[hex]?.envelope
            } ?: courierService.courierStore.envelopeForInventoryId(hex, nowMs)
                ?: continue
            val encodedEnv = envelope.encode() ?: continue
            val transferPayload = PullSyncPacket.EnvelopeTransfer(idBytes, encodedEnv).encode() ?: continue
            val pkt = makeSignedDirectedPacket(h, MessageType.PULL_ENVELOPE, transferPayload, fromPeerID, nowMs)
                ?: continue
            h.sendPacketDirected(pkt, fromPeerID)
        }
        return true
    }

    private fun handleEnvelope(
        h: CourierMeshHost,
        payload: ByteArray,
        peer: PeerInfo,
        fromPeerID: String,
        nowMs: Long
    ): Boolean {
        val transfer = PullSyncPacket.decodeEnvelopeTransfer(payload) ?: return false
        val envelope = CourierEnvelope.decode(transfer.envelopeBytes) ?: return false
        if (envelope.isExpired(nowMs)) return false

        val expectedHex = bytesToHex(transfer.id)
        val actualHex = CourierStore.sha256Hex(envelope.ciphertext)
        if (actualHex != expectedHex) return false

        val alreadyKnown = synchronized(lock) { expectedHex in seenReceivedEnvelopeIds } ||
            courierService.courierStore.containsInventoryId(expectedHex, nowMs)

        val acceptedOrDuplicate = if (alreadyKnown) {
            true
        } else {
            val depositorKey = peer.noisePublicKey ?: return false
            val accepted = courierService.acceptPullSyncEnvelope(envelope, depositorKey, peer, nowMs)
            if (accepted) {
                synchronized(lock) {
                    seenReceivedEnvelopeIds.add(expectedHex)
                    while (seenReceivedEnvelopeIds.size > MAX_SEEN_IDS) {
                        val oldest = seenReceivedEnvelopeIds.firstOrNull() ?: break
                        seenReceivedEnvelopeIds.remove(oldest)
                    }
                }
            }
            accepted
        }

        if (acceptedOrDuplicate) {
            val ackPayload = PullSyncPacket.IdList(listOf(transfer.id)).encode(allowEmpty = false) ?: return true
            val ackPkt = makeSignedDirectedPacket(h, MessageType.PULL_ACK, ackPayload, fromPeerID, nowMs)
            if (ackPkt != null) {
                h.sendPacketDirected(ackPkt, fromPeerID)
            }
        }
        return acceptedOrDuplicate
    }

    private fun handleAck(payload: ByteArray, nowMs: Long): Boolean {
        val ack = PullSyncPacket.decodeIdList(payload, allowEmpty = false) ?: return false
        val ackedMessageIds = mutableListOf<String>()
        synchronized(lock) {
            pruneOutboundLocked(nowMs)
            for (idBytes in ack.ids) {
                val removed = outboundRetries.remove(bytesToHex(idBytes))
                if (removed != null) {
                    ackedMessageIds += removed.messageID
                }
            }
        }
        ackedMessageIds.forEach { msgId ->
            runCatching { onOutboundAcked?.invoke(msgId) }
        }
        return true
    }

    fun wipe() {
        stopPeriodicSync()
        synchronized(lock) {
            outboundRetries.clear()
            seenReceivedEnvelopeIds.clear()
        }
    }

    private fun collectInventoryBytes(nowMs: Long): List<ByteArray> {
        val idHexes = LinkedHashSet<String>()
        synchronized(lock) {
            pruneOutboundLocked(nowMs)
            idHexes.addAll(outboundRetries.keys)
        }
        idHexes.addAll(courierService.courierStore.inventoryIds(nowMs))
        return idHexes
            .take(PullSyncPacket.MAX_IDS)
            .mapNotNull(::hexToBytes32)
    }

    private fun pruneOutboundLocked(nowMs: Long) {
        val iter = outboundRetries.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next().value
            if (entry.envelope.isExpired(nowMs) || nowMs - entry.createdAtMs > CourierEnvelope.MAX_LIFETIME_MS) {
                iter.remove()
            }
        }
    }

    private fun makeSignedDirectedPacket(
        h: CourierMeshHost,
        type: MessageType,
        payload: ByteArray,
        toPeerID: String,
        nowMs: Long
    ): BitchatPacket? {
        val senderBytes = hexToBytes8(h.myPeerID) ?: return null
        val recipientBytes = hexToBytes8(toPeerID) ?: return null
        val pkt = BitchatPacket(
            version = 1u,
            type = type.value,
            senderID = senderBytes,
            recipientID = recipientBytes,
            timestamp = nowMs.toULong(),
            payload = payload,
            signature = null,
            ttl = 1u
        )
        return h.signPacket(pkt)
    }

    companion object {
        const val SYNC_INTERVAL_MS = 15_000L
        private const val MAX_OUTBOUND_ITEMS = 100
        private const val MAX_WANT_BATCH = 16
        private const val MAX_SEEN_IDS = 1_000

        @Volatile
        private var sharedInstance: PullSyncManager? = null

        fun setShared(manager: PullSyncManager?) {
            sharedInstance = manager
        }

        fun tryGetShared(): PullSyncManager? = sharedInstance

        private fun hexToBytes8(hex: String): ByteArray? {
            if (hex.length < 16) return null
            val out = ByteArray(8)
            for (i in 0 until 8) {
                val b = hex.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
                out[i] = b.toByte()
            }
            return out
        }

        private fun hexToBytes32(hex: String): ByteArray? {
            if (hex.length != 64) return null
            val out = ByteArray(32)
            for (i in 0 until 32) {
                val b = hex.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
                out[i] = b.toByte()
            }
            return out
        }

        private fun bytesToHex(bytes: ByteArray): String =
            bytes.joinToString("") { "%02x".format(it) }
    }
}
