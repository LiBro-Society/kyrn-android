package com.bitchat.android.shell

import android.content.Context
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.gateway.GatewayService
import com.bitchat.android.kaspa.ChatPaymentProtocol
import com.bitchat.android.kaspa.ChatPaymentTagPayload
import com.bitchat.android.kaspa.DirectChatPaymentCheckResult
import com.bitchat.android.kaspa.KaspaApi
import com.bitchat.android.kaspa.KaspaDatabase
import com.bitchat.android.kaspa.KaspaTipReceiptVerifier
import com.bitchat.android.kaspa.KaspaWalletEngine
import com.bitchat.android.kaspa.KaspaWalletGuard
import com.bitchat.android.kaspa.KaspaWalletRuntime
import com.bitchat.android.kaspa.KaspaWitnessClient
import com.bitchat.android.kaspa.KaspaWitnessFetcher
import com.bitchat.android.kaspa.KaspaWitnessPolicy
import com.bitchat.android.kaspa.KaspaWitnessReceipt
import com.bitchat.android.kaspa.KaspaWitnessReceiptCodec
import com.bitchat.android.kaspa.KaspaWitnessVerifier
import com.bitchat.android.kaspa.OkHttpKaspaApiClient
import com.bitchat.android.kaspa.OkHttpKaspaWitnessClient
import com.bitchat.android.kaspa.PaymentRecord
import com.bitchat.android.kaspa.PaymentStatus
import com.bitchat.android.kaspa.TipVerificationRateLimiter
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaUnit
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrIdentityBridge
import com.bitchat.android.nostr.NostrProtocol
import com.bitchat.android.nostr.NostrRelayManager
import com.bitchat.android.protocol.NostrCarrierPacket
import com.bitchat.android.ui.screens.chat.ChatItem
import com.bitchat.android.ui.screens.chat.PaymentState
import com.bitchat.android.ui.screens.wallet.PaymentDetailUiState
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Persisted reference linking a Kaspa payment txId to a chat conversation.
 * Contains no keys, seeds, or raw transactions. Outgoing card states are always read from the
 * ledger's [PaymentRecord], never from this entry.
 */
data class ChatPaymentEntry(
    @SerializedName("txId") val txId: String,
    @SerializedName("peerPubkey") val peerPubkey: String,
    @SerializedName("outgoing") val outgoing: Boolean,
    @SerializedName("amountSompi") val amountSompi: Long,
    @SerializedName("address") val address: String,
    @SerializedName("timestampMs") val timestampMs: Long,
    @SerializedName("dmSent") val dmSent: Boolean = false,
    @SerializedName("verifiedOnNetwork") val verifiedOnNetwork: Boolean = false,
    @SerializedName("kaspaSigHex") val kaspaSigHex: String? = null,
    @SerializedName("ownerPubkey") val ownerPubkey: String = "",
    @SerializedName("pendingOffline") val pendingOffline: Boolean = false,
    @SerializedName("verifiedByRelay") val verifiedByRelay: Boolean = false,
    @SerializedName("relayRefuted") val relayRefuted: Boolean = false
) {
    @Suppress("USELESS_CAST")
    fun safeOwner(): String = ((ownerPubkey as String?) ?: "").trim().lowercase()

    /** Fail-closed account ownership check: blank/missing owner never matches any account. */
    fun matchesOwner(expectedOwnerPubkey: String?): Boolean {
        val normExpected = expectedOwnerPubkey?.trim()?.lowercase()
        val normOwn = safeOwner()
        if (normExpected.isNullOrEmpty() || normOwn.isEmpty()) return false
        return normOwn == normExpected
    }
}

object ChatPaymentStore {
    private const val PREFS = "chat_payments_p5"
    private const val KEY_ENTRIES = "entries"
    const val MAX_ENTRIES = 200
    const val MAX_INCOMING_PER_PEER = 20

    private val lock = Any()
    private val gson = Gson()
    private val listType = object : TypeToken<List<ChatPaymentEntry>>() {}.type
    private val _entries = MutableStateFlow<List<ChatPaymentEntry>>(emptyList())
    val entries: StateFlow<List<ChatPaymentEntry>> = _entries.asStateFlow()

