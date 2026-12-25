package app.kyrn.previews

import android.app.Application
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import app.kyrn.shell.AppMark
import app.kyrn.shell.AppTabBar
import app.kyrn.shell.AppTheme
import app.kyrn.shell.ComposeFab
import app.kyrn.shell.IntroStepContent
import app.kyrn.shell.ShellThemeFor
import app.kyrn.shell.SideMenu
import app.kyrn.shell.SideMenuState
import app.kyrn.shell.Tab
import app.kyrn.shell.WelcomeSheetFrame
import app.kyrn.ui.kit.AppBottomSheet
import app.kyrn.ui.kit.AppIcon
import app.kyrn.ui.kit.icons.AppIcons
import app.kyrn.ui.screens.alerts.AlertKind
import app.kyrn.ui.screens.alerts.AlertRow
import app.kyrn.ui.screens.alerts.AlertsActions
import app.kyrn.ui.screens.alerts.AlertsScreen
import app.kyrn.ui.screens.alerts.AlertsTab
import app.kyrn.ui.screens.alerts.AlertsUiState
import app.kyrn.ui.screens.backup.BackupActions
import app.kyrn.ui.screens.backup.BackupScreen
import app.kyrn.ui.screens.backup.BackupUiState
import app.kyrn.ui.screens.chat.ChatActions
import app.kyrn.ui.screens.chat.ChatItem
import app.kyrn.ui.screens.chat.ChatScreen
import app.kyrn.ui.screens.chat.ChatUiState
import app.kyrn.ui.screens.chat.DeliveryStatus
import app.kyrn.ui.screens.chat.PaymentState
import app.kyrn.ui.screens.circles.CircleCandidateUi
import app.kyrn.ui.screens.circles.CircleChipUi
import app.kyrn.ui.screens.circles.CircleInviteUi
import app.kyrn.ui.screens.circles.CircleMemberUi
import app.kyrn.ui.screens.circles.CirclePostUi
import app.kyrn.ui.screens.circles.CircleReplyUi
import app.kyrn.ui.screens.circles.CircleThreadActions
import app.kyrn.ui.screens.circles.CircleThreadScreen
import app.kyrn.ui.screens.circles.CircleThreadUiState
import app.kyrn.ui.screens.circles.CirclesFeedActions
import app.kyrn.ui.screens.circles.CirclesFeedUiState
import app.kyrn.ui.screens.circles.CirclesFeedView
import app.kyrn.ui.screens.circles.NewCircleActions
import app.kyrn.ui.screens.circles.NewCircleScreen
import app.kyrn.ui.screens.circles.NewCircleUiState
import app.kyrn.ui.screens.common.LocalRemoteImage
import app.kyrn.ui.screens.common.RemoteImageContent
import app.kyrn.ui.screens.compose.ComposeActions
import app.kyrn.ui.screens.compose.ComposeAudienceOption
import app.kyrn.ui.screens.compose.ComposeNote
import app.kyrn.ui.screens.compose.ComposeScreen
import app.kyrn.ui.screens.compose.ComposeUiState
import app.kyrn.ui.screens.home.FeedContent
import app.kyrn.ui.screens.home.FeedTab
import app.kyrn.ui.screens.home.HomeActions
import app.kyrn.ui.screens.home.HomeScreen
import app.kyrn.ui.screens.home.HomeUiState
import app.kyrn.ui.screens.home.NetworkNote
import app.kyrn.ui.screens.messages.ConversationRow
import app.kyrn.ui.screens.messages.MessageRequestRow
import app.kyrn.ui.screens.messages.MessagesActions
import app.kyrn.ui.screens.messages.MessagesScreen
import app.kyrn.ui.screens.messages.MessagesUiState
import app.kyrn.ui.screens.messages.RequestsActions
import app.kyrn.ui.screens.messages.RequestsScreen
import app.kyrn.ui.screens.messages.RequestsUiState
import app.kyrn.ui.screens.nearby.NearbyActions
import app.kyrn.ui.screens.nearby.NearbyPerson
import app.kyrn.ui.screens.nearby.NearbyScreen
import app.kyrn.ui.screens.nearby.NearbySetupActions
import app.kyrn.ui.screens.nearby.NearbySetupScreen
import app.kyrn.ui.screens.nearby.NearbySetupUiState
import app.kyrn.ui.screens.nearby.NearbyStatus
import app.kyrn.ui.screens.nearby.NearbyUiState
import app.kyrn.ui.screens.post.PostStatus
import app.kyrn.ui.screens.post.PostUi
import app.kyrn.ui.screens.post.QuotedPostUi
import app.kyrn.ui.screens.post.TipState
import app.kyrn.ui.screens.profile.EditProfileActions
import app.kyrn.ui.screens.profile.EditProfileScreen
import app.kyrn.ui.screens.profile.EditProfileUiState
import app.kyrn.ui.screens.profile.OwnProfileActions
import app.kyrn.ui.screens.profile.OwnProfileScreen
import app.kyrn.ui.screens.profile.OwnProfileUiState
import app.kyrn.ui.screens.profile.ProfileActions
import app.kyrn.ui.screens.profile.ProfileHeader
import app.kyrn.ui.screens.profile.ProfileScreen
import app.kyrn.ui.screens.profile.ProfileUiState
import app.kyrn.ui.screens.search.SearchActions
import app.kyrn.ui.screens.search.SearchNearbyPerson
import app.kyrn.ui.screens.search.SearchPersonRow
import app.kyrn.ui.screens.search.SearchPostRow
import app.kyrn.ui.screens.search.SearchScreen
import app.kyrn.ui.screens.search.SearchSuggestion
import app.kyrn.ui.screens.search.SearchUiState
import app.kyrn.ui.screens.settings.RemoveAccountActions
import app.kyrn.ui.screens.settings.RemoveAccountSheet
import app.kyrn.ui.screens.settings.RemoveAccountUiState
import app.kyrn.ui.screens.settings.SettingsActions
import app.kyrn.ui.screens.settings.SettingsScreen
import app.kyrn.ui.screens.settings.SettingsUiState
import app.kyrn.ui.screens.thread.ReplyUi
import app.kyrn.ui.screens.thread.ThreadActions
import app.kyrn.ui.screens.thread.ThreadScreen
import app.kyrn.ui.screens.thread.ThreadUiState
import app.kyrn.ui.screens.tip.TipActions
import app.kyrn.ui.screens.tip.TipKind
import app.kyrn.ui.screens.tip.TipSheet
import app.kyrn.ui.screens.tip.TipUiState
import app.kyrn.ui.screens.wallet.ActivityRow
import app.kyrn.ui.screens.wallet.OfflineNote
import app.kyrn.ui.screens.wallet.PaymentDetailActions
import app.kyrn.ui.screens.wallet.PaymentDetailSheet
import app.kyrn.ui.screens.wallet.PaymentDetailUiState
import app.kyrn.ui.screens.wallet.ReceiveActions
import app.kyrn.ui.screens.wallet.ReceiveSheet
import app.kyrn.ui.screens.wallet.ReceiveUiState
import app.kyrn.ui.screens.wallet.RecoveryWordsActions
import app.kyrn.ui.screens.wallet.RecoveryWordsGateActions
import app.kyrn.ui.screens.wallet.RecoveryWordsGateSheet
import app.kyrn.ui.screens.wallet.RecoveryWordsGateUiState
import app.kyrn.ui.screens.wallet.RecoveryWordsScreen
import app.kyrn.ui.screens.wallet.RecoveryWordsUiState
import app.kyrn.ui.screens.wallet.ReviewActions
import app.kyrn.ui.screens.wallet.ReviewSheet
import app.kyrn.ui.screens.wallet.ReviewUiState
import app.kyrn.ui.screens.wallet.SendActions
import app.kyrn.ui.screens.wallet.SendRecent
import app.kyrn.ui.screens.wallet.SendScreen
import app.kyrn.ui.screens.wallet.SendUiState
import app.kyrn.ui.screens.wallet.WalletActions
import app.kyrn.ui.screens.wallet.WalletProfileBanner
import app.kyrn.ui.screens.wallet.WalletScreen
import app.kyrn.ui.screens.wallet.WalletUiState
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [35],
    qualifiers = "w390dp-h844dp-xhdpi",
    application = Application::class
)
class ScreenPreviewCaptureTest(private val spec: ScreenPreviewSpec) {
    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain
        .outerRule(object : ExternalResource() {
            override fun before() {
                val app = RuntimeEnvironment.getApplication()
                shadowOf(app.packageManager)
                    .addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
            }
        })
        .around(composeRule)

