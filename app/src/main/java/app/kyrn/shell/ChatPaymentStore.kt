package app.kyrn.shell

import android.content.Context
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedDatabase
import app.kyrn.feed.FeedNetwork
import app.kyrn.gateway.GatewayService
import app.kyrn.kaspa.ChatPaymentProtocol
import app.kyrn.kaspa.ChatPaymentTagPayload
import app.kyrn.kaspa.DirectChatPaymentCheckResult
import app.kyrn.kaspa.KaspaApi
import app.kyrn.kaspa.KaspaDatabase
import app.kyrn.kaspa.KaspaTipReceiptVerifier
import app.kyrn.kaspa.KaspaWalletEngine
import app.kyrn.kaspa.KaspaWalletGuard
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.kaspa.KaspaWitnessClient
import app.kyrn.kaspa.KaspaWitnessFetcher
import app.kyrn.kaspa.KaspaWitnessPolicy
import app.kyrn.kaspa.KaspaWitnessReceipt
import app.kyrn.kaspa.KaspaWitnessReceiptCodec
import app.kyrn.kaspa.KaspaWitnessVerifier
import app.kyrn.kaspa.OkHttpKaspaApiClient
import app.kyrn.kaspa.OkHttpKaspaWitnessClient
import app.kyrn.kaspa.PaymentRecord
import app.kyrn.kaspa.PaymentStatus
import app.kyrn.kaspa.TipVerificationRateLimiter
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.nostr.DmRecipientEntry
import app.kyrn.nostr.DmRecipientKind
import app.kyrn.nostr.DmRecipients
import app.kyrn.nostr.DmWrapKeys
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrIdentityBridge
import app.kyrn.nostr.Nip17Cipher
import app.kyrn.nostr.RelayPool
import app.kyrn.nostr.eventSigner
import app.kyrn.link.sync.LinkEnvelope
import app.kyrn.services.KyrnPrefs
import app.kyrn.ui.screens.chat.ChatItem
import app.kyrn.ui.screens.chat.PaymentState
import app.kyrn.ui.screens.wallet.PaymentDetailUiState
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
import app.kyrn.services.ChatStateHub
import app.kyrn.services.ContactStore
import app.kyrn.services.RequestGate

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
    @SerializedName("relayRefuted") val relayRefuted: Boolean = false,
    @SerializedName("refuted") val refuted: Boolean = false,
    @SerializedName("fromStranger") val fromStranger: Boolean = false,
    @SerializedName("hiddenInChat") val hiddenInChat: Boolean = false
) {
    @Suppress("USELESS_CAST", "SENSELESS_COMPARISON")
    fun hasTxId(): Boolean = (txId as String?).isNullOrBlank().not()

    @Suppress("USELESS_CAST")
    fun safeOwner(): String = ((ownerPubkey as String?) ?: "").trim().lowercase()

    fun matchesOwner(expectedOwnerPubkey: String?): Boolean {
        val normExpected = expectedOwnerPubkey?.trim()?.lowercase()
        val normOwn = safeOwner()
        if (normExpected.isNullOrEmpty() || normOwn.isEmpty()) return false
        return normOwn == normExpected
    }
}

object ChatPaymentStore {
    private const val KEY_ENTRIES = "entries"
    private const val KEY_ENTRIES_UNREADABLE = "entries_unreadable"
    const val MAX_ENTRIES = 200
    const val MAX_INCOMING_PER_PEER = 20

    private val lock = Any()
    private val gson = Gson()
    private val listType = object : TypeToken<List<ChatPaymentEntry>>() {}.type
    private val _entries = MutableStateFlow<List<ChatPaymentEntry>>(emptyList())
    val entries: StateFlow<List<ChatPaymentEntry>> = _entries.asStateFlow()

    @Volatile
    private var loaded = false

    @Volatile
    private var generation = 0L

    fun writeGeneration(): Long = generation

    private fun isWriteAllowedLocked(normOwner: String, expectedGeneration: Long?): Boolean {
        if (FeedAccount.state.value.wiping) return false
        if (expectedGeneration != null && generation != expectedGeneration) return false
        val state = FeedAccount.state.value
        if (state.loaded) {
            val active = state.publicKeyHex?.trim()?.lowercase()
            if (active != normOwner) return false
        }
        return true
    }

