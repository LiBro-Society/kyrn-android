package com.bitchat.android.shell

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.bitchat.android.ui.kit.AppBottomSheet
import com.bitchat.android.R
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.feed.FeedPost
import com.bitchat.android.feed.FollowCounts
import com.bitchat.android.feed.FollowGraph
import com.bitchat.android.feed.NostrEntityLinks
import com.bitchat.android.feed.OwnProfile
import com.bitchat.android.feed.OwnProfileLoad
import com.bitchat.android.feed.ProfileData
import com.bitchat.android.feed.ProfileEdits
import com.bitchat.android.feed.ProfileMetadata
import com.bitchat.android.feed.ProfilePublisher
import com.bitchat.android.feed.media.BlossomUploader
import com.bitchat.android.feed.media.ExifStripper
import com.bitchat.android.feed.media.NoteMediaExtractor
import com.bitchat.android.feed.media.PictureSettings
import com.bitchat.android.feed.media.PostMediaCache
import com.bitchat.android.feed.media.PreparedImage
import com.bitchat.android.feed.media.UploadResult
import com.bitchat.android.feed.media.UserBlossomServers
import com.bitchat.android.feed.media.uploadWithAccountKey
import com.bitchat.android.feed.media.uploadWithThrowawayKey
import com.bitchat.android.feed.ui.PostMapping
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.KaspaPreferenceManager
import com.bitchat.android.kaspa.KaspaWalletRuntime
import com.bitchat.android.kaspa.PaymentRecord
import com.bitchat.android.ui.screens.post.PostUi
import com.bitchat.android.ui.screens.tip.TipKind
import com.bitchat.android.ui.screens.profile.EditProfileActions
import com.bitchat.android.ui.screens.profile.EditProfileScreen
import com.bitchat.android.ui.screens.profile.EditProfileUiState
import com.bitchat.android.ui.screens.profile.OwnProfileActions
import com.bitchat.android.ui.screens.profile.OwnProfileScreen
import com.bitchat.android.ui.screens.profile.OwnProfileUiState
import com.bitchat.android.ui.screens.profile.ProfileActions
import com.bitchat.android.ui.screens.profile.ProfileHeader
import com.bitchat.android.ui.screens.profile.ProfileScreen
import com.bitchat.android.ui.screens.profile.ProfileTab
import com.bitchat.android.ui.screens.profile.ProfileUiState
import com.bitchat.android.ui.screens.profile.SaveState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Pure rules for the three profile tabs. */
object ProfileLogic {
    /** Posts: your own notes (not replies). Replies: notes with an `e` tag. Media: notes with a picture or video. */
    fun itemsFor(tab: ProfileTab, posts: List<FeedPost>, hasMedia: (FeedPost) -> Boolean): List<FeedPost> {
        val sorted = posts.sortedByDescending { it.createdAt }
        return when (tab) {
            ProfileTab.Posts -> sorted.filter { !it.isReply }
            ProfileTab.Replies -> sorted.filter { it.isReply }
            ProfileTab.Media -> sorted.filter(hasMedia)
        }
    }

    /** Number under the name: the author's own notes that are not replies. */
    fun postCount(posts: List<FeedPost>): Int = posts.count { !it.isReply }
}

private fun bannerOf(p: ProfileData?): String? =
    try { PostMapping.httpsUrlOrNull(p?.raw?.get("banner")?.asString) } catch (_: Exception) { null }

private fun pictureOf(p: ProfileData?): String? =
    PostMapping.httpsUrlOrNull(p?.picture)

@Composable
private fun rememberAuthorPosts(pubkey: String?): List<FeedPost> {
    val context = LocalContext.current
    var posts by remember(pubkey) { mutableStateOf<List<FeedPost>>(emptyList()) }
    val feed by FeedNetwork.posts.collectAsState()
    val nearby by FeedNetwork.nearbyPosts.collectAsState()
    val deletedIds by FeedNetwork.deletedPostIds.collectAsState()
    LaunchedEffect(pubkey, feed.size, nearby.size, deletedIds) {
        if (pubkey != null) posts = withContext(Dispatchers.IO) { FeedNetwork.getPostsByAuthor(context, pubkey) }
    }
    LaunchedEffect(pubkey) {
        if (pubkey != null) posts = FeedNetwork.fetchAuthorPosts(context, pubkey)
    }
    return remember(posts, deletedIds) {
        if (deletedIds.isEmpty()) posts
        else posts.filterNot { it.id.trim().lowercase() in deletedIds }
    }
}