    @Test
    fun renderScreenPreview() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ShellThemeFor(dark = spec.dark, applyToWindow = false) {
                CompositionLocalProvider(LocalRemoteImage provides PreviewRemoteImageStub) {
                    Box(
                        Modifier
                            .size(390.dp, 844.dp)
                            .background(AppTheme.colors.bg)
                            .testTag("preview-root")
                    ) {
                        spec.content()
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(600L)
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()

        val bitmap = capturePreviewBitmap()
        assertTrue(
            "Expected >= 300px preview bitmap for ${spec.fileName}, got ${bitmap.width}x${bitmap.height}",
            bitmap.width >= 300 && bitmap.height >= 300
        )
        assertNonBlankBitmap(bitmap, spec.fileName)

        val outDir = File("build/outputs/screen-previews").apply { mkdirs() }
        val outFile = File(outDir, "${spec.fileName}.png")
        FileOutputStream(outFile).use { stream ->
            assertTrue("Failed to compress ${spec.fileName}", bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
        }
        assertTrue("Missing or empty output file ${outFile.path}", outFile.isFile && outFile.length() > 1024L)
    }

    private fun capturePreviewBitmap(): Bitmap {
        val fromCompose = runCatching {
            composeRule.onNodeWithTag("preview-root", useUnmergedTree = true)
                .captureToImage()
                .asAndroidBitmap()
        }.getOrNull() ?: runCatching {
            composeRule.onRoot(useUnmergedTree = true).captureToImage().asAndroidBitmap()
        }.getOrNull()
        if (fromCompose != null && fromCompose.width >= 300 && fromCompose.height >= 300) {
            return fromCompose
        }
        var fallback: Bitmap? = null
        composeRule.runOnUiThread {
            val activity = composeRule.activity
            val root = activity.window.decorView.findViewById<View>(android.R.id.content)
                ?: activity.window.decorView
            val w = root.width.coerceAtLeast(1)
            val h = root.height.coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            root.draw(AndroidCanvas(bmp))
            fallback = bmp
        }
        return fallback!!
    }

    private fun assertNonBlankBitmap(bitmap: Bitmap, name: String) {
        val cols = 16
        val rows = 24
        val distinct = HashSet<Int>()
        for (r in 0 until rows) {
            val y = ((r + 0.5f) * bitmap.height / rows).toInt().coerceIn(0, bitmap.height - 1)
            for (c in 0 until cols) {
                val x = ((c + 0.5f) * bitmap.width / cols).toInt().coerceIn(0, bitmap.width - 1)
                distinct.add(bitmap.getPixel(x, y))
            }
        }
        assertTrue("Preview $name rendered uniform blank frame (${distinct.size} colors)", distinct.size >= 2)
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun previews(): List<Array<Any>> = allSpecs().map { arrayOf<Any>(it) }
    }
}

data class ScreenPreviewSpec(
    val fileName: String,
    val dark: Boolean,
    val content: @Composable () -> Unit
) {
    override fun toString(): String = fileName
}

private val PreviewRemoteImageStub: RemoteImageContent = { _, _, modifier, _, _, _, _ ->
    val c = AppTheme.colors
    Box(
        modifier = modifier
            .background(Brush.linearGradient(listOf(c.surface2, c.accentSoft)))
            .border(1.dp, c.line),
        contentAlignment = Alignment.Center
    ) {
        AppIcon(AppIcons.Image, tint = c.muted, size = 24.dp)
    }
}

@Composable
private fun TabShellFrame(
    tab: Tab,
    alertsCount: Int = 3,
    messagesCount: Int = 2,
    nearbyDot: Boolean = true,
    showFab: Boolean = false,
    content: @Composable () -> Unit
) {
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth()) { content() }
            AppTabBar(
                selected = tab,
                alertsCount = alertsCount,
                messagesCount = messagesCount,
                nearbyDot = nearbyDot,
                onSelect = {}
            )
        }
        if (showFab) {
            ComposeFab(bottomPadding = 76.dp, onClick = {})
        }
    }
}

