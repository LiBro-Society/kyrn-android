package app.kyrn.shell

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import app.kyrn.AppCoordinator
import app.kyrn.R
import app.kyrn.base.BaseChatPaymentProtocol
import app.kyrn.base.BasePaymentRecord
import app.kyrn.feed.FeedAccount
import app.kyrn.wallet.AssetId
import app.kyrn.feed.FeedNetwork
import app.kyrn.gateway.GatewayService
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.kaspa.PaymentRecord
import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.model.ChatMessage
import app.kyrn.model.ChatMessageType
import app.kyrn.model.DeliveryStatus
import app.kyrn.nostr.AccountAliasRegistry
import app.kyrn.services.ContactStore
import app.kyrn.services.RequestGate
import app.kyrn.services.KyrnPrefs
import app.kyrn.services.VerifiedAccountBindings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import app.kyrn.kaspa.ChatPaymentProtocol
import app.kyrn.kaspa.core.KaspaAddress

object InboxPrefs {
    private const val KEY = "accepted_requests"
    private val _accepted = MutableStateFlow<Set<String>>(emptySet())
    val accepted: StateFlow<Set<String>> = _accepted

    fun load(context: Context) {
        try {
            val prefs = KyrnPrefs.shell(context)
            val stored = prefs.getStringSet(KEY, emptySet())?.toSet() ?: emptySet()
            val merged = stored + _accepted.value
            _accepted.value = merged
            if (merged.size > stored.size) prefs.edit().putStringSet(KEY, merged).apply()
        } catch (_: Exception) {
        }
    }

    fun accept(context: Context, conversationId: String) {
        _accepted.value = _accepted.value + conversationId
        try {
            val prefs = KyrnPrefs.shell(context)
            val next = prefs.getStringSet(KEY, emptySet()).orEmpty() + _accepted.value
            _accepted.value = next
            prefs.edit().putStringSet(KEY, next).apply()
        } catch (_: Exception) {
        }
    }

    fun remove(context: Context, keys: Collection<String>) {
        val drop = keys.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        if (drop.isEmpty()) return
        val nextMem = _accepted.value.filterNot { it.trim().lowercase() in drop }.toSet()
        _accepted.value = nextMem
        try {
            val prefs = KyrnPrefs.shell(context)
            val stored = prefs.getStringSet(KEY, emptySet()).orEmpty()
            val next = stored.filterNot { it.trim().lowercase() in drop }.toSet()
            _accepted.value = next
            prefs.edit().putStringSet(KEY, next).apply()
        } catch (_: Exception) {
        }
    }

    fun wipe(context: Context): Boolean {
        _accepted.value = emptySet()
        return try {
            KyrnPrefs.removeKey(context, KyrnPrefs.SHELL, KEY)
        } catch (_: Exception) {
            false
        }
    }
}

class InboxState(
    val inbox: List<MergedConversation>,
    val requests: List<MergedConversation>,
    val unreadAliases: Set<String>
) {
    fun find(alias: String): MergedConversation? {
        val a = alias.lowercase()
        return (inbox + requests).firstOrNull { c -> c.id.lowercase() == a || c.aliases.any { it.lowercase() == a } }
    }

    fun isUnread(c: MergedConversation): Boolean = c.aliases.any { it in unreadAliases }
}

private val HEX64 = Regex("^[0-9a-f]{64}$")

internal fun toDm(m: ChatMessage, mine: Boolean, route: DmRoute): DmMessage {
    val isImage = m.type == ChatMessageType.Image
    val localPath = if (isImage) m.content.trim().takeIf { it.isNotBlank() } else null
    val partial = m.deliveryStatus as? DeliveryStatus.PartiallyDelivered
    return DmMessage(
        id = m.id,
        timeMs = m.timestamp.time,
        fromMe = mine,
        text = if (isImage) "" else m.content,
        route = route,
        delivered = m.deliveryStatus is DeliveryStatus.Delivered || m.deliveryStatus is DeliveryStatus.Read,
        sentToRelay = m.deliveryStatus is DeliveryStatus.Sent,
        forwardSecret = m.isForwardSecret,
        localImagePath = localPath,
        transferSent = partial?.reached,
        transferTotal = partial?.total,
        transferFailed = m.deliveryStatus is DeliveryStatus.Failed
    )
}

