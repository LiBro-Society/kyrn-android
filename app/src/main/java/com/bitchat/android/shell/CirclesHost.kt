package com.bitchat.android.shell

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.bitchat.android.R
import com.bitchat.android.circles.CircleProtocol
import com.bitchat.android.circles.CircleService
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedFormat
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.feed.ProfileData
import com.bitchat.android.feed.ProfileMetadata
import com.bitchat.android.feed.media.BlossomServers
import com.bitchat.android.feed.media.BlossomUploader
import com.bitchat.android.feed.media.ExifStripper
import com.bitchat.android.feed.media.NoteMediaExtractor
import com.bitchat.android.feed.media.PictureSettings
import com.bitchat.android.feed.media.UploadResult
import com.bitchat.android.feed.media.UserBlossomServers
import com.bitchat.android.feed.ui.PostMapping
import com.bitchat.android.gateway.GatewayService
import com.bitchat.android.ui.ChatViewModel
import com.bitchat.android.ui.screens.circles.CircleCandidateUi
import com.bitchat.android.ui.screens.circles.CircleChipUi
import com.bitchat.android.ui.screens.circles.CircleInviteUi
import com.bitchat.android.ui.screens.circles.CircleMemberUi
import com.bitchat.android.ui.screens.circles.CirclePostUi
import com.bitchat.android.ui.screens.circles.CircleReplyUi
import com.bitchat.android.ui.screens.circles.CircleThreadActions
import com.bitchat.android.ui.screens.circles.CircleThreadScreen
import com.bitchat.android.ui.screens.circles.CircleThreadUiState
import com.bitchat.android.ui.screens.circles.CirclesFeedActions
import com.bitchat.android.ui.screens.circles.CirclesFeedUiState
import com.bitchat.android.ui.screens.circles.CirclesFeedView
import com.bitchat.android.ui.screens.circles.NewCircleActions
import com.bitchat.android.ui.screens.circles.NewCircleScreen
import com.bitchat.android.ui.screens.circles.NewCircleUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.DateFormat
import java.util.Date

/** Lightweight signal so NewCircleHost can immediately focus a newly created Circle. */
internal object CircleSignals {
    var pendingSelectCircleId by mutableStateOf<String?>(null)
}

/**
 * Strips EXIF and uploads up to 4 selected images to Blossom for Circle posts/replies.
 * Returns null if the user is offline, keys are unavailable, or any upload fails.
 */
internal suspend fun uploadCirclePhotos(context: Context, uris: List<Uri>): List<String>? =
    withContext(Dispatchers.IO) {
        if (uris.isEmpty()) return@withContext emptyList()
        val app = context.applicationContext
        val pub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase() ?: return@withContext null
        if (FeedAccount.privateKeyHex(app) == null) return@withContext null

        val selected = uris.take(4)
        val prepared = selected.map { uri ->
            try {
                val bytes = app.contentResolver.openInputStream(uri)?.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > ComposeLogic.MAX_PHOTO_INPUT_BYTES) return@use null
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
                bytes?.let { ExifStripper.prepare(it) }
            } catch (_: Exception) {
                null
            } ?: return@withContext null
        }
        if (prepared.isEmpty()) return@withContext null

        if (UserBlossomServers.cached().isEmpty()) {
            runCatching { UserBlossomServers.refresh(app, pub) }
        }
        val servers = BlossomServers.choose(UserBlossomServers.cached())
        // Sign BUD-11 kind-24242 upload authorization with a throwaway ephemeral keypair so
        // Circle media uploads on Blossom cannot be linked back to the user's real Nostr pubkey.
        val (ephemeralPriv, ephemeralPub) = com.bitchat.android.nostr.NostrCrypto.generateKeyPair()
        val urls = mutableListOf<String>()
        for (img in prepared) {
            when (val res = BlossomUploader.upload(app, img, servers, ephemeralPub, ephemeralPriv)) {
                is UploadResult.Ok -> urls.add(res.url)
                is UploadResult.Failed -> return@withContext null
            }
        }
        urls
    }

