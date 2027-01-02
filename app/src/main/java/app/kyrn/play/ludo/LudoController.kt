package app.kyrn.play.ludo

import android.content.Context
import app.kyrn.circles.Circle
import app.kyrn.circles.CircleProtocol
import app.kyrn.circles.CircleService
import app.kyrn.feed.FeedAccount
import app.kyrn.play.core.CommitRevealRng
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

enum class LudoAutoAction { NONE, COMMIT, REVEAL, PASS }

enum class LudoRollPhase { WAITING_ROLL, COMMITTING, REVEALING, READY, OVER }

object LudoAutoPlanner {
    fun rollPhase(session: GameSession): LudoRollPhase {
        if (session.status != GameSessionStatus.ACTIVE) return LudoRollPhase.OVER
        val state = LudoEngine.stateForSession(session) ?: return LudoRollPhase.OVER
        if (state.winnerPubkey != null) return LudoRollPhase.OVER
        val current = session.commitRound?.takeIf { it.roundSeq == state.rollSeq }
            ?: return LudoRollPhase.WAITING_ROLL
        val everyone = session.players.toSet()
        if (current.commitments.isEmpty()) return LudoRollPhase.WAITING_ROLL
        if (current.commitments.keys != everyone) return LudoRollPhase.COMMITTING
        if (current.reveals.keys != everyone) return LudoRollPhase.REVEALING
        return LudoRollPhase.READY
    }

    fun plan(session: GameSession, ownerPubkey: String): LudoAutoAction {
        val owner = ownerPubkey.trim().lowercase()
        if (session.game != GameKind.LUDO || owner !in session.players) return LudoAutoAction.NONE
        val state = LudoEngine.stateForSession(session) ?: return LudoAutoAction.NONE
        val active = session.players.getOrNull(session.turnIndex) ?: return LudoAutoAction.NONE
        val current = session.commitRound?.takeIf { it.roundSeq == state.rollSeq }
        return when (rollPhase(session)) {
            LudoRollPhase.OVER, LudoRollPhase.WAITING_ROLL -> LudoAutoAction.NONE
            LudoRollPhase.COMMITTING -> {
                val round = current ?: return LudoAutoAction.NONE
                if (owner != active && owner !in round.commitments && active in round.commitments) {
                    LudoAutoAction.COMMIT
                } else {
                    LudoAutoAction.NONE
                }
            }
            LudoRollPhase.REVEALING -> {
                val round = current ?: return LudoAutoAction.NONE
                if (owner !in round.reveals) LudoAutoAction.REVEAL else LudoAutoAction.NONE
            }
            LudoRollPhase.READY -> {
                if (owner != active) return LudoAutoAction.NONE
                val dice = LudoEngine.currentDice(session) ?: return LudoAutoAction.NONE
                val seat = state.seats.indexOf(owner)
                val activeSeats = session.players.map { state.seats.indexOf(it) }.toSet()
                val live = LudoRules.withInertSeats(state, activeSeats)
                if (LudoRules.legalTokenMoves(live, seat, dice).isEmpty()) LudoAutoAction.PASS else LudoAutoAction.NONE
            }
        }
    }

    fun canRoll(session: GameSession, ownerPubkey: String): Boolean {
        val owner = ownerPubkey.trim().lowercase()
        if (session.status != GameSessionStatus.ACTIVE) return false
        if (session.players.getOrNull(session.turnIndex) != owner) return false
        val state = LudoEngine.stateForSession(session) ?: return false
        if (state.winnerPubkey != null) return false
        val current = session.commitRound?.takeIf { it.roundSeq == state.rollSeq } ?: return true
        return owner !in current.commitments
    }
}

object LudoController {
    private val actionMutex = Mutex()
    const val CIRCLE_MIN_MEMBERS = 3

    sealed class ActionResult {
        data class Ok(val session: GameSession) : ActionResult()
        data class Error(val message: String) : ActionResult()
    }

    fun startNearbyLobby(context: Context): ActionResult {
        val session = PlayService.startNearbyLobby(context.applicationContext, GameKind.LUDO)
            ?: return ActionResult.Error("Turn on Nearby Bluetooth to host a lobby")
        return ActionResult.Ok(session)
    }

