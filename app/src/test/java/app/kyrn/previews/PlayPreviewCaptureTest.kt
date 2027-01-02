package app.kyrn.previews

import android.app.Application
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameTransport
import app.kyrn.play.impostor.ImpostorClue
import app.kyrn.play.impostor.ImpostorEngine
import app.kyrn.play.impostor.ImpostorPhase
import app.kyrn.play.impostor.ImpostorPrivateRole
import app.kyrn.play.impostor.ImpostorRole
import app.kyrn.play.impostor.ImpostorState
import app.kyrn.shell.AppTheme
import app.kyrn.shell.NearbyRadioState
import app.kyrn.shell.ShellThemeFor
import app.kyrn.shell.SideMenu
import app.kyrn.shell.SideMenuState
import app.kyrn.ui.screens.chat.ChatActions
import app.kyrn.ui.screens.chat.ChatItem
import app.kyrn.ui.screens.chat.ChatScreen
import app.kyrn.ui.screens.chat.ChatUiState
import app.kyrn.ui.screens.chat.DeliveryStatus
import app.kyrn.ui.screens.circles.CircleChipUi
import app.kyrn.ui.screens.circles.CirclePostUi
import app.kyrn.ui.screens.circles.CirclesFeedActions
import app.kyrn.ui.screens.circles.CirclesFeedUiState
import app.kyrn.ui.screens.circles.CirclesFeedView
import app.kyrn.ui.screens.common.LocalRemoteImage
import app.kyrn.ui.screens.common.RemoteImageContent
import app.kyrn.ui.screens.home.FeedContent
import app.kyrn.ui.screens.home.FeedTab
import app.kyrn.ui.screens.home.HomeActions
import app.kyrn.ui.screens.home.HomeScreen
import app.kyrn.ui.screens.home.HomeUiState
import app.kyrn.ui.screens.home.NetworkNote
import app.kyrn.ui.screens.post.PostUi
import app.kyrn.ui.screens.nearby.NearbyActions
import app.kyrn.ui.screens.nearby.NearbyPerson
import app.kyrn.ui.screens.nearby.NearbyScreen
import app.kyrn.ui.screens.nearby.NearbySetupActions
import app.kyrn.ui.screens.nearby.NearbySetupScreen
import app.kyrn.ui.screens.nearby.NearbySetupUiState
import app.kyrn.ui.screens.nearby.NearbyStatus
import app.kyrn.ui.screens.nearby.NearbyUiState
import app.kyrn.ui.screens.play.ImpostorScreen
import app.kyrn.ui.screens.play.LudoScreen
import app.kyrn.ui.screens.play.PlayDmPeer
import app.kyrn.ui.screens.play.PlayHubScreen
import app.kyrn.ui.screens.play.Pool8Screen
import app.kyrn.ui.screens.play.Wild8sScreen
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
class PlayPreviewCaptureTest(private val spec: PlayPreviewSpec) {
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
    fun renderPlayPreview() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ShellThemeFor(dark = spec.dark, applyToWindow = false) {
                CompositionLocalProvider(LocalRemoteImage provides NoOpRemoteImage) {
                    Box(
                        Modifier
                            .size(390.dp, 844.dp)
                            .background(AppTheme.colors.bg)
                            .testTag("play-preview-root")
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

        val outDir = File("build/outputs/play-previews").apply { mkdirs() }
        val outFile = File(outDir, "${spec.fileName}.png")
        FileOutputStream(outFile).use { stream ->
            assertTrue("Failed to compress ${spec.fileName}", bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
        }
        assertTrue("Missing or empty output file ${outFile.path}", outFile.isFile && outFile.length() > 1024L)
    }

    private fun capturePreviewBitmap(): Bitmap {
        val fromCompose = runCatching {
            composeRule.onNodeWithTag("play-preview-root", useUnmergedTree = true)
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

    data class PlayPreviewSpec(
        val fileName: String,
        val dark: Boolean = true,
        val content: @Composable () -> Unit
    ) {
        override fun toString(): String = fileName
    }

    companion object {
        private val NoOpRemoteImage: RemoteImageContent = { _, _, _, _, _, _, _ -> }
        private val PK_ME = "a".repeat(64)
        private val PK_P2 = "b".repeat(64)
        private val PK_P3 = "c".repeat(64)
        private val PK_P4 = "d".repeat(64)
        private val SID_1 = "1".repeat(32)
        private val SID_2 = "2".repeat(32)

        private val sampleNames = mapOf(
            PK_ME to "Maya",
            PK_P2 to "Liam",
            PK_P3 to "Sora",
            PK_P4 to "Noah"
        )
        private val resolveName: (String) -> String = { pk -> sampleNames[pk] ?: pk.take(8) }

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun specs(): List<Array<Any>> {
            val sampleSessions = listOf(
                GameSession(
                    sessionId = SID_1,
                    ownerPubkey = PK_ME,
                    game = GameKind.IMPOSTOR,
                    transport = GameTransport.NEARBY_BLE,
                    hostPubkey = PK_ME,
                    players = listOf(PK_ME, PK_P2, PK_P3, PK_P4),
                    status = GameSessionStatus.ACTIVE,
                    lastSeqByPlayer = emptyMap(),
                    createdAtSec = 1_700_000_000L,
                    updatedAtSec = 1_700_000_010L
                ),
                GameSession(
                    sessionId = SID_2,
                    ownerPubkey = PK_ME,
                    game = GameKind.POOL_8,
                    transport = GameTransport.DIRECT_MESSAGE,
                    channelId = PK_P2,
                    hostPubkey = PK_ME,
                    players = listOf(PK_ME, PK_P2),
                    status = GameSessionStatus.LOBBY,
                    lastSeqByPlayer = emptyMap(),
                    createdAtSec = 1_700_000_000L,
                    updatedAtSec = 1_700_000_020L
                )
            )
            val dmPeers = listOf(
                PlayDmPeer(PK_P2, "Liam"),
                PlayDmPeer(PK_P3, "Sora")
            )

            val impostorState = ImpostorState(
                round = 1,
                phase = ImpostorPhase.CLUES,
                deckId = "everyday",
                impostorCount = 1,
                dealHash = "e".repeat(64),
                clueOrder = listOf(PK_P2, PK_P3, PK_ME, PK_P4),
                clues = listOf(
                    ImpostorClue(PK_P2, "Rainy day"),
                    ImpostorClue(PK_P3, "Canopy")
                )
            )
            val impostorSession = sampleSessions[0].copy(
                stateJson = ImpostorEngine.encodeState(impostorState)
            )
            val impostorRole = ImpostorPrivateRole(
                sessionId = SID_1,
                round = 1,
                role = ImpostorRole.CREW,
                deckId = "everyday",
                wordIndex = 0
            )

            val all = listOf(
                PlayPreviewSpec("play_01_hub_ready") {
                    PlayHubScreen(
                        sessions = sampleSessions,
                        selectedGame = GameKind.POOL_8,
                        onSelectGame = {},
                        onStartNearbyLobby = {},
                        onBack = {},
                        radioState = NearbyRadioState.READY,
                        eligibleDmPeers = dmPeers
                    )
                },
                PlayPreviewSpec("play_02_hub_bt_off") {
                    PlayHubScreen(
                        sessions = emptyList(),
                        selectedGame = GameKind.IMPOSTOR,
                        onSelectGame = {},
                        onStartNearbyLobby = {},
                        onBack = {},
                        radioState = NearbyRadioState.BLUETOOTH_OFF
                    )
                },
                PlayPreviewSpec("play_03_impostor_clues") {
                    ImpostorScreen(
                        session = impostorSession,
                        ownerPubkey = PK_ME,
                        privateRole = impostorRole,
                        hasHostSecretForRound = true,
                        playerName = resolveName,
                        busy = false,
                        onJoin = {},
                        onStartAndDeal = { _, _ -> },
                        onSubmitClue = {},
                        onVote = {},
                        onReveal = {},
                        onNextRound = {},
                        onLeave = {},
                        onBack = {}
                    )
                },
                PlayPreviewSpec("play_04_pool8_table") {
                    Pool8Screen(
                        isBotMode = true,
                        session = null,
                        ownerPubkey = PK_ME,
                        playerName = resolveName,
                        busy = false,
                        onJoin = {},
                        onStartMatch = {},
                        onSubmitShot = {},
                        onLeave = {},
                        onBack = {}
                    )
                },
                PlayPreviewSpec("play_05_wild8s_table") {
                    Wild8sScreen(
                        isBotMode = true,
                        session = null,
                        ownerPubkey = PK_ME,
                        privateHand = null,
                        playerName = resolveName,
                        busy = false,
                        onJoin = {},
                        onStartAndDeal = {},
                        onPlayCard = { _, _, _ -> },
                        onDraw = {},
                        onCatch = {},
                        onNextRound = {},
                        onLeave = {},
                        onBack = {}
                    )
                },
                PlayPreviewSpec("play_06_ludo_board") {
                    LudoScreen(
                        isBotMode = true,
                        session = null,
                        ownerPubkey = PK_ME,
                        playerName = resolveName,
                        busy = false,
                        onJoin = {},
                        onStartMatch = {},
                        onCommitDice = {},
                        onRevealDice = {},
                        onMoveToken = {},
                        onPass = {},
                        onLeave = {},
                        onBack = {}
                    )
                },
                PlayPreviewSpec("play_07_entry_sidemenu") {
                    Box(Modifier.fillMaxSize()) {
                        SideMenu(
                            visible = true,
                            state = SideMenuState(
                                avatarPubkey = PK_ME,
                                name = "Maya",
                                handle = "@maya",
                                followingCount = 28,
                                followersText = "114",
                                balanceText = "12.50 USDC",
                                backupPending = false
                            ),
                            onClose = {},
                            onProfile = {},
                            onWallet = {},
                            onPlay = {},
                            onBackup = {},
                            onSettings = {}
                        )
                    }
                },
                PlayPreviewSpec("play_08_entry_nearby_setup") {
                    NearbySetupScreen(
                        state = NearbySetupUiState(),
                        on = NearbySetupActions()
                    )
                },
                PlayPreviewSpec("play_09_entry_nearby_ready") {
                    NearbyScreen(
                        state = NearbyUiState(
                            radio = NearbyRadioState.READY,
                            status = NearbyStatus.ONLINE,
                            peopleCount = 2,
                            people = listOf(
                                NearbyPerson(pubkey = PK_P2, name = "Liam", shortName = "Liam", verified = true),
                                NearbyPerson(pubkey = PK_P3, name = "Sora", shortName = "Sora", verified = false)
                            )
                        ),
                        on = NearbyActions()
                    )
                },
                PlayPreviewSpec("play_10_entry_dm_chat") {
                    ChatScreen(
                        state = ChatUiState(
                            name = "Liam",
                            pubkey = PK_P2,
                            accountPubkey = PK_ME,
                            nearbyNow = true,
                            playVisible = true,
                            coinEnabled = true,
                            photoEnabled = true,
                            items = listOf(
                                ChatItem.Bubble(id = "m1", mine = false, text = "Up for a quick game of 8-Ball?"),
                                ChatItem.Bubble(id = "m2", mine = true, text = "Sure, starting a match now!", status = DeliveryStatus.DELIVERED)
                            )
                        ),
                        on = ChatActions()
                    )
                },
                PlayPreviewSpec("play_11_entry_circles") {
                    CirclesFeedView(
                        state = CirclesFeedUiState(
                            ownPubkey = PK_ME,
                            ownName = "Maya",
                            ownAvatarUrl = null,
                            circles = listOf(
                                CircleChipUi(circleId = "c1", name = "Weekend Crew", unreadCount = 0, muted = false, memberCount = 5),
                                CircleChipUi(circleId = "c2", name = "Family", unreadCount = 2, muted = false, memberCount = 4)
                            ),
                            selectedCircleId = "c1",
                            selectedCircleName = "Weekend Crew",
                            selectedMemberCount = 5,
                            posts = listOf(
                                CirclePostUi(
                                    id = "p1",
                                    pubkey = PK_P2,
                                    name = "Liam",
                                    time = "2m",
                                    text = "Ready for Impostor tonight?",
                                    replyCount = 2
                                )
                            )
                        ),
                        on = CirclesFeedActions()
                    )
                },
                PlayPreviewSpec("play_12_entry_home") {
                    HomeScreen(
                        state = HomeUiState(
                            avatarPubkey = PK_ME,
                            avatarName = "Maya",
                            tab = FeedTab.Following,
                            network = NetworkNote.Online,
                            content = FeedContent.List,
                            circlesUnreadCount = 2,
                            posts = listOf(
                                PostUi(
                                    id = "hp1",
                                    pubkey = PK_P2,
                                    name = "Liam",
                                    handle = "@liam",
                                    time = "5m",
                                    text = "Just landed — testing offline Bluetooth sync on the train."
                                ),
                                PostUi(
                                    id = "hp2",
                                    pubkey = PK_P3,
                                    name = "Sora",
                                    handle = "@sora",
                                    time = "18m",
                                    text = "Clean feed, zero ads, instant private Circles."
                                )
                            )
                        ),
                        on = HomeActions()
                    )
                }
            )
            return all.map { arrayOf(it) }
        }
    }
}