@Composable
private fun rememberVerifiedNearbyPubkeys(active: Boolean): Set<String> {
    var nearby by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(active) {
        if (!active) {
            nearby = emptySet()
            return@LaunchedEffect
        }
        while (true) {
            nearby = try {
                GatewayService.shared.verifiedNearbyAccountPeers()
                    .map { it.nostrPubkeyHex.trim().lowercase() }
                    .filter { CircleProtocol.isValidHex64(it) }
                    .toSet()
            } catch (_: Exception) {
                emptySet()
            }
            delay(3_000L)
        }
    }
    return nearby
}

private fun displayNameForPubkey(
    pubkey: String,
    profiles: Map<String, ProfileData>,
    me: String?,
    ownMeta: ProfileData?
): String {
    val norm = pubkey.trim().lowercase()
    val meta = if (me != null && norm == me) {
        profiles[norm] ?: ownMeta
    } else {
        profiles[norm]
    }
    return meta?.shownName?.takeIf { it.isNotBlank() } ?: FeedKeys.shortNpub(norm)
}

private fun avatarUrlForPubkey(
    pubkey: String,
    profiles: Map<String, ProfileData>,
    me: String?,
    ownMeta: ProfileData?
): String? {
    val norm = pubkey.trim().lowercase()
    val meta = if (me != null && norm == me) {
        profiles[norm] ?: ownMeta
    } else {
        profiles[norm]
    }
    return PostMapping.httpsUrlOrNull(meta?.picture)
}

/**
 * Live host for the Home -> Circles tab view.
 */