    @Volatile
    private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val raw = try {
                context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_ENTRIES, null)
            } catch (_: Exception) {
                null
            }
            val parsed: List<ChatPaymentEntry> = if (raw.isNullOrBlank()) {
                emptyList()
            } else {
                runCatching { gson.fromJson<List<ChatPaymentEntry>>(raw, listType) }
                    .getOrNull()
                    .orEmpty()
                    .map { e ->
                        val safeOwner = e.safeOwner()
                        if (safeOwner == e.ownerPubkey) e else e.copy(ownerPubkey = safeOwner)
                    }
            }
            _entries.value = parsed
            loaded = true
        }
    }

    fun recordOutgoing(
        context: Context,
        peerPubkey: String,
        record: PaymentRecord,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty()
    ) {
        load(context)
        update(context) { list ->
            recordOutgoingInList(list, ownerPubkey, peerPubkey, record)
        }
    }

    fun markDmSent(
        context: Context,
        txId: String,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty()
    ) {
        load(context)
        val normTx = txId.trim().lowercase()
        val normOwner = ownerPubkey.trim().lowercase()
        if (normTx.isEmpty() || normOwner.isEmpty()) return
        update(context) { list ->
            list.map {
                if (it.txId == normTx && it.outgoing && it.safeOwner() == normOwner) {
                    it.copy(dmSent = true)
                } else {
                    it
                }
            }
        }
    }

    /**
     * Records an incoming chat payment claim and returns `true` only when a brand-new
     * `(owner, peer, txId)` entry was inserted and retained after pruning (never `true` on
     * duplicate replay, upgrade, or immediate eviction).
     */
    fun recordIncoming(
        context: Context,
        senderPubkey: String,
        payload: ChatPaymentTagPayload,
        timestampMs: Long,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty(),
        verifiedByRelay: Boolean = false
    ): Boolean {
        load(context)
        var addedNew = false
        update(context) { list ->
            val (next, added) = recordIncomingWithResult(
                list = list,
                ownerPubkey = ownerPubkey,
                senderPubkey = senderPubkey,
                payload = payload,
                timestampMs = timestampMs,
                verifiedByRelay = verifiedByRelay
            )
            addedNew = added
            next
        }
        return addedNew
    }

    internal fun recordIncomingWithResult(
        list: List<ChatPaymentEntry>,
        ownerPubkey: String,
        senderPubkey: String,
        payload: ChatPaymentTagPayload,
        timestampMs: Long,
        verifiedByRelay: Boolean = false
    ): Pair<List<ChatPaymentEntry>, Boolean> {
        val normOwner = ownerPubkey.trim().lowercase()
        val normTx = payload.txId.trim().lowercase()
        val normPeer = senderPubkey.trim().lowercase()
        if (normOwner.isEmpty() || normTx.isEmpty() || normPeer.isEmpty()) return list to false
        val alreadyVerified = list.any {
            !it.outgoing && it.safeOwner() == normOwner && it.txId == normTx && it.verifiedOnNetwork
        }
        val alreadyForPeer = list.any {
            !it.outgoing && it.safeOwner() == normOwner && it.txId == normTx &&
                it.peerPubkey.equals(normPeer, ignoreCase = true)
        }
        val next = recordIncomingInList(
            list = list,
            ownerPubkey = ownerPubkey,
            senderPubkey = senderPubkey,
            payload = payload,
            timestampMs = timestampMs,
            verifiedByRelay = verifiedByRelay
        )
        val addedNew = !alreadyVerified && !alreadyForPeer && next.any {
            !it.outgoing && it.safeOwner() == normOwner && it.txId == normTx &&
                it.peerPubkey.equals(normPeer, ignoreCase = true)
        }
        return next to addedNew
    }

    fun markIncomingVerified(
        context: Context,
        txId: String,
        verifiedPeerPubkey: String,
        verifiedAmountSompi: Long,
        verifiedAddress: String,
        verifiedKaspaSigHex: String,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty()
    ) {
        load(context)
        update(context) { list ->
            markIncomingVerifiedInList(
                list = list,
                ownerPubkey = ownerPubkey,
                txId = txId,
                verifiedPeerPubkey = verifiedPeerPubkey,
                verifiedAmountSompi = verifiedAmountSompi,
                verifiedAddress = verifiedAddress,
                verifiedKaspaSigHex = verifiedKaspaSigHex
            )
        }
    }

    fun markIncomingRelayVerified(
        context: Context,
        txId: String,
        peerPubkey: String,
        verifiedAmountSompi: Long,
        verifiedAddress: String,
        verifiedKaspaSigHex: String,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty()
    ) {
        load(context)
        update(context) { list ->
            markIncomingRelayVerifiedInList(
                list = list,
                ownerPubkey = ownerPubkey,
                txId = txId,
                peerPubkey = peerPubkey,
                verifiedAmountSompi = verifiedAmountSompi,
                verifiedAddress = verifiedAddress,
                verifiedKaspaSigHex = verifiedKaspaSigHex
            )
        }
    }

    fun revokeIncomingRelayVerification(
        context: Context,
        txId: String,
        peerPubkey: String,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty()
    ) {
        load(context)
        update(context) { list ->
            revokeIncomingRelayVerificationInList(
                list = list,
                ownerPubkey = ownerPubkey,
                txId = txId,
                peerPubkey = peerPubkey
            )
        }
    }

    /**
     * Removes incoming payment claims for [peerPubkey] under [ownerPubkey] when deleting a message
     * request. Preserves outgoing entries (especially `outgoing && !dmSent`) so pending
     * payment notices are never dropped.
     */
    fun removePeer(
        context: Context,
        peerPubkey: String,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty()
    ) {
        load(context)
        val normPeer = peerPubkey.trim().lowercase()
        val normOwner = ownerPubkey.trim().lowercase()
        if (normPeer.isEmpty() || normOwner.isEmpty()) return
        update(context) { list ->
            removeIncomingForPeerInList(list, normOwner, normPeer)
        }
    }

    internal fun removeIncomingForPeerInList(
        list: List<ChatPaymentEntry>,
        ownerPubkey: String,
        peerPubkey: String
    ): List<ChatPaymentEntry> {
        val normPeer = peerPubkey.trim().lowercase()
        val normOwner = ownerPubkey.trim().lowercase()
        if (normPeer.isEmpty() || normOwner.isEmpty()) return list
        return list.filterNot {
            !it.outgoing && it.safeOwner() == normOwner && it.peerPubkey.equals(normPeer, ignoreCase = true)
        }
    }

    fun hasOutgoingTo(ownerPubkey: String, peerPubkey: String): Boolean {
        val normPeer = peerPubkey.trim().lowercase()
        if (normPeer.isEmpty()) return false
        return _entries.value.any {
            it.outgoing && it.matchesOwner(ownerPubkey) && it.peerPubkey.equals(normPeer, ignoreCase = true)
        }
    }

    /**
     * Removes entries belonging to accounts other than [keepOwnerPubkey] (used on backup restore).
     * Restoring the same account preserves pending outgoing payment notices and verified history;
     * restoring a different account purges the previous account's entries. Fails closed if blank.
     */
    fun clearOtherOwners(context: Context, keepOwnerPubkey: String) {
        val normKeep = keepOwnerPubkey.trim().lowercase()
        if (normKeep.isEmpty()) {
            clear(context)
            return
        }
        load(context)
        update(context) { list -> clearOtherOwnersInList(list, normKeep) }
        ChatPaymentController.clearOtherOwners(normKeep)
    }

    internal fun clearOtherOwnersInList(
        list: List<ChatPaymentEntry>,
        keepOwnerPubkey: String
    ): List<ChatPaymentEntry> {
        val normKeep = keepOwnerPubkey.trim().lowercase()
        if (normKeep.isEmpty()) return emptyList()
        return list.filter { it.matchesOwner(normKeep) }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            _entries.value = emptyList()
            loaded = true
            try {
                context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().clear().commit()
            } catch (_: Exception) {
            }
        }
        ChatPaymentController.clearForPanic()
    }

    internal fun recordOutgoingInList(
        list: List<ChatPaymentEntry>,
        ownerPubkey: String,
        peerPubkey: String,
        record: PaymentRecord
    ): List<ChatPaymentEntry> {
        val normOwner = ownerPubkey.trim().lowercase()
        val normTx = record.txId.trim().lowercase()
        val normPeer = peerPubkey.trim().lowercase()
        if (normOwner.isEmpty() || normTx.isEmpty() || normPeer.isEmpty()) return list
        if (list.any { it.txId == normTx && it.outgoing && it.safeOwner() == normOwner }) return list
        val next = list + ChatPaymentEntry(
            txId = normTx,
            peerPubkey = normPeer,
            outgoing = true,
            amountSompi = record.amountSompi,
            address = record.toAddress.trim().lowercase(),
            timestampMs = record.createdAtMs,
            dmSent = false,
            verifiedOnNetwork = false,
            kaspaSigHex = null,
            ownerPubkey = normOwner
        )
        return pruneEntries(next)
    }

    internal fun recordIncomingInList(
        list: List<ChatPaymentEntry>,
        ownerPubkey: String,
        senderPubkey: String,
        payload: ChatPaymentTagPayload,
        timestampMs: Long,
        verifiedByRelay: Boolean = false
    ): List<ChatPaymentEntry> {
        val normOwner = ownerPubkey.trim().lowercase()
        val normTx = payload.txId.trim().lowercase()
        val normPeer = senderPubkey.trim().lowercase()
        if (normOwner.isEmpty() || normTx.isEmpty() || normPeer.isEmpty()) return list
        // Once a real payer has verified for this txId under this account, ignore further claims.
        if (list.any { !it.outgoing && it.safeOwner() == normOwner && it.txId == normTx && it.verifiedOnNetwork }) {
            return list
        }
        val relayOk = verifiedByRelay && !payload.pendingOffline && !payload.kaspaSigHex.isNullOrBlank()
        // Dedupe by (owner, txId, peer) so an unverified claim from peer A never blocks peer B.
        val existingIdx = list.indexOfFirst {
            !it.outgoing && it.safeOwner() == normOwner && it.txId == normTx && it.peerPubkey.equals(normPeer, ignoreCase = true)
        }
        val next = if (existingIdx >= 0) {
            val existing = list[existingIdx]
            // Never let a subsequent replay mutate or re-promote an already relay-verified or
            // definitively refuted entry.
            if (existing.verifiedByRelay || existing.relayRefuted) {
                list
            } else {
                val upgradeSig = existing.kaspaSigHex.isNullOrBlank() && !payload.kaspaSigHex.isNullOrBlank()
                val upgradePending = existing.pendingOffline && !payload.pendingOffline
                val upgradeRelay = relayOk
                if (upgradeSig || upgradePending || upgradeRelay) {
                    list.toMutableList().apply {
                        this[existingIdx] = existing.copy(
                            amountSompi = payload.amountSompi,
                            address = payload.address.trim().lowercase(),
                            timestampMs = maxOf(existing.timestampMs, timestampMs),
                            kaspaSigHex = payload.kaspaSigHex ?: existing.kaspaSigHex,
                            pendingOffline = if (upgradeRelay) false else (existing.pendingOffline && payload.pendingOffline),
                            verifiedByRelay = upgradeRelay,
                            relayRefuted = false
                        )
                    }
                } else {
                    list
                }
            }
        } else {
            list + ChatPaymentEntry(
                txId = normTx,
                peerPubkey = normPeer,
                outgoing = false,
                amountSompi = payload.amountSompi,
                address = payload.address.trim().lowercase(),
                timestampMs = timestampMs,
                dmSent = true,
                verifiedOnNetwork = false,
                kaspaSigHex = payload.kaspaSigHex,
                ownerPubkey = normOwner,
                pendingOffline = if (relayOk) false else payload.pendingOffline,
                verifiedByRelay = relayOk,
                relayRefuted = false
            )
        }
        return pruneEntries(next)
    }

    /**
     * Marks `(ownerPubkey, txId, verifiedPeerPubkey)` verified and atomically overwrites its
     * `amountSompi`, `address`, and `kaspaSigHex` with the network-verified values, while
     * superseding and removing any unverified claims for the same `txId` from other peers.
     */
    internal fun markIncomingVerifiedInList(
        list: List<ChatPaymentEntry>,
        ownerPubkey: String,
        txId: String,
        verifiedPeerPubkey: String,
        verifiedAmountSompi: Long,
        verifiedAddress: String,
        verifiedKaspaSigHex: String
    ): List<ChatPaymentEntry> {
        val normOwner = ownerPubkey.trim().lowercase()
        val normTx = txId.trim().lowercase()
        val normPeer = verifiedPeerPubkey.trim().lowercase()
        if (normOwner.isEmpty() || normTx.isEmpty() || normPeer.isEmpty() || verifiedAmountSompi <= 0L) return list
        val existingWinner = list.firstOrNull {
            !it.outgoing && it.safeOwner() == normOwner && it.txId == normTx && it.verifiedOnNetwork
        }
        if (existingWinner != null && !existingWinner.peerPubkey.equals(normPeer, ignoreCase = true)) {
            return list
        }
        return list.mapNotNull { entry ->
            if (!entry.outgoing && entry.safeOwner() == normOwner && entry.txId == normTx) {
                if (entry.peerPubkey.equals(normPeer, ignoreCase = true)) {
                    entry.copy(
                        amountSompi = verifiedAmountSompi,
                        address = verifiedAddress.trim().lowercase(),
                        kaspaSigHex = verifiedKaspaSigHex.trim().lowercase(),
                        verifiedOnNetwork = true,
                        verifiedByRelay = false,
                        relayRefuted = false,
                        pendingOffline = false
                    )
                } else {
                    null
                }
            } else {
                entry
            }
        }
    }

    /**
     * Promotes an existing signed, non-refuted incoming entry to `verifiedByRelay = true` when
     * direct Kaspa REST is unreachable on an online device and the DM carried a valid witness
     * quorum, atomically overwriting `amountSompi`, `address`, and `kaspaSigHex` with the
     * witness-verified values so an inflated earlier claim cannot inherit relay confirmation.
     */
    internal fun markIncomingRelayVerifiedInList(
        list: List<ChatPaymentEntry>,
        ownerPubkey: String,
        txId: String,
        peerPubkey: String,
        verifiedAmountSompi: Long,
        verifiedAddress: String,
        verifiedKaspaSigHex: String
    ): List<ChatPaymentEntry> {
        val normOwner = ownerPubkey.trim().lowercase()
        val normTx = txId.trim().lowercase()
        val normPeer = peerPubkey.trim().lowercase()
        val normAddr = verifiedAddress.trim().lowercase()
        val normSig = verifiedKaspaSigHex.trim().lowercase()
        if (normOwner.isEmpty() ||
            normTx.isEmpty() ||
            normPeer.isEmpty() ||
            verifiedAmountSompi !in 1L..KaspaUnit.MAX_TYPED_SOMPI ||
            !KaspaAddress.isValid(normAddr) ||
            normSig.isEmpty()
        ) {
            return list
        }
        return list.map { entry ->
            if (!entry.outgoing &&
                !entry.verifiedOnNetwork &&
                !entry.verifiedByRelay &&
                !entry.relayRefuted &&
                entry.safeOwner() == normOwner &&
                entry.txId == normTx &&
                entry.peerPubkey.equals(normPeer, ignoreCase = true)
            ) {
                entry.copy(
                    amountSompi = verifiedAmountSompi,
                    address = normAddr,
                    kaspaSigHex = normSig,
                    verifiedByRelay = true,
                    pendingOffline = false
                )
            } else {
                entry
            }
        }
    }

    /**
     * Clears `verifiedByRelay` and latches `relayRefuted = true` for `(ownerPubkey, txId, peerPubkey)`
     * when direct Kaspa REST definitively refutes the claim (e.g., invalid `kaspa_sig` against
     * resolved inputs, insufficient outputs to own address, or persistent HTTP 404). Never alters an
     * already directly verified entry.
     */
    internal fun revokeIncomingRelayVerificationInList(
        list: List<ChatPaymentEntry>,
        ownerPubkey: String,
        txId: String,
        peerPubkey: String
    ): List<ChatPaymentEntry> {
        val normOwner = ownerPubkey.trim().lowercase()
        val normTx = txId.trim().lowercase()
        val normPeer = peerPubkey.trim().lowercase()
        if (normOwner.isEmpty() || normTx.isEmpty() || normPeer.isEmpty()) return list
        return list.map { entry ->
            if (!entry.outgoing &&
                !entry.verifiedOnNetwork &&
                entry.safeOwner() == normOwner &&
                entry.txId == normTx &&
                entry.peerPubkey.equals(normPeer, ignoreCase = true)
            ) {
                entry.copy(verifiedByRelay = false, relayRefuted = true)
            } else {
                entry
            }
        }
    }

    /**
     * Bounds stored chat payment entries without ever losing unsent outgoing payment DMs:
     * 1. Enforces [maxIncomingPerPeer] incoming entries per `(ownerPubkey, peerPubkey)`, dropping
     *    oldest unverified incoming entries first.
     * 2. Enforces [maxTotal] overall, dropping oldest unverified incoming entries first, then oldest
     *    verified incoming or already-sent outgoing entries. Unsent outgoing entries (`outgoing && !dmSent`)
     *    are never evicted.
     */
    internal fun pruneEntries(
        list: List<ChatPaymentEntry>,
        maxTotal: Int = MAX_ENTRIES,
        maxIncomingPerPeer: Int = MAX_INCOMING_PER_PEER
    ): List<ChatPaymentEntry> {
        val dropPeerIndices = HashSet<Int>()
        val incomingByPeer = list.withIndex()
            .filter { !it.value.outgoing }
            .groupBy { Pair(it.value.safeOwner(), it.value.peerPubkey.lowercase()) }
        for ((_, group) in incomingByPeer) {
            if (group.size > maxIncomingPerPeer) {
                val excess = group.size - maxIncomingPerPeer
                group.sortedWith(
                    compareBy<IndexedValue<ChatPaymentEntry>>(
                        {
                            when {
                                it.value.verifiedOnNetwork -> 2
                                it.value.verifiedByRelay -> 1
                                else -> 0
                            }
                        },
                        { it.value.timestampMs },
                        { it.index }
                    )
                ).take(excess).forEach { dropPeerIndices.add(it.index) }
            }
        }
        val afterPeerCap = if (dropPeerIndices.isEmpty()) {
            list
        } else {
            list.filterIndexed { idx, _ -> idx !in dropPeerIndices }
        }
        if (afterPeerCap.size <= maxTotal) return afterPeerCap

        val toDrop = afterPeerCap.size - maxTotal
        val evictable = afterPeerCap.withIndex()
            .filter { !(it.value.outgoing && !it.value.dmSent) }
            .sortedWith(
                compareBy<IndexedValue<ChatPaymentEntry>>(
                    {
                        when {
                            it.value.outgoing || it.value.verifiedOnNetwork -> 2
                            it.value.verifiedByRelay -> 1
                            else -> 0
                        }
                    },
                    { it.value.timestampMs },
                    { it.index }
                )
            )
            .take(toDrop)
            .mapTo(HashSet()) { it.index }
        return if (evictable.isEmpty()) afterPeerCap else afterPeerCap.filterIndexed { idx, _ -> idx !in evictable }
    }

    private fun update(context: Context, transform: (List<ChatPaymentEntry>) -> List<ChatPaymentEntry>) {
        synchronized(lock) {
            val next = transform(_entries.value)
            _entries.value = next
            try {
                context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_ENTRIES, gson.toJson(next)).apply()
            } catch (_: Exception) {
            }
        }
    }
}

/**
 * Coordinates post-acceptance NIP-17 payment DM dispatch and receiver-side payer-proof verification.
 */
