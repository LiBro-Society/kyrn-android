package app.kyrn.circles

import android.content.Context
import android.util.Log
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.ProfileData
import app.kyrn.gateway.GatewayService
import app.kyrn.nostr.DmWrapKeys
import app.kyrn.nostr.AccountAliasRegistry
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrIdentity
import app.kyrn.nostr.NostrIdentityBridge
import app.kyrn.nostr.Nip17Cipher
import app.kyrn.nostr.RelayPool
import app.kyrn.nostr.eventSigner
import app.kyrn.link.sync.LinkEnvelope
import app.kyrn.service.LinkServiceHolder
import app.kyrn.service.SyncForegroundService
import app.kyrn.services.ChatStateHub
import app.kyrn.shell.ChatPaymentStore
import app.kyrn.shell.InboxPrefs
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

object CircleService {
    private const val TAG = "CircleService"

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "Unhandled error in CircleService: ${e.javaClass.simpleName}")
        }
    )

    private val attached = AtomicBoolean(false)
    private val stateLock = Any()

    private val _circles = MutableStateFlow<List<Circle>>(emptyList())
    val circles: StateFlow<List<Circle>> = _circles.asStateFlow()

    private val _invites = MutableStateFlow<List<Circle>>(emptyList())
    val invites: StateFlow<List<Circle>> = _invites.asStateFlow()

    private val _messagesByCircle = MutableStateFlow<Map<String, List<CircleMessage>>>(emptyMap())
    val messagesByCircle: StateFlow<Map<String, List<CircleMessage>>> = _messagesByCircle.asStateFlow()

    private val _totalUnreadCount = MutableStateFlow(0)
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

    fun setViewingCircle(circleId: String?) {
        activeViewingCircleId = circleId?.trim()?.lowercase()?.takeIf { CircleProtocol.isValidHex64(it) }
    }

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
            identity.eventSigner().use { signer ->
                Nip17Cipher.createGroupPrivateMessage(
                    content = combinedContent,
                    recipientPubkeys = otherMembers,
                    senderSigner = signer,
                    wrapKeys = DmWrapKeys.forSender(app, signer.pubkeyHex),
                    subject = subjectTag,
                    replyToId = replyToId,
                    createdAtSec = createdAtSec
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to create group private message: ${e.javaClass.simpleName}")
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
            wraps.forEach { wrap -> RelayPool.registerPendingGiftWrap(wrap.id) }
            FeedNetwork.enqueueExternalOutboxEvents(app, wraps)
            val relayManager = RelayPool.getInstance(app)
            val isOnline = relayManager.isConnected.value
            val offlineColdQueue = !isOnline && !SyncForegroundService.userStoppedNearby
            deliverToVerifiedNearbyPeers(
                ownerPubkeyHex = owner,
                giftWraps = groupMsg.giftWraps,
                requireNearbyMatch = !offlineColdQueue,
                enqueueWrap = { pub, wrap ->
                    LinkServiceHolder.enqueueGiftWrapForOwnerLocked(
                        context = app,
                        expectedOwnerPubkey = owner,
                        peerPubkeyHex = pub,
                        wrap = wrap,
                        isOnline = isOnline
                    )
                }
            )
            wraps.forEach { wrap -> relayManager.sendEvent(wrap) }
        }

        return localMessage
    }

    internal fun deliverToVerifiedNearbyPeers(
        ownerPubkeyHex: String,
        giftWraps: List<Pair<String, NostrEvent>>,
        nearbyPeersProvider: () -> List<GatewayService.VerifiedNearbyAccountPeer> = {
            GatewayService.shared.verifiedNearbyAccountPeers()
        },
        requireNearbyMatch: Boolean = true,
        enqueueWrap: (peerPubkeyHex: String, wrap: NostrEvent) -> Boolean = { pub, wrap ->
            GatewayService.shared.enqueueGiftWrapForPeer(
                pub,
                wrap,
                requireNearbyMatch = requireNearbyMatch
            )
        }
    ): Int {
        val normOwner = ownerPubkeyHex.trim().lowercase()
        val nearbyPubkeys = if (requireNearbyMatch) {
            try {
                nearbyPeersProvider()
                    .filter { CircleProtocol.isValidHex64(it.nostrPubkeyHex) }
                    .map { it.nostrPubkeyHex.trim().lowercase() }
                    .toSet()
            } catch (_: Exception) {
                return 0
            }
        } else {
            null
        }
        if (nearbyPubkeys != null && nearbyPubkeys.isEmpty()) return 0
        var sentCount = 0
        for ((rawTarget, wrap) in giftWraps) {
            val targetPub = rawTarget.trim().lowercase()
            if (!CircleProtocol.isValidHex64(targetPub) || targetPub == normOwner) continue
            if (nearbyPubkeys != null && targetPub !in nearbyPubkeys) continue
            val jsonBytes = wrap.toJsonString().toByteArray(Charsets.UTF_8)
            if (jsonBytes.isEmpty() || jsonBytes.size > LinkEnvelope.MAX_BODY_BYTES) continue
            val delivered = try {
                enqueueWrap(targetPub, wrap)
            } catch (_: Exception) {
                false
            }
            if (delivered) sentCount++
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

        val leftAtSec = database.getLeftAtSec(owner, parsed.circleId)
        if (leftAtSec != null) {
            if (!isOwnSender || parsed.createdAt.toLong() <= leftAtSec) return true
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
        val privateChats = ChatStateHub.privateMessages.value
        val aliasMsgs = privateChats[nostrAlias]
        if (!aliasMsgs.isNullOrEmpty()) return true
        return privateChats.entries.any { (convKey, msgs) ->
            msgs.isNotEmpty() && (
                AccountAliasRegistry.get(convKey)?.equals(normSender, ignoreCase = true) == true ||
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

    fun isAcceptedMember(
        context: Context,
        ownerPubkey: String,
        circleId: String,
        senderPubkey: String
    ): Boolean {
        val owner = ownerPubkey.trim().lowercase()
        val normCircle = circleId.trim().lowercase()
        val normSender = senderPubkey.trim().lowercase()
        if (!CircleProtocol.isValidHex64(owner) ||
            !CircleProtocol.isValidHex64(normCircle) ||
            !CircleProtocol.isValidHex64(normSender)
        ) {
            return false
        }
        val circle = db(context).getCircle(owner, normCircle) ?: return false
        return circle.accepted && normSender in circle.members
    }

    fun sharesAcceptedCircleWith(
        context: Context,
        ownerPubkey: String,
        senderPubkey: String
    ): Boolean {
        val owner = ownerPubkey.trim().lowercase()
        val normSender = senderPubkey.trim().lowercase()
        if (!CircleProtocol.isValidHex64(owner) ||
            !CircleProtocol.isValidHex64(normSender) ||
            owner == normSender
        ) {
            return false
        }
        return db(context).getCircles(owner).any { it.accepted && normSender in it.members }
    }

    fun clearOtherOwners(context: Context, keepOwnerPubkey: String?) {
        db(context).clearOtherOwners(keepOwnerPubkey)
        reload(context, keepOwnerPubkey)
    }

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