@Composable
fun CirclesFeedHost(meshReady: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val account by FeedAccount.state.collectAsState()
    val ownJson by FeedAccount.ownProfileJson.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val autoLoadPictures by PictureSettings.autoLoad.collectAsState()
    val online = rememberIsOnline()

    val circles by CircleService.circles.collectAsState()
    val invites by CircleService.invites.collectAsState()
    val messagesByCircle by CircleService.messagesByCircle.collectAsState()
    val nearbyPubkeys = rememberVerifiedNearbyPubkeys(active = meshReady)

    val me = account.publicKeyHex?.trim()?.lowercase()
    val ownMeta = remember(ownJson) { ownJson?.let { ProfileMetadata.parse(it) } }
    val ownName = ownMeta?.shownName
    val ownAvatar = PostMapping.httpsUrlOrNull(ownMeta?.picture)

    var selectedCircleId by rememberSaveable { mutableStateOf<String?>(null) }

    // Consume pending selection from NewCircleHost or fall back to first Circle.
    LaunchedEffect(circles, CircleSignals.pendingSelectCircleId) {
        val pending = CircleSignals.pendingSelectCircleId
        if (pending != null && circles.any { it.circleId == pending }) {
            selectedCircleId = pending
            CircleSignals.pendingSelectCircleId = null
        } else if (selectedCircleId == null || circles.none { it.circleId == selectedCircleId }) {
            selectedCircleId = circles.firstOrNull()?.circleId
        }
    }

    val selectedCircle = remember(circles, selectedCircleId) {
        circles.firstOrNull { it.circleId == selectedCircleId }
    }

    // Track active Circle view so incoming messages don't bump unread while reading.
    DisposableEffect(selectedCircle?.circleId) {
        CircleService.setViewingCircle(selectedCircle?.circleId)
        onDispose { CircleService.setViewingCircle(null) }
    }
    LaunchedEffect(selectedCircle?.circleId, selectedCircle?.unreadCount) {
        val active = selectedCircle ?: return@LaunchedEffect
        if (active.unreadCount > 0) {
            withContext(Dispatchers.IO) {
                CircleService.markRead(context, active.circleId)
            }
        }
    }
    LaunchedEffect(selectedCircle?.members) {
        val members = selectedCircle?.members.orEmpty()
        if (members.isNotEmpty()) FeedNetwork.queueProfiles(members)
    }

    var quickExpanded by remember(selectedCircle?.circleId) { mutableStateOf(false) }
    var quickText by remember(selectedCircle?.circleId) { mutableStateOf("") }
    var quickPhotos by remember(selectedCircle?.circleId) { mutableStateOf<List<Uri>>(emptyList()) }
    var quickSending by remember(selectedCircle?.circleId) { mutableStateOf(false) }
    var loadedPictures by remember { mutableStateOf(setOf<String>()) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(4)) { uris ->
        quickPhotos = (quickPhotos + uris).distinct().take(4)
    }

    val nowSeconds = System.currentTimeMillis() / 1000L

    val circleChips = remember(circles, profiles, ownName) {
        circles.map { c ->
            CircleChipUi(
                circleId = c.circleId,
                name = CircleService.displayNameFor(c, profiles, ownName),
                unreadCount = c.unreadCount,
                muted = c.muted,
                memberCount = c.members.size
            )
        }
    }

    val inviteUis = remember(invites, profiles, ownName, me, ownMeta) {
        invites.map { inv ->
            val rawPreview = inv.lastMessagePreview.orEmpty()
            // Strip remote media URLs from invite preview text; avatars stay null until accepted.
            val cleanPreview = NoteMediaExtractor.extract(rawPreview).text.ifBlank { "" }
            CircleInviteUi(
                circleId = inv.circleId,
                name = CircleService.displayNameFor(inv, profiles, ownName),
                creatorPubkey = inv.creatorPubkey,
                creatorName = displayNameForPubkey(inv.creatorPubkey, profiles, me, ownMeta),
                memberCount = inv.members.size,
                previewText = cleanPreview
            )
        }
    }

    val selectedMembers = remember(selectedCircle, profiles, me, ownMeta, nearbyPubkeys) {
        val c = selectedCircle ?: return@remember emptyList()
        c.members
            .sortedWith(
                compareByDescending<String> { it == me }
                    .thenByDescending { it in nearbyPubkeys }
                    .thenBy { displayNameForPubkey(it, profiles, me, ownMeta).lowercase() }
            )
            .map { pk ->
                val isSelf = me != null && pk == me
                val meta = if (isSelf) (profiles[pk] ?: ownMeta) else profiles[pk]
                CircleMemberUi(
                    pubkey = pk,
                    name = displayNameForPubkey(pk, profiles, me, ownMeta),
                    handle = PostMapping.handleFor(meta, pk, suppressDuplicateNpub = true),
                    avatarUrl = avatarUrlForPubkey(pk, profiles, me, ownMeta),
                    isSelf = isSelf,
                    isNearbyNow = !isSelf && pk in nearbyPubkeys
                )
            }
    }

    val postsUi = remember(selectedCircle, messagesByCircle, profiles, me, ownMeta, autoLoadPictures, loadedPictures) {
        val c = selectedCircle ?: return@remember emptyList()
        val allMsgs = messagesByCircle[c.circleId].orEmpty()
        val replyCounts = allMsgs.asSequence()
            .filter { it.isReply }
            .groupingBy { it.replyToId!! }
            .eachCount()
        allMsgs.asSequence()
            .filterNot { it.isReply }
            .sortedByDescending { it.createdAt }
            .map { msg ->
                val media = NoteMediaExtractor.extract(msg.content)
                CirclePostUi(
                    id = msg.id,
                    pubkey = msg.senderPubkey,
                    name = displayNameForPubkey(msg.senderPubkey, profiles, me, ownMeta),
                    time = FeedFormat.age(nowSeconds, msg.createdAt.toLong()),
                    text = media.text,
                    avatarUrl = avatarUrlForPubkey(msg.senderPubkey, profiles, me, ownMeta),
                    pictures = media.pictures.map { it.url },
                    picturesHidden = !autoLoadPictures && msg.id !in loadedPictures,
                    replyCount = replyCounts[msg.id] ?: 0
                )
            }
            .toList()
    }

    val selectedName = selectedCircle?.let { CircleService.displayNameFor(it, profiles, ownName) }.orEmpty()
    val photosOnlineOnly = context.getString(R.string.p5_circles_toast_photos_online_only)
    val textTooLong = context.getString(R.string.p5_circles_toast_text_too_long)
    val photoUploadFailed = context.getString(R.string.p5_photo_upload_failed)
    val sendFailed = context.getString(R.string.p5_circles_toast_send_failed)

    CirclesFeedView(
        state = CirclesFeedUiState(
            ownPubkey = me.orEmpty(),
            ownName = ownName,
            ownAvatarUrl = ownAvatar,
            circles = circleChips,
            selectedCircleId = selectedCircle?.circleId,
            selectedCircleName = selectedName,
            selectedMemberCount = selectedCircle?.members?.size ?: 0,
            selectedMuted = selectedCircle?.muted == true,
            selectedMembers = selectedMembers,
            invites = inviteUis,
            posts = postsUi,
            quickPostExpanded = quickExpanded,
            quickPostText = quickText,
            quickPostPhotos = quickPhotos.map { it.toString() },
            quickPostSending = quickSending
        ),
        on = CirclesFeedActions(
            onSelectCircle = { id ->
                selectedCircleId = id
            },
            onCreateCircle = {
                ShellNavigator.openNewCircle()
            },
            onOpenPost = { postId ->
                val cId = selectedCircle?.circleId ?: return@CirclesFeedActions
                ShellNavigator.openCircleThread(cId, postId)
            },
            onOpenAuthor = { pk -> openAuthor(pk, me) },
            onLoadPictures = { postId -> loadedPictures = loadedPictures + postId },
            onQuickPostExpand = { quickExpanded = true },
            onQuickPostCollapse = {
                quickExpanded = false
                quickText = ""
                quickPhotos = emptyList()
            },
            onQuickPostTextChange = { next ->
                val maxLen = CircleProtocol.maxCaptionChars(quickPhotos.size)
                val (safe, warn) = FeedKeys.guardPublicInput(next, account.publicKeyHex)
                if (warn != null) {
                    quickText = ""
                    ShellToast.show(warn)
                } else if (safe.length <= maxLen || safe.length < quickText.length) {
                    quickText = safe
                }
            },
            onQuickPostAddPhoto = {
                if (!online) {
                    ShellToast.show(photosOnlineOnly)
                } else {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }
            },
            onQuickPostRemovePhoto = { uriStr ->
                quickPhotos = quickPhotos.filterNot { it.toString() == uriStr }
            },
            onQuickPostSend = {
                val activeCircle = selectedCircle ?: return@CirclesFeedActions
                if (quickSending) return@CirclesFeedActions
                val textToSend = quickText
                val photosToSend = quickPhotos
                if (textToSend.isBlank() && photosToSend.isEmpty()) return@CirclesFeedActions
                if (photosToSend.isNotEmpty() && !online) {
                    ShellToast.show(photosOnlineOnly)
                    return@CirclesFeedActions
                }
                if (textToSend.trim().length > CircleProtocol.maxCaptionChars(photosToSend.size)) {
                    ShellToast.show(textTooLong)
                    return@CirclesFeedActions
                }
                quickSending = true
                scope.launch {
                    val uploadedUrls = if (photosToSend.isNotEmpty()) {
                        uploadCirclePhotos(context, photosToSend)
                    } else {
                        emptyList()
                    }
                    if (uploadedUrls == null) {
                        quickSending = false
                        ShellToast.show(photoUploadFailed)
                        return@launch
                    }
                    val sent = withContext(Dispatchers.IO) {
                        CircleService.sendPost(context, activeCircle.circleId, textToSend, uploadedUrls)
                    }
                    quickSending = false
                    if (sent != null) {
                        quickText = ""
                        quickPhotos = emptyList()
                        quickExpanded = false
                        val toast = if (online) {
                            context.getString(R.string.p5_circles_toast_sent, selectedName)
                        } else {
                            context.getString(R.string.p5_circles_toast_sent_offline, selectedName)
                        }
                        ShellToast.show(toast)
                    } else {
                        ShellToast.show(sendFailed)
                    }
                }
            },
            onAcceptInvite = { id ->
                scope.launch {
                    val invName = invites.firstOrNull { it.circleId == id }
                        ?.let { CircleService.displayNameFor(it, profiles, ownName) }
                        .orEmpty()
                    val ok = withContext(Dispatchers.IO) { CircleService.acceptInvite(context, id) }
                    if (ok) {
                        selectedCircleId = id
                        ShellToast.show(context.getString(R.string.p5_circles_toast_invite_accepted, invName))
                    }
                }
            },
            onDeleteInvite = { id ->
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { CircleService.deleteInvite(context, id) }
                    if (ok) {
                        ShellToast.show(context.getString(R.string.p5_circles_toast_invite_deleted))
                    }
                }
            },
            onRenameCircle = { id, newName ->
                val (safe, warn) = FeedKeys.guardPublicInput(newName, account.publicKeyHex)
                if (warn != null) {
                    ShellToast.show(warn)
                    return@CirclesFeedActions
                }
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { CircleService.renameCircle(context, id, safe) }
                    if (ok) {
                        ShellToast.show(context.getString(R.string.p5_circles_toast_renamed))
                    }
                }
            },
            onToggleMuted = { id, muted ->
                scope.launch(Dispatchers.IO) {
                    CircleService.setMuted(context, id, muted)
                }
            },
            onLeaveCircle = { id ->
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { CircleService.leaveCircle(context, id) }
                    if (ok) {
                        ShellToast.show(context.getString(R.string.p5_circles_toast_left))
                    }
                }
            },
            onDeletePost = { postId ->
                val cid = selectedCircle?.circleId ?: return@CirclesFeedActions
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { CircleService.deleteMessage(context, cid, postId) }
                    if (ok) {
                        ShellToast.show(context.getString(R.string.p5_circles_toast_msg_deleted))
                    }
                }
            }
        )
    )
}

