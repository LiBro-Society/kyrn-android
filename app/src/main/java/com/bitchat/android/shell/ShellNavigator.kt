package com.bitchat.android.shell

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class Tab { HOME, SEARCH, NEARBY, MESSAGES, ALERTS }

/** Screens that sit on top of the tabs. One back stack ([ShellNavigator]) covers tabs and these. */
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
    CIRCLE_THREAD
}

/** Optional prefill when opening [Overlay.SEND] (for example from "Make a new payment"). */
data class SendPrefill(
    val toAddress: String,
    val amountText: String,
    val recipientName: String? = null
)

/** Steps of the first-run welcome sheet. */
enum class WelcomeStep { INTRO, NAME, IMPORT }

/** Pure rules for when the welcome sheet shows and what Back does to it. */
object WelcomeLogic {
    /** Shown on a fresh install (no account once the account state has loaded), or when asked for explicitly. */
    fun visible(accountLoaded: Boolean, hasAccount: Boolean, forced: Boolean): Boolean =
        forced || (accountLoaded && !hasAccount)

    /** Step Back goes to, or null when already on the first step (a forced sheet is then closed). */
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
    val composeInitialText: String? = null
)

/**
 * Where the user is in the shell. Plain state holder so MainActivity's back handler can ask it
 * first. Nothing here touches the mesh, Bluetooth or the chat code.
 */
object ShellNavigator {
    private const val MAX_BACK_STACK = 24

    var tab by mutableStateOf(Tab.HOME)
        private set
    var overlay by mutableStateOf<Overlay?>(null)
        private set
    var drawerOpen by mutableStateOf(false)

    /** Current welcome sheet step. */
    var welcomeStep by mutableStateOf(WelcomeStep.INTRO)
        private set

    /** True when the sheet was asked for (for example to restore) rather than shown on a fresh install. */
    var welcomeForced by mutableStateOf(false)
        private set

    /** Set by AppShell each composition: whether the welcome sheet is on screen. */
    var welcomeVisible by mutableStateOf(false)
    var panicRequested by mutableStateOf(false)
        private set

    /** Public key (hex) of the profile opened in [Overlay.PROFILE_VIEWER], or null when closed. */
    var viewerKey by mutableStateOf<String?>(null)
        private set

    /** Root/target post ID currently opened in [Overlay.THREAD]. */
    var threadPostId by mutableStateOf<String?>(null)
        private set

    /** Optional parent post ID when replying from [Overlay.COMPOSE_POST]. */
    var replyToPostId by mutableStateOf<String?>(null)
        private set

    /** Optional initial text when opening [Overlay.COMPOSE_POST] (for example when quoting a post). */
    var composeInitialText by mutableStateOf<String?>(null)
        private set

    /** Key the open chat was started with (a mesh peer id, contact id or Nostr alias). */
    var chatAlias by mutableStateOf<String?>(null)
        private set

    /** Optional prefill for [Overlay.SEND]. */
    var sendPrefill by mutableStateOf<SendPrefill?>(null)
        private set

    /** Active Circle ID when viewing [Overlay.CIRCLE_THREAD]. */
    var circleId by mutableStateOf<String?>(null)
        private set

    /** Active parent post ID when viewing [Overlay.CIRCLE_THREAD]. */
    var circlePostId by mutableStateOf<String?>(null)
        private set

    private val backStack = mutableStateListOf<NavSnapshot>()

    val canGoBack: Boolean
        get() = welcomeBackAvailable() || drawerOpen || overlay != null || backStack.isNotEmpty() || tab != Tab.HOME

    /** Set by MainActivity: starts the mesh set-up (the permission flow) or re-checks the radios. Only the Nearby hub calls it. */
    var onNearbyOpened: (() -> Unit)? = null

    /** Set by AppShell: starts an encrypted Nostr DM for a 64-hex Nostr pubkey. */
    var onStartNostrDm: ((String) -> Unit)? = null

    private fun welcomeBackAvailable() = welcomeVisible && (welcomeStep != WelcomeStep.INTRO || welcomeForced)

    fun goToWelcomeStep(step: WelcomeStep) {
        welcomeStep = step
    }

    /** Opens the welcome sheet on [step] even when an account exists (restore after an unreadable wallet). */
    fun openWelcome(step: WelcomeStep) {
        drawerOpen = false
        welcomeForced = true
        welcomeStep = step
    }

    fun closeWelcome() {
        welcomeForced = false
        welcomeStep = WelcomeStep.INTRO
    }

    private fun currentSnapshot() = NavSnapshot(
        tab, overlay, viewerKey, threadPostId, replyToPostId, chatAlias, sendPrefill, circleId, circlePostId, composeInitialText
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

    /** Opens the chat with the person [alias] belongs to (their messages from every route are in it). */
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
            overlay = null
        }
    }

    /** Back button. Returns true if the shell handled it. */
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
        tab = Tab.HOME
    }
}
