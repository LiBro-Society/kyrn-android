package com.bitchat.android.nostr

import android.app.Application
import android.util.Log
import com.bitchat.android.favorites.FavoriteControlMessage
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.model.BitchatFilePacket
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.DeliveryStatus
import com.bitchat.android.model.NoisePayload
import com.bitchat.android.model.NoisePayloadType
import com.bitchat.android.model.PrivateMessagePacket
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.services.ContactDirectory
import com.bitchat.android.services.ContactIdentityResolver
import com.bitchat.android.services.SeenMessageStore
import com.bitchat.android.ui.ChatState
import com.bitchat.android.ui.PrivateChatManager
import com.bitchat.android.ui.PrivateMessageOrigin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date

class NostrDirectMessageHandler(
    private val application: Application,
    private val state: ChatState,
    private val privateChatManager: PrivateChatManager,
    private val updateDeliveryStatus: (String, DeliveryStatus) -> Unit,
    private val scope: CoroutineScope,
    private val repo: GeohashRepository,
    private val dataManager: com.bitchat.android.ui.DataManager,
    private val seenStoreProvider: () -> SeenMessageStore = {
        SeenMessageStore.getInstance(application)
    }
) {
    companion object { private const val TAG = "NostrDirectMessageHandler" }

    private val seenStore by lazy(seenStoreProvider)
    private val paymentNotificationManager by lazy {
        com.bitchat.android.ui.NotificationManager(
            application,
            androidx.core.app.NotificationManagerCompat.from(application)
        )
    }

    // Simple event deduplication
    private val processedIds = ArrayDeque<String>()
    private val seen = HashSet<String>()
    private val max = 2000
    private val notifiedTipLock = Any()
    private val notifiedTipTxIds = LinkedHashSet<String>()

    private fun recordTipNoticeSeen(txId: String): Boolean {
        val norm = txId.trim().lowercase()
        if (norm.isEmpty()) return false
        synchronized(notifiedTipLock) {
            if (!notifiedTipTxIds.add(norm)) return false
            if (notifiedTipTxIds.size > 256) {
                val iter = notifiedTipTxIds.iterator()
                if (iter.hasNext()) {
                    iter.next()
                    iter.remove()
                }
            }
            return true
        }
    }

    private fun dedupe(id: String): Boolean {
        if (seen.contains(id)) return true
        seen.add(id)
        processedIds.addLast(id)
        if (processedIds.size > max) {
            val old = processedIds.removeFirst()
            seen.remove(old)
        }
        return false
    }

    fun onGiftWrap(giftWrap: NostrEvent, geohash: String, identity: NostrIdentity) {
        scope.launch {
            try {
                if (dedupe(giftWrap.id)) return@launch

                val messageAge = System.currentTimeMillis() / 1000 - giftWrap.createdAt
                if (messageAge > 173700) return@launch // 48 hours + 15 mins

                val rumor = NostrProtocol.decryptPrivateMessageRumor(giftWrap, identity)
                if (rumor == null) {
                    Log.w(TAG, "Failed to decrypt Nostr message")
                    return@launch
                }

                val content = rumor.content
                val senderPubkey = rumor.pubkey.lowercase()
                val rumorTimestamp = rumor.createdAt

                // If sender is blocked for geohash contexts, drop any events from this pubkey
                // Applies to both geohash DMs (geohash != "") and account DMs (geohash == "")
                if (dataManager.isGeohashUserBlocked(senderPubkey)) return@launch

                // NIP-17 Kaspa payment DM (account-only kind 14 rumor addressed to active account).
                val paymentPayload = com.bitchat.android.kaspa.ChatPaymentProtocol.parseRumorTags(rumor.tags)
                if (paymentPayload != null) {
                    if (!com.bitchat.android.feed.FeedAccount.state.value.loaded) {
                        runCatching { com.bitchat.android.feed.FeedAccount.ensureInit(application) }
                    }
                    val activeOwner = com.bitchat.android.feed.FeedAccount.state.value.publicKeyHex?.trim()?.lowercase()
                    if (!com.bitchat.android.kaspa.ChatPaymentProtocol.isEligibleAccountPaymentRumor(
                            geohash = geohash,
                            rumorKind = rumor.kind,
                            rumorTags = rumor.tags,
                            identityPubkeyHex = identity.publicKeyHex,
                            activeAccountPubkeyHex = activeOwner
                        )
                    ) {
                        return@launch
                    }
                    val ownerPubkey = activeOwner!!
                    val convKey = "nostr_${senderPubkey.take(16)}"
                    val convId = ContactDirectory.canonicalConversationId(convKey)
                    repo.putNostrKeyMapping(convKey, senderPubkey)
                    com.bitchat.android.nostr.GeohashAliasRegistry.put(convKey, senderPubkey)
                    com.bitchat.android.shell.ChatPaymentStore.load(application)
                    if (com.bitchat.android.shell.InboxPrefs.accepted.value.isEmpty()) {
                        com.bitchat.android.shell.InboxPrefs.load(application)
                    }
                    // Do not hit Kaspa REST or show spam notifications for unaccepted strangers.
                    val follows = com.bitchat.android.feed.FeedNetwork.follows.value.ifEmpty {
                        runCatching { com.bitchat.android.feed.FeedDatabase.getInstance(application).getFollows() }
                            .getOrDefault(emptySet())
                    }
                    val myNick = state.getNicknameValue().orEmpty()
                    val hasWritten = myNick.isNotEmpty() &&
                        (state.getPrivateChatsValue()[convId].orEmpty() + state.getPrivateChatsValue()[convKey].orEmpty())
                            .any { it.sender == myNick }
                    val isKnownPeer = !com.bitchat.android.services.RequestGate.blocksReceipt(senderPubkey, convKey, convId) && (
                        follows.any { it.equals(senderPubkey, ignoreCase = true) } ||
                            com.bitchat.android.shell.InboxPrefs.accepted.value.any {
                                it.equals(senderPubkey, ignoreCase = true) ||
                                    it.equals("acct:$senderPubkey", ignoreCase = true)
                            } ||
                            com.bitchat.android.shell.ChatPaymentStore.hasOutgoingTo(ownerPubkey, senderPubkey) ||
                            hasWritten
                        )
                    val senderDisplayName = com.bitchat.android.feed.FeedNetwork.profiles.value[senderPubkey]?.shownName
                        ?: repo.displayNameForNostrPubkeyUI(senderPubkey).takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
                        ?: com.bitchat.android.feed.FeedKeys.shortNpub(senderPubkey)
                    val ownAddr = withContext(Dispatchers.IO) {
                        runCatching { com.bitchat.android.feed.FeedAccount.walletAddress(application) }.getOrNull()
                    }

                    // Post/profile tip notice (BLE-only): strictly known peers targeting this wallet;
                    // never clutters 1-on-1 DM cards, never credits unverified balance, and deduplicates
                    // persistently across restarts.
                    if (paymentPayload.isTipNotice) {
                        val tipSeenKey = "tip_notice:$ownerPubkey:${paymentPayload.txId.trim().lowercase()}"
                        if (isKnownPeer &&
                            !paymentPayload.kaspaSigHex.isNullOrBlank() &&
                            ownAddr != null &&
                            paymentPayload.address.equals(ownAddr, ignoreCase = true) &&
                            recordTipNoticeSeen(tipSeenKey) &&
                            !seenStore.hasDelivered(tipSeenKey)
                        ) {
                            seenStore.markDelivered(tipSeenKey)
                            val amtText = com.bitchat.android.kaspa.core.KaspaUnit.plain(paymentPayload.amountSompi)
                            val body = application.getString(com.bitchat.android.R.string.p5_tip_notif_pending, amtText)
                            runCatching {
                                paymentNotificationManager.showVerificationNotification(
                                    title = senderDisplayName,
                                    body = body,
                                    peerID = null,
                                    notificationId = "tip:$senderPubkey".hashCode()
                                )
                            }
                            withContext(Dispatchers.Main) {
                                com.bitchat.android.shell.ShellToast.show("$senderDisplayName · $body")
                            }
                        }
                        return@launch
                    }

                    val relayQuorum = com.bitchat.android.kaspa.ChatPaymentProtocol.verifyIncomingOfflineWithWitnesses(
                        payload = paymentPayload,
                        senderPubkeyHex = senderPubkey,
                        recipientPubkeyHex = ownerPubkey,
                        ownWalletAddress = ownAddr
                    )
                    val relayVerified = relayQuorum != null
                    val deviceOnline = runCatching {
                        com.bitchat.android.kaspa.KaspaWalletGuard.isDeviceOnline(application)
                    }.getOrDefault(false)
                    val gatewayAlreadyAccepted = com.bitchat.android.shell.ChatPaymentController
                        .wasRecentlyAcceptedByGateway(paymentPayload.txId)
                    val normPayloadTx = paymentPayload.txId.trim().lowercase()
                    val upgradedFromPendingOffline = !paymentPayload.pendingOffline &&
                        com.bitchat.android.shell.ChatPaymentStore.entries.value.any {
                            !it.outgoing &&
                                it.matchesOwner(ownerPubkey) &&
                                it.txId == normPayloadTx &&
                                it.peerPubkey.equals(senderPubkey, ignoreCase = true) &&
                                it.pendingOffline &&
                                !it.verifiedOnNetwork &&
                                !it.relayRefuted
                        }
                    // Persist valid BIP-340 witness attestation immediately even when online so
                    // api.kaspa.org indexer lag or an in-flight pending check never regresses the
                    // card to "Unverified"; direct Kaspa verification still runs immediately below.
                    val persistRelayVerifiedImmediately = relayVerified
                    val isNewPayment = com.bitchat.android.shell.ChatPaymentStore.recordIncoming(
                        context = application,
                        senderPubkey = senderPubkey,
                        payload = paymentPayload,
                        timestampMs = rumorTimestamp * 1000L,
                        ownerPubkey = ownerPubkey,
                        verifiedByRelay = persistRelayVerifiedImmediately
                    )
                    if (isNewPayment && isKnownPeer) {
                        val markedUnread = com.bitchat.android.services.AppStateStore.incrementUnreadPrivateChatNotice(convId)
                        if (markedUnread) {
                            val amtText = com.bitchat.android.kaspa.core.KaspaUnit.plain(paymentPayload.amountSompi)
                            val preview = when {
                                com.bitchat.android.kaspa.ChatPaymentProtocol.targetsDifferentWallet(paymentPayload.address, ownAddr) ->
                                    application.getString(com.bitchat.android.R.string.p5_inbox_pay_other_wallet)
                                paymentPayload.kaspaSigHex.isNullOrBlank() ->
                                    application.getString(com.bitchat.android.R.string.p5_inbox_pay_unverified)
                                persistRelayVerifiedImmediately ->
                                    application.getString(com.bitchat.android.R.string.p5_inbox_pay_received, amtText)
                                paymentPayload.pendingOffline ->
                                    application.getString(com.bitchat.android.R.string.p5_chat_pay_notif_pending, amtText)
                                else ->
                                    application.getString(com.bitchat.android.R.string.p5_chat_pay_notif_checking, amtText)
                            }
                            runCatching {
                                paymentNotificationManager.showPrivateMessageNotification(
                                    senderPeerID = convId,
                                    senderNickname = senderDisplayName,
                                    messageContent = preview
                                )
                            }
                        }
                    }
                    if (isKnownPeer && !paymentPayload.kaspaSigHex.isNullOrBlank()) {
                        if (gatewayAlreadyAccepted) {
                            com.bitchat.android.shell.ChatPaymentController.wakeGatewayAcceptedVerification(
                                context = application,
                                txId = paymentPayload.txId
                            )
                        } else if (!paymentPayload.pendingOffline) {
                            if (relayVerified || upgradedFromPendingOffline) {
                                com.bitchat.android.shell.ChatPaymentController.clearFailedVerifyCooldownForTx(paymentPayload.txId)
                            }
                            com.bitchat.android.shell.ChatPaymentController.verifyIncomingEntry(
                                context = application,
                                senderPubkey = senderPubkey,
                                payload = paymentPayload,
                                ownerPubkey = ownerPubkey,
                                allowRelayFallbackOnReachabilityError = relayVerified
                            )
                        } else if (deviceOnline) {
                            com.bitchat.android.shell.ChatPaymentController.verifyIncomingEntry(
                                context = application,
                                senderPubkey = senderPubkey,
                                payload = paymentPayload,
                                ownerPubkey = ownerPubkey,
                                allowRelayFallbackOnReachabilityError = false
                            )
                        }
                    }
                    return@launch
                }

                // Private E2E Circles: route account-only kind-14 multi-recipient rumors (3..15 participants,
                // no kaspa_txid) to CircleService and return early so they never leak into 1-on-1 DMs.
                val activeOwnerForCircle = com.bitchat.android.feed.FeedAccount.state.value.publicKeyHex
                    ?.trim()
                    ?.lowercase()
                if (com.bitchat.android.circles.CircleProtocol.isEligibleCircleRumor(
                        geohash = geohash,
                        rumor = rumor,
                        identityPubkeyHex = identity.publicKeyHex,
                        activeAccountPubkeyHex = activeOwnerForCircle
                    )
                ) {
                    com.bitchat.android.circles.CircleService.onIncomingRumor(
                        context = application,
                        geohash = geohash,
                        rumor = rumor,
                        identityPubkeyHex = identity.publicKeyHex,
                        activeAccountPubkeyHex = activeOwnerForCircle
                    )
                    return@launch
                }

                if (!content.startsWith("bitchat1:")) return@launch

                val base64Content = content.removePrefix("bitchat1:")
                val packetData = base64URLDecode(base64Content) ?: return@launch
                val packet = BitchatPacket.fromBinaryData(packetData) ?: return@launch

                if (packet.type != com.bitchat.android.protocol.MessageType.NOISE_ENCRYPTED.value) return@launch

                val noisePayload = NoisePayload.decode(packet.payload) ?: return@launch
                val messageTimestamp = Date(rumorTimestamp * 1000L)
                val convKey = "nostr_${senderPubkey.take(16)}"
                repo.putNostrKeyMapping(convKey, senderPubkey)
                com.bitchat.android.nostr.GeohashAliasRegistry.put(convKey, senderPubkey)
                if (geohash.isNotEmpty()) {
                    // Remember which geohash this conversation belongs to so we can subscribe on-demand
                    repo.setConversationGeohash(convKey, geohash)
                    GeohashConversationRegistry.set(convKey, geohash)
                }

                // Ensure sender appears in geohash people list even if they haven't posted publicly yet
                if (geohash.isNotEmpty()) {
                    // Cache a best-effort nickname and mark as participant
                    val cached = repo.getCachedNickname(senderPubkey)
                    if (cached == null) {
                        val base = repo.displayNameForNostrPubkeyUI(senderPubkey).substringBefore("#")
                        repo.cacheNickname(senderPubkey, base)
                    }
                    repo.updateParticipant(geohash, senderPubkey, messageTimestamp)
                }

                val senderNickname = repo.displayNameForNostrPubkeyUI(senderPubkey)
                val conversationID = ContactDirectory.canonicalConversationId(convKey)

                processNoisePayload(noisePayload, conversationID, senderNickname, messageTimestamp, senderPubkey, identity)

            } catch (e: Exception) {
                Log.e(TAG, "onGiftWrap error: ${e.message}")
            }
        }
    }

    private suspend fun processNoisePayload(
        payload: NoisePayload,
        conversationID: String,
        senderNickname: String,
        timestamp: Date,
        senderPubkey: String,
        recipientIdentity: NostrIdentity
    ) {
        when (payload.type) {
            NoisePayloadType.PRIVATE_MESSAGE -> {
                val pm = PrivateMessagePacket.decode(payload.data) ?: return
                val existingMessages = state.getPrivateChatsValue()[conversationID] ?: emptyList()
                if (existingMessages.any { it.id == pm.messageID }) return

                val favoriteControl = FavoriteControlMessage.parse(pm.content)
                if (favoriteControl != null) {
                    val admitted = handleFavoriteControl(
                        favoriteControl,
                        conversationID,
                        senderNickname,
                        timestamp,
                        senderPubkey
                    )
                    if (!admitted) return
                    if (!seenStore.hasDelivered(pm.messageID)) {
                        val nostrTransport = NostrTransport.getInstance(application)
                        nostrTransport.sendDeliveryAckGeohash(pm.messageID, senderPubkey, recipientIdentity)
                        seenStore.markDelivered(pm.messageID)
                    }
                    return
                }

                val message = BitchatMessage(
                    id = pm.messageID,
                    sender = senderNickname,
                    content = pm.content,
                    timestamp = timestamp,
                    isRelay = false,
                    isPrivate = true,
                    recipientNickname = state.getNicknameValue(),
                    senderPeerID = conversationID,
                    senderNostrPubkey = senderPubkey,
                    deliveryStatus = DeliveryStatus.Delivered(to = state.getNicknameValue() ?: "Unknown", at = Date())
                )

                val isViewing = state.getSelectedPrivateChatPeerValue() == conversationID
                val suppressUnread = seenStore.hasBeenReadLocally(pm.messageID)

                val admitted = withContext(Dispatchers.Main) {
                    privateChatManager.handleIncomingPrivateMessageDurably(
                        message = message,
                        suppressUnread = suppressUnread,
                        origin = PrivateMessageOrigin.NOSTR
                    )
                }
                if (!admitted) return

                if (!seenStore.hasDelivered(pm.messageID)) {
                    val nostrTransport = NostrTransport.getInstance(application)
                    nostrTransport.sendDeliveryAckGeohash(pm.messageID, senderPubkey, recipientIdentity)
                    seenStore.markDelivered(pm.messageID)
                }

                if (isViewing && !suppressUnread && !com.bitchat.android.services.RequestGate.blocksReceipt(senderPubkey)) {
                    val nostrTransport = NostrTransport.getInstance(application)
                    nostrTransport.sendReadReceiptGeohash(pm.messageID, senderPubkey, recipientIdentity)
                    seenStore.markReadLocally(pm.messageID)
                    seenStore.markReadReceiptSent(pm.messageID)
                }
            }
            NoisePayloadType.DELIVERED -> {
                val messageId = String(payload.data, Charsets.UTF_8)
                withContext(Dispatchers.Main) {
                    updateDeliveryStatus(
                        messageId,
                        DeliveryStatus.Delivered(conversationID, Date())
                    )
                }
            }
            NoisePayloadType.READ_RECEIPT -> {
                val messageId = String(payload.data, Charsets.UTF_8)
                withContext(Dispatchers.Main) {
                    updateDeliveryStatus(
                        messageId,
                        DeliveryStatus.Read(conversationID, Date())
                    )
                }
            }
            NoisePayloadType.FILE_TRANSFER -> {
                // Properly handle encrypted file transfer
                val file = BitchatFilePacket.decode(payload.data)
                if (file != null) {
                    val uniqueMsgId = java.util.UUID.randomUUID().toString().uppercase()
                    val savedPath = com.bitchat.android.features.file.FileUtils.saveIncomingFile(application, file)
                    val message = BitchatMessage(
                        id = uniqueMsgId,
                        sender = senderNickname,
                        content = savedPath,
                        type = com.bitchat.android.features.file.FileUtils.messageTypeForMime(file.mimeType),
                        timestamp = timestamp,
                        isRelay = false,
                        isPrivate = true,
                        recipientNickname = state.getNicknameValue(),
                        senderPeerID = conversationID,
                        senderNostrPubkey = senderPubkey
                    )
                    Log.d(TAG, "📄 Saved Nostr encrypted incoming file to $savedPath (msgId=$uniqueMsgId)")
                    val admitted = withContext(Dispatchers.Main) {
                        privateChatManager.handleIncomingPrivateMessageDurably(
                            message = message,
                            suppressUnread = false,
                            origin = PrivateMessageOrigin.NOSTR
                        )
                    }
                    if (!admitted) {
                        com.bitchat.android.features.file.FileUtils.deleteStoredMediaPaths(
                            application,
                            listOf(savedPath)
                        )
                    }
                } else {
                    Log.w(TAG, "Failed to decode Nostr file transfer from $conversationID")
                }
            }
            NoisePayloadType.VERIFY_CHALLENGE,
            NoisePayloadType.VERIFY_RESPONSE,
            NoisePayloadType.VOICE_FRAME,
            NoisePayloadType.PEER_STATE,
            NoisePayloadType.KASPA_PAYMENT_HANDOFF,
            NoisePayloadType.KASPA_PAYMENT_RESULT -> Unit // Local single-hop mesh only.
        }
    }

    private suspend fun handleFavoriteControl(
        control: FavoriteControlMessage,
        conversationID: String,
        senderNickname: String,
        timestamp: Date,
        senderPubkey: String
    ): Boolean {
        return try {
            val claimedHex = control.npub?.let { ContactIdentityResolver.nostrPubkeyHex(it) }
            if (control.npub != null && (claimedHex == null || !claimedHex.equals(senderPubkey, ignoreCase = true))) {
                Log.w(TAG, "Ignoring favorite notification with mismatched claimed npub from ${senderPubkey.take(16)}...")
                return false
            }
            val senderNpub = ContactIdentityResolver.npubFromHex(senderPubkey)
            val noiseKey = FavoritesPersistenceService.shared.findNoiseKey(senderPubkey)

            if (noiseKey == null) {
                Log.w(TAG, "Favorite notification from Nostr sender without verified Noise key: ${senderPubkey.take(16)}...")
                return false
            }

            FavoritesPersistenceService.shared.updatePeerFavoritedUs(noiseKey, control.isFavorite)
            senderNpub?.let { FavoritesPersistenceService.shared.updateNostrPublicKey(noiseKey, it) }
            val targetConversationID = ContactDirectory.canonicalConversationId(conversationID)

            val relationship = FavoritesPersistenceService.shared.getFavoriteStatus(noiseKey)
            val displayName = relationship
                ?.peerNickname
                ?.takeUnless { it.equals("Unknown", ignoreCase = true) }
                ?: senderNickname
            val guidance = if (control.isFavorite) {
                if (relationship?.isFavorite == true) {
                    " - mutual! You can continue DMs via Nostr when out of mesh."
                } else {
                    " - favorite back to continue DMs later."
                }
            } else {
                ". DMs over Nostr will pause unless you both favorite again."
            }
            val action = if (control.isFavorite) "favorited" else "unfavorited"
            val systemMessage = BitchatMessage(
                sender = "system",
                content = "$displayName $action you$guidance",
                timestamp = timestamp,
                isRelay = false,
                isPrivate = true,
                senderPeerID = targetConversationID
            )

            withContext(Dispatchers.Main) {
                privateChatManager.handleIncomingPrivateMessageDurably(
                    message = systemMessage,
                    suppressUnread = true,
                    origin = PrivateMessageOrigin.NOSTR
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to handle Nostr favorite notification: ${e.message}")
            false
        }
    }

    private fun base64URLDecode(input: String): ByteArray? {
        return try {
            val padded = input.replace("-", "+")
                .replace("_", "/")
                .let { str ->
                    val padding = (4 - str.length % 4) % 4
                    str + "=".repeat(padding)
                }
            android.util.Base64.decode(padded, android.util.Base64.DEFAULT)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decode base64url: ${e.message}")
            null
        }
    }
}