/**
 * Extracts distinct accepted DM account pubkeys in recency order, strictly excluding unaccepted
 * stranger message requests so their profiles and avatars are never fetched or shown.
 */
internal fun acceptedRecentDmPubkeys(
    conversations: List<MergedConversation>,
    follows: Set<String>,
    accepted: Set<String>,
    ownPubkey: String?
): List<String> {
    val normOwn = ownPubkey?.trim()?.lowercase()
    val (inbox, _) = InboxLogic.split(conversations, follows, accepted)
    return inbox.asSequence()
        .mapNotNull { conv -> conv.accountPubkey?.trim()?.lowercase() }
        .filter { CircleProtocol.isValidHex64(it) && it != normOwn }
        .distinct()
        .toList()
}

/**
 * Live host for Overlay.NEW_CIRCLE:
 * Lists verified Nearby peers first, then Following, then accepted recent DM account contacts.
 */
@Composable
fun NewCircleHost(chatViewModel: ChatViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val account by FeedAccount.state.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val follows by FeedNetwork.follows.collectAsState()
    val privateChats by chatViewModel.privateChats.collectAsState()
    val connectedPeers by chatViewModel.connectedPeers.collectAsState()
    val peerNicknames by chatViewModel.peerNicknames.collectAsState()
    val myNickname by chatViewModel.nickname.collectAsState()
    val accepted by InboxPrefs.accepted.collectAsState()
    val paymentEntries by ChatPaymentStore.entries.collectAsState()
    val me = account.publicKeyHex?.trim()?.lowercase()

    var name by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var selected by remember { mutableStateOf(setOf<String>()) }

    // Poll verified nearby account peers reactively.
    var verifiedNearby by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var verifiedNearbyPeerMap by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(connectedPeers) {
        while (true) {
            val rawPeers = try {
                GatewayService.shared.verifiedNearbyAccountPeers()
            } catch (_: Exception) {
                emptyList()
            }
            val nextNearby = LinkedHashMap<String, String>()
            val nextPeerMap = LinkedHashMap<String, String>()
            for (peer in rawPeers) {
                val pk = peer.nostrPubkeyHex.trim().lowercase()
                if (CircleProtocol.isValidHex64(pk) && pk != me) {
                    nextNearby[pk] = peerNicknames[peer.peerId]?.takeIf { it.isNotBlank() } ?: ""
                    nextPeerMap[peer.peerId] = pk
                }
            }
            verifiedNearby = nextNearby
            verifiedNearbyPeerMap = nextPeerMap
            delay(3_000L)
        }
    }

    // Resolve accepted recent DM account pubkeys off the main thread, never leaking unaccepted
    // stranger DM requests into the picker or profile fetch queue.
    var recentDmPubkeys by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(privateChats, peerNicknames, myNickname, follows, accepted, paymentEntries, me, verifiedNearbyPeerMap) {
        recentDmPubkeys = withContext(Dispatchers.IO) {
            val textInputs = inboxInputs(
                context = context,
                chats = privateChats,
                nicknames = peerNicknames,
                myNickname = myNickname,
                myPeerID = chatViewModel.myPeerID,
                nearbyAccountPeers = verifiedNearbyPeerMap
            )
            val merged = InboxLogic.merge(textInputs)
            val fromInbox = acceptedRecentDmPubkeys(
                conversations = merged,
                follows = follows,
                accepted = accepted,
                ownPubkey = me
            )
            val outgoingPayPeers = if (me != null) {
                paymentEntries
                    .asSequence()
                    .filter { it.outgoing && it.matchesOwner(me) }
                    .sortedByDescending { it.timestampMs }
                    .map { it.peerPubkey.trim().lowercase() }
                    .filter { CircleProtocol.isValidHex64(it) && it != me }
                    .toList()
            } else {
                emptyList()
            }
            (fromInbox + outgoingPayPeers).distinct()
        }
    }

    val allCandidatePubkeys = remember(verifiedNearby, follows, recentDmPubkeys) {
        (verifiedNearby.keys + follows + recentDmPubkeys)
            .map { it.trim().lowercase() }
            .filter { CircleProtocol.isValidHex64(it) && it != me }
            .distinct()
    }
    LaunchedEffect(allCandidatePubkeys) {
        if (allCandidatePubkeys.isNotEmpty()) FeedNetwork.queueProfiles(allCandidatePubkeys)
    }

    val normQuery = query.trim().lowercase()

    fun toCandidate(pk: String, isNearby: Boolean, fallbackNick: String? = null): CircleCandidateUi {
        val meta = profiles[pk]
        val display = meta?.shownName?.takeIf { it.isNotBlank() }
            ?: fallbackNick?.takeIf { it.isNotBlank() }
            ?: FeedKeys.shortNpub(pk)
        val handle = PostMapping.handleFor(meta, pk, suppressDuplicateNpub = true)
        return CircleCandidateUi(
            pubkey = pk,
            name = display,
            handle = handle,
            avatarUrl = PostMapping.httpsUrlOrNull(meta?.picture),
            isNearbyNow = isNearby
        )
    }

    fun matchesQuery(c: CircleCandidateUi): Boolean {
        if (normQuery.isEmpty()) return true
        return c.name.lowercase().contains(normQuery) ||
            c.handle.lowercase().contains(normQuery) ||
            c.pubkey.startsWith(normQuery)
    }

    val nearbyList = remember(verifiedNearby, profiles, normQuery) {
        verifiedNearby.entries
            .map { (pk, nick) -> toCandidate(pk, isNearby = true, fallbackNick = nick) }
            .filter(::matchesQuery)
            .sortedBy { it.name.lowercase() }
    }
    val nearbyKeys = remember(verifiedNearby) { verifiedNearby.keys }

    val followingList = remember(follows, nearbyKeys, profiles, normQuery, me) {
        follows.asSequence()
            .map { it.trim().lowercase() }
            .filter { CircleProtocol.isValidHex64(it) && it != me && it !in nearbyKeys }
            .distinct()
            .map { toCandidate(it, isNearby = false) }
            .filter(::matchesQuery)
            .sortedBy { it.name.lowercase() }
            .toList()
    }
    val followingKeys = remember(follows) { follows.map { it.trim().lowercase() }.toSet() }

    val recentList = remember(recentDmPubkeys, nearbyKeys, followingKeys, profiles, normQuery) {
        recentDmPubkeys.asSequence()
            .filter { it !in nearbyKeys && it !in followingKeys }
            .map { toCandidate(it, isNearby = false) }
            .filter(::matchesQuery)
            .toList()
    }

    Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        NewCircleScreen(
            state = NewCircleUiState(
                name = name,
                query = query,
                selectedPubkeys = selected,
                nearbyContacts = nearbyList,
                followingContacts = followingList,
                recentContacts = recentList
            ),
            on = NewCircleActions(
                onBack = { ShellNavigator.handleBack { false } },
                onNameChange = { next ->
                    val (safe, warn) = FeedKeys.guardPublicInput(next, account.publicKeyHex)
                    if (warn != null) {
                        name = ""
                        ShellToast.show(warn)
                    } else if (safe.length <= CircleProtocol.MAX_SUBJECT_CHARS) {
                        name = safe
                    }
                },
                onQueryChange = { query = it },
                onToggleMember = { pk ->
                    selected = if (pk in selected) {
                        selected - pk
                    } else if (selected.size < CircleProtocol.MAX_OTHER_MEMBERS) {
                        selected + pk
                    } else {
                        selected
                    }
                },
                onCreate = {
                    val trimmedName = name.trim()
                    if (trimmedName.isEmpty() ||
                        selected.size !in CircleProtocol.MIN_OTHER_MEMBERS..CircleProtocol.MAX_OTHER_MEMBERS
                    ) {
                        return@NewCircleActions
                    }
                    scope.launch {
                        val created = withContext(Dispatchers.IO) {
                            CircleService.createCircle(context, trimmedName, selected)
                        }
                        if (created != null) {
                            CircleSignals.pendingSelectCircleId = created.circleId
                            ShellToast.show(context.getString(R.string.p5_circles_toast_created))
                            ShellNavigator.closeOverlay()
                        } else {
                            ShellToast.show(context.getString(R.string.p5_circles_toast_send_failed))
                        }
                    }
                }
            )
        )
    }
}