private fun postsToUi(
    items: List<FeedPost>,
    profiles: Map<String, ProfileData>,
    quotedPosts: Map<String, FeedPost>,
    stats: Map<String, FeedDatabase.PostStats>,
    me: String?,
    db: FeedDatabase,
    hidePictures: Boolean,
    loaded: Set<String>,
    pendingTipPostIds: Set<String> = emptySet(),
    payments: List<PaymentRecord> = emptyList(),
    defaultTipSompi: Long = 0L,
    quoteIdsByPostId: Map<String, String> = emptyMap()
): List<PostUi> {
    val now = System.currentTimeMillis() / 1000
    return items.take(40).map { p ->
        val isOwn = me != null && p.pubkey.equals(me, ignoreCase = true)
        val quoteId = quoteIdsByPostId[p.id] ?: NostrEntityLinks.quotedEventId(p)
        PostMapping.toUi(
            post = p,
            profile = profiles[p.pubkey.lowercase()] ?: profiles[p.pubkey],
            stats = stats[p.id] ?: FeedDatabase.PostStats(),
            me = me,
            nowSeconds = now,
            imeta = PostMediaCache.imeta(db, p.id),
            picturesHiddenByUser = hidePictures && p.id !in loaded,
            pending = null,
            tipStateOverride = TipHostLogic.tipStateForPost(isOwn, p.id, pendingTipPostIds, payments),
            tipAmountLabel = TipHostLogic.tipAmountLabelForPost(p.id, payments, defaultTipSompi),
            quotedPosts = quotedPosts,
            profiles = profiles,
            quotedEventId = quoteId,
            quotedImeta = quoteId?.let { PostMediaCache.imeta(db, it) }.orEmpty()
        )
    }
}