internal fun inboxInputs(
    context: Context,
    chats: Map<String, List<ChatMessage>>,
    nicknames: Map<String, String>,
    myNickname: String,
    myPeerID: String,
    nearbyAccountPeers: Map<String, String>
): List<DmConversationInput> = chats.mapNotNull { (key, messages) ->
    val visibleMessages = messages.filter { it.sender != "system" }
    if (visibleMessages.isEmpty()) return@mapNotNull null
    val isNostrAlias = key.startsWith("nostr_")
    val route = if (isNostrAlias) DmRoute.NOSTR else DmRoute.MESH
    val resolution = try { ContactStore.resolve(key) } catch (_: Exception) { null }
    val fingerprint = ContactStore.fingerprintFromContactConversationId(resolution?.conversationID ?: key)
        ?: resolution?.noisePublicKey?.let { ContactStore.fingerprintHex(it) }
    val account = InboxIdentity.accountFor(
        nostrAliasPubkey = if (isNostrAlias) AccountAliasRegistry.get(key) else null,
        signedSenderPubkey = if (isNostrAlias) visibleMessages.firstNotNullOfOrNull { it.senderNostrPubkey } else null,
        liveVerifiedBinding = if (isNostrAlias) null else nearbyAccountPeers[key],
        storedVerifiedBinding = if (isNostrAlias) null else VerifiedAccountBindings.accountForFingerprint(context, fingerprint)
    )
    val nickname = nicknames[key]
        ?: resolution?.displayName
        ?: visibleMessages.firstOrNull { !it.isFromSelf(myNickname, myPeerID) }?.sender?.takeIf { it != "system" }
    val baseAliases = try { ContactStore.aliasesForConversation(key) } catch (_: Exception) { setOf(key) }
    val aliases = baseAliases + key +
        listOfNotNull(account?.let { ContactStore.nostrAliasForPubkey(it) })
    DmConversationInput(
        key = key,
        accountPubkey = account,
        noiseFingerprint = fingerprint,
        nickname = nickname,
        aliases = aliases,
        messages = visibleMessages.map {
            val isMine = it.isFromSelf(myNickname, myPeerID) ||
                (it.deliveryStatus is DeliveryStatus.Failed &&
                    it.sender != "system" &&
                    it.senderNostrPubkey == null &&
                    it.senderPeerID != key)
            toDm(it, isMine, route)
        }
    )
}

internal data class ChatPaymentPreviewLabels(
    val youSent: (String) -> String = { amt -> "You sent $amt \$KAS" },
    val received: (String) -> String = { amt -> "Received $amt \$KAS" },
    val unverified: String = "Payment · not yet checked",
    val otherWallet: String = "Payment · sent to another wallet",
    val baseUnverified: (String) -> String = { symbol -> "$symbol · not yet checked" },
    val baseOtherWallet: (String) -> String = { symbol -> "$symbol · sent to another wallet" }
)

internal fun chatPaymentInboxInputs(
    ownerPubkey: String,
    entries: List<ChatPaymentEntry>,
    livePaymentsByTxId: Map<String, PaymentRecord>,
    labels: ChatPaymentPreviewLabels = ChatPaymentPreviewLabels(),
    ownWalletAddress: String? = null,
    isKnownPeer: (peerPubkey: String) -> Boolean = { false }
): List<DmConversationInput> {
    val normOwner = ownerPubkey.trim().lowercase()
    if (normOwner.isEmpty()) return emptyList()
    val cleanOwnWallet = ownWalletAddress?.trim()?.lowercase()
        ?.takeIf { KaspaAddress.isValid(it) }
    return entries
        .asSequence()
        .filter { !it.hiddenInChat && it.matchesOwner(normOwner) }
        .groupBy { it.peerPubkey.trim().lowercase() }
        .mapNotNull { (peer, list) ->
            if (!HEX64.matches(peer)) return@mapNotNull null
            val peerKnown = isKnownPeer(peer)
            val msgs = list.mapNotNull { entry ->
                if (entry.outgoing) {
                    val live = livePaymentsByTxId[entry.txId.lowercase()] ?: return@mapNotNull null
                    DmMessage(
                        id = "pay_summary:out:${entry.txId.lowercase()}",
                        timeMs = live.createdAtMs,
                        fromMe = true,
                        text = labels.youSent(KaspaUnit.plain(live.amountSompi)),
                        route = DmRoute.NOSTR,
                        isPaymentSummary = true
                    )
                } else {
                    val relayConfirmedForInbox = peerKnown &&
                        entry.verifiedByRelay &&
                        !entry.relayRefuted &&
                        !entry.refuted &&
                        !entry.kaspaSigHex.isNullOrBlank() &&
                        cleanOwnWallet != null &&
                        entry.address.trim().equals(cleanOwnWallet, ignoreCase = true)
                    val label = when {
                        entry.verifiedOnNetwork || relayConfirmedForInbox ->
                            labels.received(KaspaUnit.plain(entry.amountSompi))
                        ChatPaymentProtocol.targetsDifferentWallet(entry.address, ownWalletAddress) ->
                            labels.otherWallet
                        else -> labels.unverified
                    }
                    DmMessage(
                        id = "pay_summary:in:${entry.txId.lowercase()}",
                        timeMs = entry.timestampMs,
                        fromMe = false,
                        text = label,
                        route = DmRoute.NOSTR,
                        isPaymentSummary = true
                    )
                }
            }
            if (msgs.isEmpty()) return@mapNotNull null
            val alias = "nostr_${peer.take(16)}"
            runCatching { AccountAliasRegistry.put(alias, peer) }
            val canonicalKey = runCatching { ContactStore.canonicalConversationId(alias) }.getOrDefault(alias)
            val resolvedAliases = runCatching { ContactStore.aliasesForConversation(alias) }.getOrDefault(setOf(alias)) + alias + canonicalKey
            DmConversationInput(
                key = canonicalKey,
                accountPubkey = peer,
                noiseFingerprint = null,
                nickname = null,
                aliases = resolvedAliases,
                messages = msgs
            )
        }
}