    private val pendingTransforms = mutableListOf<(List<ChatPaymentEntry>) -> List<ChatPaymentEntry>>()

    private var dropBackupsOnLoad = false

    fun load(context: Context) {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val raw = try {
                KyrnPrefs.chatPayments(context).getString(KEY_ENTRIES, null)
            } catch (_: Exception) {
                return
            }
            val decoded: List<ChatPaymentEntry>? = if (raw.isNullOrBlank()) {
                emptyList()
            } else {
                runCatching {
                    gson.fromJson<List<ChatPaymentEntry>>(raw, listType)
                        .filter { e -> val entry: ChatPaymentEntry? = e; entry != null && entry.hasTxId() }
                }.getOrNull()
            }
            if (decoded == null) {
                val backedUp = runCatching {
                    val prefs = KyrnPrefs.chatPayments(context)
                    val existing = prefs.all.filterKeys { it.startsWith(KEY_ENTRIES_UNREADABLE) }.values
                    if (raw in existing) {
                        true
                    } else {
                        val key = if (prefs.contains(KEY_ENTRIES_UNREADABLE)) {
                            "${KEY_ENTRIES_UNREADABLE}_${System.currentTimeMillis()}"
                        } else {
                            KEY_ENTRIES_UNREADABLE
                        }
                        prefs.edit().putString(key, raw).commit()
                    }
                }.getOrDefault(false)
                if (!backedUp) return
            }
            val parsed = decoded.orEmpty()
                .map { e ->
                    val safeOwner = e.safeOwner()
                    if (safeOwner == e.ownerPubkey) e else e.copy(ownerPubkey = safeOwner)
                }
            if (pendingTransforms.isEmpty()) {
                _entries.value = parsed
            } else {
                val replayed = pendingTransforms.fold(parsed) { acc, transform -> transform(acc) }
                pendingTransforms.clear()
                _entries.value = replayed
                runCatching {
                    KyrnPrefs.chatPayments(context)
                        .edit().putString(KEY_ENTRIES, gson.toJson(replayed)).apply()
                }
            }
            if (dropBackupsOnLoad) {
                dropBackupsOnLoad = false
                removeUnreadableBackups(context)
            }
            loaded = true
        }
    }

    private fun removeUnreadableBackups(context: Context) {
        runCatching {
            val prefs = KyrnPrefs.chatPayments(context)
            val keys = prefs.all.keys.filter { it.startsWith(KEY_ENTRIES_UNREADABLE) }
            if (keys.isNotEmpty()) {
                val editor = prefs.edit()
                keys.forEach { editor.remove(it) }
                editor.apply()
            }
        }
    }

    fun recordOutgoing(
        context: Context,
        peerPubkey: String,
        record: PaymentRecord,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty(),
        expectedGeneration: Long? = null
    ) {
        val normOwner = ownerPubkey.trim().lowercase()
        if (normOwner.isEmpty()) return
        load(context)
        update(context, allowed = { isWriteAllowedLocked(normOwner, expectedGeneration) }) { list ->
            recordOutgoingInList(list, normOwner, peerPubkey, record)
        }
    }

    fun markDmSent(
        context: Context,
        txId: String,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty(),
        expectedGeneration: Long? = null
    ) {
        load(context)
        val normTx = txId.trim().lowercase()
        val normOwner = ownerPubkey.trim().lowercase()
        if (normTx.isEmpty() || normOwner.isEmpty()) return
        update(context, allowed = { isWriteAllowedLocked(normOwner, expectedGeneration) }) { list ->
            list.mapNotNull {
                if (it.txId == normTx && it.outgoing && it.safeOwner() == normOwner) {
                    if (it.hiddenInChat) null else it.copy(dmSent = true)
                } else {
                    it
                }
            }
        }
    }

    fun dropHiddenTerminalOutgoing(
        context: Context,
        txIds: Collection<String>,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty(),
        expectedGeneration: Long? = null
    ) {
        val normOwner = ownerPubkey.trim().lowercase()
        val normIds = txIds.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        if (normOwner.isEmpty() || normIds.isEmpty()) return
        load(context)
        update(context, allowed = { isWriteAllowedLocked(normOwner, expectedGeneration) }) { list ->
            list.filterNot {
                it.outgoing && !it.dmSent && it.hiddenInChat && it.safeOwner() == normOwner && it.txId in normIds
            }
        }
    }

    fun recordIncoming(
        context: Context,
        senderPubkey: String,
        payload: ChatPaymentTagPayload,
        timestampMs: Long,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty(),
        verifiedByRelay: Boolean = false,
        fromStranger: Boolean = false,
        receivedAtMs: Long = System.currentTimeMillis(),
        expectedGeneration: Long? = null
    ): Boolean {
        val normOwner = ownerPubkey.trim().lowercase()
        if (normOwner.isEmpty()) return false
        load(context)
        var addedNew = false
        val ranLoaded = update(context, allowed = { isWriteAllowedLocked(normOwner, expectedGeneration) }) { list ->
            val (next, added) = recordIncomingWithResult(
                list = list,
                ownerPubkey = normOwner,
                senderPubkey = senderPubkey,
                payload = payload,
                timestampMs = timestampMs,
                verifiedByRelay = verifiedByRelay,
                fromStranger = fromStranger,
                receivedAtMs = receivedAtMs
            )
            addedNew = added
            next
        }
        return addedNew && ranLoaded
    }

    internal fun recordIncomingWithResult(
        list: List<ChatPaymentEntry>,
        ownerPubkey: String,
        senderPubkey: String,
        payload: ChatPaymentTagPayload,
        timestampMs: Long,
        verifiedByRelay: Boolean = false,
        fromStranger: Boolean = false,
        receivedAtMs: Long = System.currentTimeMillis()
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
            verifiedByRelay = verifiedByRelay,
            fromStranger = fromStranger,
            receivedAtMs = receivedAtMs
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
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty(),
        expectedGeneration: Long? = null
    ) {
        val normOwner = ownerPubkey.trim().lowercase()
        if (normOwner.isEmpty()) return
        load(context)
        update(context, allowed = { isWriteAllowedLocked(normOwner, expectedGeneration) }) { list ->
            markIncomingVerifiedInList(
                list = list,
                ownerPubkey = normOwner,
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
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty(),
        expectedGeneration: Long? = null
    ) {
        val normOwner = ownerPubkey.trim().lowercase()
        if (normOwner.isEmpty()) return
        load(context)
        update(context, allowed = { isWriteAllowedLocked(normOwner, expectedGeneration) }) { list ->
            markIncomingRelayVerifiedInList(
                list = list,
                ownerPubkey = normOwner,
                txId = txId,
                peerPubkey = peerPubkey,
                verifiedAmountSompi = verifiedAmountSompi,
                verifiedAddress = verifiedAddress,
                verifiedKaspaSigHex = verifiedKaspaSigHex
            )
        }
    }

    fun markIncomingRefuted(
        context: Context,
        txId: String,
        peerPubkey: String,
        ownerPubkey: String,
        expectedGeneration: Long? = null
    ) {
        val normOwner = ownerPubkey.trim().lowercase()
        if (normOwner.isEmpty()) return
        load(context)
        update(context, allowed = { isWriteAllowedLocked(normOwner, expectedGeneration) }) { list ->
            markIncomingRefutedInList(
                list = list,
                ownerPubkey = normOwner,
                txId = txId,
                peerPubkey = peerPubkey
            )
        }
    }

    fun revokeIncomingRelayVerification(
        context: Context,
        txId: String,
        peerPubkey: String,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty(),
        expectedGeneration: Long? = null
    ) {
        val normOwner = ownerPubkey.trim().lowercase()
        if (normOwner.isEmpty()) return
        load(context)
        update(context, allowed = { isWriteAllowedLocked(normOwner, expectedGeneration) }) { list ->
            revokeIncomingRelayVerificationInList(
                list = list,
                ownerPubkey = normOwner,
                txId = txId,
                peerPubkey = peerPubkey
            )
        }
    }

    fun incomingTombstoneId(peerPubkey: String, txId: String): String =
        "kaspa_pay:${peerPubkey.trim().lowercase()}:${txId.trim().lowercase()}"

    fun removePeer(
        context: Context,
        peerPubkey: String,
        ownerPubkey: String = FeedAccount.state.value.publicKeyHex.orEmpty()
    ) {
        load(context)
        val normPeer = peerPubkey.trim().lowercase()
        val normOwner = ownerPubkey.trim().lowercase()
        if (normPeer.isEmpty() || normOwner.isEmpty()) return
        val tombstones = LinkedHashSet<String>()
        update(context) { list ->
            list.forEach { entry ->
                if (!entry.outgoing && entry.safeOwner() == normOwner && entry.peerPubkey.equals(normPeer, ignoreCase = true)) {
                    tombstones.add(incomingTombstoneId(entry.peerPubkey, entry.txId))
                }
            }
            removePeerFromChatInList(list, normOwner, normPeer)
        }
        if (tombstones.isNotEmpty()) {
            runCatching {
                app.kyrn.services.ChatStore.getInstance(context).recordDeletedTombstones(tombstones, owner = normOwner)
            }
        }
        BaseChatPaymentStore.removePeer(context, normPeer, normOwner)
    }

    internal fun removePeerFromChatInList(
        list: List<ChatPaymentEntry>,
        ownerPubkey: String,
        peerPubkey: String
    ): List<ChatPaymentEntry> {
        val normPeer = peerPubkey.trim().lowercase()
        val normOwner = ownerPubkey.trim().lowercase()
        if (normPeer.isEmpty() || normOwner.isEmpty()) return list
        return list.mapNotNull { entry ->
            if (entry.safeOwner() != normOwner || !entry.peerPubkey.equals(normPeer, ignoreCase = true)) {
                entry
            } else if (!entry.outgoing || entry.dmSent) {
                null
            } else {
                entry.copy(hiddenInChat = true)
            }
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
            it.outgoing && !it.hiddenInChat && it.matchesOwner(ownerPubkey) && it.peerPubkey.equals(normPeer, ignoreCase = true)
        }
    }

    fun clearOtherOwners(context: Context, keepOwnerPubkey: String) {
        val normKeep = keepOwnerPubkey.trim().lowercase()
        if (normKeep.isEmpty()) {
            clear(context)
            return
        }
        load(context)
        synchronized(lock) {
            generation++
            val ranLoaded = update(context) { list -> clearOtherOwnersInList(list, normKeep) }
            if (ranLoaded) {
                removeUnreadableBackups(context)
            } else {
                dropBackupsOnLoad = true
            }
        }
        ChatPaymentController.clearOtherOwners(normKeep)
        BaseChatPaymentStore.clearOtherOwners(context, normKeep)
    }

    internal fun clearOtherOwnersInList(
        list: List<ChatPaymentEntry>,
        keepOwnerPubkey: String
    ): List<ChatPaymentEntry> {
        val normKeep = keepOwnerPubkey.trim().lowercase()
        if (normKeep.isEmpty()) return emptyList()
        return list.filter { it.matchesOwner(normKeep) }
    }

    internal fun resetLoadedForTests() {
        synchronized(lock) {
            _entries.value = emptyList()
            pendingTransforms.clear()
            dropBackupsOnLoad = false
            loaded = false
        }
    }

    fun clear(context: Context): Boolean {
        val cleared = synchronized(lock) {
            generation++
            _entries.value = emptyList()
            pendingTransforms.clear()
            dropBackupsOnLoad = false
            loaded = true
            BaseChatPaymentStore.clearSharedFile {
                try {
                    KyrnPrefs.clearFile(context, KyrnPrefs.CHAT_PAYMENTS)
                } catch (_: Exception) {
                    false
                }
            }
        }
        ChatPaymentController.clearForPanic()
        return cleared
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
        verifiedByRelay: Boolean = false,
        fromStranger: Boolean = false,
        receivedAtMs: Long = System.currentTimeMillis()
    ): List<ChatPaymentEntry> {
        val normOwner = ownerPubkey.trim().lowercase()
        val normTx = payload.txId.trim().lowercase()
        val normPeer = senderPubkey.trim().lowercase()
        if (normOwner.isEmpty() || normTx.isEmpty() || normPeer.isEmpty()) return list
        if (list.any { !it.outgoing && it.safeOwner() == normOwner && it.txId == normTx && it.verifiedOnNetwork }) {
            return list
        }
        val clampedTs = minOf(timestampMs, receivedAtMs)
        val relayOk = verifiedByRelay && !payload.pendingOffline && !payload.kaspaSigHex.isNullOrBlank()
        val existingIdx = list.indexOfFirst {
            !it.outgoing && it.safeOwner() == normOwner && it.txId == normTx && it.peerPubkey.equals(normPeer, ignoreCase = true)
        }
        val next = if (existingIdx >= 0) {
            val existing = list[existingIdx]
            if (existing.verifiedByRelay || existing.relayRefuted) {
                list
            } else {
                val upgradeSig = existing.kaspaSigHex.isNullOrBlank() && !payload.kaspaSigHex.isNullOrBlank()
                val upgradePending = existing.pendingOffline && !payload.pendingOffline
                val upgradeRelay = relayOk && !existing.refuted
                if (upgradeSig || upgradePending || upgradeRelay) {
                    list.toMutableList().apply {
                        this[existingIdx] = existing.copy(
                            amountSompi = payload.amountSompi,
                            address = payload.address.trim().lowercase(),
                            timestampMs = maxOf(existing.timestampMs, clampedTs),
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
                timestampMs = clampedTs,
                dmSent = true,
                verifiedOnNetwork = false,
                kaspaSigHex = payload.kaspaSigHex,
                ownerPubkey = normOwner,
                pendingOffline = if (relayOk) false else payload.pendingOffline,
                verifiedByRelay = relayOk,
                relayRefuted = false,
                fromStranger = fromStranger
            )
        }
        return pruneEntries(next)
    }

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
                        refuted = false,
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
                !entry.refuted &&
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
                entry.copy(verifiedByRelay = false, relayRefuted = true, refuted = true)
            } else {
                entry
            }
        }
    }

    internal fun markIncomingRefutedInList(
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
                !entry.refuted &&
                entry.safeOwner() == normOwner &&
                entry.txId == normTx &&
                entry.peerPubkey.equals(normPeer, ignoreCase = true)
            ) {
                entry.copy(refuted = true)
            } else {
                entry
            }
        }
    }

    private const val MAX_PROTECTED_CONTACT_UNCHECKED = 8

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
                val protectedNewestIdx = if (maxIncomingPerPeer >= 2) {
                    group.filter {
                        !it.value.verifiedOnNetwork && !it.value.refuted && !it.value.relayRefuted && !it.value.fromStranger
                    }.maxWithOrNull(compareBy<IndexedValue<ChatPaymentEntry>>({ it.value.timestampMs }, { it.index }))
                        ?.index
                } else null
                group.sortedWith(
                    compareBy<IndexedValue<ChatPaymentEntry>>(
                        {
                            when {
                                it.value.refuted || it.value.relayRefuted -> 0
                                !it.value.verifiedOnNetwork && !it.value.verifiedByRelay && it.value.fromStranger -> 1
                                !it.value.verifiedOnNetwork && !it.value.verifiedByRelay && it.index != protectedNewestIdx -> 2
                                !it.value.verifiedOnNetwork && it.value.verifiedByRelay && it.index != protectedNewestIdx -> 3
                                it.value.verifiedOnNetwork -> 4
                                else -> 5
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
        val protectedBudget = minOf(MAX_PROTECTED_CONTACT_UNCHECKED, (maxTotal - 1).coerceAtLeast(0))
        val protectedIndices = if (protectedBudget > 0) {
            afterPeerCap.withIndex()
                .filter {
                    !it.value.outgoing && !it.value.verifiedOnNetwork &&
                        !it.value.refuted && !it.value.relayRefuted && !it.value.fromStranger
                }
                .groupBy { Pair(it.value.safeOwner(), it.value.peerPubkey.lowercase()) }
                .values
                .mapNotNull { g ->
                    g.maxWithOrNull(compareBy<IndexedValue<ChatPaymentEntry>>({ it.value.timestampMs }, { it.index }))
                }
                .sortedWith(compareByDescending<IndexedValue<ChatPaymentEntry>>({ it.value.timestampMs }).thenByDescending { it.index })
                .take(protectedBudget)
                .mapTo(HashSet()) { it.index }
        } else {
            emptySet()
        }
        val evictable = afterPeerCap.withIndex()
            .filter { !(it.value.outgoing && !it.value.dmSent && !it.value.hiddenInChat) }
            .sortedWith(
                compareBy<IndexedValue<ChatPaymentEntry>>(
                    {
                        when {
                            !it.value.outgoing && (it.value.refuted || it.value.relayRefuted) -> 0
                            !it.value.outgoing && !it.value.verifiedOnNetwork && !it.value.verifiedByRelay && it.value.fromStranger -> 1
                            it.value.outgoing && !it.value.dmSent && it.value.hiddenInChat -> 2
                            !it.value.outgoing && !it.value.verifiedOnNetwork && !it.value.verifiedByRelay && it.index !in protectedIndices -> 3
                            !it.value.outgoing && !it.value.verifiedOnNetwork && it.value.verifiedByRelay && it.index !in protectedIndices -> 4
                            it.value.outgoing || it.value.verifiedOnNetwork -> 5
                            else -> 6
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

    private fun update(
        context: Context,
        allowed: () -> Boolean = { true },
        transform: (List<ChatPaymentEntry>) -> List<ChatPaymentEntry>
    ): Boolean {
        synchronized(lock) {
            if (!allowed()) return false
            load(context)
            if (!allowed()) return false
            val next = transform(_entries.value)
            _entries.value = next
            if (!loaded) {
                pendingTransforms += transform
                return false
            }
            try {
                KyrnPrefs.chatPayments(context)
                    .edit().putString(KEY_ENTRIES, gson.toJson(next)).apply()
            } catch (_: Exception) {
            }
            return true
        }
    }
}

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
    private const val NOTICE_EXTRA_RELAY_RELEASE_MS = 90_000L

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
            ContactStore.canonicalConversationId(convKey)
        }.getOrDefault(convKey)
        if (RequestGate.blocksReceipt(normPeer, convKey, convId)) {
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
        val myNick = ChatStateHub.nickname.value
        if (myNick.isNotEmpty()) {
            val chats = ChatStateHub.privateMessages.value
            val hasWritten = (chats[convId].orEmpty() + chats[convKey].orEmpty())
                .any { it.sender == myNick }
            if (hasWritten) return true
        }
        return false
    }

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
        val hiddenFailed = pending.filter { entry ->
            val st = byTx[entry.txId]?.status
            entry.hiddenInChat && (st == PaymentStatus.FAILED || st == PaymentStatus.EXPIRED)
        }.map { it.txId }
        if (hiddenFailed.isNotEmpty()) {
            ChatPaymentStore.dropHiddenTerminalOutgoing(appCtx, hiddenFailed, normOwner)
        }
        val accepted = pending.filter { entry ->
            val rec = byTx[entry.txId]
            rec != null && (rec.status == PaymentStatus.ACCEPTED || rec.status == PaymentStatus.CONFIRMED)
        }
        if (accepted.isEmpty()) return

        val writeGen = ChatPaymentStore.writeGeneration()
        scope.launch {
            val senderIdentity = NostrIdentityBridge.getCurrentNostrIdentity(appCtx) ?: return@launch
            val senderPub = senderIdentity.publicKeyHex.trim().lowercase()
            if (senderPub != normOwner) return@launch
            val relayManager = RelayPool.getInstance(appCtx)
            val recipientsByTx = LinkedHashMap<String, DmRecipientEntry>(accepted.size)
            for (entry in accepted) {
                recipientsByTx[entry.txId] = noticeRecipient(appCtx, entry.peerPubkey, relayManager)
            }
            val needsProof = accepted.filter { entry ->
                val kind = recipientsByTx[entry.txId]?.kind ?: DmRecipientKind.UNKNOWN
                !PaymentNoticeLogic.isPlain(kind)
            }
            val sigsByTx = if (needsProof.isEmpty()) {
                emptyMap()
            } else {
                signAcceptedBatch(appCtx, senderPub, needsProof, byTx)
                    .associate { (entry, _, kaspaSig) -> entry.txId to kaspaSig }
            }
            for (entry in accepted) {
                val rec = byTx[entry.txId] ?: continue
                val recipient = recipientsByTx[entry.txId] ?: continue
                val kaspaSig = if (PaymentNoticeLogic.isPlain(recipient.kind)) {
                    ""
                } else {
                    sigsByTx[entry.txId] ?: continue
                }
                if (!tryClaimDmSend(entry.txId)) continue
                try {
                    val alreadySent = ChatPaymentStore.entries.value.any {
                        it.outgoing && it.txId == entry.txId && it.matchesOwner(senderPub) && it.dmSent
                    }
                    if (alreadySent) continue
                    val plan = PaymentNoticeLogic.plan(
                        kind = recipient.kind,
                        inboxRelays = recipient.inboxRelays,
                        pool = relayManager.choosePoolRelays(),
                        plainLine = { PaymentNoticeLogic.kaspaLine(rec.amountSompi, rec.txId) },
                        appNotice = {
                            val witnessReceipts = fetchWitnessReceiptsIfOnline(
                                appCtx = appCtx,
                                txId = rec.txId,
                                toAddress = rec.toAddress,
                                amountSompi = rec.amountSompi
                            )
                            ChatPaymentProtocol.readableContent(rec.amountSompi) to ChatPaymentProtocol.buildExtraTags(
                                txId = rec.txId,
                                amountSompi = rec.amountSompi,
                                address = rec.toAddress,
                                kaspaSigHex = kaspaSig,
                                witnessReceipts = witnessReceipts
                            )
                        }
                    ) ?: continue
                    val activeNow = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                    if (activeNow != senderPub) continue
                    val giftWraps = runCatching {
                        senderIdentity.eventSigner().use { signer ->
                            Nip17Cipher.createPrivateMessageWithTags(
                                content = plan.content,
                                recipientPubkey = entry.peerPubkey,
                                senderSigner = signer,
                                extraTags = plan.tags,
                                wrapKeys = DmWrapKeys.forSender(appCtx, signer.pubkeyHex)
                            )
                        }
                    }.getOrNull() ?: continue
                    publishNoticeWraps(appCtx, relayManager, entry.peerPubkey, giftWraps, plan.targets)
                    ChatPaymentStore.markDmSent(appCtx, entry.txId, senderPub, expectedGeneration = writeGen)
                    cancelOfflineNoticeState(entry.txId)
                } finally {
                    releaseDmSendClaim(entry.txId)
                }
            }
        }
    }

    internal suspend fun noticeRecipient(
        appCtx: Context,
        peerPubkey: String,
        relayManager: RelayPool
    ): DmRecipientEntry = try {
        DmRecipients.entryForSend(appCtx, peerPubkey, allowFetch = relayManager.isConnected.value)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        DmRecipientEntry(DmRecipientKind.UNKNOWN, emptyList(), 0L)
    }

    internal fun publishNoticeWraps(
        appCtx: Context,
        relayManager: RelayPool,
        peerPubkey: String,
        wraps: List<NostrEvent>,
        targets: List<String>?
    ) {
        val extra = targets?.filter { it !in RelayPool.defaultRelays() }.orEmpty()
        if (extra.isNotEmpty()) relayManager.connectToRelays(extra)
        wraps.forEach { ev ->
            RelayPool.registerPendingGiftWrap(ev.id)
            FeedNetwork.enqueueExternalOutboxEvent(appCtx, ev)
            deliverGiftWrapToVerifiedNearbyPeer(peerPubkey, ev)
            relayManager.sendEvent(ev, targets)
        }
        if (extra.isNotEmpty()) {
            scope.launch {
                delay(NOTICE_EXTRA_RELAY_RELEASE_MS)
                relayManager.releaseRelays(extra)
            }
        }
    }

    private fun signAcceptedBatch(
        appCtx: Context,
        senderPub: String,
        accepted: List<ChatPaymentEntry>,
        byTx: Map<String, PaymentRecord>
    ): List<Triple<ChatPaymentEntry, PaymentRecord, String>> {
        return FeedAccount.useKaspaWallet(appCtx) { walletKey ->
            val signedEntries = ArrayList<Triple<ChatPaymentEntry, PaymentRecord, String>>(accepted.size)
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
            signedEntries
        }.orEmpty()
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

    internal fun deliverGiftWrapToVerifiedNearbyPeer(
        peerPubkeyHex: String,
        wrap: NostrEvent,
        nearbyPeersProvider: () -> List<GatewayService.VerifiedNearbyAccountPeer> = {
            GatewayService.shared.verifiedNearbyAccountPeers()
        },
        enqueueWrap: (peerPubkeyHex: String, wrap: NostrEvent) -> Boolean = { pub, w ->
            GatewayService.shared.enqueueGiftWrapForPeer(pub, w, requireNearbyMatch = true)
        }
    ): Boolean {
        val targetPub = peerPubkeyHex.trim().lowercase()
        if (targetPub.length != 64) return false
        val hasNearby = try {
            nearbyPeersProvider().any { it.nostrPubkeyHex.trim().equals(targetPub, ignoreCase = true) }
        } catch (_: Exception) {
            false
        }
        if (!hasNearby) return false
        val jsonBytes = wrap.toJsonString().toByteArray(Charsets.UTF_8)
        if (jsonBytes.isEmpty() || jsonBytes.size > LinkEnvelope.MAX_BODY_BYTES) return false
        return try {
            enqueueWrap(targetPub, wrap)
        } catch (_: Exception) {
            false
        }
    }

    private fun signSingleChatPayerProof(
        appCtx: Context,
        senderPub: String,
        recipientPub: String,
        txId: String,
        expectedFromAddress: String?
    ): String? {
        return FeedAccount.useKaspaWallet(appCtx) { walletKey ->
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
            senderIdentity.eventSigner().use { signer ->
                Nip17Cipher.createPrivateMessageWithTags(
                    content = ChatPaymentProtocol.readableContent(amountSompi),
                    recipientPubkey = peerPubkey,
                    senderSigner = signer,
                    extraTags = extraTags,
                    wrapKeys = DmWrapKeys.forSender(appCtx, signer.pubkeyHex)
                )
            }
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
        val writeGen = ChatPaymentStore.writeGeneration()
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
                        ownerPubkey = normOwner,
                        expectedGeneration = writeGen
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
                        ownerPubkey = normOwner,
                        expectedGeneration = writeGen
                    )
                }
                is DirectChatPaymentCheckResult.NotFound -> {
                    if (!payload.pendingOffline && !isCurrentlyRelayVerified) {
                        val activeNow = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                        if (activeNow == normOwner) {
                            ChatPaymentStore.markIncomingRefuted(
                                context = appCtx,
                                txId = payload.txId,
                                peerPubkey = normSender,
                                ownerPubkey = normOwner,
                                expectedGeneration = writeGen
                            )
                        }
                    }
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
                                        ownerPubkey = normOwner,
                                        expectedGeneration = writeGen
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
                                        ownerPubkey = normOwner,
                                        expectedGeneration = writeGen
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
                                ownerPubkey = normOwner,
                                expectedGeneration = writeGen
                            )
                        }
                    }
                }
            }
        }
    }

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

    fun onGatewayKaspaTxAccepted(context: Context, txId: String) {
        val normTx = txId.trim().lowercase()
        if (normTx.isEmpty()) return
        recordGatewayAcceptedTx(normTx)
        wakeGatewayAcceptedVerification(context, normTx)
    }

    fun wakeGatewayAcceptedVerification(context: Context, txId: String) {
        val normTx = txId.trim().lowercase()
        if (normTx.isEmpty()) return
        val appCtx = context.applicationContext
        val writeGen = ChatPaymentStore.writeGeneration()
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
                            ownerPubkey = ownerPub,
                            expectedGeneration = writeGen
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
                            ownerPubkey = ownerPub,
                            expectedGeneration = writeGen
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
            !entry.refuted &&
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
            !entry.refuted &&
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
            .filter { !it.hiddenInChat && it.matchesOwner(ownerPubkey) && it.peerPubkey.equals(normPeer, ignoreCase = true) }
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
                            amount = "${KaspaUnit.plain(live.amountSompi)} KAS",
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
                            amount = "${KaspaUnit.plain(entry.amountSompi)} KAS",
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
