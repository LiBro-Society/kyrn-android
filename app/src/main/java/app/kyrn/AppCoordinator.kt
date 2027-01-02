package app.kyrn

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.kyrn.base.BaseWalletRuntime
import app.kyrn.features.media.MediaHelper
import app.kyrn.feed.CrashReporter
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.Nip05Verifier
import app.kyrn.kaspa.KaspaPreferenceManager
import app.kyrn.model.ChatMessage
import app.kyrn.model.ChatMessageType
import app.kyrn.model.DeliveryStatus
import app.kyrn.net.RouteController
import app.kyrn.nostr.AccountAliasRegistry
import app.kyrn.nostr.DmRecipients
import app.kyrn.nostr.DmSendFailures
import app.kyrn.nostr.NostrIdentityBridge
import app.kyrn.nostr.OnlineDmService
import app.kyrn.nostr.PqOwnPrekeys
import app.kyrn.nostr.PqPins
import app.kyrn.nostr.PqPrekeyRecheck
import app.kyrn.nostr.RelayPool
import app.kyrn.service.KyrnNotifier
import app.kyrn.service.LinkServiceHolder
import app.kyrn.service.SyncForegroundService
import app.kyrn.services.BlockedPeerStore
import app.kyrn.services.ChatListPreferences
import app.kyrn.services.ChatStateHub
import app.kyrn.services.ChatStore
import app.kyrn.services.ContactStore
import app.kyrn.services.DeletedPrivateConversation
import app.kyrn.services.MessageCoordinator
import app.kyrn.services.MessageOutboxDatabase
import app.kyrn.services.SeenMessageLedger
import app.kyrn.services.SimpleSpamGuard
import app.kyrn.services.VerifiedAccountBindings
import app.kyrn.shell.AlertsSeen
import app.kyrn.shell.ChatPaymentStore
import app.kyrn.shell.CircleSignals
import app.kyrn.shell.DmGating
import app.kyrn.shell.InboxPrefs
import app.kyrn.shell.NearbyBatteryHintPrefs
import app.kyrn.util.KyrnConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Date
import java.util.UUID

data class LegacyPrivateMediaConsentRequest(
    val requestId: String = "",
    val fileName: String = "",
    val recipientNickname: String = "",
    val warning: String = ""
)

class AppCoordinator(application: Application) : AndroidViewModel(application) {
    private val appContext = application.applicationContext
    private val chatListPreferences by lazy { ChatListPreferences.getInstance(appContext) }
    private val seenLedger by lazy { SeenMessageLedger.getInstance(appContext) }