@Composable
private fun SheetOverlayFrame(content: @Composable () -> Unit) {
    val c = AppTheme.colors
    Box(Modifier.fillMaxSize()) {
        TabShellFrame(tab = Tab.HOME, showFab = true) {
            HomeScreen(sampleHomeState, HomeActions())
        }
        Box(Modifier.matchParentSize().background(c.scrim))
        AppBottomSheet { content() }
    }
}

private const val KEY_MAYA = "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"
private const val KEY_JON = "a1b2c3d4e5f60718293a4b5c6d7e8f9011223344556677889900aabbccddeeff"
private const val KEY_LINA = "b2c3d4e5f60718293a4b5c6d7e8f9011223344556677889900aabbccddeeff11"
private const val KEY_ANA = "c3d4e5f60718293a4b5c6d7e8f9011223344556677889900aabbccddeeff2233"
private const val KEY_BEN = "d4e5f60718293a4b5c6d7e8f9011223344556677889900aabbccddeeff334455"
private const val FAKE_KASPA_ADDR = "kaspa:qrx7w3n0ze5k8h2v6l4c9tq3pd0mxa7y2cg9fd2m4"

private val sampleQuoted = QuotedPostUi(
    id = "q1",
    pubkey = KEY_ANA,
    name = "Ana Lee",
    handle = "@ana",
    time = "3h",
    text = "Generator is running at the north gate until 9 PM if anyone needs phone charging.",
    pictureUrl = "preview://quote"
)

private val samplePosts = listOf(
    PostUi(
        id = "p1",
        pubkey = KEY_JON,
        name = "Jon Reyes",
        handle = "@jon",
        time = "18m",
        text = "Farmers market moved to the old rail yard today. Check details: https://example.invalid/market",
        pictures = listOf("preview://a", "preview://b"),
        replies = "5",
        reposts = "9",
        likes = "61",
        tipCount = "22",
        tipState = TipState.Ready,
        isNearby = true
    ),
    PostUi(
        id = "p2",
        pubkey = KEY_MAYA,
        name = "Maya Okafor",
        handle = "@maya",
        time = "2h",
        text = "Relay note via neighbour's phone — water station has plenty of supplies.",
        replies = "12",
        reposts = "6",
        likes = "48",
        liked = true,
        tipCount = "14",
        tipState = TipState.Handed,
        quotedPost = sampleQuoted
    ),
    PostUi(
        id = "p3",
        pubkey = KEY_BEN,
        name = "Ben Okoro",
        handle = "@ben",
        time = "4h",
        text = "Local mesh update from two blocks over.",
        replies = "1",
        reposts = "0",
        likes = "7",
        tipCount = "0",
        tipState = TipState.Own,
        status = PostStatus.SentViaNearby
    )
)

private val sampleHomeState = HomeUiState(
    avatarPubkey = KEY_MAYA,
    avatarName = "Maya Okafor",
    tab = FeedTab.Following,
    network = NetworkNote.Online,
    content = FeedContent.List,
    posts = samplePosts,
    circlesUnreadCount = 2
)

private val sampleCirclesState = CirclesFeedUiState(
    ownPubkey = KEY_MAYA,
    ownName = "Maya Okafor",
    ownAvatarUrl = null,
    circles = listOf(
        CircleChipUi("c1", "Trail Crew", unreadCount = 2, muted = false, memberCount = 5),
        CircleChipUi("c2", "Block 4", unreadCount = 0, muted = false, memberCount = 8),
        CircleChipUi("c3", "Family", unreadCount = 0, muted = true, memberCount = 4)
    ),
    selectedCircleId = "c1",
    selectedCircleName = "Trail Crew",
    selectedMemberCount = 5,
    selectedMuted = false,
    selectedMembers = listOf(
        CircleMemberUi(KEY_MAYA, "Maya Okafor", "@maya", null, isSelf = true, isNearbyNow = true),
        CircleMemberUi(KEY_ANA, "Ana Lee", "@ana", null, isSelf = false, isNearbyNow = true),
        CircleMemberUi(KEY_JON, "Jon Reyes", "@jon", null, isSelf = false, isNearbyNow = false)
    ),
    invites = listOf(
        CircleInviteUi("inv1", "Bike Co-op", KEY_BEN, "Ben Okoro", 4, "Weekend ride schedule")
    ),
    posts = listOf(
        CirclePostUi("cp1", KEY_ANA, "Ana Lee", "12m", "Meeting at the trailhead bench at 7:30 AM. Bringing extra batteries.", replyCount = 3),
        CirclePostUi("cp2", KEY_JON, "Jon Reyes", "1h", "Packed the first-aid kit and two water filters.", pictures = listOf("preview://trail"), replyCount = 1)
    )
)

private val sampleReplies = listOf(
    ReplyUi("r1", KEY_ANA, "Ana Lee", "@ana", "10m", "On my way with two extra power banks.", isNearby = true),
    ReplyUi("r2", KEY_MAYA, "Maya Okafor", "@maya", "now", "Save a charging spot for me.", status = "Queued offline")
)

