package app.kyrn.shell

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class Tab { HOME, SEARCH, NEARBY, MESSAGES, ALERTS }

enum class Overlay {
    EDIT_PROFILE,
    BACKUP,
    WALLET,
    SEND,
    RECOVERY_WORDS,
    SETTINGS,
    PROFILE_VIEWER,
    MY_PROFILE,
    COMPOSE_POST,
    THREAD,
    CHAT,
    REQUESTS,
    NEW_CIRCLE,
    CIRCLE_THREAD,
    PLAY
}

data class SendPrefill(
    val toAddress: String,
    val amountText: String,
    val recipientName: String? = null
)

enum class WelcomeStep { INTRO, NAME, IMPORT }

object WelcomeLogic {
    fun visible(accountLoaded: Boolean, hasAccount: Boolean, forced: Boolean): Boolean =
        forced || (accountLoaded && !hasAccount)

    fun back(step: WelcomeStep): WelcomeStep? =
        if (step != WelcomeStep.INTRO) WelcomeStep.INTRO else null
}

data class NavSnapshot(
    val tab: Tab,
    val overlay: Overlay?,
    val viewerKey: String?,
    val threadPostId: String?,
    val replyToPostId: String?,
    val chatAlias: String? = null,
    val sendPrefill: SendPrefill? = null,
    val circleId: String? = null,
    val circlePostId: String? = null,
    val composeInitialText: String? = null,
    val playPeerPubkey: String? = null,
    val playCircleId: String? = null
)

object ShellNavigator {
    private const val MAX_BACK_STACK = 24

    var tab by mutableStateOf(Tab.HOME)
        private set
    var overlay by mutableStateOf<Overlay?>(null)
        private set
    var drawerOpen by mutableStateOf(false)

    var welcomeStep by mutableStateOf(WelcomeStep.INTRO)
        private set

    var welcomeForced by mutableStateOf(false)
        private set

    var welcomeVisible by mutableStateOf(false)
    var panicRequested by mutableStateOf(false)
        private set

    var viewerKey by mutableStateOf<String?>(null)
        private set

    var threadPostId by mutableStateOf<String?>(null)
        private set

    var replyToPostId by mutableStateOf<String?>(null)
        private set

    var composeInitialText by mutableStateOf<String?>(null)
        private set

    var chatAlias by mutableStateOf<String?>(null)
        private set

    var sendPrefill by mutableStateOf<SendPrefill?>(null)
        private set

    var circleId by mutableStateOf<String?>(null)
        private set

    var circlePostId by mutableStateOf<String?>(null)
        private set

    var playPeerPubkey by mutableStateOf<String?>(null)
        private set

    var playCircleId by mutableStateOf<String?>(null)
        private set

    private val backStack = mutableStateListOf<NavSnapshot>()

    val canGoBack: Boolean
        get() = welcomeBackAvailable() || drawerOpen || overlay != null || backStack.isNotEmpty() || tab != Tab.HOME

    var onNearbyOpened: (() -> Unit)? = null

    var onStartNostrDm: ((String) -> Unit)? = null

    private fun welcomeBackAvailable() = welcomeVisible && (welcomeStep != WelcomeStep.INTRO || welcomeForced)

    fun goToWelcomeStep(step: WelcomeStep) {
        welcomeStep = step
    }

    fun openWelcome(step: WelcomeStep) {
        drawerOpen = false
        welcomeForced = true
        welcomeStep = step
    }

    fun closeWelcome() {
        welcomeForced = false
        welcomeStep = WelcomeStep.INTRO
        playPeerPubkey = null
        playCircleId = null
    }

    private fun currentSnapshot() = NavSnapshot(
        tab, overlay, viewerKey, threadPostId, replyToPostId, chatAlias, sendPrefill, circleId, circlePostId, composeInitialText, playPeerPubkey, playCircleId
    )

    private fun pushCurrentState() {
        val cur = currentSnapshot()
        if (backStack.lastOrNull() != cur) {
            if (backStack.size >= MAX_BACK_STACK) backStack.removeAt(0)
            backStack.add(cur)
        }
    }

    private fun restore(s: NavSnapshot) {
        tab = s.tab
        overlay = s.overlay
        viewerKey = s.viewerKey
        threadPostId = s.threadPostId
        replyToPostId = s.replyToPostId
        chatAlias = s.chatAlias
        sendPrefill = s.sendPrefill
        circleId = s.circleId
        circlePostId = s.circlePostId
        composeInitialText = s.composeInitialText
        playPeerPubkey = s.playPeerPubkey
        playCircleId = s.playCircleId
    }

    fun select(t: Tab) {
        drawerOpen = false
        if (t == Tab.HOME) {
            backStack.clear()
            overlay = null
            threadPostId = null
            replyToPostId = null
            composeInitialText = null
            circleId = null
            circlePostId = null
            playPeerPubkey = null
            playCircleId = null
            tab = Tab.HOME
            return
        }
        if (t == tab && overlay == null) return
        pushCurrentState()
        overlay = null
        threadPostId = null
        replyToPostId = null
        composeInitialText = null
        circleId = null
        circlePostId = null
        playPeerPubkey = null
        playCircleId = null
        tab = t
    }