    private val _privateChats = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())
    val privateChats: StateFlow<Map<String, List<ChatMessage>>> = _privateChats.asStateFlow()

    private val _unreadPrivateMessages = MutableStateFlow<Set<String>>(emptySet())
    val unreadPrivateMessages: StateFlow<Set<String>> = _unreadPrivateMessages.asStateFlow()

    private val _connectedPeers = MutableStateFlow<List<String>>(emptyList())
    val connectedPeers: StateFlow<List<String>> = _connectedPeers.asStateFlow()

    private val _peerNicknames = MutableStateFlow<Map<String, String>>(emptyMap())
    val peerNicknames: StateFlow<Map<String, String>> = _peerNicknames.asStateFlow()

    private val _nickname = MutableStateFlow(ChatStateHub.nickname.value)
    val nickname: StateFlow<String> = _nickname.asStateFlow()

    private val _privateChatSheetPeer = MutableStateFlow<String?>(null)
    val privateChatSheetPeer: StateFlow<String?> = _privateChatSheetPeer.asStateFlow()

    private val _peerSessionStates = MutableStateFlow<Map<String, String>>(emptyMap())
    val peerSessionStates: StateFlow<Map<String, String>> = _peerSessionStates.asStateFlow()

    private val _privateMediaErrors = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val privateMediaErrors: SharedFlow<String> = _privateMediaErrors.asSharedFlow()

    private val _legacyPrivateMediaConsents =
        MutableStateFlow<Map<String, LegacyPrivateMediaConsentRequest>>(emptyMap())
    val legacyPrivateMediaConsents: StateFlow<Map<String, LegacyPrivateMediaConsentRequest>> =
        _legacyPrivateMediaConsents.asStateFlow()

    val myPeerID: String
        get() = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()?.take(16).orEmpty()

    @Volatile
    private var panicInProgress = false
    private val panicMutex = Mutex()

    init {
        val savedNick = runCatching { BlockedPeerStore.loadNickname(appContext) }.getOrNull()
        if (!savedNick.isNullOrBlank() && ChatStateHub.nickname.value.isBlank()) {
            ChatStateHub.setNickname(savedNick)
        }
        viewModelScope.launch {
            ChatStateHub.privateMessages.collect { chats ->
                _privateChats.value = ContactStore.canonicalizePrivateChats(chats)
            }
        }
        viewModelScope.launch {
            ChatStateHub.unreadPrivateMessageCounts.collect { counts ->
                _unreadPrivateMessages.value = counts.filterValues { it > 0 }.keys
            }
        }
        viewModelScope.launch {
            ChatStateHub.nickname.collect { nick ->
                _nickname.value = nick
            }
        }
        viewModelScope.launch {
            LinkServiceHolder.controllerFlow.collectLatest { controller ->
                if (controller == null) {
                    applyNearbyPeers(emptyList())
                } else {
                    controller.verifiedPeers.collect { active ->
                        applyNearbyPeers(active)
                    }
                }
            }
        }
        viewModelScope.launch(Dispatchers.Default) {
            while (true) {
                delay(PEER_POLL_INTERVAL_MS)
                val controller = LinkServiceHolder.tryGetLinkController()
                if (controller != null && controller.verifiedPeers.value.isNotEmpty()) {
                    controller.refreshVerifiedPeers()
                }
            }
        }
    }

    private fun applyNearbyPeers(active: List<app.kyrn.link.crypto.VerifiedNearbyPeer>) {
        val ids = active.map { it.peerId }
        val names = active.associate { peer ->
            peer.peerId to peer.nickname.ifBlank { peer.peerId.take(8) }
        }
        val sessions = active.associate { it.peerId to "verified" }
        _connectedPeers.value = ids
        _peerNicknames.value = names
        _peerSessionStates.value = sessions
        ChatStateHub.setTransportPeers(LAYER_B_TRANSPORT_ID, ids)
        ChatStateHub.setTransportDirectPeers(LAYER_B_TRANSPORT_ID, ids)
    }

    fun showPrivateChatSheet(peerID: String) {
        val safe = KyrnNotifier.sanitizePeerId(peerID) ?: return
        _privateChatSheetPeer.value = ContactStore.canonicalConversationId(safe)
    }

    fun hidePrivateChatSheet() {
        _privateChatSheetPeer.value = null
    }

    suspend fun startPrivateChat(peerID: String) {
        val canonicalID = ContactStore.canonicalConversationId(peerID)
        withContext(Dispatchers.IO) {
            ChatStateHub.loadPrivateConversationHistory(canonicalID)
        }
        ChatStateHub.setSelectedPrivateChatPeer(canonicalID)
        ChatStateHub.clearUnreadPrivateChat(canonicalID)
        ChatStateHub.setPrivateConversationRead(canonicalID, isRead = true)
        KyrnNotifier.acknowledgeConversation(appContext, canonicalID)

        (AccountAliasRegistry.get(peerID) ?: AccountAliasRegistry.get(canonicalID))?.let { accountHex ->
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { DmRecipients.refreshOnChatOpen(appContext, accountHex) }
                runCatching { PqPrekeyRecheck.onChatOpen(appContext, accountHex) }
            }
        }
    }

    fun endPrivateChat() {
        val current = ChatStateHub.selectedPrivateChatPeer.value
        ChatStateHub.setSelectedPrivateChatPeer(null)
        if (current != null) {
            ChatStateHub.releasePrivateConversationHistory(current)
        }
        hidePrivateChatSheet()
    }

    fun clearPrivateUnreadForAliases(primaryKey: String, aliases: Set<String>) {
        val all = (aliases + primaryKey).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        all.forEach { key ->
            val canonical = ContactStore.canonicalConversationId(key)
            ChatStateHub.clearUnreadPrivateChat(key)
            ChatStateHub.clearUnreadPrivateChat(canonical)
        }
    }

    fun sendDirectMessage(
        peerID: String,
        content: String,
        onAccepted: (Boolean) -> Unit = {}
    ) {
        val rawPeer = peerID.trim()
        if (rawPeer.isEmpty() || content.isEmpty()) {
            onAccepted(false)
            return
        }
        val destination = ContactStore.canonicalConversationId(rawPeer)
        val recipientNick = _peerNicknames.value[destination]
            ?: ContactStore.resolve(destination).displayName
            ?: destination.take(8)
        val messageId = UUID.randomUUID().toString().uppercase()
        val msg = ChatMessage(
            id = messageId,
            sender = _nickname.value.ifBlank { myPeerID },
            content = content,
            type = ChatMessageType.Text,
            timestamp = Date(),
            isPrivate = true,
            recipientNickname = recipientNick,
            senderPeerID = myPeerID,
            deliveryStatus = DeliveryStatus.Sending
        )

        viewModelScope.launch {
            val persisted = withContext(Dispatchers.IO) {
                ChatStateHub.addPrivateMessageDurably(
                    peerID = destination,
                    msg = msg,
                    forceRead = true
                )
            }
            if (!persisted) {
                onAccepted(false)
                return@launch
            }
            routeDirectMessage(content, destination, recipientNick, messageId)
            onAccepted(true)
        }
    }

    fun retryFailedTextSend(
        messageId: String,
        expectedConversationKeys: Set<String>? = null
    ): Boolean {
        val chats = _privateChats.value
        val candidateKeys = expectedConversationKeys ?: chats.keys
        val (conversationID, msg) = candidateKeys.firstNotNullOfOrNull { k ->
            chats[k]?.firstOrNull { it.id == messageId }?.let { k to it }
        } ?: return false
        if (msg.type != ChatMessageType.Text) return false
        val isOwnFailed = msg.isFromSelf(_nickname.value, myPeerID) ||
            (msg.sender != "system" && msg.senderNostrPubkey == null && msg.senderPeerID != conversationID)
        if (msg.deliveryStatus !is DeliveryStatus.Failed || msg.content.isEmpty() || !isOwnFailed) {
            return true
        }
        if (BlockedPeerStore.isPeerBlocked(appContext, conversationID)) return true
        val peerHex = AccountAliasRegistry.get(conversationID)
            ?: ContactStore.resolve(conversationID).nostrPubkey?.let(ContactStore::nostrPubkeyHex)
        if (peerHex != null) {
            if (BlockedPeerStore.isAccountBlocked(appContext, peerHex)) return true
            if (!DmGating.canMessage(FeedNetwork.profiles.value[peerHex.lowercase()])) return true
        }
        DmSendFailures.clear(messageId)
        ChatStateHub.updatePrivateMessageStatus(messageId, DeliveryStatus.Sending, conversationID)
        val recipientNick = _peerNicknames.value[conversationID] ?: ""
        routeDirectMessage(msg.content, conversationID, recipientNick, messageId)
        return true
    }

    fun sendImageNote(toPeerIDOrNull: String?, channelOrNull: String?, filePath: String) {
        runCatching {
            val outgoingRoot = java.io.File(appContext.filesDir, "images/outgoing").canonicalFile
            val candidate = java.io.File(filePath).canonicalFile
            if (candidate.isFile && candidate.path.startsWith(outgoingRoot.path + java.io.File.separator)) {
                candidate.delete()
            }
        }
        _privateMediaErrors.tryEmit("Offline mesh photo transfer is not available in this build.")
    }

    fun retryFailedMediaSend(messageId: String, recipientMeshPeerID: String) = Unit

    fun approveLegacyPrivateMedia(requestId: String) = Unit

    fun cancelLegacyPrivateMedia(requestId: String) = Unit

    fun deletePrivateMessage(messageID: String) {
        if (messageID.isBlank()) return
        val convKey = _privateChats.value.entries
            .firstOrNull { (_, list) -> list.any { it.id == messageID } }
            ?.key
        if (convKey != null) {
            ChatStateHub.removePrivateMessage(convKey, messageID)
        } else {
            ChatStateHub.removePrivateMessage(messageID)
        }
        seenLedger.remove(setOf(messageID))
    }

    internal suspend fun deletePrivateConversation(peerOrConversationID: String): DeletedPrivateConversation? {
        val canonicalID = ContactStore.canonicalConversationId(peerOrConversationID)
        val wasPinned = chatListPreferences.isPinned(canonicalID)
        val wasMuted = chatListPreferences.isMuted(canonicalID)
        val draft = chatListPreferences.draftFor(canonicalID)
        val deletion = withContext(Dispatchers.IO) {
            ChatStateHub.deletePrivateConversationAndWait(canonicalID)
        }?.copy(
            wasPinned = wasPinned,
            wasMuted = wasMuted,
            draft = draft
        ) ?: return null
        chatListPreferences.removeConversation(canonicalID)
        seenLedger.remove(deletion.messageIDs)
        val resolvedPeerPubkey = AccountAliasRegistry.get(canonicalID)
            ?: AccountAliasRegistry.get(peerOrConversationID)
            ?: canonicalID.takeIf { it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' } }
        resolvedPeerPubkey?.let { pub ->
            runCatching { ChatPaymentStore.removePeer(appContext, pub) }
        }
        KyrnNotifier.acknowledgeConversation(appContext, canonicalID)
        if (ChatStateHub.selectedPrivateChatPeer.value
                ?.let(ContactStore::canonicalConversationId)
                ?.equals(canonicalID, ignoreCase = true) == true
        ) {
            ChatStateHub.setSelectedPrivateChatPeer(null)
        }
        if (_privateChatSheetPeer.value
                ?.let(ContactStore::canonicalConversationId)
                ?.equals(canonicalID, ignoreCase = true) == true
        ) {
            hidePrivateChatSheet()
        }
        return deletion
    }

    fun panicClearAllData() {
        if (panicInProgress) return
        panicInProgress = true
        viewModelScope.launch {
            try {
                performPanicWipe()
            } finally {
                panicInProgress = false
            }
        }
    }

    suspend fun performPanicWipe(): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        panicMutex.withLock {
            FeedAccount.beginExternalPanicWipe()
            try {
                runCatching { SyncForegroundService.stop(appContext, byUser = true) }
                val linkWiped = runCatching {
                    LinkServiceHolder.wipeAndReset(appContext, resetGatewayPreferences = true)
                }.getOrDefault(false)
                val torWiped = runCatching {
                    RouteController.wipeTorState(appContext)
                }.getOrDefault(false)
                runCatching { OnlineDmService.clearState() }
                runCatching { OnlineDmService.getInstance(getApplication()).clearAll() }
                runCatching { RelayPool.getInstance(appContext).clearAllOnPanic() }
                runCatching { KyrnNotifier.clearAllForAccountReset(appContext) }
                CircleSignals.pendingSelectCircleId = null

                val conversationsCleared = runCatching {
                    ChatStateHub.panicClearPrivateConversations(appContext)
                }.getOrElse {
                    runCatching { appContext.deleteDatabase(ChatStore.DB_NAME) }
                    false
                }
                ChatStateHub.clear()
                ChatStateHub.setNickname("")

                val accountWiped = runCatching {
                    FeedAccount.wipe(appContext, includeMeshAndLocalStores = false)
                }.getOrDefault(false)
                val baseWiped = runCatching {
                    BaseWalletRuntime.wipe(appContext)
                }.getOrDefault(false)
                val bindingsWiped = runCatching {
                    VerifiedAccountBindings.wipe(appContext)
                }.getOrDefault(false)
                val identityVaultWiped = runCatching {
                    FeedAccount.wipeIdentityVault(appContext)
                }.getOrDefault(false)
                val pqOwnWiped = runCatching { PqOwnPrekeys.wipe(appContext) }.getOrDefault(false)
                val pqPinsWiped = runCatching { PqPins.wipe(appContext) }.getOrDefault(false)
                val dmRecipientsWiped = runCatching { DmRecipients.wipe(appContext) }.getOrDefault(false)
                runCatching { DmSendFailures.clearAll() }
                runCatching { PqPrekeyRecheck.clear() }

                val outboxCleared = runCatching {
                    val router = MessageCoordinator.tryGetInstance()
                    if (router != null) {
                        router.clearAll()
                    } else {
                        MessageOutboxDatabase.clearStoredOutbox(appContext)
                    }
                }.getOrDefault(false) || runCatching {
                    appContext.deleteDatabase(MessageOutboxDatabase.DEFAULT_DATABASE_NAME)
                }.getOrDefault(false)

                val seenCleared = runCatching { seenLedger.clear() }.getOrDefault(false)
                val mediaCleared = runCatching { MediaHelper.clearAllMedia(appContext) }.getOrDefault(false)
                val contactsCleared = runCatching { ContactStore.clearAll(appContext) }.getOrDefault(false)
                val aliasesCleared = runCatching { AccountAliasRegistry.clear(appContext) }.getOrDefault(false)
                val listPrefsCleared = runCatching { chatListPreferences.clearAll() }.getOrDefault(false)
                val kaspaPrefsWiped = runCatching { KaspaPreferenceManager.wipe(appContext) }.getOrDefault(false)
                val chatPaymentsCleared = runCatching { ChatPaymentStore.clear(appContext) }.getOrDefault(false)
                val blockedPeersCleared = runCatching { BlockedPeerStore.clearAll(appContext) }.getOrDefault(false)
                val inboxCleared = runCatching { InboxPrefs.wipe(appContext) }.getOrDefault(false)
                val swapTradesCleared = runCatching { app.kyrn.swap.SwapTradeStore.wipe(appContext) }.getOrDefault(false)
                val playSessionsCleared = runCatching { app.kyrn.play.core.PlayService.wipe(appContext) }.getOrDefault(false)
                val starterPacksCleared = runCatching { app.kyrn.feed.StarterPacks.clearCache(appContext) }.getOrDefault(false)
                val webViewWiped = runCatching { app.kyrn.feed.media.YouTubePlayerCleanup.wipeAll(appContext) }.getOrDefault(false)
                val peerAvailCleared = runCatching {
                    appContext.getSharedPreferences("peer_availability_notifications", Context.MODE_PRIVATE)
                        .edit().clear().commit()
                }.getOrDefault(false)

                runCatching { AlertsSeen.clear(appContext) }
                runCatching { NearbyBatteryHintPrefs.clear(appContext) }
                runCatching { CrashReporter.dismiss(appContext) }
                runCatching { SimpleSpamGuard.shared.reset() }
                runCatching { NostrIdentityBridge.clearAllAssociations(appContext) }
                runCatching { Nip05Verifier.clearCache() }

                val wipeComplete = accountWiped &&
                    linkWiped &&
                    torWiped &&
                    baseWiped &&
                    conversationsCleared &&
                    outboxCleared &&
                    seenCleared &&
                    mediaCleared &&
                    bindingsWiped &&
                    identityVaultWiped &&
                    pqOwnWiped &&
                    pqPinsWiped &&
                    dmRecipientsWiped &&
                    contactsCleared &&
                    aliasesCleared &&
                    listPrefsCleared &&
                    kaspaPrefsWiped &&
                    chatPaymentsCleared &&
                    blockedPeersCleared &&
                    inboxCleared &&
                    swapTradesCleared &&
                    playSessionsCleared &&
                    starterPacksCleared &&
                    webViewWiped &&
                    peerAvailCleared

                if (wipeComplete) {
                    runCatching { OnlineDmService.resetSubscriptions() }
                    runCatching { ChatStateHub.resumePrivateConversationsAfterPanic() }
                }

                _connectedPeers.value = emptyList()
                _peerNicknames.value = emptyMap()
                _peerSessionStates.value = emptyMap()
                _privateChatSheetPeer.value = null

                if (wipeComplete) {
                    runCatching {
                        val intent = Intent(KyrnConstants.Intents.ACTION_FORCE_FINISH).apply {
                            setPackage(appContext.packageName)
                        }
                        appContext.sendBroadcast(intent, KyrnConstants.Intents.permissionForceFinish(appContext))
                    }
                }
                wipeComplete
            } finally {
                FeedAccount.endExternalPanicWipe()
            }
        }
    }

    private fun routeDirectMessage(
        messageContent: String,
        resolvedPeerID: String,
        recipientNickname: String,
        messageId: String
    ) {
        val controller = LinkServiceHolder.tryGetLinkController()
        val router = if (controller != null) {
            MessageCoordinator.getInstance(appContext, controller)
        } else {
            MessageCoordinator.getInstance(appContext, bridge = null)
        }
        val route = router.sendPrivate(
            messageContent,
            resolvedPeerID,
            recipientNickname,
            messageId
        )
        val accountHex = AccountAliasRegistry.get(resolvedPeerID)
        if (route == MessageCoordinator.RouteResult.NOSTR) {
            if (accountHex == null) {
                DmSendFailures.applySent(messageId) {
                    ChatStateHub.updatePrivateMessageStatus(messageId, it, resolvedPeerID)
                }
            } else {
                val memKind = DmRecipients.cachedKindInMemory(accountHex)
                if (memKind != null) {
                    if (memKind.getsAppPackets) {
                        DmSendFailures.applySent(messageId) {
                            ChatStateHub.updatePrivateMessageStatus(messageId, it, resolvedPeerID)
                        }
                    }
                } else {
                    viewModelScope.launch(Dispatchers.IO) {
                        val getsApp = DmRecipients.cachedKind(appContext, accountHex).getsAppPackets
                        if (getsApp) {
                            DmSendFailures.applySent(messageId) {
                                ChatStateHub.updatePrivateMessageStatus(messageId, it, resolvedPeerID)
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val LAYER_B_TRANSPORT_ID = "layer_b_l2cap"
        private const val PEER_POLL_INTERVAL_MS = 5_000L
    }
}
