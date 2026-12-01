package com.bitchat.android.shell

import androidx.compose.foundation.background
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import com.bitchat.android.ui.kit.ToastHost
import com.bitchat.android.R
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
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedFormat
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.feed.FeedPost
import com.bitchat.android.feed.ProfileMetadata
import com.bitchat.android.nostr.GeohashAliasRegistry
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.ui.ChatViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The five-tab shell. */
@Composable
fun AppShell(chatViewModel: ChatViewModel, meshReady: Boolean) {
    ShellTheme {
        ProvideOnlineState {
            com.bitchat.android.feed.media.ProvideRemoteImages {
                ShellContent(chatViewModel, meshReady)
            }
        }
    }
}

@Composable
private fun ProvideOnlineState(content: @Composable () -> Unit) {
    val online = rememberIsOnline()
    androidx.compose.runtime.CompositionLocalProvider(
        com.bitchat.android.feed.media.LocalIsOnline provides online,
        content = content
    )
}

@Composable
private fun ShellContent(chatViewModel: ChatViewModel, meshReady: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tab = ShellNavigator.tab
    val overlay = ShellNavigator.overlay

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            com.bitchat.android.feed.CrashReporter.loadPendingReport(context)
            FeedAccount.ensureInit(context)
            com.bitchat.android.circles.CircleService.attach(context)
        }
        FeedNetwork.attach(context)
        com.bitchat.android.gateway.GatewayService.shared.attach(context)
        com.bitchat.android.gateway.GatewayPreferences.setEnabled(context, true)
        com.bitchat.android.kaspa.KaspaWalletRuntime.attachLifecycle(context)
    }
    LaunchedEffect(Unit) {
        com.bitchat.android.feed.media.PictureSettings.init(context)
        com.bitchat.android.feed.media.PhotoPostQueue.load(context)
    }
    DisposableEffect(chatViewModel) {
        ShellNavigator.onStartNostrDm = { pubkeyHex ->
            val norm = pubkeyHex.trim().lowercase()
            val alias = "nostr_${norm.take(16)}"
            GeohashAliasRegistry.put(alias, norm)
            ShellNavigator.openChat(alias)
        }
        onDispose {
            ShellNavigator.onStartNostrDm = null
        }
    }

    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val privateChatSheetPeer by chatViewModel.privateChatSheetPeer.collectAsState()
    // Route private-chat sheet requests (such as notification taps) into the chat overlay.
    LaunchedEffect(privateChatSheetPeer) {
        val peer = privateChatSheetPeer
        if (peer != null) {
            ShellNavigator.openChat(peer)
            chatViewModel.hidePrivateChatSheet()
        }
    }
    LaunchedEffect(Unit) {
        InboxPrefs.load(context)
        ChatPaymentStore.load(context)
        // Install fail-closed read-receipt gate immediately on startup so cold-start or
        // notification-opened message requests can never send read receipts before the inbox composes.
        com.bitchat.android.services.RequestGate.setLiveAllowPredicate { ids ->
            if (com.bitchat.android.services.RequestGate.isExplicitlyAllowed(ids)) return@setLiveAllowPredicate true
            val follows = FeedNetwork.follows.value
            val accepted = InboxPrefs.accepted.value
            val ownPub = FeedAccount.state.value.publicKeyHex.orEmpty()
            ids.any { id ->
                follows.any { it.equals(id, ignoreCase = true) } ||
                    accepted.any { it.equals(id, ignoreCase = true) || it.equals("acct:$id", ignoreCase = true) } ||
                    (ownPub.isNotEmpty() && ChatPaymentStore.hasOutgoingTo(ownPub, id))
            }
        }
    }
    val walletForChatPayments = remember(context) { com.bitchat.android.kaspa.KaspaWalletRuntime.engine(context) }
    val walletSnapForChatPayments by walletForChatPayments.state.collectAsState()
    // Keeps the request list (and so the no-read-receipt rule) current on every tab.
    rememberInbox(chatViewModel)
    val profileConflict by FeedNetwork.profileConflict.collectAsState()
    val connectionBanner by com.bitchat.android.feed.ConnectionAdvisor.banner.collectAsState()
    val legacyKeyReplacedNotice by FeedAccount.legacyKeyReplacedNotice.collectAsState()
    val walletUnreadableNotice by FeedAccount.walletUnreadableNotice.collectAsState()
    val crashReport by com.bitchat.android.feed.CrashReporter.pendingReport.collectAsState()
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
    val ownName = profileJsonForChrome?.let { ProfileMetadata.parse(it)?.shownName }
    val ownPub = account.publicKeyHex ?: ""
    LaunchedEffect(walletSnapForChatPayments.payments, ownPub) {
        if (ownPub.isNotEmpty()) {
            ChatPaymentController.syncAcceptedOutgoing(context, walletSnapForChatPayments.payments, ownPub)
        }
    }
    val online = rememberIsOnline()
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
    val unreadCounts by com.bitchat.android.services.AppStateStore.unreadPrivateMessageCounts.collectAsState()
    var alertsSeenAt by remember { mutableLongStateOf(AlertsSeen.get(context)) }
    LaunchedEffect(tab, overlay, alerts.size) {
        if (tab == Tab.ALERTS && overlay == null) alertsSeenAt = AlertsSeen.markSeenNow(context)
    }
    val alertsCount = ShellHints.unseenAlerts(alerts.map { it.createdAt.toLong() }, alertsSeenAt)
    val messagesCount = unreadCounts.values.sum()
    val queuedPhotoPosts by com.bitchat.android.feed.media.PhotoPostQueue.pending.collectAsState()
    LaunchedEffect(online, account.hasAccount, queuedPhotoPosts.size) {
        if (online && account.hasAccount && queuedPhotoPosts.isNotEmpty()) {
            com.bitchat.android.feed.media.PhotoPostQueue.retryUntilEmpty(context)
        }
    }
    var menuFollowers by remember(account.publicKeyHex) { mutableStateOf<com.bitchat.android.feed.FollowerCount?>(null) }
    LaunchedEffect(ShellNavigator.drawerOpen, account.publicKeyHex) {
        val k = account.publicKeyHex
        if (ShellNavigator.drawerOpen && k != null && menuFollowers == null) {
            menuFollowers = com.bitchat.android.feed.FollowCounts.fetchFollowers(context, k)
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
        mutableStateOf(com.bitchat.android.ui.screens.home.FeedTab.Following)
    }
    val showFab = account.hasAccount && !welcomeVisible && !ShellNavigator.drawerOpen &&
        ((tab == Tab.HOME && overlay == null && homeTab != com.bitchat.android.ui.screens.home.FeedTab.Circles) ||
            overlay == Overlay.MY_PROFILE)

    Box(
        Modifier
            .fillMaxSize()
            .background(AppTheme.colors.bg)
    ) {
        Column(Modifier.fillMaxSize()) {
            val activeBanner = connectionBanner
            val showBanner = online && activeBanner != null && overlay == null
            if (showBanner && activeBanner != null) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth().statusBarsPadding()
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
                            com.bitchat.android.feed.ConnectionAdvisor.performAction(
                                disableTor = {
                                    com.bitchat.android.net.TorPreferenceManager.set(
                                        context,
                                        com.bitchat.android.net.TorMode.OFF
                                    )
                                },
                                enableTor = {
                                    com.bitchat.android.net.TorPreferenceManager.set(
                                        context,
                                        com.bitchat.android.net.TorMode.ON
                                    )
                                }
                            )
                        }) {
                            Text(
                                activeBanner.actionLabel,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }
            }
            val contentModifier = if (showBanner) {
                Modifier.weight(1f).fillMaxWidth().consumeWindowInsets(WindowInsets.statusBars)
            } else {
                Modifier.weight(1f).fillMaxWidth()
            }
            val followingListState = androidx.compose.foundation.lazy.rememberLazyListState()
            val forYouListState = androidx.compose.foundation.lazy.rememberLazyListState()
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
                    tab == Tab.SEARCH -> SearchHost()
                    tab == Tab.NEARBY -> NearbyHost(chatViewModel, meshReady)
                    tab == Tab.MESSAGES -> MessagesHost(chatViewModel)
                    else -> AlertsHost()
                }
            }
            // Hidden while a form is open or the keyboard is up, so the chat composer keeps
            // exactly the insets it was written for.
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

        val ownParsedProfile = profileJsonForChrome?.let { ProfileMetadata.parse(it) }
        val ownAvatarUrl = com.bitchat.android.feed.ui.PostMapping.httpsUrlOrNull(ownParsedProfile?.picture)
        val ownHandle = com.bitchat.android.feed.ui.PostMapping.handleFor(ownParsedProfile, ownPub)
        val menuState = if (ShellNavigator.drawerOpen && account.hasAccount) {
            val engine = remember(context) { com.bitchat.android.kaspa.KaspaWalletRuntime.engine(context) }
            val wallet by engine.state.collectAsState()
            SideMenuState(
                avatarPubkey = ownPub,
                name = ownName ?: stringResource(R.string.p5_menu_your_account),
                handle = ownHandle,
                followingCount = follows.size,
                followersText = menuFollowers?.let { com.bitchat.android.feed.FollowCounts.format(it.count, it.capped) },
                balanceText = ShellHints.balanceText(wallet.balanceSompi),
                backupPending = !account.backupOpened || !account.walletBackedUp,
                avatarUrl = ownAvatarUrl
            )
        } else {
            SideMenuState(ownPub, ownName ?: "", ownHandle, null, null, null, false, ownAvatarUrl)
        }
        var menuFollowListKind by remember { mutableStateOf<FollowListKind?>(null) }
        SideMenu(
            visible = ShellNavigator.drawerOpen && account.hasAccount,
            state = menuState,
            onClose = { ShellNavigator.drawerOpen = false },
            onProfile = { ShellNavigator.open(Overlay.MY_PROFILE) },
            onWallet = { ShellNavigator.open(Overlay.WALLET) },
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
        val engine = remember(context) { com.bitchat.android.kaspa.KaspaWalletRuntime.engine(context) }
        val online = remember(showPanic) { com.bitchat.android.kaspa.KaspaWalletGuard.isDeviceOnline(context) }
        if (!online && !panicWarningChecked) {
            panicWalletWarning = com.bitchat.android.kaspa.KaspaWalletGuard.warningMessageOrNull(
                engine.state.value,
                FeedAccount.state.value.walletBackedUp
            )
            panicWarningChecked = true
        }
        if (!panicWarningChecked) {
            com.bitchat.android.kaspa.CheckingWalletDialog(onDismiss = dismissPanic)
            LaunchedEffect(showPanic) {
                panicWalletWarning = com.bitchat.android.kaspa.KaspaWalletGuard.checkWarningBeforeOverwrite(
                    engine = engine,
                    walletBackedUp = FeedAccount.state.value.walletBackedUp,
                    allowRefresh = true
                )
                panicWarningChecked = true
            }
        } else {
            val walletWarning = panicWalletWarning
            if (walletWarning != null) {
                com.bitchat.android.kaspa.WalletBalanceWarningDialog(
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
                            "This erases your public account key, your messages, your Kaspa settings and all other data " +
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
            onDismissRequest = { com.bitchat.android.feed.CrashReporter.dismiss(context) },
            text = { Text("The app crashed last time.") },
            confirmButton = {
                TextButton(onClick = {
                    clipboard.setText(androidx.compose.ui.text.AnnotatedString(crashReport!!))
                    com.bitchat.android.feed.CrashReporter.dismiss(context)
                }) { Text("Copy report") }
            },
            dismissButton = {
                TextButton(onClick = { com.bitchat.android.feed.CrashReporter.dismiss(context) }) {
                    Text("Dismiss")
                }
            }
        )
    }
}

@Composable
private fun OverlayContent(overlay: Overlay, chatViewModel: ChatViewModel, meshReady: Boolean) {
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
    }
}

