package app.kyrn.board

import android.content.Context
import app.kyrn.nostr.AccountEventSigner
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.PostFilter
import app.kyrn.link.sync.EnvelopeQueue
import app.kyrn.link.sync.LinkEnvelope
import app.kyrn.link.sync.StoredEnvelope
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.VerifiedEventGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class BoardService(
    val store: BoardStore,
    private val enqueueEnvelope: (StoredEnvelope) -> Boolean,
    private val signEvent: (kind: Int, content: String, tags: List<List<String>>, createdAtSec: Int) -> NostrEvent? = { _, _, _, _ -> null },
    private val ownPubkeyHexProvider: () -> String? = { FeedAccount.state.value.publicKeyHex },
    private val nicknameProvider: () -> String = { "" },
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val eventVerifier: (NostrEvent) -> Boolean = { it.isValidSignature() }
) {
    private val lock = Any()
    private val spamGuard = app.kyrn.services.SimpleSpamGuard()
    private val seenEventIds = LinkedHashSet<String>()
    private var periodicJob: Job? = null

    val items: StateFlow<List<BoardItem>> get() = store.items

    fun start() {
        store.refresh(clock())
        synchronized(lock) {
            if (periodicJob?.isActive == true) return
            periodicJob = scope.launch {
                while (isActive) {
                    delay(SWEEP_INTERVAL_MS)
                    runCatching { store.sweep(clock()) }
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            periodicJob?.cancel()
            periodicJob = null
        }
    }

    fun wipeAll() {
        synchronized(lock) {
            seenEventIds.clear()
        }
        spamGuard.reset()
        store.wipeAll()
    }

    fun onEnvelopeEvent(event: NostrEvent): Boolean {
        val nowMs = clock()
        val nowSec = nowMs / 1_000L
        if (event.createdAt <= 0 || event.createdAt.toLong() > nowSec + FUTURE_SKEW_SEC) return false
        val normId = event.id.trim().lowercase()
        val normPub = event.pubkey.trim().lowercase()
        if (!HEX64.matches(normId) || !HEX64.matches(normPub)) return false
        if (FeedKeys.isSecretKeyInput(event.content, ownPubkeyHexProvider())) return false

        val isBoardNote = event.kind == NostrKind.TEXT_NOTE && hasBoardTag(event)
        val isDeletion = event.kind == NostrKind.DELETION
        if (!isBoardNote && !isDeletion) return false

        val ownPub = ownPubkeyHexProvider()?.trim()?.lowercase()
        var trimmedContent: String? = null
        if (isBoardNote) {
            val trimmed = event.content.trim()
            if (trimmed.isEmpty() || trimmed.toByteArray(Charsets.UTF_8).size > BoardLimits.MAX_CONTENT_BYTES) {
                return false
            }
            if (!PostFilter.isReadable(event.content)) return false
            trimmedContent = trimmed
        }

        val alreadySeen = synchronized(lock) { normId in seenEventIds }
        if (alreadySeen) return false

        if (!eventVerifier(event)) return false

        if (isBoardNote && ownPub != normPub && !spamGuard.allow(normPub, trimmedContent!!)) {
            return false
        }

        val admitted = synchronized(lock) {
            if (normId in seenEventIds) return@synchronized false
            seenEventIds.add(normId)
            while (seenEventIds.size > MAX_TRACKED_IDS) {
                seenEventIds.remove(seenEventIds.first())
            }
            true
        }
        if (!admitted) return false

        val rawBytes = event.toJsonString().toByteArray(Charsets.UTF_8)
        return when (event.kind) {
            NostrKind.TEXT_NOTE -> {
                val res = store.ingestNostrBoardPost(
                    eventIdHex = normId,
                    authorPubkeyHex = normPub,
                    nickname = nicknameProvider().takeIf { ownPub == normPub }.orEmpty().ifBlank { normPub.take(8) },
                    text = event.content.trim(),
                    createdAtMs = event.createdAt.toLong() * 1_000L,
                    isOwn = ownPub != null && ownPub == normPub,
                    nowMs = nowMs,
                    envelopeBytes = rawBytes
                )
                res == IngestResult.ACCEPTED
            }
            NostrKind.DELETION -> {
                val targets = event.tags
                    .filter { it.size >= 2 && it[0] == "e" && HEX64.matches(it[1].trim().lowercase()) }
                    .map { it[1].trim().lowercase() }
                    .distinct()
                if (targets.isEmpty()) return false
                var anyAccepted = false
                for (targetId in targets) {
                    val res = store.ingestNostrDeletion(
                        targetEventIdHex = targetId,
                        authorPubkeyHex = normPub,
                        deletedAtMs = event.createdAt.toLong() * 1_000L,
                        nowMs = nowMs,
                        envelopeBytes = rawBytes
                    )
                    if (res == IngestResult.ACCEPTED || res == IngestResult.DUPLICATE) {
                        anyAccepted = true
                    }
                }
                anyAccepted
            }
            else -> false
        }
    }

    fun post(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.toByteArray(Charsets.UTF_8).size > BoardLimits.MAX_CONTENT_BYTES) {
            return false
        }
        val ownPub = ownPubkeyHexProvider()?.trim()?.lowercase()
        if (FeedKeys.isSecretKeyInput(trimmed, ownPub)) return false
        if (!PostFilter.isReadable(trimmed)) return false

        val nowMs = clock()
        val nowSec = (nowMs / 1_000L).coerceAtLeast(1L)
        val signed = signEvent(
            NostrKind.TEXT_NOTE,
            trimmed,
            listOf(listOf("t", LinkEnvelope.BOARD_TAG_VALUE)),
            nowSec.toInt()
        ) ?: return false
        if (!eventVerifier(signed)) return false

        val json = signed.toJsonString()
        val rawBytes = json.toByteArray(Charsets.UTF_8)
        if (rawBytes.size > LinkEnvelope.MAX_BODY_BYTES) return false

        val result = store.ingestNostrBoardPost(
            eventIdHex = signed.id,
            authorPubkeyHex = signed.pubkey,
            nickname = nicknameProvider().ifBlank { signed.pubkey.take(8) },
            text = trimmed,
            createdAtMs = signed.createdAt.toLong() * 1_000L,
            isOwn = true,
            nowMs = nowMs,
            envelopeBytes = rawBytes
        )
        if (result != IngestResult.ACCEPTED) return false

        synchronized(lock) {
            seenEventIds.add(signed.id.lowercase())
            while (seenEventIds.size > MAX_TRACKED_IDS) {
                seenEventIds.remove(seenEventIds.first())
            }
        }
        val env = LinkEnvelope.fromNearbyEventJson(
            json = json,
            authorPubkeyHex = signed.pubkey,
            createdAtSec = nowSec,
            isBoardPost = true,
            isDeletion = false
        )
        enqueueEnvelope(env)
        return true
    }

    fun deletePost(itemId: String): Boolean {
        val nowMs = clock()
        val nowSec = (nowMs / 1_000L).coerceAtLeast(1L)
        val target = store.ownPost(itemId) ?: return false
        val postIdHex = BoardStore.hex(target.first)
        val deletedLocally = store.deleteOwnPostLocally(itemId, nowMs)
        if (!deletedLocally) return false

        if (postIdHex.length == 64) {
            val signed = signEvent(
                NostrKind.DELETION,
                "",
                listOf(listOf("e", postIdHex), listOf("t", LinkEnvelope.BOARD_TAG_VALUE)),
                nowSec.toInt()
            )
            if (signed != null && eventVerifier(signed)) {
                val json = signed.toJsonString()
                if (json.toByteArray(Charsets.UTF_8).size <= LinkEnvelope.MAX_BODY_BYTES) {
                    val env = LinkEnvelope.fromNearbyEventJson(
                        json = json,
                        authorPubkeyHex = signed.pubkey,
                        createdAtSec = nowSec,
                        isBoardPost = false,
                        isDeletion = true
                    )
                    enqueueEnvelope(env)
                }
            }
        }
        return true
    }

    companion object {
        const val SWEEP_INTERVAL_MS = 60_000L
        const val FUTURE_SKEW_SEC = 3_600L
        private const val MAX_TRACKED_IDS = 1_024
        private val HEX64 = Regex("^[0-9a-f]{64}$")

        @Volatile
        private var shared: BoardService? = null

        fun setShared(service: BoardService?) {
            shared = service
        }

        fun tryGetShared(): BoardService? = shared

        fun hasBoardTag(event: NostrEvent): Boolean =
            event.tags.any { it.size >= 2 && it[0] == "t" && it[1] == LinkEnvelope.BOARD_TAG_VALUE }

        fun attach(
            context: Context,
            queue: EnvelopeQueue,
            nicknameProvider: () -> String = { "" }
        ): BoardService {
            val app = context.applicationContext
            return synchronized(this) {
                shared ?: BoardService(
                    store = BoardStore.open(app),
                    enqueueEnvelope = { env -> queue.enqueueLocal(env) },
                    signEvent = { kind, content, tags, createdAtSec ->
                        AccountEventSigner.create(app)?.use { signer ->
                            signer.sign(
                                NostrEvent(
                                    pubkey = signer.pubkeyHex,
                                    createdAt = createdAtSec,
                                    kind = kind,
                                    tags = tags,
                                    content = content
                                )
                            )
                        }
                    },
                    ownPubkeyHexProvider = { FeedAccount.state.value.publicKeyHex },
                    nicknameProvider = nicknameProvider
                ).also { shared = it }
            }
        }

        fun deleteMatchingOwnPosts(context: Context, predicate: (BoardItem) -> Boolean): Int {
            shared?.let { return deleteThroughLive(it, predicate) }
            val app = context.applicationContext
            return synchronized(this) {
                shared?.let { return@synchronized deleteThroughLive(it, predicate) }
                if (!app.getDatabasePath("board.db").exists()) return@synchronized 0
                val store = BoardStore.open(app)
                try {
                    val now = System.currentTimeMillis()
                    var removed = 0
                    store.currentItems(now)
                        .filter { it.isOwn && predicate(it) }
                        .forEach { if (store.deleteOwnPostLocally(it.id, now)) removed++ }
                    removed
                } finally {
                    runCatching { store.close() }
                }
            }
        }

        private fun deleteThroughLive(live: BoardService, predicate: (BoardItem) -> Boolean): Int {
            var removed = 0
            live.items.value
                .filter { it.isOwn && predicate(it) }
                .forEach { if (runCatching { live.deletePost(it.id) }.getOrDefault(false)) removed++ }
            return removed
        }

        fun wipeForPanic(context: Context) {
            val existing = shared
            if (existing != null) {
                existing.wipeAll()
            } else {
                try {
                    context.applicationContext.deleteDatabase("board.db")
                } catch (_: Exception) {
                }
            }
        }
    }
}
