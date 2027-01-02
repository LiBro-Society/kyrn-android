package app.kyrn.play.impostor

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

object ImpostorController {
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
            ?.takeIf { ImpostorProtocol.HEX64.matches(it) }
            ?: return ActionResult.Error("No active account")
        if (!circle.accepted) return ActionResult.Error("Accept the Circle first")
        val members = circle.members.map { it.trim().lowercase() }.distinct().sorted()
        if (owner !in members || members.size !in ImpostorProtocol.MIN_PLAYERS..ImpostorProtocol.MAX_PLAYERS) {
            return ActionResult.Error("Circle must have 4–10 members")
        }
        val circleId = CircleProtocol.computeCircleId(members)
            ?: return ActionResult.Error("Invalid Circle")
        if (circleId != circle.circleId.trim().lowercase()) {
            return ActionResult.Error("Circle ID mismatch")
        }

        val eng = PlayService.engine(app)
        val (res, env) = eng.createLobby(
            ownerPubkeyHex = owner,
            game = GameKind.IMPOSTOR,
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

    fun createNearbyLobby(context: Context): ActionResult {
        val session = PlayService.startNearbyLobby(context.applicationContext, GameKind.IMPOSTOR)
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
            game = GameKind.IMPOSTOR,
            sessionId = session.sessionId,
            seq = nextSeq(session, owner),
            op = GameOp.JOIN
        )
        return applyAndSend(app, owner, session, env, epoch, gen)
    }