/**
 * Live host for Overlay.CIRCLE_THREAD: parent post + chronological replies + private E2E reply bar.
 */
@Composable
fun CircleThreadHost(circleId: String, postId: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val account by FeedAccount.state.collectAsState()
    val ownJson by FeedAccount.ownProfileJson.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val autoLoadPictures by PictureSettings.autoLoad.collectAsState()
    val online = rememberIsOnline()

    val circles by CircleService.circles.collectAsState()
    val messagesByCircle by CircleService.messagesByCircle.collectAsState()

    val me = account.publicKeyHex?.trim()?.lowercase()
    val ownMeta = remember(ownJson) { ownJson?.let { ProfileMetadata.parse(it) } }
    val ownName = ownMeta?.shownName

    val circle = remember(circles, circleId) { circles.firstOrNull { it.circleId == circleId } }
    val circleName = circle?.let { CircleService.displayNameFor(it, profiles, ownName) }.orEmpty()

    DisposableEffect(circleId) {
        CircleService.setViewingCircle(circleId)
        onDispose { CircleService.setViewingCircle(null) }
    }
    LaunchedEffect(circleId, circle?.unreadCount) {
        if ((circle?.unreadCount ?: 0) > 0) {
            withContext(Dispatchers.IO) { CircleService.markRead(context, circleId) }
        }
    }

    var replyText by remember(postId) { mutableStateOf("") }
    var replyPhotos by remember(postId) { mutableStateOf<List<Uri>>(emptyList()) }
    var sending by remember(postId) { mutableStateOf(false) }
    var loadedPictures by remember { mutableStateOf(setOf<String>()) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(4)) { uris ->
        replyPhotos = (replyPhotos + uris).distinct().take(4)
    }

    val nowSeconds = System.currentTimeMillis() / 1000L
    val allMsgs = messagesByCircle[circleId].orEmpty()
    val parentMsg = remember(allMsgs, postId) { allMsgs.firstOrNull { it.id == postId } }
    val replyMsgs = remember(allMsgs, postId) {
        allMsgs.filter { it.replyToId == postId }.sortedBy { it.createdAt }
    }

    val parentUi = remember(parentMsg, replyMsgs.size, profiles, me, ownMeta, autoLoadPictures, loadedPictures) {
        val m = parentMsg ?: return@remember null
        val media = NoteMediaExtractor.extract(m.content)
        CirclePostUi(
            id = m.id,
            pubkey = m.senderPubkey,
            name = displayNameForPubkey(m.senderPubkey, profiles, me, ownMeta),
            time = FeedFormat.age(nowSeconds, m.createdAt.toLong()),
            text = media.text,
            avatarUrl = avatarUrlForPubkey(m.senderPubkey, profiles, me, ownMeta),
            pictures = media.pictures.map { it.url },
            picturesHidden = !autoLoadPictures && m.id !in loadedPictures,
            replyCount = replyMsgs.size
        )
    }

    val parentTimestamp = remember(parentMsg?.createdAt) {
        val ts = parentMsg?.createdAt ?: return@remember ""
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ts * 1000L))
    }

    val repliesUi = remember(replyMsgs, profiles, me, ownMeta, autoLoadPictures, loadedPictures) {
        replyMsgs.map { r ->
            val media = NoteMediaExtractor.extract(r.content)
            CircleReplyUi(
                id = r.id,
                pubkey = r.senderPubkey,
                name = displayNameForPubkey(r.senderPubkey, profiles, me, ownMeta),
                time = FeedFormat.age(nowSeconds, r.createdAt.toLong()),
                text = media.text,
                avatarUrl = avatarUrlForPubkey(r.senderPubkey, profiles, me, ownMeta),
                pictures = media.pictures.map { it.url },
                picturesHidden = !autoLoadPictures && r.id !in loadedPictures
            )
        }
    }

    val photosOnlineOnly = context.getString(R.string.p5_circles_toast_photos_online_only)
    val textTooLong = context.getString(R.string.p5_circles_toast_text_too_long)
    val photoUploadFailed = context.getString(R.string.p5_photo_upload_failed)
    val sendFailed = context.getString(R.string.p5_circles_toast_send_failed)

    var deletingParent by remember(postId) { mutableStateOf(false) }

    Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        if (!(deletingParent && parentUi == null)) {
            CircleThreadScreen(
            state = CircleThreadUiState(
                circleName = circleName,
                ownPubkey = me.orEmpty(),
                parentPost = parentUi,
                parentTimestamp = parentTimestamp,
                replies = repliesUi,
                replyText = replyText,
                replyPhotos = replyPhotos.map { it.toString() },
                sending = sending
            ),
            on = CircleThreadActions(
                onBack = { ShellNavigator.handleBack { false } },
                onOpenAuthor = { pk -> openAuthor(pk, me) },
                onLoadPictures = { id -> loadedPictures = loadedPictures + id },
                onReplyTextChange = { next ->
                    val maxLen = CircleProtocol.maxCaptionChars(replyPhotos.size)
                    val (safe, warn) = FeedKeys.guardPublicInput(next, account.publicKeyHex)
                    if (warn != null) {
                        replyText = ""
                        ShellToast.show(warn)
                    } else if (safe.length <= maxLen || safe.length < replyText.length) {
                        replyText = safe
                    }
                },
                onAddPhoto = {
                    if (!online) {
                        ShellToast.show(photosOnlineOnly)
                    } else {
                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }
                },
                onRemovePhoto = { uriStr ->
                    replyPhotos = replyPhotos.filterNot { it.toString() == uriStr }
                },
                onSendReply = {
                    if (sending) return@CircleThreadActions
                    val textToSend = replyText
                    val photosToSend = replyPhotos
                    if (textToSend.isBlank() && photosToSend.isEmpty()) return@CircleThreadActions
                    if (photosToSend.isNotEmpty() && !online) {
                        ShellToast.show(photosOnlineOnly)
                        return@CircleThreadActions
                    }
                    if (textToSend.trim().length > CircleProtocol.maxCaptionChars(photosToSend.size)) {
                        ShellToast.show(textTooLong)
                        return@CircleThreadActions
                    }
                    sending = true
                    scope.launch {
                        val uploadedUrls = if (photosToSend.isNotEmpty()) {
                            uploadCirclePhotos(context, photosToSend)
                        } else {
                            emptyList()
                        }
                        if (uploadedUrls == null) {
                            sending = false
                            ShellToast.show(photoUploadFailed)
                            return@launch
                        }
                        val sent = withContext(Dispatchers.IO) {
                            CircleService.sendReply(context, circleId, postId, textToSend, uploadedUrls)
                        }
                        sending = false
                        if (sent != null) {
                            replyText = ""
                            replyPhotos = emptyList()
                        } else {
                            ShellToast.show(sendFailed)
                        }
                    }
                },
                onDeleteMessage = { msgId ->
                    val isParent = msgId.equals(postId, ignoreCase = true)
                    if (isParent) deletingParent = true
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            CircleService.deleteMessage(context, circleId, msgId)
                        }
                        if (ok) {
                            ShellToast.show(context.getString(R.string.p5_circles_toast_msg_deleted))
                            if (isParent) {
                                ShellNavigator.closeOverlay()
                            }
                        } else if (isParent) {
                            deletingParent = false
                        }
                    }
                }
            )
            )
        }
    }
}
