package app.kyrn.shell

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
import app.kyrn.ui.kit.AppBottomSheet
import app.kyrn.R
import app.kyrn.base.BasePaymentRecord
import app.kyrn.base.BaseWalletRuntime
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedDatabase
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.FeedPost
import app.kyrn.feed.FollowCounts
import app.kyrn.feed.FollowGraph
import app.kyrn.feed.Nip05Verifier
import app.kyrn.feed.NostrEntityLinks
import app.kyrn.feed.OwnProfile
import app.kyrn.feed.OwnProfileLoad
import app.kyrn.feed.ProfileData
import app.kyrn.feed.ProfileEdits
import app.kyrn.feed.ProfileMetadata
import app.kyrn.feed.ProfilePublisher
import app.kyrn.feed.ProxySource
import app.kyrn.feed.media.BlossomUploader
import app.kyrn.feed.media.ExifStripper
import app.kyrn.feed.media.NoteMediaExtractor
import app.kyrn.feed.media.PictureSettings
import app.kyrn.feed.media.PostMediaCache
import app.kyrn.feed.media.PreparedImage
import app.kyrn.feed.media.UploadResult
import app.kyrn.feed.media.UserBlossomServers
import app.kyrn.feed.media.uploadWithAccountKey
import app.kyrn.feed.media.uploadWithThrowawayKey
import app.kyrn.feed.ui.PostMapping
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.KaspaPreferenceManager
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.kaspa.PaymentRecord
import app.kyrn.ui.screens.post.PostUi
import app.kyrn.ui.screens.tip.TipKind
import app.kyrn.ui.screens.profile.EditProfileActions
import app.kyrn.ui.screens.profile.EditProfileScreen
import app.kyrn.ui.screens.profile.EditProfileUiState
import app.kyrn.ui.screens.profile.OwnProfileActions
import app.kyrn.ui.screens.profile.OwnProfileScreen
import app.kyrn.ui.screens.profile.OwnProfileUiState
import app.kyrn.ui.screens.profile.ProfileActions
import app.kyrn.ui.screens.profile.ProfileHeader
import app.kyrn.ui.screens.profile.ProfileScreen
import app.kyrn.ui.screens.profile.ProfileTab
import app.kyrn.ui.screens.profile.ProfileUiState
import app.kyrn.ui.screens.profile.SaveState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.kyrn.feed.FollowerCount
import app.kyrn.gateway.GatewayService
import app.kyrn.ui.kit.Avatar
import app.kyrn.ui.screens.common.RemoteImage

object ProfileLogic {
    fun itemsFor(tab: ProfileTab, posts: List<FeedPost>, hasMedia: (FeedPost) -> Boolean): List<FeedPost> {
        val sorted = posts.sortedByDescending { it.sortTime }
        val own = sorted.filter { it.repostedByPubkey == null }
        return when (tab) {
            ProfileTab.Posts -> sorted.filter { !it.isReply }
            ProfileTab.Replies -> own.filter { it.isReply }
            ProfileTab.Media -> own.filter(hasMedia)
        }
    }