    fun open(o: Overlay) {
        drawerOpen = false
        if (overlay == o) return
        pushCurrentState()
        overlay = o
    }

    fun openViewer(pubkeyHex: String?) {
        drawerOpen = false
        if (overlay == Overlay.PROFILE_VIEWER && viewerKey == pubkeyHex) return
        pushCurrentState()
        viewerKey = pubkeyHex
        overlay = Overlay.PROFILE_VIEWER
    }

    fun openCompose(replyToId: String? = null, initialText: String? = null) {
        drawerOpen = false
        if (overlay == Overlay.COMPOSE_POST && replyToPostId == replyToId && composeInitialText == initialText) return
        pushCurrentState()
        replyToPostId = replyToId
        composeInitialText = initialText
        overlay = Overlay.COMPOSE_POST
    }

    fun openChat(alias: String) {
        drawerOpen = false
        if (overlay == Overlay.CHAT && chatAlias == alias) return
        pushCurrentState()
        chatAlias = alias
        overlay = Overlay.CHAT
    }

    fun openThread(postId: String) {
        drawerOpen = false
        if (overlay == Overlay.THREAD && threadPostId == postId) return
        pushCurrentState()
        threadPostId = postId
        replyToPostId = null
        overlay = Overlay.THREAD
    }

    fun openSend(prefill: SendPrefill? = null) {
        drawerOpen = false
        if (overlay == Overlay.SEND && sendPrefill == prefill) return
        pushCurrentState()
        sendPrefill = prefill
        overlay = Overlay.SEND
    }

    fun openNewCircle() {
        drawerOpen = false
        if (overlay == Overlay.NEW_CIRCLE) return
        pushCurrentState()
        overlay = Overlay.NEW_CIRCLE
    }

    fun openCircleThread(circleId: String, postId: String) {
        drawerOpen = false
        if (overlay == Overlay.CIRCLE_THREAD && this.circleId == circleId && circlePostId == postId) return
        pushCurrentState()
        this.circleId = circleId
        circlePostId = postId
        overlay = Overlay.CIRCLE_THREAD
    }

    fun openPlay(peerPubkey: String? = null, circleId: String? = null) {
        drawerOpen = false
        val normPeer = peerPubkey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val normCircle = circleId?.trim()?.takeIf { it.isNotEmpty() }
        if (overlay == Overlay.PLAY && playPeerPubkey == normPeer && playCircleId == normCircle) return
        pushCurrentState()
        playPeerPubkey = normPeer
        playCircleId = normCircle
        overlay = Overlay.PLAY
    }

    fun closeOverlay() {
        if (backStack.isNotEmpty()) {
            val prev = backStack.removeAt(backStack.lastIndex)
            restore(prev)
        } else {
            threadPostId = null
            replyToPostId = null
            composeInitialText = null
            circleId = null
            circlePostId = null
            playPeerPubkey = null
            playCircleId = null
            overlay = null
        }
    }

    fun handleBack(chatBack: () -> Boolean = { false }): Boolean {
        if (welcomeVisible) {
            val prev = WelcomeLogic.back(welcomeStep)
            if (prev != null) {
                welcomeStep = prev
                return true
            }
            if (welcomeForced) {
                closeWelcome()
                return true
            }
        }
        if (drawerOpen) {
            drawerOpen = false
            return true
        }
        if (overlay != null) {
            if (backStack.isNotEmpty()) {
                val prev = backStack.removeAt(backStack.lastIndex)
                restore(prev)
            } else {
                threadPostId = null
                replyToPostId = null
                composeInitialText = null
                circleId = null
                circlePostId = null
                playPeerPubkey = null
                playCircleId = null
                overlay = null
            }
            return true
        }
        if (chatBack()) return true
        if (backStack.isNotEmpty()) {
            val prev = backStack.removeAt(backStack.lastIndex)
            restore(prev)
            return true
        }
        if (tab != Tab.HOME) {
            tab = Tab.HOME
            return true
        }
        return false
    }

    fun requestPanic() {
        drawerOpen = false
        panicRequested = true
    }

    fun consumePanicRequest() {
        panicRequested = false
    }

    fun reset() {
        welcomeForced = false
        welcomeStep = WelcomeStep.INTRO
        welcomeVisible = false
        backStack.clear()
        overlay = null
        drawerOpen = false
        panicRequested = false
        viewerKey = null
        threadPostId = null
        replyToPostId = null
        composeInitialText = null
        chatAlias = null
        sendPrefill = null
        circleId = null
        circlePostId = null
        playPeerPubkey = null
        playCircleId = null
        tab = Tab.HOME
    }
}
