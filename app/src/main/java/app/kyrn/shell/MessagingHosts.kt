package app.kyrn.shell

import androidx.activity.compose.BackHandler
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
import androidx.compose.runtime.produceState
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
import app.kyrn.AppCoordinator
import app.kyrn.R
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.SheetHost
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.features.media.MediaHelper
import app.kyrn.features.media.LocalChatMediaPolicy
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedActions
import app.kyrn.feed.FeedFormat
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.ProfileData
import app.kyrn.feed.media.FullScreenVideo
import app.kyrn.feed.media.NoteMediaExtractor
import app.kyrn.feed.media.VideoPickPreview
import app.kyrn.feed.media.VideoPrepPolicy
import app.kyrn.feed.media.VideoPrepResult
import app.kyrn.feed.media.VideoPreparer
import app.kyrn.feed.media.VideoPreviewResult
import app.kyrn.gateway.GatewayService
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.nostr.DmRecipientKind
import app.kyrn.nostr.DmRecipients
import app.kyrn.nostr.AccountAliasRegistry
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.PqOwnPrekeys
import app.kyrn.nostr.PqPins
import app.kyrn.services.ContactStore
import app.kyrn.services.MessageCoordinator
import app.kyrn.ui.screens.chat.ChatActions
import app.kyrn.ui.screens.chat.ChatItem
import app.kyrn.ui.screens.chat.ChatScreen
import app.kyrn.ui.screens.chat.ChatUiState
import app.kyrn.ui.screens.post.VideoUi
import app.kyrn.ui.screens.tip.TipKind
import app.kyrn.base.BaseWalletRuntime
import app.kyrn.ui.screens.wallet.BasePaymentDetailUiState
import app.kyrn.ui.screens.wallet.ReceiveNetwork
import app.kyrn.ui.screens.wallet.PaymentDetailUiState
import app.kyrn.ui.screens.messages.ConversationRow
import app.kyrn.ui.screens.messages.MessageRequestRow
import app.kyrn.ui.screens.messages.MessagesActions
import app.kyrn.ui.screens.messages.MessagesScreen
import app.kyrn.ui.screens.messages.MessagesUiState
import app.kyrn.ui.screens.messages.RecipientOption
import app.kyrn.ui.screens.messages.RecipientPickerSheet
import app.kyrn.ui.screens.messages.RequestsActions
import app.kyrn.ui.screens.messages.RequestsScreen
import app.kyrn.ui.screens.messages.RequestsUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import app.kyrn.ui.screens.chat.DeliveryStatus as UiStatus
import app.kyrn.feed.ui.AccountScreens
import app.kyrn.feed.ui.PostMapping
import app.kyrn.kaspa.ChatPaymentProtocol
import app.kyrn.kaspa.ChatPaymentTagPayload
import app.kyrn.services.ChatStateHub
import app.kyrn.service.KyrnNotifier

private fun pictureOf(p: ProfileData?): String? = p?.picture?.takeIf { it.startsWith("https://") }

internal fun keyChangeNoticeItems(timesMs: List<Long>, text: String): List<ChatPaymentTimeline.TimedItem> =
    timesMs.mapIndexed { index, t -> ChatPaymentTimeline.TimedItem(t, ChatItem.Notice("pqkey:$index:$t", text)) }

private fun MergedConversation.displayName(profiles: Map<String, ProfileData>): String =
    accountPubkey?.let { profiles[it]?.shownName }
        ?: nickname
        ?: accountPubkey?.let { FeedKeys.shortNpub(it) }
        ?: id.substringAfter(':').take(8)

private fun MergedConversation.avatarKey(): String = accountPubkey ?: id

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
    val video = extracted?.video?.let { VideoUi(it.posterUrl, PostMapping.duration(it.durationSeconds), it.url) }
    val text = extracted?.text ?: m.text
    return ChatItem.Bubble(
        id = m.id,
        mine = m.fromMe,
        text = text,
        status = status,
        pictures = pictures,
        video = video,
        transferFailed = m.fromMe && m.transferFailed
    )
}

