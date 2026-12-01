package com.bitchat.android.shell

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.bitchat.android.R
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.gateway.GatewayService
import com.bitchat.android.kaspa.KaspaWalletRuntime
import com.bitchat.android.kaspa.PaymentRecord
import com.bitchat.android.kaspa.core.KaspaUnit
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.BitchatMessageType
import com.bitchat.android.model.DeliveryStatus
import com.bitchat.android.nostr.GeohashAliasRegistry
import com.bitchat.android.services.ContactDirectory
import com.bitchat.android.services.ContactIdentityResolver
import com.bitchat.android.services.RequestGate
import com.bitchat.android.services.VerifiedAccountBindings
import com.bitchat.android.ui.ChatViewModel
import com.bitchat.android.ui.isFromSelf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Requests the user accepted (moved to the inbox). Small prefs; nothing else about a conversation is stored here. */
object InboxPrefs {
    private const val PREFS = "shell_p5"
    private const val KEY = "accepted_requests"
    private val _accepted = MutableStateFlow<Set<String>>(emptySet())
    val accepted: StateFlow<Set<String>> = _accepted

    fun load(context: Context) {
        _accepted.value = try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getStringSet(KEY, emptySet())?.toSet() ?: emptySet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    fun accept(context: Context, conversationId: String) {
        _accepted.value = _accepted.value + conversationId
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putStringSet(KEY, _accepted.value).apply()
        } catch (_: Exception) {
        }
    }

    fun wipe(context: Context) {
        _accepted.value = emptySet()
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
        } catch (_: Exception) {
        }
    }
}

/** The merged conversations of the phone, split into the inbox and the requests. */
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

