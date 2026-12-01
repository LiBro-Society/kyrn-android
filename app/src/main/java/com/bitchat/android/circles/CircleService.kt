package com.bitchat.android.circles

import android.content.Context
import android.util.Log
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.feed.ProfileData
import com.bitchat.android.gateway.GatewayService
import com.bitchat.android.nostr.GeohashAliasRegistry
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrIdentity
import com.bitchat.android.nostr.NostrIdentityBridge
import com.bitchat.android.nostr.NostrProtocol
import com.bitchat.android.nostr.NostrRelayManager
import com.bitchat.android.protocol.NostrCarrierPacket
import com.bitchat.android.services.AppStateStore
import com.bitchat.android.shell.ChatPaymentStore
import com.bitchat.android.shell.InboxPrefs
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Private E2E Circles service managing fixed-member NIP-17 groups (3..15 participants).
 * Reuses the existing Nostr outbox + nearby gateway pipeline for offline delivery and never
 * publishes kind-1 public notes or touches board/0xB8 public mesh broadcasts.
 */
object CircleService {
    private const val TAG = "CircleService"

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "Unhandled error in CircleService: ${e.message}")
        }
    )

    private val attached = AtomicBoolean(false)
    private val stateLock = Any()

    private val _circles = MutableStateFlow<List<Circle>>(emptyList())
    /** Accepted active Circles for the current owner, newest activity first. */
    val circles: StateFlow<List<Circle>> = _circles.asStateFlow()

    private val _invites = MutableStateFlow<List<Circle>>(emptyList())
    /** Unaccepted stranger Circle invites for the current owner. */
    val invites: StateFlow<List<Circle>> = _invites.asStateFlow()

    private val _messagesByCircle = MutableStateFlow<Map<String, List<CircleMessage>>>(emptyMap())
    /** Stored decrypted messages keyed by `circleId` (newest first per Circle). */
    val messagesByCircle: StateFlow<Map<String, List<CircleMessage>>> = _messagesByCircle.asStateFlow()

    private val _totalUnreadCount = MutableStateFlow(0)
    /** Total unread count across accepted, unmuted Circles (stranger invites remain quiet). */
    val totalUnreadCount: StateFlow<Int> = _totalUnreadCount.asStateFlow()

    @Volatile
    private var activeViewingCircleId: String? = null

    @Volatile
    private var appContext: Context? = null

    internal var databaseProviderForTests: ((Context) -> CircleDatabase)? = null
    internal var identityProviderForTests: ((Context) -> NostrIdentity?)? = null
    internal var giftWrapDispatcherForTests: ((Context, String, NostrEvent) -> Unit)? = null

    private fun db(context: Context): CircleDatabase =
        databaseProviderForTests?.invoke(context.applicationContext)
            ?: CircleDatabase.getInstance(context.applicationContext)

    private fun currentOwnerPubkey(): String? =
        FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()?.takeIf { CircleProtocol.isValidHex64(it) }

    /** Attaches lifecycle hydration and re-hydrates whenever the active account changes (off main thread). */
    fun attach(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (attached.compareAndSet(false, true)) {
            scope.launch {
                FeedAccount.state.collect { st ->
                    reload(app, st.publicKeyHex)
                }
            }
        } else {
            scope.launch {
                reload(app, FeedAccount.state.value.publicKeyHex)
            }
        }
    }

    /** Tracks which Circle the user is actively reading so incoming messages do not bump unread. */
    fun setViewingCircle(circleId: String?) {
        activeViewingCircleId = circleId?.trim()?.lowercase()?.takeIf { CircleProtocol.isValidHex64(it) }
    }

    /** Reloads in-memory StateFlows strictly for [ownerPubkey] (clears on blank/invalid owner). */
    fun reload(context: Context, ownerPubkey: String? = FeedAccount.state.value.publicKeyHex) {
        val owner = ownerPubkey?.trim()?.lowercase()?.takeIf { CircleProtocol.isValidHex64(it) }
        synchronized(stateLock) {
            if (owner == null) {
                _circles.value = emptyList()
                _invites.value = emptyList()
                _messagesByCircle.value = emptyMap()
                _totalUnreadCount.value = 0
                return
            }
            val database = db(context)
            val all = database.getCircles(owner)
            val accepted = all.filter { it.accepted }
            val unaccepted = all.filterNot { it.accepted }
            val messages = database.getAllMessagesByCircle(owner)
            _circles.value = accepted
            _invites.value = unaccepted
            _messagesByCircle.value = messages
            _totalUnreadCount.value = accepted.filterNot { it.muted }.sumOf { it.unreadCount }
        }
    }

    /**
     * Creates a new local Circle with a REQUIRED non-blank name and 2..14 other members (3..15 total).
     * Does not transmit anything until the user sends the first post.
     */
    fun createCircle(
        context: Context,
        name: String,
        otherMemberPubkeys: Collection<String>,
        ownerPubkeyOverride: String? = null
    ): Circle? {
        val app = context.applicationContext
        val owner = (ownerPubkeyOverride ?: currentOwnerPubkey())
            ?.trim()
            ?.lowercase()
            ?.takeIf { CircleProtocol.isValidHex64(it) }
            ?: return null

        val cleanName = CircleProtocol.validateRequiredCircleName(name) ?: return null
        val others = CircleProtocol.normalizePubkeys(otherMemberPubkeys).filterNot { it == owner }
        if (others.size !in CircleProtocol.MIN_OTHER_MEMBERS..CircleProtocol.MAX_OTHER_MEMBERS) {
            return null
        }
        val members = CircleProtocol.normalizePubkeys(others + owner)
        val circleId = CircleProtocol.computeCircleId(members) ?: return null
        val nowSec = (System.currentTimeMillis() / 1000L).toInt()

        val existing = db(app).getCircle(owner, circleId)
        val circle = if (existing != null) {
            existing.copy(
                name = cleanName,
                accepted = true,
                unreadCount = 0,
                lastActivityAt = maxOf(existing.lastActivityAt, nowSec)
            )
        } else {
            Circle(
                circleId = circleId,
                ownerPubkey = owner,
                name = cleanName,
                members = members,
                creatorPubkey = owner,
                accepted = true,
                muted = false,
                unreadCount = 0,
                createdAt = nowSec,
                lastActivityAt = nowSec,
                lastMessagePreview = null
            )
        }

        if (!db(app).upsertCircle(circle, clearLeftFlag = true)) return null
        reload(app, owner)
        return circle
    }

    /** Sends a root post to an accepted Circle via NIP-17 multi-recipient gift wraps. */
    fun sendPost(
        context: Context,
        circleId: String,
        content: String,
        photoUrls: List<String> = emptyList(),
        createdAtSec: Int = (System.currentTimeMillis() / 1000L).toInt()
    ): CircleMessage? = sendMessageInternal(
        context = context,
        circleId = circleId,
        content = content,
        photoUrls = photoUrls,
        replyToId = null,
        createdAtSec = createdAtSec
    )

    /** Sends a threaded reply referencing [parentId] (`["e", parentId]`) inside an accepted Circle. */
    fun sendReply(
        context: Context,
        circleId: String,
        parentId: String,
        content: String,
        photoUrls: List<String> = emptyList(),
        createdAtSec: Int = (System.currentTimeMillis() / 1000L).toInt()
    ): CircleMessage? {
        val normParent = parentId.trim().lowercase()
        if (!CircleProtocol.isValidHex64(normParent)) return null
        return sendMessageInternal(
            context = context,
            circleId = circleId,
            content = content,
            photoUrls = photoUrls,
            replyToId = normParent,
            createdAtSec = createdAtSec
        )
    }

    private fun sendMessageInternal(
        context: Context,
        circleId: String,
        content: String,
        photoUrls: List<String>,
        replyToId: String?,
        createdAtSec: Int
    ): CircleMessage? {
        val app = context.applicationContext
        val identity = (identityProviderForTests?.invoke(app)
            ?: NostrIdentityBridge.getCurrentNostrIdentity(app))
            ?: return null
        val owner = identity.publicKeyHex.trim().lowercase()
        if (!CircleProtocol.isValidHex64(owner)) return null

        val activeAccount = currentOwnerPubkey()
        if (activeAccount != null && activeAccount != owner) return null

        val database = db(app)
        val circle = database.getCircle(owner, circleId) ?: return null
        if (!circle.accepted) return null

        val otherMembers = circle.otherMembers()
        if (otherMembers.size !in CircleProtocol.MIN_OTHER_MEMBERS..CircleProtocol.MAX_OTHER_MEMBERS) {
            return null
        }

        val combinedContent = buildMessageContent(content, photoUrls) ?: return null
        val subjectTag = circle.name.takeIf { it.isNotBlank() }

        val groupMsg = try {
            NostrProtocol.createGroupPrivateMessage(
                content = combinedContent,
                recipientPubkeys = otherMembers,
                senderIdentity = identity,
                subject = subjectTag,
                replyToId = replyToId,
                createdAtSec = createdAtSec
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to create group private message: ${e.message}")
            return null
        }

        val localMessage = CircleMessage(
            id = groupMsg.rumor.id,
            circleId = circle.circleId,
            ownerPubkey = owner,
            senderPubkey = owner,
            content = combinedContent,
            createdAt = createdAtSec,
            replyToId = replyToId,
            pendingDelivery = false
        )

        database.insertMessageIfAbsent(owner, localMessage, incrementUnread = false)
        reload(app, owner)

        val testDispatcher = giftWrapDispatcherForTests
        if (testDispatcher != null) {
            groupMsg.giftWraps.forEach { (targetPub, wrap) ->
                testDispatcher(app, targetPub, wrap)
            }
        } else {
            val wraps = groupMsg.giftWraps.map { it.second }
            wraps.forEach { wrap -> NostrRelayManager.registerPendingGiftWrap(wrap.id) }
            // Single batched SQLite pass + single gateway outbox wakeup so multi-member Circles
            // do not spawn concurrent uplink bursts against gateway per-depositor limits.
            FeedNetwork.enqueueExternalOutboxEvents(app, wraps)
            // Deliver directly over the single-hop verified nearby link to any connected Circle
            // member so offline-to-offline nearby Circles work even without an internet gateway.
            deliverToVerifiedNearbyPeers(owner, groupMsg.giftWraps)
            val relayManager = NostrRelayManager.getInstance(app)
            wraps.forEach { wrap -> relayManager.sendEvent(wrap) }
        }

        return localMessage
    }

    /**
     * Pushes each recipient's NIP-17 kind-1059 gift wrap directly over the active verified nearby
     * transport (`ACCOUNT_DOWNLINK_DM`, `allowMeshFallback = false`), skipping the self-copy.
     */
    internal fun deliverToVerifiedNearbyPeers(
        ownerPubkeyHex: String,
        giftWraps: List<Pair<String, NostrEvent>>,
        nearbyPeersProvider: () -> List<GatewayService.VerifiedNearbyAccountPeer> = {
            GatewayService.shared.verifiedNearbyAccountPeers()
        },
        sendCarrier: (peerId: String, payload: ByteArray, allowMeshFallback: Boolean) -> Boolean = { pid, payload, allowFallback ->
            GatewayService.shared.sendCarrierToPeer(pid, payload, allowFallback)
        }
    ): Int {
        val normOwner = ownerPubkeyHex.trim().lowercase()
        val nearbyByPubkey = try {
            nearbyPeersProvider()
                .filter { CircleProtocol.isValidHex64(it.nostrPubkeyHex) }
                .groupBy { it.nostrPubkeyHex.trim().lowercase() }
        } catch (_: Exception) {
            return 0
        }
        if (nearbyByPubkey.isEmpty()) return 0
        var sentCount = 0
        for ((rawTarget, wrap) in giftWraps) {
            val targetPub = rawTarget.trim().lowercase()
            if (targetPub == normOwner) continue
            val peers = nearbyByPubkey[targetPub].orEmpty()
            if (peers.isEmpty()) continue
            val jsonBytes = wrap.toJsonString().toByteArray(Charsets.UTF_8)
            if (jsonBytes.isEmpty() || jsonBytes.size > NostrCarrierPacket.MAX_EVENT_JSON_BYTES) continue
            val payload = NostrCarrierPacket.forEvent(
                direction = NostrCarrierPacket.Direction.ACCOUNT_DOWNLINK_DM,
                eventJson = jsonBytes
            )?.encode() ?: continue
            for (peer in peers) {
                val delivered = try {
                    sendCarrier(peer.peerId, payload, false)
                } catch (_: Exception) {
                    false
                }
                if (delivered) sentCount++
            }
        }
        return sentCount
    }

    internal fun buildMessageContent(rawText: String, photoUrls: List<String>): String? {
        val cleanText = rawText.trim()
        val safePhotos = photoUrls.map { it.trim() }
            .filter { it.startsWith("https://", ignoreCase = true) }
            .distinct()
            .take(4)
        val combined = buildString {
            if (cleanText.isNotEmpty()) append(cleanText)
            safePhotos.forEach { url ->
                if (isNotEmpty()) append('\n')
                append(url)
            }
        }.trim()
        if (combined.isEmpty() || combined.length > CircleProtocol.MAX_CONTENT_CHARS) return null
        return combined
    }

    /**
     * Handles a verified decrypted NIP-17 kind-14 rumor routed from [com.bitchat.android.nostr.NostrDirectMessageHandler].
     * Returns true when the rumor is a valid Circle rumor (consumed; must never leak to 1-on-1 DMs),
     * or false if it is not eligible for Circles.
     */
    fun onIncomingRumor(
        context: Context,
        geohash: String,
        rumor: NostrEvent,
        identityPubkeyHex: String,
        activeAccountPubkeyHex: String? = FeedAccount.state.value.publicKeyHex,
        isKnownSenderOverride: Boolean? = null
    ): Boolean {
        val parsed = CircleProtocol.parseIncomingRumor(
            geohash = geohash,
            rumor = rumor,
            identityPubkeyHex = identityPubkeyHex,
            activeAccountPubkeyHex = activeAccountPubkeyHex
        ) ?: return false

        val app = context.applicationContext
        val owner = activeAccountPubkeyHex!!.trim().lowercase()
        val database = db(app)
        val isOwnSender = parsed.senderPubkey == owner

        // If user quietly left this Circle, drop incoming messages from others silently while still
        // returning true so the rumor never leaks into 1-on-1 DMs.
        if (database.isLeftCircle(owner, parsed.circleId)) {
            if (!isOwnSender) return true
        }

        val existing = database.getCircle(owner, parsed.circleId)
        val accepted: Boolean
        if (existing != null) {
            accepted = existing.accepted || isOwnSender
            val updatedName = if (existing.name.isNotBlank()) existing.name else parsed.subject.orEmpty()
            if (updatedName != existing.name || accepted != existing.accepted) {
                database.upsertCircle(
                    existing.copy(
                        name = updatedName,
                        accepted = accepted,
                        lastActivityAt = maxOf(existing.lastActivityAt, parsed.createdAt)
                    ),
                    clearLeftFlag = isOwnSender
                )
            }
        } else {
            accepted = isOwnSender || (isKnownSenderOverride ?: isKnownSender(owner, parsed.senderPubkey))
            val createdCircle = Circle(
                circleId = parsed.circleId,
                ownerPubkey = owner,
                name = parsed.subject.orEmpty(),
                members = parsed.members,
                creatorPubkey = parsed.senderPubkey,
                accepted = accepted,
                muted = false,
                unreadCount = 0,
                createdAt = parsed.createdAt,
                lastActivityAt = parsed.createdAt,
                lastMessagePreview = null
            )
            if (!database.upsertCircle(createdCircle, clearLeftFlag = isOwnSender)) {
                // Cap reached for unaccepted stranger invites; drop quietly without leaking to DMs.
                return true
            }
        }

        val msg = CircleMessage(
            id = parsed.rumorId,
            circleId = parsed.circleId,
            ownerPubkey = owner,
            senderPubkey = parsed.senderPubkey,
            content = parsed.content,
            createdAt = parsed.createdAt,
            replyToId = parsed.replyToId,
            pendingDelivery = false
        )
        val isViewing = activeViewingCircleId == parsed.circleId
        val shouldIncrementUnread = accepted && !isOwnSender && !isViewing
        database.insertMessageIfAbsent(owner, msg, incrementUnread = shouldIncrementUnread)

        if (accepted) {
            runCatching { FeedNetwork.queueProfiles(parsed.members) }
        }
        reload(app, owner)
        return true
    }

    /**
     * Auto-accept heuristic: known if sender is followed, already accepted in inbox requests,
     * or has existing 1-on-1 DM / payment history.
     */
    internal fun isKnownSender(ownerPubkey: String, senderPubkey: String): Boolean {
        val normSender = senderPubkey.trim().lowercase()
        if (!CircleProtocol.isValidHex64(normSender)) return false
        if (normSender == ownerPubkey.trim().lowercase()) return true

        if (FeedNetwork.follows.value.any { it.equals(normSender, ignoreCase = true) }) return true
        if (InboxPrefs.accepted.value.any {
                it.equals(normSender, ignoreCase = true) || it.equals("acct:$normSender", ignoreCase = true)
            }
        ) {
            return true
        }
        if (ChatPaymentStore.hasOutgoingTo(ownerPubkey, normSender)) return true

        val nostrAlias = "nostr_${normSender.take(16)}"
        val privateChats = AppStateStore.privateMessages.value
        val aliasMsgs = privateChats[nostrAlias]
        if (!aliasMsgs.isNullOrEmpty()) return true
        return privateChats.entries.any { (convKey, msgs) ->
            msgs.isNotEmpty() && (
                GeohashAliasRegistry.get(convKey)?.equals(normSender, ignoreCase = true) == true ||
                    msgs.any { it.senderNostrPubkey?.equals(normSender, ignoreCase = true) == true }
                )
        }
    }

    fun acceptInvite(context: Context, circleId: String, ownerPubkeyOverride: String? = null): Boolean {
        val owner = (ownerPubkeyOverride ?: currentOwnerPubkey()) ?: return false
        val ok = db(context).acceptInvite(owner, circleId)
        if (ok) {
            db(context).getCircle(owner, circleId)?.let { circle ->
                runCatching { FeedNetwork.queueProfiles(circle.members) }
            }
            reload(context, owner)
        }
        return ok
    }

    fun deleteInvite(context: Context, circleId: String, ownerPubkeyOverride: String? = null): Boolean {
        val owner = (ownerPubkeyOverride ?: currentOwnerPubkey()) ?: return false
        val ok = db(context).deleteInvite(owner, circleId)
        if (ok) reload(context, owner)
        return ok
    }

    fun markRead(context: Context, circleId: String, ownerPubkeyOverride: String? = null) {
        val owner = (ownerPubkeyOverride ?: currentOwnerPubkey()) ?: return
        if (db(context).markRead(owner, circleId)) {
            reload(context, owner)
        }
    }

    fun renameCircle(
        context: Context,
        circleId: String,
        newName: String,
        ownerPubkeyOverride: String? = null
    ): Boolean {
        val owner = (ownerPubkeyOverride ?: currentOwnerPubkey()) ?: return false
        val ok = db(context).renameCircle(owner, circleId, newName)
        if (ok) reload(context, owner)
        return ok
    }

    fun setMuted(
        context: Context,
        circleId: String,
        muted: Boolean,
        ownerPubkeyOverride: String? = null
    ): Boolean {
        val owner = (ownerPubkeyOverride ?: currentOwnerPubkey()) ?: return false
        val ok = db(context).setMuted(owner, circleId, muted)
        if (ok) reload(context, owner)
        return ok
    }

    fun deleteMessage(
        context: Context,
        circleId: String,
        messageId: String,
        ownerPubkeyOverride: String? = null
    ): Boolean {
        val owner = (ownerPubkeyOverride ?: currentOwnerPubkey()) ?: return false
        val ok = db(context).deleteMessage(owner, circleId, messageId)
        if (ok) reload(context, owner)
        return ok
    }

    fun leaveCircle(context: Context, circleId: String, ownerPubkeyOverride: String? = null): Boolean {
        val owner = (ownerPubkeyOverride ?: currentOwnerPubkey()) ?: return false
        val ok = db(context).leaveCircle(owner, circleId)
        if (ok) {
            if (activeViewingCircleId == circleId.trim().lowercase()) {
                activeViewingCircleId = null
            }
            reload(context, owner)
        }
        return ok
    }

    fun wipe(context: Context) {
        db(context).wipeAll()
        synchronized(stateLock) {
            activeViewingCircleId = null
            _circles.value = emptyList()
            _invites.value = emptyList()
            _messagesByCircle.value = emptyMap()
            _totalUnreadCount.value = 0
        }
    }

    fun clearOtherOwners(context: Context, keepOwnerPubkey: String?) {
        db(context).clearOtherOwners(keepOwnerPubkey)
        reload(context, keepOwnerPubkey)
    }

    /**
     * Resolves a human-readable Circle name: uses stored/subject name if non-blank,
     * otherwise joins other members' profile names cleanly as a fallback for external clients.
     */
    fun displayNameFor(
        circle: Circle,
        profiles: Map<String, ProfileData>,
        ownName: String? = null
    ): String {
        if (circle.name.isNotBlank()) return circle.name
        return CircleProtocol.fallbackDisplayName(circle.members, circle.ownerPubkey) { pk ->
            val fromProfile = profiles[pk]?.shownName?.takeIf { it.isNotBlank() }
            val fromOwn = if (pk.equals(circle.ownerPubkey, ignoreCase = true)) {
                ownName?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            fromProfile ?: fromOwn ?: FeedKeys.shortNpub(pk)
        }
    }

    internal fun resetForTests() {
        synchronized(stateLock) {
            attached.set(false)
            activeViewingCircleId = null
            databaseProviderForTests = null
            identityProviderForTests = null
            giftWrapDispatcherForTests = null
            _circles.value = emptyList()
            _invites.value = emptyList()
            _messagesByCircle.value = emptyMap()
            _totalUnreadCount.value = 0
        }
    }
}
