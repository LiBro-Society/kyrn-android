package app.kyrn.services

import android.content.Context
import android.util.Log
import app.kyrn.feed.FeedAccount
import app.kyrn.link.ble.LinkController
import app.kyrn.link.sync.EnqueueOutcome
import app.kyrn.link.sync.LinkEnvelope
import app.kyrn.model.ChatMessage
import app.kyrn.model.DeliveryStatus
import app.kyrn.nostr.AccountAliasRegistry
import app.kyrn.nostr.DmWrapKeys
import app.kyrn.nostr.Nip17Cipher
import app.kyrn.nostr.NostrIdentityBridge
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.OnlineDmService
import app.kyrn.nostr.PqKeyUnusableException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

interface OfflineTransportBridge {
    val myPeerID: String
    fun isPeerDirectlyReachable(peerID: String): Boolean
    fun hasEstablishedSession(peerID: String): Boolean
    fun initiateSession(peerID: String)
    fun sendPrivateMessage(content: String, toPeerID: String, recipientNickname: String, messageID: String): Boolean
    fun sendReadReceipt(messageID: String, toPeerID: String, readerNickname: String)
    fun sendDeliveryAck(messageID: String, toPeerID: String)
    fun sendFavoriteNotification(toPeerID: String, isFavorite: Boolean)
    fun getPeerNicknames(): Map<String, String> = emptyMap()
    fun enqueueOfflineGiftWrap(recipientPubkeyHex: String, content: String, messageID: String): Boolean = false
}

class LinkOfflineTransportBridge(
    private val controller: LinkController,
    private val ownPubkeyHexProvider: () -> String? = { FeedAccount.state.value.publicKeyHex },
    private val wrapAndEnqueue: (recipientPubkeyHex: String, content: String, messageID: String) -> Boolean = { _, _, _ -> false }
) : OfflineTransportBridge {
    override val myPeerID: String
        get() = ownPubkeyHexProvider()?.trim()?.lowercase()?.take(16).orEmpty()

    override fun isPeerDirectlyReachable(peerID: String): Boolean =
        controller.peerRegistry.getByPeerId(peerID) != null

    override fun hasEstablishedSession(peerID: String): Boolean =
        controller.peerRegistry.getByPeerId(peerID) != null

    override fun initiateSession(peerID: String) = Unit

    override fun sendPrivateMessage(content: String, toPeerID: String, recipientNickname: String, messageID: String): Boolean {
        val peerPubkey = controller.peerRegistry.getByPeerId(toPeerID)?.accountPubkeyHex ?: return false
        return wrapAndEnqueue(peerPubkey, content, messageID)
    }

    override fun sendReadReceipt(messageID: String, toPeerID: String, readerNickname: String) = Unit

    override fun sendDeliveryAck(messageID: String, toPeerID: String) = Unit

    override fun sendFavoriteNotification(toPeerID: String, isFavorite: Boolean) = Unit

    override fun getPeerNicknames(): Map<String, String> =
        controller.peerRegistry.activePeers().associate { peer ->
            peer.peerId to peer.nickname.ifBlank { peer.peerId.take(8) }
        }

    override fun enqueueOfflineGiftWrap(recipientPubkeyHex: String, content: String, messageID: String): Boolean =
        wrapAndEnqueue(recipientPubkeyHex, content, messageID)
}

object ChatStateHub {
    const val MAX_PUBLIC_TIMELINE_MESSAGES = 500
    const val MAX_RETAINED_CHANNEL_TIMELINES = 32
    private const val MAX_PUBLIC_MESSAGES = MAX_PUBLIC_TIMELINE_MESSAGES
    private const val MAX_CHANNEL_MESSAGES = MAX_PUBLIC_TIMELINE_MESSAGES
    private val recentPublicIds = LinkedHashSet<String>()

    private val lock = Any()
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val stateEpoch = AtomicLong(0L)
    private val conversationMutationGen = java.util.concurrent.ConcurrentHashMap<String, AtomicLong>()
    private val unreadMutationGen = java.util.concurrent.ConcurrentHashMap<String, AtomicLong>()

    @Volatile
    private var chatStore: ChatStore? = null

    @Volatile
    private var seenLedger: SeenMessageLedger? = null

    private val locallyClearedUnreadInEpoch = HashSet<String>()
    private val deletedConversationsInEpoch = HashSet<String>()
    private val deletedMessagesInEpoch = HashSet<String>()

    @Volatile
    private var panicSuspended: Boolean = false

    private val transportPeers = LinkedHashMap<String, List<String>>()
    private val transportDirectPeers = LinkedHashMap<String, Set<String>>()

    private val _peers = MutableStateFlow<List<String>>(emptyList())
    val peers: StateFlow<List<String>> = _peers.asStateFlow()

    private val _directPeers = MutableStateFlow<Set<String>>(emptySet())
    val directPeers: StateFlow<Set<String>> = _directPeers.asStateFlow()

    private val _publicMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val publicMessages: StateFlow<List<ChatMessage>> = _publicMessages.asStateFlow()

