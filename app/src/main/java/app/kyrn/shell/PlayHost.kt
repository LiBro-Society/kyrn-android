package app.kyrn.shell

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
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
import androidx.compose.ui.unit.dp
import app.kyrn.ui.screens.common.OfflineRadioStrip
import app.kyrn.R
import app.kyrn.circles.CircleService
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.ProfileMetadata
import app.kyrn.nostr.AccountAliasRegistry
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameTransport
import app.kyrn.play.core.GameWireCodec
import app.kyrn.play.core.PlayService
import app.kyrn.play.impostor.ImpostorController
import app.kyrn.play.impostor.ImpostorEngine
import app.kyrn.play.impostor.ImpostorPhase
import app.kyrn.play.impostor.ImpostorProtocol
import app.kyrn.play.impostor.ImpostorRoleStore
import app.kyrn.play.impostor.ImpostorState
import app.kyrn.play.ludo.LudoController
import app.kyrn.play.ludo.LudoProtocol
import app.kyrn.play.pool.Pool8Controller
import app.kyrn.play.wild8s.Wild8sController
import app.kyrn.play.wild8s.Wild8sEngine
import app.kyrn.play.wild8s.Wild8sHandStore
import app.kyrn.play.wild8s.Wild8sProtocol
import app.kyrn.play.wild8s.Wild8sState
import app.kyrn.services.BlockedPeerStore
import app.kyrn.services.ChatStateHub
import app.kyrn.ui.screens.play.ImpostorScreen
import app.kyrn.ui.screens.play.LudoScreen
import app.kyrn.ui.screens.play.PlayDmPeer
import app.kyrn.ui.screens.play.PlayHubScreen
import app.kyrn.ui.screens.play.Pool8Screen
import app.kyrn.ui.screens.play.Wild8sScreen
import kotlinx.coroutines.launch

private val PLAY_HEX64 = Regex("^[0-9a-f]{64}$")