/** Someone else's profile, live. */
@Composable
fun ProfileHost(pubkey: String) {
    val key = pubkey.trim().lowercase()
    val context = LocalContext.current
    val account by FeedAccount.state.collectAsState()
    val follows by FeedNetwork.follows.collectAsState()
    val followSyncing by FeedNetwork.followSyncing.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val quotedPosts by FeedNetwork.quotedPosts.collectAsState()
    val statsMap by FeedNetwork.stats.collectAsState()
    val autoLoad by PictureSettings.autoLoad.collectAsState()
    val me = account.publicKeyHex?.lowercase()
    val db = remember(context) { FeedDatabase.getInstance(context) }

    var tab by remember(key) { mutableStateOf(ProfileTab.Posts) }
    var loadedPictures by remember(key) { mutableStateOf(setOf<String>()) }
    var fetched by remember(key) { mutableStateOf<ProfileData?>(null) }
    var followingCount by remember(key) { mutableStateOf(0) }
    var followers by remember(key) { mutableStateOf(com.bitchat.android.feed.FollowerCount(0, false)) }
    var followListMode by remember(key) { mutableStateOf<FollowListKind?>(null) }
    val walletEngine = remember(context) { KaspaWalletRuntime.engine(context) }
    val walletState by walletEngine.state.collectAsState()
    val defaultTipSompi by KaspaPreferenceManager.defaultAmountFlow.collectAsState()

    val posts = rememberAuthorPosts(key)
    LaunchedEffect(key) {
        FeedNetwork.queueProfile(key)
        val f = FeedNetwork.fetchLatestProfile(context, key)
        f.event?.let { fetched = ProfileMetadata.parse(it.content) }
    }
    LaunchedEffect(key) {
        FollowGraph.load(context, listOf(key))[key]?.let { followingCount = it.size }
        FollowCounts.fetchFollowers(context, key)?.let { followers = it }
    }

    val profile = fetched ?: profiles[key]
    val name = profile?.shownName ?: FeedKeys.shortNpub(key)
    val kaspa = profile?.kaspaAddress?.takeIf { KaspaAddress.isValid(it) }
    val nearby = remember(key) { NearbyBinding.isNearbyNow(key) }
    val shown = remember(tab, posts, db) {
        ProfileLogic.itemsFor(tab, posts) { p ->
            NoteMediaExtractor.extract(p.text, PostMediaCache.imeta(db, p.id)).hasMedia
        }
    }
    var quoteIdsByPostId by remember(key) { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(shown) {
        val visible = shown.take(40)
        val resolvedQuotes = withContext(Dispatchers.IO) {
            buildMap {
                for (post in visible) {
                    val qid = NostrEntityLinks.quotedEventId(post, db)
                    if (qid != null) put(post.id, qid)
                }
            }
        }
        quoteIdsByPostId = resolvedQuotes
        val quoteIds = resolvedQuotes.values.distinct()
        if (quoteIds.isNotEmpty()) FeedNetwork.queueQuotedPosts(context, quoteIds)
        val mentioned = visible.flatMap { NostrEntityLinks.extractMentionedPubkeys(it.text) }.distinct()
        if (mentioned.isNotEmpty()) FeedNetwork.queueProfiles(mentioned)
    }
    val postActions = rememberPostActions(
        lookup = { id -> posts.firstOrNull { it.id == id } },
        profiles = profiles,
        me = me,
        onLoadPicture = { loadedPictures = loadedPictures + it }
    )

    val uiItems = remember(
        shown, profiles, quotedPosts, statsMap, me, db, autoLoad, loadedPictures,
        postActions.pendingTipPostIds, walletState.payments, defaultTipSompi, quoteIdsByPostId
    ) {
        postsToUi(
            shown, profiles, quotedPosts, statsMap, me, db, !autoLoad, loadedPictures,
            postActions.pendingTipPostIds, walletState.payments, defaultTipSompi,
            quoteIdsByPostId = quoteIdsByPostId
        )
    }

    Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        ProfileScreen(
            state = ProfileUiState(
                header = ProfileHeader(
                    pubkey = key,
                    name = name,
                    handle = PostMapping.handleFor(profile, key),
                    bio = profile?.about?.take(500).orEmpty(),
                    avatarUrl = pictureOf(profile),
                    bannerUrl = bannerOf(profile),
                    postCount = ProfileLogic.postCount(posts),
                    following = followingCount,
                    followers = followers.count,
                    followersCapped = followers.capped,
                    nearbyNow = nearby
                ),
                isFollowing = follows.any { it.equals(key, ignoreCase = true) },
                tab = tab,
                items = uiItems
            ),
            on = ProfileActions(
                onBack = { ShellNavigator.handleBack { false } },
                onMessage = { ShellNavigator.onStartNostrDm?.invoke(key) },
                onTip = {
                    if (kaspa != null) {
                        ShellTipSheet.open(
                            TipSheetRequest(
                                kind = TipKind.TIP,
                                recipientPubkey = key,
                                recipientName = name,
                                avatarUrl = pictureOf(profile),
                                kaspaAddress = kaspa,
                                postId = null,
                                initialAmountSompi = defaultTipSompi.takeIf { it > 0L }
                            )
                        )
                    }
                },
                onToggleFollow = { if (!followSyncing) FeedNetwork.toggleFollow(context, key) },
                onTab = { tab = it },
                onPostAction = postActions.dispatch,
                onOpenFollowing = { followListMode = FollowListKind.FOLLOWING },
                onOpenFollowers = { followListMode = FollowListKind.FOLLOWERS }
            )
        )
        followListMode?.let { kind ->
            FollowListSheet(
                pubkey = key,
                isOwnAccount = false,
                kind = kind,
                me = me,
                onDismiss = { followListMode = null }
            )
        }
    }
}

