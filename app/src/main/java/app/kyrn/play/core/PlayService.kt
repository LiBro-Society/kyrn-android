package app.kyrn.play.core

import android.content.Context
import android.util.Log
import app.kyrn.circles.CircleProtocol
import app.kyrn.feed.FeedAccount
import app.kyrn.gateway.GatewayService
import app.kyrn.link.sync.LinkEnvelope
import app.kyrn.play.impostor.HostDealSecret
import app.kyrn.play.impostor.ImpostorEngine
import app.kyrn.play.impostor.ImpostorPhase
import app.kyrn.play.impostor.ImpostorPrivateRole
import app.kyrn.play.impostor.ImpostorProtocol
import app.kyrn.play.impostor.ImpostorRole
import app.kyrn.play.impostor.ImpostorRoleStore
import app.kyrn.play.ludo.LudoAutoAction
import app.kyrn.play.ludo.LudoAutoPlanner
import app.kyrn.play.ludo.LudoController
import app.kyrn.play.ludo.LudoEngine
import app.kyrn.play.ludo.LudoNonceStore
import app.kyrn.play.ludo.LudoProtocol
import app.kyrn.play.pool.Pool8Constants
import app.kyrn.play.pool.Pool8Controller
import app.kyrn.play.pool.Pool8Engine
import app.kyrn.play.pool.Pool8Rules
import app.kyrn.play.pool.PoolPhase
import app.kyrn.play.wild8s.Wild8sController
import app.kyrn.play.wild8s.Wild8sDrawBatch
import app.kyrn.play.wild8s.Wild8sEngine
import app.kyrn.play.wild8s.Wild8sHandStore
import app.kyrn.play.wild8s.Wild8sHostDeck
import app.kyrn.play.wild8s.Wild8sPhase
import app.kyrn.play.wild8s.Wild8sPrivateHand
import app.kyrn.play.wild8s.Wild8sProtocol
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import app.kyrn.nostr.DmRecipients
import app.kyrn.nostr.DmWrapKeys
import app.kyrn.nostr.Nip17Cipher
import app.kyrn.nostr.Nip17InboxRelays
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrIdentityBridge
import app.kyrn.nostr.RelayPool
import app.kyrn.nostr.RelayUrlRule
import app.kyrn.service.LinkServiceHolder
import app.kyrn.services.BlockedPeerStore
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

object PlayService {
    private const val TAG = "PlayService"
    private const val EXTRA_RELAY_RELEASE_MS = 90_000L
    private const val BLE_PEER_ID_HEX_LEN = 16
    private const val MAX_PENDING_PRIVATE_PER_OWNER = 32
    private const val MAX_PENDING_PRIVATE_PER_SESSION = 8
    private const val MAX_PENDING_PRIVATE_PER_SENDER = 8
    private const val PENDING_PRIVATE_TTL_SEC = 900L
    private const val INVITE_ALERT_COOLDOWN_MS = 60_000L
    private const val MAX_INVITE_ALERT_SENDERS = 64
    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val HEX16 = Regex("^[0-9a-f]{16}$")

    private data class PendingPrivateEnvelope(
        val sender: String,
        val transport: GameTransport,
        val envelope: GameEnvelope,
        val bufferedAtSec: Long
    )

    val impostorRoleStore = ImpostorRoleStore()
    val wild8sHandStore = Wild8sHandStore()
    val ludoNonceStore = LudoNonceStore()