    private val _privateMessages = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())
    val privateMessages: StateFlow<Map<String, List<ChatMessage>>> = _privateMessages.asStateFlow()

    private val _readPrivateMessageIDs = MutableStateFlow<Set<String>>(emptySet())
    val readPrivateMessageIDs: StateFlow<Set<String>> = _readPrivateMessageIDs.asStateFlow()

    private val _unreadPrivateMessageCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val unreadPrivateMessageCounts: StateFlow<Map<String, Int>> = _unreadPrivateMessageCounts.asStateFlow()

    private val _privateConversationDisplayNames = MutableStateFlow<Map<String, String>>(emptyMap())
    val privateConversationDisplayNames: StateFlow<Map<String, String>> = _privateConversationDisplayNames.asStateFlow()

    private val _nickname = MutableStateFlow("")
    val nickname: StateFlow<String> = _nickname.asStateFlow()

    private val _selectedPrivateChatPeer = MutableStateFlow<String?>(null)
    val selectedPrivateChatPeer: StateFlow<String?> = _selectedPrivateChatPeer.asStateFlow()

    private val _channelMessages = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())
    val channelMessages: StateFlow<Map<String, List<ChatMessage>>> = _channelMessages.asStateFlow()

    private val defaultStoreState = MutableStateFlow<ConversationStoreState>(ConversationStoreState.Ready)
    val conversationStoreState: StateFlow<ConversationStoreState>
        get() = chatStore?.storeState ?: defaultStoreState.asStateFlow()

    fun hasConversationPersistence(): Boolean = chatStore != null

    fun setChatStoreForTest(store: ChatStore?) {
        chatStore = store
    }

    fun initializeConversationPersistence(context: Context) {
        val app = context.applicationContext
        val store = ChatStore.getInstance(app)
        chatStore = store
        seenLedger = runCatching { SeenMessageLedger.getInstance(app) }.getOrNull()
        panicSuspended = false
        val epoch = synchronized(lock) {
            locallyClearedUnreadInEpoch.clear()
            deletedConversationsInEpoch.clear()
            deletedMessagesInEpoch.clear()
            unreadMutationGen.clear()
            stateEpoch.incrementAndGet()
        }
        store.initialize { snapshot -> applySnapshot(snapshot, epoch) }
    }

    fun reloadConversationPersistence(context: Context) {
        val app = context.applicationContext
        val store = ChatStore.getInstance(app)
        chatStore = store
        seenLedger = runCatching { SeenMessageLedger.getInstance(app) }.getOrNull()
        panicSuspended = false
        val epoch = synchronized(lock) {
            locallyClearedUnreadInEpoch.clear()
            deletedConversationsInEpoch.clear()
            deletedMessagesInEpoch.clear()
            unreadMutationGen.clear()
            stateEpoch.incrementAndGet()
        }
        store.reload { snapshot -> applySnapshot(snapshot, epoch) }
    }

    fun setPeers(ids: List<String>) = synchronized(lock) {
        _peers.value = ids.distinct()
    }

    fun setNickname(nickname: String) {
        _nickname.value = nickname
    }

    fun setSelectedPrivateChatPeer(peerID: String?) {
        _selectedPrivateChatPeer.value = peerID
    }

    internal fun replacePrivateChats(chats: Map<String, List<ChatMessage>>) = synchronized(lock) {
        _privateMessages.value = chats
    }

    fun setTransportPeers(transportId: String, ids: List<String>) = synchronized(lock) {
        transportPeers[transportId] = ids.distinct()
        _peers.value = transportPeers.values.flatten().distinct()
    }

    fun clearTransportPeers(transportId: String) = synchronized(lock) {
        transportPeers.remove(transportId)
        _peers.value = transportPeers.values.flatten().distinct()
    }

    fun setTransportDirectPeers(transportId: String, ids: Collection<String>) = synchronized(lock) {
        transportDirectPeers[transportId] = ids.toSet()
        _directPeers.value = transportDirectPeers.values.flatten().toSet()
    }

    fun clearTransportDirectPeers(transportId: String) = synchronized(lock) {
        transportDirectPeers.remove(transportId)
        _directPeers.value = transportDirectPeers.values.flatten().toSet()
    }

    fun getDirectPeers(): Set<String> = _directPeers.value

    fun hasKnownPrivateConversation(conversationID: String): Boolean {
        val canonical = ContactStore.canonicalConversationId(conversationID)
        return canonical in _privateMessages.value || conversationID in _privateMessages.value
    }

    suspend fun loadPrivateConversationHistory(conversationID: String): Boolean {
        if (panicSuspended) return false
        val epoch = stateEpoch.get()
        val store = chatStore ?: return false
        val canonical = ContactStore.canonicalConversationId(conversationID)
        val snap = store.loadConversationAndWait(canonical) ?: return false
        val msgs = snap.messagesByConversation[canonical] ?: return false
        synchronized(lock) {
            if (panicSuspended || stateEpoch.get() != epoch) return false
            MessageArrivalOrder.restore(snap.arrivalSequences, snap.receivedAtByMessageId)
            val next = _privateMessages.value.toMutableMap()
            next[canonical] = MessageArrivalOrder.order(msgs)
            _privateMessages.value = next
            _readPrivateMessageIDs.value = _readPrivateMessageIDs.value + snap.readMessageIds
        }
        return true
    }

    fun addPublicMessage(msg: ChatMessage) = synchronized(lock) {
        val current = _publicMessages.value
        if (msg.id in recentPublicIds || current.any { it.id == msg.id }) return
        recentPublicIds.add(msg.id)
        while (recentPublicIds.size > 10_000) {
            val it = recentPublicIds.iterator()
            if (it.hasNext()) { it.next(); it.remove() } else break
        }
        _publicMessages.value = (current + msg).takeLast(MAX_PUBLIC_MESSAGES)
    }

    fun upsertPublicMessage(msg: ChatMessage) = synchronized(lock) {
        val current = _publicMessages.value.toMutableList()
        val idx = current.indexOfFirst { it.id == msg.id }
        if (idx >= 0) {
            current[idx] = msg
            _publicMessages.value = current
        } else {
            addPublicMessage(msg)
        }
    }

    fun clearPublicTimelines() = synchronized(lock) {
        recentPublicIds.clear()
        _publicMessages.value = emptyList()
    }

    fun addChannelMessage(channel: String, msg: ChatMessage) = synchronized(lock) {
        val map = LinkedHashMap(_channelMessages.value)
        val existing = map.remove(channel).orEmpty()
        if (existing.any { it.id == msg.id }) {
            map[channel] = existing
            return
        }
        map[channel] = (existing + msg).takeLast(MAX_CHANNEL_MESSAGES)
        while (map.size > MAX_RETAINED_CHANNEL_TIMELINES) {
            val eldest = map.keys.firstOrNull() ?: break
            map.remove(eldest)
        }
        _channelMessages.value = map
    }

    fun clearChannelMessages(channel: String, remove: Boolean = false) = synchronized(lock) {
        val map = _channelMessages.value.toMutableMap()
        if (remove) {
            map.remove(channel)
        } else if (channel in map) {
            map[channel] = emptyList()
        }
        _channelMessages.value = map
    }

    fun addPrivateMessage(
        peerID: String,
        msg: ChatMessage,
        suppressUnread: Boolean = false,
        forceRead: Boolean = false
    ): Boolean = addPrivateMessageDurably(peerID, msg, suppressUnread = suppressUnread || forceRead)

    fun addPrivateMessageDurably(
        peerID: String,
        msg: ChatMessage,
        suppressUnread: Boolean = false,
        forceRead: Boolean = false
    ): Boolean {
        val effectiveSuppress = suppressUnread || forceRead
        if (panicSuspended) return false
        val canonical = ContactStore.canonicalConversationId(peerID)
        val seq = MessageArrivalOrder.record(msg.id)
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (panicSuspended) return false
            val map = _privateMessages.value.toMutableMap()
            val list = map[canonical]?.toMutableList() ?: mutableListOf()
            if (list.any { it.id == msg.id }) return false

            val isSelected = _selectedPrivateChatPeer.value?.let {
                ContactStore.canonicalConversationId(it) == canonical
            } == true
            val isIncoming = msg.sender != _nickname.value
            val shouldIncrementUnread = isIncoming && !effectiveSuppress && !isSelected
            val unreadMap = _unreadPrivateMessageCounts.value.toMutableMap()
            val unreadAfter = if (shouldIncrementUnread) {
                (unreadMap[canonical] ?: 0) + 1
            } else {
                unreadMap[canonical] ?: 0
            }
            val names = _privateConversationDisplayNames.value.toMutableMap()
            val displayName = names[canonical] ?: msg.sender.takeIf { it.isNotBlank() && isIncoming }

            val store = chatStore
            if (store != null) {
                val owner = ChatStore.currentOwnerPubkey()
                val insertStatus = store.insertMessageIfAbsent(
                    conversationId = canonical,
                    message = msg,
                    arrivalSeq = seq,
                    receivedAtMs = now,
                    isRead = effectiveSuppress || isSelected || !isIncoming,
                    displayName = displayName,
                    incrementUnread = shouldIncrementUnread,
                    owner = owner,
                    onInserted = {
                        if (shouldIncrementUnread) {
                            unreadMutationGen.computeIfAbsent(canonical) { AtomicLong(0L) }.incrementAndGet()
                        }
                    }
                )
                if (insertStatus != MessageInsertStatus.INSERTED) return false
            } else if (shouldIncrementUnread) {
                unreadMutationGen.computeIfAbsent(canonical) { AtomicLong(0L) }.incrementAndGet()
            }

            deletedConversationsInEpoch.remove(canonical)
            deletedMessagesInEpoch.remove(msg.id)
            list.add(msg)
            val ordered = MessageArrivalOrder.order(list).takeLast(ChatStore.MAX_MESSAGES_PER_CONVERSATION)
            map[canonical] = ordered
            _privateMessages.value = map

            if (shouldIncrementUnread) {
                locallyClearedUnreadInEpoch.remove(canonical)
                unreadMap[canonical] = unreadAfter
                _unreadPrivateMessageCounts.value = unreadMap
            } else if (effectiveSuppress || isSelected || !isIncoming) {
                _readPrivateMessageIDs.value = _readPrivateMessageIDs.value + msg.id
            }
            if (msg.sender.isNotBlank() && isIncoming && canonical !in names) {
                names[canonical] = msg.sender
                _privateConversationDisplayNames.value = names
            }
            return true
        }
    }

    fun updatePrivateMessageStatus(
        messageID: String,
        status: DeliveryStatus,
        conversationID: String? = null
    ) {
        if (panicSuspended) return
        if (status is DeliveryStatus.Sent && app.kyrn.nostr.DmSendFailures.hasFailed(messageID)) return
        val targetConv = conversationID?.takeIf { it.isNotBlank() }?.let(ContactStore::canonicalConversationId)
            ?: return
        val epoch = stateEpoch.get()
        val owner = ChatStore.currentOwnerPubkey()
        var updated = false
        synchronized(lock) {
            if (panicSuspended || stateEpoch.get() != epoch) return
            val current = _privateMessages.value.toMutableMap()
            val list = current[targetConv] ?: return
            val idx = list.indexOfFirst { it.id == messageID }
            if (idx >= 0) {
                val copy = list.toMutableList()
                copy[idx] = copy[idx].copy(deliveryStatus = status)
                current[targetConv] = copy
                _privateMessages.value = current
                updated = true
            }
        }
        if (!updated) return
        val store = chatStore ?: return
        ioScope.launch {
            store.updateDeliveryStatus(targetConv, messageID, status, owner = owner) {
                !panicSuspended && stateEpoch.get() == epoch
            }
        }
    }

    fun updatePrivateMessageForwardSecrecy(messageID: String, isForwardSecret: Boolean, conversationID: String? = null) {
        val targetConv = conversationID?.takeIf { it.isNotBlank() }?.let(ContactStore::canonicalConversationId)
        synchronized(lock) {
            val current = _privateMessages.value.toMutableMap()
            val keysToScan = if (targetConv != null) listOfNotNull(targetConv.takeIf { it in current }) else current.keys.toList()
            var changed = false
            for (convId in keysToScan) {
                val list = current[convId] ?: continue
                val idx = list.indexOfFirst { it.id == messageID }
                if (idx >= 0) {
                    val copy = list.toMutableList()
                    copy[idx] = copy[idx].copy(isForwardSecret = isForwardSecret)
                    current[convId] = copy
                    changed = true
                }
            }
            if (changed) _privateMessages.value = current
        }
    }

    fun markPrivateMessageRead(messageID: String, conversationID: String? = null) {
        if (panicSuspended) return
        val epoch = stateEpoch.get()
        val owner = ChatStore.currentOwnerPubkey()
        synchronized(lock) {
            if (panicSuspended || stateEpoch.get() != epoch) return
            _readPrivateMessageIDs.value = _readPrivateMessageIDs.value + messageID
        }
        val conv = conversationID?.takeIf { it.isNotBlank() }?.let(ContactStore::canonicalConversationId) ?: return
        chatStore?.let { store ->
            ioScope.launch {
                store.markMessageRead(conv, messageID, owner = owner) {
                    !panicSuspended && stateEpoch.get() == epoch
                }
            }
        }
    }

    fun isPrivateMessageRead(messageID: String): Boolean = messageID in _readPrivateMessageIDs.value

    fun setPrivateConversationRead(conversationID: String, isRead: Boolean = true): Boolean {
        if (panicSuspended) return false
        val epoch = stateEpoch.get()
        val owner = ChatStore.currentOwnerPubkey()
        val canonical = ContactStore.canonicalConversationId(conversationID)
        val nextCount = if (isRead) 0 else maxOf(1, _unreadPrivateMessageCounts.value[canonical] ?: 1)
        val msgIdsToMarkRead: List<String>
        val myUnreadGen: Long
        synchronized(lock) {
            if (panicSuspended || stateEpoch.get() != epoch) return false
            myUnreadGen = unreadMutationGen.computeIfAbsent(canonical) { AtomicLong(0L) }.incrementAndGet()
            val unread = _unreadPrivateMessageCounts.value.toMutableMap()
            if (isRead) {
                locallyClearedUnreadInEpoch.add(canonical)
                unread.remove(canonical)
                unread.remove(conversationID)
                msgIdsToMarkRead = _privateMessages.value[canonical].orEmpty().map { it.id }
                if (msgIdsToMarkRead.isNotEmpty()) {
                    _readPrivateMessageIDs.value = _readPrivateMessageIDs.value + msgIdsToMarkRead
                }
            } else {
                locallyClearedUnreadInEpoch.remove(canonical)
                unread[canonical] = nextCount
                msgIdsToMarkRead = emptyList()
            }
            _unreadPrivateMessageCounts.value = unread
        }
        val ledger = seenLedger
        if (isRead && ledger != null && msgIdsToMarkRead.isNotEmpty()) {
            ioScope.launch {
                if (!panicSuspended && stateEpoch.get() == epoch) {
                    msgIdsToMarkRead.forEach { ledger.markReadLocally(it) }
                }
            }
        }
        chatStore?.let { store ->
            ioScope.launch {
                store.setUnreadCount(canonical, nextCount, owner = owner) {
                    !panicSuspended && stateEpoch.get() == epoch &&
                        unreadMutationGen[canonical]?.get() == myUnreadGen
                }
            }
        }
        return true
    }

    fun releasePrivateConversationHistory(conversationID: String) {
        val canonical = ContactStore.canonicalConversationId(conversationID)
        synchronized(lock) {
            val map = _privateMessages.value.toMutableMap()
            val list = map[canonical] ?: return
            if (list.size > 1) {
                map[canonical] = list.takeLast(1)
                _privateMessages.value = map
            }
        }
    }

    fun awaitConversationPersistence() {
        runCatching {
            val pending = ioScope.coroutineContext[Job]?.children?.toList().orEmpty()
            if (pending.isNotEmpty()) {
                runBlocking { pending.forEach { it.join() } }
            }
        }
    }

    suspend fun awaitConversationPersistenceSuspend() {
        runCatching {
            val pending = ioScope.coroutineContext[Job]?.children?.toList().orEmpty()
            pending.forEach { it.join() }
        }
    }

    fun reconcilePeerConversations(aliases: PeerConversationReconciler.PeerAliases) {
        unifyPrivateChatsIntoPeer(aliases.canonicalConversationID, aliases.aliases + aliases.peerID)
    }

    fun updatePrivateConversationDisplayNames(namesByPeerOrConv: Map<String, String>) {
        if (namesByPeerOrConv.isEmpty()) return
        synchronized(lock) {
            val next = _privateConversationDisplayNames.value.toMutableMap()
            var changed = false
            namesByPeerOrConv.forEach { (peerOrConv, name) ->
                if (name.isBlank()) return@forEach
                val canonical = ContactStore.canonicalConversationId(peerOrConv)
                if (next[canonical] != name) {
                    next[canonical] = name
                    changed = true
                }
            }
            if (changed) _privateConversationDisplayNames.value = next
        }
    }

    fun clearUnreadPrivateChat(conversationID: String) {
        if (panicSuspended) return
        val epoch = stateEpoch.get()
        val owner = ChatStore.currentOwnerPubkey()
        val canonical = ContactStore.canonicalConversationId(conversationID)
        val msgIdsToMarkRead: List<String>
        val myUnreadGen: Long
        synchronized(lock) {
            if (panicSuspended || stateEpoch.get() != epoch) return
            myUnreadGen = unreadMutationGen.computeIfAbsent(canonical) { AtomicLong(0L) }.incrementAndGet()
            locallyClearedUnreadInEpoch.add(canonical)
            val unread = _unreadPrivateMessageCounts.value.toMutableMap()
            unread.remove(canonical)
            unread.remove(conversationID)
            _unreadPrivateMessageCounts.value = unread
            msgIdsToMarkRead = _privateMessages.value[canonical].orEmpty().map { it.id }
            if (msgIdsToMarkRead.isNotEmpty()) {
                _readPrivateMessageIDs.value = _readPrivateMessageIDs.value + msgIdsToMarkRead
            }
        }
        val ledger = seenLedger
        if (ledger != null && msgIdsToMarkRead.isNotEmpty()) {
            ioScope.launch {
                if (!panicSuspended && stateEpoch.get() == epoch) {
                    msgIdsToMarkRead.forEach { ledger.markReadLocally(it) }
                }
            }
        }
        chatStore?.let { store ->
            ioScope.launch {
                store.setUnreadCount(canonical, 0, owner = owner) {
                    !panicSuspended && stateEpoch.get() == epoch &&
                        unreadMutationGen[canonical]?.get() == myUnreadGen
                }
            }
        }
    }

    fun incrementUnreadPrivateChatNotice(conversationID: String): Boolean {
        if (panicSuspended) return false
        val epoch = stateEpoch.get()
        val owner = ChatStore.currentOwnerPubkey()
        val canonical = ContactStore.canonicalConversationId(conversationID)
        val isSelected = _selectedPrivateChatPeer.value?.let {
            ContactStore.canonicalConversationId(it) == canonical
        } == true
        if (isSelected) return false
        val nextCount: Int
        val myUnreadGen: Long
        synchronized(lock) {
            if (panicSuspended || stateEpoch.get() != epoch) return false
            myUnreadGen = unreadMutationGen.computeIfAbsent(canonical) { AtomicLong(0L) }.incrementAndGet()
            locallyClearedUnreadInEpoch.remove(canonical)
            val unread = _unreadPrivateMessageCounts.value.toMutableMap()
            nextCount = (unread[canonical] ?: 0) + 1
            unread[canonical] = nextCount
            _unreadPrivateMessageCounts.value = unread
        }
        chatStore?.let { store ->
            ioScope.launch {
                store.setUnreadCount(canonical, nextCount, owner = owner) {
                    !panicSuspended && stateEpoch.get() == epoch &&
                        unreadMutationGen[canonical]?.get() == myUnreadGen
                }
            }
        }
        return true
    }

    fun removePrivateMessage(conversationID: String, messageID: String? = null) {
        if (panicSuspended) return
        val epoch = stateEpoch.get()
        val owner = ChatStore.currentOwnerPubkey()
        if (messageID == null) {
            val targetMsgId = conversationID
            val touched = LinkedHashSet<String>()
            synchronized(lock) {
                if (panicSuspended || stateEpoch.get() != epoch) return
                deletedMessagesInEpoch.add(targetMsgId)
                val map = _privateMessages.value.toMutableMap()
                val unread = _unreadPrivateMessageCounts.value.toMutableMap()
                var unreadChanged = false
                map.keys.toList().forEach { conv ->
                    val list = map[conv] ?: return@forEach
                    val filtered = list.filterNot { it.id == targetMsgId }
                    if (filtered.size != list.size) {
                        if (filtered.isEmpty()) {
                            map.remove(conv)
                            if (unread.remove(conv) != null) unreadChanged = true
                        } else {
                            map[conv] = filtered
                        }
                        touched.add(conv)
                        touched.addAll(ContactStore.aliasesForConversation(conv))
                    }
                }
                if (touched.isNotEmpty()) _privateMessages.value = map
                if (unreadChanged) _unreadPrivateMessageCounts.value = unread
            }
            chatStore?.let { store ->
                ioScope.launch {
                    store.deleteMessageAcrossAliases(touched, targetMsgId, owner = owner) {
                        !panicSuspended && stateEpoch.get() == epoch
                    }
                }
            }
            return
        }
        val canonical = ContactStore.canonicalConversationId(conversationID)
        val candidateKeys = LinkedHashSet<String>().apply {
            add(canonical)
            conversationID.trim().takeIf { it.isNotEmpty() }?.let(::add)
            addAll(ContactStore.aliasesForConversation(conversationID))
            addAll(ContactStore.aliasesForConversation(canonical))
        }
        val touched = LinkedHashSet<String>(candidateKeys)
        synchronized(lock) {
            if (panicSuspended || stateEpoch.get() != epoch) return
            deletedMessagesInEpoch.add(messageID)
            val map = _privateMessages.value.toMutableMap()
            val unread = _unreadPrivateMessageCounts.value.toMutableMap()
            var changed = false
            var unreadChanged = false
            map.keys.toList().forEach { convKey ->
                val list = map[convKey] ?: return@forEach
                val matchesConv = convKey in candidateKeys ||
                    ContactStore.canonicalConversationId(convKey) == canonical ||
                    list.any { it.id == messageID }
                if (!matchesConv) return@forEach
                val filtered = list.filterNot { it.id == messageID }
                if (filtered.size != list.size) {
                    if (filtered.isEmpty()) {
                        map.remove(convKey)
                        if (unread.remove(convKey) != null) unreadChanged = true
                    } else {
                        map[convKey] = filtered
                    }
                    touched.add(convKey)
                    touched.addAll(ContactStore.aliasesForConversation(convKey))
                    changed = true
                }
            }
            if (changed) _privateMessages.value = map
            if (unreadChanged) _unreadPrivateMessageCounts.value = unread
        }
        chatStore?.let { store ->
            ioScope.launch {
                store.deleteMessageAcrossAliases(touched, messageID, owner = owner) {
                    !panicSuspended && stateEpoch.get() == epoch
                }
            }
        }
    }

    internal fun deletePrivateConversationAndWait(conversationID: String): DeletedPrivateConversation? =
        deletePrivateConversationInternal(conversationID, waitForPersistence = true)

    internal fun restoreDeletedConversation(deletion: DeletedPrivateConversation): Boolean {
        if (panicSuspended) return false
        val epoch = stateEpoch.get()
        val canonical = ContactStore.canonicalConversationId(deletion.conversationID)
        val myGen = conversationMutationGen.computeIfAbsent(canonical) { AtomicLong(0L) }.incrementAndGet()
        val owner = ChatStore.currentOwnerPubkey()
        val store = chatStore
        val arrivalSeqs = deletion.messages.associate { it.id to MessageArrivalOrder.record(it.id) }
        if (store != null) {
            val ok = store.restoreConversation(
                conversationId = canonical,
                messages = deletion.messages,
                arrivalSeqs = arrivalSeqs,
                displayName = deletion.displayName,
                unreadCount = deletion.unreadCount,
                owner = owner,
                shouldContinue = {
                    !panicSuspended && stateEpoch.get() == epoch && conversationMutationGen[canonical]?.get() == myGen
                }
            )
            if (!ok) return false
        }
        synchronized(lock) {
            if (panicSuspended || stateEpoch.get() != epoch || conversationMutationGen[canonical]?.get() != myGen) {
                return false
            }
            val map = _privateMessages.value.toMutableMap()
            map[canonical] = MessageArrivalOrder.order(deletion.messages)
            _privateMessages.value = map
            if (deletion.unreadCount > 0) {
                val unread = _unreadPrivateMessageCounts.value.toMutableMap()
                unread[canonical] = deletion.unreadCount
                _unreadPrivateMessageCounts.value = unread
            }
            deletedConversationsInEpoch.remove(canonical)
            deletion.messages.forEach { deletedMessagesInEpoch.remove(it.id) }
            unreadMutationGen.computeIfAbsent(canonical) { AtomicLong(0L) }.incrementAndGet()
            deletion.displayName?.let { name ->
                val names = _privateConversationDisplayNames.value.toMutableMap()
                names[canonical] = name
                _privateConversationDisplayNames.value = names
            }
        }
        return true
    }

    internal fun deletePrivateConversation(conversationID: String): DeletedPrivateConversation? =
        deletePrivateConversationInternal(conversationID, waitForPersistence = false)

    private fun deletePrivateConversationInternal(
        conversationID: String,
        waitForPersistence: Boolean
    ): DeletedPrivateConversation? {
        if (panicSuspended) return null
        val epoch = stateEpoch.get()
        val owner = ChatStore.currentOwnerPubkey()
        val canonical = ContactStore.canonicalConversationId(conversationID)
        val keysToDelete = LinkedHashSet<String>().apply {
            add(canonical)
            conversationID.trim().takeIf { it.isNotEmpty() }?.let(::add)
            addAll(ContactStore.aliasesForConversation(conversationID))
            addAll(ContactStore.aliasesForConversation(canonical))
        }
        val myGen = conversationMutationGen.computeIfAbsent(canonical) { AtomicLong(0L) }.incrementAndGet()
        val deleted: DeletedPrivateConversation?
        synchronized(lock) {
            if (panicSuspended || stateEpoch.get() != epoch) return null
            val map = _privateMessages.value.toMutableMap()
            val unread = _unreadPrivateMessageCounts.value.toMutableMap()
            val names = _privateConversationDisplayNames.value.toMutableMap()
            val matchedKeys = map.keys.filter { k ->
                k in keysToDelete || ContactStore.canonicalConversationId(k) == canonical
            }
            keysToDelete.addAll(matchedKeys)
            val combinedMsgs = ArrayList<ChatMessage>()
            val seenMsgIds = HashSet<String>()
            var totalUnread = 0
            var savedName: String? = null
            keysToDelete.forEach { k ->
                map.remove(k)?.forEach { msg ->
                    if (seenMsgIds.add(msg.id)) combinedMsgs.add(msg)
                }
                unread.remove(k)?.let { totalUnread += it }
                names.remove(k)?.let { if (savedName == null) savedName = it }
                deletedConversationsInEpoch.add(k)
            }
            combinedMsgs.forEach { deletedMessagesInEpoch.add(it.id) }
            unreadMutationGen.computeIfAbsent(canonical) { AtomicLong(0L) }.incrementAndGet()
            _privateMessages.value = map
            _unreadPrivateMessageCounts.value = unread
            _privateConversationDisplayNames.value = names
            deleted = if (combinedMsgs.isNotEmpty() || matchedKeys.isNotEmpty()) {
                DeletedPrivateConversation(
                    canonical,
                    MessageArrivalOrder.order(combinedMsgs),
                    totalUnread,
                    savedName
                )
            } else {
                null
            }
        }
        chatStore?.let { store ->
            val guard = {
                !panicSuspended && stateEpoch.get() == epoch && conversationMutationGen[canonical]?.get() == myGen
            }
            if (waitForPersistence) {
                store.deleteConversations(keysToDelete, owner = owner, shouldContinue = guard)
            } else {
                ioScope.launch {
                    store.deleteConversations(keysToDelete, owner = owner, shouldContinue = guard)
                }
            }
        }
        return deleted
    }

    fun canonicalizePrivateChats() = synchronized(lock) {
        _privateMessages.value = ContactStore.canonicalizePrivateChats(_privateMessages.value)
    }

    fun unifyPrivateChatsIntoPeer(targetPeerID: String, keysToMerge: Collection<String>) = synchronized(lock) {
        val target = ContactStore.canonicalConversationId(targetPeerID)
        val mergeKeys = (keysToMerge + targetPeerID)
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != target }
            .distinct()
        if (mergeKeys.isEmpty()) return
        val map = _privateMessages.value.toMutableMap()
        val targetList = map[target]?.toMutableList() ?: mutableListOf()
        val seen = targetList.mapTo(HashSet()) { it.id }
        var merged = false
        mergeKeys.forEach { k ->
            val list = map.remove(k) ?: return@forEach
            list.forEach { msg -> if (seen.add(msg.id)) targetList.add(msg) }
            merged = true
        }
        if (merged) {
            map[target] = MessageArrivalOrder.order(targetList)
            _privateMessages.value = map
        }
    }

    fun panicClearPrivateConversations(context: Context? = null): Boolean {
        panicSuspended = true
        stateEpoch.incrementAndGet()
        val pending = ioScope.coroutineContext[Job]?.children?.toList().orEmpty()
        pending.forEach { it.cancel() }
        if (pending.isNotEmpty()) {
            runCatching { runBlocking { pending.forEach { it.join() } } }
        }
        clear()
        val store = chatStore ?: context?.let { ChatStore.getInstance(it.applicationContext) } ?: return false
        return store.wipe()
    }

    fun clearPrivateConversationsForOtherOwners(
        context: Context? = null,
        preserveOwnerPubkey: String
    ): Boolean {
        panicSuspended = true
        stateEpoch.incrementAndGet()
        val pending = ioScope.coroutineContext[Job]?.children?.toList().orEmpty()
        pending.forEach { it.cancel() }
        if (pending.isNotEmpty()) {
            runCatching { runBlocking { pending.forEach { it.join() } } }
        }
        clear()
        val store = chatStore ?: context?.let { ChatStore.getInstance(it.applicationContext) } ?: return false
        return store.clearOtherOwners(preserveOwnerPubkey)
    }

    fun resumePrivateConversationsAfterPanic() {
        panicSuspended = false
    }

    fun clear() = synchronized(lock) {
        stateEpoch.incrementAndGet()
        locallyClearedUnreadInEpoch.clear()
        deletedConversationsInEpoch.clear()
        deletedMessagesInEpoch.clear()
        unreadMutationGen.clear()
        recentPublicIds.clear()
        transportPeers.clear()
        transportDirectPeers.clear()
        _peers.value = emptyList()
        _directPeers.value = emptySet()
        _publicMessages.value = emptyList()
        _privateMessages.value = emptyMap()
        _readPrivateMessageIDs.value = emptySet()
        _unreadPrivateMessageCounts.value = emptyMap()
        _privateConversationDisplayNames.value = emptyMap()
        _selectedPrivateChatPeer.value = null
        _channelMessages.value = emptyMap()
        _nickname.value = ""
        MessageArrivalOrder.clear()
    }

    private fun applySnapshot(snapshot: PersistedConversationSnapshot, expectedEpoch: Long) = synchronized(lock) {
        if (panicSuspended || stateEpoch.get() != expectedEpoch) return
        MessageArrivalOrder.restore(snapshot.arrivalSequences, snapshot.receivedAtByMessageId)

        val mergedMessages = LinkedHashMap<String, List<ChatMessage>>()
        val allConvs = (snapshot.messagesByConversation.keys + _privateMessages.value.keys)
        for (conv in allConvs) {
            if (conv in deletedConversationsInEpoch) continue
            val byId = LinkedHashMap<String, ChatMessage>()
            snapshot.messagesByConversation[conv].orEmpty().forEach {
                if (it.id !in deletedMessagesInEpoch) byId[it.id] = it
            }
            _privateMessages.value[conv].orEmpty().forEach {
                if (it.id !in deletedMessagesInEpoch) byId.putIfAbsent(it.id, it)
            }
            if (byId.isNotEmpty()) {
                mergedMessages[conv] = MessageArrivalOrder.order(byId.values.toList())
                    .takeLast(ChatStore.MAX_MESSAGES_PER_CONVERSATION)
            }
        }
        _privateMessages.value = mergedMessages

        val mergedUnread = LinkedHashMap<String, Int>()
        for ((conv, count) in snapshot.unreadCounts) {
            if (count > 0 && conv !in locallyClearedUnreadInEpoch && conv !in deletedConversationsInEpoch) {
                mergedUnread[conv] = count
            }
        }
        for ((conv, count) in _unreadPrivateMessageCounts.value) {
            if (count > 0 && conv !in locallyClearedUnreadInEpoch && conv !in deletedConversationsInEpoch) {
                mergedUnread[conv] = maxOf(mergedUnread[conv] ?: 0, count)
            }
        }
        _unreadPrivateMessageCounts.value = mergedUnread

        val mergedNames = LinkedHashMap(snapshot.displayNames)
        _privateConversationDisplayNames.value.forEach { (k, v) ->
            if (v.isNotBlank()) mergedNames.putIfAbsent(k, v)
        }
        _privateConversationDisplayNames.value = mergedNames
        _readPrivateMessageIDs.value = _readPrivateMessageIDs.value + snapshot.readMessageIds
    }
}