/** Your own profile, live. */
@Composable
fun OwnProfileHost() {
    val context = LocalContext.current
    val account by FeedAccount.state.collectAsState()
    val ownJson by FeedAccount.ownProfileJson.collectAsState()
    val follows by FeedNetwork.follows.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val quotedPosts by FeedNetwork.quotedPosts.collectAsState()
    val statsMap by FeedNetwork.stats.collectAsState()
    val autoLoad by PictureSettings.autoLoad.collectAsState()
    val walletEngine = remember(context) { KaspaWalletRuntime.engine(context) }
    val walletState by walletEngine.state.collectAsState()
    val db = remember(context) { FeedDatabase.getInstance(context) }
    val me = account.publicKeyHex?.lowercase() ?: return

    var tab by remember { mutableStateOf(ProfileTab.Posts) }
    var loadedPictures by remember { mutableStateOf(setOf<String>()) }
    var load by remember { mutableStateOf<OwnProfileLoad?>(null) }
    var followers by remember { mutableStateOf(com.bitchat.android.feed.FollowerCount(0, false)) }
    var followListMode by remember(me) { mutableStateOf<FollowListKind?>(null) }
    val copied = context.getString(R.string.p5_toast_public_key_copied)

    LaunchedEffect(me) { load = OwnProfile.load(context, me, account.createdHere) }
    LaunchedEffect(me) { FollowCounts.fetchFollowers(context, me)?.let { followers = it } }

    val posts = rememberAuthorPosts(me)
    val profile = load?.profile ?: ownJson?.let { ProfileMetadata.parse(it) }
    val inAppAddr = walletState.address
    val profileKaspa = profile?.kaspaAddress?.takeIf { KaspaAddress.isValid(it) }
    val tipsToInApp = inAppAddr != null && profileKaspa != null && profileKaspa.equals(inAppAddr, ignoreCase = true)
    val shown = remember(tab, posts, db) {
        ProfileLogic.itemsFor(tab, posts) { p ->
            NoteMediaExtractor.extract(p.text, PostMediaCache.imeta(db, p.id)).hasMedia
        }
    }
    var ownQuoteIdsByPostId by remember(me) { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(shown) {
        val visible = shown.take(40)
        val resolvedQuotes = withContext(Dispatchers.IO) {
            buildMap {
                for (post in visible) {
                    val qid = NostrEntityLinks.quotedEventId(post, db)
                    if (qid != null) put(post.id, qid)
                }
            }
        }
        ownQuoteIdsByPostId = resolvedQuotes
        val quoteIds = resolvedQuotes.values.distinct()
        if (quoteIds.isNotEmpty()) FeedNetwork.queueQuotedPosts(context, quoteIds)
        val mentioned = visible.flatMap { NostrEntityLinks.extractMentionedPubkeys(it.text) }.distinct()
        if (mentioned.isNotEmpty()) FeedNetwork.queueProfiles(mentioned)
    }
    val postActions = rememberPostActions(
        lookup = { id -> posts.firstOrNull { it.id == id } },
        profiles = profiles,
        me = me,
        onLoadPicture = { loadedPictures = loadedPictures + it }
    )

    val ownUiItems = remember(
        shown, profiles, quotedPosts, statsMap, me, db, autoLoad, loadedPictures, ownQuoteIdsByPostId
    ) {
        postsToUi(
            shown, profiles, quotedPosts, statsMap, me, db, !autoLoad, loadedPictures,
            quoteIdsByPostId = ownQuoteIdsByPostId
        )
    }

    Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        OwnProfileScreen(
            state = OwnProfileUiState(
                header = ProfileHeader(
                    pubkey = me,
                    name = profile?.shownName ?: FeedKeys.shortNpub(me),
                    handle = PostMapping.handleFor(profile, me),
                    bio = profile?.about?.take(500).orEmpty(),
                    avatarUrl = pictureOf(profile),
                    bannerUrl = bannerOf(profile),
                    postCount = ProfileLogic.postCount(posts),
                    following = follows.size,
                    followers = followers.count,
                    followersCapped = followers.capped
                ),
                npub = FeedKeys.shortNpub(me),
                tab = tab,
                items = ownUiItems,
                tipsGoToInAppWallet = tipsToInApp
            ),
            on = OwnProfileActions(
                onBack = { ShellNavigator.handleBack { false } },
                onEditProfile = { ShellNavigator.open(Overlay.EDIT_PROFILE) },
                onCopyNpub = {
                    copyText(context, "npub", FeedKeys.npubOf(me))
                    ShellToast.show(copied)
                },
                onTab = { tab = it },
                onPostAction = postActions.dispatch,
                onOpenFollowing = { followListMode = FollowListKind.FOLLOWING },
                onOpenFollowers = { followListMode = FollowListKind.FOLLOWERS }
            )
        )
        followListMode?.let { kind ->
            FollowListSheet(
                pubkey = me,
                isOwnAccount = true,
                kind = kind,
                me = me,
                onDismiss = { followListMode = null }
            )
        }
    }
}

