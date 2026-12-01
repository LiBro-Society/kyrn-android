// Portions ported from bitchat (iOS), released under the Unlicense; distributed here under GPL-3.0.

package com.bitchat.android.gateway

import android.app.Application
import android.content.Context
import android.util.Log
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.kaspa.KaspaDatabase
import com.bitchat.android.kaspa.KaspaHttpException
import com.bitchat.android.kaspa.KaspaWalletGuard
import com.bitchat.android.kaspa.KaspaWalletRuntime
import com.bitchat.android.kaspa.KaspaWitnessClient
import com.bitchat.android.kaspa.KaspaWitnessFetcher
import com.bitchat.android.kaspa.KaspaWitnessPolicy
import com.bitchat.android.kaspa.KaspaWitnessReceipt
import com.bitchat.android.kaspa.KaspaWitnessReceiptCodec
import com.bitchat.android.kaspa.OkHttpKaspaApiClient
import com.bitchat.android.kaspa.OkHttpKaspaWitnessClient
import com.bitchat.android.kaspa.PaymentStatus
import com.bitchat.android.kaspa.SubmitConfirmation
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaTransactionId
import com.bitchat.android.kaspa.core.KaspaUnit
import com.bitchat.android.kaspa.core.KaspaUtxoSelector
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.PostTransactionResponse
import com.bitchat.android.kaspa.core.RawInput
import com.bitchat.android.kaspa.core.RawOutputWithVersion
import com.bitchat.android.kaspa.core.RawTransaction
import com.bitchat.android.kaspa.core.ScriptPublicKeyWithVersion
import com.bitchat.android.model.LocalGatewayState
import com.bitchat.android.model.PeerCapabilities
import com.bitchat.android.nostr.NostrBackgroundRuntime
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrFilter
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.nostr.NostrRelayManager
import com.bitchat.android.protocol.KaspaHandoffPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.NostrCarrierPacket
import com.bitchat.android.shell.ChatPaymentController
import com.google.gson.GsonBuilder
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Policy engine for gateway mode ("Help nearby phones without internet").
 *
 * When enabled (default ON) and relays are reachable, verified nearby/announced peers without
 * internet can deposit signed Nostr events (uplink), receive per-event relay acknowledgements,
 * and stay connected while keys stay strictly on the originating device. Disabling gateway mode
 * clears only third-party queued items and never touches the user's own outbox, posts, DMs, or wallet.
 */