@Composable
fun MessagesHost(
    vm: AppCoordinator,
    listState: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState()
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = AppTheme.colors
    val inbox = rememberInbox(vm)
    val profiles by FeedNetwork.profiles.collectAsState()
    var pickerOpen by remember { mutableStateOf(false) }
    var pickerQuery by remember { mutableStateOf("") }
    val follows by FeedNetwork.follows.collectAsState()
    val account by FeedAccount.state.collectAsState()
    val selfKey = account.publicKeyHex
    val pickerRows = remember(inbox, follows, profiles, pickerQuery, selfKey) {
        RecipientPickerLogic.rows(
            recentPubkeys = inbox.inbox.mapNotNull { it.accountPubkey },
            follows = follows,
            profiles = profiles,
            query = pickerQuery,
            self = selfKey
        ).map { row ->
            RecipientOption(
                pubkey = row.pubkey,
                name = row.name,
                subtitle = row.subtitle,
                avatarUrl = row.avatarUrl,
                isRecent = row.isRecent,
                isTypedKey = row.isTypedKey
            )
        }
    }
    val photoLabel = context.getString(R.string.p5_chat_photo_label)
    val videoLabel = context.getString(R.string.p5_chat_video_label)
    val deletedToast = context.getString(R.string.p5_toast_chat_deleted)
    var confirmDeleteConv by remember { mutableStateOf<MergedConversation?>(null) }
    val restoredToast = context.getString(R.string.p5_toast_restored)
    val startRestore = AccountScreens.rememberRestoreFlow(
        onSaveBackup = { ShellNavigator.open(Overlay.BACKUP) },
        onRestored = { ShellToast.show(restoredToast) },
        onError = { ShellToast.show(it) }
    )
    val ownPrekeyChanges by PqOwnPrekeys.changes.collectAsState()
    val ownedElsewhere by produceState(false, selfKey, ownPrekeyChanges) {
        value = withContext(Dispatchers.IO) { PqOwnPrekeys.isOwnedElsewhere(context) }
    }
    var takingOver by remember { mutableStateOf(false) }
    val conversations = remember(inbox, profiles, photoLabel, videoLabel) {
        val now = System.currentTimeMillis() / 1000
        inbox.inbox.map { conv ->
            val preview = InboxLogic.preview(conv, photoLabel, videoLabel)
            ConversationRow(
                id = conv.id,
                pubkey = conv.avatarKey(),
                name = conv.displayName(profiles),
                lastText = preview,
                time = FeedFormat.age(now, conv.lastTimeMs / 1000),
                unread = inbox.isUnread(conv),
                avatarUrl = pictureOf(conv.accountPubkey?.let { profiles[it] })
            )
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            MessagesScreen(
                state = MessagesUiState(
                    requestCount = inbox.requests.size,
                    conversations = conversations,
                    phoneNudge = ownedElsewhere,
                    phoneNudgeBusy = takingOver
                ),
                on = MessagesActions(
                    onNewMessage = {
                        pickerQuery = ""
                        pickerOpen = true
                    },
                    onOpenRequests = { ShellNavigator.open(Overlay.REQUESTS) },
                    onOpenConversation = { id -> inbox.find(id)?.let { ShellNavigator.openChat(it.sendKey()) } },
                    onLongPressConversation = { id -> confirmDeleteConv = inbox.find(id) },
                    onRestoreBackup = startRestore,
                    onUseThisPhone = {
                        if (!takingOver) {
                            takingOver = true
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) { FeedNetwork.takeOverPqPrekey(context) }
                                } finally {
                                    takingOver = false
                                }
                            }
                        }
                    }
                ),
                listState = listState
            )
        }
        SheetHost(
            visible = pickerOpen,
            onDismiss = { pickerOpen = false },
            scrimDescription = context.getString(R.string.p5_close)
        ) {
            RecipientPickerSheet(
                query = pickerQuery,
                onQueryChange = { pickerQuery = it },
                rows = pickerRows,
                onPick = { key ->
                    pickerOpen = false
                    ShellNavigator.onStartNostrDm?.invoke(key)
                }
            )
        }
    }
    BackHandler(enabled = pickerOpen) { pickerOpen = false }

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
                            InboxPrefs.remove(
                                context,
                                conv.aliases + listOfNotNull(
                                    conv.id,
                                    conv.accountPubkey,
                                    conv.accountPubkey?.let { "acct:$it" }
                                )
                            )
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