class MessageCoordinator internal constructor(
    private val context: Context,
    private var offlineBridge: OfflineTransportBridge?,
    private val onlineDm: OnlineDmService,
    private val outboxDbProvider: () -> MessageOutboxDatabase? = {
        runCatching { MessageOutboxDatabase(context.applicationContext) }.getOrNull()
    }
) {
    enum class RouteResult {
        MESH,
        NOSTR,
        QUEUED,
        FAILED
    }

    companion object {
        private const val TAG = "MessageCoordinator"
        private const val MAX_QUEUED_PER_PEER = 50
        private const val OUTBOX_TTL_MS = 24L * 60L * 60L * 1000L

        @Volatile
        private var instance: MessageCoordinator? = null

        @Volatile
        internal var onlineDmForTesting: OnlineDmService? = null

        fun getInstance(context: Context, controller: LinkController): MessageCoordinator {
            val app = context.applicationContext
            val bridge = LinkOfflineTransportBridge(
                controller = controller,
                wrapAndEnqueue = { recipientPubkeyHex, content, _ ->
                    val normRecipient = recipientPubkeyHex.trim().lowercase()
                    val queueGen = controller.envelopeQueue.currentGeneration()
                    val signer = NostrIdentityBridge.currentEventSigner(app)
                        ?: return@LinkOfflineTransportBridge false
                    val signerPub = signer.pubkeyHex
                    val wraps = try {
                        signer.use { s ->
                            Nip17Cipher.createPrivateMessage(
                                content = content,
                                recipientPubkey = normRecipient,
                                senderSigner = s,
                                wrapKeys = DmWrapKeys.forSender(app, s.pubkeyHex)
                            )
                        }
                    } catch (_: PqKeyUnusableException) {
                        return@LinkOfflineTransportBridge false
                    } catch (_: Exception) {
                        return@LinkOfflineTransportBridge false
                    }
                    val activePub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                    val ownerMatches = !FeedAccount.state.value.loaded || activePub.equals(signerPub, ignoreCase = true)
                    if (!ownerMatches || controller.envelopeQueue.currentGeneration() != queueGen) {
                        return@LinkOfflineTransportBridge false
                    }
                    val recipientWrap = wraps.firstOrNull { ev ->
                        ev.kind == NostrKind.GIFT_WRAP &&
                            ev.tags.any {
                                it.size >= 2 && it[0] == "p" && it[1].equals(normRecipient, ignoreCase = true)
                            }
                    } ?: return@LinkOfflineTransportBridge false
                    val json = recipientWrap.toJsonString()
                    if (json.toByteArray(Charsets.UTF_8).size > LinkEnvelope.MAX_BODY_BYTES) {
                        return@LinkOfflineTransportBridge false
                    }
                    val nowSec = (System.currentTimeMillis() / 1_000L).coerceAtLeast(0L)
                    val env = LinkEnvelope.fromGiftWrapJson(json, nowSec)
                    controller.enqueueLocalEnvelopeResult(env) != EnqueueOutcome.REJECTED
                }
            )
            val existing = instance
            if (existing != null) {
                existing.offlineBridge = bridge
                existing.onlineDm.senderPeerID = bridge.myPeerID
                return existing
            }
            return synchronized(this) {
                instance?.also {
                    it.offlineBridge = bridge
                    it.onlineDm.senderPeerID = bridge.myPeerID
                } ?: MessageCoordinator(
                    context = app,
                    offlineBridge = bridge,
                    onlineDm = onlineDmForTesting ?: OnlineDmService.getInstance(app)
                ).also {
                    it.onlineDm.senderPeerID = bridge.myPeerID
                    instance = it
                }
            }
        }

        fun getInstance(context: Context, bridge: OfflineTransportBridge? = null): MessageCoordinator {
            val app = context.applicationContext
            val existing = instance
            if (existing != null) {
                if (bridge != null) {
                    existing.offlineBridge = bridge
                    existing.onlineDm.senderPeerID = bridge.myPeerID
                }
                return existing
            }
            return synchronized(this) {
                instance?.also {
                    if (bridge != null) {
                        it.offlineBridge = bridge
                        it.onlineDm.senderPeerID = bridge.myPeerID
                    }
                } ?: MessageCoordinator(
                    context = app,
                    offlineBridge = bridge,
                    onlineDm = onlineDmForTesting ?: OnlineDmService.getInstance(app)
                ).also {
                    if (bridge != null) it.onlineDm.senderPeerID = bridge.myPeerID
                    instance = it
                }
            }
        }

        fun tryGetInstance(): MessageCoordinator? = instance

        fun clearOfflineBridge() {
            synchronized(this) {
                instance?.offlineBridge = null
            }
        }

        fun onProvenAccountBinding(peerID: String, nostrPubkeyHex: String) {
            val norm = ContactStore.nostrPubkeyHex(nostrPubkeyHex) ?: return
            AccountAliasRegistry.put("nostr_${norm.take(16)}", norm)
        }

        fun onProvenAccountBinding(context: Context, peerID: String, nostrPubkeyHex: String) {
            AccountAliasRegistry.initialize(context)
            onProvenAccountBinding(peerID, nostrPubkeyHex)
        }

        fun onProvenAccountBinding(
            context: Context,
            peerID: String,
            noisePublicKey: ByteArray,
            nostrPubkeyHex: String
        ) {
            onProvenAccountBinding(context, peerID, nostrPubkeyHex)
        }

        internal fun resetForTests() = synchronized(this) {
            instance = null
            onlineDmForTesting = null
        }
    }

    private val lock = Any()
    private val outbox = ConcurrentHashMap<String, MutableList<PersistedOutboxEntry>>()
    @Volatile private var outboxLoaded = false
    private val outboxDb: MessageOutboxDatabase? by lazy(outboxDbProvider)
    @Volatile var onMessageExpired: ((String) -> Unit)? = null

    fun sendPrivateMessage(
        content: String,
        toPeerID: String,
        recipientNickname: String,
        messageID: String
    ): RouteResult = sendPrivate(content, toPeerID, recipientNickname, messageID)

    fun sendPrivate(
        content: String,
        toPeerID: String,
        recipientNickname: String,
        messageID: String
    ): RouteResult {
        val target = toPeerID.trim()
        if (target.isEmpty() || content.isEmpty() || messageID.isBlank()) return RouteResult.FAILED

        if (AccountAliasRegistry.contains(target)) {
            val recipientHex = AccountAliasRegistry.get(target)
            if (recipientHex != null) {
                onlineDm.sendAccountPrivateMessage(content, recipientHex, messageID)
                return RouteResult.NOSTR
            }
        }

        val resolution = ContactStore.resolve(target)
        val bridge = offlineBridge
        val meshTarget = resolution.meshPeerID

        if (bridge != null && meshTarget != null && bridge.hasEstablishedSession(meshTarget)) {
            if (bridge.sendPrivateMessage(content, meshTarget, recipientNickname, messageID)) {
                return RouteResult.MESH
            }
        }

        val nostrHex = resolution.nostrPubkey?.let(ContactStore::nostrPubkeyHex)
        if (nostrHex != null) {
            onlineDm.sendAccountPrivateMessage(content, nostrHex, messageID)
            return RouteResult.NOSTR
        }

        if (bridge != null && meshTarget != null && bridge.isPeerDirectlyReachable(meshTarget)) {
            bridge.initiateSession(meshTarget)
            enqueueOutbox(resolution.conversationID, messageID, content, recipientNickname)
            return RouteResult.QUEUED
        }

        enqueueOutbox(resolution.conversationID, messageID, content, recipientNickname)
        return RouteResult.QUEUED
    }

    fun sendReadReceipt(originalMessageID: String, toPeerID: String) {
        val resolution = ContactStore.resolve(toPeerID)
        val aliases = ContactStore.aliasesForConversation(toPeerID).toMutableSet()
        resolution.nostrPubkey?.let(aliases::add)
        if (RequestGate.blocksReceipt(*aliases.toTypedArray())) return
        val bridge = offlineBridge ?: return
        val meshTarget = resolution.meshPeerID ?: return
        if (bridge.hasEstablishedSession(meshTarget)) {
            bridge.sendReadReceipt(originalMessageID, meshTarget, ContactStore.getNickname(context))
        }
    }

    fun sendDeliveryAck(messageID: String, toPeerID: String) {
        val resolution = ContactStore.resolve(toPeerID)
        val aliases = ContactStore.aliasesForConversation(toPeerID).toMutableSet()
        resolution.nostrPubkey?.let(aliases::add)
        if (RequestGate.blocksReceipt(*aliases.toTypedArray())) return
        val bridge = offlineBridge ?: return
        val meshTarget = resolution.meshPeerID ?: return
        if (bridge.hasEstablishedSession(meshTarget)) {
            bridge.sendDeliveryAck(messageID, meshTarget)
        }
    }

    fun sendFavoriteNotification(toPeerID: String, isFavorite: Boolean) {
        val resolution = ContactStore.resolve(toPeerID)
        val bridge = offlineBridge ?: return
        val meshTarget = resolution.meshPeerID ?: return
        if (bridge.hasEstablishedSession(meshTarget)) {
            bridge.sendFavoriteNotification(meshTarget, isFavorite)
        }
    }

    fun onPeersUpdated(peers: List<String>) {
        val bridge = offlineBridge ?: return
        peers.forEach { pid ->
            if (bridge.hasEstablishedSession(pid)) {
                flushOutboxForPeer(pid)
            }
        }
    }

    fun onSessionEstablished(peerID: String) {
        flushOutboxForPeer(peerID)
    }

    fun onMeshDeliveryReceiptReceived(messageID: String, peerID: String? = null) {
        val convId = peerID?.takeIf { it.isNotBlank() }?.let(ContactStore::canonicalConversationId) ?: return
        ChatStateHub.updatePrivateMessageStatus(
            messageID = messageID,
            status = DeliveryStatus.Delivered(to = convId, at = java.util.Date()),
            conversationID = convId
        )
    }

    fun isCarriedByCourier(messageID: String): Boolean = false

    fun stopOutboxScheduler() = Unit

    fun clearAll(): Boolean = clearOutboxOnPanic()

    fun clearOutboxOnPanic(): Boolean = synchronized(lock) {
        outbox.clear()
        outboxLoaded = false
        val db = outboxDb
        if (db != null) {
            runCatching { db.clearAll() }.getOrDefault(false)
        } else {
            runCatching { MessageOutboxDatabase.clearStoredOutbox(context) }.getOrDefault(false)
        }
    }

    private fun ensureOutboxLoadedLocked() {
        if (outboxLoaded) return
        outboxLoaded = true
        val db = outboxDb ?: return
        val loaded = runCatching { db.loadAll(System.currentTimeMillis(), OUTBOX_TTL_MS) }.getOrNull() ?: return
        loaded.entriesByConversation.forEach { (convId, entries) ->
            val list = outbox.getOrPut(convId) { ArrayList() }
            entries.forEach { entry ->
                if (list.none { it.messageId == entry.messageId }) {
                    list.add(entry)
                    while (list.size > MAX_QUEUED_PER_PEER) list.removeAt(0)
                }
            }
        }
        trimGlobalOutboxLocked()
    }

    private fun trimGlobalOutboxLocked() {
        var total = outbox.values.sumOf { it.size }
        while (total > MessageOutboxDatabase.MAX_TOTAL_OUTBOX_ROWS) {
            var oldestConv: String? = null
            var oldestTs = Long.MAX_VALUE
            outbox.forEach { (conv, list) ->
                val head = list.firstOrNull()
                if (head != null && head.enqueuedAtMs < oldestTs) {
                    oldestTs = head.enqueuedAtMs
                    oldestConv = conv
                }
            }
            val conv = oldestConv ?: break
            val list = outbox[conv] ?: break
            if (list.isNotEmpty()) {
                list.removeAt(0)
                total--
            }
            if (list.isEmpty()) outbox.remove(conv)
        }
    }

    private fun enqueueOutbox(conversationId: String, messageId: String, content: String, nickname: String) {
        val entry = PersistedOutboxEntry(
            conversationId = conversationId,
            messageId = messageId,
            content = content,
            nickname = nickname,
            enqueuedAtMs = System.currentTimeMillis()
        )
        synchronized(lock) {
            ensureOutboxLoadedLocked()
            val list = outbox.getOrPut(conversationId) { ArrayList() }
            list.add(entry)
            while (list.size > MAX_QUEUED_PER_PEER) list.removeAt(0)
            trimGlobalOutboxLocked()
            runCatching { outboxDb?.enqueue(entry, MAX_QUEUED_PER_PEER) }
        }
    }

    private fun flushOutboxForPeer(peerID: String) {
        val bridge = offlineBridge ?: return
        val convId = ContactStore.canonicalConversationId(peerID)
        val resolution = ContactStore.resolve(convId)
        val meshTarget = resolution.meshPeerID ?: peerID
        if (!bridge.hasEstablishedSession(meshTarget)) return
        val toSend: List<PersistedOutboxEntry> = synchronized(lock) {
            ensureOutboxLoadedLocked()
            val list = outbox.remove(convId) ?: outbox.remove(peerID) ?: return
            list.toList()
        }
        val failed = ArrayList<PersistedOutboxEntry>()
        toSend.forEach { entry ->
            val sent = runCatching {
                bridge.sendPrivateMessage(entry.content, meshTarget, entry.nickname, entry.messageId)
            }.getOrDefault(false)
            if (sent) {
                runCatching { outboxDb?.deleteMessages(listOf(entry.messageId)) }
            } else {
                failed.add(entry)
            }
        }
        if (failed.isNotEmpty()) {
            synchronized(lock) {
                val list = outbox.getOrPut(convId) { ArrayList() }
                list.addAll(0, failed)
                while (list.size > MAX_QUEUED_PER_PEER) list.removeAt(list.lastIndex)
                trimGlobalOutboxLocked()
            }
        }
    }
}
