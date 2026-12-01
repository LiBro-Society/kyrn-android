package com.bitchat.android.shell

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.ui.kit.AppIcon
import com.bitchat.android.ui.kit.icons.AppIcons
import com.bitchat.android.features.media.ImageUtils
import com.bitchat.android.features.media.LocalChatMediaPolicy
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedFormat
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.feed.ProfileData
import com.bitchat.android.feed.media.NoteMediaExtractor
import com.bitchat.android.gateway.GatewayService
import com.bitchat.android.kaspa.KaspaWalletRuntime
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaUnit
import com.bitchat.android.nostr.GeohashAliasRegistry
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.services.ContactIdentityResolver
import com.bitchat.android.services.MessageRouter
import com.bitchat.android.ui.ChatViewModel
import com.bitchat.android.ui.screens.chat.ChatActions
import com.bitchat.android.ui.screens.chat.ChatItem
import com.bitchat.android.ui.screens.chat.ChatScreen
import com.bitchat.android.ui.screens.chat.ChatUiState
import com.bitchat.android.ui.screens.tip.TipKind
import com.bitchat.android.ui.screens.wallet.PaymentDetailUiState
import com.bitchat.android.ui.screens.messages.ConversationRow
import com.bitchat.android.ui.screens.messages.MessageRequestRow
import com.bitchat.android.ui.screens.messages.MessagesActions
import com.bitchat.android.ui.screens.messages.MessagesScreen
import com.bitchat.android.ui.screens.messages.MessagesUiState
import com.bitchat.android.ui.screens.messages.RequestsActions
import com.bitchat.android.ui.screens.messages.RequestsScreen
import com.bitchat.android.ui.screens.messages.RequestsUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import com.bitchat.android.ui.screens.chat.DeliveryStatus as UiStatus

private fun pictureOf(p: ProfileData?): String? = p?.picture?.takeIf { it.startsWith("https://") }

private fun MergedConversation.displayName(profiles: Map<String, ProfileData>): String =
    accountPubkey?.let { profiles[it]?.shownName }
        ?: nickname
        ?: accountPubkey?.let { FeedKeys.shortNpub(it) }
        ?: id.substringAfter(':').take(8)

private fun MergedConversation.avatarKey(): String = accountPubkey ?: id

/** The alias used to talk to this conversation: a Nostr alias when there is one, else the first known key. */
internal fun MergedConversation.sendKey(): String =
    aliases.firstOrNull { it.startsWith("nostr_") } ?: aliases.firstOrNull() ?: id

internal fun isChatPhotoEnabled(
    online: Boolean,
    ownPubkeyPresent: Boolean,
    uploadingPhoto: Boolean,
    nearbyMeshPeerId: String?
): Boolean = (online && ownPubkeyPresent && !uploadingPhoto) ||
    (!online && nearbyMeshPeerId != null && !uploadingPhoto)

internal fun buildChatBubbleItem(
    m: DmMessage,
    isRequest: Boolean,
    photoLabel: String,
    isAllowedLocalImage: (String) -> Boolean,
    status: UiStatus?
): ChatItem.Bubble {
    if (m.localImagePath != null) {
        if (isRequest) {
            return ChatItem.Bubble(
                id = m.id,
                mine = m.fromMe,
                text = photoLabel,
                status = status,
                pictures = emptyList()
            )
        }
        val allowed = isAllowedLocalImage(m.localImagePath)
        val total = m.transferTotal
        val progress = if (m.fromMe && total != null && total > 0 && !m.delivered && !m.transferFailed) {
            ((m.transferSent ?: 0).toFloat() / total.toFloat()).coerceIn(0f, 1f)
        } else {
            null
        }
        val effectiveStatus = when {
            !m.fromMe -> null
            progress != null && !m.transferFailed -> UiStatus.ON_ITS_WAY
            status == UiStatus.VIA_NEARBY -> UiStatus.WAITING
            else -> status
        }
        return ChatItem.Bubble(
            id = m.id,
            mine = m.fromMe,
            text = if (allowed) "" else photoLabel,
            status = effectiveStatus,
            pictures = if (allowed) listOf(m.localImagePath) else emptyList(),
            transferProgress = progress,
            transferFailed = m.fromMe && m.transferFailed
        )
    }
    val extracted = if (isRequest) null else NoteMediaExtractor.extract(m.text)
    val pictures = extracted?.pictures?.map { it.url } ?: emptyList()
    val text = extracted?.text ?: m.text
    return ChatItem.Bubble(
        id = m.id,
        mine = m.fromMe,
        text = text,
        status = status,
        pictures = pictures
    )
}