@Composable
fun RequestsHost(vm: AppCoordinator) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val inbox = rememberInbox(vm)
    val profiles by FeedNetwork.profiles.collectAsState()
    val moved = context.getString(R.string.p5_toast_request_accepted)
    val deleted = context.getString(R.string.p5_toast_request_deleted)
    val photoLabel = context.getString(R.string.p5_chat_photo_label)
    val videoLabel = context.getString(R.string.p5_chat_video_label)

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        RequestsScreen(
            state = RequestsUiState(
                rows = inbox.requests.map { c ->
                    MessageRequestRow(
                        id = c.id,
                        pubkey = c.avatarKey(),
                        name = c.displayName(profiles),
                        handle = c.accountPubkey?.let {
                            PostMapping.handleFor(profiles[it.lowercase()], it)
                        }.orEmpty(),
                        text = InboxLogic.preview(c, photoLabel, videoLabel),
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
                        InboxPrefs.remove(
                            context,
                            conv.aliases + listOfNotNull(
                                conv.id,
                                conv.accountPubkey,
                                conv.accountPubkey?.let { "acct:$it" }
                            )
                        )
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

internal fun shouldFetchChatPeerProfile(
    account: String?,
    profile: ProfileData?,
    online: Boolean,
    isProfileFresh: Boolean
): Boolean {
    if (!online || account.isNullOrBlank() || isProfileFresh) return false
    val hasKaspa = profile?.kaspaAddress?.let { KaspaAddress.isValid(it) } == true
    val hasBase = TipAssetLogic.eligibleBaseAddress(profile) != null
    return !hasKaspa && !hasBase
}

@Composable
fun ChatHost(vm: AppCoordinator, alias: String) {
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

    val account = (conv?.accountPubkey
        ?: AccountAliasRegistry.get(alias)
        ?: runCatching {
            ContactStore.resolve(alias).nostrPubkey
                ?.let { ContactStore.nostrPubkeyHex(it) }
        }.getOrNull())?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    val acceptedSet by InboxPrefs.accepted.collectAsState()
    val isRequest = conv != null && conv.id !in acceptedSet &&
        inbox.requests.any { it.id == conv.id }

    LaunchedEffect(key, isRequest, conv?.aliases) {
        if (!isRequest) {
            vm.startPrivateChat(key)
            ChatStateHub.clearUnreadPrivateChat(key)
            runCatching {
                KyrnNotifier.acknowledgeConversation(context, key)
            }
            val allAliases = conv?.aliases.orEmpty()
            allAliases.filter { it != key }.forEach { aliasKey ->
                ChatStateHub.clearUnreadPrivateChat(aliasKey)
                runCatching {
                    KyrnNotifier.acknowledgeConversation(context, aliasKey)
                }
                runCatching {
                    ChatStateHub.setPrivateConversationRead(aliasKey, isRead = true)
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
    val router = remember { MessageCoordinator.tryGetInstance() }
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
    LaunchedEffect(account, online) {
        val pub = account ?: return@LaunchedEffect
        if (!online) return@LaunchedEffect
        val currentProfile = FeedNetwork.profiles.value[pub]
        val fresh = FeedNetwork.isProfileFreshForKey(pub)
        if (shouldFetchChatPeerProfile(pub, currentProfile, online = true, isProfileFresh = fresh)) {
            FeedNetwork.fetchLatestProfile(context, pub, timeoutMs = 3_000L)
        } else {
            FeedNetwork.queueProfile(pub)
        }
    }
    val peerBaseAddress = account?.let { TipAssetLogic.eligibleBaseAddress(profiles[it]) }
    val baseWallet = rememberBaseWalletHandle()
    val basePayments = baseWallet.payments
    val baseChatEntries by BaseChatPaymentStore.entries.collectAsState()
    val baseIncomingRpcUnreachable by BaseChatIncomingCheck.rpcUnreachable.collectAsState()
    val basePriceClient = remember(context, ownPubkey) { BaseWalletRuntime.priceClient(context) }
    val basePrices by basePriceClient.prices.collectAsState()
    val peerProfile = account?.let { profiles[it] }
    val canReceive = account == null || DmGating.canMessage(peerProfile)
    val dmRecipientChanges by DmRecipients.changes.collectAsState()
    val pqPinChanges by PqPins.changes.collectAsState()
    val peerKind by produceState<DmRecipientKind?>(null, account, ownPubkey, dmRecipientChanges, pqPinChanges) {
        value = account?.let { pub -> withContext(Dispatchers.IO) { DmRecipients.cachedKind(context, pub) } }
    }
    val chatPayAllowed = account != null && DmGating.chatPayAllowed(peerKind, peerProfile)
    val chatPayOptions = if (!chatPayAllowed) emptyList() else BaseChatPayLogic.chatPayAssets(
        peerKaspaAddress = peerKaspaAddress,
        peerBaseAddress = peerBaseAddress,
        hasBaseWallet = baseWallet.available,
        online = online
    )
    var showBaseReceive by remember { mutableStateOf(false) }
    val peerSessionStates by vm.peerSessionStates.collectAsState()
    val connectedLower = remember(connected) { connected.map { it.lowercase() }.toSet() }
    val nearbyMeshPeerId = remember(conv?.aliases, account, alias, connectedLower, peerSessionStates) {
        conv?.aliases
            ?.firstOrNull { a ->
                ContactStore.isMeshPeerId(a) && a.lowercase() in connectedLower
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
                ContactStore.resolve(alias).meshPeerID
            }.getOrNull()
                ?.takeIf { ContactStore.isMeshPeerId(it) && it.lowercase() in connectedLower }
                ?.lowercase()
            ?: alias.takeIf {
                ContactStore.isMeshPeerId(it) && it.lowercase() in connectedLower
            }?.lowercase()
    }
    var uploadingPhoto by remember(alias) { mutableStateOf(false) }
    var stagedVideo by remember(alias) { mutableStateOf<VideoPickPreview?>(null) }
    var videoPrePrep by remember(alias) { mutableStateOf<VideoPrePrepSession?>(null) }
    var mediaUploadJob by remember(alias) { mutableStateOf<Job?>(null) }
    var pickSeq by remember(alias) { mutableStateOf(0) }
    var mediaStatusBase by remember(alias) { mutableStateOf<String?>(null) }
    var mediaProgressPct by remember(alias) { mutableStateOf<Int?>(null) }
    var playingVideo by remember(alias) { mutableStateOf<Pair<String, String?>?>(null) }

    val prePrepProgress by (videoPrePrep?.progress?.collectAsState() ?: remember { mutableStateOf(null) })

    DisposableEffect(alias, ownPubkey) {
        onDispose {
            mediaUploadJob?.cancel()
            videoPrePrep?.discard()
        }
    }

    val photoFailedMsg = context.getString(R.string.p5_photo_upload_failed)
    val videoFailedMsg = context.getString(R.string.p5_video_upload_failed)
    val videoOnlineOnlyMsg = context.getString(R.string.p5_video_online_only)
    val videoBleOnlyMsg = context.getString(R.string.p5_video_ble_only)
    val preparingBase = context.getString(R.string.p5_video_preparing)
    val uploadingBase = context.getString(R.string.p5_video_uploading)
    val offlinePhotoFailedMsg = context.getString(R.string.p5_chat_photo_offline_failed)
    val offlineRetryPeerMsg = context.getString(R.string.p5_chat_photo_retry_offline)
    val coinUnavailableMsg = context.getString(R.string.p5_chat_coin_unavailable)
    val coinWalletUnavailableMsg = context.getString(R.string.p5_chat_coin_wallet_unavailable)
    val photoUnavailableMsg = context.getString(R.string.p5_chat_photo_unavailable)
    val photoLabel = context.getString(R.string.p5_chat_photo_label)
    val isPureBleMeshPeer = account == null && !key.startsWith("nostr_")
    LaunchedEffect(vm) {
        vm.privateMediaErrors.collect { reason ->
            ShellToast.show(reason)
        }
    }
    val photoPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null || uploadingPhoto) return@rememberLauncherForActivityResult
        val pickedMime = MediaPickerLogic.resolveMime(context, uri)
        if (VideoPrepPolicy.isVideoMime(pickedMime)) {
            if (isPureBleMeshPeer) {
                ShellToast.show(videoBleOnlyMsg)
                return@rememberLauncherForActivityResult
            }
            if (!online || ownPubkey.isEmpty() || key.isBlank()) {
                ShellToast.show(videoOnlineOnlyMsg)
                return@rememberLauncherForActivityResult
            }
            val reqSeq = ++pickSeq
            scope.launch {
                when (val preview = VideoPreparer.inspectForPreview(context, uri)) {
                    is VideoPreviewResult.Rejected -> {
                        if (pickSeq == reqSeq) ShellToast.show(preview.reason)
                    }
                    is VideoPreviewResult.Ok -> {
                        if (pickSeq != reqSeq || uploadingPhoto) {
                            VideoPreparer.deletePreviewThumbnail(preview.preview.thumbnailUri)
                            return@launch
                        }
                        videoPrePrep?.discard()
                        stagedVideo = preview.preview
                        videoPrePrep = VideoPrePrepSession(
                            uri = uri,
                            previewThumbnailUri = preview.preview.thumbnailUri,
                            context = context,
                            scope = scope
                        )
                    }
                }
            }
            return@rememberLauncherForActivityResult
        }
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
                            MediaHelper.downscaleForMesh(context, uri, maxBytes = MediaHelper.MAX_MESH_IMAGE_BYTES)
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
    LaunchedEffect(Unit) {
        ChatPaymentStore.load(context)
        BaseChatPaymentStore.load(context)
    }
    val unverifiedSignedEntries = remember(chatPaymentEntries, account, ownPubkey, ownWalletAddress) {
        if (account == null || ownPubkey.isEmpty()) emptyList()
        else chatPaymentEntries.filter {
            !it.outgoing &&
                !it.verifiedOnNetwork &&
                !it.relayRefuted &&
                !it.kaspaSigHex.isNullOrBlank() &&
                !ChatPaymentProtocol.targetsDifferentWallet(it.address, ownWalletAddress) &&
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
                        payload = ChatPaymentTagPayload(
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
    val baseUncheckedCount = remember(baseChatEntries, ownPubkey, account) {
        if (account == null || ownPubkey.isEmpty()) 0
        else baseChatEntries.count {
            !it.outgoing && !it.verified && !it.refuted && it.matchesOwner(ownPubkey) &&
                it.peerPubkey.equals(account, ignoreCase = true)
        }
    }
    LaunchedEffect(online, account, isRequest, ownPubkey, baseUncheckedCount) {
        if (online && account != null && !isRequest && ownPubkey.isNotEmpty() && baseUncheckedCount > 0) {
            BaseChatIncomingCheck.checkDue(context, ownPubkey, account)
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
    val baseRpcUnreachable = (baseWallet.snapshot?.lastError != null) || baseIncomingRpcUnreachable
    val baseTimedItems = remember(
        baseChatEntries,
        account,
        ownPubkey,
        basePayments,
        basePrices,
        peerFirstName,
        baseWallet.ownBaseAddress,
        online,
        baseRpcUnreachable
    ) {
        BaseChatPayLogic.timelineItems(
            entries = baseChatEntries,
            peerPubkey = account,
            ownerPubkey = ownPubkey,
            payments = basePayments,
            prices = basePrices,
            nowMs = System.currentTimeMillis(),
            peerFirstName = peerFirstName,
            ownBaseAddress = baseWallet.ownBaseAddress,
            online = online,
            rpcUnreachable = baseRpcUnreachable
        )
    }
    val keyChangeTimes by produceState(emptyList<Long>(), account, ownPubkey, pqPinChanges) {
        value = if (account == null || ownPubkey.isEmpty()) {
            emptyList()
        } else {
            withContext(Dispatchers.IO) { PqPins.keyChanges(context, ownPubkey, account) }
        }
    }
    val keyChangeItems = remember(keyChangeTimes, name) {
        keyChangeNoticeItems(keyChangeTimes, context.getString(R.string.pq_key_changed, name))
    }
    val items = remember(
        timedBubbles,
        baseTimedItems,
        keyChangeItems,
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
            bubbles = timedBubbles + baseTimedItems + keyChangeItems,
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
    val selectedBaseDetail: BasePaymentDetailUiState? = selectedPaymentCardId?.let { cardId ->
        val entry = baseChatEntries.firstOrNull {
            it.outgoing &&
                it.matchesOwner(ownPubkey) &&
                (account == null || it.peerPubkey.equals(account, ignoreCase = true)) &&
                BaseChatPayLogic.cardId(it.txHash, true) == cardId
        } ?: return@let null
        val rec = BaseChatPayLogic.liveRecordFor(entry.txHash, basePayments) ?: return@let null
        val nowMs = System.currentTimeMillis()
        BaseWalletUiLogic.basePaymentDetailOf(
            record = rec,
            allPayments = basePayments,
            currentBaseAddress = baseWallet.ownBaseAddress,
            prices = basePrices,
            nowMs = nowMs,
            sentTimeText = formatSentTimestamp(rec.createdAtMs, nowMs),
            peerName = name
        )
    }
    val selectedBaseIncoming: BaseChatPaymentEntry? = selectedPaymentCardId?.let { cardId ->
        baseChatEntries.firstOrNull {
            !it.outgoing &&
                it.matchesOwner(ownPubkey) &&
                (account == null || it.peerPubkey.equals(account, ignoreCase = true)) &&
                BaseChatPayLogic.cardId(it.txHash, false) == cardId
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

    val radioState by NearbyRadio.state.collectAsState()
    val activePct = if (uploadingPhoto && mediaStatusBase == preparingBase) prePrepProgress else mediaProgressPct
    val effectiveMediaStatus = if (uploadingPhoto && mediaStatusBase != null) {
        MediaPickerLogic.formatPercentLabel(mediaStatusBase!!, activePct)
    } else {
        null
    }

    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
            androidx.compose.runtime.key(ownPubkey) {
                val playSessions by app.kyrn.play.core.PlayService.sessions.collectAsState()
                val chatPlayInviteCount = remember(playSessions, ownPubkey, account, isRequest) {
                    if (account != null && !isRequest) {
                        app.kyrn.play.core.PlayService.pendingIncomingInvites(playSessions, ownPubkey).count {
                            it.transport == app.kyrn.play.core.GameTransport.DIRECT_MESSAGE &&
                                it.channelId.equals(account, ignoreCase = true)
                        }
                    } else {
                        0
                    }
                }
                ChatScreen(
                    state = ChatUiState(
                        name = name,
                        pubkey = account ?: conv?.id ?: alias,
                        accountPubkey = ownPubkey,
                        avatarUrl = if (isRequest) null else pictureOf(account?.let { profiles[it] }),
                        nearbyNow = nearbyNow,
                        isRequest = isRequest,
                        items = items,
                        composerText = composer,
                        coinEnabled = account != null && chatPayOptions.isNotEmpty(),
                        headerEnabled = account != null,
                        coinVisible = account == null || chatPayAllowed,
                        canReceive = canReceive,
                        playVisible = account != null && !isRequest && canReceive,
                        playInviteCount = chatPlayInviteCount,
                        photoEnabled = isChatPhotoEnabled(
                            online = online,
                            ownPubkeyPresent = ownPubkey.isNotEmpty(),
                            uploadingPhoto = uploadingPhoto,
                            nearbyMeshPeerId = nearbyMeshPeerId
                        ),
                        uploadingPhoto = uploadingPhoto,
                        hasStagedVideo = stagedVideo != null,
                        stagedVideoThumb = stagedVideo?.thumbnailUri,
                        stagedVideoDuration = stagedVideo?.formattedDuration,
                        mediaStatusLabel = effectiveMediaStatus,
                        mediaProgress = activePct?.let { it / 100f },
                        canCancelMedia = mediaUploadJob?.isActive == true,
                        offlineRadioState = if (online) NearbyRadioState.READY else radioState
                    ),
                    on = ChatActions(
                        onBack = {
                            mediaUploadJob?.cancel()
                            videoPrePrep?.discard()
                            ShellNavigator.handleBack { false }
                        },
                        onFixRadio = { NearbyRadio.onFix?.invoke() },
                        onOpenProfile = { account?.let { openAuthor(it, null) } },
                        onOpenPlay = { ShellNavigator.openPlay(peerPubkey = account) },
                        onCoin = {
                            val destPub = account ?: return@ChatActions
                            if (chatPayOptions.isEmpty()) return@ChatActions
                            ShellTipSheet.open(
                                TipSheetRequest(
                                    kind = TipKind.SEND_IN_CHAT,
                                    recipientPubkey = destPub,
                                    recipientName = name,
                                    avatarUrl = pictureOf(profiles[destPub]),
                                    kaspaAddress = peerKaspaAddress,
                                    baseAddress = peerBaseAddress,
                                    postId = null
                                )
                            )
                        },
                        onCoinDisabled = {
                            val msg = if (peerBaseAddress != null && peerKaspaAddress == null) {
                                coinWalletUnavailableMsg
                            } else {
                                coinUnavailableMsg
                            }
                            ShellToast.show(msg)
                        },
                        onPhotoDisabled = {
                            if (!uploadingPhoto) ShellToast.show(photoUnavailableMsg)
                        },
                        onAddPhoto = {
                            photoPicker.launch(
                                androidx.activity.result.PickVisualMediaRequest(
                                    androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageAndVideo
                                )
                            )
                        },
                        onRemoveStagedVideo = {
                            pickSeq++
                            videoPrePrep?.discard()
                            videoPrePrep = null
                            stagedVideo = null
                        },
                        onCancelMedia = {
                            mediaUploadJob?.cancel()
                        },
                        onPlayVideo = { url, poster ->
                            if (!isRequest) playingVideo = url to poster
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
                            val pendingVideo = stagedVideo
                            val currentPrePrep = videoPrePrep
                            if (canReceive && pendingVideo != null && key.isNotBlank() && !uploadingPhoto) {
                                if (isPureBleMeshPeer) {
                                    ShellToast.show(videoBleOnlyMsg)
                                    return@ChatActions
                                }
                                if (!online || ownPubkey.isEmpty()) {
                                    ShellToast.show(videoOnlineOnlyMsg)
                                    return@ChatActions
                                }
                                val expectedPub = ownPubkey
                                val actionGen = FeedActions.currentGeneration()
                                uploadingPhoto = true
                                mediaStatusBase = preparingBase
                                mediaProgressPct = null
                                lateinit var jobRef: Job
                                jobRef = scope.launch {
                                    try {
                                        val session = currentPrePrep ?: VideoPrePrepSession(
                                            uri = pendingVideo.uri,
                                            previewThumbnailUri = pendingVideo.thumbnailUri,
                                            context = context,
                                            scope = scope
                                        ).also { videoPrePrep = it }
                                        val prepRes = session.awaitPrepared()
                                        if (!FeedActions.isStillCurrent(actionGen, expectedPub)) return@launch
                                        when (prepRes) {
                                            is VideoPrepResult.Failed -> {
                                                videoPrePrep = null
                                                ShellToast.show(prepRes.reason)
                                            }
                                            is VideoPrepResult.Ok -> {
                                                mediaStatusBase = uploadingBase
                                                mediaProgressPct = null
                                                when (
                                                    val up = uploadPreparedPrivateVideo(context, prepRes.media) { pct ->
                                                        mediaProgressPct = pct
                                                    }
                                                ) {
                                                    is PrivateVideoUploadOutcome.Ok -> {
                                                        if (!FeedActions.isStillCurrent(actionGen, expectedPub)) return@launch
                                                        if (isRequest && conv != null) {
                                                            InboxPrefs.accept(context, conv.id)
                                                        }
                                                        val payload = if (text.isEmpty()) up.url else "$text\n${up.url}"
                                                        vm.sendDirectMessage(key, payload)
                                                        composer = ""
                                                        stagedVideo = null
                                                        session.discard()
                                                        videoPrePrep = null
                                                    }
                                                    is PrivateVideoUploadOutcome.Failed -> {
                                                        ShellToast.show(up.reason ?: videoFailedMsg)
                                                    }
                                                }
                                            }
                                        }
                                    } finally {
                                        if (mediaUploadJob === jobRef) {
                                            uploadingPhoto = false
                                            mediaStatusBase = null
                                            mediaProgressPct = null
                                            mediaUploadJob = null
                                        }
                                    }
                                }
                                mediaUploadJob = jobRef
                            } else if (canReceive && text.isNotEmpty() && key.isNotBlank() && !uploadingPhoto) {
                                if (isRequest && conv != null) {
                                    InboxPrefs.accept(context, conv.id)
                                }
                                vm.sendDirectMessage(key, text)
                                composer = ""
                            }
                        },
                        onRetryPhoto = { msgId ->
                            if (!canReceive) return@ChatActions
                            val retryKeys = conv?.aliases?.let { it + key } ?: setOf(key)
                            if (!vm.retryFailedTextSend(msgId, expectedConversationKeys = retryKeys)) {
                                val targetPeer = nearbyMeshPeerId
                                if (targetPeer != null) {
                                    vm.retryFailedMediaSend(msgId, targetPeer)
                                } else {
                                    ShellToast.show(offlineRetryPeerMsg)
                                }
                            }
                        }
                    )
                )
            }
        }

        PaymentDetailSheetOverlay(
            detail = selectedDetail,
            rawTxId = selectedEntry?.txId,
            retryPrefill = selectedRetryPrefill,
            onDismiss = { selectedPaymentCardId = null }
        )
        BasePaymentDetailSheetOverlay(
            detail = selectedBaseDetail,
            onDismiss = { selectedPaymentCardId = null },
            onAddEth = {
                selectedPaymentCardId = null
                showBaseReceive = true
            }
        )
        BaseIncomingDetailSheetOverlay(
            entry = selectedBaseIncoming,
            senderName = name,
            ownBaseAddress = baseWallet.ownBaseAddress,
            onDismiss = { selectedPaymentCardId = null }
        )
        ReceiveSheetOverlay(
            visible = showBaseReceive,
            address = ownWalletAddress,
            onDismiss = { showBaseReceive = false },
            baseAddress = baseWallet.ownBaseAddress,
            initialNetwork = ReceiveNetwork.BASE,
            showNetworkPicker = true
        )
        playingVideo?.let { (url, poster) ->
            FullScreenVideo(
                url = url,
                onClose = { playingVideo = null },
                posterUrl = poster
            )
        }
    }

    val legacyConsents by vm.legacyPrivateMediaConsents.collectAsState()
    val legacyConsent = remember(legacyConsents, key, alias, nearbyMeshPeerId, conv?.aliases) {
        val candidateKeys = buildSet {
            add(key.trim().lowercase())
            add(alias.trim().lowercase())
            add(ContactStore.canonicalConversationId(key).trim().lowercase())
            add(ContactStore.canonicalConversationId(alias).trim().lowercase())
            nearbyMeshPeerId?.let { peerId ->
                add(peerId.trim().lowercase())
                add(ContactStore.canonicalConversationId(peerId).trim().lowercase())
            }
            conv?.aliases?.forEach { a ->
                add(a.trim().lowercase())
                add(ContactStore.canonicalConversationId(a).trim().lowercase())
            }
        }
        candidateKeys.firstNotNullOfOrNull { legacyConsents[it] }
    }
    legacyConsent?.let { req ->
        AlertDialog(
            onDismissRequest = { vm.cancelLegacyPrivateMedia(req.requestId) },
            title = { Text(context.getString(R.string.private_media_legacy_title)) },
            text = {
                ApplyHideOverlayWindows()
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
