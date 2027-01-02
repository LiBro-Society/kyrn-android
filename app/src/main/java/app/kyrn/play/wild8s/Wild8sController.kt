package app.kyrn.play.wild8s

import android.content.Context
import app.kyrn.circles.Circle
import app.kyrn.circles.CircleProtocol
import app.kyrn.circles.CircleService
import app.kyrn.feed.FeedAccount
import app.kyrn.play.core.GameEnvelope
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameOp
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionEngine
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameSessionStore
import app.kyrn.play.core.GameTransport
import app.kyrn.play.core.GameWireCodec
import app.kyrn.play.core.PlayService
import app.kyrn.service.LinkServiceHolder
import app.kyrn.services.BlockedPeerStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object Wild8sController {
    private val drawFulfillMutex = Mutex()
    sealed class ActionResult {
        data class Ok(val session: GameSession) : ActionResult()
        data class Error(val message: String) : ActionResult()
    }

    private data class ResolvedSession(
        val owner: String,
        val session: GameSession,
        val epoch: Long,
        val wipeGen: Long
    )

    private fun stillActive(owner: String, epoch: Long): Boolean =
        PlayService.currentEpoch() == epoch &&
            !FeedAccount.state.value.wiping &&
            FeedAccount.state.value.publicKeyHex?.trim()?.lowercase() == owner

    suspend fun createCircleLobby(
        context: Context,
        circle: Circle
    ): ActionResult {
        val app = context.applicationContext
        val epoch = PlayService.currentEpoch()
        val gen = GameSessionStore.wipeGeneration()
        val account = FeedAccount.state.value
        if (account.wiping) return ActionResult.Error("Account is wiping")
        val owner = account.publicKeyHex?.trim()?.lowercase()
            ?.takeIf { Wild8sProtocol.HEX64.matches(it) }
            ?: return ActionResult.Error("No active account")
        if (!circle.accepted) return ActionResult.Error("Accept the Circle first")
        val members = circle.members.map { it.trim().lowercase() }.distinct().sorted()
        if (owner !in members || members.size !in Wild8sProtocol.MIN_PLAYERS..Wild8sProtocol.MAX_PLAYERS) {
            return ActionResult.Error("Circle must have 2–6 members")
        }
        val circleId = CircleProtocol.computeCircleId(members)
            ?: return ActionResult.Error("Invalid Circle")
        if (circleId != circle.circleId.trim().lowercase()) {
            return ActionResult.Error("Circle ID mismatch")
        }

        val eng = PlayService.engine(app)
        val (res, env) = eng.createLobby(
            ownerPubkeyHex = owner,
            game = GameKind.WILD_8S,
            transport = GameTransport.CIRCLE,
            channelId = circleId,
            expectedWipeGeneration = gen,
            shouldContinue = { stillActive(owner, epoch) }
        )
        if (res !is GameSessionEngine.EngineResult.Accepted || env == null) {
            val reason = (res as? GameSessionEngine.EngineResult.Rejected)?.reason ?: "Could not create lobby"
            return ActionResult.Error(reason)
        }
        PlayService.refresh(app)

        val recipients = members.filter { it != owner }
        val sent = PlayService.sendNostrGameEnvelope(app, recipients, env)
        return if (sent) {
            ActionResult.Ok(res.session)
        } else {
            ActionResult.Error("Lobby saved locally, couldn't reach relays yet")
        }
    }

    suspend fun createDmMatch(context: Context, peerPubkeyHex: String): ActionResult {
        val app = context.applicationContext
        val epoch = PlayService.currentEpoch()
        val gen = GameSessionStore.wipeGeneration()
        val account = FeedAccount.state.value
        if (account.wiping) return ActionResult.Error("Account is wiping")
        val owner = account.publicKeyHex?.trim()?.lowercase()
            ?.takeIf { Wild8sProtocol.HEX64.matches(it) }
            ?: return ActionResult.Error("No active account")
        val peer = peerPubkeyHex.trim().lowercase()
        if (!Wild8sProtocol.HEX64.matches(peer) || peer == owner) {
            return ActionResult.Error("Pick a valid contact")
        }
        if (BlockedPeerStore.isAccountBlocked(app, peer)) {
            return ActionResult.Error("Contact is blocked")
        }

        val eng = PlayService.engine(app)
        val (res, env) = eng.createLobby(
            ownerPubkeyHex = owner,
            game = GameKind.WILD_8S,
            transport = GameTransport.DIRECT_MESSAGE,
            channelId = peer,
            expectedWipeGeneration = gen,
            shouldContinue = { stillActive(owner, epoch) }
        )
        if (res !is GameSessionEngine.EngineResult.Accepted || env == null) {
            val reason = (res as? GameSessionEngine.EngineResult.Rejected)?.reason ?: "Could not create match"
            return ActionResult.Error(reason)
        }
        PlayService.refresh(app)

        val sent = PlayService.sendNostrGameEnvelope(app, listOf(peer), env)
        return if (sent) {
            ActionResult.Ok(res.session)
        } else {
            ActionResult.Error("Match saved locally, couldn't reach relays yet")
        }
    }

    fun createNearbyLobby(context: Context): ActionResult {
        val session = PlayService.startNearbyLobby(context.applicationContext, GameKind.WILD_8S)
            ?: return ActionResult.Error("Turn on Nearby Bluetooth to host a lobby")
        return ActionResult.Ok(session)
    }

    suspend fun joinLobby(context: Context, sessionId: String): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId)
            ?: return ActionResult.Error("Room not found")
        if (session.status != GameSessionStatus.LOBBY) {
            return ActionResult.Error("Game already started")
        }
        if (owner in session.players) return ActionResult.Ok(session)
        val env = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.WILD_8S,
            sessionId = session.sessionId,
            seq = nextSeq(session, owner),
            op = GameOp.JOIN
        )
        return applyAndSend(app, owner, session, env, epoch, gen)
    }

    suspend fun startAndDeal(context: Context, sessionId: String): ActionResult {
        val app = context.applicationContext
        val (owner, initialSession, epoch, gen) = resolveSession(app, sessionId)
            ?: return ActionResult.Error("Room not found")
        if (initialSession.hostPubkey != owner) {
            return ActionResult.Error("Only the host can deal")
        }
        if (initialSession.players.size < Wild8sProtocol.MIN_PLAYERS) {
            return ActionResult.Error("Need at least ${Wild8sProtocol.MIN_PLAYERS} players")
        }
        if (initialSession.transport == GameTransport.NEARBY_BLE && !LinkServiceHolder.isRadioRunning()) {
            return ActionResult.Error("Nearby Bluetooth is off")
        }

        val canContinue = { stillActive(owner, epoch) }
        val eng = PlayService.engine(app)
        var current = initialSession
        var startEnv: GameEnvelope? = null

        if (current.status == GameSessionStatus.LOBBY) {
            val env = GameEnvelope(
                version = GameWireCodec.WIRE_VERSION,
                game = GameKind.WILD_8S,
                sessionId = current.sessionId,
                seq = nextSeq(current, owner),
                op = GameOp.START,
                payload = GameSessionEngine.buildStartPayload(current.players)
            )
            val startRes = eng.applyEnvelope(
                ownerPubkeyHex = owner,
                senderPubkeyHex = owner,
                transport = current.transport,
                envelope = env,
                channelId = current.channelId,
                expectedWipeGeneration = gen,
                shouldContinue = canContinue
            )
            if (startRes !is GameSessionEngine.EngineResult.Accepted) {
                val reason = (startRes as GameSessionEngine.EngineResult.Rejected).reason
                return ActionResult.Error(reason)
            }
            current = startRes.session
            startEnv = env
        }

        val state = current.stateJson?.let(Wild8sEngine::decodeState) ?: Wild8sState()
        if (state.phase != Wild8sPhase.WAITING_DEAL) {
            return ActionResult.Error("Round already dealt")
        }

        val deal = Wild8sEngine.prepareDeal(
            session = current,
            round = state.round,
            commitSeq = nextSeq(current, owner)
        ) ?: return ActionResult.Error("Could not prepare deal")

        val commitRes = eng.applyEnvelope(
            ownerPubkeyHex = owner,
            senderPubkeyHex = owner,
            transport = current.transport,
            envelope = deal.commitEnvelope,
            channelId = current.channelId,
            expectedWipeGeneration = gen,
            shouldContinue = canContinue
        )
        if (commitRes !is GameSessionEngine.EngineResult.Accepted) {
            val reason = (commitRes as GameSessionEngine.EngineResult.Rejected).reason
            return ActionResult.Error(reason)
        }
        current = commitRes.session

        val persist = current.transport != GameTransport.NEARBY_BLE
        PlayService.storeWild8sHostDeckGuarded(app, owner, deal.hostDeck, isUpdate = false, persist = persist, expectedEpoch = epoch, expectedWipeGeneration = gen)
        PlayService.storeWild8sHandGuarded(app, owner, deal.hostHand, persist = persist, expectedEpoch = epoch, expectedWipeGeneration = gen)
        PlayService.refresh(app)

        var allSent = true
        if (startEnv != null) {
            if (!sendRoomEnvelope(app, owner, current, startEnv)) allSent = false
        }
        if (!sendRoomEnvelope(app, owner, current, deal.commitEnvelope)) allSent = false

        for ((peerPubkey, handEnv) in deal.peerHandEnvelopes) {
            val handSent = sendPrivateEnvelope(app, current, peerPubkey, handEnv)
            if (!handSent) allSent = false
        }

        return if (allSent) {
            ActionResult.Ok(current)
        } else {
            ActionResult.Error("Deal started, some players could not be reached")
        }
    }

    suspend fun playCard(
        context: Context,
        sessionId: String,
        cardId: Int,
        chosenColor: Wild8sColor? = null,
        callLastCard: Boolean = false
    ): ActionResult = drawFulfillMutex.withLock {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId)
            ?: return@withLock ActionResult.Error("Room not found")
        if (session.transport == GameTransport.NEARBY_BLE && !LinkServiceHolder.isRadioRunning()) {
            return@withLock ActionResult.Error("Nearby Bluetooth is off")
        }
        val state = session.stateJson?.let(Wild8sEngine::decodeState)
            ?: return@withLock ActionResult.Error("Round not started yet")
        val hand = PlayService.wild8sHandStore.getHand(owner, session.sessionId, state.round)
            ?: return@withLock ActionResult.Error("Hand not received yet")
        if (state.dealCommit != null && hand.dealCommit != state.dealCommit) {
            return@withLock ActionResult.Error("Hand does not match current deal")
        }
        if (cardId !in hand.cards) {
            return@withLock ActionResult.Error("Card not in your hand")
        }
        val card = Wild8sCard.fromId(cardId) ?: return@withLock ActionResult.Error("Invalid card")
        val chosen = if (card.kind.isWild) {
            chosenColor ?: return@withLock ActionResult.Error("Pick a color for the wild card")
        } else {
            null
        }
        val proof = hand.proofForCard(owner, cardId)
            ?: return@withLock ActionResult.Error("Card ownership proof unavailable")
        val payload = Wild8sEngine.buildPlayPayload(
            round = state.round,
            cardId = cardId,
            proof = proof,
            chosenColor = chosen,
            callLastCard = callLastCard && hand.cards.size == 2
        )

        val env = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.WILD_8S,
            sessionId = session.sessionId,
            seq = nextSeq(session, owner),
            op = GameOp.MOVE,
            payload = payload
        )
        val eng = PlayService.engine(app)
        val applied = eng.applyEnvelope(
            ownerPubkeyHex = owner,
            senderPubkeyHex = owner,
            transport = session.transport,
            envelope = env,
            channelId = session.channelId,
            expectedWipeGeneration = gen,
            shouldContinue = { stillActive(owner, epoch) },
            onAppliedStep = { prevSession, nextSession, stepSender, appliedEnv ->
                PlayService.recordStepOutcome(app, owner, prevSession, nextSession, stepSender, appliedEnv, epoch, gen)
            }
        )
        if (applied !is GameSessionEngine.EngineResult.Accepted) {
            val reason = (applied as GameSessionEngine.EngineResult.Rejected).reason
            return@withLock ActionResult.Error(reason)
        }
        val persist = session.transport != GameTransport.NEARBY_BLE
        PlayService.removeWild8sCardGuarded(
            context = app,
            ownerPubkey = owner,
            sessionId = session.sessionId,
            round = state.round,
            cardId = cardId,
            usedSlotKey = "${proof.drawSeq}:${proof.slot}",
            persist = persist,
            expectedEpoch = epoch,
            expectedWipeGeneration = gen
        )
        PlayService.drainPendingPrivateForSession(app, owner, applied.session.sessionId, epoch, gen)
        val sent = sendRoomEnvelope(app, owner, applied.session, env)
        PlayService.refresh(app)
        if (sent) {
            ActionResult.Ok(applied.session)
        } else {
            ActionResult.Error("Saved locally, couldn't send right now")
        }
    }

    suspend fun requestDraw(context: Context, sessionId: String): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId)
            ?: return ActionResult.Error("Room not found")
        val state = session.stateJson?.let(Wild8sEngine::decodeState)
            ?: return ActionResult.Error("Round not started yet")
        val env = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.WILD_8S,
            sessionId = session.sessionId,
            seq = nextSeq(session, owner),
            op = GameOp.MOVE,
            payload = mapOf(
                "kind" to Wild8sProtocol.KIND_DRAW_REQ,
                "round" to state.round.toString()
            )
        )
        return applyAndSend(app, owner, session, env, epoch, gen)
    }

    suspend fun catchPlayer(
        context: Context,
        sessionId: String,
        targetPubkey: String
    ): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId)
            ?: return ActionResult.Error("Room not found")
        val state = session.stateJson?.let(Wild8sEngine::decodeState)
            ?: return ActionResult.Error("Round not started yet")
        val target = targetPubkey.trim().lowercase()
        val env = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.WILD_8S,
            sessionId = session.sessionId,
            seq = nextSeq(session, owner),
            op = GameOp.MOVE,
            payload = mapOf(
                "kind" to Wild8sProtocol.KIND_CATCH,
                "round" to state.round.toString(),
                "target" to target
            )
        )
        return applyAndSend(app, owner, session, env, epoch, gen)
    }

    suspend fun fulfillPendingDrawIfHost(
        context: Context,
        sessionId: String,
        expectedEpoch: Long? = null,
        expectedWipeGeneration: Long? = null
    ): ActionResult? =
        drawFulfillMutex.withLock {
            val app = context.applicationContext
            val (owner, session, epoch, gen) = resolveSession(app, sessionId, expectedEpoch, expectedWipeGeneration)
                ?: return@withLock null
            if (session.hostPubkey != owner || session.status != GameSessionStatus.ACTIVE) return@withLock null
            if (session.transport == GameTransport.NEARBY_BLE && !LinkServiceHolder.isRadioRunning()) {
                return@withLock ActionResult.Error("Nearby Bluetooth is off")
            }
            val state = session.stateJson?.let(Wild8sEngine::decodeState) ?: return@withLock null
            val target = state.awaitingDrawFor ?: return@withLock null
            val hostDeck = PlayService.wild8sHandStore.getHostDeck(owner, session.sessionId, state.round)
                ?: return@withLock ActionResult.Error("Host deck unavailable on this device")

            val prepared = Wild8sEngine.prepareDrawGrant(
                session = session,
                state = state,
                hostDeck = hostDeck,
                grantSeq = nextSeq(session, owner)
            ) ?: return@withLock ActionResult.Error("Could not fulfill draw")

            val eng = PlayService.engine(app)
            val res = eng.applyEnvelope(
                ownerPubkeyHex = owner,
                senderPubkeyHex = owner,
                transport = session.transport,
                envelope = prepared.grantEnvelope,
                channelId = session.channelId,
                expectedWipeGeneration = gen,
                shouldContinue = { stillActive(owner, epoch) }
            )
            if (res !is GameSessionEngine.EngineResult.Accepted) {
                val reason = (res as GameSessionEngine.EngineResult.Rejected).reason
                return@withLock ActionResult.Error(reason)
            }

            val dseq = state.drawGrantSeq + 1
            val persist = session.transport != GameTransport.NEARBY_BLE
            PlayService.storeWild8sHostDeckGuarded(
                context = app,
                ownerPubkey = owner,
                deck = prepared.nextHostDeck,
                isUpdate = true,
                persist = persist,
                expectedEpoch = epoch,
                expectedWipeGeneration = gen
            )
            if (target == owner) {
                PlayService.addWild8sDrawnCardsGuarded(
                    context = app,
                    ownerPubkey = owner,
                    sessionId = session.sessionId,
                    round = state.round,
                    drawSeq = dseq,
                    drawnCards = prepared.drawnCards,
                    drawnTokens = prepared.drawnTokens,
                    persist = persist,
                    expectedEpoch = epoch,
                    expectedWipeGeneration = gen
                )
            }
            PlayService.drainPendingPrivateForSession(app, owner, res.session.sessionId, epoch, gen)
            PlayService.refresh(app)

            var allSent = sendRoomEnvelope(app, owner, res.session, prepared.grantEnvelope)
            if (prepared.privateDrawEnvelope != null) {
                if (!sendPrivateEnvelope(app, res.session, target, prepared.privateDrawEnvelope)) {
                    allSent = false
                }
            }
            if (allSent) {
                ActionResult.Ok(res.session)
            } else {
                ActionResult.Error("Draw granted locally, couldn't reach recipient yet")
            }
        }

    suspend fun revealDealIfHost(
        context: Context,
        sessionId: String,
        expectedEpoch: Long? = null,
        expectedWipeGeneration: Long? = null
    ): ActionResult? =
        drawFulfillMutex.withLock {
            val app = context.applicationContext
            val (owner, session, epoch, gen) = resolveSession(app, sessionId, expectedEpoch, expectedWipeGeneration)
                ?: return@withLock null
            if (session.hostPubkey != owner || session.status != GameSessionStatus.ACTIVE) return@withLock null
            if (session.transport == GameTransport.NEARBY_BLE && !LinkServiceHolder.isRadioRunning()) {
                return@withLock ActionResult.Error("Nearby Bluetooth is off")
            }
            val state = session.stateJson?.let(Wild8sEngine::decodeState) ?: return@withLock null
            if (state.phase != Wild8sPhase.ROUND_OVER || state.dealVerified) return@withLock null
            val hostDeck = PlayService.wild8sHandStore.getHostDeck(owner, session.sessionId, state.round)
                ?: return@withLock null
            val env = Wild8sEngine.buildDealRevealEnvelope(session, hostDeck, nextSeq(session, owner))
            applyAndSend(app, owner, session, env, epoch, gen)
        }

    suspend fun nextRound(context: Context, sessionId: String): ActionResult = drawFulfillMutex.withLock {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId)
            ?: return@withLock ActionResult.Error("Room not found")
        if (session.hostPubkey != owner) {
            return@withLock ActionResult.Error("Only the host can start the next round")
        }
        val state = session.stateJson?.let(Wild8sEngine::decodeState)
            ?: return@withLock ActionResult.Error("Round not found")
        val env = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.WILD_8S,
            sessionId = session.sessionId,
            seq = nextSeq(session, owner),
            op = GameOp.MOVE,
            payload = mapOf(
                "kind" to Wild8sProtocol.KIND_NEXT_ROUND,
                "round" to (state.round + 1).toString()
            )
        )
        applyAndSend(app, owner, session, env, epoch, gen)
    }

    suspend fun resign(context: Context, sessionId: String): ActionResult = drawFulfillMutex.withLock {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId)
            ?: return@withLock ActionResult.Error("Room not found")
        val env = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.WILD_8S,
            sessionId = session.sessionId,
            seq = nextSeq(session, owner),
            op = GameOp.RESIGN
        )
        applyAndSend(app, owner, session, env, epoch, gen)
    }

    private suspend fun applyAndSend(
        app: Context,
        owner: String,
        session: GameSession,
        env: GameEnvelope,
        epoch: Long,
        gen: Long
    ): ActionResult {
        if (session.transport == GameTransport.NEARBY_BLE && !LinkServiceHolder.isRadioRunning()) {
            return ActionResult.Error("Nearby Bluetooth is off")
        }
        val eng = PlayService.engine(app)
        val res = eng.applyEnvelope(
            ownerPubkeyHex = owner,
            senderPubkeyHex = owner,
            transport = session.transport,
            envelope = env,
            channelId = session.channelId,
            expectedWipeGeneration = gen,
            shouldContinue = { stillActive(owner, epoch) },
            onAppliedStep = { prevSession, nextSession, stepSender, appliedEnv ->
                PlayService.recordStepOutcome(app, owner, prevSession, nextSession, stepSender, appliedEnv, epoch, gen)
            }
        )
        if (res !is GameSessionEngine.EngineResult.Accepted) {
            val reason = (res as GameSessionEngine.EngineResult.Rejected).reason
            return ActionResult.Error(reason)
        }
        PlayService.drainPendingPrivateForSession(app, owner, res.session.sessionId, epoch, gen)
        val sent = sendRoomEnvelope(app, owner, res.session, env)
        PlayService.refresh(app)
        return if (sent) {
            ActionResult.Ok(res.session)
        } else {
            ActionResult.Error("Saved locally, couldn't send right now")
        }
    }

    private suspend fun sendRoomEnvelope(
        app: Context,
        owner: String,
        session: GameSession,
        env: GameEnvelope
    ): Boolean = when (session.transport) {
        GameTransport.NEARBY_BLE -> PlayService.sendBleEnvelope(env)
        GameTransport.DIRECT_MESSAGE -> {
            val peer = session.channelId?.trim()?.lowercase()
                ?.takeIf { Wild8sProtocol.HEX64.matches(it) && it != owner }
                ?: return false
            PlayService.sendNostrGameEnvelope(app, listOf(peer), env)
        }
        GameTransport.CIRCLE -> {
            val expectedChannel = session.channelId?.trim()?.lowercase() ?: return false
            val circle = CircleService.circles.value.firstOrNull {
                it.accepted && it.circleId.trim().lowercase() == expectedChannel
            } ?: return false
            val members = circle.members.map { it.trim().lowercase() }.distinct().sorted()
            if (owner !in members) return false
            if (CircleProtocol.computeCircleId(members) != expectedChannel) return false
            val recipients = members.filter { it != owner }
            if (recipients.isEmpty()) false else PlayService.sendNostrGameEnvelope(app, recipients, env)
        }
    }

    private suspend fun sendPrivateEnvelope(
        app: Context,
        session: GameSession,
        peerPubkey: String,
        env: GameEnvelope
    ): Boolean = when (session.transport) {
        GameTransport.NEARBY_BLE ->
            PlayService.sendBleEnvelope(env, targetPeerId = peerPubkey)
        GameTransport.CIRCLE,
        GameTransport.DIRECT_MESSAGE ->
            PlayService.sendNostrGameEnvelope(app, listOf(peerPubkey), env)
    }

    private fun resolveSession(
        app: Context,
        sessionId: String,
        expectedEpoch: Long? = null,
        expectedWipeGeneration: Long? = null
    ): ResolvedSession? {
        val epoch = PlayService.currentEpoch()
        val gen = GameSessionStore.wipeGeneration()
        if (expectedEpoch != null && epoch != expectedEpoch) return null
        if (expectedWipeGeneration != null && gen != expectedWipeGeneration) return null
        val account = FeedAccount.state.value
        if (account.wiping) return null
        val owner = account.publicKeyHex?.trim()?.lowercase()
            ?.takeIf { Wild8sProtocol.HEX64.matches(it) } ?: return null
        val session = PlayService.engine(app).getSession(owner, sessionId, gen) { stillActive(owner, epoch) }
            ?: return null
        if (session.game != GameKind.WILD_8S) return null
        return ResolvedSession(owner, session, epoch, gen)
    }

    private fun nextSeq(session: GameSession, owner: String): Long =
        (session.lastSeqByPlayer[owner] ?: -1L) + 1L
}