internal fun baseChatPaymentInboxInputs(
    ownerPubkey: String,
    entries: List<BaseChatPaymentEntry>,
    livePaymentsByTxHash: Map<String, BasePaymentRecord>,
    labels: ChatPaymentPreviewLabels = ChatPaymentPreviewLabels(),
    ownBaseAddress: String? = null
): List<DmConversationInput> {
    val normOwner = ownerPubkey.trim().lowercase()
    if (normOwner.isEmpty()) return emptyList()
    return entries
        .asSequence()
        .filter { !it.hiddenInChat && it.matchesOwner(normOwner) }
        .groupBy { it.peerPubkey.trim().lowercase() }
        .mapNotNull { (peer, list) ->
            if (!HEX64.matches(peer)) return@mapNotNull null
            val msgs = list.mapNotNull { entry ->
                val amount = entry.amountOrNull() ?: return@mapNotNull null
                val amtText = if (amount.asset == AssetId.USDC_BASE) {
                    BaseWalletUiLogic.formatUsdcAmount(amount)
                } else {
                    BaseWalletUiLogic.formatEthAmount(amount)
                }
                if (entry.outgoing) {
                    val live = livePaymentsByTxHash[entry.txHash.lowercase()]
                    DmMessage(
                        id = "base_pay_summary:out:${entry.txHash.lowercase()}",
                        timeMs = live?.createdAtMs ?: entry.timestampMs,
                        fromMe = true,
                        text = "You sent $amtText",
                        route = DmRoute.NOSTR,
                        isPaymentSummary = true
                    )
                } else {
                    val label = when {
                        entry.verified -> "Received $amtText"
                        BaseChatPaymentProtocol.targetsDifferentWallet(entry.address, ownBaseAddress) ->
                            labels.baseOtherWallet(amount.asset.symbol)
                        else -> labels.baseUnverified(amount.asset.symbol)
                    }
                    DmMessage(
                        id = "base_pay_summary:in:${entry.txHash.lowercase()}",
                        timeMs = entry.timestampMs,
                        fromMe = false,
                        text = label,
                        route = DmRoute.NOSTR,
                        isPaymentSummary = true
                    )
                }
            }
            if (msgs.isEmpty()) return@mapNotNull null
            val alias = "nostr_${peer.take(16)}"
            runCatching { AccountAliasRegistry.put(alias, peer) }
            val canonicalKey = runCatching { ContactStore.canonicalConversationId(alias) }.getOrDefault(alias)
            val resolvedAliases = runCatching { ContactStore.aliasesForConversation(alias) }.getOrDefault(setOf(alias)) + alias + canonicalKey
            DmConversationInput(
                key = canonicalKey,
                accountPubkey = peer,
                noiseFingerprint = null,
                nickname = null,
                aliases = resolvedAliases,
                messages = msgs
            )
        }
}

internal val LocalInboxState = androidx.compose.runtime.compositionLocalOf<InboxState?> { null }

@Composable
fun rememberInbox(vm: AppCoordinator): InboxState {
    LocalInboxState.current?.let { return it }
    return computeInbox(vm)
}

