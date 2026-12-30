package app.kyrn.shell

import android.content.Context
import app.kyrn.base.BaseChatPaymentProtocol
import app.kyrn.base.BaseChatPaymentTagPayload
import app.kyrn.base.BasePaymentRecord
import app.kyrn.base.BaseWalletRuntime
import app.kyrn.base.Eip55
import app.kyrn.feed.FeedAccount
import app.kyrn.kaspa.core.Bip39
import app.kyrn.nostr.DmWrapKeys
import app.kyrn.nostr.NostrIdentityBridge
import app.kyrn.nostr.Nip17Cipher
import app.kyrn.nostr.RelayPool
import app.kyrn.nostr.eventSigner
import app.kyrn.services.KyrnPrefs
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.math.BigInteger

data class BaseChatPaymentEntry(
    @SerializedName("txHash") val txHash: String,
    @SerializedName("peerPubkey") val peerPubkey: String,
    @SerializedName("outgoing") val outgoing: Boolean,
    @SerializedName("asset") val asset: String,
    @SerializedName("amountUnits") val amountUnits: String,
    @SerializedName("address") val address: String,
    @SerializedName("timestampMs") val timestampMs: Long,
    @SerializedName("ownerPubkey") val ownerPubkey: String = "",
    @SerializedName("noticeSent") val noticeSent: Boolean = false,
    @SerializedName("verified") val verified: Boolean = false,
    @SerializedName("refuted") val refuted: Boolean = false,
    @SerializedName("messageId") val messageId: String? = null,
    @SerializedName("evmFrom") val evmFrom: String? = null,
    @SerializedName("evmSig") val evmSig: String? = null,
    @SerializedName("fromStranger") val fromStranger: Boolean = false,
    @SerializedName("hiddenInChat") val hiddenInChat: Boolean = false
) {
    @Suppress("USELESS_CAST", "SENSELESS_COMPARISON")
    fun isWellFormed(): Boolean =
        (txHash as String?) != null &&
        BaseChatPayLogic.normTxHash(txHash as String?) == txHash &&
            (peerPubkey as String?)?.let { HEX64.matches(it) } == true &&
            (address as String?) != null &&
            amountOrNull() != null

    @Suppress("USELESS_CAST")
    fun safeOwner(): String = ((ownerPubkey as String?) ?: "").trim().lowercase()

    fun matchesOwner(expectedOwnerPubkey: String?): Boolean {
        val expected = expectedOwnerPubkey?.trim()?.lowercase()
        val own = safeOwner()
        if (expected.isNullOrEmpty() || own.isEmpty()) return false
        return own == expected
    }

    @Suppress("USELESS_CAST")
    fun amountOrNull(): AssetAmount? {
        val id = AssetId.fromWireId(asset as String?)
            ?.takeIf { it == AssetId.USDC_BASE || it == AssetId.ETH_BASE }
            ?: return null
        val units = (amountUnits as String?)?.toBigIntegerOrNull() ?: return null
        if (units <= BigInteger.ZERO) return null
        return AssetAmount(id, units)
    }

    @Suppress("USELESS_CAST")
    fun safeMessageId(): String? = (messageId as String?)?.trim()?.takeIf { it.isNotEmpty() }

    @Suppress("USELESS_CAST")
    fun incomingPayload(): BaseChatPaymentTagPayload? {
        if (outgoing) return null
        val amount = amountOrNull() ?: return null
        val from = (evmFrom as String?)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val sig = (evmSig as String?)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return BaseChatPaymentTagPayload(
            txId = txHash,
            asset = amount.asset,
            amountUnits = amount.units,
            baseAddress = address,
            evmFrom = from,
            evmSig = sig
        )
    }

    private companion object {
        val HEX64 = Regex("^[0-9a-f]{64}$")
    }
}

object BaseChatPaymentStore {
    private const val KEY_ENTRIES = "base_entries"
    private const val KEY_ENTRIES_UNREADABLE = "base_entries_unreadable"
    const val MAX_ENTRIES = 200
    const val MAX_INCOMING_PER_PEER = 20