object ChatPaymentController {
    internal const val OFFLINE_NOTICE_BLE_STAGGER_MS = 750L
    internal val OFFLINE_NOTICE_RETRY_DELAYS_MS = longArrayOf(3_000L, 8_000L, 18_000L)
    internal const val UPGRADED_NOTICE_BLE_STAGGER_MS = 350L
    internal val UPGRADED_NOTICE_RETRY_DELAYS_MS = longArrayOf(3_000L, 8_000L)
    internal const val MAX_BLE_SUCCESS_CONFIRMATIONS = 2
    internal const val NEARBY_RECONNECT_NOTICE_COOLDOWN_MS = 30_000L
    internal const val MAX_RECONNECT_NOTICES_PER_PEER = 3
    private const val MAX_CACHED_VERIFIED_RECIPIENT_RECEIPTS = 64
    private const val MAX_RECONNECT_COOLDOWN_ENTRIES = 128
    internal const val GATEWAY_ACCEPT_RETRY_DELAY_MS = 5_200L
    private const val RECENT_GATEWAY_ACCEPT_TTL_MS = 5 * 60_000L
    private const val MAX_RECENT_GATEWAY_ACCEPTED_TXS = 128
    private const val MAX_GATEWAY_WAKE_RERUNS = 2

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dmLock = Any()
    private val inFlightDmTxIds = HashSet<String>()
    private val offlineNoticeLock = Any()
    private val activeOfflineNoticeJobs = HashMap<String, Job>()
    private val upgradedNoticeTxIds = LinkedHashSet<String>()
    private val verifiedRecipientReceiptsByTxId = LinkedHashMap<String, List<KaspaWitnessReceipt>>()
    private val lastReconnectNoticeAtMs = HashMap<String, Long>()
    private val verifyLock = Any()
    private val inFlightVerifyKeys = HashSet<String>()
    private val inFlightGatewayWakeTxIds = HashSet<String>()
    private val rerunGatewayWakeTxIds = HashSet<String>()
    private val lastFailedVerifyAtMs = HashMap<String, Long>()
    private val firstNotFoundAtMs = HashMap<String, Long>()
    private val recentGatewayAcceptedAtMs = HashMap<String, Long>()
    private val gatewayCooldownClearedKeys = HashSet<String>()
    private val pendingOfflineRetryUsedTxIds = LinkedHashSet<String>()
    private val chatPaymentRateLimiter = TipVerificationRateLimiter(
        KaspaTipReceiptVerifier.DEFAULT_MAX_CHECKS_PER_MINUTE
    )

    @Volatile
    internal var witnessClientOverrideForTests: KaspaWitnessClient? = null

    @Volatile
    internal var witnessPolicyOverrideForTests: KaspaWitnessPolicy? = null

    internal fun tryClaimDmSend(txId: String): Boolean {
        val norm = txId.trim().lowercase()
        if (norm.isEmpty()) return false
        return synchronized(dmLock) { inFlightDmTxIds.add(norm) }
    }

    internal fun releaseDmSendClaim(txId: String) {
        val norm = txId.trim().lowercase()
        synchronized(dmLock) { inFlightDmTxIds.remove(norm) }
    }

    internal fun clearForPanic() {
        scope.coroutineContext.cancelChildren()
        chatPaymentRateLimiter.reset()
        synchronized(dmLock) { inFlightDmTxIds.clear() }
        synchronized(offlineNoticeLock) {
            activeOfflineNoticeJobs.values.forEach { it.cancel() }
            activeOfflineNoticeJobs.clear()
            upgradedNoticeTxIds.clear()
            verifiedRecipientReceiptsByTxId.clear()
            lastReconnectNoticeAtMs.clear()
        }
        synchronized(verifyLock) {
            inFlightVerifyKeys.clear()
            inFlightGatewayWakeTxIds.clear()
            rerunGatewayWakeTxIds.clear()
            lastFailedVerifyAtMs.clear()
            firstNotFoundAtMs.clear()
            recentGatewayAcceptedAtMs.clear()
            gatewayCooldownClearedKeys.clear()
            pendingOfflineRetryUsedTxIds.clear()
        }
    }

    internal fun clearOtherOwners(
        keepOwnerPubkey: String,
        keepTxIds: Set<String>? = null
    ) {
        val normKeep = keepOwnerPubkey.trim().lowercase()
        if (normKeep.isEmpty()) {
            clearForPanic()
            return
        }
        val keepPrefix = "$normKeep:"
        val allowedTxIds = keepTxIds?.mapTo(HashSet()) { it.trim().lowercase() }
            ?: ChatPaymentStore.entries.value
                .asSequence()
                .filter { it.matchesOwner(normKeep) }
                .mapTo(HashSet()) { it.txId.lowercase() }
        val jobsToCancel = synchronized(offlineNoticeLock) {
            val stale = activeOfflineNoticeJobs.entries.filter { it.key !in allowedTxIds }.map { it.key to it.value }
            stale.forEach { (k, _) -> activeOfflineNoticeJobs.remove(k) }
            upgradedNoticeTxIds.removeAll { it !in allowedTxIds }
            verifiedRecipientReceiptsByTxId.keys.removeAll { it !in allowedTxIds }
            lastReconnectNoticeAtMs.keys.removeAll { key -> key.substringAfter(':', "") !in allowedTxIds }
            stale.map { it.second }
        }
        jobsToCancel.forEach { it.cancel() }
        synchronized(verifyLock) {
            lastFailedVerifyAtMs.keys.removeAll { !it.startsWith(keepPrefix) }
            firstNotFoundAtMs.keys.removeAll { !it.startsWith(keepPrefix) }
            recentGatewayAcceptedAtMs.keys.removeAll { it !in allowedTxIds }
            gatewayCooldownClearedKeys.removeAll { it !in allowedTxIds }
            pendingOfflineRetryUsedTxIds.removeAll { it !in allowedTxIds }
        }
    }

    internal fun resetRuntimeStateForTests() {
        scope.coroutineContext.cancelChildren()
        chatPaymentRateLimiter.reset()
        witnessClientOverrideForTests = null
        witnessPolicyOverrideForTests = null
        synchronized(dmLock) { inFlightDmTxIds.clear() }
        synchronized(offlineNoticeLock) {
            activeOfflineNoticeJobs.values.forEach { it.cancel() }
            activeOfflineNoticeJobs.clear()
            upgradedNoticeTxIds.clear()
            verifiedRecipientReceiptsByTxId.clear()
            lastReconnectNoticeAtMs.clear()
        }
        synchronized(verifyLock) {
            inFlightVerifyKeys.clear()
            inFlightGatewayWakeTxIds.clear()
            rerunGatewayWakeTxIds.clear()
            lastFailedVerifyAtMs.clear()
            firstNotFoundAtMs.clear()
            recentGatewayAcceptedAtMs.clear()
            gatewayCooldownClearedKeys.clear()
            pendingOfflineRetryUsedTxIds.clear()
        }
    }

    internal fun clearFailedVerifyCooldownForTx(txId: String) {
        val normTx = txId.trim().lowercase()
        if (normTx.isEmpty()) return
        val suffix = ":$normTx"
        synchronized(verifyLock) {
            lastFailedVerifyAtMs.keys.removeAll { it.endsWith(suffix) }
        }
    }

    private fun tryConsumeGatewayCooldownClear(normTx: String): Boolean = synchronized(verifyLock) {
        if (normTx in gatewayCooldownClearedKeys) {
            false
        } else {
            if (gatewayCooldownClearedKeys.size >= MAX_RECENT_GATEWAY_ACCEPTED_TXS) {
                gatewayCooldownClearedKeys.removeAll { it !in recentGatewayAcceptedAtMs }
            }
            gatewayCooldownClearedKeys.add(normTx)
            true
        }
    }

    internal fun recordGatewayAcceptedTx(txId: String, nowMs: Long = System.currentTimeMillis()) {
        val normTx = txId.trim().lowercase()
        if (normTx.isEmpty()) return
        synchronized(verifyLock) {
            val cutoff = nowMs - RECENT_GATEWAY_ACCEPT_TTL_MS
            val expired = recentGatewayAcceptedAtMs.entries.filter { it.value < cutoff }.map { it.key }
            expired.forEach {
                recentGatewayAcceptedAtMs.remove(it)
                gatewayCooldownClearedKeys.remove(it)
            }
            if (recentGatewayAcceptedAtMs.size >= MAX_RECENT_GATEWAY_ACCEPTED_TXS && normTx !in recentGatewayAcceptedAtMs) {
                val oldestKey = recentGatewayAcceptedAtMs.minByOrNull { it.value }?.key
                if (oldestKey != null) {
                    recentGatewayAcceptedAtMs.remove(oldestKey)
                    gatewayCooldownClearedKeys.remove(oldestKey)
                }
            }
            recentGatewayAcceptedAtMs[normTx] = nowMs
            // Allow one cooldown clear cycle for this newly recorded gateway acceptance.
            gatewayCooldownClearedKeys.remove(normTx)
        }
    }

    fun wasRecentlyAcceptedByGateway(txId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val normTx = txId.trim().lowercase()
        if (normTx.isEmpty()) return false
        return synchronized(verifyLock) {
            val acceptedAt = recentGatewayAcceptedAtMs[normTx] ?: return@synchronized false
            val age = nowMs - acceptedAt
            if (age > RECENT_GATEWAY_ACCEPT_TTL_MS) {
                recentGatewayAcceptedAtMs.remove(normTx)
                gatewayCooldownClearedKeys.remove(normTx)
                false
            } else {
                age >= 0L
            }
        }
    }

    private fun tryConsumePendingOfflineRetry(txId: String): Boolean {
        val normTx = txId.trim().lowercase()
        if (normTx.isEmpty()) return false
        return synchronized(verifyLock) {
            if (normTx in pendingOfflineRetryUsedTxIds) {
                false
            } else {
                if (pendingOfflineRetryUsedTxIds.size >= MAX_RECENT_GATEWAY_ACCEPTED_TXS) {
                    val iter = pendingOfflineRetryUsedTxIds.iterator()
                    if (iter.hasNext()) {
                        iter.next()
                        iter.remove()
                    }
                }
                pendingOfflineRetryUsedTxIds.add(normTx)
                true
            }
        }
    }

    /**
     * Checks whether [peerPubkey] is an accepted/known peer (not a pending message request)
     * before hitting Kaspa REST in background gateway-accepted wake paths.
     */
    internal fun isKnownPeerForVerification(
        ownerPubkey: String,
        peerPubkey: String,
        context: Context? = null
    ): Boolean {
        val normOwner = ownerPubkey.trim().lowercase()
        val normPeer = peerPubkey.trim().lowercase()
        if (normOwner.isEmpty() || normPeer.isEmpty()) return false
        val convKey = "nostr_${normPeer.take(16)}"
        val convId = runCatching {
            com.bitchat.android.services.ContactDirectory.canonicalConversationId(convKey)
        }.getOrDefault(convKey)
        if (com.bitchat.android.services.RequestGate.blocksReceipt(normPeer, convKey, convId)) {
            return false
        }
        val follows = FeedNetwork.follows.value.ifEmpty {
            context?.let { runCatching { FeedDatabase.getInstance(it.applicationContext).getFollows() }.getOrNull() }
                .orEmpty()
        }
        if (follows.any { it.equals(normPeer, ignoreCase = true) }) return true
        if (InboxPrefs.accepted.value.any {
                it.equals(normPeer, ignoreCase = true) || it.equals("acct:$normPeer", ignoreCase = true)
            }
        ) return true
        if (ChatPaymentStore.hasOutgoingTo(normOwner, normPeer)) return true
        val myNick = com.bitchat.android.services.AppStateStore.nickname.value
        if (myNick.isNotEmpty()) {
            val chats = com.bitchat.android.services.AppStateStore.privateMessages.value
            val hasWritten = (chats[convId].orEmpty() + chats[convKey].orEmpty())
                .any { it.sender == myNick }
            if (hasWritten) return true
        }
        return false
    }