/**
 * Edit profile, live. Saving goes through the existing safe publish: the newest profile is fetched first and
 * nothing is saved over a profile that could not be read. A key with no profile on the servers needs a second
 * tap on Save to publish a new one.
 */
@Composable
fun EditProfileHost() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val account by FeedAccount.state.collectAsState()
    val ownProfileJson by FeedAccount.ownProfileJson.collectAsState()
    val walletEngine = remember(context) { KaspaWalletRuntime.engine(context) }
    val walletState by walletEngine.state.collectAsState()
    val online = rememberIsOnline()
    var load by remember { mutableStateOf<OwnProfileLoad?>(null) }
    var attempt by remember { mutableStateOf(0) }
    var name by remember { mutableStateOf("") }
    var about by remember { mutableStateOf("") }
    var picture by remember { mutableStateOf("") }
    var filled by remember { mutableStateOf(false) }
    var save by remember { mutableStateOf(SaveState.Idle) }
    var acceptNew by remember { mutableStateOf(false) }
    var updatingWalletAddress by remember { mutableStateOf(false) }
    val pub = account.publicKeyHex ?: return

    var fallbackWalletAddr by remember(pub) { mutableStateOf<String?>(null) }
    LaunchedEffect(pub, walletState.address) {
        if (walletState.address == null) {
            fallbackWalletAddr = withContext(Dispatchers.IO) { FeedAccount.walletAddress(context) }
        } else {
            fallbackWalletAddr = null
        }
    }
    val inAppAddr = walletState.address ?: fallbackWalletAddr

    LaunchedEffect(pub, attempt) {
        load = null
        val r = OwnProfile.load(context, pub, account.createdHere)
        if (!filled) r.profile?.let {
            name = it.name ?: it.displayName ?: ""
            about = it.about ?: ""
            picture = it.picture ?: ""
            filled = true
        }
        load = r
    }

    val ownAt = remember(ownProfileJson) { FeedAccount.ownProfileCreatedAt(context) }
    val effectiveProfile = remember(load, ownProfileJson, ownAt) {
        if (load?.status == OwnProfileLoad.Status.FAILED) {
            null
        } else {
            val fromOwnJson = ownProfileJson?.let { ProfileMetadata.parse(it) }
            val fromLoad = load?.profile
            if (fromOwnJson != null && (fromLoad == null || ownAt >= (load?.createdAt ?: 0))) {
                fromOwnJson
            } else {
                fromLoad
            }
        }
    }
    val profileWalletStatus = remember(inAppAddr, effectiveProfile, load, account.walletUnreadable) {
        if (account.walletUnreadable || load == null || load?.status == OwnProfileLoad.Status.FAILED) {
            ProfileWalletStatus.LoadingOrUnavailable
        } else {
            WalletHostLogic.profileWalletStatus(
                inAppAddress = inAppAddr,
                profileKaspaAddress = effectiveProfile?.kaspaAddress,
                profileLoaded = load?.status == OwnProfileLoad.Status.READY
            )
        }
    }
    val showWalletRow = profileWalletStatus !is ProfileWalletStatus.LoadingOrUnavailable
    val syncedWalletDisplay = (profileWalletStatus as? ProfileWalletStatus.Synced)?.let {
        KaspaAddress.shortDisplay(it.address)
    }
    val mismatchedWalletDisplay = (profileWalletStatus as? ProfileWalletStatus.DifferentWallet)?.let {
        KaspaAddress.shortDisplay(it.profileAddress)
    }

    val offlineToast = context.getString(R.string.p5_toast_photos_offline_profile)
    val savedToast = context.getString(R.string.p5_toast_profile_saved)
    val walletUpdatedToast = context.getString(R.string.p5_wallet_profile_updated)
    val walletPendingToast = context.getString(R.string.p5_wallet_profile_saved_pending)
    val walletUnavailableToast = context.getString(R.string.p5_wallet_address_unavailable)
    val notFoundToast = context.getString(R.string.p5_toast_profile_not_found)
    val photoFailed = context.getString(R.string.p5_toast_photo_failed)

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri != null) scope.launch {
            val url = uploadProfilePhoto(context, uri, pub)
            if (url != null) picture = url else ShellToast.show(photoFailed)
        }
    }

    Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        EditProfileScreen(
            state = EditProfileUiState(
                avatarPubkey = pub,
                avatarName = name,
                avatarUrl = PostMapping.httpsUrlOrNull(picture),
                bannerUrl = bannerOf(load?.profile),
                name = name,
                about = about,
                walletAddress = syncedWalletDisplay,
                mismatchedProfileAddress = mismatchedWalletDisplay,
                showWalletRow = showWalletRow,
                updatingWalletAddress = updatingWalletAddress,
                loading = load == null,
                save = if (updatingWalletAddress) SaveState.Saving else save
            ),
            on = EditProfileActions(
                onCancel = { ShellNavigator.handleBack { false } },
                onNameChange = {
                    val (safe, warn) = FeedKeys.guardPublicInput(it, pub)
                    if (warn != null) { name = ""; ShellToast.show(warn) } else if (safe.length <= 50) name = safe
                },
                onAboutChange = {
                    val (safe, warn) = FeedKeys.guardPublicInput(it, pub)
                    if (warn != null) { about = ""; ShellToast.show(warn) } else if (safe.length <= 300) about = safe
                },
                onChangePhoto = {
                    if (!online) ShellToast.show(offlineToast)
                    else picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                onUseWalletAddress = {
                    if (!updatingWalletAddress && save != SaveState.Saving && load?.status == OwnProfileLoad.Status.READY) {
                        updatingWalletAddress = true
                        scope.launch {
                            try {
                                val addr = inAppAddr ?: withContext(Dispatchers.IO) { FeedAccount.walletAddress(context) }
                                if (addr == null) {
                                    ShellToast.show(walletUnavailableToast)
                                } else {
                                    when (val r = ProfilePublisher.publishKaspaAddress(context, addr)) {
                                        is ProfilePublisher.KaspaPublishResult.Added -> {
                                            attempt++
                                            ShellToast.show(if (r.confirmed) walletUpdatedToast else walletPendingToast)
                                        }
                                        is ProfilePublisher.KaspaPublishResult.LoadFailed -> {
                                            ShellToast.show(r.message)
                                            attempt++
                                        }
                                        is ProfilePublisher.KaspaPublishResult.Failed -> ShellToast.show(r.message)
                                        else -> {}
                                    }
                                }
                            } finally {
                                updatingWalletAddress = false
                            }
                        }
                    }
                },
                onSave = {
                    val l = load
                    if (l != null && save != SaveState.Saving && !updatingWalletAddress) {
                        when {
                            l.status == OwnProfileLoad.Status.FAILED -> {
                                ShellToast.show(l.note ?: "")
                                attempt++
                            }
                            l.status == OwnProfileLoad.Status.NOT_FOUND && !acceptNew -> {
                                acceptNew = true
                                ShellToast.show(notFoundToast)
                            }
                            else -> {
                                save = SaveState.Saving
                                scope.launch {
                                    val r = ProfilePublisher.publish(
                                        context = context,
                                        base = l.profile?.raw,
                                        baseCreatedAt = l.createdAt,
                                        edits = ProfileEdits(name, about, picture),
                                        expectedPubkeyHex = pub
                                    )
                                    if (r is ProfilePublisher.Result.Sent) {
                                        save = SaveState.Idle
                                        ShellToast.show(savedToast)
                                        ShellNavigator.handleBack { false }
                                    } else {
                                        save = SaveState.Failed
                                        ShellToast.show((r as? ProfilePublisher.Result.Failed)?.reason ?: "")
                                    }
                                }
                            }
                        }
                    }
                }
            )
        )
    }
}

