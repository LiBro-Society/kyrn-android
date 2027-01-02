package app.kyrn.nostr

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import app.kyrn.R
import app.kyrn.base.BaseChatPaymentProtocol
import app.kyrn.base.BaseChatPaymentTagPayload
import app.kyrn.base.BaseWalletRuntime
import app.kyrn.circles.CircleProtocol
import app.kyrn.circles.CircleService
import app.kyrn.feed.ConnectionAdvisor
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedDatabase
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.FeedNetwork
import app.kyrn.gateway.GatewayService
import app.kyrn.identity.KeyStoreVault
import app.kyrn.kaspa.ChatPaymentProtocol
import app.kyrn.kaspa.KaspaWalletGuard
import app.kyrn.kaspa.core.KaspaUnit
import app.kyrn.model.ChatMessage
import app.kyrn.model.DeliveryStatus
import app.kyrn.service.KyrnNotifier
import app.kyrn.service.LinkServiceHolder
import app.kyrn.services.BlockedPeerStore
import app.kyrn.services.ChatStateHub
import app.kyrn.services.ContactStore
import app.kyrn.services.RequestGate
import app.kyrn.services.SeenMessageLedger
import app.kyrn.shell.BaseChatIncomingCheck
import app.kyrn.shell.BaseChatPaymentStore
import app.kyrn.shell.BaseWalletUiLogic
import app.kyrn.shell.ChatPaymentController
import app.kyrn.shell.ChatPaymentStore
import app.kyrn.shell.InboxPrefs
import app.kyrn.shell.ShellToast
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object AccountAliasRegistry {
    internal const val MAX_ENTRIES: Int = 1000
    private const val VAULT_NAME = "kyrn_nostr_aliases"
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    private val lock = Any()
    private val map = LinkedHashMap<String, String>(16, 0.75f, true)
    private val persistedAliases = HashSet<String>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var vault: KeyStoreVault? = null

    internal var protectedAliasProvider: (() -> Set<String>)? = null

    fun initialize(context: Context) {
        synchronized(lock) {
            val app = context.applicationContext
            appContext = app
            if (vault != null) return
            val v = KeyStoreVault(app, VAULT_NAME)
            vault = v
            map.clear()
            persistedAliases.clear()
            v.snapshot().forEach { (alias, pubkey) ->
                if (putLocked(alias, pubkey, emptySet()) != null) {
                    persistedAliases.add(alias.trim().lowercase())
                }
            }
        }
    }

    fun put(alias: String, pubkeyHex: String, persist: Boolean = true) {
        val normAlias = alias.trim().lowercase()
        val normalized = pubkeyHex.trim().lowercase()
        if (!isValidMapping(normAlias, normalized)) return

        val needsEvictionCheck = synchronized(lock) {
            val existing = map[normAlias]
            if (existing != null) {
                if (!persist || normAlias in persistedAliases) return
                if (existing != normalized) return
                val v = ensureVaultLocked()
                if (v != null && v.put(normAlias, existing)) {
                    persistedAliases.add(normAlias)
                }
                return
            }
            map.size >= MAX_ENTRIES
        }
        val protectedAliases = if (needsEvictionCheck) snapshotProtectedAliases() else emptySet()
        synchronized(lock) {
            val evicted = putLocked(normAlias, normalized, protectedAliases)
            if (evicted != null && persist) {
                val v = ensureVaultLocked()
                evicted.forEach { old ->
                    persistedAliases.remove(old)
                    v?.remove(old)
                }
                if (v != null) {
                    if (v.put(normAlias, normalized)) {
                        persistedAliases.add(normAlias)
                    } else {
                        Log.w("AccountAliasRegistry", "Alias vault full; entry kept in RAM only")
                    }
                }
            }
        }
    }

    fun get(alias: String): String? = synchronized(lock) {
        map[alias.trim().lowercase()]
    }

    fun contains(alias: String): Boolean = synchronized(lock) {
        map.containsKey(alias.trim().lowercase())
    }

    fun snapshot(): Map<String, String> = synchronized(lock) {
        LinkedHashMap(map)
    }

    fun clear(context: Context? = null): Boolean = synchronized(lock) {
        map.clear()
        persistedAliases.clear()
        val ctx = (context ?: appContext)?.applicationContext
        if (ctx != null) appContext = ctx
        val v = vault ?: ctx?.let { KeyStoreVault(it, VAULT_NAME) }
        vault = null
        if (v == null) return@synchronized (ctx == null)
        if (v.wipe()) return@synchronized true
        val hasAndroidKeyStore = runCatching {
            java.security.KeyStore.getInstance("AndroidKeyStore")
            true
        }.getOrDefault(false)
        if (!hasAndroidKeyStore && ctx != null) {
            val vaultDir = app.kyrn.identity.TinkFileSecretVault.defaultVaultDir(ctx)
            val backing = java.io.File(vaultDir, KeyStoreVault.backingVaultName(VAULT_NAME))
            return@synchronized !backing.exists()
        }
        false
    }

    private fun isValidMapping(normAlias: String, normalizedPubkey: String): Boolean {
        if (normAlias.isEmpty() || normAlias.length > 64 || !HEX64.matches(normalizedPubkey)) return false
        if (normAlias.startsWith("nostr_") && normAlias != "nostr_${normalizedPubkey.take(16)}") return false
        return true
    }

    private fun ensureVaultLocked(): KeyStoreVault? {
        vault?.let { return it }
        val ctx = appContext ?: return null
        return KeyStoreVault(ctx, VAULT_NAME).also { vault = it }
    }

    private fun putLocked(alias: String, pubkeyHex: String, protectedAliases: Set<String>): List<String>? {
        val normAlias = alias.trim().lowercase()
        val normalized = pubkeyHex.trim().lowercase()
        if (!isValidMapping(normAlias, normalized)) return null
        if (map[normAlias] != null) return null
        map[normAlias] = normalized
        val evicted = ArrayList<String>()
        while (map.size > MAX_ENTRIES) {
            val victim = map.keys.firstOrNull { it != normAlias && it !in protectedAliases }
                ?: map.keys.firstOrNull { it != normAlias }
                ?: break
            map.remove(victim)
            evicted.add(victim)
        }
        return evicted
    }

    private fun snapshotProtectedAliases(): Set<String> {
        protectedAliasProvider?.let { provider ->
            return runCatching { provider().mapTo(HashSet()) { it.trim().lowercase() } }.getOrDefault(emptySet())
        }
        val protected = HashSet<String>()
        runCatching {
            ChatStateHub.privateMessages.value.keys.forEach { key ->
                val norm = key.trim().lowercase()
                if (norm.startsWith("nostr_")) protected.add(norm)
            }
        }
        return protected
    }
}