@Composable
internal fun computeInbox(vm: AppCoordinator): InboxState {
    val context = LocalContext.current
    val chats by vm.privateChats.collectAsState()
    val connectedPeers by vm.connectedPeers.collectAsState()
    val nicknames by vm.peerNicknames.collectAsState()
    val myNickname by vm.nickname.collectAsState()
    val unread by vm.unreadPrivateMessages.collectAsState()
    val follows by FeedNetwork.follows.collectAsState()
    val accepted by InboxPrefs.accepted.collectAsState()
    val account by FeedAccount.state.collectAsState()
    val ownPubkey = account.publicKeyHex.orEmpty().lowercase()
    val paymentEntries by ChatPaymentStore.entries.collectAsState()
    val basePaymentEntries by BaseChatPaymentStore.entries.collectAsState()
    val baseWalletHandle = rememberBaseWalletHandle()
    val walletEngine = remember(context) { KaspaWalletRuntime.engine(context) }
    val walletState by walletEngine.state.collectAsState()

    val livePaymentsByTxId = remember(walletState.payments) {
        walletState.payments.associateBy { it.txId.lowercase() }
    }
    val liveBasePaymentsByTxHash = remember(baseWalletHandle.payments) {
        baseWalletHandle.payments.associateBy { it.txHash.lowercase() }
    }
    LaunchedEffect(paymentEntries, basePaymentEntries, ownPubkey) {
        if (ownPubkey.isNotEmpty()) {
            paymentEntries
                .filter { it.matchesOwner(ownPubkey) }
                .forEach { entry ->
                    val peer = entry.peerPubkey.trim().lowercase()
                    if (HEX64.matches(peer)) {
                        AccountAliasRegistry.put("nostr_${peer.take(16)}", peer)
                    }
                }
            basePaymentEntries
                .filter { it.matchesOwner(ownPubkey) }
                .forEach { entry ->
                    val peer = entry.peerPubkey.trim().lowercase()
                    if (HEX64.matches(peer)) {
                        AccountAliasRegistry.put("nostr_${peer.take(16)}", peer)
                    }
                }
        }
    }

    val nearbyAccountPeers = remember(connectedPeers, chats.size) {
        try {
            GatewayService.shared.verifiedNearbyAccountPeers().associate { it.peerId to it.nostrPubkeyHex }
        } catch (_: Exception) {
            emptyMap()
        }
    }
    val payPreviewLabels = remember(context) {
        ChatPaymentPreviewLabels(
            youSent = { amt -> context.getString(R.string.p5_inbox_pay_you_sent, amt) },
            received = { amt -> context.getString(R.string.p5_inbox_pay_received, amt) },
            unverified = context.getString(R.string.p5_inbox_pay_unverified),
            otherWallet = context.getString(R.string.p5_inbox_pay_other_wallet),
            baseUnverified = { symbol -> context.getString(R.string.p5_inbox_pay_base_unverified, symbol) },
            baseOtherWallet = { symbol -> context.getString(R.string.p5_inbox_pay_base_other_wallet, symbol) }
        )
    }
    val state = remember(chats, nicknames, myNickname, unread, follows, accepted, nearbyAccountPeers, paymentEntries, basePaymentEntries, livePaymentsByTxId, liveBasePaymentsByTxHash, ownPubkey, payPreviewLabels, walletState.address, baseWalletHandle.ownBaseAddress) {
        val textInputs = inboxInputs(context, chats, nicknames, myNickname, vm.myPeerID, nearbyAccountPeers)
        val chattedPeers = textInputs.mapNotNullTo(HashSet()) { input ->
            input.accountPubkey?.trim()?.lowercase()?.takeIf { input.messages.any { m -> m.fromMe } }
        }
        val outgoingPeers = paymentEntries.mapNotNullTo(HashSet()) { entry ->
            entry.peerPubkey.trim().lowercase().takeIf { entry.outgoing && !entry.hiddenInChat && entry.matchesOwner(ownPubkey) }
        }
        basePaymentEntries.forEach { entry ->
            if (entry.outgoing && !entry.hiddenInChat && entry.matchesOwner(ownPubkey)) {
                outgoingPeers.add(entry.peerPubkey.trim().lowercase())
            }
        }
        val payInputs = chatPaymentInboxInputs(
            ownerPubkey = ownPubkey,
            entries = paymentEntries,
            livePaymentsByTxId = livePaymentsByTxId,
            labels = payPreviewLabels,
            ownWalletAddress = walletState.address,
            isKnownPeer = { peer ->
                follows.any { it.equals(peer, ignoreCase = true) } ||
                    accepted.any { it.equals(peer, ignoreCase = true) || it.equals("acct:$peer", ignoreCase = true) } ||
                    peer in chattedPeers ||
                    peer in outgoingPeers
            }
        )
        val basePayInputs = baseChatPaymentInboxInputs(
            ownerPubkey = ownPubkey,
            entries = basePaymentEntries,
            livePaymentsByTxHash = liveBasePaymentsByTxHash,
            labels = payPreviewLabels,
            ownBaseAddress = baseWalletHandle.ownBaseAddress
        )
        val merged = InboxLogic.merge(textInputs + payInputs + basePayInputs)
        val (inbox, requests) = InboxLogic.split(merged, follows, accepted)
        InboxState(inbox, requests, unread)
    }
    SideEffect {
        RequestGate.update(state.requests.flatMap { c -> c.aliases + listOfNotNull(c.accountPubkey, c.id) })
        RequestGate.updateAllowed(state.inbox.flatMap { c -> c.aliases + listOfNotNull(c.accountPubkey, c.id) })
    }
    return state
}