    private val lock = Any()
    private val playEpoch = AtomicLong(0L)
    private val hydratedSecretsOwners = HashSet<String>()
    private val hydratedStatsOwners = HashSet<String>()
    private val pendingPrivateByOwner =
        HashMap<String, HashMap<String, LinkedHashMap<String, PendingPrivateEnvelope>>>()
    private val inviteAlertLastMsByHost = LinkedHashMap<String, Long>()
    private var autoResponseParent = SupervisorJob()
    private val releaseScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
            Log.w(TAG, "Relay release error: ${e.javaClass.simpleName}")
        }
    )

    @Volatile
    private var engineInstance: GameSessionEngine? = null

    internal var storeProviderForTests: ((Context) -> GameSessionStore)? = null

    private fun storeFor(app: Context): GameSessionStore =
        storeProviderForTests?.invoke(app) ?: GameSessionStore.getInstance(app)

    private val _sessions = MutableStateFlow<List<GameSession>>(emptyList())
    val sessions: StateFlow<List<GameSession>> = _sessions.asStateFlow()

    private val _stats = MutableStateFlow(PlayStatsSnapshot.EMPTY)
    val stats: StateFlow<PlayStatsSnapshot> = _stats.asStateFlow()

    private val _incomingInviteAlert = MutableSharedFlow<GameSession>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val incomingInviteAlert: SharedFlow<GameSession> = _incomingInviteAlert.asSharedFlow()

    fun pendingIncomingInvites(
        sessions: List<GameSession>,
        ownerPubkeyHex: String?
    ): List<GameSession> {
        val normOwner = ownerPubkeyHex?.trim()?.lowercase()?.takeIf { HEX64.matches(it) } ?: return emptyList()
        return sessions.filter { s ->
            s.status == GameSessionStatus.LOBBY &&
                s.hostPubkey != normOwner &&
                normOwner !in s.players
        }
    }

    fun engine(context: Context): GameSessionEngine {
        val app = context.applicationContext
        val epoch = playEpoch.get()
        val gen = GameSessionStore.wipeGeneration()
        return engineInstance ?: synchronized(lock) {
            engineInstance ?: GameSessionEngine(
                store = storeFor(app),
                initialValidators = mapOf(
                    GameKind.IMPOSTOR to ImpostorEngine(),
                    GameKind.POOL_8 to Pool8Engine(),
                    GameKind.WILD_8S to Wild8sEngine(),
                    GameKind.LUDO to LudoEngine()
                )
            ).also { created ->
                engineInstance = created
                val activeOwner = FeedAccount.state.value.publicKeyHex
                val canContinue = { playEpoch.get() == epoch && !FeedAccount.state.value.wiping }
                created.setActiveOwner(activeOwner, gen, canContinue)
                if (canContinue()) {
                    activeOwner?.trim()?.lowercase()?.takeIf { HEX64.matches(it) }?.let { norm ->
                        hydratePersistentSecretsLocked(app, norm, gen, canContinue)
                    }
                    publishSessionsAndStatsLocked(app, created, activeOwner, gen, canContinue)
                }
            }
        }
    }

    fun currentEpoch(): Long = playEpoch.get()

    fun shouldDedupBleResult(result: GameSessionEngine.EngineResult): Boolean = when (result) {
        is GameSessionEngine.EngineResult.Accepted,
        is GameSessionEngine.EngineResult.Buffered -> true
        is GameSessionEngine.EngineResult.Rejected -> !result.transient
    }

    fun tryGetEngine(): GameSessionEngine? = engineInstance

    fun refresh(context: Context? = null) {
        val epoch = playEpoch.get()
        val gen = GameSessionStore.wipeGeneration()
        val canContinue = { playEpoch.get() == epoch && !FeedAccount.state.value.wiping }
        if (!canContinue()) return
        val eng = engineInstance ?: context?.let { engine(it) } ?: return
        val owner = FeedAccount.state.value.publicKeyHex
        eng.setActiveOwner(owner, gen, canContinue)
        synchronized(lock) {
            if (canContinue()) {
                val app = context?.applicationContext
                if (app != null) {
                    owner?.trim()?.lowercase()?.takeIf { HEX64.matches(it) }?.let { norm ->
                        hydratePersistentSecretsLocked(app, norm, gen, canContinue)
                    }
                    publishSessionsAndStatsLocked(app, eng, owner, gen, canContinue)
                } else {
                    _sessions.value = eng.listSessions(owner, gen, canContinue)
                }
            }
        }
    }

    fun startNearbyLobby(context: Context, game: GameKind): GameSession? {
        val app = context.applicationContext
        val epoch = playEpoch.get()
        val gen = GameSessionStore.wipeGeneration()
        val canContinue = { playEpoch.get() == epoch && !FeedAccount.state.value.wiping }
        val account = FeedAccount.state.value
        if (account.wiping || !LinkServiceHolder.isRadioRunning()) return null
        val owner = account.publicKeyHex?.trim()?.lowercase()?.takeIf { HEX64.matches(it) } ?: return null
        val eng = engine(app)
        eng.setActiveOwner(owner, gen, canContinue)
        val (result, envelope) = eng.createLobby(
            ownerPubkeyHex = owner,
            game = game,
            transport = GameTransport.NEARBY_BLE,
            expectedWipeGeneration = gen,
            shouldContinue = canContinue
        )
        if (result !is GameSessionEngine.EngineResult.Accepted || envelope == null) {
            return null
        }
        if (!sendBleEnvelope(envelope)) {
            eng.removeBleRoom(owner, result.session.sessionId)
            synchronized(lock) {
                if (canContinue()) {
                    _sessions.value = eng.listSessions(owner, gen, canContinue)
                }
            }
            return null
        }
        synchronized(lock) {
            if (canContinue()) {
                _sessions.value = eng.listSessions(owner, gen, canContinue)
            }
        }
        return result.session
    }

    fun onIncomingBleEnvelope(
        context: Context,
        senderPubkeyHex: String,
        envelope: GameEnvelope
    ): GameSessionEngine.EngineResult {
        val app = context.applicationContext
        val epoch = playEpoch.get()
        val gen = GameSessionStore.wipeGeneration()
        val canContinue = { playEpoch.get() == epoch && !FeedAccount.state.value.wiping }
        val account = FeedAccount.state.value
        if (account.wiping) return GameSessionEngine.EngineResult.Rejected("Account wiping", transient = true)
        val owner = account.publicKeyHex?.trim()?.lowercase()?.takeIf { HEX64.matches(it) }
            ?: return GameSessionEngine.EngineResult.Rejected("No active account", transient = true)
        val normSender = senderPubkeyHex.trim().lowercase()
        if (!HEX64.matches(normSender)) {
            return GameSessionEngine.EngineResult.Rejected("Invalid sender pubkey")
        }
        if (BlockedPeerStore.isAccountBlocked(app, normSender)) {
            return GameSessionEngine.EngineResult.Rejected("Sender is blocked")
        }
        val eng = engine(app)
        if (isPrivateImpostorRole(envelope)) {
            return handleIncomingImpostorRole(
                app = app,
                eng = eng,
                owner = owner,
                sender = normSender,
                incomingTransport = GameTransport.NEARBY_BLE,
                envelope = envelope,
                expectedEpoch = epoch,
                expectedWipeGeneration = gen,
                shouldContinue = canContinue
            )
        }
        if (isPrivateWild8sEnvelope(envelope)) {
            return handleIncomingWild8sPrivate(
                app = app,
                eng = eng,
                owner = owner,
                sender = normSender,
                incomingTransport = GameTransport.NEARBY_BLE,
                envelope = envelope,
                expectedEpoch = epoch,
                expectedWipeGeneration = gen,
                shouldContinue = canContinue
            )
        }
        val res = eng.applyEnvelope(
            ownerPubkeyHex = owner,
            senderPubkeyHex = normSender,
            transport = GameTransport.NEARBY_BLE,
            envelope = envelope,
            expectedWipeGeneration = gen,
            shouldContinue = canContinue,
            onAppliedStep = { prevSession, nextSession, stepSender, appliedEnv ->
                if (appliedEnv.game == GameKind.POOL_8 && appliedEnv.op == GameOp.MOVE) {
                    publishPool8RemoteFrames(owner, prevSession?.stateJson, nextSession, appliedEnv, epoch)
                }
                recordStepOutcome(app, owner, prevSession, nextSession, stepSender, appliedEnv, epoch, gen)
            }
        )
        if (res is GameSessionEngine.EngineResult.Accepted) {
            drainPendingPrivateEnvelopes(app, eng, owner, res.session.sessionId, epoch, gen, canContinue)
            synchronized(lock) {
                if (canContinue()) {
                    publishSessionsAndStatsLocked(app, eng, owner, gen, canContinue)
                }
            }
            if (envelope.op == GameOp.LOBBY &&
                res.session.status == GameSessionStatus.LOBBY &&
                res.session.hostPubkey != owner &&
                owner !in res.session.players
            ) {
                emitInviteAlertIfAllowed(res.session)
            }
            triggerBackgroundAutoResponse(app, owner, res.session, epoch, gen)
        }
        return res
    }

    fun onIncomingNostrRumor(
        context: Context,
        rumor: NostrEvent,
        senderPubkeyHex: String,
        ownerPubkeyHex: String,
        envelope: GameEnvelope
    ): Boolean {
        val app = context.applicationContext
        val epoch = playEpoch.get()
        val gen = GameSessionStore.wipeGeneration()
        val canContinue = { playEpoch.get() == epoch && !FeedAccount.state.value.wiping }
        val account = FeedAccount.state.value
        if (account.wiping) return false
        val normOwner = ownerPubkeyHex.trim().lowercase()
        val normActive = account.publicKeyHex?.trim()?.lowercase()
        if (!HEX64.matches(normOwner) || (normActive != null && normActive != normOwner)) {
            return false
        }
        val normSender = senderPubkeyHex.trim().lowercase()
        if (!HEX64.matches(normSender)) return false

        val pTagPubkeys = rumor.tags.asSequence()
            .filter { it.size >= 2 && it[0] == "p" }
            .map { it[1].trim().lowercase() }
            .filter { HEX64.matches(it) }
            .toSet()
        val participants = pTagPubkeys + normSender
        if (normOwner !in participants || participants.size !in 2..15) {
            return false
        }

        val transport = if (participants.size == 2) {
            GameTransport.DIRECT_MESSAGE
        } else {
            GameTransport.CIRCLE
        }
        val channelId = if (transport == GameTransport.DIRECT_MESSAGE) {
            participants.firstOrNull { it != normOwner } ?: return false
        } else {
            CircleProtocol.computeCircleId(participants) ?: return false
        }

        val eng = engine(app)
        if (isPrivateImpostorRole(envelope)) {
            val res = handleIncomingImpostorRole(
                app = app,
                eng = eng,
                owner = normOwner,
                sender = normSender,
                incomingTransport = transport,
                envelope = envelope,
                expectedEpoch = epoch,
                expectedWipeGeneration = gen,
                shouldContinue = canContinue
            )
            if (res is GameSessionEngine.EngineResult.Accepted ||
                res is GameSessionEngine.EngineResult.Buffered
            ) {
                return true
            }
            Log.d(
                TAG,
                "Rejected impostor role rumor (${GameWireCodec.sanitizeForLog((res as GameSessionEngine.EngineResult.Rejected).reason)})"
            )
            return false
        }
        if (isPrivateWild8sEnvelope(envelope)) {
            val res = handleIncomingWild8sPrivate(
                app = app,
                eng = eng,
                owner = normOwner,
                sender = normSender,
                incomingTransport = transport,
                envelope = envelope,
                expectedEpoch = epoch,
                expectedWipeGeneration = gen,
                shouldContinue = canContinue
            )
            if (res is GameSessionEngine.EngineResult.Accepted ||
                res is GameSessionEngine.EngineResult.Buffered
            ) {
                return true
            }
            Log.d(
                TAG,
                "Rejected wild8s private rumor (${GameWireCodec.sanitizeForLog((res as GameSessionEngine.EngineResult.Rejected).reason)})"
            )
            return false
        }
        val res = eng.applyEnvelope(
            ownerPubkeyHex = normOwner,
            senderPubkeyHex = normSender,
            transport = transport,
            envelope = envelope,
            channelId = channelId,
            expectedWipeGeneration = gen,
            shouldContinue = canContinue,
            onAppliedStep = { prevSession, nextSession, stepSender, appliedEnv ->
                if (appliedEnv.game == GameKind.POOL_8 && appliedEnv.op == GameOp.MOVE) {
                    publishPool8RemoteFrames(normOwner, prevSession?.stateJson, nextSession, appliedEnv, epoch)
                }
                recordStepOutcome(app, normOwner, prevSession, nextSession, stepSender, appliedEnv, epoch, gen)
            }
        )
        if (res is GameSessionEngine.EngineResult.Accepted) {
            drainPendingPrivateEnvelopes(app, eng, normOwner, res.session.sessionId, epoch, gen, canContinue)
            synchronized(lock) {
                if (canContinue()) {
                    publishSessionsAndStatsLocked(app, eng, normOwner, gen, canContinue)
                }
            }
            if (envelope.op == GameOp.LOBBY &&
                res.session.status == GameSessionStatus.LOBBY &&
                res.session.hostPubkey != normOwner &&
                normOwner !in res.session.players
            ) {
                emitInviteAlertIfAllowed(res.session)
            }
            triggerBackgroundAutoResponse(app, normOwner, res.session, epoch, gen)
            return true
        }
        if (res is GameSessionEngine.EngineResult.Buffered) {
            return true
        }
        Log.d(
            TAG,
            "Rejected game rumor (${GameWireCodec.sanitizeForLog((res as GameSessionEngine.EngineResult.Rejected).reason)})"
        )
        return false
    }

    fun isAuthorizedCircleRoleSender(
        context: Context,
        ownerPubkeyHex: String,
        senderPubkeyHex: String,
        sessionId: String
    ): Boolean {
        val app = context.applicationContext
        val normOwner = ownerPubkeyHex.trim().lowercase()
        val normSender = senderPubkeyHex.trim().lowercase()
        if (!HEX64.matches(normOwner) || !HEX64.matches(normSender)) return false
        if (BlockedPeerStore.isAccountBlocked(app, normSender)) return false
        val eng = engine(app)
        val session = eng.getSession(normOwner, sessionId) ?: return false
        return session.game == GameKind.IMPOSTOR &&
            session.transport == GameTransport.CIRCLE &&
            (session.status == GameSessionStatus.ACTIVE || session.status == GameSessionStatus.LOBBY) &&
            session.hostPubkey == normSender &&
            normOwner in session.players
    }

    fun isAuthorizedCirclePrivateDealSender(
        context: Context,
        ownerPubkeyHex: String,
        senderPubkeyHex: String,
        sessionId: String
    ): Boolean {
        val app = context.applicationContext
        val normOwner = ownerPubkeyHex.trim().lowercase()
        val normSender = senderPubkeyHex.trim().lowercase()
        if (!HEX64.matches(normOwner) || !HEX64.matches(normSender)) return false
        if (BlockedPeerStore.isAccountBlocked(app, normSender)) return false
        val eng = engine(app)
        val session = eng.getSession(normOwner, sessionId) ?: return false
        return (session.game == GameKind.IMPOSTOR || session.game == GameKind.WILD_8S) &&
            session.transport == GameTransport.CIRCLE &&
            (session.status == GameSessionStatus.ACTIVE || session.status == GameSessionStatus.LOBBY) &&
            session.hostPubkey == normSender &&
            normOwner in session.players
    }

    fun sendBleEnvelope(envelope: GameEnvelope, targetPeerId: String? = null): Boolean {
        val controller = LinkServiceHolder.tryGetLinkController() ?: return false
        val normTarget = if (targetPeerId == null) {
            null
        } else {
            val t = targetPeerId.trim().lowercase()
            when {
                HEX64.matches(t) -> t.take(BLE_PEER_ID_HEX_LEN)
                HEX16.matches(t) -> t
                else -> return false
            }
        }
        val nowSec = System.currentTimeMillis() / 1_000L
        val stored = LinkEnvelope.fromPlayEphemeral(
            envelope = envelope,
            createdAtSec = nowSec,
            targetPeerId = normTarget
        ) ?: return false
        return controller.enqueueLocalEnvelope(stored)
    }

    private fun isPrivateImpostorRole(envelope: GameEnvelope): Boolean =
        envelope.game == GameKind.IMPOSTOR &&
            envelope.op == GameOp.MOVE &&
            envelope.payload["kind"] == ImpostorProtocol.KIND_ROLE

    private fun isPrivateWild8sEnvelope(envelope: GameEnvelope): Boolean {
        if (envelope.game != GameKind.WILD_8S || envelope.op != GameOp.MOVE) return false
        val kind = envelope.payload["kind"]
        return kind == Wild8sProtocol.KIND_HAND_DEAL || kind == Wild8sProtocol.KIND_DRAW_CARDS
    }

    private fun handleIncomingWild8sPrivate(
        app: Context,
        eng: GameSessionEngine,
        owner: String,
        sender: String,
        incomingTransport: GameTransport,
        envelope: GameEnvelope,
        expectedEpoch: Long,
        expectedWipeGeneration: Long,
        shouldContinue: () -> Boolean,
        allowBuffer: Boolean = true
    ): GameSessionEngine.EngineResult {
        if (!shouldContinue()) {
            return GameSessionEngine.EngineResult.Rejected("Account wiping", transient = true)
        }
        val session = eng.getSession(owner, envelope.sessionId, expectedWipeGeneration, shouldContinue)
        if (session == null) {
            if (allowBuffer && bufferPendingPrivate(eng, owner, sender, incomingTransport, envelope, expectedEpoch)) {
                return GameSessionEngine.EngineResult.Buffered(null)
            }
            return GameSessionEngine.EngineResult.Rejected("Unknown wild8s session", transient = true)
        }
        val persist = session.transport != GameTransport.NEARBY_BLE
        return when (envelope.payload["kind"]) {
            Wild8sProtocol.KIND_HAND_DEAL -> {
                val (hand, err) = Wild8sEngine.validatePrivateHand(
                    ownerPubkey = owner,
                    senderPubkey = sender,
                    incomingTransport = incomingTransport,
                    session = session,
                    envelope = envelope
                )
                if (hand == null) {
                    val isRetryable = isRetryableWild8sPrivateError(err, sender, session, envelope)
                    if (isRetryable && allowBuffer &&
                        bufferPendingPrivate(eng, owner, sender, incomingTransport, envelope, expectedEpoch)
                    ) {
                        return GameSessionEngine.EngineResult.Buffered(session)
                    }
                    return GameSessionEngine.EngineResult.Rejected(
                        err ?: "Invalid wild8s hand deal",
                        transient = isRetryable
                    )
                }
                if (!storeWild8sHandGuarded(app, owner, hand, persist, expectedEpoch, expectedWipeGeneration)) {
                    return GameSessionEngine.EngineResult.Rejected("Hand already stored for this round")
                }
                GameSessionEngine.EngineResult.Accepted(session)
            }
            Wild8sProtocol.KIND_DRAW_CARDS -> {
                val (parsed, err) = Wild8sEngine.validatePrivateDraw(
                    ownerPubkey = owner,
                    senderPubkey = sender,
                    incomingTransport = incomingTransport,
                    session = session,
                    envelope = envelope
                )
                if (parsed == null) {
                    val isRetryable = isRetryableWild8sPrivateError(err, sender, session, envelope)
                    if (isRetryable && allowBuffer &&
                        bufferPendingPrivate(eng, owner, sender, incomingTransport, envelope, expectedEpoch)
                    ) {
                        return GameSessionEngine.EngineResult.Buffered(session)
                    }
                    return GameSessionEngine.EngineResult.Rejected(
                        err ?: "Invalid wild8s drawn cards",
                        transient = isRetryable
                    )
                }
                val round = Wild8sProtocol.parseStrictPositiveInt(
                    envelope.payload["round"],
                    Wild8sProtocol.MAX_ROUND
                ) ?: return GameSessionEngine.EngineResult.Rejected("Invalid draw round")
                if (!addWild8sDrawnCardsGuarded(
                        context = app,
                        ownerPubkey = owner,
                        sessionId = session.sessionId,
                        round = round,
                        drawSeq = parsed.drawSeq,
                        drawnCards = parsed.cards,
                        drawnTokens = parsed.tokens,
                        persist = persist,
                        expectedEpoch = expectedEpoch,
                        expectedWipeGeneration = expectedWipeGeneration
                    )
                ) {
                    return GameSessionEngine.EngineResult.Rejected("Draw already applied or hand missing")
                }
                GameSessionEngine.EngineResult.Accepted(session)
            }
            else -> GameSessionEngine.EngineResult.Rejected("Unknown private wild8s envelope")
        }
    }

    private fun handleIncomingImpostorRole(
        app: Context,
        eng: GameSessionEngine,
        owner: String,
        sender: String,
        incomingTransport: GameTransport,
        envelope: GameEnvelope,
        expectedEpoch: Long,
        expectedWipeGeneration: Long,
        shouldContinue: () -> Boolean,
        allowBuffer: Boolean = true
    ): GameSessionEngine.EngineResult {
        if (!shouldContinue()) {
            return GameSessionEngine.EngineResult.Rejected("Account wiping", transient = true)
        }
        val session = eng.getSession(owner, envelope.sessionId, expectedWipeGeneration, shouldContinue)
        if (session == null) {
            if (allowBuffer && bufferPendingPrivate(eng, owner, sender, incomingTransport, envelope, expectedEpoch)) {
                return GameSessionEngine.EngineResult.Buffered(null)
            }
            return GameSessionEngine.EngineResult.Rejected("Unknown impostor session", transient = true)
        }
        val (role, err) = ImpostorEngine.validatePrivateRole(
            ownerPubkey = owner,
            senderPubkey = sender,
            incomingTransport = incomingTransport,
            session = session,
            envelope = envelope
        )
        if (role == null) {
            val isRetryable = isRetryableImpostorRoleError(err, sender, session, envelope)
            if (isRetryable && allowBuffer &&
                bufferPendingPrivate(eng, owner, sender, incomingTransport, envelope, expectedEpoch)
            ) {
                return GameSessionEngine.EngineResult.Buffered(session)
            }
            return GameSessionEngine.EngineResult.Rejected(
                err ?: "Invalid impostor role",
                transient = isRetryable
            )
        }
        val persist = session.transport != GameTransport.NEARBY_BLE
        if (!storeImpostorRoleGuarded(app, owner, role, persist, expectedEpoch, expectedWipeGeneration)) {
            return GameSessionEngine.EngineResult.Rejected("Role already stored for this round")
        }
        return GameSessionEngine.EngineResult.Accepted(session)
    }

    private fun isRetryableWild8sPrivateError(
        err: String?,
        sender: String,
        session: GameSession,
        envelope: GameEnvelope
    ): Boolean {
        if (err == null || session.status.isTerminal) return false
        if (err == Wild8sEngine.ERR_WAITING_DEAL_COMMIT || err == Wild8sEngine.ERR_WAITING_DRAW_GRANT) {
            return true
        }
        if (err == "Session is not an active wild8s game" && session.status == GameSessionStatus.LOBBY) {
            return true
        }
        if (err == "Missing wild8s state" || err == "Round is not in playing phase") {
            return true
        }
        if (err == "Only host can deal hands" || err == "Only host can send drawn cards") {
            return sender in session.players
        }
        if (err == "Hand deal round mismatch" || err == "Draw cards round mismatch") {
            val stateRound = session.stateJson?.let(Wild8sEngine::decodeState)?.round ?: 1
            val incomingRound = Wild8sProtocol.parseStrictPositiveInt(envelope.payload["round"], Wild8sProtocol.MAX_ROUND)
            return incomingRound != null && incomingRound > stateRound
        }
        return false
    }

    private fun isRetryableImpostorRoleError(
        err: String?,
        sender: String,
        session: GameSession,
        envelope: GameEnvelope
    ): Boolean {
        if (err == null || session.status.isTerminal) return false
        if (err == "Only host can send roles") {
            return sender in session.players
        }
        if (err == "Owner is not a player in this session") {
            return session.status == GameSessionStatus.LOBBY
        }
        if (err == "Role round mismatch" || err == "Role round mismatch for lobby") {
            val stateRound = session.stateJson?.let(ImpostorEngine::decodeState)?.round ?: 1
            val incomingRound = ImpostorProtocol.parseStrictNonNegativeInt(envelope.payload["round"], ImpostorProtocol.MAX_ROUND)
            return incomingRound != null && incomingRound > stateRound
        }
        return false
    }

    private fun bufferPendingPrivate(
        eng: GameSessionEngine,
        owner: String,
        sender: String,
        transport: GameTransport,
        envelope: GameEnvelope,
        expectedEpoch: Long
    ): Boolean = synchronized(lock) {
        if (playEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return@synchronized false
        val nowSec = System.currentTimeMillis() / 1_000L
        prunePendingPrivateLocked(owner, nowSec)
        val bySession = pendingPrivateByOwner.getOrPut(owner) { HashMap() }
        val bucket = bySession.getOrPut(envelope.sessionId) { LinkedHashMap() }
        val key = "$sender:${envelope.game.wireId}:${envelope.payload["kind"]}:${envelope.payload["round"]}:${envelope.payload["dseq"] ?: ""}"
        if (bucket.containsKey(key)) return@synchronized true

        val knownSession = eng.getSession(owner, envelope.sessionId)
        val isVerifiedHost = knownSession != null && knownSession.hostPubkey == sender

        val senderCount = bySession.values.sumOf { map -> map.values.count { it.sender == sender } }
        if (senderCount >= MAX_PENDING_PRIVATE_PER_SENDER) {
            if (!isVerifiedHost || !evictOldestPendingLocked(eng, owner, bySession, onlySender = sender, onlyUnknownOrNonHost = true)) {
                if (bucket.isEmpty()) bySession.remove(envelope.sessionId)
                return@synchronized false
            }
        }
        if (bucket.size >= MAX_PENDING_PRIVATE_PER_SESSION) {
            if (!isVerifiedHost || !evictOldestFromBucketLocked(eng, owner, envelope.sessionId, bucket, onlyNonHost = true)) {
                return@synchronized false
            }
        }
        val totalForOwner = bySession.values.sumOf { it.size }
        if (totalForOwner >= MAX_PENDING_PRIVATE_PER_OWNER) {
            if (!isVerifiedHost || !evictOldestPendingLocked(eng, owner, bySession, onlySender = null, onlyUnknownOrNonHost = true)) {
                if (bucket.isEmpty()) bySession.remove(envelope.sessionId)
                return@synchronized false
            }
        }
        bucket[key] = PendingPrivateEnvelope(sender, transport, envelope, nowSec)
        true
    }

    private fun evictOldestFromBucketLocked(
        eng: GameSessionEngine,
        owner: String,
        sessionId: String,
        bucket: LinkedHashMap<String, PendingPrivateEnvelope>,
        onlyNonHost: Boolean
    ): Boolean {
        val host = eng.getSession(owner, sessionId)?.hostPubkey
        val it = bucket.entries.iterator()
        while (it.hasNext()) {
            val item = it.next().value
            if (!onlyNonHost || host == null || item.sender != host) {
                it.remove()
                return true
            }
        }
        return false
    }

    private fun evictOldestPendingLocked(
        eng: GameSessionEngine,
        owner: String,
        bySession: HashMap<String, LinkedHashMap<String, PendingPrivateEnvelope>>,
        onlySender: String?,
        onlyUnknownOrNonHost: Boolean
    ): Boolean {
        var victimSid: String? = null
        var victimKey: String? = null
        var oldestSec = Long.MAX_VALUE
        for ((sid, bucket) in bySession) {
            val host = eng.getSession(owner, sid)?.hostPubkey
            for ((k, item) in bucket) {
                if (onlySender != null && item.sender != onlySender) continue
                if (onlyUnknownOrNonHost && host != null && item.sender == host) continue
                if (item.bufferedAtSec < oldestSec) {
                    oldestSec = item.bufferedAtSec
                    victimSid = sid
                    victimKey = k
                }
            }
        }
        val sid = victimSid ?: return false
        val k = victimKey ?: return false
        val bucket = bySession[sid] ?: return false
        bucket.remove(k)
        if (bucket.isEmpty()) bySession.remove(sid)
        return true
    }

    fun drainPendingPrivateForSession(
        context: Context,
        ownerPubkey: String,
        sessionId: String,
        expectedEpoch: Long,
        expectedWipeGeneration: Long
    ) {
        val app = context.applicationContext
        val owner = ownerPubkey.trim().lowercase().takeIf { HEX64.matches(it) } ?: return
        val canContinue = {
            playEpoch.get() == expectedEpoch &&
                !FeedAccount.state.value.wiping &&
                FeedAccount.state.value.publicKeyHex?.trim()?.lowercase() == owner
        }
        if (!canContinue()) return
        val eng = engine(app)
        drainPendingPrivateEnvelopes(app, eng, owner, sessionId, expectedEpoch, expectedWipeGeneration, canContinue)
    }

    private fun emitInviteAlertIfAllowed(session: GameSession) {
        val host = session.hostPubkey.trim().lowercase()
        val nowMs = System.currentTimeMillis()
        val allow = synchronized(lock) {
            val lastMs = inviteAlertLastMsByHost[host]
            if (lastMs != null && nowMs - lastMs < INVITE_ALERT_COOLDOWN_MS) {
                false
            } else {
                inviteAlertLastMsByHost.remove(host)
                inviteAlertLastMsByHost[host] = nowMs
                while (inviteAlertLastMsByHost.size > MAX_INVITE_ALERT_SENDERS) {
                    val oldestKey = inviteAlertLastMsByHost.entries.firstOrNull()?.key ?: break
                    inviteAlertLastMsByHost.remove(oldestKey)
                }
                true
            }
        }
        if (allow) {
            _incomingInviteAlert.tryEmit(session)
        }
    }

    private fun drainPendingPrivateEnvelopes(
        app: Context,
        eng: GameSessionEngine,
        owner: String,
        sessionId: String,
        expectedEpoch: Long,
        expectedWipeGeneration: Long,
        shouldContinue: () -> Boolean
    ) {
        val snapshot: List<Pair<String, PendingPrivateEnvelope>> = synchronized(lock) {
            if (!shouldContinue()) return
            prunePendingPrivateLocked(owner, System.currentTimeMillis() / 1_000L)
            pendingPrivateByOwner[owner]?.get(sessionId)?.entries?.map { it.key to it.value } ?: return
        }
        if (snapshot.isEmpty()) return
        val toRemove = ArrayList<String>(snapshot.size)
        for ((key, item) in snapshot) {
            if (!shouldContinue()) return
            val res = when {
                isPrivateImpostorRole(item.envelope) -> handleIncomingImpostorRole(
                    app = app,
                    eng = eng,
                    owner = owner,
                    sender = item.sender,
                    incomingTransport = item.transport,
                    envelope = item.envelope,
                    expectedEpoch = expectedEpoch,
                    expectedWipeGeneration = expectedWipeGeneration,
                    shouldContinue = shouldContinue,
                    allowBuffer = false
                )
                isPrivateWild8sEnvelope(item.envelope) -> handleIncomingWild8sPrivate(
                    app = app,
                    eng = eng,
                    owner = owner,
                    sender = item.sender,
                    incomingTransport = item.transport,
                    envelope = item.envelope,
                    expectedEpoch = expectedEpoch,
                    expectedWipeGeneration = expectedWipeGeneration,
                    shouldContinue = shouldContinue,
                    allowBuffer = false
                )
                else -> GameSessionEngine.EngineResult.Rejected("Unsupported private envelope")
            }
            val keep = res is GameSessionEngine.EngineResult.Rejected && res.transient
            if (!keep) {
                toRemove.add(key)
            }
        }
        if (toRemove.isNotEmpty()) {
            synchronized(lock) {
                val bySession = pendingPrivateByOwner[owner] ?: return
                val bucket = bySession[sessionId] ?: return
                for (k in toRemove) bucket.remove(k)
                if (bucket.isEmpty()) bySession.remove(sessionId)
                if (bySession.isEmpty()) pendingPrivateByOwner.remove(owner)
            }
        }
    }

    private fun prunePendingPrivateLocked(owner: String, nowSec: Long) {
        val bySession = pendingPrivateByOwner[owner] ?: return
        val sessIt = bySession.entries.iterator()
        while (sessIt.hasNext()) {
            val bucket = sessIt.next().value
            val it = bucket.entries.iterator()
            while (it.hasNext()) {
                if (nowSec - it.next().value.bufferedAtSec > PENDING_PRIVATE_TTL_SEC) {
                    it.remove()
                }
            }
            if (bucket.isEmpty()) sessIt.remove()
        }
        if (bySession.isEmpty()) pendingPrivateByOwner.remove(owner)
    }

    private fun triggerBackgroundAutoResponse(
        app: Context,
        owner: String,
        session: GameSession,
        expectedEpoch: Long,
        expectedWipeGeneration: Long
    ) {
        if (session.status != GameSessionStatus.ACTIVE) return
        val activeOwner = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
        if (activeOwner != owner || FeedAccount.state.value.wiping) return
        if (session.transport == GameTransport.NEARBY_BLE && !LinkServiceHolder.isRadioRunning()) return

        val parent = synchronized(lock) {
            if (playEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return
            autoResponseParent
        }
        val scope = CoroutineScope(
            parent + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
                Log.w(TAG, "Auto-response error: ${e.javaClass.simpleName}")
            }
        )
        when (session.game) {
            GameKind.LUDO -> {
                val action = LudoAutoPlanner.plan(session, owner)
                if (action == LudoAutoAction.COMMIT ||
                    action == LudoAutoAction.REVEAL
                ) {
                    val sid = session.sessionId
                    scope.launch {
                        if (playEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return@launch
                        LudoController.autoRespondIfNeeded(app, sid, expectedEpoch, expectedWipeGeneration)
                    }
                }
            }
            GameKind.WILD_8S -> {
                if (session.hostPubkey != owner) return
                val state = session.stateJson?.let(Wild8sEngine::decodeState) ?: return
                val sid = session.sessionId
                if (state.awaitingDrawFor != null) {
                    scope.launch {
                        if (playEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return@launch
                        Wild8sController.fulfillPendingDrawIfHost(app, sid, expectedEpoch, expectedWipeGeneration)
                    }
                } else if (state.phase == Wild8sPhase.ROUND_OVER && !state.dealVerified) {
                    scope.launch {
                        if (playEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return@launch
                        Wild8sController.revealDealIfHost(app, sid, expectedEpoch, expectedWipeGeneration)
                    }
                }
            }
            else -> Unit
        }
    }

    suspend fun sendNostrGameEnvelope(
        context: Context,
        recipientPubkeys: Collection<String>,
        envelope: GameEnvelope
    ): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val epoch = playEpoch.get()
        val account = FeedAccount.state.value
        if (account.wiping) return@withContext false
        val signer = runCatching { NostrIdentityBridge.currentEventSigner(app) }.getOrNull()
            ?: return@withContext false
        val owner = signer.pubkeyHex.trim().lowercase()
        val recipients = recipientPubkeys
            .asSequence()
            .map { it.trim().lowercase() }
            .filter { HEX64.matches(it) && it != owner }
            .distinct()
            .sorted()
            .toList()
        if (recipients.isEmpty() || recipients.size > 14) {
            runCatching { signer.close() }
            return@withContext false
        }

        val gameTag = try {
            GameWireCodec.buildRumorTag(envelope)
        } catch (_: Exception) {
            runCatching { signer.close() }
            return@withContext false
        }
        val fallbackText = GameWireCodec.fallbackRumorText(envelope)

        try {
            val pool = RelayPool.getInstance(app)
            val poolRelays = pool.choosePoolRelays()
            val defaultNormalized = RelayPool.defaultRelays().mapNotNull(RelayUrlRule::normalize).toSet()
            val ownEntry = DmRecipients.entryForSend(app, owner, allowFetch = pool.isConnected.value)
            val ownTargets = Nip17InboxRelays.sendTargets(ownEntry.kind, ownEntry.inboxRelays, poolRelays)
            val wrapKeys = DmWrapKeys.forSender(app, owner)
            val extraRelaysToRelease = LinkedHashSet<String>()
            val suppressSelfCopy = isPrivateImpostorRole(envelope) || isPrivateWild8sEnvelope(envelope)
            var sentSelfCopy = false

            signer.use { s ->
                for (target in recipients) {
                    if (playEpoch.get() != epoch || FeedAccount.state.value.wiping) {
                        return@withContext false
                    }
                    val entry = DmRecipients.entryForSend(app, target, allowFetch = pool.isConnected.value)
                    val targets = Nip17InboxRelays.sendTargets(entry.kind, entry.inboxRelays, poolRelays)
                    val extra = targets.filter { it !in defaultNormalized }
                    if (extra.isNotEmpty()) {
                        pool.connectToRelays(extra)
                        extraRelaysToRelease.addAll(extra)
                    }
                    val wraps = if (recipients.size == 1) {
                        Nip17Cipher.createPrivateMessageWithTags(
                            content = fallbackText,
                            recipientPubkey = target,
                            senderSigner = s,
                            extraTags = listOf(gameTag),
                            wrapKeys = wrapKeys
                        )
                    } else {
                        val allOtherTags = recipients.filter { it != target }.map { listOf("p", it) } + listOf(gameTag)
                        Nip17Cipher.createPrivateMessageWithTags(
                            content = fallbackText,
                            recipientPubkey = target,
                            senderSigner = s,
                            extraTags = allOtherTags,
                            wrapKeys = wrapKeys
                        )
                    }
                    wraps.forEach { wrap ->
                        val isForTarget = wrap.tags.any {
                            it.size >= 2 && it[0] == "p" && it[1].equals(target, ignoreCase = true)
                        }
                        val isSelfCopy = wrap.tags.any {
                            it.size >= 2 && it[0] == "p" && it[1].equals(owner, ignoreCase = true)
                        }
                        if (isForTarget) {
                            RelayPool.registerPendingGiftWrap(wrap.id)
                            runCatching {
                                LinkServiceHolder.enqueueGiftWrapForOwnerLocked(
                                    context = app,
                                    expectedOwnerPubkey = owner,
                                    peerPubkeyHex = target,
                                    wrap = wrap,
                                    isOnline = pool.isConnected.value
                                )
                            }
                            pool.sendEvent(wrap, targets)
                        } else if (isSelfCopy && !sentSelfCopy && !suppressSelfCopy) {
                            sentSelfCopy = true
                            val ownExtra = ownTargets.filter { it !in defaultNormalized }
                            if (ownExtra.isNotEmpty()) {
                                pool.connectToRelays(ownExtra)
                                extraRelaysToRelease.addAll(ownExtra)
                            }
                            RelayPool.registerPendingGiftWrap(wrap.id)
                            pool.sendEvent(wrap, ownTargets)
                        }
                    }
                }
            }
            if (extraRelaysToRelease.isNotEmpty()) {
                val releaseList = extraRelaysToRelease.toList()
                releaseScope.launch {
                    delay(EXTRA_RELAY_RELEASE_MS)
                    pool.releaseRelays(releaseList)
                }
            }
            true
        } catch (e: Exception) {
            runCatching { signer.close() }
            Log.w(TAG, "Failed to send Nostr game envelope: ${e.javaClass.simpleName}")
            false
        }
    }

    fun clearBleRooms() {
        synchronized(lock) {
            val eng = engineInstance
            val bleIds = eng?.bleSessionIds().orEmpty()
            impostorRoleStore.clearBleRooms(bleIds)
            wild8sHandStore.clearBleRooms(bleIds)
            ludoNonceStore.clearBleRooms(bleIds)
            val ownerIt = pendingPrivateByOwner.entries.iterator()
            while (ownerIt.hasNext()) {
                val bySession = ownerIt.next().value
                val sessIt = bySession.entries.iterator()
                while (sessIt.hasNext()) {
                    val (sid, bucket) = sessIt.next()
                    if (sid in bleIds) {
                        sessIt.remove()
                    } else {
                        val itemIt = bucket.entries.iterator()
                        while (itemIt.hasNext()) {
                            if (itemIt.next().value.transport == GameTransport.NEARBY_BLE) {
                                itemIt.remove()
                            }
                        }
                        if (bucket.isEmpty()) sessIt.remove()
                    }
                }
                if (bySession.isEmpty()) ownerIt.remove()
            }
            eng?.clearAllBleRooms()
            Pool8Controller.clearBleRooms(bleIds)
            _sessions.value = eng?.listSessions().orEmpty()
        }
    }

    fun recordBotOutcome(
        context: Context,
        game: GameKind,
        matchInstanceKey: String,
        didWin: Boolean
    ): Boolean {
        val app = context.applicationContext
        val epoch = playEpoch.get()
        val gen = GameSessionStore.wipeGeneration()
        val canContinue = { playEpoch.get() == epoch && !FeedAccount.state.value.wiping }
        val owner = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
            ?.takeIf { HEX64.matches(it) } ?: return false
        val safeKey = matchInstanceKey.trim()
        if (safeKey.isEmpty() || safeKey.length > 96) return false
        return synchronized(lock) {
            if (!canContinue()) return@synchronized false
            val store = storeFor(app)
            val recorded = store.recordOutcome(
                ownerPubkey = owner,
                statKey = PlayStatsSnapshot.statKey(game, PlayStatsSnapshot.OPPONENT_BOT),
                eventKey = "bot:${game.wireId}:$safeKey",
                didWin = didWin,
                expectedWipeGeneration = gen,
                shouldContinue = canContinue
            )
            if (canContinue()) {
                _stats.value = store.listStatsForOwner(owner, gen, canContinue)
                hydratedStatsOwners.add(owner)
            }
            recorded
        }
    }

    fun resetStats(context: Context): Boolean {
        val app = context.applicationContext
        val epoch = playEpoch.get()
        val gen = GameSessionStore.wipeGeneration()
        val canContinue = { playEpoch.get() == epoch && !FeedAccount.state.value.wiping }
        val owner = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
            ?.takeIf { HEX64.matches(it) } ?: return false
        return synchronized(lock) {
            if (!canContinue()) return@synchronized false
            val ok = storeFor(app).clearStatsForOwner(owner, gen, canContinue)
            if (ok && canContinue()) {
                _stats.value = PlayStatsSnapshot.EMPTY
                hydratedStatsOwners.add(owner)
            }
            ok
        }
    }

    private fun publishSessionsAndStatsLocked(
        app: Context,
        eng: GameSessionEngine,
        ownerRaw: String?,
        gen: Long,
        canContinue: () -> Boolean
    ) {
        if (!canContinue()) return
        val listed = eng.listSessions(ownerRaw, gen, canContinue)
        if (!canContinue()) return
        _sessions.value = listed
        val owner = ownerRaw?.trim()?.lowercase()?.takeIf { HEX64.matches(it) }
        if (owner == null) {
            _stats.value = PlayStatsSnapshot.EMPTY
            return
        }
        val store = storeFor(app)
        if (canContinue() && owner !in hydratedStatsOwners) {
            _stats.value = store.listStatsForOwner(owner, gen, canContinue)
            hydratedStatsOwners.add(owner)
        }
    }

    fun recordStepOutcome(
        context: Context,
        ownerPubkey: String,
        prevSession: GameSession?,
        nextSession: GameSession,
        stepSender: String,
        appliedEnvelope: GameEnvelope,
        expectedEpoch: Long = playEpoch.get(),
        expectedWipeGeneration: Long = GameSessionStore.wipeGeneration()
    ): Boolean {
        val app = context.applicationContext
        val owner = ownerPubkey.trim().lowercase().takeIf { HEX64.matches(it) } ?: return false
        val normSender = stepSender.trim().lowercase().takeIf { HEX64.matches(it) } ?: return false
        val canContinue = {
            playEpoch.get() == expectedEpoch &&
                !FeedAccount.state.value.wiping &&
                FeedAccount.state.value.publicKeyHex?.trim()?.lowercase() == owner
        }
        val outcome = if (appliedEnvelope.op == GameOp.RESIGN) {
            extractResignOutcome(owner, prevSession, nextSession, normSender)
        } else {
            extractFinishedOutcome(owner, nextSession)
        } ?: return false
        return synchronized(lock) {
            if (!canContinue()) return@synchronized false
            val store = storeFor(app)
            val recorded = store.recordOutcome(
                ownerPubkey = owner,
                statKey = outcome.statKey,
                eventKey = outcome.eventKey,
                didWin = outcome.didWin,
                expectedWipeGeneration = expectedWipeGeneration,
                shouldContinue = canContinue
            )
            if (canContinue() && (recorded || owner !in hydratedStatsOwners)) {
                _stats.value = store.listStatsForOwner(owner, expectedWipeGeneration, canContinue)
                hydratedStatsOwners.add(owner)
            }
            recorded
        }
    }

    internal data class FinishedOutcome(
        val statKey: String,
        val eventKey: String,
        val didWin: Boolean
    )

    internal fun extractResignOutcome(
        owner: String,
        prevSession: GameSession?,
        nextSession: GameSession,
        resignedBy: String
    ): FinishedOutcome? {
        if (prevSession == null) return null
        if (prevSession.status != GameSessionStatus.ACTIVE || nextSession.status != GameSessionStatus.COMPLETED) {
            return null
        }
        if (owner !in prevSession.players || resignedBy !in prevSession.players) return null
        if (extractFinishedOutcome(owner, prevSession) != null) return null
        val others = prevSession.players.filter { it != owner }
        val isHeadToHead = if (prevSession.transport == GameTransport.NEARBY_BLE) {
            false
        } else when (prevSession.game) {
            GameKind.LUDO -> {
                val prevState = LudoEngine.stateForSession(prevSession)
                others.size == 1 && (prevState == null || prevState.seats.size <= 2)
            }
            GameKind.WILD_8S -> {
                val prevState = prevSession.stateJson?.let(Wild8sEngine::decodeState)
                prevSession.transport != GameTransport.CIRCLE &&
                    others.size == 1 &&
                    (prevState == null || prevState.dealtRoster.size <= 2)
            }
            GameKind.IMPOSTOR -> false
            else -> others.size == 1
        }
        val opponentKey = if (isHeadToHead) others[0] else PlayStatsSnapshot.OPPONENT_GROUP
        val didWin = resignedBy != owner
        val eventKey = when (prevSession.game) {
            GameKind.POOL_8 -> {
                val state = prevSession.stateJson?.let(Pool8Engine::decodeState)
                if (state != null && state.phase != PoolPhase.PLAYING) return null
                "pool8:${nextSession.sessionId}:match"
            }
            GameKind.LUDO -> {
                val state = LudoEngine.stateForSession(prevSession)
                if (state?.winnerPubkey != null) return null
                "ludo:${nextSession.sessionId}:match"
            }
            GameKind.WILD_8S -> {
                val state = prevSession.stateJson?.let(Wild8sEngine::decodeState) ?: return null
                if (state.phase != Wild8sPhase.PLAYING) return null
                "wild8s:${nextSession.sessionId}:r${state.round}"
            }
            GameKind.IMPOSTOR -> {
                val state = prevSession.stateJson?.let(ImpostorEngine::decodeState) ?: return null
                if (state.phase == ImpostorPhase.WAITING_DEAL || state.phase == ImpostorPhase.REVEALED) {
                    return null
                }
                "impostor:${nextSession.sessionId}:r${state.round}"
            }
        }
        return FinishedOutcome(
            statKey = PlayStatsSnapshot.statKey(prevSession.game, opponentKey),
            eventKey = eventKey,
            didWin = didWin
        )
    }

    internal fun extractFinishedOutcome(owner: String, session: GameSession): FinishedOutcome? {
        if (owner !in session.players) return null
        if (session.status != GameSessionStatus.ACTIVE && session.status != GameSessionStatus.COMPLETED) {
            return null
        }
        val others = session.players.filter { it != owner }
        val opponentKey = if (session.transport != GameTransport.NEARBY_BLE && others.size == 1) {
            others[0]
        } else {
            PlayStatsSnapshot.OPPONENT_GROUP
        }
        return when (session.game) {
            GameKind.POOL_8 -> {
                val state = Pool8Engine.decodeState(session.stateJson) ?: return null
                if (state.phase != PoolPhase.FINISHED) return null
                val winnerIdx = state.winnerIndex ?: return null
                val mySeat = session.players.indexOf(owner)
                if (mySeat !in Pool8Constants.PLAYER_0..Pool8Constants.PLAYER_1) return null
                FinishedOutcome(
                    statKey = PlayStatsSnapshot.statKey(GameKind.POOL_8, opponentKey),
                    eventKey = "pool8:${session.sessionId}:match",
                    didWin = winnerIdx == mySeat
                )
            }
            GameKind.LUDO -> {
                val state = LudoEngine.stateForSession(session) ?: return null
                val winner = state.winnerPubkey ?: return null
                val ludoOpponentKey = if (session.transport != GameTransport.NEARBY_BLE &&
                    others.size == 1 &&
                    state.seats.size <= 2
                ) {
                    others[0]
                } else {
                    PlayStatsSnapshot.OPPONENT_GROUP
                }
                FinishedOutcome(
                    statKey = PlayStatsSnapshot.statKey(GameKind.LUDO, ludoOpponentKey),
                    eventKey = "ludo:${session.sessionId}:match",
                    didWin = winner == owner
                )
            }
            GameKind.WILD_8S -> {
                val state = Wild8sEngine.decodeState(session.stateJson) ?: return null
                if (state.phase != Wild8sPhase.ROUND_OVER) return null
                val winner = state.winnerPubkey ?: return null
                val wildOpponentKey = if (session.transport != GameTransport.NEARBY_BLE &&
                    session.transport != GameTransport.CIRCLE &&
                    others.size == 1 &&
                    state.dealtRoster.size <= 2
                ) {
                    others[0]
                } else {
                    PlayStatsSnapshot.OPPONENT_GROUP
                }
                FinishedOutcome(
                    statKey = PlayStatsSnapshot.statKey(GameKind.WILD_8S, wildOpponentKey),
                    eventKey = "wild8s:${session.sessionId}:r${state.round}",
                    didWin = winner == owner
                )
            }
            GameKind.IMPOSTOR -> {
                val state = ImpostorEngine.decodeState(session.stateJson) ?: return null
                val reveal = state.reveal ?: return null
                if (state.phase != ImpostorPhase.REVEALED || !reveal.verifiedDeal) return null
                val wasImpostor = owner in reveal.impostors
                val didWin = when (reveal.winner) {
                    ImpostorProtocol.WINNER_IMPOSTOR -> wasImpostor
                    ImpostorProtocol.WINNER_CREW -> !wasImpostor
                    else -> return null
                }
                FinishedOutcome(
                    statKey = PlayStatsSnapshot.statKey(GameKind.IMPOSTOR, PlayStatsSnapshot.OPPONENT_GROUP),
                    eventKey = "impostor:${session.sessionId}:r${state.round}",
                    didWin = didWin
                )
            }
        }
    }

    fun clearOtherOwners(context: Context, activeOwnerPubkey: String) {
        val app = context.applicationContext
        synchronized(lock) {
            playEpoch.incrementAndGet()
            autoResponseParent.cancel()
            autoResponseParent = SupervisorJob()
            inviteAlertLastMsByHost.clear()
            val keep = activeOwnerPubkey.trim().lowercase().takeIf { HEX64.matches(it) }
            if (keep == null) {
                hydratedSecretsOwners.clear()
                hydratedStatsOwners.clear()
                pendingPrivateByOwner.clear()
            } else {
                hydratedSecretsOwners.retainAll(setOf(keep))
                hydratedStatsOwners.retainAll(setOf(keep))
                pendingPrivateByOwner.keys.retainAll(setOf(keep))
            }
            impostorRoleStore.clearOtherOwners(activeOwnerPubkey)
            wild8sHandStore.clearOtherOwners(activeOwnerPubkey)
            ludoNonceStore.clearOtherOwners(activeOwnerPubkey)
            Pool8Controller.clearOtherOwners(activeOwnerPubkey)
            storeFor(app).clearOtherOwners(activeOwnerPubkey)
            val eng = engineInstance
            if (eng != null) {
                eng.clearOtherOwners(activeOwnerPubkey)
                _sessions.value = eng.listSessions(activeOwnerPubkey)
            } else {
                _sessions.value = emptyList()
            }
            _stats.value = if (keep != null) {
                hydratedStatsOwners.add(keep)
                storeFor(app).listStatsForOwner(keep)
            } else {
                PlayStatsSnapshot.EMPTY
            }
        }
    }

    fun wipe(context: Context): Boolean {
        val app = context.applicationContext
        return synchronized(lock) {
            playEpoch.incrementAndGet()
            autoResponseParent.cancel()
            autoResponseParent = SupervisorJob()
            inviteAlertLastMsByHost.clear()
            hydratedSecretsOwners.clear()
            hydratedStatsOwners.clear()
            pendingPrivateByOwner.clear()
            val eng = engineInstance
            engineInstance = null
            _sessions.value = emptyList()
            _stats.value = PlayStatsSnapshot.EMPTY
            impostorRoleStore.wipe()
            wild8sHandStore.wipe()
            ludoNonceStore.clearAll()
            val ramCleared = eng?.wipe() ?: (storeProviderForTests?.invoke(app)?.wipeAll() ?: true)
            Pool8Controller.clearFrames()
            val storeWiped = GameSessionStore.wipe(app)
            ramCleared && storeWiped
        }
    }

    fun storeImpostorRoleGuarded(
        context: Context,
        ownerPubkey: String,
        role: ImpostorPrivateRole,
        persist: Boolean,
        expectedEpoch: Long = playEpoch.get(),
        expectedWipeGeneration: Long = GameSessionStore.wipeGeneration()
    ): Boolean = synchronized(lock) {
        if (playEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return@synchronized false
        if (!impostorRoleStore.storeRole(ownerPubkey, role)) return@synchronized false
        if (persist) {
            val json = serializeImpostorRole(role)
            if (!storeFor(context.applicationContext).upsertSecret(
                    ownerPubkey = ownerPubkey,
                    sessionId = role.sessionId,
                    secretKind = GameSessionStore.SECRET_KIND_IMPOSTOR_ROLE,
                    roundKey = role.round.toString(),
                    payloadJson = json,
                    expectedWipeGeneration = expectedWipeGeneration,
                    shouldContinue = { playEpoch.get() == expectedEpoch && !FeedAccount.state.value.wiping }
                )
            ) {
                Log.w(TAG, "Failed to persist impostor role secret")
            }
        }
        true
    }

    fun storeImpostorHostSecretGuarded(
        context: Context,
        ownerPubkey: String,
        secret: HostDealSecret,
        persist: Boolean,
        expectedEpoch: Long = playEpoch.get(),
        expectedWipeGeneration: Long = GameSessionStore.wipeGeneration()
    ): Boolean = synchronized(lock) {
        if (playEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return@synchronized false
        if (!impostorRoleStore.storeHostSecret(ownerPubkey, secret)) return@synchronized false
        if (persist) {
            val json = serializeImpostorHostSecret(secret)
            if (!storeFor(context.applicationContext).upsertSecret(
                    ownerPubkey = ownerPubkey,
                    sessionId = secret.sessionId,
                    secretKind = GameSessionStore.SECRET_KIND_IMPOSTOR_HOST,
                    roundKey = secret.round.toString(),
                    payloadJson = json,
                    expectedWipeGeneration = expectedWipeGeneration,
                    shouldContinue = { playEpoch.get() == expectedEpoch && !FeedAccount.state.value.wiping }
                )
            ) {
                Log.w(TAG, "Failed to persist impostor host secret")
            }
        }
        true
    }

    fun storeWild8sHandGuarded(
        context: Context,
        ownerPubkey: String,
        hand: Wild8sPrivateHand,
        persist: Boolean,
        expectedEpoch: Long = playEpoch.get(),
        expectedWipeGeneration: Long = GameSessionStore.wipeGeneration()
    ): Boolean = synchronized(lock) {
        if (playEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return@synchronized false
        if (!wild8sHandStore.storeHand(ownerPubkey, hand)) return@synchronized false
        if (persist) {
            persistWild8sHandLocked(context.applicationContext, ownerPubkey, hand, expectedEpoch, expectedWipeGeneration)
        }
        true
    }

    fun removeWild8sCardGuarded(
        context: Context,
        ownerPubkey: String,
        sessionId: String,
        round: Int,
        cardId: Int,
        usedSlotKey: String?,
        persist: Boolean,
        expectedEpoch: Long = playEpoch.get(),
        expectedWipeGeneration: Long = GameSessionStore.wipeGeneration()
    ): Boolean = synchronized(lock) {
        if (playEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return@synchronized false
        if (!wild8sHandStore.removeCard(ownerPubkey, sessionId, round, cardId, usedSlotKey)) return@synchronized false
        if (persist) {
            val updated = wild8sHandStore.getHand(ownerPubkey, sessionId, round)
            if (updated != null) {
                persistWild8sHandLocked(context.applicationContext, ownerPubkey, updated, expectedEpoch, expectedWipeGeneration)
            }
        }
        true
    }

    fun addWild8sDrawnCardsGuarded(
        context: Context,
        ownerPubkey: String,
        sessionId: String,
        round: Int,
        drawSeq: Int,
        drawnCards: List<Int>,
        drawnTokens: List<String>,
        persist: Boolean,
        expectedEpoch: Long = playEpoch.get(),
        expectedWipeGeneration: Long = GameSessionStore.wipeGeneration()
    ): Boolean = synchronized(lock) {
        if (playEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return@synchronized false
        if (!wild8sHandStore.addDrawnCards(ownerPubkey, sessionId, round, drawSeq, drawnCards, drawnTokens)) {
            return@synchronized false
        }
        if (persist) {
            val updated = wild8sHandStore.getHand(ownerPubkey, sessionId, round)
            if (updated != null) {
                persistWild8sHandLocked(context.applicationContext, ownerPubkey, updated, expectedEpoch, expectedWipeGeneration)
            }
        }
        true
    }

    fun storeWild8sHostDeckGuarded(
        context: Context,
        ownerPubkey: String,
        deck: Wild8sHostDeck,
        isUpdate: Boolean,
        persist: Boolean,
        expectedEpoch: Long = playEpoch.get(),
        expectedWipeGeneration: Long = GameSessionStore.wipeGeneration()
    ): Boolean = synchronized(lock) {
        if (playEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return@synchronized false
        val ok = if (isUpdate) {
            wild8sHandStore.updateHostDeck(ownerPubkey, deck)
        } else {
            wild8sHandStore.storeHostDeck(ownerPubkey, deck)
        }
        if (!ok) return@synchronized false
        if (persist) {
            val json = serializeWild8sHostDeck(deck)
            if (!storeFor(context.applicationContext).upsertSecret(
                    ownerPubkey = ownerPubkey,
                    sessionId = deck.sessionId,
                    secretKind = GameSessionStore.SECRET_KIND_WILD8S_HOST,
                    roundKey = deck.round.toString(),
                    payloadJson = json,
                    expectedWipeGeneration = expectedWipeGeneration,
                    shouldContinue = { playEpoch.get() == expectedEpoch && !FeedAccount.state.value.wiping }
                )
            ) {
                Log.w(TAG, "Failed to persist wild8s host deck secret")
            }
        }
        true
    }

    fun putLudoNonceGuarded(
        context: Context,
        ownerPubkey: String,
        sessionId: String,
        roundSeq: Long,
        nonceHex: String,
        persist: Boolean,
        expectedEpoch: Long = playEpoch.get(),
        expectedWipeGeneration: Long = GameSessionStore.wipeGeneration()
    ): Boolean = synchronized(lock) {
        if (playEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return@synchronized false
        if (!ludoNonceStore.put(ownerPubkey, sessionId, roundSeq, nonceHex)) return@synchronized false
        if (persist) {
            val json = JsonObject().apply { addProperty("n", nonceHex) }.toString()
            if (!storeFor(context.applicationContext).upsertSecret(
                    ownerPubkey = ownerPubkey,
                    sessionId = sessionId,
                    secretKind = GameSessionStore.SECRET_KIND_LUDO_NONCE,
                    roundKey = roundSeq.toString(),
                    payloadJson = json,
                    expectedWipeGeneration = expectedWipeGeneration,
                    shouldContinue = { playEpoch.get() == expectedEpoch && !FeedAccount.state.value.wiping }
                )
            ) {
                Log.w(TAG, "Failed to persist ludo nonce secret")
            }
        }
        true
    }

    fun removeLudoNonceGuarded(
        context: Context,
        ownerPubkey: String,
        sessionId: String,
        roundSeq: Long,
        persist: Boolean,
        expectedEpoch: Long = playEpoch.get(),
        expectedWipeGeneration: Long = GameSessionStore.wipeGeneration()
    ) = synchronized(lock) {
        if (playEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return@synchronized
        ludoNonceStore.remove(ownerPubkey, sessionId, roundSeq)
        if (persist) {
            storeFor(context.applicationContext).deleteSecret(
                ownerPubkey = ownerPubkey,
                sessionId = sessionId,
                secretKind = GameSessionStore.SECRET_KIND_LUDO_NONCE,
                roundKey = roundSeq.toString(),
                expectedWipeGeneration = expectedWipeGeneration,
                shouldContinue = { playEpoch.get() == expectedEpoch && !FeedAccount.state.value.wiping }
            )
        }
    }

    fun clearLudoSessionNoncesGuarded(
        context: Context,
        ownerPubkey: String,
        sessionId: String,
        persist: Boolean,
        expectedEpoch: Long = playEpoch.get(),
        expectedWipeGeneration: Long = GameSessionStore.wipeGeneration()
    ) = synchronized(lock) {
        if (playEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return@synchronized
        ludoNonceStore.clearSession(ownerPubkey, sessionId)
        if (persist) {
            storeFor(context.applicationContext).deleteSecret(
                ownerPubkey = ownerPubkey,
                sessionId = sessionId,
                secretKind = GameSessionStore.SECRET_KIND_LUDO_NONCE,
                roundKey = null,
                expectedWipeGeneration = expectedWipeGeneration,
                shouldContinue = { playEpoch.get() == expectedEpoch && !FeedAccount.state.value.wiping }
            )
        }
    }

    fun publishPool8FramesGuarded(
        ownerPubkey: String,
        sessionId: String,
        stateHash: String,
        frames: List<LongArray>,
        expectedEpoch: Long = playEpoch.get()
    ) = synchronized(lock) {
        if (playEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return@synchronized
        Pool8Controller.publishFrames(ownerPubkey, sessionId, stateHash, frames)
    }

    private fun persistWild8sHandLocked(
        app: Context,
        ownerPubkey: String,
        hand: Wild8sPrivateHand,
        expectedEpoch: Long,
        expectedWipeGeneration: Long
    ) {
        val json = serializeWild8sHand(hand)
        if (!storeFor(app).upsertSecret(
                ownerPubkey = ownerPubkey,
                sessionId = hand.sessionId,
                secretKind = GameSessionStore.SECRET_KIND_WILD8S_HAND,
                roundKey = hand.round.toString(),
                payloadJson = json,
                expectedWipeGeneration = expectedWipeGeneration,
                shouldContinue = { playEpoch.get() == expectedEpoch && !FeedAccount.state.value.wiping }
            )
        ) {
            Log.w(TAG, "Failed to persist wild8s hand secret")
        }
    }

    private fun hydratePersistentSecretsLocked(
        app: Context,
        owner: String,
        expectedWipeGeneration: Long,
        shouldContinue: () -> Boolean
    ) {
        if (!shouldContinue() || owner in hydratedSecretsOwners) return
        val rows = storeFor(app).listSecretsForOwner(owner, expectedWipeGeneration, shouldContinue)
        if (!shouldContinue()) return
        for (row in rows) {
            when (row.secretKind) {
                GameSessionStore.SECRET_KIND_IMPOSTOR_ROLE ->
                    deserializeImpostorRole(row.sessionId, row.payloadJson)?.let {
                        impostorRoleStore.storeRole(owner, it)
                    }
                GameSessionStore.SECRET_KIND_IMPOSTOR_HOST ->
                    deserializeImpostorHostSecret(row.sessionId, row.payloadJson)?.let {
                        impostorRoleStore.storeHostSecret(owner, it)
                    }
                GameSessionStore.SECRET_KIND_WILD8S_HAND ->
                    deserializeWild8sHand(row.sessionId, row.payloadJson)?.let {
                        wild8sHandStore.storeHand(owner, it)
                    }
                GameSessionStore.SECRET_KIND_WILD8S_HOST ->
                    deserializeWild8sHostDeck(row.sessionId, row.payloadJson)?.let {
                        wild8sHandStore.storeHostDeck(owner, it)
                    }
                GameSessionStore.SECRET_KIND_LUDO_NONCE -> {
                    val roundSeq = LudoProtocol.parseStrictNonNegativeLong(row.roundKey, LudoProtocol.MAX_ROLL_SEQ)
                    val nonce = parseStrictObj(row.payloadJson)?.get("n")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                    if (roundSeq != null && nonce != null && HEX64.matches(nonce)) {
                        ludoNonceStore.put(owner, row.sessionId, roundSeq, nonce)
                    }
                }
            }
        }
        hydratedSecretsOwners.add(owner)
    }

    private fun serializeImpostorRole(role: ImpostorPrivateRole): String = JsonObject().apply {
        addProperty("round", role.round)
        addProperty("role", role.role.wireId)
        addProperty("deckId", role.deckId)
        role.wordIndex?.let { addProperty("wordIndex", it) }
    }.toString()

    private fun deserializeImpostorRole(sessionId: String, raw: String): ImpostorPrivateRole? = runCatching {
        val o = parseStrictObj(raw) ?: return null
        val round = o.get("round").asInt
        val role = ImpostorRole.fromWireId(o.get("role").asString) ?: return null
        val deckId = o.get("deckId").asString
        val wordIndex = if (o.has("wordIndex")) o.get("wordIndex").asInt else null
        ImpostorPrivateRole(sessionId, round, role, deckId, wordIndex)
    }.getOrNull()

    private fun serializeImpostorHostSecret(secret: HostDealSecret): String = JsonObject().apply {
        addProperty("round", secret.round)
        addProperty("deckId", secret.deckId)
        addProperty("wordIndex", secret.wordIndex)
        add("impostorPubkeys", JsonArray().apply { secret.impostorPubkeys.forEach { add(it) } })
        addProperty("saltHex", secret.saltHex)
    }.toString()

    private fun deserializeImpostorHostSecret(sessionId: String, raw: String): HostDealSecret? = runCatching {
        val o = parseStrictObj(raw) ?: return null
        val round = o.get("round").asInt
        val deckId = o.get("deckId").asString
        val wordIndex = o.get("wordIndex").asInt
        val imps = o.getAsJsonArray("impostorPubkeys").map { it.asString }
        val salt = o.get("saltHex").asString
        HostDealSecret(sessionId, round, deckId, wordIndex, imps, salt)
    }.getOrNull()

    private fun serializeWild8sHand(hand: Wild8sPrivateHand): String = JsonObject().apply {
        addProperty("round", hand.round)
        addProperty("dealCommit", hand.dealCommit)
        add("cards", JsonArray().apply { hand.cards.forEach { add(it) } })
        add("appliedDrawSeqs", JsonArray().apply { hand.appliedDrawSeqs.sorted().forEach { add(it) } })
        add("initialCards", JsonArray().apply { hand.initialCards.forEach { add(it) } })
        add("initialTokens", JsonArray().apply { hand.initialTokens.forEach { add(it) } })
        add("drawBatches", JsonObject().apply {
            hand.drawBatches.forEach { (dseq, batch) ->
                add(dseq.toString(), JsonObject().apply {
                    add("c", JsonArray().apply { batch.cards.forEach { add(it) } })
                    add("t", JsonArray().apply { batch.tokens.forEach { add(it) } })
                })
            }
        })
        add("usedSlots", JsonArray().apply { hand.usedSlots.sorted().forEach { add(it) } })
    }.toString()

    private fun deserializeWild8sHand(sessionId: String, raw: String): Wild8sPrivateHand? = runCatching {
        val o = parseStrictObj(raw) ?: return null
        val round = o.get("round").asInt
        val dealCommit = o.get("dealCommit").asString
        val cards = o.getAsJsonArray("cards").map { it.asInt }
        val appliedDrawSeqs = o.getAsJsonArray("appliedDrawSeqs").map { it.asInt }.toSet()
        val initialCards = o.getAsJsonArray("initialCards").map { it.asInt }
        val initialTokens = o.getAsJsonArray("initialTokens").map { it.asString }
        val drawBatches = LinkedHashMap<Int, Wild8sDrawBatch>()
        o.getAsJsonObject("drawBatches")?.entrySet()?.forEach { (k, v) ->
            val dseq = k.toInt()
            val bo = v.asJsonObject
            drawBatches[dseq] = Wild8sDrawBatch(
                cards = bo.getAsJsonArray("c").map { it.asInt },
                tokens = bo.getAsJsonArray("t").map { it.asString }
            )
        }
        val usedSlots = o.getAsJsonArray("usedSlots").map { it.asString }.toSet()
        Wild8sPrivateHand(
            sessionId = sessionId,
            round = round,
            dealCommit = dealCommit,
            cards = cards,
            appliedDrawSeqs = appliedDrawSeqs,
            initialCards = initialCards,
            initialTokens = initialTokens,
            drawBatches = drawBatches,
            usedSlots = usedSlots
        )
    }.getOrNull()

    private fun serializeWild8sHostDeck(deck: Wild8sHostDeck): String = JsonObject().apply {
        addProperty("round", deck.round)
        add("deckOrder", JsonArray().apply { deck.deckOrder.forEach { add(it) } })
        addProperty("nextDrawIndex", deck.nextDrawIndex)
        addProperty("saltHex", deck.saltHex)
        addProperty("nextDrawSeq", deck.nextDrawSeq)
        add("initialDeckOrder", JsonArray().apply { deck.initialDeckOrder.forEach { add(it) } })
    }.toString()

    private fun deserializeWild8sHostDeck(sessionId: String, raw: String): Wild8sHostDeck? = runCatching {
        val o = parseStrictObj(raw) ?: return null
        val round = o.get("round").asInt
        val deckOrder = o.getAsJsonArray("deckOrder").map { it.asInt }
        val nextDrawIndex = o.get("nextDrawIndex").asInt
        val saltHex = o.get("saltHex").asString
        val nextDrawSeq = o.get("nextDrawSeq").asInt
        val initialDeckOrder = o.getAsJsonArray("initialDeckOrder")?.map { it.asInt } ?: deckOrder
        Wild8sHostDeck(sessionId, round, deckOrder, nextDrawIndex, saltHex, nextDrawSeq, initialDeckOrder)
    }.getOrNull()

    private fun parseStrictObj(raw: String): JsonObject? = try {
        val reader = JsonReader(StringReader(raw)).apply { strictness = Strictness.STRICT }
        val el = com.google.gson.Gson().getAdapter(JsonElement::class.java).read(reader)
        if (reader.peek() != JsonToken.END_DOCUMENT) null
        else if (el != null && el.isJsonObject) el.asJsonObject else null
    } catch (_: Exception) {
        null
    }

    private fun publishPool8RemoteFrames(
        ownerPubkey: String,
        prevStateJson: String?,
        acceptedSession: GameSession,
        envelope: GameEnvelope,
        expectedEpoch: Long
    ) {
        if (playEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return
        val nextHash = Pool8Engine.decodeState(acceptedSession.stateJson)?.stateHash ?: return
        val prevState = if (prevStateJson == null) {
            Pool8Rules.initialState()
        } else {
            Pool8Engine.decodeState(prevStateJson) ?: return
        }
        val (shot, _) = Pool8Engine.decodeShotPayload(envelope.payload) ?: return
        val outcome = runCatching {
            Pool8Rules.applyShot(prevState, shot, recordFrames = true)
        }.getOrNull() ?: return
        if (outcome.rejectedReason != null || outcome.nextState.stateHash != nextHash) return
        publishPool8FramesGuarded(ownerPubkey, acceptedSession.sessionId, nextHash, outcome.simulation.frames, expectedEpoch)
    }
}