class OnlineDmHandler(
    private val application: Application,
    private val scope: CoroutineScope,
    private val seenStoreProvider: () -> SeenMessageLedger = { SeenMessageLedger.getInstance(application) },
    private val pqUnwrapProvider: () -> PqUnwrapBatcher = { PqUnwrapBatcher.forAccount(application) },
    private val onBeforeBlockCheck: () -> Unit = {},
    private val isAppInBackgroundProvider: () -> Boolean = {
        runCatching {
            !ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }.getOrDefault(true)
    },
    private val onPrivateMessageNotification: ((conversationID: String, senderNickname: String, preview: String, inBackground: Boolean, activePeer: String?) -> Unit)? = null,
    private val nowSecProvider: () -> Long = { System.currentTimeMillis() / 1000L }
) {
    companion object {
        private const val TAG = "OnlineDmHandler"
        private const val ACCOUNT_DM_SCOPE = ""
        internal const val MAX_GIFT_WRAP_AGE_SEC: Long = 173_700L
        internal const val MAX_GIFT_WRAP_FUTURE_SKEW_SEC: Long = 900L
        internal const val MAX_RUMOR_FUTURE_SKEW_SEC: Long = 900L
        internal const val MAX_GIFT_WRAP_CONTENT_CHARS: Int = 200_000
        internal const val MAX_GIFT_WRAP_TAGS: Int = 64
        internal const val MAX_IN_FLIGHT_GIFT_WRAPS: Int = 512
        internal const val MAX_IN_FLIGHT_PER_RELAY: Int = 128
        private const val MAX_SEEN_GIFT_WRAPS: Int = 2_000
        private const val MAX_SEEN_TIP_NOTICES: Int = 256
        private val HEX64 = Regex("^[0-9a-f]{64}$")
        private val HEX128 = Regex("^[0-9a-f]{128}$")
    }

    private val seenStore by lazy(seenStoreProvider)
    private val notificationManager by lazy {
        KyrnNotifier(application, NotificationManagerCompat.from(application))
    }

    private val seenWrapRing = EventDedupRing(capacity = MAX_SEEN_GIFT_WRAPS)
    private val seenRumorRing = EventDedupRing(capacity = MAX_SEEN_GIFT_WRAPS)
    private val inFlightWrapIds = ConcurrentHashMap.newKeySet<String>()
    private val inFlightByRelay = ConcurrentHashMap<String, AtomicInteger>()
    private val notifiedTipLock = Any()
    private val notifiedTipTxIds = LinkedHashSet<String>()
    private val inFlightGiftWraps = AtomicInteger(0)
    private val clearEpoch = AtomicLong(0L)

    fun cancelPendingAndReset() {
        clearEpoch.incrementAndGet()
        scope.coroutineContext[Job]?.children?.forEach { it.cancel() }
        inFlightWrapIds.clear()
        inFlightByRelay.clear()
    }

    fun onGiftWrap(giftWrap: NostrEvent, identity: NostrIdentity, relayUrl: String = "local") {
        onGiftWrap(
            giftWrap = giftWrap,
            ownerPubkeyHex = identity.publicKeyHex,
            signerProvider = { identity.eventSigner() },
            relayUrl = relayUrl
        )
    }

    fun onGiftWrap(
        giftWrap: NostrEvent,
        ownerPubkeyHex: String,
        signerProvider: () -> NostrEventSigner?,
        relayUrl: String = "local"
    ) {
        if (giftWrap.kind != NostrKind.GIFT_WRAP) return
        if (giftWrap.content.length > MAX_GIFT_WRAP_CONTENT_CHARS ||
            giftWrap.tags.size > MAX_GIFT_WRAP_TAGS
        ) return

        val nowSec = nowSecProvider()
        val ageSec = nowSec - giftWrap.createdAt.toLong()
        if (ageSec > MAX_GIFT_WRAP_AGE_SEC || ageSec < -MAX_GIFT_WRAP_FUTURE_SKEW_SEC) return

        val sig = giftWrap.sig ?: return
        if (!HEX64.matches(giftWrap.id) || !HEX64.matches(giftWrap.pubkey) || !HEX128.matches(sig)) return
        if (seenWrapRing.contains(giftWrap.id)) return
        if (!inFlightWrapIds.add(giftWrap.id)) return

        val relayCounter = inFlightByRelay.computeIfAbsent(relayUrl) { AtomicInteger(0) }
        var relayAcquired = false
        while (true) {
            val rc = relayCounter.get()
            if (rc >= MAX_IN_FLIGHT_PER_RELAY) break
            if (relayCounter.compareAndSet(rc, rc + 1)) {
                relayAcquired = true
                break
            }
        }
        if (!relayAcquired) {
            inFlightWrapIds.remove(giftWrap.id)
            return
        }

        var globalAcquired = false
        while (true) {
            val current = inFlightGiftWraps.get()
            if (current >= MAX_IN_FLIGHT_GIFT_WRAPS) break
            if (inFlightGiftWraps.compareAndSet(current, current + 1)) {
                globalAcquired = true
                break
            }
        }
        if (!globalAcquired) {
            relayCounter.decrementAndGet()
            inFlightWrapIds.remove(giftWrap.id)
            return
        }

        val dispatchEpoch = clearEpoch.get()
        try {
            scope.launch {
                try {
                    processGiftWrap(giftWrap, ownerPubkeyHex, signerProvider, dispatchEpoch)
                } catch (e: Exception) {
                    Log.e(TAG, "onGiftWrap error: ${e.javaClass.simpleName}")
                }
            }.invokeOnCompletion {
                inFlightGiftWraps.decrementAndGet()
                relayCounter.decrementAndGet()
                inFlightWrapIds.remove(giftWrap.id)
            }
        } catch (t: Throwable) {
            inFlightGiftWraps.decrementAndGet()
            relayCounter.decrementAndGet()
            inFlightWrapIds.remove(giftWrap.id)
            throw t
        }
    }

    private suspend fun processGiftWrap(
        giftWrap: NostrEvent,
        ownerPubkeyHex: String,
        signerProvider: () -> NostrEventSigner?,
        expectedEpoch: Long
    ) {
        if (clearEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return
        if (seenWrapRing.contains(giftWrap.id)) return
        if (!giftWrap.isValidSignature()) return

        val rumor = when (Nip17Cipher.cipherOf(giftWrap.content)) {
            Nip17Cipher.DmCipher.PQ1 -> {
                if (PqWrap.parse(giftWrap.content) == null) {
                    seenWrapRing.record(giftWrap.id)
                    return
                }
                var batcherInvoked = false
                var signerAvailable = true
                val unwrapped = pqUnwrapProvider().withKey { sk ->
                    batcherInvoked = true
                    val signer = signerProvider()
                    if (signer == null) {
                        signerAvailable = false
                        null
                    } else {
                        signer.use { s ->
                            Nip17Cipher.decryptPrivateMessageRumor(giftWrap, s, sk)
                        }
                    }
                }
                if (!batcherInvoked || !signerAvailable) return
                seenWrapRing.record(giftWrap.id)
                unwrapped
            }
            Nip17Cipher.DmCipher.NIP44_V2 -> {
                val signer = signerProvider() ?: return
                val unwrapped = signer.use { s ->
                    Nip17Cipher.decryptPrivateMessageRumor(giftWrap, s)
                }
                seenWrapRing.record(giftWrap.id)
                unwrapped
            }
        } ?: return

        val nowSec = nowSecProvider()
        if (rumor.createdAt <= 0 || rumor.createdAt.toLong() > nowSec + MAX_RUMOR_FUTURE_SKEW_SEC) return

        val senderPubkey = rumor.pubkey.trim().lowercase()
        if (!HEX64.matches(senderPubkey)) return

        if (clearEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return

        onBeforeBlockCheck()
        if (BlockedPeerStore.isAccountBlocked(application, senderPubkey)) return

        val kaspaPayment = ChatPaymentProtocol.parseRumorTags(rumor.tags)
        if (kaspaPayment != null) {
            handleKaspaPaymentRumor(rumor, senderPubkey, kaspaPayment, ownerPubkeyHex, expectedEpoch)
            return
        }

        val basePayment = BaseChatPaymentProtocol.parseRumorTags(rumor.tags)
        if (basePayment != null) {
            handleBasePaymentRumor(rumor, senderPubkey, basePayment, ownerPubkeyHex)
            return
        }

        if (app.kyrn.play.core.GameWireCodec.hasGameTag(rumor.tags)) {
            if (rumor.kind != NostrKind.DIRECT_MESSAGE) return
            val gameEnvelope = app.kyrn.play.core.GameWireCodec.parseRumorTags(rumor.tags) ?: return
            val canonicalRumorId = rumor.computeEventIdHex()
            if (seenRumorRing.contains(canonicalRumorId)) return
            val ownHex = ownerPubkeyHex.trim().lowercase()
            val pTagSet = rumor.tags.mapNotNull { tag ->
                if (tag.size >= 2 && tag[0] == "p") {
                    tag[1].trim().lowercase().takeIf { HEX64.matches(it) }
                } else {
                    null
                }
            }.toSet()
            val participants = pTagSet + senderPubkey
            if (ownHex !in participants || participants.size !in 2..15) return
            if (participants.size == 2) {
                if (senderPubkey != ownHex) {
                    val isAuthorizedRole =
                        gameEnvelope.game == app.kyrn.play.core.GameKind.IMPOSTOR &&
                            gameEnvelope.op == app.kyrn.play.core.GameOp.MOVE &&
                            gameEnvelope.payload["kind"] == app.kyrn.play.impostor.ImpostorProtocol.KIND_ROLE &&
                            (app.kyrn.play.core.PlayService.isAuthorizedCircleRoleSender(
                                context = application,
                                ownerPubkeyHex = ownHex,
                                senderPubkeyHex = senderPubkey,
                                sessionId = gameEnvelope.sessionId
                            ) || CircleService.sharesAcceptedCircleWith(application, ownHex, senderPubkey))
                    val isAuthorizedWild8sPrivate =
                        gameEnvelope.game == app.kyrn.play.core.GameKind.WILD_8S &&
                            gameEnvelope.op == app.kyrn.play.core.GameOp.MOVE &&
                            (gameEnvelope.payload["kind"] == app.kyrn.play.wild8s.Wild8sProtocol.KIND_HAND_DEAL ||
                                gameEnvelope.payload["kind"] == app.kyrn.play.wild8s.Wild8sProtocol.KIND_DRAW_CARDS) &&
                            (app.kyrn.play.core.PlayService.isAuthorizedCirclePrivateDealSender(
                                context = application,
                                ownerPubkeyHex = ownHex,
                                senderPubkeyHex = senderPubkey,
                                sessionId = gameEnvelope.sessionId
                            ) || CircleService.sharesAcceptedCircleWith(application, ownHex, senderPubkey))
                    if (!isAuthorizedRole && !isAuthorizedWild8sPrivate) {
                        val convKey = "nostr_${senderPubkey.take(16)}"
                        val conversationId = ContactStore.canonicalConversationId(convKey)
                        if (RequestGate.blocksReceipt(senderPubkey, convKey, conversationId)) return
                    }
                }
            } else {
                val circleId = CircleProtocol.computeCircleId(participants) ?: return
                if (!CircleService.isAcceptedMember(application, ownHex, circleId, senderPubkey)) return
            }
            if (clearEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return
            val admitted = app.kyrn.play.core.PlayService.onIncomingNostrRumor(
                context = application,
                rumor = rumor,
                senderPubkeyHex = senderPubkey,
                ownerPubkeyHex = ownHex,
                envelope = gameEnvelope
            )
            if (admitted) {
                seenRumorRing.record(canonicalRumorId)
            }
            return
        }

        val activeOwner = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
        if (CircleProtocol.isEligibleCircleRumor(
                geohash = ACCOUNT_DM_SCOPE,
                rumor = rumor,
                identityPubkeyHex = ownerPubkeyHex,
                activeAccountPubkeyHex = activeOwner
            )
        ) {
            CircleService.onIncomingRumor(
                context = application,
                geohash = ACCOUNT_DM_SCOPE,
                rumor = rumor,
                identityPubkeyHex = ownerPubkeyHex,
                activeAccountPubkeyHex = activeOwner
            )
            return
        }

        val ownHex = ownerPubkeyHex.trim().lowercase()
        val pTags = rumor.tags.mapNotNull { tag ->
            if (tag.size >= 2 && tag[0] == "p") {
                tag[1].trim().lowercase().takeIf { HEX64.matches(it) }
            } else {
                null
            }
        }.toSet()
        val participants = pTags + senderPubkey
        if (ownHex !in participants || participants.size != 2 || senderPubkey == ownHex) return

        val displayText = when (RumorContent.classify(rumor.kind, rumor.content)) {
            RumorContent.Kind.PLAIN_TEXT -> rumor.content
            RumorContent.Kind.ATTACHMENT -> application.getString(R.string.dm_attachment_unsupported)
            RumorContent.Kind.DROP -> return
        }

        val canonicalRumorId = RumorContent.messageId(rumor)
        if (seenRumorRing.contains(canonicalRumorId)) return
        if (app.kyrn.services.ChatStore.tryGetInstance()?.isMessageDeleted(canonicalRumorId, owner = ownHex) == true) {
            seenRumorRing.record(canonicalRumorId)
            return
        }

        val convKey = "nostr_${senderPubkey.take(16)}"
        val conversationId = ContactStore.canonicalConversationId(convKey)
        val isStranger = RequestGate.blocksReceipt(senderPubkey, convKey, conversationId)
        AccountAliasRegistry.put(convKey, senderPubkey, persist = !isStranger)

        PqPrekeyRecheck.onAppMessage(
            application,
            senderPubkey,
            RequestGate.isExplicitlyAllowed(
                listOf(senderPubkey, convKey, conversationId).map { it.trim().lowercase() }
            )
        )

        val existing = ChatStateHub.privateMessages.value[conversationId].orEmpty()
        if (existing.any { it.id == canonicalRumorId }) {
            seenRumorRing.record(canonicalRumorId)
            return
        }

        val myNick = ChatStateHub.nickname.value
        val message = ChatMessage(
            id = canonicalRumorId,
            sender = FeedKeys.shortNpub(senderPubkey),
            content = displayText,
            timestamp = Date(rumor.createdAt * 1000L),
            isRelay = false,
            isPrivate = true,
            recipientNickname = myNick,
            senderPeerID = conversationId,
            senderNostrPubkey = senderPubkey,
            deliveryStatus = DeliveryStatus.Delivered(to = myNick.ifBlank { "Unknown" }, at = Date())
        )
        val suppressUnread = seenStore.hasBeenReadLocally(canonicalRumorId)
        val admitted = ChatStateHub.addPrivateMessageDurably(
            peerID = conversationId,
            msg = message,
            forceRead = suppressUnread
        )
        if (admitted) {
            seenRumorRing.record(canonicalRumorId)
        }
        if (admitted && !suppressUnread && !isStranger) {
            val senderDisplayName = FeedNetwork.profiles.value[senderPubkey]?.shownName
                ?: FeedKeys.shortNpub(senderPubkey)
            val preview = KyrnNotifier.buildPrivateMessagePreview(message)
            notifyPrivateMessage(conversationId, senderDisplayName, preview)
        }
    }

    private suspend fun handleKaspaPaymentRumor(
        rumor: NostrEvent,
        senderPubkey: String,
        payload: app.kyrn.kaspa.ChatPaymentTagPayload,
        ownerPubkeyHex: String,
        expectedEpoch: Long
    ) {
        if (clearEpoch.get() != expectedEpoch || FeedAccount.state.value.wiping) return
        if (!FeedAccount.state.value.loaded) runCatching { FeedAccount.ensureInit(application) }
        val ownerPubkey = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
        if (!ChatPaymentProtocol.isEligibleAccountPaymentRumor(
                geohash = ACCOUNT_DM_SCOPE,
                rumorKind = rumor.kind,
                rumorTags = rumor.tags,
                identityPubkeyHex = ownerPubkeyHex,
                activeAccountPubkeyHex = ownerPubkey
            )
        ) return
        val owner = ownerPubkey ?: return
        val writeGen = ChatPaymentStore.writeGeneration()

        val convKey = "nostr_${senderPubkey.take(16)}"
        val convId = ContactStore.canonicalConversationId(convKey)
        val isKnownPeer = isKnownPaymentPeer(owner, senderPubkey, convKey, convId)
        val senderDisplayName = FeedNetwork.profiles.value[senderPubkey]?.shownName
            ?: FeedKeys.shortNpub(senderPubkey)
        val ownAddr = withContext(Dispatchers.IO) {
            runCatching { FeedAccount.walletAddress(application) }.getOrNull()
        }

        val activeAfterSuspend = FeedAccount.state.value
        if (clearEpoch.get() != expectedEpoch ||
            activeAfterSuspend.wiping ||
            activeAfterSuspend.publicKeyHex?.trim()?.lowercase() != owner
        ) return

        AccountAliasRegistry.put(convKey, senderPubkey, persist = isKnownPeer)

        if (payload.isTipNotice) {
            val tipSeenKey = "tip_notice:$owner:${payload.txId.trim().lowercase()}"
            if (isKnownPeer &&
                !payload.kaspaSigHex.isNullOrBlank() &&
                ownAddr != null &&
                payload.address.equals(ownAddr, ignoreCase = true) &&
                recordTipNoticeSeen(tipSeenKey) &&
                !seenStore.hasDelivered(tipSeenKey)
            ) {
                seenStore.markDelivered(tipSeenKey)
                val amtText = KaspaUnit.plain(payload.amountSompi)
                val body = application.getString(R.string.p5_tip_notif_pending, amtText)
                runCatching {
                    notificationManager.showVerificationNotification(
                        title = senderDisplayName,
                        body = body,
                        peerID = null,
                        notificationId = KyrnNotifier.verificationNotificationId("tip:$senderPubkey")
                    )
                }
                withContext(Dispatchers.Main) {
                    ShellToast.show("$senderDisplayName · $body")
                }
            }
            return
        }

        val tombstoneKey = ChatPaymentStore.incomingTombstoneId(senderPubkey, payload.txId)
        if (app.kyrn.services.ChatStore.getInstance(application).isMessageDeleted(tombstoneKey, owner = owner)) {
            return
        }

        val relayVerified = ChatPaymentProtocol.verifyIncomingOfflineWithWitnesses(
            payload = payload,
            senderPubkeyHex = senderPubkey,
            recipientPubkeyHex = owner,
            ownWalletAddress = ownAddr
        ) != null
        val deviceOnline = runCatching { KaspaWalletGuard.isDeviceOnline(application) }.getOrDefault(false)
        val gatewayAccepted = ChatPaymentController.wasRecentlyAcceptedByGateway(payload.txId)
        val normTx = payload.txId.trim().lowercase()
        val upgraded = !payload.pendingOffline && ChatPaymentStore.entries.value.any {
            !it.outgoing &&
                it.matchesOwner(owner) &&
                it.txId == normTx &&
                it.peerPubkey.equals(senderPubkey, ignoreCase = true) &&
                it.pendingOffline &&
                !it.verifiedOnNetwork &&
                !it.relayRefuted
        }

        val isNew = ChatPaymentStore.recordIncoming(
            context = application,
            senderPubkey = senderPubkey,
            payload = payload,
            timestampMs = rumor.createdAt * 1000L,
            ownerPubkey = owner,
            verifiedByRelay = relayVerified,
            fromStranger = !isKnownPeer,
            expectedGeneration = writeGen
        )
        if (isNew && isKnownPeer && ChatStateHub.incrementUnreadPrivateChatNotice(convId)) {
            val amtText = KaspaUnit.plain(payload.amountSompi)
            val preview = when {
                ChatPaymentProtocol.targetsDifferentWallet(payload.address, ownAddr) ->
                    application.getString(R.string.p5_inbox_pay_other_wallet)
                payload.kaspaSigHex.isNullOrBlank() ->
                    application.getString(R.string.p5_inbox_pay_unverified)
                relayVerified ->
                    application.getString(R.string.p5_inbox_pay_received, amtText)
                payload.pendingOffline ->
                    application.getString(R.string.p5_chat_pay_notif_pending, amtText)
                else ->
                    application.getString(R.string.p5_chat_pay_notif_checking, amtText)
            }
            notifyPrivateMessage(convId, senderDisplayName, preview)
        }
        if (isKnownPeer && !payload.kaspaSigHex.isNullOrBlank()) {
            when {
                gatewayAccepted -> ChatPaymentController.wakeGatewayAcceptedVerification(application, payload.txId)
                !payload.pendingOffline -> {
                    if (relayVerified || upgraded) {
                        ChatPaymentController.clearFailedVerifyCooldownForTx(payload.txId)
                    }
                    ChatPaymentController.verifyIncomingEntry(
                        context = application,
                        senderPubkey = senderPubkey,
                        payload = payload,
                        ownerPubkey = owner,
                        allowRelayFallbackOnReachabilityError = relayVerified
                    )
                }
                deviceOnline -> ChatPaymentController.verifyIncomingEntry(
                    context = application,
                    senderPubkey = senderPubkey,
                    payload = payload,
                    ownerPubkey = owner,
                    allowRelayFallbackOnReachabilityError = false
                )
            }
        }
    }

    private suspend fun handleBasePaymentRumor(
        rumor: NostrEvent,
        senderPubkey: String,
        payload: BaseChatPaymentTagPayload,
        ownerPubkeyHex: String
    ) {
        if (payload.isTipNotice) return
        if (!FeedAccount.state.value.loaded) runCatching { FeedAccount.ensureInit(application) }
        if (BaseWalletRuntime.isWiping() || FeedAccount.state.value.wiping) return
        val ownerPubkey = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase() ?: return
        val writeGen = BaseChatPaymentStore.writeGeneration()
        if (!BaseChatPaymentProtocol.isEligibleAccountPaymentRumor(
                geohash = ACCOUNT_DM_SCOPE,
                rumorKind = rumor.kind,
                rumorTags = rumor.tags,
                identityPubkeyHex = ownerPubkeyHex,
                activeAccountPubkeyHex = ownerPubkey
            )
        ) return

        val tombstoneKey = BaseChatPaymentStore.incomingTombstoneId(senderPubkey, payload.txId)
        if (app.kyrn.services.ChatStore.getInstance(application).isMessageDeleted(tombstoneKey, owner = ownerPubkey)) {
            return
        }

        val messageId = runCatching { rumor.computeEventIdHex() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        val convKey = "nostr_${senderPubkey.take(16)}"
        val convId = ContactStore.canonicalConversationId(convKey)
        val isKnownPeer = isKnownPaymentPeer(ownerPubkey, senderPubkey, convKey, convId)
        AccountAliasRegistry.put(convKey, senderPubkey, persist = isKnownPeer)
        val isNew = BaseChatPaymentStore.recordIncomingBase(
            context = application,
            ownerPubkey = ownerPubkey,
            senderPubkey = senderPubkey,
            payload = payload,
            messageId = messageId,
            timestampMs = rumor.createdAt * 1000L,
            fromStranger = !isKnownPeer,
            expectedGeneration = writeGen
        )
        val stillCurrent = !BaseWalletRuntime.isWiping() &&
            !FeedAccount.state.value.wiping &&
            FeedAccount.state.value.publicKeyHex?.trim()?.lowercase() == ownerPubkey &&
            BaseChatPaymentStore.writeGeneration() == writeGen
        if (!stillCurrent) return

        if (isNew && isKnownPeer && ChatStateHub.incrementUnreadPrivateChatNotice(convId)) {
            val ownBase = withContext(Dispatchers.IO) {
                runCatching { BaseWalletRuntime.baseAddress(application) }.getOrNull()
            }
            val amountText = if (payload.asset == AssetId.USDC_BASE) {
                BaseWalletUiLogic.formatUsdcAmount(payload.amount)
            } else {
                BaseWalletUiLogic.formatEthAmount(payload.amount)
            }
            val preview = if (BaseChatPaymentProtocol.targetsDifferentWallet(payload.baseAddress, ownBase)) {
                application.getString(R.string.p5_chat_base_notif_other_wallet, amountText)
            } else {
                application.getString(R.string.p5_chat_base_notif_checking, amountText)
            }
            val senderDisplayName = FeedNetwork.profiles.value[senderPubkey]?.shownName
                ?: FeedKeys.shortNpub(senderPubkey)
            notifyPrivateMessage(convId, senderDisplayName, preview)
        }
        if (isKnownPeer) {
            BaseChatIncomingCheck.checkDue(application, ownerPubkey, senderPubkey)
        }
    }

    private fun isKnownPaymentPeer(
        ownerPubkey: String,
        senderPubkey: String,
        convKey: String,
        convId: String
    ): Boolean {
        ChatPaymentStore.load(application)
        BaseChatPaymentStore.load(application)
        if (InboxPrefs.accepted.value.isEmpty()) InboxPrefs.load(application)
        val follows = FeedNetwork.follows.value.ifEmpty {
            runCatching { FeedDatabase.getInstance(application).getFollows() }.getOrDefault(emptySet())
        }
        val myNick = ChatStateHub.nickname.value
        val chats = ChatStateHub.privateMessages.value
        val hasWritten = myNick.isNotEmpty() &&
            (chats[convId].orEmpty() + chats[convKey].orEmpty())
                .any { it.sender == myNick }
        val hasSentBase = BaseChatPaymentStore.hasOutgoingTo(ownerPubkey, senderPubkey)
        return !RequestGate.blocksReceipt(senderPubkey, convKey, convId) && (
            follows.any { it.equals(senderPubkey, ignoreCase = true) } ||
                InboxPrefs.accepted.value.any {
                    it.equals(senderPubkey, ignoreCase = true) ||
                        it.equals("acct:$senderPubkey", ignoreCase = true)
                } ||
                ChatPaymentStore.hasOutgoingTo(ownerPubkey, senderPubkey) ||
                hasSentBase ||
                hasWritten
            )
    }

    private fun notifyPrivateMessage(conversationId: String, senderNickname: String, preview: String) {
        val inBackground = isAppInBackgroundProvider()
        val activePeer = ChatStateHub.selectedPrivateChatPeer.value
        val hook = onPrivateMessageNotification
        if (hook != null) {
            hook(conversationId, senderNickname, preview, inBackground, activePeer)
            return
        }
        runCatching {
            notificationManager.setAppBackgroundState(inBackground)
            notificationManager.setCurrentPrivateChatPeer(activePeer)
            notificationManager.showPrivateMessageNotification(
                senderPeerID = conversationId,
                senderNickname = senderNickname,
                messageContent = preview
            )
        }
    }

    private fun recordTipNoticeSeen(txId: String): Boolean {
        val norm = txId.trim().lowercase()
        if (norm.isEmpty()) return false
        synchronized(notifiedTipLock) {
            if (!notifiedTipTxIds.add(norm)) return false
            if (notifiedTipTxIds.size > MAX_SEEN_TIP_NOTICES) {
                val it = notifiedTipTxIds.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
            return true
        }
    }
}

class OnlineDmService private constructor(
    private val context: Context
) {
    companion object {
        private const val TAG = "OnlineDmService"
        @Volatile internal var activeDmInboxSubId: String? = null
        private const val PENDING_ACCEPT_MAX = 256
        private const val PENDING_ACCEPT_TTL_MS = 10L * 60L * 1000L
        private const val EXTRA_RELAY_RELEASE_MS = 90_000L
        private const val GIFT_WRAP_LOOKBACK_MS = 172_800_000L

        @Volatile
        private var instance: OnlineDmService? = null

        fun getInstance(context: Context): OnlineDmService =
            instance ?: synchronized(this) {
                instance ?: OnlineDmService(context.applicationContext).also { instance = it }
            }

        private val _relayAccepted = MutableSharedFlow<String>(extraBufferCapacity = 64)
        val relayAccepted: SharedFlow<String> = _relayAccepted.asSharedFlow()

        private val pendingAccept = ConcurrentHashMap<String, Pair<String, Long>>()
        private val okListenerInstalled = AtomicBoolean(false)

        private fun watchAcceptance(pool: RelayPool, wrapId: String, messageId: String) {
            if (okListenerInstalled.compareAndSet(false, true)) {
                pool.addOkListener { _, eventId, accepted, _ ->
                    if (!accepted) return@addOkListener
                    val pending = pendingAccept.remove(eventId) ?: return@addOkListener
                    _relayAccepted.tryEmit(pending.first)
                }
            }
            val now = System.currentTimeMillis()
            if (pendingAccept.size >= PENDING_ACCEPT_MAX) {
                pendingAccept.entries.removeIf { now - it.value.second > PENDING_ACCEPT_TTL_MS }
                if (pendingAccept.size >= PENDING_ACCEPT_MAX) {
                    pendingAccept.keys.firstOrNull()?.let(pendingAccept::remove)
                }
            }
            pendingAccept[wrapId] = messageId to now
        }

        fun clearPendingAccept() {
            pendingAccept.clear()
        }

        private val runtimeScope = CoroutineScope(
            Dispatchers.IO + SupervisorJob() + CoroutineExceptionHandler { _, e ->
                Log.e(TAG, "OnlineDmService runtime error: ${e.javaClass.simpleName}")
            }
        )
        private val runtimeLock = Any()
        private val runtimeEpoch = AtomicLong(0L)

        @Volatile private var runtimeInitialized = false
        @Volatile private var uiAuthoritative = false
        @Volatile private var headlessFollows: Set<String>? = null
        private var initJob: Job? = null
        private var resetJob: Job? = null
        private lateinit var runtimeApp: Application
        private lateinit var dmHandler: OnlineDmHandler

        @Volatile
        private var armedRequestGateEpoch: Long = -1L

        fun hydrateAndArmRequestGate(app: Application, fromUi: Boolean = false, expectedEpoch: Long? = null) {
            if (expectedEpoch != null && runtimeEpoch.get() != expectedEpoch) return
            if (FeedAccount.state.value.wiping) return
            if (!fromUi) runCatching { FeedAccount.ensureInit(app) }
            runCatching { InboxPrefs.load(app) }
            runCatching { ChatPaymentStore.load(app) }
            runCatching { BaseChatPaymentStore.load(app) }
            val loadedDbFollows = if (!fromUi && !uiAuthoritative && headlessFollows == null && FeedNetwork.follows.value.isEmpty()) {
                runCatching { FeedDatabase.getInstance(app).getFollows() }.getOrDefault(emptySet())
            } else {
                null
            }
            synchronized(runtimeLock) {
                if (expectedEpoch != null && runtimeEpoch.get() != expectedEpoch) return
                if (FeedAccount.state.value.wiping) return
                if (fromUi) {
                    uiAuthoritative = true
                    headlessFollows = emptySet()
                } else if (!uiAuthoritative && headlessFollows == null && loadedDbFollows != null) {
                    headlessFollows = loadedDbFollows
                }
                RequestGate.setLiveAllowPredicate { ids ->
                    if (RequestGate.isExplicitlyAllowed(ids)) return@setLiveAllowPredicate true
                    val liveFollows = FeedNetwork.follows.value
                    val follows = if (liveFollows.isNotEmpty()) {
                        if (headlessFollows?.isNotEmpty() == true) headlessFollows = emptySet()
                        liveFollows
                    } else {
                        if (uiAuthoritative) emptySet() else headlessFollows.orEmpty()
                    }
                    val accepted = InboxPrefs.accepted.value
                    val ownPub = FeedAccount.state.value.publicKeyHex.orEmpty()
                    ids.any { id ->
                        follows.any { it.equals(id, ignoreCase = true) } ||
                            accepted.any { it.equals(id, ignoreCase = true) || it.equals("acct:$id", ignoreCase = true) } ||
                            (ownPub.isNotEmpty() && (ChatPaymentStore.hasOutgoingTo(ownPub, id) || BaseChatPaymentStore.hasOutgoingTo(ownPub, id)))
                    }
                }
                armedRequestGateEpoch = runtimeEpoch.get()
            }
        }

        fun initialize(app: Application) {
            val epoch: Long
            synchronized(runtimeLock) {
                if (runtimeInitialized) return
                runtimeApp = app
                dmHandler = buildHeadlessHandler(app)
                epoch = runtimeEpoch.incrementAndGet()
                runtimeInitialized = true
                initJob = runtimeScope.launch {
                    hydrateAndArmRequestGate(app, fromUi = false, expectedEpoch = epoch)
                    if (runtimeEpoch.get() != epoch) return@launch
                    val pool = RelayPool.getInstance(app)
                    pool.connect()
                    subscribeAccountDm(app, pool)
                }
            }
        }

        fun resetSubscriptions() {
            val epoch: Long
            synchronized(runtimeLock) {
                if (!runtimeInitialized) return
                initJob?.cancel()
                resetJob?.cancel()
                headlessFollows = emptySet()
                epoch = runtimeEpoch.incrementAndGet()
                val pool = RelayPool.getInstance(runtimeApp)
                pool.unsubscribeOwner(RelayPool.OWNER_BACKGROUND)
                resetJob = runtimeScope.launch {
                    delay(100)
                    if (runtimeEpoch.get() != epoch) return@launch
                    hydrateAndArmRequestGate(runtimeApp, fromUi = false, expectedEpoch = epoch)
                    if (runtimeEpoch.get() != epoch) return@launch
                    subscribeAccountDm(runtimeApp, pool)
                }
            }
        }

        fun clearState() {
            synchronized(runtimeLock) {
                runtimeEpoch.incrementAndGet()
                initJob?.cancel()
                resetJob?.cancel()
                initJob = null
                resetJob = null
                uiAuthoritative = false
                headlessFollows = emptySet()
                activeDmInboxSubId = null
                armedRequestGateEpoch = -1L
                RequestGate.clear()
                if (runtimeInitialized) {
                    runCatching { dmHandler.cancelPendingAndReset() }
                    runCatching { RelayPool.getInstance(runtimeApp).unsubscribeOwner(RelayPool.OWNER_BACKGROUND) }
                }
            }
        }

        fun onGatewayAccountDm(app: Application, event: NostrEvent): Boolean {
            if (FeedAccount.state.value.wiping) return false
            initialize(app)
            val epoch = synchronized(runtimeLock) { runtimeEpoch.get() }
            if (armedRequestGateEpoch != epoch) {
                hydrateAndArmRequestGate(app, fromUi = false, expectedEpoch = epoch)
            }
            if (runtimeEpoch.get() != epoch || FeedAccount.state.value.wiping) return false
            val ownerPubkeyHex = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                ?.takeIf { it.isNotEmpty() } ?: return false
            dmHandler.onGiftWrap(
                giftWrap = event,
                ownerPubkeyHex = ownerPubkeyHex,
                signerProvider = {
                    val state = FeedAccount.state.value
                    val currentPub = state.publicKeyHex?.trim()?.lowercase()
                    if (state.wiping || currentPub != ownerPubkeyHex) null
                    else NostrIdentityBridge.currentEventSigner(app)
                },
                relayUrl = "gateway"
            )
            return true
        }

        private fun subscribeAccountDm(app: Application, pool: RelayPool) {
            runCatching { FeedAccount.ensureInit(app) }
            val ownerPubkeyHex = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                ?.takeIf { it.isNotEmpty() } ?: return
            val filter = NostrFilter.giftWrapsFor(
                pubkey = ownerPubkeyHex,
                since = System.currentTimeMillis() - GIFT_WRAP_LOOKBACK_MS
            )
            val subId = "dm-" + java.util.UUID.randomUUID().toString().replace("-", "").take(24)
            activeDmInboxSubId = subId
            pool.subscribe(
                filter = filter,
                id = subId,
                handler = { _ -> Unit },
                owner = RelayPool.OWNER_BACKGROUND,
                observeOnly = true,
                ownRelaysOnly = true,
                onRelayEvent = { relayUrl, event ->
                    val activePub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                    if (activePub != ownerPubkeyHex) return@subscribe
                    dmHandler.onGiftWrap(
                        giftWrap = event,
                        ownerPubkeyHex = ownerPubkeyHex,
                        signerProvider = {
                            val currentPub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                            if (currentPub != ownerPubkeyHex) null
                            else NostrIdentityBridge.currentEventSigner(app)
                        },
                        relayUrl = relayUrl
                    )
                }
            )
        }

        private fun buildHeadlessHandler(app: Application): OnlineDmHandler {
            val handlerScope = CoroutineScope(
                runtimeScope.coroutineContext + Dispatchers.IO.limitedParallelism(1)
            )
            BlockedPeerStore.load(app.applicationContext)
            if (ChatStateHub.nickname.value.isBlank()) {
                ChatStateHub.setNickname(BlockedPeerStore.loadNickname(app.applicationContext))
            }

            return OnlineDmHandler(
                application = app,
                scope = handlerScope,
                onBeforeBlockCheck = {
                    BlockedPeerStore.load(app.applicationContext)
                }
            )
        }
    }

    var senderPeerID: String = ""
    val myPeerID: String get() = senderPeerID

    private val wipeEpoch = AtomicLong(0L)
    private val wipeLock = Any()
    private val sendScope = CoroutineScope(
        Dispatchers.IO + SupervisorJob() + CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "OnlineDmService send error: ${e.javaClass.simpleName}")
        }
    )

    fun clearAll() {
        synchronized(wipeLock) {
            wipeEpoch.incrementAndGet()
            sendScope.coroutineContext[Job]?.children?.forEach { it.cancel() }
            clearPendingAccept()
        }
    }

    fun sendPrivateMessage(
        content: String,
        to: String,
        recipientNickname: String,
        messageID: String
    ) {
        val recipientPubkey = resolveNostrPublicKey(to) ?: return
        val recipientHex = ContactStore.nostrPubkeyHex(recipientPubkey) ?: return
        sendAccountPrivateMessage(content = content, toRecipientHex = recipientHex, messageID = messageID)
    }

    fun sendAccountPrivateMessage(
        content: String,
        toRecipientHex: String,
        messageID: String
    ) {
        val epoch = wipeEpoch.get()
        val recipientHex = toRecipientHex.trim().lowercase()
        if (recipientHex.isEmpty()) return
        val targetConvId = ContactStore.canonicalConversationId("nostr_${recipientHex.take(16)}")

        sendScope.launch {
            var fromSigner: NostrEventSigner? = null
            try {
                if (wipeEpoch.get() != epoch) return@launch
                val app = context.applicationContext
                fromSigner = runCatching { NostrIdentityBridge.currentEventSigner(app) }.getOrNull() ?: return@launch
                val ownerPubkeyHex = fromSigner.pubkeyHex.trim().lowercase()
                val pool = RelayPool.getInstance(app)
                val entry = DmRecipients.entryForSend(app, recipientHex, allowFetch = pool.isConnected.value)

                val giftWraps = fromSigner.use { signer ->
                    fromSigner = null
                    if (wipeEpoch.get() != epoch) return@use null
                    val activePub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                    if (FeedAccount.state.value.loaded && activePub != ownerPubkeyHex) return@use null
                    Nip17Cipher.createPrivateMessage(
                        content = content,
                        recipientPubkey = recipientHex,
                        senderSigner = signer,
                        wrapKeys = DmWrapKeys.forSender(app, signer.pubkeyHex)
                    )
                } ?: return@launch

                if (wipeEpoch.get() != epoch) return@launch

                val poolRelays = pool.choosePoolRelays()
                val targets = Nip17InboxRelays.sendTargets(entry.kind, entry.inboxRelays, poolRelays)
                val defaultNormalized = RelayPool.defaultRelays().mapNotNull(RelayUrlRule::normalize).toSet()
                val extra = targets.filter { it !in defaultNormalized }

                ConnectionAdvisor.onWaitStarted(ConnectionAdvisor.Lane.MESSAGES) {
                    RelayPool.getInstance(app).resetAllConnections()
                }
                val submitted = synchronized(wipeLock) {
                    val activePub = FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                    val ownerMatches = !FeedAccount.state.value.loaded || activePub == ownerPubkeyHex
                    if (wipeEpoch.get() != epoch || !ownerMatches) {
                        false
                    } else {
                        if (extra.isNotEmpty()) pool.connectToRelays(extra)
                        giftWraps.forEach { event ->
                            RelayPool.registerPendingGiftWrap(event.id)
                            watchAcceptance(pool, event.id, messageID)
                            FeedNetwork.enqueueExternalOutboxEvent(app, event)
                            if (event.tags.any {
                                    it.size >= 2 && it[0] == "p" && it[1].equals(recipientHex, ignoreCase = true)
                                }
                            ) {
                                runCatching {
                                    LinkServiceHolder.enqueueGiftWrapForOwnerLocked(
                                        context = app,
                                        expectedOwnerPubkey = ownerPubkeyHex,
                                        peerPubkeyHex = recipientHex,
                                        wrap = event,
                                        isOnline = pool.isConnected.value
                                    )
                                }
                            }
                            pool.sendEvent(event, targets)
                        }
                        true
                    }
                }
                if (submitted && extra.isNotEmpty()) {
                    sendScope.launch {
                        delay(EXTRA_RELAY_RELEASE_MS)
                        pool.releaseRelays(extra)
                    }
                }
            } catch (_: PqKeyUnusableException) {
                runCatching { fromSigner?.close() }
                markUnusableKeyFailure(messageID, targetConvId)
            } catch (_: IOException) {
                runCatching { fromSigner?.close() }
                ConnectionAdvisor.recordFailure(ConnectionAdvisor.Lane.MESSAGES) {
                    RelayPool.getInstance(context.applicationContext).resetAllConnections()
                }
            } catch (e: Exception) {
                runCatching { fromSigner?.close() }
                Log.e(TAG, "Failed to send account DM: ${e.javaClass.simpleName}")
            } finally {
                runCatching { fromSigner?.close() }
            }
        }
    }

    fun sendReadReceipt(originalMessageID: String, to: String) = Unit
    fun sendDeliveryAck(messageID: String, to: String) = Unit
    fun sendAccountDeliveryAck(messageID: String, toRecipientHex: String, fromIdentity: NostrIdentity) = Unit
    fun sendAccountReadReceipt(messageID: String, toRecipientHex: String, fromIdentity: NostrIdentity) = Unit
    fun sendFavoriteNotification(to: String, isFavorite: Boolean) = Unit

    internal fun resolveNostrPublicKeyForTest(peerID: String): String? = resolveNostrPublicKey(peerID)

    private fun resolveNostrPublicKey(peerID: String): String? {
        return try {
            ContactStore.resolve(peerID).nostrPubkey
        } catch (_: Exception) {
            null
        }
    }

    private fun markUnusableKeyFailure(messageID: String, conversationID: String) {
        DmSendFailures.record(messageID)
        runCatching { ChatStateHub.updatePrivateMessageStatus(messageID, DmSendFailures.status(), conversationID) }
        Log.w(TAG, "Private message not sent: recipient PQ key unusable (fail closed)")
    }
}
