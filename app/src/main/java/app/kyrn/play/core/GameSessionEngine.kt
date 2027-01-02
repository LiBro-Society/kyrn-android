package app.kyrn.play.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

class GameSessionEngine(
    private val store: GameSessionStore? = null,
    private val clockSec: () -> Long = { System.currentTimeMillis() / 1_000L },
    initialValidators: Map<GameKind, GameMoveValidator> = emptyMap()
) {
    sealed class EngineResult {
        data class Accepted(val session: GameSession) : EngineResult()
        data class Buffered(val session: GameSession? = null) : EngineResult()
        data class Rejected(val reason: String, val transient: Boolean = false) : EngineResult()
    }

    private data class BufferedEnvelope(
        val sender: String,
        val transport: GameTransport,
        val channelId: String?,
        val envelope: GameEnvelope,
        val bufferedAtSec: Long
    )

    private data class AppliedStep(
        val prevSession: GameSession?,
        val nextSession: GameSession,
        val sender: String,
        val envelope: GameEnvelope
    )

    private val lock = Any()
    private val random = SecureRandom()
    private val validators = ConcurrentHashMap<GameKind, GameMoveValidator>(initialValidators)

    @Volatile
    private var activeOwnerPubkey: String? = null

    private val bleSessionsByOwner = HashMap<String, LinkedHashMap<String, GameSession>>()
    private val persistentSessionsByOwner = HashMap<String, LinkedHashMap<String, GameSession>>()
    private val reorderBufferByOwner = HashMap<String, HashMap<String, LinkedHashMap<String, BufferedEnvelope>>>()

    private val _sessions = MutableStateFlow<List<GameSession>>(emptyList())
    val sessions: StateFlow<List<GameSession>> = _sessions.asStateFlow()

    fun registerValidator(game: GameKind, validator: GameMoveValidator) {
        validators[game] = validator
    }

    fun generateSessionId(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        val hexChars = "0123456789abcdef"
        val out = CharArray(32)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }

    fun setActiveOwner(
        ownerPubkeyHex: String?,
        expectedWipeGeneration: Long = GameSessionStore.wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ) = synchronized(lock) {
        if (!shouldContinue()) return@synchronized
        val norm = normalizeHex64(ownerPubkeyHex)
        activeOwnerPubkey = norm
        if (norm == null) {
            _sessions.value = emptyList()
            return@synchronized
        }
        loadPersistentLocked(norm, expectedWipeGeneration, shouldContinue)
        pruneExpiredBleLocked(norm, clockSec())
        publishSessionsLocked()
    }

    fun listSessions(
        ownerPubkeyHex: String? = activeOwnerPubkey,
        expectedWipeGeneration: Long = GameSessionStore.wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ): List<GameSession> = synchronized(lock) {
        if (!shouldContinue()) return@synchronized emptyList()
        val norm = normalizeHex64(ownerPubkeyHex) ?: return@synchronized emptyList()
        pruneExpiredBleLocked(norm, clockSec())
        ensurePersistentLoadedLocked(norm, expectedWipeGeneration, shouldContinue)
        collectSortedLocked(norm)
    }

    fun getSession(
        ownerPubkeyHex: String,
        sessionId: String,
        expectedWipeGeneration: Long = GameSessionStore.wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ): GameSession? = synchronized(lock) {
        if (!shouldContinue()) return@synchronized null
        val normOwner = normalizeHex64(ownerPubkeyHex) ?: return@synchronized null
        val normSid = sessionId.trim().lowercase()
        if (!SID32.matches(normSid)) return@synchronized null
        pruneExpiredBleLocked(normOwner, clockSec())
        ensurePersistentLoadedLocked(normOwner, expectedWipeGeneration, shouldContinue)
        bleSessionsByOwner[normOwner]?.get(normSid)
            ?: persistentSessionsByOwner[normOwner]?.get(normSid)
    }

    fun createLobby(
        ownerPubkeyHex: String,
        game: GameKind,
        transport: GameTransport,
        channelId: String? = null,
        sessionId: String = generateSessionId(),
        initialPayload: Map<String, String> = emptyMap(),
        expectedWipeGeneration: Long = GameSessionStore.wipeGeneration(),
        shouldContinue: () -> Boolean = { true }
    ): Pair<EngineResult, GameEnvelope?> = synchronized(lock) {
        if (!shouldContinue()) return@synchronized EngineResult.Rejected("Operation cancelled") to null
        val normOwner = normalizeHex64(ownerPubkeyHex)
            ?: return@synchronized EngineResult.Rejected("Invalid owner pubkey") to null
        val normChannel = validateChannelId(transport, channelId)
            ?: return@synchronized EngineResult.Rejected("Invalid channelId for transport") to null
        val effectiveChannel = if (transport == GameTransport.NEARBY_BLE) null else normChannel
        val normSid = sessionId.trim().lowercase()
        if (!SID32.matches(normSid)) {
            return@synchronized EngineResult.Rejected("Invalid sessionId") to null
        }
        val env = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = game,
            sessionId = normSid,
            seq = 0L,
            op = GameOp.LOBBY,
            payload = initialPayload
        )
        if (runCatching { GameWireCodec.encode(env) }.isFailure) {
            return@synchronized EngineResult.Rejected("Invalid lobby payload") to null
        }
        val res = applyEnvelopeLocked(
            owner = normOwner,
            sender = normOwner,
            transport = transport,
            envelope = env,
            channelId = effectiveChannel,
            expectedWipeGeneration = expectedWipeGeneration,
            shouldContinue = shouldContinue
        )
        if (res is EngineResult.Accepted) res to env else res to null
    }

    fun applyEnvelope(
        ownerPubkeyHex: String,
        senderPubkeyHex: String,
        transport: GameTransport,
        envelope: GameEnvelope,
        channelId: String? = null,
        expectedWipeGeneration: Long = GameSessionStore.wipeGeneration(),
        shouldContinue: () -> Boolean = { true },
        onAppliedStep: ((prevSession: GameSession?, nextSession: GameSession, stepSender: String, appliedEnvelope: GameEnvelope) -> Unit)? = null
    ): EngineResult {
        val appliedSteps = ArrayList<AppliedStep>(4)
        val result = synchronized(lock) {
            if (!shouldContinue()) {
                return@synchronized EngineResult.Rejected("Operation cancelled", transient = true)
            }
            val normOwner = normalizeHex64(ownerPubkeyHex)
                ?: return@synchronized EngineResult.Rejected("Invalid owner pubkey")
            val normSender = normalizeHex64(senderPubkeyHex)
                ?: return@synchronized EngineResult.Rejected("Invalid sender pubkey")
            val normChannel = validateChannelId(transport, channelId)
                ?: return@synchronized EngineResult.Rejected("Invalid channelId for transport")
            val effectiveChannel = if (transport == GameTransport.NEARBY_BLE) null else normChannel
            applyEnvelopeLocked(
                owner = normOwner,
                sender = normSender,
                transport = transport,
                envelope = envelope,
                channelId = effectiveChannel,
                expectedWipeGeneration = expectedWipeGeneration,
                shouldContinue = shouldContinue,
                appliedStepsOut = appliedSteps
            )
        }
        if (result is EngineResult.Accepted && onAppliedStep != null) {
            for (step in appliedSteps) {
                onAppliedStep(step.prevSession, step.nextSession, step.sender, step.envelope)
            }
        }
        return result
    }

    private fun applyEnvelopeLocked(
        owner: String,
        sender: String,
        transport: GameTransport,
        envelope: GameEnvelope,
        channelId: String?,
        expectedWipeGeneration: Long,
        shouldContinue: () -> Boolean,
        appliedStepsOut: MutableList<AppliedStep> = ArrayList(4)
    ): EngineResult {
        if (!shouldContinue()) {
            return EngineResult.Rejected("Operation cancelled", transient = true)
        }
        if (envelope.version != GameWireCodec.WIRE_VERSION) {
            return EngineResult.Rejected("Unsupported wire version")
        }
        if (!SID32.matches(envelope.sessionId)) {
            return EngineResult.Rejected("Invalid session id")
        }
        if (envelope.seq < 0L) {
            return EngineResult.Rejected("Negative sequence number")
        }
        if (!envelope.game.supportsTransport(transport)) {
            return EngineResult.Rejected("${envelope.game.displayName} does not support ${transport.name}")
        }

        val nowSec = clockSec()
        pruneExpiredBleLocked(owner, nowSec)
        pruneExpiredReorderLocked(owner, nowSec)
        if (transport != GameTransport.NEARBY_BLE) {
            ensurePersistentLoadedLocked(owner, expectedWipeGeneration, shouldContinue)
        }

        val bleMap = bleSessionsByOwner.getOrPut(owner) { LinkedHashMap() }
        val persMap = persistentSessionsByOwner.getOrPut(owner) { LinkedHashMap() }
        val targetMap = if (transport == GameTransport.NEARBY_BLE) bleMap else persMap

        val otherMap = if (transport == GameTransport.NEARBY_BLE) persMap else bleMap
        if (otherMap.containsKey(envelope.sessionId)) {
            return EngineResult.Rejected("Session ID belongs to a different transport")
        }

        val cap = if (transport == GameTransport.NEARBY_BLE) MAX_BLE_ROOMS_PER_OWNER else MAX_SESSIONS_PER_OWNER
        val existing = targetMap[envelope.sessionId]
        val appliedSteps = appliedStepsOut

        val firstApplied: GameSession = if (existing == null) {
            if (envelope.op != GameOp.LOBBY) {
                return EngineResult.Rejected("Unknown session for op ${envelope.op.wireId}", transient = true)
            }
            if (envelope.seq != 0L) {
                return EngineResult.Rejected("Lobby creation must start at seq 0")
            }
            if (sender != owner) {
                if (transport == GameTransport.NEARBY_BLE) {
                    val senderRemoteLobbies = targetMap.values.count {
                        it.status == GameSessionStatus.LOBBY && it.hostPubkey == sender
                    }
                    if (senderRemoteLobbies >= MAX_REMOTE_BLE_LOBBIES_PER_SENDER) {
                        return EngineResult.Rejected("Remote lobby limit reached")
                    }
                }
                if (targetMap.size >= cap && targetMap.values.none { evictionTier(it, owner) >= 2 }) {
                    return EngineResult.Rejected("Session capacity full")
                }
            }
            val created = GameSession(
                sessionId = envelope.sessionId,
                ownerPubkey = owner,
                game = envelope.game,
                transport = transport,
                channelId = channelId,
                hostPubkey = sender,
                players = listOf(sender),
                status = GameSessionStatus.LOBBY,
                lastSeqByPlayer = mapOf(sender to 0L),
                turnIndex = 0,
                createdAtSec = nowSec,
                updatedAtSec = nowSec,
                commitRound = null,
                stateJson = null
            )
            appliedSteps.add(AppliedStep(null, created, sender, envelope))
            created
        } else {
            if (existing.game != envelope.game) {
                return EngineResult.Rejected("Game kind mismatch")
            }
            if (existing.transport != transport) {
                return EngineResult.Rejected("Transport mismatch")
            }
            if (existing.channelId != channelId) {
                return EngineResult.Rejected("Channel mismatch")
            }
            if (existing.status.isTerminal) {
                return EngineResult.Rejected("Session is already ${existing.status.name}")
            }

            val lastSeq = existing.lastSeqByPlayer[sender]
            if (lastSeq != null) {
                if (envelope.seq <= lastSeq) {
                    return EngineResult.Rejected("Replayed or out-of-order seq")
                }
                if (envelope.seq - lastSeq > MAX_SEQ_JUMP) {
                    return EngineResult.Rejected("Sequence gap exceeds $MAX_SEQ_JUMP")
                }
            } else {
                if (envelope.seq > MAX_SEQ_JUMP) {
                    return EngineResult.Rejected("Initial sequence exceeds $MAX_SEQ_JUMP")
                }
            }

            val expectedNextSeq = (lastSeq ?: -1L) + 1L
            if (sender in existing.players) {
                val waitingForStart = existing.status == GameSessionStatus.LOBBY &&
                    envelope.op in REORDER_ACTIVE_OPS &&
                    envelope.seq in expectedNextSeq..(expectedNextSeq + MAX_REORDER_WINDOW)
                val aheadInActive = existing.status == GameSessionStatus.ACTIVE &&
                    envelope.seq in (expectedNextSeq + 1L)..(expectedNextSeq + MAX_REORDER_WINDOW)
                if (waitingForStart || aheadInActive) {
                    if (bufferOutOfOrderLocked(owner, existing.sessionId, sender, transport, channelId, envelope, nowSec)) {
                        return EngineResult.Buffered(existing)
                    }
                    return EngineResult.Rejected("Reorder buffer full", transient = true)
                }
            }

            val applied = applySingleToExistingLocked(existing, sender, envelope, nowSec)
            if (applied !is GameSession) {
                val rej = applied as EngineResult.Rejected
                if (rej.transient &&
                    sender != owner &&
                    sender in existing.players &&
                    envelope.seq == expectedNextSeq
                ) {
                    if (bufferOutOfOrderLocked(owner, existing.sessionId, sender, transport, channelId, envelope, nowSec)) {
                        return EngineResult.Buffered(existing)
                    }
                }
                return rej
            }
            appliedSteps.add(AppliedStep(existing, applied, sender, envelope))
            applied
        }

        val reorderSnapshot = reorderBufferByOwner[owner]?.get(firstApplied.sessionId)?.let { LinkedHashMap(it) }
        var latestSession = firstApplied
        if (!latestSession.status.isTerminal) {
            latestSession = drainReorderBufferLocked(
                owner = owner,
                initialSession = latestSession,
                nowSec = nowSec,
                appliedSteps = appliedSteps
            )
        }

        if (transport != GameTransport.NEARBY_BLE) {
            val s = store
            if (s != null && !s.upsert(latestSession, expectedWipeGeneration, shouldContinue)) {
                if (reorderSnapshot != null && reorderSnapshot.isNotEmpty()) {
                    reorderBufferByOwner.getOrPut(owner) { HashMap() }[firstApplied.sessionId] = reorderSnapshot
                }
                appliedSteps.clear()
                return EngineResult.Rejected("Failed to persist session", transient = true)
            }
        }

        if (latestSession.status.isTerminal) {
            clearReorderForSessionLocked(owner, latestSession.sessionId)
        }

        targetMap[latestSession.sessionId] = latestSession
        enforceCapLocked(owner, targetMap, cap, keepId = latestSession.sessionId)
        if (owner == activeOwnerPubkey && shouldContinue()) {
            publishSessionsLocked()
        }
        return EngineResult.Accepted(latestSession)
    }

    private fun applySingleToExistingLocked(
        existing: GameSession,
        sender: String,
        envelope: GameEnvelope,
        nowSec: Long
    ): Any {
        val updatedSeqs = HashMap(existing.lastSeqByPlayer).apply { put(sender, envelope.seq) }
        return when (envelope.op) {
            GameOp.LOBBY -> EngineResult.Rejected("Session already exists")
            GameOp.JOIN -> applyJoin(existing, sender, updatedSeqs, nowSec)
            GameOp.START -> applyStart(existing, sender, envelope, updatedSeqs, nowSec)
            GameOp.COMMIT -> applyCommit(existing, sender, envelope, updatedSeqs, nowSec)
            GameOp.REVEAL -> applyReveal(existing, sender, envelope, updatedSeqs, nowSec)
            GameOp.MOVE -> applyMove(existing, sender, envelope, updatedSeqs, nowSec)
            GameOp.RESIGN -> applyResign(existing, sender, updatedSeqs, nowSec)
        }
    }

    private fun bufferOutOfOrderLocked(
        owner: String,
        sessionId: String,
        sender: String,
        transport: GameTransport,
        channelId: String?,
        envelope: GameEnvelope,
        nowSec: Long
    ): Boolean {
        val bySession = reorderBufferByOwner.getOrPut(owner) { HashMap() }
        val buf = bySession.getOrPut(sessionId) { LinkedHashMap() }
        val key = "$sender:${envelope.seq}"
        if (buf.containsKey(key)) return true
        if (buf.size >= MAX_REORDER_BUFFER_PER_SESSION) return false
        buf[key] = BufferedEnvelope(
            sender = sender,
            transport = transport,
            channelId = channelId,
            envelope = envelope,
            bufferedAtSec = nowSec
        )
        return true
    }

    private fun drainReorderBufferLocked(
        owner: String,
        initialSession: GameSession,
        nowSec: Long,
        appliedSteps: MutableList<AppliedStep>
    ): GameSession {
        val buf = reorderBufferByOwner[owner]?.get(initialSession.sessionId) ?: return initialSession
        var current = initialSession
        var guard = 0
        while (buf.isNotEmpty() && !current.status.isTerminal && guard++ < MAX_REORDER_BUFFER_PER_SESSION * 4) {
            val candidates = buf.entries
                .asSequence()
                .filter { (_, item) ->
                    item.transport == current.transport &&
                        item.channelId == current.channelId &&
                        item.sender in current.players &&
                        item.envelope.seq == (current.lastSeqByPlayer[item.sender] ?: -1L) + 1L &&
                        (current.status == GameSessionStatus.ACTIVE || item.envelope.op !in REORDER_ACTIVE_OPS)
                }
                .sortedWith(
                    compareBy<Map.Entry<String, BufferedEnvelope>>(
                        { it.value.envelope.op.ordinal },
                        { it.value.envelope.seq },
                        { it.key }
                    )
                )
                .toList()
            if (candidates.isEmpty()) break

            var progressed = false
            for (ready in candidates) {
                if (current.status.isTerminal) break
                val item = buf[ready.key] ?: continue
                if (item.envelope.seq != (current.lastSeqByPlayer[item.sender] ?: -1L) + 1L) continue
                val applied = applySingleToExistingLocked(current, item.sender, item.envelope, nowSec)
                if (applied is GameSession) {
                    buf.remove(ready.key)
                    appliedSteps.add(AppliedStep(current, applied, item.sender, item.envelope))
                    current = applied
                    progressed = true
                    break
                } else {
                    val rej = applied as EngineResult.Rejected
                    if (rej.transient) {
                        continue
                    }
                    buf.remove(ready.key)
                    val iter = buf.entries.iterator()
                    while (iter.hasNext()) {
                        val entry = iter.next().value
                        if (entry.sender == item.sender && entry.envelope.seq > item.envelope.seq) {
                            iter.remove()
                        }
                    }
                    progressed = true
                    break
                }
            }
            if (!progressed) break
        }
        if (buf.isEmpty()) {
            clearReorderForSessionLocked(owner, initialSession.sessionId)
        }
        return current
    }

    private fun clearReorderForSessionLocked(owner: String, sessionId: String) {
        val bySession = reorderBufferByOwner[owner] ?: return
        bySession.remove(sessionId)
        if (bySession.isEmpty()) {
            reorderBufferByOwner.remove(owner)
        }
    }

    private fun pruneExpiredReorderLocked(owner: String, nowSec: Long) {
        val bySession = reorderBufferByOwner[owner] ?: return
        val sessIt = bySession.entries.iterator()
        while (sessIt.hasNext()) {
            val buf = sessIt.next().value
            val it = buf.entries.iterator()
            while (it.hasNext()) {
                if (nowSec - it.next().value.bufferedAtSec > REORDER_TTL_SEC) {
                    it.remove()
                }
            }
            if (buf.isEmpty()) sessIt.remove()
        }
        if (bySession.isEmpty()) {
            reorderBufferByOwner.remove(owner)
        }
    }

    private fun applyJoin(
        session: GameSession,
        sender: String,
        updatedSeqs: Map<String, Long>,
        nowSec: Long
    ): Any {
        if (session.status != GameSessionStatus.LOBBY) {
            return EngineResult.Rejected("Cannot join after lobby closed")
        }
        if (sender in session.players) {
            return EngineResult.Rejected("Player already in lobby")
        }
        if (session.players.size >= session.game.maxPlayers) {
            return EngineResult.Rejected("Lobby is full")
        }
        val canonicalPlayers = canonicalizePlayers(session.hostPubkey, session.players + sender)
        return session.copy(
            players = canonicalPlayers,
            lastSeqByPlayer = updatedSeqs,
            updatedAtSec = nowSec
        )
    }

    private fun applyStart(
        session: GameSession,
        sender: String,
        envelope: GameEnvelope,
        updatedSeqs: Map<String, Long>,
        nowSec: Long
    ): Any {
        if (session.status != GameSessionStatus.LOBBY) {
            return EngineResult.Rejected("Session already started")
        }
        if (sender != session.hostPubkey) {
            return EngineResult.Rejected("Only host can start session")
        }
        if (envelope.payload.keys != START_REQUIRED_KEYS) {
            return EngineResult.Rejected("Invalid start roster digest")
        }
        val rawPc = envelope.payload["pc"]
            ?: return EngineResult.Rejected("Invalid start player count")
        val rawRh = envelope.payload["rh"]
            ?: return EngineResult.Rejected("Invalid start roster hash")
        val expectedCount = parseStrictPositiveInt(rawPc, session.game.maxPlayers)
            ?: return EngineResult.Rejected("Invalid start player count")
        if (expectedCount < session.game.minPlayers) {
            return EngineResult.Rejected("Invalid start player count")
        }
        if (!ROSTER_HASH_16.matches(rawRh)) {
            return EngineResult.Rejected("Invalid start roster hash")
        }
        val expectedRosterHash = rawRh

        val canonicalPlayers = canonicalizePlayers(session.hostPubkey, session.players)
        if (canonicalPlayers.size < session.game.minPlayers) {
            return EngineResult.Rejected(
                "Need at least ${session.game.minPlayers} players to start",
                transient = true
            )
        }
        if (canonicalPlayers.size < expectedCount) {
            return EngineResult.Rejected(
                "Waiting for remaining players to join before start",
                transient = true
            )
        }
        if (canonicalPlayers.size > expectedCount || computeRosterHash(canonicalPlayers) != expectedRosterHash) {
            return EngineResult.Rejected("Start roster digest mismatch")
        }
        return session.copy(
            players = canonicalPlayers,
            status = GameSessionStatus.ACTIVE,
            lastSeqByPlayer = updatedSeqs,
            turnIndex = 0,
            updatedAtSec = nowSec
        )
    }

    private fun applyCommit(
        session: GameSession,
        sender: String,
        envelope: GameEnvelope,
        updatedSeqs: Map<String, Long>,
        nowSec: Long
    ): Any {
        if (session.status != GameSessionStatus.ACTIVE) {
            return EngineResult.Rejected("Commit only allowed in active session")
        }
        if (sender !in session.players) {
            return EngineResult.Rejected("Sender is not a player in this session")
        }
        val hash = envelope.payload["hash"]?.takeIf { HEX64_LOWER.matches(it) }
            ?: return EngineResult.Rejected("Missing or invalid commit hash")
        val requestedRound = parseOptionalRound(envelope.payload)
            ?: return EngineResult.Rejected("Invalid round value")
        val currentRound = session.commitRound
        val roundSeq = if (requestedRound >= 0L) {
            requestedRound
        } else {
            currentRound?.roundSeq ?: 0L
        }

        val validator = validators[session.game]
        val nextRound = if (currentRound == null) {
            if (validator != null && !validator.canStartCommitRound(session, roundSeq)) {
                return EngineResult.Rejected(
                    "Game state not ready for commit round $roundSeq",
                    transient = roundSeq <= MAX_REORDER_WINDOW
                )
            }
            if (validator == null && roundSeq != 0L) {
                return EngineResult.Rejected("First commit-reveal round must be 0")
            }
            CommitRevealRound(roundSeq = roundSeq, commitments = mapOf(sender to hash))
        } else if (currentRound.roundSeq == roundSeq) {
            if (currentRound.commitments.containsKey(sender)) {
                return EngineResult.Rejected("Duplicate commitment for round")
            }
            if (currentRound.reveals.isNotEmpty()) {
                return EngineResult.Rejected("Round already in reveal phase")
            }
            currentRound.copy(commitments = currentRound.commitments + (sender to hash))
        } else {
            val previousComplete =
                currentRound.commitments.size == session.players.size &&
                    currentRound.reveals.size == session.players.size
            if (currentRound.roundSeq == Long.MAX_VALUE || roundSeq < currentRound.roundSeq) {
                return EngineResult.Rejected("Invalid commit-reveal round sequence")
            }
            val withinWindow = roundSeq in (currentRound.roundSeq + 1L)..(currentRound.roundSeq + MAX_REORDER_WINDOW)
            if (!previousComplete || roundSeq != currentRound.roundSeq + 1L) {
                return EngineResult.Rejected(
                    "Previous commit-reveal round not finished or invalid round sequence",
                    transient = withinWindow
                )
            }
            if (validator != null && !validator.canStartCommitRound(session, roundSeq)) {
                return EngineResult.Rejected(
                    "Previous round move has not been applied yet",
                    transient = true
                )
            }
            CommitRevealRound(roundSeq = roundSeq, commitments = mapOf(sender to hash))
        }

        return session.copy(
            lastSeqByPlayer = updatedSeqs,
            commitRound = nextRound,
            updatedAtSec = nowSec
        )
    }

    private fun applyReveal(
        session: GameSession,
        sender: String,
        envelope: GameEnvelope,
        updatedSeqs: Map<String, Long>,
        nowSec: Long
    ): Any {
        if (session.status != GameSessionStatus.ACTIVE) {
            return EngineResult.Rejected("Reveal only allowed in active session")
        }
        if (sender !in session.players) {
            return EngineResult.Rejected("Sender is not a player in this session")
        }
        val nonce = envelope.payload["nonce"]?.takeIf { HEX64_LOWER.matches(it) }
            ?: return EngineResult.Rejected("Missing or invalid reveal nonce")
        val round = session.commitRound
            ?: return EngineResult.Rejected("No active commit-reveal round")
        val requestedRound = parseOptionalRound(envelope.payload)
            ?: return EngineResult.Rejected("Invalid round value")
        if (requestedRound >= 0L && requestedRound != round.roundSeq) {
            val ahead = requestedRound in (round.roundSeq + 1L)..(round.roundSeq + MAX_REORDER_WINDOW)
            return EngineResult.Rejected("Reveal round mismatch", transient = ahead)
        }
        val expectedCommitment = round.commitments[sender]
            ?: return EngineResult.Rejected("No commitment found for player")
        if (round.commitments.size != session.players.size) {
            return EngineResult.Rejected("Waiting for all players to commit", transient = true)
        }
        if (round.reveals.containsKey(sender)) {
            return EngineResult.Rejected("Duplicate reveal for round")
        }
        if (!CommitRevealRng.verifyReveal(expectedCommitment, nonce, session.sessionId, round.roundSeq, sender)) {
            return EngineResult.Rejected("Reveal does not match commitment")
        }
        return session.copy(
            lastSeqByPlayer = updatedSeqs,
            commitRound = round.copy(reveals = round.reveals + (sender to nonce)),
            updatedAtSec = nowSec
        )
    }

    private fun applyMove(
        session: GameSession,
        sender: String,
        envelope: GameEnvelope,
        updatedSeqs: Map<String, Long>,
        nowSec: Long
    ): Any {
        if (session.status != GameSessionStatus.ACTIVE) {
            return EngineResult.Rejected("Move only allowed in active session")
        }
        if (sender !in session.players) {
            return EngineResult.Rejected("Sender is not a player in this session")
        }
        val validator = validators[session.game]
            ?: return EngineResult.Rejected("Game engine not registered")
        return when (val res = validator.validateMove(session, sender, envelope)) {
            is MoveValidationResult.Rejected -> EngineResult.Rejected(res.reason, transient = res.retryable)
            is MoveValidationResult.Accepted -> {
                val nextState = res.nextStateJson
                if (nextState != null && nextState.length > GameSessionStore.MAX_STATE_JSON_CHARS) {
                    return EngineResult.Rejected("State exceeds max size")
                }
                val nextTurn = res.nextTurnIndex?.coerceIn(0, (session.players.size - 1).coerceAtLeast(0))
                    ?: ((session.turnIndex + 1) % session.players.size)
                session.copy(
                    lastSeqByPlayer = updatedSeqs,
                    turnIndex = nextTurn,
                    status = if (res.completed) GameSessionStatus.COMPLETED else session.status,
                    stateJson = nextState ?: session.stateJson,
                    updatedAtSec = nowSec
                )
            }
        }
    }

    private fun applyResign(
        session: GameSession,
        sender: String,
        updatedSeqs: Map<String, Long>,
        nowSec: Long
    ): Any {
        if (sender !in session.players) {
            return EngineResult.Rejected("Sender is not a player in this session")
        }
        if (session.status == GameSessionStatus.LOBBY) {
            return if (sender == session.hostPubkey) {
                session.copy(
                    status = GameSessionStatus.ABANDONED,
                    lastSeqByPlayer = updatedSeqs,
                    updatedAtSec = nowSec
                )
            } else {
                session.copy(
                    players = session.players.filter { it != sender },
                    lastSeqByPlayer = updatedSeqs,
                    updatedAtSec = nowSec
                )
            }
        }
        val remaining = session.players.filter { it != sender }
        if (remaining.size < session.game.minPlayers) {
            return session.copy(
                status = GameSessionStatus.COMPLETED,
                lastSeqByPlayer = updatedSeqs,
                updatedAtSec = nowSec
            )
        }
        val nextHost = if (sender == session.hostPubkey) remaining.first() else session.hostPubkey
        val reconciled = validators[session.game]?.onPlayerResigned(
            session = session,
            resignedPubkey = sender,
            remainingPlayers = remaining,
            nextHostPubkey = nextHost
        )
        val nextStateJson = reconciled?.nextStateJson ?: session.stateJson
        if (nextStateJson != null && nextStateJson.length > GameSessionStore.MAX_STATE_JSON_CHARS) {
            return EngineResult.Rejected("State exceeds max size")
        }
        val oldActive = session.players.getOrNull(session.turnIndex)
        val defaultTurnIndex = if (oldActive != null && oldActive != sender) {
            remaining.indexOf(oldActive).coerceAtLeast(0)
        } else {
            session.turnIndex % remaining.size
        }
        val nextTurn = reconciled?.nextTurnIndex?.coerceIn(0, remaining.size - 1) ?: defaultTurnIndex
        val nextRound = if (reconciled?.overrideCommitRound == true) {
            reconciled.nextCommitRound
        } else {
            session.commitRound?.let { round ->
                if (sender in round.commitments || oldActive == sender) {
                    CommitRevealRound(roundSeq = round.roundSeq, commitments = emptyMap(), reveals = emptyMap())
                } else {
                    round
                }
            }
        }
        return session.copy(
            hostPubkey = nextHost,
            players = remaining,
            turnIndex = nextTurn,
            status = if (reconciled?.completed == true) GameSessionStatus.COMPLETED else session.status,
            commitRound = nextRound,
            stateJson = nextStateJson,
            lastSeqByPlayer = updatedSeqs,
            updatedAtSec = nowSec
        )
    }

    fun removeBleRoom(ownerPubkeyHex: String, sessionId: String): Boolean = synchronized(lock) {
        val normOwner = normalizeHex64(ownerPubkeyHex) ?: return@synchronized false
        val normSid = sessionId.trim().lowercase()
        clearReorderForSessionLocked(normOwner, normSid)
        val removed = bleSessionsByOwner[normOwner]?.remove(normSid) != null
        if (removed && normOwner == activeOwnerPubkey) {
            publishSessionsLocked()
        }
        removed
    }

    fun bleSessionIds(): Set<String> = synchronized(lock) {
        val out = HashSet<String>()
        bleSessionsByOwner.values.forEach { out.addAll(it.keys) }
        out
    }

    fun clearAllBleRooms() = synchronized(lock) {
        for ((owner, map) in bleSessionsByOwner) {
            for (sid in map.keys) {
                clearReorderForSessionLocked(owner, sid)
            }
        }
        bleSessionsByOwner.clear()
        publishSessionsLocked()
    }

    fun clearOtherOwners(preserveOwnerPubkey: String) = synchronized(lock) {
        val keep = normalizeHex64(preserveOwnerPubkey)
        if (keep == null) {
            bleSessionsByOwner.clear()
            persistentSessionsByOwner.clear()
            reorderBufferByOwner.clear()
            activeOwnerPubkey = null
            store?.wipeAll()
            _sessions.value = emptyList()
            return@synchronized
        }
        bleSessionsByOwner.keys.retainAll(setOf(keep))
        persistentSessionsByOwner.keys.retainAll(setOf(keep))
        reorderBufferByOwner.keys.retainAll(setOf(keep))
        store?.clearOtherOwners(keep)
        if (activeOwnerPubkey != keep) {
            activeOwnerPubkey = keep
        }
        publishSessionsLocked()
    }

    fun wipe(): Boolean = synchronized(lock) {
        bleSessionsByOwner.clear()
        persistentSessionsByOwner.clear()
        reorderBufferByOwner.clear()
        activeOwnerPubkey = null
        _sessions.value = emptyList()
        store?.wipeAll() ?: true
    }

    private fun ensurePersistentLoadedLocked(
        owner: String,
        expectedWipeGeneration: Long,
        shouldContinue: () -> Boolean
    ) {
        if (persistentSessionsByOwner.containsKey(owner)) return
        loadPersistentLocked(owner, expectedWipeGeneration, shouldContinue)
    }

    private fun loadPersistentLocked(
        owner: String,
        expectedWipeGeneration: Long,
        shouldContinue: () -> Boolean
    ) {
        val map = LinkedHashMap<String, GameSession>()
        store?.listForOwner(owner, expectedWipeGeneration, shouldContinue)?.forEach { s ->
            map[s.sessionId] = s
        }
        if (shouldContinue()) {
            persistentSessionsByOwner[owner] = map
        }
    }

    private fun pruneExpiredBleLocked(owner: String, nowSec: Long) {
        val map = bleSessionsByOwner[owner] ?: return
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            val (sid, session) = iter.next()
            if (nowSec - session.updatedAtSec >= BLE_ROOM_TTL_SEC) {
                iter.remove()
                clearReorderForSessionLocked(owner, sid)
            }
        }
    }

    private fun evictionTier(session: GameSession, owner: String): Int = when {
        session.status == GameSessionStatus.ACTIVE -> 0
        session.status == GameSessionStatus.LOBBY && session.hostPubkey == owner -> 1
        session.status == GameSessionStatus.LOBBY -> 2
        else -> 3
    }

    private fun enforceCapLocked(
        owner: String,
        map: LinkedHashMap<String, GameSession>,
        cap: Int,
        keepId: String
    ) {
        while (map.size > cap) {
            val victim = map.values
                .filter { it.sessionId != keepId }
                .minWithOrNull(
                    compareByDescending<GameSession> { evictionTier(it, owner) }
                        .thenBy { it.updatedAtSec }
                        .thenBy { it.sessionId }
                ) ?: break
            map.remove(victim.sessionId)
            clearReorderForSessionLocked(owner, victim.sessionId)
        }
    }

    private fun collectSortedLocked(owner: String): List<GameSession> {
        val combined = ArrayList<GameSession>()
        bleSessionsByOwner[owner]?.values?.let(combined::addAll)
        persistentSessionsByOwner[owner]?.values?.let(combined::addAll)
        return combined.sortedWith(
            compareBy<GameSession> { evictionTier(it, owner) }
                .thenByDescending { it.updatedAtSec }
                .thenByDescending { it.sessionId }
        )
    }

    private fun publishSessionsLocked() {
        val owner = activeOwnerPubkey
        _sessions.value = if (owner == null) emptyList() else collectSortedLocked(owner)
    }

    private fun parseOptionalRound(payload: Map<String, String>): Long? {
        val raw = payload["round"] ?: return -1L
        if (raw != "0" && (raw.startsWith("0") || !raw.all { it in '0'..'9' })) return null
        return raw.toLongOrNull()?.takeIf { it >= 0L }
    }

    private fun normalizeHex64(raw: String?): String? {
        val norm = raw?.trim()?.lowercase() ?: return null
        return if (HEX64_LOWER.matches(norm)) norm else null
    }

    private fun normalizeOptionalHex64(raw: String?): String? {
        if (raw == null) return null
        return normalizeHex64(raw)
    }

    private fun validateChannelId(transport: GameTransport, raw: String?): String? =
        if (transport == GameTransport.NEARBY_BLE) {
            if (raw == null) "" else null
        } else {
            normalizeHex64(raw)
        }

    private fun parseStrictPositiveInt(raw: String, max: Int): Int? {
        if (raw.isEmpty() || raw.startsWith("0") || !raw.all { it in '0'..'9' }) return null
        return raw.toIntOrNull()?.takeIf { it in 1..max }
    }

    private fun canonicalizePlayers(hostPubkey: String, players: List<String>): List<String> {
        val others = players.asSequence()
            .filter { it != hostPubkey }
            .distinct()
            .sorted()
            .toList()
        return listOf(hostPubkey) + others
    }

    companion object {
        const val MAX_SESSIONS_PER_OWNER = GameSessionStore.MAX_SESSIONS_PER_OWNER
        const val MAX_BLE_ROOMS_PER_OWNER = 8
        const val MAX_REMOTE_BLE_LOBBIES_PER_SENDER = 2
        const val BLE_ROOM_TTL_SEC = 900L
        const val MAX_SEQ_JUMP = 64L
        const val MAX_REORDER_WINDOW = 4L
        const val MAX_REORDER_BUFFER_PER_SESSION = 32
        const val REORDER_TTL_SEC = 120L

        private val REORDER_ACTIVE_OPS = setOf(GameOp.COMMIT, GameOp.REVEAL, GameOp.MOVE)
        private val START_REQUIRED_KEYS = setOf("pc", "rh")
        private val HEX64_LOWER = Regex("^[0-9a-f]{64}$")
        private val ROSTER_HASH_16 = Regex("^[0-9a-f]{16}$")
        private val SID32 = GameWireCodec.SESSION_ID_REGEX

        fun computeRosterHash(players: List<String>): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update("kyrn-play-roster-v1|".toByteArray(Charsets.UTF_8))
            md.update(players.joinToString(",").toByteArray(Charsets.UTF_8))
            val digest = md.digest()
            val hex = "0123456789abcdef"
            val out = CharArray(16)
            for (i in 0 until 8) {
                val b = digest[i].toInt() and 0xFF
                out[i * 2] = hex[b ushr 4]
                out[i * 2 + 1] = hex[b and 0x0F]
            }
            return String(out)
        }

        fun buildStartPayload(players: List<String>): Map<String, String> = mapOf(
            "pc" to players.size.toString(),
            "rh" to computeRosterHash(players)
        )
    }
}
