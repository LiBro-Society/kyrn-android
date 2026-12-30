package app.kyrn.feed

import android.content.Context
import app.kyrn.board.BoardLimits
import app.kyrn.link.sync.EnqueueOutcome
import app.kyrn.link.sync.EnvelopeQueue
import app.kyrn.link.sync.LinkEnvelope
import app.kyrn.link.sync.StoredEnvelope
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.VerifiedEventGate
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

class NearbyFeedService(
    private val enqueueEnvelope: (StoredEnvelope) -> Boolean,
    private val onAcceptedEvent: (NostrEvent) -> Boolean,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val eventVerifier: (NostrEvent) -> Boolean = FeedNetwork::isVerifiedEvent
) {
    private val lock = Any()
    private var verifiedFilter = VerifiedEventGate(
        capacity = MAX_TRACKED_IDS,
        verify = eventVerifier
    )
    private val seenValidIds = LinkedHashSet<String>()
    private val verifyTimesByAuthor = LinkedHashMap<String, MutableList<Long>>(16, 0.75f, true)
    private val ownBroadcastIds = LinkedHashSet<String>()

    fun broadcastEvent(event: NostrEvent): Boolean {
        val nowMs = clock()
        val nowSec = (nowMs / 1_000L).coerceAtLeast(0L)
        if (event.kind != NostrKind.TEXT_NOTE) return false
        val trimmed = event.content.trim()
        if (trimmed.isEmpty() || trimmed.toByteArray(Charsets.UTF_8).size > MAX_CONTENT_BYTES) return false
        if (FeedKeys.isSecretKeyInput(trimmed, event.pubkey)) return false
        if (!PostFilter.isReadable(event.content)) return false

        val json = event.toJsonString()
        val payload = json.toByteArray(Charsets.UTF_8)
        val parsed = parseStructurallyValidNote(payload, nowSec) ?: return false
        if (!eventVerifier(parsed)) return false

        val eventTs = minOf(parsed.createdAt.toLong().coerceAtLeast(0L), nowSec)
        val env = LinkEnvelope.fromNearbyEventJson(
            json = json,
            authorPubkeyHex = parsed.pubkey,
            createdAtSec = eventTs,
            isBoardPost = false,
            isDeletion = false
        )
        val ok = enqueueEnvelope(env)
        if (ok) {
            synchronized(lock) {
                ownBroadcastIds.add(parsed.id)
                while (ownBroadcastIds.size > MAX_RECENT_OWN_EVENTS) {
                    ownBroadcastIds.remove(ownBroadcastIds.first())
                }
            }
        }
        return ok
    }

    fun onEnvelopeEvent(event: NostrEvent): Boolean {
        val nowMs = clock()
        val nowSec = nowMs / 1_000L
        val raw = event.toJsonString().toByteArray(Charsets.UTF_8)
        val parsed = parseStructurallyValidNote(raw, nowSec) ?: return false
        if (FeedKeys.isSecretKeyInput(parsed.content, parsed.pubkey)) return false

        synchronized(lock) {
            if (parsed.id in seenValidIds) return true
            if (parsed.id in ownBroadcastIds) return true
            if (!allowVerifyAttemptLocked(parsed.pubkey, nowMs)) return false
        }

        val admitted = synchronized(lock) {
            if (parsed.id in seenValidIds) return true
            val ok = verifiedFilter.admit(parsed)
            if (ok) {
                seenValidIds.add(parsed.id)
                while (seenValidIds.size > MAX_TRACKED_IDS) {
                    seenValidIds.remove(seenValidIds.first())
                }
            }
            ok
        }
        if (!admitted) return false

        onAcceptedEvent(parsed)
        return true
    }

    fun forgetOwnBroadcast(eventId: String) {
        val normId = eventId.trim().lowercase()
        if (normId.isEmpty()) return
        synchronized(lock) {
            ownBroadcastIds.remove(normId)
        }
    }

    fun wipe() {
        synchronized(lock) {
            verifiedFilter = VerifiedEventGate(
                capacity = MAX_TRACKED_IDS,
                verify = eventVerifier
            )
            seenValidIds.clear()
            verifyTimesByAuthor.clear()
            ownBroadcastIds.clear()
        }
    }

    internal fun trackedRateLimitPeerCountForTest(): Int = synchronized(lock) { verifyTimesByAuthor.size }

    private fun allowVerifyAttemptLocked(authorKey: String, nowMs: Long): Boolean {
        val cutoff = nowMs - RATE_WINDOW_MS
        val times = verifyTimesByAuthor.getOrPut(authorKey) { ArrayList() }
        times.removeAll { it < cutoff }
        if (times.size >= MAX_VERIFY_PER_MIN_PER_AUTHOR) return false
        times.add(nowMs)
        if (verifyTimesByAuthor.size > MAX_TRACKED_AUTHORS) {
            verifyTimesByAuthor.entries.removeAll { (_, list) ->
                list.removeAll { it < cutoff }
                list.isEmpty()
            }
            val iter = verifyTimesByAuthor.entries.iterator()
            while (verifyTimesByAuthor.size > MAX_TRACKED_AUTHORS && iter.hasNext()) {
                iter.next()
                iter.remove()
            }
        }
        return true
    }

    companion object {
        const val MAX_PAYLOAD_BYTES: Int = 4 * 1024
        const val MAX_CONTENT_BYTES: Int = BoardLimits.MAX_CONTENT_BYTES
        const val MAX_TAGS: Int = 32
        const val MAX_E_TAGS: Int = 4
        const val MAX_P_TAGS: Int = 16
        const val FUTURE_SLACK_SECONDS: Long = 300L
        const val MAX_EVENT_AGE_SECONDS: Long = BoardLimits.MAX_LIFETIME_MS / 1_000L
        const val MAX_VERIFY_PER_MIN_PER_AUTHOR: Int = 10
        const val MAX_RECENT_OWN_EVENTS: Int = 32

        private const val RATE_WINDOW_MS: Long = 60_000L
        private const val MAX_TRACKED_IDS: Int = 1_024
        private const val MAX_TRACKED_AUTHORS: Int = 256

        private val HEX64 = Regex("^[0-9a-f]{64}$")
        private val HEX128 = Regex("^[0-9a-f]{128}$")
        private val ALLOWED_E_MARKERS = setOf("", "root", "reply", "mention")

        internal data class ValidatedReplyTags(
            val replyToId: String?,
            val rootId: String?,
            val replyToPubkey: String?
        )

        @Volatile
        private var shared: NearbyFeedService? = null

        fun setShared(service: NearbyFeedService?) {
            shared = service
        }

        fun tryGetShared(): NearbyFeedService? = shared

        fun attach(context: Context, queue: EnvelopeQueue): NearbyFeedService {
            val app = context.applicationContext
            return synchronized(this) {
                shared ?: NearbyFeedService(
                    enqueueEnvelope = { env -> queue.enqueueLocalResult(env) != EnqueueOutcome.REJECTED },
                    onAcceptedEvent = { ev -> FeedNetwork.ingestNearbyPost(app, ev) }
                ).also { shared = it }
            }
        }

        internal fun validateTagsAndExtractReply(ev: NostrEvent): ValidatedReplyTags? {
            @Suppress("USELESS_ELVIS")
            val tags = ev.tags ?: return null
            if (tags.size > MAX_TAGS) return null
            var eCount = 0
            var pCount = 0
            var rootMarkerCount = 0
            var replyMarkerCount = 0
            for (tag in tags) {
                @Suppress("SENSELESS_COMPARISON")
                if (tag == null) return null
                for (entry in tag) {
                    @Suppress("SENSELESS_COMPARISON")
                    if (entry == null) return null
                }
                val key = tag.firstOrNull() ?: return null
                when (key) {
                    "e" -> {
                        eCount += 1
                        if (eCount > MAX_E_TAGS) return null
                        if (tag.size < 2) return null
                        val targetId = tag[1]
                        if (!HEX64.matches(targetId)) return null
                        if (targetId == ev.id) return null
                        if (tag.size >= 4) {
                            val marker = tag[3]
                            if (marker !in ALLOWED_E_MARKERS) return null
                            if (marker == "root") {
                                rootMarkerCount += 1
                                if (rootMarkerCount > 1) return null
                            } else if (marker == "reply") {
                                replyMarkerCount += 1
                                if (replyMarkerCount > 1) return null
                            }
                        }
                    }
                    "p" -> {
                        pCount += 1
                        if (pCount > MAX_P_TAGS) return null
                        if (tag.size < 2) return null
                        if (!HEX64.matches(tag[1])) return null
                    }
                }
            }
            if (eCount == 0) {
                return ValidatedReplyTags(replyToId = null, rootId = null, replyToPubkey = null)
            }
            val (replyToId, rootId, replyToPub) = FeedNetwork.parseTags(ev)
            if (replyToId == null || !HEX64.matches(replyToId) || replyToId == ev.id) return null
            if (rootId == null || !HEX64.matches(rootId) || rootId == ev.id) return null
            val cleanReplyToPub = replyToPub?.takeIf { HEX64.matches(it) }
            return ValidatedReplyTags(
                replyToId = replyToId,
                rootId = rootId,
                replyToPubkey = cleanReplyToPub
            )
        }

        internal fun parseStructurallyValidNote(
            rawPayload: ByteArray,
            nowSec: Long
        ): NostrEvent? {
            if (rawPayload.isEmpty() || rawPayload.size > MAX_PAYLOAD_BYTES) return null
            val text = decodeStrictUtf8(rawPayload) ?: return null
            val trimmedJson = text.trim()
            if (!trimmedJson.startsWith("{") || !trimmedJson.endsWith("}")) return null
            val ev = NostrEvent.fromJsonString(trimmedJson) ?: return null

            @Suppress("USELESS_ELVIS")
            val id = ev.id ?: return null
            @Suppress("USELESS_ELVIS")
            val pubkey = ev.pubkey ?: return null
            @Suppress("USELESS_ELVIS")
            val content = ev.content ?: return null
            val sig = ev.sig ?: return null

            if (!HEX64.matches(id)) return null
            if (!HEX64.matches(pubkey)) return null
            if (!HEX128.matches(sig)) return null
            if (ev.kind != NostrKind.TEXT_NOTE) return null
            if (validateTagsAndExtractReply(ev) == null) return null

            val trimmedContent = content.trim()
            if (trimmedContent.isEmpty()) return null
            if (trimmedContent.toByteArray(Charsets.UTF_8).size > MAX_CONTENT_BYTES) return null
            if (!PostFilter.isReadable(content)) return null
            if (ev.createdAt <= 0) return null
            if (ev.createdAt.toLong() > nowSec + FUTURE_SLACK_SECONDS) return null
            if (ev.createdAt.toLong() < nowSec - MAX_EVENT_AGE_SECONDS) return null
            return ev
        }

        private fun decodeStrictUtf8(bytes: ByteArray): String? = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Exception) {
            null
        }
    }
}
