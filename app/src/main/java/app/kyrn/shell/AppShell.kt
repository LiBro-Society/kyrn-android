package app.kyrn.shell

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import app.kyrn.ui.kit.ToastHost
import app.kyrn.R
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Mail
import androidx.compose.material.icons.filled.NearMe
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedDatabase
import app.kyrn.feed.FeedFormat
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.FeedPost
import app.kyrn.feed.ProfileMetadata
import app.kyrn.nostr.AccountAliasRegistry
import app.kyrn.nostr.NostrKind
import app.kyrn.AppCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.kyrn.base.BaseWalletRuntime
import app.kyrn.circles.CircleService
import app.kyrn.feed.ConnectionAdvisor
import app.kyrn.feed.CrashReporter
import app.kyrn.feed.FollowCounts
import app.kyrn.feed.FollowerCount
import app.kyrn.feed.media.LocalIsOnline
import app.kyrn.feed.media.PhotoPostQueue
import app.kyrn.feed.media.PictureSettings
import app.kyrn.feed.media.ProvideRemoteImages
import app.kyrn.feed.ui.PostMapping
import app.kyrn.gateway.GatewayPreferences
import app.kyrn.gateway.GatewayService
import app.kyrn.kaspa.CheckingWalletDialog
import app.kyrn.kaspa.KaspaWalletGuard
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.kaspa.WalletBalanceWarningDialog
import app.kyrn.net.RouteController
import app.kyrn.net.RouteMode
import app.kyrn.services.ChatStateHub
import app.kyrn.services.RequestGate
import app.kyrn.ui.screens.common.UpdateBanner
import app.kyrn.ui.screens.home.FeedTab
import app.kyrn.update.UpdateCheck
import app.kyrn.update.UpdateRuntime

@Composable
fun AppShell(chatViewModel: AppCoordinator, meshReady: Boolean) {
    ShellTheme {
        ProvideOnlineState {
            ProvideRemoteImages {
                ShellContent(chatViewModel, meshReady)
            }
        }
    }
}

@Composable
private fun ProvideOnlineState(content: @Composable () -> Unit) {
    val online = rememberIsOnline()
    androidx.compose.runtime.CompositionLocalProvider(
        LocalIsOnline provides online,
        content = content
    )
}