    private val lock = Any()
    private val gson = Gson()
    private val listType = object : TypeToken<List<BaseChatPaymentEntry>>() {}.type
    private val _entries = MutableStateFlow<List<BaseChatPaymentEntry>>(emptyList())
    val entries: StateFlow<List<BaseChatPaymentEntry>> = _entries.asStateFlow()

    @Volatile
    private var loaded = false

    @Volatile
    private var generation = 0L

    fun writeGeneration(): Long = generation

    private val pendingTransforms = mutableListOf<(List<BaseChatPaymentEntry>) -> List<BaseChatPaymentEntry>>()

    fun load(context: Context) {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val raw = try {
                KyrnPrefs.chatPayments(context).getString(KEY_ENTRIES, null)
            } catch (_: Exception) {
                return
            }
            val decoded: List<BaseChatPaymentEntry>? = if (raw.isNullOrBlank()) {
                emptyList()
            } else {
                runCatching {
                    gson.fromJson<List<BaseChatPaymentEntry>>(raw, listType)
                        .filter { e -> val entry: BaseChatPaymentEntry? = e; entry != null && entry.isWellFormed() }
                }.getOrNull()
            }
            if (decoded == null) {
                val backedUp = runCatching {
                    KyrnPrefs.chatPayments(context).edit().putString(KEY_ENTRIES_UNREADABLE, raw).commit()
                }.getOrDefault(false)
                if (!backedUp) return
            }
            val parsed = decoded.orEmpty().map { e ->
                val owner = e.safeOwner()
                if (owner == e.ownerPubkey) e else e.copy(ownerPubkey = owner)
            }
            val result = pendingTransforms.fold(parsed) { acc, transform -> transform(acc) }
            val replayed = pendingTransforms.isNotEmpty()
            pendingTransforms.clear()
            _entries.value = result
            if (replayed) {
                runCatching {
                    KyrnPrefs.chatPayments(context).edit().putString(KEY_ENTRIES, gson.toJson(result)).apply()
                }
            }
            loaded = true
        }
    }

    private fun isWriteAllowedLocked(normOwner: String, expectedGeneration: Long?): Boolean {
        if (BaseWalletRuntime.isWiping() || FeedAccount.state.value.wiping) return false
        if (expectedGeneration != null && generation != expectedGeneration) return false
        val state = FeedAccount.state.value
        if (state.loaded) {
            val active = state.publicKeyHex?.trim()?.lowercase()
            if (active != normOwner) return false
        }
        return true
    }

    fun recordOutgoingBase(
        context: Context,
        peerPubkey: String,
        record: BasePaymentRecord,
        ownerPubkey: String,
        expectedGeneration: Long
    ): Boolean {
        val normOwner = ownerPubkey.trim().lowercase()
        if (normOwner.isEmpty()) return false
        return update(
            context,
            allowed = { isWriteAllowedLocked(normOwner, expectedGeneration) }
        ) { list -> recordOutgoingInList(list, ownerPubkey, peerPubkey, record) }
    }

    fun markNoticeSent(
        context: Context,
        txHash: String,
        ownerPubkey: String,
        expectedGeneration: Long? = null
    ) {
        val normTx = BaseChatPayLogic.normTxHash(txHash) ?: return
        val normOwner = ownerPubkey.trim().lowercase()
        if (normOwner.isEmpty()) return
        update(
            context,
            allowed = { isWriteAllowedLocked(normOwner, expectedGeneration) }
        ) { list ->
            list.mapNotNull {
                if (it.outgoing && it.txHash == normTx && it.safeOwner() == normOwner) {
                    if (it.hiddenInChat) null else it.copy(noticeSent = true)
                } else {
                    it
                }
            }
        }
    }

    fun recordIncomingBase(
        context: Context,
        ownerPubkey: String,
        senderPubkey: String,
        payload: BaseChatPaymentTagPayload,
        messageId: String,
        timestampMs: Long,
        fromStranger: Boolean,
        expectedGeneration: Long? = null
    ): Boolean {
        val normOwner = ownerPubkey.trim().lowercase()
        val normPeer = senderPubkey.trim().lowercase()
        val normTx = BaseChatPayLogic.normTxHash(payload.txId) ?: return false
        if (normOwner.isEmpty() || normPeer.isEmpty()) return false
        var isNew = false
        val wrote = update(
            context,
            allowed = { isWriteAllowedLocked(normOwner, expectedGeneration) },
            falseWhenUnloaded = true
        ) { list ->
            val next = recordIncomingInList(
                list, ownerPubkey, senderPubkey, payload, messageId, timestampMs,
                fromStranger = fromStranger
            )
            isNew = next !== list && next.any {
                !it.outgoing && it.txHash == normTx && it.safeOwner() == normOwner && it.peerPubkey == normPeer
            }
            next
        }
        return wrote && isNew
    }

    fun markIncomingChecked(
        context: Context,
        ownerPubkey: String,
        txHash: String,
        peerPubkey: String,
        verified: Boolean,
        expectedGeneration: Long? = null
    ) {
        val normOwner = ownerPubkey.trim().lowercase()
        if (normOwner.isEmpty()) return
        update(
            context,
            allowed = { isWriteAllowedLocked(normOwner, expectedGeneration) }
        ) { list -> markIncomingCheckedInList(list, ownerPubkey, txHash, peerPubkey, verified) }
    }

    fun hasOutgoingTo(ownerPubkey: String, peerPubkey: String): Boolean {
        val normOwner = ownerPubkey.trim().lowercase()
        val normPeer = peerPubkey.trim().lowercase()
        if (normOwner.isEmpty() || normPeer.isEmpty()) return false
        return _entries.value.any {
            it.outgoing && !it.hiddenInChat && it.matchesOwner(normOwner) && it.peerPubkey == normPeer
        }
    }

    fun dropHiddenTerminalOutgoing(
        context: Context,
        txHashes: Collection<String>,
        ownerPubkey: String,
        expectedGeneration: Long? = null
    ) {
        val normOwner = ownerPubkey.trim().lowercase()
        val normHashes = txHashes.mapNotNull { BaseChatPayLogic.normTxHash(it) }.toSet()
        if (normOwner.isEmpty() || normHashes.isEmpty()) return
        update(
            context,
            allowed = { isWriteAllowedLocked(normOwner, expectedGeneration) }
        ) { list ->
            list.filterNot {
                it.outgoing && !it.noticeSent && it.hiddenInChat && it.safeOwner() == normOwner && it.txHash in normHashes
            }
        }
    }

    fun incomingTombstoneId(peerPubkey: String, txHash: String): String =
        "base_pay:${peerPubkey.trim().lowercase()}:${txHash.trim().lowercase()}"

    fun removePeer(context: Context, peerPubkey: String, ownerPubkey: String) {
        load(context)
        val normPeer = peerPubkey.trim().lowercase()
        val normOwner = ownerPubkey.trim().lowercase()
        if (normPeer.isEmpty() || normOwner.isEmpty()) return
        val tombstones = LinkedHashSet<String>()
        update(context) { list ->
            list.forEach { entry ->
                if (!entry.outgoing && entry.safeOwner() == normOwner && entry.peerPubkey == normPeer) {
                    tombstones.add(incomingTombstoneId(entry.peerPubkey, entry.txHash))
                }
            }
            removePeerFromChatInList(list, normOwner, normPeer)
        }
        if (tombstones.isNotEmpty()) {
            runCatching {
                app.kyrn.services.ChatStore.getInstance(context).recordDeletedTombstones(tombstones, owner = normOwner)
            }
        }
    }

    internal fun removePeerFromChatInList(
        list: List<BaseChatPaymentEntry>,
        ownerPubkey: String,
        peerPubkey: String
    ): List<BaseChatPaymentEntry> {
        val normPeer = peerPubkey.trim().lowercase()
        val normOwner = ownerPubkey.trim().lowercase()
        if (normPeer.isEmpty() || normOwner.isEmpty()) return list
        return list.mapNotNull { entry ->
            if (entry.safeOwner() != normOwner || entry.peerPubkey != normPeer) {
                entry
            } else if (!entry.outgoing || entry.noticeSent) {
                null
            } else {
                entry.copy(hiddenInChat = true)
            }
        }
    }

    fun clearOtherOwners(context: Context, keepOwnerPubkey: String) {
        val normKeep = keepOwnerPubkey.trim().lowercase()
        update(context) { list ->
            generation++
            if (normKeep.isEmpty()) emptyList() else list.filter { it.matchesOwner(normKeep) }
        }
        runCatching { KyrnPrefs.chatPayments(context).edit().remove(KEY_ENTRIES_UNREADABLE).apply() }
    }

    internal fun clearSharedFile(clearFile: () -> Boolean): Boolean {
        val cleared = synchronized(lock) {
            generation++
            _entries.value = emptyList()
            pendingTransforms.clear()
            loaded = true
            clearFile()
        }
        BaseChatPaymentController.clearForPanic()
        return cleared
    }

    internal fun onFileCleared() {
        clearSharedFile { true }
    }

    internal fun resetForTests() {
        synchronized(lock) {
            _entries.value = emptyList()
            pendingTransforms.clear()
            loaded = false
        }
    }

    internal fun recordOutgoingInList(
        list: List<BaseChatPaymentEntry>,
        ownerPubkey: String,
        peerPubkey: String,
        record: BasePaymentRecord
    ): List<BaseChatPaymentEntry> {
        val normOwner = ownerPubkey.trim().lowercase()
        val normPeer = peerPubkey.trim().lowercase()
        val normTx = BaseChatPayLogic.normTxHash(record.txHash) ?: return list
        if (normOwner.isEmpty() || normPeer.isEmpty()) return list
        if (record.asset != AssetId.USDC_BASE && record.asset != AssetId.ETH_BASE) return list
        if (list.any { it.outgoing && it.txHash == normTx && it.safeOwner() == normOwner }) return list
        val entry = BaseChatPaymentEntry(
            txHash = normTx,
            peerPubkey = normPeer,
            outgoing = true,
            asset = record.asset.wireId,
            amountUnits = record.amountUnits.toString(),
            address = Eip55.normalize(record.toAddr) ?: record.toAddr,
            timestampMs = record.createdAtMs,
            ownerPubkey = normOwner
        )
        if (!entry.isWellFormed()) return list
        return pruneEntries(list + entry)
    }

    internal fun recordIncomingInList(
        list: List<BaseChatPaymentEntry>,
        ownerPubkey: String,
        senderPubkey: String,
        payload: BaseChatPaymentTagPayload,
        messageId: String,
        timestampMs: Long,
        fromStranger: Boolean = false,
        receivedAtMs: Long = System.currentTimeMillis()
    ): List<BaseChatPaymentEntry> {
        val normOwner = ownerPubkey.trim().lowercase()
        val normPeer = senderPubkey.trim().lowercase()
        val normMessageId = messageId.trim()
        val normTx = BaseChatPayLogic.normTxHash(payload.txId) ?: return list
        if (normOwner.isEmpty() || normPeer.isEmpty() || normMessageId.isEmpty() || payload.isTipNotice) return list
        if (payload.asset != AssetId.USDC_BASE && payload.asset != AssetId.ETH_BASE) return list
        if (list.any { !it.outgoing && it.txHash == normTx && it.safeOwner() == normOwner && it.peerPubkey == normPeer }) {
            return list
        }
        val entry = BaseChatPaymentEntry(
            txHash = normTx,
            peerPubkey = normPeer,
            outgoing = false,
            asset = payload.asset.wireId,
            amountUnits = payload.amountUnits.toString(),
            address = payload.baseAddress,
            timestampMs = minOf(timestampMs, receivedAtMs),
            ownerPubkey = normOwner,
            messageId = normMessageId,
            evmFrom = payload.evmFrom,
            evmSig = payload.evmSig,
            fromStranger = fromStranger
        )
        if (!entry.isWellFormed() || entry.incomingPayload() == null) return list
        return pruneEntries(list + entry)
    }

    internal fun markIncomingCheckedInList(
        list: List<BaseChatPaymentEntry>,
        ownerPubkey: String,
        txHash: String,
        peerPubkey: String,
        verified: Boolean
    ): List<BaseChatPaymentEntry> {
        val normOwner = ownerPubkey.trim().lowercase()
        val normPeer = peerPubkey.trim().lowercase()
        val normTx = BaseChatPayLogic.normTxHash(txHash) ?: return list
        if (normOwner.isEmpty() || normPeer.isEmpty()) return list
        return list.map {
            when {
                it.outgoing || it.txHash != normTx || it.safeOwner() != normOwner || it.peerPubkey != normPeer ||
                    it.verified -> it
                verified -> it.copy(verified = true, refuted = false)
                else -> it.copy(refuted = true)
            }
        }
    }

    private const val MAX_PROTECTED_CONTACT_UNCHECKED = 8

    internal fun pruneEntries(
        list: List<BaseChatPaymentEntry>,
        maxTotal: Int = MAX_ENTRIES,
        maxIncomingPerPeer: Int = MAX_INCOMING_PER_PEER
    ): List<BaseChatPaymentEntry> {
        val dropPeer = HashSet<Int>()
        list.withIndex()
            .filter { !it.value.outgoing }
            .groupBy { it.value.safeOwner() to it.value.peerPubkey }
            .values
            .forEach { group ->
                if (group.size > maxIncomingPerPeer) {
                    val protectedNewestIdx = if (maxIncomingPerPeer >= 2) {
                        group.filter { !it.value.verified && !it.value.refuted && !it.value.fromStranger }
                            .maxWithOrNull(compareBy<IndexedValue<BaseChatPaymentEntry>>({ it.value.timestampMs }, { it.index }))
                            ?.index
                    } else null
                    group.sortedWith(
                        compareBy<IndexedValue<BaseChatPaymentEntry>>(
                            {
                                when {
                                    it.value.refuted -> 0
                                    !it.value.verified && it.value.fromStranger -> 1
                                    !it.value.verified && it.index != protectedNewestIdx -> 2
                                    it.value.verified -> 3
                                    else -> 4
                                }
                            },
                            { it.value.timestampMs },
                            { it.index }
                        )
                    ).take(group.size - maxIncomingPerPeer).forEach { dropPeer.add(it.index) }
                }
            }
        val capped = if (dropPeer.isEmpty()) list else list.filterIndexed { idx, _ -> idx !in dropPeer }
        return pruneTotal(capped, maxTotal)
    }

    private fun pruneTotal(list: List<BaseChatPaymentEntry>, maxTotal: Int): List<BaseChatPaymentEntry> {
        if (list.size <= maxTotal) return list
        val protectedBudget = minOf(MAX_PROTECTED_CONTACT_UNCHECKED, (maxTotal - 1).coerceAtLeast(0))
        val protectedIndices = if (protectedBudget > 0) {
            list.withIndex()
                .filter { !it.value.outgoing && !it.value.verified && !it.value.refuted && !it.value.fromStranger }
                .groupBy { it.value.safeOwner() to it.value.peerPubkey }
                .values
                .mapNotNull { g ->
                    g.maxWithOrNull(compareBy<IndexedValue<BaseChatPaymentEntry>>({ it.value.timestampMs }, { it.index }))
                }
                .sortedWith(compareByDescending<IndexedValue<BaseChatPaymentEntry>>({ it.value.timestampMs }).thenByDescending { it.index })
                .take(protectedBudget)
                .mapTo(HashSet()) { it.index }
        } else {
            emptySet()
        }
        val drop = list.withIndex()
            .sortedWith(
                compareBy<IndexedValue<BaseChatPaymentEntry>>(
                    {
                        when {
                            it.value.outgoing && !it.value.noticeSent && !it.value.hiddenInChat -> 5
                            !it.value.outgoing && it.value.refuted -> 0
                            !it.value.outgoing && !it.value.verified && it.value.fromStranger -> 1
                            it.value.outgoing && !it.value.noticeSent && it.value.hiddenInChat -> 2
                            !it.value.outgoing && !it.value.verified && it.index !in protectedIndices -> 2
                            !it.value.outgoing && !it.value.verified -> 4
                            else -> 3
                        }
                    },
                    { it.value.timestampMs },
                    { it.index }
                )
            )
            .take(list.size - maxTotal)
            .mapTo(HashSet()) { it.index }
        return list.filterIndexed { idx, _ -> idx !in drop }
    }

    private fun update(
        context: Context,
        allowed: () -> Boolean = { true },
        falseWhenUnloaded: Boolean = false,
        transform: (List<BaseChatPaymentEntry>) -> List<BaseChatPaymentEntry>
    ): Boolean {
        load(context)
        synchronized(lock) {
            if (!allowed()) return false
            val previous = _entries.value
            val next = transform(previous)
            if (!loaded) {
                pendingTransforms += transform
                _entries.value = next
                return !falseWhenUnloaded
            }
            if (next == previous) return true
            _entries.value = next
            try {
                KyrnPrefs.chatPayments(context).edit().putString(KEY_ENTRIES, gson.toJson(next)).apply()
            } catch (_: Exception) {
            }
        }
        return true
    }
}

