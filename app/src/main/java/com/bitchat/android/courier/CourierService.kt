package com.bitchat.android.courier

import android.content.Context
import android.util.Log
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.mesh.PeerInfo
import com.bitchat.android.model.NoisePayload
import com.bitchat.android.model.NoisePayloadType
import com.bitchat.android.model.PeerCapabilities
import com.bitchat.android.model.PrivateMessagePacket
import com.bitchat.android.noise.CourierNoiseSealer
import com.bitchat.android.noise.NoisePeerIdentity
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.CourierEnvelope
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.PrekeyBundle
import com.bitchat.android.util.AppConstants
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Seam connecting [CourierService] to active mesh transport, cryptography, and delivery callbacks
 * without creating direct cycles on Android service instances.
 */
interface CourierMeshHost {
    val myPeerID: String
    fun getStaticPublicKey(): ByteArray?
    fun getSigningPublicKey(): ByteArray?
    fun getPeerInfo(peerID: String): PeerInfo?
    fun getConnectedPeers(): List<PeerInfo>
    fun getPersistedSigningKey(noisePublicKey: ByteArray): ByteArray?
    fun verifyEd25519(signature: ByteArray, data: ByteArray, publicKey: ByteArray): Boolean
    fun signData(data: ByteArray): ByteArray?
    fun signPacket(packet: BitchatPacket): BitchatPacket?
    fun verifyPacketSignatureStrict(packet: BitchatPacket, peerID: String): Boolean
    fun sealCourierPayload(payload: ByteArray, recipientStaticKey: ByteArray): ByteArray
    fun openCourierPayload(ciphertext: ByteArray): CourierNoiseSealer.OpenedCourierPayload
    fun sealPrekeyPayload(payload: ByteArray, recipientPrekey: PrekeyBundle.Prekey): ByteArray
    fun openPrekeyPayload(ciphertext: ByteArray, prekeyPrivateKey: ByteArray, prekeyID: UInt): CourierNoiseSealer.OpenedCourierPayload
    fun broadcastPacket(packet: BitchatPacket)
    fun sendPacketDirected(packet: BitchatPacket, toPeerID: String): Boolean
    fun onGossipPublicPacketSeen(packet: BitchatPacket)
    fun isBlockedFingerprint(fingerprintHex: String): Boolean
    fun deliverOpenedPrivateMessage(
        senderNoiseKey: ByteArray,
        senderPeerID: String,
        messageID: String,
        content: String,
        timestampMs: Long,
        isForwardSecret: Boolean
    )
}

/**
 * Coordinates one-time prekey bundles (`0x24`), sealed courier envelopes (`0x04`), trust-tiered
 * quota deposits, direct/relayed handovers, spray-and-wait forwarding, and prekey/static
 * sealing fallback.
 */