    suspend fun startAndDeal(
        context: Context,
        sessionId: String,
        requestedDeckId: String = ImpostorWordDecks.RANDOM_DECK_ID,
        requestedImpostorCount: Int = 1
    ): ActionResult {
        val app = context.applicationContext
        val (owner, initialSession, epoch, gen) = resolveSession(app, sessionId)
            ?: return ActionResult.Error("Room not found")
        if (initialSession.hostPubkey != owner) {
            return ActionResult.Error("Only the host can deal")
        }
        if (initialSession.players.size < ImpostorProtocol.MIN_PLAYERS) {
            return ActionResult.Error("Need at least ${ImpostorProtocol.MIN_PLAYERS} players")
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
                game = GameKind.IMPOSTOR,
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

        val state = current.stateJson?.let(ImpostorEngine::decodeState) ?: ImpostorState()
        if (state.phase != ImpostorPhase.WAITING_DEAL) {
            return ActionResult.Error("Round already dealt")
        }

        val deal = ImpostorEngine.prepareDeal(
            session = current,
            round = state.round,
            commitSeq = nextSeq(current, owner),
            requestedDeckId = requestedDeckId,
            requestedImpostorCount = requestedImpostorCount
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
        PlayService.storeImpostorHostSecretGuarded(app, owner, deal.hostSecret, persist, epoch, gen)
        PlayService.storeImpostorRoleGuarded(app, owner, deal.hostRole, persist, epoch, gen)
        PlayService.refresh(app)

        var allSent = true
        if (startEnv != null) {
            if (!sendRoomEnvelope(app, owner, current, startEnv)) allSent = false
        }
        if (!sendRoomEnvelope(app, owner, current, deal.commitEnvelope)) allSent = false

        for ((peerPubkey, roleEnv) in deal.peerRoleEnvelopes) {
            val roleSent = when (current.transport) {
                GameTransport.NEARBY_BLE ->
                    PlayService.sendBleEnvelope(roleEnv, targetPeerId = peerPubkey)
                GameTransport.CIRCLE ->
                    PlayService.sendNostrGameEnvelope(app, listOf(peerPubkey), roleEnv)
                GameTransport.DIRECT_MESSAGE -> false
            }
            if (!roleSent) allSent = false
        }

        return if (allSent) {
            ActionResult.Ok(current)
        } else {
            ActionResult.Error("Deal started, some players could not be reached")
        }
    }

    suspend fun submitClue(context: Context, sessionId: String, rawText: String): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId)
            ?: return ActionResult.Error("Room not found")
        val state = session.stateJson?.let(ImpostorEngine::decodeState)
            ?: return ActionResult.Error("Round not started yet")
        val clean = ImpostorEngine.sanitizeAndValidateClue(rawText)
            ?: return ActionResult.Error("Enter a short clue (1–48 characters)")
        val env = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.IMPOSTOR,
            sessionId = session.sessionId,
            seq = nextSeq(session, owner),
            op = GameOp.MOVE,
            payload = mapOf(
                "kind" to ImpostorProtocol.KIND_CLUE,
                "round" to state.round.toString(),
                "text" to clean
            )
        )
        return applyAndSend(app, owner, session, env, epoch, gen)
    }

    suspend fun castVote(context: Context, sessionId: String, targetPubkey: String): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId)
            ?: return ActionResult.Error("Room not found")
        val state = session.stateJson?.let(ImpostorEngine::decodeState)
            ?: return ActionResult.Error("Round not started yet")
        val target = targetPubkey.trim().lowercase()
        val env = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.IMPOSTOR,
            sessionId = session.sessionId,
            seq = nextSeq(session, owner),
            op = GameOp.MOVE,
            payload = mapOf(
                "kind" to ImpostorProtocol.KIND_VOTE,
                "round" to state.round.toString(),
                "target" to target
            )
        )
        return applyAndSend(app, owner, session, env, epoch, gen)
    }

    suspend fun revealRound(context: Context, sessionId: String): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId)
            ?: return ActionResult.Error("Room not found")
        if (session.hostPubkey != owner) {
            return ActionResult.Error("Only the host can reveal")
        }
        val state = session.stateJson?.let(ImpostorEngine::decodeState)
            ?: return ActionResult.Error("Round not started yet")
        val secret = PlayService.impostorRoleStore.getHostSecret(owner, session.sessionId, state.round)
            ?: return ActionResult.Error("Deal secret unavailable on this device")
        val env = ImpostorEngine.buildRevealEnvelope(session, secret, nextSeq(session, owner))
        return applyAndSend(app, owner, session, env, epoch, gen)
    }

    suspend fun nextRound(context: Context, sessionId: String): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId)
            ?: return ActionResult.Error("Room not found")
        if (session.hostPubkey != owner) {
            return ActionResult.Error("Only the host can start the next round")
        }
        val state = session.stateJson?.let(ImpostorEngine::decodeState)
            ?: return ActionResult.Error("Round not found")
        val env = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.IMPOSTOR,
            sessionId = session.sessionId,
            seq = nextSeq(session, owner),
            op = GameOp.MOVE,
            payload = mapOf(
                "kind" to ImpostorProtocol.KIND_NEXT_ROUND,
                "round" to (state.round + 1).toString()
            )
        )
        return applyAndSend(app, owner, session, env, epoch, gen)
    }

    suspend fun resign(context: Context, sessionId: String): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId)
            ?: return ActionResult.Error("Room not found")
        val env = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.IMPOSTOR,
            sessionId = session.sessionId,
            seq = nextSeq(session, owner),
            op = GameOp.RESIGN
        )
        return applyAndSend(app, owner, session, env, epoch, gen)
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
        val canContinue = { stillActive(owner, epoch) }
        val eng = PlayService.engine(app)
        val res = eng.applyEnvelope(
            ownerPubkeyHex = owner,
            senderPubkeyHex = owner,
            transport = session.transport,
            envelope = env,
            channelId = session.channelId,
            expectedWipeGeneration = gen,
            shouldContinue = canContinue,
            onAppliedStep = { prevSession, nextSession, stepSender, appliedEnv ->
                PlayService.recordStepOutcome(app, owner, prevSession, nextSession, stepSender, appliedEnv, epoch, gen)
            }
        )
        if (res !is GameSessionEngine.EngineResult.Accepted) {
            val reason = (res as GameSessionEngine.EngineResult.Rejected).reason
            return ActionResult.Error(reason)
        }
        PlayService.drainPendingPrivateForSession(app, owner, res.session.sessionId, epoch, gen)
        PlayService.refresh(app)
        val sent = sendRoomEnvelope(app, owner, session, env)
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
        GameTransport.DIRECT_MESSAGE -> false
    }

    private fun resolveSession(app: Context, sessionId: String): ResolvedSession? {
        val epoch = PlayService.currentEpoch()
        val gen = GameSessionStore.wipeGeneration()
        val account = FeedAccount.state.value
        if (account.wiping) return null
        val owner = account.publicKeyHex?.trim()?.lowercase()
            ?.takeIf { ImpostorProtocol.HEX64.matches(it) } ?: return null
        val session = PlayService.engine(app).getSession(owner, sessionId, gen) { stillActive(owner, epoch) }
            ?: return null
        if (session.game != GameKind.IMPOSTOR) return null
        return ResolvedSession(owner, session, epoch, gen)
    }

    private fun nextSeq(session: GameSession, owner: String): Long =
        (session.lastSeqByPlayer[owner] ?: -1L) + 1L
}