internal fun toDm(m: BitchatMessage, mine: Boolean, route: DmRoute): DmMessage {
    val isImage = m.type == BitchatMessageType.Image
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

/** Builds the pure inputs from the stored private chats. Never logs message text. */
internal fun inboxInputs(
    context: Context,
    chats: Map<String, List<BitchatMessage>>,
    nicknames: Map<String, String>,
    myNickname: String,
    myPeerID: String,
    nearbyAccountPeers: Map<String, String>
): List<DmConversationInput> = chats.mapNotNull { (key, messages) ->
    val visibleMessages = messages.filter { it.sender != "system" }
    if (visibleMessages.isEmpty()) return@mapNotNull null
    val isNostrAlias = key.startsWith("nostr_")
    val route = if (isNostrAlias) DmRoute.NOSTR else DmRoute.MESH
    val resolution = try { ContactDirectory.resolve(key) } catch (_: Exception) { null }
    val fingerprint = ContactIdentityResolver.fingerprintFromContactConversationId(resolution?.conversationID ?: key)
        ?: resolution?.noisePublicKey?.let { ContactIdentityResolver.fingerprintHex(it) }
    // Only proven bindings join a mesh conversation to an account; favorites' claimed npub is never used.
    val account = InboxIdentity.accountFor(
        nostrAliasPubkey = if (isNostrAlias) GeohashAliasRegistry.get(key) else null,
        signedSenderPubkey = if (isNostrAlias) visibleMessages.firstNotNullOfOrNull { it.senderNostrPubkey } else null,
        liveVerifiedBinding = if (isNostrAlias) null else nearbyAccountPeers[key],
        storedVerifiedBinding = if (isNostrAlias) null else VerifiedAccountBindings.accountForFingerprint(context, fingerprint)
    )
    val nickname = nicknames[key]
        ?: resolution?.displayName
        ?: visibleMessages.firstOrNull { !it.isFromSelf(myNickname, myPeerID) }?.sender?.takeIf { it != "system" }
    val baseAliases = try { ContactDirectory.aliasesForConversation(key) } catch (_: Exception) { setOf(key) }
    val aliases = baseAliases + key +
        listOfNotNull(account?.let { ContactIdentityResolver.nostrAliasForPubkey(it) })
    DmConversationInput(
        key = key,
        accountPubkey = account,
        noiseFingerprint = fingerprint,
        nickname = nickname,
        aliases = aliases,
        messages = visibleMessages.map { toDm(it, it.isFromSelf(myNickname, myPeerID), route) }
    )
}

/** Localized preview strings for chat payment rows in Messages and Requests. */
internal data class ChatPaymentPreviewLabels(
    val youSent: (String) -> String = { amt -> "You sent $amt \$KAS" },
    val received: (String) -> String = { amt -> "Received $amt \$KAS" },
    val unverified: String = "Payment · not yet checked",
    val otherWallet: String = "Payment · sent to another wallet"
)

/**
 * Builds [DmConversationInput] entries from [ChatPaymentStore] so payment-only NIP-17 conversations
 * appear in Messages or Requests with accurate previews and timestamps.
 */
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
        ?.takeIf { com.bitchat.android.kaspa.core.KaspaAddress.isValid(it) }
    return entries
        .asSequence()
        .filter { it.matchesOwner(normOwner) }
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
                        !entry.kaspaSigHex.isNullOrBlank() &&
                        cleanOwnWallet != null &&
                        entry.address.trim().equals(cleanOwnWallet, ignoreCase = true)
                    val label = when {
                        entry.verifiedOnNetwork || relayConfirmedForInbox ->
                            labels.received(KaspaUnit.plain(entry.amountSompi))
                        com.bitchat.android.kaspa.ChatPaymentProtocol.targetsDifferentWallet(entry.address, ownWalletAddress) ->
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
            runCatching { GeohashAliasRegistry.put(alias, peer) }
            val canonicalKey = runCatching { ContactDirectory.canonicalConversationId(alias) }.getOrDefault(alias)
            val resolvedAliases = runCatching { ContactDirectory.aliasesForConversation(alias) }.getOrDefault(setOf(alias)) + alias + canonicalKey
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

/** The live inbox. Also keeps [RequestGate] current so no read receipt goes out for a request. */
@Composable
fun rememberInbox(vm: ChatViewModel): InboxState {
    val context = LocalContext.current
    val chats by vm.privateChats.collectAsState()
    val nicknames by vm.peerNicknames.collectAsState()
    val myNickname by vm.nickname.collectAsState()
    val unread by vm.unreadPrivateMessages.collectAsState()
    val follows by FeedNetwork.follows.collectAsState()
    val accepted by InboxPrefs.accepted.collectAsState()
    val account by FeedAccount.state.collectAsState()
    val ownPubkey = account.publicKeyHex.orEmpty().lowercase()
    val paymentEntries by ChatPaymentStore.entries.collectAsState()
    val walletEngine = remember(context) { KaspaWalletRuntime.engine(context) }
    val walletState by walletEngine.state.collectAsState()

    val livePaymentsByTxId = remember(walletState.payments) {
        walletState.payments.associateBy { it.txId.lowercase() }
    }
    LaunchedEffect(paymentEntries, ownPubkey) {
        if (ownPubkey.isNotEmpty()) {
            paymentEntries
                .filter { it.matchesOwner(ownPubkey) }
                .forEach { entry ->
                    val peer = entry.peerPubkey.trim().lowercase()
                    if (HEX64.matches(peer)) {
                        GeohashAliasRegistry.put("nostr_${peer.take(16)}", peer)
                    }
                }
        }
    }

    val nearbyAccountPeers = try {
        GatewayService.shared.verifiedNearbyAccountPeers().associate { it.peerId to it.nostrPubkeyHex }
    } catch (_: Exception) {
        emptyMap()
    }
    val payPreviewLabels = remember(context) {
        ChatPaymentPreviewLabels(
            youSent = { amt -> context.getString(R.string.p5_inbox_pay_you_sent, amt) },
            received = { amt -> context.getString(R.string.p5_inbox_pay_received, amt) },
            unverified = context.getString(R.string.p5_inbox_pay_unverified),
            otherWallet = context.getString(R.string.p5_inbox_pay_other_wallet)
        )
    }
    val state = remember(chats, nicknames, myNickname, unread, follows, accepted, nearbyAccountPeers, paymentEntries, livePaymentsByTxId, ownPubkey, payPreviewLabels, walletState.address) {
        val textInputs = inboxInputs(context, chats, nicknames, myNickname, vm.myPeerID, nearbyAccountPeers)
        val chattedPeers = textInputs.mapNotNullTo(HashSet()) { input ->
            input.accountPubkey?.trim()?.lowercase()?.takeIf { input.messages.any { m -> m.fromMe } }
        }
        val outgoingPeers = paymentEntries.mapNotNullTo(HashSet()) { entry ->
            entry.peerPubkey.trim().lowercase().takeIf { entry.outgoing && entry.matchesOwner(ownPubkey) }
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
        val merged = InboxLogic.merge(textInputs + payInputs)
        val (inbox, requests) = InboxLogic.split(merged, follows, accepted)
        InboxState(inbox, requests, unread)
    }
    // Update RequestGate synchronously via SideEffect (not async LaunchedEffect) with both
    // blocked request keys and explicitly allowed inbox keys.
    SideEffect {
        RequestGate.update(state.requests.flatMap { c -> c.aliases + listOfNotNull(c.accountPubkey, c.id) })
        RequestGate.updateAllowed(state.inbox.flatMap { c -> c.aliases + listOfNotNull(c.accountPubkey, c.id) })
    }
    return state
}