/** Reads up to [ComposeLogic.MAX_PHOTO_INPUT_BYTES] from [uri] and strips EXIF/GPS metadata. */
private fun preparePhotoForUpload(context: android.content.Context, uri: Uri): PreparedImage? {
    // Bounded stream read so oversized files cannot OOM.
    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > ComposeLogic.MAX_PHOTO_INPUT_BYTES) return null
            out.write(buf, 0, n)
        }
        out.toByteArray()
    } ?: return null
    return ExifStripper.prepare(bytes)
}

/** Strips EXIF, uploads to Blossom right away (online only) and returns the public address, or null. */
internal suspend fun uploadProfilePhoto(context: android.content.Context, uri: Uri, pub: String): String? =
    withContext(Dispatchers.IO) {
        try {
            val image = preparePhotoForUpload(context, uri) ?: return@withContext null
            val priv = FeedAccount.privateKeyHex(context) ?: return@withContext null
            if (UserBlossomServers.cached().isEmpty()) UserBlossomServers.refresh(context, pub)
            val result = uploadWithAccountKey(
                image = image,
                userServers = UserBlossomServers.cached(),
                pubkey = pub,
                privateKey = priv
            ) { img, servers, signingPub, signingPriv ->
                BlossomUploader.upload(context, img, servers, signingPub, signingPriv)
            }
            (result as? UploadResult.Ok)?.url
        } catch (_: Exception) {
            null
        }
    }

