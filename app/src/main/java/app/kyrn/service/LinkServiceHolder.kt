package app.kyrn.service

import android.content.Context
import app.kyrn.board.BoardService
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.NearbyFeedService
import app.kyrn.gateway.GatewayLinkState
import app.kyrn.gateway.GatewayService
import app.kyrn.link.ble.LinkController
import app.kyrn.link.ble.LinkRadioState
import app.kyrn.link.crypto.LinkCryptoConstants
import app.kyrn.link.crypto.LinkHelloSigner
import app.kyrn.link.sync.EnvelopeQueue
import app.kyrn.link.sync.LinkEnvelopeValidator
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.play.core.PlayService
import app.kyrn.services.ChatStateHub
import app.kyrn.services.LinkOfflineTransportBridge
import app.kyrn.services.MessageCoordinator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object LinkServiceHolder {
    private val wipeLock = Any()

    @Volatile
    var linkController: LinkController? = null
        private set

    @Volatile
    var offlineBridge: LinkOfflineTransportBridge? = null
        private set

    @Volatile
    private var foregroundActive: Boolean = false

    private val _controllerFlow = MutableStateFlow<LinkController?>(null)
    val controllerFlow: StateFlow<LinkController?> = _controllerFlow.asStateFlow()

    data class WipeRecreateResult(val wasRunning: Boolean, val encryptionCleared: Boolean)

    fun setForegroundActive(active: Boolean) {
        val controller = synchronized(wipeLock) {
            foregroundActive = active
            linkController
        }
        controller?.setForegroundActive(active)
    }

    fun tryGetLinkController(): LinkController? = linkController

    fun tryGetOfflineBridge(): LinkOfflineTransportBridge? = offlineBridge

    fun isRadioRunning(): Boolean {
        val state = linkController?.radioState?.value ?: return false
        return state != LinkRadioState.STOPPED && state != LinkRadioState.ERROR
    }

    fun getOrCreateForAccount(context: Context, expectedOwnerPubkey: String): LinkController? =
        synchronized(wipeLock) {
            val expected = expectedOwnerPubkey.trim().lowercase()
            if (expected.length != 64) return@synchronized null
            val acct = FeedAccount.state.value
            if (acct.wiping || !acct.hasAccount || SyncForegroundService.userStoppedNearby) {
                return@synchronized null
            }
            if (!acct.publicKeyHex.equals(expected, ignoreCase = true)) {
                return@synchronized null
            }
            getOrCreate(context)
        }

    fun enqueueGiftWrapForOwnerLocked(
        context: Context,
        expectedOwnerPubkey: String,
        peerPubkeyHex: String,
        wrap: NostrEvent,
        isOnline: Boolean
    ): Boolean = synchronized(wipeLock) {
        val expected = expectedOwnerPubkey.trim().lowercase()
        if (expected.length != 64) return@synchronized false
        val acct = FeedAccount.state.value
        if (acct.wiping || !acct.hasAccount) return@synchronized false
        if (!acct.publicKeyHex.equals(expected, ignoreCase = true)) return@synchronized false
        val offlineColdQueue = !isOnline && !SyncForegroundService.userStoppedNearby
        if (offlineColdQueue && linkController == null) {
            getOrCreate(context)
        }
        if (linkController == null) return@synchronized false
        GatewayService.shared.enqueueGiftWrapForPeer(
            peerPubkeyHex = peerPubkeyHex,
            wrap = wrap,
            requireNearbyMatch = !offlineColdQueue
        )
    }

    fun getOrCreate(context: Context): LinkController = synchronized(wipeLock) {
        linkController?.let { return@synchronized it }
        val app = context.applicationContext ?: context
        val controller = buildLinkController(app)
        controller.setForegroundActive(foregroundActive)
        val bridge = LinkOfflineTransportBridge(controller)
        linkController = controller
        offlineBridge = bridge
        wireServices(app, controller)
        _controllerFlow.value = controller
        controller
    }

    fun wipeAndReset(context: Context, resetGatewayPreferences: Boolean = true): Boolean {
        val app = context.applicationContext ?: context
        return synchronized(wipeLock) {
            val controller = linkController
            val queueWiped = runCatching {
                if (controller != null) {
                    controller.stop()
                    controller.wipeAndRotate()
                } else {
                    EnvelopeQueue.deleteDatabaseFiles(app)
                }
            }.getOrDefault(false)
            val gatewayWiped = runCatching {
                GatewayService.shared.wipeForPanic(app, resetPreferences = resetGatewayPreferences)
            }.getOrDefault(false)
            val boardWiped = runCatching {
                BoardService.wipeForPanic(app)
                true
            }.getOrDefault(false)
            runCatching { NearbyFeedService.tryGetShared()?.wipe() }
            runCatching { PlayService.clearBleRooms() }
            clearLocked()
            queueWiped && gatewayWiped && boardWiped
        }
    }

    fun wipeAndRecreateIfRunning(
        context: Context,
        preserveAccountKeys: Boolean,
        resetGatewayPreferences: Boolean = false,
        clearPersistentIdentity: () -> Unit
    ): WipeRecreateResult {
        val app = context.applicationContext ?: context
        val recreated: LinkController?
        val queueWiped: Boolean
        synchronized(wipeLock) {
            val controller = linkController
            val wasRunning = controller != null &&
                controller.radioState.value != LinkRadioState.STOPPED &&
                !SyncForegroundService.userStoppedNearby &&
                PermissionController.hasRequiredBlePermissions(app)
            queueWiped = runCatching {
                if (controller != null) {
                    controller.stop()
                    controller.wipeAndRotate()
                } else {
                    EnvelopeQueue.deleteDatabaseFiles(app)
                }
            }.getOrDefault(false)
            runCatching { GatewayService.shared.wipeForPanic(app, resetPreferences = resetGatewayPreferences) }
            runCatching { BoardService.wipeForPanic(app) }
            runCatching { NearbyFeedService.tryGetShared()?.wipe() }
            runCatching { PlayService.clearBleRooms() }
            clearPersistentIdentity()
            clearLocked()
            if (!wasRunning || !preserveAccountKeys || !FeedAccount.state.value.hasAccount) {
                if (!preserveAccountKeys || !FeedAccount.state.value.hasAccount) {
                    runCatching { SyncForegroundService.stop(app, byUser = false) }
                }
                return WipeRecreateResult(wasRunning = false, encryptionCleared = queueWiped)
            }
            recreated = getOrCreate(app)
        }
        recreated?.let { fresh ->
            runCatching {
                fresh.start(startWithSilentGap = true)
                val acct = FeedAccount.state.value
                if (!acct.wiping && acct.hasAccount) {
                    FeedNetwork.enqueueOwnPqPrekeyToQueue(app, fresh.envelopeQueue)
                }
            }
        }
        return WipeRecreateResult(wasRunning = true, encryptionCleared = queueWiped)
    }

    fun clear() = synchronized(wipeLock) {
        clearLocked()
    }

    private fun clearLocked() {
        runCatching { linkController?.stop() }
        runCatching { GatewayService.shared.detachLinkController() }
        runCatching { MessageCoordinator.clearOfflineBridge() }
        runCatching { BoardService.tryGetShared()?.stop() }
        BoardService.setShared(null)
        NearbyFeedService.setShared(null)
        FeedNetwork.pqPrekeyEnvelopeSink = null
        linkController = null
        offlineBridge = null
        _controllerFlow.value = null
    }

    private fun buildLinkController(app: Context): LinkController = LinkController(
        context = app,
        signerProvider = {
            FeedAccount.useAccountPrivateKeyBytes(app) { key ->
                NostrKeyCrypto.derivePublicKeyBytes(key)
            }?.let { pubBytes ->
                object : LinkHelloSigner {
                    override val accountPubkeyBytes: ByteArray
                        get() = pubBytes.copyOf()

                    override fun signDigest(digest32: ByteArray): ByteArray =
                        FeedAccount.useAccountPrivateKeyBytes(app) { key ->
                            check(NostrKeyCrypto.derivePublicKeyBytes(key).contentEquals(pubBytes)) {
                                "Account key changed"
                            }
                            NostrKeyCrypto.schnorrSignBytes(digest32, key)
                        } ?: throw IllegalStateException("Account key unavailable")
                }
            }
        },
        capabilitiesProvider = {
            var caps = 0
            if (GatewayLinkState.isAdvertisingGateway()) {
                caps = caps or LinkCryptoConstants.CAP_GATEWAY_ONLINE.toInt()
            }
            if (GatewayLinkState.isAdvertisingKaspaGateway()) {
                caps = caps or LinkCryptoConstants.CAP_GATEWAY_KASPA.toInt()
            }
            caps.toUByte()
        },
        nicknameProvider = { ChatStateHub.nickname.value },
        envelopeValidator = LinkEnvelopeValidator(
            handoffTxValidator = { handoff -> GatewayService.shared.isValidKaspaHandoff(handoff) },
            allowUnsignedKaspaResult = { txIdHex -> GatewayService.shared.isPendingLocalKaspaTx(txIdHex) },
            ownPubkeyHexProvider = { FeedAccount.state.value.publicKeyHex }
        )
    )

    private fun wireServices(app: Context, controller: LinkController) {
        GatewayService.shared.attach(app)
        GatewayService.shared.attachLinkController(controller)
        BoardService.attach(app, controller.envelopeQueue) { ChatStateHub.nickname.value }.start()
        NearbyFeedService.attach(app, controller.envelopeQueue)
        FeedNetwork.pqPrekeyEnvelopeSink = { env -> controller.enqueueLocalEnvelope(env) }
        val acct = FeedAccount.state.value
        if (!acct.wiping && acct.hasAccount) {
            runCatching { FeedNetwork.enqueueOwnPqPrekeyToQueue(app, controller.envelopeQueue) }
        }
    }
}