    fun postCount(posts: List<FeedPost>): Int = posts.count { !it.isReply && it.repostedByPubkey == null }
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
        if (pubkey != null) posts = withContext(Dispatchers.IO) { FeedNetwork.getProfilePosts(context, pubkey) }
    }
    LaunchedEffect(pubkey) {
        if (pubkey != null) posts = FeedNetwork.fetchAuthorPosts(context, pubkey, includeReposts = true)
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
    quoteIdsByPostId: Map<String, String> = emptyMap(),
    basePayments: List<BasePaymentRecord> = emptyList(),
    ownerName: String? = null
): List<PostUi> {
    val now = System.currentTimeMillis() / 1000
    return items.take(40).map { p ->
        val isOwn = me != null && p.pubkey.equals(me, ignoreCase = true)
        val quoteId = quoteIdsByPostId[p.id] ?: NostrEntityLinks.quotedEventId(p)
        val postStats = stats[p.id] ?: FeedDatabase.PostStats()
        PostMapping.toUi(
            post = p,
            profile = profiles[p.pubkey.lowercase()] ?: profiles[p.pubkey],
            stats = postStats,
            me = me,
            nowSeconds = now,
            imeta = PostMediaCache.imeta(db, p.id),
            picturesHiddenByUser = hidePictures && p.id !in loaded,
            pending = null,
            tipStateOverride = TipHostLogic.tipStateForPost(
                isOwn = isOwn,
                postId = p.id,
                pendingUndoPostIds = pendingTipPostIds,
                payments = payments,
                basePayments = basePayments,
                tippedByMe = postStats.tippedByMe
            ),
            tipAmountLabel = TipHostLogic.tipAmountLabelForPost(p.id, payments, defaultTipSompi),
            repostedByName = p.repostedByPubkey?.let { rp ->
                ownerName ?: profiles[rp.lowercase()]?.shownName ?: FeedKeys.shortNpub(rp)
            },
            quotedPosts = quotedPosts,
            profiles = profiles,
            quotedEventId = quoteId,
            quotedImeta = quoteId?.let { PostMediaCache.imeta(db, it) }.orEmpty()
        )
    }
}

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
    var followers by remember(key) { mutableStateOf(FollowerCount(0, false)) }
    var followListMode by remember(key) { mutableStateOf<FollowListKind?>(null) }
    val walletEngine = remember(context) { KaspaWalletRuntime.engine(context) }
    val walletState by walletEngine.state.collectAsState()
    val basePayments = rememberBasePayments()
    val defaultTipSompi by KaspaPreferenceManager.defaultAmountFlow.collectAsState()

    val posts = rememberAuthorPosts(key)
    LaunchedEffect(key) {
        FeedNetwork.queueProfile(key)
        val f = FeedNetwork.fetchLatestProfile(context, key)
        f.event?.let { fetched = ProfileMetadata.parse(it) }
    }
    LaunchedEffect(key) {
        FollowGraph.load(context, listOf(key))[key]?.let { followingCount = it.size }
        FollowCounts.fetchFollowers(context, key)?.let { followers = it }
    }

    val profile = fetched ?: profiles[key]
    val name = profile?.shownName ?: FeedKeys.shortNpub(key)
    var verifiedNip05 by remember(key, profile?.nip05) {
        mutableStateOf(Nip05Verifier.peekVerified(key, profile?.nip05))
    }
    LaunchedEffect(key, profile?.nip05) {
        verifiedNip05 = Nip05Verifier.verify(key, profile?.nip05)
    }
    val eligibleAssets = remember(profile) { TipAssetLogic.tipEligibility(profile) }
    val kaspa = remember(profile) { TipAssetLogic.eligibleKaspaAddress(profile) }
    val baseAddr = remember(profile) { TipAssetLogic.eligibleBaseAddress(profile) }
    val canTipProfile = !key.equals(me, ignoreCase = true) && TipAssetLogic.canTip(profile)
    val canMessageProfile = DmGating.canMessage(profile)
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
    val effectiveProfiles = remember(profiles, key, fetched) {
        val f = fetched
        if (f != null) profiles + (key to f) else profiles
    }
    val postActions = rememberPostActions(
        lookup = { id -> posts.firstOrNull { it.id == id } },
        profiles = effectiveProfiles,
        me = me,
        onLoadPicture = { loadedPictures = loadedPictures + it }
    )

    val uiItems = remember(
        shown, effectiveProfiles, quotedPosts, statsMap, me, db, autoLoad, loadedPictures,
        postActions.pendingTipPostIds, walletState.payments, basePayments, defaultTipSompi, quoteIdsByPostId, name
    ) {
        postsToUi(
            shown, effectiveProfiles, quotedPosts, statsMap, me, db, !autoLoad, loadedPictures,
            postActions.pendingTipPostIds, walletState.payments, defaultTipSompi,
            quoteIdsByPostId = quoteIdsByPostId,
            basePayments = basePayments,
            ownerName = name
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
                    nearbyNow = nearby,
                    sourceLabel = when (profile?.proxySource) {
                        ProxySource.BLUESKY -> stringResource(R.string.l1_source_bluesky)
                        ProxySource.MASTODON -> stringResource(R.string.l1_source_mastodon)
                        null -> null
                    },
                    verifiedNip05 = verifiedNip05
                ),
                isFollowing = follows.any { it.equals(key, ignoreCase = true) },
                canMessage = canMessageProfile,
                canTip = canTipProfile,
                tab = tab,
                items = uiItems
            ),
            on = ProfileActions(
                onBack = { ShellNavigator.handleBack { false } },
                onMessage = { if (canMessageProfile) ShellNavigator.onStartNostrDm?.invoke(key) },
                onTip = {
                    if (canTipProfile) {
                        ShellTipSheet.open(
                            TipSheetRequest(
                                kind = TipKind.TIP,
                                recipientPubkey = key,
                                recipientName = name,
                                avatarUrl = pictureOf(profile),
                                kaspaAddress = kaspa,
                                baseAddress = baseAddr,
                                eligibleAssets = eligibleAssets,
                                postId = null,
                                initialAmountSompi = defaultTipSompi.takeIf { it > 0L }
                            )
                        )
                    }
                },
                onToggleFollow = { if (!followSyncing) FeedNetwork.toggleFollowInBackground(context, key) },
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
    val basePayments = rememberBasePayments()
    val defaultTipSompi by KaspaPreferenceManager.defaultAmountFlow.collectAsState()
    val db = remember(context) { FeedDatabase.getInstance(context) }
    val me = account.publicKeyHex?.lowercase() ?: return

    var tab by remember { mutableStateOf(ProfileTab.Posts) }
    var loadedPictures by remember { mutableStateOf(setOf<String>()) }
    var load by remember { mutableStateOf<OwnProfileLoad?>(null) }
    var followers by remember { mutableStateOf(FollowerCount(0, false)) }
    var followListMode by remember(me) { mutableStateOf<FollowListKind?>(null) }
    val copied = context.getString(R.string.p5_toast_public_key_copied)

    LaunchedEffect(me) { load = OwnProfile.load(context, me, account.createdHere) }
    LaunchedEffect(me) { FollowCounts.fetchFollowers(context, me)?.let { followers = it } }

    var fallbackKasAddr by remember(me, walletState.address) { mutableStateOf<String?>(null) }
    LaunchedEffect(me, walletState.address) {
        fallbackKasAddr = if (walletState.address == null && account.hasAccount) {
            val appCtx = context.applicationContext
            withContext(Dispatchers.IO) { FeedAccount.walletAddress(appCtx) }
        } else {
            null
        }
    }
    var inAppBaseAddr by remember(me, account.walletUnreadable) { mutableStateOf<String?>(null) }
    LaunchedEffect(me, account.walletUnreadable) {
        inAppBaseAddr = if (!account.hasAccount || account.walletUnreadable) {
            null
        } else {
            val appCtx = context.applicationContext
            withContext(Dispatchers.IO) { BaseWalletRuntime.baseAddress(appCtx) }
        }
    }

    val posts = rememberAuthorPosts(me)
    val ownAt = remember(ownJson) { FeedAccount.ownProfileCreatedAt(context) }
    val profile = remember(load, ownJson, ownAt) {
        val fromOwnJson = ownJson?.let { ProfileMetadata.parse(it) }
        val fromLoad = load?.profile
        when {
            fromOwnJson != null && (fromLoad == null || ownAt >= (load?.createdAt ?: 0)) -> fromOwnJson
            fromLoad != null -> fromLoad
            else -> null
        }
    }
    var verifiedNip05 by remember(me, profile?.nip05) {
        mutableStateOf(Nip05Verifier.peekVerified(me, profile?.nip05))
    }
    LaunchedEffect(me, profile?.nip05) {
        verifiedNip05 = Nip05Verifier.verify(me, profile?.nip05)
    }
    val inAppAddr = walletState.address ?: fallbackKasAddr
    val tipsToInApp = WalletHostLogic.profilePaymentAddressesStatus(
        inAppKaspaAddress = inAppAddr,
        profileKaspaAddress = profile?.kaspaAddress,
        inAppBaseAddress = inAppBaseAddr,
        profileBaseAddress = profile?.baseAddress,
        profileLoaded = profile != null
    ) is ProfileWalletStatus.Synced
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
        shown, profiles, quotedPosts, statsMap, me, db, autoLoad, loadedPictures,
        postActions.pendingTipPostIds, walletState.payments, basePayments, defaultTipSompi, ownQuoteIdsByPostId, profile
    ) {
        postsToUi(
            shown, profiles, quotedPosts, statsMap, me, db, !autoLoad, loadedPictures,
            postActions.pendingTipPostIds, walletState.payments, defaultTipSompi,
            quoteIdsByPostId = ownQuoteIdsByPostId,
            basePayments = basePayments,
            ownerName = profile?.shownName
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
                    followersCapped = followers.capped,
                    verifiedNip05 = verifiedNip05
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
    var nip05 by remember { mutableStateOf("") }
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
    var inAppBaseAddr by remember(pub, account.walletUnreadable) { mutableStateOf<String?>(null) }
    LaunchedEffect(pub, account.walletUnreadable) {
        inAppBaseAddr = if (account.walletUnreadable) {
            null
        } else {
            withContext(Dispatchers.IO) { BaseWalletRuntime.baseAddress(context.applicationContext) }
        }
    }

    LaunchedEffect(pub, attempt) {
        load = null
        val r = OwnProfile.load(context, pub, account.createdHere)
        if (!filled) r.profile?.let {
            name = it.name ?: it.displayName ?: ""
            about = it.about ?: ""
            picture = it.picture ?: ""
            nip05 = it.nip05 ?: ""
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
    val profileWalletStatus = remember(inAppAddr, inAppBaseAddr, effectiveProfile, load, account.walletUnreadable) {
        if (account.walletUnreadable || load == null || load?.status == OwnProfileLoad.Status.FAILED) {
            ProfileWalletStatus.LoadingOrUnavailable
        } else {
            WalletHostLogic.profilePaymentAddressesStatus(
                inAppKaspaAddress = inAppAddr,
                profileKaspaAddress = effectiveProfile?.kaspaAddress,
                inAppBaseAddress = inAppBaseAddr,
                profileBaseAddress = effectiveProfile?.baseAddress,
                profileLoaded = load?.status == OwnProfileLoad.Status.READY
            )
        }
    }
    val showWalletRow = profileWalletStatus !is ProfileWalletStatus.LoadingOrUnavailable
    val syncedCoinsLabel = stringResource(R.string.p5_edit_profile_wallet_coins)
    val syncedWalletDisplay = (profileWalletStatus as? ProfileWalletStatus.Synced)?.let {
        val basePart = inAppBaseAddr?.takeIf { b -> b.isNotBlank() }?.let { b ->
            BaseWalletUiLogic.shortEip55Address(b)
        }
        val kasPart = KaspaAddress.shortDisplay(it.address)
        if (basePart != null) {
            "$syncedCoinsLabel\n$kasPart · $basePart"
        } else {
            "$syncedCoinsLabel\n$kasPart"
        }
    }
    val mismatchedWalletDisplay = (profileWalletStatus as? ProfileWalletStatus.DifferentWallet)?.let {
        WalletHostLogic.formatProfileAddress(it.profileAddress)
    }

    val offlineToast = context.getString(R.string.p5_toast_photos_offline_profile)
    val savedToast = context.getString(R.string.p5_toast_profile_saved)
    val walletUpdatedToast = context.getString(R.string.p5_wallet_profile_updated)
    val walletPendingToast = context.getString(R.string.p5_wallet_profile_saved_pending)
    val walletUnavailableToast = context.getString(R.string.p5_wallet_address_unavailable)
    val notFoundToast = context.getString(R.string.p5_toast_profile_not_found)
    val photoFailed = context.getString(R.string.p5_toast_photo_failed)
    val invalidNip05Toast = context.getString(R.string.l1_nip05_invalid)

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
                nip05 = nip05,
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
                onNip05Change = {
                    val singleLine = it.replace("\r", "").replace("\n", "")
                    val (safe, warn) = FeedKeys.guardPublicInput(singleLine, pub)
                    if (warn != null) { nip05 = ""; ShellToast.show(warn) } else if (safe.length <= 120) nip05 = safe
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
                                        is ProfilePublisher.KaspaPublishResult.InvalidAddress -> ShellToast.show(walletUnavailableToast)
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
                                val trimmedNip05 = nip05.trim()
                                if (trimmedNip05.isNotEmpty() && Nip05Verifier.parse(trimmedNip05) == null) {
                                    ShellToast.show(invalidNip05Toast)
                                } else {
                                    save = SaveState.Saving
                                    scope.launch {
                                        val r = ProfilePublisher.publish(
                                            context = context,
                                            base = l.profile?.raw,
                                            baseCreatedAt = l.createdAt,
                                            edits = ProfileEdits(name, about, picture, nip05 = trimmedNip05),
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
                }
            )
        )
    }
}

private fun preparePhotoForUpload(context: android.content.Context, uri: Uri): PreparedImage? {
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

object NearbyBinding {
    fun isNearbyNow(pubkey: String): Boolean = try {
        GatewayService.shared.verifiedNearbyAccountPeers()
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
                    FollowGraph.load(context, listOf(pubkey))[pubkey.lowercase()]?.toList()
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
                                Avatar(
                                    pubkey = pk,
                                    name = displayName,
                                    size = 40.dp,
                                    picture = pictureOf(p)?.let { url ->
                                        { RemoteImage(url, null, Modifier.fillMaxSize()) }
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