@Composable
private fun ShellContent(chatViewModel: AppCoordinator, meshReady: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tab = ShellNavigator.tab
    val overlay = ShellNavigator.overlay

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            CrashReporter.loadPendingReport(context)
            FeedAccount.ensureInit(context)
            CircleService.attach(context)
        }
        FeedNetwork.attach(context)
        GatewayService.shared.attach(context)
        GatewayPreferences.setEnabled(context, true)
        KaspaWalletRuntime.attachLifecycle(context)
    }
    LaunchedEffect(Unit) {
        PictureSettings.init(context)
        PhotoPostQueue.load(context)
        UpdateRuntime.load(context)
    }
    DisposableEffect(chatViewModel) {
        ShellNavigator.onStartNostrDm = { pubkeyHex ->
            val norm = pubkeyHex.trim().lowercase()
            val alias = "nostr_${norm.take(16)}"
            AccountAliasRegistry.put(alias, norm)
            ShellNavigator.openChat(alias)
        }
        onDispose {
            ShellNavigator.onStartNostrDm = null
        }
    }

    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val privateChatSheetPeer by chatViewModel.privateChatSheetPeer.collectAsState()
    LaunchedEffect(privateChatSheetPeer) {
        val peer = privateChatSheetPeer
        if (peer != null) {
            ShellNavigator.openChat(peer)
            chatViewModel.hidePrivateChatSheet()
        }
    }
    LaunchedEffect(Unit) {
        val application = context.applicationContext as? android.app.Application
        if (application != null) {
            app.kyrn.nostr.OnlineDmService.hydrateAndArmRequestGate(application, fromUi = true)
        } else {
            InboxPrefs.load(context)
            ChatPaymentStore.load(context)
            BaseChatPaymentStore.load(context)
            RequestGate.setLiveAllowPredicate { ids ->
                if (RequestGate.isExplicitlyAllowed(ids)) return@setLiveAllowPredicate true
                val follows = FeedNetwork.follows.value
                val accepted = InboxPrefs.accepted.value
                val ownPub = FeedAccount.state.value.publicKeyHex.orEmpty()
                ids.any { id ->
                    follows.any { it.equals(id, ignoreCase = true) } ||
                        accepted.any { it.equals(id, ignoreCase = true) || it.equals("acct:$id", ignoreCase = true) } ||
                        (ownPub.isNotEmpty() && (ChatPaymentStore.hasOutgoingTo(ownPub, id) || BaseChatPaymentStore.hasOutgoingTo(ownPub, id)))
                }
            }
        }
    }
    val walletForChatPayments = remember(context) { KaspaWalletRuntime.engine(context) }
    val walletSnapForChatPayments by walletForChatPayments.state.collectAsState()
    val rootInbox = computeInbox(chatViewModel)
    val profileConflict by FeedNetwork.profileConflict.collectAsState()
    val connectionBanner by ConnectionAdvisor.banner.collectAsState()
    val updateBanner by UpdateRuntime.banner.collectAsState()
    val legacyKeyReplacedNotice by FeedAccount.legacyKeyReplacedNotice.collectAsState()
    val walletUnreadableNotice by FeedAccount.walletUnreadableNotice.collectAsState()
    val crashReport by CrashReporter.pendingReport.collectAsState()
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    var showPanic by remember { mutableStateOf(false) }
    var panicWarningChecked by remember { mutableStateOf(false) }
    var panicWalletWarning by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(ShellNavigator.panicRequested) {
        if (ShellNavigator.panicRequested) {
            panicWarningChecked = false
            panicWalletWarning = null
            showPanic = true
            ShellNavigator.consumePanicRequest()
        }
    }

    androidx.activity.compose.BackHandler(enabled = showPanic) {
        showPanic = false
        panicWarningChecked = false
        panicWalletWarning = null
    }

    val account by FeedAccount.state.collectAsState()
    val profileJsonForChrome by FeedAccount.ownProfileJson.collectAsState()
    val ownParsedProfile = remember(profileJsonForChrome) {
        profileJsonForChrome?.let { ProfileMetadata.parse(it) }
    }
    val ownName = ownParsedProfile?.shownName
    val ownPub = account.publicKeyHex ?: ""
    LaunchedEffect(walletSnapForChatPayments.payments, ownPub) {
        if (ownPub.isNotEmpty()) {
            ChatPaymentController.syncAcceptedOutgoing(context, walletSnapForChatPayments.payments, ownPub)
        }
    }
    val online = rememberIsOnline()
    val baseWalletForChatPayments = rememberBaseWalletHandle()
    val drawerPriceClient = remember(context, account.publicKeyHex) { BaseWalletRuntime.priceClient(context) }
    val drawerPrices by drawerPriceClient.prices.collectAsState()
    var drawerKasRefreshDone by remember(account.publicKeyHex) { mutableStateOf(false) }
    var drawerBaseRefreshDone by remember(account.publicKeyHex, baseWalletForChatPayments.engine) { mutableStateOf(false) }
    LaunchedEffect(account.publicKeyHex, drawerPriceClient) {
        withContext(Dispatchers.IO) {
            drawerPriceClient.loadCached()
        }
    }
    LaunchedEffect(ShellNavigator.drawerOpen, account.publicKeyHex, baseWalletForChatPayments.engine, baseWalletForChatPayments.loaded, drawerPriceClient) {
        if (ShellNavigator.drawerOpen && account.hasAccount && !account.walletUnreadable) {
            launch(Dispatchers.IO) {
                drawerPriceClient.loadCached()
                drawerPriceClient.refresh(force = false)
            }
            launch(Dispatchers.IO) {
                try {
                    walletForChatPayments.refresh(forceFeeFetch = false)
                } finally {
                    drawerKasRefreshDone = true
                }
            }
            val baseEng = baseWalletForChatPayments.engine
            if (baseEng != null && !baseWalletForChatPayments.ownBaseAddress.isNullOrBlank()) {
                launch(Dispatchers.IO) {
                    try {
                        baseEng.refresh(force = false)
                    } finally {
                        drawerBaseRefreshDone = true
                    }
                }
            } else if (baseWalletForChatPayments.loaded) {
                drawerBaseRefreshDone = true
            }
        }
    }
    val baseChatEntriesForNotices by BaseChatPaymentStore.entries.collectAsState()
    val owedBaseChatNotices = remember(baseChatEntriesForNotices, ownPub) {
        baseChatEntriesForNotices.count { it.outgoing && !it.noticeSent && it.matchesOwner(ownPub) }
    }
    LaunchedEffect(baseWalletForChatPayments.payments, ownPub, owedBaseChatNotices, online) {
        if (ownPub.isNotEmpty() && owedBaseChatNotices > 0) {
            BaseChatPaymentController.sendPendingNotices(context, baseWalletForChatPayments.payments, ownPub)
        }
    }
    val alerts by FeedNetwork.alerts.collectAsState()
    val follows by FeedNetwork.follows.collectAsState()
    val acceptedRequests by InboxPrefs.accepted.collectAsState()
    val chatPaymentEntries by ChatPaymentStore.entries.collectAsState()
    val pendingRelayKeys = remember(chatPaymentEntries, ownPub) {
        if (ownPub.isEmpty()) emptyList()
        else chatPaymentEntries
            .asSequence()
            .filter {
                !it.outgoing &&
                    !it.verifiedOnNetwork &&
                    it.verifiedByRelay &&
                    !it.relayRefuted &&
                    !it.kaspaSigHex.isNullOrBlank() &&
                    it.matchesOwner(ownPub)
            }
            .map { "${it.peerPubkey}:${it.txId}" }
            .toList()
    }
    LaunchedEffect(online, ownPub, follows, acceptedRequests, pendingRelayKeys) {
        if (online && ownPub.isNotEmpty() && pendingRelayKeys.isNotEmpty()) {
            val followUpDelaysMs = longArrayOf(32_000L, 64_000L)
            var attempt = 0
            while (isActive) {
                val currentEntries = ChatPaymentStore.entries.value
                val remaining = currentEntries.any {
                    !it.outgoing &&
                        !it.verifiedOnNetwork &&
                        it.verifiedByRelay &&
                        !it.relayRefuted &&
                        !it.kaspaSigHex.isNullOrBlank() &&
                        it.matchesOwner(ownPub)
                }
                if (!remaining) break
                ChatPaymentController.reconcilePendingRelayVerified(context, currentEntries, ownPub)
                if (attempt >= followUpDelaysMs.size) break
                delay(followUpDelaysMs[attempt])
                attempt++
            }
        }
    }
    val unreadCounts by ChatStateHub.unreadPrivateMessageCounts.collectAsState()
    var alertsSeenAt by remember { mutableLongStateOf(AlertsSeen.get(context)) }
    LaunchedEffect(tab, overlay, alerts.size) {
        if (tab == Tab.ALERTS && overlay == null) alertsSeenAt = AlertsSeen.markSeenNow(context)
    }
    val alertsCount = remember(alerts, alertsSeenAt) {
        ShellHints.unseenAlerts(alerts.map { it.createdAt.toLong() }, alertsSeenAt)
    }
    val messagesCount = unreadCounts.values.sum()
    val queuedPhotoPosts by PhotoPostQueue.pending.collectAsState()
    LaunchedEffect(online, account.hasAccount, queuedPhotoPosts.size) {
        if (online && account.hasAccount && queuedPhotoPosts.isNotEmpty()) {
            PhotoPostQueue.retryUntilEmpty(context)
        }
    }
    var menuFollowers by remember(account.publicKeyHex) { mutableStateOf<FollowerCount?>(null) }
    LaunchedEffect(ShellNavigator.drawerOpen, account.publicKeyHex) {
        val k = account.publicKeyHex
        if (ShellNavigator.drawerOpen && k != null && menuFollowers == null) {
            menuFollowers = FollowCounts.fetchFollowers(context, k)
        }
    }
    val welcomeVisible = WelcomeLogic.visible(
        accountLoaded = account.loaded && !account.wiping,
        hasAccount = account.hasAccount,
        forced = ShellNavigator.welcomeForced && !account.wiping
    )
    SideEffect { ShellNavigator.welcomeVisible = welcomeVisible }
    val tabbed = overlay == null && !imeVisible
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var homeTab by androidx.compose.runtime.saveable.rememberSaveable {
        mutableStateOf(FeedTab.Following)
    }
    val showFab = account.hasAccount && !welcomeVisible && !ShellNavigator.drawerOpen &&
        ((tab == Tab.HOME && overlay == null && homeTab != FeedTab.Circles) ||
            overlay == Overlay.MY_PROFILE)

    Box(
        Modifier
            .fillMaxSize()
            .background(AppTheme.colors.bg)
    ) {
        Column(Modifier.fillMaxSize()) {
            val activeBanner = connectionBanner
            val showConnectionBanner = online && activeBanner != null && overlay == null
            val activeUpdateBanner = updateBanner
            val showUpdateBanner = activeUpdateBanner != null && overlay == null && !welcomeVisible
            val showAnyTopBanner = showConnectionBanner || showUpdateBanner
            if (showAnyTopBanner) {
                Column(Modifier.fillMaxWidth().statusBarsPadding()) {
                    if (showConnectionBanner && activeBanner != null) {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    activeBanner.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = {
                                    val appCtx = context.applicationContext
                                    scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                        ConnectionAdvisor.performAction(
                                            disableTor = {
                                                RouteController.setMode(
                                                    appCtx,
                                                    RouteMode.DIRECT
                                                )
                                            },
                                            enableTor = {
                                                RouteController.setMode(
                                                    appCtx,
                                                    RouteMode.TOR
                                                )
                                            }
                                        )
                                    }
                                }) {
                                    Text(
                                        activeBanner.actionLabel,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                            }
                        }
                    }
                    if (showUpdateBanner && activeUpdateBanner != null) {
                        UpdateBanner(
                            banner = activeUpdateBanner,
                            onOpen = { openUpdateReleaseUrl(context, activeUpdateBanner.htmlUrl) },
                            onDismiss = { UpdateRuntime.dismiss(context, activeUpdateBanner.version) }
                        )
                    }
                }
            }
            val contentModifier = if (showAnyTopBanner) {
                Modifier.weight(1f).fillMaxWidth().consumeWindowInsets(WindowInsets.statusBars)
            } else {
                Modifier.weight(1f).fillMaxWidth()
            }
            val accountListKey = account.publicKeyHex?.lowercase()
            val followingListState = androidx.compose.runtime.key(accountListKey) {
                androidx.compose.foundation.lazy.rememberLazyListState()
            }
            val forYouListState = androidx.compose.runtime.key(accountListKey) {
                androidx.compose.foundation.lazy.rememberLazyListState()
            }
            val searchListState = androidx.compose.runtime.key(accountListKey) {
                androidx.compose.foundation.lazy.rememberLazyListState()
            }
            val nearbyListState = androidx.compose.runtime.key(accountListKey) {
                androidx.compose.foundation.lazy.rememberLazyListState()
            }
            val messagesListState = androidx.compose.runtime.key(accountListKey) {
                androidx.compose.foundation.lazy.rememberLazyListState()
            }
            val alertsListState = androidx.compose.runtime.key(accountListKey) {
                androidx.compose.foundation.lazy.rememberLazyListState()
            }
            var searchQuery by remember(accountListKey) { mutableStateOf("") }
            var alertsTab by remember(accountListKey) { mutableStateOf(app.kyrn.ui.screens.alerts.AlertsTab.ALL) }
            androidx.compose.runtime.CompositionLocalProvider(LocalInboxState provides rootInbox) {
                Box(contentModifier) {
                    when {
                        overlay != null -> OverlayContent(overlay, chatViewModel, meshReady)
                        tab == Tab.HOME -> HomeHost(
                            tab = homeTab,
                            onTabChange = { homeTab = it },
                            followingListState = followingListState,
                            forYouListState = forYouListState,
                            meshReady = meshReady
                        )
                        tab == Tab.SEARCH -> SearchHost(
                            query = searchQuery,
                            onQueryChange = { searchQuery = it },
                            listState = searchListState
                        )
                        tab == Tab.NEARBY -> NearbyHost(
                            vm = chatViewModel,
                            meshReady = meshReady,
                            listState = nearbyListState
                        )
                        tab == Tab.MESSAGES -> MessagesHost(
                            vm = chatViewModel,
                            listState = messagesListState
                        )
                        else -> AlertsHost(
                            tab = alertsTab,
                            onTabChange = { alertsTab = it },
                            listState = alertsListState
                        )
                    }
                }
            }
            if (tabbed) {
                AppTabBar(
                    selected = tab,
                    alertsCount = alertsCount,
                    messagesCount = messagesCount,
                    nearbyDot = ShellHints.nearbyDot(online, meshReady),
                    onSelect = { ShellNavigator.select(it) }
                )
            }
        }

        if (showFab) {
            ComposeFab(
                bottomPadding = navBottom + if (tabbed) 76.dp else 20.dp,
                onClick = { ShellNavigator.openCompose(null) }
            )
        }

        val ownAvatarUrl = PostMapping.httpsUrlOrNull(ownParsedProfile?.picture)
        val ownHandle = PostMapping.handleFor(ownParsedProfile, ownPub)
        val playSessions by app.kyrn.play.core.PlayService.sessions.collectAsState()
        val playInviteCount = remember(playSessions, ownPub) {
            app.kyrn.play.core.PlayService.pendingIncomingInvites(playSessions, ownPub).size
        }
        LaunchedEffect(ownPub) {
            if (ownPub.isNotEmpty()) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    app.kyrn.play.core.PlayService.refresh(context)
                }
            }
        }
        LaunchedEffect(Unit) {
            app.kyrn.play.core.PlayService.incomingInviteAlert.collect { invite ->
                if (ShellNavigator.overlay != Overlay.PLAY) {
                    val isUntrustedBleStranger =
                        invite.transport == app.kyrn.play.core.GameTransport.NEARBY_BLE &&
                            ShellNavigator.tab != Tab.NEARBY &&
                            RequestGate.blocksReceipt(invite.hostPubkey)
                    if (!isUntrustedBleStranger) {
                        val senderName = app.kyrn.play.core.GameWireCodec.sanitizeDisplayName(
                            FeedNetwork.profiles.value[invite.hostPubkey]?.shownName,
                            invite.hostPubkey
                        )
                        ShellToast.show(
                            context.getString(R.string.play_invite_toast, senderName, invite.game.displayName)
                        )
                    }
                }
            }
        }
        val menuState = if (ShellNavigator.drawerOpen && account.hasAccount) {
            val kasLoaded = walletSnapForChatPayments.lastSyncedAtMs > 0L ||
                drawerKasRefreshDone ||
                (!online && walletSnapForChatPayments.address != null) ||
                account.walletUnreadable
            val baseSnap = baseWalletForChatPayments.snapshot
            val baseLoaded = baseWalletForChatPayments.loaded && (
                baseWalletForChatPayments.engine == null ||
                    account.walletUnreadable ||
                    baseWalletForChatPayments.ownBaseAddress == null ||
                    (baseSnap?.balancesUpdatedAtMs ?: 0L) > 0L ||
                    drawerBaseRefreshDone ||
                    (!online && baseSnap?.address != null)
                )
            val baseAvailable = baseWalletForChatPayments.available &&
                !baseSnap?.address.isNullOrBlank() &&
                (baseSnap?.balancesUpdatedAtMs ?: 0L) > 0L
            val kasPendingSompi = remember(walletSnapForChatPayments.payments) {
                walletSnapForChatPayments.payments
                    .filter { it.status.isActive }
                    .fold(0L) { acc, r ->
                        val add = r.amountSompi.coerceAtLeast(0L)
                        if (Long.MAX_VALUE - acc < add) Long.MAX_VALUE else acc + add
                    }
            }
            val drawerBalanceText = if (account.walletUnreadable) {
                null
            } else {
                BaseWalletUiLogic.totalUsdText(
                    kasBalanceSompi = walletSnapForChatPayments.balanceSompi,
                    kasPendingSompi = kasPendingSompi,
                    kasLoaded = kasLoaded,
                    base = baseSnap,
                    baseAvailable = baseAvailable,
                    baseLoaded = baseLoaded,
                    prices = drawerPrices,
                    nowMs = System.currentTimeMillis()
                )
            }
            SideMenuState(
                avatarPubkey = ownPub,
                name = ownName ?: stringResource(R.string.p5_menu_your_account),
                handle = ownHandle,
                followingCount = follows.size,
                followersText = menuFollowers?.let { FollowCounts.format(it.count, it.capped) },
                balanceText = drawerBalanceText,
                backupPending = !account.backupOpened || !account.walletBackedUp,
                avatarUrl = ownAvatarUrl,
                playInviteCount = playInviteCount
            )
        } else {
            SideMenuState(ownPub, ownName ?: "", ownHandle, null, null, null, false, ownAvatarUrl, playInviteCount)
        }
        var menuFollowListKind by remember { mutableStateOf<FollowListKind?>(null) }
        SideMenu(
            visible = ShellNavigator.drawerOpen && account.hasAccount,
            state = menuState,
            onClose = { ShellNavigator.drawerOpen = false },
            onProfile = { ShellNavigator.open(Overlay.MY_PROFILE) },
            onWallet = { ShellNavigator.open(Overlay.WALLET) },
            onPlay = { ShellNavigator.openPlay() },
            onBackup = { ShellNavigator.open(Overlay.BACKUP) },
            onSettings = { ShellNavigator.open(Overlay.SETTINGS) },
            onFollowing = {
                ShellNavigator.drawerOpen = false
                menuFollowListKind = FollowListKind.FOLLOWING
            },
            onFollowers = {
                ShellNavigator.drawerOpen = false
                menuFollowListKind = FollowListKind.FOLLOWERS
            }
        )
        menuFollowListKind?.let { kind ->
            if (ownPub.isNotEmpty()) {
                FollowListSheet(
                    pubkey = ownPub,
                    isOwnAccount = true,
                    kind = kind,
                    me = ownPub,
                    onDismiss = { menuFollowListKind = null }
                )
            }
        }

        WelcomeSheet(visible = welcomeVisible)

        val shellRadioState by NearbyRadio.state.collectAsState()
        var lastOnlineForPrompt by remember { mutableStateOf(online) }
        var showOfflineBtPrompt by remember { mutableStateOf(false) }
        LaunchedEffect(online, account.hasAccount, welcomeVisible) {
            val droppedOffline = lastOnlineForPrompt && !online
            lastOnlineForPrompt = online
            if (online) {
                showOfflineBtPrompt = false
            } else if (droppedOffline && account.hasAccount && !welcomeVisible) {
                NearbyRadio.onRefresh?.invoke()
                kotlinx.coroutines.delay(350L)
                val cur = NearbyRadio.state.value
                if (!online && cur.isUnavailableForOffline && cur.isFixable) {
                    showOfflineBtPrompt = true
                }
            }
        }
        if (showOfflineBtPrompt && !online && shellRadioState.isUnavailableForOffline && shellRadioState.isFixable) {
            val actionRes = when (shellRadioState) {
                NearbyRadioState.BLUETOOTH_OFF -> R.string.play_cta_turn_on_bt
                NearbyRadioState.STOPPED_BY_USER -> R.string.play_cta_turn_on_nearby
                NearbyRadioState.NEEDS_PERMISSION -> R.string.play_cta_allow_bt
                NearbyRadioState.LOCATION_OFF -> R.string.play_cta_open_settings
                else -> R.string.play_cta_turn_on_bt
            }
            AlertDialog(
                onDismissRequest = { showOfflineBtPrompt = false },
                title = { Text(stringResource(R.string.play_offline_prompt_title)) },
                text = { Text(stringResource(R.string.play_offline_prompt_body)) },
                confirmButton = {
                    Button(onClick = {
                        showOfflineBtPrompt = false
                        NearbyRadio.onFix?.invoke()
                    }) {
                        Text(stringResource(actionRes))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showOfflineBtPrompt = false }) {
                        Text(stringResource(R.string.play_offline_prompt_not_now))
                    }
                }
            )
        }

        ShellTipSheetOverlay()

        ToastHost(
            controller = ShellToast.controller,
            modifier = Modifier.navigationBarsPadding().imePadding(),
            bottomPadding = if (tabbed) 74.dp else 16.dp
        )
    }

    if (showPanic) {
        val dismissPanic = {
            showPanic = false
            panicWarningChecked = false
            panicWalletWarning = null
        }
        val engine = remember(context) { KaspaWalletRuntime.engine(context) }
        val online = remember(showPanic) { KaspaWalletGuard.isDeviceOnline(context) }
        if (!panicWarningChecked) {
            CheckingWalletDialog(onDismiss = dismissPanic)
            LaunchedEffect(showPanic) {
                val appCtx = context.applicationContext
                val acct = FeedAccount.state.value
                val baseEng = if (acct.hasAccount && !acct.walletUnreadable) {
                    withContext(Dispatchers.IO) {
                        runCatching { app.kyrn.base.BaseWalletRuntime.engine(appCtx) }.getOrNull()
                    }
                } else {
                    null
                }
                panicWalletWarning = KaspaWalletGuard.checkWarningBeforeOverwrite(
                    engine = engine,
                    walletBackedUp = acct.walletBackedUp,
                    allowRefresh = online,
                    baseEngine = baseEng,
                    deviceOffline = !online
                )
                panicWarningChecked = true
            }
        } else {
            val walletWarning = panicWalletWarning
            if (walletWarning != null) {
                WalletBalanceWarningDialog(
                    message = walletWarning,
                    extraDetail = "Panic wipe erases your account key, messages, and wallet from this phone.",
                    onSaveBackup = {
                        dismissPanic()
                        ShellNavigator.open(Overlay.BACKUP)
                    },
                    onContinueAnyway = {
                        dismissPanic()
                        scope.launch {
                            chatViewModel.panicClearAllData()
                            ShellNavigator.reset()
                        }
                    },
                    onDismiss = dismissPanic
                )
            } else {
                AlertDialog(
                    onDismissRequest = dismissPanic,
                    title = { Text("Panic wipe") },
                    text = {
                        Text(
                            "This erases your public account key, your messages, your wallet settings and all other data " +
                                "from this phone. Without a backup of your key you lose the account for good."
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            dismissPanic()
                            scope.launch {
                                chatViewModel.panicClearAllData()
                                ShellNavigator.reset()
                            }
                        }) { Text("Erase everything", color = MaterialTheme.colorScheme.error) }
                    },
                    dismissButton = { TextButton(onClick = dismissPanic) { Text("Cancel") } }
                )
            }
        }
    }
    if (profileConflict != null) {
        AlertDialog(
            onDismissRequest = { },
            title = { Text("Profile conflict") },
            text = { Text("Your profile was changed in another app. Keep this phone's version or the newer one?") },
            confirmButton = {
                TextButton(onClick = { FeedNetwork.resolveProfileConflict(context, keepLocal = true) }) {
                    Text("Keep this phone's version")
                }
            },
            dismissButton = {
                TextButton(onClick = { FeedNetwork.resolveProfileConflict(context, keepLocal = false) }) {
                    Text("Keep the newer one")
                }
            }
        )
    }
    if (walletUnreadableNotice) {
        AlertDialog(
            onDismissRequest = { FeedAccount.dismissWalletUnreadableNotice() },
            title = { Text("Wallet unavailable") },
            text = { Text(FeedAccount.WALLET_UNREADABLE_MESSAGE) },
            confirmButton = {
                TextButton(onClick = {
                    FeedAccount.dismissWalletUnreadableNotice()
                    ShellNavigator.openWelcome(WelcomeStep.IMPORT)
                }) { Text("Restore") }
            },
            dismissButton = {
                TextButton(onClick = { FeedAccount.dismissWalletUnreadableNotice() }) {
                    Text("Dismiss")
                }
            }
        )
    }
    if (legacyKeyReplacedNotice) {
        AlertDialog(
            onDismissRequest = { FeedAccount.dismissLegacyKeyReplacedNotice(context) },
            title = { Text("Account updated") },
            text = {
                Text(
                    "Your nearby-chat identity now uses your public account. Older private chats with " +
                        "favourites will not receive new messages until they message your account."
                )
            },
            confirmButton = {
                TextButton(onClick = { FeedAccount.dismissLegacyKeyReplacedNotice(context) }) { Text("OK") }
            }
        )
    }
    if (crashReport != null) {
        AlertDialog(
            onDismissRequest = { CrashReporter.dismiss(context) },
            text = { Text("The app crashed last time.") },
            confirmButton = {
                TextButton(onClick = {
                    clipboard.setText(androidx.compose.ui.text.AnnotatedString(crashReport!!))
                    CrashReporter.dismiss(context)
                }) { Text("Copy report") }
            },
            dismissButton = {
                TextButton(onClick = { CrashReporter.dismiss(context) }) {
                    Text("Dismiss")
                }
            }
        )
    }
}