    /**
     * Dispatches NIP-17 payment DMs for any outgoing chat payments whose ledger record has reached
     * ACCEPTED or CONFIRMED. Never sends before acceptance, signs `kaspa_sig` payer proof,
     * deduplicates concurrent sends per txId, scopes to the active account, and checks
     * that the active wallet address matches `record.fromAddress`.
     */
    fun syncAcceptedOutgoing(
        context: Context,
        payments: List<PaymentRecord>,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty()
    ) {
        val appCtx = context.applicationContext
        val normOwner = ownerPubkey.trim().lowercase()
        if (normOwner.isEmpty()) return
        ChatPaymentStore.load(appCtx)
        val pending = ChatPaymentStore.entries.value.filter {
            it.outgoing && !it.dmSent && it.matchesOwner(normOwner)
        }
        if (pending.isEmpty()) return

        val byTx = payments.associateBy { it.txId.trim().lowercase() }
        val accepted = pending.filter { entry ->
            val rec = byTx[entry.txId]
            rec != null && (rec.status == PaymentStatus.ACCEPTED || rec.status == PaymentStatus.CONFIRMED)
        }
        if (accepted.isEmpty()) return

        scope.launch {
            val senderIdentity = NostrIdentityBridge.getCurrentNostrIdentity(appCtx) ?: return@launch
            val senderPub = senderIdentity.publicKeyHex.trim().lowercase()
            if (senderPub != normOwner) return@launch
            // Sign in a non-suspend helper so DerivedWallet leaves scope before any network I/O.
            val signedEntries = signAcceptedBatch(appCtx, senderPub, accepted, byTx)
            if (signedEntries.isEmpty()) return@launch
            val relayManager = NostrRelayManager.getInstance(appCtx)
            for ((entry, rec, kaspaSig) in signedEntries) {
                if (!tryClaimDmSend(entry.txId)) continue
                try {
                    val alreadySent = ChatPaymentStore.entries.value.any {
                        it.outgoing && it.txId == entry.txId && it.matchesOwner(senderPub) && it.dmSent
                    }
                    if (alreadySent) continue
                    val witnessReceipts = fetchWitnessReceiptsIfOnline(
                        appCtx = appCtx,
                        txId = rec.txId,
                        toAddress = rec.toAddress,
                        amountSompi = rec.amountSompi
                    )
                    val activeNow = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                    if (activeNow != senderPub) continue
                    val extraTags = ChatPaymentProtocol.buildExtraTags(
                        txId = rec.txId,
                        amountSompi = rec.amountSompi,
                        address = rec.toAddress,
                        kaspaSigHex = kaspaSig,
                        witnessReceipts = witnessReceipts
                    )
                    val giftWraps = runCatching {
                        NostrProtocol.createPrivateMessageWithTags(
                            content = ChatPaymentProtocol.readableContent(rec.amountSompi),
                            recipientPubkey = entry.peerPubkey,
                            senderIdentity = senderIdentity,
                            extraTags = extraTags
                        )
                    }.getOrNull() ?: continue
                    giftWraps.forEach { ev ->
                        NostrRelayManager.registerPendingGiftWrap(ev.id)
                        FeedNetwork.enqueueExternalOutboxEvent(appCtx, ev)
                        deliverGiftWrapToVerifiedNearbyPeer(entry.peerPubkey, ev)
                        relayManager.sendEvent(ev)
                    }
                    ChatPaymentStore.markDmSent(appCtx, entry.txId, senderPub)
                    cancelOfflineNoticeState(entry.txId)
                } finally {
                    releaseDmSendClaim(entry.txId)
                }
            }
        }
    }

    private fun signAcceptedBatch(
        appCtx: Context,
        senderPub: String,
        accepted: List<ChatPaymentEntry>,
        byTx: Map<String, PaymentRecord>
    ): List<Triple<ChatPaymentEntry, PaymentRecord, String>> {
        val walletKey = FeedAccount.kaspaWalletKey(appCtx) ?: return emptyList()
        val signedEntries = ArrayList<Triple<ChatPaymentEntry, PaymentRecord, String>>(accepted.size)
        try {
            for (entry in accepted) {
                val rec = byTx[entry.txId] ?: continue
                if (!walletKey.address.equals(rec.fromAddress, ignoreCase = true)) continue
                val kaspaSig = runCatching {
                    ChatPaymentProtocol.signPayerProof(
                        senderPubkeyHex = senderPub,
                        recipientPubkeyHex = entry.peerPubkey,
                        txIdHex = rec.txId,
                        walletPrivateKey = walletKey.privateKey
                    )
                }.getOrNull() ?: continue
                signedEntries.add(Triple(entry, rec, kaspaSig))
            }
        } finally {
            walletKey.privateKey.fill(0)
        }
        return signedEntries
    }