class GatewayService internal constructor(
    @Volatile private var storage: GatewayUplinkStorage = InMemoryGatewayUplinkStorage(),
    internal var clockMs: () -> Long = System::currentTimeMillis
) {
    object Limits {
        const val MAX_QUEUED_UPLINKS = 20
        const val MAX_QUEUED_UPLINKS_PER_DEPOSITOR = 5
        const val UPLINK_EVENTS_PER_MIN_PER_DEPOSITOR = 10
        const val MAX_QUEUED_KASPA_TOTAL = 20
        const val MAX_QUEUED_KASPA_PER_DEPOSITOR = 5
        const val MAX_CONCURRENT_KASPA_SUBMITS = 4
        const val KASPA_HANDOFFS_PER_MIN_PER_DEPOSITOR = 10
        const val MAX_KASPA_RAW_TX_BYTES = KaspaHandoffPacket.MAX_RAW_TX_BYTES
        const val MAX_KASPA_OUTPUTS = 16
        const val MAX_EVENT_AGE_SECONDS = 7L * 24L * 3600L
        const val MAX_FUTURE_SKEW_SECONDS = 300L
        const val MAX_EVENT_JSON_BYTES = NostrCarrierPacket.MAX_EVENT_JSON_BYTES
        const val MAX_TRACKED_EVENT_IDS = 512
        const val MIN_ACCEPTED_RELAYS = 1
        const val SENDER_RETRY_COOLDOWN_MS = 30_000L
        const val GATEWAY_OFFLINE_COOLDOWN_MS = 60_000L
        const val KASPA_TX_HANDOFF_COOLDOWN_MS = 5 * 60_000L
        const val MAX_DISTINCT_KASPA_GATEWAYS_PER_TX = 2
        const val MAX_WITNESS_OUTPUTS_PER_HANDOFF = 2
        const val GATEWAY_WITNESS_RETRY_DELAY_MS = 1_500L
        const val GATEWAY_WITNESS_TOTAL_TIMEOUT_MS = 7_500L
        const val GATEWAY_WITNESS_MAX_RETRIES = 2
        const val SWEEP_INTERVAL_MS = 15_000L
    }

    private data class QueuedKaspaSubmit(
        val depositorPeerId: String,
        val txId: String,
        val tx: RawTransaction
    )

    private data class CachedKaspaResult(
        val accepted: Boolean,
        val detail: String?,
        val witnessReceiptsJson: String? = null
    )

    internal data class WitnessTargetOutput(
        val address: String,
        val amountSompi: Long
    )

    data class VerifiedNearbyAccountPeer(
        val peerId: String,
        val nostrPubkeyHex: String
    )

    data class OutboxCandidate(
        val event: NostrEvent,
        val heldConflict: Boolean = false,
        val viaGatewayPeerId: String? = null
    )

    data class KaspaHandoffCandidate(
        val txId: String,
        val rawTxJson: String
    )

    companion object {
        private const val TAG = "GatewayService"
        private const val DOWNLINK_RELAY_OWNER = "gateway-downlink"

        val ALLOWED_UPLINK_KINDS: Set<Int> = setOf(
            NostrKind.METADATA,
            NostrKind.TEXT_NOTE,
            NostrKind.CONTACTS,
            NostrKind.DELETION,
            NostrKind.REPOST,
            NostrKind.REACTION,
            NostrKind.GIFT_WRAP,
            NostrKind.KASPA_TIP_RECEIPT,
            NostrKind.RELAY_LIST
        )

        private val HEX64 = Regex("^[0-9a-f]{64}$")
        private val HEX128 = Regex("^[0-9a-f]{128}$")
        private val HEX_EVEN = Regex("^[0-9a-f]+$")
        private val kaspaGson = GsonBuilder().create()

        @JvmStatic
        val shared = GatewayService()

        /** True only when a peer is verified nearby, bound to a Nostr account (`0xE2`), and advertises `ACCOUNT_GATEWAY`. */
        fun isEligibleGatewayPeer(
            capabilities: PeerCapabilities?,
            boundNostrPubkeyHex: String?,
            isVerifiedNearby: Boolean
        ): Boolean =
            isVerifiedNearby &&
                !boundNostrPubkeyHex.isNullOrBlank() &&
                capabilities?.contains(PeerCapabilities.ACCOUNT_GATEWAY) == true

        /**
         * Extracts up to [maxDistinctOutputs] distinct v0 P2PK mainnet output targets from [tx]
         * in output order, summing repeated outputs to the same address. Covers 1-output sweeps
         * and 2-output payment+change transactions cleanly while bounding witness lookups.
         */
        internal fun extractWitnessTargetOutputs(
            tx: RawTransaction,
            maxDistinctOutputs: Int = Limits.MAX_WITNESS_OUTPUTS_PER_HANDOFF
        ): List<WitnessTargetOutput> {
            if (maxDistinctOutputs <= 0) return emptyList()
            val sumsByAddress = LinkedHashMap<String, Long>()
            val overflowedAddresses = HashSet<String>()
            for (out in tx.outputs) {
                if (out.amount <= 0L) continue
                if (out.scriptPublicKey.version != 0) continue
                val spkHex = out.scriptPublicKey.scriptPublicKey.trim().lowercase()
                val addr = KaspaAddress.addressFromScriptPublicKey(spkHex)?.lowercase() ?: continue
                if (addr in overflowedAddresses) continue
                val existing = sumsByAddress[addr]
                if (existing == null) {
                    if (sumsByAddress.size >= maxDistinctOutputs) continue
                    if (out.amount > KaspaUnit.MAX_TYPED_SOMPI) {
                        overflowedAddresses.add(addr)
                        continue
                    }
                    sumsByAddress[addr] = out.amount
                } else {
                    val next = try {
                        Math.addExact(existing, out.amount)
                    } catch (_: ArithmeticException) {
                        -1L
                    }
                    if (next !in 1L..KaspaUnit.MAX_TYPED_SOMPI) {
                        sumsByAddress.remove(addr)
                        overflowedAddresses.add(addr)
                    } else {
                        sumsByAddress[addr] = next
                    }
                }
            }
            return sumsByAddress.entries.map { (addr, amount) -> WitnessTargetOutput(addr, amount) }
        }

        /**
         * Fetches and locally BIP-340 verifies witness receipt quorums in parallel for the
         * v0 P2PK mainnet outputs of a gateway-submitted transaction under one bounded timeout.
         * Never throws on witness timeout/error; returns whatever outputs succeeded cleanly.
         */
        internal suspend fun fetchWitnessReceiptsForHandoffTx(
            txId: String,
            tx: RawTransaction,
            client: KaspaWitnessClient,
            policy: KaspaWitnessPolicy = KaspaWitnessPolicy.DEFAULT,
            retryDelayMs: Long = Limits.GATEWAY_WITNESS_RETRY_DELAY_MS,
            totalTimeoutMs: Long = Limits.GATEWAY_WITNESS_TOTAL_TIMEOUT_MS,
            maxRetries: Int = Limits.GATEWAY_WITNESS_MAX_RETRIES,
            delayFn: (suspend (Long) -> Unit)? = null
        ): List<KaspaWitnessReceipt> {
            val normTx = txId.trim().lowercase()
            if (!KaspaWitnessReceiptCodec.isLowerHex64(normTx)) return emptyList()
            val targets = extractWitnessTargetOutputs(tx)
            if (targets.isEmpty()) return emptyList()

            val perTargetResults = AtomicReferenceArray<List<KaspaWitnessReceipt>?>(targets.size)
            withTimeoutOrNull(totalTimeoutMs) {
                coroutineScope {
                    targets.forEachIndexed { idx, target ->
                        launch {
                            val fetched = try {
                                KaspaWitnessFetcher.fetchVerifiedQuorum(
                                    txId = normTx,
                                    address = target.address,
                                    expectedAmountSompi = target.amountSompi,
                                    client = client,
                                    policy = policy,
                                    retryDelayMs = retryDelayMs,
                                    totalTimeoutMs = totalTimeoutMs,
                                    maxRetries = maxRetries,
                                    delayFn = delayFn
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Exception) {
                                emptyList()
                            }
                            if (fetched.isNotEmpty()) {
                                perTargetResults.set(idx, fetched)
                            }
                        }
                    }
                }
            }

            val combined = ArrayList<KaspaWitnessReceipt>()
            val seenKeys = HashSet<String>()
            for (idx in 0 until targets.size) {
                val list = perTargetResults.get(idx) ?: continue
                for (receipt in list) {
                    val dedupKey = "${receipt.address}:${receipt.witnessPubkey}"
                    if (seenKeys.add(dedupKey)) {
                        combined.add(receipt)
                    }
                }
            }
            return combined
        }

        /**
         * Encodes verified witness receipts to JSON bounded by [KaspaHandoffPacket.MAX_WITNESS_RECEIPTS_BYTES],
         * preserving leading output receipts (recipient output first) if multi-output receipts exceed the cap.
         */
        internal fun encodeBoundedWitnessReceipts(receipts: List<KaspaWitnessReceipt>): String? {
            if (receipts.isEmpty()) return null
            val valid = receipts
                .filter { KaspaWitnessReceiptCodec.isStructurallyValid(it) }
                .take(KaspaWitnessReceiptCodec.MAX_RECEIPTS_PER_PAYMENT)
            if (valid.isEmpty()) return null
            val full = KaspaWitnessReceiptCodec.encodeReceiptsTagJson(valid)
            if (full != null && full.toByteArray(Charsets.UTF_8).size <= KaspaHandoffPacket.MAX_WITNESS_RECEIPTS_BYTES) {
                return full
            }
            val fitted = ArrayList<KaspaWitnessReceipt>(valid.size)
            var lastEncoded: String? = null
            for (receipt in valid) {
                fitted.add(receipt)
                val candidate = KaspaWitnessReceiptCodec.encodeReceiptsTagJson(fitted)
                if (candidate != null &&
                    candidate.toByteArray(Charsets.UTF_8).size <= KaspaHandoffPacket.MAX_WITNESS_RECEIPTS_BYTES
                ) {
                    lastEncoded = candidate
                } else {
                    fitted.removeAt(fitted.lastIndex)
                    break
                }
            }
            return lastEncoded
        }
    }

    @Volatile
    var isEnabled: Boolean = true
        private set

    // Injectable hooks for deterministic JVM tests and transport integration.
    var signatureVerifier: (NostrEvent) -> Boolean = { it.isValidSignature() }
    var isPeerVerified: (String) -> Boolean = { false }
    var isPeerVerifiedNearby: (String) -> Boolean = { false }
    var boundNostrPubkeyHex: (String) -> String? = { null }
    var availableGatewayPeers: () -> List<String> = { emptyList() }
    var relaysConnected: () -> Boolean = { false }
    var sendCarrierToPeer: (peerID: String, payload: ByteArray, allowMeshFallback: Boolean) -> Boolean =
        { _, _, _ -> false }
    var publishToRelays: (event: NostrEvent) -> List<String> = { emptyList() }
    var pendingOutboxEvents: () -> List<OutboxCandidate> = { emptyList() }
    var markOutboxSentViaGateway: (eventId: String, gatewayPeerId: String) -> Unit = { _, _ -> }
    var onUplinkAckReceived: (peerId: String, eventId: String, accepted: Boolean, detail: String?) -> Unit =
        { _, _, _, _ -> }
    var onAcceptedAccountUplink: (event: NostrEvent) -> Unit = {}
    @Volatile
    var onGatewayAdvertisingStateChanged: (() -> Unit)? = null
    var kaspaOnline: () -> Boolean = { relaysConnected() }
    var canSendKaspaToPeer: (peerID: String) -> Boolean = { true }
    var sendKaspaPacketToPeer: (peerID: String, type: MessageType, payload: ByteArray) -> Boolean =
        { _, _, _ -> false }
    var pendingKaspaPayments: () -> List<KaspaHandoffCandidate> = { emptyList() }
    var markKaspaPaymentHandedOff: (txId: String, atMs: Long) -> Boolean = { _, _ -> false }
    var submitKaspaTransaction: suspend (RawTransaction) -> PostTransactionResponse =
        { throw java.net.UnknownHostException("Kaspa client unavailable") }
    var triggerKaspaEarlyPoll: (txId: String) -> Unit = {}
    var onKaspaHandoffResult: (peerId: String, txId: String, accepted: Boolean, detail: String?) -> Unit =
        { _, _, _, _ -> }
    var fetchKaspaWitnessReceipts: suspend (txId: String, tx: RawTransaction) -> List<KaspaWitnessReceipt> =
        { _, _ -> emptyList() }
    var onKaspaHandoffWitnessReceipts: (peerId: String, txId: String, receipts: List<KaspaWitnessReceipt>) -> Unit =
        { _, _, _ -> }
    var onVerifiedNearbyPeerReady: (peerID: String) -> Unit = {}
    var onGatewayKaspaTxAccepted: (txId: String, tx: RawTransaction) -> Unit = { _, _ -> }

    private val lock = Any()
    private var handoffGeneration: Long = 0L
    private val meshBroadcastEventIDs = BoundedIDSet(Limits.MAX_TRACKED_EVENT_IDS)
    private val publishedEventIDs = BoundedIDSet(Limits.MAX_TRACKED_EVENT_IDS)
    private val ackSentEventIDs = BoundedIDSet(Limits.MAX_TRACKED_EVENT_IDS)
    private val processedKaspaTxIds = BoundedIDSet(Limits.MAX_TRACKED_EVENT_IDS)
    private val processedKaspaResults = LinkedHashMap<String, CachedKaspaResult>()
    private val inFlightKaspaTxIds = HashSet<String>()
    private val kaspaSubmitSemaphore = Semaphore(Limits.MAX_CONCURRENT_KASPA_SUBMITS)
    private val kaspaWitnessSemaphore = Semaphore(Limits.MAX_CONCURRENT_KASPA_SUBMITS)
    private val uplinkDepositTimes = HashMap<String, MutableList<Long>>()
    private val kaspaDepositTimes = HashMap<String, MutableList<Long>>()
    private val kaspaResultReceiptTimes = HashMap<String, MutableList<Long>>()
    private val pendingAckDepositors = ConcurrentHashMap<String, String>()
    private val pendingTargetRelayCounts = ConcurrentHashMap<String, Int>()
    private val pendingRejectedRelays = ConcurrentHashMap<String, MutableSet<String>>()
    private val senderAttemptCooldowns = ConcurrentHashMap<String, Long>()
    private val kaspaAttemptCooldowns = ConcurrentHashMap<String, Long>()
    private val kaspaTxLastHandoffMs = ConcurrentHashMap<String, Long>()
    private val kaspaTxLastGateway = ConcurrentHashMap<String, String>()
    private val kaspaTxLastHandoffAcked = LinkedHashMap<String, Boolean>()
    private val pendingKaspaJobs = ConcurrentHashMap<String, Job>()
    private val depositorKaspaQueues = HashMap<String, ArrayDeque<QueuedKaspaSubmit>>()
    private val depositorKaspaWorkers = HashMap<String, Job>()
    private val lastGatewayAckMs = ConcurrentHashMap<String, Long>()
    private val unackedGatewaySinceMs = ConcurrentHashMap<String, Long>()
    private val offlineGatewayCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val activeDmSubId = AtomicReference<String?>(null)
    @Volatile private var wasAnyRelayConnected = false

    private val downlink = GatewayDownlinkController(
        clockMs = { clockMs() },
        signatureVerifier = { signatureVerifier },
        isEnabled = { isEnabled },
        relaysConnected = { relaysConnected() },
        isPeerVerifiedNearby = { isPeerVerifiedNearby },
        selectGatewayPeer = { preferred -> selectGatewayPeer(preferred) },
        sendCarrierToPeer = { sendCarrierToPeer },
        recordLoopPreventionSeen = { id -> recordDownlinkEventSeen(id) },
        wasPublishedByThisGateway = { id -> synchronized(lock) { publishedEventIDs.contains(id) } },
        onGatewayAttempted = { peerId -> recordGatewaySend(peerId) },
        onGatewayResponded = { peerId -> recordGatewayResponse(peerId) }
    )

    var verifiedNearbyAccountPeers: () -> List<VerifiedNearbyAccountPeer>
        get() = {
            downlink.verifiedNearbyAccountPeers().map {
                VerifiedNearbyAccountPeer(it.peerId, it.nostrPubkeyHex)
            }
        }
        set(value) {
            downlink.verifiedNearbyAccountPeers = {
                value().map { GatewayDownlinkController.VerifiedNearbyAccountPeer(it.peerId, it.nostrPubkeyHex) }
            }
        }

    var localNostrPubkeyHex: () -> String?
        get() = downlink.localNostrPubkeyHex
        set(value) { downlink.localNostrPubkeyHex = value }

    var feedFollowAuthors: () -> List<String>
        get() = downlink.feedFollowAuthors
        set(value) { downlink.feedFollowAuthors = value }

    var feedNewestPostSeconds: () -> Long
        get() = downlink.feedNewestPostSeconds
        set(value) { downlink.feedNewestPostSeconds = value }

    var subscribeGiftWrapsForPubkeys: (pubkeys: List<String>, sinceSeconds: Long, onEvent: (NostrEvent) -> Unit) -> Unit
        get() = downlink.subscribeGiftWrapsForPubkeys
        set(value) { downlink.subscribeGiftWrapsForPubkeys = value }

    var unsubscribeGiftWraps: () -> Unit
        get() = downlink.unsubscribeGiftWraps
        set(value) { downlink.unsubscribeGiftWraps = value }

    var fetchFeedForPull: (
        authors: List<String>,
        sinceSeconds: Long,
        limit: Int,
        onResult: (List<NostrEvent>) -> Unit
    ) -> Unit
        get() = downlink.fetchFeedForPull
        set(value) { downlink.fetchFeedForPull = value }

    var deliverDownlinkDm: (NostrEvent) -> Boolean
        get() = downlink.deliverDownlinkDm
        set(value) { downlink.deliverDownlinkDm = value }

    var deliverDownlinkFeedEvent: (NostrEvent) -> Boolean
        get() = downlink.deliverDownlinkFeedEvent
        set(value) { downlink.deliverDownlinkFeedEvent = value }

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> }
    )
    private val attached = AtomicBoolean(false)
    private val okListenerInstalled = AtomicBoolean(false)
    private val relayObserverInstalled = AtomicBoolean(false)
    private var sweepJob: Job? = null

    @Volatile
    private var appContext: Context? = null

    fun attach(context: Context) {
        val app = context.applicationContext
        appContext = app
        GatewayPreferences.init(app)
        synchronized(lock) {
            storage = GatewayDatabase.getInstance(app)
        }
        setEnabled(GatewayPreferences.isEnabled)

        pendingOutboxEvents = {
            try {
                FeedDatabase.getInstance(app).getPendingPublishes().map {
                    OutboxCandidate(
                        event = it.event,
                        heldConflict = it.heldConflict,
                        viaGatewayPeerId = it.viaGatewayPeerId
                    )
                }
            } catch (_: Exception) {
                emptyList()
            }
        }
        markOutboxSentViaGateway = { eventId, gatewayPeerId ->
            try {
                FeedNetwork.markSentViaGateway(app, eventId, gatewayPeerId)
            } catch (_: Exception) { }
        }
        relaysConnected = {
            !FeedNetwork.offlineForTests &&
                NostrRelayManager.getInstance(app).relays.value.any { it.isConnected }
        }
        kaspaOnline = {
            !FeedNetwork.offlineForTests && KaspaWalletGuard.isDeviceOnline(app)
        }
        LocalGatewayState.isOnlineProvider = {
            kaspaOnline() || relaysConnected()
        }
        pendingKaspaPayments = {
            KaspaWalletRuntime.engine(app)
                .pendingOfflineHandoffs(Limits.MAX_KASPA_RAW_TX_BYTES)
                .map { KaspaHandoffCandidate(it.txId, it.rawTxJson) }
        }
        markKaspaPaymentHandedOff = { txId, atMs ->
            val updated = KaspaWalletRuntime.engine(app).markPaymentHandedOff(txId, atMs)
            updated != null && updated.status == PaymentStatus.SIGNED_OFFLINE && updated.handedOffAtMs != null
        }
        val kaspaClient = OkHttpKaspaApiClient()
        submitKaspaTransaction = { rawTx -> kaspaClient.postTransaction(rawTx) }
        val witnessClient = OkHttpKaspaWitnessClient()
        fetchKaspaWitnessReceipts = { txId, tx ->
            fetchWitnessReceiptsForHandoffTx(
                txId = txId,
                tx = tx,
                client = witnessClient,
                policy = KaspaWitnessPolicy.DEFAULT
            )
        }
        onKaspaHandoffWitnessReceipts = { _, txId, receipts ->
            scope.launch {
                runCatching {
                    val eng = KaspaWalletRuntime.engine(app)
                    if (eng.verifyAndRecordRelayReceipts(txId, receipts)) {
                        val record = eng.state.value.payments.firstOrNull {
                            it.txId.equals(txId, ignoreCase = true)
                        } ?: KaspaDatabase.getInstance(app).getPaymentByTxId(txId)
                        if (record != null) {
                            ChatPaymentController.onOutgoingRelayWitnessVerified(
                                context = app,
                                record = record,
                                receipts = receipts
                            )
                        }
                    }
                }
            }
        }
        onVerifiedNearbyPeerReady = { peerID ->
            val peerPubkey = boundNostrPubkeyHex(peerID)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?: verifiedNearbyAccountPeers()
                    .firstOrNull { it.peerId == peerID }
                    ?.nostrPubkeyHex
                    ?.trim()
                    ?.lowercase()
                    ?.takeIf { it.isNotEmpty() }
            if (peerPubkey != null) {
                runCatching { ChatPaymentController.onVerifiedNearbyPeerConnected(app, peerPubkey) }
            }
        }
        triggerKaspaEarlyPoll = { txId -> KaspaWalletRuntime.triggerEarlyPollIfOnline(app, txId) }
        onGatewayKaspaTxAccepted = { txId, tx ->
            runCatching { ChatPaymentController.onGatewayKaspaTxAccepted(app, txId) }
            runCatching {
                val ownAddr = KaspaWalletRuntime.engine(app).state.value.address
                    ?: FeedAccount.walletAddress(app)
                val ownScriptHex = ownAddr?.let {
                    runCatching { KaspaAddress.getScriptPublicKey(it) }.getOrNull()
                }
                val paysUs = ownScriptHex != null && tx.outputs.any { out ->
                    out.scriptPublicKey.version == 0 &&
                        out.scriptPublicKey.scriptPublicKey.equals(ownScriptHex, ignoreCase = true)
                }
                if (paysUs) {
                    KaspaWalletRuntime.triggerEarlyPollIfOnline(app, txId = null)
                    val acceptGen = synchronized(lock) { handoffGeneration }
                    scope.launch {
                        delay(5_500L)
                        if (synchronized(lock) { handoffGeneration } == acceptGen) {
                            runCatching { KaspaWalletRuntime.triggerEarlyPollIfOnline(app, txId = null) }
                        }
                    }
                }
            }
        }
        publishToRelays = { ev ->
            val targets = FeedNetwork.publishRelaysForAuthor(app, ev.pubkey, ev.kind)
            if (!FeedNetwork.offlineForTests && targets.isNotEmpty()) {
                val manager = NostrRelayManager.getInstance(app)
                manager.connect()
                manager.connectToRelays(targets)
                manager.sendEvent(ev, targets)
            }
            targets
        }
        localNostrPubkeyHex = {
            if (!FeedAccount.state.value.loaded) {
                runCatching { FeedAccount.ensureInit(app) }
            }
            FeedAccount.state.value.publicKeyHex?.lowercase()
        }
        feedFollowAuthors = {
            val follows = FeedNetwork.follows.value
            if (follows.isEmpty()) {
                FeedNetwork.STARTER_FOLLOWS
            } else {
                val nearbyFollowed = try {
                    verifiedNearbyAccountPeers()
                        .map { it.nostrPubkeyHex.trim().lowercase() }
                        .filter { it in follows }
                        .distinct()
                } catch (_: Exception) {
                    emptyList()
                }
                (nearbyFollowed + follows).distinct()
            }
        }
        feedNewestPostSeconds = { FeedNetwork.feedPullSinceTimestamp(app) }
        onAcceptedAccountUplink = { ev ->
            if (ev.kind == NostrKind.TEXT_NOTE) {
                try { FeedNetwork.ingestNearbyPost(app, ev) } catch (_: Exception) { }
            }
        }
        subscribeGiftWrapsForPubkeys = { pubkeys, sinceSec, onEvent ->
            if (!FeedNetwork.offlineForTests) {
                val manager = NostrRelayManager.getInstance(app)
                activeDmSubId.getAndSet(null)?.let { old ->
                    try { manager.unsubscribe(old) } catch (_: Exception) { }
                }
                val targets = FeedNetwork.relays
                manager.connect()
                manager.connectToRelays(targets)
                val subId = manager.subscribe(
                    filter = NostrFilter(
                        kinds = listOf(NostrKind.GIFT_WRAP),
                        since = sinceSec.toInt(),
                        tagFilters = mapOf("p" to pubkeys),
                        limit = 100
                    ),
                    handler = onEvent,
                    targetRelayUrls = targets,
                    owner = DOWNLINK_RELAY_OWNER,
                    observeOnly = true
                )
                activeDmSubId.set(subId)
            }
        }
        unsubscribeGiftWraps = {
            activeDmSubId.getAndSet(null)?.let { old ->
                try { NostrRelayManager.getInstance(app).unsubscribe(old) } catch (_: Exception) { }
            }
        }
        fetchFeedForPull = { authors, sinceSec, limit, onResult ->
            FeedNetwork.queryRelaysForGatewayPull(app, authors, sinceSec, limit, onResult)
        }
        deliverDownlinkDm = { ev ->
            val application = app as? Application
            if (application != null) {
                NostrBackgroundRuntime.onGatewayAccountDm(application, ev)
            } else {
                false
            }
        }
        deliverDownlinkFeedEvent = { ev ->
            FeedNetwork.ingestGatewayEvent(app, ev)
        }

        val relayManager = NostrRelayManager.getInstance(app)
        if (okListenerInstalled.compareAndSet(false, true)) {
            relayManager.addOkListener { relayUrl, eventId, accepted, message ->
                reportRelayOk(eventId, relayUrl, accepted, message)
            }
        }
        if (relayObserverInstalled.compareAndSet(false, true)) {
            scope.launch {
                var advertisingNotifyJob: Job? = null
                relayManager.relays.collect { statuses ->
                    val connected = statuses.any { it.isConnected }
                    val wasConnectedBefore = wasAnyRelayConnected
                    wasAnyRelayConnected = connected
                    if (connected != wasConnectedBefore && isEnabled) {
                        advertisingNotifyJob?.cancel()
                        advertisingNotifyJob = scope.launch {
                            delay(1_500L)
                            if (isEnabled) {
                                runCatching { onGatewayAdvertisingStateChanged?.invoke() }
                            }
                        }
                    }
                    if (connected) {
                        downlink.onRelaysConnected()
                        flushQueuedUplinks()
                        downlink.syncVerifiedNearbyDms(forceResubscribe = !wasConnectedBefore)
                    } else if (wasConnectedBefore) {
                        downlink.syncVerifiedNearbyDms()
                    }
                }
            }
        }
        if (attached.compareAndSet(false, true)) {
            sweepJob = scope.launch {
                while (isActive) {
                    delay(Limits.SWEEP_INTERVAL_MS)
                    try {
                        if (isEnabled && relaysConnected()) {
                            flushQueuedUplinks()
                            downlink.syncVerifiedNearbyDms()
                        } else if (!relaysConnected()) {
                            uplinkPendingOutbox()
                            downlink.requestDmDownlinkIfOffline()
                            downlink.requestFeedRefreshViaMesh(
                                minIntervalMs = GatewayDownlinkController.Limits.FEED_PULL_SWEEP_INTERVAL_MS
                            )
                        }
                        if (!kaspaOnline()) {
                            handoffPendingKaspaPayments()
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        Log.w(TAG, "Gateway sweep pass failed: ${e.message}")
                    }
                }
            }
        }
    }

    fun attachMeshTransport(
        verified: (String) -> Boolean,
        verifiedNearby: (String) -> Boolean,
        boundPubkeyHex: (String) -> String?,
        gatewayPeers: () -> List<String>,
        sendToPeer: (peerID: String, payload: ByteArray, allowMeshFallback: Boolean) -> Boolean,
        nearbyAccountPeers: () -> List<VerifiedNearbyAccountPeer> = { emptyList() },
        sendKaspaToPeer: (peerID: String, type: MessageType, payload: ByteArray) -> Boolean = { _, _, _ -> false },
        canSendKaspaToPeer: (peerID: String) -> Boolean = { true }
    ) {
        isPeerVerified = verified
        isPeerVerifiedNearby = verifiedNearby
        boundNostrPubkeyHex = boundPubkeyHex
        availableGatewayPeers = gatewayPeers
        sendCarrierToPeer = sendToPeer
        verifiedNearbyAccountPeers = nearbyAccountPeers
        sendKaspaPacketToPeer = sendKaspaToPeer
        this.canSendKaspaToPeer = canSendKaspaToPeer
    }

    private fun clearKaspaQueuesLocked(): List<Job> {
        inFlightKaspaTxIds.clear()
        depositorKaspaQueues.clear()
        val jobs = depositorKaspaWorkers.values.toList()
        depositorKaspaWorkers.clear()
        pendingKaspaJobs.clear()
        return jobs
    }

    fun setEnabled(enabled: Boolean) {
        val kaspaJobsToCancel: List<Job>
        synchronized(lock) {
            if (isEnabled == enabled) return
            isEnabled = enabled
            kaspaJobsToCancel = if (!enabled) {
                handoffGeneration++
                storage.clearAll()
                uplinkDepositTimes.clear()
                kaspaDepositTimes.clear()
                kaspaResultReceiptTimes.clear()
                pendingAckDepositors.clear()
                pendingTargetRelayCounts.clear()
                pendingRejectedRelays.clear()
                clearKaspaQueuesLocked()
            } else {
                emptyList()
            }
        }
        if (!enabled) {
            kaspaJobsToCancel.forEach { it.cancel() }
            downlink.resetServerState()
        } else {
            scope.launch { downlink.syncVerifiedNearbyDms(forceResubscribe = true) }
        }
        Log.i(TAG, "Gateway mode ${if (enabled) "enabled" else "disabled"}")
    }

    fun wipeForPanic(context: Context? = appContext, resetPreferences: Boolean = true) {
        val kaspaJobsToCancel: List<Job>
        val needDatabaseClear: Boolean
        synchronized(lock) {
            handoffGeneration++
            storage.clearAll()
            storage.clearKaspaHandoffGateways()
            needDatabaseClear = context != null && storage !is GatewayDatabase
            meshBroadcastEventIDs.clear()
            publishedEventIDs.clear()
            ackSentEventIDs.clear()
            processedKaspaTxIds.clear()
            processedKaspaResults.clear()
            kaspaJobsToCancel = clearKaspaQueuesLocked()
            uplinkDepositTimes.clear()
            kaspaDepositTimes.clear()
            kaspaResultReceiptTimes.clear()
            pendingAckDepositors.clear()
            pendingTargetRelayCounts.clear()
            pendingRejectedRelays.clear()
            senderAttemptCooldowns.clear()
            kaspaAttemptCooldowns.clear()
            kaspaTxLastHandoffMs.clear()
            kaspaTxLastGateway.clear()
            kaspaTxLastHandoffAcked.clear()
            lastGatewayAckMs.clear()
            unackedGatewaySinceMs.clear()
            offlineGatewayCooldownUntilMs.clear()
        }
        if (needDatabaseClear && context != null) {
            try {
                val db = GatewayDatabase.getInstance(context.applicationContext)
                db.clearAll()
                db.clearKaspaHandoffGateways()
            } catch (_: Exception) { }
        }
        kaspaJobsToCancel.forEach { it.cancel() }
        try { downlink.resetAllForPanic() } catch (_: Exception) { }
        if (resetPreferences) {
            context?.let {
                try { GatewayPreferences.resetForPanic(it) } catch (_: Exception) { }
            }
        }
    }

    fun onOutboxUpdated() {
        if (!relaysConnected()) {
            scope.launch { uplinkPendingOutbox() }
        }
    }

    fun onKaspaOfflineQueueUpdated() {
        if (!kaspaOnline()) {
            scope.launch { handoffPendingKaspaPayments() }
        }
    }

    fun onVerifiedNearbyPeerConnected(peerID: String) {
        if (!relaysConnected()) {
            scope.launch {
                uplinkPendingOutbox(preferredGatewayPeerId = peerID)
                downlink.requestDmDownlinkIfOffline(preferredGatewayPeerId = peerID)
                downlink.requestFeedRefreshViaMesh(preferredGatewayPeerId = peerID)
            }
        }
        if (!kaspaOnline()) {
            scope.launch {
                handoffPendingKaspaPayments(preferredGatewayPeerId = peerID)
            }
        }
        scope.launch {
            downlink.syncVerifiedNearbyDms()
            runCatching { onVerifiedNearbyPeerReady(peerID) }
        }
    }

    fun onVerifiedNearbyStateChanged() {
        scope.launch {
            downlink.syncVerifiedNearbyDms()
            val nearbyPeers = runCatching { verifiedNearbyAccountPeers() }.getOrDefault(emptyList())
            for (peer in nearbyPeers) {
                runCatching { onVerifiedNearbyPeerReady(peer.peerId) }
            }
        }
    }

    fun syncVerifiedNearbyDms(forceResubscribe: Boolean = false) =
        downlink.syncVerifiedNearbyDms(forceResubscribe)

    fun requestDmDownlinkIfOffline(preferredGatewayPeerId: String? = null): Boolean =
        downlink.requestDmDownlinkIfOffline(preferredGatewayPeerId)

    fun onGatewayGiftWrapEvent(event: NostrEvent): Boolean =
        downlink.onGatewayGiftWrapEvent(event)

    fun requestFeedRefreshViaMesh(preferredGatewayPeerId: String? = null): Boolean =
        downlink.requestFeedRefreshViaMesh(preferredGatewayPeerId)

    /**
     * Entry point for incoming single-hop Kaspa handoff (`0xB6`) and result (`0xB7`) packets.
     * Fails closed on disabled gateway, non-verified peer, invalid hash, missing signatures, or oversize payload.
     */
    fun handleKaspaHandoff(
        type: MessageType,
        payload: ByteArray,
        fromPeerID: String,
        directedToUs: Boolean
    ): Boolean {
        if (!directedToUs) return false
        return when (type) {
            MessageType.KASPA_PAYMENT_HANDOFF -> handleIncomingKaspaHandoff(payload, fromPeerID)
            MessageType.KASPA_PAYMENT_RESULT -> handleIncomingKaspaResult(payload, fromPeerID)
            else -> false
        }
    }

    private fun handleIncomingKaspaHandoff(payload: ByteArray, depositorPeerId: String): Boolean {
        if (!isEnabled || !isPeerVerifiedNearby(depositorPeerId)) return false
        val pkt = KaspaHandoffPacket.decodeHandoff(payload) ?: return false
        val txId = pkt.normTxId

        var cachedResultToResend: CachedKaspaResult? = null
        var alreadyHandled = false
        val allowed = synchronized(lock) {
            if (!isEnabled) return false
            if (txId in inFlightKaspaTxIds) {
                alreadyHandled = true
                return@synchronized true
            }
            if (processedKaspaTxIds.contains(txId)) {
                alreadyHandled = true
                if (allowSlidingWindowDeposit(
                        kaspaDepositTimes,
                        depositorPeerId,
                        Limits.KASPA_HANDOFFS_PER_MIN_PER_DEPOSITOR
                    )
                ) {
                    cachedResultToResend = processedKaspaResults[txId]
                }
                return@synchronized true
            }
            allowSlidingWindowDeposit(
                kaspaDepositTimes,
                depositorPeerId,
                Limits.KASPA_HANDOFFS_PER_MIN_PER_DEPOSITOR
            )
        }
        if (alreadyHandled) {
            cachedResultToResend?.let { cached ->
                sendKaspaResult(
                    depositorPeerId = depositorPeerId,
                    txId = txId,
                    accepted = cached.accepted,
                    detail = cached.detail,
                    witnessReceiptsJson = cached.witnessReceiptsJson
                )
            }
            return true
        }
        if (!allowed) {
            Log.d(TAG, "Rate-limited Kaspa handoff from ${depositorPeerId.take(8)}")
            return false
        }

        // decodeHandoff already validated strict UTF-8 for pkt.rawTxJson.
        val rawJson = String(pkt.rawTxJson, Charsets.UTF_8)
        val parsedTx = parseAndValidateKaspaTx(rawJson, txId) ?: return false
        val online = kaspaOnline()

        var secondPassCachedResult: CachedKaspaResult? = null
        var secondPassHandled = false
        val queuedOrOffline = synchronized(lock) {
            if (!isEnabled) return false
            if (txId in inFlightKaspaTxIds) {
                secondPassHandled = true
                return@synchronized true
            }
            if (processedKaspaTxIds.contains(txId)) {
                secondPassHandled = true
                secondPassCachedResult = processedKaspaResults[txId]
                return@synchronized true
            }
            if (online) {
                val perDepositor = depositorKaspaQueues[depositorPeerId]?.size ?: 0
                val totalQueued = depositorKaspaQueues.values.sumOf { it.size }
                if (perDepositor >= Limits.MAX_QUEUED_KASPA_PER_DEPOSITOR ||
                    totalQueued >= Limits.MAX_QUEUED_KASPA_TOTAL
                ) {
                    Log.d(
                        TAG,
                        "Kaspa handoff queue full (depositor=$perDepositor, total=$totalQueued)"
                    )
                    return false
                }
                inFlightKaspaTxIds.add(txId)
                depositorKaspaQueues.getOrPut(depositorPeerId) { ArrayDeque() }
                    .addLast(QueuedKaspaSubmit(depositorPeerId, txId, parsedTx))
                startOrEnsureDepositorKaspaWorkerLocked(depositorPeerId)
            }
            true
        }
        if (!queuedOrOffline) return false
        if (secondPassHandled) {
            secondPassCachedResult?.let { cached ->
                sendKaspaResult(
                    depositorPeerId = depositorPeerId,
                    txId = txId,
                    accepted = cached.accepted,
                    detail = cached.detail,
                    witnessReceiptsJson = cached.witnessReceiptsJson
                )
            }
            return true
        }

        if (!online) {
            sendKaspaResult(depositorPeerId, txId, accepted = false, detail = "gateway offline")
            return true
        }

        return true
    }

    private fun startOrEnsureDepositorKaspaWorkerLocked(depositorPeerId: String) {
        val existing = depositorKaspaWorkers[depositorPeerId]
        if (existing != null && existing.isActive) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                processDepositorKaspaQueue(depositorPeerId)
            } finally {
                val selfJob = coroutineContext[Job]
                synchronized(lock) {
                    if (depositorKaspaWorkers[depositorPeerId] === selfJob) {
                        depositorKaspaWorkers.remove(depositorPeerId)
                    }
                    if (selfJob != null) {
                        pendingKaspaJobs.remove(depositorPeerId, selfJob)
                    }
                    if (depositorKaspaQueues[depositorPeerId].isNullOrEmpty()) {
                        depositorKaspaQueues.remove(depositorPeerId)
                    } else if (isEnabled) {
                        startOrEnsureDepositorKaspaWorkerLocked(depositorPeerId)
                    }
                }
            }
        }
        depositorKaspaWorkers[depositorPeerId] = job
        pendingKaspaJobs[depositorPeerId] = job
        job.start()
    }

    private suspend fun processDepositorKaspaQueue(depositorPeerId: String) {
        while (isEnabled) {
            val next = synchronized(lock) {
                if (!isEnabled) {
                    null
                } else {
                    val q = depositorKaspaQueues[depositorPeerId]
                    if (q.isNullOrEmpty()) null else q.removeFirst()
                }
            } ?: return
            submitKaspaTxAsync(next.depositorPeerId, next.txId, next.tx)
        }
    }

    internal suspend fun awaitPendingKaspaSubmits() {
        while (true) {
            val active = pendingKaspaJobs.values.toList()
            if (active.isEmpty()) break
            active.forEach { it.join() }
        }
    }

    private suspend fun submitKaspaTxAsync(
        depositorPeerId: String,
        txId: String,
        tx: RawTransaction
    ) {
        val startGen = synchronized(lock) { handoffGeneration }
        var accepted = false
        var detail: String? = null
        var recordTerminal = false
        var witnessReceiptsJson: String? = null
        var completedNormally = false
        try {
            try {
                kaspaSubmitSemaphore.withPermit {
                    submitKaspaTransaction(tx)
                }
                accepted = true
                recordTerminal = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (SubmitConfirmation.isOwnDuplicateRejection(e, txId)) {
                    accepted = true
                    detail = "already submitted"
                    recordTerminal = true
                } else if (e is KaspaHttpException && e.code in 400..499) {
                    accepted = false
                    detail = sanitizeKaspaResultDetail(e)
                    // An orphan (or 408/429 timeout/rate-limit) rejection is transient, so allow later retry.
                    recordTerminal = !SubmitConfirmation.isOrphanRejection(e) && e.code != 408 && e.code != 429
                } else {
                    accepted = false
                    detail = sanitizeKaspaResultDetail(e)
                }
            }
            if (accepted && synchronized(lock) { handoffGeneration == startGen }) {
                try {
                    onGatewayKaspaTxAccepted(txId, tx)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Log.w(TAG, "Kaspa post-accept hook threw for $txId: ${e.message}")
                }
                if (isEnabled && synchronized(lock) { handoffGeneration == startGen }) {
                    val fetchedReceipts = try {
                        kaspaWitnessSemaphore.withPermit {
                            fetchKaspaWitnessReceipts(txId, tx)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        Log.w(TAG, "Kaspa witness fetch failed for $txId: ${e.message}")
                        emptyList()
                    }
                    witnessReceiptsJson = encodeBoundedWitnessReceipts(fetchedReceipts)
                }
            }
            completedNormally = true
        } finally {
            synchronized(lock) {
                if (handoffGeneration == startGen) {
                    inFlightKaspaTxIds.remove(txId)
                }
                if (completedNormally && recordTerminal && isEnabled && handoffGeneration == startGen) {
                    processedKaspaTxIds.insert(txId)
                    putBoundedLocked(
                        processedKaspaResults,
                        txId,
                        CachedKaspaResult(
                            accepted = accepted,
                            detail = detail,
                            witnessReceiptsJson = witnessReceiptsJson
                        )
                    )
                }
            }
        }
        if (isEnabled && synchronized(lock) { handoffGeneration == startGen }) {
            sendKaspaResult(
                depositorPeerId = depositorPeerId,
                txId = txId,
                accepted = accepted,
                detail = detail,
                witnessReceiptsJson = witnessReceiptsJson
            )
        }
    }

    private fun sendKaspaResult(
        depositorPeerId: String,
        txId: String,
        accepted: Boolean,
        detail: String?,
        witnessReceiptsJson: String? = null
    ) {
        val safeDetail = detail?.let { truncateUtf8(it, KaspaHandoffPacket.MAX_DETAIL_BYTES) }
        val safeReceipts = if (accepted) {
            witnessReceiptsJson?.takeIf {
                it.isNotBlank() && it.toByteArray(Charsets.UTF_8).size <= KaspaHandoffPacket.MAX_WITNESS_RECEIPTS_BYTES
            }
        } else {
            null
        }
        val bytes = KaspaHandoffPacket.Result(
            txId = txId,
            accepted = accepted,
            detail = safeDetail,
            witnessReceiptsJson = safeReceipts
        ).encode() ?: KaspaHandoffPacket.Result(
            txId = txId,
            accepted = accepted,
            detail = safeDetail
        ).encode() ?: return
        try {
            sendKaspaPacketToPeer(depositorPeerId, MessageType.KASPA_PAYMENT_RESULT, bytes)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, "Kaspa result send threw for $txId: ${e.message}")
        }
    }

    private fun <V> putBoundedLocked(
        map: LinkedHashMap<String, V>,
        key: String,
        value: V,
        maxSize: Int = Limits.MAX_TRACKED_EVENT_IDS
    ) {
        map.remove(key)
        while (map.size >= maxSize) {
            val it = map.entries.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            } else {
                break
            }
        }
        map[key] = value
    }

    private fun handleIncomingKaspaResult(payload: ByteArray, fromPeerID: String): Boolean {
        if (!isPeerVerifiedNearby(fromPeerID)) return false
        val result = KaspaHandoffPacket.decodeResult(payload) ?: return false
        synchronized(lock) {
            val attemptKey = "$fromPeerID:${result.normTxId}"
            if (kaspaAttemptCooldowns.containsKey(attemptKey) &&
                kaspaTxLastGateway[result.normTxId] == fromPeerID &&
                kaspaTxLastHandoffAcked[result.normTxId] != true
            ) {
                putBoundedLocked(kaspaTxLastHandoffAcked, result.normTxId, true)
                kaspaTxLastHandoffMs[result.normTxId] = clockMs()
            }
        }
        if (!result.accepted && result.detail.equals("gateway offline", ignoreCase = true)) {
            recordGatewayOffline(fromPeerID)
        } else {
            recordGatewayResponse(fromPeerID)
        }
        // Gateway accepted=true alone must never mutate payment state; only cryptographically
        // verified pinned-witness receipts (verified offline via BIP-340 Schnorr) may upgrade
        // display provenance, while online chain polling always remains authoritative.
        val parsedReceipts = if (result.accepted && !result.witnessReceiptsJson.isNullOrBlank()) {
            KaspaWitnessReceiptCodec.parseReceiptsTagJson(result.witnessReceiptsJson)
        } else {
            emptyList()
        }
        if (parsedReceipts.isNotEmpty()) {
            val allowReceipts = synchronized(lock) {
                allowSlidingWindowDeposit(
                    kaspaResultReceiptTimes,
                    fromPeerID,
                    Limits.KASPA_HANDOFFS_PER_MIN_PER_DEPOSITOR
                )
            }
            if (allowReceipts) {
                try {
                    onKaspaHandoffWitnessReceipts(fromPeerID, result.normTxId, parsedReceipts)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Log.w(TAG, "Kaspa witness receipt handler threw for ${result.normTxId}: ${e.message}")
                }
            } else {
                Log.d(TAG, "Rate-limited Kaspa witness receipt callback from ${fromPeerID.take(8)}")
            }
        }
        triggerKaspaEarlyPoll(result.normTxId)
        onKaspaHandoffResult(fromPeerID, result.normTxId, result.accepted, result.detail)
        return true
    }

    /**
     * Client/offline phone path: while this phone has no direct internet, hands pending queued
     * Kaspa transactions to a verified nearby gateway peer advertising [PeerCapabilities.ACCOUNT_GATEWAY].
     * Retries an unacked handoff to the same gateway after [Limits.SENDER_RETRY_COOLDOWN_MS] (30s)
     * while enforcing [Limits.KASPA_TX_HANDOFF_COOLDOWN_MS] (5m) once acked via 0xB7 or when switching
     * to a different gateway, and capping distinct gateways per tx at [Limits.MAX_DISTINCT_KASPA_GATEWAYS_PER_TX].
     * Always calls [markKaspaPaymentHandedOff] before sending; the first handoff mark is never cleared.
     */
    fun handoffPendingKaspaPayments(preferredGatewayPeerId: String? = null): Int {
        if (kaspaOnline()) return 0
        val defaultGatewayPeer = selectGatewayPeer(preferredGatewayPeerId, requireKaspaReady = true) ?: return 0

        val nowMs = clockMs()
        val candidates = runCatching { pendingKaspaPayments() }.getOrDefault(emptyList())
        var sentCount = 0
        for (item in candidates) {
            val cleanTxId = item.txId.trim().lowercase()
            if (!HEX64.matches(cleanTxId)) continue

            val snapshot = synchronized(lock) {
                val seen = runCatching { storage.getKaspaHandoffGateways(cleanTxId) }.getOrNull()
                    ?: return@synchronized null
                Triple(
                    seen,
                    kaspaTxLastGateway[cleanTxId],
                    Pair(kaspaTxLastHandoffMs[cleanTxId], kaspaTxLastHandoffAcked[cleanTxId] == true)
                )
            } ?: continue
            val seenSnapshot = snapshot.first
            val snapLastGateway = snapshot.second
            val snapLastHandoff = snapshot.third.first
            val snapLastAcked = snapshot.third.second

            val gatewayPeer = if (snapLastHandoff != null && nowMs - snapLastHandoff < Limits.KASPA_TX_HANDOFF_COOLDOWN_MS) {
                if (!snapLastAcked &&
                    snapLastGateway != null &&
                    snapLastGateway in seenSnapshot &&
                    (preferredGatewayPeerId == null || preferredGatewayPeerId == snapLastGateway) &&
                    !isGatewayCoolingDownOffline(snapLastGateway, nowMs)
                ) {
                    selectGatewayPeer(
                        preferredGatewayPeerId = snapLastGateway,
                        allowedPeers = setOf(snapLastGateway),
                        requireKaspaReady = true
                    ) ?: continue
                } else {
                    continue
                }
            } else if (seenSnapshot.size >= Limits.MAX_DISTINCT_KASPA_GATEWAYS_PER_TX) {
                if (preferredGatewayPeerId != null && preferredGatewayPeerId !in seenSnapshot) {
                    continue
                }
                selectGatewayPeer(preferredGatewayPeerId, allowedPeers = seenSnapshot, requireKaspaReady = true) ?: continue
            } else {
                defaultGatewayPeer
            }
            if (!runCatching { canSendKaspaToPeer(gatewayPeer) }.getOrDefault(false)) continue

            val jsonBytes = item.rawTxJson.toByteArray(Charsets.UTF_8)
            if (jsonBytes.isEmpty() || jsonBytes.size > Limits.MAX_KASPA_RAW_TX_BYTES) continue
            val packetBytes = KaspaHandoffPacket.Handoff(
                txId = cleanTxId,
                rawTxJson = jsonBytes
            ).encode() ?: continue

            val key = "$gatewayPeer:$cleanTxId"
            var prevTxHandoff: Long? = null
            var prevTxGateway: String? = null
            var prevTxAcked: Boolean? = null
            var prevAttempt: Long? = null
            var updatedTxHandoff = false
            var addedGatewayToSet = false
            var startGen = 0L
            val reserved = synchronized(lock) {
                val seenGateways = runCatching { storage.getKaspaHandoffGateways(cleanTxId) }.getOrNull()
                    ?: return@synchronized false
                val alreadySeenPeer = gatewayPeer in seenGateways
                val lastTxHandoff = kaspaTxLastHandoffMs[cleanTxId]
                val lastTxGateway = kaspaTxLastGateway[cleanTxId]
                val lastTxAcked = kaspaTxLastHandoffAcked[cleanTxId] == true
                val lastAttempt = kaspaAttemptCooldowns[key]
                val withinTxCooldown = lastTxHandoff != null &&
                    nowMs - lastTxHandoff < Limits.KASPA_TX_HANDOFF_COOLDOWN_MS
                val isUnackedSameGatewayRetry = withinTxCooldown &&
                    alreadySeenPeer &&
                    lastTxGateway == gatewayPeer &&
                    !lastTxAcked
                val blockedByTxCooldown = withinTxCooldown && !isUnackedSameGatewayRetry
                when {
                    !alreadySeenPeer && seenGateways.size >= Limits.MAX_DISTINCT_KASPA_GATEWAYS_PER_TX -> false
                    blockedByTxCooldown -> false
                    lastAttempt != null && nowMs - lastAttempt < Limits.SENDER_RETRY_COOLDOWN_MS -> false
                    else -> {
                        val persisted = if (!alreadySeenPeer) {
                            runCatching { storage.addKaspaHandoffGateway(cleanTxId, gatewayPeer); true }.getOrDefault(false)
                        } else {
                            true
                        }
                        if (!persisted) {
                            false
                        } else {
                            startGen = handoffGeneration
                            prevTxHandoff = lastTxHandoff
                            prevTxGateway = lastTxGateway
                            prevTxAcked = kaspaTxLastHandoffAcked[cleanTxId]
                            prevAttempt = lastAttempt
                            updatedTxHandoff = !isUnackedSameGatewayRetry
                            if (updatedTxHandoff) {
                                kaspaTxLastHandoffMs[cleanTxId] = nowMs
                                kaspaTxLastGateway[cleanTxId] = gatewayPeer
                                putBoundedLocked(kaspaTxLastHandoffAcked, cleanTxId, false)
                            }
                            kaspaAttemptCooldowns[key] = nowMs
                            addedGatewayToSet = !alreadySeenPeer
                            true
                        }
                    }
                }
            }
            if (!reserved) continue

            // Persist permanent handoff mark BEFORE sending over mesh; never cleared on failure.
            // Refuse to send 0xB6 if the mark was not persisted or threw (e.g. concurrent transition or DB error).
            val marked = runCatching { markKaspaPaymentHandedOff(cleanTxId, nowMs) }.getOrDefault(false)
            if (!marked) {
                synchronized(lock) {
                    if (handoffGeneration == startGen) {
                        if (updatedTxHandoff && kaspaTxLastHandoffMs[cleanTxId] == nowMs) {
                            if (prevTxHandoff == null) kaspaTxLastHandoffMs.remove(cleanTxId) else kaspaTxLastHandoffMs[cleanTxId] = prevTxHandoff!!
                            if (prevTxGateway == null) kaspaTxLastGateway.remove(cleanTxId) else kaspaTxLastGateway[cleanTxId] = prevTxGateway!!
                            if (prevTxAcked == null) kaspaTxLastHandoffAcked.remove(cleanTxId) else putBoundedLocked(kaspaTxLastHandoffAcked, cleanTxId, prevTxAcked!!)
                        }
                        if (kaspaAttemptCooldowns[key] == nowMs) {
                            if (prevAttempt == null) kaspaAttemptCooldowns.remove(key) else kaspaAttemptCooldowns[key] = prevAttempt!!
                        }
                        if (addedGatewayToSet) {
                            runCatching { storage.removeKaspaHandoffGateway(cleanTxId, gatewayPeer) }
                        }
                    }
                }
                continue
            }
            val sent = try {
                sendKaspaPacketToPeer(gatewayPeer, MessageType.KASPA_PAYMENT_HANDOFF, packetBytes)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.w(TAG, "Kaspa handoff send threw for $cleanTxId: ${e.message}")
                null
            }
            if (sent == true) {
                recordGatewaySend(gatewayPeer)
                sentCount++
            } else if (sent == false) {
                // Keep per-gateway retry cooldown, but release the 5m cross-gateway cooldown and distinct-gateway slot.
                synchronized(lock) {
                    if (handoffGeneration == startGen && updatedTxHandoff && kaspaTxLastHandoffMs[cleanTxId] == nowMs) {
                        if (prevTxHandoff == null) kaspaTxLastHandoffMs.remove(cleanTxId) else kaspaTxLastHandoffMs[cleanTxId] = prevTxHandoff!!
                        if (prevTxGateway == null) kaspaTxLastGateway.remove(cleanTxId) else kaspaTxLastGateway[cleanTxId] = prevTxGateway!!
                        if (prevTxAcked == null) kaspaTxLastHandoffAcked.remove(cleanTxId) else putBoundedLocked(kaspaTxLastHandoffAcked, cleanTxId, prevTxAcked!!)
                        if (addedGatewayToSet) {
                            runCatching { storage.removeKaspaHandoffGateway(cleanTxId, gatewayPeer) }
                        }
                    }
                }
            }
            // When sent == null (threw), keep cooldown and gateway slot conservatively since bytes may have gone out.
        }
        return sentCount
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseAndValidateKaspaTx(rawJson: String, expectedTxId: String): RawTransaction? {
        val parsed = try {
            kaspaGson.fromJson(rawJson, RawTransaction::class.java)
        } catch (_: Exception) {
            return null
        } ?: return null
        val inputs = (parsed.inputs as List<RawInput?>?) ?: return null
        val outputs = (parsed.outputs as List<RawOutputWithVersion?>?) ?: return null
        if (inputs.isEmpty() || inputs.size > KaspaUtxoSelector.MAX_INPUTS_PER_TRANSACTION) return null
        if (outputs.isEmpty() || outputs.size > Limits.MAX_KASPA_OUTPUTS) return null
        if (parsed.version < 0 || parsed.lockTime < 0 || parsed.gas < 0) return null
        for (inp in inputs) {
            if (inp == null) return null
            val outpoint = (inp.previousOutpoint as Outpoint?) ?: return null
            val prevTx = (outpoint.transactionId as String?)?.trim()?.lowercase() ?: return null
            val sigScript = (inp.signatureScript as String?)?.trim()?.lowercase() ?: return null
            if (!HEX64.matches(prevTx) || outpoint.index < 0) return null
            if (sigScript.isEmpty() || sigScript.length % 2 != 0 || !HEX_EVEN.matches(sigScript)) return null
        }
        for (out in outputs) {
            if (out == null || out.amount <= 0L) return null
            val spkObj = (out.scriptPublicKey as ScriptPublicKeyWithVersion?) ?: return null
            val spk = (spkObj.scriptPublicKey as String?)?.trim()?.lowercase() ?: return null
            if (spk.isEmpty() || spk.length % 2 != 0 || !HEX_EVEN.matches(spk)) return null
        }
        val computedTxId = try {
            KaspaTransactionId.compute(parsed).lowercase()
        } catch (_: Exception) {
            return null
        }
        if (!computedTxId.equals(expectedTxId, ignoreCase = true)) return null
        return parsed
    }

    private fun sanitizeKaspaResultDetail(e: Exception): String = when (e) {
        is KaspaHttpException -> {
            val lower = e.message?.lowercase().orEmpty()
            if (lower.contains("orphan")) "orphan" else "rejected (${e.code})"
        }
        is IOException -> "network error"
        else -> "submit failed"
    }

    /**
     * Entry point for incoming `MessageType.NOSTR_CARRIER` (`0x28`) packets.
     * Returns true when structurally valid (so legitimate legacy broadcasts may still relay).
     */
    fun handleMeshCarrier(payload: ByteArray, fromPeerID: String, directedToUs: Boolean): Boolean {
        val carrier = NostrCarrierPacket.decode(payload) ?: run {
            Log.d(TAG, "Dropping malformed carrier from ${fromPeerID.take(8)}")
            return false
        }
        return when (carrier.direction) {
            NostrCarrierPacket.Direction.TO_GATEWAY,
            NostrCarrierPacket.Direction.FROM_GATEWAY,
            NostrCarrierPacket.Direction.TO_BRIDGE,
            NostrCarrierPacket.Direction.FROM_BRIDGE -> {
                // Unused legacy carrier directions: ignore cleanly.
                true
            }
            NostrCarrierPacket.Direction.ACCOUNT_UPLINK -> {
                if (!directedToUs) return false
                handleAccountUplink(carrier, fromPeerID)
                true
            }
            NostrCarrierPacket.Direction.ACCOUNT_UPLINK_ACK -> {
                if (!directedToUs) return false
                handleAccountUplinkAck(carrier, fromPeerID)
                true
            }
            NostrCarrierPacket.Direction.ACCOUNT_DOWNLINK_DM,
            NostrCarrierPacket.Direction.FEED_PULL_REQUEST,
            NostrCarrierPacket.Direction.FEED_PULL_RESPONSE,
            NostrCarrierPacket.Direction.DM_DOWNLINK_REQUEST -> {
                downlink.handleCarrierPacket(carrier, fromPeerID, directedToUs)
            }
        }
    }

    private fun handleAccountUplink(carrier: NostrCarrierPacket, depositorPeerId: String) {
        if (!isEnabled) return

        val rawBytes = carrier.eventJson ?: return
        if (rawBytes.isEmpty() || rawBytes.size > Limits.MAX_EVENT_JSON_BYTES) return
        val rawJson = rawBytes.toString(Charsets.UTF_8)
        val event = parseStructurallyValidUplinkEvent(rawJson) ?: return

        // Identity binding check (cheap string check before rate limit / Schnorr verify):
        // Except kind 1059 gift-wrap (ephemeral signer), event pubkey must match announce 0xE2 key.
        if (event.kind != NostrKind.GIFT_WRAP) {
            val expectedPubkey = boundNostrPubkeyHex(depositorPeerId)?.trim()?.lowercase() ?: return
            if (!event.pubkey.equals(expectedPubkey, ignoreCase = true)) {
                Log.d(TAG, "Rejecting uplink ${event.id.take(8)} from ${depositorPeerId.take(8)}: pubkey mismatch")
                return
            }
        } else {
            val verifiedKnown = isPeerVerified(depositorPeerId) ||
                isPeerVerifiedNearby(depositorPeerId) ||
                boundNostrPubkeyHex(depositorPeerId) != null
            if (!verifiedKnown) {
                Log.d(TAG, "Rejecting kind-1059 uplink from unverified peer ${depositorPeerId.take(8)}")
                return
            }
        }

        // Dedup BEFORE spending per-depositor rate limit tokens or verifying signatures.
        synchronized(lock) {
            storage.pruneExpired(clockMs(), Limits.MAX_EVENT_AGE_SECONDS * 1000L)
            if (meshBroadcastEventIDs.contains(event.id) ||
                publishedEventIDs.contains(event.id) ||
                storage.contains(event.id)
            ) {
                return
            }
        }

        // Consume per-depositor rate token BEFORE expensive Schnorr verification so distinct
        // forged events cannot force unbounded BIP-340 checks.
        val allowed = synchronized(lock) {
            allowSlidingWindowDeposit(uplinkDepositTimes, depositorPeerId, Limits.UPLINK_EVENTS_PER_MIN_PER_DEPOSITOR)
        }
        if (!allowed) {
            Log.d(TAG, "Rate-limited uplink deposit from ${depositorPeerId.take(8)}")
            return
        }

        // Verify BIP-340 Schnorr signature last.
        if (!signatureVerifier(event)) {
            Log.d(TAG, "Rejected uplink ${event.id.take(8)} from ${depositorPeerId.take(8)}: invalid signature")
            return
        }

        // An accepted uplink from a verified-nearby peer also signals offline DM downlink interest.
        downlink.recordDmDownlinkLeaseIfNearby(depositorPeerId)

        // Online gateway: rate limit (10/min/depositor) + dedup govern relay publish directly;
        // offline holding queue (20 total, 5/depositor) buffers deposits only while relays are unreachable.
        if (relaysConnected()) {
            runCatching { onAcceptedAccountUplink(event) }
            publishUplinkItem(depositorPeerId, event)
            return
        }

        val acceptedIntoQueue = synchronized(lock) {
            if (!isEnabled) return
            if (publishedEventIDs.contains(event.id) || storage.contains(event.id)) return
            storage.enqueue(
                depositorPeerId = depositorPeerId,
                event = event,
                queuedAtMs = clockMs(),
                maxTotal = Limits.MAX_QUEUED_UPLINKS,
                maxPerDepositor = Limits.MAX_QUEUED_UPLINKS_PER_DEPOSITOR
            )
        }
        if (acceptedIntoQueue) {
            runCatching { onAcceptedAccountUplink(event) }
        } else {
            sendUplinkAck(
                depositorPeerId = depositorPeerId,
                eventId = event.id,
                accepted = false,
                detail = "queue quota reached"
            )
        }
    }

    /** Publish everything held in the gateway's uplink store when relays connect. */
    fun flushQueuedUplinks() {
        val toPublish = synchronized(lock) {
            if (!isEnabled || !relaysConnected()) return
            storage.pruneExpired(clockMs(), Limits.MAX_EVENT_AGE_SECONDS * 1000L)
            storage.listUplinks().filter { !publishedEventIDs.contains(it.event.id) }
        }
        toPublish.forEach { item ->
            publishUplinkItem(item.depositorPeerId, item.event)
        }
    }

    private fun publishUplinkItem(depositorPeerId: String, event: NostrEvent) {
        val shouldSend = synchronized(lock) {
            if (!isEnabled) return
            if (!publishedEventIDs.insert(event.id)) false else true
        }
        if (!shouldSend) return
        pendingAckDepositors[event.id] = depositorPeerId
        if (pendingAckDepositors.size > Limits.MAX_TRACKED_EVENT_IDS) {
            pendingAckDepositors.keys.take(pendingAckDepositors.size / 2).forEach(pendingAckDepositors::remove)
        }
        val targets = try {
            publishToRelays(event)
        } catch (_: Exception) {
            emptyList()
        }
        if (targets.isNotEmpty()) {
            pendingTargetRelayCounts[event.id] = targets.size
        }
        Log.d(TAG, "Relayed uplink ${event.id.take(8)} (kind ${event.kind}) for ${depositorPeerId.take(8)}")
    }

    /**
     * Called when a Nostr relay returns NIP-01 `OK` for an event. Acts only on events handled by
     * this gateway (never the user's own events).
     */
    fun reportRelayOk(eventId: String, relayUrl: String, accepted: Boolean, message: String?) {
        val depositor = pendingAckDepositors[eventId]
            ?: synchronized(lock) { storage.listUplinks().firstOrNull { it.event.id == eventId }?.depositorPeerId }
            ?: return

        val updated = synchronized(lock) {
            storage.recordRelayOk(
                eventId = eventId,
                relayUrl = relayUrl,
                accepted = accepted,
                minAcceptedRelays = Limits.MIN_ACCEPTED_RELAYS
            )
        }

        if (accepted) {
            val shouldAck = synchronized(lock) { ackSentEventIDs.insert(eventId) }
            if (shouldAck) {
                val detail = relayHostLabel(relayUrl)
                sendUplinkAck(depositor, eventId, accepted = true, detail = detail)
            }
            if (updated == null || updated.acceptedRelays.size >= Limits.MIN_ACCEPTED_RELAYS) {
                pendingAckDepositors.remove(eventId)
                pendingTargetRelayCounts.remove(eventId)
                pendingRejectedRelays.remove(eventId)
            }
        } else {
            val totalTargets = pendingTargetRelayCounts[eventId] ?: 1
            val rejected = pendingRejectedRelays.computeIfAbsent(eventId) { ConcurrentHashMap.newKeySet() }
            rejected.add(relayUrl)
            val rejectedCount = maxOf(updated?.rejectedRelays?.size ?: 0, rejected.size)
            val noAcceptedYet = updated == null || updated.acceptedRelays.isEmpty()
            if (noAcceptedYet && rejectedCount >= totalTargets) {
                synchronized(lock) {
                    storage.remove(eventId)
                }
                pendingAckDepositors.remove(eventId)
                pendingTargetRelayCounts.remove(eventId)
                pendingRejectedRelays.remove(eventId)
                val shouldAck = synchronized(lock) { ackSentEventIDs.insert(eventId) }
                if (shouldAck) {
                    sendUplinkAck(
                        depositorPeerId = depositor,
                        eventId = eventId,
                        accepted = false,
                        detail = message?.take(120) ?: "rejected by relays"
                    )
                }
            }
        }
    }

    private fun sendUplinkAck(
        depositorPeerId: String,
        eventId: String,
        accepted: Boolean,
        detail: String?
    ) {
        val safeDetail = detail?.let { truncateUtf8(it, NostrCarrierPacket.MAX_ACK_DETAIL_BYTES) }
        val payload = NostrCarrierPacket.forUplinkAck(
            eventIdHex = eventId,
            accepted = accepted,
            detail = safeDetail
        )?.encode() ?: return
        sendCarrierToPeer(depositorPeerId, payload, true)
    }

    /**
     * Client/offline phone path: while this phone has no relays connected, hand pending local outbox
     * items to an available verified-nearby account gateway peer.
     * Never affected by whether this phone's own gateway toggle is ON or OFF.
     */
    fun uplinkPendingOutbox(preferredGatewayPeerId: String? = null): Int {
        if (relaysConnected()) return 0
        val gatewayPeer = selectGatewayPeer(preferredGatewayPeerId) ?: return 0

        val nowMs = clockMs()
        val candidates = pendingOutboxEvents()
        var sentCount = 0
        for (item in candidates) {
            val ev = item.event
            if (item.heldConflict) continue
            if (item.viaGatewayPeerId != null) continue
            if (ev.kind !in ALLOWED_UPLINK_KINDS) continue
            if (meshBroadcastEventIDs.contains(ev.id) || publishedEventIDs.contains(ev.id)) continue
            val createdMs = ev.createdAt.toLong() * 1000L
            if (nowMs - createdMs > Limits.MAX_EVENT_AGE_SECONDS * 1000L) continue

            val key = "$gatewayPeer:${ev.id}"
            val lastAttempt = senderAttemptCooldowns[key]
            if (lastAttempt != null && nowMs - lastAttempt < Limits.SENDER_RETRY_COOLDOWN_MS) continue

            val jsonBytes = ev.toJsonString().toByteArray(Charsets.UTF_8)
            if (jsonBytes.size > Limits.MAX_EVENT_JSON_BYTES) continue
            val carrierBytes = NostrCarrierPacket.forEvent(
                direction = NostrCarrierPacket.Direction.ACCOUNT_UPLINK,
                eventJson = jsonBytes
            )?.encode() ?: continue

            if (sendCarrierToPeer(gatewayPeer, carrierBytes, false)) {
                recordGatewaySend(gatewayPeer)
                senderAttemptCooldowns[key] = nowMs
                sentCount++
            }
        }
        return sentCount
    }

    internal fun selectGatewayPeer(
        preferredGatewayPeerId: String? = null,
        allowedPeers: Set<String>? = null,
        requireKaspaReady: Boolean = false
    ): String? {
        val rawGateways = availableGatewayPeers()
        val allowed = if (allowedPeers == null) rawGateways else rawGateways.filter { it in allowedPeers }
        val gateways = if (requireKaspaReady) {
            allowed.filter { runCatching { canSendKaspaToPeer(it) }.getOrDefault(false) }
        } else {
            allowed
        }
        if (gateways.isEmpty()) return null
        val nowMs = clockMs()
        val healthy = gateways.filter {
            !isGatewaySilent(it, nowMs) && !isGatewayCoolingDownOffline(it, nowMs)
        }
        val pool = healthy.ifEmpty {
            gateways.filter { !isGatewayCoolingDownOffline(it, nowMs) }.ifEmpty { gateways }
        }
        if (preferredGatewayPeerId != null && preferredGatewayPeerId in healthy) {
            return preferredGatewayPeerId
        }
        return pool.sortedWith(
            compareByDescending<String> { lastGatewayAckMs[it] ?: -1L }
                .thenBy { if (unackedGatewaySinceMs.containsKey(it)) 0 else 1 }
                .thenBy { unackedGatewaySinceMs[it] ?: 0L }
        ).firstOrNull()
    }

    private fun isGatewaySilent(peerId: String, nowMs: Long): Boolean {
        val pendingSince = unackedGatewaySinceMs[peerId] ?: return false
        return nowMs - pendingSince >= Limits.SENDER_RETRY_COOLDOWN_MS
    }

    private fun isGatewayCoolingDownOffline(peerId: String, nowMs: Long): Boolean {
        val until = offlineGatewayCooldownUntilMs[peerId] ?: return false
        return nowMs < until
    }

    internal fun recordGatewaySend(peerId: String) {
        unackedGatewaySinceMs.putIfAbsent(peerId, clockMs())
    }

    internal fun recordGatewayResponse(peerId: String) {
        unackedGatewaySinceMs.remove(peerId)
        offlineGatewayCooldownUntilMs.remove(peerId)
        lastGatewayAckMs[peerId] = clockMs()
    }

    internal fun recordGatewayOffline(peerId: String) {
        unackedGatewaySinceMs.remove(peerId)
        lastGatewayAckMs.remove(peerId)
        offlineGatewayCooldownUntilMs[peerId] = clockMs() + Limits.GATEWAY_OFFLINE_COOLDOWN_MS
    }

    private fun handleAccountUplinkAck(carrier: NostrCarrierPacket, fromPeerID: String) {
        val eventId = carrier.ackEventId ?: return
        val accepted = carrier.ackAccepted ?: return
        recordGatewayResponse(fromPeerID)
        if (accepted) {
            markOutboxSentViaGateway(eventId, fromPeerID)
        }
        onUplinkAckReceived(fromPeerID, eventId, accepted, carrier.ackDetail)
    }

    fun recordDownlinkEventSeen(eventId: String) {
        meshBroadcastEventIDs.insert(eventId)
    }

    internal fun queuedUplinksSnapshot(): List<GatewayUplinkStorage.StoredUplink> = synchronized(lock) {
        storage.listUplinks()
    }

    private fun parseStructurallyValidUplinkEvent(rawJson: String): NostrEvent? {
        val ev = NostrEvent.fromJsonString(rawJson) ?: return null
        if (ev.kind !in ALLOWED_UPLINK_KINDS) return null
        val normId = ev.id.trim().lowercase()
        val normPub = ev.pubkey.trim().lowercase()
        val sig = ev.sig?.trim()?.lowercase() ?: return null
        if (!HEX64.matches(normId) || !HEX64.matches(normPub) || !HEX128.matches(sig)) return null
        val nowSec = clockMs() / 1000L
        val ageSec = nowSec - ev.createdAt.toLong()
        if (ageSec > Limits.MAX_EVENT_AGE_SECONDS || -ageSec > Limits.MAX_FUTURE_SKEW_SECONDS) {
            return null
        }
        return if (normId == ev.id && normPub == ev.pubkey && sig == ev.sig) {
            ev
        } else {
            ev.copy(id = normId, pubkey = normPub, sig = sig)
        }
    }

    private fun allowSlidingWindowDeposit(
        history: MutableMap<String, MutableList<Long>>,
        depositorPeerId: String,
        maxPerMinute: Int
    ): Boolean {
        val nowMs = clockMs()
        val cutoffMs = nowMs - 60_000L
        val times = history.getOrPut(depositorPeerId) { ArrayList(maxPerMinute) }
        times.removeAll { it < cutoffMs }
        if (times.size >= maxPerMinute) {
            return false
        }
        times.add(nowMs)
        if (history.size > Limits.MAX_TRACKED_EVENT_IDS) {
            val it = history.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                entry.value.removeAll { t -> t < cutoffMs }
                if (entry.value.isEmpty()) it.remove()
            }
        }
        return true
    }

    private fun relayHostLabel(relayUrl: String): String {
        val trimmed = relayUrl.removePrefix("wss://").removePrefix("ws://")
        return trimmed.substringBefore('/').ifBlank { relayUrl }.take(64)
    }

    private fun truncateUtf8(input: String, maxBytes: Int): String {
        val raw = input.toByteArray(Charsets.UTF_8)
        if (raw.size <= maxBytes) return input
        var end = input.length
        while (end > 0 && input.substring(0, end).toByteArray(Charsets.UTF_8).size > maxBytes) {
            end--
        }
        return input.substring(0, end)
    }
}