@Composable
fun PlayHost() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sessions by PlayService.sessions.collectAsState()
    val stats by PlayService.stats.collectAsState()
    val circles by CircleService.circles.collectAsState()
    val privateMessages by ChatStateHub.privateMessages.collectAsState()
    val privateDisplayNames by ChatStateHub.privateConversationDisplayNames.collectAsState()
    val account by FeedAccount.state.collectAsState()
    val ownJson by FeedAccount.ownProfileJson.collectAsState()
    val profiles by FeedNetwork.profiles.collectAsState()
    val rolesMap by PlayService.impostorRoleStore.roles.collectAsState()
    val handsMap by PlayService.wild8sHandStore.hands.collectAsState()
    val radioState by NearbyRadio.state.collectAsState()
    val online = rememberIsOnline()

    LaunchedEffect(online) {
        if (!online) NearbyRadio.onRefresh?.invoke()
    }

    val initialPeerPubkey = ShellNavigator.playPeerPubkey
    val initialCircleId = ShellNavigator.playCircleId

    val ownerPubkey = account.publicKeyHex?.trim()?.lowercase().orEmpty()
    val ownName = remember(ownJson, ownerPubkey) {
        ownJson?.let { ProfileMetadata.parse(it)?.shownName }
            ?.let { GameWireCodec.sanitizeDisplayName(it, ownerPubkey) }
    }
    val eligibleCircles = remember(circles, initialCircleId) {
        circles.filter {
            it.accepted && it.members.size in ImpostorProtocol.MIN_PLAYERS..ImpostorProtocol.MAX_PLAYERS
        }.sortedByDescending { it.circleId == initialCircleId }
    }
    val eligibleWild8sCircles = remember(circles, initialCircleId) {
        circles.filter {
            it.accepted && it.members.size in Wild8sProtocol.MIN_PLAYERS..Wild8sProtocol.MAX_PLAYERS
        }.sortedByDescending { it.circleId == initialCircleId }
    }
    val eligibleLudoCircles = remember(circles, initialCircleId) {
        circles.filter {
            it.accepted && it.members.size in LudoController.CIRCLE_MIN_MEMBERS..LudoProtocol.MAX_PLAYERS
        }.sortedByDescending { it.circleId == initialCircleId }
    }

    var selectedGame by remember(initialPeerPubkey, initialCircleId) {
        val defaultGame = when {
            initialPeerPubkey != null -> GameKind.POOL_8
            initialCircleId != null -> {
                val c = circles.firstOrNull { it.circleId == initialCircleId }
                when {
                    c != null && c.members.size in ImpostorProtocol.MIN_PLAYERS..ImpostorProtocol.MAX_PLAYERS -> GameKind.IMPOSTOR
                    c != null && c.members.size in Wild8sProtocol.MIN_PLAYERS..Wild8sProtocol.MAX_PLAYERS -> GameKind.WILD_8S
                    else -> GameKind.IMPOSTOR
                }
            }
            else -> GameKind.IMPOSTOR
        }
        mutableStateOf(defaultGame)
    }
    var activeSessionId by remember(ownerPubkey) { mutableStateOf<String?>(null) }
    var pool8BotActive by remember(ownerPubkey) { mutableStateOf(false) }
    var wild8sBotActive by remember(ownerPubkey) { mutableStateOf(false) }
    var ludoBotActive by remember(ownerPubkey) { mutableStateOf(false) }
    var actionBusy by remember(ownerPubkey) { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        NearbyRadio.onRefresh?.invoke()
        PlayService.refresh(context)
    }
    val resolveName: (String) -> String = { pk ->
        if (pk == ownerPubkey && !ownName.isNullOrBlank()) {
            ownName
        } else {
            GameWireCodec.sanitizeDisplayName(profiles[pk]?.shownName, pk)
        }
    }
    val eligibleDmPeers = remember(privateMessages, privateDisplayNames, profiles, ownerPubkey, initialPeerPubkey) {
        val seen = LinkedHashMap<String, PlayDmPeer>()
        for (rawKey in privateMessages.keys) {
            val key = rawKey.trim().lowercase()
            val pubkey = when {
                PLAY_HEX64.matches(key) -> key
                key.startsWith("acct:") && PLAY_HEX64.matches(key.removePrefix("acct:")) ->
                    key.removePrefix("acct:")
                key.startsWith("nostr_") -> AccountAliasRegistry.get(key)?.trim()?.lowercase()
                else -> null
            } ?: continue
            if (!PLAY_HEX64.matches(pubkey) || pubkey == ownerPubkey || seen.containsKey(pubkey)) {
                continue
            }
            if (BlockedPeerStore.isAccountBlocked(context, pubkey)) {
                continue
            }
            val rawName = profiles[pubkey]?.shownName
                ?: privateDisplayNames[rawKey]?.takeIf { it.isNotBlank() }
            val name = GameWireCodec.sanitizeDisplayName(rawName, pubkey)
            seen[pubkey] = PlayDmPeer(pubkeyHex = pubkey, displayName = name)
        }
        if (initialPeerPubkey != null &&
            PLAY_HEX64.matches(initialPeerPubkey) &&
            initialPeerPubkey != ownerPubkey &&
            !seen.containsKey(initialPeerPubkey) &&
            !BlockedPeerStore.isAccountBlocked(context, initialPeerPubkey)
        ) {
            val name = GameWireCodec.sanitizeDisplayName(profiles[initialPeerPubkey]?.shownName, initialPeerPubkey)
            seen[initialPeerPubkey] = PlayDmPeer(pubkeyHex = initialPeerPubkey, displayName = name)
        }
        seen.values.sortedWith(
            compareByDescending<PlayDmPeer> { it.pubkeyHex == initialPeerPubkey }
                .thenBy { it.displayName.lowercase() }
        )
    }
    val activeSession = remember(sessions, activeSessionId) {
        activeSessionId?.let { id -> sessions.firstOrNull { it.sessionId == id } }
    }
    val pendingInvites = remember(sessions, ownerPubkey) {
        PlayService.pendingIncomingInvites(sessions, ownerPubkey)
    }
    val showGameOfflineStrip = activeSession != null &&
        !activeSession.status.isTerminal &&
        (!online || activeSession.transport == GameTransport.NEARBY_BLE) &&
        radioState.isUnavailableForOffline

    val insideGame = pool8BotActive || wild8sBotActive || ludoBotActive || activeSession != null
    BackHandler(enabled = insideGame) {
        pool8BotActive = false
        wild8sBotActive = false
        ludoBotActive = false
        activeSessionId = null
    }

    if (pool8BotActive) {
        Pool8Screen(
            isBotMode = true,
            session = null,
            ownerPubkey = ownerPubkey,
            playerName = resolveName,
            busy = false,
            onJoin = {},
            onStartMatch = {},
            onSubmitShot = {},
            onLeave = { pool8BotActive = false },
            onBack = { pool8BotActive = false },
            stats = stats,
            onBotMatchFinished = { matchKey, didWin ->
                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    PlayService.recordBotOutcome(context, GameKind.POOL_8, matchKey, didWin)
                }
            }
        )
        return
    }

    if (wild8sBotActive) {
        Wild8sScreen(
            isBotMode = true,
            session = null,
            ownerPubkey = ownerPubkey,
            privateHand = null,
            playerName = resolveName,
            busy = false,
            onJoin = {},
            onStartAndDeal = {},
            onPlayCard = { _, _, _ -> },
            onDraw = {},
            onCatch = {},
            onNextRound = {},
            onLeave = { wild8sBotActive = false },
            onBack = { wild8sBotActive = false },
            stats = stats,
            onBotRoundFinished = { matchKey, didWin ->
                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    PlayService.recordBotOutcome(context, GameKind.WILD_8S, matchKey, didWin)
                }
            }
        )
        return
    }

    if (ludoBotActive) {
        LudoScreen(
            isBotMode = true,
            session = null,
            ownerPubkey = ownerPubkey,
            playerName = resolveName,
            busy = false,
            onJoin = {},
            onStartMatch = {},
            onCommitDice = {},
            onRevealDice = {},
            onMoveToken = {},
            onPass = {},
            onLeave = { ludoBotActive = false },
            onBack = { ludoBotActive = false },
            stats = stats,
            onBotMatchFinished = { matchKey, didWin ->
                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    PlayService.recordBotOutcome(context, GameKind.LUDO, matchKey, didWin)
                }
            }
        )
        return
    }

    if (activeSession != null && activeSession.game == GameKind.LUDO) {
        fun runLudoAction(block: suspend () -> LudoController.ActionResult) {
            if (actionBusy) return
            actionBusy = true
            scope.launch {
                try {
                    val res = block()
                    if (res is LudoController.ActionResult.Error) {
                        ShellToast.show(res.message)
                    }
                } finally {
                    actionBusy = false
                }
            }
        }

        PlayOfflineBannerWrap(
            showStrip = showGameOfflineStrip,
            radioState = radioState,
            onFixRadio = { NearbyRadio.onFix?.invoke() }
        ) { gameMod ->
            LudoScreen(
                isBotMode = false,
                session = activeSession,
                ownerPubkey = ownerPubkey,
                playerName = resolveName,
                busy = actionBusy,
                onJoin = { runLudoAction { LudoController.joinLobby(context, activeSession.sessionId) } },
                onStartMatch = { runLudoAction { LudoController.startMatch(context, activeSession.sessionId) } },
                onCommitDice = { runLudoAction { LudoController.commitDiceRoll(context, activeSession.sessionId) } },
                onRevealDice = { runLudoAction { LudoController.revealDiceRoll(context, activeSession.sessionId) } },
                onMoveToken = { tokenIdx ->
                    runLudoAction { LudoController.submitTokenMove(context, activeSession.sessionId, tokenIdx) }
                },
                onPass = { runLudoAction { LudoController.submitPass(context, activeSession.sessionId) } },
                onLeave = {
                    runLudoAction {
                        val res = LudoController.resign(context, activeSession.sessionId)
                        val latest = PlayService.tryGetEngine()?.getSession(ownerPubkey, activeSession.sessionId)
                        if (res is LudoController.ActionResult.Ok ||
                            latest == null ||
                            latest.status.isTerminal ||
                            ownerPubkey !in latest.players
                        ) {
                            activeSessionId = null
                        }
                        res
                    }
                },
                onBack = { activeSessionId = null },
                modifier = gameMod,
                stats = stats,
                onRematch = {
                    runLudoAction {
                        val res = when (activeSession.transport) {
                            GameTransport.DIRECT_MESSAGE -> {
                                val peer = activeSession.channelId
                                if (peer != null) LudoController.startDmLobby(context, peer)
                                else LudoController.ActionResult.Error("Peer unavailable")
                            }
                            GameTransport.CIRCLE -> {
                                val targetId = activeSession.channelId?.trim()?.lowercase()
                                val c = circles.firstOrNull { it.circleId.trim().lowercase() == targetId }
                                if (c != null) LudoController.startCircleLobby(context, c)
                                else LudoController.ActionResult.Error("Circle unavailable")
                            }
                            GameTransport.NEARBY_BLE -> LudoController.startNearbyLobby(context)
                        }
                        if (res is LudoController.ActionResult.Ok) {
                            activeSessionId = res.session.sessionId
                        }
                        res
                    }
                }
            )
        }
        return
    }

    if (activeSession != null && activeSession.game == GameKind.WILD_8S) {
        val wildState = remember(activeSession.stateJson) {
            activeSession.stateJson?.let(Wild8sEngine::decodeState) ?: Wild8sState()
        }
        val handKey = Wild8sHandStore.flowKey(ownerPubkey, activeSession.sessionId, wildState.round)
        val myHand = handsMap[handKey]?.takeIf {
            wildState.dealCommit != null && it.dealCommit == wildState.dealCommit
        }

        LaunchedEffect(
            activeSession.sessionId,
            wildState.round,
            wildState.phase,
            wildState.dealVerified,
            wildState.awaitingDrawFor,
            wildState.drawGrantSeq
        ) {
            if (activeSession.hostPubkey == ownerPubkey && wildState.awaitingDrawFor != null) {
                val res = Wild8sController.fulfillPendingDrawIfHost(context, activeSession.sessionId)
                if (res is Wild8sController.ActionResult.Error) {
                    ShellToast.show(res.message)
                }
            } else if (activeSession.hostPubkey == ownerPubkey &&
                wildState.phase == app.kyrn.play.wild8s.Wild8sPhase.ROUND_OVER &&
                !wildState.dealVerified
            ) {
                Wild8sController.revealDealIfHost(context, activeSession.sessionId)
            }
        }

        fun runWildAction(block: suspend () -> Wild8sController.ActionResult) {
            if (actionBusy) return
            actionBusy = true
            scope.launch {
                try {
                    val res = block()
                    if (res is Wild8sController.ActionResult.Error) {
                        ShellToast.show(res.message)
                    }
                } finally {
                    actionBusy = false
                }
            }
        }

        PlayOfflineBannerWrap(
            showStrip = showGameOfflineStrip,
            radioState = radioState,
            onFixRadio = { NearbyRadio.onFix?.invoke() }
        ) { gameMod ->
            Wild8sScreen(
                isBotMode = false,
                session = activeSession,
                ownerPubkey = ownerPubkey,
                privateHand = myHand,
                playerName = resolveName,
                busy = actionBusy,
                onJoin = { runWildAction { Wild8sController.joinLobby(context, activeSession.sessionId) } },
                onStartAndDeal = { runWildAction { Wild8sController.startAndDeal(context, activeSession.sessionId) } },
                onPlayCard = { cardId, color, last ->
                    runWildAction {
                        Wild8sController.playCard(context, activeSession.sessionId, cardId, color, last)
                    }
                },
                onDraw = { runWildAction { Wild8sController.requestDraw(context, activeSession.sessionId) } },
                onCatch = { target ->
                    runWildAction { Wild8sController.catchPlayer(context, activeSession.sessionId, target) }
                },
                onNextRound = { runWildAction { Wild8sController.nextRound(context, activeSession.sessionId) } },
                onLeave = {
                    runWildAction {
                        val res = Wild8sController.resign(context, activeSession.sessionId)
                        val latest = PlayService.tryGetEngine()?.getSession(ownerPubkey, activeSession.sessionId)
                        if (res is Wild8sController.ActionResult.Ok ||
                            latest == null ||
                            latest.status.isTerminal ||
                            ownerPubkey !in latest.players
                        ) {
                            activeSessionId = null
                        }
                        res
                    }
                },
                onBack = { activeSessionId = null },
                modifier = gameMod,
                stats = stats
            )
        }
        return
    }

    if (activeSession != null && activeSession.game == GameKind.POOL_8) {
        fun runPoolAction(block: suspend () -> Pool8Controller.ActionResult) {
            if (actionBusy) return
            actionBusy = true
            scope.launch {
                try {
                    val res = block()
                    if (res is Pool8Controller.ActionResult.Error) {
                        ShellToast.show(res.message)
                    }
                } finally {
                    actionBusy = false
                }
            }
        }

        PlayOfflineBannerWrap(
            showStrip = showGameOfflineStrip,
            radioState = radioState,
            onFixRadio = { NearbyRadio.onFix?.invoke() }
        ) { gameMod ->
            Pool8Screen(
                isBotMode = false,
                session = activeSession,
                ownerPubkey = ownerPubkey,
                playerName = resolveName,
                busy = actionBusy,
                onJoin = { runPoolAction { Pool8Controller.joinLobby(context, activeSession.sessionId) } },
                onStartMatch = { runPoolAction { Pool8Controller.startMatch(context, activeSession.sessionId) } },
                onSubmitShot = { shot ->
                    runPoolAction { Pool8Controller.submitShot(context, activeSession.sessionId, shot) }
                },
                onLeave = {
                    runPoolAction {
                        val res = Pool8Controller.resign(context, activeSession.sessionId)
                        val latest = PlayService.tryGetEngine()?.getSession(ownerPubkey, activeSession.sessionId)
                        if (res is Pool8Controller.ActionResult.Ok ||
                            latest == null ||
                            latest.status.isTerminal ||
                            ownerPubkey !in latest.players
                        ) {
                            activeSessionId = null
                        }
                        res
                    }
                },
                onBack = { activeSessionId = null },
                modifier = gameMod,
                stats = stats,
                onRematch = {
                    runPoolAction {
                        val res = when (activeSession.transport) {
                            GameTransport.DIRECT_MESSAGE -> {
                                val peer = activeSession.channelId
                                if (peer != null) Pool8Controller.createDmMatch(context, peer)
                                else Pool8Controller.ActionResult.Error("Peer unavailable")
                            }
                            GameTransport.NEARBY_BLE -> Pool8Controller.createNearbyLobby(context)
                            GameTransport.CIRCLE -> Pool8Controller.ActionResult.Error("Rematch unavailable")
                        }
                        if (res is Pool8Controller.ActionResult.Ok) {
                            activeSessionId = res.session.sessionId
                        }
                        res
                    }
                }
            )
        }
        return
    }

    if (activeSession != null && activeSession.game == GameKind.IMPOSTOR) {
        val impostorState = remember(activeSession.stateJson) {
            activeSession.stateJson?.let(ImpostorEngine::decodeState) ?: ImpostorState()
        }
        val roleKey = ImpostorRoleStore.flowKey(ownerPubkey, activeSession.sessionId, impostorState.round)
        val myRole = rolesMap[roleKey]?.takeIf {
            impostorState.phase != ImpostorPhase.WAITING_DEAL &&
                impostorState.deckId != null &&
                it.deckId == impostorState.deckId
        }
        val hasHostSecret = remember(ownerPubkey, activeSession.sessionId, impostorState.round, myRole) {
            activeSession.hostPubkey == ownerPubkey &&
                PlayService.impostorRoleStore.getHostSecret(
                    ownerPubkey,
                    activeSession.sessionId,
                    impostorState.round
                ) != null
        }

        fun runAction(block: suspend () -> ImpostorController.ActionResult) {
            if (actionBusy) return
            actionBusy = true
            scope.launch {
                try {
                    val res = block()
                    if (res is ImpostorController.ActionResult.Error) {
                        ShellToast.show(res.message)
                    }
                } finally {
                    actionBusy = false
                }
            }
        }

        PlayOfflineBannerWrap(
            showStrip = showGameOfflineStrip,
            radioState = radioState,
            onFixRadio = { NearbyRadio.onFix?.invoke() }
        ) { gameMod ->
            ImpostorScreen(
                session = activeSession,
                ownerPubkey = ownerPubkey,
                privateRole = myRole,
                hasHostSecretForRound = hasHostSecret,
                playerName = resolveName,
                busy = actionBusy,
                onJoin = { runAction { ImpostorController.joinLobby(context, activeSession.sessionId) } },
                onStartAndDeal = { deckId, impostorCount ->
                    runAction {
                        ImpostorController.startAndDeal(
                            context = context,
                            sessionId = activeSession.sessionId,
                            requestedDeckId = deckId,
                            requestedImpostorCount = impostorCount
                        )
                    }
                },
                onSubmitClue = { text ->
                    runAction { ImpostorController.submitClue(context, activeSession.sessionId, text) }
                },
                onVote = { target ->
                    runAction { ImpostorController.castVote(context, activeSession.sessionId, target) }
                },
                onReveal = {
                    runAction { ImpostorController.revealRound(context, activeSession.sessionId) }
                },
                onNextRound = {
                    runAction { ImpostorController.nextRound(context, activeSession.sessionId) }
                },
                onLeave = {
                    runAction {
                        val res = ImpostorController.resign(context, activeSession.sessionId)
                        val latest = PlayService.tryGetEngine()?.getSession(ownerPubkey, activeSession.sessionId)
                        if (res is ImpostorController.ActionResult.Ok ||
                            latest == null ||
                            latest.status.isTerminal ||
                            ownerPubkey !in latest.players
                        ) {
                            activeSessionId = null
                        }
                        res
                    }
                },
                onBack = { activeSessionId = null },
                modifier = gameMod,
                stats = stats
            )
        }
        return
    }

    PlayHubScreen(
        sessions = sessions,
        selectedGame = selectedGame,
        onSelectGame = { selectedGame = it },
        radioState = radioState,
        onFixRadio = { NearbyRadio.onFix?.invoke() },
        highlightedPeerPubkey = initialPeerPubkey,
        highlightedCircleId = initialCircleId,
        onStartNearbyLobby = { game ->
            if (!radioState.isReady) {
                if (radioState.isFixable) {
                    NearbyRadio.onFix?.invoke()
                } else {
                    ShellToast.show(context.getString(R.string.play_lobby_unavailable))
                }
                return@PlayHubScreen
            }
            val created = PlayService.startNearbyLobby(context, game)
            if (created != null) {
                ShellToast.show(context.getString(R.string.play_lobby_started, game.displayName))
                if (created.game == GameKind.IMPOSTOR ||
                    created.game == GameKind.POOL_8 ||
                    created.game == GameKind.WILD_8S ||
                    created.game == GameKind.LUDO
                ) {
                    activeSessionId = created.sessionId
                }
            } else {
                ShellToast.show(context.getString(R.string.play_lobby_unavailable))
            }
        },
        eligibleCircles = eligibleCircles,
        onStartCircleImpostor = { circle ->
            if (!actionBusy) {
                actionBusy = true
                scope.launch {
                    try {
                        when (val res = ImpostorController.createCircleLobby(context, circle)) {
                            is ImpostorController.ActionResult.Ok -> {
                                activeSessionId = res.session.sessionId
                            }
                            is ImpostorController.ActionResult.Error -> {
                                ShellToast.show(res.message)
                            }
                        }
                    } finally {
                        actionBusy = false
                    }
                }
            }
        },
        eligibleDmPeers = eligibleDmPeers,
        onStartPool8Bot = { pool8BotActive = true },
        onStartPool8Dm = { peerPubkey ->
            if (!actionBusy) {
                actionBusy = true
                scope.launch {
                    try {
                        when (val res = Pool8Controller.createDmMatch(context, peerPubkey)) {
                            is Pool8Controller.ActionResult.Ok -> {
                                activeSessionId = res.session.sessionId
                            }
                            is Pool8Controller.ActionResult.Error -> {
                                ShellToast.show(res.message)
                            }
                        }
                    } finally {
                        actionBusy = false
                    }
                }
            }
        },
        onOpenSession = { session ->
            if (session.game == GameKind.IMPOSTOR ||
                session.game == GameKind.POOL_8 ||
                session.game == GameKind.WILD_8S ||
                session.game == GameKind.LUDO
            ) {
                activeSessionId = session.sessionId
            }
        },
        eligibleWild8sCircles = eligibleWild8sCircles,
        onStartWild8sBot = { wild8sBotActive = true },
        onStartWild8sCircle = { circle ->
            if (!actionBusy) {
                actionBusy = true
                scope.launch {
                    try {
                        when (val res = Wild8sController.createCircleLobby(context, circle)) {
                            is Wild8sController.ActionResult.Ok -> {
                                activeSessionId = res.session.sessionId
                            }
                            is Wild8sController.ActionResult.Error -> {
                                ShellToast.show(res.message)
                            }
                        }
                    } finally {
                        actionBusy = false
                    }
                }
            }
        },
        onStartWild8sDm = { peerPubkey ->
            if (!actionBusy) {
                actionBusy = true
                scope.launch {
                    try {
                        when (val res = Wild8sController.createDmMatch(context, peerPubkey)) {
                            is Wild8sController.ActionResult.Ok -> {
                                activeSessionId = res.session.sessionId
                            }
                            is Wild8sController.ActionResult.Error -> {
                                ShellToast.show(res.message)
                            }
                        }
                    } finally {
                        actionBusy = false
                    }
                }
            }
        },
        eligibleLudoCircles = eligibleLudoCircles,
        onStartLudoBot = { ludoBotActive = true },
        onStartLudoCircle = { circle ->
            if (!actionBusy) {
                actionBusy = true
                scope.launch {
                    try {
                        when (val res = LudoController.startCircleLobby(context, circle)) {
                            is LudoController.ActionResult.Ok -> {
                                activeSessionId = res.session.sessionId
                            }
                            is LudoController.ActionResult.Error -> {
                                ShellToast.show(res.message)
                            }
                        }
                    } finally {
                        actionBusy = false
                    }
                }
            }
        },
        onStartLudoDm = { peerPubkey ->
            if (!actionBusy) {
                actionBusy = true
                scope.launch {
                    try {
                        when (val res = LudoController.startDmLobby(context, peerPubkey)) {
                            is LudoController.ActionResult.Ok -> {
                                activeSessionId = res.session.sessionId
                            }
                            is LudoController.ActionResult.Error -> {
                                ShellToast.show(res.message)
                            }
                        }
                    } finally {
                        actionBusy = false
                    }
                }
            }
        },
        stats = stats,
        pendingInvites = pendingInvites,
        onResetStats = {
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                if (PlayService.resetStats(context)) {
                    ShellToast.show(context.getString(R.string.play_stats_reset_done))
                }
            }
        },
        onBack = { ShellNavigator.closeOverlay() }
    )
}

@Composable
private fun PlayOfflineBannerWrap(
    showStrip: Boolean,
    radioState: NearbyRadioState,
    onFixRadio: () -> Unit,
    content: @Composable (Modifier) -> Unit
) {
    if (!showStrip) {
        content(Modifier)
        return
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(AppTheme.colors.bg)
            .statusBarsPadding()
    ) {
        OfflineRadioStrip(
            radioState = radioState,
            onFix = onFixRadio,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
        )
        content(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .consumeWindowInsets(WindowInsets.statusBars)
        )
    }
}