    suspend fun startCircleLobby(context: Context, circle: Circle): ActionResult {
        val app = context.applicationContext
        val epoch = PlayService.currentEpoch()
        val gen = GameSessionStore.wipeGeneration()
        val owner = activeOwner() ?: return ActionResult.Error("No active account")
        if (!circle.accepted) return ActionResult.Error("Accept the Circle first")
        val members = circle.members.map { it.trim().lowercase() }.distinct().sorted()
        if (owner !in members || members.size !in CIRCLE_MIN_MEMBERS..LudoProtocol.MAX_PLAYERS) {
            return ActionResult.Error("Circle must have 3–4 members")
        }
        val circleId = CircleProtocol.computeCircleId(members)
            ?: return ActionResult.Error("Invalid Circle")
        if (circleId != circle.circleId.trim().lowercase()) {
            return ActionResult.Error("Circle ID mismatch")
        }
        val eng = PlayService.engine(app)
        val (res, env) = eng.createLobby(
            ownerPubkeyHex = owner,
            game = GameKind.LUDO,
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
        val sent = PlayService.sendNostrGameEnvelope(app, members.filter { it != owner }, env)
        return if (sent) ActionResult.Ok(res.session) else ActionResult.Error("Lobby saved locally, couldn't reach relays yet")
    }

    suspend fun startDmLobby(context: Context, peerPubkeyHex: String): ActionResult {
        val app = context.applicationContext
        val epoch = PlayService.currentEpoch()
        val gen = GameSessionStore.wipeGeneration()
        val owner = activeOwner() ?: return ActionResult.Error("No active account")
        val peer = peerPubkeyHex.trim().lowercase()
        if (!LudoProtocol.HEX64.matches(peer) || peer == owner) {
            return ActionResult.Error("Pick a valid contact")
        }
        if (BlockedPeerStore.isAccountBlocked(app, peer)) {
            return ActionResult.Error("Contact is blocked")
        }
        val eng = PlayService.engine(app)
        val (res, env) = eng.createLobby(
            ownerPubkeyHex = owner,
            game = GameKind.LUDO,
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
        return if (sent) ActionResult.Ok(res.session) else ActionResult.Error("Match saved locally, couldn't reach relays yet")
    }

    suspend fun joinLobby(context: Context, sessionId: String): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId) ?: return ActionResult.Error("Room not found")
        if (session.status != GameSessionStatus.LOBBY) return ActionResult.Error("Game already started")
        if (owner in session.players) return ActionResult.Ok(session)
        return applyAndSend(app, owner, session, envelope(session, owner, GameOp.JOIN), epoch, gen)
    }

