package app.kyrn.gateway

import android.app.Application
import android.content.Context
import android.util.Log
import app.kyrn.board.BoardService
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedDatabase
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.NearbyFeedService
import app.kyrn.kaspa.KaspaDatabase
import app.kyrn.kaspa.KaspaHttpException
import app.kyrn.kaspa.KaspaWalletGuard
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.kaspa.KaspaWitnessClient
import app.kyrn.kaspa.KaspaWitnessFetcher
import app.kyrn.kaspa.KaspaWitnessPolicy
import app.kyrn.kaspa.KaspaWitnessReceipt
import app.kyrn.kaspa.KaspaWitnessReceiptCodec
import app.kyrn.kaspa.OkHttpKaspaApiClient
import app.kyrn.kaspa.OkHttpKaspaWitnessClient
import app.kyrn.kaspa.PaymentStatus
import app.kyrn.kaspa.SubmitConfirmation
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.KaspaTransactionId
import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.kaspa.core.KaspaUtxoSelector
import app.kyrn.kaspa.core.Outpoint
import app.kyrn.kaspa.core.PostTransactionResponse
import app.kyrn.kaspa.core.RawInput
import app.kyrn.kaspa.core.RawOutputWithVersion
import app.kyrn.kaspa.core.RawTransaction
import app.kyrn.kaspa.core.ScriptPublicKeyWithVersion
import app.kyrn.link.ble.LinkController
import app.kyrn.link.crypto.LinkCryptoConstants
import app.kyrn.link.crypto.VerifiedNearbyPeer
import app.kyrn.link.sync.ControlPayload
import app.kyrn.link.sync.EnqueueOutcome
import app.kyrn.link.sync.EnvelopeDetail
import app.kyrn.link.sync.EnvelopeValidationResult
import app.kyrn.link.sync.LinkEnvelope
import app.kyrn.link.sync.LinkFrameCodec
import app.kyrn.link.sync.StoredEnvelope
import app.kyrn.link.sync.SyncSessionCallbacks
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrFilter
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.OnlineDmService
import app.kyrn.nostr.PqPins
import app.kyrn.nostr.PqPrekey
import app.kyrn.nostr.RelayPool
import app.kyrn.nostr.hexToByteArray
import app.kyrn.nostr.toHexString
import app.kyrn.protocol.KaspaHandoffPacket
import app.kyrn.shell.ChatPaymentController
import com.google.gson.GsonBuilder
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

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
        const val MAX_EVENT_JSON_BYTES = LinkEnvelope.MAX_BODY_BYTES
        const val MAX_TRACKED_EVENT_IDS = 512
        const val MAX_PENDING_CONTROLS_PER_PEER = 32
        const val MAX_CONTROL_QUEUE_PEERS = 64
        const val MIN_ACCEPTED_RELAYS = 1
        const val SENDER_RETRY_COOLDOWN_MS = 30_000L
        const val GATEWAY_OFFLINE_COOLDOWN_MS = 60_000L
        const val KASPA_TX_HANDOFF_COOLDOWN_MS = 5 * 60_000L
        const val MAX_DISTINCT_KASPA_GATEWAYS_PER_TX = 2
        const val MAX_WITNESS_OUTPUTS_PER_HANDOFF = 2
        const val GATEWAY_WITNESS_RETRY_DELAY_MS = 1_500L
        const val GATEWAY_WITNESS_TOTAL_TIMEOUT_MS = 7_500L
        const val GATEWAY_WITNESS_MAX_RETRIES = 2
        const val KASPA_GRACE_WINDOW_MS = 3_000L
        const val SWEEP_INTERVAL_MS = 15_000L
        const val MAX_NEARBY_STRANGER_PQ_PINS = 64
    }

    private data class QueuedKaspaSubmit(
        val depositorPeerId: String,
        val txId: String,
        val tx: RawTransaction,
        val readyDeferred: CompletableDeferred<StoredEnvelope?>? = null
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

        fun isEligibleGatewayPeer(peer: VerifiedNearbyPeer, requireKaspa: Boolean = false): Boolean {
            if (!HEX64.matches(peer.accountPubkeyHex.trim().lowercase())) return false
            val flag = if (requireKaspa) {
                LinkCryptoConstants.CAP_GATEWAY_KASPA
            } else {
                LinkCryptoConstants.CAP_GATEWAY_ONLINE
            }
            return (peer.capabilities.toInt() and flag.toInt()) != 0
        }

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

        internal suspend fun fetchWitnessReceiptsForTransaction(
            txId: String,
            tx: RawTransaction,
            client: KaspaWitnessClient,
            policy: KaspaWitnessPolicy = KaspaWitnessPolicy.DEFAULT,
            retryDelayMs: Long = Limits.GATEWAY_WITNESS_RETRY_DELAY_MS,
            totalTimeoutMs: Long = Limits.GATEWAY_WITNESS_TOTAL_TIMEOUT_MS,
            maxRetries: Int = Limits.GATEWAY_WITNESS_MAX_RETRIES,
            delayFn: (suspend (Long) -> Unit)? = null
        ): List<KaspaWitnessReceipt> = fetchWitnessReceiptsForHandoffTx(
            txId = txId,
            tx = tx,
            client = client,
            policy = policy,
            retryDelayMs = retryDelayMs,
            totalTimeoutMs = totalTimeoutMs,
            maxRetries = maxRetries,
            delayFn = delayFn
        )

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

        internal fun encodeReceiptsToFit(receipts: List<KaspaWitnessReceipt>): String? =
            encodeBoundedWitnessReceipts(receipts)
    }

    @Volatile
    var isEnabled: Boolean = true
        private set

    @Volatile
    private var linkController: LinkController? = null

    var signatureVerifier: (NostrEvent) -> Boolean = { it.isValidSignature() }
    var isPeerVerified: (String) -> Boolean = { false }
    var isPeerVerifiedNearby: (String) -> Boolean = { false }
    var boundNostrPubkeyHex: (String) -> String? = { null }
    var availableGatewayPeers: () -> List<String> = { emptyList() }
    var relaysConnected: () -> Boolean = { false }
    var enqueueEnvelope: (StoredEnvelope) -> Boolean = { env ->
        val ctrl = linkController
        if (ctrl == null) false
        else ctrl.enqueueLocalEnvelopeResult(env, isLocal = true) != EnqueueOutcome.REJECTED
    }
    var enqueueRelayEnvelope: (StoredEnvelope) -> Boolean = { env ->
        val ctrl = linkController
        if (ctrl == null) enqueueEnvelope(env)
        else ctrl.enqueueLocalEnvelopeResult(env, isLocal = false) != EnqueueOutcome.REJECTED
    }
    var sendControlToPeer: (peerID: String, control: ControlPayload) -> Boolean = { peerID, control ->
        queueOutgoingControl(peerID, control)
    }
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
    var onPqPrekeyAcceptedHook: (authorPubkeyHex: String, prekey: PqPrekey.Result.Accepted) -> Unit = { author, prekey ->
        val app = appContext
        val own = localNostrPubkeyHex()?.trim()?.lowercase()
        if (app != null && own != null && HEX64.matches(own) && !own.equals(author, ignoreCase = true)) {
            PqPins.apply(app, own, author, prekey, clockMs())
        }
    }

    private val lock = Any()
    private var handoffGeneration: Long = 0L
    private val seenEventIDs = BoundedIDSet(Limits.MAX_TRACKED_EVENT_IDS)
    private val publishedEventIDs = BoundedIDSet(Limits.MAX_TRACKED_EVENT_IDS)
    private val ackSentEventIDs = BoundedIDSet(Limits.MAX_TRACKED_EVENT_IDS)
    private val processedKaspaTxIds = BoundedIDSet(Limits.MAX_TRACKED_EVENT_IDS)
    private val processedKaspaResults = LinkedHashMap<String, CachedKaspaResult>()
    private val inFlightKaspaTxIds = HashSet<String>()
    private val inFlightKaspaDeferreds = HashMap<String, CompletableDeferred<StoredEnvelope?>>()
    private val kaspaSubmitSemaphore = Semaphore(Limits.MAX_CONCURRENT_KASPA_SUBMITS)
    private val kaspaWitnessSemaphore = Semaphore(Limits.MAX_CONCURRENT_KASPA_SUBMITS)
    private val uplinkDepositTimes = LinkedHashMap<String, MutableList<Long>>()
    private val kaspaDepositTimes = LinkedHashMap<String, MutableList<Long>>()
    private val kaspaResultReceiptTimes = LinkedHashMap<String, MutableList<Long>>()
    private val pendingAckDepositors = ConcurrentHashMap<String, String>()
    private val pendingTargetRelayCounts = ConcurrentHashMap<String, Int>()
    private val pendingRejectedRelays = ConcurrentHashMap<String, MutableSet<String>>()
    private val senderAttemptCooldowns = ConcurrentHashMap<String, Long>()
    private val pendingUplinkAcks = ConcurrentHashMap<String, Long>()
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
    private val outgoingControlsByPeer = LinkedHashMap<String, ArrayDeque<ControlPayload>>()
    private val autoPinnedStrangerAuthors = LinkedHashSet<String>()
    private val activeDmSubId = AtomicReference<String?>(null)
    @Volatile private var wasAnyRelayConnected = false

    private val downlink = GatewayDownlinkController(
        clockMs = { clockMs() },
        signatureVerifier = { signatureVerifier },
        isEnabled = { isEnabled },
        relaysConnected = { relaysConnected() },
        isPeerVerifiedNearby = { isPeerVerifiedNearby },
        selectGatewayPeer = { preferred -> selectGatewayPeer(preferred) },
        sendControlToPeer = { sendControlToPeer },
        enqueueDownlinkEvent = { ev, isGiftWrap, targetPeerId ->
            val nowSec = (clockMs() / 1_000L).coerceAtLeast(0L)
            val env = if (isGiftWrap) {
                LinkEnvelope.fromGiftWrapJson(
                    json = ev.toJsonString(),
                    createdAtSec = nowSec,
                    targetPeerId = targetPeerId
                )
            } else {
                val downlinkTtlSec =
                    ((GatewayDownlinkController.Limits.FEED_PULL_RESPONSE_WINDOW_MS / 1_000L) - 30L)
                        .coerceAtLeast(60L)
                LinkEnvelope.fromNearbyEventJson(
                    json = ev.toJsonString(),
                    authorPubkeyHex = ev.pubkey,
                    createdAtSec = nowSec,
                    isBoardPost = ev.tags.any { it.size >= 2 && it[0] == "t" && it[1] == LinkEnvelope.BOARD_TAG_VALUE },
                    isDeletion = ev.kind == NostrKind.DELETION,
                    ttlSec = downlinkTtlSec
                ).withRouting(targetPeerId = targetPeerId)
            }
            enqueueRelayEnvelope(env)
        },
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
                RelayPool.getInstance(app).relays.value.any { it.isConnected }
        }
        kaspaOnline = {
            !FeedNetwork.offlineForTests && KaspaWalletGuard.isDeviceOnline(app)
        }
        GatewayLinkState.isOnlineProvider = {
            kaspaOnline() || relaysConnected()
        }
        GatewayLinkState.isKaspaOnlineProvider = {
            kaspaOnline()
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
                val manager = RelayPool.getInstance(app)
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
            val follows = FeedNetwork.follows.value.ifEmpty {
                runCatching { FeedDatabase.getInstance(app).getFollows() }.getOrDefault(emptySet())
            }
            if (follows.isEmpty()) {
                emptyList()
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
                val manager = RelayPool.getInstance(app)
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
                try { RelayPool.getInstance(app).unsubscribe(old) } catch (_: Exception) { }
            }
        }
        fetchFeedForPull = { authors, sinceSec, limit, onResult ->
            FeedNetwork.queryRelaysForGatewayPull(app, authors, sinceSec, limit, onResult)
        }
        deliverDownlinkDm = { ev ->
            val application = app as? Application
            if (application != null) {
                OnlineDmService.onGatewayAccountDm(application, ev)
            } else {
                false
            }
        }
        deliverDownlinkFeedEvent = { ev ->
            FeedNetwork.ingestGatewayEvent(app, ev, requireFollowed = true)
        }

        val relayManager = RelayPool.getInstance(app)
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
                        Log.w(TAG, "Gateway sweep pass failed: ${e.javaClass.simpleName}")
                    }
                }
            }
        }
    }

    fun attachLinkController(controller: LinkController) {
        linkController = controller
        isPeerVerified = { peerId -> controller.peerRegistry.getByPeerId(peerId) != null }
        isPeerVerifiedNearby = { peerId -> controller.peerRegistry.getByPeerId(peerId) != null }
        boundNostrPubkeyHex = { peerId -> controller.peerRegistry.getByPeerId(peerId)?.accountPubkeyHex }
        verifiedNearbyAccountPeers = {
            controller.peerRegistry.activePeers().map {
                VerifiedNearbyAccountPeer(it.peerId, it.accountPubkeyHex)
            }
        }
        availableGatewayPeers = {
            controller.peerRegistry.activePeers()
                .filter { isEligibleGatewayPeer(it, requireKaspa = false) }
                .map { it.peerId }
        }
        canSendKaspaToPeer = { peerId ->
            controller.peerRegistry.getByPeerId(peerId)?.let { isEligibleGatewayPeer(it, requireKaspa = true) } == true
        }
        enqueueEnvelope = { env ->
            controller.enqueueLocalEnvelopeResult(env, isLocal = true) != EnqueueOutcome.REJECTED
        }
        enqueueRelayEnvelope = { env ->
            controller.enqueueLocalEnvelopeResult(env, isLocal = false) != EnqueueOutcome.REJECTED
        }
        sendControlToPeer = { peerId, control -> queueOutgoingControl(peerId, control) }
        controller.sessionCallbacksFactory = { remotePeer -> syncCallbacksForPeer(remotePeer) }
        controller.pendingGraceTxIdsProvider = { peerId -> pendingUnackedKaspaTxIdsForPeer(peerId) }
        controller.onVerifiedPeerConnected = { peer ->
            runCatching {
                val alias = "nostr_${peer.accountPubkeyHex.trim().lowercase().take(16)}"
                val canonical = app.kyrn.services.ContactStore.canonicalConversationId(alias)
                val isStranger = app.kyrn.services.RequestGate.blocksReceipt(
                    peer.accountPubkeyHex,
                    alias,
                    canonical
                )
                app.kyrn.nostr.AccountAliasRegistry.put(alias, peer.accountPubkeyHex, persist = !isStranger)
            }
            runCatching {
                val storedPrekey = controller.envelopeQueue.getPrekeyEnvelopeForAuthor(peer.accountPubkeyHex)
                if (storedPrekey != null) {
                    val nowSec = (clockMs() / 1_000L).coerceAtLeast(0L)
                    val res = app.kyrn.link.sync.LinkEnvelopeValidator().validate(storedPrekey.toFrame(), nowSec)
                    if (res is EnvelopeValidationResult.Accepted && res.detail is EnvelopeDetail.PqPrekeyAccepted) {
                        syncCallbacksForPeer(peer).onPqPrekeyAccepted(
                            res.detail.authorPubkeyHex,
                            res.detail.prekey
                        )
                    }
                }
            }
            onVerifiedNearbyPeerConnected(peer.peerId)
        }
        controller.onVerifiedPeersChanged = { onVerifiedNearbyStateChanged() }
    }

    fun detachLinkController() {
        linkController?.let { old ->
            old.sessionCallbacksFactory = null
            old.pendingGraceTxIdsProvider = null
            old.onVerifiedPeerConnected = null
            old.onVerifiedPeersChanged = null
        }
        linkController = null
        isPeerVerified = { false }
        isPeerVerifiedNearby = { false }
        boundNostrPubkeyHex = { null }
        verifiedNearbyAccountPeers = { emptyList() }
        availableGatewayPeers = { emptyList() }
        canSendKaspaToPeer = { false }
        enqueueEnvelope = { false }
        enqueueRelayEnvelope = { env -> enqueueEnvelope(env) }
        sendControlToPeer = { _, _ -> false }
    }

    fun syncCallbacksForPeer(remotePeer: VerifiedNearbyPeer): SyncSessionCallbacks = object : SyncSessionCallbacks {
        override fun onPqPrekeyAccepted(authorPubkeyHex: String, prekey: PqPrekey.Result.Accepted) {
            val normAuthor = authorPubkeyHex.trim().lowercase()
            if (!HEX64.matches(normAuthor)) return
            val allow = if (isKnownContactForPqPin(normAuthor)) {
                true
            } else if (normAuthor == remotePeer.accountPubkeyHex.trim().lowercase()) {
                synchronized(lock) {
                    normAuthor in autoPinnedStrangerAuthors ||
                        (autoPinnedStrangerAuthors.size < Limits.MAX_NEARBY_STRANGER_PQ_PINS &&
                            autoPinnedStrangerAuthors.add(normAuthor))
                }
            } else {
                false
            }
            if (allow) {
                runCatching { onPqPrekeyAcceptedHook(authorPubkeyHex, prekey) }
            }
        }

        override fun shouldMarkNoReGossip(accepted: EnvelopeValidationResult.Accepted): Boolean {
            val detail = accepted.detail as? EnvelopeDetail.NearbyPost ?: return false
            if (detail.isBoard || detail.isDeletion) return false
            return downlink.isExpectedFeedDownlink(detail.event, remotePeer.peerId) ||
                wasDownlinkEventSeen(detail.event.id)
        }

        override fun onEnvelopeAccepted(accepted: EnvelopeValidationResult.Accepted) {
            handleAcceptedEnvelope(accepted, remotePeer)
        }

        override fun onPlayEnvelopeAccepted(accepted: EnvelopeValidationResult.Accepted): Boolean {
            val detail = accepted.detail as? EnvelopeDetail.PlayEphemeral ?: return true
            val ctx = appContext ?: return false
            val res = app.kyrn.play.core.PlayService.onIncomingBleEnvelope(
                context = ctx,
                senderPubkeyHex = remotePeer.accountPubkeyHex,
                envelope = detail.envelope
            )
            return app.kyrn.play.core.PlayService.shouldDedupBleResult(res)
        }

        override fun onControlReceived(control: ControlPayload) {
            handleIncomingControl(control, remotePeer.peerId)
        }

        override fun outgoingControlFrames(): List<ControlPayload> =
            drainOutgoingControls(remotePeer.peerId)

        override fun awaitKaspaReceipt(
            txIdHex: String,
            handoff: KaspaHandoffPacket.Handoff?,
            graceTimeoutMs: Long
        ): StoredEnvelope? = awaitKaspaReceiptInternal(
            depositorPeerId = remotePeer.peerId,
            txIdHex = txIdHex,
            handoff = handoff,
            graceTimeoutMs = graceTimeoutMs
        )
    }

    fun enqueueGiftWrapForPeer(
        peerPubkeyHex: String,
        wrap: NostrEvent,
        requireNearbyMatch: Boolean = true
    ): Boolean {
        val targetPub = peerPubkeyHex.trim().lowercase()
        if (!HEX64.matches(targetPub)) return false
        if (wrap.kind != NostrKind.GIFT_WRAP) return false
        val matchedPeerId = runCatching {
            verifiedNearbyAccountPeers().firstOrNull {
                it.nostrPubkeyHex.trim().equals(targetPub, ignoreCase = true)
            }?.peerId
        }.getOrNull()
        val targetPeerId = if (requireNearbyMatch) {
            matchedPeerId ?: return false
        } else {
            matchedPeerId ?: targetPub.take(16)
        }
        val json = wrap.toJsonString()
        val jsonBytes = json.toByteArray(Charsets.UTF_8)
        if (jsonBytes.isEmpty() || jsonBytes.size > LinkEnvelope.MAX_BODY_BYTES) return false
        val nowSec = (clockMs() / 1_000L).coerceAtLeast(0L)
        val env = LinkEnvelope.fromGiftWrapJson(json, nowSec, targetPeerId = targetPeerId)
        return enqueueEnvelope(env)
    }

    internal fun handleAcceptedEnvelope(
        accepted: EnvelopeValidationResult.Accepted,
        remotePeer: VerifiedNearbyPeer
    ) {
        val fromPeerId = remotePeer.peerId
        when (val detail = accepted.detail) {
            is EnvelopeDetail.GiftWrap -> {
                val deliveredLocally = downlink.handleIncomingGiftWrapEnvelope(detail.event, fromPeerId)
                if (!deliveredLocally && isEnabled) {
                    handleAccountUplinkEvent(detail.event, fromPeerId)
                }
            }
            is EnvelopeDetail.NearbyPost -> {
                val ev = detail.event
                if (detail.isBoard || detail.isDeletion) {
                    BoardService.tryGetShared()?.onEnvelopeEvent(ev)
                    if (detail.isDeletion && !detail.isBoard && isEnabled) {
                        handleAccountUplinkEvent(ev, fromPeerId)
                    }
                } else {
                    val consumedByDownlink = downlink.handleIncomingFeedNoteEnvelope(ev, fromPeerId)
                    if (consumedByDownlink || accepted.envelope.noReGossip) {
                        linkController?.envelopeQueue?.markNoReGossip(accepted.envelope.envIdHex)
                    } else if (!wasDownlinkEventSeen(ev.id)) {
                        NearbyFeedService.tryGetShared()?.onEnvelopeEvent(ev)
                        if (isEnabled && ev.kind == NostrKind.TEXT_NOTE) {
                            handleAccountUplinkEvent(ev, fromPeerId)
                        }
                    } else {
                        linkController?.envelopeQueue?.markNoReGossip(accepted.envelope.envIdHex)
                    }
                }
            }
            is EnvelopeDetail.KaspaHandoff -> {
                handleIncomingKaspaHandoff(detail.handoff, fromPeerId, deferred = null)
            }
            is EnvelopeDetail.KaspaResult -> {
                handleIncomingKaspaResult(detail.result, detail.verifiedReceipts, fromPeerId)
            }
            is EnvelopeDetail.PqPrekeyAccepted -> Unit
            is EnvelopeDetail.PlayEphemeral -> {
                val ctx = appContext ?: return
                app.kyrn.play.core.PlayService.onIncomingBleEnvelope(
                    context = ctx,
                    senderPubkeyHex = remotePeer.accountPubkeyHex,
                    envelope = detail.envelope
                )
            }
        }
    }

    internal fun handleIncomingGiftWrapEnvelope(event: NostrEvent, fromPeerID: String): Boolean =
        downlink.handleIncomingGiftWrapEnvelope(event, fromPeerID)

    internal fun handleIncomingFeedNoteEnvelope(event: NostrEvent, fromPeerID: String): Boolean =
        downlink.handleIncomingFeedNoteEnvelope(event, fromPeerID)

    internal fun handleIncomingControl(control: ControlPayload, fromPeerId: String): Boolean = when (control) {
        is ControlPayload.GatewayUplinkAck -> handleAccountUplinkAck(control, fromPeerId)
        is ControlPayload.DmDownlinkRequest,
        is ControlPayload.FeedPullRequest -> downlink.handleControl(control, fromPeerId)
        is ControlPayload.KaspaWaitGrace,
        is ControlPayload.Unknown -> false
    }

    internal fun queueOutgoingControl(peerId: String, control: ControlPayload): Boolean {
        val key = peerId.trim().lowercase()
        if (key.isEmpty()) return false
        synchronized(lock) {
            if (key !in outgoingControlsByPeer && outgoingControlsByPeer.size >= Limits.MAX_CONTROL_QUEUE_PEERS) {
                val eldest = outgoingControlsByPeer.keys.firstOrNull()
                if (eldest != null) outgoingControlsByPeer.remove(eldest)
            }
            val queue = outgoingControlsByPeer.getOrPut(key) { ArrayDeque() }
            if (queue.size >= Limits.MAX_PENDING_CONTROLS_PER_PEER) {
                queue.removeFirst()
            }
            queue.addLast(control)
        }
        return true
    }

    internal fun drainOutgoingControls(peerId: String): List<ControlPayload> {
        val key = peerId.trim().lowercase()
        return synchronized(lock) {
            outgoingControlsByPeer.remove(key)?.toList().orEmpty()
        }
    }

    internal fun pendingUnackedKaspaTxIdsForPeer(peerId: String): Set<String> {
        val normPeer = peerId.trim().lowercase()
        if (normPeer.isEmpty()) return emptySet()
        return synchronized(lock) {
            kaspaTxLastHandoffAcked.entries
                .asSequence()
                .filter { !it.value && kaspaTxLastGateway[it.key]?.trim()?.lowercase() == normPeer }
                .map { it.key }
                .take(app.kyrn.link.sync.SyncSessionEngine.MAX_GRACE_WAIT_PER_BURST)
                .toSet()
        }
    }

    internal fun pendingUnackedKaspaTxIds(): Set<String> = synchronized(lock) {
        kaspaTxLastHandoffAcked.entries
            .asSequence()
            .filter { !it.value }
            .map { it.key }
            .take(app.kyrn.link.sync.SyncSessionEngine.MAX_GRACE_WAIT_PER_BURST)
            .toSet()
    }

    internal fun lastKaspaGatewayForTx(txId: String): String? =
        kaspaTxLastGateway[txId.trim().lowercase()]

    fun isValidKaspaHandoff(handoff: KaspaHandoffPacket.Handoff): Boolean =
        parseAndValidateKaspaTx(handoff.rawTxJson.toString(Charsets.UTF_8), handoff.normTxId) != null

    fun isPendingLocalKaspaTx(txIdHex: String): Boolean {
        val norm = txIdHex.trim().lowercase()
        if (!HEX64.matches(norm)) return false
        return synchronized(lock) {
            kaspaTxLastGateway.containsKey(norm) ||
                runCatching { storage.getKaspaHandoffGateways(norm).isNotEmpty() }.getOrDefault(false)
        }
    }

    private fun isKnownContactForPqPin(normAuthorHex: String): Boolean {
        if (!HEX64.matches(normAuthorHex)) return false
        if (normAuthorHex in FeedNetwork.follows.value) return true
        val app = appContext ?: return false
        val own = localNostrPubkeyHex()?.trim()?.lowercase() ?: return false
        if (!HEX64.matches(own)) return false
        return runCatching { PqPins.hasPin(app, own, normAuthorHex) }.getOrDefault(false)
    }

    internal fun awaitKaspaReceiptInternal(
        depositorPeerId: String,
        txIdHex: String,
        handoff: KaspaHandoffPacket.Handoff?,
        graceTimeoutMs: Long
    ): StoredEnvelope? {
        if (!isEnabled || !isPeerVerifiedNearby(depositorPeerId)) return null
        val normTx = txIdHex.trim().lowercase()
        if (!HEX64.matches(normTx)) return null
        val clampedGrace = graceTimeoutMs.coerceIn(0L, Limits.KASPA_GRACE_WINDOW_MS)
        if (clampedGrace <= 0L) return null

        val cached = synchronized(lock) { processedKaspaResults[normTx] }
        if (cached != null) {
            return buildKaspaResultEnvelope(normTx, cached.accepted, cached.detail, cached.witnessReceiptsJson)
        }

        val deferred = synchronized(lock) {
            inFlightKaspaDeferreds[normTx]
        } ?: if (handoff != null) {
            val d = CompletableDeferred<StoredEnvelope?>()
            val started = handleIncomingKaspaHandoff(handoff, depositorPeerId, deferred = d)
            if (started) d else null
        } else {
            null
        } ?: return null

        return try {
            runBlocking {
                withTimeoutOrNull(clampedGrace) {
                    deferred.await()
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun clearKaspaQueuesLocked(): List<Job> {
        inFlightKaspaTxIds.clear()
        for (deferred in inFlightKaspaDeferreds.values) {
            deferred.cancel()
        }
        inFlightKaspaDeferreds.clear()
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
            GatewayLinkState.enabled = enabled
            kaspaJobsToCancel = if (!enabled) {
                handoffGeneration++
                storage.clearAll()
                uplinkDepositTimes.clear()
                kaspaDepositTimes.clear()
                kaspaResultReceiptTimes.clear()
                pendingAckDepositors.clear()
                pendingTargetRelayCounts.clear()
                pendingRejectedRelays.clear()
                outgoingControlsByPeer.clear()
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

    fun wipeForPanic(context: Context? = appContext, resetPreferences: Boolean = true): Boolean {
        val kaspaJobsToCancel: List<Job>
        val needDatabaseClear: Boolean
        var wipedOk = true
        synchronized(lock) {
            handoffGeneration++
            runCatching { storage.clearAll() }.onFailure { wipedOk = false }
            runCatching { storage.clearKaspaHandoffGateways() }.onFailure { wipedOk = false }
            needDatabaseClear = context != null && storage !is GatewayDatabase
            seenEventIDs.clear()
            publishedEventIDs.clear()
            ackSentEventIDs.clear()
            processedKaspaTxIds.clear()
            processedKaspaResults.clear()
            autoPinnedStrangerAuthors.clear()
            kaspaJobsToCancel = clearKaspaQueuesLocked()
            uplinkDepositTimes.clear()
            kaspaDepositTimes.clear()
            kaspaResultReceiptTimes.clear()
            pendingAckDepositors.clear()
            pendingTargetRelayCounts.clear()
            pendingRejectedRelays.clear()
            senderAttemptCooldowns.clear()
            pendingUplinkAcks.clear()
            kaspaAttemptCooldowns.clear()
            kaspaTxLastHandoffMs.clear()
            kaspaTxLastGateway.clear()
            kaspaTxLastHandoffAcked.clear()
            lastGatewayAckMs.clear()
            unackedGatewaySinceMs.clear()
            offlineGatewayCooldownUntilMs.clear()
            outgoingControlsByPeer.clear()
            if (resetPreferences) {
                isEnabled = true
                GatewayLinkState.enabled = true
            }
        }
        if (needDatabaseClear && context != null) {
            try {
                val db = GatewayDatabase.getInstance(context.applicationContext)
                db.clearAll()
                db.clearKaspaHandoffGateways()
            } catch (_: Exception) {
                wipedOk = false
            }
        }
        kaspaJobsToCancel.forEach { it.cancel() }
        try { downlink.resetAllForPanic() } catch (_: Exception) { wipedOk = false }
        try {
            val lc = linkController
            if (lc != null && !lc.wipeAndRotate()) wipedOk = false
        } catch (_: Exception) {
            wipedOk = false
        }
        if (resetPreferences) {
            context?.let {
                val prefsOk = runCatching { GatewayPreferences.resetForPanic(it) }.getOrDefault(false)
                if (!prefsOk) wipedOk = false
            }
        }
        return wipedOk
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

    internal fun handleIncomingKaspaHandoff(
        pkt: KaspaHandoffPacket.Handoff,
        depositorPeerId: String,
        deferred: CompletableDeferred<StoredEnvelope?>? = null
    ): Boolean {
        if (!isEnabled || !isPeerVerifiedNearby(depositorPeerId)) {
            deferred?.complete(null)
            return false
        }
        if (!pkt.isValid()) {
            deferred?.complete(null)
            return false
        }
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
                val env = enqueueKaspaResult(
                    txId = txId,
                    accepted = cached.accepted,
                    detail = cached.detail,
                    witnessReceiptsJson = cached.witnessReceiptsJson,
                    targetPeerId = depositorPeerId
                )
                deferred?.complete(env)
            } ?: deferred?.complete(null)
            return true
        }
        if (!allowed) {
            deferred?.complete(null)
            return false
        }

        val rawJson = String(pkt.rawTxJson, Charsets.UTF_8)
        val parsedTx = parseAndValidateKaspaTx(rawJson, txId) ?: run {
            deferred?.complete(null)
            return false
        }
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
                    return false
                }
                inFlightKaspaTxIds.add(txId)
                if (deferred != null) {
                    inFlightKaspaDeferreds[txId] = deferred
                }
                depositorKaspaQueues.getOrPut(depositorPeerId) { ArrayDeque() }
                    .addLast(QueuedKaspaSubmit(depositorPeerId, txId, parsedTx, deferred))
                startOrEnsureDepositorKaspaWorkerLocked(depositorPeerId)
            }
            true
        }
        if (!queuedOrOffline) {
            deferred?.complete(null)
            return false
        }
        if (secondPassHandled) {
            secondPassCachedResult?.let { cached ->
                val env = enqueueKaspaResult(
                    txId = txId,
                    accepted = cached.accepted,
                    detail = cached.detail,
                    witnessReceiptsJson = cached.witnessReceiptsJson,
                    targetPeerId = depositorPeerId
                )
                deferred?.complete(env)
            } ?: deferred?.complete(null)
            return true
        }

        if (!online) {
            runCatching {
                LinkEnvelope.fromKaspaHandoff(pkt, 0L)?.let { stored ->
                    linkController?.envelopeQueue?.deleteByIdHex(stored.envIdHex)
                }
            }
            val env = enqueueKaspaResult(
                txId = txId,
                accepted = false,
                detail = "gateway offline",
                targetPeerId = depositorPeerId
            )
            deferred?.complete(env)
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
            submitKaspaTxAsync(next.depositorPeerId, next.txId, next.tx, next.readyDeferred)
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
        tx: RawTransaction,
        readyDeferred: CompletableDeferred<StoredEnvelope?>?
    ) {
        val startGen = synchronized(lock) { handoffGeneration }
        var accepted = false
        var detail: String? = null
        var recordTerminal = false
        var witnessReceiptsJson: String? = null
        var completedNormally = false
        var resultEnv: StoredEnvelope? = null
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
                    recordTerminal = !SubmitConfirmation.isOrphanRejection(e) &&
                        !SubmitConfirmation.isLostAnswer(e) &&
                        e.code !in setOf(401, 403, 404, 407, 408, 429)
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
                    Log.w(TAG, "Kaspa post-accept hook threw: ${e.javaClass.simpleName}")
                }
                if (isEnabled && synchronized(lock) { handoffGeneration == startGen }) {
                    val fetchedReceipts = try {
                        kaspaWitnessSemaphore.withPermit {
                            fetchKaspaWitnessReceipts(txId, tx)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        Log.w(TAG, "Kaspa witness fetch failed: ${e.javaClass.simpleName}")
                        emptyList()
                    }
                    witnessReceiptsJson = encodeBoundedWitnessReceipts(fetchedReceipts)
                }
            }
            completedNormally = true
        } finally {
            if (isEnabled && completedNormally && synchronized(lock) { handoffGeneration == startGen }) {
                resultEnv = enqueueKaspaResult(
                    txId = txId,
                    accepted = accepted,
                    detail = detail,
                    witnessReceiptsJson = witnessReceiptsJson,
                    targetPeerId = depositorPeerId
                )
            }
            val deferredToComplete: CompletableDeferred<StoredEnvelope?>?
            synchronized(lock) {
                if (handoffGeneration == startGen) {
                    inFlightKaspaTxIds.remove(txId)
                    deferredToComplete = inFlightKaspaDeferreds.remove(txId) ?: readyDeferred
                } else {
                    deferredToComplete = readyDeferred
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
            deferredToComplete?.complete(resultEnv)
        }
    }

    private fun buildKaspaResultEnvelope(
        txId: String,
        accepted: Boolean,
        detail: String?,
        witnessReceiptsJson: String? = null,
        targetPeerId: String? = null
    ): StoredEnvelope? {
        val safeDetail = detail?.let { truncateUtf8(it, KaspaHandoffPacket.MAX_DETAIL_BYTES) }
        val safeReceipts = if (accepted) {
            witnessReceiptsJson?.takeIf {
                it.isNotBlank() && it.toByteArray(Charsets.UTF_8).size <= KaspaHandoffPacket.MAX_WITNESS_RECEIPTS_BYTES
            }
        } else {
            null
        }
        val packet = KaspaHandoffPacket.Result(
            txId = txId,
            accepted = accepted,
            detail = safeDetail,
            witnessReceiptsJson = safeReceipts
        )
        val fallbackPacket = KaspaHandoffPacket.Result(
            txId = txId,
            accepted = accepted,
            detail = safeDetail
        )
        val nowSec = (clockMs() / 1_000L).coerceAtLeast(0L)
        return LinkEnvelope.fromKaspaResult(packet, nowSec, targetPeerId = targetPeerId)
            ?: LinkEnvelope.fromKaspaResult(fallbackPacket, nowSec, targetPeerId = targetPeerId)
    }

    private fun enqueueKaspaResult(
        txId: String,
        accepted: Boolean,
        detail: String?,
        witnessReceiptsJson: String? = null,
        targetPeerId: String? = null
    ): StoredEnvelope? {
        val env = buildKaspaResultEnvelope(txId, accepted, detail, witnessReceiptsJson, targetPeerId) ?: return null
        try {
            enqueueRelayEnvelope(env)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, "Kaspa result enqueue threw: ${e.javaClass.simpleName}")
        }
        return env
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

    internal fun handleIncomingKaspaResult(
        result: KaspaHandoffPacket.Result,
        verifiedReceipts: List<KaspaWitnessReceipt>,
        fromPeerID: String
    ): Boolean {
        if (!isPeerVerifiedNearby(fromPeerID)) return false
        val isRecordedGateway = synchronized(lock) {
            val recorded = kaspaTxLastGateway[result.normTxId] == fromPeerID ||
                runCatching { fromPeerID in storage.getKaspaHandoffGateways(result.normTxId) }.getOrDefault(false)
            val attemptKey = "$fromPeerID:${result.normTxId}"
            if (recorded &&
                kaspaAttemptCooldowns.containsKey(attemptKey) &&
                kaspaTxLastGateway[result.normTxId] == fromPeerID &&
                kaspaTxLastHandoffAcked[result.normTxId] != true
            ) {
                putBoundedLocked(kaspaTxLastHandoffAcked, result.normTxId, true)
                kaspaTxLastHandoffMs[result.normTxId] = clockMs()
            }
            recorded
        }
        if (!isRecordedGateway) {
            if (result.accepted && verifiedReceipts.isNotEmpty() && isPendingLocalKaspaTx(result.normTxId)) {
                val allowReceipts = synchronized(lock) {
                    allowSlidingWindowDeposit(
                        kaspaResultReceiptTimes,
                        fromPeerID,
                        Limits.KASPA_HANDOFFS_PER_MIN_PER_DEPOSITOR
                    )
                }
                if (allowReceipts) {
                    try {
                        onKaspaHandoffWitnessReceipts(fromPeerID, result.normTxId, verifiedReceipts)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        Log.w(TAG, "Kaspa witness receipt handler threw: ${e.javaClass.simpleName}")
                    }
                }
                return true
            }
            return false
        }
        if (!result.accepted && result.detail.equals("gateway offline", ignoreCase = true)) {
            recordGatewayOffline(fromPeerID)
        } else {
            recordGatewayResponse(fromPeerID)
        }
        if (result.accepted && verifiedReceipts.isNotEmpty()) {
            val allowReceipts = synchronized(lock) {
                allowSlidingWindowDeposit(
                    kaspaResultReceiptTimes,
                    fromPeerID,
                    Limits.KASPA_HANDOFFS_PER_MIN_PER_DEPOSITOR
                )
            }
            if (allowReceipts) {
                try {
                    onKaspaHandoffWitnessReceipts(fromPeerID, result.normTxId, verifiedReceipts)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Log.w(TAG, "Kaspa witness receipt handler threw: ${e.javaClass.simpleName}")
                }
            }
        }
        triggerKaspaEarlyPoll(result.normTxId)
        onKaspaHandoffResult(fromPeerID, result.normTxId, result.accepted, result.detail)
        return true
    }

    fun handoffPendingKaspaPayments(preferredGatewayPeerId: String? = null): Int {
        if (kaspaOnline()) return 0
        val defaultGatewayPeer = selectGatewayPeer(preferredGatewayPeerId, requireKaspaReady = true) ?: return 0

        val nowMs = clockMs()
        val nowSec = (nowMs / 1_000L).coerceAtLeast(0L)
        val candidates = runCatching { pendingKaspaPayments() }.getOrDefault(emptyList())
        val activeTxIds = candidates.mapTo(HashSet(candidates.size)) { it.txId.trim().lowercase() }
        synchronized(lock) {
            kaspaTxLastHandoffAcked.keys.retainAll(activeTxIds)
            kaspaTxLastGateway.keys.retainAll(activeTxIds)
            kaspaTxLastHandoffMs.keys.retainAll(activeTxIds)
        }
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
            val handoff = KaspaHandoffPacket.Handoff(txId = cleanTxId, rawTxJson = jsonBytes)
            val env = LinkEnvelope.fromKaspaHandoff(handoff, nowSec, targetPeerId = gatewayPeer) ?: continue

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
                            pruneTimedMap(kaspaAttemptCooldowns, nowMs - Limits.SENDER_RETRY_COOLDOWN_MS)
                            addedGatewayToSet = !alreadySeenPeer
                            true
                        }
                    }
                }
            }
            if (!reserved) continue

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
            val enqueued = try {
                enqueueEnvelope(env)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.w(TAG, "Kaspa handoff enqueue threw: ${e.javaClass.simpleName}")
                null
            }
            if (enqueued == true) {
                recordGatewaySend(gatewayPeer)
                sentCount++
            } else if (enqueued == false) {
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

    internal fun handleAccountUplinkEvent(rawEvent: NostrEvent, depositorPeerId: String): Boolean {
        if (!isEnabled) return false
        val event = normalizeUplinkEvent(rawEvent) ?: return false

        if (event.kind != NostrKind.GIFT_WRAP) {
            val expectedPubkey = boundNostrPubkeyHex(depositorPeerId)?.trim()?.lowercase() ?: return false
            if (!event.pubkey.equals(expectedPubkey, ignoreCase = true)) {
                return false
            }
        } else {
            val verifiedKnown = isPeerVerified(depositorPeerId) ||
                isPeerVerifiedNearby(depositorPeerId) ||
                boundNostrPubkeyHex(depositorPeerId) != null
            if (!verifiedKnown) return false
        }

        synchronized(lock) {
            storage.pruneExpired(clockMs(), Limits.MAX_EVENT_AGE_SECONDS * 1000L)
            if (seenEventIDs.contains(event.id) ||
                publishedEventIDs.contains(event.id) ||
                storage.contains(event.id)
            ) {
                return false
            }
        }

        val allowed = synchronized(lock) {
            allowSlidingWindowDeposit(uplinkDepositTimes, depositorPeerId, Limits.UPLINK_EVENTS_PER_MIN_PER_DEPOSITOR)
        }
        if (!allowed) return false

        if (!signatureVerifier(event)) return false

        downlink.recordDmDownlinkLeaseIfNearby(depositorPeerId)

        if (relaysConnected()) {
            runCatching { onAcceptedAccountUplink(event) }
            publishUplinkItem(depositorPeerId, event)
            return true
        }

        val acceptedIntoQueue = synchronized(lock) {
            if (!isEnabled) return false
            if (publishedEventIDs.contains(event.id) || storage.contains(event.id)) return false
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
        return acceptedIntoQueue
    }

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
            publishedEventIDs.insert(event.id)
        }
        if (!shouldSend) return
        pendingAckDepositors[event.id] = depositorPeerId
        if (pendingAckDepositors.size > Limits.MAX_TRACKED_EVENT_IDS) {
            pendingAckDepositors.keys.take(pendingAckDepositors.size / 2).forEach { evictedId ->
                pendingAckDepositors.remove(evictedId)
                pendingTargetRelayCounts.remove(evictedId)
                pendingRejectedRelays.remove(evictedId)
            }
        }
        val targets = try {
            publishToRelays(event)
        } catch (_: Exception) {
            emptyList()
        }
        if (targets.isNotEmpty()) {
            pendingTargetRelayCounts[event.id] = targets.size
        }
    }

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
        val normId = eventId.trim().lowercase()
        if (!HEX64.matches(normId)) return
        val idBytes = runCatching { normId.hexToByteArray() }.getOrNull() ?: return
        if (idBytes.size != LinkFrameCodec.ID_BYTES) return
        val safeDetail = detail
            ?.let { sanitizeControlDetail(it) }
            ?.let { truncateUtf8(it, LinkFrameCodec.MAX_ACK_DETAIL_BYTES) }
            .orEmpty()
        val control = ControlPayload.GatewayUplinkAck(
            eventId = idBytes,
            accepted = accepted,
            detail = safeDetail
        )
        sendControlToPeer(depositorPeerId, control)
    }

    fun uplinkPendingOutbox(preferredGatewayPeerId: String? = null): Int {
        if (relaysConnected()) return 0
        val gatewayPeer = selectGatewayPeer(preferredGatewayPeerId) ?: return 0

        val nowMs = clockMs()
        val nowSec = (nowMs / 1_000L).coerceAtLeast(0L)
        val candidates = pendingOutboxEvents()
        var sentCount = 0
        for (item in candidates) {
            val ev = item.event
            if (item.heldConflict) continue
            if (item.viaGatewayPeerId != null) continue
            if (ev.kind !in ALLOWED_UPLINK_KINDS) continue
            if (wasDownlinkEventSeen(ev.id) || synchronized(lock) { publishedEventIDs.contains(ev.id) }) continue
            val createdMs = ev.createdAt.toLong() * 1000L
            if (nowMs - createdMs > Limits.MAX_EVENT_AGE_SECONDS * 1000L) continue

            val key = "$gatewayPeer:${ev.id}"
            val lastAttempt = senderAttemptCooldowns[key]
            if (lastAttempt != null && nowMs - lastAttempt < Limits.SENDER_RETRY_COOLDOWN_MS) continue

            val json = ev.toJsonString()
            val jsonBytes = json.toByteArray(Charsets.UTF_8)
            if (jsonBytes.isEmpty() || jsonBytes.size > Limits.MAX_EVENT_JSON_BYTES) continue
            val env = when (ev.kind) {
                NostrKind.GIFT_WRAP -> LinkEnvelope.fromGiftWrapJson(json, nowSec)
                NostrKind.TEXT_NOTE, NostrKind.DELETION -> {
                    val eventTs = minOf(ev.createdAt.toLong().coerceAtLeast(0L), nowSec)
                    LinkEnvelope.fromNearbyEventJson(
                        json = json,
                        authorPubkeyHex = ev.pubkey,
                        createdAtSec = eventTs,
                        isBoardPost = ev.tags.any { it.size >= 2 && it[0] == "t" && it[1] == LinkEnvelope.BOARD_TAG_VALUE },
                        isDeletion = ev.kind == NostrKind.DELETION
                    )
                }
                else -> continue
            }

            if (enqueueEnvelope(env)) {
                recordGatewaySend(gatewayPeer)
                senderAttemptCooldowns[key] = nowMs
                pendingUplinkAcks["$gatewayPeer:${ev.id.lowercase()}"] = nowMs
                pruneTimedMap(senderAttemptCooldowns, nowMs - Limits.SENDER_RETRY_COOLDOWN_MS)
                pruneTimedMap(pendingUplinkAcks, nowMs - Limits.MAX_EVENT_AGE_SECONDS * 1000L)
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

    internal fun handleAccountUplinkAck(ack: ControlPayload.GatewayUplinkAck, fromPeerID: String): Boolean {
        if (!isPeerVerifiedNearby(fromPeerID)) return false
        val eventId = ack.eventId.toHexString()
        val ackKey = "$fromPeerID:$eventId"
        val sentAtMs = pendingUplinkAcks.remove(ackKey) ?: return false
        if (clockMs() - sentAtMs > Limits.MAX_EVENT_AGE_SECONDS * 1000L) return false
        recordGatewayResponse(fromPeerID)
        val detail = ack.detail.ifEmpty { null }
        if (ack.accepted) {
            markOutboxSentViaGateway(eventId, fromPeerID)
        }
        onUplinkAckReceived(fromPeerID, eventId, ack.accepted, detail)
        return true
    }

    private fun pruneTimedMap(map: ConcurrentHashMap<String, Long>, cutoffMs: Long) {
        if (map.size <= Limits.MAX_TRACKED_EVENT_IDS) return
        map.entries.removeIf { it.value < cutoffMs }
        if (map.size > Limits.MAX_TRACKED_EVENT_IDS) {
            val overflow = map.size - Limits.MAX_TRACKED_EVENT_IDS
            map.entries.sortedBy { it.value }.take(overflow).forEach { map.remove(it.key) }
        }
    }

    fun recordDownlinkEventSeen(eventId: String) {
        val norm = eventId.trim().lowercase()
        if (norm.isEmpty()) return
        synchronized(lock) {
            seenEventIDs.insert(norm)
        }
    }

    internal fun wasDownlinkEventSeen(eventId: String): Boolean {
        val norm = eventId.trim().lowercase()
        if (norm.isEmpty()) return false
        return synchronized(lock) {
            seenEventIDs.contains(norm)
        }
    }

    internal fun queuedUplinksSnapshot(): List<GatewayUplinkStorage.StoredUplink> = synchronized(lock) {
        storage.listUplinks()
    }

    private fun normalizeUplinkEvent(ev: NostrEvent): NostrEvent? {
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
            while (history.size > Limits.MAX_TRACKED_EVENT_IDS) {
                val eldestKey = history.entries.asSequence()
                    .filter { it.key != depositorPeerId }
                    .minByOrNull { it.value.lastOrNull() ?: 0L }
                    ?.key ?: break
                history.remove(eldestKey)
            }
        }
        return true
    }

    private fun relayHostLabel(relayUrl: String): String {
        val trimmed = relayUrl.removePrefix("wss://").removePrefix("ws://")
        return trimmed.substringBefore('/').ifBlank { relayUrl }.take(64)
    }

    private fun sanitizeControlDetail(input: String): String =
        buildString(input.length) {
            var i = 0
            while (i < input.length) {
                val cp = input.codePointAt(i)
                if (!Character.isISOControl(cp) &&
                    cp != 0x061C &&
                    cp != 0x200E &&
                    cp != 0x200F &&
                    cp != 0x2028 &&
                    cp != 0x2029 &&
                    cp !in 0x202A..0x202E &&
                    cp !in 0x2066..0x2069
                ) {
                    appendCodePoint(cp)
                }
                i += Character.charCount(cp)
            }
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