/**
 * Strips EXIF and uploads a chat photo to Blossom using a fresh throwaway keypair per upload.
 * Tries the user's kind 10063 servers first, falling back to default servers if rejected.
 */
internal suspend fun uploadChatPhoto(context: android.content.Context, uri: Uri): String? =
    withContext(Dispatchers.IO) {
        try {
            val image = preparePhotoForUpload(context, uri) ?: return@withContext null
            val ownPub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
            if (UserBlossomServers.cached().isEmpty() && !ownPub.isNullOrEmpty()) {
                runCatching { UserBlossomServers.refresh(context, ownPub) }
            }
            val result = uploadWithThrowawayKey(
                image = image,
                userServers = UserBlossomServers.cached()
            ) { img, servers, signingPub, signingPriv ->
                BlossomUploader.upload(context, img, servers, signingPub, signingPriv)
            }
            (result as? UploadResult.Ok)?.url
        } catch (_: Exception) {
            null
        }
    }

/** Is this account a verified nearby peer right now (the account key is bound to a connected phone)? */
object NearbyBinding {
    fun isNearbyNow(pubkey: String): Boolean = try {
        com.bitchat.android.gateway.GatewayService.shared.verifiedNearbyAccountPeers()
            .any { it.nostrPubkeyHex.equals(pubkey, ignoreCase = true) }
    } catch (_: Exception) {
        false
    }
}

internal enum class FollowListKind { FOLLOWING, FOLLOWERS }

