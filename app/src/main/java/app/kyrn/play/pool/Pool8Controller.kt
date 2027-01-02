package app.kyrn.play.pool

import android.content.Context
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

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object Pool8Controller {
    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private const val MAX_CACHED_FRAME_ENTRIES = 8

    data class ReplayFrames(
        val ownerPubkey: String,
        val sessionId: String,
        val stateHash: String,
        val frames: List<LongArray>
    )

    private val frameLock = Any()
    private val frameCache = LinkedHashMap<String, ReplayFrames>(MAX_CACHED_FRAME_ENTRIES + 1, 0.75f, true)
    private val _framesBySession = MutableStateFlow<Map<String, ReplayFrames>>(emptyMap())
    val framesBySession: StateFlow<Map<String, ReplayFrames>> = _framesBySession.asStateFlow()

    fun flowKey(ownerPubkey: String, sessionId: String): String =
        "${ownerPubkey.trim().lowercase()}:${sessionId.trim().lowercase()}"

    internal fun publishFrames(
        ownerPubkey: String,
        sessionId: String,
        stateHash: String,
        frames: List<LongArray>
    ) {
        if (frames.isEmpty()) return
        val normOwner = ownerPubkey.trim().lowercase()
        val normSid = sessionId.trim().lowercase()
        if (!HEX64.matches(normOwner) || !GameWireCodec.SESSION_ID_REGEX.matches(normSid)) return
        val key = flowKey(normOwner, normSid)
        val entry = ReplayFrames(normOwner, normSid, stateHash, frames)
        synchronized(frameLock) {
            frameCache[key] = entry
            while (frameCache.size > MAX_CACHED_FRAME_ENTRIES) {
                val eldest = frameCache.keys.firstOrNull() ?: break
                frameCache.remove(eldest)
            }
            _framesBySession.value = LinkedHashMap(frameCache)
        }
    }

    fun clearOtherOwners(keepOwnerPubkey: String) {
        val keep = keepOwnerPubkey.trim().lowercase()
        if (!HEX64.matches(keep)) {
            clearFrames()
            return
        }
        synchronized(frameLock) {
            val it = frameCache.entries.iterator()
            var changed = false
            while (it.hasNext()) {
                if (it.next().value.ownerPubkey != keep) {
                    it.remove()
                    changed = true
                }
            }
            if (changed) {
                _framesBySession.value = LinkedHashMap(frameCache)
            }
        }
    }

    fun clearBleRooms(bleSessionIds: Set<String>) {
        if (bleSessionIds.isEmpty()) return
        val targets = bleSessionIds.asSequence()
            .map { it.trim().lowercase() }
            .filter { GameWireCodec.SESSION_ID_REGEX.matches(it) }
            .toSet()
        if (targets.isEmpty()) return
        synchronized(frameLock) {
            val it = frameCache.entries.iterator()
            var changed = false
            while (it.hasNext()) {
                if (it.next().value.sessionId in targets) {
                    it.remove()
                    changed = true
                }
            }
            if (changed) {
                _framesBySession.value = LinkedHashMap(frameCache)
            }
        }
    }

    fun clearFrames() {
        synchronized(frameLock) {
            frameCache.clear()
            _framesBySession.value = emptyMap()
        }
    }

    sealed class ActionResult {
        data class Ok(
            val session: GameSession,
            val simulation: Pool8Physics.SimulationResult? = null
        ) : ActionResult()

        data class Error(val message: String) : ActionResult()
    }

    fun createNearbyLobby(context: Context): ActionResult {
        val session = PlayService.startNearbyLobby(context.applicationContext, GameKind.POOL_8)
            ?: return ActionResult.Error("Turn on Nearby Bluetooth to host a lobby")
        return ActionResult.Ok(session)
    }

    suspend fun createDmMatch(context: Context, peerPubkeyHex: String): ActionResult {
        val app = context.applicationContext
        val epoch = PlayService.currentEpoch()
        val gen = GameSessionStore.wipeGeneration()
        val account = FeedAccount.state.value
        if (account.wiping) return ActionResult.Error("Account is wiping")
        val owner = account.publicKeyHex?.trim()?.lowercase()
            ?.takeIf { HEX64.matches(it) }
            ?: return ActionResult.Error("No active account")
        val peer = peerPubkeyHex.trim().lowercase()
        if (!HEX64.matches(peer) || peer == owner) {
            return ActionResult.Error("Pick a valid contact")
        }
        if (BlockedPeerStore.isAccountBlocked(app, peer)) {
            return ActionResult.Error("Contact is blocked")
        }

        val eng = PlayService.engine(app)
        val (res, env) = eng.createLobby(
            ownerPubkeyHex = owner,
            game = GameKind.POOL_8,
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

    suspend fun joinLobby(context: Context, sessionId: String): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId)
            ?: return ActionResult.Error("Match not found")
        if (session.status != GameSessionStatus.LOBBY) {
            return ActionResult.Error("Match already started")
        }
        if (owner in session.players) return ActionResult.Ok(session)
        val env = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.POOL_8,
            sessionId = session.sessionId,
            seq = nextSeq(session, owner),
            op = GameOp.JOIN
        )
        return applyAndSend(app, owner, session, env, epoch, gen)
    }

    suspend fun startMatch(context: Context, sessionId: String): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId)
            ?: return ActionResult.Error("Match not found")
        if (session.hostPubkey != owner) {
            return ActionResult.Error("Only the host can start")
        }
        if (session.players.size != 2) {
            return ActionResult.Error("Waiting for an opponent to join")
        }
        if (session.transport == GameTransport.NEARBY_BLE && !LinkServiceHolder.isRadioRunning()) {
            return ActionResult.Error("Nearby Bluetooth is off")
        }
        val env = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.POOL_8,
            sessionId = session.sessionId,
            seq = nextSeq(session, owner),
            op = GameOp.START,
            payload = GameSessionEngine.buildStartPayload(session.players)
        )
        return applyAndSend(app, owner, session, env, epoch, gen)
    }

    suspend fun submitShot(
        context: Context,
        sessionId: String,
        shot: PoolShotVector
    ): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId)
            ?: return ActionResult.Error("Match not found")
        if (session.status != GameSessionStatus.ACTIVE) {
            return ActionResult.Error("Match is not active")
        }
        if (session.players.size != 2) {
            return ActionResult.Error("Waiting for an opponent")
        }
        val state = if (session.stateJson == null) {
            Pool8Rules.initialState()
        } else {
            Pool8Engine.decodeState(session.stateJson)
                ?: return ActionResult.Error("Corrupt table state")
        }
        if (session.players[state.activePlayerIndex] != owner) {
            return ActionResult.Error("Not your turn")
        }
        val outcome = Pool8Rules.applyShot(state, shot, recordFrames = true)
        if (outcome.rejectedReason != null) {
            return ActionResult.Error(outcome.rejectedReason)
        }
        val payload = Pool8Engine.encodeShotPayload(shot, outcome.nextState.stateHash)
        val env = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.POOL_8,
            sessionId = session.sessionId,
            seq = nextSeq(session, owner),
            op = GameOp.MOVE,
            payload = payload
        )
        return applyAndSend(
            app = app,
            owner = owner,
            session = session,
            env = env,
            epoch = epoch,
            gen = gen,
            simulation = outcome.simulation,
            preRefreshFrames = {
                PlayService.publishPool8FramesGuarded(
                    ownerPubkey = owner,
                    sessionId = session.sessionId,
                    stateHash = outcome.nextState.stateHash,
                    frames = outcome.simulation.frames,
                    expectedEpoch = epoch
                )
            }
        )
    }

    suspend fun resign(context: Context, sessionId: String): ActionResult {
        val app = context.applicationContext
        val (owner, session, epoch, gen) = resolveSession(app, sessionId)
            ?: return ActionResult.Error("Match not found")
        val env = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.POOL_8,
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
        gen: Long,
        simulation: Pool8Physics.SimulationResult? = null,
        preRefreshFrames: (() -> Unit)? = null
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
        preRefreshFrames?.invoke()
        PlayService.refresh(app)
        val sent = sendMatchEnvelope(app, owner, session, env)
        return if (sent) {
            ActionResult.Ok(res.session, simulation)
        } else {
            ActionResult.Error("Saved locally, couldn't send right now")
        }
    }

    private suspend fun sendMatchEnvelope(
        app: Context,
        owner: String,
        session: GameSession,
        env: GameEnvelope
    ): Boolean = when (session.transport) {
        GameTransport.NEARBY_BLE -> PlayService.sendBleEnvelope(env)
        GameTransport.DIRECT_MESSAGE -> {
            val peer = session.channelId?.trim()?.lowercase()
                ?.takeIf { HEX64.matches(it) && it != owner }
                ?: return false
            PlayService.sendNostrGameEnvelope(app, listOf(peer), env)
        }
        GameTransport.CIRCLE -> false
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

    private fun resolveSession(app: Context, sessionId: String): ResolvedSession? {
        val epoch = PlayService.currentEpoch()
        val gen = GameSessionStore.wipeGeneration()
        val account = FeedAccount.state.value
        if (account.wiping) return null
        val owner = account.publicKeyHex?.trim()?.lowercase()
            ?.takeIf { HEX64.matches(it) } ?: return null
        val session = PlayService.engine(app).getSession(owner, sessionId, gen) { stillActive(owner, epoch) }
            ?: return null
        if (session.game != GameKind.POOL_8) return null
        return ResolvedSession(owner, session, epoch, gen)
    }

    private fun nextSeq(session: GameSession, owner: String): Long =
        (session.lastSeqByPlayer[owner] ?: -1L) + 1L
}