@Composable
private fun OverlayContent(overlay: Overlay, chatViewModel: AppCoordinator, meshReady: Boolean) {
    when (overlay) {
        Overlay.EDIT_PROFILE -> EditProfileHost()
        Overlay.BACKUP -> BackupHost()
        Overlay.WALLET -> WalletHost()
        Overlay.SEND -> SendHost()
        Overlay.RECOVERY_WORDS -> RecoveryWordsHost()
        Overlay.SETTINGS -> SettingsHost()
        Overlay.PROFILE_VIEWER -> ShellNavigator.viewerKey?.let { ProfileHost(it) }
        Overlay.MY_PROFILE -> OwnProfileHost()
        Overlay.COMPOSE_POST -> ComposeHost(nearbyOn = meshReady)
        Overlay.CHAT -> ShellNavigator.chatAlias?.let { ChatHost(chatViewModel, it) }
        Overlay.REQUESTS -> RequestsHost(chatViewModel)
        Overlay.THREAD -> ThreadHost()
        Overlay.NEW_CIRCLE -> NewCircleHost(chatViewModel)
        Overlay.CIRCLE_THREAD -> {
            val cId = ShellNavigator.circleId
            val pId = ShellNavigator.circlePostId
            if (cId != null && pId != null) CircleThreadHost(cId, pId)
        }
        Overlay.PLAY -> PlayHost()
    }
}

private fun openUpdateReleaseUrl(context: Context, htmlUrl: String) {
    if (!UpdateCheck.isAllowedReleaseUrl(htmlUrl)) return
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(htmlUrl)).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