/** Messages, live: one row per person whatever the route, newest first, with the Requests row on top. */
@Composable
fun MessagesHost(vm: ChatViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = AppTheme.colors
    val inbox = rememberInbox(vm)
    val profiles by FeedNetwork.profiles.collectAsState()
    val hint = context.getString(R.string.p5_toast_new_message_hint)
    val photoLabel = context.getString(R.string.p5_chat_photo_label)
    val deletedToast = context.getString(R.string.p5_toast_chat_deleted)
    var confirmDeleteConv by remember { mutableStateOf<MergedConversation?>(null) }
    val conversations = remember(inbox, profiles, photoLabel) {
        val now = System.currentTimeMillis() / 1000
        inbox.inbox.map { conv ->
            val preview = InboxLogic.preview(conv, photoLabel)
            ConversationRow(
                id = conv.id,
                pubkey = conv.avatarKey(),
                name = conv.displayName(profiles),
                lastText = NoteMediaExtractor.extract(preview).text.ifBlank { preview },
                time = FeedFormat.age(now, conv.lastTimeMs / 1000),
                unread = inbox.isUnread(conv),
                avatarUrl = pictureOf(conv.accountPubkey?.let { profiles[it] })
            )
        }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        MessagesScreen(
            state = MessagesUiState(
                requestCount = inbox.requests.size,
                conversations = conversations
            ),
            on = MessagesActions(
                onNewMessage = {
                    ShellNavigator.select(Tab.SEARCH)
                    ShellToast.show(hint)
                },
                onOpenRequests = { ShellNavigator.open(Overlay.REQUESTS) },
                onOpenConversation = { id -> inbox.find(id)?.let { ShellNavigator.openChat(it.sendKey()) } },
                onLongPressConversation = { id -> confirmDeleteConv = inbox.find(id) }
            )
        )
    }

    confirmDeleteConv?.let { conv ->
        val name = conv.displayName(profiles)
        AlertDialog(
            onDismissRequest = { confirmDeleteConv = null },
            containerColor = c.surface,
            title = {
                Text(
                    text = context.getString(R.string.p5_chat_delete_title, name),
                    style = AppTheme.type.title3,
                    color = c.text
                )
            },
            text = {
                Text(
                    text = context.getString(R.string.p5_chat_delete_body),
                    style = AppTheme.type.small,
                    color = c.muted
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDeleteConv = null
                        scope.launch {
                            conv.aliases.forEach { alias ->
                                try { vm.deletePrivateConversation(alias) } catch (_: Exception) { }
                            }
                            conv.accountPubkey?.let { ChatPaymentStore.removePeer(context, it) }
                            ShellToast.show(deletedToast)
                        }
                    }
                ) {
                    Text(
                        text = context.getString(R.string.l2_requests_delete),
                        style = AppTheme.type.smallBold,
                        color = c.danger
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteConv = null }) {
                    Text(
                        text = context.getString(R.string.p5_cancel),
                        style = AppTheme.type.smallSemi,
                        color = c.muted
                    )
                }
            }
        )
    }
}

