// Portions ported from bitchat (iOS), released under the Unlicense; distributed here under GPL-3.0.
package com.bitchat.android.courier

import android.content.Context
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.gateway.GatewayService
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrFilter
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.nostr.NostrProtocol
import com.bitchat.android.nostr.NostrRelayManager
import com.bitchat.android.protocol.CourierEnvelope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Parks sealed courier envelopes on Nostr relays as kind-1401 drops tagged `#x`, signed with
 * a fresh ephemeral throwaway Schnorr identity per publish so relays learn no stable sender key.
 *
 * - Own sender/recipient drop sync runs whenever internet relays are connected.
 * - Watching verified local peers' tags (`max 16`) and publishing carried third-party envelopes
 *   for offline neighbors (`max 20` pending drops, `20 KiB` cap, `30 min` cooldown) runs while
 *   Gateway forwarding is enabled (on by default in the app).
 */
class BridgeCourierService(
    internal val dedupStore: BridgeDropDedupStore,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    object Limits {
        const val MAX_PENDING_DROPS = 20
        const val HELD_ENVELOPE_PUBLISH_COOLDOWN_MS = 30L * 60L * 1000L
        const val MAX_WATCHED_PEERS = 16
        const val REFRESH_INTERVAL_MS = 30L * 60L * 1000L
        const val ANNOUNCE_REFRESH_DEBOUNCE_MS = 60L * 1000L
        const val MAX_DROP_ENVELOPE_BYTES = 20 * 1024
        const val MAX_TRACKED_IDS = 512
        const val OK_TIMEOUT_MS = 20_000L
    }

    private data class PendingDrop(
        val envelope: CourierEnvelope,
        val dedupKey: String?,
        val operationId: String?
    )

    private data class ActiveDropOp(
        val id: String,
        val onResult: (Boolean) -> Unit
    )

    data class VerifiedLocalPeer(
        val peerID: String,
        val noiseKey: ByteArray
    )

    // Injectable callbacks for tests and production wiring.
    var gatewayEnabled: () -> Boolean = { true }
    var relaysConnected: () -> Boolean = { false }
    var publishEvent: (event: NostrEvent, onRelayOk: (Boolean) -> Unit) -> Unit = { _, cb -> cb(false) }
    var openSubscription: (tagsHex: List<String>) -> Unit = {}
    var closeSubscription: () -> Unit = {}
    var myNoiseKey: () -> ByteArray? = { null }
    var localVerifiedPeers: () -> List<VerifiedLocalPeer> = { emptyList() }
    var sealBridgeEnvelope: (content: String, messageID: String, recipientNoiseKey: ByteArray) -> CourierEnvelope? =
        { _, _, _ -> null }
    var openEnvelope: (CourierEnvelope) -> Boolean = { false }
    var deliverToPeer: (CourierEnvelope, String) -> Boolean = { _, _ -> false }
    var heldEnvelopes: (cooldownMs: Long) -> List<CourierEnvelope> = { emptyList() }
    var markHeldEnvelopePublished: (CourierEnvelope) -> Unit = {}

    private val lock = Any()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var refreshJob: Job? = null
    private var announceDebounceJob: Job? = null
    private val attached = AtomicBoolean(false)
    private val relayListenerInstalled = AtomicBoolean(false)
    private val activeSubId = AtomicReference<String?>(null)

    private var myTagsHex: Set<String> = emptySet()
    private var watchedPeerTags: List<Pair<String, Set<String>>> = emptyList()
    private val pendingDrops = ArrayList<PendingDrop>()
    private val activeDropOps = LinkedHashMap<String, ActiveDropOp>()
    private val heldDropOps = LinkedHashMap<String, String>()
    private val rejectedDropKeys = ExpiringIDSet(Limits.MAX_TRACKED_IDS, CourierEnvelope.MAX_LIFETIME_MS)
    private var subscriptionOpen = false
    private var lastSubscribedTags: Set<String> = emptySet()
    private var lastAnnounceRefreshMs: Long = Long.MIN_VALUE

    private data class PendingOk(
        val onResult: (Boolean) -> Unit,
        val remainingRelays: MutableSet<String>,
        val timeoutJob: Job
    )

    // Track in-flight event IDs awaiting NIP-01 OK confirmation in production mode.
    private val awaitingOkCallbacks = LinkedHashMap<String, PendingOk>()

    fun attachProduction(
        context: Context,
        courierService: CourierService,
        myNoiseKeyProvider: () -> ByteArray?,
        verifiedPeersProvider: () -> List<VerifiedLocalPeer>,
        deliverDirectedToPeer: (CourierEnvelope, String) -> Boolean
    ) {
        val app = context.applicationContext
        gatewayEnabled = { GatewayService.shared.isEnabled }
        relaysConnected = {
            if (FeedNetwork.offlineForTests) {
                false
            } else {
                NostrRelayManager.getInstance(app).relays.value.any { it.isConnected }
            }
        }
        myNoiseKey = myNoiseKeyProvider
        localVerifiedPeers = verifiedPeersProvider
        sealBridgeEnvelope = { content, msgId, recipientKey ->
            courierService.sealBridgeCourierEnvelope(content, msgId, recipientKey)?.first
        }
        openEnvelope = { env -> courierService.openBridgedCourierEnvelope(env) }
        deliverToPeer = deliverDirectedToPeer
        heldEnvelopes = { cooldown -> courierService.courierStore.envelopesForBridgePublish(cooldown, clock()) }
        markHeldEnvelopePublished = { env -> courierService.courierStore.markBridgePublished(env, clock()) }

        val relayManager = NostrRelayManager.getInstance(app)
        publishEvent = { event, onResult ->
            if (FeedNetwork.offlineForTests) {
                onResult(false)
            } else {
                val targetRelays = FeedNetwork.relays.toMutableSet()
                if (targetRelays.isEmpty()) {
                    onResult(false)
                } else {
                    registerPendingOk(event.id, targetRelays, onResult)
                    relayManager.sendEvent(event, FeedNetwork.relays)
                }
            }
        }
        openSubscription = { tags ->
            if (!FeedNetwork.offlineForTests && tags.isNotEmpty()) {
                activeSubId.getAndSet(null)?.let { old ->
                    runCatching { relayManager.unsubscribe(old) }
                }
                val filter = NostrFilter(
                    kinds = listOf(NostrKind.COURIER_DROP),
                    tagFilters = mapOf("x" to tags),
                    limit = 100
                )
                val subId = relayManager.subscribe(
                    filter = filter,
                    handler = { event -> handleDropEvent(event) },
                    targetRelayUrls = FeedNetwork.relays,
                    owner = OWNER_DROPS,
                    observeOnly = true
                )
                activeSubId.set(subId)
            }
        }
        closeSubscription = {
            activeSubId.getAndSet(null)?.let { old ->
                runCatching { relayManager.unsubscribe(old) }
            }
        }

        if (relayListenerInstalled.compareAndSet(false, true)) {
            relayManager.addOkListener { relayUrl, eventId, accepted, _ ->
                handleRelayOk(relayUrl, eventId, accepted)
            }
            scope.launch {
                relayManager.relays.collect { statuses ->
                    val anyConnected = statuses.any { it.isConnected }
                    if (anyConnected || synchronized(lock) { subscriptionOpen }) {
                        refresh()
                    }
                }
            }
        }

        if (attached.compareAndSet(false, true)) {
            refreshJob = scope.launch {
                while (isActive) {
                    delay(Limits.REFRESH_INTERVAL_MS)
                    runCatching { refresh() }
                }
            }
        }
    }

    // ------------------------------------------------------------------ Sender Role

    fun depositDrop(
        content: String,
        messageID: String,
        recipientNoiseKey: ByteArray,
        onResult: (Boolean) -> Unit = {}
    ) {
        val nowMs = clock()
        val dedupKey = senderDropKey(messageID, recipientNoiseKey)
        val alreadySkipped = synchronized(lock) {
            dedupStore.hasPublished(dedupKey, nowMs) ||
                dedupKey in activeDropOps ||
                rejectedDropKeys.contains(dedupKey, nowMs)
        }
        if (alreadySkipped) {
            onResult(false)
            return
        }

        val envelope = sealBridgeEnvelope(content, messageID, recipientNoiseKey)
        if (envelope == null) {
            onResult(false)
            return
        }
        val encoded = envelope.encode()
        if (encoded == null || encoded.size > Limits.MAX_DROP_ENVELOPE_BYTES) {
            synchronized(lock) { rejectedDropKeys.insert(dedupKey, nowMs) }
            onResult(false)
            return
        }

        val opId = UUID.randomUUID().toString()
        synchronized(lock) {
            activeDropOps[dedupKey] = ActiveDropOp(opId, onResult)
        }
        publishDrop(envelope, dedupKey = dedupKey, operationId = opId, untrackedCompletion = null)
    }

    fun publishHeldEnvelopes() {
        if (!gatewayEnabled() || !relaysConnected()) return
        for (envelope in heldEnvelopes(Limits.HELD_ENVELOPE_PUBLISH_COOLDOWN_MS)) {
            val key = sha256Hex(envelope.ciphertext)
            val opId = UUID.randomUUID().toString()
            val shouldStart = synchronized(lock) {
                if (key in heldDropOps) {
                    false
                } else {
                    heldDropOps[key] = opId
                    true
                }
            }
            if (!shouldStart) continue
            publishDrop(envelope, dedupKey = null, operationId = null) { succeeded ->
                val isCurrent = synchronized(lock) {
                    if (heldDropOps[key] == opId) {
                        heldDropOps.remove(key)
                        true
                    } else {
                        false
                    }
                }
                if (isCurrent && succeeded) {
                    markHeldEnvelopePublished(envelope)
                }
            }
        }
    }

    private fun publishDrop(
        envelope: CourierEnvelope,
        dedupKey: String?,
        operationId: String?,
        untrackedCompletion: ((Boolean) -> Unit)?
    ) {
        val nowMs = clock()
        val encoded = envelope.encode()
        if (encoded == null || encoded.size > Limits.MAX_DROP_ENVELOPE_BYTES || envelope.isExpired(nowMs)) {
            finishPublish(dedupKey, operationId, succeeded = false, untrackedCompletion = untrackedCompletion)
            return
        }

        if (!relaysConnected()) {
            if (dedupKey == null) {
                untrackedCompletion?.invoke(false)
                return
            }
            val evicted = mutableListOf<PendingDrop>()
            synchronized(lock) {
                pendingDrops.add(PendingDrop(envelope, dedupKey, operationId))
                while (pendingDrops.size > Limits.MAX_PENDING_DROPS) {
                    evicted.add(pendingDrops.removeAt(0))
                }
            }
            evicted.forEach {
                finishPublish(it.dedupKey, it.operationId, succeeded = false, untrackedCompletion = null)
            }
            return
        }

        val event = runCatching {
            NostrProtocol.createCourierDropEvent(
                envelopeBytes = encoded,
                recipientTagHex = bytesToHex(envelope.recipientTag),
                expiresAtSeconds = (envelope.expiry.toLong() / 1000L),
                createdAtSeconds = nowMs / 1000L
            )
        }.getOrNull()

        if (event == null) {
            finishPublish(dedupKey, operationId, succeeded = false, untrackedCompletion = untrackedCompletion)
            return
        }

        publishEvent(event) { succeeded ->
            finishPublish(dedupKey, operationId, succeeded, untrackedCompletion)
        }
    }

    private fun finishPublish(
        dedupKey: String?,
        operationId: String?,
        succeeded: Boolean,
        untrackedCompletion: ((Boolean) -> Unit)?
    ): Boolean {
        if (dedupKey == null) {
            untrackedCompletion?.invoke(succeeded)
            return true
        }
        val op = synchronized(lock) {
            val active = activeDropOps[dedupKey]
            if (operationId == null || active == null || active.id != operationId) {
                return false
            }
            activeDropOps.remove(dedupKey)
            if (succeeded) {
                dedupStore.markPublished(dedupKey, clock())
            }
            active
        }
        op.onResult(succeeded)
        return true
    }

    fun flushPendingDrops() {
        if (!relaysConnected()) return
        val queued = synchronized(lock) {
            if (pendingDrops.isEmpty()) return
            ArrayList(pendingDrops).also { pendingDrops.clear() }
        }
        queued.forEach {
            publishDrop(it.envelope, it.dedupKey, it.operationId, untrackedCompletion = null)
        }
    }

    // ------------------------------------------------------------------ Subscriptions & Refresh

    fun refresh() {
        val gwOn = gatewayEnabled()
        if (!relaysConnected()) {
            synchronized(lock) {
                watchedPeerTags = emptyList()
                if (subscriptionOpen) {
                    closeSubscription()
                    subscriptionOpen = false
                    lastSubscribedTags = emptySet()
                }
            }
            return
        }

        val nowMs = clock()
        val ownTags = myNoiseKey()?.let { key ->
            CourierEnvelope.candidateTags(key, nowMs).mapTo(LinkedHashSet()) { bytesToHex(it) }
        } ?: emptySet()

        val peerTags = if (gwOn) {
            localVerifiedPeers()
                .take(Limits.MAX_WATCHED_PEERS)
                .map { peer ->
                    peer.peerID to CourierEnvelope.candidateTags(peer.noiseKey, nowMs)
                        .mapTo(LinkedHashSet()) { bytesToHex(it) }
                }
        } else {
            emptyList()
        }

        val allTags = LinkedHashSet<String>(ownTags)
        peerTags.forEach { allTags.addAll(it.second) }

        val shouldOpen = synchronized(lock) {
            myTagsHex = ownTags
            watchedPeerTags = peerTags
            if (allTags.isEmpty()) {
                if (subscriptionOpen) {
                    closeSubscription()
                    subscriptionOpen = false
                    lastSubscribedTags = emptySet()
                }
                false
            } else if (!subscriptionOpen || allTags != lastSubscribedTags) {
                subscriptionOpen = true
                lastSubscribedTags = LinkedHashSet(allTags)
                true
            } else {
                false
            }
        }
        if (shouldOpen) {
            openSubscription(allTags.sorted())
        }
        flushPendingDrops()
        if (gwOn) {
            publishHeldEnvelopes()
        }
    }

    fun refreshAfterVerifiedAnnounce() {
        val nowMs = clock()
        val remainingDelay = synchronized(lock) {
            val elapsed = if (lastAnnounceRefreshMs == Long.MIN_VALUE) Long.MAX_VALUE else nowMs - lastAnnounceRefreshMs
            if (elapsed >= Limits.ANNOUNCE_REFRESH_DEBOUNCE_MS) {
                lastAnnounceRefreshMs = nowMs
                0L
            } else {
                (Limits.ANNOUNCE_REFRESH_DEBOUNCE_MS - elapsed).coerceAtLeast(0L)
            }
        }
        if (remainingDelay == 0L) {
            refresh()
            return
        }
        if (announceDebounceJob?.isActive == true) return
        announceDebounceJob = scope.launch {
            delay(remainingDelay)
            synchronized(lock) { lastAnnounceRefreshMs = clock() }
            refresh()
        }
    }

    // ------------------------------------------------------------------ Inbound Drops

    fun handleDropEvent(event: NostrEvent) {
        if (event.kind != NostrKind.COURIER_DROP) return
        if (!event.isValidSignature()) return
        val nowMs = clock()
        if (dedupStore.hasSeenEvent(event.id, nowMs)) return

        val decodedBytes = runCatching { Base64.getDecoder().decode(event.content) }.getOrNull() ?: return
        if (decodedBytes.size > Limits.MAX_DROP_ENVELOPE_BYTES) return
        val envelope = CourierEnvelope.decode(decodedBytes) ?: return
        if (envelope.isExpired(nowMs)) return

        val tagHex = bytesToHex(envelope.recipientTag)
        val hasMatchingXTag = event.tags.any { it.size >= 2 && it[0] == "x" && it[1] == tagHex }
        if (!hasMatchingXTag) return

        val (ownTagsSnapshot, peerTagsSnapshot) = synchronized(lock) {
            myTagsHex to watchedPeerTags
        }

        if (tagHex in ownTagsSnapshot) {
            if (openEnvelope(envelope)) {
                dedupStore.markSeenEvent(event.id, nowMs)
            }
            return
        }

        if (!gatewayEnabled()) return
        val match = peerTagsSnapshot.firstOrNull { tagHex in it.second } ?: return
        if (deliverToPeer(envelope, match.first)) {
            dedupStore.markSeenEvent(event.id, nowMs)
        }
    }

    internal fun registerPendingOk(
        eventId: String,
        targetRelays: Set<String>,
        onResult: (Boolean) -> Unit
    ) {
        if (targetRelays.isEmpty()) {
            onResult(false)
            return
        }
        val timeoutJob = scope.launch {
            delay(Limits.OK_TIMEOUT_MS)
            val expired = synchronized(lock) { awaitingOkCallbacks.remove(eventId) } ?: return@launch
            expired.onResult(false)
        }
        synchronized(lock) {
            awaitingOkCallbacks.remove(eventId)?.timeoutJob?.cancel()
            awaitingOkCallbacks[eventId] = PendingOk(
                onResult = onResult,
                remainingRelays = targetRelays.toMutableSet(),
                timeoutJob = timeoutJob
            )
        }
    }

    internal fun handleRelayOk(relayUrl: String, eventId: String, accepted: Boolean) {
        val resolved = synchronized(lock) {
            val pending = awaitingOkCallbacks[eventId] ?: return@synchronized null
            if (accepted) {
                awaitingOkCallbacks.remove(eventId)
                pending
            } else {
                pending.remainingRelays.remove(relayUrl)
                if (pending.remainingRelays.isEmpty()) {
                    awaitingOkCallbacks.remove(eventId)
                    pending
                } else {
                    null
                }
            }
        }
        if (resolved != null) {
            resolved.timeoutJob.cancel()
            resolved.onResult(accepted)
        }
    }

    fun pendingDropCount(): Int = synchronized(lock) { pendingDrops.size }
    fun watchedPeerCount(): Int = synchronized(lock) { watchedPeerTags.size }

    fun wipe() {
        val (callbacks, pendingOk) = synchronized(lock) {
            pendingDrops.clear()
            heldDropOps.clear()
            val pending = awaitingOkCallbacks.values.toList()
            awaitingOkCallbacks.clear()
            watchedPeerTags = emptyList()
            myTagsHex = emptySet()
            lastSubscribedTags = emptySet()
            subscriptionOpen = false
            val cbs = activeDropOps.values.map { it.onResult }
            activeDropOps.clear()
            rejectedDropKeys.clear()
            cbs to pending
        }
        closeSubscription()
        dedupStore.wipe()
        pendingOk.forEach {
            it.timeoutJob.cancel()
            it.onResult(false)
        }
        callbacks.forEach { it(false) }
    }

    companion object {
        private const val TAG = "BridgeCourierService"
        private const val OWNER_DROPS = "courier-drops"

        @Volatile
        private var sharedInstance: BridgeCourierService? = null

        fun getOrCreate(context: Context): BridgeCourierService {
            return sharedInstance ?: synchronized(this) {
                sharedInstance ?: BridgeCourierService(
                    dedupStore = BridgeDropDedupStore(CourierDatabase.getInstance(context.applicationContext))
                ).also { sharedInstance = it }
            }
        }

        fun tryGetShared(): BridgeCourierService? = sharedInstance

        internal fun setSharedForTests(service: BridgeCourierService?) {
            sharedInstance = service
        }

        fun senderDropKey(messageID: String, recipientNoiseKey: ByteArray): String {
            val prefix = "bitchat-bridge-drop-dedup-v2".toByteArray(Charsets.UTF_8)
            val idBytes = messageID.toByteArray(Charsets.UTF_8)
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(prefix)
            digest.update(intToBe32(idBytes.size))
            digest.update(idBytes)
            digest.update(intToBe32(recipientNoiseKey.size))
            digest.update(recipientNoiseKey)
            return "v2:${bytesToHex(digest.digest())}"
        }

        private fun intToBe32(value: Int): ByteArray = byteArrayOf(
            ((value ushr 24) and 0xFF).toByte(),
            ((value ushr 16) and 0xFF).toByte(),
            ((value ushr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte()
        )

        private fun sha256Hex(bytes: ByteArray): String =
            bytesToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        private fun bytesToHex(bytes: ByteArray): String =
            bytes.joinToString("") { "%02x".format(it) }
    }
}