    private suspend fun fetchWitnessReceiptsIfOnline(
        appCtx: Context,
        txId: String,
        toAddress: String,
        amountSompi: Long
    ): List<KaspaWitnessReceipt> {
        val overrideClient = witnessClientOverrideForTests
        if (overrideClient == null && !KaspaWalletGuard.isDeviceOnline(appCtx)) {
            return emptyList()
        }
        val client = overrideClient ?: OkHttpKaspaWitnessClient()
        val policy = witnessPolicyOverrideForTests ?: KaspaWitnessPolicy.DEFAULT
        return try {
            KaspaWitnessFetcher.fetchVerifiedQuorum(
                txId = txId,
                address = toAddress,
                expectedAmountSompi = amountSompi,
                client = client,
                policy = policy
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Pushes a recipient's NIP-17 kind-1059 gift wrap directly over the active verified-nearby
     * BLE/LAN link (`ACCOUNT_DOWNLINK_DM`, `allowMeshFallback = false`) so nearby offline peers
     * receive payment/tip notices in real time without waiting for relays.
     */
    internal fun deliverGiftWrapToVerifiedNearbyPeer(
        peerPubkeyHex: String,
        wrap: NostrEvent,
        nearbyPeersProvider: () -> List<GatewayService.VerifiedNearbyAccountPeer> = {
            GatewayService.shared.verifiedNearbyAccountPeers()
        },
        sendCarrier: (peerId: String, payload: ByteArray, allowMeshFallback: Boolean) -> Boolean = { pid, payload, allowFallback ->
            GatewayService.shared.sendCarrierToPeer(pid, payload, allowFallback)
        }
    ): Boolean {
        val targetPub = peerPubkeyHex.trim().lowercase()
        if (targetPub.length != 64) return false
        val peers = try {
            nearbyPeersProvider().filter { it.nostrPubkeyHex.trim().equals(targetPub, ignoreCase = true) }
        } catch (_: Exception) {
            emptyList()
        }
        if (peers.isEmpty()) return false
        val jsonBytes = wrap.toJsonString().toByteArray(Charsets.UTF_8)
        if (jsonBytes.isEmpty() || jsonBytes.size > NostrCarrierPacket.MAX_EVENT_JSON_BYTES) return false
        val payload = NostrCarrierPacket.forEvent(
            direction = NostrCarrierPacket.Direction.ACCOUNT_DOWNLINK_DM,
            eventJson = jsonBytes
        )?.encode() ?: return false
        var anyDelivered = false
        for (peer in peers) {
            val ok = try {
                sendCarrier(peer.peerId, payload, false)
            } catch (_: Exception) {
                false
            }
            if (ok) anyDelivered = true
        }
        return anyDelivered
    }

    private fun signSingleChatPayerProof(
        appCtx: Context,
        senderPub: String,
        recipientPub: String,
        txId: String,
        expectedFromAddress: String?
    ): String? {
        val walletKey = FeedAccount.kaspaWalletKey(appCtx) ?: return null
        return try {
            if (!expectedFromAddress.isNullOrBlank() &&
                !walletKey.address.equals(expectedFromAddress, ignoreCase = true)
            ) {
                null
            } else {
                runCatching {
                    ChatPaymentProtocol.signPayerProof(
                        senderPubkeyHex = senderPub,
                        recipientPubkeyHex = recipientPub,
                        txIdHex = txId,
                        walletPrivateKey = walletKey.privateKey
                    )
                }.getOrNull()
            }
        } finally {
            walletKey.privateKey.fill(0)
        }
    }

    private fun cancelOfflineNoticeState(txId: String) {
        val normTx = txId.trim().lowercase()
        if (normTx.isEmpty()) return
        val jobToCancel = synchronized(offlineNoticeLock) {
            upgradedNoticeTxIds.remove(normTx)
            verifiedRecipientReceiptsByTxId.remove(normTx)
            lastReconnectNoticeAtMs.keys.removeAll { it.endsWith(":$normTx") }
            activeOfflineNoticeJobs.remove(normTx)
        }
        jobToCancel?.cancel()
    }

    private fun launchTrackedOfflineNoticeJob(
        txId: String,
        skipIfUpgraded: Boolean = false,
        block: suspend () -> Unit
    ): Job? {
        val normTx = txId.trim().lowercase()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            block()
        }
        var skipped = false
        val previous = synchronized(offlineNoticeLock) {
            if (skipIfUpgraded && normTx in upgradedNoticeTxIds) {
                skipped = true
                null
            } else {
                activeOfflineNoticeJobs.put(normTx, job)
            }
        }
        if (skipped) {
            job.cancel()
            return null
        }
        previous?.cancel()
        job.invokeOnCompletion {
            synchronized(offlineNoticeLock) {
                if (activeOfflineNoticeJobs[normTx] === job) {
                    activeOfflineNoticeJobs.remove(normTx)
                }
            }
        }
        job.start()
        return job
    }

    private fun isOutgoingNoticeObsolete(
        ownerPubkey: String,
        txId: String,
        stopIfUpgraded: Boolean
    ): Boolean {
        val activeNow = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
        if (activeNow != ownerPubkey) return true
        val alreadySent = ChatPaymentStore.entries.value.any {
            it.outgoing && it.txId == txId && it.matchesOwner(ownerPubkey) && it.dmSent
        }
        if (alreadySent) return true
        if (stopIfUpgraded && synchronized(offlineNoticeLock) { txId in upgradedNoticeTxIds }) {
            return true
        }
        return false
    }

    /**
     * Pure testable retry/backoff driver for BLE-only offline payment notices.
     *
     * Because directed BLE GATT writes/notifications are unconfirmed and may collide with a
     * concurrent `0xB6`/`0xB7` handoff or arrive before a nearby peer completes its `0xE2` bind,
     * this helper staggers the first attempt and sends up to [maxSuccessfulSends] spaced copies
     * (retrying across [retryDelaysMs] if the peer is not yet nearby or transport returns false),
     * stopping early whenever [shouldStop] becomes true.
     */
    internal suspend fun deliverOfflineNoticeWithRetry(
        staggerDelayMs: Long,
        retryDelaysMs: LongArray = OFFLINE_NOTICE_RETRY_DELAYS_MS,
        maxSuccessfulSends: Int = MAX_BLE_SUCCESS_CONFIRMATIONS,
        shouldStop: () -> Boolean = { false },
        deliverAttempt: () -> Boolean,
        delayFn: (suspend (Long) -> Unit)? = null
    ): Int {
        val targetSuccesses = maxSuccessfulSends.coerceAtLeast(1)
        if (shouldStop()) return 0
        if (staggerDelayMs > 0L) {
            if (delayFn != null) delayFn(staggerDelayMs) else delay(staggerDelayMs)
        }
        var sentCount = 0
        for (attempt in 0..retryDelaysMs.size) {
            if (shouldStop()) break
            if (attempt > 0) {
                val waitMs = retryDelaysMs[attempt - 1]
                if (waitMs > 0L) {
                    if (delayFn != null) delayFn(waitMs) else delay(waitMs)
                }
                if (shouldStop()) break
            }
            val ok = try {
                deliverAttempt()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                false
            }
            if (ok) {
                sentCount++
                if (sentCount >= targetSuccesses) break
            }
        }
        return sentCount
    }

    /**
     * Filters a `0xB7` gateway witness receipt list down to distinct pinned-witness receipts
     * verified via BIP-340 Schnorr for the recipient's `(txId, recipientAddress, amountSompi)`.
     * Strips any sender change-output receipts so upgrading a BLE chat notice never leaks change.
     */
    internal fun filterVerifiedRecipientReceipts(
        receipts: List<KaspaWitnessReceipt>,
        txId: String,
        recipientAddress: String,
        amountSompi: Long,
        policy: KaspaWitnessPolicy = KaspaWitnessPolicy.DEFAULT
    ): List<KaspaWitnessReceipt> {
        val normTx = txId.trim().lowercase()
        val normAddr = recipientAddress.trim().lowercase()
        if (!KaspaWitnessReceiptCodec.isLowerHex64(normTx)) return emptyList()
        if (!KaspaAddress.isValid(normAddr)) return emptyList()
        if (amountSompi !in 1L..KaspaUnit.MAX_TYPED_SOMPI) return emptyList()
        val verifiedByWitness = LinkedHashMap<String, KaspaWitnessReceipt>()
        for (receipt in receipts.take(KaspaWitnessReceiptCodec.MAX_RECEIPTS_PER_PAYMENT)) {
            if (receipt.witnessPubkey !in policy.pinnedPubkeys) continue
            if (receipt.witnessPubkey in verifiedByWitness) continue
            if (!receipt.address.equals(normAddr, ignoreCase = true)) continue
            val ok = KaspaWitnessVerifier.verifySingleReceipt(
                receipt = receipt,
                expectedTxId = normTx,
                expectedAddress = normAddr,
                expectedAmountSompi = amountSompi,
                expectedWitnessPubkey = receipt.witnessPubkey
            )
            if (ok) {
                verifiedByWitness[receipt.witnessPubkey] = receipt
            }
        }
        return if (verifiedByWitness.size >= policy.requiredQuorum) {
            verifiedByWitness.values.toList()
        } else {
            emptyList()
        }
    }

    private fun buildSignedChatNoticeWraps(
        appCtx: Context,
        ownerPubkey: String,
        peerPubkey: String,
        txId: String,
        amountSompi: Long,
        toAddress: String,
        fromAddress: String?,
        pendingOffline: Boolean,
        witnessReceipts: List<KaspaWitnessReceipt> = emptyList(),
        isTipNotice: Boolean = false
    ): List<NostrEvent>? {
        val senderIdentity = NostrIdentityBridge.getCurrentNostrIdentity(appCtx) ?: return null
        val senderPub = senderIdentity.publicKeyHex.trim().lowercase()
        if (senderPub != ownerPubkey) return null
        val kaspaSig = signSingleChatPayerProof(
            appCtx = appCtx,
            senderPub = senderPub,
            recipientPub = peerPubkey,
            txId = txId,
            expectedFromAddress = fromAddress
        ) ?: return null
        val extraTags = ChatPaymentProtocol.buildExtraTags(
            txId = txId,
            amountSompi = amountSompi,
            address = toAddress,
            kaspaSigHex = kaspaSig,
            pendingOffline = pendingOffline,
            isTipNotice = isTipNotice,
            witnessReceipts = if (pendingOffline || isTipNotice) emptyList() else witnessReceipts
        )
        return runCatching {
            NostrProtocol.createPrivateMessageWithTags(
                content = ChatPaymentProtocol.readableContent(amountSompi),
                recipientPubkey = peerPubkey,
                senderIdentity = senderIdentity,
                extraTags = extraTags
            )
        }.getOrNull()
    }

    internal fun cacheVerifiedRecipientReceiptsForTx(
        txId: String,
        receipts: List<KaspaWitnessReceipt>
    ) {
        val normTx = txId.trim().lowercase()
        if (normTx.isEmpty() || receipts.isEmpty()) return
        synchronized(offlineNoticeLock) {
            verifiedRecipientReceiptsByTxId.remove(normTx)
            while (verifiedRecipientReceiptsByTxId.size >= MAX_CACHED_VERIFIED_RECIPIENT_RECEIPTS) {
                val it = verifiedRecipientReceiptsByTxId.entries.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                } else {
                    break
                }
            }
            verifiedRecipientReceiptsByTxId[normTx] = receipts
        }
    }

    internal fun markUpgradedNoticeLocked(normTx: String): Boolean {
        if (upgradedNoticeTxIds.size >= 256 && normTx !in upgradedNoticeTxIds) {
            val iter = upgradedNoticeTxIds.iterator()
            if (iter.hasNext()) {
                iter.next()
                iter.remove()
            }
        }
        return upgradedNoticeTxIds.add(normTx)
    }

    /**
     * Pure testable promotion decision for [notifyVerifiedNearbyOfflinePending]:
     * - Returns `null` if an upgraded notice was already launched for [txId] (caller must skip and
     *   must not cancel the active upgraded job).
     * - Returns a non-empty cached verified recipient receipt list (and marks [txId] upgraded) if
     *   `0xB7` witness verification arrived before `recordOutgoing` ran and cached receipts for [txId].
     * - Returns `emptyList()` for the normal `pendingOffline = true` path.
     */
    internal fun resolveOfflinePendingNoticeReceipts(
        txId: String,
        recipientAddress: String,
        amountSompi: Long,
        relayRefuted: Boolean = false
    ): List<KaspaWitnessReceipt>? {
        val normTx = txId.trim().lowercase()
        val normAddr = recipientAddress.trim().lowercase()
        if (normTx.isEmpty()) return null
        return synchronized(offlineNoticeLock) {
            if (normTx in upgradedNoticeTxIds) return@synchronized null
            if (relayRefuted) return@synchronized emptyList()
            val cached = verifiedRecipientReceiptsByTxId[normTx]
                ?.takeIf { list ->
                    list.isNotEmpty() && list.all {
                        it.txId == normTx &&
                            it.address.equals(normAddr, ignoreCase = true) &&
                            it.amountSompi >= amountSompi
                    }
                }
            if (cached != null) {
                markUpgradedNoticeLocked(normTx)
                cached
            } else {
                emptyList()
            }
        }
    }

    /**
     * BLE-only pending notice when an offline sender queues a `SIGNED_OFFLINE` in-chat `$KAS`
     * payment. Signs `kaspa_sig` once (immediately zeroing the wallet key copy), staggers past
     * the concurrent `0xB6` handoff, and retries with bounded backoff over verified-nearby BLE.
     * If `0xB7` witness receipts already verified and cached before `recordOutgoing` ran, promotes
     * immediately into the upgraded witness notice (`pendingOffline = false`) without ever cancelling
     * an already-active upgraded job. Never publishes unconfirmed offline transactions to Nostr relays
     * and never marks `dmSent = true` (canonical DM still sends via [syncAcceptedOutgoing] once Kaspa
     * accepts the transaction).
     */
    fun notifyVerifiedNearbyOfflinePending(
        context: Context,
        peerPubkey: String,
        record: PaymentRecord,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty(),
        staggerDelayMs: Long = OFFLINE_NOTICE_BLE_STAGGER_MS
    ) {
        val appCtx = context.applicationContext
        val normOwner = ownerPubkey.trim().lowercase()
        val normPeer = peerPubkey.trim().lowercase()
        val normTx = record.txId.trim().lowercase()
        if (normOwner.isEmpty() || normPeer.length != 64 || normPeer == normOwner || normTx.isEmpty()) return
        val promotedReceipts = resolveOfflinePendingNoticeReceipts(
            txId = normTx,
            recipientAddress = record.toAddress,
            amountSompi = record.amountSompi,
            relayRefuted = record.relayRefuted
        ) ?: return
        val sendUpgraded = promotedReceipts.isNotEmpty()
        launchTrackedOfflineNoticeJob(normTx, skipIfUpgraded = !sendUpgraded) {
            if (isOutgoingNoticeObsolete(normOwner, normTx, stopIfUpgraded = !sendUpgraded)) {
                return@launchTrackedOfflineNoticeJob
            }
            val giftWraps = buildSignedChatNoticeWraps(
                appCtx = appCtx,
                ownerPubkey = normOwner,
                peerPubkey = normPeer,
                txId = normTx,
                amountSompi = record.amountSompi,
                toAddress = record.toAddress,
                fromAddress = record.fromAddress,
                pendingOffline = !sendUpgraded,
                witnessReceipts = if (sendUpgraded) promotedReceipts else emptyList()
            ) ?: return@launchTrackedOfflineNoticeJob
            deliverOfflineNoticeWithRetry(
                staggerDelayMs = if (sendUpgraded) UPGRADED_NOTICE_BLE_STAGGER_MS else staggerDelayMs,
                retryDelaysMs = if (sendUpgraded) UPGRADED_NOTICE_RETRY_DELAYS_MS else OFFLINE_NOTICE_RETRY_DELAYS_MS,
                shouldStop = { isOutgoingNoticeObsolete(normOwner, normTx, stopIfUpgraded = !sendUpgraded) },
                deliverAttempt = {
                    var anyDelivered = false
                    for (ev in giftWraps) {
                        if (deliverGiftWrapToVerifiedNearbyPeer(normPeer, ev)) {
                            anyDelivered = true
                        }
                    }
                    anyDelivered
                }
            )
        }
    }

    /**
     * Triggered on the offline sender immediately after a `0xB7` gateway ack's witness receipt(s)
     * pass local BIP-340 Schnorr quorum verification. Verifies and caches strictly recipient-only
     * receipts first (so even if `0xB7` races ahead of `recordOutgoing`, `notifyVerifiedNearbyOfflinePending`
     * promotes cleanly), cancels any pending-offline retry loop for [record.txId], and sends an
     * upgraded BLE-only notice (`pendingOffline = false`) carrying recipient-only verified witness
     * receipts. Never publishes to public Nostr relays and never marks `dmSent = true`.
     */
    fun onOutgoingRelayWitnessVerified(
        context: Context,
        record: PaymentRecord,
        receipts: List<KaspaWitnessReceipt>,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty(),
        policy: KaspaWitnessPolicy = witnessPolicyOverrideForTests ?: KaspaWitnessPolicy.DEFAULT
    ) {
        val appCtx = context.applicationContext
        if (!FeedAccount.state.value.loaded) {
            runCatching { FeedAccount.ensureInit(appCtx) }
        }
        val normOwner = (ownerPubkey.trim().lowercase().ifEmpty {
            FeedAccount.state.value.publicKeyHex?.trim()?.lowercase().orEmpty()
        })
        val normTx = record.txId.trim().lowercase()
        if (normOwner.isEmpty() || normTx.isEmpty()) return

        val recipientReceipts = filterVerifiedRecipientReceipts(
            receipts = receipts,
            txId = normTx,
            recipientAddress = record.toAddress,
            amountSompi = record.amountSompi,
            policy = policy
        )
        if (recipientReceipts.isEmpty()) return

        // Cache verified recipient receipts BEFORE checking ChatPaymentStore so a fast 0xB7
        // arriving before recordOutgoing() still lets notifyVerifiedNearbyOfflinePending promote.
        cacheVerifiedRecipientReceiptsForTx(normTx, recipientReceipts)

        ChatPaymentStore.load(appCtx)
        val entry = ChatPaymentStore.entries.value.firstOrNull {
            it.outgoing && !it.dmSent && it.matchesOwner(normOwner) && it.txId == normTx
        } ?: return
        val normPeer = entry.peerPubkey.trim().lowercase()
        if (normPeer.length != 64 || normPeer == normOwner) return

        val shouldLaunch = synchronized(offlineNoticeLock) {
            markUpgradedNoticeLocked(normTx)
        }
        if (!shouldLaunch) return

        launchTrackedOfflineNoticeJob(normTx, skipIfUpgraded = false) {
            if (isOutgoingNoticeObsolete(normOwner, normTx, stopIfUpgraded = false)) {
                return@launchTrackedOfflineNoticeJob
            }
            val giftWraps = buildSignedChatNoticeWraps(
                appCtx = appCtx,
                ownerPubkey = normOwner,
                peerPubkey = normPeer,
                txId = normTx,
                amountSompi = record.amountSompi,
                toAddress = record.toAddress,
                fromAddress = record.fromAddress,
                pendingOffline = false,
                witnessReceipts = recipientReceipts
            ) ?: return@launchTrackedOfflineNoticeJob
            deliverOfflineNoticeWithRetry(
                staggerDelayMs = UPGRADED_NOTICE_BLE_STAGGER_MS,
                retryDelaysMs = UPGRADED_NOTICE_RETRY_DELAYS_MS,
                shouldStop = { isOutgoingNoticeObsolete(normOwner, normTx, stopIfUpgraded = false) },
                deliverAttempt = {
                    var anyDelivered = false
                    for (ev in giftWraps) {
                        if (deliverGiftWrapToVerifiedNearbyPeer(normPeer, ev)) {
                            anyDelivered = true
                        }
                    }
                    anyDelivered
                }
            )
        }
    }

    /**
     * Retries unsent offline BLE chat payment notices when [peerPubkeyHex] connects/re-binds as a
     * verified-nearby peer (throttled per `(peer, txId)` at [NEARBY_RECONNECT_NOTICE_COOLDOWN_MS]).
     * Attaches cached verified recipient witness receipts if the tx is already relay-verified;
     * otherwise re-sends the `pendingOffline = true` BLE notice. Never publishes to Nostr relays.
     */
    fun onVerifiedNearbyPeerConnected(
        context: Context,
        peerPubkeyHex: String,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty(),
        nowMs: Long = System.currentTimeMillis()
    ) {
        val appCtx = context.applicationContext
        val normPeer = peerPubkeyHex.trim().lowercase()
        if (normPeer.length != 64) return
        if (!FeedAccount.state.value.loaded) {
            runCatching { FeedAccount.ensureInit(appCtx) }
        }
        val normOwner = ownerPubkey.trim().lowercase().ifEmpty {
            FeedAccount.state.value.publicKeyHex?.trim()?.lowercase().orEmpty()
        }
        if (normOwner.isEmpty() || normPeer == normOwner) return

        ChatPaymentStore.load(appCtx)
        val pendingEntries = ChatPaymentStore.entries.value
            .asSequence()
            .filter {
                it.outgoing &&
                    !it.dmSent &&
                    it.matchesOwner(normOwner) &&
                    it.peerPubkey.equals(normPeer, ignoreCase = true)
            }
            .sortedByDescending { it.timestampMs }
            .take(MAX_RECONNECT_NOTICES_PER_PEER)
            .toList()
        if (pendingEntries.isEmpty()) return

        val livePaymentsByTx = runCatching {
            KaspaWalletRuntime.engine(appCtx).state.value.payments.associateBy { it.txId.lowercase() }
        }.getOrDefault(emptyMap())
        val db = runCatching { KaspaDatabase.getInstance(appCtx) }.getOrNull()

        for (entry in pendingEntries) {
            val normTx = entry.txId.lowercase()
            val record = livePaymentsByTx[normTx] ?: runCatching { db?.getPaymentByTxId(normTx) }.getOrNull() ?: continue
            if (record.status != PaymentStatus.SIGNED_OFFLINE) continue
            val cooldownKey = "$normPeer:$normTx"
            val cachedReceipts: List<KaspaWitnessReceipt> = synchronized<List<KaspaWitnessReceipt>?>(offlineNoticeLock) {
                val activeJob = activeOfflineNoticeJobs[normTx]
                if (activeJob != null && activeJob.isActive) return@synchronized null
                val lastAt = lastReconnectNoticeAtMs[cooldownKey]
                if (lastAt != null && nowMs - lastAt < NEARBY_RECONNECT_NOTICE_COOLDOWN_MS) {
                    return@synchronized null
                }
                if (lastReconnectNoticeAtMs.size >= MAX_RECONNECT_COOLDOWN_ENTRIES &&
                    cooldownKey !in lastReconnectNoticeAtMs
                ) {
                    val cutoff = nowMs - NEARBY_RECONNECT_NOTICE_COOLDOWN_MS
                    lastReconnectNoticeAtMs.entries.removeAll { it.value < cutoff }
                    if (lastReconnectNoticeAtMs.size >= MAX_RECONNECT_COOLDOWN_ENTRIES) {
                        val oldestKey = lastReconnectNoticeAtMs.entries.minByOrNull { it.value }?.key
                        if (oldestKey != null) lastReconnectNoticeAtMs.remove(oldestKey)
                    }
                }
                lastReconnectNoticeAtMs[cooldownKey] = nowMs
                val receipts = if (record.isRelayVerified) {
                    verifiedRecipientReceiptsByTxId[normTx].orEmpty()
                } else {
                    emptyList()
                }
                if (!record.isRelayVerified || receipts.isEmpty()) {
                    upgradedNoticeTxIds.remove(normTx)
                }
                receipts
            } ?: continue

            val sendUpgraded = record.isRelayVerified && cachedReceipts.isNotEmpty()
            launchTrackedOfflineNoticeJob(normTx, skipIfUpgraded = !sendUpgraded) {
                if (isOutgoingNoticeObsolete(normOwner, normTx, stopIfUpgraded = !sendUpgraded)) {
                    return@launchTrackedOfflineNoticeJob
                }
                val giftWraps = buildSignedChatNoticeWraps(
                    appCtx = appCtx,
                    ownerPubkey = normOwner,
                    peerPubkey = normPeer,
                    txId = normTx,
                    amountSompi = record.amountSompi,
                    toAddress = record.toAddress,
                    fromAddress = record.fromAddress,
                    pendingOffline = !sendUpgraded,
                    witnessReceipts = if (sendUpgraded) cachedReceipts else emptyList()
                ) ?: return@launchTrackedOfflineNoticeJob
                deliverOfflineNoticeWithRetry(
                    staggerDelayMs = if (sendUpgraded) UPGRADED_NOTICE_BLE_STAGGER_MS else OFFLINE_NOTICE_BLE_STAGGER_MS,
                    retryDelaysMs = if (sendUpgraded) UPGRADED_NOTICE_RETRY_DELAYS_MS else OFFLINE_NOTICE_RETRY_DELAYS_MS,
                    shouldStop = { isOutgoingNoticeObsolete(normOwner, normTx, stopIfUpgraded = !sendUpgraded) },
                    deliverAttempt = {
                        var anyDelivered = false
                        for (ev in giftWraps) {
                            if (deliverGiftWrapToVerifiedNearbyPeer(normPeer, ev)) {
                                anyDelivered = true
                            }
                        }
                        anyDelivered
                    }
                )
            }
        }
    }

    /**
     * Strictly BLE-only notice for a post/profile tip (`isTipNotice = true`) when the recipient is
     * currently verified nearby. Never publishes to Nostr relays (avoiding 48h replay and third-party
     * client DM spam; accepted online tips already publish canonical `kind 9736` receipts via
     * [FeedNetwork.recordTipSent]), never clutters 1-on-1 chat history, and never credits balance.
     */
    fun notifyVerifiedNearbyTip(
        context: Context,
        recipientPubkey: String,
        amountSompi: Long,
        txId: String,
        address: String,
        fromAddress: String?,
        pendingOffline: Boolean,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty(),
        staggerDelayMs: Long = if (pendingOffline) OFFLINE_NOTICE_BLE_STAGGER_MS else 0L
    ) {
        val appCtx = context.applicationContext
        val normOwner = ownerPubkey.trim().lowercase()
        val normRecipient = recipientPubkey.trim().lowercase()
        if (normOwner.isEmpty() || normRecipient.length != 64 || normRecipient == normOwner) return
        if (amountSompi <= 0L || txId.isBlank() || !KaspaAddress.isValid(address)) return
        scope.launch {
            val giftWraps = buildSignedChatNoticeWraps(
                appCtx = appCtx,
                ownerPubkey = normOwner,
                peerPubkey = normRecipient,
                txId = txId.trim().lowercase(),
                amountSompi = amountSompi,
                toAddress = address,
                fromAddress = fromAddress,
                pendingOffline = pendingOffline,
                isTipNotice = true
            ) ?: return@launch
            deliverOfflineNoticeWithRetry(
                staggerDelayMs = staggerDelayMs,
                retryDelaysMs = if (pendingOffline) OFFLINE_NOTICE_RETRY_DELAYS_MS else longArrayOf(2_000L),
                maxSuccessfulSends = if (pendingOffline) MAX_BLE_SUCCESS_CONFIRMATIONS else 1,
                shouldStop = {
                    FeedAccount.state.value.publicKeyHex?.trim()?.lowercase() != normOwner
                },
                deliverAttempt = {
                    var anyDelivered = false
                    for (ev in giftWraps) {
                        if (deliverGiftWrapToVerifiedNearbyPeer(normRecipient, ev)) {
                            anyDelivered = true
                        }
                    }
                    anyDelivered
                }
            )
        }
    }

    /**
     * Rate-limited, TTL-guarded, in-flight-deduped verification of a signed incoming chat payment.
     * Runs local validation BEFORE acquiring a shared rate-limiter token, and returns the verified amount in sompi
     * (or `null` on failure) so the stored entry cannot retain an inflated earlier claim.
     */
    internal suspend fun verifyIncomingNow(
        ownerPubkey: String,
        senderPubkey: String,
        ownWalletAddress: String?,
        payload: ChatPaymentTagPayload,
        api: KaspaApi,
        rateLimiter: TipVerificationRateLimiter = chatPaymentRateLimiter,
        onReachabilityError: ((Throwable) -> Unit)? = null,
        nowMs: () -> Long = System::currentTimeMillis
    ): Long? {
        val result = verifyIncomingNowDetailed(
            ownerPubkey = ownerPubkey,
            senderPubkey = senderPubkey,
            ownWalletAddress = ownWalletAddress,
            payload = payload,
            api = api,
            rateLimiter = rateLimiter,
            onReachabilityError = onReachabilityError,
            nowMs = nowMs
        )
        return (result as? DirectChatPaymentCheckResult.Verified)?.verifiedAmountSompi
    }

    internal suspend fun verifyIncomingNowDetailed(
        ownerPubkey: String,
        senderPubkey: String,
        ownWalletAddress: String?,
        payload: ChatPaymentTagPayload,
        api: KaspaApi,
        rateLimiter: TipVerificationRateLimiter = chatPaymentRateLimiter,
        onReachabilityError: ((Throwable) -> Unit)? = null,
        nowMs: () -> Long = System::currentTimeMillis,
        escalatePersistentNotFound: Boolean = false
    ): DirectChatPaymentCheckResult {
        val normOwner = ownerPubkey.trim().lowercase()
        val normSender = senderPubkey.trim().lowercase()
        val normTx = payload.txId.trim().lowercase()
        // Reject locally invalid payloads BEFORE acquiring any rate-limiter token.
        if (!ChatPaymentProtocol.isLocallyValidForVerification(payload, normSender, normOwner, ownWalletAddress)) {
            return DirectChatPaymentCheckResult.Unresolved
        }
        val verifyKey = "$normOwner:$normSender:$normTx"
        val now = nowMs()
        val acquired = synchronized(verifyLock) {
            if (verifyKey in inFlightVerifyKeys) return@synchronized false
            val lastFail = lastFailedVerifyAtMs[verifyKey]
            if (lastFail != null && now - lastFail < KaspaTipReceiptVerifier.FAILED_RECHECK_TTL_MS) {
                return@synchronized false
            }
            if (!rateLimiter.tryAcquire(now)) return@synchronized false
            inFlightVerifyKeys.add(verifyKey)
            true
        }
        if (!acquired) return DirectChatPaymentCheckResult.Unresolved
        return try {
            var sawReachabilityError = false
            val rawResult = ChatPaymentProtocol.verifyIncomingAgainstOwnAddressDetailed(
                payload = payload,
                senderPubkeyHex = normSender,
                recipientPubkeyHex = normOwner,
                ownWalletAddress = ownWalletAddress,
                api = api,
                onReachabilityError = { err ->
                    if (KaspaWalletEngine.isApiReachabilityError(err)) {
                        sawReachabilityError = true
                    }
                    onReachabilityError?.invoke(err)
                }
            )
            val finalResult: DirectChatPaymentCheckResult = synchronized(verifyLock) {
                val finishNow = nowMs()
                when (rawResult) {
                    is DirectChatPaymentCheckResult.Verified -> {
                        lastFailedVerifyAtMs.remove(verifyKey)
                        firstNotFoundAtMs.remove(verifyKey)
                        rawResult
                    }
                    is DirectChatPaymentCheckResult.Refuted -> {
                        firstNotFoundAtMs.remove(verifyKey)
                        recordFailedVerifyLocked(verifyKey, finishNow)
                        rawResult
                    }
                    is DirectChatPaymentCheckResult.NotFound -> {
                        recordFailedVerifyLocked(verifyKey, finishNow)
                        if (!escalatePersistentNotFound || payload.pendingOffline) {
                            DirectChatPaymentCheckResult.NotFound
                        } else {
                            val firstAt = firstNotFoundAtMs[verifyKey]
                            if (firstAt == null) {
                                if (firstNotFoundAtMs.size >= 256) {
                                    val oldestKey = firstNotFoundAtMs.minByOrNull { it.value }?.key
                                    if (oldestKey != null) firstNotFoundAtMs.remove(oldestKey)
                                }
                                firstNotFoundAtMs[verifyKey] = finishNow
                                DirectChatPaymentCheckResult.NotFound
                            } else if (finishNow - firstAt >= KaspaTipReceiptVerifier.FAILED_RECHECK_TTL_MS) {
                                firstNotFoundAtMs.remove(verifyKey)
                                DirectChatPaymentCheckResult.Refuted
                            } else {
                                DirectChatPaymentCheckResult.NotFound
                            }
                        }
                    }
                    is DirectChatPaymentCheckResult.Unresolved -> {
                        if (!sawReachabilityError) {
                            recordFailedVerifyLocked(verifyKey, finishNow)
                        }
                        rawResult
                    }
                }
            }
            finalResult
        } finally {
            synchronized(verifyLock) {
                inFlightVerifyKeys.remove(verifyKey)
            }
        }
    }

    private fun recordFailedVerifyLocked(verifyKey: String, now: Long) {
        if (lastFailedVerifyAtMs.size >= 256) {
            val cutoff = now - KaspaTipReceiptVerifier.FAILED_RECHECK_TTL_MS
            lastFailedVerifyAtMs.entries.removeAll { it.value < cutoff }
        }
        lastFailedVerifyAtMs[verifyKey] = now
    }

    /** Verifies a signed incoming chat payment DM against our own wallet address via Kaspa REST. */
    fun verifyIncomingEntry(
        context: Context,
        senderPubkey: String,
        payload: ChatPaymentTagPayload,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty(),
        allowRelayFallbackOnReachabilityError: Boolean = false
    ) {
        val sig = payload.kaspaSigHex?.trim()?.lowercase()
        if (sig.isNullOrBlank()) return
        val normOwner = ownerPubkey.trim().lowercase()
        val normSender = senderPubkey.trim().lowercase()
        if (normOwner.isEmpty() || normSender.isEmpty()) return
        val appCtx = context.applicationContext
        scope.launch {
            ChatPaymentStore.load(appCtx)
            val currentEntries = ChatPaymentStore.entries.value
            val alreadyVerified = currentEntries.any {
                !it.outgoing && it.safeOwner() == normOwner && it.txId == payload.txId.lowercase() && it.verifiedOnNetwork
            }
            if (alreadyVerified) return@launch
            val isCurrentlyRelayVerified = currentEntries.any {
                !it.outgoing &&
                    !it.verifiedOnNetwork &&
                    it.verifiedByRelay &&
                    it.safeOwner() == normOwner &&
                    it.txId == payload.txId.lowercase() &&
                    it.peerPubkey.equals(normSender, ignoreCase = true)
            }
            val ownAddr = FeedAccount.walletAddress(appCtx) ?: return@launch
            if (KaspaTipReceiptVerifier.apiOverrideForTests == null && !KaspaWalletGuard.isDeviceOnline(appCtx)) {
                return@launch
            }
            val api: KaspaApi = KaspaTipReceiptVerifier.apiOverrideForTests ?: OkHttpKaspaApiClient()
            var sawReachabilityError = false
            val result = verifyIncomingNowDetailed(
                ownerPubkey = normOwner,
                senderPubkey = normSender,
                ownWalletAddress = ownAddr,
                payload = payload,
                api = api,
                onReachabilityError = { err ->
                    if (KaspaWalletEngine.isApiReachabilityError(err)) {
                        sawReachabilityError = true
                        if (KaspaTipReceiptVerifier.apiOverrideForTests == null) {
                            KaspaWalletRuntime.reportReachabilityError(appCtx)
                        }
                    }
                },
                escalatePersistentNotFound = !payload.pendingOffline && isCurrentlyRelayVerified
            )
            when (result) {
                is DirectChatPaymentCheckResult.Verified -> {
                    val activeNow = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                    if (activeNow != normOwner) return@launch
                    ChatPaymentStore.markIncomingVerified(
                        context = appCtx,
                        txId = payload.txId,
                        verifiedPeerPubkey = normSender,
                        verifiedAmountSompi = result.verifiedAmountSompi,
                        verifiedAddress = payload.address,
                        verifiedKaspaSigHex = sig,
                        ownerPubkey = normOwner
                    )
                    runCatching { KaspaWalletRuntime.triggerEarlyPollIfOnline(appCtx, txId = null) }
                }
                is DirectChatPaymentCheckResult.Refuted -> {
                    val activeNow = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                    if (activeNow != normOwner) return@launch
                    ChatPaymentStore.revokeIncomingRelayVerification(
                        context = appCtx,
                        txId = payload.txId,
                        peerPubkey = normSender,
                        ownerPubkey = normOwner
                    )
                }
                is DirectChatPaymentCheckResult.NotFound -> {
                    if (payload.pendingOffline && tryConsumePendingOfflineRetry(payload.txId)) {
                        delay(GATEWAY_ACCEPT_RETRY_DELAY_MS)
                        val activeAfterDelay = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                        if (activeAfterDelay != normOwner) return@launch
                        val alreadyDone = ChatPaymentStore.entries.value.any {
                            !it.outgoing &&
                                it.safeOwner() == normOwner &&
                                it.txId == payload.txId.lowercase() &&
                                it.verifiedOnNetwork
                        }
                        if (alreadyDone) return@launch
                        if (KaspaTipReceiptVerifier.apiOverrideForTests == null && !KaspaWalletGuard.isDeviceOnline(appCtx)) {
                            return@launch
                        }
                        clearFailedVerifyCooldownForTx(payload.txId)
                        val retryResult = verifyIncomingNowDetailed(
                            ownerPubkey = normOwner,
                            senderPubkey = normSender,
                            ownWalletAddress = ownAddr,
                            payload = payload,
                            api = api,
                            onReachabilityError = { err ->
                                if (KaspaWalletEngine.isApiReachabilityError(err) &&
                                    KaspaTipReceiptVerifier.apiOverrideForTests == null
                                ) {
                                    KaspaWalletRuntime.reportReachabilityError(appCtx)
                                }
                            },
                            escalatePersistentNotFound = false
                        )
                        when (retryResult) {
                            is DirectChatPaymentCheckResult.Verified -> {
                                val activeNow = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                                if (activeNow == normOwner) {
                                    ChatPaymentStore.markIncomingVerified(
                                        context = appCtx,
                                        txId = payload.txId,
                                        verifiedPeerPubkey = normSender,
                                        verifiedAmountSompi = retryResult.verifiedAmountSompi,
                                        verifiedAddress = payload.address,
                                        verifiedKaspaSigHex = sig,
                                        ownerPubkey = normOwner
                                    )
                                    runCatching { KaspaWalletRuntime.triggerEarlyPollIfOnline(appCtx, txId = null) }
                                }
                            }
                            is DirectChatPaymentCheckResult.Refuted -> {
                                val activeNow = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                                if (activeNow == normOwner) {
                                    ChatPaymentStore.revokeIncomingRelayVerification(
                                        context = appCtx,
                                        txId = payload.txId,
                                        peerPubkey = normSender,
                                        ownerPubkey = normOwner
                                    )
                                }
                            }
                            is DirectChatPaymentCheckResult.NotFound,
                            is DirectChatPaymentCheckResult.Unresolved -> Unit
                        }
                    }
                }
                is DirectChatPaymentCheckResult.Unresolved -> {
                    if (sawReachabilityError && allowRelayFallbackOnReachabilityError && !payload.pendingOffline) {
                        val activeNow = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                        if (activeNow == normOwner) {
                            ChatPaymentStore.markIncomingRelayVerified(
                                context = appCtx,
                                txId = payload.txId,
                                peerPubkey = normSender,
                                verifiedAmountSompi = payload.amountSompi,
                                verifiedAddress = payload.address,
                                verifiedKaspaSigHex = sig,
                                ownerPubkey = normOwner
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Background sweep invoked on reconnect or when a request is accepted so known-peer
     * `verifiedByRelay` entries are upgraded to direct Kaspa verification (or refuted) even
     * without the user opening each individual chat thread.
     */
    fun reconcilePendingRelayVerified(
        context: Context,
        entries: List<ChatPaymentEntry>,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty()
    ) {
        val normOwner = ownerPubkey.trim().lowercase()
        if (normOwner.isEmpty()) return
        val appCtx = context.applicationContext
        if (KaspaTipReceiptVerifier.apiOverrideForTests == null && !KaspaWalletGuard.isDeviceOnline(appCtx)) {
            return
        }
        val candidates = pendingRelayReconcileCandidates(
            entries = entries,
            ownerPubkey = normOwner,
            isKnownPeer = { peer -> isKnownPeerForVerification(normOwner, peer, appCtx) }
        )
        for (entry in candidates) {
            verifyIncomingEntry(
                context = appCtx,
                senderPubkey = entry.peerPubkey,
                payload = ChatPaymentTagPayload(
                    txId = entry.txId,
                    amountSompi = entry.amountSompi,
                    address = entry.address,
                    kaspaSigHex = entry.kaspaSigHex,
                    pendingOffline = entry.pendingOffline
                ),
                ownerPubkey = normOwner
            )
        }
    }

    internal fun pendingRelayReconcileCandidates(
        entries: List<ChatPaymentEntry>,
        ownerPubkey: String,
        isKnownPeer: (peerPubkey: String) -> Boolean,
        maxPerPass: Int = 10
    ): List<ChatPaymentEntry> {
        val normOwner = ownerPubkey.trim().lowercase()
        if (normOwner.isEmpty() || maxPerPass <= 0) return emptyList()
        return entries
            .asSequence()
            .filter {
                !it.outgoing &&
                    !it.verifiedOnNetwork &&
                    it.verifiedByRelay &&
                    !it.relayRefuted &&
                    !it.kaspaSigHex.isNullOrBlank() &&
                    it.matchesOwner(normOwner) &&
                    isKnownPeer(it.peerPubkey)
            }
            .sortedByDescending { it.timestampMs }
            .take(maxPerPass)
            .toList()
    }

    /**
     * Pure testable core of [onGatewayKaspaTxAccepted] / [wakeGatewayAcceptedVerification]:
     * clears [lastFailedVerifyAtMs] at most once per recorded gateway acceptance for [txId],
     * verifies matching known-peer unverified signed incoming entries against Kaspa REST
     * immediately, and performs at most one delayed retry ([retryDelayMs]) if the REST indexer
     * has not yet indexed the transaction. Coalesces concurrent wake calls via [rerunGatewayWakeTxIds].
     * Never bypasses REST or payer-proof verification.
     */
    internal suspend fun verifyGatewayAcceptedEntriesNow(
        txId: String,
        ownerPubkey: String,
        ownWalletAddress: String?,
        entriesProvider: () -> List<ChatPaymentEntry>,
        api: KaspaApi,
        onVerified: (entry: ChatPaymentEntry, verifiedSompi: Long, sig: String) -> Unit,
        onRefuted: (entry: ChatPaymentEntry) -> Unit = {},
        rateLimiter: TipVerificationRateLimiter = chatPaymentRateLimiter,
        nowMs: () -> Long = System::currentTimeMillis,
        retryDelayMs: Long = GATEWAY_ACCEPT_RETRY_DELAY_MS,
        delayFn: (suspend (Long) -> Unit)? = null,
        isKnownPeer: (peerPubkey: String) -> Boolean = { isKnownPeerForVerification(ownerPubkey, it) }
    ): Boolean {
        val normTx = txId.trim().lowercase()
        val normOwner = ownerPubkey.trim().lowercase()
        if (normTx.isEmpty() || normOwner.isEmpty() || ownWalletAddress.isNullOrBlank()) return false
        val claimed = synchronized(verifyLock) {
            if (inFlightGatewayWakeTxIds.add(normTx)) {
                true
            } else {
                rerunGatewayWakeTxIds.add(normTx)
                false
            }
        }
        if (!claimed) return false
        var releasedInLoop = false
        try {
            fun matchingCandidates(): List<ChatPaymentEntry> {
                val current = entriesProvider()
                if (current.any { !it.outgoing && it.matchesOwner(normOwner) && it.txId == normTx && it.verifiedOnNetwork }) {
                    return emptyList()
                }
                return current.filter {
                    !it.outgoing &&
                        !it.verifiedOnNetwork &&
                        !it.relayRefuted &&
                        !it.kaspaSigHex.isNullOrBlank() &&
                        it.matchesOwner(normOwner) &&
                        it.txId == normTx &&
                        !ChatPaymentProtocol.targetsDifferentWallet(it.address, ownWalletAddress) &&
                        isKnownPeer(it.peerPubkey)
                }
            }

            suspend fun tryPass(clearCooldown: Boolean): Boolean {
                val candidates = matchingCandidates()
                if (candidates.isEmpty()) return false
                if (clearCooldown) {
                    clearFailedVerifyCooldownForTx(normTx)
                }
                for (entry in candidates) {
                    val sig = entry.kaspaSigHex?.trim()?.lowercase() ?: continue
                    val payload = ChatPaymentTagPayload(
                        txId = entry.txId,
                        amountSompi = entry.amountSompi,
                        address = entry.address,
                        kaspaSigHex = sig,
                        pendingOffline = entry.pendingOffline
                    )
                    when (
                        val result = verifyIncomingNowDetailed(
                            ownerPubkey = normOwner,
                            senderPubkey = entry.peerPubkey,
                            ownWalletAddress = ownWalletAddress,
                            payload = payload,
                            api = api,
                            rateLimiter = rateLimiter,
                            nowMs = nowMs,
                            escalatePersistentNotFound = !entry.pendingOffline && entry.verifiedByRelay
                        )
                    ) {
                        is DirectChatPaymentCheckResult.Verified -> {
                            onVerified(entry, result.verifiedAmountSompi, sig)
                            return true
                        }
                        is DirectChatPaymentCheckResult.Refuted -> {
                            onRefuted(entry)
                        }
                        is DirectChatPaymentCheckResult.NotFound,
                        is DirectChatPaymentCheckResult.Unresolved -> Unit
                    }
                }
                return false
            }

            var reruns = 0
            while (true) {
                val initialCandidates = matchingCandidates()
                if (initialCandidates.isNotEmpty()) {
                    val clearAllowed = tryConsumeGatewayCooldownClear(normTx)
                    if (tryPass(clearCooldown = clearAllowed)) return true
                    if (clearAllowed && matchingCandidates().isNotEmpty()) {
                        if (retryDelayMs > 0L) {
                            if (delayFn != null) delayFn(retryDelayMs) else delay(retryDelayMs)
                        }
                        if (tryPass(clearCooldown = true)) return true
                    }
                }
                val shouldRerun = synchronized(verifyLock) {
                    if (rerunGatewayWakeTxIds.remove(normTx) && reruns < MAX_GATEWAY_WAKE_RERUNS) {
                        reruns++
                        true
                    } else {
                        inFlightGatewayWakeTxIds.remove(normTx)
                        rerunGatewayWakeTxIds.remove(normTx)
                        releasedInLoop = true
                        false
                    }
                }
                if (!shouldRerun) return false
            }
        } finally {
            if (!releasedInLoop) {
                synchronized(verifyLock) {
                    inFlightGatewayWakeTxIds.remove(normTx)
                    rerunGatewayWakeTxIds.remove(normTx)
                }
            }
        }
    }

    /**
     * Best-effort hook triggered ONLY by this device's gateway after Kaspa REST returns
     * `accepted = true` (or idempotently already accepted). Records [txId] as recently accepted
     * by this gateway and triggers verification for matching known-peer incoming chat payment cards.
     * Never marks a payment verified without full Kaspa REST + `kaspa_sig` confirmation.
     */
    fun onGatewayKaspaTxAccepted(context: Context, txId: String) {
        val normTx = txId.trim().lowercase()
        if (normTx.isEmpty()) return
        recordGatewayAcceptedTx(normTx)
        wakeGatewayAcceptedVerification(context, normTx)
    }

    /**
     * Wakes verification for an incoming DM whose [txId] was recently accepted by this device's
     * gateway without refreshing the gateway-acceptance TTL or re-granting cooldown clears.
     */
    fun wakeGatewayAcceptedVerification(context: Context, txId: String) {
        val normTx = txId.trim().lowercase()
        if (normTx.isEmpty()) return
        val appCtx = context.applicationContext
        scope.launch {
            if (!FeedAccount.state.value.loaded) {
                runCatching { FeedAccount.ensureInit(appCtx) }
            }
            ChatPaymentStore.load(appCtx)
            if (InboxPrefs.accepted.value.isEmpty()) {
                InboxPrefs.load(appCtx)
            }
            val ownerPub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase().orEmpty()
            if (ownerPub.isEmpty()) return@launch
            val ownAddr = FeedAccount.walletAddress(appCtx) ?: return@launch
            val api: KaspaApi = KaspaTipReceiptVerifier.apiOverrideForTests ?: OkHttpKaspaApiClient()
            var markedVerified = false
            verifyGatewayAcceptedEntriesNow(
                txId = normTx,
                ownerPubkey = ownerPub,
                ownWalletAddress = ownAddr,
                entriesProvider = { ChatPaymentStore.entries.value },
                api = api,
                onVerified = { entry, verifiedSompi, sig ->
                    val activeNow = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                    if (activeNow == ownerPub) {
                        ChatPaymentStore.markIncomingVerified(
                            context = appCtx,
                            txId = entry.txId,
                            verifiedPeerPubkey = entry.peerPubkey,
                            verifiedAmountSompi = verifiedSompi,
                            verifiedAddress = entry.address,
                            verifiedKaspaSigHex = sig,
                            ownerPubkey = ownerPub
                        )
                        markedVerified = true
                    }
                },
                onRefuted = { entry ->
                    val activeNow = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                    if (activeNow == ownerPub) {
                        ChatPaymentStore.revokeIncomingRelayVerification(
                            context = appCtx,
                            txId = entry.txId,
                            peerPubkey = entry.peerPubkey,
                            ownerPubkey = ownerPub
                        )
                    }
                },
                isKnownPeer = { peer -> isKnownPeerForVerification(ownerPub, peer, appCtx) }
            )
            if (markedVerified) {
                runCatching { KaspaWalletRuntime.triggerEarlyPollIfOnline(appCtx, txId = null) }
            }
        }
    }
}

/** Pure timeline merger and detail builder for chat payment cards. */
object ChatPaymentTimeline {

    const val DEFAULT_VERIFIED_RELAY_NOTE = "Verified on Kaspa via relay"

    data class TimedItem(val timeMs: Long, val item: ChatItem)

    fun cardId(txId: String, outgoing: Boolean): String =
        if (outgoing) "pay_out:${txId.lowercase()}" else "pay_in:${txId.lowercase()}"

    private fun matchesOwnWallet(entryAddress: String, ownWalletAddress: String?): Boolean {
        val cleanOwn = ownWalletAddress?.trim()?.lowercase()?.takeIf { KaspaAddress.isValid(it) } ?: return false
        return entryAddress.trim().equals(cleanOwn, ignoreCase = true)
    }

    private fun isRelayVerified(
        entry: ChatPaymentEntry,
        ownWalletAddress: String?,
        isRequest: Boolean
    ): Boolean =
        !entry.verifiedOnNetwork &&
            entry.verifiedByRelay &&
            !entry.relayRefuted &&
            matchesOwnWallet(entry.address, ownWalletAddress) &&
            !entry.kaspaSigHex.isNullOrBlank() &&
            !isRequest

    private fun isOfflinePending(
        entry: ChatPaymentEntry,
        ownWalletAddress: String?,
        online: Boolean,
        isRequest: Boolean
    ): Boolean =
        !entry.verifiedOnNetwork &&
            !entry.relayRefuted &&
            !isRelayVerified(entry, ownWalletAddress, isRequest) &&
            matchesOwnWallet(entry.address, ownWalletAddress) &&
            !entry.kaspaSigHex.isNullOrBlank() &&
            !isRequest &&
            (entry.pendingOffline || !online)

    private fun incomingState(
        verifiedOnNetwork: Boolean,
        verifiedByRelay: Boolean,
        offlinePending: Boolean
    ): PaymentState = when {
        verifiedOnNetwork || verifiedByRelay -> PaymentState.CONFIRMED
        offlinePending -> PaymentState.SIGNED_WAITING
        else -> PaymentState.SENT
    }

    fun merge(
        bubbles: List<TimedItem>,
        entries: List<ChatPaymentEntry>,
        peerPubkey: String?,
        livePaymentsByTxId: Map<String, PaymentRecord>,
        peerFirstName: String,
        ownerPubkey: String?,
        ownWalletAddress: String? = null,
        online: Boolean = true,
        apiUnreachable: Boolean = false,
        isRequest: Boolean = false
    ): List<ChatItem> {
        if (peerPubkey.isNullOrBlank() || ownerPubkey.isNullOrBlank()) {
            return bubbles.sortedBy { it.timeMs }.map { it.item }
        }
        val normPeer = peerPubkey.trim().lowercase()
        val paymentItems = entries
            .asSequence()
            .filter { it.matchesOwner(ownerPubkey) && it.peerPubkey.equals(normPeer, ignoreCase = true) }
            .mapNotNull { entry ->
                if (entry.outgoing) {
                    val live = livePaymentsByTxId[entry.txId.lowercase()] ?: return@mapNotNull null
                    val payState = WalletHostLogic.paymentStateOf(live)
                    val relayVerified = live.isRelayVerified
                    TimedItem(
                        timeMs = live.createdAtMs,
                        item = ChatItem.Payment(
                            id = cardId(entry.txId, outgoing = true),
                            mine = true,
                            counterpartFirstName = peerFirstName,
                            amount = KaspaUnit.plain(live.amountSompi),
                            state = payState,
                            checkedOnNetwork = false,
                            verifiedByRelay = relayVerified,
                            apiUnreachable = WalletHostLogic.shouldShowOutageLineOnPaymentCard(
                                state = payState,
                                mine = true,
                                checkedOnNetwork = false,
                                sentToOtherWallet = false,
                                online = online,
                                apiUnreachable = apiUnreachable,
                                verifiedByRelay = relayVerified
                            ),
                            failedLine = WalletHostLogic.outgoingCardFailedLine(live)
                        )
                    )
                } else {
                    val relayVerified = isRelayVerified(
                        entry = entry,
                        ownWalletAddress = ownWalletAddress,
                        isRequest = isRequest
                    )
                    val otherWallet = !entry.verifiedOnNetwork && !relayVerified &&
                        ChatPaymentProtocol.targetsDifferentWallet(entry.address, ownWalletAddress)
                    val offlinePending = isOfflinePending(
                        entry = entry,
                        ownWalletAddress = ownWalletAddress,
                        online = online,
                        isRequest = isRequest
                    )
                    val payState = incomingState(entry.verifiedOnNetwork, relayVerified, offlinePending)
                    TimedItem(
                        timeMs = entry.timestampMs,
                        item = ChatItem.Payment(
                            id = cardId(entry.txId, outgoing = false),
                            mine = false,
                            counterpartFirstName = peerFirstName,
                            amount = KaspaUnit.plain(entry.amountSompi),
                            state = payState,
                            checkedOnNetwork = entry.verifiedOnNetwork,
                            verifiedByRelay = relayVerified,
                            sentToOtherWallet = otherWallet,
                            apiUnreachable = WalletHostLogic.shouldShowOutageLineOnPaymentCard(
                                state = payState,
                                mine = false,
                                checkedOnNetwork = entry.verifiedOnNetwork,
                                sentToOtherWallet = otherWallet,
                                online = online,
                                apiUnreachable = apiUnreachable,
                                verifiedByRelay = relayVerified
                            )
                        )
                    )
                }
            }
            .toList()
        return (bubbles + paymentItems).sortedBy { it.timeMs }.map { it.item }
    }

    fun incomingDetail(
        entry: ChatPaymentEntry,
        senderName: String,
        ownWalletAddress: String? = null,
        otherWalletNote: ((String) -> String)? = null,
        offlinePendingNote: String? = null,
        online: Boolean = true,
        isRequest: Boolean = false,
        verifiedRelayNote: String? = null,
        verifiedDirectNote: String? = null
    ): PaymentDetailUiState {
        val relayVerified = isRelayVerified(
            entry = entry,
            ownWalletAddress = ownWalletAddress,
            isRequest = isRequest
        )
        val otherWallet = !entry.verifiedOnNetwork && !relayVerified &&
            ChatPaymentProtocol.targetsDifferentWallet(entry.address, ownWalletAddress)
        val offlinePending = isOfflinePending(
            entry = entry,
            ownWalletAddress = ownWalletAddress,
            online = online,
            isRequest = isRequest
        )
        val note = when {
            entry.verifiedOnNetwork -> verifiedDirectNote
            relayVerified -> verifiedRelayNote ?: DEFAULT_VERIFIED_RELAY_NOTE
            otherWallet -> {
                val shortAddr = KaspaAddress.shortDisplay(entry.address)
                otherWalletNote?.invoke(shortAddr) ?: "Sent to another wallet ($shortAddr)"
            }
            offlinePending ->
                offlinePendingNote ?: "Final once confirmed on Kaspa."
            else -> null
        }
        val state = incomingState(entry.verifiedOnNetwork, relayVerified, offlinePending)
        return PaymentDetailUiState(
            title = "From $senderName",
            amountLabel = WalletHostLogic.formatSignedAmount(entry.amountSompi, outgoing = false),
            outgoing = false,
            state = state,
            txId = WalletHostLogic.formatShortTxId(entry.txId),
            canMakeNewPayment = false,
            failureDetail = null,
            statusNote = note,
            verifiedOnNetwork = entry.verifiedOnNetwork,
            verifiedByRelay = relayVerified
        )
    }
}