private val sampleChatItems = listOf(
    ChatItem.Bubble("b1", mine = false, text = "Hey! Did the transaction show up yet? https://explorer.kaspa.org/txs/4dce7f0a"),
    ChatItem.Bubble("b2", mine = true, text = "Just sent it offline over nearby mesh — should land shortly.", status = DeliveryStatus.DELIVERED_NEARBY),
    ChatItem.Payment("p1", mine = true, counterpartFirstName = "Ana", amount = "1.00 KAS", state = PaymentState.HANDED_NEARBY),
    ChatItem.Payment("p2", mine = false, counterpartFirstName = "Ana", amount = "2.00 KAS", state = PaymentState.SIGNED_WAITING, checkedOnNetwork = false),
    ChatItem.Payment("p3", mine = false, counterpartFirstName = "Ana", amount = "5.00 KAS", state = PaymentState.CONFIRMED, checkedOnNetwork = true)
)

private val sampleChatState = ChatUiState(
    name = "Ana Lee",
    pubkey = KEY_ANA,
    nearbyNow = true,
    items = sampleChatItems,
    composerText = "Got it, thanks!",
    coinEnabled = true,
    photoEnabled = true
)

private val sampleActivity = listOf(
    ActivityRow("w1", "Received from Ana Lee", "5m", "+2.00", outgoing = false, state = PaymentState.CONFIRMED),
    ActivityRow("w2", "Tip to Jon Reyes", "1h", "−1.00", outgoing = true, state = PaymentState.CONFIRMED),
    ActivityRow("w3", "Sent to Lina Park", "Mon", "−3.00", outgoing = true, state = PaymentState.HANDED_NEARBY),
    ActivityRow("w4", "Tip to Ben Okoro", "Sun", "−0.50", outgoing = true, state = PaymentState.FAILED)
)

private val sampleTipState = TipUiState(
    kind = TipKind.TIP,
    name = "Ana Lee",
    pubkey = KEY_ANA,
    address = FAKE_KASPA_ADDR,
    selectedAmount = "5",
    fee = "~0.0001",
    balance = "42.50",
    smallestTip = "0.2",
    firstTipNote = true
)

private val sampleProfileHeader = ProfileHeader(
    pubkey = KEY_LINA,
    name = "Lina Park",
    handle = "@lina",
    bio = "Notes from the bus stop and the hill road. Fog most mornings.",
    postCount = 49,
    following = 128,
    followers = 301,
    nearbyNow = true
)

private val sampleWords = listOf(
    "orbit", "canvas", "timber", "lunar", "velvet", "harbor",
    "simple", "metal", "tiger", "frost", "unveil", "garden",
    "ribbon", "cactus", "motion", "silent", "oyster", "pledge",
    "window", "autumn", "gravity", "bundle", "kitten", "hollow"
)