    suspend fun startMatch(context: Context, sessionId: String): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId) ?: return ActionResult.Error("Room not found")
        if (session.hostPubkey != owner) return ActionResult.Error("Only the host can start")
        if (session.status != GameSessionStatus.LOBBY) return ActionResult.Error("Match already started")
        if (session.players.size < LudoProtocol.MIN_PLAYERS) {
            return ActionResult.Error("Need at least ${LudoProtocol.MIN_PLAYERS} players")
        }
        if (session.transport == GameTransport.NEARBY_BLE && !LinkServiceHolder.isRadioRunning()) {
            return ActionResult.Error("Nearby Bluetooth is off")
        }
        return applyAndSend(
            app,
            owner,
            session,
            envelope(session, owner, GameOp.START, GameSessionEngine.buildStartPayload(session.players)),
            epoch,
            gen
        )
    }

    suspend fun autoRespondIfNeeded(
        context: Context,
        sessionId: String,
        expectedEpoch: Long? = null,
        expectedWipeGeneration: Long? = null
    ): ActionResult? {
        if (expectedEpoch != null && PlayService.currentEpoch() != expectedEpoch) return null
        if (expectedWipeGeneration != null && GameSessionStore.wipeGeneration() != expectedWipeGeneration) return null
        val app = context.applicationContext
        val (owner, session) = resolveSession(app, sessionId, expectedEpoch, expectedWipeGeneration) ?: return null
        if (session.status != GameSessionStatus.ACTIVE) return null
        if (session.transport == GameTransport.NEARBY_BLE && !LinkServiceHolder.isRadioRunning()) {
            return null
        }
        return when (LudoAutoPlanner.plan(session, owner)) {
            LudoAutoAction.COMMIT -> commitDiceRoll(app, sessionId, expectedEpoch, expectedWipeGeneration)
            LudoAutoAction.REVEAL -> revealDiceRoll(app, sessionId, expectedEpoch, expectedWipeGeneration)
            else -> null
        }
    }

    suspend fun commitDiceRoll(
        context: Context,
        sessionId: String,
        expectedEpoch: Long? = null,
        expectedWipeGeneration: Long? = null
    ): ActionResult = actionMutex.withLock {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId, expectedEpoch, expectedWipeGeneration)
            ?: return@withLock ActionResult.Error("Room not found")
        if (session.status != GameSessionStatus.ACTIVE) return@withLock ActionResult.Error("Match not started")
        if (session.transport == GameTransport.NEARBY_BLE && !LinkServiceHolder.isRadioRunning()) {
            return@withLock ActionResult.Error("Nearby Bluetooth is off")
        }
        val state = LudoEngine.stateForSession(session) ?: return@withLock ActionResult.Error("Corrupt match state")
        if (state.winnerPubkey != null) return@withLock ActionResult.Error("Match already won")
        val roundSeq = state.rollSeq
        val current = session.commitRound
        if (current != null && current.roundSeq == roundSeq && owner in current.commitments) {
            return@withLock ActionResult.Ok(session)
        }
        val persist = session.transport != GameTransport.NEARBY_BLE
        val store = PlayService.ludoNonceStore
        if (current != null && current.roundSeq == roundSeq && current.commitments.isEmpty() &&
            store.get(owner, session.sessionId, roundSeq) != null
        ) {
            PlayService.removeLudoNonceGuarded(app, owner, session.sessionId, roundSeq, persist, epoch, gen)
        }
        val nonce = store.get(owner, session.sessionId, roundSeq) ?: run {
            val fresh = CommitRevealRng.generateNonceHex()
            if (!PlayService.putLudoNonceGuarded(app, owner, session.sessionId, roundSeq, fresh, persist, epoch, gen)) {
                return@withLock ActionResult.Error("Could not prepare dice")
            }
            fresh
        }
        if (roundSeq > 0L) {
            PlayService.removeLudoNonceGuarded(app, owner, session.sessionId, roundSeq - 1L, persist, epoch, gen)
        }
        val commitment = try {
            CommitRevealRng.computeCommitment(nonce, session.sessionId, roundSeq, owner)
        } catch (_: IllegalArgumentException) {
            return@withLock ActionResult.Error("Could not prepare dice")
        }
        val env = envelope(
            session, owner, GameOp.COMMIT,
            mapOf("hash" to commitment, "round" to roundSeq.toString())
        )
        applyAndSend(app, owner, session, env, epoch, gen)
    }

    suspend fun revealDiceRoll(
        context: Context,
        sessionId: String,
        expectedEpoch: Long? = null,
        expectedWipeGeneration: Long? = null
    ): ActionResult = actionMutex.withLock {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId, expectedEpoch, expectedWipeGeneration)
            ?: return@withLock ActionResult.Error("Room not found")
        if (session.transport == GameTransport.NEARBY_BLE && !LinkServiceHolder.isRadioRunning()) {
            return@withLock ActionResult.Error("Nearby Bluetooth is off")
        }
        val state = LudoEngine.stateForSession(session) ?: return@withLock ActionResult.Error("Corrupt match state")
        val round = session.commitRound?.takeIf { it.roundSeq == state.rollSeq }
            ?: return@withLock ActionResult.Error("No dice roll in progress")
        if (owner in round.reveals) return@withLock ActionResult.Ok(session)
        if (round.commitments.keys != session.players.toSet()) {
            return@withLock ActionResult.Error("Waiting for everyone to roll")
        }
        val nonce = PlayService.ludoNonceStore.get(owner, session.sessionId, round.roundSeq)
            ?: return@withLock ActionResult.Error("Dice secret is not on this device")
        val env = envelope(
            session, owner, GameOp.REVEAL,
            mapOf("nonce" to nonce, "round" to round.roundSeq.toString())
        )
        val persist = session.transport != GameTransport.NEARBY_BLE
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
            return@withLock ActionResult.Error((res as GameSessionEngine.EngineResult.Rejected).reason)
        }
        PlayService.removeLudoNonceGuarded(app, owner, session.sessionId, round.roundSeq, persist, epoch, gen)
        PlayService.refresh(app)
        val sent = sendRoomEnvelope(app, owner, res.session, env)
        if (sent) ActionResult.Ok(res.session) else ActionResult.Error("Saved locally, couldn't send right now")
    }

    suspend fun submitTokenMove(context: Context, sessionId: String, tokenIndex: Int): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId) ?: return ActionResult.Error("Room not found")
        val state = LudoEngine.stateForSession(session) ?: return ActionResult.Error("Corrupt match state")
        if (tokenIndex !in 0 until LudoProtocol.TOKENS_PER_PLAYER) return ActionResult.Error("Invalid token")
        if (session.players.getOrNull(session.turnIndex) != owner) return ActionResult.Error("Not your turn")
        val dice = LudoEngine.currentDice(session) ?: return ActionResult.Error("Roll the dice first")
        val seat = state.seats.indexOf(owner)
        val activeSeats = session.players.map { state.seats.indexOf(it) }.toSet()
        val live = LudoRules.withInertSeats(state, activeSeats)
        if (tokenIndex !in LudoRules.legalTokenMoves(live, seat, dice)) {
            return ActionResult.Error("That token can't move")
        }
        val env = envelope(
            session, owner, GameOp.MOVE,
            mapOf(
                "action" to LudoProtocol.ACTION_MOVE,
                "roll" to state.rollSeq.toString(),
                "token" to tokenIndex.toString()
            )
        )
        return applyAndSend(app, owner, session, env, epoch, gen)
    }

    suspend fun submitPass(context: Context, sessionId: String): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId) ?: return ActionResult.Error("Room not found")
        val state = LudoEngine.stateForSession(session) ?: return ActionResult.Error("Corrupt match state")
        if (session.players.getOrNull(session.turnIndex) != owner) return ActionResult.Error("Not your turn")
        LudoEngine.currentDice(session) ?: return ActionResult.Error("Roll the dice first")
        val env = envelope(
            session, owner, GameOp.MOVE,
            mapOf("action" to LudoProtocol.ACTION_PASS, "roll" to state.rollSeq.toString())
        )
        return applyAndSend(app, owner, session, env, epoch, gen)
    }

    suspend fun resign(context: Context, sessionId: String): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId) ?: return ActionResult.Error("Room not found")
        val persist = session.transport != GameTransport.NEARBY_BLE
        val res = applyAndSend(app, owner, session, envelope(session, owner, GameOp.RESIGN), epoch, gen)
        if (res is ActionResult.Ok) {
            PlayService.clearLudoSessionNoncesGuarded(app, owner, session.sessionId, persist, epoch, gen)
        }
        return res
    }

    private fun envelope(
        session: GameSession,
        owner: String,
        op: GameOp,
        payload: Map<String, String> = emptyMap()
    ): GameEnvelope = GameEnvelope(
        version = GameWireCodec.WIRE_VERSION,
        game = GameKind.LUDO,
        sessionId = session.sessionId,
        seq = (session.lastSeqByPlayer[owner] ?: -1L) + 1L,
        op = op,
        payload = payload
    )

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
            return ActionResult.Error((res as GameSessionEngine.EngineResult.Rejected).reason)
        }
        PlayService.refresh(app)
        val sent = sendRoomEnvelope(app, owner, res.session, env)
        return if (sent) ActionResult.Ok(res.session) else ActionResult.Error("Saved locally, couldn't send right now")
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
                ?.takeIf { LudoProtocol.HEX64.matches(it) && it != owner }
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

    private fun activeOwner(): String? {
        val account = FeedAccount.state.value
        if (account.wiping) return null
        return account.publicKeyHex?.trim()?.lowercase()?.takeIf { LudoProtocol.HEX64.matches(it) }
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
        val owner = activeOwner() ?: return null
        val session = PlayService.engine(app).getSession(owner, sessionId, gen) { stillActive(owner, epoch) }
            ?: return null
        if (session.game != GameKind.LUDO) return null
        return ResolvedSession(owner, session, epoch, gen)
    }
}