class CourierService(
    internal val localPrekeys: LocalPrekeyStore,
    internal val prekeyBundles: PrekeyBundleStore,
    internal val courierStore: CourierStore,
    private val database: CourierDatabase? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val isMutualFavoriteOverride: ((ByteArray) -> Boolean)? = null,
    private val favoriteNostrNpubOverride: ((ByteArray) -> String?)? = null,
    private val isMutualNostrFollowOverride: ((String) -> Boolean)? = null
) {
    @Volatile
    private var host: CourierMeshHost? = null

    @Volatile
    private var appContext: Context? = null

    private val lock = Any()
    private var lastPrekeyBroadcastMs: Long = Long.MIN_VALUE
    private val pendingPrekeyBundles = LinkedHashMap<String, BitchatPacket>()
    private val openedMessageIdsInMemory = LinkedHashSet<String>()

    fun attachHost(meshHost: CourierMeshHost, context: Context? = null) {
        host = meshHost
        if (context != null) {
            appContext = context.applicationContext
        }
    }

    // ------------------------------------------------------------------ Prekeys (0x24)

    fun currentPrekeyBundle(): PrekeyBundle? {
        val h = host ?: return null
        val myNoisePub = h.getStaticPublicKey() ?: return null
        val (prekeys, generatedAt) = localPrekeys.currentBundlePrekeys(clock())
        if (prekeys.isEmpty()) return null
        val unsigned = PrekeyBundle(
            noiseStaticPublicKey = myNoisePub,
            prekeys = prekeys,
            generatedAt = generatedAt,
            signature = ByteArray(PrekeyBundle.SIGNATURE_LENGTH)
        )
        val sig = h.signData(unsigned.signableBytes()) ?: return null
        return unsigned.withSignature(sig)
    }

    fun maybeBroadcastPrekeyBundle(force: Boolean = false): Boolean {
        val h = host ?: return false
        val nowMs = clock()
        synchronized(lock) {
            if (!force && lastPrekeyBroadcastMs != Long.MIN_VALUE &&
                nowMs - lastPrekeyBroadcastMs < PREKEY_BUNDLE_REBROADCAST_MS
            ) {
                return false
            }
            lastPrekeyBroadcastMs = nowMs
        }
        val bundle = currentPrekeyBundle() ?: return false
        val payload = bundle.encode() ?: return false
        val myIdBytes = hexToBytes8(h.myPeerID) ?: return false
        val unsigned = BitchatPacket(
            version = 1u,
            type = MessageType.PREKEY_BUNDLE.value,
            senderID = myIdBytes,
            recipientID = null,
            timestamp = nowMs.toULong(),
            payload = payload,
            signature = null,
            ttl = AppConstants.MESSAGE_TTL_HOPS
        )
        val signed = h.signPacket(unsigned) ?: return false
        h.broadcastPacket(signed)
        h.onGossipPublicPacketSeen(signed)
        return true
    }

    fun handlePrekeyBundle(packet: BitchatPacket, fromPeerID: String): Boolean {
        val h = host ?: return false
        val bundle = PrekeyBundle.decode(packet.payload) ?: return false
        val myNoiseKey = h.getStaticPublicKey()
        if (myNoiseKey != null && bundle.noiseStaticPublicKey.contentEquals(myNoiseKey)) {
            return false
        }
        val ownerPeerID = NoisePeerIdentity.derivePeerID(bundle.noiseStaticPublicKey) ?: return false
        val senderPeerID = packet.senderID.joinToString("") { "%02x".format(it) }
        if (senderPeerID != ownerPeerID) {
            return false
        }

        val signingKey = resolveSigningKey(h, ownerPeerID, bundle.noiseStaticPublicKey)
        if (signingKey == null) {
            synchronized(lock) {
                if (ownerPeerID in pendingPrekeyBundles || pendingPrekeyBundles.size < PENDING_PREKEY_BUNDLE_CAP) {
                    pendingPrekeyBundles[ownerPeerID] = packet
                }
            }
            return false
        }
        return ingestVerifiedBundle(h, bundle, packet, ownerPeerID, signingKey)
    }

    /**
     * Retries a buffered 0x24 bundle once the owner's 0x21 signing key may be known.
     *
     * Callers include verified announces and handshake completion, which run before the
     * owner's 0x21 is proven. The bundle is therefore only taken out of the buffer once a persisted
     * signing key resolves; until then it stays for the real 0x21 resolution to drain.
     */
    fun drainPendingPrekeyBundles(ownerPeerID: String) {
        val h = host ?: return
        val packet = synchronized(lock) { pendingPrekeyBundles[ownerPeerID] } ?: return
        val bundle = PrekeyBundle.decode(packet.payload)
        if (bundle == null) {
            removePendingPrekeyBundleIfSame(ownerPeerID, packet)
            return
        }
        val signingKey = resolveSigningKey(h, ownerPeerID, bundle.noiseStaticPublicKey) ?: return
        // Only the drain that removes this exact entry ingests it (a newer bundle may have replaced it).
        if (!removePendingPrekeyBundleIfSame(ownerPeerID, packet)) return
        ingestVerifiedBundle(h, bundle, packet, ownerPeerID, signingKey)
    }

    private fun removePendingPrekeyBundleIfSame(ownerPeerID: String, packet: BitchatPacket): Boolean =
        synchronized(lock) {
            if (pendingPrekeyBundles[ownerPeerID] === packet) {
                pendingPrekeyBundles.remove(ownerPeerID)
                true
            } else {
                false
            }
        }

    private fun ingestVerifiedBundle(
        h: CourierMeshHost,
        bundle: PrekeyBundle,
        packet: BitchatPacket,
        ownerPeerID: String,
        signingKey: ByteArray
    ): Boolean {
        if (signingKey.size != PrekeyBundle.KEY_LENGTH) return false
        val sig = packet.signature ?: return false
        val preimage = packet.toBinaryDataForSigning() ?: return false
        if (!h.verifyEd25519(bundle.signature, bundle.signableBytes(), signingKey)) return false
        if (!h.verifyEd25519(sig, preimage, signingKey)) return false

        val ingested = prekeyBundles.ingest(bundle, clock())
        if (ingested) {
            Log.d(TAG, "Cached ${bundle.prekeys.size} prekey(s) for peer=${ownerPeerID.take(8)}")
        }
        h.onGossipPublicPacketSeen(packet)
        return true
    }

    private fun resolveSigningKey(
        h: CourierMeshHost,
        @Suppress("UNUSED_PARAMETER") ownerPeerID: String,
        noiseKey: ByteArray
    ): ByteArray? = h.getPersistedSigningKey(noiseKey)

    // ------------------------------------------------------------------ Courier Sealing & Deposits

    /**
     * Seals [content] for [recipientNoiseKey] using a cached one-time prekey if available (unless
     * the live peer omits [PeerCapabilities.PREKEYS]), else falls back to static Noise X.
     * Returns `(envelope, isForwardSecret)`.
     */
    fun sealEnvelope(
        content: String,
        messageID: String,
        recipientNoiseKey: ByteArray,
        copies: Int = INITIAL_SPRAY_COPIES,
        nowMs: Long = clock()
    ): Pair<CourierEnvelope, Boolean>? {
        val h = host ?: return null
        val pmBytes = PrivateMessagePacket(messageID = messageID, content = content).encode() ?: return null
        val typedPayload = NoisePayload(NoisePayloadType.PRIVATE_MESSAGE, pmBytes).encode()
        val prekey = assignRecipientPrekey(h, messageID, recipientNoiseKey, nowMs)
        return runCatching {
            val ciphertext: ByteArray
            val prekeyId: UInt?
            val forwardSecret: Boolean
            if (prekey != null) {
                ciphertext = h.sealPrekeyPayload(typedPayload, prekey)
                prekeyId = prekey.id
                forwardSecret = true
            } else {
                ciphertext = h.sealCourierPayload(typedPayload, recipientNoiseKey)
                prekeyId = null
                forwardSecret = false
            }
            val env = CourierEnvelope(
                recipientTag = CourierEnvelope.recipientTag(recipientNoiseKey, CourierEnvelope.epochDay(nowMs)),
                expiry = (nowMs + CourierEnvelope.MAX_LIFETIME_MS).toULong(),
                ciphertext = ciphertext,
                copies = copies,
                prekeyID = prekeyId
            )
            env to forwardSecret
        }.getOrNull()
    }

    fun sealBridgeCourierEnvelope(
        content: String,
        messageID: String,
        recipientNoiseKey: ByteArray
    ): Pair<CourierEnvelope, Boolean>? =
        sealEnvelope(content, messageID, recipientNoiseKey, copies = 1)

    /**
     * Deposits an outbound offline DM with eligible connected couriers (up to [MAX_COURIERS_PER_MESSAGE]).
     * Returns `(depositedCount, isForwardSecret)` so caller can record courier usage & forward-secrecy state.
     */
    fun depositOutboundMessage(
        content: String,
        messageID: String,
        recipientNoiseKey: ByteArray,
        alreadyDepositedNoiseKeysHex: MutableSet<String>
    ): Pair<Int, Boolean?> {
        val h = host ?: return 0 to null
        BridgeCourierService.tryGetShared()?.depositDrop(content, messageID, recipientNoiseKey)
        val remainingSlots = MAX_COURIERS_PER_MESSAGE - alreadyDepositedNoiseKeysHex.size
        if (remainingSlots <= 0) return 0 to null

        val (envelope, isForwardSecret) = sealEnvelope(
            content = content,
            messageID = messageID,
            recipientNoiseKey = recipientNoiseKey,
            copies = INITIAL_SPRAY_COPIES
        ) ?: return 0 to null
        PullSyncManager.tryGetShared()?.recordOutboundEnvelope(messageID, envelope, clock())

        val candidates = eligibleCouriers(h, recipientNoiseKey, alreadyDepositedNoiseKeysHex, remainingSlots)
        if (candidates.isEmpty()) return 0 to isForwardSecret
        val payload = envelope.encode() ?: return 0 to isForwardSecret

        var sentCount = 0
        for ((peer, noiseHex) in candidates) {
            val pkt = makeCourierPacket(h, payload, peer.id) ?: continue
            if (h.sendPacketDirected(pkt, peer.id)) {
                alreadyDepositedNoiseKeysHex.add(noiseHex)
                sentCount++
            }
        }
        return sentCount to isForwardSecret
    }

    /** Returns connected verified couriers ranked favorites-first for deposit retry. */
    private fun eligibleCouriers(
        h: CourierMeshHost,
        recipientNoiseKey: ByteArray,
        excludingNoiseHex: Set<String>,
        limit: Int
    ): List<Pair<PeerInfo, String>> {
        val connected = h.getConnectedPeers()
        val favoriteTier = ArrayList<Pair<PeerInfo, String>>()
        val verifiedTier = ArrayList<Pair<PeerInfo, String>>()
        for (peer in connected) {
            val noiseKey = peer.noisePublicKey ?: continue
            if (noiseKey.contentEquals(recipientNoiseKey)) continue
            val hex = bytesToHex(noiseKey)
            if (hex in excludingNoiseHex) continue
            when (classifyDepositorTier(peer, noiseKey)) {
                CourierDepositTier.FAVORITE -> favoriteTier.add(peer to hex)
                CourierDepositTier.VERIFIED -> verifiedTier.add(peer to hex)
                null -> Unit
            }
        }
        return (favoriteTier + verifiedTier).take(limit)
    }

    fun clearPrekeyAssignment(messageID: String) {
        prekeyBundles.clearAssignment(messageID)
    }

    private fun assignRecipientPrekey(
        h: CourierMeshHost,
        messageID: String,
        recipientNoiseKey: ByteArray,
        nowMs: Long
    ): PrekeyBundle.Prekey? {
        val shortID = NoisePeerIdentity.derivePeerID(recipientNoiseKey)
        val livePeer = shortID?.let { h.getPeerInfo(it) }
        if (livePeer != null && livePeer.capabilities?.contains(PeerCapabilities.PREKEYS) != true) {
            return null
        }
        return prekeyBundles.assignPrekey(messageID, recipientNoiseKey, nowMs)
    }

    // ------------------------------------------------------------------ Inbound Handling (0x04)

    fun handleCourierEnvelope(routed: RoutedPacketLike): Boolean {
        return handleCourierPacket(routed.packet, routed.fromPeerID, routed.isDirectLink)
    }

    fun handleCourierEnvelope(packet: BitchatPacket, fromPeerID: String): Boolean =
        handleCourierPacket(packet, fromPeerID, isDirectLink = false)

    private fun handleCourierPacket(
        packet: BitchatPacket,
        fromPeerID: String,
        isDirectLink: Boolean
    ): Boolean {
        val h = host ?: return false
        val envelope = CourierEnvelope.decode(packet.payload) ?: return false
        val nowMs = clock()
        if (envelope.isExpired(nowMs)) return false

        val myKey = h.getStaticPublicKey() ?: return false
        val matchesUs = CourierEnvelope.candidateTags(myKey, nowMs)
            .any { it.contentEquals(envelope.recipientTag) }
        return if (matchesUs) {
            openCourierEnvelope(envelope, nowMs)
        } else {
            acceptCourierDeposit(h, envelope, packet, fromPeerID, isDirectLink, nowMs)
        }
    }

    fun openBridgedCourierEnvelope(envelope: CourierEnvelope): Boolean {
        val h = host ?: return false
        val nowMs = clock()
        if (envelope.isExpired(nowMs)) return false
        val myKey = h.getStaticPublicKey() ?: return false
        val matchesUs = CourierEnvelope.candidateTags(myKey, nowMs)
            .any { it.contentEquals(envelope.recipientTag) }
        if (!matchesUs) return false
        return openCourierEnvelope(envelope, nowMs)
    }

    fun openCourierEnvelope(envelope: CourierEnvelope, nowMs: Long = clock()): Boolean {
        val h = host ?: return false
        val openedResult = runCatching {
            val prekeyId = envelope.prekeyID
            if (prekeyId != null) {
                val prekeyPriv = localPrekeys.privateKey(prekeyId, nowMs)
                    ?: return false
                val opened = h.openPrekeyPayload(envelope.ciphertext, prekeyPriv, prekeyId)
                val consumed = localPrekeys.markConsumed(prekeyId, nowMs)
                if (consumed) {
                    val replenished = localPrekeys.replenishIfNeeded(nowMs)
                    maybeBroadcastPrekeyBundle(force = replenished)
                }
                Triple(opened.payload, opened.senderStaticKey, true)
            } else {
                val opened = h.openCourierPayload(envelope.ciphertext)
                Triple(opened.payload, opened.senderStaticKey, false)
            }
        }.getOrNull() ?: return false

        val (typedBytes, senderStaticKey, isForwardSecret) = openedResult
        val noisePayload = NoisePayload.decode(typedBytes) ?: return true
        if (noisePayload.type != NoisePayloadType.PRIVATE_MESSAGE) return true
        val pm = PrivateMessagePacket.decode(noisePayload.data) ?: return true

        if (!markOpenedIfNew(pm.messageID, nowMs)) {
            return true
        }
        val fingerprint = sha256Hex(senderStaticKey)
        if (h.isBlockedFingerprint(fingerprint)) {
            return true
        }
        val shortId = NoisePeerIdentity.derivePeerID(senderStaticKey)
        val senderPeerId = if (shortId != null && h.getPeerInfo(shortId) != null) {
            shortId
        } else {
            bytesToHex(senderStaticKey)
        }
        h.deliverOpenedPrivateMessage(
            senderNoiseKey = senderStaticKey,
            senderPeerID = senderPeerId,
            messageID = pm.messageID,
            content = pm.content,
            timestampMs = nowMs,
            isForwardSecret = isForwardSecret
        )
        return true
    }

    private fun acceptCourierDeposit(
        h: CourierMeshHost,
        envelope: CourierEnvelope,
        packet: BitchatPacket,
        fromPeerID: String,
        isDirectLink: Boolean,
        nowMs: Long
    ): Boolean {
        val senderHex = packet.senderID.joinToString("") { "%02x".format(it) }
        if (senderHex != fromPeerID) return false
        val depositorInfo = h.getPeerInfo(fromPeerID) ?: return false
        val depositorNoiseKey = depositorInfo.noisePublicKey ?: return false
        if (!h.verifyPacketSignatureStrict(packet, fromPeerID)) return false

        // Direct verified nearby or trusted favorite/mutual-follow tier.
        val tier = classifyDepositorTier(depositorInfo, depositorNoiseKey) ?: return false
        return courierStore.deposit(envelope, depositorNoiseKey, tier, nowMs)
    }

    internal fun classifyDepositorTier(
        peerInfo: PeerInfo?,
        depositorNoiseKey: ByteArray
    ): CourierDepositTier? {
        val isMutualFav: (ByteArray) -> Boolean = isMutualFavoriteOverride ?: { key ->
            runCatching { FavoritesPersistenceService.shared.getFavoriteStatus(key)?.isMutual == true }
                .getOrDefault(false)
        }
        val favNpub: String? = favoriteNostrNpubOverride?.invoke(depositorNoiseKey) ?: runCatching {
            FavoritesPersistenceService.shared.findNostrPubkey(depositorNoiseKey)
        }.getOrNull()
        val isMutualFollow: (String) -> Boolean = isMutualNostrFollowOverride ?: { nostrHex ->
            appContext?.let { ctx ->
                runCatching { FeedDatabase.getInstance(ctx).isMutualFollow(nostrHex) }.getOrDefault(false)
            } ?: false
        }
        return CourierDepositPolicy.classifyTier(
            depositorNoiseKey = depositorNoiseKey,
            boundNostrPubkeyHex = peerInfo?.boundNostrPubkeyHex,
            favoriteNostrPubkeyBech32 = favNpub,
            isVerifiedNearby = peerInfo?.isVerifiedNearby == true,
            isMutualFavorite = isMutualFav,
            isMutualNostrFollow = isMutualFollow
        )
    }

    // ------------------------------------------------------------------ Encounters: Handover & Spray

    fun onVerifiedAnnounce(peerID: String, isDirectLink: Boolean) {
        drainPendingPrekeyBundles(peerID)
        val h = host ?: return
        val info = h.getPeerInfo(peerID) ?: return
        val noiseKey = info.noisePublicKey ?: return

        // If the peer bound a Nostr account we follow, refresh follow-back status asynchronously.
        val ctx = appContext
        val boundHex = info.boundNostrPubkeyHex
        if (ctx != null && !boundHex.isNullOrBlank()) {
            runCatching { FeedNetwork.checkFollowerStatusIfFollowed(ctx, boundHex) }
        }

        if (courierStore.isEmpty) return
        val nowMs = clock()
        if (isDirectLink || info.isVerifiedNearby) {
            deliverDirectAndSpray(h, peerID, noiseKey, info, nowMs)
        } else {
            val envelopes = courierStore.envelopesForRemoteHandover(noiseKey, REMOTE_HANDOVER_COOLDOWN_MS, nowMs)
            for (env in envelopes) {
                val payload = env.encode() ?: continue
                val pkt = makeCourierPacket(h, payload, peerID) ?: continue
                h.broadcastPacket(pkt)
            }
        }
    }

    fun onVerifiedNearbyPeerReady(peerID: String) {
        drainPendingPrekeyBundles(peerID)
        val h = host ?: return
        val info = h.getPeerInfo(peerID) ?: return
        val noiseKey = info.noisePublicKey ?: return
        if (!courierStore.isEmpty) {
            deliverDirectAndSpray(h, peerID, noiseKey, info, clock())
        }
    }

    private fun deliverDirectAndSpray(
        h: CourierMeshHost,
        peerID: String,
        noiseKey: ByteArray,
        info: PeerInfo,
        nowMs: Long
    ) {
        courierStore.handoverEnvelopes(noiseKey, nowMs) { envelope ->
            val payload = envelope.encode() ?: return@handoverEnvelopes false
            val pkt = makeCourierPacket(h, payload, peerID) ?: return@handoverEnvelopes false
            h.sendPacketDirected(pkt, peerID)
        }
        if (classifyDepositorTier(info, noiseKey) != null) {
            courierStore.transferSprayCopies(noiseKey, nowMs) { copy ->
                val payload = copy.encode() ?: return@transferSprayCopies false
                val pkt = makeCourierPacket(h, payload, peerID) ?: return@transferSprayCopies false
                h.sendPacketDirected(pkt, peerID)
            }
        }
    }

    /** Called by pull sync when delivering/receiving an envelope for pull synchronization. */
    fun acceptPullSyncEnvelope(
        envelope: CourierEnvelope,
        depositorNoiseKey: ByteArray,
        depositorPeerInfo: PeerInfo?,
        nowMs: Long = clock()
    ): Boolean {
        val h = host ?: return false
        if (envelope.isExpired(nowMs)) return false
        val myKey = h.getStaticPublicKey()
        if (myKey != null && CourierEnvelope.candidateTags(myKey, nowMs).any { it.contentEquals(envelope.recipientTag) }) {
            return openCourierEnvelope(envelope, nowMs)
        }
        val tier = classifyDepositorTier(depositorPeerInfo, depositorNoiseKey) ?: return false
        return courierStore.deposit(envelope.withCopies(1), depositorNoiseKey, tier, nowMs)
    }

    /** Sends a bridged drop directly over verified nearby BLE to [toPeerID] with copies=1. */
    fun deliverBridgedEnvelope(envelope: CourierEnvelope, toPeerID: String): Boolean {
        val h = host ?: return false
        val info = h.getPeerInfo(toPeerID) ?: return false
        if (!info.isConnected || !info.isVerifiedNearby) return false
        val payload = envelope.withCopies(1).encode() ?: return false
        val pkt = makeCourierPacket(h, payload, toPeerID) ?: return false
        return h.sendPacketDirected(pkt, toPeerID)
    }

    // ------------------------------------------------------------------ Panic Wipe

    fun wipeForPanic(context: Context? = appContext): Boolean {
        synchronized(lock) {
            pendingPrekeyBundles.clear()
            openedMessageIdsInMemory.clear()
            lastPrekeyBroadcastMs = Long.MIN_VALUE
        }
        var ok = true
        runCatching { localPrekeys.wipe() }.onFailure { ok = false }
        runCatching { prekeyBundles.wipe() }.onFailure { ok = false }
        runCatching { courierStore.wipe() }.onFailure { ok = false }
        runCatching {
            val db = database ?: context?.let { CourierDatabase.getInstance(it) }
            db?.wipeAll()
        }.onFailure { ok = false }
        PullSyncManager.tryGetShared()?.wipe()
        BridgeCourierService.tryGetShared()?.wipe()
        return ok
    }

    private fun makeCourierPacket(h: CourierMeshHost, payload: ByteArray, toPeerID: String): BitchatPacket? {
        val senderBytes = hexToBytes8(h.myPeerID) ?: return null
        val recipientBytes = hexToBytes8(toPeerID) ?: return null
        val packet = BitchatPacket(
            version = 1u,
            type = MessageType.COURIER_ENVELOPE.value,
            senderID = senderBytes,
            recipientID = recipientBytes,
            timestamp = clock().toULong(),
            payload = payload,
            signature = null,
            ttl = AppConstants.MESSAGE_TTL_HOPS
        )
        return h.signPacket(packet) ?: packet
    }

    private fun markOpenedIfNew(messageID: String, nowMs: Long): Boolean {
        database?.let {
            return it.recordOpenedMessageIfNew(messageID, nowMs)
        }
        synchronized(lock) {
            if (messageID in openedMessageIdsInMemory) return false
            openedMessageIdsInMemory.add(messageID)
            while (openedMessageIdsInMemory.size > MAX_MEMORY_OPENED_IDS) {
                val oldest = openedMessageIdsInMemory.firstOrNull() ?: break
                openedMessageIdsInMemory.remove(oldest)
            }
            return true
        }
    }

    data class RoutedPacketLike(
        val packet: BitchatPacket,
        val fromPeerID: String,
        val isDirectLink: Boolean
    )

    companion object {
        private const val TAG = "CourierService"
        const val PREKEY_BUNDLE_REBROADCAST_MS = 5L * 60L * 1000L
        const val REMOTE_HANDOVER_COOLDOWN_MS = 60L * 1000L
        const val INITIAL_SPRAY_COPIES = 4
        const val MAX_COURIERS_PER_MESSAGE = 3
        private const val PENDING_PREKEY_BUNDLE_CAP = 64
        private const val MAX_MEMORY_OPENED_IDS = 2_000

        @Volatile
        private var sharedInstance: CourierService? = null

        val shared: CourierService
            get() = sharedInstance ?: error("CourierService not initialized; call getOrCreate(context)")

        fun getOrCreate(context: Context): CourierService {
            return sharedInstance ?: synchronized(this) {
                sharedInstance ?: createProduction(context.applicationContext).also { sharedInstance = it }
            }
        }

        fun tryGetShared(): CourierService? = sharedInstance

        private fun createProduction(context: Context): CourierService {
            val db = CourierDatabase.getInstance(context)
            val storage = SecureIdentityPrekeyStorage(SecureIdentityStateManager(context))
            return CourierService(
                localPrekeys = LocalPrekeyStore(storage),
                prekeyBundles = PrekeyBundleStore(db),
                courierStore = CourierStore(db),
                database = db
            ).also { it.appContext = context }
        }

        internal fun setSharedForTests(service: CourierService?) {
            sharedInstance = service
        }

        private fun hexToBytes8(hex: String): ByteArray? {
            if (hex.length < 16) return null
            val out = ByteArray(8)
            for (i in 0 until 8) {
                val b = hex.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
                out[i] = b.toByte()
            }
            return out
        }

        private fun bytesToHex(bytes: ByteArray): String =
            bytes.joinToString("") { "%02x".format(it) }

        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }
    }
}