/** Requests, live: conversations from people you do not follow and never wrote to. Accept or delete. */
@Composable
fun RequestsHost(vm: ChatViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val inbox = rememberInbox(vm)
    val profiles by FeedNetwork.profiles.collectAsState()
    val moved = context.getString(R.string.p5_toast_request_accepted)
    val deleted = context.getString(R.string.p5_toast_request_deleted)
    val photoLabel = context.getString(R.string.p5_chat_photo_label)

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        RequestsScreen(
            state = RequestsUiState(
                rows = inbox.requests.map { c ->
                    // Requests never show pictures, remote avatars, or links.
                    MessageRequestRow(
                        id = c.id,
                        pubkey = c.avatarKey(),
                        name = c.displayName(profiles),
                        handle = c.accountPubkey?.let {
                            com.bitchat.android.feed.ui.PostMapping.handleFor(profiles[it.lowercase()], it)
                        }.orEmpty(),
                        text = InboxLogic.preview(c, photoLabel),
                        avatarUrl = null
                    )
                }
            ),
            on = RequestsActions(
                onBack = { ShellNavigator.handleBack { false } },
                onAccept = { id ->
                    InboxPrefs.accept(context, id)
                    ShellToast.show(moved)
                },
                onDelete = { id ->
                    val conv = inbox.find(id) ?: return@RequestsActions
                    scope.launch {
                        conv.aliases.forEach { alias -> try { vm.deletePrivateConversation(alias) } catch (_: Exception) { } }
                        conv.accountPubkey?.let { ChatPaymentStore.removePeer(context, it) }
                        ShellToast.show(deleted)
                    }
                }
            )
        )
    }
}

internal enum class ChatPhotoRoute { BLOSSOM, OFFLINE_MESH, UNAVAILABLE }

internal fun selectChatPhotoRoute(
    online: Boolean,
    ownPubkeyPresent: Boolean,
    chatKeyBlank: Boolean,
    nearbyMeshPeerId: String?,
    nearbyPeerIsOnlineGateway: Boolean
): ChatPhotoRoute = when {
    nearbyMeshPeerId != null && (!online || !nearbyPeerIsOnlineGateway) -> ChatPhotoRoute.OFFLINE_MESH
    online && ownPubkeyPresent && !chatKeyBlank -> ChatPhotoRoute.BLOSSOM
    else -> ChatPhotoRoute.UNAVAILABLE
}