private fun allSpecs(): List<ScreenPreviewSpec> = listOf(
    ScreenPreviewSpec("01_home_following_dark", true) {
        TabShellFrame(Tab.HOME, showFab = true) { HomeScreen(sampleHomeState, HomeActions()) }
    },
    ScreenPreviewSpec("02_home_following_light", false) {
        TabShellFrame(Tab.HOME, showFab = true) { HomeScreen(sampleHomeState, HomeActions()) }
    },
    ScreenPreviewSpec("03_home_offline_nearby_light", false) {
        TabShellFrame(Tab.HOME, showFab = true) {
            HomeScreen(sampleHomeState.copy(network = NetworkNote.OfflineNearby, newPostsCount = 3), HomeActions())
        }
    },
    ScreenPreviewSpec("04_home_circles_dark", true) {
        TabShellFrame(Tab.HOME, showFab = false) {
            HomeScreen(
                sampleHomeState.copy(tab = FeedTab.Circles),
                HomeActions(),
                circlesContent = { CirclesFeedView(sampleCirclesState, CirclesFeedActions()) }
            )
        }
    },
    ScreenPreviewSpec("05_home_circles_light", false) {
        TabShellFrame(Tab.HOME, showFab = false) {
            HomeScreen(
                sampleHomeState.copy(tab = FeedTab.Circles),
                HomeActions(),
                circlesContent = { CirclesFeedView(sampleCirclesState, CirclesFeedActions()) }
            )
        }
    },
    ScreenPreviewSpec("06_home_circles_empty_dark", true) {
        TabShellFrame(Tab.HOME, showFab = false) {
            HomeScreen(
                sampleHomeState.copy(tab = FeedTab.Circles, circlesUnreadCount = 0),
                HomeActions(),
                circlesContent = {
                    CirclesFeedView(
                        CirclesFeedUiState(ownPubkey = KEY_MAYA, ownName = "Maya Okafor", ownAvatarUrl = null),
                        CirclesFeedActions()
                    )
                }
            )
        }
    },
    ScreenPreviewSpec("07_thread_dark", true) {
        ThreadScreen(ThreadUiState(samplePosts[0], "2:14 PM · Nov 24", sampleReplies), ThreadActions())
    },
    ScreenPreviewSpec("08_thread_light", false) {
        ThreadScreen(ThreadUiState(samplePosts[0], "2:14 PM · Nov 24", sampleReplies, replyText = "On my way"), ThreadActions())
    },
    ScreenPreviewSpec("09_compose_dark", true) {
        ComposeScreen(
            ComposeUiState(
                avatarPubkey = KEY_MAYA,
                avatarName = "Maya Okafor",
                text = "Power is out on Elm St, posting via nearby.",
                note = ComposeNote.NearbyPhone,
                audienceOptions = listOf(
                    ComposeAudienceOption(null, "Everyone · Public"),
                    ComposeAudienceOption("c1", "Trail Crew", 5)
                )
            ),
            ComposeActions()
        )
    },
    ScreenPreviewSpec("10_compose_light", false) {
        ComposeScreen(
            ComposeUiState(
                avatarPubkey = KEY_MAYA,
                avatarName = "Maya Okafor",
                text = "Market day at the rail yard.",
                photos = listOf("preview://one", "preview://two"),
                audienceOptions = listOf(
                    ComposeAudienceOption(null, "Everyone · Public"),
                    ComposeAudienceOption("c1", "Trail Crew", 5)
                ),
                selectedCircleId = "c1"
            ),
            ComposeActions()
        )
    },
    ScreenPreviewSpec("11_search_empty_dark", true) {
        TabShellFrame(Tab.SEARCH) {
            SearchScreen(
                SearchUiState(
                    nearbyPeople = listOf(
                        SearchNearbyPerson(KEY_ANA, "Ana Lee", "Ana"),
                        SearchNearbyPerson(KEY_BEN, "Ben Okoro", "Ben")
                    ),
                    suggestions = listOf(
                        SearchSuggestion(KEY_LINA, "Lina Park", "Notes from the hill road", following = false),
                        SearchSuggestion(KEY_JON, "Jon Reyes", "Charging point volunteer", following = true)
                    ),
                    topics = listOf("#kaspa", "#mesh", "#market", "#solar")
                ),
                SearchActions()
            )
        }
    },
    ScreenPreviewSpec("12_search_empty_light", false) {
        TabShellFrame(Tab.SEARCH) {
            SearchScreen(
                SearchUiState(
                    nearbyPeople = listOf(
                        SearchNearbyPerson(KEY_ANA, "Ana Lee", "Ana"),
                        SearchNearbyPerson(KEY_BEN, "Ben Okoro", "Ben")
                    ),
                    suggestions = listOf(
                        SearchSuggestion(KEY_LINA, "Lina Park", "Notes from the hill road", following = false),
                        SearchSuggestion(KEY_JON, "Jon Reyes", "Charging point volunteer", following = true)
                    ),
                    topics = listOf("#kaspa", "#mesh", "#market", "#solar")
                ),
                SearchActions()
            )
        }
    },
    ScreenPreviewSpec("13_search_results_dark", true) {
        TabShellFrame(Tab.SEARCH) {
            SearchScreen(
                SearchUiState(
                    query = "market",
                    people = listOf(SearchPersonRow(KEY_JON, "Jon Reyes", "@jon")),
                    posts = listOf(SearchPostRow("sp1", "Jon Reyes", "@jon", "18m", "Farmers market moved to the old rail yard today."))
                ),
                SearchActions()
            )
        }
    },
    ScreenPreviewSpec("14_nearby_hub_dark", true) {
        TabShellFrame(Tab.NEARBY) {
            NearbyScreen(
                NearbyUiState(
                    status = NearbyStatus.OFFLINE_WITH_GATEWAY,
                    gatewayName = "Ana Lee",
                    peopleCount = 4,
                    people = listOf(
                        NearbyPerson(KEY_ANA, "Ana Lee", "Ana", verified = true),
                        NearbyPerson(KEY_BEN, "Ben Okoro", "Ben", verified = true),
                        NearbyPerson(KEY_JON, "Jon Reyes", "Jon"),
                        NearbyPerson(KEY_LINA, "Lina Park", "Lina")
                    ),
                    helpNearby = true
                ),
                NearbyActions(),
                headerTrailing = { Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { AppMark(size = 24.dp) } }
            )
        }
    },
    ScreenPreviewSpec("15_nearby_hub_light", false) {
        TabShellFrame(Tab.NEARBY) {
            NearbyScreen(
                NearbyUiState(
                    status = NearbyStatus.ONLINE,
                    peopleCount = 4,
                    people = listOf(
                        NearbyPerson(KEY_ANA, "Ana Lee", "Ana", verified = true),
                        NearbyPerson(KEY_BEN, "Ben Okoro", "Ben", verified = true),
                        NearbyPerson(KEY_JON, "Jon Reyes", "Jon"),
                        NearbyPerson(KEY_LINA, "Lina Park", "Lina")
                    ),
                    helpNearby = false
                ),
                NearbyActions(),
                headerTrailing = { Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { AppMark(size = 24.dp) } }
            )
        }
    },
    ScreenPreviewSpec("16_nearby_setup_dark", true) {
        TabShellFrame(Tab.NEARBY) { NearbySetupScreen(NearbySetupUiState(), NearbySetupActions()) }
    },
    ScreenPreviewSpec("17_nearby_setup_light", false) {
        TabShellFrame(Tab.NEARBY) { NearbySetupScreen(NearbySetupUiState(), NearbySetupActions()) }
    },
    ScreenPreviewSpec("18_alerts_dark", true) {
        TabShellFrame(Tab.ALERTS) {
            AlertsScreen(
                AlertsUiState(
                    AlertsTab.ALL,
                    listOf(
                        AlertRow("a1", KEY_ANA, "Ana Lee", AlertKind.TIP, "tipped you 2 \$KAS", sub = "on “Farmers market moved…”", time = "5m", unread = true, checkedOnNetwork = true),
                        AlertRow("a2", KEY_BEN, "Ben Okoro", AlertKind.REPLY, "replied to you", sub = "“Bringing a spare battery.”", time = "20m", unread = true),
                        AlertRow("a3", KEY_JON, "Jon Reyes", AlertKind.LIKE, "and 3 others liked your post", sub = "“Water station…”", time = "1h"),
                        AlertRow("a4", KEY_LINA, "Lina Park", AlertKind.FOLLOW, "followed you", time = "3h")
                    )
                ),
                AlertsActions()
            )
        }
    },
    ScreenPreviewSpec("19_alerts_light", false) {
        TabShellFrame(Tab.ALERTS) {
            AlertsScreen(
                AlertsUiState(
                    AlertsTab.ALL,
                    listOf(
                        AlertRow("a1", KEY_ANA, "Ana Lee", AlertKind.TIP, "tipped you 2 \$KAS", sub = "on “Farmers market moved…”", time = "5m", unread = true, checkedOnNetwork = true),
                        AlertRow("a2", KEY_BEN, "Ben Okoro", AlertKind.REPLY, "replied to you", sub = "“Bringing a spare battery.”", time = "20m", unread = true),
                        AlertRow("a3", KEY_JON, "Jon Reyes", AlertKind.LIKE, "and 3 others liked your post", sub = "“Water station…”", time = "1h"),
                        AlertRow("a4", KEY_LINA, "Lina Park", AlertKind.FOLLOW, "followed you", time = "3h")
                    )
                ),
                AlertsActions()
            )
        }
    },
    ScreenPreviewSpec("20_messages_dark", true) {
        TabShellFrame(Tab.MESSAGES) {
            MessagesScreen(
                MessagesUiState(
                    requestCount = 2,
                    conversations = listOf(
                        ConversationRow("m1", KEY_ANA, "Ana Lee", "Thanks for the tip!", "2m", unread = true),
                        ConversationRow("m2", KEY_BEN, "Ben Okoro", "See you at the rail yard", "1h"),
                        ConversationRow("m3", KEY_JON, "Jon Reyes", "You sent 3 \$KAS", "Mon"),
                        ConversationRow("m4", KEY_LINA, "Lina Park", "Received 5 \$KAS", "Sun")
                    )
                ),
                MessagesActions()
            )
        }
    },
    ScreenPreviewSpec("21_messages_light", false) {
        TabShellFrame(Tab.MESSAGES) {
            MessagesScreen(
                MessagesUiState(
                    requestCount = 2,
                    conversations = listOf(
                        ConversationRow("m1", KEY_ANA, "Ana Lee", "Thanks for the tip!", "2m", unread = true),
                        ConversationRow("m2", KEY_BEN, "Ben Okoro", "See you at the rail yard", "1h"),
                        ConversationRow("m3", KEY_JON, "Jon Reyes", "You sent 3 \$KAS", "Mon"),
                        ConversationRow("m4", KEY_LINA, "Lina Park", "Received 5 \$KAS", "Sun")
                    )
                ),
                MessagesActions()
            )
        }
    },
    ScreenPreviewSpec("22_requests_dark", true) {
        RequestsScreen(
            RequestsUiState(
                listOf(
                    MessageRequestRow("rq1", KEY_BEN, "Ben Okoro", "@ben", "Hi, can I bring a second generator to the charging station?"),
                    MessageRequestRow("rq2", KEY_LINA, "Lina Park", "@lina", "Saw your note about the water point. Open tomorrow?")
                )
            ),
            RequestsActions()
        )
    },
    ScreenPreviewSpec("23_requests_light", false) {
        RequestsScreen(
            RequestsUiState(
                listOf(
                    MessageRequestRow("rq1", KEY_BEN, "Ben Okoro", "@ben", "Hi, can I bring a second generator to the charging station?"),
                    MessageRequestRow("rq2", KEY_LINA, "Lina Park", "@lina", "Saw your note about the water point. Open tomorrow?")
                )
            ),
            RequestsActions()
        )
    },
    ScreenPreviewSpec("24_chat_dark", true) { ChatScreen(sampleChatState, ChatActions()) },
    ScreenPreviewSpec("25_chat_light", false) { ChatScreen(sampleChatState, ChatActions()) },
    ScreenPreviewSpec("26_wallet_dark", true) {
        WalletScreen(
            WalletUiState(
                balance = "42.50",
                totalUsdText = "$32.40",
                assets = listOf(
                    app.kyrn.ui.screens.wallet.WalletAssetRow(app.kyrn.wallet.AssetId.USDC_BASE, "25.00 USDC", "$25.00", null),
                    app.kyrn.ui.screens.wallet.WalletAssetRow(app.kyrn.wallet.AssetId.KAS, "42.50 KAS", "$5.10", null),
                    app.kyrn.ui.screens.wallet.WalletAssetRow(app.kyrn.wallet.AssetId.ETH_BASE, "0.0008 ETH", "$2.30", null)
                ),
                offline = true,
                offlineMinutes = 8,
                showBackupBanner = true,
                profileBanner = WalletProfileBanner.DifferentWallet("kaspa:qr…9fd2m4"),
                activity = sampleActivity
            ),
            WalletActions()
        )
    },
    ScreenPreviewSpec("27_wallet_light", false) {
        WalletScreen(
            WalletUiState(
                balance = "42.50",
                totalUsdText = "$32.40",
                assets = listOf(
                    app.kyrn.ui.screens.wallet.WalletAssetRow(app.kyrn.wallet.AssetId.USDC_BASE, "25.00 USDC", "$25.00", null),
                    app.kyrn.ui.screens.wallet.WalletAssetRow(app.kyrn.wallet.AssetId.KAS, "42.50 KAS", "$5.10", null),
                    app.kyrn.ui.screens.wallet.WalletAssetRow(app.kyrn.wallet.AssetId.ETH_BASE, "0.0008 ETH", "$2.30", null)
                ),
                showBackupBanner = true,
                activity = sampleActivity
            ),
            WalletActions()
        )
    },
    ScreenPreviewSpec("28_send_dark", true) {
        SendScreen(
            SendUiState(
                toText = "Ana Lee",
                recents = listOf(SendRecent(KEY_ANA, "Ana Lee", "Ana"), SendRecent(KEY_BEN, "Ben Okoro", "Ben")),
                amountText = "5",
                fee = "~0.0001",
                balance = "42.50",
                reviewEnabled = true
            ),
            SendActions()
        )
    },
    ScreenPreviewSpec("29_send_light", false) {
        SendScreen(
            SendUiState(
                toText = "Ana Lee",
                recents = listOf(SendRecent(KEY_ANA, "Ana Lee", "Ana"), SendRecent(KEY_BEN, "Ben Okoro", "Ben")),
                amountText = "5",
                fee = "~0.0001",
                balance = "42.50",
                reviewEnabled = true
            ),
            SendActions()
        )
    },
    ScreenPreviewSpec("30_tip_sheet_dark", true) {
        SheetOverlayFrame {
            TipSheet(
                sampleTipState.copy(
                    kind = TipKind.SEND_IN_CHAT,
                    firstTipNote = false,
                    offline = OfflineNote.HANDED_NEARBY
                ),
                TipActions()
            )
        }
    },
    ScreenPreviewSpec("31_tip_sheet_light", false) {
        SheetOverlayFrame { TipSheet(sampleTipState, TipActions()) }
    },
    ScreenPreviewSpec("32_tip_short_light", false) {
        SheetOverlayFrame {
            TipSheet(sampleTipState.copy(selectedAmount = "50", balance = "3.00", enough = false), TipActions())
        }
    },
    ScreenPreviewSpec("33_review_sheet_dark", true) {
        SheetOverlayFrame {
            ReviewSheet(ReviewUiState("5", "Ana Lee", FAKE_KASPA_ADDR, "~0.0001", "5.00", offline = OfflineNote.HANDED_NEARBY), ReviewActions())
        }
    },
    ScreenPreviewSpec("34_review_sheet_light", false) {
        SheetOverlayFrame {
            ReviewSheet(ReviewUiState("5", "Ana Lee", FAKE_KASPA_ADDR, "~0.0001", "5.00"), ReviewActions())
        }
    },
    ScreenPreviewSpec("35_receive_sheet_dark", true) {
        SheetOverlayFrame {
            ReceiveSheet(
                ReceiveUiState(
                    address = "0x71C7656EC7ab88b098defB751B7401B5f6d8976F",
                    network = app.kyrn.ui.screens.wallet.ReceiveNetwork.BASE,
                    showNetworkPicker = true
                ),
                ReceiveActions()
            )
        }
    },
    ScreenPreviewSpec("36_receive_sheet_light", false) {
        SheetOverlayFrame {
            ReceiveSheet(
                ReceiveUiState(
                    address = "0x71C7656EC7ab88b098defB751B7401B5f6d8976F",
                    network = app.kyrn.ui.screens.wallet.ReceiveNetwork.BASE,
                    showNetworkPicker = true
                ),
                ReceiveActions()
            )
        }
    },
    ScreenPreviewSpec("37_payment_detail_dark", true) {
        SheetOverlayFrame {
            PaymentDetailSheet(
                PaymentDetailUiState(
                    title = "From Ana Lee",
                    amountLabel = "+2.00",
                    outgoing = false,
                    state = PaymentState.SIGNED_WAITING,
                    txId = "4dce7f…91a2",
                    statusNote = "Received offline",
                    verifiedOnNetwork = false
                ),
                PaymentDetailActions()
            )
        }
    },
    ScreenPreviewSpec("38_payment_detail_light", false) {
        SheetOverlayFrame {
            PaymentDetailSheet(
                PaymentDetailUiState(
                    title = "Tip to Jon Reyes",
                    amountLabel = "−1.00",
                    outgoing = true,
                    state = PaymentState.CONFIRMED,
                    txId = "4f9c12…a21e"
                ),
                PaymentDetailActions()
            )
        }
    },
    ScreenPreviewSpec("39_profile_dark", true) {
        ProfileScreen(ProfileUiState(sampleProfileHeader, items = listOf(samplePosts[0])), ProfileActions())
    },
    ScreenPreviewSpec("40_profile_light", false) {
        ProfileScreen(ProfileUiState(sampleProfileHeader, isFollowing = true, items = listOf(samplePosts[0])), ProfileActions())
    },
    ScreenPreviewSpec("41_own_profile_dark", true) {
        OwnProfileScreen(
            OwnProfileUiState(sampleProfileHeader.copy(name = "Maya Okafor", handle = "@maya"), npub = "npub1x7q…k3q9", items = listOf(samplePosts[1])),
            OwnProfileActions()
        )
    },
    ScreenPreviewSpec("42_edit_profile_dark", true) {
        EditProfileScreen(
            EditProfileUiState(
                avatarPubkey = KEY_MAYA,
                avatarName = "Maya Okafor",
                name = "Maya Okafor",
                about = "Water, power and the farmers market.",
                walletAddress = "kaspa:qrx7w3…9fd2m4"
            ),
            EditProfileActions()
        )
    },
    ScreenPreviewSpec("43_settings_dark", true) {
        SettingsScreen(SettingsUiState(themeIndex = 1, loadPictures = true, useTor = false, helpNearby = true), SettingsActions())
    },
    ScreenPreviewSpec("44_settings_light", false) {
        SettingsScreen(SettingsUiState(themeIndex = 2, loadPictures = true, useTor = true, helpNearby = false), SettingsActions())
    },
    ScreenPreviewSpec("45_backup_dark", true) {
        BackupScreen(BackupUiState("correct horse", "correct horse"), BackupActions())
    },
    ScreenPreviewSpec("46_recovery_words_dark", true) {
        RecoveryWordsScreen(RecoveryWordsUiState(sampleWords), RecoveryWordsActions())
    },
    ScreenPreviewSpec("47_recovery_gate_dark", true) {
        SheetOverlayFrame { RecoveryWordsGateSheet(RecoveryWordsGateUiState(), RecoveryWordsGateActions()) }
    },
    ScreenPreviewSpec("48_remove_account_dark", true) {
        SheetOverlayFrame { RemoveAccountSheet(RemoveAccountUiState("42.50"), RemoveAccountActions()) }
    },
    ScreenPreviewSpec("49_new_circle_dark", true) {
        NewCircleScreen(
            NewCircleUiState(
                name = "Trail Crew",
                selectedPubkeys = setOf(KEY_ANA, KEY_JON),
                nearbyContacts = listOf(CircleCandidateUi(KEY_ANA, "Ana Lee", "@ana", null, isNearbyNow = true)),
                followingContacts = listOf(
                    CircleCandidateUi(KEY_JON, "Jon Reyes", "@jon", null),
                    CircleCandidateUi(KEY_LINA, "Lina Park", "@lina", null)
                )
            ),
            NewCircleActions()
        )
    },
    ScreenPreviewSpec("50_circle_thread_dark", true) {
        CircleThreadScreen(
            CircleThreadUiState(
                circleName = "Trail Crew",
                parentPost = sampleCirclesState.posts[0],
                parentTimestamp = "2:14 PM · Nov 24",
                replies = listOf(
                    CircleReplyUi("cr1", KEY_JON, "Jon Reyes", "5m", "I can bring an extra headlamp."),
                    CircleReplyUi("cr2", KEY_MAYA, "Maya Okafor", "2m", "See everyone at the trailhead.")
                ),
                replyText = "Count me in"
            ),
            CircleThreadActions()
        )
    },
    ScreenPreviewSpec("51_side_menu_dark", true) {
        Box(Modifier.fillMaxSize()) {
            TabShellFrame(Tab.HOME, showFab = true) { HomeScreen(sampleHomeState, HomeActions()) }
            SideMenu(
                visible = true,
                state = SideMenuState(KEY_MAYA, "Maya Okafor", "@maya", 128, "301", "42.50", backupPending = true),
                onClose = {}, onProfile = {}, onWallet = {}, onBackup = {}, onSettings = {}
            )
        }
    },
    ScreenPreviewSpec("52_side_menu_light", false) {
        Box(Modifier.fillMaxSize()) {
            TabShellFrame(Tab.HOME, showFab = true) { HomeScreen(sampleHomeState, HomeActions()) }
            SideMenu(
                visible = true,
                state = SideMenuState(KEY_MAYA, "Maya Okafor", "@maya", 128, "301", "42.50", backupPending = true),
                onClose = {}, onProfile = {}, onWallet = {}, onBackup = {}, onSettings = {}
            )
        }
    },
    ScreenPreviewSpec("53_welcome_intro_dark", true) {
        IntroStepContent(onGetStarted = {}, onHaveAccount = {})
    },
    ScreenPreviewSpec("54_welcome_intro_light", false) {
        IntroStepContent(onGetStarted = {}, onHaveAccount = {})
    },
    ScreenPreviewSpec("57_home_for_you_dark", true) {
        TabShellFrame(Tab.HOME, showFab = true) {
            HomeScreen(
                sampleHomeState.copy(
                    tab = FeedTab.ForYou,
                    posts = samplePosts.mapIndexed { idx, p ->
                        p.copy(
                            text = if (idx == 0) "${p.text} #kaspa #mesh" else p.text,
                            showLessOption = true,
                            followedTopics = setOf("kaspa")
                        )
                    }
                ),
                HomeActions()
            )
        }
    },
    ScreenPreviewSpec("58_home_for_you_light", false) {
        TabShellFrame(Tab.HOME, showFab = true) {
            HomeScreen(
                sampleHomeState.copy(
                    tab = FeedTab.ForYou,
                    posts = samplePosts.mapIndexed { idx, p ->
                        p.copy(
                            text = if (idx == 0) "${p.text} #kaspa #mesh" else p.text,
                            showLessOption = true,
                            followedTopics = setOf("kaspa")
                        )
                    }
                ),
                HomeActions()
            )
        }
    },
    ScreenPreviewSpec("59_post_more_sheet_dark", true) {
        SheetOverlayFrame {
            app.kyrn.ui.screens.post.PostMoreSheetContent(
                postTopics = listOf("kaspa", "mesh"),
                followedTopics = setOf("kaspa"),
                onShowLessAuthor = {},
                onToggleFollowTopic = {},
                onShowLessTopic = {}
            )
        }
    },
    ScreenPreviewSpec("60_post_more_sheet_light", false) {
        SheetOverlayFrame {
            app.kyrn.ui.screens.post.PostMoreSheetContent(
                postTopics = listOf("kaspa", "mesh"),
                followedTopics = setOf("kaspa"),
                onShowLessAuthor = {},
                onToggleFollowTopic = {},
                onShowLessTopic = {}
            )
        }
    },
    ScreenPreviewSpec("61_nearby_offline_alone_dark", true) {
        TabShellFrame(Tab.NEARBY) {
            NearbyScreen(
                NearbyUiState(
                    status = NearbyStatus.OFFLINE_ALONE,
                    peopleCount = 0,
                    people = emptyList()
                ),
                NearbyActions(),
                headerTrailing = { Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { AppMark(size = 24.dp) } }
            )
        }
    },
    ScreenPreviewSpec("62_nearby_online_helping_light", false) {
        TabShellFrame(Tab.NEARBY) {
            NearbyScreen(
                NearbyUiState(
                    status = NearbyStatus.ONLINE_HELPING,
                    helpingCount = 2,
                    peopleCount = 2,
                    people = listOf(
                        NearbyPerson(KEY_ANA, "Ana Lee", "Ana", verified = true),
                        NearbyPerson(KEY_BEN, "Ben Okoro", "Ben", verified = true)
                    ),
                    helpNearby = true
                ),
                NearbyActions(),
                headerTrailing = { Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { AppMark(size = 24.dp) } }
            )
        }
    },
    ScreenPreviewSpec("63_nearby_bluetooth_off_dark", true) {
        TabShellFrame(Tab.NEARBY) {
            NearbyScreen(
                NearbyUiState(
                    status = NearbyStatus.ONLINE,
                    radio = app.kyrn.shell.NearbyRadioState.BLUETOOTH_OFF
                ),
                NearbyActions(),
                headerTrailing = { Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { AppMark(size = 24.dp) } }
            )
        }
    }
)