object BaseChatPaymentController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val claimLock = Any()
    private val inFlight = HashSet<String>()

    internal fun tryClaim(txHash: String): Boolean = synchronized(claimLock) { inFlight.add(txHash) }

    internal fun release(txHash: String) {
        synchronized(claimLock) { inFlight.remove(txHash) }
    }

    internal fun clearForPanic() {
        synchronized(claimLock) { inFlight.clear() }
    }

    fun recordOutgoingAndNotify(
        context: Context,
        peerPubkey: String,
        record: BasePaymentRecord,
        ownerPubkey: String,
        payments: List<BasePaymentRecord>,
        expectedGeneration: Long
    ) {
        val appCtx = context.applicationContext ?: context
        if (activeAccount() != ownerPubkey.trim().lowercase()) return
        if (!BaseChatPaymentStore.recordOutgoingBase(appCtx, peerPubkey, record, ownerPubkey, expectedGeneration)) return
        sendPendingNotices(appCtx, payments, ownerPubkey)
    }

    fun sendPendingNotices(context: Context, payments: List<BasePaymentRecord>, ownerPubkey: String) {
        val appCtx = context.applicationContext ?: context
        val normOwner = ownerPubkey.trim().lowercase()
        if (normOwner.isEmpty()) return
        BaseChatPaymentStore.load(appCtx)
        val hiddenNever = ArrayList<String>()
        val due = BaseChatPaymentStore.entries.value
            .filter { it.outgoing && !it.noticeSent && it.matchesOwner(normOwner) }
            .mapNotNull { entry ->
                val amount = entry.amountOrNull() ?: return@mapNotNull null
                when (val d = BaseChatPayLogic.noticeDecision(entry.txHash, entry.address, amount, payments)) {
                    is BaseChatNoticeDecision.Send -> entry to d.record
                    BaseChatNoticeDecision.Wait -> null
                    BaseChatNoticeDecision.Never -> {
                        if (entry.hiddenInChat) hiddenNever.add(entry.txHash)
                        null
                    }
                }
            }
        if (hiddenNever.isNotEmpty()) {
            BaseChatPaymentStore.dropHiddenTerminalOutgoing(appCtx, hiddenNever, normOwner)
        }
        if (due.isEmpty()) return
        scope.launch {
            for ((entry, live) in due) {
                sendOne(appCtx, normOwner, entry, live)
            }
        }
    }

    private fun activeAccount(): String? = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()

    private suspend fun sendOne(appCtx: Context, owner: String, entry: BaseChatPaymentEntry, live: BasePaymentRecord) {
        if (!tryClaim(entry.txHash)) return
        try {
            val expectedGeneration = BaseChatPaymentStore.writeGeneration()
            val stillOwed = BaseChatPaymentStore.entries.value.any {
                it.outgoing && it.txHash == entry.txHash && it.matchesOwner(owner) && !it.noticeSent
            }
            if (!stillOwed) return
            if (BaseWalletRuntime.isWiping() || FeedAccount.state.value.wiping || activeAccount() != owner) return
            val identity = NostrIdentityBridge.getCurrentNostrIdentity(appCtx) ?: return
            if (identity.publicKeyHex.trim().lowercase() != owner) return
            val relayManager = RelayPool.getInstance(appCtx)
            val recipient = ChatPaymentController.noticeRecipient(appCtx, entry.peerPubkey, relayManager)
            if (BaseWalletRuntime.isWiping() ||
                FeedAccount.state.value.wiping ||
                activeAccount() != owner ||
                BaseChatPaymentStore.writeGeneration() != expectedGeneration
            ) return
            val plan = PaymentNoticeLogic.plan(
                kind = recipient.kind,
                inboxRelays = recipient.inboxRelays,
                pool = relayManager.choosePoolRelays(),
                plainLine = { PaymentNoticeLogic.baseLine(live.amount, live.txHash) },
                appNotice = appNotice@{
                    if (!ensureWordlistLoaded(appCtx)) return@appNotice null
                    val tags = try {
                        FeedAccount.useWalletSeedBytes(appCtx) { entropy ->
                            if (BaseWalletRuntime.isWiping() ||
                                FeedAccount.state.value.wiping ||
                                activeAccount() != owner ||
                                BaseChatPaymentStore.writeGeneration() != expectedGeneration
                            ) return@useWalletSeedBytes null
                            BaseChatPaymentProtocol.buildExtraTagsWithEntropy(
                                txId = live.txHash,
                                amount = live.amount,
                                baseAddress = live.toAddr,
                                senderNostrPubkey = owner,
                                recipientPubkey = entry.peerPubkey,
                                walletEntropy = entropy
                            )
                        }
                    } catch (_: Exception) {
                        null
                    } ?: return@appNotice null
                    val evmFrom = tags.firstOrNull { it.size >= 2 && it[0] == BaseChatPaymentProtocol.TAG_EVM_FROM }?.get(1)
                    if (evmFrom == null || !evmFrom.equals(live.fromAddr, ignoreCase = true)) return@appNotice null
                    BaseChatPaymentProtocol.readableContent(live.amount) to tags
                }
            ) ?: return
            if (BaseWalletRuntime.isWiping() ||
                FeedAccount.state.value.wiping ||
                activeAccount() != owner ||
                BaseChatPaymentStore.writeGeneration() != expectedGeneration
            ) return
            val wraps = runCatching {
                identity.eventSigner().use { signer ->
                    Nip17Cipher.createPrivateMessageWithTags(
                        content = plan.content,
                        recipientPubkey = entry.peerPubkey,
                        senderSigner = signer,
                        extraTags = plan.tags,
                        wrapKeys = DmWrapKeys.forSender(appCtx, signer.pubkeyHex)
                    )
                }
            }.getOrNull() ?: return
            ChatPaymentController.publishNoticeWraps(appCtx, relayManager, entry.peerPubkey, wraps, plan.targets)
            BaseChatPaymentStore.markNoticeSent(appCtx, entry.txHash, owner, expectedGeneration)
        } finally {
            release(entry.txHash)
        }
    }

    private fun ensureWordlistLoaded(context: Context): Boolean = try {
        Bip39.words()
        true
    } catch (_: Exception) {
        try {
            context.assets.open("bip39-wordlist-english.txt").use { Bip39.loadWordList(it) }
            true
        } catch (_: Exception) {
            false
        }
    }
}