/** One chat, live. Sending goes through the same router as before (mesh, internet, courier, queue). */
@Composable
fun ChatHost(vm: ChatViewModel, alias: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val inbox = rememberInbox(vm)
    val profiles by FeedNetwork.profiles.collectAsState()
    val pending by FeedNetwork.pendingPublishes.collectAsState()
    val connected by vm.connectedPeers.collectAsState()
    var composer by remember(alias) { mutableStateOf("") }
    var details by remember(alias) { mutableStateOf<DmMessage?>(null) }

    val conv = inbox.find(alias)
    val key = conv?.sendKey() ?: alias

    val account = conv?.accountPubkey
        ?: GeohashAliasRegistry.get(alias)
        ?: runCatching {
            com.bitchat.android.services.ContactDirectory.resolve(alias).nostrPubkey
                ?.let { com.bitchat.android.services.ContactIdentityResolver.nostrPubkeyHex(it) }
        }.getOrNull()
    val acceptedSet by InboxPrefs.accepted.collectAsState()
    val isRequest = conv != null && conv.id !in acceptedSet &&
        inbox.requests.any { it.id == conv.id }

    // Never trigger read receipts while previewing a message request; for accepted/inbox
    // conversations, open the chat and clear unread markers across all merged aliases.
    LaunchedEffect(key, isRequest, conv?.aliases) {
        if (!isRequest) {
            vm.startPrivateChat(key)
            com.bitchat.android.services.AppStateStore.clearUnreadPrivateChat(key)
            runCatching {
                com.bitchat.android.ui.NotificationManager.acknowledgeConversation(context, key)
            }
            val allAliases = conv?.aliases.orEmpty()
            allAliases.filter { it != key }.forEach { aliasKey ->
                com.bitchat.android.services.AppStateStore.clearUnreadPrivateChat(aliasKey)
                runCatching {
                    com.bitchat.android.ui.NotificationManager.acknowledgeConversation(context, aliasKey)
                }
                runCatching {
                    com.bitchat.android.services.AppStateStore.setPrivateConversationRead(aliasKey, isRead = true)
                }
            }
            if (allAliases.isNotEmpty()) {
                vm.clearPrivateUnreadForAliases(key, allAliases)
            }
        }
    }
    DisposableEffect(key) { onDispose { vm.endPrivateChat() } }
    val nearbyNow = conv != null && (
        conv.aliases.any { it in connected } ||
            (account != null && try {
                GatewayService.shared.verifiedNearbyAccountPeers().any { it.nostrPubkeyHex.equals(account, true) }
            } catch (_: Exception) { false })
        )
    val viaNearbyPhone = account != null && pending.any {
        it.event.kind == NostrKind.GIFT_WRAP && it.sentViaGateway &&
            it.event.tags.any { t -> t.size >= 2 && t[0] == "p" && t[1].equals(account, true) }
    }
    val router = remember { MessageRouter.tryGetInstance() }
    val name = conv?.displayName(profiles) ?: account?.let { profiles[it]?.shownName ?: FeedKeys.shortNpub(it) } ?: alias.take(8)
    val peerFirstName = WalletHostLogic.shortFirstName(name)
    val peerKaspaAddress = account?.let { profiles[it]?.kaspaAddress?.takeIf { addr -> KaspaAddress.isValid(addr) } }
    val walletEngine = remember(context) { KaspaWalletRuntime.engine(context) }
    val walletState by walletEngine.state.collectAsState()
    val ownAccount by FeedAccount.state.collectAsState()
    val ownPubkey = ownAccount.publicKeyHex.orEmpty().lowercase()
    var fallbackWalletAddress by remember(ownPubkey) { mutableStateOf<String?>(null) }
    LaunchedEffect(ownPubkey, walletState.address) {
        if (walletState.address == null && ownPubkey.isNotEmpty()) {
            fallbackWalletAddress = withContext(Dispatchers.IO) { FeedAccount.walletAddress(context) }
        } else {
            fallbackWalletAddress = null
        }
    }
    val ownWalletAddress = walletState.address ?: fallbackWalletAddress
    val chatPaymentEntries by ChatPaymentStore.entries.collectAsState()
    val online = rememberIsOnline()
    val peerSessionStates by vm.peerSessionStates.collectAsState()
    val connectedLower = remember(connected) { connected.map { it.lowercase() }.toSet() }
    val nearbyMeshPeerId = remember(conv?.aliases, account, alias, connectedLower, peerSessionStates) {
        conv?.aliases
            ?.firstOrNull { a ->
                ContactIdentityResolver.isMeshPeerId(a) && a.lowercase() in connectedLower
            }
            ?.lowercase()
            ?: account?.let { pub ->
                try {
                    GatewayService.shared.verifiedNearbyAccountPeers()
                        .firstOrNull {
                            it.nostrPubkeyHex.equals(pub, ignoreCase = true) &&
                                it.peerId.lowercase() in connectedLower
                        }
                        ?.peerId
                        ?.lowercase()
                } catch (_: Exception) {
                    null
                }
            }
            ?: runCatching {
                com.bitchat.android.services.ContactDirectory.resolve(alias).meshPeerID
            }.getOrNull()
                ?.takeIf { ContactIdentityResolver.isMeshPeerId(it) && it.lowercase() in connectedLower }
                ?.lowercase()
            ?: alias.takeIf {
                ContactIdentityResolver.isMeshPeerId(it) && it.lowercase() in connectedLower
            }?.lowercase()
    }
    var uploadingPhoto by remember(alias) { mutableStateOf(false) }
    val photoFailedMsg = context.getString(R.string.p5_photo_upload_failed)
    val offlinePhotoFailedMsg = context.getString(R.string.p5_chat_photo_offline_failed)
    val offlineRetryPeerMsg = context.getString(R.string.p5_chat_photo_retry_offline)
    val photoLabel = context.getString(R.string.p5_chat_photo_label)
    LaunchedEffect(vm) {
        vm.privateMediaErrors.collect { reason ->
            ShellToast.show(reason)
        }
    }
    val photoPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null || uploadingPhoto) return@rememberLauncherForActivityResult
        val nearbyPeerIsOnlineGateway = nearbyMeshPeerId != null && try {
            GatewayService.shared.availableGatewayPeers()
                .any { it.equals(nearbyMeshPeerId, ignoreCase = true) }
        } catch (_: Exception) {
            false
        }
        when (
            selectChatPhotoRoute(
                online = online,
                ownPubkeyPresent = ownPubkey.isNotEmpty(),
                chatKeyBlank = key.isBlank(),
                nearbyMeshPeerId = nearbyMeshPeerId,
                nearbyPeerIsOnlineGateway = nearbyPeerIsOnlineGateway
            )
        ) {
            ChatPhotoRoute.BLOSSOM -> {
                uploadingPhoto = true
                scope.launch {
                    val url = try {
                        uploadChatPhoto(context, uri)
                    } finally {
                        uploadingPhoto = false
                    }
                    if (url != null) {
                        if (isRequest && conv != null) {
                            InboxPrefs.accept(context, conv.id)
                        }
                        vm.sendDirectMessage(key, url)
                    } else {
                        ShellToast.show(photoFailedMsg)
                    }
                }
            }
            ChatPhotoRoute.OFFLINE_MESH -> {
                val targetPeer = nearbyMeshPeerId ?: return@rememberLauncherForActivityResult
                uploadingPhoto = true
                scope.launch {
                    val outPath = try {
                        withContext(Dispatchers.IO) {
                            ImageUtils.downscaleForMesh(context, uri, maxBytes = ImageUtils.MAX_MESH_IMAGE_BYTES)
                        }
                    } finally {
                        uploadingPhoto = false
                    }
                    if (outPath != null) {
                        if (isRequest && conv != null) {
                            InboxPrefs.accept(context, conv.id)
                        }
                        vm.sendImageNote(targetPeer, null, outPath)
                    } else {
                        ShellToast.show(offlinePhotoFailedMsg)
                    }
                }
            }
            ChatPhotoRoute.UNAVAILABLE -> {
                if (!online) {
                    ShellToast.show(offlineRetryPeerMsg)
                }
            }
        }
    }
    LaunchedEffect(Unit) { ChatPaymentStore.load(context) }
    val unverifiedSignedEntries = remember(chatPaymentEntries, account, ownPubkey, ownWalletAddress) {
        if (account == null || ownPubkey.isEmpty()) emptyList()
        else chatPaymentEntries.filter {
            !it.outgoing &&
                !it.verifiedOnNetwork &&
                !it.relayRefuted &&
                !it.kaspaSigHex.isNullOrBlank() &&
                !com.bitchat.android.kaspa.ChatPaymentProtocol.targetsDifferentWallet(it.address, ownWalletAddress) &&
                it.matchesOwner(ownPubkey) &&
                it.peerPubkey.equals(account, ignoreCase = true)
        }
    }
    val unverifiedSignedKeys = remember(unverifiedSignedEntries) {
        unverifiedSignedEntries.map { "${it.txId}:${it.kaspaSigHex}:${it.amountSompi}:${it.address}:${it.pendingOffline}:${it.verifiedByRelay}" }
    }
    val latestUnverifiedSignedEntries by rememberUpdatedState(unverifiedSignedEntries)
    LaunchedEffect(online, account, isRequest, ownPubkey, unverifiedSignedKeys) {
        if (online && account != null && !isRequest && ownPubkey.isNotEmpty() && latestUnverifiedSignedEntries.isNotEmpty()) {
            val backoffDelaysMs = longArrayOf(15_000L, 30_000L, 60_000L, 60_000L, 60_000L)
            var attempt = 0
            while (isActive) {
                val entriesNow = latestUnverifiedSignedEntries
                if (entriesNow.isEmpty()) break
                entriesNow.forEach { entry ->
                    ChatPaymentController.verifyIncomingEntry(
                        context = context,
                        senderPubkey = account,
                        payload = com.bitchat.android.kaspa.ChatPaymentTagPayload(
                            txId = entry.txId,
                            amountSompi = entry.amountSompi,
                            address = entry.address,
                            kaspaSigHex = entry.kaspaSigHex,
                            pendingOffline = entry.pendingOffline
                        ),
                        ownerPubkey = ownPubkey
                    )
                }
                if (attempt >= backoffDelaysMs.size) break
                delay(backoffDelaysMs[attempt])
                attempt++
            }
        }
    }
    val livePaymentsByTxId = remember(walletState.payments) {
        walletState.payments.associateBy { it.txId.lowercase() }
    }
    var selectedPaymentCardId by remember { mutableStateOf<String?>(null) }

    val timedBubbles = remember(conv?.messages, isRequest, nearbyNow, viaNearbyPhone, router, photoLabel) {
        (conv?.messages.orEmpty()).filterNot { it.isPaymentSummary }.map { m ->
            val status = if (m.fromMe) {
                val meshViaNearby = if (m.localImagePath != null) false else viaNearbyPhone
                when (InboxLogic.status(m, nearbyNow, meshViaNearby, router?.isCarriedByCourier(m.id) == true)) {
                    OutStatus.DELIVERED -> UiStatus.DELIVERED
                    OutStatus.DELIVERED_NEARBY -> UiStatus.DELIVERED_NEARBY
                    OutStatus.VIA_NEARBY -> UiStatus.VIA_NEARBY
                    OutStatus.ON_ITS_WAY -> UiStatus.ON_ITS_WAY
                    OutStatus.WAITING -> UiStatus.WAITING
                }
            } else null
            ChatPaymentTimeline.TimedItem(
                timeMs = m.timeMs,
                item = buildChatBubbleItem(
                    m = m,
                    isRequest = isRequest,
                    photoLabel = photoLabel,
                    isAllowedLocalImage = { path -> LocalChatMediaPolicy.isAllowedLocalImagePath(context, path) },
                    status = status
                )
            )
        }
    }
    val items = remember(
        timedBubbles,
        chatPaymentEntries,
        account,
        ownPubkey,
        livePaymentsByTxId,
        peerFirstName,
        ownWalletAddress,
        online,
        walletState.apiUnreachable,
        isRequest
    ) {
        ChatPaymentTimeline.merge(
            bubbles = timedBubbles,
            entries = chatPaymentEntries,
            peerPubkey = account,
            livePaymentsByTxId = livePaymentsByTxId,
            peerFirstName = peerFirstName,
            ownerPubkey = ownPubkey,
            ownWalletAddress = ownWalletAddress,
            online = online,
            apiUnreachable = walletState.apiUnreachable,
            isRequest = isRequest
        )
    }

    val selectedEntry = remember(selectedPaymentCardId, chatPaymentEntries, account, ownPubkey) {
        val cardId = selectedPaymentCardId ?: return@remember null
        chatPaymentEntries.firstOrNull {
            it.matchesOwner(ownPubkey) &&
                (account == null || it.peerPubkey.equals(account, ignoreCase = true)) &&
                ChatPaymentTimeline.cardId(it.txId, it.outgoing) == cardId
        }
    }
    val selectedDetail: PaymentDetailUiState? = selectedEntry?.let { entry ->
        if (entry.outgoing) {
            livePaymentsByTxId[entry.txId.lowercase()]?.let {
                WalletHostLogic.paymentDetailOfSent(
                    record = it,
                    verifiedRelayNote = context.getString(R.string.p5_chat_pay_verified_relay_note),
                    verifiedDirectNote = context.getString(R.string.p5_chat_pay_verified_direct_note)
                )
            }
        } else {
            ChatPaymentTimeline.incomingDetail(
                entry = entry,
                senderName = name,
                ownWalletAddress = ownWalletAddress,
                otherWalletNote = { shortAddr ->
                    context.getString(R.string.p5_chat_pay_other_wallet_detail, shortAddr)
                },
                offlinePendingNote = context.getString(R.string.p5_chat_pay_offline_pending_note),
                online = online,
                isRequest = isRequest,
                verifiedRelayNote = context.getString(R.string.p5_chat_pay_verified_relay_note),
                verifiedDirectNote = context.getString(R.string.p5_chat_pay_verified_direct_note)
            )
        }
    }
    val selectedRetryPrefill: SendPrefill? = selectedEntry?.takeIf { it.outgoing }?.let { entry ->
        livePaymentsByTxId[entry.txId.lowercase()]?.let { rec ->
            SendPrefill(
                toAddress = rec.toAddress,
                amountText = KaspaUnit.plain(rec.amountSompi),
                recipientName = rec.recipientName ?: name
            )
        }
    }

    Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        androidx.compose.runtime.key(ownPubkey) {
            ChatScreen(
                state = ChatUiState(
                    name = name,
                    pubkey = account ?: conv?.id ?: alias,
                    avatarUrl = if (isRequest) null else pictureOf(account?.let { profiles[it] }),
                    nearbyNow = nearbyNow,
                    isRequest = isRequest,
                    items = items,
                    composerText = composer,
                    coinEnabled = account != null && peerKaspaAddress != null,
                    photoEnabled = isChatPhotoEnabled(
                        online = online,
                        ownPubkeyPresent = ownPubkey.isNotEmpty(),
                        uploadingPhoto = uploadingPhoto,
                        nearbyMeshPeerId = nearbyMeshPeerId
                    ),
                    uploadingPhoto = uploadingPhoto
                ),
                on = ChatActions(
                    onBack = { ShellNavigator.handleBack { false } },
                    onOpenProfile = { account?.let { openAuthor(it, null) } },
                    onCoin = {
                        val destPub = account ?: return@ChatActions
                        val destAddr = peerKaspaAddress ?: return@ChatActions
                        ShellTipSheet.open(
                            TipSheetRequest(
                                kind = TipKind.SEND_IN_CHAT,
                                recipientPubkey = destPub,
                                recipientName = name,
                                avatarUrl = pictureOf(profiles[destPub]),
                                kaspaAddress = destAddr,
                                postId = null
                            )
                        )
                    },
                    onAddPhoto = {
                        photoPicker.launch(
                            androidx.activity.result.PickVisualMediaRequest(
                                androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly
                            )
                        )
                    },
                    onOpenPayment = { cardId -> selectedPaymentCardId = cardId },
                    onLongPressMessage = { id ->
                        if (!isRequest) {
                            details = conv?.messages?.firstOrNull { it.id == id }
                        }
                    },
                    onComposerChange = {
                        val (safe, warn) = FeedKeys.guardPublicInput(it, null)
                        if (warn != null) { composer = ""; ShellToast.show(warn) } else composer = safe
                    },
                    onSend = {
                        val text = composer.trim()
                        if (text.isNotEmpty() && key.isNotBlank()) {
                            if (isRequest && conv != null) {
                                InboxPrefs.accept(context, conv.id)
                            }
                            vm.sendDirectMessage(key, text)
                            composer = ""
                        }
                    },
                    onRetryPhoto = { msgId ->
                        val targetPeer = nearbyMeshPeerId
                        if (targetPeer != null) {
                            vm.retryFailedMediaSend(msgId, targetPeer)
                        } else {
                            ShellToast.show(offlineRetryPeerMsg)
                        }
                    }
                )
            )
        }

        PaymentDetailSheetOverlay(
            detail = selectedDetail,
            rawTxId = selectedEntry?.txId,
            retryPrefill = selectedRetryPrefill,
            onDismiss = { selectedPaymentCardId = null }
        )
    }

    val legacyConsent by vm.legacyPrivateMediaConsent.collectAsState()
    legacyConsent?.let { req ->
        AlertDialog(
            onDismissRequest = { vm.cancelLegacyPrivateMedia(req.requestId) },
            title = { Text(context.getString(R.string.private_media_legacy_title)) },
            text = {
                Text(
                    context.getString(
                        R.string.private_media_legacy_body,
                        req.fileName,
                        req.recipientNickname,
                        req.warning
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = { vm.approveLegacyPrivateMedia(req.requestId) }) {
                    Text(context.getString(R.string.private_media_legacy_send_once))
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.cancelLegacyPrivateMedia(req.requestId) }) {
                    Text(context.getString(R.string.p5_cancel))
                }
            }
        )
    }

    var confirmDeleteMessage by remember(alias) { mutableStateOf<DmMessage?>(null) }
    val dialogColors = AppTheme.colors

    details?.let { m ->
        val copyable = m.text.trim()
        AlertDialog(
            onDismissRequest = { details = null },
            containerColor = dialogColors.surface,
            title = {
                Text(
                    text = context.getString(R.string.p5_msg_details_title),
                    style = AppTheme.type.title3,
                    color = dialogColors.text
                )
            },
            text = {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        text = DateFormat.getDateTimeInstance().format(Date(m.timeMs)),
                        style = AppTheme.type.small,
                        color = dialogColors.muted
                    )
                    if (m.fromMe && !m.forwardSecret) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = context.getString(R.string.p5_msg_not_forward_secret),
                            style = AppTheme.type.caption,
                            color = dialogColors.muted
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider(color = dialogColors.line)
                    if (copyable.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(role = Role.Button) {
                                    copyText(context, "message", copyable)
                                    ShellToast.show(context.getString(R.string.p5_toast_message_copied))
                                    details = null
                                }
                                .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AppIcon(AppIcons.Copy, tint = dialogColors.text, size = 18.dp)
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = context.getString(R.string.p5_msg_copy_action),
                                style = AppTheme.type.bodyMedium,
                                color = dialogColors.text
                            )
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(role = Role.Button) {
                                details = null
                                confirmDeleteMessage = m
                            }
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AppIcon(AppIcons.Close, tint = dialogColors.danger, size = 18.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = context.getString(R.string.p5_msg_delete_action),
                            style = AppTheme.type.bodyMedium,
                            color = dialogColors.danger
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { details = null }) {
                    Text(
                        text = context.getString(R.string.p5_close),
                        style = AppTheme.type.smallSemi,
                        color = dialogColors.muted
                    )
                }
            }
        )
    }

    confirmDeleteMessage?.let { m ->
        AlertDialog(
            onDismissRequest = { confirmDeleteMessage = null },
            containerColor = dialogColors.surface,
            title = {
                Text(
                    text = context.getString(R.string.p5_msg_delete_title),
                    style = AppTheme.type.title3,
                    color = dialogColors.text
                )
            },
            text = {
                Text(
                    text = context.getString(R.string.p5_msg_delete_body),
                    style = AppTheme.type.small,
                    color = dialogColors.muted
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDeleteMessage = null
                        vm.deletePrivateMessage(m.id)
                        ShellToast.show(context.getString(R.string.p5_toast_message_deleted))
                    }
                ) {
                    Text(
                        text = context.getString(R.string.l2_requests_delete),
                        style = AppTheme.type.smallBold,
                        color = dialogColors.danger
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteMessage = null }) {
                    Text(
                        text = context.getString(R.string.p5_cancel),
                        style = AppTheme.type.smallSemi,
                        color = dialogColors.muted
                    )
                }
            }
        )
    }
}