@Composable
internal fun FollowListSheet(
    pubkey: String,
    isOwnAccount: Boolean,
    kind: FollowListKind,
    me: String?,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val c = AppTheme.colors
    val profiles by FeedNetwork.profiles.collectAsState()
    val ownFollows by FeedNetwork.follows.collectAsState()
    var loading by remember(pubkey, kind) { mutableStateOf(false) }
    var loadError by remember(pubkey, kind) { mutableStateOf(false) }
    var attempt by remember(pubkey, kind) { mutableStateOf(0) }
    var keys by remember(pubkey, kind) { mutableStateOf<List<String>>(emptyList()) }

    LaunchedEffect(pubkey, kind, isOwnAccount, ownFollows, attempt) {
        if (kind == FollowListKind.FOLLOWING && isOwnAccount) {
            keys = ownFollows.toList()
            FeedNetwork.queueProfiles(keys)
            loading = false
            loadError = false
            return@LaunchedEffect
        }
        loading = true
        loadError = false
        val fetched: List<String>? = try {
            when (kind) {
                FollowListKind.FOLLOWING ->
                    com.bitchat.android.feed.FollowGraph.load(context, listOf(pubkey))[pubkey.lowercase()]?.toList()
                FollowListKind.FOLLOWERS ->
                    FollowCounts.fetchFollowerEvents(context, pubkey)?.let { (events, _) ->
                        FollowCounts.newFollowers(events, pubkey).map { it.first }
                    }
            }
        } catch (_: Exception) {
            null
        }
        loadError = fetched == null
        keys = fetched.orEmpty()
        if (keys.isNotEmpty()) FeedNetwork.queueProfiles(keys)
        loading = false
    }

    BackHandler(onBack = onDismiss)

    val title = stringResource(
        if (kind == FollowListKind.FOLLOWING) R.string.l1_following else R.string.l1_followers
    )
    val closeDesc = stringResource(R.string.p5_close)
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(c.scrim)
                .semantics { contentDescription = closeDesc }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Button,
                    onClick = onDismiss
                )
        )
        AppBottomSheet(onDismiss = onDismiss, scrollable = false) {
            androidx.compose.foundation.layout.Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
            androidx.compose.material3.Text(
                text = title,
                style = AppTheme.type.title3,
                color = c.text,
                modifier = Modifier.padding(bottom = 12.dp)
            )
            when {
                loading -> {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(
                            color = c.accent,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }
                loadError -> {
                    androidx.compose.foundation.layout.Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        androidx.compose.material3.Text(
                            text = stringResource(R.string.p5_follow_list_error),
                            style = AppTheme.type.body,
                            color = c.muted,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { attempt++ }) {
                            androidx.compose.material3.Text(
                                text = stringResource(R.string.retry),
                                color = c.accent
                            )
                        }
                    }
                }
                keys.isEmpty() -> {
                    androidx.compose.material3.Text(
                        text = stringResource(R.string.p5_no_people),
                        style = AppTheme.type.body,
                        color = c.muted,
                        modifier = Modifier.padding(vertical = 20.dp)
                    )
                }
                else -> {
                    androidx.compose.foundation.lazy.LazyColumn {
                        items(keys.size, key = { keys[it] }) { idx ->
                            val pk = keys[idx]
                            val p = profiles[pk]
                            val displayName = p?.shownName ?: FeedKeys.shortNpub(pk)
                            val handle = PostMapping.handleFor(p, pk, suppressDuplicateNpub = true)
                            androidx.compose.foundation.layout.Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onDismiss()
                                        openAuthor(pk, me)
                                    }
                                    .padding(vertical = 10.dp),
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                            ) {
                                com.bitchat.android.ui.kit.Avatar(
                                    pubkey = pk,
                                    name = displayName,
                                    size = 40.dp,
                                    picture = pictureOf(p)?.let { url ->
                                        { com.bitchat.android.ui.screens.common.RemoteImage(url, null, Modifier.fillMaxSize()) }
                                    }
                                )
                                androidx.compose.foundation.layout.Spacer(Modifier.width(12.dp))
                                androidx.compose.foundation.layout.Column {
                                    androidx.compose.material3.Text(
                                        text = displayName,
                                        style = AppTheme.type.smallSemi,
                                        color = c.text
                                    )
                                    if (handle.isNotBlank()) {
                                        androidx.compose.material3.Text(
                                            text = handle,
                                            style = AppTheme.type.caption,
                                            color = c.muted
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        }
    }
}
